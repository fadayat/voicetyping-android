package az.fadayat.voicetyping.domain

import org.junit.Assert.assertEquals
import org.junit.Test

class MonthlyUsageStatsTest {
    @Test
    fun calculatesMinutesAndEstimatedCostAcrossLiveAndBatch() {
        val liveOnly = MonthlyUsageStats(
            yearMonth = "2026-12",
            liveAudioMs = 60_000L,
            batchAudioMs = 0L,
            requestCount = 1,
        )
        assertEquals(60_000L, liveOnly.totalAudioMs)
        assertEquals(1.0, liveOnly.totalMinutes, 1e-6)
        assertEquals(0.009, liveOnly.estimatedCostUsd, 1e-6)

        val batchOnly = MonthlyUsageStats(
            yearMonth = "2026-12",
            liveAudioMs = 0L,
            batchAudioMs = 120_000L,
            requestCount = 2,
        )
        assertEquals(2.0, batchOnly.totalMinutes, 1e-6)
        assertEquals(0.010, batchOnly.estimatedCostUsd, 1e-6)

        val mixed = MonthlyUsageStats(
            yearMonth = "2026-12",
            liveAudioMs = 90_000L,
            batchAudioMs = 30_000L,
            requestCount = 3,
        )
        assertEquals(120_000L, mixed.totalAudioMs)
        assertEquals(2.0, mixed.totalMinutes, 1e-6)
        assertEquals(1.5 * 0.009 + 0.5 * 0.005, mixed.estimatedCostUsd, 1e-6)
    }
}
