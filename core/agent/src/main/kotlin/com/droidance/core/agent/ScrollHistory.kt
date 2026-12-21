// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.core.agent

import kotlinx.serialization.json.*

/** Delivery facts for a single viewport geometry. A scroll alone never proves a new finding. */
internal class ScrollHistory(private val limit: Int) {
    private var last: String? = null
    private var count = 0
    private var reversals = 0

    fun reset() {
        last = null
        count = 0
        reversals = 0
    }

    private fun JsonObject.field(key: String) = (get(key) as? JsonPrimitive)?.content
    private fun opposite(direction: String?) = when (direction) {
        "down" -> "up"
        "up" -> "down"
        "left" -> "right"
        "right" -> "left"
        else -> null
    }

    fun record(actions: List<JsonObject>) {
        if (actions.isEmpty()) reset()
        for (action in actions) {
            if (action.field("op") in setOf("wait", "screenshot")) continue
            val next = action.field("direction")
            if (action.field("op") != "scroll" || opposite(next) == null) {
                reset()
                continue
            }
            if (last != null && last != next) {
                if (last == opposite(next)) reversals++ else reset()
            }
            last = next
            count++
        }
    }

    fun facts(): JsonObject? = if (count < 2) null else buildJsonObject {
        put("scrolls_since_checkpoint", count)
        put("last_direction", last)
        put("reversals", reversals)
    }

    /** Withhold one further reversal, then allow a grounded revisit after the new observation. */
    fun intercept(actions: List<JsonObject>): JsonObject? {
        if (reversals < limit) return null
        val next = actions.firstOrNull { it.field("op") !in setOf("wait", "screenshot") } ?: return null
        if (next.field("op") != "scroll" || next.field("direction") != opposite(last)) return null
        return facts().also { reset() }
    }
}
