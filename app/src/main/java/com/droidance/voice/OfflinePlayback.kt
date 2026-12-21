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

internal const val MELO_VOICE = "MELO"

internal class OfflinePlayback private constructor(
    val sampleRate: Int, private val name: String, private val pack: VoicePack
) {
    private fun directory(context: Context) = context.noBackupFilesDir.resolve(name)
    fun installed(context: Context) = pack.installed(directory(context))
    suspend fun download(context: Context, progress: (Float) -> Unit) = pack.download(directory(context), progress)

    private fun open(root: File): OfflineTts {
        check(pack.installed(root))
        val config = OfflineTtsConfig().apply {
            model.numThreads = 2
            if (this@OfflinePlayback === Melo) {
                model.vits.apply {
                    model = "$root/model.int8.onnx"
                    tokens = "$root/tokens.txt"
                    lexicon = "$root/lexicon.txt"
                }
                ruleFsts = "$root/date.fst,$root/number.fst,$root/phone.fst"
            } else {
                model.kokoro.apply {
                    model = "$root/model.int8.onnx"
                    voices = "$root/voices.bin"
                    tokens = "$root/tokens.txt"
                    lexicon = "$root/lexicon-us-en.txt,$root/lexicon-zh.txt"
                }
                ruleFsts = "$root/date-zh.fst,$root/number-zh.fst,$root/phone-zh.fst"
            }
        }
        return OfflineTts(null, config)
    }

    companion object {
        private const val MELO_NAME = "vits-melo-tts-zh_en"
        private const val MELO_REVISION = "a0d5c6a264c0ef92d70d8661d8cc502d79627cd6"
        val Melo = OfflinePlayback(44100, MELO_NAME, VoicePack(
            "https://huggingface.co/csukuangfj/$MELO_NAME/resolve/$MELO_REVISION/",
            VoicePack.Asset("date.fst", 59154, "eb8aa079ae3cb81d8f4404992f39d61a0cb990947512b5b8d1e54d1f6980e718"),
            VoicePack.Asset("lexicon.txt", 6837671, "7236884b02435ac5d10cf69b4be40a61b45aa676b5300f0e412f185748fee528"),
            VoicePack.Asset("tokens.txt", 655, "d18664a7e12bd7ea1022ddaf951e534e136815016c5a809d6b64156bffb4369d"),
            VoicePack.Asset("phone.fst", 88630, "1ac2b6fa56b1442320c4de7db08353bab8963a2b57f365eebcdd3a2d3562f8d7"),
            VoicePack.Asset("number.fst", 64482, "743f402181fcfebf76cc2f0546b71fa26476e626fbe4e460fb7b4c3a7a8bd5bd"),
            VoicePack.Asset("model.int8.onnx", 53517430, "f085f5079e05f039b800aeb542f5253c26a303211b0c6465d0d9387977855a63")
        ))

        private const val NAME = "kokoro-int8-multi-lang-v1_1"
        private const val REVISION = "1355334be009ccce397060ee639a874137a128fa"
        // sherpa-onnx 2.x uses the lexicons directly. No espeak or jieba directories are required.
        val Kokoro = OfflinePlayback(24000, NAME, VoicePack(
            "https://huggingface.co/csukuangfj/$NAME/resolve/$REVISION/",
            VoicePack.Asset("tokens.txt", 1111, "931ab2df2400cd65d580a22402024c2347ced8ae9ea300e545144b1aacc48e14"),
            VoicePack.Asset("date-zh.fst", 59154, "eb8aa079ae3cb81d8f4404992f39d61a0cb990947512b5b8d1e54d1f6980e718"),
            VoicePack.Asset("number-zh.fst", 64482, "743f402181fcfebf76cc2f0546b71fa26476e626fbe4e460fb7b4c3a7a8bd5bd"),
            VoicePack.Asset("phone-zh.fst", 88630, "1ac2b6fa56b1442320c4de7db08353bab8963a2b57f365eebcdd3a2d3562f8d7"),
            VoicePack.Asset("lexicon-zh.txt", 2120131, "fea060803db3e59193987f1a3436f56917bda09f3b3595b6588e46ae60cebf93"),
            VoicePack.Asset("lexicon-us-en.txt", 5956885, "7daaab53a181be9885b853a8582bf1838186317e5dadacbcef9c426d6fa0da14"),
            VoicePack.Asset("voices.bin", 53790720, "e64a5a581d8c2a350d848f51c3121657cd83aa07ed6109172177345874a7244c"),
            VoicePack.Asset("model.int8.onnx", 114203914, "05d793700b0b507f760c183c0e39bdd6a97b43d32fdc7bf7b54a5179f1b11222")
        ))

        // Only keep one engine resident, including while switching voices.
        private val lock = Mutex()
        private val cleanup = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private var expiry: Job? = null
        private var engine: OfflineTts? = null
        private var owner: OfflinePlayback? = null

        private fun release() {
            engine?.release()
            engine = null
            owner = null
        }
    }

    /** One bounded phrase at a time. The native engine can be reused while PCM drains. */
    suspend fun synthesize(context: Context, text: String, speaker: Int, emit: suspend (FloatArray) -> Unit) {
        val audio = withContext(Dispatchers.IO) {
            lock.withLock {
                expiry?.cancel()
                if (owner !== this@OfflinePlayback) release()
                val tts = engine ?: open(directory(context)).also {
                    engine = it
                    owner = this@OfflinePlayback
                }
                try {
                    ensureActive()
                    require(speaker in 0 until tts.numSpeakers())
                    tts.generate(text, speaker, 1f)
                } finally {
                    expiry = cleanup.launch {
                        delay(60_000)
                        lock.withLock {
                            ensureActive()
                            release()
                        }
                    }
                }
            }
        }
        currentCoroutineContext().ensureActive()
        check(audio.sampleRate == sampleRate)
        if (audio.samples.isNotEmpty()) emit(audio.samples)
    }
}
