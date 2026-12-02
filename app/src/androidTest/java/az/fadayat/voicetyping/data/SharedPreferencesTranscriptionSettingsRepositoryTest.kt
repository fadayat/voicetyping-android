package az.fadayat.voicetyping.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import az.fadayat.voicetyping.domain.TranscriptionConfig
import az.fadayat.voicetyping.domain.TranscriptionLanguage
import az.fadayat.voicetyping.domain.TranscriptionMode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SharedPreferencesTranscriptionSettingsRepositoryTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var repository: SharedPreferencesTranscriptionSettingsRepository

    @Before
    fun setUp() {
        clearPreferences()
        repository = SharedPreferencesTranscriptionSettingsRepository(context)
    }

    @After
    fun tearDown() {
        clearPreferences()
    }

    @Test
    fun savesAndRestoresMultilingualSettings() {
        val expected = TranscriptionConfig(
            language = TranscriptionLanguage.ARABIC,
            mode = TranscriptionMode.SMART,
            customVocabulary = listOf("VoiceTyping", "BigQuery"),
            codeSwitchingEnglish = false,
            autoReturnToPreviousKeyboard = true,
            autoStartOnOpen = true,
            showLivePreview = true,
            preferBluetoothMic = true,
        )

        repository.save(expected)

        assertEquals(expected, repository.get())
    }

    @Test
    fun defaultsToAzerbaijaniVerbatimStayOpenAndOptInFeatures() {
        val defaults = repository.get()
        assertEquals(TranscriptionConfig(), defaults)
        org.junit.Assert.assertFalse(defaults.autoReturnToPreviousKeyboard)
        org.junit.Assert.assertFalse(defaults.autoStartOnOpen)
        org.junit.Assert.assertFalse(defaults.showLivePreview)
        org.junit.Assert.assertFalse(defaults.preferBluetoothMic)
    }

    private fun clearPreferences() {
        context.getSharedPreferences("transcription_settings", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }
}
