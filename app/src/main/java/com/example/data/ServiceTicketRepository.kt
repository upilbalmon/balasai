package com.example.data

import android.content.Context
import com.example.service.OwnerHandoffManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.UnknownHostException
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

data class ServiceTicketInfo(
    val serviceId: String,
    val deviceType: String,
    val statusLabel: String,
    val estimate: String,
    val updatedAt: String
) {
    val trackingUrl: String
        get() = "${ServiceTicketRepository.TRACKING_BASE_URL}$serviceId"
}

data class ServiceTicketSnapshot(
    val fetchedAtMs: Long,
    val generatedAtMs: Long?,
    val generatedAtRaw: String,
    val ticketsById: Map<String, ServiceTicketInfo>
)

sealed interface TicketLookupResult {
    data class Found(val ticket: ServiceTicketInfo) : TicketLookupResult
    data class NotFound(val requestedCode: String) : TicketLookupResult
    data class StaleData(val requestedCode: String, val generatedAtRaw: String) : TicketLookupResult
    data class FetchFailed(val requestedCode: String, val reason: String) : TicketLookupResult
}

sealed interface ServiceTicketDecision {
    data object None : ServiceTicketDecision
    data class AskCode(val promptSection: String) : ServiceTicketDecision
    data class Found(
        val ticket: ServiceTicketInfo,
        val promptSection: String,
        val trackingUrl: String
    ) : ServiceTicketDecision
    data class EscalateNoStatus(
        val requestedCode: String,
        val replyText: String,
        val summary: String,
        val logReason: String
    ) : ServiceTicketDecision
}

/**
 * Mengambil dan menyimpan cache lokal `tickets.json` selama 10 menit.
 * Hanya mencari tiket berdasarkan kode `SRV-...` eksak dan tidak pernah menebak
 * dari nama pengirim ataupun tipe HP.
 */
