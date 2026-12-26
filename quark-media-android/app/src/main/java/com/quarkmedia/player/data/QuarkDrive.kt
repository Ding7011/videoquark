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

    @Volatile internal var onSessionExpired: (() -> Unit)? = null
    @Volatile private var closed = false
    private val cookies = SessionCookies(store, now)
    private val client = clientFactory(cookies)
    private val history = ArrayDeque<NetworkDiagnostic>(HISTORY_LIMIT)

    // Each attempt writes only its own summary, even if it finishes after logout or a new attempt.
    private class Authorization {
        @Volatile var schema = ""
    }
    @Volatile private var lastAuthorization: Authorization? = null

    fun restoreSession(): Boolean = cookies.restore()

    fun diagnostics(): List<NetworkDiagnostic> = synchronized(history) { history.toList() }

    fun lastIdentitySchema(): String = lastAuthorization?.schema.orEmpty()

    private suspend fun <T> execute(
        stage: String,
        request: Request,
        allowEmptyOnBadRequest: Boolean = false,
        parse: (Payload) -> T
    ): T {
        if (closed) throw kotlinx.coroutines.CancellationException("Drive closed")
        val started = now()
        var statusCode: Int? = null
        var redirects = 0
        var hasMediaCookie = false
        var issue: Issue? = null
        try {
            val payload = client.fetch(request, now, allowEmptyOnBadRequest) { code, hops, hasMedia ->
                statusCode = code
                redirects = hops
                hasMediaCookie = hasMedia
            }
            return parse(payload)
        } catch (e: CloudError) {
            issue = e.issue
            if (issue == Issue.SESSION && (stage == "list" || stage == "streams")) onSessionExpired?.invoke()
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

    override suspend fun authorize(confirmed: Scan.Confirmed): AccountKey = authorizeProfile(confirmed).account

    suspend fun authorizeProfile(confirmed: Scan.Confirmed): AccountProfile {
        val attempt = Authorization()
        lastAuthorization = attempt
        val account = execute("authorize",
            get("https://pan.quark.cn/account/info", "st" to confirmed.ticket, "lw" to "scan")
        ) { payload ->
            attempt.schema = "info: " + Responses.keySummary(payload.json)
            try {
                Responses.profile(payload.json)
            } catch (e: CloudError) {
                if (e.issue != Issue.IDENTITY) throw e
                if (!cookies.hasValidSession()) throw CloudError(Issue.UNCONFIRMED)
                null
            }
        }
        if (account != null) return account

        return try {
            memberProfile { attempt.schema += "; member: $it" }
        } catch (e: CloudError) {
            if (e.issue == Issue.SESSION || e.issue == Issue.IDENTITY) throw e
            throw CloudError(Issue.IDENTITY)
        }
    }

    suspend fun fetchProfile(): AccountProfile {
        val primary = try {
            execute("authorize", get("https://pan.quark.cn/account/info")) { Responses.profile(it.json) }
        } catch (e: CloudError) {
            if (e.issue !in setOf(Issue.IDENTITY, Issue.UNSUPPORTED, Issue.MISSING)) throw e
            null
        }
        return primary ?: memberProfile {}
    }

    private suspend fun memberProfile(onSchema: (String) -> Unit): AccountProfile =
        execute("authorize", get("$DRIVE/member", "pr" to "ucpro", "fr" to "pc",
            "fetch_subscribe" to "true", "fetch_identity" to "true")
        ) { payload ->
            onSchema(Responses.keySummary(payload.json))
            Responses.profile(payload.json)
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
        execute("streams", request, allowEmptyOnBadRequest = true) { Responses.streams(it.json, it.mediaCookie) }
    }

    @Synchronized override fun close() {
        if (closed) return
        closed = true
        onSessionExpired = null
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
