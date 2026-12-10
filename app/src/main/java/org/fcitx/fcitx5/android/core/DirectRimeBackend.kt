/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.core

import android.content.Context
import android.os.Build
import android.os.SystemClock
import androidx.tracing.trace
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import org.fcitx.directrime.Native
import org.fcitx.directrime.Snapshot
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.BuildConfig
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.core.data.DataManager
import org.fcitx.fcitx5.android.core.engine.RimeEngineStore
import org.fcitx.fcitx5.android.data.WanxiangAdvancedFiles
import org.fcitx.fcitx5.android.data.RimeProfileImportTransaction
import org.fcitx.fcitx5.android.data.RimeProfileUpdateInstaller
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.utils.LogTag
import org.fcitx.fcitx5.android.utils.Logx
import timber.log.Timber
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/** Original frontend contract implemented directly on librime's single owner thread. */
class DirectRimeBackend(context: Context) : InputEngine {
    private val context = FcitxApplication.getInstance().directBootAwareContext
    private val directBootMode = FcitxApplication.getInstance().isDirectBootMode
    private val owner = Executors.newSingleThreadExecutor { Thread(it, "rime-main") }.asCoroutineDispatcher()
    // Ready is published while the lifecycle lock is held. Resume waiting keys
    // through the owner queue, after the current callback publishes ReadyEvent.
    override val interactiveDispatcher: CoroutineDispatcher get() = owner
    private val interactivePriority = InteractiveThreadPriority()
    private val engineScope = CoroutineScope(SupervisorJob() + owner)
    private val assetPrewarmer = DirectRimeAssetPrewarmer(this.context, engineScope)
    private val registry = FcitxLifecycleRegistry()
    override val lifecycle: FcitxLifecycle get() = registry
    override val isReady get() = registry.currentState == FcitxLifecycle.State.READY && started
    private val epoch = AtomicLong()
    private val bindingLock = Any()
    private val keyGate = InputKeyGate()
    private data class Binding(val generation: Long, val program: String, val flags: CapabilityFlags, val needsRime: Boolean)
    @Volatile private var binding: Binding? = null
    override val inputSession get() = epoch.get()
    override fun invalidateInputSession(): Long {
        val generation = synchronized(bindingLock) {
            epoch.incrementAndGet().also { binding = null; keyGate.invalidate(it) }
        }
        assetPrewarmer.invalidate()
        return generation
    }
    override fun prepareInputSession(generation: Long, program: String, flags: CapabilityFlags, needsRime: Boolean) {
        synchronized(bindingLock) {
            if (generation != inputSession) return
            // A ReadyEvent can re-apply TYPE_NULL metadata after the first real
            // key promoted this binding. Demand is monotonic within an editor
            // generation; only invalidating that generation may revoke it.
            val requested = needsRime || binding?.let { it.generation == generation && it.needsRime } == true
            val next = Binding(generation, program, flags, requested)
            if (next != binding) { binding = next; keyGate.prepare(generation, requested) }
        }
    }
    override fun requireInputSession(generation: Long): Boolean = synchronized(bindingLock) {
        val previous = binding ?: return false
        if (generation != inputSession || previous.generation != generation || previous.needsRime) return false
        binding = previous.copy(needsRime = true)
        keyGate.prepare(generation, true)
        true
    }
    override fun setKeyboardWindowVisible(visible: Boolean) {
        if (!directBootMode && assetPrewarmer.setVisible(visible)) engineScope.launch { requestAssetPrewarm() }
    }
    override fun onKeyboardTouchStarted() {
        if (!directBootMode) assetPrewarmer.inputStarted()
    }
    override fun captureInputKey(): InputKeyGate.Ticket? {
        assetPrewarmer.inputStarted()
        return keyGate.capture { reason ->
            Logx.w(LogTag.RimeInputQueue, "key_rejected generation=$inputSession reason=$reason")
        }
    }
    override fun canDeliverInputKey(ticket: InputKeyGate.Ticket): Boolean {
        val deliver = keyGate.canDeliver(ticket)
        if (ticket.waitedForBinding) Logx.i(LogTag.RimeInputQueue,
            "binding_key generation=${ticket.generation} wait_ms=${(System.nanoTime() - ticket.capturedNanos) / 1_000_000} delivered=$deliver")
        return deliver
    }
    override fun releaseInputKey(ticket: InputKeyGate.Ticket) = keyGate.release(ticket)
    private val events = InputEventQueue()
    private val flow = MutableSharedFlow<FcitxEvent<*>>(extraBufferCapacity = 64)
    override val eventFlow = flow.asSharedFlow()
    private val config = DirectRimeConfig(this.context)
    private val engineRepository by lazy { RimeEngineStore.repository(this.context) }
    private val profileOperations by lazy {
        DirectRimeProfileOperations(config, { engineRepository }, ::stopNativeForRestart, ::restartNative)
    }
    private val inputTypeOperations by lazy {
        DirectRimeInputTypeOperations(object : DirectRimeInputTypeOperations.Owner {
            override val started get() = this@DirectRimeBackend.started
            override val maintenance get() = this@DirectRimeBackend.maintenance
            override val evo get() = configuredEvoFamily
            override val generation get() = inputSession
            override val profile get() = config.current
            override val user get() = config.user
            override val engineIdentity get() = engineOperations.activeSelection.toString()
            override fun requireAvailable() {
                org.fcitx.fcitx5.android.daemon.FcitxDaemon.requireUserDataAvailable()
                require(!directBootMode && started && !maintenance) { "引擎正在维护或不可用" }
                require(engineRepository.state().active == engineOperations.activeSelection) { "输入引擎选择已改变" }
            }
            override fun requireProfile(profile: String, path: String) = config.requireUpdateTarget(profile, path)
            override fun refresh() = refreshPresentation(forceCandidates = true)
        })
    }
    private val engineOperations = DirectRimeEngineOperations(
        this.context, directBootMode, config, { engineRepository }, { shared }, BuildConfig.VERSION_NAME,
        object : DirectRimeEngineOperations.Owner {
            override var started: Boolean
                get() = this@DirectRimeBackend.started
                set(value) { this@DirectRimeBackend.started = value }
            override var configuredEvoFamily: Boolean
                get() = this@DirectRimeBackend.configuredEvoFamily
                set(value) { this@DirectRimeBackend.configuredEvoFamily = value }
            override fun clearSnapshot() { snapshot = null }
            override fun clearStartupError() { startupError = "" }
            override fun refreshSchemas() = this@DirectRimeBackend.refreshSchemas()
            override fun resetSlotPresentationCaches() = this@DirectRimeBackend.resetEngineSlotPresentationCaches()
        },
    )
    @Volatile private var started = false
    // Successful configuration of the selected native slot; maintenance stop/start retains that slot.
    private var configuredEvoFamily = false
    @Volatile private var snapshot: Snapshot? = null
    private var program = ""
    private var activeUid = -1
    private var flags = CapabilityFlags.DefaultFlags
    private var appliedNoLearning: Boolean? = null
    private var bindingKeys = 0
    private var bindingSelections = 0
    private var pagingMode = 1
    /** 候选栏实测的可见格数；null 表示未启用前端分页，仍按 rime 整页发布。 */
    private var candidateWindowSlots: Int? = null
    /** 前端候选窗口状态：只在 owner 上读写。 */
    private val candidateWindow = CandidateWindowController()
    /** 已接管、还在等 key-up 的翻页键。 */
    private val interceptedPageKeys = mutableSetOf<Int>()
    private var schemas = emptyList<Pair<String, String>>()
    private var optionRows = emptyList<List<String>>()
    private var optionsRevision = Long.MIN_VALUE
    override val candidateActionContext get() = CandidateActionContext(inputSession, publicationState.candidateVersion)
    override val candidateTabActionContext get() = snapshot?.let {
        CandidateTabActionContext(it.generation, it.tabsRevision)
    } ?: CandidateTabActionContext(inputSession, 0)
    private val forwardedKeys = mutableSetOf<Pair<Int, Int>>()
    private var startupError = ""
    private val inputMethodEntryCache = DirectRimeInputMethodEntryCache()
    private val publicationState = DirectRimePublicationState(
        entry(null), ::buildStatusActions, SystemClock::elapsedRealtimeNanos,
    )
    private val statusHints = DirectRimeStatusHintScheduler(
        engineScope, SystemClock::uptimeMillis, { started && it == inputSession },
        { generation ->
            val batch = publicationState.expireStatusHint(generation)
            if (batch.isNotEmpty()) events.offer(batch)
        },
    )
    @Volatile private var maintenance = false
    private val maintenanceCoordinator = DirectRimeMaintenanceCoordinator(
        object : DirectRimeMaintenanceCoordinator.Owner<Binding> {
            override val started get() = this@DirectRimeBackend.started
            override val inputSession get() = this@DirectRimeBackend.inputSession
            override fun enterMaintenance(): Pair<Long, Binding?> {
                maintenance = true
                assetPrewarmer.invalidate()
                keyGate.block()
                return synchronized(bindingLock) {
                    val previous = binding
                    val next = epoch.incrementAndGet()
                    binding = null
                    keyGate.invalidate(next)
                    next to previous
                }
            }
            override fun leaveMaintenance() { maintenance = false; keyGate.running(started) }
            override suspend fun onOwner(operation: () -> Unit) = this@DirectRimeBackend.onOwner(operation)
            override fun clearBinding(generation: Long) = this@DirectRimeBackend.clearBinding(generation)
            override fun publishMaintenanceStatus(generation: Long) {
                publicationState.clearStatusActions()
                events.offer(listOf(FcitxEvent.StatusAreaEvent(
                    FcitxEvent.StatusAreaEvent.Data(statusAreaActionsCached, inputMethodEntryCached)
                ).apply { inputSession = generation }))
            }
            override fun showUnavailable(message: String) = this@DirectRimeBackend.showUnavailable(message)
            override fun refreshSchemas() = this@DirectRimeBackend.refreshSchemas()
            override fun completeActivation() = engineOperations.completeMaintenanceActivation()
            override fun failActivation(error: Exception) = engineOperations.failMaintenanceActivation(error)
            override fun hasUsableBinding(generation: Long) = this@DirectRimeBackend.hasUsableBinding(generation)
            override fun currentBinding(generation: Long) = synchronized(bindingLock) {
                binding?.takeIf { it.generation == generation }
            }
            override fun prepareBinding(generation: Long, previous: Binding) = prepareInputSession(
                generation, previous.program, previous.flags, previous.needsRime,
            )
            override fun beginBinding(generation: Long) = begin(generation)
        },
    )
    private val interactionTargets = DirectRimeInteractionTargets(
        object : DirectRimeInteractionTargets.Owner {
            override val acceptsInput get() = this@DirectRimeBackend.acceptsInput
            override val inputSession get() = this@DirectRimeBackend.inputSession
            override val snapshot get() = this@DirectRimeBackend.snapshot
            override val candidateActionContext get() = this@DirectRimeBackend.candidateActionContext
            override val candidateTabActionContext get() = this@DirectRimeBackend.candidateTabActionContext
            override val started get() = this@DirectRimeBackend.started
            override val maintenance get() = this@DirectRimeBackend.maintenance
            override val candidateVersion get() = publicationState.candidateVersion
            override val preeditMode get() = config.preeditMode
            override val clientPreeditText get() = clientPreeditCached.toString()
            override fun rawInput(value: Snapshot) = Native.rawInput(value.generation, value.revision)
            override fun restoreClientCursor(generation: Long) {
                events.offer(listOf(FcitxEvent.ClientPreeditEvent(clientPreeditCached).apply { inputSession = generation }))
            }
            override fun moveRawCursor(target: Int) = act(9, target)?.ready == true
        },
    )
    override val acceptsInput get() = keyGate.canProcess()
    override val inputMethodEntryCached get() = publicationState.inputMethodEntryCached
    override val statusAreaActionsCached get() = publicationState.statusAreaActionsCached
    override val clientPreeditCached get() = publicationState.clientPreeditCached
    override val inputPanelCached get() = publicationState.inputPanelCached

