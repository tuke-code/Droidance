// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice.skydive

import org.webrtc.EglBase
import org.webrtc.EncodedImage
import org.webrtc.HardwareVideoEncoderFactory
import org.webrtc.RtpParameters
import org.webrtc.RtpSender
import org.webrtc.VideoCodecInfo
import org.webrtc.VideoCodecStatus
import org.webrtc.VideoEncoder
import org.webrtc.VideoEncoderFactory
import org.webrtc.VideoFrame
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport

/**
 * STIME v3 user_data_unregistered SEI payload inserted before the first coded slice.
 * The server echoes this NTP millisecond so each incoming command identifies its source frame.
 */
internal object SkydiveSei {
    private val header = "0528768bb58b6d65473fa68d5354494d4503"
        .chunked(2)
        .map { it.toInt(16).toByte() }
        .toByteArray()

    const val HEADROOM = 72

    fun injectTimedSample(
        input: ByteBuffer,
        ntpMs: Long,
        elapsedUs: Long,
        out: ByteBuffer = ByteBuffer.allocateDirect(input.remaining() + HEADROOM)
    ): ByteBuffer {
        val sample = input.slice()
        val cut = (0 until sample.limit() - 3).firstOrNull { i ->
            sample.get(i).toInt() == 0 &&
                sample.get(i + 1).toInt() == 0 &&
                sample.get(i + 2).toInt() == 1 &&
                (sample.get(i + 3).toInt() and 31) in 1..5
        } ?: error("Missing H.264 slice")
        val at = if (cut > 0 && sample.get(cut - 1).toInt() == 0) cut - 1 else cut
        val fraction = (((ntpMs % 1000L) shl 32) + 999L) / 1000L
        val payload = ByteBuffer.allocate(42)
            .put(header)
            .putInt((ntpMs / 1000L).toInt())
            .putInt(fraction.toInt())
            .putLong(elapsedUs)
            .putLong(Long.MIN_VALUE)
            .array()
        out.clear()
        out.put(sample.duplicate().apply { limit(at) }).putInt(1).put(6)
        var zeros = 0
        for (b in payload) {
            if (zeros == 2 && (b.toInt() and 255) <= 3) {
                out.put(3)
                zeros = 0
            }
            out.put(b)
            zeros = if (b.toInt() == 0) zeros + 1 else 0
        }
        out.put(0x80.toByte()).put(sample.apply { position(at) })
        out.flip()
        return out.slice()
    }
}

/** Monotonic NTP millisecond clock shared across encoder recreations on one peer connection. */
internal class PictureClock(
    private val nowNanos: () -> Long = System::nanoTime,
    private val waitNanos: (Long) -> Unit = { LockSupport.parkNanos(it) },
    private val originMs: Long = System.currentTimeMillis() + 2_208_988_800_000L
) {
    private val startNanos = nowNanos()
    private var earliestNanos = 0L

    fun next(): Pair<Long, Long> {
        var elapsed = nowNanos() - startNanos
        while (elapsed < earliestNanos) {
            check(!Thread.currentThread().isInterrupted)
            waitNanos(earliestNanos - elapsed)
            elapsed = nowNanos() - startNanos
        }
        val millis = elapsed / 1_000_000L
        earliestNanos = (millis + 1L) * 1_000_000L
        return (originMs + millis) to (elapsed / 1_000L)
    }
}

internal class SkydiveVideoEncoderFactory(
    eglContext: EglBase.Context,
    private val frameEpochs: () -> Pair<Int, Int>,
    private val onEncodedFrame: (window: Int, authority: Int, stampMs: Long, width: Int, height: Int) -> Unit,
    private val onFailed: () -> Unit
) : VideoEncoderFactory {
    companion object {
        const val MAX_FPS = 30
        const val MAX_BITRATE_BPS = 1_500_000

        /** Keeps even H.264 dimensions and a constant 540 px short edge in both orientations. */
        fun captureSize(width: Int, height: Int): Pair<Int, Int> {
            val safeW = width.coerceAtLeast(2)
            val safeH = height.coerceAtLeast(2)
            val longEdge = (270 * maxOf(safeW, safeH) / minOf(safeW, safeH)) * 2
            return if (safeW > safeH) longEdge to 540 else 540 to longEdge
        }

        fun configureSender(sender: RtpSender) {
            val params = sender.parameters
            params.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
            params.encodings.forEach { it.maxBitrateBps = MAX_BITRATE_BPS }
            sender.setParameters(params)
        }
    }

    private val delegate = HardwareVideoEncoderFactory(eglContext, false, false)
    private val clock = PictureClock()

    override fun getSupportedCodecs(): Array<VideoCodecInfo> =
        delegate.supportedCodecs.filter { it.name == "H264" }.toTypedArray()

    override fun createEncoder(codec: VideoCodecInfo): VideoEncoder? {
        if (codec.name != "H264") return null
        val encoder = delegate.createEncoder(codec) ?: return null
        return object : VideoEncoder by encoder {
            private val spare = AtomicReference<ByteBuffer>()
            private val frameWindowsLock = Any()
            private val frameWindows = object : LinkedHashMap<Long, Pair<Int, Int>>(256, 0.75f, false) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Pair<Int, Int>>?): Boolean =
                    size > 256
            }

            override fun encode(frame: VideoFrame, info: VideoEncoder.EncodeInfo): VideoCodecStatus {
                synchronized(frameWindowsLock) {
                    frameWindows[frame.timestampNs / 1_000_000L] = frameEpochs()
                }
                return encoder.encode(frame, info)
            }

            override fun initEncode(settings: VideoEncoder.Settings, callback: VideoEncoder.Callback): VideoCodecStatus =
                encoder.initEncode(settings) { image, info ->
                    try {
                        val needed = image.buffer.remaining() + SkydiveSei.HEADROOM
                        val storage = spare.getAndSet(null)?.takeIf { it.capacity() >= needed }
                            ?: ByteBuffer.allocateDirect(needed)
                        val timed = synchronized(clock) {
                            val (stampMs, elapsedUs) = clock.next()
                            val payload = SkydiveSei.injectTimedSample(image.buffer, stampMs, elapsedUs, storage)
                            val wrapped = EncodedImage.builder()
                                .setBuffer(payload) { spare.compareAndSet(null, storage) }
                                .setEncodedWidth(image.encodedWidth)
                                .setEncodedHeight(image.encodedHeight)
                                .setCaptureTimeNs(image.captureTimeNs)
                                .setRotation(image.rotation)
                                .setFrameType(image.frameType)
                                .setQp(image.qp)
                                .createEncodedImage()
                            try {
                                val captureMs = image.captureTimeNs / 1_000_000L
                                val epochs = synchronized(frameWindowsLock) {
                                    frameWindows.remove(captureMs) ?: run {
                                        val nearestKey = frameWindows.keys.minByOrNull { kotlin.math.abs(it - captureMs) }
                                            ?.takeIf { kotlin.math.abs(it - captureMs) <= 10L }
                                        if (nearestKey != null) frameWindows.remove(nearestKey) else null
                                    }
                                } ?: frameEpochs()
                                if (epochs.first >= 0 && epochs.second >= 0) {
                                    onEncodedFrame(epochs.first, epochs.second, stampMs, image.encodedWidth, image.encodedHeight)
                                }
                                wrapped
                            } catch (t: Throwable) {
                                wrapped.release()
                                throw t
                            }
                        }
                        try {
                            callback.onEncodedFrame(timed, info)
                        } finally {
                            timed.release()
                        }
                    } catch (_: Exception) {
                        onFailed()
                    }
                }
        }
    }
}
