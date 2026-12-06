package com.example.device

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import com.example.domain.models.InstalledAppInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class InstalledAppManager(private val context: Context) {

    suspend fun loadLaunchableApps(
        favorites: Set<String>,
        aliases: Map<String, String>
    ): List<InstalledAppInfo> = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val resolveInfos = pm.queryIntentActivities(mainIntent, PackageManager.MATCH_ALL)
        val reverseAliases = aliases.entries.associate { (alias, pkg) -> pkg to alias }

        resolveInfos
            .mapNotNull { info ->
                val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
                if (pkg == context.packageName) return@mapNotNull null
                val label = info.loadLabel(pm)?.toString().orEmpty().ifBlank { pkg }
                val icon = try {
                    info.loadIcon(pm)
                } catch (_: Exception) {
                    null
                }
                InstalledAppInfo(
                    appName = label,
                    packageName = pkg,
                    icon = icon,
                    isFavorite = favorites.contains(pkg),
                    voiceAlias = reverseAliases[pkg].orEmpty()
                )
            }
            .distinctBy { it.packageName }
            .sortedWith(compareByDescending<InstalledAppInfo> { it.isFavorite }.thenBy { it.appName.lowercase() })
    }

    fun findPackageByNameOrAlias(
        query: String,
        apps: List<InstalledAppInfo>,
        aliases: Map<String, String>
    ): InstalledAppInfo? {
        val clean = query.trim().lowercase()
        if (clean.isEmpty()) return null

        // 1. Direct alias match
        aliases[clean]?.let { aliasedPkg ->
            apps.firstOrNull { it.packageName == aliasedPkg }?.let { return it }
        }
        // 2. Exact package name or exact app name
        apps.firstOrNull { it.packageName.equals(clean, ignoreCase = true) }?.let { return it }
        apps.firstOrNull { it.appName.equals(clean, ignoreCase = true) }?.let { return it }
        // 3. Partial contains match
        return apps.firstOrNull {
            it.appName.lowercase().contains(clean) || it.packageName.lowercase().contains(clean)
        }
    }

    fun searchInstalledApps(
        query: String,
        apps: List<InstalledAppInfo>,
        aliases: Map<String, String>
    ): List<InstalledAppInfo> {
        val clean = query.trim().lowercase()
        if (clean.isEmpty()) return apps.take(10)
        val aliasedPackages = aliases.filterKeys { it.contains(clean) }.values.toSet()
        return apps.filter {
            it.appName.lowercase().contains(clean) ||
                it.packageName.lowercase().contains(clean) ||
                it.packageName in aliasedPackages
        }
    }

    fun launchApp(packageName: String): Boolean {
        return try {
            val intent = context.packageManager.getLaunchIntentForPackage(packageName) ?: return false
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun openAppSettings(packageName: String): Boolean {
        return try {
            val intent = Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:$packageName")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }
}
