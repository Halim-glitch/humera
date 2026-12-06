package com.example.data.local

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.ai.gemini.HumeraModelConfig
import com.example.ai.provider.AiProviderType
import com.example.domain.models.HumeraSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.humeraDataStore: DataStore<Preferences> by preferencesDataStore(name = "humera_preferences")

class HumeraPreferencesRepository(private val context: Context) {

    private object Keys {
        val SELECTED_PROVIDER = stringPreferencesKey("selected_provider")
        val SELECTED_MODEL = stringPreferencesKey("selected_model")
        val CUSTOM_PROVIDER_BASE_URL = stringPreferencesKey("custom_provider_base_url")
        val CREATIVITY = floatPreferencesKey("creativity")
        val MAX_OUTPUT_TOKENS = intPreferencesKey("max_output_tokens")
        val RESPONSE_LENGTH = stringPreferencesKey("response_length")
        val PERSONALITY_PRESET = stringPreferencesKey("personality_preset")
        val CUSTOM_SYSTEM_PROMPT = stringPreferencesKey("custom_system_prompt")
        val MEMORY_ENABLED = booleanPreferencesKey("memory_enabled")
        val AUTO_MODEL_SWITCH = booleanPreferencesKey("auto_model_switch")
        val MAX_FALLBACK_ATTEMPTS = intPreferencesKey("max_fallback_attempts")
        val PREFERRED_MODEL_PRIORITY = stringPreferencesKey("preferred_model_priority")
        val MODEL_CACHE_TTL_MINUTES = intPreferencesKey("model_cache_ttl_minutes")
        val RATE_LIMIT_COOLDOWN_SECONDS = intPreferencesKey("rate_limit_cooldown_seconds")

        // Voice Studio keys
        val TTS_PROVIDER = stringPreferencesKey("tts_provider")
        val SELECTED_VOICE_ID = stringPreferencesKey("selected_voice_id")
        val SELECTED_VOICE_GENDER = stringPreferencesKey("selected_voice_gender")
        val SELECTED_VOICE_LANGUAGE = stringPreferencesKey("selected_voice_language")
        val VOICE_AUTO_LANGUAGE_DETECT = booleanPreferencesKey("voice_auto_language_detect")
        val VOICE_STYLE = stringPreferencesKey("voice_style")
        val CLOUD_TTS_PROXY_URL = stringPreferencesKey("cloud_tts_proxy_url")
        val CLOUD_TTS_AUTH_TOKEN = stringPreferencesKey("cloud_tts_auth_token")

        val WAKE_PHRASE = stringPreferencesKey("wake_phrase")
        val WAKE_SENSITIVITY = floatPreferencesKey("wake_sensitivity")
        val ASSISTANT_LANGUAGE = stringPreferencesKey("assistant_language")
        val SPEAKING_SPEED = floatPreferencesKey("speaking_speed")
        val SPEAKING_VOLUME = floatPreferencesKey("speaking_volume")
        val VOICE_ACTIVATION = booleanPreferencesKey("voice_activation")
        val BACKGROUND_ASSISTANT_ENABLED = booleanPreferencesKey("background_assistant_enabled")
        val CONTINUOUS_CONVERSATION = booleanPreferencesKey("continuous_conversation")
        val NOISE_SUPPRESSION = booleanPreferencesKey("noise_suppression")
        val INTERRUPT_MODE = booleanPreferencesKey("interrupt_mode")

        val FLOATING_BUBBLE = booleanPreferencesKey("floating_bubble")
        val BUBBLE_SIZE = floatPreferencesKey("bubble_size")
        val BUBBLE_ALPHA = floatPreferencesKey("bubble_alpha")
        val ANIMATION_SPEED = floatPreferencesKey("animation_speed")
        val EDGE_SNAPPING = booleanPreferencesKey("edge_snapping")
        val IDLE_ANIMATION = booleanPreferencesKey("idle_animation")
        val BUBBLE_POS_X = intPreferencesKey("bubble_pos_x")
        val BUBBLE_POS_Y = intPreferencesKey("bubble_pos_y")

