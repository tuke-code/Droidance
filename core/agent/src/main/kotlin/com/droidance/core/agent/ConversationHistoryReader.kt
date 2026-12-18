// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.core.agent

import com.droidance.core.agent.*

import com.droidance.core.agent.event.AgentEventStore
import com.droidance.core.agent.event.ConversationEntryKind
import com.droidance.core.agent.event.ConversationEntryReadModel
import com.droidance.core.agent.event.reportedToolResults
import com.droidance.core.model.llm.models.ChatMessage
import com.droidance.core.model.llm.models.Role
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import javax.inject.Inject

/** Model history is projected from durable facts, independently of chat UI formatting. */
class ConversationHistoryReader @Inject constructor(private val events: AgentEventStore) {
    data class PriorContext(val messages: List<ChatMessage>, val unfinishedSource: JsonObject? = null)

    suspend fun read(threadId: String): List<ChatMessage> = read(threadId, excludingTurnId = null).messages

    suspend fun read(threadId: String, excludingTurnId: String?): PriorContext {
        val thread = events.threadReadModel(threadId) ?: return PriorContext(emptyList())
        if (thread.metadata.tombstoned || thread.metadata.threadId != threadId) return PriorContext(emptyList())
        // Turns are projected in durable start order. Never search past a completed task or
        // reuse the latest task from another conversation. Read its journal only on demand.
        val previous = excludingTurnId?.let { current ->
            val index = thread.turns.indexOfFirst { it.turnId == current }
            thread.turns.getOrNull(index - 1)
        }
        val source = previous?.takeIf {
            it.threadId == threadId && it.terminalStatus in setOf("cancelled", "interrupted", "need_more_info", "error")
        }?.let { turn ->
            buildJsonObject {
                put("source_turn_id", turn.turnId)
                put("status", turn.terminalStatus)
            }
        }
        val handovers = thread.turns.filter { it.turnId != excludingTurnId }.flatMap { turn ->
            reportedToolResults(turn.turnId, thread.activityByTurn[turn.turnId], thread.toolDetails).map { result ->
                ConversationEntryReadModel(result.eventId, result.eventId, threadId, turn.turnId,
                    result.sequence, 0L, ConversationEntryKind.ASSISTANT_STAGE_RESULT,
                    result.text, result.roundIds.singleOrNull())
            }
        }
        val messages = project((thread.conversation.entries.filter { it.turnId != excludingTurnId } + handovers)
            .sortedBy { it.sequence })
        return PriorContext(messages, source)
    }

    internal fun project(entries: List<ConversationEntryReadModel>): List<ChatMessage> {
        val dialogue = entries.filterNot { entry ->
            entry.kind == ConversationEntryKind.SYSTEM_NOTICE || entry.kind == ConversationEntryKind.TURN_SYSTEM_NOTICE ||
                entry.isModelRequestFailureNotice()
        }
        val assistants = dialogue.filterNot(::isUser).groupBy { it.turnId }
        val lastAssistantIds = assistants.values.mapTo(mutableSetOf()) { it.last().itemId }
        return dialogue.mapNotNull { entry ->
            if (isUser(entry)) ChatMessage(role = Role.USER, content = entry.text)
            else if (entry.itemId in lastAssistantIds) {
                val text = assistants.getValue(entry.turnId).asSequence()
                    .map { PublicAssistantText.sanitize(it.text).trim() }
                    .filter(String::isNotBlank).distinct().joinToString("\n\n")
                text.takeIf(String::isNotBlank)?.let { ChatMessage(role = Role.ASSISTANT, content = it) }
            } else null
        }.takeLast(20)
    }

    private fun isUser(entry: ConversationEntryReadModel): Boolean =
        entry.kind == ConversationEntryKind.USER_MESSAGE || entry.kind == ConversationEntryKind.USER_STEER
}
