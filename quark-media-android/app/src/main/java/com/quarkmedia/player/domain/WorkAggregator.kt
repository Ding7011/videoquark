package com.quarkmedia.player.domain

import com.quarkmedia.player.data.local.*
import com.quarkmedia.player.data.tmdb.TmdbNameParser
import java.text.Normalizer

class FolderAggregation(val works: List<LibraryItemEntity>, val workFiles: List<WorkFileEntity>)

/** One complete directory. Ancestors are supplied from the source root to the immediate parent. */
object WorkAggregator {
    private val container = Regex(
        """(?i)下载|转存|新建文件夹(?:\s*\(\d+\))?|电影|电视剧|剧集|科幻|合集|来自共享|收藏|追番|""" +
            """视频|影视|资源|网盘|我的资源|来自分享|番剧|动漫|动画|综艺|纪录片|动作|喜剧|爱情|恐怖|悬疑|""" +
            """特摄|国漫|日漫|美剧|韩剧|日剧|港剧|台剧|movies?|tv|series|downloads?|videos?"""
    )
    private val season = Regex(
        """(?i)第\s*([零一二三四五六七八九十两\d]+)\s*[季期]|(?<![a-z0-9])s(?:eason)?[ ._-]*(\d{1,3})(?!\d)"""
    )
    private val episode = Regex(
        """(?i)(?<![a-z])(?:episode|ep?)[ ._-]*(\d{1,5})(?:\.\d+)?(?:\s*[、,&~～\-+]\s*(?:ep?\s*)?\d{1,5})*(?!\d)|""" +
            """(?<![0-9.])(?:第\s*)?(\d{1,4})(?:\.\d+)?(?:\s*[、,&~～\-+]\s*\d{1,4})*\s*[集话話]"""
    )
    private val specialCut = Regex(
        """(?i)导演剪辑版?|导剪版|加长版|未放送版?|未播出版?|特别版|特別版|director'?s?\s*cut|extended\s*(?:cut|edition)"""
    )
    private val bracketExtra = Regex(
        """(?i)[\[\(【（][^\]\)】）]{0,40}?(?:${SourceResolver.extra.pattern})[^\]\)】）]{0,40}?[\]\)】）]"""
    )
    private val bracketEpisode = Regex(
        """(?i)[\[\(【（]\s*(?:ep?\s*)?(\d{1,4})(?:v\d)?(?:\s*(?:end|fin|完|完结))?\s*[\]\)】）]"""
    )
    private val dashEpisode = Regex(
        """(?i)\s+[-–—]\s+(\d{1,4})(?:v\d)?(?=$|[\s\[\(【（._-])"""
    )
    private val releaseGroupBracket = Regex(
        """(?i)[\[\(【（]\s*(?:(?:ani|lolihouse|sweetsub|kamigami|subsplease|erai-raws|vcb-studio|dbd-raws|kisssub|dmhy|""" +
            """nc-raws|nekomoe[^\]\)】）]*|sakurato[^\]\)】）]*)|""" +
            """[^\]\)】）]{1,48}?(?:raws?|subs?|studio|rips?|team|group|字幕组|压制组|汉化组|搬运组?|发布组|""" +
            """桜都|幻樱|漫猫|星空|诸神|千夏|澄空|华盟|极影|动漫国|喵萌)[^\]\)】）]*)\s*[\]\)】）]"""
    )
    private val year = Regex("""(?<![a-zA-Z0-9])(?:19|20)\d{2}(?![a-zA-Z0-9])""")
    private val number = Regex("""\d{1,3}""")
    private val numberedTitle = Regex("""^(.+?)\s+(0\d{1,2}|\d{1,3})$""")
    private val leadingNumberTitle = Regex("""^(\d{1,3})\s+(.+)$""")
    private val technical = Regex(
        """(?i)(?<![a-z0-9])(?:2k|1440p|uhd|fhd|remux|bdremux|bdrip|bdmv|dvdrip|tvrip|hdtv|hdrip|""" +
            """flac(?:x\d)?|dts(?:-?hd)?(?:\s*ma)?|e-?ac-?3|ddp?(?:\d\.\d)?|dd\+|aac(?:\d(?:\.\d)?)?|""" +
            """mp3|opus|alac|l?pcm|atmos|truehd|ma10p?|hi10p?|hi444pp|dovi|dv|hdr10\+?|dolby(?:\s*vision)?|imax|""" +
            """60fps|120fps|24fps|2\.0|5\.1|7\.1|chs|cht|jpn|jap|eng|kor|sub|gb|big5|ass|srt|""" +
            """baha|amzn|netflix|nf|dsnp|hmax|atvp|hulu|cr|b-?global|""" +
            """v[2-9]|fin|end|[a-f0-9]{8})(?![a-z0-9])|""" +
            """(?<![一-龥])(?:${TmdbNameParser.CJK_SPEC_TOKENS})+(?![一-龥])"""
    )
    private val specialSubdirMarker = Regex("""(?:小剧场|小劇場|迷你剧场|迷你劇場|特别篇|特別篇|番外篇|番外)""")
    private val theatricalOrMovieDir = Regex(
        """(?<![一-龥\u3040-\u30ffa-zA-Z0-9])(?:剧场|劇場)(?![一-龥\u3040-\u30ffa-zA-Z0-9])|剧场版|劇場版|电影版|電影版"""
    )
    private val parentCollectionSuffix = Regex("""(?:合集|系列|全集|全季|大合集)$""")
    private val specialPrefixSep = Regex("""^[\s:：\-_·/\\(（\[【]""")
    private val specialSeasonLetterSep = Regex("""^[A-Za-z][\s:：\-_·/\\(（\[【]""")
    private val hanzi = Regex("""[一-龥]""")
    private val kana = Regex("""[\u3040-\u30ff]""")
    private val latin = Regex("""[a-zA-Z]""")
    private val separators = Regex("""[\s._\-\[\]()【】《》]+""")

