package com.example.accessibility.controller

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.view.accessibility.AccessibilityNodeInfo
import com.example.accessibility.service.HumeraAccessibilityService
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
