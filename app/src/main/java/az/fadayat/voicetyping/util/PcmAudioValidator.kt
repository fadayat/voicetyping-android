package az.fadayat.voicetyping.util

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.sqrt

object PcmAudioValidator {
    private const val SAMPLE_RATE = 16_000
    private const val BYTES_PER_SAMPLE = 2
    private const val MIN_DURATION_MS = 250L
    private const val WINDOW_SAMPLES = 1_600 // 100 ms at 16 kHz
    private const val STEP_SAMPLES = 800 // 50 ms step
    private const val MIN_PEAK = 96
    private const val MIN_WINDOW_RMS = 22.0
    private const val LOG_COMPRESSION_FACTOR = 32.0
    private val LOG_COMPRESSION_DENOMINATOR = ln(1.0 + LOG_COMPRESSION_FACTOR)

    enum class Result {
        VALID,
        TOO_SHORT,
        SILENCE,
    }

    fun validate(pcm: ByteArray): Result {
        val durationMs = pcm.size.toLong() * 1_000L / (SAMPLE_RATE * BYTES_PER_SAMPLE)
        if (durationMs < MIN_DURATION_MS) return Result.TOO_SHORT

        val totalSamples = pcm.size / BYTES_PER_SAMPLE
        if (totalSamples == 0) return Result.SILENCE

        var peak = 0
        for (sampleIndex in 0 until totalSamples) {
            val absolute = abs(sampleAt(pcm, sampleIndex))
            if (absolute > peak) peak = absolute
        }
        if (peak < MIN_PEAK) return Result.SILENCE

        var maxWindowRms = 0.0
        var start = 0
        while (start < totalSamples) {
            val end = minOf(totalSamples, start + WINDOW_SAMPLES)
            val rms = windowRms(pcm, start, end)
            if (rms > maxWindowRms) maxWindowRms = rms
            if (end == totalSamples) break
            start += STEP_SAMPLES
        }
        val tailStart = maxOf(0, totalSamples - WINDOW_SAMPLES)
        if (tailStart > 0) {
            val tailRms = windowRms(pcm, tailStart, totalSamples)
            if (tailRms > maxWindowRms) maxWindowRms = tailRms
        }

        return if (maxWindowRms >= MIN_WINDOW_RMS) Result.VALID else Result.SILENCE
    }

    /**
     * Fast single-chunk check for voice energy above silence thresholds.
     */
    fun hasVoiceActivity(pcm: ByteArray): Boolean {
        val totalSamples = pcm.size / BYTES_PER_SAMPLE
        if (totalSamples == 0) return false
        var peak = 0
        var sumSquares = 0.0
        for (index in 0 until totalSamples) {
            val sample = sampleAt(pcm, index)
            val absolute = abs(sample)
            if (absolute > peak) peak = absolute
            sumSquares += sample.toDouble() * sample.toDouble()
        }
        val rms = sqrt(sumSquares / totalSamples)
        return peak >= MIN_PEAK && rms >= MIN_WINDOW_RMS
    }

    /**
     * Perceptually compressed normalized audio level in [0f, 1f] for UI waveform rendering.
     */
    fun computeNormalizedLevel(pcm: ByteArray): Float {
        val totalSamples = pcm.size / BYTES_PER_SAMPLE
        if (totalSamples == 0) return 0f
        val rmsNormalized = (windowRms(pcm, 0, totalSamples) / 32_768.0).coerceIn(0.0, 1.0)
        return (ln(1.0 + LOG_COMPRESSION_FACTOR * rmsNormalized) / LOG_COMPRESSION_DENOMINATOR)
            .toFloat()
            .coerceIn(0f, 1f)
    }

    private fun windowRms(pcm: ByteArray, startSample: Int, endSample: Int): Double {
        val count = endSample - startSample
        if (count <= 0) return 0.0
        var sumSquares = 0.0
        for (index in startSample until endSample) {
            val sample = sampleAt(pcm, index).toDouble()
            sumSquares += sample * sample
        }
        return sqrt(sumSquares / count)
    }

    private fun sampleAt(pcm: ByteArray, sampleIndex: Int): Int {
        val byteIndex = sampleIndex * 2
        return ((pcm[byteIndex + 1].toInt() shl 8) or (pcm[byteIndex].toInt() and 0xff))
            .toShort()
            .toInt()
    }
}
