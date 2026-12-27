package com.quarkmedia.player

import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.quarkmedia.player.ui.VideoChoice
import com.quarkmedia.player.ui.player.PlayerGestureOverlay
import com.quarkmedia.player.ui.player.PlayerPickerItem
import com.quarkmedia.player.ui.player.PlayerProgress
import com.quarkmedia.player.ui.player.WindowBrightness
import com.quarkmedia.player.ui.theme.InWindowMenuHost
import com.quarkmedia.player.ui.theme.InWindowMenuPanelSpec
import com.quarkmedia.player.ui.theme.InWindowMenuState
import com.quarkmedia.player.ui.theme.InWindowMenuSwitchGroup
import com.quarkmedia.player.ui.theme.KinoMenuBox
import com.quarkmedia.player.ui.theme.KinoMenuPanelBox
import com.quarkmedia.player.ui.theme.LocalInWindowMenuState
import com.quarkmedia.player.ui.theme.QuarkTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InWindowMenuTouchTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private fun settle(ms: Long = 160L) {
        SystemClock.sleep(ms)
        instrumentation.runOnMainSync {}
        SystemClock.sleep(40L)
    }

    private fun waitUntil(timeoutMs: Long = 5_000L, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            var ok = false
            instrumentation.runOnMainSync { ok = condition() }
            if (ok) return
            SystemClock.sleep(50L)
        }
        assertTrue("Timed out waiting for condition", condition())
    }

    private fun dispatchMotion(
        decor: View,
        downTime: Long,
        eventTime: Long,
        action: Int,
        x: Float,
        y: Float
    ) {
        instrumentation.runOnMainSync {
            val ev = MotionEvent.obtain(downTime, eventTime, action, x, y, 0)
            try {
                decor.dispatchTouchEvent(ev)
            } finally {
                ev.recycle()
            }
        }
    }

    private fun tapAt(decor: View, x: Float, y: Float) {
        val now = SystemClock.uptimeMillis()
        dispatchMotion(decor, now, now, MotionEvent.ACTION_DOWN, x, y)
        SystemClock.sleep(25)
        dispatchMotion(decor, now, now + 25, MotionEvent.ACTION_UP, x, y)
        settle()
    }

    private fun slowDrag(
        decor: View,
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        firstStepFraction: Float,
        steps: Int = 32,
        whilePressed: () -> Unit = {}
    ) {
        val downTime = SystemClock.uptimeMillis()
        dispatchMotion(decor, downTime, downTime, MotionEvent.ACTION_DOWN, startX, startY)
        val dx = endX - startX
        val dy = endY - startY
        // First move intentionally stays strictly below touchSlop to reproduce slow drag start.
        var t = downTime + 16L
        dispatchMotion(
            decor, downTime, t, MotionEvent.ACTION_MOVE,
            startX + dx * firstStepFraction,
            startY + dy * firstStepFraction
        )
        for (i in 2..steps) {
            t += 16L
            val f = firstStepFraction + (1f - firstStepFraction) * (i - 1).toFloat() / (steps - 1).toFloat()
            dispatchMotion(decor, downTime, t, MotionEvent.ACTION_MOVE, startX + dx * f, startY + dy * f)
        }
        settle(120)
        instrumentation.runOnMainSync { whilePressed() }
        dispatchMotion(decor, downTime, t + 16L, MotionEvent.ACTION_UP, endX, endY)
        settle()
    }

    @Test
    fun slowSwipeScrollsPanelGridAndSeasonRowAndSupportsSingleTapSwitch() {
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            lateinit var decor: View
            var touchSlop = 24
            var pickerOpenState by mutableStateOf(true)
            var speedOpenState by mutableStateOf(false)
            var selectedEpisode: Int? = null
            var backgroundTouches = 0
            var gridRect: Rect? = null
            var headerRect: Rect? = null
            var seasonRowRect: Rect? = null
            var pickerAnchorRect: Rect? = null
            var speedAnchorRect: Rect? = null
            var videoAreaRect: Rect? = null
            val gridState = LazyGridState(firstVisibleItemIndex = 10)
            var seasonRowFirstIndex = 0
            var seasonRowFirstOffset = 0

            scenario.onActivity { activity ->
                decor = activity.window.decorView
                touchSlop = ViewConfiguration.get(activity).scaledTouchSlop
                activity.setContent {
                    QuarkTheme {
                        InWindowMenuHost {
                            val group = remember { InWindowMenuSwitchGroup() }
                            Box(
                                Modifier
                                    .fillMaxSize()
                                    .onGloballyPositioned { videoAreaRect = it.boundsInWindow() }
                                    .pointerInput(Unit) {
                                        awaitEachGesture {
                                            awaitFirstDown(requireUnconsumed = false)
                                            backgroundTouches++
                                        }
                                    }
                            ) {
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .padding(top = 40.dp, end = 16.dp),
                                    horizontalArrangement = Arrangement.End
                                ) {
                                    KinoMenuPanelBox(
                                        expanded = pickerOpenState,
                                        onDismissRequest = { pickerOpenState = false },
                                        panelSpec = InWindowMenuPanelSpec(targetWidthDp = 340.dp),
                                        switchGroup = group,
                                        onSwitchActivate = { pickerOpenState = true },
                                        panelContent = {
                                            val seasonsState = rememberLazyListState()
                                            LaunchedEffect(seasonsState) {
                                                snapshotFlow {
                                                    seasonsState.firstVisibleItemIndex to seasonsState.firstVisibleItemScrollOffset
                                                }.collect { (idx, off) ->
                                                    seasonRowFirstIndex = idx
                                                    seasonRowFirstOffset = off
                                                }
                                            }
                                            Column(Modifier.fillMaxWidth()) {
                                                Row(
                                                    Modifier
                                                        .fillMaxWidth()
                                                        .padding(horizontal = 12.dp, vertical = 10.dp)
                                                        .onGloballyPositioned { headerRect = it.boundsInWindow() },
                                                    verticalAlignment = Alignment.CenterVertically
                                                ) {
                                                    Text("选集 · 共 49 集")
                                                }
                                                LazyRow(
                                                    state = seasonsState,
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .padding(horizontal = 12.dp, vertical = 4.dp)
                                                        .onGloballyPositioned { seasonRowRect = it.boundsInWindow() },
                                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                                ) {
                                                    itemsIndexed(List(12) { "第 ${it + 1} 季" }) { idx, label ->
                                                        FilterChip(
                                                            selected = idx == 0,
                                                            onClick = {},
                                                            label = { Text(label) }
                                                        )
                                                    }
                                                }
                                                HorizontalDivider()
                                                LazyVerticalGrid(
                                                    columns = GridCells.Adaptive(52.dp),
                                                    state = gridState,
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .weight(1f, fill = false)
                                                        .onGloballyPositioned { gridRect = it.boundsInWindow() },
                                                    contentPadding = PaddingValues(12.dp),
                                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                                ) {
                                                    itemsIndexed(List(49) { it + 1 }) { idx, ep ->
                                                        VideoChoice(
                                                            label = ep.toString(),
                                                            description = "第${ep}集",
                                                            current = idx == 12,
                                                            centered = true
                                                        ) {
                                                            selectedEpisode = ep
                                                            pickerOpenState = false
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    ) {
                                        TextButton(
                                            onClick = { pickerOpenState = true },
                                            modifier = Modifier
                                                .height(48.dp)
                                                .onGloballyPositioned { pickerAnchorRect = it.boundsInWindow() }
                                        ) { Text("选集") }
                                    }
                                    KinoMenuBox(
                                        expanded = speedOpenState,
                                        onDismissRequest = { speedOpenState = false },
                                        switchGroup = group,
                                        onSwitchActivate = { speedOpenState = true },
                                        menuContent = {
                                            listOf("0.5x", "1.0x", "1.5x", "2.0x").forEach { label ->
                                                DropdownMenuItem(
                                                    text = { Text(label) },
                                                    onClick = { speedOpenState = false }
                                                )
                                            }
                                        }
                                    ) {
                                        TextButton(
                                            onClick = { speedOpenState = true },
                                            modifier = Modifier
                                                .height(48.dp)
                                                .onGloballyPositioned { speedAnchorRect = it.boundsInWindow() }
                                        ) { Text("倍速") }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            waitUntil { gridRect != null && headerRect != null && seasonRowRect != null && speedAnchorRect != null }
            settle(200)

            val g = requireNotNull(gridRect)
            val startX = g.center.x
            val bottomY = g.bottom - 24f
            val topY = g.top + 24f
            val travel = bottomY - topY
            assertTrue("Grid height must exceed touchSlop ($travel vs $touchSlop)", travel > touchSlop * 4)
            // First move step = 0.25 * touchSlop (strictly below touchSlop).
            val firstFraction = ((touchSlop * 0.25f) / travel).coerceIn(0.01f, 0.08f)

            // 1. Slow upward drag: must scroll DOWN while finger is still pressed, without selecting or dismissing.
            val beforeUpIndex = gridState.firstVisibleItemIndex
            var movedUpWhilePressed = false
            slowDrag(decor, startX, bottomY, startX, topY, firstFraction) {
                movedUpWhilePressed = gridState.firstVisibleItemIndex > beforeUpIndex ||
                    (gridState.firstVisibleItemIndex == beforeUpIndex && gridState.firstVisibleItemScrollOffset > 0)
            }
            assertTrue("Slow upward swipe failed to scroll grid while pressed", movedUpWhilePressed)
            assertNull("Slow upward swipe must not select an episode", selectedEpisode)
            assertTrue("Panel must remain open after slow upward swipe", pickerOpenState)
            assertEquals("Background must not receive touches from panel", 0, backgroundTouches)

            // 2. Slow downward drag: must scroll back UP while finger is still pressed.
            val beforeDownIndex = gridState.firstVisibleItemIndex
            val beforeDownOffset = gridState.firstVisibleItemScrollOffset
            var movedDownWhilePressed = false
            slowDrag(decor, startX, topY, startX, bottomY, firstFraction) {
                movedDownWhilePressed = gridState.firstVisibleItemIndex < beforeDownIndex ||
                    (gridState.firstVisibleItemIndex == beforeDownIndex && gridState.firstVisibleItemScrollOffset < beforeDownOffset)
            }
            assertTrue("Slow downward swipe failed to scroll grid while pressed", movedDownWhilePressed)
            assertNull("Slow downward swipe must not select an episode", selectedEpisode)
            assertTrue("Panel must remain open after slow downward swipe", pickerOpenState)
            assertEquals(0, backgroundTouches)

            // 3. Slow horizontal drag on multi-season LazyRow: must scroll horizontally.
            val s = requireNotNull(seasonRowRect)
            val sTravel = (s.right - 24f) - (s.left + 24f)
            val sFraction = ((touchSlop * 0.25f) / sTravel).coerceIn(0.01f, 0.08f)
            slowDrag(decor, s.right - 24f, s.center.y, s.left + 24f, s.center.y, sFraction)
            assertTrue(
                "Slow horizontal drag failed to scroll season row",
                seasonRowFirstIndex > 0 || seasonRowFirstOffset > 0
            )
            assertTrue(pickerOpenState)
            assertEquals(0, backgroundTouches)

            // 4. Tapping empty header space inside panel must not dismiss panel or reach background.
            val h = requireNotNull(headerRect)
            tapAt(decor, h.center.x, h.center.y)
            assertTrue("Tapping panel header must not dismiss panel", pickerOpenState)
            assertEquals(0, backgroundTouches)

            // 5. Single-tap switching between 选集 and 倍速 via InWindowMenuSwitchGroup.
            val speedBtn = requireNotNull(speedAnchorRect)
            val pickerBtn = requireNotNull(pickerAnchorRect)
            tapAt(decor, speedBtn.center.x, speedBtn.center.y)
            assertFalse("Single tap on 倍速 should close 选集", pickerOpenState)
            assertTrue("Single tap on 倍速 should immediately open 倍速", speedOpenState)
            assertEquals(0, backgroundTouches)

            tapAt(decor, pickerBtn.center.x, pickerBtn.center.y)
            assertFalse("Single tap on 选集 should close 倍速", speedOpenState)
            assertTrue("Single tap on 选集 should immediately open 选集", pickerOpenState)
            assertEquals(0, backgroundTouches)

            // 6. Tapping outside panel on video area dismisses menu without passing through to background.
            val bg = requireNotNull(videoAreaRect)
            tapAt(decor, bg.left + 40f, bg.bottom - 40f)
            assertFalse("Outside tap should dismiss panel", pickerOpenState)
            assertFalse(speedOpenState)
            assertEquals("Outside dismiss tap must not leak to background video layer", 0, backgroundTouches)

            // 7. Re-open and tap an episode tile cleanly selects it.
            gridRect = null
            instrumentation.runOnMainSync { pickerOpenState = true }
            waitUntil { gridRect != null }
            settle(160)
            val g2 = requireNotNull(gridRect)
            tapAt(decor, g2.left + 48f, g2.top + 48f)
            assertNotNull("Tapping an episode tile should select an episode", selectedEpisode)
            assertFalse(pickerOpenState)
            assertEquals(0, backgroundTouches)
        }
    }

    private fun findComposeRoot(view: View): ViewRootForTest? {
        if (view is ViewRootForTest) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                findComposeRoot(view.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    private fun collectNodes(node: SemanticsNode, out: MutableList<SemanticsNode>) {
        out.add(node)
        for (child in node.children) collectNodes(child, out)
    }

    private fun findNodeByDescOrText(decor: View, needle: String): SemanticsNode? {
        val root = findComposeRoot(decor)?.semanticsOwner?.unmergedRootSemanticsNode ?: return null
        val all = mutableListOf<SemanticsNode>()
        collectNodes(root, all)
        return all.firstOrNull { node ->
            val descs = node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
            val texts = node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
            descs.any { it == needle } || texts.any { it.contains(needle) }
        }
    }

    @Test
    fun qualityStreamResetClosesQualityMenuAndNeverHijacksPickerOnRecovery() {
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            lateinit var decor: View
            var menuState: InWindowMenuState? = null
            var qualities by mutableStateOf(listOf("4K", "1080P"))
            val pickerItems = List(4) { idx ->
                PlayerPickerItem("ep$idx", "${idx + 1}", "第${idx + 1}集", "show_E0${idx + 1}.mkv")
            }

            scenario.onActivity { activity ->
                decor = activity.window.decorView
                val progress = PlayerProgress { 0L }
                val brightness = WindowBrightness(activity.window, activity.lifecycle)
                activity.setContent {
                    QuarkTheme {
                        InWindowMenuHost {
                            menuState = LocalInWindowMenuState.current
                            PlayerGestureOverlay(
                                title = "测试剧集",
                                progress = progress,
                                playing = false,
                                enabled = true,
                                fullscreen = true,
                                brightness = brightness,
                                qualities = qualities,
                                qualityIndex = 0,
                                onSelectQuality = {},
                                selectedSpeed = 1.0f,
                                longPressSpeed = null,
                                onSelectSpeed = {},
                                onLongPressSpeedChange = {},
                                onTogglePlayback = {},
                                onSeekTo = {},
                                onToggleFullscreen = {},
                                onNextEpisode = null,
                                pickerTitle = "选集",
                                pickerItems = pickerItems,
                                pickerCurrentIndex = 0,
                                pickerCompactGrid = true,
                                onSelectPickerItem = {}
                            )
                        }
                    }
                }
            }

            waitUntil { findNodeByDescOrText(decor, "切换画质") != null && findNodeByDescOrText(decor, "打开选集列表") != null }
            settle(160)

            // Case 1: Tap quality -> clear quality list (simulating auto-next beginSelection) -> restore list.
            // Quality menu must NOT pop back up on its own.
            var qualityBtnRect: Rect? = null
            instrumentation.runOnMainSync { qualityBtnRect = findNodeByDescOrText(decor, "切换画质")?.boundsInWindow }
            val qRect = requireNotNull(qualityBtnRect)
            tapAt(decor, qRect.center.x, qRect.center.y)
            waitUntil { menuState?.active != null && findNodeByDescOrText(decor, "1080P") != null }

            instrumentation.runOnMainSync { qualities = emptyList() }
            waitUntil { menuState?.active == null }
            settle(120)

            instrumentation.runOnMainSync { qualities = listOf("4K", "1080P") }
            waitUntil { findNodeByDescOrText(decor, "切换画质") != null }
            settle(160)
            var activeAfterRestore: Any? = null
            instrumentation.runOnMainSync { activeAfterRestore = menuState?.active }
            assertNull("Restoring quality list must not reopen quality menu on its own", activeAfterRestore)

            // Case 2: Tap quality -> clear list -> tap picker (verify open) -> restore list.
            // Picker MUST remain open and must NOT be hijacked by quality menu.
            instrumentation.runOnMainSync { qualityBtnRect = findNodeByDescOrText(decor, "切换画质")?.boundsInWindow }
            val qRect2 = requireNotNull(qualityBtnRect)
            tapAt(decor, qRect2.center.x, qRect2.center.y)
            waitUntil { menuState?.active != null && findNodeByDescOrText(decor, "1080P") != null }

            instrumentation.runOnMainSync { qualities = emptyList() }
            waitUntil { menuState?.active == null }
            settle(120)

            var pickerBtnRect: Rect? = null
            instrumentation.runOnMainSync { pickerBtnRect = findNodeByDescOrText(decor, "打开选集列表")?.boundsInWindow }
            val pRect = requireNotNull(pickerBtnRect)
            tapAt(decor, pRect.center.x, pRect.center.y)
            waitUntil { menuState?.active != null && findNodeByDescOrText(decor, "共 4 集") != null }
            var pickerActiveId: Any? = null
            instrumentation.runOnMainSync { pickerActiveId = menuState?.active?.id }
            assertNotNull(pickerActiveId)

            instrumentation.runOnMainSync { qualities = listOf("4K", "1080P") }
            waitUntil { findNodeByDescOrText(decor, "切换画质") != null }
            settle(180)

            var pickerStillVisible = false
            var activeIdAfterRestore: Any? = null
            instrumentation.runOnMainSync {
                pickerStillVisible = findNodeByDescOrText(decor, "共 4 集") != null
                activeIdAfterRestore = menuState?.active?.id
            }
            assertTrue("Picker must remain visible when quality streams recover", pickerStillVisible)
            assertEquals("Active menu must remain picker, not be hijacked by quality", pickerActiveId, activeIdAfterRestore)
        }
    }
}
