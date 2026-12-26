package com.quarkmedia.player.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.util.UnstableApi
import com.quarkmedia.player.data.local.MediaType
import com.quarkmedia.player.data.local.SessionScope
import com.quarkmedia.player.data.local.WorkFileRole
import com.quarkmedia.player.data.local.WorkMediaFile
import com.quarkmedia.player.data.tmdb.TmdbCatalog
import com.quarkmedia.player.data.tmdb.TmdbDetail
import com.quarkmedia.player.domain.CloudError
import com.quarkmedia.player.domain.Entry
import com.quarkmedia.player.domain.EpisodeItem
import com.quarkmedia.player.domain.EpisodeParser
import com.quarkmedia.player.domain.EpisodePlan
import com.quarkmedia.player.domain.Issue
import com.quarkmedia.player.domain.ResolvedSource
import com.quarkmedia.player.domain.SourceResolver
import com.quarkmedia.player.player.AccountStoreProgressStorage
import com.quarkmedia.player.player.CoordinatorState
import com.quarkmedia.player.player.PlaybackCoordinator
import com.quarkmedia.player.player.PlaybackSessionEngine
import com.quarkmedia.player.player.ProgressStorage
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal val AppRoute.Detail.mediaType: String
    get() = if (this is AppRoute.TvDetail) MediaType.TV else MediaType.MOVIE

internal val CoordinatorState.hasNextEpisode: Boolean
    get() = allowAutoNext && currentIndex >= 0 && currentIndex < items.lastIndex

internal class DetailSource(
    val source: ResolvedSource? = null, error: Issue? = null, val seriesExtras: List<Entry> = emptyList()
) {
    val items = when (source) {
        is ResolvedSource.SingleFile -> listOf(source.entry)
        is ResolvedSource.Series -> source.plan.items.map { it.entry }
        is ResolvedSource.MovieFolder -> source.features + source.extras
        null -> emptyList()
    }
    val issue = error ?: if (source != null && items.isEmpty()) Issue.EMPTY else null
}

internal fun linkedSource(
    mediaType: String, files: List<WorkMediaFile>, preferred: Set<String>, lastFileFid: String?
): DetailSource {
    fun WorkMediaFile.entry() = Entry(file.fileFid, file.rawName, false, file.sizeBytes, file.updatedAt)
    val extras = files.filter { it.role == WorkFileRole.EXTRA }.map { it.entry() }
    val episodes = files.filter { it.role == WorkFileRole.EPISODE }
    if (mediaType == MediaType.TV && episodes.isNotEmpty()) {
        val plan = EpisodeParser.parseGrouped(episodes.map { it.entry() },
            episodes.associate { it.file.fileFid to it.episodeGroupKey }, preferred)
        return DetailSource(ResolvedSource.Series(plan, false), seriesExtras = extras)
    }
    val features = files.filter { it.role == WorkFileRole.FEATURE || it.role == WorkFileRole.VERSION }.map { it.entry() }
    if (features.size == 1 && extras.isEmpty()) return DetailSource(ResolvedSource.SingleFile(features.single()))
    return DetailSource(SourceResolver.movieFolder(features, extras, lastFileFid))
}

