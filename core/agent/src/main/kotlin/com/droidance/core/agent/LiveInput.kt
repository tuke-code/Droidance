// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.core.agent

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** A speaking user can hold an operation before their correction is transcribed.
 * A hold grants no authority. A persisted correction still cancels the old decision. */
class LiveInput(
    val hint: LiveLookahead? = null,
    private val onFirstDelivery: (() -> Unit)? = null
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<LiveInput>
    enum class HoldReason { VOICE, TOUCH }

    private val holdLock = Any()
    private var voiceHeld = false
    private var touchHeld = false
    private val held = MutableStateFlow(false)

    /** Set before releasing a hold if an existing decision needs a fresh frame. */
    val observationRefreshPending = AtomicBoolean()

    val holdReason: HoldReason?
        get() = synchronized(holdLock) {
            when {
                touchHeld -> HoldReason.TOUCH
                voiceHeld -> HoldReason.VOICE
                else -> null
            }
        }

    private fun updateHeld() {
        held.value = voiceHeld || touchHeld
    }

    fun hold() = synchronized(holdLock) { voiceHeld = true; updateHeld() }
    fun release() = synchronized(holdLock) { voiceHeld = false; updateHeld() }
    fun holdTouch() = synchronized(holdLock) { touchHeld = true; updateHeld() }
    fun releaseTouch() = synchronized(holdLock) { touchHeld = false; updateHeld() }

    suspend fun awaitQuiet() {
        // Never resume an unconfirmed action if recognition loses the correction.
        if (held.value) kotlinx.coroutines.withTimeout(35_000) { held.first { !it } }
    }

    val firstDeliveryMs = java.util.concurrent.atomic.AtomicLong()

    fun recordFirstDelivery(elapsedMs: Long) {
        if (firstDeliveryMs.compareAndSet(0L, elapsedMs)) {
            onFirstDelivery?.invoke()
        }
    }
}
