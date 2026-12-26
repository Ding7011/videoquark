package com.quarkmedia.player.ui

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.media3.common.util.UnstableApi
import coil.compose.AsyncImage
import com.quarkmedia.player.data.local.LibraryItemEntity
import com.quarkmedia.player.data.local.MediaType
import com.quarkmedia.player.data.local.WatchProgressEntity
import com.quarkmedia.player.data.tmdb.TmdbNameParser
import com.quarkmedia.player.domain.Issue
import com.quarkmedia.player.ui.theme.*
import java.util.Locale

private const val RESUME_KEY = 0
private val posterShape = RoundedCornerShape(15.dp)
private val polite = Modifier.semantics { liveRegion = LiveRegionMode.Polite }

@OptIn(ExperimentalMaterial3Api::class)
@UnstableApi
@Composable
fun LibraryScreen(
    sessionModel: AppSessionViewModel,
    mediaType: String,
    openSettings: () -> Unit,
    openDetail: (AppRoute.Detail) -> Unit
) {
    val model = viewModel<LibraryViewModel>(
        key = "library_$mediaType",
        factory = remember(sessionModel, mediaType) {
            viewModelFactory { initializer { LibraryViewModel(sessionModel, mediaType) } }
        }
    )
    val session by sessionModel.sessionScope.collectAsStateWithLifecycle()
    val state by key(model) { model.uiState.collectAsStateWithLifecycle() }
    val keyword by key(model) { model.keyword.collectAsStateWithLifecycle() }
    LaunchedEffect(model) { model.onShown() }
    if (state.generation != session?.generation) return

    val label = if (mediaType == MediaType.TV) "剧集" else "电影"
    val grid = key(model, state.position) { rememberLibraryGrid(model, state) }
    val refresh: () -> Unit = {
        if (state.pendingNewCount > 0) grid.requestScrollToItem(0)
        model.refresh()
    }
    val clear = { model.changeKeyword("") }
    val palette = QuarkTheme.palette
    val reducedMotion = rememberReducedMotion()
    val scrolledAway by remember(grid) {
        derivedStateOf { grid.firstVisibleItemIndex > 0 || grid.firstVisibleItemScrollOffset > 0 }
    }
    val dividerAlpha by animateFloatAsState(
        targetValue = if (scrolledAway) 1f else 0f,
        animationSpec = tween(if (reducedMotion) 0 else 160),
        label = "headerDivider"
    )
    val fadeMs = if (reducedMotion) 0 else 180
    val inRail = LocalNavigationRailActive.current
    BoxWithConstraints(Modifier.fillMaxSize().background(palette.paper), contentAlignment = Alignment.TopCenter) {
        val contentWidth = maxWidth
        val gridSpec = AdaptiveLayout.libraryGridSpec(contentWidth)
        val wideContent = contentWidth >= 520.dp
        val padding = QuarkSpacing.horizontalPadding(contentWidth)
        val headerLimit = maxHeight * 0.65f
        Column(
            Modifier.widthIn(max = AdaptiveLayout.LibraryMaxContentWidth)
                .fillMaxSize()
                .padding(horizontal = padding)
        ) {
            // In a short split-screen window the controls can scroll without hiding the whole grid.
            Column(Modifier.heightIn(max = headerLimit).verticalScroll(rememberScrollState())) {
                LibraryHeader(
                    label = label,
                    state = state,
                    keyword = keyword,
                    changeKeyword = model::changeKeyword,
                    refresh = refresh,
                    openSettings = openSettings,
                    inRail = inRail,
                    contentWidth = contentWidth
                )
                if (state.guest) {
                    Text("临时游客会话，仅浏览目录首页，观看记录不会保存",
                        polite.padding(bottom = 10.dp), color = palette.sub, style = MaterialTheme.typography.bodyMedium)
                }
                if (state.hasCache && state.issue != null) {
                    when (state.issue) {
                        Issue.SESSION -> LibraryNotice("登录已失效，请重新扫码", "重新登录", sessionModel::logout)
                        Issue.MISSING -> LibraryNotice("未找到「${state.folderName}」", "设置", openSettings)
                        else -> LibraryNotice("暂时无法刷新，正在显示缓存", "重试", refresh)
                    }
                }
            }
            HorizontalDivider(
                modifier = Modifier.alpha(dividerAlpha),
                thickness = 0.5.dp,
                color = palette.rule
            )
            PullToRefreshBox(
                isRefreshing = state.syncing && state.hasCache,
                onRefresh = refresh,
                modifier = Modifier.weight(1f).fillMaxWidth()
            ) {
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(minSize = gridSpec.minCellWidth),
                    state = grid,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(top = 8.dp, bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(gridSpec.verticalSpacing),
                    horizontalArrangement = Arrangement.spacedBy(gridSpec.horizontalSpacing)
                ) {
                    val recent = state.recent
                    val progress = state.progress
                    if (keyword.isBlank() && recent != null && progress != null) {
                        val allowRemote = recent.sourceKey !in state.localOnlySourceKeys
                        item(key = RESUME_KEY, span = { GridItemSpan(maxLineSpan) }) {
                            ContinueWatching(recent, progress, wide = wideContent, allowRemotePoster = allowRemote) {
                                openDetail(recent.detail(progress.fileFid))
                            }
                        }
                    }
                    when {
                        state.items.isNotEmpty() -> {
                            item(span = { GridItemSpan(maxLineSpan) }) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(if (keyword.isBlank()) "全部$label" else "搜索结果",
                                        Modifier.weight(1f).semantics { heading() },
                                        style = MaterialTheme.typography.titleLarge, color = palette.ink)
                                    Text("${state.items.size} 部", color = palette.sub,
                                        style = MaterialTheme.typography.bodyMedium.tabular)
                                }
                            }
                            items(state.items, key = { it.workId }) { item ->
                                LibraryCard(item, allowRemotePoster = item.sourceKey !in state.localOnlySourceKeys) {
                                    openDetail(item.detail())
                                }
                            }
                        }
                        state.searching || (state.loading && !state.hasCache) ->
                            items(gridSpec.skeletonCount) { index -> SkeletonPoster(index == 0, reducedMotion) }
                        else -> item(span = { GridItemSpan(maxLineSpan) }) {
                            LibraryEmpty(state, label, keyword.isNotBlank(), refresh, clear,
                                openSettings, sessionModel::logout)
                        }
                    }
                }
                // Overlay the notice so its arrival cannot move the user's current row.
                androidx.compose.animation.AnimatedVisibility(
                    visible = state.pendingNewCount > 0,
                    enter = fadeIn(tween(fadeMs)),
                    exit = fadeOut(tween(fadeMs)),
                    modifier = Modifier.align(Alignment.TopCenter).padding(top = 8.dp, start = 4.dp, end = 4.dp)
                ) {
                    Surface(
                        shape = RoundedCornerShape(QuarkSpacing.CardRadius),
                        color = palette.tint,
                        shadowElevation = 3.dp,
                        border = androidx.compose.foundation.BorderStroke(1.dp, palette.brand.copy(alpha = 0.22f))
                    ) {
                        LibraryNotice("发现 ${state.pendingNewCount} 部新$label", "刷新展示") {
                            grid.requestScrollToItem(0)
                            model.applyPending()
                        }
                    }
                }
            }
        }
    }
}

