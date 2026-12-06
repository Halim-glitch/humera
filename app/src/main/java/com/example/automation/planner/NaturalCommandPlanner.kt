package com.example.automation.planner

import com.example.domain.models.ActionRisk
import com.example.domain.models.PlannedAction
import com.example.domain.models.TaskPlan
import java.util.Locale
import java.util.UUID

sealed class FastPathRoute {
    data class EmergencyStop(val spokenReply: String) : FastPathRoute()
    data class LockDevice(val enterStandby: Boolean, val spokenReply: String) : FastPathRoute()
    data class UnlockAndResume(val postUnlockCommand: String?, val spokenReply: String) : FastPathRoute()
    data class ScreenVisionQuery(val prompt: String, val detailed: Boolean) : FastPathRoute()
    data class PlannedAutomation(val plan: TaskPlan, val spokenReply: String) : FastPathRoute()
}

/**
 * Deterministic, ultra-low-latency multilingual command planner (English, Hindi, Hinglish, Bengali)
 * that turns high-value voice automation, screen vision, lock/unlock, and emergency-stop requests
 * into structured, dependency-ordered [TaskPlan] workflows without unnecessary LLM round-trips.
 */
object NaturalCommandPlanner {

    private val WAKE_PREFIX_REGEX = Regex(
        """^(?:hey\s+humera|ok\s+humera|hello\s+humera|humera|हे\s+हुमेरा|हुमेरा|হে\s+হুমেরা|হুমেরা)[,\s:!\-]+""",
        RegexOption.IGNORE_CASE
    )

    fun stripWakePrefix(raw: String): String {
        return raw.trim().replace(WAKE_PREFIX_REGEX, "").trim()
    }

    fun tryPlan(rawPrompt: String): FastPathRoute? {
        val cleaned = stripWakePrefix(rawPrompt)
        if (cleaned.isBlank()) return null
        val lower = cleaned.lowercase(Locale.ROOT)

        // 1. Global Emergency Stop / Cancellation (highest priority)
        if (isEmergencyStopCommand(lower)) {
            return FastPathRoute.EmergencyStop(
                spokenReply = "Stopping all active automation tasks and voice actions immediately."
            )
        }

        // 2. Unlock Screen & Optional Pending Task Resume (strictly Android KeyguardManager flow)
        parseUnlockCommand(cleaned, lower)?.let { return it }

        // 3. Phone Lock & Lock + Standby
        if (isLockCommand(lower)) {
            val standby = lower.contains("standby") || lower.contains("sleep") || lower.contains("स्टैंडबाय")
            return FastPathRoute.LockDevice(
                enterStandby = standby,
                spokenReply = if (standby) {
                    "Locking your phone and entering standby mode."
                } else {
                    "Locking your phone now."
                }
            )
        }

        // 4. Multilingual Screen Vision Queries
        if (isScreenVisionQuery(lower)) {
            val detailed = lower.contains("detail") || lower.contains("samjhao") ||
                lower.contains("explain") || lower.contains("summary") || lower.contains("form") ||
                lower.contains("বিস্তারিত") || lower.contains("विस्तार")
            return FastPathRoute.ScreenVisionQuery(prompt = cleaned, detailed = detailed)
        }

        // 5. Cross-app ChatGPT / App Send-Message workflow
        parseAppMessageWorkflow(cleaned, lower)?.let { return it }

        // 6. Multi-step Instagram Search -> Open Profile -> Follow workflow
        parseInstagramWorkflow(cleaned, lower)?.let { return it }

        // 7. Multi-step YouTube Search workflow
        parseYouTubeSearchWorkflow(cleaned, lower)?.let { return it }

        // 8. Time / Date / Network / Notifications local queries
        if (lower.contains("time kya") || lower.contains("what time") || lower.contains("kya time") ||
            lower.contains("date kya") || lower.contains("today's date") || lower.contains("সময় কত") ||
            lower.contains("समय क्या")
        ) {
            return FastPathRoute.PlannedAutomation(
                plan = singlePlan(
                    intent = "single_action",
                    summary = "Checking current time and date.",
                    action = PlannedAction(
                        id = "action_1",
                        type = "check_time_date",
                        target = "time_date",
                        label = "Check Time & Date",
                        risk = ActionRisk.LOW
                    )
                ),
                spokenReply = "Checking current time and date."
            )
        }

        if (lower.contains("network status") || lower.contains("internet chal") || lower.contains("wifi connected") ||
            lower.contains("check network") || lower.contains("net chal raha")
        ) {
            return FastPathRoute.PlannedAutomation(
                plan = singlePlan(
                    intent = "single_action",
                    summary = "Checking current network connection.",
                    action = PlannedAction(
                        id = "action_1",
                        type = "check_network",
                        target = "network",
                        label = "Check Network Status",
                        risk = ActionRisk.LOW
                    )
                ),
                spokenReply = "Checking your network status."
            )
        }

        if (lower.contains("read notification") || lower.contains("notification padho") ||
            lower.contains("notifications batao") || lower.contains("নোটিফিকেশন পড়ো")
        ) {
            return FastPathRoute.PlannedAutomation(
                plan = singlePlan(
                    intent = "single_action",
                    summary = "Reading recent notifications.",
                    action = PlannedAction(
                        id = "action_1",
                        type = "read_notifications",
                        target = "notifications",
                        label = "Read Active Notifications",
                        risk = ActionRisk.LOW
                    )
                ),
                spokenReply = "Checking your active notifications."
            )
        }

        return null
    }

