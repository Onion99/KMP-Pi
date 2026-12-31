package dev.pik.coding.modes.interactive.loop

import dev.pik.agent.AgentEvent
import dev.pik.ai.stream.AssistantMessageEvent
import dev.pik.ai.util.PikLock
import dev.pik.ai.util.createPikLock
import dev.pik.coding.extensions.ExtensionUiContext
import dev.pik.coding.extensions.ExtensionUiNotifyLevel
import dev.pik.coding.loop.DirectiveMode
import dev.pik.coding.loop.LoopEvent
import dev.pik.coding.loop.LoopLedgerStore
import dev.pik.coding.loop.LoopOrchestrator
import dev.pik.coding.loop.LoopPlan
import dev.pik.coding.loop.LoopPlanLoader
import dev.pik.coding.loop.LoopRoleStore
import dev.pik.coding.loop.LoopRunHandle
import dev.pik.coding.loop.LoopRunSnapshot
import dev.pik.coding.loop.LoopRunStatus
import dev.pik.coding.loop.LoopRuntimeHost
import dev.pik.coding.loop.LoopSessionDebugFormatter
import dev.pik.coding.loop.LoopStartOptions
import dev.pik.coding.loop.LoopStepSessionDebugSnapshot
import dev.pik.coding.loop.StepExecutionRecord
import dev.pik.coding.runtime.AgentSession
import dev.pik.coding.runtime.AgentSessionEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.Volatile

private const val MAX_EXPANDED_LOOP_STEPS: Int = 3
private const val MAX_FOLDED_TRACK_STEPS: Int = 24
private const val MAX_LIVE_TEXT_CHARS: Int = 8_000
private const val MAX_LIVE_THINKING_CHARS: Int = 2_000
private const val MAX_LIVE_TOOLS_PER_STEP: Int = 24
private const val MAX_COMPLETED_TEXT_TAIL_CHARS: Int = 1_200
private const val MAX_RECENT_DEBUG_SNAPSHOTS: Int = 32

/**
 * Bridges [LoopOrchestrator] with [dev.pik.coding.modes.interactive.InteractiveMode]:
 * - Borrows host session infrastructure via [LoopRuntimeHost.fromExistingSession] (zero cold start)
 * - Tracks per-lane focus (`null` = `0: Overview`, or a specific `trackId`)
 * - Maintains sliding window folding (`MAX_EXPANDED_LOOP_STEPS = 3`) to prevent OOM on long runs
 * - Routes `/loop` slash commands, keyboard shortcuts (`Alt+0..9`, `Alt+P`, graduated `Esc`), and editor steering
 */
