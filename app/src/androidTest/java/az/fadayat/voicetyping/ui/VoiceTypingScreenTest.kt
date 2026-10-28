package az.fadayat.voicetyping.ui

import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.remember
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import az.fadayat.voicetyping.VoiceTypingScreen
import az.fadayat.voicetyping.domain.TranscriptionConfig
import az.fadayat.voicetyping.domain.TranscriptionLanguage
import az.fadayat.voicetyping.domain.TranscriptionMode
import az.fadayat.voicetyping.ui.theme.VoiceTypingTheme
import org.junit.Rule
import org.junit.Test

class VoiceTypingScreenTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun keyboardButtonDisabledUntilSetupIsComplete() {
        composeRule.setContent {
            VoiceTypingTheme {
                VoiceTypingScreen(
                    state = MainUiState(),
                    snackbarHostState = remember { SnackbarHostState() },
                    onSaveApiKey = {},
                    onClearApiKey = {},
                    onSaveTranscriptionSettings = {},
                    onRequestMicrophone = {},
                    onOpenKeyboardSettings = {},
                    onChooseKeyboard = {},
                )
            }
        }

        composeRule.onNodeWithText(
            "Keep Gboard installed. Select VoiceTyping when you want to dictate; it returns to your previous keyboard after inserting the text.",
        )
            .assertIsDisplayed()
        composeRule.onNodeWithText("Select VoiceTyping keyboard").assertIsNotEnabled()
    }

    @Test
    fun keyboardButtonEnabledWhenSetupIsComplete() {
        composeRule.setContent {
            VoiceTypingTheme {
                VoiceTypingScreen(
                    state = MainUiState(
                        hasApiKey = true,
                        hasMicrophonePermission = true,
                        isImeEnabled = true,
                    ),
                    snackbarHostState = remember { SnackbarHostState() },
                    onSaveApiKey = {},
                    onClearApiKey = {},
                    onSaveTranscriptionSettings = {},
                    onRequestMicrophone = {},
                    onOpenKeyboardSettings = {},
                    onChooseKeyboard = {},
                )
            }
        }

        composeRule.onNodeWithText("Select VoiceTyping keyboard").assertIsEnabled()
    }

    @Test
    fun displaysSavedMultilingualTranscriptionSettings() {
        composeRule.setContent {
            VoiceTypingTheme {
                VoiceTypingScreen(
                    state = MainUiState(
                        transcriptionConfig = TranscriptionConfig(
                            language = TranscriptionLanguage.RUSSIAN,
                            mode = TranscriptionMode.SMART,
                            customVocabulary = listOf("VoiceTyping", "Kubernetes"),
                        ),
                    ),
                    snackbarHostState = remember { SnackbarHostState() },
                    onSaveApiKey = {},
                    onClearApiKey = {},
                    onSaveTranscriptionSettings = {},
                    onRequestMicrophone = {},
                    onOpenKeyboardSettings = {},
                    onChooseKeyboard = {},
                )
            }
        }

        composeRule.onNodeWithText("Russian").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Smart writing").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("VoiceTyping\nKubernetes").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun rendersArabicSelectionInRtlLayout() {
        composeRule.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                VoiceTypingTheme {
                    VoiceTypingScreen(
                        state = MainUiState(
                            transcriptionConfig = TranscriptionConfig(
                                language = TranscriptionLanguage.ARABIC,
                            ),
                        ),
                        snackbarHostState = remember { SnackbarHostState() },
                        onSaveApiKey = {},
                        onClearApiKey = {},
                        onSaveTranscriptionSettings = {},
                        onRequestMicrophone = {},
                        onOpenKeyboardSettings = {},
                        onChooseKeyboard = {},
                    )
                }
            }
        }

        composeRule.onNodeWithText("Arabic (Egypt)").performScrollTo().assertIsDisplayed()
    }
}
