package com.quarkmedia.player.player

import android.content.Context
import androidx.media3.common.*
import androidx.media3.common.util.Log
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.quarkmedia.player.data.releaseAsync
import com.quarkmedia.player.domain.Stream
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import okhttp3.OkHttpClient

data class PlaybackStatus(
    val firstFrameMs: Long? = null,
    val audioStarted: Boolean = false,
    val playing: Boolean = false,
    val errorCode: Int? = null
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
    private var visible = false
    private var resumeOnStart = false

    fun start(stream: Stream, requestedAt: Long, positionMs: Long = 0L, autoPlay: Boolean = true) {
        stop()
        // Media3's default error logs may include the complete URL of a failed request.
        Log.setLogLevel(Log.LOG_LEVEL_OFF)
        val source = if (stream.uri.startsWith("asset:///")) {
            DefaultDataSource.Factory(app)
        } else {
            val http = mediaClient(stream)
            client = http
            OkHttpDataSource.Factory(http).setUserAgent("QuarkMedia/2.0 Android")
        }
        val item = MediaItem.Builder().setUri(stream.uri)
        if (stream.hls) item.setMimeType(MimeTypes.APPLICATION_M3U8)
        val current = ExoPlayer.Builder(app)
            .setMediaSourceFactory(DefaultMediaSourceFactory(source))
            .setAudioAttributes(AudioAttributes.DEFAULT, true)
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
            override fun onPlayerError(error: PlaybackException) {
                if (engine === current) _status.update { it.copy(playing = false, errorCode = error.errorCode) }
            }
        })
        current.addAnalyticsListener(object : AnalyticsListener {
            override fun onAudioPositionAdvancing(eventTime: AnalyticsListener.EventTime, playoutStartSystemTimeMs: Long) {
                if (engine === current) _status.update { it.copy(audioStarted = true) }
            }
        })
        current.setMediaItem(item.build(), positionMs.coerceAtLeast(0L))
        current.playWhenReady = visible && autoPlay
        resumeOnStart = !visible && autoPlay
        current.prepare()
    }

    fun foreground() {
        visible = true
        if (resumeOnStart) engine?.play()
        resumeOnStart = false
    }

    fun background() {
        if (!visible) return
        visible = false
        resumeOnStart = engine?.playWhenReady == true && engine?.playbackState != Player.STATE_ENDED
        engine?.pause()
    }

    fun stop() {
        val old = engine
        engine = null
        _player.value = null
        resumeOnStart = false
        old?.release()
        client?.releaseAsync()
        client = null
        _status.value = PlaybackStatus()
    }
}
