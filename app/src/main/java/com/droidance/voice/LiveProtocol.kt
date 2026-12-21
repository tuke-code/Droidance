// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.voice

import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

internal sealed interface LiveEvent {
    data object Started : LiveEvent
    data object Ready : LiveEvent
    data object Interrupted : LiveEvent
    data object Failed : LiveEvent
    data class Caption(val text: String) : LiveEvent
    data class Audio(val base64: String) : LiveEvent
    data class CompletedTap(val call: Call) : LiveEvent
    data class Call(val id: String, val name: String, val arguments: JSONObject) : LiveEvent
}

private fun obj(vararg fields: Pair<String, Any>) = JSONObject().apply {
    fields.forEach { (key, value) -> put(key, value) }
}

private fun array(vararg items: Any) = JSONArray().apply { items.forEach { put(it) } }

private fun event(type: String) = obj("type" to type, "event_id" to UUID.randomUUID().toString())

/** One protocol per socket. Deliver inbound frames in WebSocket order. */
internal class LiveProtocol(val endpoint: LiveEndpoint) {
    private val provider = endpoint.provider
    val frameIntervalMs = when (provider) {
        "doubao" -> 510L
        "openai" -> 320L
        else -> 1010L
    }
    val inputRate = if (provider == "openai") 24000 else 16000
    val request: Request = Request.Builder().apply {
        require(endpoint.url.startsWith("wss://"))
        url(endpoint.url).keyId(endpoint.keyId)
        when (provider) {
            "gemini" -> header("x-goog-api-key", endpoint.key)
            "doubao" -> header("X-Api-Key", endpoint.key)
            "qwen", "openai" -> {
                url(build().url.newBuilder().setQueryParameter("model", endpoint.model).build())
                header("Authorization", "Bearer ${endpoint.key}")
            }
            else -> error("Unsupported live provider")
        }
    }.build()

    fun setup(instructions: String, tools: JSONArray): String {
        if (provider == "gemini") {
            val voice = obj("prebuiltVoiceConfig" to obj("voiceName" to endpoint.voice))
            val config = obj("responseModalities" to array("AUDIO"), "speechConfig" to obj("voiceConfig" to voice))
            // Gemini represents parameterless functions by omitting the schema.
            val declarations = JSONArray(tools.toString())
            for (i in 0 until declarations.length()) {
                val declaration = declarations.getJSONObject(i)
                if (declaration.optJSONObject("parameters")?.optJSONObject("properties")?.length() == 0) {
                    declaration.remove("parameters")
                }
            }
            val setup = obj(
                "model" to "models/${endpoint.model.removePrefix("models/")}",
                "systemInstruction" to obj("parts" to array(obj("text" to instructions))),
                "generationConfig" to config,
                // Audio + continuous screen frames can fill the context in minutes.
                "contextWindowCompression" to obj("slidingWindow" to obj()),
                "inputAudioTranscription" to obj(),
                "outputAudioTranscription" to obj(),
                "tools" to array(obj("functionDeclarations" to declarations))
            )
            return obj("setup" to setup).toString()
        }
        val functions = JSONArray()
        for (i in 0 until tools.length()) {
            functions.put(JSONObject(tools.getJSONObject(i).toString()).put("type", "function"))
        }
        val session = obj("instructions" to instructions, "tools" to functions)
        val audio = when (provider) {
            "openai" -> {
                session.put("type", "realtime").put("output_modalities", array("audio"))
                val pcm = obj("type" to "audio/pcm", "rate" to inputRate)
                obj(
                    "input" to obj("format" to pcm,
                        "turn_detection" to obj(
                        "type" to "server_vad", "create_response" to true, "interrupt_response" to true
                    )).apply {
                        if (endpoint.transcription.isNotBlank()) put("transcription", obj("model" to endpoint.transcription))
                    },
                    "output" to obj("format" to pcm, "voice" to endpoint.voice)
                )
            }
            "qwen" -> {
                session.put("modalities", array("text", "audio")).put("turn_detection", obj("type" to "semantic_vad"))
                session.put("input_audio_transcription", obj("model" to "qwen3-asr-flash-realtime"))
                obj(
                    "input" to obj("format" to obj(
                        "type" to "pcm", "sample_rate" to inputRate, "sample_format" to "s16le",
                        "channels" to 1, "packing" to "interleaved", "channel_layout" to "mono"
                    )),
                    "output" to obj("format" to obj("type" to "pcm", "sample_rate" to 24000), "voice" to endpoint.voice)
                )
            }
            else -> {
                session.put("model", endpoint.model)
                obj(
                    "input" to obj("format" to obj("type" to "pcm", "rate" to inputRate)),
                    "output" to obj("format" to obj("type" to "pcm_s16le", "rate" to 24000), "voice" to endpoint.voice)
                )
            }
        }
        session.put("audio", audio)
        if (provider == "doubao") {
            val video = obj("frame_format" to "JPEG", "frame_rate" to 2)
            return event("session.create").put("session", session).put("extension", obj("video" to video)).toString()
        }
        return event("session.update").put("session", session).toString()
    }

