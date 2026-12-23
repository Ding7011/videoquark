package com.quarkmedia.player.ui.player

import android.media.AudioManager
import android.view.accessibility.AccessibilityManager
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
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
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import com.quarkmedia.player.ui.theme.QuarkIcons
import com.quarkmedia.player.ui.theme.QuarkInsets
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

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
    onTogglePlayback: () -> Unit,
    onSeekTo: (Long) -> Unit,
    onToggleFullscreen: () -> Unit,
    onNextEpisode: (() -> Unit)?
) {
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val foreground = lifecycle.isAtLeast(Lifecycle.State.STARTED)
    val talkBack = touchExplorationEnabled()
    var visible by remember(fullscreen, enabled, foreground) { mutableStateOf(true) }
    var pressed by remember { mutableStateOf(false) }
    var qualityOpen by remember(fullscreen) { mutableStateOf(false) }
    var hud by remember { mutableStateOf<String?>(null) }
    var hint by remember { mutableStateOf<String?>(null) }
    val timeout = LocalAccessibilityManager.current?.calculateRecommendedTimeoutMillis(
        originalTimeoutMillis = 4_000L, containsIcons = true, containsText = true, containsControls = true
    ) ?: 4_000L
    val idle = !pressed && !progress.scrubbing && hud == null && !qualityOpen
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
        if (enabled && foreground) {
            DisposableEffect(progress) {
                onDispose { progress.previewMs = null }
            }
            VideoGestures(
                progress, brightness, fullscreen, talkBack,
                onTap = { visible = !visible },
                onDoubleTap = {
                    hint = if (progress.playRequested) "已暂停" else "播放"
                    onTogglePlayback()
                },
                onSeekTo = onSeekTo,
                onHint = { hint = it },
                onHud = { hud = it }
            )
        }
        if (visible || talkBack || !enabled) {
            if (fullscreen) {
                FullscreenBar(
                    title, qualities, qualityIndex, qualityOpen, { qualityOpen = it },
                    onSelectQuality, onNextEpisode, onToggleFullscreen,
                    Modifier.align(Alignment.TopCenter).then(barTouch)
                )
            }
            if (enabled && foreground) {
                TransportBar(
                    progress, fullscreen, onTogglePlayback, onSeekTo, onToggleFullscreen,
                    Modifier.align(Alignment.BottomCenter).then(barTouch)
                )
            }
        }
        if (enabled) {
            (hud ?: hint)?.let { message ->
                Text(
                    message, color = Color.White, style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.align(Alignment.Center)
                        .semantics { liveRegion = LiveRegionMode.Polite }
                        .background(Color.Black.copy(alpha = 0.78f), RoundedCornerShape(12.dp))
                        .padding(horizontal = 18.dp, vertical = 10.dp)
                )
            }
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

private enum class Drag { SEEK, BRIGHTNESS, VOLUME }

@Composable
private fun VideoGestures(
    progress: PlayerProgress, brightness: WindowBrightness, fullscreen: Boolean, talkBack: Boolean,
    onTap: () -> Unit, onDoubleTap: () -> Unit, onSeekTo: (Long) -> Unit,
    onHint: (String) -> Unit, onHud: (String?) -> Unit
) {
    val tap by rememberUpdatedState(onTap)
    val doubleTap by rememberUpdatedState(onDoubleTap)
    val seek by rememberUpdatedState(onSeekTo)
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

    Spacer(Modifier.fillMaxSize().then(adjustments).pointerInput(progress, brightness, fullscreen) {
        val edge = 24.dp.toPx()
        val slop = viewConfiguration.touchSlop
        val timeout = viewConfiguration.doubleTapTimeoutMillis
        coroutineScope {
            var pendingTap: Job? = null
            var lastUp = 0L
            awaitEachGesture {
                val down = awaitFirstDown()
                val start = down.position
                val nearEdge = start.x <= edge || start.x >= size.width - edge ||
                    start.y <= edge || start.y >= size.height - edge
                // Reserve the second press before waiting for its release. A drag cancels both taps.
                val second = pendingTap?.isActive == true && down.uptimeMillis - lastUp <= timeout
                pendingTap?.cancel()
                pendingTap = null
                var drag: Drag? = null
                val origin = progress.currentPosition()
                val duration = progress.durationMs
                var previousY = start.y
                var volumeLevel = 0f
                try {
                    while (true) {
                        val change = awaitPointerEvent().changes.singleOrNull() ?: break
                        if (change.id != down.id || change.isConsumed) break
                        val delta = change.position - start
                        if (drag == null && delta.getDistance() > slop) {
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
                            val up = change.changedToUp()
                            change.consume()
                            when (drag) {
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
    title: String, labels: List<String>, selected: Int, expanded: Boolean, setExpanded: (Boolean) -> Unit,
    onSelect: (Int) -> Unit, onNextEpisode: (() -> Unit)?, onExit: () -> Unit, modifier: Modifier
) {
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
        if (labels.isNotEmpty()) {
            Box {
                TextButton(
                    onClick = { setExpanded(true) },
                    modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = "切换画质" }
                ) {
                    Text(labels.getOrNull(selected) ?: "画质", color = Color.White)
                    Icon(QuarkIcons.Down, null, Modifier.size(18.dp), tint = Color.White)
                }
                DropdownMenu(expanded = expanded, onDismissRequest = { setExpanded(false) }) {
                    labels.forEachIndexed { index, label ->
                        DropdownMenuItem(
                            text = { Text(label) },
                            modifier = Modifier.semantics { this.selected = selected == index },
                            trailingIcon = if (index == selected) {
                                { Icon(QuarkIcons.Check, null, Modifier.size(18.dp)) }
                            } else null,
                            onClick = {
                                setExpanded(false)
                                if (index != selected) onSelect(index)
                            }
                        )
                    }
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
private fun TransportBar(
    progress: PlayerProgress, fullscreen: Boolean, onTogglePlayback: () -> Unit,
    onSeekTo: (Long) -> Unit, onToggleFullscreen: () -> Unit, modifier: Modifier
) {
    Row(
        modifier.fillMaxWidth().background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xE6000000))))
            .then(if (fullscreen) Modifier.windowInsetsPadding(QuarkInsets.BottomBar) else Modifier)
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        SkipButton(false, progress, onSeekTo)
        IconButton(
            onClick = onTogglePlayback,
            modifier = Modifier.size(48.dp).semantics { contentDescription = if (progress.playRequested) "暂停" else "播放" }
        ) {
            if (progress.playRequested) {
                Canvas(Modifier.size(24.dp)) {
                    for (x in listOf(0.33f, 0.67f)) {
                        drawLine(Color.White, Offset(size.width * x, size.height * 0.18f),
                            Offset(size.width * x, size.height * 0.82f), 4.dp.toPx(), StrokeCap.Round)
                    }
                }
            } else Icon(QuarkIcons.Play, null, tint = Color.White)
        }
        SkipButton(true, progress, onSeekTo)
        val duration = progress.durationMs
        val position = progress.previewMs ?: progress.positionMs
        val readout = "${time(position)} / ${time(duration)}"
        Box(Modifier.weight(1f).height(62.dp)) {
            Text(
                readout, Modifier.align(Alignment.TopCenter).clearAndSetSemantics {},
                color = Color.White, style = MaterialTheme.typography.labelSmall, maxLines = 1
            )
            Slider(
                value = if (duration > 0) (position.toFloat() / duration).coerceIn(0f, 1f) else 0f,
                onValueChange = { progress.previewMs = (it * duration).roundToLong().coerceIn(0L, duration) },
                onValueChangeFinished = {
                    progress.previewMs?.let(onSeekTo)
                    progress.previewMs = null
                },
                enabled = progress.seekable,
                modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().heightIn(min = 48.dp)
                    .semantics {
                        contentDescription = "播放进度"
                        stateDescription = readout
                    },
                colors = SliderDefaults.colors(
                    thumbColor = Color.White, activeTrackColor = Color.White,
                    inactiveTrackColor = Color.White.copy(alpha = 0.4f)
                )
            )
        }
        IconButton(
            onClick = onToggleFullscreen,
            modifier = Modifier.size(48.dp).semantics { contentDescription = if (fullscreen) "退出全屏" else "进入全屏" }
        ) {
            Canvas(Modifier.size(24.dp)) {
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
