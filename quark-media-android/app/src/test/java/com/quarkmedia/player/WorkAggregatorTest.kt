package com.quarkmedia.player

import com.quarkmedia.player.data.local.*
import com.quarkmedia.player.data.tmdb.*
import com.quarkmedia.player.domain.*
import com.quarkmedia.player.player.*
import com.quarkmedia.player.ui.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class WorkAggregatorTest {
    private val source = MediaSourceEntity("account", "source", "root", "收藏", "收藏")
    private fun folder(name: String, fid: String = "folder") =
        ScannedFolderEntity("account", "source", fid, "root", name, "收藏/$name",
            lastScanBatchId = 8, scanStatus = FolderScanStatus.COMPLETE)

    private fun files(vararg names: String, parent: String = "folder") = names.mapIndexed { index, name ->
        MediaFileEntity("account", "f$index", "source", parent, name, 100L + index, 10, 8)
    }

    private fun aggregate(
        name: String, files: List<MediaFileEntity>, old: FolderAggregation? = null,
        mode: String = SourceModeHint.AUTO, ancestors: List<String> = listOf("收藏"), fid: String = "folder"
    ) = WorkAggregator.aggregate(folder(name, fid), ancestors, files, source.copy(modeHint = mode),
        old?.works.orEmpty(), old?.workFiles.orEmpty())

    private fun FolderAggregation.links(title: String): List<WorkFileEntity> {
        val id = works.single { it.title == title }.workId
        return workFiles.filter { it.workId == id }
    }

    private fun FolderAggregation.joined(files: List<MediaFileEntity>, id: String = works.single().workId) =
        workFiles.filter { it.workId == id }.map { link ->
            WorkMediaFile(files.single { it.fileFid == link.fileFid }, link.role, link.sortOrder, link.episodeGroupKey)
        }

    @Test fun groupingChoicesRequireUniqueSameTypeInheritance() {
        val episodes = files("Kino.S00E01.mkv", "Kino.S00E02.mkv")
        val original = aggregate("收藏", episodes)
        val tv = original.works.single().copy(groupHidden = true, seriesTitle = "Kino", seriesPosterUrl = "poster")
        val old = FolderAggregation(listOf(tv), original.workFiles)
        val same = aggregate("收藏", episodes, old).works.single()
        assertEquals(0, same.explicitSeasonNumber)
        assertEquals(0, same.seasonNumber)
        assertTrue(same.groupHidden)
        assertFalse(same.groupingLocked)
        assertEquals("poster", same.seriesPosterUrl)
        val renamed = aggregate("收藏", files("Beta.E01.mkv", "Beta.E02.mkv"), old).works.single()
        assertNull(renamed.explicitSeasonNumber)
        assertNull(renamed.seriesTitle)
        assertTrue(renamed.groupHidden)
        val changed = aggregate("收藏", episodes, old, MediaType.MOVIE).works.single()
        assertFalse(changed.groupHidden)
        assertNull(changed.seriesTitle)
        val split = aggregate("收藏", files("Kino.S01E01.mkv", "Kino.S02E02.mkv"), old)
        assertEquals(2, split.works.size)
        assertTrue(split.works.none { it.groupHidden })
        val both = FolderAggregation(split.works.map { it.copy(groupHidden = true) }, split.workFiles)
        assertFalse(aggregate("收藏", episodes, both).works.single().groupHidden)
    }

    @Test fun threeMoviesAreIndependentEvenWhenTheSourceIsMovieOnly() {
        val movies = files("星际穿越.mkv", "流浪地球.mkv", "火星救援.mkv")
        for (mode in listOf(SourceModeHint.AUTO, MediaType.MOVIE)) {
            val result = aggregate("科幻", movies, mode = mode)
            assertEquals(3, result.works.map { it.workId }.distinct().size)
            for (file in movies) {
                val title = file.rawName.substringBeforeLast('.')
                val link = result.links(title).single()
                assertEquals(file.fileFid, link.fileFid)
                assertEquals(WorkFileRole.FEATURE, link.role)
                val row = result.works.single { it.workId == link.workId }
                assertEquals(MediaType.MOVIE, row.mediaType)
                val page = linkedSource(row.mediaType, result.joined(movies, row.workId), emptySet(), null)
                assertEquals(file.fileFid, (page.source as ResolvedSource.SingleFile).entry.fid)
            }
        }
    }

    @Test fun naturalOrderAndCountAreIndependentOfGapsAndInputOrder() {
        val input = files("10.mp4", "02.mp4", "01.mp4")
        val result = aggregate("某剧", input)
        val work = result.works.single()
        assertEquals(MediaType.TV, work.mediaType)
        assertEquals("某剧", work.recognitionName)
        assertEquals(3, work.actualEpisodeCount)
        assertEquals(listOf("f2", "f1", "f0"), result.workFiles.map { it.fileFid })
        assertEquals(listOf("ep:1", "ep:2", "ep:10"), result.workFiles.map { it.episodeGroupKey })
        assertEquals(result.works, aggregate("某剧", input.reversed()).works)
    }

    @Test fun seasonOnlyDirectoriesUseNearestMeaningfulAncestorAndKeepTheirOwnFiles() {
        val results = listOf("第1季", "Season 2", "S03", "第四期").mapIndexed { index, name ->
            val fid = "season$index"
            val videos = files("01.mp4", parent = fid).map { it.copy(fileFid = "video$index") }
            val result = aggregate(name, videos, ancestors = listOf("收藏", "某剧", "合集"), fid = fid)
            val work = result.works.single()
            assertEquals("某剧 第${index + 1}季", work.title)
            assertEquals(work.title, work.recognitionName)
            assertEquals(index + 1, work.seasonNumber)
            assertEquals(fid, work.primaryFolderFid)
            val page = linkedSource(work.mediaType, result.joined(videos), emptySet(), null)
            assertEquals("video$index", page.items.single().fid)
            work.workId
        }
        assertEquals(4, results.toSet().size)
    }

    @Test fun singleEpisodeShowsWithDifferentNamesOrSeasonsStaySeparate() {
        val result = aggregate("追番", files("甲剧.S01E01.mkv", "乙剧.S01E01.mkv", "甲剧.S02E01.mkv"))
        assertEquals(setOf("甲剧 第1季", "乙剧 第1季", "甲剧 第2季"), result.works.map { it.title }.toSet())
        assertTrue(result.works.all { it.mediaType == MediaType.TV && it.actualEpisodeCount == 1 })
    }

    @Test fun moviesWithOnlyQualityTagsUseDirectoryAndKeepTrailerOutOfRecommendations() {
        val input = files("4K.mkv", "1080P.mkv", "预告.mp4")
        val result = aggregate("沙丘2 (2024)", input)
        assertEquals("沙丘2 (2024)", result.works.single().recognitionName)
        assertEquals("2024", result.works.single().year)
        assertEquals(2, result.workFiles.count { it.role == WorkFileRole.VERSION })
        assertEquals("f2", result.workFiles.single { it.role == WorkFileRole.EXTRA }.fileFid)
        val movie = linkedSource(MediaType.MOVIE, result.joined(input), emptySet(), "f0").source as ResolvedSource.MovieFolder
        assertEquals("f0", movie.recommended?.fid)
        assertEquals("f2", movie.extras.single().fid)
        assertEquals(setOf("f0", "f1"), movie.features.map { it.fid }.toSet())
    }

    @Test fun parentAndChildDoNotCreateAnExtraFolderPoster() {
        assertTrue(aggregate("收藏", emptyList()).works.isEmpty())
        val parent = aggregate("收藏", files("甲电影.mkv"))
        val child = aggregate("乙剧", files("01.mp4", parent = "child").map { it.copy(fileFid = "episode") }, fid = "child")
        assertEquals("甲电影", parent.works.single().title)
        assertEquals(MediaType.MOVIE, parent.works.single().mediaType)
        assertEquals("乙剧", child.works.single().title)
        assertEquals(MediaType.TV, child.works.single().mediaType)
    }

    @Test fun genericContainersNeverBecomeRecognitionNamesOrNumberedSeries() {
        for (name in listOf("下载", "转存", "新建文件夹", "电影", "电视剧", "科幻", "合集", "来自共享")) {
            val result = aggregate(name, files("01.mp4", "02.mp4"))
            assertEquals(2, result.works.size)
            assertTrue(result.works.all { it.recognitionName.isEmpty() && it.title.isNotEmpty() })
            assertEquals(2, result.workFiles.map { it.workId }.distinct().size)
        }
    }

    @Test fun extrasRequireUniqueEvidenceAndNeverJoinEpisodesOrAutoplay() {
        val input = files("甲.mkv", "乙.mkv", "甲-预告.mp4", "花絮.mp4", "丙-预告.mp4")
        val result = aggregate("收藏", input)
        assertEquals("f2", result.links("甲").single { it.role == WorkFileRole.EXTRA }.fileFid)
        assertEquals("f1", result.links("乙").single().fileFid)
        for (fid in listOf("f3", "f4")) {
            val orphan = result.workFiles.single { it.fileFid == fid }
            assertEquals(WorkFileRole.EXTRA, orphan.role)
            val page = linkedSource(MediaType.MOVIE, result.joined(input, orphan.workId), emptySet(), null)
            assertNull((page.source as ResolvedSource.MovieFolder).recommended)
            assertEquals(fid, page.items.single().fid)
        }
        val versions = aggregate("电影", files("甲.2024.4K.mkv", "甲.2024.x265.mkv", "甲.2022.mkv",
            "甲.2022.预告.mp4", "甲-预告.mp4"))
        assertEquals(2, versions.links("甲 (2024)").size)
        assertEquals("f3", versions.links("甲 (2022)").single { it.role == WorkFileRole.EXTRA }.fileFid)
        assertEquals(3, versions.works.size)
    }

    @Test fun twoVersionsAndAnExtraDoNotInflatePlaybackOrPrefetchQueue() {
        val input = files("E01.1080P.mkv", "E01.4K.mkv", "E02.1080P.mkv", "花絮.mp4")
        val result = aggregate("某剧", input)
        assertEquals(2, result.works.single().actualEpisodeCount)
        assertEquals(listOf("ep:1", "ep:1", "ep:2", ""), result.workFiles.map { it.episodeGroupKey })
        val page = linkedSource(MediaType.TV, result.joined(input), setOf("f0"), "f0")
        assertEquals(listOf("f0", "f2"), page.items.map { it.fid })
        assertEquals("f3", page.seriesExtras.single().fid)
        assertEquals(2, (page.source as ResolvedSource.Series).plan.items.first().versions.size)
    }

    @Test fun playerRequestsOnlyTheSelectedFileAndReusesTheNextEpisodePrefetch() = runTest {
        val input = files("某剧.01.1080P.mkv", "某剧.01.4K.mkv", "某剧.02.mkv", "某剧-预告.mp4")
        val result = aggregate("某剧", input)
        val page = linkedSource(MediaType.TV, result.joined(input), setOf("f0"), "f0")
        val requests = mutableListOf<String>()
        val starts = mutableListOf<String>()
        val drive = object : Drive {
            override suspend fun streams(entry: Entry): List<Stream> {
                requests.add(entry.fid)
                return listOf(Stream("high", entry.fid))
            }
            override suspend fun list(folder: String, page: Int): Page = error("unexpected directory lookup")
            override suspend fun begin(): LoginChallenge = error("unexpected login")
            override suspend fun poll(code: LoginChallenge): Scan = error("unexpected login")
            override suspend fun authorize(confirmed: Scan.Confirmed): AccountKey = error("unexpected login")
            override fun close() = Unit
        }
        val engine = object : PlaybackEngine {
            override val status = MutableStateFlow(PlaybackStatus(firstFrameMs = 1))
            override fun currentPositionMs() = 0L
            override fun durationMs() = 600_000L
            override fun isPlayWhenReady() = true
            override fun start(
                stream: Stream, requestedAt: Long, positionMs: Long, autoPlay: Boolean,
                operation: PlaybackOperationToken, refresher: MediaStreamRefresher,
                onRecovered: (List<Stream>, Int) -> Unit
            ) { starts.add(stream.uri) }
            override fun background() = Unit
            override fun foreground() = Unit
            override fun stop() = Unit
        }
        val scope = SessionScope(AccountKey("account"), 1)
        val progress = object : ProgressStorage {
            override suspend fun load(scope: SessionScope, mediaType: String, containerFid: String, fileFid: String) = null
            override suspend fun latestForContainer(scope: SessionScope, mediaType: String, containerFid: String) = null
            override suspend fun save(
                scope: SessionScope, mediaType: String, containerFid: String, fileFid: String,
                positionMs: Long, durationMs: Long, completed: Boolean, preferredQuality: String?, nowMs: Long
            ): Boolean {
                assertNotEquals(result.works.single().workId, containerFid)
                assertTrue(fileFid == "f0" || fileFid == "f2")
                return true
            }
        }
        val player = PlaybackCoordinator(backgroundScope, drive, engine, progress, MutableStateFlow(scope),
            elapsedMs = { 0L })
        player.open(MediaType.TV, result.works.single().fid, page.items, 0)
        testScheduler.runCurrent()
        assertEquals(listOf("f0"), requests)
        player.onProgressTick(510_000, 600_000, playing = true, foreground = true, scrubbing = false)
        testScheduler.runCurrent()
        assertEquals(listOf("f0", "f2"), requests)
        assertEquals(listOf("f0"), starts)
        player.onEnded()
        testScheduler.runCurrent()
        assertEquals(listOf("f0", "f2"), starts)
        assertEquals(starts, requests)
        assertFalse(player.state.value.hasNextEpisode)
    }

    @Test fun classificationCorrectionAndSourceHintChangeDoNotRebuildTheWork() {
        val input = files("甲.mkv")
        val first = aggregate("收藏", input)
        val correction = first.works.single().copy(mediaType = MediaType.TV,
            classificationSource = ClassificationSource.TMDB, tmdbMatched = true, tmdbId = "1")
        val auto = aggregate("收藏", input, FolderAggregation(listOf(correction), first.workFiles))
        assertEquals(MediaType.TV, auto.works.single().mediaType)
        val movie = aggregate("收藏", input, auto, MediaType.MOVIE)
        assertEquals(MediaType.MOVIE, movie.works.single().mediaType)
        assertEquals(correction.workId, movie.works.single().workId)
    }

    @Test fun refreshRenamePinAndMetadataCorrectionKeepIdentityButInvalidateStaleArtwork() {
        val original = aggregate("某剧", files("01.mp4"))
        val art = original.works.single().copy(tmdbId = "42", posterUrl = "poster", tmdbMatched = true,
            classificationSource = ClassificationSource.TMDB, genreIds = "3", groupingLocked = true)
        val input = files("01.mp4", "02.mp4")
        val refreshed = aggregate("某剧", input, FolderAggregation(listOf(art), original.workFiles))
        assertEquals(art.workId, refreshed.works.single().workId)
        assertEquals("poster", refreshed.works.single().posterUrl)
        assertEquals("3", refreshed.works.single().genreIds)
        val pinned = refreshed.works.single().copy(userPinnedMediaType = MediaType.MOVIE)
        val changed = aggregate("改名", input, FolderAggregation(listOf(pinned), refreshed.workFiles), MediaType.TV)
        val current = changed.works.single()
        assertEquals(art.workId, current.workId)
        assertEquals(MediaType.MOVIE, current.mediaType)
        assertEquals(ClassificationSource.MANUAL, current.classificationSource)
        assertTrue(current.groupingLocked)
        assertNull(current.posterUrl)
        assertNull(current.tmdbId)
        assertTrue(changed.workFiles.all { it.role == WorkFileRole.VERSION })
    }

    @Test fun firstScanLinksOnlyTheMatchingLegacyFolder() {
        val old = aggregate("某剧", files("01.mp4")).works.single().copy(
            workId = "v1:tv:root:folder", fid = "folder", folder = true, legacyFid = "folder")
        val history = FolderAggregation(listOf(old), emptyList())
        assertEquals(old.workId, aggregate("某剧", files("01.mp4"), history).works.single().workId)
        val other = aggregate("某剧", files("01.mp4", parent = "other"), history, fid = "other")
        assertNotEquals(old.workId, other.works.single().workId)
    }

    @Test fun splitGivesOnlyLargestOverlapTheIdAndLocksEvenIfSeedFileWentElsewhere() {
        val before = aggregate("某剧", files("01.mp4", "02.mp4", "03.mp4"))
        val pinned = before.works.single().copy(userPinnedMediaType = MediaType.TV, groupingLocked = true, posterUrl = "old")
        val history = FolderAggregation(listOf(pinned), before.workFiles)
        val input = files("甲.mkv", "乙.E01.mkv", "乙.E02.mkv")
        val split = aggregate("收藏", input, history)
        val fresh = split.works.single { it.title == "甲" }
        assertNotEquals(pinned.workId, fresh.workId)
        assertNull(fresh.userPinnedMediaType)
        assertFalse(fresh.groupingLocked)
        assertNull(fresh.posterUrl)
        assertEquals(pinned.workId, split.works.single { it.title == "乙" }.workId)
        assertEquals(split.works, aggregate("收藏", input.reversed(), history).works)
    }

    @Test fun mergeUsesPinnedThenSharedCountThenIdAndConflictingLocksStaySplit() {
        val input = files("某剧.E01.mkv", "某剧.E02.mkv", "某剧.E03.mkv")
        val before = aggregate("收藏", files("甲.mkv", "乙.E01.mkv", "乙.E02.mkv"))
        val one = before.works.single { it.title == "甲" }
        val two = before.works.single { it.title == "乙" }
        fun merge(a: LibraryItemEntity, b: LibraryItemEntity, n: Int = 3) =
            aggregate("收藏", input.take(n), FolderAggregation(listOf(b, a), before.workFiles))
        assertEquals(two.workId, merge(one, two).works.single().workId)
        assertEquals(minOf(one.workId, two.workId), merge(one, two, 2).works.single().workId)
        val pinned = one.copy(userPinnedMediaType = MediaType.MOVIE)
        assertEquals(one.workId, merge(pinned, two).works.single().workId)
        val conflict = merge(pinned, two.copy(userPinnedMediaType = MediaType.TV))
        assertEquals(setOf(one.workId, two.workId), conflict.works.map { it.workId }.toSet())
        assertEquals(3, conflict.workFiles.distinctBy { it.fileFid }.size)
        assertEquals(2, merge(one.copy(groupingLocked = true), two.copy(groupingLocked = true)).works.size)
    }

    @Test fun noOverlapOrForeignHistoryCannotInheritByName() {
        val before = aggregate("某剧", files("01.mp4"))
        val input = files("01.mp4").map { it.copy(fileFid = "unrelated") }
        val next = aggregate("某剧", input, before)
        assertNotEquals(before.works.single().workId, next.works.single().workId)
        val foreign = FolderAggregation(before.works.map { it.copy(accountId = "foreign", workId = "foreign") },
            before.workFiles.map { it.copy(accountId = "foreign", workId = "foreign") })
        assertNotEquals("foreign", aggregate("某剧", files("01.mp4"), foreign).works.single().workId)
    }

    @Test(expected = IllegalArgumentException::class)
    fun partialFolderIsNeverAggregated() {
        WorkAggregator.aggregate(folder("某剧").copy(scanStatus = FolderScanStatus.TRUNCATED),
            emptyList(), files("01.mp4"), source)
    }

    @Test fun savedRoutesRoundTripBothKindsAndAcceptOldBundles() {
        val routes = listOf(
            AppRoute.TvDetail("fid", "剧", "raw", true, "root", "10", 2, "poster", "show", "episode"),
            AppRoute.MovieDetail("file", "片", "raw", false, "root", "20", "poster", "film")
        )
        for (route in routes) {
            val fields = route.savedFields()
            val season = (route as? AppRoute.TvDetail)?.seasonNumber ?: 1
            assertEquals(route, restoredDetail(route.mediaType, route.folder, season, fields::get))
            assertEquals("", restoredDetail(route.mediaType, route.folder, season, (fields - "workId")::get)?.workId)
            assertNull(restoredDetail(route.mediaType, route.folder, season, (fields - "fid")::get))
        }
    }

    @Test fun restoredRouteUsesStableIdThenUniqueRealOwnerAndRejectsAmbiguity() = runTest {
        val works = aggregate("收藏", files("甲.mkv", "乙.mkv")).works
        val route = works.first().detail()
        val winner = works.last().copy(mediaType = MediaType.TV)
        assertEquals(winner.detail(), route.resolveRoute({ null }, {
            assertEquals(listOf(route.fid), it)
            listOf(winner)
        }, { error("no folder fallback") }))
        assertEquals(route, route.resolveRoute({ works.first() }, { error("no lookup") }, { error("no lookup") }))
        assertNull(route.resolveRoute({ null }, { works }, { emptyList() }))
        assertNull(route.resolveRoute({ null }, { emptyList() }, { emptyList() }))
        val legacy = AppRoute.MovieDetail("folder", "旧", "旧", true, "root")
        assertNull(legacy.resolveRoute({ null }, { emptyList() }, { works }))
        assertEquals(winner.detail(), legacy.resolveRoute({ null }, { emptyList() }, { listOf(winner) }))
    }

    @Test fun fansubBracketedDashLeadingAndUnknownTagSeriesAggregateIntoSingleWork() {
        // Real-world BDRip fansub naming: [DBD-Raws][假面骑士555][01][1080P][BDRip][HEVC-10bit][FLAC].mkv
        val kamenFiles = files(
            "[DBD-Raws][假面骑士555][01][1080P][BDRip][HEVC-10bit][FLAC].mkv",
            "[DBD-Raws][假面骑士555][02][1080P][BDRip][HEVC-10bit][FLAC].mkv",
            "[DBD-Raws][假面骑士555][04][1080P][BDRip][HEVC-10bit][FLAC].mkv",
            "[DBD-Raws][假面骑士555][NCOP][1080P][BDRip][HEVC-10bit][FLAC].mkv"
        )
        val kamen = aggregate("假面骑士555", kamenFiles, mode = MediaType.TV)
        val show = kamen.works.single()
        assertEquals(MediaType.TV, show.mediaType)
        assertEquals("假面骑士555", show.title)
        assertEquals(3, show.actualEpisodeCount)
        assertEquals(listOf("ep:1", "ep:2", "ep:4"), kamen.workFiles.filter { it.role == WorkFileRole.EPISODE }.map { it.episodeGroupKey })
        assertEquals(1, kamen.workFiles.count { it.role == WorkFileRole.EXTRA })

        // Real-world BDRip TV director's cut (multi-episode) & specials must attach as EXTRA while movie director's cut stays FEATURE/VERSION.
        val kuugaFiles = files(
            "[DBD-Raws][假面骑士空我][01][1080P][BDRip][HEVC-10bit][FLAC].mkv",
            "[DBD-Raws][假面骑士空我][02][1080P][BDRip][HEVC-10bit][FLAC].mkv",
            "[DBD-Raws][假面骑士空我][01、02话 导演剪辑版][1080P][BDRip][HEVC-10bit][FLAC].mkv",
            "[DBD-Raws][假面骑士空我][新春特别篇][1080P][BDRip][HEVC-10bit][FLAC].mkv",
            "[DBD-Raws][假面骑士空我][46.5话 特别篇][1080P][BDRip][HEVC-10bit][FLAC].mkv",
            "[DBD-Raws][假面骑士空我][SP01][1080P][BDRip][HEVC-10bit][FLAC].mkv",
            "[DBD-Raws][假面骑士空我][导演剪辑版][1080P][BDRip][HEVC-10bit][FLAC].mkv"
        )
        val kuuga = aggregate("假面骑士空我", kuugaFiles)
        val kuugaWork = kuuga.works.single()
        assertEquals(MediaType.TV, kuugaWork.mediaType)
        assertEquals("假面骑士空我", kuugaWork.title)
        assertEquals(2, kuugaWork.actualEpisodeCount)
        assertEquals(2, kuuga.workFiles.count { it.role == WorkFileRole.EPISODE })
        assertEquals(5, kuuga.workFiles.count { it.role == WorkFileRole.EXTRA })

        // Even inside a shared container folder (not a dedicated show folder), title extraction attaches them to Kuuga.
        val kuugaShared = aggregate("特摄", kuugaFiles)
        assertEquals(1, kuugaShared.works.size)
        assertEquals("假面骑士空我", kuugaShared.works.single().title)
        assertEquals(5, kuugaShared.workFiles.count { it.role == WorkFileRole.EXTRA })

        // Movie director's cut must remain a FEATURE / VERSION, never downgraded to EXTRA.
        val movieCut = aggregate("电影", files("指环王1 导演剪辑版.mkv"))
        assertEquals(MediaType.MOVIE, movieCut.works.single().mediaType)
        assertEquals(WorkFileRole.FEATURE, movieCut.workFiles.single().role)
        val movieTwoCuts = aggregate("指环王1", files("指环王1 院线版.mkv", "指环王1 导演剪辑版.mkv"))
        assertEquals(1, movieTwoCuts.works.size)
        assertTrue(movieTwoCuts.workFiles.all { it.role == WorkFileRole.VERSION })

        // Dash-separated anime fansub naming
        val ani = aggregate(
            "追番",
            files(
                "[ANi] 冰之城墙 - 01 [1080P][Baha][WEB-DL][AAC AVC][CHT].mp4",
                "[ANi] 冰之城墙 - 02 [1080P][Baha][WEB-DL][AAC AVC][CHT].mp4"
            )
        )
        assertEquals(1, ani.works.size)
        assertEquals("冰之城墙", ani.works.single().title)
        assertEquals(2, ani.works.single().actualEpisodeCount)

        // Unknown release group + unknown trailing codec tag + space inside title number ("假面骑士 555")
        val unknown = aggregate(
            "特摄",
            files(
                "FooGroup 假面骑士 555 01 CustomCodec.mkv",
                "FooGroup 假面骑士 555 02 CustomCodec.mkv",
                "FooGroup 假面骑士 555 03 CustomCodec.mkv"
            )
        )
        assertEquals(1, unknown.works.size)
        assertEquals(3, unknown.works.single().actualEpisodeCount)
        assertEquals(listOf("ep:1", "ep:2", "ep:3"), unknown.workFiles.map { it.episodeGroupKey })

        // Leading episode numbers with episode subtitles inside a dedicated show folder
        val leading = aggregate("光阴之外", files("01 初入世.mp4", "02 炼气.mp4", "03 筑基.mp4"))
        assertEquals(1, leading.works.size)
        assertEquals("光阴之外", leading.works.single().title)
        assertEquals(3, leading.works.single().actualEpisodeCount)

        // Episodes with optional year / season1 tag on only one file stay together
        val mixedYear = aggregate("某剧", files("某剧.2003.S01E01.mkv", "某剧.E02.mkv"))
        assertEquals(1, mixedYear.works.size)
        assertEquals(2, mixedYear.works.single().actualEpisodeCount)
        assertEquals("2003", mixedYear.works.single().year)
        assertEquals(1, mixedYear.works.single().seasonNumber)

        // Movie sequels in a generic movie folder stay separate; bracket-enclosed movie title stays movie
        val sequels = aggregate("电影", files("流浪地球 1.mkv", "流浪地球 2.mkv", "[超时空辉夜姬！].mkv"))
        assertEquals(3, sequels.works.size)
        assertTrue(sequels.works.all { it.mediaType == MediaType.MOVIE })
        assertTrue(sequels.works.any { it.title == "超时空辉夜姬!" })
    }

    @Test fun switchingSourceModeHintClearsIncompatibleTypeTmdbMetadata() {
        val input = files("Alpha.2021.mkv")
        val initial = aggregate("收藏", input)
        val matchedMovie = initial.works.single().copy(
            tmdbId = "422",
            tmdbMatched = true,
            tmdbStatus = TmdbMatchStatus.MATCHED,
            posterUrl = "https://image.tmdb.org/t/p/w500/m.jpg",
            genreIds = "28",
            regionCodes = "US"
        )
        val switchedToTv = aggregate("收藏", input, FolderAggregation(listOf(matchedMovie), initial.workFiles), mode = MediaType.TV)
        val tvWork = switchedToTv.works.single()
        assertEquals(MediaType.TV, tvWork.mediaType)
        assertEquals(matchedMovie.workId, tvWork.workId)
        assertNull(tvWork.tmdbId)
        assertNull(tvWork.posterUrl)
        assertFalse(tvWork.tmdbMatched)
        assertEquals("", tvWork.genreIds)
        assertEquals("", tvWork.regionCodes)
    }

    @Test fun highBitrateSpecOnlyFileFallsBackToParentFolderAndChineseFolderOverridesRomanizedFile() {
        // Folder "欢迎来龙餐馆" with quality-spec-only file "4K HDR 高码率.mkv" must use folder title.
        val dragon = aggregate("欢迎来龙餐馆", files("4K HDR 高码率.mkv"), mode = MediaType.MOVIE)
        val dragonWork = dragon.works.single()
        assertEquals("欢迎来龙餐馆", dragonWork.title)
        assertEquals("欢迎来龙餐馆", dragonWork.recognitionName)

        // Folder "[超时空辉夜姬！]" with romanized file "Chou Kaguya-hime (2026) 官方简中.mkv":
        // must strip "官方简中", display Chinese folder title, and keep Latin alias for TMDB bilingual lookup.
        val kaguya = aggregate(
            "[超时空辉夜姬！]",
            files("Chou Kaguya-hime (2026) 官方简中.mkv"),
            mode = MediaType.MOVIE
        )
        val kaguyaWork = kaguya.works.single()
        assertEquals("超时空辉夜姬!", kaguyaWork.title)
        assertTrue(kaguyaWork.recognitionName.contains("超时空辉夜姬!"))
        assertTrue(kaguyaWork.recognitionName.contains("Chou Kaguya hime"))
        assertFalse(kaguyaWork.recognitionName.contains("官方"))
        assertEquals("2026", kaguyaWork.year)

        // Real movie title starting with "官方" (like "官方机密.2019.mkv") must NOT lose "官方".
        val secrets = aggregate("电影", files("官方机密.2019.mkv"), mode = MediaType.MOVIE)
        assertEquals("官方机密 (2019)", secrets.works.single().title)
    }

    @Test fun chineseTitleContainingGuoriStaysIntactAndDedicatedShowAbsorbsRomanizedNcopNcedExtras() {
        // "异国日记" contains substring "国日" which must NOT be stripped from inside a Chinese title!
        val diary = aggregate("异国日记", files("异国日记 S01E01.mkv", "异国日记 S01E02.mkv"), mode = MediaType.TV)
        assertEquals("异国日记 第1季", diary.works.single().title)
        assertEquals(2, diary.works.single().actualEpisodeCount)

        // Standalone language tag chain "国日双语内封" IS still stripped cleanly.
        val tagged = aggregate("收藏", files("某片 国日双语内封 1080P.mkv"), mode = MediaType.MOVIE)
        assertEquals("某片", tagged.works.single().title)

        // Dedicated show folder "魔女之旅" absorbs romanized BDRip NCOP/NCED/NCEP as EXTRA without stray cards.
        val elaina = aggregate(
            "魔女之旅",
            files(
                "[Ygm] Majo No Tabitabi[01][Ma10 2160P][X265 Flac].mkv",
                "[Ygm] Majo No Tabitabi[02][Ma10 2160P][X265 Flac].mkv",
                "[Ygm] Majo No Tabitabi[NCED][Ma10 2160P][X265 Flac].mkv",
                "[Ygm] Majo No Tabitabi[NCOP][Ma10 2160P][X265 Flac].mkv",
                "[Ygm] Majo No Tabitabi[NCEP][Ma10 2160P][X265 Flac].mkv"
            ),
            mode = MediaType.TV
        )
        assertEquals(1, elaina.works.size)
        val show = elaina.works.single()
        assertEquals("魔女之旅", show.title)
        assertEquals(2, show.actualEpisodeCount)
        assertEquals(3, elaina.workFiles.count { it.role == WorkFileRole.EXTRA })
        assertEquals(2, elaina.workFiles.count { it.role == WorkFileRole.EPISODE })
    }

    @Test fun compoundSubtitleSpecsFallBackToFolderAndProtectRealTitles() {
        val folderName = "小林家的龙丫头：怕寂寞的龙 剧场版"
        val tags = listOf(
            "内嵌简中字幕",
            "内封简繁字幕",
            "内嵌字幕",
            "简中字幕",
            "外挂双语字幕",
            "简日双语特效字幕",
            "高码率"
        )
        for (tag in tags) {
            // Bare spec-only filename falls back to parent directory title AND TmdbNameParser cleans to empty.
            val agg = aggregate(folderName, files("1080P $tag.mp4"), mode = MediaType.TV)
            val work = agg.works.single()
            assertEquals("tag=$tag", "小林家的龙丫头:怕寂寞的龙 剧场版", work.title)
            assertEquals("tag=$tag", "小林家的龙丫头:怕寂寞的龙 剧场版", work.recognitionName)
            assertTrue("tmdb spec-only tag=$tag", TmdbNameParser.searchCandidates("1080P $tag.mp4").isEmpty())

            // Bracketed spec tag also cleans away without leaking into aliases.
            val bracketed = TmdbNameParser.searchCandidates("测试片名 [$tag].mp4")
            assertEquals("bracketed tag=$tag", listOf(TmdbQuery("测试片名")), bracketed)
            assertTrue("pure bracket spec=$tag", TmdbNameParser.searchCandidates("[$tag] 1080P.mp4").isEmpty())
        }

        // Bare "字幕" and real titles containing "字幕"/"官方"/"国日" MUST NOT be stripped!
        assertEquals("字幕", aggregate("电影", files("字幕.mp4"), mode = MediaType.MOVIE).works.single().title)
        assertEquals(listOf(TmdbQuery("字幕")), TmdbNameParser.searchCandidates("字幕.mp4"))
        assertEquals("字幕人生", aggregate("电影", files("字幕人生.mp4"), mode = MediaType.MOVIE).works.single().title)
        assertEquals(listOf(TmdbQuery("字幕人生")), TmdbNameParser.searchCandidates("字幕人生.mp4"))
        assertEquals("电影字幕", aggregate("电影", files("电影字幕.mp4"), mode = MediaType.MOVIE).works.single().title)
        assertEquals("官方机密 (2019)", aggregate("电影", files("官方机密.2019.mkv"), mode = MediaType.MOVIE).works.single().title)
        assertEquals("异国日记", aggregate("电影", files("异国日记.mkv"), mode = MediaType.MOVIE).works.single().title)
    }

    @Test fun inferredSpecialSubdirAssignsSeasonZeroPreservesOriginalTitleAndRespectsBoundaries() {
        val ancestors = listOf("电视剧", "小林家的龙女仆")

        // 1. Pure numeric filenames (01.mp4..13.mp4): 13 episodes, Season 0, original title preserved, parent recognitionName.
        val numericFiles = files(*Array(13) { "%02d.mp4".format(it + 1) })
        val miniNumeric = aggregate("小林家的龙女仆S：迷你龙小剧场", numericFiles, ancestors = ancestors, mode = MediaType.TV)
        val miniWork = miniNumeric.works.single()
        assertEquals(MediaType.TV, miniWork.mediaType)
        assertEquals("小林家的龙女仆S:迷你龙小剧场", miniWork.title)
        assertEquals("小林家的龙女仆 第0季", miniWork.recognitionName)
        assertEquals(0, miniWork.explicitSeasonNumber)
        assertEquals(0, miniWork.seasonNumber)
        assertEquals(13, miniWork.actualEpisodeCount)
        assertTrue(miniNumeric.workFiles.all { it.role == WorkFileRole.EPISODE })

        // 2. Full-title filenames ("小林家的龙女仆S 迷你龙小剧场 01.mp4"..): also 13 episodes, Season 0, not extras.
        val namedFiles = files(*Array(13) { "小林家的龙女仆S 迷你龙小剧场 %02d.mp4".format(it + 1) })
        val miniNamed = aggregate("小林家的龙女仆S：迷你龙小剧场", namedFiles, ancestors = ancestors, mode = SourceModeHint.AUTO)
        val namedWork = miniNamed.works.single()
        assertEquals(MediaType.TV, namedWork.mediaType)
        assertEquals(0, namedWork.explicitSeasonNumber)
        assertEquals(0, namedWork.seasonNumber)
        assertEquals("小林家的龙女仆 第0季", namedWork.recognitionName)
        assertEquals(13, namedWork.actualEpisodeCount)
        assertTrue(miniNamed.workFiles.all { it.role == WorkFileRole.EPISODE })

        // 3. Explicit positive season inside files (S02E01..E02) MUST win over inferred Season 0.
        val explicitS2 = aggregate(
            "小林家的龙女仆S：迷你龙小剧场",
            files("小林家的龙女仆S 迷你龙小剧场 S02E01.mp4", "小林家的龙女仆S 迷你龙小剧场 S02E02.mp4"),
            ancestors = ancestors,
            mode = MediaType.TV
        ).works.single()
        assertEquals(2, explicitS2.explicitSeasonNumber)
        assertEquals(2, explicitS2.seasonNumber)
        assertFalse(explicitS2.recognitionName.endsWith(" 第0季"))

        // 4. Guards: collection parent, unrelated same-prefix show, independent spin-off, theatrical movie, MOVIE source, locked item.
        val collectionParent = aggregate(
            "京阿尼合集 小剧场",
            files("01.mp4", "02.mp4"),
            ancestors = listOf("电视剧", "京阿尼合集"),
            mode = MediaType.TV
        ).works.single()
        assertNull(collectionParent.explicitSeasonNumber)
        assertEquals(1, collectionParent.seasonNumber)

        val unrelatedPrefix = aggregate(
            "名侦探柯南 特别篇",
            files("01.mp4", "02.mp4"),
            ancestors = listOf("电视剧", "名侦探"),
            mode = MediaType.TV
        ).works.single()
        assertNull(unrelatedPrefix.explicitSeasonNumber)
        assertEquals(1, unrelatedPrefix.seasonNumber)

        val independentSpinoff = aggregate(
            "某科学的超电磁炮 特别篇",
            files("01.mp4", "02.mp4"),
            ancestors = listOf("电视剧", "某魔法禁书目录"),
            mode = MediaType.TV
        ).works.single()
        assertNull(independentSpinoff.explicitSeasonNumber)
        assertEquals(1, independentSpinoff.seasonNumber)

        val theatricalSubdir = aggregate(
            "小林家的龙丫头：怕寂寞的龙 剧场版",
            files("1080P 内嵌简中字幕.mp4"),
            ancestors = ancestors,
            mode = MediaType.TV
        ).works.single()
        assertNull(theatricalSubdir.explicitSeasonNumber)
        assertEquals("小林家的龙丫头:怕寂寞的龙 剧场版", theatricalSubdir.recognitionName)

        val movieSource = aggregate(
            "小林家的龙女仆S：迷你龙小剧场",
            files("01.mp4", "02.mp4"),
            ancestors = ancestors,
            mode = MediaType.MOVIE
        ).works.single()
        assertEquals(MediaType.MOVIE, movieSource.mediaType)
        assertNull(movieSource.explicitSeasonNumber)

        val lockedPrev = miniWork.copy(
            title = "小林家的龙女仆S:迷你龙小剧场",
            recognitionName = "小林家的龙女仆S:迷你龙小剧场",
            sourceNameHash = TmdbNameParser.sourceNameHash("小林家的龙女仆S:迷你龙小剧场"),
            explicitSeasonNumber = null,
            seasonNumber = 1,
            userPinnedMediaType = MediaType.MOVIE,
            groupingLocked = true
        )
        val pinnedReagg = aggregate(
            "小林家的龙女仆S：迷你龙小剧场",
            numericFiles,
            old = FolderAggregation(listOf(lockedPrev), miniNumeric.workFiles),
            ancestors = ancestors,
            mode = MediaType.TV
        ).works.single()
        assertEquals(MediaType.MOVIE, pinnedReagg.mediaType)
        assertNull(pinnedReagg.explicitSeasonNumber)
    }
}
