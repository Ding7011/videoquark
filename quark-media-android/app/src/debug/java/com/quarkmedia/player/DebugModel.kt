package com.quarkmedia.player

import android.app.Application
import android.content.Context
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.util.UnstableApi
import com.quarkmedia.player.data.QuarkDrive
import com.quarkmedia.player.data.Responses
import com.quarkmedia.player.data.driveClient
import com.quarkmedia.player.data.fetch
import com.quarkmedia.player.data.local.*
import com.quarkmedia.player.domain.*
import com.quarkmedia.player.player.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.OkHttpClient
import okhttp3.Request

class ResumeSummary(val mediaType: String, val positionMs: Long, val durationMs: Long, val completed: Boolean)

sealed interface Screen {
    data object Welcome : Screen
    class Login(val code: LoginChallenge? = null, val step: SignInStep? = null,
                val problem: Issue? = null, val failedAt: SignInStep? = null,
                val diagnostic: String = "") : Screen
    data class Browser(
        val folder: Entry, val entries: List<Entry>, val more: Boolean,
        val page: Int = 1, val busy: Boolean = false, val error: Issue? = null,
        val seenRawFids: Set<String> = emptySet(),
        val continueWatching: List<ResumeSummary> = emptyList(),
        val clearHistoryMessage: String? = null
    ) : Screen {
        override fun toString() = "Browser"
    }

    class Watch(
        val entry: Entry, val mediaType: String, val source: ResolvedSource? = null,
        val error: Issue? = null, val sample: Boolean = false
    ) : Screen {
        // The indices in the version picker must match the coordinator, including trailers.
        val items = when (source) {
            is ResolvedSource.SingleFile -> listOf(source.entry)
            is ResolvedSource.Series -> source.plan.items.map { it.entry }
            is ResolvedSource.MovieFolder -> source.features + source.extras
            null -> emptyList()
        }
    }
}

@UnstableApi
class DebugModel(app: Application) : AndroidViewModel(app) {
    private val database = MediaDatabase.create(app)
    private val accountStore = AccountStore(database)
    private val secretVault = SecretVault(app)
    val playback = PlaybackSession(app)
    private val tasks = viewModelScope
    private val visible = MutableStateFlow<Screen>(Screen.Welcome)
    val screen = visible.asStateFlow()
    private var client: QuarkDrive? = null
    private var activeCoordinator: PlaybackCoordinator? = null
    private val idleState = MutableStateFlow(CoordinatorState()).asStateFlow()
    val coordinatorState get() = activeCoordinator?.state ?: idleState
    private var work: Job? = null
    private var generation = 0L
    private var leaving = false
    private var background = false
    private var lastIdentity: AccountKey? = null
    var sameAccount: Boolean? = null
        private set
    var guestSession: Boolean = false
        private set
    var diagnosticSummary: String = ""
        private set
    var fullscreen by mutableStateOf(false)
        private set
    var progressWarning by mutableStateOf(false)
        private set
    private val stack = mutableListOf<Screen.Browser>()
    val canBack get() = stack.size > 1

    init {
        // Authorization needs a fresh scan ticket. For restoration, query identity with
        // the restored drive's own cookie jar and origin checks, without replaying a ticket.
        lateinit var http: OkHttpClient
        val drive = QuarkDrive(secretVault) { jar -> driveClient(jar).also { http = it } }
        client = drive
        runTask({ issue ->
            val transient = issue == Issue.NETWORK || issue == Issue.TIMEOUT || issue == Issue.BUSY
            changeSession(clearCookies = !transient)
        }) { isCurrent ->
            if (!withContext(Dispatchers.IO) { drive.restoreSession() }) throw CloudError(Issue.UNCONFIRMED)
            visible.value = Screen.Login(step = SignInStep.READING)
            val root = drive.list("0", 1)
            visible.value = Screen.Login(step = SignInStep.VERIFYING)
            val account = restoredIdentity(http)
            enterBrowser(drive, SessionAccess(account, root), isCurrent)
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
            if (e.issue != Issue.IDENTITY && e.issue != Issue.UNSUPPORTED && e.issue != Issue.MISSING) throw e
            identity("https://drive-pc.quark.cn/1/clouddrive/member?pr=ucpro&fr=pc&fetch_subscribe=true&fetch_identity=true")
        }
    }

