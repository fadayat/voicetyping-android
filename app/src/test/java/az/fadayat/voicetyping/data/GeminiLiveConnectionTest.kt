package az.fadayat.voicetyping.data

import az.fadayat.voicetyping.domain.ElapsedClock
import az.fadayat.voicetyping.domain.TranscriptionConfig
import az.fadayat.voicetyping.domain.TranscriptionLanguage
import az.fadayat.voicetyping.domain.TranscriptionMode
import java.net.SocketTimeoutException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString.Companion.encodeUtf8
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class GeminiLiveConnectionTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun streamsPcmWithSdkSchemaAndReturnsOnlyFinalTranscript() = runBlocking {
        val received = LinkedBlockingQueue<String>()
        val previews = mutableListOf<String>()
        server.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : WebSocketListener() {
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        received += text
                        val root = JSONObject(text)
                        when {
                            root.has("setup") -> webSocket.send("""{"setupComplete":{}}""")
                            root.optJSONObject("realtime_input")?.has("audio") == true -> {
                                webSocket.send(
                                    """{"serverContent":{"interimInputTranscription":{"text":"Salam"}}}""",
                                )
                            }
                            root.optJSONObject("realtime_input")?.has("activityEnd") == true -> {
                                webSocket.send(
                                    """{"serverContent":{"inputTranscription":{"text":"Salam dünya","finished":true},"turnComplete":true}}""",
                                )
                            }
                        }
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = Unit

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(code, reason)
                    }
                },
            ),
        )
        server.start()
        val client = OkHttpClient()
        val connection = GeminiLiveConnection(
            client = client,
            clock = ElapsedClock { System.nanoTime() / 1_000_000L },
            endpoint = server.url("/live"),
        )
        connection.setPreviewListener { previews += it }

        connection.connect("test-key-with-safe-length", TranscriptionConfig())
        assertTrue(connection.isAlive)
        assertTrue(connection.startActivity())
        assertTrue(connection.sendAudio(byteArrayOf(1, 2, 3, 4)))
        assertEquals("Salam dünya", connection.finish())
        connection.close()
        assertFalse(connection.isAlive)

        val request = server.takeRequest(2, TimeUnit.SECONDS)
        assertEquals("test-key-with-safe-length", request?.getHeader("x-goog-api-key"))
        assertEquals(null, request?.requestUrl?.queryParameter("key"))

        val messages = buildList {
            while (true) add(received.poll() ?: break)
        }
        val setup = messages.map(::JSONObject).first { it.has("setup") }.getJSONObject("setup")
        assertEquals("models/gemini-3.5-transcribe-live", setup.getString("model"))
        val languages = setup.getJSONObject("inputAudioTranscription").getJSONArray("language_codes")
        assertEquals("az-AZ", languages.getString(0))
        assertEquals("en-US", languages.getString(1))
        assertEquals("VERBATIM", setup.getJSONObject("inputAudioTranscription").getString("mode"))
        assertTrue(
            setup.getJSONObject("realtimeInputConfig")
                .getJSONObject("automatic_activity_detection")
                .getBoolean("disabled"),
        )
        val audioPayload = messages.map(::JSONObject)
            .first { it.optJSONObject("realtime_input")?.has("audio") == true }
            .getJSONObject("realtime_input")
            .getJSONObject("audio")
        assertEquals("audio/pcm;rate=16000", audioPayload.getString("mime_type"))
        assertFalse(audioPayload.has("mimeType"))
        assertTrue(previews.contains("Salam"))
        assertFalse(messages.any { it.contains("test-key-with-safe-length") })
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    @Test
    fun smartModeOmitsCustomVocabularyInLiveSetup() = runBlocking {
        val received = LinkedBlockingQueue<String>()
        server.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : WebSocketListener() {
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        received += text
                        if (JSONObject(text).has("setup")) {
                            webSocket.send("""{"setupComplete":{}}""")
                        }
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(code, reason)
                    }
                },
            ),
        )
        server.start()
        val client = OkHttpClient()
        val connection = GeminiLiveConnection(client = client, endpoint = server.url("/live"))

        connection.connect(
            "test-key-with-safe-length",
            TranscriptionConfig(
                language = TranscriptionLanguage.AUTO,
                mode = TranscriptionMode.SMART,
                customVocabulary = listOf("VoiceTyping", "BigQuery"),
            ),
        )

        val setup = JSONObject(received.poll(2, TimeUnit.SECONDS)).getJSONObject("setup")
        val transcription = setup.getJSONObject("inputAudioTranscription")
        assertEquals(0, transcription.getJSONArray("language_codes").length())
        assertEquals("SMART", transcription.getString("mode"))
        assertFalse(transcription.has("custom_vocabulary"))

        connection.close()
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    @Test
    fun preservesTrailingChunkAfterActivityEndBeyond250msWhenTurnCompleteMissing() = runBlocking {
        server.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : WebSocketListener() {
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val root = JSONObject(text)
                        when {
                            root.has("setup") -> webSocket.send("""{"setupComplete":{}}""".encodeUtf8())
                            root.optJSONObject("realtime_input")?.has("activityEnd") == true -> {
                                webSocket.send(
                                    """{"serverContent":{"inputTranscription":{"text":"Hazır "}}}""".encodeUtf8(),
                                )
                                Thread.sleep(320L)
                                webSocket.send(
                                    """{"serverContent":{"inputTranscription":{"text":"mətn","finished":true}}}""".encodeUtf8(),
                                )
                            }
                        }
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(code, reason)
                    }
                },
            ),
        )
        server.start()
        val client = OkHttpClient()
        val connection = GeminiLiveConnection(
            client = client,
            clock = ElapsedClock { System.nanoTime() / 1_000_000L },
            endpoint = server.url("/live"),
            finalizeTimeoutMs = 3_000L,
            finishedSettleMs = 80L,
            chunkSettleMs = 500L,
        )

        connection.connect("test-key-with-safe-length", TranscriptionConfig())
        assertTrue(connection.startActivity())
        connection.sendAudio(byteArrayOf(1, 2, 3, 4))

        assertEquals("Hazır mətn", connection.finish())
        connection.close()
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    @Test
    fun doesNotReturnPreStopPartialTranscriptWhenServerHangsAfterActivityEnd() = runBlocking {
        server.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : WebSocketListener() {
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val root = JSONObject(text)
                        when {
                            root.has("setup") -> webSocket.send("""{"setupComplete":{}}""")
                            root.optJSONObject("realtime_input")?.has("audio") == true -> {
                                webSocket.send(
                                    """{"serverContent":{"inputTranscription":{"text":"Yarım qalan"}}}""",
                                )
                            }
                        }
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(code, reason)
                    }
                },
            ),
        )
        server.start()
        val client = OkHttpClient()
        val connection = GeminiLiveConnection(
            client = client,
            clock = ElapsedClock { System.nanoTime() / 1_000_000L },
            endpoint = server.url("/live"),
            finalizeTimeoutMs = 150L,
        )

        val preStopReceived = CompletableDeferred<Unit>()
        connection.setPreviewListener { preview ->
            if (preview.contains("Yarım")) {
                preStopReceived.complete(Unit)
            }
        }
        connection.connect("test-key-with-safe-length", TranscriptionConfig())
        assertTrue(connection.startActivity())
        assertTrue(connection.sendAudio(byteArrayOf(1, 2, 3, 4)))
        withTimeout(2_000L) { preStopReceived.await() }

        var threw = false
        try {
            connection.finish()
        } catch (_: SocketTimeoutException) {
            threw = true
        }
        assertTrue("Must throw timeout instead of returning pre-stop partial text", threw)

        connection.abort()
        assertFalse(connection.isAlive)
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    @Test
    fun setupTimeoutIsARecoverableNetworkFailureNotCoroutineCancellation() {
        server.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : WebSocketListener() {
                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(code, reason)
                    }
                },
            ),
        )
        server.start()
        val client = OkHttpClient()
        val connection = GeminiLiveConnection(
            client = client,
            clock = ElapsedClock { System.nanoTime() / 1_000_000L },
            endpoint = server.url("/live"),
            connectTimeoutMs = 100L,
        )

        assertThrows(SocketTimeoutException::class.java) {
            runBlocking { connection.connect("test-key-with-safe-length", TranscriptionConfig()) }
        }

        connection.abort()
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    @Test
    fun autoVadModeStreamsInterimAndMultiTurnVerbatimWithoutManualActivitySignals() = runBlocking {
        val received = LinkedBlockingQueue<String>()
        val previews = mutableListOf<String>()
        val firstTurnComplete = CompletableDeferred<Unit>()
        val secondInterimArrived = CompletableDeferred<Unit>()
        var audioCalls = 0
        server.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : WebSocketListener() {
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        received += text
                        val root = JSONObject(text)
                        when {
                            root.has("setup") -> webSocket.send("""{"setupComplete":{}}""")
                            root.optJSONObject("realtime_input")?.has("audio") == true -> {
                                audioCalls++
                                if (audioCalls == 1) {
                                    webSocket.send(
                                        """{"serverContent":{"interimInputTranscription":{"text":"Salam"}}}""",
                                    )
                                    webSocket.send(
                                        """{"serverContent":{"inputTranscription":{"text":"Salam"},"turnComplete":true}}""",
                                    )
                                } else if (audioCalls == 2) {
                                    webSocket.send(
                                        """{"serverContent":{"interimInputTranscription":{"text":"dünya"}}}""",
                                    )
                                }
                            }
                            root.optJSONObject("realtime_input")?.has("audioStreamEnd") == true -> {
                                webSocket.send(
                                    """{"serverContent":{"inputTranscription":{"text":"dünya","finished":true},"turnComplete":true}}""",
                                )
                            }
                        }
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(code, reason)
                    }
                },
            ),
        )
        server.start()
        val client = OkHttpClient()
        val connection = GeminiLiveConnection(
            client = client,
            clock = ElapsedClock { System.nanoTime() / 1_000_000L },
            endpoint = server.url("/live"),
        )
        connection.setPreviewListener { preview ->
            previews += preview
            if (preview == "Salam dünya") secondInterimArrived.complete(Unit)
        }
        connection.onTurnCompleteListener = { firstTurnComplete.complete(Unit) }

        connection.connect(
            "test-key-with-safe-length",
            TranscriptionConfig(showLivePreview = true, mode = TranscriptionMode.VERBATIM),
        )
        assertTrue(connection.startActivity())
        assertTrue(connection.sendAudio(byteArrayOf(1, 2, 3, 4)))
        withTimeout(2_000L) { firstTurnComplete.await() }
        assertTrue(connection.sendAudio(byteArrayOf(5, 6, 7, 8)))
        withTimeout(2_000L) { secondInterimArrived.await() }

        assertEquals("Salam dünya", connection.finish())
        connection.close()

        val messages = buildList {
            while (true) add(received.poll() ?: break)
        }
        val setup = messages.map(::JSONObject).first { it.has("setup") }.getJSONObject("setup")
        val vad = setup.getJSONObject("realtimeInputConfig").getJSONObject("automatic_activity_detection")
        assertFalse(vad.getBoolean("disabled"))
        assertEquals(600, vad.getInt("silence_duration_ms"))
        assertFalse(messages.any { JSONObject(it).optJSONObject("realtime_input")?.has("activityStart") == true })
        assertFalse(messages.any { JSONObject(it).optJSONObject("realtime_input")?.has("activityEnd") == true })
        assertTrue(messages.any { JSONObject(it).optJSONObject("realtime_input")?.optBoolean("audioStreamEnd") == true })
        assertTrue(previews.contains("Salam"))
        assertTrue(previews.contains("Salam dünya"))

        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    @Test
    fun autoVadSmartModeReplacesPreviousTurnInsteadOfDuplicating() = runBlocking {
        val turnOneDone = CompletableDeferred<Unit>()
        var audioCalls = 0
        server.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : WebSocketListener() {
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val root = JSONObject(text)
                        when {
                            root.has("setup") -> webSocket.send("""{"setupComplete":{}}""")
                            root.optJSONObject("realtime_input")?.has("audio") == true -> {
                                audioCalls++
                                if (audioCalls == 1) {
                                    webSocket.send(
                                        """{"serverContent":{"inputTranscription":{"text":"Salam."},"turnComplete":true}}""",
                                    )
                                }
                            }
                            root.optJSONObject("realtime_input")?.has("audioStreamEnd") == true -> {
                                webSocket.send(
                                    """{"serverContent":{"inputTranscription":{"text":"Salam, bu gün görüşək.","finished":true},"turnComplete":true}}""",
                                )
                            }
                        }
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(code, reason)
                    }
                },
            ),
        )
        server.start()
        val client = OkHttpClient()
        val connection = GeminiLiveConnection(
            client = client,
            clock = ElapsedClock { System.nanoTime() / 1_000_000L },
            endpoint = server.url("/live"),
        )
        connection.onTurnCompleteListener = { turnOneDone.complete(Unit) }

        connection.connect(
            "test-key-with-safe-length",
            TranscriptionConfig(showLivePreview = true, mode = TranscriptionMode.SMART),
        )
        assertTrue(connection.startActivity())
        assertTrue(connection.sendAudio(byteArrayOf(1, 2, 3, 4)))
        withTimeout(2_000L) { turnOneDone.await() }
        assertEquals("Salam, bu gün görüşək.", connection.finish())
        connection.close()
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    @Test
    fun autoVadFinishReusesCompletedTurnWhenIdleAfterPauseButThrowsIfNewSpeechHangs() = runBlocking {
        val turnDone = CompletableDeferred<Unit>()
        var sentIdleTurn = false
        server.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : WebSocketListener() {
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val root = JSONObject(text)
                        when {
                            root.has("setup") -> webSocket.send("""{"setupComplete":{}}""")
                            root.optJSONObject("realtime_input")?.has("audio") == true && !sentIdleTurn -> {
                                sentIdleTurn = true
                                webSocket.send(
                                    """{"serverContent":{"inputTranscription":{"text":"Hazır cümlə"},"turnComplete":true}}""",
                                )
                            }
                        }
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(code, reason)
                    }
                },
            ),
        )
        var sentHangingTurn = false
        server.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : WebSocketListener() {
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val root = JSONObject(text)
                        when {
                            root.has("setup") -> webSocket.send("""{"setupComplete":{}}""")
                            root.optJSONObject("realtime_input")?.has("audio") == true && !sentHangingTurn -> {
                                sentHangingTurn = true
                                webSocket.send(
                                    """{"serverContent":{"inputTranscription":{"text":"Birinci hissə"},"turnComplete":true}}""",
                                )
                            }
                        }
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(code, reason)
                    }
                },
            ),
        )
        server.start()
        val client = OkHttpClient()

        // Case 1: Only silence after completed turn -> reuses "Hazır cümlə"
        val idleConnection = GeminiLiveConnection(
            client = client,
            clock = ElapsedClock { System.nanoTime() / 1_000_000L },
            endpoint = server.url("/live1"),
            finalizeTimeoutMs = 1_500L,
            autoVadIdleSettleMs = 80L,
        )
        idleConnection.onTurnCompleteListener = { turnDone.complete(Unit) }
        idleConnection.connect("test-key-with-safe-length", TranscriptionConfig(showLivePreview = true))
        assertTrue(idleConnection.startActivity())
        assertTrue(idleConnection.sendAudio(byteArrayOf(1, 2, 3, 4)))
        withTimeout(2_000L) { turnDone.await() }
        assertTrue(idleConnection.sendAudio(ByteArray(32))) // digital silence tail
        assertEquals("Hazır cümlə", idleConnection.finish())
        idleConnection.close()

        // Case 2: Voiced speech sent after completed turn, then server hangs -> throws timeout for Batch fallback
        val turnDone2 = CompletableDeferred<Unit>()
        val hangingConnection = GeminiLiveConnection(
            client = client,
            clock = ElapsedClock { System.nanoTime() / 1_000_000L },
            endpoint = server.url("/live2"),
            finalizeTimeoutMs = 150L,
            autoVadIdleSettleMs = 50L,
        )
        hangingConnection.onTurnCompleteListener = { turnDone2.complete(Unit) }
        hangingConnection.connect("test-key-with-safe-length", TranscriptionConfig(showLivePreview = true))
        assertTrue(hangingConnection.startActivity())
        assertTrue(hangingConnection.sendAudio(byteArrayOf(1, 2, 3, 4)))
        withTimeout(2_000L) { turnDone2.await() }
        assertTrue(hangingConnection.sendAudio(byteArrayOf(20, 40, 20, 40))) // voiced trailing speech
        var threw = false
        try {
            hangingConnection.finish()
        } catch (_: SocketTimeoutException) {
            threw = true
        }
        assertTrue("Must throw when new voiced speech after TurnComplete receives no response", threw)
        hangingConnection.abort()

        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }
}
