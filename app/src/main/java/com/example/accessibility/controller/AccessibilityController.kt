package com.example.accessibility.controller

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.view.accessibility.AccessibilityNodeInfo
import com.example.accessibility.service.HumeraAccessibilityService
import com.example.domain.models.ElementBounds
import com.example.domain.models.ScreenContext
import kotlinx.coroutines.delay

interface AccessibilityActionBackend {
    fun isConnected(): Boolean
    fun clickElementOnce(query: String): Pair<Boolean, String>
    fun longClickElementOnce(query: String): Pair<Boolean, String>
    fun typeTextOnce(text: String): Pair<Boolean, String>
    fun scrollDown(): Pair<Boolean, String>
    fun scrollUp(): Pair<Boolean, String>
    fun swipeLeft(): Pair<Boolean, String>
    fun swipeRight(): Pair<Boolean, String>
    fun swipeUp(): Pair<Boolean, String>
    fun swipeDown(): Pair<Boolean, String>
    fun tapAt(x: Float, y: Float): Pair<Boolean, String>
    fun performGlobal(globalAction: Int, label: String): Pair<Boolean, String>
    fun inspectCurrentScreen(): String
    fun extractScreenContext(): ScreenContext? = null

    // Extended automation primitives with safe defaults to preserve existing test fakes
    fun clickBySynonymsOnce(queries: List<String>): Pair<Boolean, String> {
        for (q in queries) {
            val res = clickElementOnce(q)
            if (res.first) return res
        }
        return false to "Could not find element matching ${queries.firstOrNull().orEmpty()}."
    }

    fun typeTextIntoFieldOnce(fieldHint: String, text: String): Pair<Boolean, String> = typeTextOnce(text)
    fun clearTextOnce(fieldHint: String = ""): Pair<Boolean, String> = false to "Clear text not supported by backend."
    fun copyTextOnce(query: String = ""): Pair<Boolean, String> = false to "Copy text not supported by backend."
    fun pasteTextOnce(fieldHint: String = ""): Pair<Boolean, String> = false to "Paste text not supported by backend."
    fun selectTextOnce(query: String = ""): Pair<Boolean, String> = false to "Select text not supported by backend."
    fun focusElementOnce(query: String): Pair<Boolean, String> = clickElementOnce(query)
    fun pressEnterOnce(): Pair<Boolean, String> = false to "Press Enter not supported by backend."
    fun lockScreenGlobal(): Pair<Boolean, String> = false to "Lock screen global action unavailable."
    fun getActivePackageName(): String = extractScreenContext()?.packageName.orEmpty()
}

class LiveAccessibilityBackend(private val context: Context) : AccessibilityActionBackend {

    private fun requireService(): HumeraAccessibilityService? = HumeraAccessibilityService.instance

    override fun isConnected(): Boolean =
        HumeraAccessibilityService.isServiceConnected.value && HumeraAccessibilityService.instance != null

    override fun clickElementOnce(query: String): Pair<Boolean, String> {
        val service = requireService()
            ?: return false to "Accessibility Service is disabled. Enable Humera Automation Engine in Android Settings."
        val node = service.findNodeByQuery(query)
            ?: return false to "Could not find accessible non-sensitive element \"$query\" on screen."
        var clickable: AccessibilityNodeInfo? = node
        while (clickable != null && !clickable.isClickable) {
            clickable = clickable.parent
        }
        val target = clickable ?: node
        if (service.isSensitiveNode(target) || !target.isEnabled) {
            return false to "Refused to interact with protected or disabled element \"$query\"."
        }
        val ok = target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        return ok to if (ok) "Clicked \"$query\"." else "Unable to click \"$query\"."
    }

