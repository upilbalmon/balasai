package com.example

import com.example.data.CustomRulesManager
import com.example.model.ReplyLength
import com.example.service.BatteryOptimizationHelper
import com.example.service.EnqueueResult
import com.example.service.QueuedReplyTask
import com.example.service.ReplyQueueScheduler
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

@OptIn(ExperimentalCoroutinesApi::class)
class BalasAiQueueAndRulesTest {

    @Test
    fun queueScheduler_waitsFullDelayAndNeverFiresEarly() = runTest {
        val dispatched = mutableListOf<QueuedReplyTask<String>>()
        val scheduler = ReplyQueueScheduler<String>(
            scope = this,
            clock = { currentTime },
            onReadyToSend = { dispatched.add(it) }
        )

        val res = scheduler.enqueue(
            packageName = "com.whatsapp",
            senderName = "Andi",
            appLabel = "WhatsApp",
            messageText = "Halo kak",
            delaySeconds = 30,
            payload = "action-1"
        )
        assertTrue(res is EnqueueResult.Scheduled)

        // Must NOT fire at 1s, 15s, or 29.9s
        advanceTimeBy(1_000L)
        runCurrent()
        assertTrue(dispatched.isEmpty())

        advanceTimeBy(28_999L)
        runCurrent()
        assertTrue(dispatched.isEmpty())

        // Fires exactly at 30s
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(1, dispatched.size)
        assertEquals("Halo kak", dispatched.first().mergedMessage)
        assertEquals(30_000L, dispatched.first().actualWaitedMs)
    }

    @Test
    fun queueScheduler_resetsTimerAndMergesOnFollowUpMessage() = runTest {
        val dispatched = mutableListOf<QueuedReplyTask<String>>()
        val scheduler = ReplyQueueScheduler<String>(
            scope = this,
            clock = { currentTime },
            onReadyToSend = { dispatched.add(it) }
        )

        scheduler.enqueue("com.whatsapp", "Budi", "WhatsApp", "Pesan 1", delaySeconds = 30, payload = "a1")
        advanceTimeBy(20_000L)
        runCurrent()
        assertTrue(dispatched.isEmpty())

        val second = scheduler.enqueue(
            "com.whatsapp",
            "Budi",
            "WhatsApp",
            "Pesan 2 lanjutan",
            delaySeconds = 30,
            payload = "a2"
        )
        assertTrue(second is EnqueueResult.Scheduled)
        assertTrue((second as EnqueueResult.Scheduled).wasReset)
        assertEquals(2, second.messageCount)

        // Old timer at t=30s must NOT have fired
        advanceTimeBy(15_000L) // t=35s
        runCurrent()
        assertTrue(dispatched.isEmpty())

        // New timer fires at t=50s (20s + 30s)
        advanceTimeBy(15_000L) // t=50s
        runCurrent()
        assertEquals(1, dispatched.size)
        assertEquals("Pesan 1\nPesan 2 lanjutan", dispatched.first().mergedMessage)
        assertEquals("a2", dispatched.first().payload)
        assertEquals(2, dispatched.first().messageCount)
    }

    @Test
    fun queueScheduler_ignoresDuplicateNotificationUpdateWithoutResettingTimer() = runTest {
        val dispatched = mutableListOf<QueuedReplyTask<String>>()
        val scheduler = ReplyQueueScheduler<String>(
            scope = this,
            clock = { currentTime },
            onReadyToSend = { dispatched.add(it) }
        )

        scheduler.enqueue("com.whatsapp", "Citra", "WhatsApp", "Stok ada?", delaySeconds = 30, payload = "a1")
        advanceTimeBy(15_000L)
        runCurrent()

        val dup = scheduler.enqueue("com.whatsapp", "Citra", "WhatsApp", "  stok   ada? ", delaySeconds = 30, payload = "a2")
        assertTrue(dup is EnqueueResult.IgnoredDuplicate)

        // Timer should still fire at original t=30s, using refreshed payload a2
        advanceTimeBy(15_000L)
        runCurrent()
        assertEquals(1, dispatched.size)
        assertEquals("a2", dispatched.first().payload)
    }

    @Test
    fun queueScheduler_isolatesSendersAndSupportsCancel() = runTest {
        val dispatched = mutableListOf<QueuedReplyTask<String>>()
        val scheduler = ReplyQueueScheduler<String>(
            scope = this,
            clock = { currentTime },
            onReadyToSend = { dispatched.add(it) }
        )

        val r1 = scheduler.enqueue("com.whatsapp", "Dina", "WhatsApp", "Halo", delaySeconds = 20, payload = "a1") as EnqueueResult.Scheduled
        scheduler.enqueue("com.whatsapp", "Eko", "WhatsApp", "Permisi", delaySeconds = 30, payload = "a2")

        scheduler.cancel(r1.senderKey)

        advanceTimeBy(35_000L)
        runCurrent()
        assertEquals(1, dispatched.size)
        assertEquals("Eko", dispatched.first().senderName)
    }

