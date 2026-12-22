// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.runtime

import android.os.IBinder
import com.droidance.core.agent.LiveLookahead
import com.droidance.core.agent.TurnRequest
import com.droidance.core.device.agent.device.IMainScreenControl
import com.droidance.core.model.llm.ModelStreamPlan
import kotlinx.coroutines.*

/** Owned by the resident host under its submission lock. A preflight cannot submit
 * a turn, inject input or outlive the visible control that authorized it. */
internal class LivePreparation(
    val id: String,
    val binder: IBinder,
    private val entry: RuntimeOwnerEntryPoint,
    private val scope: CoroutineScope
) {
    private val control = IMainScreenControl.Stub.asInterface(binder)
    var held = false
    private var expiry: Job? = null
    private var work: Job? = null
    private var provisional: String? = null
    private var selection: ModelStreamPlan? = null
    @Volatile private var location: Pair<String, String>? = null

    fun start(expire: () -> Unit) {
        entry.sidecarBridge().authorizeMain(id, control) { entry.handRenderer().pointerBitmapPng() }
        try {
            LiveCapture.start(id, entry, scope)
            expiry = scope.launch(Dispatchers.IO) {
                // Warm static rules and skill catalog off the submission path.
                try {
                    entry.rules().apply {
                        harnessPrompts()
                        readDocument("tool_context.md")
                        readDocument("live_capture.md")
                        readDocument("device_tools.md")
                        readDocument("agent_core.md")
                        readDocument("skills.md")
                        readDocument("utility_prompts.md")
                    }
                    entry.skills().catalogContext(emptySet(), 1500, "", compact = true)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    // Required configuration is validated again by the actual turn.
                }
                withTimeoutOrNull(35_000) {
                    while (runCatching { control.active(id) }.getOrDefault(false)) delay(200)
                }
                expire()
            }
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    fun locate(text: String, plan: ModelStreamPlan) {
        if (provisional != null || text.trim().length < 2 || text.length > 512) return
        provisional = text
        selection = plan
        entry.runtime().warmupConnection(plan)
        scope.launch(Dispatchers.IO) {
            runCatching { entry.runtime().prewarmLiveContext(text) }
        }
        work = scope.launch(Dispatchers.IO) {
            try {
                val jpeg = LiveCapture.peek(id) ?: return@launch
                if (!control.active(id)) return@launch
                val answer = entry.runtime().previewLocation(plan, text, jpeg) ?: return@launch
                ensureActive()
                location = jpeg to answer
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // No retry and no error UI for an optional, read-only prediction.
            }
        }
    }

    fun adopt(request: TurnRequest): LiveLookahead? {
        expiry?.cancel()
        work?.cancel()
        val (frame, result) = location ?: return null
        if (selection != request.modelPlan) return null
        val hint = entry.rules().readMarkdownSection("live_lookahead.md", "hint")
        return LiveLookahead.verified(provisional.orEmpty(), request.rawText, frame, result, hint)
    }

    fun close() {
        expiry?.cancel()
        work?.cancel()
        LiveCapture.stop(id)
        entry.sidecarBridge().releaseMain(id)
    }
}
