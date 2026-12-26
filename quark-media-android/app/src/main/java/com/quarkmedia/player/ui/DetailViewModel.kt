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
import com.quarkmedia.player.data.local.LibraryItemEntity
import com.quarkmedia.player.domain.CollectionLookupStatus
import com.quarkmedia.player.domain.CollectionOverrideMode
import com.quarkmedia.player.domain.CollectionRecord
import com.quarkmedia.player.domain.LibraryGroupingEngine
import com.quarkmedia.player.domain.TvSeasonSlot
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted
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

internal class SeasonSwitch(private val scope: SessionScope, entryId: String) {
    data class Token(val scope: SessionScope, val workId: String, val fileAnchor: String?, val seq: Long)
    private val selected = MutableStateFlow(entryId)
    val activeWorkId = selected.asStateFlow()
    val resolved = MutableStateFlow(DetailSource())
    val slots = MutableStateFlow<List<TvSeasonSlot>>(emptyList())
    private var seq = 0L
    var token = Token(scope, entryId, null, seq)
        private set

    fun begin(id: String, fileAnchor: String?): Token {
        token = Token(scope, id, fileAnchor, ++seq)
        resolved.value = DetailSource()
        selected.value = id
        return token
    }

    fun publish(request: Token, active: Boolean, page: DetailSource): Boolean {
        if (!accepts(request, active)) return false
        resolved.value = page
        return true
    }

    fun accepts(request: Token, active: Boolean) =
        active && request == token && selected.value == request.workId
}

