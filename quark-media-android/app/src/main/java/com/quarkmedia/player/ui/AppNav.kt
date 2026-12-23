package com.quarkmedia.player.ui

import android.app.Application
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.media3.common.util.UnstableApi
import com.quarkmedia.player.data.LibrarySyncManager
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
import com.quarkmedia.player.player.PlaybackCoordinator
import com.quarkmedia.player.player.PlaybackSession
import com.quarkmedia.player.ui.theme.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.OkHttpClient
import okhttp3.Request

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
    val secretVault by lazy { SecretVault(app) }
    val tmdbClient by lazy { TmdbClient(secretVault) }
    val syncManager by lazy { LibrarySyncManager(accountStore, tmdbClient) }
    val playbackSession = PlaybackSession(app)

    private val activeDrive = MutableStateFlow<QuarkDrive?>(null)
    private val guest = MutableStateFlow(false)
    private val startup = MutableStateFlow<StartupState>(StartupState.Restoring)
    private val login = MutableStateFlow<LoginState>(LoginState.Generating)
    val drive: StateFlow<QuarkDrive?> = activeDrive.asStateFlow()
    val sessionScope: StateFlow<SessionScope?> = accountStore.activeScope
    val guestSession: StateFlow<Boolean> = guest.asStateFlow()
    val startupState: StateFlow<StartupState> = startup.asStateFlow()
    internal val loginState = login.asStateFlow()

    private val tasks = viewModelScope
    private var loginJob: Job? = null
    private var coordinator: PlaybackCoordinator? = null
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
        accountStore.activate(access.account)
        activeDrive.value = client
        guest.value = !access.persistent
        login.value = LoginState.Generating
        startup.value = StartupState.Authenticated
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
        try {
            coordinator?.prepareForLogout()
        } catch (_: Exception) {
            // A failed progress write must not leave the player or account active.
        } finally {
            coordinator = null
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
    }

    data class TvDetail(
        override val fid: String,
        override val title: String,
        override val rawName: String,
        override val folder: Boolean,
        override val dirFid: String,
        override val tmdbId: String? = null,
        val seasonNumber: Int = 1,
        override val posterUrl: String? = null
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
        override val posterUrl: String? = null
    ) : Detail {
        override fun toString() = "MovieDetail"
    }
}

private data class Navigation(val tab: String = MediaType.TV, val secondary: AppRoute? = null) {
    val current: AppRoute get() = secondary ?: if (tab == MediaType.MOVIE) AppRoute.MovieLibrary else AppRoute.TvLibrary
}

