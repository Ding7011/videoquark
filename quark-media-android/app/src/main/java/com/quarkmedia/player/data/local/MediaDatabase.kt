package com.quarkmedia.player.data.local

import android.content.Context
import com.quarkmedia.player.domain.CollectionLookupStatus
import com.quarkmedia.player.domain.CollectionOverrideMode
import com.quarkmedia.player.domain.CollectionRecord
import com.quarkmedia.player.domain.WorkGroupingHints
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Upsert
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

object MediaType {
    const val TV = "tv"
    const val MOVIE = "movie"

    internal fun isValid(value: String) = value == TV || value == MOVIE
}

object SourceModeHint {
    const val AUTO = "auto"
    const val TV = MediaType.TV
    const val MOVIE = MediaType.MOVIE
}

object FolderScanStatus {
    const val PENDING = "PENDING"
    const val COMPLETE = "COMPLETE"
    const val SKIPPED = "SKIPPED"
    const val FAILED = "FAILED"
    const val TRUNCATED = "TRUNCATED"
    const val CANCELLED = "CANCELLED"
    const val DETACHED = "DETACHED"
}

object TmdbMatchStatus {
    const val PENDING = "PENDING"
    const val MATCHED = "MATCHED"
    const val MATCHED_NO_POSTER = "MATCHED_NO_POSTER"
    const val NO_MATCH = "NO_MATCH"
    const val FAILED = "FAILED"
}

object MetaEnrichStatus {
    const val PENDING = "PENDING"
    const val COMPLETE = "COMPLETE"
    const val MISSING = "MISSING"
    const val FAILED = "FAILED"
}

object ClassificationSource {
    const val SOURCE_HINT = "SOURCE_HINT"
    const val AUTO_RULE = "AUTO_RULE"
    const val TMDB = "TMDB"
    const val MANUAL = "MANUAL"
}

object WorkFileRole {
    const val FEATURE = "FEATURE"
    const val EPISODE = "EPISODE"
    const val VERSION = "VERSION"
    const val EXTRA = "EXTRA"
}

fun defaultLegacyWorkId(mediaType: String, dirFid: String, fid: String) = "v1:$mediaType:$dirFid:$fid"

@Entity(tableName = "account_prefs", primaryKeys = ["accountId"])
data class AccountPrefEntity(
    val accountId: String,
    val tvDirName: String = "电视剧",
    val movieDirName: String = "电影",
    val tvDirFid: String? = null,
    val movieDirFid: String? = null,
    @ColumnInfo(defaultValue = "0") val sourcesMigrated: Boolean = false,
    @ColumnInfo(defaultValue = "0") val filterSmallFiles: Boolean = false,
    @ColumnInfo(defaultValue = "1") val groupMultiSeasonTv: Boolean = true,
    @ColumnInfo(defaultValue = "1") val groupMovieCollections: Boolean = true
) {
    override fun toString() = "AccountPrefEntity"
}

@Entity(
    tableName = "media_sources",
    primaryKeys = ["accountId", "sourceKey"],
    indices = [Index(value = ["accountId", "rootFid"], unique = true)]
)
data class MediaSourceEntity(
    val accountId: String,
    val sourceKey: String,
    val rootFid: String? = null,
    val targetName: String,
    val displayName: String,
    val pathText: String = "",
    val modeHint: String = SourceModeHint.AUTO,
    val enabled: Boolean = true,
    val onlineMetadataEnabled: Boolean = true,
    val configVersion: Long = 1L,
    val addedAt: Long = 0L
) {
    override fun toString() = "MediaSourceEntity"
}

@Entity(tableName = "excluded_folders", primaryKeys = ["accountId", "folderFid"])
data class ExcludedFolderEntity(
    val accountId: String,
    val folderFid: String,
    val sourceKey: String,
    val displayName: String,
    val pathText: String = "",
    val addedAt: Long = 0L
) {
    override fun toString() = "ExcludedFolderEntity"
}

@Entity(
    tableName = "scanned_folders",
    primaryKeys = ["accountId", "sourceKey", "folderFid"],
    indices = [Index(value = ["accountId", "sourceKey", "lastCompleteCheckAt"])]
)
data class ScannedFolderEntity(
    val accountId: String,
    val sourceKey: String,
    val folderFid: String,
    val parentFid: String,
    val folderName: String,
    val pathText: String = "",
    val depth: Int = 0,
    val remoteUpdatedAt: Long = 0L,
    val lastCompleteCheckAt: Long = 0L,
    val lastScanBatchId: Long = 0L,
    val scanStatus: String = FolderScanStatus.PENDING
) {
    override fun toString() = "ScannedFolderEntity"
}

@Entity(
    tableName = "media_files",
    primaryKeys = ["accountId", "fileFid"],
    indices = [Index(value = ["accountId", "sourceKey", "parentFolderFid"])]
)
data class MediaFileEntity(
    val accountId: String,
    val fileFid: String,
    val sourceKey: String,
    val parentFolderFid: String,
    val rawName: String,
    val sizeBytes: Long,
    val updatedAt: Long,
    val lastSeenBatchId: Long,
    val missingCheckCount: Int = 0,
    val lastMissingBatchId: Long = 0L
) {
    override fun toString() = "MediaFileEntity"
}

@Entity(tableName = "sync_meta", primaryKeys = ["accountId", "mediaType", "dirFid"])
data class SyncMetaEntity(
    val accountId: String,
    val mediaType: String,
    val dirFid: String,
    val latestSyncBatchId: Long,
    val lastSyncedAt: Long,
    val lastReachEnd: Boolean
) {
    init { require(MediaType.isValid(mediaType)) }
    override fun toString() = "SyncMetaEntity"
}

@Entity(tableName = "source_sync_meta", primaryKeys = ["accountId", "sourceKey"])
data class SourceSyncMetaEntity(
    val accountId: String,
    val sourceKey: String,
    val latestScanBatchId: Long = 0L,
    val lastQuickAt: Long = 0L,
    val lastFullAt: Long = 0L,
    val rrCursor: Long = 0L
) {
    override fun toString() = "SourceSyncMetaEntity"
}

@Entity(
    tableName = "library_items",
    primaryKeys = ["accountId", "workId"],
    indices = [
        Index(value = ["accountId", "mediaType", "dirFid", "updatedAt", "fid"]),
        Index(value = ["accountId", "mediaType", "updatedAt", "workId"]),
        Index(value = ["accountId", "mediaType", "title"]),
        Index(value = ["accountId", "sourceKey"]),
        Index(value = ["accountId", "mediaType", "tmdbId"]),
        Index(value = ["accountId", "mediaType", "tmdbCollectionId"])
    ]
)
data class LibraryItemEntity(
    val accountId: String,
    val mediaType: String,
    val dirFid: String,
    val fid: String,
    val title: String,
    val rawName: String,
    val folder: Boolean,
    val fileType: Int,
    val sizeBytes: Long,
    val updatedAt: Long,
    // Only the number of actual video candidates, independent of TMDB metadata.
    val actualEpisodeCount: Int? = null,
    val syncBatchId: Long,
    val tmdbId: String? = null,
    val seasonNumber: Int = 1,
    val posterUrl: String? = null,
    val year: String? = null,
    val rating: String? = null,
    val overview: String? = null,
    val tmdbMatched: Boolean = false,
    val tmdbCheckedAt: Long = 0L,
    val sourceNameHash: String = "",
    val workId: String = defaultLegacyWorkId(mediaType, dirFid, fid),
    val sourceKey: String = "",
    val primaryFolderFid: String? = null,
    val legacyFid: String? = null,
    val parentPath: String = "",
    val recognitionName: String = "",
    val genreIds: String = "",
    val regionCodes: String = "",
    val tmdbStatus: String = TmdbMatchStatus.PENDING,
    val metaEnrichStatus: String = MetaEnrichStatus.PENDING,
    val metaCheckedAt: Long = 0L,
    val classificationSource: String = ClassificationSource.SOURCE_HINT,
    val userPinnedMediaType: String? = null,
    val groupingLocked: Boolean = false,
    @ColumnInfo(defaultValue = "NULL") val seriesTitle: String? = null,
    @ColumnInfo(defaultValue = "NULL") val seriesPosterUrl: String? = null,
    @ColumnInfo(defaultValue = "NULL") val explicitSeasonNumber: Int? = null,
    @ColumnInfo(defaultValue = "NULL") val tmdbCollectionId: String? = null,
    @ColumnInfo(defaultValue = "'PENDING'") val collectionLookupStatus: String = CollectionLookupStatus.PENDING,
    @ColumnInfo(defaultValue = "'INHERIT'") val collectionOverride: String = CollectionOverrideMode.INHERIT,
    @ColumnInfo(defaultValue = "NULL") val customCollectionId: String? = null,
    @ColumnInfo(defaultValue = "0") val groupHidden: Boolean = false
) {
    init { require(MediaType.isValid(mediaType)) }
    override fun toString() = "LibraryItemEntity"
}

