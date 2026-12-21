// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice

import java.net.URI
import kotlinx.serialization.Serializable

enum class VoiceKind { INPUT, OUTPUT, DUPLEX;

    val protocols get() = when (this) {
        INPUT -> listOf(VoiceProvider.DOUBAO, VoiceProvider.QWEN, VoiceProvider.SONIOX, VoiceProvider.OPENAI, VoiceProvider.CUSTOM)
        OUTPUT -> listOf(VoiceProvider.DOUBAO, VoiceProvider.QWEN, VoiceProvider.OPENAI, VoiceProvider.CUSTOM)
        DUPLEX -> listOf(VoiceProvider.DOUBAO, VoiceProvider.OPENAI, VoiceProvider.GEMINI)
    }

    fun template(protocol: VoiceProvider): SpeechOptions {
        require(protocol in protocols)
        if (this == DUPLEX) return protocol.endpoint.let {
            SpeechOptions(it.model, it.voice, it.url, protocol = protocol,
                transcription = if (protocol == VoiceProvider.OPENAI) "gpt-transcribe" else "")
        }
        val endpoint = when (protocol) {
            VoiceProvider.DOUBAO -> if (this == INPUT) AsrProvider.DOUBAO.preset else TtsProvider.DOUBAO.preset()
            VoiceProvider.QWEN -> if (this == INPUT) AsrProvider.QWEN.preset else TtsProvider.QWEN.preset()
            VoiceProvider.SONIOX -> AsrProvider.SONIOX.preset
            VoiceProvider.OPENAI -> if (this == INPUT)
                SpeechEndpoint("https://api.openai.com/v1/audio/transcriptions", "", "gpt-transcribe")
                else TtsProvider.COMPATIBLE.preset()
            VoiceProvider.CUSTOM -> return SpeechOptions(protocol = protocol)
            else -> error("Unsupported speech protocol")
        }
        return SpeechOptions(endpoint.model, endpoint.voice, endpoint.url, protocol = protocol)
    }

    fun scheme(provider: VoiceProvider) = if (this != DUPLEX &&
        provider in setOf(VoiceProvider.OPENAI, VoiceProvider.CUSTOM)) "https" else "wss"
}

internal const val LOCAL_ASR = "LOCAL"

@Serializable
data class SpeechOptions(
    val model: String = "",
    val voice: String = "",
    val url: String = "",
    val key: String = "",
    val name: String = "",
    val protocol: VoiceProvider? = null,
    val keyId: String = "",
    val speed: Float? = null,
    val workspace: String = "",
    val transcription: String = ""
) {
    override fun toString() = "SpeechOptions(redacted)"

    internal fun changeUrl(value: String) =
        if (value == url) this else copy(url = value, key = "", keyId = "")

    internal fun address(): String? {
        if ("{WorkspaceId}" !in url) return url
        if (!workspace.matches(Regex("[a-zA-Z0-9-]{1,63}"))) return null
        return url.replace("{WorkspaceId}", workspace)
    }

    internal fun endpoint(kind: VoiceKind): SpeechEndpoint? {
        val service = protocol ?: return null
        if (service !in kind.protocols || model.isBlank() || kind != VoiceKind.INPUT && voice.isBlank()) return null
        val address = address() ?: return null
        val uri = runCatching { URI(address) }.getOrNull() ?: return null
        if (uri.scheme != kind.scheme(service) || uri.host.isNullOrBlank() || uri.rawUserInfo != null ||
            uri.fragment != null || uri.port !in -1..65535 || uri.port == 0) return null
        if (service != VoiceProvider.CUSTOM && key.isBlank()) return null
        if (!key.all { it.code in 33..126 } || !keyId.all { it.code in 33..126 }) return null
        if (service == VoiceProvider.DOUBAO && kind != VoiceKind.DUPLEX && !model.all { it.code in 33..126 }) return null
        if ((speed ?: 1f) !in 0.5f..2f) return null
        val tts = when (service) {
            VoiceProvider.DOUBAO -> TtsProvider.DOUBAO
            VoiceProvider.QWEN -> TtsProvider.QWEN
            else -> TtsProvider.COMPATIBLE
        }
        return SpeechEndpoint(address, key, model, voice, tts, keyId)
    }
}

// Optional credential selector for gateways. Native endpoints omit it by default.
internal fun okhttp3.Request.Builder.keyId(value: String) = apply {
    if (value.isNotBlank()) header("X-Api-Key-Id", value)
}
