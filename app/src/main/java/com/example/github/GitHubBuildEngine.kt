package com.example.github

import android.util.Base64
import com.example.model.GitHubSettings
import com.example.model.ProjectFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class GitHubApiException(message: String, val httpCode: Int? = null) : IOException(message)

data class RepoInfo(
    val fullName: String,
    val defaultBranch: String,
    val isPrivate: Boolean
)

data class PushResult(
    val branchName: String,
    val commitSha: String
)

data class RunPollUpdate(
    val status: String,
    val conclusion: String?,
    val htmlUrl: String,
    val elapsedSeconds: Int,
    val currentStep: String?
)

data class CompletedRun(
    val runId: Long,
    val htmlUrl: String,
    val conclusion: String
)

data class GitHubArtifact(
    val id: Long,
    val name: String,
    val sizeInBytes: Long,
    val downloadUrl: String,
    val expired: Boolean
)

class GitHubBuildEngine {

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val apiClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(45, TimeUnit.SECONDS)
        .build()

    // Authenticated client for GitHub API artifact redirect lookup (never auto-follows redirects)
    private val redirectClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    // Separate clean client with NO Authorization header for Azure Blob Storage SAS downloads
    private val blobDownloadClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private fun validateAndSanitize(raw: GitHubSettings): GitHubSettings {
        val clean = raw.sanitized()
        if (clean.username.isBlank() || clean.repoName.isBlank() || clean.token.isBlank()) {
            throw GitHubApiException("يرجى إكمال بيانات GitHub (الرمز، المستخدم، المستودع) أولاً.")
        }
        if (raw.hasInvalidTokenChars() || clean.hasInvalidTokenChars()) {
            throw GitHubApiException(
                "رمز GitHub PAT يحتوي على أحرف غير صالحة أو غير ASCII. تأكد من لصق الرمز الإنجليزي فقط بدون فراغات أو رموز مخفية."
            )
        }
        return clean
    }

    suspend fun verifyRepository(settings: GitHubSettings): RepoInfo = withContext(Dispatchers.IO) {
        val clean = validateAndSanitize(settings)
        val url = "$API_BASE/repos/${clean.username}/${clean.repoName}"
        val (json, _) = getJsonWithCode(url, clean.token)
        RepoInfo(
            fullName = json.optString("full_name", clean.fullRepo),
            defaultBranch = json.optString("default_branch", "main").ifBlank { "main" },
            isPrivate = json.optBoolean("private", false)
        )
    }

