// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice.skydive

import kotlin.math.roundToInt

/** One timestamped video frame emitted to Skydive, bound to device frame and authority epochs. */
internal data class SkydiveFrame(
    val stampMs: Long,
    val inputWindow: Int,
    val authorityEpoch: Int = 0,
    val videoWidth: Int,
    val videoHeight: Int,
    val deviceWidth: Int,
    val deviceHeight: Int,
    val recordedAtMs: Long = System.currentTimeMillis()
) {
    fun inBounds(x: Int, y: Int): Boolean =
        x in 0 until videoWidth && y in 0 until videoHeight

    fun toDevicePoint(x: Int, y: Int): Pair<Int, Int> {
        val clampedX = x.coerceIn(0, (videoWidth - 1).coerceAtLeast(0))
        val clampedY = y.coerceIn(0, (videoHeight - 1).coerceAtLeast(0))
        if (videoWidth <= 0 || videoHeight <= 0 || deviceWidth <= 0 || deviceHeight <= 0) {
            return clampedX to clampedY
        }
        val mappedX = (clampedX.toFloat() * deviceWidth / videoWidth).roundToInt()
            .coerceIn(0, deviceWidth - 1)
        val mappedY = (clampedY.toFloat() * deviceHeight / videoHeight).roundToInt()
            .coerceIn(0, deviceHeight - 1)
        return mappedX to mappedY
    }
}

/**
 * Tracks recent encoded H.264 frames keyed by their STIME v3 NTP millisecond timestamp.
 * Frames from obsolete authority epochs or dimensions are cleared immediately.
 * Action-driven frame-epoch bumps evict unpinned frames while preserving an actively pinned
 * frame for an in-flight drag or protected continuation chain.
 */
internal class SkydiveFrameRegistry(private val maxEntries: Int = 256) {
    private val frames = LinkedHashMap<Long, SkydiveFrame>()
    private var lastStampMs: Long = -1L
    private var pinnedStampMs: Long? = null

    @Volatile var latest: SkydiveFrame? = null
        private set

    @Synchronized
    fun record(frame: SkydiveFrame): Boolean {
        if (frame.videoWidth <= 0 || frame.videoHeight <= 0 || frame.stampMs <= lastStampMs) {
            return false
        }
        val previous = latest
        if (previous != null) {
            if (frame.authorityEpoch < previous.authorityEpoch) {
                return false
            }
            if (frame.authorityEpoch == previous.authorityEpoch && frame.inputWindow < previous.inputWindow) {
                return false
            }
            if (frame.authorityEpoch != previous.authorityEpoch ||
                frame.videoWidth != previous.videoWidth ||
                frame.videoHeight != previous.videoHeight
            ) {
                frames.clear()
                pinnedStampMs = null
            }
        }
        lastStampMs = frame.stampMs
        frames[frame.stampMs] = frame
        latest = frame
        while (frames.size > maxEntries) {
            val victim = frames.keys.firstOrNull { it != pinnedStampMs } ?: break
            frames.remove(victim)
        }
        return true
    }

    @Synchronized
    fun get(stampMs: Long): SkydiveFrame? = frames[stampMs]

    @Synchronized
    fun pin(stampMs: Long?) {
        pinnedStampMs = stampMs
    }

    /**
     * Drops frames from obsolete authority epochs while preserving recent frames from
     * the active authority epoch so consecutive actions are not falsely blocked.
     */
    @Synchronized
    fun pruneStale(@Suppress("UNUSED_PARAMETER") currentWindow: Int, currentAuthority: Int) {
        pinnedStampMs = null
        val iterator = frames.entries.iterator()
        while (iterator.hasNext()) {
            val frame = iterator.next().value
            if (frame.authorityEpoch != currentAuthority) {
                iterator.remove()
            }
        }
    }

    @Synchronized
    fun size(): Int = frames.size

    @Synchronized
    fun clear() {
        frames.clear()
        pinnedStampMs = null
    }
}