    private class Clues(
        val title: String,
        val year: String?,
        val season: Int?,
        val episode: Int?,
        val extra: Boolean,
        val specialCut: Boolean = false
    )

    private fun clues(stem: String, directory: Boolean = false): Clues {
        var name = Normalizer.normalize(stem, Normalizer.Form.NFKC)
        val hasSpecialCut = !directory && specialCut.containsMatchIn(name)
        val hasExplicitEpisode = !directory && episode.containsMatchIn(name)
        val extra = !directory && (
            SourceResolver.extra.containsMatchIn(name) ||
                (hasSpecialCut && hasExplicitEpisode)
            )
        val date = year.find(name)?.value
        val seasonToken = season.find(name)
        val seasonNumber = seasonToken?.let {
            it.groupValues[2].toIntOrNull() ?: TmdbNameParser.parseLibraryTitle(it.value).explicitSeasonNumber
        }
        name = name.replace(year, " ").replace(season, " ")
        if (!directory) {
            val withoutGroup = name.replace(releaseGroupBracket, " ")
            if (withoutGroup.replace(separators, "").isNotEmpty()) {
                name = withoutGroup
            }
        }
        var epIndex: Int? = null
        if (!directory) {
            val explicit = episode.find(name)
            if (explicit != null) {
                epIndex = explicit.groupValues.drop(1).firstNotNullOfOrNull { it.toIntOrNull() }
                name = name.substring(0, explicit.range.first)
            } else {
                val bracket = bracketEpisode.findAll(name).firstOrNull { match ->
                    val num = match.groupValues[1].toIntOrNull()
                    num != null && num !in 1900..2099
                }
                if (bracket != null) {
                    epIndex = bracket.groupValues[1].toIntOrNull()
                    name = name.substring(0, bracket.range.first)
                } else {
                    val dashed = dashEpisode.findAll(name).firstOrNull { match ->
                        val num = match.groupValues[1].toIntOrNull()
                        num != null && num !in 1900..2099
                    }
                    if (dashed != null) {
                        epIndex = dashed.groupValues[1].toIntOrNull()
                        name = name.substring(0, dashed.range.first)
                    }
                }
            }
        }
        if (extra) {
            val withoutBracketExtra = name.replace(bracketExtra, " ")
            if (withoutBracketExtra.replace(EpisodeParser.technical, " ").replace(technical, " ")
                    .replace(separators, "").isNotEmpty()
            ) {
                name = withoutBracketExtra
            }
        }
        name = name.replace(EpisodeParser.technical, " ").replace(technical, " ")
        if (extra) name = name.replace("预告片", "预告").replace(SourceResolver.extra, " ")
        name = name.replace(SourceResolver.feature, " ").replace(separators, " ").trim()
        val numeric = number.matches(name)
        val index = epIndex ?: if (numeric && !directory) name.toIntOrNull() else null
        val title = name.takeUnless { numeric || directory && container.matches(it) }.orEmpty()
        return Clues(title, date, seasonNumber, index, extra, hasSpecialCut)
    }

