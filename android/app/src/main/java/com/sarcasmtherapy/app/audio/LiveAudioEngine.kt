package com.sarcasmtherapy.app.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.sqrt

/**
 * Full-duplex PCM audio I/O for Gemini Live API:
 * - Captures 16 kHz, 16-bit mono little-endian PCM from microphone with hardware AEC/NS/AGC.
 * - Plays 24 kHz, 16-bit mono little-endian PCM from Gemini Live with instant barge-in flushing.
 */
class LiveAudioEngine(context: Context) {

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private val isRunning = AtomicBoolean(false)
    private val isMicMuted = AtomicBoolean(false)
    private val playbackGeneration = AtomicInteger(0)

    private var previousAudioMode: Int = AudioManager.MODE_NORMAL
    private var previousSpeakerphone: Boolean = false

    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var gainControl: AutomaticGainControl? = null

    private var recordThread: Thread? = null
    private var playbackThread: Thread? = null

    private data class QueuedAudio(val generation: Int, val pcmBytes: ByteArray)
    private val playbackQueue = LinkedBlockingQueue<QueuedAudio>()

    @SuppressLint("MissingPermission")
    fun start(
        onMicChunkPcm16k: (ByteArray) -> Unit,
        onAudioLevel: (Float) -> Unit,
        onPlaybackActiveChanged: (Boolean) -> Unit,
        onError: (String) -> Unit
    ) {
        if (!isRunning.compareAndSet(false, true)) return

        try {
            configureCommunicationAudioRouting()

            val minRecordBuf = AudioRecord.getMinBufferSize(
                INPUT_SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minRecordBuf <= 0) {
                throw IllegalStateException("Microphone unsupported at 16 kHz PCM.")
            }
            val recordBufferSize = maxOf(minRecordBuf * 2, CHUNK_BYTES_100MS * 4)

            val recorder = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                INPUT_SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                recordBufferSize
            )
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                recorder.release()
                throw IllegalStateException("Failed to initialize microphone AudioRecord.")
            }
            audioRecord = recorder
            attachAudioEffects(recorder.audioSessionId)