    private fun realtimeInput(field: String, mime: String, base64: String) =
        obj("realtimeInput" to obj(field to obj("mimeType" to mime, "data" to base64)))

    fun audio(base64: String): String = when (provider) {
        "gemini" -> realtimeInput("audio", "audio/pcm;rate=$inputRate", base64)
        else -> obj("type" to "input_audio_buffer.append", "audio" to base64)
    }.toString()

    fun image(base64: String): String = when (provider) {
        "gemini" -> realtimeInput("video", "image/jpeg", base64)
        "openai" -> {
            val content = obj("type" to "input_image", "image_url" to "data:image/jpeg;base64,$base64")
            event("conversation.item.create").put("item", obj(
                "type" to "message", "role" to "user", "content" to array(content)
            ))
        }
        else -> event("input_image_buffer.append").put("image", base64)
    }.toString()

    /** One response trigger per group, even for several independent taps. */
    fun results(calls: List<LiveEvent.Call>, outputs: List<String>): List<String> {
        require(calls.isNotEmpty() && calls.size == outputs.size)
        val items = JSONArray()
        for ((i, call) in calls.withIndex()) {
            val output = outputs[i]
            items.put(when (provider) {
                "gemini" -> obj("id" to call.id, "name" to call.name, "response" to obj("output" to output))
                "doubao" -> obj("call_id" to call.id, "role" to "tool",
                    "content" to array(obj("type" to "input_text", "text" to output)))
                else -> obj("type" to "function_call_output", "call_id" to call.id, "output" to output)
            })
        }
        return when (provider) {
            "gemini" -> listOf(obj("toolResponse" to obj("functionResponses" to items)).toString())
            "doubao" -> listOf(event("conversation.item.create").put("items", items).toString())
            else -> List(items.length()) { event("conversation.item.create").put("item", items.get(it)).toString() } +
                event("response.create").toString()
        }
    }

    private var subtitle = ""
    private var subtitleKey = ""
    private fun caption(key: String, text: String, complete: Boolean = false): LiveEvent.Caption {
        subtitle = (if (complete || key != subtitleKey) text else subtitle + text).takeLast(120)
        subtitleKey = if (complete) "" else key
        return LiveEvent.Caption(subtitle)
    }

    @Volatile private var interrupted = false
    private var responseId = ""
    private var emitted: LiveEvent.Call? = null

    fun localInterruption() {
        if (provider != "gemini") interrupted = true
    }

    fun parse(text: String): List<LiveEvent> = try {
        val frame = JSONObject(text)
        when {
            frame.has("error") -> listOf(LiveEvent.Failed)
            provider == "gemini" -> parseGemini(frame)
            else -> parseResponse(frame)
        }
    } catch (_: Exception) {
        listOf(LiveEvent.Failed)
    }

