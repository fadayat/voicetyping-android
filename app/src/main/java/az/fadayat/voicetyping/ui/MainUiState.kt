package az.fadayat.voicetyping.ui

import az.fadayat.voicetyping.domain.TranscriptionConfig

data class MainUiState(
    val hasApiKey: Boolean = false,
    val hasMicrophonePermission: Boolean = false,
    val isImeEnabled: Boolean = false,
    val isImeSelected: Boolean = false,
    val transcriptionConfig: TranscriptionConfig = TranscriptionConfig(),
) {
    val canChooseKeyboard: Boolean
        get() = hasApiKey && hasMicrophonePermission && isImeEnabled

    val isReady: Boolean
        get() = canChooseKeyboard && isImeSelected
}

sealed interface MainUiEvent {
    data class Message(val value: String) : MainUiEvent
}
