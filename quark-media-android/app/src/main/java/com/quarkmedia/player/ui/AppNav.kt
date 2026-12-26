package com.quarkmedia.player.ui

import android.app.Application
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.core.content.edit
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.media3.common.util.UnstableApi
import com.quarkmedia.player.data.AccountScanCoordinator
import com.quarkmedia.player.data.AccountStoreScanStore
import com.quarkmedia.player.data.ScannedFolderSnapshot
import com.quarkmedia.player.data.QuarkDrive
import com.quarkmedia.player.data.Responses
import com.quarkmedia.player.data.driveClient
import com.quarkmedia.player.data.fetch
import com.quarkmedia.player.data.local.*
import com.quarkmedia.player.data.tmdb.TmdbClient
import com.quarkmedia.player.domain.AccountKey
import com.quarkmedia.player.domain.CloudError
import com.quarkmedia.player.domain.Issue
import com.quarkmedia.player.domain.SessionAccess
import com.quarkmedia.player.domain.WorkAggregator
import com.quarkmedia.player.player.PlaybackCoordinator
import com.quarkmedia.player.player.PlaybackSession
import com.quarkmedia.player.ui.theme.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.OkHttpClient
import okhttp3.Request

private const val SMALL_VIDEO_THRESHOLD_BYTES = 30L * 1024L * 1024L
private const val AGGREGATOR_REVISION = 5
private const val SOURCE_RECONCILE_REVISION = 1
private const val TMDB_PARSER_REVISION = 2

@UnstableApi
class AppActivity : ComponentActivity() {
    private val model by viewModels<AppSessionViewModel>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { QuarkTheme { AppNavHost(model) } }
    }

    override fun onStart() {
        super.onStart()
        model.onForeground()
    }

    override fun onStop() {
        model.onBackground()
        super.onStop()
    }
}

sealed interface StartupState {
    data object Restoring : StartupState
    data object Authenticated : StartupState
    data object NeedLogin : StartupState
    data class RestoreError(val issue: Issue) : StartupState
}

@UnstableApi
class AppSessionViewModel(app: Application) : AndroidViewModel(app) {
    val database = MediaDatabase.create(app)
    val accountStore = AccountStore(database)
    val scanCoordinator = AccountScanCoordinator(AccountStoreScanStore(accountStore), viewModelScope,
        onFolderComplete = ::aggregateFolder)

    private suspend fun aggregateFolder(snapshot: ScannedFolderSnapshot) = withContext(Dispatchers.Default) {
        val folder = snapshot.folder
        val source = snapshot.source
        val history = accountStore.folderHistory(snapshot.scope, folder) ?: return@withContext
        val filterSmall = accountStore.loadPreferences(snapshot.scope).filterSmallFiles
        val files = if (filterSmall) {
            snapshot.files.filter { it.sizeBytes <= 0L || it.sizeBytes >= SMALL_VIDEO_THRESHOLD_BYTES }
        } else {
            snapshot.files
        }
        val result = WorkAggregator.aggregate(folder, history.ancestorNames, files, source,
            history.works, history.links)
        accountStore.commitFolderAggregation(snapshot.scope, source.sourceKey, source.configVersion,
            folder.lastScanBatchId, folder.folderFid, result.works, result.workFiles)
        Unit
    }

    val secretVault by lazy { SecretVault(app) }
    val tmdbClient by lazy { TmdbClient(secretVault) }
    val playbackSession = PlaybackSession(app)
    // Retain the active detail through rotation, but never cache a closed player per film.
    internal val detailOwner = object : ViewModelStoreOwner {
        override val viewModelStore = ViewModelStore()
    }

    private val activeDrive = MutableStateFlow<QuarkDrive?>(null)
    private val guest = MutableStateFlow(false)
    private val startup = MutableStateFlow<StartupState>(StartupState.Restoring)
    private val login = MutableStateFlow<LoginState>(LoginState.Generating)
    private val metadataEnrichTrigger = MutableStateFlow(0L)
    val drive: StateFlow<QuarkDrive?> = activeDrive.asStateFlow()
    val sessionScope: StateFlow<SessionScope?> = accountStore.activeScope
    val guestSession: StateFlow<Boolean> = guest.asStateFlow()
    val startupState: StateFlow<StartupState> = startup.asStateFlow()
    val enrichSignal: StateFlow<Long> = metadataEnrichTrigger.asStateFlow()
    internal val loginState = login.asStateFlow()

