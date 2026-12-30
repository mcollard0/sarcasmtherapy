package com.sarcasmtherapy.app.audio

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.sqrt

enum class AudioRouteKind(val label: String) {
    BLUETOOTH("Bluetooth"),
    WIRED_HEADSET("Headset"),
    SPEAKER("Speaker"),
    EARPIECE("Earpiece")
}

data class ActiveAudioRoute(
    val kind: AudioRouteKind = AudioRouteKind.SPEAKER,
    val deviceName: String = "Speaker",
    val externalPrivateDeviceAvailable: Boolean = false
) {
    val displayLabel: String
        get() = when (kind) {
            AudioRouteKind.BLUETOOTH -> {
                val clean = deviceName.trim()
                if (clean.isEmpty() || clean.equals("Bluetooth", ignoreCase = true)) {
                    "Bluetooth"
                } else {
                    clean
                }
            }
            AudioRouteKind.WIRED_HEADSET -> "Wired Headset"
            AudioRouteKind.SPEAKER -> "Speaker"
            AudioRouteKind.EARPIECE -> "Earpiece"
        }
}

internal data class CommDeviceCandidate(
    val id: Int,
    val type: Int,
    val productName: String,
    val matchesActiveMediaDevice: Boolean = false
)

/**
 * Full-duplex PCM audio I/O for Gemini Live API:
 * - Prefers Bluetooth earbuds/headsets (LE Audio & Classic HFP/SCO) and wired headsets for private conversations,
 *   dynamically re-routing on hot-plug/connect and falling back to speakerphone only when no headset is present.
 * - Captures 16 kHz, 16-bit mono little-endian PCM from microphone.
 * - Plays 24 kHz, 16-bit mono little-endian PCM from Gemini Live with instant barge-in flushing.
 */
