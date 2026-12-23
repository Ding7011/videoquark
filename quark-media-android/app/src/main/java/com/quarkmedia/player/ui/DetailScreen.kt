package com.quarkmedia.player.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.media3.common.util.UnstableApi
import coil.compose.AsyncImage
import com.quarkmedia.player.data.tmdb.TmdbCastMember
import com.quarkmedia.player.data.tmdb.TmdbDetail
import com.quarkmedia.player.data.tmdb.TmdbNameParser
import com.quarkmedia.player.domain.Entry
import com.quarkmedia.player.domain.ResolvedSource
import com.quarkmedia.player.player.CoordinatorState
import com.quarkmedia.player.ui.player.VideoPlayerPanel
import com.quarkmedia.player.ui.theme.*

@UnstableApi
@Composable
fun DetailScreen(
    sessionModel: AppSessionViewModel,
    route: AppRoute.Detail,
    goBack: () -> Unit
) {
    val session by sessionModel.sessionScope.collectAsStateWithLifecycle()
    val sessionGen = session?.generation ?: return
    if (sessionGen != sessionModel.sessionScope.value?.generation || sessionModel.drive.value == null) return
    val mediaType = route.mediaType
    val model = viewModel<DetailViewModel>(
        viewModelStoreOwner = sessionModel.detailOwner,
        key = "detail_${sessionGen}_${mediaType}_${route.fid}"
    ) { DetailViewModel(sessionModel, route) }

    val fullscreen by model.fullscreen.collectAsStateWithLifecycle()
    val playback by model.playback.collectAsStateWithLifecycle()
    val page by model.source.collectAsStateWithLifecycle()
    val info by model.metadata.collectAsStateWithLifecycle()
    val warning by model.progressWarning.collectAsStateWithLifecycle()
    val back = { model.leave(goBack) }
    BackHandler(enabled = !fullscreen, onBack = back)

    val episode = (page.source as? ResolvedSource.Series)?.plan?.items?.getOrNull(playback.currentIndex)
    val heading = when {
        episode == null -> if (route is AppRoute.TvDetail) "剧集详情" else "电影详情"
        episode.episode != null && episode.displayLabel == "第${episode.episode}集" -> "第 ${episode.episode} 集"
        else -> episode.displayLabel
    }
    val title = info.title.orEmpty()
    // Give the panel a selection prompt while a movie awaits its first explicit choice.
    val panelState = if (page.source is ResolvedSource.MovieFolder && playback.items.isEmpty()) {
        playback.copy(items = page.items)
    } else playback

    val saved = rememberSaveableStateHolder()
    val insets = if (fullscreen) Modifier else Modifier
        .windowInsetsPadding(QuarkInsets.TopBar).windowInsetsPadding(QuarkInsets.BottomBar)
    Column(
        Modifier.fillMaxSize().background(QuarkTheme.palette.card).then(insets),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        if (!fullscreen) DetailTopBar(heading, playback.hasNextEpisode, back, model::selectNextEpisode)
        val limit = if (fullscreen) Modifier else Modifier.widthIn(max = 1260.dp)
        BoxWithConstraints(Modifier.weight(1f).then(limit).fillMaxWidth()) {
            val wide = !fullscreen && (maxWidth >= 840.dp || (maxWidth >= 600.dp && maxHeight < maxWidth))
            val padding = if (wide) 28.dp else QuarkSpacing.horizontalPadding(maxWidth)
            // Pin the video when space permits. Short windows can scroll past the quality bar.
            val short = !fullscreen && !wide && maxHeight < maxWidth * (9f / 16f) + 200.dp
            val panelScroll = rememberScrollState()
            val details: @Composable () -> Unit = {
                saved.SaveableStateProvider("details") {
                    val scroll = if (short) Modifier else Modifier.verticalScroll(rememberScrollState())
                    Column(Modifier.fillMaxWidth().then(scroll).padding(horizontal = padding).padding(bottom = 24.dp)) {
                        MediaHeader(route.fid, info, wide)
                        if (warning) DetailNotice("观看进度未能保存")
                        when (val source = page.source) {
                            is ResolvedSource.Series -> SeriesChoices(source, playback, model::selectItem)
                            is ResolvedSource.MovieFolder -> MovieChoices(source, playback.currentIndex, model::selectItem)
                            is ResolvedSource.SingleFile, null -> Unit
                        }
                        info.overview?.takeIf { it.isNotBlank() }?.let { Overview(it) }
                        if (info.cast.isNotEmpty()) CastRow(info.cast)
                    }
                }
            }
            Row(Modifier.fillMaxSize()) {
                val scroll = if (wide || short) Modifier.verticalScroll(panelScroll) else Modifier
                Column(Modifier.weight(if (wide) 1.48f else 1f).then(scroll)) {
                    // Keep the same AndroidView in the same composition slot in every layout.
                    VideoPlayerPanel(
                        title = if (episode == null) title else "$title · $heading",
                        playbackSession = sessionModel.playbackSession,
                        coordinatorState = panelState,
                        sourceError = page.issue,
                        fullscreen = fullscreen,
                        onFullscreenChange = model::setFullscreen,
                        onSelectQuality = model::selectQuality,
                        onManualRetry = model::manualRetry,
                        onRelogin = model::relogin,
                        onProgressTick = model::onProgressTick,
                        onPaused = model::onPaused,
                        onEnded = model::onEnded,
                        hasNextEpisode = playback.hasNextEpisode,
                        onNextEpisode = model::selectNextEpisode
                    )
                    if (!fullscreen && !wide) details()
                }
                if (wide) Box(Modifier.weight(1f)) { details() }
            }
        }
    }
}