    private fun isEmergencyStopCommand(lower: String): Boolean {
        val stopPatterns = listOf(
            "stop everything", "emergency stop", "cancel task", "cancel current task",
            "mera current task cancel", "current task cancel", "sab band karo",
            "sab roko", "ruko sab", "automation stop", "stop automation", "সব বন্ধ করো"
        )
        return stopPatterns.any { lower.contains(it) }
    }

    private fun isLockCommand(lower: String): Boolean {
        if (lower.contains("unlock")) return false
        val lockPatterns = listOf(
            "lock phone", "phone lock", "lock my phone", "screen lock", "lock screen",
            "lock the screen", "phone ko lock", "screen ko lock", "ফোন লক", "স্ক্রিন লক", "फोन लॉक"
        )
        return lockPatterns.any { lower.contains(it) }
    }

    private fun parseUnlockCommand(original: String, lower: String): FastPathRoute.UnlockAndResume? {
        if (!lower.contains("unlock") && !lower.contains("अनलॉक") && !lower.contains("আনলক")) return null

        // Patterns like: "unlock screen ke baad ChatGPT kholo", "after unlocking open Chrome",
        // "screen unlock hone ke baad browser kholo", "unlock and open YouTube"
        val afterRegexes = listOf(
            Regex("""(?:unlock\s+(?:screen|phone)?\s*(?:hone\s+)?(?:ke\s+baad|k\s+baad|ke\s+bad))\s+(.+)""", RegexOption.IGNORE_CASE),
            Regex("""(?:after\s+unlock(?:ing)?(?:\s+screen|\s+phone)?(?:\s*,)?\s+)(.+)""", RegexOption.IGNORE_CASE),
            Regex("""(?:unlock(?:\s+screen|\s+phone)?\s+(?:and|aur|then)\s+)(.+)""", RegexOption.IGNORE_CASE),
            Regex("""(?:আনলক\s+করার\s+পর\s+)(.+)""", RegexOption.IGNORE_CASE)
        )

        for (regex in afterRegexes) {
            val match = regex.find(original)
            if (match != null) {
                val followUp = match.groupValues.getOrNull(1)?.trim().orEmpty()
                if (followUp.isNotBlank()) {
                    return FastPathRoute.UnlockAndResume(
                        postUnlockCommand = followUp,
                        spokenReply = "Please unlock your phone with PIN, pattern, or biometrics. Once unlocked, I will run: $followUp."
                    )
                }
            }
        }

        return FastPathRoute.UnlockAndResume(
            postUnlockCommand = null,
            spokenReply = "Prompting Android unlock screen. Please authenticate with your PIN, pattern, or biometrics."
        )
    }

