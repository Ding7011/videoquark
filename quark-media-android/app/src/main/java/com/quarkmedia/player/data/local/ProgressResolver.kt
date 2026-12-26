package com.quarkmedia.player.data.local

data class ResolvedResume(val work: LibraryItemEntity, val record: WatchProgressEntity) {
    override fun toString() = "ResolvedResume"
}

/** An account snapshot. Keep links to hidden works so they cannot fall back to a legacy folder. */
class ProgressResolver(
    private val accountId: String,
    works: List<LibraryItemEntity>,
    workFiles: List<WorkFileEntity>,
    sources: List<MediaSourceEntity>,
    excludedFolders: List<ExcludedFolderEntity> = emptyList(),
    scannedFolders: List<ScannedFolderEntity> = emptyList(),
    mediaFiles: List<MediaFileEntity> = emptyList()
) {
    private val enabled = sources.filter { it.accountId == accountId && it.enabled }.associateBy { it.sourceKey }
    private val excluded = buildSet {
        excludedFolders.filter { it.accountId == accountId }.mapTo(this) { it.folderFid }
        scannedFolders.filter { it.accountId == accountId && it.scanStatus == FolderScanStatus.DETACHED }
            .mapTo(this) { it.folderFid }
    }
    private val parents = scannedFolders.filter { it.accountId == accountId }
        .associate { (it.sourceKey to it.folderFid) to it.parentFid }
    private val files = mediaFiles.filter { it.accountId == accountId }.associateBy { it.fileFid }
    private val owners = workFiles.filter { it.accountId == accountId }.associate { it.fileFid to it.workId }
    private val visible = works.filter { it.accountId == accountId && isVisible(it) }.associateBy { it.workId }
    private val legacy = run {
        val linked = owners.values.toHashSet()
        visible.values.filter { it.folder && it.legacyFid != null && it.workId !in linked }
            .groupBy { it.legacyFid }
    }

    private fun isExcluded(sourceKey: String, folderFid: String?): Boolean {
        if (excluded.isEmpty()) return false
        var folder = folderFid
        val visited = hashSetOf<String>()
        while (folder != null && visited.add(folder)) {
            if (folder in excluded) return true
            folder = parents[sourceKey to folder]
        }
        return false
    }

    private fun isVisible(work: LibraryItemEntity): Boolean {
        val source = enabled[work.sourceKey] ?: return false
        return !isExcluded(work.sourceKey, source.rootFid) &&
            !isExcluded(work.sourceKey, work.dirFid) &&
            !isExcluded(work.sourceKey, work.primaryFolderFid) &&
            !(work.folder && isExcluded(work.sourceKey, work.legacyFid ?: work.fid))
    }

    private fun owner(record: WatchProgressEntity): LibraryItemEntity? {
        val file = files[record.fileFid]
        if (file != null && isExcluded(file.sourceKey, file.parentFolderFid)) return null
        val workId = owners[record.fileFid]
        if (workId != null) return visible[workId]
        return legacy[record.containerFid]?.minWithOrNull(
            compareByDescending<LibraryItemEntity> { it.mediaType == record.mediaType }.thenBy { it.workId }
        )
    }

    private fun matchesOwner(record: WatchProgressEntity): Boolean {
        val work = owner(record) ?: return false
        return record.mediaType == work.mediaType && record.containerFid == work.fid
    }

    private val newest = compareByDescending<WatchProgressEntity> { it.lastWatchedAt }
        .thenByDescending { matchesOwner(it) }
        .thenByDescending { it.completed }
        .thenBy { it.mediaType }
        .thenBy { it.containerFid }

    private fun mappedLatest(records: List<WatchProgressEntity>): Sequence<ResolvedResume> {
        val latest = mutableMapOf<String, WatchProgressEntity>()
        for (record in records) {
            if (record.accountId != accountId) continue
            val previous = latest[record.fileFid]
            if (previous == null || newest.compare(record, previous) < 0) latest[record.fileFid] = record
        }
        return latest.values.asSequence().mapNotNull { record ->
            owner(record)?.let { ResolvedResume(it, record) }
        }
    }

    fun resolveHomeResume(records: List<WatchProgressEntity>, targetMediaType: String): ResolvedResume? =
        mappedLatest(records)
            .filter { it.work.mediaType == targetMediaType && !it.record.completed && it.record.positionMs > 0 }
            .minWithOrNull(recentFirst)

    fun resolveWorkResume(records: List<WatchProgressEntity>, workId: String): WatchProgressEntity? =
        mappedLatest(records).filter { it.work.workId == workId }.minWithOrNull(recentFirst)?.record

    /** Batch-resolve the latest progress record per workId in a single pass over account records. */
    fun resolveLatestByWorkIds(
        records: List<WatchProgressEntity>,
        workIds: Set<String>
    ): Map<String, WatchProgressEntity> {
        if (workIds.isEmpty()) return emptyMap()
        val best = mutableMapOf<String, ResolvedResume>()
        for (item in mappedLatest(records)) {
            val id = item.work.workId
            if (id !in workIds) continue
            val prev = best[id]
            if (prev == null || recentFirst.compare(item, prev) < 0) best[id] = item
        }
        return best.mapValues { it.value.record }
    }

    /** Batch-resolve the latest progress per fileFid belonging to a given workId. */
    fun resolveFileProgressMap(
        records: List<WatchProgressEntity>,
        workId: String
    ): Map<String, WatchProgressEntity> {
        val result = mutableMapOf<String, WatchProgressEntity>()
        for (item in mappedLatest(records)) {
            if (item.work.workId == workId) {
                result[item.record.fileFid] = item.record
            }
        }
        return result
    }

    /**
     * Returns workIds that have at least one completed main feature file.
     * Watching an EXTRA never counts as completing a movie.
     */
    fun resolveCompletedMainWorkIds(
        records: List<WatchProgressEntity>,
        workFiles: List<WorkFileEntity>,
        workIds: Set<String>
    ): Set<String> {
        if (workIds.isEmpty()) return emptySet()
        val extraFidsByWork = workFiles
            .filter { it.accountId == accountId && it.workId in workIds && it.role == WorkFileRole.EXTRA }
            .groupBy({ it.workId }, { it.fileFid })
            .mapValues { it.value.toHashSet() }
        val completed = hashSetOf<String>()
        for (item in mappedLatest(records)) {
            val workId = item.work.workId
            if (workId !in workIds || !item.record.completed) continue
            val extras = extraFidsByWork[workId]
            if (extras != null && item.record.fileFid in extras) continue
            completed.add(workId)
        }
        return completed
    }

    companion object {
        private val recentFirst = compareByDescending<ResolvedResume> { it.record.lastWatchedAt }
            .thenBy { it.record.fileFid }

        fun shouldAcceptProgressWrite(existingLatest: WatchProgressEntity?, incomingLastWatchedAt: Long): Boolean =
            existingLatest == null || incomingLastWatchedAt >= existingLatest.lastWatchedAt
    }
}
