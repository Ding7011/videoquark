package com.quarkmedia.player.data

import com.quarkmedia.player.data.Responses.value
import com.quarkmedia.player.domain.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/** One drive session. Persistence is opt-in and restoration is explicit. */
class QuarkDrive internal constructor(
    store: SessionCookieStore? = null,
    private val now: () -> Long = System::currentTimeMillis,
    clientFactory: (SessionCookies) -> OkHttpClient
) : Drive {
    @JvmOverloads
    constructor(store: SessionCookieStore? = null) : this(store, System::currentTimeMillis, ::driveClient)

    private val cookies = SessionCookies(store, now)
    private val client = clientFactory(cookies)
    private val history = ArrayDeque<NetworkDiagnostic>(HISTORY_LIMIT)

    // Each attempt writes only its own summary, even if it finishes after logout or a new attempt.
    private class Authorization {
        @Volatile var schema = ""
        @Volatile var detail = ""
    }
    @Volatile private var lastAuthorization: Authorization? = null

    fun restoreSession(): Boolean = cookies.restore()

    fun diagnostics(): List<NetworkDiagnostic> = synchronized(history) { history.toList() }

    fun lastIdentitySchema(): String = lastAuthorization?.schema.orEmpty()

    fun identityDetail(): String = lastAuthorization?.detail.orEmpty()

    private suspend fun <T> execute(stage: String, request: Request, parse: (Payload) -> T): T {
        val started = now()
        var statusCode: Int? = null
        var redirects = 0
        var hasMediaCookie = false
        var issue: Issue? = null
        try {
            val payload = client.fetch(request, now) { code, hops, hasMedia ->
                statusCode = code
                redirects = hops
                hasMediaCookie = hasMedia
            }
            return parse(payload)
        } catch (e: CloudError) {
            issue = e.issue
            throw e
        } finally {
            val diagnostic = NetworkDiagnostic(stage, statusCode, redirects, (now() - started).coerceAtLeast(0),
                cookies.hasValidSession(), hasMediaCookie, issue)
            synchronized(history) {
                if (history.size == HISTORY_LIMIT) history.removeFirst()
                history.addLast(diagnostic)
            }
        }
    }

    private fun get(url: String, vararg params: Pair<String, String>): Request {
        val target = url.toHttpUrl().newBuilder()
        params.forEach { (key, value) -> target.addQueryParameter(key, value) }
        return Request.Builder().url(target.build()).build()
    }

    override suspend fun begin(): LoginChallenge = execute("begin",
        get("$LOGIN/getTokenForQrcodeLogin", "client_id" to "532", "v" to "1.2")
    ) { payload ->
        val token = payload.json.optJSONObject("data")?.optJSONObject("members")?.value("token")
            ?: throw CloudError(Issue.UNSUPPORTED)
        val link = "https://su.quark.cn/4_eMHBJ".toHttpUrl().newBuilder()
            .addQueryParameter("token", token)
            .addQueryParameter("client_id", "532")
            .addQueryParameter("ssb", "weblogin")
            .addQueryParameter("uc_param_str", "")
            .addQueryParameter("uc_biz_str", "S:custom|OPT:SAREA@0|OPT:IMMERSIVE@1|OPT:BACK_BTN_STYLE@0")
            .build()
        LoginChallenge(link.toString(), token)
    }

    override suspend fun poll(code: LoginChallenge) = execute("poll",
        get("$LOGIN/getServiceTicketByQrcodeToken", "token" to code.token)
    ) { Responses.scan(it.json) }

    override suspend fun authorize(confirmed: Scan.Confirmed): AccountKey {
        val attempt = Authorization()
        lastAuthorization = attempt
        val account = execute("authorize",
            get("https://pan.quark.cn/account/info", "st" to confirmed.ticket, "lw" to "scan")
        ) { payload ->
            attempt.schema = "info: " + Responses.keySummary(payload.json)
            attempt.detail = "cookies=${cookies.cookieNames().joinToString(",", "[", "]")}\ninfo: ${Responses.deepKeySummary(payload.json)}"
            try {
                Responses.identity(payload.json)
            } catch (e: CloudError) {
                if (e.issue != Issue.IDENTITY) throw e
                if (!cookies.hasValidSession()) throw CloudError(Issue.UNCONFIRMED)
                null
            }
        }
        if (account != null) return account

        return try {
            execute("authorize", get("$DRIVE/member", "pr" to "ucpro", "fr" to "pc",
                "fetch_subscribe" to "true", "fetch_identity" to "true")
            ) { payload ->
                attempt.schema += "; member: " + Responses.keySummary(payload.json)
                attempt.detail += "\nmember: ${Responses.deepKeySummary(payload.json)}"
                Responses.identity(payload.json)
            }
        } catch (e: CloudError) {
            if (e.issue == Issue.SESSION || e.issue == Issue.IDENTITY) throw e
            throw CloudError(Issue.IDENTITY)
        }
    }

    override suspend fun list(folder: String, page: Int): Page = withContext(Dispatchers.IO) {
        require(folder.isNotBlank() && page > 0)
        val request = get("$DRIVE/file/sort", "pr" to "ucpro", "fr" to "pc",
            "pdir_fid" to folder, "_page" to page.toString(), "_size" to BATCH.toString(),
            "_sort" to "file_type:asc,updated_at:desc", "fetch_all_file" to "1",
            "fetch_risk_file_name" to "1")
        execute("list", request) { Responses.page(it.json, page, BATCH) }
    }

    override suspend fun streams(entry: Entry): List<Stream> = withContext(Dispatchers.IO) {
        require(!entry.folder)
        val input = JSONObject().put("fid", entry.fid)
            .put("resolutions", "normal,low,high,super,2k,4k")
            .put("supports", "fmp4,m3u8")
        val request = Request.Builder().url("$DRIVE/file/v2/play?pr=ucpro&fr=pc&uc_param_str")
            .post(input.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        execute("streams", request) { Responses.streams(it.json, it.mediaCookie) }
    }

    override fun close() {
        lastAuthorization = null
        cookies.close()
        client.releaseAsync()
    }

    fun clearSession() {
        lastAuthorization = null
        try {
            cookies.clear()
        } finally {
            client.releaseAsync()
        }
    }

    private companion object {
        const val HISTORY_LIMIT = 20
        const val LOGIN = "https://uop.quark.cn/cas/ajax"
        const val DRIVE = "https://drive-pc.quark.cn/1/clouddrive"
        const val BATCH = 50
    }
}