    private fun isScreenVisionQuery(lower: String): Boolean {
        val visionTriggers = listOf(
            "screen par kya", "screen pe kya", "what is on my screen", "what's on my screen",
            "what is on screen", "read my screen", "describe my screen", "analyze screen",
            "is page ko detail", "is page ko samjhao", "is page ka summary", "summarize this page",
            "explain this screen", "explain this page", "kaunsa button dabana", "which button should i",
            "is form mein kya", "what should i fill", "is image mein kya", "what is in this image",
            "current screen par available options", "available options batao", "screen batao",
            "स्क्रीन पर क्या", "স্ক্রিনে কী"
        )
        return visionTriggers.any { lower.contains(it) }
    }

    /**
     * Matches natural multilingual flows like:
     * - "ChatGPT kholo aur message bhejo: Mere business ke liye ek professional marketing strategy banao"
     * - "Open ChatGPT and send message: Write an email to my client"
     * - "ChatGPT open karo aur likho: Hello world"
     */
    private fun parseAppMessageWorkflow(original: String, lower: String): FastPathRoute.PlannedAutomation? {
        val appTarget = when {
            lower.contains("chatgpt") || lower.contains("chat gpt") -> "ChatGPT"
            lower.contains("whatsapp") -> "WhatsApp"
            lower.contains("telegram") -> "Telegram"
            else -> return null
        }

        val hasSendCue = lower.contains("message bhejo") || lower.contains("send message") ||
            lower.contains("send a message") || lower.contains("send prompt") ||
            lower.contains("ask ") || lower.contains("likho") || lower.contains("bhejo:") ||
            lower.contains("prompt:") || lower.contains("message:") || lower.contains("মেসেজ পাঠাও")
        if (!hasSendCue) return null

        val messagePayload = extractMessagePayload(original)
        if (messagePayload.isBlank()) return null

        val taskId = "task_${UUID.randomUUID().toString().take(8)}"
        val actions = listOf(
            PlannedAction(
                id = "step_open",
                type = "open_app",
                target = appTarget,
                label = "Open $appTarget",
                risk = ActionRisk.LOW,
                permissionRequired = "none"
            ),
            PlannedAction(
                id = "step_wait",
                type = "wait_for_ui",
                target = appTarget,
                value = "4500",
                label = "Wait for $appTarget UI",
                dependsOn = listOf("step_open"),
                risk = ActionRisk.LOW,
                permissionRequired = "accessibility"
            ),
            PlannedAction(
                id = "step_focus",
                type = "focus_element",
                target = "Message",
                label = "Focus $appTarget input field",
                dependsOn = listOf("step_wait"),
                risk = ActionRisk.LOW,
                permissionRequired = "accessibility"
            ),
            PlannedAction(
                id = "step_type",
                type = "set_text",
                target = "Message",
                value = messagePayload,
                label = "Enter message in $appTarget",
                dependsOn = listOf("step_focus"),
                risk = ActionRisk.LOW,
                permissionRequired = "accessibility"
            ),
            PlannedAction(
                id = "step_send",
                type = "send_chat_message",
                target = "Send",
                value = messagePayload,
                label = "Send message in $appTarget",
                dependsOn = listOf("step_type"),
                risk = if (appTarget == "ChatGPT") ActionRisk.MEDIUM else ActionRisk.HIGH,
                permissionRequired = "accessibility"
            ),
            PlannedAction(
                id = "step_verify",
                type = "verify_action",
                target = "Send",
                value = messagePayload,
                label = "Verify message submitted in $appTarget",
                dependsOn = listOf("step_send"),
                risk = ActionRisk.LOW,
                permissionRequired = "accessibility"
            )
        )

        return FastPathRoute.PlannedAutomation(
            plan = TaskPlan(
                taskId = taskId,
                intent = "multi_action",
                summary = "Opening $appTarget, entering your message, sending it, and verifying completion.",
                actions = actions
            ),
            spokenReply = "Opening $appTarget and sending your message now."
        )
    }

