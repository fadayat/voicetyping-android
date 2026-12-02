package az.fadayat.voicetyping.data

import android.content.Context
import android.content.SharedPreferences
import az.fadayat.voicetyping.domain.MonthlyUsageStats
import az.fadayat.voicetyping.domain.TranscriptionResult
import az.fadayat.voicetyping.domain.UsageStatsRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import java.time.YearMonth
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SharedPreferencesUsageStatsRepository internal constructor(
    private val preferences: SharedPreferences,
    private val currentYearMonth: () -> String = { YearMonth.now().toString() },
) : UsageStatsRepository {
    @Inject
    constructor(@ApplicationContext context: Context) : this(
        preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE),
    )

    private val lock = Any()

    override fun getCurrentMonth(): MonthlyUsageStats = synchronized(lock) {
        readUnlocked()
    }

    override fun recordTranscription(route: TranscriptionResult.Route, audioDurationMs: Long) {
        if (audioDurationMs <= 0L) return
        synchronized(lock) {
            val current = readUnlocked()
            val addedLive = if (route == TranscriptionResult.Route.LIVE) audioDurationMs else 0L
            val addedBatch = if (route != TranscriptionResult.Route.LIVE) audioDurationMs else 0L
            val nextLive = current.liveAudioMs + addedLive
            val nextBatch = current.batchAudioMs + addedBatch
            val nextCount = current.requestCount + 1
            preferences.edit()
                .putString(YEAR_MONTH, current.yearMonth)
                .putLong(LIVE_AUDIO_MS, nextLive)
                .putLong(BATCH_AUDIO_MS, nextBatch)
                .putInt(REQUEST_COUNT, nextCount)
                .apply()
        }
    }

    override fun resetCurrentMonth() {
        synchronized(lock) {
            resetUnlocked(currentYearMonth())
        }
    }

    private fun readUnlocked(): MonthlyUsageStats {
        val activeMonth = currentYearMonth()
        val storedMonth = preferences.getString(YEAR_MONTH, null)
        if (storedMonth != activeMonth) {
            resetUnlocked(activeMonth)
            return MonthlyUsageStats(yearMonth = activeMonth)
        }
        return MonthlyUsageStats(
            yearMonth = activeMonth,
            liveAudioMs = preferences.getLong(LIVE_AUDIO_MS, 0L).coerceAtLeast(0L),
            batchAudioMs = preferences.getLong(BATCH_AUDIO_MS, 0L).coerceAtLeast(0L),
            requestCount = preferences.getInt(REQUEST_COUNT, 0).coerceAtLeast(0),
        )
    }

    private fun resetUnlocked(month: String) {
        preferences.edit()
            .putString(YEAR_MONTH, month)
            .putLong(LIVE_AUDIO_MS, 0L)
            .putLong(BATCH_AUDIO_MS, 0L)
            .putInt(REQUEST_COUNT, 0)
            .apply()
    }

    companion object {
        private const val PREFERENCES = "usage_stats"
        private const val YEAR_MONTH = "year_month"
        private const val LIVE_AUDIO_MS = "live_audio_ms"
        private const val BATCH_AUDIO_MS = "batch_audio_ms"
        private const val REQUEST_COUNT = "request_count"
    }
}
