// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice

import android.os.Bundle
import android.os.SystemClock
import android.util.Base64
import com.droidance.core.agent.tools.ModelCoordinateMapper.Point
import com.droidance.tools.FrameLocator
import com.droidance.runtime.RuntimeProcessClient
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.abs

/** Only raw pixels may authorize input. Numbered pixels and their map travel together. */
internal class LiveView(
    val raw: ByteArray,
    val image: ByteArray = raw,
    val points: Map<String, Point> = emptyMap()
)

/** Lightweight samples only schedule observations. They never authorize input. */
internal class LiveFrames(private val client: RuntimeProcessClient, private val id: String) {
    private val request = Bundle().apply { putString("id", id) }
    private val lock = Mutex()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var cached: ByteArray? = null
    private var base = 0L
    private var cachedAt = 0L
    private var pixels: ByteArray? = null
    private var pendingTiles = 0L
    private var motionAt = 0L
    private var verified = 0L
    private var dispatching = false
    private var burstUntil = 0L
    private var sampledAt = 0L
    @Volatile private var paused = false
    @Volatile private var speakingUntil = 0L
    @Volatile var captures = 0
        private set
    @Volatile var samples = 0
        private set
    @Volatile var changedTiles = 0L
        private set

    private val preparation = Mutex()
    private var prepared: LiveView? = null

    // Prepare only frames selected for a request, outside the capture and input lock.
    suspend fun view(raw: ByteArray): LiveView = preparation.withLock {
        prepared?.takeIf { raw.contentEquals(it.raw) }?.let { return@withLock it }
        val view = try {
            val targets = FrameLocator.locate(raw, null, 80L)
            if (targets?.markedImage != null && targets.points.isNotEmpty()) {
                LiveView(raw, Base64.decode(targets.markedImage, Base64.DEFAULT), targets.points)
            } else LiveView(raw)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            LiveView(raw)
        }
        prepared = view
        view
    }

    private fun now() = SystemClock.elapsedRealtime()

    fun speaking() {
        val start = now()
        val idle = start >= speakingUntil
        speakingUntil = start + 900
        if (idle) wake.trySend(Unit)
    }

    fun pause(value: Boolean) {
        paused = value
        wake.trySend(Unit)
    }

    suspend fun monitor() {
        while (currentCoroutineContext().isActive) {
            val interval = lock.withLock {
                if (paused) return@withLock 300L
                val started = now()
                if (verified == 0L || started - cachedAt > VERIFY_TTL) {
                    verified = 0L
                    sample()
                }
                val period = when {
                    started < burstUntil || dispatching || pendingTiles != 0L -> 55L
                    started < speakingUntil -> 95L
                    else -> 300L
                }
                (period - (now() - started)).coerceAtLeast(15)
            }
            withTimeoutOrNull(interval) { wake.receive() }
        }
    }

    private fun sample() {
        val next = client.transfer("liveSample", request).getByteArray("pixels")
        sampledAt = now()
        samples++
        val previous = pixels
        pixels = next
        if (next == null || previous == null) {
            // Transient unavailability is not evidence of stillness.
            pendingTiles = -1L
            motionAt = now()
            return
        }
        val changed = tileDelta(previous, next)
        if (changed != 0L) {
            pendingTiles = pendingTiles or changed
            motionAt = now()
        }
    }

    private fun capture(): Long {
        val reply = client.transfer("liveFrame", Bundle(request).apply { putLong("base", base) })
        val image = com.droidance.runtime.LiveFrameDelta.unpack(reply, cached, base)
        base = reply.getLong("frameId").also { check(it > 0) }
        if (!image.contentEquals(cached)) {
            cached = image
            changedTiles = pendingTiles.takeUnless { it == 0L } ?: -1L
        }
        captures++
        pendingTiles = 0
        cachedAt = now()
        return base
    }

    suspend fun latest(): ByteArray = lock.withLock {
        val time = now()
        val age = time - cachedAt
        val dirty = pendingTiles != 0L && (time - motionAt >= QUIET_MS || age >= MOTION_REFRESH)
        // Periodic refresh catches color-only or tiny changes missed by downsampling.
        if (cached == null || (!paused && !dispatching && time >= burstUntil &&
                (verified == 0L || age > VERIFY_TTL) && (dirty || age >= IDLE_REFRESH))) {
            check(!paused)
            capture()
        }
        checkNotNull(cached)
    }

    suspend fun verify(expected: ByteArray): Boolean = lock.withLock {
        verified = 0
        if (paused || dispatching) return@withLock false
        val token = capture()
        if (paused || !expected.contentEquals(cached)) return@withLock false
        verified = token
        true
    }

    suspend fun act(payload: Bundle, valid: () -> Boolean): Boolean {
        val token = lock.withLock {
            val frame = verified
            verified = 0
            if (paused || dispatching || frame == 0L || now() - cachedAt > VERIFY_TTL ||
                payload.getString("id") != id || !valid()) return false
            dispatching = true
            frame
        }
        var submitted = false
        try {
            val args = Bundle(payload).apply { putLong("frameId", token) }
            currentCoroutineContext().ensureActive()
            if (paused || !valid()) return false
            wake.trySend(Unit)
            submitted = true
            return client.transfer("liveAct", args).getBoolean("ok")
        } finally {
            withContext(NonCancellable) {
                lock.withLock {
                    dispatching = false
                    if (submitted) burstUntil = now() + SETTLE_TIMEOUT
                }
            }
        }
    }

    suspend fun settled(): ByteArray {
        val start = now()
        try {
            while (true) {
                delay(55)
                lock.withLock {
                    check(!paused && !dispatching)
                    if (sampledAt <= start || now() - sampledAt > 45) sample()
                    val elapsed = now() - start
                    if (elapsed >= SETTLE_TIMEOUT || (elapsed >= 110 && now() - motionAt >= QUIET_MS)) {
                        capture()
                        return checkNotNull(cached)
                    }
                }
            }
        } finally {
            withContext(NonCancellable) { lock.withLock { burstUntil = 0L } }
        }
    }

    companion object {
        private const val VERIFY_TTL = 350L
        private const val QUIET_MS = 65L
        private const val MOTION_REFRESH = 450L
        private const val IDLE_REFRESH = 2400L
        private const val SETTLE_TIMEOUT = 900L

        /** 64 x 64 luminance → 8 x 8 changed tiles, row-major. */
        internal fun tileDelta(before: ByteArray, after: ByteArray): Long {
            require(before.size == 4096 && after.size == 4096)
            var mask = 0L
            for (i in before.indices) {
                if (abs((before[i].toInt() and 255) - (after[i].toInt() and 255)) >= 8) {
                    val tile = (i / 512) * 8 + (i % 64) / 8
                    mask = mask or (1L shl tile)
                }
            }
            return mask
        }
    }
}
