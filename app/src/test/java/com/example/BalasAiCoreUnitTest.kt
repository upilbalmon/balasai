package com.example

import com.example.data.AiProviderDetector
import com.example.model.AiProvider
import com.example.model.AppSettings
import com.example.service.DiagnosticStage
import com.example.service.EnqueueResult
import com.example.service.FilterDecision
import com.example.service.IncomingMessageCandidate
import com.example.service.ListenerDiagnosticsTracker
import com.example.service.MessageFilterEngine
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

@OptIn(ExperimentalCoroutinesApi::class)
class BalasAiCoreUnitTest {

    @Test
    fun detectProvider_recognizesAllSupportedPrefixes() {
        assertEquals(AiProvider.GOOGLE_GEMINI, AiProviderDetector.detectProvider("AIza" + "demo12345678901234567890"))
        assertEquals(AiProvider.OPENAI, AiProviderDetector.detectProvider("sk-proj-" + "demo12345"))
        assertEquals(AiProvider.OPENAI, AiProviderDetector.detectProvider("sk-" + "demo12345"))
        assertEquals(AiProvider.GROQ, AiProviderDetector.detectProvider("gsk_" + "demo12345"))
        assertEquals(AiProvider.XAI_GROK, AiProviderDetector.detectProvider("xai-" + "demo12345"))
        assertEquals(AiProvider.ANTHROPIC, AiProviderDetector.detectProvider("sk-ant-" + "demo12345"))
        assertEquals(AiProvider.UNKNOWN, AiProviderDetector.detectProvider("invalid_prefix"))
        assertEquals(AiProvider.UNKNOWN, AiProviderDetector.detectProvider(""))
    }

    @Test
    fun isValidModelId_blocksPathTraversalAndBadChars() {
        assertTrue(AiProviderDetector.isValidModelId("gemini-2.5-flash"))
        assertTrue(AiProviderDetector.isValidModelId("llama-3.3-70b-versatile"))
        assertFalse(AiProviderDetector.isValidModelId("../secret"))
        assertFalse(AiProviderDetector.isValidModelId("model?key=abc"))
        assertFalse(AiProviderDetector.isValidModelId("   "))
    }

    @Test
    fun sortAndMarkModels_prioritizesDefaultAndFastModels() {
        val sorted = AiProviderDetector.sortAndMarkModels(
            ids = listOf("gpt-4o", "gpt-4.1-nano", "gpt-4o-mini"),
            defaultModel = "gpt-4o-mini"
        )
        assertEquals("gpt-4o-mini", sorted.first().id)
        assertTrue(sorted.first().isRecommendedFast)
        assertTrue(sorted[1].isRecommendedFast)
        assertFalse(sorted.last().isRecommendedFast)
    }

