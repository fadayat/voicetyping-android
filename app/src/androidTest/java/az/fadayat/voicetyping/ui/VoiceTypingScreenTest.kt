package az.fadayat.voicetyping.ui

import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.LayoutDirection
import az.fadayat.voicetyping.VoiceTypingScreen
import az.fadayat.voicetyping.domain.MonthlyUsageStats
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
                    onSaveTranscriptionSettings = { _, _ -> },
                    onRequestMicrophone = {},
                    onOpenKeyboardSettings = {},
                    onChooseKeyboard = {},
                )
            }
        }

        composeRule.onNodeWithText(
            "Keep Gboard installed. Select VoiceTyping when you want to dictate; it can return to your previous keyboard automatically after inserting the text.",
        )
            .assertIsDisplayed()
        composeRule.onNodeWithText("Select VoiceTyping keyboard").assertIsNotEnabled()
    }

    @Test
    fun keyboardButtonEnabledAndVerifyKeyVisibleWhenSetupIsComplete() {
        composeRule.setContent {
            VoiceTypingTheme {
                VoiceTypingScreen(
                    state = MainUiState(
                        hasApiKey = true,
                        hasMicrophonePermission = true,
                        isImeEnabled = true,
                        apiKeyVerificationState = ApiKeyVerificationState.VALID,
                    ),
                    snackbarHostState = remember { SnackbarHostState() },
                    onSaveApiKey = {},
                    onClearApiKey = {},
                    onSaveTranscriptionSettings = { _, _ -> },
                    onRequestMicrophone = {},
                    onOpenKeyboardSettings = {},
                    onChooseKeyboard = {},
                )
            }
        }

        composeRule.onNodeWithText("Verify key").assertIsDisplayed()
        composeRule.onNodeWithText("Key verified and ready").assertIsDisplayed()
        composeRule.onNodeWithText("Select VoiceTyping keyboard").assertIsEnabled()
    }

    @Test
    fun displaysSavedMultilingualTranscriptionSettingsAndTestBox() {
        composeRule.setContent {
            VoiceTypingTheme {
                VoiceTypingScreen(
                    state = MainUiState(
                        transcriptionConfig = TranscriptionConfig(
                            language = TranscriptionLanguage.RUSSIAN,
                            mode = TranscriptionMode.SMART,
                            customVocabulary = listOf("VoiceTyping", "Kubernetes"),
                        ),
                        monthlyUsage = MonthlyUsageStats(
                            yearMonth = "2026-12",
                            liveAudioMs = 60_000L,
                            batchAudioMs = 0L,
                            requestCount = 2,
                        ),
                    ),
                    snackbarHostState = remember { SnackbarHostState() },
                    onSaveApiKey = {},
                    onClearApiKey = {},
                    onSaveTranscriptionSettings = { _, _ -> },
                    onRequestMicrophone = {},
                    onOpenKeyboardSettings = {},
                    onChooseKeyboard = {},
                )
            }
        }

        composeRule.onNodeWithText("Russian").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Smart writing").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("VoiceTyping\nKubernetes").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Auto-listen when keyboard opens")
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText("Live preview while speaking")
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText("Bluetooth headset microphone")
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText("Monthly usage (local estimate)")
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText("4. Quick dictation test").performScrollTo().assertIsDisplayed()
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
                        onSaveTranscriptionSettings = { _, _ -> },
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
