package com.quarkmedia.player

import com.quarkmedia.player.data.local.MediaSourceEntity
import com.quarkmedia.player.data.local.ScannedFolderEntity
import com.quarkmedia.player.domain.MediaSourceValidator
import com.quarkmedia.player.domain.SourceConflict
import org.junit.Assert.*
import org.junit.Test

class MediaSourceValidatorTest {
    private fun source(fid: String?, name: String, path: String = "/$name") = MediaSourceEntity(
        accountId = "acc",
        sourceKey = if (fid == null) "pending:$name" else "fid:$fid",
        rootFid = fid,
        targetName = name,
        displayName = name,
        pathText = path
    )

    @Test fun rejectsExactDuplicateRootFidAndSameNormalizedPath() {
        val existing = listOf(source("f1", "电影", "/影视/电影"))
        assertTrue(MediaSourceValidator.findConflict("f1", "/影视/电影", listOf("0", "f0"), existing) is SourceConflict.Duplicate)
        assertTrue(MediaSourceValidator.findConflict("f2", "/影视/电影/", listOf("0", "f0"), existing) is SourceConflict.Duplicate)
    }

    @Test fun rejectsChildAndParentOverlapsByAncestorsPathsAndScannedFolders() {
        val existing = listOf(source("f_media", "影视", "/影视"))
        // Direct child by ancestor FID
        val childByFid = MediaSourceValidator.findConflict("f_scifi", "/其他名字", listOf("0", "f_media"), existing)
        assertTrue(childByFid is SourceConflict.ChildOfExisting)
        assertTrue(childByFid!!.message.contains("影视"))

        // Child by path even when ancestors are absent
        val childByPath = MediaSourceValidator.findConflict("f_sub", "/影视/科幻", emptyList(), existing)
        assertTrue(childByPath is SourceConflict.ChildOfExisting)

        // Parent by path
        val nestedExisting = listOf(source("f_tv", "剧集", "/影视/剧集"))
        val parentByPath = MediaSourceValidator.findConflict("f_media", "/影视", listOf("0"), nestedExisting)
        assertTrue(parentByPath is SourceConflict.ParentOfExisting)

        // Parent detected via scanned_folders even when paths were renamed
        val scanned = listOf(
            ScannedFolderEntity("acc", "fid:f_tv", "f_tv", "f_media", "剧集", "/旧/剧集")
        )
        val parentByScanned = MediaSourceValidator.findConflict("f_media", "/新影视", listOf("0"), nestedExisting, scanned)
        assertTrue(parentByScanned is SourceConflict.ParentOfExisting)
    }

    @Test fun rejectsRootZeroOverlapsInBothDirections() {
        val child = listOf(source("f1", "电影", "/电影"))
        assertTrue(MediaSourceValidator.findConflict("0", "/", emptyList(), child) is SourceConflict.ParentOfExisting)

        val root = listOf(source("0", "全部文件", "/"))
        assertTrue(MediaSourceValidator.findConflict("f1", "/电影", listOf("0"), root) is SourceConflict.ChildOfExisting)
    }

    @Test fun allowsSiblingFoldersIncludingSimilarNamePrefixes() {
        val existing = listOf(
            source("f1", "电影", "/电影"),
            source("f2", "电视剧", "/影视/电视剧")
        )
        assertNull(MediaSourceValidator.findConflict("f3", "/电影2", listOf("0"), existing))
        assertNull(MediaSourceValidator.findConflict("f4", "/影视/电影", listOf("0", "f_media"), existing))
        assertNull(MediaSourceValidator.findConflict("f5", "/纪录片", listOf("0"), existing))
    }

    @Test fun scannedFoldersCycleDoesNotHang() {
        val existing = listOf(source("f1", "甲", "/甲"))
        val cyclic = listOf(
            ScannedFolderEntity("acc", "fid:f1", "f1", "f2", "甲"),
            ScannedFolderEntity("acc", "fid:f1", "f2", "f1", "乙")
        )
        assertNull(MediaSourceValidator.findConflict("f3", "/丙", listOf("0"), existing, cyclic))
    }
}