@UnstableApi
@Composable
private fun rememberLibraryGrid(model: LibraryViewModel, state: LibraryUiState): LazyGridState {
    val position = state.position
    // Detail and tab navigation remove this composition. A new resume card may shift indices.
    val initialIndex = remember(position) {
        val card = position.firstWorkId?.let { id -> state.items.indexOfFirst { it.workId == id } } ?: -1
        if (card < 0) position.index else card + if (state.recent == null) 1 else 2
    }
    val grid = rememberLazyGridState(initialIndex, position.offset)
    val resumeWorkId by rememberUpdatedState(state.recent?.workId)
    DisposableEffect(grid) {
        onDispose {
            position.index = grid.firstVisibleItemIndex
            position.offset = grid.firstVisibleItemScrollOffset
            position.firstWorkId = grid.layoutInfo.visibleItemsInfo.firstOrNull { it.index == position.index }?.key as? String
        }
    }
    LaunchedEffect(grid) {
        snapshotFlow {
            val away = grid.firstVisibleItemIndex > 0 || grid.firstVisibleItemScrollOffset > 0
            val visible = grid.layoutInfo.visibleItemsInfo.mapNotNull {
                if (it.key == RESUME_KEY) resumeWorkId else it.key as? String
            }
            away to visible
        }.collect { (away, ids) ->
            if (model.uiState.value.position === position) {
                model.onScrollChanged(away)
                model.updateVisibleWorkIds(ids)
            }
        }
    }
    return grid
}

