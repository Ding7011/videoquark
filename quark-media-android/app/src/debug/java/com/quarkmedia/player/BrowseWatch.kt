package com.quarkmedia.player

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.view.WindowManager
import android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.DefaultTimeBar
import androidx.media3.ui.PlayerView
import androidx.media3.ui.TimeBar
import com.quarkmedia.player.data.local.MediaType
import com.quarkmedia.player.domain.Entry
import com.quarkmedia.player.domain.Issue
import com.quarkmedia.player.domain.ResolvedSource
import com.quarkmedia.player.domain.qualityLabel
import com.quarkmedia.player.player.CoordinatorState
import com.quarkmedia.player.player.PlaybackErrorKind
import com.quarkmedia.player.player.PlaybackStatus
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import java.util.Locale

@Composable
private fun Top(label: String, back: () -> Unit, actions: @Composable RowScope.() -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = back, modifier = Modifier.heightIn(min = 48.dp)) { Text("返回") }
        Text(label, Modifier.weight(1f), fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        actions()
    }
}

@Composable
private fun EntryRow(entry: Entry, enabled: Boolean, click: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(onClick = click, enabled = enabled, color = colors.surface, shape = RoundedCornerShape(16.dp)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 15.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(if (entry.folder) "目录" else "视频",
                Modifier.background(if (entry.folder) colors.primaryContainer else colors.surfaceVariant, RoundedCornerShape(8.dp))
                    .padding(9.dp, 6.dp), fontSize = 13.sp, color = colors.primary)
            Text(entry.name, Modifier.weight(1f), maxLines = 3, overflow = TextOverflow.Ellipsis)
            Text("›", color = colors.onSurfaceVariant, fontSize = 24.sp)
        }
    }
}

private fun playbackTime(ms: Long): String {
    val seconds = ms.coerceAtLeast(0L) / 1000
    return "%02d:%02d".format(Locale.ROOT, seconds / 60, seconds % 60)
}

@Composable
@UnstableApi
private fun AccountCard(s: Screen.Browser, model: DebugModel, again: () -> Unit) {
    var confirmClear by remember { mutableStateOf(false) }
    Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = RoundedCornerShape(16.dp)) {
        Column(Modifier.fillMaxWidth().padding(16.dp, 12.dp, 16.dp, 4.dp)) {
            Text(when {
                model.guestSession -> "临时浏览模式 · 不保存观看记录"
                model.sameAccount == true -> "本次与上次账号标识一致"
                model.sameAccount == false -> "本次与上次账号标识不同"
                else -> "账号已确认 · 目录读取成功"
            }, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)
            if (model.guestSession) {
                if (model.diagnosticSummary.isNotBlank()) Notice(model.diagnosticSummary)
            } else {
                Text("继续观看", Modifier.padding(top = 12.dp, bottom = 4.dp), fontWeight = FontWeight.SemiBold)
                if (s.continueWatching.isEmpty()) Notice("当前账号暂无未看完的视频")
                s.continueWatching.forEach { record ->
                    val type = if (record.mediaType == MediaType.TV) "剧集" else "电影"
                    Notice("$type　${playbackTime(record.positionMs)} / ${playbackTime(record.durationMs)}")
                }
                TextButton(onClick = { confirmClear = true }, enabled = !s.busy) { Text("清除观看记录") }
            }
            s.clearHistoryMessage?.let { Notice(it) }
            TextButton(onClick = again) { Text("重新扫码核对账号") }
        }
    }
    if (confirmClear && !model.guestSession) {
        AlertDialog(onDismissRequest = { confirmClear = false },
            title = { Text("清除观看记录？") },
            text = { Text("仅清除当前账号在本机的观看记录，保留网盘文件与目录偏好。") },
            confirmButton = {
                TextButton(enabled = !s.busy, onClick = {
                    confirmClear = false
                    model.clearCurrentAccountHistory()
                }) { Text("确认清除") }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("取消") } })
    }
}

