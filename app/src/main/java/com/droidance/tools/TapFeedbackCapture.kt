// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.tools

import com.droidance.core.agent.tools.*
import com.droidance.core.knowledge.tools.*
import com.droidance.core.device.tools.*

import com.droidance.tools.*

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import com.droidance.core.agent.blob.BlobStore
import com.droidance.core.agent.event.*
import com.droidance.core.persistence.agent.event.*
import java.io.ByteArrayOutputStream
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** Invocation-local feedback always draws submitted touches on the immutable pre-action source. */
class TapFeedbackCapture(private val callId: String, private val source: ObservationEnvelope?) :
    AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<TapFeedbackCapture>
    private val taps = mutableListOf<TapCoordinates>()

    val singleTap: Boolean get() = taps.size == 1

    // Compare clean captures at the injected physical point, including crop-local clicks.
    fun localEffect(size: Pair<Int, Int>?, after: com.droidance.core.agent.ScreenChangeSignature?): Boolean? {
        val tap = taps.singleOrNull() ?: return null
        val before = source?.nativeChangeSignature ?: return null
        if (size == null || size != source.physicalFrameSize || after == null ||
            before.width != after.width || before.height != after.height) return null
        val (width, height) = size
        if (width <= 1 || height <= 1 || tap.injectedPhysicalX !in 0 until width ||
            tap.injectedPhysicalY !in 0 until height) return null
        val x = (tap.injectedPhysicalX * 1000.0 / (width - 1)).roundToInt()
        val y = (tap.injectedPhysicalY * 1000.0 / (height - 1)).roundToInt()
        return !before.unchangedAround(after, x, y, radius = 12, delta = 24)
    }

    internal fun requestDetail(assist: TapAssist): Long? {
        val frame = source ?: return null
        val tap = taps.singleOrNull() ?: return null
        return frame.sequence.takeIf {
            assist.request(frame, tap.injectedPhysicalX, tap.injectedPhysicalY)
        }
    }

    fun record(result: DeviceInputResult, request: TapRequest?) {
        val tap = result.actionEvent as? ExecutedActionEvent.Tap ?: return
        val frame = source ?: return
        if (!result.success) return
        taps += TapCoordinates(taps.size + 1, request?.x, request?.y, request?.coordinateRef,
            request?.physical?.x, request?.physical?.y, tap.x, tap.y, frame.observationId,
            frame.executionId, frame.backendSessionId, frame.displayId, frame.rotationDegrees)
    }

    // Access only after the handler has returned. A cancelled observation still attaches the
    // same evidence, even if the rendering child never got a chance to start.
    private val rendered by lazy {
        try {
            source?.nativeImagePng?.let { TapFeedbackRenderer.render(it, taps.toList()) }
        } catch (_: Exception) {
            null
        }
    }

    suspend fun <T> observeWhileRendering(observe: suspend () -> T): T {
        if (taps.isEmpty()) return observe()
        return coroutineScope {
            launch(Dispatchers.Default) { rendered }
            observe()
        }
    }

    fun lastTapNormalized(frameWidth: Int, frameHeight: Int): Pair<Int, Int>? {
        val tap = taps.lastOrNull() ?: return null
        if (frameWidth <= 1 || frameHeight <= 1) return null
        val nx = ((tap.injectedPhysicalX.toDouble() * 1000.0) / (frameWidth - 1)).roundToInt().coerceIn(0, 1000)
        val ny = ((tap.injectedPhysicalY.toDouble() * 1000.0) / (frameHeight - 1)).roundToInt().coerceIn(0, 1000)
        return nx to ny
    }

    fun attach(result: ToolExecutionResult, blobs: BlobStore): ToolExecutionResult {
        if (taps.isEmpty()) return result
        val coordinates = taps.toList()
        var feedback: DetailAttachmentAddedEventPayload? = null
        try {
            source?.nativeImagePng?.let { original ->
                val sourceBlob = blobs.put(original)
                val marked = rendered ?: return@let
                val blob = blobs.put(marked.bytes)
                feedback = DetailAttachmentAddedEventPayload(
                    AGENT_READ_EVENT_CONTRACT_VERSION, "$callId:tap-feedback", DetailAttachmentRole.DIAGNOSTIC,
                    blob.contentRef, blob.contentHash, blob.sizeBytes, "image/jpeg", marked.width, marked.height,
                    "$callId:tap-feedback", source.observationId, sourceBlob.contentRef,
                    ImageSourceRegion(0, 0, marked.width, marked.height, marked.width, marked.height))
            }
        } catch (_: Exception) {
            // Encoding failure must preserve known delivery and its coordinates.
        }
        return result.copy(tapCoordinates = coordinates, actionFeedback = listOfNotNull(feedback),
            // The full typed coordinate mapping and marked image remain in the event store.
            outputText = result.outputText + "\n[tap_coordinates submitted=" +
                coordinates.joinToString(";") { "${it.tapIndex}@${it.receiptPoint()}" } +
                (feedback?.let { " tap_feedback image_ref=${it.contentRef}" } ?: "") + "]",
            metrics = result.metrics + mapOf("tap_feedback_images" to if (feedback == null) 0L else 1L))
    }
}

object TapFeedbackRenderer {
    data class Image(val bytes: ByteArray, val width: Int, val height: Int)

    fun render(original: ByteArray, taps: List<TapCoordinates>): Image {
        val source = BitmapFactory.decodeByteArray(original, 0, original.size) ?: error("TAP_SOURCE_DECODE_FAILED")
        val marked = source.copy(Bitmap.Config.ARGB_8888, true) ?: error("TAP_SOURCE_COPY_FAILED")
        try {
            val canvas = Canvas(marked)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            val radius = (minOf(marked.width, marked.height) * 0.012f).coerceAtLeast(6f)
            taps.forEach { tap ->
                val x = tap.injectedPhysicalX.toFloat(); val y = tap.injectedPhysicalY.toFloat()
                // A hollow ring leaves the control and exact center visible.
                paint.style = Paint.Style.STROKE
                paint.color = Color.WHITE; paint.strokeWidth = 6f
                canvas.drawCircle(x, y, radius, paint)
                paint.color = Color.rgb(220, 30, 45); paint.strokeWidth = 3f
                canvas.drawCircle(x, y, radius, paint)
                paint.style = Paint.Style.FILL; paint.textSize = radius * 1.5f
                val labelX = (x + radius + 3).coerceAtMost(marked.width - radius * 2)
                val labelY = (y - radius - 3).coerceAtLeast(paint.textSize)
                paint.color = Color.WHITE; paint.style = Paint.Style.STROKE; paint.strokeWidth = 4f
                canvas.drawText(tap.tapIndex.toString(), labelX, labelY, paint)
                paint.color = Color.rgb(220, 30, 45); paint.style = Paint.Style.FILL
                canvas.drawText(tap.tapIndex.toString(), labelX, labelY, paint)
            }
            val output = ByteArrayOutputStream(65536)
            val maxEdge = 1080
            val longest = maxOf(marked.width, marked.height)
            val encoded = if (longest > maxEdge) {
                val scale = maxEdge.toFloat() / longest
                Bitmap.createScaledBitmap(
                    marked,
                    (marked.width * scale).roundToInt().coerceAtLeast(1),
                    (marked.height * scale).roundToInt().coerceAtLeast(1),
                    true
                )
            } else marked
            try {
                check(encoded.compress(Bitmap.CompressFormat.JPEG, 80, output))
            } finally {
                if (encoded !== marked) encoded.recycle()
            }
            return Image(output.toByteArray(), marked.width, marked.height)
        } finally { marked.recycle(); source.recycle() }
    }
}
