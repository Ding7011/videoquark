package com.quarkmedia.player.ui.player

import android.content.Context
import android.content.pm.ActivityInfo
import android.provider.Settings
import android.view.View
import android.view.Window
import android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
import android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlin.math.roundToInt
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import com.quarkmedia.player.domain.Issue
import com.quarkmedia.player.domain.qualityLabel
import com.quarkmedia.player.player.CoordinatorState
import com.quarkmedia.player.player.PlaybackErrorKind
import com.quarkmedia.player.player.PlaybackSession
import com.quarkmedia.player.player.PlaybackStatus
import com.quarkmedia.player.ui.theme.AdaptiveLayout
import com.quarkmedia.player.ui.theme.QuarkIcons
import com.quarkmedia.player.ui.theme.QuarkTheme
import com.quarkmedia.player.ui.theme.tabular
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

@UnstableApi
@Composable
fun VideoPlayerPanel(
    title: String,
    playbackSession: PlaybackSession,
    coordinatorState: CoordinatorState,
    sourceError: Issue?,
    fullscreen: Boolean,
    onFullscreenChange: (Boolean) -> Unit,
    onSelectQuality: (Int) -> Unit,
    onManualRetry: () -> Unit,
    onRelogin: () -> Unit,
    onProgressTick: (positionMs: Long, durationMs: Long, playing: Boolean, foreground: Boolean, scrubbing: Boolean) -> Unit,
    onPaused: () -> Unit,
    onEnded: () -> Unit,
    hasNextEpisode: Boolean = false,
    onNextEpisode: (() -> Unit)? = null,
    maxPlayerHeight: Dp? = null,
    playerCornerRadius: Dp = 0.dp,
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
    val player = playbackSession.playerFlow.collectAsStateWithLifecycle().value
    val status by playbackSession.status.collectAsStateWithLifecycle()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val window = LocalActivity.current?.window
    val brightness = remember(window, lifecycle) { WindowBrightness(window, lifecycle) }
    val issue = sourceError ?: coordinatorState.errorIssue
    val failed = issue != null || status.errorKind != null || status.errorCode != null || status.recoveryExhausted
    val enabled = player != null && !failed && !status.recovering && !coordinatorState.loading
    var selectedSpeed by rememberSaveable { mutableFloatStateOf(1.0f) }
    var longPressSpeed by remember { mutableStateOf<Float?>(null) }
    val effectiveSpeed = longPressSpeed ?: selectedSpeed
    LaunchedEffect(status.playing, enabled, fullscreen) {
        if (!status.playing || !enabled) longPressSpeed = null
    }
    LaunchedEffect(player, effectiveSpeed) {
        if (player != null && player === playbackSession.player) {
            player.setPlaybackSpeed(effectiveSpeed)
        }
    }
    DisposableEffect(player, playbackSession) {
        onDispose {
            longPressSpeed = null
            if (player != null && player === playbackSession.player) {
                player.setPlaybackSpeed(selectedSpeed)
            }
        }
    }
    val progress = remember(player, playbackSession) {
        PlayerProgress {
            if (player != null && player === playbackSession.player) player.currentPosition.coerceAtLeast(0L) else 0L
        }
    }
    val qualities = remember(coordinatorState.streams) {
        coordinatorState.streams.mapIndexed { index, stream ->
            // Only expose known quality names, never arbitrary server responses.
            when (stream.quality.lowercase()) {
                "normal", "low", "high", "super", "2k", "4k" -> stream.quality.qualityLabel()
                else -> "画质 ${index + 1}"
            }
        }
    }

    fun exitFullscreen() {
        longPressSpeed = null
        brightness.restore()
        onFullscreenChange(false)
    }
    BackHandler(enabled = fullscreen, onBack = ::exitFullscreen)
    PlayerWindow(fullscreen, brightness, playbackSession, player, enabled)
    PlaybackEvents(playbackSession, player, progress, status.playing, onProgressTick, onPaused, onEnded)

    Column(Modifier.fillMaxWidth()) {
        // Changing bounds must not replace the AndroidView or prepare the media again.
        val bounds = if (fullscreen) {
            Modifier.fillMaxSize()
        } else {
            val frameShape = if (playerCornerRadius > 0.dp) RoundedCornerShape(playerCornerRadius) else null
            Modifier.fillMaxWidth()
                .videoFrameBounds(maxPlayerHeight)
                .then(if (frameShape != null) Modifier.clip(frameShape) else Modifier)
        }
        Box(bounds.background(Color.Black), contentAlignment = Alignment.Center) {
            VideoSurface(player)
            PlaybackFeedback(
                issue, status, coordinatorState, player != null, failed, fullscreen,
                onManualRetry, onRelogin = {
                    brightness.restore()
                    onRelogin()
                }
            )
            PlayerGestureOverlay(
                title = title,
                progress = progress,
                playing = status.playing,
                enabled = enabled,
                fullscreen = fullscreen,
                brightness = brightness,
                qualities = qualities,
                qualityIndex = coordinatorState.qualityIndex,
                onSelectQuality = onSelectQuality,
                selectedSpeed = selectedSpeed,
                longPressSpeed = longPressSpeed,
                onSelectSpeed = { selectedSpeed = it },
                onLongPressSpeedChange = { longPressSpeed = it },
                onTogglePlayback = {
                    if (player != null && player === playbackSession.player) player.togglePlayback()
                },
                onSeekTo = { targetMs ->
                    if (player != null && player === playbackSession.player && progress.seekable) {
                        player.seekTo(targetMs.coerceIn(0L, progress.durationMs))
                    }
                },
                onToggleFullscreen = { if (fullscreen) exitFullscreen() else onFullscreenChange(true) },
                onNextEpisode = onNextEpisode.takeIf { hasNextEpisode },
                pickerTitle = pickerTitle,
                pickerItems = pickerItems,
                pickerCurrentIndex = pickerCurrentIndex,
                pickerCompactGrid = pickerCompactGrid,
                pickerLoading = pickerLoading,
                pickerError = pickerError,
                onRetryPicker = onRetryPicker,
                pickerSeasonKey = pickerSeasonKey,
                pickerPlayingExtra = pickerPlayingExtra,
                seasonLabels = seasonLabels,
                activeSeasonIndex = activeSeasonIndex,
                onSelectSeason = onSelectSeason,
                onSelectPickerItem = onSelectPickerItem
            )
        }
        if (!fullscreen && (qualities.isNotEmpty() || player != null)) {
            QualityAndSpeedBar(
                labels = qualities,
                selected = coordinatorState.qualityIndex,
                onSelect = onSelectQuality,
                selectedSpeed = selectedSpeed,
                onSelectSpeed = { selectedSpeed = it }
            )
        }
    }
}

