package com.quarkmedia.player

import com.quarkmedia.player.data.local.*
import com.quarkmedia.player.data.local.MediaType.MOVIE
import com.quarkmedia.player.data.local.MediaType.TV
import com.quarkmedia.player.data.tmdb.TmdbNameParser
import com.quarkmedia.player.domain.*
import org.junit.Assert.*
import org.junit.Test

class LibraryGroupingTest {
    private fun work(
        workId: String,
        title: String,
        mediaType: String = TV,
        sourceKey: String = "src:online",
        tmdbId: String? = null,
        seasonNumber: Int = 1,
        posterUrl: String? = null,
        year: String? = null,
        rating: String? = null,
        actualEpisodeCount: Int? = null,
        updatedAt: Long = 100L,
        parentPath: String = "/media/$title",
        genreIds: String = "",
        regionCodes: String = ""
    ) = LibraryItemEntity(
        accountId = "acc",
        mediaType = mediaType,
        dirFid = "root",
        fid = "fid_$workId",
        title = title,
        rawName = "$title.mkv",
        folder = false,
        fileType = 1,
        sizeBytes = 1000L,
        updatedAt = updatedAt,
        actualEpisodeCount = actualEpisodeCount,
        syncBatchId = 1L,
        tmdbId = tmdbId,
        seasonNumber = seasonNumber,
        posterUrl = posterUrl,
        year = year,
        rating = rating,
        tmdbMatched = !tmdbId.isNullOrBlank(),
        workId = workId,
        sourceKey = sourceKey,
        parentPath = parentPath,
        genreIds = genreIds,
        regionCodes = regionCodes
    )

    private fun ep(fid: String, number: Int) = EpisodeItem(
        entry = Entry(fid, "Show.E%02d.mkv".format(number), false),
        season = null,
        episode = number,
        displayLabel = "第${number}集",
        shortName = "E%02d".format(number)
    )

    @Test fun explicitSeasonZeroPositiveAndUnknownAreDistinguishedEndToEnd() {
        val s00 = TmdbNameParser.parseLibraryTitle("Kino S00")
        assertEquals(0, s00.seasonNumber)
        assertEquals(0, s00.explicitSeasonNumber)

        val cjk0 = TmdbNameParser.parseLibraryTitle("Kino 第0季")
        assertEquals(0, cjk0.seasonNumber)
        assertEquals(0, cjk0.explicitSeasonNumber)

        val cjkZero = TmdbNameParser.parseLibraryTitle("Kino 第零季")
        assertEquals(0, cjkZero.seasonNumber)
        assertEquals(0, cjkZero.explicitSeasonNumber)

        val s02 = TmdbNameParser.parseLibraryTitle("Kino S02")
        assertEquals(2, s02.seasonNumber)
        assertEquals(2, s02.explicitSeasonNumber)

        val unknown = TmdbNameParser.parseLibraryTitle("Kino")
        assertEquals(1, unknown.seasonNumber)
        assertNull(unknown.explicitSeasonNumber)

        // WorkAggregator keeps explicit Season 0 for both S00E01 and 第0季.E01.
        val source = MediaSourceEntity("acc", "src:1", "root", "剧集", "剧集")
        val folder = ScannedFolderEntity("acc", "src:1", "dir", "root", "Kino", "/剧集/Kino", 1, 0, 1, 1, FolderScanStatus.COMPLETE)
        val files = listOf(
            MediaFileEntity("acc", "f0", "src:1", "dir", "Kino.S00E01.mkv", 100, 10, 1),
            MediaFileEntity("acc", "f1", "src:1", "dir", "Kino.第0季.E02.mkv", 100, 20, 1),
            MediaFileEntity("acc", "f2", "src:1", "dir", "Kino.S01E01.mkv", 100, 30, 1)
        )
        val agg = WorkAggregator.aggregate(folder, listOf("剧集"), files, source)
        val s0Work = agg.works.single { it.seasonNumber == 0 }
        val s1Work = agg.works.single { it.seasonNumber == 1 }
        assertEquals(0, TmdbNameParser.parseLibraryTitle(s0Work.recognitionName).seasonNumber)
        assertEquals(0, TmdbNameParser.parseLibraryTitle(s0Work.recognitionName).explicitSeasonNumber)
        assertEquals(1, TmdbNameParser.parseLibraryTitle(s1Work.recognitionName).seasonNumber)
    }