    internal fun isSeasonDirectory(name: String) = season.matches(name.trim())

    private fun inferParentShowForSpecialSubdir(
        folderName: String,
        localDir: Clues,
        ancestorNames: List<String>,
        modeHint: String
    ): String? {
        if (modeHint == MediaType.MOVIE) return null
        if (localDir.season != null || localDir.title.isBlank()) return null
        val normalizedFolder = Normalizer.normalize(folderName, Normalizer.Form.NFKC)
        if (theatricalOrMovieDir.containsMatchIn(normalizedFolder)) return null
        if (!specialSubdirMarker.containsMatchIn(normalizedFolder)) return null
        val directParent = ancestorNames.lastOrNull()?.takeIf { it.isNotBlank() } ?: return null
        val parentClues = clues(directParent, directory = true)
        val parentTitle = parentClues.title
        if (parentTitle.length < 2 || parentCollectionSuffix.containsMatchIn(parentTitle)) return null
        return parentTitle.takeIf { matchesParentShowPrefix(localDir.title, it) }
    }

    private fun matchesParentShowPrefix(childTitle: String, parentTitle: String): Boolean {
        if (childTitle.length <= parentTitle.length) return false
        if (!childTitle.startsWith(parentTitle, ignoreCase = true)) return false
        val rest = childTitle.substring(parentTitle.length)
        if (rest.isEmpty()) return false
        return specialPrefixSep.containsMatchIn(rest) ||
            specialSeasonLetterSep.containsMatchIn(rest) ||
            specialSubdirMarker.find(rest)?.range?.first == 0
    }

    internal fun episodeGroupKeyFor(rawName: String): String {
        val stem = rawName.substringBeforeLast('.')
        return clues(stem).episode?.let { "ep:$it" }.orEmpty()
    }

    private class Video(val file: MediaFileEntity, val clues: Clues) {
        val fid get() = file.fileFid
        val groupKey get() = clues.episode?.let { "ep:$it" }.orEmpty()
    }

    private data class Key(
        val title: String, val year: String?, val season: Int?, val episodic: Boolean, val standalone: String?
    )

    private class Group(
        val key: Key,
        val title: String,
        val main: List<Video>,
        val displayTitle: String = title,
        val extraRecognitionAlias: String? = null
    ) {
        val extras = mutableListOf<Video>()
        val files get() = main + extras
        val consensusYear: String? = key.year ?: main.firstNotNullOfOrNull { it.clues.year }
        val recognitionName = if (displayTitle.isBlank()) "" else buildString {
            append(displayTitle)
            extraRecognitionAlias?.takeIf { it.isNotBlank() && !it.equals(displayTitle, true) }?.let {
                append(' ')
                append(it)
            }
            consensusYear?.let { append(" ($it)") }
            key.season?.let { append(" 第${it}季") }
        }
        val cardTitle = if (displayTitle.isBlank()) "" else buildString {
            append(displayTitle)
            consensusYear?.let { if (extraRecognitionAlias == null) append(" ($it)") }
            key.season?.let { append(" 第${it}季") }
        }
    }

    private val LibraryItemEntity.locked get() = groupingLocked || userPinnedMediaType != null

