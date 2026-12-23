package com.example.data

import android.content.Context
import com.example.model.GitHubRepoRef
import com.example.model.GitHubSkippedFile
import com.example.model.GitHubSourceCategory
import com.example.model.GitHubSourceDocument
import com.example.model.GitHubSourceFileEntry
import com.example.model.GitHubSourceManifest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.UnknownHostException
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

data class ExtractedZipSummary(
    val files: List<GitHubSourceFileEntry>,
    val skippedFiles: List<GitHubSkippedFile>,
    val totalExtractedBytes: Long
)

data class GitHubSyncResult(
    val manifest: GitHubSourceManifest,
    val mergedSelectedPaths: Set<String>
)

data class MergedSelectionResult(
    val selectedPaths: Set<String>,
    val filesWithNewFlag: List<GitHubSourceFileEntry>
)

class GitHubSourceRepository(
    private val rootBaseDir: File,
    private val httpClient: OkHttpClient = defaultHttpClient()
) {
    constructor(context: Context) : this(rootBaseDir = context.filesDir)

    private val sourcesDir: File
        get() = File(rootBaseDir, ROOT_DIR_NAME)

    private val manifestFile: File
        get() = File(sourcesDir, MANIFEST_FILE)

    suspend fun sync(
        rawRepoUrl: String,
        rawBranch: String,
        rawToken: String,
        previousManifest: GitHubSourceManifest?,
        previousSelectedPaths: Set<String>,
        hasSyncedOnce: Boolean,
        autoIncludeNewFiles: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ): Result<GitHubSyncResult> = withContext(Dispatchers.IO) {
        val repoRef = parseRepoUrl(rawRepoUrl).getOrElse { return@withContext Result.failure(it) }
        val branch = validateBranch(rawBranch).getOrElse { return@withContext Result.failure(it) }
        val token = rawToken.trim()

        val encodedBranch = if (branch.isNotEmpty()) {
            branch.split('/').joinToString("/") { java.net.URLEncoder.encode(it, "UTF-8").replace("+", "%20") }
        } else {
            ""
        }
        val initialUrl = if (encodedBranch.isNotEmpty()) {
            "https://$ALLOWED_TOKEN_HOST/repos/${repoRef.owner}/${repoRef.repo}/zipball/$encodedBranch"
        } else {
            "https://$ALLOWED_TOKEN_HOST/repos/${repoRef.owner}/${repoRef.repo}/zipball"
        }

        val tempDir = File(rootBaseDir, "${ROOT_DIR_NAME}_tmp_${UUID.randomUUID().toString().take(8)}")
        try {
            val resolvedZipStream = downloadZipballWithSafeRedirects(initialUrl, token)
                .getOrElse { return@withContext Result.failure(it) }

            val extracted = resolvedZipStream.use { input ->
                extractZipballSafely(input, tempDir)
            }.getOrElse { err ->
                tempDir.deleteRecursively()
                return@withContext Result.failure(err)
            }

            if (extracted.files.isEmpty()) {
                tempDir.deleteRecursively()
                return@withContext Result.failure(
                    IllegalStateException(
                        "Repo tidak berisi file .md atau .txt di folder rules/, skills/, atau knowledge/."
                    )
                )
            }

            val merged = mergeFileSelection(
                newFiles = extracted.files,
                previousFiles = previousManifest?.files.orEmpty(),
                previousSelectedPaths = previousSelectedPaths,
                hasSyncedOnce = hasSyncedOnce,
                autoIncludeNewFiles = autoIncludeNewFiles
            )

            val tempDocs = readDocumentsFromDir(tempDir, merged.filesWithNewFlag)
            val truncationWarnings = PromptContextSelector.detectSyncTruncationWarnings(tempDocs)

            val finalManifest = GitHubSourceManifest(
                repoUrl = repoRef.canonicalUrl,
                branch = branch,
                resolvedBranch = branch.ifBlank { "default" },
                syncedAtMs = nowMs,
                files = merged.filesWithNewFlag,
                skippedFiles = extracted.skippedFiles,
                truncatedWarnings = truncationWarnings
            )

            writeManifest(File(tempDir, MANIFEST_FILE), finalManifest)
            replaceSourcesAtomically(tempDir, sourcesDir)

            Result.success(
                GitHubSyncResult(
                    manifest = finalManifest,
                    mergedSelectedPaths = merged.selectedPaths
                )
            )
        } catch (e: UnknownHostException) {
            tempDir.deleteRecursively()
            Result.failure(IOException("Tidak ada koneksi internet atau server GitHub tidak dapat dijangkau."))
        } catch (e: IOException) {
            tempDir.deleteRecursively()
            Result.failure(IOException(sanitizeError(e.message, token)))
        } catch (e: SecurityException) {
            tempDir.deleteRecursively()
            Result.failure(SecurityException(sanitizeError(e.message, token)))
        } catch (e: Exception) {
            tempDir.deleteRecursively()
            Result.failure(IllegalStateException("Gagal menyinkronkan repo: ${sanitizeError(e.message, token)}"))
        }
    }

    private fun downloadZipballWithSafeRedirects(
        startUrl: String,
        token: String
    ): Result<InputStream> {
        var currentUrl = startUrl
        val noRedirectClient = httpClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

        for (hop in 0 until MAX_REDIRECTS) {
            val uri = runCatching { URI(currentUrl) }.getOrNull()
                ?: return Result.failure(IllegalArgumentException("URL pengalihan tidak valid."))
            if (!uri.scheme.equals("https", ignoreCase = true)) {
                return Result.failure(SecurityException("Koneksi non-HTTPS ditolak."))
            }
            val host = uri.host.orEmpty()
            val reqBuilder = Request.Builder()
                .url(currentUrl)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "BalasAI-Android")
                .get()

            // Kirim token HANYA ke api.github.com; jangan pernah diteruskan ke host redirect lain.
            if (token.isNotEmpty() && host.equals(ALLOWED_TOKEN_HOST, ignoreCase = true)) {
                reqBuilder.header("Authorization", "Bearer $token")
            }

            val response = try {
                noRedirectClient.newCall(reqBuilder.build()).execute()
            } catch (e: UnknownHostException) {
                return Result.failure(IOException("Tidak ada koneksi internet."))
            } catch (e: IOException) {
                return Result.failure(IOException("Koneksi gagal ke GitHub: ${sanitizeError(e.message, token)}"))
            }

            if (response.code in listOf(301, 302, 303, 307, 308)) {
                val location = response.header("Location")
                response.close()
                if (location.isNullOrBlank()) {
                    return Result.failure(IOException("Respons redirect GitHub tidak lengkap."))
                }
                currentUrl = try {
                    uri.resolve(location).toString()
                } catch (_: Exception) {
                    return Result.failure(IOException("URL redirect GitHub tidak valid."))
                }
                continue
            }

            if (!response.isSuccessful) {
                val code = response.code
                response.close()
                val msg = when (code) {
                    401, 403 -> "Token ditolak atau kuota API GitHub habis (HTTP $code)."
                    404 -> "Repo atau branch tidak ditemukan (HTTP 404)."
                    else -> "Gagal mengunduh arsip dari GitHub (HTTP $code)."
                }
                return Result.failure(IOException(msg))
            }

            val body = response.body
            if (body == null) {
                response.close()
                return Result.failure(IOException("Arsip GitHub kosong."))
            }

            // Batasi unduhan mentah maksimal 5 MB.
            val buffer = ByteArray(8192)
            val baos = ByteArrayOutputStream()
            var totalRead = 0L
            try {
                body.byteStream().use { stream ->
                    while (true) {
                        val read = stream.read(buffer)
                        if (read == -1) break
                        totalRead += read
                        if (totalRead > MAX_DOWNLOAD_BYTES) {
                            return Result.failure(
                                IllegalStateException("Ukuran unduhan arsip melebihi batas maksimal 5 MB.")
                            )
                        }
                        baos.write(buffer, 0, read)
                    }
                }
            } finally {
                response.close()
            }

            return Result.success(baos.toByteArray().inputStream())
        }

        return Result.failure(IOException("Terlalu banyak pengalihan dari GitHub."))
    }

    fun loadManifest(): GitHubSourceManifest? {
        val file = manifestFile
        if (!file.exists() || !file.isFile) return null
        return runCatching {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            val filesArr = root.optJSONArray("files") ?: JSONArray()
            val files = mutableListOf<GitHubSourceFileEntry>()
            for (i in 0 until filesArr.length()) {
                val obj = filesArr.optJSONObject(i) ?: continue
                val cat = GitHubSourceCategory.fromFolderName(obj.optString("category")) ?: continue
                val path = obj.optString("path").trim()
                val fileName = obj.optString("fileName").trim()
                if (path.isEmpty() || fileName.isEmpty()) continue
                files.add(
                    GitHubSourceFileEntry(
                        path = path,
                        category = cat,
                        fileName = fileName,
                        byteSize = obj.optInt("byteSize", 0),
                        isNew = obj.optBoolean("isNew", false)
                    )
                )
            }

            val skippedArr = root.optJSONArray("skippedFiles") ?: JSONArray()
            val skipped = mutableListOf<GitHubSkippedFile>()
            for (i in 0 until skippedArr.length()) {
                val obj = skippedArr.optJSONObject(i) ?: continue
                val path = obj.optString("path")
                val reason = obj.optString("reason")
                if (path.isNotBlank()) skipped.add(GitHubSkippedFile(path, reason))
            }

            val warnArr = root.optJSONArray("truncatedWarnings") ?: JSONArray()
            val warnings = mutableListOf<String>()
            for (i in 0 until warnArr.length()) {
                val w = warnArr.optString(i)
                if (w.isNotBlank()) warnings.add(w)
            }

            GitHubSourceManifest(
                repoUrl = root.optString("repoUrl"),
                branch = root.optString("branch"),
                resolvedBranch = root.optString("resolvedBranch", "default"),
                syncedAtMs = root.optLong("syncedAtMs", 0L),
                files = files,
                skippedFiles = skipped,
                truncatedWarnings = warnings
            )
        }.getOrNull()
    }

    fun loadDocuments(manifest: GitHubSourceManifest? = loadManifest()): List<GitHubSourceDocument> {
        val current = manifest ?: return emptyList()
        if (!sourcesDir.exists()) return emptyList()
        return readDocumentsFromDir(sourcesDir, current.files)
    }

    fun clearLocalData() {
        runCatching {
            if (sourcesDir.exists()) {
                sourcesDir.deleteRecursively()
            }
        }
    }

    private fun readDocumentsFromDir(
        baseDir: File,
        entries: List<GitHubSourceFileEntry>
    ): List<GitHubSourceDocument> {
        val baseCanonical = baseDir.canonicalFile.path + File.separator
        val docs = mutableListOf<GitHubSourceDocument>()
        for (entry in entries) {
            val file = File(baseDir, entry.path)
            val canonical = runCatching { file.canonicalFile.path }.getOrNull() ?: continue
            if (!canonical.startsWith(baseCanonical)) continue
            if (!file.exists() || !file.isFile) continue
            val content = runCatching {
                FileInputStream(file).use { it.readBytes().toString(Charsets.UTF_8) }
            }.getOrNull() ?: continue
            docs.add(GitHubSourceDocument(entry = entry, content = content))
        }
        return docs
    }

    private fun writeManifest(target: File, manifest: GitHubSourceManifest) {
        val filesArr = JSONArray()
        manifest.files.forEach { f ->
            filesArr.put(
                JSONObject()
                    .put("path", f.path)
                    .put("category", f.category.folderName)
                    .put("fileName", f.fileName)
                    .put("byteSize", f.byteSize)
                    .put("isNew", f.isNew)
            )
        }
        val skippedArr = JSONArray()
        manifest.skippedFiles.forEach { s ->
            skippedArr.put(
                JSONObject()
                    .put("path", s.path)
                    .put("reason", s.reason)
            )
        }
        val warnArr = JSONArray()
        manifest.truncatedWarnings.forEach { warnArr.put(it) }

        val root = JSONObject()
            .put("repoUrl", manifest.repoUrl)
            .put("branch", manifest.branch)
            .put("resolvedBranch", manifest.resolvedBranch)
            .put("syncedAtMs", manifest.syncedAtMs)
            .put("files", filesArr)
            .put("skippedFiles", skippedArr)
            .put("truncatedWarnings", warnArr)

        target.writeText(root.toString(), Charsets.UTF_8)
    }

    private fun replaceSourcesAtomically(tempDir: File, targetDir: File) {
        val backupDir = File(rootBaseDir, "${ROOT_DIR_NAME}_old_${UUID.randomUUID().toString().take(8)}")
        if (targetDir.exists()) {
            val movedOld = targetDir.renameTo(backupDir)
            if (!movedOld) {
                backupDir.deleteRecursively()
                targetDir.copyRecursively(backupDir, overwrite = true)
                targetDir.deleteRecursively()
            }
        }

        val movedNew = tempDir.renameTo(targetDir)
        if (!movedNew) {
            try {
                tempDir.copyRecursively(targetDir, overwrite = true)
                tempDir.deleteRecursively()
            } catch (e: Exception) {
                targetDir.deleteRecursively()
                if (backupDir.exists()) {
                    backupDir.renameTo(targetDir)
                }
                throw e
            }
        }

        if (backupDir.exists()) {
            backupDir.deleteRecursively()
        }
    }

    companion object {
        const val ROOT_DIR_NAME = "github_sources"
        const val MANIFEST_FILE = "manifest.json"
        const val ALLOWED_TOKEN_HOST = "api.github.com"
        const val MAX_DOWNLOAD_BYTES = 5 * 1024 * 1024L // 5 MB
        const val MAX_FILE_BYTES = 128 * 1024           // 128 KB
        const val MAX_FILE_COUNT = 100
        private const val MAX_REDIRECTS = 5
        private val ALLOWED_EXTENSIONS = setOf("md", "txt")
        private val VALID_OWNER_REPO_REGEX = Regex("^[a-zA-Z0-9._-]+$")
        private val VALID_BRANCH_REGEX = Regex("^[a-zA-Z0-9._/-]+$")

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()

        fun parseRepoUrl(rawUrl: String): Result<GitHubRepoRef> {
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty()) {
                return Result.failure(
                    IllegalArgumentException("URL repo tidak valid. Masukkan https://github.com/pemilik/repo.")
                )
            }

            val uri = runCatching { URI(trimmed) }.getOrNull()
                ?: return Result.failure(
                    IllegalArgumentException("URL repo tidak valid. Gunakan format https://github.com/pemilik/repo.")
                )

            if (!uri.scheme.equals("https", ignoreCase = true) ||
                !uri.host.equals("github.com", ignoreCase = true) ||
                !uri.userInfo.isNullOrBlank() ||
                !uri.query.isNullOrBlank() ||
                !uri.fragment.isNullOrBlank()
            ) {
                return Result.failure(
                    IllegalArgumentException("URL repo tidak valid. Gunakan format https://github.com/pemilik/repo.")
                )
            }

            val rawPath = uri.path.orEmpty().trim('/')
            val parts = rawPath.split('/').filter { it.isNotBlank() }
            if (parts.size != 2) {
                return Result.failure(
                    IllegalArgumentException("URL repo tidak valid. Gunakan format https://github.com/pemilik/repo.")
                )
            }

            val owner = parts[0]
            val repo = parts[1].removeSuffix(".git")
            if (owner.isBlank() || repo.isBlank() ||
                owner == "." || owner == ".." || repo == "." || repo == ".." ||
                !VALID_OWNER_REPO_REGEX.matches(owner) || !VALID_OWNER_REPO_REGEX.matches(repo)
            ) {
                return Result.failure(
                    IllegalArgumentException("URL repo tidak valid. Nama pemilik atau repo mengandung karakter terlarang.")
                )
            }

            return Result.success(GitHubRepoRef(owner = owner, repo = repo))
        }

        fun validateBranch(rawBranch: String): Result<String> {
            val trimmed = rawBranch.trim()
            if (trimmed.isEmpty()) return Result.success("")
            if (trimmed.contains("..") ||
                trimmed.startsWith("/") ||
                trimmed.endsWith("/") ||
                !VALID_BRANCH_REGEX.matches(trimmed)
            ) {
                return Result.failure(
                    IllegalArgumentException("Nama branch tidak valid.")
                )
            }
            return Result.success(trimmed)
        }

        /**
         * Ekstraksi arsip zipball GitHub secara aman:
         * - Membuang satu folder induk bawaan GitHub.
         * - Menolak zip slip dengan pengecekan canonical path.
         * - Hanya mengambil file .md dan .txt di rules/, skills/, knowledge/.
         * - Menghitung batas byte dari data yang benar-benar diekstrak.
         */
        fun extractZipballSafely(
            zipInputStream: InputStream,
            targetDir: File
        ): Result<ExtractedZipSummary> {
            if (!targetDir.exists() && !targetDir.mkdirs()) {
                return Result.failure(IOException("Tidak dapat membuat folder sementara penyimpanan."))
            }
            val canonicalBase = targetDir.canonicalFile.path + File.separator
            val accepted = mutableListOf<GitHubSourceFileEntry>()
            val skipped = mutableListOf<GitHubSkippedFile>()
            var totalExtractedBytes = 0L

            try {
                ZipInputStream(zipInputStream).use { zis ->
                    val buffer = ByteArray(4096)
                    while (true) {
                        val entry = zis.nextEntry ?: break
                        val rawName = entry.name

                        if (rawName.contains('\u0000') || rawName.contains('\\')) {
                            return Result.failure(SecurityException("Arsip mengandung path tidak aman (zip slip ditolak)."))
                        }

                        // Cek zip slip pada path mentah & sesudah membuang folder induk zipball
                        val rawResolved = File(targetDir, rawName).canonicalFile.path
                        if (!rawResolved.startsWith(canonicalBase) && rawResolved != targetDir.canonicalFile.path) {
                            return Result.failure(SecurityException("Arsip mengandung path tidak aman (zip slip ditolak)."))
                        }

                        if (entry.isDirectory) {
                            zis.closeEntry()
                            continue
                        }

                        // Buang satu folder induk bawaan zipball GitHub (mis. owner-repo-sha/)
                        val slashIndex = rawName.indexOf('/')
                        if (slashIndex < 0 || slashIndex == rawName.lastIndex) {
                            zis.closeEntry()
                            continue
                        }
                        val relativePath = rawName.substring(slashIndex + 1).trimStart('/')
                        if (relativePath.isBlank()) {
                            zis.closeEntry()
                            continue
                        }

                        val segments = relativePath.split('/')
                        if (segments.any { it.isBlank() || it == "." || it == ".." }) {
                            return Result.failure(SecurityException("Arsip mengandung path tidak aman (zip slip ditolak)."))
                        }

                        val category = GitHubSourceCategory.fromFolderName(segments.first())
                        if (category == null || segments.size < 2) {
                            zis.closeEntry()
                            continue
                        }

                        val fileName = segments.last()
                        val ext = fileName.substringAfterLast('.', "").lowercase()
                        if (ext !in ALLOWED_EXTENSIONS) {
                            skipped.add(GitHubSkippedFile(relativePath, "Ekstensi tidak didukung"))
                            zis.closeEntry()
                            continue
                        }

                        if (accepted.size >= MAX_FILE_COUNT) {
                            skipped.add(GitHubSkippedFile(relativePath, "Melebihi batas $MAX_FILE_COUNT file"))
                            zis.closeEntry()
                            continue
                        }

                        val output = ByteArrayOutputStream()
                        var entryBytes = 0
                        var fileTooLarge = false
                        while (true) {
                            val read = zis.read(buffer)
                            if (read == -1) break
                            entryBytes += read
                            totalExtractedBytes += read
                            if (totalExtractedBytes > MAX_DOWNLOAD_BYTES) {
                                return Result.failure(
                                    IllegalStateException("Total ukuran file yang diekstrak melebihi batas 5 MB.")
                                )
                            }
                            if (entryBytes > MAX_FILE_BYTES) {
                                fileTooLarge = true
                                break
                            }
                            output.write(buffer, 0, read)
                        }
                        zis.closeEntry()

                        if (fileTooLarge) {
                            skipped.add(GitHubSkippedFile(relativePath, "Ukuran melebihi 128 KB"))
                            continue
                        }

                        val bytes = output.toByteArray()
                        if (bytes.isEmpty()) {
                            skipped.add(GitHubSkippedFile(relativePath, "File kosong"))
                            continue
                        }
                        if (bytes.any { it == 0.toByte() }) {
                            skipped.add(GitHubSkippedFile(relativePath, "Bukan file teks yang valid"))
                            continue
                        }

                        val cleanedText = bytes.toString(Charsets.UTF_8)
                            .removePrefix("\uFEFF")
                            .replace("\r\n", "\n")
                            .replace('\r', '\n')
                            .filter { ch -> ch == '\n' || ch == '\t' || ch.code >= 0x20 }
                            .trim()

                        if (cleanedText.isEmpty()) {
                            skipped.add(GitHubSkippedFile(relativePath, "Isi file kosong setelah dibersihkan"))
                            continue
                        }

                        val destFile = File(targetDir, relativePath)
                        val destCanonical = destFile.canonicalFile.path
                        if (!destCanonical.startsWith(canonicalBase)) {
                            return Result.failure(SecurityException("Arsip mengandung path tidak aman (zip slip ditolak)."))
                        }
                        destFile.parentFile?.mkdirs()
                        destFile.writeText(cleanedText, Charsets.UTF_8)

                        accepted.add(
                            GitHubSourceFileEntry(
                                path = relativePath,
                                category = category,
                                fileName = fileName,
                                byteSize = bytes.size
                            )
                        )
                    }
                }
            } catch (e: SecurityException) {
                return Result.failure(e)
            } catch (e: IllegalStateException) {
                return Result.failure(e)
            } catch (e: Exception) {
                return Result.failure(IOException("Gagal mengekstrak arsip ZIP dari GitHub."))
            }

            return Result.success(
                ExtractedZipSummary(
                    files = accepted.sortedBy { it.path.lowercase() },
                    skippedFiles = skipped.sortedBy { it.path.lowercase() },
                    totalExtractedBytes = totalExtractedBytes
                )
            )
        }

        fun mergeFileSelection(
            newFiles: List<GitHubSourceFileEntry>,
            previousFiles: List<GitHubSourceFileEntry>,
            previousSelectedPaths: Set<String>,
            hasSyncedOnce: Boolean,
            autoIncludeNewFiles: Boolean
        ): MergedSelectionResult {
            val previousAllPaths = previousFiles.map { it.path }.toSet()
            val updatedSelected = mutableSetOf<String>()
            val annotatedFiles = newFiles.map { entry ->
                if (!hasSyncedOnce) {
                    updatedSelected.add(entry.path)
                    entry.copy(isNew = false)
                } else {
                    val existedBefore = entry.path in previousAllPaths
                    if (existedBefore) {
                        if (entry.path in previousSelectedPaths) {
                            updatedSelected.add(entry.path)
                        }
                        entry.copy(isNew = false)
                    } else {
                        if (autoIncludeNewFiles) {
                            updatedSelected.add(entry.path)
                            entry.copy(isNew = false)
                        } else {
                            entry.copy(isNew = true)
                        }
                    }
                }
            }
            return MergedSelectionResult(
                selectedPaths = updatedSelected,
                filesWithNewFlag = annotatedFiles
            )
        }

        fun sanitizeError(message: String?, token: String): String {
            val raw = message ?: "Terjadi kesalahan."
            return if (token.isNotEmpty()) raw.replace(token, "[REDACTED]") else raw
        }
    }
}
