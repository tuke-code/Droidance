// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSource
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject

internal data class ComboDecision(val calls: List<LiveEvent.Call>, val reply: String)

/** Performs a single read-only planning request. The session owns speculative results and
 * only dispatches them after the final transcript and display have been checked. */
internal class ComboModel(private val endpoint: SpeechEndpoint, private val instructions: String) {
    internal fun request(utterance: String, frame: ByteArray, history: List<Pair<String, String>>): Request {
        require(endpoint.url.startsWith("https://") && utterance.isNotBlank() && frame.isNotEmpty())
        fun message(role: String, content: Any) = JSONObject().put("role", role).put("content", content)
        val messages = JSONArray().put(message("system", instructions))
        history.takeLast(ComboHistory.MAX_TURNS).forEach { (spoken, receipt) ->
            messages.put(message("user", spoken.take(2048)))
            messages.put(message("assistant", receipt.take(2048)))
        }
        val content = JSONArray().put(JSONObject().put("type", "text").put("text", utterance))
        val image = JSONObject().put("url", "data:image/jpeg;base64," + frame.toByteString().base64())
        content.put(JSONObject().put("type", "image_url").put("image_url", image))
        messages.put(message("user", content))
        val tools = JSONArray()
        val definitions = LiveActions.declarations()
        for (i in 0 until definitions.length()) {
            tools.put(JSONObject().put("type", "function").put("function", definitions.getJSONObject(i)))
        }
        val body = JSONObject().put("model", endpoint.model).put("messages", messages)
            .put("tools", tools).put("stream", true)
        val url = endpoint.url.toHttpUrl()
        require(url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null)
        // The official DeepSeek transport defaults to high reasoning effort. Do not
        // send provider-specific fields to third-party compatible servers.
        if (url.host == "api.deepseek.com") body.put("thinking", JSONObject().put("type", "disabled"))
        return Request.Builder().url(url)
            .header("Authorization", "Bearer ${endpoint.key}")
            .header("Accept", "text/event-stream")
            .post(body.toString().toRequestBody("application/json".toMediaType())).build()
    }

    suspend fun decide(utterance: String, frame: ByteArray, history: List<Pair<String, String>>, onText: (String) -> Unit): ComboDecision =
        withContext(Dispatchers.IO) {
            val call = http.newCall(request(utterance, frame, history))
            suspendCancellableCoroutine { result ->
                result.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        result.resumeWith(Result.failure(IOException("Decision connection failed")))
                    }

                    override fun onResponse(call: Call, response: Response) {
                        // Provider errors and parser exceptions can contain private screen or speech data.
                        val decision = try {
                            response.use {
                                check(it.isSuccessful)
                                read(checkNotNull(it.body).source(), onText)
                            }
                        } catch (_: Exception) {
                            result.resumeWith(Result.failure(IOException("Invalid decision stream (${response.code})")))
                            return
                        }
                        result.resumeWith(Result.success(decision))
                    }
                })
            }
        }

    private class Fragment {
        var id = ""
        var name = ""
        val arguments = StringBuilder()
    }

    /** Tool argument deltas can split at any character and interleave across indices.
     * A terminal finish reason commits the entire batch, never an individual prefix. */
    internal fun read(source: BufferedSource, onText: (String) -> Unit = {}): ComboDecision {
        val fragments = mutableMapOf<Int, Fragment>()
        val text = StringBuilder()
        var remaining = 1_048_576
        while (remaining > 0) {
            val line = source.readUtf8LineStrict(remaining.toLong())
            remaining -= line.length + 1
            if (!line.startsWith("data:")) continue
            val data = line.substring(5).trim()
            if (data.isEmpty()) continue
            check(data != "[DONE]")
            val event = JSONObject(data)
            check(!event.has("error"))
            val choices = event.getJSONArray("choices")
            if (choices.length() == 0) continue
            check(choices.length() == 1)
            val choice = choices.getJSONObject(0)
            check(choice.optInt("index", 0) == 0)
            val delta = choice.getJSONObject("delta")
            if (!delta.isNull("content")) {
                val part = delta.get("content") as String
                check(text.length + part.length <= 16384)
                text.append(part)
                if (part.isNotEmpty() && fragments.isEmpty() && delta.optJSONArray("tool_calls").let { it == null || it.length() == 0 }) {
                    onText(part)
                }
            }
            if (!delta.isNull("tool_calls")) {
                val calls = delta.getJSONArray("tool_calls")
                for (i in 0 until calls.length()) {
                    val part = calls.getJSONObject(i)
                    val index = part.get("index") as Int
                    check(index in 0..3)
                    val f = fragments.getOrPut(index) { Fragment() }
                    if (!part.isNull("id")) {
                        val id = part.get("id") as String
                        check(f.id.isEmpty() || f.id == id)
                        f.id = id
                    }
                    if (!part.isNull("type")) check(part.get("type") == "function")
                    if (part.isNull("function")) continue
                    val fn = part.getJSONObject("function")
                    if (!fn.isNull("name")) f.name += fn.get("name") as String
                    if (!fn.isNull("arguments")) f.arguments.append(fn.get("arguments") as String)
                    check(f.arguments.length <= 8192 && f.name.length <= 32)
                }
            }
            if (choice.isNull("finish_reason")) continue
            when (choice.get("finish_reason")) {
                "stop" -> {
                    check(fragments.isEmpty() && text.isNotBlank())
                    return ComboDecision(emptyList(), text.toString().trim())
                }
                "tool_calls" -> {
                    check(fragments.isNotEmpty())
                    val calls = List(fragments.size) { index ->
                        val f = fragments.getValue(index)
                        val args = Json.parseToJsonElement(f.arguments.toString()).jsonObject
                        LiveEvent.Call(f.id, f.name, JSONObject(args.toString())).also { check(LiveActions.validate(it)) }
                    }
                    check(calls.distinctBy { it.id }.size == calls.size)
                    check(calls.size == 1 || calls.none(LiveActions::requiresConfirmation))
                    return ComboDecision(calls, "")
                }
                else -> error("Incomplete decision")
            }
        }
        error("Decision exceeded stream limit")
    }

    companion object {
        private val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).callTimeout(30, TimeUnit.SECONDS).build()
    }
}