class ServiceTicketRepository(
    private val cacheFile: File,
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val ticketsUrl: String = TICKETS_URL,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    constructor(context: Context) : this(
        cacheFile = File(context.filesDir, CACHE_FILE_NAME)
    )

    private val mutex = Mutex()
    private var memoryCache: ServiceTicketSnapshot? = null
    private var memoryRawJson: String? = null

    suspend fun evaluateMessage(message: String): ServiceTicketDecision {
        val codes = extractServiceCodes(message)
        if (codes.isEmpty()) {
            return if (isStatusInquiryWithoutCode(message)) {
                ServiceTicketDecision.AskCode(buildAskCodePromptSection())
            } else {
                ServiceTicketDecision.None
            }
        }

        val requestedCode = codes.first()
        return when (val result = lookupTicket(requestedCode)) {
            is TicketLookupResult.Found -> ServiceTicketDecision.Found(
                ticket = result.ticket,
                promptSection = buildFoundTicketPromptSection(result.ticket),
                trackingUrl = result.ticket.trackingUrl
            )

            is TicketLookupResult.NotFound -> ServiceTicketDecision.EscalateNoStatus(
                requestedCode = result.requestedCode,
                replyText = "Mohon maaf Kak, kode servis ${result.requestedCode} tidak ditemukan di sistem kami. Mohon periksa kembali kode di struk atau tunggu admin membantu mengecek langsung ya.",
                summary = "Kode servis ${result.requestedCode} tidak ditemukan di tickets.json",
                logReason = "Tiket ${result.requestedCode} tidak ditemukan"
            )

            is TicketLookupResult.StaleData -> ServiceTicketDecision.EscalateNoStatus(
                requestedCode = result.requestedCode,
                replyText = "Mohon maaf Kak, data status servis untuk kode ${result.requestedCode} belum diperbarui lebih dari 24 jam. Admin akan segera mengonfirmasi status terbarunya secara langsung ya.",
                summary = "Data tickets.json kedaluwarsa (>24 jam) saat cek ${result.requestedCode}",
                logReason = "Data status servis >24 jam (${result.requestedCode})"
            )

            is TicketLookupResult.FetchFailed -> ServiceTicketDecision.EscalateNoStatus(
                requestedCode = result.requestedCode,
                replyText = "Mohon maaf Kak, sistem cek status servis untuk kode ${result.requestedCode} sedang belum bisa diakses. Admin akan segera membantu mengecek statusnya langsung ya.",
                summary = "Gagal mengambil tickets.json untuk ${result.requestedCode}: ${result.reason}",
                logReason = "Gagal mengambil tickets.json (${result.requestedCode})"
            )
        }
    }

    suspend fun lookupTicket(rawCode: String): TicketLookupResult = withContext(Dispatchers.IO) {
        val code = rawCode.trim().uppercase()
        if (code.isEmpty()) {
            return@withContext TicketLookupResult.NotFound(rawCode)
        }

        val now = clock()
        val snapshot = mutex.withLock {
            val freshCached = resolveFreshCacheLocked(now)
            if (freshCached != null) {
                Result.success(freshCached)
            } else {
                fetchAndCacheLocked(now)
            }
        }.getOrElse { err ->
            return@withContext TicketLookupResult.FetchFailed(
                requestedCode = code,
                reason = err.message?.take(120).orEmpty().ifBlank { "Koneksi gagal" }
            )
        }

        val generatedAtMs = snapshot.generatedAtMs
        if (generatedAtMs == null || (now - generatedAtMs) > STALE_AFTER_MS) {
            return@withContext TicketLookupResult.StaleData(
                requestedCode = code,
                generatedAtRaw = snapshot.generatedAtRaw
            )
        }

        val found = snapshot.ticketsById[code]
            ?: return@withContext TicketLookupResult.NotFound(requestedCode = code)

        TicketLookupResult.Found(found)
    }

    private fun resolveFreshCacheLocked(nowMs: Long): ServiceTicketSnapshot? {
        val inMemory = memoryCache
        if (inMemory != null && (nowMs - inMemory.fetchedAtMs) in 0L until CACHE_TTL_MS) {
            return inMemory
        }

        val diskSnapshot = readDiskCache() ?: return null
        if ((nowMs - diskSnapshot.fetchedAtMs) in 0L until CACHE_TTL_MS) {
            memoryCache = diskSnapshot
            return diskSnapshot
        }
        return null
    }

    private fun fetchAndCacheLocked(nowMs: Long): Result<ServiceTicketSnapshot> {
        val request = Request.Builder()
            .url(ticketsUrl)
            .header("Accept", "application/json")
            .get()
            .build()

        return try {
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return Result.failure(IOException("HTTP ${response.code}"))
                }
                val body = response.body ?: return Result.failure(IOException("Respons kosong"))
                val rawJson = readBoundedUtf8(body.byteStream(), MAX_RESPONSE_BYTES)
                val snapshot = parseTicketsJson(rawJson, fetchedAtMs = nowMs)
                    .getOrElse { return Result.failure(it) }
                writeDiskCache(rawJson, nowMs)
                memoryCache = snapshot
                memoryRawJson = rawJson
                Result.success(snapshot)
            }
        } catch (_: UnknownHostException) {
            Result.failure(IOException("Tidak ada koneksi internet"))
        } catch (e: IOException) {
            Result.failure(IOException(e.message ?: "Koneksi gagal"))
        } catch (e: Exception) {
            Result.failure(IllegalStateException(e.message ?: "Format JSON tidak valid"))
        }
    }

    private fun readDiskCache(): ServiceTicketSnapshot? {
        if (!cacheFile.exists()) return null
        return runCatching {
            val envelope = JSONObject(cacheFile.readText(Charsets.UTF_8))
            val fetchedAtMs = envelope.optLong("fetchedAtMs", 0L)
            val rawJson = envelope.optString("rawJson", "")
            if (fetchedAtMs <= 0L || rawJson.isBlank()) return null
            val snapshot = parseTicketsJson(rawJson, fetchedAtMs = fetchedAtMs).getOrNull() ?: return null
            memoryRawJson = rawJson
            snapshot
        }.getOrNull()
    }

    private fun writeDiskCache(rawJson: String, fetchedAtMs: Long) {
        runCatching {
            cacheFile.parentFile?.mkdirs()
            val envelope = JSONObject()
                .put("fetchedAtMs", fetchedAtMs)
                .put("rawJson", rawJson)
            val tmpFile = File(cacheFile.parentFile, "${cacheFile.name}.tmp")
            tmpFile.writeText(envelope.toString(), Charsets.UTF_8)
            if (!tmpFile.renameTo(cacheFile)) {
                cacheFile.writeText(envelope.toString(), Charsets.UTF_8)
                tmpFile.delete()
            }
        }
    }

    private fun readBoundedUtf8(input: java.io.InputStream, maxBytes: Int): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        var total = 0
        input.use { stream ->
            while (true) {
                val read = stream.read(buf)
                if (read == -1) break
                total += read
                if (total > maxBytes) {
                    throw IOException("Ukuran file melebihi batas aman")
                }
                out.write(buf, 0, read)
            }
        }
        return out.toString(Charsets.UTF_8.name())
    }

    companion object {
        const val TICKETS_URL = "https://icelljpr.github.io/Publik/tickets.json"
        const val TRACKING_BASE_URL = "https://icelljpr.github.io/Publik/?kode="
        const val CACHE_TTL_MS = 10 * 60 * 1000L
        const val STALE_AFTER_MS = 24 * 60 * 60 * 1000L
        const val CACHE_FILE_NAME = "service_tickets_cache.json"
        private const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024

        private val SERVICE_CODE_REGEX = Regex(
            """(?<![\p{L}\p{N}])(SRV-[A-Za-z0-9][A-Za-z0-9-]{0,31})(?![\p{L}\p{N}])""",
            RegexOption.IGNORE_CASE
        )

        private val STATUS_INQUIRY_PHRASES = listOf(
            "sudah jadi",
            "udah jadi",
            "belum jadi",
            "blm jadi",
            "jadi po dreng",
            "dadi po dreng",
            "dadi opo durung",
            "cek status",
            "status servis",
            "status service",
            "status hp",
            "tlng cekno",
            "tolong cek",
            "cekno",
            "sampai mana",
            "gimana hp",
            "perkembangan servis",
            "perkembangan service",
            "kabar hp",
            "sudah selesai",
            "udah selesai",
            "sudah beres",
            "udah beres",
            "kapan jadi",
            "kapan selesai"
        )

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .build()

        fun extractServiceCodes(message: String): List<String> {
            if (message.isBlank()) return emptyList()
            return SERVICE_CODE_REGEX.findAll(message)
                .map { match ->
                    match.groupValues[1]
                        .trim()
                        .trimEnd('-', '.', ',', '?', '!')
                        .uppercase()
                }
                .filter { it.length > 4 && it.startsWith("SRV-") }
                .distinct()
                .toList()
        }

        fun isStatusInquiryWithoutCode(message: String): Boolean {
            if (message.isBlank()) return false
            if (extractServiceCodes(message).isNotEmpty()) return false
            val normalized = message.lowercase().replace(Regex("\\s+"), " ").trim()
            return STATUS_INQUIRY_PHRASES.any { OwnerHandoffManager.containsWholePhrase(normalized, it) }
        }

        fun parseTicketsJson(rawJson: String, fetchedAtMs: Long): Result<ServiceTicketSnapshot> {
            return try {
                val root = JSONObject(rawJson)
                val shopObj = root.optJSONObject("shop")
                val generatedAtRaw = shopObj?.optString("generatedAt", "")?.trim().orEmpty()
                val generatedAtMs = parseTimestampMs(
                    rawString = generatedAtRaw,
                    rawNumeric = shopObj?.optLong("generatedAt", 0L) ?: 0L
                )

                val ticketsArray = root.optJSONArray("tickets")
                    ?: root.optJSONArray("data")
                    ?: root.optJSONArray("items")
                    ?: return Result.failure(IllegalStateException("Daftar tiket tidak ditemukan"))

                val map = LinkedHashMap<String, ServiceTicketInfo>(ticketsArray.length())
                for (i in 0 until ticketsArray.length()) {
                    val item = ticketsArray.optJSONObject(i) ?: continue
                    val serviceId = item.optString("serviceId").trim()
                        .ifBlank { item.optString("id").trim() }
                        .ifBlank { item.optString("code").trim() }
                        .ifBlank { item.optString("kode").trim() }
                        .uppercase()
                    if (serviceId.isEmpty() || !serviceId.startsWith("SRV-")) continue

                    val brand = item.optString("brand").trim()
                    val model = item.optString("model").trim()
                    val combinedBrandModel = listOf(brand, model).filter { it.isNotBlank() }.joinToString(" ")
                    val deviceType = firstNonBlank(
                        item.optString("deviceType"),
                        item.optString("phoneType"),
                        item.optString("tipeHp"),
                        item.optString("device"),
                        item.optString("hp"),
                        item.optString("unit"),
                        combinedBrandModel
                    )
                    val statusLabel = firstNonBlank(
                        item.optString("statusLabel"),
                        item.optString("status_label"),
                        item.optString("status")
                    )
                    val estimate = firstNonBlank(
                        item.optString("estimasi"),
                        item.optString("estimate"),
                        item.optString("estimatedAt"),
                        item.optString("estimatedCompletion"),
                        item.optString("estimasiSelesai"),
                        item.optString("eta")
                    )
                    val updatedAt = firstNonBlank(
                        item.optString("updatedAt"),
                        item.optString("updated_at"),
                        item.optString("lastUpdated"),
                        item.optString("waktuUpdate")
                    )

                    // Simpan HANYA 4 data status + serviceId (tanpa nama, nomor HP, alamat, dll.)
                    map[serviceId] = ServiceTicketInfo(
                        serviceId = serviceId,
                        deviceType = deviceType.ifBlank { "-" },
                        statusLabel = statusLabel.ifBlank { "-" },
                        estimate = estimate.ifBlank { "-" },
                        updatedAt = updatedAt.ifBlank { "-" }
                    )
                }

                Result.success(
                    ServiceTicketSnapshot(
                        fetchedAtMs = fetchedAtMs,
                        generatedAtMs = generatedAtMs,
                        generatedAtRaw = generatedAtRaw,
                        ticketsById = map
                    )
                )
            } catch (e: Exception) {
                Result.failure(IllegalStateException("Format tickets.json tidak valid: ${e.message ?: "error"}"))
            }
        }

        fun parseTimestampMs(rawString: String, rawNumeric: Long = 0L): Long? {
            val trimmed = rawString.trim()
            if (trimmed.isNotEmpty()) {
                trimmed.toLongOrNull()?.let { num ->
                    return if (num in 1_000_000_000L..9_999_999_999L) num * 1000L else num.takeIf { it > 0L }
                }

                // Normalisasi ISO-8601 agar kompatibel dengan SimpleDateFormat di API 24+
                val normalized = trimmed
                    .replace(Regex("""\.(\d{3})\d+"""), ".$1")
                    .replace(Regex("""\.(\d{1,2})(?=[Z+-])""")) { m ->
                        "." + m.groupValues[1].padEnd(3, '0')
                    }
                    .replace(Regex("""([+-]\d{2}):(\d{2})$"""), "$1$2")
                    .replace(Regex("""Z$"""), "+0000")

                val patterns = listOf(
                    "yyyy-MM-dd'T'HH:mm:ss.SSSZ",
                    "yyyy-MM-dd'T'HH:mm:ssZ",
                    "yyyy-MM-dd'T'HH:mmZ",
                    "yyyy-MM-dd'T'HH:mm:ss",
                    "yyyy-MM-dd HH:mm:ssZ",
                    "yyyy-MM-dd HH:mm:ss"
                )
                for (pattern in patterns) {
                    val sdf = SimpleDateFormat(pattern, Locale.US).apply {
                        isLenient = false
                        timeZone = TimeZone.getTimeZone("UTC")
                    }
                    val pos = ParsePosition(0)
                    val parsed = sdf.parse(normalized, pos)
                    if (parsed != null && pos.index == normalized.length) {
                        return parsed.time
                    }
                }
            }

            if (rawNumeric > 0L) {
                return if (rawNumeric in 1_000_000_000L..9_999_999_999L) rawNumeric * 1000L else rawNumeric
            }
            return null
        }

        fun buildFoundTicketPromptSection(ticket: ServiceTicketInfo): String = buildString {
            append("Gunakan HANYA data resmi tiket berikut untuk menjawab pertanyaan status servis pelanggan:\n")
            append("- Tipe HP: ${ticket.deviceType}\n")
            append("- Status: ${ticket.statusLabel}\n")
            append("- Estimasi: ${ticket.estimate}\n")
            append("- Waktu update: ${ticket.updatedAt}\n")
            append("- Tautan cek status: ${ticket.trackingUrl}\n")
            append("ATURAN WAJIB:\n")
            append("- Sertakan tautan ${ticket.trackingUrl} apa adanya di balasan.\n")
            append("- Jangan mengarang data lain di luar informasi di atas.")
        }

        fun buildAskCodePromptSection(): String =
            "Pelanggan menanyakan status servis tanpa menyebutkan kode tiket SRV-... di struk.\n" +
                "ATURAN WAJIB:\n" +
                "- Minta dengan sopan agar pelanggan mengirimkan kode servis (format SRV-...) yang tertera di struk.\n" +
                "- JANGAN menebak tiket atau menyebutkan status servis apa pun dari nama pengirim maupun tipe HP."

        private fun firstNonBlank(vararg values: String): String =
            values.firstOrNull { it.isNotBlank() && !it.equals("null", ignoreCase = true) }?.trim().orEmpty()
    }
}
