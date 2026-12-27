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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.media3.common.util.UnstableApi
import coil.compose.AsyncImage
import com.quarkmedia.player.data.local.MediaType
import com.quarkmedia.player.data.tmdb.TmdbCastMember
import com.quarkmedia.player.data.tmdb.TmdbDetail
import com.quarkmedia.player.data.tmdb.TmdbNameParser
import com.quarkmedia.player.domain.Entry
import com.quarkmedia.player.domain.EpisodeItem
import com.quarkmedia.player.domain.ResolvedSource
import com.quarkmedia.player.player.CoordinatorState
import com.quarkmedia.player.ui.player.PlayerPickerItem
import com.quarkmedia.player.ui.player.VideoPlayerPanel
import com.quarkmedia.player.ui.player.SeasonChoices
import com.quarkmedia.player.ui.theme.*

@UnstableApi
@Composable
fun DetailScreen(
    sessionModel: AppSessionViewModel,
    route: AppRoute.Detail,
    goBack: () -> Unit
) {
    val snapshot by sessionModel.activeSessionState.collectAsStateWithLifecycle()
    val session = snapshot.scope
    val sessionGen = session?.generation ?: return
    if (snapshot.verifiedDrive == null) {
        BackHandler(onBack = goBack)
        CenteredPage {
            SessionNotice(sessionModel, snapshot) {
                goBack()
                sessionModel.requestReauth()
            }
            TextButton(onClick = goBack) { Text("返回片库") }
        }
        return
    }
    val mediaType = route.mediaType
    val model = viewModel<DetailViewModel>(
        viewModelStoreOwner = sessionModel.detailOwner,
        key = "detail_${sessionGen}_${mediaType}_${route.workId.ifBlank { route.fid }}"
    ) { DetailViewModel(sessionModel, route, snapshot) }

    val fullscreen by model.fullscreen.collectAsStateWithLifecycle()
    val current by model.playback.collectAsStateWithLifecycle()
    val page by model.source.collectAsStateWithLifecycle()
    val seasons by model.seasons.collectAsStateWithLifecycle()
    val seasonIndex by model.activeSeasonIndex.collectAsStateWithLifecycle()
    val activeWork by model.activeWorkState.collectAsStateWithLifecycle()
    val collections by model.collections.collectAsStateWithLifecycle()
    val nextSeason by model.nextSeasonPrompt.collectAsStateWithLifecycle()
    var assignCollectionOpen by remember(route.workId) { mutableStateOf(false) }
    val labels = remember(seasons) { seasons.map { listOfNotNull(it.label, it.subLabel).joinToString(" · ") } }
    val selectSeason: (Int) -> Unit = { index ->
        seasons.getOrNull(index)?.let { model.selectSeason(it.work.workId) }
    }
    val saveAnchor = LocalDetailAnchor.current
    val anchor by model.restoreAnchor.collectAsStateWithLifecycle()
    LaunchedEffect(anchor) { anchor?.let(saveAnchor) }
    val headerFid = activeWork?.fid ?: route.fid
    val playingExtra = page.source is ResolvedSource.Series && !current.allowAutoNext && current.items.isNotEmpty()
    val playback = if (playingExtra) current.copy(currentIndex = -1) else current
    val info by model.metadata.collectAsStateWithLifecycle()
    val warning by model.progressWarning.collectAsStateWithLifecycle()
    val back = { model.leave(goBack) }
    BackHandler(enabled = !fullscreen, onBack = back)

    val episode = (page.source as? ResolvedSource.Series)?.plan?.items?.getOrNull(playback.currentIndex)
    val heading = when {
        playingExtra -> "预告与花絮"
        episode == null -> if (route is AppRoute.TvDetail) "剧集详情" else "电影详情"
        episode.episode != null && episode.displayLabel == "第${episode.episode}集" -> "第 ${episode.episode} 集"
        else -> episode.displayLabel
    }
    val title = activeWork?.title?.takeIf { it.isNotBlank() } ?: info.title.orEmpty()
    // Give the panel a selection prompt while a movie awaits its first explicit choice.
    val panelState = if (page.source is ResolvedSource.MovieFolder && playback.items.isEmpty()) {
        playback.copy(items = page.items)
    } else playback

    val hasMultipleItems = remember(page.source, route) {
        when (val source = page.source) {
            is ResolvedSource.Series -> true
            is ResolvedSource.MovieFolder ->
                source.extras.isNotEmpty() || source.features.size > 1 || source.ambiguous || source.lastFileMissing
            is ResolvedSource.SingleFile -> false
            null -> route is AppRoute.TvDetail && route.folder
        }
    }
    val pickerItems = remember(page.source) {
        when (val source = page.source) {
            is ResolvedSource.Series -> source.plan.items.mapIndexed { index, ep ->
                PlayerPickerItem(
                    id = ep.entry.fid,
                    shortLabel = (ep.episode ?: (index + 1)).toString(),
                    fullLabel = ep.displayLabel,
                    fileName = ep.entry.name
                )
            }
            is ResolvedSource.MovieFolder -> (source.features + source.extras).mapIndexed { index, entry ->
                PlayerPickerItem(
                    id = entry.fid,
                    shortLabel = entry.name,
                    fullLabel = entry.name,
                    fileName = entry.name,
                    section = if (index < source.features.size) "正片版本" else "预告与花絮"
                )
            }
            is ResolvedSource.SingleFile, null -> emptyList()
        }
    }
    val pickerTitle = if (page.source is ResolvedSource.MovieFolder) "版本" else "选集"
    val pickerCompactGrid = page.source is ResolvedSource.Series || (page.source == null && mediaType == MediaType.TV)

    val saved = rememberSaveableStateHolder()
    val insets = if (fullscreen) Modifier else Modifier
        .windowInsetsPadding(QuarkInsets.TopBar).windowInsetsPadding(QuarkInsets.BottomBar)
    Column(
        Modifier.fillMaxSize().background(QuarkTheme.palette.card).then(insets),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val mode = AdaptiveLayout.detailLayoutMode(maxWidth, maxHeight, hasMultipleItems || seasons.size > 1)
            val topBarMaxWidth = when (mode) {
                DetailLayoutMode.TabletCenteredSingle -> AdaptiveLayout.DetailCenteredMaxWidth
                DetailLayoutMode.TabletSplitSidebar -> AdaptiveLayout.LibraryMaxContentWidth
                else -> 1260.dp
            }
            val bodyMaxHeight = if (fullscreen) maxHeight else (maxHeight - 54.dp).coerceAtLeast(240.dp)
            val contentWidth = if (fullscreen) maxWidth else minOf(maxWidth, topBarMaxWidth)
            val padding = QuarkSpacing.horizontalPadding(contentWidth)
            val maxPlayerHeight = if (fullscreen) null else AdaptiveLayout.detailMaxPlayerHeight(mode, bodyMaxHeight)
            val playerCornerRadius = when {
                fullscreen -> 0.dp
                mode == DetailLayoutMode.TabletSplitSidebar || mode == DetailLayoutMode.TabletCenteredSingle -> 12.dp
                else -> 0.dp
            }
            val splitSidebar = !fullscreen && mode == DetailLayoutMode.TabletSplitSidebar
            val centeredSingle = !fullscreen && mode == DetailLayoutMode.TabletCenteredSingle
            val portraitTablet = !fullscreen && mode == DetailLayoutMode.TabletPortrait
            val shortStacked = !fullscreen && (
                (mode == DetailLayoutMode.CompactStacked && bodyMaxHeight < contentWidth * (9f / 16f) + 200.dp) ||
                    (mode == DetailLayoutMode.TabletPortrait && bodyMaxHeight < 520.dp)
                )
            val sidebarWidth = AdaptiveLayout.detailSidebarWidth(contentWidth)
            val mainScroll = rememberScrollState()
            val detailsScroll = rememberScrollState()

            Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                if (!fullscreen) {
                    val versions = episode?.versions.orEmpty()
                    val hasSeriesFiles = versions.size > 1 || page.seriesExtras.isNotEmpty()
                    val hasWorkCorrection = session?.persistent == true && route.workId.isNotBlank()
                    DetailTopBar(
                        title = heading,
                        hasNext = playback.hasNextEpisode,
                        hasActions = hasSeriesFiles || hasWorkCorrection,
                        maxWidth = topBarMaxWidth,
                        back = back,
                        next = model::selectNextEpisode
                    ) {
                        if (hasSeriesFiles) {
                            SeriesFilesMenu(
                                versions, page.seriesExtras, current.items.getOrNull(current.currentIndex),
                                model::selectVersion, model::selectExtra
                            )
                        }
                        if (hasWorkCorrection) {
                            WorkCorrectionMenu(
                                mediaType = mediaType,
                                onMoveToOpposite = { targetType ->
                                    model.pinWorkMediaType(targetType) { ok -> if (ok) back() }
                                },
                                onGroupChange = when {
                                    activeWork?.groupHidden == true && mediaType == MediaType.TV ->
                                        "恢复多季合并" to { model.setWorkGroupHidden(false) }
                                    seasons.size > 1 -> "移出此系列（单独展示）" to { model.setWorkGroupHidden(true) }
                                    mediaType == MediaType.MOVIE && activeWork != null ->
                                        "管理合集归属" to { assignCollectionOpen = true }
                                    else -> null
                                },
                                onReidentify = { model.reidentifyWork() }
                            )
                        }
                    }
                }
                val rowLimit = if (fullscreen) Modifier else Modifier.widthIn(max = topBarMaxWidth)
                Row(Modifier.weight(1f).then(rowLimit).fillMaxWidth()) {
                    val leftColumnScroll = when {
                        fullscreen -> Modifier
                        splitSidebar || centeredSingle || shortStacked -> Modifier.verticalScroll(mainScroll)
                        else -> Modifier
                    }
                    val leftColumnPadding = when {
                        fullscreen -> Modifier
                        splitSidebar -> Modifier.padding(start = 24.dp, end = 20.dp, top = 6.dp, bottom = 24.dp)
                        centeredSingle -> Modifier.padding(horizontal = 24.dp, vertical = 6.dp)
                        else -> Modifier
                    }
                    Column(Modifier.weight(1f).fillMaxHeight().then(leftColumnScroll).then(leftColumnPadding)) {
                        // Keep the same AndroidView in the exact same composition slot in every layout & fullscreen state.
                        VideoPlayerPanel(
                            title = if (episode == null) title else "$title · $heading",
                            playbackSession = sessionModel.playbackSession,
                            coordinatorState = if (playingExtra) current else panelState,
                            sourceError = page.issue,
                            fullscreen = fullscreen,
                            onFullscreenChange = model::setFullscreen,
                            onSelectQuality = model::selectQuality,
                            onManualRetry = model::manualRetry,
                            onRelogin = { model.relogin(goBack) },
                            onProgressTick = model::onProgressTick,
                            onPaused = model::onPaused,
                            onEnded = model::onEnded,
                            hasNextEpisode = playback.hasNextEpisode,
                            onNextEpisode = model::selectNextEpisode,
                            maxPlayerHeight = maxPlayerHeight,
                            playerCornerRadius = playerCornerRadius,
                            seasonLabels = labels,
                            activeSeasonIndex = seasonIndex,
                            onSelectSeason = selectSeason,
                            pickerTitle = pickerTitle,
                            pickerItems = pickerItems,
                            pickerCurrentIndex = playback.currentIndex,
                            pickerCompactGrid = pickerCompactGrid,
                            pickerLoading = page.source == null && page.issue == null,
                            pickerError = page.issue,
                            onRetryPicker = model::manualRetry,
                            pickerSeasonKey = activeWork?.workId ?: route.workId.ifBlank { route.fid },
                            pickerPlayingExtra = playingExtra,
                            onSelectPickerItem = if (pickerItems.size > 1 || playingExtra || seasons.size > 1) model::selectItem else null
                        )
                        if (!fullscreen) {
                            nextSeason?.let { next ->
                                val palette = QuarkTheme.palette
                                Surface(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(
                                            horizontal = if (splitSidebar || centeredSingle) 0.dp else padding,
                                            vertical = 10.dp
                                        ),
                                    shape = RoundedCornerShape(12.dp),
                                    color = palette.tint,
                                    border = androidx.compose.foundation.BorderStroke(1.dp, palette.brand.copy(alpha = 0.22f))
                                ) {
                                    Row(
                                        Modifier.fillMaxWidth().padding(start = 14.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            "本季已播完 · 继续看 ${next.label}",
                                            Modifier.weight(1f),
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = palette.ink,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        TextButton(onClick = { model.selectSeason(next.work.workId) }) {
                                            Text("切换", color = palette.brand)
                                        }
                                        TextButton(onClick = model::dismissNextSeason) {
                                            Text("关闭", color = palette.sub)
                                        }
                                    }
                                }
                            }
                            when {
                                splitSidebar -> {
                                    saved.SaveableStateProvider("details") {
                                        Column(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
                                            MediaHeader(headerFid, info, topPadding = 16.dp)
                                            if (warning) DetailNotice("观看进度未能保存")
                                            info.overview?.takeIf { it.isNotBlank() }?.let { Overview(it) }
                                            if (info.cast.isNotEmpty()) CastRow(info.cast)
                                        }
                                    }
                                }
                                centeredSingle -> {
                                    saved.SaveableStateProvider("details") {
                                        CenteredSingleDetails(headerFid, info, warning)
                                    }
                                }
                                else -> {
                                    saved.SaveableStateProvider("details") {
                                        val scrollMod = if (shortStacked) Modifier else Modifier.verticalScroll(detailsScroll)
                                        Column(
                                            Modifier.fillMaxWidth()
                                                .then(scrollMod)
                                                .padding(horizontal = padding)
                                                .padding(bottom = 24.dp)
                                        ) {
                                            MediaHeader(headerFid, info, topPadding = 20.dp)
                                            if (warning) DetailNotice("观看进度未能保存")
                                            SeasonChoices(labels, seasonIndex, selectSeason)
                                            when (val source = page.source) {
                                                is ResolvedSource.Series -> {
                                                    if (portraitTablet) {
                                                        TabletPortraitSeriesChoices(
                                                            source = source,
                                                            playback = playback,
                                                            availableWidth = (contentWidth - padding * 2).coerceAtLeast(320.dp),
                                                            select = model::selectItem
                                                        )
                                                    } else {
                                                        CompactSeriesChoices(source, playback, model::selectItem)
                                                    }
                                                }
                                                is ResolvedSource.MovieFolder ->
                                                    MovieChoices(source, playback.currentIndex, model::selectItem)
                                                is ResolvedSource.SingleFile, null -> Unit
                                            }
                                            info.overview?.takeIf { it.isNotBlank() }?.let { Overview(it) }
                                            if (info.cast.isNotEmpty()) CastRow(info.cast)
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (splitSidebar) {
                        VerticalDivider(thickness = 0.5.dp, color = QuarkTheme.palette.rule)
                        Column(Modifier.width(sidebarWidth).fillMaxHeight()) {
                            if (labels.size > 1) {
                                Box(Modifier.padding(start = 18.dp, end = 18.dp, top = 8.dp)) {
                                    SeasonChoices(labels, seasonIndex, selectSeason)
                                }
                            }
                            SidebarChoicesPanel(
                                source = page.source,
                                playback = playback,
                                select = model::selectItem
                            )
                        }
                    }
                }
            }
        }
    }

    val currentMovie = activeWork
    if (assignCollectionOpen && mediaType == MediaType.MOVIE && currentMovie != null) {
        val tmdbName = currentMovie.tmdbCollectionId?.let { cid ->
            collections.firstOrNull { it.collectionId == cid }?.effectiveName
        }
        MovieCollectionAssignDialog(
            movieTitle = currentMovie.title.ifBlank { currentMovie.rawName },
            currentOverride = currentMovie.collectionOverride,
            currentCustomCollectionId = currentMovie.customCollectionId,
            tmdbCollectionName = tmdbName,
            manualCollections = collections.filter { it.sourceType == com.quarkmedia.player.domain.CollectionSourceType.MANUAL },
            onSelectInherit = {
                model.setMovieCollectionOverride(com.quarkmedia.player.domain.CollectionOverrideMode.INHERIT, null)
            },
            onSelectExclude = {
                model.setMovieCollectionOverride(com.quarkmedia.player.domain.CollectionOverrideMode.EXCLUDE, null)
            },
            onAssignManual = { cid ->
                model.setMovieCollectionOverride(com.quarkmedia.player.domain.CollectionOverrideMode.ASSIGN, cid)
            },
            onCreateAndAssign = { name ->
                model.createCustomCollectionForCurrentMovie(name)
            },
            onDismiss = { assignCollectionOpen = false }
        )
    }
}

@Composable
private fun WorkCorrectionMenu(
    mediaType: String,
    onGroupChange: Pair<String, () -> Unit>?,
    onMoveToOpposite: (String) -> Unit,
    onReidentify: () -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    val oppositeType = if (mediaType == MediaType.TV) MediaType.MOVIE else MediaType.TV
    val oppositeLabel = if (mediaType == MediaType.TV) "将本季移至电影" else "移至剧集"
    KinoMenuBox(
        expanded = expanded,
        onDismissRequest = { expanded = false },
        menuContent = {
            DropdownMenuItem(
                text = { Text(oppositeLabel) },
                onClick = {
                    expanded = false
                    onMoveToOpposite(oppositeType)
                }
            )
            onGroupChange?.let { (label, action) ->
                DropdownMenuItem(text = { Text(label) }, onClick = {
                    expanded = false
                    action()
                })
            }
            DropdownMenuItem(
                text = { Text(if (mediaType == MediaType.TV) "重新识别本季海报" else "重新识别海报") },
                onClick = {
                    expanded = false
                    onReidentify()
                }
            )
        }
    ) {
        TextButton(onClick = { expanded = true }) {
            Text("更多")
        }
    }
}

@Composable
private fun SeriesFilesMenu(
    versions: List<Entry>, extras: List<Entry>, current: Entry?,
    chooseVersion: (String) -> Unit, chooseExtra: (Entry) -> Unit
) {
    var expanded by remember(current) { mutableStateOf(false) }
    KinoMenuBox(
        expanded = expanded,
        onDismissRequest = { expanded = false },
        menuContent = {
            if (versions.size > 1) {
                versions.forEach { entry ->
                    DropdownMenuItem(
                        text = { Text(entry.name, maxLines = 3, overflow = TextOverflow.Ellipsis) },
                        enabled = entry.fid != current?.fid,
                        onClick = { expanded = false; chooseVersion(entry.fid) }
                    )
                }
                if (extras.isNotEmpty()) HorizontalDivider()
            }
            extras.forEach { entry ->
                DropdownMenuItem(
                    text = { Text("花絮 · ${entry.name}", maxLines = 3, overflow = TextOverflow.Ellipsis) },
                    enabled = entry.fid != current?.fid,
                    onClick = { expanded = false; chooseExtra(entry) }
                )
            }
        }
    ) {
        TextButton(onClick = { expanded = true }) {
            Text(if (versions.size > 1) "文件版本" else "花絮")
        }
    }
}

@Composable
private fun DetailTopBar(
    title: String,
    hasNext: Boolean,
    hasActions: Boolean,
    maxWidth: Dp,
    back: () -> Unit,
    next: () -> Unit,
    actions: @Composable RowScope.() -> Unit
) {
    val palette = QuarkTheme.palette
    val touch = Modifier.size(QuarkSpacing.MinTouchTarget)
    Row(
        Modifier.widthIn(max = maxWidth).fillMaxWidth().heightIn(min = 54.dp).padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(onClick = back, modifier = touch) { Icon(QuarkIcons.Back, "返回片库", tint = palette.ink) }
        Text(
            title,
            Modifier.weight(1f).semantics { heading() },
            color = palette.ink,
            style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        if (hasNext) {
            IconButton(onClick = next, modifier = touch) { Icon(QuarkIcons.Next, "下一集", tint = palette.ink) }
        }
        actions()
        if (!hasNext && !hasActions) {
            Spacer(touch)
        }
    }
}

@Composable
private fun CenteredSingleDetails(fid: String, info: TmdbDetail, warning: Boolean) {
    if (info.cast.isNotEmpty()) {
        Row(
            Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(28.dp),
            verticalAlignment = Alignment.Top
        ) {
            Column(Modifier.weight(1.25f)) {
                MediaHeader(fid, info, topPadding = 0.dp)
                if (warning) DetailNotice("观看进度未能保存")
                info.overview?.takeIf { it.isNotBlank() }?.let { Overview(it) }
            }
            Column(Modifier.weight(1f)) {
                CastRow(info.cast, showTopDivider = false)
            }
        }
    } else {
        Column(Modifier.fillMaxWidth().padding(bottom = 20.dp)) {
            MediaHeader(fid, info, topPadding = 16.dp)
            if (warning) DetailNotice("观看进度未能保存")
            info.overview?.takeIf { it.isNotBlank() }?.let { Overview(it) }
        }
    }
}

@Composable
private fun SidebarChoicesPanel(
    source: ResolvedSource?,
    playback: CoordinatorState,
    select: (Int) -> Unit
) {
    val palette = QuarkTheme.palette
    when (source) {
        is ResolvedSource.Series -> {
            val episodes = source.plan.items
            val current = playback.currentIndex
            val activeFileName = episodes.getOrNull(current)?.entry?.name?.takeIf { it.isNotBlank() }
            Column(Modifier.fillMaxSize().padding(horizontal = 18.dp, vertical = 8.dp)) {
                Row(
                    Modifier.fillMaxWidth().padding(bottom = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "选集",
                        Modifier.weight(1f).semantics { heading() },
                        style = MaterialTheme.typography.titleLarge,
                        color = palette.ink
                    )
                    Text(
                        "共 ${episodes.size} 集",
                        style = MaterialTheme.typography.bodyMedium.tabular,
                        color = palette.sub
                    )
                }
                HorizontalDivider(thickness = 0.5.dp, color = palette.rule)
                if (playback.missingPreviousFile) {
                    Spacer(Modifier.height(8.dp))
                    DetailNotice("上次观看的文件已不存在，请重新选集")
                }
                if (source.hasDeepSubfolders) {
                    Spacer(Modifier.height(8.dp))
                    DetailNotice(DEEP_FOLDERS)
                }
                if (episodes.isEmpty()) {
                    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        DetailNotice("当前目录没有可播放的剧集")
                    }
                } else {
                    val gridState = rememberLazyGridState(
                        initialFirstVisibleItemIndex = current.coerceIn(0, (episodes.size - 1).coerceAtLeast(0))
                    )
                    LaunchedEffect(gridState, current) {
                        if (current in episodes.indices &&
                            gridState.layoutInfo.visibleItemsInfo.none { it.index == current }
                        ) {
                            gridState.scrollToItem(current)
                        }
                    }
                    LazyVerticalGrid(
                        columns = GridCells.Adaptive(58.dp),
                        state = gridState,
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        contentPadding = PaddingValues(vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(9.dp),
                        horizontalArrangement = Arrangement.spacedBy(9.dp)
                    ) {
                        itemsIndexed(episodes, key = { _, episode -> episode.entry.fid }) { index, episode ->
                            VideoChoice(
                                label = (episode.episode ?: (index + 1)).toString(),
                                description = episode.displayLabel,
                                current = current == index,
                                centered = true,
                                modifier = Modifier.fillMaxWidth()
                            ) { select(index) }
                        }
                    }
                }
                if (activeFileName != null) {
                    HorizontalDivider(thickness = 0.5.dp, color = palette.rule)
                    Text(
                        "当前文件：$activeFileName",
                        Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 6.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.sub,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
        is ResolvedSource.MovieFolder -> {
            Column(
                Modifier.fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 18.dp, vertical = 8.dp)
            ) {
                MovieChoices(source, playback.currentIndex, select, showTopDivider = false)
            }
        }
        is ResolvedSource.SingleFile -> Unit
        null -> {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.size(26.dp), strokeWidth = 2.5.dp)
            }
        }
    }
}

@Composable
private fun MediaHeader(fid: String, info: TmdbDetail, topPadding: Dp) {
    val palette = QuarkTheme.palette
    val fallback = painterResource(FallbackPosters.forFid(fid))
    Row(
        Modifier.fillMaxWidth().padding(top = topPadding, bottom = 20.dp),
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
private fun SectionHeader(title: String, showDivider: Boolean = true, action: @Composable () -> Unit = {}) {
    if (showDivider) HorizontalDivider(color = QuarkTheme.palette.rule)
    Row(Modifier.fillMaxWidth().padding(top = if (showDivider) 8.dp else 0.dp, bottom = 3.dp).heightIn(min = 48.dp),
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
private fun TabletPortraitSeriesChoices(
    source: ResolvedSource.Series,
    playback: CoordinatorState,
    availableWidth: Dp,
    select: (Int) -> Unit
) {
    val episodes = source.plan.items
    var showAllSheet by rememberSaveable { mutableStateOf(false) }
    val columns = (((availableWidth.value + 9f) / (60f + 9f)).toInt()).coerceIn(6, 12)
    val maxInline = columns * 3
    val current = playback.currentIndex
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
    if (source.hasDeepSubfolders) DetailNotice(DEEP_FOLDERS)
    if (episodes.isEmpty()) {
        DetailNotice("当前目录没有可播放的剧集")
        return
    }

    val startIndex = if (episodes.size <= maxInline || current < 0) {
        0
    } else {
        val currentRow = current / columns
        val startRow = (currentRow - 1).coerceAtLeast(0)
        (startRow * columns).coerceAtMost((episodes.size - maxInline).coerceAtLeast(0))
    }
    val endExclusive = (startIndex + maxInline).coerceAtMost(episodes.size)
    val activeFileName = episodes.getOrNull(current)?.entry?.name?.takeIf { it.isNotBlank() }

    // Render up to 3 rows inline without nested vertical scroll conflict; sheet covers full long series.
    Column(
        modifier = Modifier.fillMaxWidth().padding(bottom = if (activeFileName != null) 8.dp else 18.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp)
    ) {
        var rowStart = startIndex
        while (rowStart < endExclusive) {
            val rowEnd = (rowStart + columns).coerceAtMost(endExclusive)
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(9.dp)
            ) {
                for (col in 0 until columns) {
                    val idx = rowStart + col
                    if (idx < rowEnd) {
                        val ep = episodes[idx]
                        VideoChoice(
                            label = (ep.episode ?: (idx + 1)).toString(),
                            description = ep.displayLabel,
                            current = current == idx,
                            centered = true,
                            modifier = Modifier.weight(1f)
                        ) { select(idx) }
                    } else {
                        Spacer(Modifier.weight(1f))
                    }
                }
            }
            rowStart = rowEnd
        }
    }
    if (activeFileName != null) {
        Text(
            "当前文件：$activeFileName",
            Modifier.fillMaxWidth().padding(bottom = 16.dp),
            style = MaterialTheme.typography.bodySmall,
            color = QuarkTheme.palette.sub,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
    if (showAllSheet) {
        AllEpisodesSheet(episodes, current, select) { showAllSheet = false }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CompactSeriesChoices(source: ResolvedSource.Series, playback: CoordinatorState, select: (Int) -> Unit) {
    val episodes = source.plan.items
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
    if (source.hasDeepSubfolders) DetailNotice(DEEP_FOLDERS)
    if (episodes.isEmpty()) {
        DetailNotice("当前目录没有可播放的剧集")
        return
    }

    val row = rememberLazyListState()
    val current = playback.currentIndex
    LaunchedEffect(row, current) {
        if (current in episodes.indices && row.layoutInfo.visibleItemsInfo.none { it.index == current }) {
            row.scrollToItem(current)
        }
    }
    val activeFileName = episodes.getOrNull(current)?.entry?.name?.takeIf { it.isNotBlank() }
    // Horizontal strip avoids vertical nested-scroll fighting; full grid opens cleanly in a sheet.
    LazyRow(
        state = row,
        modifier = Modifier.fillMaxWidth().padding(bottom = if (activeFileName != null) 8.dp else 18.dp),
        horizontalArrangement = Arrangement.spacedBy(9.dp)
    ) {
        itemsIndexed(episodes, key = { _, episode -> episode.entry.fid }) { index, episode ->
            VideoChoice(
                label = (episode.episode ?: (index + 1)).toString(),
                description = episode.displayLabel,
                current = current == index,
                centered = true,
                modifier = Modifier.widthIn(min = 58.dp, max = 210.dp)
            ) { select(index) }
        }
    }
    if (activeFileName != null) {
        Text(
            "当前文件：$activeFileName",
            Modifier.fillMaxWidth().padding(bottom = 16.dp),
            style = MaterialTheme.typography.bodySmall,
            color = QuarkTheme.palette.sub,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
    if (showAllSheet) {
        AllEpisodesSheet(episodes, current, select) { showAllSheet = false }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AllEpisodesSheet(
    episodes: List<EpisodeItem>,
    current: Int,
    select: (Int) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetGrid = rememberLazyGridState(initialFirstVisibleItemIndex = current.coerceAtLeast(0))
    ModalBottomSheet(
        onDismissRequest = onDismiss,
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
                columns = GridCells.Adaptive(62.dp),
                state = sheetGrid,
                modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                itemsIndexed(episodes, key = { _, episode -> episode.entry.fid }) { index, episode ->
                    VideoChoice(
                        label = (episode.episode ?: (index + 1)).toString(),
                        description = episode.displayLabel,
                        current = current == index,
                        centered = true,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        select(index)
                        onDismiss()
                    }
                }
            }
        }
    }
}

@Composable
private fun MovieChoices(
    source: ResolvedSource.MovieFolder,
    selected: Int,
    select: (Int) -> Unit,
    showTopDivider: Boolean = true
) {
    SectionHeader("正片版本", showDivider = showTopDivider)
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
internal fun VideoChoice(
    label: String, description: String, current: Boolean, centered: Boolean,
    modifier: Modifier = Modifier, onClick: () -> Unit
) {
    val palette = QuarkTheme.palette
    val color = if (current) palette.onBrand else palette.ink
    Row(
        modifier.heightIn(min = QuarkSpacing.MinTouchTarget).clip(RoundedCornerShape(12.dp))
            .background(if (current) palette.brand else palette.well)
            .selectable(selected = current, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = if (centered) 6.dp else 14.dp, vertical = 7.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp, if (centered) Alignment.CenterHorizontally else Alignment.Start),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (current) Icon(QuarkIcons.Sound, null, Modifier.size(if (centered) 14.dp else 16.dp), tint = color)
        Text(label, Modifier.clearAndSetSemantics { contentDescription = description },
            style = MaterialTheme.typography.labelLarge.tabular, color = color, maxLines = if (centered) 1 else 3,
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
private fun CastRow(cast: List<TmdbCastMember>, showTopDivider: Boolean = true) {
    val palette = QuarkTheme.palette
    SectionHeader("演员", showDivider = showTopDivider)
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
