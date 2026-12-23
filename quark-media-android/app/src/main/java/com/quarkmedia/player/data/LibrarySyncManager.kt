package com.quarkmedia.player.data

import com.quarkmedia.player.data.local.AccountPrefEntity
import com.quarkmedia.player.data.local.AccountStore
import com.quarkmedia.player.data.local.LibraryItemEntity
import com.quarkmedia.player.data.local.MediaType
import com.quarkmedia.player.data.local.SessionScope
import com.quarkmedia.player.data.tmdb.TmdbClient
import com.quarkmedia.player.data.tmdb.TmdbLookupResult
import com.quarkmedia.player.data.tmdb.TmdbNameParser
import com.quarkmedia.player.domain.CloudError
import com.quarkmedia.player.domain.Drive
import com.quarkmedia.player.domain.Entry
import com.quarkmedia.player.domain.Issue
import com.quarkmedia.player.domain.MergedPage
import com.quarkmedia.player.domain.mergePages
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

interface LibrarySyncStore {
    fun isCurrent(scope: SessionScope): Boolean
    suspend fun loadPreferences(scope: SessionScope): AccountPrefEntity
    suspend fun saveDirectoryFid(scope: SessionScope, mediaType: String, dirFid: String): Boolean
    fun observeLibrary(scope: SessionScope, mediaType: String, dirFid: String): Flow<List<LibraryItemEntity>>
    suspend fun listLibrary(scope: SessionScope, mediaType: String, dirFid: String): List<LibraryItemEntity>
    suspend fun beginSyncBatch(scope: SessionScope, mediaType: String, dirFid: String, nowMs: Long): Long?
    suspend fun upsertLibraryItems(
        scope: SessionScope, mediaType: String, dirFid: String, syncBatchId: Long, items: List<LibraryItemEntity>
    ): Boolean
    suspend fun completeSyncBatchAndPrune(
        scope: SessionScope, mediaType: String, dirFid: String, syncBatchId: Long, completeReachEnd: Boolean, nowMs: Long
    ): Boolean
    suspend fun updateTmdbMetadata(scope: SessionScope, item: LibraryItemEntity): Boolean
}

class AccountStoreSyncStore(private val accountStore: AccountStore) : LibrarySyncStore {
    override fun isCurrent(scope: SessionScope) = accountStore.isCurrent(scope)
    override suspend fun loadPreferences(scope: SessionScope) = accountStore.loadPreferences(scope)
    override suspend fun saveDirectoryFid(scope: SessionScope, mediaType: String, dirFid: String) =
        accountStore.saveDirectoryFid(scope, mediaType, dirFid)
    override fun observeLibrary(scope: SessionScope, mediaType: String, dirFid: String) =
        accountStore.observeLibrary(scope, mediaType, dirFid)
    override suspend fun listLibrary(scope: SessionScope, mediaType: String, dirFid: String) =
        accountStore.listLibrary(scope, mediaType, dirFid)
    override suspend fun beginSyncBatch(scope: SessionScope, mediaType: String, dirFid: String, nowMs: Long) =
        accountStore.beginSyncBatch(scope, mediaType, dirFid, nowMs)

    override suspend fun upsertLibraryItems(
        scope: SessionScope, mediaType: String, dirFid: String, syncBatchId: Long, items: List<LibraryItemEntity>
    ) = accountStore.upsertLibraryItems(scope, mediaType, dirFid, syncBatchId, items)

    override suspend fun completeSyncBatchAndPrune(
        scope: SessionScope, mediaType: String, dirFid: String, syncBatchId: Long, completeReachEnd: Boolean, nowMs: Long
    ) = accountStore.completeSyncBatchAndPrune(scope, mediaType, dirFid, syncBatchId, completeReachEnd, nowMs)

    override suspend fun updateTmdbMetadata(scope: SessionScope, item: LibraryItemEntity) = with(item) {
        accountStore.updateTmdbMetadata(scope, mediaType, dirFid, fid, tmdbId, seasonNumber, posterUrl,
            year, rating, overview, tmdbMatched, tmdbCheckedAt, sourceNameHash)
    }
}

sealed class SyncOutcome(open val dirFid: String?, val totalCount: Int = 0, val newlyAddedCount: Int = 0) {
    class Success(override val dirFid: String, total: Int, added: Int) : SyncOutcome(dirFid, total, added)
    class MissingDirectory(dirFid: String?) : SyncOutcome(dirFid)
    class Failed(val issue: Issue, dirFid: String?, total: Int, added: Int) : SyncOutcome(dirFid, total, added)
    class Cancelled(dirFid: String?, total: Int, added: Int) : SyncOutcome(dirFid, total, added)
    class Superseded(dirFid: String?, total: Int, added: Int) : SyncOutcome(dirFid, total, added)
    class SessionChanged(dirFid: String?, total: Int, added: Int) : SyncOutcome(dirFid, total, added)
}

