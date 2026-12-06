package com.example.domain.models

/**
 * Bounding box coordinates in screen pixels for an accessible UI element.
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
    fun toCompactString(): String = "[$left,$top,$right,$bottom]"
}

/**
 * Structured representation of an interactive (clickable/editable/scrollable) non-sensitive UI node.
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
    val actions: List<String> = emptyList()
) {
    val displayLabel: String
        get() = label.ifBlank { contentDescription }.ifBlank { viewId.substringAfterLast('/') }
}

/**
 * System A — Accessibility-first structured understanding of the currently active Android screen.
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
    val redactedSensitiveFields: Boolean = false
) {
    val isEmpty: Boolean
        get() = packageName.isBlank() && visibleText.isEmpty() && interactiveElements.isEmpty()

    fun isStale(nowMs: Long = System.currentTimeMillis(), maxAgeMs: Long = 15_000L): Boolean {
        return (nowMs - timestamp) > maxAgeMs
    }

    fun toPromptSummary(maxVisibleLines: Int = 25, maxControls: Int = 25): String = buildString {
        val appLabel = applicationName.ifBlank { packageName.ifBlank { "Unknown App" } }
        appendLine("Active App: $appLabel ($packageName)")
        if (screenTitle.isNotBlank()) appendLine("Screen Title: $screenTitle")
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
                val role = when {
                    elem.isEditable -> "Input"
                    elem.isClickable -> "Button"
                    elem.isScrollable -> "Scrollable"
                    else -> "Control"
                }
                val stateFlags = buildList {
                    if (elem.isFocused) add("focused")
                    if (elem.isSelected) add("selected")
                }.joinToString(",")
                val flagSuffix = if (stateFlags.isNotBlank()) " ($stateFlags)" else ""
                appendLine("- [$role] ${elem.displayLabel.take(80)}$flagSuffix @ ${elem.bounds.toCompactString()} actions=${elem.actions.joinToString("/")}")
            }
        }
    }.trim()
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
    val framesCapturedCount: Int = 0
)
