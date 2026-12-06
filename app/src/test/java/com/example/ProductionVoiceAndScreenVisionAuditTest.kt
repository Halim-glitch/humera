package com.example

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.media.projection.MediaProjection
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.SpeechRecognizer
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ApplicationProvider
import com.example.accessibility.service.HumeraAccessibilityService
import com.example.core.diagnostics.DiagnosticEventType
import com.example.core.diagnostics.HumeraDiagnosticsLogger
import com.example.domain.models.MicOwner
import com.example.domain.models.ScreenVisionState
import com.example.domain.models.VoiceLifecycleState
import com.example.screen.capture.CapturePipelineFactory
import com.example.screen.capture.PersistentCapturePipeline
import com.example.screen.capture.ProjectionSessionHandle
import com.example.screen.capture.ScreenCaptureService
import com.example.screen.capture.ScreenCaptureSessionHolder
import com.example.service.HumeraServiceBus
import com.example.voice.audio.HumeraSpeechEngine
import com.example.voice.audio.ListeningMode
import com.example.voice.audio.SpeechRecognizerAdapter
import com.example.voice.audio.SpeechRecognizerAdapterFactory
import com.example.voice.audio.WakeWordEngine
import com.example.voice.tts.CloudChirpTtsClient
import com.example.voice.tts.HumeraSpeechOutputController
import com.example.voice.tts.NaturalSpeechPreprocessor
import com.example.voice.tts.TtsProviderType
import com.example.voice.tts.VoiceCapabilities
import com.example.voice.tts.VoiceCatalogSelector
import com.example.voice.tts.VoiceGender
import com.example.voice.tts.VoiceProfile
import com.example.voice.tts.VoiceQualityTier
import com.example.voice.wakeword.LocalWakeTemplateStore
import com.example.voice.wakeword.OfflineWakeWordDetector
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ProductionVoiceAndScreenVisionAuditTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        HumeraDiagnosticsLogger.clear()
        ScreenCaptureSessionHolder.resetForTest()
        HumeraAccessibilityService.invalidateScreenContextCache("test_setup")
    }

    @After
    fun tearDown() {
        ScreenCaptureSessionHolder.resetForTest()
        HumeraDiagnosticsLogger.clear()
    }

    // -------------------------------------------------------------------------
    // PART 1: SpeechRecognizer ERROR_CLIENT + All Recognition Errors + Watchdog
    // -------------------------------------------------------------------------

    private class FakeSpeechRecognizerAdapter(
        val onStart: (FakeSpeechRecognizerAdapter, Intent) -> Unit
    ) : SpeechRecognizerAdapter {
        var listener: RecognitionListener? = null
        var cancelled = false
        var destroyed = false
        var startCount = 0

        override fun setRecognitionListener(listener: RecognitionListener) {
            this.listener = listener
        }

        override fun startListening(intent: Intent) {
            startCount++
            onStart(this, intent)
        }

        override fun cancel() {
            cancelled = true
        }

        override fun destroy() {
            destroyed = true
        }
    }

    @Test
    fun speechEngine_recoversFromErrorClientWithBoundedRetryAndNeverHangs() {
        val createdAdapters = mutableListOf<FakeSpeechRecognizerAdapter>()
        val factory = object : SpeechRecognizerAdapterFactory {
            override fun isRecognitionAvailable(context: Context): Boolean = true
            override fun create(context: Context): SpeechRecognizerAdapter {
                val index = createdAdapters.size
                val adapter = FakeSpeechRecognizerAdapter { self, _ ->
                    self.listener?.onReadyForSpeech(null)
                    if (index == 0) {
                        // Simulate ERROR_CLIENT on first attempt
                        self.listener?.onError(SpeechRecognizer.ERROR_CLIENT)
                    } else {
                        // Second attempt succeeds cleanly
                        val bundle = Bundle().apply {
                            putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("open settings"))
                        }
                        self.listener?.onResults(bundle)
                    }
                }
                createdAdapters.add(adapter)
                return adapter
            }
        }

        val engine = HumeraSpeechEngine(
            context = context,
            recognizerFactory = factory,
            commandTimeoutMs = 5_000L,
            commandRetryDelayMs = 50L
        )
        var finalTranscript: String? = null
        var terminalError: String? = null

        engine.startCommandListening(
            languageSetting = "English",
            onPartial = {},
            onFinalResult = { finalTranscript = it },
            onError = { terminalError = it }
        )

        // Advance main looper past retry delay so attempt #2 executes
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(150))

        assertEquals(2, createdAdapters.size)
        assertTrue("First failed recognizer must be destroyed before retry", createdAdapters[0].destroyed)
        assertTrue("Second completed recognizer must be destroyed", createdAdapters[1].destroyed)
        assertEquals("open settings", finalTranscript)
        assertNull(terminalError)
        assertFalse("Engine must never remain wedged in listening state", engine.isListening.value)
        assertEquals(ListeningMode.IDLE, engine.listeningMode.value)
    }

    @Test
    fun speechEngine_handlesRepeatedErrorClientAndAllTerminalRecognitionErrorsCleanly() {
        val errorCodes = listOf(
            SpeechRecognizer.ERROR_CLIENT,
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
            SpeechRecognizer.ERROR_AUDIO,
            SpeechRecognizer.ERROR_NO_MATCH,
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT,
            SpeechRecognizer.ERROR_NETWORK,
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS
        )

        for (code in errorCodes) {
            val adapters = mutableListOf<FakeSpeechRecognizerAdapter>()
            val factory = object : SpeechRecognizerAdapterFactory {
                override fun isRecognitionAvailable(context: Context): Boolean = true
                override fun create(context: Context): SpeechRecognizerAdapter {
                    val adapter = FakeSpeechRecognizerAdapter { self, _ ->
                        self.listener?.onReadyForSpeech(null)
                        self.listener?.onError(code)
                    }
                    adapters.add(adapter)
                    return adapter
                }
            }

            val engine = HumeraSpeechEngine(
                context = context,
                recognizerFactory = factory,
                commandTimeoutMs = 2_000L,
                commandRetryDelayMs = 25L
            )
            var receivedError: String? = null
            engine.startCommandListening(
                languageSetting = "English",
                onPartial = {},
                onFinalResult = {},
                onError = { receivedError = it }
            )

            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))

            assertNotNull("Error callback must fire for error code $code", receivedError)
            assertFalse("isListening must reset to false for error code $code", engine.isListening.value)
            assertEquals("Mode must return to IDLE for error code $code", ListeningMode.IDLE, engine.listeningMode.value)
            assertTrue("All created adapters must be destroyed for code $code", adapters.all { it.destroyed })

            val expectedAttempts = if (code == SpeechRecognizer.ERROR_CLIENT || code == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) 2 else 1
            assertEquals("Bounded retry count mismatch for error code $code", expectedAttempts, adapters.size)
        }
    }

    @Test
    fun speechEngine_watchdogReleasesHungSessionAutomatically() {
        val adapters = mutableListOf<FakeSpeechRecognizerAdapter>()
        val factory = object : SpeechRecognizerAdapterFactory {
            override fun isRecognitionAvailable(context: Context): Boolean = true
            override fun create(context: Context): SpeechRecognizerAdapter {
                val adapter = FakeSpeechRecognizerAdapter { self, _ ->
                    // Starts listening but never fires onResults or onError
                    self.listener?.onReadyForSpeech(null)
                }
                adapters.add(adapter)
                return adapter
            }
        }

        val engine = HumeraSpeechEngine(
            context = context,
            recognizerFactory = factory,
            commandTimeoutMs = 120L,
            commandRetryDelayMs = 20L
        )
        var timeoutError: String? = null
        engine.startCommandListening(
            languageSetting = "English",
            onPartial = {},
            onFinalResult = {},
            onError = { timeoutError = it }
        )
        assertTrue(engine.isListening.value)

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250))

        assertNotNull("Watchdog must trigger timeout error", timeoutError)
        assertFalse("Watchdog must clear isListening", engine.isListening.value)
        assertEquals(ListeningMode.IDLE, engine.listeningMode.value)
        assertTrue("Watchdog must destroy hung recognizer", adapters.first().destroyed)
    }

    // -------------------------------------------------------------------------
    // PART 1B: Multilingual Wake-Word Matching, Debounce & Single Mic Release
    // -------------------------------------------------------------------------

    @Test
    fun wakeWordEngine_matchesMultilingualPhrasesStripsCommandAndDebouncesDuplicates() {
        val engine = WakeWordEngine()

        assertTrue(engine.matchesWakePhrase("Hey Humera what time is it", "Hey Humera", 0.7f))
        assertTrue(engine.matchesWakePhrase("Humera open calculator", "Humera", 0.7f))
        assertTrue(engine.matchesWakePhrase("Okay Humera check weather", "Okay Humera", 0.7f))
        assertTrue(engine.matchesWakePhrase("Hey Jarvis turn on torch", "Hey Jarvis", 0.7f))
        assertTrue(engine.matchesWakePhrase("Okay Jarvis volume up", "Okay Jarvis", 0.7f))
        assertTrue(engine.matchesWakePhrase("हे हुमेरा समय बताओ", "Hey Humera", 0.7f))
        assertTrue(engine.matchesWakePhrase("হে হিউমেরা", "Hey Humera", 0.7f))

        assertEquals("open calculator", engine.stripWakePhrase("Hey Humera, open calculator", "Hey Humera"))

        // Debounce prevents duplicate trigger within 1500ms window
        engine.resetDebounce()
        val first = engine.evaluateWakePhrase("Hey Humera open maps", "Hey Humera", 0.7f, nowMs = 10_000L, applyDebounce = true)
        val duplicate = engine.evaluateWakePhrase("Hey Humera open maps", "Hey Humera", 0.7f, nowMs = 10_600L, applyDebounce = true)
        val afterWindow = engine.evaluateWakePhrase("Hey Humera open maps", "Hey Humera", 0.7f, nowMs = 12_000L, applyDebounce = true)

        assertTrue(first.detected)
        assertEquals("open maps", first.trailingCommand)
        assertFalse("Duplicate wake trigger within debounce window must be ignored", duplicate.detected)
        assertTrue("Wake trigger after debounce window must succeed", afterWindow.detected)
    }

    @Test
    fun offlineWakeDetector_stopAndAwaitReleaseConfirmsReleasedAndBusTracksLifecycle() = runTest {
        val tempStore = LocalWakeTemplateStore(File(context.cacheDir, "test_wake_tpls.json"))
        tempStore.clearAll()
        val detector = OfflineWakeWordDetector(context, templateStore = tempStore)

        val released = detector.stopAndAwaitRelease(timeoutMs = 500L)
        assertTrue(released)
        assertTrue(detector.isAudioRecordReleased.value)
        assertFalse(detector.isRunning.value)
        assertTrue(detector.detectCurrentInputRoute().isNotBlank())

        // Verify 8-stage VoiceLifecycleState & MicOwner single-owner transitions on bus
        HumeraServiceBus.publishVoiceLifecycle(VoiceLifecycleState.WAKE_STANDBY)
        HumeraServiceBus.publishMicOwner(MicOwner.WAKE_DETECTOR)
        assertEquals(VoiceLifecycleState.WAKE_STANDBY, HumeraServiceBus.voiceLifecycleState.value)
        assertEquals(MicOwner.WAKE_DETECTOR, HumeraServiceBus.micOwner.value)

        HumeraServiceBus.publishVoiceLifecycle(VoiceLifecycleState.WAKE_DETECTED)
        HumeraServiceBus.publishMicOwner(MicOwner.NONE)
        HumeraServiceBus.publishVoiceLifecycle(VoiceLifecycleState.COMMAND_CAPTURE)
        HumeraServiceBus.publishMicOwner(MicOwner.SPEECH_RECOGNIZER)
        assertEquals(VoiceLifecycleState.COMMAND_CAPTURE, HumeraServiceBus.voiceLifecycleState.value)
        assertEquals(MicOwner.SPEECH_RECOGNIZER, HumeraServiceBus.micOwner.value)

        HumeraServiceBus.publishMicOwner(MicOwner.NONE)
        HumeraServiceBus.publishVoiceLifecycle(VoiceLifecycleState.IDLE)
    }

    // -------------------------------------------------------------------------
    // PART 2: Dual-Layer Screen Vision (System A Accessibility + System B MediaProjection)
    // -------------------------------------------------------------------------

    @Test
    fun screenVisionSystemA_extractsStructuredContextRedactsSensitiveFieldsAndInvalidatesCache() {
        val root = AccessibilityNodeInfo()
        root.packageName = "com.example.shop"
        root.className = "android.widget.LinearLayout"

        val titleNode = AccessibilityNodeInfo()
        titleNode.packageName = "com.example.shop"
        titleNode.text = "Checkout Summary"
        titleNode.viewIdResourceName = "com.example.shop:id/toolbar_title"

        val buttonNode = AccessibilityNodeInfo()
        buttonNode.packageName = "com.example.shop"
        buttonNode.text = "Place Order"
        buttonNode.className = "android.widget.Button"
        buttonNode.isClickable = true
        buttonNode.setBoundsInScreen(Rect(40, 800, 1040, 940))

        val passwordNode = AccessibilityNodeInfo()
        passwordNode.packageName = "com.example.shop"
        passwordNode.text = "SuperSecretPass!99"
        passwordNode.isPassword = true
        passwordNode.isEditable = true

        val otpNode = AccessibilityNodeInfo()
        otpNode.packageName = "com.example.shop"
        otpNode.text = "Enter OTP 482910 to verify"

        shadowOf(root).addChild(titleNode)
        shadowOf(root).addChild(buttonNode)
        shadowOf(root).addChild(passwordNode)
        shadowOf(root).addChild(otpNode)

        val ctx = HumeraAccessibilityService.extractScreenContextFromNode(
            root = root,
            resolveAppName = { "Demo Shop" }
        )

        assertEquals("com.example.shop", ctx.packageName)
        assertEquals("Demo Shop", ctx.applicationName)
        assertEquals("Checkout Summary", ctx.screenTitle)
        assertTrue(ctx.visibleText.contains("Checkout Summary"))
        assertTrue(ctx.visibleText.contains("Place Order"))
        assertTrue("Password and OTP fields must be flagged as redacted", ctx.redactedSensitiveFields)
        assertFalse(ctx.visibleText.any { it.contains("SuperSecretPass") })
        assertFalse(ctx.visibleText.any { it.contains("482910") })
        assertEquals(1, ctx.interactiveElements.size)
        assertEquals("Place Order", ctx.interactiveElements.first().displayLabel)
        assertEquals(40, ctx.interactiveElements.first().bounds.left)
        assertEquals(940, ctx.interactiveElements.first().bounds.bottom)

        // Verify cache invalidation clears stale context
        HumeraAccessibilityService.updateCachedScreenContextForTest(ctx)
        assertNotNull(HumeraAccessibilityService.latestScreenContext.value)
        HumeraAccessibilityService.invalidateScreenContextCache("test_window_switch")
        assertNull(HumeraAccessibilityService.latestScreenContext.value)
    }

    @Test
    fun screenVisionSystemB_reusesSinglePersistentVirtualDisplayRebuildsOnResizeAndHandlesRevocation() = runTest {
        val createdPipelines = mutableListOf<FakeCapturePipeline>()
        ScreenCaptureSessionHolder.pipelineFactoryOverride = object : CapturePipelineFactory {
            override fun create(
                projection: ProjectionSessionHandle,
                width: Int,
                height: Int,
                densityDpi: Int,
                handler: Handler
            ): PersistentCapturePipeline {
                val pipeline = FakeCapturePipeline(width, height)
                createdPipelines.add(pipeline)
                return pipeline
            }
        }

        val service = Robolectric.buildService(ScreenCaptureService::class.java).create().get()
        val fakeProjection = FakeProjectionSessionHandle()
        val attached = service.attachProjectionHandle(fakeProjection, singleAppMode = false)

        assertTrue("Projection should attach cleanly", attached)
        assertNotNull("MediaProjection.Callback must be registered", fakeProjection.registeredCallback)
        assertTrue(ScreenCaptureSessionHolder.isProjectionActive.value)
        assertEquals(ScreenVisionState.ACTIVE, ScreenCaptureSessionHolder.screenVisionStatus.value.state)
        assertEquals(1, ScreenCaptureSessionHolder.virtualDisplayCreationCount)

        // Capture 3 sequential frames — MUST reuse the SINGLE persistent VirtualDisplay!
        repeat(3) {
            val frame = service.captureSingleFrame(forceFresh = true)
            assertNotNull("Expected non-null captured bitmap", frame)
            frame?.recycle()
        }
        assertEquals(
            "Single persistent VirtualDisplay must be reused across all frame captures",
            1,
            ScreenCaptureSessionHolder.virtualDisplayCreationCount
        )
        assertEquals(3, ScreenCaptureSessionHolder.screenVisionStatus.value.framesCapturedCount)

        // Simulate display rotation / resize via MediaProjection.Callback -> pipeline rebuilt ONCE & old one released
        fakeProjection.registeredCallback?.onCapturedContentResize(1200, 1600)
        assertEquals(2, ScreenCaptureSessionHolder.virtualDisplayCreationCount)
        assertTrue("Previous pipeline must be released on resize rebuild", createdPipelines[0].released)
        assertFalse(createdPipelines[1].released)

        // Simulate visibility hidden -> PAUSED, then visible -> ACTIVE
        fakeProjection.registeredCallback?.onCapturedContentVisibilityChanged(false)
        assertEquals(ScreenVisionState.PAUSED, ScreenCaptureSessionHolder.screenVisionStatus.value.state)
        fakeProjection.registeredCallback?.onCapturedContentVisibilityChanged(true)
        assertEquals(ScreenVisionState.ACTIVE, ScreenCaptureSessionHolder.screenVisionStatus.value.state)

        // Pause & Resume via service intents
        service.onStartCommand(Intent(context, ScreenCaptureService::class.java).setAction(ScreenCaptureService.ACTION_PAUSE), 0, 1)
        assertEquals(ScreenVisionState.PAUSED, ScreenCaptureSessionHolder.screenVisionStatus.value.state)
        assertNull("Paused session must not capture frames", service.captureSingleFrame(forceFresh = true))

        service.onStartCommand(Intent(context, ScreenCaptureService::class.java).setAction(ScreenCaptureService.ACTION_RESUME), 0, 2)
        assertEquals(ScreenVisionState.ACTIVE, ScreenCaptureSessionHolder.screenVisionStatus.value.state)

        // Verify FLAG_SECURE blackout detection helper
        val secureBlackBitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.BLACK)
        }
        val normalColoredBitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(42, 160, 230))
        }
        assertTrue(ScreenCaptureSessionHolder.isFrameLikelySecureBlackout(secureBlackBitmap))
        assertFalse(ScreenCaptureSessionHolder.isFrameLikelySecureBlackout(normalColoredBitmap))
        secureBlackBitmap.recycle()
        normalColoredBitmap.recycle()

        // Simulate OS MediaProjection revocation via registered MediaProjection.Callback.onStop()
        fakeProjection.registeredCallback?.onStop()

        assertFalse(ScreenCaptureSessionHolder.isProjectionActive.value)
        assertEquals(ScreenVisionState.OFF, ScreenCaptureSessionHolder.screenVisionStatus.value.state)
        assertTrue("Active pipeline must be released on revocation", createdPipelines[1].released)
        assertTrue("Projection callback must be unregistered on cleanup", fakeProjection.unregistered)
        assertTrue("Projection stop() must be invoked on cleanup", fakeProjection.stopped)
        assertTrue(
            HumeraDiagnosticsLogger.entries.value.any { it.type == DiagnosticEventType.SCREEN_PROJECTION_REVOKED }
        )
    }

    private class FakeProjectionSessionHandle : ProjectionSessionHandle {
        var registeredCallback: MediaProjection.Callback? = null
        var unregistered = false
        var stopped = false

        override fun registerCallback(callback: MediaProjection.Callback, handler: Handler) {
            registeredCallback = callback
        }

        override fun unregisterCallback(callback: MediaProjection.Callback) {
            if (registeredCallback === callback) unregistered = true
        }

        override fun stop() {
            stopped = true
        }

        override fun unwrapMediaProjection(): MediaProjection? = null
    }

    private class FakeCapturePipeline(
        override val width: Int,
        override val height: Int
    ) : PersistentCapturePipeline {
        var released = false
        override fun acquireNextBitmap(onResult: (Bitmap?) -> Unit) {
            if (released) {
                onResult(null)
                return
            }
            val bmp = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply {
                eraseColor(Color.rgb(30, 180, 220))
            }
            onResult(bmp)
        }

        override fun release() {
            released = true
        }
    }

    // -------------------------------------------------------------------------
    // PART 3: Strict Premium Neural Voice Non-Fallback, Gender Honesty & Preprocessor
    // -------------------------------------------------------------------------

    @Test
    fun strictPremiumVoice_neverSilentlyFallsBackAndAndroidGenderIsNeverFabricated() {
        val localVoice = VoiceProfile(
            id = "en-in-x-ene-local",
            displayName = "English (India) • Female",
            provider = TtsProviderType.LOCAL_DEVICE_VOICE,
            gender = VoiceGender.FEMALE,
            localeTag = "en-IN",
            languageLabel = "English (India)",
            qualityTier = VoiceQualityTier.SYSTEM_HIGH_QUALITY,
            capabilities = VoiceCapabilities.ANDROID_LOCAL,
            isInstalledLocally = true,
            isNetworkRequired = false
        )

        // Offline while Premium Neural Voice is selected -> MUST NOT silently pick localVoice
        val offlineDecision = VoiceCatalogSelector.selectBestVoice(
            preferredProvider = TtsProviderType.PREMIUM_NEURAL_VOICE,
            preferredVoiceId = "en-IN-Chirp3-HD-Aoede",
            preferredGender = VoiceGender.FEMALE,
            targetLanguageTag = "en-IN",
            cloudVoices = emptyList(),
            localVoices = listOf(localVoice),
            isCloudConfigured = true,
            isOnline = false
        )
        assertEquals(TtsProviderType.PREMIUM_NEURAL_VOICE, offlineDecision.resolvedProvider)
        assertNull(offlineDecision.selectedVoice)
        assertFalse(offlineDecision.isLanguageSupported)
        assertTrue(offlineDecision.offerLocalFallbackSwitch)

        // Empty cloud voice catalog -> MUST NOT silently pick localVoice
        val emptyCatalogDecision = VoiceCatalogSelector.selectBestVoice(
            preferredProvider = TtsProviderType.PREMIUM_NEURAL_VOICE,
            preferredVoiceId = "",
            preferredGender = VoiceGender.FEMALE,
            targetLanguageTag = "en-IN",
            cloudVoices = emptyList(),
            localVoices = listOf(localVoice),
            isCloudConfigured = true,
            isOnline = true
        )
        assertEquals(TtsProviderType.PREMIUM_NEURAL_VOICE, emptyCatalogDecision.resolvedProvider)
        assertNull(emptyCatalogDecision.selectedVoice)
        assertTrue(emptyCatalogDecision.offerLocalFallbackSwitch)

        // Truthful Android gender inference: ambiguous voice names return UNKNOWN, never fabricated
        val speechController = HumeraSpeechOutputController(context)
        try {
            assertEquals(
                VoiceGender.UNKNOWN,
                speechController.inferGenderFromAndroidVoice("en-in-x-custom-network", emptySet())
            )
            assertEquals(
                VoiceGender.FEMALE,
                speechController.inferGenderFromAndroidVoice("hi-in-x-hia-local", emptySet())
            )
            assertEquals(
                VoiceGender.MALE,
                speechController.inferGenderFromAndroidVoice("hi-in-x-hib-local", emptySet())
            )
        } finally {
            speechController.release()
        }
    }

    @Test
    fun speechPreprocessor_expandsIndianRailwaysDatesTimesAndWavHeaderPreservesSampleRate() {
        val raw = "IRCTC PNR update: Rajdhani EXP from Howrah JN departs on 15/08/2026 at 14:30 from PF 4 in 3A (WL 12), fare ₹1,250."
        val cleaned = NaturalSpeechPreprocessor.cleanForNaturalSpeech(raw, "en-IN")

        assertTrue(cleaned.contains("I R C T C"))
        assertTrue(cleaned.contains("P N R"))
        assertTrue(cleaned.contains("Express"))
        assertTrue(cleaned.contains("Junction"))
        assertTrue(cleaned.contains("15 August 2026"))
        assertTrue(cleaned.contains("2 30 PM"))
        assertTrue(cleaned.contains("Platform 4"))
        assertTrue(cleaned.contains("Third A C"))
        assertTrue(cleaned.contains("Waiting List 12"))
        assertTrue(cleaned.contains("1250 rupees"))

        // Verify genuine RIFF/WAVE header parsing preserves exact sample rate (24000 Hz) and PCM payload
        val payload = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val wavHeader = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(36 + payload.size)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16) // PCM fmt chunk size
            putShort(1) // PCM format
            putShort(1) // Mono
            putInt(24000) // Sample rate
            putInt(48000) // Byte rate
            putShort(2) // Block align
            putShort(16) // Bits per sample
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(payload.size)
        }.array()
        val combined = wavHeader + payload

        val (stripped, rate) = CloudChirpTtsClient().stripWavHeaderIfPresent(combined, 16000)
        assertEquals(24000, rate)
        assertEquals(payload.size, stripped.size)
    }

    // -------------------------------------------------------------------------
    // PART 5: Diagnostics Strict Secret Redaction & JSON Export
    // -------------------------------------------------------------------------

    @Test
    fun diagnosticsLogger_strictlyRedactsSecretsBeforeStoringAndExporting() {
        val fakeGeminiKey = "AIzaSyD1234567890ABCDEFGHIJKLMNOP"
        val fakeOpenAiKey = "sk-proj1234567890abcdefghij"
        val fakeBearer = "Bearer eyJhbGciOiJIUzI1NiJ9.secretpayload"

        HumeraDiagnosticsLogger.log(
            type = DiagnosticEventType.AI_REQUEST_STARTED,
            message = "Attempt with $fakeGeminiKey and $fakeBearer",
            metadata = mapOf(
                "altKey" to fakeOpenAiKey,
                "cred" to "password=MyTopSecret99",
                "otp" to "Your OTP is 482910"
            )
        )

        val stored = HumeraDiagnosticsLogger.entries.value.first()
        val exportedJson = HumeraDiagnosticsLogger.exportRedactedJson()
        val exportedText = HumeraDiagnosticsLogger.exportRedactedText()

        listOf(stored.message, stored.metadata.values.joinToString(" "), exportedJson, exportedText).forEach { output ->
            assertFalse("Gemini key leaked!", output.contains(fakeGeminiKey))
            assertFalse("OpenAI key leaked!", output.contains(fakeOpenAiKey))
            assertFalse("Bearer token leaked!", output.contains("secretpayload"))
            assertFalse("Password leaked!", output.contains("MyTopSecret99"))
            assertFalse("OTP leaked!", output.contains("482910"))
        }
        assertTrue(exportedJson.contains("\"redacted\": true"))
    }
}
