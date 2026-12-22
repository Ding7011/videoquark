package com.quarkmedia.player.player

import com.quarkmedia.player.domain.Stream
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import java.io.IOException

/** HTTPS only. A media redirect never inherits account cookies or arbitrary headers. */
internal fun mediaCredential(stream: Stream, target: HttpUrl): String? {
    if (!target.isHttps || target.username.isNotEmpty() || target.password.isNotEmpty()) return null
    val source = stream.uri.toHttpUrl()
    if (!source.isHttps || target.port != 443 || source.port != 443) return null
    fun service(host: String) = host == "quark.cn" || host.endsWith(".quark.cn")
    if (!service(source.host) || !service(target.host)) return null
    return stream.credential.takeIf { it.isNotBlank() }
}

internal fun mediaClient(stream: Stream) = OkHttpClient.Builder()
    .followSslRedirects(false)
    .addNetworkInterceptor { chain ->
        val request = chain.request()
        if (!request.url.isHttps) throw IOException("Unsupported media scheme")
        val next = request.newBuilder().removeHeader("Cookie").removeHeader("Authorization")
        mediaCredential(stream, request.url)?.let { next.header("Cookie", it) }
        chain.proceed(next.build())
    }
    .build()
