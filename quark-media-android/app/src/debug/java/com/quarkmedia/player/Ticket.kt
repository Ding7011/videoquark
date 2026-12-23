package com.quarkmedia.player

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Bitmap
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.*
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.quarkmedia.player.domain.SignInStep
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private fun qrBitmap(link: String): ImageBitmap {
    val bits = QRCodeWriter().encode(link, BarcodeFormat.QR_CODE, 840, 840,
        mapOf(EncodeHintType.MARGIN to 4, EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M))
    val size = bits.width
    val pixels = IntArray(size * size) { if (bits[it % size, it / size]) 0xFF101525.toInt() else -1 }
    return Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888).asImageBitmap()
}

@Composable
private fun Code(link: String) {
    val bitmap by produceState<ImageBitmap?>(null, link) {
        value = withContext(Dispatchers.Default) { qrBitmap(link) }
    }
    Box(Modifier.size(228.dp).background(Color.White, RoundedCornerShape(16.dp))
        .border(1.dp, Color(0xFFE2E7F4), RoundedCornerShape(16.dp)).padding(5.dp),
        contentAlignment = Alignment.Center) {
        bitmap?.let { Image(it, "夸克登录二维码", Modifier.fillMaxSize(), filterQuality = FilterQuality.None) }
            ?: CircularProgressIndicator()
    }
}

@Composable
private fun TicketHeader() {
    Row(Modifier.fillMaxWidth().background(Color.White).padding(start = 22.dp, end = 10.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Canvas(Modifier.size(19.dp, 14.dp)) {
                    for ((i, c) in listOf(Color(0xFFFF89A6), Blue).withIndex()) {
                        val x = (4 + 7 * i).dp.toPx()
                        drawLine(c, Offset(x + 4.dp.toPx(), 2.dp.toPx()), Offset(x, size.height - 2.dp.toPx()),
                            strokeWidth = 4.dp.toPx(), cap = StrokeCap.Round)
                    }
                }
                Text(" 私人影院", color = Blue, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            }
            Spacer(Modifier.height(8.dp))
            Text("夸克影视仓", color = Navy, fontSize = 26.sp, fontWeight = FontWeight.Bold, lineHeight = 33.sp)
            Spacer(Modifier.height(4.dp))
            Text("连接你的夸克网盘", color = Slate, fontSize = 14.sp)
        }
        Image(painterResource(R.drawable.qk), null, Modifier.fillMaxWidth(0.39f).aspectRatio(1f))
    }
}

@Composable
private fun ScanMark() {
    val ink = MaterialTheme.colorScheme.primary
    Box(Modifier.size(72.dp).background(MaterialTheme.colorScheme.primaryContainer, RoundedCornerShape(22.dp)),
        contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(36.dp)) {
            val s = size.width
            val stroke = Stroke(2.5.dp.toPx())
            for ((x, y) in listOf(0f to 0f, 0.6f to 0f, 0f to 0.6f)) {
                drawRoundRect(ink, Offset(s*(x+.05f), s*(y+.05f)), Size(.29f*s,.29f*s),
                    CornerRadius(2.dp.toPx()), style = stroke)
                drawCircle(ink, s*.047f, Offset(s*(x+.195f), s*(y+.195f)))
            }
            for ((x, y) in listOf(6 to 6, 8 to 6, 9 to 8, 6 to 8, 7 to 9)) {
                drawRect(ink, Offset(x*s/10f, y*s/10f), Size(s*.1f,s*.1f))
            }
        }
    }
}

