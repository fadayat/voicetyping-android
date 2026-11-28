package az.fadayat.voicetyping.domain

fun interface ElapsedClock {
    fun elapsedRealtimeMs(): Long
}
