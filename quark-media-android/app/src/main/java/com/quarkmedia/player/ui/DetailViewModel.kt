package com.quarkmedia.player.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.util.UnstableApi
import com.quarkmedia.player.data.local.MediaType
import com.quarkmedia.player.data.tmdb.TmdbDetail
import com.quarkmedia.player.domain.CloudError
import com.quarkmedia.player.domain.Entry
import com.quarkmedia.player.domain.Issue
import com.quarkmedia.player.domain.ResolvedSource
import com.quarkmedia.player.domain.SourceResolver
import com.quarkmedia.player.player.AccountStoreProgressStorage
import com.quarkmedia.player.player.CoordinatorState
import com.quarkmedia.player.player.PlaybackCoordinator
import com.quarkmedia.player.player.PlaybackSessionEngine
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal val AppRoute.Detail.mediaType: String
    get() = if (this is AppRoute.TvDetail) MediaType.TV else MediaType.MOVIE

internal val CoordinatorState.hasNextEpisode: Boolean
    get() = allowAutoNext && currentIndex >= 0 && currentIndex < items.lastIndex

internal class DetailSource(val source: ResolvedSource? = null, error: Issue? = null) {
    val items = when (source) {
        is ResolvedSource.SingleFile -> listOf(source.entry)
        is ResolvedSource.Series -> source.plan.items.map { it.entry }
        is ResolvedSource.MovieFolder -> source.features + source.extras
        null -> emptyList()
    }
    val issue = error ?: if (source != null && items.isEmpty()) Issue.EMPTY else null
}

