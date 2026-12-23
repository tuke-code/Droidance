// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.core.agent.tools

import com.droidance.core.agent.tools.*

import com.droidance.core.model.llm.models.ToolParameter
import kotlinx.serialization.json.*

/** One primitive shape for a screen action group of any length. */
object ScreenActionBatchProtocol {
    val actionFields = linkedMapOf(
        "click" to setOf("op", "x", "y", "coordinate_ref"),
        "type_text" to setOf("op", "text", "clear", "method", "x", "y"),
        "press_key" to setOf("op", "key"),
        "scroll" to setOf("op", "direction", "amount", "speed", "region"),
        "swipe" to setOf("op", "startX", "startY", "endX", "endY", "duration"),
        "drag" to setOf("op", "startX", "startY", "endX", "endY", "duration", "repeat", "region"),
        "path" to setOf("op", "points", "duration"),
        "wait" to setOf("op", "ms", "until"),
        "screenshot" to setOf("op"),
        // High-level actions that the planner expands into the primitives above.
        "visit" to setOf("op", "x", "y"),
        "collect" to setOf("op", "direction", "amount", "speed", "region", "pages")
    )
    val operations: List<String> get() = actionFields.keys.toList()

    fun parameters(clearDescription: String) = linkedMapOf(
        "op" to ToolParameter("string", "Screen op. visit opens target, captures and presses BACK; collect captures current view then scrolls/captures additional pages in one batch and returns all screenshots together for batch summary.", true, operations),
        "coordinate_ref" to ToolParameter("string", "For click in a crop: crop_ref from android_read(crop); use x,y in 0..1000 within that crop.", false),
        "x" to ToolParameter("integer", "Target X in 0..1000 (0=left, 1000=right).", false, minimum = 0, maximum = 1000),
        "y" to ToolParameter("integer", "Target Y in 0..1000 (0=top, 1000=bottom).", false, minimum = 0, maximum = 1000),
        "text" to ToolParameter("string", "Input text.", false, requiredWhen = mapOf("op" to listOf("type_text"))),
        "clear" to ToolParameter("boolean", clearDescription, false, requiredWhen = mapOf("op" to listOf("type_text"))),
        "method" to ToolParameter("string", "Text method: shortcut (default Ctrl+V) or paste_key.", false, listOf(TextInputMethod.SHORTCUT.wireName, TextInputMethod.PASTE_KEY.wireName)),
        "key" to ToolParameter("string", "Android KeyEvent name (e.g. ENTER, BACK, DEL).", false, requiredWhen = mapOf("op" to listOf("press_key"))),
        "direction" to ToolParameter("string", "Viewport direction: down reveals lower content; up reveals higher.", false, listOf("up", "down", "left", "right"), requiredWhen = mapOf("op" to listOf("scroll", "collect"))),
        "amount" to ToolParameter("string", "Scroll distance (prefer large for list scanning; default medium).", false, listOf("small", "medium", "large", "full")),
        "speed" to ToolParameter("string", "Scroll speed (default normal).", false, listOf("slow", "normal", "fast")),
        "region" to ToolParameter("object", "Optional normalized 0..1000 bounds for a sub-pane or drag control.", false,
            properties = listOf("left", "top", "right", "bottom").associateWith {
                ToolParameter("integer", "Normalized bound (0..1000).", true, minimum = 0, maximum = 1000)
            }, additionalProperties = false),
        "pages" to ToolParameter("integer", "Pages for collect (2..limit, default 3; use 4..6 for multi-page lists).", false),
        "until" to ToolParameter("string", "Wait for visual change up to ms. Use alone without wait_for_frame_ms or effect_key.", false, listOf("change")),
        "ms" to ToolParameter("integer", "Wait ms.", false),
        "startX" to ToolParameter("integer", "Start X (0..1000).", false, minimum = 0, maximum = 1000, requiredWhen = mapOf("op" to listOf("swipe", "drag"))),
        "startY" to ToolParameter("integer", "Start Y (0..1000).", false, minimum = 0, maximum = 1000, requiredWhen = mapOf("op" to listOf("swipe", "drag"))),
        "endX" to ToolParameter("integer", "End X (0..1000).", false, minimum = 0, maximum = 1000, requiredWhen = mapOf("op" to listOf("swipe", "drag"))),
        "endY" to ToolParameter("integer", "End Y (0..1000).", false, minimum = 0, maximum = 1000, requiredWhen = mapOf("op" to listOf("swipe", "drag"))),
        "duration" to ToolParameter("integer", "Duration in ms.", false),
        "repeat" to ToolParameter("integer", "Drag repetitions (default 1).", false),
        "points" to ToolParameter("array", "2..128 normalized 0..1000 points for op=path.", false,
            items = ToolParameter("object", "Point.", properties = linkedMapOf(
                "x" to ToolParameter("integer", "Normalized X (0..1000).", minimum = 0, maximum = 1000),
                "y" to ToolParameter("integer", "Normalized Y (0..1000).", minimum = 0, maximum = 1000)
            ), additionalProperties = false), requiredWhen = mapOf("op" to listOf("path")))
    ).mapValues { (name, field) ->
        if (name == "op") field else field.copy(allowedWhen = mapOf(
            "op" to actionFields.filterValues { name in it }.keys.toList()
        ))
    }

    /** The same primitive identity is used by execution, history and presentation. */
    fun primitive(action: JsonObject): JsonObject? =
        action.takeIf { (it["op"] as? JsonPrimitive)?.contentOrNull in actionFields }
}
