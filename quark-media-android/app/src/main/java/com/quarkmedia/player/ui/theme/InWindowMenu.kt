package com.quarkmedia.player.ui.theme

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/**
 * In-window menu host rendered inside the Activity's own Compose root rather than an Android
 * PopupWindow sub-window. This avoids sub-window orientation rotation lag in landscape
 * compatibility containers (e.g. HarmonyOS / DroiTong on tablets) while keeping menu items
 * interactive and dismissible via outside tap or system Back.
 */
internal val LocalInWindowMenuState = staticCompositionLocalOf<InWindowMenuState?> { null }

internal class InWindowMenuState {
    internal var rootCoordinates: LayoutCoordinates? = null
    internal var active by mutableStateOf<InWindowMenuEntry?>(null)
        private set

    internal fun boundsFor(anchor: LayoutCoordinates): Rect? {
        if (!anchor.isAttached) return null
        val root = rootCoordinates
        return if (root != null && root.isAttached) {
            root.localBoundingBoxOf(anchor, clipBounds = false)
        } else {
            anchor.boundsInRoot()
        }
    }

    internal fun show(entry: InWindowMenuEntry) {
        val previous = active
        if (previous != null && previous.id !== entry.id) {
            active = null
            previous.onDismiss()
        }
        entry.refreshBounds(this)
        active = entry
    }

    internal fun dismiss(id: Any) {
        val current = active ?: return
        if (current.id === id) {
            active = null
            current.onDismiss()
        }
    }

    internal fun clear(id: Any) {
        if (active?.id === id) {
            active = null
        }
    }
}

data class InWindowMenuPanelSpec(
    val targetWidthDp: Dp? = null,
    val minWidthDp: Dp = 180.dp,
    val maxWidthDp: Dp = 340.dp,
    val maxHeightDp: Dp = 400.dp,
    val belowOnly: Boolean = true
)

class InWindowMenuSwitchGroup {
    class Target(val bounds: () -> Rect?, val activate: () -> Unit)
    private val targets = mutableMapOf<Any, Target>()

    fun register(id: Any, bounds: () -> Rect?, activate: () -> Unit) {
        targets[id] = Target(bounds, activate)
    }

    fun unregister(id: Any) {
        targets.remove(id)
    }

    fun findSwitchTarget(tapX: Float, tapY: Float, excludeId: Any): Target? {
        val tap = Offset(tapX, tapY)
        return targets.entries.firstOrNull { (id, target) ->
            id != excludeId && target.bounds()?.contains(tap) == true
        }?.value
    }
}

internal class InWindowMenuEntry(
    val panelSpec: InWindowMenuPanelSpec?,
    val switchGroup: InWindowMenuSwitchGroup?,
    val id: Any,
    val bounds: MutableState<Rect?>,
    private val anchorCoordinates: () -> LayoutCoordinates?,
    val onDismiss: () -> Unit,
    val content: @Composable () -> Unit
) {
    fun refreshBounds(host: InWindowMenuState) {
        val coords = anchorCoordinates() ?: return
        val rect = host.boundsFor(coords) ?: return
        if (bounds.value != rect) {
            bounds.value = rect
        }
    }
}

internal data class InWindowMenuBounds(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
)

internal data class InWindowMenuInsets(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
)

internal fun Density.computeInWindowPanelConstraints(
    spec: InWindowMenuPanelSpec,
    horizontalRoom: Int,
    spaceBelow: Int,
    spaceAbove: Int
): Constraints {
    val width = minOf(horizontalRoom, (spec.targetWidthDp ?: spec.maxWidthDp).roundToPx())
    val height = if (spec.belowOnly) spaceBelow else maxOf(spaceBelow, spaceAbove)
    return Constraints(
        minWidth = if (spec.targetWidthDp != null) width else minOf(width, spec.minWidthDp.roundToPx()),
        maxWidth = width,
        maxHeight = minOf(height, spec.maxHeightDp.roundToPx())
    )
}

internal fun computeInWindowMenuOffset(
    anchor: InWindowMenuBounds,
    menuWidth: Int,
    menuHeight: Int,
    containerWidth: Int,
    containerHeight: Int,
    safeInsets: InWindowMenuInsets,
    marginPx: Int,
    gapPx: Int,
    belowOnly: Boolean = false
): IntOffset {
    val safeLeft = maxOf(marginPx, safeInsets.left + marginPx)
    val safeRight = (containerWidth - maxOf(marginPx, safeInsets.right + marginPx)).coerceAtLeast(safeLeft)
    val safeTop = maxOf(marginPx, safeInsets.top + marginPx)
    val safeBottom = (containerHeight - maxOf(marginPx, safeInsets.bottom + marginPx)).coerceAtLeast(safeTop)

    val anchorCenterX = (anchor.left + anchor.right) / 2
    val preferredX = if (anchorCenterX >= containerWidth / 2) {
        anchor.right - menuWidth
    } else {
        anchor.left
    }
    val maxX = (safeRight - menuWidth).coerceAtLeast(safeLeft)
    val x = preferredX.coerceIn(safeLeft, maxX)

    val belowY = anchor.bottom + gapPx
    if (belowOnly) return IntOffset(x, belowY)
    val aboveY = anchor.top - gapPx - menuHeight
    val spaceBelow = safeBottom - belowY
    val spaceAbove = (anchor.top - gapPx) - safeTop
    val preferredY = if (spaceBelow >= menuHeight || spaceBelow >= spaceAbove) belowY else aboveY
    val maxY = (safeBottom - menuHeight).coerceAtLeast(safeTop)
    val y = preferredY.coerceIn(safeTop, maxY)
    return IntOffset(x, y)
}

