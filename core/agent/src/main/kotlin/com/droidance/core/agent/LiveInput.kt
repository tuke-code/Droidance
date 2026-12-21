// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.core.agent

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** A speaking user can hold an operation before their correction is transcribed.
 * A hold grants no authority. A persisted correction still cancels the old decision. */
class LiveInput(
    val hint: LiveLookahead? = null,
    private val onFirstDelivery: (() -> Unit)? = null
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<LiveInput>
    private val speaking = MutableStateFlow(false)
    fun hold() { speaking.value = true }
    fun release() { speaking.value = false }
    suspend fun awaitQuiet() {
        // Never resume an unconfirmed action if recognition loses the correction.
        if (speaking.value) kotlinx.coroutines.withTimeout(35_000) { speaking.first { !it } }
    }

    val firstDeliveryMs = java.util.concurrent.atomic.AtomicLong()

    fun recordFirstDelivery(elapsedMs: Long) {
        if (firstDeliveryMs.compareAndSet(0L, elapsedMs)) {
            onFirstDelivery?.invoke()
        }
    }
}
