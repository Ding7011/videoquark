package com.quarkmedia.player.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.media3.common.util.UnstableApi
import com.quarkmedia.player.data.local.MediaSourceEntity
import com.quarkmedia.player.data.local.ScannedFolderEntity
import com.quarkmedia.player.data.local.SourceModeHint
import com.quarkmedia.player.domain.CloudError
import com.quarkmedia.player.domain.Drive
import com.quarkmedia.player.domain.Entry
import com.quarkmedia.player.domain.Issue
import com.quarkmedia.player.domain.MediaSourceValidator
import com.quarkmedia.player.ui.theme.QuarkIcons
import com.quarkmedia.player.ui.theme.QuarkSpacing
import com.quarkmedia.player.ui.theme.QuarkTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class FolderPickerMode {
    ADD_SOURCE,
    ADD_EXCLUSION
}

data class FolderPickResult(
    val folderFid: String,
    val displayName: String,
    val pathText: String,
    val ancestorFids: List<String>,
    val modeHint: String,
    val onlineMetadataEnabled: Boolean,
    val matchedSourceKey: String
)

private data class PickerCrumb(
    val fid: String,
    val name: String,
    val path: String
)

private val ROOT_CRUMB = PickerCrumb("0", "全部文件", "/")

@UnstableApi
@Composable
fun QuarkFolderPickerDialog(
    model: AppSessionViewModel,
    drive: Drive,
    mode: FolderPickerMode,
    existingSources: List<MediaSourceEntity>,
    scannedFolders: List<ScannedFolderEntity>,
    excludedFids: Set<String>,
    onDismiss: () -> Unit,
    onConfirm: (FolderPickResult) -> Unit
) {
    val palette = QuarkTheme.palette
    val scope = rememberCoroutineScope()
    var crumbs by remember { mutableStateOf(listOf(ROOT_CRUMB)) }
    val current = crumbs.last()
    var folders by remember { mutableStateOf<List<Entry>>(emptyList()) }
    var nextPage by remember { mutableIntStateOf(1) }
    var hasMore by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(true) }
    var loadingMore by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var reloadNonce by remember { mutableIntStateOf(0) }

    var modeHint by remember { mutableStateOf(SourceModeHint.AUTO) }
    var onlineMetadataEnabled by remember { mutableStateOf(true) }

    val ancestorFids = remember(crumbs) { crumbs.dropLast(1).map { it.fid } }
    val conflict = remember(mode, current, ancestorFids, existingSources, scannedFolders) {
        if (mode == FolderPickerMode.ADD_SOURCE) {
            MediaSourceValidator.findConflict(
                candidateFid = current.fid,
                candidatePath = current.path,
                candidateAncestorFids = ancestorFids,
                existingSources = existingSources,
                scannedFolders = scannedFolders
            )
        } else {
            null
        }
    }
    val exclusionBlockedReason = remember(mode, current, excludedFids) {
        if (mode != FolderPickerMode.ADD_EXCLUSION) null
        else when {
            current.fid == "0" -> "不能排除整个网盘根目录，请进入需要排除的具体子目录"
            current.fid in excludedFids -> "该目录已在排除列表中"
            else -> null
        }
    }
    val matchedSourceKey = remember(crumbs, existingSources) {
        val chain = crumbs.map { it.fid }.toSet()
        existingSources.firstOrNull { it.rootFid != null && it.rootFid in chain }?.sourceKey.orEmpty()
    }

    LaunchedEffect(current.fid, reloadNonce) {
        loading = true
        loadingMore = false
        errorMessage = null
        folders = emptyList()
        nextPage = 1
        hasMore = false
        try {
            val page = withContext(Dispatchers.IO) {
                model.scanCoordinator.withForegroundPriority { drive.list(current.fid, 1) }
            }
            folders = page.items.filter { it.folder && it.fid.isNotBlank() && it.fid != "0" }
            hasMore = page.more
            nextPage = 2
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            errorMessage = when ((e as? CloudError)?.issue) {
                Issue.SESSION -> "夸克登录已失效，请重新登录"
                Issue.RATE_LIMITED -> "请求过于频繁，请稍后重试"
                else -> "无法读取网盘目录，请检查网络后重试"
            }
        } finally {
            loading = false
        }
    }

    fun loadMore() {
        if (loading || loadingMore || !hasMore) return
        val targetFid = current.fid
        val pageToLoad = nextPage
        loadingMore = true
        scope.launch {
            try {
                val page = withContext(Dispatchers.IO) {
                    model.scanCoordinator.withForegroundPriority { drive.list(targetFid, pageToLoad) }
                }
                if (crumbs.last().fid == targetFid) {
                    val existing = folders.mapTo(hashSetOf()) { it.fid }
                    val added = page.items.filter { it.folder && it.fid.isNotBlank() && it.fid != "0" && existing.add(it.fid) }
                    folders = folders + added
                    hasMore = page.more && (added.isNotEmpty() || page.rawFids.isNotEmpty())
                    nextPage = pageToLoad + 1
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (crumbs.last().fid == targetFid) errorMessage = "加载更多目录失败，请重试"
            } finally {
                if (crumbs.last().fid == targetFid) loadingMore = false
            }
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.92f)
                .widthIn(max = 560.dp)
                .heightIn(min = 380.dp, max = 680.dp),
            shape = RoundedCornerShape(QuarkSpacing.SheetRadius),
            color = palette.card,
            tonalElevation = 4.dp
        ) {
            Column(Modifier.fillMaxWidth().padding(20.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = if (mode == FolderPickerMode.ADD_SOURCE) "选择夸克媒体目录" else "选择排除目录",
                            style = MaterialTheme.typography.titleLarge,
                            color = palette.ink,
                            modifier = Modifier.semantics { heading() }
                        )
                        Text(
                            text = "当前路径：${current.path}",
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.sub,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(QuarkIcons.Clear, contentDescription = "关闭", tint = palette.sub)
                    }
                }

                Spacer(Modifier.height(10.dp))

                LazyRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    itemsIndexed(crumbs, key = { idx, item -> "$idx:${item.fid}" }) { idx, crumb ->
                        val isLast = idx == crumbs.lastIndex
                        TextButton(
                            onClick = { if (!isLast) crumbs = crumbs.take(idx + 1) },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            enabled = !isLast
                        ) {
                            Text(
                                text = crumb.name,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = if (isLast) FontWeight.Bold else FontWeight.Medium,
                                color = if (isLast) palette.ink else palette.brand,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (!isLast) {
                            Text("/", color = palette.sub, style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }

                HorizontalDivider(color = palette.rule)

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .padding(vertical = 8.dp)
                ) {
                    when {
                        loading -> {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 2.5.dp)
                            }
                        }
                        errorMessage != null && folders.isEmpty() -> {
                            Column(
                                Modifier.fillMaxSize().padding(16.dp),
                                verticalArrangement = Arrangement.Center,
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Text(errorMessage.orEmpty(), color = palette.alert, style = MaterialTheme.typography.bodyMedium)
                                Spacer(Modifier.height(10.dp))
                                FilledTonalButton(onClick = { reloadNonce++ }) { Text("重试") }
                            }
                        }
                        folders.isEmpty() -> {
                            Box(Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.Center) {
                                Text(
                                    text = "此目录下没有子文件夹，可直接选择当前目录",
                                    color = palette.sub,
                                    style = MaterialTheme.typography.bodyMedium
                                )
                            }
                        }
                        else -> {
                            LazyColumn(
                                modifier = Modifier.fillMaxSize(),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                items(folders, key = { it.fid }) { folder ->
                                    val childPath = if (current.path == "/") "/${folder.name}" else "${current.path}/${folder.name}"
                                    val alreadySource = existingSources.any { it.rootFid == folder.fid }
                                    val alreadyExcluded = folder.fid in excludedFids
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(12.dp))
                                            .clickable(role = Role.Button) {
                                                crumbs = crumbs + PickerCrumb(folder.fid, folder.name, childPath)
                                            }
                                            .padding(horizontal = 10.dp, vertical = 12.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                                    ) {
                                        Icon(QuarkIcons.Folder, null, Modifier.size(22.dp), tint = palette.brand)
                                        Text(
                                            text = folder.name,
                                            modifier = Modifier.weight(1f),
                                            style = MaterialTheme.typography.bodyLarge,
                                            color = palette.ink,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        if (alreadySource) {
                                            PickerBadge("已添加", palette.tint, palette.brand)
                                        } else if (alreadyExcluded) {
                                            PickerBadge("已排除", palette.well, palette.sub)
                                        }
                                    }
                                }
                                if (hasMore) {
                                    item(key = "load_more") {
                                        Box(Modifier.fillMaxWidth().padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
                                            if (loadingMore) {
                                                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                                            } else {
                                                TextButton(onClick = ::loadMore) { Text("加载更多目录") }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                if (mode == FolderPickerMode.ADD_SOURCE) {
                    HorizontalDivider(color = palette.rule)
                    Spacer(Modifier.height(10.dp))

                    if (current.fid == "0" && conflict == null) {
                        Surface(
                            modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp),
                            shape = RoundedCornerShape(12.dp),
                            color = palette.well,
                            border = BorderStroke(1.dp, palette.rule)
                        ) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    "根目录扫描提醒",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = palette.ink
                                )
                                Text(
                                    "建议优先选择专门存放影视的文件夹。扫描根目录会遍历整个网盘，且仅发送影片名到 TMDB；你可一键改用「仅本地扫描」或添加排除目录。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.sub
                                )
                                if (onlineMetadataEnabled) {
                                    TextButton(
                                        onClick = { onlineMetadataEnabled = false },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                                    ) {
                                        Text("切换为仅本地扫描")
                                    }
                                }
                            }
                        }
                    }

                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("归类", style = MaterialTheme.typography.labelLarge, color = palette.sub)
                        ModeHintChip("自动识别", modeHint == SourceModeHint.AUTO) { modeHint = SourceModeHint.AUTO }
                        ModeHintChip("仅作剧集", modeHint == SourceModeHint.TV) { modeHint = SourceModeHint.TV }
                        ModeHintChip("仅作电影", modeHint == SourceModeHint.MOVIE) { modeHint = SourceModeHint.MOVIE }
                    }

                    Row(
                        Modifier.fillMaxWidth().padding(top = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("在线识别海报与资料", style = MaterialTheme.typography.bodyMedium, color = palette.ink)
                            Text(
                                if (onlineMetadataEnabled) "仅上传规范片名与年份至 TMDB" else "仅本地建库与播放，不请求 TMDB 与远端海报",
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.sub
                            )
                        }
                        Switch(
                            checked = onlineMetadataEnabled,
                            onCheckedChange = { onlineMetadataEnabled = it },
                            modifier = Modifier.semantics { contentDescription = "在线识别海报与资料" }
                        )
                    }
                }

                val blockNotice = conflict?.message ?: exclusionBlockedReason
                if (blockNotice != null) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = blockNotice,
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.alert
                    )
                }

                Spacer(Modifier.height(14.dp))
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(onClick = onDismiss) { Text("取消") }
                    Spacer(Modifier.width(8.dp))
                    Button(
                        enabled = blockNotice == null && !loading && errorMessage == null,
                        onClick = {
                            onConfirm(
                                FolderPickResult(
                                    folderFid = current.fid,
                                    displayName = current.name,
                                    pathText = current.path,
                                    ancestorFids = ancestorFids,
                                    modeHint = modeHint,
                                    onlineMetadataEnabled = onlineMetadataEnabled,
                                    matchedSourceKey = matchedSourceKey
                                )
                            )
                        }
                    ) {
                        Text(if (mode == FolderPickerMode.ADD_SOURCE) "添加「${current.name}」" else "排除「${current.name}」")
                    }
                }
            }
        }
    }
}

@Composable
private fun PickerBadge(text: String, bg: androidx.compose.ui.graphics.Color, fg: androidx.compose.ui.graphics.Color) {
    Box(
        Modifier
            .background(bg, RoundedCornerShape(8.dp))
            .padding(horizontal = 8.dp, vertical = 2.dp)
    ) {
        Text(text, style = MaterialTheme.typography.labelSmall, color = fg)
    }
}

@Composable
private fun ModeHintChip(label: String, selected: Boolean, onClick: () -> Unit) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(label, style = MaterialTheme.typography.labelMedium) }
    )
}
