package dev.pi.coding.modes.interactive.loop

import dev.pi.coding.extensions.ExtensionUiContext
import dev.pi.coding.extensions.ExtensionUiNotifyLevel
import dev.pi.coding.loop.DirectiveMode
import dev.pi.coding.loop.LoopEvent
import dev.pi.coding.loop.LoopLedgerStore
import dev.pi.coding.loop.LoopOrchestrator
import dev.pi.coding.loop.LoopPlan
import dev.pi.coding.loop.LoopPlanLoader
import dev.pi.coding.loop.LoopRunHandle
import dev.pi.coding.loop.LoopRunSnapshot
import dev.pi.coding.loop.LoopRunStatus
import dev.pi.coding.loop.LoopRuntimeHost
import dev.pi.coding.loop.LoopStartOptions
import dev.pi.coding.loop.StepExecutionRecord
import dev.pi.coding.runtime.AgentSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile

private const val MAX_EXPANDED_LOOP_STEPS: Int = 3

/**
 * Bridges [LoopOrchestrator] with [dev.pi.coding.modes.interactive.InteractiveMode]:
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

    public val laneBarComponent: LoopLaneBarComponent = LoopLaneBarComponent(
        snapshotProvider = { lastSnapshot },
        focusedTrackProvider = { focusedTrackId },
    )

    public val overviewComponent: LoopOverviewComponent = LoopOverviewComponent(
        snapshotProvider = { lastSnapshot },
    )

    public fun isLoopRunningOrPaused(): Boolean {
        val h = activeHandle ?: return false
        val st = lastSnapshot?.status ?: return h.isActive
        return h.isActive || st == LoopRunStatus.RUNNING || st == LoopRunStatus.PAUSED || st == LoopRunStatus.PAUSED_CONFLICT
    }

    public fun currentSnapshot(): LoopRunSnapshot? = lastSnapshot

    public fun focusedTrack(): String? = focusedTrackId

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
        return "LOOP[${snap.status.name.lowercase()}] ${snap.totalSteps}st · $focus"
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
        return startPlan(loaded.plan, fromProjectConfig = loaded.fromProjectConfig, startPaused = startPaused)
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
        overviewComponent.invalidate()
        onRenderRequested()
    }

    public fun focusTrackByIndex(oneBasedIndex: Int): Boolean {
        val tracks = lastSnapshot?.tracks?.keys?.toList().orEmpty()
        val target = tracks.getOrNull(oneBasedIndex - 1) ?: return false
        focusedTrackId = target
        laneBarComponent.invalidate()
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
                    laneBarComponent.invalidate()
                    overviewComponent.invalidate()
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
                val body = buildString {
                    appendLine("Presets & Templates:")
                    for (t in templates) appendLine("  - ${t.id}: ${t.description}")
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

    private fun attachHandle(handle: LoopRunHandle) {
        collectorJob?.cancel()
        activeHandle = handle
        lastSnapshot = handle.snapshot.value
        escPauseArmed = false
        focusedTrackId = null // Start in Overview so multi-lane progress is immediately visible
        laneBarComponent.invalidate()
        overviewComponent.invalidate()
        onRenderRequested()

        collectorJob = scope.launch {
            launch {
                handle.snapshot.collect { snap ->
                    lastSnapshot = snap
                    laneBarComponent.invalidate()
                    overviewComponent.invalidate()
                    onRenderRequested()
                }
            }
            handle.eventFlow(replayLifecycle = true).collect { ev ->
                when (ev) {
                    is LoopEvent.StepStarted -> {
                        onStepComponentAdded(ev.trackId, ev.stepId, ev.roleId, ev.iteration, true, null)
                        onRenderRequested()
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
                        onStepComponentAdded(ev.trackId, ev.stepId, ev.roleId, ev.iteration, false, rec)
                        onRenderRequested()
                    }
                    is LoopEvent.Warning -> {
                        onNotice("[loop${ev.trackId?.let { ":$it" }.orEmpty()}] ${ev.message}", true, false)
                    }
                    is LoopEvent.RunCompleted -> {
                        escPauseArmed = false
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

    public companion object {
        public const val MAX_EXPANDED_STEPS: Int = MAX_EXPANDED_LOOP_STEPS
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
