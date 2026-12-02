package az.fadayat.voicetyping.data

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import az.fadayat.voicetyping.di.IoDispatcher
import az.fadayat.voicetyping.util.PcmAudioValidator
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class AudioChunk(
    val pcm: ByteArray,
    val level: Float,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AudioChunk) return false
        return level == other.level && pcm.contentEquals(other.pcm)
    }

    override fun hashCode(): Int = 31 * pcm.contentHashCode() + level.hashCode()
}

enum class CaptureEndReason {
    USER_STOPPED,
    MAX_DURATION_REACHED,
    CANCELLED,
    ERROR,
}

interface AudioCaptureHandle {
    val chunks: Flow<AudioChunk>

    fun requestStop(drainTailMs: Long = DEFAULT_TAIL_DRAIN_MS)

    fun cancelImmediately()

    companion object {
        const val DEFAULT_TAIL_DRAIN_MS = 120L
    }
}

interface AudioCaptureSource {
    fun createSession(
        preferBluetoothMic: Boolean = false,
        onStarted: () -> Unit = {},
        onCaptureEnded: (CaptureEndReason) -> Unit = {},
    ): AudioCaptureHandle
}

@Singleton
class PcmAudioSource @Inject constructor(
    @ApplicationContext private val context: Context,
    @IoDispatcher private val audioDispatcher: CoroutineDispatcher,
) : AudioCaptureSource {
    /**
     * Serializes hardware microphone ownership so rapid stop -> restart always waits
     * for the previous AudioRecord instance to stop and release cleanly on audioDispatcher.
     */
    private val captureMutex = Mutex()

    override fun createSession(
        preferBluetoothMic: Boolean,
        onStarted: () -> Unit,
        onCaptureEnded: (CaptureEndReason) -> Unit,
    ): AudioCaptureHandle = SessionHandle(preferBluetoothMic, onStarted, onCaptureEnded)

    private inner class SessionHandle(
        private val preferBluetoothMic: Boolean,
        private val onStarted: () -> Unit,
        private val onCaptureEnded: (CaptureEndReason) -> Unit,
    ) : AudioCaptureHandle {
        private val stopRequested = AtomicBoolean(false)
        private val stopDeadlineNanos = AtomicLong(0L)
        private val cancelledImmediately = AtomicBoolean(false)

        override val chunks: Flow<AudioChunk> = flow {
            var endReason = CaptureEndReason.CANCELLED
            captureMutex.withLock {
                if (cancelledImmediately.get()) {
                    endReason = CaptureEndReason.CANCELLED
                    onCaptureEnded(endReason)
                    return@flow
                }
                currentCoroutineContext().ensureActive()

                if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
                    PackageManager.PERMISSION_GRANTED
                ) {
                    endReason = CaptureEndReason.ERROR
                    onCaptureEnded(endReason)
                    throw SecurityException("Microphone permission is not granted")
                }

                val minimum = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL, ENCODING)
                if (minimum <= 0) {
                    endReason = CaptureEndReason.ERROR
                    onCaptureEnded(endReason)
                    error("Audio input is unavailable")
                }

                val audioManager = context.getSystemService(AudioManager::class.java)
                val focusRequest = requestAudioFocus(audioManager)
                val btRoute = acquireBluetoothMicRoute(audioManager, preferBluetoothMic)
                var recorder: AudioRecord? = null
                var noiseSuppressor: NoiseSuppressor? = null
                var agc: AutomaticGainControl? = null
                var totalBytes = 0
                var maxDurationReached = false
                var caughtError: Throwable? = null

                try {
                    val bufferSize = maxOf(minimum * 2, CHUNK_BYTES * 8)
                    val activeRecorder = createRecorder(bufferSize, btRoute)
                    recorder = activeRecorder
                    noiseSuppressor = attachNoiseSuppressor(activeRecorder.audioSessionId)
                    agc = attachAutomaticGainControl(activeRecorder.audioSessionId)

                    activeRecorder.startRecording()
                    check(activeRecorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        "Microphone did not start"
                    }

                    if (cancelledImmediately.get()) {
                        endReason = CaptureEndReason.CANCELLED
                        return@flow
                    }
                    currentCoroutineContext().ensureActive()
                    onStarted()

                    while (!cancelledImmediately.get()) {
                        currentCoroutineContext().ensureActive()
                        if (stopRequested.get() && System.nanoTime() >= stopDeadlineNanos.get()) {
                            endReason = CaptureEndReason.USER_STOPPED
                            break
                        }
                        if (totalBytes >= MAX_RECORDING_BYTES) {
                            maxDurationReached = true
                            endReason = CaptureEndReason.MAX_DURATION_REACHED
                            break
                        }

                        val toRead = minOf(CHUNK_BYTES, MAX_RECORDING_BYTES - totalBytes)
                        val buffer = ByteArray(toRead)
                        val read = activeRecorder.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                        when {
                            read > 0 -> {
                                totalBytes += read
                                val payload = if (read == buffer.size) buffer else buffer.copyOf(read)
                                emit(
                                    AudioChunk(
                                        pcm = payload,
                                        level = PcmAudioValidator.computeNormalizedLevel(payload),
                                    ),
                                )
                            }
                            read == AudioRecord.ERROR_DEAD_OBJECT -> error("Microphone disconnected")
                            read < 0 && !cancelledImmediately.get() && !stopRequested.get() -> {
                                error("Microphone read failed: $read")
                            }
                        }
                    }

                    if (cancelledImmediately.get()) {
                        endReason = CaptureEndReason.CANCELLED
                    } else if (maxDurationReached) {
                        endReason = CaptureEndReason.MAX_DURATION_REACHED
                    } else if (stopRequested.get()) {
                        endReason = CaptureEndReason.USER_STOPPED
                    }
                } catch (cancelled: CancellationException) {
                    endReason = CaptureEndReason.CANCELLED
                    caughtError = cancelled
                    throw cancelled
                } catch (error: Throwable) {
                    endReason = CaptureEndReason.ERROR
                    caughtError = error
                    throw error
                } finally {
                    runCatching { agc?.release() }
                    runCatching { noiseSuppressor?.release() }
                    runCatching {
                        recorder?.let {
                            if (it.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                                it.stop()
                            }
                            it.release()
                        }
                    }
                    releaseBluetoothMicRoute(audioManager, btRoute)
                    abandonAudioFocus(audioManager, focusRequest)
                    if (caughtError == null && cancelledImmediately.get()) {
                        endReason = CaptureEndReason.CANCELLED
                    }
                    onCaptureEnded(endReason)
                }
            }
        }.flowOn(audioDispatcher)

        override fun requestStop(drainTailMs: Long) {
            if (stopRequested.compareAndSet(false, true)) {
                val drainNanos = drainTailMs.coerceAtLeast(0L) * NANOS_PER_MILLISECOND
                stopDeadlineNanos.set(System.nanoTime() + drainNanos)
            }
        }

        override fun cancelImmediately() {
            cancelledImmediately.set(true)
        }
    }

    private data class BluetoothMicRoute(
        val device: AudioDeviceInfo?,
        val previousMode: Int,
        val usedCommunicationDeviceApi: Boolean,
    )

    private fun hasBluetoothConnectPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

    @Suppress("DEPRECATION")
    private fun acquireBluetoothMicRoute(
        audioManager: AudioManager?,
        preferBluetooth: Boolean,
    ): BluetoothMicRoute? {
        if (!preferBluetooth || audioManager == null || !hasBluetoothConnectPermission()) {
            return null
        }
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val target = audioManager.availableCommunicationDevices.firstOrNull { device ->
                    device.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                        device.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                } ?: return@runCatching null

                val previousMode = audioManager.mode
                audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                if (!audioManager.setCommunicationDevice(target)) {
                    audioManager.mode = previousMode
                    return@runCatching null
                }
                BluetoothMicRoute(
                    device = target,
                    previousMode = previousMode,
                    usedCommunicationDeviceApi = true,
                )
            } else {
                val scoDevice = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
                    .firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
                    ?: return@runCatching null
                val previousMode = audioManager.mode
                audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                audioManager.startBluetoothSco()
                audioManager.isBluetoothScoOn = true
                BluetoothMicRoute(
                    device = scoDevice,
                    previousMode = previousMode,
                    usedCommunicationDeviceApi = false,
                )
            }
        }.getOrNull()
    }

    @Suppress("DEPRECATION")
    private fun releaseBluetoothMicRoute(
        audioManager: AudioManager?,
        route: BluetoothMicRoute?,
    ) {
        if (audioManager == null || route == null) return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && route.usedCommunicationDeviceApi) {
                audioManager.clearCommunicationDevice()
            } else {
                audioManager.isBluetoothScoOn = false
                audioManager.stopBluetoothSco()
            }
        }
        runCatching {
            audioManager.mode = route.previousMode
        }
    }

    @SuppressLint("MissingPermission")
    private fun createRecorder(bufferSize: Int, btRoute: BluetoothMicRoute?): AudioRecord {
        if (btRoute != null) {
            val commRecorder = runCatching {
                buildRecorder(MediaRecorder.AudioSource.VOICE_COMMUNICATION, bufferSize)
            }.getOrNull()
            if (commRecorder != null && commRecorder.state == AudioRecord.STATE_INITIALIZED) {
                btRoute.device?.let { runCatching { commRecorder.setPreferredDevice(it) } }
                return commRecorder
            }
            runCatching { commRecorder?.release() }
        }

        val voiceRecognition = runCatching {
            buildRecorder(MediaRecorder.AudioSource.VOICE_RECOGNITION, bufferSize)
        }.getOrNull()
        if (voiceRecognition != null && voiceRecognition.state == AudioRecord.STATE_INITIALIZED) {
            return voiceRecognition
        }
        runCatching { voiceRecognition?.release() }

        val micFallback = buildRecorder(MediaRecorder.AudioSource.MIC, bufferSize)
        check(micFallback.state == AudioRecord.STATE_INITIALIZED) {
            "AudioRecord failed to initialize"
        }
        return micFallback
    }

    @SuppressLint("MissingPermission")
    private fun buildRecorder(source: Int, bufferSize: Int): AudioRecord =
        AudioRecord.Builder()
            .setAudioSource(source)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(ENCODING)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(CHANNEL)
                    .build(),
            )
            .setBufferSizeInBytes(bufferSize)
            .build()

    private fun attachNoiseSuppressor(audioSessionId: Int): NoiseSuppressor? = runCatching {
        if (NoiseSuppressor.isAvailable()) {
            NoiseSuppressor.create(audioSessionId)?.apply { enabled = true }
        } else {
            null
        }
    }.getOrNull()

    private fun attachAutomaticGainControl(audioSessionId: Int): AutomaticGainControl? = runCatching {
        if (AutomaticGainControl.isAvailable()) {
            AutomaticGainControl.create(audioSessionId)?.apply { enabled = true }
        } else {
            null
        }
    }.getOrNull()

    private fun requestAudioFocus(audioManager: AudioManager?): AudioFocusRequest? = runCatching {
        if (audioManager == null) return@runCatching null
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .build()
        audioManager.requestAudioFocus(request)
        request
    }.getOrNull()

    private fun abandonAudioFocus(audioManager: AudioManager?, request: AudioFocusRequest?) {
        if (audioManager != null && request != null) {
            runCatching { audioManager.abandonAudioFocusRequest(request) }
        }
    }

    companion object {
        private const val SAMPLE_RATE = 16_000
        private const val CHANNEL = AudioFormat.CHANNEL_IN_MONO
        private const val ENCODING = AudioFormat.ENCODING_PCM_16BIT
        private const val CHUNK_BYTES = 1_600
        private const val MAX_RECORDING_BYTES = SAMPLE_RATE * 2 * 60 * 7
        private const val NANOS_PER_MILLISECOND = 1_000_000L
    }
}
