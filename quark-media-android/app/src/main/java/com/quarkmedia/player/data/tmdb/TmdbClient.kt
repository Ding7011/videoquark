package com.quarkmedia.player.data.tmdb

import com.quarkmedia.player.BuildConfig
import com.quarkmedia.player.data.local.MediaType
import com.quarkmedia.player.data.local.SecretVault
import java.io.IOException
import java.net.URI
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject

// Kotlin SAMs cannot have generic abstract methods. Keep the typed result on the callback API.
fun interface TmdbTokenSource {
    fun useToken(consume: (String) -> Unit)

    fun <T> withToken(block: (String) -> T): T? {
        var result: T? = null
        useToken { result = block(it) }
        return result
    }
}

class ParsedLibraryTitle(
    val title: String,
    val mainTitle: String,
    val seasonNumber: Int,
    val explicitSeasonNumber: Int? = null
)

data class TmdbQuery(
    val query: String,
    val year: String = "",
    val theatricalFallback: Boolean = false
) {
    override fun toString() = "TmdbQuery"
}

object TmdbNameParser {
    private val videoExt = Regex(
        """\.(mp4|mkv|avi|mov|wmv|flv|rmvb|rm|ts|m2ts|m4v|mpg|mpeg|webm|iso|3gp|vob|f4v|ogm)$""",
        RegexOption.IGNORE_CASE
    )
    private val trailingSeason = Regex("""^(.*?)第(.+?)季$""")
    private val cjkSeasonToken = Regex("""第\s*([零一二三四五六七八九十两0-9]+)\s*[季期]""")
    private val englishSeasonToken = Regex("""(?i)(?<![a-z0-9])(?:season[\s._-]*|s)(\d{1,2})(?![a-z0-9])""")
    private val chineseSeason = Regex("""([一二三四五六七八九]?)十([一二三四五六七八九]?)""")
    private val brackets = Regex("""[(（\[【{]([^)）\]】}]*)[)）\]】}]""")
    private val aliasText = Regex("""[a-zA-Z\u3040-\u30ff]""")
    private val kana = Regex("""[\u3040-\u30ff]""")
    private val hanzi = Regex("""[一-龥]""")
    private val latin = Regex("""[a-zA-Z]""")
    private val pureYear = Regex("""^((?:19|20)\d{2})$""")
    private val multiSpace = Regex("""\s+""")
    internal const val COMPOUND_SUBTITLE_TOKEN =
        """(?:(?:官方|内封|内嵌|外挂|硬|软|特效)+)?(?:简繁英|简英|繁英|简中|繁中|简日|繁日|简繁|简体|繁体|中英双语|中英|双语|多语|中文|英文|日文|国语|粤语|官中|中字)(?:特效|双语|硬|软)?字幕|""" +
            """(?:官方|内封|内嵌|外挂|硬|软|特效)+字幕"""
    internal const val CJK_SPEC_TOKENS =
        """$COMPOUND_SUBTITLE_TOKEN|""" +
            """官方(?:中字|简中|繁中|简繁|双语|双字|正片|压制|译制|国配|原版|版)?|""" +
            """高码率?|原盘|原画|杜比视界|杜比全景声|杜比|臻彩|帧享|高帧率|\d{2,3}帧|""" +
            """无损|满血|双音轨|多音轨|次世代|精校|""" +
            """国英双语|国粤双语|国粤英|国语|粤语|国配|日配|台配|国日|中字|中英双字|双字|""" +
            """简繁英|简英|繁英|简中|繁中|简日|繁日|简繁|简体|繁体|内封|内嵌|外挂|官中|双语|无水印|""" +
            """高清|超清|蓝光|未删减版?|院线版?|导演剪辑版?|导剪版|加长版|重制版?|修复版?|完整版?|纯享版|典藏版|收藏版"""
    private val bracketNoise = Regex(
        """^(?:.*?(?:字幕组|压制组|搬运组?|发布组|汉化组)|(?:更新至|全|共)?\d+[集话話]|完结|合集|全集|""" +
            """(?:$CJK_SPEC_TOKENS)+|资源|电影|剧集|番剧|动画|国漫|日漫|美剧|韩剧|日剧)$""",
        RegexOption.IGNORE_CASE
    )
    // Use ASCII word boundaries like the original JS, including next to Chinese characters.
    private val tech = Regex(
        """(?<![a-z0-9_])(?:4k|8k|2k|2160p|1440p|1080p|720p|480p|uhd|fhd|bluray|blu-ray|bdremux|bdrip|webrip|web-dl|webdl|""" +
            """hdrip|dvdrip|remux|hdr(?:10\+?)?|dolby(?:\s*vision)?|dovi|dv|imax|x264|x265|h\.?264|h\.?265|hevc|av1|""" +
            """ma10p?|hi10p?|flac(?:x\d)?|aac\d?|ac3|eac3|ddp?(?:\d\.\d)?|dts-hd|dts|truehd|atmos|10bit|8bit|60fps|120fps|hq|hd)(?![a-z0-9_])""",
        RegexOption.IGNORE_CASE
    )
    private val edition = Regex("""(?<![一-龥])(?:$CJK_SPEC_TOKENS)+(?![一-龥])""")
    private val separators = Regex("""[._\s\p{Zs}—–《》-]+""")
    private val theatricalMarker = Regex(
        """(?<![一-龥\u3040-\u30ffa-zA-Z0-9])(?:剧场版|劇場版|剧场|劇場)(?![一-龥\u3040-\u30ffa-zA-Z0-9])"""
    )
    private val colonSpace = Regex("""\s*[:：]+\s*""")
    private val yearToken = Regex("""(?:^|[\s._\-()\[\]【】（）])((?:19|20)\d{2})(?=$|[\s._\-()\[\]【】（）])""")
    private val yearSuffix = Regex("""[一-龥a-zA-Z]((?:19|20)\d{2})$""")
    private val titleText = Regex("""[a-zA-Z0-9_一-龥]""")
    private val sizePattern = Regex("""original|[wh][1-9][0-9]*""")
    private val hostPattern = Regex("""[a-z0-9](?:[a-z0-9-]*[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]*[a-z0-9])?)+""")
    internal fun normalizeHost(raw: String, fallback: String): String = raw
        .trim()
        .removePrefix("https://")
        .removePrefix("http://")
        .substringBefore('/')
        .lowercase(Locale.ROOT)
        .takeIf { hostPattern.matches(it) }
        ?: fallback

    private val defaultImageHost: String = normalizeHost(BuildConfig.TMDB_IMAGE_HOST, "image.tmdb.org")
    internal val defaultApiHost: String = normalizeHost(BuildConfig.TMDB_API_HOST, "api.tmdb.org")

    private fun parseSeasonNumber(raw: String): Int? {
        val number = raw.trim().replace('两', '二')
        val digits = "零一二三四五六七八九"
        val value = number.toIntOrNull() ?: chineseSeason.matchEntire(number)?.let {
            val (tens, units) = it.destructured
            digits.indexOf(tens.ifEmpty { "一" }) * 10 + digits.indexOf(units.ifEmpty { "零" })
        } ?: number.singleOrNull()?.let { digits.indexOf(it) }
        return value?.takeIf { it >= 0 }
    }

    fun parseLibraryTitle(rawName: String): ParsedLibraryTitle {
        val title = rawName.trim().replace(videoExt, "").trim()
        val cjkMatches = cjkSeasonToken.findAll(title).toList()
        if (cjkMatches.isNotEmpty()) {
            val explicit = cjkMatches.firstNotNullOfOrNull { parseSeasonNumber(it.groupValues[1]) }
            val main = title.replace(cjkSeasonToken, " ").replace(multiSpace, " ").trim()
            return ParsedLibraryTitle(title, main.ifEmpty { title }, explicit ?: 1, explicit)
        }
        val trailing = trailingSeason.matchEntire(title)
        if (trailing != null) {
            val explicit = parseSeasonNumber(trailing.groupValues[2])
            return ParsedLibraryTitle(title, trailing.groupValues[1].trim(), explicit ?: 1, explicit)
        }
        val engMatch = englishSeasonToken.find(title)
        if (engMatch != null) {
            val explicit = engMatch.groupValues[1].toIntOrNull()?.takeIf { it >= 0 }
            val main = title.replace(englishSeasonToken, " ").replace(multiSpace, " ").trim()
            return ParsedLibraryTitle(title, main.ifEmpty { title }, explicit ?: 1, explicit)
        }
        return ParsedLibraryTitle(title, title, 1, null)
    }

