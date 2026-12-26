package com.quarkmedia.player.ui

import android.graphics.Bitmap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.util.UnstableApi
import coil.compose.AsyncImage
import com.quarkmedia.player.data.local.AccountAvatarConfig
import com.quarkmedia.player.data.local.AccountAvatarSnapshot
import com.quarkmedia.player.data.local.AccountSessionStatus
import com.quarkmedia.player.data.local.AvatarMode
import com.quarkmedia.player.data.local.BuiltinAvatarPresets
import com.quarkmedia.player.data.local.SavedAccountEntity
import com.quarkmedia.player.domain.Issue
import com.quarkmedia.player.ui.theme.*
import java.io.File
import kotlin.math.abs

internal val LocalAccountAvatars = staticCompositionLocalOf { AccountAvatarSnapshot() }
internal val LocalAvatarImageResolver = staticCompositionLocalOf<(String?, String?) -> File?> { { _, _ -> null } }

private val AVATAR_SWATCHES_LIGHT = listOf(
    Color(0xFF294CBC),
    Color(0xFF0E7490),
    Color(0xFF6D28D9),
    Color(0xFFB45309),
    Color(0xFF047857),
    Color(0xFFBE185D)
)

private val AVATAR_SWATCHES_DARK = listOf(
    Color(0xFF4F74E3),
    Color(0xFF22A6C4),
    Color(0xFF8B5CF6),
    Color(0xFFD97706),
    Color(0xFF10B981),
    Color(0xFFEC4899)
)

internal fun accountInitial(label: String): String {
    val trimmed = label.trim()
    if (trimmed.isEmpty()) return "夸"
    val firstCp = trimmed.codePointAt(0)
    return String(Character.toChars(firstCp)).uppercase()
}

internal fun avatarColorSwatches(isDark: Boolean): List<Color> =
    if (isDark) AVATAR_SWATCHES_DARK else AVATAR_SWATCHES_LIGHT

internal fun accountAvatarBg(accountId: String?, isDark: Boolean): Color {
    val swatches = avatarColorSwatches(isDark)
    val seed = abs((accountId ?: "guest").hashCode())
    return swatches[seed % swatches.size]
}