    private fun extractSiblingEpisodes(
        candidates: List<Video>,
        directory: Clues,
        modeHint: String
    ): List<Video> {
        val updated = candidates.toMutableList()
        val dirTitle = directory.title

        // Pass 1: exact "<dirTitle> <num>" or "<dirTitle> <num> <epTitle>" inside a dedicated show folder.
        if (dirTitle.isNotEmpty()) {
            val dirPrefixHits = mutableListOf<Triple<Int, Int, Boolean>>()
            val leadingHits = mutableListOf<Pair<Int, Int>>()
            val dirPrefixRegex = Regex("""(?i)^${Regex.escape(dirTitle)}\s+(\d{1,3})(?:\s+.*)?$""")
            updated.forEachIndexed { idx, video ->
                val clue = video.clues
                if (clue.episode != null) return@forEachIndexed
                val numbered = numberedTitle.matchEntire(clue.title)
                if (numbered != null && numbered.groupValues[1].equals(dirTitle, true)) {
                    updated[idx] = Video(video.file, Clues(dirTitle, clue.year, clue.season, numbered.groupValues[2].toInt(), false))
                    return@forEachIndexed
                }
                val prefixMatch = dirPrefixRegex.matchEntire(clue.title)
                if (prefixMatch != null) {
                    val rawNum = prefixMatch.groupValues[1]
                    val num = rawNum.toIntOrNull()
                    if (num != null) dirPrefixHits.add(Triple(idx, num, rawNum.length >= 2 && rawNum.startsWith('0')))
                    return@forEachIndexed
                }
                val leadingMatch = leadingNumberTitle.matchEntire(clue.title)
                if (leadingMatch != null) {
                    val num = leadingMatch.groupValues[1].toIntOrNull()
                    if (num != null) leadingHits.add(idx to num)
                }
            }
            if (modeHint != MediaType.MOVIE &&
                (dirPrefixHits.map { it.second }.distinct().size >= 2 || dirPrefixHits.any { it.third })
            ) {
                for ((idx, num, _) in dirPrefixHits) {
                    val video = updated[idx]
                    updated[idx] = Video(video.file, Clues(dirTitle, video.clues.year, video.clues.season, num, false))
                }
            }
            if (modeHint != MediaType.MOVIE && leadingHits.map { it.second }.distinct().size >= 2) {
                for ((idx, num) in leadingHits) {
                    val video = updated[idx]
                    updated[idx] = Video(video.file, Clues(dirTitle, video.clues.year, video.clues.season, num, false))
                }
            }
        }

        // Pass 2: generalized sibling template clustering for unknown release groups / suffixes
        // (e.g. "FooGroup ShowName 01 CustomTag" / "FooGroup ShowName 02 CustomTag").
        if (modeHint != MediaType.MOVIE) {
            data class SlotMatch(val videoIndex: Int, val prefix: String, val suffix: String, val rawNum: String, val num: Int)
            val bySignature = linkedMapOf<Pair<String, String>, MutableList<SlotMatch>>()
            updated.forEachIndexed { idx, video ->
                val clue = video.clues
                if (clue.episode != null || clue.title.isBlank()) return@forEachIndexed
                val tokens = clue.title.split(' ').filter { it.isNotEmpty() }
                if (tokens.size < 2) return@forEachIndexed
                for (k in tokens.indices) {
                    val token = tokens[k]
                    if (!number.matches(token)) continue
                    val prefix = tokens.subList(0, k).joinToString(" ")
                    val suffix = tokens.subList(k + 1, tokens.size).joinToString(" ")
                    if (prefix.isBlank()) continue
                    val sig = prefix.lowercase() to suffix.lowercase()
                    bySignature.getOrPut(sig) { mutableListOf() }
                        .add(SlotMatch(idx, prefix, suffix, token, token.toInt()))
                }
            }
            val claimed = hashSetOf<Int>()
            val rankedSignatures = bySignature.values
                .filter { matches ->
                    val distinctVideos = matches.map { it.videoIndex }.distinct().size
                    val distinctNums = matches.map { it.num }.distinct().size
                    if (distinctVideos < 2 || distinctNums < 2) return@filter false
                    val hasZeroPad = matches.any { it.rawNum.length >= 2 && it.rawNum.startsWith('0') }
                    val hasSuffix = matches.first().suffix.isNotEmpty()
                    // Keep movie sequels like "流浪地球 1" / "流浪地球 2" separate in mixed movie folders.
                    hasZeroPad || hasSuffix || distinctVideos >= 3 || dirTitle.isNotEmpty()
                }
                .sortedWith(
                    compareByDescending<List<SlotMatch>> { it.map { m -> m.videoIndex }.distinct().size }
                        .thenByDescending { it.first().prefix.length }
                )
            for (cluster in rankedSignatures) {
                if (cluster.any { it.videoIndex in claimed }) continue
                val samplePrefix = cluster.first().prefix
                val resolvedTitle = if (dirTitle.isNotEmpty() && samplePrefix.contains(dirTitle, ignoreCase = true)) {
                    dirTitle
                } else {
                    samplePrefix
                }
                for (match in cluster) {
                    claimed.add(match.videoIndex)
                    val video = updated[match.videoIndex]
                    updated[match.videoIndex] = Video(
                        video.file,
                        Clues(resolvedTitle, video.clues.year, video.clues.season, match.num, false)
                    )
                }
            }
        }

        return updated
    }

