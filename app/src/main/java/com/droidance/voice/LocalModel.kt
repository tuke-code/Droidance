// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice

import android.content.Context
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal const val X_ASR = "X_ASR"
private val xTokens = VoicePack.Asset("tokens.txt", 58806, "b818a60878b9aae978cbb8ad594acbd403d76d1af2e31ef4197c84e2dbdba27c")
private const val JOINER_SHA = "aedb7fa697b2ab43f20499826fff7c997eea7d67db77be97769aeeeb726e63b3"
private const val ENCODER = "encoder-epoch-99-avg-1.int8.onnx"
private const val DECODER = "decoder-epoch-99-avg-1.onnx"
private const val JOINER = "joiner-epoch-99-avg-1.int8.onnx"

internal enum class LocalModel(private val folder: String, private val pack: VoicePack) {
    SENSE_VOICE("sensevoice-20240717", VoicePack(
        "https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/" +
            "resolve/2365baeacb507f821a0c8120fcee3d484dba7a07/",
        VoicePack.Asset("tokens.txt", 315894, "f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc"),
        VoicePack.Asset("model.int8.onnx", 239233841, "c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51")
    )),
    X_ASR_OFFLINE("x-asr-20260603", VoicePack(
        "https://huggingface.co/csukuangfj2/sherpa-onnx-x-asr-zipformer-transducer-zh-en-punct-int8-2026-06-03/" +
            "resolve/ce812cc05d858539a68dd42e86f4fd7a9ce1acf0/",
        xTokens,
        VoicePack.Asset(JOINER, 2581422, JOINER_SHA),
        VoicePack.Asset(DECODER, 11309084, "a9fe7c320337e6f510809c028a8accf074d45f42aab852e2d29830babc41a3f9"),
        VoicePack.Asset(ENCODER, 161744450, "fe0198b52626f2a1012ebb6d6a7259c5137c4c964f3a524135e353f4687b5d14")
    )),
    X_ASR_STREAMING("x-asr-480ms-20260605", VoicePack(
        "https://huggingface.co/lorneluo/sherpa-onnx-x-asr-480ms-streaming-zipformer-transducer-zh-en-punct-int8-2026-06-05/" +
            "resolve/4b86b17a5b96dcf6026a73e2239271faa9d6f5df/",
        xTokens,
        VoicePack.Asset("joiner.int8.onnx", 2581422, JOINER_SHA),
        VoicePack.Asset("decoder.onnx", 11309084, "a1cbc9eac2d5e3fb6617a218c67ad6daaa7f4e0fd225f08b2c22ab0413c8c257"),
        VoicePack.Asset("encoder.int8.onnx", 155278641, "908596dcc137a73b95be908ca55e88caa1b3dbbe8027c171615f4b0609c5eb1e")
    ));

    val megabytes get() = ((pack.bytes + 999_999) / 1_000_000).toInt()
    fun directory(context: Context) = File(context.noBackupFilesDir, folder)
    fun installed(context: Context) = pack.installed(directory(context))
    suspend fun download(context: Context, progress: (Float) -> Unit) = pack.download(directory(context), progress)

    fun vocabulary(context: Context) = directory(context).resolve("tokens.txt").useLines { lines ->
        lines.map { it.substringBeforeLast(' ') }.toSet()
    }

    fun hotwords(context: Context, phrases: String): String =
        if (this == SENSE_VOICE || phrases.isBlank()) "" else encodeHotwords(phrases, vocabulary(context))

    fun open(context: Context, boost: Boolean): OfflineRecognizer {
        check(this != X_ASR_STREAMING && installed(context))
        val root = directory(context)
        val config = OfflineRecognizerConfig().apply {
            if (this@LocalModel == SENSE_VOICE) {
                modelConfig.senseVoice.model = root.resolve("model.int8.onnx").absolutePath
                modelConfig.senseVoice.useInverseTextNormalization = true
            } else {
                modelConfig.transducer.encoder = root.resolve(ENCODER).absolutePath
                modelConfig.transducer.decoder = root.resolve(DECODER).absolutePath
                modelConfig.transducer.joiner = root.resolve(JOINER).absolutePath
                if (boost) decodingMethod = "modified_beam_search"
            }
            modelConfig.tokens = root.resolve("tokens.txt").absolutePath
            modelConfig.numThreads = 2
        }
        return OfflineRecognizer(null, config)
    }
}

// Keep capture running during inference. Retain 300 ms before speech and bridge brief pauses.
internal suspend fun recognizeOffline(
    context: Context,
    settings: VoiceSettings,
    record: suspend (Int, (Boolean) -> Unit, (ByteArray) -> Unit) -> Unit,
    ready: suspend () -> Unit,
    onSpeech: () -> Unit,
    finalText: (String) -> Unit,
    partial: ((String) -> Unit)? = null,
    onQuiet: () -> Unit = {},
    onEmpty: () -> Unit = {}
) = withContext(Dispatchers.IO) {
    val model = checkNotNull(settings.localModel)
    val hotwords = model.hotwords(context, settings.xAsrHotwords)
    val recognizer = model.open(context, hotwords.isNotEmpty())
    try {
        coroutineScope {
            val segments = Channel<Deferred<String>>(3)
            val decoder = Mutex()
            suspend fun transcribe(samples: ShortArray): String {
                currentCoroutineContext().ensureActive()
                val stream = if (hotwords.isEmpty()) recognizer.createStream() else recognizer.createStream(hotwords)
                try {
                    stream.acceptWaveform(FloatArray(samples.size) { samples[it] / 32768f }, 16000)
                    recognizer.decode(stream)
                    currentCoroutineContext().ensureActive()
                    return recognizer.getResult(stream).text.trim()
                } finally {
                    stream.release()
                }
            }
            fun decode(samples: ShortArray) = async(Dispatchers.Default) {
                decoder.withLock { transcribe(samples) }
            }
            launch {
                for (segment in segments) segment.await().takeIf(String::isNotEmpty)?.let(finalText) ?: onEmpty()
            }
            var draft: Job? = null
            fun offerDraft(samples: ShortArray) {
                val publish = partial ?: return
                if (draft?.isActive == true) return
                draft = launch(Dispatchers.Default) {
                    // Never queue a speculative decode behind a final or another draft.
                    if (!decoder.tryLock()) return@launch
                    val text = try {
                        transcribe(samples)
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        // A short speculative clip can be undecodable. Keep listening.
                        return@launch
                    } finally {
                        decoder.unlock()
                    }
                    ensureActive()
                    if (text.isNotEmpty()) publish(text)
                }
            }
            var candidate: Deferred<String>? = null
            val buffer = ComboUtterance(
                tailFrames = if (partial != null) 4 else 12,
                draft = if (partial != null) ::offerDraft else null
            ) { preview ->
                candidate?.cancel()
                candidate = preview?.let(::decode)
            }
            ready()
            record(16000, { speech ->
                if (speech) onSpeech() else {
                    draft?.cancel()
                    onQuiet()
                }
                buffer.speech(speech)
            }) { packet ->
                buffer.append(packet)?.let { clip ->
                    check(segments.trySend(candidate ?: decode(clip)).isSuccess)
                    candidate = null
                }
            }
            segments.close()
        }
    } finally {
        recognizer.release()
    }
}
