package com.example.device

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import com.example.domain.models.InstalledAppInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Extensible capability profile for popular apps so voice automation knows canonical aliases,
 * input field hints, send buttons, and search entry cues without hardcoding fragile brittle paths.
 */
data class AppCapabilityProfile(
    val canonicalName: String,
    val knownPackages: List<String>,
    val aliases: List<String>,
    val inputFieldHints: List<String> = emptyList(),
    val sendButtonHints: List<String> = emptyList(),
    val searchButtonHints: List<String> = emptyList(),
    val supportsDirectMessaging: Boolean = false
)

enum class AppResolutionStatus {
    FOUND_LAUNCHABLE,
    DISABLED,
    NOT_INSTALLED
}

data class AppResolutionOutcome(
    val status: AppResolutionStatus,
    val appInfo: InstalledAppInfo? = null,
    val profile: AppCapabilityProfile? = null,
    val resolvedPackage: String? = null,
    val message: String = ""
)

object AppCapabilityRegistry {
    val profiles: List<AppCapabilityProfile> = listOf(
        AppCapabilityProfile(
            canonicalName = "ChatGPT",
            knownPackages = listOf("com.openai.chatgpt"),
            aliases = listOf("chatgpt", "chat gpt", "openai", "gpt"),
            inputFieldHints = listOf("Message", "Ask anything", "Message ChatGPT", "prompt", "input"),
            sendButtonHints = listOf("Send prompt", "Send", "Submit", "arrow_up"),
            searchButtonHints = listOf("Search"),
            supportsDirectMessaging = true
        ),
        AppCapabilityProfile(
            canonicalName = "WhatsApp",
            knownPackages = listOf("com.whatsapp", "com.whatsapp.w4b"),
            aliases = listOf("whatsapp", "whats app", "wp", "wa"),
            inputFieldHints = listOf("Message", "Type a message", "entry"),
            sendButtonHints = listOf("Send", "send"),
            searchButtonHints = listOf("Search", "menuitem_search"),
            supportsDirectMessaging = true
        ),
        AppCapabilityProfile(
            canonicalName = "Instagram",
            knownPackages = listOf("com.instagram.android"),
            aliases = listOf("instagram", "insta", "ig"),
            inputFieldHints = listOf("Search", "Message", "Add a comment"),
            sendButtonHints = listOf("Send", "Post"),
            searchButtonHints = listOf("Search and explore", "Search", "search_tab", "action_bar_search_edit_text"),
            supportsDirectMessaging = true
        ),
        AppCapabilityProfile(
            canonicalName = "YouTube",
            knownPackages = listOf("com.google.android.youtube"),
            aliases = listOf("youtube", "yt", "you tube"),
            inputFieldHints = listOf("Search YouTube", "Search"),
            sendButtonHints = listOf("Search"),
            searchButtonHints = listOf("Search", "menu_item_1")
        ),
        AppCapabilityProfile(
            canonicalName = "Chrome",
            knownPackages = listOf("com.android.chrome", "com.chrome.beta", "org.mozilla.firefox", "com.microsoft.emmx"),
            aliases = listOf("chrome", "browser", "google chrome", "web browser", "internet"),
            inputFieldHints = listOf("Search or type web address", "url_bar", "Search"),
            sendButtonHints = listOf("Go", "Search"),
            searchButtonHints = listOf("url_bar", "Search")
        ),
        AppCapabilityProfile(
            canonicalName = "Gmail",
            knownPackages = listOf("com.google.android.gm"),
            aliases = listOf("gmail", "email", "mail", "google mail"),
            inputFieldHints = listOf("Compose", "Search in mail", "Subject"),
            sendButtonHints = listOf("Send"),
            searchButtonHints = listOf("Search in mail", "Search")
        ),
        AppCapabilityProfile(
            canonicalName = "Google Maps",
            knownPackages = listOf("com.google.android.apps.maps"),
            aliases = listOf("maps", "google maps", "navigation"),
            inputFieldHints = listOf("Search here", "Search"),
            sendButtonHints = listOf("Search", "Directions"),
            searchButtonHints = listOf("Search here", "Search")
        ),
        AppCapabilityProfile(
            canonicalName = "Telegram",
            knownPackages = listOf("org.telegram.messenger", "org.telegram.messenger.web"),
            aliases = listOf("telegram", "tg"),
            inputFieldHints = listOf("Message"),
            sendButtonHints = listOf("Send"),
            searchButtonHints = listOf("Search"),
            supportsDirectMessaging = true
        ),
        AppCapabilityProfile(
            canonicalName = "Settings",
            knownPackages = listOf("com.android.settings"),
            aliases = listOf("settings", "phone settings", "system settings", "सेटिंग्स"),
            searchButtonHints = listOf("Search settings", "Search")
        )
    )