        val MAX_CONCURRENT_API = intPreferencesKey("max_concurrent_api")
        val MAX_TASK_COUNT = intPreferencesKey("max_task_count")
        val ACTION_TIMEOUT_SEC = intPreferencesKey("action_timeout_sec")
        val RETRY_COUNT = intPreferencesKey("retry_count")
        val CONFIRM_SENSITIVE = booleanPreferencesKey("confirm_sensitive")

        val LOCAL_ONLY_MODE = booleanPreferencesKey("local_only_mode")
        val SCREEN_SHARING = booleanPreferencesKey("screen_sharing")
        val LIVE_SCREEN_VISION = booleanPreferencesKey("live_screen_vision")
        val SCREEN_VISION_ENABLED = booleanPreferencesKey("screen_vision_enabled")
        val ALLOW_AI_SCREENSHOT_PROCESSING = booleanPreferencesKey("allow_ai_screenshot_processing")
        val ADAPTIVE_SCREEN_MONITORING = booleanPreferencesKey("adaptive_screen_monitoring")
        val LOCK_SCREEN_ASSISTANT = booleanPreferencesKey("lock_screen_assistant_enabled")
        val MIC_ALLOWED = booleanPreferencesKey("mic_allowed")
        val CAMERA_ALLOWED = booleanPreferencesKey("camera_allowed")
        val PERSONALIZATION = booleanPreferencesKey("personalization")
        val PREFERRED_USER_NAME = stringPreferencesKey("preferred_user_name")
        val DATA_RETENTION_DAYS = intPreferencesKey("data_retention_days")
        val ONBOARDING_COMPLETED = booleanPreferencesKey("onboarding_completed")

        val FAVORITE_PACKAGES = stringSetPreferencesKey("favorite_packages")
        val APP_ALIASES = stringSetPreferencesKey("app_aliases")
    }

