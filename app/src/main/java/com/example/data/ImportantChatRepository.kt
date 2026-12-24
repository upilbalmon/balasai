package com.example.data

import com.example.model.ImportantCategory
import com.example.model.ImportantChatStatus
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class ImportantChatUpsertResult(
    val id: Long,
    val mergedCategory: ImportantCategory,
    val messageCount: Int,
    val combinedMessage: String,
    val summary: String,
    val status: ImportantChatStatus,
    val wasMerged: Boolean
)

/**
 * Repository lokal untuk tabel Chat Penting.
 * Menggabungkan permintaan yang belum selesai dari pengirim yang sama
 * dengan mempertahankan kategori berprioritas paling tinggi.
 */
class ImportantChatRepository(
    private val dao: ImportantChatDao,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private val mergeMutex = Mutex()

    val allChats: Flow<List<ImportantChatEntity>> = dao.getAllImportantChats()
        .map { list -> sortByPriorityThenNewest(list) }

    val unresolvedCount: Flow<Int> = dao.getUnresolvedCount()

    suspend fun getById(id: Long): ImportantChatEntity? = dao.getById(id)

    suspend fun getLatestUnresolvedBySenderKey(senderKey: String): ImportantChatEntity? =
        dao.getLatestUnresolvedBySenderKey(senderKey)

    suspend fun recordOrMerge(
        senderKey: String,
        senderName: String,
        packageName: String,
        appLabel: String,
        category: ImportantCategory,
        summary: String,
        incomingMessage: String,
        botReply: String = "",
        timestamp: Long = clock()
    ): ImportantChatUpsertResult = mergeMutex.withLock {
        val cleanIncoming = incomingMessage.trim()
        val cleanSummary = summary.trim().ifBlank { buildFallbackSummary(category, cleanIncoming) }
        val cleanReply = botReply.trim()

        val existing = dao.getLatestUnresolvedBySenderKey(senderKey)
        if (existing != null) {
            val existingCategory = ImportantCategory.fromName(existing.category)
            val winningCategory = ImportantCategory.higherPriority(existingCategory, category)
            val updatedCount = existing.messageCount + 1
            val combinedMessage = appendMessage(existing.originalMessage, cleanIncoming)
            val updatedSummary = when {
                category.priority < existingCategory.priority -> cleanSummary
                cleanSummary.isNotBlank() && existing.summary.isBlank() -> cleanSummary
                category == existingCategory && cleanSummary.isNotBlank() -> cleanSummary
                else -> existing.summary
            }
            val updatedReply = if (cleanReply.isNotBlank()) cleanReply else existing.botReply

            val updated = existing.copy(
                timestamp = timestamp,
                senderName = senderName.ifBlank { existing.senderName },
                appLabel = appLabel.ifBlank { existing.appLabel },
                category = winningCategory.name,
                summary = updatedSummary.take(MAX_SUMMARY_CHARS),
                originalMessage = combinedMessage,
                botReply = updatedReply,
                messageCount = updatedCount
            )
            dao.update(updated)
            return@withLock ImportantChatUpsertResult(
                id = existing.id,
                mergedCategory = winningCategory,
                messageCount = updatedCount,
                combinedMessage = combinedMessage,
                summary = updated.summary,
                status = ImportantChatStatus.fromString(updated.status),
                wasMerged = true
            )
        }

        val entity = ImportantChatEntity(
            senderKey = senderKey,
            timestamp = timestamp,
            senderName = senderName,
            packageName = packageName,
            appLabel = appLabel,
            category = category.name,
            summary = cleanSummary.take(MAX_SUMMARY_CHARS),
            originalMessage = cleanIncoming.take(MAX_ORIGINAL_MESSAGE_CHARS),
            botReply = cleanReply,
            messageCount = 1,
            status = ImportantChatStatus.BARU.name
        )
        val newId = dao.insert(entity)
        return@withLock ImportantChatUpsertResult(
            id = newId,
            mergedCategory = category,
            messageCount = 1,
            combinedMessage = entity.originalMessage,
            summary = entity.summary,
            status = ImportantChatStatus.BARU,
            wasMerged = false
        )
    }

    suspend fun updateStatus(id: Long, status: ImportantChatStatus) {
        dao.updateStatus(id, status.name)
    }

    suspend fun deleteById(id: Long) {
        dao.deleteById(id)
    }

    companion object {
        const val MAX_ORIGINAL_MESSAGE_CHARS = 2000
        const val MAX_SUMMARY_CHARS = 200

        fun sortByPriorityThenNewest(items: List<ImportantChatEntity>): List<ImportantChatEntity> =
            items.sortedWith(
                compareBy<ImportantChatEntity> { ImportantCategory.fromName(it.category).priority }
                    .thenByDescending { it.timestamp }
            )

        fun buildFallbackSummary(category: ImportantCategory, message: String): String {
            val singleLine = message.replace(Regex("\\s+"), " ").trim()
            if (singleLine.isEmpty()) return category.label
            return if (singleLine.length <= 120) singleLine else singleLine.take(117).trimEnd() + "…"
        }

        private fun appendMessage(existing: String, incoming: String): String {
            val cleanExisting = existing.trim()
            val cleanIncoming = incoming.trim()
            if (cleanIncoming.isEmpty()) return cleanExisting
            if (cleanExisting.isEmpty()) return cleanIncoming.take(MAX_ORIGINAL_MESSAGE_CHARS)
            val lines = cleanExisting.lines().filter { it.isNotBlank() }
            if (lines.lastOrNull()?.equals(cleanIncoming, ignoreCase = false) == true) {
                return cleanExisting
            }
            val merged = "$cleanExisting\n$cleanIncoming"
            return if (merged.length <= MAX_ORIGINAL_MESSAGE_CHARS) {
                merged
            } else {
                merged.takeLast(MAX_ORIGINAL_MESSAGE_CHARS).substringAfter('\n', missingDelimiterValue = merged.takeLast(MAX_ORIGINAL_MESSAGE_CHARS))
            }
        }
    }
}
