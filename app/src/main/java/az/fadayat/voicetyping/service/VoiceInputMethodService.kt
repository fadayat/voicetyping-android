package az.fadayat.voicetyping.service

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.util.Log
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import az.fadayat.voicetyping.BuildConfig
import az.fadayat.voicetyping.MainActivity
import az.fadayat.voicetyping.data.AudioCaptureSource
import az.fadayat.voicetyping.data.SecureApiKeyStore
import az.fadayat.voicetyping.di.IoDispatcher
import az.fadayat.voicetyping.di.MainDispatcher
import az.fadayat.voicetyping.domain.ElapsedClock
import az.fadayat.voicetyping.domain.TranscriptionRepository
import az.fadayat.voicetyping.domain.TranscriptionSettingsRepository
import az.fadayat.voicetyping.domain.UsageStatsRepository
import az.fadayat.voicetyping.util.EditorSecurity
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

@AndroidEntryPoint
class VoiceInputMethodService : InputMethodService() {
    @Inject lateinit var repository: TranscriptionRepository
    @Inject lateinit var apiKeyStore: SecureApiKeyStore
    @Inject lateinit var audioSource: AudioCaptureSource
    @Inject lateinit var settingsRepository: TranscriptionSettingsRepository
    @Inject lateinit var usageStatsRepository: UsageStatsRepository
    @Inject @MainDispatcher lateinit var mainDispatcher: CoroutineDispatcher
    @Inject @IoDispatcher lateinit var ioDispatcher: CoroutineDispatcher
    @Inject lateinit var clock: ElapsedClock

