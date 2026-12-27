package com.quarkmedia.player.data.local

import androidx.room.Embedded
import androidx.room.withTransaction
import com.quarkmedia.player.data.ScanMode
import com.quarkmedia.player.data.ScannedFolderSnapshot
import com.quarkmedia.player.data.tmdb.TmdbCatalog
import com.quarkmedia.player.data.tmdb.TmdbMatch
import com.quarkmedia.player.domain.AccountKey
import com.quarkmedia.player.domain.AccountProfile
import com.quarkmedia.player.domain.AddSourceResult
import com.quarkmedia.player.domain.MediaSourceValidator
import com.quarkmedia.player.domain.WorkAggregator
import com.quarkmedia.player.domain.CollectionOverrideMode
import com.quarkmedia.player.domain.CollectionLookupStatus
import com.quarkmedia.player.domain.CollectionSourceType
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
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

class WorkMediaFile(
    @Embedded val file: MediaFileEntity, val role: String, val sortOrder: Int, val episodeGroupKey: String
)

class FolderHistory(
    val ancestorNames: List<String>, val works: List<LibraryItemEntity>, val links: List<WorkFileEntity>
)

class AccountStore(private val db: MediaDatabase) {
    private val saved = db.savedAccountDao()

    fun observeSavedAccounts() = saved.observe()
    suspend fun listSavedAccounts() = saved.list()
    suspend fun getSavedAccount(accountId: String) = saved.get(accountId)

    suspend fun commitAccountSession(
        profile: AccountProfile, credentialVersion: Long, setActive: Boolean, nowMs: Long
    ) = db.withTransaction {
        require(credentialVersion > 0)
        val id = profile.account.storageId()
        val old = saved.get(id)
        val name = profile.displayName?.trim()?.takeIf { it.isNotEmpty() } ?: old?.displayName ?: run {
            val names = saved.list().map { it.displayName }.toSet()
            generateSequence(1) { it + 1 }.map { "夸克账号 $it" }.first { it !in names }
        }
        if (setActive) saved.deactivateOthers(id)
        saved.upsert(SavedAccountEntity(
            accountId = id, displayName = name, alias = old?.alias.orEmpty(),
            avatarUrl = profile.avatarUrl ?: old?.avatarUrl, vipLabel = profile.vipLabel ?: old?.vipLabel,
            credentialVersion = credentialVersion,
            isActive = setActive || old?.isActive == true, addedAt = old?.addedAt ?: nowMs,
            lastActiveAt = if (setActive) nowMs else old?.lastActiveAt ?: 0L
        ))
    }

    suspend fun refreshExistingAccountProfile(
        accountId: String, displayName: String?, avatarUrl: String?, vipLabel: String?, nowMs: Long
    ) = saved.refresh(accountId, displayName?.trim()?.takeIf { it.isNotEmpty() }, avatarUrl, vipLabel, nowMs) > 0

    suspend fun markAccountStatusIfPresent(accountId: String, status: String): Boolean {
        require(status == AccountSessionStatus.ACTIVE || status == AccountSessionStatus.EXPIRED)
        return saved.status(accountId, status) > 0
    }

    suspend fun updateAccountAlias(accountId: String, alias: String): Boolean {
        val text = alias.trim()
        val end = text.offsetByCodePoints(0, minOf(24, text.codePointCount(0, text.length)))
        return saved.alias(accountId, text.substring(0, end)) > 0
    }

    suspend fun setActiveAccount(accountId: String, nowMs: Long) = db.withTransaction {
        if (saved.get(accountId) == null) return@withTransaction false
        saved.deactivateOthers(accountId)
        saved.activate(accountId, nowMs) > 0
    }

    suspend fun removeSavedAccount(accountId: String, clearLocalData: Boolean) = db.withTransaction {
        saved.remove(accountId)
        if (clearLocalData) {
            saved.clearAccountPrefs(accountId)
            db.mediaCollectionDao().clear(accountId)
            saved.clearMediaSources(accountId)
            saved.clearExcludedFolders(accountId)
            saved.clearScannedFolders(accountId)
            saved.clearMediaFiles(accountId)
            saved.clearLibraryItems(accountId)
            saved.clearWorkFiles(accountId)
            saved.clearWatchProgress(accountId)
            saved.clearSyncMeta(accountId)
            saved.clearSourceSyncMeta(accountId)
        }
    }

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

    fun observePreferences(scope: SessionScope): Flow<AccountPrefEntity> =
        observe(scope, AccountPrefEntity("")) { id ->
            db.accountPrefDao().observe(id).map { it ?: AccountPrefEntity(id) }
        }

    suspend fun setGroupMultiSeasonTv(scope: SessionScope, enabled: Boolean) =
        updatePreferences(scope) { it.copy(groupMultiSeasonTv = enabled) }

    suspend fun setGroupMovieCollections(scope: SessionScope, enabled: Boolean) =
        updatePreferences(scope) { it.copy(groupMovieCollections = enabled) }

    suspend fun setWorkGroupHidden(scope: SessionScope, workId: String, hidden: Boolean) =
        write(scope, false) { db.libraryDao().setGroupHidden(it, workId, hidden) == 1 }

    fun observeCollections(scope: SessionScope): Flow<List<MediaCollectionEntity>> =
        observe(scope, emptyList()) { db.mediaCollectionDao().observe(it) }

    suspend fun listCollections(scope: SessionScope) =
        read(scope) { db.mediaCollectionDao().list(it) }.orEmpty()

    suspend fun getCollection(scope: SessionScope, collectionId: String) =
        read(scope) { db.mediaCollectionDao().get(it, collectionId) }

    suspend fun upsertOfficialCollection(
        scope: SessionScope, collectionId: String, name: String, posterUrl: String?, backdropUrl: String?,
        overview: String?, metaStatus: String, nowMs: Long
    ): Boolean = write(scope, false) { id ->
        saveOfficialCollection(id, collectionId, name, posterUrl, backdropUrl, overview, metaStatus, nowMs)
    }

    // A movie lookup supplies a summary only. Keep details already fetched for the collection.
    private suspend fun saveOfficialCollection(
        id: String, collectionId: String, name: String?, posterUrl: String?, backdropUrl: String?,
        overview: String?, metaStatus: String?, nowMs: Long
    ): Boolean {
        val dao = db.mediaCollectionDao()
        val old = dao.get(id, collectionId)
        if (collectionId.isBlank() || collectionId.startsWith("custom:") ||
            old != null && old.sourceType != CollectionSourceType.TMDB
        ) return false
        val title = name?.trim()?.takeIf { it.isNotEmpty() } ?: old?.name ?: collectionId
        val base = old ?: MediaCollectionEntity(id, collectionId, CollectionSourceType.TMDB, title)
        dao.upsert(base.copy(
            name = title, posterUrl = posterUrl ?: base.posterUrl, backdropUrl = backdropUrl ?: base.backdropUrl,
            overview = overview ?: base.overview, metaStatus = metaStatus ?: base.metaStatus, updatedAt = nowMs
        ))
        return true
    }

