// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice

/** Local onset signal only. It may interrupt, never authorize input or finalize a transcript. */
internal class SpeechActivity {
    private var floor = 140.0
    private var loud = 0
    private var quiet = 0
    private var speaking = false

    fun accept(pcm: ByteArray): Boolean? {
        var energy = 0.0
        var peak = 0
        for (i in pcm.indices step 2) {
            val sample = (pcm[i].toInt() and 255) or (pcm[i+1].toInt() shl 8)
            peak = maxOf(peak, kotlin.math.abs(sample))
            energy += sample.toDouble() * sample
        }
        val rms = kotlin.math.sqrt(energy * 2 / pcm.size)
        // Hysteresis keeps quiet syllables in the same utterance. Clear, modulated
        // speech can cut playback in three 20 ms frames. Impulses cannot trigger alone.
        val threshold = if (speaking) maxOf(320.0, floor * 2) else maxOf(520.0, floor * 3)
        if (rms > threshold) {
            loud++
            quiet = 0
            val onset = if (rms > threshold * 2 && peak > rms * 1.5) 3 else 4
            if (!speaking && loud >= onset) {
                speaking = true
                return true
            }
        } else {
            loud = 0
            quiet++
            if (!speaking) floor += (rms - floor) * 0.04
            if (speaking && quiet >= 7) {
                speaking = false
                return false
            }
        }
        return null
    }
}