    fun findProfile(queryOrPackage: String): AppCapabilityProfile? {
        val clean = queryOrPackage.trim().lowercase(Locale.ROOT)
        if (clean.isEmpty()) return null
        return profiles.firstOrNull { profile ->
            profile.canonicalName.equals(clean, ignoreCase = true) ||
                profile.knownPackages.any { it.equals(clean, ignoreCase = true) } ||
                profile.aliases.any { it.equals(clean, ignoreCase = true) }
        } ?: profiles.firstOrNull { profile ->
            profile.aliases.any { clean.contains(it) || it.contains(clean) } ||
                profile.knownPackages.any { it.lowercase(Locale.ROOT).contains(clean) }
        }
    }
}

class InstalledAppManager(private val context: Context) {

    /**
     * Queries user-visible launchable activities strictly via ACTION_MAIN + CATEGORY_LAUNCHER
     * declared in AndroidManifest <queries> — never uses QUERY_ALL_PACKAGES.
     */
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
                val activityInfo = info.activityInfo ?: return@mapNotNull null
                val pkg = activityInfo.packageName ?: return@mapNotNull null
                if (pkg == context.packageName) return@mapNotNull null
                if (!activityInfo.enabled) return@mapNotNull null
                val label = info.loadLabel(pm).toString().ifBlank { pkg }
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
            .sortedWith(compareByDescending<InstalledAppInfo> { it.isFavorite }.thenBy { it.appName.lowercase(Locale.ROOT) })
    }

    fun findPackageByNameOrAlias(
        query: String,
        apps: List<InstalledAppInfo>,
        aliases: Map<String, String>
    ): InstalledAppInfo? {
        val clean = query.trim().lowercase(Locale.ROOT)
        if (clean.isEmpty()) return null

        // 1. Direct user-configured voice alias match
        aliases[clean]?.let { aliasedPkg ->
            apps.firstOrNull { it.packageName == aliasedPkg }?.let { return it }
        }
        // 2. Exact package name or exact app name
        apps.firstOrNull { it.packageName.equals(clean, ignoreCase = true) }?.let { return it }
        apps.firstOrNull { it.appName.equals(clean, ignoreCase = true) }?.let { return it }
        // 3. Capability registry canonical package / alias match
        val profile = AppCapabilityRegistry.findProfile(clean)
        if (profile != null) {
            profile.knownPackages.forEach { knownPkg ->
                apps.firstOrNull { it.packageName.equals(knownPkg, ignoreCase = true) }?.let { return it }
            }
            apps.firstOrNull { it.appName.equals(profile.canonicalName, ignoreCase = true) }?.let { return it }
        }
        // 4. Partial contains match (prioritize prefix matches over mid-word matches)
        apps.firstOrNull { it.appName.lowercase(Locale.ROOT).startsWith(clean) }?.let { return it }
        return apps.firstOrNull {
            it.appName.lowercase(Locale.ROOT).contains(clean) || it.packageName.lowercase(Locale.ROOT).contains(clean)
        }
    }

    /**
     * Resolves an app request and distinguishes installed-and-launchable vs disabled vs not installed.
     */
    fun resolveAppWithDiagnostics(
        query: String,
        apps: List<InstalledAppInfo>,
        aliases: Map<String, String>
    ): AppResolutionOutcome {
        val clean = query.trim()
        val profile = AppCapabilityRegistry.findProfile(clean)
        val matched = findPackageByNameOrAlias(clean, apps, aliases)
        if (matched != null) {
            return if (isPackageEnabled(matched.packageName)) {
                AppResolutionOutcome(
                    status = AppResolutionStatus.FOUND_LAUNCHABLE,
                    appInfo = matched,
                    profile = profile ?: AppCapabilityRegistry.findProfile(matched.packageName),
                    resolvedPackage = matched.packageName,
                    message = "Resolved ${matched.appName} (${matched.packageName})."
                )
            } else {
                AppResolutionOutcome(
                    status = AppResolutionStatus.DISABLED,
                    appInfo = matched,
                    profile = profile,
                    resolvedPackage = matched.packageName,
                    message = "${matched.appName} is installed but currently disabled in Android Settings."
                )
            }
        }

        // Check known packages directly via PackageManager even if app list cache is stale
        val candidatePackages = buildList {
            if (clean.contains('.')) add(clean)
            aliases[clean.lowercase(Locale.ROOT)]?.let { add(it) }
            profile?.knownPackages?.let { addAll(it) }
        }.distinct()

        for (pkg in candidatePackages) {
            val installedState = inspectPackageState(pkg)
            if (installedState == AppResolutionStatus.FOUND_LAUNCHABLE) {
                return AppResolutionOutcome(
                    status = AppResolutionStatus.FOUND_LAUNCHABLE,
                    profile = profile,
                    resolvedPackage = pkg,
                    message = "Resolved ${profile?.canonicalName ?: pkg} ($pkg)."
                )
            } else if (installedState == AppResolutionStatus.DISABLED) {
                return AppResolutionOutcome(
                    status = AppResolutionStatus.DISABLED,
                    profile = profile,
                    resolvedPackage = pkg,
                    message = "${profile?.canonicalName ?: pkg} is installed but disabled."
                )
            }
        }

        return AppResolutionOutcome(
            status = AppResolutionStatus.NOT_INSTALLED,
            profile = profile,
            message = "App \"$clean\" was not found among installed launchable apps on this device."
        )
    }

    fun isPackageEnabled(packageName: String): Boolean {
        return try {
            val appInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getApplicationInfo(packageName, 0)
            }
            appInfo.enabled
        } catch (_: Exception) {
            true // If PackageManager doesn't expose extra metadata, defer to getLaunchIntentForPackage
        }
    }

    private fun inspectPackageState(packageName: String): AppResolutionStatus {
        return try {
            val appInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getApplicationInfo(packageName, 0)
            }
            if (!appInfo.enabled) {
                AppResolutionStatus.DISABLED
            } else if (context.packageManager.getLaunchIntentForPackage(packageName) != null) {
                AppResolutionStatus.FOUND_LAUNCHABLE
            } else {
                AppResolutionStatus.NOT_INSTALLED
            }
        } catch (_: Exception) {
            AppResolutionStatus.NOT_INSTALLED
        }
    }

    fun searchInstalledApps(
        query: String,
        apps: List<InstalledAppInfo>,
        aliases: Map<String, String>
    ): List<InstalledAppInfo> {
        val clean = query.trim().lowercase(Locale.ROOT)
        if (clean.isEmpty()) return apps.take(10)
        val aliasedPackages = aliases.filterKeys { it.contains(clean) }.values.toSet()
        val profilePackages = AppCapabilityRegistry.findProfile(clean)?.knownPackages?.toSet().orEmpty()
        return apps.filter {
            it.appName.lowercase(Locale.ROOT).contains(clean) ||
                it.packageName.lowercase(Locale.ROOT).contains(clean) ||
                it.packageName in aliasedPackages ||
                it.packageName in profilePackages
        }
    }

    fun launchApp(packageName: String): Boolean {
        return try {
            val intent = context.packageManager.getLaunchIntentForPackage(packageName) ?: return false
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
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