    private fun cleanTags(text: String) = text.replace(tech, " ").replace(edition, " ").trim()

    private fun stripTheatricalMarker(text: String): String? {
        if (!theatricalMarker.containsMatchIn(text)) return null
        val cleaned = text
            .replace(theatricalMarker, " ")
            .replace(colonSpace, " ")
            .replace(multiSpace, " ")
            .trim()
        return cleaned.takeIf { it != text && titleText.containsMatchIn(it) }
    }

    private fun splitBilingualParts(text: String): List<String> {
        val parts = linkedSetOf<String>()
        if ('/' in text) {
            text.split('/').map { it.trim() }.filter { it.length >= 2 && !bracketNoise.matches(it) }
                .forEach { parts.add(it) }
        }
        val tokens = text.split(' ').filter { it.isNotEmpty() }
        if (tokens.size >= 2) {
            val hasKanaToken = tokens.any { kana.containsMatchIn(it) }
            val hasNonKanaToken = tokens.any { !kana.containsMatchIn(it) }
            if (hasKanaToken && hasNonKanaToken) {
                val kanaPart = tokens.filter { kana.containsMatchIn(it) }.joinToString(" ").trim()
                val nonKanaPart = tokens.filterNot { kana.containsMatchIn(it) }.joinToString(" ").trim()
                if (kanaPart.isNotEmpty()) parts.add(kanaPart)
                if (nonKanaPart.isNotEmpty() && titleText.containsMatchIn(nonKanaPart)) parts.add(nonKanaPart)
            }
            // Include mixed Latin+Hanzi tokens (e.g. "FX战士久留美", "JOJO的奇妙冒险") in cjkTokens.
            val cjkTokens = tokens.filter { hanzi.containsMatchIn(it) && !kana.containsMatchIn(it) }
            val latinTokens = tokens.filter { latin.containsMatchIn(it) && !hanzi.containsMatchIn(it) && !kana.containsMatchIn(it) }
            if (cjkTokens.isNotEmpty() && latinTokens.isNotEmpty()) {
                val cjkPart = cjkTokens.joinToString(" ").trim()
                val latinPart = latinTokens.joinToString(" ").trim()
                if (cjkPart.length >= 2 && !bracketNoise.matches(cjkPart)) parts.add(cjkPart)
                if (latinPart.length >= 3 && !bracketNoise.matches(latinPart)) parts.add(latinPart)
            }
        }
        return parts.filter { it != text }
    }

    fun searchCandidates(filename: String): List<TmdbQuery> {
        val aliases = mutableListOf<String>()
        val cjkBrackets = mutableListOf<String>()
        var bracketYear: String? = null
        val name = filename.trim().replace(videoExt, "").replace(brackets) { match ->
            val rawInside = match.groupValues[1].trim()
            val yearHit = pureYear.matchEntire(rawInside)?.groupValues?.get(1)?.takeIf { it.toInt() in 1900..2030 }
            if (yearHit != null) {
                if (bracketYear == null) bracketYear = yearHit
            } else {
                val alias = cleanTags(rawInside).replace(cjkSeasonToken, " ").replace(separators, " ").trim()
                when {
                    alias.isEmpty() -> Unit
                    aliasText.containsMatchIn(alias) -> aliases.add(alias)
                    titleText.containsMatchIn(alias) -> cjkBrackets.add(alias)
                }
            }
            " "
        }
        val title = cleanTags(name).replace(cjkSeasonToken, " ").replace(separators, " ").trim()
        val seen = hashSetOf<Pair<String, String>>()
        val candidates = mutableListOf<TmdbQuery>()
        fun add(query: String, year: String = "", theatricalFallback: Boolean = false) {
            if (query.isNotEmpty() && seen.add(query to year)) {
                candidates.add(TmdbQuery(query, year, theatricalFallback))
            }
        }
        fun addWithOptionalYear(query: String, year: String?, theatricalFallback: Boolean = false) {
            if (query.isEmpty()) return
            if (!year.isNullOrEmpty()) add(query, year, theatricalFallback)
            add(query, "", theatricalFallback)
        }
        val (japanese, other) = aliases.sortedByDescending { it.length }.partition(kana::containsMatchIn)
        if (title.isEmpty()) {
            val (noiseCjk, meaningfulCjk) = cjkBrackets.partition { bracketNoise.matches(it) }
            japanese.forEach { addWithOptionalYear(it, bracketYear) }
            meaningfulCjk.sortedByDescending { it.length }.forEach {
                addWithOptionalYear(it, bracketYear)
                stripTheatricalMarker(it)?.let { stripped ->
                    addWithOptionalYear(stripped, bracketYear, theatricalFallback = true)
                }
            }
            other.filterNot { bracketNoise.matches(it) }.forEach { addWithOptionalYear(it, bracketYear) }
            noiseCjk.forEach { addWithOptionalYear(it, bracketYear) }
            return candidates
        }
        japanese.forEach { add(it) }
        val inlineYear = (yearToken.find(title) ?: yearSuffix.find(title))?.groupValues?.get(1)
            ?.takeIf { it.toInt() in 1900..2030 }
        val effectiveYear = inlineYear ?: bracketYear
        val baseTitle = if (inlineYear != null) {
            add(title)
            val withoutYear = title.replaceFirst(inlineYear, " ").replace(separators, " ").trim()
            if (titleText.containsMatchIn(withoutYear)) {
                add(withoutYear, inlineYear)
                add(withoutYear)
                withoutYear
            } else title
        } else {
            if (bracketYear != null && titleText.containsMatchIn(title)) {
                add(title, bracketYear)
            }
            add(title)
            title
        }
        stripTheatricalMarker(baseTitle)?.let { addWithOptionalYear(it, effectiveYear, theatricalFallback = true) }
        for (part in splitBilingualParts(baseTitle)) {
            addWithOptionalYear(part, effectiveYear)
            stripTheatricalMarker(part)?.let { addWithOptionalYear(it, effectiveYear, theatricalFallback = true) }
        }
        other.forEach { add(it) }
        // For theatrical titles with a substantive subtitle after ':'/'：' (e.g. "小林家的龙丫头：怕寂寞的龙 剧场版"),
        // skip the prefix-only colon truncation so neither TV nor AUTO search falls back to the main TV series.
        val colonIdx = title.indexOfFirst { it == ':' || it == '：' }
        val skipColonPrefix = colonIdx >= 0 && theatricalMarker.containsMatchIn(baseTitle) && run {
            val after = title.substring(colonIdx + 1)
                .replace(theatricalMarker, " ")
                .replace(separators, " ")
                .trim()
            titleText.containsMatchIn(after)
        }
        if (!skipColonPrefix) {
            add(title.substringBefore(':').substringBefore('：').trim())
        }
        return candidates
    }

    fun sourceNameHash(rawName: String): String =
        MessageDigest.getInstance("SHA-256").digest(rawName.toByteArray()).toHexString()

    fun imageUrl(path: String?, size: String = "w500"): String? {
        if (path.isNullOrBlank() || path.startsWith("//")) return null
        val uri = try { URI(path) } catch (_: Exception) { return null }
        val decoded = uri.path ?: return null
        if (!decoded.startsWith('/') || decoded.length < 2 || decoded.contains("//") ||
            decoded.any { it == '\\' || it.isISOControl() } ||
            decoded.split('/').any { it == "." || it == ".." } || uri.fragment != null
        ) return null
        if (uri.isAbsolute) {
            return path.takeIf { uri.scheme == "https" && uri.rawAuthority == "image.tmdb.org" }
        }
        if (!path.startsWith('/') || uri.rawQuery != null || !sizePattern.matches(size)) return null
        return "https://image.tmdb.org/t/p/$size$path"
    }

    /**
     * Rewrites canonical `https://image.tmdb.org/t/p/...` URLs to the configured image proxy host
     * at display time so Room always stores canonical URLs while cached items adapt immediately.
     */
    fun resolveImageUrl(url: String?, host: String = defaultImageHost): String? {
        val canonical = imageUrl(url) ?: return null
        val targetHost = normalizeHost(host, "image.tmdb.org")
        if (targetHost == "image.tmdb.org") return canonical
        if (!canonical.startsWith("https://image.tmdb.org/t/p/")) return canonical
        return "https://$targetHost" + canonical.removePrefix("https://image.tmdb.org")
    }
}

