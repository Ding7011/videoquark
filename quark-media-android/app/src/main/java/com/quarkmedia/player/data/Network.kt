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

/** Private to one authorization attempt. OkHttp also calls this for intermediate redirects. */
internal class SessionCookies : CookieJar {
    private val cookies = mutableListOf<Cookie>()
    private var closed = false

    @Synchronized
    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        if (closed || !url.isHttps || url.host !in driveHosts) return
        for (cookie in cookies) {
            if (cookie.name in playbackNames) continue
            this.cookies.removeAll { it.name == cookie.name && it.domain == cookie.domain && it.path == cookie.path }
            if (cookie.expiresAt > System.currentTimeMillis()) this.cookies += cookie
        }
    }

    @Synchronized
    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        if (closed || !url.isHttps || url.host !in driveHosts) return emptyList()
        val now = System.currentTimeMillis()
        return cookies.filter { it.expiresAt > now && it.matches(url) }.sortedByDescending { it.path.length }
    }

    @Synchronized fun clear() {
        closed = true
        cookies.clear()
    }
}

internal val playbackNames = setOf("__puus", "Video-Auth")

internal fun driveClient(jar: SessionCookies): OkHttpClient = OkHttpClient.Builder()
    .cookieJar(jar)
    .followSslRedirects(false)
    .connectTimeout(10, TimeUnit.SECONDS)
    .callTimeout(22, TimeUnit.SECONDS)
    .addInterceptor { chain ->
        val url = chain.request().url
        if (!url.isHttps || url.host !in driveHosts) throw IOException("Untrusted origin")
        chain.proceed(chain.request())
    }
    .addNetworkInterceptor { chain ->
        val url = chain.request().url
        if (!url.isHttps || url.host !in driveHosts) throw IOException("Untrusted redirect")
        chain.proceed(chain.request())
    }
    .build()

internal class Payload(val json: JSONObject, val mediaCookie: String)

/** Closing an idle TLS connection may write a close alert. Never do this on the UI thread. */
internal fun OkHttpClient.releaseAsync() {
    dispatcher.executorService.execute {
        dispatcher.cancelAll()
        connectionPool.evictAll()
    }
}

internal suspend fun OkHttpClient.fetch(request: Request): Payload = suspendCancellableCoroutine { cont ->
    val active = newCall(request)
    cont.invokeOnCancellation { dispatcher.executorService.execute { active.cancel() } }
    active.enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            cont.resumeWithException(CloudError(if (e is InterruptedIOException) Issue.TIMEOUT else Issue.NETWORK))
        }

        override fun onResponse(call: Call, response: Response) {
            try {
                val payload = response.use { res ->
                    Responses.checkStatus(res.code)
                    val body = JSONObject(res.body?.string().orEmpty())
                    Responses.checkStatus(res.code, body)
                    val media = Cookie.parseAll(res.request.url, res.headers)
                        .filter { it.name in playbackNames && it.expiresAt > System.currentTimeMillis() }
                        .distinctBy { it.name }
                        .joinToString("; ") { it.name + "=" + it.value }
                    Payload(body, media)
                }
                cont.resume(payload)
            } catch (e: Exception) {
                cont.resumeWithException(when (e) {
                    is CloudError -> e
                    is InterruptedIOException -> CloudError(Issue.TIMEOUT)
                    is IOException -> CloudError(Issue.NETWORK)
                    else -> CloudError(Issue.UNSUPPORTED)
                })
            }
        }
    })
}
