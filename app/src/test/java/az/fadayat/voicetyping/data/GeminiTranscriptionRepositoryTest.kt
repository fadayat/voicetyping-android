package az.fadayat.voicetyping.data

import az.fadayat.voicetyping.domain.ApiKeyVerificationResult
import az.fadayat.voicetyping.domain.ElapsedClock
import az.fadayat.voicetyping.domain.TranscriptionConfig
import az.fadayat.voicetyping.domain.TranscriptionLanguage
import az.fadayat.voicetyping.domain.TranscriptionMode
import az.fadayat.voicetyping.domain.TranscriptionResult
import java.io.IOException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class GeminiTranscriptionRepositoryTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
    }

    @Test
    fun startsAudioCaptureWhileLiveConnectionIsStillOpeningAndEmitsCallbacks() = runTest {
        val connectStarted = CompletableDeferred<Unit>()
        val allowConnect = CompletableDeferred<Unit>()
        val captureStarted = CompletableDeferred<Unit>()
        val allowCaptureToFinish = CompletableDeferred<Unit>()
        val sentAudio = mutableListOf<ByteArray>()
        val previews = mutableListOf<String>()
        var sealedPcm: ByteArray? = null

        val live = FakeLiveConnection(
            onConnect = {
                connectStarted.complete(Unit)
                allowConnect.await()
            },
            onSendAudio = { pcm ->
                sentAudio += pcm
                true
            },
            onFinish = {
                emitPreview("Salam")
                "Salam dünya"
            },
        )
        val repository = GeminiTranscriptionRepository(
            OkHttpClient(),
            UnconfinedTestDispatcher(testScheduler),
            ElapsedClock { 1_000L },
        ).apply {
            liveConnectionFactory = { live }
        }
        val audio = voicedAudio()
        val audioFlow = flow {
            captureStarted.complete(Unit)
            emit(audio)
            allowCaptureToFinish.await()
        }

        val result = async {
            repository.transcribe(
                apiKey = "test-key-with-safe-length",
                pcmChunks = audioFlow,
                config = TranscriptionConfig(showLivePreview = true),
                onLivePreview = { previews += it },
                onRecordingSealed = { sealedPcm = it },
            )
        }

        connectStarted.await()
        assertTrue("Audio capture must start before Live connection completes", captureStarted.isCompleted)
        allowConnect.complete(Unit)
        allowCaptureToFinish.complete(Unit)

        val success = result.await() as TranscriptionResult.Success
        assertEquals("Salam dünya", success.text)
        assertEquals(TranscriptionResult.Route.LIVE, success.route)
        assertEquals(1, sentAudio.size)
        assertTrue(sentAudio.single().contentEquals(audio))
        assertTrue(sealedPcm?.contentEquals(audio) == true)
        assertEquals(listOf("Salam"), previews)
    }

    @Test
    fun evictsStaleOrDeadPreparedLiveConnection() = runTest {
        val now = AtomicLong(1_000L)
        var factoryCount = 0
        val connections = mutableListOf<FakeLiveConnection>()
        val repository = GeminiTranscriptionRepository(
            OkHttpClient(),
            UnconfinedTestDispatcher(testScheduler),
            ElapsedClock { now.get() },
        ).apply {
            liveConnectionFactory = {
                factoryCount++
                FakeLiveConnection(createdAt = now.get()).also { connections += it }
            }
        }

        assertTrue(repository.prepare("test-key-with-safe-length"))
        assertEquals(1, factoryCount)

        // Still fresh (< 20s): reused
        now.set(15_000L)
        assertTrue(repository.prepare("test-key-with-safe-length"))
        assertEquals(1, factoryCount)

        // Past 20s TTL: stale connection evicted and replaced
        now.set(25_000L)
        assertTrue(repository.prepare("test-key-with-safe-length"))
        assertEquals(2, factoryCount)
        assertTrue(connections[0].aborted)

        // Dead socket is also evicted
        connections[1].alive = false
        assertTrue(repository.prepare("test-key-with-safe-length"))
        assertEquals(3, factoryCount)
    }

    @Test
    fun liveFailureFallsBackToDedicatedGenerateContentBatchAndFlashChain() = runTest {
        server.enqueue(MockResponse().setResponseCode(429).setBody("""{"error":{"message":"rate limit"}}"""))
        server.enqueue(MockResponse().setResponseCode(503).setBody("""{"error":{"message":"busy"}}"""))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"candidates":[{"content":{"parts":[{"text":"\"Salam backend API\""}]}}]}""",
            ),
        )
        server.start()

        val client = OkHttpClient()
        val live = FakeLiveConnection(
            onFinish = { throw IOException("live closed") },
        )
        val repository = GeminiTranscriptionRepository(
            client,
            UnconfinedTestDispatcher(testScheduler),
            ElapsedClock { 1_000L },
        ).apply {
            baseUrl = server.url("/")
            liveConnectionFactory = { live }
        }

        val statuses = mutableListOf<Boolean>()
        val result = repository.transcribe(
            apiKey = "test-key-with-safe-length",
            pcmChunks = flowOf(voicedAudio()),
            config = TranscriptionConfig(
                language = TranscriptionLanguage.AZERBAIJANI,
                mode = TranscriptionMode.VERBATIM,
                customVocabulary = listOf("VoiceTyping"),
            ),
            onLiveStatusChanged = { statuses += it },
        ) as TranscriptionResult.Success

        assertEquals("Salam backend API", result.text)
        assertEquals(TranscriptionResult.Route.BATCH_FLASH, result.route)
        assertEquals(listOf(true, false), statuses)

        val firstReq = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("/v1beta/models/gemini-3.5-transcribe:generateContent", firstReq.requestUrl?.encodedPath)
        assertNull(firstReq.requestUrl?.queryParameter("key"))
        assertEquals("test-key-with-safe-length", firstReq.getHeader("x-goog-api-key"))
        val firstJson = JSONObject(firstReq.body.readUtf8())
        val tc = firstJson.getJSONObject("generationConfig").getJSONObject("audioTranscriptionConfig")
        assertEquals("VERBATIM", tc.getString("mode"))
        assertEquals("az-AZ", tc.getJSONArray("language_codes").getString(0))
        assertEquals("en-US", tc.getJSONArray("language_codes").getString(1))
        assertEquals("VoiceTyping", tc.getJSONArray("custom_vocabulary").getString(0))

        val secondReq = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("/v1beta/models/gemini-2.5-flash:generateContent", secondReq.requestUrl?.encodedPath)
        val secondJson = JSONObject(secondReq.body.readUtf8())
        assertEquals(
            0,
            secondJson.getJSONObject("generationConfig").getJSONObject("thinkingConfig").getInt("thinkingBudget"),
        )

        val thirdReq = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("/v1beta/models/gemini-flash-latest:generateContent", thirdReq.requestUrl?.encodedPath)

        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    @Test
    fun dedicatedBatchSuccessReturnsBatchTranscribeRoute() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"candidates":[{"content":{"parts":[{"audioTranscription":{"text":"Salam dünya"}}]}}]}""",
            ),
        )
        server.start()

        val client = OkHttpClient()
        val repository = GeminiTranscriptionRepository(
            client,
            UnconfinedTestDispatcher(testScheduler),
            ElapsedClock { 1_000L },
        ).apply {
            baseUrl = server.url("/")
            liveConnectionFactory = {
                FakeLiveConnection(onFinish = { "" })
            }
        }

        val result = repository.transcribe(
            apiKey = "test-key-with-safe-length",
            pcmChunks = flowOf(voicedAudio()),
        ) as TranscriptionResult.Success

        assertEquals("Salam dünya", result.text)
        assertEquals(TranscriptionResult.Route.BATCH_TRANSCRIBE, result.route)
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    @Test
    fun liveAuth401FailsImmediatelyWithoutCallingBatchFallbacks() = runTest {
        server.start()
        val client = OkHttpClient()
        val repository = GeminiTranscriptionRepository(
            client,
            UnconfinedTestDispatcher(testScheduler),
            ElapsedClock { 1_000L },
        ).apply {
            baseUrl = server.url("/")
            liveConnectionFactory = {
                FakeLiveConnection(
                    onConnect = { throw LiveApiException(401, "Unauthorized") },
                )
            }
        }

        val result = repository.transcribe(
            apiKey = "bad-key",
            pcmChunks = flowOf(voicedAudio()),
        ) as TranscriptionResult.Failure

        assertEquals(TranscriptionResult.FailureReason.INVALID_API_KEY, result.reason)
        assertEquals(0, server.requestCount)
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    @Test
    fun coroutineCancellationCancelsInFlightHttpBatchRequestImmediately() = runTest {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        server.start()
        val client = OkHttpClient()
        val repository = GeminiTranscriptionRepository(
            client,
            UnconfinedTestDispatcher(testScheduler),
            ElapsedClock { 1_000L },
        ).apply {
            baseUrl = server.url("/")
            liveConnectionFactory = {
                FakeLiveConnection(onConnect = { throw IOException("skip live") })
            }
        }

        val job = async {
            repository.transcribePcm("test-key-with-safe-length", voicedAudio())
        }
        delay(50L)
        val started = System.nanoTime()
        job.cancel()
        runCatching { job.await() }
        val cancelDurationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)

        assertTrue("Cancellation should abort OkHttp call immediately, took $cancelDurationMs ms", cancelDurationMs < 500L)
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    @Test
    fun liveFailureTriggersCooldownAndResetClearsIt() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"candidates":[{"content":{"parts":[{"text":"Batch one"}]}}]}""",
            ),
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"candidates":[{"content":{"parts":[{"text":"Batch two"}]}}]}""",
            ),
        )
        server.start()

        val now = AtomicLong(1_000L)
        var liveFactoryCalls = 0
        val client = OkHttpClient()
        val repository = GeminiTranscriptionRepository(
            client,
            UnconfinedTestDispatcher(testScheduler),
            ElapsedClock { now.get() },
        ).apply {
            baseUrl = server.url("/")
            liveConnectionFactory = {
                liveFactoryCalls++
                if (liveFactoryCalls == 1) {
                    FakeLiveConnection(onFinish = { throw IOException("live dropped") })
                } else {
                    FakeLiveConnection(onFinish = { "Live recovered" })
                }
            }
        }

        val first = repository.transcribe("k", flowOf(voicedAudio())) as TranscriptionResult.Success
        assertEquals("Batch one", first.text)
        assertEquals(1, liveFactoryCalls)

        // Within 60s cooldown: skips Live completely
        now.set(30_000L)
        assertFalse(repository.prepare("k"))
        val second = repository.transcribe("k", flowOf(voicedAudio())) as TranscriptionResult.Success
        assertEquals("Batch two", second.text)
        assertEquals(1, liveFactoryCalls)

        // Reset cooldown: Live works again
        repository.resetLiveCooldown()
        val third = repository.transcribe("k", flowOf(voicedAudio())) as TranscriptionResult.Success
        assertEquals("Live recovered", third.text)
        assertEquals(2, liveFactoryCalls)

        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    @Test
    fun verifyApiKeyHandlesValidFallback401And429() = runTest {
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setResponseCode(429))
        server.start()

        val client = OkHttpClient()
        val repository = GeminiTranscriptionRepository(
            client,
            UnconfinedTestDispatcher(testScheduler),
            ElapsedClock { 1_000L },
        ).apply {
            baseUrl = server.url("/")
        }

        assertEquals(ApiKeyVerificationResult.VALID, repository.verifyApiKey("valid-key"))
        assertEquals(ApiKeyVerificationResult.INVALID_KEY, repository.verifyApiKey("bad-key"))
        assertEquals(ApiKeyVerificationResult.QUOTA_EXCEEDED, repository.verifyApiKey("quota-key"))

        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    @Test
    fun blockingFlowOnSameIoDispatcherStillStreamsLiveConcurrentlyBeforeStop() = runBlocking {
        val firstChunkCaptured = CompletableDeferred<Unit>()
        val allowStop = CountDownLatch(1)
        val liveConnected = CompletableDeferred<Unit>()
        val liveStatusTrue = CompletableDeferred<Unit>()
        val firstLiveAudioSent = CompletableDeferred<Unit>()
        val previewReceived = CompletableDeferred<Unit>()
        val sentAudio = Collections.synchronizedList(mutableListOf<ByteArray>())
        val previews = Collections.synchronizedList(mutableListOf<String>())
        val statuses = Collections.synchronizedList(mutableListOf<Boolean>())

        lateinit var live: FakeLiveConnection
        live = FakeLiveConnection(
            onConnect = {
                delay(25L)
                liveConnected.complete(Unit)
            },
            onSendAudio = { pcm ->
                sentAudio += pcm
                if (sentAudio.size == 1) {
                    firstLiveAudioSent.complete(Unit)
                    live.emitPreview("Salam")
                }
                true
            },
            onFinish = { "Salam dünya" },
        )

        val repository = GeminiTranscriptionRepository(
            OkHttpClient(),
            Dispatchers.IO,
            ElapsedClock { 1_000L },
        ).apply {
            liveConnectionFactory = { live }
        }

        val firstChunk = voicedAudio()
        val secondChunk = voicedAudio()
        // Mimics PcmAudioSource: blocks its Dispatchers.IO worker thread without suspending between reads
        val blockingCaptureFlow = flow {
            emit(firstChunk)
            firstChunkCaptured.complete(Unit)
            assertTrue("Timed out waiting to release blocked capture", allowStop.await(5, TimeUnit.SECONDS))
            emit(secondChunk)
        }.flowOn(Dispatchers.IO)

        val resultJob = async {
            repository.transcribe(
                apiKey = "test-key-with-safe-length",
                pcmChunks = blockingCaptureFlow,
                config = TranscriptionConfig(showLivePreview = true),
                onLivePreview = { text ->
                    previews += text
                    previewReceived.complete(Unit)
                },
                onLiveStatusChanged = { active ->
                    statuses += active
                    if (active) liveStatusTrue.complete(Unit)
                },
            )
        }

        try {
            withTimeout(2_000L) {
                firstChunkCaptured.await()
                liveConnected.await()
                liveStatusTrue.await()
                firstLiveAudioSent.await()
                previewReceived.await()
            }
            assertEquals("Live must connect, send audio, and emit preview BEFORE capture stops", 1L, allowStop.count)
        } finally {
            allowStop.countDown()
        }

        val result = withTimeout(2_000L) { resultJob.await() } as TranscriptionResult.Success
        assertEquals("Salam dünya", result.text)
        assertEquals(TranscriptionResult.Route.LIVE, result.route)
        assertEquals(2, sentAudio.size)
        assertEquals(listOf(true), statuses)
        assertEquals(listOf("Salam"), previews)
    }

    private fun voicedAudio(): ByteArray = ByteArray(9_600) { index ->
        if (index % 2 == 0) 0 else 16
    }

    private class FakeLiveConnection(
        private val createdAt: Long = 1_000L,
        private val onConnect: suspend FakeLiveConnection.() -> Unit = {},
        private val onSendAudio: (ByteArray) -> Boolean = { true },
        private val onFinish: suspend FakeLiveConnection.() -> String = { "OK" },
    ) : LiveTranscriptionConnection {
        var alive: Boolean = true
        var aborted: Boolean = false
        private var previewListener: ((String) -> Unit)? = null

        override val isAlive: Boolean
            get() = alive && !aborted

        override val createdAtElapsedMs: Long
            get() = createdAt

        override val lastError: Throwable?
            get() = null

        fun emitPreview(text: String) {
            previewListener?.invoke(text)
        }

        override suspend fun connect(
            apiKey: String,
            config: TranscriptionConfig,
            onClosedOrFailed: () -> Unit,
        ) {
            onConnect()
        }

        override fun setPreviewListener(listener: ((String) -> Unit)?) {
            previewListener = listener
        }

        override fun startActivity(): Boolean = isAlive

        override fun sendAudio(pcm: ByteArray): Boolean = isAlive && onSendAudio(pcm)

        override suspend fun finish(): String = onFinish()

        override fun abort() {
            aborted = true
            alive = false
        }

        override fun close() {
            alive = false
        }
    }
}
