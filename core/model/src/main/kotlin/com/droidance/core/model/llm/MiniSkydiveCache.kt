// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.core.model.llm

import kotlinx.serialization.json.*
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.ByteString.Companion.encodeUtf8
import java.util.UUID

/** Optional session cache protocol for a user-selected MiniSkydive proxy.
 * Only confirmed keys are retained here. Raw frames never enter the cache.
 */
internal class MiniSkydiveCache {
    companion object {
        const val OPT_IN = "#miniskydive"
        private fun digest(value: String) = value.encodeUtf8().sha256().hex()
    }

    private class Session {
        val id = UUID.randomUUID().toString()
        val uploaded = linkedSetOf<String>()
    }

    private val sessions = LinkedHashMap<String, Session>(16, .75f, true)

    @Synchronized private fun session(scope: ModelDiagnosticScope, request: Request): Session {
        val key = digest(listOf(request.url.toString(), request.header("Authorization").orEmpty(),
            scope.threadId, scope.turnId).joinToString("\u0000"))
        val session = sessions.getOrPut(key) { Session() }
        if (sessions.size > 16) sessions.remove(sessions.keys.first())
        return session
    }

    fun interceptor(scope: ModelDiagnosticScope, body: JsonObject) = Interceptor { chain ->
        val request = chain.request()
        val state = session(scope, request)
        val known = synchronized(state) { state.uploaded.toSet() }
        val references = mutableSetOf<String>()
        val uploads = mutableSetOf<String>()
        val messages = body["messages"] as? JsonArray ?: return@Interceptor chain.proceed(request)
        val updated = messages.map { item ->
            val message = item as? JsonObject ?: return@map item
            val content = message["content"] as? JsonArray ?: return@map item
            val parts = content.map part@{ element ->
                val part = element as? JsonObject ?: return@part element
                if (part["type"] != JsonPrimitive("image_url")) return@part element
                val image = part["image_url"] as? JsonObject ?: return@part element
                val url = (image["url"] as? JsonPrimitive)?.content ?: return@part element
                if (!url.startsWith("data:image/")) return@part element
                val key = digest(url).take(24)
                val field = if (key in known) {
                    references += key
                    "url" to JsonPrimitive("cache://$key")
                } else {
                    uploads += key
                    "cache_key" to JsonPrimitive(key)
                }
                JsonObject(part + ("image_url" to JsonObject(image + field)))
            }
            JsonObject(message + ("content" to JsonArray(parts)))
        }
        if (references.isEmpty() && uploads.isEmpty()) return@Interceptor chain.proceed(request)

        val payload = JsonObject(body + ("messages" to JsonArray(updated)))
        val proxied = request.newBuilder().header("X-SkyDive-Session-Id", state.id)
        val response = chain.proceed(proxied.post(
            payload.toString().toRequestBody(request.body?.contentType())
        ).build())
        if (response.isSuccessful) {
            synchronized(state) {
                state.uploaded.addAll(uploads)
                while (state.uploaded.size > 128) state.uploaded.remove(state.uploaded.first())
            }
            scope.addMetric("image_cache_hits", references.size.toLong())
        } else if (response.code == 409 && references.isNotEmpty() && response.cacheMiss(state.id, references)) {
            // The proxy rejected the request before inference. Retry once without references,
            // retaining this call's cancellation, deadline and session isolation.
            response.close()
            synchronized(state) { state.uploaded.clear() }
            scope.addMetric("image_cache_misses", 1)
            return@Interceptor chain.proceed(request.newBuilder().header("X-SkyDive-Session-Id", state.id).build())
        }
        response
    }

    private fun Response.cacheMiss(id: String, references: Set<String>): Boolean = runCatching {
        val error = Json.parseToJsonElement(peekBody(8192).string()).jsonObject
        error["error"] == JsonPrimitive("missing_image_cache_keys") &&
            error["session_id"] == JsonPrimitive(id) &&
            (error["missing_keys"] as? JsonArray)?.any { it.jsonPrimitive.content in references } == true
    }.getOrDefault(false)
}
