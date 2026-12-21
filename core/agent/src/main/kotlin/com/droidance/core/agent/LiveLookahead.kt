// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.core.agent

import kotlinx.serialization.json.*
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** At most one read-only localization hint. Never pass provisional text or model prose
 * to the operator. The final decision must still use the verified, current observation. */
class LiveLookahead private constructor(
    private var frame: String?,
    private val value: String
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<LiveLookahead> {
        private fun normalize(text: String): String = buildString(text.length) {
            for (ch in text) {
                if (ch.isLetterOrDigit()) append(ch.lowercaseChar())
            }
        }

        fun verified(draft: String, final: String, frame: String, result: String, template: String): LiveLookahead? {
            val normalizedDraft = normalize(draft)
            if (normalizedDraft.isEmpty() || normalizedDraft != normalize(final) || frame.isBlank() || result.length > 80) return null
            val point = runCatching { Json.parseToJsonElement(result).jsonArray }.getOrNull() ?: return null
            if (point.size != 2) return null
            val values = point.map { element ->
                val number = element as? JsonPrimitive ?: return null
                if (number.isString) return null
                number.intOrNull?.takeIf { it in 0..1000 } ?: return null
            }
            return LiveLookahead(frame, template.replace("{x}", values[0].toString())
                .replace("{y}", values[1].toString()))
        }
    }

    @Synchronized
    fun consume(jpeg: String?): String {
        val expected = frame
        frame = null
        return if (expected != null && expected == jpeg) "\n$value\n" else ""
    }
}
