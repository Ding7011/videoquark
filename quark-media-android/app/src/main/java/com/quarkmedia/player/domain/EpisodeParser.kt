package com.quarkmedia.player.domain

class EpisodeItem(
    val entry: Entry,
    val season: Int?,
    val episode: Int?,
    val displayLabel: String,
    val shortName: String
)

class EpisodePlan(val items: List<EpisodeItem>, val fallbackToNaturalOrder: Boolean) {
    val candidateCount: Int get() = items.size
}

internal fun Entry.isCandidateVideo() = !folder && VideoFiles.candidate(name, "")

object EpisodeParser {
    private data class Numbering(val season: Int?, val episode: Int) {
        fun label() = if (season == null) "第${episode}集" else "第${season}季第${episode}集"
    }

    private const val ORDINAL = """(?:[0-9]+|[零〇一二两三四五六七八九十百千]+)"""
    private const val EN_EPISODE = """EP?\.?\s*(-?[0-9]+)(?![a-z0-9])"""
    private const val CN_EPISODE = """第\s*(-?$ORDINAL)\s*[集话]"""
    private val seasonEn = Regex("""(?<![a-z0-9])S([0-9]+)[ ._-]*$EN_EPISODE""", RegexOption.IGNORE_CASE)
    private val seasonCn = Regex("""第\s*($ORDINAL)\s*季[ ._-]*$CN_EPISODE""")
    private val episodeEn = Regex("""(?<![a-z0-9])$EN_EPISODE""", RegexOption.IGNORE_CASE)
    private val episodeCn = Regex(CN_EPISODE)
    private val bracketTag = Regex("""\[([^\[\]]*)]""")
    private val checksum = Regex("""[\[(][a-f0-9]{8}[\])]""", RegexOption.IGNORE_CASE)
    private val numeric = Regex("-?[0-9]+")
    private val date = Regex("""[0-9]{4}(?:0[1-9]|1[0-2])(?:0[1-9]|[12][0-9]|3[01])""")
    private val technical = Regex(
        """(?<![a-z0-9])(?:480p|720p|1080p|2160p|[48]k|(?:8|10)bit|[hx]\.?26[45]|hevc|av1|avc|""" +
            """web[ ._-]?dl|webrip|blu[ ._-]?ray|hdr(?:10)?|sdr)(?![a-z0-9])""",
        RegexOption.IGNORE_CASE
    )
    private val emptyBrackets = Regex("""\[[\s._-]*]|\([\s._-]*\)""")
    private val separators = Regex("""[\s._-]{2,}""")
    private val naturalParts = Regex("[0-9]+|[^0-9]+")

    private fun normalizedStem(name: String) = buildString {
        for (c in name.substringBeforeLast('.')) {
            append(when (c) {
                in '０'..'９' -> '0' + (c - '０')
                '［', '【', '〔' -> '['
                '］', '】', '〕' -> ']'
                '（' -> '('
                '）' -> ')'
                '．' -> '.'
                '＿' -> '_'
                '－' -> '-'
                else -> if (c.isWhitespace()) ' ' else c
            })
        }
    }.trim()

    private class Candidate(val entry: Entry) {
        private val stem = normalizedStem(entry.name)
        val number = extract(stem)
        val shortName = stem.replace(checksum, "").replace(technical, "").replace(emptyBrackets, "")
            .replace(separators, " ").trim(' ', '.', '_', '-').ifBlank { stem.ifBlank { "视频" } }

        // Compare digit runs without converting potentially long IDs to machine integers.
        val parts = naturalParts.findAll(stem.lowercase()).map {
            it.value.trimStart('0').ifEmpty { "0" }
        }.toList()
    }

