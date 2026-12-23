// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice.skydive

import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Single fresh Skydive WebRTC SDP negotiation against ChatGPT realtime signaling.
 * Neither the peer nor remote commands can supply URLs, credentials, or headers.
 */
internal class SkydiveSignaling(
    private val credentialsProvider: (forceRefresh: Boolean) -> SkydiveCredentials,
    private val endpointUrl: String = ENDPOINT_URL,
    private val timeoutMs: Long = 15_000L
) : AutoCloseable {
    data class Answer(val sessionId: String, val sdp: String)

    enum class Platform(val wire: String) {
        ANDROID("android"),
        MACOS_EVALUATION("macos")
    }

    class Status(val code: Int, val category: String) : IOException("Skydive HTTP $code${if (category.isBlank()) "" else " ($category)"}") {
        val accessDenied: Boolean
            get() = code == 403 || (code == 400 && category == "entitlement")
        val usageLimited: Boolean
            get() = category == "usage_limit"
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        .writeTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        .followRedirects(false)
        .build()

    @Volatile private var closed = false
    @Volatile private var activeCall: Call? = null

    fun negotiate(
        offerSdp: String,
        ink: Boolean = false,
        platform: Platform = PROTOTYPE_PLATFORM
    ): Answer {
        check(!closed) { "Signaling closed" }
        return try {
            exchange(offerSdp, ink, platform, forceRefresh = false)
        } catch (error: Status) {
            if (error.code != 401 || closed) throw error
            exchange(offerSdp, ink, platform, forceRefresh = true)
        }
    }

    private fun exchange(
        offerSdp: String,
        ink: Boolean,
        platform: Platform,
        forceRefresh: Boolean
    ): Answer {
        check(!closed) { "Signaling closed" }
        val credentials = credentialsProvider(forceRefresh)
        if (credentials.accessToken.isBlank()) throw IOException("ChatGPT sign-in required")
        val payload = buildOffer(offerSdp, platform, ink).toString().toRequestBody(JSON_MEDIA_TYPE)
        val request = Request.Builder()
            .url(endpointUrl)
            .post(payload)
            .header("User-Agent", USER_AGENT)
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer ${credentials.accessToken}")
            .apply {
                credentials.accountId?.takeIf { it.isNotBlank() }?.let {
                    header("ChatGPT-Account-Id", it)
                }
            }
            .build()
        val call = client.newCall(request)
        activeCall = call
        try {
            call.execute().use { response ->
                val code = response.code
                if (!response.isSuccessful) {
                    val errorBody = if (code == 400 || code == 429) {
                        response.body?.source()?.use { src ->
                            src.request(8192)
                            src.buffer.readUtf8(minOf(src.buffer.size, 8192L))
                        }
                    } else null
                    throw Status(code, classifyError(code, errorBody))
                }
                val text = response.body?.string().orEmpty()
                if (text.length > MAX_ANSWER_BYTES) throw IOException("Oversized Skydive answer")
                return parseAnswer(JSONObject(text))
            }
        } finally {
            if (activeCall === call) activeCall = null
        }
    }

    override fun close() {
        closed = true
        activeCall?.cancel()
        activeCall = null
    }

    companion object {
        const val ENDPOINT_URL = "https://chatgpt.com/realtime/sd"
        private const val USER_AGENT = "Droidance-Android/1"
        private const val MAX_ANSWER_BYTES = 131_072
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        // TODO: Switch to ANDROID once server-side Android Skydive offers are enabled.
        val PROTOTYPE_PLATFORM = Platform.MACOS_EVALUATION

        fun buildOffer(
            sdp: String,
            platform: Platform = PROTOTYPE_PLATFORM,
            ink: Boolean = false
        ): JSONObject {
            val drawing = JSONArray().apply {
                if (ink) {
                    put("ink")
                    put("annotations.clear")
                }
            }
            val computer = JSONObject()
                .put("platform", platform.wire)
                .put("reasoning_effort", "low")
                .put("command_extensions", JSONArray().put("hangup"))
                .put(
                    "timing",
                    JSONObject()
                        .put("sleep_mode", "relative")
                        .put("client_monotonic", true)
                        .put("client_action_freshness", true)
                )
                .put(
                    "keyboard",
                    JSONObject()
                        .put("keys", JSONArray())
                        .put("symbolic_hotkeys", JSONArray())
                )
                .put("drawing", JSONObject().put("supported", drawing))
                .put("previews", JSONArray())
            return JSONObject()
                .put(
                    "session",
                    JSONObject()
                        .put("type", "skydive")
                        .put("computer", computer)
                        .put("input", JSONArray())
                )
                .put(
                    "transport",
                    JSONObject()
                        .put("type", "webrtc")
                        .put("dcid", 0)
                        .put("sdp", sdp)
                )
        }

        fun parseAnswer(body: JSONObject): Answer {
            val session = body.getJSONObject("session")
            val transport = body.getJSONObject("transport")
            val type = transport.opt("type")
            val dcid = transport.opt("dcid")
            val id = session.opt("id") as? String
            val sdp = transport.opt("sdp") as? String
            if (type != "webrtc" ||
                (transport.has("dcid") && dcid != 0) ||
                id.isNullOrBlank() || id.length > 256 ||
                sdp.isNullOrBlank() || !sdp.startsWith("v=0")
            ) {
                throw IOException("Invalid Skydive answer")
            }
            return Answer(id, sdp)
        }

        // Only emit safe local category constants; never forward raw server text to UI or logs.
        internal fun classifyError(code: Int, body: String?): String {
            if (code == 401 || code == 403) return "access"
            if (code != 400 && code != 429) return ""
            if (body == null) return if (code == 400) "empty" else ""
            if (isUsageLimitJson(body)) return "usage_limit"
            if (code == 429) return ""
            val lower = body.lowercase(Locale.ROOT)
            if (lower.isBlank()) return "empty"
            if ("<html" in lower) return "html"
            if ("platform" in lower || "macos" in lower || "android" in lower) return "platform"
            val words = lower.replace('_', ' ').replace('-', ' ')
            if (ENTITLEMENT_KEYWORDS.any { it in words }) return "entitlement"
            if (ACCESS_KEYWORDS.any { it in lower }) return "access"
            if ("sdp" in lower || "webrtc" in lower) return "transport"
            for (field in KNOWN_FIELDS) {
                if (field in lower) return field
            }
            if ("missing" in lower || "required" in lower || "validation" in lower) return "schema"
            return if (lower.trimStart().startsWith("{")) "json" else "other"
        }

        private fun isUsageLimitJson(body: String): Boolean = try {
            val root = JSONObject(body)
            val err = if (root.has("error")) root.optJSONObject("error") else root
            val code = err?.opt("code")
            val type = err?.opt("type")
            code == "rate_limit_exceeded" || code == "usage_limit_reached" ||
                type == "rate_limit_exceeded" || type == "usage_limit_reached"
        } catch (_: JSONException) {
            false
        }

        private val ENTITLEMENT_KEYWORDS = listOf(
            "entitlement", "access denied", "no access", "not have access",
            "n't have access", "n\u2019t have access", "skydive access required",
            "forbidden", "not entitled", "permission denied",
            "skydive not enabled", "skydive is not enabled"
        )
        private val ACCESS_KEYWORDS = listOf(
            "permission", "access", "unauthorized", "not allowed",
            "unsupported client", "entitlement", "forbidden", "not enabled", "authorization"
        )
        private val KNOWN_FIELDS = listOf(
            "keyboard", "command_extensions", "timing", "reasoning_effort",
            "drawing", "previews", "model", "audio", "video", "transport",
            "computer", "input", "session"
        )
    }
}
