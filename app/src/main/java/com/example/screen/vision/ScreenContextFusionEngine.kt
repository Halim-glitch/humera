package com.example.screen.vision

import android.graphics.Bitmap
import android.graphics.Color
import com.example.core.diagnostics.DiagnosticEventType
import com.example.core.diagnostics.HumeraDiagnosticsLogger
import com.example.domain.models.ElementBounds
import com.example.domain.models.FusedScreenSnapshot
import com.example.domain.models.InteractiveUiElement
import com.example.domain.models.ScreenAnalysisResult
import com.example.domain.models.ScreenContext
import com.example.domain.models.UiElementRole
import com.example.domain.models.VisualUiElement
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import kotlin.math.abs

enum class ElementMatchSource {
    ACCESSIBILITY_SEMANTIC,
    VISUAL_COORDINATE
}

data class MatchedUiTarget(
    val source: ElementMatchSource,
    val displayLabel: String,
    val role: UiElementRole,
    val bounds: ElementBounds,
    val confidence: Float,
    val accessibilityElement: InteractiveUiElement? = null,
    val visualElement: VisualUiElement? = null,
    val matchReason: String = ""
)

data class ActionVerificationResult(
    val verified: Boolean,
    val screenChanged: Boolean,
    val reason: String
)

/**
 * Prevents duplicate execution of side-effectful submissions (e.g., sending the exact same message
 * twice in the same app within a short window during retries or recovery loops).
 */
class DuplicateSubmissionGuard(
    private val windowMs: Long = 20_000L
) {
    private val recentFingerprints = LinkedHashMap<String, Long>()

    @Synchronized
    fun buildFingerprint(packageName: String, actionType: String, payload: String): String {
        val normPkg = packageName.trim().lowercase(Locale.ROOT)
        val normType = actionType.trim().lowercase(Locale.ROOT)
        val normPayload = payload.trim().lowercase(Locale.ROOT).replace(Regex("\\s+"), " ")
        return "$normPkg|$normType|$normPayload"
    }

    @Synchronized
    fun isDuplicate(fingerprint: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        pruneExpired(nowMs)
        val ts = recentFingerprints[fingerprint] ?: return false
        return (nowMs - ts) <= windowMs
    }

    @Synchronized
    fun recordCommitted(fingerprint: String, nowMs: Long = System.currentTimeMillis()) {
        pruneExpired(nowMs)
        recentFingerprints[fingerprint] = nowMs
    }

    @Synchronized
    fun clear() {
        recentFingerprints.clear()
    }

    private fun pruneExpired(nowMs: Long) {
        val iter = recentFingerprints.entries.iterator()
        while (iter.hasNext()) {
            if ((nowMs - iter.next().value) > windowMs) {
                iter.remove()
            }
        }
    }
}

/**
 * Layer C — ScreenContextFusionEngine.
 *
 * Combines:
 * 1. Accessibility UI Tree (Layer A)
 * 2. MediaProjection visual screenshot analysis & visual element bounding boxes (Layer B)
 * 3. Current foreground app & package identity
 * 4. Current UI state (keyboard visibility, dialogs, inputs, scrollables)
 * 5. Previous action & execution result
 *
 * Enforces timestamped freshness, stale-context invalidation, perceptual frame deduplication,
 * normalized->pixel coordinate conversion, and semantic-first element matching.
 */
