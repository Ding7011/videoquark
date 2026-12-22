package com.quarkmedia.player.data.local

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

object MediaType {
    const val TV = "tv"
    const val MOVIE = "movie"

    internal fun isValid(value: String) = value == TV || value == MOVIE
}

@Entity(tableName = "account_prefs", primaryKeys = ["accountId"])
data class AccountPrefEntity(
    val accountId: String,
    val tvDirName: String = "电视剧",
    val movieDirName: String = "电影",
    val tvDirFid: String? = null,
    val movieDirFid: String? = null
) {
    override fun toString() = "AccountPrefEntity"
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

@Entity(
    tableName = "library_items",
    primaryKeys = ["accountId", "mediaType", "dirFid", "fid"],
    indices = [
        Index(value = ["accountId", "mediaType", "dirFid", "updatedAt", "fid"]),
        Index(value = ["accountId", "mediaType", "title"])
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
    val sourceNameHash: String = ""
) {
    init { require(MediaType.isValid(mediaType)) }
    override fun toString() = "LibraryItemEntity"
}

@Entity(
    tableName = "watch_progress",
    primaryKeys = ["accountId", "mediaType", "containerFid", "fileFid"],
    indices = [Index(value = ["accountId", "mediaType", "lastWatchedAt"])]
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

@Dao
interface LibraryDao {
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

    @Upsert
    suspend fun upsert(progress: WatchProgressEntity)

    @Query("DELETE FROM watch_progress WHERE accountId = :accountId")
    suspend fun clearForAccount(accountId: String): Int
}

@Database(
    entities = [AccountPrefEntity::class, SyncMetaEntity::class, LibraryItemEntity::class, WatchProgressEntity::class],
    version = 1,
    exportSchema = true
)
abstract class MediaDatabase : RoomDatabase() {
    abstract fun accountPrefDao(): AccountPrefDao
    abstract fun syncMetaDao(): SyncMetaDao
    abstract fun libraryDao(): LibraryDao
    abstract fun watchProgressDao(): WatchProgressDao

    companion object {
        @JvmStatic
        fun create(context: Context): MediaDatabase =
            Room.databaseBuilder(context.applicationContext, MediaDatabase::class.java, "quark_media.db").build()
    }
}