@Entity(
    tableName = "work_files",
    primaryKeys = ["accountId", "workId", "fileFid"],
    indices = [Index(value = ["accountId", "fileFid"], unique = true)]
)
data class WorkFileEntity(
    val accountId: String,
    val workId: String,
    val fileFid: String,
    val role: String,
    val sortOrder: Int = 0,
    val episodeGroupKey: String = ""
) {
    override fun toString() = "WorkFileEntity"
}

@Entity(
    tableName = "watch_progress",
    primaryKeys = ["accountId", "mediaType", "containerFid", "fileFid"],
    indices = [
        Index(value = ["accountId", "mediaType", "lastWatchedAt"]),
        Index(value = ["accountId", "fileFid", "lastWatchedAt"])
    ]
)
data class WatchProgressEntity(
    val accountId: String,
    val mediaType: String,
    val containerFid: String,
    val fileFid: String,
    val positionMs: Long,
    val durationMs: Long,
    val completed: Boolean,
    val preferredQuality: String? = null,
    val lastWatchedAt: Long
) {
    init { require(MediaType.isValid(mediaType)) }
    override fun toString() = "WatchProgressEntity"
}

@Dao
interface AccountPrefDao {
    @Query("SELECT * FROM account_prefs WHERE accountId = :accountId")
    suspend fun get(accountId: String): AccountPrefEntity?

    @Query("SELECT * FROM account_prefs WHERE accountId = :accountId")
    fun observe(accountId: String): Flow<AccountPrefEntity?>

    @Upsert
    suspend fun upsert(pref: AccountPrefEntity)
}

@Dao
interface SyncMetaDao {
    @Query("""
        SELECT * FROM sync_meta
        WHERE accountId = :accountId AND mediaType = :mediaType AND dirFid = :dirFid
    """)
    suspend fun get(accountId: String, mediaType: String, dirFid: String): SyncMetaEntity?

    @Upsert
    suspend fun upsert(meta: SyncMetaEntity)
}

private const val DIRECTORY_ITEMS = """
    SELECT * FROM library_items
    WHERE accountId = :accountId AND mediaType = :mediaType AND dirFid = :dirFid
    ORDER BY updatedAt DESC, fid ASC
"""

// UNION terminates even if a remote directory points back to itself.
private const val ACTIVE_WORKS = """
    WITH RECURSIVE hidden(fid) AS (
        SELECT folderFid FROM excluded_folders WHERE accountId = :id
        UNION SELECT folderFid FROM scanned_folders WHERE accountId = :id AND scanStatus = 'DETACHED'
        UNION SELECT f.folderFid FROM scanned_folders f JOIN hidden h ON f.parentFid = h.fid
            WHERE f.accountId = :id
    )
    SELECT i.* FROM library_items i JOIN media_sources s
        ON s.accountId = i.accountId AND s.sourceKey = i.sourceKey
    WHERE i.accountId = :id AND s.enabled = 1
    AND (i.legacyFid IS NOT NULL OR EXISTS (
        SELECT 1 FROM work_files w WHERE w.accountId = i.accountId AND w.workId = i.workId
    ))
    AND NOT EXISTS (
        SELECT 1 FROM hidden WHERE fid IN (s.rootFid, i.dirFid, i.primaryFolderFid,
            CASE WHEN i.folder = 1 THEN COALESCE(i.legacyFid, i.fid) END)
    )
"""
private const val ACTIVE_ORDER = " ORDER BY i.updatedAt DESC, i.workId ASC"
private const val ACTIVE_SHELF = "$ACTIVE_WORKS AND i.mediaType = :mediaType"

@Dao
interface LibraryDao {
    @Query("UPDATE library_items SET groupHidden = :hidden WHERE accountId = :id AND workId = :workId AND mediaType = 'tv'")
    suspend fun setGroupHidden(id: String, workId: String, hidden: Boolean): Int

    @Query("""UPDATE library_items SET collectionOverride = :mode, customCollectionId = :collectionId
        WHERE accountId = :id AND workId = :workId AND mediaType = 'movie'""")
    suspend fun setCollectionOverride(id: String, workId: String, mode: String, collectionId: String?): Int

    @Query("""UPDATE library_items SET collectionOverride = 'INHERIT', customCollectionId = NULL
        WHERE accountId = :id AND customCollectionId = :collectionId AND mediaType = 'movie'""")
    suspend fun releaseCollection(id: String, collectionId: String)

    @Query("""
        UPDATE library_items SET sourceKey = :key, legacyFid = fid,
            primaryFolderFid = CASE WHEN folder = 1 THEN fid ELSE dirFid END
        WHERE accountId = :id AND sourceKey = '' AND dirFid = :dir AND workId LIKE 'v1:%'
    """)
    suspend fun attachLegacy(id: String, dir: String, key: String)

    @Query(ACTIVE_SHELF + ACTIVE_ORDER)
    fun observeActiveWorks(id: String, mediaType: String): Flow<List<LibraryItemEntity>>

    @Query(ACTIVE_SHELF + ACTIVE_ORDER)
    suspend fun listActiveWorks(id: String, mediaType: String): List<LibraryItemEntity>

    @Query(ACTIVE_SHELF + """
        AND (i.title LIKE '%' || :keyword || '%' ESCAPE '\'
          OR i.rawName LIKE '%' || :keyword || '%' ESCAPE '\'
          OR i.recognitionName LIKE '%' || :keyword || '%' ESCAPE '\')
    """ + ACTIVE_ORDER)
    suspend fun searchActiveWorks(id: String, mediaType: String, keyword: String): List<LibraryItemEntity>

    @Query("$ACTIVE_WORKS AND i.workId = :workId")
    suspend fun getWork(id: String, workId: String): LibraryItemEntity?

    @Query(ACTIVE_WORKS + """ AND i.workId IN (
        SELECT workId FROM work_files WHERE accountId = :id AND fileFid IN (:fileFids)
    )""")
    suspend fun findWorksByFileFids(id: String, fileFids: List<String>): List<LibraryItemEntity>

    @Query(ACTIVE_WORKS + """ AND (i.primaryFolderFid = :fid OR i.legacyFid = :fid OR i.fid = :fid)""")
    suspend fun routeCandidates(id: String, fid: String): List<LibraryItemEntity>

    @Query("""
        SELECT * FROM library_items WHERE accountId = :id AND sourceKey = :key
        AND workId LIKE 'v1:%' AND folder = 1 AND legacyFid = :folder
        AND NOT EXISTS (SELECT 1 FROM work_files w WHERE w.accountId = :id AND w.workId = library_items.workId)
    """)
    suspend fun legacyFolders(id: String, key: String, folder: String): List<LibraryItemEntity>

    // Only a reappearing real file can reclaim a detached work. Never match on title or episode number.
    @Query("""
        SELECT i.* FROM media_files m JOIN library_items i ON i.accountId = m.accountId AND i.fid = m.fileFid
        WHERE m.accountId = :id AND m.sourceKey = :key AND m.parentFolderFid = :folder AND i.folder = 0
          AND NOT EXISTS (SELECT 1 FROM work_files w WHERE w.accountId = i.accountId AND w.workId = i.workId)
        ORDER BY i.workId
    """)
    suspend fun detachedWorks(id: String, key: String, folder: String): List<LibraryItemEntity>

    @Query("""
        UPDATE library_items SET legacyFid = NULL, tmdbStatus = 'PENDING'
        WHERE accountId = :id AND workId IN (:workIds)
          AND NOT EXISTS (SELECT 1 FROM work_files w WHERE w.accountId = :id AND w.workId = library_items.workId)
    """)
    suspend fun markDetached(id: String, workIds: List<String>)

