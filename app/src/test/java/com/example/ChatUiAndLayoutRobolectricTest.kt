package com.example

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.Density
import com.example.ai.gemini.DiscoveredGeminiModel
import com.example.ai.gemini.GeminiCatalogueSnapshot
import com.example.ai.gemini.GeminiRuntimeTelemetry
import com.example.ai.provider.FailoverStage
import com.example.ai.provider.FailoverStatusUpdate
import com.example.core.database.ConversationMessageEntity
import com.example.domain.models.AssistantState
import com.example.domain.models.HumeraSettings
import com.example.ui.conversation.ConversationScreen
import com.example.ui.settings.GeminiModelDashboardSection
import com.example.ui.theme.HumeraTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChatUiAndLayoutRobolectricTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun chatComposer_multilineInputSendAndStarterPromptsWorkCleanly() {
        val sentMessages = mutableListOf<String>()

        composeRule.setContent {
            HumeraTheme {
                ConversationScreen(
                    messages = emptyList(),
                    streamingResponse = "",
                    assistantState = AssistantState.IDLE,
                    activeModelSubtitle = "Active: gemini-2.5-flash-001",
                    onSendMessage = { sentMessages.add(it) },
                    onVoiceInput = {},
                    onStopSpeech = {},
                    onClearHistory = {}
                )
            }
        }

        // Empty state starter prompt works
        composeRule.onNodeWithTag("starter_prompt_0").assertIsDisplayed().performClick()
        assertEquals(1, sentMessages.size)

        // Mic button shown when draft is empty
        composeRule.onNodeWithTag("chat_mic_button").assertIsDisplayed()

        // Typing multiline multilingual text switches Mic -> Send and submits cleanly
        val multilineDraft = "Line 1 English\nलाइन 2 हिन्दी\nলাইন ৩ বাংলা"
        composeRule.onNodeWithTag("chat_message_input").performTextInput(multilineDraft)
        composeRule.onNodeWithTag("chat_send_button").assertIsDisplayed().performClick()

        assertEquals(2, sentMessages.size)
        assertEquals(multilineDraft, sentMessages[1])
    }

    @Test
    fun chatScreen_displaysLiveFailoverStatusStreamingBubbleModelBadgeAndErrorRetry() {
        var retried = false
        val messages = listOf(
            ConversationMessageEntity(id = 1L, role = "user", content = "Explain black holes", languageTag = "EN"),
            ConversationMessageEntity(
                id = 2L,
                role = "assistant",
                content = "A black hole is a region of spacetime where gravity is so strong nothing can escape.",
                languageTag = "EN",
                taskSummary = "gemini-2.5-flash-001 • 420ms • 88 tok"
            )
        )

        composeRule.setContent {
            HumeraTheme {
                ConversationScreen(
                    messages = messages,
                    streamingResponse = "Streaming live answer...",
                    assistantState = AssistantState.THINKING,
                    liveFailoverStatus = FailoverStatusUpdate(
                        stage = FailoverStage.SWITCHING_MODEL,
                        message = "gemini-3.8-flash not found. Switching to gemini-2.5-flash...",
                        candidateModelId = "gemini-2.5-flash"
                    ),
                    errorBanner = "Temporary timeout on previous prompt.",
                    canRetryLastPrompt = true,
                    onSendMessage = {},
                    onVoiceInput = {},
                    onStopSpeech = {},
                    onClearHistory = {},
                    onRetryLastPrompt = { retried = true }
                )
            }
        }

        composeRule.onNodeWithTag("chat_failover_status_pill").assertIsDisplayed()
        composeRule.onNodeWithTag("chat_streaming_bubble").assertIsDisplayed()
        composeRule.onNodeWithTag("chat_interrupt_button").assertIsDisplayed()
        composeRule.onNodeWithText("gemini-2.5-flash-001 • 420ms • 88 tok").assertIsDisplayed()
        composeRule.onNodeWithTag("chat_error_banner").assertIsDisplayed()
        composeRule.onNodeWithTag("chat_retry_button").assertIsDisplayed().performClick()

        assertTrue("Retry button should invoke retry callback", retried)
    }

    @Test
    @Config(sdk = [36], qualifiers = "w640dp-h360dp-land")
    fun chatScreen_rendersCleanlyInLandscapeAndLargeFontScaling() {
        val longMessage = "Humera multi-line response verification " +
            "with long wrapping text across narrow height landscape screens and 1.5x accessibility font scaling."
        val messages = listOf(
            ConversationMessageEntity(id = 10L, role = "user", content = "Test landscape layout"),
            ConversationMessageEntity(id = 11L, role = "assistant", content = longMessage, taskSummary = "gemini-2.5-flash-001")
        )

        composeRule.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(baseDensity.density, fontScale = 1.5f)) {
                HumeraTheme {
                    ConversationScreen(
                        messages = messages,
                        streamingResponse = "",
                        assistantState = AssistantState.IDLE,
                        isBottomBarVisible = false,
                        onSendMessage = {},
                        onVoiceInput = {},
                        onStopSpeech = {},
                        onClearHistory = {}
                    )
                }
            }
        }

        composeRule.onNodeWithTag("chat_composer_bar").assertIsDisplayed()
        composeRule.onNodeWithTag("chat_message_input").assertIsDisplayed()
        composeRule.onNodeWithTag("chat_messages_list").assertIsDisplayed()
    }

    @Test
    fun geminiModelDashboard_rendersTelemetryLiveModelsAndTriggersActions() {
        var refreshClicked = false
        var testedModel: String? = null
        var autoSwitchValue: Boolean? = null

        val catalogue = GeminiCatalogueSnapshot(
            discoveredModels = listOf(
                DiscoveredGeminiModel(
                    modelId = "gemini-3.8-flash",
                    rawName = "models/gemini-3.8-flash",
                    displayName = "Gemini 3.8 Flash",
                    supportedGenerationMethods = setOf("generateContent", "streamGenerateContent")
                ),
                DiscoveredGeminiModel(
                    modelId = "gemini-2.5-flash",
                    rawName = "models/gemini-2.5-flash",
                    displayName = "Gemini 2.5 Flash",
                    supportedGenerationMethods = setOf("generateContent")
                )
            ),
            lastRefreshedAtMs = 1_700_000_000_000L
        )
        val telemetry = GeminiRuntimeTelemetry(
            activeModelId = "gemini-2.5-flash",
            lastSuccessfulModelId = "gemini-2.5-flash",
            lastActualModelVersion = "gemini-2.5-flash-001",
            lastLatencyMs = 310L,
            totalSuccessRequests = 5,
            totalFailedRequests = 1
        )

        composeRule.setContent {
            HumeraTheme {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    GeminiModelDashboardSection(
                        settings = HumeraSettings(selectedModel = "gemini-2.5-flash", autoModelSwitchEnabled = true),
                        catalogue = catalogue,
                        telemetry = telemetry,
                        isTestingModel = false,
                        modelTestBanner = "Model gemini-2.5-flash responded in 310ms (gemini-2.5-flash-001).",
                        onUpdateSettings = { transform ->
                            val updated = transform(HumeraSettings(autoModelSwitchEnabled = true))
                            autoSwitchValue = updated.autoModelSwitchEnabled
                        },
                        onRefreshModels = { refreshClicked = true },
                        onTestSelectedModel = { testedModel = it },
                        onResetModelHealth = {}
                    )
                }
            }
        }

        composeRule.onNodeWithText("GEMINI MODEL MANAGEMENT").assertIsDisplayed()
        composeRule.onNodeWithText("gemini-2.5-flash-001").assertIsDisplayed()
        composeRule.onNodeWithTag("refresh_gemini_models_button").performScrollTo().performClick()
        composeRule.onNodeWithTag("test_gemini_model_button").performScrollTo().performClick()
        composeRule.onNodeWithTag("toggle_auto_model_switch").performScrollTo().performClick()

        assertTrue(refreshClicked)
        assertEquals("gemini-2.5-flash", testedModel)
        assertEquals(false, autoSwitchValue)
    }
}
