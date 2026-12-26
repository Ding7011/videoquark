package com.quarkmedia.player.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.util.UnstableApi
import com.quarkmedia.player.BuildConfig
import com.quarkmedia.player.data.ScanMode
import com.quarkmedia.player.data.local.*
import com.quarkmedia.player.domain.AddSourceResult
import com.quarkmedia.player.ui.theme.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private class SettingsForm(
    val scope: SessionScope,
    private val store: AccountStore,
    private val vault: SecretVault
) {
    // Only newly typed input lives here. It never participates in saved instance state.
    var token by mutableStateOf("")
    var removing by mutableStateOf(false)
    var busy by mutableStateOf(false)
    var feedback by mutableStateOf<String?>(null)

    val dirty get() = token.isNotBlank() || removing

    suspend fun save() {
        if (busy || !dirty || !store.isCurrent(scope)) return
        busy = true
        feedback = null
        try {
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
    ClearHistory("清除当前账号观看记录？", "清除记录", "仅清除当前账号在本机的观看记录，清除后无法恢复。")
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
    val snapshot by model.activeSessionState.collectAsStateWithLifecycle()
    val savedAccounts by model.savedAccounts.collectAsStateWithLifecycle()
    val session = snapshot.scope ?: return
    val drive = snapshot.verifiedDrive
    val hasCustom by model.secretVault.customTmdbTokenConfigured.collectAsStateWithLifecycle()
    val hasDefault = model.secretVault.hasDefaultTmdbToken
    val sources by remember(session) { model.accountStore.observeMediaSources(session) }
        .collectAsStateWithLifecycle(emptyList())
    val excludedFolders by remember(session) { model.accountStore.observeExcludedFolders(session) }
        .collectAsStateWithLifecycle(emptyList())
    val prefs by remember(session) { model.accountStore.observePreferences(session) }
        .collectAsStateWithLifecycle(AccountPrefEntity(""))
    val collections by remember(session) { model.accountStore.observeCollections(session) }
        .collectAsStateWithLifecycle(emptyList())
    val activeMovies by remember(session) { model.accountStore.observeActiveWorks(session, MediaType.MOVIE) }
        .collectAsStateWithLifecycle(emptyList())
    val openCollection = LocalOpenCollection.current
    val form = remember(session) { SettingsForm(session, model.accountStore, model.secretVault) }
    val tasks = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val snackbarHostState = remember { SnackbarHostState() }
    var confirmation by remember(session) { mutableStateOf<Confirmation?>(null) }
    var manageCollectionsOpen by remember(session) { mutableStateOf(false) }
    var sourceToDelete by remember(session) { mutableStateOf<MediaSourceEntity?>(null) }
    var aliasTarget by remember(session) { mutableStateOf<SavedAccountEntity?>(null) }
    var removeAccountTarget by remember(session) { mutableStateOf<SavedAccountEntity?>(null) }
    var pickerMode by remember(session) { mutableStateOf<FolderPickerMode?>(null) }
    var scannedFolders by remember(session) { mutableStateOf<List<ScannedFolderEntity>>(emptyList()) }
    var pendingLeave by remember(session) { mutableStateOf<(() -> Unit)?>(null) }

    LaunchedEffect(session) {
        if (session.persistent) {
            withContext(Dispatchers.IO) { model.accountStore.scanSources(session) }
        }
    }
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

    fun openPicker(mode: FolderPickerMode) {
        if (!session.persistent || drive == null) {
            form.feedback = "当前无法访问网盘目录"
            return
        }
        tasks.launch {
            scannedFolders = withContext(Dispatchers.IO) { model.accountStore.listAllScannedFolders(session) }
            pickerMode = mode
        }
    }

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
    ) { innerPadding ->
        val containerInsets = if (embeddedInRail) Modifier.imePadding()
        else Modifier.imePadding().windowInsetsPadding(QuarkInsets.SafeDrawing)
        BoxWithConstraints(
            Modifier.fillMaxSize().background(palette.paper).padding(innerPadding).then(containerInsets),
            contentAlignment = Alignment.TopCenter
        ) {
            val padding = QuarkSpacing.horizontalPadding(maxWidth)
            val canSave = form.dirty && !form.busy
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
                Column(
                    Modifier.fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = padding)
                        .padding(bottom = 30.dp)
                ) {
                    AccountsSection(
                        busy = form.busy,
                        snapshot = snapshot,
                        accounts = savedAccounts,
                        onSwitch = { account -> requestLeave { model.switchAccount(account.accountId) } },
                        onReauthCurrent = { requestLeave(model::requestReauth) },
                        onRetryVerify = model::retrySessionVerification,
                        onEditAvatar = model::openAvatarEditor,
                        onEditAlias = { aliasTarget = it },
                        onRequestRemove = { removeAccountTarget = it },
                        onAddAccount = { requestLeave(model::addAccount) },
                        onGuestLogout = {
                            requestLeave {
                                form.busy = true
                                form.token = ""
                                model.logout()
                            }
                        }
                    )
                    if (drive == null && session.persistent) {
                        Note(
                            "当前账号尚未完成网盘校验，暂时无法选择网盘目录或发起扫描。",
                            warning = snapshot.authState == SessionAuthState.Expired ||
                                snapshot.authState == SessionAuthState.IdentityMismatch
                        )
                    }

                    MediaSourcesSection(
                        persistent = session.persistent,
                        busy = form.busy,
                        sources = sources,
                        hasDrive = drive != null,
                        onAddSource = { openPicker(FolderPickerMode.ADD_SOURCE) },
                        onToggleEnabled = { source, enabled ->
                            tasks.launch {
                                val ok = withContext(Dispatchers.IO) {
                                    model.accountStore.setSourceEnabled(session, source.sourceKey, enabled)
                                }
                                if (ok) {
                                    if (enabled && drive != null) {
                                        model.requestScan(session, ScanMode.QUICK, setOf(source.sourceKey))
                                    }
                                    form.feedback = if (enabled) "已启用「${source.displayName}」" else "已停用「${source.displayName}」"
                                }
                            }
                        },
                        onChangeModeHint = { source, modeHint ->
                            tasks.launch {
                                val ok = withContext(Dispatchers.IO) {
                                    model.accountStore.setSourceModeHint(session, source.sourceKey, modeHint)
                                }
                                if (ok) {
                                    if (source.enabled && drive != null) {
                                        model.requestScan(session, ScanMode.DEEP, setOf(source.sourceKey))
                                    }
                                    form.feedback = "已更新「${source.displayName}」的归类倾向"
                                }
                            }
                        },
                        onToggleOnlineMetadata = { source, enabled ->
                            tasks.launch {
                                val ok = withContext(Dispatchers.IO) {
                                    model.accountStore.setSourceOnlineMetadataEnabled(session, source.sourceKey, enabled)
                                }
                                if (ok) {
                                    if (enabled) model.requestMetadataEnrich()
                                    form.feedback = if (enabled) {
                                        "已开启「${source.displayName}」的在线识别"
                                    } else {
                                        "「${source.displayName}」已切换为仅本地模式"
                                    }
                                }
                            }
                        },
                        onDeepRescan = { source ->
                            val currentDrive = drive
                            if (currentDrive != null) {
                                model.requestScan(session, ScanMode.DEEP, setOf(source.sourceKey))
                                form.feedback = "已开始深度重扫「${source.displayName}」"
                            }
                        },
                        onRequestDelete = { sourceToDelete = it }
                    )

                    if (session.persistent) {
                        ExcludedFoldersSection(
                            busy = form.busy,
                            excluded = excludedFolders,
                            hasDrive = drive != null,
                            onAddExcluded = { openPicker(FolderPickerMode.ADD_EXCLUSION) },
                            onRemoveExcluded = { folder ->
                                tasks.launch {
                                    val ok = withContext(Dispatchers.IO) {
                                        model.accountStore.removeExcludedFolder(session, folder.folderFid)
                                    }
                                    if (ok) {
                                        form.feedback = "已移出排除目录「${folder.displayName}」"
                                    }
                                }
                            }
                        )
                        SettingsGroup("显示与聚合") {
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text("多季剧集合并展示", style = MaterialTheme.typography.bodyLarge, color = palette.ink)
                                    Text(
                                        "同剧多季在片库合并为一张卡片，详情页与全屏内可直接切季",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = palette.sub
                                    )
                                }
                                Switch(
                                    checked = prefs.groupMultiSeasonTv,
                                    enabled = !form.busy,
                                    modifier = Modifier.semantics { contentDescription = "多季剧集合并展示" },
                                    onCheckedChange = { enabled ->
                                        tasks.launch {
                                            val ok = withContext(Dispatchers.IO) {
                                                model.accountStore.setGroupMultiSeasonTv(session, enabled)
                                            }
                                            form.feedback = when {
                                                !ok -> "未能保存显示设置"
                                                enabled -> "已合并展示多季剧集"
                                                else -> "已按单季展示剧集"
                                            }
                                        }
                                    }
                                )
                            }
                            HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = palette.rule)
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text("系列电影合集折叠展示", style = MaterialTheme.typography.bodyLarge, color = palette.ink)
                                    Text(
                                        "同系列电影达到 2 部及以上时折叠为合集卡，关闭后不额外联网补查合集",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = palette.sub
                                    )
                                }
                                Switch(
                                    checked = prefs.groupMovieCollections,
                                    enabled = !form.busy,
                                    modifier = Modifier.semantics { contentDescription = "系列电影合集折叠展示" },
                                    onCheckedChange = { enabled ->
                                        tasks.launch {
                                            val ok = withContext(Dispatchers.IO) {
                                                model.accountStore.setGroupMovieCollections(session, enabled)
                                            }
                                            if (ok && enabled) model.requestMetadataEnrich()
                                            form.feedback = when {
                                                !ok -> "未能保存显示设置"
                                                enabled -> "已开启系列电影合集折叠"
                                                else -> "已关闭系列电影合集折叠"
                                            }
                                        }
                                    }
                                )
                            }
                            HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = palette.rule)
                            TextButton(
                                modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp),
                                enabled = !form.busy,
                                onClick = { manageCollectionsOpen = true }
                            ) {
                                Text("管理电影合集（${collections.size} 个）")
                            }
                        }
                        ScanOptionsSection(
                            busy = form.busy,
                            filterSmallFiles = prefs.filterSmallFiles,
                            onToggleFilterSmall = { enabled ->
                                tasks.launch {
                                    val ok = withContext(Dispatchers.IO) {
                                        model.accountStore.setFilterSmallFiles(session, enabled)
                                    }
                                    if (ok) {
                                        form.feedback = if (enabled) "已开启小文件过滤（< 30MB）" else "已关闭小文件过滤"
                                    }
                                }
                            }
                        )
                    }

                    TokenSection(form, hasCustom, hasDefault)
                    HistorySection(form, confirm = { confirmation = it })
                    Text(
                        "Kino · v${BuildConfig.VERSION_NAME}",
                        Modifier.fillMaxWidth().padding(top = 34.dp),
                        color = palette.sub,
                        style = MaterialTheme.typography.labelMedium,
                        textAlign = TextAlign.Center
                    )
                }
            }
        }
    }

    val activePicker = pickerMode
    val activeDrive = drive
    if (activePicker != null && activeDrive != null && session.persistent) {
        QuarkFolderPickerDialog(
            model = model,
            drive = activeDrive,
            mode = activePicker,
            existingSources = sources,
            scannedFolders = scannedFolders,
            excludedFids = excludedFolders.mapTo(hashSetOf()) { it.folderFid },
            onDismiss = { pickerMode = null },
            onConfirm = { picked ->
                pickerMode = null
                tasks.launch {
                    when (activePicker) {
                        FolderPickerMode.ADD_SOURCE -> {
                            val result = withContext(Dispatchers.IO) {
                                model.accountStore.addMediaSource(
                                    scope = session,
                                    rootFid = picked.folderFid,
                                    displayName = picked.displayName,
                                    pathText = picked.pathText,
                                    modeHint = picked.modeHint,
                                    onlineMetadataEnabled = picked.onlineMetadataEnabled,
                                    ancestorFids = picked.ancestorFids
                                )
                            }
                            when (result) {
                                is AddSourceResult.Added -> {
                                    model.requestScan(
                                        session, ScanMode.DEEP, setOf(result.source.sourceKey)
                                    )
                                    form.feedback = "已添加「${result.source.displayName}」，正在后台扫描"
                                }
                                is AddSourceResult.Conflict -> {
                                    form.feedback = result.conflict.message
                                }
                                AddSourceResult.Rejected -> {
                                    form.feedback = "添加目录失败，请重试"
                                }
                            }
                        }
                        FolderPickerMode.ADD_EXCLUSION -> {
                            val ok = withContext(Dispatchers.IO) {
                                model.accountStore.addExcludedFolder(
                                    scope = session,
                                    folderFid = picked.folderFid,
                                    sourceKey = picked.matchedSourceKey,
                                    displayName = picked.displayName,
                                    pathText = picked.pathText
                                )
                            }
                            form.feedback = if (ok) "已排除目录「${picked.displayName}」" else "添加排除目录失败"
                        }
                    }
                }
            }
        )
    }

    sourceToDelete?.let { source ->
        AlertDialog(
            onDismissRequest = { sourceToDelete = null },
            title = { Text("移除媒体源「${source.displayName}」？") },
            text = { Text("仅移除 Kino 本机的媒体索引与海报缓存，绝不会删除夸克网盘中的原文件，也会完整保留你的观看记录。") },
            confirmButton = {
                TextButton(onClick = {
                    sourceToDelete = null
                    tasks.launch {
                        val ok = withContext(Dispatchers.IO) {
                            model.accountStore.deleteMediaSource(session, source.sourceKey)
                        }
                        form.feedback = if (ok) "已移除「${source.displayName}」" else "移除失败，请重试"
                    }
                }) { Text("移除", color = palette.alert) }
            },
            dismissButton = {
                TextButton(onClick = { sourceToDelete = null }) { Text("取消") }
            }
        )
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

    aliasTarget?.let { target ->
        AccountAliasDialog(
            account = target,
            onDismiss = { aliasTarget = null },
            onSave = { nextAlias ->
                aliasTarget = null
                model.updateAccountAlias(target.accountId, nextAlias) { ok ->
                    form.feedback = if (ok) "已更新账号备注" else "备注更新失败，请重试"
                }
            }
        )
    }

    removeAccountTarget?.let { target ->
        val isCurrent = target.accountId == snapshot.accountId
        AccountRemoveDialog(
            account = target,
            isCurrent = isCurrent,
            hasOtherAccounts = savedAccounts.size > 1,
            onDismiss = { removeAccountTarget = null },
            onConfirm = { clearLocalData ->
                removeAccountTarget = null
                if (isCurrent) {
                    requestLeave {
                        form.busy = true
                        form.token = ""
                        model.removeAccount(target.accountId, clearLocalData)
                    }
                } else {
                    model.removeAccount(target.accountId, clearLocalData)
                    form.feedback = if (clearLocalData) "已移除「${target.label}」并清空本机数据"
                    else "已移除「${target.label}」"
                }
            }
        )
    }

    if (manageCollectionsOpen && session.persistent) {
        ManageCollectionsDialog(
            collections = collections.map { it.toCollectionRecord() }.sortedBy { it.effectiveName },
            movies = activeMovies,
            onOpenCollection = { cid ->
                requestLeave { openCollection(cid) }
            },
            onCreateCustom = { name ->
                tasks.launch {
                    val created = withContext(Dispatchers.IO) {
                        model.accountStore.createCustomCollection(session, name, emptyList(), System.currentTimeMillis())
                    }
                    form.feedback = if (created != null) "已创建合集「$name」" else "创建合集失败"
                }
            },
            onRename = { cid, alias ->
                tasks.launch(Dispatchers.IO) { model.accountStore.renameCollection(session, cid, alias) }
            },
            onSetCollapsed = { cid, collapsed ->
                tasks.launch(Dispatchers.IO) { model.accountStore.setCollectionCollapsed(session, cid, collapsed) }
            },
            onDissolveCustom = { cid ->
                tasks.launch {
                    val ok = withContext(Dispatchers.IO) { model.accountStore.dissolveCustomCollection(session, cid) }
                    if (ok) form.feedback = "已解散自定义合集"
                }
            },
            onDismiss = { manageCollectionsOpen = false }
        )
    }
}

