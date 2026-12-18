// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.memory

import com.droidance.core.agent.memory.*
import com.droidance.core.knowledge.memory.*
import com.droidance.core.persistence.memory.*

import com.droidance.memory.*

import com.droidance.core.agent.event.AgentEventKind
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * EventStore-derived cross-session projection.
 *
 * Extraction happens in [TurnMemoryCandidateProjector]. This class is the deterministic
 * consolidation stage: one Room transaction deduplicates candidate hashes, counts references,
 * and preserves the source Turn sequence. It never parses prose into steps and never calls a model.
 */
@Singleton
class SessionIndex @Inject constructor(
    database: MemoryCandidateDatabase,
    private val durableMemoryStore: DurableMemoryStore,
    private val eventStore: com.droidance.core.agent.event.AgentEventStore,
    private val experiences: ExperienceRepository
) {
    private val dao = database.memoryCandidateDao()
    private val json = Json { encodeDefaults = true }

    suspend fun indexCandidate(candidate: MemoryCandidate): ConsolidatedMemoryCandidate {
        val encoded = json.encodeToString(candidate)
        val entity = dao.consolidate(
            candidate = MemoryCandidateEntity(
                candidateHash = candidate.candidateHash,
                version = candidate.version,
                candidateJson = encoded,
                searchText = buildSearchText(candidate),
                status = candidate.status,
                occurrences = 1,
                firstSeenAt = candidate.extractedAt,
                lastSeenAt = candidate.extractedAt,
                sourceThroughSequence = candidate.sourceThroughSequence,
                hasVerifiedStateChange = candidate.hasVerifiedStateChange
            ),
            source = MemoryCandidateSourceEntity(
                turnId = candidate.turnId,
                candidateHash = candidate.candidateHash,
                sourceThroughSequence = candidate.sourceThroughSequence
            )
        )
        return entity.toConsolidated()
    }

    /** Automatic recall ranks distinct goals. Explicit formatSearch retains every source episode. */
    suspend fun episodeHints(query: String): List<ProgressiveMemoryEntry> {
        val tokens = tokenizeMemoryQuery(query)
        if (tokens.isEmpty()) return emptyList()
        // Filter on the existing text index before decoding. The selector applies relevance to
        // the goal alone, so an old model report can neither replace nor crowd out a matching goal.
        return dao.allCandidates().asSequence()
            .filter { it.version == MEMORY_CANDIDATE_VERSION }
            .filter { MemoryQueryRelevance.isRelevant(MemoryQueryRelevance.score(it.searchText, tokens), tokens) }
            .map { entity ->
                val episode = entity.toConsolidated()
                ProgressiveMemoryEntry(
                    ref = "episode:${entity.candidateHash}",
                    scope = ProgressiveMemoryScope.EPISODE,
                    category = "task",
                    content = episode.candidate.userInput,
                    updatedAt = entity.lastSeenAt.toString(),
                    sourceThroughSequence = entity.sourceThroughSequence,
                    completedWithSources = episode.promotionEligible
                )
            }.toList()
    }

    private data class HistoryEntry(val ref: String, val text: String)
    private var history = emptyMap<String, HistoryEntry>()

    // A completed turn is immutable. Recheck visibility and order, but replay only
    // uncached completions. An in-progress tool event cannot invalidate earlier turns.
    private suspend fun originalTexts(): Map<String, String> {
        val threads = eventStore.activeThreadReadModels()
        val completed = eventStore.eventsByKind(AgentEventKind.TURN_COMPLETED).groupBy { it.threadId }
        val next = mutableMapOf<String, HistoryEntry>()
        val originals = mutableMapOf<String, StringBuilder>()
        var sources: Map<String, MemoryCandidateSourceEntity>? = null
        for (thread in threads) {
            for (turn in completed[thread.metadata.threadId].orEmpty().sortedBy { it.sequence }) {
                val entry = history[turn.eventId] ?: run {
                    val turnId = checkNotNull(turn.turnId)
                    val events = eventStore.eventsForTurn(turnId)
                    if (events.none { it.eventId == turn.eventId }) return@run null
                    // On cold start, finalized turns usually already have a durable
                    // candidate. Avoid serializing every call and re-writing its source.
                    if (sources == null) sources = dao.candidateSources().associateBy { it.turnId }
                    val hash = sources?.get(turnId)?.takeIf {
                        it.sourceThroughSequence == events.last().sequence
                    }?.candidateHash ?: TurnMemoryCandidateProjector.project(events, turnId)?.let {
                        indexCandidate(it)
                        it.candidateHash
                    } ?: return@run null
                    val original = events.mapNotNull { event ->
                        when (event.eventKind) {
                            AgentEventKind.USER_MESSAGE, AgentEventKind.USER_STEER ->
                                json.decodeFromString<com.droidance.core.agent.event.UserTextEventPayload>(event.payloadJson).text
                            AgentEventKind.TOOL_FINISHED ->
                                json.decodeFromString<com.droidance.core.agent.event.ToolFinishedEventPayload>(event.payloadJson).result.outputText
                            else -> null
                        }
                    }.joinToString("\n")
                    HistoryEntry("episode:$hash", MemorySecretRedactor.redact(original))
                } ?: continue
                next[turn.eventId] = entry
                originals.getOrPut(entry.ref) { StringBuilder() }.append('\n').append(entry.text)
            }
        }
        history = next
        return originals.mapValues { it.value.toString() }
    }

    private val searchMutex = kotlinx.coroutines.sync.Mutex()

    /** Synchronize by content revision before querying; an index failure never means no memories. */
    suspend fun formatSearch(query: String, limit: Int = 5, scope: String = "all", cursor: String? = null): String {
        if (scope == "experience") return experiences.formatSearch(query, limit, cursor)
        searchMutex.lock()
        try {
            require(scope in setOf("all", "profile", "long_term", "episode")) { "Invalid memory scope" }
            val originalTexts = originalTexts()
            val episodes = dao.allCandidates().filter { it.version == MEMORY_CANDIDATE_VERSION }
            val memorySnapshot = durableMemoryStore.contextSnapshot().requireAvailable()
            val durable = memorySnapshot.entries
            val texts = durable.associate { it.ref to "${it.ref} ${it.category} ${it.content}" } +
                episodes.associate { "episode:${it.candidateHash}" to (it.searchText + "\n" + originalTexts["episode:${it.candidateHash}"].orEmpty()) }
            val existing = dao.searchIndex().associateBy { it.ref }
            val indexed = texts.map { (ref, text) ->
                val digest = memoryHash(text)
                existing[ref]?.takeIf { it.revision == digest && it.scope == ref.substringBefore(':') }
                    ?: MemorySearchEntity(ref, ref.substringBefore(':'), tokenizeMemoryQuery(text).joinToString(" "), digest)
            }
            dao.synchronizeSearch(indexed)
            val revision = memoryHash(indexed.sortedBy { it.ref }.joinToString("\n") { "${it.ref}:${it.revision}" })
            val queryHash = memoryHash("$scope\u0000$query")
            val offset = if (cursor == null) 0 else {
                val parts = cursor.split(':')
                require(parts.size == 3 && parts[0] == revision && parts[1] == queryHash) { "MEMORY_CURSOR_STALE_OR_MISMATCHED" }
                parts[2].toInt().also { require(it >= 0) }
            }
            val tokens = tokenizeMemoryQuery(query)
            val matched = if (tokens.isEmpty()) indexed else dao.match(tokens.joinToString(" OR ") {
                "\"${it.replace("\"", "\"\"")}\""
            })
            val exactRefs = durable.filter {
                it.ref == query.trim() || it.ref.substringAfter(':') == query.trim()
            }.mapTo(mutableSetOf()) { it.ref }
            val hits = (indexed.filter { it.ref in exactRefs } + matched).distinctBy { it.ref }
                .filter { scope == "all" || it.scope == scope }
                .map { it to if (tokens.isEmpty()) 0 else MemoryQueryRelevance.score(texts[it.ref].orEmpty().lowercase(), tokens) }
                .sortedWith(compareByDescending<Pair<MemorySearchEntity, Int>> { it.first.ref in exactRefs }
                    .thenByDescending { it.second }.thenBy { it.first.ref })
                .map { it.first }
            val page = hits.drop(offset).take(limit.coerceIn(1, 10))
            val methodPage = if (scope == "all") experiences.formatSearch(query, limit, null) else null
            val next = offset + page.size
            return kotlinx.serialization.json.buildJsonObject {
                methodPage?.let { put("experience_page", Json.parseToJsonElement(it)) }
                put("index_revision", kotlinx.serialization.json.JsonPrimitive(revision))
                put("coverage", kotlinx.serialization.json.JsonPrimitive("all_indexed_records"))
                put("original_history_records", kotlinx.serialization.json.JsonPrimitive(originalTexts.size))
                put("forgotten_refs", kotlinx.serialization.json.JsonArray(memorySnapshot.retiredRefs.sorted().map { kotlinx.serialization.json.JsonPrimitive(it) }))
                put("indexed_count", kotlinx.serialization.json.JsonPrimitive(indexed.size))
                put("matched_count", kotlinx.serialization.json.JsonPrimitive(hits.size))
                put("has_more", kotlinx.serialization.json.JsonPrimitive(next < hits.size))
                put("next_cursor", if (next < hits.size) kotlinx.serialization.json.JsonPrimitive("$revision:$queryHash:$next") else kotlinx.serialization.json.JsonNull)
                put("items", kotlinx.serialization.json.buildJsonArray {
                    page.forEach { hit -> add(kotlinx.serialization.json.buildJsonObject {
                        put("ref", kotlinx.serialization.json.JsonPrimitive(hit.ref))
                        put("scope", kotlinx.serialization.json.JsonPrimitive(hit.scope))
                        durable.firstOrNull { it.ref == hit.ref }?.let { entry ->
                            put("revision", kotlinx.serialization.json.JsonPrimitive(entry.revision))
                        }
                        put("summary", kotlinx.serialization.json.JsonPrimitive(texts[hit.ref].orEmpty().take(500)))
                    }) }
                })
            }.toString()
        } finally { searchMutex.unlock() }
    }

    private fun memoryHash(text: String): String = java.security.MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    suspend fun formatCandidate(candidateHash: String): String? {
        if (!candidateHash.matches(Regex("^[0-9a-f]{64}$"))) return null
        val entity = dao.candidate(candidateHash) ?: return null
        if (entity.version != MEMORY_CANDIDATE_VERSION) return null
        val result = entity.toSearchResult()
        val originalSources = dao.sourcesForCandidate(candidateHash).mapNotNull { source ->
            eventStore.eventsForTurn(source.turnId).firstOrNull()?.let {
                "thread_id=${it.threadId}; turn_id=${source.turnId}; through_sequence=${source.sourceThroughSequence}"
            }
        }
        return buildString {
            appendLine("## Historical memory detail")
            appendLine("- ref=episode:${result.candidateHash}")
            appendLine("- Goal: ${result.userInput}")
            appendLine("- status=${result.status}; occurrences=${result.occurrences}")
            appendLine("- source_through_sequence=${result.sourceThroughSequence}")
            val candidate = json.decodeFromString<MemoryCandidate>(entity.candidateJson)
            appendLine("- source_thread_id=${candidate.threadId}; source_turn_id=${candidate.turnId}")
            appendLine("- Original source turns (${originalSources.size} available):")
            originalSources.forEach { appendLine("  - $it") }
            appendLine("- Route: ${result.steps.joinToString(" -> ") { it.toolName }.ifBlank { "No tool steps" }}")
            result.steps.take(8).forEach { step ->
                appendLine("  - ${step.toolName}: ${step.argumentsJson.take(240)}")
            }
            appendLine("- Result: ${result.result}")
            appendLine("- Promotion eligible: ${result.promotionEligible}")
        }.trim()
    }

    private fun MemoryCandidateEntity.toConsolidated(): ConsolidatedMemoryCandidate {
        val candidate = json.decodeFromString<MemoryCandidate>(candidateJson)
        return ConsolidatedMemoryCandidate(
            candidate = candidate,
            occurrences = occurrences,
            promotionEligible = status == "done" &&
                candidate.steps.isNotEmpty() &&
                candidate.verificationEvidenceRefs.isNotEmpty()
        )
    }

    private fun MemoryCandidateEntity.toSearchResult(): SessionSearchResult {
        val consolidated = toConsolidated()
        return SessionSearchResult(
            candidateHash = candidateHash,
            userInput = consolidated.candidate.userInput,
            status = status,
            occurrences = occurrences,
            steps = consolidated.candidate.steps.map { step ->
                SessionSearchStep(step.toolName, step.argumentsJson)
            },
            result = consolidated.candidate.resultText,
            promotionEligible = consolidated.promotionEligible,
            sourceThroughSequence = sourceThroughSequence,
            lastSeenAt = lastSeenAt
        )
    }

    private fun buildSearchText(candidate: MemoryCandidate): String = buildString {
        append(candidate.userInput)
        append(' ')
        append(candidate.resultText)
        append(' ')
        append(candidate.steps.joinToString(" ", transform = MemoryCandidateStep::toolName))
    }.lowercase()

}

data class ConsolidatedMemoryCandidate(
    val candidate: MemoryCandidate,
    val occurrences: Int,
    val promotionEligible: Boolean
)

data class SessionSearchResult(
    val candidateHash: String,
    val userInput: String,
    val status: String,
    val occurrences: Int,
    val steps: List<SessionSearchStep>,
    val result: String,
    val promotionEligible: Boolean,
    val sourceThroughSequence: Long,
    val lastSeenAt: Long
)

data class SessionSearchStep(
    val toolName: String,
    val argumentsJson: String
)
