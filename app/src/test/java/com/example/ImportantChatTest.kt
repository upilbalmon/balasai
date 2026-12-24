package com.example

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.AppDatabase
import com.example.data.CustomRulesManager
import com.example.data.ImportantChatRepository
import com.example.model.ImportantCategory
import com.example.model.ImportantChatStatus
import com.example.model.OwnerHandoffDefaults
import com.example.model.ReplyLength
import com.example.service.OwnerAlertNotifier
import com.example.service.OwnerHandoffManager
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ImportantChatTest {

    private lateinit var context: Context
    private lateinit var database: AppDatabase
    private lateinit var repository: ImportantChatRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repository = ImportantChatRepository(database.importantChatDao())
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun kecemplungAir_detectedAsMendesakAndBeatsLowerPriority() {
        val phrases = OwnerHandoffDefaults.DEFAULT_TRIGGER_PHRASES

        val match = OwnerHandoffManager.findMatchingPhraseWithCategory("HP kecemplung air", phrases)
        assertNotNull(match)
        assertEquals(ImportantCategory.MENDESAK, match?.category)

        val multiMatch = OwnerHandoffManager.findMatchingPhraseWithCategory(
            "owner tolong, HP kecemplung air sekarang",
            phrases
        )
        assertNotNull(multiMatch)
        assertEquals(ImportantCategory.MENDESAK, multiMatch?.category)
    }

    @Test
    fun parseAndStripAiReply_stripsValidAndBrokenTagsAndNeverLeaksTag() {
        val valid = OwnerHandoffManager.parseAndStripAiReply(
            "Baik Kak, kami cek dulu ya.\n[ADMIN|MENDESAK|HP pelanggan kena air]"
        )
        assertEquals("Baik Kak, kami cek dulu ya.", valid.cleanReply)
        assertFalse(valid.cleanReply.contains("[ADMIN", ignoreCase = true))
        assertEquals(ImportantCategory.MENDESAK, valid.detection?.category)
        assertEquals("HP pelanggan kena air", valid.detection?.summary)

        val broken = OwnerHandoffManager.parseAndStripAiReply(
            "Mohon tunggu sebentar Kak.\n[ADMIN|KOMPLAIN|LCD pecah lagi setelah"
        )
        assertEquals("Mohon tunggu sebentar Kak.", broken.cleanReply)
        assertFalse(broken.cleanReply.contains("[ADMIN", ignoreCase = true))
        assertEquals(ImportantCategory.KOMPLAIN, broken.detection?.category)

        val truncatedPrefix = OwnerHandoffManager.parseAndStripAiReply("Siap Kak, nanti dikabari. [ADM")
        assertEquals("Siap Kak, nanti dikabari.", truncatedPrefix.cleanReply)
        assertFalse(truncatedPrefix.cleanReply.contains("[ADM", ignoreCase = true))

        val barePipe = OwnerHandoffManager.parseAndStripAiReply("Baik Kak.\n[ADMIN|")
        assertEquals("Baik Kak.", barePipe.cleanReply)
        assertFalse(barePipe.cleanReply.contains("ADMIN", ignoreCase = true))

        val lowerSpaced = OwnerHandoffManager.parseAndStripAiReply(
            "Tunggu info harga ya Kak.\n[ admin | cek_harga | LCD iPhone 15 ]"
        )
        assertEquals("Tunggu info harga ya Kak.", lowerSpaced.cleanReply)
        assertEquals(ImportantCategory.CEK_HARGA, lowerSpaced.detection?.category)
        assertEquals("LCD iPhone 15", lowerSpaced.detection?.summary)

        val tagOnly = OwnerHandoffManager.parseAndStripAiReply("[ADMIN|CARI_ADMIN|Cari owner]")
        assertEquals("", tagOnly.cleanReply)
        assertEquals(ImportantCategory.CARI_ADMIN, tagOnly.detection?.category)

        val noTag = OwnerHandoffManager.parseAndStripAiReply("Halo Kak, toko buka jam 09.00.")
        assertEquals("Halo Kak, toko buka jam 09.00.", noTag.cleanReply)
        assertNull(noTag.detection)
    }

    @Test
    fun mergeUnresolvedFromSameSender_keepsHighestPriorityAndSeparatesAfterDone() = runBlocking {
        val senderKey = OwnerHandoffManager.buildSenderKey("com.whatsapp", "Siti")

        val first = repository.recordOrMerge(
            senderKey = senderKey,
            senderName = "Siti",
            packageName = "com.whatsapp",
            appLabel = "WhatsApp",
            category = ImportantCategory.CEK_STATUS,
            summary = "Tanya status HP",
            incomingMessage = "HP ku sudah jadi belum?",
            botReply = "Dicek dulu ya Kak.",
            timestamp = 1_000L
        )
        assertFalse(first.wasMerged)
        assertEquals(1, first.messageCount)

        val second = repository.recordOrMerge(
            senderKey = senderKey,
            senderName = "Siti",
            packageName = "com.whatsapp",
            appLabel = "WhatsApp",
            category = ImportantCategory.MENDESAK,
            summary = "HP masuk air",
            incomingMessage = "Tolong cepat HP kecemplung air",
            botReply = "",
            timestamp = 2_000L
        )
        assertTrue(second.wasMerged)
        assertEquals(first.id, second.id)
        assertEquals(ImportantCategory.MENDESAK, second.mergedCategory)
        assertEquals(2, second.messageCount)
        assertTrue(second.combinedMessage.contains("HP ku sudah jadi belum?"))
        assertTrue(second.combinedMessage.contains("Tolong cepat HP kecemplung air"))

        // Lower-priority follow-up must NOT downgrade MENDESAK
        val third = repository.recordOrMerge(
            senderKey = senderKey,
            senderName = "Siti",
            packageName = "com.whatsapp",
            appLabel = "WhatsApp",
            category = ImportantCategory.LAINNYA,
            summary = "Catatan lain",
            incomingMessage = "Ditunggu infonya",
            botReply = "",
            timestamp = 3_000L
        )
        assertEquals(ImportantCategory.MENDESAK, third.mergedCategory)
        assertEquals(3, third.messageCount)
        assertEquals(1, repository.unresolvedCount.first())

        // Mark Selesai -> next message creates a fresh card
        repository.updateStatus(first.id, ImportantChatStatus.SELESAI)
        assertEquals(0, repository.unresolvedCount.first())

        val fourth = repository.recordOrMerge(
            senderKey = senderKey,
            senderName = "Siti",
            packageName = "com.whatsapp",
            appLabel = "WhatsApp",
            category = ImportantCategory.CEK_HARGA,
            summary = "Tanya harga baterai",
            incomingMessage = "Berapa harga baterai Redmi?",
            botReply = "",
            timestamp = 4_000L
        )
        assertFalse(fourth.wasMerged)
        assertEquals(1, fourth.messageCount)
        assertEquals(1, repository.unresolvedCount.first())
    }

    @Test
    fun sorting_ordersByPriorityThenNewest() = runBlocking {
        repository.recordOrMerge("k1", "A", "com.whatsapp", "WhatsApp", ImportantCategory.LAINNYA, "s1", "m1", timestamp = 9_000L)
        repository.recordOrMerge("k2", "B", "com.whatsapp", "WhatsApp", ImportantCategory.KOMPLAIN, "s2", "m2", timestamp = 1_000L)
        repository.recordOrMerge("k3", "C", "com.whatsapp", "WhatsApp", ImportantCategory.MENDESAK, "s3", "m3", timestamp = 2_000L)
        repository.recordOrMerge("k4", "D", "com.whatsapp", "WhatsApp", ImportantCategory.MENDESAK, "s4", "m4", timestamp = 5_000L)

        val sorted = repository.allChats.first()
        assertEquals(listOf("D", "C", "B", "A"), sorted.map { it.senderName })
    }

    @Test
    fun migration1To2_preservesExistingReplyLogsAndCreatesImportantChatsTable() = runBlocking {
        val dbName = "test_migration_v1_to_v2.db"
        context.deleteDatabase(dbName)

        // Buat database versi 1 secara manual dengan 1 baris reply_logs
        val rawDb = SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath(dbName), null)
        rawDb.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `reply_logs` (
                `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                `packageName` TEXT NOT NULL,
                `appLabel` TEXT NOT NULL,
                `senderName` TEXT NOT NULL,
                `incomingMessage` TEXT NOT NULL,
                `replyMessage` TEXT NOT NULL,
                `providerName` TEXT NOT NULL,
                `modelId` TEXT NOT NULL,
                `status` TEXT NOT NULL,
                `reason` TEXT NOT NULL,
                `latencyMs` INTEGER NOT NULL,
                `isSimulated` INTEGER NOT NULL,
                `timestamp` INTEGER NOT NULL
            )
            """.trimIndent()
        )
        rawDb.execSQL(
            """
            INSERT INTO `reply_logs` (
                `packageName`, `appLabel`, `senderName`, `incomingMessage`,
                `replyMessage`, `providerName`, `modelId`, `status`,
                `reason`, `latencyMs`, `isSimulated`, `timestamp`
            ) VALUES (
                'com.whatsapp', 'WhatsApp', 'Pelanggan Lama', 'Halo',
                'Hai Kak', 'Gemini', 'gemini-2.5-flash', 'SENT',
                '', 120, 0, 1700000000000
            )
            """.trimIndent()
        )
        rawDb.version = 1
        rawDb.close()

        val migratedDb = Room.databaseBuilder(context, AppDatabase::class.java, dbName)
            .addMigrations(AppDatabase.MIGRATION_1_2)
            .allowMainThreadQueries()
            .build()
        try {
            val oldLogs = migratedDb.replyLogDao().getAllLogs().first()
            assertEquals(1, oldLogs.size)
            assertEquals("Pelanggan Lama", oldLogs.first().senderName)
            assertEquals("Hai Kak", oldLogs.first().replyMessage)

            val repo = ImportantChatRepository(migratedDb.importantChatDao())
            repo.recordOrMerge(
                senderKey = "com.whatsapp|baru",
                senderName = "Pelanggan Baru",
                packageName = "com.whatsapp",
                appLabel = "WhatsApp",
                category = ImportantCategory.MENDESAK,
                summary = "HP kecemplung",
                incomingMessage = "HP kecemplung air"
            )
            assertEquals(1, repo.unresolvedCount.first())
        } finally {
            migratedDb.close()
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun notificationChannelsAndSelectivePauseRules_matchSpec() {
        assertEquals(OwnerAlertNotifier.CHANNEL_ID, OwnerAlertNotifier.channelIdForCategory(ImportantCategory.MENDESAK))
        assertEquals(OwnerAlertNotifier.CHANNEL_ID, OwnerAlertNotifier.channelIdForCategory(ImportantCategory.KOMPLAIN))
        listOf(
            ImportantCategory.UNIT_DI_KONTER,
            ImportantCategory.CARI_ADMIN,
            ImportantCategory.CEK_STATUS,
            ImportantCategory.CEK_HARGA,
            ImportantCategory.INDEN_DP,
            ImportantCategory.PERSETUJUAN,
            ImportantCategory.ANTAR_JEMPUT,
            ImportantCategory.LAINNYA
        ).forEach { cat ->
            assertEquals(OwnerAlertNotifier.CHANNEL_ID_SILENT, OwnerAlertNotifier.channelIdForCategory(cat))
        }

        // Hanya KOMPLAIN dan CARI_ADMIN yang menjeda bot dari hasil kategori AI
        assertTrue(ImportantCategory.KOMPLAIN.pausesBotWhenEnabled)
        assertTrue(ImportantCategory.CARI_ADMIN.pausesBotWhenEnabled)
        ImportantCategory.entries
            .filter { it != ImportantCategory.KOMPLAIN && it != ImportantCategory.CARI_ADMIN }
            .forEach { cat ->
                assertFalse("${cat.name} should not auto-pause by category", cat.pausesBotWhenEnabled)
            }
    }

    @Test
    fun systemPrompt_containsAdminTagInstructionAndAllCategories() {
        val prompt = CustomRulesManager.composeSystemPrompt(
            systemPrompt = "CS ramah",
            customRulesText = "",
            customRulesFileContent = "",
            customRulesFileName = "",
            customRulesFileEnabled = false,
            replyLength = ReplyLength.NORMAL
        )
        assertTrue(prompt.contains("[ADMIN|KATEGORI|ringkasan singkat]"))
        ImportantCategory.entries.forEach { cat ->
            assertTrue("Missing category ${cat.name}", prompt.contains(cat.name))
        }
        assertTrue(prompt.contains("abaikan", ignoreCase = true))
    }
}