@Composable
private fun LibraryHeader(
    label: String,
    state: LibraryUiState,
    keyword: String,
    changeKeyword: (String) -> Unit,
    refresh: () -> Unit,
    openSettings: () -> Unit,
    inRail: Boolean,
    contentWidth: Dp
) {
    val palette = QuarkTheme.palette
    val touch = Modifier.size(QuarkSpacing.MinTouchTarget)
    val singleRow = inRail && contentWidth >= 500.dp && LocalDensity.current.fontScale <= 1.5f
    if (singleRow) {
        val searchWidth = (contentWidth * 0.34f).coerceIn(240.dp, 360.dp)
        Row(
            Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    label,
                    Modifier.semantics { heading() },
                    fontSize = 32.sp,
                    lineHeight = 40.sp,
                    fontWeight = FontWeight.ExtraBold,
                    color = palette.ink,
                    maxLines = 1
                )
                KinoBrandMark(Modifier.padding(start = 10.dp).size(22.dp, 20.dp))
            }
            Spacer(Modifier.weight(1f))
            LibrarySearchField(
                label = label,
                keyword = keyword,
                changeKeyword = changeKeyword,
                pill = true,
                modifier = Modifier.width(searchWidth)
            )
            LibraryRefreshButton(state, refresh)
        }
    } else {
        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                Text(label, Modifier.semantics { heading() }, fontSize = 32.sp, lineHeight = 40.sp,
                    fontWeight = FontWeight.ExtraBold, color = palette.ink)
                KinoBrandMark(Modifier.padding(start = 10.dp).size(22.dp, 20.dp))
            }
            LibraryRefreshButton(state, refresh)
            if (!inRail) {
                IconButton(onClick = openSettings, modifier = touch) {
                    Icon(QuarkIcons.Gear, "设置", tint = palette.ink)
                }
            }
        }
        LibrarySearchField(
            label = label,
            keyword = keyword,
            changeKeyword = changeKeyword,
            pill = false,
            modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)
        )
    }
}

@Composable
private fun LibraryRefreshButton(state: LibraryUiState, refresh: () -> Unit) {
    val palette = QuarkTheme.palette
    IconButton(
        onClick = refresh,
        enabled = !state.loading && state.issue != Issue.SESSION,
        modifier = Modifier.size(QuarkSpacing.MinTouchTarget).semantics { contentDescription = "刷新片库" }
    ) {
        if (state.loading) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
        else Icon(QuarkIcons.Refresh, null, tint = palette.ink)
    }
}

@Composable
private fun LibrarySearchField(
    label: String,
    keyword: String,
    changeKeyword: (String) -> Unit,
    pill: Boolean,
    modifier: Modifier = Modifier
) {
    val palette = QuarkTheme.palette
    val focus = LocalFocusManager.current
    val shape = if (pill) RoundedCornerShape(24.dp) else RoundedCornerShape(16.dp)
    Row(
        modifier.background(palette.well, shape).padding(start = 15.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(QuarkIcons.Search, null, Modifier.size(21.dp), tint = palette.sub)
        val hint = "搜索$label"
        BasicTextField(
            value = keyword,
            onValueChange = changeKeyword,
            modifier = Modifier.weight(1f).padding(horizontal = 10.dp).heightIn(min = 48.dp)
                .semantics { contentDescription = hint },
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = palette.ink),
            singleLine = true,
            cursorBrush = SolidColor(palette.brand),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
            decorationBox = { field ->
                Box(contentAlignment = Alignment.CenterStart) {
                    if (keyword.isEmpty()) Text(hint, color = palette.sub, style = MaterialTheme.typography.bodyLarge)
                    field()
                }
            }
        )
        if (keyword.isNotEmpty()) {
            IconButton(onClick = { changeKeyword("") }, modifier = Modifier.size(QuarkSpacing.MinTouchTarget)) {
                Icon(QuarkIcons.Clear, "清空搜索", Modifier.size(20.dp), tint = palette.sub)
            }
        }
    }
}

@Composable
private fun LibraryNotice(text: String, action: String, onClick: () -> Unit) {
    Row(polite.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = QuarkTheme.palette.sub)
        TextButton(onClick = onClick) { Text(action) }
    }
}

internal fun LibraryItemEntity.detail(resumeFid: String? = null): AppRoute.Detail = if (mediaType == MediaType.TV) {
    AppRoute.TvDetail(fid, title, rawName, folder, dirFid, tmdbId, seasonNumber, posterUrl,
        if (accountId.isBlank()) "" else workId, resumeFid)
} else {
    AppRoute.MovieDetail(fid, title, rawName, folder, dirFid, tmdbId, posterUrl,
        if (accountId.isBlank()) "" else workId, resumeFid)
}