    @Query("""
        DELETE FROM library_items WHERE accountId = :id AND sourceKey = :key AND workId LIKE 'v1:%'
          AND folder = 1 AND legacyFid = :parent AND userPinnedMediaType IS NULL AND groupingLocked = 0
          AND EXISTS (SELECT 1 FROM scanned_folders WHERE accountId = :id AND sourceKey = :key
            AND folderFid = :parent AND lastCompleteCheckAt > 0 AND scanStatus != 'DETACHED')
          AND NOT EXISTS (
            SELECT 1 FROM work_files w JOIN media_files m
              ON m.accountId = w.accountId AND m.fileFid = w.fileFid
            WHERE m.accountId = :id AND m.sourceKey = :key AND m.parentFolderFid = :parent
          )
          AND NOT EXISTS (SELECT 1 FROM work_files WHERE accountId = :id AND workId = library_items.workId)
    """)
    suspend fun deleteEmptyLegacyContainer(id: String, key: String, parent: String)

    @Query("""
        DELETE FROM library_items WHERE accountId = :id AND workId IN (:workIds)
        AND NOT EXISTS (SELECT 1 FROM work_files w WHERE w.accountId = :id AND w.workId = library_items.workId)
    """)
    suspend fun deleteReplaced(id: String, workIds: List<String>)

    @Query("""
        UPDATE library_items SET actualEpisodeCount = (
            SELECT COUNT(DISTINCT CASE WHEN episodeGroupKey = '' THEN 'file:' || fileFid ELSE episodeGroupKey END)
            FROM work_files WHERE accountId = :id AND workId = library_items.workId AND role = 'EPISODE'
        ) WHERE accountId = :id AND mediaType = 'tv' AND workId IN (:workIds)
    """)
    suspend fun recountEpisodes(id: String, workIds: List<String>)

    @Query(DIRECTORY_ITEMS)
    fun observeItems(accountId: String, mediaType: String, dirFid: String): Flow<List<LibraryItemEntity>>

    @Query(DIRECTORY_ITEMS)
    suspend fun listItems(accountId: String, mediaType: String, dirFid: String): List<LibraryItemEntity>

    @Query("""
        SELECT * FROM library_items
        WHERE accountId = :accountId AND mediaType = :mediaType
          AND (title LIKE '%' || :keyword || '%' ESCAPE '\'
            OR rawName LIKE '%' || :keyword || '%' ESCAPE '\')
        ORDER BY updatedAt DESC, fid ASC
    """)
    suspend fun searchItems(accountId: String, mediaType: String, keyword: String): List<LibraryItemEntity>

    @Upsert
    suspend fun upsertAll(items: List<LibraryItemEntity>)

    @Query("SELECT * FROM library_items WHERE accountId = :id AND workId IN (:workIds)")
    suspend fun byWorkIds(id: String, workIds: List<String>): List<LibraryItemEntity>

    @Query("""
        UPDATE library_items SET tmdbId = :tmdbId, seasonNumber = :seasonNumber,
            posterUrl = :posterUrl, year = :year, rating = :rating, overview = :overview,
            tmdbMatched = :tmdbMatched, tmdbCheckedAt = :tmdbCheckedAt, sourceNameHash = :sourceNameHash
        WHERE accountId = :accountId AND mediaType = :mediaType AND dirFid = :dirFid AND fid = :fid
    """)
    suspend fun updateTmdbFields(
        accountId: String, mediaType: String, dirFid: String, fid: String,
        tmdbId: String?, seasonNumber: Int, posterUrl: String?, year: String?,
        rating: String?, overview: String?, tmdbMatched: Boolean, tmdbCheckedAt: Long,
        sourceNameHash: String
    ): Int

    @Query("""
        UPDATE library_items SET actualEpisodeCount = :count
        WHERE accountId = :accountId AND mediaType = :mediaType AND dirFid = :dirFid AND fid = :fid
    """)
    suspend fun updateActualEpisodeCount(
        accountId: String, mediaType: String, dirFid: String, fid: String, count: Int?
    ): Int

    @Query("""
        DELETE FROM library_items
        WHERE accountId = :accountId AND mediaType = :mediaType AND dirFid = :dirFid
          AND syncBatchId != :syncBatchId
    """)
    suspend fun deleteStaleForBatch(
        accountId: String, mediaType: String, dirFid: String, syncBatchId: Long
    ): Int

    @Query("""
        DELETE FROM library_items
        WHERE accountId = :accountId AND mediaType = :mediaType AND dirFid = :dirFid
    """)
    suspend fun deleteForDirectory(accountId: String, mediaType: String, dirFid: String): Int
}

private const val SOURCES = """
    SELECT * FROM media_sources WHERE accountId = :accountId ORDER BY addedAt, sourceKey
"""

@Dao
interface MediaSourceDao {
    @Query("""
        SELECT * FROM scanned_folders WHERE accountId = :id AND sourceKey = :key AND folderFid = :fid
    """)
    suspend fun folder(id: String, key: String, fid: String): ScannedFolderEntity?

    @Query(SOURCES)
    suspend fun list(accountId: String): List<MediaSourceEntity>

    @Query(SOURCES)
    fun observe(accountId: String): Flow<List<MediaSourceEntity>>

    @Query("SELECT * FROM media_sources WHERE accountId = :accountId AND sourceKey = :sourceKey")
    suspend fun get(accountId: String, sourceKey: String): MediaSourceEntity?

    @Query("SELECT * FROM media_sources WHERE accountId = :accountId AND rootFid = :rootFid")
    suspend fun byRoot(accountId: String, rootFid: String): MediaSourceEntity?

    @Upsert
    suspend fun upsert(source: MediaSourceEntity)

    @Query("DELETE FROM media_sources WHERE accountId = :accountId AND sourceKey = :sourceKey")
    suspend fun delete(accountId: String, sourceKey: String): Int

    @Query("""
        UPDATE media_sources SET onlineMetadataEnabled = :enabled, configVersion = configVersion + 1
        WHERE accountId = :accountId AND sourceKey = :sourceKey AND onlineMetadataEnabled != :enabled
    """)
    suspend fun setOnlineMetadataEnabled(accountId: String, sourceKey: String, enabled: Boolean): Int

    @Query("""
        UPDATE media_sources SET enabled = :enabled, configVersion = configVersion + 1
        WHERE accountId = :accountId AND sourceKey = :sourceKey AND enabled != :enabled
    """)
    suspend fun setEnabled(accountId: String, sourceKey: String, enabled: Boolean): Int

    @Query("""
        UPDATE media_sources SET modeHint = :modeHint, configVersion = configVersion + 1
        WHERE accountId = :accountId AND sourceKey = :sourceKey AND modeHint != :modeHint
    """)
    suspend fun setModeHint(accountId: String, sourceKey: String, modeHint: String): Int

    @Query("""
        UPDATE media_sources SET configVersion = configVersion + 1
        WHERE accountId = :accountId AND sourceKey = :sourceKey
    """)
    suspend fun bumpConfigVersion(accountId: String, sourceKey: String): Int

    @Query("UPDATE media_sources SET configVersion = configVersion + 1 WHERE accountId = :accountId")
    suspend fun bumpAllConfigVersions(accountId: String): Int

    @Query("SELECT * FROM excluded_folders WHERE accountId = :accountId ORDER BY addedAt, folderFid")
    suspend fun listExcludedFolders(accountId: String): List<ExcludedFolderEntity>

    @Query("SELECT * FROM excluded_folders WHERE accountId = :accountId ORDER BY addedAt, folderFid")
    fun observeExcludedFolders(accountId: String): Flow<List<ExcludedFolderEntity>>

    @Query("DELETE FROM excluded_folders WHERE accountId = :accountId AND folderFid = :folderFid")
    suspend fun deleteExcludedFolder(accountId: String, folderFid: String): Int

    @Upsert
    suspend fun upsertExcludedFolder(folder: ExcludedFolderEntity)

    @Upsert
    suspend fun upsertScannedFolder(folder: ScannedFolderEntity)

    @Query("SELECT * FROM scanned_folders WHERE accountId = :accountId")
    suspend fun listScannedFolders(accountId: String): List<ScannedFolderEntity>

