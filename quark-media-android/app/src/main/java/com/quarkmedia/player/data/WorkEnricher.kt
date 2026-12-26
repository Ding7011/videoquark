package com.quarkmedia.player.data

import com.quarkmedia.player.data.local.*
import com.quarkmedia.player.data.tmdb.*
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

interface WorkEnrichmentStore {
    fun isCurrent(scope: SessionScope): Boolean
    suspend fun listActiveWorks(scope: SessionScope, mediaType: String): List<LibraryItemEntity>
    suspend fun updateWorkTmdbResult(
        scope: SessionScope,
        workId: String,
        expectedConfigVersion: Long,
        expectedSourceNameHash: String,
        match: TmdbMatch?,
        checkedAt: Long,
        allowReclassify: Boolean
    ): Boolean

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
    ): Boolean
}

class AccountStoreWorkEnrichmentStore(private val accountStore: AccountStore) : WorkEnrichmentStore {
    override fun isCurrent(scope: SessionScope) = accountStore.isCurrent(scope)

    override suspend fun listActiveWorks(scope: SessionScope, mediaType: String) =
        accountStore.listActiveWorks(scope, mediaType)

    override suspend fun updateWorkTmdbResult(
        scope: SessionScope,
        workId: String,
        expectedConfigVersion: Long,
        expectedSourceNameHash: String,
        match: TmdbMatch?,
        checkedAt: Long,
        allowReclassify: Boolean
    ) = accountStore.updateWorkTmdbResult(
        scope, workId, expectedConfigVersion, expectedSourceNameHash, match, checkedAt, allowReclassify
    )

    override suspend fun updateWorkMetaBackfill(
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
        seriesTitle: String?,
        seriesPosterUrl: String?
    ) = accountStore.updateWorkMetaBackfill(
        scope, workId, expectedConfigVersion, expectedTmdbId, genreIds, regionCodes,
        posterUrl, year, rating, overview, status, checkedAt, seriesTitle, seriesPosterUrl
    )
}

data class WorkEnrichSummary(
    val matched: Int = 0,
    val reclassified: Int = 0,
    val noMatch: Int = 0,
    val backfilled: Int = 0,
    val backfillMissing: Int = 0,
    val skipped: Int = 0,
    val transientErrors: Int = 0
)

