package com.quarkmedia.player.data

import com.quarkmedia.player.data.Responses.value
import com.quarkmedia.player.domain.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/** Scope: one login and the resulting drive session. No persistent auth state in 1A. */
class QuarkDrive : Drive {
    private val cookies = SessionCookies()
    private val client = driveClient(cookies)

    private suspend fun get(url: String, vararg params: Pair<String, String>): JSONObject {
        val target = url.toHttpUrl().newBuilder()
        params.forEach { (key, value) -> target.addQueryParameter(key, value) }
        return client.fetch(Request.Builder().url(target.build()).build()).json
    }

    override suspend fun begin(): LoginChallenge {
        val json = get("$LOGIN/getTokenForQrcodeLogin", "client_id" to "532", "v" to "1.2")
        val token = json.optJSONObject("data")?.optJSONObject("members")?.value("token")
            ?: throw CloudError(Issue.UNSUPPORTED)
        val link = "https://su.quark.cn/4_eMHBJ".toHttpUrl().newBuilder()
            .addQueryParameter("token", token)
            .addQueryParameter("client_id", "532")
            .addQueryParameter("ssb", "weblogin")
            .addQueryParameter("uc_param_str", "")
            .addQueryParameter("uc_biz_str", "S:custom|OPT:SAREA:0|OPT:IMMERSIVE:1|OPT:BACK_BTN_STYLE:0")
            .build()
        return LoginChallenge(link.toString(), token)
    }

    override suspend fun poll(code: LoginChallenge) =
        Responses.scan(get("$LOGIN/getServiceTicketByQrcodeToken", "token" to code.token))

    override suspend fun authorize(confirmed: Scan.Confirmed): AccountKey {
        val account = get("https://pan.quark.cn/account/info", "st" to confirmed.ticket, "lw" to "scan")
        return Responses.identity(account)
    }

    override suspend fun list(folder: String, page: Int): Page = withContext(Dispatchers.IO) {
        require(folder.isNotBlank() && page > 0)
        val response = get("$DRIVE/file/sort", "pr" to "ucpro", "fr" to "pc",
            "pdir_fid" to folder, "_page" to page.toString(), "_size" to BATCH.toString(),
            "_sort" to "file_type:asc,updated_at:desc", "fetch_all_file" to "1",
            "fetch_risk_file_name" to "1")
        Responses.page(response, page, BATCH)
    }

    override suspend fun streams(entry: Entry): List<Stream> = withContext(Dispatchers.IO) {
        require(!entry.folder)
        val input = JSONObject().put("fid", entry.fid)
            .put("resolutions", "normal,low,high,super,2k,4k")
            .put("supports", "fmp4,m3u8")
        val request = Request.Builder().url("$DRIVE/file/v2/play?pr=ucpro&fr=pc&uc_param_str")
            .post(input.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        val payload = client.fetch(request)
        Responses.streams(payload.json, payload.mediaCookie)
    }

    override fun close() {
        cookies.clear()
        client.releaseAsync()
    }

    private companion object {
        const val LOGIN = "https://uop.quark.cn/cas/ajax"
        const val DRIVE = "https://drive-pc.quark.cn/1/clouddrive"
        const val BATCH = 50
    }
}
