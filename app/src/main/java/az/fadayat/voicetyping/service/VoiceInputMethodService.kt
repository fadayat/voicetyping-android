package az.fadayat.voicetyping.service

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import az.fadayat.voicetyping.BuildConfig
import az.fadayat.voicetyping.MainActivity
import az.fadayat.voicetyping.R
import az.fadayat.voicetyping.data.PcmAudioSource
import az.fadayat.voicetyping.data.SecureApiKeyStore
import az.fadayat.voicetyping.di.IoDispatcher
import az.fadayat.voicetyping.di.MainDispatcher
import az.fadayat.voicetyping.domain.TranscriptionRepository
import az.fadayat.voicetyping.domain.TranscriptionResult
import az.fadayat.voicetyping.domain.TranscriptionConfig
import az.fadayat.voicetyping.domain.TranscriptionLanguage
import az.fadayat.voicetyping.domain.TranscriptionSettingsRepository
import az.fadayat.voicetyping.util.EditorSecurity
import dagger.hilt.android.AndroidEntryPoint
import java.io.IOException
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

@AndroidEntryPoint
class VoiceInputMethodService : android.inputmethodservice.InputMethodService() {
    @Inject lateinit var repository: TranscriptionRepository
    @Inject lateinit var apiKeyStore: SecureApiKeyStore
    @Inject lateinit var audioSource: PcmAudioSource
    @Inject lateinit var settingsRepository: TranscriptionSettingsRepository
    @Inject @MainDispatcher lateinit var mainDispatcher: CoroutineDispatcher
    @Inject @IoDispatcher lateinit var ioDispatcher: CoroutineDispatcher

    private lateinit var serviceScope: CoroutineScope
    private var sessionJob: Job? = null
    private var preconnectJob: Job? = null
    private var imeView: VoiceImeView? = null
    private var state = VoiceImeState.IDLE
    private var passwordField = false
    private var editorGeneration = 0L
    private var sessionGeneration = 0L
    private var recordTappedAtMillis = 0L
    private var microphoneStartedAtMillis = 0L
    private var stopRequestedAtMillis = 0L
    private var transcriptionConfig = TranscriptionConfig()

    override fun onCreate() {
        super.onCreate()
        serviceScope = CoroutineScope(SupervisorJob() + mainDispatcher)
    }

