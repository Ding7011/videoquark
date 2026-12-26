package com.quarkmedia.player

import com.quarkmedia.player.data.local.*
import com.quarkmedia.player.data.local.MediaType.MOVIE
import com.quarkmedia.player.data.local.MediaType.TV
import org.junit.Assert.*
import org.junit.Test

class ProgressResolverTest {
    private val source = MediaSourceEntity("a", "src", "root", "source", "source")
    private val season = LibraryItemEntity(
        accountId = "a", mediaType = TV, dirFid = "root", fid = "season", title = "series",
        rawName = "series", folder = true, fileType = 0, sizeBytes = 0, updatedAt = 0, syncBatchId = 1,
        sourceKey = "src", primaryFolderFid = "season", legacyFid = "season"
    )
    private val link = WorkFileEntity("a", season.workId, "file", WorkFileRole.EPISODE)
    private val old = WatchProgressEntity("a", MOVIE, "file", "file", 70, 100, false, "high", 10)
    private val current = old.copy(mediaType = TV, containerFid = "season", lastWatchedAt = 20)
    private val resolver = ProgressResolver("a", listOf(season), listOf(link), listOf(source))

    @Test fun completionAfterReclassificationWinsUntilRewatched() {
        val completed = current.copy(positionMs = 100, completed = true, preferredQuality = "4k")
        val history = listOf(completed, old)
        assertNull(resolver.resolveHomeResume(history, MOVIE))
        assertNull(resolver.resolveHomeResume(history, TV))
        assertEquals(completed, resolver.resolveWorkResume(history, season.workId))

        val replay = current.copy(positionMs = 8, lastWatchedAt = 30)
        assertEquals(replay, resolver.resolveHomeResume(history + replay, TV)?.record)
        assertEquals(replay, resolver.resolveWorkResume(history + replay, season.workId))
    }

    @Test fun latestZeroPositionAlsoSuppressesOlderResume() {
        val reset = old.copy(lastWatchedAt = 30, positionMs = 0)
        assertNull(resolver.resolveHomeResume(listOf(current, reset), TV))
        assertEquals(reset, resolver.resolveWorkResume(listOf(reset, current), season.workId))
    }

    @Test fun singleFileMovedIntoSeasonKeepsItsActualPlaybackState() {
        val history = listOf(old)
        assertNull(resolver.resolveHomeResume(history, MOVIE))
        assertEquals(ResolvedResume(season, old), resolver.resolveHomeResume(history, TV))
        assertEquals(old, resolver.resolveWorkResume(history, season.workId))
    }

    @Test fun newestEpisodeMayBeCompleteWhileAnotherFileRemainsUnfinished() {
        val next = current.copy(fileFid = "next", lastWatchedAt = 30, positionMs = 100, completed = true)
        val resolver = ProgressResolver("a", listOf(season), listOf(link, link.copy(fileFid = "next")), listOf(source))
        val history = listOf(next, current, old)
        assertEquals(next, resolver.resolveWorkResume(history, season.workId))
        assertEquals(current, resolver.resolveHomeResume(history, TV)?.record)
    }

    @Test fun disabledMissingAndExcludedSourcesDoNotDisplaceVisibleWork() {
        val disabled = season.copy(workId = "disabled", sourceKey = "off")
        val missing = season.copy(workId = "missing", sourceKey = "removed")
        val excluded = season.copy(workId = "excluded", primaryFolderFid = "child")
        val hidden = listOf(disabled, missing, excluded)
        val resolver = ProgressResolver(
            "a", hidden + season, hidden.map { link.copy(fileFid = it.workId, workId = it.workId) } + link,
            listOf(source, source.copy(sourceKey = "off", rootFid = "off-root", enabled = false)),
            listOf(ExcludedFolderEntity("a", "parent", "src", "excluded")),
            listOf(ScannedFolderEntity("a", "src", "child", "parent", "child"))
        )
        val history = hidden.map { current.copy(fileFid = it.workId) } + old
        assertEquals(old, resolver.resolveHomeResume(history, TV)?.record)
        hidden.forEach { assertNull(resolver.resolveWorkResume(history, it.workId)) }
    }

