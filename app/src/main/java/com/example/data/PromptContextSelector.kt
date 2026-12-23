package com.example.data

import com.example.model.GitHubSelectedContext
import com.example.model.GitHubSkillDoc
import com.example.model.GitHubSourceCategory
import com.example.model.GitHubSourceDocument

/**
 * Fungsi murni untuk memilih dan membatasi konten rules/, skills/, dan knowledge/
 * dari penyimpanan lokal agar sesuai dengan pesan masuk tanpa koneksi ke GitHub.
 */
object PromptContextSelector {

    const val MAX_RULES_CHARS = 8_000
    const val MAX_SKILLS_COUNT = 2
    const val MAX_SKILLS_CHARS = 4_000
    const val MAX_KNOWLEDGE_CHARS = 8_000
    const val MAX_CONVERSATION_HISTORY_CHARS = 2_000
    const val MAX_PREVIOUS_MESSAGES_FOR_CONTEXT = 2
    private const val MIN_PARTIAL_CHUNK_CHARS = 120

    private val STOP_WORDS = setOf(
        "yang", "dan", "atau", "di", "ke", "dari", "ini", "itu", "ada", "apa", "apakah",
        "saya", "aku", "kamu", "kak", "gan", "min", "admin", "pak", "bu", "mas", "mbak",
        "ya", "iya", "tidak", "gak", "ga", "nggak", "bisa", "boleh", "dong", "deh", "nih",
        "untuk", "dengan", "pada", "juga", "sudah", "belum", "akan", "mau", "ingin", "minta",
        "tolong", "halo", "hai", "hi", "hello", "selamat", "pagi", "siang", "sore", "malam",
        "terima", "kasih", "makasih", "the", "and", "or", "is", "are", "for", "with", "this", "that"
    )

    data class KnowledgeChunk(
        val path: String,
        val title: String,
        val text: String
    )

