// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.core.agent

import com.droidance.core.agent.event.ActionDeliveryEvidence
import com.droidance.core.agent.event.GoalProgressEvidence
import com.droidance.core.agent.event.ToolExecutionResult
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlin.math.abs

/** Remember only taps with a known pre-input frame, never model proposals or inferred batch steps. */
internal class RouteCycleGuard(private val policy: ObservationRecoveryPolicy) {
    private data class Tap(val x: Int, val y: Int, val view: ScreenChangeSignature, val fingerprint: Long?)
    private val taps = ArrayDeque<Tap>()
    private var pendingEntry: Tap? = null
    private val returned = ArrayDeque<Tap>()
    val hasCandidate get() = taps.size >= 4 || returned.size >= 2

    fun reset() {
        taps.clear()
        pendingEntry = null
        returned.clear()
    }

    private fun JsonObject.operation() = (get("op") as? JsonPrimitive)?.content

    private fun tap(action: JsonObject, view: ScreenChangeSignature?, fingerprint: Long?): Tap? {
        if (view == null || action.operation() != "click") return null
        val x = (action["x"] as? JsonPrimitive)?.intOrNull ?: return null
        val y = (action["y"] as? JsonPrimitive)?.intOrNull ?: return null
        return Tap(x, y, view, fingerprint)
    }

    fun record(actions: List<JsonObject>, result: ToolExecutionResult, view: ScreenChangeSignature?, fingerprint: Long?) {
        if (result.actionEvidence?.goalProgress == GoalProgressEvidence.GOAL_PROGRESS) {
            reset()
            return
        }
        val completed = result.metrics["batch_completed_actions"]?.toInt()
            ?: if (result.actionEvidence?.delivery == ActionDeliveryEvidence.ACTION_DELIVERED) actions.size else return
        if (completed == 0) return
        if (completed !in 1..actions.size ||
            result.metrics["batch_requested_actions"]?.let { it != actions.size.toLong() } == true) {
            reset()
            return
        }
        val inputs = actions.take(completed).filterNot { it.operation() in setOf("wait", "screenshot") }
        if (inputs.isEmpty()) return
        val input = inputs.singleOrNull()
        if (input?.operation() == "press_key" && (input["key"] as? JsonPrimitive)?.content == "BACK") {
            val entry = pendingEntry
            if (entry != null) {
                if (returned.size >= 2) returned.removeFirst()
                returned.addLast(entry)
            } else returned.clear()
            pendingEntry = null
            return
        }
        if (pendingEntry != null || input?.operation() != "click") returned.clear()
        pendingEntry = null
        if (inputs.all { it.operation() in setOf("scroll", "swipe", "press_key") }) return
        val next = input?.let { tap(it, view, fingerprint) } ?: return reset()
        pendingEntry = next
        if (taps.size >= policy.historyLimit) taps.removeFirst()
        taps.addLast(next)
    }

    private fun Tap.near(other: Tap, tolerance: Int) =
        abs(x - other.x) <= tolerance && abs(y - other.y) <= tolerance

    private fun Tap.similar(other: Tap): Boolean {
        val fraction = view.changedFraction(other.view, policy.effectChannelDelta) ?: return false
        return fraction < policy.effectChangeFraction ||
            (fraction < 0.08 && fingerprint != null && other.fingerprint != null &&
                java.lang.Long.bitCount(fingerprint xor other.fingerprint) <= policy.maxFingerprintDistance)
    }

    /** Location recurrence is advisory on dynamic pages. It cannot identify a control by itself. */
    fun recurrence(): JsonObject? {
        val recent = taps.lastOrNull() ?: return null
        val hits = taps.count { it.near(recent, policy.coordinateTolerance) }
        if (hits < policy.stationaryTapLimit) return null
        return buildJsonObject {
            put("last_tap_nearby_deliveries", JsonPrimitive(hits))
            put("recent_taps", JsonPrimitive(taps.size))
        }
    }

    /** Two complete routes must agree before blocking a third entry at the same unchanged control. */
    fun period(actions: List<JsonObject>, view: ScreenChangeSignature?, fingerprint: Long?): Int? {
        if (!hasCandidate) return null
        val first = actions.firstOrNull { it.operation() !in setOf("wait", "screenshot") } ?: return null
        val next = tap(first, view, fingerprint) ?: return null
        val tolerance = policy.coordinateTolerance
        fun entry(t: Tap) = next.near(t, tolerance) && next.similar(t) &&
            next.view.unchangedAround(t.view, next.x, next.y, tolerance, policy.effectChannelDelta)
        if (pendingEntry == null && returned.size == 2 && returned.all(::entry)) return 1
        return (2..minOf(4, taps.size / 2)).firstOrNull { period ->
            val start = taps.size - 2 * period
            val middle = start + period
            entry(taps[start]) && entry(taps[middle]) &&
                (1 until period).any {
                    val away = taps[middle + it]
                    !next.near(away, tolerance) && !next.similar(away)
                } &&
                (1 until period).all {
                    val a = taps[start + it]
                    val b = taps[middle + it]
                    a.near(b, 3 * tolerance) && a.similar(b)
                }
        }
    }
}