internal fun seasonSlots(rows: List<LibraryItemEntity>, current: LibraryItemEntity, enabled: Boolean): List<TvSeasonSlot> {
    val members = if (enabled && !current.groupHidden && !current.tmdbId.isNullOrBlank()) {
        rows.filter { it.mediaType == MediaType.TV && it.accountId == current.accountId &&
            !it.groupHidden && it.tmdbId == current.tmdbId }
    } else emptyList()
    return LibraryGroupingEngine.buildTvSeasonSlots(
        members.takeIf { it.size >= 2 && it.any { row -> row.workId == current.workId } } ?: listOf(current)
    )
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
    private val switches = SeasonSwitch(scope, route.workId)
    val activeWorkId = switches.activeWorkId
    private val slots = switches.slots
    val seasons = slots.asStateFlow()
    private val selectedIndex = MutableStateFlow(-1)
    val activeSeasonIndex = selectedIndex.asStateFlow()
    private val work = MutableStateFlow<LibraryItemEntity?>(null)
    val activeWorkState = work.asStateFlow()
    private val collectionsState = MutableStateFlow<List<CollectionRecord>>(emptyList())
    val collections = collectionsState.asStateFlow()
    private val prompt = MutableStateFlow<TvSeasonSlot?>(null)
    val nextSeasonPrompt = prompt.asStateFlow()
    private var target = route
    private var metadataJob: Job? = null
    private val actions = SupervisorJob(viewModelScope.coroutineContext.job)
    private fun valid(token: SeasonSwitch.Token) = switches.accepts(token, active)

    private val progress = object : ProgressStorage by AccountStoreProgressStorage(store) {
        override suspend fun load(scope: SessionScope, mediaType: String, containerFid: String, fileFid: String) =
            if (linkedRoute) store.resolveFileProgress(scope, activeWorkId.value, fileFid)
            else store.getProgress(scope, mediaType, containerFid, fileFid)

        override suspend fun latestForContainer(scope: SessionScope, mediaType: String, containerFid: String) =
            if (linkedRoute) store.resolveWorkResume(scope, activeWorkId.value)
            else store.latestForContainer(scope, mediaType, containerFid)
    }
    private val coordinator = PlaybackCoordinator(
        viewModelScope, drive, PlaybackSessionEngine(sessionModel.playbackSession),
        progress, sessionModel.sessionScope
    )
    val playback = coordinator.state
    private val resolved = switches.resolved
    internal val source = resolved.asStateFlow()
    internal val restoreAnchor = combine(work, resolved, playback) { row, page, playing ->
        if (row == null || row.workId != activeWorkId.value || !active) return@combine null
        val file = playing.items.getOrNull(playing.currentIndex)?.fid?.takeIf { fid ->
            playing.containerFid == row.fid && (page.items.any { it.fid == fid } || page.seriesExtras.any { it.fid == fid })
        }
        row.detail(file ?: switches.token.fileAnchor) as? AppRoute.TvDetail
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)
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
        sessionModel.openEntry = route
        sessionModel.attachPlaybackCoordinator(coordinator)
        if (linkedRoute && route is AppRoute.TvDetail) {
            viewModelScope.launch {
                var initial = true
                combine(store.observeActiveWorks(scope, MediaType.TV), store.observePreferences(scope)) { rows, prefs ->
                    rows to prefs.groupMultiSeasonTv
                }.collect { (rows, enabled) ->
                    if (!active) return@collect
                    val current = rows.find { it.workId == activeWorkId.value }
                    work.value = current
                    slots.value = current?.let { seasonSlots(rows, it, enabled) }.orEmpty()
                    selectedIndex.value = slots.value.indexOfFirst { it.work.workId == activeWorkId.value }
                    prompt.value = prompt.value?.let { next -> slots.value.find { it.work.workId == next.work.workId } }
                    if (initial) {
                        initial = false
                        val entry = current?.detail(route.resumeFid) ?: route
                        if (route.fromSeriesGroup && route.resumeFid.isNullOrBlank() && slots.value.size > 1) {
                            recommend(entry, slots.value)
                        } else start(entry)
                    }
                }
            }
        } else {
            if (linkedRoute && route is AppRoute.MovieDetail) {
                viewModelScope.launch {
                    store.observeActiveWorks(scope, MediaType.MOVIE).collect { rows ->
                        if (active) work.value = rows.find { it.workId == activeWorkId.value }
                    }
                }
                viewModelScope.launch {
                    store.observeCollections(scope).collect { list ->
                        if (active) collectionsState.value = list.map { it.toCollectionRecord() }
                    }
                }
            }
            start(route)
        }
    }

    private fun recommend(entry: AppRoute.Detail, members: List<TvSeasonSlot>) {
        val token = switches.begin(entry.workId, null)
        sourceJob = viewModelScope.launch {
            val choice = optional {
                withContext(Dispatchers.IO) {
                    val ids = members.map { it.work.workId }
                    val history = store.resolveLatestProgressByWorkIds(scope, ids)
                    val episodes = ids.associateWith { id ->
                        val page = linkedSource(MediaType.TV, store.listWorkFiles(scope, id), emptySet(), null)
                        (page.source as? ResolvedSource.Series)?.plan?.items.orEmpty()
                    }
                    LibraryGroupingEngine.recommendTvContinuation(members, null, history, episodes)
                }
            }
            if (!valid(token)) return@launch
            val selected = slots.value.find { it.work.workId == choice?.seasonWorkId }
            start(selected?.work?.detail(choice?.fileFid) ?: entry)
        }
    }

    fun selectSeason(targetWorkId: String) {
        if (!active || targetWorkId == activeWorkId.value) return
        val slot = slots.value.find { it.work.workId == targetWorkId } ?: return
        start(slot.work.detail(), switching = true)
    }

    private fun start(entry: AppRoute.Detail, switching: Boolean = false) {
        if (!active) return
        sourceJob?.cancel()
        metadataJob?.cancel()
        actions.cancelChildren()
        val token = switches.begin(entry.workId, entry.resumeFid)
        target = entry
        prompt.value = null
        selectedIndex.value = slots.value.indexOfFirst { it.work.workId == token.workId }
        work.value = slots.value.getOrNull(selectedIndex.value)?.work
        info.value = TmdbDetail(entry.title.ifBlank { entry.rawName }, null, null, null,
            entry.posterUrl.takeUnless { linkedRoute }, emptyList(), emptyList())
        sourceJob = viewModelScope.launch {
            if (switching) {
                if (optional { coordinator.onPaused() } == null) saveFailed.value = true
                if (!valid(token)) return@launch
                coordinator.resetSelection()
            }
            if (!valid(token)) return@launch
            metadataJob = viewModelScope.launch { loadMetadata(entry, token) }
            try {
                val last = progress.latestForContainer(scope, mediaType, entry.fid)
                val resume = entry.resumeFid?.let { progress.load(scope, mediaType, entry.fid, it) }
                    ?.takeUnless { it.completed } ?: last
                val files = if (linkedRoute) store.listWorkFiles(scope, entry.workId) else emptyList()
                val page = withContext(Dispatchers.Default) {
                    when {
                        files.isNotEmpty() -> {
                            val keys = files.filter { it.role == WorkFileRole.EPISODE }
                                .associate { it.file.fileFid to it.episodeGroupKey }
                            val preferred = if (keys.isEmpty()) emptySet()
                                else store.preferredVersions(scope, entry.workId, keys)
                            val selected = token.fileAnchor?.takeIf { fid -> files.any { it.file.fileFid == fid } } ?: resume?.fileFid
                            val versions = if (selected == null) preferred
                                else preferred.filterTo(hashSetOf()) { keys[it] != keys[selected] } + selected
                            linkedSource(mediaType, files, versions, selected)
                        }
                        linkedRoute && (!entry.workId.startsWith("v1:") || store.getWork(scope, entry.workId) == null) ->
                            throw CloudError(Issue.MISSING)
                        entry.folder -> DetailSource(resolveFolder(entry, token.fileAnchor ?: resume?.fileFid))
                        else -> DetailSource(ResolvedSource.SingleFile(Entry(entry.fid, entry.rawName, false)))
                    }
                }
                if (!switches.publish(token, active, page)) return@launch
                when (val source = page.source) {
                    is ResolvedSource.SingleFile ->
                        coordinator.open(mediaType, entry.fid, page.items, initialIndex = 0, allowAutoNext = false)
                    is ResolvedSource.Series -> {
                        val extra = page.seriesExtras.firstOrNull { it.fid == token.fileAnchor }
                        if (extra != null) {
                            coordinator.open(mediaType, entry.fid, listOf(extra), 0, allowAutoNext = false)
                            return@launch
                        }
                        val anchor = token.fileAnchor?.takeIf { fid -> page.items.any { it.fid == fid } }
                        val index = page.items.indexOfFirst { it.fid == (anchor ?: resume?.fileFid) }
                        val initial = when {
                            index >= 0 -> index
                            files.isEmpty() && resume != null -> null
                            else -> 0
                        }
                        coordinator.open(MediaType.TV, entry.fid, page.items, initialIndex = initial, allowAutoNext = true)
                        if (files.isEmpty() && scope.persistent && entry.dirFid.isNotBlank()) {
                            optional {
                                store.updateActualEpisodeCount(scope, MediaType.TV, entry.dirFid, entry.fid,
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
                switches.publish(token, active, DetailSource(error = (e as? CloudError)?.issue ?: Issue.NETWORK))
            }
        }
    }

    private suspend fun resolveFolder(entry: AppRoute.Detail, lastFileFid: String?): ResolvedSource {
        val listing = sessionModel.scanCoordinator.withForegroundPriority {
            SourceResolver.listDirectoryEntries(drive, entry.fid)
        }
        // Incomplete pages cannot establish that the previous file disappeared.
        listing.interrupted?.let { throw it }
        return when (entry) {
            is AppRoute.TvDetail -> SourceResolver.resolveSeries(listing.entries, listing.subfolders)
            is AppRoute.MovieDetail -> {
                val folder = Entry(entry.fid, entry.rawName, true)
                SourceResolver.resolveMovie(folder, listing.entries + listing.subfolders, lastFileFid)
            }
        }
    }

    private suspend fun openMovie(items: List<Entry>, index: Int) {
        if (index in items.indices) {
            coordinator.open(mediaType, target.fid, items, initialIndex = index, allowAutoNext = false)
        }
    }

    private suspend fun loadMetadata(entry: AppRoute.Detail, token: SeasonSwitch.Token) {
        val cached = if (linkedRoute) optional { store.getWork(scope, entry.workId) } else null
        if (!valid(token) || linkedRoute && cached == null) return
        val effectiveType = cached?.mediaType ?: mediaType
        val cachedGenres = cached?.let {
            TmdbCatalog.genreNames(effectiveType, TmdbCatalog.parseGenreIds(it.genreIds)).take(3)
        }.orEmpty()
        if (cached != null && optional { store.listMediaSources(scope) }.orEmpty().none {
                it.sourceKey == cached.sourceKey && it.enabled && it.onlineMetadataEnabled
            }) {
            if (!valid(token)) return
            info.value = TmdbDetail(cached.title, cached.overview, cached.rating, cached.year, null, cachedGenres, emptyList())
            return
        }
        if (cached != null) {
            if (!valid(token)) return
            info.value = TmdbDetail(info.value.title, cached.overview, cached.rating, cached.year,
                cached.posterUrl ?: entry.posterUrl, cachedGenres, emptyList())
        }
        val id = cached?.tmdbId?.takeIf { it.isNotBlank() } ?: entry.tmdbId?.takeIf { it.isNotBlank() } ?: return
        val season = cached?.seasonNumber ?: (entry as? AppRoute.TvDetail)?.seasonNumber ?: 1
        val detail = optional {
            withContext(Dispatchers.IO) { sessionModel.tmdbClient.fetchDetail(effectiveType, id, season) }
        } ?: return
        if (!valid(token)) return
        if (linkedRoute) {
            val latestWork = optional { store.getWork(scope, entry.workId) } ?: return
            if (latestWork.mediaType != effectiveType || latestWork.tmdbId != id) return
            val latestSource = optional { store.listMediaSources(scope) }.orEmpty().firstOrNull {
                it.sourceKey == latestWork.sourceKey && it.enabled && it.onlineMetadataEnabled
            } ?: return
            if (effectiveType == MediaType.MOVIE &&
                latestWork.collectionLookupStatus != CollectionLookupStatus.HAS_COLLECTION
            ) {
                val col = detail.collection
                optional {
                    store.updateMovieCollectionLookup(
                        scope = scope,
                        workId = latestWork.workId,
                        expectedConfigVersion = latestSource.configVersion,
                        expectedTmdbId = id,
                        collectionId = col?.collectionId,
                        collectionName = col?.name,
                        collectionPosterUrl = col?.posterUrl,
                        collectionBackdropUrl = col?.backdropUrl,
                        status = if (col != null) CollectionLookupStatus.HAS_COLLECTION
                        else CollectionLookupStatus.NONE,
                        nowMs = System.currentTimeMillis()
                    )
                }
            }
        }
        if (!valid(token)) return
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
        val request = switches.token
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) {
                optional { store.pinWorkMediaType(scope, request.workId, targetMediaType) } == true
            }
            if (ok) sessionModel.requestMetadataEnrich()
            if (valid(request)) onDone(ok)
        }
    }

    fun reidentifyWork(onDone: (Boolean) -> Unit = {}) {
        if (!active || !linkedRoute) {
            onDone(false)
            return
        }
        val request = switches.token
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) {
                optional { store.resetWorkForReidentify(scope, request.workId) } == true
            }
            if (ok && valid(request)) {
                metadataJob?.cancel()
                info.value = TmdbDetail(info.value.title, null, null, null, null, emptyList(), emptyList())
                sessionModel.requestMetadataEnrich()
            }
            if (valid(request)) onDone(ok)
        }
    }

    fun setWorkGroupHidden(hidden: Boolean) {
        if (!active || !linkedRoute || mediaType != MediaType.TV) return
        val id = activeWorkId.value
        viewModelScope.launch { optional { store.setWorkGroupHidden(scope, id, hidden) } }
    }

    fun setMovieCollectionOverride(mode: String, customCollectionId: String? = null) {
        if (!active || !linkedRoute || mediaType != MediaType.MOVIE) return
        val id = activeWorkId.value
        viewModelScope.launch(Dispatchers.IO) {
            optional { store.setMovieCollectionOverride(scope, id, mode, customCollectionId) }
        }
    }

    fun createCustomCollectionForCurrentMovie(name: String, onDone: (String?) -> Unit = {}) {
        if (!active || !linkedRoute || mediaType != MediaType.MOVIE) {
            onDone(null)
            return
        }
        val id = activeWorkId.value
        viewModelScope.launch {
            val created = withContext(Dispatchers.IO) {
                optional { store.createCustomCollection(scope, name, listOf(id), System.currentTimeMillis()) }
            }
            onDone(created)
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
        val request = switches.token
        viewModelScope.launch(actions) {
            try {
                if (valid(request)) action()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                saveFailed.value = true
            }
        }
    }

    fun selectItem(index: Int) {
        val page = resolved.value
        prompt.value = null
        val fromExtra = page.source is ResolvedSource.Series && !playback.value.allowAutoNext
        if (index !in page.items.indices || !fromExtra && index == playback.value.currentIndex) return
        command {
            if (fromExtra) {
                coordinator.open(mediaType, target.fid, page.items, index, allowAutoNext = true)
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
        val request = switches.token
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
            coordinator.open(mediaType, target.fid, next.items, index, allowAutoNext = true)
            if (resolved.value === page) switches.publish(request, active, next)
        }
    }

    fun selectExtra(entry: Entry) {
        if (entry !in resolved.value.seriesExtras) return
        command { coordinator.open(mediaType, target.fid, listOf(entry), 0, allowAutoNext = false) }
    }

    fun selectNextEpisode() {
        val current = playback.value
        if (current.hasNextEpisode) selectItem(current.currentIndex + 1)
    }

    fun selectQuality(index: Int) = command { coordinator.selectQuality(index) }

    fun manualRetry() {
        if (resolved.value.issue != null) start(target) else command { coordinator.manualRetry() }
    }

    fun onProgressTick(positionMs: Long, durationMs: Long, playing: Boolean, foreground: Boolean, scrubbing: Boolean) =
        command { coordinator.onProgressTick(positionMs, durationMs, playing, foreground, scrubbing) }

    fun onPaused() = command { coordinator.onPaused() }
    fun dismissNextSeason() { prompt.value = null }

    fun onEnded() = command {
        val request = switches.token
        val playing = playback.value
        val last = playing.allowAutoNext && playing.items.isNotEmpty() && playing.currentIndex == playing.items.lastIndex
        coordinator.onEnded()
        if (valid(request) && last && resolved.value.source is ResolvedSource.Series) {
            val number = work.value?.seasonNumber ?: return@command
            prompt.value = slots.value.firstOrNull { number > 0 && it.seasonNumber == number + 1 }
        }
    }

    fun setFullscreen(value: Boolean) {
        if (active) fullscreenState.value = value
    }

    fun leave(onDone: () -> Unit) {
        if (!active) return
        leaving = true
        metadataJob?.cancel()
        actions.cancelChildren()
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