    private fun split(
        videos: List<Video>, directory: Clues, owners: Map<String, LibraryItemEntity>, modeHint: String
    ): List<Group> {
        val (initialExtras, candidates) = videos.partition { it.clues.extra }
        val resolvedCandidates = extractSiblingEpisodes(candidates, directory, modeHint)
        // A director's/extended cut without an episode number sitting alongside regular episodes of the
        // same TV series is a bonus cut (EXTRA), while movie director's cuts remain FEATURE/VERSION.
        val episodicTitles = resolvedCandidates
            .filter { it.clues.episode != null || it.clues.season != null }
            .mapTo(hashSetOf()) { it.clues.title.ifEmpty { directory.title }.lowercase() }
        val (tvCutExtras, features) = resolvedCandidates.partition { video ->
            video.clues.specialCut && video.clues.episode == null &&
                video.clues.title.ifEmpty { directory.title }.lowercase() in episodicTitles
        }
        val extras = initialExtras + tvCutExtras.map { video ->
            val c = video.clues
            Video(video.file, Clues(c.title, c.year, c.season, null, extra = true, specialCut = true))
        }

        // If a show has explicit season 1 on some files and no season tag on others (with no season >= 2),
        // align untagged episodes to season 1 so they do not split into two cards.
        val seasonsByTitle = features.groupBy { it.clues.title.ifEmpty { directory.title }.lowercase() }
            .mapValues { (_, list) -> list.mapNotNull { it.clues.season }.toSet() }

        val grouped = features.groupBy { video ->
            val clue = video.clues
            val title = clue.title.ifEmpty { directory.title }
            val normTitle = title.lowercase()
            val matchesFolder = title.equals(directory.title, true)
            val explicitSeasons = seasonsByTitle[normTitle].orEmpty()
            val rawSeason = clue.season ?: directory.season.takeIf { matchesFolder || clue.episode != null }
            val season = rawSeason ?: if (clue.episode != null && explicitSeasons == setOf(1)) 1 else null
            val episodic = season != null || clue.episode != null && title.isNotBlank()
            // Movies with different years stay distinct (remakes), while episodes of the same show do not split by year.
            val keyYear = if (episodic) null else (clue.year ?: directory.year.takeIf { matchesFolder })
            Key(normTitle, keyYear, season, episodic, video.fid.takeIf { title.isEmpty() })
        }
        val groups = grouped.flatMap { (key, files) ->
            val rawTitle = files.first().clues.title.ifEmpty { directory.title }
            // When a dedicated single-work folder has a Chinese title and the file only has a Latin/romanized
            // title (e.g. "[超时空辉夜姬！]/Chou Kaguya-hime (2026).mkv"), show the Chinese folder title and
            // keep the Latin title as a bilingual recognition alias for TMDB.
            val useChineseFolder = grouped.size == 1 &&
                directory.title.isNotBlank() &&
                hanzi.containsMatchIn(directory.title) &&
                rawTitle.isNotBlank() &&
                !hanzi.containsMatchIn(rawTitle) &&
                !kana.containsMatchIn(rawTitle) &&
                latin.containsMatchIn(rawTitle)
            val display = if (useChineseFolder) directory.title else rawTitle
            val alias = if (useChineseFolder) rawTitle else null
            val locked = files.mapNotNull { owners[it.fid] }.distinctBy { it.workId }.filter { it.locked }
            val conflict = locked.mapNotNull { it.userPinnedMediaType }.distinct().size > 1 ||
                locked.size > 1 && locked.any { it.groupingLocked }
            if (!conflict) listOf(Group(key, rawTitle, files, displayTitle = display, extraRecognitionAlias = alias))
            else files.groupBy { owners[it.fid]?.workId }.values.map {
                Group(key, rawTitle, it, displayTitle = display, extraRecognitionAlias = alias)
            }
        }
        val unassigned = mutableListOf<Group>()
        for (video in extras) {
            val clue = video.clues
            val owner = groups.singleOrNull { group ->
                val key = group.key
                val dedicatedFolder = groups.size == 1 && directory.title.isNotEmpty() &&
                    (directory.title.equals(group.title, true) || directory.title.equals(group.displayTitle, true))
                val yearMatches = clue.year == null || group.consensusYear == clue.year
                val seasonMatches = clue.season == null || key.season == clue.season
                if (dedicatedFolder) {
                    // Inside a dedicated single-work folder (e.g. "魔女之旅/"), extras like NCOP/NCED/PV
                    // uniquely belong to that work even if the BDRip bonus uses a romanized filename.
                    yearMatches && seasonMatches
                } else {
                    val identified = clue.title.isNotEmpty() || clue.year != null
                    val titleMatches = clue.title.isEmpty() ||
                        key.title == clue.title.lowercase() ||
                        group.displayTitle.equals(clue.title, true)
                    identified && titleMatches && yearMatches && seasonMatches
                }
            }
            if (owner != null) owner.extras.add(video)
            else unassigned.add(Group(Key("", null, null, false, video.fid), "", emptyList()).apply {
                this.extras.add(video)
            })
        }
        return groups + unassigned
    }

