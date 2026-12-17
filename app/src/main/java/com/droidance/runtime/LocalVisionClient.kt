// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.runtime

import android.graphics.BitmapFactory
import android.graphics.Rect
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

/** The shell process has no ML Kit provider. Use the already connected app, with
 * a per-frame reply binder so a late OCR result can never bind to another frame. */
internal object LocalVisionClient {
    private const val SHELL_UID = 2000
    private const val RECOGNIZE = IBinder.FIRST_CALL_TRANSACTION
    private const val LIMIT = 384 * 1024
    private val recognizer by lazy { TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build()) }
    @Volatile var peer: IBinder? = null

    private val localEndpoint by lazy { Endpoint() }

    class Endpoint : Binder() {
        private val busy = AtomicBoolean()
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != RECOGNIZE) return super.onTransact(code, data, reply, flags)
            if (getCallingUid() != SHELL_UID && getCallingUid() != Process.myUid()) return false
            val receiver = data.readStrongBinder() ?: return false
            val bytes = data.createByteArray() ?: return false
            if (bytes.size > LIMIT || !busy.compareAndSet(false, true)) {
                receiver.sendBoxes(emptyList())
                return true
            }
            val identity = clearCallingIdentity()
            try {
                val bitmap = checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
                recognizer.process(InputImage.fromBitmap(bitmap, 0)).addOnCompleteListener { task ->
                    bitmap.recycle()
                    busy.set(false)
                    val boxes = if (task.isSuccessful) task.result.textBlocks.flatMap { block ->
                        block.lines.flatMap { line ->
                            line.elements.mapNotNull { element ->
                                element.boundingBox?.let { element.text.take(32) to it }
                            }
                        }
                    } else emptyList()
                    receiver.sendBoxes(boxes.take(120))
                }
            } catch (_: Exception) {
                busy.set(false)
                receiver.sendBoxes(emptyList())
            } finally { restoreCallingIdentity(identity) }
            return true
        }
    }

    private fun IBinder.sendBoxes(boxes: List<Pair<String, Rect>>) {
        val parcel = Parcel.obtain()
        try {
            parcel.writeInt(boxes.size)
            boxes.forEach { (text, box) -> parcel.writeString(text); box.writeToParcel(parcel, 0) }
            transact(RECOGNIZE, parcel, null, IBinder.FLAG_ONEWAY)
        } catch (_: android.os.RemoteException) {
            // The owner may have disconnected while recognition was running.
        } finally { parcel.recycle() }
    }

    suspend fun read(image: ByteArray, timeoutMs: Long): List<Pair<String, Rect>> {
        val endpoint = peer ?: if (Process.myUid() == SHELL_UID) return emptyList() else localEndpoint
        if (image.size > LIMIT) return emptyList()
        val result = CompletableDeferred<List<Pair<String, Rect>>>()
        val receiver = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (code != RECOGNIZE) return super.onTransact(code, data, reply, flags)
                val count = data.readInt()
                if (count !in 0..120) return false
                return result.complete(List(count) { data.readString().orEmpty() to Rect.CREATOR.createFromParcel(data) })
            }
        }
        val parcel = Parcel.obtain()
        try {
            parcel.writeStrongBinder(receiver)
            parcel.writeByteArray(image)
            if (!endpoint.transact(RECOGNIZE, parcel, null, IBinder.FLAG_ONEWAY)) return emptyList()
        } catch (_: android.os.RemoteException) {
            return emptyList()
        } finally { parcel.recycle() }
        return withTimeoutOrNull(timeoutMs) { result.await() }.orEmpty()
    }
}
