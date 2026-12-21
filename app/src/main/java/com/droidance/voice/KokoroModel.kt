// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice

import android.content.Context
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal object KokoroModel {
    private const val NAME = "kokoro-int8-multi-lang-v1_1"
    private const val REVISION = "1355334be009ccce397060ee639a874137a128fa"
    // sherpa-onnx 2.x uses the lexicons directly. No espeak or jieba directories are required.
    private val pack = VoicePack(
        "https://huggingface.co/csukuangfj/$NAME/resolve/$REVISION/",
        VoicePack.Asset("tokens.txt", 1111, "931ab2df2400cd65d580a22402024c2347ced8ae9ea300e545144b1aacc48e14"),
        VoicePack.Asset("date-zh.fst", 59154, "eb8aa079ae3cb81d8f4404992f39d61a0cb990947512b5b8d1e54d1f6980e718"),
        VoicePack.Asset("number-zh.fst", 64482, "743f402181fcfebf76cc2f0546b71fa26476e626fbe4e460fb7b4c3a7a8bd5bd"),
        VoicePack.Asset("phone-zh.fst", 88630, "1ac2b6fa56b1442320c4de7db08353bab8963a2b57f365eebcdd3a2d3562f8d7"),
        VoicePack.Asset("lexicon-zh.txt", 2120131, "fea060803db3e59193987f1a3436f56917bda09f3b3595b6588e46ae60cebf93"),
        VoicePack.Asset("lexicon-us-en.txt", 5956885, "7daaab53a181be9885b853a8582bf1838186317e5dadacbcef9c426d6fa0da14"),
        VoicePack.Asset("voices.bin", 53790720, "e64a5a581d8c2a350d848f51c3121657cd83aa07ed6109172177345874a7244c"),
        VoicePack.Asset("model.int8.onnx", 114203914, "05d793700b0b507f760c183c0e39bdd6a97b43d32fdc7bf7b54a5179f1b11222")
    )
    private fun directory(context: Context) = context.noBackupFilesDir.resolve(NAME)

    fun installed(context: Context) = pack.installed(directory(context))

    suspend fun download(context: Context, progress: (Float) -> Unit = {}) =
        pack.download(directory(context), progress)

    private val lock = Mutex()
    private val cleanup = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var expiry: Job? = null
    private var engine: OfflineTts? = null

    private fun open(root: File): OfflineTts {
        check(pack.installed(root))
        val config = OfflineTtsConfig().apply {
            model.numThreads = 2
            model.kokoro.apply {
                model = "$root/model.int8.onnx"
                voices = "$root/voices.bin"
                tokens = "$root/tokens.txt"
                lexicon = "$root/lexicon-us-en.txt,$root/lexicon-zh.txt"
            }
            ruleFsts = "$root/date-zh.fst,$root/number-zh.fst,$root/phone-zh.fst"
        }
        return OfflineTts(null, config)
    }

    /** One bounded phrase at a time. The native engine can be reused while PCM drains. */
    suspend fun synthesize(context: Context, text: String, speaker: Int, emit: suspend (FloatArray) -> Unit) {
        val audio = withContext(Dispatchers.IO) {
            lock.withLock {
                expiry?.cancel()
                val tts = engine ?: open(directory(context)).also { engine = it }
                try {
                    ensureActive()
                    require(speaker in 0 until tts.numSpeakers())
                    tts.generate(text, speaker, 1f)
                } finally {
                    expiry = cleanup.launch {
                        delay(60_000)
                        lock.withLock {
                            ensureActive()
                            engine?.release()
                            engine = null
                        }
                    }
                }
            }
        }
        currentCoroutineContext().ensureActive()
        check(audio.sampleRate == 24000)
        if (audio.samples.isNotEmpty()) emit(audio.samples)
    }
}
