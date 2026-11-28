package az.fadayat.voicetyping.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveMessageParserTest {
    @Test
    fun parsesSetupCompletionCamelAndSnakeCase() {
        assertEquals(
            listOf(LiveMessageParser.Event.SetupComplete),
            LiveMessageParser.parse("""{"setupComplete":{}}"""),
        )
        assertEquals(
            listOf(LiveMessageParser.Event.SetupComplete),
            LiveMessageParser.parse("""{"setup_complete":{}}"""),
        )
    }

    @Test
    fun parsesInterimFinalTranscriptAndTurnCompletionTogether() {
        val events = LiveMessageParser.parse(
            """{"serverContent":{"interimInputTranscription":{"text":"Sal"},"inputTranscription":{"text":"Salam dünya","finished":true},"turnComplete":true}}""",
        )

        assertEquals(LiveMessageParser.Event.InterimTranscript("Sal"), events[0])
        assertEquals(LiveMessageParser.Event.FinalTranscript("Salam dünya", finished = true), events[1])
        assertEquals(LiveMessageParser.Event.TurnComplete, events[2])
    }

    @Test
    fun parsesSnakeCaseGenerationCompleteAndFinishedMarker() {
        val events = LiveMessageParser.parse(
            """{"server_content":{"input_transcription":{"text":"","finished":true},"generation_complete":true}}""",
        )

        assertEquals(LiveMessageParser.Event.FinalTranscript("", finished = true), events[0])
        assertEquals(LiveMessageParser.Event.TurnComplete, events[1])
    }

    @Test
    fun parsesStructuredServerErrorWithoutLoggingPayload() {
        val events = LiveMessageParser.parse("""{"error":{"code":401,"message":"invalid key"}}""")
        val error = events.single() as LiveMessageParser.Event.Error
        assertEquals(401, error.code)
        assertTrue(error.message.isNotEmpty())
    }
}
