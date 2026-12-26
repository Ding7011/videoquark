package com.quarkmedia.player.data

import com.quarkmedia.player.domain.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject

internal object Responses {
    private val order = listOf("normal", "low", "high", "super", "2k", "4k")
    private val identityKeys = listOf("uid", "puid", "user_id", "userId", "member_id", "memberId",
        "account_id", "accountId", "uc_id", "ucId", "ucid", "open_id", "openId", "openid",
        "union_id", "unionId", "user_uid", "account_uid", "id")
    private val schemaKey = Regex("^[A-Za-z0-9_-]{1,32}$")

    private fun parseRetryAfterMs(header: String?): Long {
        val seconds = header?.trim().orEmpty()
        if (seconds.isEmpty() || seconds.any { it !in '0'..'9' }) return 2_000L
        // Clamp before multiplying, including digit strings larger than Long.MAX_VALUE.
        return (seconds.toLongOrNull() ?: 60L).coerceIn(1L, 60L) * 1_000L
    }

    fun checkStatus(
        httpCode: Int, json: JSONObject? = null, allowEmptyOnBadRequest: Boolean = false,
        retryAfterHeader: String? = null
    ) {
        if (httpCode == 429 || json?.optInt("status") == 429 || json?.optInt("code") == 429) {
            throw CloudError(Issue.RATE_LIMITED, parseRetryAfterMs(retryAfterHeader))
        }
        val status = when {
            httpCode !in 200..299 -> httpCode
            json?.optInt("status") in 400..599 -> json?.optInt("status")
            json?.optInt("code") in 400..599 -> json?.optInt("code")
            else -> null
        }
        if (status != null) {
            if (status == 400 && (allowEmptyOnBadRequest || json?.optInt("code") == 21005)) {
                throw CloudError(Issue.EMPTY)
            }
            throw CloudError(when (status) {
                401 -> Issue.SESSION
                403 -> Issue.FORBIDDEN
                404 -> Issue.MISSING
                408 -> Issue.TIMEOUT
                in 500..599 -> Issue.BUSY
                else -> Issue.UNSUPPORTED
            })
        }
        if (json?.optInt("code") == 21005) throw CloudError(Issue.EMPTY)
    }

    fun scan(json: JSONObject): Scan = when (json.optInt("status")) {
        50004002 -> Scan.Expired
        2000000 -> {
            val data = json.optJSONObject("data")
            val ticket = data?.optJSONObject("members")?.value("service_ticket")
                ?: data?.value("service_ticket") ?: throw CloudError(Issue.UNCONFIRMED)
            Scan.Confirmed(ticket)
        }
        else -> Scan.Waiting
    }

    /** Only explicit account fields qualify. Never derive identity from a session, name or avatar. */
    fun identity(json: JSONObject): AccountKey {
        val data = json.optJSONObject("data") ?: throw CloudError(Issue.IDENTITY)
        val profiles = listOfNotNull(data, data.optJSONObject("identity"), data.optJSONObject("config"),
            data.optJSONObject("user"), data.optJSONObject("user_info"),
            data.optJSONObject("userInfo"), data.optJSONObject("account"), data.optJSONObject("members"),
            data.optJSONObject("member_info"), data.optJSONObject("memberInfo"))
        for (key in identityKeys) {
            for (profile in profiles) {
                val value = profile.value(key) ?: continue
                if (value != "0" && value != "-1") return AccountKey("$key:$value")
            }
        }
        val uhx6 = data.value("uhx6")
        val createdAt = data.optLong("created_at")
        if (uhx6 != null && uhx6 != "0" && createdAt > 0L) {
            return AccountKey("member:$uhx6:$createdAt")
        }
        throw CloudError(Issue.IDENTITY)
    }

    private val avatarHosts = setOf("quark.cn", "alicdn.com", "alibaba.com", "uc.cn", "tbcdn.cn")
    private val phone = Regex("""(?:[+]?86[- ]?)?1[3-9](?:[- ]?\d){9}""")

