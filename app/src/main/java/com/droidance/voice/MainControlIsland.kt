// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.voice

import android.app.KeyguardManager
import android.content.*
import android.os.Bundle
import android.os.PowerManager
import android.view.*
import android.widget.*
import com.droidance.R
import com.droidance.core.agent.MessageSource
import com.droidance.core.agent.TurnRequest
import com.droidance.core.device.agent.device.IMainScreenControl
import com.droidance.runtime.RuntimeProcessClient
import kotlinx.coroutines.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** The request lease ends when its shell-hosted controls disappear. */
internal class MainControlIsland(
    private val context: Context,
    private val client: RuntimeProcessClient,
    private val thread: String,
    val id: String,
    var speech: Boolean
) {
    companion object {
        val started = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        @Volatile var current: MainControlIsland? = null
            private set
    }
    private val turn = "turn:$id"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val power = context.getSystemService(PowerManager::class.java)
    private val lock = context.getSystemService(KeyguardManager::class.java)
    private val row = SubtitleIsland(context, live = false)
    private val resumeButton = row.resume
    private val island = ShellControlIsland(context, client, row, ::stop)
    private val attached get() = island.visible
    private var paused = false
    private var pending = false
    var dismissVoice: (() -> Unit)? = null
    private var voiceActive = false
    private var title = ""
    private var actionText = ""
    fun voiceVisible(visible: Boolean) {
        voiceActive = visible
        resumeButton.isEnabled = !visible
        resumeButton.alpha = if (visible) 0.4f else 1f
    }
    val control = object : IMainScreenControl.Stub() {
        override fun active(requestId: String): Boolean = requestId == id && current === this@MainControlIsland &&
            attached && power.isInteractive && !lock.isKeyguardLocked
        override fun clearTarget(requestId: String, x: Int, y: Int): Boolean {
            return active(requestId) && island.avoid(x, y)
        }
    }

    private val off = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, intent: Intent?) { stop() }
    }

    fun show() {
        check(current == null && power.isInteractive && !lock.isKeyguardLocked)
        row.changed = island::resize
        row.caption.setOnClickListener { island.move() }
        row.sound.setOnClickListener {
            speech = !speech
            if (!speech) client.stopSpeech()
            render()
        }
        row.mic.setOnClickListener {
            if (voiceActive) {
                dismissVoice?.invoke()
                return@setOnClickListener
            }
            change(false) {
                runCatching { context.startActivity(Intent(context, LiveVoiceActivity::class.java)
                    .putExtra("id", id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)) }
                    .onFailure { toast(R.string.voice_failed) }
            }
        }
        resumeButton.setOnClickListener { change(paused) }
        row.end.setOnClickListener { stop() }
        current = this
        island.show(scope)
        context.registerReceiver(off, IntentFilter(Intent.ACTION_SCREEN_OFF))
        render()
        scope.launch {
            client.currentTaskTitle.collect { title = it; render() }
        }
        scope.launch {
            client.currentAction.collect { actionText = it; render() }
        }
        scope.launch {
            client.isPaused.collect { if (!pending) { paused = it; render() } }
        }
    }

    suspend fun awaitVisible() {
        withTimeout(2500) { while (!attached) delay(16) }
        check(control.active(id))
    }

    private fun render() {
        row.caption.text = title.ifBlank { context.getString(R.string.voice_main) }
        row.setProgress(actionText)
        row.render(voiceActive, speech, paused, if (paused) R.string.voice_paused else R.string.island_working)
        island.paused = paused
        island.resize()
    }

    private fun toast(message: Int) = Toast.makeText(context, message, Toast.LENGTH_SHORT).show()

    private fun change(resume: Boolean, after: () -> Unit = {}) {
        if (pending || !attached) return
        pending = true
        scope.launch {
            val accepted = withContext(Dispatchers.IO) {
                runCatching { client.command("mainControl", Bundle().apply {
                    putString("turnId", turn); putBoolean("resume", resume)
                }).getBoolean("result") }.getOrDefault(false)
            }
            pending = false
            if (!accepted) toast(R.string.voice_stale)
            else { paused = !resume; render(); after() }
        }
    }

    fun steer(text: String) {
        if (!attached || text.isBlank()) return
        scope.launch {
            val accepted = withContext(Dispatchers.IO) {
                runCatching { client.command("steer", Bundle().apply {
                    putString("conversationId", thread)
                    putString("turnId", turn)
                    putString("request", Json.encodeToString(TurnRequest.create(MessageSource.DIRECT, text)))
                }).getBoolean("result") }.getOrDefault(false)
            }
            if (accepted) change(true) else toast(R.string.voice_stale)
        }
    }

    private fun stop() {
        if (current !== this) return
        speech = false
        client.send("cancelTurn", Bundle().apply { putString("turnId", turn) })
        close()
    }

    fun close() {
        if (current !== this) return
        current = null
        dismissVoice?.invoke()
        dismissVoice = null
        scope.cancel()
        runCatching { context.unregisterReceiver(off) }
        island.close()
    }
}