    @Test fun excludedFileCannotFallBackToAnotherLegacyFolder() {
        val other = season.copy(workId = "other")
        val resolver = ProgressResolver(
            "a", listOf(season, other), listOf(link), listOf(source),
            listOf(ExcludedFolderEntity("a", "excluded", "src", "excluded")),
            mediaFiles = listOf(MediaFileEntity("a", "file", "src", "excluded", "file", 10, 0, 1))
        )
        assertNull(resolver.resolveHomeResume(listOf(current), TV))
        assertNull(resolver.resolveWorkResume(listOf(current), other.workId))
    }

    @Test fun legacyFolderWorksOfflineAndStopsFallbackAsSoonAsAnyLinkExists() {
        val history = listOf(current)
        val offline = ProgressResolver("a", listOf(season), emptyList(), listOf(source))
        assertEquals(ResolvedResume(season, current), offline.resolveHomeResume(history, TV))
        assertEquals(current, offline.resolveWorkResume(history, season.workId))

        val linked = ProgressResolver("a", listOf(season), listOf(link.copy(fileFid = "new")), listOf(source))
        assertNull(linked.resolveHomeResume(history, TV))
        assertNull(linked.resolveWorkResume(history, season.workId))
        val moved = old.copy(fileFid = "new")
        assertEquals(moved, linked.resolveHomeResume(history + moved, TV)?.record)
        assertEquals(moved, linked.resolveWorkResume(history + moved, season.workId))
    }

    @Test fun sharedLegacyFolderPrefersMatchingTypeAndNeverTreatsSingleFileAsFolder() {
        val movie = season.copy(workId = "v1:movie:root:season", mediaType = MOVIE)
        val offline = ProgressResolver("a", listOf(movie, season), emptyList(), listOf(source))
        assertEquals(season, offline.resolveHomeResume(listOf(current), TV)?.work)
        assertNull(offline.resolveWorkResume(listOf(current), movie.workId))
        val single = ProgressResolver("a", listOf(season.copy(folder = false)), emptyList(), listOf(source))
        assertNull(single.resolveHomeResume(listOf(current), TV))
    }

    @Test fun equalTimestampsPreferCurrentOwnerThenCompletionThenStableKeys() {
        val tie = old.copy(lastWatchedAt = current.lastWatchedAt, completed = true)
        val sameType = current.copy(containerFid = "other")
        val other = sameType.copy(containerFid = "z")
        for (records in listOf(listOf(current, tie), listOf(tie, current))) {
            assertEquals(current, resolver.resolveWorkResume(records, season.workId))
        }
        assertNull(resolver.resolveHomeResume(listOf(sameType, tie), TV))
        assertEquals(tie, resolver.resolveWorkResume(listOf(tie, sameType), season.workId))
        assertEquals(sameType, resolver.resolveHomeResume(listOf(other, sameType), TV)?.record)
        assertEquals(sameType, resolver.resolveHomeResume(listOf(sameType, other), TV)?.record)
    }

    @Test fun foreignHistorySourcesExclusionsAndLinksAreIgnored() {
        val foreign = current.copy(accountId = "b", lastWatchedAt = 99, completed = true)
        val resolver = ProgressResolver(
            "a", listOf(season, season.copy(accountId = "b")), listOf(link, link.copy(accountId = "b", workId = "b")),
            listOf(source, source.copy(accountId = "b", enabled = false)),
            listOf(ExcludedFolderEntity("b", "root", "src", "other"))
        )
        assertEquals(old, resolver.resolveHomeResume(listOf(old, foreign), TV)?.record)
        assertNull(resolver.resolveWorkResume(listOf(foreign), season.workId))
    }

    @Test fun staleAsyncWritesAreRejected() {
        assertTrue(ProgressResolver.shouldAcceptProgressWrite(null, 1))
        assertFalse(ProgressResolver.shouldAcceptProgressWrite(current, old.lastWatchedAt))
        assertTrue(ProgressResolver.shouldAcceptProgressWrite(current, current.lastWatchedAt))
        assertTrue(ProgressResolver.shouldAcceptProgressWrite(current, current.lastWatchedAt + 1))
    }
}