@UnstableApi
class DetailViewModel(
    private val sessionModel: AppSessionViewModel,
    private val route: AppRoute.Detail
) : ViewModel() {
    private val scope = requireNotNull(sessionModel.sessionScope.value)
    private val drive = requireNotNull(sessionModel.drive.value)
    private val store = sessionModel.accountStore
    private val mediaType = route.mediaType
    private val coordinator = PlaybackCoordinator(
        viewModelScope, drive, PlaybackSessionEngine(sessionModel.playbackSession),
        AccountStoreProgressStorage(store), sessionModel.sessionScope
    )
    val playback = coordinator.state
    private val resolved = MutableStateFlow(DetailSource())
    internal val source = resolved.asStateFlow()
    private val info = MutableStateFlow(
        TmdbDetail(route.title.ifBlank { route.rawName }, null, null, null, route.posterUrl, emptyList(), emptyList())
    )
    val metadata = info.asStateFlow()
    private val fullscreenState = MutableStateFlow(false)
    val fullscreen: StateFlow<Boolean> = fullscreenState.asStateFlow()
    private val saveFailed = MutableStateFlow(false)
    val progressWarning = saveFailed.asStateFlow()

    private var sourceJob: Job? = null
    private var leaving = false
    private val active get() = !leaving && store.isCurrent(scope)

    init {
        sessionModel.attachPlaybackCoordinator(coordinator)
        loadSource()
        viewModelScope.launch(Dispatchers.IO) { loadMetadata() }
    }

    private fun loadSource() {
        if (!active || sourceJob?.isActive == true) return
        resolved.value = DetailSource()
        sourceJob = viewModelScope.launch {
            try {
                val page = if (!route.folder) {
                    DetailSource(ResolvedSource.SingleFile(Entry(route.fid, route.rawName, false)))
                } else {
                    withContext(Dispatchers.Default) { DetailSource(resolveFolder()) }
                }
                if (!active) return@launch
                resolved.value = page
                when (val source = page.source) {
                    is ResolvedSource.SingleFile ->
                        coordinator.open(mediaType, route.fid, page.items, initialIndex = 0, allowAutoNext = false)
                    is ResolvedSource.Series -> {
                        coordinator.open(MediaType.TV, route.fid, page.items, initialIndex = null, allowAutoNext = true)
                        if (scope.persistent && route.dirFid.isNotBlank()) {
                            // The library badge must not delay the current episode's stream request.
                            optional {
                                store.updateActualEpisodeCount(scope, MediaType.TV, route.dirFid, route.fid,
                                    source.plan.items.size)
                            }
                        }
                    }
                    is ResolvedSource.MovieFolder -> {
                        if (source.lastFileMissing || source.ambiguous) return@launch
                        val recommended = source.recommended ?: return@launch
                        openMovie(page.items, page.items.indexOf(recommended))
                    }
                    null -> Unit
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (active) resolved.value = DetailSource(error = (e as? CloudError)?.issue ?: Issue.NETWORK)
            }
        }
    }

    private suspend fun resolveFolder(): ResolvedSource {
        val listing = SourceResolver.listDirectoryEntries(drive, route.fid)
        // Incomplete pages cannot establish that the previous file disappeared.
        listing.interrupted?.let { throw it }
        return when (route) {
            is AppRoute.TvDetail -> SourceResolver.resolveSeries(listing.entries, listing.subfolders)
            is AppRoute.MovieDetail -> {
                val folder = Entry(route.fid, route.rawName, true)
                val last = store.latestForContainer(scope, MediaType.MOVIE, route.fid)
                SourceResolver.resolveMovie(folder, listing.entries + listing.subfolders, last?.fileFid)
            }
        }
    }

    private suspend fun openMovie(items: List<Entry>, index: Int) {
        if (index in items.indices) {
            coordinator.open(MediaType.MOVIE, route.fid, items, initialIndex = index, allowAutoNext = false)
        }
    }

    private suspend fun loadMetadata() {
        val cached = if (scope.persistent) optional {
            val rows = if (route.dirFid.isNotBlank()) store.listLibrary(scope, mediaType, route.dirFid)
                else store.searchLibrary(scope, mediaType, route.rawName)
            rows.firstOrNull { it.fid == route.fid }
        } else null
        if (!store.isCurrent(scope)) return
        if (cached != null) {
            info.value = TmdbDetail(info.value.title, cached.overview, cached.rating, cached.year,
                cached.posterUrl ?: route.posterUrl, emptyList(), emptyList())
        }
        val id = route.tmdbId?.takeIf { it.isNotBlank() } ?: cached?.tmdbId?.takeIf { it.isNotBlank() } ?: return
        val season = (route as? AppRoute.TvDetail)?.seasonNumber ?: 1
        val detail = optional { sessionModel.tmdbClient.fetchDetail(mediaType, id, season) } ?: return
        if (!store.isCurrent(scope)) return
        val previous = info.value
        info.value = TmdbDetail(
            previous.title, detail.overview ?: previous.overview, detail.rating ?: previous.rating,
            detail.year ?: previous.year, detail.posterUrl ?: previous.posterUrl, detail.genres, detail.cast
        )
    }

    private suspend fun <T> optional(block: suspend () -> T): T? = try {
        block()
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        null
    }

    private fun command(action: suspend () -> Unit) {
        if (!active) return
        viewModelScope.launch {
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                saveFailed.value = true
            }
        }
    }

    fun selectItem(index: Int) {
        val page = resolved.value
        if (index !in page.items.indices || index == playback.value.currentIndex) return
        command {
            if (page.source is ResolvedSource.MovieFolder && playback.value.items.isEmpty()) {
                // No selection was opened for an ambiguous folder. Load only this file's history.
                openMovie(page.items, index)
            } else {
                coordinator.selectEpisode(index)
            }
        }
    }

    fun selectNextEpisode() {
        val current = playback.value
        if (current.hasNextEpisode) selectItem(current.currentIndex + 1)
    }

    fun selectQuality(index: Int) = command { coordinator.selectQuality(index) }

    fun manualRetry() {
        if (resolved.value.issue != null) loadSource() else command { coordinator.manualRetry() }
    }

    fun onProgressTick(positionMs: Long, durationMs: Long, playing: Boolean, foreground: Boolean, scrubbing: Boolean) =
        command { coordinator.onProgressTick(positionMs, durationMs, playing, foreground, scrubbing) }

    fun onPaused() = command { coordinator.onPaused() }
    fun onEnded() = command { coordinator.onEnded() }

    fun setFullscreen(value: Boolean) {
        if (active) fullscreenState.value = value
    }

    fun leave(onDone: () -> Unit) {
        if (!active) return
        leaving = true
        sourceJob?.cancel()
        viewModelScope.launch {
            withContext(NonCancellable) {
                try {
                    coordinator.onLeave()
                } catch (_: Exception) {
                    // onLeave still stops playback in its finally block if Room cannot save.
                    saveFailed.value = true
                } finally {
                    sessionModel.attachPlaybackCoordinator(null)
                }
            }
            ensureActive()
            onDone()
        }
    }

    fun relogin() {
        if (!active) return
        leaving = true
        sourceJob?.cancel()
        sessionModel.logout()
    }
}
