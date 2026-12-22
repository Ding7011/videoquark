package com.quarkmedia.player

import android.database.sqlite.SQLiteException
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.quarkmedia.player.data.local.*
import com.quarkmedia.player.data.local.MediaType.MOVIE
import com.quarkmedia.player.data.local.MediaType.TV
import com.quarkmedia.player.domain.AccountKey
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.produceIn
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MediaDatabaseTest {
    private lateinit var db: MediaDatabase
    private lateinit var store: AccountStore
    private val accountA = AccountKey("fixture-a")
    private val accountB = AccountKey("fixture-b")

    @Before
    fun open() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), MediaDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        store = AccountStore(db)
    }

    @After
    fun close() = db.close()

    private fun scenario(block: suspend CoroutineScope.() -> Unit) = runBlocking {
        withTimeout(15_000, block)
    }

    private fun item(fid: String, title: String = fid, rawName: String = title, updatedAt: Long = 1) =
        LibraryItemEntity(
            accountId = "", mediaType = TV, dirFid = "dir", fid = fid, title = title, rawName = rawName,
            folder = true, fileType = 0, sizeBytes = 0, updatedAt = updatedAt, syncBatchId = 0
        )

    private suspend fun index(
        scope: SessionScope, vararg items: LibraryItemEntity, mediaType: String = TV, dir: String = "dir"
    ): Long {
        val batch = requireNotNull(store.beginSyncBatch(scope, mediaType, dir, 10))
        assertTrue(store.upsertLibraryItems(scope, mediaType, dir, batch, items.toList()))
        return batch
    }

    private suspend fun seed(scope: SessionScope): Long {
        assertTrue(store.saveDirectoryNames(scope, "剧集甲", "电影甲"))
        assertTrue(store.saveDirectoryFid(scope, TV, "dir"))
        assertTrue(store.saveDirectoryFid(scope, MOVIE, "movies"))
        assertTrue(store.saveProgress(scope, TV, "show", "file", 12_345, 98_765, false, "high", 20))
        return index(scope, item("show", "片名甲"))
    }

    private suspend fun assertHidden(scope: SessionScope) {
        assertEquals(AccountPrefEntity(""), store.loadPreferences(scope))
        assertTrue(store.listLibrary(scope, TV, "dir").isEmpty())
        assertTrue(store.observeLibrary(scope, TV, "dir").first().isEmpty())
        assertTrue(store.searchLibrary(scope, TV, "片名").isEmpty())
        assertNull(store.getProgress(scope, TV, "show", "file"))
        assertNull(store.latestForContainer(scope, TV, "show"))
        assertNull(store.latestUnfinished(scope, TV))
        assertNull(store.observeLatestUnfinished(scope, TV).first())
    }

    private suspend fun assertWritesRejected(scope: SessionScope, batch: Long) {
        assertFalse(store.saveDirectoryNames(scope, "late", "late"))
        assertFalse(store.saveDirectoryFid(scope, TV, "late"))
        assertNull(store.beginSyncBatch(scope, TV, "dir", 30))
        assertFalse(store.upsertLibraryItems(scope, TV, "dir", batch, listOf(item("late"))))
        assertFalse(store.updateActualEpisodeCount(scope, TV, "dir", "show", 5))
        assertFalse(store.updateTmdbMetadata(
            scope, TV, "dir", "show", "42", 1, null, null, null, null, true, 30, "hash"
        ))
        assertFalse(store.completeSyncBatchAndPrune(scope, TV, "dir", batch, true, 30))
        assertFalse(store.saveProgress(scope, TV, "show", "file", 1, 2, true, "low", 30))
        assertFalse(store.clearWatchHistory(scope))
    }

    @Test
    fun accountsRemainIsolatedAndRestoreOnLogin() = scenario {
        val a = store.activate(accountA)
        seed(a)
        val preferences = store.loadPreferences(a)
        val library = store.listLibrary(a, TV, "dir")
        val progress = requireNotNull(store.latestUnfinished(a, TV))
        assertEquals("剧集甲", preferences.tvDirName)
        assertEquals("电影甲", preferences.movieDirName)
        assertEquals("dir", preferences.tvDirFid)
        assertEquals("movies", preferences.movieDirFid)
        assertEquals("片名甲", library.single().title)
        assertEquals(12_345L, progress.positionMs)
        assertEquals(98_765L, progress.durationMs)
        assertEquals("high", progress.preferredQuality)

        store.deactivate()
        val b = store.activate(accountB)
        assertEquals("电视剧", store.loadPreferences(b).tvDirName)
        assertEquals("电影", store.loadPreferences(b).movieDirName)
        assertNull(store.loadPreferences(b).tvDirFid)
        assertTrue(store.listLibrary(b, TV, "dir").isEmpty())
        assertTrue(store.searchLibrary(b, TV, "片名").isEmpty())
        assertNull(store.getProgress(b, TV, "show", "file"))
        assertNull(store.latestUnfinished(b, TV))
        assertTrue(store.saveDirectoryNames(b, "剧集乙", "电影乙"))
        index(b, item("show", "片名乙"))
        assertTrue(store.saveProgress(b, TV, "show", "file", 7_891, 80_000, false, "low", 40))
        assertEquals("片名乙", store.searchLibrary(b, TV, "片名").single().title)
        assertEquals("low", store.latestUnfinished(b, TV)?.preferredQuality)

        store.deactivate()
        val again = store.activate(accountA)
        assertEquals(preferences, store.loadPreferences(again))
        assertEquals(library, store.observeLibrary(again, TV, "dir").first())
        assertEquals(library, store.searchLibrary(again, TV, "片名"))
        assertEquals(progress, store.getProgress(again, TV, "show", "file"))
        assertEquals(progress, store.latestForContainer(again, TV, "show"))
        assertEquals(progress, store.observeLatestUnfinished(again, TV).first())
    }

    @Test
    fun logoutClearsObserversAndRejectsOldGenerationEvenAfterRelogin() = scenario {
        val old = store.activate(accountA)
        val batch = seed(old)
        val library = store.observeLibrary(old, TV, "dir").produceIn(this)
        val progress = store.observeLatestUnfinished(old, TV).produceIn(this)
        assertEquals("show", library.receive().single().fid)
        assertNotNull(progress.receive())
        store.deactivate()
        assertNull(store.activeScope.value)
        assertTrue(library.receive().isEmpty())
        assertNull(progress.receive())
        library.cancel()
        progress.cancel()
        assertHidden(old)
        assertWritesRejected(old, batch)

        val b = store.activate(accountB)
        assertHidden(old)
        assertWritesRejected(old, batch)
        assertTrue(store.listLibrary(b, TV, "dir").isEmpty())
        assertNull(store.latestUnfinished(b, TV))

        val again = store.activate(accountA)
        assertFalse(old.matches(again))
        assertHidden(old)
        assertWritesRejected(old, batch)
        assertEquals("剧集甲", store.loadPreferences(again).tvDirName)
        assertEquals("片名甲", store.listLibrary(again, TV, "dir").single().title)
        assertEquals(12_345L, store.latestUnfinished(again, TV)?.positionMs)
        assertFalse(requireNotNull(db.syncMetaDao().get(accountA.storageId(), TV, "dir")).lastReachEnd)
    }

    @Test
    fun queuedTransactionRechecksSessionAfterAcquiringWriter() = scenario {
        val old = store.activate(accountA)
        seed(old)
        val batch = requireNotNull(store.beginSyncBatch(old, TV, "dir", 50))
        val acquired = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        launch {
            db.withTransaction {
                acquired.complete(Unit)
                release.await()
            }
        }
        acquired.await()
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            store.completeSyncBatchAndPrune(old, TV, "dir", batch, true, 60)
        }
        store.deactivate()
        val again = store.activate(accountA)
        release.complete(Unit)
        assertFalse(pending.await())
        assertEquals("show", store.listLibrary(again, TV, "dir").single().fid)
        assertFalse(requireNotNull(db.syncMetaDao().get(accountA.storageId(), TV, "dir")).lastReachEnd)
    }

    @Test
    fun guestCannotSeeOrMutatePersistentState() = scenario {
        val batch = seed(store.activate(accountA))
        val guest = store.activate(null)
        assertFalse(guest.persistent)
        assertTrue(store.isCurrent(guest))
        assertHidden(guest)
        assertWritesRejected(guest, batch)
        assertNull(db.accountPrefDao().get(""))
        assertNull(db.syncMetaDao().get("", TV, "dir"))
        assertTrue(db.libraryDao().listItems("", TV, "dir").isEmpty())
        assertTrue(db.watchProgressDao().listForAccount("").isEmpty())
        val again = store.activate(accountA)
        assertEquals("剧集甲", store.loadPreferences(again).tvDirName)
        assertEquals("show", store.listLibrary(again, TV, "dir").single().fid)
        assertEquals(12_345L, store.latestUnfinished(again, TV)?.positionMs)
    }

    @Test
    fun onlyLatestCompleteBatchPrunesItsOwnDirectoryAndKeepsProgress() = scenario {
        val b = store.activate(accountB)
        index(b, item("other-account"))
        val a = store.activate(accountA)
        val first = seed(a)
        val original = store.getProgress(a, TV, "show", "file")
        assertNotNull(original)
        index(a, item("other-dir"), dir = "second")
        index(a, item("movie"), mediaType = MOVIE)
        assertFalse(store.completeSyncBatchAndPrune(a, TV, "missing", first, true, 20))

        val second = index(a, item("new", updatedAt = 2))
        assertEquals(first + 1, second)
        assertFalse(store.completeSyncBatchAndPrune(a, TV, "dir", second, false, 30))
        assertEquals(listOf("new", "show"), store.listLibrary(a, TV, "dir").map { it.fid })
        assertFalse(store.upsertLibraryItems(a, TV, "dir", first, listOf(item("new", "late"))))
        assertFalse(store.completeSyncBatchAndPrune(a, TV, "dir", first, true, 40))
        assertEquals(listOf("new", "片名甲"), store.listLibrary(a, TV, "dir").map { it.title })
        val meta = requireNotNull(db.syncMetaDao().get(accountA.storageId(), TV, "dir"))
        assertEquals(second, meta.latestSyncBatchId)
        assertFalse(meta.lastReachEnd)

        assertTrue(store.completeSyncBatchAndPrune(a, TV, "dir", second, true, 50))
        assertEquals(meta.copy(lastSyncedAt = 50, lastReachEnd = true),
            db.syncMetaDao().get(accountA.storageId(), TV, "dir"))
        assertEquals("new", store.listLibrary(a, TV, "dir").single().fid)
        assertEquals("other-dir", store.listLibrary(a, TV, "second").single().fid)
        assertEquals("movie", store.listLibrary(a, MOVIE, "dir").single().fid)
        assertEquals(original, store.getProgress(a, TV, "show", "file"))
        assertEquals("other-account", store.listLibrary(store.activate(accountB), TV, "dir").single().fid)
    }

    @Test
    fun failedDeleteRollsBackCompletionAndAllowsRetry() = scenario {
        val a = store.activate(accountA)
        seed(a)
        val batch = requireNotNull(store.beginSyncBatch(a, TV, "dir", 50))
        val before = db.syncMetaDao().get(accountA.storageId(), TV, "dir")
        val sqlite = db.openHelper.writableDatabase
        sqlite.execSQL("""
            CREATE TRIGGER reject_prune BEFORE DELETE ON library_items
            BEGIN SELECT RAISE(ABORT, 'prune failed'); END
        """)
        try {
            store.completeSyncBatchAndPrune(a, TV, "dir", batch, true, 60)
            fail("Expected the SQLite trigger to abort pruning")
        } catch (_: SQLiteException) {
            assertEquals(before, db.syncMetaDao().get(accountA.storageId(), TV, "dir"))
            assertEquals("show", store.listLibrary(a, TV, "dir").single().fid)
        } finally {
            sqlite.execSQL("DROP TRIGGER reject_prune")
        }
        assertTrue(store.completeSyncBatchAndPrune(a, TV, "dir", batch, true, 70))
        assertTrue(store.listLibrary(a, TV, "dir").isEmpty())
        assertNotNull(store.getProgress(a, TV, "show", "file"))
    }

    @Test
    fun clearHistoryPreservesPreferencesLibraryAndOtherAccount() = scenario {
        val b = store.activate(accountB)
        assertTrue(store.saveProgress(b, TV, "show", "file", 99, 100, false, "low", 40))
        val other = store.latestUnfinished(b, TV)
        assertNotNull(other)
        val a = store.activate(accountA)
        seed(a)
        assertTrue(store.saveProgress(a, MOVIE, "show", "file", 100, 100, true, "2k", 50))
        val prefs = store.loadPreferences(a)
        assertEquals(2, db.watchProgressDao().listForAccount(accountA.storageId()).size)
        assertTrue(store.clearWatchHistory(a))
        assertTrue(db.watchProgressDao().listForAccount(accountA.storageId()).isEmpty())
        assertNull(store.latestUnfinished(a, TV))
        assertEquals(prefs, store.loadPreferences(a))
        assertEquals("show", store.listLibrary(a, TV, "dir").single().fid)
        assertEquals(other, store.latestUnfinished(store.activate(accountB), TV))
    }

    @Test
    fun fileQualityAndProgressAreIndependentAndSearchUsesLiteralCharacters() = scenario {
        index(store.activate(accountB), item("other", "100%_\\"))
        val a = store.activate(accountA)
        index(a, item("movie", "100%_\\"), mediaType = MOVIE)
        index(a,
            item("b", "100%"), item("a", "title", "ep_01.mkv"),
            item("c", "plain", "path\\file", 2), item("d", "100x", "epX01.mkv")
        )
        assertEquals(listOf("c", "a", "b", "d"), store.listLibrary(a, TV, "dir").map { it.fid })
        assertEquals("b", store.searchLibrary(a, TV, "%").single().fid)
        assertEquals("a", store.searchLibrary(a, TV, "_").single().fid)
        assertEquals("c", store.searchLibrary(a, TV, "\\").single().fid)
        assertEquals(listOf("a", "d"), store.searchLibrary(a, TV, "ep").map { it.fid })

        assertTrue(store.saveProgress(a, TV, "show", "one", 1_001, 9_999, false, "high", 10))
        assertTrue(store.saveProgress(a, TV, "show", "two", 2_002, 8_888, false, "2k", 20))
        val one = requireNotNull(store.getProgress(a, TV, "show", "one"))
        val two = requireNotNull(store.getProgress(a, TV, "show", "two"))
        assertEquals(1_001L, one.positionMs)
        assertEquals("high", one.preferredQuality)
        assertEquals(2_002L, two.positionMs)
        assertEquals("2k", two.preferredQuality)
        assertEquals(two, store.latestForContainer(a, TV, "show"))
        assertTrue(store.saveProgress(a, TV, "show", "two", 8_888, 8_888, true, "2k", 30))
        assertTrue(store.saveProgress(a, TV, "show", "three", 0, 10, false, null, 40))
        assertEquals("three", store.latestForContainer(a, TV, "show")?.fileFid)
        assertEquals(one, store.latestUnfinished(a, TV))
        assertEquals(one, store.observeLatestUnfinished(a, TV).first())
    }

    @Test
    fun metadataPreservesCandidateCountAndDirectoryRenameInvalidatesOldPages() = scenario {
        val a = store.activate(accountA)
        val batch = seed(a)
        assertTrue(store.updateActualEpisodeCount(a, TV, "dir", "show", 3))
        assertTrue(store.updateTmdbMetadata(
            a, TV, "dir", "show", "42", 2, null, "2025", "8.5", "overview", true, 80, "hash"
        ))
        val updated = store.listLibrary(a, TV, "dir").single()
        assertEquals(3, updated.actualEpisodeCount)
        assertEquals("42", updated.tmdbId)
        assertEquals(2, updated.seasonNumber)
        assertEquals(batch, updated.syncBatchId)
        assertTrue(store.saveDirectoryNames(a, "新剧集", "电影甲"))
        val prefs = store.loadPreferences(a)
        assertNull(prefs.tvDirFid)
        assertEquals("movies", prefs.movieDirFid)
        assertFalse(store.upsertLibraryItems(a, TV, "dir", batch, listOf(item("late"))))
        assertTrue(store.searchLibrary(a, TV, "片名").isEmpty())
        assertNotNull(store.latestUnfinished(a, TV))
    }
}
