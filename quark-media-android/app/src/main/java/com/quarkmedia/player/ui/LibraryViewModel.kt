package com.quarkmedia.player.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.util.UnstableApi
import com.quarkmedia.player.data.AccountStoreWorkEnrichmentStore
import com.quarkmedia.player.data.ScanMode
import com.quarkmedia.player.data.WorkEnricher
import com.quarkmedia.player.data.local.MediaSourceEntity
import com.quarkmedia.player.data.local.ResolvedResume
import com.quarkmedia.player.data.local.AccountPrefEntity
import com.quarkmedia.player.data.local.LibraryItemEntity
import com.quarkmedia.player.data.local.MediaType
import com.quarkmedia.player.data.local.SessionScope
import com.quarkmedia.player.data.local.SourceModeHint
import com.quarkmedia.player.data.local.WatchProgressEntity
import com.quarkmedia.player.data.tmdb.TmdbNameParser
import com.quarkmedia.player.domain.CloudError
import com.quarkmedia.player.domain.Drive
import com.quarkmedia.player.domain.Issue
import com.quarkmedia.player.domain.MergedPage
import com.quarkmedia.player.domain.mergePages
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
    val localOnlySourceKeys: Set<String> = emptySet(),
    val position: LibraryPosition = LibraryPosition()
) {
    val loading get() = syncing || readingCache
}

// Each search has its own viewport. Clearing it restores the original shelf, including pending rows.
private class Shelf {
    val position = LibraryPosition()
    var away = false
    var latest: List<LibraryItemEntity>? = null
        private set
    var displayed = emptyList<LibraryItemEntity>()
        private set
    var pending = 0
        private set

    fun receive(rows: List<LibraryItemEntity>) {
        latest = rows
        if (!away || displayed.isEmpty()) return applyLatest()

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
    private val refreshRequests = MutableSharedFlow<Boolean>(extraBufferCapacity = 1)
    private val visibleWorkIds = MutableStateFlow(emptyList<String>())
    private val revision = MutableStateFlow(0L)
    private var retryNoMatch = false
    private var resume: ResolvedResume? = null
    private var library = Shelf()
    private var results: Shelf? = null
    private val current get() = results ?: library

    init {
        require(MediaType.isValid(mediaType))
        viewModelScope.launch {
            combine(sessionModel.sessionScope, sessionModel.drive, ::Pair).collectLatest { (scope, drive) ->
                input.value = ""
                resume = null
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
        if (next.trim() != input.value.trim()) {
            results = if (next.isBlank()) null else Shelf()
            visibleWorkIds.value = emptyList()
            publish()
        }
        input.value = next
    }

    fun updateVisibleWorkIds(ids: List<String>) {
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

    private fun publish() {
        val shelf = current
        state.value = state.value.copy(
            items = shelf.displayed,
            readingCache = state.value.readingCache && library.latest == null,
            hasCache = library.displayed.isNotEmpty() || shelf.displayed.isNotEmpty(),
            searching = results != null && shelf.latest == null,
            pendingNewCount = shelf.pending,
            progress = resume?.record,
            recent = if (results == null) resume?.let { resolved ->
                library.latest?.firstOrNull { it.workId == resolved.work.workId }
            } else null,
            position = shelf.position
        )
    }

    private fun receiveLibrary(rows: List<LibraryItemEntity>) {
        library.receive(rows)
        publish()
        revision.value++
    }

    private suspend fun watchSearch(scope: SessionScope) {
        keyword.map { it.trim() }.distinctUntilChanged().collectLatest { query ->
            if (query.isEmpty()) return@collectLatest
            delay(150)
            // Refresh active results after a page or metadata write, without debouncing typing again.
            revision.collect {
                val target = results ?: return@collect
                val rows = try {
                    if (scope.persistent) {
                        store.searchActiveWorks(scope, mediaType, query).distinctBy { it.workId }
                    } else {
                        library.latest.orEmpty().filter {
                            it.title.contains(query, true) || it.rawName.contains(query, true)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    if (store.isCurrent(scope) && target === results && state.value.issue == null) {
                        state.value = state.value.copy(issue = Issue.NETWORK)
                    }
                    emptyList()
                }
                currentCoroutineContext().ensureActive()
                if (store.isCurrent(scope) && query == keyword.value.trim() && target === results) {
                    target.receive(rows)
                    publish()
                }
            }
        }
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
        launch { watchSearch(scope) }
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
            val relevant = sources.filter { it.enabled && (it.modeHint == mediaType || it.modeHint == SourceModeHint.AUTO) }
            val missing = relevant.firstOrNull { it.rootFid == null }
            val issue = when {
                scan.lastIssue == Issue.MISSING && missing == null && relevant.isNotEmpty() -> null
                scan.truncatedFolders > 0 && scan.lastIssue == null -> Issue.REPEAT
                else -> scan.lastIssue
            }
            val localOnly = sources.filter { !it.onlineMetadataEnabled }.mapTo(hashSetOf()) { it.sourceKey }
            Pair(Triple(scan.running, issue, (missing ?: relevant.firstOrNull())?.displayName.orEmpty()), localOnly)
        }.collect { (status, localOnly) ->
            val (running, issue, name) = status
            if (store.isCurrent(scope)) {
                state.value = state.value.copy(
                    syncing = running,
                    issue = issue,
                    folderName = name,
                    localOnlySourceKeys = localOnly
                )
            }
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
