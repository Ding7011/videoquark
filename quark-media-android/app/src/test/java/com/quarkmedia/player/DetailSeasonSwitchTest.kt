package com.quarkmedia.player

import com.quarkmedia.player.data.local.*
import com.quarkmedia.player.domain.*
import com.quarkmedia.player.ui.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class DetailSeasonSwitchTest {
    private val scope = SessionScope(AccountKey("account"), 1)
    private fun season(n: Int) = LibraryItemEntity(
        accountId = requireNotNull(scope.accountId), mediaType = MediaType.TV, dirFid = "root$n",
        fid = "folder$n", title = "故事 第$n 季", rawName = "Story S0$n", folder = true,
        fileType = 0, sizeBytes = 0, updatedAt = 10L, syncBatchId = 1, tmdbId = "88",
        tmdbMatched = true, seasonNumber = n, workId = "s$n", sourceKey = "src$n", posterUrl = "poster$n"
    )
    private val rows = listOf(season(1), season(2))
    private fun page(id: String) = DetailSource(ResolvedSource.SingleFile(Entry(id, id, false)))

    @Test fun delayedResultsCannotOpenOrReplaceAnotherSelection() = runTest {
        val state = SeasonSwitch(scope, "s1")
        val opened = mutableListOf<String>()
        fun request(id: String, wait: Long) {
            val token = state.begin(id, null)
            launch {
                delay(wait)
                if (state.publish(token, true, page("$id-$wait"))) opened += "$id-$wait"
            }
        }
        request("s1", 300)
        request("s2", 200)
        request("s1", 100)
        delay(400)
        assertEquals(listOf("s1-100"), opened)
        assertEquals("s1-100", state.resolved.value.items.single().fid)
        assertFalse(state.publish(state.token, false, page("old-session")))
    }

    @Test fun failedLoadKeepsSeasonListAndCanRetryOrSwitchBack() {
        val state = SeasonSwitch(scope, "s1")
        state.slots.value = seasonSlots(rows, rows.first(), true)
        val failed = state.begin("s2", "episode")
        assertTrue(state.publish(failed, true, DetailSource(error = Issue.NETWORK)))
        assertEquals(Issue.NETWORK, state.resolved.value.issue)
        assertEquals("s2", state.activeWorkId.value)
        assertEquals(2, state.slots.value.size)
        val retry = state.begin("s2", failed.fileAnchor)
        assertTrue(state.publish(retry, true, page("episode")))
        assertNull(state.resolved.value.issue)
        assertFalse(state.publish(failed, true, DetailSource(error = Issue.MISSING)))
        assertTrue(state.publish(state.begin("s1", null), true, page("first")))
        assertEquals("first", state.resolved.value.items.single().fid)
        assertEquals(1, seasonSlots(rows, rows.last().copy(groupHidden = true), true).size)
        assertEquals(1, seasonSlots(rows, rows.first(), false).size)
    }

    @Test fun saverUsesCurrentFileButLiveRouteRetainsEntryIdentity() {
        val entry = (rows.first().detail() as AppRoute.TvDetail).copy(fromSeriesGroup = true)
        val nav = Navigation(secondary = entry, owner = scope.accountId,
            restoreAnchor = rows.last().detail("e5") as AppRoute.TvDetail)
        val saved = nav.pageToSave as AppRoute.TvDetail
        assertSame(entry, nav.current)
        assertEquals(rows.last().detail("e5"), restoredDetail(nav.tab, saved.folder, saved.seasonNumber, saved.savedFields()::get))
        assertNull(nav.forSession(SessionScope(AccountKey("other"), 2)).secondary)
        assertNull(nav.forSession(SessionScope(AccountKey("other"), 2)).restoreAnchor)
    }

    @Test fun visibleGroupExpandsOnceAndFilteredShelvesExposeIndividualMembers() {
        val controller = LibraryShelfController()
        controller.receiveLibrary(rows)
        fun cards(): List<LibraryDisplayCard> {
            controller.current.project(MediaType.TV, controller.filterFlow.value, controller.results != null, emptySet(), true)
            return controller.current.cards
        }
        val grouped = cards()
        val key = grouped.single().cardKey
        assertEquals(listOf("s1", "s2"), expandVisibleCards(grouped, listOf(key, key, "unknown")))
        controller.updateFilter(LibraryFilterState(selectedSourceKey = "src2"), true)
        assertEquals("work:s2", cards().single().cardKey)
        controller.showAll()
        controller.changeKeyword("故事")
        controller.current.receive(LibraryFilterEngine.apply(rows, "故事", LibraryFilterState()))
        assertTrue(cards().size == 2 && cards().all { it is LibraryDisplayCard.SingleWork })
    }
}
