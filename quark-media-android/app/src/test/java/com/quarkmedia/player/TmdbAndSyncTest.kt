package com.quarkmedia.player

import com.quarkmedia.player.data.LibrarySyncManager
import com.quarkmedia.player.data.LibrarySyncStore
import com.quarkmedia.player.data.SyncOutcome
import com.quarkmedia.player.data.WorkEnricher
import com.quarkmedia.player.data.WorkEnrichmentStore
import com.quarkmedia.player.data.local.AccountPrefEntity
import com.quarkmedia.player.data.local.ClassificationSource
import com.quarkmedia.player.data.local.LibraryItemEntity
import com.quarkmedia.player.data.local.MediaSourceEntity
import com.quarkmedia.player.data.local.MediaType
import com.quarkmedia.player.data.local.MediaType.MOVIE
import com.quarkmedia.player.data.local.MediaType.TV
import com.quarkmedia.player.data.local.MetaEnrichStatus
import com.quarkmedia.player.data.local.ProgressResolver
import com.quarkmedia.player.data.local.SessionScope
import com.quarkmedia.player.data.local.SourceModeHint
import com.quarkmedia.player.data.local.TmdbMatchStatus
import com.quarkmedia.player.data.local.WatchProgressEntity
import com.quarkmedia.player.data.local.WorkFileEntity
import com.quarkmedia.player.data.local.WorkFileRole
import com.quarkmedia.player.data.tmdb.*
import com.quarkmedia.player.domain.*
import com.quarkmedia.player.player.MediaStreamRefresher
import com.quarkmedia.player.player.PlaybackCoordinator
import com.quarkmedia.player.player.PlaybackEngine
import com.quarkmedia.player.player.PlaybackOperationToken
import com.quarkmedia.player.player.PlaybackStatus
import com.quarkmedia.player.player.ProgressStorage
import java.net.SocketTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TmdbAndSyncTest {
    private val session = SessionScope(AccountKey("account"), 1)
    private val empty = TmdbResponse(200, """{"results":[]}""")
    private val hit = TmdbResponse(200, """{"results":[{"id":42,"vote_average":8.24,"first_air_date":"2020-06-01",
        "poster_path":"/show.jpg","overview":"原简介"}]}""")

    private fun client(
        token: String? = "fixture",
        clock: () -> Long = System::currentTimeMillis,
        respond: suspend (TmdbRequest) -> TmdbResponse = { error("unexpected request") }
    ) = TmdbClient(TmdbTokenSource { consume -> token?.let(consume) }, TmdbTransport(respond), clock)

    @Test fun candidatesKeepOriginalPriorityYearFiltersAndDeduplicate() {
        val candidates = TmdbNameParser.searchCandidates(
            " 风起：海上.2024—4K.1080p.BluRay.WEB-DL.x265.HEVC.Atmos.10bit.国语粤语中字未删减版" +
                "【A】[Wind Rises](かぜ)（かぜのうた）{Wind Rises}【国配】.MKV "
        )
        assertEquals(listOf(
            TmdbQuery("かぜのうた"), TmdbQuery("かぜ"), TmdbQuery("风起：海上 2024"),
            TmdbQuery("风起：海上", "2024"), TmdbQuery("风起：海上"),
            TmdbQuery("Wind Rises"), TmdbQuery("A"), TmdbQuery("风起")
        ), candidates)
        assertEquals(listOf(TmdbQuery("影片1900"), TmdbQuery("影片", "1900"), TmdbQuery("影片")),
            TmdbNameParser.searchCandidates("影片1900.iso"))
        assertEquals("2030", TmdbNameParser.searchCandidates("Title_2030.m2ts")[1].year)
        for (name in listOf("2024", "2031", "Film 1899", "Film 2031", "Film20200")) {
            assertEquals(listOf(TmdbQuery(name)), TmdbNameParser.searchCandidates(name))
        }
        assertEquals(listOf(TmdbQuery("A:B"), TmdbQuery("A")), TmdbNameParser.searchCandidates("A:B[A].mov"))
        assertTrue(TmdbNameParser.searchCandidates("2160p.H.264.DTS-HD.中英字幕.mp4").isEmpty())
    }

    @Test fun seasonsAndNameHashes() {
        val numbers = "一 二 三 四 五 六 七 八 九 十 十一 十二 十三 十四 十五 十六 十七 十八 十九 二十".split(' ')
        numbers.forEachIndexed { index, number ->
            val parsed = TmdbNameParser.parseLibraryTitle("北风 第${number}季.mkv")
            assertEquals("北风 第${number}季", parsed.title)
            assertEquals("北风", parsed.mainTitle)
            assertEquals(index + 1, parsed.seasonNumber)
        }
        listOf("03" to 3, "两" to 2, "三十二" to 32, "0" to 0, "特别" to 1).forEach { (text, value) ->
            assertEquals(value, TmdbNameParser.parseLibraryTitle("剧第${text}季").seasonNumber)
        }
        assertEquals(0, TmdbNameParser.parseLibraryTitle("剧第0季").explicitSeasonNumber)
        assertNull(TmdbNameParser.parseLibraryTitle("剧第特别季").explicitSeasonNumber)
        assertEquals(1, TmdbNameParser.parseLibraryTitle("电影.mp4").seasonNumber)
        assertNull(TmdbNameParser.parseLibraryTitle("电影.mp4").explicitSeasonNumber)
        val hash = TmdbNameParser.sourceNameHash("风")
        assertEquals(hash, TmdbNameParser.sourceNameHash("风"))
        assertNotEquals(hash, TmdbNameParser.sourceNameHash("风.mp4"))
    }

    @Test fun bracketEnclosedMiddleSeasonAndBilingualTitlesGenerateCleanCandidates() = runTest {
        // Bracket-enclosed Chinese titles (e.g. "[超时空辉夜姬！]", "[字幕组][片名][1080P]")
        assertEquals(
            listOf(TmdbQuery("超时空辉夜姬！")),
            TmdbNameParser.searchCandidates("[超时空辉夜姬！]")
        )
        assertEquals(
            listOf(TmdbQuery("超时空辉夜姬！", "2026"), TmdbQuery("超时空辉夜姬！")),
            TmdbNameParser.searchCandidates("[超时空辉夜姬！] (2026)")
        )
        assertEquals(
            TmdbQuery("超时空辉夜姬！"),
            TmdbNameParser.searchCandidates("[字幕组][超时空辉夜姬！][1080P].mkv").first()
        )
        assertEquals(
            listOf(TmdbQuery("超时空辉夜姬！")),
            TmdbNameParser.searchCandidates("《超时空辉夜姬！》4K.mp4")
        )

        // Mid-string Chinese/Japanese season markers + bilingual CJK/Kana split + bracket year
        val ice = TmdbNameParser.parseLibraryTitle("冰之城墙 第2季 氷の城壁 第2期 (2026)")
        assertEquals(2, ice.seasonNumber)
        assertEquals("冰之城墙 氷の城壁 (2026)", ice.mainTitle)
        val iceQueries = TmdbNameParser.searchCandidates(ice.mainTitle)
        assertTrue(TmdbQuery("氷の城壁", "2026") in iceQueries)
        assertTrue(TmdbQuery("氷の城壁") in iceQueries)
        assertTrue(TmdbQuery("冰之城墙", "2026") in iceQueries)
        assertTrue(TmdbQuery("冰之城墙") in iceQueries)

        // English S02 / Season 2 tokens anywhere in TV names
        val s4 = TmdbNameParser.parseLibraryTitle("怪奇物语 S04 (2022)")
        assertEquals(4, s4.seasonNumber)
        assertEquals("怪奇物语 (2022)", s4.mainTitle)
        assertEquals(
            listOf(TmdbQuery("怪奇物语", "2022"), TmdbQuery("怪奇物语")),
            TmdbNameParser.searchCandidates(s4.mainTitle)
        )
        val bear = TmdbNameParser.parseLibraryTitle("The Bear Season 2 4K")
        assertEquals(2, bear.seasonNumber)
        assertEquals("The Bear 4K", bear.mainTitle)
        assertEquals(listOf(TmdbQuery("The Bear")), TmdbNameParser.searchCandidates(bear.mainTitle))

        // Bilingual Chinese + English split
        val dualEn = TmdbNameParser.searchCandidates("狂飙 The Knockout (2023)")
        assertEquals(
            listOf(
                TmdbQuery("狂飙 The Knockout", "2023"),
                TmdbQuery("狂飙 The Knockout"),
                TmdbQuery("狂飙", "2023"),
                TmdbQuery("狂飙"),
                TmdbQuery("The Knockout", "2023"),
                TmdbQuery("The Knockout")
            ),
            dualEn
        )

        // End-to-end matchMedia verifies bilingual season-2 anime hits TMDB and requests season 2
        val paths = mutableListOf<String>()
        val client = client { req ->
            paths.add(req.url.encodedPath)
            when {
                req.url.encodedPath == "/3/tv/283428/season/2" ->
                    TmdbResponse(200, """{"poster_path":"/ice_s2.jpg","overview":"第二季简介"}""")
                req.url.queryParameter("query") == "氷の城壁" && req.url.queryParameter("first_air_date_year") == null ->
                    TmdbResponse(200, """{"results":[{"id":283428,"vote_average":8.4,"first_air_date":"2025-04-01","poster_path":"/ice_s1.jpg","overview":"主简介"}]}""")
                else -> empty
            }
        }
        val matched = client.matchMedia(TV, "冰之城墙 第2季 氷の城壁 第2期 (2026)") as TmdbLookupResult.Matched
        assertEquals("283428", matched.match.tmdbId)
        assertEquals(2, matched.match.seasonNumber)
        assertTrue(matched.match.posterUrl!!.endsWith("/ice_s2.jpg"))
        assertTrue("/3/tv/283428/season/2" in paths)
    }

    @Test fun onlyTrustedImagesAndApiRequestsAreAccepted() = runTest {
        val image = "https://image.tmdb.org/t/p/w500/a.jpg"
        assertEquals(image, TmdbNameParser.imageUrl("/a.jpg"))
        assertEquals(image, TmdbNameParser.imageUrl(image))
        for (path in listOf(null, "", "null", "a.jpg", "//evil/a", "/../a", "/%2e%2e/a", "/a\\b",
            "https://image.tmdb.org.evil/a", "http://image.tmdb.org/a", "https://x@image.tmdb.org/a")) {
            assertNull(TmdbNameParser.imageUrl(path))
        }
        assertNull(TmdbNameParser.imageUrl("/a.jpg", "../evil"))
        assertEquals("https://proxy.example.com/t/p/w500/a.jpg",
            TmdbNameParser.resolveImageUrl(image, "proxy.example.com"))
        assertEquals("https://proxy.example.com/t/p/w500/a.jpg",
            TmdbNameParser.resolveImageUrl(image, "https://proxy.example.com/"))
        assertEquals(image, TmdbNameParser.resolveImageUrl(image, "image.tmdb.org"))
        assertEquals(image, TmdbNameParser.resolveImageUrl(image, "bad host/path"))
        assertNull(TmdbNameParser.resolveImageUrl("https://evil.example/t/p/w500/a.jpg", "proxy.example.com"))
        var reads = 0
        val client = TmdbClient(TmdbTokenSource { reads++; it("fixture") }, TmdbTransport { fail(); empty })
        for (url in listOf("http://api.tmdb.org/3/search/movie", "https://api.tmdb.org.evil/3/movie",
            "https://api.tmdb.org@other.example/3/movie", "https://api.tmdb.org:444/3/tv",
            "https://user@api.tmdb.org/3/tv", "https://api.tmdb.org/4/tv")) {
            assertNull(client.get(url.toHttpUrl()))
        }
        assertNull(client.fetchDetail(TV, "../other"))
        assertEquals(0, reads)
        var proxyHostSeen: String? = null
        val proxyClient = TmdbClient(
            TmdbTokenSource { it("fixture") },
            TmdbTransport { proxyHostSeen = it.url.host; hit },
            apiHost = "https://proxy.example.com/"
        )
        assertNull(proxyClient.get("https://api.tmdb.org/3/movie/1".toHttpUrl()))
        assertNull(proxyClient.get("https://evil.example/3/movie/1".toHttpUrl()))
        assertTrue(proxyClient.matchMedia(MOVIE, "北风") is TmdbLookupResult.Matched)
        assertEquals("proxy.example.com", proxyHostSeen)
        var fallbackHostSeen: String? = null
        val fallbackClient = TmdbClient(
            TmdbTokenSource { it("fixture") },
            TmdbTransport { fallbackHostSeen = it.url.host; hit },
            apiHost = "bad host/path"
        )
        assertTrue(fallbackClient.matchMedia(MOVIE, "北风") is TmdbLookupResult.Matched)
        assertEquals("api.tmdb.org", fallbackHostSeen)
    }

    @Test fun missingTokenSkipsAllNetworkAndBearerIsAppliedOnce() = runTest {
        var calls = 0
        for (token in listOf(null, "", "   ")) {
            val client = client(token) { calls++; empty }
            assertSame(TmdbLookupResult.SkippedNoToken, client.matchMedia(MOVIE, "影片"))
            assertNull(client.fetchDetail(MOVIE, "1"))
        }
        assertEquals(0, calls)
        for (token in listOf("fixture", " bEaReR fixture ", "Bearer   fixture")) {
            val client = client(token) { request ->
                calls++
                assertTrue(request.authorization == "Bearer fixture")
                assertFalse(request.toString().contains("fixture"))
                assertFalse(request.toString().contains("Authorization", ignoreCase = true))
                TmdbResponse(302)
            }
            assertSame(TmdbLookupResult.TransientError, client.matchMedia(TV, "影片"))
        }
        assertEquals(3, calls)
    }

    @Test fun tenConcurrentRequestsNeverExceedThreeInFlight() = runTest {
        var active = 0
        var peak = 0
        var calls = 0
        val client = client {
            calls++
            peak = maxOf(peak, ++active)
            try { delay(100); empty } finally { active-- }
        }
        val results = (1..10).map { async { client.matchMedia(MOVIE, "影片$it") } }.awaitAll()
        assertTrue(results.all { it == TmdbLookupResult.NoMatch })
        assertEquals(10, calls)
        assertEquals(3, peak)
        assertEquals(0, active)
    }

    @Test fun rateLimitIsSharedWithWaitersAndExtendedByConcurrentResponses() = runTest {
        val starts = mutableListOf<Long>()
        val client = client(clock = { testScheduler.currentTime }) {
            starts.add(testScheduler.currentTime)
            when (starts.size) {
                1 -> { delay(10); TmdbResponse(429, retryAfter = "2") }
                2 -> { delay(20); TmdbResponse(429, retryAfter = "4") }
                3 -> { delay(30); empty }
                else -> empty
            }
        }
        val results = (1..4).map { async { client.matchMedia(MOVIE, "片$it") } }.awaitAll()
        assertTrue(results.all { it == TmdbLookupResult.NoMatch })
        assertEquals(listOf(0L, 0L, 0L, 4020L, 4020L, 4020L), starts)
    }

    @Test fun retryAfterBoundsDefaultsAndStopsAfterOneRetry() = runTest {
        for ((header, wait) in listOf("0" to 1000L, "120" to 60000L, "bad" to 2000L, null to 2000L)) {
            val waits = mutableListOf<Long>()
            var calls = 0
            val client = TmdbClient(TmdbTokenSource { it("fixture") }, TmdbTransport {
                calls++
                TmdbResponse(429, retryAfter = header)
            }, clock = { testScheduler.currentTime }, delayFn = { waits.add(it); delay(it) })
            assertSame(TmdbLookupResult.TransientError, client.matchMedia(MOVIE, "片"))
            assertEquals(2, calls)
            assertEquals(listOf(wait), waits)
        }
    }

    @Test fun movieAndTvUseDifferentYearFiltersAndSeasonOverrides() = runTest {
        // Movie, TV Season 1, TV unknown season, and TV S00 keep year / first_air_date_year filters.
        val cases = listOf(
            Triple(MOVIE, "北风.2020.mkv", 1),
            Triple(TV, "北风.2020第一季", 1),
            Triple(TV, "北风.2020", 1),
            Triple(TV, "北风.2020 S00", 0)
        )
        for ((type, raw, expectedSeason) in cases) {
            val queries = mutableListOf<String>()
            val client = client {
                val url = it.url
                assertEquals("api.tmdb.org", url.host)
                assertTrue(url.isHttps)
                assertEquals("zh-CN", url.queryParameter("language"))
                if (url.encodedPath == "/3/tv/42/season/$expectedSeason") {
                    TmdbResponse(200, """{"poster_path":"/s$expectedSeason.jpg","overview":"季$expectedSeason"}""")
                } else {
                    assertEquals("/3/search/$type", url.encodedPath)
                    assertEquals("false", url.queryParameter("include_adult"))
                    assertEquals("1", url.queryParameter("page"))
                    queries.add(url.queryParameter("query")!!)
                    if (queries.size == 1) empty else {
                        assertEquals("2020", url.queryParameter(if (type == TV) "first_air_date_year" else "year"))
                        assertNull(url.queryParameter(if (type == TV) "year" else "first_air_date_year"))
                        hit
                    }
                }
            }
            val match = (client.matchMedia(type, raw) as TmdbLookupResult.Matched).match
            assertEquals(listOf("北风 2020", "北风"), queries)
            assertEquals("42", match.tmdbId)
            assertEquals("8.2", match.rating)
            assertEquals("2020", match.year)
            assertEquals(if (type == TV) "季$expectedSeason" else "原简介", match.overview)
            assertTrue(match.posterUrl!!.endsWith(if (type == TV) "/s$expectedSeason.jpg" else "/show.jpg"))
        }

        // Explicit TV Season 2+ drops first_air_date_year, deduplicates queries, and validates /season/2.
        val s2Queries = mutableListOf<String>()
        val s2Client = client {
            val url = it.url
            if (url.encodedPath == "/3/tv/42/season/2") {
                TmdbResponse(200, """{"season_number":2,"poster_path":"/two.jpg","overview":"第二季"}""")
            } else {
                assertEquals("/3/search/tv", url.encodedPath)
                assertNull(url.queryParameter("first_air_date_year"))
                assertNull(url.queryParameter("year"))
                s2Queries.add(url.queryParameter("query")!!)
                if (s2Queries.size == 1) empty else hit
            }
        }
        val s2Match = (s2Client.matchMedia(TV, "北风.2020第二季") as TmdbLookupResult.Matched).match
        assertEquals(listOf("北风 2020", "北风"), s2Queries)
        assertEquals("42", s2Match.tmdbId)
        assertEquals(2, s2Match.seasonNumber)
        assertEquals("第二季", s2Match.overview)
        assertTrue(s2Match.posterUrl!!.endsWith("/two.jpg"))
    }

    @Test fun detailLimitsGenresAndCastAndHandlesFailure() = runTest {
        val actors = (1..25).joinToString { """{"name":"演员$it","character":"角色$it","profile_path":"/p.jpg"}""" }
        val client = client {
            when (it.url.encodedPath) {
                "/3/movie/7" -> TmdbResponse(200, """{"title":"北风","overview":"简介","release_date":"1999-01-01",
                    "vote_average":7,"poster_path":"/a.jpg","genres":[{"name":"甲"},{"name":"乙"},{"name":"丙"},{"name":"丁"}]}""")
                "/3/movie/7/credits" -> TmdbResponse(200, """{"cast":[$actors]}""")
                else -> throw SocketTimeoutException()
            }
        }
        val detail = client.fetchDetail(MOVIE, "7")!!
        assertEquals("北风", detail.title)
        assertEquals("简介", detail.overview)
        assertEquals("1999", detail.year)
        assertEquals("7.0", detail.rating)
        assertTrue(detail.posterUrl!!.endsWith("/a.jpg"))
        assertEquals(listOf("甲", "乙", "丙"), detail.genres)
        assertEquals(20, detail.cast.size)
        assertEquals("演员20", detail.cast.last().name)
        assertEquals("角色1", detail.cast.first().character)
        assertTrue(detail.cast.first().profileUrl!!.endsWith("/p.jpg"))
        assertNull(client.fetchDetail(TV, "99"))
    }

    @Test fun noMatchCooldownExpiresAtExactlyOneDayAndManualRetryBypassesIt() = runTest {
        val store = MemoryStore(row("a"))
        var time = 123L
        var calls = 0
        val manager = LibrarySyncManager(store, client { calls++; empty }) { time }
        assertEquals(1, manager.enrichLibrary(session, MOVIE, "dir").noMatch)
        assertEquals(time, store["a"].tmdbCheckedAt)
        time += 86_399_999
        assertEquals(1, manager.enrichLibrary(session, MOVIE, "dir").skipped)
        assertEquals(1, calls)
        time++
        assertEquals(1, manager.enrichLibrary(session, MOVIE, "dir").noMatch)
        assertEquals(2, calls)
        time++
        assertEquals(1, manager.enrichLibrary(session, MOVIE, "dir", forceRetryNoMatch = true).noMatch)
        assertEquals(3, calls)
        assertEquals(time, store["a"].tmdbCheckedAt)
    }

    @Test fun noTokenAndTransientFailuresLeaveCheckTimeUntouched() = runTest {
        val store = MemoryStore(row("a"))
        val noToken = LibrarySyncManager(store, client(null))
        assertEquals(1, noToken.enrichLibrary(session, MOVIE, "dir").skipped)
        var calls = 0
        val client = client(clock = { testScheduler.currentTime }) {
            when (++calls) {
                1 -> throw SocketTimeoutException()
                2 -> TmdbResponse(503)
                3 -> TmdbResponse(200, "{}")
                4 -> TmdbResponse(200, "broken")
                5, 6 -> TmdbResponse(429, retryAfter = "1")
                else -> hit
            }
        }
        val manager = LibrarySyncManager(store, client)
        repeat(5) {
            assertEquals(1, manager.enrichLibrary(session, MOVIE, "dir").transientErrors)
            assertEquals(0L, store["a"].tmdbCheckedAt)
            assertEquals(0, store.metadataWrites)
        }
        assertEquals(3000L, testScheduler.currentTime)
        assertEquals(1, manager.enrichLibrary(session, MOVIE, "dir").matched)
        assertEquals(1, store.metadataWrites)
        assertEquals(1, manager.enrichLibrary(session, MOVIE, "dir", forceRetryNoMatch = true).skipped)
        assertEquals(7, calls)
    }

    @Test fun visibleFidsComeFirstOnceThenTheRemainingStoreOrder() = runTest {
        val store = MemoryStore(row("a"), row("b"), row("c"), row("d"), row("e"))
        val calls = mutableListOf<String>()
        val manager = LibrarySyncManager(store, client {
            calls.add(it.url.queryParameter("query")!!)
            delay(50)
            empty
        })
        manager.enrichLibrary(session, MOVIE, "dir", listOf("e", "c", "e", "missing", "b", "d"))
        assertEquals(listOf("e", "c", "b", "d", "a"), calls)
    }

    @Test fun reachesRootEntry51AndScansPastFilteredPages() = runTest {
        val store = MemoryStore()
        store.prefs = store.prefs.copy(movieDirFid = null)
        val requests = mutableListOf<Pair<String, Int>>()
        val drive = Listing { fid, page ->
            requests.add(fid to page)
            when (fid to page) {
                "0" to 1 -> Page(List(50) { Entry("f$it", "电影", false) }, true)
                "0" to 2 -> Page(listOf(Entry("new", "电影", true)), false)
                "new" to 1 -> Page(emptyList(), true, listOf("subtitle"))
                "new" to 2 -> Page(listOf(Entry("one", "电影.mp4", false, 77, 99)), false)
                else -> error("unexpected page")
            }
        }
        val outcome = LibrarySyncManager(store, client()).syncDirectory(session, drive, MOVIE)
        assertTrue(outcome is SyncOutcome.Success)
        assertEquals("new", outcome.dirFid)
        assertEquals("new", store.prefs.movieDirFid)
        assertEquals(listOf("0" to 1, "0" to 2, "new" to 1, "new" to 2), requests)
        assertEquals(1, outcome.totalCount)
        assertEquals(1, outcome.newlyAddedCount)
        assertEquals(77L, store["one"].sizeBytes)
        assertEquals(99L, store["one"].updatedAt)
        assertEquals("电影", store["one"].title)
        assertEquals(1, store.prunes)
    }

    @Test fun missingCachedFolderPreservesOldRowsUntilReplacementSucceeds() = runTest {
        val store = MemoryStore(row("old"))
        val manager = LibrarySyncManager(store, client())
        var found = false
        var failSecondPage = true
        val drive = Listing { folder, page ->
            when (folder) {
                "dir" -> throw CloudError(Issue.MISSING)
                "0" -> Page(if (found) listOf(Entry("replacement", "电影", true)) else emptyList(), false)
                "replacement" -> if (page == 1) pageOf("fresh", true) else {
                    if (failSecondPage) throw CloudError(Issue.NETWORK)
                    Page(emptyList(), false)
                }
                else -> error("unexpected folder")
            }
        }
        assertTrue(manager.syncDirectory(session, drive, MOVIE) is SyncOutcome.MissingDirectory)
        found = true
        assertTrue(manager.syncDirectory(session, drive, MOVIE) is SyncOutcome.Failed)
        assertEquals("dir", store.prefs.movieDirFid)
        assertTrue(store.contains("old"))
        assertEquals(0, store.prunes)
        failSecondPage = false
        assertTrue(manager.syncDirectory(session, drive, MOVIE) is SyncOutcome.Success)
        assertEquals("replacement", store.prefs.movieDirFid)
        assertTrue(store.contains("fresh"))
    }

    @Test fun completedScanPreservesFreshMetadataAndCountsButResetsRenames() = runTest {
        val cached = row("same", TV).copy(tmdbId = "9", posterUrl = "p", year = "2010", rating = "9.0",
            overview = "cached", tmdbMatched = true, tmdbCheckedAt = 900, actualEpisodeCount = 10)
        val renamed = cached.copy(fid = "rename", rawName = "旧名", sourceNameHash = TmdbNameParser.sourceNameHash("旧名"))
        val store = MemoryStore(cached, renamed, row("stale", TV))
        val calls = mutableListOf<String>()
        val manager = LibrarySyncManager(store, client {
            calls.add(it.url.encodedPath)
            if (it.url.encodedPath.endsWith("season/3")) TmdbResponse(200, """{"episodes":[1,2]}""") else hit
        }) { 1000L }
        assertEquals(3, manager.observeLibrary(session, TV, "dir").first().size)
        val drive = Listing { folder, page ->
            assertEquals("dir", folder)
            if (page == 1) pageOf("new", true) else {
                assertTrue(store.contains("new"))
                assertTrue(store.contains("stale"))
                store.put(cached.copy(actualEpisodeCount = 11, overview = "updated"))
                Page(listOf(Entry("new", "new", true), Entry("same", "same", true),
                    Entry("rename", "新名第三季", true)), false)
            }
        }
        val result = manager.syncDirectory(session, drive, TV)
        assertTrue(result is SyncOutcome.Success)
        assertEquals(3, result.totalCount)
        assertEquals(1, result.newlyAddedCount)
        assertEquals(1, store.prunes)
        assertFalse(store.contains("stale"))
        assertEquals(cached.copy(actualEpisodeCount = 11, overview = "updated", syncBatchId = 1), store["same"])
        val reset = store["rename"]
        assertEquals(10, reset.actualEpisodeCount)
        assertEquals(3, reset.seasonNumber)
        assertFalse(reset.tmdbMatched)
        assertEquals(0L, reset.tmdbCheckedAt)
        assertTrue(listOf(reset.tmdbId, reset.posterUrl, reset.year, reset.rating, reset.overview).all { it == null })
        assertEquals(TmdbNameParser.sourceNameHash("新名第三季"), reset.sourceNameHash)
        assertEquals(2, manager.enrichLibrary(session, TV, "dir").matched)
        assertEquals(2, calls.count { it == "/3/search/tv" })
        assertEquals("42", store["rename"].tmdbId)
        assertEquals(10, store["rename"].actualEpisodeCount)
        assertEquals(1000L, store["rename"].tmdbCheckedAt)
    }

    @Test fun lateOldPageOrCompletionCannotRemoveNewerRows() = runTest {
        for (pauseBeforePrune in listOf(true, false)) {
            val store = MemoryStore(row("cached"))
            val manager = LibrarySyncManager(store, client())
            val paused = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            suspend fun pause() {
                paused.complete(Unit)
                resume.await()
            }
            store.beforePrune = { if (it == 1L && pauseBeforePrune) pause() }
            val old = async {
                manager.syncDirectory(session, Listing { _, page ->
                    if (page == 1) pageOf("old", true) else {
                        if (!pauseBeforePrune) pause()
                        pageOf("late")
                    }
                }, MOVIE)
            }
            paused.await()
            assertTrue(store.contains("old"))
            val fresh = manager.syncDirectory(session, Listing { _, _ -> pageOf("new") }, MOVIE)
            assertTrue(fresh is SyncOutcome.Success)
            resume.complete(Unit)
            assertTrue(old.await() is SyncOutcome.Superseded)
            assertEquals(1, store.prunes)
            assertEquals(2L, store["new"].syncBatchId)
            assertFalse(store.contains("old"))
            assertFalse(store.contains("late"))
        }
    }

    @Test fun interruptedOrRepeatedPagesNeverPrune() = runTest {
        for (reason in listOf("network", "repeat", "repeatEnd", "cancel", "session")) {
            val store = MemoryStore(row("cached"))
            val drive = Listing { _, page ->
                if (page == 1) pageOf("first", true) else when (reason) {
                    "network" -> throw CloudError(Issue.NETWORK)
                    "repeat", "repeatEnd" -> pageOf("first", reason == "repeat")
                    "cancel" -> throw CancellationException()
                    else -> { store.active = SessionScope(session.account, 2); pageOf("other") }
                }
            }
            val result = LibrarySyncManager(store, client()).syncDirectory(session, drive, MOVIE)
            when (reason) {
                "cancel" -> assertTrue(result is SyncOutcome.Cancelled)
                "session" -> assertTrue(result is SyncOutcome.SessionChanged)
                "network" -> assertEquals(Issue.NETWORK, (result as SyncOutcome.Failed).issue)
                else -> assertEquals(Issue.REPEAT, (result as SyncOutcome.Failed).issue)
            }
            assertTrue(store.contains("first"))
            assertTrue(store.contains("cached"))
            assertFalse(store.contains("other"))
            assertEquals(0, store.prunes)
        }
    }

    @Test fun cancelledJobCannotPruneWhileWaitingForPageTwo() = runTest {
        val store = MemoryStore(row("cached"))
        val started = CompletableDeferred<Unit>()
        val drive = Listing { _, page ->
            if (page == 1) pageOf("first", true) else {
                started.complete(Unit)
                awaitCancellation()
            }
        }
        val job = launch { LibrarySyncManager(store, client()).syncDirectory(session, drive, MOVIE) }
        started.await()
        job.cancelAndJoin()
        assertTrue(store.contains("cached"))
        assertEquals(0, store.prunes)
    }

    @Test fun lateLookupCannotWriteAfterRenameOrSessionSwitch() = runTest {
        for (rename in listOf(true, false)) {
            val store = MemoryStore(row("a"))
            val started = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            val manager = LibrarySyncManager(store, client { started.complete(Unit); resume.await(); hit })
            val pending = async { manager.enrichLibrary(session, MOVIE, "dir") }
            started.await()
            if (rename) {
                manager.syncDirectory(session, Listing { _, _ -> Page(listOf(Entry("a", "changed", true)), false) }, MOVIE)
            } else store.active = SessionScope(session.account, 2)
            resume.complete(Unit)
            assertEquals(0, pending.await().matched)
            assertEquals(0, store.metadataWrites)
            assertEquals(0L, store["a"].tmdbCheckedAt)
        }
    }

    @Test fun tmdbCatalogMapsGenresRegionsAndFiltersPersonalPaths() {
        assertEquals("科幻", TmdbCatalog.genreName(MOVIE, 878))
        assertEquals("科幻奇幻", TmdbCatalog.genreName(TV, 10765))
        assertEquals(listOf("动作", "科幻"), TmdbCatalog.genreNames(MOVIE, listOf(28, 878, 28, 99999)))
        assertEquals("中国大陆", TmdbCatalog.regionName("cn"))
        assertEquals("日本", TmdbCatalog.regionName("JP"))
        assertEquals("ZZ", TmdbCatalog.regionName("zz"))
        assertEquals("28,878", TmdbCatalog.encodeGenreIds(listOf(28, -1, 0, 878, 28)))
        assertEquals(listOf(28, 878), TmdbCatalog.parseGenreIds("28, 878, bad, 0"))
        assertEquals("CN,US", TmdbCatalog.encodeRegionCodes(listOf("cn", "US", "bad", "CN")))
        assertEquals(listOf("CN", "US"), TmdbCatalog.parseRegionCodes("cn, us, 123"))

        assertTrue(TmdbPrivacyFilter.isBlockedPersonalPath("/手机相册/2025", "旅行.mp4"))
        assertTrue(TmdbPrivacyFilter.isBlockedPersonalPath("/工作文档/会议", "demo.mp4"))
        assertTrue(TmdbPrivacyFilter.isBlockedPersonalPath("/DCIM/Camera", "clip.mp4"))
        assertTrue(TmdbPrivacyFilter.isBlockedPersonalPath("/杂项", "IMG_20250401_123456.mp4"))
        assertFalse(TmdbPrivacyFilter.isBlockedPersonalPath("/影视/番剧", "工作细胞.mkv"))
        assertFalse(TmdbPrivacyFilter.isBlockedPersonalPath("/电影/科幻", "星际穿越.2014.4K.mkv"))
    }

    @Test fun multiSearchFiltersPersonAndReclassifiesOnlyOnHighConfidence() = runTest {
        val paths = mutableListOf<String>()
        val multiClient = client { req ->
            paths.add(req.url.encodedPath)
            when (req.url.encodedPath) {
                "/3/search/multi" -> when (req.url.queryParameter("query")) {
                    "狂飙" -> TmdbResponse(
                        200,
                        """{"results":[
                            {"media_type":"person","id":9,"name":"狂飙演员"},
                            {"media_type":"tv","id":208771,"name":"狂飙","original_name":"狂飙",
                             "first_air_date":"2023-01-14","vote_average":8.5,"vote_count":180,
                             "poster_path":"/kb.jpg","overview":"主简介","genre_ids":[80,18],"origin_country":["CN"]}
                        ]}"""
                    )
                    "沙丘" -> TmdbResponse(
                        200,
                        """{"results":[
                            {"media_type":"tv","id":301,"name":"沙丘","first_air_date":"2000-12-03",
                             "vote_average":7.0,"vote_count":120,"poster_path":"/dune_tv.jpg","genre_ids":[10765]},
                            {"media_type":"movie","id":438631,"title":"沙丘","release_date":"2021-09-15",
                             "vote_average":7.8,"vote_count":8000,"poster_path":"/dune_m.jpg","genre_ids":[878,12]}
                        ]}"""
                    )
                    "模糊影片" -> TmdbResponse(
                        200,
                        """{"results":[
                            {"media_type":"person","id":5,"name":"模糊影片"},
                            {"media_type":"tv","id":999,"name":"完全无关的剧集","first_air_date":"2015-01-01",
                             "vote_average":6.0,"vote_count":50,"poster_path":"/other.jpg","genre_ids":[18]}
                        ]}"""
                    )
                    else -> empty
                }
                "/3/tv/208771/season/1" -> TmdbResponse(200, """{"poster_path":"/kb_s1.jpg","overview":"第一季简介"}""")
                else -> error("unexpected path ${req.url.encodedPath}")
            }
        }

        val reclassified = multiClient.matchMulti("狂飙 (2023)", MOVIE, allowReclassify = true) as TmdbLookupResult.Matched
        assertEquals(TV, reclassified.match.mediaType)
        assertEquals("208771", reclassified.match.tmdbId)
        assertEquals(listOf(80, 18), reclassified.match.genreIds)
        assertEquals(listOf("CN"), reclassified.match.regionCodes)
        assertTrue(reclassified.match.posterUrl!!.endsWith("/kb_s1.jpg"))
        assertTrue("/3/tv/208771/season/1" in paths)

        // When allowReclassify = false, TV-only hit must not switch a MOVIE query.
        assertSame(TmdbLookupResult.NoMatch, multiClient.matchMulti("狂飙 (2023)", MOVIE, allowReclassify = false))

        // Ambiguous movie+tv with identical title preserves preferred local mediaType (MOVIE).
        val preserved = multiClient.matchMulti("沙丘", MOVIE, allowReclassify = true) as TmdbLookupResult.Matched
        assertEquals(MOVIE, preserved.match.mediaType)
        assertEquals("438631", preserved.match.tmdbId)
        assertEquals(listOf(878, 12), preserved.match.genreIds)

        // Low-confidence unrelated TV result must NOT reclassify a MOVIE.
        assertSame(TmdbLookupResult.NoMatch, multiClient.matchMulti("模糊影片", MOVIE, allowReclassify = true))
    }

    @Test fun tvSeriesMetadataReusesSearchAndBasicResponsesIncludingSeasonZero() = runTest {
        val paths = mutableListOf<String>()
        val api = client { request ->
            val path = request.url.encodedPath
            paths += path
            when (path) {
                "/3/search/tv", "/3/search/multi" -> TmdbResponse(200,
                    """{"results":[{"id":88,"media_type":"tv","name":"狂飙","poster_path":"/all.jpg","vote_count":100}]}""")
                "/3/tv/88/season/0" -> TmdbResponse(200, """{"poster_path":"/special.jpg"}""")
                "/3/tv/88" -> TmdbResponse(200, """{"original_name":"狂飙","poster_path":"/all.jpg"}""")
                else -> error(path)
            }
        }
        for (type in listOf("tv", "multi")) {
            val result = if (type == "tv") api.matchMedia(TV, "狂飙 S00")
                else api.matchMulti("狂飙 S00", TV, allowReclassify = true)
            val match = (result as TmdbLookupResult.Matched).match
            assertEquals(0, match.seasonNumber)
            assertEquals("狂飙", match.seriesTitle)
            assertEquals(TmdbNameParser.imageUrl("/all.jpg"), match.seriesPosterUrl)
            assertEquals(TmdbNameParser.imageUrl("/special.jpg"), match.posterUrl)
            assertEquals(listOf("/3/search/$type", "/3/tv/88/season/0"), paths)
            paths.clear()
        }
        val basic = (api.fetchBasicMetadata(TV, "88") as TmdbBackfillResult.Loaded).metadata
        assertEquals("狂飙", basic.seriesTitle)
        assertEquals(TmdbNameParser.imageUrl("/all.jpg"), basic.seriesPosterUrl)
        assertEquals(listOf("/3/tv/88"), paths)
    }

    @Test fun fetchBasicMetadataExtractsGenresRegionsAndDistinguishesNotFound() = runTest {
        val paths = mutableListOf<String>()
        val metaClient = client { req ->
            paths.add(req.url.encodedPath)
            when (req.url.encodedPath) {
                "/3/movie/157336" -> TmdbResponse(
                    200,
                    """{"id":157336,"title":"星际穿越","release_date":"2014-11-05","vote_average":8.43,
                        "poster_path":"/interstellar.jpg","overview":"简介",
                        "genres":[{"id":12,"name":"冒险"},{"id":18,"name":"剧情"},{"id":878,"name":"科幻"}],
                        "production_countries":[{"iso_3166_1":"GB"},{"iso_3166_1":"US"}]}"""
                )
                "/3/tv/404" -> TmdbResponse(404)
                "/3/tv/503" -> TmdbResponse(503)
                else -> error("unexpected ${req.url.encodedPath}")
            }
        }

        val loaded = metaClient.fetchBasicMetadata(MOVIE, "157336") as TmdbBackfillResult.Loaded
        assertEquals(listOf(12, 18, 878), loaded.metadata.genreIds)
        assertEquals(listOf("GB", "US"), loaded.metadata.regionCodes)
        assertEquals("2014", loaded.metadata.year)
        assertEquals("8.4", loaded.metadata.rating)
        assertEquals(listOf("/3/movie/157336"), paths) // No /credits or /season calls

        assertSame(TmdbBackfillResult.NotFound, metaClient.fetchBasicMetadata(TV, "404"))
        assertSame(TmdbBackfillResult.TransientError, metaClient.fetchBasicMetadata(TV, "503"))
        assertSame(TmdbBackfillResult.SkippedNoToken, client(null).fetchBasicMetadata(MOVIE, "157336"))
    }

    @Test fun workEnricherRespectsLocalOnlyModePrivacyPathsAndBackfillsOldItems() = runTest {
        val localSource = MediaSourceEntity("account", "src:local", "root1", "本地", "本地",
            modeHint = SourceModeHint.AUTO, enabled = true, onlineMetadataEnabled = false, configVersion = 1L)
        val autoSource = MediaSourceEntity("account", "src:auto", "root2", "影视", "影视",
            modeHint = SourceModeHint.AUTO, enabled = true, onlineMetadataEnabled = true, configVersion = 3L)

        val localWork = workRow("w:local", "src:local", MOVIE, "流浪地球", recognitionName = "流浪地球")
        val blankRecWork = workRow("w:blank", "src:auto", MOVIE, "01.mp4", recognitionName = "")
        val personalWork = workRow("w:album", "src:auto", MOVIE, "旅行.mp4", recognitionName = "旅行", parentPath = "/手机相册/2025")
        val autoReclassifyWork = workRow("w:kb", "src:auto", MOVIE, "狂飙 (2023).mp4", recognitionName = "狂飙 (2023)")
        val pinnedWork = workRow("w:pin", "src:auto", MOVIE, "狂飙 (2023).mp4", recognitionName = "狂飙 (2023)",
            userPinnedMediaType = MOVIE, classificationSource = ClassificationSource.MANUAL, groupingLocked = true)
        val oldMatchedWork = workRow("w:old", "src:auto", MOVIE, "星际穿越.mkv", recognitionName = "星际穿越",
            tmdbId = "157336", tmdbMatched = true, tmdbStatus = TmdbMatchStatus.MATCHED,
            metaEnrichStatus = MetaEnrichStatus.PENDING, posterUrl = "https://image.tmdb.org/t/p/w500/old.jpg")

        val store = WorkMemoryStore(
            sources = listOf(localSource, autoSource),
            works = listOf(localWork, blankRecWork, personalWork, autoReclassifyWork, pinnedWork, oldMatchedWork)
        )
        val calls = mutableListOf<String>()
        val tmdb = client { req ->
            calls.add("${req.url.encodedPath}?${req.url.queryParameter("query").orEmpty()}")
            when (req.url.encodedPath) {
                "/3/search/multi" -> TmdbResponse(
                    200,
                    """{"results":[{"media_type":"tv","id":208771,"name":"狂飙","first_air_date":"2023-01-14",
                        "vote_average":8.5,"vote_count":200,"poster_path":"/kb.jpg","genre_ids":[80,18],"origin_country":["CN"]}]}"""
                )
                "/3/tv/208771/season/1" -> TmdbResponse(200, """{"poster_path":"/kb_s1.jpg"}""")
                "/3/search/movie" -> TmdbResponse(
                    200,
                    """{"results":[{"id":555,"title":"狂飙电影","release_date":"2023-05-01","vote_average":7.2,
                        "poster_path":"/kbm.jpg","genre_ids":[28]}]}"""
                )
                "/3/movie/157336" -> TmdbResponse(
                    200,
                    """{"id":157336,"genres":[{"id":878,"name":"科幻"}],"production_countries":[{"iso_3166_1":"US"}]}"""
                )
                "/3/movie/555" -> TmdbResponse(
                    200,
                    """{"id":555,"genres":[{"id":28,"name":"动作"}],"production_countries":[{"iso_3166_1":"CN"}]}"""
                )
                else -> empty
            }
        }

        val enricher = WorkEnricher(store, tmdb) { 10_000L }

        // Local-only source emits ZERO TMDB calls.
        enricher.enrichSource(session, localSource, MOVIE)
        assertTrue(calls.isEmpty())

        // Auto source skips blank recognitionName & personal path, reclassifies unpinned work via /search/multi,
        // keeps pinned work on /search/movie, and backfills old matched item via /movie/157336 without re-searching.
        val summary = enricher.enrichSource(session, autoSource, MOVIE)
        assertEquals(2, summary.matched)
        assertEquals(1, summary.reclassified)
        assertEquals(2, summary.backfilled)

        assertEquals(TV, store["w:kb"].mediaType)
        assertEquals(ClassificationSource.TMDB, store["w:kb"].classificationSource)
        assertEquals("80,18", store["w:kb"].genreIds)
        assertEquals("CN", store["w:kb"].regionCodes)
        assertEquals(MetaEnrichStatus.COMPLETE, store["w:kb"].metaEnrichStatus)

        assertEquals(MOVIE, store["w:pin"].mediaType)
        assertEquals(MOVIE, store["w:pin"].userPinnedMediaType)
        assertEquals("555", store["w:pin"].tmdbId)
        assertEquals("28", store["w:pin"].genreIds)
        assertEquals("CN", store["w:pin"].regionCodes)

        assertEquals("878", store["w:old"].genreIds)
        assertEquals("US", store["w:old"].regionCodes)
        assertEquals(MetaEnrichStatus.COMPLETE, store["w:old"].metaEnrichStatus)
        assertFalse(calls.any { it.startsWith("/3/search/") && it.contains("星际穿越") })
        assertFalse(calls.any { it.contains("旅行") || it.contains("01") })

        // Stale configVersion write is strictly rejected.
        val staleSource = autoSource.copy(configVersion = 2L)
        store.putWork(workRow("w:stale", "src:auto", MOVIE, "新片.mp4", recognitionName = "新片"))
        assertEquals(0, enricher.enrichSource(session, staleSource, MOVIE).matched)
    }

    @Test fun midPlaybackReclassificationAlignsProgressAndRejectsStaleTimestamp() = runTest {
        val activeScope = MutableStateFlow<SessionScope?>(session)
        var currentWork = workRow("w:film1", "src:auto", MOVIE, "狂飙.mp4", recognitionName = "狂飙").copy(fid = "file1")
        val workFile = WorkFileEntity("account", "w:film1", "file1", WorkFileRole.FEATURE)
        val source = MediaSourceEntity("account", "src:auto", "root", "影视", "影视", enabled = true)
        val records = mutableListOf<WatchProgressEntity>()
        var clock = 1_000L

        val storage = object : ProgressStorage {
            override suspend fun load(scope: SessionScope, mediaType: String, containerFid: String, fileFid: String) =
                ProgressResolver("account", listOf(currentWork), listOf(workFile), listOf(source))
                    .resolveWorkResume(records, currentWork.workId)?.takeIf { it.fileFid == fileFid }

            override suspend fun latestForContainer(scope: SessionScope, mediaType: String, containerFid: String) =
                ProgressResolver("account", listOf(currentWork), listOf(workFile), listOf(source))
                    .resolveWorkResume(records, currentWork.workId)

            override suspend fun save(
                scope: SessionScope, mediaType: String, containerFid: String, fileFid: String,
                positionMs: Long, durationMs: Long, completed: Boolean, preferredQuality: String?, nowMs: Long
            ): Boolean {
                val latest = records.filter { it.fileFid == fileFid }.maxByOrNull { it.lastWatchedAt }
                if (!ProgressResolver.shouldAcceptProgressWrite(latest, nowMs)) return false
                // Align to the work's latest mediaType & containerFid just like AccountStore.saveProgressForFile.
                val next = WatchProgressEntity("account", currentWork.mediaType, currentWork.fid, fileFid,
                    positionMs, durationMs, completed, preferredQuality, nowMs)
                records.removeAll {
                    it.mediaType == next.mediaType && it.containerFid == next.containerFid && it.fileFid == next.fileFid
                }
                records.add(next)
                return true
            }
        }

        val engine = FakePlaybackEngine()
        val drive = object : Drive {
            override suspend fun list(folder: String, page: Int) = error("unused")
            override suspend fun begin() = error("unused")
            override suspend fun poll(code: LoginChallenge) = error("unused")
            override suspend fun authorize(confirmed: Scan.Confirmed) = error("unused")
            override suspend fun streams(entry: Entry) = listOf(Stream("1080p", "https://stream.example/1.m3u8"))
            override fun close() {}
        }
        val coordinator = PlaybackCoordinator(backgroundScope, drive, engine, storage, activeScope, nowMs = { clock }, elapsedMs = { clock })

        // Start playback while work is still classified as MOVIE.
        coordinator.open(MOVIE, "file1", listOf(Entry("file1", "狂飙.mp4", false)), initialIndex = 0, allowAutoNext = false)
        testScheduler.runCurrent()

        engine.position = 120_000L
        engine.duration = 2_400_000L
        clock = 2_000L
        coordinator.onPaused()
        assertEquals(MOVIE, records.single().mediaType)

        // Mid-playback reclassification switches the work to TV (manual pin or TMDB).
        currentWork = currentWork.copy(
            mediaType = TV,
            userPinnedMediaType = TV,
            classificationSource = ClassificationSource.MANUAL,
            groupingLocked = true
        )

        // Next progress save writes under TV automatically.
        engine.position = 2_400_000L
        clock = 5_000L
        coordinator.onEnded()
        assertTrue(records.any { it.mediaType == TV && it.completed && it.lastWatchedAt == 5_000L })

        // Stale out-of-order write from an earlier timestamp is rejected.
        assertFalse(storage.save(session, MOVIE, "file1", "file1", 50_000L, 2_400_000L, false, "1080p", 3_000L))

        // ProgressResolver shows NO ghost unfinished card on MOVIE or TV.
        val resolver = ProgressResolver("account", listOf(currentWork), listOf(workFile), listOf(source))
        assertNull(resolver.resolveHomeResume(records, MOVIE))
        assertNull(resolver.resolveHomeResume(records, TV))
        assertTrue(resolver.resolveWorkResume(records, currentWork.workId)!!.completed)
    }

    @Test fun officialNoiseTagIsStrippedAndDoesNotMismatchOfficialSecrets() = runTest {
        val candidates = TmdbNameParser.searchCandidates("Chou Kaguya hime 官方 (2026)")
        assertFalse(candidates.any { it.query == "官方" })
        assertTrue(candidates.any { it.query == "Chou Kaguya hime" && it.year == "2026" })

        // Real film title "官方机密 (2019)" stays intact.
        val secrets = TmdbNameParser.searchCandidates("官方机密 (2019)")
        assertTrue(secrets.any { it.query == "官方机密" && it.year == "2019" })

        // Even when an earlier query returns a far-off-year partial title mismatch, matchMedia skips to the exact match.
        val c = client { req ->
            when (req.url.queryParameter("query")) {
                "超时空辉夜姬! Chou Kaguya hime" -> empty
                "超时空辉夜姬!" -> TmdbResponse(
                    200,
                    """{"results":[{"id":9001,"title":"超时空辉夜姬！","release_date":"2026-01-22","vote_average":8.1,"poster_path":"/kaguya.jpg"}]}"""
                )
                else -> empty
            }
        }
        val matched = c.matchMedia(MOVIE, "超时空辉夜姬! Chou Kaguya hime (2026)") as TmdbLookupResult.Matched
        assertEquals("9001", matched.match.tmdbId)
        assertEquals("2026", matched.match.year)
    }

    @Test fun mixedLatinHanziTitleAndSlashTitleGenerateCleanTmdbCandidates() = runTest {
        // "FX战士久留美" contains both Latin ("FX") and Hanzi in one token; must still be extracted cleanly.
        val fx = TmdbNameParser.searchCandidates("FX战士久留美 FX Senshi Kurumi chan")
        assertTrue(TmdbQuery("FX战士久留美") in fx)
        assertTrue(TmdbQuery("FX Senshi Kurumi chan") in fx)

        // "异国日记" must not lose "国日".
        val diary = TmdbNameParser.searchCandidates("异国日记 (2026)")
        assertTrue(TmdbQuery("异国日记", "2026") in diary)

        // Slash-separated dual Chinese titles split into both candidates.
        val slash = TmdbNameParser.searchCandidates("午夜的倾心旋律/午夜心旋律")
        assertTrue(TmdbQuery("午夜的倾心旋律") in slash)
        assertTrue(TmdbQuery("午夜心旋律") in slash)
    }

    @Test fun laterTvSeasonDropsFirstAirYearValidatesTargetSeasonAndHandlesErrors() = runTest {
        // 1. "毛骗 (2015) 第3季" & "毛骗 第3季": main show (2010, 3 seasons) beats same-year 1-season duplicate
        // in both matchMedia and matchMulti with ZERO first_air_date_year and ZERO extra season probes.
        val maopianResults = """{"results":[
            {"media_type":"tv","id":320986,"name":"毛骗 终结篇","first_air_date":"2015-09-10","vote_average":9.1,"vote_count":80,"poster_path":"/dup.jpg"},
            {"media_type":"tv","id":78013,"name":"毛骗","first_air_date":"2010-06-07","vote_average":9.3,"vote_count":120,"poster_path":"/main.jpg"}
        ]}"""
        for (raw in listOf("毛骗 (2015) 第3季", "毛骗 第3季")) {
            val paths = mutableListOf<String>()
            val c = client { req ->
                paths.add(req.url.encodedPath)
                when (req.url.encodedPath) {
                    "/3/search/tv" -> {
                        assertNull(req.url.queryParameter("first_air_date_year"))
                        assertEquals("毛骗", req.url.queryParameter("query"))
                        TmdbResponse(200, maopianResults)
                    }
                    "/3/search/multi" -> TmdbResponse(200, maopianResults)
                    "/3/tv/78013/season/3" -> TmdbResponse(
                        200,
                        """{"season_number":3,"air_date":"2015-09-10","poster_path":"/s3.jpg","overview":"终结篇"}"""
                    )
                    "/3/tv/320986/season/3" -> TmdbResponse(404)
                    else -> error("unexpected ${req.url.encodedPath}")
                }
            }
            val single = (c.matchMedia(TV, raw) as TmdbLookupResult.Matched).match
            assertEquals("78013", single.tmdbId)
            assertEquals(3, single.seasonNumber)
            assertTrue(single.posterUrl!!.endsWith("/s3.jpg"))
            assertEquals(listOf("/3/search/tv", "/3/tv/78013/season/3"), paths)

            paths.clear()
            val multi = (c.matchMulti(raw, TV, allowReclassify = true) as TmdbLookupResult.Matched).match
            assertEquals("78013", multi.tmdbId)
            assertEquals(3, multi.seasonNumber)
            assertEquals(listOf("/3/search/multi", "/3/tv/78013/season/3"), paths)
        }

        // 2. When a 1-season exact-title duplicate ranks #1 and returns 404 on /season/3,
        // both matchMedia and matchMulti reject it and fall through to #2 on the SAME search page.
        val tieSamePage = """{"results":[
            {"media_type":"tv","id":320986,"name":"毛骗","first_air_date":"2015-09-10","vote_average":9.0,"vote_count":80,"poster_path":"/dup.jpg"},
            {"media_type":"tv","id":78013,"name":"毛骗","first_air_date":"2010-06-07","vote_average":9.3,"vote_count":80,"poster_path":"/main.jpg"}
        ]}"""
        val fallbackPaths = mutableListOf<String>()
        val fallbackClient = client { req ->
            fallbackPaths.add(req.url.encodedPath)
            when (req.url.encodedPath) {
                "/3/search/tv", "/3/search/multi" -> TmdbResponse(200, tieSamePage)
                "/3/tv/320986/season/3" -> TmdbResponse(404)
                "/3/tv/78013/season/3" -> TmdbResponse(200, """{"season_number":3,"poster_path":"/s3.jpg"}""")
                else -> error("unexpected ${req.url.encodedPath}")
            }
        }
        assertEquals("78013", (fallbackClient.matchMedia(TV, "毛骗 第3季") as TmdbLookupResult.Matched).match.tmdbId)
        assertEquals(listOf("/3/search/tv", "/3/tv/320986/season/3", "/3/tv/78013/season/3"), fallbackPaths)
        fallbackPaths.clear()
        assertEquals("78013", (fallbackClient.matchMulti("毛骗 第3季", TV) as TmdbLookupResult.Matched).match.tmdbId)
        assertEquals(listOf("/3/search/multi", "/3/tv/320986/season/3", "/3/tv/78013/season/3"), fallbackPaths)

        // 3. Only 1-season candidate returning 404 or mismatched season_number MUST return NoMatch (never Matched!).
        val onlyDup = """{"results":[{"media_type":"tv","id":320986,"name":"毛骗","first_air_date":"2015-09-10","poster_path":"/dup.jpg"}]}"""
        for (seasonResp in listOf(TmdbResponse(404), TmdbResponse(200, """{"season_number":1,"poster_path":"/wrong.jpg"}"""))) {
            val noSeasonClient = client { req ->
                when (req.url.encodedPath) {
                    "/3/search/tv", "/3/search/multi" -> TmdbResponse(200, onlyDup)
                    "/3/tv/320986/season/3" -> seasonResp
                    else -> error("unexpected ${req.url.encodedPath}")
                }
            }
            assertSame(TmdbLookupResult.NoMatch, noSeasonClient.matchMedia(TV, "毛骗 第3季"))
            assertSame(TmdbLookupResult.NoMatch, noSeasonClient.matchMulti("毛骗 第3季", TV))
        }

        // 4. Transient 503 / 429 on target season MUST return TransientError immediately without switching shows or writing NoMatch.
        for (errorCode in listOf(503, 429)) {
            val errPaths = mutableListOf<String>()
            val errClient = TmdbClient(
                TmdbTokenSource { it("fixture") },
                TmdbTransport { req ->
                    errPaths.add(req.url.encodedPath)
                    when (req.url.encodedPath) {
                        "/3/search/tv", "/3/search/multi" -> TmdbResponse(200, tieSamePage)
                        "/3/tv/320986/season/3" -> TmdbResponse(errorCode, retryAfter = "1")
                        else -> error("must not probe another show after transient error: ${req.url.encodedPath}")
                    }
                },
                clock = { testScheduler.currentTime },
                delayFn = { delay(it) }
            )
            assertSame(TmdbLookupResult.TransientError, errClient.matchMedia(TV, "毛骗 第3季"))
            assertFalse("/3/tv/78013/season/3" in errPaths)
            errPaths.clear()
            assertSame(TmdbLookupResult.TransientError, errClient.matchMulti("毛骗 第3季", TV))
            assertFalse("/3/tv/78013/season/3" in errPaths)
        }

        // 5. Same-title remake tie-breaking uses season air_date proximity (within 1 extra probe);
        // missing season air_date/poster never disqualifies a valid single candidate.
        val remakes = """{"results":[
            {"media_type":"tv","id":100,"name":"流星花园","first_air_date":"2001-04-12","vote_count":100,"poster_path":"/old.jpg"},
            {"media_type":"tv","id":200,"name":"流星花园","first_air_date":"2018-07-09","vote_count":100,"poster_path":"/new.jpg"}
        ]}"""
        val remakePaths = mutableListOf<String>()
        val remakeClient = client { req ->
            remakePaths.add(req.url.encodedPath)
            when (req.url.encodedPath) {
                "/3/search/tv", "/3/search/multi" -> TmdbResponse(200, remakes)
                "/3/tv/100/season/2" -> TmdbResponse(200, """{"season_number":2,"air_date":"2002-11-11"}""")
                "/3/tv/200/season/2" -> TmdbResponse(200, """{"season_number":2,"air_date":"2019-07-09","poster_path":"/new_s2.jpg"}""")
                else -> error("unexpected ${req.url.encodedPath}")
            }
        }
        assertEquals("200", (remakeClient.matchMedia(TV, "流星花园 (2019) 第2季") as TmdbLookupResult.Matched).match.tmdbId)
        assertEquals(listOf("/3/search/tv", "/3/tv/100/season/2", "/3/tv/200/season/2"), remakePaths)
        remakePaths.clear()
        assertEquals("200", (remakeClient.matchMulti("流星花园 (2019) 第2季", TV) as TmdbLookupResult.Matched).match.tmdbId)
        assertEquals(listOf("/3/search/multi", "/3/tv/100/season/2", "/3/tv/200/season/2"), remakePaths)

        // Missing air_date and poster_path on target season still matches and falls back to series poster.
        val missingDateClient = client { req ->
            when (req.url.encodedPath) {
                "/3/search/tv" -> TmdbResponse(
                    200,
                    """{"results":[{"id":555,"name":"冰之城墙","first_air_date":"2026-04-01","poster_path":"/ice.jpg"}]}"""
                )
                "/3/tv/555/season/2" -> TmdbResponse(200, """{"season_number":2}""")
                else -> error("unexpected ${req.url.encodedPath}")
            }
        }
        val iceMatch = (missingDateClient.matchMedia(TV, "冰之城墙 第2季 (2026)") as TmdbLookupResult.Matched).match
        assertEquals("555", iceMatch.tmdbId)
        assertTrue(iceMatch.posterUrl!!.endsWith("/ice.jpg"))

        // 6. Per-lookup (id, season) cache prevents duplicate season requests across bilingual queries,
        // and multi-search keeps Movie year scoring intact while applying later-season rules to TV only.
        var season3Calls = 0
        val cacheClient = client { req ->
            when (req.url.encodedPath) {
                "/3/search/tv" -> TmdbResponse(
                    200,
                    """{"results":[{"id":320986,"name":"毛骗","first_air_date":"2015-09-10"}]}"""
                )
                "/3/tv/320986/season/3" -> {
                    season3Calls++
                    TmdbResponse(404)
                }
                else -> error("unexpected ${req.url.encodedPath}")
            }
        }
        assertSame(TmdbLookupResult.NoMatch, cacheClient.matchMedia(TV, "毛骗 Maopian (2015) 第3季"))
        assertEquals(1, season3Calls)

        // Multi-search preserves Movie release_date year scoring when comparing same-title Movies.
        val movieYearMulti = client { req ->
            assertEquals("/3/search/multi", req.url.encodedPath)
            TmdbResponse(
                200,
                """{"results":[
                    {"media_type":"movie","id":11,"title":"沙丘","release_date":"1984-12-14","vote_count":100,"poster_path":"/old.jpg"},
                    {"media_type":"movie","id":22,"title":"沙丘","release_date":"2021-09-15","vote_count":100,"poster_path":"/new.jpg"}
                ]}"""
            )
        }
        val duneMatch = (movieYearMulti.matchMulti("沙丘 (2021)", MOVIE) as TmdbLookupResult.Matched).match
        assertEquals(MOVIE, duneMatch.mediaType)
        assertEquals("22", duneMatch.tmdbId)
    }

    @Test fun theatricalMarkerFallbackPreservesOriginalFirstProtectsCoreTitleAndSkipsWeakHits() = runTest {
        // Standalone theatrical markers keep original query first and tag cleaned fallback as theatricalFallback = true.
        assertEquals(
            listOf(
                TmdbQuery("假面骑士555 剧场 消失的天堂"),
                TmdbQuery("假面骑士555 消失的天堂", theatricalFallback = true)
            ),
            TmdbNameParser.searchCandidates("假面骑士555 剧场 消失的天堂")
        )
        assertEquals(
            listOf(
                TmdbQuery("假面骑士555 剧场版 消失的天堂", "2003"),
                TmdbQuery("假面骑士555 剧场版 消失的天堂"),
                TmdbQuery("假面骑士555 消失的天堂", "2003", theatricalFallback = true),
                TmdbQuery("假面骑士555 消失的天堂", theatricalFallback = true)
            ),
            TmdbNameParser.searchCandidates("假面骑士555 剧场版 消失的天堂 (2003)")
        )
        assertEquals(
            listOf(
                TmdbQuery("假面骑士555 劇場版 消失的天堂"),
                TmdbQuery("假面骑士555 消失的天堂", theatricalFallback = true)
            ),
            TmdbNameParser.searchCandidates("假面骑士555 劇場版 消失的天堂")
        )
        // Core titles containing "剧场" as part of the word MUST NOT be stripped.
        assertEquals(
            listOf(TmdbQuery("午夜剧场", "2020"), TmdbQuery("午夜剧场")),
            TmdbNameParser.searchCandidates("午夜剧场 (2020)")
        )
        assertEquals(listOf(TmdbQuery("剧场魅影")), TmdbNameParser.searchCandidates("剧场魅影"))

        // Single-type movie search: weak partial match on first noisy query must NOT cut off clean fallback query.
        val queries = mutableListOf<String>()
        val movieClient = client { req ->
            val q = req.url.queryParameter("query")!!
            queries.add(q)
            when (q) {
                "假面骑士555 剧场 消失的天堂" -> TmdbResponse(
                    200,
                    """{"results":[{"id":999,"title":"假面骑士555","release_date":"2003-01-26","poster_path":"/wrong.jpg"}]}"""
                )
                "假面骑士555 消失的天堂" -> TmdbResponse(
                    200,
                    """{"results":[{"id":784689,"title":"假面骑士555：消失的天堂","release_date":"2003-08-16","vote_average":7.5,"poster_path":"/faiz_movie.jpg"}]}"""
                )
                else -> empty
            }
        }
        val movieMatch = (movieClient.matchMedia(MOVIE, "假面骑士555 剧场 消失的天堂") as TmdbLookupResult.Matched).match
        assertEquals(listOf("假面骑士555 剧场 消失的天堂", "假面骑士555 消失的天堂"), queries)
        assertEquals("784689", movieMatch.tmdbId)
        assertEquals("2003", movieMatch.year)
        assertTrue(movieMatch.posterUrl!!.endsWith("/faiz_movie.jpg"))

        // Multi-search (AUTO source): noisy first query returning TV "假面骑士555" must NOT reclassify the movie to TV;
        // fallback query matches Movie 784689 cleanly.
        val multiQueries = mutableListOf<String>()
        val multiClient = client { req ->
            val q = req.url.queryParameter("query")!!
            multiQueries.add(q)
            when (q) {
                "假面骑士555 剧场 消失的天堂" -> TmdbResponse(
                    200,
                    """{"results":[
                        {"media_type":"tv","id":1995,"name":"假面骑士555","first_air_date":"2003-01-26","vote_count":100,"poster_path":"/tv.jpg"},
                        {"media_type":"movie","id":999,"title":"假面骑士555","release_date":"2003-01-26","vote_count":5,"poster_path":"/weak.jpg"}
                    ]}"""
                )
                "假面骑士555 消失的天堂" -> TmdbResponse(
                    200,
                    """{"results":[{"media_type":"movie","id":784689,"title":"假面骑士555：消失的天堂","release_date":"2003-08-16","vote_average":7.5,"vote_count":80,"poster_path":"/faiz_movie.jpg"}]}"""
                )
                else -> empty
            }
        }
        val autoMatch = (multiClient.matchMulti("假面骑士555 剧场 消失的天堂", MOVIE, allowReclassify = true) as TmdbLookupResult.Matched).match
        assertEquals(listOf("假面骑士555 剧场 消失的天堂", "假面骑士555 消失的天堂"), multiQueries)
        assertEquals(MOVIE, autoMatch.mediaType)
        assertEquals("784689", autoMatch.tmdbId)
    }

    @Test fun reviewP1TheatricalFallbackNeverMatchesOrReclassifiesBackToMainTvSeries() = runTest {
        val tv11 = """{"results":[{"media_type":"tv","id":11,"name":"假面骑士555","first_air_date":"2003-01-26","vote_count":120,"poster_path":"/main_tv.jpg"}]}"""
        val seenQueries = mutableListOf<String>()
        val api = client { req ->
            val path = req.url.encodedPath
            when (path) {
                "/3/search/tv", "/3/search/multi" -> {
                    val q = req.url.queryParameter("query")!!
                    seenQueries.add("$path:$q")
                    when (q) {
                        "假面骑士555", "假面骑士555 消失的天堂" -> TmdbResponse(200, tv11)
                        else -> empty
                    }
                }
                "/3/tv/11/season/1" -> TmdbResponse(200, """{"season_number":1,"poster_path":"/tv_s1.jpg"}""")
                else -> error("unexpected $path")
            }
        }

        // 1. AUTO source movie "假面骑士555 剧场版": stripped query "假面骑士555" returning ONLY tv/11 must NOT reclassify to TV!
        assertSame(TmdbLookupResult.NoMatch, api.matchMulti("假面骑士555 剧场版", MOVIE, allowReclassify = true))

        // 2. TV-only source "假面骑士555 剧场 消失的天堂": single-type TV search must NOT even send stripped theatrical query!
        seenQueries.clear()
        assertSame(TmdbLookupResult.NoMatch, api.matchMedia(TV, "假面骑士555 剧场 消失的天堂"))
        assertEquals(listOf("/3/search/tv:假面骑士555 剧场 消失的天堂"), seenQueries)

        // 3. End-to-end WorkEnricher + LibraryGroupingEngine: TV source main series (49 eps) and theatrical item stay separate
        // (never folded into one TvSeriesGroup), and AUTO source movie stays MOVIE (never reclassified to tv/11).
        val tvSource = MediaSourceEntity("account", "src:tv", "root1", "电视剧", "电视剧",
            modeHint = SourceModeHint.TV, enabled = true, onlineMetadataEnabled = true, configVersion = 1L)
        val autoSource = MediaSourceEntity("account", "src:auto", "root2", "影视", "影视",
            modeHint = SourceModeHint.AUTO, enabled = true, onlineMetadataEnabled = true, configVersion = 1L)
        val mainTv = workRow("w:main", "src:tv", TV, "假面骑士555", recognitionName = "假面骑士555")
        val tvTheatrical = workRow("w:tv_mv", "src:tv", TV, "假面骑士555 剧场 消失的天堂.mkv", recognitionName = "假面骑士555 剧场 消失的天堂")
        val autoTheatrical = workRow("w:auto_mv", "src:auto", MOVIE, "假面骑士555 剧场版.mkv", recognitionName = "假面骑士555 剧场版")
        val store = WorkMemoryStore(listOf(tvSource, autoSource), listOf(mainTv, tvTheatrical, autoTheatrical))
        val enricher = WorkEnricher(store, api) { 20_000L }

        enricher.enrichSource(session, tvSource, TV)
        enricher.enrichSource(session, autoSource, MOVIE)

        assertEquals("11", store["w:main"].tmdbId)
        assertFalse("TV theatrical work must not match main TV series 11", store["w:tv_mv"].tmdbMatched)
        assertNull(store["w:tv_mv"].tmdbId)
        assertEquals(MOVIE, store["w:auto_mv"].mediaType)
        assertFalse("AUTO theatrical movie must not reclassify to TV 11", store["w:auto_mv"].tmdbMatched)

        val tvShelf = LibraryGroupingEngine.buildDisplayShelf(
            activeWorks = listOf(store["w:main"], store["w:tv_mv"]),
            mediaType = TV,
            keyword = "",
            filter = LibraryFilterState(),
            onlineAllowedSourceKeys = setOf("src:tv")
        )
        assertTrue(tvShelf.cards.none { it is LibraryDisplayCard.TvSeriesGroup })
        assertEquals(2, tvShelf.cards.size)
    }

    @Test fun reviewP1LaterSeason404EnforcesCredibilityAcrossSubsequentQueries() = runTest {
        // Repro: "毛骗 Maopian (2015) 第3季"
        // Query "毛骗" hits exact tv/90 -> /season/3 returns 404.
        // Next query "Maopian" returns unrelated tv/91 ("另一个系列", 2021, /season/3 -> 200).
        // Both matchMedia & matchMulti MUST reject tv/91 without even probing tv/91/season/3!
        for (tv91Date in listOf("2021-01-01", "")) {
            val probedIds = mutableListOf<String>()
            val api = client { req ->
                when (req.url.encodedPath) {
                    "/3/search/tv", "/3/search/multi" -> when (req.url.queryParameter("query")) {
                        "毛骗" -> TmdbResponse(
                            200,
                            """{"results":[{"media_type":"tv","id":90,"name":"毛骗","first_air_date":"2015-09-10","vote_count":80,"poster_path":"/a.jpg"}]}"""
                        )
                        "Maopian" -> TmdbResponse(
                            200,
                            """{"results":[{"media_type":"tv","id":91,"name":"另一个系列","first_air_date":"$tv91Date","vote_count":80,"poster_path":"/b.jpg"}]}"""
                        )
                        else -> empty
                    }
                    "/3/tv/90/season/3" -> {
                        probedIds.add("90")
                        TmdbResponse(404)
                    }
                    "/3/tv/91/season/3" -> {
                        probedIds.add("91")
                        TmdbResponse(200, """{"season_number":3,"poster_path":"/bad.jpg"}""")
                    }
                    else -> error("unexpected ${req.url.encodedPath}")
                }
            }
            assertSame(TmdbLookupResult.NoMatch, api.matchMedia(TV, "毛骗 Maopian (2015) 第3季"))
            assertEquals(listOf("90"), probedIds)
            probedIds.clear()
            assertSame(TmdbLookupResult.NoMatch, api.matchMulti("毛骗 Maopian (2015) 第3季", TV))
            assertEquals(listOf("90"), probedIds)
        }

        // Positive cross-script control: if "Maopian" returns tv/78013 whose Chinese name matches sibling query "毛骗"
        // (and 2010 has no year conflict), it IS credible and confirmed!
        val crossScriptApi = client { req ->
            when (req.url.encodedPath) {
                "/3/search/tv", "/3/search/multi" -> when (req.url.queryParameter("query")) {
                    "毛骗" -> TmdbResponse(
                        200,
                        """{"results":[{"media_type":"tv","id":90,"name":"毛骗","first_air_date":"2015-09-10","vote_count":80}]}"""
                    )
                    "Maopian" -> TmdbResponse(
                        200,
                        """{"results":[{"media_type":"tv","id":78013,"name":"毛骗","first_air_date":"2010-06-07","vote_count":100}]}"""
                    )
                    else -> empty
                }
                "/3/tv/90/season/3" -> TmdbResponse(404)
                "/3/tv/78013/season/3" -> TmdbResponse(200, """{"season_number":3,"air_date":"2015-09-10"}""")
                else -> error("unexpected ${req.url.encodedPath}")
            }
        }
        assertEquals("78013", (crossScriptApi.matchMedia(TV, "毛骗 Maopian (2015) 第3季") as TmdbLookupResult.Matched).match.tmdbId)
        assertEquals("78013", (crossScriptApi.matchMulti("毛骗 Maopian (2015) 第3季", TV) as TmdbLookupResult.Matched).match.tmdbId)
    }

    @Test fun reviewP2UnifiedCrossQueryRankingPreventsLastQueryOverridePrematurePrefixAndWeakMovieFallback() = runTest {
        // Case 3A: Earlier 2003 translated hit (21) must NOT be overridden by final 2018 year-conflicting prefix hit (22).
        val case3aApi = client { req ->
            val q = req.url.queryParameter("query")!!
            val y = req.url.queryParameter("year")
            when {
                q == "假面骑士555 剧场 消失的天堂" && (y == "2003" || req.url.encodedPath == "/3/search/multi") ->
                    TmdbResponse(
                        200,
                        """{"results":[{"media_type":"movie","id":21,"title":"Kamen Rider 555: Paradise Lost","release_date":"2003-08-16","vote_count":80,"poster_path":"/p21.jpg"}]}"""
                    )
                q == "假面骑士555 消失的天堂" && y == null ->
                    TmdbResponse(
                        200,
                        """{"results":[{"media_type":"movie","id":22,"title":"假面骑士555","release_date":"2018-01-01","vote_count":80,"poster_path":"/p22.jpg"}]}"""
                    )
                else -> empty
            }
        }
        assertEquals("21", (case3aApi.matchMedia(MOVIE, "假面骑士555 剧场 消失的天堂 (2003)") as TmdbLookupResult.Matched).match.tmdbId)
        assertEquals("21", (case3aApi.matchMulti("假面骑士555 剧场 消失的天堂 (2003)", MOVIE) as TmdbLookupResult.Matched).match.tmdbId)

        // Case 3B: Prefix-only hit with ratio >= 0.6 (31, missing subtitle "黎明") must NOT cut off theatrical fallback (32).
        val seen3b = mutableListOf<String>()
        val case3bApi = client { req ->
            val q = req.url.queryParameter("query")!!
            seen3b.add(q)
            when (q) {
                "名侦探柯南特别篇 剧场版 黎明" -> TmdbResponse(
                    200,
                    """{"results":[{"media_type":"movie","id":31,"title":"名侦探柯南特别篇","release_date":"2020-01-01","vote_count":80}]}"""
                )
                "名侦探柯南特别篇 黎明" -> TmdbResponse(
                    200,
                    """{"results":[{"media_type":"movie","id":32,"title":"名侦探柯南特别篇：黎明","release_date":"2020-01-01","vote_count":80}]}"""
                )
                else -> empty
            }
        }
        assertEquals("32", (case3bApi.matchMedia(MOVIE, "名侦探柯南特别篇 剧场版 黎明") as TmdbLookupResult.Matched).match.tmdbId)
        assertEquals(listOf("名侦探柯南特别篇 剧场版 黎明", "名侦探柯南特别篇 黎明"), seen3b)
        seen3b.clear()
        assertEquals("32", (case3bApi.matchMulti("名侦探柯南特别篇 剧场版 黎明", MOVIE) as TmdbLookupResult.Matched).match.tmdbId)
        assertEquals(listOf("名侦探柯南特别篇 剧场版 黎明", "名侦探柯南特别篇 黎明"), seen3b)

        // Case 3C: matchMulti with preferred MOVIE: after TV later-season 404, unrelated 1990 movie 92 on same page
        // must NOT short-circuit exact alias movie 93 on next query.
        val case3cApi = client { req ->
            when (req.url.encodedPath) {
                "/3/search/multi" -> when (req.url.queryParameter("query")) {
                    "毛骗" -> TmdbResponse(
                        200,
                        """{"results":[
                            {"media_type":"tv","id":90,"name":"毛骗","first_air_date":"2015-09-10","vote_count":100,"poster_path":"/tv.jpg"},
                            {"media_type":"movie","id":92,"title":"完全无关的老电影","release_date":"1990-01-01","vote_count":50}
                        ]}"""
                    )
                    "Maopian" -> TmdbResponse(
                        200,
                        """{"results":[{"media_type":"movie","id":93,"title":"Maopian","release_date":"2015-09-10","vote_count":80}]}"""
                    )
                    else -> empty
                }
                "/3/tv/90/season/3" -> TmdbResponse(404)
                else -> error("unexpected ${req.url.encodedPath}")
            }
        }
        val m3c = (case3cApi.matchMulti("毛骗 Maopian (2015) 第3季", MOVIE, allowReclassify = true) as TmdbLookupResult.Matched).match
        assertEquals(MOVIE, m3c.mediaType)
        assertEquals("93", m3c.tmdbId)
    }

    @Test fun theatricalColonPrefixIsSkippedSoNeitherTvNorAutoFallsBackToMainSeries() = runTest {
        // Theatrical title with substantive subtitle after ':'/'：' skips prefix-only colon truncation.
        assertEquals(
            listOf(
                TmdbQuery("小林家的龙丫头：怕寂寞的龙 剧场版"),
                TmdbQuery("小林家的龙丫头 怕寂寞的龙", theatricalFallback = true)
            ),
            TmdbNameParser.searchCandidates("小林家的龙丫头：怕寂寞的龙 剧场版")
        )
        // Normal colon titles and non-theatrical "午夜剧场" keep standard colon prefix fallback.
        assertEquals(
            listOf(TmdbQuery("午夜剧场：神秘事件"), TmdbQuery("午夜剧场")),
            TmdbNameParser.searchCandidates("午夜剧场：神秘事件")
        )
        assertEquals(
            listOf(TmdbQuery("风起：海上"), TmdbQuery("风起")),
            TmdbNameParser.searchCandidates("风起：海上")
        )

        val seen = mutableListOf<String>()
        val api = client { req ->
            val q = req.url.queryParameter("query")!!
            seen.add("${req.url.encodedPath}:$q")
            when {
                req.url.encodedPath == "/3/search/movie" && q == "小林家的龙丫头 怕寂寞的龙" -> TmdbResponse(
                    200,
                    """{"results":[{"id":1359607,"title":"小林家的龙女仆：怕寂寞的龙","release_date":"2025-06-27","vote_count":90,"poster_path":"/movie.jpg"}]}"""
                )
                q == "小林家的龙丫头" || q == "小林家的龙女仆" -> TmdbResponse(
                    200,
                    """{"results":[{"media_type":"tv","id":69291,"name":"小林家的龙女仆","first_air_date":"2017-01-12","vote_count":1200,"poster_path":"/tv.jpg"}]}"""
                )
                else -> empty
            }
        }

        // TV single-type search never falls back to "小林家的龙丫头" -> never hits tv/69291!
        assertSame(TmdbLookupResult.NoMatch, api.matchMedia(TV, "小林家的龙丫头：怕寂寞的龙 剧场版"))
        assertEquals(listOf("/3/search/tv:小林家的龙丫头：怕寂寞的龙 剧场版"), seen)

        // AUTO multi-search even with "小林家的龙女仆：怕寂寞的龙 剧场版" never falls back to "小林家的龙女仆" TV series!
        seen.clear()
        assertSame(TmdbLookupResult.NoMatch, api.matchMulti("小林家的龙女仆：怕寂寞的龙 剧场版", MOVIE, allowReclassify = true))
        assertFalse(seen.any { it.endsWith(":小林家的龙女仆") })

        // After manual move to MOVIE, movie search hits movie/1359607 via theatricalFallback!
        val movieMatch = (api.matchMedia(MOVIE, "小林家的龙丫头：怕寂寞的龙 剧场版") as TmdbLookupResult.Matched).match
        assertEquals("1359607", movieMatch.tmdbId)
        assertEquals("2025", movieMatch.year)
        assertTrue(movieMatch.posterUrl!!.endsWith("/movie.jpg"))
    }

    @Test fun incompleteMetadataCandidatesDeferWithoutFixedPenaltyAndProtectNewReleases() = runTest {
        // 1. Same-page competition: posterless/dateless/0-vote stub tv/333523 loses to credible complete tv/69291.
        val samePageStub = """{"results":[
            {"media_type":"tv","id":333523,"name":"小林家的龙女仆S","first_air_date":"","poster_path":null,"vote_count":0},
            {"media_type":"tv","id":69291,"name":"小林家的龙女仆","first_air_date":"2017-01-12","poster_path":"/ok.jpg","vote_count":1200}
        ]}"""
        val samePageApi = client { req ->
            when (req.url.encodedPath) {
                "/3/search/tv", "/3/search/multi" -> TmdbResponse(200, samePageStub)
                "/3/tv/69291/season/1" -> TmdbResponse(200, """{"season_number":1,"poster_path":"/s1.jpg"}""")
                else -> error("unexpected ${req.url.encodedPath}")
            }
        }
        assertEquals("69291", (samePageApi.matchMedia(TV, "小林家的龙女仆S") as TmdbLookupResult.Matched).match.tmdbId)
        assertEquals("69291", (samePageApi.matchMulti("小林家的龙女仆S", TV) as TmdbLookupResult.Matched).match.tmdbId)

        // 2. Cross-query competition: Query 1 returns ONLY incomplete exact stub -> defers to Query 2 complete match.
        val crossQueryApi = client { req ->
            when (req.url.encodedPath) {
                "/3/search/tv", "/3/search/multi" -> when (req.url.queryParameter("query")) {
                    "小林家的龙女仆S：副标" -> TmdbResponse(
                        200,
                        """{"results":[{"media_type":"tv","id":333523,"name":"小林家的龙女仆S：副标","first_air_date":"","poster_path":null,"vote_count":0}]}"""
                    )
                    "小林家的龙女仆S" -> TmdbResponse(
                        200,
                        """{"results":[{"media_type":"tv","id":69291,"name":"小林家的龙女仆","first_air_date":"2017-01-12","poster_path":"/ok.jpg","vote_count":1200}]}"""
                    )
                    else -> empty
                }
                "/3/tv/69291/season/1" -> TmdbResponse(200, """{"season_number":1,"poster_path":"/s1.jpg"}""")
                else -> error("unexpected ${req.url.encodedPath}")
            }
        }
        assertEquals("69291", (crossQueryApi.matchMedia(TV, "小林家的龙女仆S：副标") as TmdbLookupResult.Matched).match.tmdbId)
        assertEquals("69291", (crossQueryApi.matchMulti("小林家的龙女仆S：副标", TV) as TmdbLookupResult.Matched).match.tmdbId)

        // 3. Upcoming / new release protection: incomplete exact match (900) beats unrelated complete movie (901),
        // and still matches when it is the only exact candidate across all queries.
        val upcomingApi = client { req ->
            when (req.url.encodedPath) {
                "/3/search/movie", "/3/search/multi" -> when (req.url.queryParameter("query")) {
                    "未上映新番：序章" -> TmdbResponse(
                        200,
                        """{"results":[
                            {"media_type":"movie","id":900,"title":"未上映新番：序章","release_date":"","poster_path":null,"vote_count":0},
                            {"media_type":"movie","id":901,"title":"完全无关的老电影","release_date":"2015-01-01","poster_path":"/other.jpg","vote_count":900}
                        ]}"""
                    )
                    else -> empty
                }
                else -> error("unexpected ${req.url.encodedPath}")
            }
        }
        assertEquals("900", (upcomingApi.matchMedia(MOVIE, "未上映新番：序章") as TmdbLookupResult.Matched).match.tmdbId)
        assertEquals("900", (upcomingApi.matchMulti("未上映新番：序章", MOVIE) as TmdbLookupResult.Matched).match.tmdbId)
    }

    @Test fun inferredSpecialReusesConsistentSiblingTmdbIdValidatesSeasonZeroAndHandlesErrors() = runTest {
        val tvSource = MediaSourceEntity("account", "src:tv", "root", "电视剧", "电视剧",
            modeHint = SourceModeHint.TV, enabled = true, onlineMetadataEnabled = true, configVersion = 1L)

        // 1. Sibling S01 & S02 match tv/69291 first; inferred special reuses 69291 via verifyTvSeasonMatch (0 search calls!)
        // and merges into "共 3 季 · 共 39 集" with Season 0 poster.
        val s1 = workRow("w:s1", "src:tv", TV, "01.mp4", recognitionName = "小林家的龙女仆 第1季",
            title = "小林家的龙女仆 第1季", parentPath = "/电视剧/小林家的龙女仆/S01", seasonNumber = 1, explicitSeasonNumber = 1, actualEpisodeCount = 13)
        val s2 = workRow("w:s2", "src:tv", TV, "01.mp4", recognitionName = "小林家的龙女仆 第2季",
            title = "小林家的龙女仆 第2季", parentPath = "/电视剧/小林家的龙女仆/S02", seasonNumber = 2, explicitSeasonNumber = 2, actualEpisodeCount = 13,
            tmdbId = "69291", tmdbMatched = true, tmdbStatus = TmdbMatchStatus.MATCHED, metaEnrichStatus = MetaEnrichStatus.COMPLETE, posterUrl = "https://image.tmdb.org/t/p/w500/s2.jpg")
        val mini = workRow("w:mini", "src:tv", TV, "01.mp4", recognitionName = "小林家的龙女仆 第0季",
            title = "小林家的龙女仆S:迷你龙小剧场", parentPath = "/电视剧/小林家的龙女仆/小林家的龙女仆S：迷你龙小剧场",
            seasonNumber = 0, explicitSeasonNumber = 0, actualEpisodeCount = 13)

        val paths = mutableListOf<String>()
        val api = client { req ->
            paths.add(req.url.encodedPath)
            when (req.url.encodedPath) {
                "/3/search/tv" -> TmdbResponse(
                    200,
                    """{"results":[{"id":69291,"name":"小林家的龙女仆","first_air_date":"2017-01-12","vote_count":1200,"poster_path":"/series.jpg","genre_ids":[16,35],"origin_country":["JP"]}]}"""
                )
                "/3/tv/69291" -> TmdbResponse(
                    200,
                    """{"id":69291,"name":"小林家的龙女仆","first_air_date":"2017-01-12","vote_average":8.2,"poster_path":"/series.jpg","genres":[{"id":16,"name":"动画"}],"origin_country":["JP"]}"""
                )
                "/3/tv/69291/season/1" -> TmdbResponse(200, """{"season_number":1,"poster_path":"/s1.jpg"}""")
                "/3/tv/69291/season/0" -> TmdbResponse(200, """{"season_number":0,"poster_path":"/s0.jpg","overview":"迷你龙特别篇"}""")
                else -> error("unexpected ${req.url.encodedPath}")
            }
        }
        val store = WorkMemoryStore(listOf(tvSource), listOf(mini, s1, s2))
        val summary = WorkEnricher(store, api) { 10_000L }.enrichSource(session, tvSource, TV)
        assertEquals(2, summary.matched)
        assertEquals("69291", store["w:s1"].tmdbId)
        assertEquals("69291", store["w:mini"].tmdbId)
        assertEquals(0, store["w:mini"].seasonNumber)
        assertTrue(store["w:mini"].posterUrl!!.endsWith("/s0.jpg"))
        assertEquals("小林家的龙女仆S:迷你龙小剧场", store["w:mini"].title)
        // Only 1 /search/tv call (for S01); inferred special reused sibling 69291 via /tv/69291 + /season/0!
        assertEquals(1, paths.count { it == "/3/search/tv" })
        assertTrue("/3/tv/69291/season/0" in paths)

        val shelf = LibraryGroupingEngine.buildDisplayShelf(
            activeWorks = listOf(store["w:s1"], store["w:s2"], store["w:mini"]),
            mediaType = TV,
            keyword = "",
            filter = LibraryFilterState(),
            onlineAllowedSourceKeys = setOf("src:tv")
        )
        val group = shelf.cards.filterIsInstance<LibraryDisplayCard.TvSeriesGroup>().single()
        assertEquals(3, group.distinctSeasonCount)
        assertEquals("共 3 季", group.cardBadgeText)
        assertEquals(39, group.displayEpisodeCount)
        assertEquals(listOf("第 1 季", "第 2 季", "特别篇"), group.seasons.map { it.label })

        // 2. Season 0 missing poster falls back to series poster; 404 or mismatched season_number keeps special independent;
        // 503 and 429 return TransientError without writing NoMatch.
        val fallbackPosterApi = client { req ->
            when (req.url.encodedPath) {
                "/3/tv/69291" -> TmdbResponse(200, """{"id":69291,"name":"小林家的龙女仆","poster_path":"/series.jpg"}""")
                "/3/tv/69291/season/0" -> TmdbResponse(200, """{"season_number":0}""")
                else -> error("unexpected ${req.url.encodedPath}")
            }
        }
        val fb = (fallbackPosterApi.verifyTvSeasonMatch("69291", 0) as TmdbLookupResult.Matched).match
        assertTrue(fb.posterUrl!!.endsWith("/series.jpg"))

        for (badSeason in listOf(TmdbResponse(404), TmdbResponse(200, """{"season_number":1,"poster_path":"/wrong.jpg"}"""))) {
            val badApi = client { req ->
                when (req.url.encodedPath) {
                    "/3/tv/69291" -> TmdbResponse(200, """{"id":69291,"name":"小林家的龙女仆","poster_path":"/series.jpg"}""")
                    "/3/tv/69291/season/0" -> badSeason
                    else -> error("unexpected ${req.url.encodedPath}")
                }
            }
            assertSame(TmdbLookupResult.NoMatch, badApi.verifyTvSeasonMatch("69291", 0))
        }

        for (errCode in listOf(503, 429)) {
            val errApi = TmdbClient(
                TmdbTokenSource { it("fixture") },
                TmdbTransport { req ->
                    when (req.url.encodedPath) {
                        "/3/tv/69291" -> TmdbResponse(200, """{"id":69291,"name":"小林家的龙女仆","poster_path":"/series.jpg"}""")
                        "/3/tv/69291/season/0" -> TmdbResponse(errCode, retryAfter = "1")
                        else -> error("unexpected ${req.url.encodedPath}")
                    }
                },
                clock = { testScheduler.currentTime },
                delayFn = { delay(it) }
            )
            assertSame(TmdbLookupResult.TransientError, errApi.verifyTvSeasonMatch("69291", 0))
        }

        // 3. Conflicting sibling TMDB IDs under the same parent folder prevent merging (NoMatch);
        // no sibling positive seasons falls back to matchMedia(TV, ..., requireSeasonValidation = true).
        val conflictStore = WorkMemoryStore(
            listOf(tvSource),
            listOf(
                s2,
                s2.copy(workId = "w:other", parentPath = "/电视剧/小林家的龙女仆/Other", tmdbId = "77777"),
                mini
            )
        )
        val conflictSummary = WorkEnricher(conflictStore, api) { 10_000L }.enrichSource(session, tvSource, TV)
        assertEquals(0, conflictSummary.matched)
        assertEquals(1, conflictSummary.noMatch)
        assertFalse(conflictStore["w:mini"].tmdbMatched)

        val noSiblingApi = client { req ->
            when (req.url.encodedPath) {
                "/3/search/tv" -> TmdbResponse(
                    200,
                    """{"results":[{"id":69291,"name":"小林家的龙女仆","first_air_date":"2017-01-12","vote_count":1200,"poster_path":"/series.jpg"}]}"""
                )
                "/3/tv/69291/season/0" -> TmdbResponse(404)
                else -> error("unexpected ${req.url.encodedPath}")
            }
        }
        val noSiblingStore = WorkMemoryStore(listOf(tvSource), listOf(mini))
        assertEquals(1, WorkEnricher(noSiblingStore, noSiblingApi) { 10_000L }.enrichSource(session, tvSource, TV).noMatch)
        assertFalse(noSiblingStore["w:mini"].tmdbMatched)
    }

    private fun workRow(
        workId: String,
        sourceKey: String,
        mediaType: String,
        rawName: String,
        recognitionName: String,
        title: String = recognitionName.ifBlank { rawName },
        parentPath: String = "/影视",
        tmdbId: String? = null,
        seasonNumber: Int = 1,
        explicitSeasonNumber: Int? = null,
        actualEpisodeCount: Int? = null,
        tmdbMatched: Boolean = false,
        tmdbStatus: String = TmdbMatchStatus.PENDING,
        metaEnrichStatus: String = MetaEnrichStatus.PENDING,
        posterUrl: String? = null,
        classificationSource: String = ClassificationSource.AUTO_RULE,
        userPinnedMediaType: String? = null,
        groupingLocked: Boolean = false
    ) = LibraryItemEntity(
        accountId = "account",
        mediaType = mediaType,
        dirFid = "root",
        fid = workId,
        title = title,
        rawName = rawName,
        folder = false,
        fileType = 1,
        sizeBytes = 1000L,
        updatedAt = 100L,
        actualEpisodeCount = actualEpisodeCount,
        syncBatchId = 1L,
        tmdbId = tmdbId,
        seasonNumber = seasonNumber,
        explicitSeasonNumber = explicitSeasonNumber,
        posterUrl = posterUrl,
        tmdbMatched = tmdbMatched,
        sourceNameHash = TmdbNameParser.sourceNameHash(recognitionName),
        workId = workId,
        sourceKey = sourceKey,
        primaryFolderFid = "root",
        parentPath = parentPath,
        recognitionName = recognitionName,
        tmdbStatus = tmdbStatus,
        metaEnrichStatus = metaEnrichStatus,
        classificationSource = classificationSource,
        userPinnedMediaType = userPinnedMediaType,
        groupingLocked = groupingLocked
    )

    private class FakePlaybackEngine : PlaybackEngine {
        override val status = MutableStateFlow(PlaybackStatus())
        var position = 0L
        var duration = 0L
        override fun currentPositionMs() = position
        override fun durationMs() = duration
        override fun isPlayWhenReady() = true
        override fun start(
            stream: Stream, requestedAt: Long, positionMs: Long, autoPlay: Boolean,
            operation: PlaybackOperationToken, refresher: MediaStreamRefresher,
            onRecovered: (List<Stream>, Int) -> Unit
        ) {
            position = positionMs
            status.value = PlaybackStatus(firstFrameMs = 1L)
        }
        override fun foreground() {}
        override fun background() {}
        override fun stop() {}
    }

    private inner class WorkMemoryStore(
        sources: List<MediaSourceEntity>,
        works: List<LibraryItemEntity>
    ) : WorkEnrichmentStore {
        private val sourceMap = sources.associateBy { it.sourceKey }.toMutableMap()
        private val workMap = works.associateBy { it.workId }.toMutableMap()

        operator fun get(workId: String) = workMap.getValue(workId)
        fun putWork(work: LibraryItemEntity) { workMap[work.workId] = work }

        override fun isCurrent(scope: SessionScope) = scope.matches(session)

        override suspend fun listActiveWorks(scope: SessionScope, mediaType: String) =
            workMap.values.filter { it.mediaType == mediaType && sourceMap[it.sourceKey]?.enabled == true }

        override suspend fun updateWorkTmdbResult(
            scope: SessionScope, workId: String, expectedConfigVersion: Long, expectedSourceNameHash: String,
            match: TmdbMatch?, checkedAt: Long, allowReclassify: Boolean
        ): Boolean {
            val row = workMap[workId] ?: return false
            val source = sourceMap[row.sourceKey] ?: return false
            if (!source.enabled || !source.onlineMetadataEnabled || source.configVersion != expectedConfigVersion ||
                row.sourceNameHash != expectedSourceNameHash
            ) return false
            if (match == null) {
                if (row.tmdbMatched) return false
                workMap[workId] = row.copy(tmdbMatched = false, tmdbCheckedAt = checkedAt, tmdbStatus = TmdbMatchStatus.NO_MATCH)
                return true
            }
            val reclassify = allowReclassify && MediaType.isValid(match.mediaType) && match.mediaType != row.mediaType &&
                row.userPinnedMediaType == null && !row.groupingLocked &&
                row.classificationSource != ClassificationSource.MANUAL &&
                source.modeHint == SourceModeHint.AUTO
            if (!reclassify && MediaType.isValid(match.mediaType) && match.mediaType != row.mediaType) return false
            val genres = TmdbCatalog.encodeGenreIds(match.genreIds)
            val regions = TmdbCatalog.encodeRegionCodes(match.regionCodes)
            val metaDone = genres.isNotEmpty() && regions.isNotEmpty()
            workMap[workId] = row.copy(
                mediaType = if (reclassify) match.mediaType else row.mediaType,
                classificationSource = if (reclassify) ClassificationSource.TMDB else row.classificationSource,
                tmdbId = match.tmdbId,
                seasonNumber = if ((if (reclassify) match.mediaType else row.mediaType) == TV)
                    (row.explicitSeasonNumber ?: match.seasonNumber).coerceAtLeast(0) else 1,
                posterUrl = match.posterUrl,
                year = match.year ?: row.year,
                rating = match.rating,
                overview = match.overview,
                tmdbMatched = true,
                tmdbCheckedAt = checkedAt,
                genreIds = genres,
                regionCodes = regions,
                tmdbStatus = if (match.posterUrl.isNullOrBlank()) TmdbMatchStatus.MATCHED_NO_POSTER else TmdbMatchStatus.MATCHED,
                metaEnrichStatus = if (metaDone) MetaEnrichStatus.COMPLETE else MetaEnrichStatus.PENDING,
                metaCheckedAt = if (metaDone) checkedAt else 0L
            )
            return true
        }

        override suspend fun updateWorkMetaBackfill(
            scope: SessionScope, workId: String, expectedConfigVersion: Long, expectedTmdbId: String,
            genreIds: List<Int>, regionCodes: List<String>, posterUrl: String?, year: String?, rating: String?,
            overview: String?, status: String, checkedAt: Long,
            seriesTitle: String?, seriesPosterUrl: String?
        ): Boolean {
            val row = workMap[workId] ?: return false
            val source = sourceMap[row.sourceKey] ?: return false
            if (!source.enabled || !source.onlineMetadataEnabled || source.configVersion != expectedConfigVersion ||
                !row.tmdbMatched || row.tmdbId != expectedTmdbId
            ) return false
            workMap[workId] = row.copy(
                genreIds = TmdbCatalog.encodeGenreIds(genreIds).ifEmpty { row.genreIds },
                regionCodes = TmdbCatalog.encodeRegionCodes(regionCodes).ifEmpty { row.regionCodes },
                posterUrl = row.posterUrl ?: posterUrl,
                year = row.year ?: year,
                rating = row.rating ?: rating,
                overview = row.overview ?: overview,
                metaEnrichStatus = status,
                metaCheckedAt = checkedAt
            )
            return true
        }
    }

    private fun row(fid: String, type: String = MOVIE) = LibraryItemEntity(
        "account", type, "dir", fid, fid, fid, folder = true, fileType = 0, sizeBytes = 0, updatedAt = 0,
        syncBatchId = 0, sourceNameHash = TmdbNameParser.sourceNameHash(fid)
    )

    private fun pageOf(fid: String, more: Boolean = false) = Page(listOf(Entry(fid, fid, true)), more)

    private class Listing(private val load: suspend (String, Int) -> Page) : Drive {
        override suspend fun list(folder: String, page: Int) = load(folder, page)
        override suspend fun begin() = error("unexpected login")
        override suspend fun poll(code: LoginChallenge) = error("unexpected poll")
        override suspend fun authorize(confirmed: Scan.Confirmed) = error("unexpected authorization")
        override suspend fun streams(entry: Entry) = error("unexpected playback")
        override fun close() {}
    }

    private inner class MemoryStore(vararg initial: LibraryItemEntity) : LibrarySyncStore {
        var prefs = AccountPrefEntity("account", tvDirFid = "dir", movieDirFid = "dir")
        var active = session
        var prunes = 0
        var metadataWrites = 0
        var beforePrune: suspend (Long) -> Unit = {}
        private val rows = MutableStateFlow(initial.toList())
        private val latest = mutableMapOf<Pair<String, String>, Long>()

        operator fun get(fid: String) = rows.value.single { it.fid == fid }
        fun contains(fid: String) = rows.value.any { it.fid == fid }
        fun put(row: LibraryItemEntity) {
            rows.value = rows.value.filterNot {
                it.dirFid == row.dirFid && it.mediaType == row.mediaType && it.fid == row.fid
            } + row
        }

        override fun isCurrent(scope: SessionScope) = scope.matches(active)
        override suspend fun loadPreferences(scope: SessionScope) = prefs
        override suspend fun saveDirectoryFid(scope: SessionScope, mediaType: String, dirFid: String): Boolean {
            if (!isCurrent(scope)) return false
            val old = if (mediaType == TV) prefs.tvDirFid else prefs.movieDirFid
            if (old != null && old != dirFid) {
                rows.value = rows.value.filterNot { it.dirFid == old && it.mediaType == mediaType }
                latest.remove(mediaType to old)
            }
            prefs = if (mediaType == TV) prefs.copy(tvDirFid = dirFid) else prefs.copy(movieDirFid = dirFid)
            return true
        }

        override fun observeLibrary(scope: SessionScope, mediaType: String, dirFid: String) = rows.map { list ->
            list.filter { isCurrent(scope) && it.mediaType == mediaType && it.dirFid == dirFid }
        }

        override suspend fun listLibrary(scope: SessionScope, mediaType: String, dirFid: String) =
            observeLibrary(scope, mediaType, dirFid).first()

        override suspend fun beginSyncBatch(scope: SessionScope, mediaType: String, dirFid: String, nowMs: Long): Long? {
            if (!isCurrent(scope)) return null
            val key = mediaType to dirFid
            val batch = (latest[key] ?: 0L) + 1L
            latest[key] = batch
            return batch
        }

        override suspend fun upsertLibraryItems(
            scope: SessionScope, mediaType: String, dirFid: String, syncBatchId: Long, items: List<LibraryItemEntity>
        ): Boolean {
            if (!isCurrent(scope) || latest[mediaType to dirFid] != syncBatchId) return false
            items.forEach { put(it.copy(accountId = prefs.accountId, syncBatchId = syncBatchId)) }
            return true
        }

        override suspend fun completeSyncBatchAndPrune(
            scope: SessionScope, mediaType: String, dirFid: String, syncBatchId: Long, completeReachEnd: Boolean, nowMs: Long
        ): Boolean {
            beforePrune(syncBatchId)
            if (!completeReachEnd || !isCurrent(scope) || latest[mediaType to dirFid] != syncBatchId) return false
            rows.value = rows.value.filterNot {
                it.mediaType == mediaType && it.dirFid == dirFid && it.syncBatchId != syncBatchId
            }
            prunes++
            return true
        }

        override suspend fun updateTmdbMetadata(scope: SessionScope, item: LibraryItemEntity): Boolean {
            if (!isCurrent(scope) || !contains(item.fid)) return false
            metadataWrites++
            put(item)
            return true
        }
    }
}
