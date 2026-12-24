package com.example.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Update
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.example.model.ImportantChatStatus
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "reply_logs")
data class ReplyLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val packageName: String,
    val appLabel: String,
    val senderName: String,
    val incomingMessage: String,
    val replyMessage: String = "",
    val providerName: String = "",
    val modelId: String = "",
    val status: String,
    val reason: String = "",
    val latencyMs: Long = 0,
    val isSimulated: Boolean = false,
    val timestamp: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "important_chats",
    indices = [Index(value = ["senderKey"])]
)
data class ImportantChatEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val senderKey: String,
    val timestamp: Long = System.currentTimeMillis(),
    val senderName: String,
    val packageName: String,
    val appLabel: String,
    val category: String,
    val summary: String,
    val originalMessage: String,
    val botReply: String = "",
    val messageCount: Int = 1,
    val status: String = ImportantChatStatus.BARU.name
)

@Dao
interface ReplyLogDao {
    @Query("SELECT * FROM reply_logs ORDER BY timestamp DESC")
    fun getAllLogs(): Flow<List<ReplyLogEntity>>

    @Query("SELECT * FROM reply_logs WHERE id = :id LIMIT 1")
    suspend fun getLogById(id: Long): ReplyLogEntity?

    @Query(
        """
        SELECT * FROM reply_logs
        WHERE senderName = :senderName
          AND packageName = :packageName
          AND status = 'SENT'
          AND isSimulated = 0
          AND timestamp >= :sinceTimestamp
        ORDER BY timestamp DESC
        LIMIT :limit
        """
    )
    suspend fun getRecentSentLogsForSender(
        senderName: String,
        packageName: String,
        sinceTimestamp: Long,
        limit: Int = 5
    ): List<ReplyLogEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertLog(log: ReplyLogEntity): Long

    @Update
    suspend fun updateLog(log: ReplyLogEntity)

    @Query("DELETE FROM reply_logs WHERE id = :id")
    suspend fun deleteLogById(id: Long)

    @Query("DELETE FROM reply_logs")
    suspend fun clearAllLogs()
}

@Dao
interface ImportantChatDao {
    @Query("SELECT * FROM important_chats ORDER BY timestamp DESC")
    fun getAllImportantChats(): Flow<List<ImportantChatEntity>>

    @Query("SELECT COUNT(*) FROM important_chats WHERE status != 'SELESAI'")
    fun getUnresolvedCount(): Flow<Int>

    @Query("SELECT * FROM important_chats WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): ImportantChatEntity?

    @Query(
        """
        SELECT * FROM important_chats
        WHERE senderKey = :senderKey
          AND status != 'SELESAI'
        ORDER BY timestamp DESC
        LIMIT 1
        """
    )
    suspend fun getLatestUnresolvedBySenderKey(senderKey: String): ImportantChatEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entity: ImportantChatEntity): Long

    @Update
    suspend fun update(entity: ImportantChatEntity)

    @Query("UPDATE important_chats SET status = :status WHERE id = :id")
    suspend fun updateStatus(id: Long, status: String)

    @Query("DELETE FROM important_chats WHERE id = :id")
    suspend fun deleteById(id: Long)
}

@Database(
    entities = [ReplyLogEntity::class, ImportantChatEntity::class],
    version = 2,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun replyLogDao(): ReplyLogDao
    abstract fun importantChatDao(): ImportantChatDao

    companion object {
        @Volatile
        private var instance: AppDatabase? = null

        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `important_chats` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `senderKey` TEXT NOT NULL,
                        `timestamp` INTEGER NOT NULL,
                        `senderName` TEXT NOT NULL,
                        `packageName` TEXT NOT NULL,
                        `appLabel` TEXT NOT NULL,
                        `category` TEXT NOT NULL,
                        `summary` TEXT NOT NULL,
                        `originalMessage` TEXT NOT NULL,
                        `botReply` TEXT NOT NULL,
                        `messageCount` INTEGER NOT NULL,
                        `status` TEXT NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_important_chats_senderKey` ON `important_chats` (`senderKey`)"
                )
            }
        }

        fun getInstance(context: Context): AppDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "balasai_logs.db"
                ).addMigrations(MIGRATION_1_2).build().also { instance = it }
            }
        }
    }
}

class ReplyLogRepository(private val dao: ReplyLogDao) {
    val allLogs: Flow<List<ReplyLogEntity>> = dao.getAllLogs()

    suspend fun getById(id: Long): ReplyLogEntity? = dao.getLogById(id)

    suspend fun getRecentSentForSender(
        senderName: String,
        packageName: String,
        windowMs: Long = CONVERSATION_MEMORY_WINDOW_MS,
        limit: Int = CONVERSATION_MEMORY_LIMIT,
        nowMs: Long = System.currentTimeMillis()
    ): List<ReplyLogEntity> = dao.getRecentSentLogsForSender(
        senderName = senderName,
        packageName = packageName,
        sinceTimestamp = nowMs - windowMs,
        limit = limit
    )

    suspend fun insert(log: ReplyLogEntity): Long = dao.insertLog(log)

    suspend fun update(log: ReplyLogEntity) = dao.updateLog(log)

    suspend fun deleteById(id: Long) = dao.deleteLogById(id)

    suspend fun clearAll() = dao.clearAllLogs()

    companion object {
        const val CONVERSATION_MEMORY_WINDOW_MS = 30 * 60 * 1000L
        const val CONVERSATION_MEMORY_LIMIT = 5
    }
}