    override fun longClickElementOnce(query: String): Pair<Boolean, String> {
        val service = requireService()
            ?: return false to "Accessibility Service is disabled."
        val node = service.findNodeByQuery(query)
            ?: return false to "Element \"$query\" not found."
        if (service.isSensitiveNode(node) || !node.isEnabled) {
            return false to "Refused to long-press protected or disabled element \"$query\"."
        }
        val ok = node.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)
        return ok to if (ok) "Long-pressed \"$query\"." else "Unable to long-press \"$query\"."
    }

    override fun typeTextOnce(text: String): Pair<Boolean, String> {
        val service = requireService()
            ?: return false to "Accessibility Service is disabled."
        val editable = service.findEditableNode()
            ?: return false to "No editable non-password input field is currently focused or visible."
        val ok = service.setTextOnNode(editable, text)
        return ok to if (ok) "Entered text into active field." else "Unable to enter text in this field."
    }

    override fun scrollDown(): Pair<Boolean, String> {
        val service = requireService()
            ?: return false to "Accessibility Service is disabled. Enable it in Settings to scroll."
        val scrollable = service.findFirstScrollableNode()
        val ok = if (scrollable != null) {
            scrollable.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
        } else {
            val dm = context.resources.displayMetrics
            service.performSwipeGesture(
                dm.widthPixels * 0.5f, dm.heightPixels * 0.72f,
                dm.widthPixels * 0.5f, dm.heightPixels * 0.28f
            )
        }
        return ok to if (ok) "Scrolled down." else "No scrollable region responded."
    }

    override fun scrollUp(): Pair<Boolean, String> {
        val service = requireService()
            ?: return false to "Accessibility Service is disabled. Enable it in Settings to scroll."
        val scrollable = service.findFirstScrollableNode()
        val ok = if (scrollable != null) {
            scrollable.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
        } else {
            val dm = context.resources.displayMetrics
            service.performSwipeGesture(
                dm.widthPixels * 0.5f, dm.heightPixels * 0.28f,
                dm.widthPixels * 0.5f, dm.heightPixels * 0.72f
            )
        }
        return ok to if (ok) "Scrolled up." else "No scrollable region responded."
    }

    override fun swipeLeft(): Pair<Boolean, String> {
        val service = requireService() ?: return false to "Accessibility Service is disabled."
        val dm = context.resources.displayMetrics
        val ok = service.performSwipeGesture(dm.widthPixels * 0.8f, dm.heightPixels * 0.5f, dm.widthPixels * 0.2f, dm.heightPixels * 0.5f)
        return ok to if (ok) "Swiped left." else "Swipe gesture failed."
    }

    override fun swipeRight(): Pair<Boolean, String> {
        val service = requireService() ?: return false to "Accessibility Service is disabled."
        val dm = context.resources.displayMetrics
        val ok = service.performSwipeGesture(dm.widthPixels * 0.2f, dm.heightPixels * 0.5f, dm.widthPixels * 0.8f, dm.heightPixels * 0.5f)
        return ok to if (ok) "Swiped right." else "Swipe gesture failed."
    }

    override fun swipeUp(): Pair<Boolean, String> {
        val service = requireService() ?: return false to "Accessibility Service is disabled."
        val dm = context.resources.displayMetrics
        val ok = service.performSwipeGesture(dm.widthPixels * 0.5f, dm.heightPixels * 0.75f, dm.widthPixels * 0.5f, dm.heightPixels * 0.25f)
        return ok to if (ok) "Swiped up." else "Swipe up gesture failed."
    }

    override fun swipeDown(): Pair<Boolean, String> {
        val service = requireService() ?: return false to "Accessibility Service is disabled."
        val dm = context.resources.displayMetrics
        val ok = service.performSwipeGesture(dm.widthPixels * 0.5f, dm.heightPixels * 0.25f, dm.widthPixels * 0.5f, dm.heightPixels * 0.75f)
        return ok to if (ok) "Swiped down." else "Swipe down gesture failed."
    }

    override fun tapAt(x: Float, y: Float): Pair<Boolean, String> {
        val service = requireService() ?: return false to "Accessibility Service is disabled."
        val ok = service.performTapGesture(x, y)
        return ok to if (ok) "Tapped at (${x.toInt()}, ${y.toInt()})." else "Tap gesture failed."
    }

    override fun performGlobal(globalAction: Int, label: String): Pair<Boolean, String> {
        val service = requireService() ?: return false to "Accessibility Service is disabled."
        val ok = service.performGlobalAction(globalAction)
        return ok to if (ok) "$label succeeded." else "$label failed."
    }

    override fun inspectCurrentScreen(): String {
        val service = requireService() ?: return ""
        return service.buildSafeHierarchySummary()
    }

    override fun extractScreenContext(): ScreenContext? {
        val service = requireService()
        if (service != null) {
            return service.extractScreenContext()
        }
        return HumeraAccessibilityService.latestScreenContext.value?.takeUnless { it.isStale() }
    }

    override fun clickBySynonymsOnce(queries: List<String>): Pair<Boolean, String> {
        val service = requireService()
            ?: return false to "Accessibility Service is disabled. Enable Humera Automation Engine in Android Settings."
        val node = service.findNodeByQueryWithSynonyms(queries)
            ?: return false to "Could not find accessible element matching \"${queries.firstOrNull().orEmpty()}\"."
        var clickable: AccessibilityNodeInfo? = node
        while (clickable != null && !clickable.isClickable) {
            clickable = clickable.parent
        }
        val target = clickable ?: node
        if (service.isSensitiveNode(target) || !target.isEnabled) {
            return false to "Refused to interact with protected or disabled element."
        }
        val ok = target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        val matchedLabel = target.text?.toString()?.takeIf { it.isNotBlank() }
            ?: target.contentDescription?.toString()?.takeIf { it.isNotBlank() }
            ?: queries.firstOrNull().orEmpty()
        return ok to if (ok) "Clicked \"$matchedLabel\"." else "Unable to click \"$matchedLabel\"."
    }

    override fun typeTextIntoFieldOnce(fieldHint: String, text: String): Pair<Boolean, String> {
        val service = requireService()
            ?: return false to "Accessibility Service is disabled."
        val editable = service.findEditableNode(fieldHint)
            ?: return false to "No editable non-password input field found${if (fieldHint.isNotBlank()) " matching \"$fieldHint\"" else ""}."
        val ok = service.setTextOnNode(editable, text)
        return ok to if (ok) "Entered text into active input field." else "Unable to enter text in this field."
    }

    override fun clearTextOnce(fieldHint: String): Pair<Boolean, String> {
        val service = requireService() ?: return false to "Accessibility Service is disabled."
        val editable = service.findEditableNode(fieldHint)
            ?: return false to "No editable input field found to clear."
        val ok = service.clearTextOnNode(editable)
        return ok to if (ok) "Cleared text field." else "Unable to clear text field."
    }

    override fun copyTextOnce(query: String): Pair<Boolean, String> {
        val service = requireService() ?: return false to "Accessibility Service is disabled."
        val node = if (query.isNotBlank()) service.findNodeByQuery(query) else service.findEditableNode()
        if (node == null) return false to "No copyable text element found."
        val ok = service.copyTextFromNode(node)
        return ok to if (ok) "Copied text to clipboard." else "Unable to copy text from this element."
    }

    override fun pasteTextOnce(fieldHint: String): Pair<Boolean, String> {
        val service = requireService() ?: return false to "Accessibility Service is disabled."
        val editable = service.findEditableNode(fieldHint)
            ?: return false to "No editable input field found to paste into."
        val ok = service.pasteTextIntoNode(editable)
        return ok to if (ok) "Pasted clipboard text into input field." else "Unable to paste text."
    }

    override fun selectTextOnce(query: String): Pair<Boolean, String> {
        val service = requireService() ?: return false to "Accessibility Service is disabled."
        val node = if (query.isNotBlank()) service.findNodeByQuery(query) else service.findEditableNode()
        if (node == null) return false to "No text element found to select."
        val ok = service.selectTextOnNode(node)
        return ok to if (ok) "Selected text in element." else "Unable to select text."
    }

    override fun focusElementOnce(query: String): Pair<Boolean, String> {
        val service = requireService() ?: return false to "Accessibility Service is disabled."
        val node = if (query.isBlank() || query.equals("input", true) || query.equals("message", true)) {
            service.findEditableNode(query) ?: service.findNodeByQuery(query)
        } else {
            service.findNodeByQuery(query) ?: service.findEditableNode(query)
        } ?: return false to "Element \"$query\" not found to focus."
        val ok = service.focusNode(node)
        return ok to if (ok) "Focused \"$query\"." else "Unable to focus \"$query\"."
    }

    override fun pressEnterOnce(): Pair<Boolean, String> {
        val service = requireService() ?: return false to "Accessibility Service is disabled."
        val ok = service.pressEnterOnNode(null)
        return ok to if (ok) "Submitted active input via Enter/IME action." else "No active input accepted Enter action."
    }

    override fun lockScreenGlobal(): Pair<Boolean, String> {
        val service = requireService()
            ?: return false to "Accessibility Service is disabled. Enable Humera Automation Engine to lock the screen."
        val ok = service.performLockScreenAction()
        return ok to if (ok) "Locked screen via Android Accessibility global lock action."
        else "Accessibility lock action is unsupported or rejected by Android on this device."
    }

    override fun getActivePackageName(): String {
        val live = HumeraAccessibilityService.activePackageName.value
        if (live.isNotBlank()) return live
        return extractScreenContext()?.packageName.orEmpty()
    }
}