    @Test fun tvGroupingDeduplicatesDuplicateSeasonsPutsSeasonZeroLastAndRespectsGroupHidden() {
        val s1a = work("w1a", "鬼灭之刃 第1季", tmdbId = "85937", seasonNumber = 1, actualEpisodeCount = 12, updatedAt = 100, parentPath = "/追番/1080p")
        val s1b = work("w1b", "鬼灭之刃 第1季", tmdbId = "85937", seasonNumber = 1, actualEpisodeCount = 12, updatedAt = 150, parentPath = "/追番/4K")
        val s2 = work("w2", "鬼灭之刃 游郭篇 第2季", tmdbId = "85937", seasonNumber = 2, actualEpisodeCount = 11, updatedAt = 300)
        val s0 = work("w0", "鬼灭之刃 特别篇", tmdbId = "85937", seasonNumber = 0, actualEpisodeCount = 2, updatedAt = 200)
        val hidden = work("w3", "鬼灭之刃 锻刀村篇 第3季", tmdbId = "85937", seasonNumber = 3, actualEpisodeCount = 11, updatedAt = 400)
        val unmatched1 = work("u1", "同名称 第1季", tmdbId = null, seasonNumber = 1, updatedAt = 50)
        val unmatched2 = work("u2", "同名称 第2季", tmdbId = null, seasonNumber = 2, updatedAt = 60)

        val hints = mapOf(
            "w1a" to WorkGroupingHints(seriesTitle = "鬼灭之刃", seriesPosterUrl = "https://image.tmdb.org/t/p/w500/series.jpg"),
            "w3" to WorkGroupingHints(groupHidden = true)
        )
        val res = LibraryGroupingEngine.buildDisplayShelf(
            activeWorks = listOf(s1a, s1b, s2, s0, hidden, unmatched1, unmatched2),
            mediaType = TV,
            keyword = "",
            filter = LibraryFilterState(sortBy = LibrarySort.UPDATED),
            onlineAllowedSourceKeys = setOf("src:online"),
            hintsByWorkId = hints
        )

        // Unmatched stay independent in v1; hidden stays independent; rest fold into one TvSeriesGroup.
        val group = res.cards.filterIsInstance<LibraryDisplayCard.TvSeriesGroup>().single()
        assertEquals("series:tv:tmdb:85937", group.cardKey)
        assertEquals("鬼灭之刃", group.title)
        assertEquals("https://image.tmdb.org/t/p/w500/series.jpg", group.posterUrl)
        // S1(1080p) + S1(4K) + S2 + S0 => 3 distinct seasons (1, 2, 0), NOT 4!
        assertEquals(3, group.distinctSeasonCount)
        // Duplicate S1 prevents unsafe episode summation.
        assertNull(group.displayEpisodeCount)
        // Canonical order: S1(1), S1(2), S2, S0 (Specials last!).
        assertEquals(listOf(1, 1, 2, 0), group.seasons.map { it.seasonNumber })
        assertEquals(listOf("第 1 季 (1)", "第 1 季 (2)", "第 2 季", "特别篇"), group.seasons.map { it.label })
        assertEquals("1080p", group.seasons[0].subLabel)
        assertEquals("4K", group.seasons[1].subLabel)
        // Hidden season and unmatched works remain separate SingleWork cards.
        val singles = res.cards.filterIsInstance<LibraryDisplayCard.SingleWork>().map { it.work.workId }.toSet()
        assertEquals(setOf("w3", "u1", "u2"), singles)
    }

