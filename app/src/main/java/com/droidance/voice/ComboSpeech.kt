// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice

import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal suspend fun listenSpeech(
    context: Context,
    settings: VoiceSettings,
    partial: (String) -> Unit,
    finalText: (String) -> Unit,
    ready: suspend () -> Unit = {},
    onSpeech: () -> Unit = {},
    visible: () -> Boolean = { true },
    live: Boolean = false,
    onQuiet: () -> Unit = {},
    onEmpty: () -> Unit = {}
): Unit = withContext(Dispatchers.IO) {
    val source = settings.effectiveInput(context)
    if (source == SYSTEM_VOICE) {
        recognizeSystem(context, visible, onQuiet, ready, onSpeech, partial, finalText, onEmpty)
        return@withContext
    }
    val audio = LiveAudio()
    if (source == LOCAL_VOICE) {
        val draft = if (live) { text: String -> if (visible()) partial(text) } else null
        recognizeLocally(context, audio, ready, onSpeech, onQuiet, draft, onEmpty) {
            check(visible())
            finalText(it)
        }
        return@withContext
    }
    val endpoint = checkNotNull(settings.recognition)
    val provider = settings.streamProvider
    if (provider != null) {
        val speech = StreamSpeech(provider, endpoint, partial, finalText, onEmpty = onEmpty)
        speech.run {
            ready()
            launch {
                audio.recordPcm(CloudSpeech.RATE, { if (it) onSpeech() else onQuiet() }) {
                    check(visible())
                    speech.send(it)
                }
            }
        }
    } else {
        val clips = Channel<ShortArray>(2)
        val buffer = ComboUtterance(tailFrames = if (live) 12 else 24)
        ready()
        launch {
            for (clip in clips) {
                check(visible())
                val request = CloudSpeech.transcription(endpoint, clip, clip.size)
                val result = CloudSpeech.send(request, 128 * 1024L)
                val transcript = Json.parseToJsonElement(result.decodeToString()).jsonObject.getValue("text").jsonPrimitive
                check(transcript.isString && visible())
                if (transcript.content.isNotBlank()) finalText(transcript.content.trim()) else onEmpty()
            }
        }
        audio.recordPcm(CloudSpeech.RATE, { speaking ->
            if (speaking) onSpeech() else onQuiet()
            buffer.speech(speaking)
        }) {
            check(visible())
            buffer.append(it)?.let { clip ->
                check(clips.trySend(clip).isSuccess)
            }
        }
    }
}

/** Keep 300 ms before onset. Rolling drafts are never candidates for final submission. */
internal class ComboUtterance(
    private val tailFrames: Int = 24,
    private val draft: ((ShortArray) -> Unit)? = null,
    private val preview: ((ShortArray?) -> Unit)? = null
) {
    private val samples = ShortArray(CloudSpeech.RATE * 30)
    private val preRoll = CloudSpeech.RATE * 3 / 10
    private var size = 0
    private var recording = false
    private var tail = 0
    private var overflow = false
    private var spokenFrames = 0

    fun speech(active: Boolean) {
        if (active) {
            if (tail > 0) preview?.invoke(null)
            if (!recording) spokenFrames = 0
            recording = true
        }
        tail = if (active) 0 else tailFrames
    }

    fun append(frame: ByteArray): ShortArray? {
        val count = frame.size / 2
        if (size + count > samples.size) overflow = true
        if (!overflow) {
            ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(samples, size, count)
            size += count
        }
        if (!recording && size > preRoll) {
            samples.copyInto(samples, 0, size - preRoll, size)
            size = preRoll
        }
        if (!recording) return null
        if (tail == 0) {
            // SenseVoice decodes a whole clip. Bound speculative copies and CPU to the
            // first six seconds, starting at 440 ms and then every 400 ms of speech.
            spokenFrames++
            if (!overflow && spokenFrames in 22..300 && (spokenFrames - 22) % 20 == 0) {
                draft?.invoke(samples.copyOf(size))
            }
            return null
        }
        tail--
        // Overlap decoding with up to 160 ms of quiet. Never submit a preview.
        if (tail == minOf(8, tailFrames - 1) && !overflow) preview?.invoke(samples.copyOf(size))
        if (tail > 0) return null
        if (overflow) preview?.invoke(null)
        recording = false
        val clip = if (overflow) null else samples.copyOf(size)
        size = 0
        overflow = false
        return clip
    }
}

internal suspend fun speakReply(
    context: Context,
    settings: VoiceSettings,
    text: String
): Unit = withContext(Dispatchers.IO) {
    when {
        settings.systemPlayback -> SystemSpeaker(context, settings.playbackSpeed).use { it.speak(text) }
        settings.mp3 -> CloudSpeech.speak(checkNotNull(settings.playback), text, settings.playbackSpeed)
        else -> {
            val audio = LiveAudio()
            launch { audio.play(settings.playbackSpeed) }
            try {
                StreamSpeaker(checkNotNull(settings.playback), audio).speak(flowOf(text))
            } finally {
                audio.finish()
            }
        }
    }
}

/** Capture one utterance. Never send its text to a chat or a playback provider. */
internal suspend fun testRecognition(context: Context, settings: VoiceSettings): String =
    coroutineScope {
        val ready = CompletableDeferred<Unit>()
        val result = CompletableDeferred<String>()
        val capture = launch {
            listenSpeech(context, settings, {}, { if (it.isNotBlank()) result.complete(it) },
                ready = { ready.complete(Unit) })
        }
        try {
            withTimeoutOrNull(30_000) { ready.await() } ?: throw IOException("Microphone not ready")
            withTimeoutOrNull(15_000) { result.await() } ?: throw IOException("No transcript")
        } finally {
            capture.cancelAndJoin()
        }
    }
