package com.quarkmedia.player.ui.player

import android.media.AudioManager
import android.view.accessibility.AccessibilityManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import com.quarkmedia.player.domain.Issue
import com.quarkmedia.player.ui.VideoChoice
import com.quarkmedia.player.ui.theme.AdaptiveLayout
import com.quarkmedia.player.ui.theme.InWindowMenuPanelSpec
import com.quarkmedia.player.ui.theme.InWindowMenuSwitchGroup
import com.quarkmedia.player.ui.theme.KinoMenuPanelBox
import com.quarkmedia.player.ui.theme.KinoMenuBox
import com.quarkmedia.player.ui.theme.QuarkIcons
import com.quarkmedia.player.ui.theme.QuarkInsets
import com.quarkmedia.player.ui.theme.QuarkTheme
import com.quarkmedia.player.ui.theme.rememberReducedMotion
import com.quarkmedia.player.ui.theme.tabular
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

internal val SPEED_OPTIONS = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)

internal fun formatPlaybackSpeed(speed: Float): String {
    val text = String.format(Locale.ROOT, "%.2f", speed).trimEnd('0').trimEnd('.')
    return if ('.' in text) "${text}x" else "${text}.0x"
}

private enum class FullscreenMenu { PICKER, SPEED, QUALITY }

@Immutable
data class PlayerPickerItem(
    val id: String,
    val shortLabel: String,
    val fullLabel: String,
    val fileName: String,
    val section: String? = null
)