    suspend fun pushProjectToReusableBranch(
        settings: GitHubSettings,
        files: List<ProjectFile>,
        onProgress: (uploaded: Int, total: Int) -> Unit,
        onLog: (String) -> Unit
    ): PushResult = withContext(Dispatchers.IO) {
        val clean = validateAndSanitize(settings)
        val repoInfo = verifyRepository(clean)
        val defaultBranch = repoInfo.defaultBranch
        val baseUrl = "$API_BASE/repos/${clean.username}/${clean.repoName}"

        val baseCommitSha = getOrBootstrapBaseCommit(baseUrl, defaultBranch, clean.token, onLog)

        // Upload blobs in parallel batches (7 concurrent workers)
        val total = files.size
        val uploadedCounter = AtomicInteger(0)
        val semaphore = Semaphore(PARALLEL_UPLOAD_WORKERS)

        val uploadedEntries = coroutineScope {
            files.map { file ->
                async(Dispatchers.IO) {
                    semaphore.withPermit {
                        // Always encode raw bytes as Base64 so binary assets, keystores, JARs,
                        // fonts, and images are never corrupted by UTF-8 conversion.
                        val blobPayload = JSONObject().apply {
                            put("content", Base64.encodeToString(file.bytes, Base64.NO_WRAP))
                            put("encoding", "base64")
                        }

                        val blobResponse = postJson("$baseUrl/git/blobs", blobPayload, clean.token)
                        val blobSha = blobResponse.getString("sha")

                        val done = uploadedCounter.incrementAndGet()
                        if (done == 1 || done == total || done % 4 == 0) {
                            onProgress(done, total)
                        }

                        JSONObject().apply {
                            put("path", file.relativePath)
                            put("mode", if (file.isExecutable) "100755" else "100644")
                            put("type", "blob")
                            put("sha", blobSha)
                        }
                    }
                }
            }.awaitAll()
        }

        val treeEntries = JSONArray()
        for (entry in uploadedEntries) {
            treeEntries.put(entry)
        }

        // Create ONE clean tree WITHOUT base_tree so old project files are completely replaced
        val treeResponse = postJson(
            "$baseUrl/git/trees",
            JSONObject().put("tree", treeEntries),
            clean.token
        )
        val newTreeSha = treeResponse.getString("sha")

        // Create ONE commit referencing baseCommitSha
        val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        val commitPayload = JSONObject().apply {
            put("message", "Zip2APK build ($timestamp)")
            put("tree", newTreeSha)
            put("parents", JSONArray().put(baseCommitSha))
        }
        val commitResponse = postJson("$baseUrl/git/commits", commitPayload, clean.token)
        val newCommitSha = commitResponse.getString("sha")

        // Reuse ONE branch (zip2apk/build) so GitHub Actions preserves Gradle dependency cache
        val branchExists = try {
            getJsonWithCode("$baseUrl/git/ref/heads/$REUSABLE_BRANCH", clean.token)
            true
        } catch (e: GitHubApiException) {
            if (e.httpCode == 404) false else throw e
        }

        if (branchExists) {
            val updatePayload = JSONObject().apply {
                put("sha", newCommitSha)
                put("force", true)
            }
            patchJson("$baseUrl/git/refs/heads/$REUSABLE_BRANCH", updatePayload, clean.token)
            onLog("Force-updated branch: $REUSABLE_BRANCH (${newCommitSha.take(7)})")
        } else {
            val createPayload = JSONObject().apply {
                put("ref", "refs/heads/$REUSABLE_BRANCH")
                put("sha", newCommitSha)
            }
            postJson("$baseUrl/git/refs", createPayload, clean.token)
            onLog("Created reusable branch: $REUSABLE_BRANCH (${newCommitSha.take(7)})")
        }

        PushResult(branchName = REUSABLE_BRANCH, commitSha = newCommitSha)
    }

    suspend fun pollWorkflowRun(
        settings: GitHubSettings,
        branchName: String,
        commitSha: String,
        onUpdate: (RunPollUpdate) -> Unit,
        onLog: (String) -> Unit
    ): CompletedRun = withContext(Dispatchers.IO) {
        val clean = validateAndSanitize(settings)
        val baseUrl = "$API_BASE/repos/${clean.username}/${clean.repoName}"
        val startTime = System.currentTimeMillis()
        var loggedRunId = false
        var lastStepName: String? = null
        var lastHttpCode = 200
        var lastRunsCount = 0

        while (true) {
            val elapsedSec = ((System.currentTimeMillis() - startTime) / 1000L).toInt()
            if (System.currentTimeMillis() - startTime > MAX_BUILD_WAIT_MS) {
                throw GitHubApiException("انتهت مهلة انتظار البناء السحابي (15 دقيقة).")
            }

            val runsUrl = "$baseUrl/actions/runs?branch=$branchName&per_page=10"
            val (runsJson, httpCode) = getJsonWithCode(runsUrl, clean.token)
            lastHttpCode = httpCode
            val runsArray = runsJson.optJSONArray("workflow_runs") ?: JSONArray()
            lastRunsCount = runsArray.length()

            var matchedRun: JSONObject? = null
            for (i in 0 until runsArray.length()) {
                val run = runsArray.getJSONObject(i)
                if (run.optString("head_sha") == commitSha) {
                    matchedRun = run
                    break
                }
            }

            if (matchedRun == null) {
                if (elapsedSec > WORKFLOW_START_TIMEOUT_SEC) {
                    val diagnostic = buildString {
                        append("لم يُرصد تشغيل GitHub Actions خلال $WORKFLOW_START_TIMEOUT_SEC ثانية ")
                        append("(HTTP $lastHttpCode, runs=$lastRunsCount, branch=$branchName).\n")
                        append("الأسباب المحتملة:\n")
                        append("• فلتر الفروع (on.push.branches) في ملف Workflow لا يشمل zip2apk/build أو zip2apk/**.\n")
                        append("• خطأ في تنسيق/إزاحة YAML داخل .github/workflows/*.yml.\n")
                        append("• خدمة GitHub Actions معطّلة في إعدادات المستودع.\n")
                        append("• نقص صلاحية actions أو workflow في رمز PAT.")
                    }
                    throw GitHubApiException(diagnostic, lastHttpCode)
                }
                onUpdate(
                    RunPollUpdate(
                        status = "queued",
                        conclusion = null,
                        htmlUrl = "https://github.com/${clean.fullRepo}/actions",
                        elapsedSeconds = elapsedSec,
                        currentStep = "انتظار بدء GitHub Actions…"
                    )
                )
            } else {
                val runId = matchedRun.getLong("id")
                val status = matchedRun.optString("status", "queued")
                val conclusion = if (matchedRun.isNull("conclusion")) null else matchedRun.optString("conclusion")
                val htmlUrl = matchedRun.optString("html_url", "https://github.com/${clean.fullRepo}/actions")

                if (!loggedRunId) {
                    onLog("GitHub Actions run #$runId started")
                    loggedRunId = true
                }

                val currentStep = try {
                    fetchActiveJobStep(baseUrl, runId, clean.token)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }

                if (currentStep != null && currentStep != lastStepName) {
                    onLog("Step: $currentStep")
                    lastStepName = currentStep
                }

                onUpdate(
                    RunPollUpdate(
                        status = status,
                        conclusion = conclusion,
                        htmlUrl = htmlUrl,
                        elapsedSeconds = elapsedSec,
                        currentStep = currentStep
                    )
                )

                if (status == "completed") {
                    return@withContext CompletedRun(
                        runId = runId,
                        htmlUrl = htmlUrl,
                        conclusion = conclusion ?: "failure"
                    )
                }
            }

            delay(POLL_INTERVAL_MS)
        }
        @Suppress("UNREACHABLE_CODE")
        error("Unreachable")
    }

