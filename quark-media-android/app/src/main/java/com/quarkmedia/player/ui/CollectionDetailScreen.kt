package com.quarkmedia.player.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.media3.common.util.UnstableApi
import coil.compose.AsyncImage
import com.quarkmedia.player.data.local.*
import com.quarkmedia.player.data.tmdb.TmdbCollectionDetailResult
import com.quarkmedia.player.data.tmdb.TmdbNameParser
import com.quarkmedia.player.domain.*
import com.quarkmedia.player.ui.theme.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class CollectionMovieSort(val label: String) {
    YEAR_ASC("上映时间升序"),
    YEAR_DESC("上映时间降序"),
    RATING_DESC("评分最高")
}

internal data class CollectionDetailUiState(
    val loaded: Boolean = false,
    val collection: CollectionRecord? = null,
    val movies: List<LibraryItemEntity> = emptyList(),
    val distinctMovieCount: Int = 0,
    val watchedMovieCount: Int = 0,
    val completedWorkIds: Set<String> = emptySet(),
    val continueTarget: Pair<LibraryItemEntity, String?>? = null,
    val hasResumeProgress: Boolean = false,
    val sort: CollectionMovieSort = CollectionMovieSort.YEAR_ASC,
    val onlineAllowedSourceKeys: Set<String> = emptySet(),
    val allowRemoteCollectionPoster: Boolean = false,
    val collageItems: List<Pair<String, String?>> = emptyList(),
    val allActiveMovies: List<LibraryItemEntity> = emptyList()
)