public class LoopTuiController(
    private val hostSession: AgentSession,
    private val scope: CoroutineScope,
    private val uiContextProvider: () -> ExtensionUiContext,
    private val onNotice: (message: String, isWarning: Boolean, isError: Boolean) -> Unit,
    private val onToast: (message: String) -> Unit,
    private val onStepComponentAdded: (trackId: String, stepId: String, roleId: String, iteration: Int, isStart: Boolean, record: StepExecutionRecord?) -> Unit,
    private val onRenderRequested: () -> Unit,
) {
    @Volatile
    private var activeHandle: LoopRunHandle? = null

    @Volatile
    private var collectorJob: Job? = null

    @Volatile
    private var focusedTrackId: String? = null // null == Overview (0)

    @Volatile
    private var lastSnapshot: LoopRunSnapshot? = null

    @Volatile
    private var escPauseArmed: Boolean = false

    private val trackViewLock: PikLock = createPikLock()
    private val trackBuffers = LinkedHashMap<String, TrackViewBuffer>()
    private val recentDebugBuffer = ArrayDeque<LoopStepSessionDebugSnapshot>()

    @Volatile
    private var recentDebugSnapshotList: List<LoopStepSessionDebugSnapshot> = emptyList()

    public val laneBarComponent: LoopLaneBarComponent = LoopLaneBarComponent(
        snapshotProvider = { lastSnapshot },
        focusedTrackProvider = { focusedTrackId },
        debugEnabledProvider = { isDebugSessionParamsEnabled() },
    )

    public val overviewComponent: LoopOverviewComponent = LoopOverviewComponent(
        snapshotProvider = { lastSnapshot },
        debugEnabledProvider = { isDebugSessionParamsEnabled() },
        recentDebugSnapshotsProvider = { recentDebugSnapshotList },
    )

    public val trackViewportComponent: LoopTrackViewportComponent = LoopTrackViewportComponent(
        snapshotProvider = { lastSnapshot },
        focusedTrackProvider = { focusedTrackId },
        trackViewProvider = { tid -> trackViewSnapshot(tid) },
    )

    public val activeViewportComponent: LoopActiveViewportComponent = LoopActiveViewportComponent(
        snapshotProvider = { lastSnapshot },
        focusedTrackProvider = { focusedTrackId },
        overviewComponent = overviewComponent,
        trackViewportComponent = trackViewportComponent,
    )

    public fun trackViewSnapshot(trackId: String): TrackViewSnapshot? = trackViewLock.withLock {
        trackBuffers[trackId]?.toSnapshot()
    }

    public fun isLoopRunningOrPaused(): Boolean {
        val h = activeHandle ?: return false
        val st = lastSnapshot?.status ?: return h.isActive
        return h.isActive || st == LoopRunStatus.RUNNING || st == LoopRunStatus.PAUSED || st == LoopRunStatus.PAUSED_CONFLICT
    }

    public fun currentSnapshot(): LoopRunSnapshot? = lastSnapshot

    public fun focusedTrack(): String? = focusedTrackId

    public fun isDebugSessionParamsEnabled(): Boolean =
        hostSession.settingsManager.getLoopDebugSessionParams()

    public fun recentDebugSnapshots(): List<LoopStepSessionDebugSnapshot> =
        recentDebugSnapshotList

    public fun onDebugSettingChanged() {
        laneBarComponent.invalidate()
        activeViewportComponent.invalidate()
        onRenderRequested()
    }

    public fun activeSessionForChrome(): AgentSession {
        val h = activeHandle ?: return hostSession
        val focus = focusedTrackId
        if (focus != null) {
            h.activeSessionForTrack(focus)?.let { return it }
        }
        val firstTrack = lastSnapshot?.tracks?.keys?.firstOrNull()
        if (firstTrack != null) {
            h.activeSessionForTrack(firstTrack)?.let { return it }
        }
        return hostSession
    }

    public fun compactHudLine(): String? {
        val snap = lastSnapshot ?: return null
        val focus = focusedTrackId ?: "overview"
        val dbg = if (isDebugSessionParamsEnabled()) " · DBG" else ""
        return "LOOP[${snap.status.name.lowercase()}] ${snap.totalSteps}st · $focus$dbg"
    }

    public fun startFromSpec(
        spec: String,
        goal: String,
        maxIterations: Int? = null,
        verifierCommand: String? = null,
        startPaused: Boolean = false,
    ): Boolean {
        if (activeHandle?.isActive == true) {
            onNotice("A loop run (${activeHandle?.runId}) is already active. Use `/loop stop` first.", true, false)
            return false
        }
        val loaded = try {
            LoopPlanLoader.resolve(
                spec = spec,
                goal = goal,
                cwd = hostSession.cwd,
                agentDir = hostSession.agentDir,
                projectTrusted = hostSession.isProjectTrusted,
                maxIterationsOverride = maxIterations,
                verifierCommandOverride = verifierCommand,
                fs = hostSession.fs,
            )
        } catch (t: Throwable) {
            onNotice("Failed to resolve loop '$spec': ${t.message}", false, true)
            return false
        }
        val started = startPlan(loaded.plan, fromProjectConfig = loaded.fromProjectConfig, startPaused = startPaused)
        if (started && (!loaded.fromProjectConfig || hostSession.isProjectTrusted)) {
            val canonicalSpec = LoopPlanLoader.canonicalTemplateSpec(
                spec = spec,
                loaded = loaded,
                cwd = hostSession.cwd,
                agentDir = hostSession.agentDir,
                fs = hostSession.fs,
            )
            if (hostSession.settingsManager.setLoopLastTemplate(canonicalSpec)) {
                runCatching { hostSession.settingsManager.saveGlobal() }
            }
        }
        return started
    }

    public fun startPlan(
        plan: LoopPlan,
        fromProjectConfig: Boolean = false,
        startPaused: Boolean = false,
    ): Boolean {
        if (activeHandle?.isActive == true) {
            onNotice("A loop run (${activeHandle?.runId}) is already active. Use `/loop stop` first.", true, false)
            return false
        }
        val host = LoopRuntimeHost.fromExistingSession(
            session = hostSession,
            uiContextProvider = uiContextProvider,
        )
        val handle = try {
            LoopOrchestrator.start(
                host = host,
                plan = plan,
                options = LoopStartOptions(
                    fromProjectConfig = fromProjectConfig,
                    startPaused = startPaused,
                    trackUiContextFactory = { tid, rid ->
                        ScopedLoopExtensionUiContext(uiContextProvider(), tid, rid)
                    },
                ),
                scope = scope,
            )
        } catch (t: Throwable) {
            onNotice("Cannot start loop: ${t.message}", false, true)
            return false
        }
        attachHandle(handle)
        onToast("Started loop '${plan.name}' (${handle.runId})")
        return true
    }

    public fun resumeRun(runId: String, startPaused: Boolean = false) {
        if (activeHandle?.isActive == true) {
            onNotice("A loop run (${activeHandle?.runId}) is already active. Use `/loop stop` first.", true, false)
            return
        }
        scope.launch {
            val host = LoopRuntimeHost.fromExistingSession(
                session = hostSession,
                uiContextProvider = uiContextProvider,
            )
            try {
                val handle = LoopOrchestrator.resume(
                    host = host,
                    runId = runId,
                    startPaused = startPaused,
                    trackUiContextFactory = { tid, rid ->
                        ScopedLoopExtensionUiContext(uiContextProvider(), tid, rid)
                    },
                    scope = scope,
                )
                attachHandle(handle)
                onToast("Resumed loop $runId")
            } catch (t: Throwable) {
                onNotice("Failed to resume loop '$runId': ${t.message}", false, true)
            }
        }
    }

    public fun focusOverview() {
        focusedTrackId = null
        laneBarComponent.invalidate()
        activeViewportComponent.invalidate()
        onRenderRequested()
    }

    public fun focusTrackByIndex(oneBasedIndex: Int): Boolean {
        val tracks = lastSnapshot?.tracks?.keys?.toList().orEmpty()
        val target = tracks.getOrNull(oneBasedIndex - 1) ?: return false
        focusedTrackId = target
        laneBarComponent.invalidate()
        activeViewportComponent.invalidate()
        onToast("Focused loop track #$oneBasedIndex ($target)")
        onRenderRequested()
        return true
    }

    public fun focusTrack(query: String): Boolean {
        if (query.equals("overview", ignoreCase = true) || query == "0") {
            focusOverview()
            return true
        }
        query.toIntOrNull()?.let { idx ->
            if (idx >= 1) return focusTrackByIndex(idx)
        }
        val tracks = lastSnapshot?.tracks ?: return false
        val match = tracks.keys.firstOrNull { it.equals(query, ignoreCase = true) }
            ?: tracks.values.firstOrNull { it.label.equals(query, ignoreCase = true) }?.trackId
            ?: return false
        focusedTrackId = match
        laneBarComponent.invalidate()
        activeViewportComponent.invalidate()
        onToast("Focused loop track '$match'")
        onRenderRequested()
        return true
    }

    public fun togglePauseResume() {
        val h = activeHandle ?: return
        val status = lastSnapshot?.status
        scope.launch {
            if (status == LoopRunStatus.PAUSED || status == LoopRunStatus.PAUSED_CONFLICT) {
                escPauseArmed = false
                h.resume()
                onToast("Loop resumed")
            } else {
                h.pause("Paused via shortcut")
                onToast("Loop paused (Alt+P or /loop continue to resume)")
            }
            onRenderRequested()
        }
    }

    /**
     * Graduated Esc handling: first Esc soft-pauses a running loop instead of immediately destroying it;
     * pressing Esc again while paused stops the loop cleanly.
     */
    public fun handleEscapeKey(): Boolean {
        val h = activeHandle ?: return false
        if (!h.isActive) return false
        val status = lastSnapshot?.status
        if (status == LoopRunStatus.PAUSED && escPauseArmed) {
            escPauseArmed = false
            scope.launch {
                h.stop("Stopped by Esc")
                onToast("Stopping loop ${h.runId}...")
                onRenderRequested()
            }
            return true
        }
        escPauseArmed = true
        scope.launch {
            h.pause("Paused by Esc (press Esc again or /loop stop to terminate)")
            onToast("Loop paused · press Esc again to stop, or Alt+P to resume")
            onRenderRequested()
        }
        return true
    }

    public fun routeEditorInput(text: String): Boolean {
        val h = activeHandle ?: return false
        if (!h.isActive) return false
        val status = lastSnapshot?.status
        val mode = if (status == LoopRunStatus.RUNNING) DirectiveMode.STEER_NOW else DirectiveMode.NEXT_STEP_NOTE
        val targetTrack = focusedTrackId
        scope.launch {
            h.injectDirective(text = text, trackId = targetTrack, mode = mode)
            val dest = targetTrack ?: "all tracks"
            val verb = if (mode == DirectiveMode.STEER_NOW) "Steered" else "Queued note for"
            onToast("$verb $dest: ${text.take(48)}")
            onRenderRequested()
        }
        return true
    }

    public fun handleSlashCommand(arg: String): Boolean {
        val trimmed = arg.trim()
        if (trimmed.isEmpty() || trimmed.equals("help", ignoreCase = true)) {
            onNotice(
                """
                Loop Mode commands:
                  /loop                             Open Role-First Loop Studio (一句话 AI 起草 + 角色/蓝图编排)
                  /loop draft <一句话描述>           Open Loop Studio and AI-draft a complete Role-mapped LoopPlan
                  /loop studio [preset|plan.json]   Open Loop Studio preloaded with a template or saved JSON plan
                  /loop roles                       List discovered reusable Role cards (.pik/agents & ~/.pik/agent/agents)
                  /loop self <goal>                 Start fresh-session self-loop (Ralph Loop)
                  /loop ring [goal]                 Start multi-role ring (planner -> coder -> reviewer)
                  /loop phased <goal>               Start nested phased self-loop ((dev* -> qa*)*)
                  /loop parallel <goal>             Start parallel dual lanes (coder* || auditor* + Mailbox)
                  /loop parallel-worktree <goal>    Start parallel dual lanes with Git Worktree + FollowTrack
                  /loop fork-join <goal>            Start parallel explorers converging to judge
                  /loop run <preset|file.json> [goal]
                  /loop resume <runId>              Resume persisted loop run from ledger.jsonl
                  /loop status                      Show live loop status, tracks & blackboard
                  /loop list                        List presets and persisted loop runs
                  /loop pause | continue | step     Pause, resume, or single-step loop execution
                  /loop steer <text> | note <text>  Steer active step or queue directive for next session
                  /loop focus <0|overview|1..9|id>  Switch viewport focus (shortcuts: Alt+0..9, Alt+P)
                  /loop debug [on|off|list|latest|N|id]  Toggle or inspect new Loop session parameters
                  /loop stop | clear                Stop active loop or clear finished loop banner
                """.trimIndent(),
                false,
                false,
            )
            return true
        }

        val parts = trimmed.split(Regex("\\s+"), limit = 2)
        val sub = parts[0].lowercase()
        val rest = parts.getOrNull(1)?.trim().orEmpty()

        when (sub) {
            "roles" -> {
                val roles = LoopRoleStore.discoverAll(
                    cwd = hostSession.cwd,
                    agentDir = hostSession.agentDir,
                    projectTrusted = hostSession.isProjectTrusted,
                    fs = hostSession.fs,
                )
                val body = buildString {
                    appendLine("Available Loop Roles (${roles.size}):")
                    for (r in roles) {
                        val perm = if (r.spec.readOnly) "RO" else "RW"
                        val model = r.spec.modelSpec ?: "default"
                        appendLine("  - ${r.spec.id} [$perm · ${r.source.name.lowercase()} · $model]: ${r.spec.description}")
                    }
                }.trimEnd()
                onNotice(body, false, false)
            }
            "self", "ralph", "ring", "phased", "parallel", "parallel-worktree", "fork-join" -> {
                val goal = rest.ifBlank { "Advance current workspace task" }
                startFromSpec(spec = sub, goal = goal)
            }
            "run" -> {
                val runParts = rest.split(Regex("\\s+"), limit = 2)
                val spec = runParts.getOrNull(0).orEmpty()
                val goal = runParts.getOrNull(1).orEmpty()
                if (spec.isBlank()) {
                    onNotice("Usage: /loop run <preset|plan.json> [goal]", true, false)
                } else {
                    startFromSpec(spec = spec, goal = goal)
                }
            }
            "resume" -> {
                if (rest.isBlank()) {
                    val h = activeHandle
                    if (h != null && h.isActive) {
                        scope.launch {
                            escPauseArmed = false
                            h.resume()
                            onToast("Loop resumed")
                            onRenderRequested()
                        }
                    } else {
                        val latest = LoopLedgerStore.listRuns(
                            cwd = hostSession.cwd,
                            fs = hostSession.fs,
                            agentDir = hostSession.agentDir,
                            sessionDir = hostSession.sessionManager.getSessionDir(),
                        ).firstOrNull()
                        if (latest != null) {
                            resumeRun(latest.runId)
                        } else {
                            onNotice("No persisted loop runs found to resume.", true, false)
                        }
                    }
                } else {
                    resumeRun(rest)
                }
            }
            "pause" -> {
                val h = activeHandle
                if (h == null || !h.isActive) {
                    onNotice("No active loop running.", true, false)
                } else {
                    scope.launch {
                        h.pause("Paused by /loop pause")
                        onToast("Loop paused")
                        onRenderRequested()
                    }
                }
            }
            "continue" -> {
                val h = activeHandle
                if (h == null || !h.isActive) {
                    onNotice("No active loop running.", true, false)
                } else {
                    scope.launch {
                        escPauseArmed = false
                        h.resume()
                        onToast("Loop resumed")
                        onRenderRequested()
                    }
                }
            }
            "step", "step-once" -> {
                val h = activeHandle
                if (h == null || !h.isActive) {
                    onNotice("No active loop running.", true, false)
                } else {
                    val track = rest.takeIf { it.isNotBlank() } ?: focusedTrackId
                    scope.launch {
                        h.stepOnce(track)
                        onToast("Granted single step for ${track ?: "next ready track"}")
                        onRenderRequested()
                    }
                }
            }
            "steer", "note" -> {
                val h = activeHandle
                if (h == null || !h.isActive) {
                    onNotice("No active loop running.", true, false)
                } else if (rest.isBlank()) {
                    onNotice("Usage: /loop $sub <message>", true, false)
                } else {
                    val mode = if (sub == "steer") DirectiveMode.STEER_NOW else DirectiveMode.NEXT_STEP_NOTE
                    scope.launch {
                        h.injectDirective(rest, trackId = focusedTrackId, mode = mode)
                        onToast("Sent $sub to ${focusedTrackId ?: "active track"}")
                        onRenderRequested()
                    }
                }
            }
            "focus" -> {
                if (rest.isBlank() || !focusTrack(rest)) {
                    onNotice("Usage: /loop focus <0|overview|1..9|trackId>", true, false)
                }
            }
            "debug" -> handleDebugSubcommand(rest)
            "stop" -> {
                val h = activeHandle
                if (h == null || !h.isActive) {
                    onNotice("No active loop running.", true, false)
                } else {
                    scope.launch {
                        h.stop("Stopped by /loop stop")
                        onToast("Stopped loop ${h.runId}")
                        onRenderRequested()
                    }
                }
            }
            "clear" -> {
                if (activeHandle?.isActive == true) {
                    onNotice("Stop the active loop first with `/loop stop`.", true, false)
                } else {
                    activeHandle = null
                    lastSnapshot = null
                    focusedTrackId = null
                    trackViewLock.withLock {
                        trackBuffers.clear()
                        recentDebugBuffer.clear()
                        recentDebugSnapshotList = emptyList()
                    }
                    laneBarComponent.invalidate()
                    activeViewportComponent.invalidate()
                    onRenderRequested()
                }
            }
            "status" -> {
                val snap = lastSnapshot
                if (snap == null) {
                    onNotice("No loop active in this TUI session. Use `/loop list` to view persisted runs.", false, false)
                } else {
                    val tracksDesc = snap.tracks.values.joinToString("\n") { t ->
                        "  - ${t.trackId} (${t.label}): ${t.status} iter=#${t.iteration} steps=${t.completedSteps} verdict=${t.lastVerdict ?: "-"}"
                    }
                    onNotice(
                        "Loop ${snap.runId} [${snap.status}] · plan=${snap.planName} · steps=${snap.totalSteps} · tokens=${snap.totalTokens}\n" +
                            "Goal: ${snap.goal}\n$tracksDesc",
                        false,
                        false,
                    )
                }
            }
            "list" -> {
                val runs = LoopLedgerStore.listRuns(
                    cwd = hostSession.cwd,
                    fs = hostSession.fs,
                    agentDir = hostSession.agentDir,
                    sessionDir = hostSession.sessionManager.getSessionDir(),
                )
                val templates = LoopPlanLoader.listAvailableTemplates(
                    cwd = hostSession.cwd,
                    agentDir = hostSession.agentDir,
                    projectTrusted = hostSession.isProjectTrusted,
                    fs = hostSession.fs,
                )
                val lastTemplate = hostSession.settingsManager.getLoopLastTemplate()
                val body = buildString {
                    appendLine("Presets & Templates:")
                    for (t in templates) {
                        val isLast = lastTemplate != null && (
                            t.id.equals(lastTemplate, ignoreCase = true) ||
                                (
                                    ('/' in lastTemplate || '\\' in lastTemplate || lastTemplate.endsWith(".json", ignoreCase = true)) &&
                                        LoopPlanLoader.sameNormalizedPath(t.description, lastTemplate, hostSession.fs)
                                    )
                            )
                        val lastTag = if (isLast) " [last]" else ""
                        appendLine("  - ${t.id}$lastTag: ${t.description}")
                    }
                    appendLine("Persisted Runs (${runs.size}):")
                    if (runs.isEmpty()) appendLine("  (none)")
                    else for (r in runs.take(10)) {
                        appendLine("  - ${r.runId} [${r.status}] plan=${r.planId} steps=${r.totalSteps} goal=${r.goal.take(50)}")
                    }
                }.trimEnd()
                onNotice(body, false, false)
            }
            else -> {
                // Allow shorthand like `/loop ring:coder,reviewer Build auth`
                startFromSpec(spec = sub, goal = rest)
            }
        }
        return true
    }

    public fun shutdown() {
        val h = activeHandle
        collectorJob?.cancel()
        collectorJob = null
        if (h != null && h.isActive) {
            scope.launch { runCatching { h.stop("InteractiveMode exited") } }
        }
    }

    /**
     * Suspends until the active loop run stops and finishes its NonCancellable teardown
     * (child process shutdown, worktree cleanup, final checkpoint), bounded by [timeoutMs].
     */
    public suspend fun shutdownAndAwait(timeoutMs: Long = 5_000L) {
        val h = activeHandle
        collectorJob?.cancel()
        collectorJob = null
        if (h != null && h.isActive) {
            withContext(NonCancellable) {
                withTimeoutOrNull(timeoutMs) {
                    runCatching { h.stop("InteractiveMode exited") }
                    runCatching { h.awaitCompletion() }
                }
            }
            lastSnapshot = h.snapshot.value
        }
    }

    private fun attachHandle(handle: LoopRunHandle) {
        collectorJob?.cancel()
        activeHandle = handle
        lastSnapshot = handle.snapshot.value
        escPauseArmed = false
        focusedTrackId = null // Start in Overview so multi-lane progress is immediately visible
        trackViewLock.withLock {
            trackBuffers.clear()
            recentDebugBuffer.clear()
            recentDebugSnapshotList = emptyList()
        }
        laneBarComponent.invalidate()
        activeViewportComponent.invalidate()
        onRenderRequested()

        collectorJob = scope.launch {
            launch {
                handle.snapshot.collect { snap ->
                    lastSnapshot = snap
                    laneBarComponent.invalidate()
                    activeViewportComponent.invalidate()
                    onRenderRequested()
                }
            }
            handle.eventFlow(replayLifecycle = true).collect { ev ->
                when (ev) {
                    is LoopEvent.StepStarted -> {
                        trackViewLock.withLock {
                            trackBuffers.getOrPut(ev.trackId) { TrackViewBuffer(ev.trackId) }
                                .onStepStarted(ev.stepId, ev.roleId, ev.iteration)
                        }
                        activeViewportComponent.invalidate()
                        onStepComponentAdded(ev.trackId, ev.stepId, ev.roleId, ev.iteration, true, null)
                        onRenderRequested()
                    }
                    is LoopEvent.StepSessionDebug -> {
                        val dbg = ev.snapshot
                        trackViewLock.withLock {
                            trackBuffers.getOrPut(dbg.trackId) { TrackViewBuffer(dbg.trackId) }
                                .onStepSessionDebug(dbg)
                            recentDebugBuffer.addLast(dbg)
                            while (recentDebugBuffer.size > MAX_RECENT_DEBUG_SNAPSHOTS) {
                                recentDebugBuffer.removeFirst()
                            }
                            recentDebugSnapshotList = recentDebugBuffer.toList()
                        }
                        activeViewportComponent.invalidate()
                        onNotice("[loop:debug] ${LoopSessionDebugFormatter.formatOneLineSummary(dbg)}", false, false)
                        onRenderRequested()
                    }
                    is LoopEvent.StepSessionEvent -> {
                        val updated = trackViewLock.withLock {
                            trackBuffers.getOrPut(ev.trackId) { TrackViewBuffer(ev.trackId) }
                                .onSessionEvent(ev.stepId, ev.roleId, ev.sessionEvent)
                        }
                        if (updated && focusedTrackId == ev.trackId) {
                            trackViewportComponent.invalidate()
                            onRenderRequested()
                        }
                    }
                    is LoopEvent.StepCompleted -> {
                        val rec = StepExecutionRecord(
                            stepRunId = ev.stepRunId,
                            trackId = ev.trackId,
                            nodePath = ev.nodePath,
                            stepId = ev.stepId,
                            roleId = ev.roleId,
                            iteration = ev.iteration,
                            verdict = ev.outcome.verdict,
                            summary = ev.outcome.summary,
                            failed = ev.outcome.failed,
                            verifierPassed = ev.outcome.verifierPassed,
                            sessionFile = ev.sessionFile,
                            deltaTokens = ev.deltaTokens,
                            deltaCostUsd = ev.deltaCostUsd,
                            startedAtMs = ev.timestampMs,
                            finishedAtMs = ev.timestampMs,
                        )
                        trackViewLock.withLock {
                            trackBuffers.getOrPut(ev.trackId) { TrackViewBuffer(ev.trackId) }
                                .onStepCompleted(rec)
                        }
                        activeViewportComponent.invalidate()
                        onStepComponentAdded(ev.trackId, ev.stepId, ev.roleId, ev.iteration, false, rec)
                        onRenderRequested()
                    }
                    is LoopEvent.Warning -> {
                        onNotice("[loop${ev.trackId?.let { ":$it" }.orEmpty()}] ${ev.message}", true, false)
                    }
                    is LoopEvent.RunCompleted -> {
                        escPauseArmed = false
                        activeViewportComponent.invalidate()
                        onNotice(
                            "Loop ${ev.runId} finished: ${ev.status} (${ev.totalSteps} steps, ${ev.totalTokens} tokens)" +
                                (ev.reason?.let { " — $it" }.orEmpty()),
                            ev.status != LoopRunStatus.COMPLETED,
                            ev.status == LoopRunStatus.FAILED,
                        )
                    }
                    else -> Unit
                }
            }
        }
    }

    private fun handleDebugSubcommand(rest: String) {
        val arg = rest.trim()
        when (arg.lowercase()) {
            "on", "true", "1", "enable" -> {
                hostSession.settingsManager.setLoopDebugSessionParams(true)
                runCatching { hostSession.settingsManager.saveGlobal() }
                onDebugSettingChanged()
                onToast("Loop session debug enabled (saved)")
                onNotice(
                    "Loop session debug is now ON. Every new Loop step session will emit resolved parameters and dump full JSON/Markdown snapshots to <runDir>/debug/.",
                    false,
                    false,
                )
                return
            }
            "off", "false", "0", "disable" -> {
                hostSession.settingsManager.setLoopDebugSessionParams(false)
                runCatching { hostSession.settingsManager.saveGlobal() }
                onDebugSettingChanged()
                onToast("Loop session debug disabled (saved)")
                onNotice("Loop session debug is now OFF.", false, false)
                return
            }
        }

        val allSnapshots = recentDebugSnapshotList.ifEmpty {
            activeHandle?.store?.readStepSessionDebugSnapshots().orEmpty()
        }
        val stateLabel = if (isDebugSessionParamsEnabled()) "ON" else "OFF"

        if (arg.equals("list", ignoreCase = true)) {
            if (allSnapshots.isEmpty()) {
                onNotice(
                    "Loop session debug is $stateLabel · no step snapshots captured yet. Enable via /settings or `/loop debug on`.",
                    false,
                    false,
                )
            } else {
                val body = buildString {
                    appendLine("Captured Loop Session Debug Snapshots (${allSnapshots.size}, setting=$stateLabel):")
                    allSnapshots.forEachIndexed { idx, s ->
                        appendLine("  ${idx + 1}. ${LoopSessionDebugFormatter.formatOneLineSummary(s)} (id=${s.stepRunId})")
                    }
                    appendLine("Use `/loop debug <1..${allSnapshots.size}>` or `/loop debug <stepRunId>` to inspect full details.")
                }.trimEnd()
                onNotice(body, false, false)
            }
            return
        }

        if (allSnapshots.isEmpty()) {
            onNotice(
                "Loop session debug is $stateLabel · no step snapshots captured in this run yet. Toggle via `/settings` (Loop session debug) or `/loop debug on`.",
                false,
                false,
            )
            return
        }

        val selected = when {
            arg.isEmpty() || arg.equals("latest", ignoreCase = true) -> allSnapshots.last()
            arg.toIntOrNull() != null -> {
                val oneBased = arg.toInt()
                allSnapshots.getOrNull(oneBased - 1)
            }
            else -> allSnapshots.lastOrNull {
                it.stepRunId.equals(arg, ignoreCase = true) ||
                    it.stepRunId.contains(arg, ignoreCase = true) ||
                    it.stepId.equals(arg, ignoreCase = true)
            }
        }
        if (selected == null) {
            onNotice(
                "No captured session debug snapshot matching '$arg' (captured=${allSnapshots.size}). Use `/loop debug list` to view available entries.",
                true,
                false,
            )
            return
        }
        onNotice(LoopSessionDebugFormatter.formatDetailedReport(selected), false, false)
    }

    /**
     * Bounded per-track streaming transcript buffer retaining live text/thinking/tool deltas,
     * the latest [MAX_EXPANDED_LOOP_STEPS] detailed steps, and [MAX_FOLDED_TRACK_STEPS] folded cards.
     */
    private class TrackViewBuffer(private val trackId: String) {
        private var activeStepId: String? = null
        private var activeRoleId: String? = null
        private var activeIteration: Int = 0
        private var activeDebugSnapshot: LoopStepSessionDebugSnapshot? = null
        private val liveText = StringBuilder()
        private val liveThinking = StringBuilder()
        private val liveTools = ArrayDeque<TrackToolEntry>()
        private val expandedSteps = ArrayDeque<TrackCompletedStepView>()
        private val foldedSteps = ArrayDeque<StepExecutionRecord>()
        private var droppedFoldedCount: Int = 0
        private var version: Long = 0L
        private var cachedSnapshot: TrackViewSnapshot? = null
        private var cachedSnapshotVersion: Long = -1L

        fun onStepStarted(stepId: String, roleId: String, iteration: Int) {
            activeStepId = stepId
            activeRoleId = roleId
            activeIteration = iteration
            activeDebugSnapshot = null
            liveText.clear()
            liveThinking.clear()
            liveTools.clear()
            version++
        }

        fun onStepSessionDebug(snapshot: LoopStepSessionDebugSnapshot) {
            if (activeStepId == null) {
                activeStepId = snapshot.stepId
                activeRoleId = snapshot.roleId
                activeIteration = snapshot.iteration
            }
            activeDebugSnapshot = snapshot
            version++
        }

        fun onSessionEvent(stepId: String, roleId: String, event: AgentSessionEvent): Boolean {
            if (activeStepId == null) {
                activeStepId = stepId
                activeRoleId = roleId
            }
            val agentEv = (event as? AgentSessionEvent.Agent)?.event ?: return false
            return when (agentEv) {
                is AgentEvent.MessageUpdate -> when (val ae = agentEv.assistantMessageEvent) {
                    is AssistantMessageEvent.TextDelta -> {
                        appendBounded(liveText, ae.delta, MAX_LIVE_TEXT_CHARS)
                        version++
                        true
                    }
                    is AssistantMessageEvent.ThinkingDelta -> {
                        appendBounded(liveThinking, ae.delta, MAX_LIVE_THINKING_CHARS)
                        version++
                        true
                    }
                    else -> false
                }
                is AgentEvent.ToolExecutionStart -> {
                    val idx = liveTools.indexOfFirst { it.toolCallId == agentEv.toolCallId }
                    val entry = TrackToolEntry(agentEv.toolCallId, agentEv.toolName, running = true, isError = false)
                    if (idx >= 0) {
                        liveTools[idx] = entry
                    } else {
                        liveTools.addLast(entry)
                        while (liveTools.size > MAX_LIVE_TOOLS_PER_STEP) liveTools.removeFirst()
                    }
                    version++
                    true
                }
                is AgentEvent.ToolExecutionEnd -> {
                    val idx = liveTools.indexOfFirst { it.toolCallId == agentEv.toolCallId }
                    val entry = TrackToolEntry(agentEv.toolCallId, agentEv.toolName, running = false, isError = agentEv.isError)
                    if (idx >= 0) {
                        liveTools[idx] = entry
                    } else {
                        liveTools.addLast(entry)
                        while (liveTools.size > MAX_LIVE_TOOLS_PER_STEP) liveTools.removeFirst()
                    }
                    version++
                    true
                }
                else -> false
            }
        }

        fun onStepCompleted(record: StepExecutionRecord) {
            val tail = tailSlice(liveText, MAX_LIVE_TEXT_CHARS).trim().let {
                if (it.length > MAX_COMPLETED_TEXT_TAIL_CHARS) "…" + it.takeLast(MAX_COMPLETED_TEXT_TAIL_CHARS - 1) else it
            }
            expandedSteps.addLast(
                TrackCompletedStepView(
                    record = record,
                    tools = liveTools.toList(),
                    textTail = tail,
                    debugSnapshot = activeDebugSnapshot,
                ),
            )
            while (expandedSteps.size > MAX_EXPANDED_LOOP_STEPS) {
                val demoted = expandedSteps.removeFirst()
                foldedSteps.addLast(demoted.record)
                while (foldedSteps.size > MAX_FOLDED_TRACK_STEPS) {
                    foldedSteps.removeFirst()
                    droppedFoldedCount++
                }
            }
            activeStepId = null
            activeRoleId = null
            activeIteration = record.iteration
            activeDebugSnapshot = null
            liveText.clear()
            liveThinking.clear()
            liveTools.clear()
            version++
        }

        fun toSnapshot(): TrackViewSnapshot {
            val cur = cachedSnapshot
            if (cur != null && cachedSnapshotVersion == version) return cur
            val snap = TrackViewSnapshot(
                trackId = trackId,
                activeStepId = activeStepId,
                activeRoleId = activeRoleId,
                activeIteration = activeIteration,
                activeDebugSnapshot = activeDebugSnapshot,
                liveText = tailSlice(liveText, MAX_LIVE_TEXT_CHARS),
                liveThinking = tailSlice(liveThinking, MAX_LIVE_THINKING_CHARS),
                liveTools = liveTools.toList(),
                expandedSteps = expandedSteps.toList(),
                foldedSteps = foldedSteps.toList(),
                droppedFoldedCount = droppedFoldedCount,
                version = version,
            )
            cachedSnapshot = snap
            cachedSnapshotVersion = version
            return snap
        }

        private fun tailSlice(sb: StringBuilder, cap: Int): String =
            if (sb.length <= cap) sb.toString() else sb.substring(sb.length - cap)

        private fun appendBounded(sb: StringBuilder, delta: String, cap: Int) {
            if (delta.isEmpty()) return
            sb.append(delta)
            // Amortized 2x slack compaction: avoids O(cap) memmove on every streaming token delta.
            if (sb.length >= cap * 2) {
                sb.deleteRange(0, sb.length - cap)
            }
        }
    }

    public companion object {
        public const val MAX_EXPANDED_STEPS: Int = MAX_EXPANDED_LOOP_STEPS
        public const val MAX_FOLDED_STEPS: Int = MAX_FOLDED_TRACK_STEPS
    }
}

