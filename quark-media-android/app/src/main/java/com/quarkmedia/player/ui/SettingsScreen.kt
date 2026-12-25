package com.quarkmedia.player.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.util.UnstableApi
import com.quarkmedia.player.BuildConfig
import com.quarkmedia.player.data.local.AccountStore
import com.quarkmedia.player.data.local.SecretVault
import com.quarkmedia.player.data.local.SessionScope
import com.quarkmedia.player.ui.theme.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val DEFAULT_TV = "电视剧"
private const val DEFAULT_MOVIE = "电影"
private const val PATH_WARNING = "只需填写文件夹名，请去掉路径分隔符。"

private fun String.hasSeparator() = '/' in this || '\\' in this

private class SettingsForm(
    val scope: SessionScope,
    private val store: AccountStore,
    private val vault: SecretVault
) {
    private var savedTv by mutableStateOf(DEFAULT_TV)
    private var savedMovie by mutableStateOf(DEFAULT_MOVIE)
    var tv by mutableStateOf(DEFAULT_TV)
    var movie by mutableStateOf(DEFAULT_MOVIE)
    // Only newly typed input lives here. It never participates in saved instance state.
    var token by mutableStateOf("")
    var removing by mutableStateOf(false)
    var busy by mutableStateOf(false)
    var loadFailed by mutableStateOf(false)
    var feedback by mutableStateOf<String?>(null)

    private val directoriesChanged get() = scope.persistent && (tv != savedTv || movie != savedMovie)
    val dirty get() = directoriesChanged || token.isNotBlank() || removing
    val warning get() = if (tv.hasSeparator() || movie.hasSeparator()) PATH_WARNING else null

    suspend fun load() {
        if (!scope.persistent) return
        busy = true
        try {
            val prefs = store.loadPreferences(scope)
            savedTv = prefs.tvDirName.ifBlank { DEFAULT_TV }
            savedMovie = prefs.movieDirName.ifBlank { DEFAULT_MOVIE }
            tv = savedTv
            movie = savedMovie
            loadFailed = false
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            loadFailed = true
        } finally {
            busy = false
        }
    }

    suspend fun save() {
        if (busy || !dirty || warning != null || !store.isCurrent(scope)) return
        busy = true
        feedback = null
        try {
            if (directoriesChanged) {
                val newTv = tv.trim().ifEmpty { DEFAULT_TV }
                val newMovie = movie.trim().ifEmpty { DEFAULT_MOVIE }
                if (!store.saveDirectoryNames(scope, newTv, newMovie)) {
                    feedback = "目录保存失败，请重试"
                    return
                }
                savedTv = newTv
                savedMovie = newMovie
                tv = newTv
                movie = newMovie
            }
            if (removing || token.isNotBlank()) {
                val remove = removing
                val input = token.trim()
                val success = withContext(Dispatchers.IO) {
                    if (remove) vault.clearTmdbToken() else vault.saveTmdbToken(input)
                    vault.customTmdbTokenConfigured.value == !remove
                }
                if (!success) {
                    feedback = "个人令牌保存失败，请重试"
                    return
                }
                token = ""
                removing = false
            }
            feedback = "设置已保存"
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            feedback = "保存失败，请重试"
        } finally {
            busy = false
        }
    }

    suspend fun clearHistory() {
        if (!scope.persistent || busy) return
        busy = true
        feedback = null
        try {
            feedback = if (store.clearWatchHistory(scope)) "已清除当前账号的本机观看记录" else "清除失败，请重试"
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            feedback = "清除失败，请重试"
        } finally {
            busy = false
        }
    }
}

private enum class Confirmation(val title: String, val confirm: String, val description: String? = null) {
    Discard("放弃未保存的修改？", "放弃修改"),
    ClearHistory("清除当前账号观看记录？", "清除记录", "仅清除当前账号在本机的观看记录，清除后无法恢复。"),
    Logout("退出夸克账号？", "退出登录", "将清除本机的夸克登录信息，未保存的修改会丢失。网盘文件和已保存的个人 TMDB 令牌会保留。")
}

@Stable
class SettingsLeaveController {
    internal var onLeaveRequest: ((proceed: () -> Unit) -> Unit)? = null

    fun requestLeave(proceed: () -> Unit) {
        val handler = onLeaveRequest
        if (handler != null) handler(proceed) else proceed()
    }
}

