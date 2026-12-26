package com.quarkmedia.player.data.local

import androidx.room.withTransaction
import com.quarkmedia.player.data.ScanMode
import com.quarkmedia.player.domain.AccountKey
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

class SessionScope internal constructor(val account: AccountKey?, val generation: Long) {
    val persistent: Boolean get() = account != null
    internal val accountId: String? get() = account?.storageId()

    fun matches(other: SessionScope?): Boolean =
        other != null && generation == other.generation && accountId == other.accountId
}

data class FolderWriteResult(val rejected: Boolean) {
    override fun toString() = "FolderWriteResult(rejected=$rejected)"
}

class AccountStore(private val db: MediaDatabase) {
    private val generation = AtomicLong()
    private val active = MutableStateFlow<SessionScope?>(null)
    val activeScope: StateFlow<SessionScope?> = active.asStateFlow()

    @Synchronized
    fun activate(account: AccountKey?): SessionScope =
        SessionScope(account, generation.incrementAndGet()).also { active.value = it }

    @Synchronized
    fun deactivate() {
        generation.incrementAndGet()
        active.value = null
    }

    fun isCurrent(scope: SessionScope): Boolean = scope.matches(active.value)

    private suspend fun <T> read(scope: SessionScope, query: suspend (String) -> T): T? {
        val id = scope.accountId ?: return null
        if (!isCurrent(scope)) return null
        return query(id).takeIf { isCurrent(scope) }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <T> observe(scope: SessionScope, empty: T, query: (String) -> Flow<T>): Flow<T> {
        val id = scope.accountId ?: return flowOf(empty)
        return activeScope.flatMapLatest { current ->
            if (scope.matches(current)) query(id) else flowOf(empty)
        }.map { value ->
            // A Room emission may already be buffered when the session changes.
            if (isCurrent(scope)) value else empty
        }
    }

    private class SessionChanged : RuntimeException()

    private suspend fun <T> write(scope: SessionScope, rejected: T, action: suspend (String) -> T): T {
        if (!scope.persistent || !isCurrent(scope)) return rejected
        return try {
            db.withTransaction {
                // The transaction may have been queued behind another writer.
                val id = scope.accountId ?: return@withTransaction rejected
                if (!isCurrent(scope)) return@withTransaction rejected
                val result = action(id)
                // Throw inside the transaction to roll back a change during a DAO call.
                if (!isCurrent(scope)) throw SessionChanged()
                result
            }
        } catch (_: SessionChanged) {
            rejected
        }
    }

    suspend fun loadPreferences(scope: SessionScope): AccountPrefEntity =
        read(scope) { db.accountPrefDao().get(it) ?: AccountPrefEntity(it) } ?: AccountPrefEntity("")

    suspend fun saveDirectoryNames(scope: SessionScope, tvDir: String, movieDir: String): Boolean =
        updatePreferences(scope) { old ->
            old.copy(
                tvDirName = tvDir,
                movieDirName = movieDir,
                tvDirFid = old.tvDirFid.takeIf { tvDir == old.tvDirName },
                movieDirFid = old.movieDirFid.takeIf { movieDir == old.movieDirName }
            )
        }

    suspend fun saveDirectoryFid(scope: SessionScope, mediaType: String, dirFid: String?): Boolean =
        updatePreferences(scope) { old ->
            when (mediaType) {
                MediaType.TV -> old.copy(tvDirFid = dirFid)
                MediaType.MOVIE -> old.copy(movieDirFid = dirFid)
                else -> null
            }
        }

    private suspend fun updatePreferences(
        scope: SessionScope, change: (AccountPrefEntity) -> AccountPrefEntity?
    ): Boolean = write(scope, false) { id ->
        val old = db.accountPrefDao().get(id) ?: AccountPrefEntity(id)
        val next = change(old) ?: return@write false
        if (old.tvDirFid != null && old.tvDirFid != next.tvDirFid) {
            forgetDirectory(id, MediaType.TV, old.tvDirFid)
        }
        if (old.movieDirFid != null && old.movieDirFid != next.movieDirFid) {
            forgetDirectory(id, MediaType.MOVIE, old.movieDirFid)
        }
        db.accountPrefDao().upsert(next)
        true
    }

    private suspend fun forgetDirectory(id: String, mediaType: String, dirFid: String) {
        // Invalidate outstanding pages without reusing a previous batch number.
        db.syncMetaDao().get(id, mediaType, dirFid)?.let { meta ->
            db.syncMetaDao().upsert(meta.copy(latestSyncBatchId = meta.latestSyncBatchId + 1, lastReachEnd = false))
        }
        db.libraryDao().deleteForDirectory(id, mediaType, dirFid)
    }

    fun observeLibrary(scope: SessionScope, mediaType: String, dirFid: String): Flow<List<LibraryItemEntity>> =
        observe(scope, emptyList()) { db.libraryDao().observeItems(it, mediaType, dirFid) }

    suspend fun listLibrary(scope: SessionScope, mediaType: String, dirFid: String): List<LibraryItemEntity> =
        read(scope) { db.libraryDao().listItems(it, mediaType, dirFid) }.orEmpty()

    suspend fun searchLibrary(scope: SessionScope, mediaType: String, query: String): List<LibraryItemEntity> =
        read(scope) { id ->
            val keyword = query.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
            db.libraryDao().searchItems(id, mediaType, keyword)
        }.orEmpty()

    suspend fun beginSyncBatch(
        scope: SessionScope, mediaType: String, dirFid: String, nowMs: Long
    ): Long? = write(scope, null) { id ->
        if (!MediaType.isValid(mediaType)) return@write null
        val meta = db.syncMetaDao().get(id, mediaType, dirFid)
        val batch = (meta?.latestSyncBatchId ?: 0L) + 1L
        db.syncMetaDao().upsert(SyncMetaEntity(id, mediaType, dirFid, batch, nowMs, lastReachEnd = false))
        batch
    }

    suspend fun upsertLibraryItems(
        scope: SessionScope, mediaType: String, dirFid: String, syncBatchId: Long,
        items: List<LibraryItemEntity>
    ): Boolean = write(scope, false) { id ->
        val meta = db.syncMetaDao().get(id, mediaType, dirFid) ?: return@write false
        if (meta.latestSyncBatchId != syncBatchId || meta.lastReachEnd) return@write false
        val normalized = items.map { item ->
            if (item.accountId.isNotEmpty() && item.accountId != id) return@write false
            val workId = if (item.workId.isBlank() ||
                item.workId == defaultLegacyWorkId(item.mediaType, item.dirFid, item.fid)
            ) defaultLegacyWorkId(mediaType, dirFid, item.fid) else item.workId
            item.copy(accountId = id, mediaType = mediaType, dirFid = dirFid, syncBatchId = syncBatchId, workId = workId)
        }
        // The v1 scanner reconstructs each row with only the old columns on every refresh.
        val previous = normalized.filter { it.sourceKey.isEmpty() }.map { it.workId }.chunked(900)
            .flatMap { db.libraryDao().byWorkIds(id, it) }.associateBy { it.workId }
        val page = normalized.map { item ->
            val old = previous[item.workId] ?: return@map item
            item.copy(
                sourceKey = old.sourceKey, primaryFolderFid = old.primaryFolderFid, legacyFid = old.legacyFid,
                parentPath = old.parentPath, recognitionName = old.recognitionName, genreIds = old.genreIds,
                regionCodes = old.regionCodes, tmdbStatus = old.tmdbStatus, metaEnrichStatus = old.metaEnrichStatus,
                metaCheckedAt = old.metaCheckedAt, classificationSource = old.classificationSource,
                userPinnedMediaType = old.userPinnedMediaType, groupingLocked = old.groupingLocked
            )
        }
        db.libraryDao().upsertAll(page)
        true
    }

    suspend fun completeSyncBatchAndPrune(
        scope: SessionScope, mediaType: String, dirFid: String, syncBatchId: Long,
        completeReachEnd: Boolean, nowMs: Long
    ): Boolean {
        if (!completeReachEnd) return false
        return write(scope, false) { id ->
            val meta = db.syncMetaDao().get(id, mediaType, dirFid) ?: return@write false
            if (meta.latestSyncBatchId != syncBatchId) return@write false
            db.syncMetaDao().upsert(meta.copy(lastSyncedAt = nowMs, lastReachEnd = true))
            db.libraryDao().deleteStaleForBatch(id, mediaType, dirFid, syncBatchId)
            true
        }
    }

    suspend fun updateActualEpisodeCount(
        scope: SessionScope, mediaType: String, dirFid: String, fid: String, count: Int?
    ): Boolean = write(scope, false) { id ->
        db.libraryDao().updateActualEpisodeCount(id, mediaType, dirFid, fid, count) > 0
    }

    suspend fun updateTmdbMetadata(
        scope: SessionScope, mediaType: String, dirFid: String, fid: String,
        tmdbId: String?, seasonNumber: Int, posterUrl: String?, year: String?,
        rating: String?, overview: String?, tmdbMatched: Boolean, tmdbCheckedAt: Long,
        sourceNameHash: String
    ): Boolean = write(scope, false) { id ->
        db.libraryDao().updateTmdbFields(
            id, mediaType, dirFid, fid, tmdbId, seasonNumber, posterUrl, year, rating,
            overview, tmdbMatched, tmdbCheckedAt, sourceNameHash
        ) > 0
    }

    suspend fun listMediaSources(scope: SessionScope): List<MediaSourceEntity> =
        read(scope) { db.mediaSourceDao().list(it) }.orEmpty()

    fun observeMediaSources(scope: SessionScope): Flow<List<MediaSourceEntity>> =
        observe(scope, emptyList()) { db.mediaSourceDao().observe(it) }

    suspend fun upsertMediaSource(scope: SessionScope, source: MediaSourceEntity): Boolean = write(scope, false) { id ->
        if (source.accountId.isNotEmpty() && source.accountId != id) return@write false
        if (source.sourceKey.isBlank() || source.rootFid?.isBlank() == true) return@write false
        if (source.modeHint != SourceModeHint.AUTO && !MediaType.isValid(source.modeHint)) return@write false
        val dao = db.mediaSourceDao()
        val other = source.rootFid?.let { dao.byRoot(id, it) }
        if (other != null && other.sourceKey != source.sourceKey) return@write false
        val old = dao.get(id, source.sourceKey)
        val next = source.copy(accountId = id)
        if (old != next) {
            val version = if (old == null) next.configVersion else maxOf(old.configVersion + 1, next.configVersion)
            dao.upsert(next.copy(configVersion = version))
        }
        true
    }

    suspend fun deleteMediaSource(scope: SessionScope, sourceKey: String): Boolean = write(scope, false) { id ->
        val dao = db.mediaSourceDao()
        if (dao.delete(id, sourceKey) == 0) return@write false
        dao.deleteLinks(id, sourceKey)
        dao.deleteWorks(id, sourceKey)
        dao.deleteFiles(id, sourceKey)
        dao.deleteFolders(id, sourceKey)
        dao.deleteExclusions(id, sourceKey)
        dao.deleteScanState(id, sourceKey)
        // An empty list after explicit removal is a user choice. Keep all watch history.
        val prefs = db.accountPrefDao().get(id) ?: AccountPrefEntity(id)
        if (!prefs.sourcesMigrated) db.accountPrefDao().upsert(prefs.copy(sourcesMigrated = true))
        true
    }

    suspend fun setSourceOnlineMetadataEnabled(scope: SessionScope, sourceKey: String, enabled: Boolean): Boolean =
        write(scope, false) { db.mediaSourceDao().setOnlineMetadataEnabled(it, sourceKey, enabled) > 0 }

    suspend fun resolvePendingSource(
        scope: SessionScope, sourceKey: String, rootFid: String, expectedConfigVersion: Long? = null
    ): Boolean =
        write(scope, false) { id ->
            if (rootFid.isBlank() || rootFid == "0") return@write false
            val dao = db.mediaSourceDao()
            val pending = dao.get(id, sourceKey) ?: return@write false
            if (pending.rootFid != null) return@write false
            if (expectedConfigVersion != null &&
                !dao.canScan(id, sourceKey, expectedConfigVersion, null, rootFid, "")
            ) return@write false

            val existing = dao.byRoot(id, rootFid)
            val target = existing?.sourceKey ?: "fid:$rootFid"
            if (existing == null) {
                if (target != sourceKey && dao.get(id, target) != null) return@write false
                dao.upsert(pending.copy(sourceKey = target, rootFid = rootFid, configVersion = pending.configVersion + 1))
            }
            if (sourceKey != target) {
                dao.moveWorks(id, sourceKey, target)
                dao.moveFiles(id, sourceKey, target)
                dao.moveExclusions(id, sourceKey, target)
                dao.moveFolders(id, sourceKey, target)
                dao.moveScanState(id, sourceKey, target)
                dao.deleteFolders(id, sourceKey)
                dao.deleteScanState(id, sourceKey)
                dao.delete(id, sourceKey)
            }
            true
        }

    suspend fun listExcludedFolders(scope: SessionScope): List<ExcludedFolderEntity> =
        read(scope) { db.mediaSourceDao().listExcludedFolders(it) }.orEmpty()

    suspend fun listExcludedFolderFids(scope: SessionScope): Set<String> =
        read(scope) { db.mediaSourceDao().excludedFids(it).toSet() }.orEmpty()

    suspend fun listPriorityFolderFids(scope: SessionScope, sourceKey: String): List<String> =
        read(scope) { db.mediaSourceDao().priorityFolders(it, sourceKey) }.orEmpty()

    suspend fun listScannedFoldersForSource(scope: SessionScope, sourceKey: String): List<ScannedFolderEntity> =
        read(scope) { db.mediaSourceDao().foldersForSource(it, sourceKey) }.orEmpty()

    suspend fun rotationCursor(scope: SessionScope, sourceKey: String): Long =
        read(scope) { db.mediaSourceDao().scanMeta(it, sourceKey)?.rrCursor } ?: 0L

    suspend fun canScan(
        scope: SessionScope, sourceKey: String, expectedConfigVersion: Long, scanBatchId: Long?,
        folderFid: String, parentFid: String
    ): Boolean = read(scope) {
        db.mediaSourceDao().canScan(it, sourceKey, expectedConfigVersion, scanBatchId, folderFid, parentFid)
    } == true

    suspend fun beginSourceScanBatch(
        scope: SessionScope, sourceKey: String, expectedConfigVersion: Long, nowMs: Long
    ): Long? = write(scope, null) { id ->
        val dao = db.mediaSourceDao()
        if (!dao.canScan(id, sourceKey, expectedConfigVersion, null, "", "")) return@write null
        val meta = dao.scanMeta(id, sourceKey) ?: SourceSyncMetaEntity(id, sourceKey)
        val batch = meta.latestScanBatchId + 1
        dao.upsertScanMeta(meta.copy(latestScanBatchId = batch))
        batch
    }

    suspend fun finishSourceScanBatch(
        scope: SessionScope, sourceKey: String, expectedConfigVersion: Long, scanBatchId: Long,
        mode: ScanMode, rrCursor: Long, nowMs: Long
    ): Boolean = write(scope, false) { id ->
        val dao = db.mediaSourceDao()
        if (!dao.canScan(id, sourceKey, expectedConfigVersion, scanBatchId, "", "")) return@write false
        val meta = dao.scanMeta(id, sourceKey) ?: return@write false
        if (mode != ScanMode.QUICK) pruneMissing(id, sourceKey, null, scanBatchId)
        dao.upsertScanMeta(meta.copy(
            lastQuickAt = if (mode == ScanMode.DEEP) meta.lastQuickAt else nowMs,
            lastFullAt = if (mode == ScanMode.DEEP) nowMs else meta.lastFullAt,
            rrCursor = rrCursor
        ))
        true
    }

    suspend fun recordFolderScan(
        scope: SessionScope, sourceKey: String, expectedConfigVersion: Long, scanBatchId: Long,
        folder: ScannedFolderEntity, completeFiles: List<MediaFileEntity>?, allowMissingConfirm: Boolean,
        deferPruneUntilFinish: Boolean = false
    ): FolderWriteResult = write(scope, FolderWriteResult(true)) { id ->
        val dao = db.mediaSourceDao()
        val fid = folder.folderFid
        val complete = folder.scanStatus == FolderScanStatus.COMPLETE
        if (folder.accountId != id || folder.sourceKey != sourceKey || fid.isBlank() ||
            complete != (completeFiles != null) ||
            !dao.canScan(id, sourceKey, expectedConfigVersion, scanBatchId, fid, folder.parentFid)
        ) return@write FolderWriteResult(true)

        val files = completeFiles?.map { file ->
            if (file.accountId != id || file.sourceKey != sourceKey || file.fileFid.isBlank() ||
                file.parentFolderFid != fid
            ) return@write FolderWriteResult(true)
            file.copy(lastSeenBatchId = scanBatchId, missingCheckCount = 0, lastMissingBatchId = 0)
        }
        dao.upsertScannedFolder(folder.copy(
            lastScanBatchId = scanBatchId,
            lastCompleteCheckAt = if (complete) folder.lastCompleteCheckAt else dao.lastCompleteCheck(id, sourceKey, fid) ?: 0L
        ))
        if (files != null) {
            val links = db.workFileDao()
            links.upsertFiles(files)
            if (allowMissingConfirm) {
                links.markMissing(id, sourceKey, fid, scanBatchId)
                // A later folder in a multi-folder scan can still claim this file and its work link.
                if (!deferPruneUntilFinish) pruneMissing(id, sourceKey, fid, scanBatchId)
            }
        }
        FolderWriteResult(false)
    }

    private suspend fun pruneMissing(id: String, key: String, parent: String?, batch: Long) {
        val dao = db.workFileDao()
        for (fids in dao.confirmedMissing(id, key, parent, batch).chunked(900)) {
            dao.deleteFileLinks(id, fids)
            dao.deleteMissingFiles(id, key, fids)
        }
    }

    private suspend fun <T> resolveProgress(
        scope: SessionScope, resolve: ProgressResolver.(List<WatchProgressEntity>) -> T?
    ): T? = read(scope) { id ->
        db.withTransaction {
            val records = db.watchProgressDao().listForAccount(id)
            if (records.isEmpty()) return@withTransaction null
            val sources = db.mediaSourceDao()
            val links = db.workFileDao()
            val excluded = sources.listExcludedFolders(id)
            ProgressResolver(
                id, links.watchedWorks(id), links.watchedLinks(id), sources.list(id), excluded,
                scannedFolders = if (excluded.isEmpty()) emptyList() else sources.listScannedFolders(id),
                mediaFiles = if (excluded.isEmpty()) emptyList() else links.watchedFiles(id)
            ).resolve(records)
        }
    }

    suspend fun resolveHomeResume(scope: SessionScope, targetMediaType: String): ResolvedResume? =
        resolveProgress(scope) { records -> resolveHomeResume(records, targetMediaType) }

    suspend fun resolveWorkResume(scope: SessionScope, workId: String): WatchProgressEntity? =
        resolveProgress(scope) { records -> resolveWorkResume(records, workId) }

    suspend fun saveProgressForFile(
        scope: SessionScope, mediaType: String, containerFid: String, fileFid: String,
        positionMs: Long, durationMs: Long, completed: Boolean, preferredQuality: String?, nowMs: Long
    ): Boolean = write(scope, false) { id ->
        // Playback may have started before reclassification or regrouping.
        val owner = db.workFileDao().owner(id, fileFid)
        val currentType = owner?.mediaType ?: mediaType
        if (!MediaType.isValid(currentType)) return@write false
        persistProgress(WatchProgressEntity(
            id, currentType, owner?.fid ?: containerFid, fileFid, positionMs, durationMs,
            completed, preferredQuality, nowMs
        ))
    }

    private suspend fun persistProgress(record: WatchProgressEntity): Boolean {
        val dao = db.watchProgressDao()
        val latest = dao.latestForFile(record.accountId, record.fileFid)
        if (!ProgressResolver.shouldAcceptProgressWrite(latest, record.lastWatchedAt)) return false
        dao.upsert(record)
        return true
    }

    suspend fun saveProgress(
        scope: SessionScope, mediaType: String, containerFid: String, fileFid: String,
        positionMs: Long, durationMs: Long, completed: Boolean, preferredQuality: String?, nowMs: Long
    ): Boolean = write(scope, false) { id ->
        if (!MediaType.isValid(mediaType)) return@write false
        persistProgress(
            WatchProgressEntity(id, mediaType, containerFid, fileFid, positionMs, durationMs,
                completed, preferredQuality, nowMs)
        )
    }

    suspend fun getProgress(
        scope: SessionScope, mediaType: String, containerFid: String, fileFid: String
    ): WatchProgressEntity? = read(scope) { db.watchProgressDao().get(it, mediaType, containerFid, fileFid) }

    suspend fun latestForContainer(
        scope: SessionScope, mediaType: String, containerFid: String
    ): WatchProgressEntity? = read(scope) { db.watchProgressDao().latestForContainer(it, mediaType, containerFid) }

    suspend fun latestUnfinished(scope: SessionScope, mediaType: String): WatchProgressEntity? =
        read(scope) { db.watchProgressDao().latestUnfinished(it, mediaType) }

    fun observeLatestUnfinished(scope: SessionScope, mediaType: String): Flow<WatchProgressEntity?> =
        observe(scope, null) { db.watchProgressDao().observeLatestUnfinished(it, mediaType) }

    suspend fun clearWatchHistory(scope: SessionScope): Boolean = write(scope, false) { id ->
        db.watchProgressDao().clearForAccount(id)
        true
    }
}
