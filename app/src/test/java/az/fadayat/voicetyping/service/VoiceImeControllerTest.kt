package az.fadayat.voicetyping.service

import az.fadayat.voicetyping.data.AudioCaptureHandle
import az.fadayat.voicetyping.data.AudioCaptureSource
import az.fadayat.voicetyping.data.AudioChunk
import az.fadayat.voicetyping.data.CaptureEndReason
import az.fadayat.voicetyping.domain.ApiKeyVerificationResult
import az.fadayat.voicetyping.domain.ElapsedClock
import az.fadayat.voicetyping.domain.TranscriptionConfig
import az.fadayat.voicetyping.domain.TranscriptionLanguage
import az.fadayat.voicetyping.domain.TranscriptionMode
import az.fadayat.voicetyping.domain.TranscriptionRepository
import az.fadayat.voicetyping.domain.TranscriptionResult
import az.fadayat.voicetyping.domain.TranscriptionSettingsRepository
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceImeControllerTest {
    @Test
    fun happyPathDictationCommitsTextAndSwitchesBackWhenAutoReturnEnabled() = runTest {
        val harness = createHarness(this)
        harness.settings.config = TranscriptionConfig(
            autoReturnToPreviousKeyboard = true,
            showLivePreview = true,
        )
        harness.controller.onStartInput(isPassword = false)
        harness.controller.onStartInputView(isPassword = false)
        runCurrent()
        assertTrue(harness.controller.uiState.value.showLivePreview)

        harness.controller.onPrimaryAction()
        runCurrent()
        harness.audioSource.emitStarted()
        runCurrent()
        assertEquals(VoiceImePhase.RECORDING, harness.controller.uiState.value.phase)

        harness.repository.emitLiveStatus(true)
        runCurrent()
        assertEquals(true, harness.controller.uiState.value.isLiveConnected)

        harness.audioSource.emitChunk(voicedChunk(), level = 0.6f)
        runCurrent()
        harness.repository.emitPreview("Salam")
        runCurrent()
        assertEquals("Salam", harness.controller.uiState.value.livePreviewText)

        harness.controller.onPrimaryAction() // Stop
        runCurrent()
        assertEquals(VoiceImePhase.PROCESSING, harness.controller.uiState.value.phase)

        harness.audioSource.finishCapture()
        harness.repository.completeTranscribe(
            TranscriptionResult.Success("Salam dünya", TranscriptionResult.Route.LIVE),
        )
        runCurrent()

        assertEquals(listOf("Salam dünya"), harness.committedTexts)
        assertEquals(VoiceImePhase.SUCCESS, harness.controller.uiState.value.phase)
        assertEquals(TranscriptionResult.Route.LIVE, harness.controller.uiState.value.lastCommitRoute)
        assertFalse(harness.switchedBack)

        advanceTimeBy(250L)
        assertTrue(harness.switchedBack)
    }

    @Test
    fun cancelDuringProcessingImmediatelyResetsToIdleWithoutCommitting() = runTest {
        val harness = createHarness(this)
        harness.controller.onStartInput(isPassword = false)
        runCurrent()

        harness.controller.onPrimaryAction()
        runCurrent()
        harness.audioSource.emitStarted()
        runCurrent()
        harness.controller.onPrimaryAction() // -> PROCESSING
        runCurrent()
        assertEquals(VoiceImePhase.PROCESSING, harness.controller.uiState.value.phase)

        harness.controller.onCancelAction()
        runCurrent()

        assertEquals(VoiceImePhase.IDLE, harness.controller.uiState.value.phase)
        assertTrue(harness.audioSource.cancelledImmediately)
        assertTrue(harness.committedTexts.isEmpty())
    }

    @Test
    fun staleWatchdogFromFirstSessionNeverCancelsSecondSession() = runTest {
        val harness = createHarness(this, processingTimeoutMs = 1_000L)
        harness.controller.onStartInput(isPassword = false)
        runCurrent()

        // Session 1 enters PROCESSING and starts 1000ms watchdog
        harness.controller.onPrimaryAction()
        runCurrent()
        harness.audioSource.emitStarted()
        runCurrent()
        harness.controller.onPrimaryAction()
        runCurrent()
        assertEquals(VoiceImePhase.PROCESSING, harness.controller.uiState.value.phase)

        // User cancels session 1 at t=500ms and starts session 2
        advanceTimeBy(500L)
        harness.controller.onCancelAction()
        runCurrent()
        harness.controller.onPrimaryAction()
        runCurrent()
        harness.audioSource.emitStarted()
        runCurrent()
        assertEquals(VoiceImePhase.RECORDING, harness.controller.uiState.value.phase)

        // Advance past session 1's old 1000ms deadline
        advanceTimeBy(600L)
        assertEquals(VoiceImePhase.RECORDING, harness.controller.uiState.value.phase)

        harness.controller.onDestroy()
        runCurrent()
    }

    @Test
    fun maxDurationCaptureEndTransitionsToProcessingAutomatically() = runTest {
        val harness = createHarness(this)
        harness.controller.onStartInput(isPassword = false)
        runCurrent()

        harness.controller.onPrimaryAction()
        runCurrent()
        harness.audioSource.emitStarted()
        runCurrent()
        assertEquals(VoiceImePhase.RECORDING, harness.controller.uiState.value.phase)

        harness.audioSource.finishCapture(CaptureEndReason.MAX_DURATION_REACHED)
        runCurrent()
        assertEquals(VoiceImePhase.PROCESSING, harness.controller.uiState.value.phase)

        harness.controller.onDestroy()
        runCurrent()
    }

    @Test
    fun networkFailureRetainsInRamRetryBufferAndClearsOnFieldChange() = runTest {
        val harness = createHarness(this)
        harness.settings.config = TranscriptionConfig(autoReturnToPreviousKeyboard = false)
        harness.controller.onStartInput(isPassword = false)
        runCurrent()

        harness.controller.onPrimaryAction()
        runCurrent()
        harness.audioSource.emitStarted()
        runCurrent()
        val pcm = voicedChunk()
        harness.audioSource.emitChunk(pcm)
        harness.controller.onPrimaryAction() // Stop
        harness.audioSource.finishCapture()
        harness.repository.sealRecording(pcm)
        harness.repository.completeTranscribe(
            TranscriptionResult.Failure(TranscriptionResult.FailureReason.NETWORK),
        )
        runCurrent()

        assertEquals(VoiceImePhase.ERROR, harness.controller.uiState.value.phase)
        assertEquals(VoiceImeError.NETWORK, harness.controller.uiState.value.error)
        assertTrue(harness.controller.uiState.value.canRetryLastRecording)

        // Retry succeeds without re-recording
        harness.repository.nextPcmResult =
            TranscriptionResult.Success("Bərpa olunan mətn", TranscriptionResult.Route.BATCH_TRANSCRIBE)
        harness.controller.onRetryLastRecording()
        runCurrent()

        assertEquals(listOf("Bərpa olunan mətn"), harness.committedTexts)
        assertFalse(harness.controller.uiState.value.canRetryLastRecording)

        // Buffer wipes on new failure + field change
        harness.repository.resetDeferred()
        harness.controller.onPrimaryAction()
        runCurrent()
        harness.audioSource.emitStarted()
        runCurrent()
        harness.controller.onPrimaryAction()
        harness.audioSource.finishCapture()
        harness.repository.sealRecording(pcm)
        harness.repository.completeTranscribe(
            TranscriptionResult.Failure(TranscriptionResult.FailureReason.NETWORK),
        )
        runCurrent()
        assertTrue(harness.controller.uiState.value.canRetryLastRecording)

        harness.controller.onStartInput(isPassword = false)
        runCurrent()
        assertFalse(harness.controller.uiState.value.canRetryLastRecording)
    }

    @Test
    fun consecutiveDictationAddsSpaceAndUndoDeletesCommittedLength() = runTest {
        val harness = createHarness(this)
        harness.settings.config = TranscriptionConfig(autoReturnToPreviousKeyboard = false)
        harness.controller.onStartInput(isPassword = false)
        runCurrent()

        // Dictation 1
        harness.controller.onPrimaryAction()
        runCurrent()
        harness.audioSource.emitStarted()
        runCurrent()
        harness.controller.onPrimaryAction()
        harness.audioSource.finishCapture()
        harness.repository.completeTranscribe(
            TranscriptionResult.Success("Salam", TranscriptionResult.Route.LIVE),
        )
        runCurrent()
        assertEquals("Salam", harness.committedTexts[0])
        assertTrue(harness.controller.uiState.value.canUndoLastCommit)

        // Dictation 2 adds separating space automatically
        harness.repository.resetDeferred()
        harness.controller.onPrimaryAction()
        runCurrent()
        harness.audioSource.emitStarted()
        runCurrent()
        harness.controller.onPrimaryAction()
        harness.audioSource.finishCapture()
        harness.repository.completeTranscribe(
            TranscriptionResult.Success("dünya", TranscriptionResult.Route.LIVE),
        )
        runCurrent()
        assertEquals(" dünya", harness.committedTexts[1])

        // Undo removes exact length of second commit (" dünya".length == 6)
        harness.controller.onUndoLastCommit()
        assertEquals(listOf(6), harness.deletedCounts)
        assertFalse(harness.controller.uiState.value.canUndoLastCommit)
    }

    @Test
    fun passwordFieldBlocksRecordingAndSkipsPreconnect() = runTest {
        val harness = createHarness(this)
        harness.controller.onStartInput(isPassword = true)
        harness.controller.onStartInputView(isPassword = true)
        runCurrent()

        assertEquals(VoiceImePhase.PASSWORD_BLOCKED, harness.controller.uiState.value.phase)
        assertEquals(0, harness.repository.prepareCalls)

        harness.controller.onPrimaryAction()
        runCurrent()
        assertEquals(VoiceImePhase.PASSWORD_BLOCKED, harness.controller.uiState.value.phase)
        assertEquals(0, harness.audioSource.sessionCount)
    }

    @Test
    fun cycleLanguageAndToggleModePersistUpdatedSettings() = runTest {
        val harness = createHarness(this)
        harness.controller.onStartInput(isPassword = false)
        runCurrent()

        assertEquals(TranscriptionLanguage.AZERBAIJANI, harness.controller.uiState.value.language)
        assertEquals(TranscriptionMode.VERBATIM, harness.controller.uiState.value.mode)

        harness.controller.onCycleLanguage()
        harness.controller.onToggleMode()
        runCurrent()

        assertEquals(TranscriptionLanguage.ENGLISH, harness.controller.uiState.value.language)
        assertEquals(TranscriptionMode.SMART, harness.controller.uiState.value.mode)
        assertEquals(TranscriptionLanguage.ENGLISH, harness.settings.config.language)
        assertEquals(TranscriptionMode.SMART, harness.settings.config.mode)
    }

    private fun voicedChunk(): ByteArray = ByteArray(1_600) { 10 }

    private fun createHarness(
        testScope: TestScope,
        processingTimeoutMs: Long = 45_000L,
    ): Harness {
        val dispatcher = StandardTestDispatcher(testScope.testScheduler)
        val repository = FakeRepository()
        val audioSource = FakeAudioSource()
        val settings = FakeSettingsRepository()
        val clock = AtomicLong(1_000L)
        val committed = mutableListOf<String>()
        val deleted = mutableListOf<Int>()
        var switchedBack = false
        var enterCount = 0

        val controller = VoiceImeController(
            repository = repository,
            audioSource = audioSource,
            settingsRepository = settings,
            apiKeyProvider = { "test-api-key-valid" },
            hasMicPermission = { true },
            commitText = { text ->
                committed += text
                true
            },
            deleteBackward = { count ->
                deleted += count
                true
            },
            sendEnterAction = { enterCount++ },
            switchToPreviousIme = { switchedBack = true },
            hapticFeedback = {},
            scope = testScope,
            ioDispatcher = dispatcher,
            clock = ElapsedClock { clock.get() },
            processingTimeoutMs = processingTimeoutMs,
            switchBackDelayMs = 200L,
        )

        return Harness(
            controller = controller,
            repository = repository,
            audioSource = audioSource,
            settings = settings,
            committedTexts = committed,
            deletedCounts = deleted,
            isSwitchedBack = { switchedBack },
        )
    }

    private class Harness(
        val controller: VoiceImeController,
        val repository: FakeRepository,
        val audioSource: FakeAudioSource,
        val settings: FakeSettingsRepository,
        val committedTexts: MutableList<String>,
        val deletedCounts: MutableList<Int>,
        private val isSwitchedBack: () -> Boolean,
    ) {
        val switchedBack: Boolean get() = isSwitchedBack()
    }

    private class FakeSettingsRepository : TranscriptionSettingsRepository {
        var config = TranscriptionConfig()
        override fun get(): TranscriptionConfig = config
        override fun save(config: TranscriptionConfig) {
            this.config = config
        }
    }

    private class FakeAudioSource : AudioCaptureSource {
        var sessionCount = 0
        var cancelledImmediately = false
        private var onStartedCallback: () -> Unit = {}
        private var onCaptureEndedCallback: (CaptureEndReason) -> Unit = {}
        private var chunksFlow = MutableSharedFlow<AudioChunk>(extraBufferCapacity = 16)
        private var completionDeferred = CompletableDeferred<Unit>()

        override fun createSession(
            onStarted: () -> Unit,
            onCaptureEnded: (CaptureEndReason) -> Unit,
        ): AudioCaptureHandle {
            sessionCount++
            cancelledImmediately = false
            onStartedCallback = onStarted
            onCaptureEndedCallback = onCaptureEnded
            chunksFlow = MutableSharedFlow(extraBufferCapacity = 16)
            completionDeferred = CompletableDeferred()
            return object : AudioCaptureHandle {
                override val chunks: Flow<AudioChunk> = flow {
                    val wait = completionDeferred
                    while (!wait.isCompleted) {
                        kotlinx.coroutines.delay(10L)
                    }
                }

                override fun requestStop(drainTailMs: Long) {
                    completionDeferred.complete(Unit)
                }

                override fun cancelImmediately() {
                    cancelledImmediately = true
                    completionDeferred.complete(Unit)
                }
            }
        }

        fun emitStarted() = onStartedCallback()

        suspend fun emitChunk(pcm: ByteArray, level: Float = 0.5f) {
            chunksFlow.emit(AudioChunk(pcm, level))
        }

        fun finishCapture(reason: CaptureEndReason = CaptureEndReason.USER_STOPPED) {
            completionDeferred.complete(Unit)
            onCaptureEndedCallback(reason)
        }
    }

    private class FakeRepository : TranscriptionRepository {
        var prepareCalls = 0
        var nextPcmResult: TranscriptionResult =
            TranscriptionResult.Success("OK", TranscriptionResult.Route.BATCH_TRANSCRIBE)
        private var transcribeDeferred = CompletableDeferred<TranscriptionResult>()
        private var previewCallback: (String) -> Unit = {}
        private var sealedCallback: (ByteArray) -> Unit = {}
        private var liveStatusCallback: (Boolean) -> Unit = {}

        fun resetDeferred() {
            transcribeDeferred = CompletableDeferred()
        }

        fun emitPreview(text: String) = previewCallback(text)

        fun emitLiveStatus(active: Boolean) = liveStatusCallback(active)

        fun sealRecording(pcm: ByteArray) = sealedCallback(pcm)

        fun completeTranscribe(result: TranscriptionResult) {
            transcribeDeferred.complete(result)
        }

        override suspend fun prepare(apiKey: String, config: TranscriptionConfig): Boolean {
            prepareCalls++
            return true
        }

        override suspend fun transcribe(
            apiKey: String,
            pcmChunks: Flow<ByteArray>,
            config: TranscriptionConfig,
            onLivePreview: (String) -> Unit,
            onRecordingSealed: (ByteArray) -> Unit,
            onLiveStatusChanged: (Boolean) -> Unit,
        ): TranscriptionResult {
            previewCallback = onLivePreview
            sealedCallback = onRecordingSealed
            liveStatusCallback = onLiveStatusChanged
            return transcribeDeferred.await()
        }

        override suspend fun transcribePcm(
            apiKey: String,
            pcm: ByteArray,
            config: TranscriptionConfig,
        ): TranscriptionResult = nextPcmResult

        override suspend fun verifyApiKey(apiKey: String): ApiKeyVerificationResult =
            ApiKeyVerificationResult.VALID

        override fun resetLiveCooldown() = Unit

        override fun releasePrepared() = Unit
    }
}
