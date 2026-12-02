package az.fadayat.voicetyping.domain

data class MonthlyUsageStats(
    val yearMonth: String,
    val liveAudioMs: Long = 0L,
    val batchAudioMs: Long = 0L,
    val requestCount: Int = 0,
) {
    val totalAudioMs: Long
        get() = liveAudioMs + batchAudioMs

    val totalMinutes: Double
        get() = totalAudioMs.toDouble() / MS_PER_MINUTE

    val estimatedCostUsd: Double
        get() = (liveAudioMs.toDouble() / MS_PER_MINUTE) * LIVE_USD_PER_MINUTE +
            (batchAudioMs.toDouble() / MS_PER_MINUTE) * BATCH_USD_PER_MINUTE

    companion object {
        const val LIVE_USD_PER_MINUTE = 0.009
        const val BATCH_USD_PER_MINUTE = 0.005
        private const val MS_PER_MINUTE = 60_000.0
    }
}

interface UsageStatsRepository {
    fun getCurrentMonth(): MonthlyUsageStats

    fun recordTranscription(route: TranscriptionResult.Route, audioDurationMs: Long)

    fun resetCurrentMonth()
}