    private fun decodeSettings(prefs: Preferences): HumeraSettings {
        val providerId = prefs[Keys.SELECTED_PROVIDER] ?: AiProviderType.GEMINI.id
        val provider = AiProviderType.fromId(providerId)
        val rawModel = prefs[Keys.SELECTED_MODEL] ?: provider.defaultModel
        val sanitizedModel = HumeraModelConfig.resolveModel(provider, rawModel)
        return HumeraSettings(
            selectedProvider = provider.id,
            selectedModel = sanitizedModel,
            customProviderBaseUrl = prefs[Keys.CUSTOM_PROVIDER_BASE_URL] ?: "",
            creativity = prefs[Keys.CREATIVITY] ?: 0.7f,
            maxOutputTokens = prefs[Keys.MAX_OUTPUT_TOKENS] ?: 2048,
            responseLength = prefs[Keys.RESPONSE_LENGTH] ?: "Balanced",
            personalityPreset = prefs[Keys.PERSONALITY_PRESET] ?: "Jarvis Precision",
            customSystemPrompt = prefs[Keys.CUSTOM_SYSTEM_PROMPT] ?: "",
            memoryEnabled = prefs[Keys.MEMORY_ENABLED] ?: true,
            autoModelSwitchEnabled = prefs[Keys.AUTO_MODEL_SWITCH] ?: true,
            maxFallbackAttempts = (prefs[Keys.MAX_FALLBACK_ATTEMPTS] ?: 8).coerceIn(1, 16),
            preferredModelPriority = prefs[Keys.PREFERRED_MODEL_PRIORITY]
                ?: "gemini-3.8-flash,gemini-3.5-flash-lite,gemini-3.1-flash-lite,gemini-4-hydrogen,gemini-2.5-flash,gemini-2.5-flash-lite",
            modelCacheTtlMinutes = (prefs[Keys.MODEL_CACHE_TTL_MINUTES] ?: 30).coerceIn(5, 180),
            rateLimitCooldownSeconds = (prefs[Keys.RATE_LIMIT_COOLDOWN_SECONDS] ?: 30).coerceIn(10, 180),
            ttsProvider = prefs[Keys.TTS_PROVIDER] ?: "LOCAL_DEVICE_VOICE",
            selectedVoiceId = prefs[Keys.SELECTED_VOICE_ID] ?: "",
            selectedVoiceGender = prefs[Keys.SELECTED_VOICE_GENDER] ?: "FEMALE",
            selectedVoiceLanguage = prefs[Keys.SELECTED_VOICE_LANGUAGE] ?: "en-IN",
            voiceAutoLanguageDetect = prefs[Keys.VOICE_AUTO_LANGUAGE_DETECT] ?: true,
            voiceStyle = prefs[Keys.VOICE_STYLE] ?: "Conversational",
            cloudTtsProxyUrl = prefs[Keys.CLOUD_TTS_PROXY_URL] ?: "",
            cloudTtsAuthToken = prefs[Keys.CLOUD_TTS_AUTH_TOKEN] ?: "",
            wakePhrase = prefs[Keys.WAKE_PHRASE] ?: "Hey Humera",
            wakeSensitivity = prefs[Keys.WAKE_SENSITIVITY] ?: 0.7f,
            assistantLanguage = prefs[Keys.ASSISTANT_LANGUAGE] ?: "Auto",
            speakingSpeed = prefs[Keys.SPEAKING_SPEED] ?: 1.0f,
            speakingVolume = prefs[Keys.SPEAKING_VOLUME] ?: 0.92f,
            voiceActivationEnabled = prefs[Keys.VOICE_ACTIVATION] ?: false,
            backgroundAssistantEnabled = prefs[Keys.BACKGROUND_ASSISTANT_ENABLED] ?: false,
            continuousConversationEnabled = prefs[Keys.CONTINUOUS_CONVERSATION] ?: false,
            noiseSuppressionEnabled = prefs[Keys.NOISE_SUPPRESSION] ?: true,
            interruptModeEnabled = prefs[Keys.INTERRUPT_MODE] ?: true,
            floatingBubbleEnabled = prefs[Keys.FLOATING_BUBBLE] ?: false,
            bubbleSizeDp = prefs[Keys.BUBBLE_SIZE] ?: 64f,
            bubbleAlpha = prefs[Keys.BUBBLE_ALPHA] ?: 0.92f,
            animationSpeed = prefs[Keys.ANIMATION_SPEED] ?: 1.0f,
            edgeSnappingEnabled = prefs[Keys.EDGE_SNAPPING] ?: true,
            idleAnimationEnabled = prefs[Keys.IDLE_ANIMATION] ?: true,
            bubblePosX = prefs[Keys.BUBBLE_POS_X] ?: 24,
            bubblePosY = prefs[Keys.BUBBLE_POS_Y] ?: 360,
            maxConcurrentApiRequests = prefs[Keys.MAX_CONCURRENT_API] ?: 3,
            maxTaskCount = prefs[Keys.MAX_TASK_COUNT] ?: 10,
            actionTimeoutSeconds = prefs[Keys.ACTION_TIMEOUT_SEC] ?: 15,
            retryCount = prefs[Keys.RETRY_COUNT] ?: 1,
            confirmSensitiveActions = prefs[Keys.CONFIRM_SENSITIVE] ?: true,
            localOnlyMode = prefs[Keys.LOCAL_ONLY_MODE] ?: false,
            screenSharingEnabled = prefs[Keys.SCREEN_SHARING] ?: false,
            liveScreenVisionEnabled = prefs[Keys.LIVE_SCREEN_VISION] ?: false,
            screenVisionEnabled = prefs[Keys.SCREEN_VISION_ENABLED] ?: true,
            allowAiScreenshotProcessing = prefs[Keys.ALLOW_AI_SCREENSHOT_PROCESSING] ?: true,
            adaptiveScreenMonitoring = prefs[Keys.ADAPTIVE_SCREEN_MONITORING] ?: true,
            lockScreenAssistantEnabled = prefs[Keys.LOCK_SCREEN_ASSISTANT] ?: false,
            microphoneAllowed = prefs[Keys.MIC_ALLOWED] ?: true,
            cameraAllowed = prefs[Keys.CAMERA_ALLOWED] ?: true,
            personalizationEnabled = prefs[Keys.PERSONALIZATION] ?: true,
            preferredUserName = prefs[Keys.PREFERRED_USER_NAME] ?: "",
            dataRetentionDays = prefs[Keys.DATA_RETENTION_DAYS] ?: 30,
            onboardingCompleted = prefs[Keys.ONBOARDING_COMPLETED] ?: false
        )
    }

