package com.quarkmedia.player.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.os.PersistableBundle
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.util.UnstableApi
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.quarkmedia.player.R
import com.quarkmedia.player.data.QuarkDrive
import com.quarkmedia.player.data.local.OfficialQuarkLauncher
import com.quarkmedia.player.data.InMemoryCookieStore
import androidx.activity.compose.BackHandler
import com.quarkmedia.player.domain.*
import com.quarkmedia.player.ui.theme.*
import kotlinx.coroutines.*

internal sealed interface LoginState {
    data object Generating : LoginState
    class Waiting(val challenge: LoginChallenge, val qr: ImageBitmap) : LoginState
    data object Verifying : LoginState
    data object Reading : LoginState
    class Failed(val issue: Issue, val message: String? = null) : LoginState
    class AccountMismatchConfirmation(val expected: String, val actual: String) : LoginState
}

// The ViewModel owns the attempt across rotation and a round trip to the official app.
internal suspend fun signIn(
    sandbox: InMemoryCookieStore,
    update: (LoginState) -> Unit
): AccountProfile? {
    val drive = QuarkDrive(sandbox)
    var profile: AccountProfile? = null
    val loginDrive = object : Drive by drive {
        override suspend fun authorize(confirmed: Scan.Confirmed): AccountKey =
            drive.authorizeProfile(confirmed).also { profile = it }.account
    }
    try {
        val code = drive.begin()
        val bitmap = withContext(Dispatchers.Default) { qrBitmap(code.link) }
        SignIn(loginDrive).completeOrGuest(code) { step ->
            update(when (step) {
                SignInStep.WAITING -> LoginState.Waiting(code, bitmap)
                SignInStep.VERIFYING -> LoginState.Verifying
                SignInStep.READING -> LoginState.Reading
            })
        }
        currentCoroutineContext().ensureActive()
        return profile
    } finally {
        drive.close()
    }
}

private fun qrBitmap(link: String): ImageBitmap {
    val matrix = QRCodeWriter().encode(link, BarcodeFormat.QR_CODE, 768, 768,
        mapOf(EncodeHintType.MARGIN to 4, EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M))
    val width = matrix.width
    // Draw dark modules over transparent so the container adapts cleanly between light and dark mode.
    val pixels = IntArray(width * matrix.height) { index ->
        if (matrix[index % width, index / width]) 0xFF101525.toInt() else 0x00000000
    }
    return Bitmap.createBitmap(pixels, width, matrix.height, Bitmap.Config.ARGB_8888).asImageBitmap()
}

private fun copyLoginLink(context: Context, link: String): Boolean {
    return try {
        val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return false
        val clip = ClipData.newPlainText("夸克登录", link)
        clip.description.extras = PersistableBundle().apply {
            putBoolean("android.content.extra.IS_SENSITIVE", true)
        }
        clipboard.setPrimaryClip(clip)
        true
    } catch (_: Exception) {
        false
    }
}

