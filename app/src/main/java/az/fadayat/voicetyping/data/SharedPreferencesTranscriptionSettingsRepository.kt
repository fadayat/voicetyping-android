package az.fadayat.voicetyping.data

import android.content.Context
import az.fadayat.voicetyping.domain.TranscriptionConfig
import az.fadayat.voicetyping.domain.TranscriptionLanguage
import az.fadayat.voicetyping.domain.TranscriptionMode
import az.fadayat.voicetyping.domain.TranscriptionSettingsRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import org.json.JSONArray

@Singleton
class SharedPreferencesTranscriptionSettingsRepository @Inject constructor(
    @ApplicationContext context: Context,
) : TranscriptionSettingsRepository {
    private val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    override fun get(): TranscriptionConfig {
        val vocabulary = runCatching {
            val values = preferences.getString(CUSTOM_VOCABULARY, null) ?: return@runCatching emptyList()
            val array = JSONArray(values)
            List(array.length()) { index -> array.getString(index) }
        }.getOrDefault(emptyList())

        return TranscriptionConfig(
            language = TranscriptionLanguage.fromPersistedValue(
                preferences.getString(LANGUAGE, null),
            ),
            mode = TranscriptionMode.fromPersistedValue(
                preferences.getString(MODE, null),
            ),
            customVocabulary = vocabulary,
            codeSwitchingEnglish = preferences.getBoolean(CODE_SWITCHING_ENGLISH, true),
            autoReturnToPreviousKeyboard = preferences.getBoolean(AUTO_RETURN_KEYBOARD, false),
            autoStartOnOpen = preferences.getBoolean(AUTO_START_ON_OPEN, false),
            showLivePreview = preferences.getBoolean(LIVE_STREAMING_PREVIEW, false),
            preferBluetoothMic = preferences.getBoolean(PREFER_BLUETOOTH_MIC, false),
        ).normalized()
    }

    override fun save(config: TranscriptionConfig) {
        val normalized = config.normalized()
        val vocabulary = JSONArray().apply {
            normalized.customVocabulary.forEach(::put)
        }
        preferences.edit()
            .putString(LANGUAGE, normalized.language.persistedValue)
            .putString(MODE, normalized.mode.name)
            .putString(CUSTOM_VOCABULARY, vocabulary.toString())
            .putBoolean(CODE_SWITCHING_ENGLISH, normalized.codeSwitchingEnglish)
            .putBoolean(AUTO_RETURN_KEYBOARD, normalized.autoReturnToPreviousKeyboard)
            .putBoolean(AUTO_START_ON_OPEN, normalized.autoStartOnOpen)
            .putBoolean(LIVE_STREAMING_PREVIEW, normalized.showLivePreview)
            .putBoolean(PREFER_BLUETOOTH_MIC, normalized.preferBluetoothMic)
            .apply()
    }

    companion object {
        private const val PREFERENCES = "transcription_settings"
        private const val LANGUAGE = "language"
        private const val MODE = "mode"
        private const val CUSTOM_VOCABULARY = "custom_vocabulary"
        private const val CODE_SWITCHING_ENGLISH = "code_switching_english"
        private const val AUTO_RETURN_KEYBOARD = "auto_return_keyboard"
        private const val AUTO_START_ON_OPEN = "auto_start_on_open"
        private const val LIVE_STREAMING_PREVIEW = "live_streaming_preview"
        private const val PREFER_BLUETOOTH_MIC = "prefer_bluetooth_mic"
    }
}
