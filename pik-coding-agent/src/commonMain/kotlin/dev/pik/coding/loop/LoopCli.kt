package dev.pik.coding.loop

import dev.pik.ai.model.PikAiJson
import dev.pik.coding.platform.FileSystem
import dev.pik.coding.platform.ProcessExecutor
import dev.pik.coding.platform.defaultFileSystem
import dev.pik.coding.platform.defaultProcessExecutor
import dev.pik.coding.resources.ProjectTrustStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

public data class LoopCliRunConfig(
    val cwd: String,
    val agentDir: String? = null,
    val sessionDir: String? = null,
    val loopsRootDir: String? = null,
    val fs: FileSystem = defaultFileSystem(),
    val processExecutor: ProcessExecutor = defaultProcessExecutor(),
    val hostFactory: ((trustProject: Boolean, modelSpec: String?) -> LoopRuntimeHost)? = null,
    /**
     * Optional platform shutdown-hook registrar (e.g., JVM `Runtime.addShutdownHook`) invoked while a
     * loop run is active. Returns an unregister callback invoked when the run exits normally.
     */
    val onRegisterShutdown: ((suspend () -> Unit) -> () -> Unit)? = null,
)

/**
 * Pure `commonMain` implementation of the `pik loop <subcommand>` CLI.
 */
public suspend fun runLoopCli(
    args: List<String>,
    config: LoopCliRunConfig,
    writeStdout: suspend (String) -> Unit,
    writeStderr: suspend (String) -> Unit,
): Int {
    val sub = args.firstOrNull()?.lowercase()
    if (sub == null || sub == "help" || sub == "-h" || sub == "--help") {
        writeStdout(formatLoopCliHelp() + "\n")
        return 0
    }
    val rest = args.drop(1)
    return when (sub) {
        "list", "ls" -> handleList(rest, config, writeStdout)
        "status" -> handleStatus(rest, config, writeStdout, writeStderr)
        "validate" -> handleValidate(rest, config, writeStdout, writeStderr)
        "resume" -> handleResume(rest, config, writeStdout, writeStderr)
        "run" -> handleRun(rest, forcedSpec = null, config = config, writeStdout = writeStdout, writeStderr = writeStderr)
        "self", "ralph" -> handleRun(rest, forcedSpec = "self", config = config, writeStdout = writeStdout, writeStderr = writeStderr)
        "ring" -> handleRun(rest, forcedSpec = "ring", config = config, writeStdout = writeStdout, writeStderr = writeStderr)
        "phased" -> handleRun(rest, forcedSpec = "phased", config = config, writeStdout = writeStdout, writeStderr = writeStderr)
        "parallel" -> handleRun(rest, forcedSpec = "parallel", config = config, writeStdout = writeStdout, writeStderr = writeStderr)
        "fork-join" -> handleRun(rest, forcedSpec = "fork-join", config = config, writeStdout = writeStdout, writeStderr = writeStderr)
        else -> {
            writeStderr("Unknown loop subcommand: '$sub'. Run 'pik loop help' for usage.\n")
            1
        }
    }
}

/**
 * Streams a [LoopRunHandle] to stdout/stderr in either human-readable TEXT or single-line NDJSON format
 * and returns the process exit code (0 = COMPLETED, 1 = FAILED/STOPPED/PAUSED_CONFLICT).
 */
