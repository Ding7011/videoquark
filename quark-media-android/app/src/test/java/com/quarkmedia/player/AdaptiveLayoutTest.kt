package com.quarkmedia.player

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.quarkmedia.player.ui.SettingsLeaveController
import com.quarkmedia.player.ui.theme.AdaptiveLayout
import com.quarkmedia.player.ui.theme.DetailLayoutMode
import com.quarkmedia.player.ui.theme.InWindowMenuBounds
import com.quarkmedia.player.ui.theme.InWindowMenuInsets
import com.quarkmedia.player.ui.theme.InWindowMenuPanelSpec
import com.quarkmedia.player.ui.theme.InWindowMenuSwitchGroup
import com.quarkmedia.player.ui.theme.computeInWindowPanelConstraints
import com.quarkmedia.player.ui.theme.WindowWidthTier
import com.quarkmedia.player.ui.theme.computeInWindowMenuOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveLayoutTest {

    @Test
    fun tabletPickerIsExactly340DpAndClampedAtRightInset() {
        val anchor = InWindowMenuBounds(2400, 40, 2540, 136)
        val insets = InWindowMenuInsets(0, 24, 48, 32)
        val spec = InWindowMenuPanelSpec(targetWidthDp = 340.dp)
        val limits = Density(2f).computeInWindowPanelConstraints(spec, 2480, 1408, 0)
        assertEquals(680, limits.minWidth)
        assertEquals(680, limits.maxWidth)
        assertEquals(800, limits.maxHeight)
        val offset = computeInWindowMenuOffset(
            anchor, limits.maxWidth, limits.maxHeight, 2560, 1600, insets, 16, 8, spec.belowOnly
        )
        assertEquals(144, offset.y)
        assertEquals(2560 - 48 - 16, offset.x + limits.maxWidth)
    }

    @Test
    fun shortPickerShrinksBetweenCutoutsAndNeverMovesAboveAnchor() {
        val anchor = InWindowMenuBounds(300, 24, 370, 72)
        val insets = InWindowMenuInsets(48, 16, 40, 32)
        val spec = InWindowMenuPanelSpec(targetWidthDp = 340.dp)
        val limits = Density(1f).computeInWindowPanelConstraints(
            spec, 420 - 48 - 40 - 16, 360 - 32 - 8 - 76, 0
        )
        assertEquals(316, limits.minWidth)
        assertEquals(316, limits.maxWidth)
        assertEquals(244, limits.maxHeight)
        val offset = computeInWindowMenuOffset(
            anchor, limits.maxWidth, limits.maxHeight, 420, 360, insets, 8, 4, spec.belowOnly
        )
        assertEquals(IntOffset(56, 76), offset)
        assertEquals(320, offset.y + limits.maxHeight)
        assertEquals(12, Density(1f).computeInWindowPanelConstraints(spec, 316, 12, 250).maxHeight)
    }

    @Test
    fun moviePickerAllowsNaturalWidthWithinSafeRange() {
        val spec = InWindowMenuPanelSpec(maxWidthDp = 320.dp, maxHeightDp = 360.dp)
        for (room in listOf(150, 260, 640)) {
            val limits = Density(1f).computeInWindowPanelConstraints(spec, room, 500, 0)
            assertEquals(minOf(180, room), limits.minWidth)
            assertEquals(minOf(320, room), limits.maxWidth)
            assertEquals(360, limits.maxHeight)
        }
    }

    @Test
    fun allSixMenuSwitchesActivateOnlyTheOtherAnchor() {
        val group = InWindowMenuSwitchGroup()
        val activations = mutableListOf<Int>()
        for (id in 0..2) {
            group.register(id, { Rect(id * 80f, 0f, id * 80f + 64f, 48f) }) { activations.add(id) }
        }
        for (from in 0..2) {
            assertNull(group.findSwitchTarget(72f, 24f, from))
            for (to in 0..2) {
                val target = group.findSwitchTarget(to * 80f + 32f, 24f, from)
                assertTrue(activations.isEmpty())
                if (from == to) {
                    assertNull(target)
                } else {
                    requireNotNull(target).activate()
                    assertEquals(listOf(to), activations)
                    activations.clear()
                }
            }
        }
        group.unregister(1)
        assertNull(group.findSwitchTarget(112f, 24f, 0))
    }


    @Test
    fun widthTierAndNavigationRailBreakpoints() {
        assertEquals(WindowWidthTier.Compact, AdaptiveLayout.widthTier(360.dp))
        assertEquals(WindowWidthTier.Compact, AdaptiveLayout.widthTier(412.dp))
        assertEquals(WindowWidthTier.Compact, AdaptiveLayout.widthTier(599.dp))
        assertFalse(AdaptiveLayout.useNavigationRail(599.dp))

        assertEquals(WindowWidthTier.Medium, AdaptiveLayout.widthTier(600.dp))
        assertEquals(WindowWidthTier.Medium, AdaptiveLayout.widthTier(640.dp))
        assertEquals(WindowWidthTier.Medium, AdaptiveLayout.widthTier(800.dp))
        assertEquals(WindowWidthTier.Medium, AdaptiveLayout.widthTier(839.dp))
        assertTrue(AdaptiveLayout.useNavigationRail(600.dp))

        assertEquals(WindowWidthTier.Expanded, AdaptiveLayout.widthTier(840.dp))
        assertEquals(WindowWidthTier.Expanded, AdaptiveLayout.widthTier(853.dp))
        assertEquals(WindowWidthTier.Expanded, AdaptiveLayout.widthTier(1024.dp))
        assertEquals(WindowWidthTier.Expanded, AdaptiveLayout.widthTier(1280.dp))
        assertTrue(AdaptiveLayout.useNavigationRail(1280.dp))
    }

    @Test
    fun detailLayoutModeCovers16By10Tablets() {
        // 2560x1600 @ 2.0x -> 1280x800 landscape & 800x1280 portrait
        assertEquals(
            DetailLayoutMode.TabletSplitSidebar,
            AdaptiveLayout.detailLayoutMode(1280.dp, 800.dp, hasMultipleItems = true)
        )
        assertEquals(
            DetailLayoutMode.TabletCenteredSingle,
            AdaptiveLayout.detailLayoutMode(1280.dp, 800.dp, hasMultipleItems = false)
        )
        assertEquals(
            DetailLayoutMode.TabletPortrait,
            AdaptiveLayout.detailLayoutMode(800.dp, 1280.dp, hasMultipleItems = true)
        )
        assertEquals(
            DetailLayoutMode.TabletPortrait,
            AdaptiveLayout.detailLayoutMode(800.dp, 1280.dp, hasMultipleItems = false)
        )

        // 2560x1600 @ 2.5x -> 1024x640 landscape & 640x1024 portrait
        assertEquals(
            DetailLayoutMode.TabletSplitSidebar,
            AdaptiveLayout.detailLayoutMode(1024.dp, 640.dp, hasMultipleItems = true)
        )
        assertEquals(
            DetailLayoutMode.TabletCenteredSingle,
            AdaptiveLayout.detailLayoutMode(1024.dp, 640.dp, hasMultipleItems = false)
        )
        assertEquals(
            DetailLayoutMode.TabletPortrait,
            AdaptiveLayout.detailLayoutMode(640.dp, 1024.dp, hasMultipleItems = true)
        )
    }

    @Test
    fun detailLayoutModeCovers3By2TabletsWithoutPortraitMisclassification() {
        // 3:2 landscape -> split or centered
        assertEquals(
            DetailLayoutMode.TabletSplitSidebar,
            AdaptiveLayout.detailLayoutMode(1280.dp, 853.dp, hasMultipleItems = true)
        )
        assertEquals(
            DetailLayoutMode.TabletCenteredSingle,
            AdaptiveLayout.detailLayoutMode(1280.dp, 853.dp, hasMultipleItems = false)
        )
        assertEquals(
            DetailLayoutMode.TabletSplitSidebar,
            AdaptiveLayout.detailLayoutMode(1200.dp, 800.dp, hasMultipleItems = true)
        )
        assertEquals(
            DetailLayoutMode.TabletSplitSidebar,
            AdaptiveLayout.detailLayoutMode(1066.dp, 711.dp, hasMultipleItems = true)
        )

        // Large 3:2 portrait (853x1280 >= 840dp wide) MUST stay TabletPortrait, never split sidebar
        assertEquals(
            DetailLayoutMode.TabletPortrait,
            AdaptiveLayout.detailLayoutMode(853.dp, 1280.dp, hasMultipleItems = true)
        )
        assertEquals(
            DetailLayoutMode.TabletPortrait,
            AdaptiveLayout.detailLayoutMode(853.dp, 1280.dp, hasMultipleItems = false)
        )
        assertEquals(
            DetailLayoutMode.TabletPortrait,
            AdaptiveLayout.detailLayoutMode(800.dp, 1200.dp, hasMultipleItems = true)
        )
        assertEquals(
            DetailLayoutMode.TabletPortrait,
            AdaptiveLayout.detailLayoutMode(711.dp, 1066.dp, hasMultipleItems = true)
        )
    }

    @Test
    fun detailLayoutModeCoversPhonesAndSplitScreenWindows() {
        // Phone portrait stays CompactStacked
        assertEquals(
            DetailLayoutMode.CompactStacked,
            AdaptiveLayout.detailLayoutMode(360.dp, 800.dp, hasMultipleItems = true)
        )
        assertEquals(
            DetailLayoutMode.CompactStacked,
            AdaptiveLayout.detailLayoutMode(412.dp, 915.dp, hasMultipleItems = false)
        )
        // Narrow split-screen (< 600dp) stays CompactStacked
        assertEquals(
            DetailLayoutMode.CompactStacked,
            AdaptiveLayout.detailLayoutMode(540.dp, 800.dp, hasMultipleItems = true)
        )
        // Half of 1280x800 landscape split (640x800) uses TabletPortrait
        assertEquals(
            DetailLayoutMode.TabletPortrait,
            AdaptiveLayout.detailLayoutMode(640.dp, 800.dp, hasMultipleItems = true)
        )
        // Exact square 840x840 is not strictly landscape, stays TabletPortrait
        assertEquals(
            DetailLayoutMode.TabletPortrait,
            AdaptiveLayout.detailLayoutMode(840.dp, 840.dp, hasMultipleItems = true)
        )
    }

    @Test
    fun fullscreenOrientationPolicyRespectsMultiWindow() {
        assertTrue(AdaptiveLayout.shouldForceLandscapeInFullscreen(inMultiWindow = false))
        assertFalse(AdaptiveLayout.shouldForceLandscapeInFullscreen(inMultiWindow = true))
    }

    @Test
    fun libraryGridSpecScalesWithContentWidthAfterRail() {
        val compact = AdaptiveLayout.libraryGridSpec(412.dp)
        assertEquals(112.dp, compact.minCellWidth)
        assertEquals(15.dp, compact.horizontalSpacing)
        assertEquals(6, compact.skeletonCount)

        // Portrait 16:10 (640 - 80 = 560dp, 800 - 80 = 720dp) and 3:2 (853 - 80 = 773dp)
        for (contentWidth in listOf(520.dp, 560.dp, 720.dp, 773.dp)) {
            val medium = AdaptiveLayout.libraryGridSpec(contentWidth)
            assertEquals(148.dp, medium.minCellWidth)
            assertEquals(18.dp, medium.horizontalSpacing)
            assertEquals(8, medium.skeletonCount)
        }

        // Landscape 16:10 (1024 - 80 = 944dp, 1280 - 80 = 1200dp) and 3:2 (1066 - 80 = 986dp)
        for (contentWidth in listOf(840.dp, 944.dp, 986.dp, 1120.dp, 1200.dp)) {
            val expanded = AdaptiveLayout.libraryGridSpec(contentWidth)
            assertEquals(164.dp, expanded.minCellWidth)
            assertEquals(20.dp, expanded.horizontalSpacing)
            assertEquals(12, expanded.skeletonCount)
        }
    }

    @Test
    fun detailSidebarAndPlayerHeightCapsStayWithinBounds() {
        assertEquals(320.dp, AdaptiveLayout.detailSidebarWidth(840.dp))
        assertEquals(390.dp, AdaptiveLayout.detailSidebarWidth(1280.dp))
        assertTrue(AdaptiveLayout.detailSidebarWidth(1024.dp) in 320.dp..390.dp)

        assertNull(AdaptiveLayout.detailMaxPlayerHeight(DetailLayoutMode.CompactStacked, 800.dp))
        assertEquals(576.dp, AdaptiveLayout.detailMaxPlayerHeight(DetailLayoutMode.TabletPortrait, 1280.dp))
        assertEquals(200.dp, AdaptiveLayout.detailMaxPlayerHeight(DetailLayoutMode.TabletPortrait, 360.dp))
        assertEquals(544.dp, AdaptiveLayout.detailMaxPlayerHeight(DetailLayoutMode.TabletSplitSidebar, 800.dp))
        assertEquals(220.dp, AdaptiveLayout.detailMaxPlayerHeight(DetailLayoutMode.TabletCenteredSingle, 300.dp))

        assertEquals(24.dp, AdaptiveLayout.playerEdgeGuard(412.dp))
        assertEquals(28.dp, AdaptiveLayout.playerEdgeGuard(800.dp))
        assertEquals(28.dp, AdaptiveLayout.playerEdgeGuard(1280.dp))
    }

    @Test
    fun settingsLeaveControllerProceedsWhenUnboundAndDefersWhenIntercepted() {
        val controller = SettingsLeaveController()
        var target = ""
        controller.requestLeave { target = "tv" }
        assertEquals("tv", target)

        var deferred: (() -> Unit)? = null
        controller.onLeaveRequest = { proceed -> deferred = proceed }
        controller.requestLeave { target = "movie" }
        assertEquals("tv", target)
        deferred?.invoke()
        assertEquals("movie", target)
    }

    @Test
    fun inWindowMenuAlignsRightAndOpensBelowForTopRightTabletAnchor() {
        val offset = computeInWindowMenuOffset(
            anchor = InWindowMenuBounds(left = 2400, top = 64, right = 2540, bottom = 160),
            menuWidth = 320,
            menuHeight = 200,
            containerWidth = 2560,
            containerHeight = 1600,
            safeInsets = InWindowMenuInsets(left = 0, top = 48, right = 0, bottom = 32),
            marginPx = 16,
            gapPx = 8
        )
        assertEquals(IntOffset(2220, 168), offset)
    }

    @Test
    fun inWindowMenuFlipsAboveWhenBottomRoomIsTight() {
        val offset = computeInWindowMenuOffset(
            anchor = InWindowMenuBounds(left = 900, top = 1480, right = 1040, bottom = 1560),
            menuWidth = 260,
            menuHeight = 360,
            containerWidth = 1080,
            containerHeight = 1600,
            safeInsets = InWindowMenuInsets(left = 0, top = 60, right = 0, bottom = 32),
            marginPx = 16,
            gapPx = 8
        )
        assertEquals(IntOffset(780, 1112), offset)
    }

    @Test
    fun inWindowMenuClampsInsideHorizontalAndCutoutSafeInsets() {
        val offset = computeInWindowMenuOffset(
            anchor = InWindowMenuBounds(left = 10, top = 20, right = 90, bottom = 80),
            menuWidth = 300,
            menuHeight = 180,
            containerWidth = 720,
            containerHeight = 1280,
            safeInsets = InWindowMenuInsets(left = 40, top = 70, right = 24, bottom = 40),
            marginPx = 16,
            gapPx = 8
        )
        assertEquals(IntOffset(56, 88), offset)
    }
}