@UnstableApi
@Composable
fun SettingsScreen(
    model: AppSessionViewModel,
    onBack: () -> Unit,
    embeddedInRail: Boolean = false,
    leaveController: SettingsLeaveController? = null
) {
    val active by model.sessionScope.collectAsStateWithLifecycle()
    val session = active ?: return
    val hasCustom by model.secretVault.customTmdbTokenConfigured.collectAsStateWithLifecycle()
    val hasDefault = model.secretVault.hasDefaultTmdbToken
    val form = remember(session) { SettingsForm(session, model.accountStore, model.secretVault) }
    val tasks = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val snackbarHostState = remember { SnackbarHostState() }
    var confirmation by remember(session) { mutableStateOf<Confirmation?>(null) }
    var pendingLeave by remember(session) { mutableStateOf<(() -> Unit)?>(null) }
    LaunchedEffect(form) { form.load() }
    LaunchedEffect(form.feedback) {
        val message = form.feedback ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(message = message, duration = SnackbarDuration.Short)
        if (form.feedback == message) form.feedback = null
    }

    val requestLeave: (() -> Unit) -> Unit = { proceed ->
        if (!form.busy) {
            if (form.dirty) {
                pendingLeave = proceed
                confirmation = Confirmation.Discard
            } else {
                proceed()
            }
        }
    }
    val currentRequestLeave by rememberUpdatedState(requestLeave)
    DisposableEffect(leaveController) {
        if (leaveController != null) {
            val handler: (() -> Unit) -> Unit = { proceed -> currentRequestLeave(proceed) }
            leaveController.onLeaveRequest = handler
            onDispose {
                if (leaveController.onLeaveRequest === handler) {
                    leaveController.onLeaveRequest = null
                }
            }
        } else {
            onDispose {}
        }
    }
    val back: () -> Unit = { requestLeave(onBack) }
    BackHandler(onBack = back)

    val palette = QuarkTheme.palette
    Scaffold(
        containerColor = palette.paper,
        contentWindowInsets = QuarkInsets.Zero,
        snackbarHost = {
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = if (embeddedInRail) Modifier.imePadding()
                else Modifier.imePadding().windowInsetsPadding(QuarkInsets.BottomBar)
            )
        }
    ) { _ ->
        val containerInsets = if (embeddedInRail) Modifier.imePadding()
        else Modifier.imePadding().windowInsetsPadding(QuarkInsets.SafeDrawing)
        BoxWithConstraints(
            Modifier.fillMaxSize().background(palette.paper).then(containerInsets),
            contentAlignment = Alignment.TopCenter
        ) {
            val padding = QuarkSpacing.horizontalPadding(maxWidth)
            val canSave = form.dirty && form.warning == null && !form.busy
            val maxWidthLimit = if (embeddedInRail) AdaptiveLayout.SettingsRailMaxWidth
            else AdaptiveLayout.SettingsCompactMaxWidth
            val saveAction: () -> Unit = {
                focus.clearFocus()
                tasks.launch { form.save() }
            }
            Column(Modifier.widthIn(max = maxWidthLimit).fillMaxWidth()) {
                if (embeddedInRail) {
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 64.dp)
                            .padding(horizontal = padding, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "设置",
                            Modifier.weight(1f).semantics { heading() },
                            style = MaterialTheme.typography.headlineMedium,
                            color = palette.ink
                        )
                        SettingsSaveAction(canSave, saveAction)
                    }
                } else {
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 58.dp).padding(horizontal = padding - 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(Modifier.weight(1f)) {
                            IconButton(onClick = back, enabled = !form.busy) {
                                Icon(QuarkIcons.Back, contentDescription = "返回片库")
                            }
                        }
                        Text("设置", style = MaterialTheme.typography.titleLarge, color = palette.ink)
                        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                            SettingsSaveAction(canSave, saveAction)
                        }
                    }
                }
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                    .padding(horizontal = padding).padding(bottom = 30.dp)) {
                    DirectorySection(form, retry = { tasks.launch { form.load() } })
                    TokenSection(form, hasCustom, hasDefault)
                    HistorySection(form, confirm = { confirmation = it })
                    LogoutSection(form, confirm = { confirmation = it })
                    Text("Kino · v${BuildConfig.VERSION_NAME}",
                        Modifier.fillMaxWidth().padding(top = 34.dp), color = palette.sub,
                        style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center)
                }
            }
        }
    }

    confirmation?.let { action ->
        val destructive = action != Confirmation.Discard
        AlertDialog(
            onDismissRequest = {
                confirmation = null
                pendingLeave = null
            },
            title = { Text(action.title) },
            text = action.description?.let { description -> { Text(description) } },
            confirmButton = {
                TextButton(onClick = {
                    val proceed = pendingLeave
                    confirmation = null
                    pendingLeave = null
                    when (action) {
                        Confirmation.Discard -> (proceed ?: onBack)()
                        Confirmation.ClearHistory -> tasks.launch { form.clearHistory() }
                        Confirmation.Logout -> {
                            form.busy = true
                            form.token = ""
                            model.logout()
                        }
                    }
                }) { Text(action.confirm, color = if (destructive) palette.alert else palette.brand) }
            },
            dismissButton = {
                TextButton(onClick = {
                    confirmation = null
                    pendingLeave = null
                }) {
                    Text(if (action == Confirmation.Discard) "继续编辑" else "取消")
                }
            }
        )
    }
}