    override fun onCreateInputView(): View = VoiceImeView(
        context = this,
        onRecord = ::onRecordPressed,
        onSwitchBack = ::switchBack,
        onSettings = ::openSettings,
    ).also { imeView = it }

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        editorGeneration++
        cancelSession()
        cancelPreconnect()
        passwordField = attribute?.let { EditorSecurity.isPasswordInput(it.inputType) } == true
        refreshTranscriptionConfig()
        resetView()
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        passwordField = info?.let { EditorSecurity.isPasswordInput(it.inputType) } == true
        refreshTranscriptionConfig()
        resetView()
        if (!passwordField) prepareLiveConnection()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        editorGeneration++
        cancelSession()
        cancelPreconnect()
        super.onFinishInputView(finishingInput)
    }

    override fun onEvaluateFullscreenMode(): Boolean = false

    override fun onDestroy() {
        cancelSession()
        cancelPreconnect()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun onRecordPressed() {
        when (state) {
            VoiceImeState.CONNECTING -> {
                cancelSession()
                cancelPreconnect()
            }
            VoiceImeState.RECORDING -> stopRecording()
            VoiceImeState.PROCESSING, VoiceImeState.PASSWORD_BLOCKED -> Unit
            VoiceImeState.IDLE, VoiceImeState.SUCCESS, VoiceImeState.ERROR -> startRecording()
        }
    }

    private fun startRecording() {
        if (passwordField) {
            render(VoiceImeState.PASSWORD_BLOCKED)
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            render(VoiceImeState.ERROR, getString(R.string.error_microphone_permission_settings))
            return
        }
        sessionJob?.cancel()
        val session = ++sessionGeneration
        recordTappedAtMillis = SystemClock.elapsedRealtime()
        microphoneStartedAtMillis = 0L
        stopRequestedAtMillis = 0L
        render(VoiceImeState.CONNECTING)
        val generation = editorGeneration
        val config = transcriptionConfig
        sessionJob = serviceScope.launch {
            try {
                val apiKey = withContext(ioDispatcher) { apiKeyStore.read() }
                if (apiKey == null) {
                    render(VoiceImeState.ERROR, getString(R.string.error_api_key_missing))
                    return@launch
                }
                val result = repository.transcribe(
                    apiKey = apiKey,
                    pcmChunks = audioSource.stream(
                        onStarted = {
                            serviceScope.launch {
                                if (generation == editorGeneration && session == sessionGeneration) {
                                    microphoneStartedAtMillis = SystemClock.elapsedRealtime()
                                    render(VoiceImeState.RECORDING)
                                }
                            }
                        },
                    ),
                    config = config,
                )
                handleResult(result, generation, session)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: SecurityException) {
                if (session == sessionGeneration) {
                    render(VoiceImeState.ERROR, getString(R.string.error_microphone_permission))
                }
            } catch (_: IOException) {
                if (session == sessionGeneration) {
                    render(VoiceImeState.ERROR, getString(R.string.error_network))
                }
            } catch (_: Throwable) {
                if (session == sessionGeneration) {
                    render(VoiceImeState.ERROR, getString(R.string.error_recording_start))
                }
            }
        }
    }

    private fun stopRecording() {
        if (state != VoiceImeState.RECORDING) return
        stopRequestedAtMillis = SystemClock.elapsedRealtime()
        render(VoiceImeState.PROCESSING)
        audioSource.stop()
        serviceScope.launch {
            val finished = withTimeoutOrNull(PROCESSING_TIMEOUT_MILLIS) {
                sessionJob?.join()
                true
            } ?: false
            if (!finished && state == VoiceImeState.PROCESSING) {
                sessionJob?.cancel()
                render(VoiceImeState.ERROR, getString(R.string.error_service_delay))
            }
        }
    }

    private suspend fun handleResult(
        result: TranscriptionResult,
        generation: Long,
        session: Long,
    ) {
        if (generation != editorGeneration || session != sessionGeneration) return
        val resultReceivedAtMillis = SystemClock.elapsedRealtime()
        when (result) {
            is TranscriptionResult.Success -> {
                if (passwordField) {
                    render(VoiceImeState.PASSWORD_BLOCKED)
                    return
                }
                val committed = currentInputConnection?.commitText(result.text, 1) == true
                if (!committed) {
                    logLatency("commit_failed", result.route, resultReceivedAtMillis)
                    render(VoiceImeState.ERROR, getString(R.string.error_commit))
                    return
                }
                logLatency("success", result.route, resultReceivedAtMillis)
                render(VoiceImeState.SUCCESS)
                delay(SWITCH_BACK_DELAY_MILLIS)
                switchBack()
            }
            is TranscriptionResult.Failure -> {
                logLatency("failure_${result.reason.name.lowercase()}", null, resultReceivedAtMillis)
                render(
                    VoiceImeState.ERROR,
                    when (result.reason) {
                        TranscriptionResult.FailureReason.EMPTY_AUDIO,
                        TranscriptionResult.FailureReason.SILENCE,
                        -> getString(R.string.error_silence)
                        TranscriptionResult.FailureReason.INVALID_API_KEY ->
                            getString(R.string.error_api_key_invalid_short)
                        TranscriptionResult.FailureReason.QUOTA -> getString(R.string.error_quota)
                        TranscriptionResult.FailureReason.NETWORK -> getString(R.string.error_network)
                        TranscriptionResult.FailureReason.SERVICE_UNAVAILABLE ->
                            getString(R.string.error_service_unavailable)
                        TranscriptionResult.FailureReason.UNKNOWN ->
                            getString(R.string.error_transcription)
                    },
                )
            }
        }
    }

    private fun prepareLiveConnection() {
        if (passwordField ||
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        preconnectJob?.cancel()
        preconnectJob = serviceScope.launch {
            val apiKey = withContext(ioDispatcher) { apiKeyStore.read() } ?: return@launch
            val startedAtMillis = SystemClock.elapsedRealtime()
            val prepared = repository.prepare(apiKey, transcriptionConfig)
            if (BuildConfig.DEBUG) {
                Log.d(
                    LATENCY_TAG,
                    "stage=preconnect duration_ms=${SystemClock.elapsedRealtime() - startedAtMillis} " +
                        "success=$prepared",
                )
            }
        }
    }

    private fun cancelPreconnect() {
        preconnectJob?.cancel()
        preconnectJob = null
        repository.releasePrepared()
    }

    private fun logLatency(
        outcome: String,
        route: TranscriptionResult.Route?,
        resultReceivedAtMillis: Long,
    ) {
        if (!BuildConfig.DEBUG) return
        Log.d(
            LATENCY_TAG,
            "outcome=$outcome route=${route?.name?.lowercase() ?: "none"} " +
                "tap_to_mic_ms=${duration(recordTappedAtMillis, microphoneStartedAtMillis)} " +
                "stop_to_result_ms=${duration(stopRequestedAtMillis, resultReceivedAtMillis)} " +
                "result_to_commit_ms=${SystemClock.elapsedRealtime() - resultReceivedAtMillis} " +
                "tap_to_result_ms=${duration(recordTappedAtMillis, resultReceivedAtMillis)}",
        )
    }

    private fun duration(startMillis: Long, endMillis: Long): Long =
        if (startMillis > 0L && endMillis >= startMillis) endMillis - startMillis else -1L

    private fun cancelSession() {
        sessionGeneration++
        audioSource.stop()
        sessionJob?.cancel()
        sessionJob = null
        if (::serviceScope.isInitialized) resetView()
    }

    private fun resetView() {
        render(if (passwordField) VoiceImeState.PASSWORD_BLOCKED else VoiceImeState.IDLE)
    }

    private fun refreshTranscriptionConfig() {
        transcriptionConfig = settingsRepository.get()
        imeView?.setLanguageLabel(getString(transcriptionConfig.language.labelResource))
    }

    private fun render(newState: VoiceImeState, message: String? = null) {
        state = newState
        imeView?.render(newState, message)
    }

    @Suppress("DEPRECATION")
    private fun switchBack() {
        val switched = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            switchToPreviousInputMethod()
        } else {
            val token = window.window?.attributes?.token
            getSystemService(InputMethodManager::class.java).switchToLastInputMethod(token)
        }
        if (!switched) {
            getSystemService(InputMethodManager::class.java).showInputMethodPicker()
        }
    }

    private fun openSettings() {
        startActivity(
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    companion object {
        private const val PROCESSING_TIMEOUT_MILLIS = 30_000L
        private const val SWITCH_BACK_DELAY_MILLIS = 100L
        private const val LATENCY_TAG = "VoiceTypingLatency"
    }
}

private val TranscriptionLanguage.labelResource: Int
    get() = when (this) {
        TranscriptionLanguage.AUTO -> R.string.language_auto
        TranscriptionLanguage.AZERBAIJANI -> R.string.language_azerbaijani
        TranscriptionLanguage.ENGLISH -> R.string.language_english
        TranscriptionLanguage.TURKISH -> R.string.language_turkish
        TranscriptionLanguage.RUSSIAN -> R.string.language_russian
        TranscriptionLanguage.ARABIC -> R.string.language_arabic
    }
