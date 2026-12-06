package com.example.accessibility.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.example.core.database.SensitiveDataGuard
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class HumeraAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: HumeraAccessibilityService? = null
            private set

        private val _isServiceConnected = MutableStateFlow(false)
        val isServiceConnected: StateFlow<Boolean> = _isServiceConnected.asStateFlow()

        private val _activePackageName = MutableStateFlow("")
        val activePackageName: StateFlow<String> = _activePackageName.asStateFlow()

        private val SENSITIVE_PACKAGE_HINTS = listOf(
            "keyguard", "biometric", "lockscreen", "credential", "authenticator"
        )
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _isServiceConnected.value = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString()
        if (!pkg.isNullOrBlank()) {
            _activePackageName.value = pkg
        }
    }

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        instance = null
        _isServiceConnected.value = false
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        _isServiceConnected.value = false
        super.onDestroy()
    }

    fun isSensitiveNode(node: AccessibilityNodeInfo?): Boolean {
        if (node == null) return true
        if (node.isPassword) return true

        val inputVariation = node.inputType and InputType.TYPE_MASK_VARIATION
        val isPasswordInputType = inputVariation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
            inputVariation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
            inputVariation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
            inputVariation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
        if (isPasswordInputType) return true

        val pkg = node.packageName?.toString().orEmpty().lowercase()
        if (SENSITIVE_PACKAGE_HINTS.any { pkg.contains(it) }) return true

        val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            node.hintText?.toString().orEmpty()
        } else ""
        val combinedMeta = listOf(
            node.text?.toString().orEmpty(),
            node.contentDescription?.toString().orEmpty(),
            node.viewIdResourceName.orEmpty(),
            hint
        ).joinToString(" ")
        return SensitiveDataGuard.containsSensitiveSecret(combinedMeta)
    }

    fun performSwipeGesture(startX: Float, startY: Float, endX: Float, endY: Float, durationMs: Long = 320L): Boolean {
        val path = Path().apply {
            moveTo(startX, startY)
            lineTo(endX, endY)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    fun performTapGesture(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 60L))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    fun findNodeByQuery(query: String): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        if (isSensitiveNode(root)) return null

        val byText = root.findAccessibilityNodeInfosByText(query)
        val safeMatch = byText.firstOrNull { !isSensitiveNode(it) && it.isVisibleToUser && it.isEnabled }
        if (safeMatch != null) return safeMatch
        return searchNodeRecursively(root, query.lowercase())
    }

    private fun searchNodeRecursively(node: AccessibilityNodeInfo?, queryLower: String): AccessibilityNodeInfo? {
        if (node == null || isSensitiveNode(node)) return null
        val text = node.text?.toString().orEmpty().lowercase()
        val desc = node.contentDescription?.toString().orEmpty().lowercase()
        val viewId = node.viewIdResourceName.orEmpty().lowercase()
        if (node.isVisibleToUser && node.isEnabled &&
            (text.contains(queryLower) || desc.contains(queryLower) || viewId.contains(queryLower))
        ) {
            return node
        }
        for (i in 0 until node.childCount) {
            val found = searchNodeRecursively(node.getChild(i), queryLower)
            if (found != null) return found
        }
        return null
    }

    fun findFirstScrollableNode(): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        return findScrollableRecursive(root)
    }

    private fun findScrollableRecursive(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null || isSensitiveNode(node)) return null
        if (node.isScrollable && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            val found = findScrollableRecursive(node.getChild(i))
            if (found != null) return found
        }
        return null
    }

    fun findEditableNode(fieldHint: String = ""): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        val hintLower = fieldHint.trim().lowercase()

        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && focused.isEditable && focused.isEnabled && !isSensitiveNode(focused)) {
            if (hintLower.isEmpty() || matchesEditableHint(focused, hintLower)) {
                return focused
            }
        }
        val matchedByHint = if (hintLower.isNotEmpty()) findEditableRecursive(root, hintLower) else null
        return matchedByHint ?: findEditableRecursive(root, "")
    }

    private fun matchesEditableHint(node: AccessibilityNodeInfo, hintLower: String): Boolean {
        val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) node.hintText?.toString().orEmpty() else ""
        val meta = listOf(
            node.text?.toString().orEmpty(),
            node.contentDescription?.toString().orEmpty(),
            node.viewIdResourceName.orEmpty(),
            hint
        ).joinToString(" ").lowercase()
        return meta.contains(hintLower)
    }

    private fun findEditableRecursive(node: AccessibilityNodeInfo?, hintLower: String): AccessibilityNodeInfo? {
        if (node == null || isSensitiveNode(node)) return null
        if (node.isEditable && node.isEnabled && node.isVisibleToUser) {
            if (hintLower.isEmpty() || matchesEditableHint(node, hintLower)) return node
        }
        for (i in 0 until node.childCount) {
            val found = findEditableRecursive(node.getChild(i), hintLower)
            if (found != null) return found
        }
        return null
    }

    fun setTextOnNode(node: AccessibilityNodeInfo, text: String): Boolean {
        if (isSensitiveNode(node) || !node.isEnabled || !node.isEditable) return false
        if (SensitiveDataGuard.containsSensitiveSecret(text)) return false
        if (!node.isFocused) {
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val applied = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (!applied) return false
        node.refresh()
        val currentText = node.text?.toString().orEmpty()
        return currentText.contains(text, ignoreCase = true) || applied
    }

    /** Produces a privacy-filtered summary of visible accessible UI nodes (omits passwords, OTPs, lock screens). */
    fun buildSafeHierarchySummary(maxNodes: Int = 35): String {
        val root = rootInActiveWindow ?: return "No active accessible window."
        val pkg = root.packageName?.toString().orEmpty()
        if (SENSITIVE_PACKAGE_HINTS.any { pkg.lowercase().contains(it) }) {
            return "Protected system authentication window (redacted)."
        }
        val items = mutableListOf<String>()
        collectSafeLabels(root, items, maxNodes)
        return buildString {
            if (pkg.isNotBlank()) append("Package: $pkg\n")
            if (items.isEmpty()) {
                append("No readable non-sensitive UI labels found.")
            } else {
                append(items.joinToString("\n"))
            }
        }
    }

    private fun collectSafeLabels(
        node: AccessibilityNodeInfo?,
        output: MutableList<String>,
        maxNodes: Int
    ) {
        if (node == null || output.size >= maxNodes) return
        if (isSensitiveNode(node)) return

        val rawText = node.text?.toString()?.trim().orEmpty()
        val rawDesc = node.contentDescription?.toString()?.trim().orEmpty()
        val label = rawText.ifBlank { rawDesc }

        if (label.isNotBlank()) {
            val roleTag = when {
                node.isEditable -> "[Input]"
                node.isClickable -> "[Button]"
                node.isScrollable -> "[Scrollable]"
                else -> "[Text]"
            }
            output.add("$roleTag ${label.take(80)}")
        }
        for (i in 0 until node.childCount) {
            if (output.size >= maxNodes) break
            collectSafeLabels(node.getChild(i), output, maxNodes)
        }
    }
}
