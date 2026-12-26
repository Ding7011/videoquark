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
        class Sample(val title: String, val input: List<Entry>, val expectedIndices: List<Int>) {
            override fun toString() = title
        }

        companion object {
            @JvmStatic
            @Parameterized.Parameters(name = "{0}")
            fun samples() = listOf(
                Sample("bare numbers", files("10.mp4", "1.mp4", "2.mp4"), listOf(1, 2, 0)),
                Sample(
                    "seasons and gaps do not affect numbering",
                    files("Show.S02E03.mkv", "Show.S01E01.mkv", "Show.S02E01.mkv"),
                    listOf(1, 2, 0)
                ),
                Sample(
                    "title sorts before embedded episode markers",
                    files("Z.S01E01.mp4", "A.S02E03.mp4", "B.S01E01.mp4", "C.mkv"),
                    listOf(1, 2, 3, 0)
                ),
                Sample("offset episodes", files("E14.mp4", "E13.mp4"), listOf(1, 0)),
                Sample(
                    "zero, negative, year and unnumbered titles",
                    files("第-2集.mkv", "E14.mp4", "无编号.mp4", "0.mp4", "E00.mkv", "2023.mp4",
                        "E13.mp4", "Bonus.mkv"),
                    listOf(3, 5, 7, 4, 6, 1, 2, 0)
                ),
                Sample("Chinese labels", files("第10集.mp4", "第2集.mp4", "第１集.mp4"), listOf(2, 1, 0)),
                Sample("mixed case", files("EP10.mp4", "ep02.MKV", "Ep1.mp4"), listOf(2, 1, 0)),
                Sample(
                    "full-width punctuation and digits",
                    files("Show.10.mkv", "show．２.mp4", "show.１.mkv"),
                    listOf(2, 1, 0)
                ),
                Sample(
                    "digit runs beyond Long range",
                    files("cut100000000000000000000.mkv", "cut99999999999999999999.mkv",
                        "cut92233720368547758080.mkv", "cut9.mkv"),
                    listOf(3, 2, 1, 0)
                ),
                Sample(
                    "only videos in this directory",
                    files("10.mp4", "1.srt", "3.jpg", "2.mkv", "说明.txt") + folder("1.mp4"),
                    listOf(3, 0)
                ),
                Sample("no candidates", files("cover.jpg", "E01.ass", "info.nfo") + folder("1.mkv"), emptyList()),
                Sample("empty directory", emptyList(), emptyList()),
                Sample("blank stems", files(".mp4", "　.mkv"), listOf(0, 1))
            )
        }

        @Test fun parseCandidates() {
            val original = sample.input.toList()
            val plan = EpisodeParser.parse(sample.input)
            assertEquals(original, sample.input)
            assertFalse(plan.fallbackToNaturalOrder)
            assertEquals(sample.expectedIndices.size, plan.candidateCount)
            assertEquals(plan.candidateCount, plan.items.map { it.shortName }.toSet().size)
            plan.items.forEachIndexed { index, item ->
                assertSame(original[sample.expectedIndices[index]], item.entry)
                assertNull(item.season)
                assertEquals(index + 1, item.episode)
                assertEquals("第${index + 1}集", item.displayLabel)
                assertTrue(item.shortName.isNotBlank())
            }
        }
    }

    class ConfidenceAndLabels {
        @Test fun naturalOrderUsesOriginalNameThenIdForTies() {
            val entries = listOf(
                file("cut2.mp4", fid = "a"), file("cut2.mkv", fid = "z"), file("cut02.mkv"),
                file("cut2.mkv", fid = "b"), file("Cut2.mkv"), file("cut２.mkv"), file("cut10.mkv")
            )
            val expected = listOf("Cut2.mkv", "cut02.mkv", "b", "z", "a", "cut２.mkv", "cut10.mkv")
            for (order in listOf(entries, entries.reversed(), entries.shuffled(kotlin.random.Random(42)))) {
                val plan = EpisodeParser.parse(order)
                assertFalse(plan.fallbackToNaturalOrder)
                assertEquals(expected, plan.items.map { it.entry.fid })
                assertEquals((1..entries.size).toList(), plan.items.map { it.episode })
                assertEquals(entries.size, plan.items.map { it.shortName }.toSet().size)
            }
        }

        @Test fun shortNamesRemoveTechnicalTagsAndChecksums() {
            val entries = files("[Fansub] 星海 [1080p][A12BC345].mkv", "[Fansub] 星海.WEB-DL.2160p.x265.10bit.mkv")
            val plan = EpisodeParser.parse(entries)
            assertEquals(listOf("[Fansub] 星海 (1)", "[Fansub] 星海 (2)"), plan.items.map { it.shortName })
            assertEquals(listOf("第1集", "第2集"), plan.items.map { it.displayLabel })
        }

        @Test fun duplicateShortNamesSkipExistingSuffixes() {
            val entries = files("星海.H.264.mkv", "星海 (1).mp4", "星海.HEVC.mkv")
            for (order in listOf(entries, entries.reversed())) {
                val plan = EpisodeParser.parse(order)
                assertEquals(listOf("星海 (1)", "星海 (2)", "星海 (3)"), plan.items.map { it.shortName })
                assertEquals(listOf("第1集", "第2集", "第3集"), plan.items.map { it.displayLabel })
            }
        }

        @Test fun emptySeriesHasNoInventedEpisodes() {
            val series = SourceResolver.resolveSeries(files("cover.jpg", "E01.ass", "info.nfo"))
            assertEquals(0, series.plan.candidateCount)
            assertFalse(series.plan.fallbackToNaturalOrder)
            assertFalse(series.hasDeepSubfolders)
        }

        @Test fun filtersFakeAdPlaceholdersWhileKeepingRealEpisodesAndMiniDramas() {
            val mb = 1024L * 1024L
            val entries = listOf(
                file("【更多电视剧集下载请访问 www.DDHDTV.com】【更多剧集打包下载请访问 www.DDHDTV.com】.MKV", bytes = 128L, fid = "ad1"),
                file("00_空文件占位.mp4", bytes = 0L, fid = "zero"),
                file("01_微小假视频.mkv", bytes = 512 * 1024L, fid = "tiny"),
                file("宣传_请访问防失联.mp4", bytes = 12 * mb, fid = "bumper"),
                file("[更多资源请访问www.example.com]归路.01.mp4", bytes = 520 * mb, fid = "ep1"),
                file("归路.02.mp4", bytes = 540 * mb, fid = "ep2"),
                file("归路.03.mp4", bytes = 510 * mb, fid = "ep3")
            )
            val plan = EpisodeParser.parse(entries)
            assertEquals(listOf("ep1", "ep2", "ep3"), plan.items.map { it.entry.fid })
            assertEquals(listOf(1, 2, 3), plan.items.map { it.episode })
            assertEquals(listOf("第1集", "第2集", "第3集"), plan.items.map { it.displayLabel })

            // Short mini-dramas whose real episodes are all small (~8 MB) must not be dropped.
            val miniDrama = listOf(
                file("短剧.01.mp4", bytes = 8 * mb, fid = "m1"),
                file("短剧.02.mp4", bytes = 7 * mb, fid = "m2"),
                file("短剧.03.mp4", bytes = 9 * mb, fid = "m3")
            )
            assertEquals(listOf("m1", "m2", "m3"), EpisodeParser.parse(miniDrama).items.map { it.entry.fid })

            // Pure ad placeholder is filtered even when file size is unknown (0).
            val unknownSize = listOf(
                file("【更多电视剧集下载请访问 www.DDHDTV.com】.MKV", bytes = 0L, fid = "adOnly"),
                file("归路.01.mp4", bytes = 0L, fid = "real1")
            )
            assertEquals(listOf("real1"), EpisodeParser.parse(unknownSize).items.map { it.entry.fid })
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
            assertEquals(listOf(first, third), series.plan.items.map { it.entry })
            assertEquals(listOf(1, 2), series.plan.items.map { it.episode })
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

    class GroupedEpisodes {
        @Test fun versionsShareOneSlotAndPlaybackAdvancesToTheSecondEpisode() {
            val hd = file("E01.1080P.mkv", 100, "hd")
            val uhd = file("E01.4K.mkv", 200, "uhd")
            val next = file("E02.1080P.mkv", 120, "next")
            val entries = listOf(next, uhd, hd, file("关注公众号.mp4", 1), folder("E03.mp4"))
            val keys = mapOf("hd" to "ep:1", "uhd" to "ep:1", "next" to "ep:2")
            val plan = EpisodeParser.parseGrouped(entries, keys, setOf("hd"))
            assertEquals(2, plan.candidateCount)
            assertEquals(listOf("第1集", "第2集"), plan.items.map { it.displayLabel })
            assertEquals(listOf(uhd, hd), plan.items[0].versions)
            assertEquals(listOf(hd, next), plan.items.map { it.entry })
            assertSame(uhd, EpisodeParser.parseGrouped(entries, keys).items.first().entry)
        }

        @Test fun earliestNaturalNameOrdersTheGroupAndBlankKeysStayIndependent() {
            val entries = files("E10.mp4", "E2.mp4", "E1.1080p.mp4", "Z.4K.mp4", "E9.mp4")
            val plan = EpisodeParser.parseGrouped(entries, mapOf("f0" to "", "f1" to " ",
                "f2" to "ep:1", "f3" to "ep:1"))
            assertEquals(listOf("f3", "f1", "f4", "f0"), plan.items.map { it.entry.fid })
            assertEquals(listOf(1, 2, 3, 4), plan.items.map { it.episode })
            assertEquals(5, EpisodeParser.parse(entries).candidateCount)
        }
    }
}
