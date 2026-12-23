package com.quarkmedia.player.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.util.UnstableApi
import com.quarkmedia.player.data.SyncOutcome
import com.quarkmedia.player.data.local.AccountPrefEntity
import com.quarkmedia.player.data.local.LibraryItemEntity
import com.quarkmedia.player.data.local.MediaType
import com.quarkmedia.player.data.local.SessionScope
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
    var firstFid: String? = null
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

        // Keep the current slots, even across a prune. Count against the displayed snapshot
        // so that multiple page writes and TMDB updates cannot double-count an addition.
        val remaining = rows.associateByTo(hashMapOf()) { it.fid }
        displayed = displayed.map { remaining.remove(it.fid) ?: it }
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
    private val visibleFids = MutableStateFlow(emptyList<String>())
    private val revision = MutableStateFlow(0L)
    private var retryNoMatch = false
    private var library = Shelf()
    private var results: Shelf? = null
    private val current get() = results ?: library

    init {
        require(MediaType.isValid(mediaType))
        viewModelScope.launch {
            combine(sessionModel.sessionScope, sessionModel.drive, ::Pair).collectLatest { (scope, drive) ->
                input.value = ""
                visibleFids.value = emptyList()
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
        // AppNav removes the library from composition while settings are open.
        refreshRequests.tryEmit(false)
    }

    fun refresh() {
        applyPending()
        if (!state.value.loading && state.value.issue != Issue.SESSION) refreshRequests.tryEmit(true)
    }

    fun changeKeyword(value: String) {
        val next = value.take(120)
        if (next.trim() != input.value.trim()) {
            results = if (next.isBlank()) null else Shelf()
            visibleFids.value = emptyList()
            publish()
        }
        input.value = next
    }

    fun updateVisibleFids(fids: List<String>) {
        visibleFids.value = fids.distinct()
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

    private fun publish(progress: WatchProgressEntity? = state.value.progress) {
        val shelf = current
        state.value = state.value.copy(
            items = shelf.displayed,
            readingCache = state.value.readingCache && library.latest == null,
            hasCache = library.displayed.isNotEmpty() || shelf.displayed.isNotEmpty(),
            searching = results != null && shelf.latest == null,
            pendingNewCount = shelf.pending,
            progress = progress,
            recent = if (results == null && progress != null) {
                library.latest?.firstOrNull { it.fid == progress.containerFid }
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
                        store.searchLibrary(scope, mediaType, query).distinctBy { it.fid }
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

    private fun AccountPrefEntity.directory() = if (mediaType == MediaType.TV) {
        tvDirName to tvDirFid
    } else {
        movieDirName to movieDirFid
    }

    private suspend fun watchEnrichment(
        scope: SessionScope, observedDir: StateFlow<String?>, syncVersion: StateFlow<Long>
    ) {
        var lastTokenRev = sessionModel.secretVault.tmdbTokenRevision.value
        combine(
            observedDir,
            sessionModel.secretVault.tmdbTokenConfigured,
            sessionModel.secretVault.tmdbTokenRevision,
            visibleFids,
            syncVersion
        ) { fid, configured, tokenRev, visible, _ ->
            if (configured && fid != null) Triple(fid, visible, tokenRev) else null
        }.collectLatest { request ->
            if (request == null) return@collectLatest
            delay(220)
            if (!store.isCurrent(scope)) return@collectLatest
            val (dirFid, visible, tokenRev) = request
            val tokenChanged = tokenRev != lastTokenRev
            lastTokenRev = tokenRev
            val force = retryNoMatch || tokenChanged
            retryNoMatch = false
            try {
                withContext(Dispatchers.IO) {
                    sessionModel.syncManager.enrichLibrary(scope, mediaType, dirFid, visible,
                        forceRetryNoMatch = force)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Artwork is optional. Never replace the directory's loading or error state.
            }
        }
    }

    private suspend fun watchSession(scope: SessionScope, drive: Drive) = coroutineScope {
        var directory: Pair<String, String?>? = null
        var syncJob: Job? = null
        val observedDir = MutableStateFlow<String?>(null)
        val syncVersion = MutableStateFlow(0L)
        launch { watchSearch(scope) }
        if (scope.persistent) {
            launch { watchEnrichment(scope, observedDir, syncVersion) }
            launch {
                store.observeLatestUnfinished(scope, mediaType).catch { emit(null) }.collect { progress ->
                    if (store.isCurrent(scope)) publish(progress)
                }
            }
            launch {
                observedDir.collectLatest { fid ->
                    if (fid == null) return@collectLatest
                    store.observeLibrary(scope, mediaType, fid)
                        .distinctUntilChanged()
                        .catch {
                            if (store.isCurrent(scope) && fid == observedDir.value) {
                                observedDir.value = null
                                state.value = state.value.copy(readingCache = false, issue = state.value.issue ?: Issue.NETWORK)
                            }
                        }
                        .collect { rows ->
                            if (store.isCurrent(scope) && fid == observedDir.value) receiveLibrary(rows)
                        }
                }
            }
        }

        refreshRequests.onStart { emit(false) }.collect { manual ->
            val prefs = try {
                if (scope.persistent) store.loadPreferences(scope) else AccountPrefEntity("")
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                state.value = state.value.copy(syncing = false, issue = Issue.NETWORK)
                return@collect
            }
            val next = prefs.directory()
            if (!store.isCurrent(scope) || (!manual && directory == next)) return@collect
            syncJob?.cancelAndJoin()
            state.value = state.value.copy(syncing = true, issue = null)
            if (directory != next) {
                if (directory != null) changeKeyword("")
                directory = next
                library = Shelf()
                visibleFids.value = emptyList()
                retryNoMatch = false
                observedDir.value = next.second
                state.value = state.value.copy(folderName = next.first, readingCache = next.second != null)
                publish()
            } else if (observedDir.value == null) {
                observedDir.value = next.second
            }
            syncJob = launch {
                val issue = try {
                    if (scope.persistent) {
                        val outcome = withContext(Dispatchers.IO) {
                            sessionModel.syncManager.syncDirectory(scope, drive, mediaType)
                        }
                        ensureActive()
                        if (!store.isCurrent(scope)) return@launch
                        if (outcome is SyncOutcome.Success) {
                            directory = next.first to outcome.dirFid
                            observedDir.value = outcome.dirFid
                        } else if (outcome.totalCount > 0 && observedDir.value == null) {
                            // A first scan can fail after some pages were already saved.
                            observedDir.value = outcome.dirFid
                        }
                        retryNoMatch = manual
                        syncVersion.value++
                        if (results != null) revision.value++
                        when (outcome) {
                            is SyncOutcome.MissingDirectory -> Issue.MISSING
                            is SyncOutcome.Failed -> outcome.issue
                            else -> null
                        }
                    } else {
                        val rows = withContext(Dispatchers.IO) { guestPage(drive, next.first) }
                        if (!store.isCurrent(scope)) return@launch
                        receiveLibrary(rows)
                        null
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    (e as? CloudError)?.issue ?: Issue.NETWORK
                }
                // A newly resolved directory may still be waiting for its first Room emission.
                if (store.isCurrent(scope)) state.value = state.value.copy(
                    syncing = false, issue = issue,
                    readingCache = observedDir.value != null && library.latest == null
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