    private class Claim(val work: LibraryItemEntity, val group: Group, val shared: Int)

    private fun inherit(
        groups: List<Group>, old: Map<String, LibraryItemEntity>, links: Map<String, WorkFileEntity>,
        folder: ScannedFolderEntity
    ): Map<Group, LibraryItemEntity> {
        // Assign each old ID at most once. Natural directory order breaks ties on a split.
        val claims = groups.flatMap { group ->
            val main = group.main.mapTo(hashSetOf()) { it.fid }
            group.files.mapNotNull { links[it.fid] }.groupBy { it.workId }.mapNotNull { (id, matches) ->
                val work = old[id] ?: return@mapNotNull null
                Claim(work, group, matches.count { it.role != WorkFileRole.EXTRA && it.fileFid in main })
            }
        }
        val winners = linkedMapOf<Group, LibraryItemEntity>()
        val used = hashSetOf<String>()
        val ordered = claims.sortedWith(compareByDescending<Claim> { it.work.locked }
            .thenByDescending { it.shared }.thenBy { it.work.workId })
        for (claim in ordered) {
            if (claim.group !in winners && used.add(claim.work.workId)) winners[claim.group] = claim.work
        }

        val linked = links.values.mapTo(hashSetOf()) { it.workId }
        val legacy = old.values.filter {
            it.sourceKey == folder.sourceKey && it.folder && it.legacyFid == folder.folderFid && it.workId !in linked
        }.sortedWith(compareByDescending<LibraryItemEntity> { it.locked }.thenBy { it.workId })
        for (work in legacy) {
            val target = groups.filter { it !in winners && it.main.isNotEmpty() }
                .maxByOrNull { it.main.size } ?: break
            winners[target] = work
        }
        return winners
    }