@Composable
internal fun PlayerGestureOverlay(
    title: String,
    progress: PlayerProgress,
    playing: Boolean,
    enabled: Boolean,
    fullscreen: Boolean,
    brightness: WindowBrightness,
    qualities: List<String>,
    qualityIndex: Int,
    onSelectQuality: (Int) -> Unit,
    selectedSpeed: Float,
    longPressSpeed: Float?,
    onSelectSpeed: (Float) -> Unit,
    onLongPressSpeedChange: (Float?) -> Unit,
    onTogglePlayback: () -> Unit,
    onSeekTo: (Long) -> Unit,
    onToggleFullscreen: () -> Unit,
    onNextEpisode: (() -> Unit)?,
    pickerTitle: String = "选集",
    pickerItems: List<PlayerPickerItem> = emptyList(),
    pickerCurrentIndex: Int = -1,
    pickerCompactGrid: Boolean = true,
    onSelectPickerItem: ((Int) -> Unit)? = null,
    seasonLabels: List<String> = emptyList(),
    activeSeasonIndex: Int = -1,
    onSelectSeason: ((Int) -> Unit)? = null,
    pickerLoading: Boolean = false,
    pickerError: Issue? = null,
    onRetryPicker: (() -> Unit)? = null,
    pickerSeasonKey: String = "",
    pickerPlayingExtra: Boolean = false
) {
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val foreground = lifecycle.isAtLeast(Lifecycle.State.STARTED)
    val talkBack = touchExplorationEnabled()
    val reducedMotion = rememberReducedMotion()
    val fadeMs = if (reducedMotion) 0 else 180
    val screenWidth = LocalConfiguration.current.screenWidthDp.dp
    val edgeGuardDp = AdaptiveLayout.playerEdgeGuard(screenWidth)
    val canOpenPicker = fullscreen && (
        (pickerItems.size > 1 && onSelectPickerItem != null) ||
            (pickerPlayingExtra && pickerItems.isNotEmpty() && onSelectPickerItem != null) ||
            (seasonLabels.size > 1 && onSelectSeason != null)
        )
    var visible by remember(fullscreen, enabled, foreground) { mutableStateOf(true) }
    var pressed by remember { mutableStateOf(false) }
    var activeMenu by remember(fullscreen) { mutableStateOf<FullscreenMenu?>(null) }
    var hud by remember { mutableStateOf<String?>(null) }
    var hint by remember { mutableStateOf<String?>(null) }
    var lastBoostText by remember { mutableStateOf("") }
    var lastHudText by remember { mutableStateOf("") }
    if (activeMenu == FullscreenMenu.PICKER && !canOpenPicker) activeMenu = null
    if (activeMenu == FullscreenMenu.QUALITY && qualities.isEmpty()) activeMenu = null
    val qualityOpen = activeMenu == FullscreenMenu.QUALITY
    val speedOpen = activeMenu == FullscreenMenu.SPEED
    val pickerOpen = activeMenu == FullscreenMenu.PICKER
    if (longPressSpeed != null) lastBoostText = "▶▶ ${formatPlaybackSpeed(longPressSpeed)} 倍速播放中"
    (hud ?: hint)?.let { lastHudText = it }
    val timeout = LocalAccessibilityManager.current?.calculateRecommendedTimeoutMillis(
        originalTimeoutMillis = 4_000L, containsIcons = true, containsText = true, containsControls = true
    ) ?: 4_000L
    val idle = !pressed && !progress.scrubbing && hud == null && longPressSpeed == null && activeMenu == null
    LaunchedEffect(playing, foreground, talkBack) {
        if (!playing || talkBack || !foreground) visible = true
    }
    LaunchedEffect(visible, playing, idle, timeout, talkBack, foreground) {
        if (visible && playing && idle && !talkBack && foreground) {
            delay(timeout)
            visible = false
        }
    }
    LaunchedEffect(hint) {
        if (hint != null) {
            delay(700L)
            hint = null
        }
    }

    // Sibling hit targets keep the whole bar (including its gaps) out of the video detector.
    val barTouch = Modifier.pointerInput(Unit) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            pressed = true
            try {
                do {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                } while (event.changes.any { it.pressed })
            } finally {
                pressed = false
            }
        }
    }
    Box(Modifier.fillMaxSize()) {
        if (enabled && foreground && !pickerOpen) {
            DisposableEffect(progress) {
                onDispose {
                    progress.previewMs = null
                    onLongPressSpeedChange(null)
                }
            }
            VideoGestures(
                progress, brightness, fullscreen, talkBack, playing, selectedSpeed, edgeGuardDp,
                onTap = { visible = !visible },
                onDoubleTap = onTogglePlayback,
                onSeekTo = onSeekTo,
                onLongPressSpeedChange = onLongPressSpeedChange,
                onHint = { hint = it },
                onHud = { hud = it }
            )
        }
        val showChrome = visible || talkBack || !enabled
        AnimatedVisibility(
            visible = showChrome && fullscreen,
            enter = fadeIn(tween(fadeMs)),
            exit = fadeOut(tween(fadeMs)),
            modifier = Modifier.align(Alignment.TopCenter)
        ) {
            FullscreenBar(
                title = title,
                labels = qualities,
                selected = qualityIndex,
                expanded = qualityOpen,
                setExpanded = { open ->
                    activeMenu = if (open) FullscreenMenu.QUALITY
                        else if (activeMenu == FullscreenMenu.QUALITY) null else activeMenu
                },
                onSelect = onSelectQuality,
                selectedSpeed = selectedSpeed,
                speedExpanded = speedOpen,
                setSpeedExpanded = { open ->
                    activeMenu = if (open) FullscreenMenu.SPEED
                        else if (activeMenu == FullscreenMenu.SPEED) null else activeMenu
                },
                onSelectSpeed = onSelectSpeed,
                pickerTitle = pickerTitle,
                pickerOpen = pickerOpen,
                setPickerOpen = if (canOpenPicker) { open ->
                    activeMenu = if (open) FullscreenMenu.PICKER
                        else if (activeMenu == FullscreenMenu.PICKER) null else activeMenu
                } else null,
                pickerCompactGrid = pickerCompactGrid,
                pickerContent = {
                    FullscreenPickerPanelContent(
                        pickerTitle, pickerItems, pickerCurrentIndex, pickerCompactGrid,
                        seasonLabels, activeSeasonIndex, onSelectSeason,
                        pickerLoading, pickerError, onRetryPicker, pickerSeasonKey,
                        onSelect = { index ->
                            if (activeMenu == FullscreenMenu.PICKER) activeMenu = null
                            onSelectPickerItem?.invoke(index)
                        }
                    )
                },
                onNextEpisode = onNextEpisode,
                onExit = onToggleFullscreen,
                modifier = Modifier.then(barTouch)
            )
        }
        AnimatedVisibility(
            visible = showChrome && enabled && foreground,
            enter = fadeIn(tween(fadeMs)),
            exit = fadeOut(tween(fadeMs)),
            modifier = Modifier.align(Alignment.BottomCenter)
        ) {
            TransportBar(
                progress, fullscreen, onTogglePlayback, onSeekTo, onToggleFullscreen,
                Modifier.then(barTouch)
            )
        }
        AnimatedVisibility(
            visible = enabled && longPressSpeed != null && !pickerOpen,
            enter = fadeIn(tween(fadeMs)),
            exit = fadeOut(tween(fadeMs)),
            modifier = Modifier.align(Alignment.TopCenter)
        ) {
            Text(
                lastBoostText,
                color = Color.White,
                style = MaterialTheme.typography.labelLarge.tabular,
                modifier = Modifier
                    .then(if (fullscreen) Modifier.windowInsetsPadding(QuarkInsets.TopBar) else Modifier)
                    .padding(top = if (fullscreen && (visible || talkBack)) 56.dp else 12.dp)
                    .semantics { liveRegion = LiveRegionMode.Polite }
                    .background(Color.Black.copy(alpha = 0.78f), RoundedCornerShape(20.dp))
                    .padding(horizontal = 16.dp, vertical = 7.dp)
            )
        }
        AnimatedVisibility(
            visible = enabled && (hud != null || hint != null) && !pickerOpen,
            enter = fadeIn(tween(fadeMs)),
            exit = fadeOut(tween(fadeMs)),
            modifier = Modifier.align(Alignment.Center)
        ) {
            Text(
                lastHudText, color = Color.White, style = MaterialTheme.typography.titleSmall.tabular,
                modifier = Modifier
                    .semantics { liveRegion = LiveRegionMode.Polite }
                    .background(Color.Black.copy(alpha = 0.78f), RoundedCornerShape(12.dp))
                    .padding(horizontal = 18.dp, vertical = 10.dp)
            )
        }
    }
}