@Composable
private fun DetailTopBar(title: String, hasNext: Boolean, back: () -> Unit, next: () -> Unit) {
    val palette = QuarkTheme.palette
    val touch = Modifier.size(QuarkSpacing.MinTouchTarget)
    Row(
        Modifier.widthIn(max = 1260.dp).fillMaxWidth().heightIn(min = 54.dp).padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(onClick = back, modifier = touch) { Icon(QuarkIcons.Back, "返回片库", tint = palette.ink) }
        Text(title, Modifier.weight(1f).semantics { heading() }, color = palette.ink,
            style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (hasNext) {
            IconButton(onClick = next, modifier = touch) { Icon(QuarkIcons.Next, "下一集", tint = palette.ink) }
        } else Spacer(touch)
    }
}

@Composable
private fun MediaHeader(fid: String, info: TmdbDetail, wide: Boolean) {
    val palette = QuarkTheme.palette
    val fallback = painterResource(FallbackPosters.forFid(fid))
    Row(
        Modifier.fillMaxWidth().padding(top = if (wide) 0.dp else 20.dp, bottom = 20.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        val posterShape = RoundedCornerShape(10.dp)
        val posterModel = remember(info.posterUrl) { TmdbNameParser.resolveImageUrl(info.posterUrl) }
        AsyncImage(
            model = posterModel, contentDescription = null, contentScale = ContentScale.Crop,
            modifier = Modifier.size(66.dp, 94.dp).clip(posterShape)
                .border(0.5.dp, palette.posterBorder, posterShape),
            placeholder = fallback, error = fallback, fallback = fallback
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(info.title.orEmpty(), Modifier.semantics { heading() },
                style = MaterialTheme.typography.headlineSmall, color = palette.ink)
            val rating = info.rating?.takeIf { it.isNotBlank() }
            val year = info.year?.takeIf { it.isNotBlank() }
            if (rating != null || year != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (rating != null) {
                        Icon(QuarkIcons.Star, "评分", Modifier.size(16.dp), tint = palette.gold)
                        Text(rating, Modifier.padding(start = 5.dp, end = 12.dp),
                            style = MaterialTheme.typography.labelLarge.tabular, color = palette.gold)
                    }
                    if (year != null) Text(year, style = MaterialTheme.typography.bodyMedium.tabular, color = palette.sub)
                }
            }
            if (info.genres.isNotEmpty()) {
                Text(info.genres.take(3).joinToString(" · "), color = palette.sub,
                    style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
private fun SectionHeader(title: String, action: @Composable () -> Unit = {}) {
    HorizontalDivider(color = QuarkTheme.palette.rule)
    Row(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 3.dp).heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f).semantics { heading() }, color = QuarkTheme.palette.ink,
            style = MaterialTheme.typography.titleLarge)
        action()
    }
}

private const val DEEP_FOLDERS = "仅播放当前目录的视频。请将子目录中的视频移到当前目录后重试。"

@Composable
private fun DetailNotice(message: String) {
    Text(message, Modifier.fillMaxWidth().padding(bottom = 10.dp).semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.bodyMedium, color = QuarkTheme.palette.sub)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SeriesChoices(source: ResolvedSource.Series, playback: CoordinatorState, select: (Int) -> Unit) {
    val plan = source.plan
    val episodes = plan.items
    var showAllSheet by rememberSaveable { mutableStateOf(false) }
    SectionHeader("选集") {
        if (episodes.size > 1) {
            TextButton(
                onClick = { showAllSheet = true },
                modifier = Modifier.heightIn(min = QuarkSpacing.MinTouchTarget)
            ) {
                Text("共 ${episodes.size} 集 · 全部 ›", style = MaterialTheme.typography.bodyMedium.tabular)
            }
        } else {
            Text("共 ${episodes.size} 集", color = QuarkTheme.palette.sub,
                style = MaterialTheme.typography.bodyMedium.tabular)
        }
    }
    if (playback.missingPreviousFile) DetailNotice("上次观看的文件已不存在，请重新选集")
    if (plan.fallbackToNaturalOrder) DetailNotice("无法可靠识别集数，已按文件名自然排序")
    if (source.hasDeepSubfolders) DetailNotice(DEEP_FOLDERS)
    if (episodes.isEmpty()) {
        DetailNotice("当前目录没有可播放的剧集")
        return
    }

    // Only shorten unambiguous labels from a single season. Keep the parser's disambiguated names.
    val numbersOnly = remember(plan) {
        !plan.fallbackToNaturalOrder && episodes.all {
            it.episode != null && it.season == episodes.first().season &&
                (it.displayLabel != it.shortName || it.displayLabel == "第${it.episode}集")
        }
    }
    val row = rememberLazyListState()
    val current = playback.currentIndex
    LaunchedEffect(row, current) {
        if (current in episodes.indices && row.layoutInfo.visibleItemsInfo.none { it.index == current }) {
            row.scrollToItem(current)
        }
    }
    // Horizontal strip avoids vertical nested-scroll fighting; full grid opens cleanly in a sheet.
    LazyRow(
        state = row,
        modifier = Modifier.fillMaxWidth().padding(bottom = 18.dp),
        horizontalArrangement = Arrangement.spacedBy(9.dp)
    ) {
        itemsIndexed(episodes, key = { _, episode -> episode.entry.fid }) { index, episode ->
            val label = if (numbersOnly) episode.episode.toString() else episode.displayLabel
            VideoChoice(
                label = label,
                description = episode.displayLabel,
                current = current == index,
                centered = true,
                modifier = Modifier.widthIn(min = if (numbersOnly) 58.dp else 112.dp, max = 210.dp)
            ) { select(index) }
        }
    }
    if (showAllSheet) {
        val sheetGrid = rememberLazyGridState(initialFirstVisibleItemIndex = current.coerceAtLeast(0))
        ModalBottomSheet(
            onDismissRequest = { showAllSheet = false },
            containerColor = QuarkTheme.palette.card
        ) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 24.dp)) {
                Row(Modifier.fillMaxWidth().padding(bottom = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("全部选集", Modifier.weight(1f).semantics { heading() },
                        style = MaterialTheme.typography.titleLarge, color = QuarkTheme.palette.ink)
                    Text("共 ${episodes.size} 集", color = QuarkTheme.palette.sub,
                        style = MaterialTheme.typography.bodyMedium.tabular)
                }
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(if (numbersOnly) 62.dp else 132.dp),
                    state = sheetGrid,
                    modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    itemsIndexed(episodes, key = { _, episode -> episode.entry.fid }) { index, episode ->
                        val label = if (numbersOnly) episode.episode.toString() else episode.displayLabel
                        VideoChoice(
                            label = label,
                            description = episode.displayLabel,
                            current = current == index,
                            centered = true,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            select(index)
                            showAllSheet = false
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MovieChoices(source: ResolvedSource.MovieFolder, selected: Int, select: (Int) -> Unit) {
    SectionHeader("正片版本")
    if (selected < 0) {
        when {
            source.lastFileMissing -> DetailNotice("上次观看的文件已不存在，请重新选择版本")
            source.ambiguous -> DetailNotice("存在多个版本，请手动选择")
        }
    }
    if (source.hasDeepSubfolders) DetailNotice(DEEP_FOLDERS)
    if (source.features.isEmpty()) DetailNotice("当前目录没有可识别的正片")
    VersionList(source.features, selected, select)
    if (source.extras.isNotEmpty()) {
        SectionHeader("预告与花絮")
        val offset = source.features.size
        VersionList(source.extras, selected - offset) { select(offset + it) }
    }
}

@Composable
private fun VersionList(entries: List<Entry>, selected: Int, select: (Int) -> Unit) {
    if (entries.isEmpty()) return
    // Non-scrolling column eliminates nested vertical scroll conflict on movie detail screens.
    Column(
        modifier = Modifier.fillMaxWidth().padding(bottom = 18.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        entries.forEachIndexed { index, entry ->
            VideoChoice(
                label = entry.name,
                description = entry.name,
                current = selected == index,
                centered = false,
                modifier = Modifier.fillMaxWidth()
            ) { select(index) }
        }
    }
}

@Composable
private fun VideoChoice(
    label: String, description: String, current: Boolean, centered: Boolean,
    modifier: Modifier = Modifier, onClick: () -> Unit
) {
    val palette = QuarkTheme.palette
    val color = if (current) palette.onBrand else palette.ink
    Row(
        modifier.heightIn(min = QuarkSpacing.MinTouchTarget).clip(RoundedCornerShape(12.dp))
            .background(if (current) palette.brand else palette.well)
            .selectable(selected = current, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = if (centered) 12.dp else 14.dp, vertical = 7.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp, if (centered) Alignment.CenterHorizontally else Alignment.Start),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (current) Icon(QuarkIcons.Sound, null, Modifier.size(16.dp), tint = color)
        Text(label, Modifier.clearAndSetSemantics { contentDescription = description },
            style = MaterialTheme.typography.labelLarge.tabular, color = color, maxLines = if (centered) 2 else 3,
            textAlign = if (centered) TextAlign.Center else TextAlign.Start, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun Overview(text: String) {
    val collapsible = text.length > 48
    var expanded by rememberSaveable { mutableStateOf(false) }
    val reducedMotion = rememberReducedMotion()
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = tween(if (reducedMotion) 0 else 200),
        label = "overviewChevron"
    )
    SectionHeader("剧情简介") {
        if (collapsible) {
            TextButton(
                onClick = { expanded = !expanded },
                modifier = Modifier.heightIn(min = 48.dp).semantics {
                    stateDescription = if (expanded) "已展开" else "已折叠"
                    if (expanded) collapse { expanded = false; true } else expand { expanded = true; true }
                }
            ) {
                Text(if (expanded) "收起" else "展开")
                Icon(QuarkIcons.Down, null, Modifier.padding(start = 4.dp).size(16.dp).rotate(chevronRotation))
            }
        }
    }
    Text(text, Modifier.padding(bottom = 18.dp), style = MaterialTheme.typography.bodyLarge,
        color = QuarkTheme.palette.sub, maxLines = if (collapsible && !expanded) 3 else Int.MAX_VALUE,
        overflow = TextOverflow.Ellipsis)
}

@Composable
private fun CastRow(cast: List<TmdbCastMember>) {
    val palette = QuarkTheme.palette
    SectionHeader("演员")
    LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        items(cast.take(20)) { actor ->
            Column(Modifier.width(82.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Box(Modifier.size(64.dp).clip(CircleShape).background(palette.tint), contentAlignment = Alignment.Center) {
                    val initial = actor.name.ifEmpty { "?" }.let { it.substring(0, it.offsetByCodePoints(0, 1)) }
                    Text(initial, Modifier.clearAndSetSemantics {}, color = palette.brand,
                        style = MaterialTheme.typography.titleLarge)
                    val profileModel = remember(actor.profileUrl) { TmdbNameParser.resolveImageUrl(actor.profileUrl) }
                    if (!profileModel.isNullOrBlank()) {
                        AsyncImage(model = profileModel, contentDescription = null,
                            modifier = Modifier.matchParentSize(), contentScale = ContentScale.Crop)
                    }
                }
                Text(actor.name, Modifier.padding(top = 8.dp), textAlign = TextAlign.Center, color = palette.ink,
                    style = MaterialTheme.typography.bodyMedium, maxLines = 3, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}
