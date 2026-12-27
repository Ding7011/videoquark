package com.quarkmedia.player.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.lazy.items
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
import com.quarkmedia.player.data.AccountScanState
import com.quarkmedia.player.data.local.LibraryItemEntity
import com.quarkmedia.player.data.local.MediaType
import com.quarkmedia.player.data.local.WatchProgressEntity
import com.quarkmedia.player.data.tmdb.TmdbCatalog
import com.quarkmedia.player.data.tmdb.TmdbNameParser
import com.quarkmedia.player.domain.*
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
    openDetail: (AppRoute.Detail) -> Unit,
    openCollection: (String) -> Unit = LocalOpenCollection.current
) {
    val model = viewModel<LibraryViewModel>(
        key = "library_$mediaType",
        factory = remember(sessionModel, mediaType) {
            viewModelFactory { initializer { LibraryViewModel(sessionModel, mediaType) } }
        }
    )
    val snapshot by sessionModel.activeSessionState.collectAsStateWithLifecycle()
    val savedAccounts by sessionModel.savedAccounts.collectAsStateWithLifecycle()
    val session = snapshot.scope
    val state by key(model) { model.uiState.collectAsStateWithLifecycle() }
    val keyword by key(model) { model.keyword.collectAsStateWithLifecycle() }
    LaunchedEffect(model, snapshot.verifiedDrive) { if (snapshot.verifiedDrive != null) model.onShown() }
    if (state.generation != session?.generation) return

    val label = if (mediaType == MediaType.TV) "剧集" else "电影"
    val oppositeType = if (mediaType == MediaType.TV) MediaType.MOVIE else MediaType.TV
    val oppositeLabel = if (mediaType == MediaType.TV) "电影" else "剧集"
    val grid = key(model, state.position) { rememberLibraryGrid(model, state) }
    val refresh: () -> Unit = {
        if (state.pendingNewCount > 0) grid.requestScrollToItem(0)
        model.refresh()
    }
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

    var filterOpen by remember(mediaType, state.generation) { mutableStateOf(false) }
    var draftFilter by remember(mediaType, state.generation) { mutableStateOf(LibraryFilterState()) }
    var seriesKey by remember(mediaType, state.generation) { mutableStateOf<String?>(null) }
    var collectionActionTarget by remember(mediaType, state.generation) { mutableStateOf<CollectionRecord?>(null) }
    var renameCollectionTarget by remember(mediaType, state.generation) { mutableStateOf<CollectionRecord?>(null) }
    var dissolveCollectionTarget by remember(mediaType, state.generation) { mutableStateOf<CollectionRecord?>(null) }
    var assignMovieTarget by remember(mediaType, state.generation) { mutableStateOf<LibraryItemEntity?>(null) }
    var manageCollectionsOpen by remember(mediaType, state.generation) { mutableStateOf(false) }
    var workActionTarget by remember(mediaType, state.generation) { mutableStateOf<LibraryItemEntity?>(null) }
    var phoneAccountSheetOpen by remember(state.generation) { mutableStateOf(false) }
    val quickSwitchAccount = if (!inRail && !state.guest && savedAccounts.size >= 2) {
        savedAccounts.firstOrNull { it.accountId == snapshot.accountId }
    } else null
    val quickSwitchExpired = quickSwitchAccount != null && (
        quickSwitchAccount.sessionStatus == com.quarkmedia.player.data.local.AccountSessionStatus.EXPIRED ||
            snapshot.authState == SessionAuthState.Expired ||
            snapshot.authState == SessionAuthState.IdentityMismatch
        )

    fun openFilterPanel() {
        draftFilter = state.filter
        filterOpen = true
    }

    val previewCount = remember(draftFilter, keyword, state.items, state.facets, filterOpen) {
        if (filterOpen) model.previewCount(draftFilter) else 0
    }

    BoxWithConstraints(Modifier.fillMaxSize().background(palette.paper), contentAlignment = Alignment.TopCenter) {
        val contentWidth = maxWidth
        val contentHeight = maxHeight
        val fontScale = LocalDensity.current.fontScale
        val useSidePanel = inRail && contentWidth >= 720.dp && contentHeight >= 520.dp && fontScale <= 1.35f
        val effectiveGridWidth = if (filterOpen && useSidePanel) (contentWidth - 340.dp).coerceAtLeast(320.dp) else contentWidth
        val gridSpec = AdaptiveLayout.libraryGridSpec(effectiveGridWidth)
        val wideContent = effectiveGridWidth >= 520.dp
        val padding = QuarkSpacing.horizontalPadding(contentWidth)
        val headerLimit = maxHeight * 0.65f

        BackHandler(enabled = filterOpen && useSidePanel) { filterOpen = false }

        Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.Center) {
            Column(
                Modifier
                    .weight(1f)
                    .widthIn(max = AdaptiveLayout.LibraryMaxContentWidth)
                    .fillMaxHeight()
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
                        openFilter = ::openFilterPanel,
                        inRail = inRail,
                        contentWidth = effectiveGridWidth,
                        quickSwitchAccount = quickSwitchAccount,
                        quickSwitchExpired = quickSwitchExpired,
                        onOpenQuickAccountSheet = { phoneAccountSheetOpen = true }
                    )
                    if (!state.guest && state.facets.genres.isNotEmpty()) {
                        QuickGenreBar(
                            genres = state.facets.genres,
                            selectedIds = state.filter.selectedGenreIds,
                            onClearGenres = model::clearQuickGenres,
                            onToggleGenre = model::toggleQuickGenre
                        )
                    }
                    if (!state.guest && state.filter.hasExtraFilters) {
                        ActiveFilterChipsRow(
                            filter = state.filter,
                            facets = state.facets,
                            onClearRegion = model::clearRegion,
                            onClearYear = model::clearYear,
                            onClearMinRating = model::clearMinRating,
                            onClearSource = model::clearSource,
                            onClearMatch = model::clearMatchFilter,
                            onClearAllFilters = model::clearFiltersOnly
                        )
                    }
                    if (snapshot.verifiedDrive == null) {
                        SessionNotice(sessionModel, snapshot)
                    } else if (!state.guest) {
                        ScanProgressBanner(
                            scanState = state.scanState,
                            onRetry = refresh
                        )
                    }
                    if (state.guest) {
                        Text(
                            "临时游客会话，仅浏览目录首页，观看记录不会保存",
                            polite.padding(bottom = 10.dp),
                            color = palette.sub,
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                    if (snapshot.verifiedDrive != null && state.hasCache && state.issue != null) {
                        when (state.issue) {
                            Issue.SESSION -> LibraryNotice("登录已失效，请重新扫码", "重新登录", sessionModel::requestReauth)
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
                    val filtering = keyword.isNotBlank() || state.filter.hasFilters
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
                        if (!filtering && recent != null && progress != null) {
                            val allowRemote = !state.guest && recent.sourceKey in state.onlineAllowedSourceKeys
                            item(key = RESUME_KEY, span = { GridItemSpan(maxLineSpan) }) {
                                ContinueWatching(recent, progress, wide = wideContent, allowRemotePoster = allowRemote) {
                                    openDetail(recent.detail(progress.fileFid))
                                }
                            }
                        }
                        if (mediaType == MediaType.MOVIE && state.matchedCollections.isNotEmpty()) {
                            item(key = "matched_collections", span = { GridItemSpan(maxLineSpan) }) {
                                MatchedCollectionsStrip(
                                    collections = state.matchedCollections,
                                    onOpen = openCollection
                                )
                            }
                        }
                        when {
                            state.cards.isNotEmpty() -> {
                                item(span = { GridItemSpan(maxLineSpan) }) {
                                    ResultsHeaderRow(
                                        mediaType = mediaType,
                                        label = label,
                                        count = state.cards.size,
                                        hasFilters = state.filter.hasFilters,
                                        hasKeyword = keyword.isNotBlank(),
                                        guest = state.guest,
                                        sortBy = state.filter.sortBy,
                                        updatingMeta = state.facets.updatingMetadataCount > 0 && state.filter.hasFilters,
                                        onChangeSort = model::changeSort,
                                        onManageCollections = if (mediaType == MediaType.MOVIE && !state.guest) {
                                            { manageCollectionsOpen = true }
                                        } else null
                                    )
                                }
                                items(state.cards, key = { it.cardKey }) { card ->
                                    when (card) {
                                        is LibraryDisplayCard.SingleWork -> {
                                            val item = card.work
                                            LibraryCard(
                                                item = item,
                                                allowRemotePoster = !state.guest && item.sourceKey in state.onlineAllowedSourceKeys,
                                                onOpen = { openDetail(item.detail()) },
                                                onLongPress = if (!state.guest && item.workId.isNotBlank()) {
                                                    { workActionTarget = item }
                                                } else null
                                            )
                                        }
                                        is LibraryDisplayCard.TvSeriesGroup -> {
                                            val first = card.seasons.first().work
                                            LibraryCard(
                                                item = first.copy(title = card.title, posterUrl = card.posterUrl),
                                                series = card,
                                                allowRemotePoster = card.allowRemotePoster && !state.guest,
                                                onOpen = { openDetail((first.detail() as AppRoute.TvDetail).copy(fromSeriesGroup = true)) },
                                                onLongPress = { seriesKey = card.cardKey }
                                            )
                                        }
                                        is LibraryDisplayCard.MovieCollectionGroup -> {
                                            MovieCollectionCard(
                                                card = card,
                                                guest = state.guest,
                                                onOpen = { openCollection(card.collection.collectionId) },
                                                onLongPress = if (!state.guest) {
                                                    { collectionActionTarget = card.collection }
                                                } else null
                                            )
                                        }
                                    }
                                }
                            }
                            state.searching || (state.loading && !state.hasCache) ->
                                items(gridSpec.skeletonCount) { index -> SkeletonPoster(index == 0, reducedMotion) }
                            state.matchedCollections.isNotEmpty() -> Unit
                            else -> item(span = { GridItemSpan(maxLineSpan) }) {
                                LibraryEmpty(
                                    state = state,
                                    label = label,
                                    hasKeyword = keyword.isNotBlank(),
                                    hasFilters = state.filter.hasFilters,
                                    refresh = refresh,
                                    clearKeyword = { model.changeKeyword("") },
                                    clearFilters = model::clearFiltersOnly,
                                    showAll = model::showAll,
                                    openSettings = openSettings,
                                    login = sessionModel::requestReauth
                                )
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
                            border = BorderStroke(1.dp, palette.brand.copy(alpha = 0.22f))
                        ) {
                            LibraryNotice("发现 ${state.pendingNewCount} 部新$label", "刷新展示") {
                                grid.requestScrollToItem(0)
                                model.applyPending()
                            }
                        }
                    }
                }
            }

            if (filterOpen && useSidePanel) {
                VerticalDivider(thickness = 0.5.dp, color = palette.rule)
                Surface(
                    modifier = Modifier.width(340.dp).fillMaxHeight(),
                    color = palette.card
                ) {
                    LibraryFilterPanelContent(
                        label = label,
                        draft = draftFilter,
                        facets = state.facets,
                        previewCount = previewCount,
                        onDraftChange = { draftFilter = it },
                        onReset = { draftFilter = draftFilter.clearFiltersKeepingSort() },
                        onApply = {
                            model.applyFilter(draftFilter)
                            filterOpen = false
                        },
                        onClose = { filterOpen = false },
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }
        }

        if (filterOpen && !useSidePanel) {
            ModalBottomSheet(
                onDismissRequest = { filterOpen = false },
                containerColor = palette.card,
                shape = RoundedCornerShape(topStart = QuarkSpacing.SheetRadius, topEnd = QuarkSpacing.SheetRadius)
            ) {
                LibraryFilterPanelContent(
                    label = label,
                    draft = draftFilter,
                    facets = state.facets,
                    previewCount = previewCount,
                    onDraftChange = { draftFilter = it },
                    onReset = { draftFilter = draftFilter.clearFiltersKeepingSort() },
                    onApply = {
                        model.applyFilter(draftFilter)
                        filterOpen = false
                    },
                    onClose = { filterOpen = false },
                    modifier = Modifier.fillMaxWidth().heightIn(max = contentHeight * 0.85f)
                )
            }
        }
    }

    if (phoneAccountSheetOpen && !inRail && !state.guest && savedAccounts.size >= 2) {
        PhoneAccountSwitcherSheet(
            model = sessionModel,
            onDismiss = { phoneAccountSheetOpen = false },
            onOpenSettings = openSettings
        )
    }

    val group = seriesKey?.let { key -> state.cards.find { it.cardKey == key } as? LibraryDisplayCard.TvSeriesGroup }
    if (group != null) {
        AlertDialog(
            onDismissRequest = { seriesKey = null },
            title = { Text(group.title) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    group.seasons.forEach { slot ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TextButton(
                                modifier = Modifier.weight(1f),
                                onClick = { seriesKey = null; openDetail(slot.work.detail()) }
                            ) { Text(listOfNotNull(slot.label, slot.subLabel).joinToString(" · ")) }
                            TextButton(onClick = {
                                seriesKey = null
                                model.setWorkGroupHidden(slot.work.workId, true)
                            }) { Text("单独展示") }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { seriesKey = null }) { Text("关闭") } }
        )
    }
    workActionTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { workActionTarget = null },
            title = {
                Text(
                    target.title.ifBlank { target.rawName },
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        "手动纠偏会保留该影片的全部观看进度。",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.sub
                    )
                    if (target.mediaType == MediaType.TV && target.groupHidden) {
                        OutlinedButton(onClick = {
                            workActionTarget = null
                            model.setWorkGroupHidden(target.workId, false)
                        }, modifier = Modifier.fillMaxWidth()) { Text("恢复多季合并") }
                    }
                    if (target.mediaType == MediaType.MOVIE) {
                        OutlinedButton(onClick = {
                            workActionTarget = null
                            assignMovieTarget = target
                        }, modifier = Modifier.fillMaxWidth()) { Text("管理合集归属") }
                    }
                    FilledTonalButton(
                        onClick = {
                            workActionTarget = null
                            model.pinWorkMediaType(target.workId, oppositeType)
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("移至$oppositeLabel")
                    }
                    OutlinedButton(
                        onClick = {
                            workActionTarget = null
                            model.reidentifyWork(target.workId)
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("重新识别海报与资料")
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { workActionTarget = null }) { Text("取消") }
            }
        )
    }

    collectionActionTarget?.let { col ->
        val isManual = col.sourceType == CollectionSourceType.MANUAL
        AlertDialog(
            onDismissRequest = { collectionActionTarget = null },
            title = { Text(col.effectiveName, maxLines = 2, overflow = TextOverflow.Ellipsis) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(
                        onClick = {
                            collectionActionTarget = null
                            openCollection(col.collectionId)
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("查看合集详情") }
                    OutlinedButton(
                        onClick = {
                            collectionActionTarget = null
                            renameCollectionTarget = col
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("重命名合集") }
                    OutlinedButton(
                        onClick = {
                            collectionActionTarget = null
                            model.setCollectionCollapsed(col.collectionId, !col.collapsed)
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text(if (col.collapsed) "在电影墙展开显示" else "在电影墙折叠显示") }
                    if (isManual) {
                        OutlinedButton(
                            onClick = {
                                collectionActionTarget = null
                                dissolveCollectionTarget = col
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("解散自定义合集", color = palette.alert) }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { collectionActionTarget = null }) { Text("关闭") }
            }
        )
    }

    renameCollectionTarget?.let { col ->
        RenameCollectionDialog(
            collection = col,
            onDismiss = { renameCollectionTarget = null },
            onSave = { alias ->
                renameCollectionTarget = null
                model.renameCollection(col.collectionId, alias)
            }
        )
    }

    dissolveCollectionTarget?.let { col ->
        AlertDialog(
            onDismissRequest = { dissolveCollectionTarget = null },
            title = { Text("解散「${col.effectiveName}」？") },
            text = { Text("仅删除自定义合集，完整保留影片与观看进度，并自动恢复原官方合集归属。") },
            confirmButton = {
                TextButton(onClick = {
                    dissolveCollectionTarget = null
                    model.dissolveCustomCollection(col.collectionId)
                }) { Text("解散", color = palette.alert) }
            },
            dismissButton = {
                TextButton(onClick = { dissolveCollectionTarget = null }) { Text("取消") }
            }
        )
    }

    assignMovieTarget?.let { movie ->
        val tmdbName = movie.tmdbCollectionId?.let { cid ->
            state.collections.firstOrNull { it.collectionId == cid }?.effectiveName
        }
        MovieCollectionAssignDialog(
            movieTitle = movie.title.ifBlank { movie.rawName },
            currentOverride = movie.collectionOverride,
            currentCustomCollectionId = movie.customCollectionId,
            tmdbCollectionName = tmdbName,
            manualCollections = state.collections.filter { it.sourceType == CollectionSourceType.MANUAL },
            onSelectInherit = { model.setMovieCollectionOverride(movie.workId, CollectionOverrideMode.INHERIT, null) },
            onSelectExclude = { model.setMovieCollectionOverride(movie.workId, CollectionOverrideMode.EXCLUDE, null) },
            onAssignManual = { cid -> model.setMovieCollectionOverride(movie.workId, CollectionOverrideMode.ASSIGN, cid) },
            onCreateAndAssign = { name -> model.createCustomCollection(name, listOf(movie.workId)) },
            onDismiss = { assignMovieTarget = null }
        )
    }

    if (manageCollectionsOpen && mediaType == MediaType.MOVIE && !state.guest) {
        ManageCollectionsDialog(
            collections = state.collections,
            movies = state.allItems,
            onOpenCollection = openCollection,
            onCreateCustom = { name -> model.createCustomCollection(name, emptyList()) },
            onRename = model::renameCollection,
            onSetCollapsed = model::setCollectionCollapsed,
            onDissolveCustom = model::dissolveCustomCollection,
            onDismiss = { manageCollectionsOpen = false }
        )
    }
}

@UnstableApi
@Composable
private fun rememberLibraryGrid(model: LibraryViewModel, state: LibraryUiState): LazyGridState {
    val position = state.position
    // Detail and tab navigation remove this composition. A new resume card may shift indices.
    val initialIndex = remember(position) {
        val card = position.firstCardKey?.let { id -> state.cards.indexOfFirst { it.cardKey == id } } ?: -1
        if (card < 0) position.index else card + if (state.recent == null) 1 else 2
    }
    val grid = rememberLazyGridState(initialIndex, position.offset)
    val resumeWorkId by rememberUpdatedState(state.recent?.workId)
    DisposableEffect(grid) {
        onDispose {
            position.index = grid.firstVisibleItemIndex
            position.offset = grid.firstVisibleItemScrollOffset
            position.firstCardKey = grid.layoutInfo.visibleItemsInfo.firstOrNull { it.index == position.index }?.key as? String
        }
    }
    LaunchedEffect(grid, state.cards) {
        snapshotFlow {
            val away = grid.firstVisibleItemIndex > 0 || grid.firstVisibleItemScrollOffset > 0
            val visible = grid.layoutInfo.visibleItemsInfo.mapNotNull {
                if (it.key == RESUME_KEY) resumeWorkId?.let { id -> "work:$id" } else it.key as? String
            }
            away to visible
        }.collect { (away, ids) ->
            if (model.uiState.value.position === position) {
                model.onScrollChanged(away)
                model.updateVisibleCardKeys(ids)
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
    openFilter: () -> Unit,
    inRail: Boolean,
    contentWidth: Dp,
    quickSwitchAccount: com.quarkmedia.player.data.local.SavedAccountEntity? = null,
    quickSwitchExpired: Boolean = false,
    onOpenQuickAccountSheet: () -> Unit = {}
) {
    val palette = QuarkTheme.palette
    val touch = Modifier.size(QuarkSpacing.MinTouchTarget)
    val singleRow = inRail && contentWidth >= 500.dp && LocalDensity.current.fontScale <= 1.5f
    if (singleRow) {
        val searchWidth = (contentWidth * 0.32f).coerceIn(210.dp, 340.dp)
        Row(
            Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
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
            if (!state.guest) {
                FilterTriggerButton(
                    activeCount = state.filter.activeDimensionCount,
                    onClick = openFilter
                )
            }
            LibraryRefreshButton(state, refresh)
        }
    } else {
        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    label,
                    Modifier.semantics { heading() },
                    fontSize = 32.sp,
                    lineHeight = 40.sp,
                    fontWeight = FontWeight.ExtraBold,
                    color = palette.ink
                )
                KinoBrandMark(Modifier.padding(start = 10.dp).size(22.dp, 20.dp))
            }
            LibraryRefreshButton(state, refresh)
            if (quickSwitchAccount != null) {
                IconButton(
                    onClick = onOpenQuickAccountSheet,
                    modifier = touch.semantics {
                        contentDescription = "切换夸克账号，当前 ${quickSwitchAccount.label}"
                    }
                ) {
                    AccountAvatar(quickSwitchAccount, size = 30.dp, showExpiredDot = quickSwitchExpired)
                }
            }
            if (!inRail) {
                IconButton(onClick = openSettings, modifier = touch) {
                    Icon(QuarkIcons.Gear, "设置", tint = palette.ink)
                }
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            LibrarySearchField(
                label = label,
                keyword = keyword,
                changeKeyword = changeKeyword,
                pill = false,
                modifier = Modifier.weight(1f)
            )
            if (!state.guest) {
                FilterTriggerButton(
                    activeCount = state.filter.activeDimensionCount,
                    onClick = openFilter
                )
            }
        }
    }
}

@Composable
private fun FilterTriggerButton(activeCount: Int, onClick: () -> Unit) {
    val palette = QuarkTheme.palette
    val active = activeCount > 0
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(16.dp),
        color = if (active) palette.tint else palette.well,
        border = if (active) BorderStroke(1.dp, palette.brand.copy(alpha = 0.35f)) else null,
        modifier = Modifier.heightIn(min = 48.dp)
    ) {
        Row(
            Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = "筛选",
                style = MaterialTheme.typography.labelLarge,
                color = if (active) palette.brand else palette.ink
            )
            if (activeCount > 0) {
                Box(
                    Modifier
                        .sizeIn(minWidth = 20.dp, minHeight = 20.dp)
                        .background(palette.brand, CircleShape)
                        .padding(horizontal = 5.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = activeCount.toString(),
                        style = MaterialTheme.typography.labelSmall.tabular,
                        color = palette.onBrand
                    )
                }
            }
        }
    }
}

@Composable
private fun QuickGenreBar(
    genres: List<LibraryFacetOption<Int>>,
    selectedIds: Set<Int>,
    onClearGenres: () -> Unit,
    onToggleGenre: (Int) -> Unit
) {
    LazyRow(
        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        item(key = "all_genres") {
            FilterChip(
                selected = selectedIds.isEmpty(),
                onClick = onClearGenres,
                label = { Text("全部") }
            )
        }
        items(genres, key = { it.value }) { option ->
            val selected = option.value in selectedIds
            FilterChip(
                selected = selected,
                onClick = { onToggleGenre(option.value) },
                label = { Text(option.label) }
            )
        }
    }
}

@Composable
private fun ActiveFilterChipsRow(
    filter: LibraryFilterState,
    facets: LibraryFacets,
    onClearRegion: () -> Unit,
    onClearYear: () -> Unit,
    onClearMinRating: () -> Unit,
    onClearSource: () -> Unit,
    onClearMatch: () -> Unit,
    onClearAllFilters: () -> Unit
) {
    val palette = QuarkTheme.palette
    LazyRow(
        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        filter.selectedRegion?.let { code ->
            item(key = "region") {
                RemovableFilterChip(TmdbCatalog.regionName(code), onClearRegion)
            }
        }
        filter.selectedYear?.let { year ->
            item(key = "year") {
                RemovableFilterChip(year.label, onClearYear)
            }
        }
        filter.minRating?.let { score ->
            item(key = "rating") {
                RemovableFilterChip("$score 分以上", onClearMinRating)
            }
        }
        filter.selectedSourceKey?.let { key ->
            item(key = "source") {
                val name = facets.sources.firstOrNull { it.value == key }?.label ?: "指定来源"
                RemovableFilterChip(name, onClearSource)
            }
        }
        if (filter.matchFilter != MatchFilter.ALL) {
            item(key = "match") {
                RemovableFilterChip(filter.matchFilter.label, onClearMatch)
            }
        }
        item(key = "clear_all") {
            TextButton(
                onClick = onClearAllFilters,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
            ) {
                Text("清空筛选", style = MaterialTheme.typography.labelMedium, color = palette.brand)
            }
        }
    }
}

@Composable
private fun RemovableFilterChip(label: String, onRemove: () -> Unit) {
    InputChip(
        selected = true,
        onClick = onRemove,
        label = { Text(label, style = MaterialTheme.typography.labelMedium) },
        trailingIcon = {
            Icon(QuarkIcons.Clear, contentDescription = "移除$label", Modifier.size(16.dp))
        }
    )
}

@Composable
private fun ScanProgressBanner(scanState: AccountScanState, onRetry: () -> Unit) {
    val palette = QuarkTheme.palette
    val showRunning = scanState.running && (scanState.checkedFolders > 0 || scanState.discoveredFiles > 0)
    val showPartial = !scanState.running && (scanState.truncatedFolders > 0 || scanState.pendingRetryCount > 0)
    if (!showRunning && !showPartial) return

    Surface(
        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
        shape = RoundedCornerShape(12.dp),
        color = palette.well
    ) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                val text = if (showRunning) {
                    buildString {
                        append("已检查 ${scanState.checkedFolders} 个目录 · 发现 ${scanState.discoveredFiles} 个视频")
                        if (scanState.pendingRetryCount > 0) append(" · ${scanState.pendingRetryCount} 个待重试")
                    }
                } else {
                    buildString {
                        append("部分目录未完整扫描")
                        val details = buildList {
                            if (scanState.truncatedFolders > 0) add("${scanState.truncatedFolders} 个受限")
                            if (scanState.pendingRetryCount > 0) add("${scanState.pendingRetryCount} 个待重试")
                        }
                        if (details.isNotEmpty()) append("（${details.joinToString(" · ")}）")
                    }
                }
                Text(
                    text = text,
                    modifier = polite.weight(1f),
                    style = MaterialTheme.typography.bodySmall.tabular,
                    color = palette.sub
                )
                if (showPartial) {
                    TextButton(
                        onClick = onRetry,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                    ) {
                        Text("重试", style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
            if (showRunning) {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth().height(2.dp),
                    color = palette.brand,
                    trackColor = palette.rule
                )
            }
        }
    }
}

@Composable
private fun ResultsHeaderRow(
    mediaType: String,
    label: String,
    count: Int,
    hasFilters: Boolean,
    hasKeyword: Boolean,
    guest: Boolean,
    sortBy: LibrarySort,
    updatingMeta: Boolean,
    onChangeSort: (LibrarySort) -> Unit,
    onManageCollections: (() -> Unit)? = null
) {
    val palette = QuarkTheme.palette
    var sortMenuExpanded by remember { mutableStateOf(false) }
    val headingText = when {
        hasFilters -> "筛选结果"
        hasKeyword -> "搜索结果"
        else -> "全部$label"
    }
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                headingText,
                Modifier.semantics { heading() },
                style = MaterialTheme.typography.titleLarge,
                color = palette.ink
            )
            Spacer(Modifier.width(8.dp))
            Text(
                "$count 部",
                Modifier.weight(1f),
                color = palette.sub,
                style = MaterialTheme.typography.bodyMedium.tabular
            )
            if (onManageCollections != null) {
                TextButton(
                    onClick = onManageCollections,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                ) {
                    Text("管理合集", style = MaterialTheme.typography.labelLarge, color = palette.brand)
                }
            }
            if (!guest) {
                KinoMenuBox(
                    expanded = sortMenuExpanded,
                    onDismissRequest = { sortMenuExpanded = false },
                    menuContent = {
                        LibrarySort.entries.forEach { option ->
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        option.label(mediaType),
                                        fontWeight = if (option == sortBy) FontWeight.Bold else FontWeight.Normal,
                                        color = if (option == sortBy) palette.brand else palette.ink
                                    )
                                },
                                trailingIcon = if (option == sortBy) {
                                    { Icon(QuarkIcons.Check, null, Modifier.size(16.dp), tint = palette.brand) }
                                } else null,
                                onClick = {
                                    sortMenuExpanded = false
                                    onChangeSort(option)
                                }
                            )
                        }
                    }
                ) {
                    TextButton(
                        onClick = { sortMenuExpanded = true },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        Text(sortBy.label(mediaType), style = MaterialTheme.typography.labelLarge, color = palette.ink)
                        Spacer(Modifier.width(4.dp))
                        Icon(QuarkIcons.Down, contentDescription = "切换排序", Modifier.size(16.dp), tint = palette.sub)
                    }
                }
            }
        }
        if (updatingMeta) {
            Text(
                "分类信息更新中，完成后将自动刷新结果",
                style = MaterialTheme.typography.bodySmall,
                color = palette.sub,
                modifier = Modifier.padding(top = 2.dp)
            )
        }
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
    AppRoute.TvDetail(
        fid, title, rawName, folder, dirFid, tmdbId, seasonNumber, posterUrl,
        if (accountId.isBlank()) "" else workId, resumeFid
    )
} else {
    AppRoute.MovieDetail(
        fid, title, rawName, folder, dirFid, tmdbId, posterUrl,
        if (accountId.isBlank()) "" else workId, resumeFid
    )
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
        Text(
            "继续观看",
            Modifier.semantics { heading() },
            style = MaterialTheme.typography.titleLarge,
            color = palette.ink
        )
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
    Text(
        item.title.ifBlank { item.rawName },
        color = QuarkTheme.palette.ink,
        style = MaterialTheme.typography.titleMedium,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis
    )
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

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LibraryCard(
    item: LibraryItemEntity,
    series: LibraryDisplayCard.TvSeriesGroup? = null,
    allowRemotePoster: Boolean = true,
    onOpen: () -> Unit,
    onLongPress: (() -> Unit)? = null
) {
    Column(
        Modifier.fillMaxWidth().combinedClickable(
            role = Role.Button,
            onClickLabel = "查看详情",
            onClick = onOpen,
            onLongClickLabel = if (onLongPress != null) "更多操作" else null,
            onLongClick = onLongPress
        )
    ) {
        Box {
            Poster(item, Modifier.fillMaxWidth(), allowRemotePoster = allowRemotePoster)
            val tv = item.mediaType == MediaType.TV
            val badge = when {
                series != null -> series.cardBadgeText
                tv -> item.actualEpisodeCount?.takeIf { it > 0 }?.let { "$it 集" }
                else -> item.rating?.takeIf { it.isNotBlank() }
            }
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
        val subtitle = if (series != null) {
            listOfNotNull(series.year, series.displayEpisodeCount?.let { "共 $it 集" }).joinToString(" · ")
        } else remember(item.rawName, item.seasonNumber, item.year, item.mediaType) { item.subtitle() }
        if (subtitle.isNotEmpty()) {
            Text(
                subtitle,
                Modifier.padding(top = 2.dp),
                style = MaterialTheme.typography.bodyMedium.tabular,
                color = QuarkTheme.palette.sub
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MovieCollectionCard(
    card: LibraryDisplayCard.MovieCollectionGroup,
    guest: Boolean,
    onOpen: () -> Unit,
    onLongPress: (() -> Unit)?
) {
    val collageItems = remember(card.movies, card.collagePosterUrls, guest) {
        val distinct = card.movies.distinctBy { movie ->
            val tid = movie.tmdbId?.trim()?.takeIf { it.isNotEmpty() && movie.tmdbMatched }
            if (tid != null) "tmdb:$tid" else "work:${movie.workId}"
        }.take(4)
        distinct.mapIndexed { idx, movie ->
            val url = if (guest) null else card.collagePosterUrls.getOrNull(idx)
            movie.workId to url
        }
    }
    Column(
        Modifier.fillMaxWidth().combinedClickable(
            role = Role.Button,
            onClickLabel = "查看合集",
            onClick = onOpen,
            onLongClickLabel = if (onLongPress != null) "合集操作" else null,
            onLongClick = onLongPress
        )
    ) {
        Box {
            CollectionPosterSurface(
                officialPosterUrl = card.posterUrl,
                allowOfficialPoster = card.allowRemoteCollectionPoster && !guest,
                collageItems = collageItems,
                fallbackSeed = card.collection.collectionId,
                showStackedTop = true,
                modifier = Modifier.fillMaxWidth()
            )
            Row(
                Modifier.align(Alignment.BottomEnd).padding(9.dp)
                    .background(Color(0xDB0C1124), RoundedCornerShape(7.dp))
                    .padding(horizontal = 7.dp, vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "合集 · ${card.distinctMovieCount} 部",
                    color = Color.White,
                    style = MaterialTheme.typography.labelMedium.tabular
                )
            }
        }
        Spacer(Modifier.height(9.dp))
        Text(
            card.collection.effectiveName,
            color = QuarkTheme.palette.ink,
            style = MaterialTheme.typography.titleMedium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        val subtitle = remember(card.year, card.rating) {
            listOfNotNull(card.year, card.rating?.let { "★ $it" }).joinToString("  ·  ")
        }
        if (subtitle.isNotEmpty()) {
            Text(
                subtitle,
                Modifier.padding(top = 2.dp),
                style = MaterialTheme.typography.bodyMedium.tabular,
                color = QuarkTheme.palette.sub
            )
        }
    }
}

@Composable
private fun MatchedCollectionsStrip(
    collections: List<LibraryDisplayCard.MovieCollectionGroup>,
    onOpen: (String) -> Unit
) {
    val palette = QuarkTheme.palette
    Column(Modifier.fillMaxWidth().padding(bottom = 6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            "匹配合集",
            Modifier.semantics { heading() },
            style = MaterialTheme.typography.titleMedium,
            color = palette.ink
        )
        LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            items(collections, key = { it.cardKey }) { group ->
                Surface(
                    onClick = { onOpen(group.collection.collectionId) },
                    shape = RoundedCornerShape(14.dp),
                    color = palette.tint,
                    border = BorderStroke(1.dp, palette.brand.copy(alpha = 0.25f))
                ) {
                    Row(
                        Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            group.collection.effectiveName,
                            style = MaterialTheme.typography.labelLarge,
                            color = palette.ink,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            "${group.distinctMovieCount} 部 ›",
                            style = MaterialTheme.typography.labelMedium.tabular,
                            color = palette.brand
                        )
                    }
                }
            }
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
    state: LibraryUiState,
    label: String,
    hasKeyword: Boolean,
    hasFilters: Boolean,
    refresh: () -> Unit,
    clearKeyword: () -> Unit,
    clearFilters: () -> Unit,
    showAll: () -> Unit,
    openSettings: () -> Unit,
    login: () -> Unit
) {
    val folder = state.folderName
    when {
        !state.hasCache && state.issue == Issue.SESSION -> EmptyMessage(
            QuarkIcons.User, "登录已失效", "请重新扫码登录后查看片库。", "重新登录", login
        )
        !state.hasCache && state.issue == Issue.MISSING -> {
            if (state.guest) EmptyMessage(
                QuarkIcons.Folder, "找不到「$folder」",
                "请确认网盘根目录中有这个文件夹。", "重新加载", refresh
            ) else EmptyMessage(
                QuarkIcons.Folder, "找不到「$folder」",
                "请确认网盘根目录中有这个文件夹，或在设置里添加媒体目录。", "管理媒体源", openSettings
            )
        }
        !state.hasCache && state.issue != null -> EmptyMessage(
            QuarkIcons.Error, "片库加载失败",
            "请检查网络连接。如果仍无法读取，请在设置里重新登录。", "重新加载", refresh
        )
        hasFilters -> EmptyMessage(
            icon = QuarkIcons.Search,
            title = "没有符合条件的影片",
            note = "尝试放宽筛选条件，或返回全部$label。",
            action = "清空筛选",
            onClick = clearFilters,
            secondaryAction = "显示全部",
            onSecondaryClick = showAll
        )
        hasKeyword -> EmptyMessage(
            icon = QuarkIcons.Search,
            title = "没有匹配的$label",
            note = if (state.guest) "当前只搜索了已载入的影片。" else "换个关键词，或试试片名中的几个字。",
            action = "清空搜索",
            onClick = clearKeyword,
            secondaryAction = if (!state.guest) "显示全部" else null,
            onSecondaryClick = if (!state.guest) showAll else null
        )
        else -> EmptyMessage(
            QuarkIcons.Folder, "还没有$label",
            if (folder.isBlank()) "在设置里添加夸克网盘影视目录，再刷新片库。"
            else "把${label}放入网盘的「$folder」目录，再刷新片库。",
            if (folder.isBlank() && !state.guest) "添加目录" else "刷新片库",
            if (folder.isBlank() && !state.guest) openSettings else refresh
        )
    }
}

@Composable
private fun EmptyMessage(
    icon: ImageVector,
    title: String,
    note: String,
    action: String,
    onClick: () -> Unit,
    secondaryAction: String? = null,
    onSecondaryClick: (() -> Unit)? = null
) {
    val palette = QuarkTheme.palette
    Box(polite.fillMaxWidth().padding(horizontal = 16.dp, vertical = 32.dp), contentAlignment = Alignment.Center) {
        Column(
            Modifier.widthIn(max = 380.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Box(Modifier.size(76.dp).background(palette.tint, CircleShape), contentAlignment = Alignment.Center) {
                Icon(icon, null, Modifier.size(38.dp), tint = palette.brand)
            }
            Text(
                title,
                Modifier.semantics { heading() },
                style = MaterialTheme.typography.titleLarge,
                textAlign = TextAlign.Center,
                color = palette.ink
            )
            Text(note, style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center, color = palette.sub)
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                FilledTonalButton(
                    onClick = onClick,
                    modifier = Modifier.heightIn(min = QuarkSpacing.MinTouchTarget),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = palette.tint,
                        contentColor = palette.brand
                    )
                ) { Text(action) }
                if (secondaryAction != null && onSecondaryClick != null) {
                    OutlinedButton(
                        onClick = onSecondaryClick,
                        modifier = Modifier.heightIn(min = QuarkSpacing.MinTouchTarget)
                    ) { Text(secondaryAction) }
                }
            }
        }
    }
}
