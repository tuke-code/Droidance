// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.runtime

import android.os.Bundle

/** Patch encoded bytes on the local IPC hop only. Exact JPEG reconstruction keeps
 * the same coordinates and verification evidence, including color-only changes. */
internal object LiveFrameDelta {
    fun pack(frame: ByteArray, previous: ByteArray?, base: Long): Bundle = Bundle().apply {
        if (previous != null && base > 0) {
            val n = minOf(previous.size, frame.size)
            var start = 0
            while (start < n && frame[start] == previous[start]) start++
            var tail = 0
            while (tail < n - start && frame[frame.lastIndex - tail] == previous[previous.lastIndex - tail]) tail++
            if (start + tail >= 256) {
                putLong("base", base)
                putInt("start", start)
                putInt("tail", tail)
                putByteArray("patch", frame.copyOfRange(start, frame.size - tail))
                return@apply
            }
        }
        putByteArray("jpeg", frame)
    }

    fun unpack(reply: Bundle, previous: ByteArray?, base: Long): ByteArray {
        reply.getByteArray("jpeg")?.let { return it }
        check(previous != null && base > 0 && reply.getLong("base") == base)
        val patch = checkNotNull(reply.getByteArray("patch"))
        val start = reply.getInt("start", -1)
        val tail = reply.getInt("tail", -1)
        check(start in 0..previous.size && tail in 0..previous.size - start)
        if (start == previous.size && patch.isEmpty()) return previous
        val result = ByteArray(start + patch.size + tail)
        previous.copyInto(result, 0, 0, start)
        patch.copyInto(result, start)
        previous.copyInto(result, start + patch.size, previous.size - tail)
        return result
    }
}