@Composable
private fun Poster(item: LibraryItemEntity, modifier: Modifier, allowRemotePoster: Boolean = true) {
    val fallback = painterResource(FallbackPosters.forFid(item.workId))
    val imageModel = remember(item.posterUrl, allowRemotePoster) {
        if (allowRemotePoster) TmdbNameParser.resolveImageUrl(item.posterUrl) else null
    }
    AsyncImage(
        model = imageModel,
        contentDescription = null,
        modifier = modifier.aspectRatio(2f / 3f).clip(posterShape)
            .border(0.5.dp, QuarkTheme.palette.posterBorder, posterShape),
        contentScale = ContentScale.Crop,
        placeholder = fallback,
        error = fallback,
        fallback = fallback
    )
}

@Composable
private fun ContinueWatching(
    item: LibraryItemEntity,
    progress: WatchProgressEntity,
    wide: Boolean,
    allowRemotePoster: Boolean = true,
    open: () -> Unit
) {
    val palette = QuarkTheme.palette
    Column(verticalArrangement = Arrangement.spacedBy(11.dp)) {
        Text("继续观看", Modifier.semantics { heading() },
            style = MaterialTheme.typography.titleLarge, color = palette.ink)
        Row(
            Modifier.widthIn(max = if (wide) 640.dp else 520.dp).fillMaxWidth().clip(RoundedCornerShape(18.dp))
                .background(palette.card)
                .border(0.5.dp, palette.rule, RoundedCornerShape(18.dp))
                .clickable(role = Role.Button, onClickLabel = "继续观看", onClick = open)
                .padding(if (wide) 14.dp else 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (wide) 16.dp else 14.dp)
        ) {
            Poster(item, Modifier.width(if (wide) 68.dp else 54.dp), allowRemotePoster = allowRemotePoster)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                LibraryTitle(item)
                val duration = progress.durationMs
                val elapsed = formatPosition(progress.positionMs)
                val summary = if (duration > 0) {
                    val remainingMinutes = ((duration - progress.positionMs).coerceAtLeast(0L) / 60_000L)
                    if (remainingMinutes > 0) "已看 $elapsed · 剩 $remainingMinutes 分钟"
                    else "已看 $elapsed / ${formatPosition(duration)}"
                } else "已看 $elapsed"
                Text(summary, style = MaterialTheme.typography.bodyMedium.tabular, color = palette.sub)
                if (duration > 0) {
                    LinearProgressIndicator(
                        progress = { (progress.positionMs.toFloat() / duration).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(3.dp)),
                        color = palette.brand, trackColor = palette.well, strokeCap = StrokeCap.Round
                    )
                }
            }
            if (wide) {
                Row(
                    Modifier.background(palette.brand, RoundedCornerShape(22.dp))
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(QuarkIcons.Play, null, Modifier.size(16.dp), tint = palette.onBrand)
                    Text("继续播放", color = palette.onBrand, style = MaterialTheme.typography.labelLarge)
                }
            } else {
                Box(Modifier.size(40.dp).background(palette.brand, CircleShape), contentAlignment = Alignment.Center) {
                    Icon(QuarkIcons.Play, null, Modifier.size(19.dp), tint = palette.onBrand)
                }
            }
        }
    }
}

private fun formatPosition(ms: Long): String {
    val seconds = ms.coerceAtLeast(0) / 1000
    val time = String.format(Locale.ROOT, "%02d:%02d", seconds / 60 % 60, seconds % 60)
    return if (seconds < 3600) time else String.format(Locale.ROOT, "%02d:%s", seconds / 3600, time)
}

