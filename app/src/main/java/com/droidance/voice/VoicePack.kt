// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice

import java.io.File
import java.io.IOException
import java.net.URL
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Only publish a file after its length and digest match. Completed files survive a retry. */
internal class VoicePack(
    private val baseUrl: String,
    private vararg val files: Asset,
    private val mirror: String? = null
) {
    companion object {
        fun huggingFace(path: String, vararg files: Asset) =
            VoicePack("https://huggingface.co/$path", *files, mirror = "https://hf-mirror.com/$path")
    }

    data class Asset(val name: String, val size: Long, val sha256: String)

    private val lock = Mutex()
    val bytes = files.sumOf { it.size }

    fun installed(root: File) = files.all { root.resolve(it.name).length() == it.size }

    suspend fun download(root: File, progress: (Float) -> Unit) = withContext(Dispatchers.IO) {
        lock.withLock {
            check(root.isDirectory || root.mkdirs())
            var source = baseUrl
            var completed = 0L
            var lastUpdate = -1L
            for (file in files) {
                ensureActive()
                val target = root.resolve(file.name)
                if (target.length() != file.size) {
                    fun update(received: Long) {
                        val current = completed + received
                        if (current - lastUpdate >= 256 * 1024 && current < bytes) {
                            progress(current.toFloat() / bytes)
                            lastUpdate = current
                        }
                    }
                    try {
                        fetch(source, target, file, ::update)
                    } catch (failure: IOException) {
                        ensureActive()
                        // Retry the same pinned revision on network failure. Never relax verification.
                        if (mirror == null || source == mirror) throw failure
                        source = mirror
                        fetch(source, target, file, ::update)
                    }
                }
                completed += file.size
            }
            progress(1f)
        }
    }

    private suspend fun fetch(source: String, file: File, asset: Asset, update: (Long) -> Unit) {
        val temp = File(file.parentFile, asset.name + ".part")
        val digest = MessageDigest.getInstance("SHA-256")
        val connection = URL(source + asset.name).openConnection().apply {
            connectTimeout = 20_000
            readTimeout = 30_000
        }
        try {
            connection.getInputStream().use { input ->
                temp.outputStream().use { out ->
                    val buffer = ByteArray(65536)
                    var received = 0L
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        received += count
                        check(received <= asset.size)
                        digest.update(buffer, 0, count)
                        out.write(buffer, 0, count)
                        update(received)
                    }
                    check(received == asset.size)
                }
            }
            check(digest.digest().joinToString("") { "%02x".format(it) } == asset.sha256)
            currentCoroutineContext().ensureActive()
            check(temp.renameTo(file))
        } finally {
            temp.delete()
        }
    }
}
