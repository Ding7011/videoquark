package com.quarkmedia.player

import android.app.Application
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.util.UnstableApi
import com.quarkmedia.player.data.QuarkDrive
import com.quarkmedia.player.domain.*
import com.quarkmedia.player.player.PlaybackSession
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

sealed interface Screen {
    data object Welcome : Screen
    class Login(val code: LoginChallenge? = null, val step: SignInStep? = null,
                val problem: Issue? = null, val failedAt: SignInStep? = null,
                val diagnostic: String = "") : Screen
    class Browser(val folder: Entry, val entries: List<Entry>, val more: Boolean,
                  val page: Int = 1, val busy: Boolean = false, val error: Issue? = null,
                  val seenRawFids: Set<String> = emptySet()) : Screen
    class Watch(val entry: Entry, val streams: List<Stream> = emptyList(), val index: Int = 0,
                val error: Issue? = null, val sample: Boolean = false) : Screen
}

@UnstableApi
class DebugModel(app: Application) : AndroidViewModel(app) {
    val playback = PlaybackSession(app)
    private val visible = MutableStateFlow<Screen>(Screen.Welcome)
    val screen = visible.asStateFlow()
    private var client: Drive? = null
    private var work: Job? = null
    private var generation = 0L
    private var lastIdentity: AccountKey? = null
    var sameAccount: Boolean? = null
        private set
    var guestSession: Boolean = false
        private set
    var diagnosticSummary: String = ""
        private set
    private val stack = mutableListOf<Screen.Browser>()
    val canBack get() = stack.size > 1

    private fun summarize(drive: QuarkDrive): String {
        val last = drive.diagnostics().lastOrNull()
        val net = last?.let { "${it.stage} HTTP=${it.statusCode ?: "-"} hop=${it.redirects} cookie=${it.hasSessionCookie}" }.orEmpty()
        return listOf(net, drive.identityDetail().ifBlank { drive.lastIdentitySchema() }).filter { it.isNotBlank() }.joinToString("\n")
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
        work = viewModelScope.launch {
            try {
                block(isCurrent)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isCurrent()) failed((e as? CloudError)?.issue ?: Issue.UNSUPPORTED)
            }
        }
    }

    fun login(compare: Boolean = false) {
        reset(keepIdentity = compare || screen.value is Screen.Login)
        val drive = QuarkDrive().also { client = it }
        visible.value = Screen.Login()
        var step: SignInStep? = null
        runTask({ issue ->
            val diag = summarize(drive)
            diagnosticSummary = diag
            drive.close()
            if (client === drive) client = null
            visible.value = Screen.Login(problem = issue, failedAt = step, diagnostic = diag)
        }) { isCurrent ->
            val code = drive.begin()
            val access = SignIn(drive).completeOrGuest(code) {
                if (!isCurrent()) return@completeOrGuest
                step = it
                visible.value = Screen.Login(if (it == SignInStep.WAITING) code else null, it)
            }
            currentCoroutineContext().ensureActive()
            if (!isCurrent()) return@runTask
            diagnosticSummary = summarize(drive)
            guestSession = !access.persistent
            sameAccount = access.account?.let { lastIdentity?.sameAs(it) }
            if (access.account != null) lastIdentity = access.account
            val raw = access.root.rawFids.ifEmpty { access.root.items.map { it.fid } }.toSet()
            val root = Screen.Browser(Entry("0", "我的网盘", true), access.root.items, access.root.more, seenRawFids = raw)
            stack.add(root)
            visible.value = root
        }
    }

    fun list(target: Entry? = null, append: Boolean = false) {
        val drive = client ?: return
        val old = stack.lastOrNull() ?: return
        val folder = target ?: old.folder
        val page = if (append) old.page + 1 else 1
        visible.value = Screen.Browser(old.folder, old.entries, old.more, old.page, busy = true, seenRawFids = old.seenRawFids)
        runTask({ issue ->
            visible.value = Screen.Browser(old.folder, old.entries, old.more, old.page, error = issue, seenRawFids = old.seenRawFids)
        }) { isCurrent ->
            val loaded = drive.list(folder.fid, page)
            currentCoroutineContext().ensureActive()
            if (!isCurrent()) return@runTask
            val next = if (append) {
                val merged = mergePages(old.entries, old.seenRawFids, loaded)
                Screen.Browser(folder, merged.items, merged.more, page, seenRawFids = merged.seenRawFids)
            } else {
                val raw = loaded.rawFids.ifEmpty { loaded.items.map { it.fid } }.toSet()
                Screen.Browser(folder, loaded.items, loaded.more, page, seenRawFids = raw)
            }
            if (target == null) stack.removeAt(stack.lastIndex)
            stack.add(next)
            visible.value = next
        }
    }

    fun watch(entry: Entry) {
        val drive = client ?: return
        val from = SystemClock.elapsedRealtime()
        playback.stop()
        visible.value = Screen.Watch(entry)
        runTask({ visible.value = Screen.Watch(entry, error = it) }) { isCurrent ->
            val choices = drive.streams(entry)
            currentCoroutineContext().ensureActive()
            if (!isCurrent()) return@runTask
            playback.start(choices.first(), from)
            visible.value = Screen.Watch(entry, choices)
        }
    }

    fun quality(index: Int) {
        val current = visible.value as? Screen.Watch ?: return
        val stream = current.streams.getOrNull(index) ?: return
        if (current.index == index) return
        val position = playback.player?.currentPosition ?: 0L
        val keepPlaying = playback.player?.playWhenReady == true
        playback.start(stream, SystemClock.elapsedRealtime(), position, autoPlay = keepPlaying)
        visible.value = Screen.Watch(current.entry, current.streams, index)
    }

    fun sample() {
        reset()
        val stream = Stream("sample", "asset:///sample.mp4")
        playback.start(stream, SystemClock.elapsedRealtime())
        visible.value = Screen.Watch(Entry("sample", "本地测试片", false), listOf(stream), sample = true)
    }

    fun back() {
        cancel()
        when (visible.value) {
            is Screen.Login -> reset()
            is Screen.Watch -> {
                playback.stop()
                visible.value = stack.lastOrNull() ?: Screen.Welcome
            }
            is Screen.Browser -> if (stack.size > 1) {
                stack.removeAt(stack.lastIndex)
                visible.value = stack.last()
            } else reset()
            else -> Unit
        }
    }

    fun reset(keepIdentity: Boolean = false) {
        cancel()
        playback.stop()
        client?.close()
        client = null
        stack.clear()
        if (!keepIdentity) lastIdentity = null
        sameAccount = null
        guestSession = false
        diagnosticSummary = ""
        visible.value = Screen.Welcome
    }

    override fun onCleared() = reset()
}
