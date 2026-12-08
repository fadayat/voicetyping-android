package az.fadayat.voicetyping.service

import android.view.inputmethod.EditorInfo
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
import org.junit.Assert.assertArrayEquals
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
        harness.controller.onStartInput(isPassword = false, initialSelStart = 12, initialSelEnd = 12)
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
        assertFalse(harness.controller.uiState.value.canUndoLastCommit)
        harness.controller.onUpdateSelection(12, 12, 17, 17, -1, -1)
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

        harness.controller.onUpdateSelection(17, 17, 23, 23, -1, -1)
        harness.controller.onUndoLastCommit()
        assertEquals(listOf(17 to 23), harness.removedRanges)
        assertTrue(harness.deletedCounts.isEmpty())
        assertFalse(harness.controller.uiState.value.canUndoLastCommit)
    }

    @Test
    fun movingOrSelectingInTheEditorPermanentlyDisablesUndo() = runTest {
        for ((newStart, newEnd) in listOf(2 to 2, 5 to 9)) {
            val harness = createHarness(this)
            harness.controller.onStartInput(isPassword = false, initialSelStart = 8, initialSelEnd = 8)
            dictate(harness, "Salam")
            harness.controller.onUpdateSelection(8, 8, 13, 13, -1, -1)
            assertTrue(harness.controller.uiState.value.canUndoLastCommit)

            harness.controller.onUpdateSelection(13, 13, newStart, newEnd, -1, -1)
            harness.controller.onUpdateSelection(newStart, newEnd, 13, 13, -1, -1)
            assertFalse(harness.controller.uiState.value.canUndoLastCommit)
            harness.controller.onUndoLastCommit()
            assertTrue(harness.removedRanges.isEmpty())
        }
    }

    @Test
    fun unknownSelectedAndComposingRangesDoNotAuthorizeUndo() = runTest {
        for ((start, end) in listOf(-1 to -1, 4 to 7, 7 to 4, 4 to 4)) {
            val harness = createHarness(this)
            harness.controller.onStartInput(isPassword = false, initialSelStart = start, initialSelEnd = end)
            if (start == 4 && end == 4) {
                harness.controller.onUpdateSelection(4, 4, 4, 4, 4, 7)
            }
            dictate(harness, "Salam")
            harness.controller.onUpdateSelection(start, end, 9, 9, -1, -1)
            harness.controller.onUndoLastCommit()
            assertFalse(harness.controller.uiState.value.canUndoLastCommit)
            assertTrue(harness.removedRanges.isEmpty())
            assertEquals(listOf("Salam"), harness.committedTexts)
        }
    }

    @Test
    fun missingOrStaleSelectionAcknowledgementCannotArmUndo() = runTest {
        val harness = createHarness(this)
        harness.controller.onStartInput(isPassword = false, initialSelStart = 3, initialSelEnd = 3)
        dictate(harness, "Salam")
        harness.controller.onUndoLastCommit()
        assertTrue(harness.removedRanges.isEmpty())

        harness.controller.onUpdateSelection(2, 2, 8, 8, -1, -1)
        harness.controller.onUndoLastCommit()
        assertFalse(harness.controller.uiState.value.canUndoLastCommit)
        assertTrue(harness.removedRanges.isEmpty())

        dictate(harness, "dünya")
        harness.controller.onStartInput(isPassword = false, initialSelStart = 0, initialSelEnd = 0)
        harness.controller.onUpdateSelection(8, 8, 13, 13, -1, -1)
        harness.controller.onUndoLastCommit()
        assertTrue(harness.removedRanges.isEmpty())
    }

    @Test
    fun lateSealFromPreviousEditorCannotSupplyTheNextWatchdogRetry() = runTest {
        val harness = createHarness(this, processingTimeoutMs = 200L)
        harness.controller.onStartInput(isPassword = false)
        harness.controller.onPrimaryAction()
        runCurrent()
        val oldSeal = harness.repository.sealedCallback
        val oldAudio = byteArrayOf(1, 2)

        harness.controller.onStartInput(isPassword = false)
        for (currentAudio in listOf(null, byteArrayOf(3, 4))) {
            harness.repository.resetDeferred()
            harness.controller.onPrimaryAction()
            runCurrent()
            harness.audioSource.emitStarted()
            runCurrent()
            harness.controller.onPrimaryAction()
            if (currentAudio != null) harness.repository.sealRecording(currentAudio)
            // The repository can still invoke a retired session's callback from its IO thread.
            val lateSeal = Thread { oldSeal(oldAudio) }
            lateSeal.start()
            lateSeal.join()

            advanceTimeBy(201L)
            assertEquals(VoiceImeError.SERVICE_DELAY, harness.controller.uiState.value.error)
            assertEquals(currentAudio != null, harness.controller.uiState.value.canRetryLastRecording)
            harness.controller.onRetryLastRecording()
            runCurrent()
            assertArrayEquals(currentAudio, harness.repository.lastRetriedPcm)
        }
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

    @Test
    fun toggleAutoReturnPersistsWithoutCancellingActiveRecordingOrPreconnect() = runTest {
        val harness = createHarness(this)
        harness.settings.config = TranscriptionConfig(autoReturnToPreviousKeyboard = true)
        harness.controller.onStartInput(isPassword = false)
        harness.controller.onStartInputView(isPassword = false)
        runCurrent()
        assertEquals(1, harness.repository.prepareCalls)
        assertTrue(harness.controller.uiState.value.autoReturnToPreviousKeyboard)

        // Toggling in IDLE updates state and persists without invalidating preconnect
        harness.controller.onToggleAutoReturn()
        runCurrent()
        assertEquals(1, harness.repository.prepareCalls)
        assertFalse(harness.controller.uiState.value.autoReturnToPreviousKeyboard)
        assertFalse(harness.settings.config.autoReturnToPreviousKeyboard)

        // Re-enable auto-return, start recording, then toggle off mid-recording
        harness.controller.onToggleAutoReturn()
        runCurrent()
        assertTrue(harness.controller.uiState.value.autoReturnToPreviousKeyboard)

        harness.controller.onPrimaryAction()
        runCurrent()
        harness.audioSource.emitStarted()
        runCurrent()
        assertEquals(VoiceImePhase.RECORDING, harness.controller.uiState.value.phase)

        harness.controller.onToggleAutoReturn()
        runCurrent()
        assertEquals(VoiceImePhase.RECORDING, harness.controller.uiState.value.phase)
        assertFalse(harness.controller.uiState.value.autoReturnToPreviousKeyboard)
        assertFalse(harness.settings.config.autoReturnToPreviousKeyboard)

        harness.controller.onPrimaryAction() // Stop
        harness.audioSource.finishCapture()
        harness.repository.completeTranscribe(
            TranscriptionResult.Success("Salam", TranscriptionResult.Route.LIVE),
        )
        runCurrent()

        assertEquals(listOf("Salam"), harness.committedTexts)
        assertEquals(VoiceImePhase.SUCCESS, harness.controller.uiState.value.phase)
        advanceTimeBy(300L)
        assertFalse(harness.switchedBack)
    }

    @Test
    fun toggleAutoReturnToFalseDuringSwitchBackDelayCancelsAutoSwitch() = runTest {
        val harness = createHarness(this)
        harness.settings.config = TranscriptionConfig(autoReturnToPreviousKeyboard = true)
        harness.controller.onStartInput(isPassword = false)
        harness.controller.onStartInputView(isPassword = false)
        runCurrent()

        harness.controller.onPrimaryAction()
        runCurrent()
        harness.audioSource.emitStarted()
        runCurrent()
        harness.controller.onPrimaryAction()
        harness.audioSource.finishCapture()
        harness.repository.completeTranscribe(
            TranscriptionResult.Success("Test", TranscriptionResult.Route.LIVE),
        )
        runCurrent()

        assertEquals(VoiceImePhase.SUCCESS, harness.controller.uiState.value.phase)
        advanceTimeBy(100L)
        assertFalse(harness.switchedBack)

        harness.controller.onToggleAutoReturn()
        runCurrent()
        advanceTimeBy(200L)
        assertFalse(harness.switchedBack)
        assertFalse(harness.controller.uiState.value.autoReturnToPreviousKeyboard)
    }

    @Test
    fun autoStartOnOpenStartsRecordingOnFreshViewOpenWhenEnabledAndConfigured() = runTest {
        val harness = createHarness(this)
        harness.settings.config = TranscriptionConfig(autoStartOnOpen = true)
        harness.controller.onStartInput(isPassword = false)
        harness.controller.onStartInputView(isPassword = false, restarting = false)
        runCurrent()

        assertEquals(1, harness.audioSource.sessionCount)
        assertEquals(0, harness.repository.prepareCalls)
        assertEquals(VoiceImePhase.STARTING_MIC, harness.controller.uiState.value.phase)

        harness.audioSource.emitStarted()
        runCurrent()
        assertEquals(VoiceImePhase.RECORDING, harness.controller.uiState.value.phase)

        harness.controller.onDestroy()
        runCurrent()
    }

    @Test
    fun autoStartOnOpenSkipsWhenRestartingOrPasswordOrMissingPermissionOrMissingKey() = runTest {
        // 1. Restarting input view should preconnect, not auto-start
        val restartHarness = createHarness(this)
        restartHarness.settings.config = TranscriptionConfig(autoStartOnOpen = true)
        restartHarness.controller.onStartInput(isPassword = false)
        restartHarness.controller.onStartInputView(isPassword = false, restarting = true)
        runCurrent()
        assertEquals(0, restartHarness.audioSource.sessionCount)
        assertEquals(VoiceImePhase.IDLE, restartHarness.controller.uiState.value.phase)
        assertEquals(1, restartHarness.repository.prepareCalls)

        // 2. Password field should block recording and preconnect
        val passwordHarness = createHarness(this)
        passwordHarness.settings.config = TranscriptionConfig(autoStartOnOpen = true)
        passwordHarness.controller.onStartInput(isPassword = true)
        passwordHarness.controller.onStartInputView(isPassword = true, restarting = false)
        runCurrent()
        assertEquals(0, passwordHarness.audioSource.sessionCount)
        assertEquals(VoiceImePhase.PASSWORD_BLOCKED, passwordHarness.controller.uiState.value.phase)
        assertEquals(0, passwordHarness.repository.prepareCalls)

        // 3. Missing mic permission should not start recording or preconnect
        val noMicHarness = createHarness(this, hasMicPermission = { false })
        noMicHarness.settings.config = TranscriptionConfig(autoStartOnOpen = true)
        noMicHarness.controller.onStartInput(isPassword = false)
        noMicHarness.controller.onStartInputView(isPassword = false, restarting = false)
        runCurrent()
        assertEquals(0, noMicHarness.audioSource.sessionCount)
        assertEquals(VoiceImePhase.IDLE, noMicHarness.controller.uiState.value.phase)
        assertEquals(0, noMicHarness.repository.prepareCalls)

        // 4. Blank/null API key should not start recording or preconnect
        val noKeyHarness = createHarness(this, apiKeyProvider = { null })
        noKeyHarness.settings.config = TranscriptionConfig(autoStartOnOpen = true)
        noKeyHarness.controller.onStartInput(isPassword = false)
        noKeyHarness.controller.onStartInputView(isPassword = false, restarting = false)
        runCurrent()
        assertEquals(0, noKeyHarness.audioSource.sessionCount)
        assertEquals(VoiceImePhase.IDLE, noKeyHarness.controller.uiState.value.phase)
        assertEquals(0, noKeyHarness.repository.prepareCalls)
    }

    @Test
    fun autoStartOnOpenDoesNotStartIfImeHiddenBeforeSettingsLoadFinishes() = runTest {
        val harness = createHarness(this)
        harness.settings.config = TranscriptionConfig(autoStartOnOpen = true)
        harness.controller.onStartInput(isPassword = false)
        harness.controller.onStartInputView(isPassword = false, restarting = false)
        harness.controller.onFinishInputView()
        runCurrent()

        assertEquals(0, harness.audioSource.sessionCount)
        assertEquals(VoiceImePhase.IDLE, harness.controller.uiState.value.phase)
        assertEquals(0, harness.repository.prepareCalls)
    }

    @Test
    fun autoStartOnOpenDoesNotDoubleStartIfUserTappedSpeakDuringSettingsLoad() = runTest {
        val harness = createHarness(this)
        harness.settings.config = TranscriptionConfig(autoStartOnOpen = true)
        harness.controller.onStartInput(isPassword = false)
        harness.controller.onStartInputView(isPassword = false, restarting = false)
        harness.controller.onPrimaryAction()
        runCurrent()

        assertEquals(1, harness.audioSource.sessionCount)
        assertEquals(VoiceImePhase.STARTING_MIC, harness.controller.uiState.value.phase)

        harness.controller.onDestroy()
        runCurrent()
    }

    @Test
    fun backspaceHoldRepeatsAndClearsAllAfterLongHold() = runTest {
        val harness = createHarness(this)
        harness.controller.onStartInput(isPassword = false)
        runCurrent()

        harness.controller.onBackspacePressStart()
        runCurrent()
        assertEquals(1, harness.backspaceKeyCount)

        advanceTimeBy(400L)
        assertTrue(harness.backspaceKeyCount >= 2)

        advanceTimeBy(1_400L)
        assertEquals(1, harness.clearAllCalls)
        assertTrue(ImeHaptic.LONG_PRESS_ACTION in harness.haptics)

        harness.controller.onBackspacePressEnd()
        runCurrent()
        advanceTimeBy(500L)
        assertEquals(1, harness.clearAllCalls)
    }

    @Test
    fun backspaceHoldFallbackDeletesInChunksWhenClearAllUnsupported() = runTest {
        val harness = createHarness(this, clearAllResult = false)
        harness.controller.onStartInput(isPassword = false)
        runCurrent()

        harness.controller.onBackspacePressStart()
        advanceTimeBy(1_700L)
        assertEquals(1, harness.clearAllCalls)
        assertTrue(harness.deletedCounts.any { it == 8 })

        harness.controller.onBackspacePressEnd()
        runCurrent()
        val countAfterRelease = harness.deletedCounts.size
        advanceTimeBy(300L)
        assertEquals(countAfterRelease, harness.deletedCounts.size)
    }

    @Test
    fun backspaceShortReleaseDoesNotRepeatOrClearAll() = runTest {
        val harness = createHarness(this)
        harness.controller.onStartInput(isPassword = false)
        runCurrent()

        harness.controller.onBackspacePressStart()
        advanceTimeBy(150L)
        harness.controller.onBackspacePressEnd()
        runCurrent()
        advanceTimeBy(2_000L)

        assertEquals(1, harness.backspaceKeyCount)
        assertEquals(0, harness.clearAllCalls)
        assertTrue(harness.deletedCounts.isEmpty())
    }

    @Test
    fun primaryPressShortTapStaysRecordingAndHoldReleaseStopsRecording() = runTest {
        val harness = createHarness(this)
        harness.settings.config = TranscriptionConfig(autoReturnToPreviousKeyboard = false)
        harness.controller.onStartInput(isPassword = false)
        runCurrent()

        // Short tap (< 400ms) keeps recording active until tapped again
        harness.controller.onPrimaryPressStart()
        runCurrent()
        harness.audioSource.emitStarted()
        runCurrent()
        assertEquals(VoiceImePhase.RECORDING, harness.controller.uiState.value.phase)

        harness.clock.addAndGet(150L)
        harness.controller.onPrimaryPressEnd()
        runCurrent()
        assertEquals(VoiceImePhase.RECORDING, harness.controller.uiState.value.phase)

        harness.controller.onPrimaryPressStart() // Second tap stops
        runCurrent()
        assertEquals(VoiceImePhase.PROCESSING, harness.controller.uiState.value.phase)
        harness.audioSource.finishCapture()
        harness.repository.completeTranscribe(
            TranscriptionResult.Success("Tap", TranscriptionResult.Route.LIVE),
        )
        runCurrent()
        assertEquals(listOf("Tap"), harness.committedTexts)

        // Hold (>= 400ms) stops on release
        harness.repository.resetDeferred()
        harness.controller.onPrimaryPressStart()
        runCurrent()
        harness.audioSource.emitStarted()
        runCurrent()
        assertEquals(VoiceImePhase.RECORDING, harness.controller.uiState.value.phase)

        harness.clock.addAndGet(450L)
        harness.controller.onPrimaryPressEnd()
        runCurrent()
        assertEquals(VoiceImePhase.PROCESSING, harness.controller.uiState.value.phase)

        harness.audioSource.finishCapture()
        harness.repository.completeTranscribe(
            TranscriptionResult.Success("Hold", TranscriptionResult.Route.LIVE),
        )
        runCurrent()
        assertEquals(listOf("Tap", " Hold"), harness.committedTexts)
    }

    @Test
    fun primaryPressHoldReleasedDuringStartingMicStopsOnceMicStarts() = runTest {
        val harness = createHarness(this)
        harness.settings.config = TranscriptionConfig(autoReturnToPreviousKeyboard = false)
        harness.controller.onStartInput(isPassword = false)
        runCurrent()

        harness.controller.onPrimaryPressStart()
        runCurrent()
        assertEquals(VoiceImePhase.STARTING_MIC, harness.controller.uiState.value.phase)

        harness.clock.addAndGet(500L)
        harness.controller.onPrimaryPressEnd()
        runCurrent()
        assertEquals(VoiceImePhase.STARTING_MIC, harness.controller.uiState.value.phase)

        harness.audioSource.emitStarted()
        runCurrent()
        assertEquals(VoiceImePhase.PROCESSING, harness.controller.uiState.value.phase)

        harness.audioSource.finishCapture()
        harness.repository.completeTranscribe(
            TranscriptionResult.Success("Quick", TranscriptionResult.Route.LIVE),
        )
        runCurrent()
        assertEquals(listOf("Quick"), harness.committedTexts)
    }

    @Test
    fun quickPunctuationSpaceAndCursorMoveManageSpacingAndUndoCleanly() = runTest {
        val harness = createHarness(this)
        harness.settings.config = TranscriptionConfig(autoReturnToPreviousKeyboard = false)
        harness.controller.onStartInput(isPassword = false, initialSelStart = 0, initialSelEnd = 0)
        runCurrent()

        // First dictation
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
        harness.controller.onUpdateSelection(0, 0, 5, 5, -1, -1)
        assertTrue(harness.controller.uiState.value.canUndoLastCommit)

        // Comma clears undo and keeps trailing-space rule for next dictation
        harness.controller.onQuickText(",")
        assertFalse(harness.controller.uiState.value.canUndoLastCommit)
        assertEquals(",", harness.committedTexts.last())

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
        assertEquals(" dünya", harness.committedTexts.last())

        // Space does not cause a double leading space on next dictation
        harness.controller.onQuickText(" ")
        assertEquals(" ", harness.committedTexts.last())

        harness.repository.resetDeferred()
        harness.controller.onPrimaryAction()
        runCurrent()
        harness.audioSource.emitStarted()
        runCurrent()
        harness.controller.onPrimaryAction()
        harness.audioSource.finishCapture()
        harness.repository.completeTranscribe(
            TranscriptionResult.Success("necəsən", TranscriptionResult.Route.LIVE),
        )
        runCurrent()
        assertEquals("necəsən", harness.committedTexts.last())

        // Cursor movement fires haptic & clears undo
        harness.controller.onMoveCursor(-1)
        harness.controller.onMoveCursor(1)
        assertEquals(listOf(-1, 1), harness.cursorMoves)
        assertTrue(ImeHaptic.CURSOR_TICK in harness.haptics)
        assertFalse(harness.controller.uiState.value.canUndoLastCommit)
    }

    @Test
    fun resolveImeActionTypeMapsEditorOptionsAndRespectsNoEnterFlag() = runTest {
        assertEquals(ImeActionType.SEND, resolveImeActionType(EditorInfo.IME_ACTION_SEND))
        assertEquals(ImeActionType.SEARCH, resolveImeActionType(EditorInfo.IME_ACTION_SEARCH))
        assertEquals(ImeActionType.DONE, resolveImeActionType(EditorInfo.IME_ACTION_DONE))
        assertEquals(ImeActionType.NEXT, resolveImeActionType(EditorInfo.IME_ACTION_NEXT))
        assertEquals(ImeActionType.GO, resolveImeActionType(EditorInfo.IME_ACTION_GO))
        assertEquals(
            ImeActionType.NEWLINE,
            resolveImeActionType(EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_ENTER_ACTION),
        )
        assertEquals(ImeActionType.NEWLINE, resolveImeActionType(0))

        val harness = createHarness(this)
        harness.controller.onStartInput(isPassword = false, actionType = ImeActionType.SEND)
        runCurrent()
        assertEquals(ImeActionType.SEND, harness.controller.uiState.value.actionType)
    }

    @Test
    fun recordsUsageDurationAndForwardsBluetoothMicPreferenceOnSuccess() = runTest {
        val harness = createHarness(this)
        harness.settings.config = TranscriptionConfig(
            preferBluetoothMic = true,
            autoReturnToPreviousKeyboard = false,
        )
        harness.controller.onStartInput(isPassword = false)
        harness.controller.onStartInputView(isPassword = false)
        runCurrent()

        harness.controller.onPrimaryAction()
        runCurrent()
        assertEquals(true, harness.audioSource.lastPreferBluetoothMic)

        harness.audioSource.emitStarted()
        runCurrent()
        harness.controller.onPrimaryAction()
        harness.audioSource.finishCapture()
        harness.repository.sealRecording(ByteArray(32_000) { 10 })
        harness.repository.completeTranscribe(
            TranscriptionResult.Success("Salam", TranscriptionResult.Route.LIVE),
        )
        runCurrent()

        assertEquals(listOf(TranscriptionResult.Route.LIVE to 1_000L), harness.recordedUsage)
    }

    @Test
    fun failedOrCancelledSessionDoesNotRecordUsage() = runTest {
        val harness = createHarness(this)
        harness.controller.onStartInput(isPassword = false)
        runCurrent()

        // Network failure should not record usage
        harness.controller.onPrimaryAction()
        runCurrent()
        harness.audioSource.emitStarted()
        runCurrent()
        harness.controller.onPrimaryAction()
        harness.audioSource.finishCapture()
        harness.repository.sealRecording(ByteArray(32_000) { 10 })
        harness.repository.completeTranscribe(
            TranscriptionResult.Failure(TranscriptionResult.FailureReason.NETWORK),
        )
        runCurrent()
        assertTrue(harness.recordedUsage.isEmpty())

        // Cancelled session should not record usage
        harness.repository.resetDeferred()
        harness.controller.onPrimaryAction()
        runCurrent()
        harness.audioSource.emitStarted()
        runCurrent()
        harness.controller.onCancelAction()
        runCurrent()
        assertTrue(harness.recordedUsage.isEmpty())
    }

    private fun voicedChunk(): ByteArray = ByteArray(1_600) { 10 }

    private fun TestScope.dictate(harness: Harness, text: String) {
        harness.repository.resetDeferred()
        harness.controller.onPrimaryAction()
        runCurrent()
        harness.audioSource.emitStarted()
        runCurrent()
        harness.controller.onPrimaryAction()
        harness.audioSource.finishCapture()
        harness.repository.completeTranscribe(TranscriptionResult.Success(text, TranscriptionResult.Route.LIVE))
        runCurrent()
    }

    private fun createHarness(
        testScope: TestScope,
        processingTimeoutMs: Long = 45_000L,
        hasMicPermission: () -> Boolean = { true },
        apiKeyProvider: suspend () -> String? = { "test-api-key-valid" },
        clearAllResult: Boolean = true,
    ): Harness {
        val dispatcher = StandardTestDispatcher(testScope.testScheduler)
        val repository = FakeRepository()
        val audioSource = FakeAudioSource()
        val settings = FakeSettingsRepository()
        val clock = AtomicLong(1_000L)
        val committed = mutableListOf<String>()
        val deleted = mutableListOf<Int>()
        val removedRanges = mutableListOf<Pair<Int, Int>>()
        val cursorMoves = mutableListOf<Int>()
        val haptics = mutableListOf<ImeHaptic>()
        val recordedUsage = mutableListOf<Pair<TranscriptionResult.Route, Long>>()
        var backspaceKeyCount = 0
        var clearAllCalls = 0
        var switchedBack = false
        var enterCount = 0

        val controller = VoiceImeController(
            repository = repository,
            audioSource = audioSource,
            settingsRepository = settings,
            apiKeyProvider = apiKeyProvider,
            hasMicPermission = hasMicPermission,
            commitText = { text ->
                committed += text
                true
            },
            removeCommittedRange = { start, end ->
                removedRanges += start to end
                true
            },
            deleteBackward = { count ->
                deleted += count
                true
            },
            sendEnterAction = { enterCount++ },
            switchToPreviousIme = { switchedBack = true },
            hapticFeedback = { haptics += it },
            scope = testScope,
            ioDispatcher = dispatcher,
            clock = ElapsedClock { clock.get() },
            processingTimeoutMs = processingTimeoutMs,
            switchBackDelayMs = 200L,
            sendBackspaceKey = {
                backspaceKeyCount++
                true
            },
            clearAllText = {
                clearAllCalls++
                clearAllResult
            },
            moveCursor = { direction ->
                cursorMoves += direction
                true
            },
            onUsageRecorded = { route, durationMs ->
                recordedUsage += route to durationMs
            },
        )

        return Harness(
            controller = controller,
            repository = repository,
            audioSource = audioSource,
            settings = settings,
            clock = clock,
            committedTexts = committed,
            deletedCounts = deleted,
            removedRanges = removedRanges,
            cursorMoves = cursorMoves,
            haptics = haptics,
            recordedUsage = recordedUsage,
            getBackspaceKeyCount = { backspaceKeyCount },
            getClearAllCalls = { clearAllCalls },
            isSwitchedBack = { switchedBack },
        )
    }

    private class Harness(
        val controller: VoiceImeController,
        val repository: FakeRepository,
        val audioSource: FakeAudioSource,
        val settings: FakeSettingsRepository,
        val clock: AtomicLong,
        val committedTexts: MutableList<String>,
        val deletedCounts: MutableList<Int>,
        val removedRanges: MutableList<Pair<Int, Int>>,
        val cursorMoves: MutableList<Int>,
        val haptics: MutableList<ImeHaptic>,
        val recordedUsage: MutableList<Pair<TranscriptionResult.Route, Long>>,
        private val getBackspaceKeyCount: () -> Int,
        private val getClearAllCalls: () -> Int,
        private val isSwitchedBack: () -> Boolean,
    ) {
        val backspaceKeyCount: Int get() = getBackspaceKeyCount()
        val clearAllCalls: Int get() = getClearAllCalls()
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
        var lastPreferBluetoothMic: Boolean? = null
        var cancelledImmediately = false
        private var onStartedCallback: () -> Unit = {}
        private var onCaptureEndedCallback: (CaptureEndReason) -> Unit = {}
        private var chunksFlow = MutableSharedFlow<AudioChunk>(extraBufferCapacity = 16)
        private var completionDeferred = CompletableDeferred<Unit>()

        override fun createSession(
            preferBluetoothMic: Boolean,
            onStarted: () -> Unit,
            onCaptureEnded: (CaptureEndReason) -> Unit,
        ): AudioCaptureHandle {
            sessionCount++
            lastPreferBluetoothMic = preferBluetoothMic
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
        var sealedCallback: (ByteArray) -> Unit = {}
            private set
        var lastRetriedPcm: ByteArray? = null
            private set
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
        ): TranscriptionResult {
            lastRetriedPcm = pcm
            return nextPcmResult
        }

        override suspend fun verifyApiKey(apiKey: String): ApiKeyVerificationResult =
            ApiKeyVerificationResult.VALID

        override fun resetLiveCooldown() = Unit

        override fun releasePrepared() = Unit
    }
}