@Composable
internal fun AccountAvatar(
    account: SavedAccountEntity?,
    size: Dp = 38.dp,
    showExpiredDot: Boolean = false,
    showEditBadge: Boolean = false,
    configOverride: AccountAvatarConfig? = null,
    previewBitmapOverride: Bitmap? = null,
    modifier: Modifier = Modifier
) {
    val palette = QuarkTheme.palette
    val avatars = LocalAccountAvatars.current
    val resolveImage = LocalAvatarImageResolver.current
    val label = account?.label ?: "游客"
    val defaultBg = accountAvatarBg(account?.accountId, palette.isDark)
    val defaultInitial = remember(label) { accountInitial(label) }
    val cfg = configOverride ?: if (account != null && avatars.loaded) avatars.configFor(account.accountId) else null

    Box(modifier.size(size)) {
        Box(
            Modifier
                .fillMaxSize()
                .clip(CircleShape)
                .background(
                    if (cfg?.mode == AvatarMode.TEXT) {
                        val swatches = avatarColorSwatches(palette.isDark)
                        swatches[cfg.colorIndex.coerceIn(0, swatches.lastIndex)]
                    } else defaultBg
                )
                .border(0.5.dp, palette.posterBorder, CircleShape),
            contentAlignment = Alignment.Center
        ) {
            val shownText = if (cfg?.mode == AvatarMode.TEXT && cfg.customText.isNotBlank()) {
                cfg.customText
            } else {
                defaultInitial
            }
            val textStyle = when {
                size >= 64.dp && shownText.length >= 2 -> MaterialTheme.typography.titleLarge
                size >= 64.dp -> MaterialTheme.typography.headlineSmall
                size >= 36.dp && shownText.length >= 2 -> MaterialTheme.typography.labelLarge
                size >= 36.dp -> MaterialTheme.typography.titleSmall
                shownText.length >= 2 -> MaterialTheme.typography.labelSmall
                else -> MaterialTheme.typography.labelMedium
            }
            Text(
                text = shownText,
                color = Color.White,
                style = textStyle,
                fontWeight = FontWeight.Bold,
                maxLines = 1
            )

            // Before DataStore loads, render only the initial fallback so official avatar URLs never flash.
            when (cfg?.mode) {
                AvatarMode.FOLLOW_QUARK -> {
                    val url = account?.avatarUrl
                    if (!url.isNullOrBlank()) {
                        AsyncImage(
                            model = url,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize().clip(CircleShape)
                        )
                    }
                }
                AvatarMode.BUILTIN -> {
                    val preset = BuiltinAvatarPresets.find(cfg.presetId)
                    Image(
                        painter = painterResource(preset.drawableRes),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize().clip(CircleShape)
                    )
                }
                AvatarMode.TEXT, null -> Unit
                AvatarMode.CUSTOM_IMAGE -> {
                    if (previewBitmapOverride != null && !previewBitmapOverride.isRecycled) {
                        Image(
                            bitmap = remember(previewBitmapOverride) { previewBitmapOverride.asImageBitmap() },
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize().clip(CircleShape)
                        )
                    } else {
                        val file = resolveImage(account?.accountId, cfg.imageVersionFile)
                        if (file != null) {
                            AsyncImage(
                                model = file,
                                contentDescription = null,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize().clip(CircleShape)
                            )
                        }
                    }
                }
            }
        }
        if (showExpiredDot) {
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(palette.alert)
                    .border(1.5.dp, palette.card, CircleShape)
            )
        }
        if (showEditBadge) {
            Box(
                Modifier
                    .align(Alignment.BottomEnd)
                    .size(16.dp)
                    .clip(CircleShape)
                    .background(palette.brand)
                    .border(1.5.dp, palette.card, CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(QuarkIcons.Edit, contentDescription = null, Modifier.size(9.dp), tint = palette.onBrand)
            }
        }
    }
}

@Composable
internal fun AccountVipBadge(vipLabel: String) {
    val palette = QuarkTheme.palette
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = palette.gold.copy(alpha = if (palette.isDark) 0.20f else 0.12f),
        border = BorderStroke(0.5.dp, palette.gold.copy(alpha = 0.4f))
    ) {
        Text(
            text = vipLabel,
            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = palette.gold,
            maxLines = 1
        )
    }
}

internal fun accountStatusText(
    account: SavedAccountEntity,
    activeSession: ActiveSessionState
): Pair<String, Boolean> {
    val isCurrent = activeSession.accountId == account.accountId
    return if (isCurrent) {
        when (activeSession.authState) {
            SessionAuthState.Verifying -> "当前账号 · 校验中…" to false
            SessionAuthState.Verified -> "当前使用" to false
            is SessionAuthState.TransientError -> "当前账号 · 网络待重试" to true
            SessionAuthState.Expired -> "登录已失效" to true
            SessionAuthState.IdentityMismatch -> "身份不符，需重新验证" to true
        }
    } else if (account.sessionStatus == AccountSessionStatus.EXPIRED) {
        "登录已失效" to true
    } else {
        "已保存" to false
    }
}

@Composable
internal fun AccountAliasDialog(
    account: SavedAccountEntity,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit
) {
    var alias by remember(account.accountId) { mutableStateOf(account.alias) }
    val codePoints = alias.trim().codePointCount(0, alias.trim().length)
    val palette = QuarkTheme.palette

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("设置账号备注") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "原名称：${account.displayName}。设置便于区分的备注（如「主力 4K 盘」「动漫小号」），留空则恢复显示原名称。",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.sub
                )
                OutlinedTextField(
                    value = alias,
                    onValueChange = { next ->
                        val count = next.codePointCount(0, next.length)
                        alias = if (count <= 24) next else next.substring(0, next.offsetByCodePoints(0, 24))
                    },
                    singleLine = true,
                    placeholder = { Text(account.displayName) },
                    supportingText = { Text("$codePoints / 24", style = MaterialTheme.typography.labelSmall.tabular) },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(alias.trim()) }) { Text("保存") }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (alias.isNotEmpty()) {
                    TextButton(onClick = { alias = "" }) { Text("清空") }
                }
                TextButton(onClick = onDismiss) { Text("取消") }
            }
        }
    )
}