    suspend fun updateMovieCollectionLookup(
        scope: SessionScope, workId: String, expectedConfigVersion: Long, expectedTmdbId: String,
        collectionId: String?, collectionName: String?, collectionPosterUrl: String?, collectionBackdropUrl: String?,
        status: String, nowMs: Long
    ): Boolean = write(scope, false) { id ->
        val library = db.libraryDao()
        val work = library.getWork(id, workId) ?: return@write false
        val source = db.mediaSourceDao().get(id, work.sourceKey) ?: return@write false
        if (!source.enabled || !source.onlineMetadataEnabled || source.configVersion != expectedConfigVersion ||
            work.mediaType != MediaType.MOVIE || work.tmdbId != expectedTmdbId || expectedTmdbId.isBlank()
        ) return@write false
        val officialId = when (status) {
            CollectionLookupStatus.HAS_COLLECTION -> {
                if (collectionId == null || !saveOfficialCollection(id, collectionId, collectionName,
                        collectionPosterUrl, collectionBackdropUrl, null, null, nowMs)
                ) return@write false
                collectionId
            }
            CollectionLookupStatus.NONE -> null
            CollectionLookupStatus.FAILED, CollectionLookupStatus.PENDING -> work.tmdbCollectionId
            else -> return@write false
        }
        library.upsertAll(listOf(work.copy(tmdbCollectionId = officialId, collectionLookupStatus = status)))
        true
    }

    suspend fun setMovieCollectionOverride(
        scope: SessionScope, workId: String, overrideMode: String, customCollectionId: String? = null
    ): Boolean = write(scope, false) { id ->
        val target = when (overrideMode) {
            CollectionOverrideMode.ASSIGN -> {
                if (customCollectionId == null ||
                    db.mediaCollectionDao().get(id, customCollectionId)?.sourceType != CollectionSourceType.MANUAL
                ) return@write false
                customCollectionId
            }
            CollectionOverrideMode.EXCLUDE, CollectionOverrideMode.INHERIT -> null
            else -> return@write false
        }
        db.libraryDao().setCollectionOverride(id, workId, overrideMode, target) == 1
    }

    suspend fun createCustomCollection(
        scope: SessionScope, name: String, initialWorkIds: Collection<String>, nowMs: Long
    ): String? = write<String?>(scope, null) { id ->
        if (name.isBlank()) return@write null
        val library = db.libraryDao()
        val ids = initialWorkIds.distinct()
        for (chunk in ids.chunked(900)) {
            val rows = library.byWorkIds(id, chunk)
            if (rows.size != chunk.size || rows.any { it.mediaType != MediaType.MOVIE }) return@write null
        }
        val key = "custom:${UUID.randomUUID()}"
        db.mediaCollectionDao().upsert(MediaCollectionEntity(
            id, key, CollectionSourceType.MANUAL, name.trim(), updatedAt = nowMs
        ))
        for (workId in ids) library.setCollectionOverride(id, workId, CollectionOverrideMode.ASSIGN, key)
        key
    }

    suspend fun renameCollection(scope: SessionScope, collectionId: String, displayNameOverride: String?) =
        write(scope, false) { id ->
            db.mediaCollectionDao().rename(id, collectionId, displayNameOverride?.trim()?.ifEmpty { null }) == 1
        }

    suspend fun setCollectionCollapsed(scope: SessionScope, collectionId: String, collapsed: Boolean) =
        write(scope, false) { db.mediaCollectionDao().setCollapsed(it, collectionId, collapsed) == 1 }

    suspend fun dissolveCustomCollection(scope: SessionScope, collectionId: String) =
        write(scope, false) { id ->
            val dao = db.mediaCollectionDao()
            if (dao.get(id, collectionId)?.sourceType != CollectionSourceType.MANUAL) return@write false
            db.libraryDao().releaseCollection(id, collectionId)
            dao.delete(id, collectionId)
            true
        }

