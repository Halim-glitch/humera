package com.example.accessibility.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.pm.PackageManager
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.example.core.database.SensitiveDataGuard
import com.example.core.diagnostics.DiagnosticEventType
import com.example.core.diagnostics.HumeraDiagnosticsLogger
import com.example.domain.models.ElementBounds
import com.example.domain.models.InteractiveUiElement
import com.example.domain.models.ScreenContext
import com.example.domain.models.UiElementRole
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

        private val _latestScreenContext = MutableStateFlow<ScreenContext?>(null)
        val latestScreenContext: StateFlow<ScreenContext?> = _latestScreenContext.asStateFlow()

        @Volatile
        private var lastContextRefreshMs: Long = 0L

        private const val EVENT_REFRESH_THROTTLE_MS = 350L

        private val SENSITIVE_PACKAGE_HINTS = listOf(
            "keyguard", "biometric", "lockscreen", "credential", "authenticator", "password"
        )

        fun invalidateScreenContextCache(reason: String = "window_changed") {
            _latestScreenContext.value = null
            lastContextRefreshMs = 0L
            HumeraDiagnosticsLogger.log(
                DiagnosticEventType.ACCESSIBILITY_CONTEXT_EXTRACTED,
                "Screen context cache invalidated ($reason)"
            )
        }

        internal fun updateCachedScreenContextForTest(context: ScreenContext?) {
            _latestScreenContext.value = context
        }

        /**
         * Pure node-tree extractor separated from AccessibilityService lookup so both live service
         * and Robolectric tests run identical privacy-preserving extraction logic.
         */
        fun extractScreenContextFromNode(
            root: AccessibilityNodeInfo?,
            resolveAppName: (String) -> String = { it },
            maxNodes: Int = 80,
            nowMs: Long = System.currentTimeMillis(),
            isKeyboardVisible: Boolean = false,
            screenWidthPx: Int = 0,
            screenHeightPx: Int = 0
        ): ScreenContext {
            if (root == null) {
                return ScreenContext(
                    timestamp = nowMs,
                    isKeyboardVisible = isKeyboardVisible,
                    screenWidthPx = screenWidthPx,
                    screenHeightPx = screenHeightPx
                )
            }
            val pkg = root.packageName?.toString().orEmpty()
            val appName = if (pkg.isNotBlank()) resolveAppName(pkg) else ""
            if (SENSITIVE_PACKAGE_HINTS.any { pkg.lowercase().contains(it) }) {
                return ScreenContext(
                    packageName = pkg,
                    applicationName = appName,
                    screenTitle = "Protected Authentication Screen",
                    visibleText = listOf("Protected system authentication window (redacted)."),
                    timestamp = nowMs,
                    redactedSensitiveFields = true,
                    isKeyboardVisible = isKeyboardVisible,
                    screenWidthPx = screenWidthPx,
                    screenHeightPx = screenHeightPx,
                    contentHash = "protected_$pkg"
                )
            }

            val visibleText = LinkedHashSet<String>()
            val interactiveElements = mutableListOf<InteractiveUiElement>()
            val elementBounds = LinkedHashMap<String, ElementBounds>()
            val accessibilityActions = LinkedHashSet<String>()
            var redactedSensitive = false
            var screenTitle = ""
            var visitedCount = 0

            fun traverse(node: AccessibilityNodeInfo?) {
                if (node == null || visitedCount >= maxNodes) return
                visitedCount++

                if (isSensitiveNodeStatic(node)) {
                    redactedSensitive = true
                    return
                }

                val rawText = node.text?.toString()?.trim().orEmpty()
                val rawDesc = node.contentDescription?.toString()?.trim().orEmpty()
                val rawHint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    node.hintText?.toString()?.trim().orEmpty()
                } else ""
                val label = rawText.ifBlank { rawDesc }.ifBlank { rawHint }
                val viewId = node.viewIdResourceName.orEmpty()
                val className = node.className?.toString().orEmpty()

                if (label.isNotBlank()) {
                    val safeLabel = label.take(140)
                    visibleText.add(safeLabel)
                    if (screenTitle.isBlank() &&
                        !node.isEditable &&
                        safeLabel.length in 2..64 &&
                        (viewId.contains("title", ignoreCase = true) ||
                            viewId.contains("toolbar", ignoreCase = true) ||
                            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && node.isHeading))
                    ) {
                        screenTitle = safeLabel
                    }
                }

                val rect = Rect()
                node.getBoundsInScreen(rect)
                val bounds = ElementBounds(rect.left, rect.top, rect.right, rect.bottom)

                val nodeActions = extractActionLabels(node)
                accessibilityActions.addAll(nodeActions)

                val role = classifyElementRole(node, className, viewId, rawDesc)
                val isInteractive = node.isClickable || node.isEditable || node.isScrollable ||
                    node.isLongClickable || node.isCheckable
                if (isInteractive && (label.isNotBlank() || viewId.isNotBlank() || node.isEditable)) {
                    val element = InteractiveUiElement(
                        label = rawText.take(100),
                        contentDescription = rawDesc.take(100),
                        viewId = viewId,
                        className = className.substringAfterLast('.'),
                        isClickable = node.isClickable,
                        isEditable = node.isEditable,
                        isScrollable = node.isScrollable,
                        isFocused = node.isFocused,
                        isSelected = node.isSelected,
                        bounds = bounds,
                        actions = nodeActions,
                        role = role,
                        hintText = rawHint.take(100),
                        isCheckable = node.isCheckable,
                        isChecked = node.isChecked,
                        isLongClickable = node.isLongClickable
                    )
                    interactiveElements.add(element)
                    val key = element.displayLabel.ifBlank { "node_$visitedCount" }
                    if (!elementBounds.containsKey(key)) {
                        elementBounds[key] = bounds
                    }
                }

                for (i in 0 until node.childCount) {
                    if (visitedCount >= maxNodes) break
                    traverse(node.getChild(i))
                }
            }

            traverse(root)

            if (screenTitle.isBlank()) {
                screenTitle = visibleText.firstOrNull { it.length in 2..56 }.orEmpty()
            }

            val prelim = ScreenContext(
                packageName = pkg,
                applicationName = appName,
                screenTitle = screenTitle,
                visibleText = visibleText.toList(),
                interactiveElements = interactiveElements,
                elementBounds = elementBounds,
                accessibilityActions = accessibilityActions.toList(),
                timestamp = nowMs,
                redactedSensitiveFields = redactedSensitive,
                isKeyboardVisible = isKeyboardVisible,
                screenWidthPx = screenWidthPx,
                screenHeightPx = screenHeightPx
            )
            return prelim.copy(contentHash = prelim.computeFingerprint())
        }

        fun classifyElementRole(
            node: AccessibilityNodeInfo,
            className: String,
            viewId: String,
            contentDesc: String
        ): UiElementRole {
            val lowerClass = className.lowercase()
            val lowerId = viewId.lowercase()
            val lowerDesc = contentDesc.lowercase()
            return when {
                node.isEditable || lowerClass.contains("edittext") || lowerClass.contains("textfield") ->
                    UiElementRole.TEXT_FIELD
                node.isCheckable || lowerClass.contains("checkbox") || lowerClass.contains("switch") ||
                    lowerClass.contains("radiobutton") -> UiElementRole.CHECKBOX
                lowerClass.contains("tab") || lowerId.contains("tab") -> UiElementRole.TAB
                lowerClass.contains("dialog") || lowerId.contains("dialog") -> UiElementRole.DIALOG
                lowerClass.contains("menu") || lowerId.contains("menu") || lowerDesc.contains("more options") ->
                    UiElementRole.MENU
                lowerClass.contains("recyclerview") || lowerClass.contains("listview") -> UiElementRole.LIST
                lowerClass.contains("button") || lowerId.contains("btn") || lowerId.contains("button") ->
                    UiElementRole.BUTTON
                lowerClass.contains("imagebutton") || lowerClass.contains("imageview") -> UiElementRole.ICON
                lowerDesc.contains("http") || lowerId.contains("link") -> UiElementRole.LINK
                node.isScrollable -> UiElementRole.SCROLLABLE
                node.isClickable -> UiElementRole.BUTTON
                else -> UiElementRole.CONTROL
            }
        }

        fun isSensitiveNodeStatic(node: AccessibilityNodeInfo?): Boolean {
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

        private fun extractActionLabels(node: AccessibilityNodeInfo): List<String> {
            val actions = LinkedHashSet<String>()
            if (node.isClickable) actions.add("CLICK")
            if (node.isLongClickable) actions.add("LONG_CLICK")
            if (node.isEditable) actions.add("SET_TEXT")
            if (node.isScrollable) actions.add("SCROLL")
            node.actionList?.forEach { action ->
                when (action.id) {
                    AccessibilityNodeInfo.ACTION_CLICK -> actions.add("CLICK")
                    AccessibilityNodeInfo.ACTION_LONG_CLICK -> actions.add("LONG_CLICK")
                    AccessibilityNodeInfo.ACTION_SET_TEXT -> actions.add("SET_TEXT")
                    AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> actions.add("SCROLL_FORWARD")
                    AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> actions.add("SCROLL_BACKWARD")
                    AccessibilityNodeInfo.ACTION_FOCUS -> actions.add("FOCUS")
                }
            }
            return actions.toList()
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _isServiceConnected.value = true
        extractScreenContext()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString()
        val previousPkg = _activePackageName.value
        if (!pkg.isNullOrBlank()) {
            _activePackageName.value = pkg
        }
        val eventType = event?.eventType ?: return
        val windowChanged = eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED ||
            (!pkg.isNullOrBlank() && pkg != previousPkg)

        if (windowChanged) {
            _latestScreenContext.value = null
            lastContextRefreshMs = 0L
            extractScreenContext()
        } else if (eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            val now = System.currentTimeMillis()
            if (now - lastContextRefreshMs >= EVENT_REFRESH_THROTTLE_MS) {
                extractScreenContext()
            }
        }
    }

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        instance = null
        _isServiceConnected.value = false
        _latestScreenContext.value = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        _isServiceConnected.value = false
        _latestScreenContext.value = null
        super.onDestroy()
    }

    fun isSensitiveNode(node: AccessibilityNodeInfo?): Boolean = isSensitiveNodeStatic(node)

    private fun resolveApplicationName(packageName: String): String {
        if (packageName.isBlank()) return ""
        return try {
            val appInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getApplicationInfo(packageName, 0)
            }
            packageManager.getApplicationLabel(appInfo).toString().ifBlank { packageName }
        } catch (_: Exception) {
            packageName
        }
    }

    fun isSoftKeyboardVisible(): Boolean {
        return try {
            windows?.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD } == true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Layer A: Extracts a privacy-filtered structured [ScreenContext] from the active window tree,
     * updates the live cache, and logs non-sensitive metadata to diagnostics.
     */
    fun extractScreenContext(maxNodes: Int = 80): ScreenContext {
        val root = rootInActiveWindow
        val now = System.currentTimeMillis()
        val dm = resources?.displayMetrics
        val extracted = extractScreenContextFromNode(
            root = root,
            resolveAppName = ::resolveApplicationName,
            maxNodes = maxNodes,
            nowMs = now,
            isKeyboardVisible = isSoftKeyboardVisible(),
            screenWidthPx = dm?.widthPixels ?: 0,
            screenHeightPx = dm?.heightPixels ?: 0
        )
        _latestScreenContext.value = extracted
        lastContextRefreshMs = now
        if (extracted.packageName.isNotBlank()) {
            _activePackageName.value = extracted.packageName
        }
        HumeraDiagnosticsLogger.log(
            type = DiagnosticEventType.ACCESSIBILITY_CONTEXT_EXTRACTED,
            message = "Extracted screen context",
            metadata = mapOf(
                "package" to extracted.packageName.ifBlank { "none" },
                "textCount" to extracted.visibleText.size.toString(),
                "interactiveCount" to extracted.interactiveElements.size.toString(),
                "keyboard" to extracted.isKeyboardVisible.toString(),
                "redacted" to extracted.redactedSensitiveFields.toString()
            )
        )
        return extracted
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

    fun findNodeByQueryWithSynonyms(queries: List<String>): AccessibilityNodeInfo? {
        for (query in queries) {
            val clean = query.trim()
            if (clean.isEmpty()) continue
            val match = findNodeByQuery(clean)
            if (match != null) return match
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

    fun clearTextOnNode(node: AccessibilityNodeInfo): Boolean {
        if (isSensitiveNode(node) || !node.isEnabled || !node.isEditable) return false
        if (!node.isFocused) {
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        }
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    fun copyTextFromNode(node: AccessibilityNodeInfo): Boolean {
        if (isSensitiveNode(node) || !node.isEnabled) return false
        return node.performAction(AccessibilityNodeInfo.ACTION_COPY)
    }

    fun pasteTextIntoNode(node: AccessibilityNodeInfo): Boolean {
        if (isSensitiveNode(node) || !node.isEnabled || !node.isEditable) return false
        if (!node.isFocused) {
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
    }

    fun selectTextOnNode(node: AccessibilityNodeInfo, start: Int = 0, end: Int = -1): Boolean {
        if (isSensitiveNode(node) || !node.isEnabled) return false
        val textLen = node.text?.length ?: 0
        val safeEnd = if (end < 0) textLen else end.coerceIn(0, textLen)
        val safeStart = start.coerceIn(0, safeEnd)
        val args = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, safeStart)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, safeEnd)
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, args)
    }

    fun focusNode(node: AccessibilityNodeInfo): Boolean {
        if (isSensitiveNode(node) || !node.isEnabled) return false
        val focused = node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val clicked = if (!focused) node.performAction(AccessibilityNodeInfo.ACTION_CLICK) else true
        return focused || clicked
    }

    fun pressEnterOnNode(node: AccessibilityNodeInfo?): Boolean {
        val target = node ?: findEditableNode() ?: return false
        if (isSensitiveNode(target) || !target.isEnabled) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val imeAction = AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER
            if (target.actionList.any { it.id == imeAction.id }) {
                if (target.performAction(imeAction.id)) return true
            }
        }
        val submitNode = findNodeByQueryWithSynonyms(listOf("Send", "Search", "Go", "Done", "Submit"))
        return submitNode?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
    }

    /**
     * Supported Android lock screen via Accessibility Service (API 28+).
     * Never bypasses security or simulates hidden APIs.
     */
    fun performLockScreenAction(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
        } else {
            false
        }
    }

    /** Produces a privacy-filtered summary of visible accessible UI nodes (omits passwords, OTPs, lock screens). */
    fun buildSafeHierarchySummary(maxNodes: Int = 40): String {
        val context = extractScreenContext(maxNodes = maxNodes)
        if (context.isEmpty) return "No active accessible window."
        return context.toPromptSummary(maxVisibleLines = maxNodes, maxControls = maxNodes)
    }
}
