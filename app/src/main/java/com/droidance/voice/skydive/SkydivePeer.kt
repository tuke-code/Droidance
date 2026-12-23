// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice.skydive

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.webrtc.DataChannel
import org.webrtc.EglBase
import org.webrtc.HardwareVideoDecoderFactory
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnection.BundlePolicy
import org.webrtc.PeerConnection.IceGatheringState
import org.webrtc.PeerConnection.PeerConnectionState
import org.webrtc.PeerConnection.RTCConfiguration
import org.webrtc.PeerConnection.SdpSemantics
import org.webrtc.PeerConnection.TcpCandidatePolicy
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer
import java.util.concurrent.Executors

/**
 * Full-duplex WebRTC peer for Skydive Live:
 * - Video is streamed directly from Droidance's Shell sidecar into a SurfaceTexture (zero MediaProjection).
 * - Audio enables hardware AEC/NS/AGC + full-duplex playout so GPT Live hears cleanly and speaks back.
 */
internal class SkydivePeer(
    private val context: Context,
    initialSize: Pair<Int, Int>,
    private val frameEpochs: () -> Pair<Int, Int>,
    private val startShellStream: (surface: Surface, width: Int, height: Int, fps: Int) -> Boolean,
    private val stopShellStream: () -> Unit,
    private val onEncodedFrame: (window: Int, authority: Int, stampMs: Long, width: Int, height: Int) -> Unit,
    private val onAnswer: (sessionId: String) -> Unit,
    private val onMessage: (String) -> Unit,
    private val onCaptureStarted: () -> Unit,
    private val onEnded: (failure: Failure?) -> Unit,
    private val onMicPcm16k: ((ByteArray) -> Unit)? = null
) : AutoCloseable {
    enum class Failure {
        SIGN_IN_REQUIRED,
        ACCESS_DENIED,
        USAGE_LIMITED,
        CONNECTION_LOST,
        ENCODING_FAILED,
        CAPTURE_FAILED,
        SIGNALING_FAILED
    }

    private val main = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor { Thread(it, "Skydive-WebRTC").apply { isDaemon = true } }
    private val worker = executor.asCoroutineDispatcher()
    private val exceptionHandler = kotlinx.coroutines.CoroutineExceptionHandler { _, error ->
        Log.e(TAG, "Uncaught Skydive peer error: ${error.javaClass.simpleName}: ${error.message}")
        fail(Failure.CONNECTION_LOST)
    }
    private val scope = CoroutineScope(worker + SupervisorJob() + exceptionHandler)
    private val mediaLock = Any()
    private val audioManager by lazy { context.getSystemService(AudioManager::class.java) }

    private var savedAudioMode: Int? = null
    private var savedSpeakerphone: Boolean? = null
    private var egl: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var pc: PeerConnection? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    private var audioSource: org.webrtc.AudioSource? = null
    private var micTrack: org.webrtc.AudioTrack? = null
    private var textureHelper: SurfaceTextureHelper? = null
    private var inputSurface: Surface? = null
    private var size: Pair<Int, Int> = initialSize
    @Volatile private var channel: DataChannel? = null
    @Volatile private var signaling: SkydiveSignaling? = null
    @Volatile private var closed = false
    @Volatile private var captureActive = false
    @Volatile private var micWanted = true
    @Volatile private var speakerWanted = true
    private var lastCapturedFrameMs = java.util.concurrent.atomic.AtomicLong(0L)
    private var unpausedSinceMs = java.util.concurrent.atomic.AtomicLong(0L)
    private var stallWatchJob: kotlinx.coroutines.Job? = null
    @Volatile private var remoteAudioReceived = false
    @Volatile private var lastAudioStatsCheckMs = 0L

    val hasRemoteAudio: Boolean
        get() {
            if (remoteAudioReceived) return true
            val now = System.currentTimeMillis()
            if (now - lastAudioStatsCheckMs >= 1_200L) {
                lastAudioStatsCheckMs = now
                refreshRemoteAudioStats()
            }
            return remoteAudioReceived
        }

    private fun refreshRemoteAudioStats() {
        val peer = pc ?: return
        if (closed) return
        runCatching {
            peer.getStats { report ->
                val received = report.statsMap.values.any { stat ->
                    stat.type == "inbound-rtp" &&
                        (stat.members["kind"] as? String) == "audio" &&
                        ((stat.members["bytesReceived"] as? Number)?.toLong() ?: 0L) > 0L
                }
                if (received) remoteAudioReceived = true
            }
        }
    }

    fun start() {
        scope.launch {
            var stage = Failure.SIGNALING_FAILED
            try {
                ensureInitialized(context)
                configureCommunicationAudio(speakerWanted)
                val eglBase = EglBase.create().also { egl = it }
                val eglContext = eglBase.eglBaseContext
                val encoderFactory = SkydiveVideoEncoderFactory(
                    eglContext = eglContext,
                    frameEpochs = frameEpochs,
                    onEncodedFrame = { window, authority, stampMs, w, h ->
                        if (captureActive && !closed) onEncodedFrame(window, authority, stampMs, w, h)
                    },
                    onFailed = { fail(Failure.ENCODING_FAILED) }
                )
                stage = Failure.ENCODING_FAILED
                check(encoderFactory.supportedCodecs.isNotEmpty()) { "No hardware H.264 encoder" }

                val audioDevice = JavaAudioDeviceModule.builder(context.applicationContext)
                    .setUseHardwareAcousticEchoCanceler(JavaAudioDeviceModule.isBuiltInAcousticEchoCancelerSupported())
                    .setUseHardwareNoiseSuppressor(JavaAudioDeviceModule.isBuiltInNoiseSuppressorSupported())
                    .apply {
                        if (onMicPcm16k != null) {
                            setSamplesReadyCallback { samples ->
                                if (!closed && micWanted) {
                                    val pcm = downsampleTo16kMonoPcm(
                                        data = samples.data,
                                        channelCount = samples.channelCount,
                                        sampleRate = samples.sampleRate
                                    )
                                    if (pcm.isNotEmpty()) onMicPcm16k.invoke(pcm)
                                }
                            }
                        }
                    }
                    .createAudioDeviceModule()
                val pcf = try {
                    PeerConnectionFactory.builder()
                        .setVideoEncoderFactory(encoderFactory)
                        .setVideoDecoderFactory(HardwareVideoDecoderFactory(eglContext))
                        .setAudioDeviceModule(audioDevice)
                        .createPeerConnectionFactory()
                } finally {
                    audioDevice.release()
                }
                factory = pcf

                val peer = checkNotNull(
                    pcf.createPeerConnection(
                        RTCConfiguration(emptyList()).apply {
                            sdpSemantics = SdpSemantics.UNIFIED_PLAN
                            bundlePolicy = BundlePolicy.MAXBUNDLE
                            tcpCandidatePolicy = TcpCandidatePolicy.DISABLED
                        },
                        peerObserver
                    )
                )
                pc = peer
                peer.setAudioPlayout(speakerWanted)
                peer.setAudioRecording(false)

                val audioConstraints = MediaConstraints().apply {
                    mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "true"))
                    mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "true"))
                    mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "true"))
                    mandatory.add(MediaConstraints.KeyValuePair("googHighpassFilter", "true"))
                    mandatory.add(MediaConstraints.KeyValuePair("googTypingNoiseDetection", "true"))
                }
                val aSource = pcf.createAudioSource(audioConstraints).also { audioSource = it }
                val mic = pcf.createAudioTrack("mic", aSource).apply { setEnabled(false) }.also { micTrack = it }
                peer.addTransceiver(mic, RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_RECV))

                val vSource = pcf.createVideoSource(true).also { videoSource = it }
                vSource.adaptOutputFormat(size.first, size.second, STREAM_FPS)
                val vTrack = pcf.createVideoTrack("screen", vSource).also { videoTrack = it }
                val sender = peer.addTransceiver(
                    vTrack,
                    RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY)
                ).sender
                SkydiveVideoEncoderFactory.configureSender(sender)

                val dc = peer.createDataChannel("", DataChannel.Init().apply { negotiated = true; id = 0 })
                dc.registerObserver(channelObserver)
                channel = dc

                stage = Failure.SIGNALING_FAILED
                val offer = awaitSdp { peer.createOffer(it, MediaConstraints()) }!!
                awaitSdp { peer.setLocalDescription(it, offer) }
                // Fast bounded ICE gather: don't stall 5s waiting on unreachable interfaces.
                withTimeoutOrNull(1_200L) {
                    if (withTimeoutOrNull(600L) { firstCandidate.await() } != null) {
                        withTimeoutOrNull(250L) { gathered.await() }
                    } else {
                        gathered.await()
                    }
                }
                val offerSdp = peer.localDescription.description
                check("H264/" in offerSdp) { "H.264 missing from SDP offer" }
                if (closed) return@launch

                val answer = withContext(Dispatchers.IO) {
                    val client = SkydiveSignaling({ forceRefresh ->
                        SkydiveAccount.access(context, forceRefresh)
                    }).also { signaling = it }
                    if (closed) error("Closed")
                    client.negotiate(offerSdp, ink = false)
                }
                if (closed) return@launch
                onAnswer(answer.sessionId)
                awaitSdp {
                    peer.setRemoteDescription(it, SessionDescription(SessionDescription.Type.ANSWER, answer.sdp))
                }
            } catch (error: SkydiveSignaling.Status) {
                val mapped = when {
                    error.accessDenied -> Failure.ACCESS_DENIED
                    error.usageLimited -> Failure.USAGE_LIMITED
                    error.code == 401 -> Failure.SIGN_IN_REQUIRED
                    else -> Failure.SIGNALING_FAILED
                }
                Log.w(TAG, "Signaling failed: HTTP ${error.code} (${error.category})")
                fail(mapped)
            } catch (error: Throwable) {
                Log.w(TAG, "Peer startup failed: ${error.javaClass.simpleName}: ${error.message}")
                fail(stage)
            }
        }
    }

    private fun configureCommunicationAudio(speakerOn: Boolean) {
        val manager = audioManager ?: return
        runCatching {
            if (savedAudioMode == null) savedAudioMode = manager.mode
            if (savedSpeakerphone == null) {
                @Suppress("DEPRECATION")
                savedSpeakerphone = manager.isSpeakerphoneOn
            }
            manager.mode = AudioManager.MODE_IN_COMMUNICATION
            applySpeakerRoute(manager, speakerOn)
        }
    }

    private fun applySpeakerRoute(manager: AudioManager, speakerOn: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val devices = manager.availableCommunicationDevices
            val target = if (speakerOn) {
                devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            } else {
                devices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
                }
            }
            if (target != null) manager.setCommunicationDevice(target)
        } else {
            @Suppress("DEPRECATION")
            manager.isSpeakerphoneOn = speakerOn
        }
    }

    private fun restoreAudioMode() {
        val manager = audioManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                manager.clearCommunicationDevice()
            } else {
                savedSpeakerphone?.let {
                    @Suppress("DEPRECATION")
                    manager.isSpeakerphoneOn = it
                }
            }
            savedAudioMode?.let { manager.mode = it }
        }
        savedAudioMode = null
        savedSpeakerphone = null
    }

    fun activateCapture() {
        if (closed) return
        scope.launch {
            if (closed || captureActive) return@launch
            try {
                val helper = SurfaceTextureHelper.create("Skydive-shell", egl!!.eglBaseContext)
                textureHelper = helper
                helper.setTextureSize(size.first, size.second)
                val sink = videoSource!!.capturerObserver
                helper.startListening { frame ->
                    if (!captureActive || closed) return@startListening
                    synchronized(mediaLock) {
                        if (!captureActive || closed || frameEpochs().first < 0) return@startListening
                        lastCapturedFrameMs.set(System.currentTimeMillis())
                        runCatching { sink.onFrameCaptured(frame) }
                            .onFailure { err -> Log.w(TAG, "onFrameCaptured failed: ${err.javaClass.simpleName}") }
                    }
                }
                val surface = Surface(helper.surfaceTexture)
                inputSurface = surface
                captureActive = true
                val started = withContext(Dispatchers.IO) {
                    startShellStream(surface, size.first, size.second, STREAM_FPS)
                }
                if (!started) {
                    captureActive = false
                    fail(Failure.CAPTURE_FAILED)
                    return@launch
                }
                val now = System.currentTimeMillis()
                lastCapturedFrameMs.set(now)
                unpausedSinceMs.set(now)
                startStallWatchdog()
                applyMicrophoneLocked(micWanted)
                applySpeakerLocked(speakerWanted)
                main.post { if (!closed) onCaptureStarted() }
            } catch (error: Throwable) {
                Log.w(TAG, "Shell stream startup failed: ${error.javaClass.simpleName}: ${error.message}")
                fail(Failure.CAPTURE_FAILED)
            }
        }
    }

    fun send(text: String) {
        if (closed) return
        scope.launch {
            if (closed) return@launch
            try {
                val bytes = text.toByteArray(Charsets.UTF_8)
                val dc = channel ?: return@launch
                if (dc.state() != DataChannel.State.OPEN ||
                    !dc.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false))
                ) {
                    fail(Failure.CONNECTION_LOST)
                }
            } catch (error: Throwable) {
                Log.w(TAG, "DataChannel send failed: ${error.javaClass.simpleName}")
                fail(Failure.CONNECTION_LOST)
            }
        }
    }

    fun setMicrophoneEnabled(enabled: Boolean) {
        micWanted = enabled
        scope.launch {
            if (closed || !captureActive) return@launch
            applyMicrophoneLocked(enabled)
        }
    }

    fun setSpeakerEnabled(enabled: Boolean) {
        speakerWanted = enabled
        scope.launch {
            if (closed) return@launch
            applySpeakerLocked(enabled)
        }
    }

    private fun applyMicrophoneLocked(enabled: Boolean) {
        runCatching {
            if (enabled) pc?.setAudioRecording(true)
            micTrack?.setEnabled(enabled)
            if (!enabled) pc?.setAudioRecording(false)
        }
    }

    private fun applySpeakerLocked(enabled: Boolean) {
        runCatching {
            pc?.setAudioPlayout(enabled)
            audioManager?.let { applySpeakerRoute(it, enabled) }
        }
    }

    fun resize(next: Pair<Int, Int>) {
        scope.launch {
            if (closed || next == size) return@launch
            size = next
            val helper = textureHelper ?: return@launch
            val oldSurface = inputSurface
            runCatching {
                // Stop the old producer and release its Surface before reconfiguring SurfaceTexture.
                withContext(Dispatchers.IO) { stopShellStream() }
                oldSurface?.release()
                if (closed) return@launch
                videoSource?.adaptOutputFormat(next.first, next.second, STREAM_FPS)
                helper.setTextureSize(next.first, next.second)
                val fresh = Surface(helper.surfaceTexture)
                inputSurface = fresh
                val restarted = withContext(Dispatchers.IO) {
                    startShellStream(fresh, next.first, next.second, STREAM_FPS)
                }
                if (!restarted) {
                    Log.w(TAG, "Shell stream failed to restart after resize to ${next.first}x${next.second}")
                    fail(Failure.CAPTURE_FAILED)
                } else {
                    val now = System.currentTimeMillis()
                    lastCapturedFrameMs.set(now)
                    unpausedSinceMs.set(now)
                }
            }
        }
    }

    private fun startStallWatchdog() {
        stallWatchJob?.cancel()
        stallWatchJob = scope.launch {
            while (!closed && captureActive) {
                kotlinx.coroutines.delay(STALL_CHECK_INTERVAL_MS)
                if (closed || !captureActive) break
                val now = System.currentTimeMillis()
                if (frameEpochs().first < 0) {
                    // Reset grace timer while paused or during user physical touch.
                    unpausedSinceMs.set(now)
                    continue
                }
                val referenceMs = maxOf(lastCapturedFrameMs.get(), unpausedSinceMs.get())
                if (referenceMs > 0L && now - referenceMs >= CAPTURE_STALL_TIMEOUT_MS) {
                    Log.w(TAG, "Shell video capture stalled for ${now - referenceMs}ms; closing")
                    fail(Failure.CAPTURE_FAILED)
                    break
                }
            }
        }
    }

    private fun fail(reason: Failure?) {
        main.post { if (!closed) onEnded(reason) }
    }

    private val firstCandidate = CompletableDeferred<Unit>()
    private val gathered = CompletableDeferred<Unit>()
    private var disconnectGraceJob: kotlinx.coroutines.Job? = null
    private val peerObserver = object : PeerConnection.Observer {
        override fun onIceGatheringChange(state: IceGatheringState) {
            if (state == IceGatheringState.COMPLETE) {
                firstCandidate.complete(Unit)
                gathered.complete(Unit)
            }
        }
        override fun onIceCandidate(candidate: IceCandidate) {
            firstCandidate.complete(Unit)
        }
        override fun onConnectionChange(state: PeerConnectionState) {
            when (state) {
                PeerConnectionState.CONNECTED -> {
                    disconnectGraceJob?.cancel()
                    disconnectGraceJob = null
                }
                PeerConnectionState.DISCONNECTED -> {
                    // Mobile networks frequently blip into DISCONNECTED briefly and recover.
                    // Wait 6 seconds before ending the live session.
                    if (disconnectGraceJob == null && !closed) {
                        disconnectGraceJob = scope.launch {
                            kotlinx.coroutines.delay(6_000L)
                            if (!closed) {
                                Log.w(TAG, "PeerConnection remained DISCONNECTED for 6s; closing")
                                fail(Failure.CONNECTION_LOST)
                            }
                        }
                    }
                }
                PeerConnectionState.FAILED,
                PeerConnectionState.CLOSED -> {
                    disconnectGraceJob?.cancel()
                    disconnectGraceJob = null
                    Log.w(TAG, "PeerConnection state=$state; closing")
                    fail(Failure.CONNECTION_LOST)
                }
                else -> Unit
            }
        }
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {}
        override fun onIceConnectionReceivingChange(value: Boolean) {}
        override fun onIceCandidatesRemoved(candidates: Array<IceCandidate>) {}
        override fun onSignalingChange(state: PeerConnection.SignalingState) {}
        override fun onAddStream(stream: MediaStream) {}
        override fun onTrack(transceiver: RtpTransceiver) {
            if (transceiver.receiver.track()?.kind() == "audio") {
                refreshRemoteAudioStats()
            }
        }
        override fun onRemoveStream(stream: MediaStream) {}
        override fun onDataChannel(channel: DataChannel) {}
        override fun onRenegotiationNeeded() {}
    }

    private val channelObserver = object : DataChannel.Observer {
        override fun onBufferedAmountChange(previous: Long) {}
        override fun onStateChange() {
            scope.launch {
                if (!closed && channel?.state() == DataChannel.State.CLOSED) fail(Failure.CONNECTION_LOST)
            }
        }
        override fun onMessage(buffer: DataChannel.Buffer) {
            if (buffer.binary) {
                Log.w(TAG, "Ignoring unexpected binary DataChannel frame (${buffer.data.remaining()} bytes)")
                return
            }
            if (buffer.data.remaining() > SkydiveProtocol.MAX_EVENT_BYTES) {
                Log.w(TAG, "Ignoring oversized DataChannel frame (${buffer.data.remaining()} bytes)")
                return
            }
            val text = Charsets.UTF_8.decode(buffer.data).toString()
            runCatching { onMessage(text) }
                .onFailure { err ->
                    Log.w(TAG, "onMessage handler failed: ${err.javaClass.simpleName}")
                    fail(Failure.CONNECTION_LOST)
                }
        }
    }

    private suspend fun awaitSdp(action: (SdpObserver) -> Unit): SessionDescription? {
        val result = CompletableDeferred<SessionDescription?>()
        action(object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription) { result.complete(sdp) }
            override fun onSetSuccess() { result.complete(null) }
            override fun onCreateFailure(error: String) { result.completeExceptionally(IllegalStateException(error)) }
            override fun onSetFailure(error: String) { result.completeExceptionally(IllegalStateException(error)) }
        })
        return withTimeout(10_000L) { result.await() }
    }

    override fun close() {
        if (closed) return
        stallWatchJob?.cancel()
        stallWatchJob = null
        disconnectGraceJob?.cancel()
        disconnectGraceJob = null
        closed = true
        captureActive = false
        signaling?.close()
        signaling = null
        scope.launch {
            runCatching { stopShellStream() }
            synchronized(mediaLock) {
                runCatching { textureHelper?.stopListening() }
            }
            runCatching { micTrack?.setEnabled(false) }
            runCatching { pc?.setAudioRecording(false) }
            runCatching { pc?.setAudioPlayout(false) }
            runCatching { channel?.unregisterObserver() }
            runCatching { channel?.dispose() }
            channel = null
            runCatching { pc?.dispose() }
            runCatching { inputSurface?.release() }
            inputSurface = null
            synchronized(mediaLock) {
                runCatching { textureHelper?.dispose() }
                textureHelper = null
            }
            runCatching { videoTrack?.dispose() }
            runCatching { micTrack?.dispose() }
            runCatching { audioSource?.dispose() }
            synchronized(mediaLock) {
                runCatching { videoSource?.dispose() }
                videoSource = null
            }
            runCatching { factory?.dispose() }
            runCatching { egl?.release() }
            restoreAudioMode()
            runCatching { worker.close() }
        }
    }

    companion object {
        private const val TAG = "DroidanceSkydive"
        const val STREAM_FPS = 30
        private const val STALL_CHECK_INTERVAL_MS = 4_000L
        private const val CAPTURE_STALL_TIMEOUT_MS = 20_000L
        @Volatile private var initialized = false

        @Synchronized
        private fun ensureInitialized(context: Context) {
            if (initialized) return
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                    .setEnableInternalTracer(false)
                    .createInitializationOptions()
            )
            initialized = true
        }

        /** Converts WebRTC 16-bit LE PCM samples into 16kHz mono 16-bit LE PCM for local ASR. */
        internal fun downsampleTo16kMonoPcm(data: ByteArray, channelCount: Int, sampleRate: Int): ByteArray {
            if (data.isEmpty() || channelCount <= 0 || sampleRate <= 0) return ByteArray(0)
            if (sampleRate == 16_000 && channelCount == 1) return data.copyOf()
            val bytesPerFrame = channelCount * 2
            val inputFrames = data.size / bytesPerFrame
            if (inputFrames <= 0) return ByteArray(0)
            val outputFrames = ((inputFrames.toLong() * 16_000L) / sampleRate.toLong()).toInt().coerceAtLeast(1)
            val ratio = sampleRate.toDouble() / 16_000.0
            val out = ByteArray(outputFrames * 2)
            for (i in 0 until outputFrames) {
                val srcFrame = (i * ratio).toInt().coerceIn(0, inputFrames - 1)
                val offset = srcFrame * bytesPerFrame
                out[i * 2] = data[offset]
                out[i * 2 + 1] = data[offset + 1]
            }
            return out
        }
    }
}
