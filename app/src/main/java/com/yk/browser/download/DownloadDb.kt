package com.yk.browser.download

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Update
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

/** v1 -> v2: HLS downloads — new columns, old rows keep kind="FILE". No data loss. */
val MIGRATION_1_2: Migration = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE downloads ADD COLUMN kind TEXT NOT NULL DEFAULT 'FILE'")
        db.execSQL("ALTER TABLE downloads ADD COLUMN extra TEXT")
    }
}

/** Download states. RUNNING rows are treated as PAUSED after an app restart. */
object DownloadStatus {
    const val QUEUED = "QUEUED"
    const val RUNNING = "RUNNING"
    const val PAUSED = "PAUSED"
    const val PAUSED_NO_NETWORK = "PAUSED_NO_NETWORK"
    const val COMPLETED = "COMPLETED"
    const val FAILED = "FAILED"
}

@Entity(tableName = "downloads")
data class DownloadEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val url: String,
    val fileName: String,
    val mimeType: String,
    /** -1 = unknown (server gave no size; single-connection download). */
    val totalBytes: Long = -1,
    val downloadedBytes: Long = 0,
    val status: String = DownloadStatus.QUEUED,
    val etag: String? = null,
    val lastModified: String? = null,
    /** MediaStore content URI (API 29+). */
    val fileUri: String? = null,
    /** Direct file path (API 24-28 only). */
    val filePath: String? = null,
    val incognito: Boolean = false,
    val referer: String? = null,
    val userAgent: String? = null,
    val cookie: String? = null,
    val errorMessage: String? = null,
    /** "FILE" (fast multi-connection engine) or "HLS" (HlsDownloader). */
    val kind: String = "FILE",
    /** HLS state as JSON: variantUrl, totalSegments, nextIndex, isFmp4. */
    val extra: String? = null,
    val createdAt: Long = System.currentTimeMillis()
)

/** One byte range of a download. end is inclusive; downloaded counts bytes written. */
@Entity(tableName = "segments")
data class SegmentEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val downloadId: Long,
    val start: Long,
    val end: Long,
    val downloaded: Long = 0
)

@Dao
interface DownloadDao {
    @Query("SELECT * FROM downloads ORDER BY createdAt DESC")
    fun getAll(): Flow<List<DownloadEntity>>

    @Query("SELECT * FROM downloads ORDER BY createdAt DESC")
    suspend fun getAllOnce(): List<DownloadEntity>

    @Query("SELECT * FROM downloads WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): DownloadEntity?

    @Query("SELECT * FROM downloads WHERE status IN ('RUNNING','QUEUED')")
    suspend fun getActive(): List<DownloadEntity>

    @Query("SELECT * FROM downloads WHERE status = :status")
    suspend fun getByStatus(status: String): List<DownloadEntity>

    @Insert
    suspend fun insert(d: DownloadEntity): Long

    @Update
    suspend fun update(d: DownloadEntity)

    @Query("UPDATE downloads SET status = :status WHERE id = :id")
    suspend fun setStatus(id: Long, status: String)

    @Query("UPDATE downloads SET downloadedBytes = :downloaded WHERE id = :id")
    suspend fun setDownloaded(id: Long, downloaded: Long)

    @Query("UPDATE downloads SET extra = :extra WHERE id = :id")
    suspend fun setExtra(id: Long, extra: String?)

    @Query("DELETE FROM downloads WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM downloads")
    suspend fun deleteAll()

    @Query("SELECT * FROM segments WHERE downloadId = :downloadId ORDER BY start ASC")
    suspend fun getSegments(downloadId: Long): List<SegmentEntity>

    @Insert
    suspend fun insertSegment(s: SegmentEntity): Long

    @Update
    suspend fun updateSegment(s: SegmentEntity)

    @Query("UPDATE segments SET downloaded = :downloaded WHERE id = :id")
    suspend fun setSegmentDownloaded(id: Long, downloaded: Long)

    @Query("UPDATE segments SET end = :end WHERE id = :id")
    suspend fun setSegmentEnd(id: Long, end: Long)

    @Query("DELETE FROM segments WHERE downloadId = :downloadId")
    suspend fun deleteSegments(downloadId: Long)

    @Query("DELETE FROM segments WHERE id = :id")
    suspend fun deleteSegment(id: Long)
}

/** Separate database from the vault (AppDatabase) — download state only. */
@Database(entities = [DownloadEntity::class, SegmentEntity::class], version = 2, exportSchema = false)
abstract class DownloadDatabase : RoomDatabase() {
    abstract fun downloadDao(): DownloadDao

    companion object {
        @Volatile
        private var INSTANCE: DownloadDatabase? = null

        fun get(context: Context): DownloadDatabase =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    DownloadDatabase::class.java,
                    "ykdownloads.db"
                ).addMigrations(MIGRATION_1_2).build().also { INSTANCE = it }
            }
    }
}
