package com.quarkmedia.player.domain

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** Short-lived values. Avoid data-class toString() for names, URLs or credentials. */
class AccountKey(private val value: String) {
    init { require(value.isNotBlank()) }
    fun sameAs(other: AccountKey) = value == other.value
}

class LoginChallenge(val link: String, internal val token: String)
class Entry(val fid: String, val name: String, val folder: Boolean, val bytes: Long = 0)
class Page(val items: List<Entry>, val more: Boolean)
class Stream(
    val quality: String,
    val uri: String,
    internal val credential: String = "",
    val hls: Boolean = false
)
class Access(val account: AccountKey, val root: Page)

enum class Issue(val message: String) {
    NETWORK("连接失败，请检查网络后重试"),
    TIMEOUT("请求超时，请检查网络后重试"),
    BUSY("服务暂时不可用，请稍后重试"),
    EXPIRED("二维码已过期，请重新获取"),
    UNCONFIRMED("尚未完成授权，请重新扫码"),
    SESSION("登录已失效，请重新扫码"),
    IDENTITY("未能确认账号身份，已暂停读取个人数据"),
    FORBIDDEN("当前账号没有访问权限"),
    MISSING("文件或目录已不存在"),
    EMPTY("当前文件没有可用的播放画质"),
    UNSUPPORTED("暂时无法识别服务返回的数据"),
    UNTRUSTED("请求地址不受信任，已停止访问"),
    REPEAT("网盘返回重复的分页，已停止加载"),
    VIDEO("无法播放该视频，请更换画质或重试")
}
class CloudError(val issue: Issue) : Exception(issue.name)

sealed interface Scan {
    data object Waiting : Scan
    data object Expired : Scan
    class Confirmed(internal val ticket: String) : Scan
}

interface Drive {
    suspend fun begin(): LoginChallenge
    suspend fun poll(code: LoginChallenge): Scan
    suspend fun authorize(confirmed: Scan.Confirmed): AccountKey
    suspend fun list(folder: String, page: Int): Page
    suspend fun streams(entry: Entry): List<Stream>
    fun close()
}

enum class SignInStep { WAITING, VERIFYING, READING }

class SignIn(private val drive: Drive, private val wait: suspend (Long) -> Unit = { delay(it) }) {
    suspend fun complete(code: LoginChallenge, onStep: (SignInStep) -> Unit): Access {
        onStep(SignInStep.WAITING)
        // A new QR starts an independent session. Never retry an old ticket after a refresh.
        val approved = withTimeoutOrNull(180_000) { waitForApproval(code) }
            ?: throw CloudError(Issue.EXPIRED)
        onStep(SignInStep.VERIFYING)
        val identity = drive.authorize(approved)
        onStep(SignInStep.READING)
        return Access(identity, drive.list("0", 1))
    }

    private suspend fun waitForApproval(code: LoginChallenge): Scan.Confirmed {
        var failures = 0
        while (true) {
            wait(2_000)
            val scan = try {
                drive.poll(code).also { failures = 0 }
            } catch (e: CloudError) {
                if (e.issue !in setOf(Issue.NETWORK, Issue.TIMEOUT) || ++failures >= 3) throw e
                continue
            }
            when (scan) {
                Scan.Waiting -> Unit
                Scan.Expired -> throw CloudError(Issue.EXPIRED)
                is Scan.Confirmed -> return scan
            }
        }
    }
}

fun mergePages(old: List<Entry>, next: Page): Page {
    val seen = old.mapTo(mutableSetOf()) { it.fid }
    val fresh = next.items.filter { seen.add(it.fid) }
    if (fresh.isEmpty() && next.more) throw CloudError(Issue.REPEAT)
    return Page(old + fresh, next.more)
}

fun String.qualityLabel() = when (lowercase()) {
    "normal" -> "流畅"
    "low" -> "标清"
    "high" -> "高清"
    "super" -> "超清"
    "2k" -> "2K"
    "4k" -> "4K"
    else -> take(12).ifBlank { "默认" }
}