@UnstableApi
internal class CollectionDetailViewModel(
    private val sessionModel: AppSessionViewModel,
    private val collectionId: String,
    snapshot: ActiveSessionState
) : ViewModel() {
    private val scope = requireNotNull(snapshot.scope)
    private val store = sessionModel.accountStore
    private val sortFlow = MutableStateFlow(CollectionMovieSort.YEAR_ASC)
    private val state = MutableStateFlow(CollectionDetailUiState())
    val uiState: StateFlow<CollectionDetailUiState> = state.asStateFlow()
    private var fetchedDetailOnce = false

    init {
        viewModelScope.launch {
            combine(
                store.observeCollections(scope),
                store.observeActiveWorks(scope, MediaType.MOVIE),
                store.observeMediaSources(scope),
                sortFlow
            ) { collections, allMovies, sources, sort ->
                Quad(collections, allMovies, sources, sort)
            }.collectLatest { (collections, allMovies, sources, sort) ->
                if (!store.isCurrent(scope)) return@collectLatest
                val collectionsById = collections.associate { it.collectionId to it.toCollectionRecord() }
                val record = collectionsById[collectionId]
                val onlineAllowed = sources
                    .filter { it.enabled && it.onlineMetadataEnabled }
                    .mapTo(hashSetOf()) { it.sourceKey }
                val rawMembers = allMovies.filter { movie ->
                    LibraryGroupingEngine.effectiveCollectionId(
                        movie, movie.toGroupingHints(), collectionsById
                    ) == collectionId
                }
                val ordered = sortMovies(rawMembers, sort)
                val chronological = rawMembers.sortedWith(LibraryGroupingEngine.collectionMovieOrder)
                val distinctCount = LibraryGroupingEngine.countDistinctMovies(rawMembers)
                val workIds = rawMembers.map { it.workId }
                val (completedIds, latestProgress) = if (workIds.isEmpty()) {
                    emptySet<String>() to emptyMap<String, WatchProgressEntity>()
                } else {
                    withContext(Dispatchers.IO) {
                        val done = store.resolveCompletedMainWorkIds(scope, workIds)
                        val latest = store.resolveLatestProgressByWorkIds(scope, workIds)
                        done to latest
                    }
                }
                if (!store.isCurrent(scope)) return@collectLatest
                val watchedCount = LibraryGroupingEngine.countWatchedMoviesInCollection(rawMembers, completedIds)
                val resumeCandidate = rawMembers.mapNotNull { movie ->
                    val rec = latestProgress[movie.workId] ?: return@mapNotNull null
                    if (rec.completed) null else movie to rec
                }.maxByOrNull { it.second.lastWatchedAt }
                val firstUnwatched = chronological.firstOrNull { it.workId !in completedIds }
                val continueTarget = when {
                    resumeCandidate != null -> resumeCandidate.first to resumeCandidate.second.fileFid
                    firstUnwatched != null -> firstUnwatched to null
                    chronological.isNotEmpty() -> chronological.first() to null
                    else -> null
                }
                val hasOnlineOfficialMember = record?.sourceType == CollectionSourceType.TMDB &&
                    chronological.any { movie ->
                        movie.collectionOverride == CollectionOverrideMode.INHERIT &&
                            movie.sourceKey in onlineAllowed
                    }
                val allowOfficialPoster = hasOnlineOfficialMember && !record?.posterUrl.isNullOrBlank()
                val collageItems = chronological.distinctBy { movie ->
                    val tid = movie.tmdbId?.trim()?.takeIf { it.isNotEmpty() && movie.tmdbMatched }
                    if (tid != null) "tmdb:$tid" else "work:${movie.workId}"
                }.take(4).map { movie ->
                    val url = if (movie.sourceKey in onlineAllowed) movie.posterUrl?.takeIf { it.isNotBlank() } else null
                    movie.workId to url
                }

                state.value = CollectionDetailUiState(
                    loaded = true,
                    collection = record,
                    movies = ordered,
                    distinctMovieCount = distinctCount,
                    watchedMovieCount = watchedCount,
                    completedWorkIds = completedIds,
                    continueTarget = continueTarget,
                    hasResumeProgress = resumeCandidate != null,
                    sort = sort,
                    onlineAllowedSourceKeys = onlineAllowed,
                    allowRemoteCollectionPoster = allowOfficialPoster,
                    collageItems = collageItems,
                    allActiveMovies = allMovies
                )

                if (!fetchedDetailOnce && record != null &&
                    record.sourceType == CollectionSourceType.TMDB &&
                    record.metaStatus == MetaEnrichStatus.PENDING &&
                    distinctCount >= 2 &&
                    hasOnlineOfficialMember
                ) {
                    fetchedDetailOnce = true
                    launch(Dispatchers.IO) {
                        fetchOfficialDetail(record)
                    }
                }
            }
        }
    }

    private suspend fun fetchOfficialDetail(record: CollectionRecord) {
        try {
            when (val res = sessionModel.tmdbClient.fetchCollectionDetail(record.collectionId)) {
                is TmdbCollectionDetailResult.Loaded -> {
                    if (!store.isCurrent(scope)) return
                    val d = res.detail
                    store.upsertOfficialCollection(
                        scope = scope,
                        collectionId = record.collectionId,
                        name = d.name,
                        posterUrl = d.posterUrl,
                        backdropUrl = d.backdropUrl,
                        overview = d.overview,
                        metaStatus = MetaEnrichStatus.COMPLETE,
                        nowMs = System.currentTimeMillis()
                    )
                }
                TmdbCollectionDetailResult.NotFound -> {
                    if (!store.isCurrent(scope)) return
                    store.upsertOfficialCollection(
                        scope = scope,
                        collectionId = record.collectionId,
                        name = record.name,
                        posterUrl = record.posterUrl,
                        backdropUrl = record.backdropUrl,
                        overview = record.overview,
                        metaStatus = MetaEnrichStatus.MISSING,
                        nowMs = System.currentTimeMillis()
                    )
                }
                TmdbCollectionDetailResult.TransientError,
                TmdbCollectionDetailResult.SkippedNoToken -> Unit
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Keep cached collection summary if network detail lookup fails.
        }
    }

    fun setSort(sort: CollectionMovieSort) {
        sortFlow.value = sort
    }

    fun rename(displayNameOverride: String?) {
        viewModelScope.launch(Dispatchers.IO) {
            store.renameCollection(scope, collectionId, displayNameOverride)
        }
    }

    fun setCollapsed(collapsed: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            store.setCollectionCollapsed(scope, collectionId, collapsed)
        }
    }

    fun removeMovieFromCollection(work: LibraryItemEntity) {
        val record = state.value.collection ?: return
        viewModelScope.launch(Dispatchers.IO) {
            if (record.sourceType == CollectionSourceType.MANUAL) {
                store.setMovieCollectionOverride(scope, work.workId, CollectionOverrideMode.INHERIT, null)
            } else {
                store.setMovieCollectionOverride(scope, work.workId, CollectionOverrideMode.EXCLUDE, null)
            }
        }
    }

    fun addMoviesToCustomCollection(workIds: Collection<String>) {
        val record = state.value.collection ?: return
        if (record.sourceType != CollectionSourceType.MANUAL) return
        viewModelScope.launch(Dispatchers.IO) {
            for (wid in workIds.distinct()) {
                store.setMovieCollectionOverride(scope, wid, CollectionOverrideMode.ASSIGN, collectionId)
            }
        }
    }

    fun dissolveCustomCollection(onDone: (Boolean) -> Unit) {
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) {
                store.dissolveCustomCollection(scope, collectionId)
            }
            onDone(ok)
        }
    }

    private fun sortMovies(items: List<LibraryItemEntity>, sort: CollectionMovieSort): List<LibraryItemEntity> {
        return when (sort) {
            CollectionMovieSort.YEAR_ASC -> items.sortedWith(LibraryGroupingEngine.collectionMovieOrder)
            CollectionMovieSort.YEAR_DESC -> items.sortedWith(
                compareBy<LibraryItemEntity> { it.year?.take(4)?.toIntOrNull() == null }
                    .thenByDescending { it.year?.take(4)?.toIntOrNull() ?: Int.MIN_VALUE }
                    .thenBy { it.title.ifBlank { it.rawName } }
                    .thenBy { it.workId }
            )
            CollectionMovieSort.RATING_DESC -> items.sortedWith(
                compareBy<LibraryItemEntity> { it.rating?.toDoubleOrNull() == null }
                    .thenByDescending { it.rating?.toDoubleOrNull() ?: Double.NEGATIVE_INFINITY }
                    .thenBy { it.title.ifBlank { it.rawName } }
                    .thenBy { it.workId }
            )
        }
    }

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)
}