@Composable
private fun touchExplorationEnabled(): Boolean {
    val manager = LocalContext.current.getSystemService(AccessibilityManager::class.java)
    var enabled by remember(manager) { mutableStateOf(manager?.isTouchExplorationEnabled == true) }
    DisposableEffect(manager) {
        val listener = AccessibilityManager.TouchExplorationStateChangeListener { enabled = it }
        manager?.addTouchExplorationStateChangeListener(listener)
        onDispose { manager?.removeTouchExplorationStateChangeListener(listener) }
    }
    return enabled
}

private enum class Drag { SEEK, BRIGHTNESS, VOLUME, LONG_PRESS_SPEED }

@Composable
private fun VideoGestures(
    progress: PlayerProgress, brightness: WindowBrightness, fullscreen: Boolean, talkBack: Boolean,
    playing: Boolean, selectedSpeed: Float, edgeGuardDp: Dp,
    onTap: () -> Unit, onDoubleTap: () -> Unit, onSeekTo: (Long) -> Unit,
    onLongPressSpeedChange: (Float?) -> Unit,
    onHint: (String) -> Unit, onHud: (String?) -> Unit
) {
    val tap by rememberUpdatedState(onTap)
    val doubleTap by rememberUpdatedState(onDoubleTap)
    val seek by rememberUpdatedState(onSeekTo)
    val isPlaying by rememberUpdatedState(playing)
    val currentSpeed by rememberUpdatedState(selectedSpeed)
    val setBoost by rememberUpdatedState(onLongPressSpeedChange)
    val haptic = LocalHapticFeedback.current
    val context = LocalContext.current.applicationContext
    val volume = remember(context) { MusicVolume(context.getSystemService(AudioManager::class.java)) }

    fun brightnessLabel(delta: Float) = "亮度 ${(brightness.adjustBy(delta) * 100).roundToInt()}%"
    val adjustments = if (talkBack) Modifier.semantics {
        contentDescription = "画面亮度和媒体音量"
        customActions = listOf(
            CustomAccessibilityAction("调高亮度") { onHint(brightnessLabel(0.1f)); true },
            CustomAccessibilityAction("调低亮度") { onHint(brightnessLabel(-0.1f)); true },
            CustomAccessibilityAction("调高音量") { onHint(volume.step(1)); true },
            CustomAccessibilityAction("调低音量") { onHint(volume.step(-1)); true }
        )
    } else Modifier

    Spacer(Modifier.fillMaxSize().then(adjustments).pointerInput(progress, brightness, fullscreen, edgeGuardDp) {
        val edge = edgeGuardDp.toPx()
        val slop = viewConfiguration.touchSlop
        val timeout = viewConfiguration.doubleTapTimeoutMillis
        val longPressDelay = minOf(viewConfiguration.longPressTimeoutMillis, 380L)
        coroutineScope {
            var pendingTap: Job? = null
            var lastUp = 0L
            awaitEachGesture {
                val down = awaitFirstDown()
                val start = down.position
                val nearEdge = start.x <= edge || start.x >= size.width - edge ||
                    start.y <= edge || start.y >= size.height - edge
                // Reserve the second press before waiting for its release. A drag or long press cancels both taps.
                val second = pendingTap?.isActive == true && down.uptimeMillis - lastUp <= timeout
                pendingTap?.cancel()
                pendingTap = null
                var drag: Drag? = null
                var longPressJob: Job? = null
                val origin = progress.currentPosition()
                val duration = progress.durationMs
                var previousY = start.y
                var volumeLevel = 0f
                if (!nearEdge && !progress.scrubbing && isPlaying) {
                    longPressJob = launch {
                        delay(longPressDelay)
                        if (drag == null && isPlaying) {
                            drag = Drag.LONG_PRESS_SPEED
                            val boost = if (currentSpeed < 2.0f) 2.0f else 3.0f
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            setBoost(boost)
                        }
                    }
                }
                try {
                    while (true) {
                        val change = awaitPointerEvent().changes.singleOrNull() ?: break
                        if (change.id != down.id || change.isConsumed) break
                        val delta = change.position - start
                        if (drag == null && delta.getDistance() > slop) {
                            longPressJob?.cancel()
                            longPressJob = null
                            if (nearEdge || progress.scrubbing) break
                            drag = when {
                                abs(delta.x) >= abs(delta.y) -> Drag.SEEK
                                start.x < size.width / 2f -> Drag.BRIGHTNESS
                                else -> Drag.VOLUME
                            }
                            if (drag == Drag.SEEK && (!progress.seekable || duration <= 0L)) break
                            if (drag == Drag.VOLUME) volumeLevel = volume.current()
                        }
                        if (drag != null) {
                            val up = change.changedToUp() || !change.pressed
                            change.consume()
                            when (drag) {
                                Drag.LONG_PRESS_SPEED -> Unit
                                Drag.SEEK -> {
                                    val span = minOf(duration, 120_000L)
                                    val offset = (delta.x / size.width * span).roundToLong()
                                    val target = (origin + offset).coerceIn(0L, duration)
                                    progress.previewMs = target
                                    val sign = if (target >= origin) "+" else "−"
                                    onHud("${time(target)} / ${time(duration)} · $sign${time(abs(target - origin))}")
                                    if (up && progress.seekable) seek(target)
                                }
                                Drag.BRIGHTNESS, Drag.VOLUME -> {
                                    // Retain fractional volume steps even when a move is smaller than one index.
                                    val rise = (previousY - change.position.y) / size.height
                                    previousY = change.position.y
                                    if (drag == Drag.BRIGHTNESS) {
                                        onHud(brightnessLabel(rise))
                                    } else {
                                        volumeLevel = (volumeLevel + rise).coerceIn(0f, 1f)
                                        onHud(volume.adjust(volumeLevel))
                                    }
                                }
                            }
                            if (up) break
                        } else if (change.changedToUp()) {
                            longPressJob?.cancel()
                            longPressJob = null
                            change.consume()
                            if (change.uptimeMillis - down.uptimeMillis < viewConfiguration.longPressTimeoutMillis) {
                                if (second) doubleTap() else {
                                    lastUp = change.uptimeMillis
                                    pendingTap = launch {
                                        delay(timeout)
                                        tap()
                                    }
                                }
                            }
                            break
                        }
                    }
                } finally {
                    longPressJob?.cancel()
                    if (drag == Drag.LONG_PRESS_SPEED) setBoost(null)
                    if (drag == Drag.SEEK) progress.previewMs = null
                    onHud(null)
                }
            }
        }
    })
}

