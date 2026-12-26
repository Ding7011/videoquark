package com.quarkmedia.player.data

import com.quarkmedia.player.domain.CloudError
import com.quarkmedia.player.domain.Issue
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.*
import org.json.JSONObject
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal val driveHosts = setOf("uop.quark.cn", "pan.quark.cn", "drive-pc.quark.cn")
internal val playbackNames = setOf("__puus", "Video-Auth")
private val HttpUrl.isDriveOrigin get() = isHttps && host in driveHosts

class StoredCookie(
    val name: String,
    val value: String,
    val domain: String,
    val path: String,
    val expiresAt: Long,
    val hostOnly: Boolean,
    val secure: Boolean,
    val httpOnly: Boolean
)

interface SessionCookieStore {
    fun load(): List<StoredCookie>
    fun save(cookies: List<StoredCookie>)
    fun clear()
}

interface RevocableCookieStore : SessionCookieStore {
    fun revoke()
}

class InMemoryCookieStore : SessionCookieStore {
    private var records = emptyList<StoredCookie>()

    @Synchronized fun snapshot() = records.toList()
    @Synchronized fun seed(cookies: List<StoredCookie>) { records = cookies.toList() }
    override fun load() = snapshot()
    override fun save(cookies: List<StoredCookie>) = seed(cookies)
    override fun clear() = seed(emptyList())
}

private fun StoredCookie.toAccountCookie(now: Long): Cookie? {
    val host = domain.removePrefix(".").lowercase()
    if (expiresAt <= now || name in playbackNames || (host !in driveHosts && host != "quark.cn")) return null
    if (name.isEmpty() || name.any { it !in '!'..'~' || it == ';' || it == '=' } ||
        value.any { it !in ' '..'~' || it == ';' }) return null
    return try {
        Cookie.Builder().name(name).value(value).path(path).expiresAt(expiresAt).apply {
            if (this@toAccountCookie.hostOnly) hostOnlyDomain(host) else domain(host)
            if (this@toAccountCookie.secure) secure()
            if (this@toAccountCookie.httpOnly) httpOnly()
        }.build()
    } catch (_: IllegalArgumentException) {
        null
    }
}

private typealias CookieKey = Triple<String, String, String>

private fun MutableMap<CookieKey, Cookie>.mergeCookie(cookie: Cookie, now: Long): Boolean {
    val key = CookieKey(cookie.name, cookie.domain, cookie.path)
    if (cookie.expiresAt <= now) return remove(key) != null
    return put(key, cookie) != cookie
}

/** Private to one authorization attempt. OkHttp also calls this for intermediate redirects. */
internal class SessionCookies(
    private val store: SessionCookieStore? = null,
    private val now: () -> Long = System::currentTimeMillis
) : CookieJar {
    private val cookies = linkedMapOf<CookieKey, Cookie>()
    private var closed = false

    @Synchronized fun restore(): Boolean {
        if (closed) return false
        val saved = store?.load() ?: return hasValidSession()
        val time = now()
        cookies.clear()
        for (record in saved) {
            val cookie = record.toAccountCookie(time) ?: continue
            cookies.mergeCookie(cookie, time)
        }
        return cookies.isNotEmpty()
    }

    @Synchronized
    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        if (closed || !url.isDriveOrigin) return
        val time = now()
        var changed = this.cookies.values.removeAll { it.expiresAt <= time }
        for (cookie in cookies) {
            if (cookie.name in playbackNames) continue
            if (this.cookies.mergeCookie(cookie, time)) changed = true
        }
        if (changed) store?.save(snapshot())
    }

    @Synchronized fun snapshot(): List<StoredCookie> {
        val time = now()
        return cookies.values.filter { it.expiresAt > time }.map {
            StoredCookie(it.name, it.value, it.domain, it.path, it.expiresAt, it.hostOnly, it.secure, it.httpOnly)
        }
    }

    @Synchronized
    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        if (closed || !url.isDriveOrigin) return emptyList()
        val time = now()
        return cookies.values.filter { it.expiresAt > time && it.matches(url) }.sortedByDescending { it.path.length }
    }

    @Synchronized fun hasValidSession(): Boolean {
        val time = now()
        return !closed && cookies.values.any { it.expiresAt > time }
    }

    @Synchronized fun close() {
        closed = true
        (store as? RevocableCookieStore)?.revoke()
        cookies.clear()
    }

    @Synchronized fun clear() {
        try {
            if (!closed) store?.clear()
        } finally {
            close()
        }
    }
}

