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
enum class OfflineVoice(val speaker: Int, val pitch: Float = 1f) {
    FEMALE(22), MALE(67), CARTOON(3, 1.16f)
}

@Serializable
data class VoiceSettings(
    val inputSource: String = LOCAL_VOICE,
    val outputSource: String = LOCAL_VOICE,
    val inputs: Map<String, SpeechOptions> = emptyMap(),
    val outputs: Map<String, SpeechOptions> = emptyMap(),
    val offlineVoice: OfflineVoice = OfflineVoice.FEMALE,
    val speed: Float = 1f,
    val systemSpeed: Float = 1f,
    val allowInterrupt: Boolean = true,
    val readReplies: Boolean = false,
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

    internal fun valid() = speed in 0.5f..2f && systemSpeed in 0.5f..2f && keys.values.all { key -> key.all { it.code in 33..126 } }
    internal fun selected(kind: VoiceKind) = if (kind == VoiceKind.INPUT) inputSource else outputSource
    internal fun profiles(kind: VoiceKind) = if (kind == VoiceKind.INPUT) inputs else outputs
    internal fun select(kind: VoiceKind, id: String) =
        if (kind == VoiceKind.INPUT) copy(inputSource = id) else copy(outputSource = id)

    internal fun edit(kind: VoiceKind, id: String, profile: SpeechOptions?): VoiceSettings {
        require(id.isNotBlank() && id != LOCAL_VOICE && id != SYSTEM_VOICE && id != MELO_VOICE)
        val entries = profiles(kind)
        val updated = if (profile == null) entries - id else entries + (id to profile)
        val next = if (kind == VoiceKind.INPUT) copy(inputs = updated) else copy(outputs = updated)
        return when {
            profile != null -> next.select(kind, id)
            id == selected(kind) -> next.select(kind, LOCAL_VOICE)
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
    internal val offlinePlayback get() = when (outputSource) {
        LOCAL_VOICE -> OfflinePlayback.Kokoro
        MELO_VOICE -> OfflinePlayback.Melo
        else -> null
    }
    internal val localPlayback get() = offlinePlayback != null
    internal val sampleRate get() = offlinePlayback?.sampleRate ?: 24000
    internal val systemPlayback get() = outputSource == SYSTEM_VOICE
    internal val mp3 get() = profile(VoiceKind.OUTPUT)?.protocol == VoiceProvider.CUSTOM
    internal val playbackSpeed get() = when {
        systemPlayback -> systemSpeed
        localPlayback -> speed
        else -> profile(VoiceKind.OUTPUT)?.speed ?: 1f
    }
    internal val pitch get() = if (outputSource == LOCAL_VOICE) offlineVoice.pitch else 1f
    internal fun withSpeed(value: Float): VoiceSettings = when {
        systemPlayback -> copy(systemSpeed = value)
        localPlayback -> copy(speed = value)
        else -> edit(VoiceKind.OUTPUT, outputSource, checkNotNull(profile(VoiceKind.OUTPUT)).copy(speed = value))
    }
    internal val recognition get() = resolve(VoiceKind.INPUT)
    internal val playback get() = resolve(VoiceKind.OUTPUT)
    internal fun inputReady(context: Context) = when (inputSource) {
        SYSTEM_VOICE -> systemSpeechAvailable(context, VoiceKind.INPUT)
        LOCAL_VOICE -> LocalModel.installed(context)
        else -> recognition != null
    }
    internal fun outputReady(context: Context) = when (outputSource) {
        SYSTEM_VOICE -> systemSpeechAvailable(context, VoiceKind.OUTPUT)
        LOCAL_VOICE, MELO_VOICE -> checkNotNull(offlinePlayback).installed(context)
        else -> playback != null
    }
    internal fun ready(context: Context) = inputReady(context) && outputReady(context)
    internal val route get() = "$inputSource/$outputSource"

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
            return format.decodeFromString<VoiceSettings>(data.decodeToString()).also { require(it.valid()) }.withProviders(providers)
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