data class EnrichSummary(val matched: Int, val noMatch: Int, val skipped: Int, val transientErrors: Int)

class LibrarySyncManager(
    private val store: LibrarySyncStore,
    private val tmdb: TmdbClient,
    private val now: () -> Long = System::currentTimeMillis
) {
    constructor(accountStore: AccountStore, tmdb: TmdbClient) : this(AccountStoreSyncStore(accountStore), tmdb)

    // Serialize read/merge/write with metadata updates, never with either network request.
    private val writes = Mutex()

    fun observeLibrary(scope: SessionScope, mediaType: String, dirFid: String) =
        store.observeLibrary(scope, mediaType, dirFid)

    private suspend fun checkSession(scope: SessionScope) {
        currentCoroutineContext().ensureActive()
        if (!store.isCurrent(scope)) throw CloudError(Issue.SESSION)
    }

    private inner class Pages(val scope: SessionScope, val drive: Drive, val fid: String) {
        private var merged = MergedPage(emptyList(), emptySet(), true)
        val more get() = merged.more
        var number = 1
            private set

        suspend fun next(): List<Entry> {
            checkSession(scope)
            val page = drive.list(fid, number)
            checkSession(scope)
            val old = merged
            merged = mergePages(old.items, old.seenRawFids, page)
            // A replay marked as the final page is not proof that the scan reached the end.
            if (!page.more && (page.rawFids.isNotEmpty() || page.items.isNotEmpty()) &&
                merged.seenRawFids.size == old.seenRawFids.size
            ) throw CloudError(Issue.REPEAT)
            number++
            return merged.items.subList(old.items.size, merged.items.size)
        }
    }

    private suspend fun findRootFolder(scope: SessionScope, drive: Drive, name: String): String? {
        val pages = Pages(scope, drive, "0")
        while (pages.more) {
            pages.next().firstOrNull { it.folder && it.name == name && it.fid.isNotBlank() }?.let { return it.fid }
        }
        return null
    }

    private fun AccountPrefEntity.directory(mediaType: String) =
        if (mediaType == MediaType.TV) tvDirName to tvDirFid else movieDirName to movieDirFid

    suspend fun syncDirectory(
        scope: SessionScope, drive: Drive, mediaType: String, expectedDirName: String? = null
    ): SyncOutcome {
        var dirFid: String? = null
        var total = 0
        var added = 0
        fun rejected() = if (store.isCurrent(scope)) SyncOutcome.Superseded(dirFid, total, added)
            else SyncOutcome.SessionChanged(dirFid, total, added)

        try {
            checkSession(scope)
            if (!scope.persistent) return SyncOutcome.Failed(Issue.IDENTITY, null, 0, 0)
            if (!MediaType.isValid(mediaType)) return SyncOutcome.Failed(Issue.UNSUPPORTED, null, 0, 0)
            val original = store.loadPreferences(scope).directory(mediaType)
            val name = expectedDirName?.trim()?.takeIf { it.isNotEmpty() } ?: original.first
            val cached = original.second?.takeIf { it.isNotBlank() && name == original.first }
            var locate = cached == null
            directory@ while (true) {
                val fid = if (locate) {
                    findRootFolder(scope, drive, name) ?: return SyncOutcome.MissingDirectory(dirFid)
                } else checkNotNull(cached)
                dirFid = fid
                checkSession(scope)
                if (locate && store.loadPreferences(scope).directory(mediaType) != original) return rejected()
                val batch = store.beginSyncBatch(scope, mediaType, fid, now()) ?: return rejected()
                val before = store.listLibrary(scope, mediaType, fid).mapTo(hashSetOf()) { it.fid }
                val pages = Pages(scope, drive, fid)
                while (pages.more) {
                    val fresh = try {
                        pages.next()
                    } catch (error: CloudError) {
                        if (pages.number != 1 || error.issue != Issue.MISSING) throw error
                        if (locate) return SyncOutcome.MissingDirectory(fid)
                        locate = true
                        continue@directory
                    }
                    writes.withLock {
                        // Another page or enrichment may have committed since the initial snapshot.
                        val latest = store.listLibrary(scope, mediaType, fid).associateBy { it.fid }
                        val rows = fresh.map { it.toRow(mediaType, fid, batch, latest[it.fid]) }
                        checkSession(scope)
                        if (!store.upsertLibraryItems(scope, mediaType, fid, batch, rows)) return rejected()
                    }
                    total += fresh.size
                    added += fresh.count { it.fid !in before }
                }
                checkSession(scope)
                if (store.loadPreferences(scope).directory(mediaType) != original) return rejected()
                checkSession(scope)
                if (!store.completeSyncBatchAndPrune(scope, mediaType, fid, batch,
                        completeReachEnd = true, nowMs = now())
                ) return rejected()
                // Changing a saved fid evicts the old directory. Keep it until its replacement is complete.
                if (fid != original.second) {
                    checkSession(scope)
                    if (store.loadPreferences(scope).directory(mediaType) != original ||
                        !store.saveDirectoryFid(scope, mediaType, fid)
                    ) return rejected()
                }
                return SyncOutcome.Success(fid, total, added)
            }
        } catch (_: CancellationException) {
            return SyncOutcome.Cancelled(dirFid, total, added)
        } catch (error: Exception) {
            if (!store.isCurrent(scope)) return rejected()
            val issue = (error as? CloudError)?.issue ?: Issue.NETWORK
            return SyncOutcome.Failed(issue, dirFid, total, added)
        }
    }

    private fun Entry.toRow(
        mediaType: String, dirFid: String, batch: Long, existing: LibraryItemEntity?
    ): LibraryItemEntity {
        val parsed = TmdbNameParser.parseLibraryTitle(name)
        val hash = TmdbNameParser.sourceNameHash(name)
        val keep = existing?.takeIf { it.sourceNameHash == hash }
        return LibraryItemEntity(
            accountId = existing?.accountId.orEmpty(), mediaType = mediaType, dirFid = dirFid, fid = fid,
            title = parsed.title, rawName = name, folder = folder, fileType = if (folder) 0 else 1,
            sizeBytes = bytes, updatedAt = updatedAt, actualEpisodeCount = existing?.actualEpisodeCount,
            syncBatchId = batch, tmdbId = keep?.tmdbId, seasonNumber = parsed.seasonNumber,
            posterUrl = keep?.posterUrl, year = keep?.year, rating = keep?.rating, overview = keep?.overview,
            tmdbMatched = keep?.tmdbMatched ?: false, tmdbCheckedAt = keep?.tmdbCheckedAt ?: 0L, sourceNameHash = hash
        )
    }

    suspend fun enrichLibrary(
        scope: SessionScope, mediaType: String, dirFid: String, visibleFids: List<String> = emptyList(),
        forceRetryNoMatch: Boolean = false
    ): EnrichSummary = coroutineScope {
        val items = store.listLibrary(scope, mediaType, dirFid)
        val time = now()
        val pending = items.filter { item ->
            val cooling = !forceRetryNoMatch && item.tmdbCheckedAt > 0 &&
                time - item.tmdbCheckedAt < NO_MATCH_COOLDOWN_MS
            !(item.tmdbMatched || cooling) || item.sourceNameHash != TmdbNameParser.sourceNameHash(item.rawName)
        }.associateByTo(linkedMapOf()) { it.fid }
        val ordered = visibleFids.mapNotNull { pending.remove(it) } + pending.values
        var matched = 0
        var noMatch = 0
        var errors = 0
        for (group in ordered.chunked(3)) {
            currentCoroutineContext().ensureActive()
            if (!store.isCurrent(scope)) break
            val results = group.map { item ->
                async(start = CoroutineStart.UNDISPATCHED) { item to tmdb.matchMedia(mediaType, item.rawName) }
            }.awaitAll()
            errors += results.count { it.second == TmdbLookupResult.TransientError }
            val updates = results.filter { it.second is TmdbLookupResult.Matched || it.second == TmdbLookupResult.NoMatch }
            if (updates.isEmpty()) continue
            writes.withLock {
                if (!store.isCurrent(scope)) return@withLock
                val latest = store.listLibrary(scope, mediaType, dirFid).associateBy { it.fid }
                for ((item, result) in updates) {
                    val row = latest[item.fid] ?: continue
                    // Do not apply a response that raced a rename or overwrite a newer success with a miss.
                    if (row.rawName != item.rawName) continue
                    val hash = TmdbNameParser.sourceNameHash(row.rawName)
                    if (row.tmdbMatched && row.sourceNameHash == hash) continue
                    val match = (result as? TmdbLookupResult.Matched)?.match
                    val update = row.copy(
                        tmdbId = match?.tmdbId, seasonNumber = match?.seasonNumber ?: row.seasonNumber,
                        posterUrl = match?.posterUrl, year = match?.year, rating = match?.rating,
                        overview = match?.overview, tmdbMatched = match != null, tmdbCheckedAt = now(),
                        sourceNameHash = hash
                    )
                    currentCoroutineContext().ensureActive()
                    if (!store.isCurrent(scope)) break
                    if (store.updateTmdbMetadata(scope, update)) {
                        if (match != null) matched++ else noMatch++
                    }
                }
            }
        }
        EnrichSummary(matched, noMatch, items.size - matched - noMatch - errors, errors)
    }

    companion object {
        const val NO_MATCH_COOLDOWN_MS = 24L * 60 * 60 * 1_000
    }
}
