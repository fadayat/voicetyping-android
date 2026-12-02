package az.fadayat.voicetyping.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceImeSwitchFallbackTest {
    @Test
    fun returnsTrueWithoutCallingNextOrPickerWhenPreviousSucceeds() {
        var nextCalls = 0
        var pickerCalls = 0

        val switched = performImeSwitchFallback(
            switchToPrevious = { true },
            switchToNext = {
                nextCalls += 1
                true
            },
            showPicker = { pickerCalls += 1 },
        )

        assertTrue(switched)
        assertEquals(0, nextCalls)
        assertEquals(0, pickerCalls)
    }

    @Test
    fun fallsBackToNextInputMethodBeforePickerWhenPreviousFails() {
        var previousCalls = 0
        var nextCalls = 0
        var pickerCalls = 0

        val switched = performImeSwitchFallback(
            switchToPrevious = {
                previousCalls += 1
                false
            },
            switchToNext = {
                nextCalls += 1
                true
            },
            showPicker = { pickerCalls += 1 },
        )

        assertTrue(switched)
        assertEquals(1, previousCalls)
        assertEquals(1, nextCalls)
        assertEquals(0, pickerCalls)
    }

    @Test
    fun opensPickerOnlyWhenBothPreviousAndNextFail() {
        var previousCalls = 0
        var nextCalls = 0
        var pickerCalls = 0

        val switched = performImeSwitchFallback(
            switchToPrevious = {
                previousCalls += 1
                false
            },
            switchToNext = {
                nextCalls += 1
                false
            },
            showPicker = { pickerCalls += 1 },
        )

        assertFalse(switched)
        assertEquals(1, previousCalls)
        assertEquals(1, nextCalls)
        assertEquals(1, pickerCalls)
    }
}