    fun profile(json: JSONObject): AccountProfile {
        val account = identity(json)
        val data = json.getJSONObject("data")
        val sections = listOf(data) + listOf("identity", "config", "user", "user_info", "userInfo", "account",
            "members", "member_info", "memberInfo").mapNotNull { data.optJSONObject(it) }
        fun strings(vararg keys: String) = keys.asSequence().flatMap { key ->
            sections.asSequence().mapNotNull { (it.opt(key) as? String)?.trim() }
        }.filter { it.isNotEmpty() && it.none(Char::isISOControl) }

        val name = strings("nickname", "uname", "nick_name").firstOrNull {
            it.length <= 128 && !phone.containsMatchIn(it) && it != account.storageId().substringAfter(':')
        }
        val avatar = strings("avatar_url", "avatarUrl", "avatar", "head_url").firstNotNullOfOrNull { raw ->
            if (raw.length > 2048 || !raw.startsWith("https://", true) || '\\' in raw) return@firstNotNullOfOrNull null
            val url = raw.toHttpUrlOrNull() ?: return@firstNotNullOfOrNull null
            url.toString().takeIf {
                url.isHttps && url.port == 443 && url.username.isEmpty() && url.password.isEmpty() &&
                    avatarHosts.any { url.host == it || url.host.endsWith(".$it") }
            }
        }
        fun flag(key: String) = sections.any { it.optBoolean(key) || it.optInt(key) == 1 }
        val labels = strings("vip_label", "vipLabel", "vip_type", "member_type").map { it.uppercase() }.toSet()
        val vip = when {
            "SVIP" in labels || flag("is_svip") -> "SVIP"
            "VIP" in labels || flag("is_vip") -> "VIP"
            else -> null
        }
        return AccountProfile(account, name, avatar, vip)
    }

    internal fun keySummary(json: JSONObject): String {
        fun keys(obj: JSONObject) = obj.keys().asSequence().filter(schemaKey::matches)
            .sorted().take(12).joinToString(",", "[", "]")

        val dataKeys = when (val data = json.opt("data")) {
            is JSONObject -> keys(data)
            is JSONArray -> "array"
            else -> "missing"
        }
        return "top=${keys(json)} data=$dataKeys"
    }

    fun page(json: JSONObject, number: Int, size: Int): Page {
        val data = json.optJSONObject("data")
        val list = data?.optJSONArray("list") ?: throw CloudError(Issue.UNSUPPORTED)
        val rawFids = linkedSetOf<String>()
        val entries = buildList {
            for (i in 0 until list.length()) {
                val item = list.optJSONObject(i) ?: continue
                val id = item.value("fid") ?: continue
                rawFids.add(id)
                val name = item.value("file_name") ?: continue
                val folder = item.optBoolean("dir") || item.optInt("file_type", -1) == 0 ||
                    item.optString("obj_category") == "folder"
                val category = item.value("obj_category") ?: item.optString("category")
                if (folder || VideoFiles.candidate(name, category)) {
                    val updatedAt = item.optLong("updated_at").takeIf { it > 0L }
                        ?: item.optLong("l_updated_at").coerceAtLeast(0L)
                    add(Entry(id, name, folder, item.optLong("size"), updatedAt))
                }
            }
        }.distinctBy { it.fid }
        val total = json.optJSONObject("metadata")?.optInt("_total", -1) ?: -1
        val more = if (total >= 0) number * size < total else list.length() >= size
        return Page(entries, more && list.length() > 0, rawFids.toList())
    }

    fun streams(json: JSONObject, credential: String): List<Stream> {
        val rows = json.optJSONObject("data")?.optJSONArray("video_list") ?: throw CloudError(Issue.EMPTY)
        val items = buildList {
            for (i in 0 until rows.length()) {
                val row = rows.optJSONObject(i) ?: continue
                val info = row.optJSONObject("video_info") ?: continue
                val url = info.value("url")?.toHttpUrlOrNull() ?: continue
                if (!url.isHttps || url.username.isNotEmpty() || url.password.isNotEmpty()) continue
                val quality = row.optString("resolution").lowercase()
                val hls = url.encodedPath.endsWith(".m3u8", true) ||
                    url.queryParameter("format").equals("m3u8", true) ||
                    listOf("format", "type", "video_type").any { key ->
                        (info.value(key) ?: row.value(key))?.lowercase() in setOf("m3u8", "hls")
                    }
                add(Stream(quality, url.toString(), credential, hls))
            }
        }.distinctBy { it.quality }.sortedByDescending { order.indexOf(it.quality) }
        if (items.isEmpty()) throw CloudError(Issue.EMPTY)
        return items
    }

    fun JSONObject.value(key: String): String? {
        val value = opt(key)
        if (value !is String && value !is Number) return null
        return value.toString().trim().takeIf { it.isNotEmpty() && it != "null" }
    }
}
