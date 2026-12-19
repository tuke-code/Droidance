// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.voice

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.net.URI
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
enum class TtsProvider(val scheme: String) {
    COMPATIBLE("https"), QWEN("wss"), DOUBAO("wss");

    fun preset(): SpeechEndpoint = when (this) {
        COMPATIBLE -> SpeechEndpoint("https://api.openai.com/v1/audio/speech", "", "gpt-4o-mini-tts", "alloy", this)
        QWEN -> SpeechEndpoint("wss://dashscope.aliyuncs.com/api-ws/v1/realtime",
            "", "qwen3-tts-flash-realtime", "Cherry", this)
        DOUBAO -> SpeechEndpoint("wss://openspeech.bytedance.com/api/v3/tts/bidirection",
            "", "seed-tts-2.0", "zh_female_vv_uranus_bigtts", this)
    }
}

@Serializable
data class SpeechEndpoint(
    val url: String,
    val key: String,
    val model: String,
    val voice: String = "",
    val tts: TtsProvider = TtsProvider.COMPATIBLE
) {
    override fun toString() = "SpeechEndpoint(redacted)"
}

@Serializable
data class LiveEndpoint(
    val provider: String,
    val url: String,
    val key: String,
    val model: String,
    val voice: String
) {
    override fun toString() = "LiveEndpoint($provider)"
}

private fun validEndpoint(url: String, scheme: String, key: String, model: String): Boolean =
    key.isNotBlank() && key.all { it.code in 33..126 } && model.isNotBlank() && runCatching {
        val uri = URI(url)
        uri.scheme == scheme && !uri.host.isNullOrBlank() && uri.userInfo == null &&
            uri.fragment == null && uri.query == null && uri.port in -1..65535 && uri.port != 0
    }.getOrDefault(false)

@Serializable
enum class AsrProvider(val preset: SpeechEndpoint) {
    SONIOX(SpeechEndpoint("wss://stt-rt.soniox.com/transcribe-websocket", "", "stt-rt-v6")),
    QWEN(SpeechEndpoint("wss://{WorkspaceId}.cn-beijing.maas.aliyuncs.com/api-ws/v1/realtime", "", "qwen3-asr-flash-realtime")),
    DOUBAO(SpeechEndpoint("wss://openspeech.bytedance.com/api/v3/sauc/bigmodel_async", "", "volc.seedasr.sauc.duration"))
}

@Serializable
data class ComboSettings(
    val chat: SpeechEndpoint = SpeechEndpoint("https://api.deepseek.com/chat/completions", "", "deepseek-flash"),
    val asr: SpeechEndpoint = AsrProvider.SONIOX.preset,
    val provider: AsrProvider = AsrProvider.SONIOX,
    val offlineChinese: Boolean = false,
    private val saved: Map<AsrProvider, SpeechEndpoint> = emptyMap()
) {
    fun select(next: AsrProvider): ComboSettings {
        if (provider == next) return this
        val others = saved - next
        return copy(provider = next, asr = saved[next] ?: next.preset,
            saved = if (validEndpoint(asr.url, "wss", asr.key, asr.model)) others + (provider to asr) else others)
    }

    fun valid() = validEndpoint(chat.url, "https", chat.key, chat.model) &&
        (offlineChinese || validEndpoint(asr.url, "wss", asr.key, asr.model) &&
        (provider != AsrProvider.DOUBAO || asr.model.all { it.code in 33..126 }))
}

internal fun SpeechEndpoint.validOutput() =
    validEndpoint(url, tts.scheme, key, model) && voice.isNotBlank() &&
        (tts != TtsProvider.DOUBAO || model.all { it.code in 33..126 })

@Serializable
enum class LiveMode { REALTIME, COMBO }

@Serializable
data class VoiceSettings(
    val input: SpeechEndpoint? = null,
    val output: SpeechEndpoint? = null,
    val live: LiveEndpoint? = null,
    val combo: ComboSettings? = null,
    val offlineDictation: Boolean = false,
    private val savedOutputs: Map<TtsProvider, SpeechEndpoint> = emptyMap(),
    val liveMode: LiveMode? = null,
    val readReplies: Boolean = false
) {
    // Only a mode explicitly selected in settings may share the screen.
    internal val activeModel: String?
        get() = when (liveMode) {
            LiveMode.REALTIME -> live?.model
            LiveMode.COMBO -> combo?.chat?.model?.takeIf { output != null }
            null -> null
        }

    internal val canDictate get() = input != null || offlineDictation

    internal fun selectOutput(next: TtsProvider?): VoiceSettings {
        if (output?.tts == next) return this
        val others = if (next == null) savedOutputs else savedOutputs - next
        return copy(
            output = next?.let { savedOutputs[it] ?: it.preset() },
            savedOutputs = if (output != null && output.validOutput()) others + (output.tts to output) else others
        )
    }

    // Bind the permission dialog to the exact destinations, without including credentials.
    internal fun route(combined: Boolean): String {
        if (!combined) return Json.encodeToString(checkNotNull(live).copy(key = ""))
        val endpoints = listOfNotNull(checkNotNull(combo).chat, combo.asr.takeUnless { combo.offlineChinese }, output)
        return (if (combo.offlineChinese) "offline-zh" else combo.provider.name) + Json.encodeToString(endpoints.map { it.copy(key = "") })
    }

    internal fun valid() =
        (!readReplies || output != null) && (liveMode == null || activeModel != null) &&
            (!offlineDictation || input == null) && combo?.valid() != false && output?.validOutput() != false &&
            (input == null || validEndpoint(input.url, "https", input.key, input.model)) &&
            (live == null || validEndpoint(live.url, "wss", live.key, live.model) &&
                live.voice.isNotBlank())

    companion object {
        private const val ALIAS = "droidance.voice"
        private fun file(context: Context) = AtomicFile(context.noBackupFilesDir.resolve("voice.enc"))
        private fun cipher() = Cipher.getInstance("AES/GCM/NoPadding")
        private fun key(): SecretKey? = KeyStore.getInstance("AndroidKeyStore").run {
            load(null)
            getKey(ALIAS, null) as SecretKey?
        }

        @Synchronized
        fun load(context: Context): VoiceSettings = runCatching { read(context) }.getOrDefault(VoiceSettings())

        @Synchronized
        internal fun read(context: Context): VoiceSettings {
            val file = file(context)
            if (!file.baseFile.exists()) return VoiceSettings()
            val bytes = file.readFully()
            val cipher = cipher()
            cipher.init(Cipher.DECRYPT_MODE, checkNotNull(key()), GCMParameterSpec(128, bytes, 0, 12))
            val data = cipher.doFinal(bytes, 12, bytes.size - 12)
            return Json.decodeFromString<VoiceSettings>(data.decodeToString()).also { require(it.valid()) }
        }

        @Synchronized
        internal fun save(context: Context, settings: VoiceSettings) {
            require(settings.valid())
            val file = file(context)
            if (settings == VoiceSettings()) {
                file.delete()
                check(!file.baseFile.exists())
                return
            }
            val key = key() ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
                init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
                generateKey()
            }
            val cipher = cipher()
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val ciphertext = cipher.doFinal(Json.encodeToString(settings).encodeToByteArray())
            check(cipher.iv.size == 12)
            val out = file.startWrite()
            try {
                out.write(cipher.iv)
                out.write(ciphertext)
                file.finishWrite(out)
            } catch (failure: Throwable) {
                file.failWrite(out)
                throw failure
            }
        }
    }
}