class WorkEnricher(
    private val store: WorkEnrichmentStore,
    private val tmdb: TmdbClient,
    private val now: () -> Long = System::currentTimeMillis
) {
    private val writes = Mutex()

    suspend fun enrichSource(
        scope: SessionScope,
        source: MediaSourceEntity,
        mediaType: String,
        visibleWorkIds: List<String> = emptyList(),
        forceRetry: Boolean = false
    ): WorkEnrichSummary = coroutineScope {
        if (!store.isCurrent(scope) || !source.enabled || !source.onlineMetadataEnabled || source.rootFid == null) {
            return@coroutineScope WorkEnrichSummary()
        }
        val sourceWorks = store.listActiveWorks(scope, mediaType).filter { it.sourceKey == source.sourceKey }
        if (sourceWorks.isEmpty()) return@coroutineScope WorkEnrichSummary()

        var matched = 0
        var reclassified = 0
        var noMatch = 0
        var backfilled = 0
        var backfillMissing = 0
        var transientErrors = 0
        var noToken = false

        val time = now()
        val matchCandidates = sourceWorks.filter { work ->
            if (work.tmdbMatched) return@filter false
            val queryName = effectiveRecognitionName(work)
            if (queryName.isBlank()) return@filter false
            if (TmdbPrivacyFilter.isBlockedPersonalPath(work.parentPath, work.rawName)) return@filter false
            val expectedHash = TmdbNameParser.sourceNameHash(queryName)
            val hashChanged = work.sourceNameHash.isNotEmpty() && work.sourceNameHash != expectedHash
            val cooling = !forceRetry &&
                work.tmdbStatus == TmdbMatchStatus.NO_MATCH &&
                work.tmdbCheckedAt > 0L &&
                time - work.tmdbCheckedAt < LibrarySyncManager.NO_MATCH_COOLDOWN_MS
            !cooling || hashChanged
        }

        val orderedMatch = prioritize(matchCandidates, visibleWorkIds)
        for (group in orderedMatch.chunked(3)) {
            currentCoroutineContext().ensureActive()
            if (!store.isCurrent(scope) || noToken) break
            val results = group.map { work ->
                async(start = CoroutineStart.UNDISPATCHED) {
                    val queryName = effectiveRecognitionName(work)
                    val allowMulti = shouldUseMultiSearch(source, work)
                    val result = if (allowMulti) {
                        tmdb.matchMulti(queryName, work.mediaType, allowReclassify = true)
                    } else {
                        tmdb.matchMedia(work.mediaType, queryName)
                    }
                    Triple(work, allowMulti, result)
                }
            }.awaitAll()

            if (results.any { it.third == TmdbLookupResult.SkippedNoToken }) {
                noToken = true
                break
            }
            transientErrors += results.count { it.third == TmdbLookupResult.TransientError }
            val ready = results.filter { it.third is TmdbLookupResult.Matched || it.third == TmdbLookupResult.NoMatch }
            if (ready.isEmpty()) continue

            writes.withLock {
                if (!store.isCurrent(scope)) return@withLock
                for ((work, allowMulti, result) in ready) {
                    currentCoroutineContext().ensureActive()
                    if (!store.isCurrent(scope)) break
                    val match = (result as? TmdbLookupResult.Matched)?.match
                    val applied = store.updateWorkTmdbResult(
                        scope = scope,
                        workId = work.workId,
                        expectedConfigVersion = source.configVersion,
                        expectedSourceNameHash = work.sourceNameHash,
                        match = match,
                        checkedAt = now(),
                        allowReclassify = allowMulti
                    )
                    if (applied) {
                        if (match != null) {
                            matched++
                            if (allowMulti && MediaType.isValid(match.mediaType) && match.mediaType != work.mediaType) {
                                reclassified++
                            }
                        } else {
                            noMatch++
                        }
                    }
                }
            }
        }

        if (!noToken && store.isCurrent(scope)) {
            val latestWorks = store.listActiveWorks(scope, mediaType).filter { it.sourceKey == source.sourceKey }
            val backfillTime = now()
            val backfillCandidates = latestWorks.filter { work ->
                if (!work.tmdbMatched || work.tmdbId.isNullOrBlank()) return@filter false
                if (work.metaEnrichStatus == MetaEnrichStatus.COMPLETE) return@filter false
                if (TmdbPrivacyFilter.isBlockedPersonalPath(work.parentPath, work.rawName)) return@filter false
                val cooling = !forceRetry &&
                    work.metaEnrichStatus == MetaEnrichStatus.MISSING &&
                    work.metaCheckedAt > 0L &&
                    backfillTime - work.metaCheckedAt < LibrarySyncManager.NO_MATCH_COOLDOWN_MS
                !cooling
            }

            val orderedBackfill = prioritize(backfillCandidates, visibleWorkIds)
            for (group in orderedBackfill.chunked(3)) {
                currentCoroutineContext().ensureActive()
                if (!store.isCurrent(scope) || noToken) break
                val results = group.map { work ->
                    async(start = CoroutineStart.UNDISPATCHED) {
                        work to tmdb.fetchBasicMetadata(work.mediaType, requireNotNull(work.tmdbId))
                    }
                }.awaitAll()

                if (results.any { it.second == TmdbBackfillResult.SkippedNoToken }) {
                    noToken = true
                    break
                }
                transientErrors += results.count { it.second == TmdbBackfillResult.TransientError }
                val ready = results.filter {
                    it.second is TmdbBackfillResult.Loaded || it.second == TmdbBackfillResult.NotFound
                }
                if (ready.isEmpty()) continue

                writes.withLock {
                    if (!store.isCurrent(scope)) return@withLock
                    for ((work, result) in ready) {
                        currentCoroutineContext().ensureActive()
                        if (!store.isCurrent(scope)) break
                        val tmdbId = work.tmdbId ?: continue
                        when (result) {
                            is TmdbBackfillResult.Loaded -> {
                                val meta = result.metadata
                                val hasAny = meta.genreIds.isNotEmpty() || meta.regionCodes.isNotEmpty() ||
                                    work.genreIds.isNotBlank() || work.regionCodes.isNotBlank()
                                val status = if (hasAny) MetaEnrichStatus.COMPLETE else MetaEnrichStatus.MISSING
                                val applied = store.updateWorkMetaBackfill(
                                    scope = scope,
                                    workId = work.workId,
                                    expectedConfigVersion = source.configVersion,
                                    expectedTmdbId = tmdbId,
                                    genreIds = meta.genreIds,
                                    regionCodes = meta.regionCodes,
                                    posterUrl = meta.posterUrl,
                                    seriesTitle = meta.seriesTitle,
                                    seriesPosterUrl = meta.seriesPosterUrl,
                                    year = meta.year,
                                    rating = meta.rating,
                                    overview = meta.overview,
                                    status = status,
                                    checkedAt = now()
                                )
                                if (applied) {
                                    if (status == MetaEnrichStatus.COMPLETE) backfilled++ else backfillMissing++
                                }
                            }
                            TmdbBackfillResult.NotFound -> {
                                val applied = store.updateWorkMetaBackfill(
                                    scope = scope,
                                    workId = work.workId,
                                    expectedConfigVersion = source.configVersion,
                                    expectedTmdbId = tmdbId,
                                    genreIds = emptyList(),
                                    regionCodes = emptyList(),
                                    posterUrl = null,
                                    year = null,
                                    rating = null,
                                    overview = null,
                                    status = MetaEnrichStatus.MISSING,
                                    checkedAt = now()
                                )
                                if (applied) backfillMissing++
                            }
                            else -> Unit
                        }
                    }
                }
            }
        }

        val handled = matched + noMatch + backfilled + backfillMissing + transientErrors
        WorkEnrichSummary(
            matched = matched,
            reclassified = reclassified,
            noMatch = noMatch,
            backfilled = backfilled,
            backfillMissing = backfillMissing,
            skipped = (sourceWorks.size - handled).coerceAtLeast(0),
            transientErrors = transientErrors
        )
    }

    companion object {
        fun effectiveRecognitionName(work: LibraryItemEntity): String =
            work.recognitionName.ifBlank { if (work.workId.startsWith("v1:")) work.rawName else "" }.trim()

        fun shouldUseMultiSearch(source: MediaSourceEntity, work: LibraryItemEntity): Boolean {
            if (source.modeHint != SourceModeHint.AUTO) return false
            if (work.userPinnedMediaType != null || work.groupingLocked) return false
            if (work.classificationSource == ClassificationSource.MANUAL) return false
            return work.mediaType == MediaType.MOVIE || (work.actualEpisodeCount ?: 1) <= 1
        }

        private fun prioritize(works: List<LibraryItemEntity>, visibleWorkIds: List<String>): List<LibraryItemEntity> {
            val map = works.associateByTo(linkedMapOf()) { it.workId }
            val first = visibleWorkIds.mapNotNull { map.remove(it) }
            return first + map.values
        }
    }
}