    private fun summarize(drive: QuarkDrive): String {
        val last = drive.diagnostics().lastOrNull()
        val net = last?.let { "${it.stage} HTTP=${it.statusCode ?: "-"} hop=${it.redirects} cookie=${it.hasSessionCookie}" }.orEmpty()
        return listOf(net, drive.lastIdentitySchema()).filter { it.isNotBlank() }.joinToString("\n")
    }

    private fun cancel() {
        generation++
        work?.cancel()
        work = null
    }

    private fun runTask(failed: (Issue) -> Unit, block: suspend (() -> Boolean) -> Unit) {
        cancel()
        val version = generation
        val isCurrent = { version == generation }
        work = tasks.launch {
            try {
                block(isCurrent)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isCurrent()) failed((e as? CloudError)?.issue ?: Issue.UNSUPPORTED)
            }
        }
    }

    fun openQuark(context: Context, link: String): Boolean = OfficialQuarkLauncher.launchLogin(context, link)

    fun login(compare: Boolean = false) {
        changeSession(keepIdentity = compare || screen.value is Screen.Login) {
            val drive = QuarkDrive(secretVault).also { client = it }
            visible.value = Screen.Login()
            var step: SignInStep? = null
            runTask({ issue ->
                val diag = summarize(drive)
                changeSession(keepIdentity = true) {
                    diagnosticSummary = diag
                    visible.value = Screen.Login(problem = issue, failedAt = step, diagnostic = diag)
                }
            }) { isCurrent ->
                val code = drive.begin()
                val access = SignIn(drive).completeOrGuest(code) {
                    if (!isCurrent()) return@completeOrGuest
                    step = it
                    visible.value = Screen.Login(if (it == SignInStep.WAITING) code else null, it)
                }
                enterBrowser(drive, access, isCurrent)
            }
        }
    }

    private suspend fun enterBrowser(drive: QuarkDrive, access: SessionAccess, isCurrent: () -> Boolean) {
        currentCoroutineContext().ensureActive()
        if (!isCurrent()) return
        val scope = accountStore.activate(access.account)
        val history = recentHistory(scope)
        if (!isCurrent() || !accountStore.isCurrent(scope)) return
        diagnosticSummary = summarize(drive)
        guestSession = !access.persistent
        sameAccount = access.account?.let { lastIdentity?.sameAs(it) }
        if (access.account != null) lastIdentity = access.account
        val page = access.root
        val root = Screen.Browser(Entry("0", "我的网盘", true), page.items, page.more,
            seenRawFids = page.rawFids.ifEmpty { page.items.map { it.fid } }.toSet(), continueWatching = history)
        stack.add(root)
        visible.value = root
    }

    private suspend fun recentHistory(scope: SessionScope): List<ResumeSummary> =
        listOf(MediaType.TV, MediaType.MOVIE).mapNotNull { accountStore.latestUnfinished(scope, it) }
            .sortedByDescending { it.lastWatchedAt }
            .map { ResumeSummary(it.mediaType, it.positionMs, it.durationMs, it.completed) }

    fun clearCurrentAccountHistory() {
        val scope = accountStore.activeScope.value ?: return
        val root = visible.value as? Screen.Browser ?: return
        if (leaving || root.busy || canBack || !scope.persistent) return
        fun finish(cleared: Boolean) {
            if (!accountStore.isCurrent(scope)) return
            val updated = root.copy(
                continueWatching = if (cleared) emptyList() else root.continueWatching,
                clearHistoryMessage = if (cleared) "已清除当前账号的本机观看记录" else "清除失败，请重试"
            )
            stack[0] = updated
            visible.value = updated
        }
        visible.value = root.copy(busy = true, clearHistoryMessage = null)
        runTask({ finish(false) }) { isCurrent ->
            val cleared = accountStore.clearWatchHistory(scope)
            if (isCurrent()) finish(cleared)
        }
    }

    fun list(target: Entry? = null, append: Boolean = false) {
        val drive = client ?: return
        val old = stack.lastOrNull() ?: return
        if (leaving || (visible.value as? Screen.Browser)?.busy != false) return
        val folder = target ?: old.folder
        val page = if (append) old.page + 1 else 1
        visible.value = old.copy(busy = true, error = null, clearHistoryMessage = null)
        runTask({ issue ->
            visible.value = old.copy(error = issue, clearHistoryMessage = null)
        }) { isCurrent ->
            val loaded = drive.list(folder.fid, page)
            currentCoroutineContext().ensureActive()
            if (!isCurrent()) return@runTask
            val next = if (append) {
                val merged = mergePages(old.entries, old.seenRawFids, loaded)
                old.copy(entries = merged.items, more = merged.more, page = page,
                    seenRawFids = merged.seenRawFids, clearHistoryMessage = null, error = null)
            } else {
                val raw = loaded.rawFids.ifEmpty { loaded.items.map { it.fid } }.toSet()
                Screen.Browser(folder, loaded.items, loaded.more, page, seenRawFids = raw,
                    continueWatching = if (target == null) old.continueWatching else emptyList())
            }
            if (target == null) stack.removeAt(stack.lastIndex)
            stack.add(next)
            visible.value = next
        }
    }

    fun watch(entry: Entry) {
        val episode = EpisodeParser.parse(listOf(entry)).items.singleOrNull()?.episode
        val type = if (episode == null) MediaType.MOVIE else MediaType.TV
        openSource(entry, type) { _, _ -> ResolvedSource.SingleFile(entry) }
    }

    fun watchFolder(folder: Entry, asMovie: Boolean) {
        openSource(folder, if (asMovie) MediaType.MOVIE else MediaType.TV) { drive, scope ->
            val listing = SourceResolver.listDirectoryEntries(drive, folder.fid)
            // An interrupted listing cannot establish that a previously watched file is missing.
            listing.interrupted?.let { throw it }
            if (asMovie) {
                val last = accountStore.latestForContainer(scope, MediaType.MOVIE, folder.fid)
                SourceResolver.resolveMovie(folder, listing.entries + listing.subfolders, last?.fileFid)
            } else {
                withContext(Dispatchers.Default) {
                    SourceResolver.resolveSeries(listing.entries, listing.subfolders)
                }
            }
        }
    }

    private fun openSource(
        entry: Entry, mediaType: String, resolve: suspend (QuarkDrive, SessionScope) -> ResolvedSource
    ) {
        val drive = client ?: return
        val scope = accountStore.activeScope.value ?: return
        val current = visible.value
        if (leaving || (current as? Screen.Browser)?.busy == true ||
            (current is Screen.Watch && current.error == null)) return
        val coordinator = PlaybackCoordinator(tasks, drive, PlaybackSessionEngine(playback),
            AccountStoreProgressStorage(accountStore), accountStore.activeScope)
        activeCoordinator = coordinator
        progressWarning = false
        visible.value = Screen.Watch(entry, mediaType)
        runTask({ visible.value = Screen.Watch(entry, mediaType, error = it) }) { isCurrent ->
            val source = resolve(drive, scope)
            if (!isCurrent() || !accountStore.isCurrent(scope)) return@runTask
            val page = Screen.Watch(entry, mediaType, source)
            visible.value = page
            when (source) {
                is ResolvedSource.SingleFile ->
                    coordinator.open(mediaType, entry.fid, page.items, initialIndex = 0, allowAutoNext = false)
                is ResolvedSource.Series ->
                    coordinator.open(MediaType.TV, entry.fid, page.items, initialIndex = null, allowAutoNext = true)
                is ResolvedSource.MovieFolder -> {
                    if (source.lastFileMissing || source.ambiguous) return@runTask
                    val recommended = source.recommended ?: return@runTask
                    coordinator.open(MediaType.MOVIE, entry.fid, page.items,
                        initialIndex = page.items.indexOf(recommended), allowAutoNext = false)
                }
            }
        }
    }

    private fun command(action: suspend PlaybackCoordinator.() -> Unit) {
        val coordinator = activeCoordinator ?: return
        if (leaving) return
        tasks.launch {
            try {
                coordinator.action()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (coordinator === activeCoordinator) progressWarning = true
            }
        }
    }

    fun selectEpisode(index: Int) {
        val page = visible.value as? Screen.Watch ?: return
        if (index !in page.items.indices) return
        command {
            if (state.value.items.isEmpty() && page.source is ResolvedSource.MovieFolder) {
                // The first explicit choice must load only that file's history.
                open(MediaType.MOVIE, page.entry.fid, page.items, initialIndex = index, allowAutoNext = false)
            } else if (index != state.value.currentIndex) {
                selectEpisode(index)
            }
        }
    }

    fun quality(index: Int) = command { selectQuality(index) }

    fun manualRetry() {
        val page = visible.value as? Screen.Watch ?: return
        when {
            page.sample -> sample()
            page.error != null && page.entry.folder -> watchFolder(page.entry, page.mediaType == MediaType.MOVIE)
            page.error != null -> watch(page.entry)
            else -> command { manualRetry() }
        }
    }

    fun onProgressTick(positionMs: Long, durationMs: Long, playing: Boolean, foreground: Boolean, scrubbing: Boolean) =
        command { onProgressTick(positionMs, durationMs, playing, foreground, scrubbing) }

    fun onPaused() = command { onPaused() }
    fun onEnded() = command { onEnded() }

    fun onForeground() {
        background = false
        activeCoordinator?.onForeground() ?: playback.foreground()
    }

    fun onBackground() {
        if (background) return
        background = true
        tasks.launch {
            val coordinator = activeCoordinator
            try {
                coordinator?.onBackground() ?: playback.background()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                progressWarning = true
            } finally {
                // A quick return may overtake a queued progress write.
                if (!background && activeCoordinator === coordinator) onForeground()
            }
        }
    }

    fun sample() {
        changeSession(clearCookies = false) {
            val stream = Stream("sample", "asset:///sample.mp4")
            playback.start(stream, SystemClock.elapsedRealtime())
            visible.value = Screen.Watch(Entry("sample", "本地测试片", false), MediaType.MOVIE, sample = true)
        }
    }

    fun enterFullscreen() {
        if (!leaving && visible.value is Screen.Watch) fullscreen = true
    }

    fun exitFullscreen() {
        fullscreen = false
    }

    fun back() {
        if (leaving) return
        when (visible.value) {
            is Screen.Login -> reset()
            is Screen.Watch -> {
                if (fullscreen) return exitFullscreen()
                transition({
                    releasePlayback(logout = false)
                    val scope = accountStore.activeScope.value
                    if (scope != null && stack.isNotEmpty()) {
                        val root = stack.first()
                        stack[0] = try {
                            root.copy(continueWatching = recentHistory(scope), clearHistoryMessage = null)
                        } catch (_: Exception) {
                            root.copy(continueWatching = emptyList(), clearHistoryMessage = "观看记录读取失败")
                        }
                    }
                }) { visible.value = stack.lastOrNull() ?: Screen.Welcome }
            }
            is Screen.Browser -> if (canBack) {
                cancel()
                stack.removeAt(stack.lastIndex)
                visible.value = stack.last()
            } else reset()
            else -> Unit
        }
    }

    fun reset(keepIdentity: Boolean = false) = logout(keepIdentity)

    fun logout(keepIdentity: Boolean = false) = changeSession(keepIdentity)

    private fun changeSession(keepIdentity: Boolean = false, clearCookies: Boolean = true, next: () -> Unit = {}) {
        transition({ releaseSession(keepIdentity, clearCookies) }) {
            visible.value = Screen.Welcome
            next()
        }
    }

    // Finish writes and retire the old cookie jar before a new login can use the vault.
    private fun transition(cleanup: suspend () -> Unit, next: () -> Unit) {
        if (leaving) return
        leaving = true
        cancel()
        exitFullscreen()
        tasks.launch {
            withContext(NonCancellable) { cleanup() }
            ensureActive()
            leaving = false
            next()
        }
    }

    private suspend fun releasePlayback(logout: Boolean) {
        try {
            if (logout) activeCoordinator?.prepareForLogout() else activeCoordinator?.onLeave()
        } catch (_: Exception) {
            progressWarning = true
        } finally {
            activeCoordinator = null
            playback.stop()
        }
    }

    private suspend fun releaseSession(keepIdentity: Boolean, clearCookies: Boolean) {
        releasePlayback(logout = true)
        accountStore.deactivate()
        val drive = client
        client = null
        withContext(Dispatchers.IO) {
            if (clearCookies) drive?.clearSession() ?: secretVault.clear() else drive?.close()
        }
        stack.clear()
        if (!keepIdentity) lastIdentity = null
        sameAccount = null
        guestSession = false
        diagnosticSummary = ""
        progressWarning = false
    }

    override fun onCleared() {
        // The ViewModel scope is cancelled before this callback. Drain any non-cancellable
        // leave/logout first, and keep player operations on Main until the final save completes.
        CoroutineScope(Dispatchers.Main.immediate).launch {
            tasks.coroutineContext.job.cancelAndJoin()
            try {
                releaseSession(keepIdentity = false, clearCookies = false)
                visible.value = Screen.Welcome
            } finally {
                withContext(Dispatchers.IO) { database.close() }
            }
        }
    }
}