class TmdbMatch(
    val tmdbId: String,
    val seasonNumber: Int,
    val posterUrl: String?,
    val year: String?,
    val rating: String?,
    val overview: String?,
    val mediaType: String = "",
    val genreIds: List<Int> = emptyList(),
    val regionCodes: List<String> = emptyList(),
    val seriesTitle: String? = null,
    val seriesPosterUrl: String? = null
)

class TmdbCollectionRef(
    val collectionId: String,
    val name: String,
    val posterUrl: String? = null,
    val backdropUrl: String? = null
)

class TmdbCollectionDetail(
    val collectionId: String,
    val name: String,
    val overview: String? = null,
    val posterUrl: String? = null,
    val backdropUrl: String? = null
)

sealed interface TmdbCollectionDetailResult {
    class Loaded(val detail: TmdbCollectionDetail) : TmdbCollectionDetailResult
    data object NotFound : TmdbCollectionDetailResult
    data object SkippedNoToken : TmdbCollectionDetailResult
    data object TransientError : TmdbCollectionDetailResult
}

class TmdbBasicMetadata(
    val genreIds: List<Int>,
    val regionCodes: List<String>,
    val posterUrl: String? = null,
    val year: String? = null,
    val rating: String? = null,
    val overview: String? = null,
    val seriesTitle: String? = null,
    val seriesPosterUrl: String? = null,
    val collection: TmdbCollectionRef? = null
)

sealed interface TmdbBackfillResult {
    class Loaded(val metadata: TmdbBasicMetadata) : TmdbBackfillResult
    data object NotFound : TmdbBackfillResult
    data object SkippedNoToken : TmdbBackfillResult
    data object TransientError : TmdbBackfillResult
}

sealed interface TmdbLookupResult {
    class Matched(val match: TmdbMatch) : TmdbLookupResult
    data object NoMatch : TmdbLookupResult
    data object SkippedNoToken : TmdbLookupResult
    data object TransientError : TmdbLookupResult
}

class TmdbCastMember(val name: String, val character: String?, val profileUrl: String?)

class TmdbDetail(
    val title: String?,
    val overview: String?,
    val rating: String?,
    val year: String?,
    val posterUrl: String?,
    val genres: List<String>,
    val cast: List<TmdbCastMember>,
    val collection: TmdbCollectionRef? = null
)

internal class TmdbRequest(val url: HttpUrl, val authorization: String)
internal class TmdbResponse(val code: Int, val body: String = "", val retryAfter: String? = null)
internal fun interface TmdbTransport {
    suspend fun get(request: TmdbRequest): TmdbResponse
}

private class TmdbHttpTransport : TmdbTransport {
    private val client = OkHttpClient.Builder()
        .cookieJar(CookieJar.NO_COOKIES)
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build()

    override suspend fun get(request: TmdbRequest): TmdbResponse {
        val http = Request.Builder().url(request.url)
            .header("Authorization", request.authorization)
            .header("Accept", "application/json")
            .build()
        val call = client.newCall(http)
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        val result = response.use {
                            TmdbResponse(
                                it.code,
                                if (it.isSuccessful) it.body?.string().orEmpty() else "",
                                it.header("Retry-After")
                            )
                        }
                        if (continuation.isActive) continuation.resume(result)
                    } catch (e: Exception) {
                        if (continuation.isActive) continuation.resumeWithException(e)
                    }
                }
            })
        }
    }
}

