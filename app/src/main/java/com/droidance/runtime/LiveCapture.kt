// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.runtime

import android.os.SystemClock
import com.droidance.BuildConfig
import com.droidance.core.agent.device.ExecutionContext
import com.droidance.core.device.agent.device.SidecarSessionBinding
import com.droidance.core.device.agent.device.VirtualSpaceSidecarBridge
import com.droidance.core.device.tools.DeviceScreenFrame
import com.droidance.core.device.tools.observe.VisionFrameScaler
import kotlinx.coroutines.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.math.abs

@Serializable
internal data class LiveCapturePolicy(
    val maxLongEdge: Int, val maxPixels: Int, val jpegQuality: Int,
    val activeMs: Long, val idleMs: Long, val refreshMs: Long, val firstWaitMs: Long, val maxAgeMs: Long
) {
    init {
        require(maxLongEdge in 640..2560 && maxPixels in 262144..5000000 && jpegQuality in 30..95)
        require(activeMs in 50..300 && idleMs in activeMs..1000 && refreshMs in idleMs..3000)
        require(firstWaitMs in 0..1000 && maxAgeMs in refreshMs..4000)
    }

    fun scaler() = VisionFrameScaler.Config(maxLongEdge, maxPixels, jpegQuality)

    fun interval(quietMs: Long) = if (quietMs < idleMs) activeMs else idleMs

    fun reusable(ageMs: Long, original: String?, foreground: String?, colors: IntArray, fresh: IntArray) =
        ageMs in 0..maxAgeMs && !original.isNullOrBlank() && original == foreground &&
            colors.isNotEmpty() && colors.contentEquals(fresh)
}

/** One optional, read-only preflight under the existing main-screen lease. No frame crosses IPC. */
internal object LiveCapture {
    /** A change in the 64 × 64 luminance sample invalidates the preflight preview. */
    internal fun changed(before: ByteArray, after: ByteArray): Boolean {
        require(before.size == 4096 && after.size == 4096)
        return before.indices.any { i -> abs((before[i].toInt() and 255) - (after[i].toInt() and 255)) >= 8 }
    }

    private class Session(
        val id: String, val bridge: VirtualSpaceSidecarBridge, val policy: LiveCapturePolicy
    ) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<Session>
        @Volatile var binding: SidecarSessionBinding? = null
        val ready = CompletableDeferred<Unit>()
        val latest = AtomicReference<DeviceScreenFrame?>()
        @Volatile var preview: String? = null
        lateinit var worker: Job

        fun matches(execution: ExecutionContext) = execution.validDisplay && !execution.isVirtualSpace &&
            binding?.matches(execution.mode, execution.displayId, execution.backendSessionId) == true

        suspend fun watch(side: Int) {
            val lease = bridge.mainBinding() ?: return
            binding = lease
            var previous: ByteArray? = null
            var motionAt = SystemClock.elapsedRealtime()
            var dirty = true
            while (currentCoroutineContext().isActive && current.get() === this) {
                val now = SystemClock.elapsedRealtime()
                val sample = bridge.sampleFrame(lease)?.pixels ?: return
                currentCoroutineContext().ensureActive()
                if (previous != null && changed(previous, sample)) {
                    motionAt = now
                    preview = null
                    dirty = true
                }
                previous = sample
                val captured = latest.get()?.capturedAtElapsedMs
                if (captured == null || now - captured >= policy.refreshMs ||
                    (dirty && now - motionAt >= policy.activeMs)) {
                    val snapshot = bridge.captureFrame(lease, true, side)
                    currentCoroutineContext().ensureActive()
                    if (snapshot != null && current.get() === this) {
                        val frame = DeviceScreenFrame(snapshot.png, "live_preflight", lease.displayId,
                            producedAtMs = snapshot.producedAtMs, foregroundComponent = snapshot.foregroundComponent,
                            pixelReference = snapshot.pixelReference, capturedAtElapsedMs = now)
                        preview = null
                        latest.set(frame)
                        ready.complete(Unit)
                        // Reused by ObserveScreenTool through the frame's derivation cache.
                        val image = frame.modelFrame(policy.scaler())
                        currentCoroutineContext().ensureActive()
                        preview = image?.base64Jpeg
                        dirty = false
                    }
                }
                delay((policy.interval(now - motionAt) - (SystemClock.elapsedRealtime() - now)).coerceAtLeast(15))
            }
        }

