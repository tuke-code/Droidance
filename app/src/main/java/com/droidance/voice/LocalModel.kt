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

internal enum class LocalModel(private val folder: String, private val pack: VoicePack) {
    SENSE_VOICE("sensevoice-20240717", VoicePack.huggingFace(
        "csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/" +
            "resolve/2365baeacb507f821a0c8120fcee3d484dba7a07/",
        VoicePack.Asset("tokens.txt", 315894, "f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc"),
        VoicePack.Asset("model.int8.onnx", 239233841, "c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51")
    ));

    val megabytes get() = ((pack.bytes + 999_999) / 1_000_000).toInt()
    fun directory(context: Context) = File(context.noBackupFilesDir, folder)
    fun installed(context: Context) = pack.installed(directory(context))
    suspend fun download(context: Context, progress: (Float) -> Unit) = pack.download(directory(context), progress)

    fun open(context: Context): OfflineRecognizer {
        check(installed(context))
        val root = directory(context)
        val config = OfflineRecognizerConfig().apply {
            modelConfig.senseVoice.model = root.resolve("model.int8.onnx").absolutePath
            modelConfig.senseVoice.useInverseTextNormalization = true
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
    onEmpty: () -> Unit = {},
    onDropped: () -> Unit = {}
) = withContext(Dispatchers.IO) {
    val model = checkNotNull(settings.localModel)
    val recognizer = model.open(context)
    try {
        coroutineScope {
            val segments = Channel<Deferred<String>>(3)
            val decoder = Mutex()
            suspend fun transcribe(samples: ShortArray): String {
                currentCoroutineContext().ensureActive()
                val stream = recognizer.createStream()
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
                tailFrames = if (partial != null) 8 else 12,
                draft = if (partial != null) ::offerDraft else null,
                dropped = onDropped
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