class TmdbClient internal constructor(
    private val tokenSource: TmdbTokenSource,
    private val transport: TmdbTransport,
    private val clock: () -> Long = System::currentTimeMillis,
    private val delayFn: suspend (Long) -> Unit = { delay(it) },
    private val context: CoroutineContext = EmptyCoroutineContext,
    apiHost: String = "api.tmdb.org"
) {
    constructor(secretVault: SecretVault) : this(
        TmdbTokenSource { block -> secretVault.withTmdbToken(block) },
        TmdbHttpTransport(), context = Dispatchers.IO, apiHost = TmdbNameParser.defaultApiHost
    )

    private val allowedApiHost: String = TmdbNameParser.normalizeHost(apiHost, "api.tmdb.org")
    private val permits = Semaphore(3)
    private val rateLimitedUntilMs = AtomicLong()
    private class NoToken : Exception()

    private fun request(url: HttpUrl): TmdbRequest? {
        if (!url.isHttps || url.host != allowedApiHost || url.port != 443 ||
            url.username.isNotEmpty() || url.password.isNotEmpty() || !url.encodedPath.startsWith("/3/")
        ) return null
        return tokenSource.withToken { raw ->
            val token = raw.trim().replaceFirst(BEARER, "").replace(WHITESPACE, "")
            if (token.isBlank()) throw NoToken()
            if (token.any { it !in '!'..'~' }) return@withToken null
            TmdbRequest(url, "Bearer $token")
        } ?: throw NoToken()
    }

    private suspend fun awaitRateLimit() {
        while (true) {
            val until = rateLimitedUntilMs.get()
            val wait = until - clock()
            if (wait <= 0) return
            delayFn(wait)
            if (rateLimitedUntilMs.get() == until) return
        }
    }

    private fun rateLimit(header: String?) {
        val seconds = header?.trim()?.toLongOrNull()?.takeIf { it >= 0 } ?: 2L
        val until = clock() + seconds.coerceIn(1L, 60L) * 1_000L
        rateLimitedUntilMs.updateAndGet { maxOf(it, until) }
    }

    private sealed interface HttpOutcome {
        class Ok(val json: JSONObject) : HttpOutcome
        data object NotFound : HttpOutcome
        data object Failed : HttpOutcome
    }

    private suspend fun getOutcome(url: HttpUrl): HttpOutcome = permits.withPermit {
        withContext(context) {
            val request = request(url) ?: return@withContext HttpOutcome.Failed
            repeat(2) {
                awaitRateLimit()
                currentCoroutineContext().ensureActive()
                val response = try {
                    transport.get(request)
                } catch (_: Exception) {
                    currentCoroutineContext().ensureActive()
                    delayFn(1_000)
                    return@withContext HttpOutcome.Failed
                }
                when (response.code) {
                    429 -> rateLimit(response.retryAfter)
                    in 200..299 -> return@withContext try {
                        HttpOutcome.Ok(JSONObject(response.body))
                    } catch (_: Exception) {
                        HttpOutcome.Failed
                    }
                    404 -> return@withContext HttpOutcome.NotFound
                    else -> {
                        if (response.code == 408 || response.code in 500..599) delayFn(1_000)
                        return@withContext HttpOutcome.Failed
                    }
                }
            }
            HttpOutcome.Failed
        }
    }

    internal suspend fun get(url: HttpUrl): JSONObject? = (getOutcome(url) as? HttpOutcome.Ok)?.json

    private fun endpoint(path: String) = "https://$allowedApiHost/3/$path".toHttpUrl().newBuilder()
        .addQueryParameter("language", "zh-CN")

    private class MergedMultiQuery(
        val query: String,
        val year: String,
        val theatricalFallback: Boolean
    )

    suspend fun verifyTvSeasonMatch(tmdbId: String, seasonNumber: Int): TmdbLookupResult {
        if (!ID.matches(tmdbId) || seasonNumber < 0) return TmdbLookupResult.TransientError
        return try {
            val show = when (val showOutcome = getOutcome(endpoint("tv/$tmdbId").build())) {
                is HttpOutcome.Ok -> showOutcome.json
                HttpOutcome.NotFound -> return TmdbLookupResult.NoMatch
                HttpOutcome.Failed -> return TmdbLookupResult.TransientError
            }
            val cache = mutableMapOf<Pair<String, Int>, SeasonOutcome>()
            when (val seasonRes = seasonOutcome(tmdbId, seasonNumber, cache)) {
                is SeasonOutcome.Found -> TmdbLookupResult.Matched(
                    metadata(show, tmdbId, seasonNumber, seasonRes.json, MediaType.TV)
                )
                SeasonOutcome.NotFound -> TmdbLookupResult.NoMatch
                SeasonOutcome.TransientError -> TmdbLookupResult.TransientError
            }
        } catch (_: NoToken) {
            TmdbLookupResult.SkippedNoToken
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            TmdbLookupResult.TransientError
        }
    }

    suspend fun matchMedia(
        mediaType: String,
        rawName: String,
        requireSeasonValidation: Boolean = false
    ): TmdbLookupResult {
        if (!MediaType.isValid(mediaType)) return TmdbLookupResult.TransientError
        return try {
            val title = TmdbNameParser.parseLibraryTitle(rawName)
            val tv = mediaType == MediaType.TV
            val isLaterSeason = tv && (title.explicitSeasonNumber ?: 0) >= 2
            val validateTargetSeason = isLaterSeason || (tv && requireSeasonValidation)
            val rawQueries = TmdbNameParser.searchCandidates(if (tv) title.mainTitle else title.title)
            if (rawQueries.isEmpty()) return TmdbLookupResult.TransientError
            // Movie-only theatrical-stripped fallbacks must never be used in TV single-type search.
            val scopedQueries = if (tv) rawQueries.filterNot { it.theatricalFallback } else rawQueries
            if (scopedQueries.isEmpty()) return TmdbLookupResult.NoMatch
            val expectedYear = scopedQueries.firstNotNullOfOrNull { it.year.takeIf(String::isNotEmpty) }?.toIntOrNull()
            val queries = if (isLaterSeason) {
                val seen = hashSetOf<String>()
                scopedQueries.mapNotNull { q ->
                    if (seen.add(q.query)) TmdbQuery(q.query, "", q.theatricalFallback) else null
                }
            } else {
                scopedQueries
            }
            val allNormQueries = queries.mapTo(hashSetOf()) { normalizeTitle(it.query) }.apply { remove("") }
            val strippedTheatricalNorms = queries
                .filter { it.theatricalFallback }
                .mapTo(hashSetOf()) { normalizeTitle(it.query) }
                .apply { remove("") }
            val seasonNumber = if (tv) title.seasonNumber else 1
            val laterSeasonState = LaterSeasonLookupState()
            var deferred: Pair<SingleTypeCandidate, List<SingleTypeCandidate>>? = null

            for ((index, candidate) in queries.withIndex()) {
                val (query, year) = candidate
                val url = endpoint("search/$mediaType")
                    .addQueryParameter("query", query)
                    .addQueryParameter("include_adult", "false")
                    .addQueryParameter("page", "1")
                if (year.isNotEmpty()) url.addQueryParameter(if (tv) "first_air_date_year" else "year", year)
                val results = get(url.build())?.optJSONArray("results") ?: return TmdbLookupResult.TransientError
                if (results.length() == 0) continue

                val ranked = rankSingleTypeHits(results, query, expectedYear, isLaterSeason, allNormQueries)
                if (ranked.isEmpty()) {
                    val hasAnyObject = (0 until results.length()).any { results.optJSONObject(it) != null }
                    if (hasAnyObject) return TmdbLookupResult.TransientError
                    continue
                }
                val top = ranked.first()
                val remaining = queries.drop(index + 1)
                val hasMoreCandidates = remaining.isNotEmpty()
                val normQuery = normalizeTitle(query)
                val hasDistinctTextFallback = remaining.any { normalizeTitle(it.query) != normQuery }
                val hasRemainingTheatricalFallback = remaining.any { it.theatricalFallback }

                if (isSingleTypeYearConflictReject(top)) {
                    continue
                }
                val immediate = isImmediateSingleTypeAccept(
                    top = top,
                    isLaterSeason = isLaterSeason,
                    hasMoreCandidates = hasMoreCandidates,
                    hasDistinctTextFallback = hasDistinctTextFallback,
                    hasRemainingTheatricalFallback = hasRemainingTheatricalFallback,
                    strippedTheatricalNorms = strippedTheatricalNorms
                )
                if (!immediate) {
                    if (deferred == null || isBetterDeferredSingle(top, deferred.first)) {
                        deferred = top to ranked
                    }
                    continue
                }

                when (val resolved = finalizeSingleTypeMatch(
                    ranked = ranked,
                    mediaType = mediaType,
                    tv = tv,
                    validateTargetSeason = validateTargetSeason,
                    seasonNumber = seasonNumber,
                    expectedYear = expectedYear,
                    state = laterSeasonState
                )) {
                    is TmdbLookupResult.Matched, TmdbLookupResult.TransientError -> return resolved
                    else -> continue
                }
            }

            deferred?.let { (_, ranked) ->
                when (val resolved = finalizeSingleTypeMatch(
                    ranked = ranked,
                    mediaType = mediaType,
                    tv = tv,
                    validateTargetSeason = validateTargetSeason,
                    seasonNumber = seasonNumber,
                    expectedYear = expectedYear,
                    state = laterSeasonState
                )) {
                    is TmdbLookupResult.Matched, TmdbLookupResult.TransientError -> return resolved
                    else -> Unit
                }
            }
            TmdbLookupResult.NoMatch
        } catch (_: NoToken) {
            TmdbLookupResult.SkippedNoToken
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            TmdbLookupResult.TransientError
        }
    }

    suspend fun matchMulti(
        rawName: String,
        preferredMediaType: String,
        allowReclassify: Boolean = true
    ): TmdbLookupResult {
        if (!MediaType.isValid(preferredMediaType)) return TmdbLookupResult.TransientError
        return try {
            val parsed = TmdbNameParser.parseLibraryTitle(rawName)
            val hasSeasonClue = parsed.explicitSeasonNumber != null || parsed.mainTitle != parsed.title ||
                EPISODE_CLUE.containsMatchIn(rawName)
            val isLaterSeasonForTv = (parsed.explicitSeasonNumber ?: 0) >= 2
            val rawCandidates = mutableListOf<TmdbQuery>().apply {
                addAll(TmdbNameParser.searchCandidates(parsed.mainTitle))
                if (parsed.mainTitle != parsed.title) {
                    addAll(TmdbNameParser.searchCandidates(parsed.title))
                }
            }
            if (rawCandidates.isEmpty()) return TmdbLookupResult.NoMatch

            val fallbackYear = rawCandidates.firstNotNullOfOrNull { it.year.takeIf(String::isNotEmpty) }
            val mergedMap = linkedMapOf<String, MergedMultiQuery>()
            for (candidate in rawCandidates) {
                val prev = mergedMap[candidate.query]
                if (prev == null) {
                    mergedMap[candidate.query] = MergedMultiQuery(
                        candidate.query, candidate.year, candidate.theatricalFallback
                    )
                } else {
                    val year = if (prev.year.isEmpty() && candidate.year.isNotEmpty()) candidate.year else prev.year
                    mergedMap[candidate.query] = MergedMultiQuery(
                        candidate.query, year, prev.theatricalFallback && candidate.theatricalFallback
                    )
                }
            }
            val queryEntries = mergedMap.values.filterNot {
                // Skip movie-only theatrical fallbacks when TV is locked against reclassification.
                it.theatricalFallback && preferredMediaType == MediaType.TV && !allowReclassify
            }
            if (queryEntries.isEmpty()) return TmdbLookupResult.NoMatch
            val allNonFallbackNormQueries = queryEntries
                .filterNot { it.theatricalFallback }
                .mapTo(hashSetOf()) { normalizeTitle(it.query) }
                .apply { remove("") }
            val strippedTheatricalNorms = queryEntries
                .filter { it.theatricalFallback }
                .mapTo(hashSetOf()) { normalizeTitle(it.query) }
                .apply { remove("") }
            val laterSeasonState = LaterSeasonLookupState()
            var deferred: Triple<ScoredHit, List<ScoredHit>, Int?>? = null

            for ((index, entry) in queryEntries.withIndex()) {
                val query = entry.query
                val queryYear = entry.year
                val url = endpoint("search/multi")
                    .addQueryParameter("query", query)
                    .addQueryParameter("include_adult", "false")
                    .addQueryParameter("page", "1")
                val results = get(url.build())?.optJSONArray("results") ?: return TmdbLookupResult.TransientError
                if (results.length() == 0) continue

                val targetYear = queryYear.ifEmpty { fallbackYear.orEmpty() }.toIntOrNull()
                val scored = mutableListOf<ScoredHit>()
                var filteredRank = 0
                for (i in 0 until results.length()) {
                    val obj = results.optJSONObject(i) ?: continue
                    val kind = obj.text("media_type") ?: continue
                    // Always filter out people and unsupported media_type entries first.
                    if (kind != MediaType.MOVIE && kind != MediaType.TV) continue
                    // Movie-only theatrical fallback queries must never match or reclassify to TV.
                    if (entry.theatricalFallback && kind != MediaType.MOVIE) continue
                    val id = obj.text("id")?.takeIf(ID::matches) ?: continue
                    scored.add(
                        scoreMultiHit(
                            hit = obj,
                            id = id,
                            mediaType = kind,
                            query = query,
                            targetYear = targetYear,
                            hasSeasonClue = hasSeasonClue,
                            isLaterSeason = kind == MediaType.TV && isLaterSeasonForTv,
                            preferredMediaType = preferredMediaType,
                            filteredRank = filteredRank++,
                            allNonFallbackNormQueries = allNonFallbackNormQueries
                        )
                    )
                }
                if (scored.isEmpty()) continue

                val chosen = chooseMultiHit(scored, preferredMediaType, allowReclassify) ?: continue
                val remaining = queryEntries.drop(index + 1)
                val hasMoreQueries = remaining.isNotEmpty()
                val hasRemainingTheatricalFallback = remaining.any { it.theatricalFallback }

                if (isMultiYearConflictReject(chosen)) continue
                val immediate = isImmediateMultiAccept(
                    hit = chosen,
                    hasMoreQueries = hasMoreQueries,
                    hasRemainingTheatricalFallback = hasRemainingTheatricalFallback,
                    strippedTheatricalNorms = strippedTheatricalNorms
                )
                if (!immediate) {
                    if (deferred == null || isBetterDeferredMulti(chosen, deferred.first)) {
                        deferred = Triple(chosen, scored, targetYear)
                    }
                    continue
                }

                when (val resolved = finalizeMultiMatch(
                    chosen = chosen,
                    scored = scored,
                    preferredMediaType = preferredMediaType,
                    allowReclassify = allowReclassify,
                    seasonNumber = parsed.seasonNumber,
                    isLaterSeasonForTv = isLaterSeasonForTv,
                    targetYear = targetYear,
                    state = laterSeasonState
                )) {
                    is TmdbLookupResult.Matched, TmdbLookupResult.TransientError -> return resolved
                    else -> {
                        if (chosen.mediaType == MediaType.TV && isLaterSeasonForTv && preferredMediaType == MediaType.MOVIE) {
                            val movieFallback = chooseMultiHit(
                                scored.filter { it.mediaType == MediaType.MOVIE },
                                preferredMediaType,
                                allowReclassify = false
                            )
                            if (movieFallback != null &&
                                !isMultiYearConflictReject(movieFallback) &&
                                (!movieFallback.hasTitleFields || movieFallback.titleScore >= 15 || movieFallback.exactYearMatch)
                            ) {
                                if (isImmediateMultiAccept(
                                        movieFallback, hasMoreQueries, hasRemainingTheatricalFallback, strippedTheatricalNorms
                                    )
                                ) {
                                    return TmdbLookupResult.Matched(
                                        metadata(movieFallback.hit, movieFallback.id, 1, null, MediaType.MOVIE)
                                    )
                                }
                                if (deferred == null || isBetterDeferredMulti(movieFallback, deferred.first)) {
                                    deferred = Triple(movieFallback, scored.filter { it.mediaType == MediaType.MOVIE }, targetYear)
                                }
                            }
                        }
                        continue
                    }
                }
            }

            deferred?.let { (chosen, scored, targetYear) ->
                when (val resolved = finalizeMultiMatch(
                    chosen = chosen,
                    scored = scored,
                    preferredMediaType = preferredMediaType,
                    allowReclassify = allowReclassify,
                    seasonNumber = parsed.seasonNumber,
                    isLaterSeasonForTv = isLaterSeasonForTv,
                    targetYear = targetYear,
                    state = laterSeasonState
                )) {
                    is TmdbLookupResult.Matched, TmdbLookupResult.TransientError -> return resolved
                    else -> Unit
                }
            }
            TmdbLookupResult.NoMatch
        } catch (_: NoToken) {
            TmdbLookupResult.SkippedNoToken
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            TmdbLookupResult.TransientError
        }
    }

    suspend fun fetchBasicMetadata(mediaType: String, tmdbId: String): TmdbBackfillResult {
        if (!MediaType.isValid(mediaType) || !ID.matches(tmdbId)) return TmdbBackfillResult.TransientError
        return try {
            when (val outcome = getOutcome(endpoint("$mediaType/$tmdbId").build())) {
                is HttpOutcome.Ok -> {
                    val detail = outcome.json
                    val match = metadata(detail, tmdbId, 1, null, mediaType)
                    val collection = if (mediaType == MediaType.MOVIE) extractCollectionRef(detail) else null
                    TmdbBackfillResult.Loaded(
                        TmdbBasicMetadata(
                            genreIds = match.genreIds,
                            regionCodes = match.regionCodes,
                            posterUrl = match.posterUrl,
                            seriesTitle = match.seriesTitle,
                            seriesPosterUrl = match.seriesPosterUrl,
                            year = match.year,
                            rating = match.rating,
                            overview = match.overview,
                            collection = collection
                        )
                    )
                }
                HttpOutcome.NotFound -> TmdbBackfillResult.NotFound
                HttpOutcome.Failed -> TmdbBackfillResult.TransientError
            }
        } catch (_: NoToken) {
            TmdbBackfillResult.SkippedNoToken
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            TmdbBackfillResult.TransientError
        }
    }

    suspend fun fetchDetail(mediaType: String, tmdbId: String, seasonNumber: Int = 1): TmdbDetail? {
        if (!MediaType.isValid(mediaType) || !ID.matches(tmdbId)) return null
        return try {
            val path = "$mediaType/$tmdbId"
            val detail = get(endpoint(path).build()) ?: return null
            val season = if (mediaType == MediaType.TV && seasonNumber >= 0) season(tmdbId, seasonNumber) else null
            val match = metadata(detail, tmdbId, seasonNumber, season, mediaType)
            val credits = get(endpoint("$path/credits").build())
            val cast = credits?.objects("cast")?.mapNotNull {
                val name = it.text("name") ?: return@mapNotNull null
                TmdbCastMember(name, it.text("character"), TmdbNameParser.imageUrl(it.text("profile_path"), "w185"))
            }?.take(20)?.toList().orEmpty()
            val collection = if (mediaType == MediaType.MOVIE) extractCollectionRef(detail) else null
            TmdbDetail(
                detail.text("title") ?: detail.text("name"), match.overview, match.rating, match.year,
                match.posterUrl, detail.objects("genres").mapNotNull { it.text("name") }.take(3).toList(), cast,
                collection = collection
            )
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            null
        }
    }

    suspend fun fetchCollectionDetail(collectionId: String): TmdbCollectionDetailResult {
        val rawId = collectionId.removePrefix("tmdb:").trim()
        if (!ID.matches(rawId)) return TmdbCollectionDetailResult.TransientError
        return try {
            when (val outcome = getOutcome(endpoint("collection/$rawId").build())) {
                is HttpOutcome.Ok -> {
                    val json = outcome.json
                    val canonicalId = "tmdb:$rawId"
                    TmdbCollectionDetailResult.Loaded(
                        TmdbCollectionDetail(
                            collectionId = canonicalId,
                            name = json.text("name") ?: canonicalId,
                            overview = json.text("overview"),
                            posterUrl = TmdbNameParser.imageUrl(json.text("poster_path")),
                            backdropUrl = TmdbNameParser.imageUrl(json.text("backdrop_path"), "w780")
                        )
                    )
                }
                HttpOutcome.NotFound -> TmdbCollectionDetailResult.NotFound
                HttpOutcome.Failed -> TmdbCollectionDetailResult.TransientError
            }
        } catch (_: NoToken) {
            TmdbCollectionDetailResult.SkippedNoToken
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            TmdbCollectionDetailResult.TransientError
        }
    }

    private fun extractCollectionRef(obj: JSONObject): TmdbCollectionRef? {
        val col = obj.optJSONObject("belongs_to_collection") ?: return null
        val rawId = col.text("id")?.takeIf(ID::matches) ?: return null
        val name = col.text("name") ?: return null
        return TmdbCollectionRef(
            collectionId = "tmdb:$rawId",
            name = name,
            posterUrl = TmdbNameParser.imageUrl(col.text("poster_path")),
            backdropUrl = TmdbNameParser.imageUrl(col.text("backdrop_path"), "w780")
        )
    }

    private sealed interface SeasonOutcome {
        class Found(val json: JSONObject) : SeasonOutcome
        data object NotFound : SeasonOutcome
        data object TransientError : SeasonOutcome
    }

    private suspend fun seasonOutcome(
        id: String,
        number: Int,
        cache: MutableMap<Pair<String, Int>, SeasonOutcome>
    ): SeasonOutcome {
        val key = id to number
        cache[key]?.let { return it }
        val outcome = when (val http = getOutcome(endpoint("tv/$id/season/$number").build())) {
            is HttpOutcome.Ok -> {
                val json = http.json
                val explicitSeason = if (json.has("season_number") && !json.isNull("season_number")) {
                    json.optInt("season_number", Int.MIN_VALUE)
                } else {
                    null
                }
                if (explicitSeason != null && explicitSeason != number) {
                    SeasonOutcome.NotFound
                } else {
                    SeasonOutcome.Found(json)
                }
            }
            HttpOutcome.NotFound -> SeasonOutcome.NotFound
            HttpOutcome.Failed -> SeasonOutcome.TransientError
        }
        cache[key] = outcome
        return outcome
    }

    private suspend fun season(id: String, number: Int): JSONObject? = try {
        get(endpoint("tv/$id/season/$number").build())
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        null
    }

    private fun metadata(
        hit: JSONObject,
        id: String,
        number: Int,
        season: JSONObject?,
        mediaType: String
    ): TmdbMatch {
        val date = hit.text("release_date") ?: hit.text("first_air_date")
        val rating = hit.optDouble("vote_average").takeIf { it.isFinite() && it > 0 }
        return TmdbMatch(
            tmdbId = id,
            seasonNumber = number,
            posterUrl = TmdbNameParser.imageUrl(season?.text("poster_path")) ?: TmdbNameParser.imageUrl(hit.text("poster_path")),
            year = date?.take(4),
            rating = rating?.let { String.format(Locale.ROOT, "%.1f", it) },
            overview = season?.text("overview") ?: hit.text("overview"),
            mediaType = mediaType,
            genreIds = extractGenreIds(hit),
            regionCodes = extractRegionCodes(hit),
            seriesTitle = if (mediaType == MediaType.TV) hit.text("name") ?: hit.text("original_name") else null,
            seriesPosterUrl = if (mediaType == MediaType.TV) TmdbNameParser.imageUrl(hit.text("poster_path")) else null
        )
    }

    private fun extractGenreIds(obj: JSONObject): List<Int> {
        val ids = linkedSetOf<Int>()
        obj.optJSONArray("genre_ids")?.let { array ->
            for (i in 0 until array.length()) {
                val value = array.optInt(i, -1)
                if (value > 0) ids.add(value)
            }
        }
        obj.objects("genres").forEach { genre ->
            val value = genre.optInt("id", -1)
            if (value > 0) ids.add(value)
        }
        return ids.toList()
    }

    private fun extractRegionCodes(obj: JSONObject): List<String> {
        val codes = linkedSetOf<String>()
        obj.optJSONArray("origin_country")?.let { array ->
            for (i in 0 until array.length()) {
                val code = array.optString(i).trim().uppercase(Locale.ROOT)
                if (ISO_REGION.matches(code)) codes.add(code)
            }
        }
        obj.objects("production_countries").forEach { country ->
            val code = country.text("iso_3166_1")?.uppercase(Locale.ROOT) ?: return@forEach
            if (ISO_REGION.matches(code)) codes.add(code)
        }
        return codes.toList()
    }

    private class LaterSeasonLookupState {
        val cache = mutableMapOf<Pair<String, Int>, SeasonOutcome>()
        var probesUsed: Int = 0
        var rejectedAny: Boolean = false
    }

    private class LaterSeasonCandidate(
        val hit: JSONObject,
        val id: String,
        val exactTitle: Boolean,
        val credibleTitle: Boolean,
        val yearConflict: Boolean
    )

    private sealed interface LaterSeasonPick {
        class Confirmed(val hit: JSONObject, val id: String, val seasonJson: JSONObject) : LaterSeasonPick
        data object NoneConfirmed : LaterSeasonPick
        data object TransientError : LaterSeasonPick
    }

    private suspend fun resolveLaterSeasonCandidate(
        candidates: List<LaterSeasonCandidate>,
        seasonNumber: Int,
        expectedYear: Int?,
        state: LaterSeasonLookupState
    ): LaterSeasonPick {
        val seenIds = hashSetOf<String>()
        val uniqueCandidates = candidates.filter { seenIds.add(it.id) }
        if (uniqueCandidates.isEmpty()) return LaterSeasonPick.NoneConfirmed

        for ((idx, candidate) in uniqueCandidates.withIndex()) {
            // Never spend probe budget on untrustworthy candidates:
            // - Always reject candidates with year conflict & non-credible title.
            // - For secondary candidates OR after any earlier candidate failed 404 in this lookup, require credibleTitle.
            val allowed = candidate.credibleTitle || (idx == 0 && !state.rejectedAny && !candidate.yearConflict)
            if (!allowed) continue

            val key = candidate.id to seasonNumber
            val cached = state.cache[key]
            if (cached == null && state.probesUsed >= MAX_LATER_SEASON_PROBES) break
            if (cached == null) state.probesUsed++

            when (val outcome = seasonOutcome(candidate.id, seasonNumber, state.cache)) {
                SeasonOutcome.TransientError -> return LaterSeasonPick.TransientError
                SeasonOutcome.NotFound -> {
                    state.rejectedAny = true
                    continue
                }
                is SeasonOutcome.Found -> {
                    val seasonAirYear = outcome.json.text("air_date")?.take(4)?.toIntOrNull()
                    val yearMatched = expectedYear == null ||
                        (seasonAirYear != null && kotlin.math.abs(seasonAirYear - expectedYear) <= 1)
                    if (yearMatched || state.probesUsed >= MAX_LATER_SEASON_PROBES) {
                        return LaterSeasonPick.Confirmed(candidate.hit, candidate.id, outcome.json)
                    }
                    val nextExact = uniqueCandidates.drop(idx + 1).firstOrNull { it.exactTitle && it.credibleTitle }
                        ?: return LaterSeasonPick.Confirmed(candidate.hit, candidate.id, outcome.json)
                    val tieKey = nextExact.id to seasonNumber
                    val tieCached = state.cache[tieKey]
                    if (tieCached == null && state.probesUsed >= MAX_LATER_SEASON_PROBES) {
                        return LaterSeasonPick.Confirmed(candidate.hit, candidate.id, outcome.json)
                    }
                    if (tieCached == null) state.probesUsed++
                    return when (val tieOutcome = seasonOutcome(nextExact.id, seasonNumber, state.cache)) {
                        SeasonOutcome.TransientError -> LaterSeasonPick.TransientError
                        SeasonOutcome.NotFound -> {
                            state.rejectedAny = true
                            LaterSeasonPick.Confirmed(candidate.hit, candidate.id, outcome.json)
                        }
                        is SeasonOutcome.Found -> {
                            val tieAirYear = tieOutcome.json.text("air_date")?.take(4)?.toIntOrNull()
                            if (isBetterSeasonYear(tieAirYear, seasonAirYear, expectedYear)) {
                                LaterSeasonPick.Confirmed(nextExact.hit, nextExact.id, tieOutcome.json)
                            } else {
                                LaterSeasonPick.Confirmed(candidate.hit, candidate.id, outcome.json)
                            }
                        }
                    }
                }
            }
        }
        return LaterSeasonPick.NoneConfirmed
    }

    private fun isBetterSeasonYear(candidateYear: Int?, currentYear: Int?, expectedYear: Int): Boolean {
        if (candidateYear == null) return false
        val candidateDelta = kotlin.math.abs(candidateYear - expectedYear)
        if (currentYear == null) return candidateDelta <= 1
        val currentDelta = kotlin.math.abs(currentYear - expectedYear)
        return candidateDelta < currentDelta
    }

    private fun isIncompleteMetadata(obj: JSONObject): Boolean =
        obj.text("poster_path") == null &&
            (obj.text("release_date") ?: obj.text("first_air_date")) == null &&
            obj.optInt("vote_count", 0) == 0

    private fun candidateMetadataTier(
        incompleteMetadata: Boolean,
        hasCredibleEvidence: Boolean
    ): Int = when {
        !hasCredibleEvidence -> 0
        incompleteMetadata -> 1
        else -> 2
    }

    private class ScoredHit(
        val hit: JSONObject,
        val id: String,
        val mediaType: String,
        val filteredRank: Int,
        val hasTitleFields: Boolean,
        val incompleteMetadata: Boolean,
        val candidateTier: Int,
        val normalizedNames: List<String>,
        val matchesSiblingQuery: Boolean,
        val titleScore: Int,
        val exactYearMatch: Boolean,
        val yearConflict: Boolean,
        val totalScore: Int
    )

    private fun scoreMultiHit(
        hit: JSONObject,
        id: String,
        mediaType: String,
        query: String,
        targetYear: Int?,
        hasSeasonClue: Boolean,
        isLaterSeason: Boolean,
        preferredMediaType: String,
        filteredRank: Int,
        allNonFallbackNormQueries: Set<String>
    ): ScoredHit {
        val normQuery = normalizeTitle(query)
        val hasTitleFields = listOf("title", "original_title", "name", "original_name").any { hit.text(it) != null }
        val incompleteMetadata = isIncompleteMetadata(hit)
        val names = listOfNotNull(
            hit.text("title"), hit.text("original_title"), hit.text("name"), hit.text("original_name")
        ).map(::normalizeTitle).filter { it.isNotEmpty() }

        val titleScore = names.maxOfOrNull { candidate ->
            when {
                normQuery.isEmpty() -> 0
                candidate == normQuery -> 60
                (candidate.contains(normQuery) || normQuery.contains(candidate)) &&
                    minOf(candidate.length, normQuery.length).toFloat() / maxOf(candidate.length, normQuery.length) >= 0.6f -> 35
                minOf(candidate.length, normQuery.length) >= 2 &&
                    (candidate.contains(normQuery) || normQuery.contains(candidate)) -> 15
                else -> 0
            }
        } ?: 0
        val matchesSiblingQuery = names.any { name ->
            allNonFallbackNormQueries.any { sibling ->
                sibling == name || (minOf(sibling.length, name.length) >= 2 && (sibling.contains(name) || name.contains(sibling)))
            }
        }

        val hitYear = (hit.text("release_date") ?: hit.text("first_air_date"))?.take(4)?.toIntOrNull()
        val exactYearMatch: Boolean
        val yearConflict: Boolean
        val yearScore: Int
        if (isLaterSeason) {
            exactYearMatch = false
            yearConflict = targetYear != null && hitYear != null && hitYear > targetYear + 1
            yearScore = if (yearConflict) -15 else 0
        } else {
            val yearDelta = if (targetYear != null && hitYear != null) kotlin.math.abs(targetYear - hitYear) else null
            exactYearMatch = yearDelta == 0
            yearConflict = yearDelta != null && yearDelta > 1
            yearScore = when {
                yearDelta == null -> 0
                yearDelta == 0 -> 25
                yearDelta == 1 -> 10
                else -> -15
            }
        }

        val seasonScore = when {
            !hasSeasonClue -> 0
            mediaType == MediaType.TV -> 20
            else -> -15
        }

        val preferredBonus = if (mediaType == preferredMediaType) 8 else 0
        val voteCount = hit.optInt("vote_count", 0)
        val qualityBonus = (if (voteCount >= 50) 4 else if (voteCount >= 10) 2 else 0) +
            (if (hit.text("poster_path") != null) 2 else 0)
        val rankBonus = if (filteredRank == 0) 6 else 0

        val total = titleScore + yearScore + seasonScore + preferredBonus + qualityBonus + rankBonus
        val credibleEvidence = (!hasTitleFields || titleScore > 0 || (!isLaterSeason && exactYearMatch)) && !yearConflict
        val tier = candidateMetadataTier(incompleteMetadata, credibleEvidence)
        return ScoredHit(
            hit, id, mediaType, filteredRank, hasTitleFields, incompleteMetadata, tier,
            names, matchesSiblingQuery, titleScore, exactYearMatch, yearConflict, total
        )
    }

    private fun isMultiYearConflictReject(hit: ScoredHit): Boolean =
        hit.hasTitleFields && hit.titleScore < 60 && hit.yearConflict

    private fun isImmediateMultiAccept(
        hit: ScoredHit,
        hasMoreQueries: Boolean,
        hasRemainingTheatricalFallback: Boolean,
        strippedTheatricalNorms: Set<String>
    ): Boolean {
        if (isMultiYearConflictReject(hit)) return false
        if (!hit.hasTitleFields) return true
        // Defer posterless/dateless/0-vote stubs while more queries remain so a complete credible match can win.
        if (hasMoreQueries && hit.incompleteMetadata) return false
        if (hit.titleScore >= 60) return true
        if (hasRemainingTheatricalFallback) {
            return strippedTheatricalNorms.isNotEmpty() && hit.normalizedNames.any { it in strippedTheatricalNorms }
        }
        if (!hasMoreQueries) return false
        return hit.titleScore >= 35
    }

    private fun isBetterDeferredMulti(candidate: ScoredHit, current: ScoredHit): Boolean {
        if (candidate.candidateTier != current.candidateTier) return candidate.candidateTier > current.candidateTier
        val candExact = candidate.titleScore >= 60
        val curExact = current.titleScore >= 60
        if (candExact != curExact) return candExact
        if (candidate.totalScore != current.totalScore) return candidate.totalScore > current.totalScore
        return candidate.titleScore > current.titleScore
    }

    private fun isHighConfidenceReclassify(candidate: ScoredHit, sameTypeBest: ScoredHit?): Boolean {
        if (candidate.incompleteMetadata) return false
        val strongTitle = candidate.titleScore >= 60 || (candidate.titleScore >= 35 && candidate.exactYearMatch)
        val clearMargin = sameTypeBest == null || candidate.totalScore - sameTypeBest.totalScore >= 20
        return strongTitle && !candidate.yearConflict && candidate.totalScore >= 65 && clearMargin
    }

    private fun chooseMultiHit(
        scored: List<ScoredHit>,
        preferredMediaType: String,
        allowReclassify: Boolean
    ): ScoredHit? {
        val comparator = compareByDescending<ScoredHit> { it.candidateTier }
            .thenByDescending { it.totalScore }
            .thenBy { it.filteredRank }
        val sameTypeBest = scored.filter { it.mediaType == preferredMediaType }.minWithOrNull(comparator)
        if (!allowReclassify) return sameTypeBest

        val overallBest = scored.minWithOrNull(comparator) ?: return null
        if (overallBest.mediaType == preferredMediaType) return overallBest

        if (isHighConfidenceReclassify(overallBest, sameTypeBest)) return overallBest

        return sameTypeBest?.takeIf {
            it.titleScore >= 15 || it.exactYearMatch || it.filteredRank == 0
        }
    }

    private suspend fun finalizeMultiMatch(
        chosen: ScoredHit,
        scored: List<ScoredHit>,
        preferredMediaType: String,
        allowReclassify: Boolean,
        seasonNumber: Int,
        isLaterSeasonForTv: Boolean,
        targetYear: Int?,
        state: LaterSeasonLookupState
    ): TmdbLookupResult {
        if (chosen.mediaType != MediaType.TV) {
            return TmdbLookupResult.Matched(metadata(chosen.hit, chosen.id, 1, null, chosen.mediaType))
        }
        if (!isLaterSeasonForTv) {
            val season = season(chosen.id, seasonNumber)
            return TmdbLookupResult.Matched(metadata(chosen.hit, chosen.id, seasonNumber, season, MediaType.TV))
        }
        val comparator = compareByDescending<ScoredHit> { it.candidateTier }
            .thenByDescending { it.totalScore }
            .thenBy { it.filteredRank }
        val sameTypeBest = scored.filter { it.mediaType == preferredMediaType }.minWithOrNull(comparator)
        val orderedTv = mutableListOf(chosen)
        val remainingTv = scored
            .filter { it.mediaType == MediaType.TV && it.id != chosen.id }
            .sortedWith(comparator)
        for (cand in remainingTv) {
            val eligible = if (preferredMediaType == MediaType.TV) {
                (!cand.hasTitleFields || cand.titleScore >= 15 || cand.matchesSiblingQuery) && !cand.yearConflict
            } else {
                allowReclassify && isHighConfidenceReclassify(cand, sameTypeBest)
            }
            if (eligible) orderedTv.add(cand)
        }
        val candidates = orderedTv.map {
            LaterSeasonCandidate(
                hit = it.hit,
                id = it.id,
                exactTitle = it.titleScore >= 60,
                credibleTitle = (!it.hasTitleFields || it.titleScore >= 15 || it.matchesSiblingQuery) && !it.yearConflict,
                yearConflict = it.yearConflict
            )
        }
        return when (val pick = resolveLaterSeasonCandidate(candidates, seasonNumber, targetYear, state)) {
            is LaterSeasonPick.Confirmed ->
                TmdbLookupResult.Matched(metadata(pick.hit, pick.id, seasonNumber, pick.seasonJson, MediaType.TV))
            LaterSeasonPick.TransientError -> TmdbLookupResult.TransientError
            LaterSeasonPick.NoneConfirmed -> TmdbLookupResult.NoMatch
        }
    }

    private class SingleTypeCandidate(
        val hit: JSONObject,
        val id: String,
        val exactTitle: Boolean,
        val titleScore: Int,
        val titleRatio: Float,
        val hasTitleFields: Boolean,
        val incompleteMetadata: Boolean,
        val candidateTier: Int,
        val normalizedNames: List<String>,
        val matchesSiblingQuery: Boolean,
        val yearDelta: Int?,
        val yearConflict: Boolean,
        val rankIndex: Int,
        val totalScore: Int
    )

    private fun rankSingleTypeHits(
        results: org.json.JSONArray,
        query: String,
        expectedYear: Int?,
        isLaterSeason: Boolean,
        allNormQueries: Set<String>
    ): List<SingleTypeCandidate> {
        val normQuery = normalizeTitle(query)
        val candidates = mutableListOf<SingleTypeCandidate>()
        for (i in 0 until results.length()) {
            val obj = results.optJSONObject(i) ?: continue
            val id = obj.text("id")?.takeIf(ID::matches) ?: continue
            val hasTitleFields = listOf("title", "original_title", "name", "original_name").any { obj.text(it) != null }
            val incompleteMetadata = isIncompleteMetadata(obj)
            val names = listOfNotNull(
                obj.text("title"), obj.text("original_title"), obj.text("name"), obj.text("original_name")
            ).map(::normalizeTitle).filter { it.isNotEmpty() }
            val exactTitle = normQuery.isNotEmpty() && names.any { it == normQuery }
            val titleRatio = if (normQuery.isEmpty()) 0f else names.mapNotNull { candidate ->
                when {
                    candidate == normQuery -> 1f
                    candidate.contains(normQuery) || normQuery.contains(candidate) ->
                        minOf(candidate.length, normQuery.length).toFloat() / maxOf(candidate.length, normQuery.length).toFloat()
                    else -> null
                }
            }.maxOrNull() ?: 0f
            val matchesSiblingQuery = names.any { name ->
                allNormQueries.any { sibling ->
                    sibling == name || (minOf(sibling.length, name.length) >= 2 && (sibling.contains(name) || name.contains(sibling)))
                }
            }
            val hitYear = (obj.text("release_date") ?: obj.text("first_air_date"))?.take(4)?.toIntOrNull()
            val delta = if (expectedYear != null && hitYear != null) kotlin.math.abs(expectedYear - hitYear) else null
            val yearConflict: Boolean
            val yearScore: Int
            if (isLaterSeason) {
                yearConflict = expectedYear != null && hitYear != null && hitYear > expectedYear + 1
                yearScore = if (yearConflict) -25 else 0
            } else {
                yearConflict = delta != null && delta > 2
                yearScore = when {
                    delta == null -> 0
                    delta == 0 -> 40
                    delta == 1 -> 20
                    delta == 2 -> 5
                    else -> -25
                }
            }
            val titleScore = when {
                exactTitle -> 50
                normQuery.isNotEmpty() && titleRatio > 0f -> 15
                else -> 0
            }
            val rankScore = (10 - i).coerceAtLeast(0)
            val totalScore = titleScore + yearScore + rankScore
            val credibleEvidence = (!hasTitleFields || titleScore > 0 || (!isLaterSeason && delta == 0)) && !yearConflict
            val tier = candidateMetadataTier(incompleteMetadata, credibleEvidence)
            candidates.add(
                SingleTypeCandidate(
                    hit = obj,
                    id = id,
                    exactTitle = exactTitle,
                    titleScore = titleScore,
                    titleRatio = titleRatio,
                    hasTitleFields = hasTitleFields,
                    incompleteMetadata = incompleteMetadata,
                    candidateTier = tier,
                    normalizedNames = names,
                    matchesSiblingQuery = matchesSiblingQuery,
                    yearDelta = delta,
                    yearConflict = yearConflict,
                    rankIndex = i,
                    totalScore = totalScore
                )
            )
        }
        return candidates.sortedWith(
            compareByDescending<SingleTypeCandidate> { it.candidateTier }
                .thenByDescending { it.totalScore }
                .thenBy { it.rankIndex }
        )
    }

    private fun isSingleTypeYearConflictReject(top: SingleTypeCandidate): Boolean =
        top.hasTitleFields && !top.exactTitle && top.yearConflict

    private fun isImmediateSingleTypeAccept(
        top: SingleTypeCandidate,
        isLaterSeason: Boolean,
        hasMoreCandidates: Boolean,
        hasDistinctTextFallback: Boolean,
        hasRemainingTheatricalFallback: Boolean,
        strippedTheatricalNorms: Set<String>
    ): Boolean {
        if (isSingleTypeYearConflictReject(top)) return false
        if (!top.hasTitleFields) return true
        // Defer posterless/dateless/0-vote stubs while more queries remain so a complete credible match can win.
        if (hasMoreCandidates && top.incompleteMetadata) return false
        if (top.exactTitle) return true
        if (hasRemainingTheatricalFallback) {
            return strippedTheatricalNorms.isNotEmpty() && top.normalizedNames.any { it in strippedTheatricalNorms }
        }
        if (!hasMoreCandidates) return false
        if (top.titleScore > 0 && top.titleRatio >= 0.6f) return true
        if (!hasDistinctTextFallback && !isLaterSeason && top.yearDelta == 0) return true
        return false
    }

    private fun isBetterDeferredSingle(candidate: SingleTypeCandidate, current: SingleTypeCandidate): Boolean {
        if (candidate.candidateTier != current.candidateTier) return candidate.candidateTier > current.candidateTier
        if (candidate.exactTitle != current.exactTitle) return candidate.exactTitle
        if (candidate.totalScore != current.totalScore) return candidate.totalScore > current.totalScore
        return candidate.titleRatio > current.titleRatio
    }

    private suspend fun finalizeSingleTypeMatch(
        ranked: List<SingleTypeCandidate>,
        mediaType: String,
        tv: Boolean,
        validateTargetSeason: Boolean,
        seasonNumber: Int,
        expectedYear: Int?,
        state: LaterSeasonLookupState
    ): TmdbLookupResult {
        if (!validateTargetSeason) {
            val top = ranked.first()
            val season = if (tv) season(top.id, seasonNumber) else null
            return TmdbLookupResult.Matched(metadata(top.hit, top.id, seasonNumber, season, mediaType))
        }
        val candidates = ranked.map {
            LaterSeasonCandidate(
                hit = it.hit,
                id = it.id,
                exactTitle = it.exactTitle,
                credibleTitle = (!it.hasTitleFields || it.titleScore > 0 || it.matchesSiblingQuery) && !it.yearConflict,
                yearConflict = it.yearConflict
            )
        }
        return when (val pick = resolveLaterSeasonCandidate(candidates, seasonNumber, expectedYear, state)) {
            is LaterSeasonPick.Confirmed ->
                TmdbLookupResult.Matched(metadata(pick.hit, pick.id, seasonNumber, pick.seasonJson, mediaType))
            LaterSeasonPick.TransientError -> TmdbLookupResult.TransientError
            LaterSeasonPick.NoneConfirmed -> TmdbLookupResult.NoMatch
        }
    }

    private fun normalizeTitle(text: String): String =
        text.lowercase(Locale.ROOT).replace(NON_TITLE_CHARS, "")

    private fun JSONObject.text(key: String) =
        optString(key).trim().takeIf { it.isNotEmpty() && it != "null" }

    private fun JSONObject.objects(key: String): Sequence<JSONObject> {
        val array = optJSONArray(key) ?: return emptySequence()
        return (0 until array.length()).asSequence().mapNotNull { array.optJSONObject(it) }
    }

    private companion object {
        const val MAX_LATER_SEASON_PROBES = 2
        val BEARER = Regex("""^Bearer(?:\s+|$)""", RegexOption.IGNORE_CASE)
        val WHITESPACE = Regex("""\s+""")
        val ID = Regex("[1-9][0-9]*")
        val ISO_REGION = Regex("^[A-Z]{2}$")
        val NON_TITLE_CHARS = Regex("""[\s\p{P}\p{S}]+""")
        val EPISODE_CLUE = Regex("""(?i)(?<![a-z])(?:s\d{1,2}e\d{1,4}|ep?\s*\d{1,4})(?!\d)|第\s*\d+\s*[集话話]""")
    }
}