class ScreenContextFusionEngine(
    private val defaultMaxAgeMs: Long = 10_000L
) {
    private val _latestSnapshot = MutableStateFlow<FusedScreenSnapshot?>(null)
    val latestSnapshot: StateFlow<FusedScreenSnapshot?> = _latestSnapshot.asStateFlow()

    private val _lastAnalyzedFrameHash = MutableStateFlow(0L)
    val lastAnalyzedFrameHash: StateFlow<Long> = _lastAnalyzedFrameHash.asStateFlow()

    val duplicateSubmissionGuard = DuplicateSubmissionGuard()

    companion object {
        fun normalizedBoxToPixelBounds(
            normLeft: Int,
            normTop: Int,
            normRight: Int,
            normBottom: Int,
            screenWidthPx: Int,
            screenHeightPx: Int
        ): ElementBounds {
            if (screenWidthPx <= 0 || screenHeightPx <= 0) return ElementBounds(0, 0, 0, 0)
            val nL = normLeft.coerceIn(0, 1000)
            val nT = normTop.coerceIn(0, 1000)
            val nR = normRight.coerceIn(0, 1000)
            val nB = normBottom.coerceIn(0, 1000)
            if (nR <= nL || nB <= nT) return ElementBounds(0, 0, 0, 0)

            val left = ((nL / 1000f) * screenWidthPx).toInt().coerceIn(0, screenWidthPx - 1)
            val top = ((nT / 1000f) * screenHeightPx).toInt().coerceIn(0, screenHeightPx - 1)
            val right = ((nR / 1000f) * screenWidthPx).toInt().coerceIn(left + 1, screenWidthPx)
            val bottom = ((nB / 1000f) * screenHeightPx).toInt().coerceIn(top + 1, screenHeightPx)
            return ElementBounds(left, top, right, bottom)
        }

        fun computeFramePerceptualHash(bitmap: Bitmap): Long {
            if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return 0L
            val cols = 8
            val rows = 8
            val lumas = IntArray(cols * rows)
            var sum = 0L
            for (r in 0 until rows) {
                val y = ((r + 0.5f) * bitmap.height / rows).toInt().coerceIn(0, bitmap.height - 1)
                for (c in 0 until cols) {
                    val x = ((c + 0.5f) * bitmap.width / cols).toInt().coerceIn(0, bitmap.width - 1)
                    val px = bitmap.getPixel(x, y)
                    val luma = (Color.red(px) * 30 + Color.green(px) * 59 + Color.blue(px) * 11) / 100
                    lumas[r * cols + c] = luma
                    sum += luma
                }
            }
            val avg = (sum / (cols * rows)).toInt()
            var hash = 0L
            for (i in lumas.indices) {
                if (lumas[i] >= avg) {
                    hash = hash or (1L shl i)
                }
            }
            return hash
        }

        fun isFrameSimilar(hashA: Long, hashB: Long, maxHammingDistance: Int = 3): Boolean {
            if (hashA == 0L || hashB == 0L) return false
            return java.lang.Long.bitCount(hashA xor hashB) <= maxHammingDistance
        }
    }

    fun normalizedBoxToPixelBounds(
        normLeft: Int,
        normTop: Int,
        normRight: Int,
        normBottom: Int,
        screenWidthPx: Int,
        screenHeightPx: Int
    ): ElementBounds = Companion.normalizedBoxToPixelBounds(
        normLeft, normTop, normRight, normBottom, screenWidthPx, screenHeightPx
    )

    fun computeFramePerceptualHash(bitmap: Bitmap): Long = Companion.computeFramePerceptualHash(bitmap)

    fun isFrameSimilar(hashA: Long, hashB: Long, maxHammingDistance: Int = 3): Boolean =
        Companion.isFrameSimilar(hashA, hashB, maxHammingDistance)

    fun fuse(
        accessibilityContext: ScreenContext?,
        visualAnalysis: ScreenAnalysisResult? = null,
        rawVisualElements: List<VisualUiElement> = emptyList(),
        screenWidthPx: Int = accessibilityContext?.screenWidthPx ?: 0,
        screenHeightPx: Int = accessibilityContext?.screenHeightPx ?: 0,
        previousActionLabel: String = "",
        previousActionResult: String = "",
        frameHash: Long = 0L,
        isProtectedWindow: Boolean = false,
        nowMs: Long = System.currentTimeMillis()
    ): FusedScreenSnapshot {
        val effectiveW = screenWidthPx.takeIf { it > 0 } ?: accessibilityContext?.screenWidthPx ?: 1080
        val effectiveH = screenHeightPx.takeIf { it > 0 } ?: accessibilityContext?.screenHeightPx ?: 2400

        val mappedVisual = rawVisualElements.map { ve ->
            if (ve.pixelBounds.isValid) {
                ve
            } else if (ve.hasValidNormalizedBox) {
                ve.copy(
                    pixelBounds = normalizedBoxToPixelBounds(
                        ve.normalizedLeft,
                        ve.normalizedTop,
                        ve.normalizedRight,
                        ve.normalizedBottom,
                        effectiveW,
                        effectiveH
                    )
                )
            } else {
                ve
            }
        }

        val pkg = accessibilityContext?.packageName.orEmpty()
        val appName = accessibilityContext?.applicationName?.ifBlank { null }
            ?: visualAnalysis?.appName?.ifBlank { null }
            ?: pkg.ifBlank { "Active Screen" }
        val title = accessibilityContext?.screenTitle.orEmpty()

        val uiStateSummary = buildString {
            val inputs = accessibilityContext?.editableElements?.size ?: 0
            val clickables = accessibilityContext?.interactiveElements?.count { it.isClickable } ?: 0
            val scrollables = accessibilityContext?.interactiveElements?.count { it.isScrollable } ?: 0
            append("$clickables buttons, $inputs inputs, $scrollables scrollables")
            if (accessibilityContext?.isKeyboardVisible == true) append(", keyboard open")
            if (mappedVisual.isNotEmpty()) append(", ${mappedVisual.size} visual targets")
            if (isProtectedWindow) append(", protected window")
        }

        val snapshot = FusedScreenSnapshot(
            timestampMs = nowMs,
            packageName = pkg,
            applicationName = appName,
            screenTitle = title,
            screenWidthPx = effectiveW,
            screenHeightPx = effectiveH,
            accessibilityContext = accessibilityContext,
            visualAnalysis = visualAnalysis,
            visualElements = mappedVisual,
            previousActionLabel = previousActionLabel,
            previousActionResult = previousActionResult,
            frameHash = frameHash,
            isProtectedWindow = isProtectedWindow,
            uiStateSummary = uiStateSummary
        )
        _latestSnapshot.value = snapshot
        if (frameHash != 0L) {
            _lastAnalyzedFrameHash.value = frameHash
        }
        HumeraDiagnosticsLogger.log(
            type = DiagnosticEventType.SCREEN_CONTEXT_FUSED,
            message = "Fused screen context for $appName",
            metadata = mapOf(
                "pkg" to pkg.ifBlank { "unknown" },
                "a11yNodes" to (accessibilityContext?.interactiveElements?.size ?: 0).toString(),
                "visualNodes" to mappedVisual.size.toString(),
                "protected" to isProtectedWindow.toString()
            )
        )
        return snapshot
    }

    fun getFreshSnapshot(nowMs: Long = System.currentTimeMillis(), maxAgeMs: Long = defaultMaxAgeMs): FusedScreenSnapshot? {
        val current = _latestSnapshot.value ?: return null
        return if (current.isStale(nowMs = nowMs, maxAgeMs = maxAgeMs)) null else current
    }

    fun invalidate(reason: String = "ui_changed") {
        _latestSnapshot.value = null
        _lastAnalyzedFrameHash.value = 0L
        HumeraDiagnosticsLogger.log(
            DiagnosticEventType.SCREEN_CONTEXT_FUSED,
            "Fused screen snapshot invalidated ($reason)"
        )
    }

    /**
     * Semantic-first element matcher across Accessibility nodes + Visual elements.
     * Supports multilingual synonyms (Send / Submit / भेजें, Search / खोजें, Message input, Follow, etc.).
     * Never uses stale snapshots or ambiguous low-confidence targets.
     */
    fun matchTargetElement(
        query: String,
        snapshot: FusedScreenSnapshot,
        preferredRole: UiElementRole? = null,
        nowMs: Long = System.currentTimeMillis(),
        maxAgeMs: Long = defaultMaxAgeMs
    ): MatchedUiTarget? {
        if (query.isBlank() || snapshot.isStale(nowMs, maxAgeMs)) return null
        val expandedQueries = expandSynonyms(query)

        // 1. Prefer Accessibility UI Tree (Layer A) for deterministic semantic matching
        val a11yElements = snapshot.accessibilityContext?.interactiveElements.orEmpty()
        var bestA11y: Pair<InteractiveUiElement, Float>? = null
        for (elem in a11yElements) {
            if (preferredRole == UiElementRole.TEXT_FIELD && !elem.isEditable) continue
            val score = scoreAccessibilityElement(elem, expandedQueries, preferredRole)
            if (score >= 0.45f && (bestA11y == null || score > bestA11y.second)) {
                bestA11y = elem to score
            }
        }
        if (bestA11y != null) {
            val (elem, score) = bestA11y
            return MatchedUiTarget(
                source = ElementMatchSource.ACCESSIBILITY_SEMANTIC,
                displayLabel = elem.displayLabel.ifBlank { query },
                role = elem.role,
                bounds = elem.bounds,
                confidence = score.coerceIn(0f, 1f),
                accessibilityElement = elem,
                matchReason = "Matched Accessibility node \"${elem.displayLabel}\" (score=${String.format(Locale.US, "%.2f", score)})"
            )
        }

        // 2. Fallback to Layer B Visual elements (only if valid pixel coordinates exist)
        var bestVisual: Pair<VisualUiElement, Float>? = null
        for (ve in snapshot.visualElements) {
            if (!ve.pixelBounds.isValid) continue
            val score = scoreVisualElement(ve, expandedQueries, preferredRole)
            if (score >= 0.50f && (bestVisual == null || score > bestVisual.second)) {
                bestVisual = ve to score
            }
        }
        if (bestVisual != null) {
            val (ve, score) = bestVisual
            return MatchedUiTarget(
                source = ElementMatchSource.VISUAL_COORDINATE,
                displayLabel = ve.label.ifBlank { query },
                role = ve.role,
                bounds = ve.pixelBounds,
                confidence = (score * ve.confidence).coerceIn(0f, 1f),
                visualElement = ve,
                matchReason = "Matched visual element \"${ve.label}\" @ ${ve.pixelBounds.toCompactString()}"
            )
        }
        return null
    }

    /**
     * Verifies whether a UI action actually caused the expected change on screen rather than
     * blindly trusting an Android Accessibility API boolean return value.
     */
    fun verifyPostActionTransition(
        actionType: String,
        target: String,
        value: String,
        before: ScreenContext?,
        after: ScreenContext?
    ): ActionVerificationResult {
        if (after == null || after.isEmpty) {
            return ActionVerificationResult(
                verified = false,
                screenChanged = false,
                reason = "Unable to read post-action screen state to verify $actionType."
            )
        }
        val beforeHash = before?.computeFingerprint().orEmpty()
        val afterHash = after.computeFingerprint()
        val changed = before == null || beforeHash != afterHash || before.packageName != after.packageName

        return when (actionType.lowercase(Locale.ROOT)) {
            "open_app", "switch_app" -> {
                val targetLow = target.trim().lowercase(Locale.ROOT)
                val appMatch = after.packageName.lowercase(Locale.ROOT).contains(targetLow) ||
                    after.applicationName.lowercase(Locale.ROOT).contains(targetLow) ||
                    (before != null && after.packageName != before.packageName && after.packageName.isNotBlank())
                if (appMatch) {
                    ActionVerificationResult(true, changed, "Verified foreground app is ${after.applicationName.ifBlank { after.packageName }}.")
                } else {
                    ActionVerificationResult(false, changed, "Foreground app is still ${after.applicationName.ifBlank { after.packageName }}, not \"$target\".")
                }
            }
            "set_text", "type_text", "paste_text" -> {
                val needle = value.ifBlank { target }.trim()
                val textVisible = needle.isNotBlank() && (
                    after.visibleText.any { it.contains(needle.take(32), ignoreCase = true) } ||
                        after.interactiveElements.any { it.isEditable && it.label.contains(needle.take(32), ignoreCase = true) }
                    )
                if (textVisible || changed) {
                    ActionVerificationResult(true, changed, "Verified text input updated in active screen.")
                } else {
                    ActionVerificationResult(false, false, "Entered text was not detected in the editable field after typing.")
                }
            }
            "clear_text" -> {
                val stillHasPrev = value.isNotBlank() &&
                    after.interactiveElements.any { it.isEditable && it.label.contains(value, ignoreCase = true) }
                if (!stillHasPrev) {
                    ActionVerificationResult(true, changed, "Verified editable input was cleared.")
                } else {
                    ActionVerificationResult(false, changed, "Text remained in the input field after clear attempt.")
                }
            }
            "click_element", "send_chat_message" -> {
                val normalizedValue = value.trim()
                val targetLow = target.trim().lowercase(Locale.ROOT)
                // For Follow button, verify state flipped to Following / Requested
                if (targetLow.contains("follow") && !targetLow.contains("unfollow")) {
                    val nowFollowing = after.visibleText.any {
                        it.equals("Following", true) || it.equals("Requested", true)
                    } || after.interactiveElements.any {
                        it.displayLabel.equals("Following", true) || it.displayLabel.equals("Requested", true)
                    }
                    if (nowFollowing) {
                        return ActionVerificationResult(true, true, "Verified profile state changed to Following/Requested.")
                    }
                }
                // For Send button, verify either input cleared, message appeared in chat feed, or screen changed
                if (isSendQuery(targetLow) && normalizedValue.isNotBlank()) {
                    val inputCleared = after.editableElements.none {
                        it.label.contains(normalizedValue.take(28), ignoreCase = true)
                    }
                    val appearedInTranscript = after.visibleText.any {
                        it.contains(normalizedValue.take(28), ignoreCase = true)
                    }
                    if (inputCleared || appearedInTranscript || changed) {
                        return ActionVerificationResult(
                            verified = true,
                            screenChanged = true,
                            reason = "Verified message submission on updated screen."
                        )
                    }
                    return ActionVerificationResult(
                        verified = false,
                        screenChanged = false,
                        reason = "Send was tapped, but the screen did not reflect message submission."
                    )
                }
                if (changed) {
                    ActionVerificationResult(true, true, "Verified UI updated after tapping \"$target\".")
                } else {
                    ActionVerificationResult(false, false, "No visible UI state change detected after tapping \"$target\".")
                }
            }
            else -> ActionVerificationResult(
                verified = changed,
                screenChanged = changed,
                reason = if (changed) "Screen state updated after $actionType." else "Screen state remained unchanged after $actionType."
            )
        }
    }

    private fun isSendQuery(q: String): Boolean {
        return q.contains("send") || q.contains("submit") || q.contains("post") || q.contains("bhej") || q.contains("भेज")
    }

    internal fun expandSynonyms(rawQuery: String): List<String> {
        val q = rawQuery.trim().lowercase(Locale.ROOT)
        val out = LinkedHashSet<String>()
        out.add(q)
        when {
            q.contains("send") || q.contains("submit") || q.contains("bhej") || q.contains("भेज") -> {
                out.addAll(listOf("send", "submit", "send message", "send prompt", "post", "arrow_up", "btn_send", "send_button", "भेजें"))
            }
            q.contains("search") || q.contains("khoj") || q.contains("खोज") || q.contains("খুঁজ") -> {
                out.addAll(listOf("search", "find", "explore", "search_tab", "search_bar", "search_src_text", "खोजें"))
            }
            q.contains("message") || q.contains("prompt") || q.contains("input") || q.contains("type") || q.contains("chat") -> {
                out.addAll(listOf("message", "ask anything", "message chatgpt", "prompt", "type a message", "input", "edit_text", "composer", "entry"))
            }
            q.contains("follow") -> {
                out.addAll(listOf("follow", "follow back", "profile_header_follow_button"))
            }
            q.contains("profile") -> {
                out.addAll(listOf("profile", "account", "my profile", "profile_tab"))
            }
            q.contains("back") || q.contains("previous") -> {
                out.addAll(listOf("back", "navigate up", "previous"))
            }
        }
        return out.toList()
    }

    private fun scoreAccessibilityElement(
        elem: InteractiveUiElement,
        queries: List<String>,
        preferredRole: UiElementRole?
    ): Float {
        val label = elem.label.lowercase(Locale.ROOT)
        val desc = elem.contentDescription.lowercase(Locale.ROOT)
        val hint = elem.hintText.lowercase(Locale.ROOT)
        val viewId = elem.viewId.substringAfterLast('/').lowercase(Locale.ROOT)
        val fields = listOf(label, desc, hint, viewId).filter { it.isNotBlank() }

        var best = 0f
        for ((idx, q) in queries.withIndex()) {
            val synonymPenalty = if (idx == 0) 1.0f else 0.90f
            for (f in fields) {
                val rawScore = when {
                    f == q -> 1.0f
                    f.startsWith(q) -> 0.88f
                    f.contains(q) -> 0.76f
                    q.length >= 4 && f.length >= 4 && q.contains(f) -> 0.62f
                    else -> 0f
                }
                if (rawScore * synonymPenalty > best) {
                    best = rawScore * synonymPenalty
                }
            }
        }

        if (best == 0f && preferredRole == UiElementRole.TEXT_FIELD && elem.isEditable) {
            best = if (elem.isFocused) 0.72f else 0.55f
        }
        if (preferredRole != null && elem.role == preferredRole) {
            best = (best + 0.12f).coerceAtMost(1.0f)
        }
        if (elem.isClickable || elem.isEditable) {
            best = (best + 0.05f).coerceAtMost(1.0f)
        }
        if (abs(elem.bounds.width) == 0 && abs(elem.bounds.height) == 0 && best > 0f) {
            best *= 0.85f
        }
        return best
    }

    private fun scoreVisualElement(
        ve: VisualUiElement,
        queries: List<String>,
        preferredRole: UiElementRole?
    ): Float {
        val label = ve.label.lowercase(Locale.ROOT)
        val hint = ve.visualHint.lowercase(Locale.ROOT)
        val combined = "$label $hint".trim()
        var best = 0f
        for ((idx, q) in queries.withIndex()) {
            val penalty = if (idx == 0) 1.0f else 0.88f
            val s = when {
                label == q -> 0.95f
                label.contains(q) -> 0.82f
                combined.contains(q) -> 0.72f
                else -> 0f
            }
            if (s * penalty > best) best = s * penalty
        }
        if (preferredRole != null && ve.role == preferredRole) {
            best = (best + 0.10f).coerceAtMost(1.0f)
        }
        return best
    }
}
