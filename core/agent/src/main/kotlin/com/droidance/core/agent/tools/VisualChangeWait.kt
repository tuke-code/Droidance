// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.core.agent.tools

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** Compare against the decision frame, including changes that happened during inference. */
object VisualChangeWait {
    enum class Reason { CHANGED, TIMEOUT, UNAVAILABLE }
    data class Outcome(val reason: Reason, val samples: Int)

    suspend fun await(limitMs: Long, intervalMs: Long, quietFraction: Double,
        awaitNextSample: suspend (Long) -> Unit = { delay(it) }, samplePpm: suspend () -> Long?): Outcome {
        require(intervalMs > 0 && quietFraction in 0.0..1.0)
        var samples = 0
        val reason = withTimeoutOrNull(limitMs) {
            suspend fun probe(): Reason {
                while (true) {
                    val delta = samplePpm() ?: return Reason.UNAVAILABLE
                    samples++
                    if (delta > quietFraction * 1_000_000) return Reason.CHANGED
                    awaitNextSample(intervalMs)
                }
            }
            probe()
        }
        return Outcome(reason ?: Reason.TIMEOUT, samples)
    }
}
