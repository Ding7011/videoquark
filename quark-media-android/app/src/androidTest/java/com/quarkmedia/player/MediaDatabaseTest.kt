package com.quarkmedia.player

import android.database.sqlite.SQLiteException
import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.quarkmedia.player.data.local.*
import com.quarkmedia.player.data.local.MediaType.MOVIE
import com.quarkmedia.player.data.local.MediaType.TV
import com.quarkmedia.player.domain.*
import com.quarkmedia.player.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.produceIn
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.rules.TemporaryFolder
import java.io.File

@RunWith(AndroidJUnit4::class)
class MediaDatabaseTest {
    private lateinit var db: MediaDatabase
    private lateinit var store: AccountStore
    private val accountA = AccountKey("fixture-a")
    private val accountB = AccountKey("fixture-b")

    @Before
    fun open() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), MediaDatabase::class.java)
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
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

    @get:Rule
    val migration = MigrationTestHelper(InstrumentationRegistry.getInstrumentation(), MediaDatabase::class.java)

    private val migrationName = "room-migration-test.db"
    private val id = accountA.storageId()

    private fun reopen(): SessionScope {
        db.close()
        db = Room.databaseBuilder(ApplicationProvider.getApplicationContext(), MediaDatabase::class.java, migrationName)
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
            .allowMainThreadQueries()
            .build()
        store = AccountStore(db)
        return store.activate(accountA)
    }

    private fun migrate(seed: SupportSQLiteDatabase.() -> Unit): SessionScope {
        migration.createDatabase(migrationName, 1).use { it.seed() }
        migration.runMigrationsAndValidate(migrationName, 2, true, MIGRATION_1_2).close()
        migration.runMigrationsAndValidate(migrationName, 4, true, MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4).close()
        return reopen()
    }

    @Test fun migrateFromV2PreservesProgressWithoutGuessingAnAccount() = scenario {
        migration.createDatabase(migrationName, 2).use { it.legacyProgress() }
        migration.runMigrationsAndValidate(migrationName, 4, true, MIGRATION_2_3, MIGRATION_3_4).close()
        val scope = reopen()
        assertTrue(store.listSavedAccounts().isEmpty())
        assertNotNull(store.getProgress(scope, TV, "show", "episode"))
    }

    @Test fun migrateFromV3PreservesUnknownSeasonAndDefaults() = scenario {
        migration.createDatabase(migrationName, 3).use {
            it.execSQL("INSERT INTO account_prefs (accountId, tvDirName, movieDirName) VALUES (?, 'TV', 'Films')", arrayOf(id))
            it.execSQL("""
                INSERT INTO library_items (accountId, mediaType, dirFid, fid, title, rawName, folder, fileType,
                    sizeBytes, updatedAt, syncBatchId, seasonNumber, tmdbMatched, tmdbCheckedAt, sourceNameHash,
                    workId, sourceKey, parentPath, recognitionName, genreIds, regionCodes, tmdbStatus,
                    metaEnrichStatus, metaCheckedAt, classificationSource, groupingLocked)
                VALUES (?, 'tv', 'dir', 'file', 'show', 'show', 0, 1, 42, 1, 1, 1, 0, 0, '',
                    'work', 'src', '', 'show', '', '', 'PENDING', 'PENDING', 0, 'AUTO_RULE', 0)
            """, arrayOf(id))
        }
        migration.runMigrationsAndValidate(migrationName, 4, true, MIGRATION_3_4).close()
        val scope = reopen()
        val row = db.libraryDao().byWorkIds(id, listOf("work")).single()
        assertEquals(1, row.seasonNumber)
        assertEquals(WorkGroupingHints(), row.toGroupingHints())
        assertEquals(CollectionLookupStatus.PENDING, row.collectionLookupStatus)
        assertTrue(store.loadPreferences(scope).groupMultiSeasonTv)
        assertTrue(store.loadPreferences(scope).groupMovieCollections)
        assertTrue(store.setGroupMultiSeasonTv(scope, false))
        assertTrue(store.setGroupMovieCollections(scope, false))
        val reopened = reopen()
        val saved = store.loadPreferences(reopened)
        assertFalse(saved.groupMultiSeasonTv)
        assertFalse(saved.groupMovieCollections)
    }

    private val businessTables = listOf(
        "account_prefs", "media_sources", "excluded_folders", "scanned_folders", "media_files",
        "library_items", "work_files", "watch_progress", "sync_meta", "source_sync_meta", "media_collections"
    )

    private fun rows(table: String, account: AccountKey) = db.openHelper.readableDatabase.query(
        "SELECT * FROM $table WHERE accountId = ? ORDER BY rowid", arrayOf(account.storageId())
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) add(List(cursor.columnCount) { cursor.getString(it) })
        }
    }

    private suspend fun seedAll(account: AccountKey) {
        val key = account.storageId()
        seed(store.activate(account))
        db.mediaCollectionDao().upsert(MediaCollectionEntity(key, "tmdb:1", CollectionSourceType.TMDB, "Films"))
        db.mediaSourceDao().apply {
            upsert(MediaSourceEntity(key, "source", "root", "root", "root"))
            upsertExcludedFolder(ExcludedFolderEntity(key, "hidden", "source", "hidden"))
            upsertScannedFolder(ScannedFolderEntity(key, "source", "folder", "root", "folder"))
            upsertScanMeta(SourceSyncMetaEntity(key, "source", 2))
        }
        db.workFileDao().upsertFile(MediaFileEntity(key, "file", "source", "folder", "name", 1, 2, 3))
        db.workFileDao().upsert(WorkFileEntity(key, "show", "file", WorkFileRole.EPISODE))
        store.commitAccountSession(AccountProfile(account), 1, true, 10)
        for (table in businessTables) assertTrue(table, rows(table, account).isNotEmpty())
    }

    @Test fun purgeOnlyRequestedAccountAcrossAllTwelveTables() = scenario {
        seedAll(accountA)
        seedAll(accountB)
        val tables = businessTables + "saved_accounts"
        val before = tables.associateWith { rows(it, accountB) }
        store.removeSavedAccount(id, clearLocalData = true)
        for (table in tables) {
            assertEquals(table, 0, rows(table, accountA).size)
            assertEquals(table, before[table], rows(table, accountB))
        }
    }

    @Test fun defaultRemovalKeepsDataAndLateUpdatesCannotResurrectAccount() = scenario {
        seedAll(accountA)
        val before = businessTables.associateWith { rows(it, accountA) }
        store.removeSavedAccount(id, clearLocalData = false)
        assertFalse(store.refreshExistingAccountProfile(id, "late", null, null, 30))
        assertFalse(store.markAccountStatusIfPresent(id, AccountSessionStatus.EXPIRED))
        assertNull(store.getSavedAccount(id))
        for (table in businessTables) assertEquals(table, before[table], rows(table, accountA))
        store.commitAccountSession(AccountProfile(accountA), 1, true, 40)
        assertNotNull(store.getProgress(store.activate(accountA), TV, "show", "file"))
    }

    @Test fun accountSelectionAndRenewalPreserveAliasAndStableNames() = scenario {
        store.commitAccountSession(AccountProfile(accountA), 1, true, 10)
        store.updateAccountAlias(id, "  " + "a".repeat(25))
        store.commitAccountSession(AccountProfile(accountB), 1, true, 20)
        store.commitAccountSession(AccountProfile(accountA), 2, false, 30)
        val accounts = store.observeSavedAccounts().first()
        assertEquals(listOf(true, false), accounts.map { it.isActive })
        assertEquals(listOf("夸克账号 2", "夸克账号 1"), accounts.map { it.displayName })
        assertEquals("a".repeat(24), accounts.last().alias)
        assertEquals(10L, accounts.last().addedAt)
        assertEquals(2L, accounts.last().credentialVersion)
        assertTrue(store.setActiveAccount(id, 40))
        assertFalse(store.setActiveAccount("absent", 50))
        assertEquals(id, store.listSavedAccounts().single { it.isActive }.accountId)
        assertNull(store.activeScope.value)
    }

    @get:Rule val vaultFolder = TemporaryFolder()

    @Test fun keystoreMigrationRejectsSwappedSlotsAndDoesNotReimportAfterRemoval() = scenario {
        val vault = SecretVault(vaultFolder.root)
        vault.save(listOf(StoredCookie("fixture", "old", "pan.quark.cn", "/", Long.MAX_VALUE, true, true, true)))
        val legacy = File(vaultFolder.root, "session_cookies.bin").readBytes()
        assertTrue(vault.migrateLegacySingleSlot(store, 10) { sandbox ->
            assertEquals("old", sandbox.snapshot().single().value)
            AccountProfile(accountA)
        })
        assertEquals(1L, store.getSavedAccount(id)?.credentialVersion)
        val first = File(vaultFolder.root, "sessions").listFiles()!!.single()
        val second = File(first.parentFile, first.name.replace("_v1.bin", "_v2.bin"))
        first.copyTo(second)
        assertSame(CookieLoadResult.CorruptedSlot, vault.loadAccountCookies(id, 2))
        assertTrue(vault.loadAccountCookies(id, 1) is CookieLoadResult.Loaded)
        File(vaultFolder.root, "session_cookies.bin").writeBytes(legacy)
        store.removeSavedAccount(id, true)
        vault.cleanupAccountSlots(id)
        assertFalse(SecretVault(vaultFolder.root).migrateLegacySingleSlot(store, 20) { error("reimport") })
        assertTrue(store.listSavedAccounts().isEmpty())
    }

    private fun SupportSQLiteDatabase.prefs(tv: String?, movie: String?) {
        execSQL("INSERT INTO account_prefs VALUES (?, '剧集甲', '电影甲', ?, ?)", arrayOf(id, tv, movie))
    }

    private fun SupportSQLiteDatabase.legacyItem(
        type: String, dir: String, fid: String, folder: Boolean = false, updated: Long = 1,
        matched: Boolean = false, poster: String? = null, checked: Long = 0, account: String = id
    ) {
        execSQL("""
            INSERT INTO library_items (
                accountId, mediaType, dirFid, fid, title, rawName, folder, fileType, sizeBytes,
                updatedAt, actualEpisodeCount, syncBatchId, tmdbId, seasonNumber, posterUrl, year,
                rating, overview, tmdbMatched, tmdbCheckedAt, sourceNameHash
            ) VALUES (?, ?, ?, ?, 'title', ?, ?, ?, 42, ?, 5, 7, '23', 2, ?, '2025', '8.5', 'summary', ?, ?, 'hash')
        """, arrayOf<Any?>(account, type, dir, fid, "name-$type", if (folder) 1 else 0, if (folder) 0 else 1,
            updated, poster, if (matched) 1 else 0, checked))
    }

    private fun SupportSQLiteDatabase.legacyProgress(account: String = id, file: String = "episode") {
        execSQL("INSERT INTO watch_progress VALUES (?, 'tv', 'show', ?, 70, 100, 0, 'high', 20)",
            arrayOf(account, file))
    }

    private fun scalar(sql: String): String = db.openHelper.readableDatabase.query(sql).use {
        assertTrue(it.moveToFirst())
        it.getString(0)
    }

    @Test
    fun distinctRootsPreserveV1ColumnsAndMapAllMetadataStates() = scenario {
        val scope = migrate {
            prefs("series", "films")
            legacyItem(TV, "series", "show", folder = true, matched = true, poster = "poster", checked = 11)
            legacyItem(MOVIE, "films", "matched", matched = true, checked = 12)
            legacyItem(MOVIE, "films", "checked", checked = 13)
            legacyItem(MOVIE, "films", "pending")
        }
        assertEquals(AccountPrefEntity(id, "剧集甲", "电影甲", "series", "films", sourcesMigrated = true),
            store.loadPreferences(scope))
        val sources = store.listMediaSources(scope).associateBy { it.sourceKey }
        assertEquals(setOf("fid:series", "fid:films"), sources.keys)
        assertEquals(TV, sources.getValue("fid:series").modeHint)
        assertEquals(MOVIE, sources.getValue("fid:films").modeHint)
        assertTrue(sources.values.all { it.enabled && it.onlineMetadataEnabled && it.configVersion == 1L })
        val show = store.listLibrary(scope, TV, "series").single()
        assertEquals(LibraryItemEntity(
            id, TV, "series", "show", "title", "name-tv", true, 0, 42, 1, 5, 7, "23", 2,
            "poster", "2025", "8.5", "summary", true, 11, "hash", workId = "v1:tv:series:show",
            sourceKey = "fid:series", primaryFolderFid = "show", legacyFid = "show", tmdbStatus = "MATCHED"
        ), show)
        val movies = store.listLibrary(scope, MOVIE, "films").associateBy { it.fid }
        assertEquals("MATCHED_NO_POSTER", movies.getValue("matched").tmdbStatus)
        assertEquals("NO_MATCH", movies.getValue("checked").tmdbStatus)
        assertEquals("PENDING", movies.getValue("pending").tmdbStatus)
        assertTrue(movies.values.all { it.primaryFolderFid == "films" && it.legacyFid == it.fid })
        assertEquals("3", scalar("SELECT COUNT(*) FROM media_files"))
        assertEquals("3", scalar("SELECT COUNT(*) FROM work_files WHERE role = 'FEATURE'"))
    }

    @Test
    fun sameRootRetainsBothShelvesAndDeterministicallyLinksEachFileOnce() = scenario {
        val scope = migrate {
            prefs("both", "both")
            for (type in listOf(TV, MOVIE)) {
                legacyItem(type, "both", "newer", updated = if (type == TV) 5 else 2)
                legacyItem(type, "both", "tie")
                legacyItem(type, "both", "show", folder = true)
            }
            legacyProgress(file = "newer")
        }
        val source = store.listMediaSources(scope).single()
        assertEquals("fid:both", source.sourceKey)
        assertEquals(SourceModeHint.AUTO, source.modeHint)
        val works = listOf(TV, MOVIE).flatMap { store.listLibrary(scope, it, "both") }
        assertEquals(6, works.map { it.workId }.distinct().size)
        assertTrue(works.all { it.sourceKey == source.sourceKey })
        assertEquals("2", scalar("SELECT COUNT(*) FROM work_files"))
        assertEquals("2", scalar("SELECT COUNT(*) FROM media_files"))
        assertEquals("name-tv", scalar("SELECT rawName FROM media_files WHERE fileFid = 'newer'"))
        assertEquals("v1:tv:both:newer", db.workFileDao().owner(id, "newer")?.workId)
        assertEquals("v1:movie:both:tie", db.workFileDao().owner(id, "tie")?.workId)
        assertEquals("v1:tv:both:newer", store.resolveHomeResume(scope, TV)?.work?.workId)
        assertNull(store.resolveHomeResume(scope, MOVIE))
    }

    @Test
    fun missingSideStaysPendingUntilARealFolderIsResolved() = scenario {
        val scope = migrate { prefs("series", "") }
        val sources = store.listMediaSources(scope)
        val movie = sources.single { it.modeHint == MOVIE }
        assertEquals(MediaSourceEntity(id, "pending:movie", null, "电影甲", "电影甲", modeHint = MOVIE), movie)
        assertEquals("series", sources.single { it.modeHint == TV }.rootFid)
        assertFalse(store.resolvePendingSource(scope, movie.sourceKey, "0"))
        assertFalse(store.resolvePendingSource(scope, movie.sourceKey, " "))
        assertTrue(store.resolvePendingSource(scope, movie.sourceKey, "films"))
        assertEquals("fid:films", store.listMediaSources(scope).single { it.rootFid == "films" }.sourceKey)
    }

    @Test
    fun doublePendingCollisionMovesReferencesAtomicallyAndKeepsManualSettings() = scenario {
        val scope = migrate { prefs(null, null) }
        assertEquals(2, store.listMediaSources(scope).count { it.rootFid == null })
        assertTrue(store.resolvePendingSource(scope, "pending:tv", "root"))
        val dao = db.mediaSourceDao()
        val target = "fid:root"
        val old = "pending:movie"
        val resolved = requireNotNull(dao.get(id, target))
        assertTrue(store.upsertMediaSource(scope, resolved.copy(displayName = "custom", modeHint = MOVIE, enabled = false)))
        assertTrue(store.setSourceOnlineMetadataEnabled(scope, target, false))
        val manual = requireNotNull(dao.get(id, target))
        assertEquals(resolved.configVersion + 2, manual.configVersion)
        assertFalse(manual.onlineMetadataEnabled)
        assertFalse(store.upsertMediaSource(scope, manual.copy(sourceKey = "duplicate")))

        val work = item("show").copy(accountId = id, sourceKey = old)
        db.libraryDao().upsertAll(listOf(work))
        db.workFileDao().upsertFile(MediaFileEntity(id, "file", old, "folder", "name", 1, 2, 3))
        dao.upsertExcludedFolder(ExcludedFolderEntity(id, "hidden", old, "hidden"))
        dao.upsertScannedFolder(ScannedFolderEntity(id, old, "folder", "root", "folder"))
        dao.upsertScannedFolder(ScannedFolderEntity(id, old, "same", "root", "pending"))
        dao.upsertScannedFolder(ScannedFolderEntity(id, target, "same", "root", "existing"))
        val sqlite = db.openHelper.writableDatabase
        sqlite.execSQL("""
            CREATE TRIGGER reject_merge BEFORE DELETE ON media_sources
            BEGIN SELECT RAISE(ABORT, 'merge failed'); END
        """)
        try {
            store.resolvePendingSource(scope, old, "root")
            fail("Expected merge to roll back")
        } catch (_: SQLiteException) {
            assertEquals(old, store.listLibrary(scope, TV, "dir").single().sourceKey)
            assertEquals(old, store.listExcludedFolders(scope).single().sourceKey)
            assertEquals(2, store.listMediaSources(scope).size)
        } finally {
            sqlite.execSQL("DROP TRIGGER reject_merge")
        }
        assertTrue(store.resolvePendingSource(scope, old, "root"))
        assertEquals(manual, store.observeMediaSources(scope).first().single())
        assertEquals(target, store.listLibrary(scope, TV, "dir").single().sourceKey)
        assertEquals(target, scalar("SELECT sourceKey FROM media_files"))
        assertEquals(target, store.listExcludedFolders(scope).single().sourceKey)
        val folders = dao.listScannedFolders(id)
        assertEquals(2, folders.size)
        assertTrue(folders.all { it.sourceKey == target })
        assertEquals("existing", folders.single { it.folderFid == "same" }.folderName)
    }

    @Test
    fun interruptedFirstScanRecoversAccountsAndRootsFromEveryV1Table() = scenario {
        val scope = migrate {
            legacyItem(TV, "series", "show", folder = true)
            execSQL("INSERT INTO sync_meta VALUES (?, 'movie', 'films', 7, 11, 0)", arrayOf(id))
            legacyProgress()
            legacyProgress(accountB.storageId())
            legacyItem(MOVIE, "other", "single", account = "only-library")
            execSQL("INSERT INTO sync_meta VALUES ('only-sync', 'tv', 'root', 1, 2, 0)")
            execSQL("INSERT INTO sync_meta VALUES ('', 'tv', 'root', 1, 2, 0)")
        }
        assertEquals(AccountPrefEntity(id, tvDirFid = "series", movieDirFid = "films", sourcesMigrated = true),
            store.loadPreferences(scope))
        assertEquals(setOf("series", "films"), store.listMediaSources(scope).map { it.rootFid }.toSet())
        assertEquals("fid:series", store.listLibrary(scope, TV, "series").single().sourceKey)
        assertEquals(SyncMetaEntity(id, MOVIE, "films", 7, 11, false), db.syncMetaDao().get(id, MOVIE, "films"))
        assertEquals("high", store.resolveHomeResume(scope, TV)?.record?.preferredQuality)
        assertEquals("other", db.accountPrefDao().get("only-library")?.movieDirFid)
        assertEquals("root", db.accountPrefDao().get("only-sync")?.tvDirFid)
        assertNull(db.accountPrefDao().get(""))
        assertEquals("4", scalar("SELECT COUNT(*) FROM account_prefs WHERE sourcesMigrated = 1"))
        val b = store.activate(accountB)
        assertEquals(2, store.listMediaSources(b).count { it.rootFid == null })
        assertEquals(70L, store.getProgress(b, TV, "show", "episode")?.positionMs)
        assertNull(store.resolveHomeResume(b, TV))
    }

    @Test
    fun deletingAllSourcesAndReopeningNeverReimportsOrErasesHistory() = scenario {
        val scope = migrate {
            prefs("series", null)
            legacyItem(TV, "series", "episode")
            legacyProgress()
        }
        for (source in store.listMediaSources(scope)) assertTrue(store.deleteMediaSource(scope, source.sourceKey))
        val again = reopen()
        assertTrue(store.loadPreferences(again).sourcesMigrated)
        assertTrue(store.listMediaSources(again).isEmpty())
        assertTrue(store.observeMediaSources(again).first().isEmpty())
        assertNull(store.resolveHomeResume(again, TV))
        assertEquals(70L, store.getProgress(again, TV, "show", "episode")?.positionMs)
        assertEquals("0", scalar("SELECT COUNT(*) FROM work_files"))
        assertEquals("0", scalar("SELECT COUNT(*) FROM media_files"))
    }

    @Test
    fun offlineLegacyFolderSurvivesV1RefreshAndStopsFallbackAtFirstLink() = scenario {
        val scope = migrate {
            prefs("series", null)
            legacyItem(TV, "series", "show", folder = true)
            legacyProgress()
        }
        val workId = "v1:tv:series:show"
        val original = requireNotNull(store.resolveHomeResume(scope, TV))
        assertEquals(workId, original.work.workId)
        assertEquals("episode", original.record.fileFid)
        assertEquals(original.record, store.resolveWorkResume(scope, workId))
        index(scope, item("show").copy(workId = ""), dir = "series")
        assertEquals(workId, store.listLibrary(scope, TV, "series").single().workId)
        assertEquals(original.record, store.resolveWorkResume(scope, workId))

        db.workFileDao().upsert(WorkFileEntity(id, workId, "different", WorkFileRole.EPISODE))
        assertNull(store.resolveHomeResume(scope, TV))
        assertNull(store.resolveWorkResume(scope, workId))
        db.workFileDao().upsert(WorkFileEntity(id, workId, "episode", WorkFileRole.EPISODE))
        assertEquals(original.record, store.resolveWorkResume(scope, workId))
    }

    @Test
    fun progressWritesUseLatestOwnershipAndRejectLateSavesAcrossClassifications() = scenario {
        val scope = migrate {
            prefs(null, "films")
            legacyItem(MOVIE, "films", "file")
        }
        val original = store.listLibrary(scope, MOVIE, "films").single()
        assertTrue(store.saveProgressForFile(scope, MOVIE, "file", "file", 70, 100, false, "high", 10))
        val season = original.copy(mediaType = TV, folder = true, fid = "season", primaryFolderFid = "season")
        db.libraryDao().upsertAll(listOf(season))
        assertEquals(original.workId, store.resolveHomeResume(scope, TV)?.work?.workId)
        assertTrue(store.saveProgressForFile(scope, MOVIE, "file", "file", 100, 100, true, "4k", 20))
        assertFalse(store.saveProgressForFile(scope, MOVIE, "file", "file", 80, 100, false, "low", 15))
        assertNull(store.resolveHomeResume(scope, MOVIE))
        assertNull(store.resolveHomeResume(scope, TV))
        val latest = requireNotNull(store.resolveWorkResume(scope, season.workId))
        assertEquals(WatchProgressEntity(id, TV, "season", "file", 100, 100, true, "4k", 20), latest)
        assertTrue(store.saveProgressForFile(scope, TV, "season", "file", 5, 100, false, "4k", 30))
        assertEquals(5L, store.resolveHomeResume(scope, TV)?.record?.positionMs)
        val source = store.listMediaSources(scope).single { it.rootFid == "films" }
        assertTrue(store.upsertMediaSource(scope, source.copy(enabled = false)))
        assertNull(store.resolveHomeResume(scope, TV))
        assertTrue(store.upsertMediaSource(scope, source))
        db.mediaSourceDao().upsertExcludedFolder(ExcludedFolderEntity(id, "season", source.sourceKey, "excluded"))
        assertNull(store.resolveWorkResume(scope, season.workId))
        assertNull(store.resolveHomeResume(scope, TV))
        assertEquals(2, db.watchProgressDao().listForAccount(id).size)
    }

    @Test
    fun sourceAndProgressOperationsRejectForeignAccountsAndExpiredGenerations() = scenario {
        val old = store.activate(accountA)
        val source = MediaSourceEntity(id, "pending:tv", targetName = "source", displayName = "source")
        assertTrue(store.upsertMediaSource(old, source))
        assertFalse(store.upsertMediaSource(old, source.copy(accountId = accountB.storageId())))
        val changes = store.observeMediaSources(old).produceIn(this)
        assertEquals(source, changes.receive().single())
        val fresh = store.activate(accountA)
        assertTrue(changes.receive().isEmpty())
        changes.cancel()
        assertTrue(store.listMediaSources(old).isEmpty())
        assertFalse(store.upsertMediaSource(old, source.copy(enabled = false)))
        assertFalse(store.resolvePendingSource(old, source.sourceKey, "root"))
        assertFalse(store.deleteMediaSource(old, source.sourceKey))
        assertFalse(store.setSourceOnlineMetadataEnabled(old, source.sourceKey, false))
        assertFalse(store.saveProgressForFile(old, TV, "show", "file", 1, 10, false, null, 2))
        assertEquals(source, store.listMediaSources(fresh).single())
        assertTrue(db.watchProgressDao().listForAccount(id).isEmpty())
        assertTrue(store.listMediaSources(store.activate(accountB)).isEmpty())
    }

    @Test
    fun workTmdbCalibrationBackfillAndManualPinPreserveProgressAndSyncWorkFileRoles() = scenario {
        val scope = migrate {
            prefs(null, "films")
            legacyItem(MOVIE, "films", "file")
        }
        val source = store.listMediaSources(scope).single { it.rootFid == "films" }
        assertTrue(store.upsertMediaSource(scope, source.copy(modeHint = SourceModeHint.AUTO)))
        val updatedSource = store.listMediaSources(scope).single { it.rootFid == "films" }
        val work = store.listActiveWorks(scope, MOVIE).single()
        assertTrue(store.saveProgressForFile(scope, MOVIE, work.fid, "file", 45, 100, false, "1080p", 10))

        // TMDB multi-search high-confidence reclassification MOVIE -> TV syncs work_files role to EPISODE.
        val match = com.quarkmedia.player.data.tmdb.TmdbMatch(
            tmdbId = "208771", seasonNumber = 1, posterUrl = "https://image.tmdb.org/t/p/w500/kb.jpg",
            year = "2023", rating = "8.5", overview = "简介", mediaType = TV,
            genreIds = listOf(80, 18), regionCodes = emptyList()
        )
        assertTrue(store.updateWorkTmdbResult(scope, work.workId, updatedSource.configVersion, work.sourceNameHash,
            match, checkedAt = 20L, allowReclassify = true))
        val reclassified = requireNotNull(store.getWork(scope, work.workId))
        assertEquals(TV, reclassified.mediaType)
        assertEquals(ClassificationSource.TMDB, reclassified.classificationSource)
        assertEquals("80,18", reclassified.genreIds)
        assertEquals(MetaEnrichStatus.PENDING, reclassified.metaEnrichStatus)
        assertEquals(1, reclassified.actualEpisodeCount)
        assertEquals(WorkFileRole.EPISODE, store.listWorkFiles(scope, work.workId).single().role)

        // Backfill fills regionCodes and completes metaEnrichStatus.
        assertTrue(store.updateWorkMetaBackfill(scope, work.workId, updatedSource.configVersion, "208771",
            listOf(80, 18), listOf("CN"), null, null, null, null, MetaEnrichStatus.COMPLETE, checkedAt = 30L))
        val backfilled = requireNotNull(store.getWork(scope, work.workId))
        assertEquals("CN", backfilled.regionCodes)
        assertEquals(MetaEnrichStatus.COMPLETE, backfilled.metaEnrichStatus)

        // Manual pin TV -> MOVIE locks grouping, syncs role back to FEATURE, clears stale TMDB match, preserves progress.
        assertTrue(store.pinWorkMediaType(scope, work.workId, MOVIE))
        val pinned = requireNotNull(store.getWork(scope, work.workId))
        assertEquals(MOVIE, pinned.mediaType)
        assertEquals(MOVIE, pinned.userPinnedMediaType)
        assertEquals(ClassificationSource.MANUAL, pinned.classificationSource)
        assertTrue(pinned.groupingLocked)
        assertNull(pinned.tmdbId)
        assertEquals(WorkFileRole.FEATURE, store.listWorkFiles(scope, work.workId).single().role)
        assertEquals(45L, store.resolveHomeResume(scope, MOVIE)?.record?.positionMs)
        assertNull(store.resolveHomeResume(scope, TV))

        // Late TMDB response attempting to flip back to TV is rejected cleanly by manual pin (no cross-type TMDB leak).
        assertFalse(store.updateWorkTmdbResult(scope, work.workId, updatedSource.configVersion, pinned.sourceNameHash,
            match, checkedAt = 40L, allowReclassify = true))
        val afterLate = requireNotNull(store.getWork(scope, work.workId))
        assertEquals(MOVIE, afterLate.mediaType)
        assertEquals(ClassificationSource.MANUAL, afterLate.classificationSource)
        assertNull(afterLate.tmdbId)

        // Reset for re-identify clears TMDB fields while preserving manual pin.
        assertTrue(store.resetWorkForReidentify(scope, work.workId))
        val reset = requireNotNull(store.getWork(scope, work.workId))
        assertEquals(MOVIE, reset.userPinnedMediaType)
        assertEquals(TmdbMatchStatus.PENDING, reset.tmdbStatus)
        assertFalse(reset.tmdbMatched)
    }

    @Test
    fun mediaSourceOverlapExclusionsLocalOnlyAndSmallFileTogglePersistAcrossReopen() = scenario {
        val scope = migrate { }
        val added = store.addMediaSource(
            scope, rootFid = "f_media", displayName = "影视", pathText = "/影视",
            modeHint = SourceModeHint.AUTO, onlineMetadataEnabled = false, ancestorFids = listOf("0"), nowMs = 10L
        )
        assertTrue(added is com.quarkmedia.player.domain.AddSourceResult.Added)

        // Child overlap is rejected inside Room transaction.
        val childConflict = store.addMediaSource(
            scope, rootFid = "f_sub", displayName = "科幻", pathText = "/影视/科幻",
            modeHint = SourceModeHint.MOVIE, onlineMetadataEnabled = true, ancestorFids = listOf("0", "f_media")
        )
        assertTrue(childConflict is com.quarkmedia.player.domain.AddSourceResult.Conflict)

        assertTrue(store.addExcludedFolder(scope, "f_album", "fid:f_media", "相册", "/影视/相册", 20L))
        assertTrue(store.setFilterSmallFiles(scope, true))

        val reopened = reopen()
        val persisted = store.listMediaSources(reopened).single()
        assertEquals("f_media", persisted.rootFid)
        assertFalse(persisted.onlineMetadataEnabled)
        assertEquals(listOf("f_album"), store.listExcludedFolders(reopened).map { it.folderFid })
        assertTrue(store.loadPreferences(reopened).filterSmallFiles)

        assertTrue(store.removeExcludedFolder(reopened, "f_album"))
        assertTrue(store.listExcludedFolders(reopened).isEmpty())
    }

    @Test fun auditOldRootIsNotReactivated() = scenario {
        val scope = migrate {
            prefs("new", "movies")
            execSQL("INSERT INTO sync_meta VALUES (?, 'tv', 'old', 8, 11, 0)", arrayOf(id))
        }
        assertEquals(setOf("new", "movies"), store.listMediaSources(scope).filter { it.enabled }.map { it.rootFid }.toSet())
    }

    @Test fun auditRenamedRootRemainsPending() = scenario {
        val scope = migrate {
            prefs(null, "movies")
            execSQL("INSERT INTO sync_meta VALUES (?, 'tv', 'old', 8, 11, 0)", arrayOf(id))
        }
        assertEquals(1, store.listMediaSources(scope).count { it.rootFid == null && it.modeHint == TV })
    }

    private inner class AuditDrive : Drive {
        var root = listOf(Entry("a", "AAA", true), Entry("b", "BBB", true))
        var a = listOf(Entry("v", "Alpha.2021.mkv", false, 700000000L))
        var b = emptyList<Entry>()
        var bFails = false
        var onA: suspend () -> Unit = {}
        val visits = java.util.Collections.synchronizedList(mutableListOf<String>())
        override suspend fun list(folder: String, page: Int): Page {
            visits.add(folder)
            return Page(when (folder) {
                "src" -> root
                "a" -> {onA(); a}
                "b" -> if (bFails) throw CloudError(Issue.NETWORK) else b
                else -> error("unexpected")
            }, false)
        }
        override suspend fun begin(): LoginChallenge = error("unexpected")
        override suspend fun poll(code: LoginChallenge): Scan = error("unexpected")
        override suspend fun authorize(confirmed: Scan.Confirmed): AccountKey = error("unexpected")
        override suspend fun streams(entry: Entry): List<Stream> = error("unexpected")
        override fun close() = Unit
    }
    private suspend fun auditCommit(s: ScannedFolderSnapshot, beforeWrite: suspend () -> Unit = {}): Boolean {
        val h = requireNotNull(store.folderHistory(s.scope, s.folder))
        val files = if (store.loadPreferences(s.scope).filterSmallFiles) s.files.filter { it.sizeBytes <= 0L || it.sizeBytes >= 30L*1024L*1024L } else s.files
        val r = WorkAggregator.aggregate(s.folder, h.ancestorNames, files, s.source, h.works, h.links)
        beforeWrite()
        return store.commitFolderAggregation(s.scope, s.source.sourceKey, s.source.configVersion,
            s.folder.lastScanBatchId, s.folder.folderFid, r.works, r.workFiles)
    }
    private inner class AuditFixture(tasks: CoroutineScope) {
        val scope = store.activate(accountA)
        val drive = AuditDrive()
        var preWrite: suspend () -> Unit = {}
        val scanner = AccountScanCoordinator(AccountStoreScanStore(store), tasks, onFolderComplete = { s ->
            check(auditCommit(s) { if (s.folder.folderFid == "a" && s.files.isNotEmpty()) preWrite() })
        })
        suspend fun setup() {
            store.addMediaSource(scope, "src", "Films", "/Films", SourceModeHint.AUTO, false, listOf("0"))
            scan()
            assertEquals(1, store.listActiveWorks(scope, MOVIE).size)
        }
        suspend fun scan(mode: ScanMode = ScanMode.DEEP) {
            scanner.requestScan(scope, drive, mode)
            scanner.state.first { !it.running }
            if (!drive.bFails) assertNull(scanner.state.value.lastIssue)
        }
    }
    @Test fun auditMoveToFailedBranch() = scenario {
        val f = AuditFixture(this)
        f.setup()
        f.drive.b = f.drive.a
        f.drive.a = emptyList()
        f.drive.bFails = true
        repeat(2) { f.scan() }
        assertEquals("1", scalar("SELECT COUNT(*) FROM work_files WHERE fileFid='v'"))
    }
    @Test fun auditRenamedTreeScope() = scenario {
        val f = AuditFixture(this)
        f.setup()
        f.drive.root = listOf(Entry("b", "BBB", true))
        repeat(2) { f.scan() }
        f.drive.visits.clear()
        f.scan(ScanMode.ROUTINE)
        assertFalse("requested orphaned folder: " + f.drive.visits, f.drive.visits.contains("a"))
    }
    @Test fun auditLateAggregateAfterPin() = scenario {
        val f = AuditFixture(this)
        f.setup()
        val w = store.listActiveWorks(f.scope, MOVIE).single()
        f.preWrite = { assertTrue(store.pinWorkMediaType(f.scope, w.workId, TV)) }
        f.scan()
        assertEquals(TV, store.getWork(f.scope, w.workId)?.userPinnedMediaType)
    }
    @Test fun auditCacheAfterQuick() = scenario {
        val f = AuditFixture(this)
        f.setup()
        f.scan(ScanMode.QUICK)
        assertEquals(1, store.listCompleteFolderSnapshots(f.scope).count { it.folder.folderFid == "a" })
    }
    @Test fun auditReaggregateOlderCompleteFolder() = scenario {
        val f = AuditFixture(this)
        f.setup()
        val src = store.listMediaSources(f.scope).single()
        requireNotNull(store.beginSourceScanBatch(f.scope, src.sourceKey, src.configVersion, 12))
        val snapshot = store.listCompleteFolderSnapshots(f.scope).single { it.folder.folderFid == "a" }
        assertFalse("online commit must still reject stale batch", auditCommit(snapshot))
        assertTrue(
            "offline reaggregation succeeds for older complete snapshot",
            store.reaggregateFolderOffline(f.scope, snapshot.source.sourceKey, snapshot.source.configVersion, snapshot.folder.folderFid)
        )
    }
    @Test fun auditPendingDeepAfterModeChange() = scenario {
        val f = AuditFixture(this)
        f.setup()
        var once = false
        f.drive.onA = {
            if(!once){
                once = true
                assertTrue(store.setSourceModeHint(f.scope, "fid:src", TV))
                f.scanner.requestScan(f.scope, f.drive, ScanMode.DEEP, setOf("fid:src"))
            }
        }
        f.scan()
        assertEquals(1, store.listActiveWorks(f.scope, TV).size)
    }

    @Test fun auditVersionsSurviveRoundTrip() = scenario {
        val f = AuditFixture(this)
        f.drive.a = listOf("E01.1080P.mkv","E01.4K.mkv","E02.1080P.mkv").mapIndexed { i, name ->
            Entry("video$i", name, false, 700000000L)
        }
        store.addMediaSource(f.scope, "src", "Films", "/Films", SourceModeHint.AUTO, false, listOf("0"))
        f.scan()
        val w = store.listActiveWorks(f.scope, TV).single()
        assertEquals(2, w.actualEpisodeCount)
        assertTrue(store.pinWorkMediaType(f.scope, w.workId, MOVIE))
        assertTrue(store.pinWorkMediaType(f.scope, w.workId, TV))
        assertEquals("episode count after round trip", 2, store.getWork(f.scope, w.workId)?.actualEpisodeCount)
    }

    private fun auditMovieMatch() = com.quarkmedia.player.data.tmdb.TmdbMatch(
        tmdbId = "422", seasonNumber = 1, posterUrl = null,
        year = "2021", rating = "8", overview = "movie-only", mediaType = MOVIE,
        genreIds = listOf(28), regionCodes = listOf("US")
    )

    @Test fun auditLateMatchAfterPin() = scenario {
        val f = AuditFixture(this)
        f.setup()
        assertTrue(store.setSourceOnlineMetadataEnabled(f.scope, "fid:src", true))
        val src = store.listMediaSources(f.scope).single()
        val w = store.listActiveWorks(f.scope, MOVIE).single()
        assertTrue(store.pinWorkMediaType(f.scope, w.workId, TV))
        store.updateWorkTmdbResult(f.scope, w.workId, src.configVersion, w.sourceNameHash, auditMovieMatch(), 123L, true)
        val tv = store.listActiveWorks(f.scope, TV).single()
        assertEquals(TV,tv.userPinnedMediaType)
        assertNull("movie metadata on TV after pin", tv.tmdbId)
    }

    @Test fun auditMatchAfterModeSwitch() = scenario {
        val f = AuditFixture(this)
        f.setup()
        assertTrue(store.setSourceOnlineMetadataEnabled(f.scope, "fid:src", true))
        val src = store.listMediaSources(f.scope).single()
        val w = store.listActiveWorks(f.scope, MOVIE).single()
        assertTrue(store.updateWorkTmdbResult(f.scope, w.workId, src.configVersion, w.sourceNameHash, auditMovieMatch(), 123L, true))
        assertTrue(store.setSourceModeHint(f.scope, "fid:src", TV))
        f.scan()
        val tv = store.listActiveWorks(f.scope, TV).single()
        assertNull("old movie metadata on TV after changed source hint", tv.tmdbId)
    }

    @Test fun staleMovieScanAndOfflineAggregationKeepLatestMembership() = scenario {
        val f = AuditFixture(this)
        f.setup()
        val s = f.scope
        assertTrue(store.setSourceOnlineMetadataEnabled(s, "fid:src", true))
        val src = store.listMediaSources(s).single()
        val w = store.listActiveWorks(s, MOVIE).single()
        val key = w.workId
        assertTrue(store.updateWorkTmdbResult(s, key, src.configVersion, w.sourceNameHash, auditMovieMatch(), 20, false))
        suspend fun lookup(version: Long, tmdb: String) = store.updateMovieCollectionLookup(
            s, key, version, tmdb, "tmdb:8", "Films", null, null, CollectionLookupStatus.HAS_COLLECTION, 21
        )
        assertFalse(lookup(src.configVersion + 1, "422"))
        assertFalse(lookup(src.configVersion, "other"))
        assertTrue(store.listCollections(s).isEmpty())
        val custom = requireNotNull(store.createCustomCollection(s, "My films", emptyList(), 22))
        f.preWrite = {
            assertTrue(lookup(src.configVersion, "422"))
            assertTrue(store.setMovieCollectionOverride(s, key, CollectionOverrideMode.ASSIGN, custom))
        }
        f.scan()
        suspend fun current() = requireNotNull(store.getWork(s, key))
        assertEquals(custom, current().customCollectionId)
        assertEquals(CollectionOverrideMode.ASSIGN, current().collectionOverride)
        assertEquals("tmdb:8", current().tmdbCollectionId)
        f.preWrite = {}
        assertTrue(store.reaggregateFolderOffline(s, src.sourceKey, src.configVersion, "a"))
        assertEquals(custom, current().customCollectionId)
        assertEquals(CollectionLookupStatus.HAS_COLLECTION, current().collectionLookupStatus)
        assertTrue(store.saveProgressForFile(s, MOVIE, w.fid, w.fid, 100, 100, true, "HD", 30))
        val before = listOf("media_files", "work_files", "watch_progress").associateWith { rows(it, accountA) }
        assertTrue(store.setSourceOnlineMetadataEnabled(s, src.sourceKey, false))
        assertFalse(lookup(src.configVersion, "422"))
        assertTrue(store.dissolveCustomCollection(s, custom))
        assertNull(store.getCollection(s, custom))
        assertNull(current().customCollectionId)
        assertEquals(CollectionOverrideMode.INHERIT, current().collectionOverride)
        assertEquals("tmdb:8", current().tmdbCollectionId)
        before.forEach { (table, data) -> assertEquals(table, data, rows(table, accountA)) }
        assertEquals(setOf(key), store.resolveCompletedMainWorkIds(s, setOf(key)))
        assertEquals(store.resolveLatestProgressByWorkIds(s, setOf(key))[key], store.resolveWorkFileProgressMap(s, key)[w.fid])
        val next = requireNotNull(store.createCustomCollection(s, "Next", listOf(key), 40))
        assertTrue(store.resetWorkForReidentify(s, key))
        assertNull(current().tmdbCollectionId)
        assertEquals(CollectionLookupStatus.PENDING, current().collectionLookupStatus)
        assertEquals(next, current().customCollectionId)
        assertTrue(store.pinWorkMediaType(s, key, TV))
        assertNull(current().customCollectionId)
        assertEquals(CollectionOverrideMode.INHERIT, current().collectionOverride)
    }

    @Test fun seasonZeroAndHiddenChoiceSurviveScanAndRepeatedFiltering() = scenario {
        val f = AuditFixture(this)
        val s = f.scope
        f.drive.a = listOf(Entry("v", "Alpha.2021.mkv", false, 700000000L),
            Entry("ep", "Kino.S00E01.mkv", false, 20000000L))
        f.setup()
        assertTrue(store.setSourceOnlineMetadataEnabled(s, "fid:src", true))
        val src = store.listMediaSources(s).single()
        val w = store.listActiveWorks(s, TV).single()
        suspend fun current() = requireNotNull(store.getWork(s, w.workId))
        val match = com.quarkmedia.player.data.tmdb.TmdbMatch(
            "42", 0, null, null, null, null, TV, seriesTitle = "Kino", seriesPosterUrl = "poster"
        )
        f.preWrite = {
            assertTrue(store.setWorkGroupHidden(s, w.workId, true))
            assertTrue(store.updateWorkTmdbResult(s, w.workId, src.configVersion, w.sourceNameHash, match, 20, false))
        }
        f.scan()
        f.preWrite = {}
        assertEquals(0, current().seasonNumber)
        assertEquals(0, current().explicitSeasonNumber)
        assertEquals("Kino", current().seriesTitle)
        assertTrue(current().groupHidden)
        assertFalse(current().groupingLocked)
        repeat(2) { assertTrue(store.reaggregateFolderOffline(s, src.sourceKey, src.configVersion, "a", true)) }
        assertNull(store.getWork(s, w.workId))
        assertTrue(store.reaggregateFolderOffline(s, src.sourceKey, src.configVersion, "a"))
        assertTrue(current().groupHidden)
        assertEquals("poster", current().seriesPosterUrl)
        assertTrue(store.resetWorkForReidentify(s, w.workId))
        assertNull(current().seriesTitle)
        assertNull(current().seriesPosterUrl)
        assertTrue(current().groupHidden)
        assertTrue(store.pinWorkMediaType(s, w.workId, MOVIE))
        assertFalse(current().groupHidden)
    }

    @Test fun changedMatchClearsOfficialMembershipWithoutLosingManualChoice() = scenario {
        val f = AuditFixture(this)
        f.drive.a = listOf(Entry("v", "Alpha.2021.mkv", false, 20000000L))
        f.setup()
        val s = f.scope
        assertTrue(store.setSourceOnlineMetadataEnabled(s, "fid:src", true))
        val version = store.listMediaSources(s).single().configVersion
        val w = store.listActiveWorks(s, MOVIE).single()
        val key = w.workId
        val custom = requireNotNull(store.createCustomCollection(s, "Mine", listOf(key), 1))
        assertTrue(store.setFilterSmallFiles(s, true))
        repeat(2) { f.scan() }
        assertNull(store.getWork(s, key))
        assertTrue(store.setFilterSmallFiles(s, false))
        f.scan()
        assertEquals(custom, store.getWork(s, key)?.customCollectionId)
        assertTrue(store.updateWorkTmdbResult(s, key, version, w.sourceNameHash, auditMovieMatch(), 2, true))
        assertTrue(store.updateMovieCollectionLookup(s, key, version, "422", "tmdb:7", "Old", null, null,
            CollectionLookupStatus.HAS_COLLECTION, 3))
        val changed = com.quarkmedia.player.data.tmdb.TmdbMatch("99", 1, null, null, null, null, MOVIE)
        assertTrue(store.updateWorkTmdbResult(s, key, version, w.sourceNameHash, changed, 4, true))
        val movie = requireNotNull(store.getWork(s, key))
        assertEquals(custom, movie.customCollectionId)
        assertNull(movie.tmdbCollectionId)
        assertEquals(CollectionLookupStatus.PENDING, movie.collectionLookupStatus)
        val tv = com.quarkmedia.player.data.tmdb.TmdbMatch("99", 0, null, null, null, null, TV, seriesTitle = "Series")
        assertTrue(store.updateWorkTmdbResult(s, key, version, w.sourceNameHash, tv, 5, true))
        val reclassified = requireNotNull(store.getWork(s, key))
        assertEquals(CollectionOverrideMode.INHERIT, reclassified.collectionOverride)
        assertNull(reclassified.customCollectionId)
        assertEquals("Series", reclassified.seriesTitle)
        assertEquals(0, reclassified.seasonNumber)
    }

    @Test fun officialRefreshKeepsAliasAndCollapsedPreference() = scenario {
        val s = store.activate(accountA)
        val key = "tmdb:12"
        assertTrue(store.upsertOfficialCollection(s, key, "Old", null, null, null, MetaEnrichStatus.PENDING, 1))
        assertTrue(store.renameCollection(s, key, "Alias"))
        assertTrue(store.setCollectionCollapsed(s, key, false))
        assertTrue(store.upsertOfficialCollection(s, key, "New", "poster", null, "detail", MetaEnrichStatus.COMPLETE, 2))
        val row = store.observeCollections(s).first().single()
        assertEquals("New", row.name)
        assertEquals("Alias", row.toCollectionRecord().effectiveName)
        assertFalse(row.collapsed)
        assertFalse(store.dissolveCustomCollection(s, key))
    }

    @Test fun auditFilterSmallPreservesPin() = scenario {
        val f = AuditFixture(this)
        f.drive.a = listOf(Entry("v", "Alpha.2021.mkv", false, 20000000L))
        f.setup()
        val w = store.listActiveWorks(f.scope, MOVIE).single()
        assertTrue(store.pinWorkMediaType(f.scope, w.workId, TV))
        assertTrue(store.setFilterSmallFiles(f.scope, true))
        f.scan()
        assertTrue(store.listActiveWorks(f.scope, TV).isEmpty())
        assertTrue(store.setFilterSmallFiles(f.scope, false))
        f.scan()
        assertEquals("manual lock after small file filter", TV, store.getWork(f.scope, w.workId)?.userPinnedMediaType)
    }

    @Test fun emptyLegacyContainerDeletedAcrossNestedAncestorsSkippedStatusAndFilteredSmallFiles() = scenario {
        val scope = migrate {
            prefs("series", null)
            legacyItem(TV, "series", "qishi", folder = true)
            legacyItem(TV, "series", "unscanned", folder = true)
            legacyItem(TV, "series", "pinned", folder = true)
        }
        val sourceKey = "fid:series"
        val source = store.listMediaSources(scope).single { it.sourceKey == sourceKey }
        val legacyQishi = "v1:tv:series:qishi"
        val legacyUnscanned = "v1:tv:series:unscanned"
        val legacyPinned = "v1:tv:series:pinned"
        assertTrue(store.pinWorkMediaType(scope, legacyPinned, TV))

        // qishi/ -> mid/ -> leaf/ (2 levels deep); qishi was previously scanned (lastCompleteCheckAt > 0),
        // later marked SKIPPED by routine scan, and holds a small filtered-out promo video with no work_files link.
        val dao = db.mediaSourceDao()
        dao.upsertScannedFolder(ScannedFolderEntity(id, sourceKey, "series", "", "电视剧", "/电视剧", depth = 0, remoteUpdatedAt = 1L, lastCompleteCheckAt = 100L, lastScanBatchId = 1L, scanStatus = FolderScanStatus.COMPLETE))
        dao.upsertScannedFolder(ScannedFolderEntity(id, sourceKey, "qishi", "series", "棋士", "/电视剧/棋士", depth = 1, remoteUpdatedAt = 1L, lastCompleteCheckAt = 100L, lastScanBatchId = 1L, scanStatus = FolderScanStatus.SKIPPED))
        dao.upsertScannedFolder(ScannedFolderEntity(id, sourceKey, "mid", "qishi", "全集", "/电视剧/棋士/全集", depth = 2, remoteUpdatedAt = 1L, lastCompleteCheckAt = 100L, lastScanBatchId = 1L, scanStatus = FolderScanStatus.SKIPPED))
        dao.upsertScannedFolder(ScannedFolderEntity(id, sourceKey, "leaf", "mid", "高清剧集", "/电视剧/棋士/全集/高清剧集", depth = 3, remoteUpdatedAt = 1L, lastCompleteCheckAt = 100L, lastScanBatchId = 1L, scanStatus = FolderScanStatus.COMPLETE))
        // unscanned/ -> unscannedLeaf/ (unscanned ancestor has lastCompleteCheckAt == 0 -> MUST NOT be deleted!)
        dao.upsertScannedFolder(ScannedFolderEntity(id, sourceKey, "unscanned", "series", "未扫", "/电视剧/未扫", depth = 1, remoteUpdatedAt = 1L, lastCompleteCheckAt = 0L, lastScanBatchId = 1L, scanStatus = FolderScanStatus.PENDING))
        dao.upsertScannedFolder(ScannedFolderEntity(id, sourceKey, "unscannedLeaf", "unscanned", "高清", "/电视剧/未扫/高清", depth = 2, remoteUpdatedAt = 1L, lastCompleteCheckAt = 100L, lastScanBatchId = 1L, scanStatus = FolderScanStatus.COMPLETE))
        // pinned/ -> pinnedLeaf/ (pinned legacy ancestor -> MUST NOT be deleted!)
        dao.upsertScannedFolder(ScannedFolderEntity(id, sourceKey, "pinned", "series", "锁定", "/电视剧/锁定", depth = 1, remoteUpdatedAt = 1L, lastCompleteCheckAt = 100L, lastScanBatchId = 1L, scanStatus = FolderScanStatus.COMPLETE))
        dao.upsertScannedFolder(ScannedFolderEntity(id, sourceKey, "pinnedLeaf", "pinned", "高清", "/电视剧/锁定/高清", depth = 2, remoteUpdatedAt = 1L, lastCompleteCheckAt = 100L, lastScanBatchId = 1L, scanStatus = FolderScanStatus.COMPLETE))

        db.workFileDao().upsertFiles(listOf(
            MediaFileEntity(id, "ad_small", sourceKey, "qishi", "广告.mp4", 5_000_000L, 1, 1),
            MediaFileEntity(id, "ep1", sourceKey, "leaf", "棋士.E01.mkv", 500_000_000L, 2, 1),
            MediaFileEntity(id, "ep2", sourceKey, "leaf", "棋士.E02.mkv", 500_000_000L, 3, 1),
            MediaFileEntity(id, "u1", sourceKey, "unscannedLeaf", "未扫.E01.mkv", 500_000_000L, 2, 1),
            MediaFileEntity(id, "p1", sourceKey, "pinnedLeaf", "锁定.E01.mkv", 500_000_000L, 2, 1)
        ))

        assertTrue(store.reaggregateFolderOffline(scope, sourceKey, source.configVersion, "leaf", filterSmallFiles = true))
        assertTrue(store.reaggregateFolderOffline(scope, sourceKey, source.configVersion, "unscannedLeaf"))
        assertTrue(store.reaggregateFolderOffline(scope, sourceKey, source.configVersion, "pinnedLeaf"))

        // Empty scanned ancestor qishi (2 levels up, SKIPPED status, filtered small file) IS deleted!
        assertNull(store.getWork(scope, legacyQishi))
        // Real nested work exists with 2 episodes!
        val activeQishi = store.listActiveWorks(scope, TV).filter { it.primaryFolderFid == "leaf" }
        assertEquals(1, activeQishi.size)
        assertEquals(2, activeQishi.single().actualEpisodeCount)
        // Unscanned legacy container and pinned legacy container remain protected!
        assertNotNull(store.getWork(scope, legacyUnscanned))
        assertNotNull(store.getWork(scope, legacyPinned))
    }

    @Test fun offlineReaggregationRevisionUpgradeRepairsSubtitleFallbackAndInvalidatesStaleSpecialMatch() = scenario {
        val scope = store.activate(accountA)
        val sourceKey = "fid:series"
        val source = MediaSourceEntity(id, sourceKey, "series", "电视剧", "/电视剧", modeHint = TV, enabled = true)
        assertTrue(store.upsertMediaSource(scope, source))
        val version = store.listMediaSources(scope).single().configVersion

        val dao = db.mediaSourceDao()
        dao.upsertScannedFolder(ScannedFolderEntity(id, sourceKey, "series", "", "电视剧", "/电视剧", depth = 0, remoteUpdatedAt = 1L, lastCompleteCheckAt = 100L, lastScanBatchId = 1L, scanStatus = FolderScanStatus.COMPLETE))
        dao.upsertScannedFolder(ScannedFolderEntity(id, sourceKey, "dragon", "series", "小林家的龙女仆", "/电视剧/小林家的龙女仆", depth = 1, remoteUpdatedAt = 1L, lastCompleteCheckAt = 100L, lastScanBatchId = 1L, scanStatus = FolderScanStatus.COMPLETE))
        dao.upsertScannedFolder(ScannedFolderEntity(id, sourceKey, "movieDir", "dragon", "小林家的龙丫头：怕寂寞的龙 剧场版", "/电视剧/小林家的龙女仆/小林家的龙丫头：怕寂寞的龙 剧场版", depth = 2, remoteUpdatedAt = 1L, lastCompleteCheckAt = 100L, lastScanBatchId = 1L, scanStatus = FolderScanStatus.COMPLETE))
        dao.upsertScannedFolder(ScannedFolderEntity(id, sourceKey, "miniDir", "dragon", "小林家的龙女仆S：迷你龙小剧场", "/电视剧/小林家的龙女仆/小林家的龙女仆S：迷你龙小剧场", depth = 2, remoteUpdatedAt = 1L, lastCompleteCheckAt = 100L, lastScanBatchId = 1L, scanStatus = FolderScanStatus.COMPLETE))

        db.workFileDao().upsertFiles(listOf(
            MediaFileEntity(id, "mvFile", sourceKey, "movieDir", "1080P 内嵌简中字幕.mp4", 3_800_000_000L, 10L, 1L),
            MediaFileEntity(id, "m1", sourceKey, "miniDir", "01.mp4", 200_000_000L, 11L, 1L),
            MediaFileEntity(id, "m2", sourceKey, "miniDir", "02.mp4", 200_000_000L, 12L, 1L)
        ))

        // Seed Revision-7 cached state: bad title "内嵌简中字幕" (NO_MATCH) and stale stub match tv/333523 (MATCHED_NO_POSTER).
        val oldMovieWork = LibraryItemEntity(
            accountId = id, mediaType = TV, dirFid = "series", fid = "mvFile",
            title = "内嵌简中字幕", rawName = "1080P 内嵌简中字幕.mp4", folder = false, fileType = 1,
            sizeBytes = 3_800_000_000L, updatedAt = 10L, actualEpisodeCount = 1, syncBatchId = 1L,
            tmdbMatched = false, tmdbCheckedAt = 500L,
            sourceNameHash = com.quarkmedia.player.data.tmdb.TmdbNameParser.sourceNameHash("内嵌简中字幕"),
            workId = "v2:mvFile", sourceKey = sourceKey, primaryFolderFid = "movieDir",
            parentPath = "/电视剧/小林家的龙女仆/小林家的龙丫头：怕寂寞的龙 剧场版",
            recognitionName = "内嵌简中字幕", tmdbStatus = TmdbMatchStatus.NO_MATCH
        )
        val oldMiniWork = LibraryItemEntity(
            accountId = id, mediaType = TV, dirFid = "series", fid = "m1",
            title = "小林家的龙女仆S:迷你龙小剧场", rawName = "01.mp4", folder = false, fileType = 1,
            sizeBytes = 400_000_000L, updatedAt = 12L, actualEpisodeCount = 2, syncBatchId = 1L,
            tmdbId = "333523", seasonNumber = 1, explicitSeasonNumber = null,
            tmdbMatched = true, tmdbCheckedAt = 500L,
            sourceNameHash = com.quarkmedia.player.data.tmdb.TmdbNameParser.sourceNameHash("小林家的龙女仆S:迷你龙小剧场"),
            workId = "v2:m1", sourceKey = sourceKey, primaryFolderFid = "miniDir",
            parentPath = "/电视剧/小林家的龙女仆/小林家的龙女仆S：迷你龙小剧场",
            recognitionName = "小林家的龙女仆S:迷你龙小剧场", tmdbStatus = TmdbMatchStatus.MATCHED_NO_POSTER
        )
        db.libraryDao().upsertAll(listOf(oldMovieWork, oldMiniWork))
        db.workFileDao().upsertLinks(listOf(
            WorkFileEntity(id, "v2:mvFile", "mvFile", WorkFileRole.EPISODE, 0, ""),
            WorkFileEntity(id, "v2:m1", "m1", WorkFileRole.EPISODE, 0, "ep:1"),
            WorkFileEntity(id, "v2:m1", "m2", WorkFileRole.EPISODE, 1, "ep:2")
        ))
        assertTrue(store.saveProgressForFile(scope, TV, "mvFile", "mvFile", 120_000L, 3_600_000L, false, "1080P", 100L))
        assertTrue(store.saveProgressForFile(scope, TV, "m1", "m2", 45_000L, 180_000L, false, "1080P", 200L))

        // Simulate Revision 7 -> 8 offline re-aggregation.
        assertTrue(store.reaggregateFolderOffline(scope, sourceKey, version, "movieDir"))
        assertTrue(store.reaggregateFolderOffline(scope, sourceKey, version, "miniDir"))

        val repairedMovie = requireNotNull(store.getWork(scope, "v2:mvFile"))
        assertEquals("小林家的龙丫头:怕寂寞的龙 剧场版", repairedMovie.title)
        assertEquals("小林家的龙丫头:怕寂寞的龙 剧场版", repairedMovie.recognitionName)
        assertEquals(TmdbMatchStatus.PENDING, repairedMovie.tmdbStatus)
        assertEquals(0L, repairedMovie.tmdbCheckedAt)
        assertEquals(120_000L, store.resolveWorkResume(scope, "v2:mvFile")?.positionMs)

        val repairedMini = requireNotNull(store.getWork(scope, "v2:m1"))
        assertEquals("小林家的龙女仆S:迷你龙小剧场", repairedMini.title)
        assertEquals("小林家的龙女仆 第0季", repairedMini.recognitionName)
        assertEquals(0, repairedMini.explicitSeasonNumber)
        assertEquals(0, repairedMini.seasonNumber)
        assertNull(repairedMini.tmdbId)
        assertFalse(repairedMini.tmdbMatched)
        assertEquals(TmdbMatchStatus.PENDING, repairedMini.tmdbStatus)
        assertEquals(2, repairedMini.actualEpisodeCount)
        assertEquals(45_000L, store.resolveWorkResume(scope, "v2:m1")?.positionMs)

        // After online enrichment writes tv/69291 S0, repeated offline re-aggregation stays stable and preserves it.
        val s0Match = com.quarkmedia.player.data.tmdb.TmdbMatch(
            "69291", 0, "https://image.tmdb.org/t/p/w500/s0.jpg", "2017", "8.2", "特别篇", TV,
            seriesTitle = "小林家的龙女仆", seriesPosterUrl = "https://image.tmdb.org/t/p/w500/series.jpg"
        )
        assertTrue(store.updateWorkTmdbResult(scope, "v2:m1", version, repairedMini.sourceNameHash, s0Match, 900L, false))
        assertTrue(store.reaggregateFolderOffline(scope, sourceKey, version, "miniDir"))
        val stableMini = requireNotNull(store.getWork(scope, "v2:m1"))
        assertEquals("69291", stableMini.tmdbId)
        assertEquals(0, stableMini.seasonNumber)
        assertTrue(stableMini.tmdbMatched)
        assertEquals("https://image.tmdb.org/t/p/w500/s0.jpg", stableMini.posterUrl)
    }

}
