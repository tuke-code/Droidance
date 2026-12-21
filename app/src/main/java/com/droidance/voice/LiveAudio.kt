// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice

import android.annotation.SuppressLint
import android.media.*
import android.media.audiofx.AcousticEchoCanceler
import android.util.Base64
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.util.concurrent.atomic.AtomicLong

/** One stream per open socket. Cancelling a session releases both audio devices. */
internal class LiveAudio {
    private val generation = AtomicLong()
    private val packets = Channel<Pair<Long, String>>(64)
    private val playbackLock = Any()
    private var player: AudioTrack? = null

    // Bind packets to the turn that started synthesis, including late network callbacks.
    fun sink(): suspend (String) -> Unit {
        val epoch = generation.get()
        return { data ->
            currentCoroutineContext().ensureActive()
            if (generation.get() == epoch) packets.send(epoch to data)
        }
    }

    fun finish() { packets.close() }

    fun enqueue(base64: String) {
        check(packets.trySend(generation.get() to base64).isSuccess)
    }

    fun interrupt() = synchronized(playbackLock) {
        generation.incrementAndGet()
        player?.apply { pause(); flush(); play() }
    }

    suspend fun play(usage: Int = AudioAttributes.USAGE_VOICE_COMMUNICATION, speed: Float = 1f) {
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(usage)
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
            for ((epoch, data) in packets) {
                if (generation.get() != epoch) continue
                val bytes = Base64.decode(data, Base64.DEFAULT)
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

    suspend fun record(rate: Int, speech: (Boolean) -> Unit, emit: (String) -> Unit) =
        recordPcm(rate, speech) { emit(Base64.encodeToString(it, Base64.NO_WRAP)) }

    /** The frame is reused after the callback returns. Offline ASR consumes it synchronously. */
    @SuppressLint("MissingPermission")
    suspend fun recordPcm(rate: Int, speech: (Boolean) -> Unit, emit: (ByteArray) -> Unit) {
        val chunk = ByteArray(rate / 50 * 2)
        val minimum = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        check(minimum > 0)
        val mic = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, maxOf(minimum, chunk.size * 5))
        var echo: AcousticEchoCanceler? = null
        try {
            echo = runCatching { AcousticEchoCanceler.create(mic.audioSessionId) }.getOrNull()
            echo?.enabled = true
            mic.startRecording()
            check(mic.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            val detector = SpeechActivity()
            while (currentCoroutineContext().isActive) {
                check(mic.read(chunk, 0, chunk.size, AudioRecord.READ_BLOCKING) == chunk.size)
                currentCoroutineContext().ensureActive()
                detector.accept(chunk)?.let(speech)
                emit(chunk)
            }
        } finally {
            echo?.release()
            mic.release()
        }
    }
}