    fun requestMetadataEnrich() {
        metadataEnrichTrigger.value++
    }

    private val tasks = viewModelScope
    private var loginJob: Job? = null
    private var coordinator: PlaybackCoordinator? = null
    internal val hasOpenDetail get() = coordinator != null
    private var foreground = false
    private var leaving = false

    init {
        restoreSession()
    }

    fun retryRestore() {
        if (!leaving && startup.value is StartupState.RestoreError) restoreSession()
    }

    private fun restoreSession() {
        startup.value = StartupState.Restoring
        tasks.launch {
            lateinit var http: OkHttpClient
            // The vault checks the device key on first access. Do that off the main thread.
            val vault = withContext(Dispatchers.IO) { secretVault }
            val candidate = QuarkDrive(vault) { jar -> driveClient(jar).also { http = it } }
            try {
                if (!withContext(Dispatchers.IO) { candidate.restoreSession() }) {
                    throw CloudError(Issue.UNCONFIRMED)
                }
                val root = candidate.list("0", 1)
                val account = restoredIdentity(http)
                ensureActive()
                activate(candidate, SessionAccess(account, root))
            } catch (e: CancellationException) {
                candidate.close()
                throw e
            } catch (e: Exception) {
                val issue = (e as? CloudError)?.issue ?: Issue.UNSUPPORTED
                when (issue) {
                    Issue.SESSION, Issue.UNCONFIRMED, Issue.EXPIRED, Issue.FORBIDDEN -> {
                        withContext(Dispatchers.IO) { candidate.clearSession() }
                        requestLogin()
                    }
                    else -> {
                        // NETWORK / TIMEOUT / BUSY and inconclusive responses keep the saved session.
                        candidate.close()
                        startup.value = StartupState.RestoreError(issue)
                    }
                }
            }
        }
    }

    private suspend fun restoredIdentity(http: OkHttpClient): AccountKey {
        suspend fun identity(url: String): AccountKey {
            val request = Request.Builder().url(url).build()
            return Responses.identity(http.fetch(request, System::currentTimeMillis).json)
        }
        return try {
            identity("https://pan.quark.cn/account/info")
        } catch (e: CloudError) {
            if (e.issue !in setOf(Issue.IDENTITY, Issue.UNSUPPORTED, Issue.MISSING)) throw e
            identity("https://drive-pc.quark.cn/1/clouddrive/member?pr=ucpro&fr=pc&fetch_subscribe=true&fetch_identity=true")
        }
    }

    private fun activate(client: QuarkDrive, access: SessionAccess) {
        scanCoordinator.cancelForSession()
        val scope = accountStore.activate(access.account)
        activeDrive.value = client
        guest.value = !access.persistent
        login.value = LoginState.Generating
        startup.value = StartupState.Authenticated
        maybeReaggregateCachedFolders(scope)
    }

