package com.example

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.example.data.AppPreferencesRepository
import com.example.data.SecureKeyStore
import com.example.model.OwnerHandoffDefaults
import com.example.service.OwnerHandoffActionReceiver
import com.example.service.OwnerHandoffManager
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
class OwnerHandoffTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences(OwnerHandoffManager.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("balasai_settings", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences(SecureKeyStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun defaultsAndPersistence_saveAcrossRepositoryInstances() {
        val ks = SecureKeyStore(context)
        val repo1 = AppPreferencesRepository(context, ks, fallbackApiKeyProvider = { "" })

        assertFalse(repo1.settings.value.ownerHandoffEnabled)
        assertEquals(120, repo1.settings.value.ownerHandoffPauseMinutes)
        assertEquals(
            "anak buah, anake sampean, sampean, owner, mpun dibeto, sudah saya bawa, sudah diantar, jadi po dreng, sudah jadi, tlng cekno, kecemplung, kena air",
            repo1.settings.value.ownerHandoffPhrases
        )
        assertEquals(
            "Baik Kak, pesannya kami teruskan ke admin, nanti dikonfirmasi langsung.",
            repo1.settings.value.ownerHandoffReplyText
        )

        repo1.setOwnerHandoffEnabled(true)
        repo1.setOwnerHandoffPauseMinutes(60)
        repo1.setOwnerHandoffPhrases("mpun dibeto, ketemu bos")
        repo1.setOwnerHandoffReplyText("Siap Kak, langsung saya infokan ke owner.")

        val repo2 = AppPreferencesRepository(context, ks, fallbackApiKeyProvider = { "" })
        assertTrue(repo2.settings.value.ownerHandoffEnabled)
        assertEquals(60, repo2.settings.value.ownerHandoffPauseMinutes)
        assertEquals("mpun dibeto, ketemu bos", repo2.settings.value.ownerHandoffPhrases)
        assertEquals("Siap Kak, langsung saya infokan ke owner.", repo2.settings.value.ownerHandoffReplyText)
    }

    @Test
    fun findMatchingPhrase_matchesWholeWordsOnlyAndRejectsSubstrings() {
        val phrases = OwnerHandoffDefaults.DEFAULT_TRIGGER_PHRASES

        assertEquals("mpun dibeto", OwnerHandoffManager.findMatchingPhrase("HP ne MPUN   DIBETO nggih", phrases))
        assertEquals("owner", OwnerHandoffManager.findMatchingPhrase("Mau ketemu Owner langsung?", phrases))
        assertEquals("anak buah", OwnerHandoffManager.findMatchingPhrase("Sudah dititip ke anak buah.", phrases))
        assertEquals("sudah saya bawa", OwnerHandoffManager.findMatchingPhrase("Nota sudah saya bawa kak", phrases))
        assertEquals("sudah diantar", OwnerHandoffManager.findMatchingPhrase("Barang sudah diantar ya", phrases))
        assertEquals("jadi po dreng", OwnerHandoffManager.findMatchingPhrase("HP ku jadi po dreng mas?", phrases))
        assertEquals("sudah jadi", OwnerHandoffManager.findMatchingPhrase("Servisnya sudah jadi belum?", phrases))
        assertEquals("tlng cekno", OwnerHandoffManager.findMatchingPhrase("tlng cekno LCD nya", phrases))
        assertNotNull(OwnerHandoffManager.findMatchingPhrase("Anake sampean di toko?", phrases))

        // Substring bukan kata utuh harus ditolak
        assertNull(OwnerHandoffManager.findMatchingPhrase("Ini downer atau bukan?", phrases))
        assertNull(OwnerHandoffManager.findMatchingPhrase("xownerx tidak cocok", phrases))
        assertNull(OwnerHandoffManager.findMatchingPhrase("disampeankan dulu", phrases))
        assertNull(OwnerHandoffManager.findMatchingPhrase("Harga LCD Oppo A15 berapa kak?", phrases))
    }

    @Test
    fun pauseManager_persistsPerSenderExpiresAndClearsProperly() {
        var now = 1_000_000L
        val senderA = OwnerHandoffManager.buildSenderKey("com.whatsapp", "Andi")
        val senderB = OwnerHandoffManager.buildSenderKey("com.whatsapp", "Budi")

        val mgr1 = OwnerHandoffManager(context, clock = { now })
        mgr1.pauseSender(senderA, durationMinutes = 30)
        mgr1.pauseSender(senderB, durationMinutes = 120)

        // Simulate process restart with new instance
        val mgr2 = OwnerHandoffManager(context, clock = { now })
        assertTrue(mgr2.isPaused(senderA))
        assertTrue(mgr2.isPaused(senderB))
        assertFalse(mgr2.isPaused(OwnerHandoffManager.buildSenderKey("com.whatsapp", "Citra")))
        assertEquals(2, mgr2.activePauseCount())

        // After 31 minutes, senderA expires while senderB stays paused
        now += 31 * 60_000L
        assertFalse(mgr2.isPaused(senderA))
        assertTrue(mgr2.isPaused(senderB))
        assertEquals(1, mgr2.activePauseCount())

        // Clear all (triggered when toggle turned OFF)
        mgr2.clearAllPauses()
        assertFalse(mgr2.isPaused(senderB))
        assertEquals(0, mgr2.activePauseCount())
    }

    @Test
    fun resumeReceiver_unpausesTargetedSenderOnly() {
        val app = ApplicationProvider.getApplicationContext<BalasAiApplication>()
        val manager = app.container.ownerHandoffManager
        val senderA = OwnerHandoffManager.buildSenderKey("com.whatsapp", "Rina")
        val senderB = OwnerHandoffManager.buildSenderKey("com.whatsapp", "Tono")

        manager.clearAllPauses()
        manager.pauseSender(senderA, durationMinutes = 120)
        manager.pauseSender(senderB, durationMinutes = 120)

        val intent = Intent(context, OwnerHandoffActionReceiver::class.java).apply {
            action = OwnerHandoffActionReceiver.ACTION_RESUME_SENDER
            putExtra(OwnerHandoffActionReceiver.EXTRA_SENDER_KEY, senderA)
            putExtra(OwnerHandoffActionReceiver.EXTRA_NOTIFICATION_ID, 4301)
        }
        OwnerHandoffActionReceiver().onReceive(context, intent)

        assertFalse("Sender A should be resumed", manager.isPaused(senderA))
        assertTrue("Sender B must stay paused", manager.isPaused(senderB))
        manager.clearAllPauses()
    }
}