private val navigationSaver = Saver<Navigation, Bundle>(
    save = { nav ->
        Bundle().apply {
            putString("tab", nav.tab)
            when (val page = nav.secondary) {
                AppRoute.Settings -> putString("page", "settings")
                is AppRoute.Detail -> {
                    putString("page", "detail")
                    putString("fid", page.fid)
                    putString("title", page.title)
                    putString("rawName", page.rawName)
                    putBoolean("folder", page.folder)
                    putString("dirFid", page.dirFid)
                    putString("tmdbId", page.tmdbId)
                    putString("posterUrl", page.posterUrl)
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
            "detail" -> with(saved) {
                val fid = getString("fid")?.takeIf { it.isNotBlank() } ?: return@with null
                val dir = getString("dirFid")?.takeIf { it.isNotBlank() } ?: return@with null
                val title = getString("title") ?: return@with null
                val raw = getString("rawName") ?: return@with null
                val folder = getBoolean("folder")
                val tmdb = getString("tmdbId")
                val poster = getString("posterUrl")
                if (tab == MediaType.TV) {
                    AppRoute.TvDetail(fid, title, raw, folder, dir, tmdb, getInt("season", 1), poster)
                } else {
                    AppRoute.MovieDetail(fid, title, raw, folder, dir, tmdb, poster)
                }
            }
            else -> null
        }
        Navigation(tab, page)
    }
)

@UnstableApi
@Composable
fun AppNavHost(
    model: AppSessionViewModel,
    library: @Composable (
        model: AppSessionViewModel, mediaType: String, openSettings: () -> Unit, openDetail: (AppRoute.Detail) -> Unit
    ) -> Unit = { session, type, settings, detail ->
        val guest by session.guestSession.collectAsStateWithLifecycle()
        LibraryPlaceholder(type, guest, settings, detail)
    },
    detail: @Composable (model: AppSessionViewModel, route: AppRoute.Detail, goBack: () -> Unit) -> Unit =
        { _, route, back -> DetailPlaceholder(route, back) }
) {
    val startup by model.startupState.collectAsStateWithLifecycle()
    // Keep the pending route through restoration and retries, but never across a new login.
    var nav by rememberSaveable(stateSaver = navigationSaver) { mutableStateOf(Navigation()) }
    val route = when (val state = startup) {
        StartupState.Restoring -> return CenteredPage {
            CircularProgressIndicator()
            Text("正在恢复登录…")
        }
        is StartupState.RestoreError -> return CenteredPage {
            Text(state.issue.message, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                color = QuarkTheme.palette.alert, textAlign = TextAlign.Center)
            Button(onClick = model::retryRestore) { Text("重试") }
            TextButton(onClick = model::logout) { Text("重新登录") }
        }
        StartupState.NeedLogin -> AppRoute.Login
        StartupState.Authenticated -> nav.current
    }
    val back: () -> Unit = { nav = Navigation(nav.tab) }
    when (route) {
        AppRoute.Login -> {
            SideEffect { nav = Navigation() }
            LoginScreen(model)
        }
        AppRoute.Settings -> SettingsScreen(model, onBack = back)
        is AppRoute.Detail -> {
            BackHandler(onBack = back)
            detail(model, route, back)
        }
        AppRoute.TvLibrary, AppRoute.MovieLibrary -> Scaffold(
            contentWindowInsets = QuarkInsets.TopBar,
            bottomBar = { LibraryTabs(nav.tab) { nav = Navigation(it) } }
        ) { padding ->
            Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
                library(model, nav.tab, { nav = Navigation(nav.tab, AppRoute.Settings) }) { page ->
                    nav = Navigation(if (page is AppRoute.TvDetail) MediaType.TV else MediaType.MOVIE, page)
                }
            }
        }
    }
}

@Composable
private fun LibraryTabs(tab: String, select: (String) -> Unit) {
    val palette = QuarkTheme.palette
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

@Composable
private fun CenteredPage(
    insets: WindowInsets = QuarkInsets.SafeDrawing,
    content: @Composable ColumnScope.() -> Unit
) {
    Surface(Modifier.fillMaxSize(), color = QuarkTheme.palette.paper) {
        Column(
            Modifier.windowInsetsPadding(insets)
                .verticalScroll(rememberScrollState()).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
            content = content
        )
    }
}

@Composable
private fun LibraryPlaceholder(
    type: String, guest: Boolean, openSettings: () -> Unit, openDetail: (AppRoute.Detail) -> Unit
) {
    val tv = type == MediaType.TV
    val label = if (tv) "剧集" else "电影"
    CenteredPage(QuarkInsets.Zero) {
        Text("${label}片库", style = MaterialTheme.typography.headlineMedium)
        if (guest) Text("临时游客会话，观看记录不会保存", color = QuarkTheme.palette.sub)
        Button(onClick = {
            val title = "示例$label"
            openDetail(if (tv) AppRoute.TvDetail("demo-tv", title, title, true, "0")
                else AppRoute.MovieDetail("demo-movie", title, title, false, "0"))
        }) { Text("查看示例详情") }
        TextButton(onClick = openSettings) {
            Icon(QuarkIcons.Gear, null)
            Spacer(Modifier.width(8.dp))
            Text("设置")
        }
    }
}

@Composable
private fun DetailPlaceholder(route: AppRoute.Detail, goBack: () -> Unit) {
    CenteredPage {
        Text(if (route is AppRoute.TvDetail) "剧集详情" else "电影详情", style = MaterialTheme.typography.titleLarge)
        Text(route.title, textAlign = TextAlign.Center)
        Button(onClick = goBack) { Text("返回片库") }
    }
}
