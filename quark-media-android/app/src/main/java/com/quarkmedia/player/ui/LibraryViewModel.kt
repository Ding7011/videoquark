package com.quarkmedia.player.ui

import com.quarkmedia.player.data.local.toGroupingHints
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
    var firstCardKey: String? = null
}

internal data class LibraryUiState(
    val generation: Long = -1,
    val guest: Boolean = false,
    val folderName: String = "",
    val syncing: Boolean = true,
    val readingCache: Boolean = false,
    val issue: Issue? = null,
    val cards: List<LibraryDisplayCard> = emptyList(),
    val matchedCollections: List<LibraryDisplayCard.MovieCollectionGroup> = emptyList(),
    val collections: List<CollectionRecord> = emptyList(),
    val items: List<LibraryItemEntity> = emptyList(),
    val allItems: List<LibraryItemEntity> = emptyList(),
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

private const val INLINE_FILTER_LIMIT = 2000

// Each search/filter session has its own viewport. Clearing it restores the original shelf.
internal fun expandVisibleCards(cards: List<LibraryDisplayCard>, keys: List<String>): List<String> {
    val byKey = cards.associateBy { it.cardKey }
    return keys.flatMap { byKey[it]?.memberWorkIds.orEmpty() }.distinct()
}

internal class Shelf {
    var cards = emptyList<LibraryDisplayCard>()
        private set
    var matchedCollections = emptyList<LibraryDisplayCard.MovieCollectionGroup>()
        private set

    fun project(
        type: String,
        filter: LibraryFilterState,
        expanded: Boolean,
        online: Set<String>,
        group: Boolean,
        groupMovies: Boolean = false,
        collections: Map<String, CollectionRecord> = emptyMap(),
        query: String = "",
        allRows: List<LibraryItemEntity> = displayed
    ) {
        val rows = displayed
        // The result shelf already applied the debounced query and all filters to individual works.
        if (expanded) {
            cards = rows.map { LibraryDisplayCard.SingleWork(it) }
            val trimmed = query.trim()
            matchedCollections = if (
                type == MediaType.MOVIE &&
                trimmed.isNotEmpty() &&
                !filter.hasFilters &&
                groupMovies &&
                collections.isNotEmpty()
            ) {
                LibraryGroupingEngine.buildDisplayShelf(
                    activeWorks = allRows,
                    mediaType = MediaType.MOVIE,
                    keyword = trimmed,
                    filter = filter,
                    onlineAllowedSourceKeys = online,
                    groupMultiSeasonTv = group,
                    groupMovieCollections = groupMovies,
                    hintsByWorkId = allRows.associate { it.workId to it.toGroupingHints() },
                    collectionsById = collections
                ).matchedCollections
            } else {
                emptyList()
            }
            return
        }
        matchedCollections = emptyList()
        val groupActive = (type == MediaType.TV && group) ||
            (type == MediaType.MOVIE && groupMovies && collections.isNotEmpty())
        val next = if (!groupActive) {
            rows.map { LibraryDisplayCard.SingleWork(it) }
        } else {
            LibraryGroupingEngine.buildDisplayShelf(
                activeWorks = rows,
                mediaType = type,
                keyword = "",
                filter = filter,
                onlineAllowedSourceKeys = online,
                groupMultiSeasonTv = group,
                groupMovieCollections = groupMovies,
                hintsByWorkId = rows.associate { it.workId to it.toGroupingHints() },
                collectionsById = collections
            ).cards
        }
        cards = if (!away || pending == 0 && displayed === latest) next else {
            val order = cards.mapIndexed { i, card -> card.cardKey to i }.toMap()
            next.sortedBy { order[it.cardKey] ?: Int.MAX_VALUE }
        }
    }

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
internal class LibraryShelfController(
    private val inlineFilterLimit: Int = INLINE_FILTER_LIMIT
) {
    val input = MutableStateFlow("")
    val filterFlow = MutableStateFlow(LibraryFilterState())
    private val revision = MutableStateFlow(0L)
    var rawLibrary: List<LibraryItemEntity> = emptyList()
        private set
    var rawLoaded: Boolean = false
        private set
    var library = Shelf()
        private set
    var results: Shelf? = null
        private set

    val current: Shelf get() = results ?: library
    val searching: Boolean get() = results != null && current.latest == null

    fun reset() {
        results = null
        library = Shelf()
        input.value = ""
        filterFlow.value = LibraryFilterState()
        rawLibrary = emptyList()
        rawLoaded = false
    }

    fun receiveLibrary(rows: List<LibraryItemEntity>) {
        rawLibrary = rows
        rawLoaded = true
        val sorted = LibraryFilterEngine.apply(rows, "", LibraryFilterState(sortBy = filterFlow.value.sortBy))
        library.receive(sorted)
        revision.value++
    }

    fun changeKeyword(value: String): Boolean {
        val next = value.take(120)
        val trimmedChanged = next.trim() != input.value.trim()
        if (trimmedChanged) {
            val hasQuery = next.isNotBlank() || filterFlow.value.hasFilters
            // Create or clear the result shelf BEFORE emitting to StateFlow so synchronous
            // Dispatchers.Main.immediate collectors never see a stale or null shelf.
            syncResultShelf(hasQuery = hasQuery, resetViewport = true)
            if (results != null && next.isBlank() && rawLoaded && rawLibrary.size <= inlineFilterLimit) {
                val rows = LibraryFilterEngine.apply(rawLibrary, "", filterFlow.value)
                results?.receive(rows, immediate = true)
            }
        }
        input.value = next
        if (trimmedChanged && results == null) {
            recomputeUnfilteredImmediate()
        }
        return trimmedChanged
    }

    fun updateFilter(next: LibraryFilterState, resetViewport: Boolean): Boolean {
        val hasQuery = input.value.isNotBlank() || next.hasFilters
        if (next == filterFlow.value && (results != null) == hasQuery) return false
        syncResultShelf(hasQuery = hasQuery, resetViewport = resetViewport)
        if (results != null && rawLoaded && rawLibrary.size <= inlineFilterLimit) {
            val rows = LibraryFilterEngine.apply(rawLibrary, input.value.trim(), next)
            results?.receive(rows, immediate = true)
        }
        filterFlow.value = next
        if (results == null) {
            recomputeUnfilteredImmediate()
        }
        return true
    }

    fun changeSort(sort: LibrarySort): Boolean {
        val currentFilter = filterFlow.value
        if (currentFilter.sortBy == sort) return false
        val next = currentFilter.copy(sortBy = sort)
        if (results != null && rawLoaded && rawLibrary.size <= inlineFilterLimit) {
            val rows = LibraryFilterEngine.apply(rawLibrary, input.value.trim(), next)
            results?.receive(rows, immediate = true)
        }
        filterFlow.value = next
        if (results == null) {
            recomputeUnfilteredImmediate()
        }
        return true
    }

    fun showAll() {
        results = null
        input.value = ""
        filterFlow.value = LibraryFilterState()
        recomputeUnfilteredImmediate()
    }

    fun previewCount(draft: LibraryFilterState): Int =
        LibraryFilterEngine.countMatches(rawLibrary, input.value, draft)

    suspend fun watchFiltered(
        isCurrent: () -> Boolean,
        computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
        onPublished: () -> Unit
    ) {
        val debouncedKeyword = input
            .map { it.trim() }
            .distinctUntilChanged()
            .debounce { if (it.isEmpty()) 0L else 150L }

        combine(debouncedKeyword, filterFlow, revision) { query, filter, _ ->
            query to filter
        }.collectLatest { (query, filter) ->
            if (query.isEmpty() && !filter.hasFilters) return@collectLatest
            val target = results ?: return@collectLatest
            val snapshot = rawLibrary
            val rows = withContext(computeDispatcher) {
                LibraryFilterEngine.apply(snapshot, query, filter)
            }
            currentCoroutineContext().ensureActive()
            if (isCurrent() && query == input.value.trim() && filter == filterFlow.value && target === results) {
                target.receive(rows)
                onPublished()
            }
        }
    }

    private fun syncResultShelf(hasQuery: Boolean, resetViewport: Boolean) {
        results = when {
            !hasQuery -> null
            resetViewport || results == null -> Shelf()
            else -> results
        }
    }

    private fun recomputeUnfilteredImmediate() {
        if (!rawLoaded) return
        val sorted = LibraryFilterEngine.apply(rawLibrary, "", LibraryFilterState(sortBy = filterFlow.value.sortBy))
        library.receive(sorted, immediate = true)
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
    internal val uiState = combine(state, sessionModel.activeSessionState) { ui, session ->
        if (session.authState == SessionAuthState.Verified) ui
        else ui.copy(syncing = false, scanState = AccountScanState(),
            issue = if (session.authState == SessionAuthState.Expired) Issue.SESSION else null)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, state.value)
    private val shelf = LibraryShelfController()
    val keyword: StateFlow<String> = shelf.input.asStateFlow()
    private val refreshRequests = MutableSharedFlow<Boolean>(extraBufferCapacity = 1)
    private val visibleWorkIds = MutableStateFlow(emptyList<String>())
    private var groupTv = false
    private var groupMovies = false
    private var collectionsById: Map<String, CollectionRecord> = emptyMap()
    private var retryNoMatch = false
    private var resume: ResolvedResume? = null
    private var activeSources: List<MediaSourceEntity> = emptyList()
    private var cachedFacets: LibraryFacets = LibraryFacets()

    init {
        require(MediaType.isValid(mediaType))
        viewModelScope.launch {
            sessionModel.activeSessionState.distinctUntilChangedBy { it.scope }.collectLatest { snapshot ->
                val scope = snapshot.scope
                shelf.reset()
                groupTv = false
                groupMovies = false
                collectionsById = emptyMap()
                resume = null
                activeSources = emptyList()
                cachedFacets = LibraryFacets()
                retryNoMatch = false
                visibleWorkIds.value = emptyList()
                state.value = LibraryUiState(position = shelf.library.position)
                if (scope != null && store.isCurrent(scope)) {
                    groupTv = scope.persistent
                    groupMovies = scope.persistent
                    state.value = state.value.copy(generation = scope.generation, guest = !scope.persistent)
                    watchSession(scope, snapshot.verifiedDrive)
                }
            }
        }
    }

    fun onShown() {
        sessionModel.requestQuickScan()
    }

    fun refresh() {
        applyPending()
        if (state.value.issue != Issue.SESSION) requestScan(ScanMode.ROUTINE)
    }

    private fun requestScan(mode: ScanMode) {
        val session = sessionModel.activeSessionState.value
        val scope = session.scope ?: return
        if (session.verifiedDrive == null) return
        if (scope.persistent) {
            if (mode == ScanMode.ROUTINE) retryNoMatch = true
            sessionModel.requestScan(scope, mode)
        } else if (mode == ScanMode.ROUTINE && !state.value.loading) {
            refreshRequests.tryEmit(true)
        }
    }

    fun changeKeyword(value: String) {
        if (shelf.changeKeyword(value)) {
            visibleWorkIds.value = emptyList()
            publish()
        }
    }

    fun toggleQuickGenre(genreId: Int) {
        updateFilter(shelf.filterFlow.value.toggleExclusiveGenre(genreId), resetViewport = true)
    }

    fun clearQuickGenres() {
        val currentFilter = shelf.filterFlow.value
        if (currentFilter.selectedGenreIds.isEmpty()) return
        updateFilter(currentFilter.copy(selectedGenreIds = emptySet()), resetViewport = true)
    }

    fun applyFilter(next: LibraryFilterState) {
        updateFilter(next.copy(sortBy = shelf.filterFlow.value.sortBy), resetViewport = true)
    }

    fun clearRegion() = updateFilter(shelf.filterFlow.value.copy(selectedRegion = null), resetViewport = true)
    fun clearYear() = updateFilter(shelf.filterFlow.value.copy(selectedYear = null), resetViewport = true)
    fun clearMinRating() = updateFilter(shelf.filterFlow.value.copy(minRating = null), resetViewport = true)
    fun clearSource() = updateFilter(shelf.filterFlow.value.copy(selectedSourceKey = null), resetViewport = true)
    fun clearMatchFilter() = updateFilter(shelf.filterFlow.value.copy(matchFilter = MatchFilter.ALL), resetViewport = true)

    fun clearFiltersOnly() {
        val next = shelf.filterFlow.value.clearFiltersKeepingSort()
        if (next != shelf.filterFlow.value) updateFilter(next, resetViewport = true)
    }

    fun showAll() {
        shelf.showAll()
        visibleWorkIds.value = emptyList()
        publish()
    }

    fun changeSort(sort: LibrarySort) {
        if (shelf.changeSort(sort)) {
            publish()
        }
    }

    fun previewCount(draft: LibraryFilterState): Int = shelf.previewCount(draft)

    private fun updateFilter(next: LibraryFilterState, resetViewport: Boolean) {
        if (shelf.updateFilter(next, resetViewport)) {
            visibleWorkIds.value = emptyList()
            publish()
        }
    }

    fun setWorkGroupHidden(workId: String, hidden: Boolean) {
        val scope = sessionModel.sessionScope.value ?: return
        if (scope.persistent) viewModelScope.launch(Dispatchers.IO) {
            store.setWorkGroupHidden(scope, workId, hidden)
        }
    }

    fun setMovieCollectionOverride(workId: String, mode: String, customCollectionId: String? = null) {
        val scope = sessionModel.sessionScope.value ?: return
        if (!scope.persistent) return
        viewModelScope.launch(Dispatchers.IO) {
            store.setMovieCollectionOverride(scope, workId, mode, customCollectionId)
        }
    }

    fun createCustomCollection(name: String, initialWorkIds: Collection<String>, onDone: (String?) -> Unit = {}) {
        val scope = sessionModel.sessionScope.value ?: run { onDone(null); return }
        if (!scope.persistent) {
            onDone(null)
            return
        }
        viewModelScope.launch {
            val created = withContext(Dispatchers.IO) {
                store.createCustomCollection(scope, name, initialWorkIds, System.currentTimeMillis())
            }
            onDone(created)
        }
    }

    fun renameCollection(collectionId: String, displayNameOverride: String?) {
        val scope = sessionModel.sessionScope.value ?: return
        if (!scope.persistent) return
        viewModelScope.launch(Dispatchers.IO) {
            store.renameCollection(scope, collectionId, displayNameOverride)
        }
    }

    fun setCollectionCollapsed(collectionId: String, collapsed: Boolean) {
        val scope = sessionModel.sessionScope.value ?: return
        if (!scope.persistent) return
        viewModelScope.launch(Dispatchers.IO) {
            store.setCollectionCollapsed(scope, collectionId, collapsed)
        }
    }

    fun dissolveCustomCollection(collectionId: String) {
        val scope = sessionModel.sessionScope.value ?: return
        if (!scope.persistent) return
        viewModelScope.launch(Dispatchers.IO) {
            store.dissolveCustomCollection(scope, collectionId)
        }
    }

    fun updateVisibleCardKeys(keys: List<String>) {
        // Keep filtering/sorting strictly local without waking background TMDB enrichment.
        if (shelf.input.value.isNotBlank() || shelf.filterFlow.value.hasFilters) return
        val ids = expandVisibleCards(state.value.cards, keys)
        val recent = state.value.recent?.workId?.takeIf { "work:$it" in keys }
        visibleWorkIds.value = (ids + listOfNotNull(recent)).distinct()
    }

    fun onScrollChanged(isScrolledAwayFromTop: Boolean) {
        val activeShelf = shelf.current
        if (activeShelf.away == isScrolledAwayFromTop) return
        activeShelf.away = isScrolledAwayFromTop
        if (!activeShelf.away) applyPending()
    }

    fun applyPending() {
        shelf.current.applyLatest()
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
        val activeShelf = shelf.current
        val activeFilter = shelf.filterFlow.value
        val showResume = shelf.input.value.isBlank() && !activeFilter.hasFilters
        activeShelf.project(
            type = mediaType,
            filter = activeFilter,
            expanded = !showResume,
            online = state.value.onlineAllowedSourceKeys,
            group = groupTv,
            groupMovies = groupMovies,
            collections = collectionsById,
            query = shelf.input.value,
            allRows = shelf.rawLibrary
        )
        state.value = state.value.copy(
            cards = activeShelf.cards,
            matchedCollections = activeShelf.matchedCollections,
            collections = collectionsById.values.sortedBy { it.effectiveName },
            items = activeShelf.displayed,
            allItems = shelf.rawLibrary,
            readingCache = state.value.readingCache && !shelf.rawLoaded,
            hasCache = shelf.rawLibrary.isNotEmpty() || shelf.library.displayed.isNotEmpty() || activeShelf.displayed.isNotEmpty(),
            searching = shelf.searching,
            pendingNewCount = activeShelf.pending,
            progress = resume?.record,
            recent = if (showResume) resume?.let { resolved ->
                shelf.rawLibrary.firstOrNull { it.workId == resolved.work.workId }
            } else null,
            filter = activeFilter,
            facets = cachedFacets,
            position = activeShelf.position
        )
    }

    private fun refreshFacets() {
        cachedFacets = LibraryFilterEngine.extractFacets(shelf.rawLibrary, mediaType, activeSources)
    }

    private fun receiveLibrary(rows: List<LibraryItemEntity>) {
        shelf.receiveLibrary(rows)
        refreshFacets()
        publish()
    }

    private suspend fun watchFiltered(scope: SessionScope) {
        shelf.watchFiltered(isCurrent = { store.isCurrent(scope) }, onPublished = ::publish)
    }

    private suspend fun watchEnrichment(scope: SessionScope) {
        val vault = sessionModel.secretVault
        var lastTokenRev = vault.tmdbTokenRevision.value
        var lastSignal = 0L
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

    private suspend fun watchSession(scope: SessionScope, drive: Drive?) = coroutineScope {
        launch { watchFiltered(scope) }
        if (!scope.persistent) {
            if (drive == null) return@coroutineScope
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
            store.observePreferences(scope).collect { prefs ->
                if (!store.isCurrent(scope)) return@collect
                val tvChanged = groupTv != prefs.groupMultiSeasonTv
                val movieChanged = groupMovies != prefs.groupMovieCollections
                val movieTurnedOn = !groupMovies && prefs.groupMovieCollections
                if (tvChanged || movieChanged) {
                    groupTv = prefs.groupMultiSeasonTv
                    groupMovies = prefs.groupMovieCollections
                    publish()
                    if (movieTurnedOn && mediaType == MediaType.MOVIE) {
                        sessionModel.requestMetadataEnrich()
                    }
                }
            }
        }
        if (mediaType == MediaType.MOVIE) {
            launch {
                store.observeCollections(scope).collect { list ->
                    if (!store.isCurrent(scope)) return@collect
                    collectionsById = list.associate { it.collectionId to it.toCollectionRecord() }
                    publish()
                }
            }
        }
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
            val currentSourceFilter = shelf.filterFlow.value.selectedSourceKey
            if (currentSourceFilter != null && currentSourceFilter !in enabledKeys) {
                updateFilter(shelf.filterFlow.value.copy(selectedSourceKey = null), resetViewport = true)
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
            publish()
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
