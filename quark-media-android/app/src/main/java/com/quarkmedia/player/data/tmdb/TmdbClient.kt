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

data class TmdbQuery(val query: String, val year: String = "") {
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
    private val bracketNoise = Regex(
        """^(?:.*?(?:字幕组|压制组|搬运组?|发布组|汉化组)|(?:更新至|全|共)?\d+[集话話]|完结|合集|全集|""" +
            """官方(?:中字|简中|繁中|简繁|双语|双字|字幕|正片|版)?|高码率?|原盘|原画|杜比视界|杜比全景声|杜比|臻彩|帧享|""" +
            """官中|简中|繁中|简日|繁日|双语|无水印|资源|电影|剧集|番剧|动画|国漫|日漫|美剧|韩剧|日剧)$""",
        RegexOption.IGNORE_CASE
    )
    // Use ASCII word boundaries like the original JS, including next to Chinese characters.
    private val tech = Regex(
        """(?<![a-z0-9_])(?:4k|8k|2k|2160p|1440p|1080p|720p|480p|uhd|fhd|bluray|blu-ray|bdremux|bdrip|webrip|web-dl|webdl|""" +
            """hdrip|dvdrip|remux|hdr(?:10\+?)?|dolby(?:\s*vision)?|dovi|dv|imax|x264|x265|h\.?264|h\.?265|hevc|av1|""" +
            """ma10p?|hi10p?|flac(?:x\d)?|aac\d?|ac3|eac3|ddp?(?:\d\.\d)?|dts-hd|dts|truehd|atmos|10bit|8bit|60fps|120fps|hq|hd)(?![a-z0-9_])""",
        RegexOption.IGNORE_CASE
    )
    private val edition = Regex(
        """(?<![一-龥])(?:官方(?:中字|简中|繁中|简繁|双语|双字|字幕|正片|压制|译制|国配|原版|版)?|""" +
            """高码率?|原盘|原画|杜比视界|杜比全景声|杜比|臻彩|帧享|高帧率|\d{2,3}帧|""" +
            """无损|满血|特效字幕|硬字幕|软字幕|内封字幕|中文字幕|英文字幕|双音轨|多音轨|次世代|精校|""" +
            """国英双语|国粤双语|国粤英|国语|粤语|国配|日配|台配|国日|中字|中英字幕|中英双字|双语字幕|双字|""" +
            """简繁英|简英|繁英|简中|繁中|简日|繁日|简繁|官中|双语|高清|超清|蓝光|""" +
            """未删减版?|导演剪辑版?|导剪版|加长版|重制版?|修复版?|完整版?|纯享版|典藏版|收藏版)+(?![一-龥])"""
    )
    private val separators = Regex("""[._\s\p{Zs}—–《》-]+""")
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
        val candidates = linkedSetOf<TmdbQuery>()
        fun add(query: String, year: String = "") {
            if (query.isNotEmpty()) candidates.add(TmdbQuery(query, year))
        }
        fun addWithOptionalYear(query: String, year: String?) {
            if (query.isEmpty()) return
            if (!year.isNullOrEmpty()) add(query, year)
            add(query)
        }
        val (japanese, other) = aliases.sortedByDescending { it.length }.partition(kana::containsMatchIn)
        if (title.isEmpty()) {
            val (noiseCjk, meaningfulCjk) = cjkBrackets.partition { bracketNoise.matches(it) }
            japanese.forEach { addWithOptionalYear(it, bracketYear) }
            meaningfulCjk.sortedByDescending { it.length }.forEach { addWithOptionalYear(it, bracketYear) }
            other.filterNot { bracketNoise.matches(it) }.forEach { addWithOptionalYear(it, bracketYear) }
            noiseCjk.forEach { addWithOptionalYear(it, bracketYear) }
            return candidates.toList()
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
        for (part in splitBilingualParts(baseTitle)) {
            addWithOptionalYear(part, effectiveYear)
        }
        other.forEach { add(it) }
        add(title.substringBefore(':').substringBefore('：').trim())
        return candidates.toList()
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

    suspend fun matchMedia(mediaType: String, rawName: String): TmdbLookupResult {
        if (!MediaType.isValid(mediaType)) return TmdbLookupResult.TransientError
        return try {
            val title = TmdbNameParser.parseLibraryTitle(rawName)
            val tv = mediaType == MediaType.TV
            val queries = TmdbNameParser.searchCandidates(if (tv) title.mainTitle else title.title)
            if (queries.isEmpty()) return TmdbLookupResult.TransientError
            val expectedYear = queries.firstNotNullOfOrNull { it.year.takeIf(String::isNotEmpty) }?.toIntOrNull()
            for ((index, candidate) in queries.withIndex()) {
                val (query, year) = candidate
                val url = endpoint("search/$mediaType")
                    .addQueryParameter("query", query)
                    .addQueryParameter("include_adult", "false")
                    .addQueryParameter("page", "1")
                if (year.isNotEmpty()) url.addQueryParameter(if (tv) "first_air_date_year" else "year", year)
                val results = get(url.build())?.optJSONArray("results") ?: return TmdbLookupResult.TransientError
                if (results.length() == 0) continue
                val hit = selectSingleTypeHit(results, query, expectedYear, hasMoreCandidates = index < queries.lastIndex)
                    ?: continue
                val id = hit.text("id")?.takeIf(ID::matches) ?: return TmdbLookupResult.TransientError
                val number = if (tv) title.seasonNumber else 1
                val season = if (tv) season(id, number) else null
                return TmdbLookupResult.Matched(metadata(hit, id, number, season, mediaType))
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
            val rawCandidates = linkedSetOf<TmdbQuery>().apply {
                addAll(TmdbNameParser.searchCandidates(parsed.mainTitle))
                if (parsed.mainTitle != parsed.title) {
                    addAll(TmdbNameParser.searchCandidates(parsed.title))
                }
            }.toList()
            if (rawCandidates.isEmpty()) return TmdbLookupResult.NoMatch

            val fallbackYear = rawCandidates.firstNotNullOfOrNull { it.year.takeIf(String::isNotEmpty) }
            val mergedQueries = linkedMapOf<String, String>()
            for (candidate in rawCandidates) {
                val prev = mergedQueries[candidate.query]
                if (prev == null || (prev.isEmpty() && candidate.year.isNotEmpty())) {
                    mergedQueries[candidate.query] = candidate.year
                }
            }

            for ((query, queryYear) in mergedQueries) {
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
                    val id = obj.text("id")?.takeIf(ID::matches) ?: continue
                    scored.add(
                        scoreMultiHit(
                            hit = obj,
                            id = id,
                            mediaType = kind,
                            query = query,
                            targetYear = targetYear,
                            hasSeasonClue = hasSeasonClue,
                            preferredMediaType = preferredMediaType,
                            filteredRank = filteredRank++
                        )
                    )
                }
                if (scored.isEmpty()) continue

                val chosen = chooseMultiHit(scored, preferredMediaType, allowReclassify) ?: continue
                val tv = chosen.mediaType == MediaType.TV
                val number = if (tv) parsed.seasonNumber else 1
                val season = if (tv) season(chosen.id, number) else null
                return TmdbLookupResult.Matched(metadata(chosen.hit, chosen.id, number, season, chosen.mediaType))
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

    private class ScoredHit(
        val hit: JSONObject,
        val id: String,
        val mediaType: String,
        val filteredRank: Int,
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
        preferredMediaType: String,
        filteredRank: Int
    ): ScoredHit {
        val normQuery = normalizeTitle(query)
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

        val hitYear = (hit.text("release_date") ?: hit.text("first_air_date"))?.take(4)?.toIntOrNull()
        val yearDelta = if (targetYear != null && hitYear != null) kotlin.math.abs(targetYear - hitYear) else null
        val exactYearMatch = yearDelta == 0
        val yearConflict = yearDelta != null && yearDelta > 1
        val yearScore = when {
            yearDelta == null -> 0
            yearDelta == 0 -> 25
            yearDelta == 1 -> 10
            else -> -15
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
        return ScoredHit(hit, id, mediaType, filteredRank, titleScore, exactYearMatch, yearConflict, total)
    }

    private fun chooseMultiHit(
        scored: List<ScoredHit>,
        preferredMediaType: String,
        allowReclassify: Boolean
    ): ScoredHit? {
        val comparator = compareByDescending<ScoredHit> { it.totalScore }.thenBy { it.filteredRank }
        val sameTypeBest = scored.filter { it.mediaType == preferredMediaType }.minWithOrNull(comparator)
        if (!allowReclassify) return sameTypeBest

        val overallBest = scored.minWithOrNull(comparator) ?: return null
        if (overallBest.mediaType == preferredMediaType) return overallBest

        val strongTitle = overallBest.titleScore >= 60 || (overallBest.titleScore >= 35 && overallBest.exactYearMatch)
        val clearMargin = sameTypeBest == null || overallBest.totalScore - sameTypeBest.totalScore >= 20
        val highConfidence = strongTitle && !overallBest.yearConflict && overallBest.totalScore >= 65 && clearMargin
        if (highConfidence) return overallBest

        return sameTypeBest?.takeIf {
            it.titleScore >= 15 || it.exactYearMatch || it.filteredRank == 0
        }
    }

    private fun selectSingleTypeHit(
        results: org.json.JSONArray,
        query: String,
        expectedYear: Int?,
        hasMoreCandidates: Boolean
    ): JSONObject? {
        val normQuery = normalizeTitle(query)
        var best: JSONObject? = null
        var bestScore = Int.MIN_VALUE
        var bestExactTitle = false
        var bestYearDelta: Int? = null
        for (i in 0 until results.length()) {
            val obj = results.optJSONObject(i) ?: continue
            val names = listOfNotNull(
                obj.text("title"), obj.text("original_title"), obj.text("name"), obj.text("original_name")
            ).map(::normalizeTitle).filter { it.isNotEmpty() }
            val exactTitle = normQuery.isNotEmpty() && names.any { it == normQuery }
            val hitYear = (obj.text("release_date") ?: obj.text("first_air_date"))?.take(4)?.toIntOrNull()
            val delta = if (expectedYear != null && hitYear != null) kotlin.math.abs(expectedYear - hitYear) else null
            val yearScore = when {
                delta == null -> 0
                delta == 0 -> 40
                delta == 1 -> 20
                delta == 2 -> 5
                else -> -25
            }
            val titleScore = when {
                exactTitle -> 50
                normQuery.isNotEmpty() && names.any { it.contains(normQuery) || normQuery.contains(it) } -> 15
                else -> 0
            }
            val rankScore = (10 - i).coerceAtLeast(0)
            val score = titleScore + yearScore + rankScore
            if (score > bestScore) {
                bestScore = score
                best = obj
                bestExactTitle = exactTitle
                bestYearDelta = delta
            }
        }
        val chosen = best ?: return null
        // When more candidate queries remain (e.g. bilingual split), skip obvious year+title mismatches
        // like matching a short partial token to a film from 7 years earlier.
        val hasTitleFields = listOf("title", "original_title", "name", "original_name").any { chosen.text(it) != null }
        if (hasMoreCandidates && hasTitleFields && !bestExactTitle && bestYearDelta != null && bestYearDelta > 2) {
            return null
        }
        return chosen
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
        val BEARER = Regex("""^Bearer(?:\s+|$)""", RegexOption.IGNORE_CASE)
        val WHITESPACE = Regex("""\s+""")
        val ID = Regex("[1-9][0-9]*")
        val ISO_REGION = Regex("^[A-Z]{2}$")
        val NON_TITLE_CHARS = Regex("""[\s\p{P}\p{S}]+""")
        val EPISODE_CLUE = Regex("""(?i)(?<![a-z])(?:s\d{1,2}e\d{1,4}|ep?\s*\d{1,4})(?!\d)|第\s*\d+\s*[集话話]""")
    }
}
