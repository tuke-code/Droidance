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
    val tts: TtsProvider = TtsProvider.COMPATIBLE,
    val keyId: String = ""
) {
    override fun toString() = "SpeechEndpoint(redacted)"
}

@Serializable
data class LiveEndpoint(
    val provider: String,
    val url: String,
    val key: String,
    val model: String,
    val voice: String,
    val speed: Float = 1f,
    val keyId: String = "",
    val transcription: String = ""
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
enum class LiveMode { COMBO, FIXED, REALTIME }

enum class VoiceProvider(val host: String, private val liveEndpoint: LiveEndpoint? = null) {
    DOUBAO("openspeech.bytedance.com", LiveEndpoint("doubao", "wss://openspeech.bytedance.com/api/v3/realtime",
        "", "1.3.0.0", "zh_female_vv_jupiter_bigtts")),
    OPENAI("api.openai.com", LiveEndpoint("openai", "wss://api.openai.com/v1/realtime", "", "gpt-realtime-2.1", "marin")),
    GEMINI("generativelanguage.googleapis.com", LiveEndpoint("gemini",
        "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent",
        "", "gemini-4-live", "Kore")),
    SONIOX("stt-rt.soniox.com"),
    QWEN("dashscope.aliyuncs.com"),
    CUSTOM("");

    val endpoint get() = requireNotNull(liveEndpoint)
    val supportsLive get() = liveEndpoint != null

    fun accepts(url: String) = runCatching {
        val uri = URI(url)
        host.isNotBlank() && uri.scheme in setOf("https", "wss") && uri.host.equals(host, true) &&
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
    val inputSource: String = VoiceProvider.DOUBAO.name,
    val outputSource: String = VoiceProvider.DOUBAO.name,
    val inputs: Map<String, SpeechOptions> = emptyMap(),
    val outputs: Map<String, SpeechOptions> = emptyMap(),
    val workspace: String = "",
    val allowInterrupt: Boolean = true,
    private val speed: Float = 1f,
    val readReplies: Boolean = false,
    val realtimeProvider: String = if (live?.provider == "openai") VoiceProvider.OPENAI.name else VoiceProvider.DOUBAO.name,
    val duplex: Map<String, SpeechOptions> = emptyMap(),
    val fixedProviderId: String = "",
    val fixedModelId: String = "",
    private val keys: Map<VoiceProvider, String> = emptyMap(),
    @kotlinx.serialization.Transient private val modelKeys: Map<VoiceProvider, String> = emptyMap()
) {
    override fun toString() = "VoiceSettings($liveMode)"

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
    internal fun valid() = speed in 0.5f..2f && keys.values.all { key -> key.all { it.code in 33..126 } }

    internal fun selected(kind: VoiceKind) = when (kind) {
        VoiceKind.INPUT -> inputSource
        VoiceKind.OUTPUT -> outputSource
        VoiceKind.DUPLEX -> realtimeProvider
    }

    internal fun profiles(kind: VoiceKind) = when (kind) {
        VoiceKind.INPUT -> inputs
        VoiceKind.OUTPUT -> outputs
        VoiceKind.DUPLEX -> duplex
    }

    internal fun select(kind: VoiceKind, id: String) = when (kind) {
        VoiceKind.INPUT -> copy(inputSource = id)
        VoiceKind.OUTPUT -> copy(outputSource = id)
        VoiceKind.DUPLEX -> copy(realtimeProvider = id)
    }

    internal fun edit(kind: VoiceKind, id: String, profile: SpeechOptions?): VoiceSettings {
        val entries = profiles(kind)
        val updated = if (profile == null) entries - id else entries + (id to profile)
        val next = when (kind) {
            VoiceKind.INPUT -> copy(inputs = updated)
            VoiceKind.OUTPUT -> copy(outputs = updated)
            VoiceKind.DUPLEX -> copy(duplex = updated)
        }
        return when {
            profile != null -> next.select(kind, id)
            id == selected(kind) -> next.select(kind, "")
            else -> next
        }
    }

    // Provider IDs identify the editable starter settings. Added profiles have independent IDs and keys.
    internal fun profile(kind: VoiceKind, id: String = selected(kind)): SpeechOptions? {
        val saved = profiles(kind)[id]
        if (saved?.protocol != null) return saved
        val service = kind.protocols.firstOrNull { it.name == id } ?: return null
        val base = kind.template(service)
        return base.copy(
            model = saved?.model?.takeIf { it.isNotBlank() } ?: base.model,
            voice = saved?.voice?.takeIf { it.isNotBlank() } ?: base.voice,
            url = saved?.url?.takeIf { it.isNotBlank() } ?: base.url,
            key = saved?.key.orEmpty(),
            workspace = if (kind == VoiceKind.INPUT && service == VoiceProvider.QWEN) workspace else "",
            speed = if (kind == VoiceKind.OUTPUT) speed else 1f
        )
    }

    internal fun sharedService(kind: VoiceKind, id: String, profile: SpeechOptions): VoiceProvider? {
        val service = profile.protocol ?: return null
        if (service.name != id || service == VoiceProvider.CUSTOM || service !in kind.protocols) return null
        return service.takeIf { profile.url == kind.template(service).url }
    }

    internal fun resolve(kind: VoiceKind, id: String = selected(kind)): SpeechEndpoint? {
        val profile = profile(kind, id) ?: return null
        val service = sharedService(kind, id, profile)
        val options = if (service == null) profile else profile.copy(key = keyFor(service))
        return options.endpoint(kind)
    }

    internal val realtime get() = profile(VoiceKind.DUPLEX)?.let { options ->
        resolve(VoiceKind.DUPLEX)?.let {
            LiveEndpoint(checkNotNull(options.protocol).endpoint.provider, it.url, it.key, it.model, it.voice,
                options.speed ?: 1f, it.keyId, options.transcription)
        }
    }
    internal val streamProvider get() = when (profile(VoiceKind.INPUT)?.protocol) {
        VoiceProvider.QWEN -> AsrProvider.QWEN
        VoiceProvider.DOUBAO -> AsrProvider.DOUBAO
        VoiceProvider.SONIOX -> AsrProvider.SONIOX
        else -> null
    }
    internal val mp3 get() = profile(VoiceKind.OUTPUT)?.protocol == VoiceProvider.CUSTOM
    internal val playbackSpeed get() = profile(VoiceKind.OUTPUT)?.speed ?: 1f
    internal val recognition get() = resolve(VoiceKind.INPUT)
    internal val playback get() = resolve(VoiceKind.OUTPUT)
    internal val hasInput get() = inputSource == LOCAL_ASR || recognition != null
    internal fun inputReady(context: Context) = if (inputSource == LOCAL_ASR) LocalModel.installed(context) else recognition != null
    internal val configured get() = when (liveMode) {
        LiveMode.REALTIME -> realtime != null
        LiveMode.COMBO -> hasInput && playback != null
        LiveMode.FIXED -> hasInput && playback != null && fixedProviderId.isNotBlank() && fixedModelId.isNotBlank()
    }
    internal fun ready(context: Context): Boolean {
        if (!configured) return false
        if (liveMode == LiveMode.REALTIME) return true
        if (!inputReady(context)) return false
        return liveMode != LiveMode.FIXED || voiceProviders(context).getEnabledConfigs().any {
            it.id == fixedProviderId && (fixedModelId == it.defaultModel || fixedModelId in it.models)
        }
    }

    internal val route get() = when (liveMode) {
        LiveMode.REALTIME -> "REALTIME/$realtimeProvider"
        else -> "$liveMode/$inputSource/$outputSource"
    }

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
