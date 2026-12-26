package com.quarkmedia.player.player

import android.content.Context
import androidx.media3.common.*
import androidx.media3.common.util.Log
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.quarkmedia.player.data.releaseAsync
import com.quarkmedia.player.domain.CloudError
import com.quarkmedia.player.domain.Issue
import com.quarkmedia.player.domain.Stream
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import okhttp3.OkHttpClient
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

enum class PlaybackErrorKind {
    MEDIA_EXPIRED, MEDIA_FORBIDDEN, ACCOUNT_SESSION_EXPIRED, NETWORK, DECODER, UNKNOWN
}

/** Reuse for quality changes and player rebuilds. Only a new episode or manual retry gets a new token. */
class PlaybackOperationToken(val id: Long = nextId()) {
    private companion object {
        val ids = AtomicLong()
        fun nextId() = ids.incrementAndGet()
    }

    private val used = AtomicBoolean()
    val isAutoRefreshUsed: Boolean get() = used.get()
    fun tryConsumeAutoRefresh(): Boolean = used.compareAndSet(false, true)

    // Keep the flight with the operation so a second controller can join it after a rebuild.
    private var inFlight: Deferred<RecoveryOutcome>? = null

    @Synchronized
    internal fun refreshOnce(scope: CoroutineScope, refresh: suspend () -> RecoveryOutcome): Deferred<RecoveryOutcome>? {
        inFlight?.takeUnless { it.isCompleted }?.let { return it }
        if (!tryConsumeAutoRefresh()) return null
        // Publish before starting the work. Callers await it outside the lock.
        val pending = scope.async(start = CoroutineStart.LAZY) { refresh() }
        inFlight = pending
        pending.invokeOnCompletion { synchronized(this) { inFlight = null } }
        return pending
    }
}

fun interface MediaStreamRefresher {
    suspend fun refresh(): List<Stream>
}

data class RecoverySnapshot(val quality: String, val positionMs: Long, val playWhenReady: Boolean)

sealed interface RecoveryOutcome {
    data class Recovered(
        val streams: List<Stream>,
        val selectedIndex: Int,
        val positionMs: Long,
        val playWhenReady: Boolean
    ) : RecoveryOutcome

    data class Failed(
        val kind: PlaybackErrorKind,
        val exhausted: Boolean,
        val keepPositionMs: Long
    ) : RecoveryOutcome
}

class MediaRecoveryController {
    suspend fun recover(
        operation: PlaybackOperationToken,
        kind: PlaybackErrorKind,
        snapshot: RecoverySnapshot,
        refresher: MediaStreamRefresher
    ): RecoveryOutcome {
        if (kind != PlaybackErrorKind.MEDIA_EXPIRED) {
            val terminal = kind == PlaybackErrorKind.ACCOUNT_SESSION_EXPIRED || kind == PlaybackErrorKind.MEDIA_FORBIDDEN
            return RecoveryOutcome.Failed(kind, terminal, snapshot.positionMs)
        }

        return coroutineScope {
            operation.refreshOnce(this) { refresh(snapshot, refresher) }?.await() ?: expired(snapshot)
        }
    }

    private fun expired(snapshot: RecoverySnapshot) =
        RecoveryOutcome.Failed(PlaybackErrorKind.MEDIA_EXPIRED, true, snapshot.positionMs)

    private suspend fun refresh(snapshot: RecoverySnapshot, refresher: MediaStreamRefresher): RecoveryOutcome {
        val streams = try {
            refresher.refresh()
        } catch (e: CancellationException) {
            throw e
        } catch (e: CloudError) {
            val kind = when (e.issue) {
                Issue.SESSION -> PlaybackErrorKind.ACCOUNT_SESSION_EXPIRED
                Issue.FORBIDDEN -> PlaybackErrorKind.MEDIA_FORBIDDEN
                Issue.NETWORK, Issue.TIMEOUT, Issue.BUSY, Issue.RATE_LIMITED -> PlaybackErrorKind.NETWORK
                else -> return expired(snapshot)
            }
            return RecoveryOutcome.Failed(kind, kind != PlaybackErrorKind.NETWORK, snapshot.positionMs)
        } catch (_: Exception) {
            return expired(snapshot)
        }
        if (streams.isEmpty()) return expired(snapshot)
        val index = streams.indexOfFirst { it.quality == snapshot.quality }.coerceAtLeast(0)
        return RecoveryOutcome.Recovered(streams, index, snapshot.positionMs.coerceAtLeast(0L), snapshot.playWhenReady)
    }
}

