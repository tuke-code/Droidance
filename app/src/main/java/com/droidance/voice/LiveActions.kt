// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice

import android.os.Bundle
import com.droidance.core.agent.tools.ModelCoordinateMapper.Point
import org.json.JSONArray
import org.json.JSONObject

/** A closed, typed subset of display input. No arbitrary keys, intents or shell commands. */
internal object LiveActions {
    private val fields = mapOf("tap" to listOf("x", "y"), "swipe" to listOf("x", "y", "toX", "toY"),
        "highlight" to listOf("x", "y", "text"), "arrow" to listOf("x", "y", "toX", "toY"),
        "back" to emptyList(), "text" to listOf("text"))

    fun declarations() = JSONArray().apply {
        fields.forEach { (name, keys) ->
            val props = JSONObject()
            keys.forEach { key ->
                props.put(key, JSONObject().put("type", if (key == "text") "string" else "integer"))
            }
            if (name == "tap") props.put("target_id", JSONObject().put("type", "string"))
            props.put("risk", JSONObject().put("type", "string")
                .put("enum", JSONArray(listOf("routine", "high", "uncertain"))))
            props.put("reason", JSONObject().put("type", "string"))
            val schema = JSONObject().put("type", "object").put("properties", props)
            schema.put("required", JSONArray(if (name == "tap") listOf("risk") else keys + "risk"))
            put(JSONObject().put("name", name).put("description", "Android $name").put("parameters", schema))
        }
    }

    fun validate(call: LiveEvent.Call): Boolean {
        val args = call.arguments
        val keys = if (call.name == "tap" && args.has("target_id")) listOf("target_id")
            else fields[call.name] ?: return false
        if (call.id.isBlank() || args.opt("risk") !in setOf("routine", "high", "uncertain")) return false
        if (args.length() != keys.size + (if (args.has("reason")) 2 else 1)) return false
        val reason = args.opt("reason")
        if (args.has("reason") && (reason !is String || reason.length > 160 || reason.any(Char::isISOControl))) return false
        if (requiresConfirmation(call) && (reason !is String || reason.isBlank())) return false
        if (call.name == "highlight" && args.optString("text").length > 32) return false
        if (call.name in setOf("highlight", "arrow") && requiresConfirmation(call)) return false
        return keys.all { key ->
            val value = call.arguments.opt(key)
            if (key == "target_id") value is String && value.length in 1..19 && value.all { it in '0'..'9' }
            else if (key == "text") value is String && value.isNotBlank() && value.length <= 256 && value.none(Char::isISOControl)
            else value is Int && value in 0..1000
        }
    }

    fun resolve(call: LiveEvent.Call, points: Map<String, Point>): LiveEvent.Call? {
        if (!validate(call)) return null
        if (!call.arguments.has("target_id")) return call
        val point = points[call.arguments.getString("target_id")] ?: return null
        val args = JSONObject(call.arguments.toString())
        args.remove("target_id")
        return call.copy(arguments = args.put("x", point.x).put("y", point.y)).takeIf(::validate)
    }

    fun requiresConfirmation(call: LiveEvent.Call) = call.arguments.opt("risk") != "routine"

    fun payload(id: String, call: LiveEvent.Call): Bundle {
        require(validate(call) && !call.arguments.has("target_id"))
        return Bundle().apply {
            putString("id", id)
            putString("op", call.name)
            fields.getValue(call.name).forEach {
                if (it == "text") putString(it, call.arguments.getString(it))
                else putInt(it, call.arguments.getInt(it))
            }
        }
    }
}