@Composable
private fun MediaSourcesSection(
    persistent: Boolean,
    busy: Boolean,
    sources: List<MediaSourceEntity>,
    hasDrive: Boolean,
    onAddSource: () -> Unit,
    onToggleEnabled: (MediaSourceEntity, Boolean) -> Unit,
    onChangeModeHint: (MediaSourceEntity, String) -> Unit,
    onToggleOnlineMetadata: (MediaSourceEntity, Boolean) -> Unit,
    onDeepRescan: (MediaSourceEntity) -> Unit,
    onRequestDelete: (MediaSourceEntity) -> Unit
) {
    val palette = QuarkTheme.palette
    SettingsGroup("媒体源管理") {
        if (!persistent) {
            Row(
                Modifier.fillMaxWidth().padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                SettingMark(QuarkIcons.Folder, accent = true)
                Text(
                    "临时游客模式使用默认「电视剧 / 电影」目录",
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.sub
                )
            }
            return@SettingsGroup
        }

        if (sources.isEmpty()) {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 18.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text("尚未添加媒体目录", style = MaterialTheme.typography.titleMedium, color = palette.ink)
                Text(
                    "选择一个或多个夸克网盘影视文件夹，Kino 将递归发现影片并自动整理分类。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.sub
                )
            }
        } else {
            sources.forEachIndexed { index, source ->
                if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = palette.rule)
                MediaSourceRow(
                    source = source,
                    busy = busy,
                    hasDrive = hasDrive,
                    onToggleEnabled = { onToggleEnabled(source, it) },
                    onChangeModeHint = { onChangeModeHint(source, it) },
                    onToggleOnlineMetadata = { onToggleOnlineMetadata(source, it) },
                    onDeepRescan = { onDeepRescan(source) },
                    onRequestDelete = { onRequestDelete(source) }
                )
            }
        }
        HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = palette.rule)
        TextButton(
            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
            enabled = !busy && hasDrive,
            onClick = onAddSource
        ) {
            Icon(QuarkIcons.Folder, null, Modifier.size(19.dp))
            Spacer(Modifier.width(8.dp))
            Text("添加夸克目录")
        }
    }
    Note(
        if (!persistent) "当前为临时游客会话，无法管理媒体源。"
        else "目录决定扫描范围，不会修改或删除夸克网盘文件；移除或停用来源后仍保留观看记录。"
    )
}