    suspend fun setFilterSmallFiles(scope: SessionScope, enabled: Boolean): Boolean =
        updatePreferences(scope) { old -> old.copy(filterSmallFiles = enabled) }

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
        if (old.sourcesMigrated && (old.tvDirName != next.tvDirName || old.movieDirName != next.movieDirName)) {
            changeSourceNames(id, old, next)
        } else if (!old.sourcesMigrated) {
            if (old.tvDirFid != null && old.tvDirFid != next.tvDirFid) {
                forgetDirectory(id, MediaType.TV, old.tvDirFid)
            }
            if (old.movieDirFid != null && old.movieDirFid != next.movieDirFid) {
                forgetDirectory(id, MediaType.MOVIE, old.movieDirFid)
            }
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

    // New installations never run MIGRATION_1_2. Seed the existing directory preferences once.
    internal suspend fun scanSources(scope: SessionScope): List<MediaSourceEntity> = write(scope, emptyList()) { id ->
        val prefs = db.accountPrefDao().get(id) ?: AccountPrefEntity(id)
        val dao = db.mediaSourceDao()
        if (!prefs.sourcesMigrated) {
            if (dao.list(id).isEmpty()) {
                val same = prefs.tvDirFid != null && prefs.tvDirFid == prefs.movieDirFid ||
                    prefs.tvDirFid == null && prefs.movieDirFid == null && prefs.tvDirName == prefs.movieDirName
                addDirectory(id, prefs.tvDirFid, prefs.tvDirName, if (same) SourceModeHint.AUTO else MediaType.TV)
                if (!same) addDirectory(id, prefs.movieDirFid, prefs.movieDirName, MediaType.MOVIE)
            }
            db.accountPrefDao().upsert(prefs.copy(sourcesMigrated = true))
        }
        dao.list(id)
    }

    private suspend fun addDirectory(id: String, fid: String?, name: String, mode: String) {
        val key = if (fid == null) "pending:$mode" else "fid:$fid"
        db.mediaSourceDao().upsert(MediaSourceEntity(id, key, fid, name, name, modeHint = mode))
        if (fid != null) db.libraryDao().attachLegacy(id, fid, key)
    }

    // Bridge the existing settings screen until it is replaced by source management.
    private suspend fun changeSourceNames(id: String, old: AccountPrefEntity, next: AccountPrefEntity) {
        val dao = db.mediaSourceDao()
        val changed = listOfNotNull(
            MediaType.TV.takeIf { old.tvDirName != next.tvDirName },
            MediaType.MOVIE.takeIf { old.movieDirName != next.movieDirName }
        )
        val retainedNames = listOf(next.tvDirName, next.movieDirName)
        for (source in dao.list(id)) {
            if (source.targetName !in listOf(old.tvDirName, old.movieDirName) ||
                source.sourceKey != "fid:${source.rootFid}" && !source.sourceKey.startsWith("pending:")
            ) continue
            if (source.targetName !in retainedNames) removeSource(id, source.sourceKey)
            else if (source.modeHint == SourceModeHint.AUTO && old.tvDirName == old.movieDirName) {
                val mode = if (source.targetName == next.tvDirName) MediaType.TV else MediaType.MOVIE
                dao.upsert(source.copy(modeHint = mode, configVersion = source.configVersion + 1))
            }
        }
        for (mode in changed) {
            val name = if (mode == MediaType.TV) next.tvDirName else next.movieDirName
            val same = next.tvDirName == next.movieDirName
            val existing = dao.list(id).firstOrNull { it.targetName == name }
            if (existing == null) addDirectory(id, null, name, if (same) SourceModeHint.AUTO else mode)
            else if (same && existing.modeHint != SourceModeHint.AUTO) {
                dao.upsert(existing.copy(modeHint = SourceModeHint.AUTO, configVersion = existing.configVersion + 1))
            }
        }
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
        if (!removeSource(id, sourceKey)) return@write false
        // An empty list after explicit removal is a user choice. Keep all watch history.
        val prefs = db.accountPrefDao().get(id) ?: AccountPrefEntity(id)
        if (!prefs.sourcesMigrated) db.accountPrefDao().upsert(prefs.copy(sourcesMigrated = true))
        true
    }

    private suspend fun removeSource(id: String, sourceKey: String): Boolean {
        val dao = db.mediaSourceDao()
        if (dao.delete(id, sourceKey) == 0) return false
        dao.deleteLinks(id, sourceKey)
        dao.deleteWorks(id, sourceKey)
        dao.deleteFiles(id, sourceKey)
        dao.deleteFolders(id, sourceKey)
        dao.deleteExclusions(id, sourceKey)
        dao.deleteScanState(id, sourceKey)
        return true
    }

    suspend fun setSourceOnlineMetadataEnabled(scope: SessionScope, sourceKey: String, enabled: Boolean): Boolean =
        write(scope, false) { db.mediaSourceDao().setOnlineMetadataEnabled(it, sourceKey, enabled) > 0 }

    suspend fun setSourceEnabled(scope: SessionScope, sourceKey: String, enabled: Boolean): Boolean =
        write(scope, false) { db.mediaSourceDao().setEnabled(it, sourceKey, enabled) > 0 }

    suspend fun setSourceModeHint(scope: SessionScope, sourceKey: String, modeHint: String): Boolean =
        write(scope, false) { id ->
            if (modeHint != SourceModeHint.AUTO && !MediaType.isValid(modeHint)) return@write false
            db.mediaSourceDao().setModeHint(id, sourceKey, modeHint) > 0
        }

    suspend fun addMediaSource(
        scope: SessionScope,
        rootFid: String,
        displayName: String,
        pathText: String,
        modeHint: String,
        onlineMetadataEnabled: Boolean,
        ancestorFids: List<String>,
        nowMs: Long = System.currentTimeMillis()
    ): AddSourceResult = write(scope, AddSourceResult.Rejected) { id ->
        val cleanFid = rootFid.trim()
        val cleanName = displayName.trim()
        if (cleanFid.isEmpty() || cleanName.isEmpty()) return@write AddSourceResult.Rejected
        if (modeHint != SourceModeHint.AUTO && !MediaType.isValid(modeHint)) return@write AddSourceResult.Rejected
        val dao = db.mediaSourceDao()
        val existing = dao.list(id)
        val scanned = dao.listScannedFolders(id)
        val normalizedPath = MediaSourceValidator.normalizePath(pathText.ifBlank { cleanName })
        val conflict = MediaSourceValidator.findConflict(
            candidateFid = cleanFid,
            candidatePath = normalizedPath,
            candidateAncestorFids = ancestorFids,
            existingSources = existing,
            scannedFolders = scanned
        )
        if (conflict != null) return@write AddSourceResult.Conflict(conflict)

        val entity = MediaSourceEntity(
            accountId = id,
            sourceKey = "fid:$cleanFid",
            rootFid = cleanFid,
            targetName = cleanName,
            displayName = cleanName,
            pathText = normalizedPath,
            modeHint = modeHint,
            enabled = true,
            onlineMetadataEnabled = onlineMetadataEnabled,
            configVersion = 1L,
            addedAt = nowMs
        )
        dao.upsert(entity)
        val prefs = db.accountPrefDao().get(id) ?: AccountPrefEntity(id)
        if (!prefs.sourcesMigrated) db.accountPrefDao().upsert(prefs.copy(sourcesMigrated = true))
        AddSourceResult.Added(entity)
    }

    fun observeExcludedFolders(scope: SessionScope): Flow<List<ExcludedFolderEntity>> =
        observe(scope, emptyList()) { db.mediaSourceDao().observeExcludedFolders(it) }

    suspend fun addExcludedFolder(
        scope: SessionScope,
        folderFid: String,
        sourceKey: String,
        displayName: String,
        pathText: String,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean = write(scope, false) { id ->
        val cleanFid = folderFid.trim()
        if (cleanFid.isEmpty() || cleanFid == "0") return@write false
        val dao = db.mediaSourceDao()
        dao.upsertExcludedFolder(
            ExcludedFolderEntity(
                accountId = id,
                folderFid = cleanFid,
                sourceKey = sourceKey,
                displayName = displayName.trim().ifEmpty { cleanFid },
                pathText = MediaSourceValidator.normalizePath(pathText.ifBlank { displayName }),
                addedAt = nowMs
            )
        )
        if (sourceKey.isNotBlank()) dao.bumpConfigVersion(id, sourceKey) else dao.bumpAllConfigVersions(id)
        true
    }

    suspend fun removeExcludedFolder(scope: SessionScope, folderFid: String): Boolean =
        write(scope, false) { id ->
            val dao = db.mediaSourceDao()
            if (dao.deleteExcludedFolder(id, folderFid) == 0) return@write false
            dao.bumpAllConfigVersions(id)
            true
        }

    suspend fun listAllScannedFolders(scope: SessionScope): List<ScannedFolderEntity> =
        read(scope) { db.mediaSourceDao().listScannedFolders(it) }.orEmpty()

    suspend fun listCompleteFolderSnapshots(scope: SessionScope): List<ScannedFolderSnapshot> =
        read(scope) { id ->
            val sources = db.mediaSourceDao().list(id).filter { it.enabled }.associateBy { it.sourceKey }
            if (sources.isEmpty()) return@read emptyList()
            val folders = db.mediaSourceDao().listScannedFolders(id)
                .filter { it.lastCompleteCheckAt > 0L && it.scanStatus != FolderScanStatus.DETACHED && it.sourceKey in sources }
            val filesDao = db.workFileDao()
            folders.mapNotNull { folder ->
                val source = sources[folder.sourceKey] ?: return@mapNotNull null
                val files = filesDao.liveFilesForFolder(id, folder.sourceKey, folder.folderFid)
                if (files.isEmpty()) null else ScannedFolderSnapshot(scope, source, folder, files)
            }
        }.orEmpty()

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
            db.libraryDao().attachLegacy(id, rootFid, target)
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

    // Idempotent repair for devices already upgraded to v2 before the migration fix:
    // disables superseded v1 sync_meta sources that were never manually added or edited.
    suspend fun reconcileMigratedSources(scope: SessionScope): Boolean = write(scope, false) { id ->
        val prefs = db.accountPrefDao().get(id) ?: return@write false
        if (!prefs.sourcesMigrated) return@write false
        val dao = db.mediaSourceDao()
        val sources = dao.list(id)
        if (sources.isEmpty()) return@write false
        val activeFids = listOfNotNull(
            prefs.tvDirFid?.takeIf { it.isNotBlank() },
            prefs.movieDirFid?.takeIf { it.isNotBlank() }
        ).toHashSet()
        var changed = false
        for (source in sources) {
            val root = source.rootFid ?: continue
            if (source.addedAt == 0L && source.configVersion == 1L && source.pathText.isEmpty() &&
                source.sourceKey == "fid:$root" && source.enabled && root !in activeFids
            ) {
                dao.upsert(source.copy(enabled = false, onlineMetadataEnabled = false, configVersion = 2L))
                changed = true
            }
        }
        val refreshed = if (changed) dao.list(id) else sources
        if (prefs.tvDirFid.isNullOrBlank() &&
            refreshed.none { it.enabled && (it.modeHint == MediaType.TV || it.modeHint == SourceModeHint.AUTO) } &&
            dao.get(id, "pending:${MediaType.TV}") == null
        ) {
            dao.upsert(MediaSourceEntity(id, "pending:${MediaType.TV}", null, prefs.tvDirName, prefs.tvDirName, modeHint = MediaType.TV))
            changed = true
        }
        if (prefs.movieDirFid.isNullOrBlank() &&
            refreshed.none { it.enabled && (it.modeHint == MediaType.MOVIE || it.modeHint == SourceModeHint.AUTO) } &&
            dao.get(id, "pending:${MediaType.MOVIE}") == null
        ) {
            dao.upsert(MediaSourceEntity(id, "pending:${MediaType.MOVIE}", null, prefs.movieDirName, prefs.movieDirName, modeHint = MediaType.MOVIE))
            changed = true
        }
        changed
    }

    suspend fun finishSourceScanBatch(
        scope: SessionScope, sourceKey: String, expectedConfigVersion: Long, scanBatchId: Long,
        mode: ScanMode, rrCursor: Long, nowMs: Long, canPruneMissing: Boolean = mode != ScanMode.QUICK
    ): Boolean = write(scope, false) { id ->
        val dao = db.mediaSourceDao()
        if (!dao.canScan(id, sourceKey, expectedConfigVersion, scanBatchId, "", "")) return@write false
        val meta = dao.scanMeta(id, sourceKey) ?: return@write false
        if (canPruneMissing && mode != ScanMode.QUICK && !dao.hasIncompleteFolders(id, sourceKey)) {
            pruneMissing(id, sourceKey, null, scanBatchId)
        }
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
        deferPruneUntilFinish: Boolean = false,
        completeChildFolderFids: Set<String>? = null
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
        if (complete && completeChildFolderFids != null) {
            val vanished = dao.directChildren(id, sourceKey, fid)
                .map { it.folderFid }
                .filter { it !in completeChildFolderFids }
            for (chunk in vanished.chunked(900)) dao.detachSubtrees(id, sourceKey, chunk)
            for (chunk in completeChildFolderFids.chunked(900)) dao.reattachChildren(id, sourceKey, fid, chunk)
        }
        if (files != null) {
            val links = db.workFileDao()
            links.upsertFiles(files)
            if (allowMissingConfirm) {
                links.markMissing(id, sourceKey, fid, scanBatchId)
                // A later folder in a multi-folder scan can still claim this file and its work link.
                if (!deferPruneUntilFinish && !dao.hasIncompleteFolders(id, sourceKey)) {
                    pruneMissing(id, sourceKey, fid, scanBatchId)
                }
            }
        }
        FolderWriteResult(false)
    }

    private suspend fun readFolderHistory(id: String, folder: ScannedFolderEntity): FolderHistory {
        val folders = db.mediaSourceDao()
        val library = db.libraryDao()
        val files = db.workFileDao()
        val key = folder.sourceKey
        val fid = folder.folderFid
        val ancestors = mutableListOf<String>()
        val visited = hashSetOf(fid)
        var parent = folder.parentFid
        while (parent.isNotBlank() && visited.add(parent)) {
            val row = folders.folder(id, key, parent) ?: break
            ancestors.add(row.folderName)
            parent = row.parentFid
        }
        val links = files.folderLinks(id, key, fid)
        val owners = links.map { it.workId }.distinct().chunked(900).flatMap { ids ->
            // A partial move must not take the remaining files in the former directory with it.
            val elsewhere = files.linkedElsewhere(id, key, fid, ids).toSet()
            library.byWorkIds(id, ids).filterNot { it.workId in elsewhere }
        }
        val linked = links.mapTo(hashSetOf()) { it.fileFid }
        val detached = library.detachedWorks(id, key, fid).filter { it.fid !in linked }.distinctBy { it.fid }
        val anchors = detached.map { WorkFileEntity(id, it.workId, it.fid, WorkFileRole.FEATURE) }
        return FolderHistory(ancestors.asReversed(), owners + detached + library.legacyFolders(id, key, fid), links + anchors)
    }

    suspend fun folderHistory(scope: SessionScope, folder: ScannedFolderEntity): FolderHistory? = read(scope) { id ->
        db.withTransaction { readFolderHistory(id, folder) }
    }

    private fun LibraryItemEntity.keepWhenFiltered() =
        userPinnedMediaType != null || groupingLocked || groupHidden || collectionOverride != CollectionOverrideMode.INHERIT

    suspend fun commitFolderAggregation(
        scope: SessionScope, sourceKey: String, expectedConfigVersion: Long, scanBatchId: Long,
        folderFid: String, works: List<LibraryItemEntity>, workFiles: List<WorkFileEntity>
    ): Boolean = write(scope, false) { id ->
        val sources = db.mediaSourceDao()
        val folder = sources.folder(id, sourceKey, folderFid) ?: return@write false
        val source = sources.get(id, sourceKey) ?: return@write false
        if (folder.lastScanBatchId != scanBatchId || folder.scanStatus != FolderScanStatus.COMPLETE ||
            !sources.canScan(id, sourceKey, expectedConfigVersion, scanBatchId, folderFid, folder.parentFid)
        ) return@write false
        val files = db.workFileDao()
        val library = db.libraryDao()
        val ids = works.mapTo(hashSetOf()) { it.workId }
        val fids = workFiles.mapTo(hashSetOf()) { it.fileFid }
        val seen = files.seenFiles(id, sourceKey, folderFid, scanBatchId).toHashSet()
        if (ids.size != works.size || fids.size != workFiles.size || !seen.containsAll(fids) ||
            ids != workFiles.mapTo(hashSetOf()) { it.workId } ||
            works.any { it.accountId != id || it.sourceKey != sourceKey || it.workId.isBlank() ||
                it.primaryFolderFid != folderFid || it.syncBatchId != scanBatchId } ||
            workFiles.any { it.accountId != id || it.fileFid.isBlank() }
        ) return@write false

        val previous = files.folderLinks(id, sourceKey, folderFid)
        val replaced = previous.filter { it.fileFid in seen }.mapTo(hashSetOf()) { it.workId }
        val detached = library.detachedWorks(id, sourceKey, folderFid)
        detached.filter { it.fid in seen }.mapTo(replaced) { it.workId }
        if (workFiles.any { it.role != WorkFileRole.EXTRA }) {
            replaced.addAll(library.legacyFolders(id, sourceKey, folderFid).map { it.workId })
        }
        for (chunk in ids.chunked(900)) {
            if (library.byWorkIds(id, chunk).any { it.workId !in replaced } ||
                files.linkedElsewhere(id, sourceKey, folderFid, chunk).isNotEmpty()
            ) return@write false
        }

        // Guard against concurrent manual pin/lock changes between folderHistory() and commit().
        val currentRows = (replaced + ids).chunked(900).flatMap { library.byWorkIds(id, it) }
        val coveredByIncoming = previous.filter { it.fileFid in fids }.mapTo(hashSetOf()) { it.workId } + ids
        val incomingById = works.associateBy { it.workId }
        val requiresReaggregation = currentRows.any { cur ->
            if (cur.workId !in coveredByIncoming) return@any false
            val inc = incomingById[cur.workId]
            // Rebuild matching cache entries if a lookup or reset finished during the scan.
            (inc != null && inc.sourceNameHash == cur.sourceNameHash &&
                (inc.tmdbId != cur.tmdbId || inc.tmdbCheckedAt != cur.tmdbCheckedAt ||
                    inc.metaCheckedAt != cur.metaCheckedAt || inc.classificationSource != cur.classificationSource)) ||
                cur.userPinnedMediaType != inc?.userPinnedMediaType ||
                cur.groupingLocked != inc?.groupingLocked ||
                (cur.classificationSource == ClassificationSource.MANUAL && inc?.classificationSource != ClassificationSource.MANUAL)
        }
        val finalWorks: List<LibraryItemEntity>
        val finalWorkFiles: List<WorkFileEntity>
        if (requiresReaggregation) {
            val freshHistory = readFolderHistory(id, folder)
            val currentMediaFiles = fids.chunked(900).flatMap { files.filesByFids(id, it) }
            val reaggregated = WorkAggregator.aggregate(
                folder, freshHistory.ancestorNames, currentMediaFiles, source, freshHistory.works, freshHistory.links
            )
            finalWorks = reaggregated.works
            finalWorkFiles = reaggregated.workFiles
        } else {
            finalWorks = works
            finalWorkFiles = workFiles
        }
        val finalIds = finalWorks.mapTo(hashSetOf()) { it.workId }
        val finalFids = finalWorkFiles.mapTo(hashSetOf()) { it.fileFid }

        // Repeated filtering leaves no links, so keep the detached file anchor as well.
        val filteredOutFids = seen - finalFids
        val filteredOutOwners = previous.filter { it.fileFid in filteredOutFids }.mapTo(hashSetOf()) { it.workId }
        val removedIds = replaced - finalIds
        val preserveDetached = currentRows.filter {
            it.workId in removedIds && (it.workId in filteredOutOwners || it.fid in filteredOutFids) &&
                it.keepWhenFiltered()
        }.mapTo(hashSetOf()) { it.workId }
        val toDelete = removedIds - preserveDetached

        // Keep unseen links until two complete independent scans confirm their absence.
        for (chunk in seen.chunked(900)) files.deleteFileLinks(id, chunk)
        for (chunk in preserveDetached.chunked(900)) library.markDetached(id, chunk)
        for (chunk in toDelete.chunked(900)) library.deleteReplaced(id, chunk)
        if (folder.parentFid.isNotEmpty() && finalWorkFiles.any { it.role != WorkFileRole.EXTRA }) {
            deleteEmptyLegacyAncestors(id, sourceKey, folder.parentFid)
        }
        val anchors = detached.map { WorkFileEntity(id, it.workId, it.fid, WorkFileRole.FEATURE) }
        library.upsertAll(WorkAggregator.restoreGrouping(finalWorks, finalWorkFiles, currentRows, anchors + previous))
        files.upsertLinks(finalWorkFiles)
        if (previous.any { it.fileFid !in seen } || replaced.any { it !in finalIds }) {
            for (chunk in replaced.chunked(900)) library.recountEpisodes(id, chunk)
        }
        true
    }

    /**
     * Dedicated offline re-aggregation path for cached folders that already completed at least one
     * full scan. Validates session, enabled source, configVersion and exclusions without relaxing
     * online batch-id guards on [commitFolderAggregation].
     */
    suspend fun reaggregateFolderOffline(
        scope: SessionScope,
        sourceKey: String,
        expectedConfigVersion: Long,
        folderFid: String,
        filterSmallFiles: Boolean = false,
        smallFileThresholdBytes: Long = 30L * 1024L * 1024L
    ): Boolean = write(scope, false) { id ->
        val sources = db.mediaSourceDao()
        val folder = sources.folder(id, sourceKey, folderFid) ?: return@write false
        val source = sources.get(id, sourceKey) ?: return@write false
        if (folder.lastCompleteCheckAt <= 0L || folder.scanStatus == FolderScanStatus.DETACHED ||
            !sources.canScan(id, sourceKey, expectedConfigVersion, null, folderFid, folder.parentFid)
        ) return@write false

        val filesDao = db.workFileDao()
        val library = db.libraryDao()
        val liveFiles = filesDao.liveFilesForFolder(id, sourceKey, folderFid)
        val liveFids = liveFiles.mapTo(hashSetOf()) { it.fileFid }
        val candidateFiles = if (filterSmallFiles) {
            liveFiles.filter { it.sizeBytes <= 0L || it.sizeBytes >= smallFileThresholdBytes }
        } else {
            liveFiles
        }
        val history = readFolderHistory(id, folder)
        val completeView = folder.copy(scanStatus = FolderScanStatus.COMPLETE)
        val aggregated = WorkAggregator.aggregate(
            completeView, history.ancestorNames, candidateFiles, source, history.works, history.links
        )
        val finalWorks = aggregated.works
        val finalWorkFiles = aggregated.workFiles
        val finalIds = finalWorks.mapTo(hashSetOf()) { it.workId }
        val finalFids = finalWorkFiles.mapTo(hashSetOf()) { it.fileFid }

        val previous = filesDao.folderLinks(id, sourceKey, folderFid)
        val replaced = previous.filter { it.fileFid in liveFids }.mapTo(hashSetOf()) { it.workId }
        val detached = library.detachedWorks(id, sourceKey, folderFid)
        detached.filter { it.fid in liveFids }.mapTo(replaced) { it.workId }
        if (finalWorkFiles.any { it.role != WorkFileRole.EXTRA }) {
            replaced.addAll(library.legacyFolders(id, sourceKey, folderFid).map { it.workId })
        }
        for (chunk in finalIds.chunked(900)) {
            if (library.byWorkIds(id, chunk).any { it.workId !in replaced } ||
                filesDao.linkedElsewhere(id, sourceKey, folderFid, chunk).isNotEmpty()
            ) return@write false
        }

        val currentRows = (replaced + finalIds).chunked(900).flatMap { library.byWorkIds(id, it) }
        val filteredOutFids = liveFids - finalFids
        val filteredOutOwners = previous.filter { it.fileFid in filteredOutFids }.mapTo(hashSetOf()) { it.workId }
        val removedIds = replaced - finalIds
        val preserveDetached = currentRows.filter {
            it.workId in removedIds && (it.workId in filteredOutOwners || it.fid in filteredOutFids) &&
                it.keepWhenFiltered()
        }.mapTo(hashSetOf()) { it.workId }
        val toDelete = removedIds - preserveDetached

        for (chunk in liveFids.chunked(900)) filesDao.deleteFileLinks(id, chunk)
        for (chunk in preserveDetached.chunked(900)) library.markDetached(id, chunk)
        for (chunk in toDelete.chunked(900)) library.deleteReplaced(id, chunk)
        if (folder.parentFid.isNotEmpty() && finalWorkFiles.any { it.role != WorkFileRole.EXTRA }) {
            deleteEmptyLegacyAncestors(id, sourceKey, folder.parentFid)
        }
        library.upsertAll(WorkAggregator.restoreGrouping(finalWorks, finalWorkFiles, currentRows, history.links))
        filesDao.upsertLinks(finalWorkFiles)
        if (previous.any { it.fileFid !in liveFids } || replaced.any { it !in finalIds }) {
            for (chunk in replaced.chunked(900)) library.recountEpisodes(id, chunk)
        }
        true
    }

    private suspend fun deleteEmptyLegacyAncestors(id: String, sourceKey: String, startParentFid: String) {
        val sources = db.mediaSourceDao()
        val library = db.libraryDao()
        val visited = hashSetOf<String>()
        var current = startParentFid
        while (current.isNotEmpty() && visited.add(current)) {
            library.deleteEmptyLegacyContainer(id, sourceKey, current)
            current = sources.folder(id, sourceKey, current)?.parentFid.orEmpty()
        }
    }

    private suspend fun pruneMissing(id: String, key: String, parent: String?, batch: Long) {
        val dao = db.workFileDao()
        for (fids in dao.confirmedMissing(id, key, parent, batch).chunked(900)) {
            val affected = dao.owners(id, fids)
            dao.deleteFileLinks(id, fids)
            dao.deleteMissingFiles(id, key, fids)
            db.libraryDao().markDetached(id, affected)
            db.libraryDao().recountEpisodes(id, affected)
        }
    }

    fun observeActiveWorks(scope: SessionScope, mediaType: String): Flow<List<LibraryItemEntity>> =
        observe(scope, emptyList()) { db.libraryDao().observeActiveWorks(it, mediaType) }.distinctUntilChanged()

    suspend fun listActiveWorks(scope: SessionScope, mediaType: String): List<LibraryItemEntity> =
        read(scope) { db.libraryDao().listActiveWorks(it, mediaType) }.orEmpty()

    suspend fun searchActiveWorks(scope: SessionScope, mediaType: String, query: String): List<LibraryItemEntity> =
        read(scope) { id ->
            val keyword = query.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
            db.libraryDao().searchActiveWorks(id, mediaType, keyword)
        }.orEmpty()

    suspend fun getWork(scope: SessionScope, workId: String): LibraryItemEntity? =
        read(scope) { db.libraryDao().getWork(it, workId) }

    suspend fun listWorkFiles(scope: SessionScope, workId: String): List<WorkMediaFile> =
        read(scope) { id ->
            db.withTransaction {
                if (db.libraryDao().getWork(id, workId) == null) emptyList()
                else db.workFileDao().listWorkFiles(id, workId)
            }
        }.orEmpty()

    suspend fun findWorksByFileFids(scope: SessionScope, fileFids: Collection<String>): List<LibraryItemEntity> =
        read(scope) { id ->
            fileFids.chunked(900).flatMap { db.libraryDao().findWorksByFileFids(id, it) }.distinctBy { it.workId }
        }.orEmpty()

    suspend fun routeCandidates(scope: SessionScope, fid: String): List<LibraryItemEntity> =
        read(scope) { db.libraryDao().routeCandidates(it, fid) }.orEmpty()

    private fun LibraryItemEntity.clearDerivedGrouping() = copy(
        seriesTitle = null, seriesPosterUrl = null, tmdbCollectionId = null,
        collectionLookupStatus = CollectionLookupStatus.PENDING
    )

    private fun LibraryItemEntity.changeType(target: String) = clearDerivedGrouping().copy(
        mediaType = target, groupHidden = false,
        collectionOverride = CollectionOverrideMode.INHERIT, customCollectionId = null
    )

    suspend fun updateWorkMetadata(scope: SessionScope, item: LibraryItemEntity, version: Long): Boolean =
        write(scope, false) { id ->
            val dao = db.libraryDao()
            val row = dao.getWork(id, item.workId) ?: return@write false
            val source = db.mediaSourceDao().get(id, row.sourceKey) ?: return@write false
            if (source.configVersion != version || !source.onlineMetadataEnabled || item.sourceKey != row.sourceKey ||
                item.mediaType != row.mediaType || item.sourceNameHash != row.sourceNameHash
            ) return@write false
            val status = when {
                !item.tmdbMatched -> TmdbMatchStatus.NO_MATCH
                item.posterUrl.isNullOrBlank() -> TmdbMatchStatus.MATCHED_NO_POSTER
                else -> TmdbMatchStatus.MATCHED
            }
            val base = if (item.tmdbId == row.tmdbId) row else row.clearDerivedGrouping()
            dao.upsertAll(listOf(base.copy(tmdbId = item.tmdbId, posterUrl = item.posterUrl,
                rating = item.rating, year = item.year ?: row.year, overview = item.overview,
                tmdbMatched = item.tmdbMatched, tmdbCheckedAt = item.tmdbCheckedAt, tmdbStatus = status)))
            true
        }

    suspend fun updateWorkTmdbResult(
        scope: SessionScope,
        workId: String,
        expectedConfigVersion: Long,
        expectedSourceNameHash: String,
        match: TmdbMatch?,
        checkedAt: Long,
        allowReclassify: Boolean
    ): Boolean = write(scope, false) { id ->
        val dao = db.libraryDao()
        val row = dao.getWork(id, workId) ?: return@write false
        val source = db.mediaSourceDao().get(id, row.sourceKey) ?: return@write false
        if (!source.enabled || !source.onlineMetadataEnabled || source.configVersion != expectedConfigVersion ||
            row.sourceNameHash != expectedSourceNameHash
        ) return@write false

        if (match == null) {
            if (row.tmdbMatched) return@write false
            dao.upsertAll(listOf(row.copy(
                tmdbMatched = false,
                tmdbCheckedAt = checkedAt,
                tmdbStatus = TmdbMatchStatus.NO_MATCH
            )))
            return@write true
        }

        val reclassify = allowReclassify &&
            MediaType.isValid(match.mediaType) &&
            match.mediaType != row.mediaType &&
            row.userPinnedMediaType == null &&
            !row.groupingLocked &&
            row.classificationSource != ClassificationSource.MANUAL &&
            source.modeHint == SourceModeHint.AUTO
        // Reject stale cross-type metadata (e.g. a late movie match arriving after pinning to TV).
        if (!reclassify && MediaType.isValid(match.mediaType) && match.mediaType != row.mediaType) {
            return@write false
        }
        val nextMediaType = if (reclassify) match.mediaType else row.mediaType
        val nextEpisodeCount = if (reclassify) {
            syncWorkFileRolesForMediaType(id, row, nextMediaType)
        } else {
            row.actualEpisodeCount
        }
        val nextClassification = if (reclassify) ClassificationSource.TMDB else row.classificationSource
        val nextSeason = if (nextMediaType == MediaType.TV) (row.explicitSeasonNumber ?: match.seasonNumber).coerceAtLeast(0) else 1
        val encodedGenres = TmdbCatalog.encodeGenreIds(match.genreIds).ifEmpty {
            if (!reclassify && row.tmdbId == match.tmdbId) row.genreIds else ""
        }
        val encodedRegions = TmdbCatalog.encodeRegionCodes(match.regionCodes).ifEmpty {
            if (!reclassify && row.tmdbId == match.tmdbId) row.regionCodes else ""
        }
        val metaComplete = encodedGenres.isNotEmpty() && encodedRegions.isNotEmpty()
        val nextTmdbStatus = if (match.posterUrl.isNullOrBlank()) {
            TmdbMatchStatus.MATCHED_NO_POSTER
        } else {
            TmdbMatchStatus.MATCHED
        }
        val base = when {
            reclassify -> row.changeType(nextMediaType)
            row.tmdbId != match.tmdbId -> row.clearDerivedGrouping()
            else -> row
        }
        dao.upsertAll(listOf(base.copy(
            seriesTitle = if (nextMediaType == MediaType.TV) match.seriesTitle ?: base.seriesTitle else null,
            seriesPosterUrl = if (nextMediaType == MediaType.TV) match.seriesPosterUrl ?: base.seriesPosterUrl else null,
            actualEpisodeCount = nextEpisodeCount,
            tmdbId = match.tmdbId,
            seasonNumber = nextSeason,
            posterUrl = match.posterUrl,
            year = match.year ?: row.year,
            rating = match.rating,
            overview = match.overview,
            tmdbMatched = true,
            tmdbCheckedAt = checkedAt,
            genreIds = encodedGenres,
            regionCodes = encodedRegions,
            tmdbStatus = nextTmdbStatus,
            metaEnrichStatus = if (metaComplete) MetaEnrichStatus.COMPLETE else MetaEnrichStatus.PENDING,
            metaCheckedAt = if (metaComplete) checkedAt else 0L,
            classificationSource = nextClassification
        )))
        true
    }

    suspend fun updateWorkMetaBackfill(
        scope: SessionScope,
        workId: String,
        expectedConfigVersion: Long,
        expectedTmdbId: String,
        genreIds: List<Int>,
        regionCodes: List<String>,
        posterUrl: String?,
        year: String?,
        rating: String?,
        overview: String?,
        status: String,
        checkedAt: Long,
        seriesTitle: String? = null,
        seriesPosterUrl: String? = null
    ): Boolean = write(scope, false) { id ->
        val dao = db.libraryDao()
        val row = dao.getWork(id, workId) ?: return@write false
        val source = db.mediaSourceDao().get(id, row.sourceKey) ?: return@write false
        if (!source.enabled || !source.onlineMetadataEnabled || source.configVersion != expectedConfigVersion ||
            !row.tmdbMatched || row.tmdbId != expectedTmdbId
        ) return@write false

        val encodedGenres = TmdbCatalog.encodeGenreIds(genreIds).ifEmpty { row.genreIds }
        val encodedRegions = TmdbCatalog.encodeRegionCodes(regionCodes).ifEmpty { row.regionCodes }
        val nextPoster = row.posterUrl?.takeIf { it.isNotBlank() } ?: posterUrl
        val nextTmdbStatus = if (row.tmdbStatus == TmdbMatchStatus.MATCHED_NO_POSTER && !nextPoster.isNullOrBlank()) {
            TmdbMatchStatus.MATCHED
        } else {
            row.tmdbStatus
        }
        dao.upsertAll(listOf(row.copy(
            posterUrl = nextPoster,
            seriesTitle = if (row.mediaType == MediaType.TV && row.seriesTitle.isNullOrBlank())
                seriesTitle else row.seriesTitle,
            seriesPosterUrl = if (row.mediaType == MediaType.TV && row.seriesPosterUrl.isNullOrBlank())
                seriesPosterUrl else row.seriesPosterUrl,
            year = row.year?.takeIf { it.isNotBlank() } ?: year,
            rating = row.rating?.takeIf { it.isNotBlank() } ?: rating,
            overview = row.overview?.takeIf { it.isNotBlank() } ?: overview,
            genreIds = encodedGenres,
            regionCodes = encodedRegions,
            tmdbStatus = nextTmdbStatus,
            metaEnrichStatus = status,
            metaCheckedAt = checkedAt
        )))
        true
    }

    suspend fun pinWorkMediaType(scope: SessionScope, workId: String, targetMediaType: String): Boolean =
        write(scope, false) { id ->
            if (!MediaType.isValid(targetMediaType)) return@write false
            val dao = db.libraryDao()
            val row = dao.getWork(id, workId) ?: return@write false
            if (row.mediaType == targetMediaType && row.userPinnedMediaType == targetMediaType &&
                row.classificationSource == ClassificationSource.MANUAL && row.groupingLocked
            ) return@write true

            val typeChanged = row.mediaType != targetMediaType
            val nextEpisodeCount = if (typeChanged) {
                syncWorkFileRolesForMediaType(id, row, targetMediaType)
            } else {
                row.actualEpisodeCount
            }
            val updated = if (typeChanged) {
                row.changeType(targetMediaType).copy(
                    actualEpisodeCount = nextEpisodeCount,
                    tmdbId = null,
                    seasonNumber = if (targetMediaType == MediaType.TV) (row.explicitSeasonNumber ?: row.seasonNumber).coerceAtLeast(0) else 1,
                    posterUrl = null,
                    rating = null,
                    overview = null,
                    tmdbMatched = false,
                    tmdbCheckedAt = 0L,
                    genreIds = "",
                    regionCodes = "",
                    tmdbStatus = TmdbMatchStatus.PENDING,
                    metaEnrichStatus = MetaEnrichStatus.PENDING,
                    metaCheckedAt = 0L,
                    classificationSource = ClassificationSource.MANUAL,
                    userPinnedMediaType = targetMediaType,
                    groupingLocked = true
                )
            } else {
                row.copy(
                    classificationSource = ClassificationSource.MANUAL,
                    userPinnedMediaType = targetMediaType,
                    groupingLocked = true
                )
            }
            dao.upsertAll(listOf(updated))
            true
        }

    suspend fun resetWorkForReidentify(scope: SessionScope, workId: String): Boolean =
        write(scope, false) { id ->
            val dao = db.libraryDao()
            val row = dao.getWork(id, workId) ?: return@write false
            val nextClassification = if (row.classificationSource == ClassificationSource.TMDB) {
                ClassificationSource.AUTO_RULE
            } else {
                row.classificationSource
            }
            dao.upsertAll(listOf(row.clearDerivedGrouping().copy(
                tmdbId = null,
                posterUrl = null,
                rating = null,
                overview = null,
                tmdbMatched = false,
                tmdbCheckedAt = 0L,
                genreIds = "",
                regionCodes = "",
                tmdbStatus = TmdbMatchStatus.PENDING,
                metaEnrichStatus = MetaEnrichStatus.PENDING,
                metaCheckedAt = 0L,
                classificationSource = nextClassification
            )))
            true
        }

    private suspend fun syncWorkFileRolesForMediaType(
        id: String,
        row: LibraryItemEntity,
        targetMediaType: String
    ): Int? {
        val dao = db.workFileDao()
        val links = dao.listLinksForWork(id, row.workId)
        val main = links.filter { it.role != WorkFileRole.EXTRA }
        if (main.isEmpty()) {
            return if (targetMediaType == MediaType.TV) row.actualEpisodeCount else null
        }
        return if (targetMediaType == MediaType.TV) {
            val missingKeys = main.filter { it.episodeGroupKey.isBlank() }.map { it.fileFid }
            val filesByFid = if (missingKeys.isEmpty()) emptyMap()
            else missingKeys.chunked(900).flatMap { dao.filesByFids(id, it) }.associateBy { it.fileFid }
            val updated = main.map { link ->
                val groupKey = link.episodeGroupKey.ifBlank {
                    filesByFid[link.fileFid]?.let { WorkAggregator.episodeGroupKeyFor(it.rawName) }.orEmpty()
                }
                link.copy(role = WorkFileRole.EPISODE, episodeGroupKey = groupKey)
            }
            dao.upsertLinks(updated)
            updated.map { it.episodeGroupKey.ifEmpty { "file:${it.fileFid}" } }.distinct().size
        } else {
            val role = if (main.size > 1) WorkFileRole.VERSION else WorkFileRole.FEATURE
            // Preserve episodeGroupKey so TV -> MOVIE -> TV round-trips retain multi-version episode grouping.
            dao.upsertLinks(main.map { it.copy(role = role) })
            null
        }
    }

    fun observeHomeResume(scope: SessionScope, mediaType: String): Flow<ResolvedResume?> =
        observe<ResolvedResume?>(scope, null) {
            db.invalidationTracker.createFlow("watch_progress", "work_files", "library_items", "media_files",
                "media_sources", "scanned_folders", "excluded_folders").map { resolveHomeResume(scope, mediaType) }
        }.distinctUntilChanged()

    private suspend fun <T> resolveProgress(
        scope: SessionScope, resolve: ProgressResolver.(List<WatchProgressEntity>, List<WorkFileEntity>) -> T?
    ): T? = read(scope) { id ->
        db.withTransaction {
            val records = db.watchProgressDao().listForAccount(id)
            if (records.isEmpty()) return@withTransaction null
            val sources = db.mediaSourceDao()
            val links = db.workFileDao()
            val excluded = sources.listExcludedFolders(id)
            val scanned = sources.listScannedFolders(id)
            val hasDetached = scanned.any { it.scanStatus == FolderScanStatus.DETACHED }
            val watchedLinks = links.watchedLinks(id)
            ProgressResolver(
                id, links.watchedWorks(id), watchedLinks, sources.list(id), excluded,
                scannedFolders = if (excluded.isEmpty() && !hasDetached) emptyList() else scanned,
                mediaFiles = if (excluded.isEmpty() && !hasDetached) emptyList() else links.watchedFiles(id)
            ).resolve(records, watchedLinks)
        }
    }

    suspend fun resolveLatestProgressByWorkIds(scope: SessionScope, workIds: Collection<String>) =
        resolveProgress(scope) { records, _ -> resolveLatestByWorkIds(records, workIds.toSet()) }.orEmpty()

    suspend fun resolveCompletedMainWorkIds(scope: SessionScope, workIds: Collection<String>) =
        resolveProgress(scope) { records, links -> resolveCompletedMainWorkIds(records, links, workIds.toSet()) }.orEmpty()

    suspend fun resolveWorkFileProgressMap(scope: SessionScope, workId: String) =
        resolveProgress(scope) { records, _ -> resolveFileProgressMap(records, workId) }.orEmpty()

    suspend fun resolveHomeResume(scope: SessionScope, targetMediaType: String): ResolvedResume? =
        resolveProgress(scope) { records, _ -> resolveHomeResume(records, targetMediaType) }

    suspend fun resolveWorkResume(scope: SessionScope, workId: String): WatchProgressEntity? =
        resolveProgress(scope) { records, _ -> resolveWorkResume(records, workId) }

    suspend fun resolveFileProgress(scope: SessionScope, workId: String, fileFid: String): WatchProgressEntity? =
        resolveProgress(scope) { records, _ -> resolveWorkResume(records.filter { it.fileFid == fileFid }, workId) }

    suspend fun preferredVersions(scope: SessionScope, workId: String, groups: Map<String, String>): Set<String> =
        resolveProgress(scope) { records, _ ->
            records.filter { !groups[it.fileFid].isNullOrBlank() }
                .groupBy { groups[it.fileFid] }.values.mapNotNullTo(hashSetOf()) {
                    resolveWorkResume(it, workId)?.fileFid
                }
        }.orEmpty()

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
    ): Boolean = saveProgressForFile(scope, mediaType, containerFid, fileFid, positionMs, durationMs,
        completed, preferredQuality, nowMs)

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
