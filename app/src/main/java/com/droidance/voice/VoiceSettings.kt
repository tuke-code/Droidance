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
enum class TtsProvider {
    COMPATIBLE, QWEN, DOUBAO;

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

@Serializable
enum class AsrProvider(val preset: SpeechEndpoint) {
    SONIOX(SpeechEndpoint("wss://stt-rt.soniox.com/transcribe-websocket", "", "stt-rt-v6")),
    QWEN(SpeechEndpoint("wss://{WorkspaceId}.cn-beijing.maas.aliyuncs.com/api-ws/v1/realtime", "", "qwen3-asr-flash-realtime")),
    DOUBAO(SpeechEndpoint("wss://openspeech.bytedance.com/api/v3/sauc/bigmodel_async", "", "volc.seedasr.sauc.duration"))
}

/** Credentials already held by the encrypted speech settings. No model routing lives here. */
@Serializable
data class ComboSettings(
    val chat: SpeechEndpoint? = null,
    val asr: SpeechEndpoint? = null,
    val provider: AsrProvider = AsrProvider.SONIOX,
    val offlineChinese: Boolean = false,
    val saved: Map<AsrProvider, SpeechEndpoint> = emptyMap()
)

@Serializable
enum class LiveMode { COMBO, REALTIME }

enum class VoiceProvider(val host: String, val endpoint: LiveEndpoint) {
    DOUBAO("openspeech.bytedance.com", LiveEndpoint("doubao", "wss://openspeech.bytedance.com/api/v3/realtime",
        "", "1.3.0.0", "zh_female_vv_jupiter_bigtts")),
    OPENAI("api.openai.com", LiveEndpoint("openai", "wss://api.openai.com/v1/realtime", "", "gpt-realtime-2.1", "marin"));

    fun accepts(url: String) = runCatching {
        val uri = URI(url)
        uri.scheme in setOf("https", "wss") && uri.host.equals(host, true) &&
            uri.userInfo == null && uri.port in setOf(-1, 443)
    }.getOrDefault(false)
}

@dagger.hilt.EntryPoint
@dagger.hilt.InstallIn(dagger.hilt.components.SingletonComponent::class)
internal interface VoiceProviders {
    fun providers(): com.droidance.settings.ProviderConfigManager
}

internal fun voiceProviders(context: Context) = dagger.hilt.android.EntryPointAccessors
    .fromApplication(context.applicationContext, VoiceProviders::class.java).providers()

@Serializable
data class VoiceSettings(
    val input: SpeechEndpoint? = null,
    val output: SpeechEndpoint? = null,
    val live: LiveEndpoint? = null,
    val combo: ComboSettings? = null,
    val offlineDictation: Boolean = false,
    private val savedOutputs: Map<TtsProvider, SpeechEndpoint> = emptyMap(),
    val liveMode: LiveMode = LiveMode.COMBO,
    val readReplies: Boolean = false,
    val realtimeProvider: VoiceProvider = if (live?.provider == "openai") VoiceProvider.OPENAI else VoiceProvider.DOUBAO,
    private val keys: Map<VoiceProvider, String> = emptyMap(),
    @kotlinx.serialization.Transient private val modelKeys: Map<VoiceProvider, String> = emptyMap()
) {
    override fun toString() = "VoiceSettings($liveMode, $realtimeProvider)"

    val provider get() = if (liveMode == LiveMode.COMBO) VoiceProvider.DOUBAO else realtimeProvider

    // Use only credentials bound to this provider's official host. Ambiguous credentials
    // require an explicit choice. An explicit clear must also suppress automatic reuse.
    private fun storedKey(service: VoiceProvider): String? {
        keys[service]?.let { return it }
        val candidates = buildList {
            live?.takeIf { service.accepts(it.url) }?.let { add(it.key) }
            (listOfNotNull(input, output, combo?.asr, combo?.chat) + combo?.saved.orEmpty().values +
                savedOutputs.values).filter { service.accepts(it.url) }.forEach { add(it.key) }
        }.filter(String::isNotBlank).distinct()
        return if (candidates.size > 1) "" else candidates.singleOrNull()
    }

    internal fun withProviders(configs: List<com.droidance.core.model.llm.models.ProviderConfig>) =
        copy(modelKeys = VoiceProvider.entries.mapNotNull { service ->
            configs.filter { it.isEnabled && service.accepts(it.baseUrl) }
                .map { it.apiKey }.filter(String::isNotBlank).distinct().singleOrNull()?.let { service to it }
        }.toMap())

    internal fun keyFor(service: VoiceProvider) = storedKey(service) ?: modelKeys[service].orEmpty()
    internal fun isModelKey(service: VoiceProvider) = storedKey(service) == null && service in modelKeys
    internal fun withKey(service: VoiceProvider, key: String): VoiceSettings {
        fun SpeechEndpoint?.other() = this?.takeUnless { service.accepts(it.url) }
        return copy(
            input = input.other(),
            output = output.other(),
            live = live?.takeUnless { service.accepts(it.url) },
            combo = combo?.copy(chat = combo.chat.other(), asr = combo.asr.other(),
                saved = combo.saved.filterValues { !service.accepts(it.url) }),
            savedOutputs = savedOutputs.filterValues { !service.accepts(it.url) },
            keys = keys + (service to key.trim())
        )
    }
    internal fun useModelKey(service: VoiceProvider) = withKey(service, "").copy(keys = keys - service)
    internal fun hasModelKey(service: VoiceProvider) = service in modelKeys
    internal fun valid() = keys.values.all { key -> key.all { it.code in 33..126 } }

    private val credential get() = keyFor(provider).takeIf { it.isNotBlank() && it.all { c -> c.code in 33..126 } }
    internal val realtime get() = credential?.let { provider.endpoint.copy(key = it) }
    internal val recognition get() = credential?.takeIf { provider == VoiceProvider.DOUBAO }
        ?.let { AsrProvider.DOUBAO.preset.copy(key = it) }
    internal val dictation get() = credential?.takeIf { provider == VoiceProvider.OPENAI }
        ?.let { SpeechEndpoint("https://api.openai.com/v1/audio/transcriptions", it, "gpt-4o-mini-transcribe") }
    internal val playback get() = credential?.let {
        val tts = if (provider == VoiceProvider.DOUBAO) TtsProvider.DOUBAO else TtsProvider.COMPATIBLE
        tts.preset().copy(key = it)
    }
    internal val configured get() = credential != null
    internal val route get() = liveMode.name + "/" + provider.name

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
            val providers = voiceProviders(context).getEnabledConfigs()
            val file = file(context)
            if (!file.baseFile.exists()) return VoiceSettings().withProviders(providers)
            val bytes = file.readFully()
            val cipher = cipher()
            cipher.init(Cipher.DECRYPT_MODE, checkNotNull(key()), GCMParameterSpec(128, bytes, 0, 12))
            val data = cipher.doFinal(bytes, 12, bytes.size - 12)
            return Json.decodeFromString<VoiceSettings>(data.decodeToString()).also { require(it.valid()) }.withProviders(providers)
        }

        @Synchronized
        internal fun save(context: Context, settings: VoiceSettings) {
            require(settings.valid())
            val file = file(context)
            if (settings.copy(modelKeys = emptyMap()) == VoiceSettings()) {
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
