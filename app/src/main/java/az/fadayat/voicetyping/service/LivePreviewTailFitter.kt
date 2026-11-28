package az.fadayat.voicetyping.service

internal object LivePreviewTailFitter {
    const val DEFAULT_MAX_LINES = 2
    private const val ELLIPSIS_PREFIX = "… "
    private const val TIGHT_ELLIPSIS = "…"
    private const val MAX_WINDOW_CHARS = 360
    private const val FALLBACK_TAIL_CHARS = 96
    private val WHITESPACE_REGEX = Regex("\\s+")

    fun fitTail(
        rawText: String,
        maxLines: Int = DEFAULT_MAX_LINES,
        measureLineStarts: (String) -> IntArray,
    ): String {
        val collapsed = rawText.replace(WHITESPACE_REGEX, " ").trim()
        if (collapsed.isEmpty() || maxLines <= 0) return ""

        val (window, wasPreTrimmed) = takeSuffixWindow(collapsed, MAX_WINDOW_CHARS)
        val lineStarts = measureLineStarts(window)
        if (lineStarts.size <= maxLines) {
            return if (!wasPreTrimmed) {
                window
            } else {
                fitWithPrefix(window, maxLines, measureLineStarts)
            }
        }

        val tailStart = lineStarts[lineStarts.size - maxLines].coerceIn(0, window.length)
        val rawTail = window.substring(tailStart).trimStart()
        return fitWithPrefix(rawTail, maxLines, measureLineStarts)
    }

    fun fallbackTail(rawText: String, maxChars: Int = FALLBACK_TAIL_CHARS): String {
        val collapsed = rawText.replace(WHITESPACE_REGEX, " ").trim()
        if (collapsed.isEmpty() || maxChars <= 0) return ""
        if (collapsed.length <= maxChars) return collapsed

        val budget = (maxChars - ELLIPSIS_PREFIX.length).coerceAtLeast(1)
        val (tail, _) = takeSuffixWindow(collapsed, budget)
        return ELLIPSIS_PREFIX + tail
    }

    private fun takeSuffixWindow(collapsed: String, maxChars: Int): Pair<String, Boolean> {
        if (collapsed.length <= maxChars) return collapsed to false
        val start = collapsed.length - maxChars
        val nextSpace = collapsed.indexOf(' ', startIndex = start)
        val windowStart = if (nextSpace in start until collapsed.length - 1) {
            nextSpace + 1
        } else {
            start
        }
        return collapsed.substring(windowStart) to true
    }

    private fun fitWithPrefix(
        tail: String,
        maxLines: Int,
        measureLineStarts: (String) -> IntArray,
    ): String {
        var current = tail.trimStart()
        while (current.isNotEmpty()) {
            val candidate = ELLIPSIS_PREFIX + current
            if (measureLineStarts(candidate).size <= maxLines) {
                return candidate
            }
            val nextSpace = current.indexOf(' ')
            if (nextSpace < 0) {
                return trimSingleTokenFromLeft(current, maxLines, measureLineStarts)
            }
            current = current.substring(nextSpace + 1).trimStart()
        }
        return ""
    }

    private fun trimSingleTokenFromLeft(
        token: String,
        maxLines: Int,
        measureLineStarts: (String) -> IntArray,
    ): String {
        var low = 1
        var high = token.length
        var best = TIGHT_ELLIPSIS
        while (low <= high) {
            val mid = (low + high) ushr 1
            val candidate = TIGHT_ELLIPSIS + token.substring(mid)
            if (measureLineStarts(candidate).size <= maxLines) {
                best = candidate
                high = mid - 1
            } else {
                low = mid + 1
            }
        }
        return best
    }
}