private class MusicVolume(private val audio: AudioManager?) {
    private val stream = AudioManager.STREAM_MUSIC
    private var max = 1
    private var index = 0

    fun current(): Float {
        max = (audio?.getStreamMaxVolume(stream) ?: 0).coerceAtLeast(1)
        index = audio?.getStreamVolume(stream) ?: 0
        return index / max.toFloat()
    }

    fun step(delta: Int) = adjust((current() + delta / max.toFloat()).coerceIn(0f, 1f))

    fun adjust(level: Float): String {
        if (audio == null || audio.isVolumeFixed) return "设备音量不可调"
        val step = (level * max).roundToInt()
        return try {
            if (step != index) {
                audio.setStreamVolume(stream, step, 0)
                index = audio.getStreamVolume(stream)
            }
            "音量 ${(index * 100f / max).roundToInt()}%"
        } catch (_: SecurityException) {
            "设备音量不可调"
        }
    }
}

@Composable
private fun FullscreenBar(
    title: String,
    labels: List<String>,
    selected: Int,
    expanded: Boolean,
    setExpanded: (Boolean) -> Unit,
    onSelect: (Int) -> Unit,
    selectedSpeed: Float,
    speedExpanded: Boolean,
    setSpeedExpanded: (Boolean) -> Unit,
    onSelectSpeed: (Float) -> Unit,
    pickerTitle: String,
    pickerOpen: Boolean,
    setPickerOpen: ((Boolean) -> Unit)?,
    pickerCompactGrid: Boolean,
    pickerContent: @Composable () -> Unit,
    onNextEpisode: (() -> Unit)?,
    onExit: () -> Unit,
    modifier: Modifier
) {
    val menuGroup = remember { InWindowMenuSwitchGroup() }
    Row(
        modifier.fillMaxWidth().background(Brush.verticalGradient(listOf(Color(0xD9000000), Color.Transparent)))
            .windowInsetsPadding(QuarkInsets.TopBar).padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(onClick = onExit, modifier = Modifier.size(48.dp)) {
            Icon(QuarkIcons.Back, "返回，退出全屏", tint = Color.White)
        }
        Text(
            title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
            color = Color.White, style = MaterialTheme.typography.titleMedium
        )
        if (setPickerOpen != null) {
            KinoMenuPanelBox(
                expanded = pickerOpen,
                onDismissRequest = { setPickerOpen(false) },
                panelSpec = if (pickerCompactGrid) InWindowMenuPanelSpec(targetWidthDp = 340.dp)
                    else InWindowMenuPanelSpec(maxWidthDp = 320.dp, maxHeightDp = 360.dp),
                switchGroup = menuGroup,
                onSwitchActivate = { setPickerOpen(true) },
                panelContent = pickerContent
            ) {
                TextButton(
                    onClick = { setPickerOpen(true) },
                    modifier = Modifier.heightIn(min = 48.dp).semantics {
                        contentDescription = "打开${pickerTitle}列表"
                    }
                ) {
                    Text(pickerTitle, color = Color.White)
                    Icon(QuarkIcons.Down, null, Modifier.size(18.dp), tint = Color.White)
                }
            }
        }
        SpeedMenuBox(
            expanded = speedExpanded,
            switchGroup = menuGroup,
            onSwitchActivate = { setSpeedExpanded(true) },
            selectedSpeed = selectedSpeed,
            onDismiss = { setSpeedExpanded(false) },
            onSelect = {
                setSpeedExpanded(false)
                onSelectSpeed(it)
            }
        ) {
            val speedLabel = if (selectedSpeed == 1.0f) "倍速" else formatPlaybackSpeed(selectedSpeed)
            TextButton(
                onClick = { setSpeedExpanded(true) },
                modifier = Modifier.heightIn(min = 48.dp).semantics {
                    contentDescription = "播放倍速，当前 ${formatPlaybackSpeed(selectedSpeed)}"
                }
            ) {
                Text(speedLabel, color = Color.White)
                Icon(QuarkIcons.Down, null, Modifier.size(18.dp), tint = Color.White)
            }
        }
        if (labels.isNotEmpty()) {
            KinoMenuBox(
                expanded = expanded,
                onDismissRequest = { setExpanded(false) },
                switchGroup = menuGroup,
                onSwitchActivate = { setExpanded(true) },
                menuContent = {
                    labels.forEachIndexed { index, label ->
                        PlaybackMenuItem(
                            label, selected == index,
                            onClick = {
                                setExpanded(false)
                                if (index != selected) onSelect(index)
                            }
                        )
                    }
                }
            ) {
                TextButton(
                    onClick = { setExpanded(true) },
                    modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = "切换画质" }
                ) {
                    Text(labels.getOrNull(selected) ?: "画质", color = Color.White)
                    Icon(QuarkIcons.Down, null, Modifier.size(18.dp), tint = Color.White)
                }
            }
        }
        if (onNextEpisode != null) {
            IconButton(onClick = onNextEpisode, modifier = Modifier.size(48.dp)) {
                Icon(QuarkIcons.Next, "下一集", tint = Color.White)
            }
        }
    }
}

