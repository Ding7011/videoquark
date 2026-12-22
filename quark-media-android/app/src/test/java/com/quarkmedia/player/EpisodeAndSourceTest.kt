package com.quarkmedia.player

import com.quarkmedia.player.domain.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.experimental.runners.Enclosed
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

private fun file(name: String, bytes: Long = 0, fid: String = name) = Entry(fid, name, false, bytes)
private fun folder(name: String) = Entry("folder-$name", name, true)
private fun files(vararg names: String) = names.mapIndexed { i, name -> file(name, fid = "f$i") }

private class DirectoryDrive(
    private val expectedFolder: String = "0",
    private val load: (Int) -> Page
) : Drive {
    val requests = mutableListOf<Int>()
    override suspend fun list(folder: String, page: Int): Page {
        assertEquals(expectedFolder, folder)
        requests.add(page)
        return load(page)
    }
    override suspend fun begin() = error("unexpected login")
    override suspend fun poll(code: LoginChallenge) = error("unexpected poll")
    override suspend fun authorize(confirmed: Scan.Confirmed) = error("unexpected authorization")
    override suspend fun streams(entry: Entry) = error("unexpected playback request")
    override fun close() {}
}

@RunWith(Enclosed::class)
class EpisodeAndSourceTest {
    @RunWith(Parameterized::class)
    class EpisodeSamples(private val sample: Sample) {
        class Expected(val index: Int, val episode: Int? = null, val season: Int? = null)
        class Sample(
            val title: String,
            val input: List<Entry>,
            val expected: List<Expected>,
            val fallback: Boolean
        ) {
            override fun toString() = title
        }

        companion object {
            private fun single(name: String, episode: Int? = null, season: Int? = null) =
                Sample(name, files(name), listOf(Expected(0, episode, season)), episode == null)

            @JvmStatic
            @Parameterized.Parameters(name = "{0}")
            fun samples() = listOf(
                single("三体.2023.1080p.H265.mp4"),
                single("Movie.2024.2160p.x265.10bit.mkv"),
                single("三体.第０２集.2023.1080p.mp4", 2),
                single("Show.S01E02.2023.WEB-DL.mkv", 2, 1),
                single("Show.E2.H264.mkv", 2),
                single("[字幕组] 星海 [第12集] [1080p][HEVC].mkv", 12),
                single("[Fansub] 星海 [1080p][A12BC345].mkv"),
                Sample(
                    "bare numbers with a year and resolution",
                    files("10.mp4", "1.mp4", "2.mp4", "2023.mp4", "1080p.mkv"),
                    listOf(Expected(1, 1), Expected(2, 2), Expected(0, 10), Expected(4), Expected(3)),
                    false
                ),
                Sample(
                    "duplicate episodes keep all four files in natural order",
                    files("B.E01.mp4", "D.E02.mp4", "C.E01.mp4", "A.E02.mp4"),
                    listOf(Expected(3, 2), Expected(0, 1), Expected(2, 1), Expected(1, 2)),
                    true
                ),
                Sample(
                    "separate seasons and a gap",
                    files("Show.S02E03.mkv", "Show.S01E01.mkv", "Show.S02E01.mkv",
                        "Show.S02E03.srt", "Show.S01E01.jpg", "说明.txt") + folder("S02E02.mkv"),
                    listOf(Expected(1, 1, 1), Expected(2, 1, 2), Expected(0, 3, 2)),
                    false
                ),
                single("Anime.E1080.1080p.mkv", 1080),
                single("动漫.第1080集.1080p.mkv", 1080),
                single("Show.S1.E2.mkv", 2, 1),
                single("Show.S01_E02.mkv", 2, 1),
                single("Show.S01-E02.mkv", 2, 1),
                single("E9.Show.s０１．e０２.mkv", 2, 1),
                single("剧名第1季第2集.mp4", 2, 1),
                single("第二季第一千零八十话.mp4", 1080, 2),
                single("Show.E02.mkv", 2),
                single("Show.EP02.mkv", 2),
                single("Show.ep.2.MKV", 2),
                single("【第　２ 集】.mkv", 2),
                single("（第12话）.mkv", 12),
                single("［Ｅ组］　［第 2 集］.mkv", 2),
                single("　０２ .mp4", 2),
                single("E2023.mp4", 2023),
                single("1900.mp4"),
                single("2030.mp4"),
                single("2031.mp4", 2031),
                single("20230501.mp4"),
                single("2023-05-01.mp4"),
                single("480p.720p.4K.8K.8bit.H.264.H.265.x264.AV1.mkv"),
                single("LOVE2.NEP02.E02x.S01E03x.mkv"),
                single("007.1080p.mkv"),
                single("[Group E12] 星海 [E1234567].mkv"),
                single("0.mp4"),
                single("99999999999999999999999.mp4")
            )
        }