@Composable
private fun MediaSourceRow(
    source: MediaSourceEntity,
    busy: Boolean,
    hasDrive: Boolean,
    onToggleEnabled: (Boolean) -> Unit,
    onChangeModeHint: (String) -> Unit,
    onToggleOnlineMetadata: (Boolean) -> Unit,
    onDeepRescan: () -> Unit,
    onRequestDelete: () -> Unit
) {
    val palette = QuarkTheme.palette
    val icon = when (source.modeHint) {
        SourceModeHint.TV -> QuarkIcons.Tv
        SourceModeHint.MOVIE -> QuarkIcons.Movie
        else -> QuarkIcons.Folder
    }
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            SettingMark(icon, accent = !source.enabled)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = source.displayName,
                        style = MaterialTheme.typography.titleMedium,
                        color = palette.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (source.rootFid == null) {
                        StatusPill("待解析", palette.well, palette.sub)
                    } else if (!source.enabled) {
                        StatusPill("已停用", palette.well, palette.sub)
                    } else if (!source.onlineMetadataEnabled) {
                        StatusPill("仅本地", palette.tint, palette.brand)
                    }
                }
                Text(
                    text = source.pathText.ifBlank { "/${source.targetName}" },
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.sub,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Switch(
                checked = source.enabled,
                enabled = !busy,
                onCheckedChange = onToggleEnabled,
                modifier = Modifier.semantics { contentDescription = "启用${source.displayName}" }
            )
        }

        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("归类", style = MaterialTheme.typography.bodySmall, color = palette.sub)
            SourceModeChip("自动识别", source.modeHint == SourceModeHint.AUTO, !busy) {
                if (source.modeHint != SourceModeHint.AUTO) onChangeModeHint(SourceModeHint.AUTO)
            }
            SourceModeChip("仅作剧集", source.modeHint == SourceModeHint.TV, !busy) {
                if (source.modeHint != SourceModeHint.TV) onChangeModeHint(SourceModeHint.TV)
            }
            SourceModeChip("仅作电影", source.modeHint == SourceModeHint.MOVIE, !busy) {
                if (source.modeHint != SourceModeHint.MOVIE) onChangeModeHint(SourceModeHint.MOVIE)
            }
        }

        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text("在线识别海报与资料", style = MaterialTheme.typography.bodyMedium, color = palette.ink)
                Text(
                    if (source.onlineMetadataEnabled) "已开启 TMDB 匹配与远端海报" else "已关闭，不向 TMDB 外发片名或加载远端图",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.sub
                )
            }
            Switch(
                checked = source.onlineMetadataEnabled,
                enabled = !busy,
                onCheckedChange = onToggleOnlineMetadata,
                modifier = Modifier.semantics { contentDescription = "${source.displayName}在线识别" }
            )
        }

        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextButton(
                enabled = !busy && source.enabled && hasDrive,
                onClick = onDeepRescan
            ) {
                Icon(QuarkIcons.Refresh, null, Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("深度重扫")
            }
            TextButton(
                enabled = !busy,
                onClick = onRequestDelete
            ) {
                Text("移除", color = palette.alert)
            }
        }
    }
}

