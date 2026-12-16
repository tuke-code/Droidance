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
        for (i in pcm.indices step 2) {
            val sample = (pcm[i].toInt() and 255) or (pcm[i+1].toInt() shl 8)
            energy += sample.toDouble() * sample
        }
        val rms = kotlin.math.sqrt(energy * 2 / pcm.size)
        if (rms > maxOf(520.0, floor * 3)) {
            loud++
            quiet = 0
            if (!speaking && loud >= 4) {
                speaking = true
                return true
            }
        } else {
            loud = 0
            quiet++
            if (!speaking) floor += (rms - floor) * 0.04
            if (speaking && quiet >= 9) {
                speaking = false
                return false
            }
        }
        return null
    }
}
