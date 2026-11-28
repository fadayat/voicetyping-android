package az.fadayat.voicetyping.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LivePreviewTailFitterTest {
    @Test
    fun shortTextFitsWithoutEllipsis() {
        val text = "Deməli, belə bir çətinlik var."
        val fitted = LivePreviewTailFitter.fitTail(text) { candidate ->
            wrapLineStarts(candidate, maxCharsPerLine = 42)
        }
        assertEquals(text, fitted)
        assertFalse(fitted.startsWith("…"))
    }

    @Test
    fun longDictationAlwaysShowsLastTwoLinesIncludingNewestWords() {
        val text = "Deməli, belə bir çətinlik var. Okey, görə bilirəm. Əladır, həqiqətən. " +
            "Sadəcə bir məsələ var ki, Okey, olur. Əladır. " +
            "Burada üçüncü sətirdən sonra mən heç nə görə bilmirəm və sonra yeni sözlər gəlir"
        val fitted = LivePreviewTailFitter.fitTail(text, maxLines = 2) { candidate ->
            wrapLineStarts(candidate, maxCharsPerLine = 42)
        }

        val lines = wrapLineStarts(fitted, maxCharsPerLine = 42)
        assertTrue("Expected at most 2 lines, got ${lines.size}: $fitted", lines.size <= 2)
        assertTrue("Expected leading ellipsis prefix, got: $fitted", fitted.startsWith("… "))
        assertTrue("Newest trailing words must remain visible: $fitted", fitted.endsWith("yeni sözlər gəlir"))
        assertFalse("Oldest first sentence should scroll off: $fitted", fitted.contains("çətinlik var"))
    }

    @Test
    fun dropsOldestWordWhenEllipsisPrefixPushesTailOntoThirdLine() {
        // With width=20, last 2 raw lines without prefix would be:
        // "dördüncü beşinci" (16) + "altıncı yeddinci" (16)
        // Prefixing "… " makes line 1 "… dördüncü beşinci" (18), let's ensure tight fit where prefix pushes overflow:
        // "alpha bravo charlie" -> lines at width=14:
        // line 0: "one two three" (13)
        // line 1: "four five six" (13)
        // line 2: "seven eight" (11)
        // Raw tail (lines 1..2): "four five six seven eight" -> width=14 puts "four five six" (13), "seven eight" (11)
        // Adding "… " gives "… four five" (11) / "six seven" (9) / "eight" (5) -> 3 lines!
        // Dropping "four" gives "… five six" (10) / "seven eight" (11) -> 2 lines!
        val text = "one two three four five six seven eight"
        val fitted = LivePreviewTailFitter.fitTail(text, maxLines = 2) { candidate ->
            wrapLineStarts(candidate, maxCharsPerLine = 14)
        }

        val lines = wrapLineStarts(fitted, maxCharsPerLine = 14)
        assertTrue("Expected <= 2 lines after prefix adjustment, got ${lines.size}: $fitted", lines.size <= 2)
        assertEquals("… five six seven eight", fitted)
    }

    @Test
    fun collapsesSmartModeNewlinesAndBlankLines() {
        val smartText = "Birinci paraqraf bitdi.\n\nİkinci paraqraf başladı.\nÜçüncü sətir sonuncu sözlərdir."
        val fitted = LivePreviewTailFitter.fitTail(smartText, maxLines = 2) { candidate ->
            wrapLineStarts(candidate, maxCharsPerLine = 34)
        }

        assertFalse(fitted.contains('\n'))
        assertTrue(wrapLineStarts(fitted, maxCharsPerLine = 34).size <= 2)
        assertTrue(fitted.endsWith("sonuncu sözlərdir."))
    }

    @Test
    fun longMultiMinuteTextUsesSuffixWindowAndKeepsTrailingWordsInTwoLines() {
        val prefix = (1..80).joinToString(" ") { "söz$it" }
        val suffix = "burada ən son cümlə tam görünür"
        val full = "$prefix $suffix"
        assertTrue(full.length > 360)

        val fitted = LivePreviewTailFitter.fitTail(full, maxLines = 2) { candidate ->
            wrapLineStarts(candidate, maxCharsPerLine = 36)
        }

        assertTrue(fitted.startsWith("… "))
        assertTrue(wrapLineStarts(fitted, maxCharsPerLine = 36).size <= 2)
        assertTrue(fitted.endsWith(suffix))
    }

    @Test
    fun singleLongUnbrokenTokenTrimsFromLeftToKeepTrailingEnd() {
        val longToken = "a".repeat(25) + "END123"
        val fitted = LivePreviewTailFitter.fitTail(longToken, maxLines = 2) { candidate ->
            wrapLineStarts(candidate, maxCharsPerLine = 10)
        }

        assertTrue(wrapLineStarts(fitted, maxCharsPerLine = 10).size <= 2)
        assertTrue(fitted.startsWith("…"))
        assertTrue("Trailing suffix of long token must stay visible: $fitted", fitted.endsWith("END123"))
    }

    @Test
    fun fallbackTailPreservesShortTextAndWordAlignsLongText() {
        val short = "Salam dünya"
        assertEquals(short, LivePreviewTailFitter.fallbackTail(short, maxChars = 96))

        val long = (1..30).joinToString(" ") { "kelime$it" }
        val fallback = LivePreviewTailFitter.fallbackTail(long, maxChars = 48)
        assertTrue(fallback.startsWith("… "))
        assertTrue(fallback.length <= 48)
        assertTrue(fallback.endsWith("kelime30"))
    }

    private fun wrapLineStarts(text: String, maxCharsPerLine: Int): IntArray {
        if (text.isEmpty()) return IntArray(0)
        val starts = mutableListOf<Int>()
        var index = 0
        var currentLineStart = 0
        var currentLineLen = 0
        var hasLine = false

        while (index < text.length) {
            while (index < text.length && text[index] == ' ') index++
            if (index >= text.length) break
            val wordStart = index
            while (index < text.length && text[index] != ' ') index++
            var wordLen = index - wordStart

            if (!hasLine) {
                starts += wordStart
                hasLine = true
                currentLineStart = wordStart
                currentLineLen = wordLen
                if (wordLen > maxCharsPerLine) {
                    var offset = wordStart + maxCharsPerLine
                    while (offset < wordStart + wordLen) {
                        starts += offset
                        offset += maxCharsPerLine
                    }
                    currentLineLen = (wordStart + wordLen - (offset - maxCharsPerLine))
                }
            } else if (currentLineLen + 1 + wordLen <= maxCharsPerLine) {
                currentLineLen += 1 + wordLen
            } else {
                starts += wordStart
                currentLineStart = wordStart
                currentLineLen = wordLen
                if (wordLen > maxCharsPerLine) {
                    var offset = wordStart + maxCharsPerLine
                    while (offset < wordStart + wordLen) {
                        starts += offset
                        offset += maxCharsPerLine
                    }
                    currentLineLen = (wordStart + wordLen - (offset - maxCharsPerLine))
                }
            }
        }
        return if (starts.isEmpty()) intArrayOf(currentLineStart) else starts.toIntArray()
    }
}
