package com.quarkmedia.player

import com.quarkmedia.player.data.*
import com.quarkmedia.player.data.local.*
import com.quarkmedia.player.domain.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AccountScanCoordinatorTest {
    private fun dir(fid: String, time: Long = 0L) = Entry(fid, fid, true, updatedAt = time)
    private fun video(fid: String) = Entry(fid, "$fid.mkv", false, 100)
    private fun page(vararg items: Entry, more: Boolean = false) = Page(items.toList(), more)

    private class MemoryStore : ScanStore {
        var active = SessionScope(AccountKey("fixture"), 1)
        val sources = linkedMapOf<String, MediaSourceEntity>()
        val folders = mutableMapOf<String, ScannedFolderEntity>()
        val files = mutableMapOf<String, MediaFileEntity>()
        val workFiles = mutableSetOf<String>()
        val progress = mutableSetOf<String>()
        val excluded = mutableSetOf<String>()
        val priority = mutableListOf<String>()
        val batches = mutableMapOf<String, Long>()
        val finished = mutableListOf<Pair<String, ScanMode>>()
        val cursors = mutableMapOf<String, Long>()
        val confirmations = mutableListOf<Boolean>()
        var rejected = 0

        fun add(key: String, root: String? = key, enabled: Boolean = true) {
            sources[key] = MediaSourceEntity(active.accountId!!, key, root, key, key, enabled = enabled)
        }

        override fun isCurrent(scope: SessionScope) = scope.matches(active)
        override suspend fun listMediaSources(scope: SessionScope) = sources.values.toList()
        override suspend fun listExcludedFolderFids(scope: SessionScope) = excluded.toSet()
        override suspend fun listPriorityFolderFids(scope: SessionScope, sourceKey: String) = priority.toList()
        override suspend fun listScannedFoldersForSource(scope: SessionScope, sourceKey: String) =
            folders.values.filter { it.sourceKey == sourceKey && it.scanStatus != FolderScanStatus.DETACHED }
                .sortedWith(compareBy({ it.lastCompleteCheckAt }, { it.folderFid }))
        override suspend fun rotationCursor(scope: SessionScope, sourceKey: String) = cursors[sourceKey] ?: 0L

        override suspend fun canScan(
            scope: SessionScope, sourceKey: String, expectedConfigVersion: Long, scanBatchId: Long?,
            folderFid: String, parentFid: String
        ): Boolean {
            val source = sources[sourceKey] ?: return false
            return isCurrent(scope) && source.accountId == scope.accountId && source.enabled &&
                source.configVersion == expectedConfigVersion && (scanBatchId == null || batches[sourceKey] == scanBatchId) &&
                folderFid !in excluded && parentFid !in excluded && source.rootFid !in excluded
        }

        override suspend fun resolvePendingSource(
            scope: SessionScope, sourceKey: String, rootFid: String, expectedConfigVersion: Long
        ): Boolean {
            if (rootFid == "0" || !canScan(scope, sourceKey, expectedConfigVersion, null, rootFid, "")) return false
            val pending = sources.remove(sourceKey)!!
            if (sources.values.none { it.rootFid == rootFid }) {
                sources[rootFid] = pending.copy(sourceKey = rootFid, rootFid = rootFid, configVersion = expectedConfigVersion + 1)
            }
            return true
        }

        override suspend fun beginSourceScanBatch(
            scope: SessionScope, sourceKey: String, expectedConfigVersion: Long, nowMs: Long
        ): Long? {
            if (!canScan(scope, sourceKey, expectedConfigVersion, null, "", "")) return null
            return ((batches[sourceKey] ?: 0L) + 1).also { batches[sourceKey] = it }
        }

        override suspend fun finishSourceScanBatch(
            scope: SessionScope, sourceKey: String, expectedConfigVersion: Long, scanBatchId: Long,
            mode: ScanMode, rrCursor: Long, nowMs: Long, canPruneMissing: Boolean
        ): Boolean {
            if (!canScan(scope, sourceKey, expectedConfigVersion, scanBatchId, "", "")) return false
            if (canPruneMissing && mode != ScanMode.QUICK) {
                for (file in files.values.toList()) {
                    if (file.sourceKey == sourceKey && file.lastMissingBatchId == scanBatchId &&
                        file.missingCheckCount >= 2 && file.parentFolderFid !in excluded
                    ) {
                        files.remove(file.fileFid)
                        workFiles.remove(file.fileFid)
                    }
                }
            }
            cursors[sourceKey] = rrCursor
            finished += sourceKey to mode
            return true
        }

        override suspend fun recordFolderScan(
            scope: SessionScope, sourceKey: String, expectedConfigVersion: Long, scanBatchId: Long,
            folder: ScannedFolderEntity, completeFiles: List<MediaFileEntity>?, allowMissingConfirm: Boolean,
            completeChildFolderFids: Set<String>?
        ): FolderWriteResult {
            val fid = folder.folderFid
            if (!canScan(scope, sourceKey, expectedConfigVersion, scanBatchId, fid, folder.parentFid)) {
                rejected++
                return FolderWriteResult(true)
            }
            assertEquals(folder.scanStatus == FolderScanStatus.COMPLETE, completeFiles != null)
            val previous = folders[fid]?.lastCompleteCheckAt ?: 0L
            folders[fid] = if (completeFiles != null) folder else folder.copy(lastCompleteCheckAt = previous)
            if (completeFiles != null && completeChildFolderFids != null) {
                val vanished = folders.values.filter {
                    it.sourceKey == sourceKey && it.parentFid == fid && it.folderFid !in completeChildFolderFids
                }.map { it.folderFid }
                val queue = ArrayDeque(vanished)
                while (queue.isNotEmpty()) {
                    val cur = queue.removeFirst()
                    val row = folders[cur] ?: continue
                    folders[cur] = row.copy(scanStatus = FolderScanStatus.DETACHED)
                    folders.values.filter { it.sourceKey == sourceKey && it.parentFid == cur && it.scanStatus != FolderScanStatus.DETACHED }
                        .forEach { queue.add(it.folderFid) }
                }
                for (childFid in completeChildFolderFids) {
                    val existing = folders[childFid]
                    if (existing != null && existing.sourceKey == sourceKey &&
                        (existing.scanStatus == FolderScanStatus.DETACHED || existing.parentFid != fid)
                    ) {
                        folders[childFid] = existing.copy(
                            parentFid = fid,
                            scanStatus = if (existing.scanStatus == FolderScanStatus.DETACHED) FolderScanStatus.PENDING else existing.scanStatus
                        )
                    }
                }
            }
            confirmations += allowMissingConfirm
            if (completeFiles != null) {
                for (file in completeFiles) {
                    assertEquals(scope.accountId, file.accountId)
                    assertEquals(fid, file.parentFolderFid)
                    assertEquals(scanBatchId, file.lastSeenBatchId)
                    files[file.fileFid] = file
                }
                if (allowMissingConfirm) {
                    for (file in files.values.toList()) {
                        if (file.sourceKey == sourceKey && file.parentFolderFid == fid &&
                            file.lastSeenBatchId != scanBatchId && file.lastMissingBatchId != scanBatchId
                        ) {
                            files[file.fileFid] = file.copy(missingCheckCount = file.missingCheckCount + 1,
                                lastMissingBatchId = scanBatchId)
                        }
                    }
                }
            }
            return FolderWriteResult(false)
        }
    }

    private class FakeDrive(private val clock: TestCoroutineScheduler) : Drive {
        val pages = mutableMapOf<String, Page>()
        val calls = mutableListOf<String>()
        val times = mutableListOf<Long>()
        var listing: suspend (String, Int) -> Page = { fid, _ -> pages[fid] ?: Page(emptyList(), false) }
        var active = 0
        var peak = 0
        var streamCalls = 0

        override suspend fun list(folder: String, page: Int): Page {
            calls += folder
            times += clock.currentTime
            peak = maxOf(peak, ++active)
            return try {
                listing(folder, page)
            } finally {
                active--
            }
        }

        override suspend fun streams(entry: Entry): List<Stream> {
            streamCalls++
            throw AssertionError("Scan requested playback")
        }

        override suspend fun begin() = error("unused")
        override suspend fun poll(code: LoginChallenge) = error("unused")
        override suspend fun authorize(confirmed: Scan.Confirmed) = error("unused")
        override fun close() {}
    }

    private class Fixture(val tasks: TestScope, depth: Int, pages: Int, rotation: Int) {
        val store = MemoryStore().apply { add("root") }
        val drive = FakeDrive(tasks.testScheduler)
        val snapshots = mutableListOf<ScannedFolderSnapshot>()
        val coordinator = AccountScanCoordinator(store, tasks, depth, pages, rotation,
            now = { tasks.testScheduler.currentTime + 100L }, onFolderComplete = { snapshots += it })
        val state get() = coordinator.state.value
        fun request(mode: ScanMode, keys: Set<String>? = null) =
            coordinator.requestScan(store.active, drive, mode, keys)

        fun scan(mode: ScanMode = ScanMode.DEEP, keys: Set<String>? = null) {
            request(mode, keys)
            tasks.advanceUntilIdle()
            assertFalse(state.running)
        }
    }

    private fun scenario(
        depth: Int = 6, pages: Int = 200, rotation: Int = 12, run: suspend Fixture.() -> Unit
    ) = runTest {
        val fixture = Fixture(this, depth, pages, rotation)
        fixture.run()
        advanceUntilIdle()
        assertEquals(0, fixture.drive.streamCalls)
        assertTrue(fixture.drive.peak <= 2)
    }

    @Test fun routineRotatesPastUnchangedAncestorsAndDeepFindsTheNextEpisodeImmediately() = scenario(rotation = 1) {
        for (stamp in listOf(0L, 37L)) {
            drive.pages["root"] = page(dir("show", stamp))
            drive.pages["show"] = page(dir("Season 1", stamp), dir("other", stamp))
            drive.pages["Season 1"] = page(video("first"))
            scan()
            delay(1)
            drive.pages["Season 1"] = page(video("first"), video("second$stamp"))
            drive.calls.clear()
            scan(ScanMode.QUICK)
            assertEquals(listOf("root"), drive.calls)
            assertFalse("second$stamp" in store.files)
            repeat(3) {
                delay(1)
                drive.calls.clear()
                scan(ScanMode.ROUTINE)
                assertEquals(2, drive.calls.size)
            }
            assertTrue("second$stamp" in store.files)
            drive.pages["Season 1"] = page(video("third$stamp"))
            drive.calls.clear()
            scan()
            assertEquals(listOf("root", "show", "Season 1", "other"), drive.calls)
            assertTrue("third$stamp" in store.files)
            assertEquals(4, state.checkedFolders)
            assertEquals(1, state.discoveredFiles)
        }
    }

    @Test fun quickLimitsTheFrontierAndChecksPriorityAndChangedFoldersWithoutConfirmingLoss() = scenario {
        drive.pages["root"] = page(dir("show"), dir("fixed"), dir("changed", 1))
        drive.pages["show"] = page(dir("season"))
        drive.pages["season"] = page(video("episode"))
        drive.pages["fixed"] = page(video("cached"))
        scan()
        val old = store.folders.getValue("fixed").lastCompleteCheckAt
        delay(10)
        store.priority += "season"
        drive.pages["root"] = page(dir("show"), dir("fixed"), dir("changed", 2), dir("new"))
        drive.pages["season"] = page(video("next"))
        drive.pages["new"] = page(dir("nested"))
        drive.calls.clear()
        store.confirmations.clear()
        scan(ScanMode.QUICK)
        assertEquals(listOf("root", "season", "changed", "new"), drive.calls)
        assertTrue(store.confirmations.none { it })
        assertEquals(FolderScanStatus.SKIPPED, store.folders["fixed"]?.scanStatus)
        assertEquals(old, store.folders["fixed"]?.lastCompleteCheckAt)
        assertEquals(0, store.files["episode"]?.missingCheckCount)
        assertTrue("next" in store.files)
        assertFalse(snapshots.last().toString().contains("new"))
        drive.pages["nested"] = page(video("deeper"))
        scan(ScanMode.ROUTINE)
        assertTrue("deeper" in store.files)
    }

    @Test fun independentCompleteBatchesPruneLinksButNotProgressAndMovesSurviveOldParentFirst() = scenario {
        drive.pages["root"] = page(dir("old"), dir("new"))
        drive.pages["old"] = page(video("gone"), video("moved"))
        scan()
        store.workFiles += store.files.keys
        store.progress += store.files.keys
        drive.pages["old"] = page()
        scan(ScanMode.ROUTINE)
        val old = store.folders.getValue("old")
        assertEquals(1, store.files["gone"]?.missingCheckCount)
        assertEquals(1, store.files["moved"]?.missingCheckCount)
        assertFalse(store.recordFolderScan(store.active, "root", 1, old.lastScanBatchId, old, emptyList(), true).rejected)
        assertEquals(1, store.files["gone"]?.missingCheckCount)
        scan(ScanMode.QUICK)
        assertEquals(1, store.files["gone"]?.missingCheckCount)
        drive.pages["new"] = page(video("moved"))
        scan()
        assertFalse("gone" in store.files)
        assertEquals(setOf("moved"), store.workFiles)
        assertEquals(setOf("gone", "moved"), store.progress)
        val moved = store.files.getValue("moved")
        assertEquals("new", moved.parentFolderFid)
        assertEquals(0, moved.missingCheckCount)
        assertEquals(0L, moved.lastMissingBatchId)
        assertEquals(store.batches["root"], moved.lastSeenBatchId)
        assertTrue(store.recordFolderScan(store.active, "root", 1, old.lastScanBatchId, old, emptyList(), true).rejected)
    }

    @Test fun incompletePaginationMissingSourceAndExhaustedRateLimitKeepLastCompleteSnapshot() = scenario(pages = 2) {
        drive.pages["root"] = page(video("cached"))
        scan()
        drive.pages["root"] = page()
        scan()
        val checked = store.folders.getValue("root").lastCompleteCheckAt
        val file = store.files.getValue("cached")
        fun unchanged(status: String, issue: Issue?) {
            assertEquals(status, store.folders["root"]?.scanStatus)
            assertEquals(checked, store.folders["root"]?.lastCompleteCheckAt)
            assertEquals(listOf(file), store.files.values.toList())
            assertEquals(issue, state.lastIssue)
            assertEquals(2, snapshots.size)
        }
        delay(10)
        drive.listing = { _, n -> page(video("partial$n"), more = true) }
        scan()
        unchanged(FolderScanStatus.TRUNCATED, null)
        assertEquals(1, state.truncatedFolders)
        drive.listing = { _, n -> page(video("partial"), more = n == 1) }
        scan()
        unchanged(FolderScanStatus.FAILED, Issue.REPEAT)
        drive.listing = { _, n -> if (n == 1) page(video("partial"), more = true) else throw CloudError(Issue.TIMEOUT) }
        scan()
        unchanged(FolderScanStatus.FAILED, Issue.TIMEOUT)
        for (issue in listOf(Issue.MISSING, Issue.BUSY, Issue.RATE_LIMITED)) {
            drive.calls.clear()
            drive.listing = { _, _ -> throw CloudError(issue, 1_000) }
            scan()
            unchanged(FolderScanStatus.FAILED, issue)
            assertEquals(1, state.pendingRetryCount)
            assertEquals(if (issue == Issue.RATE_LIMITED) 3 else 1, drive.calls.size)
        }
    }

    @Test fun depthGuardAndCyclesDoNotClearAnUnvisitedSubtree() = scenario(depth = 1) {
        drive.pages["root"] = page(dir("first"), dir("root"))
        drive.pages["first"] = page(dir("root"), dir("tooDeep"))
        store.folders["tooDeep"] = ScannedFolderEntity("fixture", "root", "tooDeep", "first", "hidden",
            depth = 2, lastCompleteCheckAt = 70)
        store.files["cached"] = MediaFileEntity("fixture", "cached", "root", "tooDeep", "old", 1, 2, 0, 1)
        scan()
        assertEquals(listOf("root", "first"), drive.calls)
        assertEquals(1, state.truncatedFolders)
        assertEquals(2, state.checkedFolders)
        assertEquals(FolderScanStatus.TRUNCATED, store.folders["tooDeep"]?.scanStatus)
        assertEquals(70L, store.folders["tooDeep"]?.lastCompleteCheckAt)
        assertEquals(1, store.files["cached"]?.missingCheckCount)
    }

    @Test fun cancellationMarksOnlyTheInterruptedDirectoryAndClearsState() = scenario {
        drive.pages["root"] = page(video("saved"))
        scan()
        delay(1)
        drive.listing = { _, _ -> awaitCancellation() }
        request(ScanMode.DEEP)
        tasks.runCurrent()
        assertTrue(state.running)
        coordinator.cancelForSession()
        assertEquals(AccountScanState(), state)
        tasks.advanceUntilIdle()
        assertEquals(FolderScanStatus.CANCELLED, store.folders["root"]?.scanStatus)
        assertEquals(100L, store.folders["root"]?.lastCompleteCheckAt)
        assertEquals(0, store.files["saved"]?.missingCheckCount)
        assertEquals(AccountScanState(), state)
    }

    @Test fun duplicateRequestsUpgradeWaitingSourcesAndForegroundStopsNewPages() = scenario {
        store.add("another")
        store.add("waiting")
        store.add("disabled", enabled = false)
        drive.listing = { fid, n ->
            delay(10)
            if (n == 1) page(video(fid), more = true) else page()
        }
        repeat(5) { request(ScanMode.QUICK) }
        tasks.runCurrent()
        assertEquals(2, drive.active)
        request(ScanMode.ROUTINE, setOf("waiting"))
        request(ScanMode.DEEP, setOf("waiting"))
        repeat(3) { request(ScanMode.QUICK) }
        coordinator.withForegroundPriority {
            delay(25)
            assertEquals(0, drive.active)
            assertEquals(2, drive.calls.size)
        }
        tasks.advanceUntilIdle()
        assertEquals(2, drive.peak)
        assertEquals(mapOf("root" to 1L, "another" to 1L, "waiting" to 1L), store.batches)
        assertEquals(ScanMode.DEEP, store.finished.toMap()["waiting"])
        assertEquals(6, drive.calls.size)
        assertTrue(drive.times.drop(2).all { it >= 25 })
        assertEquals(3, state.checkedFolders)
        assertEquals(3, state.discoveredFiles)
    }

    @Test fun twoWideTreesSharePermitsAndQueuedModesCollapseBeforeTheFirstBatch() = scenario {
        store.add("second")
        drive.listing = { fid, _ ->
            delay(10)
            if (fid in store.sources) page(dir("$fid-a"), dir("$fid-b"), dir("$fid-c"))
            else page(video("file-$fid"))
        }
        request(ScanMode.QUICK)
        request(ScanMode.ROUTINE)
        request(ScanMode.DEEP)
        request(ScanMode.QUICK)
        tasks.advanceUntilIdle()
        assertEquals(2, drive.peak)
        assertEquals(mapOf("root" to 1L, "second" to 1L), store.batches)
        assertEquals(listOf(ScanMode.DEEP, ScanMode.DEEP), store.finished.map { it.second })
        assertEquals(8, state.checkedFolders)
        assertEquals(6, state.discoveredFiles)
    }

    @Test fun sharedRateLimitUsesTheLongestDeadlineAcrossWorkersAndOneBudgetPerFolder() = scenario {
        store.add("other")
        val attempts = mutableMapOf<String, Int>()
        drive.listing = { fid, _ ->
            val attempt = (attempts[fid] ?: 0) + 1
            attempts[fid] = attempt
            if (attempt == 1) {
                delay(if (fid == "root") 10 else 20)
                throw CloudError(Issue.RATE_LIMITED, if (fid == "root") 1_000 else 3_000)
            }
            page(video(fid))
        }
        scan()
        assertEquals(listOf(0L, 0L, 3020L, 3020L), drive.times)
        assertEquals(2, state.discoveredFiles)
        assertEquals(0, state.pendingRetryCount)
        drive.calls.clear()
        var call = 0
        drive.listing = { _, n ->
            if (++call == 2) page(video("partial"), more = true)
            else throw CloudError(Issue.RATE_LIMITED, 500)
        }
        scan(keys = setOf("root"))
        assertEquals(4, drive.calls.size)
        assertEquals(Issue.RATE_LIMITED, state.lastIssue)
        assertEquals(1, state.pendingRetryCount)
        assertFalse("partial" in store.files)
        assertEquals(0, store.files["root"]?.missingCheckCount)
    }

    @Test fun pendingSourcesUseGuardedPaginationAndMergeOntoTheRealRootOnlyOnce() = scenario {
        store.add("target", null)
        store.add("hidden", null, enabled = false)
        var limited = true
        drive.listing = { fid, n ->
            when {
                fid == "root" -> page(video("real"))
                fid != "0" -> error("unexpected folder")
                limited -> {
                    limited = false
                    throw CloudError(Issue.RATE_LIMITED, 1500L)
                }
                n == 1 -> page(Entry("0", "target", true), more = true)
                n == 2 -> Page(emptyList(), true, listOf("filtered"))
                else -> page(Entry("root", "target", true))
            }
        }
        scan()
        assertEquals(listOf("0", "0", "0", "0", "root"), drive.calls)
        assertEquals(1500L, drive.times[1])
        assertEquals(setOf("root", "hidden"), store.sources.keys)
        assertEquals(setOf("real"), store.files.keys)
        assertEquals(1, state.checkedFolders)
        store.add("absent", null)
        drive.listing = { _, _ -> page() }
        scan(keys = setOf("absent"))
        assertEquals(Issue.MISSING, state.lastIssue)
        assertNull(store.sources["absent"]?.rootFid)
        assertEquals(setOf("root"), store.batches.keys)
    }

    @Test fun modeUpgradeDuringResolutionFollowsTheCanonicalSourceKey() = scenario {
        store.add("pending", null)
        drive.listing = { fid, _ ->
            delay(10)
            when (fid) {
                "0" -> page(Entry("resolved", "pending", true))
                "resolved" -> page(dir("child"))
                "child" -> page(dir("grandchild"))
                else -> page(video("episode"))
            }
        }
        request(ScanMode.QUICK, setOf("pending"))
        tasks.runCurrent()
        request(ScanMode.DEEP, setOf("pending"))
        tasks.advanceUntilIdle()
        assertEquals(listOf("0", "resolved", "child", "grandchild"), drive.calls)
        assertEquals(listOf("resolved" to ScanMode.DEEP), store.finished)
        assertEquals(setOf("episode"), store.files.keys)
    }

    @Test fun historicalPriorityAndRotationCannotEnterAnExcludedSubtree() = scenario {
        drive.pages["root"] = page(dir("branch"))
        drive.pages["branch"] = page(dir("season"))
        drive.pages["season"] = page(dir("leaf"))
        scan()
        store.priority += "leaf"
        store.excluded += "branch"
        for (mode in ScanMode.entries) {
            drive.calls.clear()
            scan(mode)
            assertEquals(listOf("root"), drive.calls)
        }
    }

    @Test fun configurationExclusionDeletionAndNewerBatchAllRejectInFlightResults() = scenario {
        val source = store.sources.getValue("root")
        val changes = listOf<() -> Unit>(
            { store.sources["root"] = source.copy(configVersion = 2) },
            { store.sources["root"] = source.copy(enabled = false) },
            { store.sources.remove("root") },
            { store.excluded += "root" },
            { store.batches["root"] = 100 }
        )
        for (change in changes) {
            store.sources["root"] = source
            store.excluded.clear()
            drive.listing = { _, _ -> delay(10); page(video("late")) }
            request(ScanMode.DEEP)
            tasks.runCurrent()
            assertEquals(1, drive.active)
            change()
            tasks.advanceUntilIdle()
        }
        assertEquals(changes.size, store.rejected)
        assertTrue(store.folders.isEmpty() && store.files.isEmpty() && snapshots.isEmpty())
        assertTrue(store.finished.isEmpty())
    }

    @Test fun sessionChangeDropsLateResponsesAndOldCancellationCannotResetTheNextRun() = scenario {
        val previous = store.active
        drive.listing = { _, _ -> withContext(NonCancellable) { delay(50); page(video("late")) } }
        request(ScanMode.DEEP)
        tasks.runCurrent()
        store.active = SessionScope(previous.account, previous.generation + 1)
        drive.listing = { _, _ -> delay(100); page(video("current")) }
        request(ScanMode.QUICK)
        coordinator.requestScan(previous, drive, ScanMode.DEEP)
        tasks.advanceTimeBy(60)
        assertTrue(state.running)
        assertTrue(store.files.isEmpty() && store.folders.isEmpty())
        tasks.advanceUntilIdle()
        assertEquals(setOf("current"), store.files.keys)
        assertEquals(ScanMode.QUICK, state.mode)
        assertEquals(1, snapshots.size)
        assertSame(store.active, snapshots.single().scope)

        request(ScanMode.DEEP)
        tasks.runCurrent()
        store.active = SessionScope(AccountKey("next"), previous.generation + 2)
        tasks.advanceUntilIdle()
        assertEquals(AccountScanState(), state)
        assertEquals(1, snapshots.size)
        assertEquals(1, store.finished.size)
    }

    @Test fun detachedTreeStopsBeingPolledAndCrossParentMoveReclaimsIt() = scenario {
        drive.pages["root"] = page(dir("a"), dir("b"))
        drive.pages["a"] = page(video("v"))
        drive.pages["b"] = page()
        scan()
        // Folder 'a' leaves root -> marked DETACHED and never polled on subsequent ROUTINE scans.
        drive.pages["root"] = page(dir("b"))
        repeat(2) { scan() }
        drive.calls.clear()
        scan(ScanMode.ROUTINE)
        assertFalse("detached folder should not be polled: ${drive.calls}", "a" in drive.calls)

        // Folder 'a' reappears under 'b' -> reclaimed cleanly with its video intact.
        drive.pages["b"] = page(dir("a"))
        drive.calls.clear()
        scan()
        assertTrue("a" in drive.calls)
        assertEquals("b", store.folders["a"]?.parentFid)
        assertEquals(FolderScanStatus.COMPLETE, store.folders["a"]?.scanStatus)
        assertTrue("v" in store.files)
    }

    @Test fun moveToFailedBranchDefersPruningUntilBranchRecovers() = scenario {
        drive.pages["root"] = page(dir("a"), dir("b"))
        drive.pages["a"] = page(video("v"))
        drive.pages["b"] = page()
        scan()
        store.workFiles += "v"

        // Move 'v' from 'a' to 'b', while 'b' fails with NETWORK for two consecutive deep scans.
        drive.pages["a"] = page()
        drive.listing = { fid, _ ->
            if (fid == "b") throw CloudError(Issue.NETWORK)
            drive.pages[fid] ?: page()
        }
        repeat(2) { scan() }
        assertTrue("work_file link must survive while another branch failed", "v" in store.workFiles)
        assertTrue("media_file must survive while another branch failed", "v" in store.files)

        // Once 'b' recovers with 'v', ownership transfers cleanly and missingCount resets to 0.
        drive.pages["b"] = page(video("v"))
        drive.listing = { fid, _ -> drive.pages[fid] ?: page() }
        scan()
        assertEquals("b", store.files["v"]?.parentFolderFid)
        assertEquals(0, store.files["v"]?.missingCheckCount)
        assertTrue("v" in store.workFiles)
    }

    @Test fun deepScanAfterConfigVersionBumpDuringActiveDeepScanIsNotSwallowed() = scenario {
        drive.pages["root"] = page(dir("a"))
        drive.pages["a"] = page(video("v"))
        var bumped = false
        drive.listing = { fid, _ ->
            if (fid == "a" && !bumped) {
                bumped = true
                val cur = store.sources.getValue("root")
                store.sources["root"] = cur.copy(modeHint = MediaType.TV, configVersion = cur.configVersion + 1)
                request(ScanMode.DEEP, setOf("root"))
            }
            drive.pages[fid] ?: page()
        }
        scan(ScanMode.DEEP)
        assertEquals(2L, store.sources.getValue("root").configVersion)
        assertEquals(1, store.finished.size)
        assertEquals("v", store.files["v"]?.fileFid)
    }
}
