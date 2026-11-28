package az.fadayat.voicetyping.data

import org.json.JSONObject

internal object LiveMessageParser {
    sealed interface Event {
        data object SetupComplete : Event
        data class InterimTranscript(val text: String) : Event
        data class FinalTranscript(val text: String, val finished: Boolean) : Event
        data object TurnComplete : Event
        data class Error(val code: Int?, val message: String) : Event
        data object Ignore : Event
    }

    fun parse(raw: String): List<Event> {
        val root = JSONObject(raw)
        if (root.has("setupComplete") || root.has("setup_complete")) {
            return listOf(Event.SetupComplete)
        }
        root.optJSONObject("error")?.let { error ->
            val code = if (error.has("code")) error.optInt("code").takeIf { it > 0 } else null
            return listOf(Event.Error(code, error.optString("message", "Live API error")))
        }
        val content = root.optJSONObject("serverContent")
            ?: root.optJSONObject("server_content")
            ?: return listOf(Event.Ignore)

        val events = mutableListOf<Event>()

        val interimObj = content.optJSONObject("interimInputTranscription")
            ?: content.optJSONObject("interim_input_transcription")
        interimObj?.optString("text")
            ?.takeIf(String::isNotEmpty)
            ?.let { events += Event.InterimTranscript(it) }

        val finalObj = content.optJSONObject("inputTranscription")
            ?: content.optJSONObject("input_transcription")
        if (finalObj != null) {
            val text = finalObj.optString("text", "")
            val finished = finalObj.optBoolean("finished", false)
            if (text.isNotEmpty() || finished) {
                events += Event.FinalTranscript(text, finished)
            }
        }

        if (content.optBoolean("turnComplete") ||
            content.optBoolean("turn_complete") ||
            content.optBoolean("generationComplete") ||
            content.optBoolean("generation_complete")
        ) {
            events += Event.TurnComplete
        }
        return events.ifEmpty { listOf(Event.Ignore) }
    }
}