@Composable
internal fun AccountRemoveDialog(
    account: SavedAccountEntity,
    isCurrent: Boolean,
    hasOtherAccounts: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (clearLocalData: Boolean) -> Unit
) {
    var clearLocalData by remember(account.accountId) { mutableStateOf(false) }
    val palette = QuarkTheme.palette
    val title = if (isCurrent) "退出「${account.label}」？" else "移除「${account.label}」？"
    val confirmText = if (isCurrent) "退出账号" else "移除账号"

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                val baseDesc = buildString {
                    append("默认仅移除该账号在本机的登录凭据，完整保留媒体源配置、片库缓存、自定义头像与观看记录（重新扫码登录可自动恢复）。")
                    if (isCurrent && hasOtherAccounts) {
                        append("退出后将自动切换至其他已保存账号。")
                    }
                    append("夸克网盘原文件及全局 TMDB 令牌均不受影响。")
                }
                Text(baseDesc, style = MaterialTheme.typography.bodyMedium, color = palette.sub)
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = if (clearLocalData) palette.alert.copy(alpha = 0.08f) else palette.well,
                    border = if (clearLocalData) BorderStroke(0.8.dp, palette.alert.copy(alpha = 0.35f)) else null
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { clearLocalData = !clearLocalData }
                            .padding(horizontal = 10.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Checkbox(
                            checked = clearLocalData,
                            onCheckedChange = { clearLocalData = it }
                        )
                        Column(Modifier.weight(1f)) {
                            Text(
                                "同时彻底清空本机数据",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                                color = if (clearLocalData) palette.alert else palette.ink
                            )
                            Text(
                                "删除该账号的媒体源配置、排除目录、手动分类、片库缓存、自定义头像与全部观看记录，清除后无法恢复。",
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.sub
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(clearLocalData) }) {
                Text(confirmText, color = palette.alert)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

@UnstableApi
@Composable
internal fun SessionNoticeBanner(
    model: AppSessionViewModel,
    session: ActiveSessionState,
    reauth: () -> Unit = model::requestReauth
) {
    val auth = session.authState
    if (auth == SessionAuthState.Verified) return
    val palette = QuarkTheme.palette
    val isAlert = auth == SessionAuthState.Expired || auth == SessionAuthState.IdentityMismatch
    val text = when (auth) {
        SessionAuthState.Verified -> return
        SessionAuthState.Verifying -> "正在校验账号会话，当前可正常浏览本地片库缓存…"
        SessionAuthState.IdentityMismatch -> "账号身份校验不符，已暂停网盘访问，请重新验证"
        SessionAuthState.Expired -> session.credentialWarning ?: Issue.SESSION.message
        is SessionAuthState.TransientError -> "${auth.issue.message}（正在显示本地缓存）"
    }
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 10.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
        shape = RoundedCornerShape(14.dp),
        color = if (isAlert) palette.alert.copy(alpha = if (palette.isDark) 0.16f else 0.08f) else palette.well,
        border = if (isAlert) BorderStroke(0.5.dp, palette.alert.copy(alpha = 0.35f)) else null
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (auth == SessionAuthState.Verifying) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = palette.brand)
            } else {
                Icon(
                    QuarkIcons.Error,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = if (isAlert) palette.alert else palette.sub
                )
            }
            Text(
                text = text,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall,
                color = if (isAlert) palette.alert else palette.ink
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                when (auth) {
                    is SessionAuthState.TransientError ->
                        TextButton(
                            onClick = model::retrySessionVerification,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                        ) { Text("重试") }
                    SessionAuthState.Expired, SessionAuthState.IdentityMismatch ->
                        TextButton(
                            onClick = reauth,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                        ) { Text("重新扫码", color = palette.alert) }
                    else -> Unit
                }
                AccountChoices(model)
            }
        }
    }
}