    @Test fun movieCollectionRequiresTwoDistinctMoviesAndRespectsOverridesAndPrivacy() {
        val hp1a = work("hp1a", "哈利波特1 1080p", MOVIE, sourceKey = "src:online", tmdbId = "671", posterUrl = "https://image.tmdb.org/t/p/w500/hp1.jpg", year = "2001", updatedAt = 100)
        val hp1b = work("hp1b", "哈利波特1 4K", MOVIE, sourceKey = "src:offline", tmdbId = "671", posterUrl = "https://image.tmdb.org/t/p/w500/hp1_off.jpg", year = "2001", updatedAt = 120)
        val hp2 = work("hp2", "哈利波特2", MOVIE, sourceKey = "src:offline", tmdbId = "672", posterUrl = "https://image.tmdb.org/t/p/w500/hp2_off.jpg", year = "2002", updatedAt = 200)
        val collections = mapOf(
            "tmdb:1241" to CollectionRecord("tmdb:1241", CollectionSourceType.TMDB, "哈利·波特（系列）", posterUrl = "https://image.tmdb.org/t/p/w500/col.jpg")
        )
        val hints = mapOf(
            "hp1a" to WorkGroupingHints(tmdbCollectionId = "tmdb:1241"),
            "hp1b" to WorkGroupingHints(tmdbCollectionId = "tmdb:1241"),
            "hp2" to WorkGroupingHints(tmdbCollectionId = "tmdb:1241")
        )

        // Two folders of the SAME movie (hp1a + hp1b, both tmdbId=671) count as 1 movie -> MUST NOT fold!
        val duplicateOnly = LibraryGroupingEngine.buildDisplayShelf(
            activeWorks = listOf(hp1a, hp1b),
            mediaType = MOVIE,
            keyword = "",
            filter = LibraryFilterState(),
            onlineAllowedSourceKeys = setOf("src:online"),
            hintsByWorkId = hints,
            collectionsById = collections
        )
        assertTrue(duplicateOnly.cards.all { it is LibraryDisplayCard.SingleWork })
        assertEquals(2, duplicateOnly.cards.size)

        // Adding hp2 (tmdbId=672) makes 2 distinct movies -> folds!
        val folded = LibraryGroupingEngine.buildDisplayShelf(
            activeWorks = listOf(hp1a, hp1b, hp2),
            mediaType = MOVIE,
            keyword = "",
            filter = LibraryFilterState(),
            onlineAllowedSourceKeys = setOf("src:online"),
            hintsByWorkId = hints,
            collectionsById = collections
        )
        val colCard = folded.cards.filterIsInstance<LibraryDisplayCard.MovieCollectionGroup>().single()
        assertEquals(2, colCard.distinctMovieCount)
        assertEquals(3, colCard.movies.size)
        // Per-member online allowlist: hp1a is allowed, hp2 (src:offline) MUST get null in collage!
        assertEquals(listOf("https://image.tmdb.org/t/p/w500/hp1.jpg", null), colCard.collagePosterUrls)

        // All-offline sources MUST NOT load remote collection poster.
        val allOffline = LibraryGroupingEngine.buildDisplayShelf(
            activeWorks = listOf(hp1a, hp2),
            mediaType = MOVIE,
            keyword = "",
            filter = LibraryFilterState(),
            onlineAllowedSourceKeys = emptySet(),
            hintsByWorkId = hints,
            collectionsById = collections
        )
        val offCol = allOffline.cards.filterIsInstance<LibraryDisplayCard.MovieCollectionGroup>().single()
        assertFalse(offCol.allowRemoteCollectionPoster)
        assertNull(offCol.posterUrl)
        assertEquals(listOf(null, null), offCol.collagePosterUrls)

        // Manual EXCLUDE removes hp2 -> remaining distinct count drops to 1 -> auto-unfolds!
        val excluded = LibraryGroupingEngine.buildDisplayShelf(
            activeWorks = listOf(hp1a, hp2),
            mediaType = MOVIE,
            keyword = "",
            filter = LibraryFilterState(),
            onlineAllowedSourceKeys = setOf("src:online"),
            hintsByWorkId = hints + ("hp2" to WorkGroupingHints(tmdbCollectionId = "tmdb:1241", collectionOverride = CollectionOverrideMode.EXCLUDE)),
            collectionsById = collections
        )
        assertTrue(excluded.cards.all { it is LibraryDisplayCard.SingleWork })
    }

    @Test fun filtersMustBeSatisfiedBySameMemberAndUnfoldIntoIndividualCards() {
        val m2020SrcA = work("m1", "系列1", MOVIE, sourceKey = "src:A", tmdbId = "10", year = "2020")
        val m2024SrcB = work("m2", "系列2", MOVIE, sourceKey = "src:B", tmdbId = "11", year = "2024")
        val collections = mapOf("tmdb:99" to CollectionRecord("tmdb:99", CollectionSourceType.TMDB, "测试合集"))
        val hints = mapOf(
            "m1" to WorkGroupingHints(tmdbCollectionId = "tmdb:99"),
            "m2" to WorkGroupingHints(tmdbCollectionId = "tmdb:99")
        )

        // Selecting Source A AND year 2024 MUST return 0 (never cross-member union!).
        val crossFilter = LibraryGroupingEngine.buildDisplayShelf(
            activeWorks = listOf(m2020SrcA, m2024SrcB),
            mediaType = MOVIE,
            keyword = "",
            filter = LibraryFilterState(selectedSourceKey = "src:A", selectedYear = YearFilter.Exact(2024)),
            onlineAllowedSourceKeys = setOf("src:A", "src:B"),
            hintsByWorkId = hints,
            collectionsById = collections
        )
        assertTrue(crossFilter.cards.isEmpty())

        // Searching by collection name returns matchedCollections separately without duplicating movie cards.
        val searchCol = LibraryGroupingEngine.buildDisplayShelf(
            activeWorks = listOf(m2020SrcA, m2024SrcB),
            mediaType = MOVIE,
            keyword = "测试合集",
            filter = LibraryFilterState(),
            onlineAllowedSourceKeys = setOf("src:A", "src:B"),
            hintsByWorkId = hints,
            collectionsById = collections
        )
        assertTrue(searchCol.cards.isEmpty())
        assertEquals(listOf("collection:tmdb:99"), searchCol.matchedCollections.map { it.cardKey })
    }

