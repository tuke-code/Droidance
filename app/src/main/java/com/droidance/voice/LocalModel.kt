// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice

import android.content.Context
import android.util.Base64
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import java.io.File
import java.net.URL
import java.security.MessageDigest
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal object LocalModel {
    private const val HOST = "https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/main/"
    private const val MODEL = "model.int8.onnx"
    private const val TOKENS = "tokens.txt"
    private val lock = Mutex()
    private fun directory(context: Context) = File(context.noBackupFilesDir, "sensevoice-20240717")

    fun installed(context: Context): Boolean = directory(context).run {
        resolve(MODEL).length() == 239233841L && resolve(TOKENS).length() == 315894L
    }

    suspend fun download(context: Context) = withContext(Dispatchers.IO) {
        lock.withLock {
            val root = directory(context)
            root.mkdirs()
            fetch(root.resolve(TOKENS), 315894, "f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc")
            fetch(root.resolve(MODEL), 239233841, "c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51")
        }
    }

    private suspend fun fetch(file: File, size: Int, hash: String) {
        if (file.length() == size.toLong()) return
        val temp = File.createTempFile("sense", ".part", file.parentFile)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            val connection = URL(HOST + file.name).openConnection().apply {
                connectTimeout = 20000
                readTimeout = 30000
            }
            connection.getInputStream().use { input ->
                temp.outputStream().use { out ->
                    val buffer = ByteArray(65536)
                    var remaining = size
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        remaining -= count
                        check(remaining >= 0)
                        digest.update(buffer, 0, count)
                        out.write(buffer, 0, count)
                    }
                    check(remaining == 0)
                }
            }
            check(digest.digest().joinToString("") { "%02x".format(it) } == hash)
            check(temp.renameTo(file))
        } finally {
            temp.delete()
        }
    }

    fun open(context: Context): OfflineRecognizer {
        check(installed(context))
        val root = directory(context)
        val config = OfflineRecognizerConfig().apply {
            modelConfig.senseVoice.model = root.resolve(MODEL).absolutePath
            modelConfig.senseVoice.useInverseTextNormalization = true
            modelConfig.tokens = root.resolve(TOKENS).absolutePath
            modelConfig.numThreads = 2
        }
        return OfflineRecognizer(null, config)
    }
}

// Keep capture running during inference. Retain 300 ms before speech and bridge brief pauses.
internal suspend fun recognizeSenseVoice(
    context: Context,
    audio: LiveAudio,
    ready: suspend () -> Unit,
    onSpeech: () -> Unit,
    finalText: (String) -> Unit
) = withContext(Dispatchers.IO) {
    val recognizer = LocalModel.open(context)
    try {
        coroutineScope {
            val segments = Channel<Deferred<String>>(3)
            val decoder = Mutex()
            fun decode(samples: ShortArray) = async(Dispatchers.Default) {
                decoder.withLock {
                    ensureActive()
                    val stream = recognizer.createStream()
                    try {
                        stream.acceptWaveform(FloatArray(samples.size) { samples[it] / 32768f }, 16000)
                        recognizer.decode(stream)
                        ensureActive()
                        recognizer.getResult(stream).text.trim()
                    } finally {
                        stream.release()
                    }
                }
            }
            launch {
                for (segment in segments) segment.await().takeIf(String::isNotEmpty)?.let(finalText)
            }
            var candidate: Deferred<String>? = null
            val buffer = ComboUtterance(tailFrames = 16) { preview ->
                candidate?.cancel()
                candidate = preview?.let(::decode)
            }
            ready()
            audio.record(16000, { speech ->
                if (speech) onSpeech()
                buffer.speech(speech)
            }) { packet ->
                buffer.append(Base64.decode(packet, Base64.NO_WRAP))?.let { clip ->
                    check(segments.trySend(candidate ?: decode(clip)).isSuccess)
                    candidate = null
                }
            }
        }
    } finally {
        recognizer.release()
    }
}
