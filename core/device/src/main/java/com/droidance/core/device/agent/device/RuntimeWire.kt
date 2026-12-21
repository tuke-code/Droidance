// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.core.device.agent.device

import android.os.Bundle
import android.os.Parcel
import android.os.ParcelFileDescriptor
import java.io.File

/** Small payloads travel through an in-memory kernel pipe; larger ones use owned descriptors. */
object RuntimeWire {
    fun write(directory: File, value: Bundle): ParcelFileDescriptor {
        val parcel = Parcel.obtain()
        val bytes = try {
            parcel.writeBundle(value)
            parcel.marshall()
        } finally {
            parcel.recycle()
        }
        if (bytes.size <= PIPE_FAST_PATH_BYTES) {
            val pipe = ParcelFileDescriptor.createPipe()
            try {
                ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { it.write(bytes) }
                return pipe[0]
            } catch (error: Throwable) {
                runCatching { pipe[0].close() }
                runCatching { pipe[1].close() }
                throw error
            }
        }
        val file = File.createTempFile("runtime-", ".parcel", directory.apply { mkdirs() })
        return try {
            file.outputStream().use { it.write(bytes) }
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        } finally {
            // The receiver owns the open descriptor; no named payload or credential file remains.
            file.delete()
        }
    }

    fun read(descriptor: ParcelFileDescriptor): Bundle {
        val bytes = ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { input ->
            val output = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(32 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                check(output.size() + count <= MAX_PAYLOAD_BYTES) { "Runtime payload exceeds the transfer limit" }
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }
        val parcel = Parcel.obtain()
        return try {
            parcel.unmarshall(bytes, 0, bytes.size)
            parcel.setDataPosition(0)
            requireNotNull(parcel.readBundle(RuntimeWire::class.java.classLoader))
        } finally { parcel.recycle() }
    }

    // Safely below Linux's default 64 KiB pipe buffer so synchronous writes never block.
    private const val PIPE_FAST_PATH_BYTES = 32 * 1024
    private const val MAX_PAYLOAD_BYTES = 64 * 1024 * 1024
}
