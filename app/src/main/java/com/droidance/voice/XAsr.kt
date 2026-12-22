// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice

import android.content.Context
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

// Sherpa accepts pre-tokenized phrases separated by '/'. Only pass vocabulary pieces,
// never interpret user text as decoder directives. X-ASR marks each Han character as a word.
internal fun encodeHotwords(phrases: String, vocabulary: Set<String>): String {
    val maxPiece = vocabulary.maxOfOrNull { it.length } ?: return ""
    return phrases.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(64)
        .mapNotNull { phrase ->
            if (phrase.length > 64 || phrase.any { it in "/:▁<>#" }) return@mapNotNull null
            val text = buildString {
                var boundary = true
                for (ch in phrase) {
                    if (ch.isWhitespace()) { boundary = true; continue }
                    val han = Character.UnicodeScript.of(ch.code) == Character.UnicodeScript.HAN
                    if (boundary || han) append('▁')
                    append(ch)
                    boundary = han
                }
            }
            var start = 0
            val pieces = mutableListOf<String>()
            while (start < text.length) {
                val end = (minOf(text.length, start + maxPiece) downTo start + 1)
                    .firstOrNull { text.substring(start, it) in vocabulary } ?: return@mapNotNull null
                pieces += text.substring(start, end)
                start = end
            }
            pieces.joinToString(" ")
        }.joinToString("/")
}

internal suspend fun recognizeStreaming(
    context: Context,
    settings: VoiceSettings,
    capture: LocalCapture,
    detector: LocalDetector,
    ready: suspend () -> Unit,
    onSpeech: () -> Unit,
    onQuiet: () -> Unit,
    partial: (String) -> Unit,
    finalText: (String) -> Unit,
    onEmpty: () -> Unit,
    onDropped: () -> Unit
) = coroutineScope {
    val model = LocalModel.X_ASR_STREAMING
    val root = model.directory(context)
    val hotwords = model.hotwords(context, settings.xAsrHotwords)
    val recognizer = OnlineRecognizer(null, OnlineRecognizerConfig().apply {
        modelConfig.transducer.encoder = root.resolve("encoder.int8.onnx").absolutePath
        modelConfig.transducer.decoder = root.resolve("decoder.onnx").absolutePath
        modelConfig.transducer.joiner = root.resolve("joiner.int8.onnx").absolutePath
        modelConfig.tokens = root.resolve("tokens.txt").absolutePath
        modelConfig.numThreads = 2
        enableEndpoint = false
        if (hotwords.isNotEmpty()) decodingMethod = "modified_beam_search"
    })
    // Decode off the recorder thread. A null frame marks a Silero endpoint.
    val frames = Channel<FloatArray?>(150)
    val decoder = launch(Dispatchers.Default) {
        var stream: OnlineStream? = null
        var last = ""
        var length = 0
        try {
            for (frame in frames) {
                if (frame != null) length += frame.size
                if (length > 16000 * 30) {
                    if (frame == null) {
                        stream?.release()
                        stream = null
                        length = 0
                        last = ""
                        onDropped()
                    }
                    continue
                }
                val current = stream ?: recognizer.createStream(hotwords).also { stream = it }
                if (frame == null) {
                    // Include a full chunk of right context before closing the feature extractor.
                    current.acceptWaveform(FloatArray(8000), 16000)
                    current.inputFinished()
                } else current.acceptWaveform(frame, 16000)
                if (frame != null && !recognizer.isReady(current)) continue
                while (recognizer.isReady(current)) {
                    ensureActive()
                    recognizer.decode(current)
                }
                ensureActive()
                val text = recognizer.getResult(current).text.trim()
                if (frame == null) {
                    current.release()
                    stream = null
                    length = 0
                    last = ""
                    if (text.isEmpty()) onEmpty() else finalText(text)
                } else if (text.isNotEmpty() && text != last) {
                    partial(text)
                    last = text
                }
            }
        } finally {
            stream?.release()
        }
    }
    try {
        val history = ArrayDeque<FloatArray>()
        var speaking = false
        ready()
        capture { frame ->
            val edge = detector.accept(frame)
            if (edge == true) {
                speaking = true
                onSpeech()
                while (history.isNotEmpty()) check(frames.trySend(history.removeFirst()).isSuccess)
            }
            if (speaking) {
                check(frames.trySend(frame.pcmFloats()).isSuccess)
                if (edge == false) {
                    speaking = false
                    onQuiet()
                    check(frames.trySend(null).isSuccess)
                }
            } else {
                history.addLast(frame.pcmFloats())
                if (history.size > 15) history.removeFirst()
            }
            true
        }
        frames.close()
        decoder.join()
    } finally {
        frames.close()
        withContext(NonCancellable) {
            decoder.cancelAndJoin()
            recognizer.release()
        }
    }
}