@Composable
private fun SettingsSaveAction(canSave: Boolean, onSave: () -> Unit) {
    if (canSave) {
        Button(
            onClick = onSave,
            shape = RoundedCornerShape(20.dp),
            contentPadding = PaddingValues(horizontal = 18.dp, vertical = 8.dp),
            modifier = Modifier.heightIn(min = 40.dp)
        ) { Text("保存") }
    } else {
        TextButton(enabled = false, onClick = {}) { Text("保存") }
    }
}

@Composable
private fun SettingsGroup(title: String, content: @Composable ColumnScope.() -> Unit) {
    val palette = QuarkTheme.palette
    Text(title, Modifier.padding(start = 6.dp, top = 24.dp, bottom = 9.dp).semantics { heading() },
        style = MaterialTheme.typography.titleSmall, color = palette.sub)
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp), color = palette.card) {
        Column(content = content)
    }
}

@Composable
private fun Note(text: String, warning: Boolean = false) {
    val palette = QuarkTheme.palette
    Text(text, Modifier.padding(horizontal = 6.dp, vertical = 9.dp)
        .semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.bodyMedium, color = if (warning) palette.alert else palette.sub)
}

@Composable
private fun SettingMark(icon: ImageVector, accent: Boolean = false) {
    val palette = QuarkTheme.palette
    Box(Modifier.size(32.dp).background(if (accent) palette.tint else palette.brand, RoundedCornerShape(10.dp)),
        contentAlignment = Alignment.Center) {
        Icon(icon, null, Modifier.size(19.dp), tint = if (accent) palette.brand else palette.onBrand)
    }
}

@Composable
private fun fieldColors(): TextFieldColors {
    val card = QuarkTheme.palette.card
    return TextFieldDefaults.colors(
        focusedContainerColor = card, unfocusedContainerColor = card,
        disabledContainerColor = card, errorContainerColor = card,
        unfocusedIndicatorColor = Color.Transparent, disabledIndicatorColor = Color.Transparent
    )
}

@Composable
private fun DirectorySection(form: SettingsForm, retry: () -> Unit) {
    val enabled = form.scope.persistent && !form.busy && !form.loadFailed
    SettingsGroup("网盘目录") {
        DirectoryField("剧集", QuarkIcons.Tv, DEFAULT_TV, form.tv, enabled) {
            form.tv = it
            form.feedback = null
        }
        HorizontalDivider(Modifier.padding(horizontal = 16.dp))
        DirectoryField("电影", QuarkIcons.Movie, DEFAULT_MOVIE, form.movie, enabled) {
            form.movie = it
            form.feedback = null
        }
    }
    val warning = form.warning
    when {
        !form.scope.persistent -> Note("当前为临时游客会话，使用默认目录，无法保存个人目录设置。")
        form.loadFailed -> {
            Note("目录设置读取失败，请重试。", warning = true)
            TextButton(onClick = retry, enabled = !form.busy) { Text("重新读取目录") }
        }
        warning != null -> Note(warning, warning = true)
        else -> Note("填写夸克网盘根目录下的文件夹名。留空会恢复默认目录。")
    }
}