    @Test fun continuationHandlesMidSeasonGapNextSeasonResumeAndMissingNextSeason() {
        val s1 = work("s1", "剧 第1季", tmdbId = "500", seasonNumber = 1)
        val s2 = work("s2", "剧 第2季", tmdbId = "500", seasonNumber = 2)
        val s4 = work("s4", "剧 第4季", tmdbId = "500", seasonNumber = 4)
        val s0 = work("s0", "剧 特别篇", tmdbId = "500", seasonNumber = 0)
        val slots = LibraryGroupingEngine.buildTvSeasonSlots(listOf(s0, s4, s2, s1))
        val episodes = mapOf(
            "s1" to listOf(ep("s1e3", 3), ep("s1e5", 5)), // missing E4
            "s2" to listOf(ep("s2e1", 1), ep("s2e2", 2)),
            "s4" to listOf(ep("s4e1", 1)),
            "s0" to listOf(ep("s0e1", 1))
        )

        // 1. No progress -> starts S1 E3 (positive season >= 1 before S0!).
        val fresh = LibraryGroupingEngine.recommendTvContinuation(slots, null, emptyMap(), episodes)!!
        assertEquals("s1", fresh.seasonWorkId)
        assertEquals(TvContinuationReason.START_DEFAULT, fresh.reason)

        // 2. Completed S1 E3 with only E5 present -> recommends E5 with missing-gap reason (no false finale).
        val p1e3 = WatchProgressEntity("acc", TV, "fid_s1", "s1e3", 1000, 1000, completed = true, lastWatchedAt = 10)
        val gap = LibraryGroupingEngine.recommendTvContinuation(slots, null, mapOf("s1" to p1e3), episodes)!!
        assertEquals("s1", gap.seasonWorkId)
        assertEquals("s1e5", gap.fileFid)
        assertEquals(TvContinuationReason.NEXT_AVAILABLE_WITH_GAP, gap.reason)

        // 3. Completed S1 last episode (E5) while S2 already has in-progress E2 -> resumes S2 E2!
        val p1e5 = WatchProgressEntity("acc", TV, "fid_s1", "s1e5", 1000, 1000, completed = true, lastWatchedAt = 20)
        val p2e2 = WatchProgressEntity("acc", TV, "fid_s2", "s2e2", 500, 1000, completed = false, lastWatchedAt = 15)
        val nextResume = LibraryGroupingEngine.recommendTvContinuation(slots, null, mapOf("s1" to p1e5, "s2" to p2e2), episodes)!!
        assertEquals("s2", nextResume.seasonWorkId)
        assertEquals("s2e2", nextResume.fileFid)
        assertEquals(TvContinuationReason.NEXT_SEASON_RESUME, nextResume.reason)

        // 4. Completed S2 last episode when S3 is missing (only S4 exists) -> MUST NOT skip to S4!
        val p2e2Done = WatchProgressEntity("acc", TV, "fid_s2", "s2e2", 1000, 1000, completed = true, lastWatchedAt = 30)
        val noSkip = LibraryGroupingEngine.recommendTvContinuation(slots, null, mapOf("s2" to p2e2Done), episodes)!!
        assertEquals("s2", noSkip.seasonWorkId)
        assertEquals(TvContinuationReason.SEASON_UP_TO_DATE, noSkip.reason)

        // 5. Explicit resumeFid from Home always overrides heuristics.
        val explicit = LibraryGroupingEngine.recommendTvContinuation(slots, "s0e1", mapOf("s2" to p2e2Done), episodes)!!
        assertEquals("s0", explicit.seasonWorkId)
        assertEquals("s0e1", explicit.fileFid)
        assertEquals(TvContinuationReason.EXPLICIT_RESUME, explicit.reason)
    }