        @Test fun parseCandidates() {
            val names = sample.input.map { it.name }
            val plan = EpisodeParser.parse(sample.input)
            assertEquals(sample.fallback, plan.fallbackToNaturalOrder)
            assertEquals(sample.expected.size, plan.candidateCount)
            assertEquals(names, sample.input.map { it.name })
            assertEquals(plan.candidateCount, plan.items.map { it.displayLabel }.distinct().size)
            for ((expected, actual) in sample.expected.zip(plan.items)) {
                assertSame(sample.input[expected.index], actual.entry)
                assertEquals(expected.episode, actual.episode)
                assertEquals(expected.season, actual.season)
                assertTrue(actual.shortName.isNotBlank())
                if (sample.fallback || expected.episode == null) {
                    assertEquals(actual.shortName, actual.displayLabel)
                } else {
                    val prefix = expected.season?.let { "第${it}季" }.orEmpty()
                    assertEquals("${prefix}第${expected.episode}集", actual.displayLabel)
                }
            }
        }
    }

    class ConfidenceAndLabels {
        @Test fun halfIsEnoughButFewerFallsBackForEveryItem() {
            val pair = files("Z.E03.mp4", "A.mkv")
            val half = EpisodeParser.parse(pair)
            assertFalse(half.fallbackToNaturalOrder)
            assertEquals(listOf("第3集", "A"), half.items.map { it.displayLabel })
            val low = EpisodeParser.parse(pair + file("B.mkv"))
            assertTrue(low.fallbackToNaturalOrder)
            assertEquals(listOf("A", "B", "Z.E03"), low.items.map { it.displayLabel })
        }

        @Test fun duplicateThresholdIsInclusiveAndLocalToEachSeason() {
            val repeated = files("B.S01E01.mp4", "A.S01E01.mp4", "S01E02.mp4", "S01E03.mp4")
            val other = file("S02E01.mp4")
            assertTrue(EpisodeParser.parse(repeated + other).fallbackToNaturalOrder)
            val plan = EpisodeParser.parse(repeated + file("S01E04.mp4") + other)
            assertFalse(plan.fallbackToNaturalOrder)
            assertEquals(listOf("A.S01E01", "B.S01E01"), plan.items.take(2).map { it.displayLabel })
            assertEquals("第2季第1集", plan.items.last().displayLabel)
        }

        @Test fun nonPositiveNumbersForceFallbackEvenWhenMostFilesParse() {
            for (invalid in listOf("E00.mkv", "第-2集.mp4", "0.mp4", "-1.mp4", "S01E00.mkv")) {
                val plan = EpisodeParser.parse(files("Z.E01.mp4", "A.E02.mp4", invalid))
                assertTrue(invalid, plan.fallbackToNaturalOrder)
                assertNull(plan.items.single { it.entry.name == invalid }.episode)
                assertTrue(plan.items.all { it.shortName == it.displayLabel })
            }
        }