    suspend fun fetchFailureLogs(
        settings: GitHubSettings,
        runId: Long
    ): String = withContext(Dispatchers.IO) {
        val clean = validateAndSanitize(settings)
        val baseUrl = "$API_BASE/repos/${clean.username}/${clean.repoName}"
        val (jobsJson, _) = getJsonWithCode("$baseUrl/actions/runs/$runId/jobs", clean.token)
        val jobs = jobsJson.optJSONArray("jobs") ?: return@withContext "لم تتوفر سجلات مفصلة."

        val summary = StringBuilder()
        var failedJobId: Long? = null

        for (i in 0 until jobs.length()) {
            val job = jobs.getJSONObject(i)
            val jobConclusion = job.optString("conclusion")
            if (jobConclusion == "failure" || jobConclusion == "timed_out" || jobConclusion == "cancelled") {
                failedJobId = job.optLong("id")
                summary.append("Job: ").append(job.optString("name")).append(" (").append(jobConclusion).append(")\n")
                val steps = job.optJSONArray("steps") ?: JSONArray()
                for (j in 0 until steps.length()) {
                    val step = steps.getJSONObject(j)
                    if (step.optString("conclusion") == "failure") {
                        summary.append("Failed step: ").append(step.optString("name")).append("\n")
                    }
                }
                break
            }
        }

        if (failedJobId != null) {
            try {
                val rawLog = downloadTextWithRedirect("$baseUrl/actions/jobs/$failedJobId/logs", clean.token)
                val extracted = extractReadableErrorLines(rawLog)
                if (extracted.isNotBlank()) {
                    summary.append("--- Error Extract ---\n").append(extracted)
                }
            } catch (_: Exception) {
                summary.append("(تعذر تحميل السجل الخام من GitHub، يمكنك فتح الرابط في المتصفح.)")
            }
        }

        summary.toString().ifBlank { "فشل البناء السحابي. افتح رابط GitHub Actions لعرض التفاصيل الكاملة." }
    }

