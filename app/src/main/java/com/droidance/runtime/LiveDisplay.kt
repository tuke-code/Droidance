// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.runtime

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.SystemClock
import com.droidance.core.agent.device.RuntimeMode
import com.droidance.core.agent.tools.ModelCoordinateMapper
import com.droidance.core.device.agent.device.IMainScreenControl
import com.droidance.core.device.agent.device.SidecarSessionBinding
import kotlinx.coroutines.*
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicReference

/** The microphone and provider secrets stay in the app process. Only a visible session can
 * reserve one display. The existing task gate also excludes background automation. */
internal class LiveDisplay(private val context: android.content.Context, private val entry: RuntimeOwnerEntryPoint, private val scope: CoroutineScope) {
    private class Session(val id: String, val control: IMainScreenControl) {
        val pointer = com.droidance.core.device.agent.device.SidecarRuntimeSurface.Pointer()
        val end = CompletableDeferred<Unit>()
        lateinit var binding: SidecarSessionBinding
        var width = 0
        var height = 0
        var observed = 0L
        var frameId = 0L
        var previous: ByteArray? = null
        var previousSource: ByteArray? = null
        fun active() = !end.isCompleted && runCatching { control.active(id) }.getOrDefault(false)
    }

    private val current = AtomicReference<Session?>()
    val busy get() = current.get() != null
    private val bridge get() = entry.sidecarBridge()

    fun begin(args: Bundle): Bundle {
        val id = requireNotNull(args.getString("id"))
        val main = args.getBoolean("main")
        val session = Session(id, IMainScreenControl.Stub.asInterface(requireNotNull(args.getBinder("control"))))
        check(session.active() && current.compareAndSet(null, session))
        val ready = CompletableDeferred<Boolean>()
        scope.launch(Dispatchers.IO) {
            try {
                if (!main) check(entry.readiness().ensureReadyResult().ready)
                entry.liveGate().tryWhileIdle {
                    try {
                        check(session.active())
                        session.binding = if (main) {
                            bridge.authorizeMain(id, session.control) { entry.handRenderer().pointerBitmapPng() }
                            checkNotNull(bridge.mainBinding())
                        } else checkNotNull(entry.virtualSpace().activeBinding()).also {
                            check(it.displayId > 0 && it.runtimeMode == RuntimeMode.STANDARD && bridge.isBoundSessionAlive(it))
                        }
                        ready.complete(true)
                        withTimeoutOrNull(15 * 60_000L) {
                            while (session.active()) withTimeoutOrNull(500) { session.end.await() }
                        }
                    } finally {
                        session.end.complete(Unit)
                        synchronized(session) {
                            if (main) bridge.releaseMain(id)
                            session.pointer.close()
                        }
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // Fail closed. Never retry against a different display.
            } finally {
                current.compareAndSet(session, null)
                ready.complete(false)
            }
        }
        return Bundle().apply { putBoolean("ready", runBlocking { ready.await() }) }
    }

    fun command(op: String, args: Bundle): Bundle {
        val session = checkNotNull(current.get()?.takeIf { it.id == args.getString("id") })
        if (op == "liveEnd") {
            session.end.complete(Unit)
            return Bundle()
        }
        // The small, read-only sample has no input authority and never replaces the
        // coordinate reference. It may run while a gesture is in flight.
        if (op == "liveSample") {
            check(session.active() && bridge.isBoundSessionAlive(session.binding))
            val sample = bridge.sampleFrame(session.binding)
            check(session.active() && bridge.isBoundSessionAlive(session.binding))
            return Bundle().apply { putByteArray("pixels", sample?.pixels) }
        }
        return synchronized(session) {
            check(session.active() && bridge.isBoundSessionAlive(session.binding))
            if (op == "liveFrame") frame(session, args.getLong("base")) else act(session, args)
        }
    }

    private fun frame(s: Session, base: Long): Bundle {
        val bytes = checkNotNull(bridge.captureFrame(s.binding, true, 8)).png
        // Always take a fresh frame. An identical source can reuse its encoded representation
        // without another full-resolution decode, scale and JPEG compression.
        val encoded = if (bytes.contentEquals(s.previousSource)) checkNotNull(s.previous)
            else encodeFrame(s, bytes)
        check(s.active())
        s.observed = SystemClock.elapsedRealtime()
        val reply = LiveFrameDelta.pack(encoded, s.previous.takeIf { base == s.frameId }, base)
        s.previousSource = bytes
        s.previous = encoded
        reply.putLong("frameId", ++s.frameId)
        return reply
    }

    private fun encodeFrame(s: Session, bytes: ByteArray): ByteArray {
        val image = checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
        try {
            s.width = image.width
            s.height = image.height
            val ratio = minOf(1.0, 720.0 / minOf(s.width, s.height), 1280.0 / maxOf(s.width, s.height))
            val scaled = Bitmap.createScaledBitmap(image, (s.width * ratio).toInt(), (s.height * ratio).toInt(), true)
            val jpeg = ByteArrayOutputStream()
            try {
                for (quality in listOf(80, 60, 40, 20)) {
                    jpeg.reset()
                    check(scaled.compress(Bitmap.CompressFormat.JPEG, quality, jpeg))
                    if (jpeg.size() <= 190_000) break
                }
                check(jpeg.size() <= 190_000)
            }
            finally { if (scaled !== image) scaled.recycle() }
            return jpeg.toByteArray()
        } finally { image.recycle() }
    }

    private fun act(s: Session, args: Bundle): Bundle {
        check(s.observed > 0 && SystemClock.elapsedRealtime() - s.observed < 5000)
        check(args.getLong("frameId") == s.frameId)
        s.observed = 0
        val size = s.width to s.height
        val mapper = ModelCoordinateMapper(1f, size, size)
        fun value(key: String) = args.getInt(key, -1).also { require(it in 0..1000) }
        fun x(key: String) = mapper.toPhysical(value(key), 0).x
        fun y(key: String) = mapper.toPhysical(0, value(key)).y
        s.pointer.close()
        val op = args.getString("op")
        if (op == "highlight" || op == "arrow") {
            check(s.binding.displayId == 0 && s.active())
            val label = if (op == "highlight") requireNotNull(args.getString("text")).also {
                require(it.isNotBlank() && it.length <= 32 && it.none(Char::isISOControl))
            } else ""
            val x = x("x")
            val y = y("y")
            s.pointer.show(context, s.width, s.height, x, y,
                if (op == "arrow") x("toX") else x,
                if (op == "arrow") y("toY") else y, label)
            return Bundle().apply { putBoolean("ok", true) }
        }
        val result = when (op) {
            "tap" -> bridge.injectNative(s.binding, "tap ${x("x")} ${y("y")}")
            "swipe" -> bridge.injectNative(s.binding, "swipe ${x("x")} ${y("y")} ${x("toX")} ${y("toY")} 300")
            "back" -> bridge.injectKey(s.binding, android.view.KeyEvent.KEYCODE_BACK)
            "text" -> bridge.injectText(s.binding, requireNotNull(args.getString("text")).also {
                require(it.isNotBlank() && it.length <= 256 && it.none(Char::isISOControl))
            }, false)
            else -> error("Unknown live operation")
        }
        return Bundle().apply { putBoolean("ok", result.ok) }
    }
}
