package com.quarkmedia.player.player

import com.quarkmedia.player.data.playbackNames
import com.quarkmedia.player.domain.Stream
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit.SECONDS

internal class UntrustedMediaOriginException(message: String) : IOException(message)

private fun HttpUrl.isSafeMediaUrl() = isHttps && username.isEmpty() && password.isEmpty()

private fun HttpUrl.isCredentialOrigin() =
    isSafeMediaUrl() && port == 443 &&
        (host == "quark.cn" || host.endsWith(".quark.cn"))

/** HTTPS only. A media redirect never inherits account cookies or arbitrary headers. */
internal fun mediaCredential(stream: Stream, target: HttpUrl): String? {
    val source = stream.uri.toHttpUrlOrNull() ?: return null
    if (!source.isCredentialOrigin() || !target.isCredentialOrigin()) return null
    // Fail closed if a caller accidentally supplies a full session cookie string.
    return stream.credential.takeIf { value ->
        value.isNotBlank() && value.all { it in ' '..'~' } &&
            value.split(';').all { it.trim().substringBefore('=', "") in playbackNames }
    }
}

private fun Response.hasSafeMediaTarget(): Boolean {
    if (!request.url.isSafeMediaUrl()) return false
    if (!isRedirect) return true
    val location = header("Location")?.takeIf { it.isNotBlank() } ?: return false
    return request.url.resolve(location)?.isSafeMediaUrl() == true
}

internal fun mediaClientBuilder(stream: Stream): OkHttpClient.Builder {
    val guard = Interceptor { chain ->
        val request = chain.request()
        if (!request.url.isSafeMediaUrl()) throw UntrustedMediaOriginException("Untrusted media origin")
        val next = request.newBuilder()
            .removeHeader("Cookie")
            .removeHeader("Authorization")
            .removeHeader("Referer")
        mediaCredential(stream, request.url)?.let { next.header("Cookie", it) }
        val response = chain.proceed(next.build())
        // The network interceptor runs before OkHttp follows each redirect.
        if (generateSequence(response) { it.priorResponse }.any { !it.hasSafeMediaTarget() }) {
            response.body?.close()
            throw UntrustedMediaOriginException("Untrusted media redirect")
        }
        response
    }
    return OkHttpClient.Builder()
        .connectTimeout(10, SECONDS)
        .readTimeout(20, SECONDS)
        .followSslRedirects(false)
        .addInterceptor(guard)
        .addNetworkInterceptor(guard)
}

internal fun mediaClient(stream: Stream) = mediaClientBuilder(stream).build()
