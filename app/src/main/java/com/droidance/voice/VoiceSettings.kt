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

enum class VoiceProvider(val host: String, private val liveEndpoint: LiveEndpoint? = null) {
    DOUBAO("openspeech.bytedance.com", LiveEndpoint("doubao", "wss://openspeech.bytedance.com/api/v3/realtime",
        "", "1.3.0.0", "zh_female_vv_jupiter_bigtts")),
    OPENAI("api.openai.com", LiveEndpoint("openai", "wss://api.openai.com/v1/realtime", "", "gpt-realtime-2.1", "marin")),
    GEMINI("generativelanguage.googleapis.com", LiveEndpoint("gemini",
        "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent",
        "", "gemini-4-live", "Kore")),
    SONIOX("stt-rt.soniox.com"),
    QWEN("dashscope.aliyuncs.com");

    val endpoint get() = requireNotNull(liveEndpoint)
    val supportsLive get() = liveEndpoint != null

    fun accepts(url: String) = runCatching {
        val uri = URI(url)
        uri.scheme in setOf("https", "wss") && uri.host.equals(host, true) &&
            uri.userInfo == null && uri.port in setOf(-1, 443)
    }.getOrDefault(false)
}

@Serializable
enum class SpeechSource(val service: VoiceProvider? = null) {
    SYSTEM, LOCAL, DOUBAO(VoiceProvider.DOUBAO), QWEN(VoiceProvider.QWEN),
    OPENAI(VoiceProvider.OPENAI), SONIOX(VoiceProvider.SONIOX), CUSTOM;

    val device get() = this == SYSTEM || this == LOCAL
}

@Serializable
data class SpeechOptions(
    val model: String = "",
    val voice: String = "",
    val url: String = "",
    val key: String = ""
) {
    override fun toString() = "SpeechOptions(redacted)"

    fun endpoint() = runCatching {
        val uri = URI(url)
        require(uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.rawUserInfo == null &&
            uri.fragment == null && uri.port in -1..65535 && uri.port != 0)
        require(model.isNotBlank() && key.all { it.code in 33..126 })
        SpeechEndpoint(url, key, model, voice)
    }.getOrNull()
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
    val inputSource: SpeechSource = SpeechSource.DOUBAO,
    val outputSource: SpeechSource = SpeechSource.DOUBAO,
    val inputs: Map<SpeechSource, SpeechOptions> = emptyMap(),
    val outputs: Map<SpeechSource, SpeechOptions> = emptyMap(),
    val workspace: String = "",
    val allowInterrupt: Boolean = true,
    val speed: Float = 1f,
    val readReplies: Boolean = false,
    val realtimeProvider: VoiceProvider = if (live?.provider == "openai") VoiceProvider.OPENAI else VoiceProvider.DOUBAO,
    private val keys: Map<VoiceProvider, String> = emptyMap(),
    @kotlinx.serialization.Transient private val modelKeys: Map<VoiceProvider, String> = emptyMap()
) {
    override fun toString() = "VoiceSettings($liveMode, $realtimeProvider)"

    internal fun forSpeech(): VoiceSettings {
        if (liveMode == LiveMode.COMBO) return this
        val source = when (realtimeProvider) {
            VoiceProvider.OPENAI -> SpeechSource.OPENAI
            VoiceProvider.DOUBAO -> SpeechSource.DOUBAO
            else -> return copy(liveMode = LiveMode.COMBO)
        }
        return copy(liveMode = LiveMode.COMBO, inputSource = source, outputSource = source)
    }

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
    internal fun valid() = realtimeProvider.supportsLive && outputSource != SpeechSource.SONIOX &&
        speed in 0.5f..2f && keys.values.all { key -> key.all { it.code in 33..126 } }

    private fun credential(service: VoiceProvider) = keyFor(service).takeIf {
        it.isNotBlank() && it.all { c -> c.code in 33..126 }
    }

    internal val realtime get() = credential(realtimeProvider)?.let { realtimeProvider.endpoint.copy(key = it) }
    internal val streamProvider get() = when (inputSource) {
        SpeechSource.QWEN -> AsrProvider.QWEN
        SpeechSource.DOUBAO -> AsrProvider.DOUBAO
        SpeechSource.SONIOX -> AsrProvider.SONIOX
        else -> null
    }

    internal fun preset(source: SpeechSource, recording: Boolean): SpeechEndpoint? {
        if (recording) return when (source) {
            SpeechSource.OPENAI -> SpeechEndpoint("https://api.openai.com/v1/audio/transcriptions", "", "gpt-4o-mini-transcribe")
            SpeechSource.QWEN -> AsrProvider.QWEN.preset
            SpeechSource.SONIOX -> AsrProvider.SONIOX.preset
            SpeechSource.DOUBAO -> AsrProvider.DOUBAO.preset
            else -> null
        }
        return when (source) {
            SpeechSource.OPENAI -> TtsProvider.COMPATIBLE.preset()
            SpeechSource.QWEN -> TtsProvider.QWEN.preset()
            SpeechSource.DOUBAO -> TtsProvider.DOUBAO.preset()
            else -> null
        }
    }

    private fun resolve(source: SpeechSource, recording: Boolean): SpeechEndpoint? {
        val options = (if (recording) inputs else outputs)[source] ?: SpeechOptions()
        if (source == SpeechSource.CUSTOM) return options.endpoint()?.takeIf { recording || it.voice.isNotBlank() }
        val base = preset(source, recording) ?: return null
        val key = credential(source.service ?: return null) ?: return null
        val url = if (recording && source == SpeechSource.QWEN) {
            if (!workspace.matches(Regex("[a-zA-Z0-9-]{1,63}"))) return null
            base.url.replace("{WorkspaceId}", workspace)
        } else base.url
        return base.copy(key = key, url = url, model = options.model.ifBlank { base.model },
            voice = options.voice.ifBlank { base.voice })
    }

    internal val recognition get() = resolve(inputSource, true)
    internal val playback get() = resolve(outputSource, false)
    internal val configured get() = if (liveMode == LiveMode.REALTIME) realtime != null else
        (inputSource.device || recognition != null) && (outputSource.device || playback != null)
    internal val route get() = if (liveMode == LiveMode.COMBO)
        "COMBO/$inputSource/$outputSource" else "REALTIME/$realtimeProvider"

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
