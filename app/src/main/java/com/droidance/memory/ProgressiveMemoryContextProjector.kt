// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.memory

import com.droidance.core.agent.memory.*
import com.droidance.core.knowledge.memory.*
import com.droidance.core.persistence.memory.*

import com.droidance.memory.*

import com.droidance.core.agent.event.AGENT_READ_EVENT_CONTRACT_VERSION
import com.droidance.core.agent.event.MemoryContextItemPayload
import com.droidance.core.agent.event.MemoryContextLoadedEventPayload
import com.droidance.core.agent.event.MemoryContextScope
import com.droidance.core.agent.config.MemoryContextPolicy
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ProgressiveMemoryContextProjector @Inject constructor(
    private val durableMemoryStore: DurableMemoryStore,
    private val sessionIndex: SessionIndex,
    private val experiences: ExperienceRepository
) {
    suspend fun project(query: String, policy: MemoryContextPolicy, foregroundPackage: String?): MemoryContextLoadedEventPayload {
        val durableEntries = durableMemoryStore.contextSnapshot().entries
        val episodes = sessionIndex.episodeHints(query)
        val methods = experiences.contextHints(query, foregroundPackage, policy.experienceContextItems).map { row ->
            MemoryContextItemPayload(row.ref, MemoryContextScope.EXPERIENCE, row.summary)
        }
        val (history, durable) = ProgressiveMemorySelector.select(
            entries = durableEntries + episodes,
            query = query,
            coreProfileCategories = policy.coreProfileCategories.toSet(),
            coreProfileMaxItems = policy.coreProfileMaxItems,
            relatedMemoryMaxItems = policy.relatedMemoryMaxItems,
            summaryMaxChars = policy.summaryMaxChars
        ).partition { it.scope == MemoryContextScope.EPISODE }
        return MemoryContextLoadedEventPayload(
            contractVersion = AGENT_READ_EVENT_CONTRACT_VERSION,
            queryHash = sha256(listOfNotNull(query, foregroundPackage).joinToString("\n")),
            // Preserve active preferences and method boundaries if the rendered index fills up.
            items = durable + methods + history
        )
    }

    private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { byte -> "%02x".format(byte) }
}