@UnstableApi
@Composable
internal fun CollectionDetailScreen(
    sessionModel: AppSessionViewModel,
    collectionId: String,
    goBack: () -> Unit,
    openMovie: (AppRoute.MovieDetail) -> Unit
) {
    val snapshot by sessionModel.activeSessionState.collectAsStateWithLifecycle()
    val session = snapshot.scope ?: return
    val model = viewModel<CollectionDetailViewModel>(
        key = "collection_${session.generation}_$collectionId",
        factory = remember(sessionModel, session.generation, collectionId) {
            viewModelFactory { initializer { CollectionDetailViewModel(sessionModel, collectionId, snapshot) } }
        }
    )
    val ui by model.uiState.collectAsStateWithLifecycle()
    val palette = QuarkTheme.palette
    BackHandler(onBack = goBack)

    val savedPos = remember(session.generation, collectionId) {
        sessionModel.collectionScrollPositions[collectionId] ?: (0 to 0)
    }
    val listState = rememberLazyListState(savedPos.first, savedPos.second)
    DisposableEffect(listState, collectionId) {
        onDispose {
            sessionModel.collectionScrollPositions[collectionId] =
                listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset
        }
    }

    var menuExpanded by remember { mutableStateOf(false) }
    var sortMenuExpanded by remember { mutableStateOf(false) }
    var renameOpen by remember { mutableStateOf(false) }
    var addMoviesOpen by remember { mutableStateOf(false) }
    var dissolveConfirm by remember { mutableStateOf(false) }

    val collection = ui.collection
    val isManual = collection?.sourceType == CollectionSourceType.MANUAL

    Surface(Modifier.fillMaxSize(), color = palette.paper) {
        BoxWithConstraints(
            Modifier.fillMaxSize().windowInsetsPadding(QuarkInsets.SafeDrawing),
            contentAlignment = Alignment.TopCenter
        ) {
            val padding = QuarkSpacing.horizontalPadding(maxWidth)
            Column(
                Modifier
                    .widthIn(max = AdaptiveLayout.LibraryMaxContentWidth)
                    .fillMaxSize()
            ) {
                // Top bar
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 56.dp)
                        .padding(horizontal = (padding - 10.dp).coerceAtLeast(4.dp)),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = goBack, modifier = Modifier.size(QuarkSpacing.MinTouchTarget)) {
                        Icon(QuarkIcons.Back, "返回电影片库", tint = palette.ink)
                    }
                    Text(
                        text = collection?.effectiveName ?: "合集详情",
                        modifier = Modifier.weight(1f).semantics { heading() },
                        style = MaterialTheme.typography.titleLarge,
                        color = palette.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (collection != null) {
                        KinoMenuBox(
                            expanded = menuExpanded,
                            onDismissRequest = { menuExpanded = false },
                            menuContent = {
                                DropdownMenuItem(
                                    text = { Text("重命名合集") },
                                    onClick = { menuExpanded = false; renameOpen = true }
                                )
                                DropdownMenuItem(
                                    text = { Text(if (collection.collapsed) "在电影墙展开显示" else "在电影墙折叠显示") },
                                    onClick = {
                                        menuExpanded = false
                                        model.setCollapsed(!collection.collapsed)
                                    }
                                )
                                if (isManual) {
                                    DropdownMenuItem(
                                        text = { Text("添加电影到此合集") },
                                        onClick = { menuExpanded = false; addMoviesOpen = true }
                                    )
                                    HorizontalDivider()
                                    DropdownMenuItem(
                                        text = { Text("解散自定义合集", color = palette.alert) },
                                        onClick = { menuExpanded = false; dissolveConfirm = true }
                                    )
                                }
                            }
                        ) {
                            TextButton(onClick = { menuExpanded = true }) {
                                Text("更多", color = palette.ink)
                            }
                        }
                    }
                }
                HorizontalDivider(thickness = 0.5.dp, color = palette.rule)

                if (!ui.loaded) {
                    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                } else if (collection == null) {
                    Box(Modifier.weight(1f).fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Text("该合集已不存在或已解散", style = MaterialTheme.typography.titleMedium, color = palette.ink)
                            FilledTonalButton(onClick = goBack) { Text("返回电影片库") }
                        }
                    }
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        contentPadding = PaddingValues(horizontal = padding, vertical = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        item(key = "header") {
                            CollectionHeaderCard(
                                collection = collection,
                                ui = ui,
                                onContinue = {
                                    val (movie, resumeFid) = ui.continueTarget ?: return@CollectionHeaderCard
                                    val detail = (movie.detail(resumeFid) as AppRoute.MovieDetail)
                                        .copy(sourceCollectionId = collectionId)
                                    openMovie(detail)
                                }
                            )
                        }
                        item(key = "list_bar") {
                            Row(
                                Modifier.fillMaxWidth().padding(top = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    "合集影片",
                                    Modifier.semantics { heading() },
                                    style = MaterialTheme.typography.titleLarge,
                                    color = palette.ink
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    "${ui.distinctMovieCount} 部",
                                    Modifier.weight(1f),
                                    style = MaterialTheme.typography.bodyMedium.tabular,
                                    color = palette.sub
                                )
                                if (isManual) {
                                    TextButton(onClick = { addMoviesOpen = true }) {
                                        Text("+ 添加电影", color = palette.brand)
                                    }
                                }
                                KinoMenuBox(
                                    expanded = sortMenuExpanded,
                                    onDismissRequest = { sortMenuExpanded = false },
                                    menuContent = {
                                        CollectionMovieSort.entries.forEach { option ->
                                            DropdownMenuItem(
                                                text = {
                                                    Text(
                                                        option.label,
                                                        fontWeight = if (option == ui.sort) FontWeight.Bold else FontWeight.Normal,
                                                        color = if (option == ui.sort) palette.brand else palette.ink
                                                    )
                                                },
                                                trailingIcon = if (option == ui.sort) {
                                                    { Icon(QuarkIcons.Check, null, Modifier.size(16.dp), tint = palette.brand) }
                                                } else null,
                                                onClick = {
                                                    sortMenuExpanded = false
                                                    model.setSort(option)
                                                }
                                            )
                                        }
                                    }
                                ) {
                                    TextButton(onClick = { sortMenuExpanded = true }) {
                                        Text(ui.sort.label, style = MaterialTheme.typography.labelLarge, color = palette.ink)
                                        Spacer(Modifier.width(4.dp))
                                        Icon(QuarkIcons.Down, "切换排序", Modifier.size(16.dp), tint = palette.sub)
                                    }
                                }
                            }
                        }
                        if (ui.movies.isEmpty()) {
                            item(key = "empty") {
                                Surface(
                                    Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(16.dp),
                                    color = palette.card
                                ) {
                                    Column(
                                        Modifier.fillMaxWidth().padding(24.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        Text("合集中暂无活跃电影", style = MaterialTheme.typography.titleMedium, color = palette.ink)
                                        Text(
                                            if (isManual) "点击「添加电影」将片库中的电影移入此自定义合集。"
                                            else "对应来源已停用或电影已移出，可在电影片库重新整理。",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = palette.sub
                                        )
                                    }
                                }
                            }
                        } else {
                            items(ui.movies, key = { it.workId }) { movie ->
                                CollectionMovieRow(
                                    movie = movie,
                                    watched = movie.workId in ui.completedWorkIds,
                                    allowRemotePoster = movie.sourceKey in ui.onlineAllowedSourceKeys,
                                    onOpen = {
                                        val detail = (movie.detail() as AppRoute.MovieDetail)
                                            .copy(sourceCollectionId = collectionId)
                                        openMovie(detail)
                                    },
                                    onRemove = { model.removeMovieFromCollection(movie) }
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (renameOpen && collection != null) {
        RenameCollectionDialog(
            collection = collection,
            onDismiss = { renameOpen = false },
            onSave = { alias ->
                renameOpen = false
                model.rename(alias)
            }
        )
    }

    if (addMoviesOpen && collection != null && isManual) {
        val existingIds = remember(ui.movies) { ui.movies.mapTo(hashSetOf()) { it.workId } }
        AddMoviesToCollectionDialog(
            collectionName = collection.effectiveName,
            candidates = ui.allActiveMovies.filter { it.workId !in existingIds },
            onDismiss = { addMoviesOpen = false },
            onConfirm = { picked ->
                addMoviesOpen = false
                if (picked.isNotEmpty()) model.addMoviesToCustomCollection(picked)
            }
        )
    }

    if (dissolveConfirm && collection != null && isManual) {
        AlertDialog(
            onDismissRequest = { dissolveConfirm = false },
            title = { Text("解散自定义合集「${collection.effectiveName}」？") },
            text = {
                Text("解散仅删除自定义合集本身，不会删除任何影片或观看进度；曾属于官方 TMDB 系列的电影将自动恢复原官方合集归属。")
            },
            confirmButton = {
                TextButton(onClick = {
                    dissolveConfirm = false
                    model.dissolveCustomCollection { ok -> if (ok) goBack() }
                }) { Text("解散", color = palette.alert) }
            },
            dismissButton = {
                TextButton(onClick = { dissolveConfirm = false }) { Text("取消") }
            }
        )
    }
}

@Composable
private fun CollectionHeaderCard(
    collection: CollectionRecord,
    ui: CollectionDetailUiState,
    onContinue: () -> Unit
) {
    val palette = QuarkTheme.palette
    val overview = collection.overview?.trim().orEmpty()
    var overviewExpanded by rememberSaveable(collection.collectionId) { mutableStateOf(false) }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = palette.card,
        border = BorderStroke(0.5.dp, palette.rule)
    ) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.Top
            ) {
                CollectionPosterSurface(
                    officialPosterUrl = collection.posterUrl,
                    allowOfficialPoster = ui.allowRemoteCollectionPoster,
                    collageItems = ui.collageItems,
                    fallbackSeed = collection.collectionId,
                    showStackedTop = false,
                    modifier = Modifier.width(104.dp)
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Box(
                            Modifier
                                .background(palette.tint, RoundedCornerShape(6.dp))
                                .padding(horizontal = 7.dp, vertical = 2.dp)
                        ) {
                            Text(
                                if (collection.sourceType == CollectionSourceType.MANUAL) "自定义合集" else "系列合集",
                                style = MaterialTheme.typography.labelSmall,
                                color = palette.brand
                            )
                        }
                        if (!collection.collapsed) {
                            Box(
                                Modifier
                                    .background(palette.well, RoundedCornerShape(6.dp))
                                    .padding(horizontal = 7.dp, vertical = 2.dp)
                            ) {
                                Text("已在片库展开", style = MaterialTheme.typography.labelSmall, color = palette.sub)
                            }
                        }
                    }
                    Text(
                        collection.effectiveName,
                        style = MaterialTheme.typography.headlineSmall,
                        color = palette.ink,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        "共 ${ui.distinctMovieCount} 部 · 已看 ${ui.watchedMovieCount} 部",
                        style = MaterialTheme.typography.bodyMedium.tabular,
                        color = palette.sub
                    )
                    ui.continueTarget?.let { (target, _) ->
                        Button(
                            onClick = onContinue,
                            shape = RoundedCornerShape(22.dp),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                            modifier = Modifier.heightIn(min = 42.dp)
                        ) {
                            Icon(QuarkIcons.Play, null, Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                if (ui.hasResumeProgress) "继续观看 · ${target.title.ifBlank { target.rawName }}"
                                else "从第一部开始",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
            if (overview.isNotEmpty()) {
                val collapsible = overview.length > 72
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        overview,
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.sub,
                        maxLines = if (collapsible && !overviewExpanded) 3 else Int.MAX_VALUE,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (collapsible) {
                        TextButton(
                            onClick = { overviewExpanded = !overviewExpanded },
                            contentPadding = PaddingValues(0.dp)
                        ) {
                            Text(if (overviewExpanded) "收起简介" else "展开简介")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CollectionMovieRow(
    movie: LibraryItemEntity,
    watched: Boolean,
    allowRemotePoster: Boolean,
    onOpen: () -> Unit,
    onRemove: () -> Unit
) {
    val palette = QuarkTheme.palette
    var menuOpen by remember(movie.workId) { mutableStateOf(false) }
    val posterShape = RoundedCornerShape(10.dp)
    val fallback = painterResource(FallbackPosters.forFid(movie.workId))
    val imageModel = remember(movie.posterUrl, allowRemotePoster) {
        if (allowRemotePoster) TmdbNameParser.resolveImageUrl(movie.posterUrl) else null
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = palette.card,
        border = BorderStroke(0.5.dp, palette.rule)
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .clickable(role = Role.Button, onClick = onOpen)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            AsyncImage(
                model = imageModel,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .width(54.dp)
                    .aspectRatio(2f / 3f)
                    .clip(posterShape)
                    .border(0.5.dp, palette.posterBorder, posterShape),
                placeholder = fallback,
                error = fallback,
                fallback = fallback
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    movie.title.ifBlank { movie.rawName },
                    style = MaterialTheme.typography.titleMedium,
                    color = palette.ink,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    movie.year?.takeIf { it.isNotBlank() }?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall.tabular, color = palette.sub)
                    }
                    movie.rating?.takeIf { it.isNotBlank() }?.let { score ->
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                            Icon(QuarkIcons.Star, null, Modifier.size(13.dp), tint = palette.gold)
                            Text(score, style = MaterialTheme.typography.bodySmall.tabular, color = palette.gold)
                        }
                    }
                    if (watched) {
                        Box(
                            Modifier
                                .background(palette.tint, RoundedCornerShape(6.dp))
                                .padding(horizontal = 6.dp, vertical = 1.dp)
                        ) {
                            Text("已看完", style = MaterialTheme.typography.labelSmall, color = palette.brand)
                        }
                    }
                }
            }
            KinoMenuBox(
                expanded = menuOpen,
                onDismissRequest = { menuOpen = false },
                menuContent = {
                    DropdownMenuItem(
                        text = { Text("移出此合集") },
                        onClick = { menuOpen = false; onRemove() }
                    )
                }
            ) {
                TextButton(
                    onClick = { menuOpen = true },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                ) {
                    Text("管理", style = MaterialTheme.typography.labelMedium, color = palette.sub)
                }
            }
        }
    }
}

/**
 * Renders either the official collection poster (when permitted by online allowlist) or a 2x2 collage
 * respecting per-member online allowlist (offline members always render local fallback artwork).
 */
@Composable
internal fun CollectionPosterSurface(
    officialPosterUrl: String?,
    allowOfficialPoster: Boolean,
    collageItems: List<Pair<String, String?>>,
    fallbackSeed: String,
    showStackedTop: Boolean,
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 15.dp
) {
    val palette = QuarkTheme.palette
    val shape = RoundedCornerShape(cornerRadius)
    Column(modifier = modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        if (showStackedTop) {
            Box(
                Modifier
                    .fillMaxWidth(0.78f)
                    .height(4.dp)
                    .clip(RoundedCornerShape(topStart = 8.dp, topEnd = 8.dp))
                    .background(palette.rule.copy(alpha = 0.55f))
            )
            Spacer(Modifier.height(2.dp))
            Box(
                Modifier
                    .fillMaxWidth(0.90f)
                    .height(4.dp)
                    .clip(RoundedCornerShape(topStart = 9.dp, topEnd = 9.dp))
                    .background(palette.rule.copy(alpha = 0.85f))
            )
            Spacer(Modifier.height(2.dp))
        }
        val officialModel = remember(officialPosterUrl, allowOfficialPoster) {
            if (allowOfficialPoster && !officialPosterUrl.isNullOrBlank()) {
                TmdbNameParser.resolveImageUrl(officialPosterUrl)
            } else null
        }
        if (officialModel != null) {
            val fallback = painterResource(FallbackPosters.forFid(fallbackSeed))
            AsyncImage(
                model = officialModel,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(2f / 3f)
                    .clip(shape)
                    .border(0.5.dp, palette.posterBorder, shape),
                placeholder = fallback,
                error = fallback,
                fallback = fallback
            )
        } else {
            Box(
                Modifier
                    .fillMaxWidth()
                    .aspectRatio(2f / 3f)
                    .clip(shape)
                    .background(palette.well)
                    .border(0.5.dp, palette.posterBorder, shape)
            ) {
                val slots = List(4) { idx ->
                    collageItems.getOrNull(idx) ?: ("${fallbackSeed}_$idx" to null)
                }
                Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(1.5.dp)) {
                    Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(1.5.dp)) {
                        CollageCell(slots[0].first, slots[0].second, Modifier.weight(1f).fillMaxHeight())
                        CollageCell(slots[1].first, slots[1].second, Modifier.weight(1f).fillMaxHeight())
                    }
                    Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(1.5.dp)) {
                        CollageCell(slots[2].first, slots[2].second, Modifier.weight(1f).fillMaxHeight())
                        CollageCell(slots[3].first, slots[3].second, Modifier.weight(1f).fillMaxHeight())
                    }
                }
            }
        }
    }
}

@Composable
private fun CollageCell(seed: String, remoteUrl: String?, modifier: Modifier) {
    val fallback = painterResource(FallbackPosters.forFid(seed))
    val model = remember(remoteUrl) { remoteUrl?.let { TmdbNameParser.resolveImageUrl(it) } }
    AsyncImage(
        model = model,
        contentDescription = null,
        contentScale = ContentScale.Crop,
        modifier = modifier,
        placeholder = fallback,
        error = fallback,
        fallback = fallback
    )
}

@Composable
internal fun MovieCollectionAssignDialog(
    movieTitle: String,
    currentOverride: String,
    currentCustomCollectionId: String?,
    tmdbCollectionName: String?,
    manualCollections: List<CollectionRecord>,
    onSelectInherit: () -> Unit,
    onSelectExclude: () -> Unit,
    onAssignManual: (String) -> Unit,
    onCreateAndAssign: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val palette = QuarkTheme.palette
    var newName by remember { mutableStateOf("") }
    var creating by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text("管理合集归属", maxLines = 1, overflow = TextOverflow.Ellipsis)
        },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    movieTitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.sub,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                HorizontalDivider(color = palette.rule)
                val inheritSelected = currentOverride == CollectionOverrideMode.INHERIT
                AssignOptionRow(
                    label = if (!tmdbCollectionName.isNullOrBlank()) "自动归属（$tmdbCollectionName）"
                    else "自动归属（跟随 TMDB 系列）",
                    selected = inheritSelected,
                    onClick = { onSelectInherit(); onDismiss() }
                )
                AssignOptionRow(
                    label = "强制独立展示（不折叠进合集）",
                    selected = currentOverride == CollectionOverrideMode.EXCLUDE,
                    onClick = { onSelectExclude(); onDismiss() }
                )
                if (manualCollections.isNotEmpty()) {
                    HorizontalDivider(color = palette.rule)
                    Text("自定义合集", style = MaterialTheme.typography.labelMedium, color = palette.sub)
                    manualCollections.forEach { col ->
                        val selected = currentOverride == CollectionOverrideMode.ASSIGN &&
                            currentCustomCollectionId == col.collectionId
                        AssignOptionRow(
                            label = col.effectiveName,
                            selected = selected,
                            onClick = { onAssignManual(col.collectionId); onDismiss() }
                        )
                    }
                }
                HorizontalDivider(color = palette.rule)
                if (creating) {
                    OutlinedTextField(
                        value = newName,
                        onValueChange = { newName = it.take(40) },
                        singleLine = true,
                        label = { Text("新建自定义合集名称") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = { creating = false; newName = "" }) { Text("取消") }
                        Button(
                            enabled = newName.trim().isNotEmpty(),
                            onClick = {
                                val trimmed = newName.trim()
                                onCreateAndAssign(trimmed)
                                onDismiss()
                            }
                        ) { Text("创建并移入") }
                    }
                } else {
                    OutlinedButton(
                        onClick = { creating = true },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("+ 新建自定义合集并移入") }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        }
    )
}

@Composable
private fun AssignOptionRow(label: String, selected: Boolean, onClick: () -> Unit) {
    val palette = QuarkTheme.palette
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(if (selected) palette.tint else Color.Transparent)
            .clickable(role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            label,
            Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium,
            color = if (selected) palette.brand else palette.ink,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        if (selected) {
            Icon(QuarkIcons.Check, null, Modifier.size(18.dp), tint = palette.brand)
        }
    }
}

@Composable
internal fun ManageCollectionsDialog(
    collections: List<CollectionRecord>,
    movies: List<LibraryItemEntity>,
    onOpenCollection: ((String) -> Unit)?,
    onCreateCustom: (String) -> Unit,
    onRename: (String, String?) -> Unit,
    onSetCollapsed: (String, Boolean) -> Unit,
    onDissolveCustom: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val palette = QuarkTheme.palette
    val byId = remember(collections) { collections.associateBy { it.collectionId } }
    val countsById = remember(collections, movies) {
        val grouped = mutableMapOf<String, MutableList<LibraryItemEntity>>()
        for (movie in movies) {
            val cid = LibraryGroupingEngine.effectiveCollectionId(movie, movie.toGroupingHints(), byId) ?: continue
            grouped.getOrPut(cid) { mutableListOf() }.add(movie)
        }
        grouped.mapValues { LibraryGroupingEngine.countDistinctMovies(it.value) }
    }
    var creating by remember { mutableStateOf(false) }
    var newName by remember { mutableStateOf("") }
    var renameTarget by remember { mutableStateOf<CollectionRecord?>(null) }
    var dissolveTarget by remember { mutableStateOf<CollectionRecord?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("管理电影合集") },
        text = {
            Column(
                Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (creating) {
                    OutlinedTextField(
                        value = newName,
                        onValueChange = { newName = it.take(40) },
                        singleLine = true,
                        label = { Text("自定义合集名称") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = { creating = false; newName = "" }) { Text("取消") }
                        Button(
                            enabled = newName.trim().isNotEmpty(),
                            onClick = {
                                onCreateCustom(newName.trim())
                                newName = ""
                                creating = false
                            }
                        ) { Text("创建") }
                    }
                } else {
                    FilledTonalButton(
                        onClick = { creating = true },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("+ 新建自定义合集") }
                }

                if (collections.isEmpty()) {
                    Text(
                        "当前还没有已识别或自定义的电影合集。影片完成 TMDB 识别后将自动生成系列合集，也可以在此新建自定义合集。",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.sub
                    )
                } else {
                    collections.forEach { col ->
                        val count = countsById[col.collectionId] ?: 0
                        val manual = col.sourceType == CollectionSourceType.MANUAL
                        Surface(
                            Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            color = palette.well
                        ) {
                            Column(
                                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            col.effectiveName,
                                            style = MaterialTheme.typography.titleSmall,
                                            color = palette.ink,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            "${if (manual) "自定义" else "TMDB"} · $count 部 · ${if (col.collapsed) "片库折叠" else "片库展开"}",
                                            style = MaterialTheme.typography.bodySmall.tabular,
                                            color = palette.sub
                                        )
                                    }
                                    Switch(
                                        checked = col.collapsed,
                                        onCheckedChange = { onSetCollapsed(col.collectionId, it) }
                                    )
                                }
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.End
                                ) {
                                    if (onOpenCollection != null) {
                                        TextButton(
                                            onClick = { onDismiss(); onOpenCollection(col.collectionId) },
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                        ) { Text("查看") }
                                    }
                                    TextButton(
                                        onClick = { renameTarget = col },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                    ) { Text("改名") }
                                    if (manual) {
                                        TextButton(
                                            onClick = { dissolveTarget = col },
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                        ) { Text("解散", color = palette.alert) }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("完成") }
        }
    )

    renameTarget?.let { target ->
        RenameCollectionDialog(
            collection = target,
            onDismiss = { renameTarget = null },
            onSave = { alias ->
                renameTarget = null
                onRename(target.collectionId, alias)
            }
        )
    }

    dissolveTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { dissolveTarget = null },
            title = { Text("解散「${target.effectiveName}」？") },
            text = { Text("仅删除自定义合集，完整保留影片与观看进度，并自动恢复原官方合集归属。") },
            confirmButton = {
                TextButton(onClick = {
                    dissolveTarget = null
                    onDissolveCustom(target.collectionId)
                }) { Text("解散", color = palette.alert) }
            },
            dismissButton = {
                TextButton(onClick = { dissolveTarget = null }) { Text("取消") }
            }
        )
    }
}

@Composable
internal fun RenameCollectionDialog(
    collection: CollectionRecord,
    onDismiss: () -> Unit,
    onSave: (String?) -> Unit
) {
    var input by remember(collection.collectionId) { mutableStateOf(collection.effectiveName) }
    val isTmdb = collection.sourceType == CollectionSourceType.TMDB
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("重命名合集") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it.take(40) },
                    singleLine = true,
                    label = { Text("显示名称") },
                    modifier = Modifier.fillMaxWidth()
                )
                if (isTmdb && !collection.displayNameOverride.isNullOrBlank()) {
                    TextButton(
                        onClick = { onSave(null) },
                        contentPadding = PaddingValues(0.dp)
                    ) { Text("恢复默认名称（${collection.name}）") }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = input.trim().isNotEmpty(),
                onClick = {
                    val trimmed = input.trim()
                    onSave(if (trimmed == collection.name) null else trimmed)
                }
            ) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

