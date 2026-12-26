package com.quarkmedia.player.domain

import com.quarkmedia.player.data.local.MediaSourceEntity
import com.quarkmedia.player.data.local.ScannedFolderEntity

sealed interface SourceConflict {
    val existing: MediaSourceEntity
    val message: String

    data class Duplicate(override val existing: MediaSourceEntity) : SourceConflict {
        override val message: String
            get() = "该目录已添加为媒体源「${existing.displayName}」"
    }

    data class ChildOfExisting(override val existing: MediaSourceEntity) : SourceConflict {
        override val message: String
            get() = "该目录已包含在媒体源「${existing.displayName}」中，请勿父子重叠添加"
    }

    data class ParentOfExisting(override val existing: MediaSourceEntity) : SourceConflict {
        override val message: String
            get() = "该目录包含已有媒体源「${existing.displayName}」，请先移除子目录来源或选择其他目录"
    }
}

sealed interface AddSourceResult {
    data class Added(val source: MediaSourceEntity) : AddSourceResult
    data class Conflict(val conflict: SourceConflict) : AddSourceResult
    data object Rejected : AddSourceResult
}

object MediaSourceValidator {
    fun normalizePath(path: String): String {
        val cleaned = path.replace('\\', '/').trim().trim('/')
        return if (cleaned.isEmpty()) "/" else "/$cleaned"
    }

    fun findConflict(
        candidateFid: String,
        candidatePath: String,
        candidateAncestorFids: Collection<String>,
        existingSources: Collection<MediaSourceEntity>,
        scannedFolders: Collection<ScannedFolderEntity> = emptyList()
    ): SourceConflict? {
        if (candidateFid.isBlank()) return null
        val ancestorSet = candidateAncestorFids.filter { it.isNotBlank() }.toHashSet()
        val candidateNorm = normalizePath(candidatePath)
        val folderParents = scannedFolders.groupBy { it.folderFid }

        for (existing in existingSources) {
            val existingRoot = existing.rootFid?.takeIf { it.isNotBlank() }
            if (existingRoot == candidateFid) {
                return SourceConflict.Duplicate(existing)
            }
            if (candidateFid == "0" && existingRoot != null) {
                return SourceConflict.ParentOfExisting(existing)
            }
            if (existingRoot == "0") {
                return SourceConflict.ChildOfExisting(existing)
            }
            if (existingRoot != null && existingRoot in ancestorSet) {
                return SourceConflict.ChildOfExisting(existing)
            }
            if (existingRoot != null && isAncestorInScannedFolders(candidateFid, existingRoot, folderParents)) {
                return SourceConflict.ParentOfExisting(existing)
            }

            val existingRawPath = existing.pathText.ifBlank { existing.targetName }
            if (existingRawPath.isNotBlank() && candidatePath.isNotBlank()) {
                val existingNorm = normalizePath(existingRawPath)
                when {
                    candidateNorm == existingNorm -> return SourceConflict.Duplicate(existing)
                    existingNorm == "/" || candidateNorm.startsWith("$existingNorm/") ->
                        return SourceConflict.ChildOfExisting(existing)
                    candidateNorm == "/" || existingNorm.startsWith("$candidateNorm/") ->
                        return SourceConflict.ParentOfExisting(existing)
                }
            }
        }
        return null
    }

    private fun isAncestorInScannedFolders(
        candidateFid: String,
        descendantFid: String,
        byFolderFid: Map<String, List<ScannedFolderEntity>>
    ): Boolean {
        val queue = ArrayDeque<String>()
        val visited = hashSetOf(descendantFid)
        queue.add(descendantFid)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            for (folder in byFolderFid[current].orEmpty()) {
                val parent = folder.parentFid
                if (parent.isBlank()) continue
                if (parent == candidateFid) return true
                if (visited.add(parent)) queue.add(parent)
            }
        }
        return false
    }
}
