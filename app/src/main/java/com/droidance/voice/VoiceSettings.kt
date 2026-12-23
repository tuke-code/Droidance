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
        COMPATIBLE -> SpeechEndpoint("https://api.openai.com/v1/audio/speech", "", "", "alloy", this)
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
enum class AsrProvider(val preset: SpeechEndpoint) {
    SONIOX(SpeechEndpoint("wss://stt-rt.soniox.com/transcribe-websocket", "", "stt-rt-v6")),
    QWEN(SpeechEndpoint("wss://{WorkspaceId}.cn-beijing.maas.aliyuncs.com/api-ws/v1/realtime", "", "qwen3-asr-flash-realtime")),
    DOUBAO(SpeechEndpoint("wss://openspeech.bytedance.com/api/v3/sauc/bigmodel_async", "", "volc.seedasr.sauc.duration"))
}

enum class VoiceProvider(val host: String) {
    DOUBAO("openspeech.bytedance.com"),
    OPENAI("api.openai.com"),
    SONIOX("stt-rt.soniox.com"),
    QWEN("dashscope.aliyuncs.com"),
    CUSTOM("");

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
enum class LiveMode {
    CUSTOM, SKYDIVE
}

@Serializable
data class VoiceSettings(
    val mode: LiveMode = LiveMode.SKYDIVE,
    val customProviderId: String = "",
    val customModelId: String = "",
    val skydiveStartMic: Boolean = true,
    val skydiveShowPointer: Boolean = true,
    val inputSource: String = LOCAL_VOICE,
    val outputSource: String = SYSTEM_VOICE,
    val inputs: Map<String, SpeechOptions> = emptyMap(),
    val outputs: Map<String, SpeechOptions> = emptyMap(),
    val systemSpeed: Float = 1f,
    val allowInterrupt: Boolean = true,
    val readReplies: Boolean = false,
    val skydiveReadReplies: Boolean = true,
    val skydiveSystemSpeed: Float = 1f,
    private val keys: Map<String, String> = emptyMap(),
    @kotlinx.serialization.Transient private val modelKeys: Map<VoiceProvider, String> = emptyMap()
) {
    override fun toString() = "VoiceSettings(redacted)"

    internal fun withProviders(configs: List<com.droidance.core.model.llm.models.ProviderConfig>) = copy(
        keys = keys.filterKeys { id -> VoiceProvider.entries.any { it.name == id && it != VoiceProvider.CUSTOM } },
        modelKeys = VoiceProvider.entries.mapNotNull { service ->
            configs.filter { it.isEnabled && service.accepts(it.baseUrl) }
                .map { it.apiKey }.filter(String::isNotBlank).distinct().singleOrNull()?.let { service to it }
        }.toMap()
    )

    internal fun valid() = systemSpeed in 0.5f..2f && skydiveSystemSpeed in 0.5f..2f &&
        keys.values.all { key -> key.all { it.code in 33..126 } }
    internal fun selected(kind: VoiceKind) = if (kind == VoiceKind.INPUT) inputSource else outputSource
    internal fun profiles(kind: VoiceKind) = if (kind == VoiceKind.INPUT) inputs else outputs
    internal fun select(kind: VoiceKind, id: String) =
        if (kind == VoiceKind.INPUT) copy(inputSource = id) else copy(outputSource = id)

    internal fun edit(kind: VoiceKind, id: String, profile: SpeechOptions?): VoiceSettings {
        require(id.isNotBlank() && id != LOCAL_VOICE && id != SYSTEM_VOICE)
        val entries = profiles(kind)
        val updated = if (profile == null) entries - id else entries + (id to profile)
        val next = if (kind == VoiceKind.INPUT) copy(inputs = updated) else copy(outputs = updated)
        return when {
            profile != null -> next.select(kind, id)
            id == selected(kind) -> next.select(kind, if (kind == VoiceKind.INPUT) LOCAL_VOICE else SYSTEM_VOICE)
            else -> next
        }
    }

    internal fun profile(kind: VoiceKind, id: String = selected(kind)): SpeechOptions? {
        if (id == LOCAL_VOICE) return null
        val saved = profiles(kind)[id]
        if (saved?.protocol != null) return saved
        val service = kind.protocols.firstOrNull { it.name == id } ?: return null
        val base = kind.template(service)
        return base.copy(
            model = saved?.model?.takeIf { it.isNotBlank() } ?: base.model,
            voice = saved?.voice?.takeIf { it.isNotBlank() } ?: base.voice,
            url = saved?.url?.takeIf { it.isNotBlank() } ?: base.url,
            key = saved?.key.orEmpty()
        )
    }

    // Only the matching service template can reference a stored credential. Never copy it to a profile.
    internal fun sharedKey(kind: VoiceKind, options: SpeechOptions): String? {
        val service = options.protocol ?: return null
        if (service == VoiceProvider.CUSTOM || service !in kind.protocols || options.url != kind.template(service).url) return null
        return (keys[service.name] ?: modelKeys[service])?.takeIf { it.isNotBlank() }
    }

    internal fun resolve(kind: VoiceKind, id: String = selected(kind)): SpeechEndpoint? {
        val options = profile(kind, id) ?: return null
        val key = options.key.ifBlank { sharedKey(kind, options).orEmpty() }
        return options.copy(key = key).endpoint(kind)
    }

    internal val streamProvider get() = when (profile(VoiceKind.INPUT)?.protocol) {
        VoiceProvider.QWEN -> AsrProvider.QWEN
        VoiceProvider.DOUBAO -> AsrProvider.DOUBAO
        VoiceProvider.SONIOX -> AsrProvider.SONIOX
        else -> null
    }
    internal val systemPlayback get() = outputSource == SYSTEM_VOICE
    internal val mp3 get() = profile(VoiceKind.OUTPUT)?.protocol == VoiceProvider.CUSTOM
    internal val playbackSpeed get() = when {
        systemPlayback -> systemSpeed
        else -> profile(VoiceKind.OUTPUT)?.speed ?: 1f
    }
    internal fun withSpeed(value: Float): VoiceSettings = when {
        systemPlayback -> copy(systemSpeed = value)
        else -> edit(VoiceKind.OUTPUT, outputSource, checkNotNull(profile(VoiceKind.OUTPUT)).copy(speed = value))
    }
    internal val recognition get() = resolve(VoiceKind.INPUT)
    internal val playback get() = resolve(VoiceKind.OUTPUT)
    internal val localModel get() = when (inputSource) {
        LOCAL_VOICE, SYSTEM_VOICE -> LocalModel.SENSE_VOICE
        else -> null
    }

    internal fun inputReady(context: Context) = localModel?.installed(context) ?: (recognition != null)
    internal fun outputReady(context: Context) = when (outputSource) {
        SYSTEM_VOICE -> systemSpeechAvailable(context, VoiceKind.OUTPUT)
        else -> playback != null
    }
    internal fun ready(context: Context) = when (mode) {
        LiveMode.SKYDIVE -> com.droidance.voice.skydive.SkydiveAccount.isSignedIn(context)
        LiveMode.CUSTOM -> inputReady(context) && outputReady(context)
    }
    internal val route get() = when (mode) {
        LiveMode.SKYDIVE -> "skydive"
        LiveMode.CUSTOM -> "$inputSource/$outputSource"
    }

    companion object {
        private val format = Json { ignoreUnknownKeys = true }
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
            val saved = format.decodeFromString<VoiceSettings>(data.decodeToString()).also { require(it.valid()) }
            val normalizedInput = if (saved.inputSource == SYSTEM_VOICE) saved.select(VoiceKind.INPUT, LOCAL_VOICE) else saved
            val settings = if (!normalizedInput.systemPlayback && normalizedInput.profile(VoiceKind.OUTPUT) == null)
                normalizedInput.select(VoiceKind.OUTPUT, SYSTEM_VOICE) else normalizedInput
            return settings.withProviders(providers)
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
            val ciphertext = cipher.doFinal(format.encodeToString(settings).encodeToByteArray())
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