/**
 * Sizes the non-fullscreen player box to 16:9 while strictly capping height to [maxHeight]
 * so controls and TransportBar are never clipped inside a verticalScroll container.
 */
private fun Modifier.videoFrameBounds(maxHeight: Dp?): Modifier = layout { measurable, constraints ->
    val width = constraints.maxWidth
    val idealHeight = (width * 9f / 16f).roundToInt()
    val maxAllowed = maxHeight?.roundToPx()?.coerceAtMost(constraints.maxHeight) ?: constraints.maxHeight
    val height = idealHeight.coerceAtMost(maxAllowed).coerceAtLeast(constraints.minHeight)
    val placeable = measurable.measure(Constraints.fixed(width, height))
    layout(width, height) { placeable.placeRelative(0, 0) }
}

private fun Player.togglePlayback() {
    if (playbackState == Player.STATE_ENDED) {
        seekTo(0L)
        play()
    } else if (playWhenReady) pause() else play()
}

@Stable
internal class PlayerProgress(val currentPosition: () -> Long) {
    var positionMs by mutableLongStateOf(0L)
        private set
    var durationMs by mutableLongStateOf(0L)
        private set
    var seekable by mutableStateOf(false)
        private set
    var playRequested by mutableStateOf(false)
        private set
    var previewMs by mutableStateOf<Long?>(null)
    val scrubbing get() = previewMs != null