    suspend fun listArtifacts(
        settings: GitHubSettings,
        runId: Long
    ): List<GitHubArtifact> = withContext(Dispatchers.IO) {
        val clean = validateAndSanitize(settings)
        val baseUrl = "$API_BASE/repos/${clean.username}/${clean.repoName}"
        val (artifactsJson, _) = getJsonWithCode("$baseUrl/actions/runs/$runId/artifacts?per_page=100", clean.token)
        val artifactsArray = artifactsJson.optJSONArray("artifacts") ?: JSONArray()

        val result = mutableListOf<GitHubArtifact>()
        for (i in 0 until artifactsArray.length()) {
            val item = artifactsArray.getJSONObject(i)
            val expired = item.optBoolean("expired", false)
            if (expired) continue
            val downloadUrl = item.optString("archive_download_url")
            if (downloadUrl.isBlank()) continue
            result.add(
                GitHubArtifact(
                    id = item.optLong("id"),
                    name = item.optString("name", "artifact-${i + 1}"),
                    sizeInBytes = item.optLong("size_in_bytes", 0L),
                    downloadUrl = downloadUrl,
                    expired = false
                )
            )
        }

        result.sortedByDescending { artifact ->
            val lower = artifact.name.lowercase(Locale.ROOT)
            when {
                lower.contains("apk") && lower.contains("debug") -> 3
                lower.contains("apk") -> 2
                lower.contains("debug") -> 1
                else -> 0
            }
        }
    }

    suspend fun downloadArtifact(
        settings: GitHubSettings,
        artifact: GitHubArtifact,
        outputZipFile: File,
        onLog: (String) -> Unit
    ): File = withContext(Dispatchers.IO) {
        val clean = validateAndSanitize(settings)
        val artifactApiUrl = "$API_BASE/repos/${clean.username}/${clean.repoName}/actions/artifacts/${artifact.id}/zip"
        val targetUrl = if (artifact.id > 0L) artifactApiUrl else artifact.downloadUrl
        onLog("Downloading artifact '${artifact.name}' (id=${artifact.id})…")

        val initialRequest = Request.Builder()
            .url(targetUrl)
            .header("Authorization", "Bearer ${clean.token}")
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", API_VERSION)
            .header("User-Agent", USER_AGENT)
            .get()
            .build()

        outputZipFile.parentFile?.mkdirs()
        if (outputZipFile.exists()) outputZipFile.delete()

        redirectClient.newCall(initialRequest).execute().use { response ->
            val code = response.code
            if (code == 302 || code == 301 || code == 307 || code == 303 || code == 308) {
                val redirectUrl = response.header("Location")
                if (redirectUrl.isNullOrBlank()) {
                    throw GitHubApiException("إعادة التوجيه من GitHub ($code) لا تحتوي على رابط Location.", code)
                }
                onLog("Following clean redirect ($code) without Authorization header…")
                val redirectedRequest = Request.Builder()
                    .url(redirectUrl)
                    .header("User-Agent", USER_AGENT)
                    .get()
                    .build()
                blobDownloadClient.newCall(redirectedRequest).execute().use { blobResp ->
                    if (blobResp.code != 200) {
                        val snippet = safeErrorSnippet(blobResp)
                        onLog("Artifact download failed: HTTP ${blobResp.code} $snippet")
                        throw GitHubApiException(
                            "فشل تحميل الحزمة '${artifact.name}' (HTTP ${blobResp.code}). $snippet".trim(),
                            blobResp.code
                        )
                    }
                    streamToFileBuffered(blobResp, outputZipFile)
                }
            } else if (code == 200) {
                streamToFileBuffered(response, outputZipFile)
            } else {
                val snippet = safeErrorSnippet(response)
                onLog("GitHub artifact API failed: HTTP $code $snippet")
                throw GitHubApiException(
                    "تعذر تحميل Artifact '${artifact.name}' (HTTP $code). $snippet".trim(),
                    code
                )
            }
        }

        val size = outputZipFile.length()
        if (!outputZipFile.exists() || size <= MIN_ARTIFACT_ZIP_BYTES) {
            val snippet = runCatching {
                outputZipFile.takeIf { it.exists() }?.readBytes()?.take(200)?.toByteArray()
                    ?.toString(Charsets.UTF_8)?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
            }.getOrDefault("")
            outputZipFile.delete()
            onLog("Downloaded artifact '${artifact.name}' is too small ($size B). Snippet: $snippet")
            throw GitHubApiException(
                "حزمة Artifact المحمّلة '${artifact.name}' فارغة أو تالفة ($size B)."
            )
        }

        if (!hasZipMagicBytes(outputZipFile)) {
            val snippet = runCatching {
                outputZipFile.readBytes().take(200).toByteArray()
                    .toString(Charsets.UTF_8).replace(Regex("\\s+"), " ").trim()
            }.getOrDefault("")
            outputZipFile.delete()
            onLog("Downloaded artifact '${artifact.name}' missing PK header ($size B). Snippet: $snippet")
            throw GitHubApiException(
                "الملف المحمّل للحزمة '${artifact.name}' ليس أرشيف ZIP صالحاً (توقيع PK مفقود)."
            )
        }

        onLog("Verified artifact ZIP '${artifact.name}': $size bytes (PK OK)")
        outputZipFile
    }

