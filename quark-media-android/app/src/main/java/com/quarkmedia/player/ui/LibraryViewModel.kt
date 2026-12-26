package com.quarkmedia.player.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.util.UnstableApi
import com.quarkmedia.player.data.AccountScanState
import com.quarkmedia.player.data.AccountStoreWorkEnrichmentStore
import com.quarkmedia.player.data.ScanMode
import com.quarkmedia.player.data.WorkEnricher
import com.quarkmedia.player.data.local.AccountPrefEntity
import com.quarkmedia.player.data.local.LibraryItemEntity
import com.quarkmedia.player.data.local.MediaSourceEntity
import com.quarkmedia.player.data.local.MediaType
import com.quarkmedia.player.data.local.ResolvedResume
import com.quarkmedia.player.data.local.SessionScope
import com.quarkmedia.player.data.local.SourceModeHint
import com.quarkmedia.player.data.local.WatchProgressEntity
import com.quarkmedia.player.data.tmdb.TmdbNameParser
import com.quarkmedia.player.domain.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal class LibraryPosition {
    var index = 0
    var offset = 0
    var firstWorkId: String? = null
}

internal data class LibraryUiState(
    val generation: Long = -1,
    val guest: Boolean = false,
    val folderName: String = "",
    val syncing: Boolean = true,
    val readingCache: Boolean = false,
    val issue: Issue? = null,
    val items: List<LibraryItemEntity> = emptyList(),
    val hasCache: Boolean = false,
    val searching: Boolean = false,
    val pendingNewCount: Int = 0,
    val recent: LibraryItemEntity? = null,
    val progress: WatchProgressEntity? = null,
    val onlineAllowedSourceKeys: Set<String> = emptySet(),
    val filter: LibraryFilterState = LibraryFilterState(),
    val facets: LibraryFacets = LibraryFacets(),
    val scanState: AccountScanState = AccountScanState(),
    val position: LibraryPosition = LibraryPosition()
) {
    val loading get() = syncing || readingCache
}

// Each search/filter session has its own viewport. Clearing it restores the original shelf.
private class Shelf {
    val position = LibraryPosition()
    var away = false
    var latest: List<LibraryItemEntity>? = null
        private set
    var displayed = emptyList<LibraryItemEntity>()
        private set
    var pending = 0
        private set

    fun receive(rows: List<LibraryItemEntity>, immediate: Boolean = false) {
        latest = rows
        if (immediate || !away || displayed.isEmpty()) return applyLatest()

        // Preserve order for visible cards, but remove hidden and merged works immediately.
        val remaining = rows.associateByTo(hashMapOf()) { it.workId }
        displayed = displayed.mapNotNull { remaining.remove(it.workId) }
        if (displayed.isEmpty()) return applyLatest()
        pending = remaining.size
    }

    fun applyLatest() {
        displayed = latest.orEmpty()
        pending = 0
    }
}

