// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.runtime

import android.app.Application
import android.content.Context
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import com.droidance.agent.AgentRuntime
import com.droidance.agent.AppForegroundState
import com.droidance.agent.device.VirtualSpaceManager
import com.droidance.core.agent.*
import com.droidance.core.device.agent.device.*
import com.droidance.ui.overlay.RuntimeSurfaceController
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.concurrent.ConcurrentHashMap

@EntryPoint
@InstallIn(SingletonComponent::class)
internal interface RuntimeOwnerEntryPoint {
    fun automations(): com.droidance.automation.AutomationManager
    fun automationStore(): com.droidance.automation.AutomationStore
    fun database(): com.droidance.core.persistence.agent.event.AgentEventDatabase
    fun readiness(): com.droidance.agent.device.VirtualSpaceReadiness
    fun usage(): com.droidance.config.TokenUsageRepository
    fun takeovers(): com.droidance.automation.AppTakeoverStore
    fun tasks(): com.droidance.agent.ConversationTaskController
    fun runtime(): AgentRuntime
    fun events(): com.droidance.core.agent.event.AgentEventStore
    fun files(): com.droidance.memory.MarkdownFileManager
    fun deviceProfile(): com.droidance.core.knowledge.agent.device.DeviceProfileStore
    fun providers(): com.droidance.settings.ProviderConfigManager
    fun rules(): com.droidance.config.RuleConfigManager
    fun historyDeletion(): com.droidance.agent.ConversationHistoryDeletion
    fun diagnostics(): com.droidance.core.device.debug.DiagnosticsCollector
    fun permissions(): com.droidance.core.device.permission.PermissionBroker
    fun foreground(): AppForegroundState
    fun surfaces(): RuntimeSurfaceController
    fun handRenderer(): com.droidance.ui.overlay.RuntimeSurfaceBitmapRenderer
    fun virtualSpace(): VirtualSpaceManager
    fun sidecarBridge(): VirtualSpaceSidecarBridge
    fun preparation(): com.droidance.daemon.DeviceExecutionGuard
    fun blobs(): com.droidance.core.agent.blob.BlobStore
    fun memoryDatabase(): com.droidance.core.persistence.memory.MemoryCandidateDatabase
    fun skills(): com.droidance.core.knowledge.skill.SkillEngine
}

/** Instantiates the existing single Agent graph in the resident shell process. */
object RuntimeProcessHost {
    private var instance: Owner? = null
    private const val RESTART_AFTER_RESTORE_MS = 500L

