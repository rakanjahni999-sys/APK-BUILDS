package com.example.zip

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.example.model.ProjectFile
import com.example.model.ProjectType
import com.example.model.ZipInspection
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

object ZipProcessor {

    private const val MAX_FILES = 1500
    private const val MAX_SINGLE_FILE_BYTES = 20L * 1024 * 1024 // 20 MB
    private const val MAX_TOTAL_BYTES = 80L * 1024 * 1024 // 80 MB
    private const val MAX_ARCHIVE_BYTES = 100L * 1024 * 1024 // 100 MB
    private const val ZIP_CACHE_DIR = "zip_inbox"

    private val IGNORED_SEGMENTS = setOf(
        "__MACOSX",
        ".git",
        ".gradle",
        ".idea",
        "build",
        "node_modules"
    )

    private val IGNORED_FILE_NAMES = setOf(
        ".DS_Store",
        "Thumbs.db",
        "local.properties"
    )

    fun inspectAndExtract(context: Context, uri: Uri): ZipInspection {
        val displayName = resolveDisplayName(context, uri)
        val cachedZipFile = copyUriToCache(context, uri, displayName)

        try {
            val isZipByName = displayName.lowercase(Locale.ROOT).endsWith(".zip")
            val isZipByMagic = hasPkMagicBytes(cachedZipFile)
            if (!isZipByName && !isZipByMagic) {
                throw IllegalStateException("الملف المحدد ليس ملف ZIP صالحاً (يجب أن ينتهي بـ .zip أو يبدأ بتوقيع PK)")
            }

            val rawEntries = mutableListOf<ProjectFile>()
            var totalBytes = 0L

            cachedZipFile.inputStream().use { stream ->
                ZipInputStream(stream).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        if (!entry.isDirectory) {
                            val safePath = sanitizeZipPath(entry.name)
                            if (safePath != null && !shouldIgnore(safePath)) {
                                if (rawEntries.size >= MAX_FILES) {
                                    throw IllegalStateException("تجاوز الأرشيف الحد الأقصى للملفات ($MAX_FILES ملف)")
                                }
                                val bytes = readEntryBounded(zis, MAX_SINGLE_FILE_BYTES)
                                totalBytes += bytes.size.toLong()
                                if (totalBytes > MAX_TOTAL_BYTES) {
                                    throw IllegalStateException("حجم المحتوى بعد فك الضغط يتجاوز الحد المسموح (80 MB)")
                                }
                                val isExec = safePath.endsWith("/gradlew") || safePath == "gradlew"
                                rawEntries.add(ProjectFile(safePath, bytes, isExecutable = isExec))
                            }
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }
            }

            if (rawEntries.isEmpty()) {
                throw IllegalStateException("ملف ZIP فارغ أو لا يحتوي على ملفات صالحة")
            }

            val rootPrefix = detectCommonRootPrefix(rawEntries.map { it.relativePath })
            val normalizedFiles = if (rootPrefix.isNotEmpty()) {
                rawEntries.mapNotNull { file ->
                    val stripped = file.relativePath.removePrefix(rootPrefix)
                    if (stripped.isEmpty()) null else file.copy(relativePath = stripped)
                }
            } else {
                rawEntries
            }

            val filePathsLower = normalizedFiles.map { it.relativePath.lowercase(Locale.ROOT) }.toSet()

            val isAndroidProject = filePathsLower.any { path ->
                path == "settings.gradle" ||
                    path == "settings.gradle.kts" ||
                    path == "build.gradle" ||
                    path == "build.gradle.kts"
            }

            val isWebProject = !isAndroidProject && filePathsLower.contains("index.html")

            val projectType = when {
                isAndroidProject -> ProjectType.ANDROID_GRADLE
                isWebProject -> ProjectType.WEB_HTML
                else -> ProjectType.UNKNOWN
            }

            val hasWorkflow = filePathsLower.any { path ->
                path.startsWith(".github/workflows/") &&
                    (path.endsWith(".yml") || path.endsWith(".yaml"))
            }

            val baseName = displayName.substringBeforeLast('.').ifBlank { "MyApp" }
            val suggestedSegment = WebProjectTemplate.sanitizePackageSegment(baseName)
            val suggestedAppName = baseName.replace('_', ' ').replace('-', ' ').trim().ifBlank { "WebApp" }
            val suggestedPkg = "com.zip2apk.$suggestedSegment"

            return ZipInspection(
                uri = uri,
                displayName = displayName,
                totalSizeBytes = totalBytes,
                fileCount = normalizedFiles.size,
                projectType = projectType,
                hasExistingWorkflow = hasWorkflow,
                rootPrefix = rootPrefix,
                suggestedAppName = suggestedAppName,
                suggestedPackageName = suggestedPkg,
                files = normalizedFiles
            )
        } finally {
            cachedZipFile.delete()
        }
    }

