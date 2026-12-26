package com.quarkmedia.player.player

import androidx.media3.common.util.UnstableApi
import com.quarkmedia.player.data.local.AccountStore
import com.quarkmedia.player.data.local.MediaType
import com.quarkmedia.player.data.local.SessionScope
import com.quarkmedia.player.data.local.WatchProgressEntity
import com.quarkmedia.player.domain.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

interface PlaybackEngine {
    val status: StateFlow<PlaybackStatus>
    fun currentPositionMs(): Long
    fun durationMs(): Long
    fun isPlayWhenReady(): Boolean
    fun start(
        stream: Stream, requestedAt: Long, positionMs: Long, autoPlay: Boolean,
        operation: PlaybackOperationToken, refresher: MediaStreamRefresher,
        onRecovered: (List<Stream>, Int) -> Unit
    )
    fun foreground()
    fun background()
    fun stop()
}

@UnstableApi
class PlaybackSessionEngine(private val session: PlaybackSession) : PlaybackEngine {
    override val status = session.status
    override fun currentPositionMs() = session.player?.currentPosition?.coerceAtLeast(0L) ?: 0L
    override fun durationMs() = session.player?.duration?.coerceAtLeast(0L) ?: 0L
    override fun isPlayWhenReady() = session.player?.playWhenReady == true
    override fun start(
        stream: Stream, requestedAt: Long, positionMs: Long, autoPlay: Boolean,
        operation: PlaybackOperationToken, refresher: MediaStreamRefresher,
        onRecovered: (List<Stream>, Int) -> Unit
    ) = session.start(stream, requestedAt, positionMs, autoPlay, operation, refresher, onRecovered)

    override fun foreground() = session.foreground()
    override fun background() = session.background()
    override fun stop() = session.stop()
}

interface ProgressStorage {
    suspend fun load(
        scope: SessionScope, mediaType: String, containerFid: String, fileFid: String
    ): WatchProgressEntity?

    suspend fun latestForContainer(
        scope: SessionScope, mediaType: String, containerFid: String
    ): WatchProgressEntity?

    suspend fun save(
        scope: SessionScope, mediaType: String, containerFid: String, fileFid: String,
        positionMs: Long, durationMs: Long, completed: Boolean, preferredQuality: String?, nowMs: Long
    ): Boolean
}

class AccountStoreProgressStorage(private val store: AccountStore) : ProgressStorage {
    override suspend fun load(scope: SessionScope, mediaType: String, containerFid: String, fileFid: String) =
        store.getProgress(scope, mediaType, containerFid, fileFid)

    override suspend fun latestForContainer(scope: SessionScope, mediaType: String, containerFid: String) =
        store.latestForContainer(scope, mediaType, containerFid)

    override suspend fun save(
        scope: SessionScope, mediaType: String, containerFid: String, fileFid: String,
        positionMs: Long, durationMs: Long, completed: Boolean, preferredQuality: String?, nowMs: Long
    ) = store.saveProgress(scope, mediaType, containerFid, fileFid, positionMs, durationMs,
        completed, preferredQuality, nowMs)
}

data class CoordinatorState(
    val mediaType: String = "",
    val containerFid: String = "",
    val items: List<Entry> = emptyList(),
    val currentIndex: Int = -1,
    val streams: List<Stream> = emptyList(),
    val qualityIndex: Int = -1,
    val loading: Boolean = false,
    val errorIssue: Issue? = null,
    val missingPreviousFile: Boolean = false,
    val allowAutoNext: Boolean = false,
    val prefetchMetrics: PrefetchMetrics = PrefetchMetrics()
) {
    override fun toString() = "CoordinatorState"
}

