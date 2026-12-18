// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.core.knowledge.memory

import com.droidance.core.knowledge.skill.SkillCandidateFeedback

/** Generic lexical recall over Agent-authored methods. Ranking is a retrieval order, never an applicability decision. */
object ExperienceRecall {
    private const val MAX_QUERY_TOKENS = 64
    private const val MAX_TOKEN_WEIGHT = 8

    data class Candidate(
        val id: String, val tokens: Set<String>, val succeeded: Int, val failed: Int, val updatedAt: Long,
        val originalOutcome: String = "unknown"
    )

    /** Only the assessed revision's original references can supply an initial ranking signal. */
    fun originalOutcome(record: ExperienceRecord): String =
        record.update.outcome.takeIf { record.sourceEvents.isNotEmpty() && record.update.evidence_refs.isNotEmpty() }
            ?: "unknown"

    /** A compact route index. Keep the method body and historical device values behind explicit expansion. */
    fun hint(record: ExperienceRecord, feedback: SkillCandidateFeedback, maxChars: Int): String {
        val outcome = originalOutcome(record)
        val update = record.update
        val header = buildString {
            append("Historical method ($outcome)")
            if (feedback.recentCount > 0) {
                append(" recent +${feedback.succeeded}/-${feedback.failed} latest=${feedback.latestOutcome}")
            }
        }
        val room = (maxChars - header.length - 8).coerceAtLeast(0)
        fun String.preview(limit: Int) = replace(Regex("\\s+"), " ").trim().let {
            if (it.length <= limit) it else it.take((limit - 1).coerceAtLeast(0)) + "…"
        }
        val pkg = update.package_name.preview(room / 4)
        val title = update.title.preview((room - pkg.length) / 2)
        val boundary = update.decision_boundaries.preview((room - pkg.length - title.length).coerceAtLeast(0))
        return "$header $pkg · $title · $boundary".take(maxChars)
    }

    data class Weights(val success: Int, val failure: Int)

    /** The installed App label lets a user's own wording reach an English method of that package. */
    fun indexTokens(update: ExperienceUpdate, appLabel: String?): List<String> = tokenizeMemoryQuery(listOfNotNull(
        update.title, update.package_name, appLabel, update.recall_phrases.joinToString(" "),
        update.preconditions, update.method
    ).joinToString(" "))

    /** Execution-context terms go first so a long user message cannot truncate them away. */
    fun queryTokens(text: String, context: List<String>): List<String> =
        (tokenizeMemoryQuery(context.joinToString(" ")) + tokenizeMemoryQuery(text.take(2000)))
            .distinct().take(MAX_QUERY_TOKENS)

    fun rank(candidates: List<Candidate>, queryTokens: List<String>, weights: Weights): List<Candidate> {
        val query = queryTokens.toSet()
        return candidates.sortedWith(compareByDescending<Candidate> { candidate ->
            candidate.tokens.filter { it in query }.sumOf { it.length.coerceAtMost(MAX_TOKEN_WEIGHT) } +
                weights.success * candidate.succeeded - weights.failure * candidate.failed +
                // Do not count an assessment twice once the revision itself has live feedback.
                if (candidate.succeeded + candidate.failed == 0) when (candidate.originalOutcome) {
                    "succeeded" -> weights.success
                    "failed" -> -weights.failure
                    else -> 0
                } else 0
        }.thenByDescending { it.updatedAt }.thenBy { it.id })
    }
}
