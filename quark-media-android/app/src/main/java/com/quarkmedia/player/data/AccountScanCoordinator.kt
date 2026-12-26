package com.quarkmedia.player.data

import com.quarkmedia.player.data.local.*
import com.quarkmedia.player.domain.*
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

enum class ScanMode {
    QUICK, ROUTINE, DEEP;

    override fun toString() = name
}

data class AccountScanState(
    val running: Boolean = false,
    val mode: ScanMode? = null,
    val checkedFolders: Int = 0,
    val discoveredFiles: Int = 0,
    val pendingRetryCount: Int = 0,
    val truncatedFolders: Int = 0,
    val lastIssue: Issue? = null
) {
    override fun toString() = "AccountScanState(running=$running, mode=$mode, checked=$checkedFolders, " +
        "files=$discoveredFiles, retries=$pendingRetryCount, truncated=$truncatedFolders, issue=$lastIssue)"
}

class ScannedFolderSnapshot(
    val scope: SessionScope,
    val source: MediaSourceEntity,
    val folder: ScannedFolderEntity,
    val files: List<MediaFileEntity>
) {
    override fun toString() = "ScannedFolderSnapshot(files=${files.size})"
}

interface ScanStore {
    fun isCurrent(scope: SessionScope): Boolean
    suspend fun listMediaSources(scope: SessionScope): List<MediaSourceEntity>
    suspend fun resolvePendingSource(scope: SessionScope, sourceKey: String, rootFid: String, expectedConfigVersion: Long): Boolean
    suspend fun listExcludedFolderFids(scope: SessionScope): Set<String>
    suspend fun listPriorityFolderFids(scope: SessionScope, sourceKey: String): List<String>
    suspend fun listScannedFoldersForSource(scope: SessionScope, sourceKey: String): List<ScannedFolderEntity>
    suspend fun rotationCursor(scope: SessionScope, sourceKey: String): Long
    suspend fun canScan(
        scope: SessionScope, sourceKey: String, expectedConfigVersion: Long, scanBatchId: Long?,
        folderFid: String, parentFid: String
    ): Boolean
    suspend fun beginSourceScanBatch(
        scope: SessionScope, sourceKey: String, expectedConfigVersion: Long, nowMs: Long
    ): Long?
    suspend fun finishSourceScanBatch(
        scope: SessionScope, sourceKey: String, expectedConfigVersion: Long, scanBatchId: Long,
        mode: ScanMode, rrCursor: Long, nowMs: Long, canPruneMissing: Boolean = mode != ScanMode.QUICK
    ): Boolean
    suspend fun recordFolderScan(
        scope: SessionScope, sourceKey: String, expectedConfigVersion: Long, scanBatchId: Long,
        folder: ScannedFolderEntity, completeFiles: List<MediaFileEntity>?, allowMissingConfirm: Boolean,
        completeChildFolderFids: Set<String>? = null
    ): FolderWriteResult
}

