package az.fadayat.voicetyping.ui

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import az.fadayat.voicetyping.R
import az.fadayat.voicetyping.data.SecureApiKeyStore
import az.fadayat.voicetyping.di.IoDispatcher
import az.fadayat.voicetyping.domain.ApiKeyVerificationResult
import az.fadayat.voicetyping.domain.MonthlyUsageStats
import az.fadayat.voicetyping.domain.TranscriptionConfig
import az.fadayat.voicetyping.domain.TranscriptionRepository
import az.fadayat.voicetyping.domain.TranscriptionSettingsRepository
import az.fadayat.voicetyping.domain.UsageStatsRepository
import az.fadayat.voicetyping.service.VoiceInputMethodService
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@HiltViewModel
class MainViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val apiKeyStore: SecureApiKeyStore,
    private val settingsRepository: TranscriptionSettingsRepository,
    private val transcriptionRepository: TranscriptionRepository,
    private val usageStatsRepository: UsageStatsRepository,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) : ViewModel() {
    private val mutableUiState = MutableStateFlow(MainUiState())
    val uiState: StateFlow<MainUiState> = mutableUiState.asStateFlow()

    private val mutableEvents = MutableSharedFlow<MainUiEvent>(extraBufferCapacity = 1)
    val events: SharedFlow<MainUiEvent> = mutableEvents.asSharedFlow()

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            val snapshot = withContext(ioDispatcher) { readStateSnapshot() }
            mutableUiState.update { current ->
                current.copy(
                    hasApiKey = snapshot.hasApiKey,
                    hasMicrophonePermission = snapshot.hasMicrophonePermission,
                    isImeEnabled = snapshot.isImeEnabled,
                    isImeSelected = snapshot.isImeSelected,
                    transcriptionConfig = snapshot.transcriptionConfig,
                    monthlyUsage = snapshot.monthlyUsage,
                    apiKeyVerificationState = if (snapshot.hasApiKey) {
                        current.apiKeyVerificationState
                    } else {
                        ApiKeyVerificationState.IDLE
                    },
                )
            }
        }
    }

    fun saveApiKey(value: String) {
        viewModelScope.launch {
            val saved = withContext(ioDispatcher) {
                runCatching { apiKeyStore.save(value) }.isSuccess
            }
            if (saved) {
                transcriptionRepository.releasePrepared()
                transcriptionRepository.resetLiveCooldown()
                mutableUiState.update { it.copy(apiKeyVerificationState = ApiKeyVerificationState.IDLE) }
            }
            refresh()
            mutableEvents.tryEmit(
                MainUiEvent.Message(
                    if (saved) {
                        context.getString(R.string.message_api_key_saved)
                    } else {
                        context.getString(R.string.message_api_key_invalid)
                    },
                ),
            )
        }
    }

    fun clearApiKey() {
        viewModelScope.launch {
            withContext(ioDispatcher) { apiKeyStore.clear() }
            transcriptionRepository.releasePrepared()
            transcriptionRepository.resetLiveCooldown()
            mutableUiState.update { it.copy(apiKeyVerificationState = ApiKeyVerificationState.IDLE) }
            refresh()
            mutableEvents.tryEmit(
                MainUiEvent.Message(context.getString(R.string.message_api_key_deleted)),
            )
        }
    }

    fun verifyApiKey() {
        if (mutableUiState.value.apiKeyVerificationState == ApiKeyVerificationState.VERIFYING) return
        viewModelScope.launch {
            mutableUiState.update { it.copy(apiKeyVerificationState = ApiKeyVerificationState.VERIFYING) }
            val key = withContext(ioDispatcher) { apiKeyStore.read() }
            if (key.isNullOrBlank()) {
                mutableUiState.update {
                    it.copy(apiKeyVerificationState = ApiKeyVerificationState.INVALID_KEY)
                }
                return@launch
            }
            val result = transcriptionRepository.verifyApiKey(key)
            val mapped = when (result) {
                ApiKeyVerificationResult.VALID -> ApiKeyVerificationState.VALID
                ApiKeyVerificationResult.INVALID_KEY -> ApiKeyVerificationState.INVALID_KEY
                ApiKeyVerificationResult.QUOTA_EXCEEDED -> ApiKeyVerificationState.QUOTA_EXCEEDED
                ApiKeyVerificationResult.NETWORK_ERROR -> ApiKeyVerificationState.NETWORK_ERROR
                ApiKeyVerificationResult.SERVICE_UNAVAILABLE ->
                    ApiKeyVerificationState.SERVICE_UNAVAILABLE
                ApiKeyVerificationResult.UNKNOWN -> ApiKeyVerificationState.UNKNOWN_ERROR
            }
            mutableUiState.update { it.copy(apiKeyVerificationState = mapped) }
        }
    }

    fun saveTranscriptionSettings(config: TranscriptionConfig, showConfirmation: Boolean = true) {
        val normalized = config.normalized()
        viewModelScope.launch {
            withContext(ioDispatcher) { settingsRepository.save(normalized) }
            transcriptionRepository.releasePrepared()
            transcriptionRepository.resetLiveCooldown()
            mutableUiState.update { it.copy(transcriptionConfig = normalized) }
            if (showConfirmation) {
                mutableEvents.tryEmit(
                    MainUiEvent.Message(
                        context.getString(R.string.transcription_settings_saved),
                    ),
                )
            }
        }
    }

    fun resetUsageStats() {
        viewModelScope.launch {
            withContext(ioDispatcher) { usageStatsRepository.resetCurrentMonth() }
            refresh()
        }
    }

    fun showMessage(message: String) {
        mutableEvents.tryEmit(MainUiEvent.Message(message))
    }

    private fun readStateSnapshot(): RefreshSnapshot {
        val expected = ComponentName(context, VoiceInputMethodService::class.java)
        val inputMethodManager = context.getSystemService(InputMethodManager::class.java)
        val selected = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.DEFAULT_INPUT_METHOD,
        )?.let(ComponentName::unflattenFromString)

        return RefreshSnapshot(
            hasApiKey = apiKeyStore.hasKey(),
            hasMicrophonePermission = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO,
            ) == PackageManager.PERMISSION_GRANTED,
            isImeEnabled = inputMethodManager?.enabledInputMethodList?.any { info ->
                ComponentName(info.packageName, info.serviceName) == expected
            } == true,
            isImeSelected = selected == expected,
            transcriptionConfig = settingsRepository.get(),
            monthlyUsage = usageStatsRepository.getCurrentMonth(),
        )
    }

    private data class RefreshSnapshot(
        val hasApiKey: Boolean,
        val hasMicrophonePermission: Boolean,
        val isImeEnabled: Boolean,
        val isImeSelected: Boolean,
        val transcriptionConfig: TranscriptionConfig,
        val monthlyUsage: MonthlyUsageStats,
    )
}