@UnstableApi
@Composable
fun LoginScreen(model: AppSessionViewModel) {
    val state by model.loginState.collectAsStateWithLifecycle()
    val mode by model.loginMode.collectAsStateWithLifecycle()
    val overlay = mode != null && mode != LoginMode.Initial
    BackHandler(enabled = overlay, onBack = model::cancelLogin)
    val palette = QuarkTheme.palette
    BoxWithConstraints(Modifier.fillMaxSize().drawWithCache {
        val base = Brush.linearGradient(
            if (palette.isDark) listOf(Color(0xFF17294D), palette.paper, palette.paper)
            else listOf(Color(0xFFD5E1FF), Color(0xFFF5F6FF), Color(0xFFFFE8F0))
        )
        val glow = Brush.radialGradient(
            listOf(if (palette.isDark) Color(0xFF432842) else Color(0xFFFFDFEB), Color.Transparent),
            center = Offset(size.width * .92f, size.height * .08f), radius = size.maxDimension * .48f
        )
        val sky = Brush.radialGradient(
            listOf(Color(0xFFD4EEFB), Color.Transparent),
            center = Offset(0f, size.height * .86f), radius = size.maxDimension * .53f
        )
        onDrawBehind {
            drawRect(base)
            drawRect(glow)
            if (!palette.isDark) drawRect(sky)
        }
    }) {
        val tier = AdaptiveLayout.widthTier(maxWidth)
        val wide = maxWidth >= 720.dp
        val compact = maxHeight <= 720.dp
        val qrSize = if (tier == WindowWidthTier.Compact) {
            (maxHeight * 0.25f).coerceIn(168.dp, 224.dp)
        } else {
            (maxHeight * 0.28f).coerceIn(176.dp, 240.dp)
        }
        val waiting = state as? LoginState.Waiting
        Column(
            Modifier.fillMaxSize().windowInsetsPadding(QuarkInsets.SafeDrawing)
                .verticalScroll(rememberScrollState())
                .padding(QuarkSpacing.horizontalPadding(maxWidth), if (compact) 14.dp else 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            if (overlay) {
                Row(
                    Modifier
                        .widthIn(max = AdaptiveLayout.LoginWideMaxWidth)
                        .fillMaxWidth()
                        .padding(bottom = if (compact) 8.dp else 14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = model::cancelLogin, modifier = Modifier.size(QuarkSpacing.MinTouchTarget)) {
                        Icon(QuarkIcons.Back, contentDescription = "返回", tint = palette.ink)
                    }
                    Text(
                        text = (mode as? LoginMode.Reauth)?.let { "重新验证 · ${it.expectedLabel}" } ?: "添加夸克账号",
                        style = MaterialTheme.typography.titleLarge,
                        color = palette.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
            val mismatch = state as? LoginState.AccountMismatchConfirmation
            if (mismatch != null) {
                Surface(
                    modifier = Modifier.widthIn(max = 440.dp).fillMaxWidth(),
                    shape = RoundedCornerShape(QuarkSpacing.SheetRadius),
                    color = palette.card,
                    shadowElevation = 2.dp
                ) {
                    Column(
                        Modifier.fillMaxWidth().padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        Text("扫码账号与待续期账号不一致", style = MaterialTheme.typography.titleLarge, color = palette.ink)
                        Text(
                            "需要续期的是「${mismatch.expected}」，但当前扫码识别为「${mismatch.actual}」。不会覆盖原账号数据，你可以选择直接切换登录此账号，或重新使用原账号扫码。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = palette.sub
                        )
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            OutlinedButton(
                                onClick = model::refreshLogin,
                                modifier = Modifier.weight(1f).heightIn(min = 46.dp)
                            ) { Text("重新扫码") }
                            Button(
                                onClick = model::confirmLogin,
                                modifier = Modifier.weight(1f).heightIn(min = 46.dp)
                            ) { Text("改为登录此账号") }
                        }
                    }
                }
            } else if (wide) {
                Row(
                    Modifier.widthIn(max = AdaptiveLayout.LoginWideMaxWidth).fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(40.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    LoginTicket(state, qrSize, compact, model::refreshLogin, Modifier.weight(1.3f))
                    LoginActions(waiting, Modifier.weight(1f))
                }
            } else {
                val maxCardWidth = if (tier == WindowWidthTier.Compact) 400.dp else 460.dp
                val width = Modifier.widthIn(max = maxCardWidth).fillMaxWidth()
                LoginTicket(state, qrSize, compact, model::refreshLogin, width)
                Spacer(Modifier.height(if (compact) 15.dp else 22.dp))
                LoginActions(waiting, width)
            }
        }
    }
}

@Composable
private fun LoginTicket(
    state: LoginState, qrSize: Dp, compact: Boolean, refresh: () -> Unit, modifier: Modifier
) {
    val palette = QuarkTheme.palette
    Column(modifier.clip(RoundedCornerShape(QuarkSpacing.SheetRadius))) {
        TicketHeader(compact)
        // Remove real half circles so the surrounding gradient shows through both edges.
        Canvas(Modifier.fillMaxWidth().height(22.dp)) {
            val cutouts = Path().apply {
                addOval(Rect(Offset(0f, center.y), center.y))
                addOval(Rect(Offset(size.width, center.y), center.y))
            }
            clipPath(cutouts, ClipOp.Difference) { drawRect(palette.card) }
            val inset = 18.dp.toPx()
            drawLine(palette.rule, Offset(inset, center.y), Offset(size.width - inset, center.y),
                strokeWidth = 1.5.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 6.dp.toPx())))
        }
        Column(
            Modifier.fillMaxWidth().background(palette.card)
                .padding(horizontal = 14.dp, vertical = if (compact) 5.dp else 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text("扫码登录", style = MaterialTheme.typography.headlineSmall, color = palette.ink)
            Text("用另一台手机打开夸克，选择「扫一扫」", Modifier.padding(top = 4.dp),
                style = MaterialTheme.typography.bodyMedium, color = palette.sub, textAlign = TextAlign.Center)
            Spacer(Modifier.height(if (compact) 10.dp else 16.dp))
            ScanStatus(state, qrSize)
            val label = if (state is LoginState.Failed) "重新获取二维码" else "刷新二维码"
            TextButton(onClick = refresh, modifier = Modifier.loginAction(label),
                enabled = state is LoginState.Waiting || state is LoginState.Failed) {
                Icon(QuarkIcons.Refresh, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(label)
            }
        }
    }
}

@Composable
private fun TicketHeader(compact: Boolean) {
    val palette = QuarkTheme.palette
    BoxWithConstraints(Modifier.fillMaxWidth()
        .background(Brush.verticalGradient(listOf(palette.tint, palette.card)))
        .padding(start = 22.dp, end = 12.dp, top = if (compact) 10.dp else 16.dp, bottom = 4.dp)) {
        val stacked = maxWidth < 230.dp * LocalDensity.current.fontScale
        val mascot: @Composable () -> Unit = {
            Image(painterResource(R.drawable.qk), null,
                Modifier.width(if (stacked) 120.dp else minOf(maxWidth * .42f, 146.dp))
                    .height(if (compact) 100.dp else 126.dp))
        }
        val title: @Composable () -> Unit = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(QuarkIcons.MovieFill, null, Modifier.size(18.dp), tint = palette.brand)
                Text("私人影院", Modifier.padding(start = 7.dp), style = MaterialTheme.typography.labelMedium,
                    letterSpacing = 1.4.sp, color = palette.brand)
            }
            Text("Kino", Modifier.padding(top = 8.dp, bottom = 4.dp),
                style = MaterialTheme.typography.headlineMedium, color = palette.ink)
            Text("连接你的夸克网盘", style = MaterialTheme.typography.bodyMedium, color = palette.sub)
        }
        if (stacked) {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                title()
                mascot()
            }
        } else {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) { title() }
                mascot()
            }
        }
    }
}