    fun update(player: Player) {
        positionMs = currentPosition()
        durationMs = player.duration.coerceAtLeast(0L)
        seekable = durationMs > 0L && player.isCurrentMediaItemSeekable
        playRequested = player.playWhenReady && player.playbackState != Player.STATE_ENDED
    }
}

@UnstableApi
@Composable
private fun PlaybackEvents(
    session: PlaybackSession, player: Player?, progress: PlayerProgress, playing: Boolean,
    onProgressTick: (Long, Long, Boolean, Boolean, Boolean) -> Unit,
    onPaused: () -> Unit, onEnded: () -> Unit
) {
    if (player == null) return
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val tick by rememberUpdatedState(onProgressTick)
    val paused by rememberUpdatedState(onPaused)
    val ended by rememberUpdatedState(onEnded)
    DisposableEffect(player, lifecycle) {
        val listener = object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                if (player === session.player) progress.update(player)
            }

            // Buffering changes isPlaying without a pause request.
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (!playWhenReady && player === session.player && player.playerError == null &&
                    player.playbackState != Player.STATE_ENDED && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                ) paused()
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED && player === session.player) ended()
            }
        }
        if (player === session.player) {
            player.addListener(listener)
            progress.update(player)
            if (player.playbackState == Player.STATE_ENDED) ended()
        }
        onDispose { player.removeListener(listener) }
    }
    LaunchedEffect(player, lifecycle, playing) {
        if (!playing) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (isActive && player === session.player) {
                if (player.isPlaying) {
                    progress.update(player)
                    tick(progress.positionMs, progress.durationMs, player.isPlaying,
                        lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED), progress.scrubbing)
                }
                delay(1_000L)
            }
        }
    }
}

internal class WindowBrightness(private val window: Window?, private val lifecycle: Lifecycle) {
    private var level = BRIGHTNESS_OVERRIDE_NONE

    private fun current(): Float {
        val attrs = window?.attributes ?: return 0.5f
        if (attrs.screenBrightness >= 0f) return attrs.screenBrightness.coerceIn(0.01f, 1f)
        val system = try {
            Settings.System.getInt(window.context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, -1)
        } catch (_: SecurityException) {
            -1
        }
        return if (system < 0) 0.5f else (system / 255f).coerceIn(0.01f, 1f)
    }

    fun adjustBy(delta: Float): Float {
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            val start = if (level == BRIGHTNESS_OVERRIDE_NONE) current() else level
            applyLevel((start + delta).coerceIn(0.01f, 1f))
        }
        return level
    }

    fun restore() = applyLevel(BRIGHTNESS_OVERRIDE_NONE)

    private fun applyLevel(value: Float) {
        if (window != null) {
            val attrs = window.attributes
            if (attrs.screenBrightness != value) {
                attrs.screenBrightness = value
                window.attributes = attrs
            }
        }
        level = value
    }
}

