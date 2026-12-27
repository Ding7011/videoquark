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
import com.quarkmedia.player.data.StoredCookie
import com.quarkmedia.player.data.ScanMode
import com.quarkmedia.player.data.local.*
import com.quarkmedia.player.data.tmdb.TmdbClient
import com.quarkmedia.player.domain.AccountKey
import com.quarkmedia.player.domain.AccountProfile
import com.quarkmedia.player.domain.Issue
import com.quarkmedia.player.domain.WorkAggregator
import com.quarkmedia.player.player.PlaybackCoordinator
import com.quarkmedia.player.player.PlaybackSession
import com.quarkmedia.player.ui.theme.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

private const val SMALL_VIDEO_THRESHOLD_BYTES = 30L * 1024L * 1024L
private const val AGGREGATOR_REVISION = 6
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
    val avatarStore by lazy { AccountAvatarStore(app) }
    val tmdbClient by lazy { TmdbClient(secretVault) }
    val playbackSession = PlaybackSession(app)
    // Retain the active detail through rotation, but never cache a closed player per film.
    internal val detailOwner = object : ViewModelStoreOwner {
        override val viewModelStore = ViewModelStore()
    }

    private val tasks = viewModelScope
    private var coordinator: PlaybackCoordinator? = null
    internal var openEntry: AppRoute.Detail? = null
    internal val collectionScrollPositions = mutableMapOf<String, Pair<Int, Int>>()
    internal val hasOpenDetail get() = coordinator != null
    private var foreground = false
    private var leaving = false
    private var cleared = false
    private var maintenance: Job? = null
    private val metadataEnrichTrigger = MutableStateFlow(0L)
    val enrichSignal = metadataEnrichTrigger.asStateFlow()
    fun requestMetadataEnrich() { metadataEnrichTrigger.value++ }

    private val accounts = object : SessionAccounts {
        override suspend fun list() = accountStore.listSavedAccounts()
        override fun activate(key: AccountKey?) = accountStore.activate(key)
        override fun deactivate() { accountStore.deactivate() }
        override suspend fun select(id: String) {
            check(accountStore.setActiveAccount(id, System.currentTimeMillis()))
        }
        override suspend fun commit(profile: AccountProfile, version: Long) {
            accountStore.commitAccountSession(profile, version, true, System.currentTimeMillis())
        }
        override suspend fun refresh(profile: AccountProfile) {
            check(accountStore.refreshExistingAccountProfile(profile.account.storageId(), profile.displayName,
                profile.avatarUrl, profile.vipLabel, System.currentTimeMillis()))
        }
        override suspend fun expire(id: String) {
            accountStore.markAccountStatusIfPresent(id, AccountSessionStatus.EXPIRED)
        }
        override suspend fun remove(id: String, clear: Boolean) {
            accountStore.removeSavedAccount(id, clear)
        }
        override suspend fun migrate(profile: AccountProfile, cookies: List<StoredCookie>) =
            secretVault.migrateLegacySingleSlot(accountStore, System.currentTimeMillis()) {
                it.seed(cookies)
                profile
            }
    }
    private var avatarEditSeq = 0L
    private val avatarEditRequest = MutableStateFlow<AvatarEditRequest?>(null)
    internal val activeAvatarEdit = avatarEditRequest.asStateFlow()

    internal fun openAvatarEditor(account: SavedAccountEntity) {
        avatarEditRequest.value = AvatarEditRequest(
            accountId = account.accountId,
            accountAddedAt = account.addedAt,
            requestId = ++avatarEditSeq
        )
    }

    internal fun closeAvatarEditor() {
        avatarEditRequest.value = null
    }

    private val sessions = MultiAccountSessionController(tasks, accounts, { secretVault },
        ::stopOperations, ::maybeReaggregateCachedFolders, clearRuntime = { id ->
            app.getSharedPreferences("kino_runtime", android.content.Context.MODE_PRIVATE).edit(commit = true) {
                remove("aggregator_rev_$id")
                remove("source_reconcile_rev_$id")
                remove("tmdb_parser_rev_$id")
            }
        }, clearAvatar = { id ->
            if (avatarEditRequest.value?.accountId == id) avatarEditRequest.value = null
            avatarStore.clearAccountAvatar(id)
        })
    val activeSessionState = sessions.activeSessionState
    val savedAccounts = accountStore.observeSavedAccounts().stateIn(tasks, SharingStarted.Eagerly, emptyList())
    val avatarSnapshot = avatarStore.snapshot.stateIn(tasks, SharingStarted.Eagerly, AccountAvatarSnapshot())
    val drive = activeSessionState.map { it.verifiedDrive }.stateIn(tasks, SharingStarted.Eagerly, null)
    val sessionScope = activeSessionState.map { it.scope }.stateIn(tasks, SharingStarted.Eagerly, null)
    val guestSession = activeSessionState.map { it.isGuest }.stateIn(tasks, SharingStarted.Eagerly, false)
    val startupState = sessions.startupState
    internal val loginMode = sessions.loginMode
    internal val loginState = sessions.loginState

    init {
        restoreSession()
        tasks.launch { avatarStore.runStartupMaintenance() }
    }
    private fun restoreSession() { sessions.restoreSession() }
    fun retryRestore() { restoreSession() }
    fun retrySessionVerification() { sessions.retrySessionVerification() }
    fun switchAccount(targetAccountId: String) { sessions.switchAccount(targetAccountId) }
    fun removeAccount(accountId: String, clearLocalData: Boolean = false) {
        sessions.removeAccount(accountId, clearLocalData)
    }
    fun updateAccountAlias(accountId: String, alias: String, onDone: (Boolean) -> Unit = {}) {
        tasks.launch {
            val ok = withContext(Dispatchers.IO) { accountStore.updateAccountAlias(accountId, alias) }
            onDone(ok)
        }
    }
    fun reportSessionExpired(scope: SessionScope) { sessions.reportSessionExpired(scope) }
    fun requestReauth() { sessions.requestReauth() }
    fun addAccount() { sessions.addAccount() }
    fun logout() { sessions.logout() }
    internal fun refreshLogin() { sessions.refreshLogin() }
    internal fun confirmLogin() { sessions.confirmLogin() }
    internal fun cancelLogin() { sessions.cancelLogin() }
    internal fun abandonLegacy() { sessions.abandonLegacy() }

    private val scans = SessionScanGate({ activeSessionState.value }, scanCoordinator::requestScan)
    internal fun requestQuickScan() = scans.onShown()
    internal fun requestScan(scope: SessionScope, mode: ScanMode, keys: Set<String>? = null) =
        scans.request(scope, mode, keys)

    private fun maybeReaggregateCachedFolders(scope: SessionScope) {
        val id = scope.accountId ?: return
        val prefs = getApplication<Application>().getSharedPreferences("kino_runtime", android.content.Context.MODE_PRIVATE)
        val key = "aggregator_rev_$id"
        maintenance = tasks.launch(Dispatchers.IO) {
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

    fun attachPlaybackCoordinator(coordinator: PlaybackCoordinator?) {
        if (leaving) return
        this.coordinator = coordinator
        if (coordinator == null) openEntry = null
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

    private suspend fun stopOperations() {
        leaving = true
        scanCoordinator.cancelForSession()
        try {
            coordinator?.prepareForLogout()
        } catch (_: Exception) {
            // A failed progress write must not leave the player or account active.
        } finally {
            coordinator = null
            openEntry = null
            collectionScrollPositions.clear()
            detailOwner.viewModelStore.clear()
            playbackSession.stop()
        }
        maintenance?.cancelAndJoin()
        maintenance = null
        leaving = cleared
    }

    override fun onCleared() {
        scanCoordinator.cancelForSession()
        cleared = true
        leaving = true
        // viewModelScope is already cancelled. Drain ongoing logout before closing Room.
        CoroutineScope(Dispatchers.Main.immediate).launch {
            withContext(NonCancellable) {
                tasks.coroutineContext.job.cancelAndJoin()
                try {
                    sessions.close()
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
    data class CollectionDetail(val collectionId: String) : AppRoute {
        override fun toString() = "CollectionDetail"
    }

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
        override val resumeFid: String? = null,
        val fromSeriesGroup: Boolean = false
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
        override val resumeFid: String? = null,
        val sourceCollectionId: String? = null
    ) : Detail {
        override fun toString() = "MovieDetail"
    }
}

internal data class Navigation(
    val tab: String = MediaType.TV, val secondary: AppRoute? = null, val restored: Boolean = false,
    val owner: String? = null, val generation: Long? = null,
    val restoreAnchor: AppRoute.TvDetail? = null
) {
    val pageToSave get() = restoreAnchor ?: secondary
    fun forSession(scope: SessionScope): Navigation {
        if (secondary == null) return this
        if (generation != null && generation != scope.generation) return Navigation(tab)
        if (generation == null && owner == null || owner != scope.accountId) return Navigation(tab)
        return copy(generation = scope.generation)
    }
    override fun toString() = "Navigation(tab=$tab)"
    val current: AppRoute get() = secondary ?: if (tab == MediaType.MOVIE) AppRoute.MovieLibrary else AppRoute.TvLibrary
}

internal fun AppRoute.Detail.savedFields() = mapOf(
    "fid" to fid, "dirFid" to dirFid, "title" to title, "rawName" to rawName,
    "tmdbId" to tmdbId, "posterUrl" to posterUrl, "workId" to workId, "resumeFid" to resumeFid,
    "sourceCollectionId" to (this as? AppRoute.MovieDetail)?.sourceCollectionId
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
        AppRoute.MovieDetail(
            fid, title, raw, folder, dir, field("tmdbId"), field("posterUrl"), workId, resume,
            sourceCollectionId = field("sourceCollectionId")?.takeIf { it.isNotBlank() }
        )
    }
}

internal suspend fun AppRoute.Detail.resolveRoute(
    findWork: suspend (String) -> LibraryItemEntity?,
    byFiles: suspend (List<String>) -> List<LibraryItemEntity>,
    byContainer: suspend (String) -> List<LibraryItemEntity>
): AppRoute.Detail? {
    val sourceCol = (this as? AppRoute.MovieDetail)?.sourceCollectionId
    fun AppRoute.Detail.withSource() =
        if (this is AppRoute.MovieDetail && sourceCol != null) copy(sourceCollectionId = sourceCol) else this
    val direct = workId.takeIf { it.isNotBlank() }?.let { findWork(it) }
    if (direct != null) return direct.detail(resumeFid).withSource()
    val anchors = listOfNotNull(resumeFid, fid.takeUnless { folder }).distinct()
    val owners = if (anchors.isEmpty()) emptyList() else byFiles(anchors)
    val matches = if (owners.isEmpty() && (folder || workId.isBlank())) byContainer(fid) else owners
    return matches.distinctBy { it.workId }.singleOrNull()?.detail(resumeFid)?.withSource()
}

internal val LocalDetailAnchor = androidx.compose.runtime.compositionLocalOf<(AppRoute.TvDetail) -> Unit> { {} }
internal val LocalOpenCollection = androidx.compose.runtime.compositionLocalOf<(String) -> Unit> { {} }

private val navigationSaver = Saver<Navigation, Bundle>(
    save = { nav ->
        Bundle().apply {
            putString("tab", nav.tab)
            putString("accountId", nav.owner)
            when (val page = nav.pageToSave) {
                AppRoute.Settings -> putString("page", "settings")
                is AppRoute.CollectionDetail -> {
                    putString("page", "collection")
                    putString("collectionId", page.collectionId)
                }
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
            "collection" -> saved.getString("collectionId")?.takeIf { it.isNotBlank() }?.let {
                AppRoute.CollectionDetail(it)
            }
            "detail" -> restoredDetail(tab, saved.getBoolean("folder"), saved.getInt("season", 1), saved::getString)
            else -> null
        }
        Navigation(tab, page, restored = page is AppRoute.Detail, owner = saved.getString("accountId"))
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
    val snapshot by model.activeSessionState.collectAsStateWithLifecycle()
    val avatarSnapshot by model.avatarSnapshot.collectAsStateWithLifecycle()
    val avatarEdit by model.activeAvatarEdit.collectAsStateWithLifecycle()
    val currentSession = snapshot.scope
    val loginMode by model.loginMode.collectAsStateWithLifecycle()
    val reducedMotion = rememberReducedMotion()
    // Keep the pending route through restoration and retries, but never across a new login.
    var savedNav by rememberSaveable(stateSaver = navigationSaver) { mutableStateOf(Navigation()) }
    val nav = currentSession?.let { savedNav.forSession(it) } ?: savedNav
    if (nav != savedNav) SideEffect { savedNav = nav }
    fun navigate(next: Navigation) {
        if (currentSession !== model.activeSessionState.value.scope) return
        savedNav = if (next.secondary == null) next else next.copy(
            owner = currentSession?.accountId, generation = currentSession?.generation)
    }
    val imageResolver = remember(model) {
        { accountId: String?, fileName: String? -> model.avatarStore.resolveImageFile(accountId, fileName) }
    }
    val openCollection: (String) -> Unit = { collectionId ->
        navigate(Navigation(MediaType.MOVIE, AppRoute.CollectionDetail(collectionId)))
    }
    CompositionLocalProvider(
        LocalAccountAvatars provides avatarSnapshot,
        LocalAvatarImageResolver provides imageResolver,
        LocalOpenCollection provides openCollection
    ) {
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
                TextButton(onClick = model::requestReauth) { Text("重新扫码") }
                AccountChoices(model)
                TextButton(onClick = model::abandonLegacy) { Text("放弃旧登录") }
            }
            StartupState.NeedLogin -> AppRoute.Login
            StartupState.Authenticated -> if (currentSession == null) return@Crossfade else nav.current
        }
        val back: () -> Unit = { navigate(Navigation(nav.tab)) }
        val settingsLeave = remember { SettingsLeaveController() }
        when (route) {
            AppRoute.Login -> {
                SideEffect { if (startup == StartupState.NeedLogin) savedNav = Navigation(nav.tab) }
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
                        if (store.isCurrent(scope)) navigate(Navigation(page?.mediaType ?: nav.tab, page))
                    }
                } else {
                    val saveAnchor: (AppRoute.TvDetail) -> Unit = { anchor ->
                        if (scope?.persistent == true && model.accountStore.isCurrent(scope) && savedNav.secondary == route) {
                            savedNav = savedNav.copy(restoreAnchor = anchor)
                        }
                    }
                    androidx.compose.runtime.CompositionLocalProvider(LocalDetailAnchor provides saveAnchor) {
                        // A configuration change may restore the saved season while retaining the entry VM.
                        val entry = if (nav.restored && model.hasOpenDetail) model.openEntry ?: route else route
                        val detailBack: () -> Unit = {
                            model.detailOwner.viewModelStore.clear()
                            val parentCol = (route as? AppRoute.MovieDetail)?.sourceCollectionId
                            if (parentCol != null) {
                                navigate(Navigation(MediaType.MOVIE, AppRoute.CollectionDetail(parentCol)))
                            } else {
                                back()
                            }
                        }
                        detail(model, entry, detailBack)
                    }
                }
            }
            is AppRoute.CollectionDetail -> {
                if (currentSession?.persistent == true) {
                    CollectionDetailScreen(
                        sessionModel = model,
                        collectionId = route.collectionId,
                        goBack = { navigate(Navigation(MediaType.MOVIE)) },
                        openMovie = { movieRoute -> navigate(Navigation(MediaType.MOVIE, movieRoute)) }
                    )
                } else {
                    SideEffect { navigate(Navigation(MediaType.MOVIE)) }
                }
            }
            AppRoute.Settings, AppRoute.TvLibrary, AppRoute.MovieLibrary -> {
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val useRail = AdaptiveLayout.useNavigationRail(maxWidth)
                    if (useRail) {
                        val openTab: (String) -> Unit = { targetTab ->
                            if (route == AppRoute.Settings) {
                                settingsLeave.requestLeave { navigate(Navigation(targetTab)) }
                            } else if (nav.tab != targetTab) {
                                navigate(Navigation(targetTab))
                            }
                        }
                        val openSettings: () -> Unit = {
                            if (route != AppRoute.Settings) {
                                navigate(Navigation(nav.tab, AppRoute.Settings))
                            }
                        }
                        CompositionLocalProvider(LocalNavigationRailActive provides true) {
                            Row(Modifier.fillMaxSize().background(QuarkTheme.palette.paper)) {
                                KinoNavigationRail(
                                    model = model,
                                    currentRoute = route,
                                    settingsLeave = settingsLeave,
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
                                            navigate(Navigation(
                                                if (page is AppRoute.TvDetail) MediaType.TV else MediaType.MOVIE,
                                                page
                                            ))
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
                                bottomBar = { LibraryTabs(nav.tab) { navigate(Navigation(it)) } }
                            ) { padding ->
                                Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
                                    library(model, nav.tab, { navigate(Navigation(nav.tab, AppRoute.Settings)) }) { page ->
                                        navigate(Navigation(
                                            if (page is AppRoute.TvDetail) MediaType.TV else MediaType.MOVIE,
                                            page
                                        ))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
        if (loginMode != null && loginMode != LoginMode.Initial) {
            Surface(Modifier.fillMaxSize()) { LoginScreen(model) }
        }
        avatarEdit?.let { req ->
            InWindowAvatarEditorOverlay(
                model = model,
                request = req,
                onDismiss = model::closeAvatarEditor
            )
        }
    }
    }
}

@UnstableApi
@Composable
internal fun AccountChoices(model: AppSessionViewModel, beforeSwitch: (() -> Unit) -> Unit = { it() }) {
    val rows by model.savedAccounts.collectAsStateWithLifecycle()
    val active by model.activeSessionState.collectAsStateWithLifecycle()
    val others = rows.filter { it.accountId != active.accountId }
    if (others.isEmpty()) return
    var expanded by remember(active.scope) { mutableStateOf(false) }
    AccountSwitcherMenu(
        model = model,
        expanded = expanded,
        onDismiss = { expanded = false },
        beforeAction = beforeSwitch
    ) {
        TextButton(
            onClick = { expanded = true },
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
        ) { Text("切换账号") }
    }
}

@UnstableApi
@Composable
internal fun SessionNotice(
    model: AppSessionViewModel,
    session: ActiveSessionState,
    reauth: () -> Unit = model::requestReauth
) {
    SessionNoticeBanner(model, session, reauth)
}

@UnstableApi
@Composable
private fun KinoNavigationRail(
    model: AppSessionViewModel,
    currentRoute: AppRoute,
    settingsLeave: SettingsLeaveController,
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
            RailAccountSwitcherButton(
                model = model,
                currentRoute = currentRoute,
                settingsLeave = settingsLeave,
                onOpenSettings = onSelectSettings
            )
            Spacer(Modifier.height(6.dp))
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
internal fun CenteredPage(content: @Composable ColumnScope.() -> Unit) {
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
