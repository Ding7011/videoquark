package com.quarkmedia.player

import com.quarkmedia.player.data.LibrarySyncManager
import com.quarkmedia.player.data.LibrarySyncStore
import com.quarkmedia.player.data.SyncOutcome
import com.quarkmedia.player.data.local.AccountPrefEntity
import com.quarkmedia.player.data.local.LibraryItemEntity
import com.quarkmedia.player.data.local.MediaType.MOVIE
import com.quarkmedia.player.data.local.MediaType.TV
import com.quarkmedia.player.data.local.SessionScope
import com.quarkmedia.player.data.tmdb.*
import com.quarkmedia.player.domain.*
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
        listOf("03" to 3, "两" to 2, "三十二" to 32, "0" to 1, "特别" to 1).forEach { (text, value) ->
            assertEquals(value, TmdbNameParser.parseLibraryTitle("剧第${text}季").seasonNumber)
        }
        assertEquals(1, TmdbNameParser.parseLibraryTitle("电影.mp4").seasonNumber)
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
        for (type in listOf(MOVIE, TV)) {
            val queries = mutableListOf<String>()
            val client = client {
                val url = it.url
                assertEquals("api.tmdb.org", url.host)
                assertTrue(url.isHttps)
                assertEquals("zh-CN", url.queryParameter("language"))
                if (url.encodedPath == "/3/tv/42/season/2") {
                    TmdbResponse(200, """{"poster_path":"/two.jpg","overview":"第二季"}""")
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
            val raw = if (type == TV) "北风.2020第二季" else "北风.2020.mkv"
            val match = (client.matchMedia(type, raw) as TmdbLookupResult.Matched).match
            assertEquals(listOf("北风 2020", "北风"), queries)
            assertEquals("42", match.tmdbId)
            assertEquals("8.2", match.rating)
            assertEquals("2020", match.year)
            assertEquals(if (type == TV) "第二季" else "原简介", match.overview)
            assertTrue(match.posterUrl!!.endsWith(if (type == TV) "/two.jpg" else "/show.jpg"))
        }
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
