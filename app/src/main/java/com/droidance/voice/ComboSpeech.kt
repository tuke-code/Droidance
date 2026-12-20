// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice

import android.content.Context
import android.media.AudioAttributes
import android.util.Base64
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
    visible: () -> Boolean = { true }
): Unit = withContext(Dispatchers.IO) {
    val audio = LiveAudio()
    val source = settings.inputSource
    if (source == SpeechSource.SYSTEM || source == SpeechSource.LOCAL) {
        recognizeLocally(context, source == SpeechSource.LOCAL, audio, ready, onSpeech,
            { check(visible()); partial(it) }, { check(visible()); finalText(it) })
        return@withContext
    }
    val endpoint = checkNotNull(settings.recognition)
    val provider = settings.streamProvider
    if (provider != null) {
        val speech = StreamSpeech(provider, endpoint, partial, finalText)
        speech.run {
            ready()
            launch {
                audio.record(CloudSpeech.RATE, { if (it) onSpeech() }) {
                    check(visible())
                    speech.send(it)
                }
            }
        }
    } else {
        val clips = Channel<ShortArray>(2)
        val buffer = ComboUtterance()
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
            if (speaking) onSpeech()
            buffer.speech(speaking)
        }) {
            check(visible())
            buffer.append(Base64.decode(it, Base64.NO_WRAP))?.let { clip ->
                check(clips.trySend(clip).isSuccess)
            }
        }
    }
}

/** Keep 300 ms before onset. Wait 320 ms locally or 480 ms for uploads
 * after the detector falls quiet. Never dispatch a truncated instruction. */
internal class ComboUtterance(private val tailFrames: Int = 24, private val preview: ((ShortArray?) -> Unit)? = null) {
    private val samples = ShortArray(CloudSpeech.RATE * 30)
    private val preRoll = CloudSpeech.RATE * 3 / 10
    private var size = 0
    private var recording = false
    private var tail = 0
    private var overflow = false

    fun speech(active: Boolean) {
        if (active) {
            if (tail > 0) preview?.invoke(null)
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
        if (!recording || tail == 0) return null
        tail--
        // Start decoding after 160 ms of silence, never dispatch until the endpoint.
        if (tail == tailFrames - 8 && !overflow) preview?.invoke(samples.copyOf(size))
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
    text: String,
    playback: LiveAudio? = null,
    media: Boolean = false
): Unit = withContext(Dispatchers.IO) {
    val output = settings.playback
    if (output == null) {
        check(settings.outputSource == SpeechSource.SYSTEM || settings.outputSource == SpeechSource.LOCAL)
        speakLocally(context, text, settings.outputSource == SpeechSource.LOCAL, settings.speed)
    } else if (settings.outputSource == SpeechSource.CUSTOM) {
        // The compatible speech endpoint defaults to MP3. Many servers do not offer raw PCM.
        CloudSpeech.speak(output, text, settings.speed)
    } else {
        val audio = playback ?: LiveAudio()
        if (playback == null) launch {
            audio.play(if (media) AudioAttributes.USAGE_MEDIA else AudioAttributes.USAGE_VOICE_COMMUNICATION,
                settings.speed)
        }
        try {
            StreamSpeaker(output, audio).speak(flowOf(text))
        } finally {
            if (playback == null) audio.finish()
        }
    }
}

/** Close the microphone before replay. No conversation runtime or device actions. */
internal suspend fun testVoice(context: Context, settings: VoiceSettings, onText: (String) -> Unit) =
    coroutineScope {
        val ready = CompletableDeferred<Unit>()
        val result = CompletableDeferred<String>()
        val capture = launch {
            listenSpeech(context, settings, {}, { if (it.isNotBlank()) result.complete(it) },
                ready = { ready.complete(Unit) })
        }
        val text = try {
            withTimeoutOrNull(30_000) { ready.await() } ?: throw IOException("Microphone not ready")
            withTimeoutOrNull(15_000) { result.await() } ?: throw IOException("No transcript")
        } finally {
            capture.cancelAndJoin()
        }
        withContext(Dispatchers.Main) { onText(text) }
        withTimeoutOrNull(30_000) { speakReply(context, settings, text, media = true) }
            ?: throw IOException("Playback timed out")
    }