    val settingsFlow: Flow<HumeraSettings> = context.humeraDataStore.data.map(::decodeSettings)

    val favoritePackagesFlow: Flow<Set<String>> = context.humeraDataStore.data.map { prefs ->
        prefs[Keys.FAVORITE_PACKAGES] ?: emptySet()
    }

    val appAliasesFlow: Flow<Map<String, String>> = context.humeraDataStore.data.map { prefs ->
        (prefs[Keys.APP_ALIASES] ?: emptySet()).mapNotNull { entry ->
            val idx = entry.indexOf('=')
            if (idx > 0 && idx < entry.lastIndex) {
                entry.substring(0, idx) to entry.substring(idx + 1)
            } else null
        }.toMap()
    }

    suspend fun updateSettings(transform: (HumeraSettings) -> HumeraSettings) {
        context.humeraDataStore.edit { prefs ->
            val current = decodeSettings(prefs)
            val updated = transform(current)
            prefs[Keys.SELECTED_PROVIDER] = updated.selectedProvider
            prefs[Keys.SELECTED_MODEL] = updated.selectedModel
            prefs[Keys.CUSTOM_PROVIDER_BASE_URL] = updated.customProviderBaseUrl
            prefs[Keys.CREATIVITY] = updated.creativity
            prefs[Keys.MAX_OUTPUT_TOKENS] = updated.maxOutputTokens
            prefs[Keys.RESPONSE_LENGTH] = updated.responseLength
            prefs[Keys.PERSONALITY_PRESET] = updated.personalityPreset
            prefs[Keys.CUSTOM_SYSTEM_PROMPT] = updated.customSystemPrompt
            prefs[Keys.MEMORY_ENABLED] = updated.memoryEnabled
            prefs[Keys.AUTO_MODEL_SWITCH] = updated.autoModelSwitchEnabled
            prefs[Keys.MAX_FALLBACK_ATTEMPTS] = updated.maxFallbackAttempts.coerceIn(1, 16)
            prefs[Keys.PREFERRED_MODEL_PRIORITY] = updated.preferredModelPriority
            prefs[Keys.MODEL_CACHE_TTL_MINUTES] = updated.modelCacheTtlMinutes.coerceIn(5, 180)
            prefs[Keys.RATE_LIMIT_COOLDOWN_SECONDS] = updated.rateLimitCooldownSeconds.coerceIn(10, 180)
            prefs[Keys.TTS_PROVIDER] = updated.ttsProvider
            prefs[Keys.SELECTED_VOICE_ID] = updated.selectedVoiceId
            prefs[Keys.SELECTED_VOICE_GENDER] = updated.selectedVoiceGender
            prefs[Keys.SELECTED_VOICE_LANGUAGE] = updated.selectedVoiceLanguage
            prefs[Keys.VOICE_AUTO_LANGUAGE_DETECT] = updated.voiceAutoLanguageDetect
            prefs[Keys.VOICE_STYLE] = updated.voiceStyle
            prefs[Keys.CLOUD_TTS_PROXY_URL] = updated.cloudTtsProxyUrl
            prefs[Keys.CLOUD_TTS_AUTH_TOKEN] = updated.cloudTtsAuthToken
            prefs[Keys.WAKE_PHRASE] = updated.wakePhrase
            prefs[Keys.WAKE_SENSITIVITY] = updated.wakeSensitivity
            prefs[Keys.ASSISTANT_LANGUAGE] = updated.assistantLanguage
            prefs[Keys.SPEAKING_SPEED] = updated.speakingSpeed
            prefs[Keys.SPEAKING_VOLUME] = updated.speakingVolume
            prefs[Keys.VOICE_ACTIVATION] = updated.voiceActivationEnabled
            prefs[Keys.BACKGROUND_ASSISTANT_ENABLED] = updated.backgroundAssistantEnabled
            prefs[Keys.CONTINUOUS_CONVERSATION] = updated.continuousConversationEnabled
            prefs[Keys.NOISE_SUPPRESSION] = updated.noiseSuppressionEnabled
            prefs[Keys.INTERRUPT_MODE] = updated.interruptModeEnabled
            prefs[Keys.FLOATING_BUBBLE] = updated.floatingBubbleEnabled
            prefs[Keys.BUBBLE_SIZE] = updated.bubbleSizeDp
            prefs[Keys.BUBBLE_ALPHA] = updated.bubbleAlpha
            prefs[Keys.ANIMATION_SPEED] = updated.animationSpeed
            prefs[Keys.EDGE_SNAPPING] = updated.edgeSnappingEnabled
            prefs[Keys.IDLE_ANIMATION] = updated.idleAnimationEnabled
            prefs[Keys.BUBBLE_POS_X] = updated.bubblePosX
            prefs[Keys.BUBBLE_POS_Y] = updated.bubblePosY
            prefs[Keys.MAX_CONCURRENT_API] = updated.maxConcurrentApiRequests
            prefs[Keys.MAX_TASK_COUNT] = updated.maxTaskCount
            prefs[Keys.ACTION_TIMEOUT_SEC] = updated.actionTimeoutSeconds
            prefs[Keys.RETRY_COUNT] = updated.retryCount
            prefs[Keys.CONFIRM_SENSITIVE] = updated.confirmSensitiveActions
            prefs[Keys.LOCAL_ONLY_MODE] = updated.localOnlyMode
            prefs[Keys.SCREEN_SHARING] = updated.screenSharingEnabled
            prefs[Keys.LIVE_SCREEN_VISION] = updated.liveScreenVisionEnabled
            prefs[Keys.SCREEN_VISION_ENABLED] = updated.screenVisionEnabled
            prefs[Keys.ALLOW_AI_SCREENSHOT_PROCESSING] = updated.allowAiScreenshotProcessing
            prefs[Keys.ADAPTIVE_SCREEN_MONITORING] = updated.adaptiveScreenMonitoring
            prefs[Keys.LOCK_SCREEN_ASSISTANT] = updated.lockScreenAssistantEnabled
            prefs[Keys.MIC_ALLOWED] = updated.microphoneAllowed
            prefs[Keys.CAMERA_ALLOWED] = updated.cameraAllowed
            prefs[Keys.PERSONALIZATION] = updated.personalizationEnabled
            prefs[Keys.PREFERRED_USER_NAME] = updated.preferredUserName
            prefs[Keys.DATA_RETENTION_DAYS] = updated.dataRetentionDays
            prefs[Keys.ONBOARDING_COMPLETED] = updated.onboardingCompleted
        }
    }

    suspend fun saveBubblePosition(x: Int, y: Int) {
        context.humeraDataStore.edit { prefs ->
            prefs[Keys.BUBBLE_POS_X] = x
            prefs[Keys.BUBBLE_POS_Y] = y
        }
    }

    suspend fun toggleFavoriteApp(packageName: String) {
        context.humeraDataStore.edit { prefs ->
            val set = (prefs[Keys.FAVORITE_PACKAGES] ?: emptySet()).toMutableSet()
            if (!set.add(packageName)) set.remove(packageName)
            prefs[Keys.FAVORITE_PACKAGES] = set
        }
    }

    suspend fun setAppAlias(alias: String, packageName: String) {
        val cleanAlias = alias.trim().lowercase()
        if (cleanAlias.isEmpty()) return
        context.humeraDataStore.edit { prefs ->
            val current = (prefs[Keys.APP_ALIASES] ?: emptySet())
                .filterNot { it.endsWith("=$packageName") || it.startsWith("$cleanAlias=") }
                .toMutableSet()
            current.add("$cleanAlias=$packageName")
            prefs[Keys.APP_ALIASES] = current
        }
    }

    suspend fun clearAllPreferences() {
        context.humeraDataStore.edit { it.clear() }
    }
}