    private lateinit var serviceScope: CoroutineScope
    private lateinit var controller: VoiceImeController
    private var imeView: VoiceImeView? = null
    private var renderJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        serviceScope = CoroutineScope(SupervisorJob() + mainDispatcher)
        controller = VoiceImeController(
            repository = repository,
            audioSource = audioSource,
            settingsRepository = settingsRepository,
            apiKeyProvider = { apiKeyStore.read() },
            hasMicPermission = {
                checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            },
            commitText = { text -> currentInputConnection?.commitText(text, 1) == true },
            removeCommittedRange = ::removeCommittedRange,
            deleteBackward = { count -> currentInputConnection?.deleteSurroundingText(count, 0) == true },
            sendEnterAction = ::performEnterOrAction,
            switchToPreviousIme = ::switchBack,
            hapticFeedback = ::performHaptic,
            scope = serviceScope,
            ioDispatcher = ioDispatcher,
            clock = clock,
            onLatency = ::logLatency,
            sendBackspaceKey = ::performBackspaceKey,
            clearAllText = ::performClearAll,
            moveCursor = ::performMoveCursor,
            onUsageRecorded = { route, durationMs ->
                serviceScope.launch(ioDispatcher) {
                    usageStatsRepository.recordTranscription(route, durationMs)
                }
            },
        )
    }

    override fun onCreateInputView(): View {
        val view = VoiceImeView(
            context = this,
            onPrimaryAction = controller::onPrimaryAction,
            onPrimaryPressStart = controller::onPrimaryPressStart,
            onPrimaryPressEnd = controller::onPrimaryPressEnd,
            onPrimaryPressCancel = controller::onPrimaryPressCancel,
            onCancelAction = controller::onCancelAction,
            onRetryLastRecording = controller::onRetryLastRecording,
            onUndoLastCommit = controller::onUndoLastCommit,
            onBackspace = controller::onBackspace,
            onBackspacePressStart = controller::onBackspacePressStart,
            onBackspacePressEnd = controller::onBackspacePressEnd,
            onEnter = controller::onEnter,
            onQuickText = controller::onQuickText,
            onMoveCursor = controller::onMoveCursor,
            onCycleLanguage = controller::onCycleLanguage,
            onToggleMode = controller::onToggleMode,
            onToggleAutoReturn = controller::onToggleAutoReturn,
            onSwitchBack = {
                performHaptic(ImeHaptic.KEY_TAP)
                switchBack()
            },
            onShowKeyboardPicker = {
                performHaptic(ImeHaptic.LONG_PRESS_ACTION)
                showKeyboardPicker()
            },
            onQuickSwitchBack = {
                performHaptic(ImeHaptic.LONG_PRESS_ACTION)
                switchBack()
            },
            onSettings = ::openSettings,
        )
        imeView = view
        renderJob?.cancel()
        renderJob = serviceScope.launch {
            controller.uiState.collect(view::render)
        }
        return view
    }

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        val isPassword = attribute?.let { EditorSecurity.isPasswordInput(it.inputType) } == true
        val actionType = resolveImeActionType(attribute?.imeOptions ?: 0)
        controller.onStartInput(isPassword, actionType, attribute?.initialSelStart ?: -1, attribute?.initialSelEnd ?: -1)
    }

    override fun onUpdateSelection(
        oldSelStart: Int, oldSelEnd: Int, newSelStart: Int, newSelEnd: Int,
        candidatesStart: Int, candidatesEnd: Int,
    ) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        controller.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        val isPassword = info?.let { EditorSecurity.isPasswordInput(it.inputType) } == true
        val actionType = resolveImeActionType(info?.imeOptions ?: 0)
        controller.onStartInputView(isPassword, restarting, actionType)
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        controller.onFinishInputView()
        super.onFinishInputView(finishingInput)
    }

    override fun onEvaluateFullscreenMode(): Boolean = false

    override fun onDestroy() {
        renderJob?.cancel()
        renderJob = null
        imeView = null
        controller.onDestroy()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun performBackspaceKey(): Boolean {
        if (currentInputConnection == null) return false
        sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
        return true
    }

    private fun removeCommittedRange(start: Int, end: Int): Boolean {
        val connection = currentInputConnection ?: return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            return connection.replaceText(start, end, "", 1, null)
        }
        if (!connection.beginBatchEdit()) return false
        return try {
            connection.finishComposingText() && connection.setSelection(start, end) && connection.commitText("", 1)
        } finally {
            connection.endBatchEdit()
        }
    }

    private fun performClearAll(): Boolean {
        val connection = currentInputConnection ?: return false
        if (connection.performContextMenuAction(android.R.id.selectAll)) {
            sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
            return true
        }
        return false
    }

    private fun performMoveCursor(direction: Int): Boolean {
        if (currentInputConnection == null || direction == 0) return false
        val keyCode = if (direction < 0) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT
        sendDownUpKeyEvents(keyCode)
        return true
    }

    private fun performEnterOrAction() {
        val connection = currentInputConnection ?: return
        val editorInfo = currentInputEditorInfo
        val imeOptions = editorInfo?.imeOptions ?: 0
        val action = imeOptions and EditorInfo.IME_MASK_ACTION
        val noEnterAction = (imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0
        val handledAction = !noEnterAction && action in setOf(
            EditorInfo.IME_ACTION_DONE,
            EditorInfo.IME_ACTION_GO,
            EditorInfo.IME_ACTION_NEXT,
            EditorInfo.IME_ACTION_SEARCH,
            EditorInfo.IME_ACTION_SEND,
        )
        if (handledAction) {
            connection.performEditorAction(action)
        } else {
            connection.commitText("\n", 1)
        }
    }

    private fun performHaptic(haptic: ImeHaptic) {
        val view = imeView ?: return
        val constant = when (haptic) {
            ImeHaptic.START_RECORDING,
            ImeHaptic.STOP_RECORDING,
            ImeHaptic.KEY_TAP,
            -> HapticFeedbackConstants.KEYBOARD_TAP
            ImeHaptic.LONG_PRESS_ACTION -> HapticFeedbackConstants.LONG_PRESS
            ImeHaptic.CURSOR_TICK -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                HapticFeedbackConstants.TEXT_HANDLE_MOVE
            } else {
                HapticFeedbackConstants.CLOCK_TICK
            }
            ImeHaptic.SUCCESS -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                HapticFeedbackConstants.CONFIRM
            } else {
                HapticFeedbackConstants.KEYBOARD_TAP
            }
            ImeHaptic.ERROR -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                HapticFeedbackConstants.REJECT
            } else {
                HapticFeedbackConstants.LONG_PRESS
            }
        }
        view.performHapticFeedback(constant)
    }

    private fun logLatency(snapshot: LatencySnapshot) {
        if (!BuildConfig.DEBUG) return
        Log.d(
            LATENCY_TAG,
            "outcome=${snapshot.outcome} route=${snapshot.route?.name?.lowercase() ?: "none"} " +
                "tap_to_mic_ms=${snapshot.tapToMicMs} " +
                "stop_to_result_ms=${snapshot.stopToResultMs} " +
                "result_to_commit_ms=${snapshot.resultToCommitMs} " +
                "tap_to_result_ms=${snapshot.tapToResultMs}",
        )
    }

    @Suppress("DEPRECATION")
    private fun switchBack() {
        val imm = getSystemService(InputMethodManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            performImeSwitchFallback(
                switchToPrevious = ::switchToPreviousInputMethod,
                switchToNext = { switchToNextInputMethod(false) },
                showPicker = { imm?.showInputMethodPicker() },
            )
        } else {
            val token = window.window?.attributes?.token
            performImeSwitchFallback(
                switchToPrevious = { token != null && imm?.switchToLastInputMethod(token) == true },
                switchToNext = { token != null && imm?.switchToNextInputMethod(token, false) == true },
                showPicker = { imm?.showInputMethodPicker() },
            )
        }
    }

    private fun showKeyboardPicker() {
        getSystemService(InputMethodManager::class.java)?.showInputMethodPicker()
    }

    private fun openSettings() {
        startActivity(
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    companion object {
        private const val LATENCY_TAG = "VoiceTypingLatency"
    }
}

internal fun performImeSwitchFallback(
    switchToPrevious: () -> Boolean,
    switchToNext: () -> Boolean,
    showPicker: () -> Unit,
): Boolean {
    if (switchToPrevious()) return true
    if (switchToNext()) return true
    showPicker()
    return false
}