    private fun extractMessagePayload(original: String): String {
        val colonIdx = original.indexOf(':')
        if (colonIdx in 0 until original.lastIndex) {
            return original.substring(colonIdx + 1).trim().trim('"', '\'')
        }
        val patterns = listOf(
            Regex("""(?:message\s+bhejo|send\s+(?:a\s+)?message|send\s+prompt|likho|bhejo|মেসেজ\s+পাঠাও)\s+(?:that\s+|ki\s+)?(.+)""", RegexOption.IGNORE_CASE),
            Regex("""(?:ask\s+(?:chatgpt|chat\s+gpt))\s+(.+)""", RegexOption.IGNORE_CASE)
        )
        for (p in patterns) {
            val m = p.find(original)
            if (m != null) {
                val payload = m.groupValues.getOrNull(1)?.trim().orEmpty().trim('"', '\'')
                if (payload.isNotBlank()) return payload
            }
        }
        return ""
    }

    /**
     * Matches multi-step Instagram flows like:
     * "Instagram kholo, rahul ko search karo, profile open karo aur follow kar do"
     * "Open Instagram, search rahul, open profile and follow"
     */
    private fun parseInstagramWorkflow(original: String, lower: String): FastPathRoute.PlannedAutomation? {
        if (!lower.contains("instagram") && !lower.contains("insta")) return null
        val wantsSearch = lower.contains("search") || lower.contains("khoj") || lower.contains("खोज")
        if (!wantsSearch) return null

        val searchQuery = extractSearchTarget(original, appName = "instagram")
        if (searchQuery.isBlank()) return null

        val wantsProfile = lower.contains("profile")
        val wantsFollow = lower.contains("follow") && !lower.contains("unfollow")

        val actions = mutableListOf<PlannedAction>()
        actions.add(
            PlannedAction(
                id = "ig_open",
                type = "open_app",
                target = "Instagram",
                label = "Open Instagram",
                risk = ActionRisk.LOW
            )
        )
        actions.add(
            PlannedAction(
                id = "ig_wait",
                type = "wait_for_ui",
                target = "Instagram",
                value = "4000",
                label = "Wait for Instagram UI",
                dependsOn = listOf("ig_open"),
                risk = ActionRisk.LOW,
                permissionRequired = "accessibility"
            )
        )
        actions.add(
            PlannedAction(
                id = "ig_search_tab",
                type = "click_element",
                target = "Search",
                label = "Open Instagram Search",
                dependsOn = listOf("ig_wait"),
                risk = ActionRisk.LOW,
                permissionRequired = "accessibility"
            )
        )
        actions.add(
            PlannedAction(
                id = "ig_type",
                type = "set_text",
                target = "Search",
                value = searchQuery,
                label = "Search \"$searchQuery\"",
                dependsOn = listOf("ig_search_tab"),
                risk = ActionRisk.LOW,
                permissionRequired = "accessibility"
            )
        )
        var lastId = "ig_type"
        if (wantsProfile) {
            actions.add(
                PlannedAction(
                    id = "ig_open_profile",
                    type = "click_element",
                    target = searchQuery,
                    label = "Open \"$searchQuery\" profile",
                    dependsOn = listOf(lastId),
                    risk = ActionRisk.LOW,
                    permissionRequired = "accessibility"
                )
            )
            lastId = "ig_open_profile"
        }
        if (wantsFollow) {
            actions.add(
                PlannedAction(
                    id = "ig_follow",
                    type = "click_element",
                    target = "Follow",
                    label = "Follow \"$searchQuery\" (Confirmation Required)",
                    dependsOn = listOf(lastId),
                    risk = ActionRisk.HIGH,
                    permissionRequired = "accessibility"
                )
            )
            lastId = "ig_follow"
            actions.add(
                PlannedAction(
                    id = "ig_verify_follow",
                    type = "verify_action",
                    target = "Follow",
                    value = searchQuery,
                    label = "Verify Follow state updated",
                    dependsOn = listOf(lastId),
                    risk = ActionRisk.LOW,
                    permissionRequired = "accessibility"
                )
            )
        }

        return FastPathRoute.PlannedAutomation(
            plan = TaskPlan(
                taskId = "task_${UUID.randomUUID().toString().take(8)}",
                intent = "multi_action",
                summary = "Opening Instagram and searching for $searchQuery" +
                    (if (wantsProfile) ", opening profile" else "") +
                    (if (wantsFollow) ", and requesting confirmation before following." else "."),
                actions = actions
            ),
            spokenReply = "Opening Instagram and searching for $searchQuery."
        )
    }

