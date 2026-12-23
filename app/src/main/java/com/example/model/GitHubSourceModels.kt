package com.example.model

enum class GitHubSourceCategory(
    val folderName: String,
    val displayLabel: String
) {
    RULES("rules", "Rules"),
    SKILLS("skills", "Skills"),
    KNOWLEDGE("knowledge", "Knowledge");

    companion object {
        fun fromFolderName(name: String): GitHubSourceCategory? =
            entries.firstOrNull { it.folderName.equals(name, ignoreCase = true) }
    }
}

data class GitHubRepoRef(
    val owner: String,
    val repo: String
) {
    val canonicalUrl: String
        get() = "https://github.com/$owner/$repo"
}

data class GitHubSourceFileEntry(
    val path: String,
    val category: GitHubSourceCategory,
    val fileName: String,
    val byteSize: Int,
    val isNew: Boolean = false
)

data class GitHubSkippedFile(
    val path: String,
    val reason: String
)

data class GitHubSkillDoc(
    val path: String,
    val name: String,
    val description: String,
    val keywords: List<String>,
    val body: String
)

data class GitHubSourceDocument(
    val entry: GitHubSourceFileEntry,
    val content: String
)

data class GitHubSourceManifest(
    val repoUrl: String,
    val branch: String,
    val resolvedBranch: String,
    val syncedAtMs: Long,
    val files: List<GitHubSourceFileEntry>,
    val skippedFiles: List<GitHubSkippedFile> = emptyList(),
    val truncatedWarnings: List<String> = emptyList()
) {
    val rulesCount: Int
        get() = files.count { it.category == GitHubSourceCategory.RULES }

    val skillsCount: Int
        get() = files.count { it.category == GitHubSourceCategory.SKILLS }

    val knowledgeCount: Int
        get() = files.count { it.category == GitHubSourceCategory.KNOWLEDGE }

    fun filesFor(category: GitHubSourceCategory): List<GitHubSourceFileEntry> =
        files.filter { it.category == category }.sortedBy { it.path.lowercase() }
}

data class GitHubSelectedContext(
    val rulesContent: String = "",
    val rulesWasTruncated: Boolean = false,
    val skillsContent: String = "",
    val matchedSkillNames: List<String> = emptyList(),
    val skillsWasTruncated: Boolean = false,
    val knowledgeContent: String = "",
    val matchedKnowledgeTitles: List<String> = emptyList(),
    val knowledgeWasTruncated: Boolean = false
) {
    val hasAnyContent: Boolean
        get() = rulesContent.isNotBlank() || skillsContent.isNotBlank() || knowledgeContent.isNotBlank()
}

data class GitHubSyncUiState(
    val isSyncing: Boolean = false,
    val errorMessage: String? = null,
    val warningMessage: String? = null,
    val infoMessage: String? = null
)
