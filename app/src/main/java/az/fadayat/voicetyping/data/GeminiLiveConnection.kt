package az.fadayat.voicetyping.data

import android.os.SystemClock
import az.fadayat.voicetyping.domain.ElapsedClock
import az.fadayat.voicetyping.domain.TranscriptionConfig
import az.fadayat.voicetyping.domain.TranscriptionMode
import az.fadayat.voicetyping.util.PcmAudioValidator
import java.io.Closeable
import java.net.SocketTimeoutException
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject

internal class LiveApiException(
    val code: Int?,
    message: String,
) : IllegalStateException(message)

internal interface LiveTranscriptionConnection : Closeable {
    val isAlive: Boolean
    val createdAtElapsedMs: Long
    val lastError: Throwable?

    suspend fun connect(
        apiKey: String,
        config: TranscriptionConfig,
        onClosedOrFailed: () -> Unit = {},
    )

    fun setPreviewListener(listener: ((String) -> Unit)?)

    fun startActivity(): Boolean

    fun sendAudio(pcm: ByteArray): Boolean

    suspend fun finish(): String

    fun abort()
}

internal class GeminiLiveConnection(
    private val client: OkHttpClient,
    private val clock: ElapsedClock = ElapsedClock(SystemClock::elapsedRealtime),
    private val endpoint: HttpUrl = DEFAULT_ENDPOINT,
    private val connectTimeoutMs: Long = CONNECT_TIMEOUT_MS,
    private val finalizeTimeoutMs: Long = FINALIZE_TIMEOUT_MS,
    private val finishedSettleMs: Long = FINISHED_SETTLE_MS,
    private val chunkSettleMs: Long = CHUNK_SETTLE_MS,
    private val autoVadIdleSettleMs: Long = AUTO_VAD_IDLE_SETTLE_MS,
) : LiveTranscriptionConnection {
    private val opened = CompletableDeferred<Unit>()
    private val configured = CompletableDeferred<Unit>()
    private val completed = CompletableDeferred<String>()
    private val failed = CompletableDeferred<Throwable>()
    private val postEndUpdates = Channel<PostEndUpdate>(Channel.UNLIMITED)
    private val transcriptLock = Any()
    private val committedTranscript = StringBuilder()
    private var latestInterim = ""
    private var hadCompletedTurn = false
    private var newTurnBoundary = false
    private val activityEnded = AtomicBoolean(false)
    private val voicedAudioSinceLastTurnComplete = AtomicBoolean(false)
    private val alive = AtomicBoolean(false)
    private val aborted = AtomicBoolean(false)
    private val onClosedOrFailedRef = AtomicReference<(() -> Unit)?>(null)
    private val previewListenerRef = AtomicReference<((String) -> Unit)?>(null)
    private val lastErrorRef = AtomicReference<Throwable?>(null)
    internal var onTurnCompleteListener: (() -> Unit)? = null

    @Volatile
    private var autoVadEnabled = false

    @Volatile
    private var transcriptionMode = TranscriptionMode.VERBATIM

    @Volatile
    private var webSocket: WebSocket? = null

    @Volatile
    override var createdAtElapsedMs: Long = clock.elapsedRealtimeMs()
        private set

    override val isAlive: Boolean
        get() = alive.get() && !aborted.get()

    override val lastError: Throwable?
        get() = lastErrorRef.get()

    override suspend fun connect(
        apiKey: String,
        config: TranscriptionConfig,
        onClosedOrFailed: () -> Unit,
    ) {
        val normalized = config.normalized()
        autoVadEnabled = normalized.showLivePreview
        transcriptionMode = normalized.mode
        onClosedOrFailedRef.set(onClosedOrFailed)

        val request = Request.Builder()
            .url(endpoint)
            .header(API_KEY_HEADER, apiKey)
            .build()
        val socket = client.newWebSocket(request, Listener())
        webSocket = socket

        try {
            withTimeoutOrNull(connectTimeoutMs) {
                select<Unit> {
                    opened.onAwait { }
                    failed.onAwait { throw it }
                }
            } ?: throw SocketTimeoutException("Live socket open timed out")

            check(send(setupMessage(normalized))) { "Could not send Live setup" }

            withTimeoutOrNull(connectTimeoutMs) {
                select<Unit> {
                    configured.onAwait { }
                    failed.onAwait { throw it }
                }
            } ?: throw SocketTimeoutException("Live setup timed out")

            createdAtElapsedMs = clock.elapsedRealtimeMs()
        } catch (cancelled: CancellationException) {
            abort()
            throw cancelled
        } catch (error: Throwable) {
            abort()
            throw error
        }
    }

    override fun setPreviewListener(listener: ((String) -> Unit)?) {
        previewListenerRef.set(listener)
    }

    override fun startActivity(): Boolean {
        if (!isAlive) return false
        activityEnded.set(false)
        voicedAudioSinceLastTurnComplete.set(false)
        if (autoVadEnabled) return true
        return send(realtimeMessage("activityStart", JSONObject()))
    }

    override fun sendAudio(pcm: ByteArray): Boolean {
        val socket = webSocket ?: return false
        if (!isAlive) return false
        if (socket.queueSize() > MAX_OUTBOUND_QUEUE_BYTES) {
            abort()
            return false
        }
        val audio = JSONObject()
            .put("data", Base64.getEncoder().encodeToString(pcm))
            .put("mime_type", PCM_MIME_TYPE)
        val sent = socket.send(
            JSONObject().put("realtime_input", JSONObject().put("audio", audio)).toString(),
        )
        if (sent && PcmAudioValidator.hasVoiceActivity(pcm)) {
            voicedAudioSinceLastTurnComplete.set(true)
        }
        return sent
    }

    override suspend fun finish(): String {
        activityEnded.set(true)
        val endMessage = if (autoVadEnabled) {
            realtimeMessage("audioStreamEnd", true)
        } else {
            realtimeMessage("activityEnd", JSONObject())
        }
        check(send(endMessage)) {
            "Could not finish Live activity"
        }
        return awaitFinalTranscript()
    }

    override fun abort() {
        aborted.set(true)
        alive.set(false)
        previewListenerRef.set(null)
        onClosedOrFailedRef.set(null)
        webSocket?.cancel()
        webSocket = null
    }

    override fun close() {
        alive.set(false)
        previewListenerRef.set(null)
        onClosedOrFailedRef.set(null)
        webSocket?.close(1000, "done")
        webSocket = null
    }

    private fun send(payload: JSONObject): Boolean = webSocket?.send(payload.toString()) == true

    private suspend fun awaitFinalTranscript(): String {
        val deadlineMs = clock.elapsedRealtimeMs() + finalizeTimeoutMs
        var receivedPostEndChunk = false
        var receivedFinishedFlag = false
        while (true) {
            val canSettlePriorAutoVadTurn = canReusePriorAutoVadTurn()
            val remainingMs = (deadlineMs - clock.elapsedRealtimeMs()).coerceAtLeast(0L)
            if (remainingMs == 0L) {
                if (receivedPostEndChunk || receivedFinishedFlag || canSettlePriorAutoVadTurn) {
                    val committed = snapshotCommitted()
                    if (committed.isNotEmpty()) return committed
                }
                throw SocketTimeoutException("Live transcription finalization timed out")
            }
            val waitMs = when {
                receivedFinishedFlag -> minOf(remainingMs, finishedSettleMs)
                receivedPostEndChunk -> minOf(remainingMs, chunkSettleMs)
                canSettlePriorAutoVadTurn -> minOf(remainingMs, autoVadIdleSettleMs)
                else -> remainingMs
            }.coerceAtLeast(1L)

            val event = withTimeoutOrNull(waitMs) {
                select<FinalizationEvent> {
                    completed.onAwait { FinalizationEvent.Completed(it.trim()) }
                    failed.onAwait { throw it }
                    postEndUpdates.onReceive { FinalizationEvent.TranscriptUpdate(it) }
                }
            }
            when (event) {
                is FinalizationEvent.Completed -> {
                    return event.text.ifEmpty {
                        throw IllegalStateException("Live transcription completed with empty text")
                    }
                }
                is FinalizationEvent.TranscriptUpdate -> {
                    if (event.update.hasText) receivedPostEndChunk = true
                    if (event.update.finished) receivedFinishedFlag = true
                }
                null -> {
                    if (receivedPostEndChunk || receivedFinishedFlag || canReusePriorAutoVadTurn()) {
                        val committed = snapshotCommitted()
                        if (committed.isNotEmpty()) return committed
                    }
                    throw SocketTimeoutException("Live transcription incomplete")
                }
            }
        }
    }

    private fun canReusePriorAutoVadTurn(): Boolean {
        if (!autoVadEnabled || voicedAudioSinceLastTurnComplete.get()) return false
        return synchronized(transcriptLock) {
            hadCompletedTurn && committedTranscript.isNotBlank()
        }
    }

    private fun snapshotCommitted(): String = synchronized(transcriptLock) {
        committedTranscript.toString().trim()
    }

    private fun setupMessage(config: TranscriptionConfig): JSONObject {
        val languageCodes = JSONArray().apply {
            config.effectiveLanguageCodes().forEach(::put)
        }
        val inputAudioTranscription = JSONObject()
            .put("language_codes", languageCodes)
            .put("mode", config.mode.liveApiValue)
        if (config.customVocabulary.isNotEmpty() && config.mode == TranscriptionMode.VERBATIM) {
            inputAudioTranscription.put(
                "custom_vocabulary",
                JSONArray(config.customVocabulary),
            )
        }
        val automaticVad = JSONObject().put("disabled", !config.showLivePreview)
        if (config.showLivePreview) {
            automaticVad.put("silence_duration_ms", AUTO_VAD_SILENCE_MS)
        }
        val setup = JSONObject()
            .put("model", "models/$LIVE_MODEL")
            .put(
                "generationConfig",
                JSONObject().put("responseModalities", JSONArray().put("TEXT")),
            )
            .put(
                "inputAudioTranscription",
                inputAudioTranscription,
            )
            .put(
                "realtimeInputConfig",
                JSONObject().put("automatic_activity_detection", automaticVad),
            )
        return JSONObject().put("setup", setup)
    }

    private fun realtimeMessage(name: String, value: Any): JSONObject =
        JSONObject().put("realtime_input", JSONObject().put(name, value))

    private inner class Listener : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (!aborted.get()) {
                alive.set(true)
            }
            opened.complete(Unit)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            handleMessage(text)
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            handleMessage(bytes.utf8())
        }

        private fun handleMessage(message: String) {
            runCatching { LiveMessageParser.parse(message) }
                .onFailure(::fail)
                .getOrNull()
                ?.forEach(::handle)
        }

        override fun onFailure(webSocket: WebSocket, throwable: Throwable, response: Response?) {
            val wrapped = if (response != null) {
                LiveApiException(response.code, "Live socket HTTP ${response.code}: ${throwable.message.orEmpty()}")
            } else {
                throwable
            }
            fail(wrapped)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            if (!completed.isCompleted) {
                fail(IllegalStateException("Live connection closing: $code"))
            }
            runCatching { webSocket.close(code, reason) }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (!completed.isCompleted) {
                fail(IllegalStateException("Live connection closed: $code"))
            } else {
                alive.set(false)
                onClosedOrFailedRef.getAndSet(null)?.invoke()
            }
        }
    }

    private fun handle(event: LiveMessageParser.Event) {
        when (event) {
            LiveMessageParser.Event.SetupComplete -> configured.complete(Unit)
            is LiveMessageParser.Event.InterimTranscript -> {
                val preview = synchronized(transcriptLock) {
                    latestInterim = event.text
                    buildPreviewLocked()
                }
                if (preview.isNotEmpty()) {
                    previewListenerRef.get()?.invoke(preview)
                }
            }
            is LiveMessageParser.Event.FinalTranscript -> {
                val preview = synchronized(transcriptLock) {
                    if (event.text.isNotEmpty()) {
                        if (autoVadEnabled && newTurnBoundary) {
                            if (transcriptionMode == TranscriptionMode.SMART) {
                                committedTranscript.clear()
                            } else {
                                appendTurnSeparatorIfNeededLocked(event.text)
                            }
                            newTurnBoundary = false
                        }
                        committedTranscript.append(event.text)
                    }
                    latestInterim = ""
                    buildPreviewLocked()
                }
                if (activityEnded.get()) {
                    postEndUpdates.trySend(
                        PostEndUpdate(
                            hasText = event.text.isNotEmpty(),
                            finished = event.finished,
                        ),
                    )
                } else if (preview.isNotEmpty()) {
                    previewListenerRef.get()?.invoke(preview)
                }
            }
            LiveMessageParser.Event.TurnComplete -> {
                if (!activityEnded.get()) {
                    if (autoVadEnabled) {
                        synchronized(transcriptLock) {
                            hadCompletedTurn = true
                            newTurnBoundary = true
                        }
                        voicedAudioSinceLastTurnComplete.set(false)
                        onTurnCompleteListener?.invoke()
                    } else {
                        fail(IllegalStateException("Live turn completed before recording stopped"))
                    }
                } else {
                    val finalText = synchronized(transcriptLock) { committedTranscript.toString() }
                    completed.complete(finalText)
                }
            }
            is LiveMessageParser.Event.Error -> fail(LiveApiException(event.code, event.message))
            LiveMessageParser.Event.Ignore -> Unit
        }
    }

    private fun appendTurnSeparatorIfNeededLocked(nextChunk: String) {
        if (committedTranscript.isEmpty()) return
        val lastChar = committedTranscript[committedTranscript.length - 1]
        val firstChar = nextChunk.first()
        if (!lastChar.isWhitespace() && !firstChar.isWhitespace() && firstChar !in NO_LEADING_SPACE_CHARS) {
            committedTranscript.append(' ')
        }
    }

    private fun buildPreviewLocked(): String {
        val committed = committedTranscript.toString()
        val committedTrimmed = committed.trim()
        val interim = latestInterim
        val interimTrimmed = interim.trim()
        return when {
            interimTrimmed.isEmpty() -> committedTrimmed
            committedTrimmed.isEmpty() -> interimTrimmed
            transcriptionMode == TranscriptionMode.SMART &&
                interimTrimmed.startsWith(committedTrimmed) -> interimTrimmed
            committed.last().isWhitespace() || interim.first().isWhitespace() ->
                (committed + interim).trim()
            interimTrimmed.first() in NO_LEADING_SPACE_CHARS ->
                committedTrimmed + interimTrimmed
            else -> "$committedTrimmed $interimTrimmed"
        }
    }

    private fun fail(throwable: Throwable) {
        alive.set(false)
        lastErrorRef.compareAndSet(null, throwable)
        if (!opened.isCompleted) opened.completeExceptionally(throwable)
        if (!configured.isCompleted) configured.completeExceptionally(throwable)
        if (!failed.isCompleted) failed.complete(throwable)
        onClosedOrFailedRef.getAndSet(null)?.invoke()
    }

    companion object {
        private const val LIVE_MODEL = "gemini-3.5-transcribe-live"
        private const val PCM_MIME_TYPE = "audio/pcm;rate=16000"
        private const val API_KEY_HEADER = "x-goog-api-key"
        private const val CONNECT_TIMEOUT_MS = 3_500L
        private const val FINALIZE_TIMEOUT_MS = 4_000L
        private const val FINISHED_SETTLE_MS = 300L
        private const val CHUNK_SETTLE_MS = 900L
        private const val AUTO_VAD_IDLE_SETTLE_MS = 600L
        private const val AUTO_VAD_SILENCE_MS = 600
        private const val MAX_OUTBOUND_QUEUE_BYTES = 1_024L * 1_024L
        private val NO_LEADING_SPACE_CHARS = setOf('.', ',', '!', '?', ':', ';', ')', ']', '}', '…')
        private val DEFAULT_ENDPOINT = HttpUrl.Builder()
            .scheme("https")
            .host("generativelanguage.googleapis.com")
            .addPathSegments("ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent")
            .build()
    }

    private data class PostEndUpdate(
        val hasText: Boolean,
        val finished: Boolean,
    )

    private sealed interface FinalizationEvent {
        data class Completed(val text: String) : FinalizationEvent
        data class TranscriptUpdate(val update: PostEndUpdate) : FinalizationEvent
    }
}