@Composable
@UnstableApi
fun Browser(s: Screen.Browser, model: DebugModel, back: () -> Unit, again: () -> Unit, logout: () -> Unit) {
    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
        Top(s.folder.name, back) {
            TextButton(onClick = { model.list() }, enabled = !s.busy) { Text("刷新") }
            TextButton(onClick = logout) { Text("退出") }
        }
        if (s.folder.fid != "0") {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                FilledTonalButton(onClick = { model.watchFolder(s.folder, asMovie = false) },
                    enabled = !s.busy, modifier = Modifier.weight(1f)) { Text("剧集播") }
                FilledTonalButton(onClick = { model.watchFolder(s.folder, asMovie = true) },
                    enabled = !s.busy, modifier = Modifier.weight(1f)) { Text("电影播") }
            }
        }
        if (s.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (s.error != null) {
            Text(s.error.message, Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                color = MaterialTheme.colorScheme.error)
            if (s.error == Issue.SESSION) TextButton(onClick = again) { Text("重新登录") }
        }
        key(s.folder.fid) {
            LazyColumn(contentPadding = PaddingValues(16.dp, 8.dp, 16.dp, 24.dp),
                verticalArrangement = Arrangement.spacedBy(9.dp)) {
                if (s.folder.fid == "0") item { AccountCard(s, model, again) }
                item { Notice("已加载 ${s.entries.size} 项 · 仅显示文件夹和视频") }
                items(s.entries, key = { it.fid }) { entry ->
                    EntryRow(entry, !s.busy) { if (entry.folder) model.list(target = entry) else model.watch(entry) }
                }
                if (s.entries.isEmpty() && !s.more && !s.busy) item {
                    Notice("当前目录没有文件夹或可识别的视频。", Modifier.padding(vertical = 32.dp))
                }
                if (s.more) item {
                    OutlinedButton(onClick = { model.list(append = true) }, enabled = !s.busy,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("加载更多") }
                }
            }
        }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

@Composable
@UnstableApi
private fun PlaybackEvents(model: DebugModel, player: Player, ended: Boolean, scrubbing: Boolean) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val dragging by rememberUpdatedState(scrubbing)
    LaunchedEffect(player, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (isActive && player === model.playback.player) {
                model.onProgressTick(
                    positionMs = player.currentPosition,
                    durationMs = player.duration.coerceAtLeast(0L),
                    playing = model.playback.status.value.playing,
                    foreground = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED),
                    scrubbing = dragging
                )
                delay(1_000L)
            }
        }
    }
    LaunchedEffect(player, ended) {
        if (ended && player === model.playback.player && player.playbackState == Player.STATE_ENDED) {
            model.onEnded()
        }
    }
    // Buffering also clears isPlaying. Only a change in play intent signals a pause.
    DisposableEffect(player, lifecycle) {
        val listener = object : Player.Listener {
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (!playWhenReady && player === model.playback.player && player.playerError == null &&
                    player.playbackState != Player.STATE_ENDED && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                    model.onPaused()
                }
            }
        }
        player.addListener(listener)
        onDispose { player.removeListener(listener) }
    }
}

@Composable
@UnstableApi
private fun WatchWindow(activity: Activity?, model: DebugModel, status: PlaybackStatus, restoreBrightness: () -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val window = activity?.window
    val keepOn by rememberUpdatedState(status.playing && !status.buffering && !status.ended &&
        !status.recovering && !status.recoveryExhausted && status.errorCode == null && status.errorKind == null)
    val flag = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
    fun syncKeepOn() {
        if (window == null) return
        val enabled = keepOn && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        if (enabled == (window.attributes.flags and flag != 0)) return
        if (enabled) window.addFlags(flag) else window.clearFlags(flag)
    }
    SideEffect { syncKeepOn() }
    // Playback changes must not reset an active brightness test.
    DisposableEffect(window, lifecycle, model) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> {
                    model.onForeground()
                    syncKeepOn()
                }
                Lifecycle.Event.ON_STOP, Lifecycle.Event.ON_DESTROY -> {
                    restoreBrightness()
                    window?.clearFlags(flag)
                    if (event == Lifecycle.Event.ON_STOP) model.onBackground()
                }
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            restoreBrightness()
            window?.clearFlags(flag)
            lifecycle.removeObserver(observer)
        }
    }

    if (model.fullscreen && activity != null && window != null) {
        DisposableEffect(activity, window) {
            val controller = WindowInsetsControllerCompat(window, window.decorView)
            val behavior = controller.systemBarsBehavior
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
            activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            onDispose {
                restoreBrightness()
                controller.show(WindowInsetsCompat.Type.systemBars())
                controller.systemBarsBehavior = behavior
                activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
        }
    }
}

