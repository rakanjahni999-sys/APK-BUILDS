package com.pslive.phone

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build

enum class RemotePlayApp(
    val code: String,
    val displayName: String,
    val keywords: List<String>
) {
    MOMIJI("momiji", "Momiji", listOf("momiji")),
    ASOBI("asobi", "Asobi", listOf("asobi"));

    companion object {
        fun fromCode(code: String?): RemotePlayApp {
            return entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: MOMIJI
        }
    }
}

object RemotePlayLauncher {

    fun findInstalledPackage(context: Context, app: RemotePlayApp): String? {
        val pm = context.applicationContext.packageManager
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(launcherIntent, PackageManager.ResolveInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(launcherIntent, 0)
            }
        } catch (_: Exception) {
            emptyList()
        }

        val myPkg = context.packageName
        var fallbackPkg: String? = null

        for (info in resolved) {
            val pkg = info.activityInfo?.packageName ?: continue
            if (pkg == myPkg) continue
            val pkgLower = pkg.lowercase()
            val labelLower = try {
                info.loadLabel(pm)?.toString()?.lowercase().orEmpty()
            } catch (_: Exception) {
                ""
            }

            if (app.keywords.any { kw -> labelLower == kw || pkgLower.endsWith(".$kw") }) {
                return pkg
            }
            if (fallbackPkg == null && app.keywords.any { kw -> labelLower.contains(kw) || pkgLower.contains(kw) }) {
                fallbackPkg = pkg
            }
        }
        return fallbackPkg
    }

    fun isInstalled(context: Context, app: RemotePlayApp): Boolean {
        return findInstalledPackage(context, app) != null
    }

    fun launchSelectedApp(context: Context, app: RemotePlayApp): Boolean {
        val pkg = findInstalledPackage(context, app) ?: return false
        val launchIntent = context.applicationContext.packageManager.getLaunchIntentForPackage(pkg)
            ?: return false
        launchIntent.addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
        )
        return try {
            context.applicationContext.startActivity(launchIntent)
            true
        } catch (_: Exception) {
            false
        }
    }
}