class LiveAudioEngine(context: Context) {

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val routingExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "GeminiLiveAudioRoute").apply { isDaemon = true }
    }

    private val isRunning = AtomicBoolean(false)
    private val isMicMuted = AtomicBoolean(false)
    private val preferSpeakerOverride = AtomicBoolean(false)
    private val playbackGeneration = AtomicInteger(0)

    private var previousAudioMode: Int = AudioManager.MODE_NORMAL
    private var previousSpeakerphone: Boolean = false
    private var audioFocusRequest: AudioFocusRequest? = null

    @Volatile
    private var audioRecord: AudioRecord? = null

    @Volatile
    private var audioTrack: AudioTrack? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var gainControl: AutomaticGainControl? = null

    private var initThread: Thread? = null
    private var recordThread: Thread? = null
    private var playbackThread: Thread? = null

    @Volatile
    private var routeChangeCallback: ((ActiveAudioRoute) -> Unit)? = null

    private var commDeviceListener: Any? = null // AudioManager.OnCommunicationDeviceChangedListener on API 31+
    private var audioDeviceCallback: AudioDeviceCallback? = null
    private var legacyScoReceiver: BroadcastReceiver? = null
    private var legacyScoStarted: Boolean = false

    private data class QueuedAudio(val generation: Int, val pcmBytes: ByteArray)
    private val playbackQueue = LinkedBlockingQueue<QueuedAudio>()

    @SuppressLint("MissingPermission")
    fun start(
        onMicChunkPcm16k: (ByteArray) -> Unit,
        onAudioLevel: (Float) -> Unit,
        onPlaybackActiveChanged: (Boolean) -> Unit,
        onRouteChanged: (ActiveAudioRoute) -> Unit,
        onReady: () -> Unit,
        onError: (String) -> Unit
    ) {
        if (!isRunning.compareAndSet(false, true)) return
        preferSpeakerOverride.set(false)
        routeChangeCallback = onRouteChanged

        initThread = Thread({
            try {
                requestVoiceAudioFocus()
                previousAudioMode = audioManager.mode
                @Suppress("DEPRECATION")
                run {
                    previousSpeakerphone = audioManager.isSpeakerphoneOn
                }
                audioManager.mode = AudioManager.MODE_IN_COMMUNICATION

                registerDynamicRoutingCallbacks()
                val selectedOutput = applyPreferredCommunicationRoute(awaitBluetoothActivation = true)

                if (!isRunning.get()) return@Thread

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
                bindPreferredInputDevice(recorder, selectedOutput)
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
                    throw IllegalStateException("Failed to initialize audio output AudioTrack.")
                }
                audioTrack = track
                track.play()

                // Short 40ms silence primer wakes Bluetooth LE Audio / SCO duplex HAL edges cleanly
                val silencePrimer = ByteArray(OUTPUT_SAMPLE_RATE_HZ * 2 / 25)
                track.write(silencePrimer, 0, silencePrimer.size)

                // Start 24 kHz audio output worker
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

                if (isRunning.get()) {
                    onReady()
                }
            } catch (e: Exception) {
                if (isRunning.get()) {
                    stop()
                    onError(e.message ?: "Audio initialization failed.")
                }
            }
        }, "GeminiLiveInit").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * Allows user to toggle between private headset/Bluetooth buds and Speakerphone if desired.
     */
    fun toggleSpeakerOverride() {
        if (!isRunning.get()) return
        val next = !preferSpeakerOverride.get()
        preferSpeakerOverride.set(next)
        routingExecutor.execute {
            if (!isRunning.get()) return@execute
            val chosen = applyPreferredCommunicationRoute(awaitBluetoothActivation = false)
            audioRecord?.let { bindPreferredInputDevice(it, chosen) }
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
        routeChangeCallback = null
        playbackGeneration.incrementAndGet()
        playbackQueue.clear()

        initThread?.interrupt()
        recordThread?.interrupt()
        playbackThread?.interrupt()
        initThread = null
        recordThread = null
        playbackThread = null

        unregisterDynamicRoutingCallbacks()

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
        abandonVoiceAudioFocus()
    }

    private fun requestVoiceAudioFocus() {
        try {
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAcceptsDelayedFocusGain(false)
                .setOnAudioFocusChangeListener { }
                .build()
            audioFocusRequest = req
            audioManager.requestAudioFocus(req)
        } catch (_: Exception) {
        }
    }

    private fun abandonVoiceAudioFocus() {
        try {
            audioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        } catch (_: Exception) {
        }
        audioFocusRequest = null
    }

    private fun registerDynamicRoutingCallbacks() {
        try {
            val callback = object : AudioDeviceCallback() {
                override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                    if (!isRunning.get()) return
                    // If user just connected Bluetooth buds or plugged in a headset, automatically prefer it!
                    if (addedDevices.any { isBluetoothType(it.type) || isWiredHeadsetType(it.type) }) {
                        preferSpeakerOverride.set(false)
                    }
                    routingExecutor.execute {
                        if (!isRunning.get()) return@execute
                        val chosen = applyPreferredCommunicationRoute(awaitBluetoothActivation = false)
                        audioRecord?.let { bindPreferredInputDevice(it, chosen) }
                    }
                }

                override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                    if (!isRunning.get()) return
                    routingExecutor.execute {
                        if (!isRunning.get()) return@execute
                        val chosen = applyPreferredCommunicationRoute(awaitBluetoothActivation = false)
                        audioRecord?.let { bindPreferredInputDevice(it, chosen) }
                    }
                }
            }
            audioDeviceCallback = callback
            audioManager.registerAudioDeviceCallback(callback, mainHandler)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val listener = AudioManager.OnCommunicationDeviceChangedListener { device ->
                    if (!isRunning.get() || device == null) return@OnCommunicationDeviceChangedListener
                    publishActiveRouteFromDevice(device)
                }
                commDeviceListener = listener
                audioManager.addOnCommunicationDeviceChangedListener(routingExecutor, listener)
            }
        } catch (_: Exception) {
        }
    }

    private fun unregisterDynamicRoutingCallbacks() {
        try {
            audioDeviceCallback?.let { audioManager.unregisterAudioDeviceCallback(it) }
        } catch (_: Exception) {
        }
        audioDeviceCallback = null

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                (commDeviceListener as? AudioManager.OnCommunicationDeviceChangedListener)?.let {
                    audioManager.removeOnCommunicationDeviceChangedListener(it)
                }
            } catch (_: Exception) {
            }
        }
        commDeviceListener = null

        try {
            legacyScoReceiver?.let { appContext.unregisterReceiver(it) }
        } catch (_: Exception) {
        }
        legacyScoReceiver = null
    }

    @Suppress("DEPRECATION")
    private fun applyPreferredCommunicationRoute(awaitBluetoothActivation: Boolean): AudioDeviceInfo? {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val commDevices = audioManager.availableCommunicationDevices
                if (commDevices.isEmpty()) return null

                val activeMediaNames = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                    .filter { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET }
                    .mapNotNull { it.productName?.toString()?.trim()?.lowercase()?.takeIf { s -> s.isNotEmpty() } }
                    .toSet()

                val candidates = commDevices.map { dev ->
                    val name = dev.productName?.toString()?.trim().orEmpty()
                    CommDeviceCandidate(
                        id = dev.id,
                        type = dev.type,
                        productName = name,
                        matchesActiveMediaDevice = name.lowercase() in activeMediaNames
                    )
                }

                val hasPrivateDevice = candidates.any {
                    isBluetoothType(it.type) || isWiredHeadsetType(it.type)
                }

                val chosenCandidate = selectPreferredCandidate(
                    candidates = candidates,
                    forceSpeaker = preferSpeakerOverride.get()
                ) ?: return null

                val targetDevice = commDevices.firstOrNull { it.id == chosenCandidate.id } ?: return null
                val currentComm = audioManager.communicationDevice

                if (currentComm?.id != targetDevice.id) {
                    val activationLatch = if (awaitBluetoothActivation && isBluetoothType(targetDevice.type)) {
                        CountDownLatch(1)
                    } else {
                        null
                    }

                    val tempListener = if (activationLatch != null) {
                        AudioManager.OnCommunicationDeviceChangedListener { changed ->
                            if (changed?.id == targetDevice.id || (changed != null && isBluetoothType(changed.type))) {
                                activationLatch.countDown()
                            }
                        }.also {
                            audioManager.addOnCommunicationDeviceChangedListener(routingExecutor, it)
                        }
                    } else {
                        null
                    }

                    try {
                        val accepted = audioManager.setCommunicationDevice(targetDevice)
                        if (!accepted) {
                            // Retry once after clearing stale route per Android self-managed call guide
                            audioManager.clearCommunicationDevice()
                            audioManager.setCommunicationDevice(targetDevice)
                        }
                        if (activationLatch != null) {
                            activationLatch.await(1500, TimeUnit.MILLISECONDS)
                            // Allow HFP/SCO or BLE Audio codec link a brief settle window after route switch
                            Thread.sleep(250)
                        }
                    } finally {
                        if (tempListener != null) {
                            try {
                                audioManager.removeOnCommunicationDeviceChangedListener(tempListener)
                            } catch (_: Exception) {
                            }
                        }
                    }
                }

                val activeNow = audioManager.communicationDevice ?: targetDevice
                publishActiveRoute(
                    kind = classifyRouteKind(activeNow.type),
                    deviceName = activeNow.productName?.toString().orEmpty(),
                    hasPrivate = hasPrivateDevice
                )
                return activeNow
            } else {
                // Legacy Android 8.0 - 11 (API 26 - 30) routing
                val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                val btOutput = outputs.firstOrNull {
                    isBluetoothType(it.type) || it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                }
                val wiredOutput = outputs.firstOrNull { isWiredHeadsetType(it.type) }
                val hasPrivate = btOutput != null || wiredOutput != null

                if (!preferSpeakerOverride.get() && btOutput != null && audioManager.isBluetoothScoAvailableOffCall) {
                    audioManager.isSpeakerphoneOn = false
                    val scoLatch = if (awaitBluetoothActivation) CountDownLatch(1) else null
                    if (scoLatch != null && legacyScoReceiver == null) {
                        val receiver = object : BroadcastReceiver() {
                            override fun onReceive(context: Context?, intent: Intent?) {
                                val state = intent?.getIntExtra(
                                    AudioManager.EXTRA_SCO_AUDIO_STATE,
                                    AudioManager.SCO_AUDIO_STATE_ERROR
                                )
                                if (state == AudioManager.SCO_AUDIO_STATE_CONNECTED) {
                                    scoLatch.countDown()
                                }
                            }
                        }
                        legacyScoReceiver = receiver
                        appContext.registerReceiver(
                            receiver,
                            IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED)
                        )
                    }
                    audioManager.startBluetoothSco()
                    audioManager.isBluetoothScoOn = true
                    legacyScoStarted = true
                    scoLatch?.await(1500, TimeUnit.MILLISECONDS)

                    publishActiveRoute(
                        kind = AudioRouteKind.BLUETOOTH,
                        deviceName = btOutput.productName?.toString().orEmpty(),
                        hasPrivate = true
                    )
                    return btOutput
                } else if (!preferSpeakerOverride.get() && wiredOutput != null) {
                    stopLegacyScoIfNeeded()
                    audioManager.isSpeakerphoneOn = false
                    publishActiveRoute(
                        kind = AudioRouteKind.WIRED_HEADSET,
                        deviceName = wiredOutput.productName?.toString().orEmpty(),
                        hasPrivate = true
                    )
                    return wiredOutput
                } else {
                    stopLegacyScoIfNeeded()
                    audioManager.isSpeakerphoneOn = true
                    publishActiveRoute(
                        kind = AudioRouteKind.SPEAKER,
                        deviceName = "Speaker",
                        hasPrivate = hasPrivate
                    )
                    return outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                }
            }
        } catch (_: Exception) {
            return null
        }
    }

    private fun bindPreferredInputDevice(recorder: AudioRecord, selectedOutput: AudioDeviceInfo?) {
        try {
            val inputs = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
            val targetKind = selectedOutput?.let { classifyRouteKind(it.type) }
            val preferredInput = when (targetKind) {
                AudioRouteKind.BLUETOOTH -> {
                    inputs.firstOrNull { it.type == selectedOutput.type }
                        ?: inputs.firstOrNull { isBluetoothType(it.type) }
                }
                AudioRouteKind.WIRED_HEADSET -> {
                    inputs.firstOrNull { isWiredHeadsetType(it.type) }
                }
                else -> null
            }
            // Passing null clears explicit input preference so system default mic is used for speakerphone
            recorder.setPreferredDevice(preferredInput)
        } catch (_: Exception) {
        }
    }

    private fun publishActiveRouteFromDevice(device: AudioDeviceInfo) {
        val hasPrivate = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                audioManager.availableCommunicationDevices.any {
                    isBluetoothType(it.type) || isWiredHeadsetType(it.type)
                }
            } catch (_: Exception) {
                isBluetoothType(device.type) || isWiredHeadsetType(device.type)
            }
        } else {
            isBluetoothType(device.type) || isWiredHeadsetType(device.type)
        }
        publishActiveRoute(
            kind = classifyRouteKind(device.type),
            deviceName = device.productName?.toString().orEmpty(),
            hasPrivate = hasPrivate
        )
    }

    private fun publishActiveRoute(kind: AudioRouteKind, deviceName: String, hasPrivate: Boolean) {
        routeChangeCallback?.invoke(
            ActiveAudioRoute(
                kind = kind,
                deviceName = deviceName,
                externalPrivateDeviceAvailable = hasPrivate
            )
        )
    }

    @Suppress("DEPRECATION")
    private fun stopLegacyScoIfNeeded() {
        if (legacyScoStarted) {
            try {
                audioManager.isBluetoothScoOn = false
                audioManager.stopBluetoothSco()
            } catch (_: Exception) {
            }
            legacyScoStarted = false
        }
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
    private fun restoreAudioRouting() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            } else {
                stopLegacyScoIfNeeded()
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
        private const val TYPE_BLE_HEARING_AID_API36 = 33

        internal fun isBluetoothType(type: Int): Boolean {
            return type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                type == AudioDeviceInfo.TYPE_HEARING_AID ||
                type == TYPE_BLE_HEARING_AID_API36 ||
                type == AudioDeviceInfo.TYPE_BLE_SPEAKER
        }

        internal fun isWiredHeadsetType(type: Int): Boolean {
            return type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                type == AudioDeviceInfo.TYPE_USB_DEVICE
        }

        internal fun classifyRouteKind(type: Int): AudioRouteKind = when {
            isBluetoothType(type) || type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> AudioRouteKind.BLUETOOTH
            isWiredHeadsetType(type) -> AudioRouteKind.WIRED_HEADSET
            type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> AudioRouteKind.SPEAKER
            else -> AudioRouteKind.EARPIECE
        }

        /**
         * Ranks communication devices so connected Bluetooth earbuds/headsets are always preferred
         * first for private therapist conversations, followed by wired headsets, then speakerphone,
         * and lastly built-in earpiece.
         */
        internal fun devicePriorityScore(candidate: CommDeviceCandidate): Int {
            val baseScore = when (candidate.type) {
                AudioDeviceInfo.TYPE_BLE_HEADSET -> 10
                AudioDeviceInfo.TYPE_HEARING_AID, TYPE_BLE_HEARING_AID_API36 -> 11
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> 12
                AudioDeviceInfo.TYPE_BLE_SPEAKER -> 14
                AudioDeviceInfo.TYPE_USB_HEADSET -> 20
                AudioDeviceInfo.TYPE_WIRED_HEADSET -> 21
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> 22
                AudioDeviceInfo.TYPE_USB_DEVICE -> 23
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> 30
                AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> 40
                else -> 50
            }
            // Prefer the Bluetooth headset currently active for media if multiple BT devices are paired
            return if (isBluetoothType(candidate.type) && candidate.matchesActiveMediaDevice) {
                baseScore - 5
            } else {
                baseScore
            }
        }

        internal fun selectPreferredCandidate(
            candidates: List<CommDeviceCandidate>,
            forceSpeaker: Boolean = false
        ): CommDeviceCandidate? {
            if (candidates.isEmpty()) return null
            if (forceSpeaker) {
                val speaker = candidates.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                if (speaker != null) return speaker
            }
            return candidates.minByOrNull { devicePriorityScore(it) }
        }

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