        @Test fun shortNamesRemoveTechnicalTagsAndAvoidExistingSuffixes() {
            val entries = files("[Fansub] 星海 [1080p][A12BC345].mkv", "[Fansub] 星海 (1).mp4",
                "[Fansub] 星海.WEB-DL.2160p.x265.10bit.mkv", "[Fansub] 星海.H.264.mkv")
            val plan = EpisodeParser.parse(entries)
            val labels = plan.items.map { it.displayLabel }
            assertEquals(4, labels.toSet().size)
            assertTrue(labels.all { it.matches(Regex("""\[Fansub] 星海 \([0-9]+\)""")) })
            assertEquals(labels, EpisodeParser.parse(entries.reversed()).items.map { it.displayLabel })
        }

        @Test fun naturalOrderUsesOriginalNameThenIdForTies() {
            val entries = listOf(file("cut10.mkv"), file("cut2.mkv", fid = "z"), file("cut02.mkv"),
                file("cut2.mkv", fid = "a"), file("cut９９９９９９９９９９９９９９９９９９９９.mkv", fid = "big"))
            for (order in listOf(entries, entries.reversed())) {
                val plan = EpisodeParser.parse(order)
                assertEquals(listOf("cut02.mkv", "a", "z", "cut10.mkv", "big"), plan.items.map { it.entry.fid })
                assertEquals(entries.size, plan.items.map { it.shortName }.toSet().size)
            }
        }

        @Test fun emptySeriesHasNoInventedEpisodes() {
            val series = SourceResolver.resolveSeries(files("cover.jpg", "E01.ass", "info.nfo"))
            assertEquals(0, series.plan.candidateCount)
            assertFalse(series.hasDeepSubfolders)
        }
    }

    class DirectoryPaging {
        private val target = folder("剧集")

        @Test fun findsFolderAtPosition51AndStopsImmediately() = runTest {
            val drive = DirectoryDrive { page ->
                when (page) {
                    1 -> Page(List(49) { folder("other$it") } + file("剧集"), true)
                    2 -> Page(listOf(target), true)
                    else -> error("read past target")
                }
            }
            val result = SourceResolver.findDirectory(drive, target.name) as DirectoryLookup.Found
            assertSame(target, result.folder)
            assertEquals(listOf(1, 2), drive.requests)
        }

        @Test fun filteredPageAdvancesButRepeatedRawIdsStop() = runTest {
            val filtered = Page(emptyList(), true, listOf("subtitle", "poster"))
            val success = DirectoryDrive { page ->
                when (page) {
                    1 -> Page(listOf(folder("other")), true)
                    2 -> filtered
                    else -> Page(listOf(target), false)
                }
            }
            assertTrue(SourceResolver.findDirectory(success, target.name) is DirectoryLookup.Found)
            assertEquals(listOf(1, 2, 3), success.requests)
            val repeated = DirectoryDrive { filtered }
            val stopped = SourceResolver.findDirectory(repeated, target.name) as DirectoryLookup.Interrupted
            assertEquals(Issue.REPEAT, stopped.issue)
            assertEquals(2, stopped.resumePage)
            assertEquals(filtered.rawFids.toSet(), stopped.seenRawFids)
            assertEquals(listOf(1, 2), repeated.requests)
        }

        @Test fun failedSecondPageKeepsFoldersAndRawIdsForRetry() = runTest {
            val first = folder("first")
            var failOnce = true
            val drive = DirectoryDrive("root") { page ->
                if (page == 1) Page(listOf(first, file("v.mp4")), true, listOf(first.fid, "v.mp4", "poster"))
                else if (failOnce) {
                    failOnce = false
                    throw CloudError(Issue.NETWORK)
                } else Page(listOf(first, target), false)
            }
            val partial = SourceResolver.findDirectory(drive, target.name, "root") as DirectoryLookup.Interrupted
            assertEquals(Issue.NETWORK, partial.issue)
            assertEquals(listOf(first), partial.loadedFolders)
            assertEquals(setOf(first.fid, "v.mp4", "poster"), partial.seenRawFids)
            assertEquals(2, partial.resumePage)
            val resumed = SourceResolver.findDirectory(drive, target.name, "root", partial.resumePage,
                partial.loadedFolders, partial.seenRawFids) as DirectoryLookup.Found
            assertSame(target, resumed.folder)
            assertEquals(listOf(1, 2, 2), drive.requests)
        }