@OptIn(FlowPreview::class)
@UnstableApi
class LibraryViewModel(
    private val sessionModel: AppSessionViewModel,
    private val mediaType: String
) : ViewModel() {
    private val store = sessionModel.accountStore
    private val state = MutableStateFlow(LibraryUiState())
    internal val uiState = state.asStateFlow()
    private val input = MutableStateFlow("")
    val keyword: StateFlow<String> = input.asStateFlow()
    private val filterFlow = MutableStateFlow(LibraryFilterState())
    private val refreshRequests = MutableSharedFlow<Boolean>(extraBufferCapacity = 1)
    private val visibleWorkIds = MutableStateFlow(emptyList<String>())
    private val revision = MutableStateFlow(0L)
    private var retryNoMatch = false
    private var resume: ResolvedResume? = null
    private var rawLibrary: List<LibraryItemEntity> = emptyList()
    private var rawLoaded: Boolean = false
    private var activeSources: List<MediaSourceEntity> = emptyList()
    private var cachedFacets: LibraryFacets = LibraryFacets()
    private var library = Shelf()
    private var results: Shelf? = null
    private val current get() = results ?: library

    init {
        require(MediaType.isValid(mediaType))
        viewModelScope.launch {
            combine(sessionModel.sessionScope, sessionModel.drive, ::Pair).collectLatest { (scope, drive) ->
                input.value = ""
                filterFlow.value = LibraryFilterState()
                resume = null
                rawLibrary = emptyList()
                rawLoaded = false
                activeSources = emptyList()
                cachedFacets = LibraryFacets()
                retryNoMatch = false
                visibleWorkIds.value = emptyList()
                library = Shelf()
                results = null
                state.value = LibraryUiState(position = library.position)
                if (scope != null && drive != null && store.isCurrent(scope)) {
                    state.value = state.value.copy(generation = scope.generation, guest = !scope.persistent)
                    watchSession(scope, drive)
                }
            }
        }
    }

    fun onShown() {
        requestScan(ScanMode.QUICK)
    }

    fun refresh() {
        applyPending()
        if (state.value.issue != Issue.SESSION) requestScan(ScanMode.ROUTINE)
    }

    private fun requestScan(mode: ScanMode) {
        val scope = sessionModel.sessionScope.value ?: return
        val drive = sessionModel.drive.value ?: return
        if (scope.persistent) {
            if (mode == ScanMode.ROUTINE) retryNoMatch = true
            sessionModel.scanCoordinator.requestScan(scope, drive, mode)
        } else if (mode == ScanMode.ROUTINE && !state.value.loading) {
            refreshRequests.tryEmit(true)
        }
    }

    fun changeKeyword(value: String) {
        val next = value.take(120)
        val trimmedChanged = next.trim() != input.value.trim()
        input.value = next
        if (trimmedChanged) {
            syncResultShelf(resetViewport = true)
            publish()
        }
    }

    fun toggleQuickGenre(genreId: Int) {
        val currentFilter = filterFlow.value
        val nextGenres = if (genreId in currentFilter.selectedGenreIds) {
            currentFilter.selectedGenreIds - genreId
        } else {
            currentFilter.selectedGenreIds + genreId
        }
        updateFilter(currentFilter.copy(selectedGenreIds = nextGenres), resetViewport = true)
    }

    fun clearQuickGenres() {
        val currentFilter = filterFlow.value
        if (currentFilter.selectedGenreIds.isEmpty()) return
        updateFilter(currentFilter.copy(selectedGenreIds = emptySet()), resetViewport = true)
    }

    fun applyFilter(next: LibraryFilterState) {
        updateFilter(next.copy(sortBy = filterFlow.value.sortBy), resetViewport = true)
    }

    fun clearRegion() = updateFilter(filterFlow.value.copy(selectedRegion = null), resetViewport = true)
    fun clearYear() = updateFilter(filterFlow.value.copy(selectedYear = null), resetViewport = true)
    fun clearMinRating() = updateFilter(filterFlow.value.copy(minRating = null), resetViewport = true)
    fun clearSource() = updateFilter(filterFlow.value.copy(selectedSourceKey = null), resetViewport = true)
    fun clearMatchFilter() = updateFilter(filterFlow.value.copy(matchFilter = MatchFilter.ALL), resetViewport = true)

    fun clearFiltersOnly() {
        val next = filterFlow.value.clearFiltersKeepingSort()
        if (next != filterFlow.value) updateFilter(next, resetViewport = true)
    }

    fun showAll() {
        input.value = ""
        filterFlow.value = LibraryFilterState()
        results = null
        visibleWorkIds.value = emptyList()
        recomputeUnfilteredImmediate()
        publish()
    }

    fun changeSort(sort: LibrarySort) {
        val currentFilter = filterFlow.value
        if (currentFilter.sortBy == sort) return
        val next = currentFilter.copy(sortBy = sort)
        filterFlow.value = next
        if (results == null) {
            recomputeUnfilteredImmediate()
        }
        publish()
    }

    fun previewCount(draft: LibraryFilterState): Int =
        LibraryFilterEngine.countMatches(rawLibrary, input.value, draft)

    private fun updateFilter(next: LibraryFilterState, resetViewport: Boolean) {
        filterFlow.value = next
        syncResultShelf(resetViewport = resetViewport)
        if (results == null) {
            recomputeUnfilteredImmediate()
        }
        publish()
    }

    private fun syncResultShelf(resetViewport: Boolean) {
        val hasQuery = input.value.isNotBlank() || filterFlow.value.hasFilters
        results = when {
            !hasQuery -> null
            resetViewport || results == null -> Shelf()
            else -> results
        }
        visibleWorkIds.value = emptyList()
    }

    private fun recomputeUnfilteredImmediate() {
        if (!rawLoaded) return
        val sorted = LibraryFilterEngine.apply(rawLibrary, "", LibraryFilterState(sortBy = filterFlow.value.sortBy))
        library.receive(sorted, immediate = true)
    }

    fun updateVisibleWorkIds(ids: List<String>) {
        // Keep filtering/sorting strictly local without waking background TMDB enrichment.
        if (input.value.isNotBlank() || filterFlow.value.hasFilters) return
        visibleWorkIds.value = ids.distinct()
    }

    fun onScrollChanged(isScrolledAwayFromTop: Boolean) {
        val shelf = current
        if (shelf.away == isScrolledAwayFromTop) return
        shelf.away = isScrolledAwayFromTop
        if (!shelf.away) applyPending()
    }

    fun applyPending() {
        current.applyLatest()
        publish()
    }

    fun pinWorkMediaType(workId: String, targetMediaType: String) {
        val scope = sessionModel.sessionScope.value ?: return
        if (!scope.persistent) return
        viewModelScope.launch(Dispatchers.IO) {
            if (store.pinWorkMediaType(scope, workId, targetMediaType)) {
                sessionModel.requestMetadataEnrich()
            }
        }
    }

    fun reidentifyWork(workId: String) {
        val scope = sessionModel.sessionScope.value ?: return
        if (!scope.persistent) return
        viewModelScope.launch(Dispatchers.IO) {
            if (store.resetWorkForReidentify(scope, workId)) {
                sessionModel.requestMetadataEnrich()
            }
        }
    }

    private fun publish() {
        val shelf = current
        val activeFilter = filterFlow.value
        val showResume = input.value.isBlank() && !activeFilter.hasFilters
        state.value = state.value.copy(
            items = shelf.displayed,
            readingCache = state.value.readingCache && !rawLoaded,
            hasCache = rawLibrary.isNotEmpty() || library.displayed.isNotEmpty() || shelf.displayed.isNotEmpty(),
            searching = results != null && shelf.latest == null,
            pendingNewCount = shelf.pending,
            progress = resume?.record,
            recent = if (showResume) resume?.let { resolved ->
                rawLibrary.firstOrNull { it.workId == resolved.work.workId }
            } else null,
            filter = activeFilter,
            facets = cachedFacets,
            position = shelf.position
        )
    }

    private fun refreshFacets() {
        cachedFacets = LibraryFilterEngine.extractFacets(rawLibrary, mediaType, activeSources)
    }

    private fun receiveLibrary(rows: List<LibraryItemEntity>) {
        rawLibrary = rows
        rawLoaded = true
        refreshFacets()
        val sorted = LibraryFilterEngine.apply(rows, "", LibraryFilterState(sortBy = filterFlow.value.sortBy))
        library.receive(sorted)
        publish()
        revision.value++
    }

    private suspend fun watchFiltered(scope: SessionScope) {
        val debouncedKeyword = keyword
            .map { it.trim() }
            .distinctUntilChanged()
            .debounce { if (it.isEmpty()) 0L else 150L }

        combine(debouncedKeyword, filterFlow, revision) { query, filter, _ ->
            query to filter
        }.collectLatest { (query, filter) ->
            if (query.isEmpty() && !filter.hasFilters) return@collectLatest
            val target = results ?: return@collectLatest
            val snapshot = rawLibrary
            val rows = withContext(Dispatchers.Default) {
                LibraryFilterEngine.apply(snapshot, query, filter)
            }
            currentCoroutineContext().ensureActive()
            if (store.isCurrent(scope) && query == keyword.value.trim() && filter == filterFlow.value && target === results) {
                target.receive(rows)
                publish()
            }
        }
    }

    private suspend fun watchEnrichment(scope: SessionScope) {
        val vault = sessionModel.secretVault
        var lastTokenRev = vault.tmdbTokenRevision.value
        var lastSignal = sessionModel.enrichSignal.value
        val enricher = WorkEnricher(AccountStoreWorkEnrichmentStore(store), sessionModel.tmdbClient)
        val triggers = combine(
            vault.tmdbTokenConfigured,
            vault.tmdbTokenRevision,
            sessionModel.enrichSignal,
            sessionModel.scanCoordinator.state.map { it.running }.distinctUntilChanged()
        ) { configured, tokenRev, signal, scanning ->
            if (!configured || scanning) null else tokenRev to signal
        }
        combine(
            store.observeMediaSources(scope),
            visibleWorkIds,
            triggers
        ) { sources, visible, trigger ->
            if (trigger == null) null else Triple(sources, visible, trigger)
        }.collectLatest { request ->
            if (request == null) return@collectLatest
            delay(220)
            val (sources, visible, trigger) = request
            val (tokenRev, signal) = trigger
            val force = retryNoMatch || tokenRev != lastTokenRev || signal != lastSignal
            lastTokenRev = tokenRev
            lastSignal = signal
            retryNoMatch = false
            for (source in sources.filter { it.enabled && it.onlineMetadataEnabled && it.rootFid != null }) {
                if (!store.isCurrent(scope)) break
                try {
                    withContext(Dispatchers.IO) {
                        enricher.enrichSource(scope, source, mediaType, visible, forceRetry = force)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Artwork failures must not replace the scanner's status.
                }
            }
        }
    }

    private suspend fun watchSession(scope: SessionScope, drive: Drive) = coroutineScope {
        launch { watchFiltered(scope) }
        if (!scope.persistent) {
            val prefs = AccountPrefEntity("")
            val name = if (mediaType == MediaType.TV) prefs.tvDirName else prefs.movieDirName
            refreshRequests.onStart { emit(false) }.collect {
                state.value = state.value.copy(syncing = true, issue = null, folderName = name)
                val issue = try {
                    val rows = withContext(Dispatchers.IO) { guestPage(drive, name) }
                    if (!store.isCurrent(scope)) return@collect
                    receiveLibrary(rows)
                    null
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    (e as? CloudError)?.issue ?: Issue.NETWORK
                }
                if (store.isCurrent(scope)) state.value = state.value.copy(syncing = false, issue = issue)
            }
            return@coroutineScope
        }

        state.value = state.value.copy(readingCache = true)
        launch { watchEnrichment(scope) }
        launch {
            store.observeHomeResume(scope, mediaType).catch { emit(null) }.collect {
                if (store.isCurrent(scope)) {
                    resume = it
                    publish()
                }
            }
        }
        launch {
            store.observeActiveWorks(scope, mediaType).catch {
                state.value = state.value.copy(readingCache = false, issue = Issue.NETWORK)
            }.collect { rows ->
                if (store.isCurrent(scope)) receiveLibrary(rows)
            }
        }
        combine(sessionModel.scanCoordinator.state, store.observeMediaSources(scope)) { scan, sources ->
            scan to sources
        }.collect { (scan, sources) ->
            if (!store.isCurrent(scope)) return@collect
            activeSources = sources
            val enabledKeys = sources.filter { it.enabled }.mapTo(hashSetOf()) { it.sourceKey }
            val currentSourceFilter = filterFlow.value.selectedSourceKey
            if (currentSourceFilter != null && currentSourceFilter !in enabledKeys) {
                updateFilter(filterFlow.value.copy(selectedSourceKey = null), resetViewport = true)
            }
            val relevant = sources.filter { it.enabled && (it.modeHint == mediaType || it.modeHint == SourceModeHint.AUTO) }
            val missing = relevant.firstOrNull { it.rootFid == null }
            val issue = when {
                scan.lastIssue == Issue.MISSING && missing == null && relevant.isNotEmpty() -> null
                scan.truncatedFolders > 0 && scan.lastIssue == null -> Issue.REPEAT
                else -> scan.lastIssue
            }
            val onlineAllowed = sources
                .filter { it.enabled && it.onlineMetadataEnabled }
                .mapTo(hashSetOf()) { it.sourceKey }
            refreshFacets()
            state.value = state.value.copy(
                syncing = scan.running,
                issue = issue,
                folderName = (missing ?: relevant.firstOrNull())?.displayName.orEmpty(),
                onlineAllowedSourceKeys = onlineAllowed,
                scanState = scan,
                facets = cachedFacets
            )
        }
    }

    private suspend fun guestPage(drive: Drive, name: String): List<LibraryItemEntity> {
        var root = MergedPage(emptyList(), emptySet(), true)
        var page = 1
        while (root.more) {
            root = mergePages(root.items, root.seenRawFids, drive.list("0", page++))
            val dir = root.items.firstOrNull { it.folder && it.name == name } ?: continue
            return drive.list(dir.fid, 1).items.map { item ->
                val parsed = TmdbNameParser.parseLibraryTitle(item.name)
                LibraryItemEntity(
                    accountId = "", mediaType = mediaType, dirFid = dir.fid, fid = item.fid,
                    title = parsed.title, rawName = item.name, folder = item.folder,
                    fileType = if (item.folder) 0 else 1, sizeBytes = item.bytes, updatedAt = item.updatedAt,
                    syncBatchId = 0L, seasonNumber = parsed.seasonNumber
                )
            }.sortedWith(compareByDescending<LibraryItemEntity> { it.updatedAt }.thenBy { it.fid })
        }
        throw CloudError(Issue.MISSING)
    }
}
