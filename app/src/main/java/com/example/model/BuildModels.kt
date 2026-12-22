package com.example.model

import android.net.Uri
import java.io.File

enum class ProjectType {
    ANDROID_GRADLE,
    WEB_HTML,
    UNKNOWN
}

enum class StepStatus {
    PENDING,
    ACTIVE,
    DONE,
    ERROR
}

data class BuildStepState(
    val status: StepStatus = StepStatus.PENDING,
    val detail: String = ""
)

data class GitHubSettings(
    val token: String = "",
    val username: String = "",
    val repoName: String = ""
) {
    val isConfigured: Boolean
        get() = token.isNotBlank() && username.isNotBlank() && repoName.isNotBlank()

    val fullRepo: String
        get() = "$username/$repoName"

    fun sanitized(): GitHubSettings = GitHubSettings(
        token = stripInvisibleAndWhitespace(token),
        username = sanitizeRepoSegment(username),
        repoName = sanitizeRepoSegment(repoName)
    )

    fun hasInvalidTokenChars(): Boolean {
        val cleaned = stripInvisibleAndWhitespace(token)
        return cleaned.any { it.code < 0x21 || it.code > 0x7E }
    }

    companion object {
        private val INVISIBLE_CHARS_REGEX = Regex("[\\u200B-\\u200F\\u202A-\\u202E\\u2060-\\u206F\\uFEFF\\u00AD\\u0000-\\u001F\\u007F-\\u009F]")

        fun stripInvisibleAndWhitespace(raw: String): String =
            raw.replace(INVISIBLE_CHARS_REGEX, "").trim()

        fun sanitizeRepoSegment(raw: String): String =
            raw.replace(INVISIBLE_CHARS_REGEX, "").trim().trimEnd('.').trim()
    }
}

data class ProjectFile(
    val relativePath: String,
    val bytes: ByteArray,
    val isExecutable: Boolean = false
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ProjectFile) return false
        return relativePath == other.relativePath &&
            isExecutable == other.isExecutable &&
            bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int {
        var result = relativePath.hashCode()
        result = 31 * result + bytes.contentHashCode()
        result = 31 * result + isExecutable.hashCode()
        return result
    }
}

data class ZipInspection(
    val uri: Uri,
    val displayName: String,
    val totalSizeBytes: Long,
    val fileCount: Int,
    val projectType: ProjectType,
    val hasExistingWorkflow: Boolean,
    val rootPrefix: String,
    val suggestedAppName: String,
    val suggestedPackageName: String,
    val files: List<ProjectFile>
)

data class ApkResult(
    val fileName: String,
    val sizeBytes: Long,
    val displayPath: String,
    val installFile: File,
    val artifactName: String = "",
    val contentUri: Uri? = null
)

data class BuildUiState(
    val settings: GitHubSettings = GitHubSettings(),
    val selectedZip: ZipInspection? = null,
    val webAppName: String = "",
    val webPackageName: String = "",
    val isBuilding: Boolean = false,
    val overallProgress: Int = 0,
    val githubRunUrl: String? = null,
    val apkResult: ApkResult? = null,
    val apkResults: List<ApkResult> = emptyList(),
    val step1: BuildStepState = BuildStepState(),
    val step2: BuildStepState = BuildStepState(),
    val step3: BuildStepState = BuildStepState(),
    val step4: BuildStepState = BuildStepState(),
    val step5: BuildStepState = BuildStepState(),
    val logs: List<String> = emptyList()
)
