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
    private val checksum = Regex("""[\[(][a-f0-9]{8}[\])]""", RegexOption.IGNORE_CASE)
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
                in '！'..'～' -> '!' + (c - '！')
                '【', '〔' -> '['
                '】', '〕' -> ']'
                else -> if (c.isWhitespace()) ' ' else c
            })
        }
    }.trim()

    private class Candidate(val entry: Entry) {
        private val stem = normalizedStem(entry.name)
        val shortName = stem.replace(checksum, "").replace(technical, "").replace(emptyBrackets, "")
            .replace(separators, " ").trim(' ', '.', '_', '-').ifBlank { stem.ifBlank { "视频" } }

        // Compare digit runs without converting potentially long IDs to machine integers.
        val parts = naturalParts.findAll(stem.lowercase()).map {
            it.value.trimStart('0').ifEmpty { "0" }
        }.toList()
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

    fun parse(entries: List<Entry>): EpisodePlan {
        val ordered = entries.filter(Entry::isCandidateVideo).map(::Candidate).sortedWith(naturalOrder)
        if (ordered.isEmpty()) return EpisodePlan(emptyList(), false)
        val nameCounts = ordered.groupingBy { it.shortName }.eachCount()
        val reserved = nameCounts.keys.toMutableSet()
        val suffixes = mutableMapOf<String, Int>()
        val items = ordered.mapIndexed { index, candidate ->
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
            val episode = index + 1
            EpisodeItem(candidate.entry, null, episode, "第${episode}集", shortName)
        }
        return EpisodePlan(items, false)
    }
}