    init {
        // Emission is independent of the native owner. A slow UI never drops commits
        // and cannot deadlock the owner by requesting a candidate page while collecting.
        CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
            while (true) for (event in events.receive()) {
                InputDiagnostics.emitting(event)
                flow.emit(event)
            }
        }
    }

    private val runtime = EngineLifecycleController(
        scope = engineScope,
        registry = registry,
        onStarting = {
            keyGate.starting()
            showUnavailable("正在准备中州韵…")
        },
        initialize = {
            // EngineLifecycleController may start this Backend more than once. Never attribute an
            // assets/config failure in this run to the prior run's external selection or guard.
            engineOperations.resetStartupState()
            try {
                startupStage("assets") { DataManager.sync() }
                startupStage("config") { config.load() }
                startupStage("engine-selection") { engineOperations.configureSelectedEngine() }
                startupStage("native") { Native.start(shared.absolutePath, config.user.absolutePath, BuildConfig.VERSION_NAME,
                    fullCheck = engineOperations.newActivation || WanxiangAdvancedFiles.needsDeploymentRepair(config.user),
                    minLogLevel = DirectRimeEngineLog.minLevel()) }
                started = true
                startupError = ""
                refreshSchemas()
                engineOperations.startupSucceeded()
            } catch (e: Exception) {
                engineOperations.startupFailed(e)
                startupError = e.message ?: "引擎启动失败"
                Timber.e(e, "Direct Rime startup failed")
                showUnavailable(startupError)
            }
        },
        onReady = {
            keyGate.running(started)
        },
        afterReady = {
            events.offer(listOf(FcitxEvent.ReadyEvent()))
            if (Build.VERSION.SDK_INT >= 34) engineScope.launch { SubtypeManager.syncWith(enabledIme()) }
        },
        onStopping = {
            invalidateInputSession()
            keyGate.stop()
        },
        finalize = {
            statusHints.clear()
            try { if (started) Native.stop() }
            finally { started = false; configuredEvoFamily = false; snapshot = null }
        },
    )

    override fun start() = runtime.start()
    override fun requestStop() {
        val shutdown = runtime.stopAsync()
        engineScope.launch {
            try { shutdown.await() }
            catch (e: Exception) { Timber.e(e, "Direct Rime shutdown failed") }
        }
    }

    // Backup/restore callers need a completed close before touching Rime's files.
    override fun stop() { runBlocking { runtime.stopAsync().await() } }

    private val shared get() = File(DataManager.dataDir, "usr/share/rime-data")
    private inline fun <T> startupStage(name: String, crossinline block: () -> T): T {
        val start = SystemClock.elapsedRealtime()
        return try { trace("rime.direct.startup.$name") { block() } }
        finally { Logx.i(LogTag.RimeLifecycle, "startup phase=$name duration_ms=${SystemClock.elapsedRealtime() - start}") }
    }
    private suspend fun <T> onOwner(block: () -> T): T = withContext(owner) { block() }
    private fun nativeTiming(values: LongArray = Native.operationTiming()): String =
        "core_us=${values[0] / 1000} read_commit_us=${values[1] / 1000} read_context_us=${values[2] / 1000} read_status_us=${values[3] / 1000} input_tabs_us=${values[4] / 1000} core_cpu_us=${if (values[5] < 0) -1 else values[5] / 1000} core_minflt=${values[6]} core_majflt=${values[7]} core_nvcsw=${values[8]} core_nivcsw=${values[9]} io_open_us=${values[10] / 1000} io_read_us=${values[11] / 1000} io_write_us=${values[12] / 1000} io_sync_us=${values[13] / 1000} io_stat_us=${values[14] / 1000} io_calls=${values[15]} input_priority=${interactivePriority.lastPriority}"
    private fun refreshSchemas() {
        schemas = Native.schemaEntries().toList().chunked(2).map { it[0] to it[1] }
        inputTypeOperations.restorePreferences(schemas.map { it.first })
    }
    /**
     * Password fields are a direct-input editor unless the user explicitly allows the input
     * method there (see [allowImeInPasswordFields]); learning, statistics and asset prewarm
     * stay excluded by [CapabilityFlag.PasswordOrSensitive] either way.
     */
    private fun allowImeInPasswordFields(): Boolean =
        AppPrefs.isInitialized() && AppPrefs.getInstance().keyboard.allowImeInPasswordFields.getValue()

    private fun passwordBlocksIme(): Boolean =
        flags.flags and CapabilityFlag.Password.flag != 0UL && !allowImeInPasswordFields()

    /**
     * Ordinary editors share one native Rime session by default; sensitive/direct-boot
     * boundaries still force a fresh isolated native session in the engine itself.
     * Tests and very early startup paths keep that production default before preferences
     * are initialized.
     */
    private fun useSingleRimeSession(): Boolean =
        !AppPrefs.isInitialized() || AppPrefs.getInstance().keyboard.useSingleRimeSession.getValue()

    private fun forwardsKeysDirectly(): Boolean = directBootMode ||
        flags.flags and CapabilityFlag.Disable.flag != 0UL || passwordBlocksIme()

    /**
     * A workspace with no schema at all never gets a Rime session, so Rime cannot answer a
     * single key. The package ships no schema and the first-run instructions promise that
     * skipping the import step still types English (see README), so forward keys to the editor
     * instead of binding a session that can only refuse them. Chinese, candidates and the
     * candidate menu stay unavailable, which is what "English only" means here.
     */
    private fun schemaAbsent(): Boolean = started && schemas.isEmpty()

    /** Whether this binding hands keys to the editor instead of feeding them to Rime. */
    private fun bypassesRime(): Boolean = forwardsKeysDirectly() || schemaAbsent()

    private fun bindingUsable(value: Snapshot): Boolean = value.ready ||
        // No Chinese schema is expected before first unlock, and a workspace with no schema
        // never creates a session at all. Direct input still needs the same generation/ticket/
        // maintenance fences, but does not need a native session.
        (value.gate == 2 && bypassesRime())

    private fun hasUsableBinding(generation: Long): Boolean =
        snapshot?.let { it.generation == generation && bindingUsable(it) } == true

    private fun begin(generation: Long) {
        if (!started || generation != inputSession) return
        val request = binding?.takeIf { it.generation == generation }
        if (request?.needsRime == false) { clearBinding(generation); return }
        if (request == null) prepareInputSession(generation, program, flags, true)
        val target = binding?.takeIf { it.generation == generation } ?: return
        program = target.program
        flags = target.flags
        val startedAt = SystemClock.elapsedRealtime()
        val noLearning = directBootMode || flags.flags and CapabilityFlag.PasswordOrSensitive.flag != 0UL
        // Native binding restores Rime's schema/options and can do synchronous I/O.
        // Keep it and the first status read at interactive priority, including failure paths.
        val details = interactivePriority.run {
            val before = Native.sessionStats()
            val beginAt = SystemClock.elapsedRealtimeNanos()
            val result = Native.beginInput(generation, program, noLearning, useSingleRimeSession())
            val beginDone = SystemClock.elapsedRealtimeNanos()
            val beginTiming = if (BuildConfig.INPUT_DIAGNOSTICS) Native.operationTiming() else null
            // Rime already applies saved options, schema resets and its schema-selection
            // policy. Replaying an earlier editor's snapshot would override that result.
            if (result.ready) appliedNoLearning = noLearning
            val publishAt = SystemClock.elapsedRealtimeNanos()
            publish(result)
            bindingKeys = 0
            bindingSelections = 0
            val usable = bindingUsable(result)
            keyGate.resolve(generation, usable)
            val publishDone = SystemClock.elapsedRealtimeNanos()
            val after = Native.sessionStats()
            // A few clocks/counters per binding remain enabled in ordinary builds. Per-key
            // CPU/fault/I/O instrumentation is still restricted to INPUT_DIAGNOSTICS builds.
            "ready=${result.ready} usable=$usable direct=${forwardsKeysDirectly()} no_schema=${schemaAbsent()} no_learning=$noLearning" +
                " created=${after[0] - before[0]} reused=${after[1] - before[1]}" +
                " native_begin_us=${(beginDone - beginAt) / 1000}" +
                " publish_us=${(publishDone - publishAt) / 1000}" +
                if (beginTiming != null) " ${nativeTiming(beginTiming)}" else ""
        }
        Logx.i(LogTag.RimeLifecycle, "bind generation=$generation duration_ms=${SystemClock.elapsedRealtime() - startedAt} $details")
    }
    override suspend fun startInputSession(generation: Long, program: String) = onOwner {
        if (generation != inputSession) return@onOwner
        if (binding?.generation != generation) prepareInputSession(generation, program, flags, true)
        if (hasUsableBinding(generation) && binding?.needsRime == true) {
            keyGate.resolve(generation, true)
            return@onOwner
        }
        forwardedKeys.clear()
        begin(generation)
    }
    private fun clearBinding(generation: Long) {
        assetPrewarmer.invalidate()
        snapshot?.let { if (started) Native.end(it.generation) }
        snapshot = null
        appliedNoLearning = null
        forwardedKeys.clear()
        statusHints.clear()
        val batch = publicationState.clearBinding(generation)
        keyGate.resolve(generation, false)
        events.offer(batch)
        Logx.i(LogTag.RimeLifecycle, "binding_inactive generation=$generation native_create=false")
    }
    private fun act(action: Int, index: Int = 0, value: String = "", forceCandidates: Boolean = false,
                    statisticsSource: InputStatisticsSource? = null): Snapshot? {
        val previous = snapshot ?: return null
        if (!started || maintenance || previous.generation != inputSession) return null
        val collectStatistics = shouldCollectStatistics(statisticsSource, previous)
        val wallTime = if (collectStatistics) System.currentTimeMillis() else 0L
        val monotonicTime = if (collectStatistics) SystemClock.elapsedRealtime() else 0L
        return interactivePriority.run {
            Native.action(previous.generation, previous.revision, action, index, value, collectStatistics).also {
                val statistics = if (collectStatistics) statisticsFromResult(statisticsSource!!, previous, it, wallTime, monotonicTime) else null
                publish(it, forceCandidates = forceCandidates, statistics = statistics)
            }
        }
    }

    private fun shouldCollectStatistics(source: InputStatisticsSource?, previous: Snapshot?): Boolean {
        if (source == null || previous == null || !previous.ready || directBootMode || forwardsKeysDirectly() ||
            source.generation != inputSession || previous.generation != inputSession ||
            flags.flags and CapabilityFlag.PasswordOrSensitive.flag != 0UL) return false
        return try { source.stillEnabled() } catch (_: Exception) { false }
    }

    private fun statisticsFromResult(source: InputStatisticsSource, previous: Snapshot, result: Snapshot,
                                     wallTime: Long, monotonicTime: Long): InputOperationStatistics? {
        if (result.rawInputLength < 0) return null
        return InputOperationStatistics(source.epoch, previous.schema, previous.schemaName,
            result.rawInputLength + 1, result.inputWasCommand, result.preedit.isNotEmpty(), wallTime, monotonicTime)
    }
    private fun publish(value: Snapshot, release: Boolean = false, forceCandidates: Boolean = false,
                        statistics: InputOperationStatistics? = null, statisticsKey: Int? = null,
                        window: CandidateWindowController.Window? = null, windowHighlight: Int? = null) {
        if (value.generation != inputSession || value.gate == 3) return
        val previous = snapshot
        snapshot = value
        // Deliberately not bypassesRime(): an editor with no schema types through the editor but
        // still needs the panel to explain why Chinese and candidates are missing.
        val directInput = forwardsKeysDirectly()
        // Keep the new revision for subsequent selection, but avoid repacking unchanged UI arrays.
        // A handled release can invalidate lazy candidate tails even if the visible page is equal.
        if (release && value.isUnchangedRelease(previous)) return
        val newSession = publicationState.isNewSession(value.generation)
        val modeChanged = !newSession && previous?.ready == true && value.ready &&
            (previous.schema != value.schema || previous.ascii != value.ascii)
        if (modeChanged && !directInput) {
            statusHints.show(value.generation, if (previous.schema != value.schema) value.schemaName.ifEmpty { value.schema } else
                context.getString(if (value.ascii) R.string.direct_rime_ascii_mode else R.string.direct_rime_chinese_mode))
        } else if (newSession || !value.ready || value.preedit.isNotEmpty() || value.commit.isNotEmpty()) {
            statusHints.clear()
        }
        val optionsChanged = value.ready && value.optionsRevision != optionsRevision
        if (value.ready) {
            if (optionsChanged) {
                optionRows = Native.options().toList().chunked(4)
                optionsRevision = value.optionsRevision
            }
        }
        val client = DirectRimePresentation.clientPreedit(value, config.preeditMode)
        val panel = DirectRimePresentation.inputPanel(
            value,
            config.preeditMode,
            directInput,
            bindingUsable(value),
            statusHints.text,
            startupError,
            statusHints.id,
        )
        // Actions that do not carry a key (selection, option toggles, ...) restart the window at
        // the first page of whatever the engine now shows.
        val effectiveWindow = (window ?: candidateWindowSlots?.let { slots ->
            candidateWindow.setCapacity(slots)
            // rime 页内高亮槽位即窗首候选在 rime 页里的位置；窗口回到第一窗时以此为初始高亮。
            candidateWindow.onSnapshot(value.generation, pageCandidates(value), value.pageBase, !value.lastPage,
                value.highlighted.coerceAtLeast(0))
            candidateWindow.window
        })?.let(candidateWindow::presentationWindow)
        val batch = publicationState.buildBatch(
            value, previous, client, panel, entry(value), pagingMode, optionsChanged,
            forceCandidates, statistics, statisticsKey, effectiveWindow,
            windowHighlight ?: candidateWindow.highlightSlot().takeIf { effectiveWindow != null },
        )
        if (batch.isNotEmpty()) events.offer(batch)
        if (previous == null || previous.ready != value.ready || previous.schema != value.schema || previous.ascii != value.ascii) {
            assetPrewarmer.invalidate()
            requestAssetPrewarm()
        }
    }

    /** Owner only: what the page key / composition change should publish. */
    private class WindowPublish(
        val snapshot: Snapshot,
        val window: CandidateWindowController.Window?,
    )

    private fun pageCandidates(value: Snapshot): Array<CandidateWord> =
        DirectRimePresentation.candidates(value)

    /**
     * Owner only. 普通按键的窗口状态：新的组字回到第一窗；翻页键由 [interceptPageKey] 接管，
     * 不再交给 rime，所以这里没有“页变化补偿”。
     *
     * 边界上交回 rime 的翻页键只改页、不改组字：此时只能更新快照覆盖范围（供后续切片），
     * 不能把窗口钉回 0，否则末页翻「上一页」再按「下一页」会回到第一页循环。
     */
    private fun withCandidateWindow(previous: Snapshot?, result: Snapshot, release: Boolean): WindowPublish {
        val slots = candidateWindowSlots ?: return WindowPublish(result, null)
        candidateWindow.setCapacity(slots)
        if (release) return WindowPublish(result, candidateWindow.window)
        // 高亮在 rime 页内的槽位（rime 高亮候选在当前页的下标）。
        val highlightedSlot = result.highlighted.coerceAtLeast(0)
        // 边界上没接管的翻页键（窗口翻不动时交回 rime）只改页、不改组字：保持窗口不变。
        val pageOnly = previous != null && previous.ready && result.ready &&
            previous.generation == result.generation && previous.preedit == result.preedit &&
            result.commit.isEmpty() && result.page != previous.page
        val newComposition = !pageOnly && (previous == null || previous.generation != result.generation ||
            previous.preedit != result.preedit ||
            !previous.candidates.contentEquals(result.candidates))
        if (newComposition) {
            candidateWindow.onSnapshot(result.generation, pageCandidates(result), result.pageBase, !result.lastPage, highlightedSlot)
        } else if (pageOnly) {
            // rime 自己滚了一页：更新页内容与高亮槽位，但窗口起点不动。
            candidateWindow.onPage(pageCandidates(result), result.pageBase, !result.lastPage, highlightedSlot)
        }
        return WindowPublish(result, candidateWindow.window)
    }

    /** 接管候选相关按键：返回 true 表示这个按键不再交给 rime。 */
    private fun interceptCandidateKey(sym: Int, states: UInt, up: Boolean,
                                      statisticsSource: InputStatisticsSource?): Boolean {
        if (up && interceptedPageKeys.remove(sym)) return true
        if (candidateWindowSlots == null) return false
        // 只有正在组字且有候选时才接管；否则逗号句号/方向键/空格必须照常上屏或移动光标。
        // 注意：不能因 states != 0u 就放行——软键盘空格路径带了非零 states，
        // 放行会让 rime 用页内高亮（=0）选中首窗第一个，与看到的窗高亮错位。
        val value = snapshot ?: return false
        if (!value.ready || value.preedit.isEmpty() || value.candidates.isEmpty()) return false
        // 空格上屏：组字且有候选时，空格选中当前窗高亮，不交给 rime。
        if (sym == KEY_SPACE) {
            if (up) {
                interceptedPageKeys.remove(sym)
            } else {
                interceptedPageKeys.add(sym)
                commitHighlightedCandidate(statisticsSource)
            }
            return true
        }
        // 数字键选候选：前端分页后 rime 的页还停在原来的页，交给 rime 会用页内下标
        // 选中首窗同号候选。这里按当前窗候选标签（rime select_labels）匹配数字，
        // 命中即选中该候选的全局下标；未命中或仍在首窗时照旧交回 rime。
        val digitSlot = candidateDigitSlot(sym)
        if (digitSlot >= 0) {
            if (up) {
                interceptedPageKeys.remove(sym)
            } else {
                interceptedPageKeys.add(sym)
                val window = candidateWindow.window
                if (window != null) act(11, window.offset + digitSlot, statisticsSource = statisticsSource)
            }
            return true
        }
        // 方向键：窗内移动高亮，顶到窗头/窗尾翻页。
        val highlightDirection = highlightDirection(sym)
        if (highlightDirection != null) {
            if (up) {
                interceptedPageKeys.remove(sym)
            } else {
                interceptedPageKeys.add(sym)
                moveCandidateHighlight(highlightDirection)
            }
            return true
        }
        // 翻页键。
        val direction = candidateWindowDirection(sym) ?: return false
        // 边界处理：
        // - 首屏上翻时交回 rime，让 rime 把上翻键当作普通输入（走 rime 默认绑定）。
        // - 末屏下翻时吞掉，避免 rime 从末页滚回第一页造成循环。
        if (!candidateWindow.canTurn(direction)) {
            if (direction < 0) return false
            return true
        }
        if (up) {
            interceptedPageKeys.remove(sym)
        } else {
            interceptedPageKeys.add(sym)
            advanceCandidateWindow(direction)
        }
        return true
    }

    private fun highlightDirection(sym: Int): Int? = when (sym) {
        KEY_LEFT, KEY_UP -> -1
        KEY_RIGHT, KEY_DOWN -> 1
        else -> null
    }

    private fun candidateWindowDirection(sym: Int): Int? = when (sym) {
        KEY_COMMA, KEY_BRACKET_LEFT, KEY_MINUS, KEY_PAGE_UP -> -1
        KEY_PERIOD, KEY_BRACKET_RIGHT, KEY_EQUAL, KEY_PAGE_DOWN -> 1
        else -> null
    }

    /**
     * Owner only：数字键在当前窗内对应的槽位；-1 表示不接管。
     *
     * 只在窗口已离开 rime 当前页（offset > 0）时接管——首窗里 rime 页内下标与
     * 前端窗口一致，交回 rime 结果相同。标签取自 rime 的 select_labels（带尾空格），
     * 按 trim 后精确比较，保证「按哪个数字 = 选中该数字角标的候选」。
     */
    private fun candidateDigitSlot(sym: Int): Int {
        if (sym !in KEY_0..KEY_9) return -1
        val window = candidateWindow.window ?: return -1
        if (window.offset == 0) return -1
        val digit = (sym - KEY_0).toString()
        return window.items.indexOfFirst { it.label.trim() == digit }
    }

    /** Owner only：按可见格数换一窗，用不改组合的快照发布。 */
    private fun advanceCandidateWindow(direction: Int) {
        val value = snapshot ?: return
        if (!value.ready || value.preedit.isEmpty()) return
        val turn = candidateWindow.turn(direction) ?: return
        if (turn.needsFetch) {
            candidateWindow.onFetched(
                turn.fetchOffset,
                fetchWindowCandidates(value.generation, turn.fetchOffset, turn.fetchLimit),
            )
        }
        val window = candidateWindow.window ?: return
        publish(value, window = window, forceCandidates = true,
            windowHighlight = candidateWindow.highlightSlot())
    }

    /**
     * Owner only：方向键在窗内移动高亮；顶到窗头/窗尾时翻页。
     *
     * 翻页后高亮落到新窗对应槽位（回退落上页窗尾，前进落下页窗首）。
     * 到边界无法再动时返回 false（位置不变，由前端做「高亮闪一下」反馈）。
     */
    private fun moveCandidateHighlight(direction: Int): Boolean {
        val value = snapshot ?: return false
        if (!value.ready || value.preedit.isEmpty()) return false
        val result = candidateWindow.moveHighlight(direction)
        if (result is CandidateWindowController.MoveResult.Blocked) return false
        // 翻到新窗需要取数时，补取候选（与 advanceCandidateWindow 一致），否则窗内为空。
        val request = candidateWindow.pendingRequest()
        if (request != null) {
            candidateWindow.onFetched(
                request.fetchOffset,
                fetchWindowCandidates(value.generation, request.fetchOffset, request.fetchLimit),
            )
        }
        val window = candidateWindow.window ?: return false
        publish(value, window = window, forceCandidates = true,
            windowHighlight = candidateWindow.highlightSlot())
        return true
    }

    /**
     * Owner only：前端布局回填本窗实际显示数 N（长词时 N < 容量）。
     *
     * 下一窗起点按 N 推进，被挤到下一行的候选不会丢也不会重复。
     */
    private fun reportWindowDisplayed(n: Int) {
        val value = snapshot ?: return
        val before = candidateWindow.window?.let(candidateWindow::presentationWindow)
        candidateWindow.reportDisplayed(n)
        val after = candidateWindow.window?.let(candidateWindow::presentationWindow)
        // 第一行没放下本窗全部候选时，hasNext 会翻转（仍可继续前翻），必须通知前端，
        // 否则「下一页」看起来像没有下一页。
        if (after != null && after != before) {
            publish(value, window = after, forceCandidates = true,
                windowHighlight = candidateWindow.highlightSlot())
        }
    }

    /**
     * 空格上屏：在组字且有候选时，空格不再交给 rime，而是选中当前窗高亮的全局下标。
     *
     * rime 页和前端窗口不对齐，直接把空格交给 rime 会选中 rime 页内高亮，
     * 与用户看到的高亮候选错位；这里用全局选中（action 11）保证「上屏 = 当前高亮」。
     */
    private fun commitHighlightedCandidate(statisticsSource: InputStatisticsSource?): Boolean {
        val value = snapshot ?: return false
        if (!value.ready || value.preedit.isEmpty() || value.candidates.isEmpty()) return false
        val global = candidateWindow.highlightedGlobal()
        if (global < 0) return false
        // 空格在组字时被前端接管，不再经过 Native.key；这里必须显式传入统计来源，
        // 否则 action 不采集统计，CommitStringEvent.statistics 为空，上屏字符/词频永远不记录。
        act(11, global, statisticsSource = statisticsSource)
        return true
    }

    private fun fetchWindowCandidates(generation: Long, offset: Int, limit: Int): Array<CandidateWord> =
        Native.candidates(generation, offset, limit).toList().chunked(2)
            .mapIndexed { index, word ->
                // 标签要和快照一致（原生回退是 (i+1)%10 + 空格）：空标签会让候选项窄一点，
                // 同一批候选在“快照窗口 / 取数窗口”里能放下的个数就会不一样。
                CandidateWord("${(index + 1) % 10} ", word[0], word[1])
            }
            .toTypedArray()

    private companion object {
        const val KEY_0 = 0x30
        const val KEY_9 = 0x39
        const val KEY_COMMA = 0x2c
        const val KEY_PERIOD = 0x2e
        const val KEY_SPACE = 0x20
        const val KEY_MINUS = 0x2d
        const val KEY_EQUAL = 0x3d
        const val KEY_BRACKET_LEFT = 0x5b
        const val KEY_BRACKET_RIGHT = 0x5d
        const val KEY_LEFT = 0xff51
        const val KEY_UP = 0xff52
        const val KEY_RIGHT = 0xff53
        const val KEY_DOWN = 0xff54
        const val KEY_PAGE_UP = 0xff55
        const val KEY_PAGE_DOWN = 0xff56
    }

    private fun requestAssetPrewarm() {
        if (directBootMode) return
        assetPrewarmer.request {
            val value = snapshot
            if (!started || maintenance || value?.ready != true || value.generation != inputSession ||
                value.ascii || value.preedit.isNotEmpty() || forwardsKeysDirectly() ||
                flags.flags and CapabilityFlag.PasswordOrSensitive.flag != 0UL) null
            else DirectRimeAssetPrewarmer.Assets(config.user, shared, Native.prewarmAssets())
        }
    }

    private fun buildStatusActions(value: Snapshot): Array<Action> = DirectRimeStatusMenu.build(
        DirectRimeStatusMenu.State(value.schema, value.schemaName, value.ascii),
        schemas,
        optionRows,
        DirectRimeStatusMenu.Labels(
            context.getString(R.string.direct_rime_ascii_mode),
            context.getString(R.string.direct_rime_chinese_mode),
            context.getString(R.string.direct_rime_ime_name),
        ),
    )

    override suspend fun statusHintPresented(hintId: Long, frameUptimeMillis: Long) {
        onOwner { statusHints.presented(hintId, frameUptimeMillis) }
    }
    private fun entry(value: Snapshot?): InputMethodEntry {
        val ascii = value?.ascii == true || bypassesRime()
        return inputMethodEntryCache.get(ascii, value?.schema.orEmpty(), value?.schemaName.orEmpty(),
            context.getString(R.string.direct_rime_ime_name))
    }
    private fun showUnavailable(message: String) {
        events.offer(publicationState.showUnavailable(message))
    }

    override suspend fun sendKey(sym: Int, states: UInt, code: Int, up: Boolean, timestamp: Int) {
        assetPrewarmer.inputStarted()
        val expected = inputSession
        // Rime can commit on a release too (for example a schema's release binding).
        // Only DOWN produces a key counter, but either half may carry commit metadata.
        val statisticsSource = currentCoroutineContext()[InputStatisticsSource]
        val diagnosticTask = if (BuildConfig.INPUT_DIAGNOSTICS)
            currentCoroutineContext()[InputDiagnostics.ServiceTask] else null
        if (maintenance) return
        val queuedAt = if (BuildConfig.INPUT_DIAGNOSTICS) SystemClock.elapsedRealtimeNanos() else 0L
        events.awaitCapacity()
        val admittedAt = if (BuildConfig.INPUT_DIAGNOSTICS) SystemClock.elapsedRealtimeNanos() else 0L
        onOwner {
            if (expected != inputSession || maintenance || !started) return@onOwner
            val ownerAt = if (BuildConfig.INPUT_DIAGNOSTICS) SystemClock.elapsedRealtimeNanos() else 0L
            val bypass = bypassesRime()
            if (!up) statusHints.clear()
            val previous = snapshot
            // 候选相关键由前端接管：一旦交给 rime，页被钉住后“上一页”就没有信号了。
            if (!bypass && interceptCandidateKey(sym, states, up, statisticsSource)) return@onOwner
            val collectStatistics = !bypass && shouldCollectStatistics(statisticsSource, previous)
            val wallTime = if (collectStatistics) System.currentTimeMillis() else 0L
            val monotonicTime = if (collectStatistics) SystemClock.elapsedRealtime() else 0L
            val result = if (bypass) null else interactivePriority.run { Native.key(expected, sym, states.toInt(), up, collectStatistics) }
            val nativeAt = if (BuildConfig.INPUT_DIAGNOSTICS) SystemClock.elapsedRealtimeNanos() else 0L
            if (result != null) {
                val statistics = if (collectStatistics) statisticsFromResult(statisticsSource!!, previous!!, result, wallTime, monotonicTime) else null
                val windowed = withCandidateWindow(previous, result, up)
                publish(windowed.snapshot, release = up, statistics = statistics,
                    statisticsKey = if (up) null else sym, window = windowed.window)
            }
            if (!up && result?.ready == true) {
                bindingKeys++
                if (BuildConfig.INPUT_DIAGNOSTICS && (bindingKeys <= 3 || nativeAt - queuedAt >= 100_000_000L))
                    Logx.i(LogTag.RimeInputTiming, "key generation=$expected ordinal=$bindingKeys service_task=${diagnosticTask?.id ?: 0} service_category=${diagnosticTask?.category ?: "none"} admission_wait_us=${(admittedAt - queuedAt) / 1000} owner_wait_us=${(ownerAt - admittedAt) / 1000} native_us=${(nativeAt - ownerAt) / 1000} publish_us=${(SystemClock.elapsedRealtimeNanos() - nativeAt) / 1000} ${nativeTiming()}")
            }
            val keyId = sym to code
            val forward = if (up) forwardedKeys.remove(keyId) else
                (bypass || (result?.ready == true && !result.handled)).also { if (it) forwardedKeys.add(keyId) }
            if (forward) {
                // Preserve hardware down/up pairing and the frontend's virtual key fallback.
                val unicode = KeySym(sym).editorUnicode
                val event = FcitxEvent.KeyEvent(FcitxEvent.KeyEvent.Data(KeySym(sym), KeyStates(states), unicode, up, timestamp))
                event.inputSession = expected
                events.offer(listOf(event))
            }
        }
    }
    override suspend fun sendKey(c: Char, states: UInt, code: Int, up: Boolean, timestamp: Int) =
        sendKey(KeyCodec.fromUnicode(c.code), states, code, up, timestamp)
    override suspend fun sendKey(key: String, states: UInt, code: Int, up: Boolean, timestamp: Int) {
        val parsed = Key.parse(key)
        sendKey(parsed.sym, states or parsed.states.toUInt(), code, up, timestamp)
    }
    override suspend fun sendKey(sym: KeySym, states: KeyStates, code: Int, up: Boolean, timestamp: Int) = sendKey(sym.sym, states.states, code, up, timestamp)
    private suspend fun performAction(
        action: Int,
        index: Int,
        candidateContext: CandidateActionContext? = null,
        tabContext: CandidateTabActionContext? = null,
        /** Resolved on the owner only after the target was revalidated; null rejects the action. */
        value: (() -> String?)? = null,
    ): Snapshot? {
        val expected = snapshot ?: return null
        val statisticsSource = if (action == 1 || action == 11) currentCoroutineContext()[InputStatisticsSource] else null
        val diagnosticTask = if (BuildConfig.INPUT_DIAGNOSTICS)
            currentCoroutineContext()[InputDiagnostics.ServiceTask] else null
        if (!interactionTargets.admitsAction(expected, candidateContext, tabContext)) return null
        val queuedAt = if (BuildConfig.INPUT_DIAGNOSTICS) SystemClock.elapsedRealtimeNanos() else 0L
        events.awaitCapacity()
        val admittedAt = if (BuildConfig.INPUT_DIAGNOSTICS) SystemClock.elapsedRealtimeNanos() else 0L
        return onOwner {
            if (!interactionTargets.actionStillCurrent(expected, candidateContext, tabContext)) {
                if (action == 1 || action == 11)
                    Logx.i(LogTag.RimeInputTiming, "select_rejected generation=${expected.generation} service_task=${diagnosticTask?.id ?: 0} reason=stale_snapshot")
                null
            } else {
                val argument = if (value == null) "" else value() ?: return@onOwner null
                val ownerAt = if (BuildConfig.INPUT_DIAGNOSTICS) SystemClock.elapsedRealtimeNanos() else 0L
                val result = act(action, index, argument, statisticsSource = statisticsSource)
                if (action == 1 || action == 11) {
                    bindingSelections++
                    if (BuildConfig.INPUT_DIAGNOSTICS && (bindingSelections <= 2 || SystemClock.elapsedRealtimeNanos() - ownerAt >= 100_000_000L))
                        Logx.i(LogTag.RimeInputTiming, "select generation=${expected.generation} ordinal=$bindingSelections service_task=${diagnosticTask?.id ?: 0} service_category=${diagnosticTask?.category ?: "none"} admission_wait_us=${(admittedAt - queuedAt) / 1000} owner_wait_us=${(ownerAt - admittedAt) / 1000} native_publish_us=${(SystemClock.elapsedRealtimeNanos() - ownerAt) / 1000} ${nativeTiming()}")
                }
                result
            }
        }
    }
    override suspend fun select(idx: Int) = idx >= 0 && performAction(if (pagingMode == 0) 11 else 1, idx)?.ready == true
    override suspend fun selectGlobal(idx: Int) = idx >= 0 && performAction(11, idx)?.ready == true
    override suspend fun selectCandidateIfCurrent(idx: Int, global: Boolean, expected: CandidateActionContext) =
        idx >= 0 && performAction(if (global) 11 else 1, idx, expected)?.ready == true
    override suspend fun isEmpty() = onOwner { snapshot?.preedit.isNullOrEmpty() }
    override suspend fun reset() { onOwner { act(0) } }
    override suspend fun moveCursor(position: Int) { onOwner { interactionTargets.moveCursor(position, inputSession, null) } }
    override suspend fun moveCursorIfCurrent(position: Int, expectedSession: Long, expectedPreedit: String) =
        onOwner { interactionTargets.moveCursor(position, expectedSession, expectedPreedit) }
    override suspend fun getCandidates(offset: Int, limit: Int): Array<CandidateWord> {
        val expected = snapshot ?: return emptyArray()
        // Snapshot revisions also advance on unhandled key-up. Only cancel a
        // page when a candidate invalidation was actually published, otherwise
        // Paging would lose its load without receiving a replacement refresh.
        val expectedVersion = publicationState.candidateVersion
        val selectionContext = CandidateActionContext(expected.generation, expectedVersion)
        val count = limit.coerceIn(1, 256)
        if (offset < 0 || offset > Int.MAX_VALUE - count) return emptyArray()
        return readCandidatePage(offset, count) { start, size ->
            onOwner {
                if (!interactionTargets.candidatePageStillCurrent(expected, expectedVersion)) return@onOwner null
                trace("rime.direct.candidate_batch") {
                    Native.candidates(expected.generation, start, size).toList().chunked(2)
                        .mapIndexed { index, word ->
                            CandidateWord("", word[0], word[1]).apply {
                                selectionTarget = CandidateSelectionTarget(selectionContext, start + index, global = true)
                            }
                        }
                }
            }
        }.toTypedArray()
    }
    override suspend fun getCandidateActions(idx: Int): Array<CandidateAction> {
        val sequence = if (idx < 0) emptyList<CandidateAction>() else onOwner {
            DirectRimeCandidateSequence.actions(sequenceKeys(), configuredEvoFamily)
        }
        // EVO auto_delete already deletes this selected candidate's automatic learning.
        val forget = if (sequence.any { it.id == DirectRimeCandidateSequence.Operation.AutoDelete.id })
            emptyList() else listOf(DirectRimeCandidateSequence.forgetAction)
        return (forget + sequence).toTypedArray()
    }
    override suspend fun triggerCandidateAction(idx: Int, actionIdx: Int) { candidateAction(idx, actionIdx, false, null) }
    override suspend fun triggerGlobalCandidateAction(idx: Int, actionIdx: Int) { candidateAction(idx, actionIdx, true, null) }
    override suspend fun triggerCandidateActionIfCurrent(
        idx: Int, actionIdx: Int, global: Boolean, expected: CandidateActionContext
    ): Boolean = candidateAction(idx, actionIdx, global, expected)

    private suspend fun candidateAction(
        idx: Int, actionIdx: Int, global: Boolean, expected: CandidateActionContext?
    ): Boolean {
        if (actionIdx == DirectRimeCandidateSequence.FORGET_ID) {
            // The guarded entry point rejects a negative target before touching JNI; the legacy
            // entry points still reach native, where delete_candidate(_on_current_page) validates it.
            if (expected != null && idx < 0) return false
            return performAction(if (global) 12 else 5, idx, expected)?.ready == true
        }
        if (idx < 0) return false
        if (DirectRimeCandidateSequence.operation(actionIdx) == null) return false
        // The schema's key is read on the owner after admission, so a stale target never reaches JNI.
        return performAction(if (global) 15 else 14, idx, expected, value = {
            DirectRimeCandidateSequence.keyArgument(sequenceKeys(), actionIdx, configuredEvoFamily)
        })?.ready == true
    }

    /** Owner only. Native validates Wanxiang Lua or the configured EVO editor's declared bindings. */
    private fun sequenceKeys(): Array<String> {
        val value = snapshot
        if (!started || maintenance || value?.ready != true || value.generation != inputSession ||
            (!configuredEvoFamily && !DirectRimeCandidateSequence.isWanxiangSchema(value.schema))) return emptyArray()
        return try {
            DirectRimeCandidateSequence.resolveKeys(Native.sequenceKeys(configuredEvoFamily), configuredEvoFamily)
        } catch (e: Exception) {
            Timber.w(e, "Cannot read manual candidate ordering keys")
            emptyArray()
        }
    }

    override suspend fun activateSchemaActionIfCurrent(id: Int, expectedInputSession: Long): Boolean = onOwner {
        val index = DirectRimeStatusMenu.schemaIndex(id, schemas.size)
        if (inputSession != expectedInputSession || index == null) false
        else {
            demandSessionForAction()
            act(3, value = schemas[index].first)?.ready == true
        }
    }
    override suspend fun setCandidatePagingMode(mode: Int) { onOwner { pagingMode = mode; refreshPresentation(forceCandidates = true) } }
    override suspend fun setCandidateWindowSlots(slots: Int?) {
        onOwner {
            val next = slots?.coerceIn(1, 64)
            if (next == candidateWindowSlots) return@onOwner
            candidateWindowSlots = next
            if (next != null) resizeCurrentWindow(next)
        }
    }

    /** 前端布局回填本窗实际显示数 N（长词时 N < 容量）。 */
    override suspend fun reportCandidateWindowDisplayed(n: Int) {
        onOwner { reportWindowDisplayed(n) }
    }

    /**
     * Owner only：容量变化后立即按新容量重排当前第一窗。
     *
     * 组字过程中每一键都会换一批候选，但“能放下几个”要等布局量完才知道；如果只把新容量留给
     * 下一次按键，当前这一屏就会停在旧窗口（例如上一页只放得下 4 个，新一页能放 6 个却仍显示 4）。
     */
    private fun resizeCurrentWindow(slots: Int) {
        val value = snapshot ?: return
        if (!value.ready || value.preedit.isEmpty() || value.candidates.isEmpty()) return
        val window = candidateWindow.window ?: return
        if (window.offset != 0) return
        candidateWindow.setCapacity(slots)
        val resized = candidateWindow.window ?: return
        if (resized.items.size == window.items.size) return
        publish(value, window = resized, forceCandidates = true,
            windowHighlight = candidateWindow.highlightSlot())
    }
    private fun refreshPresentation(forceCandidates: Boolean = false) {
        // Read fresh output; never move raw input or replay a commit-bearing cached snapshot.
        act(13, forceCandidates = forceCandidates)
    }
    override suspend fun offsetCandidatePage(delta: Int) {
        onOwner {
            // 前端按可见格数分页时，浮层候选窗的翻页箭头必须和按键翻页走同一个窗口状态机，
            // 否则它只会去翻 rime 的页（见不到被换行裁掉的窗尾候选）。
            if (candidateWindowSlots != null && delta != 0) {
                repeat(kotlin.math.abs(delta).coerceAtMost(100)) {
                    advanceCandidateWindow(if (delta > 0) 1 else -1)
                }
            } else {
                repeat(kotlin.math.abs(delta).coerceAtMost(100)) { act(2, delta) }
            }
        }
    }
    override suspend fun triggerCandidateListTabAction(id: Int) { performAction(if (id == -1) 7 else 4, id) }
    override suspend fun triggerCandidateListTabActionIfCurrent(target: CandidateTabActionTarget): Boolean =
        target.id >= -1 &&
            performAction(if (target.id == -1) 7 else 4, target.id, tabContext = target.context)?.ready == true

    override suspend fun availableIme() = arrayOf(inputMethodEntryCached)
    override suspend fun enabledIme() = availableIme()
    override suspend fun setEnabledIme(array: Array<String>) { require(array.contentEquals(arrayOf("rime"))) }
    override suspend fun currentIme() = inputMethodEntryCached
    private fun demandSessionForAction() {
        if (binding?.generation == inputSession && binding?.needsRime == false && requireInputSession(inputSession))
            begin(inputSession)
    }
    override suspend fun toggleIme() { onOwner { demandSessionForAction(); act(6) } }
    override suspend fun activateIme(ime: String) {
        // Android can bind its manifest/default subtype before syncWith replaces it.
        // This edition has one IM; a stale keyboard-us subtype must not crash the service.
        if (ime != "rime") Timber.d("Ignoring an unavailable input method subtype")
    }
    override suspend fun enumerateIme(forward: Boolean) = toggleIme()
    override suspend fun activate(uid: Int, pkgName: String) { onOwner { activeUid = uid; program = pkgName } }
    override suspend fun deactivate(uid: Int) { onOwner { if (uid == activeUid) {
        synchronized(bindingLock) { binding = null }
        clearBinding(inputSession)
        activeUid = -1
    } } }
    override suspend fun focus(focus: Boolean) { onOwner {
        if (!focus) {
            val generation = inputSession
            synchronized(bindingLock) { if (binding?.generation == generation) binding = null }
            clearBinding(generation)
        } else if (!hasUsableBinding(inputSession)) {
            // A focus/show callback must not override an explicitly inactive
            // binding. Actual keys and schema/mode actions promote it first.
            if (binding?.generation == inputSession && binding?.needsRime == false) return@onOwner
            if (binding?.generation == inputSession && binding?.needsRime == true) begin(inputSession)
            else {
                val generation = invalidateInputSession()
                prepareInputSession(generation, program, flags, true)
                begin(generation)
            }
        }
    } }
    override suspend fun focusOutIn() = reset()
    override suspend fun setCapFlags(flags: CapabilityFlags) { onOwner {
        this.flags = flags
        val noLearning = directBootMode || flags.flags and CapabilityFlag.PasswordOrSensitive.flag != 0UL
        if (noLearning) assetPrewarmer.invalidate()
        if (snapshot?.ready == true && appliedNoLearning != noLearning) {
            if (act(8, if (noLearning) 1 else 0, "_no_learning")?.ready == true) appliedNoLearning = noLearning
        }
    } }
    override suspend fun statusArea() = statusAreaActionsCached
    override suspend fun activateAction(id: Int) {
        when {
            id == DirectRimeStatusMenu.DEPLOY_ID -> redeploy()
            id == DirectRimeStatusMenu.SYNC_ID -> synchronize()
            else -> onOwner {
                demandSessionForAction()
                when (val command = DirectRimeStatusMenu.resolveOwnerCommand(id, schemas, optionRows)) {
                    DirectRimeStatusMenu.OwnerCommand.ToggleMode -> act(6)
                    is DirectRimeStatusMenu.OwnerCommand.SelectSchema -> act(3, value = command.schema)
                    is DirectRimeStatusMenu.OwnerCommand.SetOptions -> command.changes.forEach { change ->
                        act(8, if (change.enabled) 1 else 0, change.name)
                    }
                    null -> Unit
                }
            }
        }
    }

    override suspend fun setRimeOption(name: String, enabled: Boolean): Boolean = onOwner {
        demandSessionForAction()
        act(8, if (enabled) 1 else 0, name)?.ready == true
    }

    private suspend fun maintain(refreshAfterOperation: Boolean = true, operation: () -> Unit) =
        maintenanceCoordinator.run(refreshAfterOperation, operation)
    private suspend fun redeploy() = maintain {
        if (started) check(Native.deploy()) { "部署失败，请检查方案文件后重新部署" }
        else restartNative()
    }
    private suspend fun synchronize() = maintain { check(Native.sync()) { "用户词典同步失败" } }

    /**
     * Apply the selection already committed by [RimeEngineRepository] without restarting Android.
     *
     * Native owns one stopped/started slot per engine identity. Keeping the previous slot stopped
     * until the target has completed its full deployment makes a recoverable load failure an
     * ordinary in-process rollback; the persisted activation guard still handles a native crash or
     * watchdog timeout on the next process start.
     */
    private suspend fun switchEngineVariant() = withContext(NonCancellable) {
        maintain(refreshAfterOperation = false, operation = engineOperations::switchVariantOnOwner)
    }

    /** Native option revisions are local to an Engine slot and can collide across identities. */
    private fun resetEngineSlotPresentationCaches() {
        optionRows = emptyList()
        optionsRevision = Long.MIN_VALUE
        inputMethodEntryCache.clear()
        publicationState.clearStatusActions()
    }
    private fun stopNativeForRestart() = engineOperations.stopForRestart()
    private fun restartNative() = engineOperations.restart()

    override fun setLogRule(verbose: Boolean) {}
    override fun translate(str: String, domain: String) = str
    override fun getAddonReverseDependencies(addon: String) = emptyList<Pair<String, FcitxAPI.AddonDep>>()
    override suspend fun save() {
        // An unavailable engine must not prevent exporting existing user files.
        // When running, sync destroys native sessions and needs the maintenance gate.
        if (onOwner { started }) synchronize()
    }
    override suspend fun userDataSyncDirectory(): String? = onOwner {
        if (started && !directBootMode) Native.syncDir() else null
    }
    override suspend fun synchronizeUserDataAndGetDirectory(): String {
        var syncDirectory: String? = null
        maintain {
            check(started && !directBootMode) { "Rime engine is unavailable" }
            check(Native.sync()) { "用户词典同步失败" }
            syncDirectory = Native.syncDir()
        }
        return checkNotNull(syncDirectory)
    }
    override suspend fun saveNonRimeState() {}
    override suspend fun reloadConfig() = maintain {
        config.load()
        if (!directBootMode) {
            engineRepository.activeExternalProfile()?.let { bound ->
                config.requireExternalEngineProfile(bound)
                if (config.current != bound) config.switch(bound)
            }
        }
        restartNative()
    }
    override suspend fun getGlobalConfig() = getImConfig("rime")
    override suspend fun setGlobalConfig(config: RawConfig) = setImConfig("rime", config)
    override suspend fun getAddonConfig(addon: String) = getImConfig(addon)
    override suspend fun setAddonConfig(addon: String, config: RawConfig) = setImConfig(addon, config)
    override suspend fun getImConfig(key: String) = onOwner { config.describe() }
    override suspend fun setImConfig(key: String, config: RawConfig) { onOwner { this.config.setOptions(config); refreshPresentation() } }
    override suspend fun addons() = arrayOf(
        AddonInfo("rime", context.getString(R.string.direct_rime_ime_name),
            context.getString(R.string.rime_settings), AddonCategory.InputMethod, true, true, true, false)
    )
    override suspend fun setAddonState(name: Array<String>, state: BooleanArray) { require(state.all { it }) { "Rime 引擎不可关闭" } }
    override suspend fun getAddonSubConfig(addon: String, path: String): RawConfig {
        if (path.startsWith("input-types/")) return onOwner { inputTypeOperations.read(path.removePrefix("input-types/")) }
        if (path.startsWith("wanxiang-settings/")) {
            val file = path.removePrefix("wanxiang-settings/")
            return onOwner {
                org.fcitx.fcitx5.android.daemon.FcitxDaemon.requireUserDataAvailable()
                require(WanxiangAdvancedFiles.source(file))
                config.requireUpdateTarget(config.current, config.user.canonicalPath)
                val snapshot = kotlinx.serialization.json.Json.encodeToString(WanxiangAdvancedFiles.snapshot(config.user, file, shared))
                RawConfig(arrayOf(RawConfig("Snapshot", snapshot)))
            }
        }
        return onOwner { when(path) {
            "profile-manager" -> config.directoryState()
            "schema-selector" -> RawConfig(arrayOf(RawConfig("Items", if (started) Native.schemaSelection() else "")))
            // The schema a new session would use; settings pages must read the scheme files
            // belonging to it instead of assuming the fixed Wanxiang file names.
            "current-schema" -> RawConfig(arrayOf(RawConfig("Schema", if (started) Native.currentSchema() else "")))
            else -> RawConfig()
        } }
    }
    override suspend fun setAddonSubConfig(addon: String, path: String, config: RawConfig) {
        when(path) {
            "input-type" -> {
                val request = currentCoroutineContext()
                onOwner { inputTypeOperations.select(config) { request.ensureActive() } }
            }
            "engine-variant-switch" -> switchEngineVariant()
            "wanxiang-settings-repair" -> withContext(NonCancellable) { maintain {
                org.fcitx.fcitx5.android.daemon.FcitxDaemon.requireUserDataAvailable()
                this@DirectRimeBackend.config.requireUpdateTarget(config.findByName("Profile")!!.value, config.findByName("Path")!!.value)
                restartNative()
            } }
            "wanxiang-settings-save" -> withContext(NonCancellable) { maintain {
                org.fcitx.fcitx5.android.daemon.FcitxDaemon.requireUserDataAvailable()
                val plan = DirectRimeMaintenanceFiles.prepareSettings(
                    context,
                    this@DirectRimeBackend.config,
                    config,
                )
                RimeProfileUpdateInstaller.install(plan, ::stopNativeForRestart, ::restartNative)
            } }
            "rime-custom-update" -> withContext(NonCancellable) { maintain {
                org.fcitx.fcitx5.android.daemon.FcitxDaemon.requireUserDataAvailable()
                DirectRimeMaintenanceFiles.prepareCustomUpdate(
                    context,
                    this@DirectRimeBackend.config,
                    config,
                )?.let { RimeProfileUpdateInstaller.install(it, ::stopNativeForRestart, ::restartNative) }
            } }
            "wanxiang-update" -> withContext(NonCancellable) { maintain {
                org.fcitx.fcitx5.android.daemon.FcitxDaemon.requireUserDataAvailable()
                DirectRimeMaintenanceFiles.prepareWanxiangUpdate(
                    context,
                    this@DirectRimeBackend.config,
                    config,
                )?.let { RimeProfileUpdateInstaller.install(it, ::stopNativeForRestart, ::restartNative) }
            } }
            "deploy" -> redeploy()
            "sync" -> synchronize()
            "schema-selector" -> maintain {
                val command = DirectRimeManagementCommands.schemaSelection(config)
                check(Native.selectSchemas(command.ids.toTypedArray())) { "无法保存输入方案选择" }
                check(Native.deploy()) { "部署失败，请检查方案文件" }
            }
            "profile-manager" -> maintain {
                require(!directBootMode) { "首次解锁前不能管理 Rime 工作目录" }
                val command = DirectRimeManagementCommands.profileManager(config)
                profileOperations.manage(command,
                    { DirectRimeManagementCommands.externalPath(config) },
                    { DirectRimeManagementCommands.newName(config) })
            }
            "import-profile" -> maintain {
                require(!directBootMode) { "首次解锁前不能导入 Rime 工作目录" }
                engineRepository.requireProfileMutationIdle()
                engineRepository.requireBuiltinForProfileSwitch()
                val command = DirectRimeManagementCommands.importProfile(config)
                val destinationPath = command.destinationPath
                val parent = if (destinationPath.isBlank()) {
                    this.config.dataRoot.canonicalFile
                } else {
                    File(destinationPath).canonicalFile
                }
                val profiles = this.config.directoryState().findByName("Profiles")?.value
                    .orEmpty().lineSequence().filter(String::isNotBlank).toSet()
                val transaction = RimeProfileImportTransaction.prepare(
                    command.archivePath,
                    File(context.cacheDir, "rime-import"),
                    parent,
                    profiles,
                )
                profileOperations.installImported(transaction)
            }
        }
    }
}