@Composable
private fun SourceModeChip(label: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    FilterChip(
        selected = selected,
        enabled = enabled,
        onClick = onClick,
        label = { Text(label, style = MaterialTheme.typography.labelSmall) }
    )
}

@Composable
private fun StatusPill(text: String, bg: Color, fg: Color) {
    Box(
        Modifier
            .background(bg, RoundedCornerShape(6.dp))
            .padding(horizontal = 6.dp, vertical = 2.dp)
    ) {
        Text(text, style = MaterialTheme.typography.labelSmall, color = fg)
    }
}

@Composable
private fun ExcludedFoldersSection(
    busy: Boolean,
    excluded: List<ExcludedFolderEntity>,
    hasDrive: Boolean,
    onAddExcluded: () -> Unit,
    onRemoveExcluded: (ExcludedFolderEntity) -> Unit
) {
    val palette = QuarkTheme.palette
    SettingsGroup("排除目录") {
        if (excluded.isEmpty()) {
            Text(
                "尚未设置排除目录。可排除相册、备份、花絮或工作文件夹，避免进入扫描与在线识别。",
                Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = palette.sub
            )
        } else {
            excluded.forEachIndexed { index, folder ->
                if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = palette.rule)
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(QuarkIcons.Shield, null, Modifier.size(20.dp), tint = palette.sub)
                    Column(Modifier.weight(1f)) {
                        Text(
                            folder.displayName,
                            style = MaterialTheme.typography.bodyLarge,
                            color = palette.ink,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (folder.pathText.isNotBlank()) {
                            Text(
                                folder.pathText,
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.sub,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    TextButton(enabled = !busy, onClick = { onRemoveExcluded(folder) }) {
                        Text("移除", color = palette.alert)
                    }
                }
            }
        }
        HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = palette.rule)
        TextButton(
            modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp),
            enabled = !busy && hasDrive,
            onClick = onAddExcluded
        ) {
            Text("添加排除目录")
        }
    }
}