class AccountStoreScanStore(private val store: AccountStore) : ScanStore {
    override fun isCurrent(scope: SessionScope) = store.isCurrent(scope)
    override suspend fun listMediaSources(scope: SessionScope) = store.scanSources(scope)
    override suspend fun resolvePendingSource(
        scope: SessionScope, sourceKey: String, rootFid: String, expectedConfigVersion: Long
    ) = store.resolvePendingSource(scope, sourceKey, rootFid, expectedConfigVersion)
    override suspend fun listExcludedFolderFids(scope: SessionScope) = store.listExcludedFolderFids(scope)
    override suspend fun listPriorityFolderFids(scope: SessionScope, sourceKey: String) =
        store.listPriorityFolderFids(scope, sourceKey)
    override suspend fun listScannedFoldersForSource(scope: SessionScope, sourceKey: String) =
        store.listScannedFoldersForSource(scope, sourceKey)
    override suspend fun rotationCursor(scope: SessionScope, sourceKey: String) = store.rotationCursor(scope, sourceKey)
    override suspend fun canScan(
        scope: SessionScope, sourceKey: String, expectedConfigVersion: Long, scanBatchId: Long?,
        folderFid: String, parentFid: String
    ) = store.canScan(scope, sourceKey, expectedConfigVersion, scanBatchId, folderFid, parentFid)
    override suspend fun beginSourceScanBatch(
        scope: SessionScope, sourceKey: String, expectedConfigVersion: Long, nowMs: Long
    ) = store.beginSourceScanBatch(scope, sourceKey, expectedConfigVersion, nowMs)
    override suspend fun finishSourceScanBatch(
        scope: SessionScope, sourceKey: String, expectedConfigVersion: Long, scanBatchId: Long,
        mode: ScanMode, rrCursor: Long, nowMs: Long, canPruneMissing: Boolean
    ) = store.finishSourceScanBatch(scope, sourceKey, expectedConfigVersion, scanBatchId, mode, rrCursor, nowMs, canPruneMissing)
    override suspend fun recordFolderScan(
        scope: SessionScope, sourceKey: String, expectedConfigVersion: Long, scanBatchId: Long,
        folder: ScannedFolderEntity, completeFiles: List<MediaFileEntity>?, allowMissingConfirm: Boolean,
        completeChildFolderFids: Set<String>?
    ) = store.recordFolderScan(scope, sourceKey, expectedConfigVersion, scanBatchId, folder, completeFiles,
        allowMissingConfirm, deferPruneUntilFinish = true, completeChildFolderFids = completeChildFolderFids)

    override fun toString() = "AccountStoreScanStore"
}

