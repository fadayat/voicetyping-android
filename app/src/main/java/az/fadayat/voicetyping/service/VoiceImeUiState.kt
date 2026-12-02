package az.fadayat.voicetyping.service

import android.view.inputmethod.EditorInfo
import az.fadayat.voicetyping.domain.TranscriptionLanguage
import az.fadayat.voicetyping.domain.TranscriptionMode
import az.fadayat.voicetyping.domain.TranscriptionResult

enum class VoiceImePhase {
    IDLE,
    STARTING_MIC,
    RECORDING,
    PROCESSING,
    SUCCESS,
    ERROR,
    PASSWORD_BLOCKED,
}

enum class VoiceImeError {
    MIC_PERMISSION_SETTINGS,
    MIC_PERMISSION_RUNTIME,
    API_KEY_MISSING,
    RECORDING_START_FAILED,
    NETWORK,
    SERVICE_DELAY,
    COMMIT_FAILED,
    SILENCE,
    INVALID_API_KEY,
    QUOTA,
    SERVICE_UNAVAILABLE,
    TRANSCRIPTION_FAILED,
}

enum class ImeHaptic {
    START_RECORDING,
    STOP_RECORDING,
    SUCCESS,
    ERROR,
    KEY_TAP,
    LONG_PRESS_ACTION,
    CURSOR_TICK,
}

enum class ImeActionType {
    NEWLINE,
    SEND,
    SEARCH,
    DONE,
    NEXT,
    GO,
}

internal fun resolveImeActionType(imeOptions: Int): ImeActionType {
    if ((imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0) {
        return ImeActionType.NEWLINE
    }
    return when (imeOptions and EditorInfo.IME_MASK_ACTION) {
        EditorInfo.IME_ACTION_SEND -> ImeActionType.SEND
        EditorInfo.IME_ACTION_SEARCH -> ImeActionType.SEARCH
        EditorInfo.IME_ACTION_DONE -> ImeActionType.DONE
        EditorInfo.IME_ACTION_NEXT -> ImeActionType.NEXT
        EditorInfo.IME_ACTION_GO -> ImeActionType.GO
        else -> ImeActionType.NEWLINE
    }
}

data class VoiceImeUiState(
    val phase: VoiceImePhase = VoiceImePhase.IDLE,
    val actionType: ImeActionType = ImeActionType.NEWLINE,
    val language: TranscriptionLanguage = TranscriptionLanguage.AZERBAIJANI,
    val mode: TranscriptionMode = TranscriptionMode.VERBATIM,
    val codeSwitchingEnglish: Boolean = true,
    val autoReturnToPreviousKeyboard: Boolean = false,
    val showLivePreview: Boolean = false,
    val isLiveConnected: Boolean? = null,
    val lastCommitRoute: TranscriptionResult.Route? = null,
    val elapsedSeconds: Int = 0,
    val audioLevel: Float = 0f,
    val livePreviewText: String = "",
    val error: VoiceImeError? = null,
    val canRetryLastRecording: Boolean = false,
    val canUndoLastCommit: Boolean = false,
)