class AccessibilityController(
    private val backend: AccessibilityActionBackend,
    private val maxElementRetries: Int = 3,
    private val retryDelayMs: Long = 250L
) {
    constructor(context: Context) : this(LiveAccessibilityBackend(context))

    fun isConnected(): Boolean = backend.isConnected()

    fun clickElement(query: String): Pair<Boolean, String> = backend.clickElementOnce(query)

    suspend fun clickElementWithRetry(query: String): Pair<Boolean, String> {
        return retryForDynamicTree { backend.clickElementOnce(query) }
    }

    fun longClickElement(query: String): Pair<Boolean, String> = backend.longClickElementOnce(query)

    suspend fun longClickElementWithRetry(query: String): Pair<Boolean, String> {
        return retryForDynamicTree { backend.longClickElementOnce(query) }
    }

    fun typeText(text: String): Pair<Boolean, String> = backend.typeTextOnce(text)

    suspend fun typeTextWithRetry(text: String): Pair<Boolean, String> {
        return retryForDynamicTree { backend.typeTextOnce(text) }
    }

    fun scrollDown(): Pair<Boolean, String> = backend.scrollDown()
    fun scrollUp(): Pair<Boolean, String> = backend.scrollUp()
    fun swipeLeft(): Pair<Boolean, String> = backend.swipeLeft()
    fun swipeRight(): Pair<Boolean, String> = backend.swipeRight()
    fun swipeUp(): Pair<Boolean, String> = backend.swipeUp()
    fun swipeDown(): Pair<Boolean, String> = backend.swipeDown()
    fun tapAt(x: Float, y: Float): Pair<Boolean, String> = backend.tapAt(x, y)

    fun tapBoundsCenter(bounds: ElementBounds, label: String = "target"): Pair<Boolean, String> {
        if (!bounds.isValid) return false to "Invalid screen coordinates for \"$label\"."
        return backend.tapAt(bounds.centerX, bounds.centerY)
    }

    suspend fun clickBySynonymsWithRetry(queries: List<String>): Pair<Boolean, String> {
        return retryForDynamicTree { backend.clickBySynonymsOnce(queries) }
    }

    suspend fun typeTextIntoFieldWithRetry(fieldHint: String, text: String): Pair<Boolean, String> {
        return retryForDynamicTree { backend.typeTextIntoFieldOnce(fieldHint, text) }
    }

    fun clearText(fieldHint: String = ""): Pair<Boolean, String> = backend.clearTextOnce(fieldHint)
    fun copyText(query: String = ""): Pair<Boolean, String> = backend.copyTextOnce(query)
    fun pasteText(fieldHint: String = ""): Pair<Boolean, String> = backend.pasteTextOnce(fieldHint)
    fun selectText(query: String = ""): Pair<Boolean, String> = backend.selectTextOnce(query)

    suspend fun focusElementWithRetry(query: String): Pair<Boolean, String> {
        return retryForDynamicTree { backend.focusElementOnce(query) }
    }

    fun pressEnter(): Pair<Boolean, String> = backend.pressEnterOnce()
    fun lockScreenGlobal(): Pair<Boolean, String> = backend.lockScreenGlobal()
    fun getActivePackageName(): String = backend.getActivePackageName()

    /**
     * Polls Accessibility state until [expectedPackageOrName] appears in foreground or [timeoutMs] expires.
     */
    suspend fun waitForForegroundOrUi(
        expectedPackageOrName: String,
        timeoutMs: Long = 4500L,
        pollIntervalMs: Long = 250L
    ): Pair<Boolean, ScreenContext?> {
        if (!backend.isConnected()) return false to null
        val needle = expectedPackageOrName.trim().lowercase()
        val deadline = System.currentTimeMillis() + timeoutMs.coerceAtLeast(300L)
        var latest: ScreenContext? = null
        while (System.currentTimeMillis() <= deadline) {
            latest = backend.extractScreenContext()
            if (latest != null && !latest.isEmpty) {
                if (needle.isBlank()) return true to latest
                val pkgMatch = latest.packageName.lowercase().contains(needle)
                val appMatch = latest.applicationName.lowercase().contains(needle)
                val uiMatch = latest.visibleText.any { it.lowercase().contains(needle) } ||
                    latest.interactiveElements.any { it.displayLabel.lowercase().contains(needle) }
                if (pkgMatch || appMatch || uiMatch) {
                    return true to latest
                }
            }
            delay(pollIntervalMs)
        }
        return false to latest
    }

    fun pressBack(): Pair<Boolean, String> =
        backend.performGlobal(AccessibilityService.GLOBAL_ACTION_BACK, "Navigate back")

    fun navigateHome(): Pair<Boolean, String> =
        backend.performGlobal(AccessibilityService.GLOBAL_ACTION_HOME, "Navigate home")

    fun openRecents(): Pair<Boolean, String> =
        backend.performGlobal(AccessibilityService.GLOBAL_ACTION_RECENTS, "Open recent apps")

    fun openNotifications(): Pair<Boolean, String> =
        backend.performGlobal(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS, "Open notifications")

    fun openQuickSettings(): Pair<Boolean, String> =
        backend.performGlobal(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS, "Open quick settings")

    fun openPowerDialog(): Pair<Boolean, String> =
        backend.performGlobal(AccessibilityService.GLOBAL_ACTION_POWER_DIALOG, "Open power dialog")

    fun inspectCurrentScreen(): String = backend.inspectCurrentScreen()

    fun extractScreenContext(): ScreenContext? = backend.extractScreenContext()

    fun getFreshOrCachedScreenContext(): ScreenContext? {
        val cached = HumeraAccessibilityService.latestScreenContext.value
        if (cached != null && !cached.isStale() && !cached.isEmpty) {
            return cached
        }
        return backend.extractScreenContext()
    }

    private suspend fun retryForDynamicTree(attemptBlock: () -> Pair<Boolean, String>): Pair<Boolean, String> {
        if (!backend.isConnected()) {
            return false to "Accessibility Service is disabled. Enable Humera Automation Engine in Android Settings."
        }
        var lastResult: Pair<Boolean, String> = false to "Accessibility action did not run."
        for (attempt in 1..maxElementRetries.coerceAtLeast(1)) {
            if (!backend.isConnected()) {
                return false to "Accessibility Service disconnected during execution."
            }
            lastResult = attemptBlock()
            if (lastResult.first) return lastResult
            if (attempt < maxElementRetries && retryDelayMs > 0L) {
                delay(retryDelayMs)
            }
        }
        return lastResult
    }
}
