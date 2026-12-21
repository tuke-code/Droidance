// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice

import android.content.Context
import android.media.AudioAttributes
import android.util.Base64
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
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
    onQuiet: () -> Unit = {}
): Unit = withContext(Dispatchers.IO) {
    if (settings.inputSource == SYSTEM_VOICE) {
        recognizeSystem(context, visible, onQuiet, ready, onSpeech, partial, finalText)
        return@withContext
    }
    val audio = LiveAudio()
    if (settings.inputSource == LOCAL_VOICE) {
        val draft = if (live) { text: String -> if (visible()) partial(text) } else null
        recognizeLocally(context, audio, ready, onSpeech, onQuiet, draft) {
            check(visible())
            finalText(it)
        }
        return@withContext
    }
    val endpoint = checkNotNull(settings.recognition)
    val provider = settings.streamProvider
    if (provider != null) {
        val speech = StreamSpeech(provider, endpoint, partial, finalText)
        speech.run {
            ready()
            launch {
                audio.record(CloudSpeech.RATE, { if (it) onSpeech() else onQuiet() }) {
                    check(visible())
                    speech.send(it)
                }
            }
        }
    } else {
        val clips = Channel<ShortArray>(2)
        val buffer = ComboUtterance(tailFrames = if (live) 16 else 24)
        ready()
        launch {
            for (clip in clips) {
                check(visible())
                val request = CloudSpeech.transcription(endpoint, clip, clip.size)
                val result = CloudSpeech.send(request, 128 * 1024L)
                val transcript = Json.parseToJsonElement(result.decodeToString()).jsonObject.getValue("text").jsonPrimitive
                check(transcript.isString && visible())
                if (transcript.content.isNotBlank()) finalText(transcript.content.trim())
            }
        }
        audio.record(CloudSpeech.RATE, { speaking ->
            if (speaking) onSpeech() else onQuiet()
            buffer.speech(speaking)
        }) {
            check(visible())
            buffer.append(Base64.decode(it, Base64.NO_WRAP))?.let { clip ->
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
        // Overlap decoding with the last 160 ms of quiet. Never submit a preview.
        if (tail == 8 && !overflow) preview?.invoke(samples.copyOf(size))
        if (tail > 0) return null
        if (overflow) preview?.invoke(null)
        recording = false
        val clip = if (overflow) null else samples.copyOf(size)
        size = 0
        overflow = false
        return clip
    }
}

/** Stream native-rate mono PCM for Live, chat replies and voice previews. */
internal suspend fun speakPcm(
    context: Context,
    settings: VoiceSettings,
    audio: LiveAudio,
    parts: Flow<String>,
    onPacket: () -> Unit = {}
) {
    val engine = settings.offlinePlayback
    if (engine == null) {
        StreamSpeaker(checkNotNull(settings.playback), audio).speak(parts, onPacket)
        return
    }
    val sink = audio.sink()
    StreamSpeaker.phrases(parts, maxChars = 32).collect { phrase ->
        engine.synthesize(context, phrase, if (settings.outputSource == MELO_VOICE) 0 else settings.offlineVoice.speaker) { samples ->
            var start = 0
            while (start < samples.size) {
                currentCoroutineContext().ensureActive()
                val end = minOf(start + 960, samples.size)
                val pcm = ByteBuffer.allocate((end - start) * 2).order(ByteOrder.LITTLE_ENDIAN)
                for (i in start until end) pcm.putShort((samples[i].coerceIn(-1f, 1f) * 32767f).toInt().toShort())
                onPacket()
                sink(pcm.array())
                start = end
            }
        }
    }
}

internal suspend fun speakReply(
    context: Context,
    settings: VoiceSettings,
    text: String,
    media: Boolean = false
): Unit = withContext(Dispatchers.IO) {
    if (settings.systemPlayback) {
        speakSystem(context, text, settings.playbackSpeed)
    } else if (settings.mp3) {
        CloudSpeech.speak(checkNotNull(settings.playback), text, settings.playbackSpeed)
    } else {
        val audio = LiveAudio()
        launch {
            audio.play(if (media) AudioAttributes.USAGE_MEDIA else AudioAttributes.USAGE_VOICE_COMMUNICATION,
                settings.playbackSpeed, settings.pitch, settings.sampleRate)
        }
        try {
            speakPcm(context, settings, audio, flowOf(text))
        } finally {
            audio.finish()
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