    @Query("SELECT * FROM source_sync_meta WHERE accountId = :id AND sourceKey = :key")
    suspend fun scanMeta(id: String, key: String): SourceSyncMetaEntity?

    @Upsert
    suspend fun upsertScanMeta(meta: SourceSyncMetaEntity)

    @Query("""
        SELECT * FROM scanned_folders WHERE accountId = :id AND sourceKey = :key AND scanStatus != 'DETACHED'
        ORDER BY lastCompleteCheckAt ASC, folderFid ASC
    """)
    suspend fun foldersForSource(id: String, key: String): List<ScannedFolderEntity>

    @Query("""
        SELECT * FROM scanned_folders WHERE accountId = :id AND sourceKey = :key AND parentFid = :parentFid
    """)
    suspend fun directChildren(id: String, key: String, parentFid: String): List<ScannedFolderEntity>

    @Query("""
        WITH RECURSIVE sub(fid) AS (
            SELECT folderFid FROM scanned_folders
            WHERE accountId = :id AND sourceKey = :key AND folderFid IN (:roots)
            UNION SELECT f.folderFid FROM scanned_folders f JOIN sub s ON f.parentFid = s.fid
            WHERE f.accountId = :id AND f.sourceKey = :key
        )
        UPDATE scanned_folders SET scanStatus = 'DETACHED'
        WHERE accountId = :id AND sourceKey = :key AND folderFid IN (SELECT fid FROM sub)
    """)
    suspend fun detachSubtrees(id: String, key: String, roots: List<String>)

    @Query("""
        UPDATE scanned_folders
        SET parentFid = :parentFid,
            scanStatus = CASE WHEN scanStatus = 'DETACHED' THEN 'PENDING' ELSE scanStatus END
        WHERE accountId = :id AND sourceKey = :key AND folderFid IN (:fids)
          AND (scanStatus = 'DETACHED' OR parentFid != :parentFid)
    """)
    suspend fun reattachChildren(id: String, key: String, parentFid: String, fids: List<String>)

    @Query("""
        WITH RECURSIVE blocked(fid) AS (
            SELECT folderFid FROM excluded_folders WHERE accountId = :id
            UNION SELECT f.folderFid FROM scanned_folders f JOIN blocked b ON f.parentFid = b.fid
                WHERE f.accountId = :id AND f.sourceKey = :key
        )
        SELECT EXISTS (
            SELECT 1 FROM scanned_folders f
            WHERE f.accountId = :id AND f.sourceKey = :key
              AND f.scanStatus IN ('FAILED', 'TRUNCATED', 'CANCELLED', 'PENDING')
              AND f.folderFid NOT IN (SELECT fid FROM blocked)
        )
    """)
    suspend fun hasIncompleteFolders(id: String, key: String): Boolean

    @Query("""
        SELECT lastCompleteCheckAt FROM scanned_folders
        WHERE accountId = :id AND sourceKey = :key AND folderFid = :fid
    """)
    suspend fun lastCompleteCheck(id: String, key: String, fid: String): Long?

    @Query("SELECT folderFid FROM excluded_folders WHERE accountId = :id")
    suspend fun excludedFids(id: String): List<String>

    // UNION also terminates on malformed cycles. Include the incoming parent for newly found folders.
    @Query("""
        WITH RECURSIVE ancestors(fid) AS (
            SELECT :fid UNION SELECT :parent
            UNION SELECT f.parentFid FROM scanned_folders f JOIN ancestors a ON a.fid = f.folderFid
                WHERE f.accountId = :id AND f.sourceKey = :key AND f.parentFid != ''
        )
        SELECT EXISTS (
            SELECT 1 FROM media_sources s
            WHERE s.accountId = :id AND s.sourceKey = :key AND s.enabled = 1 AND s.configVersion = :version
            AND (:batch IS NULL OR :batch = (SELECT latestScanBatchId FROM source_sync_meta
                WHERE accountId = :id AND sourceKey = :key))
            AND NOT EXISTS (SELECT 1 FROM excluded_folders e WHERE e.accountId = :id
                AND (e.folderFid = s.rootFid OR e.folderFid IN (SELECT fid FROM ancestors)))
        )
    """)
    suspend fun canScan(id: String, key: String, version: Long, batch: Long?, fid: String, parent: String): Boolean

    // Use the current file location, falling back to v1 folders only while still unlinked.
    @Query("""
        WITH RECURSIVE detached(fid) AS (
            SELECT folderFid FROM scanned_folders WHERE accountId = :id AND sourceKey = :key AND scanStatus = 'DETACHED'
            UNION SELECT f.folderFid FROM scanned_folders f JOIN detached d ON f.parentFid = d.fid
                WHERE f.accountId = :id AND f.sourceKey = :key
        ), watched AS (
            SELECT m.parentFolderFid AS fid, p.lastWatchedAt AS atMs, i.mediaType AS kind,
                p.completed AS done, p.positionMs AS pos
            FROM watch_progress p
            JOIN work_files w ON w.accountId = p.accountId AND w.fileFid = p.fileFid
            JOIN media_files m ON m.accountId = w.accountId AND m.fileFid = w.fileFid
            JOIN library_items i ON i.accountId = w.accountId AND i.workId = w.workId
            WHERE p.accountId = :id AND m.sourceKey = :key AND m.parentFolderFid NOT IN (SELECT fid FROM detached)
            UNION ALL
            SELECT i.legacyFid, p.lastWatchedAt, i.mediaType, p.completed, p.positionMs
            FROM library_items i JOIN watch_progress p
              ON p.accountId = i.accountId AND p.containerFid = i.legacyFid
            WHERE i.accountId = :id AND i.sourceKey = :key AND i.folder = 1
              AND i.legacyFid NOT IN (SELECT fid FROM detached)
              AND NOT EXISTS (SELECT 1 FROM work_files w WHERE w.accountId = i.accountId AND w.workId = i.workId)
        ), recent AS (
            SELECT fid FROM watched GROUP BY fid ORDER BY MAX(atMs) DESC, fid LIMIT 12
        )
        SELECT fid FROM watched WHERE fid IN (SELECT fid FROM recent) OR (kind = 'tv' AND done = 0 AND pos > 0)
        GROUP BY fid ORDER BY MAX(atMs) DESC, fid
    """)
    suspend fun priorityFolders(id: String, key: String): List<String>

    @Query("UPDATE library_items SET sourceKey = :target WHERE accountId = :id AND sourceKey = :old")
    suspend fun moveWorks(id: String, old: String, target: String)

    @Query("UPDATE media_files SET sourceKey = :target WHERE accountId = :id AND sourceKey = :old")
    suspend fun moveFiles(id: String, old: String, target: String)

    @Query("UPDATE excluded_folders SET sourceKey = :target WHERE accountId = :id AND sourceKey = :old")
    suspend fun moveExclusions(id: String, old: String, target: String)

    // Keep the resolved source's scan state for overlapping folders and batches.
    @Query("UPDATE OR IGNORE scanned_folders SET sourceKey = :target WHERE accountId = :id AND sourceKey = :old")
    suspend fun moveFolders(id: String, old: String, target: String)

    @Query("UPDATE OR IGNORE source_sync_meta SET sourceKey = :target WHERE accountId = :id AND sourceKey = :old")
    suspend fun moveScanState(id: String, old: String, target: String)

    @Query("DELETE FROM scanned_folders WHERE accountId = :id AND sourceKey = :key")
    suspend fun deleteFolders(id: String, key: String)

    @Query("DELETE FROM source_sync_meta WHERE accountId = :id AND sourceKey = :key")
    suspend fun deleteScanState(id: String, key: String)

    @Query("DELETE FROM excluded_folders WHERE accountId = :id AND sourceKey = :key")
    suspend fun deleteExclusions(id: String, key: String)

    @Query("""
        DELETE FROM work_files WHERE accountId = :id AND workId IN
            (SELECT workId FROM library_items WHERE accountId = :id AND sourceKey = :key)
    """)
    suspend fun deleteLinks(id: String, key: String)

    @Query("DELETE FROM media_files WHERE accountId = :id AND sourceKey = :key")
    suspend fun deleteFiles(id: String, key: String)

    @Query("DELETE FROM library_items WHERE accountId = :id AND sourceKey = :key")
    suspend fun deleteWorks(id: String, key: String)
}

