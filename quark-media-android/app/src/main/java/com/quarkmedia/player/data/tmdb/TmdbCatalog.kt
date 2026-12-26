package com.quarkmedia.player.data.tmdb

import com.quarkmedia.player.data.local.MediaType
import java.util.Locale

object TmdbCatalog {
    val movieGenres: Map<Int, String> = linkedMapOf(
        28 to "动作",
        12 to "冒险",
        16 to "动画",
        35 to "喜剧",
        80 to "犯罪",
        99 to "纪录",
        18 to "剧情",
        10751 to "家庭",
        14 to "奇幻",
        36 to "历史",
        27 to "恐怖",
        10402 to "音乐",
        9648 to "悬疑",
        10749 to "爱情",
        878 to "科幻",
        10770 to "电视电影",
        53 to "惊悚",
        10752 to "战争",
        37 to "西部"
    )

    val tvGenres: Map<Int, String> = linkedMapOf(
        10759 to "动作冒险",
        16 to "动画",
        35 to "喜剧",
        80 to "犯罪",
        99 to "纪录",
        18 to "剧情",
        10751 to "家庭",
        10762 to "儿童",
        9648 to "悬疑",
        10763 to "新闻",
        10764 to "真人秀",
        10765 to "科幻奇幻",
        10766 to "肥皂剧",
        10767 to "脱口秀",
        10768 to "战争政治",
        37 to "西部"
    )

    val regions: Map<String, String> = linkedMapOf(
        "CN" to "中国大陆",
        "HK" to "中国香港",
        "TW" to "中国台湾",
        "JP" to "日本",
        "KR" to "韩国",
        "US" to "美国",
        "GB" to "英国",
        "FR" to "法国",
        "DE" to "德国",
        "IN" to "印度",
        "TH" to "泰国",
        "CA" to "加拿大",
        "AU" to "澳大利亚",
        "ES" to "西班牙",
        "IT" to "意大利",
        "RU" to "俄罗斯",
        "SE" to "瑞典",
        "DK" to "丹麦",
        "NO" to "挪威",
        "NL" to "荷兰",
        "BE" to "比利时",
        "CH" to "瑞士",
        "AT" to "奥地利",
        "PL" to "波兰",
        "CZ" to "捷克",
        "IE" to "爱尔兰",
        "NZ" to "新西兰",
        "MX" to "墨西哥",
        "BR" to "巴西",
        "AR" to "阿根廷",
        "SG" to "新加坡",
        "MY" to "马来西亚",
        "ID" to "印度尼西亚",
        "PH" to "菲律宾",
        "VN" to "越南",
        "TR" to "土耳其",
        "IL" to "以色列",
        "IR" to "伊朗",
        "ZA" to "南非",
        "SU" to "苏联"
    )

    private val isoCode = Regex("^[A-Z]{2}$")

    fun genreName(mediaType: String, id: Int): String? {
        val primary = if (mediaType == MediaType.TV) tvGenres else movieGenres
        val secondary = if (mediaType == MediaType.TV) movieGenres else tvGenres
        return primary[id] ?: secondary[id]
    }

    fun genreNames(mediaType: String, ids: Collection<Int>): List<String> =
        ids.mapNotNull { genreName(mediaType, it) }.distinct()

    fun regionName(code: String): String {
        val normalized = code.trim().uppercase(Locale.ROOT)
        return regions[normalized] ?: normalized
    }

    fun regionNames(codes: Collection<String>): List<String> =
        codes.mapNotNull { it.trim().uppercase(Locale.ROOT).takeIf(isoCode::matches) }
            .distinct()
            .map(::regionName)

    fun encodeGenreIds(ids: Collection<Int>): String =
        ids.asSequence().filter { it > 0 }.distinct().joinToString(",")

    fun parseGenreIds(raw: String?): List<Int> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.split(',').mapNotNull { it.trim().toIntOrNull()?.takeIf { id -> id > 0 } }.distinct()
    }

    fun encodeRegionCodes(codes: Collection<String>): String =
        codes.asSequence()
            .map { it.trim().uppercase(Locale.ROOT) }
            .filter(isoCode::matches)
            .distinct()
            .joinToString(",")

    fun parseRegionCodes(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.split(',')
            .map { it.trim().uppercase(Locale.ROOT) }
            .filter(isoCode::matches)
            .distinct()
    }
}

object TmdbPrivacyFilter {
    private val personalSegment = Regex(
        """(?i)^(?:相册|手机相册|照片|手机照片|云相册|备份相册|家庭相册|宝宝照片|""" +
            """录屏|屏幕录制|截图|截屏|行车记录仪?|监控录像?|安防监控|""" +
            """微信文件|微信备份|微信图片|微信视频|qq文件|qq备份|""" +
            """工作文档|工作资料|公司资料|合同文档|发票|财务资料|个人资料|证件照?|手机备份|备份|""" +
            """dcim|camera|camera\s*roll|photos?|pictures?|screenshots?|screen\s*record(?:ing)?s?|""" +
            """wechat|weixin|qq_images|dashcam|work\s*docs?|documents?|invoices?|contracts?)$"""
    )

    private val personalFilename = Regex(
        """(?i)^(?:img|vid|pxl|dsc|dji|mvi|mov|screen_?record|screenshot|wx_camera|mmexport|rec)[_\-\s]*\d{6,}"""
    )

    /**
     * Blocks likely personal photo, screen-recording, chat-backup, or work-document folders
     * from sending names to TMDB without blocking real movies/shows such as "工作细胞".
     */
    fun isBlockedPersonalPath(parentPath: String, rawName: String = ""): Boolean {
        if (parentPath.isNotBlank()) {
            val segments = parentPath.split('/', '\\').map { it.trim() }.filter { it.isNotEmpty() }
            if (segments.any { personalSegment.matches(it) }) return true
        }
        val stem = rawName.trim().substringBeforeLast('.')
        return stem.isNotEmpty() && personalFilename.containsMatchIn(stem)
    }
}