    private fun parseGemini(frame: JSONObject): List<LiveEvent> = buildList {
        val content = frame.optJSONObject("serverContent")
        if (frame.has("toolCallCancellation") || content?.optBoolean("interrupted") == true) {
            subtitleKey = ""
            add(LiveEvent.Interrupted)
            return@buildList
        }
        if (frame.has("setupComplete")) add(LiveEvent.Ready)
        for (key in listOf("inputTranscription", "outputTranscription")) {
            content?.optJSONObject(key)?.optString("text")?.takeIf(String::isNotBlank)?.let { add(caption(key, it)) }
        }
        if (content?.optBoolean("turnComplete") == true) subtitleKey = ""
        val parts = content?.optJSONObject("modelTurn")?.optJSONArray("parts")
        if (parts != null) for (i in 0 until parts.length()) {
            val data = parts.getJSONObject(i).optJSONObject("inlineData") ?: continue
            if (data.getString("mimeType").startsWith("audio/pcm")) add(LiveEvent.Audio(data.getString("data")))
        }
        val calls = frame.optJSONObject("toolCall")?.getJSONArray("functionCalls") ?: return@buildList
        for (i in 0 until calls.length()) {
            val call = calls.getJSONObject(i)
            add(call.checkedCall("id", if (call.has("args")) call.getJSONObject("args") else JSONObject()))
        }
    }

    private fun JSONObject.checkedCall(idField: String, arguments: JSONObject): LiveEvent.Call {
        val id = get(idField) as String
        val name = get("name") as String
        require(id.isNotBlank() && name.isNotBlank())
        return LiveEvent.Call(id, name, arguments)
    }

    private fun parseResponse(frame: JSONObject): List<LiveEvent> = buildList {
        val seed = provider == "doubao"
        when (frame.getString("type")) {
            "error", "session.closed" -> add(LiveEvent.Failed)
            "session.created" -> if (seed) add(LiveEvent.Ready)
            "session.updated" -> if (!seed) add(LiveEvent.Ready)
            "response.created" -> {
                check(interrupted || emitted == null)
                emitted = null
                responseId = frame.optJSONObject("response")?.optString("id").orEmpty()
                interrupted = false
                add(LiveEvent.Started)
            }
            "response.canceled", "input_audio_buffer.speech_started" -> {
                interrupted = true
                add(LiveEvent.Interrupted)
            }
            "conversation.item.input_audio_transcription.completed" ->
                frame.optString("transcript").takeIf(String::isNotBlank)?.let { add(caption("input", it, true)) }
            "conversation.item.input_audio_transcription.delta", "response.audio_transcript.delta",
            "response.output_audio_transcript.delta" ->
                frame.optString("delta").takeIf(String::isNotEmpty)?.let { add(caption(frame.optString("item_id") + frame.getString("type"), it)) }
            "response.audio.delta", "response.output_audio.delta" ->
                if (!interrupted) add(LiveEvent.Audio(frame.getString("delta")))
            // Only a sealed first item of this exact response can run before response.done.
            // Deltas, unfinished items, confirmation requests and dependent steps wait.
            "response.output_item.done" -> if (!seed && !interrupted && emitted == null &&
                responseId.isNotBlank() && frame.opt("response_id") == responseId && frame.opt("output_index") == 0) {
                val item = frame.getJSONObject("item")
                if (item.opt("status") == "completed" && item.opt("type") == "function_call") {
                    val call = calls(array(item)).single()
                    if (call.name == "tap" && LiveActions.validate(call) && !LiveActions.requiresConfirmation(call)) {
                        emitted = call
                        add(LiveEvent.CompletedTap(call))
                    }
                }
            }
            "response.function_call_arguments.done" ->
                if (seed && !interrupted) addAll(calls(frame.getJSONArray("items")))
            "response.done" -> if (!seed && !interrupted) {
                val response = frame.getJSONObject("response")
                when (response.getString("status")) {
                    "completed" -> {
                        val finished = calls(response.getJSONArray("output"))
                        emitted?.let { sent ->
                            val first = finished.first()
                            check(response.opt("id") == responseId && first.id == sent.id && first.name == sent.name &&
                                Json.parseToJsonElement(first.arguments.toString()) == Json.parseToJsonElement(sent.arguments.toString()))
                        }
                        addAll(finished)
                    }
                    "cancelled", "canceled" -> add(LiveEvent.Interrupted)
                    else -> add(LiveEvent.Failed)
                }
                responseId = ""
                emitted = null
            }
        }
    }

    private fun calls(items: JSONArray) = buildList {
        for (i in 0 until items.length()) {
            val item = items.getJSONObject(i)
            if (provider != "doubao" && item.optString("type") != "function_call") continue
            if (item.has("status")) require(item.getString("status") == "completed")
            val args = Json.parseToJsonElement(item.get("arguments") as String).jsonObject
            add(item.checkedCall("call_id", JSONObject(args.toString())))
        }
    }
}