// Select only owners and fallback candidates for watched files. An unwatched link
// still closes the fallback for its entire folder.
private const val WATCHED_FILES = "SELECT fileFid FROM watch_progress WHERE accountId = :accountId"
private const val WATCHED_LINKS = "FROM work_files WHERE accountId = :accountId AND fileFid IN ($WATCHED_FILES)"

@Dao
interface WorkFileDao {
    @Upsert
    suspend fun upsertLinks(links: List<WorkFileEntity>)

    @Query("SELECT * FROM work_files WHERE accountId = :id AND workId = :workId ORDER BY sortOrder, fileFid")
    suspend fun listLinksForWork(id: String, workId: String): List<WorkFileEntity>

    @Query("""
        SELECT m.*, w.role, w.sortOrder, w.episodeGroupKey FROM work_files w
        JOIN media_files m ON m.accountId = w.accountId AND m.fileFid = w.fileFid
        WHERE w.accountId = :id AND w.workId = :workId ORDER BY w.sortOrder, w.fileFid
    """)
    suspend fun listWorkFiles(id: String, workId: String): List<WorkMediaFile>

    @Query("""
        SELECT w.* FROM work_files w JOIN media_files m
            ON m.accountId = w.accountId AND m.fileFid = w.fileFid
        WHERE m.accountId = :id AND m.sourceKey = :key AND m.parentFolderFid = :folder
    """)
    suspend fun folderLinks(id: String, key: String, folder: String): List<WorkFileEntity>

    @Query("""
        SELECT fileFid FROM media_files WHERE accountId = :id AND sourceKey = :key AND parentFolderFid = :folder
            AND lastSeenBatchId = :batch
    """)
    suspend fun seenFiles(id: String, key: String, folder: String, batch: Long): List<String>

    @Query("""
        SELECT * FROM media_files WHERE accountId = :id AND sourceKey = :key AND parentFolderFid = :folder
            AND lastSeenBatchId = :batch
    """)
    suspend fun filesForBatch(id: String, key: String, folder: String, batch: Long): List<MediaFileEntity>

    @Query("""
        SELECT * FROM media_files WHERE accountId = :id AND sourceKey = :key AND parentFolderFid = :folder
            AND missingCheckCount < 2
    """)
    suspend fun liveFilesForFolder(id: String, key: String, folder: String): List<MediaFileEntity>

    @Query("SELECT * FROM media_files WHERE accountId = :id AND fileFid IN (:fids)")
    suspend fun filesByFids(id: String, fids: List<String>): List<MediaFileEntity>

    @Query("SELECT DISTINCT workId FROM work_files WHERE accountId = :id AND fileFid IN (:fids)")
    suspend fun owners(id: String, fids: List<String>): List<String>

    @Query("""
        SELECT DISTINCT w.workId FROM work_files w JOIN media_files m
            ON m.accountId = w.accountId AND m.fileFid = w.fileFid
        WHERE w.accountId = :id AND w.workId IN (:workIds)
          AND (m.sourceKey != :key OR m.parentFolderFid != :folder)
    """)
    suspend fun linkedElsewhere(id: String, key: String, folder: String, workIds: List<String>): List<String>

    @Upsert
    suspend fun upsert(link: WorkFileEntity)

    @Upsert
    suspend fun upsertFile(file: MediaFileEntity)

    @Upsert
    suspend fun upsertFiles(files: List<MediaFileEntity>)

    // Files seen anywhere in this batch already carry its id. No unbounded NOT IN parameter list.
    @Query("""
        UPDATE media_files SET missingCheckCount = missingCheckCount + 1, lastMissingBatchId = :batch
        WHERE accountId = :id AND sourceKey = :key AND parentFolderFid = :parent
          AND lastSeenBatchId != :batch AND lastMissingBatchId != :batch
    """)
    suspend fun markMissing(id: String, key: String, parent: String, batch: Long)

    @Query("""
        WITH RECURSIVE hidden(fid) AS (
            SELECT folderFid FROM excluded_folders WHERE accountId = :id
            UNION SELECT f.folderFid FROM scanned_folders f JOIN hidden h ON h.fid = f.parentFid
                WHERE f.accountId = :id AND f.sourceKey = :key
        )
        SELECT fileFid FROM media_files WHERE accountId = :id AND sourceKey = :key
          AND (:parent IS NULL OR parentFolderFid = :parent)
          AND lastMissingBatchId = :batch AND lastSeenBatchId != :batch AND missingCheckCount >= 2
          AND parentFolderFid NOT IN (SELECT fid FROM hidden)
    """)
    suspend fun confirmedMissing(id: String, key: String, parent: String?, batch: Long): List<String>

    @Query("DELETE FROM work_files WHERE accountId = :id AND fileFid IN (:fids)")
    suspend fun deleteFileLinks(id: String, fids: List<String>)

    @Query("DELETE FROM media_files WHERE accountId = :id AND sourceKey = :key AND fileFid IN (:fids)")
    suspend fun deleteMissingFiles(id: String, key: String, fids: List<String>)

    @Query("""
        SELECT i.* FROM work_files w JOIN library_items i
            ON i.accountId = w.accountId AND i.workId = w.workId
        WHERE w.accountId = :accountId AND w.fileFid = :fileFid
    """)
    suspend fun owner(accountId: String, fileFid: String): LibraryItemEntity?

    @Query("SELECT * $WATCHED_LINKS")
    suspend fun watchedLinks(accountId: String): List<WorkFileEntity>

    @Query("SELECT * FROM media_files WHERE accountId = :accountId AND fileFid IN ($WATCHED_FILES)")
    suspend fun watchedFiles(accountId: String): List<MediaFileEntity>

    @Query("""
        SELECT * FROM library_items AS i WHERE i.accountId = :accountId AND (
            i.workId IN (SELECT workId $WATCHED_LINKS) OR
            (i.folder = 1 AND i.legacyFid IN (SELECT containerFid FROM watch_progress WHERE accountId = :accountId)
                AND NOT EXISTS (SELECT 1 FROM work_files w WHERE w.accountId = i.accountId AND w.workId = i.workId))
        )
    """)
    suspend fun watchedWorks(accountId: String): List<LibraryItemEntity>
}

private const val LATEST_UNFINISHED = """
    SELECT * FROM watch_progress
    WHERE accountId = :accountId AND mediaType = :mediaType AND completed = 0 AND positionMs > 0
    ORDER BY lastWatchedAt DESC LIMIT 1
"""

@Dao
interface WatchProgressDao {
    @Query("""
        SELECT * FROM watch_progress
        WHERE accountId = :accountId AND mediaType = :mediaType
          AND containerFid = :containerFid AND fileFid = :fileFid
    """)
    suspend fun get(
        accountId: String, mediaType: String, containerFid: String, fileFid: String
    ): WatchProgressEntity?

    @Query("""
        SELECT * FROM watch_progress
        WHERE accountId = :accountId AND mediaType = :mediaType AND containerFid = :containerFid
        ORDER BY lastWatchedAt DESC LIMIT 1
    """)
    suspend fun latestForContainer(
        accountId: String, mediaType: String, containerFid: String
    ): WatchProgressEntity?

    @Query(LATEST_UNFINISHED)
    suspend fun latestUnfinished(accountId: String, mediaType: String): WatchProgressEntity?

    @Query(LATEST_UNFINISHED)
    fun observeLatestUnfinished(accountId: String, mediaType: String): Flow<WatchProgressEntity?>

    @Query("SELECT * FROM watch_progress WHERE accountId = :accountId ORDER BY lastWatchedAt DESC")
    suspend fun listForAccount(accountId: String): List<WatchProgressEntity>

    @Query("""
        SELECT * FROM watch_progress WHERE accountId = :accountId AND fileFid = :fileFid
        ORDER BY lastWatchedAt DESC LIMIT 1
    """)
    suspend fun latestForFile(accountId: String, fileFid: String): WatchProgressEntity?

    @Upsert
    suspend fun upsert(progress: WatchProgressEntity)

    @Query("DELETE FROM watch_progress WHERE accountId = :accountId")
    suspend fun clearForAccount(accountId: String): Int
}