    private fun ordinal(text: String): Int? {
        text.toIntOrNull()?.let { return it }
        val digits = text.replace('〇', '零').replace('两', '二')
        var total = 0
        var pending = 0
        var lastUnit = 10000
        for (c in digits) {
            val unit = when (c) {
                '千' -> 1000
                '百' -> 100
                '十' -> 10
                else -> {
                    val digit = "零一二三四五六七八九".indexOf(c)
                    if (digit < 0 || pending > 9999) return null
                    pending = pending * 10 + digit
                    continue
                }
            }
            if (unit >= lastUnit || pending > 9) return null
            total += (if (pending == 0) 1 else pending) * unit
            pending = 0
            lastUnit = unit
        }
        return total + pending
    }

    private fun extract(stem: String): Numbering? {
        // A release-group tag is not part of the title. Keep standalone bracketed markers.
        val title = bracketTag.replace(stem.replace(checksum, " ")) { match ->
            val tag = match.groupValues[1].trim()
            if (seasonEn.matches(tag) || seasonCn.matches(tag) ||
                episodeEn.matches(tag) || episodeCn.matches(tag)) " $tag " else " "
        }
        val pair = seasonEn.find(title) ?: seasonCn.find(title)
        if (pair != null) {
            val season = ordinal(pair.groupValues[1]) ?: return null
            return Numbering(season, ordinal(pair.groupValues[2]) ?: return null)
        }
        val single = episodeEn.find(title) ?: episodeCn.find(title)
        if (single != null) return Numbering(null, ordinal(single.groupValues[1]) ?: return null)

        // Only the original normalized stem can qualify as a bare number.
        if (!numeric.matches(stem) || date.matches(stem)) return null
        val n = stem.toIntOrNull() ?: return null
        if (stem.length == 4 && n in 1900..2030) return null
        return Numbering(null, n)
    }

    private fun naturalCompare(a: Candidate, b: Candidate): Int {
        for (index in 0 until minOf(a.parts.size, b.parts.size)) {
            val left = a.parts[index]
            val right = b.parts[index]
            if (left[0] in '0'..'9' && right[0] in '0'..'9' && left.length != right.length) {
                return left.length.compareTo(right.length)
            }
            val order = left.compareTo(right)
            if (order != 0) return order
        }
        return a.parts.size.compareTo(b.parts.size)
    }

    private val naturalOrder = Comparator(::naturalCompare)
        .thenBy { it.entry.name }.thenBy { it.entry.fid }
    private val episodeOrder = compareBy<Candidate> { it.number == null }
        .thenBy { it.number?.season ?: 0 }.thenBy { it.number?.episode }.then(naturalOrder)

    fun parse(entries: List<Entry>): EpisodePlan {
        val candidates = entries.filter(Entry::isCandidateVideo).map(::Candidate)
        val numbers = candidates.mapNotNull { it.number }
        val counts = numbers.groupingBy { it }.eachCount()
        val fallback = numbers.size * 2 < candidates.size || numbers.any { it.episode <= 0 } ||
            numbers.groupBy { it.season }.values.any { season ->
                val extras = season.size - season.distinct().size
                extras * 4 >= season.size
            }

        val ordered = candidates.sortedWith(if (fallback) naturalOrder else episodeOrder)
        val nameCounts = ordered.groupingBy { it.shortName }.eachCount()
        val reserved = nameCounts.keys.toMutableSet()
        val suffixes = mutableMapOf<String, Int>()
        val items = ordered.map { candidate ->
            val base = candidate.shortName
            var shortName = base
            if (nameCounts.getValue(base) > 1) {
                var suffix = suffixes[base] ?: 0
                do {
                    suffix++
                    shortName = "$base ($suffix)"
                } while (!reserved.add(shortName))
                suffixes[base] = suffix
            }
            val number = candidate.number?.takeIf { it.episode > 0 }
            val label = if (!fallback && number != null && counts[number] == 1) number.label() else shortName
            EpisodeItem(candidate.entry, number?.season, number?.episode, label, shortName)
        }
        return EpisodePlan(items, fallback)
    }
}
