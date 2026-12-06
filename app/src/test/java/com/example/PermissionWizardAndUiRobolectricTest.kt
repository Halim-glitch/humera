package com.example

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.test.core.app.ApplicationProvider
import com.example.core.permissions.PermissionStatusTracker
import com.example.domain.models.HumeraSettings
import com.example.domain.models.PermissionStatus
import com.example.ui.onboarding.PermissionOnboardingWizard
import com.example.ui.settings.BackgroundAssistantSection
import com.example.ui.settings.PermissionCenterSection
import com.example.ui.settings.VoiceStudioSection
import com.example.ui.settings.WakeWordCalibrationSection
import com.example.ui.theme.HumeraTheme
import com.example.voice.tts.CloudTtsProxyState
import com.example.voice.tts.TtsProviderType
import com.example.voice.tts.VoiceCapabilities
import com.example.voice.tts.VoiceGender
import com.example.voice.tts.VoiceQualityTier
import com.example.voice.tts.VoiceRuntimeStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PermissionWizardAndUiRobolectricTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun permissionTracker_separatesNotificationsFromListenerAndComputesAccurateSummary() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tracker = PermissionStatusTracker(context)
        val items = tracker.collectAllStatuses()
        val byId = items.associateBy { it.id }

        // Separate distinct cards for Post Notifications vs Notification Listener
        assertNotNull(byId["notifications"])
        assertNotNull(byId["notification_listener"])
        assertEquals(9, items.size)

        val summary = tracker.summarizePermissions(items)
        assertEquals(2, summary.requiredTotal) // microphone + notifications
        assertEquals(7, summary.optionalTotal)
        assertTrue(summary.overallPercent in 0..100)
    }

    @Test
    @Config(sdk = [36], qualifiers = "w411dp-h891dp")
    fun onboardingWizard_walksAllSixStepsAndActivatesBackgroundHumera() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tracker = PermissionStatusTracker(context)
        val items = tracker.collectAllStatuses()
        val summary = tracker.summarizePermissions(items)
        var essentialRequested = false
        var backgroundEnableTapped = false
        var previewTapped = false

        composeRule.setContent {
            HumeraTheme {
                PermissionOnboardingWizard(
                    settings = HumeraSettings(),
                    permissions = items,
                    summary = summary,
                    voiceStatus = VoiceRuntimeStatus(),
                    onRequestEssentialRuntimePermissions = { essentialRequested = true },
                    onPermissionAction = {},
                    onVerifyAllPermissions = {},
                    onUpdateSettings = {},
                    onPreviewVoice = { previewTapped = true },
                    onStopVoicePreview = {},
                    onEnableBackgroundHumera = {
                        backgroundEnableTapped = true
                        true to "Activated"
                    },
                    onFinishBasicChat = {}
                )
            }
        }

        // Step 1
        composeRule.onNodeWithText("HUMERA SYSTEM SETUP").assertIsDisplayed()
        composeRule.onNodeWithTag("onboarding_request_essential_button").performScrollTo().performClick()
        assertTrue(essentialRequested)

        // Step 2 — Voice Studio quick pick
        composeRule.onNodeWithTag("onboarding_next_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("2. NATURAL VOICE SETUP").assertIsDisplayed()
        composeRule.onNodeWithTag("onboarding_preview_voice_button").performScrollTo().performClick()
        assertTrue(previewTapped)

        // Step 3 — Floating Orb
        composeRule.onNodeWithTag("onboarding_next_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("3. FLOATING HUMERA ORB").assertIsDisplayed()

        // Step 4 — Accessibility Disclosure
        composeRule.onNodeWithTag("onboarding_next_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("PROMINENT ACCESSIBILITY DISCLOSURE").assertIsDisplayed()

        // Step 5 — Optional Capabilities
        composeRule.onNodeWithTag("onboarding_next_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("5. OPTIONAL ENHANCEMENTS").assertIsDisplayed()

        // Step 6 — Final Verification + Enable Background Humera
        composeRule.onNodeWithTag("onboarding_next_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("enable_background_humera_wizard_button")
            .performScrollTo()
            .performClick()
        assertTrue(backgroundEnableTapped)
    }

    @Test
    @Config(sdk = [36], qualifiers = "w411dp-h891dp")
    fun voiceStudioAndBackgroundSections_renderHonestStatesAndControls() {
        var previewLang = ""
        var enableBgClicked = false
        var testWakeClicked = false

        composeRule.setContent {
            HumeraTheme {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    VoiceStudioSection(
                        settings = HumeraSettings(ttsProvider = TtsProviderType.PREMIUM_NEURAL_VOICE.id),
                        voiceStatus = VoiceRuntimeStatus(
                            activeProvider = TtsProviderType.PREMIUM_NEURAL_VOICE,
                            activeVoiceName = "Kore (Hindi)",
                            activeVoiceGender = VoiceGender.FEMALE,
                            activeLanguageTag = "hi-IN",
                            activeQualityTier = VoiceQualityTier.CHIRP3_HD_NEURAL,
                            activeCapabilities = VoiceCapabilities.CHIRP3_HD,
                            cloudProxyState = CloudTtsProxyState.NOT_CONFIGURED,
                            fallbackNotice = "Premium Neural Voice requires your HTTPS Chirp 3 HD proxy URL.",
                            offerLocalFallbackSwitch = true
                        ),
                        availableVoices = emptyList(),
                        installedEngines = emptyList(),
                        isRefreshingCloudVoices = false,
                        voiceStudioBanner = null,
                        onUpdateSettings = {},
                        onRefreshCloudVoices = { _, _ -> },
                        onPreviewVoice = { _, lang -> previewLang = lang },
                        onStopVoicePreview = {},
                        onOpenInstallTtsVoicePack = {},
                        onSwitchToLocalDeviceVoice = {}
                    )
                    BackgroundAssistantSection(
                        isForegroundServiceRunning = true,
                        isServicePaused = false,
                        isWakeStandbyActive = true,
                        isMicrophoneActiveInBackground = true,
                        isBubbleVisible = true,
                        hasNotificationPermission = true,
                        foregroundServiceTypeLabel = "SPECIAL_USE + MICROPHONE",
                        lastWakeEventAtMs = 1_700_000_000_000L,
                        lastWakeConfidence = 0.88f,
                        lastBackgroundError = null,
                        onEnableBackgroundHumera = { enableBgClicked = true },
                        onPauseBackground = {},
                        onResumeBackground = {},
                        onStopBackground = {},
                        onDisableFloatingOrb = {}
                    )
                    WakeWordCalibrationSection(
                        settings = HumeraSettings(),
                        isWakeStandbyActive = true,
                        wakeStatusMessage = "Listening",
                        enrolledWakeTemplateCount = 2,
                        wakeNoiseFloorRms = 0.014f,
                        isEnrollingWakeWord = false,
                        isTestingWakeWord = false,
                        wakeEnrollmentBanner = null,
                        onUpdateSettings = {},
                        onToggleVoiceActivation = {},
                        onEnrollWakeWordSample = {},
                        onTestWakeWordSample = { testWakeClicked = true },
                        onClearWakeTemplates = {}
                    )
                }
            }
        }

        composeRule.onNodeWithText("VOICE STUDIO").assertIsDisplayed()
        // Scroll background card into view so the sample buttons above it are fully inside the viewport
        composeRule.onNodeWithTag("background_assistant_section").performScrollTo()
        composeRule.onNodeWithTag("voice_sample_hi-in").performScrollTo().performClick()
        assertEquals("hi-IN", previewLang)

        composeRule.onNodeWithTag("enable_background_humera_settings_button").performScrollTo().performClick()
        assertTrue(enableBgClicked)

        composeRule.onNodeWithTag("test_wake_word_button").performScrollTo().performClick()
        assertTrue(testWakeClicked)
    }

    @Test
    @Config(sdk = [36], qualifiers = "w640dp-h360dp-land")
    fun permissionCenterAndWizard_remainUsableOnLandscapeAndLargeFontScale() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tracker = PermissionStatusTracker(context)
        val items = tracker.collectAllStatuses()
        val summary = tracker.summarizePermissions(items)
        var wizardLaunched = false

        composeRule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(density = 2f, fontScale = 1.5f)) {
                HumeraTheme {
                    Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                        PermissionCenterSection(
                            permissions = items,
                            summary = summary,
                            onPermissionAction = {},
                            onVerifyAllPermissions = {},
                            onLaunchSetupWizard = { wizardLaunched = true }
                        )
                    }
                }
            }
        }

        composeRule.onNodeWithText("PERMISSIONS CENTER").assertIsDisplayed()
        composeRule.onNodeWithTag("launch_setup_wizard_button").performScrollTo().performClick()
        assertTrue(wizardLaunched)
        composeRule.onNodeWithTag("perm_card_notifications").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("perm_card_notification_listener").performScrollTo().assertIsDisplayed()
    }
}
