// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.core.agent

import com.droidance.core.agent.tools.ModelCoordinateMapper
import com.droidance.core.agent.tools.ModelCoordinateMapper.Point
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlin.math.abs

/** Two delivered taps in one area took the screen A -> B -> A. Keep other targets available. */
internal class TapCycleGuard(private val policy: ObservationRecoveryPolicy) {
    private data class Frame(val id: String, val hash: String, val signature: ScreenChangeSignature)
    private data class Tap(val before: Frame, val point: Point)
    private data class Return(val first: Tap, val second: Tap, val after: Frame)

    private var frame: Frame? = null
    private var pending: Tap? = null
    private var previous: Tap? = null
    private var returned: Return? = null
    var rejections = 0
        private set

    val active get() = returned != null
    val observationIds get() = returned?.let {
        listOf(it.first.before.id, it.second.before.id, it.after.id)
    }.orEmpty()

    fun lastPixel(size: Pair<Int, Int>?): Point? {
        val point = returned?.second?.point ?: return null
        return size?.let { ModelCoordinateMapper.normalizedToFrame(point.x, point.y, it) }
    }

    private fun Point.near(other: Point) = abs(x - other.x) <= policy.coordinateTolerance &&
        abs(y - other.y) <= policy.coordinateTolerance

    private fun Frame.matches(other: Frame) = hash == other.hash ||
        signature.changedFraction(other.signature, policy.effectChannelDelta)
            ?.let { it < policy.effectChangeFraction } == true

    private fun returnedToEarlierView(beforeFirst: Frame, beforeSecond: Frame, afterSecond: Frame): Boolean {
        if (beforeFirst.matches(afterSecond)) return true
        val toggleDelta = beforeFirst.signature.changedFraction(beforeSecond.signature, policy.effectChannelDelta)
            ?: return false
        val returnDelta = beforeFirst.signature.changedFraction(afterSecond.signature, policy.effectChannelDelta)
            ?: return false
        // A transient spinner or ad banner can differ slightly across A -> B -> A while the layout itself reversed.
        return toggleDelta >= 0.15 && returnDelta < 0.08 && returnDelta * 3.0 < toggleDelta
    }

    private fun resetSequence() {
        pending = null
        previous = null
        returned = null
        rejections = 0
    }

    fun observe(id: String, hash: String?, signature: ScreenChangeSignature?) {
        val last = frame
        if (hash == null || signature == null) {
            frame = null
            resetSequence()
            return
        }
        val now = Frame(id, hash, signature)
        frame = now
        val tap = pending
        if (tap == null) {
            // A passive read of the same viewport neither advances nor unlocks the sequence.
            if (last != null && !now.matches(returned?.after ?: last)) resetSequence()
            return
        }
        if (tap.before.id == id) return
        pending = null
        val first = previous
        if (tap.before.signature.width != signature.width || tap.before.signature.height != signature.height ||
            tap.before.matches(now)) {
            previous = null
            return
        }
        if (first != null && tap.point.near(first.point) && returnedToEarlierView(first.before, tap.before, now)) {
            returned = Return(first, tap, now)
            previous = null
        } else previous = tap
    }

    private fun target(action: JsonObject): Point? {
        val x = (action["x"] as? JsonPrimitive)?.intOrNull ?: return null
        val y = (action["y"] as? JsonPrimitive)?.intOrNull ?: return null
        return Point(x, y)
    }

    /** Only independently observed changes count. A batch of taps has just one after-frame. */
    fun delivered(actions: List<JsonObject>) {
        val before = frame
        val point = actions.firstOrNull()?.let(::target)
        if (before == null || point == null || pending != null || actions.any {
                it["op"] != JsonPrimitive("click") || target(it)?.near(point) != true
            }) {
            resetSequence()
            return
        }
        returned = null
        rejections = 0
        pending = Tap(before, point)
    }

    fun blocks(actions: List<JsonObject>): Boolean {
        val cycle = returned ?: return false
        return actions.any {
            val point = target(it) ?: return@any false
            point.near(cycle.first.point) || point.near(cycle.second.point)
        }
    }

    fun rejected(actions: List<JsonObject>) {
        if (blocks(actions)) rejections++
    }
}