/**
 * Prefixes interactive modal titles and notifications with `[trackId · roleId]` while delegating
 * to the host [ExtensionUiContext] (which already serializes overlays via `uiDialogMutex`).
 */
private class ScopedLoopExtensionUiContext(
    private val delegate: ExtensionUiContext,
    private val trackId: String,
    private val roleId: String,
) : ExtensionUiContext {
    private val tag: String = "[$trackId · $roleId]"

    override val hasUi: Boolean get() = delegate.hasUi

    override suspend fun select(title: String, options: List<String>, timeoutMs: Long?): String? =
        delegate.select("$tag $title", options, timeoutMs)

    override suspend fun confirm(title: String, message: String, timeoutMs: Long?): Boolean =
        delegate.confirm("$tag $title", message, timeoutMs)

    override suspend fun input(title: String, placeholder: String?, timeoutMs: Long?): String? =
        delegate.input("$tag $title", placeholder, timeoutMs)

    override suspend fun editor(title: String, prefill: String?): String? =
        delegate.editor("$tag $title", prefill)

    override fun notify(message: String, level: ExtensionUiNotifyLevel) {
        delegate.notify("$tag $message", level)
    }

    override fun setStatus(key: String, text: String?) {
        delegate.setStatus("loop:$trackId:$key", text)
    }

    override fun setWidget(key: String, lines: List<String>?) {
        delegate.setWidget("loop:$trackId:$key", lines)
    }
}
