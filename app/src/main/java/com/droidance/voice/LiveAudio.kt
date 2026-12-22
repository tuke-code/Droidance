// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice

import android.annotation.SuppressLint
import android.media.*
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.util.concurrent.atomic.AtomicLong

/** One stream per playback session. Cancelling a session releases both audio devices. */
internal class LiveAudio {
    private val generation = AtomicLong()
    private val packets = Channel<Pair<Long, ByteArray>>(64)
    private val playbackLock = Any()
    private var player: AudioTrack? = null

    // Bind packets to the turn that started synthesis, including late network callbacks.
    fun sink(): suspend (ByteArray) -> Unit {
        val epoch = generation.get()
        return { data ->
            currentCoroutineContext().ensureActive()
            if (generation.get() == epoch) packets.send(epoch to data)
        }
    }

    fun finish() { packets.close() }

    fun interrupt() = synchronized(playbackLock) {
        generation.incrementAndGet()
        player?.apply { pause(); flush(); play() }
    }

    suspend fun play(speed: Float = 1f) {
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(24000).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(maxOf(9600, AudioTrack.getMinBufferSize(24000, AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT))).build()
        try {
            if (speed != 1f) track.playbackParams = PlaybackParams().setSpeed(speed).setPitch(1f)
            track.play()
            synchronized(playbackLock) { player = track }
            var written = 0L
            for ((epoch, bytes) in packets) {
                if (generation.get() != epoch) continue
                require(bytes.size % 2 == 0)
                var offset = 0
                while (offset < bytes.size && generation.get() == epoch) {
                    currentCoroutineContext().ensureActive()
                    val wrote = synchronized(playbackLock) {
                        if (generation.get() != epoch) 0 else track.write(bytes, offset, bytes.size - offset, AudioTrack.WRITE_NON_BLOCKING)
                    }
                    check(wrote >= 0)
                    written += wrote
                    if (wrote == 0) delay(8) else offset += wrote
                }
            }
            // Only standalone playback closes the queue. Drain its last hardware buffer.
            withTimeoutOrNull(3000) {
                while (track.playbackHeadPosition.toLong() < written / 2) delay(10)
            }
        } finally {
            synchronized(playbackLock) { player = null; track.release() }
        }
    }

    /** The frame is reused after the callback returns. Consumers must copy any retained samples. */
    suspend fun recordPcm(rate: Int, speech: (Boolean) -> Unit, emit: (ByteArray) -> Unit) {
        val detector = SpeechActivity()
        capture(rate, suppressNoise = false) { frame ->
            detector.accept(frame)?.let(speech)
            emit(frame)
            true
        }
    }

    suspend fun recordLocal(consume: (ByteArray) -> Boolean) = capture(16000, true, consume)

    @SuppressLint("MissingPermission")
    private suspend fun capture(rate: Int, suppressNoise: Boolean, consume: (ByteArray) -> Boolean) {
        val chunk = ByteArray(rate / 50 * 2)
        val minimum = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        check(minimum > 0)
        val mic = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, maxOf(minimum, chunk.size * 5))
        var echo: AcousticEchoCanceler? = null
        var noise: NoiseSuppressor? = null
        try {
            echo = runCatching { AcousticEchoCanceler.create(mic.audioSessionId) }.getOrNull()
            runCatching { echo?.enabled = true }
            if (suppressNoise) {
                noise = runCatching { NoiseSuppressor.create(mic.audioSessionId) }.getOrNull()
                runCatching { noise?.enabled = true }
            }
            mic.startRecording()
            check(mic.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            while (currentCoroutineContext().isActive) {
                check(mic.read(chunk, 0, chunk.size, AudioRecord.READ_BLOCKING) == chunk.size)
                currentCoroutineContext().ensureActive()
                if (!consume(chunk)) break
            }
        } finally {
            noise?.release()
            echo?.release()
            mic.release()
        }
    }
}
