package az.fadayat.voicetyping.data

import org.json.JSONArray
import org.json.JSONObject

internal object TranscriptExtractor {
    fun fromInteraction(raw: String): String {
        val root = JSONObject(raw)
        root.optString("output_text")
            .takeIf(String::isNotBlank)
            ?.let { return it.trim() }

        val directOutputs = root.optJSONArray("outputs")
        if (directOutputs != null) {
            extractTextBlocks(directOutputs).takeIf(String::isNotBlank)?.let { return it }
        }

        val steps = root.optJSONArray("steps") ?: return ""
        return buildString {
            for (stepIndex in 0 until steps.length()) {
                val content = steps.optJSONObject(stepIndex)?.optJSONArray("content") ?: continue
                append(extractTextBlocks(content))
            }
        }.trim()
    }

    fun fromGenerateContent(raw: String): String {
        val root = JSONObject(raw)
        val candidates = root.optJSONArray("candidates") ?: return ""
        val parts = candidates.optJSONObject(0)
            ?.optJSONObject("content")
            ?.optJSONArray("parts")
            ?: return ""

        val audioTranscriptions = mutableListOf<String>()
        val textParts = StringBuilder()

        for (index in 0 until parts.length()) {
            val part = parts.optJSONObject(index) ?: continue
            val audioObj = part.optJSONObject("audioTranscription")
                ?: part.optJSONObject("audio_transcription")
            val transcriptionText = audioObj?.optString("text").orEmpty().trim()
            if (transcriptionText.isNotEmpty()) {
                audioTranscriptions += transcriptionText
            }
            val partText = part.optString("text", "")
            if (partText.isNotEmpty()) {
                textParts.append(partText)
            }
        }

        val rawResult = if (audioTranscriptions.isNotEmpty()) {
            audioTranscriptions.joinToString("\n").trim()
        } else {
            textParts.toString().trim()
        }
        return stripMatchingOuterQuotes(rawResult)
    }

    private fun stripMatchingOuterQuotes(value: String): String {
        if (value.length < 2) return value
        val first = value.first()
        val last = value.last()
        val matches = (first == '"' && last == '"') ||
            (first == '\'' && last == '\'') ||
            (first == '“' && last == '”') ||
            (first == '«' && last == '»')
        return if (matches) value.substring(1, value.length - 1).trim() else value
    }

    private fun extractTextBlocks(blocks: JSONArray): String = buildString {
        for (index in 0 until blocks.length()) {
            val block = blocks.optJSONObject(index) ?: continue
            if (block.optString("type") == "text") append(block.optString("text"))
        }
    }.trim()
}
