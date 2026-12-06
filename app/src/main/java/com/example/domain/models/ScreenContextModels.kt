package com.example.domain.models

/**
 * Bounding box coordinates in screen pixels for an accessible or visual UI element.
 */
data class ElementBounds(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val centerX: Float get() = left + width / 2f
    val centerY: Float get() = top + height / 2f
    val isValid: Boolean get() = width > 0 && height > 0 && left >= 0 && top >= 0
    fun toCompactString(): String = "[$left,$top,$right,$bottom]"
}

enum class UiElementRole(val label: String) {
    BUTTON("Button"),
    TEXT_FIELD("Input"),
    MENU("Menu"),
    TAB("Tab"),
    LINK("Link"),
    DIALOG("Dialog"),
    LIST("List"),
    CHECKBOX("Checkbox"),
    SCROLLABLE("Scrollable"),
    ICON("Icon"),
    CONTROL("Control")
}

/**
 * Structured representation of an interactive (clickable/editable/scrollable/checkable) non-sensitive UI node.
 */
data class InteractiveUiElement(
    val label: String,
    val contentDescription: String = "",
    val viewId: String = "",
    val className: String = "",
    val isClickable: Boolean = false,
    val isEditable: Boolean = false,
    val isScrollable: Boolean = false,
    val isFocused: Boolean = false,
    val isSelected: Boolean = false,
    val bounds: ElementBounds = ElementBounds(0, 0, 0, 0),
    val actions: List<String> = emptyList(),
    val role: UiElementRole = UiElementRole.CONTROL,
    val hintText: String = "",
    val isCheckable: Boolean = false,
    val isChecked: Boolean = false,
    val isLongClickable: Boolean = false
) {
    val displayLabel: String
        get() = label.ifBlank { contentDescription }
            .ifBlank { hintText }
            .ifBlank { viewId.substringAfterLast('/') }
}

/**
 * Layer B visual UI element detected from a MediaProjection screenshot via a multimodal AI model.
 * Normalized coordinates use [0..1000] scale and are mapped to real screen pixels against current dimensions.
 */
data class VisualUiElement(
    val label: String,
    val role: UiElementRole = UiElementRole.BUTTON,
    val visualHint: String = "",
    val normalizedLeft: Int = 0,
    val normalizedTop: Int = 0,
    val normalizedRight: Int = 0,
    val normalizedBottom: Int = 0,
    val pixelBounds: ElementBounds = ElementBounds(0, 0, 0, 0),
    val confidence: Float = 0.75f
) {
    val hasValidNormalizedBox: Boolean
        get() = normalizedRight > normalizedLeft &&
            normalizedBottom > normalizedTop &&
            normalizedLeft in 0..1000 &&
            normalizedTop in 0..1000 &&
            normalizedRight in 1..1000 &&
            normalizedBottom in 1..1000
}

/**
 * Layer A — Accessibility-first structured understanding of the currently active Android screen.
 * Automatically excludes password fields, OTPs, lock screens, and sensitive inputs.
 */
