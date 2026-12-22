package com.example.installer

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.provider.Settings
import androidx.core.content.FileProvider
import com.example.model.ApkResult
import com.example.zip.ZipProcessor
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

object ApkInstaller {

    private const val FOLDER_NAME = "Zip2APK"
    private const val APK_MIME = "application/vnd.android.package-archive"
    private const val MIN_VALID_APK_BYTES = 10_000L

    fun saveApkToDownloads(
        context: Context,
        extractedApk: File,
        preferredBaseName: String,
        artifactName: String = "",
        customFileName: String? = null
    ): ApkResult {
        if (!extractedApk.exists() || extractedApk.length() <= MIN_VALID_APK_BYTES) {
            throw IllegalStateException("ملف APK المستخرج فارغ أو غير صالح (${extractedApk.length()} B).")
        }
        if (!ZipProcessor.isValidApkArchive(extractedApk)) {
            throw IllegalStateException("ملف APK المستخرج تالف (AndroidManifest.xml مفقود).")
        }

        val finalFileName = if (!customFileName.isNullOrBlank()) {
            customFileName
                .replace(Regex("[^a-zA-Z0-9._-]"), "_")
                .let { if (it.lowercase().endsWith(".apk")) it else "$it.apk" }
        } else {
            val safeBase = preferredBaseName
                .replace(Regex("[^a-zA-Z0-9_-]"), "_")
                .trim('_')
                .ifBlank { "app" }
            "${safeBase}-debug.apk"
        }

        // Save validated app-accessible copy for reliable FileProvider fallback
        val appDownloadsDir = File(
            context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir,
            FOLDER_NAME
        ).apply { mkdirs() }

        val installCopy = File(appDownloadsDir, finalFileName)
        copyFileBuffered(extractedApk, installCopy)

        if (!installCopy.exists() || installCopy.length() == 0L || installCopy.length() != extractedApk.length()) {
            installCopy.delete()
            throw IllegalStateException("فشل نسخ ملف APK محلياً (الملف الناتج 0 بايت).")
        }

        var verifiedContentUri: Uri? = null

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            verifiedContentUri = saveViaMediaStoreAtomic(context, installCopy, finalFileName)
        } else {
            try {
                @Suppress("DEPRECATION")
                val publicDir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    FOLDER_NAME
                )
                if (publicDir.exists() || publicDir.mkdirs()) {
                    val publicCopy = File(publicDir, finalFileName)
                    copyFileBuffered(installCopy, publicCopy)
                    if (!publicCopy.exists() || publicCopy.length() == 0L) {
                        publicCopy.delete()
                    }
                }
            } catch (_: Exception) {
                // App-specific copy remains valid and verified for FileProvider installation
            }
        }

        // Fallback to verified FileProvider content:// URI if MediaStore URI wasn't created
        if (verifiedContentUri == null) {
            verifiedContentUri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                installCopy
            )
        }

        val finalSize = queryUriSize(context, verifiedContentUri).takeIf { it > 0L } ?: installCopy.length()
        if (finalSize <= 0L) {
            installCopy.delete()
            throw IllegalStateException("تم إلغاء الحفظ لأن حجم ملف APK النهائي يساوي 0 بايت.")
        }

        return ApkResult(
            fileName = finalFileName,
            sizeBytes = finalSize,
            displayPath = "Downloads/$FOLDER_NAME/$finalFileName",
            installFile = installCopy,
            artifactName = artifactName,
            contentUri = verifiedContentUri
        )
    }

    private fun copyFileBuffered(source: File, target: File) {
        BufferedInputStream(FileInputStream(source), 64 * 1024).use { input ->
            BufferedOutputStream(FileOutputStream(target), 64 * 1024).use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read == -1) break
                    output.write(buffer, 0, read)
                }
                output.flush()
            }
        }
    }

    private fun saveViaMediaStoreAtomic(context: Context, sourceFile: File, fileName: String): Uri? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, fileName)
            put(MediaStore.Downloads.MIME_TYPE, APK_MIME)
            put(
                MediaStore.Downloads.RELATIVE_PATH,
                "${Environment.DIRECTORY_DOWNLOADS}/$FOLDER_NAME"
            )
            put(MediaStore.Downloads.IS_PENDING, 1)
        }

        val insertedUri = try {
            resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
        } catch (_: Exception) {
            return null
        } ?: return null

        return try {
            val outStream = resolver.openOutputStream(insertedUri)
                ?: throw IllegalStateException("تعذر فتح مخرج MediaStore لكتابة ملف APK.")
            outStream.use { rawOut ->
                BufferedOutputStream(rawOut, 64 * 1024).use { bufferedOut ->
                    BufferedInputStream(FileInputStream(sourceFile), 64 * 1024).use { bufferedIn ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = bufferedIn.read(buffer)
                            if (read == -1) break
                            bufferedOut.write(buffer, 0, read)
                        }
                        bufferedOut.flush()
                    }
                }
            }

            val finishValues = ContentValues().apply {
                put(MediaStore.Downloads.IS_PENDING, 0)
            }
            resolver.update(insertedUri, finishValues, null, null)

            val savedSize = queryUriSize(context, insertedUri)
            if (savedSize <= 0L) {
                resolver.delete(insertedUri, null, null)
                throw IllegalStateException("حجم ملف APK المحفوظ في Downloads يساوي 0 بايت.")
            }
            insertedUri
        } catch (_: Exception) {
            runCatching { resolver.delete(insertedUri, null, null) }
            null
        }
    }

    private fun queryUriSize(context: Context, uri: Uri): Long {
        return try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getLong(0) else -1L
                } ?: -1L
        } catch (_: Exception) {
            -1L
        }
    }

    fun canInstallPackages(context: Context): Boolean {
        return context.packageManager.canRequestPackageInstalls()
    }

    fun createUnknownSourcesIntent(context: Context): Intent {
        return Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    fun createInstallIntent(context: Context, apkResult: ApkResult): Intent {
        val verifiedUri = resolveInstallableUri(context, apkResult)
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(verifiedUri, APK_MIME)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun resolveInstallableUri(context: Context, apkResult: ApkResult): Uri {
        val storedUri = apkResult.contentUri
        if (storedUri != null && queryUriSize(context, storedUri) > 0L) {
            return storedUri
        }
        if (apkResult.installFile.exists() && apkResult.installFile.length() > 0L) {
            return FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkResult.installFile
            )
        }
        throw IllegalStateException("ملف APK غير موجود أو حجمه 0 بايت.")
    }
}