    /**
     * Matches YouTube multi-step search flows like:
     * "YouTube kholo aur latest video search karo" or "Open YouTube and search Android tutorials"
     */
    private fun parseYouTubeSearchWorkflow(original: String, lower: String): FastPathRoute.PlannedAutomation? {
        if (!lower.contains("youtube")) return null
        if (!lower.contains("search") && !lower.contains("khoj")) return null

        val query = extractSearchTarget(original, appName = "youtube")
        if (query.isBlank()) return null

        val actions = listOf(
            PlannedAction(
                id = "yt_open",
                type = "open_app",
                target = "YouTube",
                label = "Open YouTube",
                risk = ActionRisk.LOW
            ),
            PlannedAction(
                id = "yt_wait",
                type = "wait_for_ui",
                target = "YouTube",
                value = "4000",
                label = "Wait for YouTube UI",
                dependsOn = listOf("yt_open"),
                risk = ActionRisk.LOW,
                permissionRequired = "accessibility"
            ),
            PlannedAction(
                id = "yt_search_btn",
                type = "click_element",
                target = "Search",
                label = "Tap YouTube Search",
                dependsOn = listOf("yt_wait"),
                risk = ActionRisk.LOW,
                permissionRequired = "accessibility"
            ),
            PlannedAction(
                id = "yt_type",
                type = "set_text",
                target = "Search YouTube",
                value = query,
                label = "Type \"$query\"",
                dependsOn = listOf("yt_search_btn"),
                risk = ActionRisk.LOW,
                permissionRequired = "accessibility"
            ),
            PlannedAction(
                id = "yt_enter",
                type = "press_enter",
                target = "Search",
                value = query,
                label = "Submit YouTube search",
                dependsOn = listOf("yt_type"),
                risk = ActionRisk.LOW,
                permissionRequired = "accessibility"
            )
        )

        return FastPathRoute.PlannedAutomation(
            plan = TaskPlan(
                taskId = "task_${UUID.randomUUID().toString().take(8)}",
                intent = "multi_action",
                summary = "Opening YouTube and searching for \"$query\".",
                actions = actions
            ),
            spokenReply = "Opening YouTube and searching for $query."
        )
    }

    private fun extractSearchTarget(original: String, appName: String): String {
        val patterns = listOf(
            // Hinglish: "rahul ko search karo" / "latest video search karo"
            Regex("""(?:kholo|open\s+karo|open)[,\s]+(?:aur\s+|and\s+)?(.+?)\s+(?:ko\s+)?(?:search|khoj)""", RegexOption.IGNORE_CASE),
            // English: "search for rahul" / "search rahul"
            Regex("""(?:search\s+(?:for\s+)?)([^,]+?)(?:\s*,|\s+and\s+|\s+aur\s+|\s+open\s+profile|\s+profile|$)""", RegexOption.IGNORE_CASE)
        )
        for (regex in patterns) {
            val m = regex.find(original)
            if (m != null) {
                val candidate = m.groupValues.getOrNull(1)?.trim().orEmpty()
                    .replace(Regex("""^(?:$appName|insta|yt)\s+""", RegexOption.IGNORE_CASE), "")
                    .trim(',', '.', ' ')
                if (candidate.isNotBlank() && !candidate.equals("karo", true)) {
                    return candidate
                }
            }
        }
        return ""
    }

    private fun singlePlan(intent: String, summary: String, action: PlannedAction): TaskPlan {
        return TaskPlan(
            taskId = "task_${UUID.randomUUID().toString().take(8)}",
            intent = intent,
            summary = summary,
            actions = listOf(action)
        )
    }
}