internal fun extractMediaCookie(response: Response, now: Long = System.currentTimeMillis()): String {
    val media = linkedMapOf<CookieKey, Cookie>()
    val hops = generateSequence(response) { it.priorResponse }.toList()
    for (hop in hops.asReversed()) {
        for (cookie in Cookie.parseAll(hop.request.url, hop.headers)) {
            if (cookie.name in playbackNames) media.mergeCookie(cookie, now)
        }
    }
    return media.values.filter { it.expiresAt > now && it.matches(response.request.url) }
        .sortedByDescending { it.path.length }
        .distinctBy { it.name }
        .joinToString("; ") { "${it.name}=${it.value}" }
}

internal class UntrustedOriginException(message: String) : IOException(message)

private fun Response.hasTrustedOrigin(): Boolean {
    if (!request.url.isDriveOrigin) return false
    if (!isRedirect) return true
    val location = header("Location") ?: return true
    return request.url.resolve(location)?.isDriveOrigin == true
}

private val originGuard = Interceptor { chain ->
    val request = chain.request()
    if (!request.url.isDriveOrigin) throw UntrustedOriginException("Untrusted origin")
    val response = chain.proceed(request)
    // Reject the Location before OkHttp connects to the next host or returns a blocked downgrade.
    if (generateSequence(response) { it.priorResponse }.any { !it.hasTrustedOrigin() }) {
        response.close()
        throw UntrustedOriginException("Untrusted redirect")
    }
    response
}

internal fun driveClient(jar: SessionCookies): OkHttpClient = OkHttpClient.Builder()
    .cookieJar(jar)
    .followSslRedirects(false)
    .connectTimeout(10, TimeUnit.SECONDS)
    .callTimeout(22, TimeUnit.SECONDS)
    .addInterceptor(originGuard)
    .addNetworkInterceptor(originGuard)
    .build()

class NetworkDiagnostic(
    val stage: String,
    val statusCode: Int?,
    val redirects: Int,
    val durationMs: Long,
    val hasSessionCookie: Boolean,
    val hasMediaCookie: Boolean,
    val issue: Issue? = null
) {
    init {
        require(stage in setOf("begin", "poll", "authorize", "list", "streams"))
    }

    override fun toString() = "NetworkDiagnostic(stage=$stage, statusCode=$statusCode, redirects=$redirects, " +
        "durationMs=$durationMs, hasSessionCookie=$hasSessionCookie, hasMediaCookie=$hasMediaCookie, issue=$issue)"
}

internal class Payload(val json: JSONObject, val mediaCookie: String)

/** Closing an idle TLS connection may write a close alert. Never do this on the UI thread. */
internal fun OkHttpClient.releaseAsync() {
    dispatcher.executorService.execute {
        dispatcher.cancelAll()
        connectionPool.evictAll()
    }
}

private fun Exception.asCloudError(): CloudError = when {
    this is UntrustedOriginException || cause is UntrustedOriginException -> CloudError(Issue.UNTRUSTED)
    this is CloudError -> this
    this is InterruptedIOException -> CloudError(Issue.TIMEOUT)
    this is IOException -> CloudError(Issue.NETWORK)
    else -> CloudError(Issue.UNSUPPORTED)
}

internal suspend fun OkHttpClient.fetch(
    request: Request,
    now: () -> Long = System::currentTimeMillis,
    allowEmptyOnBadRequest: Boolean = false,
    onHeaders: (Int, Int, Boolean) -> Unit = { _, _, _ -> }
): Payload = suspendCancellableCoroutine { cont ->
    val active = newCall(request)
    cont.invokeOnCancellation { dispatcher.executorService.execute { active.cancel() } }
    active.enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            cont.resumeWithException(e.asCloudError())
        }

        override fun onResponse(call: Call, response: Response) {
            try {
                val payload = response.use { res ->
                    val media = extractMediaCookie(res, now())
                    val redirects = generateSequence(res.priorResponse) { it.priorResponse }.count()
                    onHeaders(res.code, redirects, media.isNotEmpty())
                    val retryAfter = res.header("Retry-After")
                    if (res.code == 400) {
                        val body = try { JSONObject(res.body?.string().orEmpty()) } catch (_: Exception) { null }
                        Responses.checkStatus(res.code, body, allowEmptyOnBadRequest, retryAfter)
                        throw CloudError(Issue.UNSUPPORTED)
                    }
                    Responses.checkStatus(res.code, retryAfterHeader = retryAfter)
                    val body = JSONObject(res.body?.string().orEmpty())
                    Responses.checkStatus(res.code, body, allowEmptyOnBadRequest, retryAfter)
                    Payload(body, media)
                }
                cont.resume(payload)
            } catch (e: Exception) {
                cont.resumeWithException(e.asCloudError())
            }
        }
    })
}
