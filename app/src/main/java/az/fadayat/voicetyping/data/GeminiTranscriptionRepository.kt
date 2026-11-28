package az.fadayat.voicetyping.data

import android.os.SystemClock
import android.util.Log
import az.fadayat.voicetyping.BuildConfig
import az.fadayat.voicetyping.di.IoDispatcher
import az.fadayat.voicetyping.domain.ApiKeyVerificationResult
import az.fadayat.voicetyping.domain.ElapsedClock
import az.fadayat.voicetyping.domain.TranscriptionConfig
import az.fadayat.voicetyping.domain.TranscriptionMode
import az.fadayat.voicetyping.domain.TranscriptionRepository
import az.fadayat.voicetyping.domain.TranscriptionResult
import az.fadayat.voicetyping.util.PcmAudioValidator
import az.fadayat.voicetyping.util.WavEncoder
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject

@Singleton
class GeminiTranscriptionRepository @Inject constructor(
    private val client: OkHttpClient,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    private val clock: ElapsedClock = ElapsedClock(SystemClock::elapsedRealtime),
) : TranscriptionRepository {
    internal var liveConnectionFactory: () -> LiveTranscriptionConnection = {
        GeminiLiveConnection(client, clock)
    }
    internal var baseUrl: HttpUrl = DEFAULT_BASE_URL

    private val preconnectLock = Any()
    private var preparedLive: PreparedLive? = null
    private var liveWarmup: LiveWarmup? = null
    private var liveCooldownUntilMs: Long = 0L

    override suspend fun prepare(apiKey: String, config: TranscriptionConfig): Boolean =
        withContext(ioDispatcher) {
            val normalized = config.normalized()
            when (val action = prepareAction(apiKey, normalized)) {
                PrepareAction.Ready -> true
                PrepareAction.Cooldown -> false
                is PrepareAction.Await -> action.warmup.ready.await()
                is PrepareAction.Start -> startWarmup(action)
            }
        }

    override suspend fun transcribe(
        apiKey: String,
        pcmChunks: Flow<ByteArray>,
        config: TranscriptionConfig,
        onLivePreview: (String) -> Unit,
        onRecordingSealed: (ByteArray) -> Unit,
        onLiveStatusChanged: (Boolean) -> Unit,
    ): TranscriptionResult = withContext(ioDispatcher) {
        coroutineScope {
            transcribeInScope(
                apiKey = apiKey,
                pcmChunks = pcmChunks,
                config = config.normalized(),
                onLivePreview = onLivePreview,
                onRecordingSealed = onRecordingSealed,
                onLiveStatusChanged = onLiveStatusChanged,
            )
        }
    }

    override suspend fun transcribePcm(
        apiKey: String,
        pcm: ByteArray,
        config: TranscriptionConfig,
    ): TranscriptionResult = withContext(ioDispatcher) {
        val normalized = config.normalized()
        when (PcmAudioValidator.validate(pcm)) {
            PcmAudioValidator.Result.TOO_SHORT ->
                return@withContext TranscriptionResult.Failure(TranscriptionResult.FailureReason.EMPTY_AUDIO)
            PcmAudioValidator.Result.SILENCE ->
                return@withContext TranscriptionResult.Failure(TranscriptionResult.FailureReason.SILENCE)
            PcmAudioValidator.Result.VALID -> Unit
        }
        transcribeBatchChain(apiKey, pcm, normalized)
    }

    override suspend fun verifyApiKey(apiKey: String): ApiKeyVerificationResult =
        withContext(ioDispatcher) {
            val normalized = apiKey.trim()
            if (normalized.isEmpty()) return@withContext ApiKeyVerificationResult.INVALID_KEY

            val firstAttempt = verifyModelEndpoint(normalized, BATCH_PRIMARY_MODEL)
            val result = if (firstAttempt == VerifyAttempt.NOT_FOUND) {
                verifyModelEndpoint(normalized, FALLBACK_MODELS.first())
            } else {
                firstAttempt
            }

            when (result) {
                VerifyAttempt.VALID -> {
                    resetLiveCooldown()
                    ApiKeyVerificationResult.VALID
                }
                VerifyAttempt.INVALID_KEY -> ApiKeyVerificationResult.INVALID_KEY
                VerifyAttempt.QUOTA -> ApiKeyVerificationResult.QUOTA_EXCEEDED
                VerifyAttempt.NETWORK -> ApiKeyVerificationResult.NETWORK_ERROR
                VerifyAttempt.SERVICE_UNAVAILABLE, VerifyAttempt.NOT_FOUND ->
                    ApiKeyVerificationResult.SERVICE_UNAVAILABLE
                VerifyAttempt.UNKNOWN -> ApiKeyVerificationResult.UNKNOWN
            }
        }

    override fun resetLiveCooldown() {
        synchronized(preconnectLock) {
            liveCooldownUntilMs = 0L
        }
    }

    override fun releasePrepared() {
        val (prepared, warmup) = synchronized(preconnectLock) {
            val currentPrepared = preparedLive
            val currentWarmup = liveWarmup
            preparedLive = null
            liveWarmup = null
            currentPrepared to currentWarmup
        }
        prepared?.connection?.close()
        warmup?.ready?.complete(false)
        warmup?.connection?.abort()
    }

    private suspend fun transcribeInScope(
        apiKey: String,
        pcmChunks: Flow<ByteArray>,
        config: TranscriptionConfig,
        onLivePreview: (String) -> Unit,
        onRecordingSealed: (ByteArray) -> Unit,
        onLiveStatusChanged: (Boolean) -> Unit,
    ): TranscriptionResult = coroutineScope {
        val recording = ByteArrayOutputStream()
        val queuedAudio = Channel<ByteArray>(MAX_LIVE_QUEUE_CHUNKS)
        val liveQueueOverflowed = AtomicBoolean(false)

        val collectorJob = launch {
            try {
                pcmChunks.collect { chunk ->
                    if (recording.size() + chunk.size <= MAX_RECORDING_BYTES) {
                        recording.write(chunk)
                        if (!liveQueueOverflowed.get() && !queuedAudio.trySend(chunk).isSuccess) {
                            liveQueueOverflowed.set(true)
                            queuedAudio.close()
                        }
                    }
                }
            } finally {
                queuedAudio.close()
            }
        }

        val acquisition = acquirePrepared(apiKey, config)
        var live: LiveTranscriptionConnection? = when (acquisition) {
            is PreparedAcquisition.Ready -> acquisition.connection
            PreparedAcquisition.NoWarmup -> liveConnectionFactory()
            PreparedAcquisition.WarmupFailed, PreparedAcquisition.SkippedCooldown -> null
        }
        val usedPreparedConnection = acquisition is PreparedAcquisition.Ready
        var liveAuthFailure = false
        var liveAttemptedAndFailed = false

        try {
            var liveAvailable = if (live == null) {
                onLiveStatusChanged(false)
                false
            } else {
                try {
                    var activeLive = live
                    if (config.showLivePreview) {
                        activeLive.setPreviewListener(onLivePreview)
                    }
                    if (!usedPreparedConnection) {
                        activeLive.connect(apiKey, config)
                    }
                    var activityStarted = activeLive.isAlive && activeLive.startActivity()
                    if (!activityStarted && usedPreparedConnection) {
                        activeLive.abort()
                        activeLive = liveConnectionFactory()
                        live = activeLive
                        if (config.showLivePreview) {
                            activeLive.setPreviewListener(onLivePreview)
                        }
                        activeLive.connect(apiKey, config)
                        activityStarted = activeLive.startActivity()
                    }
                    check(activityStarted) { "Could not start Live activity" }
                    onLiveStatusChanged(true)
                    true
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    logLiveFailure("connect", live?.lastError ?: error)
                    if (isAuthError(error)) {
                        liveAuthFailure = true
                    } else {
                        liveAttemptedAndFailed = true
                    }
                    live?.abort()
                    onLiveStatusChanged(false)
                    false
                }
            }

            for (chunk in queuedAudio) {
                if (liveQueueOverflowed.get()) {
                    if (liveAvailable) {
                        onLiveStatusChanged(false)
                        liveAvailable = false
                        liveAttemptedAndFailed = true
                        logLiveFailure("queue_overflow", IllegalStateException("Live audio queue overflowed"))
                    }
                    live?.abort()
                } else if (liveAvailable && live?.sendAudio(chunk) != true) {
                    onLiveStatusChanged(false)
                    liveAvailable = false
                    liveAttemptedAndFailed = true
                    logLiveFailure(
                        "send_audio",
                        live?.lastError ?: IllegalStateException("Live audio send failed"),
                    )
                    live?.abort()
                }
            }
            collectorJob.join()

            val pcm = recording.toByteArray()
            when (PcmAudioValidator.validate(pcm)) {
                PcmAudioValidator.Result.TOO_SHORT -> {
                    live?.abort()
                    return@coroutineScope TranscriptionResult.Failure(TranscriptionResult.FailureReason.EMPTY_AUDIO)
                }
                PcmAudioValidator.Result.SILENCE -> {
                    live?.abort()
                    return@coroutineScope TranscriptionResult.Failure(TranscriptionResult.FailureReason.SILENCE)
                }
                PcmAudioValidator.Result.VALID -> Unit
            }

            onRecordingSealed(pcm)

            if (liveAuthFailure) {
                return@coroutineScope TranscriptionResult.Failure(TranscriptionResult.FailureReason.INVALID_API_KEY)
            }

            if (liveAvailable && !liveQueueOverflowed.get()) {
                val activeLive = checkNotNull(live)
                val liveText = try {
                    activeLive.finish().trim()
                } catch (cancelled: CancellationException) {
                    activeLive.abort()
                    throw cancelled
                } catch (error: Throwable) {
                    logLiveFailure("finish", activeLive.lastError ?: error)
                    if (isAuthError(error)) {
                        activeLive.abort()
                        return@coroutineScope TranscriptionResult.Failure(
                            TranscriptionResult.FailureReason.INVALID_API_KEY,
                        )
                    }
                    liveAttemptedAndFailed = true
                    activeLive.abort()
                    ""
                }
                if (liveText.isNotEmpty()) {
                    return@coroutineScope TranscriptionResult.Success(
                        liveText,
                        TranscriptionResult.Route.LIVE,
                    )
                }
                if (!liveAttemptedAndFailed) {
                    logLiveFailure("finish_empty", IllegalStateException("Live finish returned blank text"))
                }
                liveAttemptedAndFailed = true
            }

            if (liveAttemptedAndFailed) {
                onLiveStatusChanged(false)
                triggerLiveCooldown()
            }

            transcribeBatchChain(apiKey, pcm, config)
        } catch (cancelled: CancellationException) {
            live?.abort()
            throw cancelled
        } catch (error: Throwable) {
            live?.abort()
            TranscriptionResult.Failure(mapFailure(error))
        } finally {
            live?.close()
        }
    }

    private suspend fun transcribeBatchChain(
        apiKey: String,
        pcm: ByteArray,
        config: TranscriptionConfig,
    ): TranscriptionResult {
        val wav = WavEncoder.encode(pcm)
        val audioDurationMs = pcm.size.toLong() * 1_000L / (SAMPLE_RATE * BYTES_PER_SAMPLE)
        val timeoutMs = (BATCH_BASE_TIMEOUT_MS + audioDurationMs / 4L)
            .coerceIn(BATCH_BASE_TIMEOUT_MS, BATCH_MAX_TIMEOUT_MS)

        var lastFailure: TranscriptionResult.FailureReason = TranscriptionResult.FailureReason.SILENCE
        var hadNonEmptyFailure = false

        val primaryRequest = buildDedicatedBatchRequest(apiKey, wav, config)
        when (val primary = executeGenerateContent(primaryRequest, timeoutMs, TranscriptionResult.Route.BATCH_TRANSCRIBE)) {
            is BatchAttempt.Success -> return primary.result
            is BatchAttempt.ImmediateFailure -> return TranscriptionResult.Failure(primary.reason)
            is BatchAttempt.RetryableFailure -> {
                hadNonEmptyFailure = hadNonEmptyFailure || primary.reason != TranscriptionResult.FailureReason.SILENCE
                if (primary.reason != TranscriptionResult.FailureReason.SILENCE) {
                    lastFailure = primary.reason
                }
            }
        }

        for (model in FALLBACK_MODELS) {
            val request = buildFallbackModelRequest(apiKey, model, wav, config)
            when (val attempt = executeGenerateContent(request, timeoutMs, TranscriptionResult.Route.BATCH_FLASH)) {
                is BatchAttempt.Success -> return attempt.result
                is BatchAttempt.ImmediateFailure -> return TranscriptionResult.Failure(attempt.reason)
                is BatchAttempt.RetryableFailure -> {
                    hadNonEmptyFailure = hadNonEmptyFailure || attempt.reason != TranscriptionResult.FailureReason.SILENCE
                    if (attempt.reason != TranscriptionResult.FailureReason.SILENCE) {
                        lastFailure = attempt.reason
                    }
                }
            }
        }

        return TranscriptionResult.Failure(
            if (hadNonEmptyFailure) lastFailure else TranscriptionResult.FailureReason.SILENCE,
        )
    }

    private suspend fun executeGenerateContent(
        request: Request,
        timeoutMs: Long,
        route: TranscriptionResult.Route,
    ): BatchAttempt {
        val call = client.newCall(request).apply {
            timeout().timeout(timeoutMs, TimeUnit.MILLISECONDS)
        }
        return try {
            call.awaitResponse().use { response ->
                if (!response.isSuccessful) {
                    val code = response.code
                    return if (code == 401 || code == 403) {
                        BatchAttempt.ImmediateFailure(TranscriptionResult.FailureReason.INVALID_API_KEY)
                    } else {
                        BatchAttempt.RetryableFailure(mapHttpCode(code))
                    }
                }
                val rawBody = response.body?.string().orEmpty()
                val text = runCatching { TranscriptExtractor.fromGenerateContent(rawBody) }.getOrDefault("")
                if (text.isBlank()) {
                    BatchAttempt.RetryableFailure(TranscriptionResult.FailureReason.SILENCE)
                } else {
                    BatchAttempt.Success(TranscriptionResult.Success(text, route))
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (timeout: SocketTimeoutException) {
            BatchAttempt.RetryableFailure(TranscriptionResult.FailureReason.SERVICE_UNAVAILABLE)
        } catch (_: IOException) {
            BatchAttempt.ImmediateFailure(TranscriptionResult.FailureReason.NETWORK)
        }
    }

    internal fun buildDedicatedBatchRequest(
        apiKey: String,
        wav: ByteArray,
        config: TranscriptionConfig,
    ): Request {
        val normalized = config.normalized()
        val languageCodes = JSONArray().apply {
            normalized.effectiveLanguageCodes().forEach(::put)
        }
        val audioTranscriptionConfig = JSONObject()
            .put("language_codes", languageCodes)
            .put("mode", normalized.mode.liveApiValue)
        if (normalized.customVocabulary.isNotEmpty() && normalized.mode == TranscriptionMode.VERBATIM) {
            audioTranscriptionConfig.put("custom_vocabulary", JSONArray(normalized.customVocabulary))
        }

        val inlineData = JSONObject()
            .put("mimeType", WAV_MIME_TYPE)
            .put("data", Base64.getEncoder().encodeToString(wav))

        val body = JSONObject()
            .put(
                "contents",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", JSONArray().put(JSONObject().put("inlineData", inlineData))),
                ),
            )
            .put(
                "generationConfig",
                JSONObject().put("audioTranscriptionConfig", audioTranscriptionConfig),
            )

        return Request.Builder()
            .url(generateContentUrl(BATCH_PRIMARY_MODEL))
            .header(API_KEY_HEADER, apiKey)
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
    }

    internal fun buildFallbackModelRequest(
        apiKey: String,
        model: String,
        wav: ByteArray,
        config: TranscriptionConfig,
    ): Request {
        val normalized = config.normalized()
        val prompt = buildFallbackPrompt(normalized)
        val inlineData = JSONObject()
            .put("mimeType", WAV_MIME_TYPE)
            .put("data", Base64.getEncoder().encodeToString(wav))

        val parts = JSONArray()
            .put(JSONObject().put("text", prompt))
            .put(JSONObject().put("inlineData", inlineData))

        val generationConfig = JSONObject().put("temperature", 0.0)
        if (model == FLASH_2_5_MODEL) {
            generationConfig.put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
        }

        val body = JSONObject()
            .put(
                "contents",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", parts),
                ),
            )
            .put("generationConfig", generationConfig)

        return Request.Builder()
            .url(generateContentUrl(model))
            .header(API_KEY_HEADER, apiKey)
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
    }

    private fun buildFallbackPrompt(config: TranscriptionConfig): String = buildString {
        if (config.mode == TranscriptionMode.SMART) {
            append(
                "Accurately transcribe the spoken audio, removing filler words and self-corrections " +
                    "with clean punctuation and formatting. ",
            )
        } else {
            append("Accurately transcribe the spoken audio verbatim. ")
        }
        append(
            "Return ONLY the transcribed speech. Do not add commentary, conversational replies, " +
                "explanations, or surrounding quotation marks. Preserve code-switching and English " +
                "technical terms exactly as spoken. If no speech is heard, return nothing.",
        )
        val languageHints = config.effectiveLanguageCodes()
        if (languageHints.isNotEmpty()) {
            append(" Expected language hints (BCP-47): ${languageHints.joinToString(", ")}.")
        }
        if (config.customVocabulary.isNotEmpty()) {
            append(" Preferred spelling for domain terms: ${config.customVocabulary.joinToString(", ")}.")
        }
    }

    private fun generateContentUrl(model: String): HttpUrl =
        baseUrl.newBuilder()
            .addPathSegments("v1beta/models/$model:generateContent")
            .build()

    private suspend fun verifyModelEndpoint(apiKey: String, model: String): VerifyAttempt {
        val url = baseUrl.newBuilder()
            .addPathSegments("v1beta/models/$model")
            .build()
        val request = Request.Builder()
            .url(url)
            .header(API_KEY_HEADER, apiKey)
            .get()
            .build()
        val call = client.newCall(request).apply {
            timeout().timeout(VERIFY_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        }
        return try {
            call.awaitResponse().use { response ->
                when (response.code) {
                    in 200..299 -> VerifyAttempt.VALID
                    401, 403 -> VerifyAttempt.INVALID_KEY
                    404 -> VerifyAttempt.NOT_FOUND
                    429 -> VerifyAttempt.QUOTA
                    500, 502, 503, 504 -> VerifyAttempt.SERVICE_UNAVAILABLE
                    else -> VerifyAttempt.UNKNOWN
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SocketTimeoutException) {
            VerifyAttempt.SERVICE_UNAVAILABLE
        } catch (_: IOException) {
            VerifyAttempt.NETWORK
        }
    }

    private fun prepareAction(apiKey: String, config: TranscriptionConfig): PrepareAction =
        synchronized(preconnectLock) {
            val now = clock.elapsedRealtimeMs()
            if (now < liveCooldownUntilMs) {
                val stalePrepared = preparedLive
                val staleWarmup = liveWarmup
                preparedLive = null
                liveWarmup = null
                stalePrepared?.connection?.abort()
                staleWarmup?.ready?.complete(false)
                staleWarmup?.connection?.abort()
                return@synchronized PrepareAction.Cooldown
            }

            val prepared = preparedLive
            if (prepared != null && prepared.matches(apiKey, config) && prepared.isFresh(now)) {
                return@synchronized PrepareAction.Ready
            }

            val warming = liveWarmup
            if (warming != null && warming.matches(apiKey, config)) {
                return@synchronized PrepareAction.Await(warming)
            }

            preparedLive = null
            liveWarmup = null
            val next = LiveWarmup(
                apiKey = apiKey,
                config = config,
                connection = liveConnectionFactory(),
            )
            liveWarmup = next
            PrepareAction.Start(next, prepared, warming)
        }

    private suspend fun startWarmup(action: PrepareAction.Start): Boolean {
        action.stalePrepared?.connection?.abort()
        action.staleWarmup?.ready?.complete(false)
        action.staleWarmup?.connection?.abort()

        var connected = false
        var accepted = false
        try {
            action.warmup.connection.connect(
                apiKey = action.warmup.apiKey,
                config = action.warmup.config,
                onClosedOrFailed = { evictPreparedConnection(action.warmup.connection) },
            )
            connected = action.warmup.connection.isAlive
            if (!connected) {
                action.warmup.connection.lastError?.let { logLiveFailure("warmup", it) }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            connected = false
            logLiveFailure("warmup", action.warmup.connection.lastError ?: error)
        } finally {
            accepted = synchronized(preconnectLock) {
                if (liveWarmup === action.warmup) {
                    liveWarmup = null
                    val usable = connected && action.warmup.connection.isAlive
                    if (usable) {
                        preparedLive = PreparedLive(
                            apiKey = action.warmup.apiKey,
                            config = action.warmup.config,
                            connection = action.warmup.connection,
                            createdAtElapsedMs = action.warmup.connection.createdAtElapsedMs,
                        )
                    }
                    usable
                } else {
                    false
                }
            }
            if (!accepted) action.warmup.connection.abort()
            action.warmup.ready.complete(accepted)
        }
        return accepted
    }

    private suspend fun acquirePrepared(
        apiKey: String,
        config: TranscriptionConfig,
    ): PreparedAcquisition {
        while (true) {
            when (val action = acquireAction(apiKey, config)) {
                is AcquireAction.Take -> return PreparedAcquisition.Ready(action.connection)
                is AcquireAction.Await -> {
                    if (!action.warmup.ready.await()) return PreparedAcquisition.WarmupFailed
                }
                AcquireAction.Cooldown -> return PreparedAcquisition.SkippedCooldown
                is AcquireAction.Miss -> {
                    action.stalePrepared?.connection?.abort()
                    action.staleWarmup?.ready?.complete(false)
                    action.staleWarmup?.connection?.abort()
                    return PreparedAcquisition.NoWarmup
                }
            }
        }
    }

    private fun acquireAction(apiKey: String, config: TranscriptionConfig): AcquireAction =
        synchronized(preconnectLock) {
            val now = clock.elapsedRealtimeMs()
            if (now < liveCooldownUntilMs) {
                val stalePrepared = preparedLive
                val staleWarmup = liveWarmup
                preparedLive = null
                liveWarmup = null
                stalePrepared?.connection?.abort()
                staleWarmup?.ready?.complete(false)
                staleWarmup?.connection?.abort()
                return@synchronized AcquireAction.Cooldown
            }

            preparedLive?.let { prepared ->
                if (prepared.matches(apiKey, config) && prepared.isFresh(now)) {
                    preparedLive = null
                    return@synchronized AcquireAction.Take(prepared.connection)
                }
            }

            liveWarmup?.let { warmup ->
                if (warmup.matches(apiKey, config)) {
                    return@synchronized AcquireAction.Await(warmup)
                }
            }

            val stalePrepared = preparedLive
            val staleWarmup = liveWarmup
            preparedLive = null
            liveWarmup = null
            AcquireAction.Miss(stalePrepared, staleWarmup)
        }

    private fun evictPreparedConnection(connection: LiveTranscriptionConnection) {
        synchronized(preconnectLock) {
            if (preparedLive?.connection === connection) {
                preparedLive = null
            }
            if (liveWarmup?.connection === connection) {
                liveWarmup?.ready?.complete(false)
                liveWarmup = null
            }
        }
    }

    private fun triggerLiveCooldown() {
        synchronized(preconnectLock) {
            liveCooldownUntilMs = clock.elapsedRealtimeMs() + LIVE_COOLDOWN_MS
        }
    }

    private fun logLiveFailure(stage: String, error: Throwable) {
        if (!BuildConfig.DEBUG) return
        val code = (error as? LiveApiException)?.code
        val reason = error.message
            ?.lineSequence()
            ?.firstOrNull()
            ?.trim()
            ?.replace(KEY_PATTERN, "[REDACTED]")
            ?.take(MAX_LOG_REASON_CHARS)
            .orEmpty()
        val detail = buildString {
            append("stage=").append(stage)
            append(" type=").append(error::class.java.simpleName)
            if (code != null) append(" code=").append(code)
            if (reason.isNotEmpty()) append(" reason=").append(reason)
        }
        Log.w(LIVE_LOG_TAG, detail)
    }

    private fun isAuthError(error: Throwable): Boolean =
        error is LiveApiException && error.code in setOf(401, 403)

    private fun mapFailure(error: Throwable): TranscriptionResult.FailureReason = when (error) {
        is LiveApiException -> mapHttpCode(error.code ?: 500)
        is SocketTimeoutException -> TranscriptionResult.FailureReason.SERVICE_UNAVAILABLE
        is IOException -> TranscriptionResult.FailureReason.NETWORK
        else -> TranscriptionResult.FailureReason.UNKNOWN
    }

    private fun mapHttpCode(code: Int): TranscriptionResult.FailureReason = when (code) {
        401, 403 -> TranscriptionResult.FailureReason.INVALID_API_KEY
        429 -> TranscriptionResult.FailureReason.QUOTA
        500, 502, 503, 504 -> TranscriptionResult.FailureReason.SERVICE_UNAVAILABLE
        else -> TranscriptionResult.FailureReason.UNKNOWN
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun Call.awaitResponse(): Response = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel() }
        enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) {
                        continuation.resumeWithException(e)
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    if (continuation.isActive) {
                        continuation.resume(response) { _, valueToClose, _ ->
                            valueToClose.close()
                        }
                    } else {
                        response.close()
                    }
                }
            },
        )
    }

    companion object {
        private const val LIVE_LOG_TAG = "VoiceTypingLive"
        private const val MAX_LOG_REASON_CHARS = 160
        private val KEY_PATTERN = Regex("AIza[0-9A-Za-z_-]{10,}")
        private const val SAMPLE_RATE = 16_000L
        private const val BYTES_PER_SAMPLE = 2L
        private const val MAX_RECORDING_BYTES = 16_000 * 2 * 60 * 7
        private const val MAX_LIVE_QUEUE_CHUNKS = 200
        private const val MAX_PREPARED_AGE_MS = 20_000L
        private const val LIVE_COOLDOWN_MS = 60_000L
        private const val BATCH_BASE_TIMEOUT_MS = 20_000L
        private const val BATCH_MAX_TIMEOUT_MS = 60_000L
        private const val VERIFY_TIMEOUT_SECONDS = 10L
        private const val API_KEY_HEADER = "x-goog-api-key"
        private const val WAV_MIME_TYPE = "audio/wav"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val BATCH_PRIMARY_MODEL = "gemini-3.5-transcribe"
        private const val FLASH_2_5_MODEL = "gemini-2.5-flash"
        private val FALLBACK_MODELS = listOf(FLASH_2_5_MODEL, "gemini-flash-latest")
        private val DEFAULT_BASE_URL = HttpUrl.Builder()
            .scheme("https")
            .host("generativelanguage.googleapis.com")
            .build()
    }

    private data class PreparedLive(
        val apiKey: String,
        val config: TranscriptionConfig,
        val connection: LiveTranscriptionConnection,
        val createdAtElapsedMs: Long,
    ) {
        fun matches(candidateKey: String, candidateConfig: TranscriptionConfig): Boolean =
            apiKey == candidateKey && config == candidateConfig

        fun isFresh(nowElapsedMs: Long): Boolean =
            connection.isAlive && (nowElapsedMs - createdAtElapsedMs) in 0L until MAX_PREPARED_AGE_MS
    }

    private data class LiveWarmup(
        val apiKey: String,
        val config: TranscriptionConfig,
        val connection: LiveTranscriptionConnection,
        val ready: CompletableDeferred<Boolean> = CompletableDeferred(),
    ) {
        fun matches(candidateKey: String, candidateConfig: TranscriptionConfig): Boolean =
            apiKey == candidateKey && config == candidateConfig
    }

    private sealed interface PrepareAction {
        data object Ready : PrepareAction
        data object Cooldown : PrepareAction
        data class Await(val warmup: LiveWarmup) : PrepareAction
        data class Start(
            val warmup: LiveWarmup,
            val stalePrepared: PreparedLive?,
            val staleWarmup: LiveWarmup?,
        ) : PrepareAction
    }

    private sealed interface AcquireAction {
        data class Take(val connection: LiveTranscriptionConnection) : AcquireAction
        data class Await(val warmup: LiveWarmup) : AcquireAction
        data object Cooldown : AcquireAction
        data class Miss(
            val stalePrepared: PreparedLive?,
            val staleWarmup: LiveWarmup?,
        ) : AcquireAction
    }

    private sealed interface PreparedAcquisition {
        data class Ready(val connection: LiveTranscriptionConnection) : PreparedAcquisition
        data object NoWarmup : PreparedAcquisition
        data object WarmupFailed : PreparedAcquisition
        data object SkippedCooldown : PreparedAcquisition
    }

    private sealed interface BatchAttempt {
        data class Success(val result: TranscriptionResult.Success) : BatchAttempt
        data class RetryableFailure(val reason: TranscriptionResult.FailureReason) : BatchAttempt
        data class ImmediateFailure(val reason: TranscriptionResult.FailureReason) : BatchAttempt
    }

    private enum class VerifyAttempt {
        VALID,
        INVALID_KEY,
        NOT_FOUND,
        QUOTA,
        NETWORK,
        SERVICE_UNAVAILABLE,
        UNKNOWN,
    }
}