@Composable
private fun ScanStatus(state: LoginState, qrSize: Dp) {
    val palette = QuarkTheme.palette
    val frame = RoundedCornerShape(18.dp)
    Box(Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        contentAlignment = Alignment.Center) {
        if (state is LoginState.Waiting) {
            // Soften white in Dark Mode to prevent glare while maintaining 15.4:1 scan contrast.
            val qrSurface = if (palette.isDark) Color(0xFFE8EDF8) else Color.White
            Image(state.qr, "夸克登录二维码，等待扫码",
                Modifier.size(qrSize).background(qrSurface, frame).border(1.dp, palette.rule, frame).padding(5.dp),
                filterQuality = FilterQuality.None)
        } else {
            Column(Modifier.widthIn(max = 280.dp).heightIn(min = qrSize)
                .background(palette.well, frame).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterVertically),
                horizontalAlignment = Alignment.CenterHorizontally) {
                if (state is LoginState.Failed) {
                    Icon(QuarkIcons.Error, null, Modifier.size(30.dp), tint = palette.alert)
                    val message = state.message ?: when (state.issue) {
                        Issue.UNCONFIRMED -> "未建立登录会话，请重新扫码确认"
                        Issue.IDENTITY -> "无法确认账号身份，请重新扫码"
                        Issue.UNTRUSTED -> "跳转地址不受信任，已停止登录"
                        else -> state.issue.message
                    }
                    Text(message, textAlign = TextAlign.Center, color = palette.alert)
                } else {
                    CircularProgressIndicator(Modifier.size(32.dp))
                    Text(when (state) {
                        LoginState.Verifying -> "正在确认账号…"
                        LoginState.Reading -> "正在读取网盘目录…"
                        else -> "正在生成二维码…"
                    }, textAlign = TextAlign.Center, color = palette.brand)
                }
            }
        }
    }
}

private fun Modifier.loginAction(label: String) =
    heightIn(min = QuarkSpacing.MinTouchTarget).semantics {
        contentDescription = label
        role = Role.Button
    }

@Composable
private fun LoginActions(waiting: LoginState.Waiting?, modifier: Modifier) {
    val palette = QuarkTheme.palette
    val context = LocalContext.current
    var notice by remember(waiting) { mutableStateOf<String?>(null) }
    val openLabel = "本机打开夸克登录"
    val copyLabel = "复制登录链接"
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Button(
            onClick = {
                val link = waiting?.challenge?.link ?: return@Button
                notice = if (OfficialQuarkLauncher.launchLogin(context, link)) "请在夸克中确认登录"
                    else "无法打开夸克，请改用另一台设备扫码，或手动复制登录链接。"
            },
            enabled = waiting != null,
            modifier = Modifier.fillMaxWidth().heightIn(min = QuarkSpacing.PrimaryButtonHeight).loginAction(openLabel),
            shape = RoundedCornerShape(QuarkSpacing.CardRadius)
        ) {
            Text(openLabel, textAlign = TextAlign.Center)
            Spacer(Modifier.width(6.dp))
            Icon(QuarkIcons.Arrow, null, Modifier.size(19.dp))
        }
        TextButton(
            onClick = {
                val link = waiting?.challenge?.link ?: return@TextButton
                notice = if (copyLoginLink(context, link)) "登录链接已复制" else "复制失败，请改用另一台设备扫码。"
            },
            enabled = waiting != null,
            modifier = Modifier.fillMaxWidth().loginAction(copyLabel),
            colors = ButtonDefaults.textButtonColors(contentColor = palette.ink)
        ) {
            Icon(QuarkIcons.Copy, null, Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(copyLabel)
        }
        notice?.let {
            Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                color = palette.brand, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
        }
        Row(Modifier.padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(QuarkIcons.Shield, null, Modifier.size(16.dp), tint = palette.sub)
            Text("登录信息仅保存在本机", Modifier.padding(start = 6.dp),
                color = palette.sub, style = MaterialTheme.typography.labelMedium)
        }
    }
}