@UnstableApi
class DetailViewModel(
    private val sessionModel: AppSessionViewModel,
    private val route: AppRoute.Detail,
    snapshot: ActiveSessionState
) : ViewModel() {
    private val scope = requireNotNull(snapshot.scope)
    private val drive = requireNotNull(snapshot.verifiedDrive)
    private val store = sessionModel.accountStore
    private val mediaType = route.mediaType
    private val linkedRoute = scope.persistent && route.workId.isNotBlank()
    private val progress = object : ProgressStorage by AccountStoreProgressStorage(store) {
        override suspend fun load(scope: SessionScope, mediaType: String, containerFid: String, fileFid: String) =
            if (linkedRoute) store.resolveFileProgress(scope, route.workId, fileFid)
            else store.getProgress(scope, mediaType, containerFid, fileFid)

        override suspend fun latestForContainer(scope: SessionScope, mediaType: String, containerFid: String) =
            if (linkedRoute) store.resolveWorkResume(scope, route.workId)
            else store.latestForContainer(scope, mediaType, containerFid)
    }
    private val coordinator = PlaybackCoordinator(
        viewModelScope, drive, PlaybackSessionEngine(sessionModel.playbackSession),
        progress, sessionModel.sessionScope
    )
    val playback = coordinator.state
    private val resolved = MutableStateFlow(DetailSource())
    internal val source = resolved.asStateFlow()
    private val info = MutableStateFlow(
        TmdbDetail(route.title.ifBlank { route.rawName }, null, null, null,
            route.posterUrl.takeUnless { linkedRoute }, emptyList(), emptyList())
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
                val last = progress.latestForContainer(scope, mediaType, route.fid)
                val resume = route.resumeFid?.let { progress.load(scope, mediaType, route.fid, it) }
                    ?.takeUnless { it.completed } ?: last
                val files = if (linkedRoute) store.listWorkFiles(scope, route.workId) else emptyList()
                val page = withContext(Dispatchers.Default) {
                    when {
                        files.isNotEmpty() -> {
                            val keys = files.filter { it.role == WorkFileRole.EPISODE }
                                .associate { it.file.fileFid to it.episodeGroupKey }
                            val preferred = if (keys.isEmpty()) emptySet()
                                else store.preferredVersions(scope, route.workId, keys)
                            val selected = resume?.fileFid
                            val versions = if (selected == null) preferred
                                else preferred.filterTo(hashSetOf()) { keys[it] != keys[selected] } + selected
                            linkedSource(mediaType, files, versions, selected)
                        }
                        linkedRoute && (!route.workId.startsWith("v1:") || store.getWork(scope, route.workId) == null) ->
                            throw CloudError(Issue.MISSING)
                        route.folder -> DetailSource(resolveFolder(resume?.fileFid))
                        else -> DetailSource(ResolvedSource.SingleFile(Entry(route.fid, route.rawName, false)))
                    }
                }
                if (!active) return@launch
                resolved.value = page
                when (val source = page.source) {
                    is ResolvedSource.SingleFile ->
                        coordinator.open(mediaType, route.fid, page.items, initialIndex = 0, allowAutoNext = false)
                    is ResolvedSource.Series -> {
                        val extra = page.seriesExtras.firstOrNull { it.fid == route.resumeFid && it.fid == resume?.fileFid }
                        if (extra != null) {
                            coordinator.open(mediaType, route.fid, listOf(extra), 0, allowAutoNext = false)
                            return@launch
                        }
                        val index = page.items.indexOfFirst { it.fid == resume?.fileFid }
                        val initial = when {
                            index >= 0 -> index
                            files.isEmpty() && resume != null -> null
                            else -> 0
                        }
                        coordinator.open(MediaType.TV, route.fid, page.items, initialIndex = initial, allowAutoNext = true)
                        if (files.isEmpty() && scope.persistent && route.dirFid.isNotBlank()) {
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

    private suspend fun resolveFolder(lastFileFid: String?): ResolvedSource {
        val listing = sessionModel.scanCoordinator.withForegroundPriority {
            SourceResolver.listDirectoryEntries(drive, route.fid)
        }
        // Incomplete pages cannot establish that the previous file disappeared.
        listing.interrupted?.let { throw it }
        return when (route) {
            is AppRoute.TvDetail -> SourceResolver.resolveSeries(listing.entries, listing.subfolders)
            is AppRoute.MovieDetail -> {
                val folder = Entry(route.fid, route.rawName, true)
                SourceResolver.resolveMovie(folder, listing.entries + listing.subfolders, lastFileFid)
            }
        }
    }

    private suspend fun openMovie(items: List<Entry>, index: Int) {
        if (index in items.indices) {
            coordinator.open(mediaType, route.fid, items, initialIndex = index, allowAutoNext = false)
        }
    }

    private suspend fun loadMetadata() {
        val cached = if (linkedRoute) optional { store.getWork(scope, route.workId) } else null
        if (!store.isCurrent(scope) || linkedRoute && cached == null) return
        val effectiveType = cached?.mediaType ?: mediaType
        val cachedGenres = cached?.let {
            TmdbCatalog.genreNames(effectiveType, TmdbCatalog.parseGenreIds(it.genreIds)).take(3)
        }.orEmpty()
        if (cached != null && optional { store.listMediaSources(scope) }.orEmpty().none {
                it.sourceKey == cached.sourceKey && it.enabled && it.onlineMetadataEnabled
            }) {
            info.value = TmdbDetail(cached.title, cached.overview, cached.rating, cached.year, null, cachedGenres, emptyList())
            return
        }
        if (cached != null) {
            info.value = TmdbDetail(info.value.title, cached.overview, cached.rating, cached.year,
                cached.posterUrl ?: route.posterUrl, cachedGenres, emptyList())
        }
        val id = cached?.tmdbId?.takeIf { it.isNotBlank() } ?: route.tmdbId?.takeIf { it.isNotBlank() } ?: return
        val season = cached?.seasonNumber ?: (route as? AppRoute.TvDetail)?.seasonNumber ?: 1
        val detail = optional { sessionModel.tmdbClient.fetchDetail(effectiveType, id, season) } ?: return
        if (!store.isCurrent(scope)) return
        if (linkedRoute) {
            val latestWork = optional { store.getWork(scope, route.workId) } ?: return
            if (latestWork.mediaType != effectiveType || latestWork.tmdbId != id) return
            val stillAllowed = optional { store.listMediaSources(scope) }.orEmpty().any {
                it.sourceKey == latestWork.sourceKey && it.enabled && it.onlineMetadataEnabled
            }
            if (!stillAllowed) return
        }
        val previous = info.value
        info.value = TmdbDetail(
            previous.title, detail.overview ?: previous.overview, detail.rating ?: previous.rating,
            detail.year ?: previous.year, detail.posterUrl ?: previous.posterUrl,
            detail.genres.ifEmpty { previous.genres }, detail.cast
        )
    }

    fun pinWorkMediaType(targetMediaType: String, onDone: (Boolean) -> Unit = {}) {
        if (!active || !linkedRoute) {
            onDone(false)
            return
        }
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) {
                optional { store.pinWorkMediaType(scope, route.workId, targetMediaType) } == true
            }
            if (ok) sessionModel.requestMetadataEnrich()
            onDone(ok)
        }
    }

    fun reidentifyWork(onDone: (Boolean) -> Unit = {}) {
        if (!active || !linkedRoute) {
            onDone(false)
            return
        }
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) {
                optional { store.resetWorkForReidentify(scope, route.workId) } == true
            }
            if (ok) {
                info.value = TmdbDetail(info.value.title, null, null, null, null, emptyList(), emptyList())
                sessionModel.requestMetadataEnrich()
            }
            onDone(ok)
        }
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
        val fromExtra = page.source is ResolvedSource.Series && !playback.value.allowAutoNext
        if (index !in page.items.indices || !fromExtra && index == playback.value.currentIndex) return
        command {
            if (fromExtra) {
                coordinator.open(mediaType, route.fid, page.items, index, allowAutoNext = true)
            } else if (page.source is ResolvedSource.MovieFolder && playback.value.items.isEmpty()) {
                // No selection was opened for an ambiguous folder. Load only this file's history.
                openMovie(page.items, index)
            } else {
                coordinator.selectEpisode(index)
            }
        }
    }

    fun selectVersion(fileFid: String) {
        val page = resolved.value
        val series = page.source as? ResolvedSource.Series ?: return
        val index = playback.value.currentIndex
        val slot = series.plan.items.getOrNull(index) ?: return
        val entry = slot.versions.firstOrNull { it.fid == fileFid && it.fid != slot.entry.fid } ?: return
        command {
            if (resolved.value !== page || playback.value.currentIndex != index || !playback.value.allowAutoNext) return@command
            val slots = series.plan.items.toMutableList()
            slots[index] = EpisodeItem(entry, slot.season, slot.episode, slot.displayLabel, slot.shortName, slot.versions)
            val next = DetailSource(ResolvedSource.Series(EpisodePlan(slots, false), series.hasDeepSubfolders),
                seriesExtras = page.seriesExtras)
            coordinator.open(mediaType, route.fid, next.items, index, allowAutoNext = true)
            resolved.value = next
        }
    }

    fun selectExtra(entry: Entry) {
        if (entry !in resolved.value.seriesExtras) return
        command { coordinator.open(mediaType, route.fid, listOf(entry), 0, allowAutoNext = false) }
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

    fun relogin(goBack: () -> Unit) {
        leave {
            sessionModel.requestReauth()
            goBack()
        }
    }
}