// A requested rotation can recreate the Activity. Only the detached, application-context
// view crosses that boundary. The host, its Activity and the scrub listener stay local.
@UnstableApi
private class VideoHandoff : ViewModel() {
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

@Composable
@UnstableApi
private fun VideoSurface(player: Player?, onScrubbing: (Boolean) -> Unit) {
    val handoff = viewModel { VideoHandoff() }
    val listener = remember {
        object : TimeBar.OnScrubListener {
            override fun onScrubStart(timeBar: TimeBar, position: Long) = onScrubbing(true)
            override fun onScrubMove(timeBar: TimeBar, position: Long) = Unit
            override fun onScrubStop(timeBar: TimeBar, position: Long, canceled: Boolean) = onScrubbing(false)
        }
    }
    val progressId = androidx.media3.ui.R.id.exo_progress
    AndroidView(
        modifier = Modifier.fillMaxSize(),
        factory = { context ->
            val video = handoff.detached ?: PlayerView(context.applicationContext).apply {
                setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
                setShowNextButton(false)
                setShowPreviousButton(false)
            }
            handoff.detached = null
            video.findViewById<DefaultTimeBar>(progressId)?.addListener(listener)
            VideoHost(context, video)
        },
        onRelease = { host ->
            val video = host.video
            video.findViewById<DefaultTimeBar>(progressId)?.removeListener(listener)
            host.removeView(video)
            if (host.context.findActivity()?.isChangingConfigurations == true) handoff.detached = video
            else video.player = null
        },
        update = {
            if (it.video.player !== player) {
                onScrubbing(false)
                it.video.player = player
            }
        }
    )
}

@Composable
private fun <T> Choices(
    items: List<T>, selected: Int, label: (T) -> String, select: (Int) -> Unit
) {
    val scroll = rememberLazyListState()
    LaunchedEffect(selected) {
        if (selected in items.indices) scroll.scrollToItem(selected)
    }
    LazyRow(state = scroll, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        itemsIndexed(items) { index, item ->
            FilterChip(selected = index == selected, onClick = { select(index) },
                label = { Text(label(item), Modifier.widthIn(max = 260.dp), maxLines = 3, overflow = TextOverflow.Ellipsis) })
        }
    }
}

@Composable
@UnstableApi
private fun SourceChoices(source: ResolvedSource?, coord: CoordinatorState, model: DebugModel) {
    val selected = coord.currentIndex
    val deepNotice = "仅加载当前目录的视频。如需播放子目录中的视频，请返回并进入相应目录。"
    when (source) {
        is ResolvedSource.Series -> {
            Text("选集", fontWeight = FontWeight.SemiBold)
            if (coord.missingPreviousFile) Notice("上次观看的文件已不存在，请重新选集")
            if (source.plan.fallbackToNaturalOrder) Notice("无法可靠识别集数，已按文件名自然排序")
            if (source.hasDeepSubfolders) Notice(deepNotice)
            if (source.plan.items.isEmpty()) Notice("当前目录没有可播放的剧集")
            else Choices(source.plan.items, selected, { it.displayLabel }, model::selectEpisode)
        }
        is ResolvedSource.MovieFolder -> {
            if (selected < 0) {
                if (source.lastFileMissing) Notice("上次观看的文件已不存在，请重新选择版本")
                else if (source.ambiguous) Notice("存在多个版本，请手动选择")
            }
            if (source.hasDeepSubfolders) Notice(deepNotice)
            Text("正片版本", fontWeight = FontWeight.SemiBold)
            if (source.features.isEmpty()) Notice("当前目录没有可识别的正片")
            else Choices(source.features, selected, { it.name }, model::selectEpisode)
            if (source.extras.isNotEmpty()) {
                Text("预告与花絮", fontWeight = FontWeight.SemiBold)
                val offset = source.features.size
                Choices(source.extras, selected - offset, { it.name }) { model.selectEpisode(offset + it) }
            }
        }
        is ResolvedSource.SingleFile, null -> Unit
    }
    if (coord.streams.isNotEmpty()) {
        Text("画质", fontWeight = FontWeight.SemiBold)
        Choices(coord.streams, coord.qualityIndex, { it.quality.qualityLabel() }, model::quality)
    }
}

@Composable
@UnstableApi
private fun PlaybackFeedback(issue: Issue?, status: PlaybackStatus, model: DebugModel, restoreBrightness: () -> Unit) {
    val kind = status.errorKind
    val sessionExpired = issue == Issue.SESSION || kind == PlaybackErrorKind.ACCOUNT_SESSION_EXPIRED
    val message = when {
        sessionExpired -> "账号登录已失效，请重新登录"
        issue == Issue.FORBIDDEN || kind == PlaybackErrorKind.MEDIA_FORBIDDEN -> "当前账号无权访问此资源，可选择其他视频"
        status.recovering -> "临时地址已过期，正在自动续签（最多 1 次）…"
        status.recoveryExhausted -> "自动续签未能恢复播放，请手动重试"
        issue != null -> issue.message
        kind == PlaybackErrorKind.NETWORK -> "网络连接失败，请检查网络后重试"
        kind == PlaybackErrorKind.DECODER -> "视频解码失败，请更换画质或重试"
        kind != null || status.errorCode != null -> "视频播放失败，请手动重试"
        else -> return
    }
    Surface(Modifier.widthIn(max = 460.dp), shape = RoundedCornerShape(16.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (status.recovering) {
                Notice(message)
            } else {
                Text(message, color = MaterialTheme.colorScheme.error)
                if (sessionExpired) Primary("重新登录") {
                    restoreBrightness()
                    model.login(compare = true)
                } else Primary("手动重试", model::manualRetry)
            }
        }
    }
}

@Composable
@UnstableApi
private fun PlaybackInfo(sample: Boolean, status: PlaybackStatus, coord: CoordinatorState, model: DebugModel) {
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp)) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(if (sample) "设备自检" else "播放状态", fontWeight = FontWeight.SemiBold)
            Notice("画面　" + (status.firstFrameMs?.let { "首帧 ${it} ms" } ?: "尚未检测到首帧"))
            Notice("声音　" + if (status.audioStarted) "音轨已开始输出" else "尚未检测到音频输出")
            if (!sample) {
                val metrics = coord.prefetchMetrics
                Notice("预取 请求/复用/过期回退　${metrics.requestCount}/${metrics.reuseCount}/${metrics.expiredFallbackCount}")
                if (model.progressWarning) {
                    Text("观看进度可能未保存，请稍后重试", color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}

@Composable
@UnstableApi
fun Watch(s: Screen.Watch, model: DebugModel, back: () -> Unit) {
    val status by model.playback.status.collectAsStateWithLifecycle()
    val player = model.playback.playerFlow.collectAsStateWithLifecycle().value
    val coord by model.coordinatorState.collectAsStateWithLifecycle()
    val fullscreen = model.fullscreen
    val activity = LocalContext.current.findActivity()
    val window = activity?.window
    var brightness by remember(window) { mutableFloatStateOf(BRIGHTNESS_OVERRIDE_NONE) }
    fun setBrightness(value: Float) {
        if (window == null) return
        val attrs = window.attributes
        if (attrs.screenBrightness != value) window.attributes = attrs.apply { screenBrightness = value }
        brightness = value
    }
    fun restoreBrightness() = setBrightness(BRIGHTNESS_OVERRIDE_NONE)
    fun leave() {
        restoreBrightness()
        back()
    }
    fun exitFullscreen() {
        restoreBrightness()
        model.exitFullscreen()
    }
    WatchWindow(activity, model, status, ::restoreBrightness)
    BackHandler(enabled = !fullscreen, onBack = ::leave)
    BackHandler(enabled = fullscreen, onBack = ::exitFullscreen)

    var scrubbing by remember { mutableStateOf(false) }
    if (!s.sample && player != null) PlaybackEvents(model, player, status.ended, scrubbing)
    val issue = s.error ?: coord.errorIssue
    val scroll = rememberScrollState()
    val page = if (fullscreen) Modifier else Modifier.windowInsetsPadding(WindowInsets.safeDrawing).verticalScroll(scroll)
    Column(Modifier.fillMaxSize().then(page)) {
        if (!fullscreen) {
            Top(if (s.sample) "本地播放测试" else "网盘播放测试", ::leave) {
                Button(onClick = model::enterFullscreen, enabled = player != null) { Text("全屏") }
            }
        }
        // Keep the AndroidView at one call site. Fullscreen changes only its bounds and surrounding controls.
        val size = if (fullscreen) Modifier.fillMaxSize() else Modifier.fillMaxWidth().aspectRatio(16f / 9)
        Box(size.background(Color.Black), contentAlignment = Alignment.Center) {
            VideoSurface(player) { scrubbing = it }
            if (player == null) {
                when {
                    issue != null -> Text("片源不可用", color = Color.White)
                    coord.loading || s.source == null -> CircularProgressIndicator(color = Color.White)
                    s.items.isEmpty() -> Text("当前目录没有可播放的视频", color = Color.White)
                    else -> Text("请选择要播放的视频", color = Color.White)
                }
            }
            if (fullscreen) {
                PlaybackFeedback(issue, status, model, ::restoreBrightness)
                Button(onClick = ::exitFullscreen, modifier = Modifier.align(Alignment.TopEnd)
                    .windowInsetsPadding(WindowInsets.safeDrawing).padding(12.dp)) { Text("退出全屏") }
            }
        }
        if (!fullscreen) {
            Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(s.entry.name, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                PlaybackFeedback(issue, status, model, ::restoreBrightness)
                if (!s.sample) SourceChoices(s.source, coord, model)
                PlaybackInfo(s.sample, status, coord, model)
                Column {
                    val level = if (brightness == BRIGHTNESS_OVERRIDE_NONE) "跟随系统" else "${(brightness * 100).toInt()}%"
                    Text("亮度测试 · $level", fontWeight = FontWeight.SemiBold)
                    Slider(value = if (brightness == BRIGHTNESS_OVERRIDE_NONE) 0.5f else brightness,
                        onValueChange = ::setBrightness, valueRange = 0.05f..1f)
                    OutlinedButton(onClick = ::restoreBrightness) { Text("恢复系统亮度") }
                }
                if (s.sample) {
                    Notice("12 秒彩条和测试音。请确认计时在走动，并能听到声音。本地样片仅用于设备自检。")
                    Primary("返回扫码登录", ::leave)
                }
            }
        }
    }
}
