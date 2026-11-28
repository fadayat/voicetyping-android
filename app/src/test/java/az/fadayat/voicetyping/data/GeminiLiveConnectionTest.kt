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
    fun livePreviewUsesManualVadAndStreamsInterimHypothesesInSmartAndVerbatimModes() = runBlocking {
        // Case 1: SMART mode with showLivePreview=true keeps Manual VAD and deduplicates cumulative interims
        val smartMessages = LinkedBlockingQueue<String>()
        val smartPreviews = mutableListOf<String>()
        val smartCumulativePreview = CompletableDeferred<Unit>()
        var smartAudioCalls = 0
        server.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : WebSocketListener() {
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        smartMessages += text
                        val root = JSONObject(text)
                        when {
                            root.has("setup") -> webSocket.send("""{"setupComplete":{}}""")
                            root.optJSONObject("realtime_input")?.has("audio") == true -> {
                                smartAudioCalls++
                                if (smartAudioCalls == 1) {
                                    webSocket.send(
                                        """{"serverContent":{"inputTranscription":{"text":"Salam"}}}""",
                                    )
                                } else if (smartAudioCalls == 2) {
                                    webSocket.send(
                                        """{"serverContent":{"interimInputTranscription":{"text":"Salam dünya"}}}""",
                                    )
                                }
                            }
                            root.optJSONObject("realtime_input")?.has("activityEnd") == true -> {
                                webSocket.send(
                                    """{"serverContent":{"inputTranscription":{"text":", necəsən","finished":true},"turnComplete":true}}""",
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

        // Case 2: VERBATIM mode with showLivePreview=true streams interim punctuation without extra spaces
        val verbatimMessages = LinkedBlockingQueue<String>()
        val verbatimPreviews = mutableListOf<String>()
        val verbatimPunctuationPreview = CompletableDeferred<Unit>()
        var verbatimAudioCalls = 0
        server.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : WebSocketListener() {
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        verbatimMessages += text
                        val root = JSONObject(text)
                        when {
                            root.has("setup") -> webSocket.send("""{"setupComplete":{}}""")
                            root.optJSONObject("realtime_input")?.has("audio") == true -> {
                                verbatimAudioCalls++
                                if (verbatimAudioCalls == 1) {
                                    webSocket.send(
                                        """{"serverContent":{"inputTranscription":{"text":"Salam"}}}""",
                                    )
                                } else if (verbatimAudioCalls == 2) {
                                    webSocket.send(
                                        """{"serverContent":{"interimInputTranscription":{"text":","}}}""",
                                    )
                                }
                            }
                            root.optJSONObject("realtime_input")?.has("activityEnd") == true -> {
                                webSocket.send(
                                    """{"serverContent":{"inputTranscription":{"text":" dünya","finished":true},"turnComplete":true}}""",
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

        val smartConnection = GeminiLiveConnection(
            client = client,
            clock = ElapsedClock { System.nanoTime() / 1_000_000L },
            endpoint = server.url("/live-smart"),
        )
        smartConnection.setPreviewListener { preview ->
            smartPreviews += preview
            if (preview == "Salam dünya") smartCumulativePreview.complete(Unit)
        }
        smartConnection.connect(
            "test-key-with-safe-length",
            TranscriptionConfig(showLivePreview = true, mode = TranscriptionMode.SMART),
        )
        assertTrue(smartConnection.startActivity())
        assertTrue(smartConnection.sendAudio(byteArrayOf(1, 2, 3, 4)))
        assertTrue(smartConnection.sendAudio(byteArrayOf(5, 6, 7, 8)))
        withTimeout(2_000L) { smartCumulativePreview.await() }
        assertEquals("Salam, necəsən", smartConnection.finish())
        smartConnection.close()

        val smartPayloads = buildList { while (true) add(smartMessages.poll() ?: break) }.map(::JSONObject)
        val smartSetup = smartPayloads.first { it.has("setup") }.getJSONObject("setup")
        assertEquals("SMART", smartSetup.getJSONObject("inputAudioTranscription").getString("mode"))
        val smartVad = smartSetup.getJSONObject("realtimeInputConfig").getJSONObject("automatic_activity_detection")
        assertTrue(smartVad.getBoolean("disabled"))
        assertFalse(smartVad.has("silence_duration_ms"))
        assertTrue(smartPayloads.any { it.optJSONObject("realtime_input")?.has("activityStart") == true })
        assertTrue(smartPayloads.any { it.optJSONObject("realtime_input")?.has("activityEnd") == true })
        assertFalse(smartPayloads.any { it.optJSONObject("realtime_input")?.has("audioStreamEnd") == true })
        assertEquals(listOf("Salam", "Salam dünya"), smartPreviews)

        val verbatimConnection = GeminiLiveConnection(
            client = client,
            clock = ElapsedClock { System.nanoTime() / 1_000_000L },
            endpoint = server.url("/live-verbatim"),
        )
        verbatimConnection.setPreviewListener { preview ->
            verbatimPreviews += preview
            if (preview == "Salam,") verbatimPunctuationPreview.complete(Unit)
        }
        verbatimConnection.connect(
            "test-key-with-safe-length",
            TranscriptionConfig(showLivePreview = true, mode = TranscriptionMode.VERBATIM),
        )
        assertTrue(verbatimConnection.startActivity())
        assertTrue(verbatimConnection.sendAudio(byteArrayOf(1, 2, 3, 4)))
        assertTrue(verbatimConnection.sendAudio(byteArrayOf(5, 6, 7, 8)))
        withTimeout(2_000L) { verbatimPunctuationPreview.await() }
        assertEquals("Salam dünya", verbatimConnection.finish())
        verbatimConnection.close()

        val verbatimSetup = JSONObject(verbatimMessages.poll(2, TimeUnit.SECONDS)!!).getJSONObject("setup")
        assertEquals("VERBATIM", verbatimSetup.getJSONObject("inputAudioTranscription").getString("mode"))
        assertTrue(
            verbatimSetup.getJSONObject("realtimeInputConfig")
                .getJSONObject("automatic_activity_detection")
                .getBoolean("disabled"),
        )
        assertEquals(listOf("Salam", "Salam,"), verbatimPreviews)

        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    @Test
    fun connectEnforcesSingleTotalDeadlineAcrossOpenAndSetup() {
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

        var connectionRef: GeminiLiveConnection? = null
        val connection = GeminiLiveConnection(
            client = client,
            clock = ElapsedClock {
                if (connectionRef?.isAlive == true) 1_340L else 1_000L
            },
            endpoint = server.url("/live"),
            connectTimeoutMs = 400L,
        )
        connectionRef = connection

        val startedNs = System.nanoTime()
        val thrown = assertThrows(SocketTimeoutException::class.java) {
            runBlocking { connection.connect("test-key-with-safe-length", TranscriptionConfig()) }
        }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs)

        assertEquals("Live setup timed out", thrown.message)
        assertTrue(
            "Setup must use remaining deadline (~60ms) instead of a fresh 400ms timeout, took $elapsedMs ms",
            elapsedMs < 300L,
        )

        connection.abort()
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    @Test
    fun serverClosingPreservesCloseCodeAndReasonInLastError() {
        server.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : WebSocketListener() {
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        if (JSONObject(text).has("setup")) {
                            webSocket.close(1007, "Invalid setup field")
                        }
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

        val thrown = assertThrows(IllegalStateException::class.java) {
            runBlocking { connection.connect("test-key-with-safe-length", TranscriptionConfig()) }
        }

        val lastErrorMessage = connection.lastError?.message.orEmpty()
        assertTrue("Expected thrown message to mention 1007, got: ${thrown.message}", thrown.message?.contains("1007") == true)
        assertTrue("Expected lastError to include close code 1007, got: $lastErrorMessage", lastErrorMessage.contains("1007"))
        assertTrue(
            "Expected lastError to include close reason, got: $lastErrorMessage",
            lastErrorMessage.contains("Invalid setup field"),
        )

        connection.abort()
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }
}
