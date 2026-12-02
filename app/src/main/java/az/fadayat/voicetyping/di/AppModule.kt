package az.fadayat.voicetyping.di

import android.os.SystemClock
import az.fadayat.voicetyping.data.AudioCaptureSource
import az.fadayat.voicetyping.data.GeminiTranscriptionRepository
import az.fadayat.voicetyping.data.PcmAudioSource
import az.fadayat.voicetyping.data.SharedPreferencesTranscriptionSettingsRepository
import az.fadayat.voicetyping.data.SharedPreferencesUsageStatsRepository
import az.fadayat.voicetyping.domain.ElapsedClock
import az.fadayat.voicetyping.domain.TranscriptionRepository
import az.fadayat.voicetyping.domain.TranscriptionSettingsRepository
import az.fadayat.voicetyping.domain.UsageStatsRepository
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import java.util.concurrent.TimeUnit
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import okhttp3.OkHttpClient

@Module
@InstallIn(SingletonComponent::class)
abstract class RepositoryModule {
    @Binds
    @Singleton
    abstract fun bindTranscriptionRepository(
        implementation: GeminiTranscriptionRepository,
    ): TranscriptionRepository

    @Binds
    @Singleton
    abstract fun bindTranscriptionSettingsRepository(
        implementation: SharedPreferencesTranscriptionSettingsRepository,
    ): TranscriptionSettingsRepository

    @Binds
    @Singleton
    abstract fun bindAudioCaptureSource(
        implementation: PcmAudioSource,
    ): AudioCaptureSource

    @Binds
    @Singleton
    abstract fun bindUsageStatsRepository(
        implementation: SharedPreferencesUsageStatsRepository,
    ): UsageStatsRepository
}

@Module
@InstallIn(SingletonComponent::class)
object PlatformModule {
    @Provides
    @IoDispatcher
    fun provideIoDispatcher(): CoroutineDispatcher = Dispatchers.IO

    @Provides
    @MainDispatcher
    fun provideMainDispatcher(): CoroutineDispatcher = Dispatchers.Main.immediate

    @Provides
    @Singleton
    fun provideElapsedClock(): ElapsedClock = ElapsedClock(SystemClock::elapsedRealtime)

    @Provides
    @Singleton
    fun provideOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(15, TimeUnit.SECONDS)
        .build()
}
