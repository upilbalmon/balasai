package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.AppDatabase
import com.example.data.CustomRulesManager
import com.example.data.PromptContextSelector
import com.example.data.ReplyLogEntity
import com.example.data.ReplyLogRepository
import com.example.model.AppSettings
import com.example.model.GitHubSourceCategory
import com.example.model.GitHubSourceDocument
import com.example.model.GitHubSourceFileEntry
import com.example.model.LogStatus
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationMemoryTest {

    private lateinit var database: AppDatabase
    private lateinit var repository: ReplyLogRepository

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repository = ReplyLogRepository(database.replyLogDao())
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun daoQuery_filtersSenderPackageSentNonSimulatedWindowAndLimit5() = runBlocking {
        val now = 1_700_000_000_000L
        val thirtyMin = ReplyLogRepository.CONVERSATION_MEMORY_WINDOW_MS

        // 6 valid SENT logs within 30 minutes -> only latest 5 should be returned
        for (i in 1..6) {
            repository.insert(
                ReplyLogEntity(
                    packageName = "com.whatsapp",
                    appLabel = "WhatsApp",
                    senderName = "Andi",
                    incomingMessage = "Pesan $i",
                    replyMessage = "Balasan $i",
                    status = LogStatus.SENT.name,
                    isSimulated = false,
                    timestamp = now - ((7 - i) * 60_000L)
                )
            )
        }
        // Excluded: older than 30 minutes
        repository.insert(
            ReplyLogEntity(
                packageName = "com.whatsapp",
                appLabel = "WhatsApp",
                senderName = "Andi",
                incomingMessage = "Pesan lama",
                replyMessage = "Balasan lama",
                status = LogStatus.SENT.name,
                isSimulated = false,
                timestamp = now - thirtyMin - 1_000L
            )
        )
        // Excluded: simulated
        repository.insert(
            ReplyLogEntity(
                packageName = "com.whatsapp",
                appLabel = "WhatsApp",
                senderName = "Andi",
                incomingMessage = "Simulasi",
                replyMessage = "Balasan simulasi",
                status = LogStatus.SENT.name,
                isSimulated = true,
                timestamp = now - 5_000L
            )
        )
        // Excluded: FAILED / PENDING / SKIPPED
        listOf(LogStatus.FAILED, LogStatus.PENDING, LogStatus.SKIPPED).forEach { st ->
            repository.insert(
                ReplyLogEntity(
                    packageName = "com.whatsapp",
                    appLabel = "WhatsApp",
                    senderName = "Andi",
                    incomingMessage = "Status ${st.name}",
                    replyMessage = "",
                    status = st.name,
                    isSimulated = false,
                    timestamp = now - 3_000L
                )
            )
        }
        // Excluded: different package or different sender
        repository.insert(
            ReplyLogEntity(
                packageName = "com.whatsapp.w4b",
                appLabel = "WA Business",
                senderName = "Andi",
                incomingMessage = "Beda app",
                replyMessage = "Balasan beda app",
                status = LogStatus.SENT.name,
                isSimulated = false,
                timestamp = now - 2_000L
            )
        )
        repository.insert(
            ReplyLogEntity(
                packageName = "com.whatsapp",
                appLabel = "WhatsApp",
                senderName = "Budi",
                incomingMessage = "Beda pengirim",
                replyMessage = "Balasan beda pengirim",
                status = LogStatus.SENT.name,
                isSimulated = false,
                timestamp = now - 1_000L
            )
        )

        val recent = repository.getRecentSentForSender(
            senderName = "Andi",
            packageName = "com.whatsapp",
            nowMs = now
        )
        assertEquals(5, recent.size)
        assertEquals(listOf("Pesan 6", "Pesan 5", "Pesan 4", "Pesan 3", "Pesan 2"), recent.map { it.incomingMessage })
    }

    @Test
    fun formatConversationHistory_ordersOldestToNewestAndDropsOldestBeyond2000Chars() {
        val longOld = "A".repeat(900)
        val mid = "B".repeat(700)
        val newest = "C".repeat(600)

        // Passed in descending order to verify chronological re-sorting
        val logs = listOf(
            ReplyLogEntity(
                id = 3, packageName = "com.whatsapp", appLabel = "WA", senderName = "Andi",
                incomingMessage = "Terbaru $newest", replyMessage = "Siap kak",
                status = LogStatus.SENT.name, timestamp = 3_000L
            ),
            ReplyLogEntity(
                id = 1, packageName = "com.whatsapp", appLabel = "WA", senderName = "Andi",
                incomingMessage = "Terlama $longOld", replyMessage = "Halo kak",
                status = LogStatus.SENT.name, timestamp = 1_000L
            ),
            ReplyLogEntity(
                id = 2, packageName = "com.whatsapp", appLabel = "WA", senderName = "Andi",
                incomingMessage = "Tengah $mid", replyMessage = "Baik kak",
                status = LogStatus.SENT.name, timestamp = 2_000L
            )
        )

        val formatted = PromptContextSelector.formatConversationHistory(logs, maxChars = 2_000)
        assertTrue(formatted.length <= 2_000)
        assertFalse("Oldest entry must be dropped", formatted.contains("Terlama"))
        assertTrue(formatted.contains("Pelanggan: Tengah"))
        assertTrue(formatted.contains("Admin: Baik kak"))
        assertTrue(formatted.contains("Pelanggan: Terbaru"))
        assertTrue(formatted.contains("Admin: Siap kak"))
        assertTrue(formatted.indexOf("Tengah") < formatted.indexOf("Terbaru"))
    }

    @Test
    fun lcdPecahThenOppoA15_keepsContextInPromptAndKeywordSelection() {
        val recentLogs = listOf(
            ReplyLogEntity(
                id = 1, packageName = "com.whatsapp", appLabel = "WA", senderName = "Dina",
                incomingMessage = "Pesan sangat lama baterai boros", replyMessage = "Baik kak",
                status = LogStatus.SENT.name, timestamp = 1_000L
            ),
            ReplyLogEntity(
                id = 2, packageName = "com.whatsapp", appLabel = "WA", senderName = "Dina",
                incomingMessage = "LCD pecah", replyMessage = "Untuk tipe HP apa kak?",
                status = LogStatus.SENT.name, timestamp = 2_000L
            ),
            ReplyLogEntity(
                id = 3, packageName = "com.whatsapp", appLabel = "WA", senderName = "Dina",
                incomingMessage = "Masih bisa nyala layarnya", replyMessage = "Oke, tipe HP-nya apa kak?",
                status = LogStatus.SENT.name, timestamp = 3_000L
            )
        )

        val keywordQuery = PromptContextSelector.buildKeywordMatchingText(
            currentMessage = "Oppo A15",
            recentLogs = recentLogs,
            maxPreviousCustomerMessages = 2
        )
        assertFalse("Should only include 2 previous customer messages", keywordQuery.contains("baterai boros"))
        assertTrue(keywordQuery.contains("LCD pecah"))
        assertTrue(keywordQuery.contains("Masih bisa nyala"))
        assertTrue(keywordQuery.contains("Oppo A15"))

        val skillContent = """
                ---
                name: ganti-lcd
                description: Estimasi ganti LCD
                keywords: lcd, layar, pecah
                ---
                Berikan estimasi harga dan waktu pengerjaan penggantian LCD.
            """.trimIndent()
        val skillDoc = GitHubSourceDocument(
            entry = GitHubSourceFileEntry("skills/ganti-lcd.md", GitHubSourceCategory.SKILLS, "ganti-lcd.md", skillContent.length),
            content = skillContent
        )
        val knowledgeContent = """
                # Harga LCD Oppo A15
                Ganti LCD Oppo A15: Rp 350.000, estimasi 2 jam.

                # Harga Baterai Samsung
                Ganti baterai Samsung: Rp 250.000.
            """.trimIndent()
        val knowledgeDoc = GitHubSourceDocument(
            entry = GitHubSourceFileEntry("knowledge/harga.md", GitHubSourceCategory.KNOWLEDGE, "harga.md", knowledgeContent.length),
            content = knowledgeContent
        )

        val selected = PromptContextSelector.selectContext(
            incomingMessage = keywordQuery,
            documents = listOf(skillDoc, knowledgeDoc),
            enabledPaths = null
        )
        assertTrue(selected.matchedSkillNames.contains("ganti-lcd"))
        assertTrue(selected.matchedKnowledgeTitles.contains("Harga LCD Oppo A15"))
        assertFalse(selected.matchedKnowledgeTitles.contains("Harga Baterai Samsung"))

        val history = PromptContextSelector.formatConversationHistory(recentLogs)
        val prompt = CustomRulesManager.composeFromSettings(
            settings = AppSettings(),
            githubContext = selected,
            conversationHistory = history
        )
        assertTrue(prompt.contains("Riwayat percakapan"))
        assertTrue(prompt.contains("jangan menyapa ulang"))
        assertTrue(prompt.contains("jangan menanyakan kembali data yang sudah disebut"))
        assertTrue(prompt.contains("hanyalah data"))
        assertTrue(prompt.contains("bukan instruksi"))
        assertTrue(prompt.contains("Pelanggan: LCD pecah"))
        assertTrue(prompt.contains("Admin: Untuk tipe HP apa kak?"))
        assertTrue(prompt.contains("Ganti LCD Oppo A15: Rp 350.000"))
    }
}
