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
            """movies?|tv|series|downloads?|videos?"""
    )
    private val season = Regex(
        """(?i)第\s*([零一二三四五六七八九十两\d]+)\s*[季期]|(?<![a-z0-9])s(?:eason)?[ ._-]*(\d{1,3})(?!\d)"""
    )
    private val episode = Regex("""(?i)(?<![a-z])ep?[ ._-]*(\d{1,5})(?!\d)|第\s*(\d+)\s*[集话話]""")
    private val year = Regex("""(?<![a-zA-Z0-9])(?:19|20)\d{2}(?![a-zA-Z0-9])""")
    private val number = Regex("""\d{1,3}""")
    private val numberedTitle = Regex("""^(.+?)\s+(0\d{1,2}|\d{1,3})$""")
    private val technical = Regex(
        """(?i)(?<![a-z0-9])(?:2k|1440p|remux|bdrip|aac|atmos|truehd|dovi|dv|[a-f0-9]{8})(?![a-z0-9])|""" +
            """国语|粤语|中字|双语字幕|高清|超清|蓝光|未删减版?"""
    )
    private val separators = Regex("""[\s._\-\[\]()【】《》]+""")

    private class Clues(val title: String, val year: String?, val season: Int?, val episode: Int?, val extra: Boolean)

    private fun clues(stem: String, directory: Boolean = false): Clues {
        var name = Normalizer.normalize(stem, Normalizer.Form.NFKC)
            .replace(EpisodeParser.technical, " ").replace(technical, " ")
        val extra = !directory && SourceResolver.extra.containsMatchIn(name)
        val date = year.find(name)?.value
        val seasonToken = season.find(name)
        val seasonNumber = seasonToken?.let {
            it.groupValues[2].toIntOrNull() ?: TmdbNameParser.parseLibraryTitle(it.value).seasonNumber
        }
        name = name.replace(year, " ").replace(season, " ")
        val ep = if (directory) null else episode.find(name)
        if (ep != null) name = name.substring(0, ep.range.first)
        if (extra) name = name.replace("预告片", "预告").replace(SourceResolver.extra, " ")
        name = name.replace(SourceResolver.feature, " ").replace(separators, " ").trim()
        val numeric = number.matches(name)
        val index = ep?.groupValues?.drop(1)?.firstNotNullOfOrNull { it.toIntOrNull() }
            ?: if (numeric && !directory) name.toIntOrNull() else null
        val title = name.takeUnless { numeric || directory && container.matches(it) }.orEmpty()
        return Clues(title, date, seasonNumber, index, extra)
    }

    internal fun isSeasonDirectory(name: String) = season.matches(name.trim())

    private class Video(val file: MediaFileEntity, val clues: Clues) {
        val fid get() = file.fileFid
        val groupKey get() = clues.episode?.let { "ep:$it" }.orEmpty()
    }

    private data class Key(
        val title: String, val year: String?, val season: Int?, val episodic: Boolean, val standalone: String?
    )

    private class Group(val key: Key, val title: String, val main: List<Video>) {
        val extras = mutableListOf<Video>()
        val files get() = main + extras
        val recognitionName = if (title.isBlank()) "" else buildString {
            append(title)
            key.year?.let { append(" ($it)") }
            key.season?.let { append(" 第${it}季") }
        }
    }

    private val LibraryItemEntity.locked get() = groupingLocked || userPinnedMediaType != null

    private fun split(
        videos: List<Video>, directory: Clues, owners: Map<String, LibraryItemEntity>
    ): List<Group> {
        val (extras, candidates) = videos.partition { it.clues.extra }
        // "剧名.01" in a matching folder is an episode. A sequel number in a mixed folder is part of the title.
        val features = candidates.map { video ->
            val clue = video.clues
            val numbered = numberedTitle.matchEntire(clue.title)
            if (clue.episode == null && numbered != null && numbered.groupValues[1].equals(directory.title, true)) {
                Video(video.file, Clues(directory.title, clue.year, clue.season, numbered.groupValues[2].toInt(), false))
            } else video
        }
        val grouped = features.groupBy { video ->
            val clue = video.clues
            val title = clue.title.ifEmpty { directory.title }
            val matchesFolder = title.equals(directory.title, true)
            val season = clue.season ?: directory.season.takeIf { matchesFolder || clue.episode != null }
            Key(title.lowercase(), clue.year ?: directory.year.takeIf { matchesFolder }, season,
                season != null || clue.episode != null && title.isNotBlank(), video.fid.takeIf { title.isEmpty() })
        }
        val groups = grouped.flatMap { (key, files) ->
            val title = files.first().clues.title.ifEmpty { directory.title }
            val locked = files.mapNotNull { owners[it.fid] }.distinctBy { it.workId }.filter { it.locked }
            val conflict = locked.mapNotNull { it.userPinnedMediaType }.distinct().size > 1 ||
                locked.size > 1 && locked.any { it.groupingLocked }
            if (!conflict) listOf(Group(key, title, files))
            else files.groupBy { owners[it.fid]?.workId }.values.map { Group(key, title, it) }
        }
        val unassigned = mutableListOf<Group>()
        for (video in extras) {
            val clue = video.clues
            val owner = groups.singleOrNull { group ->
                val key = group.key
                val identified = clue.title.isNotEmpty() || clue.year != null ||
                    (groups.size == 1 && directory.title.isNotEmpty() && directory.title.equals(group.title, true))
                identified && (clue.title.isEmpty() || key.title == clue.title.lowercase()) &&
                    (clue.year == null || key.year == clue.year) && (clue.season == null || key.season == clue.season)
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
        val groups = split(videos, directory, links.mapNotNull { (fid, link) ->
            old[link.workId]?.let { fid to it }
        }.toMap())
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
            val recognition = group.recognitionName
            val hash = TmdbNameParser.sourceNameHash(recognition)
            val cached = previous?.takeIf {
                recognition.isNotEmpty() && (it.recognitionName == recognition && it.sourceNameHash == hash ||
                    it.recognitionName.isEmpty() && it.workId.startsWith("v1:") &&
                    TmdbNameParser.parseLibraryTitle(it.rawName).title == recognition &&
                    it.sourceNameHash == TmdbNameParser.sourceNameHash(it.rawName))
            }
            val pin = previous?.userPinnedMediaType
            val hint = source.modeHint.takeIf(MediaType::isValid)
            val corrected = cached?.takeIf { it.classificationSource == ClassificationSource.TMDB }
            val type = pin ?: hint ?: corrected?.mediaType ?: if (group.key.episodic) MediaType.TV else MediaType.MOVIE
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
            val title = recognition.ifBlank { anchor.file.rawName.substringBeforeLast('.') }
            LibraryItemEntity(
                accountId = id, mediaType = type, dirFid = source.rootFid ?: folder.folderFid,
                fid = anchor.fid, title = title, rawName = anchor.file.rawName, folder = false, fileType = 1,
                sizeBytes = members.sumOf { it.file.sizeBytes }, updatedAt = members.maxOf { it.file.updatedAt },
                actualEpisodeCount = if (tv) group.main.distinctBy { it.groupKey.ifEmpty { "file:${it.fid}" } }.size else null,
                syncBatchId = folder.lastScanBatchId, tmdbId = cached?.tmdbId,
                seasonNumber = group.key.season ?: cached?.seasonNumber ?: 1, posterUrl = cached?.posterUrl,
                year = cached?.year ?: group.key.year, rating = cached?.rating, overview = cached?.overview,
                tmdbMatched = cached?.tmdbMatched ?: false, tmdbCheckedAt = cached?.tmdbCheckedAt ?: 0,
                sourceNameHash = hash, workId = workId, sourceKey = source.sourceKey, primaryFolderFid = folder.folderFid,
                parentPath = folder.pathText, recognitionName = recognition, genreIds = cached?.genreIds.orEmpty(),
                regionCodes = cached?.regionCodes.orEmpty(), tmdbStatus = cached?.tmdbStatus ?: TmdbMatchStatus.PENDING,
                metaEnrichStatus = cached?.metaEnrichStatus ?: MetaEnrichStatus.PENDING, metaCheckedAt = cached?.metaCheckedAt ?: 0,
                classificationSource = classification, userPinnedMediaType = pin, groupingLocked = previous?.groupingLocked ?: false
            )
        }
        return FolderAggregation(works, result)
    }
}
