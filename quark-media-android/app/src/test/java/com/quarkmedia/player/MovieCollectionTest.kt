package com.quarkmedia.player

import com.quarkmedia.player.data.WorkEnricher
import com.quarkmedia.player.data.WorkEnrichmentStore
import com.quarkmedia.player.data.local.*
import com.quarkmedia.player.data.tmdb.*
import com.quarkmedia.player.domain.*
import com.quarkmedia.player.ui.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class MovieCollectionTest {
    private val scope = SessionScope(AccountKey("accountA"), 1L)
    private val sourceOnline = MediaSourceEntity(
        accountId = "accountA", sourceKey = "src:online", rootFid = "root1",
        targetName = "电影", displayName = "电影", modeHint = SourceModeHint.MOVIE,
        enabled = true, onlineMetadataEnabled = true, configVersion = 2L
    )
    private val sourceOffline = MediaSourceEntity(
        accountId = "accountA", sourceKey = "src:offline", rootFid = "root2",
        targetName = "本地电影", displayName = "本地电影", modeHint = SourceModeHint.MOVIE,
        enabled = true, onlineMetadataEnabled = false, configVersion = 1L
    )

    private fun client(token: String? = "tok", handler: (TmdbRequest) -> TmdbResponse): TmdbClient =
        TmdbClient(
            tokenSource = TmdbTokenSource { block -> token?.let(block) },
            transport = TmdbTransport { req -> handler(req) },
            delayFn = {}
        )

    private fun movieWork(
        workId: String,
        sourceKey: String = sourceOnline.sourceKey,
        title: String,
        tmdbId: String? = null,
        year: String? = null,
        posterUrl: String? = null,
        tmdbCollectionId: String? = null,
        lookupStatus: String = CollectionLookupStatus.PENDING,
        overrideMode: String = CollectionOverrideMode.INHERIT,
        customCollectionId: String? = null,
        metaStatus: String = MetaEnrichStatus.COMPLETE
    ) = LibraryItemEntity(
        accountId = "accountA",
        mediaType = MediaType.MOVIE,
        dirFid = "dir_$workId",
        fid = "fid_$workId",
        title = title,
        rawName = "$title.mkv",
        folder = false,
        fileType = 1,
        sizeBytes = 1_000_000_000L,
        updatedAt = 100L,
        syncBatchId = 1L,
        workId = workId,
        sourceKey = sourceKey,
        recognitionName = title,
        sourceNameHash = TmdbNameParser.sourceNameHash(title),
        tmdbId = tmdbId,
        tmdbMatched = tmdbId != null,
        tmdbStatus = if (tmdbId != null) TmdbMatchStatus.MATCHED else TmdbMatchStatus.PENDING,
        metaEnrichStatus = metaStatus,
        year = year,
        posterUrl = posterUrl,
        tmdbCollectionId = tmdbCollectionId,
        collectionLookupStatus = lookupStatus,
        collectionOverride = overrideMode,
        customCollectionId = customCollectionId
    )

    private class InMemoryCollectionStore(
        initialWorks: List<LibraryItemEntity>,
        var groupMovieCollectionsEnabled: Boolean = true,
        private val validConfigVersions: Map<String, Long> = mapOf("src:online" to 2L, "src:offline" to 1L)
    ) : WorkEnrichmentStore {
        val works = initialWorks.associateByTo(linkedMapOf()) { it.workId }
        val collections = linkedMapOf<String, MediaCollectionEntity>()

        override fun isCurrent(scope: SessionScope) = true

        override suspend fun listActiveWorks(scope: SessionScope, mediaType: String) =
            works.values.filter { it.mediaType == mediaType }

        override suspend fun isGroupMovieCollectionsEnabled(scope: SessionScope) = groupMovieCollectionsEnabled

        override suspend fun updateWorkTmdbResult(
            scope: SessionScope, workId: String, expectedConfigVersion: Long, expectedSourceNameHash: String,
            match: TmdbMatch?, checkedAt: Long, allowReclassify: Boolean
        ) = false

        override suspend fun updateWorkMetaBackfill(
            scope: SessionScope, workId: String, expectedConfigVersion: Long, expectedTmdbId: String,
            genreIds: List<Int>, regionCodes: List<String>, posterUrl: String?, year: String?,
            rating: String?, overview: String?, status: String, checkedAt: Long,
            seriesTitle: String?, seriesPosterUrl: String?
        ): Boolean {
            val row = works[workId] ?: return false
            if (validConfigVersions[row.sourceKey] != expectedConfigVersion || row.tmdbId != expectedTmdbId) return false
            works[workId] = row.copy(
                genreIds = TmdbCatalog.encodeGenreIds(genreIds),
                regionCodes = TmdbCatalog.encodeRegionCodes(regionCodes),
                metaEnrichStatus = status,
                metaCheckedAt = checkedAt
            )
            return true
        }

        override suspend fun updateMovieCollectionLookup(
            scope: SessionScope, workId: String, expectedConfigVersion: Long, expectedTmdbId: String,
            collectionId: String?, collectionName: String?, collectionPosterUrl: String?,
            collectionBackdropUrl: String?, status: String, nowMs: Long
        ): Boolean {
            val row = works[workId] ?: return false
            if (validConfigVersions[row.sourceKey] != expectedConfigVersion || row.tmdbId != expectedTmdbId) return false
            val nextCid = when (status) {
                CollectionLookupStatus.HAS_COLLECTION -> {
                    val cid = collectionId ?: return false
                    val old = collections[cid]
                    collections[cid] = (old ?: MediaCollectionEntity(
                        accountId = row.accountId, collectionId = cid,
                        sourceType = CollectionSourceType.TMDB, name = collectionName ?: cid
                    )).copy(
                        name = collectionName ?: old?.name ?: cid,
                        posterUrl = collectionPosterUrl ?: old?.posterUrl,
                        backdropUrl = collectionBackdropUrl ?: old?.backdropUrl,
                        updatedAt = nowMs
                    )
                    cid
                }
                CollectionLookupStatus.NONE -> null
                else -> row.tmdbCollectionId
            }
            works[workId] = row.copy(tmdbCollectionId = nextCid, collectionLookupStatus = status)
            return true
        }

        override suspend fun listCollections(scope: SessionScope) = collections.values.toList()

        override suspend fun upsertOfficialCollection(
            scope: SessionScope, collectionId: String, name: String, posterUrl: String?,
            backdropUrl: String?, overview: String?, metaStatus: String, nowMs: Long
        ): Boolean {
            val old = collections[collectionId]
            collections[collectionId] = (old ?: MediaCollectionEntity(
                accountId = "accountA", collectionId = collectionId,
                sourceType = CollectionSourceType.TMDB, name = name
            )).copy(
                name = name,
                posterUrl = posterUrl ?: old?.posterUrl,
                backdropUrl = backdropUrl ?: old?.backdropUrl,
                overview = overview ?: old?.overview,
                metaStatus = metaStatus,
                updatedAt = nowMs
            )
            return true
        }
    }

    @Test fun tmdbClientExtractsCollectionFromMovieResponsesAndFetchesCollectionDetail() = runTest {
        val paths = mutableListOf<String>()
        val tmdb = client { req ->
            paths += req.url.encodedPath
            when (req.url.encodedPath) {
                "/3/movie/671" -> TmdbResponse(
                    200,
                    """{"id":671,"title":"哈利·波特与魔法石","release_date":"2001-11-16","vote_average":7.9,
                        "poster_path":"/hp1.jpg","genres":[{"id":12,"name":"冒险"}],
                        "production_countries":[{"iso_3166_1":"GB"}],
                        "belongs_to_collection":{"id":1241,"name":"哈利·波特系列","poster_path":"/hp_col.jpg","backdrop_path":"/hp_bg.jpg"}}"""
                )
                "/3/movie/671/credits" -> TmdbResponse(200, """{"cast":[]}""")
                "/3/collection/1241" -> TmdbResponse(
                    200,
                    """{"id":1241,"name":"哈利·波特系列","overview":"霍格沃茨魔法世界八部曲","poster_path":"/hp_col2.jpg","backdrop_path":"/hp_bg2.jpg"}"""
                )
                "/3/collection/404" -> TmdbResponse(404)
                "/3/collection/500" -> TmdbResponse(500)
                else -> error("unexpected ${req.url.encodedPath}")
            }
        }

        val basic = tmdb.fetchBasicMetadata(MediaType.MOVIE, "671") as TmdbBackfillResult.Loaded
        assertEquals("tmdb:1241", basic.metadata.collection?.collectionId)
        assertEquals("哈利·波特系列", basic.metadata.collection?.name)
        assertEquals("https://image.tmdb.org/t/p/w500/hp_col.jpg", basic.metadata.collection?.posterUrl)
        assertEquals(listOf("/3/movie/671"), paths)

        val detail = requireNotNull(tmdb.fetchDetail(MediaType.MOVIE, "671"))
        assertEquals("tmdb:1241", detail.collection?.collectionId)

        val colLoaded = tmdb.fetchCollectionDetail("tmdb:1241") as TmdbCollectionDetailResult.Loaded
        assertEquals("霍格沃茨魔法世界八部曲", colLoaded.detail.overview)
        assertSame(TmdbCollectionDetailResult.NotFound, tmdb.fetchCollectionDetail("tmdb:404"))
        assertSame(TmdbCollectionDetailResult.TransientError, tmdb.fetchCollectionDetail("tmdb:500"))
        assertSame(TmdbCollectionDetailResult.SkippedNoToken, client(null) { error("no call") }.fetchCollectionDetail("tmdb:1241"))
    }

    @Test fun movieCollectionBackfillDeduplicatesNegativeCachesRetriesTransientAndRespectsToggle() = runTest {
        val hp1a = movieWork("w:hp1a", title = "哈利波特1 1080p", tmdbId = "671")
        val hp1b = movieWork("w:hp1b", title = "哈利波特1 4K", tmdbId = "671")
        val standalone = movieWork("w:alone", title = "星际穿越", tmdbId = "157336")
        val flaky = movieWork("w:flaky", title = "哈利波特2", tmdbId = "672")
        val store = InMemoryCollectionStore(listOf(hp1a, hp1b, standalone, flaky), groupMovieCollectionsEnabled = false)

        val paths = mutableListOf<String>()
        var failFlaky = true
        val tmdb = client { req ->
            paths += req.url.encodedPath
            when (req.url.encodedPath) {
                "/3/movie/671" -> TmdbResponse(
                    200,
                    """{"id":671,"belongs_to_collection":{"id":1241,"name":"哈利·波特系列","poster_path":"/hp_col.jpg"}}"""
                )
                "/3/movie/157336" -> TmdbResponse(200, """{"id":157336,"belongs_to_collection":null}""")
                "/3/movie/672" -> if (failFlaky) {
                    TmdbResponse(503)
                } else {
                    TmdbResponse(
                        200,
                        """{"id":672,"belongs_to_collection":{"id":1241,"name":"哈利·波特系列","poster_path":"/hp_col.jpg"}}"""
                    )
                }
                "/3/collection/1241" -> TmdbResponse(
                    200,
                    """{"id":1241,"name":"哈利·波特系列","overview":"经典奇幻系列","poster_path":"/hp_col.jpg"}"""
                )
                else -> error("unexpected ${req.url.encodedPath}")
            }
        }
        val enricher = WorkEnricher(store, tmdb) { 10_000L }

        // Toggle OFF -> ZERO requests!
        enricher.enrichSource(scope, sourceOnline, MediaType.MOVIE)
        assertTrue(paths.isEmpty())

        // Offline source -> ZERO requests!
        store.groupMovieCollectionsEnabled = true
        enricher.enrichSource(scope, sourceOffline, MediaType.MOVIE)
        assertTrue(paths.isEmpty())

        // First online pass: hp1a & hp1b deduplicated to ONE /movie/671 request;
        // standalone cached as NONE; flaky fails with 503 -> FAILED (NOT NONE!).
        // Only 1 distinct movie in tmdb:1241 -> ZERO /collection/1241 request!
        enricher.enrichSource(scope, sourceOnline, MediaType.MOVIE)
        assertEquals(1, paths.count { it == "/3/movie/671" })
        assertEquals(1, paths.count { it == "/3/movie/157336" })
        assertEquals(0, paths.count { it == "/3/collection/1241" })
        assertEquals("tmdb:1241", store.works["w:hp1a"]?.tmdbCollectionId)
        assertEquals("tmdb:1241", store.works["w:hp1b"]?.tmdbCollectionId)
        assertEquals(CollectionLookupStatus.NONE, store.works["w:alone"]?.collectionLookupStatus)
        assertEquals(CollectionLookupStatus.FAILED, store.works["w:flaky"]?.collectionLookupStatus)

        // Second pass with network recovered: ONLY retries flaky (NONE & HAS_COLLECTION are NOT re-queried!).
        // Now distinctMovies(tmdb:1241) == 2 -> fetches /collection/1241 ONCE!
        paths.clear()
        failFlaky = false
        enricher.enrichSource(scope, sourceOnline, MediaType.MOVIE)
        assertEquals(listOf("/3/movie/672", "/3/collection/1241"), paths)
        assertEquals(CollectionLookupStatus.HAS_COLLECTION, store.works["w:flaky"]?.collectionLookupStatus)
        assertEquals(MetaEnrichStatus.COMPLETE, store.collections["tmdb:1241"]?.metaStatus)
        assertEquals("经典奇幻系列", store.collections["tmdb:1241"]?.overview)

        // Third pass: everything settled -> ZERO requests!
        paths.clear()
        enricher.enrichSource(scope, sourceOnline, MediaType.MOVIE)
        assertTrue(paths.isEmpty())
    }

    @Test fun shelfProjectionFoldsCollectionsExpandsVisibleIdsAndSurfacesSearchShortcut() {
        val col = CollectionRecord("tmdb:1241", CollectionSourceType.TMDB, "哈利·波特系列", posterUrl = "https://image.tmdb.org/t/p/w500/col.jpg")
        val m1 = movieWork("w:1", title = "魔法石", tmdbId = "671", year = "2001", tmdbCollectionId = "tmdb:1241", lookupStatus = CollectionLookupStatus.HAS_COLLECTION)
        val m2 = movieWork("w:2", title = "密室", tmdbId = "672", year = "2002", tmdbCollectionId = "tmdb:1241", lookupStatus = CollectionLookupStatus.HAS_COLLECTION)
        val m3 = movieWork("w:3", title = "星际穿越", tmdbId = "157336", year = "2014", lookupStatus = CollectionLookupStatus.NONE)
        val all = listOf(m1, m2, m3)
        val cols = mapOf(col.collectionId to col)

        val controller = LibraryShelfController()
        controller.receiveLibrary(all)
        controller.current.project(
            type = MediaType.MOVIE,
            filter = controller.filterFlow.value,
            expanded = false,
            online = setOf(sourceOnline.sourceKey),
            group = true,
            groupMovies = true,
            collections = cols,
            query = "",
            allRows = all
        )
        assertEquals(2, controller.current.cards.size)
        val colCard = controller.current.cards.filterIsInstance<LibraryDisplayCard.MovieCollectionGroup>().single()
        assertEquals("collection:tmdb:1241", colCard.cardKey)
        assertEquals(2, colCard.distinctMovieCount)
        assertEquals(listOf("w:1", "w:2"), expandVisibleCards(controller.current.cards, listOf(colCard.cardKey)))

        // Searching by collection name surfaces shortcut without inflating movie card count.
        controller.changeKeyword("哈利")
        controller.current.receive(LibraryFilterEngine.apply(all, "哈利", LibraryFilterState()), immediate = true)
        controller.current.project(
            type = MediaType.MOVIE,
            filter = controller.filterFlow.value,
            expanded = true,
            online = setOf(sourceOnline.sourceKey),
            group = true,
            groupMovies = true,
            collections = cols,
            query = "哈利",
            allRows = all
        )
        assertTrue(controller.current.cards.isEmpty())
        assertEquals(1, controller.current.matchedCollections.size)
        assertEquals("tmdb:1241", controller.current.matchedCollections.single().collection.collectionId)
    }

    @Test fun navigationPreservesSourceCollectionBackStackAndAccountIsolation() = runTest {
        val m1 = movieWork("w:1", title = "魔法石", tmdbId = "671", tmdbCollectionId = "tmdb:1241")
        val movieFromCol = (m1.detail("file1") as AppRoute.MovieDetail).copy(sourceCollectionId = "tmdb:1241")
        val restored = restoredDetail(MediaType.MOVIE, movieFromCol.folder, 1, movieFromCol.savedFields()::get) as AppRoute.MovieDetail
        assertEquals("tmdb:1241", restored.sourceCollectionId)

        val resolved = restored.resolveRoute({ m1 }, { emptyList() }, { emptyList() }) as AppRoute.MovieDetail
        assertEquals("tmdb:1241", resolved.sourceCollectionId)

        val colNav = Navigation(tab = MediaType.MOVIE, secondary = AppRoute.CollectionDetail("tmdb:1241"), owner = scope.accountId)
        assertEquals(AppRoute.CollectionDetail("tmdb:1241"), colNav.forSession(scope).secondary)
        assertNull(colNav.forSession(SessionScope(AccountKey("accountB"), 2L)).secondary)
    }
}