        @Test fun pageBudgetCannotTurnPartialResultsIntoNotFound() = runTest {
            val drive = DirectoryDrive { page -> Page(listOf(folder("p$page")), page < 3) }
            val partial = SourceResolver.findDirectory(drive, target.name, maxPages = 2) as DirectoryLookup.Interrupted
            assertEquals(3, partial.resumePage)
            assertEquals(listOf(1, 2), drive.requests)
            val absent = SourceResolver.findDirectory(drive, target.name, startPage = partial.resumePage,
                initialFolders = partial.loadedFolders, initialSeenRawFids = partial.seenRawFids)
            assertEquals(3, (absent as DirectoryLookup.NotFound).loadedFolders.size)
            assertEquals(listOf(1, 2, 3), drive.requests)
        }

        @Test fun retryChecksEarlierFoldersAndRawIdsBeforeAdvancing() = runTest {
            val drive = DirectoryDrive { Page(emptyList(), true, listOf("poster")) }
            val hit = SourceResolver.findDirectory(drive, target.name, startPage = 2, initialFolders = listOf(target))
            assertSame(target, (hit as DirectoryLookup.Found).folder)
            assertTrue(drive.requests.isEmpty())
            val repeated = SourceResolver.findDirectory(drive, target.name, startPage = 2,
                initialSeenRawFids = setOf("poster")) as DirectoryLookup.Interrupted
            assertEquals(Issue.REPEAT, repeated.issue)
            assertEquals(listOf(2), drive.requests)
        }

        @Test fun emptyPageWithoutRawProgressStopsTheListing() = runTest {
            val drive = DirectoryDrive { Page(emptyList(), true) }
            val listing = SourceResolver.listDirectoryEntries(drive, "0")
            assertEquals(Issue.REPEAT, listing.interrupted?.issue)
            assertEquals(1, listing.resumePage)
            assertEquals(listOf(1), drive.requests)
        }

        @Test fun listingReadsOnlyOneLevelAndDeduplicatesBeforeResolvingSeries() = runTest {
            val first = file("S02E01.mkv")
            val third = file("S02E03.mkv")
            val nested = folder("nested")
            val drive = DirectoryDrive(target.fid) { page ->
                when (page) {
                    1 -> Page(listOf(third, nested, file("poster.jpg")), true)
                    2 -> Page(emptyList(), true, listOf("subtitle"))
                    else -> Page(listOf(third, first, nested), false)
                }
            }
            val listing = SourceResolver.listDirectoryEntries(drive, target.fid)
            assertEquals(listOf(1, 2, 3), drive.requests)
            assertNull(listing.interrupted)
            assertEquals(listOf(third, first), listing.entries)
            assertEquals(listOf(nested), listing.subfolders)
            assertTrue(listing.hasDeepSubfolders)
            val series = SourceResolver.resolveSeries(listing.entries, listing.subfolders)
            assertTrue(series.hasDeepSubfolders)
            assertEquals(listOf(1, 3), series.plan.items.map { it.episode })
        }