/** Call on the player's main dispatcher. Pass AccountStore.activeScope for session invalidation. */
class PlaybackCoordinator(
    private val coroutineScope: CoroutineScope,
    private val drive: Drive,
    private val engine: PlaybackEngine,
    private val storage: ProgressStorage,
    private val activeScope: StateFlow<SessionScope?>,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val saveIntervalMs: Long = 5_000L,
    private val prefetcher: NextEpisodePrefetcher = NextEpisodePrefetcher(nowMs),
    // PlaybackSession measures first frame latency against elapsedRealtime, not wall time.
    private val elapsedMs: () -> Long = android.os.SystemClock::elapsedRealtime
) {
    private class Selection(val session: SessionScope, val generation: Long) {
        val operation = PlaybackOperationToken()
        var lastSavedAt = 0L
        var durationMs = 0L
        var completed = false
        var startId = 0L
    }

    private val mutableState = MutableStateFlow(CoordinatorState())
    val state = mutableState.asStateFlow()
    // Serialize progress writes and user actions. Stream requests run outside this lock.
    private val commands = Mutex()
    private var selectionGeneration = 0L
    private var selection: Selection? = null
    private var streamJob: Job? = null
    private var sessionJob: Job? = null
    private var inBackground = false

    private fun isCurrent(item: Selection) =
        item.generation == selectionGeneration && item.session.matches(activeScope.value)

    private fun current() = selection?.takeIf(::isCurrent)

    suspend fun open(
        mediaType: String, containerFid: String, items: List<Entry>,
        initialIndex: Int? = null, allowAutoNext: Boolean = mediaType == MediaType.TV
    ) = commands.withLock {
        val session = activeScope.value
        prefetcher.cancelPending()
        saveProgress()
        if (session == null || !session.matches(activeScope.value)) {
            clear()
            return@withLock
        }
        sessionJob?.cancel()
        if (selection?.session?.matches(session) == false) prefetcher.cancelAndClear()

        mutableState.value = CoordinatorState(
            mediaType, containerFid, items.toList(), allowAutoNext = allowAutoNext && mediaType == MediaType.TV,
            prefetchMetrics = prefetcher.metrics
        )
        sessionJob = coroutineScope.launch {
            activeScope.first { !session.matches(it) }
            commands.withLock { if (selection?.session === session) clear() }
        }
        beginSelection(session, initialIndex)
    }

    suspend fun selectEpisode(index: Int) = commands.withLock {
        val item = current() ?: return@withLock
        if (index !in state.value.items.indices) return@withLock
        prefetcher.cancelPending()
        saveProgress()
        if (isCurrent(item)) beginSelection(item.session, index)
    }

    suspend fun manualRetry() = commands.withLock {
        val item = current() ?: return@withLock
        val page = state.value
        if (page.missingPreviousFile || page.items.isEmpty()) return@withLock
        val index = page.currentIndex.takeIf { it in page.items.indices }
        prefetcher.cancelPending()
        saveProgress()
        if (isCurrent(item)) beginSelection(item.session, index, retry = index != null)
    }

    private fun beginSelection(session: SessionScope, index: Int?, retry: Boolean = false) {
        cancelSelection()
        val item = Selection(session, selectionGeneration)
        selection = item
        val requestedAt = elapsedMs()
        val page = state.value.copy(
            currentIndex = index ?: -1, streams = emptyList(), qualityIndex = -1,
            loading = true, errorIssue = null, missingPreviousFile = false
        )
        mutableState.value = page
        streamJob = coroutineScope.launch {
            try {
                if (!isCurrent(item)) return@launch
                val history = when {
                    !session.persistent -> null
                    index == null -> storage.latestForContainer(session, page.mediaType, page.containerFid)
                    index in page.items.indices -> storage.load(session, page.mediaType, page.containerFid, page.items[index].fid)
                    else -> null
                }
                if (!isActive || !isCurrent(item)) return@launch
                val selected = index ?: if (history == null) 0 else page.items.indexOfFirst { it.fid == history.fileFid }
                val entry = page.items.getOrNull(selected)
                if (entry == null) {
                    prefetcher.resetSession(session.accountId, session.generation)
                    val missing = index == null && history != null
                    mutableState.value = page.copy(currentIndex = -1, loading = false,
                        missingPreviousFile = missing, errorIssue = if (missing) null else Issue.EMPTY)
                    return@launch
                }

                // Use the previous selection's cache only after resolving the actual file and its history.
                val cached = if (retry) null else prefetcher.consume(session.accountId, session.generation, entry.fid)
                if (!retry) prefetcher.resetSession(session.accountId, session.generation)
                mutableState.value = page.copy(currentIndex = selected, prefetchMetrics = prefetcher.metrics)
                val streams = cached ?: fetch(item, entry)
                if (!isActive || !isCurrent(item)) return@launch
                if (streams.isEmpty()) throw CloudError(Issue.EMPTY)

                val saved = history?.takeIf { it.fileFid == entry.fid }
                val quality = streams.indexOfFirst { it.quality == saved?.preferredQuality }.coerceAtLeast(0)
                val position = saved?.takeUnless { it.completed }?.positionMs?.coerceAtLeast(0L) ?: 0L
                item.durationMs = saved?.durationMs?.coerceAtLeast(0L) ?: 0L
                item.lastSavedAt = nowMs()
                start(item, streams, quality, requestedAt, position, autoPlay = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isActive && isCurrent(item)) {
                    mutableState.value = state.value.copy(loading = false, errorIssue = (e as? CloudError)?.issue ?: Issue.VIDEO)
                }
            }
        }
    }

    private suspend fun fetch(item: Selection, entry: Entry): List<Stream> {
        if (!isCurrent(item)) throw CancellationException()
        val streams = drive.streams(entry)
        currentCoroutineContext().ensureActive()
        if (!isCurrent(item)) throw CancellationException()
        return streams
    }

    private fun start(
        item: Selection, streams: List<Stream>, quality: Int, requestedAt: Long, positionMs: Long, autoPlay: Boolean
    ) {
        val page = state.value
        val entry = page.items[page.currentIndex]
        val startId = ++item.startId
        engine.start(streams[quality], requestedAt, positionMs, autoPlay, item.operation,
            MediaStreamRefresher { fetch(item, entry) }
        ) { refreshed, index ->
            if (isCurrent(item) && startId == item.startId && index in refreshed.indices) {
                mutableState.value = state.value.copy(streams = refreshed, qualityIndex = index)
            }
        }
        mutableState.value = page.copy(streams = streams, qualityIndex = quality, loading = false)
    }

    suspend fun selectQuality(index: Int) = commands.withLock {
        val item = current() ?: return@withLock
        val page = state.value
        if (index !in page.streams.indices || index == page.qualityIndex) return@withLock
        val position = engine.currentPositionMs().coerceAtLeast(0L)
        val autoPlay = engine.isPlayWhenReady()
        val requestedAt = elapsedMs()
        val quality = page.streams[index].quality
        saveProgress(positionMs = position, preferredQuality = quality)
        if (!isCurrent(item)) return@withLock
        // Automatic renewal may have replaced and reordered the streams during the write.
        val streams = state.value.streams
        val selected = streams.indexOfFirst { it.quality == quality }.coerceAtLeast(0)
        start(item, streams, selected, requestedAt, position, autoPlay)
    }

    suspend fun onProgressTick(
        positionMs: Long, durationMs: Long, playing: Boolean, foreground: Boolean, scrubbing: Boolean
    ) = commands.withLock {
        val item = current() ?: return@withLock
        val page = state.value
        if (page.streams.isEmpty()) return@withLock
        if (durationMs > 0L) item.durationMs = durationMs
        if (engine.status.value.firstFrameMs != null) {
            prefetcher.maybePrefetch(
                coroutineScope, item.session.accountId, item.session.generation,
                page.items[page.currentIndex].fid, page.items.getOrNull(page.currentIndex + 1),
                positionMs, durationMs, playing, foreground && !inBackground, page.allowAutoNext, scrubbing
            ) { fetch(item, it) }
            if (prefetcher.metrics !== page.prefetchMetrics) {
                mutableState.value = page.copy(prefetchMetrics = prefetcher.metrics)
            }
        }
        if (playing && !scrubbing && positionMs >= 0L) {
            if (positionMs < durationMs) item.completed = false
            if (nowMs() - item.lastSavedAt >= saveIntervalMs) saveProgress(positionMs, durationMs)
        }
    }

    private suspend fun saveProgress(
        positionMs: Long? = null, durationMs: Long? = null, preferredQuality: String? = null
    ) {
        val item = current() ?: return
        val page = state.value
        val stream = page.streams.getOrNull(page.qualityIndex) ?: return
        if (!item.session.persistent) return
        val duration = durationMs ?: engine.durationMs()
        if (duration > 0L) item.durationMs = duration
        val now = nowMs()
        val saved = storage.save(
            item.session, page.mediaType, page.containerFid, page.items[page.currentIndex].fid,
            (positionMs ?: engine.currentPositionMs()).coerceAtLeast(0L), item.durationMs,
            item.completed || engine.status.value.ended, preferredQuality ?: stream.quality, now
        )
        if (saved) item.lastSavedAt = now
    }

    suspend fun onPaused() = commands.withLock { saveProgress() }

    // The caller has already attempted onPaused(). Drop even a failed selection before loading another season.
    internal suspend fun resetSelection() = commands.withLock { clear() }

    suspend fun onEnded() = commands.withLock {
        val item = current() ?: return@withLock
        val page = state.value
        if (page.streams.isEmpty() || item.completed) return@withLock
        item.completed = true
        saveProgress()
        val next = page.currentIndex + 1
        if (isCurrent(item) && page.allowAutoNext && next in page.items.indices) {
            beginSelection(item.session, next)
        }
    }

    fun onForeground() {
        inBackground = false
        engine.foreground()
    }

    suspend fun onBackground() = commands.withLock {
        inBackground = true
        engine.background()
        saveProgress()
    }

    suspend fun onLeave() = commands.withLock {
        try {
            saveProgress()
        } finally {
            clear()
        }
    }

    suspend fun prepareForLogout() = onLeave()

    private fun cancelSelection() {
        selectionGeneration++
        streamJob?.cancel()
        streamJob = null
        prefetcher.cancelPending()
        if (selection != null) engine.stop()
        selection = null
    }

    private fun clear() {
        sessionJob?.cancel()
        sessionJob = null
        cancelSelection()
        prefetcher.cancelAndClear()
        mutableState.value = CoordinatorState(prefetchMetrics = prefetcher.metrics)
    }
}
