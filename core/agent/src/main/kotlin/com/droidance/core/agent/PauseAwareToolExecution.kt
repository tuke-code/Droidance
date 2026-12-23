// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.core.agent

import com.droidance.core.agent.*

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first

class ManualToolPauseException(cause: Throwable? = null) :
    IllegalStateException("Tool interrupted by explicit manual pause; effect is unknown", cause)

/** Cancel the in-flight operation without cancelling its owning task or replaying it. */
object PauseAwareToolExecution {
    suspend fun <T> run(paused: StateFlow<Boolean>, shouldInterrupt: () -> Boolean = { true }, operation: suspend () -> T): T = supervisorScope {
        if (paused.value && shouldInterrupt()) throw ManualToolPauseException()
        var interrupted = false
        val pending = async(start = CoroutineStart.LAZY) { operation() }
        val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
            paused.first { it && shouldInterrupt() }
            interrupted = true
            pending.cancel(CancellationException("manual pause"))
        }
        try {
            pending.await()
        } catch (error: CancellationException) {
            currentCoroutineContext().ensureActive()
            if (interrupted) throw ManualToolPauseException(error)
            throw error
        } finally {
            watcher.cancel()
        }
    }
}

internal class UserSteerCancellation : CancellationException("User changed the active task")

/** A durable steer interrupts one operation, never its turn, Phase A, or unrelated provider calls. */
class UserSteerSignal private constructor(private val pending: StateFlow<Boolean>) :
    kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    // Share a single cause so batch receipts survive a race between dispatch and the watcher.
    private val cancellation = UserSteerCancellation()

    suspend fun ensureCurrent() {
        val live = currentCoroutineContext()[LiveInput]
        live?.awaitQuiet()
        if (pending.value || live?.observationRefreshPending?.get() == true) throw cancellation
    }

    companion object Key : kotlin.coroutines.CoroutineContext.Key<UserSteerSignal> {
        internal suspend fun <T> run(pending: StateFlow<Boolean>?, operation: suspend () -> T): T {
            if (pending == null) return operation()
            val signal = UserSteerSignal(pending)
            return supervisorScope {
                val active = async(signal, start = CoroutineStart.LAZY) {
                    signal.ensureCurrent()
                    operation()
                }
                val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
                    pending.first { it }
                    active.cancel(signal.cancellation)
                }
                try {
                    active.await()
                } finally {
                    watcher.cancel()
                }
            }
        }
    }
}
