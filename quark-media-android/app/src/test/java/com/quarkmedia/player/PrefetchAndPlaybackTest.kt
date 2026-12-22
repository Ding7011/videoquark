package com.quarkmedia.player

import com.quarkmedia.player.data.local.MediaType
import com.quarkmedia.player.data.local.SessionScope
import com.quarkmedia.player.data.local.WatchProgressEntity
import com.quarkmedia.player.domain.*
import com.quarkmedia.player.player.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PrefetchAndPlaybackTest {
    private companion object {
        const val DURATION = 600_000L
        const val WINDOW = 510_000L
        val episodes = (1..3).map { Entry("e$it", "$it.mp4", false) }
        fun streams(entry: Entry, source: String = "current") =
            listOf("high", "low").map { Stream(it, "https://example.test/$source/${entry.fid}/$it", "private") }
    }

    @Test fun windowIsInclusiveAtTheLaterThresholdAndExcludesTheEnd() {
        fun eligible(
            position: Long = WINDOW, duration: Long = DURATION, playing: Boolean = true,
            foreground: Boolean = true, auto: Boolean = true, scrubbing: Boolean = false, next: Boolean = true
        ) = shouldPrefetch(position, duration, playing, foreground, auto, scrubbing, next)

        assertFalse(eligible(2_700_000L - 150_001, 2_700_000))
        assertTrue(eligible(2_700_000L - 150_000, 2_700_000))
        assertFalse(eligible(DURATION - 90_001))
        assertTrue(eligible(DURATION - 90_000))
        assertTrue(eligible(DURATION - 1))
        assertFalse(eligible(DURATION))
        assertFalse(eligible(DURATION + 1))
        assertFalse(eligible(-1))
        assertFalse(eligible(0, 0))
        assertFalse(eligible(0, -1))
        assertFalse(eligible(5, 6))
        assertTrue(eligible(6, 7))
        assertFalse(eligible(playing = false))
        assertFalse(eligible(foreground = false))
        assertFalse(eligible(auto = false))
        assertFalse(eligible(scrubbing = true))
        assertFalse(eligible(next = false))
    }

    @Test fun cacheChecksIdentityAndExpiresFromFetchCompletion() = runTest {
        val cache = NextEpisodePrefetcher({ currentTime }, ttlMs = 10)
        val expected = streams(episodes[1])
        fun request() {
            cache.maybePrefetch(this, "a", 1, "e1", episodes[1], WINDOW, DURATION,
                true, true, true, false) {
                delay(20)
                expected
            }
        }
        cache.resetSession("a", 1)
        repeat(3) { request() }
        advanceTimeBy(29)
        assertNull(cache.consume("b", 1, "e2"))
        assertNull(cache.consume("a", 2, "e2"))
        assertNull(cache.consume("a", 1, "e3"))
        assertEquals(expected, cache.consume("a", 1, "e2"))
        assertNull(cache.consume("a", 1, "e2"))
        request()
        assertEquals(1, cache.metrics.requestCount)
        cache.resetSession("a", 1)
        request()
        advanceTimeBy(30)
        assertNull(cache.consume("a", 1, "e2"))
        assertNull(cache.consume("a", 1, "e2"))
        assertEquals(1, cache.metrics.expiredFallbackCount)
        assertEquals("PrefetchMetrics(requestCount=2, reuseCount=1, expiredFallbackCount=1)", cache.metrics.toString())
    }

    @Test fun cancelledResponseCannotReplaceANewerCacheEvenForTheSamePair() = runTest {
        val cache = NextEpisodePrefetcher({ currentTime })
        val fresh = streams(episodes[1], "new")
        for ((account, generation) in listOf("b" to 1L, "a" to 2L, "a" to 1L)) {
            val gate = CompletableDeferred<Unit>()
            cache.resetSession("a", 1)
            cache.maybePrefetch(this, "a", 1, "e1", episodes[1], WINDOW, DURATION,
                true, true, true, false) {
                withContext(NonCancellable) { gate.await() }
                streams(it, "old")
            }
            runCurrent()
            cache.resetSession(account, generation)
            cache.maybePrefetch(this, account, generation, "e1", episodes[1], WINDOW, DURATION,
                true, true, true, false) { fresh }
            runCurrent()
            gate.complete(Unit)
            runCurrent()
            assertEquals(fresh, cache.consume(account, generation, "e2"))
        }
    }

    @Test fun onlySelectedEpisodeBeforeFrameThenOnePrefetchAcrossSeeksAndQualityChanges() = runTest {
        val rig = Rig(this)
        rig.open()
        rig.tick()
        assertEquals(listOf("e1"), rig.drive.requests)
        rig.engine.frame()
        rig.tick(WINDOW - 1)
        rig.tick(playing = false)
        rig.tick(foreground = false)
        rig.tick(scrubbing = true)
        assertEquals(listOf("e1"), rig.drive.requests)
        repeat(3) { rig.tick() }
        rig.tick(20_000, scrubbing = true)
        rig.tick(20_000)
        rig.tick()
        rig.player.selectQuality(1)
        rig.engine.frame()
        rig.tick()
        assertEquals(listOf("e1", "e2"), rig.drive.requests)
        assertEquals(1, rig.state.prefetchMetrics.requestCount)
        assertEquals(0, rig.state.currentIndex)
    }

    @Test fun prefetchFailureIsSilentAndLeavesTheCurrentRefreshAvailable() = runTest {
        val rig = Rig(this)
        rig.open()
        val first = rig.engine.last
        rig.engine.frame()
        rig.drive.answer = { if (it.fid == "e2") throw CloudError(Issue.SESSION) else streams(it, "renewed") }
        rig.tick()
        rig.tick(0)
        rig.tick()
        assertEquals(listOf("e1", "e2"), rig.drive.requests)
        assertSame(first, rig.engine.last)
        assertEquals(0, rig.engine.stops)
        assertNull(rig.state.errorIssue)
        assertFalse(first.token.isAutoRefreshUsed)

        val result = MediaRecoveryController().recover(first.token, PlaybackErrorKind.MEDIA_EXPIRED,
            RecoverySnapshot("low", 123L, true), first.refresher) as RecoveryOutcome.Recovered
        first.recovered(result.streams, result.selectedIndex)
        assertSame(result.streams, rig.state.streams)
        assertEquals(1, rig.state.qualityIndex)
        rig.drive.answer = { streams(it) }
        rig.player.onEnded()
        runCurrent()
        assertEquals(listOf("e1", "e2", "e1", "e2"), rig.drive.requests)
        assertEquals(1, rig.state.currentIndex)
        assertFalse(rig.engine.last.token.isAutoRefreshUsed)
        first.recovered(result.streams, 1)
        assertEquals(0, rig.state.qualityIndex)
        assertNotSame(result.streams, rig.state.streams)
    }

    @Test fun autoNextSavesCompletionOnceAndReusesStreamsWithNextFilesOwnProgress() = runTest {
        val rig = Rig(this)
        rig.store.seed("e2", 123_457, "low")
        rig.open(initialIndex = 0)
        val first = rig.engine.last
        rig.engine.frame()
        rig.tick()
        rig.engine.position = DURATION
        rig.player.onEnded()
        assertTrue(rig.store.rows.last().completed)
        runCurrent()
        assertEquals(1, rig.store.rows.count { it.fileFid == "e1" })
        assertEquals(DURATION, rig.store.rows.last().positionMs)
        assertEquals(listOf("e1", "e2"), rig.drive.requests)
        assertEquals(1, rig.state.prefetchMetrics.reuseCount)
        assertEquals(1, rig.state.currentIndex)
        assertEquals("low", rig.engine.last.stream.quality)
        assertEquals(123_457L, rig.engine.position)
        assertNotSame(first.token, rig.engine.last.token)
        assertTrue(rig.engine.ready)
    }

    @Test fun expiredEntryFallsBackToOneFreshRequestOnManualSelection() = runTest {
        val rig = Rig(this, ttlMs = 100)
        rig.open()
        rig.engine.frame()
        rig.tick()
        advanceTimeBy(101)
        rig.tick()
        rig.drive.answer = { streams(it, "new") }
        rig.player.selectEpisode(1)
        runCurrent()
        assertEquals(listOf("e1", "e2", "e2"), rig.drive.requests)
        assertEquals(1, rig.state.prefetchMetrics.expiredFallbackCount)
        assertEquals(0, rig.state.prefetchMetrics.reuseCount)
        assertTrue(rig.engine.last.stream.uri.contains("/new/"))
    }

    @Test fun rapidSelectionCancelsOldRequestAndDropsItsNonCancellableReply() = runTest {
        val rig = Rig(this)
        val release = CompletableDeferred<Unit>()
        lateinit var old: Job
        rig.drive.answer = {
            if (it.fid == "e1") {
                old = currentCoroutineContext().job
                withContext(NonCancellable) { release.await() }
            }
            streams(it)
        }
        rig.open()
        assertTrue(rig.state.loading)
        rig.player.selectEpisode(1)
        rig.player.selectEpisode(2)
        assertTrue(old.isCancelled)
        runCurrent()
        assertEquals(listOf("e1", "e3"), rig.drive.requests)
        release.complete(Unit)
        runCurrent()
        assertEquals(2, rig.state.currentIndex)
        assertTrue(rig.engine.starts.single().stream.uri.contains("/e3/"))
        assertFalse(rig.state.loading)
        assertTrue(rig.store.rows.isEmpty())
    }

    @Test fun accountChangeCancelsPendingPrefetchAndRejectsOldPlaybackCallbacks() = runTest {
        val rig = Rig(this)
        val release = CompletableDeferred<Unit>()
        lateinit var old: Job
        rig.open()
        val first = rig.engine.last
        rig.engine.frame()
        rig.drive.answer = {
            old = currentCoroutineContext().job
            withContext(NonCancellable) { release.await() }
            streams(it, "old")
        }
        rig.tick()
        rig.active.value = SessionScope(AccountKey("b"), 2)
        runCurrent()
        assertTrue(old.isCancelled)
        assertTrue(rig.state.items.isEmpty())
        assertEquals(1, rig.engine.stops)
        rig.drive.answer = { streams(it, "new") }
        rig.open()
        release.complete(Unit)
        runCurrent()
        first.recovered(streams(episodes[0], "old"), 1)
        assertTrue(rig.state.streams.first().uri.contains("/new/"))
        rig.player.selectEpisode(1)
        runCurrent()
        assertEquals(listOf("e1", "e2", "e1", "e2"), rig.drive.requests)
        assertEquals(0, rig.state.prefetchMetrics.reuseCount)
        assertTrue(rig.engine.last.stream.uri.contains("/new/"))
        assertEquals("b", rig.store.rows.single().accountId)
    }

    @Test fun newGenerationAndLogoutBothBlockLateStarts() = runTest {
        val rig = Rig(this)
        for (logout in listOf(false, true)) {
            val release = CompletableDeferred<Unit>()
            lateinit var request: Job
            rig.drive.answer = {
                request = currentCoroutineContext().job
                withContext(NonCancellable) { release.await() }
                streams(it)
            }
            rig.open()
            if (logout) rig.player.prepareForLogout() else rig.active.value = SessionScope(AccountKey("a"), 2)
            runCurrent()
            assertTrue(request.isCancelled)
            release.complete(Unit)
            runCurrent()
            assertTrue(rig.engine.starts.isEmpty())
            assertTrue(rig.state.items.isEmpty())
            assertFalse(rig.state.loading)
        }
    }

    @Test fun qualityChangeKeepsBudgetAndPauseWhileRetryAndEpisodeChangeRenewIt() = runTest {
        val rig = Rig(this)
        rig.open()
        val token = rig.engine.last.token
        assertTrue(token.tryConsumeAutoRefresh())
        rig.engine.ready = false
        rig.engine.position = 123_457
        rig.player.selectQuality(1)
        assertSame(token, rig.engine.last.token)
        assertFalse(token.tryConsumeAutoRefresh())
        assertFalse(rig.engine.ready)
        assertEquals(123_457L, rig.engine.position)
        assertEquals("low", rig.engine.last.stream.quality)
        assertEquals("low", rig.store.rows.single().preferredQuality)
        assertEquals(123_457L, rig.store.rows.single().positionMs)
        assertEquals(DURATION, rig.store.rows.single().durationMs)
        assertEquals(listOf("e1"), rig.drive.requests)

        rig.player.manualRetry()
        runCurrent()
        val retry = rig.engine.last.token
        assertNotSame(token, retry)
        assertFalse(retry.isAutoRefreshUsed)
        assertEquals(123_457L, rig.engine.position)
        assertEquals("low", rig.engine.last.stream.quality)
        rig.engine.position = 123_458
        rig.player.selectEpisode(2)
        assertEquals(123_458L, rig.store.rows.last().positionMs)
        assertEquals("e1", rig.store.rows.last().fileFid)
        runCurrent()
        assertNotSame(retry, rig.engine.last.token)
        assertEquals(0L, rig.engine.position)
        assertEquals("high", rig.engine.last.stream.quality)
        rig.player.selectEpisode(0)
        runCurrent()
        assertEquals(123_458L, rig.engine.position)
        assertEquals("low", rig.engine.last.stream.quality)
    }

    @Test fun progressUsesClockAndPersistsImmediatelyAtLifecycleBoundaries() = runTest {
        val rig = Rig(this)
        rig.player.onForeground()
        rig.open()
        rig.engine.frame()
        advanceTimeBy(4_999)
        rig.tick(4_555)
        assertTrue(rig.store.rows.isEmpty())
        advanceTimeBy(1)
        rig.tick(5_123)
        rig.tick(5_124)
        assertEquals(5_123L, rig.store.rows.single().positionMs)
        advanceTimeBy(5_000)
        rig.tick(9_999, playing = false)
        rig.tick(9_999, scrubbing = true)
        assertEquals(1, rig.store.rows.size)
        rig.tick(10_123)
        rig.engine.position = 10_456
        rig.player.onPaused()
        rig.engine.position = 10_457
        rig.player.onBackground()
        assertEquals(1, rig.engine.backgrounds)
        rig.tick()
        assertEquals(listOf("e1"), rig.drive.requests)
        rig.player.onForeground()
        assertEquals(2, rig.engine.foregrounds)
        rig.engine.position = 10_458
        rig.player.onLeave()
        assertTrue(rig.state.streams.isEmpty())
        assertEquals(1, rig.engine.stops)
        rig.open()
        assertEquals(10_458L, rig.engine.position)
        rig.engine.position = 10_459
        rig.player.prepareForLogout()
        assertEquals(2, rig.engine.stops)
        assertTrue(rig.state.items.isEmpty())
        assertEquals(listOf(5_123L, 10_123L, 10_456L, 10_457L, 10_458L, 10_459L),
            rig.store.rows.map { it.positionMs })
        assertTrue(rig.store.rows.all { !it.completed && it.durationMs == DURATION && it.preferredQuality == "high" })
    }

    @Test fun latestFileResolvesByFidAndMissingFileWaitsForExplicitChoice() = runTest {
        val rig = Rig(this)
        rig.store.seed("e3", 30_127, "low")
        rig.open()
        assertEquals(listOf("e3"), rig.drive.requests)
        assertEquals(2, rig.state.currentIndex)
        assertEquals(30_127L, rig.engine.position)
        assertEquals("low", rig.engine.last.stream.quality)
        rig.player.onLeave()
        rig.store.seed("removed", 222_222, "low")
        rig.open()
        assertTrue(rig.state.missingPreviousFile)
        assertFalse(rig.state.loading)
        assertEquals(-1, rig.state.currentIndex)
        assertTrue(rig.state.streams.isEmpty())
        rig.player.manualRetry()
        runCurrent()
        assertEquals(listOf("e3"), rig.drive.requests)
        rig.player.selectEpisode(0)
        runCurrent()
        assertFalse(rig.state.missingPreviousFile)
        assertEquals(0L, rig.engine.position)
        assertEquals("high", rig.engine.last.stream.quality)
    }

    @Test fun moviesDisabledAutoNextAndLastEpisodeDoNotAdvanceOrPrefetch() = runTest {
        for ((type, index, auto) in listOf(
            Triple(MediaType.MOVIE, 0, true), Triple(MediaType.TV, 0, false), Triple(MediaType.TV, 2, true)
        )) {
            val rig = Rig(this)
            rig.open(type, index, auto)
            rig.engine.frame()
            rig.tick()
            rig.engine.position = DURATION
            rig.player.onEnded()
            rig.player.onEnded()
            runCurrent()
            assertEquals(listOf(episodes[index].fid), rig.drive.requests)
            assertEquals(index, rig.state.currentIndex)
            assertTrue(rig.store.rows.single().completed)
            rig.player.onLeave()
            assertTrue(rig.store.rows.last().completed)
        }
    }

    @Test fun guestCanPlayAndRetryWithoutReadingOrWritingAccountHistory() = runTest {
        val rig = Rig(this)
        rig.store.seed("e2", 45_000, "low")
        rig.active.value = SessionScope(null, 2)
        rig.drive.answer = { throw CloudError(Issue.NETWORK) }
        rig.open()
        assertEquals(Issue.NETWORK, rig.state.errorIssue)
        assertFalse(rig.state.loading)
        rig.drive.answer = { emptyList() }
        rig.player.manualRetry()
        runCurrent()
        assertEquals(Issue.EMPTY, rig.state.errorIssue)
        rig.drive.answer = { streams(it) }
        rig.player.manualRetry()
        runCurrent()
        assertNull(rig.state.errorIssue)
        assertEquals(listOf("e1", "e1", "e1"), rig.drive.requests)
        rig.player.selectQuality(1)
        rig.player.onPaused()
        rig.player.prepareForLogout()
        assertEquals(0, rig.store.reads)
        assertEquals(1, rig.store.rows.size)
    }

    private class Rig(private val test: TestScope, ttlMs: Long = NextEpisodePrefetcher.DEFAULT_TTL_MS) {
        val active = MutableStateFlow<SessionScope?>(SessionScope(AccountKey("a"), 1))
        val drive = FakeDrive()
        val engine = FakeEngine()
        val store = MemoryStorage()
        private val clock = { test.currentTime }
        val player = PlaybackCoordinator(test.backgroundScope, drive, engine, store, active, nowMs = clock,
            prefetcher = NextEpisodePrefetcher(clock, ttlMs), elapsedMs = clock)
        val state get() = player.state.value

        suspend fun open(type: String = MediaType.TV, initialIndex: Int? = null, auto: Boolean = true) {
            player.open(type, "folder", episodes, initialIndex, auto)
            test.runCurrent()
        }

        suspend fun tick(
            position: Long = WINDOW, playing: Boolean = true, foreground: Boolean = true, scrubbing: Boolean = false
        ) {
            player.onProgressTick(position, DURATION, playing, foreground, scrubbing)
            test.runCurrent()
        }
    }

    private class FakeDrive : Drive {
        val requests = mutableListOf<String>()
        var answer: suspend (Entry) -> List<Stream> = { PrefetchAndPlaybackTest.streams(it) }
        override suspend fun streams(entry: Entry): List<Stream> {
            requests += entry.fid
            return answer(entry)
        }

        override suspend fun begin(): LoginChallenge = error("unexpected login")
        override suspend fun poll(code: LoginChallenge): Scan = error("unexpected login")
        override suspend fun authorize(confirmed: Scan.Confirmed): AccountKey = error("unexpected login")
        override suspend fun list(folder: String, page: Int): Page = error("unexpected listing")
        override fun close() = Unit
    }

    private class FakeEngine : PlaybackEngine {
        class Start(
            val stream: Stream, val token: PlaybackOperationToken,
            val refresher: MediaStreamRefresher, val recovered: (List<Stream>, Int) -> Unit
        )

        override val status = MutableStateFlow(PlaybackStatus())
        val starts = mutableListOf<Start>()
        val last get() = starts.last()
        var position = 0L
        var ready = false
        var foregrounds = 0
        var backgrounds = 0
        var stops = 0

        override fun currentPositionMs() = position
        override fun durationMs() = DURATION
        override fun isPlayWhenReady() = ready
        override fun start(
            stream: Stream, requestedAt: Long, positionMs: Long, autoPlay: Boolean,
            operation: PlaybackOperationToken, refresher: MediaStreamRefresher,
            onRecovered: (List<Stream>, Int) -> Unit
        ) {
            starts += Start(stream, operation, refresher, onRecovered)
            position = positionMs
            ready = autoPlay
            status.value = PlaybackStatus()
        }

        fun frame() { status.value = PlaybackStatus(firstFrameMs = 0L, playing = true) }
        override fun foreground() { foregrounds++ }
        override fun background() { backgrounds++ }
        override fun stop() {
            stops++
            position = 0L
            ready = false
            status.value = PlaybackStatus()
        }
    }

    private class MemoryStorage : ProgressStorage {
        val rows = mutableListOf<WatchProgressEntity>()
        var reads = 0

        fun seed(fid: String, position: Long, quality: String) {
            rows += WatchProgressEntity("a", MediaType.TV, "folder", fid, position, DURATION, false, quality, 0L)
        }

        override suspend fun load(
            scope: SessionScope, mediaType: String, containerFid: String, fileFid: String
        ): WatchProgressEntity? {
            reads++
            return rows.lastOrNull { it.accountId == scope.accountId && it.mediaType == mediaType &&
                it.containerFid == containerFid && it.fileFid == fileFid }
        }

        override suspend fun latestForContainer(
            scope: SessionScope, mediaType: String, containerFid: String
        ): WatchProgressEntity? {
            reads++
            return rows.lastOrNull { it.accountId == scope.accountId && it.mediaType == mediaType &&
                it.containerFid == containerFid }
        }

        override suspend fun save(
            scope: SessionScope, mediaType: String, containerFid: String, fileFid: String,
            positionMs: Long, durationMs: Long, completed: Boolean, preferredQuality: String?, nowMs: Long
        ): Boolean {
            rows += WatchProgressEntity(checkNotNull(scope.accountId), mediaType, containerFid, fileFid,
                positionMs, durationMs, completed, preferredQuality, nowMs)
            return true
        }
    }
}
