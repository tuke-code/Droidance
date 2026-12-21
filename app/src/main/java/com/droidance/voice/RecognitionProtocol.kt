// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice

import kotlinx.serialization.json.*
import okhttp3.Request
import okhttp3.WebSocket
import okio.Buffer
import okio.ByteString
import okio.GzipSource
import okio.buffer
import java.util.UUID

internal class RecognitionProtocol(
    private val provider: AsrProvider,
    private val endpoint: SpeechEndpoint,
    private val onPartial: (String) -> Unit,
    private val onFinal: (String) -> Unit,
    private val onStable: (String) -> Unit,
    private val onEmpty: () -> Unit = {}
) {
    private val soniox = SonioxStream(onPartial, onFinal, onStable, onEmpty)
    private val completed = mutableSetOf<String>()
    private val buffered = Buffer()
    private var lastEnd = -1L
    private var preview = ""
    private var prefix = ""

    val request: Request = when (provider) {
        AsrProvider.SONIOX -> SonioxStream.request(endpoint)
        AsrProvider.QWEN -> SonioxStream.request(endpoint).let {
            it.newBuilder().url(it.url.newBuilder().setQueryParameter("model", endpoint.model).build()).build()
        }
        AsrProvider.DOUBAO -> {
            require(endpoint.url.startsWith("wss://") && endpoint.key.isNotBlank())
            Request.Builder().url(endpoint.url).keyId(endpoint.keyId)
                .header("X-Api-Key", endpoint.key)
                .header("X-Api-Resource-Id", endpoint.model)
                .header("X-Api-Request-Id", UUID.randomUUID().toString())
                .build()
        }
    }

    private fun qwen(type: String, body: JsonObjectBuilder.() -> Unit) = buildJsonObject {
        put("event_id", UUID.randomUUID().toString())
        put("type", type)
        body()
    }.toString()

    // Each socket gets its own parser, partial buffer and deduplication state.
    fun open(socket: WebSocket): Boolean = when (provider) {
        AsrProvider.SONIOX -> socket.send(SonioxStream.configuration(endpoint.model))
        AsrProvider.QWEN -> socket.send(qwen("session.update") {
            putJsonObject("session") {
                put("input_audio_format", "pcm")
                put("sample_rate", 16000)
                putJsonObject("turn_detection") {
                    put("type", "server_vad")
                    put("threshold", 0.0)
                    put("silence_duration_ms", 500)
                }
            }
        })
        AsrProvider.DOUBAO -> socket.send(seedPacket(1, Buffer().writeUtf8(buildJsonObject {
            putJsonObject("user") { put("uid", UUID.randomUUID().toString()) }
            putJsonObject("audio") {
                put("format", "pcm")
                put("codec", "raw")
                put("rate", 16000)
                put("bits", 16)
                put("channel", 1)
            }
            putJsonObject("request") {
                put("model_name", "bigmodel")
                put("show_utterances", true)
                put("result_type", "single")
                put("enable_itn", true)
                put("enable_punc", true)
                put("end_window_size", 800)
            }
        }.toString()).readByteString()))
    }

    fun send(socket: WebSocket, pcm: ByteString): Boolean {
        if (provider == AsrProvider.SONIOX) return socket.send(pcm)
        // 16 kHz mono signed PCM: 100 ms per provider packet, local VAD stays at 20 ms.
        buffered.write(pcm)
        while (buffered.size >= 3200) {
            val bytes = buffered.readByteString(3200)
            val ok = if (provider == AsrProvider.QWEN)
                socket.send(qwen("input_audio_buffer.append") { put("audio", bytes.base64()) })
            else socket.send(seedPacket(2, bytes))
            if (!ok) return false
        }
        return true
    }

    private fun seedPacket(type: Int, payload: ByteString): ByteString = Buffer()
        .writeByte(0x11).writeByte(type shl 4).writeByte(if (type == 1) 0x10 else 0)
        .writeByte(0).writeInt(payload.size).write(payload).readByteString()

    private fun seedBody(packet: ByteString): String {
        val data = Buffer().write(packet)
        val header = data.readByte().toInt() and 255
        val type = data.readByte().toInt() and 255
        val encoding = data.readByte().toInt() and 255
        data.skip(1)
        check(header in 0x11..0x1e && type in 0x90..0x93 && encoding in 0x10..0x11)
        data.skip(((header and 15) * 4 - 4).toLong())
        if (type and 1 != 0) data.skip(4)
        val size = data.readInt()
        check(size in 1..MAX_EVENT && data.size == size.toLong())
        if (encoding == 0x10) return data.readUtf8()
        return GzipSource(data).buffer().use {
            check(!it.request(MAX_EVENT + 1L))
            it.readUtf8()
        }
    }

    fun receive(bytes: ByteString) {
        check(bytes.size <= MAX_EVENT + 32)
        when (provider) {
            AsrProvider.SONIOX -> soniox.receive(bytes.utf8())
            AsrProvider.QWEN -> qwenEvent(Json.parseToJsonElement(bytes.utf8()).jsonObject)
            AsrProvider.DOUBAO -> seedEvent(Json.parseToJsonElement(seedBody(bytes)).jsonObject)
        }
    }

    private fun JsonObject.text(key: String) =
        get(key)?.jsonPrimitive?.takeIf { it.isString }?.content.orEmpty()

    private fun partial(words: String, stable: String) {
        check(words.length <= 16384 && stable.length <= 16384)
        if (words.isNotBlank() && preview != words) {
            preview = words
            onPartial(words)
        }
        if (stable.isNotBlank() && prefix != stable && words.startsWith(stable)) {
            prefix = stable
            onStable(stable)
        }
    }

    private fun finish(words: String) {
        preview = ""
        prefix = ""
        check(words.length <= 16384)
        if (words.isNotBlank()) onFinal(words.trim()) else onEmpty()
    }

    private fun qwenEvent(frame: JsonObject) {
        val type = frame.text("type")
        check(type.isNotBlank() && !frame.containsKey("error"))
        val id = frame.text("item_id")
        when (type) {
            "error", "session.finished", "conversation.item.input_audio_transcription.failed" ->
                error("Recognition unavailable")
            "conversation.item.input_audio_transcription.text" -> {
                check(id.isNotBlank())
                if (id in completed) return
                val stable = frame.text("text")
                partial(stable + frame.text("stash"), stable)
            }
            "conversation.item.input_audio_transcription.completed" -> {
                check(id.isNotBlank())
                if (completed.add(id)) finish(frame.text("transcript"))
            }
        }
    }

    private fun seedEvent(frame: JsonObject) {
        check(!frame.containsKey("error") && (frame["code"]?.jsonPrimitive?.int ?: 0) == 0)
        val result = frame["result"] ?: return
        val results = if (result is JsonArray) result else listOf(result)
        for (entry in results) {
            val segments = entry.jsonObject["utterances"] ?: continue
            for (segment in segments.jsonArray) {
                val item = segment.jsonObject
                val end = item["end_time"]?.jsonPrimitive?.longOrNull
                val text = item.text("text")
                if (item["definite"]?.jsonPrimitive?.booleanOrNull == true) {
                    check(end != null && end >= 0)
                    if (end <= lastEnd) continue
                    lastEnd = end
                    finish(text)
                } else if (end == null || end < 0 || end > lastEnd) {
                    partial(text, item["additions"]?.jsonObject?.text("fixed_prefix_result").orEmpty())
                }
            }
        }
    }

    companion object { private const val MAX_EVENT = 1024 * 1024 }
}