        fun close() {
            worker.cancel()
            ready.complete(Unit)
            latest.set(null)
            preview = null
        }
    }

    private val current = AtomicReference<Session?>()

    fun start(id: String, entry: RuntimeOwnerEntryPoint, scope: CoroutineScope) {
        val rules = entry.rules()
        val policy = try {
            Json.decodeFromString<LiveCapturePolicy>(rules.readMarkdownSection("live_capture.md", "policy"))
        } catch (_: IllegalArgumentException) {
            // Bad optional configuration must not strand the active control lease.
            return
        }
        val session = Session(id, entry.sidecarBridge(), policy)
        session.worker = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            try {
                session.watch(rules.harnessPolicy().runtimeThresholds.preActionObservationSampleSide)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // Optional prefetch failure must not cancel the conversation or the owner.
                session.latest.set(null)
            } finally {
                session.ready.complete(Unit)
            }
        }
        current.getAndSet(session)?.close()
        session.worker.start()
    }

    fun context(id: String): CoroutineContext = current.get()?.takeIf { it.id == id } ?: EmptyCoroutineContext

    /** A provisional frame is read-only. Only the Agent's newly validated frame may ground input. */
    fun peek(id: String): String? {
        val session = current.get()?.takeIf { it.id == id && it.worker.isActive } ?: return null
        val image = session.preview ?: return null
        val frame = session.latest.get() ?: return null
        val binding = session.binding ?: return null
        val component = frame.foregroundComponent?.takeIf { it.isNotBlank() } ?: return null
        if (component.substringBefore('/') in setOf(BuildConfig.APPLICATION_ID, "com.droidance", "com.droidance.debug"))
            return null
        val capture = frame.capturedAtElapsedMs ?: return null
        if (session.bridge.getForegroundComponent(binding.displayId, binding.runtimeMode, binding.backendSessionId)
            != component) return null
        return image.takeIf {
            current.get() === session && session.worker.isActive && session.preview === image &&
                SystemClock.elapsedRealtime() - capture in 0..session.policy.maxAgeMs
        }
    }

    suspend fun first(id: String): ByteArray? {
        val session = current.get()?.takeIf { it.id == id } ?: return null
        withTimeoutOrNull(session.policy.firstWaitMs) { session.ready.await() }
        session.worker.cancel()
        session.preview = null
        return session.latest.get()?.pngBytes?.takeIf { current.get() === session }
    }

    fun stop(id: String) {
        val session = current.get()?.takeIf { it.id == id } ?: return
        if (current.compareAndSet(session, null)) session.close()
    }

    fun scaler(execution: ExecutionContext?): VisionFrameScaler.Config? =
        execution?.let { current.get()?.takeIf { session -> session.matches(it) }?.policy?.scaler() }

    /** A preflight may have been captured mid-utterance. Recheck the window and the full decision
     * grid at staging. A rejected candidate must go through ordinary fresh capture on the bound display. */
    suspend fun resolve(provided: DeviceScreenFrame, execution: ExecutionContext): DeviceScreenFrame? {
        if (execution.isVirtualSpace) return provided
        val session = currentCoroutineContext()[Session] ?: return null
        if (current.get() !== session || !session.matches(execution)) return null
        val binding = session.binding ?: return null
        val frame = session.latest.getAndSet(null)?.takeIf { it.pngBytes === provided.pngBytes } ?: return null
        val reference = frame.pixelReference ?: return null
        val capture = frame.capturedAtElapsedMs ?: return null
        if (SystemClock.elapsedRealtime() - capture !in 0..session.policy.maxAgeMs) return null
        val sample = session.bridge.samplePixels(binding, reference.samples.map { it.physicalX to it.physicalY }) ?: return null
        val foreground = session.bridge.getForegroundComponent(execution.displayId, execution.mode, execution.backendSessionId)
        currentCoroutineContext().ensureActive()
        return frame.takeIf {
            current.get() === session && sample.displayId == execution.displayId &&
                sample.backendSessionId == execution.backendSessionId && frame.physicalSize == (sample.width to sample.height) &&
                session.policy.reusable(SystemClock.elapsedRealtime() - capture, frame.foregroundComponent,
                    foreground, reference.colors, sample.colors)
        }
    }
}
