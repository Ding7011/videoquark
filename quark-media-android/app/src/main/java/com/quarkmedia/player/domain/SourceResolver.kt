package com.quarkmedia.player.domain

sealed interface DirectoryLookup {
    class Found(val folder: Entry) : DirectoryLookup
    class NotFound(val loadedFolders: List<Entry>, val seenRawFids: Set<String>) : DirectoryLookup
    class Interrupted(
        val issue: Issue,
        val loadedFolders: List<Entry>,
        val resumePage: Int,
        val seenRawFids: Set<String>
    ) : DirectoryLookup
}

class FolderListing(
    val entries: List<Entry>,
    val subfolders: List<Entry>,
    val interrupted: CloudError?,
    val resumePage: Int,
    val seenRawFids: Set<String>
) {
    val hasDeepSubfolders: Boolean get() = subfolders.isNotEmpty()
}

sealed interface ResolvedSource {
    class SingleFile(val entry: Entry) : ResolvedSource
    class Series(val plan: EpisodePlan, val hasDeepSubfolders: Boolean) : ResolvedSource
    class MovieFolder(
        val features: List<Entry>,
        val extras: List<Entry>,
        val explicitFeatures: List<Entry>,
        val recommended: Entry?,
        val lastFileMissing: Boolean,
        val ambiguous: Boolean,
        val hasDeepSubfolders: Boolean
    ) : ResolvedSource
}

object SourceResolver {
    internal val extra = Regex(
        """预告|trailer|teaser|preview|花絮|幕后|特辑|making|featurette|extra|bonus|sample|样片|clip|删减|彩蛋|""" +
            """(?:新春|新年|元旦|春节|圣诞|夏日|剧场)?(?:特别篇|特別篇)|总集篇|總集篇|番外篇?|特典|访谈|訪談|座谈会|座談會|""" +
            """未放送|未播出|特别映像|特别影像|特別映像|特別影像|""" +
            """(?<![a-z0-9])(?:pv\d*|cm\d*|ncop\d*|nced\d*|ncep\d*|menu\d*|creditless|sp\d+|tokuten\d*)(?![a-z0-9])|""" +
            """[\[\(【（]\s*(?:op|ed|sp|special|ova|oad|tokuten)\s*\d*(?:\.\d+)?\s*[\]\)】）]""",
        RegexOption.IGNORE_CASE
    )
    internal val feature = Regex("正片|feature|完整版|主片", RegexOption.IGNORE_CASE)

    suspend fun findDirectory(
        drive: Drive,
        targetName: String,
        rootFid: String = "0",
        startPage: Int = 1,
        initialFolders: List<Entry> = emptyList(),
        initialSeenRawFids: Set<String> = emptySet(),
        maxPages: Int = 200
    ): DirectoryLookup {
        val listing = readPages(drive, rootFid, maxPages, targetName, startPage, initialFolders, initialSeenRawFids)
        val folders = listing.subfolders
        val match = folders.firstOrNull { it.name == targetName }
        return when {
            match != null -> DirectoryLookup.Found(match)
            listing.interrupted != null -> DirectoryLookup.Interrupted(
                listing.interrupted.issue, folders, listing.resumePage, listing.seenRawFids
            )
            else -> DirectoryLookup.NotFound(folders, listing.seenRawFids)
        }
    }

    suspend fun listDirectoryEntries(
        drive: Drive,
        folderFid: String,
        maxPages: Int = 200
    ): FolderListing = readPages(drive, folderFid, maxPages)

    private suspend fun readPages(
        drive: Drive,
        folderFid: String,
        maxPages: Int,
        targetName: String? = null,
        startPage: Int = 1,
        initialFolders: List<Entry> = emptyList(),
        initialSeenRawFids: Set<String> = emptySet()
    ): FolderListing {
        var page = startPage
        var acc = initialFolders
        var seenRawFids = initialSeenRawFids + initialFolders.map { it.fid }
        fun listing(error: CloudError? = null) = FolderListing(
            acc.filter(Entry::isCandidateVideo), acc.filter { it.folder }, error, page, seenRawFids
        )
        fun found() = targetName != null && acc.any { it.folder && it.name == targetName }

        if (found()) return listing()
        repeat(maxPages) {
            val merged = try {
                val loaded = drive.list(folderFid, page)
                mergePages(acc, seenRawFids, loaded)
            } catch (error: CloudError) {
                return listing(error)
            }
            acc = merged.items
            seenRawFids = merged.seenRawFids
            page++
            if (!merged.more || found()) return listing()
        }
        // An exhausted page budget is resumable and cannot establish absence.
        return listing(CloudError(Issue.REPEAT))
    }

    fun resolveSeries(
        entries: List<Entry>,
        subfolders: List<Entry> = emptyList()
    ) = ResolvedSource.Series(EpisodeParser.parse(entries), subfolders.isNotEmpty())

    fun resolveMovie(
        target: Entry,
        children: List<Entry> = emptyList(),
        lastPlayedFileFid: String? = null
    ): ResolvedSource {
        if (!target.folder) return ResolvedSource.SingleFile(target)

        val (extras, versions) = children.filter(Entry::isCandidateVideo).partition { extra.containsMatchIn(it.name) }
        return movieFolder(versions, extras, lastPlayedFileFid, children.any { it.folder })
    }

    fun movieFolder(
        versions: List<Entry>, extras: List<Entry>, lastPlayedFileFid: String?, hasSubfolders: Boolean = false
    ): ResolvedSource.MovieFolder {
        val features = versions.sortedByDescending { it.bytes }
        val explicit = features.filter { feature.containsMatchIn(it.name) }
        val previous = lastPlayedFileFid?.let { fid ->
            features.firstOrNull { it.fid == fid } ?: extras.firstOrNull { it.fid == fid }
        }
        val missing = lastPlayedFileFid != null && previous == null
        val choice = previous ?: explicit.singleOrNull() ?: features.singleOrNull() ?: largestFeature(features)
        return ResolvedSource.MovieFolder(
            features, extras, explicit,
            recommended = if (missing) null else choice,
            lastFileMissing = missing,
            ambiguous = features.size > 1 && choice == null,
            hasDeepSubfolders = hasSubfolders
        )
    }

    private fun largestFeature(sorted: List<Entry>): Entry? {
        if (sorted.size < 2 || sorted.any { it.bytes <= 0 }) return null
        val largest = sorted.first()
        val second = sorted[1].bytes
        // Compare against 1.5x exactly, including odd sizes and values near Long.MAX_VALUE.
        return largest.takeIf { it.bytes - second >= second - second / 2 }
    }
}