@Composable
private fun PlaybackMenuItem(label: String, current: Boolean, onClick: () -> Unit) {
    val palette = QuarkTheme.palette
    DropdownMenuItem(
        modifier = Modifier.semantics { selected = current },
        text = {
            Text(
                label, Modifier.clearAndSetSemantics { contentDescription = label },
                color = if (current) palette.brand else palette.ink,
                fontWeight = if (current) FontWeight.Bold else null,
                maxLines = 2, overflow = TextOverflow.Ellipsis
            )
        },
        trailingIcon = if (current) {
            { Icon(QuarkIcons.Check, null, Modifier.size(18.dp), tint = palette.brand) }
        } else null,
        onClick = onClick
    )
}

@Composable
private fun FullscreenPickerPanelContent(
    pickerTitle: String,
    pickerItems: List<PlayerPickerItem>,
    pickerCurrentIndex: Int,
    pickerCompactGrid: Boolean,
    seasonLabels: List<String>,
    activeSeasonIndex: Int,
    onSelectSeason: ((Int) -> Unit)?,
    pickerLoading: Boolean,
    pickerError: Issue?,
    onRetryPicker: (() -> Unit)?,
    pickerSeasonKey: String,
    onSelect: (Int) -> Unit
) {
    val palette = QuarkTheme.palette
    BoxWithConstraints {
        val short = maxHeight < 260.dp
        val padding = if (short) 4.dp else 10.dp
        val ready = !pickerLoading && pickerError == null
        val file = pickerItems.getOrNull(pickerCurrentIndex)?.fileName
        val width = if (pickerCompactGrid) maxWidth else {
            val measurer = androidx.compose.ui.text.rememberTextMeasurer()
            val style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold)
            val density = androidx.compose.ui.platform.LocalDensity.current
            remember(pickerItems, measurer, style, density, maxWidth) {
                // Reserve room for the check icon and horizontal item padding.
                with(density) {
                    val limit = (maxWidth - 72.dp).roundToPx()
                    var widest = 0
                    for (item in pickerItems) {
                        widest = maxOf(widest, measurer.measure(item.fullLabel, style, maxLines = 1).size.width)
                        if (widest >= limit) break
                    }
                    (widest.toDp() + 72.dp).coerceIn(minWidth, maxWidth)
                }
            }
        }
        Column(Modifier.width(width)) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = if (short) 6.dp else 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(pickerTitle, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
                Text(
                    when {
                        !ready -> ""
                        pickerCompactGrid -> " · 共 ${pickerItems.size} 集"
                        else -> " · 共 ${pickerItems.size} 项"
                    },
                    Modifier.weight(1f), color = palette.sub, style = MaterialTheme.typography.bodySmall.tabular
                )
            }
            if (seasonLabels.size > 1 && onSelectSeason != null) {
                Box(Modifier.padding(horizontal = 12.dp)) {
                    SeasonChoices(seasonLabels, activeSeasonIndex, onSelectSeason)
                }
            }
            HorizontalDivider(thickness = 0.5.dp, color = palette.rule)
            val body = Modifier.fillMaxWidth().weight(1f, fill = false)
            when {
                pickerLoading -> Box(body.height(112.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(Modifier.size(28.dp), color = palette.brand)
                }
                pickerError != null -> Column(
                    body.padding(horizontal = 12.dp, vertical = padding),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(pickerError.message, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (onRetryPicker != null) TextButton(onClick = onRetryPicker) { Text("重试") }
                }
                pickerCompactGrid -> {
                    val grid = rememberLazyGridState()
                    LaunchedEffect(pickerSeasonKey, pickerCurrentIndex, pickerItems.size) {
                        if (pickerCurrentIndex in pickerItems.indices) grid.scrollToItem(pickerCurrentIndex)
                    }
                    LazyVerticalGrid(
                        columns = GridCells.Adaptive(52.dp), state = grid, modifier = body,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = padding),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        itemsIndexed(
                            pickerItems,
                            key = { index, item -> "${pickerSeasonKey}_${index}_${item.id}" }
                        ) { index, item ->
                            VideoChoice(item.shortLabel, item.fullLabel, index == pickerCurrentIndex, centered = true) {
                                onSelect(index)
                            }
                        }
                    }
                }
                else -> {
                    val list = rememberLazyListState()
                    val grouped = remember(pickerItems) {
                        pickerItems.mapNotNull { it.section }.filter { it.isNotBlank() }.distinct().size > 1
                    }
                    LaunchedEffect(pickerSeasonKey, pickerCurrentIndex, pickerItems.size) {
                        if (pickerCurrentIndex in pickerItems.indices) list.scrollToItem(pickerCurrentIndex)
                    }
                    LazyColumn(modifier = body, state = list, contentPadding = PaddingValues(vertical = padding)) {
                        itemsIndexed(
                            pickerItems,
                            key = { index, item -> "${pickerSeasonKey}_${index}_${item.id}" }
                        ) { index, item ->
                            if (grouped && !item.section.isNullOrBlank() &&
                                item.section != pickerItems.getOrNull(index - 1)?.section
                            ) {
                                Text(
                                    item.section, Modifier.padding(horizontal = 16.dp, vertical = 4.dp).semantics { heading() },
                                    style = MaterialTheme.typography.labelMedium, color = palette.sub
                                )
                            }
                            PlaybackMenuItem(item.fullLabel, index == pickerCurrentIndex) { onSelect(index) }
                        }
                    }
                }
            }
            if (!short && ready && !file.isNullOrBlank()) {
                HorizontalDivider(thickness = 0.5.dp, color = palette.rule)
                Text(
                    "当前文件：$file", Modifier.padding(horizontal = 12.dp, vertical = padding),
                    style = MaterialTheme.typography.bodySmall, color = palette.sub,
                    maxLines = 2, overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
internal fun SpeedMenuBox(
    expanded: Boolean,
    selectedSpeed: Float,
    onDismiss: () -> Unit,
    onSelect: (Float) -> Unit,
    switchGroup: InWindowMenuSwitchGroup? = null,
    onSwitchActivate: (() -> Unit)? = null,
    anchor: @Composable () -> Unit
) {
    KinoMenuBox(
        expanded = expanded,
        onDismissRequest = onDismiss,
        switchGroup = switchGroup,
        onSwitchActivate = onSwitchActivate,
        menuContent = {
            SPEED_OPTIONS.forEach { option ->
                PlaybackMenuItem(formatPlaybackSpeed(option), option == selectedSpeed) { onSelect(option) }
            }
        },
        anchor = anchor
    )
}

@Composable
private fun TransportBar(
    progress: PlayerProgress, fullscreen: Boolean, onTogglePlayback: () -> Unit,
    onSeekTo: (Long) -> Unit, onToggleFullscreen: () -> Unit, modifier: Modifier
) {
    val duration = progress.durationMs
    val position = progress.previewMs ?: progress.positionMs
    val readout = "${time(position)} / ${time(duration)}"
    Column(
        modifier.fillMaxWidth().background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xE6000000))))
            .then(if (fullscreen) Modifier.windowInsetsPadding(QuarkInsets.BottomBar) else Modifier)
            .padding(horizontal = 8.dp, vertical = 2.dp)
    ) {
        // Dedicated scrubber row prevents 200% font clipping and nearly doubles scrub width on phones.
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                time(position), Modifier.clearAndSetSemantics {},
                color = Color.White, style = MaterialTheme.typography.bodySmall.tabular, maxLines = 1
            )
            Slider(
                value = if (duration > 0) (position.toFloat() / duration).coerceIn(0f, 1f) else 0f,
                onValueChange = { progress.previewMs = (it * duration).roundToLong().coerceIn(0L, duration) },
                onValueChangeFinished = {
                    progress.previewMs?.let(onSeekTo)
                    progress.previewMs = null
                },
                enabled = progress.seekable,
                modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                    .semantics {
                        contentDescription = "播放进度"
                        stateDescription = readout
                    },
                colors = SliderDefaults.colors(
                    thumbColor = Color.White, activeTrackColor = Color.White,
                    inactiveTrackColor = Color.White.copy(alpha = 0.4f)
                )
            )
            Text(
                time(duration), Modifier.clearAndSetSemantics {},
                color = Color.White.copy(alpha = 0.85f), style = MaterialTheme.typography.bodySmall.tabular, maxLines = 1
            )
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            IconButton(
                onClick = onTogglePlayback,
                modifier = Modifier.size(48.dp).semantics { contentDescription = if (progress.playRequested) "暂停" else "播放" }
            ) {
                if (progress.playRequested) {
                    Canvas(Modifier.size(22.dp)) {
                        for (x in listOf(0.33f, 0.67f)) {
                            drawLine(Color.White, Offset(size.width * x, size.height * 0.18f),
                                Offset(size.width * x, size.height * 0.82f), 3.6.dp.toPx(), StrokeCap.Round)
                        }
                    }
                } else Icon(QuarkIcons.Play, null, tint = Color.White)
            }
            Spacer(Modifier.width(4.dp))
            SkipButton(false, progress, onSeekTo)
            Spacer(Modifier.width(4.dp))
            SkipButton(true, progress, onSeekTo)
            Spacer(Modifier.weight(1f))
            IconButton(
                onClick = onToggleFullscreen,
                modifier = Modifier.size(48.dp).semantics { contentDescription = if (fullscreen) "退出全屏" else "进入全屏" }
            ) {
                Canvas(Modifier.size(22.dp)) {
                    val corner = size.width * if (fullscreen) 0.36f else 0.12f
                    val end = size.width * if (fullscreen) 0.12f else 0.36f
                    repeat(4) {
                        rotate(90f * it) {
                            drawLine(Color.White, Offset(corner, corner), Offset(end, corner), 2.dp.toPx(), StrokeCap.Round)
                            drawLine(Color.White, Offset(corner, corner), Offset(corner, end), 2.dp.toPx(), StrokeCap.Round)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SkipButton(forward: Boolean, progress: PlayerProgress, onSeekTo: (Long) -> Unit) {
    IconButton(
        onClick = {
            val delta = if (forward) 10_000L else -10_000L
            onSeekTo((progress.currentPosition() + delta).coerceIn(0L, progress.durationMs))
        },
        enabled = progress.seekable,
        modifier = Modifier.size(48.dp).semantics { contentDescription = if (forward) "快进 10 秒" else "快退 10 秒" }
    ) {
        Text(
            if (forward) "+10" else "−10", Modifier.clearAndSetSemantics {},
            color = Color.White.copy(alpha = if (progress.seekable) 1f else 0.45f),
            fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.labelLarge
        )
    }
}

private fun time(ms: Long): String {
    val seconds = ms.coerceAtLeast(0L) / 1_000
    return if (seconds >= 3_600) {
        String.format(Locale.ROOT, "%d:%02d:%02d", seconds / 3_600, seconds / 60 % 60, seconds % 60)
    } else String.format(Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60)
}

@Composable
internal fun SeasonChoices(
    labels: List<String>, selected: Int, select: ((Int) -> Unit)?
) {
    if (labels.size < 2 || select == null) return
    val scroll = rememberLazyListState()
    LaunchedEffect(selected, labels.size) {
        if (selected in labels.indices && scroll.layoutInfo.visibleItemsInfo.none { it.index == selected }) {
            scroll.scrollToItem(selected)
        }
    }
    androidx.compose.foundation.lazy.LazyRow(
        state = scroll, horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
    ) {
        itemsIndexed(labels) { index, label ->
            FilterChip(
                selected = selected == index,
                onClick = { select(index) },
                label = {
                    Text(label, maxLines = 1, modifier = Modifier.widthIn(max = 210.dp),
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                }
            )
        }
    }
}