internal fun playbackErrorKind(errorCode: Int, httpStatus: Int? = null): PlaybackErrorKind {
    if (httpStatus == 401 || httpStatus == 403 || httpStatus == 410) return PlaybackErrorKind.MEDIA_EXPIRED
    return when (errorCode) {
        PlaybackException.ERROR_CODE_TIMEOUT,
        in PlaybackException.ERROR_CODE_IO_UNSPECIFIED..PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE ->
            PlaybackErrorKind.NETWORK
        in PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED..PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
        in PlaybackException.ERROR_CODE_DECODER_INIT_FAILED..PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED ->
            PlaybackErrorKind.DECODER
        else -> PlaybackErrorKind.UNKNOWN
    }
}

@UnstableApi
private fun PlaybackException.kind(): PlaybackErrorKind {
    val causes = generateSequence(cause) { it.cause }
    val http = causes.filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()
    val kind = playbackErrorKind(errorCode, http?.responseCode)
    return if (kind == PlaybackErrorKind.UNKNOWN && causes.any { it is IOException }) PlaybackErrorKind.NETWORK else kind
}

internal class PlaybackLifecycleGate {
    var visible = false
        private set
    var pausedByBackground = false
        private set
    var playingWhenReady = false
        private set
    var ended = false
        private set

    val wantsPlayback: Boolean get() = playingWhenReady || pausedByBackground

    fun onStart(autoPlay: Boolean) {
        ended = false
        playingWhenReady = visible && autoPlay
        pausedByBackground = !visible && autoPlay
    }

    fun onBackground(): Boolean {
        if (!visible) return false
        visible = false
        pausedByBackground = playingWhenReady && !ended
        playingWhenReady = false
        return pausedByBackground
    }

    fun onForeground(): Boolean {
        if (visible) return false
        visible = true
        playingWhenReady = pausedByBackground && !ended
        pausedByBackground = false
        return playingWhenReady
    }

    fun onUserPause() {
        playingWhenReady = false
        pausedByBackground = false
    }

    fun onAudioBecomingNoisy() = onUserPause()
    fun onAudioFocusLost() = onUserPause()

    fun onEnded() {
        ended = true
        onUserPause()
    }
}

data class PlaybackStatus(
    val firstFrameMs: Long? = null,
    val audioStarted: Boolean = false,
    val playing: Boolean = false,
    val errorCode: Int? = null,
    val errorKind: PlaybackErrorKind? = null,
    val recovering: Boolean = false,
    val recoveryExhausted: Boolean = false,
    val ended: Boolean = false,
    val buffering: Boolean = false
)

