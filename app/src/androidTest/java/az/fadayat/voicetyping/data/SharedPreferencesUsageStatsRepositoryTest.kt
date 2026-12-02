package az.fadayat.voicetyping.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import az.fadayat.voicetyping.domain.TranscriptionResult
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SharedPreferencesUsageStatsRepositoryTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val preferences = context.getSharedPreferences("usage_stats_test", Context.MODE_PRIVATE)
    private var activeMonth = "2026-12"
    private lateinit var repository: SharedPreferencesUsageStatsRepository

    @Before
    fun setUp() {
        preferences.edit().clear().commit()
        activeMonth = "2026-12"
        repository = SharedPreferencesUsageStatsRepository(
            preferences = preferences,
            currentYearMonth = { activeMonth },
        )
    }

    @After
    fun tearDown() {
        preferences.edit().clear().commit()
    }

    @Test
    fun recordsLiveAndBatchDurationsRollsOverOnNewMonthAndResetsCleanly() {
        repository.recordTranscription(TranscriptionResult.Route.LIVE, 60_000L)
        repository.recordTranscription(TranscriptionResult.Route.BATCH_TRANSCRIBE, 30_000L)
        repository.recordTranscription(TranscriptionResult.Route.BATCH_FLASH, 30_000L)

        val stats = repository.getCurrentMonth()
        assertEquals("2026-12", stats.yearMonth)
        assertEquals(60_000L, stats.liveAudioMs)
        assertEquals(60_000L, stats.batchAudioMs)
        assertEquals(2.0, stats.totalMinutes, 1e-6)
        assertEquals(3, stats.requestCount)
        assertEquals(0.014, stats.estimatedCostUsd, 1e-6)

        // New month triggers automatic rollover reset
        activeMonth = "2027-01"
        val rolledOver = repository.getCurrentMonth()
        assertEquals("2027-01", rolledOver.yearMonth)
        assertEquals(0L, rolledOver.totalAudioMs)
        assertEquals(0, rolledOver.requestCount)

        // Manual reset clears current month counters
        repository.recordTranscription(TranscriptionResult.Route.LIVE, 15_000L)
        assertEquals(1, repository.getCurrentMonth().requestCount)
        repository.resetCurrentMonth()
        val afterReset = repository.getCurrentMonth()
        assertEquals("2027-01", afterReset.yearMonth)
        assertEquals(0L, afterReset.totalAudioMs)
        assertEquals(0, afterReset.requestCount)
    }
}
