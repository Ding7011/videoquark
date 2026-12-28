package com.quarkmedia.player.data

import com.quarkmedia.player.data.local.*
import com.quarkmedia.player.data.tmdb.*
import com.quarkmedia.player.domain.CollectionLookupStatus
import com.quarkmedia.player.domain.CollectionSourceType
import com.quarkmedia.player.domain.LibraryGroupingEngine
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

    suspend fun isGroupMovieCollectionsEnabled(scope: SessionScope): Boolean = true

    suspend fun updateMovieCollectionLookup(
        scope: SessionScope,
        workId: String,
        expectedConfigVersion: Long,
        expectedTmdbId: String,
        collectionId: String?,
        collectionName: String?,
        collectionPosterUrl: String?,
        collectionBackdropUrl: String?,
        status: String,
        nowMs: Long
    ): Boolean = false

    suspend fun listCollections(scope: SessionScope): List<MediaCollectionEntity> = emptyList()

    suspend fun upsertOfficialCollection(
        scope: SessionScope,
        collectionId: String,
        name: String,
        posterUrl: String?,
        backdropUrl: String?,
        overview: String?,
        metaStatus: String,
        nowMs: Long
    ): Boolean = false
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

    override suspend fun isGroupMovieCollectionsEnabled(scope: SessionScope): Boolean =
        accountStore.loadPreferences(scope).groupMovieCollections

    override suspend fun updateMovieCollectionLookup(
        scope: SessionScope,
        workId: String,
        expectedConfigVersion: Long,
        expectedTmdbId: String,
        collectionId: String?,
        collectionName: String?,
        collectionPosterUrl: String?,
        collectionBackdropUrl: String?,
        status: String,
        nowMs: Long
    ) = accountStore.updateMovieCollectionLookup(
        scope, workId, expectedConfigVersion, expectedTmdbId,
        collectionId, collectionName, collectionPosterUrl, collectionBackdropUrl, status, nowMs
    )

    override suspend fun listCollections(scope: SessionScope) =
        accountStore.listCollections(scope)

    override suspend fun upsertOfficialCollection(
        scope: SessionScope,
        collectionId: String,
        name: String,
        posterUrl: String?,
        backdropUrl: String?,
        overview: String?,
        metaStatus: String,
        nowMs: Long
    ) = accountStore.upsertOfficialCollection(
        scope, collectionId, name, posterUrl, backdropUrl, overview, metaStatus, nowMs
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

        val matchBatches = prioritize(matchCandidates, visibleWorkIds).let { list ->
            // Match regular seasons in earlier batches before inferred Season 0 specials so specials can reuse sibling TMDB IDs.
            val (specials, regular) = list.partition(::isInferredSpecial)
            regular.chunked(3) + specials.chunked(3)
        }
        val knownWorksById = sourceWorks.associateByTo(linkedMapOf()) { it.workId }
        for (group in matchBatches) {
            currentCoroutineContext().ensureActive()
            if (!store.isCurrent(scope) || noToken) break
            val snapshotWorks = knownWorksById.values.toList()
            val results = group.map { work ->
                async(start = CoroutineStart.UNDISPATCHED) {
                    val queryName = effectiveRecognitionName(work)
                    val allowMulti = shouldUseMultiSearch(source, work)
                    val result = when {
                        isInferredSpecial(work) -> {
                            when (val sibling = resolveSiblingShowTmdbId(work, snapshotWorks)) {
                                is SiblingShowLookup.Consistent -> tmdb.verifyTvSeasonMatch(sibling.tmdbId, 0)
                                SiblingShowLookup.Conflicting -> TmdbLookupResult.NoMatch
                                SiblingShowLookup.None -> tmdb.matchMedia(
                                    MediaType.TV, queryName, requireSeasonValidation = true
                                )
                            }
                        }
                        allowMulti -> tmdb.matchMulti(queryName, work.mediaType, allowReclassify = true)
                        else -> tmdb.matchMedia(work.mediaType, queryName)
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
                            val nextType = if (allowMulti && MediaType.isValid(match.mediaType) && match.mediaType != work.mediaType) {
                                reclassified++
                                match.mediaType
                            } else work.mediaType
                            knownWorksById[work.workId] = work.copy(
                                mediaType = nextType,
                                tmdbId = match.tmdbId,
                                seasonNumber = if (nextType == MediaType.TV) (work.explicitSeasonNumber ?: match.seasonNumber) else 1,
                                tmdbMatched = true
                            )
                        } else {
                            noMatch++
                        }
                    }
                }
            }
        }

        val fetchedMovieDetailIds = hashSetOf<String>()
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
                                if (work.mediaType == MediaType.MOVIE) {
                                    fetchedMovieDetailIds.add(tmdbId)
                                    val col = meta.collection
                                    store.updateMovieCollectionLookup(
                                        scope = scope,
                                        workId = work.workId,
                                        expectedConfigVersion = source.configVersion,
                                        expectedTmdbId = tmdbId,
                                        collectionId = col?.collectionId,
                                        collectionName = col?.name,
                                        collectionPosterUrl = col?.posterUrl,
                                        collectionBackdropUrl = col?.backdropUrl,
                                        status = if (col != null) CollectionLookupStatus.HAS_COLLECTION
                                        else CollectionLookupStatus.NONE,
                                        nowMs = now()
                                    )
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
                                if (work.mediaType == MediaType.MOVIE) {
                                    fetchedMovieDetailIds.add(tmdbId)
                                    store.updateMovieCollectionLookup(
                                        scope = scope,
                                        workId = work.workId,
                                        expectedConfigVersion = source.configVersion,
                                        expectedTmdbId = tmdbId,
                                        collectionId = null,
                                        collectionName = null,
                                        collectionPosterUrl = null,
                                        collectionBackdropUrl = null,
                                        status = CollectionLookupStatus.NONE,
                                        nowMs = now()
                                    )
                                }
                            }
                            else -> Unit
                        }
                    }
                }
            }
        }

        if (mediaType == MediaType.MOVIE && !noToken && store.isCurrent(scope) &&
            store.isGroupMovieCollectionsEnabled(scope)
        ) {
            val movieWorks = store.listActiveWorks(scope, MediaType.MOVIE).filter { it.sourceKey == source.sourceKey }
            val collectionCandidates = prioritize(
                movieWorks.filter { work ->
                    if (!work.tmdbMatched || work.tmdbId.isNullOrBlank()) return@filter false
                    if (work.tmdbId in fetchedMovieDetailIds) return@filter false
                    if (TmdbPrivacyFilter.isBlockedPersonalPath(work.parentPath, work.rawName)) return@filter false
                    work.collectionLookupStatus == CollectionLookupStatus.PENDING ||
                        work.collectionLookupStatus == CollectionLookupStatus.FAILED
                },
                visibleWorkIds
            )
            // Deduplicate movie collection lookups by tmdbId within this session/source pass.
            val groupedByTmdbId = linkedMapOf<String, MutableList<LibraryItemEntity>>()
            for (work in collectionCandidates) {
                val tid = work.tmdbId ?: continue
                groupedByTmdbId.getOrPut(tid) { mutableListOf() }.add(work)
            }
            for (batch in groupedByTmdbId.entries.toList().chunked(3)) {
                currentCoroutineContext().ensureActive()
                if (!store.isCurrent(scope) || noToken) break
                val results = batch.map { (tid, worksForId) ->
                    async(start = CoroutineStart.UNDISPATCHED) {
                        Triple(tid, worksForId, tmdb.fetchBasicMetadata(MediaType.MOVIE, tid))
                    }
                }.awaitAll()

                if (results.any { it.third == TmdbBackfillResult.SkippedNoToken }) {
                    noToken = true
                    break
                }
                transientErrors += results.count { it.third == TmdbBackfillResult.TransientError }

                writes.withLock {
                    if (!store.isCurrent(scope)) return@withLock
                    for ((tid, worksForId, result) in results) {
                        currentCoroutineContext().ensureActive()
                        if (!store.isCurrent(scope)) break
                        when (result) {
                            is TmdbBackfillResult.Loaded -> {
                                val meta = result.metadata
                                val col = meta.collection
                                val colStatus = if (col != null) CollectionLookupStatus.HAS_COLLECTION
                                else CollectionLookupStatus.NONE
                                for (work in worksForId) {
                                    store.updateMovieCollectionLookup(
                                        scope = scope,
                                        workId = work.workId,
                                        expectedConfigVersion = source.configVersion,
                                        expectedTmdbId = tid,
                                        collectionId = col?.collectionId,
                                        collectionName = col?.name,
                                        collectionPosterUrl = col?.posterUrl,
                                        collectionBackdropUrl = col?.backdropUrl,
                                        status = colStatus,
                                        nowMs = now()
                                    )
                                }
                            }
                            TmdbBackfillResult.NotFound -> {
                                for (work in worksForId) {
                                    store.updateMovieCollectionLookup(
                                        scope = scope,
                                        workId = work.workId,
                                        expectedConfigVersion = source.configVersion,
                                        expectedTmdbId = tid,
                                        collectionId = null,
                                        collectionName = null,
                                        collectionPosterUrl = null,
                                        collectionBackdropUrl = null,
                                        status = CollectionLookupStatus.NONE,
                                        nowMs = now()
                                    )
                                }
                            }
                            TmdbBackfillResult.TransientError -> {
                                // Record FAILED (never NONE) so transient errors retry on future passes.
                                for (work in worksForId) {
                                    store.updateMovieCollectionLookup(
                                        scope = scope,
                                        workId = work.workId,
                                        expectedConfigVersion = source.configVersion,
                                        expectedTmdbId = tid,
                                        collectionId = null,
                                        collectionName = null,
                                        collectionPosterUrl = null,
                                        collectionBackdropUrl = null,
                                        status = CollectionLookupStatus.FAILED,
                                        nowMs = now()
                                    )
                                }
                            }
                            TmdbBackfillResult.SkippedNoToken -> Unit
                        }
                    }
                }
            }

            val fetchedMovieDetailIds = hashSetOf<String>()
        if (!noToken && store.isCurrent(scope)) {
                val allMovies = store.listActiveWorks(scope, MediaType.MOVIE)
                val collections = store.listCollections(scope)
                val pendingCollections = collections.filter { col ->
                    if (col.sourceType != CollectionSourceType.TMDB || col.metaStatus != MetaEnrichStatus.PENDING) {
                        return@filter false
                    }
                    val members = allMovies.filter { it.tmdbCollectionId == col.collectionId }
                    members.any { it.sourceKey == source.sourceKey } &&
                        LibraryGroupingEngine.countDistinctMovies(members) >= 2
                }
                for (batch in pendingCollections.chunked(3)) {
                    currentCoroutineContext().ensureActive()
                    if (!store.isCurrent(scope) || noToken) break
                    val results = batch.map { col ->
                        async(start = CoroutineStart.UNDISPATCHED) {
                            col to tmdb.fetchCollectionDetail(col.collectionId)
                        }
                    }.awaitAll()
                    if (results.any { it.second == TmdbCollectionDetailResult.SkippedNoToken }) {
                        noToken = true
                        break
                    }
                    transientErrors += results.count { it.second == TmdbCollectionDetailResult.TransientError }
                    writes.withLock {
                        if (!store.isCurrent(scope)) return@withLock
                        for ((col, res) in results) {
                            when (res) {
                                is TmdbCollectionDetailResult.Loaded -> {
                                    val detail = res.detail
                                    store.upsertOfficialCollection(
                                        scope = scope,
                                        collectionId = col.collectionId,
                                        name = detail.name,
                                        posterUrl = detail.posterUrl,
                                        backdropUrl = detail.backdropUrl,
                                        overview = detail.overview,
                                        metaStatus = MetaEnrichStatus.COMPLETE,
                                        nowMs = now()
                                    )
                                }
                                TmdbCollectionDetailResult.NotFound -> {
                                    store.upsertOfficialCollection(
                                        scope = scope,
                                        collectionId = col.collectionId,
                                        name = col.name,
                                        posterUrl = col.posterUrl,
                                        backdropUrl = col.backdropUrl,
                                        overview = col.overview,
                                        metaStatus = MetaEnrichStatus.MISSING,
                                        nowMs = now()
                                    )
                                }
                                TmdbCollectionDetailResult.TransientError,
                                TmdbCollectionDetailResult.SkippedNoToken -> Unit
                            }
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

    private sealed interface SiblingShowLookup {
        class Consistent(val tmdbId: String) : SiblingShowLookup
        data object Conflicting : SiblingShowLookup
        data object None : SiblingShowLookup
    }

    companion object {
        fun effectiveRecognitionName(work: LibraryItemEntity): String =
            work.recognitionName.ifBlank { if (work.workId.startsWith("v1:")) work.rawName else "" }.trim()

        fun isInferredSpecial(work: LibraryItemEntity): Boolean =
            work.mediaType == MediaType.TV &&
                work.explicitSeasonNumber == 0 &&
                TmdbNameParser.parseLibraryTitle(work.title).explicitSeasonNumber != 0

        private fun resolveSiblingShowTmdbId(
            work: LibraryItemEntity,
            sourceWorks: Collection<LibraryItemEntity>
        ): SiblingShowLookup {
            val parentDir = work.parentPath.trimEnd('/').substringBeforeLast('/', "")
            if (parentDir.isEmpty()) return SiblingShowLookup.None
            val ids = sourceWorks.asSequence()
                .filter {
                    it.workId != work.workId &&
                        it.sourceKey == work.sourceKey &&
                        it.mediaType == MediaType.TV &&
                        it.seasonNumber >= 1 &&
                        it.tmdbMatched &&
                        !it.tmdbId.isNullOrBlank() &&
                        it.parentPath.trimEnd('/').substringBeforeLast('/', "") == parentDir
                }
                .mapNotNull { it.tmdbId?.trim()?.takeIf(String::isNotEmpty) }
                .distinct()
                .toList()
            return when (ids.size) {
                0 -> SiblingShowLookup.None
                1 -> SiblingShowLookup.Consistent(ids.single())
                else -> SiblingShowLookup.Conflicting
            }
        }

        fun shouldUseMultiSearch(source: MediaSourceEntity, work: LibraryItemEntity): Boolean {
            if (source.modeHint != SourceModeHint.AUTO) return false
            if (isInferredSpecial(work)) return false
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
