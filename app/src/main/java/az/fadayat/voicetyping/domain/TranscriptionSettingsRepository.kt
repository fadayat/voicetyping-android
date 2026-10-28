package az.fadayat.voicetyping.domain

interface TranscriptionSettingsRepository {
    fun get(): TranscriptionConfig
    fun save(config: TranscriptionConfig)
}