@Composable
fun Ticket(
    state: Screen.Login?, login: () -> Unit, sample: () -> Unit, back: () -> Unit,
    openQuark: (String) -> Boolean
) {
    val night = isSystemInDarkTheme()
    val colors = MaterialTheme.colorScheme
    val background = if (night) listOf(Color(0xFF202D51), colors.background, Color(0xFF292037))
        else listOf(Color(0xFFDFE8FF), Color(0xFFF4F6FF), Color(0xFFFFEEF3))
    val waiting = state?.code != null
    Column(Modifier.fillMaxSize().background(Brush.linearGradient(background))
        .windowInsetsPadding(WindowInsets.safeDrawing).verticalScroll(rememberScrollState())
        .padding(horizontal = 22.dp, vertical = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Column(Modifier.widthIn(max = 422.dp).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            Surface(shape = RoundedCornerShape(26.dp), shadowElevation = 4.dp, color = colors.surface) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    TicketHeader()
                    Canvas(Modifier.fillMaxWidth().height(2.dp)) {
                        drawLine(colors.outlineVariant, Offset(16.dp.toPx(),0f), Offset(size.width-16.dp.toPx(),0f),
                            1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(),5.dp.toPx())))
                        drawCircle(background[1], 10.dp.toPx(), Offset.Zero)
                        drawCircle(background[1], 10.dp.toPx(), Offset(size.width,0f))
                    }
                    Column(Modifier.fillMaxWidth().padding(20.dp, 24.dp), horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        when {
                            state == null -> {
                                ScanMark()
                                Text("扫码登录", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                                Text("用另一台设备打开夸克「扫一扫」，\n在夸克中确认登录。", color = colors.onSurfaceVariant,
                                    textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyMedium)
                                Primary("获取登录二维码", login)
                            }
                            state.problem != null -> {
                                Text(when (state.failedAt) {
                                    SignInStep.READING -> "目录读取失败"
                                    SignInStep.VERIFYING -> "账号确认失败"
                                    SignInStep.WAITING -> "扫码未完成"
                                    null -> "二维码获取失败"
                                }, style = MaterialTheme.typography.titleLarge)
                                Text(state.problem.message, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                    textAlign = TextAlign.Center, color = colors.error)
                                if (state.diagnostic.isNotBlank()) Notice(state.diagnostic)
                                Primary("重新获取二维码", login)
                            }
                            waiting -> {
                                val link = state.code!!.link
                                val context = LocalContext.current
                                var actionNote by remember(link) { mutableStateOf("") }
                                Text("扫码登录", fontSize = 21.sp, fontWeight = FontWeight.Bold)
                                Notice("请用另一台设备打开夸克「扫一扫」，或在本机打开官方夸克确认")
                                Code(link)
                                Notice("等待确认 · 仅本人扫码")
                                Primary("本机打开夸克登录") {
                                    actionNote = if (openQuark(link)) "已尝试打开官方夸克，请在夸克中确认登录"
                                    else "未检测到官方夸克或无法唤起，请改用另一台设备扫码，或手动复制登录链接"
                                }
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(onClick = {
                                        val copied = context.getSystemService(ClipboardManager::class.java)?.let {
                                            it.setPrimaryClip(ClipData.newPlainText("quark-login", link))
                                            true
                                        } ?: false
                                        actionNote = if (copied) "登录链接已复制，请前往官方夸克粘贴打开"
                                        else "剪贴板不可用，请改用扫码登录"
                                    }, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                                        Text("复制登录链接", textAlign = TextAlign.Center)
                                    }
                                    OutlinedButton(onClick = login, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                                        Text("刷新二维码", textAlign = TextAlign.Center)
                                    }
                                }
                                if (actionNote.isNotBlank()) {
                                    Notice(actionNote, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                                }
                            }
                            else -> {
                                CircularProgressIndicator()
                                Text(when (state.step) {
                                    SignInStep.VERIFYING -> "正在确认账号…"
                                    SignInStep.READING -> "正在读取网盘…"
                                    else -> "正在生成二维码…"
                                })
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(20.dp))
            if (state == null) {
                Surface(onClick = sample, shape = RoundedCornerShape(18.dp), color = colors.surface) {
                    Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(44.dp).background(colors.primaryContainer, CircleShape), contentAlignment = Alignment.Center) {
                            Canvas(Modifier.size(18.dp)) {
                                drawPath(Path().apply {
                                    moveTo(size.width*.24f, 0f); lineTo(size.width, size.height/2)
                                    lineTo(size.width*.24f, size.height); close()
                                }, colors.primary)
                            }
                        }
                        Spacer(Modifier.width(14.dp))
                        Column(Modifier.weight(1f)) {
                            Text("播放本地测试片", fontWeight = FontWeight.SemiBold)
                            Notice("免登录 · 检查画面和声音")
                        }
                        Text("›", color = colors.onSurfaceVariant, fontSize = 26.sp)
                    }
                }
            } else TextButton(onClick = back) { Text("返回首页") }
            Spacer(Modifier.height(22.dp))
            Notice("原生测试版  1B  ·  按账号隔离保存进度")
        }
    }
}
