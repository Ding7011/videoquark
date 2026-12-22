package com.quarkmedia.player

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.ViewGroup
import android.view.WindowManager
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import com.quarkmedia.player.domain.Entry
import com.quarkmedia.player.domain.Issue
import com.quarkmedia.player.domain.qualityLabel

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

@Composable
@UnstableApi
fun Browser(s: Screen.Browser, model: DebugModel, back: () -> Unit, again: () -> Unit, logout: () -> Unit) {
    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
        Top(s.folder.name, back) {
            TextButton(onClick = { model.list() }, enabled = !s.busy) { Text("刷新") }
            TextButton(onClick = logout) { Text("退出") }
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
                if (s.folder.fid == "0") item {
                    Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = RoundedCornerShape(16.dp)) {
                        Column(Modifier.fillMaxWidth().padding(16.dp, 12.dp, 16.dp, 4.dp)) {
                            Text(when {
                                model.guestSession -> "临时浏览模式 · 未识别稳定账号 ID（不写入持久历史）"
                                model.sameAccount == true -> "本次与上次账号标识一致"
                                model.sameAccount == false -> "本次与上次账号标识不同"
                                else -> "账号已确认 · 目录读取成功"
                            }, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)
                            if (model.guestSession && model.diagnosticSummary.isNotBlank()) {
                                Notice(model.diagnosticSummary)
                            }
                            TextButton(onClick = again) { Text("重新扫码核对账号") }
                        }
                    }
                }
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
fun Watch(s: Screen.Watch, model: DebugModel, back: () -> Unit) {
    val status by model.playback.status.collectAsStateWithLifecycle()
    val player by model.playback.playerFlow.collectAsStateWithLifecycle()
    val lifecycleOwner = LocalLifecycleOwner.current
    val window = LocalContext.current.findActivity()?.window
    DisposableEffect(status.playing, lifecycleOwner, window) {
        fun syncKeepOn() {
            val active = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            if (status.playing && active) window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        syncKeepOn()
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP || event == Lifecycle.Event.ON_DESTROY) {
                window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else if (event == Lifecycle.Event.ON_START) {
                syncKeepOn()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }
    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).verticalScroll(rememberScrollState())) {
        Top(if (s.sample) "本地播放测试" else "网盘播放测试", back)
        Box(Modifier.fillMaxWidth().aspectRatio(16f / 9).background(Color.Black), contentAlignment = Alignment.Center) {
            if (player != null) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { context ->
                        PlayerView(context).apply {
                            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT)
                            setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
                            setShowNextButton(false)
                            setShowPreviousButton(false)
                        }
                    },
                    onRelease = { it.player = null },
                    update = { it.player = player }
                )
            } else if (s.error == null) CircularProgressIndicator(color = Color.White)
            else Text("片源不可用", color = Color.White)
        }
        Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(s.entry.name, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            if (!s.sample && s.streams.isNotEmpty()) {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    s.streams.forEachIndexed { n, item ->
                        FilterChip(selected = s.index == n, onClick = { model.quality(n) },
                            label = { Text(item.quality.qualityLabel()) })
                    }
                }
            }
            if (s.error != null || status.errorCode != null) {
                Text(s.error?.message ?: "视频播放失败 · 错误码 ${status.errorCode}",
                    color = MaterialTheme.colorScheme.error)
                if (s.error == Issue.SESSION) Primary("重新登录") { model.login(compare = true) }
                else Primary("重新加载") { if (s.sample) model.sample() else model.watch(s.entry) }
            }
            Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp)) {
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(if (s.sample) "设备自检" else "播放状态", fontWeight = FontWeight.SemiBold)
                    Notice("画面　" + (status.firstFrameMs?.let { "首帧 ${it} ms" } ?: "尚未检测到首帧"))
                    Notice("声音　" + if (status.audioStarted) "音轨已开始输出" else "尚未检测到音频输出")
                }
            }
            Notice(if (s.sample) "12 秒彩条和测试音。请确认计时在走动，并能听到声音。本地样片仅用于设备自检。"
                else "请确认画面和声音正常。返回后可选择另一个网盘视频。")
            if (s.sample) Primary("返回扫码登录", back)
        }
    }
}