@UnstableApi
@Composable
internal fun AccountSwitcherMenu(
    model: AppSessionViewModel,
    expanded: Boolean,
    onDismiss: () -> Unit,
    beforeAction: (() -> Unit) -> Unit = { it() },
    onOpenSettings: (() -> Unit)? = null,
    anchor: @Composable () -> Unit
) {
    val rows by model.savedAccounts.collectAsStateWithLifecycle()
    val active by model.activeSessionState.collectAsStateWithLifecycle()
    val palette = QuarkTheme.palette
    val atLimit = rows.size >= MAX_SAVED_ACCOUNTS

    KinoMenuBox(
        expanded = expanded,
        onDismissRequest = onDismiss,
        menuContent = {
            if (rows.isNotEmpty()) {
                Text(
                    "切换夸克账号",
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.sub
                )
                rows.forEach { row ->
                    val isCurrent = row.accountId == active.accountId
                    val expired = row.sessionStatus == AccountSessionStatus.EXPIRED ||
                        (isCurrent && (active.authState == SessionAuthState.Expired ||
                            active.authState == SessionAuthState.IdentityMismatch))
                    DropdownMenuItem(
                        leadingIcon = {
                            AccountAvatar(row, size = 28.dp, showExpiredDot = expired)
                        },
                        text = {
                            Column {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Text(
                                        row.label,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Normal,
                                        color = if (isCurrent) palette.brand else palette.ink
                                    )
                                    row.vipLabel?.let { AccountVipBadge(it) }
                                }
                                if (expired) {
                                    Text(
                                        "登录已失效 · 点击重新扫码",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = palette.alert
                                    )
                                } else if (row.alias.isNotBlank() && row.alias != row.displayName) {
                                    Text(
                                        row.displayName,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = palette.sub,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        },
                        trailingIcon = if (isCurrent) {
                            { Icon(QuarkIcons.Check, contentDescription = "当前账号", Modifier.size(16.dp), tint = palette.brand) }
                        } else null,
                        onClick = {
                            onDismiss()
                            if (isCurrent) {
                                if (expired) beforeAction(model::requestReauth)
                            } else {
                                beforeAction { model.switchAccount(row.accountId) }
                            }
                        }
                    )
                }
                HorizontalDivider(Modifier.padding(vertical = 4.dp), color = palette.rule)
            }
            DropdownMenuItem(
                text = {
                    Text(
                        if (atLimit) "已达上限（$MAX_SAVED_ACCOUNTS/$MAX_SAVED_ACCOUNTS）" else "+ 添加夸克账号",
                        color = if (atLimit) palette.sub else palette.brand,
                        fontWeight = FontWeight.Medium
                    )
                },
                enabled = !atLimit,
                onClick = {
                    onDismiss()
                    beforeAction(model::addAccount)
                }
            )
            if (onOpenSettings != null) {
                DropdownMenuItem(
                    text = { Text("管理账号与设置") },
                    onClick = {
                        onDismiss()
                        onOpenSettings()
                    }
                )
            }
        },
        anchor = anchor
    )
}

@UnstableApi
@Composable
internal fun RailAccountSwitcherButton(
    model: AppSessionViewModel,
    currentRoute: AppRoute,
    settingsLeave: SettingsLeaveController,
    onOpenSettings: () -> Unit
) {
    val accounts by model.savedAccounts.collectAsStateWithLifecycle()
    val snapshot by model.activeSessionState.collectAsStateWithLifecycle()
    if (snapshot.isGuest || accounts.isEmpty()) return
    val currentAccount = accounts.firstOrNull { it.accountId == snapshot.accountId } ?: return
    val expired = currentAccount.sessionStatus == AccountSessionStatus.EXPIRED ||
        snapshot.authState == SessionAuthState.Expired ||
        snapshot.authState == SessionAuthState.IdentityMismatch
    var expanded by remember(snapshot.scope) { mutableStateOf(false) }
    val palette = QuarkTheme.palette
    val guard: (() -> Unit) -> Unit = { proceed ->
        if (currentRoute == AppRoute.Settings) settingsLeave.requestLeave(proceed) else proceed()
    }

    AccountSwitcherMenu(
        model = model,
        expanded = expanded,
        onDismiss = { expanded = false },
        beforeAction = guard,
        onOpenSettings = if (currentRoute != AppRoute.Settings) onOpenSettings else null
    ) {
        Column(
            modifier = Modifier
                .widthIn(min = 56.dp, max = 72.dp)
                .clip(RoundedCornerShape(14.dp))
                .clickable { expanded = true }
                .padding(horizontal = 4.dp, vertical = 6.dp)
                .semantics { contentDescription = "切换夸克账号，当前 ${currentAccount.label}" },
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            AccountAvatar(currentAccount, size = 34.dp, showExpiredDot = expired)
            Text(
                text = currentAccount.label,
                style = MaterialTheme.typography.labelSmall,
                color = if (expired) palette.alert else palette.sub,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@UnstableApi
@Composable
internal fun PhoneAccountSwitcherSheet(
    model: AppSessionViewModel,
    onDismiss: () -> Unit,
    onOpenSettings: () -> Unit
) {
    val rows by model.savedAccounts.collectAsStateWithLifecycle()
    val active by model.activeSessionState.collectAsStateWithLifecycle()
    val palette = QuarkTheme.palette
    val atLimit = rows.size >= MAX_SAVED_ACCOUNTS

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = palette.card,
        shape = RoundedCornerShape(topStart = QuarkSpacing.SheetRadius, topEnd = QuarkSpacing.SheetRadius)
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp)
        ) {
            Text(
                "切换夸克账号",
                style = MaterialTheme.typography.titleLarge,
                color = palette.ink,
                modifier = Modifier.padding(bottom = 12.dp)
            )
            rows.forEachIndexed { index, row ->
                if (index > 0) HorizontalDivider(color = palette.rule)
                val isCurrent = row.accountId == active.accountId
                val (statusLabel, isAlert) = accountStatusText(row, active)
                val expired = row.sessionStatus == AccountSessionStatus.EXPIRED ||
                    (isCurrent && (active.authState == SessionAuthState.Expired ||
                        active.authState == SessionAuthState.IdentityMismatch))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .clickable {
                            onDismiss()
                            if (isCurrent) {
                                if (expired) model.requestReauth()
                            } else {
                                model.switchAccount(row.accountId)
                            }
                        }
                        .padding(vertical = 12.dp, horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    AccountAvatar(row, size = 40.dp, showExpiredDot = expired)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                row.label,
                                style = MaterialTheme.typography.titleMedium,
                                color = if (isCurrent) palette.brand else palette.ink,
                                fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Normal,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false)
                            )
                            row.vipLabel?.let { AccountVipBadge(it) }
                        }
                        val sub = buildString {
                            if (row.alias.isNotBlank() && row.alias != row.displayName) {
                                append(row.displayName)
                                append(" · ")
                            }
                            append(statusLabel)
                        }
                        Text(
                            sub,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (isAlert) palette.alert else palette.sub,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (isCurrent) {
                        Icon(QuarkIcons.Check, contentDescription = "当前账号", tint = palette.brand)
                    }
                }
            }
            HorizontalDivider(Modifier.padding(vertical = 8.dp), color = palette.rule)
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedButton(
                    onClick = {
                        onDismiss()
                        onOpenSettings()
                    },
                    modifier = Modifier.weight(1f).heightIn(min = 46.dp),
                    shape = RoundedCornerShape(14.dp)
                ) { Text("管理账号") }
                Button(
                    onClick = {
                        onDismiss()
                        model.addAccount()
                    },
                    enabled = !atLimit,
                    modifier = Modifier.weight(1f).heightIn(min = 46.dp),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Text(if (atLimit) "已达上限 ($MAX_SAVED_ACCOUNTS)" else "+ 添加账号")
                }
            }
        }
    }
}