    @JvmStatic
    @Synchronized
    fun start(shell: Context, sidecar: IBinder, packageName: String, clientUid: Int, installationId: String,
        storageDirectory: String, storage: ParcelFileDescriptor): IBinder {
        val root = RuntimeStorageRoot.root(storageDirectory)
        instance?.let {
            storage.close()
            // Clearing the application's data removes the store under this owner; restart on a fresh one.
            if (!RuntimeStorageRoot.isInitialized(root)) {
                android.util.Log.w("DroidanceRuntime", "Runtime store was removed; restarting the owner")
                android.os.Process.killProcess(android.os.Process.myPid())
            }
            return it
        }
        check(RuntimeProcessRole.isOwner)
        // Acquire the driver before changing storage or starting the application graph. A failed
        // handoff can then be retried without running any of the initialization twice.
        val driver = RuntimePlatformDriver.connect(IVirtualSpaceSidecar.Stub.asInterface(sidecar))
        val identity = java.util.UUID.fromString(installationId).toString()
        RuntimeBackup.recover(storageDirectory)
        RuntimeStorageRoot.prepare(storageDirectory, clientUid, identity)
        // Persistent data is transferred once; each new owner receives current credentials in memory.
        val initialized = RuntimeStorageRoot.isInitialized(root)
        val provider = RuntimeStorageSnapshot.restore(root, storage, restoreFiles = !initialized)
        if (!initialized) {
            File(root, RuntimeStorageRoot.INITIALIZED).writeText("1")
        }
        RuntimeBackup.applyStaged(storageDirectory)?.let { error ->
            android.util.Log.e("DroidanceRuntime", "Restore failed; keeping the previous store", error)
        }
        RuntimeDataFormat().prepare(root)
        RuntimeStorageRoot.removeLegacyStores(shell.packageManager, clientUid)
        RuntimeProviderBootstrap.install(provider)
        SidecarBinderRegistry.set(2000, sidecar)
        isolatePlatformHelperFailures()
        val initialize = java.util.concurrent.FutureTask {
            val application = RuntimeApplicationContext.create(shell, packageName, root)
            RuntimeStorageSnapshot.removeCredentialCopies(application, root)
            application.onCreate()
            // Acquire the platform-owned session while the submitting client is awake. Drawing
            // and input subsequently use the system session directly, without calling that client.
            loadSystemJniLibraries(driver)
            val session = driver.windowSession
            val proxy = Class.forName("android.view.IWindowSession\$Stub")
                .getMethod("asInterface", IBinder::class.java).invoke(null, session)
            Class.forName("android.view.WindowManagerGlobal").getDeclaredField("sWindowSession")
                .apply { isAccessible = true }.set(null, proxy)
            Owner(application, clientUid, File(storageDirectory))
        }
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) initialize.run()
        else android.os.Handler(android.os.Looper.getMainLooper()).post(initialize)
        return initialize.get(30, java.util.concurrent.TimeUnit.SECONDS).also { instance = it }
    }

    /**
     * Vendor framework helpers may start background threads that call services which reject
     * the shell process (for example content observers keyed to an application PID). Such a
     * helper thread may end, but it must not terminate the Agent owner. Failures carrying any
     * Droidance frame, and failures on the main thread, keep the default crash behavior.
     */
    private fun isolatePlatformHelperFailures() {
        val fallback = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            val owned = generateSequence(error) { it.cause }.any { cause ->
                cause.stackTrace.any { it.className.startsWith("com.droidance.") }
            }
            if (thread === android.os.Looper.getMainLooper().thread || owned) fallback?.uncaughtException(thread, error)
            else android.util.Log.w("DroidanceRuntime", "Platform helper thread ${thread.name} ended", error)
        }
    }

    /**
     * app_process does not receive the zygote's framework JNI preloads. Vendor framework code on
     * the view and input path may call those natives, so mirror the libraries the platform driver's
     * zygote-started process holds before any window is created here.
     */
    // Only called by the shell app_process, outside app hidden-API enforcement.
    @android.annotation.SuppressLint("SoonBlockedPrivateApi")
    private fun loadSystemJniLibraries(driver: INativeInputDriver) {
        val loaded = File("/proc/self/maps").readText()
        // Framework natives bind through the boot class loader and its system linker namespace.
        val load = Runtime::class.java.getDeclaredMethod("load0", Class::class.java, String::class.java)
            .apply { isAccessible = true }
        RuntimeWire.read(driver.command("systemJniLibraries", Bundle())).getStringArrayList("paths").orEmpty()
            .filterNot { loaded.contains(it) }.forEach { path ->
                try { load.invoke(Runtime.getRuntime(), android.view.View::class.java, path) }
                catch (error: Throwable) { android.util.Log.w("DroidanceRuntime", "System JNI library unavailable: $path", (error as? java.lang.reflect.InvocationTargetException)?.cause ?: error) }
            }
    }

    private class Owner(private val application: Application, private val clientUid: Int,
        private val storageDirectory: File) : IAgentRuntimeOwner.Stub() {
        private val entry = EntryPointAccessors.fromApplication(application, RuntimeOwnerEntryPoint::class.java)
        private val runtime = entry.runtime()
        private val events = RuntimeEventServer(entry.events())
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        private val transport = RuntimeTransportPolicy.read(entry.rules())
        private inner class Task(val liveInput: LiveInput?) {
            private val signal = Object()
            @Volatile var finishedAt = 0L
            var baseOffset = 0
            var characters = 0
            private val buffer = java.util.ArrayDeque<AssistantStreamChunk>()
            fun notifyChange() = synchronized(signal) { signal.notifyAll() }
            @Synchronized fun append(chunk: AssistantStreamChunk) {
                buffer.addLast(chunk); characters += chunk.text.length
                while (buffer.size > transport.maxBufferedChunks || characters > transport.maxBufferedChars) {
                    characters -= buffer.removeFirst().text.length; baseOffset++
                }
                notifyChange()
            }
            @Synchronized fun hasUpdate(offset: Int, seenStarted: Boolean, seenDeliveryMs: Long): Boolean {
                val cursor = maxOf(offset, baseOffset)
                val delivery = liveInput?.firstDeliveryMs?.get() ?: 0L
                return cursor < baseOffset + buffer.size ||
                    result != null || error != null ||
                    (started && !seenStarted) ||
                    (delivery > 0L && delivery != seenDeliveryMs)
            }
            fun awaitUpdate(offset: Int, seenStarted: Boolean, seenDeliveryMs: Long, waitMs: Long) {
                if (waitMs <= 0L || hasUpdate(offset, seenStarted, seenDeliveryMs)) return
                val deadline = android.os.SystemClock.elapsedRealtime() + waitMs
                synchronized(signal) {
                    while (!hasUpdate(offset, seenStarted, seenDeliveryMs)) {
                        val remaining = deadline - android.os.SystemClock.elapsedRealtime()
                        if (remaining <= 0L) break
                        try {
                            signal.wait(remaining)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            break
                        }
                    }
                }
            }
            @Synchronized fun progress(offset: Int): Bundle = Bundle().apply {
                val cursor = maxOf(offset, baseOffset)
                val chunks = buffer.drop(cursor - baseOffset).take(transport.resultBatchChunks)
                putInt("nextOffset", cursor + chunks.size)
                putParcelableArrayList("chunks", ArrayList(chunks.map { chunk -> Bundle().apply {
                    putString("text", chunk.text); putString("round", chunk.roundId)
                    putBoolean("liveReport", chunk.liveReport)
                    putBoolean("liveReportComplete", chunk.liveReportComplete)
                    putBoolean("liveProgress", chunk.liveProgress)
                } }))
                if (cursor + chunks.size == baseOffset + buffer.size) putString("result", result)
            }
            @Volatile var started = false
            @Volatile var job: kotlinx.coroutines.Job? = null
            @Volatile var result: String? = null
            @Volatile var error: String? = null
        }
        private val tasks = ConcurrentHashMap<String, Task>()
        private var preparation: LivePreparation? = null
        @Volatile private var liveDevice: LiveDeviceSession? = null

        @Synchronized
        override fun openLiveDevice(sessionId: String, control: IBinder): com.droidance.core.device.agent.device.ILiveDeviceSession = authenticated {
            require(sessionId.isNotBlank())
            requireIdle()
            check(tasks.values.none { it.finishedAt == 0L } &&
                entry.tasks().activeTasks.value.values.all { it.isEmpty() }) { "Another task is active" }
            check(liveDevice == null) { "Live device session already active" }
            discardPreparation()
            val session = LiveDeviceSession(sessionId, control, application, entry) { ended ->
                synchronized(this) { if (liveDevice === ended) liveDevice = null }
            }
            liveDevice = session
            try {
                session.open()
            } catch (error: Exception) {
                liveDevice = null
                throw error
            }
            session
        }

        @Synchronized
        private fun discardPreparation(id: String? = preparation?.id) {
            val pending = preparation?.takeIf { it.id == id } ?: return
            preparation = null
            pending.close()
        }

        @Synchronized
        private fun prepareLive(values: Bundle): Bundle {
            val id = requireNotNull(values.getString("id"))
            val control = requireNotNull(values.getBinder("control"))
            requireIdle()
            check(!tasks.containsKey(id) && tasks.values.none { it.finishedAt == 0L } &&
                entry.tasks().activeTasks.value.values.all { it.isEmpty() })
            discardPreparation()
            val pending = LivePreparation(id, control, entry, scope)
            pending.start { synchronized(this) { if (preparation === pending) discardPreparation(id) } }
            preparation = pending
            return Bundle.EMPTY
        }

        private val controlIsland = SidecarRuntimeSurface.ControlIsland(application)
        @Volatile private var presentation: IBinder? = null

        init {
            // Presentation needs to know whether the execution display holds an application at all.
            scope.launch(Dispatchers.IO) {
                while (isActive) {
                    try { entry.virtualSpace().refreshRetainedDisplayContent() }
                    catch (cancel: CancellationException) { throw cancel }
                    catch (error: Exception) { android.util.Log.w("DroidanceRuntime", "Display content unavailable: ${error.javaClass.simpleName}") }
                    delay(transport.displayContentPollMs)
                }
            }
        }

        private inline fun <T> authenticated(action: () -> T): T {
            val caller = Binder.getCallingUid()
            check(caller == clientUid || caller == android.os.Process.myUid()) { "Runtime caller is not authorized" }
            val token = Binder.clearCallingIdentity()
            return try { action() } finally { Binder.restoreCallingIdentity(token) }
        }

        override fun command(operation: String, arguments: Bundle): ParcelFileDescriptor = authenticated {
            val descriptor = arguments.getParcelable<ParcelFileDescriptor>("payload")
            val values = if (descriptor != null) RuntimeWire.read(descriptor) else arguments
            val result = when (operation) {
                "controlIsland" -> {
                    controlIsland.update(values)
                    Bundle.EMPTY
                }
                "prepareLive" -> prepareLive(values)
                "closeLiveDevice" -> synchronized(this) {
                    val id = values.getString("id")
                    liveDevice?.takeIf { id == null || it.id == id }?.close()
                    Bundle.EMPTY
                }
                "liveHistory" -> recordLiveHistory(values)
                "dropLive" -> { discardPreparation(requireNotNull(values.getString("id"))); Bundle.EMPTY }
                "locateLive" -> synchronized(this) {
                    preparation?.takeIf { it.id == values.getString("id") }?.locate(
                        requireNotNull(values.getString("text")), Json.decodeFromString(requireNotNull(values.getString("plan"))))
                    Bundle.EMPTY
                }
                "holdLive" -> synchronized(this) {
                    val id = requireNotNull(values.getString("id"))
                    val hold = values.getBoolean("hold")
                    preparation?.takeIf { it.id == id }?.held = hold
                    val active = tasks[id]?.takeIf { it.finishedAt == 0L }
                    val live = active?.liveInput
                    val accepted = if (live == null) false else if (hold) {
                        live.hold()
                        true
                    } else {
                        // Revoke the old decision before waking execution. A failed capture
                        // may require manual resume but must preserve a pending authorization.
                        val paused = !values.getBoolean("pauseOnFailure") ||
                            (runtime.taskTiming.value?.turnId == "turn:$id" && runtime.isPaused.value) ||
                            runtime.mainControl("turn:$id", resume = false)
                        if (!paused) active.job?.cancel()
                        if (values.getBoolean("refresh")) live.observationRefreshPending.set(true)
                        live.release()
                        paused
                    }
                    Bundle().apply { putBoolean("accepted", accepted) }
                }
                "prepareDisplay" -> {
                    val ready = entry.readiness().ensureReadyResult(values.getBoolean("probe"))
                    Bundle().apply {
                        putString("status", ready.status.name); putString("message", ready.message)
                        ready.displayId?.let { putInt("display", it) }
                        entry.virtualSpace().activeDisplayMetrics()?.let {
                            putInt("width", it.width); putInt("height", it.height); putInt("density", it.densityDpi)
                        }
                    }
                }
                "automationAdmin" -> automationAdmin(values)
                "permission" -> {
                    val broker = entry.permissions()
                    val id = values.getString("id")!!
                    when (values.getString("operation")) {
                        "prompt" -> broker.requestSystemPermissionDialog(id)
                        "consume" -> broker.consumeSystemDialogRequest(id)
                        "launched" -> broker.markLaunched(id)
                        "resolve" -> broker.resolve(id, values.getBoolean("settings"))
                        else -> error("Unsupported permission presentation command")
                    }
                    Bundle()
                }
                "attach" -> {
                    val client = requireNotNull(arguments.getBinder("client"))
                    presentation = client
                    client.linkToDeath({ if (presentation == client) {
                        presentation = null
                        entry.foreground().update(false)
                        entry.surfaces().setViewerExpanded(false)
                    } }, 0)
                    Bundle()
                }
                "configuration" -> {
                    RuntimeConfigurationSync.apply(application, values, entry.providers())
                    val locale = java.util.Locale.forLanguageTag(values.getString("language")!!)
                    val configuration = android.content.res.Configuration(application.resources.configuration)
                    configuration.setLocale(locale)
                    @Suppress("DEPRECATION") application.resources.updateConfiguration(configuration, application.resources.displayMetrics)
                    Bundle()
                }
                "deleteHistory" -> {
                    runBlocking { entry.historyDeletion().delete(values.getStringArrayList("threads")?.toSet()) }
                    Bundle()
                }
                "clearLogs" -> {
                    runBlocking { runtime.withStorageMaintenance {
                        entry.diagnostics().clearAll()
                        entry.files().deleteFile("debug/conversation-latest.md")
                    } }
                    Bundle()
                }
                "backupExport" -> backupExport(values)
                "backupRestore" -> backupRestore(values)
                "file" -> managedFile(values)
                "events" -> runBlocking { events.exchange(values.getString("operation")!!, values) }
                "prepareContinuation" -> Bundle().apply {
                    val request = runBlocking {
                        runtime.prepareInterruptedContinuation(
                            requireNotNull(values.getString("conversationId")),
                            requireNotNull(values.getString("turnId"))
                        )
                    }
                    if (request != null) putString("request", Json.encodeToString(request))
                }
                "conversation", "automation", "takeover" -> submit(operation, values, arguments.getBinder("mainControl"))
                "poll" -> poll(values)
                "foreground" -> { entry.foreground().update(values.getBoolean("visible")); Bundle() }
                "viewer" -> { entry.surfaces().setViewerExpanded(values.getBoolean("expanded")); Bundle() }
                "stop" -> { runtime.stopCurrentMobileUse(values.getString("origin") ?: "user"); Bundle() }
                "cancel" -> { runtime.cancelCurrentTask(values.getString("taskId"), values.getString("origin") ?: "user"); Bundle() }
                "mainControl" -> Bundle().apply {
                    putBoolean("result", runtime.mainControl(values.getString("turnId")!!, values.getBoolean("resume")))
                }
                "pause" -> { runtime.togglePause(); Bundle() }
                "resume" -> Bundle().apply { putBoolean("result", runtime.resumeManualTakeover()) }
                "respondToHighRiskConfirmation" -> {
                    runtime.respondToHighRiskConfirmation(requireNotNull(values.getString("requestId")), values.getBoolean("allow"))
                    Bundle()
                }
                "takeControl" -> Bundle().apply { putBoolean("result", runtime.beginManualTakeoverFromOverlay()) }
                "stopResidency" -> Bundle().apply { putBoolean("result", runtime.stopAppTakeoverResidency(values.getString("origin") ?: "user")) }
                "refreshResidency" -> { runtime.refreshAppTakeoverResidency(); Bundle() }
                "cancelTurn" -> Bundle().apply { putBoolean("result", runtime.cancelTurn(values.getString("turnId")!!)) }
                "clearConversation" -> { runtime.clearConversation(); Bundle() }
                "switchAgent" -> { runtime.switchAgent(values.getString("name")!!); Bundle() }
                "resumeSkillDraft" -> { runtime.resumeSkillDraftWork(); Bundle() }
                "cancelSkillDraft" -> { runtime.cancelSkillDraftWork(); Bundle() }
                "removeQueued" -> Bundle().apply { putBoolean("result", entry.tasks().deleteQueued(values.getString("conversationId")!!, values.getString("turnId")!!)) }
                "steerQueued" -> Bundle().apply { putBoolean("result", runBlocking { entry.tasks().steerQueued(values.getString("conversationId")!!, values.getString("turnId")!!) }) }
                "steer" -> Bundle().apply {
                    val turnId = values.getString("turnId")!!
                    val accepted = runBlocking {
                        runtime.steerConversationInput(
                            values.getString("conversationId")!!,
                            turnId,
                            Json.decodeFromString(values.getString("request")!!)
                        )
                    }
                    if (accepted && values.getBoolean("resumePaused")) {
                        runtime.mainControl(turnId, resume = true)
                    }
                    putBoolean("result", accepted)
                }
                else -> error("Unsupported runtime command: $operation")
            }
            RuntimeWire.write(application.cacheDir, result)
        }

        private fun recordLiveHistory(values: Bundle): Bundle {
            val threadId = values.getString("threadId")?.takeIf { it.isNotBlank() } ?: return Bundle.EMPTY
            val turnId = values.getString("turnId")?.takeIf { it.isNotBlank() } ?: return Bundle.EMPTY
            val event = values.getString("event").orEmpty()
            val text = values.getString("text").orEmpty().trim()
            val scopeRef = com.droidance.core.agent.event.TurnEventScope(threadId, turnId)
            val store = entry.events()
            runCatching {
                runBlocking {
                    when (event) {
                        "start" -> {
                            if (store.threadReadModel(threadId) == null) {
                                store.createThread(threadId, text.ifBlank { "Skydive Live" })
                            }
                            val zeroHash = "0".repeat(64)
                            val identity = com.droidance.core.agent.llm.session.ModelSessionIdentity(
                                threadId = threadId,
                                providerId = "chatgpt-skydive",
                                transportKind = com.droidance.core.model.llm.session.ModelTransport.OPENAI_RESPONSES,
                                transportConfigHash = zeroHash,
                                authScopeHash = zeroHash,
                                modelId = "skydive",
                                stablePrefixHash = zeroHash
                            )
                            store.startTurn(scopeRef, identity, "skydive")
                            if (text.isNotBlank()) {
                                store.recordUserMessage(scopeRef, "$turnId:start", text)
                            }
                        }
                        "user" -> if (text.isNotBlank()) {
                            store.recordUserSteer(
                                scopeRef,
                                values.getString("id") ?: java.util.UUID.randomUUID().toString(),
                                text
                            )
                        }
                        "notice" -> if (text.isNotBlank()) {
                            store.recordSystemNotice(
                                scopeRef,
                                values.getString("id") ?: java.util.UUID.randomUUID().toString(),
                                text,
                                values.getString("code")
                            )
                        }
                        "finish" -> {
                            val reply = text.ifBlank { null }
                            val status = values.getString("status").orEmpty().ifBlank { "completed" }
                            val duration = values.getLong("durationMs", -1L).takeIf { it >= 0L }
                            store.completeTurn(
                                threadId,
                                turnId,
                                if (reply != null) {
                                    com.droidance.core.agent.event.TurnResult(
                                        status = status,
                                        assistantReply = reply,
                                        totalDurationMillis = duration
                                    )
                                } else {
                                    com.droidance.core.agent.event.TurnResult(
                                        status = status,
                                        systemNotice = "Skydive Live ended",
                                        totalDurationMillis = duration
                                    )
                                }
                            )
                        }
                        else -> Unit
                    }
                }
            }.onFailure { err ->
                android.util.Log.w("RuntimeProcessHost", "recordLiveHistory($event) failed: ${err.message}")
            }
            return Bundle.EMPTY
        }

        /** A backup or restore waits for no Turn: it refuses while one runs so the user is never left waiting. */
        private fun requireIdle() {
            if (liveDevice != null || runtime.state.value in setOf(AgentState.THINKING, AgentState.EXECUTING_TOOL, AgentState.WAITING_PERMISSION)) {
                throw IllegalStateException("BACKUP_BUSY")
            }
        }

        private fun backupExport(values: Bundle): Bundle = backupFailures {
            requireIdle()
            val target = requireNotNull(values.getParcelable<ParcelFileDescriptor>("target"))
            val password = requireNotNull(values.getString("password")).toCharArray()
            val manifest = runBlocking { runtime.withStorageMaintenance {
                ParcelFileDescriptor.AutoCloseOutputStream(target).use { output ->
                    RuntimeBackup.export(
                        root = RuntimeStorageRoot.root(storageDirectory.path),
                        databases = listOf(
                            RuntimeBackup.Database("droidance-agent-events.db", entry.database().openHelper.writableDatabase),
                            RuntimeBackup.Database("droidance-memory-candidates.db", entry.memoryDatabase().openHelper.writableDatabase)
                        ),
                        conversations = ::conversationCount,
                        skills = entry.skills().loadAllSkills().count { !it.isReadOnly },
                        settings = requireNotNull(values.getByteArray("settings")),
                        settingsCount = values.getInt("settingsCount"),
                        appVersion = values.getString("appVersion").orEmpty(),
                        target = output,
                        password = password
                    )
                }
            } }
            password.fill('\u0000')
            Bundle().apply { putString("contents", Json.encodeToString(manifest.contents)) }
        }

        private fun conversationCount(database: androidx.sqlite.db.SupportSQLiteDatabase): Int = database.query(
            "SELECT COUNT(DISTINCT thread_id) FROM agent_events WHERE event_kind = 'THREAD_CREATED' AND thread_id != ? " +
                "AND thread_id NOT IN (SELECT thread_id FROM agent_events WHERE event_kind = 'THREAD_TOMBSTONED')",
            arrayOf(com.droidance.agent.INTERNAL_SKILL_THREAD_ID)
        ).use { if (it.moveToFirst()) it.getInt(0) else 0 }

        /** Stages the backup, then restarts this owner so the swap happens before any store opens. */
        private fun backupRestore(values: Bundle): Bundle = backupFailures {
            requireIdle()
            val source = requireNotNull(values.getParcelable<ParcelFileDescriptor>("source"))
            val password = requireNotNull(values.getString("password")).toCharArray()
            val (manifest, settings) = runBlocking { runtime.withStorageMaintenance {
                ParcelFileDescriptor.AutoCloseInputStream(source).use { input ->
                    RuntimeBackup.stage(storageDirectory, input.buffered(), password)
                }
            } }
            password.fill('\u0000')
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                android.os.Process.killProcess(android.os.Process.myPid())
            }, RESTART_AFTER_RESTORE_MS)
            Bundle().apply {
                putByteArray("settings", settings)
                putString("contents", Json.encodeToString(manifest.contents))
            }
        }

        /** Binder carries only runtime exceptions; failures surface as stable codes. */
        private inline fun backupFailures(action: () -> Bundle): Bundle = try { action() } catch (error: Exception) {
            android.util.Log.w("DroidanceRuntime", "Backup operation failed", error)
            throw when (error) {
                is com.droidance.backup.BackupCipher.WrongPasswordException -> IllegalStateException("BACKUP_WRONG_PASSWORD")
                is com.droidance.backup.BackupCipher.InvalidBackupException -> IllegalStateException(error.message)
                is IllegalStateException -> if (error.message?.startsWith("BACKUP_") == true) error else IllegalStateException("BACKUP_FAILED")
                else -> IllegalStateException("BACKUP_FAILED")
            }
        }

        private fun automationAdmin(values: Bundle): Bundle {
            val manager = entry.automations()
            val id = values.getString("id").orEmpty()
            val now = values.getLong("now")
            return Bundle().apply {
                when (values.getString("operation")) {
                    "create" -> putString("result", Json.encodeToString(manager.create(values.getString("title")!!,
                        values.getString("instruction")!!, values.getBoolean("generated"),
                        Json.decodeFromString(values.getString("schedule")!!), now, id, values.getString("original").orEmpty())))
                    "update" -> putString("result", Json.encodeToString(manager.update(id, values.getString("title")!!,
                        values.getString("instruction")!!, Json.decodeFromString(values.getString("schedule")!!), now, values.getString("original"))))
                    "enable" -> manager.setEnabled(id, values.getBoolean("enabled"), now)
                    "delete" -> manager.delete(id)
                    "run" -> putString("result", Json.encodeToString(manager.runNow(id, now)))
                    "retry" -> manager.retryDelivery(id, now)
                    "alarm" -> putBoolean("result", manager.onAlarm(id, values.getInt("version"), values.getLong("scheduled"), now))
                    "dispatch" -> putInt("result", manager.dispatchDue(now))
                    "restore" -> putInt("result", manager.restoreSchedules(now))
                    else -> error("Unsupported scheduler operation")
                }
            }
        }

        private fun managedFile(args: Bundle): Bundle {
            val files = entry.files()
            val path = args.getString("path").orEmpty()
            return Bundle().apply {
                when (args.getString("operation")) {
                    "read" -> putString("text", files.readFile(path))
                    "frontMatter" -> putString("text", files.readFrontMatter(path))
                    "readBytes" -> putByteArray("bytes", files.readBytes(path))
                    "write" -> { files.writeFile(path, args.getString("text")!!); entry.rules().invalidate(path) }
                    "writeBytes" -> files.writeBytes(path, args.getByteArray("bytes")!!)
                    "append" -> files.appendFile(path, args.getString("text")!!)
                    "exists" -> putBoolean("result", files.exists(path))
                    "modified" -> putLong("time", files.lastModified(path))
                    "list" -> putStringArrayList("names", ArrayList(files.listFiles(path)))
                    "delete" -> putBoolean("result", files.deleteFile(path))
                    "deleteDirectory" -> putBoolean("result", files.deleteDirectory(path))
                    "replaceDirectory" -> {
                        val values = args.getBundle("files")!!
                        files.replaceDirectory(path, values.keySet().associateWith { values.getString(it)!! })
                    }
                    else -> error("Unsupported managed file operation")
                }
            }
        }

        @Synchronized
        private fun submit(operation: String, values: Bundle, control: IBinder?): Bundle {
            val id = requireNotNull(values.getString("id"))
            if (tasks.containsKey(id)) return Bundle().apply { putString("id", id) }
            val now = android.os.SystemClock.elapsedRealtime()
            tasks.entries.filter { it.value.finishedAt > 0L && now - it.value.finishedAt > transport.completedRetentionMs }
                .forEach { tasks.remove(it.key, it.value) }
            val retained = tasks.entries.filter { it.value.finishedAt > 0L }.sortedBy { it.value.finishedAt }
            retained.take((retained.size - transport.maxRetainedTasks + 1).coerceAtLeast(0))
                .forEach { tasks.remove(it.key, it.value) }
            check(tasks.values.count { it.finishedAt == 0L } < transport.maxPendingTasks) { "Resident task queue is full" }
            if (operation == "conversation") check(runBlocking { entry.events().eventsForTurn("turn:$id").isEmpty() }) {
                "This Turn already owns durable execution facts; inspect its existing result"
            }
            val request = if (operation == "conversation") Json.decodeFromString<TurnRequest>(values.getString("request")!!) else null
            val main = request?.executionSpace == com.droidance.core.agent.device.ExecutionSpace.MAIN_SCREEN
            val liveReports = main && values.getBoolean("liveReports")
            val pending = preparation?.takeIf { liveReports && it.id == id && it.binder == control }
            if (pending == null) discardPreparation()
            if (main) {
                require(request?.requestId == id && request.source == MessageSource.DIRECT)
                check(liveDevice == null && tasks.values.none { it.finishedAt == 0L } && entry.tasks().activeTasks.value.values.all { it.isEmpty() })
                if (pending == null) {
                    entry.sidecarBridge().authorizeMain(id, IMainScreenControl.Stub.asInterface(requireNotNull(control))) {
                        entry.handRenderer().pointerBitmapPng()
                    }
                    if (liveReports) runCatching { LiveCapture.start(id, entry, scope) }
                }
            }
            lateinit var task: Task
            val input = if (liveReports) LiveInput(pending?.let {
                preparation = null
                runCatching { it.adopt(requireNotNull(request)) }.getOrNull()
            }, onFirstDelivery = { task.notifyChange() }) else null
            if (pending?.held == true) input?.hold()
            val touchMonitor = input?.let { live ->
                PhysicalTouchMonitor(
                    { live.holdTouch() },
                    {
                        live.observationRefreshPending.set(true)
                        live.releaseTouch()
                    }
                ).also { it.start() }
            }
            task = Task(input)
            fun releaseMain() {
                touchMonitor?.close()
                if (main) {
                    input?.hint?.consume(null)
                    LiveCapture.stop(id)
                    entry.sidecarBridge().releaseMain(id)
                }
            }
            if (tasks.putIfAbsent(id, task) != null) return Bundle().apply { putString("id", id) }
            if (operation == "conversation") {
                try {
                    val job = entry.tasks().submit(values.getString("conversationId")!!, checkNotNull(request),
                        liveInput = input,
                        onStream = { if (!it.liveReport || liveReports) task.append(it) },
                        onCompleted = { task.started = true; task.result = Json.encodeToString(it); task.notifyChange() },
                        onFailure = {
                            task.error = if (it is CancellationException) "Task canceled" else "Resident task failed: ${it.javaClass.simpleName}"
                            task.notifyChange()
                        },
                        onFinished = {
                            releaseMain()
                            if (task.result == null && task.error == null) task.error = "Task canceled"
                            task.finishedAt = android.os.SystemClock.elapsedRealtime()
                            task.notifyChange()
                        })
                    task.job = job
                    if (main && control != null) {
                        val death = IBinder.DeathRecipient { job.cancel() }
                        try {
                            control.linkToDeath(death, 0)
                            job.invokeOnCompletion { runCatching { control.unlinkToDeath(death, 0) } }
                        } catch (_: android.os.RemoteException) { job.cancel() }
                    }
                } catch (failure: Throwable) {
                    releaseMain()
                    tasks.remove(id, task)
                    throw failure
                }
                scope.launch {
                    entry.tasks().activeTasks.collect { queued ->
                        if (queued.values.flatten().any { it.turnId == "turn:$id" && it.started }) {
                            task.started = true
                            task.notifyChange()
                            cancel()
                        }
                        if (task.result != null || task.error != null) cancel()
                    }
                }
                return Bundle().apply { putString("id", id) }
            }
            scope.launch {
                val job = currentCoroutineContext()[Job]!!
                runtime.registerActiveJob("turn:$id", job)
                val stream: suspend (AssistantStreamChunk) -> Unit = task::append
                try {
                    task.result = when (operation) {
                        "automation" -> Json.encodeToString(runtime.processAutomationInput(
                            values.getString("text")!!, values.getString("conversationId")!!,
                            prepareDevice = { entry.preparation().guardSession("scheduled") },
                            onTurnStarted = { task.started = true }, onStreamContent = stream))
                        else -> Json.encodeToString(runtime.processAppTakeoverInput(
                            values.getString("text")!!, values.getString("conversationId")!!,
                            executionStrategy(), values.getByteArray("frame")!!,
                            { values.getString("roundContext").orEmpty() }, values.getString("runId")!!,
                            values.getString("modelPlan")?.let { Json.decodeFromString(it) }, stream))
                    }
                } catch (cancel: CancellationException) { task.error = "Task canceled" }
                catch (error: Exception) {
                    android.util.Log.e("DroidanceRuntime", "Task failed: ${error.javaClass.simpleName}")
                    task.error = "Resident task failed: ${error.javaClass.simpleName}"
                } finally {
                    task.finishedAt = android.os.SystemClock.elapsedRealtime()
                    runtime.unregisterActiveJob("turn:$id", job)
                }
            }
            return Bundle().apply { putString("id", id) }
        }

        private fun executionStrategy(): com.droidance.core.agent.device.DeviceExecutionStrategy =
            EntryPointAccessors.fromApplication(application, RuntimeConfigurationEntryPoint::class.java)
                .capabilities().currentStrategy()

        private fun poll(values: Bundle): Bundle {
            val task = tasks[values.getString("id")] ?: error("Unknown resident task")
            val offset = values.getInt("offset")
            require(offset >= 0)
            val waitMs = values.getLong("waitMs", 0L).coerceIn(0L, 250L)
            if (waitMs > 0L) {
                task.awaitUpdate(offset, values.getBoolean("seenStarted"), values.getLong("seenDeliveryMs", 0L), waitMs)
            }
            return task.progress(offset).apply {
                putBoolean("started", task.started)
                task.liveInput?.let { putLong("firstDeliveryMs", it.firstDeliveryMs.get()) }
                putString("error", task.error)
            }
        }

        override fun state(): ParcelFileDescriptor = authenticated { RuntimeWire.write(application.cacheDir, snapshot()) }

        private fun snapshot(): Bundle = Bundle().apply {
            putBoolean("onboardingComplete", entry.deviceProfile().isOnboardingComplete())
            putString("queuedTasks", Json.encodeToString(entry.tasks().activeTasks.value.mapValues { (_, tasks) ->
                tasks.map { it.copy(request = it.request.copy(images = emptyList(), modelPlan = null)) }
            }))
            entry.database().openHelper.writableDatabase.query("SELECT COUNT(*), COALESCE(MAX(sequence), 0) FROM agent_events").use {
                check(it.moveToFirst())
                putString("historyRevision", "${it.getLong(0)}:${it.getLong(1)}")
            }
            putString("usage", Json.encodeToString(entry.usage().records.value))
            putString("turnUsage", Json.encodeToString(entry.usage().turnRecords.value))
            putString("automationDefinitions", Json.encodeToString(entry.automationStore().definitions.value))
            putString("automationOccurrences", Json.encodeToString(entry.automationStore().occurrences.value))
            putString("takeovers", Json.encodeToString(entry.takeovers().list()))
            putInt("ownerPid", android.os.Process.myPid())
            putInt("ownerUid", android.os.Process.myUid())
            entry.permissions().pendingRequest.value?.let { request -> putBundle("permission", Bundle().apply {
                putString("id", request.requestId); putString("turn", request.turnId); putString("call", request.callId)
                putStringArrayList("permissions", ArrayList(request.permissions)); putString("reason", request.reason)
                putLong("at", request.requestedAtMs); putBoolean("launched", request.launched)
                putBoolean("settings", request.settingsRequired)
            }) }
            putString("permissionPrompt", entry.permissions().systemDialogPromptRequested.value)
            runtime.userInteractionRequest.value?.let { request -> putBundle("interaction", Bundle().apply {
                putString("id", request.requestId); putString("conversation", request.conversationId)
                putString("kind", request.kind.name); putString("reason", request.reason); putLong("at", request.requestedAtMs)
                putString("state", request.state.name); putString("source", request.responseSource?.name)
                request.resolvedAtMs?.let { putLong("resolved", it) }
                putString("turnId", request.turnId); putString("toolName", request.toolName)
            }) }
            entry.virtualSpace().activeDisplayMetrics()?.let { metrics -> putBundle("display", Bundle().apply {
                entry.virtualSpace().retainedExecution.value?.let { execution ->
                    putString("thread", execution.threadId); putString("execution", execution.executionId)
                }
                putBoolean("content", entry.virtualSpace().retainedDisplayHasContent.value)
                putInt("id", metrics.displayId); putInt("width", metrics.width)
                putInt("height", metrics.height); putInt("density", metrics.densityDpi)
            }) }
            entry.surfaces().virtualSpaceHandCue.value?.let { cue -> putBundle("handCue", Bundle().apply {
                putString("id", cue.actionId); putInt("display", cue.displayId)
                putLong("started", cue.startedAtMs); putLong("finished", cue.finishedAtMs)
                putInt("fromX", cue.fromX); putInt("fromY", cue.fromY); putLong("travel", cue.travelDurationMs)
                when (val action = cue.action) {
                    is com.droidance.core.device.tools.InputAction.Tap -> { putInt("x", action.x); putInt("y", action.y) }
                    is com.droidance.core.device.tools.InputAction.Swipe -> {
                        putInt("x", action.startX); putInt("y", action.startY)
                        putInt("endX", action.endX); putInt("endY", action.endY); putInt("duration", action.durationMs)
                    }
                }
            }) }
            putString("state", runtime.state.value.name)
            putString("agentLoopState", runtime.agentLoopState.value.name)
            putString("currentConversationId", runtime.currentConversationId.value)
            putString("currentTaskExecutionSpace", runtime.currentTaskExecutionSpace.value?.name)
            putString("lastResponse", runtime.lastResponse.value)
            putString("currentAction", runtime.currentAction.value)
            putString("currentTaskTitle", runtime.currentTaskTitle.value)
            putString("taskPlan", runtime.taskPlan.value.takeIf { it.isNotEmpty() }?.let { Json.encodeToString(it) })
            putBoolean("isMobileUseTaskActive", runtime.isMobileUseTaskActive.value)
            putString("takeoverResidentStatus", runtime.takeoverResidentStatus.value)
            putBoolean("appTakeoverTurnActive", runtime.appTakeoverTurnActive.value)
            putString("appTakeoverConversationId", runtime.appTakeoverConversationId.value)
            putString("appTakeoverLiveOutput", runtime.appTakeoverLiveOutput.value)
            putString("streamingOutput", runtime.streamingOutput.value)
            putString("currentActionDetail", runtime.currentActionDetail.value)
            val activeId = runtime.taskTiming.value?.turnId?.removePrefix("turn:")
            putString("liveHoldReason", activeId?.let { tasks[it]?.liveInput?.holdReason?.name })
            putBoolean("isPaused", runtime.isPaused.value)
            putString("manualTakeoverState", runtime.manualTakeoverState.value.name)
            putBoolean("manualTakeoverAvailable", runtime.manualTakeoverAvailable.value)
            putString("activeAgent", runtime.getActiveAgent())
            runtime.taskTiming.value?.let { timing -> putBundle("timing", Bundle().apply {
                putString("turnId", timing.turnId); putLong("accumulatedMs", timing.clock.accumulatedMs)
                timing.clock.runningSinceMs?.let { putLong("runningSinceMs", it) }
            }) }
            val work = runtime.skillDraftWorkState.value
            putInt("skillPending", work.pending); putBoolean("skillRunning", work.running); putInt("skillFailures", work.failures)
        }

        override fun files(): ParcelFileDescriptor = authenticated { RuntimeStorageSnapshot.managedFiles(application) }

        override fun blob(operation: String, contentRef: String, maxBytes: Long,
            input: ParcelFileDescriptor?): ParcelFileDescriptor = authenticated {
            val store = entry.blobs()
            if (operation == "read") {
                val file = File.createTempFile("runtime-blob-", ".bin", application.cacheDir)
                try {
                    val size = file.outputStream().use { store.copyTo(contentRef, it) }
                    if (size > maxBytes) throw com.droidance.core.agent.blob.BlobReadLimitExceededException(contentRef, size, maxBytes)
                    ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                } finally { file.delete() }
            } else RuntimeWire.write(application.cacheDir, Bundle().apply {
                when (operation) {
                    "put" -> {
                        val bytes = ParcelFileDescriptor.AutoCloseInputStream(requireNotNull(input)).use { stream ->
                            val output = java.io.ByteArrayOutputStream()
                            val buffer = ByteArray(32 * 1024)
                            while (true) {
                                val count = stream.read(buffer)
                                if (count < 0) break
                                check(output.size() + count <= 64 * 1024 * 1024) { "Artifact exceeds the transfer limit" }
                                output.write(buffer, 0, count)
                            }
                            output.toByteArray()
                        }
                        val stored = store.put(bytes)
                        putString("ref", stored.contentRef); putString("hash", stored.contentHash); putLong("size", stored.sizeBytes)
                    }
                    "delete" -> putBoolean("deleted", store.delete(contentRef))
                    "list" -> putStringArrayList("refs", ArrayList(store.listAllRefs()))
                    else -> error("Unsupported artifact operation: $operation")
                }
            })
        }
    }
}

@EntryPoint
@InstallIn(SingletonComponent::class)
internal interface RuntimeConfigurationEntryPoint {
    fun capabilities(): com.droidance.agent.RuntimeCapabilityRegistry
}