    private fun maybeReaggregateCachedFolders(scope: SessionScope) {
        val id = scope.accountId ?: return
        val prefs = getApplication<Application>().getSharedPreferences("kino_runtime", android.content.Context.MODE_PRIVATE)
        val key = "aggregator_rev_$id"
        tasks.launch(Dispatchers.IO) {
            try {
                val sourceKey = "source_reconcile_rev_$id"
                if (prefs.getInt(sourceKey, 0) < SOURCE_RECONCILE_REVISION) {
                    accountStore.reconcileMigratedSources(scope)
                    if (accountStore.isCurrent(scope)) {
                        prefs.edit { putInt(sourceKey, SOURCE_RECONCILE_REVISION) }
                    }
                }
                val parserKey = "tmdb_parser_rev_$id"
                var needsEnrich = false
                if (prefs.getInt(key, 1) < AGGREGATOR_REVISION) {
                    val filterSmall = accountStore.loadPreferences(scope).filterSmallFiles
                    val snapshots = accountStore.listCompleteFolderSnapshots(scope)
                    var allApplied = true
                    for (snapshot in snapshots) {
                        if (!accountStore.isCurrent(scope)) return@launch
                        val ok = accountStore.reaggregateFolderOffline(
                            scope = scope,
                            sourceKey = snapshot.source.sourceKey,
                            expectedConfigVersion = snapshot.source.configVersion,
                            folderFid = snapshot.folder.folderFid,
                            filterSmallFiles = filterSmall,
                            smallFileThresholdBytes = SMALL_VIDEO_THRESHOLD_BYTES
                        )
                        if (!ok) allApplied = false
                    }
                    if (allApplied && accountStore.isCurrent(scope)) {
                        prefs.edit { putInt(key, AGGREGATOR_REVISION) }
                        needsEnrich = true
                    }
                }
                if (prefs.getInt(parserKey, 1) < TMDB_PARSER_REVISION && accountStore.isCurrent(scope)) {
                    prefs.edit { putInt(parserKey, TMDB_PARSER_REVISION) }
                    needsEnrich = true
                }
                if (needsEnrich && accountStore.isCurrent(scope)) {
                    requestMetadataEnrich()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Retry on next activation if local re-aggregation was interrupted.
            }
        }
    }

    private fun requestLogin() {
        startup.value = StartupState.NeedLogin
        refreshLogin()
    }

    internal fun refreshLogin() {
        if (startup.value != StartupState.NeedLogin) return
        val previous = loginJob
        if (previous?.isActive == true && login.value !is LoginState.Waiting) return
        login.value = LoginState.Generating
        loginJob = tasks.launch {
            // Retire the previous jar before another attempt can write to the same vault.
            previous?.cancelAndJoin()
            signIn(secretVault, { login.value = it }, ::activate)
        }
    }

    fun attachPlaybackCoordinator(coordinator: PlaybackCoordinator?) {
        if (leaving) return
        this.coordinator = coordinator
        if (coordinator != null) {
            if (foreground) coordinator.onForeground() else onBackground()
        }
    }

    fun onForeground() {
        foreground = true
        if (!leaving) coordinator?.onForeground() ?: playbackSession.foreground()
    }

    fun onBackground() {
        foreground = false
        if (leaving) return
        val current = coordinator ?: return playbackSession.background()
        tasks.launch {
            try {
                current.onBackground()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                playbackSession.background()
            } finally {
                // A queued progress write may finish after the next onStart.
                if (foreground && !leaving && current === coordinator) current.onForeground()
            }
        }
    }

    fun logout() {
        if (leaving) return
        if (startup.value != StartupState.Authenticated && startup.value !is StartupState.RestoreError) return
        leaving = true
        tasks.launch {
            withContext(NonCancellable) { releaseSession(clearCookies = true) }
            ensureActive()
            leaving = false
            requestLogin()
        }
    }

    private suspend fun releaseSession(clearCookies: Boolean) {
        scanCoordinator.cancelForSession()
        try {
            coordinator?.prepareForLogout()
        } catch (_: Exception) {
            // A failed progress write must not leave the player or account active.
        } finally {
            coordinator = null
            detailOwner.viewModelStore.clear()
            playbackSession.stop()
        }
        accountStore.deactivate()
        val client = activeDrive.value
        activeDrive.value = null
        guest.value = false
        login.value = LoginState.Generating
        loginJob = null
        withContext(Dispatchers.IO) {
            if (clearCookies) client?.clearSession() ?: secretVault.clear() else client?.close()
        }
    }

    override fun onCleared() {
        scanCoordinator.cancelForSession()
        leaving = true
        // viewModelScope is already cancelled. Drain ongoing logout before closing Room.
        CoroutineScope(Dispatchers.Main.immediate).launch {
            withContext(NonCancellable) {
                tasks.coroutineContext.job.cancelAndJoin()
                try {
                    releaseSession(clearCookies = false)
                } finally {
                    withContext(Dispatchers.IO) { database.close() }
                }
            }
        }
    }
}

@Immutable
sealed interface AppRoute {
    data object Login : AppRoute
    data object TvLibrary : AppRoute
    data object MovieLibrary : AppRoute
    data object Settings : AppRoute

    sealed interface Detail : AppRoute {
        val fid: String
        val title: String
        val rawName: String
        val folder: Boolean
        val dirFid: String
        val tmdbId: String?
        val posterUrl: String?
        val workId: String
        val resumeFid: String?
    }