public suspend fun streamLoopHandleOutput(
    handle: LoopRunHandle,
    jsonMode: Boolean,
    writeStdout: suspend (String) -> Unit,
    writeStderr: suspend (String) -> Unit,
): Int = coroutineScope {
    val outMutex = Mutex()
    suspend fun out(line: String) = outMutex.withLock { writeStdout(line + "\n") }
    suspend fun err(line: String) = outMutex.withLock { writeStderr(line + "\n") }

    handle.eventFlow(replayLifecycle = true, includeSessionEvents = jsonMode).collect { event ->
        if (jsonMode) {
            out(event.toJsonWireString())
        } else {
            when (event) {
                is LoopEvent.RunStarted ->
                    out("[loop:${event.runId}] started '${event.planName}' goal=${event.goal}")
                is LoopEvent.StepStarted ->
                    out("[loop:${event.trackId}] step=${event.stepId} role=${event.roleId} iter=#${event.iteration} cwd=${event.effectiveCwd}")
                is LoopEvent.StepSessionDebug -> {
                    for (line in LoopSessionDebugFormatter.formatCompactLines(event.snapshot)) {
                        out("[loop:debug:${event.snapshot.trackId}] $line")
                    }
                }
                is LoopEvent.StepCompleted -> {
                    val vTag = event.outcome.verifierPassed?.let { if (it) " verifier=PASS" else " verifier=FAIL" }.orEmpty()
                    val summary = event.outcome.summary.replace('\n', ' ').trim().take(160)
                    out("[loop:${event.trackId}] done step=${event.stepId} verdict=${event.outcome.verdict}$vTag tokens=+${event.deltaTokens} :: $summary")
                }
                is LoopEvent.VerifierFinished ->
                    out("[loop:${event.trackId}] verifier (${event.command}) -> ${if (event.passed) "PASS" else "FAIL"}")
                is LoopEvent.Warning ->
                    err("[loop:warn${event.trackId?.let { ":$it" }.orEmpty()}] ${event.message}")
                is LoopEvent.RunCompleted ->
                    out("[loop:${event.runId}] finished status=${event.status} steps=${event.totalSteps} tokens=${event.totalTokens} reason=${event.reason.orEmpty()}")
                else -> Unit
            }
        }
    }

    val finalSnap = handle.awaitCompletion()

    if (!jsonMode && finalSnap.status == LoopRunStatus.FAILED && !finalSnap.statusReason.isNullOrBlank()) {
        err("Loop failed: ${finalSnap.statusReason}")
    }
    when (finalSnap.status) {
        LoopRunStatus.COMPLETED -> 0
        else -> 1
    }
}

private suspend fun handleList(
    args: List<String>,
    config: LoopCliRunConfig,
    writeStdout: suspend (String) -> Unit,
): Int {
    val jsonMode = "--json" in args
    val trusted = "--trust-project" in args ||
        ProjectTrustStore(agentDir = config.agentDir, fs = config.fs).isTrusted(config.cwd)
    val runs = LoopLedgerStore.listRuns(
        cwd = config.cwd,
        fs = config.fs,
        agentDir = config.agentDir,
        sessionDir = config.sessionDir,
        loopsRootDir = config.loopsRootDir,
    )
    val templates = LoopPlanLoader.listAvailableTemplates(
        cwd = config.cwd,
        agentDir = config.agentDir,
        projectTrusted = trusted,
        fs = config.fs,
    )
    if (jsonMode) {
        val payload = buildJsonObject {
            put(
                "runs",
                buildJsonArray {
                    for (r in runs) {
                        add(
                            buildJsonObject {
                                put("runId", r.runId)
                                put("planId", r.planId)
                                put("planName", r.planName)
                                put("goal", r.goal)
                                put("status", r.status.name)
                                put("totalSteps", r.totalSteps)
                                put("updatedAtMs", r.updatedAtMs)
                                put("runDir", r.runDir)
                            },
                        )
                    }
                },
            )
            put(
                "templates",
                buildJsonArray {
                    for (t in templates) {
                        add(
                            buildJsonObject {
                                put("id", t.id)
                                put("name", t.name)
                                put("description", t.description)
                            },
                        )
                    }
                },
            )
        }
        writeStdout(PikAiJson.encodeToString(payload) + "\n")
    } else {
        writeStdout("Available loop presets & templates:\n")
        for (t in templates) {
            writeStdout("  - ${t.id.padEnd(18)} ${t.name}: ${t.description}\n")
        }
        writeStdout("\nPersisted loop runs (${runs.size}):\n")
        if (runs.isEmpty()) {
            writeStdout("  (none)\n")
        } else {
            for (r in runs) {
                writeStdout("  - ${r.runId} [${r.status}] plan=${r.planId} steps=${r.totalSteps} goal=${r.goal.take(60)}\n")
            }
        }
    }
    return 0
}

