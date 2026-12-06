package com.example.accessibility.controller

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.view.accessibility.AccessibilityNodeInfo
import com.example.accessibility.service.HumeraAccessibilityService

class AccessibilityController(private val context: Context) {

    private fun requireService(): HumeraAccessibilityService? = HumeraAccessibilityService.instance

    fun isConnected(): Boolean = HumeraAccessibilityService.isServiceConnected.value

    fun clickElement(query: String): Pair<Boolean, String> {
        val service = requireService()
            ?: return false to "Accessibility Service is disabled. Enable Humera Automation Engine in Android Settings."
        val node = service.findNodeByQuery(query)
            ?: return false to "Could not find accessible element \"$query\" on screen."
        var clickable: AccessibilityNodeInfo? = node
        while (clickable != null && !clickable.isClickable) {
            clickable = clickable.parent
        }
        val target = clickable ?: node
        val ok = target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        return ok to if (ok) "Clicked \"$query\"." else "Unable to click \"$query\"."
    }

    fun longClickElement(query: String): Pair<Boolean, String> {
        val service = requireService()
            ?: return false to "Accessibility Service is disabled."
        val node = service.findNodeByQuery(query)
            ?: return false to "Element \"$query\" not found."
        val ok = node.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)
        return ok to if (ok) "Long-pressed \"$query\"." else "Unable to long-press \"$query\"."
    }

    fun scrollDown(): Pair<Boolean, String> {
        val service = requireService()
            ?: return false to "Accessibility Service is disabled. Enable it in Settings to scroll."
        val scrollable = service.findFirstScrollableNode()
        val ok = if (scrollable != null) {
            scrollable.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
        } else {
            val dm = context.resources.displayMetrics
            service.performSwipeGesture(
                dm.widthPixels * 0.5f,
                dm.heightPixels * 0.72f,
                dm.widthPixels * 0.5f,
                dm.heightPixels * 0.28f
            )
        }
        return ok to if (ok) "Scrolled down." else "No scrollable region responded."
    }

    fun scrollUp(): Pair<Boolean, String> {
        val service = requireService()
            ?: return false to "Accessibility Service is disabled. Enable it in Settings to scroll."
        val scrollable = service.findFirstScrollableNode()
        val ok = if (scrollable != null) {
            scrollable.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
        } else {
            val dm = context.resources.displayMetrics
            service.performSwipeGesture(
                dm.widthPixels * 0.5f,
                dm.heightPixels * 0.28f,
                dm.widthPixels * 0.5f,
                dm.heightPixels * 0.72f
            )
        }
        return ok to if (ok) "Scrolled up." else "No scrollable region responded."
    }

    fun swipeLeft(): Pair<Boolean, String> {
        val service = requireService() ?: return false to "Accessibility Service is disabled."
        val dm = context.resources.displayMetrics
        val ok = service.performSwipeGesture(dm.widthPixels * 0.8f, dm.heightPixels * 0.5f, dm.widthPixels * 0.2f, dm.heightPixels * 0.5f)
        return ok to if (ok) "Swiped left." else "Swipe gesture failed."
    }

    fun swipeRight(): Pair<Boolean, String> {
        val service = requireService() ?: return false to "Accessibility Service is disabled."
        val dm = context.resources.displayMetrics
        val ok = service.performSwipeGesture(dm.widthPixels * 0.2f, dm.heightPixels * 0.5f, dm.widthPixels * 0.8f, dm.heightPixels * 0.5f)
        return ok to if (ok) "Swiped right." else "Swipe gesture failed."
    }

    fun typeText(text: String): Pair<Boolean, String> {
        val service = requireService()
            ?: return false to "Accessibility Service is disabled."
        val editable = service.findEditableNode()
            ?: return false to "No editable non-password input field is currently focused or visible."
        val ok = service.setTextOnNode(editable, text)
        return ok to if (ok) "Entered text into active field." else "Unable to enter text in this field."
    }

    fun pressBack(): Pair<Boolean, String> {
        val service = requireService() ?: return false to "Accessibility Service is disabled."
        val ok = service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
        return ok to if (ok) "Navigated back." else "Back action failed."
    }

    fun navigateHome(): Pair<Boolean, String> {
        val service = requireService() ?: return false to "Accessibility Service is disabled."
        val ok = service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
        return ok to if (ok) "Navigated to Home screen." else "Home action failed."
    }

    fun openRecents(): Pair<Boolean, String> {
        val service = requireService() ?: return false to "Accessibility Service is disabled."
        val ok = service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)
        return ok to if (ok) "Opened Recent Apps." else "Recents action failed."
    }

    fun openNotifications(): Pair<Boolean, String> {
        val service = requireService() ?: return false to "Accessibility Service is disabled."
        val ok = service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
        return ok to if (ok) "Opened notification shade." else "Notifications shade action failed."
    }

    fun openQuickSettings(): Pair<Boolean, String> {
        val service = requireService() ?: return false to "Accessibility Service is disabled."
        val ok = service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS)
        return ok to if (ok) "Opened Quick Settings." else "Quick Settings action failed."
    }

    fun inspectCurrentScreen(): String {
        val service = requireService() ?: return ""
        return service.buildSafeHierarchySummary()
    }
}