class AccountScanCoordinator(
    private val store: ScanStore,
    private val tasks: CoroutineScope,
    private val maxDepth: Int = 6,
    private val maxPagesPerFolder: Int = 200,
    private val routineRotationBatch: Int = 12,
    private val maxRateLimitRetries: Int = 2,
    private val now: () -> Long = System::currentTimeMillis,
    private val onFolderComplete: suspend (ScannedFolderSnapshot) -> Unit = {}
) {
    init {
        require(maxDepth >= 0 && maxPagesPerFolder > 0 && routineRotationBatch >= 0 && maxRateLimitRetries >= 0)
    }

    private val permits = Semaphore(2)
    private val foreground = MutableStateFlow(0)
    private val progress = MutableStateFlow(AccountScanState())
    val state = progress.asStateFlow()
    private var session: Session? = null

    private class Session(val scope: SessionScope, val drive: Drive) {
        val rateLimitedUntilMs = AtomicLong()
        val pending = linkedMapOf<String?, ScanMode>() // null means all enabled sources
        var runner: Job? = null
        override fun toString() = "ScanSession"
    }

    @Synchronized
    fun requestScan(scope: SessionScope, drive: Drive, mode: ScanMode, sourceKeys: Set<String>? = null) {
        if (!store.isCurrent(scope)) return
        if (!scope.matches(session?.scope)) cancelForSession()
        if (!scope.persistent || sourceKeys?.isEmpty() == true || !tasks.isActive) return
        val current = session ?: Session(scope, drive).also { session = it }
        for (key in sourceKeys ?: setOf(null)) {
            current.pending[key] = maxOf(current.pending[key] ?: mode, mode)
        }
        if (current.runner == null) {
            progress.value = AccountScanState(running = true, mode = mode)
            start(current)
        } else {
            progress.update { it.copy(mode = maxOf(it.mode ?: mode, mode)) }
        }
    }

    private fun start(current: Session) {
        val job = tasks.launch(start = CoroutineStart.LAZY) { drain(current) }
        current.runner = job
        job.invokeOnCompletion {
            synchronized(this) {
                if (session !== current) return@synchronized
                current.runner = null
                if (!store.isCurrent(current.scope) || !tasks.isActive) cancelForSession()
                else if (current.pending.isNotEmpty()) start(current)
                else progress.update { it.copy(running = false) }
            }
        }
        job.start()
    }

    @Synchronized
    fun cancelForSession() {
        val previous = session
        session = null
        previous?.runner?.cancel()
        progress.value = AccountScanState()
    }

    suspend fun <T> withForegroundPriority(block: suspend () -> T): T {
        foreground.update { it + 1 }
        return try {
            block()
        } finally {
            foreground.update { it - 1 }
        }
    }

    @Synchronized
    private fun Session.report(change: (AccountScanState) -> AccountScanState) {
        if (this === session && store.isCurrent(scope)) progress.update(change)
    }

    private fun Session.failed(issue: Issue, checked: Boolean = false) = report {
        it.copy(checkedFolders = it.checkedFolders + if (checked) 1 else 0,
            pendingRetryCount = it.pendingRetryCount + 1, lastIssue = issue)
    }

    private class Superseded : Exception() {
        override fun toString() = "Superseded"
    }

    private suspend fun drain(current: Session) {
        val covered = mutableMapOf<Pair<String, Long>, ScanMode>()
        while (store.isCurrent(current.scope)) {
            currentCoroutineContext().ensureActive()
            val requests = synchronized(this) {
                if (current.pending.isEmpty()) return
                current.pending.toMap().also { current.pending.clear() }
            }
            try {
                val selected = linkedMapOf<String, MediaSourceEntity>()
                val modes = mutableMapOf<String, ScanMode>()
                for (source in store.listMediaSources(current.scope)) {
                    if (!source.enabled) continue
                    val mode = requests.modeFor(source.sourceKey) ?: continue
                    val resolved = if (source.rootFid == null) current.resolve(source) ?: continue else source
                    val key = resolved.sourceKey
                    selected[key] = resolved
                    // Resolution may rename or merge a source while an upgrade still uses its old key.
                    val upgrade = synchronized(this) { current.pending[source.sourceKey] }
                    modes[key] = maxOf(modes[key] ?: mode, mode, upgrade ?: mode)
                }
                // Reserve a source only as a worker starts it, so waiting requests can still upgrade it.
                val queue = ArrayDeque(selected.values)
                coroutineScope {
                    repeat(2) {
                        launch {
                            while (true) {
                                val source = synchronized(queue) { queue.removeFirstOrNull() } ?: break
                                val key = source.sourceKey
                                val versioned = key to source.configVersion
                                val mode = synchronized(this@AccountScanCoordinator) {
                                    val requested = modes.getValue(key)
                                    val next = maxOf(requested, current.pending.modeFor(key) ?: requested)
                                    if (covered[versioned]?.let { it >= next } == true) null else next
                                } ?: continue
                                try {
                                    current.scanSource(source, mode)
                                    synchronized(this@AccountScanCoordinator) {
                                        covered[versioned] = maxOf(covered[versioned] ?: mode, mode)
                                    }
                                } catch (_: Superseded) {
                                    // The session, source configuration, exclusions or batch changed; do not mark covered.
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    current.failed((e as? CloudError)?.issue ?: Issue.UNSUPPORTED)
                                }
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                current.failed((e as? CloudError)?.issue ?: Issue.UNSUPPORTED)
            }
        }
    }

    private fun Map<String?, ScanMode>.modeFor(key: String) = listOfNotNull(get(null), get(key)).maxOrNull()

    private suspend fun Session.resolve(source: MediaSourceEntity): MediaSourceEntity? {
        val target = source.targetName
        return try {
            val entries = readDirectory(source, null, "0", "", target)
            if (entries == null) {
                report { it.copy(truncatedFolders = it.truncatedFolders + 1) }
                return null
            }
            val match = entries.firstOrNull { it.folder && it.name == target && it.fid != "0" }
                ?: throw CloudError(Issue.MISSING)
            if (!store.resolvePendingSource(scope, source.sourceKey, match.fid, source.configVersion)) return null
            store.listMediaSources(scope).firstOrNull { it.rootFid == match.fid && it.enabled }
        } catch (_: Superseded) {
            null
        } catch (e: CloudError) {
            failed(e.issue)
            null
        }
    }

    private suspend fun Session.page(
        source: MediaSourceEntity, batch: Long?, fid: String, parent: String, number: Int
    ): Page {
        while (true) {
            foreground.first { it == 0 }
            val waitMs = rateLimitedUntilMs.get() - now()
            if (waitMs > 0) {
                delay(waitMs)
                continue
            }
            permits.withPermit {
                if (!store.canScan(scope, source.sourceKey, source.configVersion, batch, fid, parent)) throw Superseded()
                currentCoroutineContext().ensureActive()
                // Both gates can change while waiting for a permit or for Room.
                if (foreground.value != 0 || now() < rateLimitedUntilMs.get()) return@withPermit
                try {
                    return drive.list(fid, number)
                } catch (e: CloudError) {
                    if (e.issue == Issue.RATE_LIMITED) {
                        val until = now() + (e.retryAfterMs ?: 2_000L)
                        rateLimitedUntilMs.updateAndGet { maxOf(it, until) }
                    }
                    throw e
                }
            }
        }
    }

    // A null result means the page budget ran out. A partial listing never reaches the file index.
    private suspend fun Session.readDirectory(
        source: MediaSourceEntity, batch: Long?, fid: String, parent: String, target: String? = null
    ): List<Entry>? {
        val seenRaw = hashSetOf<String>()
        val entries = linkedMapOf<String, Entry>()
        var retries = 0
        var number = 1
        while (number <= maxPagesPerFolder) {
            val page = try {
                page(source, batch, fid, parent, number)
            } catch (e: CloudError) {
                if (e.issue != Issue.RATE_LIMITED || retries >= maxRateLimitRetries) throw e
                retries++
                continue
            }
            currentCoroutineContext().ensureActive()
            if (!store.isCurrent(scope)) throw Superseded()
            val raw = page.rawFids.ifEmpty { page.items.map { it.fid } }
            if (!seenRaw.addAll(raw) && (page.more || raw.isNotEmpty())) throw CloudError(Issue.REPEAT)
            for (entry in page.items) {
                if (entry.fid.isBlank()) throw CloudError(Issue.UNSUPPORTED)
                if (target != null) {
                    if (entry.folder && entry.fid != "0" && entry.name == target) return listOf(entry)
                } else entries.putIfAbsent(entry.fid, entry)
            }
            if (!page.more) return entries.values.toList()
            number++
        }
        return null
    }

    private suspend fun Session.scanSource(source: MediaSourceEntity, mode: ScanMode) {
        val root = source.rootFid?.takeIf { it.isNotBlank() } ?: return
        val excluded = store.listExcludedFolderFids(scope)
        if (root in excluded) return
        val batch = store.beginSourceScanBatch(scope, source.sourceKey, source.configVersion, now()) ?: return
        val scan = SourceScan(this, source, mode, batch, excluded)
        scan.traverse(root)
    }

    private inner class SourceScan(
        val owner: Session, val source: MediaSourceEntity, val mode: ScanMode, val batch: Long,
        val excluded: Set<String>
    ) {
        private val scope = owner.scope
        private val key = source.sourceKey
        private val visited = hashSetOf<String>()
        private val known = linkedMapOf<String, ScannedFolderEntity>()
        @Volatile
        private var hadIncompleteBranch = false

        private fun blocked(folder: ScannedFolderEntity): Boolean {
            if (excluded.isEmpty()) return false
            var current = folder
            val path = hashSetOf<String>()
            while (path.add(current.folderFid)) {
                if (current.folderFid in excluded || current.parentFid in excluded) return true
                current = known[current.parentFid] ?: break
            }
            return false
        }

        private fun child(parent: ScannedFolderEntity, entry: Entry) = ScannedFolderEntity(
            source.accountId, key, entry.fid, parent.folderFid, entry.name,
            parent.pathText.trimEnd('/') + "/" + entry.name, parent.depth + 1, entry.updatedAt,
            lastCompleteCheckAt = known[entry.fid]?.lastCompleteCheckAt ?: 0
        )

        suspend fun traverse(rootFid: String) {
            var cursor = store.rotationCursor(scope, key)
            if (mode != ScanMode.DEEP) {
                store.listScannedFoldersForSource(scope, key).associateByTo(known) { it.folderFid }
            }
            val root = ScannedFolderEntity(source.accountId, key, rootFid, "", source.displayName,
                source.pathText.ifBlank { source.displayName })
            visited.add(rootFid)
            val children = checkFolder(root) ?: return
            if (mode == ScanMode.DEEP) {
                var level = children
                while (level.isNotEmpty()) {
                    val next = mutableListOf<ScannedFolderEntity>()
                    scanLevel(level) { next.addAll(it) }
                    level = next
                }
            } else {
                val direct = children.associateBy { it.folderFid }
                val targets = linkedMapOf<String, ScannedFolderEntity>()
                for (fid in store.listPriorityFolderFids(scope, key)) {
                    if (fid.isBlank() || fid == "0" || fid == rootFid) continue
                    // Legacy watched folders may predate the first scanned_folders snapshot.
                    val folder = direct[fid] ?: known[fid] ?: ScannedFolderEntity(
                        source.accountId, key, fid, rootFid, "", depth = 1
                    )
                    if (!blocked(folder)) targets[fid] = folder
                }
                for (folder in children) {
                    val old = known[folder.folderFid]
                    if (old == null || old.remoteUpdatedAt != folder.remoteUpdatedAt || old.folderName != folder.folderName ||
                        old.scanStatus == FolderScanStatus.FAILED || old.scanStatus == FolderScanStatus.CANCELLED ||
                        old.scanStatus == FolderScanStatus.TRUNCATED || old.scanStatus == FolderScanStatus.PENDING
                    ) targets[folder.folderFid] = folder
                }
                if (mode == ScanMode.ROUTINE && routineRotationBatch > 0) {
                    val candidates = known.values.filter {
                        it.depth <= maxDepth && it.folderFid !in visited && it.folderFid !in targets &&
                            it.folderFid != "0" && !blocked(it)
                    }
                    val rotation = oldest(candidates, cursor)
                    for (folder in rotation) targets[folder.folderFid] = direct[folder.folderFid] ?: folder
                    cursor += rotation.size
                }
                for (folder in children) {
                    if (folder.folderFid !in targets && folder.folderFid !in visited) {
                        write(folder, FolderScanStatus.SKIPPED)
                    }
                }
                val seasons = mutableListOf<ScannedFolderEntity>()
                scanLevel(targets.values.toList()) { nested ->
                    // A new show may contain only season folders. Read those leaves on the first visit.
                    for (folder in nested) {
                        if (folder.folderFid in targets || folder.folderFid in visited) continue
                        val old = known[folder.folderFid]
                        if (WorkAggregator.isSeasonDirectory(folder.folderName) &&
                            (old == null || old.pathText != folder.pathText || old.remoteUpdatedAt != folder.remoteUpdatedAt)
                        ) {
                            seasons.add(folder)
                        } else if (old == null && visited.add(folder.folderFid)) {
                            write(folder, FolderScanStatus.SKIPPED)
                        }
                    }
                }
                scanLevel(seasons) { nested ->
                    for (child in nested) {
                        if (child.folderFid !in known && visited.add(child.folderFid)) write(child, FolderScanStatus.SKIPPED)
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            val unvisitedKnown = mode == ScanMode.ROUTINE &&
                known.values.any { it.folderFid !in visited && !blocked(it) }
            val canPrune = mode != ScanMode.QUICK && !hadIncompleteBranch && !unvisitedKnown
            store.finishSourceScanBatch(scope, key, source.configVersion, batch, mode, cursor, now(), canPrune)
        }

        // Input is ordered by lastCompleteCheckAt, folderFid. Rotate only ties at the cutoff.
        private fun oldest(folders: List<ScannedFolderEntity>, cursor: Long): List<ScannedFolderEntity> {
            if (folders.size <= routineRotationBatch) return folders
            val cutoff = folders[routineRotationBatch - 1].lastCompleteCheckAt
            val first = folders.indexOfFirst { it.lastCompleteCheckAt == cutoff }
            val end = folders.indexOfLast { it.lastCompleteCheckAt == cutoff } + 1
            val count = end - first
            return folders.take(first) + List(routineRotationBatch - first) {
                folders[first + ((cursor + it) % count).toInt()]
            }
        }

        private suspend fun scanLevel(
            folders: List<ScannedFolderEntity>, accept: suspend (List<ScannedFolderEntity>) -> Unit
        ) {
            for (pair in folders.filter { visited.add(it.folderFid) }.chunked(2)) {
                val results = coroutineScope { pair.map { async { checkFolder(it) } }.awaitAll() }
                for (children in results) if (children != null) accept(children)
            }
        }

        private suspend fun write(
            folder: ScannedFolderEntity,
            status: String,
            files: List<MediaFileEntity>? = null,
            childFolderFids: Set<String>? = null
        ): ScannedFolderEntity {
            currentCoroutineContext().ensureActive()
            val row = folder.copy(lastScanBatchId = batch, scanStatus = status,
                lastCompleteCheckAt = if (files == null) folder.lastCompleteCheckAt else now())
            val result = store.recordFolderScan(scope, key, source.configVersion, batch, row, files,
                allowMissingConfirm = files != null && mode != ScanMode.QUICK,
                completeChildFolderFids = childFolderFids)
            if (result.rejected) throw Superseded()
            return row
        }

        private suspend fun checkFolder(folder: ScannedFolderEntity): List<ScannedFolderEntity>? {
            val entries = try {
                if (folder.depth > maxDepth) null
                else owner.readDirectory(source, batch, folder.folderFid, folder.parentFid)
            } catch (e: CancellationException) {
                hadIncompleteBranch = true
                withContext(NonCancellable) {
                    if (store.isCurrent(scope)) write(folder, FolderScanStatus.CANCELLED)
                }
                throw e
            } catch (e: Superseded) {
                throw e
            } catch (e: Exception) {
                hadIncompleteBranch = true
                write(folder, FolderScanStatus.FAILED)
                owner.failed((e as? CloudError)?.issue ?: Issue.NETWORK, checked = true)
                return null
            }
            if (entries == null) {
                hadIncompleteBranch = true
                write(folder, FolderScanStatus.TRUNCATED)
                owner.report { it.copy(truncatedFolders = it.truncatedFolders + 1,
                    checkedFolders = it.checkedFolders + if (folder.depth > maxDepth) 0 else 1) }
                return null
            }

            val files = entries.filter(Entry::isCandidateVideo).map {
                MediaFileEntity(source.accountId, it.fid, key, folder.folderFid, it.name, it.bytes, it.updatedAt, batch)
            }
            val directChildFids = entries.filter { it.folder && it.fid != "0" }.mapTo(hashSetOf()) { it.fid }
            val complete = write(folder, FolderScanStatus.COMPLETE, files, directChildFids)
            currentCoroutineContext().ensureActive()
            if (!store.isCurrent(scope)) throw Superseded()
            owner.report { it.copy(checkedFolders = it.checkedFolders + 1, discoveredFiles = it.discoveredFiles + files.size) }
            onFolderComplete(ScannedFolderSnapshot(scope, source, complete, files))
            return entries.filter { it.folder && it.fid != "0" && it.fid !in excluded && it.fid !in visited }
                .map { child(folder, it) }
        }

        override fun toString() = "SourceScan(mode=$mode)"
    }

    override fun toString() = "AccountScanCoordinator"
}