    fun aggregate(
        folder: ScannedFolderEntity,
        ancestorNames: List<String>,
        files: List<MediaFileEntity>,
        source: MediaSourceEntity,
        existingWorks: List<LibraryItemEntity> = emptyList(),
        existingWorkFiles: List<WorkFileEntity> = emptyList()
    ): FolderAggregation {
        require(folder.scanStatus == FolderScanStatus.COMPLETE && source.accountId == folder.accountId &&
            source.sourceKey == folder.sourceKey)
        val id = source.accountId
        val byFid = files.associateBy {
            require(it.accountId == id && it.sourceKey == source.sourceKey && it.parentFolderFid == folder.folderFid)
            it.fileFid
        }
        val entries = byFid.values.map { Entry(it.fileFid, it.rawName, false, it.sizeBytes, it.updatedAt) }
        val videos = EpisodeParser.orderedEntries(entries).map {
            Video(byFid.getValue(it.fid), clues(it.name.substringBeforeLast('.')))
        }
        val old = existingWorks.filter { it.accountId == id }.associateBy { it.workId }
        val links = existingWorkFiles.filter { it.accountId == id }.associateBy { it.fileFid }
        val local = clues(folder.folderName, directory = true)
        val directory = if (local.season != null && local.title.isEmpty()) {
            val parent = ancestorNames.asReversed().asSequence().map { clues(it, directory = true) }
                .firstOrNull { it.title.isNotEmpty() }
            Clues(parent?.title.orEmpty(), local.year ?: parent?.year, local.season, null, false)
        } else local
        val inferredSpecialParent = inferParentShowForSpecialSubdir(
            folder.folderName, local, ancestorNames, source.modeHint
        )
        val groups = split(
            videos = videos,
            directory = directory,
            owners = links.mapNotNull { (fid, link) -> old[link.workId]?.let { fid to it } }.toMap(),
            modeHint = source.modeHint
        )
        val inherited = inherit(groups, old, links, folder)
        val reserved = old.keys.toMutableSet().apply { addAll(links.values.map { it.workId }) }
        val result = mutableListOf<WorkFileEntity>()
        val works = groups.map { group ->
            val previous = inherited[group]
            val anchor = group.main.firstOrNull() ?: group.extras.first()
            val workId = previous?.workId ?: run {
                val seed = group.files.minOf { it.fid }
                var suffix = 0
                var candidate = "v2:$seed"
                while (!reserved.add(candidate)) candidate = "v2:$seed:${++suffix}"
                candidate
            }
            val pin = previous?.userPinnedMediaType
            val hint = source.modeHint.takeIf(MediaType::isValid)
            val inferredSpecial = inferredSpecialParent != null &&
                group.key.season == null &&
                group.main.isNotEmpty() &&
                (group.key.episodic || group.main.size >= 2) &&
                pin != MediaType.MOVIE &&
                previous?.locked != true &&
                (hint == MediaType.TV || (hint == null && (group.key.episodic || group.main.size >= 2)))
            val recognition = if (inferredSpecial) "$inferredSpecialParent 第0季" else group.recognitionName
            val hash = TmdbNameParser.sourceNameHash(recognition)
            val nameMatched = previous?.takeIf { it.matchesRecognition(recognition, hash) }
            val corrected = nameMatched?.takeIf { it.classificationSource == ClassificationSource.TMDB }
            val type = pin ?: hint ?: corrected?.mediaType ?: if (group.key.episodic || inferredSpecial) MediaType.TV else MediaType.MOVIE
            // Never carry movie TMDB metadata onto a TV work (or vice versa) after mediaType changes.
            val cached = nameMatched?.takeIf { it.mediaType == type }
            val classification = when {
                pin != null -> ClassificationSource.MANUAL
                hint != null -> ClassificationSource.SOURCE_HINT
                corrected != null -> ClassificationSource.TMDB
                else -> ClassificationSource.AUTO_RULE
            }
            val tv = type == MediaType.TV
            val members = group.files
            members.forEachIndexed { index, video ->
                val role = when {
                    video.clues.extra -> WorkFileRole.EXTRA
                    tv -> WorkFileRole.EPISODE
                    group.main.size > 1 -> WorkFileRole.VERSION
                    else -> WorkFileRole.FEATURE
                }
                result.add(WorkFileEntity(id, workId, video.fid, role, index,
                    if (role == WorkFileRole.EPISODE) video.groupKey else ""))
            }
            // A real file is also a recovery anchor for a saved route whose work has since merged.
            val title = group.cardTitle.ifBlank { anchor.file.rawName.substringBeforeLast('.') }
            val explicitSeason = if (tv && inferredSpecial) 0 else group.key.season
            LibraryItemEntity(
                accountId = id, mediaType = type, dirFid = source.rootFid ?: folder.folderFid,
                fid = anchor.fid, title = title, rawName = anchor.file.rawName, folder = false, fileType = 1,
                sizeBytes = members.sumOf { it.file.sizeBytes }, updatedAt = members.maxOf { it.file.updatedAt },
                actualEpisodeCount = if (tv) group.main.distinctBy { it.groupKey.ifEmpty { "file:${it.fid}" } }.size else null,
                syncBatchId = folder.lastScanBatchId, tmdbId = cached?.tmdbId,
                explicitSeasonNumber = explicitSeason,
                seasonNumber = explicitSeason ?: cached?.seasonNumber ?: 1, posterUrl = cached?.posterUrl,
                year = cached?.year ?: group.consensusYear, rating = cached?.rating, overview = cached?.overview,
                tmdbMatched = cached?.tmdbMatched ?: false, tmdbCheckedAt = cached?.tmdbCheckedAt ?: 0,
                sourceNameHash = hash, workId = workId, sourceKey = source.sourceKey, primaryFolderFid = folder.folderFid,
                parentPath = folder.pathText, recognitionName = recognition, genreIds = cached?.genreIds.orEmpty(),
                regionCodes = cached?.regionCodes.orEmpty(), tmdbStatus = cached?.tmdbStatus ?: TmdbMatchStatus.PENDING,
                metaEnrichStatus = cached?.metaEnrichStatus ?: MetaEnrichStatus.PENDING, metaCheckedAt = cached?.metaCheckedAt ?: 0,
                classificationSource = classification, userPinnedMediaType = pin, groupingLocked = previous?.groupingLocked ?: false
            )
        }
        return FolderAggregation(restoreGrouping(works, result, old.values, links.values), result)
    }