@Composable
private fun ScanOptionsSection(
    busy: Boolean,
    filterSmallFiles: Boolean,
    onToggleFilterSmall: (Boolean) -> Unit
) {
    val palette = QuarkTheme.palette
    SettingsGroup("扫描选项") {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text("忽略小于 30MB 的短视频", style = MaterialTheme.typography.bodyLarge, color = palette.ink)
                Text(
                    "默认关闭，避免误跳过短剧与短片；开启后可在下次重扫生效，随时可恢复",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.sub
                )
            }
            Switch(
                checked = filterSmallFiles,
                enabled = !busy,
                onCheckedChange = onToggleFilterSmall,
                modifier = Modifier.semantics { contentDescription = "忽略小于 30MB 的短视频" }
            )
        }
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
    Text(
        title,
        Modifier.padding(start = 6.dp, top = 24.dp, bottom = 9.dp).semantics { heading() },
        style = MaterialTheme.typography.titleSmall,
        color = palette.sub
    )
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp), color = palette.card) {
        Column(content = content)
    }
}

@Composable
private fun Note(text: String, warning: Boolean = false) {
    val palette = QuarkTheme.palette
    Text(
        text,
        Modifier.padding(horizontal = 6.dp, vertical = 9.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.bodyMedium,
        color = if (warning) palette.alert else palette.sub
    )
}

@Composable
private fun SettingMark(icon: ImageVector, accent: Boolean = false) {
    val palette = QuarkTheme.palette
    Box(
        Modifier.size(32.dp).background(if (accent) palette.tint else palette.brand, RoundedCornerShape(10.dp)),
        contentAlignment = Alignment.Center
    ) {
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
private fun TokenSection(form: SettingsForm, hasCustom: Boolean, hasDefault: Boolean) {
    val palette = QuarkTheme.palette
    SettingsGroup("海报与简介") {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            SettingMark(QuarkIcons.Key, accent = true)
            Text("TMDB", Modifier.padding(horizontal = 12.dp), style = MaterialTheme.typography.titleMedium)
            val status = when {
                form.removing -> if (hasDefault) "等待恢复内置令牌" else "等待移除"
                form.token.isNotBlank() -> "待保存"
                hasCustom -> "使用个人令牌"
                hasDefault -> "使用内置令牌"
                else -> "未配置"
            }
            Text(
                status,
                Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                color = palette.sub,
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.End
            )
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
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Password,
                autoCorrectEnabled = false,
                imeAction = ImeAction.Done
            ),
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
                Text(
                    when {
                        form.removing -> "撤销操作"
                        hasDefault -> "恢复内置令牌"
                        else -> "移除个人令牌"
                    }
                )
            }
        }
    }
    Note(
        if (hasDefault) {
            "从 TMDB 获取海报、评分和演员信息。已内置默认只读令牌，开箱即可使用；如需使用个人令牌可在此覆盖，个人令牌仅加密保存在本机，可随时恢复内置令牌。"
        } else {
            "个人 TMDB 只读令牌用于获取海报与简介，在本设备加密保存，同一设备上的账号共享。退出夸克账号不会自动清除，可随时替换或主动移除。"
        }
    )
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
private fun AccountsSection(
    busy: Boolean,
    snapshot: ActiveSessionState,
    accounts: List<SavedAccountEntity>,
    onSwitch: (SavedAccountEntity) -> Unit,
    onReauthCurrent: () -> Unit,
    onRetryVerify: () -> Unit,
    onEditAvatar: (SavedAccountEntity) -> Unit,
    onEditAlias: (SavedAccountEntity) -> Unit,
    onRequestRemove: (SavedAccountEntity) -> Unit,
    onAddAccount: () -> Unit,
    onGuestLogout: () -> Unit
) {
    val palette = QuarkTheme.palette
    val currentAccount = accounts.firstOrNull { it.accountId == snapshot.accountId }
    val atLimit = accounts.size >= MAX_SAVED_ACCOUNTS

    SettingsGroup("夸克账号") {
        if (snapshot.isGuest || snapshot.scope?.persistent != true) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                AccountAvatar(null, size = 38.dp)
                Column(Modifier.weight(1f)) {
                    Text("临时游客会话", style = MaterialTheme.typography.titleMedium, color = palette.ink)
                    Text("仅浏览网盘首页，不会保存媒体库与观看进度", style = MaterialTheme.typography.bodySmall, color = palette.sub)
                }
            }
            HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = palette.rule)
            TextButton(
                modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp),
                enabled = !busy,
                onClick = onGuestLogout
            ) {
                Icon(QuarkIcons.Exit, null, Modifier.size(18.dp), tint = palette.alert)
                Spacer(Modifier.width(8.dp))
                Text("退出游客会话", color = palette.alert)
            }
        } else {
            accounts.forEachIndexed { index, account ->
                if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = palette.rule)
                val isCurrent = account.accountId == snapshot.accountId
                val (statusLabel, isAlert) = accountStatusText(account, snapshot)
                val showDot = isAlert && (
                    account.sessionStatus == AccountSessionStatus.EXPIRED ||
                        (isCurrent && (snapshot.authState == SessionAuthState.Expired ||
                            snapshot.authState == SessionAuthState.IdentityMismatch))
                    )
                var menuOpen by remember(account.accountId) { mutableStateOf(false) }

                Row(
                    Modifier.fillMaxWidth().padding(start = 11.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(QuarkSpacing.MinTouchTarget)
                            .clip(CircleShape)
                            .clickable(enabled = !busy) { onEditAvatar(account) }
                            .semantics { contentDescription = "修改「${account.label}」的头像" },
                        contentAlignment = Alignment.Center
                    ) {
                        AccountAvatar(
                            account = account,
                            size = 38.dp,
                            showExpiredDot = showDot,
                            showEditBadge = true
                        )
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = account.label,
                                style = MaterialTheme.typography.titleMedium,
                                color = palette.ink,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false)
                            )
                            account.vipLabel?.let { AccountVipBadge(it) }
                        }
                        val subLine = buildString {
                            if (account.alias.isNotBlank() && account.alias != account.displayName) {
                                append(account.displayName)
                                append(" · ")
                            }
                            append(statusLabel)
                        }
                        Text(
                            text = subLine,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (isAlert) palette.alert else palette.sub,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (isCurrent) {
                            when (snapshot.authState) {
                                SessionAuthState.Expired, SessionAuthState.IdentityMismatch ->
                                    TextButton(
                                        enabled = !busy,
                                        onClick = onReauthCurrent,
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                                    ) { Text("重新扫码", color = palette.alert) }
                                is SessionAuthState.TransientError ->
                                    TextButton(
                                        enabled = !busy,
                                        onClick = onRetryVerify,
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                                    ) { Text("重试") }
                                else -> Unit
                            }
                            TextButton(
                                enabled = !busy,
                                onClick = { onEditAlias(account) },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                            ) { Text("备注") }
                        } else {
                            TextButton(
                                enabled = !busy,
                                onClick = { onSwitch(account) },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                            ) {
                                Text(
                                    if (account.sessionStatus == AccountSessionStatus.EXPIRED) "重新扫码" else "切换",
                                    color = if (account.sessionStatus == AccountSessionStatus.EXPIRED) palette.alert else palette.brand
                                )
                            }
                            KinoMenuBox(
                                expanded = menuOpen,
                                onDismissRequest = { menuOpen = false },
                                menuContent = {
                                    DropdownMenuItem(
                                        text = { Text("更换头像") },
                                        onClick = {
                                            menuOpen = false
                                            onEditAvatar(account)
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("修改备注") },
                                        onClick = {
                                            menuOpen = false
                                            onEditAlias(account)
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("移除账号", color = palette.alert) },
                                        onClick = {
                                            menuOpen = false
                                            onRequestRemove(account)
                                        }
                                    )
                                }
                            ) {
                                TextButton(
                                    enabled = !busy,
                                    onClick = { menuOpen = true },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                                ) { Text("更多", color = palette.sub) }
                            }
                        }
                    }
                }
            }
            HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = palette.rule)
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                    enabled = !busy && !atLimit,
                    onClick = onAddAccount
                ) {
                    Text(
                        if (atLimit) "已达上限（$MAX_SAVED_ACCOUNTS/$MAX_SAVED_ACCOUNTS）" else "+ 添加夸克账号",
                        fontWeight = FontWeight.Medium
                    )
                }
                if (currentAccount != null) {
                    VerticalDivider(Modifier.height(22.dp), thickness = 0.5.dp, color = palette.rule)
                    TextButton(
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                        enabled = !busy,
                        onClick = { onRequestRemove(currentAccount) }
                    ) {
                        Icon(QuarkIcons.Exit, null, Modifier.size(18.dp), tint = palette.alert)
                        Spacer(Modifier.width(6.dp))
                        Text("退出当前账号", color = palette.alert)
                    }
                }
            }
        }
    }
    Note("本机最多可保存 $MAX_SAVED_ACCOUNTS 个夸克账号，各自媒体源、海报墙与观看进度完全独立隔离。")
}