@Composable
private fun AddMoviesToCollectionDialog(
    collectionName: String,
    candidates: List<LibraryItemEntity>,
    onDismiss: () -> Unit,
    onConfirm: (List<String>) -> Unit
) {
    val palette = QuarkTheme.palette
    val selected = remember { mutableStateMapOf<String, Boolean>() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("添加电影到「$collectionName」") },
        text = {
            if (candidates.isEmpty()) {
                Text("片库中的全部电影均已在此合集中。", style = MaterialTheme.typography.bodyMedium, color = palette.sub)
            } else {
                Column(
                    Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    candidates.forEach { movie ->
                        val checked = selected[movie.workId] == true
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { selected[movie.workId] = !checked }
                                .padding(horizontal = 6.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(
                                checked = checked,
                                onCheckedChange = { selected[movie.workId] = it }
                            )
                            Spacer(Modifier.width(6.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    movie.title.ifBlank { movie.rawName },
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = palette.ink,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                movie.year?.takeIf { it.isNotBlank() }?.let {
                                    Text(it, style = MaterialTheme.typography.bodySmall.tabular, color = palette.sub)
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            val picked = selected.filterValues { it }.keys.toList()
            TextButton(
                enabled = picked.isNotEmpty(),
                onClick = { onConfirm(picked) }
            ) { Text("添加 (${picked.size})") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}
