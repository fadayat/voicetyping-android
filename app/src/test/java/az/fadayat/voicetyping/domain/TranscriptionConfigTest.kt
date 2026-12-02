package az.fadayat.voicetyping.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TranscriptionConfigTest {
    @Test
    fun normalizesVocabularyAndKeepsFirstCaseVariant() {
        val config = TranscriptionConfig(
            customVocabulary = listOf(" Gemini ", "", "gemini", "Kubernetes", "  BigQuery"),
        ).normalized()

        assertEquals(listOf("Gemini", "Kubernetes", "BigQuery"), config.customVocabulary)
    }

    @Test
    fun limitsVocabularyToRecommendedOneHundredTerms() {
        val config = TranscriptionConfig(
            customVocabulary = List(150) { index -> "term-$index" },
        ).normalized()

        assertEquals(TranscriptionConfig.MAX_VOCABULARY_TERMS, config.customVocabulary.size)
        assertEquals("term-99", config.customVocabulary.last())
    }

    @Test
    fun invalidPersistedValuesFallBackToAzerbaijaniAndVerbatim() {
        assertEquals(
            TranscriptionLanguage.AZERBAIJANI,
            TranscriptionLanguage.fromPersistedValue("unknown"),
        )
        assertEquals(
            TranscriptionMode.VERBATIM,
            TranscriptionMode.fromPersistedValue("unknown"),
        )
    }

    @Test
    fun exposesExpectedLanguageHintsForAllInitialLanguages() {
        assertEquals(null, TranscriptionLanguage.AUTO.languageCode)
        assertEquals("az-AZ", TranscriptionLanguage.AZERBAIJANI.languageCode)
        assertEquals("en-US", TranscriptionLanguage.ENGLISH.languageCode)
        assertEquals("tr-TR", TranscriptionLanguage.TURKISH.languageCode)
        assertEquals("ru-RU", TranscriptionLanguage.RUSSIAN.languageCode)
        assertEquals("ar-EG", TranscriptionLanguage.ARABIC.languageCode)
    }

    @Test
    fun effectiveLanguageCodesIncludeEnglishWhenCodeSwitchingEnabled() {
        assertEquals(
            listOf("az-AZ", "en-US"),
            TranscriptionConfig(
                language = TranscriptionLanguage.AZERBAIJANI,
                codeSwitchingEnglish = true,
            ).effectiveLanguageCodes(),
        )
        assertEquals(
            listOf("az-AZ"),
            TranscriptionConfig(
                language = TranscriptionLanguage.AZERBAIJANI,
                codeSwitchingEnglish = false,
            ).effectiveLanguageCodes(),
        )
        assertEquals(
            listOf("en-US"),
            TranscriptionConfig(
                language = TranscriptionLanguage.ENGLISH,
                codeSwitchingEnglish = true,
            ).effectiveLanguageCodes(),
        )
        assertEquals(
            emptyList<String>(),
            TranscriptionConfig(
                language = TranscriptionLanguage.AUTO,
                codeSwitchingEnglish = true,
            ).effectiveLanguageCodes(),
        )
    }

    @Test
    fun defaultsStayOpenEnableCodeSwitchingAndKeepAutoStartAndPreviewOptIn() {
        val defaults = TranscriptionConfig()
        assertTrue(defaults.codeSwitchingEnglish)
        assertFalse(defaults.autoReturnToPreviousKeyboard)
        assertFalse(defaults.autoStartOnOpen)
        assertFalse(defaults.showLivePreview)
        assertFalse(defaults.preferBluetoothMic)
    }
}
