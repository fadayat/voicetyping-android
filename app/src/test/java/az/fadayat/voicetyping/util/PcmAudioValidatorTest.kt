package az.fadayat.voicetyping.util

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PcmAudioValidatorTest {
    @Test
    fun rejectsAudioShorterThanQuarterSecond() {
        assertEquals(
            PcmAudioValidator.Result.TOO_SHORT,
            PcmAudioValidator.validate(ByteArray(7_998)),
        )
    }

    @Test
    fun rejectsDigitalSilence() {
        assertEquals(
            PcmAudioValidator.Result.SILENCE,
            PcmAudioValidator.validate(ByteArray(16_000)),
        )
    }

    @Test
    fun acceptsQuietVoicedPcm() {
        val pcm = sineWavePcm(sampleCount = 8_000, amplitude = 120)
        assertEquals(PcmAudioValidator.Result.VALID, PcmAudioValidator.validate(pcm))
    }

    @Test
    fun acceptsShortSpeechSurroundedByLongSilence() {
        val leadingSilence = ByteArray(16_000 * 2 * 2) // 2s silence
        val spokenBurst = sineWavePcm(sampleCount = 4_800, amplitude = 300) // 300ms quiet speech
        val trailingSilence = ByteArray(16_000 * 2) // 1s silence
        val combined = leadingSilence + spokenBurst + trailingSilence

        assertEquals(PcmAudioValidator.Result.VALID, PcmAudioValidator.validate(combined))
    }

    @Test
    fun computesBoundedPerceptualAudioLevel() {
        assertEquals(0f, PcmAudioValidator.computeNormalizedLevel(ByteArray(1_600)))
        val level = PcmAudioValidator.computeNormalizedLevel(sineWavePcm(sampleCount = 800, amplitude = 1_500))
        assertTrue(level in 0.05f..1.0f)
    }

    private fun sineWavePcm(sampleCount: Int, amplitude: Int): ByteArray {
        val samples = ShortArray(sampleCount) { index ->
            (sin(index / 10.0) * amplitude).toInt().toShort()
        }
        return ByteBuffer.allocate(samples.size * 2)
            .order(ByteOrder.LITTLE_ENDIAN)
            .apply { samples.forEach(::putShort) }
            .array()
    }
}