/** Owns a single active media item. Neither Activity nor PlayerView is retained here. */
@UnstableApi
class PlaybackSession(
    context: Context,
    private val now: () -> Long = android.os.SystemClock::elapsedRealtime
) {
    private val app = context.applicationContext
    private var client: OkHttpClient? = null
    private var engine: ExoPlayer? = null
    private val _status = MutableStateFlow(PlaybackStatus())
    val status = _status.asStateFlow()
    private val _player = MutableStateFlow<Player?>(null)
    val playerFlow = _player.asStateFlow()
    val player: Player? get() = engine
    private val lifecycle = PlaybackLifecycleGate()
    private val recovery = MediaRecoveryController()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var recoveryJob: Job? = null
    private var activeOperation: Operation? = null
    private var awaitingBackgroundPause = false

    private class Operation(
        val token: PlaybackOperationToken,
        val refresher: MediaStreamRefresher?,
        val onRecovered: ((List<Stream>, Int) -> Unit)?
    )

    // Legacy callers stop before a new episode or manual retry, but switch quality in place.
    fun start(stream: Stream, requestedAt: Long, positionMs: Long = 0L, autoPlay: Boolean = true) {
        val operation = activeOperation ?: Operation(PlaybackOperationToken(), null, null)
        prepare(stream, requestedAt, positionMs, autoPlay, operation)
    }

    fun start(
        stream: Stream,
        requestedAt: Long,
        positionMs: Long = 0L,
        autoPlay: Boolean = true,
        operation: PlaybackOperationToken = PlaybackOperationToken(),
        refresher: MediaStreamRefresher? = null,
        onRecovered: ((List<Stream>, Int) -> Unit)? = null
    ) {
        prepare(stream, requestedAt, positionMs, autoPlay, Operation(operation, refresher, onRecovered))
    }

    private fun prepare(stream: Stream, requestedAt: Long, positionMs: Long, autoPlay: Boolean, operation: Operation) {
        stop()
        activeOperation = operation
        lifecycle.onStart(autoPlay)
        // Media3's default error logs may include the complete URL of a failed request.
        Log.setLogLevel(Log.LOG_LEVEL_OFF)
        val source = if (stream.uri.startsWith("asset:///")) {
            DefaultDataSource.Factory(app)
        } else {
            val http = mediaClient(stream)
            client = http
            OkHttpDataSource.Factory(http).setUserAgent("Kino/2.0 Android")
        }
        val item = MediaItem.Builder().setUri(stream.uri)
        if (stream.hls) item.setMimeType(MimeTypes.APPLICATION_M3U8)
        val audio = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()
        val current = ExoPlayer.Builder(app)
            .setMediaSourceFactory(DefaultMediaSourceFactory(source))
            .setAudioAttributes(audio, true)
            .setHandleAudioBecomingNoisy(true)
            .build()
        engine = current
        _player.value = current
        current.addListener(object : Player.Listener {
            override fun onRenderedFirstFrame() {
                if (engine === current) _status.update {
                    it.copy(firstFrameMs = it.firstFrameMs ?: (now() - requestedAt))
                }
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (engine === current) _status.update { it.copy(playing = isPlaying) }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (engine !== current) return
                val ended = playbackState == Player.STATE_ENDED
                if (ended) lifecycle.onEnded()
                else if (lifecycle.ended) lifecycle.onStart(current.playWhenReady)
                _status.update { it.copy(ended = ended, buffering = playbackState == Player.STATE_BUFFERING) }
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (engine !== current) return
                // Only suppress the acknowledgement of our own pause, never a later user pause.
                val backgroundPause = awaitingBackgroundPause
                awaitingBackgroundPause = false
                when {
                    playWhenReady -> {
                        lifecycle.onStart(true)
                        if (!lifecycle.visible) pauseForBackground()
                    }
                    reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY -> lifecycle.onAudioBecomingNoisy()
                    reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS -> lifecycle.onAudioFocusLost()
                    reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST && backgroundPause -> return
                    else -> lifecycle.onUserPause()
                }
            }

            override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
                if (engine === current && playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS) {
                    lifecycle.onAudioFocusLost()
                    current.pause()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (engine === current) handleError(current, stream, operation, error)
            }
        })
        current.addAnalyticsListener(object : AnalyticsListener {
            override fun onAudioPositionAdvancing(eventTime: AnalyticsListener.EventTime, playoutStartSystemTimeMs: Long) {
                if (engine === current) _status.update { it.copy(audioStarted = true) }
            }
        })
        current.setMediaItem(item.build(), positionMs.coerceAtLeast(0L))
        current.playWhenReady = lifecycle.playingWhenReady
        current.prepare()
    }

    private fun handleError(current: ExoPlayer, stream: Stream, operation: Operation, error: PlaybackException) {
        if (recoveryJob?.isActive == true) return
        val kind = error.kind()
        val refresher = operation.refresher.takeIf { kind == PlaybackErrorKind.MEDIA_EXPIRED }
        _status.update {
            it.copy(playing = false, buffering = false, errorCode = error.errorCode,
                errorKind = kind, recovering = refresher != null, recoveryExhausted = false)
        }
        if (refresher == null) {
            lifecycle.onUserPause()
            current.pause()
            return
        }
        val snapshot = RecoverySnapshot(stream.quality, current.currentPosition, lifecycle.wantsPlayback)
        recoveryJob = scope.launch {
            val result = recovery.recover(operation.token, kind, snapshot, refresher)
            if (engine !== current) return@launch
            recoveryJob = null
            when (result) {
                is RecoveryOutcome.Recovered -> {
                    // A pause, noisy route or focus loss during refresh overrides the original intent.
                    val autoPlay = result.playWhenReady && lifecycle.wantsPlayback
                    prepare(result.streams[result.selectedIndex], now(), result.positionMs, autoPlay, operation)
                    operation.onRecovered?.invoke(result.streams, result.selectedIndex)
                }
                is RecoveryOutcome.Failed -> {
                    lifecycle.onUserPause()
                    current.pause()
                    _status.update {
                        it.copy(errorKind = result.kind, recovering = false, recoveryExhausted = result.exhausted)
                    }
                }
            }
        }
    }

    fun foreground() {
        if (lifecycle.onForeground()) engine?.play()
    }

    fun background() {
        if (lifecycle.onBackground()) pauseForBackground()
    }

    private fun pauseForBackground() {
        val current = engine ?: return
        if (!current.playWhenReady) return
        awaitingBackgroundPause = true
        current.pause()
    }

    fun stop() {
        recoveryJob?.cancel()
        recoveryJob = null
        activeOperation = null
        awaitingBackgroundPause = false
        lifecycle.onStart(false)
        val old = engine
        engine = null
        _player.value = null
        old?.release()
        client?.releaseAsync()
        client = null
        _status.value = PlaybackStatus()
    }
}
