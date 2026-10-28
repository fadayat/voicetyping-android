package az.fadayat.voicetyping.domain

import java.util.Locale

data class TranscriptionConfig(
    val language: TranscriptionLanguage = TranscriptionLanguage.AZERBAIJANI,
    val mode: TranscriptionMode = TranscriptionMode.VERBATIM,
    val customVocabulary: List<String> = emptyList(),
) {
    fun normalized(): TranscriptionConfig = copy(
        customVocabulary = normalizeVocabulary(customVocabulary),
    )

    companion object {
        const val MAX_VOCABULARY_TERMS = 100
        private const val MAX_TERM_LENGTH = 100

        fun normalizeVocabulary(values: Iterable<String>): List<String> {
            val seen = mutableSetOf<String>()
            return values.asSequence()
                .map(String::trim)
                .filter { it.isNotEmpty() && it.length <= MAX_TERM_LENGTH }
                .filter { value -> seen.add(value.lowercase(Locale.ROOT)) }
                .take(MAX_VOCABULARY_TERMS)
                .toList()
        }
    }
}

enum class TranscriptionLanguage(
    val persistedValue: String,
    val languageCode: String?,
) {
    AUTO("auto", null),
    AZERBAIJANI("az", "az-AZ"),
    ENGLISH("en", "en-US"),
    TURKISH("tr", "tr-TR"),
    RUSSIAN("ru", "ru-RU"),
    ARABIC("ar", "ar-EG"),
    ;

    companion object {
        fun fromPersistedValue(value: String?): TranscriptionLanguage =
            entries.firstOrNull { it.persistedValue == value } ?: AZERBAIJANI
    }
}

enum class TranscriptionMode(
    val liveApiValue: String,
    val batchApiValue: String,
) {
    VERBATIM("VERBATIM", "verbatim"),
    SMART("SMART", "smart"),
    ;

    companion object {
        fun fromPersistedValue(value: String?): TranscriptionMode =
            entries.firstOrNull { it.name == value } ?: VERBATIM
    }
}
