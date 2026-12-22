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
                val problem: Issue? = null, val failedAt: SignInStep? = null) : Screen
    class Browser(val folder: Entry, val entries: List<Entry>, val more: Boolean,
                  val page: Int = 1, val busy: Boolean = false, val error: Issue? = null) : Screen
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
    private val stack = mutableListOf<Screen.Browser>()
    val canBack get() = stack.isNotEmpty()

    private fun cancel() {
        generation++
        work?.cancel()
        work = null
    }

    private fun runTask(failed: (Issue) -> Unit, block: suspend () -> Unit) {
        cancel()
        val version = generation
        work = viewModelScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (version == generation) failed((e as? CloudError)?.issue ?: Issue.UNSUPPORTED)
            }
        }
    }

    fun login(compare: Boolean = false) {
        reset(keepIdentity = compare || screen.value is Screen.Login)
        val drive = QuarkDrive().also { client = it }
        visible.value = Screen.Login()
        var step: SignInStep? = null
        runTask({ issue ->
            drive.close()
            if (client === drive) client = null
            visible.value = Screen.Login(problem = issue, failedAt = step)
        }) {
            val code = drive.begin()
            val access = SignIn(drive).complete(code) {
                step = it
                visible.value = Screen.Login(if (it == SignInStep.WAITING) code else null, it)
            }
            currentCoroutineContext().ensureActive()
            sameAccount = lastIdentity?.sameAs(access.account)
            lastIdentity = access.account
            val root = Screen.Browser(Entry("0", "我的网盘", true), access.root.items, access.root.more)
            stack.add(root)
            visible.value = root
        }
    }

    fun list(target: Entry? = null, append: Boolean = false) {
        val drive = client ?: return
        val old = stack.lastOrNull() ?: return
        val folder = target ?: old.folder
        val page = if (append) old.page + 1 else 1
        visible.value = Screen.Browser(old.folder, old.entries, old.more, old.page, busy = true)
        runTask({ issue ->
            visible.value = Screen.Browser(old.folder, old.entries, old.more, old.page, error = issue)
        }) {
            val loaded = drive.list(folder.fid, page)
            currentCoroutineContext().ensureActive()
            val result = if (append) mergePages(old.entries, loaded) else loaded
            val next = Screen.Browser(folder, result.items, result.more, page)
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
        runTask({ visible.value = Screen.Watch(entry, error = it) }) {
            val choices = drive.streams(entry)
            currentCoroutineContext().ensureActive()
            playback.start(choices.first(), from)
            visible.value = Screen.Watch(entry, choices)
        }
    }

    fun quality(index: Int) {
        val current = visible.value as? Screen.Watch ?: return
        val stream = current.streams.getOrNull(index) ?: return
        if (current.index == index) return
        val position = playback.player?.currentPosition ?: 0L
        playback.start(stream, SystemClock.elapsedRealtime(), position)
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
        visible.value = Screen.Welcome
    }

    override fun onCleared() = reset()
}
