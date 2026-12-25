package com.quarkmedia.player.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** True when the host shell renders the tablet NavigationRail (which owns the Settings entry). */
val LocalNavigationRailActive = staticCompositionLocalOf { false }

/**
 * Window width breakpoints aligned with Material 3 canonical classes and tuned for
 * both 16:10 (e.g. 2560x1600 -> 1280x800dp / 800x1280dp) and 3:2 tablets.
 */
enum class WindowWidthTier {
    Compact,
    Medium,
    Expanded
}

/**
 * Detail screen layout mode selected from window dimensions, orientation, and item count.
 * Explicitly requires landscape orientation (width > height) for side-by-side layouts so
 * large 3:2 portrait tablets (e.g. 853x1280dp) stay in vertical tablet mode.
 */
enum class DetailLayoutMode {
    CompactStacked,
    TabletPortrait,
    TabletSplitSidebar,
    TabletCenteredSingle
}

@Immutable
data class LibraryGridSpec(
    val minCellWidth: Dp,
    val horizontalSpacing: Dp,
    val verticalSpacing: Dp,
    val skeletonCount: Int
)

object AdaptiveLayout {
    val CompactMaxWidth: Dp = 600.dp
    val ExpandedMinWidth: Dp = 840.dp
    val NavigationRailWidth: Dp = 80.dp
    val LibraryMaxContentWidth: Dp = 1440.dp
    val SettingsCompactMaxWidth: Dp = 660.dp
    val SettingsRailMaxWidth: Dp = 720.dp
    val LoginWideMaxWidth: Dp = 820.dp
    val DetailSidebarMinWidth: Dp = 320.dp
    val DetailSidebarMaxWidth: Dp = 390.dp
    val DetailCenteredMaxWidth: Dp = 1000.dp

    fun widthTier(width: Dp): WindowWidthTier = when {
        width < CompactMaxWidth -> WindowWidthTier.Compact
        width < ExpandedMinWidth -> WindowWidthTier.Medium
        else -> WindowWidthTier.Expanded
    }

    fun useNavigationRail(windowWidth: Dp): Boolean =
        widthTier(windowWidth) != WindowWidthTier.Compact

    /**
     * Force sensor landscape when entering fullscreen on phones and tablets alike,
     * but never fight the window manager while running in split-screen / multi-window.
     */
    fun shouldForceLandscapeInFullscreen(inMultiWindow: Boolean): Boolean = !inMultiWindow

    fun detailLayoutMode(
        width: Dp,
        height: Dp,
        hasMultipleItems: Boolean
    ): DetailLayoutMode = when {
        width < CompactMaxWidth -> DetailLayoutMode.CompactStacked
        width >= ExpandedMinWidth && width > height ->
            if (hasMultipleItems) DetailLayoutMode.TabletSplitSidebar else DetailLayoutMode.TabletCenteredSingle
        else -> DetailLayoutMode.TabletPortrait
    }

    /**
     * Poster grid metrics based on the content area width (after subtracting NavigationRail).
     * Guarantees 3 cols on phones, 3-4 cols on portrait tablets, and 5-6 cols on landscape tablets.
     */
    fun libraryGridSpec(contentWidth: Dp): LibraryGridSpec = when {
        contentWidth < 520.dp -> LibraryGridSpec(
            minCellWidth = 112.dp,
            horizontalSpacing = 15.dp,
            verticalSpacing = 20.dp,
            skeletonCount = 6
        )
        contentWidth < ExpandedMinWidth -> LibraryGridSpec(
            minCellWidth = 148.dp,
            horizontalSpacing = 18.dp,
            verticalSpacing = 24.dp,
            skeletonCount = 8
        )
        else -> LibraryGridSpec(
            minCellWidth = 164.dp,
            horizontalSpacing = 20.dp,
            verticalSpacing = 26.dp,
            skeletonCount = 12
        )
    }

    fun detailSidebarWidth(totalWidth: Dp): Dp =
        (totalWidth * 0.34f).coerceIn(DetailSidebarMinWidth, DetailSidebarMaxWidth)

    fun detailMaxPlayerHeight(mode: DetailLayoutMode, availableHeight: Dp): Dp? = when (mode) {
        DetailLayoutMode.CompactStacked -> null
        DetailLayoutMode.TabletPortrait -> (availableHeight * 0.45f).coerceAtLeast(200.dp)
        DetailLayoutMode.TabletSplitSidebar,
        DetailLayoutMode.TabletCenteredSingle -> (availableHeight * 0.68f).coerceAtLeast(220.dp)
    }

    fun playerEdgeGuard(windowWidth: Dp): Dp =
        if (widthTier(windowWidth) == WindowWidthTier.Compact) 24.dp else 28.dp
}
