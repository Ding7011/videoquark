package com.quarkmedia.player.domain

class EpisodeItem(
    val entry: Entry,
    val season: Int?,
    val episode: Int?,
    val displayLabel: String,
    val shortName: String,
    val versions: List<Entry> = listOf(entry)
)

class EpisodePlan(val items: List<EpisodeItem>, val fallbackToNaturalOrder: Boolean) {
    val candidateCount: Int get() = items.size
}

internal fun Entry.isCandidateVideo() = !folder && VideoFiles.candidate(name, "")

object EpisodeParser {
    private const val MIN_SERIES_REFERENCE_BYTES = 30L * 1024 * 1024
    private const val TINY_PLACEHOLDER_BYTES = 5L * 1024 * 1024
    private const val AD_BUMPER_MAX_BYTES = 25L * 1024 * 1024
    private val checksum = Regex("""[\[(][a-f0-9]{8}[\])]""", RegexOption.IGNORE_CASE)
    internal val technical = Regex(
        """(?<![a-z0-9])(?:480p|720p|1080p|2160p|[48]k|(?:8|10)bit|[hx]\.?26[45]|hevc|av1|avc|""" +
            """web[ ._-]?dl|webrip|blu[ ._-]?ray|hdr(?:10)?|sdr)(?![a-z0-9])""",
        RegexOption.IGNORE_CASE
    )
    private val emptyBrackets = Regex("""\[[\s._-]*]|\([\s._-]*\)""")
    private val separators = Regex("""[\s._-]{2,}""")
    private val naturalParts = Regex("[0-9]+|[^0-9]+")
    private val adKeyword = Regex(
        """更多.{0,12}(?:下载|资源|剧集|电影|关注)|请访问|防失联|关注公众号|公众号|扫码(?:进群|关注)|加群|资源群|永久地址|最新地址|免费看剧|打包下载""",
        RegexOption.IGNORE_CASE
    )
    private val urlPattern = Regex("""(?:https?://|www\.)[a-z0-9._~:/?#\[\]@!$&'()*+,;=%-]+""", RegexOption.IGNORE_CASE)
    private val bracketSegment = Regex("""\[[^\[\]]*]|\([^()]*\)""")
    private val punctuation = Regex("""[\s._\-+|/\\,~!@#$%^&*=:;'"`?<>]+""")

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
        val stem = normalizedStem(entry.name)
        val shortName = stem.replace(checksum, "").replace(technical, "").replace(emptyBrackets, "")
            .replace(separators, " ").trim(' ', '.', '_', '-').ifBlank { stem.ifBlank { "视频" } }

        // Compare digit runs without converting potentially long IDs to machine integers.
        val parts = naturalParts.findAll(stem.lowercase()).map {
            it.value.trimStart('0').ifEmpty { "0" }
        }.toList()
    }

    private fun isPureAdName(stem: String): Boolean {
        if (!adKeyword.containsMatchIn(stem)) return false
        val remainder = stem.replace(bracketSegment, " ")
            .replace(urlPattern, " ")
            .replace(adKeyword, " ")
            .replace(punctuation, "")
        return remainder.isEmpty()
    }

    private fun filterPlayableSeriesCandidates(candidates: List<Candidate>): List<Candidate> {
        if (candidates.isEmpty()) return candidates
        val positiveSizes = candidates.mapNotNull { it.entry.bytes.takeIf { bytes -> bytes > 0L } }.sorted()
        val maxBytes = positiveSizes.lastOrNull() ?: 0L
        val medianBytes = if (positiveSizes.isEmpty()) 0L else positiveSizes[positiveSizes.size / 2]
        return candidates.filterNot { candidate ->
            val bytes = candidate.entry.bytes
            val isZeroSizedInRealFolder = maxBytes > 0L && bytes <= 0L
            val isTinyPlaceholder = maxBytes >= MIN_SERIES_REFERENCE_BYTES &&
                bytes in 1L until TINY_PLACEHOLDER_BYTES &&
                bytes <= medianBytes / 20
            val isAdBumper = maxBytes >= MIN_SERIES_REFERENCE_BYTES &&
                bytes in 1L until AD_BUMPER_MAX_BYTES &&
                bytes <= medianBytes / 10 &&
                adKeyword.containsMatchIn(candidate.stem)
            val isPureAdPlaceholder = bytes < AD_BUMPER_MAX_BYTES && isPureAdName(candidate.stem)
            isZeroSizedInRealFolder || isTinyPlaceholder || isAdBumper || isPureAdPlaceholder
        }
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

    private val resolution = Regex("""(?i)(?<![a-z0-9])([248]k|\d{3,4}p)(?![a-z0-9])""")

    private fun resolutionRank(entry: Entry) = when (val tag = resolution.find(entry.name)?.value?.lowercase()) {
        "8k" -> 4320
        "4k" -> 2160
        "2k" -> 1440
        else -> tag?.dropLast(1)?.toIntOrNull() ?: 0
    }

    fun parseGrouped(
        entries: List<Entry>, groupKeysByFid: Map<String, String>, preferredFileFids: Set<String> = emptySet()
    ): EpisodePlan {
        // Linked insertion order fixes a slot's position before choosing its playback version.
        val slots = playable(entries).groupBy { candidate ->
            val key = groupKeysByFid[candidate.entry.fid]
            if (key.isNullOrBlank()) "file:${candidate.entry.fid}" else "group:$key"
        }
        val quality = compareBy<Candidate> { it.entry.fid in preferredFileFids }
            .thenBy { it.entry.bytes }.thenBy { resolutionRank(it.entry) }
        val versions = slots.values.associate { group -> group.maxWith(quality) to group.map { it.entry } }
        return number(versions.keys.toList(), versions)
    }

    private fun playable(entries: List<Entry>) =
        filterPlayableSeriesCandidates(entries.filter(Entry::isCandidateVideo).map(::Candidate)).sortedWith(naturalOrder)

    internal fun orderedEntries(entries: List<Entry>) = playable(entries).map { it.entry }

    fun parse(entries: List<Entry>): EpisodePlan = number(playable(entries))

    private fun number(ordered: List<Candidate>, versions: Map<Candidate, List<Entry>> = emptyMap()): EpisodePlan {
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
            EpisodeItem(candidate.entry, null, episode, "第${episode}集", shortName,
                versions[candidate] ?: listOf(candidate.entry))
        }
        return EpisodePlan(items, false)
    }
}
