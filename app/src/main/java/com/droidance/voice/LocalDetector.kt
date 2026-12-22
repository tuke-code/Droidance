// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice

import android.content.Context
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal fun ByteArray.pcmFloats(): FloatArray {
    val samples = ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
    return FloatArray(samples.remaining()) { samples.get() / 32768f }
}

/** One stateful Silero session per microphone. The recognizer owns the audio buffer. */
internal class LocalDetector(context: Context, silenceSeconds: Float) : AutoCloseable {
    private val vad = Vad(context.assets, VadModelConfig().apply {
        sampleRate = 16000
        numThreads = 1
        sileroVadModelConfig.apply {
            model = "silero_vad.onnx"
            windowSize = 512
            threshold = 0.5f
            minSpeechDuration = 0.096f
            minSilenceDuration = silenceSeconds
            maxSpeechDuration = 30f
        }
    })
    private var speaking = false

    fun accept(frame: ByteArray): Boolean? {
        vad.acceptWaveform(frame.pcmFloats())
        while (!vad.empty()) vad.pop()
        val active = vad.isSpeechDetected()
        if (active == speaking) return null
        speaking = active
        return active
    }

    override fun close() = vad.release()
}