val MIGRATION_1_2: Migration = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE account_prefs ADD COLUMN sourcesMigrated INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE account_prefs ADD COLUMN filterSmallFiles INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE library_items RENAME TO library_items_v1")
        createTables(db)

        // A first sync can commit pages or a batch before it saves preferences.
        val accounts = mutableListOf<String>()
        db.query("""
            SELECT accountId FROM account_prefs
            UNION SELECT accountId FROM library_items_v1
            UNION SELECT accountId FROM sync_meta
            UNION SELECT accountId FROM watch_progress
        """).use { rows ->
            while (rows.moveToNext()) {
                val id = rows.getString(0)
                if (id.isNotBlank()) accounts.add(id)
            }
        }
        for (id in accounts) migrateSources(db, id)

        db.execSQL("""
            INSERT INTO library_items (
                accountId, mediaType, dirFid, fid, title, rawName, folder, fileType, sizeBytes,
                updatedAt, actualEpisodeCount, syncBatchId, tmdbId, seasonNumber, posterUrl,
                year, rating, overview, tmdbMatched, tmdbCheckedAt, sourceNameHash,
                workId, sourceKey, primaryFolderFid, legacyFid, parentPath, recognitionName,
                genreIds, regionCodes, tmdbStatus, metaEnrichStatus, metaCheckedAt,
                classificationSource, userPinnedMediaType, groupingLocked
            )
            SELECT accountId, mediaType, dirFid, fid, title, rawName, folder, fileType, sizeBytes,
                updatedAt, actualEpisodeCount, syncBatchId, tmdbId, seasonNumber, posterUrl,
                year, rating, overview, tmdbMatched, tmdbCheckedAt, sourceNameHash,
                'v1:' || mediaType || ':' || dirFid || ':' || fid, 'fid:' || dirFid,
                CASE WHEN folder = 1 THEN fid ELSE dirFid END, fid, '', '', '', '',
                CASE
                    WHEN tmdbMatched = 1 AND length(trim(posterUrl)) > 0 THEN 'MATCHED'
                    WHEN tmdbMatched = 1 THEN 'MATCHED_NO_POSTER'
                    WHEN tmdbCheckedAt > 0 THEN 'NO_MATCH'
                    ELSE 'PENDING'
                END, 'PENDING', 0, 'SOURCE_HINT', NULL, 0
            FROM library_items_v1
        """)
        db.execSQL("DROP TABLE library_items_v1")
        migrateSingleFiles(db)
        createIndices(db)
        for (id in accounts) {
            db.execSQL("UPDATE account_prefs SET sourcesMigrated = 1 WHERE accountId = ?", arrayOf(id))
        }
    }

    private fun migrateSources(db: SupportSQLiteDatabase, id: String) {
        val prefs = db.query("SELECT tvDirName, movieDirName, tvDirFid, movieDirFid FROM account_prefs WHERE accountId = ?",
            arrayOf(id)).use { row ->
            if (row.moveToFirst()) AccountPrefEntity(
                id, row.getString(0), row.getString(1), row.getString(2), row.getString(3)
            ) else null
        }
        val names = prefs ?: AccountPrefEntity(id)
        val historyTv = linkedSetOf<String>()
        val historyMovie = linkedSetOf<String>()
        fun collectHistory(type: String, fid: String?) {
            if (fid.isNullOrBlank()) return
            when (type) {
                MediaType.TV -> historyTv.add(fid)
                MediaType.MOVIE -> historyMovie.add(fid)
            }
        }
        // Historical sync_meta and library_items_v1 recover roots when preferences were never saved,
        // without reactivating directories the user explicitly replaced in account_prefs.
        db.query("""
            SELECT mediaType, dirFid FROM sync_meta WHERE accountId = ?
            ORDER BY lastSyncedAt DESC, dirFid
        """, arrayOf(id)).use { rows ->
            while (rows.moveToNext()) collectHistory(rows.getString(0), rows.getString(1))
        }
        db.query("""
            SELECT mediaType, dirFid FROM library_items_v1 WHERE accountId = ?
            GROUP BY mediaType, dirFid ORDER BY MAX(updatedAt) DESC, dirFid
        """, arrayOf(id)).use { rows ->
            while (rows.moveToNext()) collectHistory(rows.getString(0), rows.getString(1))
        }

        val activeTv = if (prefs != null) prefs.tvDirFid?.takeIf { it.isNotBlank() } else historyTv.firstOrNull()
        val activeMovie = if (prefs != null) prefs.movieDirFid?.takeIf { it.isNotBlank() } else historyMovie.firstOrNull()
        if (prefs == null) {
            db.execSQL("""
                INSERT INTO account_prefs (accountId, tvDirName, movieDirName, tvDirFid, movieDirFid)
                VALUES (?, ?, ?, ?, ?)
            """, arrayOf(id, names.tvDirName, names.movieDirName, activeTv, activeMovie))
        }

        fun insert(fid: String?, name: String, mode: String, enabled: Int, onlineMetadata: Int) {
            val key = if (fid == null) "pending:$mode" else "fid:$fid"
            db.execSQL("""
                INSERT INTO media_sources (accountId, sourceKey, rootFid, targetName, displayName,
                    pathText, modeHint, enabled, onlineMetadataEnabled, configVersion, addedAt)
                VALUES (?, ?, ?, ?, ?, '', ?, ?, ?, 1, 0)
            """, arrayOf<Any?>(id, key, fid, name, name, mode, enabled, onlineMetadata))
        }

        val activeRoots = listOfNotNull(activeTv, activeMovie).distinct()
        for (fid in activeRoots) {
            val mode = when {
                fid == activeTv && fid == activeMovie -> SourceModeHint.AUTO
                fid == activeTv -> SourceModeHint.TV
                else -> SourceModeHint.MOVIE
            }
            insert(fid, if (fid == activeTv) names.tvDirName else names.movieDirName, mode, enabled = 1, onlineMetadata = 1)
        }
        if (activeTv == null) insert(null, names.tvDirName, SourceModeHint.TV, enabled = 1, onlineMetadata = 1)
        if (activeMovie == null) insert(null, names.movieDirName, SourceModeHint.MOVIE, enabled = 1, onlineMetadata = 1)

        // Keep superseded historical roots disabled & local-only so legacy rows never vanish,
        // while preventing old directories from being reactivated or stealing the new directory name.
        val activeSet = activeRoots.toHashSet()
        for (fid in (historyTv + historyMovie)) {
            if (fid in activeSet) continue
            val mode = when {
                fid in historyTv && fid in historyMovie -> SourceModeHint.AUTO
                fid in historyTv -> SourceModeHint.TV
                else -> SourceModeHint.MOVIE
            }
            val label = when (mode) {
                SourceModeHint.TV -> "历史剧集目录"
                SourceModeHint.MOVIE -> "历史电影目录"
                else -> "历史目录"
            }
            insert(fid, label, mode, enabled = 0, onlineMetadata = 0)
        }
    }

    private fun migrateSingleFiles(db: SupportSQLiteDatabase) {
        // Older Android SQLite versions lack window functions. Stream one winner per file,
        // retaining both works when a directory appeared on both v1 shelves.
        db.query("""
            SELECT accountId, fid, workId, mediaType FROM library_items WHERE folder = 0
            ORDER BY accountId, fid, updatedAt DESC, workId ASC
        """).use { rows ->
            var lastAccount: String? = null
            var lastFile: String? = null
            while (rows.moveToNext()) {
                val id = rows.getString(0)
                val file = rows.getString(1)
                if (id == lastAccount && file == lastFile) continue
                val role = if (rows.getString(3) == MediaType.TV) WorkFileRole.EPISODE else WorkFileRole.FEATURE
                db.execSQL("""
                    INSERT INTO work_files (accountId, workId, fileFid, role, sortOrder, episodeGroupKey)
                    VALUES (?, ?, ?, ?, 0, '')
                """, arrayOf(id, rows.getString(2), file, role))
                lastAccount = id
                lastFile = file
            }
        }
        db.execSQL("""
            INSERT INTO media_files (accountId, fileFid, sourceKey, parentFolderFid, rawName,
                sizeBytes, updatedAt, lastSeenBatchId, missingCheckCount, lastMissingBatchId)
            SELECT w.accountId, w.fileFid, i.sourceKey, i.dirFid, i.rawName, i.sizeBytes,
                i.updatedAt, i.syncBatchId, 0, 0
            FROM work_files w JOIN library_items i ON i.accountId = w.accountId AND i.workId = w.workId
        """)
    }

    private fun createTables(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `library_items` (`accountId` TEXT NOT NULL, `mediaType` TEXT NOT NULL, " +
            "`dirFid` TEXT NOT NULL, `fid` TEXT NOT NULL, `title` TEXT NOT NULL, `rawName` TEXT NOT NULL, " +
            "`folder` INTEGER NOT NULL, `fileType` INTEGER NOT NULL, `sizeBytes` INTEGER NOT NULL, " +
            "`updatedAt` INTEGER NOT NULL, `actualEpisodeCount` INTEGER, `syncBatchId` INTEGER NOT NULL, " +
            "`tmdbId` TEXT, `seasonNumber` INTEGER NOT NULL, `posterUrl` TEXT, `year` TEXT, `rating` TEXT, " +
            "`overview` TEXT, `tmdbMatched` INTEGER NOT NULL, `tmdbCheckedAt` INTEGER NOT NULL, " +
            "`sourceNameHash` TEXT NOT NULL, `workId` TEXT NOT NULL, `sourceKey` TEXT NOT NULL, " +
            "`primaryFolderFid` TEXT, `legacyFid` TEXT, `parentPath` TEXT NOT NULL, " +
            "`recognitionName` TEXT NOT NULL, `genreIds` TEXT NOT NULL, `regionCodes` TEXT NOT NULL, " +
            "`tmdbStatus` TEXT NOT NULL, `metaEnrichStatus` TEXT NOT NULL, `metaCheckedAt` INTEGER NOT NULL, " +
            "`classificationSource` TEXT NOT NULL, `userPinnedMediaType` TEXT, " +
            "`groupingLocked` INTEGER NOT NULL, PRIMARY KEY(`accountId`, `workId`))"
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `media_sources` (`accountId` TEXT NOT NULL, `sourceKey` TEXT NOT NULL, " +
            "`rootFid` TEXT, `targetName` TEXT NOT NULL, `displayName` TEXT NOT NULL, `pathText` TEXT NOT NULL, " +
            "`modeHint` TEXT NOT NULL, `enabled` INTEGER NOT NULL, `onlineMetadataEnabled` INTEGER NOT NULL, " +
            "`configVersion` INTEGER NOT NULL, `addedAt` INTEGER NOT NULL, PRIMARY KEY(`accountId`, " +
            "`sourceKey`))"
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `excluded_folders` (`accountId` TEXT NOT NULL, " +
            "`folderFid` TEXT NOT NULL, `sourceKey` TEXT NOT NULL, `displayName` TEXT NOT NULL, " +
            "`pathText` TEXT NOT NULL, `addedAt` INTEGER NOT NULL, PRIMARY KEY(`accountId`, `folderFid`))"
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `scanned_folders` (`accountId` TEXT NOT NULL, " +
            "`sourceKey` TEXT NOT NULL, `folderFid` TEXT NOT NULL, `parentFid` TEXT NOT NULL, " +
            "`folderName` TEXT NOT NULL, `pathText` TEXT NOT NULL, `depth` INTEGER NOT NULL, " +
            "`remoteUpdatedAt` INTEGER NOT NULL, `lastCompleteCheckAt` INTEGER NOT NULL, " +
            "`lastScanBatchId` INTEGER NOT NULL, `scanStatus` TEXT NOT NULL, PRIMARY KEY(`accountId`, " +
            "`sourceKey`, `folderFid`))"
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `media_files` (`accountId` TEXT NOT NULL, `fileFid` TEXT NOT NULL, " +
            "`sourceKey` TEXT NOT NULL, `parentFolderFid` TEXT NOT NULL, `rawName` TEXT NOT NULL, " +
            "`sizeBytes` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `lastSeenBatchId` INTEGER NOT NULL, " +
            "`missingCheckCount` INTEGER NOT NULL, `lastMissingBatchId` INTEGER NOT NULL, " +
            "PRIMARY KEY(`accountId`, `fileFid`))"
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `work_files` (`accountId` TEXT NOT NULL, `workId` TEXT NOT NULL, " +
            "`fileFid` TEXT NOT NULL, `role` TEXT NOT NULL, `sortOrder` INTEGER NOT NULL, " +
            "`episodeGroupKey` TEXT NOT NULL, PRIMARY KEY(`accountId`, `workId`, `fileFid`))"
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `source_sync_meta` (`accountId` TEXT NOT NULL, " +
            "`sourceKey` TEXT NOT NULL, `latestScanBatchId` INTEGER NOT NULL, `lastQuickAt` INTEGER NOT NULL, " +
            "`lastFullAt` INTEGER NOT NULL, `rrCursor` INTEGER NOT NULL, PRIMARY KEY(`accountId`, `sourceKey`))"
        )
    }

    private fun createIndices(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_library_items_accountId_mediaType_dirFid_updatedAt_fid` " +
            "ON `library_items` (`accountId`, `mediaType`, `dirFid`, `updatedAt`, `fid`)"
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_library_items_accountId_mediaType_updatedAt_workId` " +
            "ON `library_items` (`accountId`, `mediaType`, `updatedAt`, `workId`)"
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_library_items_accountId_mediaType_title` " +
            "ON `library_items` (`accountId`, `mediaType`, `title`)"
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_library_items_accountId_sourceKey` " +
            "ON `library_items` (`accountId`, `sourceKey`)"
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_watch_progress_accountId_fileFid_lastWatchedAt` " +
            "ON `watch_progress` (`accountId`, `fileFid`, `lastWatchedAt`)"
        )
        db.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_media_sources_accountId_rootFid` " +
            "ON `media_sources` (`accountId`, `rootFid`)"
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_scanned_folders_accountId_sourceKey_lastCompleteCheckAt` " +
            "ON `scanned_folders` (`accountId`, `sourceKey`, `lastCompleteCheckAt`)"
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_media_files_accountId_sourceKey_parentFolderFid` " +
            "ON `media_files` (`accountId`, `sourceKey`, `parentFolderFid`)"
        )
        db.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_work_files_accountId_fileFid` " +
            "ON `work_files` (`accountId`, `fileFid`)"
        )
    }
}

object AccountSessionStatus {
    const val ACTIVE = "ACTIVE"
    const val EXPIRED = "EXPIRED"
}

@Entity(tableName = "saved_accounts", primaryKeys = ["accountId"], indices = [Index(value = ["lastActiveAt"])])
data class SavedAccountEntity(
    val accountId: String,
    val displayName: String,
    val alias: String = "",
    val avatarUrl: String? = null,
    val vipLabel: String? = null,
    val sessionStatus: String = AccountSessionStatus.ACTIVE,
    val credentialVersion: Long = 1L,
    val isActive: Boolean = false,
    val addedAt: Long = 0L,
    val lastActiveAt: Long = 0L
) {
    val label: String get() = alias.ifBlank { displayName.ifBlank { "夸克账号" } }
    override fun toString() = "SavedAccountEntity(status=$sessionStatus, active=$isActive)"
}

val MIGRATION_2_3: Migration = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS saved_accounts (
                accountId TEXT NOT NULL PRIMARY KEY, displayName TEXT NOT NULL, alias TEXT NOT NULL,
                avatarUrl TEXT, vipLabel TEXT, sessionStatus TEXT NOT NULL, credentialVersion INTEGER NOT NULL,
                isActive INTEGER NOT NULL, addedAt INTEGER NOT NULL, lastActiveAt INTEGER NOT NULL
            )
        """.trimIndent())
        db.execSQL("CREATE INDEX IF NOT EXISTS index_saved_accounts_lastActiveAt ON saved_accounts (lastActiveAt)")
    }
}

private const val SAVED_ACCOUNTS = "SELECT * FROM saved_accounts ORDER BY isActive DESC, lastActiveAt DESC, addedAt"

@Dao
interface SavedAccountDao {
    @Query(SAVED_ACCOUNTS)
    fun observe(): Flow<List<SavedAccountEntity>>

    @Query(SAVED_ACCOUNTS)
    suspend fun list(): List<SavedAccountEntity>

    @Query("SELECT * FROM saved_accounts WHERE accountId = :id")
    suspend fun get(id: String): SavedAccountEntity?

    @Upsert
    suspend fun upsert(account: SavedAccountEntity)

    @Query("UPDATE saved_accounts SET isActive = 0 WHERE isActive = 1 AND accountId != :id")
    suspend fun deactivateOthers(id: String)

    @Query("UPDATE saved_accounts SET isActive = 1, lastActiveAt = :now WHERE accountId = :id")
    suspend fun activate(id: String, now: Long): Int

    @Query("""
        UPDATE saved_accounts SET displayName = COALESCE(:name, displayName),
            avatarUrl = COALESCE(:avatar, avatarUrl),
            vipLabel = COALESCE(:vip, vipLabel),
            lastActiveAt = CASE WHEN isActive THEN MAX(lastActiveAt, :now) ELSE lastActiveAt END
        WHERE accountId = :id
    """)
    suspend fun refresh(id: String, name: String?, avatar: String?, vip: String?, now: Long): Int

    @Query("UPDATE saved_accounts SET sessionStatus = :status WHERE accountId = :id")
    suspend fun status(id: String, status: String): Int

    @Query("UPDATE saved_accounts SET alias = :alias WHERE accountId = :id")
    suspend fun alias(id: String, alias: String): Int

    @Query("DELETE FROM saved_accounts WHERE accountId = :id")
    suspend fun remove(id: String)

    @Query("DELETE FROM account_prefs WHERE accountId = :id")
    suspend fun clearAccountPrefs(id: String)

    @Query("DELETE FROM media_sources WHERE accountId = :id")
    suspend fun clearMediaSources(id: String)

    @Query("DELETE FROM excluded_folders WHERE accountId = :id")
    suspend fun clearExcludedFolders(id: String)

    @Query("DELETE FROM scanned_folders WHERE accountId = :id")
    suspend fun clearScannedFolders(id: String)

    @Query("DELETE FROM media_files WHERE accountId = :id")
    suspend fun clearMediaFiles(id: String)

    @Query("DELETE FROM library_items WHERE accountId = :id")
    suspend fun clearLibraryItems(id: String)

    @Query("DELETE FROM work_files WHERE accountId = :id")
    suspend fun clearWorkFiles(id: String)

    @Query("DELETE FROM watch_progress WHERE accountId = :id")
    suspend fun clearWatchProgress(id: String)

    @Query("DELETE FROM sync_meta WHERE accountId = :id")
    suspend fun clearSyncMeta(id: String)

    @Query("DELETE FROM source_sync_meta WHERE accountId = :id")
    suspend fun clearSourceSyncMeta(id: String)
}

@Entity(tableName = "media_collections", primaryKeys = ["accountId", "collectionId"])
data class MediaCollectionEntity(
    val accountId: String,
    val collectionId: String,
    val sourceType: String,
    val name: String,
    val displayNameOverride: String? = null,
    val overview: String? = null,
    val posterUrl: String? = null,
    val backdropUrl: String? = null,
    @ColumnInfo(defaultValue = "1") val collapsed: Boolean = true,
    val updatedAt: Long = 0L,
    @ColumnInfo(defaultValue = "'PENDING'") val metaStatus: String = MetaEnrichStatus.PENDING
) {
    override fun toString() = "MediaCollectionEntity"

    fun toCollectionRecord() = CollectionRecord(
        collectionId, sourceType, name, displayNameOverride, overview, posterUrl, backdropUrl, collapsed, updatedAt, metaStatus
    )
}

fun LibraryItemEntity.toGroupingHints() = WorkGroupingHints(
    seriesTitle, seriesPosterUrl, explicitSeasonNumber, tmdbCollectionId, collectionOverride, customCollectionId, groupHidden
)

@Dao
interface MediaCollectionDao {
    @Query("SELECT * FROM media_collections WHERE accountId = :id ORDER BY collectionId")
    fun observe(id: String): Flow<List<MediaCollectionEntity>>

    @Query("SELECT * FROM media_collections WHERE accountId = :id ORDER BY collectionId")
    suspend fun list(id: String): List<MediaCollectionEntity>

    @Query("SELECT * FROM media_collections WHERE accountId = :id AND collectionId = :collectionId")
    suspend fun get(id: String, collectionId: String): MediaCollectionEntity?

    @Upsert
    suspend fun upsert(row: MediaCollectionEntity)

    @Query("DELETE FROM media_collections WHERE accountId = :id AND collectionId = :collectionId")
    suspend fun delete(id: String, collectionId: String)

    @Query("DELETE FROM media_collections WHERE accountId = :id")
    suspend fun clear(id: String)

    @Query("UPDATE media_collections SET displayNameOverride = :name WHERE accountId = :id AND collectionId = :collectionId")
    suspend fun rename(id: String, collectionId: String, name: String?): Int

    @Query("UPDATE media_collections SET collapsed = :collapsed WHERE accountId = :id AND collectionId = :collectionId")
    suspend fun setCollapsed(id: String, collectionId: String, collapsed: Boolean): Int
}

val MIGRATION_3_4: Migration = object : Migration(3, 4) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE library_items ADD COLUMN seriesTitle TEXT DEFAULT NULL")
        db.execSQL("ALTER TABLE library_items ADD COLUMN seriesPosterUrl TEXT DEFAULT NULL")
        db.execSQL("ALTER TABLE library_items ADD COLUMN explicitSeasonNumber INTEGER DEFAULT NULL")
        db.execSQL("ALTER TABLE library_items ADD COLUMN tmdbCollectionId TEXT DEFAULT NULL")
        db.execSQL("ALTER TABLE library_items ADD COLUMN collectionLookupStatus TEXT NOT NULL DEFAULT 'PENDING'")
        db.execSQL("ALTER TABLE library_items ADD COLUMN collectionOverride TEXT NOT NULL DEFAULT 'INHERIT'")
        db.execSQL("ALTER TABLE library_items ADD COLUMN customCollectionId TEXT DEFAULT NULL")
        db.execSQL("ALTER TABLE library_items ADD COLUMN groupHidden INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE account_prefs ADD COLUMN groupMultiSeasonTv INTEGER NOT NULL DEFAULT 1")
        db.execSQL("ALTER TABLE account_prefs ADD COLUMN groupMovieCollections INTEGER NOT NULL DEFAULT 1")
        db.execSQL("CREATE INDEX index_library_items_accountId_mediaType_tmdbId ON library_items (accountId, mediaType, tmdbId)")
        db.execSQL("CREATE INDEX index_library_items_accountId_mediaType_tmdbCollectionId ON library_items (accountId, mediaType, tmdbCollectionId)")
        db.execSQL("""
            CREATE TABLE media_collections (
                accountId TEXT NOT NULL, collectionId TEXT NOT NULL, sourceType TEXT NOT NULL,
                name TEXT NOT NULL, displayNameOverride TEXT, overview TEXT, posterUrl TEXT, backdropUrl TEXT,
                collapsed INTEGER NOT NULL DEFAULT 1, updatedAt INTEGER NOT NULL,
                metaStatus TEXT NOT NULL DEFAULT 'PENDING', PRIMARY KEY(accountId, collectionId)
            )
        """.trimIndent())
    }
}

@Database(
    entities = [
        AccountPrefEntity::class, SyncMetaEntity::class, LibraryItemEntity::class, WatchProgressEntity::class,
        MediaSourceEntity::class, ExcludedFolderEntity::class, ScannedFolderEntity::class,
        MediaFileEntity::class, WorkFileEntity::class, SourceSyncMetaEntity::class, SavedAccountEntity::class,
        MediaCollectionEntity::class
    ],
    version = 4,
    exportSchema = true
)
abstract class MediaDatabase : RoomDatabase() {
    abstract fun mediaCollectionDao(): MediaCollectionDao
    abstract fun savedAccountDao(): SavedAccountDao
    abstract fun accountPrefDao(): AccountPrefDao
    abstract fun syncMetaDao(): SyncMetaDao
    abstract fun libraryDao(): LibraryDao
    abstract fun watchProgressDao(): WatchProgressDao
    abstract fun mediaSourceDao(): MediaSourceDao
    abstract fun workFileDao(): WorkFileDao

    companion object {
        @JvmStatic
        fun create(context: Context): MediaDatabase =
            Room.databaseBuilder(context.applicationContext, MediaDatabase::class.java, "quark_media.db")
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
                .build()
    }
}