        @Test fun listingDistinguishesEmptyInterruptedAndCancelled() = runTest {
            val empty = SourceResolver.listDirectoryEntries(DirectoryDrive { Page(emptyList(), false) }, "0")
            assertTrue(empty.entries.isEmpty())
            assertFalse(empty.hasDeepSubfolders)
            assertNull(empty.interrupted)
            val failure = CloudError(Issue.TIMEOUT)
            val first = file("1.mp4")
            val drive = DirectoryDrive { if (it == 1) Page(listOf(first), true) else throw failure }
            val partial = SourceResolver.listDirectoryEntries(drive, "0")
            assertSame(failure, partial.interrupted)
            assertEquals(listOf(first), partial.entries)
            assertEquals(setOf(first.fid), partial.seenRawFids)
            assertEquals(2, partial.resumePage)
            val cancelled = CancellationException("cancelled")
            val result = runCatching { SourceResolver.findDirectory(DirectoryDrive { throw cancelled }, "x") }
            assertSame(cancelled, result.exceptionOrNull())
        }
    }

    class MovieSelection {
        private val movie = folder("电影")
        private val main = file("电影.正片.mp4", 10)
        private val version = file("电影.4K.mkv", 100)
        private val trailer = file("电影.TRAILER.mp4", 200)

        private fun resolve(children: List<Entry>, last: String? = null) =
            SourceResolver.resolveMovie(movie, children, last) as ResolvedSource.MovieFolder

        @Test fun singleFileStaysOneSourceRegardlessOfQuality() {
            val result = SourceResolver.resolveMovie(version) as ResolvedSource.SingleFile
            assertSame(version, result.entry)
        }

        @Test fun separatesExtrasAndMarksOnlyDirectFeatures() {
            val keywords = listOf("预告", "Trailer", "TEASER", "preview", "花絮", "幕后", "特辑",
                "making", "featurette", "Extra", "bonus", "SAMPLE", "样片", "clip", "删减", "彩蛋", "PV")
            val extras = keywords.map { file("电影.$it.mkv", 1000) }
            val other = file("HappyPVideo.mp4")
            val result = resolve(extras + listOf(main, version, other, folder("正片.mkv"), file("电影.srt")))
            assertEquals(extras, result.extras)
            assertEquals(listOf(version, main, other), result.features)
            assertEquals(listOf(main), result.explicitFeatures)
            assertSame(main, result.recommended)
            assertFalse(result.ambiguous)
            assertTrue(result.hasDeepSubfolders)
        }

        @Test fun previousFeatureOrExtraWinsAndMissingFileRequiresReselection() {
            val children = listOf(version, main, trailer)
            for (last in listOf(version, trailer)) {
                val result = resolve(children, last.fid)
                assertSame(last, result.recommended)
                assertFalse(result.lastFileMissing)
                assertFalse(result.ambiguous)
            }
            val missing = resolve(children, "removed")
            assertTrue(missing.lastFileMissing)
            assertNull(missing.recommended)
        }

        @Test fun uniqueMarkerOrOnlyFeatureWinsWithoutSizeInformation() {
            for (marker in listOf("正片", "FEATURE", "完整版", "主片")) {
                val marked = file("movie.$marker.mp4")
                assertSame(marked, resolve(listOf(marked, version)).recommended)
            }
            val only = file("movie.mkv")
            assertSame(only, resolve(listOf(trailer, only)).recommended)
            assertNull(resolve(listOf(trailer)).recommended)
            assertNull(resolve(emptyList()).recommended)
        }

        @Test fun sizeMustBeCompleteAndAtLeastOneAndAHalfTimesRunnerUp() {
            for (sizes in listOf(listOf(149L, 100L), listOf(4L, 3L), listOf(100L, 10L, 0L),
                listOf(100L, -1L), listOf(Long.MAX_VALUE, Long.MAX_VALUE - 1))) {
                val result = resolve(sizes.mapIndexed { i, bytes -> file("v$i.mp4", bytes) })
                assertTrue(result.ambiguous)
                assertNull(result.recommended)
            }
            val largest = file("movie.mkv", 150)
            val result = resolve(listOf(trailer, version, largest, file("movie.avi", 80)))
            assertSame(largest, result.recommended)
            assertFalse(result.ambiguous)
            assertFalse(result.hasDeepSubfolders)
            assertTrue(resolve(listOf(main, file("movie.主片.mkv", 10))).ambiguous)
        }
    }
}