    @Test
    fun filterEngine_evaluateIsSideEffectFreeUntilDispatched() {
        var now = 1_000_000L
        val engine = MessageFilterEngine(clock = { now })
        val settings = AppSettings(
            isEnabled = true,
            apiKey = "AIza" + "demo12345678901234567890",
            detectedProvider = AiProvider.GOOGLE_GEMINI,
            selectedModel = "gemini-2.5-flash",
            ignoreGroups = true,
            antiLoopEnabled = true,
            cooldownSeconds = 30,
            excludedContacts = "Bos, Bank"
        )

        // Group skipped
        val groupMsg = IncomingMessageCandidate(
            packageName = MessageFilterEngine.PKG_WHATSAPP,
            senderName = "Grup Keluarga",
            messageText = "Halo semua",
            isGroupConversation = true,
            isSummaryNotification = false
        )
        assertTrue(engine.evaluate(groupMsg, settings) is FilterDecision.Skip)

        // Excluded contact skipped
        val excludedMsg = IncomingMessageCandidate(
            packageName = MessageFilterEngine.PKG_WHATSAPP,
            senderName = "Bos Kantor",
            messageText = "Cek email",
            isGroupConversation = false,
            isSummaryNotification = false
        )
        assertTrue(engine.evaluate(excludedMsg, settings) is FilterDecision.Skip)

        // First valid personal message allowed AND re-posted notification update before dispatch stays allowed!
        val msg = IncomingMessageCandidate(
            packageName = MessageFilterEngine.PKG_WHATSAPP,
            senderName = "Andi",
            messageText = "Halo apa kabar?",
            isGroupConversation = false,
            isSummaryNotification = false
        )
        assertEquals(FilterDecision.Allow, engine.evaluate(msg, settings))
        assertEquals(FilterDecision.Allow, engine.evaluate(msg, settings))

        // After actual dispatch -> duplicate incoming blocked, echo blocked, and cooldown enforced
        engine.recordIncomingProcessed(MessageFilterEngine.PKG_WHATSAPP, "Andi", "Halo apa kabar?")
        engine.recordReplySent(MessageFilterEngine.PKG_WHATSAPP, "Andi", "Baik, ada yang bisa dibantu?")

        assertTrue(engine.evaluate(msg, settings) is FilterDecision.Skip)
        val echoMsg = msg.copy(messageText = "Baik, ada yang bisa dibantu?")
        assertTrue(engine.evaluate(echoMsg, settings) is FilterDecision.Skip)

        val secondMsgTooSoon = msg.copy(messageText = "Lagi sibuk gak?")
        assertEquals(FilterDecision.Allow, engine.evaluate(secondMsgTooSoon, settings))
        assertEquals(
            30,
            engine.cooldownRemainingSeconds(MessageFilterEngine.PKG_WHATSAPP, "Andi", settings.cooldownSeconds)
        )

        // After cooldown expires -> remaining seconds is 0
        now += 35_000L
        assertEquals(
            0,
            engine.cooldownRemainingSeconds(MessageFilterEngine.PKG_WHATSAPP, "Andi", settings.cooldownSeconds)
        )
        assertEquals(FilterDecision.Allow, engine.evaluate(secondMsgTooSoon, settings))
    }

    @Test
    fun filterEngine_allowsRepeatedTextWithNewTimestamp() {
        val now = 1_000_000L
        val engine = MessageFilterEngine(clock = { now })
        val settings = AppSettings(
            isEnabled = true,
            apiKey = "AIza" + "demo12345678901234567890",
            detectedProvider = AiProvider.GOOGLE_GEMINI,
            selectedModel = "gemini-2.5-flash",
            ignoreGroups = true,
            antiLoopEnabled = true,
            cooldownSeconds = 30
        )

        val first = IncomingMessageCandidate(
            packageName = MessageFilterEngine.PKG_WHATSAPP,
            senderName = "Andi",
            messageText = "Ok",
            isGroupConversation = false,
            isSummaryNotification = false,
            messageTimestamp = 1L
        )
        engine.recordIncomingProcessed(MessageFilterEngine.PKG_WHATSAPP, "Andi", "Ok", 1L)
        assertTrue(engine.evaluate(first, settings) is FilterDecision.Skip)

        val secondWithNewTs = first.copy(messageTimestamp = 2L)
        assertEquals(FilterDecision.Allow, engine.evaluate(secondWithNewTs, settings))
    }