    data class TvDetail(
        override val fid: String,
        override val title: String,
        override val rawName: String,
        override val folder: Boolean,
        override val dirFid: String,
        override val tmdbId: String? = null,
        val seasonNumber: Int = 1,
        override val posterUrl: String? = null,
        override val workId: String = "",
        override val resumeFid: String? = null
    ) : Detail {
        override fun toString() = "TvDetail"
    }

    data class MovieDetail(
        override val fid: String,
        override val title: String,
        override val rawName: String,
        override val folder: Boolean,
        override val dirFid: String,
        override val tmdbId: String? = null,
        override val posterUrl: String? = null,
        override val workId: String = "",
        override val resumeFid: String? = null
    ) : Detail {
        override fun toString() = "MovieDetail"
    }
}

private data class Navigation(
    val tab: String = MediaType.TV, val secondary: AppRoute? = null, val restored: Boolean = false
) {
    val current: AppRoute get() = secondary ?: if (tab == MediaType.MOVIE) AppRoute.MovieLibrary else AppRoute.TvLibrary
}

internal fun AppRoute.Detail.savedFields() = mapOf(
    "fid" to fid, "dirFid" to dirFid, "title" to title, "rawName" to rawName,
    "tmdbId" to tmdbId, "posterUrl" to posterUrl, "workId" to workId, "resumeFid" to resumeFid
)

internal fun restoredDetail(tab: String, folder: Boolean, season: Int, field: (String) -> String?): AppRoute.Detail? {
    val fid = field("fid")?.takeIf { it.isNotBlank() } ?: return null
    val dir = field("dirFid") ?: return null
    val title = field("title") ?: return null
    val raw = field("rawName") ?: return null
    val workId = field("workId").orEmpty()
    val resume = field("resumeFid")
    return if (tab == MediaType.TV) {
        AppRoute.TvDetail(fid, title, raw, folder, dir, field("tmdbId"), season, field("posterUrl"), workId, resume)
    } else {
        AppRoute.MovieDetail(fid, title, raw, folder, dir, field("tmdbId"), field("posterUrl"), workId, resume)
    }
}

internal suspend fun AppRoute.Detail.resolveRoute(
    findWork: suspend (String) -> LibraryItemEntity?,
    byFiles: suspend (List<String>) -> List<LibraryItemEntity>,
    byContainer: suspend (String) -> List<LibraryItemEntity>
): AppRoute.Detail? {
    val direct = workId.takeIf { it.isNotBlank() }?.let { findWork(it) }
    if (direct != null) return direct.detail(resumeFid)
    val anchors = listOfNotNull(resumeFid, fid.takeUnless { folder }).distinct()
    val owners = if (anchors.isEmpty()) emptyList() else byFiles(anchors)
    val matches = if (owners.isEmpty() && (folder || workId.isBlank())) byContainer(fid) else owners
    return matches.distinctBy { it.workId }.singleOrNull()?.detail(resumeFid)
}

private val navigationSaver = Saver<Navigation, Bundle>(
    save = { nav ->
        Bundle().apply {
            putString("tab", nav.tab)
            when (val page = nav.secondary) {
                AppRoute.Settings -> putString("page", "settings")
                is AppRoute.Detail -> {
                    putString("page", "detail")
                    page.savedFields().forEach { (key, value) -> putString(key, value) }
                    putBoolean("folder", page.folder)
                    if (page is AppRoute.TvDetail) putInt("season", page.seasonNumber)
                }
                else -> Unit
            }
        }
    },
    restore = { saved ->
        val tab = saved.getString("tab")?.takeIf(MediaType::isValid) ?: MediaType.TV
        val page = when (saved.getString("page")) {
            "settings" -> AppRoute.Settings
            "detail" -> restoredDetail(tab, saved.getBoolean("folder"), saved.getInt("season", 1), saved::getString)
            else -> null
        }
        Navigation(tab, page, restored = page is AppRoute.Detail)
    }
)

@UnstableApi
@Composable
fun AppNavHost(
    model: AppSessionViewModel,
    library: @Composable (
        model: AppSessionViewModel, mediaType: String, openSettings: () -> Unit, openDetail: (AppRoute.Detail) -> Unit
    ) -> Unit = { session, type, settings, detail ->
        LibraryScreen(session, type, settings, detail)
    },
    detail: @Composable (model: AppSessionViewModel, route: AppRoute.Detail, goBack: () -> Unit) -> Unit =
        { session, route, back -> DetailScreen(session, route, back) }
) {
    val startup by model.startupState.collectAsStateWithLifecycle()
    val currentSession by model.sessionScope.collectAsStateWithLifecycle()
    val reducedMotion = rememberReducedMotion()
    // Keep the pending route through restoration and retries, but never across a new login.
    var nav by rememberSaveable(stateSaver = navigationSaver) { mutableStateOf(Navigation()) }
    InWindowMenuHost {
        Crossfade(
            targetState = startup,
            animationSpec = tween(durationMillis = if (reducedMotion) 0 else 200),
            label = "startup"
        ) { state ->
        val route = when (state) {
            StartupState.Restoring -> return@Crossfade CenteredPage {
                CircularProgressIndicator()
                Text("正在恢复登录…")
            }
            is StartupState.RestoreError -> return@Crossfade CenteredPage {
                Text(state.issue.message, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    color = QuarkTheme.palette.alert, textAlign = TextAlign.Center)
                Button(onClick = model::retryRestore) { Text("重试") }
                TextButton(onClick = model::logout) { Text("重新登录") }
            }
            StartupState.NeedLogin -> AppRoute.Login
            StartupState.Authenticated -> nav.current
        }
        val back: () -> Unit = { nav = Navigation(nav.tab) }
        val settingsLeave = remember { SettingsLeaveController() }
        when (route) {
            AppRoute.Login -> {
                SideEffect { nav = Navigation() }
                LoginScreen(model)
            }
            is AppRoute.Detail -> {
                val scope = currentSession
                if (nav.restored && scope?.persistent == true && !model.hasOpenDetail) {
                    LaunchedEffect(route, scope) {
                        val store = model.accountStore
                        val page = try {
                            route.resolveRoute({ store.getWork(scope, it) },
                                { store.findWorksByFileFids(scope, it) }, { store.routeCandidates(scope, it) })
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            null
                        }
                        if (store.isCurrent(scope)) nav = Navigation(page?.mediaType ?: nav.tab, page)
                    }
                } else detail(model, route) {
                    model.detailOwner.viewModelStore.clear()
                    back()
                }
            }
            AppRoute.Settings, AppRoute.TvLibrary, AppRoute.MovieLibrary -> {
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val useRail = AdaptiveLayout.useNavigationRail(maxWidth)
                    if (useRail) {
                        val openTab: (String) -> Unit = { targetTab ->
                            if (route == AppRoute.Settings) {
                                settingsLeave.requestLeave { nav = Navigation(targetTab) }
                            } else if (nav.tab != targetTab) {
                                nav = Navigation(targetTab)
                            }
                        }
                        val openSettings: () -> Unit = {
                            if (route != AppRoute.Settings) {
                                nav = Navigation(nav.tab, AppRoute.Settings)
                            }
                        }
                        CompositionLocalProvider(LocalNavigationRailActive provides true) {
                            Row(Modifier.fillMaxSize().background(QuarkTheme.palette.paper)) {
                                KinoNavigationRail(
                                    currentRoute = route,
                                    onSelectTab = openTab,
                                    onSelectSettings = openSettings
                                )
                                Box(
                                    Modifier.weight(1f)
                                        .fillMaxHeight()
                                        .windowInsetsPadding(QuarkInsets.RailContent)
                                        .consumeWindowInsets(QuarkInsets.RailContent)
                                ) {
                                    when (route) {
                                        AppRoute.Settings -> SettingsScreen(
                                            model = model,
                                            onBack = back,
                                            embeddedInRail = true,
                                            leaveController = settingsLeave
                                        )
                                        else -> library(model, nav.tab, openSettings) { page ->
                                            nav = Navigation(
                                                if (page is AppRoute.TvDetail) MediaType.TV else MediaType.MOVIE,
                                                page
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    } else {
                        when (route) {
                            AppRoute.Settings -> SettingsScreen(model, onBack = back)
                            else -> Scaffold(
                                contentWindowInsets = QuarkInsets.TopBar,
                                bottomBar = { LibraryTabs(nav.tab) { nav = Navigation(it) } }
                            ) { padding ->
                                Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
                                    library(model, nav.tab, { nav = Navigation(nav.tab, AppRoute.Settings) }) { page ->
                                        nav = Navigation(
                                            if (page is AppRoute.TvDetail) MediaType.TV else MediaType.MOVIE,
                                            page
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    }
}

@Composable
private fun KinoNavigationRail(
    currentRoute: AppRoute,
    onSelectTab: (String) -> Unit,
    onSelectSettings: () -> Unit
) {
    val palette = QuarkTheme.palette
    val itemColors = NavigationRailItemDefaults.colors(
        selectedIconColor = palette.brand,
        selectedTextColor = palette.brand,
        unselectedIconColor = palette.sub,
        unselectedTextColor = palette.sub,
        indicatorColor = palette.tint
    )
    Row(Modifier.fillMaxHeight()) {
        NavigationRail(
            modifier = Modifier.widthIn(min = AdaptiveLayout.NavigationRailWidth),
            containerColor = palette.card,
            windowInsets = QuarkInsets.Rail,
            header = {
                Column(
                    modifier = Modifier.padding(top = 14.dp, bottom = 18.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    KinoBrandMark(Modifier.size(24.dp, 22.dp))
                    Text(
                        "Kino",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = palette.ink
                    )
                }
            }
        ) {
            val tvSelected = currentRoute == AppRoute.TvLibrary
            NavigationRailItem(
                selected = tvSelected,
                onClick = { onSelectTab(MediaType.TV) },
                icon = { Icon(if (tvSelected) QuarkIcons.TvFill else QuarkIcons.Tv, null, Modifier.size(24.dp)) },
                label = { Text("剧集") },
                colors = itemColors
            )
            Spacer(Modifier.height(8.dp))
            val movieSelected = currentRoute == AppRoute.MovieLibrary
            NavigationRailItem(
                selected = movieSelected,
                onClick = { onSelectTab(MediaType.MOVIE) },
                icon = { Icon(if (movieSelected) QuarkIcons.MovieFill else QuarkIcons.Movie, null, Modifier.size(24.dp)) },
                label = { Text("电影") },
                colors = itemColors
            )
            Spacer(Modifier.height(8.dp))
            Spacer(Modifier.weight(1f))
            val settingsSelected = currentRoute == AppRoute.Settings
            NavigationRailItem(
                selected = settingsSelected,
                onClick = onSelectSettings,
                icon = { Icon(QuarkIcons.Gear, null, Modifier.size(24.dp)) },
                label = { Text("设置") },
                colors = itemColors
            )
            Spacer(Modifier.height(12.dp))
        }
        VerticalDivider(thickness = 0.5.dp, color = palette.rule)
    }
}

@Composable
private fun LibraryTabs(tab: String, select: (String) -> Unit) {
    val palette = QuarkTheme.palette
    Column {
        HorizontalDivider(thickness = 0.5.dp, color = palette.rule)
        NavigationBar(containerColor = palette.card, windowInsets = QuarkInsets.BottomBar) {
            for (type in listOf(MediaType.TV, MediaType.MOVIE)) {
                val selected = tab == type
                val icon = when (type) {
                    MediaType.TV -> if (selected) QuarkIcons.TvFill else QuarkIcons.Tv
                    else -> if (selected) QuarkIcons.MovieFill else QuarkIcons.Movie
                }
                NavigationBarItem(
                    selected = selected,
                    onClick = { select(type) },
                    icon = { Icon(icon, null, Modifier.size(25.dp)) },
                    label = { Text(if (type == MediaType.TV) "剧集" else "电影") },
                    colors = NavigationBarItemDefaults.colors(
                        selectedIconColor = palette.brand, selectedTextColor = palette.brand,
                        unselectedIconColor = palette.sub, unselectedTextColor = palette.sub,
                        indicatorColor = palette.tint
                    )
                )
            }
        }
    }
}

@Composable
private fun CenteredPage(content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxSize(), color = QuarkTheme.palette.paper) {
        Column(
            Modifier.windowInsetsPadding(QuarkInsets.SafeDrawing)
                .verticalScroll(rememberScrollState()).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
            content = content
        )
    }
}
