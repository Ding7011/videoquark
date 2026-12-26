package com.quarkmedia.player

import com.quarkmedia.player.data.local.LibraryItemEntity
import com.quarkmedia.player.data.local.MediaSourceEntity
import com.quarkmedia.player.data.local.MediaType.MOVIE
import com.quarkmedia.player.data.local.MediaType.TV
import com.quarkmedia.player.data.local.SourceModeHint
import com.quarkmedia.player.domain.*
import com.quarkmedia.player.ui.LibraryShelfController
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class LibraryFilterTest {
    private fun item(
        workId: String,
        title: String,
        rawName: String = title,
        mediaType: String = MOVIE,
        sourceKey: String = "src:1",
        genreIds: String = "",
        regionCodes: String = "",
        year: String? = null,
        rating: String? = null,
        tmdbMatched: Boolean = true,
        updatedAt: Long = 100L
    ) = LibraryItemEntity(
        accountId = "acc",
        mediaType = mediaType,
        dirFid = "dir",
        fid = workId,
        title = title,
        rawName = rawName,
        folder = false,
        fileType = 1,
        sizeBytes = 1000L,
        updatedAt = updatedAt,
        syncBatchId = 1L,
        year = year,
        rating = rating,
        tmdbMatched = tmdbMatched,
        workId = workId,
        sourceKey = sourceKey,
        genreIds = genreIds,
        regionCodes = regionCodes
    )

    @Test fun multiGenreUnionCrossDimensionIntersectionAndDeduplication() {
        val jpMystery = item("w1", "白夜行", genreIds = "9648,80", regionCodes = "JP", year = "2020", rating = "8.0")
        val jpSciFi = item("w2", "攻壳", genreIds = "878,16", regionCodes = "JP", year = "2022", rating = "9.1")
        val usCrime = item("w3", "教父", genreIds = "80,18", regionCodes = "US", year = "1972", rating = "9.2")
        val coProd = item("w4", "合拍片", genreIds = "9648", regionCodes = "CN,JP", year = "2024", rating = "7.9")
        val all = listOf(jpMystery, jpMystery, jpSciFi, usCrime, coProd)

        // Genre union (9648 OR 80) AND region JP AND rating >= 8 (8.0 included, 7.9 excluded).
        val filter = LibraryFilterState(
            selectedGenreIds = setOf(9648, 80),
            selectedRegion = "JP",
            minRating = 8
        )
        assertEquals(3, filter.activeDimensionCount) // multi-genre counts as 1 dimension
        val result = LibraryFilterEngine.apply(all, "", filter)
        assertEquals(listOf("w1"), result.map { it.workId })
        assertEquals(result.size, LibraryFilterEngine.countMatches(all, "", filter))

        // Co-production appears in both CN and JP filters without duplicating across genres.
        val jpOnly = LibraryFilterEngine.apply(all, "", LibraryFilterState(selectedRegion = "JP"))
        assertEquals(setOf("w1", "w2", "w4"), jpOnly.map { it.workId }.toSet())
        val cnOnly = LibraryFilterEngine.apply(all, "", LibraryFilterState(selectedRegion = "CN"))
        assertEquals(listOf("w4"), cnOnly.map { it.workId })
    }

    @Test fun keywordMatchesLiteralWildcardsAndCombinesWithFilters() {
        val percent = item("w1", "100% 恋爱", rawName = "100%_love.mp4", genreIds = "10749", year = "2023")
        val underscore = item("w2", "普通片", rawName = "plain_file.mp4", genreIds = "10749", year = "2023")
        val all = listOf(percent, underscore)

        assertEquals(listOf("w1"), LibraryFilterEngine.apply(all, "100%", LibraryFilterState()).map { it.workId })
        assertEquals(listOf("w1"), LibraryFilterEngine.apply(all, "%_", LibraryFilterState()).map { it.workId })
        assertEquals(listOf("w2"), LibraryFilterEngine.apply(all, "plain_file", LibraryFilterState()).map { it.workId })
    }

    @Test fun exactYearAndDecadeBoundsAndUnmatchedAndSourceFilters() {
        val y2019 = item("w19", "旧片", year = "2019", sourceKey = "src:a", tmdbMatched = true)
        val y2020 = item("w20", "二零二零", year = "2020", sourceKey = "src:a", tmdbMatched = true)
        val y2029 = item("w29", "二零二九", year = "2029", sourceKey = "src:b", tmdbMatched = false)
        val unknown = item("w0", "未知年份", year = null, sourceKey = "src:b", tmdbMatched = false)
        val all = listOf(y2019, y2020, y2029, unknown)

        val decade2020 = LibraryFilterEngine.apply(all, "", LibraryFilterState(selectedYear = YearFilter.Decade(2020)))
        assertEquals(setOf("w20", "w29"), decade2020.map { it.workId }.toSet())

        val exact2020 = LibraryFilterEngine.apply(all, "", LibraryFilterState(selectedYear = YearFilter.Exact(2020)))
        assertEquals(listOf("w20"), exact2020.map { it.workId })

        val unmatchedSrcB = LibraryFilterEngine.apply(
            all, "", LibraryFilterState(selectedSourceKey = "src:b", matchFilter = MatchFilter.UNMATCHED)
        )
        assertEquals(setOf("w29", "w0"), unmatchedSrcB.map { it.workId }.toSet())
    }

    @Test fun numericRatingTenBeatsNinePointNineUnknownsLastAndStableTieBreakers() {
        val r10 = item("w10", "十分", rating = "10.0", year = "2020", updatedAt = 10L)
        val r99 = item("w99", "九点九", rating = "9.9", year = "2024", updatedAt = 50L)
        val r8a = item("w8a", "八分甲", rating = "8.0", year = "2022", updatedAt = 30L)
        val r8b = item("w8b", "八分乙", rating = "8.0", year = "2022", updatedAt = 30L)
        val rNull = item("wNull", "无评分", rating = null, year = null, updatedAt = 999L)
        val all = listOf(rNull, r8b, r99, r8a, r10)

        assertEquals(
            listOf("w10", "w99", "w8a", "w8b", "wNull"),
            LibraryFilterEngine.apply(all, "", LibraryFilterState(sortBy = LibrarySort.RATING)).map { it.workId }
        )
        assertEquals(
            listOf("w99", "w8a", "w8b", "w10", "wNull"),
            LibraryFilterEngine.apply(all, "", LibraryFilterState(sortBy = LibrarySort.YEAR)).map { it.workId }
        )
        assertEquals(
            listOf("wNull", "w99", "w8a", "w8b", "w10"),
            LibraryFilterEngine.apply(all, "", LibraryFilterState(sortBy = LibrarySort.UPDATED)).map { it.workId }
        )
    }

    @Test fun facetsReflectFullLibraryAndDynamicRecentFiveYearsAndDecades() {
        val items = listOf(
            item("w1", "A", mediaType = TV, genreIds = "18,10765", regionCodes = "CN", year = "2026"),
            item("w2", "B", mediaType = TV, genreIds = "18", regionCodes = "JP", year = "2025"),
            item("w3", "C", mediaType = TV, genreIds = "16", regionCodes = "JP", year = "2024"),
            item("w4", "D", mediaType = TV, genreIds = "16", regionCodes = "US", year = "2023"),
            item("w5", "E", mediaType = TV, genreIds = "16", regionCodes = "US", year = "2022"),
            item("w6", "F", mediaType = TV, genreIds = "35", regionCodes = "KR", year = "2018", tmdbMatched = false)
        )
        val sources = listOf(
            MediaSourceEntity("acc", "src:1", "r1", "追番", "追番", modeHint = SourceModeHint.AUTO, enabled = true),
            MediaSourceEntity("acc", "src:off", "r2", "停用", "停用", modeHint = SourceModeHint.AUTO, enabled = false)
        )
        val facets = LibraryFilterEngine.extractFacets(items, TV, sources)
        assertEquals(16, facets.genres.first().value) // Animation count = 3
        assertEquals(listOf(2026, 2025, 2024, 2023, 2022), facets.recentYears.map { it.value })
        assertEquals(listOf(2020, 2010), facets.decades.map { it.value })
        assertEquals(listOf("src:1"), facets.sources.map { it.value })
        assertEquals(1, facets.unmatchedCount)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun quickGenreFilterNeverSticksOnSkeletonUnderImmediateDispatcher() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val controller = LibraryShelfController(inlineFilterLimit = 0)
        val drama = item("w1", "狂飙", mediaType = TV, genreIds = "18", updatedAt = 300L)
        val anime = item("w2", "魔女之旅", mediaType = TV, genreIds = "16", updatedAt = 200L)
        val sciFi = item("w3", "三体", mediaType = TV, genreIds = "10765,18", updatedAt = 100L)
        controller.receiveLibrary(listOf(drama, anime, sciFi))

        var published = 0
        val job = backgroundScope.launch(dispatcher) {
            controller.watchFiltered(
                isCurrent = { true },
                computeDispatcher = dispatcher,
                onPublished = { published++ }
            )
        }

        // First quick-genre tap: results was null; must never stay stuck in searching=true.
        assertTrue(controller.updateFilter(LibraryFilterState(selectedGenreIds = setOf(18)), resetViewport = true))
        runCurrent()
        assertFalse(controller.searching)
        assertEquals(listOf("w1", "w3"), controller.current.displayed.map { it.workId })
        assertTrue(published >= 1)

        // Second quick-genre tap: replaces shelf; must compute against new shelf, not drop results.
        assertTrue(controller.updateFilter(LibraryFilterState(selectedGenreIds = setOf(16)), resetViewport = true))
        runCurrent()
        assertFalse(controller.searching)
        assertEquals(listOf("w2"), controller.current.displayed.map { it.workId })

        // Re-applying identical filter from the panel must be a no-op and never wipe results to skeleton.
        assertFalse(controller.updateFilter(LibraryFilterState(selectedGenreIds = setOf(16)), resetViewport = true))
        assertFalse(controller.searching)
        assertEquals(listOf("w2"), controller.current.displayed.map { it.workId })

        // Typing a keyword and clearing it back to empty while genre filter remains active.
        assertTrue(controller.changeKeyword("魔女"))
        advanceTimeBy(200)
        runCurrent()
        assertFalse(controller.searching)
        assertEquals(listOf("w2"), controller.current.displayed.map { it.workId })

        assertTrue(controller.changeKeyword(""))
        runCurrent()
        assertFalse(controller.searching)
        assertEquals(listOf("w2"), controller.current.displayed.map { it.workId })

        // Clearing filters restores full library.
        assertTrue(controller.updateFilter(LibraryFilterState(), resetViewport = true))
        assertNull(controller.results)
        assertFalse(controller.searching)
        assertEquals(listOf("w1", "w2", "w3"), controller.current.displayed.map { it.workId })

        job.cancel()
    }

    @Test fun inlineFilterUpdatesImmediatelyWithoutSkeletonFlash() {
        val controller = LibraryShelfController()
        val drama = item("w1", "狂飙", mediaType = TV, genreIds = "18", updatedAt = 300L)
        val anime = item("w2", "魔女之旅", mediaType = TV, genreIds = "16", updatedAt = 200L)
        controller.receiveLibrary(listOf(drama, anime))

        // Even before watchFiltered runs, inline filter immediately populates displayed items.
        assertTrue(controller.updateFilter(LibraryFilterState(selectedGenreIds = setOf(18)), resetViewport = true))
        assertFalse(controller.searching)
        assertEquals(listOf("w1"), controller.current.displayed.map { it.workId })

        // Clearing back restores unfiltered list immediately.
        assertTrue(controller.updateFilter(LibraryFilterState(), resetViewport = true))
        assertFalse(controller.searching)
        assertEquals(listOf("w1", "w2"), controller.current.displayed.map { it.workId })
    }

    @Test fun toggleExclusiveGenreSwitchesBetweenGenresAndClearsOnSecondTap() {
        val initial = LibraryFilterState(selectedRegion = "JP", sortBy = LibrarySort.RATING)
        val animation = initial.toggleExclusiveGenre(16)
        assertEquals(setOf(16), animation.selectedGenreIds)
        assertEquals("JP", animation.selectedRegion)
        assertEquals(LibrarySort.RATING, animation.sortBy)

        // Tapping comedy deselects animation and selects only comedy.
        val comedy = animation.toggleExclusiveGenre(35)
        assertEquals(setOf(35), comedy.selectedGenreIds)

        // Tapping comedy again clears genre selection back to "all".
        val cleared = comedy.toggleExclusiveGenre(35)
        assertTrue(cleared.selectedGenreIds.isEmpty())
    }
}
