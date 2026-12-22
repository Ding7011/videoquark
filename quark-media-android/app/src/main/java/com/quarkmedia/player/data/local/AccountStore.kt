package com.quarkmedia.player.data.local

import androidx.room.withTransaction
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
        val page = items.map { item ->
            if (item.accountId.isNotEmpty() && item.accountId != id) return@write false
            item.copy(accountId = id, mediaType = mediaType, dirFid = dirFid, syncBatchId = syncBatchId)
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

    suspend fun saveProgress(
        scope: SessionScope, mediaType: String, containerFid: String, fileFid: String,
        positionMs: Long, durationMs: Long, completed: Boolean, preferredQuality: String?, nowMs: Long
    ): Boolean = write(scope, false) { id ->
        if (!MediaType.isValid(mediaType)) return@write false
        db.watchProgressDao().upsert(
            WatchProgressEntity(id, mediaType, containerFid, fileFid, positionMs, durationMs,
                completed, preferredQuality, nowMs)
        )
        true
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