@Composable
private fun LibraryTitle(item: LibraryItemEntity) {
    Text(item.title.ifBlank { item.rawName }, color = QuarkTheme.palette.ink,
        style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
}

private val chineseSeason = Regex("""第\s*[零一二三四五六七八九十两0-9]+\s*季""")
private val numberedSeason = Regex("""(?i)(?<![a-z])s(?:eason)?[ ._-]*(\d{1,3})(?!\d)""")

private fun LibraryItemEntity.subtitle(): String {
    val season = if (mediaType == MediaType.TV) {
        seasonNumber.takeIf { it > 1 }
            ?: chineseSeason.find(rawName)?.let { TmdbNameParser.parseLibraryTitle(it.value).seasonNumber }
            ?: numberedSeason.find(rawName)?.groupValues?.get(1)?.toIntOrNull()
    } else null
    return listOfNotNull(season?.takeIf { it > 0 }?.let { "第 $it 季" }, year?.takeIf { it.isNotBlank() })
        .joinToString("  ·  ")
}

@Composable
private fun LibraryCard(item: LibraryItemEntity, allowRemotePoster: Boolean = true, open: () -> Unit) {
    Column(Modifier.fillMaxWidth().clickable(role = Role.Button, onClickLabel = "查看详情", onClick = open)) {
        Box {
            Poster(item, Modifier.fillMaxWidth(), allowRemotePoster = allowRemotePoster)
            val tv = item.mediaType == MediaType.TV
            val badge = if (tv) item.actualEpisodeCount?.takeIf { it > 0 }?.let { "$it 集" }
                else item.rating?.takeIf { it.isNotBlank() }
            if (badge != null) {
                Row(
                    Modifier.align(Alignment.BottomEnd).padding(9.dp)
                        .background(Color(0xDB0C1124), RoundedCornerShape(7.dp))
                        .padding(horizontal = 7.dp, vertical = 3.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (!tv) Icon(QuarkIcons.Star, "评分", Modifier.size(12.dp), tint = Color(0xFFFFDE97))
                    Text(badge, color = Color.White, style = MaterialTheme.typography.labelMedium.tabular)
                }
            }
        }
        Spacer(Modifier.height(9.dp))
        LibraryTitle(item)
        val subtitle = remember(item.rawName, item.seasonNumber, item.year, item.mediaType) { item.subtitle() }
        if (subtitle.isNotEmpty()) {
            Text(subtitle, Modifier.padding(top = 2.dp), style = MaterialTheme.typography.bodyMedium.tabular,
                color = QuarkTheme.palette.sub)
        }
    }
}

@Composable
private fun SkeletonPoster(announce: Boolean, reducedMotion: Boolean) {
    val pulse = if (reducedMotion) 0.72f else {
        val transition = rememberInfiniteTransition(label = "skeleton")
        transition.animateFloat(
            initialValue = 0.45f,
            targetValue = 0.85f,
            animationSpec = infiniteRepeatable(tween(900), RepeatMode.Reverse),
            label = "skeletonAlpha"
        ).value
    }
    val color = QuarkTheme.palette.rule.copy(alpha = pulse)
    Column(if (announce) polite.semantics { contentDescription = "正在读取片库" } else Modifier) {
        Box(Modifier.fillMaxWidth().aspectRatio(2f / 3f).background(color, posterShape))
        Spacer(Modifier.height(10.dp))
        Box(Modifier.fillMaxWidth(0.7f).height(14.dp).background(color, RoundedCornerShape(6.dp)))
    }
}

@Composable
private fun LibraryEmpty(
    state: LibraryUiState, label: String, searching: Boolean, refresh: () -> Unit,
    clear: () -> Unit, openSettings: () -> Unit, login: () -> Unit
) {
    val folder = state.folderName
    when {
        !state.hasCache && state.issue == Issue.SESSION -> EmptyMessage(QuarkIcons.User,
            "登录已失效", "请重新扫码登录后查看片库。", "重新登录", login)
        !state.hasCache && state.issue == Issue.MISSING -> {
            if (state.guest) EmptyMessage(QuarkIcons.Folder, "找不到「$folder」",
                "请确认网盘根目录中有这个文件夹。", "重新加载", refresh)
            else EmptyMessage(QuarkIcons.Folder, "找不到「$folder」",
                "请确认网盘根目录中有这个文件夹，或在设置里修改目录名。", "修改目录", openSettings)
        }
        !state.hasCache && state.issue != null -> EmptyMessage(QuarkIcons.Error, "片库加载失败",
            "请检查网络连接。如果仍无法读取，请在设置里重新登录。", "重新加载", refresh)
        searching -> EmptyMessage(QuarkIcons.Search, "没有匹配的$label",
            if (state.guest) "当前只搜索了已载入的影片。" else "换个关键词，或试试片名中的几个字。", "清空搜索", clear)
        else -> EmptyMessage(QuarkIcons.Folder, "还没有$label",
            "把${label}放入网盘的「$folder」目录，再刷新片库。", "刷新片库", refresh)
    }
}

@Composable
private fun EmptyMessage(icon: ImageVector, title: String, note: String, action: String, onClick: () -> Unit) {
    val palette = QuarkTheme.palette
    Box(polite.fillMaxWidth().padding(horizontal = 16.dp, vertical = 32.dp), contentAlignment = Alignment.Center) {
        Column(Modifier.widthIn(max = 380.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Box(Modifier.size(76.dp).background(palette.tint, CircleShape), contentAlignment = Alignment.Center) {
                Icon(icon, null, Modifier.size(38.dp), tint = palette.brand)
            }
            Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge,
                textAlign = TextAlign.Center, color = palette.ink)
            Text(note, style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center, color = palette.sub)
            FilledTonalButton(onClick = onClick, modifier = Modifier.heightIn(min = QuarkSpacing.MinTouchTarget),
                colors = ButtonDefaults.filledTonalButtonColors(containerColor = palette.tint, contentColor = palette.brand)) {
                Text(action)
            }
        }
    }
}
