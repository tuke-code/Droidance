// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.voice

import kotlinx.serialization.json.*
import okhttp3.Request

/** Soniox sends new final tokens plus a replacement provisional suffix on each update. */
internal class SonioxStream(
    private val onPartial: (String) -> Unit,
    private val onFinal: (String) -> Unit,
    private val onStable: (String) -> Unit,
    private val onEmpty: () -> Unit = {}
) {
    private val settled = StringBuilder()
    private var caption = ""
    private var prefix = ""

    fun receive(text: String) {
        val frame = Json.parseToJsonElement(text).jsonObject
        check(!frame.containsKey("error_code") && !frame.containsKey("error_message"))
        check(frame["finished"]?.jsonPrimitive?.booleanOrNull != true)
        val tokens = frame["tokens"]?.jsonArray ?: return
        val interim = StringBuilder()
        for (token in tokens) {
            val item = token.jsonObject
            val word = item.getValue("text").jsonPrimitive.also { require(it.isString) }.content
            val final = item.getValue("is_final").jsonPrimitive.boolean
            when (word) {
                "<end>", "<fin>" -> {
                    if (!final) continue
                    val spoken = settled.toString().trim()
                    settled.clear()
                    interim.clear()
                    prefix = ""
                    caption = ""
                    if (spoken.isNotEmpty()) onFinal(spoken) else onEmpty()
                }
                else -> if (final) settled.append(word) else interim.append(word)
            }
            check(settled.length + interim.length <= 16_384)
        }
        val stable = settled.toString().trim()
        val current = (settled.toString() + interim).trim()
        if (caption != current) {
            caption = current
            onPartial(current)
        }
        if (prefix != stable) {
            prefix = stable
            onStable(stable)
        }
    }

    companion object {
        fun request(endpoint: SpeechEndpoint): Request {
            require(endpoint.url.startsWith("wss://") && endpoint.key.isNotBlank())
            return Request.Builder().url(endpoint.url).keyId(endpoint.keyId).header("Authorization", "Bearer ${endpoint.key}").build()
        }

        fun configuration(model: String) = buildJsonObject {
            put("model", model)
            put("audio_format", "pcm_s16le")
            put("sample_rate", 16000)
            put("num_channels", 1)
            put("enable_endpoint_detection", true)
            put("max_endpoint_delay_ms", 1000)
        }.toString()
    }
}