    fun parseSkillFrontmatter(path: String, rawContent: String): GitHubSkillDoc {
        val normalized = normalizeNewlines(rawContent).trim()
        val fallbackName = path.substringAfterLast('/')
            .substringBeforeLast('.')
            .ifBlank { path }

        if (!normalized.startsWith("---\n")) {
            return GitHubSkillDoc(
                path = path,
                name = fallbackName,
                description = "",
                keywords = emptyList(),
                body = normalized
            )
        }

        val closingMatch = Regex("(?m)^---\\s*$").find(normalized, startIndex = 4)
        if (closingMatch == null) {
            return GitHubSkillDoc(
                path = path,
                name = fallbackName,
                description = "",
                keywords = emptyList(),
                body = normalized
            )
        }

        val frontmatter = normalized.substring(4, closingMatch.range.first).trim()
        val body = normalized.substring(closingMatch.range.last + 1).trim()

        var name = ""
        var description = ""
        var keywords = emptyList<String>()

        frontmatter.lines().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) return@forEach
            val sepIdx = trimmed.indexOf(':')
            if (sepIdx <= 0) return@forEach
            val key = trimmed.substring(0, sepIdx).trim().lowercase()
            val value = trimmed.substring(sepIdx + 1).trim()
                .removeSurrounding("\"")
                .removeSurrounding("'")
                .trim()
            when (key) {
                "name" -> if (value.isNotBlank()) name = value
                "description" -> if (value.isNotBlank()) description = value
                "keywords" -> {
                    val cleaned = value.removePrefix("[").removeSuffix("]")
                    keywords = cleaned.split(",")
                        .map { it.trim().removeSurrounding("\"").removeSurrounding("'").trim() }
                        .filter { it.isNotBlank() }
                }
            }
        }

        return GitHubSkillDoc(
            path = path,
            name = name.ifBlank { fallbackName },
            description = description,
            keywords = keywords,
            body = body.ifBlank { normalized }
        )
    }

    fun splitKnowledgeByHeadings(doc: GitHubSourceDocument): List<KnowledgeChunk> {
        val text = normalizeNewlines(doc.content).trim()
        if (text.isEmpty()) return emptyList()

        val headingRegex = Regex("^#{1,6}\\s+(.+)$")
        val lines = text.lines()
        val chunks = mutableListOf<KnowledgeChunk>()
        val fallbackTitle = doc.entry.fileName.substringBeforeLast('.').ifBlank { doc.entry.fileName }

        var currentTitle = fallbackTitle
        val buffer = mutableListOf<String>()

        fun flush() {
            val joined = buffer.joinToString("\n").trim()
            if (joined.isNotEmpty()) {
                chunks.add(KnowledgeChunk(path = doc.entry.path, title = currentTitle, text = joined))
            }
            buffer.clear()
        }

        for (line in lines) {
            val match = headingRegex.matchEntire(line.trim())
            if (match != null) {
                flush()
                currentTitle = match.groupValues[1].trim().ifBlank { fallbackTitle }
                buffer.add(line)
            } else {
                buffer.add(line)
            }
        }
        flush()
        return chunks
    }

    fun selectContext(
        incomingMessage: String,
        documents: List<GitHubSourceDocument>,
        enabledPaths: Set<String>? = null
    ): GitHubSelectedContext {
        val activeDocs = if (enabledPaths != null) {
            documents.filter { it.entry.path in enabledPaths }
        } else {
            documents
        }
        if (activeDocs.isEmpty()) return GitHubSelectedContext()

        val rulesResult = buildRulesSection(
            activeDocs.filter { it.entry.category == GitHubSourceCategory.RULES }
        )
        val skillsResult = selectRelevantSkills(
            incomingMessage = incomingMessage,
            skillDocs = activeDocs.filter { it.entry.category == GitHubSourceCategory.SKILLS }
        )
        val knowledgeResult = selectRelevantKnowledge(
            incomingMessage = incomingMessage,
            knowledgeDocs = activeDocs.filter { it.entry.category == GitHubSourceCategory.KNOWLEDGE }
        )

        return GitHubSelectedContext(
            rulesContent = rulesResult.first,
            rulesWasTruncated = rulesResult.second,
            skillsContent = skillsResult.content,
            matchedSkillNames = skillsResult.names,
            skillsWasTruncated = skillsResult.truncated,
            knowledgeContent = knowledgeResult.content,
            matchedKnowledgeTitles = knowledgeResult.titles,
            knowledgeWasTruncated = knowledgeResult.truncated
        )
    }

    /**
     * Memformat riwayat log menjadi pasangan Pelanggan/Admin berurutan lama ke baru,
     * dengan batas [maxChars] karakter (membuang pasangan terlama lebih dulu).
     */
    fun formatConversationHistory(
        logs: List<ReplyLogEntity>,
        maxChars: Int = MAX_CONVERSATION_HISTORY_CHARS
    ): String {
        if (logs.isEmpty() || maxChars <= 0) return ""
        val pairs = logs
            .sortedWith(compareBy<ReplyLogEntity>({ it.timestamp }, { it.id }))
            .mapNotNull { log ->
                val customer = normalizeNewlines(log.incomingMessage).trim()
                val admin = normalizeNewlines(log.replyMessage).trim()
                if (customer.isEmpty() && admin.isEmpty()) return@mapNotNull null
                buildString {
                    if (customer.isNotEmpty()) append("Pelanggan: ").append(customer)
                    if (customer.isNotEmpty() && admin.isNotEmpty()) append('\n')
                    if (admin.isNotEmpty()) append("Admin: ").append(admin)
                }
            }
        if (pairs.isEmpty()) return ""

        val keptNewestFirst = mutableListOf<String>()
        var totalChars = 0
        for (pair in pairs.asReversed()) {
            val separatorLen = if (keptNewestFirst.isEmpty()) 0 else 2
            if (totalChars + separatorLen + pair.length <= maxChars) {
                keptNewestFirst.add(pair)
                totalChars += separatorLen + pair.length
            } else {
                if (keptNewestFirst.isEmpty()) {
                    keptNewestFirst.add(pair.takeLast(maxChars).trimStart())
                }
                break
            }
        }
        return keptNewestFirst.asReversed().joinToString("\n\n")
    }

    /**
     * Menggabungkan pesan pelanggan saat ini dengan maksimal [maxPreviousCustomerMessages]
     * pesan pelanggan sebelumnya untuk memperluas pencocokan kata kunci skills/ dan knowledge/.
     */
    fun buildKeywordMatchingText(
        currentMessage: String,
        recentLogs: List<ReplyLogEntity>,
        maxPreviousCustomerMessages: Int = MAX_PREVIOUS_MESSAGES_FOR_CONTEXT
    ): String {
        val previousMessages = if (maxPreviousCustomerMessages > 0) {
            recentLogs
                .sortedWith(compareBy<ReplyLogEntity>({ it.timestamp }, { it.id }))
                .map { normalizeNewlines(it.incomingMessage).trim() }
                .filter { it.isNotEmpty() }
                .takeLast(maxPreviousCustomerMessages)
        } else {
            emptyList()
        }
        val current = normalizeNewlines(currentMessage).trim()
        return (previousMessages + current)
            .filter { it.isNotEmpty() }
            .joinToString("\n")
    }

    fun detectSyncTruncationWarnings(documents: List<GitHubSourceDocument>): List<String> {
        val warnings = mutableListOf<String>()

        val rulesChars = documents
            .filter { it.entry.category == GitHubSourceCategory.RULES }
            .sortedWith(compareBy({ it.entry.fileName.lowercase() }, { it.entry.path.lowercase() }))
            .joinToString("\n\n") { formatRuleBlock(it) }
            .length
        if (rulesChars > MAX_RULES_CHARS) {
            warnings.add(
                "Total isi folder rules/ ($rulesChars karakter) melebihi batas $MAX_RULES_CHARS karakter dan akan dipotong saat menyusun prompt."
            )
        }

        val oversizedSkills = documents
            .filter { it.entry.category == GitHubSourceCategory.SKILLS }
            .map { parseSkillFrontmatter(it.entry.path, it.content) }
            .filter { formatSkillBlock(it).length > MAX_SKILLS_CHARS }
        if (oversizedSkills.isNotEmpty()) {
            warnings.add(
                "${oversizedSkills.size} file skills/ melebihi batas $MAX_SKILLS_CHARS karakter dan akan dipotong saat dipakai."
            )
        }

        val oversizedKnowledgeChunks = documents
            .filter { it.entry.category == GitHubSourceCategory.KNOWLEDGE }
            .flatMap { splitKnowledgeByHeadings(it) }
            .count { it.text.length > MAX_KNOWLEDGE_CHARS }
        if (oversizedKnowledgeChunks > 0) {
            warnings.add(
                "$oversizedKnowledgeChunks bagian knowledge/ melebihi batas $MAX_KNOWLEDGE_CHARS karakter dan akan dipotong saat dipakai."
            )
        }

        return warnings
    }

    private fun buildRulesSection(ruleDocs: List<GitHubSourceDocument>): Pair<String, Boolean> {
        if (ruleDocs.isEmpty()) return "" to false
        val joined = ruleDocs
            .sortedWith(compareBy({ it.entry.fileName.lowercase() }, { it.entry.path.lowercase() }))
            .joinToString("\n\n") { formatRuleBlock(it) }
            .trim()
        if (joined.length <= MAX_RULES_CHARS) return joined to false
        return joined.take(MAX_RULES_CHARS).trimEnd() to true
    }

    private fun formatRuleBlock(doc: GitHubSourceDocument): String =
        "### ${doc.entry.fileName}\n${normalizeNewlines(doc.content).trim()}"

    private fun formatSkillBlock(skill: GitHubSkillDoc): String {
        val header = if (skill.description.isNotBlank()) {
            "### ${skill.name}\nDeskripsi: ${skill.description}\n"
        } else {
            "### ${skill.name}\n"
        }
        return (header + skill.body.trim()).trim()
    }

    private data class SkillSelection(
        val content: String = "",
        val names: List<String> = emptyList(),
        val truncated: Boolean = false
    )

    private fun selectRelevantSkills(
        incomingMessage: String,
        skillDocs: List<GitHubSourceDocument>
    ): SkillSelection {
        if (incomingMessage.isBlank() || skillDocs.isEmpty()) return SkillSelection()

        val messageLower = normalizeSearchText(incomingMessage)
        val messageTokens = tokenize(incomingMessage)
        if (messageTokens.isEmpty() && messageLower.isBlank()) return SkillSelection()

        val scored = skillDocs.mapNotNull { doc ->
            val parsed = parseSkillFrontmatter(doc.entry.path, doc.content)
            val score = scoreSkill(parsed, messageLower, messageTokens)
            if (score > 0) parsed to score else null
        }.sortedWith(
            compareByDescending<Pair<GitHubSkillDoc, Int>> { it.second }
                .thenBy { it.first.name.lowercase() }
        ).take(MAX_SKILLS_COUNT)

        if (scored.isEmpty()) return SkillSelection()

        val sb = StringBuilder()
        val chosenNames = mutableListOf<String>()
        var truncated = false

        for ((skill, _) in scored) {
            val block = formatSkillBlock(skill)
            val separator = if (sb.isEmpty()) "" else "\n\n"
            val remaining = MAX_SKILLS_CHARS - sb.length - separator.length
            if (remaining <= 0) {
                truncated = true
                break
            }
            if (block.length <= remaining) {
                sb.append(separator).append(block)
                chosenNames.add(skill.name)
            } else {
                if (remaining >= MIN_PARTIAL_CHUNK_CHARS || sb.isEmpty()) {
                    sb.append(separator).append(block.take(remaining).trimEnd())
                    chosenNames.add(skill.name)
                }
                truncated = true
                break
            }
        }

        return SkillSelection(
            content = sb.toString().trim(),
            names = chosenNames,
            truncated = truncated
        )
    }

    private fun scoreSkill(
        skill: GitHubSkillDoc,
        messageLower: String,
        messageTokens: Set<String>
    ): Int {
        var score = 0
        val keywordTokens = mutableSetOf<String>()
        skill.keywords.forEach { rawKw ->
            val kwLower = normalizeSearchText(rawKw)
            if (kwLower.isBlank()) return@forEach
            if (kwLower.contains(' ') && messageLower.contains(kwLower)) {
                score += 6
            } else {
                val kwToks = tokenize(kwLower)
                keywordTokens.addAll(kwToks)
                if (kwToks.any { it in messageTokens }) {
                    score += 5
                } else if (kwLower.length >= 3 && messageLower.contains(kwLower)) {
                    score += 4
                }
            }
        }

        val nameLower = normalizeSearchText(skill.name.replace('-', ' ').replace('_', ' '))
        val nameTokens = tokenize(nameLower)
        score += nameTokens.count { it in messageTokens && it !in keywordTokens } * 3

        val descTokens = tokenize(skill.description)
        score += descTokens.count { it in messageTokens && it !in keywordTokens && it !in nameTokens } * 2

        return score
    }

    private data class KnowledgeSelection(
        val content: String = "",
        val titles: List<String> = emptyList(),
        val truncated: Boolean = false
    )

    private fun selectRelevantKnowledge(
        incomingMessage: String,
        knowledgeDocs: List<GitHubSourceDocument>
    ): KnowledgeSelection {
        if (incomingMessage.isBlank() || knowledgeDocs.isEmpty()) return KnowledgeSelection()
        val messageTokens = tokenize(incomingMessage)
        if (messageTokens.isEmpty()) return KnowledgeSelection()

        val scoredChunks = knowledgeDocs
            .flatMap { splitKnowledgeByHeadings(it) }
            .mapNotNull { chunk ->
                val titleTokens = tokenize(chunk.title)
                val bodyTokens = tokenize(chunk.text)
                val titleMatches = titleTokens.intersect(messageTokens).size
                val bodyMatches = bodyTokens.intersect(messageTokens).size
                val score = (titleMatches * 3) + bodyMatches
                if (score > 0) chunk to score else null
            }
            .sortedWith(
                compareByDescending<Pair<KnowledgeChunk, Int>> { it.second }
                    .thenBy { it.first.path.lowercase() }
                    .thenBy { it.first.title.lowercase() }
            )

        if (scoredChunks.isEmpty()) return KnowledgeSelection()

        val sb = StringBuilder()
        val chosenTitles = mutableListOf<String>()
        var truncated = false

        for ((chunk, _) in scoredChunks) {
            val separator = if (sb.isEmpty()) "" else "\n\n"
            val remaining = MAX_KNOWLEDGE_CHARS - sb.length - separator.length
            if (remaining <= 0) {
                truncated = true
                break
            }
            if (chunk.text.length <= remaining) {
                sb.append(separator).append(chunk.text)
                chosenTitles.add(chunk.title)
            } else {
                if (remaining >= MIN_PARTIAL_CHUNK_CHARS || sb.isEmpty()) {
                    sb.append(separator).append(chunk.text.take(remaining).trimEnd())
                    chosenTitles.add(chunk.title)
                }
                truncated = true
                break
            }
        }

        return KnowledgeSelection(
            content = sb.toString().trim(),
            titles = chosenTitles,
            truncated = truncated
        )
    }

    private fun normalizeNewlines(input: String): String =
        input.removePrefix("\uFEFF")
            .replace("\r\n", "\n")
            .replace('\r', '\n')

    private fun normalizeSearchText(input: String): String =
        input.lowercase()
            .replace(Regex("[^\\p{L}\\p{N}\\s-]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    fun tokenize(input: String): Set<String> {
        if (input.isBlank()) return emptySet()
        return input.lowercase()
            .split(Regex("[^\\p{L}\\p{N}]+"))
            .map { it.trim() }
            .filter { it.length >= 2 && it !in STOP_WORDS }
            .toSet()
    }
}