    @Test fun batchProgressResolverIgnoresExtrasWhenCountingWatchedMovies() {
        val m1 = work("m1", "电影1", MOVIE, tmdbId = "101")
        val m2 = work("m2", "电影2", MOVIE, tmdbId = "102")
        val source = MediaSourceEntity("acc", "src:online", "root", "电影", "电影", enabled = true)
        val links = listOf(
            WorkFileEntity("acc", "m1", "m1_main", WorkFileRole.FEATURE),
            WorkFileEntity("acc", "m1", "m1_extra", WorkFileRole.EXTRA),
            WorkFileEntity("acc", "m2", "m2_main", WorkFileRole.FEATURE)
        )
        val records = listOf(
            WatchProgressEntity("acc", MOVIE, "fid_m1", "m1_extra", 100, 100, completed = true, lastWatchedAt = 10),
            WatchProgressEntity("acc", MOVIE, "fid_m2", "m2_main", 100, 100, completed = true, lastWatchedAt = 20)
        )
        val resolver = ProgressResolver("acc", listOf(m1, m2), links, listOf(source))
        val completed = resolver.resolveCompletedMainWorkIds(records, links, setOf("m1", "m2"))
        assertEquals(setOf("m2"), completed)
        assertEquals(1, LibraryGroupingEngine.countWatchedMoviesInCollection(listOf(m1, m2), completed))
    }

    @Test fun tvSeriesCardBadgeUsesSourceCountForSingleDistinctSeasonAndSeasonCountForMultiSeason() {
        // 1. Same source, two folders, both Season 1 ("棋士" case) -> "2 个片源", independent playlists, no double count.
        val sameSrcA = work("q1", "棋士", tmdbId = "250001", seasonNumber = 1, sourceKey = "src:tv", actualEpisodeCount = 22, parentPath = "/剧集/棋士-1080p")
        val sameSrcB = work("q2", "棋士", tmdbId = "250001", seasonNumber = 1, sourceKey = "src:tv", actualEpisodeCount = 22, parentPath = "/剧集/棋士-4K")
        val sameSrcGroup = LibraryGroupingEngine.buildDisplayShelf(
            activeWorks = listOf(sameSrcA, sameSrcB),
            mediaType = TV,
            keyword = "",
            filter = LibraryFilterState(),
            onlineAllowedSourceKeys = setOf("src:tv")
        ).cards.filterIsInstance<LibraryDisplayCard.TvSeriesGroup>().single()
        assertEquals(1, sameSrcGroup.distinctSeasonCount)
        assertEquals(2, sameSrcGroup.distinctWorkCount)
        assertEquals("2 个片源", sameSrcGroup.cardBadgeText)
        assertNull(sameSrcGroup.displayEpisodeCount)
        assertEquals(listOf("第 1 季 (1)", "第 1 季 (2)"), sameSrcGroup.seasons.map { it.label })
        assertEquals(listOf("棋士-1080p", "棋士-4K"), sameSrcGroup.seasons.map { it.subLabel })

        // 2. Different sources, both Season 1 -> "2 个片源".
        val diffSrcA = work("d1", "棋士", tmdbId = "250002", seasonNumber = 1, sourceKey = "src:A", actualEpisodeCount = 22, parentPath = "/盘A/棋士")
        val diffSrcB = work("d2", "棋士", tmdbId = "250002", seasonNumber = 1, sourceKey = "src:B", actualEpisodeCount = 22, parentPath = "/盘B/棋士")
        val diffSrcGroup = LibraryGroupingEngine.buildDisplayShelf(
            activeWorks = listOf(diffSrcA, diffSrcB),
            mediaType = TV,
            keyword = "",
            filter = LibraryFilterState(),
            onlineAllowedSourceKeys = setOf("src:A", "src:B")
        ).cards.filterIsInstance<LibraryDisplayCard.TvSeriesGroup>().single()
        assertEquals(1, diffSrcGroup.distinctSeasonCount)
        assertEquals(2, diffSrcGroup.distinctWorkCount)
        assertEquals("2 个片源", diffSrcGroup.cardBadgeText)

        // 3. Duplicate Season 1 + Season 2 -> "共 2 季" (distinctSeasonCount > 1).
        val dupPlusS2 = LibraryGroupingEngine.buildDisplayShelf(
            activeWorks = listOf(
                sameSrcA,
                sameSrcB,
                work("q3", "棋士 第2季", tmdbId = "250001", seasonNumber = 2, sourceKey = "src:tv", actualEpisodeCount = 12)
            ),
            mediaType = TV,
            keyword = "",
            filter = LibraryFilterState(),
            onlineAllowedSourceKeys = setOf("src:tv")
        ).cards.filterIsInstance<LibraryDisplayCard.TvSeriesGroup>().single()
        assertEquals(2, dupPlusS2.distinctSeasonCount)
        assertEquals(3, dupPlusS2.distinctWorkCount)
        assertEquals("共 2 季", dupPlusS2.cardBadgeText)

        // 4. Normal 3-season merge ("毛骗" S1 20 + S2 14 + S3 10) -> "共 3 季", 44 episodes.
        val maopianGroup = LibraryGroupingEngine.buildDisplayShelf(
            activeWorks = listOf(
                work("mp1", "毛骗 第1季", tmdbId = "78013", seasonNumber = 1, actualEpisodeCount = 20, year = "2010"),
                work("mp2", "毛骗 第2季", tmdbId = "78013", seasonNumber = 2, actualEpisodeCount = 14, year = "2010"),
                work("mp3", "毛骗 第3季", tmdbId = "78013", seasonNumber = 3, actualEpisodeCount = 10, year = "2010")
            ),
            mediaType = TV,
            keyword = "",
            filter = LibraryFilterState(),
            onlineAllowedSourceKeys = setOf("src:online")
        ).cards.filterIsInstance<LibraryDisplayCard.TvSeriesGroup>().single()
        assertEquals(3, maopianGroup.distinctSeasonCount)
        assertEquals(44, maopianGroup.displayEpisodeCount)
        assertEquals("共 3 季", maopianGroup.cardBadgeText)
    }