@Composable
fun InWindowMenuHost(content: @Composable () -> Unit) {
    val state = remember { InWindowMenuState() }
    CompositionLocalProvider(LocalInWindowMenuState provides state) {
        Box(
            Modifier
                .fillMaxSize()
                .onGloballyPositioned { coords ->
                    state.rootCoordinates = coords
                    state.active?.refreshBounds(state)
                }
        ) {
            content()
            state.active?.let { entry ->
                InWindowMenuOverlay(
                    entry = entry,
                    onDismiss = { state.dismiss(entry.id) }
                )
            }
        }
    }
}

@Composable
fun KinoMenuBox(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    menuContent: @Composable ColumnScope.() -> Unit,
    anchor: @Composable () -> Unit
) {
    KinoMenuBox(expanded, onDismissRequest, modifier, null, null, menuContent, anchor)
}

@Composable
fun KinoMenuBox(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    switchGroup: InWindowMenuSwitchGroup? = null,
    onSwitchActivate: (() -> Unit)? = null,
    menuContent: @Composable ColumnScope.() -> Unit,
    anchor: @Composable () -> Unit
) {
    if (LocalInWindowMenuState.current == null) {
        Box(modifier) {
            anchor()
            DropdownMenu(expanded = expanded, onDismissRequest = onDismissRequest, content = menuContent)
        }
        return
    }
    MenuAnchor(expanded, onDismissRequest, modifier, null, switchGroup, onSwitchActivate, {
        Column(
            modifier = Modifier.width(IntrinsicSize.Max).verticalScroll(rememberScrollState()).padding(vertical = 6.dp),
            content = menuContent
        )
    }, anchor)
}

@Composable
fun KinoMenuPanelBox(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    panelSpec: InWindowMenuPanelSpec,
    modifier: Modifier = Modifier,
    switchGroup: InWindowMenuSwitchGroup? = null,
    onSwitchActivate: (() -> Unit)? = null,
    panelContent: @Composable () -> Unit,
    anchor: @Composable () -> Unit
) {
    if (LocalInWindowMenuState.current == null) {
        Box(modifier) { anchor() }
        return
    }
    MenuAnchor(expanded, onDismissRequest, modifier, panelSpec, switchGroup, onSwitchActivate,
        panelContent, anchor)
}

@Composable
private fun MenuAnchor(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    modifier: Modifier,
    panelSpec: InWindowMenuPanelSpec?,
    switchGroup: InWindowMenuSwitchGroup?,
    onSwitchActivate: (() -> Unit)?,
    menuContent: @Composable () -> Unit,
    anchor: @Composable () -> Unit
) {
    val host = checkNotNull(LocalInWindowMenuState.current) { "MenuAnchor requires InWindowMenuHost" }
    val currentDismiss by rememberUpdatedState(onDismissRequest)
    val currentContent by rememberUpdatedState(menuContent)
    val boundsState = remember { mutableStateOf<Rect?>(null) }
    val coordsRef = remember { arrayOfNulls<LayoutCoordinates>(1) }
    val currentActivate by rememberUpdatedState(onSwitchActivate)
    val entry = remember(host, panelSpec, switchGroup) {
        InWindowMenuEntry(
            panelSpec = panelSpec,
            switchGroup = switchGroup,
            id = Any(),
            bounds = boundsState,
            anchorCoordinates = { coordsRef[0] },
            onDismiss = { currentDismiss() },
            content = { currentContent() }
        )
    }

    if (switchGroup != null && onSwitchActivate != null) {
        DisposableEffect(entry) {
            switchGroup.register(entry.id, { coordsRef[0]?.let(host::boundsFor) }) {
                currentActivate?.invoke()
            }
            onDispose { switchGroup.unregister(entry.id) }
        }
    }

    DisposableEffect(entry, expanded) {
        if (expanded) {
            host.show(entry)
        } else {
            host.clear(entry.id)
        }
        onDispose {
            host.clear(entry.id)
        }
    }

    Box(
        modifier.onGloballyPositioned { coords ->
            coordsRef[0] = coords
            val rect = host.boundsFor(coords)
            if (rect != null && boundsState.value != rect) {
                boundsState.value = rect
            }
        }
    ) {
        anchor()
    }
}

