// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice

import android.os.SystemClock

/** Elapsed time only. The audio detector requires seven quiet 20 ms frames. */
internal class ComboTiming(private val now: () -> Long = SystemClock::elapsedRealtime) {
    private var pendingEnd = 0L
    private var end = 0L
    private var final = 0L
    private var action = 0L
    private var audio = 0L
    private var complete = 0L

    @Synchronized fun quiet() { pendingEnd = now() - 140 }
    @Synchronized fun submitted() {
        final = now()
        end = pendingEnd
        pendingEnd = 0
        if (end <= complete || end > final || final - end > 10_000) end = 0
        action = 0
        audio = 0
        complete = 0
    }
    @Synchronized fun delivered(at: Long) { if (at >= final && action == 0L) action = at }
    @Synchronized fun firstAudio() { if (audio == 0L) audio = now() }
    @Synchronized fun finished() { complete = now() }
    @Synchronized fun values(): Array<String> {
        fun span(start: Long, stop: Long) = if (start > 0 && stop >= start) (stop - start).toString() else "–"
        return arrayOf(span(end, final), span(final, action), span(final, audio), span(final, complete))
    }
}