    private fun copyUriToCache(context: Context, uri: Uri, displayName: String): File {
        val inboxDir = File(context.cacheDir, ZIP_CACHE_DIR).apply {
            if (!exists()) mkdirs()
        }
        // Keep cache bounded by clearing previous temporary archive copies
        inboxDir.listFiles()?.forEach { it.delete() }

        val safeName = displayName
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .replace(Regex("[^a-zA-Z0-9._-]"), "_")
            .ifBlank { "selected.zip" }
        val targetFile = File(inboxDir, "${System.currentTimeMillis()}_$safeName")

        val baseCanonical = inboxDir.canonicalPath + File.separator
        if (!targetFile.canonicalPath.startsWith(baseCanonical)) {
            throw SecurityException("مسار ملف مؤقت غير آمن")
        }

        val inputStream = try {
            if (uri.scheme.equals("file", ignoreCase = true)) {
                val path = uri.path
                    ?: throw IllegalStateException("مسار ملف ZIP غير صالح")
                val localFile = File(path)
                if (!localFile.exists() || !localFile.isFile) {
                    throw IllegalStateException("ملف ZIP غير موجود على الجهاز")
                }
                localFile.inputStream()
            } else {
                context.contentResolver.openInputStream(uri)
            }
        } catch (e: SecurityException) {
            throw IllegalStateException("لا توجد صلاحية لقراءة الملف المحدد", e)
        } ?: throw IllegalStateException("تعذر فتح ملف ZIP المحدد")

        inputStream.use { input ->
            FileOutputStream(targetFile).use { output ->
                val buffer = ByteArray(16 * 1024)
                var copied = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read == -1) break
                    copied += read
                    if (copied > MAX_ARCHIVE_BYTES) {
                        targetFile.delete()
                        throw IllegalStateException("حجم ملف ZIP يتجاوز الحد الأقصى المسموح (100 MB)")
                    }
                    output.write(buffer, 0, read)
                }
            }
        }

        if (!targetFile.exists() || targetFile.length() == 0L) {
            targetFile.delete()
            throw IllegalStateException("الملف المحدد فارغ")
        }

        return targetFile
    }

    private fun hasPkMagicBytes(file: File): Boolean {
        if (!file.exists() || file.length() < 2L) return false
        return try {
            file.inputStream().use { input ->
                val header = ByteArray(2)
                val read = input.read(header)
                read == 2 && header[0] == 0x50.toByte() && header[1] == 0x4B.toByte()
            }
        } catch (_: Exception) {
            false
        }
    }

    fun prepareFilesForUpload(
        inspection: ZipInspection,
        webAppName: String,
        webPackageName: String,
        onLog: (String) -> Unit = {}
    ): Pair<List<ProjectFile>, Boolean> {
        return when (inspection.projectType) {
            ProjectType.ANDROID_GRADLE -> {
                val missingKeystores = WorkflowPatcher.findMissingDebugKeystores(inspection.files)
                if (missingKeystores.isNotEmpty()) {
                    onLog("Detected missing debug keystore(s): ${missingKeystores.joinToString(", ")}")
                }
                val list = mutableListOf<ProjectFile>()
                var patchedAny = false
                for (file in inspection.files) {
                    if (WorkflowPatcher.isWorkflowFile(file.relativePath)) {
                        val patched = WorkflowPatcher.patchWorkflow(file, missingKeystores)
                        list.add(patched.file)
                        if (patched.wasPatched) {
                            patchedAny = true
                            onLog("Patched ${file.relativePath}: ${patched.summary}")
                        } else {
                            onLog("Workflow kept ${file.relativePath}: ${patched.summary}")
                        }
                    } else {
                        list.add(file)
                    }
                }
                val injectedWorkflow = if (!inspection.hasExistingWorkflow) {
                    val defaultFile = ProjectFile(
                        relativePath = WebProjectTemplate.WORKFLOW_PATH,
                        bytes = WebProjectTemplate.defaultWorkflowYaml
                            .toByteArray(StandardCharsets.UTF_8),
                        isExecutable = false
                    )
                    val guardedDefault = if (missingKeystores.isNotEmpty()) {
                        WorkflowPatcher.appendMissingKeystoreCopies(defaultFile, missingKeystores)
                    } else {
                        defaultFile
                    }
                    list.add(guardedDefault)
                    onLog("Injected default workflow: ${WebProjectTemplate.WORKFLOW_PATH}")
                    true
                } else {
                    patchedAny
                }
                list to injectedWorkflow
            }

            ProjectType.WEB_HTML -> {
                val wrapped = WebProjectTemplate.wrapWebFiles(
                    webFiles = inspection.files,
                    appName = webAppName,
                    packageName = webPackageName
                )
                wrapped to true
            }

            ProjectType.UNKNOWN -> {
                throw IllegalStateException(
                    "لم يتم العثور على مشروع Android (settings.gradle / build.gradle) أو صفحة index.html داخل ملف ZIP"
                )
            }
        }
    }

    fun extractFirstApkFromZip(artifactZip: File, targetDir: File): File {
        return extractAllApksFromZip(artifactZip, targetDir).first()
    }

    fun extractAllApksFromZip(
        artifactZip: File,
        targetDir: File,
        onLog: (String) -> Unit = {}
    ): List<File> {
        if (!targetDir.exists()) {
            targetDir.mkdirs()
        }
        val baseCanonical = targetDir.canonicalPath + File.separator
        val extracted = mutableListOf<File>()
        val usedNames = mutableSetOf<String>()
        val allEntryNames = mutableListOf<String>()

        ZipFile(artifactZip).use { zipFile ->
            val entries = zipFile.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (entry.isDirectory) continue
                allEntryNames.add("${entry.name} (${entry.size} B)")

                val safePath = sanitizeZipPath(entry.name) ?: continue
                if (!safePath.lowercase(Locale.ROOT).endsWith(".apk")) continue

                val rawFileName = safePath.substringAfterLast('/')
                    .replace(Regex("[^a-zA-Z0-9._-]"), "_")
                    .ifBlank { "app.apk" }
                val uniqueName = makeUniqueFileName(rawFileName, usedNames)
                usedNames.add(uniqueName.lowercase(Locale.ROOT))

                val outputFile = File(targetDir, uniqueName)
                if (!outputFile.canonicalPath.startsWith(baseCanonical)) {
                    throw SecurityException("مسار ملف غير آمن داخل الحزمة: $uniqueName")
                }

                zipFile.getInputStream(entry).use { input ->
                    BufferedOutputStream(FileOutputStream(outputFile), 64 * 1024).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var written = 0L
                        while (true) {
                            val count = input.read(buffer)
                            if (count == -1) break
                            written += count
                            if (written > 200L * 1024 * 1024) {
                                outputFile.delete()
                                throw IllegalStateException("حجم ملف APK يتجاوز الحد المسموح (200 MB)")
                            }
                            output.write(buffer, 0, count)
                        }
                        output.flush()
                    }
                }

                val apkSize = outputFile.length()
                if (!outputFile.exists() || apkSize <= MIN_VALID_APK_BYTES) {
                    onLog("Invalid APK entry '${entry.name}': size=${apkSize} B (minimum > $MIN_VALID_APK_BYTES B)")
                    outputFile.delete()
                    continue
                }

                if (!isValidApkArchive(outputFile)) {
                    onLog("Invalid APK entry '${entry.name}': missing AndroidManifest.xml or corrupted archive")
                    outputFile.delete()
                    continue
                }

                onLog("Validated APK '$uniqueName': $apkSize bytes (AndroidManifest.xml OK)")
                extracted.add(outputFile)
            }
        }

        if (extracted.isEmpty()) {
            val listing = if (allEntryNames.isEmpty()) {
                "(الأرشيف فارغ)"
            } else {
                allEntryNames.take(20).joinToString(", ")
            }
            onLog("No valid APK found inside ${artifactZip.name}. Entries: $listing")
            throw IllegalStateException(
                "لم يتم العثور على ملف APK صالح (>10 KB مع AndroidManifest.xml). محتوى الحزمة: $listing"
            )
        }
        return extracted
    }

    fun isValidApkArchive(apkFile: File): Boolean {
        if (!apkFile.exists() || apkFile.length() <= MIN_VALID_APK_BYTES) return false
        return try {
            ZipFile(apkFile).use { apkZip ->
                apkZip.getEntry("AndroidManifest.xml") != null
            }
        } catch (_: Exception) {
            false
        }
    }

    private const val MIN_VALID_APK_BYTES = 10_000L

    private fun makeUniqueFileName(fileName: String, usedLowerNames: Set<String>): String {
        if (fileName.lowercase(Locale.ROOT) !in usedLowerNames) return fileName
        val base = fileName.substringBeforeLast('.')
        val ext = fileName.substringAfterLast('.', "apk")
        var counter = 2
        while (true) {
            val candidate = "${base}_$counter.$ext"
            if (candidate.lowercase(Locale.ROOT) !in usedLowerNames) return candidate
            counter++
        }
    }

    fun sanitizeZipPath(rawName: String): String? {
        val normalized = rawName.replace('\\', '/').trim()
        if (normalized.isEmpty()) return null
        if (normalized.startsWith("/") || normalized.contains(':')) return null
        val segments = normalized.split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty()) return null
        if (segments.any { it == ".." || it == "." }) return null
        return segments.joinToString("/")
    }

    private fun shouldIgnore(path: String): Boolean {
        val segments = path.split('/')
        if (segments.any { it in IGNORED_SEGMENTS }) return true
        val fileName = segments.last()
        if (fileName in IGNORED_FILE_NAMES) return true
        val lower = fileName.lowercase(Locale.ROOT)
        if (lower.endsWith(".apk") || lower.endsWith(".aab")) {
            return true
        }
        return false
    }

    private fun detectCommonRootPrefix(paths: List<String>): String {
        if (paths.isEmpty()) return ""
        val firstSegments = paths.mapNotNull { path ->
            val idx = path.indexOf('/')
            if (idx > 0) path.substring(0, idx + 1) else null
        }
        if (firstSegments.size != paths.size) return ""
        val candidate = firstSegments.first()
        return if (firstSegments.all { it == candidate }) candidate else ""
    }

    private fun readEntryBounded(input: InputStream, maxBytes: Long): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read == -1) break
            total += read
            if (total > maxBytes) {
                throw IllegalStateException("أحد الملفات داخل الأرشيف يتجاوز الحد الأقصى (${maxBytes / (1024 * 1024)} MB)")
            }
            output.write(buffer, 0, read)
        }
        return output.toByteArray()
    }

    private fun resolveDisplayName(context: Context, uri: Uri): String {
        if (uri.scheme.equals("file", ignoreCase = true)) {
            val fileName = uri.path?.substringAfterLast('/')
            if (!fileName.isNullOrBlank()) return fileName
        }
        return try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        cursor.getString(0)?.takeIf { it.isNotBlank() }
                    } else null
                } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "project.zip"
        } catch (_: Exception) {
            "project.zip"
        }
    }

    fun formatBytes(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        return String.format(Locale.US, "%.2f MB", mb)
    }
}
