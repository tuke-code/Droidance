// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.core.agent

/** Opt-in per invocation. Never persist previews or mark them as accepted assistant output. */
class LiveVoiceStream(
    private val deliver: suspend (AssistantStreamChunk) -> Unit
) : suspend (AssistantStreamChunk) -> Unit {
    override suspend fun invoke(chunk: AssistantStreamChunk) = deliver(chunk)
}

/** Only publish a stable prefix at speech boundaries. The committed response owns the tail. */
internal class LivePhrases(private val roundId: String, private val stream: LiveVoiceStream) {
    private val publicText = PublicAssistantTextStream()
    private var published = 0
    private val pending = StringBuilder()

    suspend fun append(delta: String) {
        pending.append(delta)
        if (delta.none { it in "。！？!?；;，,、.\n " } && pending.length < 64) return
        publicText.append(pending.toString())
        pending.clear()
        val text = publicText.publishedText
        var start = published
        for (i in published until text.length) {
            val ch = text[i]
            val length = i + 1 - start
            if (ch in "。！？!?；;\n" || (ch == '.' && text.getOrNull(i + 1)?.isWhitespace() == true) ||
                (length >= 12 && ch in "，,、") || (length >= 40 && ch.isWhitespace()) ||
                (length >= 64 && !ch.isHighSurrogate())) {
                if (text.substring(start, i + 1).any { it.isLetterOrDigit() }) {
                    stream(AssistantStreamChunk(text.substring(0, i + 1), roundId, liveReport = true))
                    start = i + 1
                }
            }
        }
        published = start
    }
}