data class ScreenContext(
    val packageName: String = "",
    val applicationName: String = "",
    val screenTitle: String = "",
    val visibleText: List<String> = emptyList(),
    val interactiveElements: List<InteractiveUiElement> = emptyList(),
    val elementBounds: Map<String, ElementBounds> = emptyMap(),
    val accessibilityActions: List<String> = emptyList(),
    val timestamp: Long = System.currentTimeMillis(),
    val redactedSensitiveFields: Boolean = false,
    val isKeyboardVisible: Boolean = false,
    val screenWidthPx: Int = 0,
    val screenHeightPx: Int = 0,
    val contentHash: String = ""
) {
    val isEmpty: Boolean
        get() = packageName.isBlank() && visibleText.isEmpty() && interactiveElements.isEmpty()

    val editableElements: List<InteractiveUiElement>
        get() = interactiveElements.filter { it.isEditable }

    fun isStale(nowMs: Long = System.currentTimeMillis(), maxAgeMs: Long = 15_000L): Boolean {
        return (nowMs - timestamp) > maxAgeMs
    }

    fun computeFingerprint(): String {
        if (contentHash.isNotBlank()) return contentHash
        val key = buildString {
            append(packageName).append('|')
            append(screenTitle).append('|')
            append(isKeyboardVisible).append('|')
            visibleText.take(20).forEach { append(it.take(40)).append(';') }
            interactiveElements.take(20).forEach {
                append(it.displayLabel.take(30))
                    .append(':')
                    .append(it.isSelected)
                    .append(':')
                    .append(it.isChecked)
                    .append(';')
            }
        }
        return key.hashCode().toString(16)
    }

    fun toPromptSummary(maxVisibleLines: Int = 25, maxControls: Int = 25): String = buildString {
        val appLabel = applicationName.ifBlank { packageName.ifBlank { "Unknown App" } }
        appendLine("Active App: $appLabel ($packageName)")
        if (screenTitle.isNotBlank()) appendLine("Screen Title: $screenTitle")
        if (screenWidthPx > 0 && screenHeightPx > 0) appendLine("Screen Size: ${screenWidthPx}x${screenHeightPx}")
        appendLine("Keyboard Visible: $isKeyboardVisible")
        if (redactedSensitiveFields) appendLine("Privacy Notice: Sensitive/password fields were redacted.")
        if (visibleText.isNotEmpty()) {
            appendLine("Visible Text:")
            visibleText.take(maxVisibleLines).forEach { line ->
                appendLine("- ${line.take(120)}")
            }
        }
        if (interactiveElements.isNotEmpty()) {
            appendLine("Interactive Controls:")
            interactiveElements.take(maxControls).forEach { elem ->
                val roleLabel = if (elem.role != UiElementRole.CONTROL) {
                    elem.role.label
                } else when {
                    elem.isEditable -> "Input"
                    elem.isClickable -> "Button"
                    elem.isScrollable -> "Scrollable"
                    else -> "Control"
                }
                val stateFlags = buildList {
                    if (elem.isFocused) add("focused")
                    if (elem.isSelected) add("selected")
                    if (elem.isCheckable) add(if (elem.isChecked) "checked" else "unchecked")
                }.joinToString(",")
                val flagSuffix = if (stateFlags.isNotBlank()) " ($stateFlags)" else ""
                appendLine("- [$roleLabel] ${elem.displayLabel.take(80)}$flagSuffix @ ${elem.bounds.toCompactString()} actions=${elem.actions.joinToString("/")}")
            }
        }
    }.trim()
}

/**
 * Layer C — Fused real-time screen snapshot combining Accessibility UI Tree, Visual AI Analysis,
 * active app state, previous action outcome, and freshness verification.
 */
