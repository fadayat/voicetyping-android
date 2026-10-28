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
            .apply()
    }

    companion object {
        private const val PREFERENCES = "transcription_settings"
        private const val LANGUAGE = "language"
        private const val MODE = "mode"
        private const val CUSTOM_VOCABULARY = "custom_vocabulary"
    }
}