@Composable
private fun DirectoryField(
    label: String, icon: ImageVector, defaultName: String, value: String, enabled: Boolean, onEdit: (String) -> Unit
) {
    TextField(
        value = value,
        onValueChange = { onEdit(it.take(150)) },
        modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp).semantics { contentDescription = "${label}目录" },
        enabled = enabled,
        isError = value.hasSeparator(),
        singleLine = true,
        leadingIcon = {
            Row(Modifier.padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                SettingMark(icon)
                Text(label, Modifier.padding(start = 12.dp), color = QuarkTheme.palette.ink)
            }
        },
        placeholder = { Text(defaultName, Modifier.fillMaxWidth(), textAlign = TextAlign.End) },
        textStyle = MaterialTheme.typography.bodyLarge.copy(textAlign = TextAlign.End),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
        colors = fieldColors()
    )
}

@Composable
private fun TokenSection(form: SettingsForm, hasCustom: Boolean, hasDefault: Boolean) {
    val palette = QuarkTheme.palette
    SettingsGroup("海报与简介") {
        Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically) {
            SettingMark(QuarkIcons.Key, accent = true)
            Text("TMDB", Modifier.padding(horizontal = 12.dp), style = MaterialTheme.typography.titleMedium)
            val status = when {
                form.removing -> if (hasDefault) "等待恢复内置令牌" else "等待移除"
                form.token.isNotBlank() -> "待保存"
                hasCustom -> "使用个人令牌"
                hasDefault -> "使用内置令牌"
                else -> "未配置"
            }
            Text(status, Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                color = palette.sub, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.End)
        }
        HorizontalDivider(Modifier.padding(horizontal = 16.dp))
        TextField(
            value = form.token,
            onValueChange = {
                form.token = it
                form.removing = false
                form.feedback = null
            },
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "个人 TMDB 只读令牌" },
            enabled = !form.busy,
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password,
                autoCorrectEnabled = false, imeAction = ImeAction.Done),
            placeholder = { Text(if (hasCustom) "输入新令牌以替换" else "粘贴个人只读令牌（可选）") },
            colors = fieldColors()
        )
        if (hasCustom) {
            HorizontalDivider(Modifier.padding(horizontal = 16.dp))
            TextButton(
                modifier = Modifier.fillMaxWidth().heightIn(min = QuarkSpacing.MinTouchTarget),
                enabled = !form.busy,
                onClick = {
                    form.token = ""
                    form.removing = !form.removing
                    form.feedback = null
                }
            ) {
                Text(when {
                    form.removing -> "撤销操作"
                    hasDefault -> "恢复内置令牌"
                    else -> "移除个人令牌"
                })
            }
        }
    }
    Note(if (hasDefault) {
        "从 TMDB 获取海报、评分和演员信息。已内置默认只读令牌，开箱即可使用；如需使用个人令牌可在此覆盖，个人令牌仅加密保存在本机，可随时恢复内置令牌。"
    } else {
        "个人 TMDB 只读令牌用于获取海报与简介，在本设备加密保存，同一设备上的账号共享。退出夸克账号不会自动清除，可随时替换或主动移除。"
    })
}

@Composable
private fun HistorySection(form: SettingsForm, confirm: (Confirmation) -> Unit) {
    val palette = QuarkTheme.palette
    SettingsGroup("观看记录") {
        TextButton(
            modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp),
            colors = ButtonDefaults.textButtonColors(contentColor = palette.ink),
            enabled = form.scope.persistent && !form.busy,
            onClick = { confirm(Confirmation.ClearHistory) }
        ) {
            Icon(QuarkIcons.Clock, null, Modifier.size(20.dp))
            Spacer(Modifier.width(9.dp))
            Text("清除当前账号观看记录", textAlign = TextAlign.Center)
        }
    }
    if (!form.scope.persistent) {
        Note("临时游客会话不会保存观看记录，无需清除。")
    }
}

@Composable
private fun LogoutSection(form: SettingsForm, confirm: (Confirmation) -> Unit) {
    val palette = QuarkTheme.palette
    SettingsGroup("账号") {
        TextButton(
            modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp),
            colors = ButtonDefaults.textButtonColors(contentColor = palette.alert),
            enabled = !form.busy,
            onClick = { confirm(Confirmation.Logout) }
        ) {
            Icon(QuarkIcons.Exit, null, Modifier.size(20.dp))
            Spacer(Modifier.width(9.dp))
            Text("退出登录")
        }
    }
}
