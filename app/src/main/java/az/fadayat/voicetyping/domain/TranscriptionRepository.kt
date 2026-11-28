package az.fadayat.voicetyping.domain

import kotlinx.coroutines.flow.Flow

interface TranscriptionRepository {
    suspend fun prepare(
        apiKey: String,
        config: TranscriptionConfig = TranscriptionConfig(),
    ): Boolean

    suspend fun transcribe(
        apiKey: String,
        pcmChunks: Flow<ByteArray>,
        config: TranscriptionConfig = TranscriptionConfig(),
        onLivePreview: (String) -> Unit = {},
        onRecordingSealed: (ByteArray) -> Unit = {},
        onLiveStatusChanged: (Boolean) -> Unit = {},
    ): TranscriptionResult

    suspend fun transcribePcm(
        apiKey: String,
        pcm: ByteArray,
        config: TranscriptionConfig = TranscriptionConfig(),
    ): TranscriptionResult

    suspend fun verifyApiKey(apiKey: String): ApiKeyVerificationResult

    fun resetLiveCooldown()

    fun releasePrepared()
}

enum class ApiKeyVerificationResult {
    VALID,
    INVALID_KEY,
    QUOTA_EXCEEDED,
    NETWORK_ERROR,
    SERVICE_UNAVAILABLE,
    UNKNOWN,
}

sealed interface TranscriptionResult {
    data class Success(
        val text: String,
        val route: Route,
    ) : TranscriptionResult

    data class Failure(val reason: FailureReason) : TranscriptionResult

    enum class Route {
        LIVE,
        BATCH_TRANSCRIBE,
        BATCH_FLASH,
    }

    enum class FailureReason {
        EMPTY_AUDIO,
        SILENCE,
        INVALID_API_KEY,
        QUOTA,
        NETWORK,
        SERVICE_UNAVAILABLE,
        UNKNOWN,
    }
}