private suspend fun handleStatus(
    args: List<String>,
    config: LoopCliRunConfig,
    writeStdout: suspend (String) -> Unit,
    writeStderr: suspend (String) -> Unit,
): Int {
    val jsonMode = "--json" in args
    val runId = args.firstOrNull { !it.startsWith("-") }
    if (runId.isNullOrBlank()) {
        writeStderr("Usage: pik loop status <runId> [--json]\n")
        return 1
    }
    val store = try {
        LoopLedgerStore.forRun(
            runId = runId,
            cwd = config.cwd,
            fs = config.fs,
            agentDir = config.agentDir,
            sessionDir = config.sessionDir,
            loopsRootDir = config.loopsRootDir,
        )
    } catch (t: IllegalArgumentException) {
        writeStderr("Invalid loop runId '$runId': ${t.message}\n")
        return 1
    }
    val env = store.loadPlanEnvelope()
    if (env == null) {
        writeStderr("Loop run '$runId' not found at ${store.planFilePath}\n")
        return 1
    }
    val state = store.replayState(env.plan.initialBlackboard)
    if (jsonMode) {
        writeStdout(PikAiJson.encodeToString(LoopReducedState.serializer(), state) + "\n")
    } else {
        writeStdout("Run:     ${state.runId}\n")
        writeStdout("Plan:    ${env.plan.name} (${env.plan.id})\n")
        writeStdout("Goal:    ${state.goal}\n")
        writeStdout("Status:  ${state.status}${state.statusReason?.let { " ($it)" }.orEmpty()}\n")
        writeStdout("Steps:   ${state.totalSteps} | Tokens: ${state.totalTokens} | Cost: \$${formatCost(state.totalCostUsd)}\n")
        if (state.inFlightSteps.isNotEmpty()) {
            writeStdout("In-flight interrupted steps: ${state.inFlightSteps.values.joinToString { "${it.trackId}/${it.stepId}#${it.iteration}" }}\n")
        }
        if (state.recentSteps.isNotEmpty()) {
            writeStdout("Recent steps:\n")
            for (s in state.recentSteps.takeLast(10)) {
                writeStdout("  - [${s.trackId}] ${s.stepId}#${s.iteration} (${s.roleId}) -> ${s.verdict} :: ${s.summary.replace('\n', ' ').take(100)}\n")
            }
        }
    }
    return 0
}

private suspend fun handleValidate(
    args: List<String>,
    config: LoopCliRunConfig,
    writeStdout: suspend (String) -> Unit,
    writeStderr: suspend (String) -> Unit,
): Int {
    val parsed = parseLoopRunFlags(args, forcedSpec = null)
    if (parsed.error != null || parsed.spec.isNullOrBlank()) {
        writeStderr((parsed.error ?: "Usage: pik loop validate <spec|plan.json> [--trust-project] [--print-plan]") + "\n")
        return 1
    }
    val trusted = parsed.trustProject
        ?: ProjectTrustStore(agentDir = config.agentDir, fs = config.fs).isTrusted(config.cwd)
    val loaded = try {
        LoopPlanLoader.resolve(
            spec = parsed.spec,
            goal = parsed.goal.ifBlank { "Validation dry run" },
            cwd = config.cwd,
            agentDir = config.agentDir,
            projectTrusted = trusted,
            defaultModelSpec = parsed.modelSpec,
            maxIterationsOverride = parsed.maxIterations,
            verifierCommandOverride = parsed.verifierCommand,
            fs = config.fs,
        )
    } catch (t: Throwable) {
        writeStderr("Failed to load loop plan: ${t.message}\n")
        return 1
    }
    val result = LoopPlanValidator.validate(
        plan = loaded.plan,
        baseCwd = config.cwd,
        projectTrusted = trusted,
        fromProjectConfig = loaded.fromProjectConfig,
        fs = config.fs,
    )
    if (parsed.printPlan) {
        writeStdout(PikAiJson.encodeToString(LoopPlan.serializer(), loaded.plan) + "\n")
    }
    if (parsed.jsonMode) {
        writeStdout(PikAiJson.encodeToString(LoopValidationResult.serializer(), result) + "\n")
    } else if (!parsed.printPlan) {
        if (result.isValid) {
            writeStdout("Valid loop plan '${loaded.plan.id}' (source=${loaded.sourceLabel}, roles=${loaded.plan.roles.keys.joinToString(",")}).\n")
        }
        for (issue in result.issues) {
            val line = "[${issue.severity}] ${issue.code} at ${issue.path}: ${issue.message}\n"
            if (issue.severity == ValidationSeverity.ERROR) writeStderr(line) else writeStdout(line)
        }
    }
    return if (result.isValid) 0 else 1
}

private suspend fun handleRun(
    args: List<String>,
    forcedSpec: String?,
    config: LoopCliRunConfig,
    writeStdout: suspend (String) -> Unit,
    writeStderr: suspend (String) -> Unit,
): Int {
    val parsed = parseLoopRunFlags(args, forcedSpec = forcedSpec)
    if (parsed.error != null || parsed.spec.isNullOrBlank()) {
        writeStderr((parsed.error ?: "Usage: pik loop run <spec|plan.json> [goal...] [--max-iterations N] [--verifier cmd] [--mode text|json]") + "\n")
        return 1
    }
    val trusted = parsed.trustProject
        ?: ProjectTrustStore(agentDir = config.agentDir, fs = config.fs).isTrusted(config.cwd)
    val loaded = try {
        LoopPlanLoader.resolve(
            spec = parsed.spec,
            goal = parsed.goal,
            cwd = config.cwd,
            agentDir = config.agentDir,
            projectTrusted = trusted,
            defaultModelSpec = parsed.modelSpec,
            maxIterationsOverride = parsed.maxIterations,
            verifierCommandOverride = parsed.verifierCommand,
            fs = config.fs,
        )
    } catch (t: Throwable) {
        writeStderr("Error: ${t.message}\n")
        return 1
    }
    if (parsed.printPlan) {
        writeStdout(PikAiJson.encodeToString(LoopPlan.serializer(), loaded.plan) + "\n")
        return 0
    }
    if (parsed.startPaused) {
        writeStderr("Error: --paused is not supported in non-interactive 'pik loop' CLI because no control channel can resume it. Use TUI ('/loop') or '--mode rpc' with 'loop_start' instead.\n")
        return 1
    }

    val host = config.hostFactory?.invoke(trusted, parsed.modelSpec) ?: LoopRuntimeHost.create(
        cwd = config.cwd,
        agentDir = config.agentDir,
        sessionDir = config.sessionDir,
        fs = config.fs,
        processExecutor = config.processExecutor,
        trustProjectConfig = trusted,
        supportsPauseControl = false,
    )
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    var unregisterShutdown: (() -> Unit)? = null
    return try {
        host.ensureMcpConnected()
        val handle = LoopOrchestrator.start(
            host = host,
            plan = loaded.plan,
            options = LoopStartOptions(
                runId = parsed.runId ?: LoopStartOptions().runId,
                loopsRootDir = config.loopsRootDir,
                fromProjectConfig = loaded.fromProjectConfig,
                startPaused = false,
                debugSessionParamsOverride = parsed.debugSessionParams,
            ),
            scope = scope,
        )
        if (!loaded.fromProjectConfig || trusted) {
            val canonicalSpec = LoopPlanLoader.canonicalTemplateSpec(
                spec = parsed.spec,
                loaded = loaded,
                cwd = config.cwd,
                agentDir = config.agentDir,
                fs = config.fs,
            )
            if (host.settingsManager.setLoopLastTemplate(canonicalSpec)) {
                runCatching { host.settingsManager.saveGlobal() }
            }
        }
        unregisterShutdown = config.onRegisterShutdown?.invoke {
            runCatching { handle.stop("Interrupted by shutdown signal") }
            runCatching { handle.awaitCompletion() }
            runCatching { host.close() }
        }
        streamLoopHandleOutput(handle, jsonMode = parsed.jsonMode, writeStdout = writeStdout, writeStderr = writeStderr)
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Throwable) {
        writeStderr("Loop execution error: ${t.message ?: t}\n")
        1
    } finally {
        runCatching { unregisterShutdown?.invoke() }
        scope.cancel()
        host.close()
    }
}

private suspend fun handleResume(
    args: List<String>,
    config: LoopCliRunConfig,
    writeStdout: suspend (String) -> Unit,
    writeStderr: suspend (String) -> Unit,
): Int {
    val parsed = parseLoopRunFlags(args, forcedSpec = null)
    val runId = parsed.spec
    if (runId.isNullOrBlank()) {
        writeStderr("Usage: pik loop resume <runId> [--mode text|json] [--trust-project]\n")
        return 1
    }
    if (parsed.startPaused) {
        writeStderr("Error: --paused is not supported in non-interactive 'pik loop resume' CLI because no control channel can resume it. Use TUI ('/loop resume') or '--mode rpc' with 'loop_resume' instead.\n")
        return 1
    }
    val trusted = parsed.trustProject
        ?: ProjectTrustStore(agentDir = config.agentDir, fs = config.fs).isTrusted(config.cwd)
    val host = config.hostFactory?.invoke(trusted, parsed.modelSpec) ?: LoopRuntimeHost.create(
        cwd = config.cwd,
        agentDir = config.agentDir,
        sessionDir = config.sessionDir,
        fs = config.fs,
        processExecutor = config.processExecutor,
        trustProjectConfig = trusted,
        supportsPauseControl = false,
    )
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    var unregisterShutdown: (() -> Unit)? = null
    return try {
        host.ensureMcpConnected()
        val handle = LoopOrchestrator.resume(
            host = host,
            runId = runId,
            loopsRootDir = config.loopsRootDir,
            startPaused = false,
            scope = scope,
            debugSessionParamsOverride = parsed.debugSessionParams,
        )
        unregisterShutdown = config.onRegisterShutdown?.invoke {
            runCatching { handle.stop("Interrupted by shutdown signal") }
            runCatching { handle.awaitCompletion() }
            runCatching { host.close() }
        }
        streamLoopHandleOutput(handle, jsonMode = parsed.jsonMode, writeStdout = writeStdout, writeStderr = writeStderr)
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Throwable) {
        writeStderr("Loop resume error: ${t.message ?: t}\n")
        1
    } finally {
        runCatching { unregisterShutdown?.invoke() }
        scope.cancel()
        host.close()
    }
}

private data class ParsedLoopFlags(
    val spec: String? = null,
    val goal: String = "",
    val modelSpec: String? = null,
    val maxIterations: Int? = null,
    val verifierCommand: String? = null,
    val runId: String? = null,
    val jsonMode: Boolean = false,
    val printPlan: Boolean = false,
    val startPaused: Boolean = false,
    val trustProject: Boolean? = null,
    val debugSessionParams: Boolean? = null,
    val error: String? = null,
)

private fun parseLoopRunFlags(args: List<String>, forcedSpec: String?): ParsedLoopFlags {
    var spec: String? = forcedSpec
    val positional = mutableListOf<String>()
    var modelSpec: String? = null
    var maxIterations: Int? = null
    var verifierCommand: String? = null
    var runId: String? = null
    var jsonMode = false
    var printPlan = false
    var startPaused = false
    var trustProject: Boolean? = null
    var debugSessionParams: Boolean? = null
    var error: String? = null

    var i = 0
    while (i < args.size) {
        val a = args[i]
        fun nextVal(flag: String): String? {
            if (i + 1 >= args.size) {
                error = "$flag requires a value"
                return null
            }
            return args[++i]
        }
        when (a) {
            "--json" -> jsonMode = true
            "--print-plan" -> printPlan = true
            "--paused" -> startPaused = true
            "--trust-project" -> trustProject = true
            "--no-trust-project" -> trustProject = false
            "--debug-sessions" -> debugSessionParams = true
            "--no-debug-sessions" -> debugSessionParams = false
            "--model", "-m" -> modelSpec = nextVal(a)
            "--verifier" -> verifierCommand = nextVal(a)
            "--run-id" -> runId = nextVal(a)
            "--max-iterations" -> {
                val raw = nextVal(a)
                if (raw != null) {
                    maxIterations = raw.toIntOrNull() ?: run {
                        error = "Invalid --max-iterations '$raw'"
                        null
                    }
                }
            }
            "--mode" -> {
                val raw = nextVal(a)?.lowercase()
                when (raw) {
                    "json" -> jsonMode = true
                    "text" -> jsonMode = false
                    null -> Unit
                    else -> error = "Invalid --mode '$raw' for pik loop (expected text or json)"
                }
            }
            else -> {
                if (a.startsWith("-")) {
                    error = "Unknown option: $a"
                } else if (spec == null) {
                    spec = a
                } else {
                    positional += a
                }
            }
        }
        i++
    }
    return ParsedLoopFlags(
        spec = spec,
        goal = positional.joinToString(" "),
        modelSpec = modelSpec,
        maxIterations = maxIterations,
        verifierCommand = verifierCommand,
        runId = runId,
        jsonMode = jsonMode,
        printPlan = printPlan,
        startPaused = startPaused,
        trustProject = trustProject,
        debugSessionParams = debugSessionParams,
        error = error,
    )
}

private fun formatCost(cost: Double): String {
    val cents = kotlin.math.round(cost * 10_000.0).toLong()
    val whole = cents / 10_000L
    val frac = (cents % 10_000L).toString().padStart(4, '0')
    return "$whole.$frac"
}

public fun formatLoopCliHelp(): String = """
pik loop - Multi-session & multi-role autonomous loop orchestration

Usage:
  pik loop run <preset|plan.json> [goal...] [options]
  pik loop self [goal...] [options]
  pik loop ring [goal...] [options]
  pik loop phased [goal...] [options]
  pik loop parallel [goal...] [options]
  pik loop fork-join [goal...] [options]
  pik loop resume <runId> [--mode text|json] [--trust-project]
  pik loop status <runId> [--json]
  pik loop list [--json]
  pik loop validate <preset|plan.json> [--print-plan] [--json] [--trust-project]

Presets & Shorthands:
  self                        Fresh-session self-loop (Ralph Loop)
  ring[:a,b,c]                Multi-role rotating pipeline with review approval/rejection
  phased[:dev,qa]             Nested stage self-loops ((dev* -> qa*)*)
  parallel[:coder,auditor]    Parallel dual self-loops with OnMailbox wake-up
  parallel-worktree[:a,b]     Parallel dual self-loops with Git Worktree + FollowTrack
  fork-join                   Parallel explorers converging into a judge step

Options:
  -m, --model <spec>          Default model override (provider/modelId)
      --max-iterations <n>    Override maximum iterations
      --verifier <cmd>        Shell verification command gating DONE/APPROVED
      --mode <text|json>      Output format (json emits NDJSON LoopEvents)
      --json                  Shortcut for JSON output
      --print-plan            Print resolved canonical LoopPlan JSON and exit
      --run-id <id>           Explicit run identifier
      --debug-sessions        Inspect & dump every new step session's resolved parameters to <runDir>/debug/
      --trust-project         Allow project-local .pik/loops/*.json and shell verifiers
""".trimIndent()