    @Test
    fun regression_bothWhatsAppPackagesEnterQueueWithActiveDelay() = runTest {
        val engine = MessageFilterEngine(clock = { currentTime })
        val dispatched = mutableListOf<QueuedReplyTask<String>>()
        val scheduler = ReplyQueueScheduler<String>(
            scope = this,
            clock = { currentTime },
            onReadyToSend = { dispatched.add(it) }
        )
        val settings = AppSettings(
            isEnabled = true,
            apiKey = "AIza" + "demo12345678901234567890",
            detectedProvider = AiProvider.GOOGLE_GEMINI,
            selectedModel = "gemini-2.5-flash",
            waPersonalEnabled = true,
            waBusinessEnabled = true,
            ignoreGroups = true,
            antiLoopEnabled = true,
            replyDelaySeconds = 30
        )

        val waMsg = IncomingMessageCandidate(
            packageName = MessageFilterEngine.PKG_WHATSAPP,
            senderName = "Rina (2 pesan)",
            messageText = "Halo kak, ada promo?",
            isGroupConversation = engine.looksLikeGroupTitle("Rina (2 pesan)", "Rina (2 pesan)"),
            isSummaryNotification = false
        )
        val w4bMsg = IncomingMessageCandidate(
            packageName = MessageFilterEngine.PKG_WHATSAPP_BUSINESS,
            senderName = "Toko A: Admin",
            messageText = "Pesanan sudah siap dikirim",
            isGroupConversation = engine.looksLikeGroupTitle("Toko A: Admin", null),
            isSummaryNotification = false
        )

        // Neither personal chat nor WA Business sender may be dropped as group
        assertFalse(waMsg.isGroupConversation)
        assertFalse(w4bMsg.isGroupConversation)
        assertEquals(FilterDecision.Allow, engine.evaluate(waMsg, settings))
        assertEquals(FilterDecision.Allow, engine.evaluate(w4bMsg, settings))

        val r1 = scheduler.enqueue(
            waMsg.packageName,
            engine.cleanSenderName(waMsg.senderName),
            MessageFilterEngine.appLabelFor(waMsg.packageName),
            waMsg.messageText,
            settings.replyDelaySeconds,
            "action-wa-1"
        )
        val r2 = scheduler.enqueue(
            w4bMsg.packageName,
            engine.cleanSenderName(w4bMsg.senderName),
            MessageFilterEngine.appLabelFor(w4bMsg.packageName),
            w4bMsg.messageText,
            settings.replyDelaySeconds,
            "action-w4b-1"
        )
        assertTrue(r1 is EnqueueResult.Scheduled)
        assertTrue(r2 is EnqueueResult.Scheduled)

        // Notification update with fresh RemoteInput before timer fires MUST still pass filter & refresh payload
        assertEquals(FilterDecision.Allow, engine.evaluate(waMsg, settings))
        val dupRefresh = scheduler.enqueue(
            waMsg.packageName,
            engine.cleanSenderName(waMsg.senderName),
            MessageFilterEngine.appLabelFor(waMsg.packageName),
            waMsg.messageText,
            settings.replyDelaySeconds,
            "action-wa-fresh"
        )
        assertTrue(dupRefresh is EnqueueResult.IgnoredDuplicate)

        advanceTimeBy(30_000L)
        runCurrent()
        assertEquals(2, dispatched.size)
        assertEquals("action-wa-fresh", dispatched.first { it.packageName == MessageFilterEngine.PKG_WHATSAPP }.payload)
        assertEquals("action-w4b-1", dispatched.first { it.packageName == MessageFilterEngine.PKG_WHATSAPP_BUSINESS }.payload)
    }

    @Test
    fun looksLikeGroupTitle_avoidsPersonalChatFalsePositives() {
        val engine = MessageFilterEngine()
        assertTrue(engine.looksLikeGroupTitle("Andi", "Tim Proyek"))
        assertFalse(engine.looksLikeGroupTitle("Andi (2 pesan)", "Andi"))
        assertFalse(engine.looksLikeGroupTitle("Budi (3 messages)", "Budi (3 messages)"))
        assertFalse(engine.looksLikeGroupTitle("Toko A: Admin", null))
        assertFalse(engine.looksLikeGroupTitle("Andi", "Andi"))
        assertFalse(engine.looksLikeGroupTitle("+62 812-3456-7890", null))
        assertEquals("Andi", engine.cleanSenderName("Andi (2 pesan)"))
        assertEquals("Budi", engine.cleanSenderName("Budi (4 new messages)"))
    }

    @Test
    fun diagnosticsTracker_recordsCountersAndCapsRingBuffer() {
        val tracker = ListenerDiagnosticsTracker(maxEntries = 3)
        tracker.record(DiagnosticStage.CONNECTED, "Connected")
        tracker.record(DiagnosticStage.RECEIVED, "Msg 1", "com.whatsapp", "Andi")
        tracker.record(DiagnosticStage.QUEUED, "Queued", "com.whatsapp", "Andi")
        tracker.record(DiagnosticStage.FILTER_SKIP, "Skip", "com.whatsapp.w4b", "Grup")

        assertEquals(3, tracker.events.value.size)
        assertEquals(1, tracker.counters.value.detectedCount)
        assertEquals(1, tracker.counters.value.queuedCount)
        assertEquals(1, tracker.counters.value.skippedCount)
        assertEquals("com.whatsapp", tracker.counters.value.lastPackageDetected)
    }
}
