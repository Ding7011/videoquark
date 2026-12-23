package com.quarkmedia.player

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.util.UnstableApi

internal val Blue = Color(0xFF294CBC)
internal val Navy = Color(0xFF182342)
internal val Slate = Color(0xFF56627B)
private val Day = lightColorScheme(primary = Blue, onPrimary = Color.White, background = Color(0xFFF6F7FC),
    surface = Color.White, onSurface = Navy, onBackground = Navy, onSurfaceVariant = Slate,
    surfaceVariant = Color(0xFFEDF0F8), primaryContainer = Color(0xFFE5EBFF), outlineVariant = Color(0xFFDFE4EF))
private val Night = darkColorScheme(primary = Color(0xFFABC3FF), onPrimary = Color(0xFF101525),
    background = Color(0xFF101525), surface = Color(0xFF1A2238), onSurface = Color(0xFFF2F5FF),
    onBackground = Color(0xFFF2F5FF), onSurfaceVariant = Color(0xFFB3BFD9),
    surfaceVariant = Color(0xFF232E46), primaryContainer = Color(0xFF26385B), outlineVariant = Color(0xFF32405C))

@UnstableApi
class MainActivity : ComponentActivity() {
    private val model: DebugModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) Night else Day) {
                val screen by model.screen.collectAsStateWithLifecycle()
                var dialog by remember { mutableStateOf("") }
                val current = screen
                val back: () -> Unit = {
                    if (current is Screen.Browser && !model.canBack) dialog = "logout" else model.back()
                }
                BackHandler(enabled = current != Screen.Welcome, onBack = back)
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    when (current) {
                        Screen.Welcome -> Ticket(null, { model.login() }, model::sample, back) { model.openQuark(this@MainActivity, it) }
                        is Screen.Login -> Ticket(current, { model.login() }, model::sample, back) { model.openQuark(this@MainActivity, it) }
                        is Screen.Browser -> Browser(current, model, back, { dialog = "again" }, { dialog = "logout" })
                        is Screen.Watch -> Watch(current, model, back)
                    }
                }
                if (dialog.isNotBlank()) {
                    val again = dialog == "again"
                    AlertDialog(onDismissRequest = { dialog = "" },
                        title = { Text(if (again) "重新扫码核对账号？" else "退出测试账号？") },
                        text = { Text(if (again) "本次会话将结束。再次登录后，仅在本机比较两次账号标识是否一致。"
                            else "将先保存播放进度并清除本机当前登录凭证，网盘文件与本机账号历史会保留。") },
                        confirmButton = { TextButton(onClick = {
                            dialog = ""
                            if (again) model.login(compare = true) else model.logout()
                        }) { Text(if (again) "重新扫码" else "退出") } },
                        dismissButton = { TextButton(onClick = { dialog = "" }) { Text("取消") } })
                }
            }
        }
    }

    override fun onStart() { super.onStart(); model.onForeground() }
    override fun onStop() { model.onBackground(); super.onStop() }
}

@Composable
internal fun Primary(label: String, action: () -> Unit) {
    Button(onClick = action, modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp),
        shape = RoundedCornerShape(16.dp)) {
        Text(label, style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
internal fun Notice(body: String, modifier: Modifier = Modifier) {
    Text(body, modifier, color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodyMedium)
}