@UnstableApi
@Composable
private fun PlayerWindow(
    fullscreen: Boolean, brightness: WindowBrightness, session: PlaybackSession, player: Player?, enabled: Boolean
) {
    val activity = LocalActivity.current ?: return
    val window = activity.window
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val available by rememberUpdatedState(enabled)

    fun syncKeepOn() {
        val current = session.player
        val keep = available && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) &&
            current?.isPlaying == true && current.playerError == null
        if (keep == (window.attributes.flags and FLAG_KEEP_SCREEN_ON != 0)) return
        if (keep) window.addFlags(FLAG_KEEP_SCREEN_ON) else window.clearFlags(FLAG_KEEP_SCREEN_ON)
    }

    SideEffect { syncKeepOn() }
    DisposableEffect(window, lifecycle, session) {
        fun resetWindow() {
            brightness.restore()
            window.clearFlags(FLAG_KEEP_SCREEN_ON)
        }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> syncKeepOn()
                Lifecycle.Event.ON_STOP, Lifecycle.Event.ON_DESTROY -> resetWindow()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            resetWindow()
            lifecycle.removeObserver(observer)
        }
    }
    // Clear on the player event itself, including buffering and errors, before recomposition.
    DisposableEffect(window, lifecycle, session, player) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) = syncKeepOn()

            override fun onPlayerError(error: PlaybackException) {
                if (player === session.player) window.clearFlags(FLAG_KEEP_SCREEN_ON)
            }
        }
        player?.addListener(listener)
        onDispose { player?.removeListener(listener) }
    }
    if (fullscreen) {
        val configuration = LocalConfiguration.current
        val forceLandscape = remember(activity, configuration) {
            AdaptiveLayout.shouldForceLandscapeInFullscreen(activity.isInMultiWindowMode)
        }
        DisposableEffect(activity, window) {
            val controller = WindowInsetsControllerCompat(window, window.decorView)
            val previousBehavior = controller.systemBarsBehavior
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
            onDispose {
                brightness.restore()
                controller.show(WindowInsetsCompat.Type.systemBars())
                controller.systemBarsBehavior = previousBehavior
            }
        }
        DisposableEffect(activity, forceLandscape) {
            if (forceLandscape) {
                activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            }
            onDispose {
                if (forceLandscape && !activity.isChangingConfigurations) {
                    activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                }
            }
        }
    }
}

@UnstableApi
private class PlayerViewHandoff : ViewModel() {
    var detached: PlayerView? = null

    override fun onCleared() {
        detached?.player = null
        detached = null
    }
}

@UnstableApi
private class VideoHost(context: Context, val video: PlayerView) : FrameLayout(context) {
    init { addView(video) }
}

@UnstableApi
@Composable
private fun VideoSurface(player: Player?) {
    val activity = LocalActivity.current
    val handoff = viewModel { PlayerViewHandoff() }
    AndroidView(
        modifier = Modifier.fillMaxSize(),
        factory = { context ->
            val video = handoff.detached ?: PlayerView(context.applicationContext).apply {
                useController = false
                setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            }
            handoff.detached = null
            VideoHost(context, video)
        },
        update = { host ->
            if (host.video.player !== player) host.video.player = player
        },
        onRelease = { host ->
            host.video.player = null
            host.removeView(host.video)
            if (activity?.isChangingConfigurations == true) handoff.detached = host.video
        }
    )
}