@Composable
private fun InWindowMenuOverlay(
    entry: InWindowMenuEntry,
    onDismiss: () -> Unit
) {
    BackHandler(onBack = onDismiss)
    val anchorRect = entry.bounds.value ?: return
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    val insets = WindowInsets.systemBars.union(WindowInsets.displayCutout)
    val safeInsets = InWindowMenuInsets(
        left = insets.getLeft(density, layoutDirection),
        top = insets.getTop(density),
        right = insets.getRight(density, layoutDirection),
        bottom = insets.getBottom(density)
    )
    val anchor = InWindowMenuBounds(
        left = anchorRect.left.roundToInt(),
        top = anchorRect.top.roundToInt(),
        right = anchorRect.right.roundToInt(),
        bottom = anchorRect.bottom.roundToInt()
    )
    val spec = entry.panelSpec
    val palette = QuarkTheme.palette

    Box(Modifier.fillMaxSize()) {
        Box(
            Modifier
                .fillMaxSize()
                .semantics { contentDescription = "关闭菜单" }
                .pointerInput(entry.id) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        var tap = true
                        var up = down.position
                        do {
                            val event = awaitPointerEvent()
                            for (change in event.changes) {
                                up = change.position
                                if (change.id != down.id || (up - down.position).getDistance() >= viewConfiguration.touchSlop) {
                                    tap = false
                                }
                                change.consume()
                            }
                        } while (event.changes.any { it.pressed })
                        val target = if (tap) entry.switchGroup?.findSwitchTarget(up.x, up.y, entry.id) else null
                        if (target != null) target.activate() else onDismiss()
                    }
                }
        )
        Layout(
            modifier = Modifier.fillMaxSize(),
            content = {
                Surface(
                    modifier = Modifier
                        .then(if (spec == null) Modifier.widthIn(min = 136.dp, max = 300.dp) else Modifier)
                        .pointerInput(entry.id) {
                            // Keep a non-consuming hit-test boundary on the card itself: touches inside
                            // the surface do not fall through to the sibling backdrop or video overlay,
                            // while child scrollables (LazyVerticalGrid/LazyColumn/LazyRow/verticalScroll)
                            // keep receiving unconsumed pre-slop moves during slow drags.
                            awaitPointerEventScope {
                                while (true) {
                                    awaitPointerEvent()
                                }
                            }
                        },
                    shape = RoundedCornerShape(12.dp),
                    color = palette.card,
                    contentColor = palette.ink,
                    shadowElevation = 10.dp,
                    border = BorderStroke(0.5.dp, palette.rule)
                ) {
                    entry.content()
                }
            }
        ) { measurables, constraints ->
            val containerW = constraints.maxWidth
            val containerH = constraints.maxHeight
            val marginPx = 8.dp.roundToPx()
            val gapPx = 4.dp.roundToPx()
            val safeLeft = maxOf(marginPx, safeInsets.left + marginPx)
            val safeRight = (containerW - maxOf(marginPx, safeInsets.right + marginPx)).coerceAtLeast(safeLeft)
            val safeTop = maxOf(marginPx, safeInsets.top + marginPx)
            val safeBottom = (containerH - maxOf(marginPx, safeInsets.bottom + marginPx)).coerceAtLeast(safeTop)
            val spaceBelow = (safeBottom - (anchor.bottom + gapPx)).coerceAtLeast(0)
            val spaceAbove = ((anchor.top - gapPx) - safeTop).coerceAtLeast(0)
            val menuConstraints = if (spec != null) {
                computeInWindowPanelConstraints(spec, safeRight - safeLeft, spaceBelow, spaceAbove)
            } else {
                val totalVertical = (safeBottom - safeTop).coerceAtLeast(0)
                val maxMenuH = minOf(totalVertical, 420.dp.roundToPx())
                val minMenuH = minOf(totalVertical, 160.dp.roundToPx())
                val verticalRoom = maxOf(spaceBelow, spaceAbove).coerceIn(minMenuH, maxMenuH)
                val horizontalRoom = (safeRight - safeLeft).coerceAtMost(320.dp.roundToPx()).coerceAtLeast(0)
                Constraints(maxWidth = horizontalRoom, maxHeight = verticalRoom)
            }
            val placeable = measurables.first().measure(menuConstraints)
            val offset = computeInWindowMenuOffset(
                anchor = anchor,
                menuWidth = placeable.width,
                menuHeight = placeable.height,
                containerWidth = containerW,
                containerHeight = containerH,
                safeInsets = safeInsets,
                marginPx = marginPx,
                gapPx = gapPx,
                belowOnly = spec?.belowOnly == true
            )
            layout(containerW, containerH) {
                placeable.place(offset.x, offset.y)
            }
        }
    }
}
