// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.core.agent

import com.droidance.core.agent.event.ToolBinding
import com.droidance.core.agent.harness.ModelToolCallArgumentsNormalizer
import com.droidance.core.agent.harness.RegisteredHarnessTool
import com.droidance.core.model.llm.models.ToolCall

/** Pure, round-local work only. No deadlines, tool effects or titles are applied here. */
internal data class PreparedToolResponse(
    val deadline: TaskDeadlineProtocol.Bound?,
    val taskTitle: String?,
    val conversationTitle: String?,
    val normalized: List<ModelToolCallArgumentsNormalizer.Result>
)

internal fun prepareToolResponse(
    calls: List<ToolCall>,
    tools: List<RegisteredHarnessTool>,
    singleCallKeys: Set<String>? = null
): PreparedToolResponse {
    // The already parsed top-level keys let routine calls skip absent metadata protocols.
    fun mayHave(key: String) = singleCallKeys == null || key in singleCallKeys
    val deadline = if (mayHave(TaskDeadlineProtocol.ARGUMENT)) TaskDeadlineProtocol.extract(calls) else null
    val timed = deadline?.calls ?: calls
    val task = if (mayHave(TaskTitleProtocol.ARGUMENT)) TaskTitleProtocol.extract(timed) else null
    val named = task?.toolCalls ?: timed
    val conversation = if (mayHave(ConversationTitleProtocol.ARGUMENT))
        ConversationTitleProtocol.extractToolCalls(named) else null
    val normalized = (conversation?.toolCalls ?: named).map { call ->
        val contract = tools.firstOrNull { it.contract.name == call.name }?.contract
        ModelToolCallArgumentsNormalizer.normalize(
            toolCall = call,
            allowStructuralRepair = contract?.binding == ToolBinding.TURN_LOCAL,
            parameters = contract?.parameters
        )
    }
    return PreparedToolResponse(deadline?.bound, task?.title, conversation?.title, normalized)
}