    private fun hasZipMagicBytes(file: File): Boolean {
        if (!file.exists() || file.length() < 2L) return false
        return try {
            file.inputStream().use { input ->
                val header = ByteArray(2)
                input.read(header) == 2 &&
                    header[0] == 0x50.toByte() &&
                    header[1] == 0x4B.toByte()
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun safeErrorSnippet(response: okhttp3.Response): String {
        return try {
            response.body?.string()?.replace(Regex("\\s+"), " ")?.trim()?.take(220).orEmpty()
        } catch (_: Exception) {
            ""
        }
    }

    private fun getOrBootstrapBaseCommit(
        baseUrl: String,
        defaultBranch: String,
        token: String,
        onLog: (String) -> Unit
    ): String {
        return try {
            val (refJson, _) = getJsonWithCode("$baseUrl/git/ref/heads/$defaultBranch", token)
            refJson.getJSONObject("object").getString("sha")
        } catch (_: GitHubApiException) {
            onLog("Initializing empty repository with README.md…")
            val readmeContent = Base64.encodeToString(
                "# Zip2APK Builds\nAuto-generated build repository.\n".toByteArray(Charsets.UTF_8),
                Base64.NO_WRAP
            )
            val payload = JSONObject().apply {
                put("message", "Initialize repository for Zip2APK Builder")
                put("content", readmeContent)
            }
            val resp = putJson("$baseUrl/contents/README.md", payload, token)
            resp.getJSONObject("commit").getString("sha")
        }
    }

    private fun fetchActiveJobStep(baseUrl: String, runId: Long, token: String): String? {
        val (jobsJson, _) = getJsonWithCode("$baseUrl/actions/runs/$runId/jobs", token)
        val jobs = jobsJson.optJSONArray("jobs") ?: return null
        if (jobs.length() == 0) return null
        val job = jobs.getJSONObject(0)
        val steps = job.optJSONArray("steps") ?: return null
        for (i in 0 until steps.length()) {
            val step = steps.getJSONObject(i)
            if (step.optString("status") == "in_progress") {
                return step.optString("name")
            }
        }
        return null
    }

    private fun extractReadableErrorLines(rawLog: String): String {
        val cleaned = rawLog.lines().map { stripTimestampPrefix(it) }
        val captured = mutableListOf<String>()
        val seenIndices = mutableSetOf<Int>()

        // First capture every `* What went wrong:` block plus up to 20 following lines
        // (includes all `> ...` root causes and `Caused by:` lines).
        var i = 0
        while (i < cleaned.size) {
            val line = cleaned[i]
            val lower = line.lowercase(Locale.ROOT)
            if (lower.contains("* what went wrong:")) {
                val end = minOf(cleaned.size, i + 21)
                for (j in i until end) {
                    val blockLine = cleaned[j]
                    if (j > i && blockLine.trimStart().startsWith("* Try:")) break
                    if (seenIndices.add(j) && blockLine.isNotBlank()) {
                        captured.add(blockLine)
                    }
                }
                i = end
                continue
            }
            i++
        }

        // Also include key error / exception / Caused by lines not already captured
        cleaned.forEachIndexed { index, line ->
            if (index in seenIndices || line.isBlank()) return@forEachIndexed
            val lower = line.lowercase(Locale.ROOT)
            val matches = lower.contains("failure:") ||
                lower.contains("execution failed") ||
                lower.contains("caused by:") ||
                lower.contains("error:") ||
                lower.contains("exception") ||
                lower.contains("compilation error") ||
                lower.contains("could not find") ||
                line.contains(" e: ") ||
                line.contains("e: file:")
            if (matches) {
                captured.add(line)
                seenIndices.add(index)
            }
        }

        val chosen = if (captured.isNotEmpty()) {
            captured.takeLast(45)
        } else {
            cleaned.filter { it.isNotBlank() }.takeLast(25)
        }
        return chosen.joinToString("\n").take(5000)
    }

    private fun stripTimestampPrefix(line: String): String {
        return if (line.length > 29 && line[4] == '-' && line[10] == 'T' && line[27] == 'Z') {
            line.substring(29)
        } else {
            line
        }
    }

    private fun streamToFileBuffered(response: okhttp3.Response, target: File) {
        val body = response.body ?: throw GitHubApiException("محتوى التحميل فارغ.")
        body.byteStream().use { input ->
            BufferedOutputStream(FileOutputStream(target), DOWNLOAD_BUFFER_BYTES).use { output ->
                val buffer = ByteArray(DOWNLOAD_BUFFER_BYTES)
                while (true) {
                    val read = input.read(buffer)
                    if (read == -1) break
                    output.write(buffer, 0, read)
                }
                output.flush()
            }
        }
    }

    private fun downloadTextWithRedirect(url: String, token: String): String {
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", API_VERSION)
            .header("User-Agent", USER_AGENT)
            .get()
            .build()

        redirectClient.newCall(req).execute().use { resp ->
            if (resp.code in 300..399) {
                val loc = resp.header("Location") ?: return ""
                val redirectReq = Request.Builder()
                    .url(loc)
                    .header("User-Agent", USER_AGENT)
                    .get()
                    .build()
                blobDownloadClient.newCall(redirectReq).execute().use { logResp ->
                    return if (logResp.isSuccessful) logResp.body?.string().orEmpty() else ""
                }
            }
            return if (resp.isSuccessful) resp.body?.string().orEmpty() else ""
        }
    }

    private fun getJsonWithCode(url: String, token: String): Pair<JSONObject, Int> {
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", API_VERSION)
            .header("User-Agent", USER_AGENT)
            .get()
            .build()
        return executeJsonWithCode(req)
    }

    private fun postJson(url: String, body: JSONObject, token: String): JSONObject {
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", API_VERSION)
            .header("User-Agent", USER_AGENT)
            .post(body.toString().toRequestBody(jsonMediaType))
            .build()
        return executeJsonWithCode(req).first
    }

    private fun patchJson(url: String, body: JSONObject, token: String): JSONObject {
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", API_VERSION)
            .header("User-Agent", USER_AGENT)
            .patch(body.toString().toRequestBody(jsonMediaType))
            .build()
        return executeJsonWithCode(req).first
    }

    private fun putJson(url: String, body: JSONObject, token: String): JSONObject {
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", API_VERSION)
            .header("User-Agent", USER_AGENT)
            .put(body.toString().toRequestBody(jsonMediaType))
            .build()
        return executeJsonWithCode(req).first
    }

    private fun executeJsonWithCode(request: Request): Pair<JSONObject, Int> {
        apiClient.newCall(request).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                val msg = parseErrorMessage(response.code, raw)
                throw GitHubApiException(msg, response.code)
            }
            val json = if (raw.isBlank()) JSONObject() else JSONObject(raw)
            return json to response.code
        }
    }

    private fun parseErrorMessage(code: Int, raw: String): String {
        val apiMsg = try {
            JSONObject(raw).optString("message").takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
        return when (code) {
            401 -> "رمز GitHub PAT غير صالح أو منتهي الصلاحية (401)."
            403 -> "صلاحيات الرمز غير كافية أو تم تجاوز حد الطلبات (403): ${apiMsg ?: ""}".trim()
            404 -> "المستودع أو المسار غير موجود (404). تحقق من اسم المستخدم والمستودع."
            409 -> "تعارض في المستودع (409): ${apiMsg ?: "المستودع قد يكون فارغاً"}."
            422 -> "بيانات الطلب مرفوضة من GitHub (422): ${apiMsg ?: ""}".trim()
            else -> "خطأ GitHub ($code): ${apiMsg ?: "غير معروف"}"
        }
    }

    companion object {
        private const val API_BASE = "https://api.github.com"
        private const val API_VERSION = "2022-11-28"
        private const val USER_AGENT = "Zip2APK-Builder-Android/1.0"
        private const val POLL_INTERVAL_MS = 5000L
        private const val WORKFLOW_START_TIMEOUT_SEC = 180
        private const val MAX_BUILD_WAIT_MS = 15L * 60 * 1000
        private const val PARALLEL_UPLOAD_WORKERS = 7
        private const val REUSABLE_BRANCH = "zip2apk/build"
        private const val DOWNLOAD_BUFFER_BYTES = 64 * 1024
        private const val MIN_ARTIFACT_ZIP_BYTES = 1024L
    }
}
