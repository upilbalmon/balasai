package com.example

import com.example.data.CustomRulesManager
import com.example.data.ServiceTicketDecision
import com.example.data.ServiceTicketRepository
import com.example.data.TicketLookupResult
import com.example.model.ReplyLength
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ServiceTicketTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun fakeClient(
        requestCount: AtomicInteger,
        code: Int = 200,
        body: String = "",
        throwIo: Boolean = false
    ): OkHttpClient = OkHttpClient.Builder()
        .addInterceptor { chain ->
            requestCount.incrementAndGet()
            if (throwIo) throw IOException("No network")
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message(if (code == 200) "OK" else "Error")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }
        .build()

    private fun sampleJson(generatedAt: String): String = """
        {
          "shop": {
            "name": "iCell Jepara",
            "generatedAt": "$generatedAt"
          },
          "tickets": [
            {
              "serviceId": "SRV-1001",
              "customerName": "Rahasia Budi",
              "phone": "081234567890",
              "address": "Jl. Mawar No 10",
              "deviceType": "Oppo A15",
              "statusLabel": "Menunggu Sparepart",
              "estimasi": "25 Des 2026",
              "updatedAt": "2026-12-23T10:00:00Z",
              "internalNote": "Catatan teknisi rahasia"
            },
            {
              "serviceId": "SRV-2002",
              "deviceType": "iPhone 13",
              "statusLabel": "Selesai Siap Diambil",
              "estimasi": "Hari ini",
              "updatedAt": "2026-12-23T11:30:00Z"
            }
          ]
        }
    """.trimIndent()

    @Test
    fun extractServiceCodes_andAskCodeDetection_workAccurately() {
        assertEquals(
            listOf("SRV-1001"),
            ServiceTicketRepository.extractServiceCodes("cek status srv-1001? terima kasih")
        )
        assertEquals(
            listOf("SRV-ABC12"),
            ServiceTicketRepository.extractServiceCodes("Kode saya (SRV-ABC12).")
        )
        assertTrue(ServiceTicketRepository.extractServiceCodes("ini xSRV-1001").isEmpty())

        assertTrue(ServiceTicketRepository.isStatusInquiryWithoutCode("HP saya sudah jadi belum?"))
        assertTrue(ServiceTicketRepository.isStatusInquiryWithoutCode("jadi po dreng mas?"))
        assertTrue(ServiceTicketRepository.isStatusInquiryWithoutCode("tolong cek status servis saya"))
        assertFalse(ServiceTicketRepository.isStatusInquiryWithoutCode("cek status SRV-1001"))
        assertFalse(ServiceTicketRepository.isStatusInquiryWithoutCode("Harga LCD Oppo A15 berapa kak?"))
    }

    @Test
    fun validCode_uses10MinCache_andSendsOnlyFourFieldsPlusLink() = runBlocking {
        // 2026-12-23T12:00:00Z
        var nowMs = ServiceTicketRepository.parseTimestampMs("2026-12-23T12:00:00Z")!!
        val count = AtomicInteger(0)
        val cacheFile = tempFolder.newFile("tickets_cache.json").apply { delete() }

        val repo = ServiceTicketRepository(
            cacheFile = cacheFile,
            httpClient = fakeClient(count, body = sampleJson("2026-12-23T11:00:00Z")),
            clock = { nowMs }
        )

        val first = repo.evaluateMessage("Kak cek SRV-1001")
        assertTrue(first is ServiceTicketDecision.Found)
        val found = first as ServiceTicketDecision.Found
        assertEquals(1, count.get())
        assertEquals("https://icelljpr.github.io/Publik/?kode=SRV-1001", found.trackingUrl)

        // Pastikan HANYA tipe HP, statusLabel, estimasi, waktu update, dan link yang masuk prompt
        assertTrue(found.promptSection.contains("Oppo A15"))
        assertTrue(found.promptSection.contains("Menunggu Sparepart"))
        assertTrue(found.promptSection.contains("25 Des 2026"))
        assertTrue(found.promptSection.contains("2026-12-23T10:00:00Z"))
        assertTrue(found.promptSection.contains("https://icelljpr.github.io/Publik/?kode=SRV-1001"))
        assertFalse(found.promptSection.contains("Rahasia Budi"))
        assertFalse(found.promptSection.contains("081234567890"))
        assertFalse(found.promptSection.contains("Jl. Mawar"))
        assertFalse(found.promptSection.contains("Catatan teknisi rahasia"))
        assertFalse(found.promptSection.contains("SRV-2002"))
        assertFalse(found.promptSection.contains("iPhone 13"))

        // 5 menit kemudian: harus pakai cache tanpa request jaringan baru
        nowMs += 5 * 60 * 1000L
        val second = repo.lookupTicket("srv-2002")
        assertTrue(second is TicketLookupResult.Found)
        assertEquals(1, count.get())

        // 11 menit setelah fetch awal: cache kedaluwarsa, harus fetch ulang
        nowMs += 6 * 60 * 1000L
        val third = repo.lookupTicket("SRV-1001")
        assertTrue(third is TicketLookupResult.Found)
        assertEquals(2, count.get())
    }

    @Test
    fun wrongCode_staleData_andFetchFailure_neverExposeAnyStatus() = runBlocking {
        val nowMs = ServiceTicketRepository.parseTimestampMs("2026-12-23T12:00:00Z")!!

        // 1. Kode salah meski menyebut nama & tipe HP yang ada di tickets.json
        val repoNotFound = ServiceTicketRepository(
            cacheFile = tempFolder.newFile("cache_nf.json").apply { delete() },
            httpClient = fakeClient(AtomicInteger(0), body = sampleJson("2026-12-23T11:00:00Z")),
            clock = { nowMs }
        )
        val wrong = repoNotFound.evaluateMessage("Saya Rahasia Budi, Oppo A15 kode SRV-9999")
        assertTrue(wrong is ServiceTicketDecision.EscalateNoStatus)
        val wrongEsc = wrong as ServiceTicketDecision.EscalateNoStatus
        assertEquals("SRV-9999", wrongEsc.requestedCode)
        assertFalse(wrongEsc.replyText.contains("Menunggu Sparepart", ignoreCase = true))
        assertFalse(wrongEsc.replyText.contains("Selesai Siap Diambil", ignoreCase = true))
        assertFalse(wrongEsc.replyText.contains("Oppo A15", ignoreCase = true))

        // 2. shop.generatedAt lebih dari 24 jam
        val repoStale = ServiceTicketRepository(
            cacheFile = tempFolder.newFile("cache_stale.json").apply { delete() },
            httpClient = fakeClient(AtomicInteger(0), body = sampleJson("2026-12-22T10:00:00Z")),
            clock = { nowMs }
        )
        val stale = repoStale.evaluateMessage("Cek SRV-1001")
        assertTrue(stale is ServiceTicketDecision.EscalateNoStatus)
        val staleEsc = stale as ServiceTicketDecision.EscalateNoStatus
        assertFalse(staleEsc.replyText.contains("Menunggu Sparepart", ignoreCase = true))
        assertTrue(staleEsc.summary.contains("24 jam"))

        // 3. Gagal ambil tickets.json (IO error / HTTP error)
        val repoFail = ServiceTicketRepository(
            cacheFile = tempFolder.newFile("cache_fail.json").apply { delete() },
            httpClient = fakeClient(AtomicInteger(0), throwIo = true),
            clock = { nowMs }
        )
        val failed = repoFail.evaluateMessage("Cek SRV-1001")
        assertTrue(failed is ServiceTicketDecision.EscalateNoStatus)
        val failedEsc = failed as ServiceTicketDecision.EscalateNoStatus
        assertFalse(failedEsc.replyText.contains("Menunggu Sparepart", ignoreCase = true))
        assertTrue(failedEsc.summary.contains("Gagal mengambil"))
    }

    @Test
    fun statusInquiryWithoutCode_asksReceiptCodeWithoutGuessing() = runBlocking {
        val count = AtomicInteger(0)
        val repo = ServiceTicketRepository(
            cacheFile = tempFolder.newFile("cache_ask.json").apply { delete() },
            httpClient = fakeClient(count, body = sampleJson("2026-12-23T11:00:00Z"))
        )
        val decision = repo.evaluateMessage("HP Oppo A15 saya sudah jadi belum?")
        assertTrue(decision is ServiceTicketDecision.AskCode)
        val prompt = (decision as ServiceTicketDecision.AskCode).promptSection
        assertTrue(prompt.contains("struk", ignoreCase = true))
        assertTrue(prompt.contains("SRV-", ignoreCase = true))
        assertEquals(0, count.get())

        val composed = CustomRulesManager.composeSystemPrompt(
            systemPrompt = "CS ramah",
            customRulesText = "",
            customRulesFileContent = "",
            customRulesFileName = "",
            customRulesFileEnabled = false,
            replyLength = ReplyLength.NORMAL,
            serviceTicketContext = prompt
        )
        assertTrue(composed.contains("STATUS SERVIS (tickets.json)"))
    }
}
