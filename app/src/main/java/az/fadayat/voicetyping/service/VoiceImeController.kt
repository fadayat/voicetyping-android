package az.fadayat.voicetyping.service

import az.fadayat.voicetyping.data.AudioCaptureHandle
import az.fadayat.voicetyping.data.AudioCaptureSource
import az.fadayat.voicetyping.data.CaptureEndReason
import az.fadayat.voicetyping.domain.ElapsedClock
import az.fadayat.voicetyping.domain.TranscriptionConfig
import az.fadayat.voicetyping.domain.TranscriptionLanguage
import az.fadayat.voicetyping.domain.TranscriptionMode
import az.fadayat.voicetyping.domain.TranscriptionRepository
import az.fadayat.voicetyping.domain.TranscriptionResult
import az.fadayat.voicetyping.domain.TranscriptionSettingsRepository
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class LatencySnapshot(
    val outcome: String,
    val route: TranscriptionResult.Route?,
    val tapToMicMs: Long,
    val stopToResultMs: Long,
    val resultToCommitMs: Long,
    val tapToResultMs: Long,
)

internal class VoiceImeController(
    private val repository: TranscriptionRepository,
    private val audioSource: AudioCaptureSource,
    private val settingsRepository: TranscriptionSettingsRepository,
    private val apiKeyProvider: suspend () -> String?,
    private val hasMicPermission: () -> Boolean,
    private val commitText: (String) -> Boolean,
    private val removeCommittedRange: (Int, Int) -> Boolean,
    private val deleteBackward: (Int) -> Boolean,
    private val sendEnterAction: () -> Unit,
    private val switchToPreviousIme: () -> Unit,
    private val hapticFeedback: (ImeHaptic) -> Unit,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val clock: ElapsedClock,
    private val onLatency: (LatencySnapshot) -> Unit = {},
    private val processingTimeoutMs: Long = DEFAULT_PROCESSING_TIMEOUT_MS,
    private val switchBackDelayMs: Long = DEFAULT_SWITCH_BACK_DELAY_MS,
    private val sendBackspaceKey: () -> Boolean = { deleteBackward(1) },
    private val clearAllText: () -> Boolean = { false },
    private val moveCursor: (Int) -> Boolean = { false },
    private val onUsageRecorded: (TranscriptionResult.Route, Long) -> Unit = { _, _ -> },
) {
    private val mutableUiState = MutableStateFlow(VoiceImeUiState())
    val uiState: StateFlow<VoiceImeUiState> = mutableUiState.asStateFlow()

    private var currentConfig = TranscriptionConfig()
    private var currentActionType = ImeActionType.NEWLINE
    private var passwordField = false
    private var editorGeneration = 0L
    private var sessionGeneration = 0L

    private var sessionJob: Job? = null
    private var preconnectJob: Job? = null
    private var reloadSettingsJob: Job? = null
    private var watchdogJob: Job? = null
    private var timerJob: Job? = null
    private var backspaceRepeatJob: Job? = null
    private var activeAudioHandle: AudioCaptureHandle? = null

    // IO may seal only its own active recording. Cancellation retires that slot.
    private class Recording(val pcm: ByteArray? = null)
    private val recording = AtomicReference<Recording?>()
    private var lastFailedPcm: ByteArray? = null

    private data class DictationRange(val start: Int, val end: Int, val hadPreviousCommit: Boolean)
    private var lastDictation: DictationRange? = null
    private var caret: Int? = null
    private val canUndo: Boolean
        get() = lastDictation?.let { caret == it.end } == true
    private var didCommitInCurrentEditor = false

    private var recordTappedAtMs = 0L
    private var micStartedAtMs = 0L
    private var stopRequestedAtMs = 0L
    private var primaryPressStartedAtMs = 0L
    private var primaryPressStartedRecording = false
    private var pendingStopAfterMicStart = false

    fun onStartInput(
        isPassword: Boolean,
        actionType: ImeActionType = ImeActionType.NEWLINE,
        initialSelStart: Int = -1,
        initialSelEnd: Int = -1,
    ) {
        editorGeneration++
        backspaceRepeatJob?.cancel()
        backspaceRepeatJob = null
        cancelActiveSession(resetToIdle = false)
        cancelPreconnect()
        passwordField = isPassword
        currentActionType = actionType
        lastFailedPcm = null
        lastDictation = null
        caret = initialSelStart.takeIf { !isPassword && it >= 0 && it == initialSelEnd }
        didCommitInCurrentEditor = false
        resetUiForCurrentField()
        reloadSettings(shouldPreconnect = false, shouldAutoStart = false)
    }

    fun onStartInputView(
        isPassword: Boolean,
        restarting: Boolean = false,
        actionType: ImeActionType = currentActionType,
    ) {
        backspaceRepeatJob?.cancel()
        backspaceRepeatJob = null
        cancelActiveSession(resetToIdle = false)
        cancelPreconnect()
        passwordField = isPassword
        currentActionType = actionType
        resetUiForCurrentField()
        reloadSettings(
            shouldPreconnect = !isPassword,
            shouldAutoStart = !isPassword && !restarting,
        )
    }

    fun onFinishInputView() {
        editorGeneration++
        backspaceRepeatJob?.cancel()
        backspaceRepeatJob = null
        reloadSettingsJob?.cancel()
        reloadSettingsJob = null
        cancelActiveSession(resetToIdle = true)
        cancelPreconnect()
        lastFailedPcm = null
        discardUndo()
        mutableUiState.update { it.copy(canRetryLastRecording = false) }
    }

    fun onDestroy() {
        editorGeneration++
        backspaceRepeatJob?.cancel()
        backspaceRepeatJob = null
        reloadSettingsJob?.cancel()
        reloadSettingsJob = null
        cancelActiveSession(resetToIdle = false)
        cancelPreconnect()
        lastFailedPcm = null
        discardUndo()
    }

    fun onUpdateSelection(
        oldStart: Int, oldEnd: Int, newStart: Int, newEnd: Int,
        candidatesStart: Int, candidatesEnd: Int,
    ) {
        val nextCaret = newStart.takeIf {
            !passwordField && it >= 0 && it == newEnd && candidatesStart == -1 && candidatesEnd == -1
        }
        lastDictation?.let { range ->
            // The first update must acknowledge this insertion. Later updates must leave it in place.
            val expectedOld = caret ?: range.start
            if (oldStart != expectedOld || oldEnd != expectedOld || nextCaret != range.end) {
                lastDictation = null
                didCommitInCurrentEditor = false
            }
        }
        caret = nextCaret
        mutableUiState.update { it.copy(canUndoLastCommit = canUndo) }
    }

    private fun discardUndo() {
        lastDictation = null
        caret = null
        mutableUiState.update { it.copy(canUndoLastCommit = false) }
    }

    fun onPrimaryAction() {
        when (mutableUiState.value.phase) {
            VoiceImePhase.IDLE,
            VoiceImePhase.SUCCESS,
            VoiceImePhase.ERROR,
            -> startRecording()
            VoiceImePhase.RECORDING -> stopRecording()
            VoiceImePhase.STARTING_MIC,
            VoiceImePhase.PROCESSING,
            VoiceImePhase.PASSWORD_BLOCKED,
            -> Unit
        }
    }

    fun onPrimaryPressStart() {
        primaryPressStartedRecording = false
        pendingStopAfterMicStart = false
        when (mutableUiState.value.phase) {
            VoiceImePhase.IDLE,
            VoiceImePhase.SUCCESS,
            VoiceImePhase.ERROR,
            -> {
                primaryPressStartedAtMs = clock.elapsedRealtimeMs()
                startRecording()
                if (mutableUiState.value.phase == VoiceImePhase.STARTING_MIC) {
                    primaryPressStartedRecording = true
                }
            }
            VoiceImePhase.RECORDING -> stopRecording()
            VoiceImePhase.STARTING_MIC,
            VoiceImePhase.PROCESSING,
            VoiceImePhase.PASSWORD_BLOCKED,
            -> Unit
        }
    }

    fun onPrimaryPressEnd() {
        if (!primaryPressStartedRecording) return
        val heldMs = (clock.elapsedRealtimeMs() - primaryPressStartedAtMs).coerceAtLeast(0L)
        primaryPressStartedRecording = false
        if (heldMs < HOLD_TO_SPEAK_THRESHOLD_MS) return
        when (mutableUiState.value.phase) {
            VoiceImePhase.RECORDING -> stopRecording()
            VoiceImePhase.STARTING_MIC -> pendingStopAfterMicStart = true
            else -> Unit
        }
    }

    fun onPrimaryPressCancel() {
        primaryPressStartedRecording = false
        pendingStopAfterMicStart = false
    }

    fun onCancelAction() {
        val phase = mutableUiState.value.phase
        if (phase !in BUSY_PHASES) return
        hapticFeedback(ImeHaptic.KEY_TAP)
        cancelActiveSession(resetToIdle = true)
    }

    fun onRetryLastRecording() {
        val pcm = lastFailedPcm ?: return
        if (passwordField || mutableUiState.value.phase != VoiceImePhase.ERROR) return

        backspaceRepeatJob?.cancel()
        backspaceRepeatJob = null
        cancelActiveSession(resetToIdle = false)
        val generation = editorGeneration
        val session = sessionGeneration
        val config = currentConfig
        recording.set(Recording(pcm))
        recordTappedAtMs = clock.elapsedRealtimeMs()
        micStartedAtMs = recordTappedAtMs
        stopRequestedAtMs = recordTappedAtMs
        hapticFeedback(ImeHaptic.START_RECORDING)

        mutableUiState.update {
            it.copy(
                phase = VoiceImePhase.PROCESSING,
                elapsedSeconds = 0,
                audioLevel = 0f,
                livePreviewText = "",
                error = null,
                canRetryLastRecording = false,
            )
        }
        startWatchdog(generation, session)

        sessionJob = scope.launch {
            try {
                val apiKey = withContext(ioDispatcher) { apiKeyProvider() }
                if (generation != editorGeneration || session != sessionGeneration) return@launch
                if (apiKey.isNullOrBlank()) {
                    setError(VoiceImeError.API_KEY_MISSING, canRetry = true)
                    return@launch
                }
                val result = repository.transcribePcm(apiKey, pcm, config)
                handleTranscriptionResult(result, generation, session)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: IOException) {
                if (generation == editorGeneration && session == sessionGeneration) {
                    setError(VoiceImeError.NETWORK, canRetry = true)
                }
            } catch (_: Throwable) {
                if (generation == editorGeneration && session == sessionGeneration) {
                    setError(VoiceImeError.TRANSCRIPTION_FAILED, canRetry = true)
                }
            }
        }
    }

    fun onUndoLastCommit() {
        val range = lastDictation ?: return
        if (!canUndo || passwordField || mutableUiState.value.phase in BUSY_PHASES) return
        discardUndo()
        hapticFeedback(ImeHaptic.KEY_TAP)
        if (removeCommittedRange(range.start, range.end)) didCommitInCurrentEditor = range.hadPreviousCommit
    }

    fun onBackspace() {
        if (passwordField || mutableUiState.value.phase in BUSY_PHASES) return
        performSingleBackspace(withHaptic = true)
    }

    fun onBackspacePressStart() {
        if (passwordField || mutableUiState.value.phase in BUSY_PHASES) return
        backspaceRepeatJob?.cancel()
        performSingleBackspace(withHaptic = true)
        val generation = editorGeneration
        backspaceRepeatJob = scope.launch {
            delay(BACKSPACE_REPEAT_INITIAL_DELAY_MS)
            var elapsedMs = BACKSPACE_REPEAT_INITIAL_DELAY_MS
            var tick = 0
            while (generation == editorGeneration &&
                !passwordField &&
                mutableUiState.value.phase !in BUSY_PHASES &&
                elapsedMs < BACKSPACE_CLEAR_ALL_DELAY_MS
            ) {
                val stepMs = if (elapsedMs < BACKSPACE_FAST_THRESHOLD_MS) {
                    BACKSPACE_REPEAT_SLOW_MS
                } else {
                    BACKSPACE_REPEAT_FAST_MS
                }
                performSingleBackspace(withHaptic = tick % 3 == 0)
                tick++
                delay(stepMs)
                elapsedMs += stepMs
            }
            if (generation != editorGeneration ||
                passwordField ||
                mutableUiState.value.phase in BUSY_PHASES
            ) {
                return@launch
            }
            hapticFeedback(ImeHaptic.LONG_PRESS_ACTION)
            discardUndo()
            val cleared = clearAllText()
            didCommitInCurrentEditor = false
            if (!cleared) {
                var chunks = 0
                while (chunks < BACKSPACE_FALLBACK_MAX_CHUNKS &&
                    generation == editorGeneration &&
                    !passwordField &&
                    mutableUiState.value.phase !in BUSY_PHASES
                ) {
                    discardUndo()
                    deleteBackward(BACKSPACE_FALLBACK_CHUNK_SIZE)
                    chunks++
                    delay(BACKSPACE_FALLBACK_INTERVAL_MS)
                }
            }
        }
    }

    fun onBackspacePressEnd() {
        backspaceRepeatJob?.cancel()
        backspaceRepeatJob = null
    }

    fun onQuickText(text: String) {
        if (passwordField || mutableUiState.value.phase in BUSY_PHASES || text.isEmpty()) return
        hapticFeedback(ImeHaptic.KEY_TAP)
        discardUndo()
        if (commitText(text)) {
            didCommitInCurrentEditor = text != " "
        }
    }

    fun onMoveCursor(direction: Int) {
        if (passwordField || mutableUiState.value.phase in BUSY_PHASES || direction == 0) return
        hapticFeedback(ImeHaptic.CURSOR_TICK)
        discardUndo()
        moveCursor(direction)
        didCommitInCurrentEditor = false
    }

    private fun performSingleBackspace(withHaptic: Boolean) {
        if (withHaptic) {
            hapticFeedback(ImeHaptic.KEY_TAP)
        }
        discardUndo()
        sendBackspaceKey()
    }

    fun onEnter() {
        if (mutableUiState.value.phase in BUSY_PHASES) return
        hapticFeedback(ImeHaptic.KEY_TAP)
        discardUndo()
        sendEnterAction()
        didCommitInCurrentEditor = false
    }

    fun onCycleLanguage() {
        if (mutableUiState.value.phase in BUSY_PHASES) return
        hapticFeedback(ImeHaptic.KEY_TAP)
        val languages = TranscriptionLanguage.entries
        val nextIndex = (languages.indexOf(currentConfig.language) + 1) % languages.size
        applyUpdatedConfig(currentConfig.copy(language = languages[nextIndex]))
    }

    fun onToggleMode() {
        if (mutableUiState.value.phase in BUSY_PHASES) return
        hapticFeedback(ImeHaptic.KEY_TAP)
        val nextMode = when (currentConfig.mode) {
            TranscriptionMode.VERBATIM -> TranscriptionMode.SMART
            TranscriptionMode.SMART -> TranscriptionMode.VERBATIM
        }
        applyUpdatedConfig(currentConfig.copy(mode = nextMode))
    }

    fun onToggleAutoReturn() {
        if (passwordField) return
        hapticFeedback(ImeHaptic.KEY_TAP)
        val updated = currentConfig
            .copy(autoReturnToPreviousKeyboard = !currentConfig.autoReturnToPreviousKeyboard)
            .normalized()
        currentConfig = updated
        mutableUiState.update {
            it.copy(autoReturnToPreviousKeyboard = updated.autoReturnToPreviousKeyboard)
        }
        scope.launch {
            withContext(ioDispatcher) {
                settingsRepository.save(updated)
            }
        }
    }

    private fun applyUpdatedConfig(updated: TranscriptionConfig) {
        val normalized = updated.normalized()
        currentConfig = normalized
        mutableUiState.update {
            it.copy(
                language = normalized.language,
                mode = normalized.mode,
                codeSwitchingEnglish = normalized.codeSwitchingEnglish,
                autoReturnToPreviousKeyboard = normalized.autoReturnToPreviousKeyboard,
                showLivePreview = normalized.showLivePreview,
            )
        }
        val generation = editorGeneration
        scope.launch {
            withContext(ioDispatcher) {
                settingsRepository.save(normalized)
            }
            if (generation == editorGeneration) {
                cancelPreconnect()
                if (!passwordField && hasMicPermission()) {
                    startPreconnect(generation, normalized)
                }
            }
        }
    }

    private fun startRecording() {
        if (passwordField) {
            mutableUiState.update { it.copy(phase = VoiceImePhase.PASSWORD_BLOCKED, error = null) }
            return
        }
        if (!hasMicPermission()) {
            setError(VoiceImeError.MIC_PERMISSION_SETTINGS, canRetry = false)
            return
        }

        backspaceRepeatJob?.cancel()
        backspaceRepeatJob = null
        cancelActiveSession(resetToIdle = false)
        val generation = editorGeneration
        val session = sessionGeneration
        val config = currentConfig
        lastFailedPcm = null
        val unsealed = Recording()
        recording.set(unsealed)
        recordTappedAtMs = clock.elapsedRealtimeMs()
        micStartedAtMs = 0L
        stopRequestedAtMs = 0L
        hapticFeedback(ImeHaptic.START_RECORDING)

        mutableUiState.update {
            it.copy(
                phase = VoiceImePhase.STARTING_MIC,
                isLiveConnected = null,
                lastCommitRoute = null,
                elapsedSeconds = 0,
                audioLevel = 0f,
                livePreviewText = "",
                error = null,
                canRetryLastRecording = false,
            )
        }

        sessionJob = scope.launch {
            try {
                val apiKey = withContext(ioDispatcher) { apiKeyProvider() }
                if (generation != editorGeneration || session != sessionGeneration) return@launch
                if (apiKey.isNullOrBlank()) {
                    setError(VoiceImeError.API_KEY_MISSING, canRetry = false)
                    return@launch
                }

                val handle = audioSource.createSession(
                    preferBluetoothMic = config.preferBluetoothMic,
                    onStarted = {
                        scope.launch {
                            if (generation == editorGeneration &&
                                session == sessionGeneration &&
                                mutableUiState.value.phase == VoiceImePhase.STARTING_MIC
                            ) {
                                micStartedAtMs = clock.elapsedRealtimeMs()
                                startTimer(generation, session)
                                mutableUiState.update { it.copy(phase = VoiceImePhase.RECORDING) }
                                if (pendingStopAfterMicStart) {
                                    pendingStopAfterMicStart = false
                                    stopRecording()
                                }
                            }
                        }
                    },
                    onCaptureEnded = { reason ->
                        scope.launch {
                            if (generation == editorGeneration &&
                                session == sessionGeneration &&
                                reason == CaptureEndReason.MAX_DURATION_REACHED &&
                                mutableUiState.value.phase == VoiceImePhase.RECORDING
                            ) {
                                enterProcessing(generation, session)
                            }
                        }
                    },
                )
                activeAudioHandle = handle

                var lastLevelDispatchMs = 0L
                val pcmChunks = handle.chunks.map { chunk ->
                    val now = clock.elapsedRealtimeMs()
                    if (now - lastLevelDispatchMs >= LEVEL_THROTTLE_MS) {
                        lastLevelDispatchMs = now
                        val level = chunk.level
                        mutableUiState.update { state ->
                            if (state.phase == VoiceImePhase.RECORDING) {
                                state.copy(audioLevel = level)
                            } else {
                                state
                            }
                        }
                    }
                    chunk.pcm
                }

                val result = repository.transcribe(
                    apiKey = apiKey,
                    pcmChunks = pcmChunks,
                    config = config,
                    onLivePreview = { preview ->
                        if (config.showLivePreview) {
                            scope.launch {
                                if (generation == editorGeneration && session == sessionGeneration) {
                                    mutableUiState.update { state ->
                                        if (state.phase == VoiceImePhase.RECORDING ||
                                            state.phase == VoiceImePhase.PROCESSING
                                        ) {
                                            state.copy(livePreviewText = preview)
                                        } else {
                                            state
                                        }
                                    }
                                }
                            }
                        }
                    },
                    onRecordingSealed = { pcm ->
                        recording.compareAndSet(unsealed, Recording(pcm))
                    },
                    onLiveStatusChanged = { liveActive ->
                        scope.launch {
                            if (generation == editorGeneration && session == sessionGeneration) {
                                mutableUiState.update { state ->
                                    if (state.phase == VoiceImePhase.STARTING_MIC ||
                                        state.phase == VoiceImePhase.RECORDING ||
                                        state.phase == VoiceImePhase.PROCESSING
                                    ) {
                                        state.copy(isLiveConnected = liveActive)
                                    } else {
                                        state
                                    }
                                }
                            }
                        }
                    },
                )

                handleTranscriptionResult(result, generation, session)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: SecurityException) {
                if (generation == editorGeneration && session == sessionGeneration) {
                    setError(VoiceImeError.MIC_PERMISSION_RUNTIME, canRetry = false)
                }
            } catch (_: IOException) {
                if (generation == editorGeneration && session == sessionGeneration) {
                    val retryPcm = recording.getAndSet(null)?.pcm
                    if (!passwordField && retryPcm != null) lastFailedPcm = retryPcm
                    setError(VoiceImeError.NETWORK, canRetry = !passwordField && lastFailedPcm != null)
                }
            } catch (_: Throwable) {
                if (generation == editorGeneration && session == sessionGeneration) {
                    setError(VoiceImeError.RECORDING_START_FAILED, canRetry = false)
                }
            }
        }
    }

    private fun stopRecording() {
        if (mutableUiState.value.phase != VoiceImePhase.RECORDING) return
        val generation = editorGeneration
        val session = sessionGeneration
        hapticFeedback(ImeHaptic.STOP_RECORDING)
        enterProcessing(generation, session)
        activeAudioHandle?.requestStop()
    }

    private fun enterProcessing(generation: Long, session: Long) {
        if (generation != editorGeneration || session != sessionGeneration) return
        stopRequestedAtMs = clock.elapsedRealtimeMs()
        timerJob?.cancel()
        timerJob = null
        mutableUiState.update {
            it.copy(phase = VoiceImePhase.PROCESSING, audioLevel = 0f)
        }
        startWatchdog(generation, session)
    }

    private fun startTimer(generation: Long, session: Long) {
        timerJob?.cancel()
        timerJob = scope.launch {
            while (generation == editorGeneration && session == sessionGeneration) {
                delay(TIMER_TICK_MS)
                if (generation != editorGeneration || session != sessionGeneration) break
                val start = micStartedAtMs
                if (start > 0L) {
                    val elapsed = ((clock.elapsedRealtimeMs() - start) / 1_000L).toInt().coerceAtLeast(0)
                    mutableUiState.update { state ->
                        if (state.phase == VoiceImePhase.RECORDING) {
                            state.copy(elapsedSeconds = elapsed)
                        } else {
                            state
                        }
                    }
                }
            }
        }
    }

    private fun startWatchdog(generation: Long, session: Long) {
        watchdogJob?.cancel()
        watchdogJob = scope.launch {
            delay(processingTimeoutMs)
            if (generation == editorGeneration &&
                session == sessionGeneration &&
                mutableUiState.value.phase == VoiceImePhase.PROCESSING
            ) {
                val retryPcm = recording.getAndSet(null)?.pcm
                cancelActiveSession(resetToIdle = false)
                lastFailedPcm = if (passwordField) null else retryPcm
                setError(
                    error = VoiceImeError.SERVICE_DELAY,
                    canRetry = !passwordField && lastFailedPcm != null,
                )
            }
        }
    }

    private suspend fun handleTranscriptionResult(
        result: TranscriptionResult,
        generation: Long,
        session: Long,
    ) {
        if (generation != editorGeneration || session != sessionGeneration) return
        timerJob?.cancel()
        timerJob = null
        watchdogJob?.cancel()
        watchdogJob = null
        activeAudioHandle = null
        val sealedPcm = recording.getAndSet(null)?.pcm

        val resultReceivedAtMs = clock.elapsedRealtimeMs()
        when (result) {
            is TranscriptionResult.Success -> {
                if (passwordField) {
                    lastFailedPcm = null
                    mutableUiState.update {
                        it.copy(
                            phase = VoiceImePhase.PASSWORD_BLOCKED,
                            livePreviewText = "",
                            error = null,
                            canRetryLastRecording = false,
                        )
                    }
                    return
                }

                val textToCommit = formatCommitText(result.text)
                if (textToCommit.isEmpty()) {
                    lastFailedPcm = null
                    setError(VoiceImeError.SILENCE, canRetry = false)
                    return
                }

                // commitText replaces any selection or composing range. Offer Undo only when
                // inserting at a known caret and the editor subsequently confirms the new position.
                val start = caret
                discardUndo()
                if (start != null && start <= Int.MAX_VALUE - textToCommit.length) {
                    lastDictation = DictationRange(start, start + textToCommit.length, didCommitInCurrentEditor)
                }
                val committed = try {
                    commitText(textToCommit)
                } catch (error: RuntimeException) {
                    discardUndo()
                    throw error
                }
                if (!committed) {
                    discardUndo()
                    if (sealedPcm != null) lastFailedPcm = sealedPcm
                    emitLatency("commit_failed", result.route, resultReceivedAtMs)
                    setError(VoiceImeError.COMMIT_FAILED, canRetry = lastFailedPcm != null)
                    return
                }

                val pcmBytes = sealedPcm?.size?.toLong() ?: 0L
                val audioDurationMs = if (pcmBytes > 0L) {
                    pcmBytes * 1_000L / PCM_BYTES_PER_SECOND
                } else {
                    duration(micStartedAtMs, stopRequestedAtMs).coerceAtLeast(0L)
                }
                if (audioDurationMs > 0L) {
                    onUsageRecorded(result.route, audioDurationMs)
                }

                lastFailedPcm = null
                didCommitInCurrentEditor = true
                emitLatency("success", result.route, resultReceivedAtMs)
                hapticFeedback(ImeHaptic.SUCCESS)

                mutableUiState.update {
                    it.copy(
                        phase = VoiceImePhase.SUCCESS,
                        lastCommitRoute = result.route,
                        audioLevel = 0f,
                        livePreviewText = "",
                        error = null,
                        canRetryLastRecording = false,
                        canUndoLastCommit = canUndo,
                    )
                }

                if (currentConfig.autoReturnToPreviousKeyboard) {
                    delay(switchBackDelayMs)
                    if (generation == editorGeneration &&
                        session == sessionGeneration &&
                        currentConfig.autoReturnToPreviousKeyboard
                    ) {
                        switchToPreviousIme()
                    }
                }
            }
            is TranscriptionResult.Failure -> {
                emitLatency("failure_${result.reason.name.lowercase()}", null, resultReceivedAtMs)
                val retryable = !passwordField &&
                    sealedPcm != null &&
                    result.reason in RETRYABLE_FAILURE_REASONS
                lastFailedPcm = if (retryable) sealedPcm else null
                setError(mapError(result.reason), canRetry = retryable)
            }
        }
    }

    private fun formatCommitText(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        val needsLeadingSpace = didCommitInCurrentEditor &&
            trimmed.first() !in NO_LEADING_SPACE_CHARS
        return if (needsLeadingSpace) " $trimmed" else trimmed
    }

    private fun setError(error: VoiceImeError, canRetry: Boolean) {
        recording.set(null)
        timerJob?.cancel()
        timerJob = null
        watchdogJob?.cancel()
        watchdogJob = null
        activeAudioHandle = null
        hapticFeedback(ImeHaptic.ERROR)
        mutableUiState.update {
            it.copy(
                phase = VoiceImePhase.ERROR,
                audioLevel = 0f,
                livePreviewText = "",
                error = error,
                canRetryLastRecording = canRetry,
            )
        }
    }

    private fun reloadSettings(
        shouldPreconnect: Boolean,
        shouldAutoStart: Boolean = false,
    ) {
        reloadSettingsJob?.cancel()
        val generation = editorGeneration
        val sessionAtStart = sessionGeneration
        reloadSettingsJob = scope.launch {
            val loaded = withContext(ioDispatcher) { settingsRepository.get() }
            if (generation != editorGeneration) return@launch
            currentConfig = loaded
            mutableUiState.update {
                it.copy(
                    language = loaded.language,
                    mode = loaded.mode,
                    codeSwitchingEnglish = loaded.codeSwitchingEnglish,
                    autoReturnToPreviousKeyboard = loaded.autoReturnToPreviousKeyboard,
                    showLivePreview = loaded.showLivePreview,
                    phase = if (passwordField) VoiceImePhase.PASSWORD_BLOCKED else it.phase,
                )
            }
            if (shouldAutoStart && loaded.autoStartOnOpen && !passwordField && hasMicPermission()) {
                val apiKey = withContext(ioDispatcher) { apiKeyProvider() }
                if (generation != editorGeneration ||
                    sessionAtStart != sessionGeneration ||
                    passwordField ||
                    mutableUiState.value.phase != VoiceImePhase.IDLE
                ) {
                    return@launch
                }
                if (!apiKey.isNullOrBlank()) {
                    startRecording()
                    return@launch
                }
            }
            if (shouldPreconnect &&
                !passwordField &&
                hasMicPermission() &&
                sessionAtStart == sessionGeneration &&
                mutableUiState.value.phase == VoiceImePhase.IDLE
            ) {
                startPreconnect(generation, loaded)
            }
        }
    }

    private fun startPreconnect(generation: Long, config: TranscriptionConfig) {
        preconnectJob?.cancel()
        preconnectJob = scope.launch {
            val apiKey = withContext(ioDispatcher) { apiKeyProvider() } ?: return@launch
            if (generation != editorGeneration || passwordField) return@launch
            repository.prepare(apiKey, config)
        }
    }

    private fun cancelPreconnect() {
        preconnectJob?.cancel()
        preconnectJob = null
        repository.releasePrepared()
    }

    private fun cancelActiveSession(resetToIdle: Boolean) {
        sessionGeneration++
        primaryPressStartedRecording = false
        pendingStopAfterMicStart = false
        recording.set(null)
        timerJob?.cancel()
        timerJob = null
        watchdogJob?.cancel()
        watchdogJob = null
        activeAudioHandle?.cancelImmediately()
        activeAudioHandle = null
        sessionJob?.cancel()
        sessionJob = null
        if (resetToIdle) {
            resetUiForCurrentField()
        }
    }

    private fun resetUiForCurrentField() {
        mutableUiState.update {
            it.copy(
                phase = if (passwordField) VoiceImePhase.PASSWORD_BLOCKED else VoiceImePhase.IDLE,
                actionType = currentActionType,
                isLiveConnected = null,
                elapsedSeconds = 0,
                audioLevel = 0f,
                livePreviewText = "",
                error = null,
                canRetryLastRecording = false,
                canUndoLastCommit = !passwordField && canUndo,
            )
        }
    }

    private fun emitLatency(
        outcome: String,
        route: TranscriptionResult.Route?,
        resultReceivedAtMs: Long,
    ) {
        onLatency(
            LatencySnapshot(
                outcome = outcome,
                route = route,
                tapToMicMs = duration(recordTappedAtMs, micStartedAtMs),
                stopToResultMs = duration(stopRequestedAtMs, resultReceivedAtMs),
                resultToCommitMs = (clock.elapsedRealtimeMs() - resultReceivedAtMs).coerceAtLeast(0L),
                tapToResultMs = duration(recordTappedAtMs, resultReceivedAtMs),
            ),
        )
    }

    private fun duration(startMs: Long, endMs: Long): Long =
        if (startMs > 0L && endMs >= startMs) endMs - startMs else -1L

    private fun mapError(reason: TranscriptionResult.FailureReason): VoiceImeError = when (reason) {
        TranscriptionResult.FailureReason.EMPTY_AUDIO,
        TranscriptionResult.FailureReason.SILENCE,
        -> VoiceImeError.SILENCE
        TranscriptionResult.FailureReason.INVALID_API_KEY -> VoiceImeError.INVALID_API_KEY
        TranscriptionResult.FailureReason.QUOTA -> VoiceImeError.QUOTA
        TranscriptionResult.FailureReason.NETWORK -> VoiceImeError.NETWORK
        TranscriptionResult.FailureReason.SERVICE_UNAVAILABLE -> VoiceImeError.SERVICE_UNAVAILABLE
        TranscriptionResult.FailureReason.UNKNOWN -> VoiceImeError.TRANSCRIPTION_FAILED
    }

    companion object {
        private const val DEFAULT_PROCESSING_TIMEOUT_MS = 45_000L
        private const val DEFAULT_SWITCH_BACK_DELAY_MS = 220L
        private const val TIMER_TICK_MS = 250L
        private const val LEVEL_THROTTLE_MS = 50L
        private const val PCM_BYTES_PER_SECOND = 32_000L
        private const val HOLD_TO_SPEAK_THRESHOLD_MS = 400L
        private const val BACKSPACE_REPEAT_INITIAL_DELAY_MS = 350L
        private const val BACKSPACE_FAST_THRESHOLD_MS = 950L
        private const val BACKSPACE_REPEAT_SLOW_MS = 75L
        private const val BACKSPACE_REPEAT_FAST_MS = 40L
        private const val BACKSPACE_CLEAR_ALL_DELAY_MS = 1_600L
        private const val BACKSPACE_FALLBACK_CHUNK_SIZE = 8
        private const val BACKSPACE_FALLBACK_INTERVAL_MS = 45L
        private const val BACKSPACE_FALLBACK_MAX_CHUNKS = 50
        private val BUSY_PHASES = setOf(
            VoiceImePhase.STARTING_MIC,
            VoiceImePhase.RECORDING,
            VoiceImePhase.PROCESSING,
        )
        private val RETRYABLE_FAILURE_REASONS = setOf(
            TranscriptionResult.FailureReason.NETWORK,
            TranscriptionResult.FailureReason.SERVICE_UNAVAILABLE,
            TranscriptionResult.FailureReason.QUOTA,
            TranscriptionResult.FailureReason.UNKNOWN,
            TranscriptionResult.FailureReason.INVALID_API_KEY,
        )
        private val NO_LEADING_SPACE_CHARS = setOf('.', ',', '!', '?', ':', ';', ')', ']', '}', '…')
    }
}