            val minTrackBuf = AudioTrack.getMinBufferSize(
                OUTPUT_SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            val trackBufferSize = maxOf(minTrackBuf * 2, OUTPUT_SAMPLE_RATE_HZ * 2 / 5)

            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(OUTPUT_SAMPLE_RATE_HZ)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(trackBufferSize)
                .build()

            if (track.state != AudioTrack.STATE_INITIALIZED) {
                track.release()
                throw IllegalStateException("Failed to initialize speaker AudioTrack.")
            }
            audioTrack = track
            track.play()

            // Start speaker playback worker
            playbackQueue.clear()
            playbackThread = Thread({
                var wasActive = false
                while (isRunning.get()) {
                    try {
                        val item = playbackQueue.poll(120, TimeUnit.MILLISECONDS)
                        if (item == null) {
                            if (wasActive) {
                                wasActive = false
                                onPlaybackActiveChanged(false)
                                onAudioLevel(0f)
                            }
                            continue
                        }
                        if (item.generation != playbackGeneration.get()) {
                            continue
                        }
                        if (!wasActive) {
                            wasActive = true
                            onPlaybackActiveChanged(true)
                        }
                        onAudioLevel(computeNormalizedRms(item.pcmBytes))
                        val currentTrack = audioTrack ?: continue
                        synchronized(currentTrack) {
                            if (item.generation == playbackGeneration.get() && isRunning.get()) {
                                currentTrack.write(item.pcmBytes, 0, item.pcmBytes.size)
                            }
                        }
                    } catch (_: InterruptedException) {
                        break
                    } catch (_: Exception) {
                    }
                }
                if (wasActive) {
                    onPlaybackActiveChanged(false)
                }
            }, "GeminiLivePlayback").apply {
                isDaemon = true
                start()
            }

            // Start 16 kHz microphone capture worker (100 ms chunks = 3200 bytes)
            recorder.startRecording()
            recordThread = Thread({
                val buffer = ByteArray(CHUNK_BYTES_100MS)
                while (isRunning.get()) {
                    try {
                        val read = recorder.read(buffer, 0, buffer.size)
                        if (read > 0) {
                            if (isMicMuted.get()) {
                                continue
                            }
                            val chunk = if (read == buffer.size) {
                                buffer.copyOf()
                            } else {
                                buffer.copyOf(read)
                            }
                            if (playbackQueue.isEmpty()) {
                                onAudioLevel(computeNormalizedRms(chunk))
                            }
                            onMicChunkPcm16k(chunk)
                        }
                    } catch (_: Exception) {
                        break
                    }
                }
            }, "GeminiLiveRecord").apply {
                isDaemon = true
                start()
            }
        } catch (e: Exception) {
            stop()
            onError(e.message ?: "Audio initialization failed.")
        }
    }

    fun setMuted(muted: Boolean) {
        isMicMuted.set(muted)
    }

    fun enqueueOutputPcm24k(pcmBytes: ByteArray) {
        if (!isRunning.get() || pcmBytes.isEmpty()) return
        playbackQueue.offer(QueuedAudio(playbackGeneration.get(), pcmBytes))
    }

    /**
     * Immediately halts queued and buffered audio playback when the user barges in.
     */
    fun flushPlayback() {
        playbackGeneration.incrementAndGet()
        playbackQueue.clear()
        val track = audioTrack ?: return
        synchronized(track) {
            try {
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    track.pause()
                    track.flush()
                    track.play()
                }
            } catch (_: Exception) {
            }
        }
    }

    fun stop() {
        if (!isRunning.getAndSet(false)) return
        playbackGeneration.incrementAndGet()
        playbackQueue.clear()

        recordThread?.interrupt()
        playbackThread?.interrupt()
        recordThread = null
        playbackThread = null

        try {
            echoCanceler?.release()
            noiseSuppressor?.release()
            gainControl?.release()
        } catch (_: Exception) {
        }
        echoCanceler = null
        noiseSuppressor = null
        gainControl = null

        try {
            audioRecord?.let { rec ->
                if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    rec.stop()
                }
                rec.release()
            }
        } catch (_: Exception) {
        }
        audioRecord = null

        try {
            audioTrack?.let { trk ->
                synchronized(trk) {
                    if (trk.playState == AudioTrack.PLAYSTATE_PLAYING) {
                        trk.pause()
                        trk.flush()
                    }
                    trk.release()
                }
            }
        } catch (_: Exception) {
        }
        audioTrack = null

        restoreAudioRouting()
    }

    private fun attachAudioEffects(sessionId: Int) {
        try {
            if (AcousticEchoCanceler.isAvailable()) {
                echoCanceler = AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
            }
        } catch (_: Exception) {
        }
        try {
            if (NoiseSuppressor.isAvailable()) {
                noiseSuppressor = NoiseSuppressor.create(sessionId)?.apply { enabled = true }
            }
        } catch (_: Exception) {
        }
        try {
            if (AutomaticGainControl.isAvailable()) {
                gainControl = AutomaticGainControl.create(sessionId)?.apply { enabled = true }
            }
        } catch (_: Exception) {
        }
    }

    @Suppress("DEPRECATION")
    private fun configureCommunicationAudioRouting() {
        try {
            previousAudioMode = audioManager.mode
            previousSpeakerphone = audioManager.isSpeakerphoneOn
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION

            val hasExternalHeadset = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { dev ->
                dev.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    dev.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    dev.type == AudioDeviceInfo.TYPE_USB_HEADSET
            }

            if (!hasExternalHeadset) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val speaker = audioManager.availableCommunicationDevices.firstOrNull {
                        it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                    }
                    if (speaker != null) {
                        audioManager.setCommunicationDevice(speaker)
                    } else {
                        audioManager.isSpeakerphoneOn = true
                    }
                } else {
                    audioManager.isSpeakerphoneOn = true
                }
            }
        } catch (_: Exception) {
        }
    }

    @Suppress("DEPRECATION")
    private fun restoreAudioRouting() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            } else {
                audioManager.isSpeakerphoneOn = previousSpeakerphone
            }
            audioManager.mode = previousAudioMode
        } catch (_: Exception) {
        }
    }

    companion object {
        const val INPUT_SAMPLE_RATE_HZ = 16000
        const val OUTPUT_SAMPLE_RATE_HZ = 24000
        const val CHUNK_BYTES_100MS = 3200 // 16000 samples/sec * 0.1s * 2 bytes/sample

        internal fun computeNormalizedRms(pcm16Le: ByteArray): Float {
            val sampleCount = pcm16Le.size / 2
            if (sampleCount == 0) return 0f
            val shortBuf = ByteBuffer.wrap(pcm16Le)
                .order(ByteOrder.LITTLE_ENDIAN)
                .asShortBuffer()
            var sumSquares = 0.0
            for (i in 0 until sampleCount) {
                val norm = shortBuf.get(i) / 32768.0
                sumSquares += norm * norm
            }
            val rms = sqrt(sumSquares / sampleCount).toFloat()
            return (rms * 3.5f).coerceIn(0f, 1f)
        }
    }
}
