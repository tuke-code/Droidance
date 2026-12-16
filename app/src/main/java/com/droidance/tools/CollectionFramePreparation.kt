// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.tools

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.supervisorScope

/** Scale the first candidate while the device verifies rendering and computes its
 * fingerprint. Only the selected immutable frame may enter the capture budget. */
internal suspend fun <F : Any, O, P> prepareCollectionFrame(
    capture: suspend ((F) -> Unit) -> O,
    selected: () -> F?,
    prepare: (F) -> P,
    onPrepared: (Boolean) -> Unit
): Triple<O, F?, P?> = supervisorScope {
    var candidate: F? = null
    var work: Deferred<P>? = null
    val observation = capture { frame ->
        // A late page update may produce several recaptures. Bound speculative
        // allocation to one image and discard it if the final frame differs.
        if (work == null) {
            candidate = frame
            work = async(Dispatchers.Default) { prepare(frame) }
        }
    }
    val frame = selected()
    val pending = work
    val matched = pending != null && candidate === frame
    val prepared = if (matched) {
        checkNotNull(pending).await()
    } else {
        pending?.cancelAndJoin()
        ensureActive()
        frame?.let(prepare)
    }
    ensureActive()
    onPrepared(matched)
    Triple(observation, frame, prepared)
}
