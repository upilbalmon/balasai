package com.example.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Update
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

@Database(entities = [ReplyLogEntity::class], version = 1, exportSchema = false)
abstract class AppDatabase : RoomDatabase() {
    abstract fun replyLogDao(): ReplyLogDao

    companion object {
        @Volatile
        private var instance: AppDatabase? = null

        fun getInstance(context: Context): AppDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "balasai_logs.db"
                ).fallbackToDestructiveMigration(dropAllTables = true).build().also { instance = it }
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