    private fun LibraryItemEntity.matchesRecognition(name: String, hash: String) =
        name.isNotEmpty() && (recognitionName == name && sourceNameHash == hash ||
            recognitionName.isEmpty() && workId.startsWith("v1:") &&
            TmdbNameParser.parseLibraryTitle(rawName).title == name &&
            sourceNameHash == TmdbNameParser.sourceNameHash(rawName))

    // A stable ID can win a split or merge. Only a one-to-one edge carries user choices.
    internal fun restoreGrouping(
        works: List<LibraryItemEntity>, links: List<WorkFileEntity>,
        previous: Collection<LibraryItemEntity>, previousLinks: Collection<WorkFileEntity>
    ): List<LibraryItemEntity> {
        val old = previous.associateBy { it.workId }
        val owners = previousLinks.associate { it.fileFid to it.workId }
        val edges = links.mapNotNull { link -> owners[link.fileFid]?.let { it to link.workId } }.toSet()
        val outgoing = edges.groupingBy { it.first }.eachCount()
        val incoming = edges.groupingBy { it.second }.eachCount()
        val legacyCount = previous.count { it.folder && it.legacyFid != null }
        val mainCount = links.filter { it.role != WorkFileRole.EXTRA }.distinctBy { it.workId }.size
        return works.map { work ->
            val key = work.workId
            val sameType = old[key]?.takeIf { it.mediaType == work.mediaType }
            val cached = sameType?.takeIf { it.matchesRecognition(work.recognitionName, work.sourceNameHash) }
            val manual = sameType?.takeIf {
                (key to key) in edges && outgoing[key] == 1 && incoming[key] == 1 ||
                    it.folder && legacyCount == 1 && mainCount == 1 && key !in incoming
            }
            val movie = manual?.takeIf { it.mediaType == MediaType.MOVIE }
            work.copy(
                seriesTitle = cached?.seriesTitle, seriesPosterUrl = cached?.seriesPosterUrl,
                tmdbCollectionId = cached?.tmdbCollectionId,
                collectionLookupStatus = cached?.collectionLookupStatus ?: CollectionLookupStatus.PENDING,
                groupHidden = manual?.mediaType == MediaType.TV && manual.groupHidden,
                collectionOverride = movie?.collectionOverride ?: CollectionOverrideMode.INHERIT,
                customCollectionId = movie?.customCollectionId
            )
        }
    }
}
