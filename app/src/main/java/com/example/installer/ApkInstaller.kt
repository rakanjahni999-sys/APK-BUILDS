package com.example.installer

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import androidx.core.content.FileProvider
import com.example.model.ApkResult
import java.io.File
import java.io.FileInputStream

object ApkInstaller {

    private const val FOLDER_NAME = "Zip2APK"
    private const val APK_MIME = "application/vnd.android.package-archive"

    fun saveApkToDownloads(
        context: Context,
        extractedApk: File,
        preferredBaseName: String,
        artifactName: String = "",
        customFileName: String? = null
    ): ApkResult {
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

        // Always store an app-accessible copy for reliable FileProvider URI granting
        val appDownloadsDir = File(
            context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir,
            FOLDER_NAME
        ).apply { mkdirs() }

        val installCopy = File(appDownloadsDir, finalFileName)
        extractedApk.copyTo(installCopy, overwrite = true)

        // Also mirror to public Downloads/Zip2APK/ so users can access it in any File Manager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            saveViaMediaStore(context, installCopy, finalFileName)
        } else {
            try {
                @Suppress("DEPRECATION")
                val publicDir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    FOLDER_NAME
                )
                if (publicDir.exists() || publicDir.mkdirs()) {
                    val publicCopy = File(publicDir, finalFileName)
                    installCopy.copyTo(publicCopy, overwrite = true)
                }
            } catch (_: Exception) {
                // Keep app-specific Downloads/Zip2APK copy as fallback
            }
        }

        return ApkResult(
            fileName = finalFileName,
            sizeBytes = installCopy.length(),
            displayPath = "Downloads/$FOLDER_NAME/$finalFileName",
            installFile = installCopy,
            artifactName = artifactName
        )
    }

    private fun saveViaMediaStore(context: Context, sourceFile: File, fileName: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        try {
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

            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return
            resolver.openOutputStream(uri)?.use { out ->
                FileInputStream(sourceFile).use { input ->
                    input.copyTo(out)
                }
            }
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } catch (_: Exception) {
            // App-specific copy remains valid for FileProvider installation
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

    fun createInstallIntent(context: Context, apkFile: File): Intent {
        val authority = "${context.packageName}.fileprovider"
        val contentUri = FileProvider.getUriForFile(context, authority, apkFile)
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(contentUri, APK_MIME)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }
}