@Composable
private fun PlaybackFeedback(
    issue: Issue?, status: PlaybackStatus, state: CoordinatorState, hasPlayer: Boolean,
    failure: Boolean, fullscreen: Boolean, onManualRetry: () -> Unit, onRelogin: () -> Unit
) {
    val kind = status.errorKind
    val relogin = issue == Issue.SESSION || kind == PlaybackErrorKind.ACCOUNT_SESSION_EXPIRED
    val forbidden = issue == Issue.FORBIDDEN || kind == PlaybackErrorKind.MEDIA_FORBIDDEN
    val message = when {
        relogin -> "账号登录已失效，请重新登录"
        forbidden -> "当前账号无权访问此资源，请选择其他视频"
        status.recovering -> "临时地址已过期，正在自动续签…"
        issue != null -> issue.message
        status.recoveryExhausted || kind == PlaybackErrorKind.MEDIA_EXPIRED -> "临时地址已过期，自动续签未能恢复播放"
        kind == PlaybackErrorKind.NETWORK -> "网络连接失败，请检查网络后重试"
        kind == PlaybackErrorKind.DECODER -> "视频解码失败，请更换画质或重试"
        failure -> "视频播放失败，请手动重试"
        state.missingPreviousFile -> "上次观看的文件已不存在，请重新选择视频"
        !hasPlayer && !state.loading && state.items.isNotEmpty() -> "请选择要播放的视频"
        state.loading || status.buffering || !hasPlayer -> "正在加载视频…"
        else -> return
    }
    val busy = status.recovering || (!failure && !state.missingPreviousFile &&
        (state.loading || status.buffering || !hasPlayer && state.items.isEmpty()))
    val currentFileName = state.items.getOrNull(state.currentIndex)?.name?.takeIf { it.isNotBlank() }
    Column(
        Modifier.fillMaxSize().background(if (busy) Color.Black.copy(alpha = 0.56f) else Color.Black)
            .padding(horizontal = 16.dp, vertical = if (fullscreen) 48.dp else 0.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically)
    ) {
        if (busy) CircularProgressIndicator(Modifier.size(26.dp), color = Color.White, strokeWidth = 3.dp)
        Text(message, color = Color.White, textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyMedium)
        if (failure && !relogin && currentFileName != null) {
            Text(
                "当前文件：$currentFileName",
                color = Color.White.copy(alpha = 0.72f),
                textAlign = TextAlign.Center,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (relogin) {
            Button(onClick = onRelogin, modifier = Modifier.heightIn(min = 48.dp)) { Text("重新登录") }
        } else if (failure && !forbidden && !status.recovering) {
            Button(onClick = onManualRetry, modifier = Modifier.heightIn(min = 48.dp)) { Text("手动重试") }
        }
    }
}

@Composable
private fun QualityAndSpeedBar(
    labels: List<String>,
    selected: Int,
    onSelect: (Int) -> Unit,
    selectedSpeed: Float,
    onSelectSpeed: (Float) -> Unit
) {
    val palette = QuarkTheme.palette
    val scroll = rememberLazyListState()
    var speedMenuOpen by remember { mutableStateOf(false) }
    LaunchedEffect(labels, selected) {
        if (selected in labels.indices) scroll.scrollToItem(selected)
    }
    Column(Modifier.fillMaxWidth().background(palette.card)) {
        Row(
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (labels.isNotEmpty()) {
                Text("画质", color = palette.sub, style = MaterialTheme.typography.labelLarge)
                LazyRow(
                    state = scroll,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 5.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    itemsIndexed(labels) { index, label ->
                        FilterChip(
                            selected = index == selected, onClick = { if (index != selected) onSelect(index) },
                            label = { Text(label) },
                            leadingIcon = if (index == selected) {
                                { Icon(QuarkIcons.Check, null, Modifier.size(16.dp)) }
                            } else null,
                            colors = FilterChipDefaults.filterChipColors(
                                containerColor = palette.well, labelColor = palette.sub,
                                selectedContainerColor = palette.brand, selectedLabelColor = palette.onBrand,
                                selectedLeadingIconColor = palette.onBrand
                            ),
                            border = null
                        )
                    }
                }
            } else {
                Spacer(Modifier.weight(1f))
            }
            SpeedMenuBox(
                expanded = speedMenuOpen,
                selectedSpeed = selectedSpeed,
                onDismiss = { speedMenuOpen = false },
                onSelect = {
                    speedMenuOpen = false
                    onSelectSpeed(it)
                }
            ) {
                val activeSpeed = selectedSpeed != 1.0f
                val speedText = if (activeSpeed) formatPlaybackSpeed(selectedSpeed) else "倍速"
                FilterChip(
                    selected = activeSpeed,
                    onClick = { speedMenuOpen = true },
                    modifier = Modifier.semantics {
                        contentDescription = "播放倍速，当前 ${formatPlaybackSpeed(selectedSpeed)}"
                    },
                    label = { Text(speedText, style = MaterialTheme.typography.labelLarge.tabular) },
                    trailingIcon = { Icon(QuarkIcons.Down, null, Modifier.size(16.dp)) },
                    colors = FilterChipDefaults.filterChipColors(
                        containerColor = palette.well, labelColor = palette.sub,
                        iconColor = palette.sub,
                        selectedContainerColor = palette.brand, selectedLabelColor = palette.onBrand,
                        selectedTrailingIconColor = palette.onBrand
                    ),
                    border = null
                )
            }
        }
        HorizontalDivider(thickness = 0.5.dp, color = palette.rule)
    }
}
