package az.fadayat.voicetyping.data

import org.junit.Assert.assertEquals
import org.junit.Test

class TranscriptExtractorTest {
    @Test
    fun extractsTextFromInteractionSteps() {
        val response = """
            {
              "status": "completed",
              "steps": [
                {
                  "type": "model_output",
                  "content": [
                    {"type": "text", "text": "Salam dünya"}
                  ]
                }
              ]
            }
        """.trimIndent()

        assertEquals("Salam dünya", TranscriptExtractor.fromInteraction(response))
    }

    @Test
    fun extractsDedicatedAudioTranscriptionFromGenerateContent() {
        val camel = """
            {
              "candidates": [{
                "content": {
                  "parts": [{"audioTranscription":{"text":"Salam API dünyası"}}]
                }
              }]
            }
        """.trimIndent()
        val snake = """
            {
              "candidates": [{
                "content": {
                  "parts": [
                    {"audio_transcription":{"text":"Birinci hissə"}},
                    {"audio_transcription":{"text":"İkinci hissə"}}
                  ]
                }
              }]
            }
        """.trimIndent()

        assertEquals("Salam API dünyası", TranscriptExtractor.fromGenerateContent(camel))
        assertEquals("Birinci hissə\nİkinci hissə", TranscriptExtractor.fromGenerateContent(snake))
    }

    @Test
    fun joinsTextPartsAndTrimsMatchingOuterQuotes() {
        val response = """
            {
              "candidates": [{
                "content": {
                  "parts": [{"text":"\"Salam "},{"text":"dünya\""}]
                }
              }]
            }
        """.trimIndent()

        assertEquals("Salam dünya", TranscriptExtractor.fromGenerateContent(response))
    }

    @Test
    fun returnsEmptyTextForMissingCandidate() {
        assertEquals("", TranscriptExtractor.fromGenerateContent("{}"))
    }
}