data class FusedScreenSnapshot(
    val timestampMs: Long = System.currentTimeMillis(),
    val packageName: String = "",
    val applicationName: String = "",
    val screenTitle: String = "",
    val screenWidthPx: Int = 0,
    val screenHeightPx: Int = 0,
    val accessibilityContext: ScreenContext? = null,
    val visualAnalysis: ScreenAnalysisResult? = null,
    val visualElements: List<VisualUiElement> = emptyList(),
    val previousActionLabel: String = "",
    val previousActionResult: String = "",
    val frameHash: Long = 0L,
    val isProtectedWindow: Boolean = false,
    val uiStateSummary: String = ""
) {
    val isEmpty: Boolean
        get() = (accessibilityContext == null || accessibilityContext.isEmpty) &&
            visualAnalysis == null &&
            visualElements.isEmpty()

    fun isStale(nowMs: Long = System.currentTimeMillis(), maxAgeMs: Long = 10_000L): Boolean {
        return (nowMs - timestampMs) > maxAgeMs
    }

    fun ageMs(nowMs: Long = System.currentTimeMillis()): Long = (nowMs - timestampMs).coerceAtLeast(0L)

    fun toUnifiedPromptContext(): String = buildString {
        appendLine("Active App: ${applicationName.ifBlank { packageName.ifBlank { "Unknown" } }} ($packageName)")
        if (screenTitle.isNotBlank()) appendLine("Screen Title: $screenTitle")
        if (uiStateSummary.isNotBlank()) appendLine("UI State: $uiStateSummary")
        if (isProtectedWindow) appendLine("Security: Protected/FLAG_SECURE content detected and respected.")
        if (previousActionLabel.isNotBlank()) {
            appendLine("Previous Action: $previousActionLabel -> $previousActionResult")
        }
        accessibilityContext?.takeUnless { it.isEmpty }?.let {
            appendLine("--- Layer A (Accessibility UI Tree) ---")
            appendLine(it.toPromptSummary(maxVisibleLines = 22, maxControls = 22))
        }
        visualAnalysis?.let {
            appendLine("--- Layer B (Visual Screen Analysis) ---")
            appendLine("Summary: ${it.summary}")
            if (it.visibleElements.isNotEmpty()) {
                appendLine("Visual Labels: ${it.visibleElements.take(15).joinToString(", ")}")
            }
            if (it.suggestedAction.isNotBlank()) {
                appendLine("Visual Suggestion: ${it.suggestedAction}")
            }
        }
        if (visualElements.isNotEmpty()) {
            appendLine("Mapped Visual Elements:")
            visualElements.take(12).forEach { ve ->
                appendLine("- [${ve.role.label}] ${ve.label} (${ve.visualHint}) @ ${ve.pixelBounds.toCompactString()}")
            }
        }
    }.trim()
}

/**
 * End-to-end stage latency metrics for real-time voice -> plan -> vision -> action -> verify performance tracking.
 */
data class AutomationLatencyMetrics(
    val speechRecognitionMs: Long? = null,
    val intentParsingMs: Long? = null,
    val screenCaptureMs: Long? = null,
    val accessibilityExtractionMs: Long? = null,
    val visionAnalysisMs: Long? = null,
    val elementMatchingMs: Long? = null,
    val actionExecutionMs: Long? = null,
    val verificationMs: Long? = null,
    val totalTaskCompletionMs: Long? = null,
    val recordedAtMs: Long = System.currentTimeMillis()
)

enum class UnlockResumeState(val label: String) {
    NONE("No pending unlock task"),
    WAITING_FOR_USER_AUTH("Waiting for Android keyguard unlock"),
    RESUMED("Unlocked — resuming task"),
    CANCELLED("Unlock cancelled by user"),
    EXPIRED("Unlock request expired")
}

data class PendingUnlockTask(
    val id: String,
    val commandText: String,
    val createdAtMs: Long = System.currentTimeMillis(),
    val expiresAtMs: Long = createdAtMs + 60_000L,
    val state: UnlockResumeState = UnlockResumeState.WAITING_FOR_USER_AUTH,
    val speakReply: Boolean = true
) {
    fun isExpired(nowMs: Long = System.currentTimeMillis()): Boolean = nowMs > expiresAtMs
}

enum class ScreenVisionState(val label: String) {
    OFF("OFF"),
    ACTIVE("ACTIVE"),
    PAUSED("PAUSED")
}

/**
 * Truthful real-time status of System B (MediaProjection visual screen understanding).
 */
data class ScreenVisionStatus(
    val state: ScreenVisionState = ScreenVisionState.OFF,
    val capturedAppLabel: String = "Not sharing",
    val lastFrameAtMs: Long? = null,
    val captureError: String? = null,
    val isLiveSessionEnabled: Boolean = false,
    val singleAppMode: Boolean = false,
    val resolutionLabel: String = "",
    val framesCapturedCount: Int = 0,
    val adaptiveIntervalMs: Long = 2500L,
    val skippedIdenticalFramesCount: Int = 0
)
