package az.fadayat.voicetyping.ui

import az.fadayat.voicetyping.domain.MonthlyUsageStats
import az.fadayat.voicetyping.domain.TranscriptionConfig

enum class ApiKeyVerificationState {
    IDLE,
    VERIFYING,
    VALID,
    INVALID_KEY,
    QUOTA_EXCEEDED,
    NETWORK_ERROR,
    SERVICE_UNAVAILABLE,
    UNKNOWN_ERROR,
}

data class MainUiState(
    val hasApiKey: Boolean = false,
    val hasMicrophonePermission: Boolean = false,
    val isImeEnabled: Boolean = false,
    val isImeSelected: Boolean = false,
    val transcriptionConfig: TranscriptionConfig = TranscriptionConfig(),
    val apiKeyVerificationState: ApiKeyVerificationState = ApiKeyVerificationState.IDLE,
    val monthlyUsage: MonthlyUsageStats? = null,
) {
    val canChooseKeyboard: Boolean
        get() = hasApiKey && hasMicrophonePermission && isImeEnabled

    val isReady: Boolean
        get() = canChooseKeyboard && isImeSelected
}

sealed interface MainUiEvent {
    data class Message(val value: String) : MainUiEvent
}