    @Test fun theatricalMovieStaysIndependentAcrossAutoTvAndMovieSources() {
        val folder = ScannedFolderEntity("acc", "src:1", "dir", "root", "假面骑士555", "/假面骑士555", 1, 0, 1, 1, FolderScanStatus.COMPLETE)
        val files = listOf(
            MediaFileEntity("acc", "e1", "src:1", "dir", "假面骑士555 E01.mkv", 100, 10, 1),
            MediaFileEntity("acc", "e2", "src:1", "dir", "假面骑士555 E02.mkv", 100, 20, 1),
            MediaFileEntity("acc", "mv", "src:1", "dir", "假面骑士555 剧场 消失的天堂.mkv", 500, 30, 1)
        )

        // AUTO source: main series stays TV (2 eps), theatrical movie with subtitle stays independent MOVIE.
        val autoSource = MediaSourceEntity("acc", "src:1", "root", "影视", "影视", modeHint = SourceModeHint.AUTO)
        val autoAgg = WorkAggregator.aggregate(folder, listOf("影视"), files, autoSource)
        assertEquals(2, autoAgg.works.size)
        val autoMain = autoAgg.works.single { it.actualEpisodeCount == 2 }
        val autoMovie = autoAgg.works.single { it.workId != autoMain.workId }
        assertEquals(TV, autoMain.mediaType)
        assertEquals(MOVIE, autoMovie.mediaType)

        // TV ("仅作剧集") source: respects modeHint = TV contract, keeps theatrical movie as independent work (not swallowed into extras).
        val tvSource = MediaSourceEntity("acc", "src:1", "root", "电视剧", "电视剧", modeHint = SourceModeHint.TV)
        val tvAgg = WorkAggregator.aggregate(folder, listOf("电视剧"), files, tvSource)
        assertEquals(2, tvAgg.works.size)
        assertTrue(tvAgg.works.all { it.mediaType == TV })
        assertTrue(tvAgg.workFiles.none { it.fileFid == "mv" && it.role == WorkFileRole.EXTRA })

        // MOVIE source: single theatrical movie stays independent MOVIE.
        val movieSource = MediaSourceEntity("acc", "src:1", "root", "电影", "电影", modeHint = SourceModeHint.MOVIE)
        val movieAgg = WorkAggregator.aggregate(folder, listOf("电影"), listOf(files.last()), movieSource)
        assertEquals(1, movieAgg.works.size)
        assertEquals(MOVIE, movieAgg.works.single().mediaType)
    }
}