    @Test
    fun customRulesParser_validatesExtensionsSizeBinaryAndCleansMarkdown() {
        assertTrue(CustomRulesManager.isAllowedExtension("rules.md"))
        assertTrue(CustomRulesManager.isAllowedExtension("POLICY.MARKDOWN"))
        assertTrue(CustomRulesManager.isAllowedExtension("catatan.txt"))
        assertFalse(CustomRulesManager.isAllowedExtension("malware.exe"))
        assertFalse(CustomRulesManager.isAllowedExtension("doc.pdf"))

        // Reject oversized stream (>128 KB)
        val hugeBytes = "a".repeat(CustomRulesManager.MAX_FILE_BYTES + 10).toByteArray(Charsets.UTF_8)
        assertTrue(CustomRulesManager.parseStream(ByteArrayInputStream(hugeBytes), "huge.md").isFailure)

        // Reject binary stream containing null bytes
        val binaryBytes = byteArrayOf('h'.code.toByte(), 0, 'i'.code.toByte())
        assertTrue(CustomRulesManager.parseStream(ByteArrayInputStream(binaryBytes), "bad.md").isFailure)

        // Reject empty file
        assertTrue(CustomRulesManager.parseStream(ByteArrayInputStream(ByteArray(0)), "empty.md").isFailure)

        // Clean BOM, CRLF, excessive blank lines, control chars
        val messy = "\uFEFF# Aturan Toko\r\n\r\n\r\n\r\n- Jam buka 09:00\u0007\r\n- Ongkir ditanggung pembeli"
        val parsed = CustomRulesManager.parseText(messy, "toko.md").getOrThrow()
        assertEquals("toko.md", parsed.fileName)
        assertEquals(1, parsed.headingCount)
        assertFalse(parsed.content.contains('\uFEFF'))
        assertFalse(parsed.content.contains('\r'))
        assertFalse(parsed.content.contains('\u0007'))
        assertFalse(parsed.content.contains("\n\n\n"))
        assertTrue(parsed.wordCount >= 8)
    }

    @Test
    fun composeSystemPrompt_followsStrictPriorityOrder() {
        val composed = CustomRulesManager.composeSystemPrompt(
            systemPrompt = "Prompt utama santai",
            customRulesText = "Jangan beri diskon",
            customRulesFileContent = "# Kebijakan\nHanya kirim Senin-Jumat",
            customRulesFileName = "sop.md",
            customRulesFileEnabled = true,
            replyLength = ReplyLength.SHORT
        )

        val p1 = composed.indexOf("PRIORITAS 1 - ATURAN KUSTOM FILE (sop.md)")
        val p2 = composed.indexOf("PRIORITAS 2 - ATURAN KUSTOM TEKS")
        val p3 = composed.indexOf("PRIORITAS 3 - SYSTEM PROMPT UTAMA")
        val p4 = composed.indexOf("PRIORITAS 4 - FORMAT BALASAN WHATSAPP")
        assertTrue(p1 in 0 until p2)
        assertTrue(p2 in 0 until p3)
        assertTrue(p3 in 0 until p4)

        // When file rules disabled, text rules promote to PRIORITAS 1
        val composedNoFile = CustomRulesManager.composeSystemPrompt(
            systemPrompt = "Prompt utama",
            customRulesText = "Aturan teks",
            customRulesFileContent = "# Ignored",
            customRulesFileName = "sop.md",
            customRulesFileEnabled = false,
            replyLength = ReplyLength.NORMAL
        )
        assertFalse(composedNoFile.contains("# Ignored"))
        assertTrue(composedNoFile.contains("PRIORITAS 1 - ATURAN KUSTOM TEKS"))
    }

    @Test
    fun oemDetector_matchesMajorAndroidBrands() {
        assertEquals("xiaomi", BatteryOptimizationHelper.detectCurrentOemGuide("Xiaomi").id)
        assertEquals("xiaomi", BatteryOptimizationHelper.detectCurrentOemGuide("Redmi").id)
        assertEquals("oppo", BatteryOptimizationHelper.detectCurrentOemGuide("OPPO").id)
        assertEquals("oppo", BatteryOptimizationHelper.detectCurrentOemGuide("realme").id)
        assertEquals("vivo", BatteryOptimizationHelper.detectCurrentOemGuide("vivo").id)
        assertEquals("samsung", BatteryOptimizationHelper.detectCurrentOemGuide("Samsung").id)
        assertEquals("generic", BatteryOptimizationHelper.detectCurrentOemGuide("Google").id)
    }
}
