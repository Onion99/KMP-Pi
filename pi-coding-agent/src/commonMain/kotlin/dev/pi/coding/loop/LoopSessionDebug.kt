package dev.pi.coding.loop

import dev.pi.agent.asLlmOrNull
import dev.pi.ai.model.ThinkingLevel
import dev.pi.ai.model.isCliBackend
import dev.pi.ai.util.getCurrentSystemPrompt
import dev.pi.cli.config.CliBackendsSettings
import dev.pi.cli.config.CliEnvPolicy
import dev.pi.cli.config.CliMcpMode
import dev.pi.cli.config.CliPermissionPolicy
import dev.pi.cli.config.CliProtocolMode
import dev.pi.coding.runtime.AgentSession
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.math.roundToInt

/**
 * How [TrackSessionManager] obtained or rolled over the [AgentSession] backing a Loop step.
 */
@Serializable
public enum class SessionAcquisitionMode {
    @SerialName("created_new")
    CREATED_NEW,

    @SerialName("fresh_warm_shell_reset")
    FRESH_WARM_SHELL_RESET,

    @SerialName("reused_role")
    REUSED_ROLE,

    @SerialName("reused_role_rolled_over_max_steps")
    REUSED_ROLE_ROLLED_OVER_MAX_STEPS,

    @SerialName("reused_role_rolled_over_context_ratio")
    REUSED_ROLE_ROLLED_OVER_CONTEXT_RATIO,

    @SerialName("reopened_from_disk")
    REOPENED_FROM_DISK,
}

/**
 * Complete resolved parameter snapshot captured right before a Loop step invokes `session.prompt(...)`
 * when `settings.loopDebugSessionParams` is enabled.
 */
@Serializable
public data class LoopStepSessionDebugSnapshot(
    // Identity & scheduling
    val runId: String,
    val stepRunId: String,
    val trackId: String,
    val nodePath: String,
    val stepId: String,
    val roleId: String,
    val iteration: Int,
    val attempt: Int,
    val maxAttempts: Int,
    val timestampMs: Long,

    // Session lifecycle & policy
    val sessionPolicy: String,
    val acquisitionMode: SessionAcquisitionMode,
    val isEphemeral: Boolean,
    val sessionId: String,
    val sessionFile: String? = null,
    val parentSessionFile: String? = null,
    val stepsOnCurrentSession: Int = 1,
    val contextTokensEstimate: Long = 0L,
    val contextWindow: Int = 0,
    val contextRatio: Double = 0.0,
    val stepTimeoutMs: Long = 0L,
    val onError: StepErrorPolicy = StepErrorPolicy.RETRY_THEN_PAUSE,
    val wasInterruptedPreviously: Boolean = false,

    // Workspace & security isolation
    val effectiveCwd: String,
    val isWorktree: Boolean = false,
    val worktreeBranch: String? = null,
    val commitEachStep: Boolean = false,
    val serializedWorkspaceLock: Boolean = false,
    val readOnly: Boolean = false,
    val roleReadOnly: Boolean = false,
    val workspaceReadOnly: Boolean = false,
    val projectTrusted: Boolean = false,

    // Model & thinking resolution
    val requestedModelSpec: String? = null,
    val requestedProvider: String? = null,
    val requestedCliBackend: String? = null,
    val requestedThinkingLevel: ThinkingLevel? = null,
    val resolvedProvider: String,
    val resolvedModelId: String,
    val resolvedApi: String,
    val resolvedMaxTokens: Int = 0,
    val resolvedThinkingLevel: ThinkingLevel = ThinkingLevel.OFF,
    val isCliBackend: Boolean = false,
    val executesToolsExternally: Boolean = false,

    // CLI backend effective config (never stores secret env/header values)
    val cliCommand: String? = null,
    val cliExtraArgs: List<String> = emptyList(),
    val cliExtraEnvKeys: List<String> = emptyList(),
    val cliDisallowedTools: List<String> = emptyList(),
    val cliRequestedPermission: CliPermissionPolicy? = null,
    val cliEffectivePermission: CliPermissionPolicy? = null,
    val cliProtocol: CliProtocolMode? = null,
    val cliEnvPolicy: CliEnvPolicy? = null,
    val cliMcpMode: CliMcpMode? = null,
    val cliSandbox: Boolean? = null,
    val cliNoServer: Boolean? = null,
    val cliRemoteSessionId: String? = null,
    val cliWireLogFile: String? = null,

    // Tools, MCP & resources
    val noTools: Boolean = false,
    val configuredToolNames: List<String>? = null,
    val effectiveToolNames: List<String> = emptyList(),
    val enableMcp: Boolean = false,
    val forwardedMcpServers: List<String> = emptyList(),
    val contextFiles: List<String> = emptyList(),
    val skills: List<String> = emptyList(),

    // Prompt & context payload metrics
    val hasCustomSystemPrompt: Boolean = false,
    val appendSystemPromptCount: Int = 0,
    val systemPromptChars: Int = 0,
    val stepPromptChars: Int = 0,
    val stepPromptMaxChars: Int = LoopPromptAssembler.MAX_TOTAL_PROMPT_CHARS,
    val handoffFilePath: String? = null,
    val hasPreviousHandoff: Boolean = false,
    val previousHandoffFrom: String? = null,
    val readSlots: List<String> = emptyList(),
    val writeSlot: String? = null,
    val blackboardKeys: List<String> = emptyList(),
    val consumeMailbox: String? = null,
    val publishToMailbox: String? = null,
    val peekedMailCount: Int = 0,
    val deliveredMailCount: Int = 0,
    val pendingDirectivesCount: Int = 0,
    val gitSummaryChars: Int = 0,
    val verifierCommand: String? = null,
    val verifierTimeoutMs: Long? = null,

    // Full payloads + dump paths
    val systemPrompt: String = "",
    val assembledPrompt: String = "",
    val dumpFile: String? = null,
    val readableDumpFile: String? = null,
)

internal val LoopDebugPrettyJson: Json = Json {
    prettyPrint = true
    encodeDefaults = true
    ignoreUnknownKeys = true
}

public object LoopSessionDebugFormatter {

    private val sensitiveArgNameTokens: List<String> = listOf(
        "key",
        "token",
        "secret",
        "password",
        "passwd",
        "auth",
        "bearer",
        "credential",
    )

    public fun formatSessionPolicy(policy: SessionPolicy): String = when (policy) {
        SessionPolicy.Fresh -> "fresh"
        is SessionPolicy.ReuseRole -> buildString {
            append("reuse_role(")
            val parts = mutableListOf<String>()
            policy.maxStepsPerSession?.let { parts += "maxSteps=$it" }
            policy.maxContextRatio?.let { parts += "maxCtx=${formatPercent(it)}" }
            append(parts.joinToString(", "))
            append(')')
        }
    }

    public fun formatAcquisitionTag(mode: SessionAcquisitionMode): String = when (mode) {
        SessionAcquisitionMode.CREATED_NEW -> "created_new"
        SessionAcquisitionMode.FRESH_WARM_SHELL_RESET -> "fresh_warm_shell_reset"
        SessionAcquisitionMode.REUSED_ROLE -> "reused_role"
        SessionAcquisitionMode.REUSED_ROLE_ROLLED_OVER_MAX_STEPS -> "rolled_over(maxSteps)"
        SessionAcquisitionMode.REUSED_ROLE_ROLLED_OVER_CONTEXT_RATIO -> "rolled_over(ctxRatio)"
        SessionAcquisitionMode.REOPENED_FROM_DISK -> "reopened_from_disk"
    }

    public fun redactExtraArgs(args: List<String>): List<String> {
        if (args.isEmpty()) return emptyList()
        val out = ArrayList<String>(args.size)
        var redactNext = false
        for (arg in args) {
            if (redactNext) {
                out += "<redacted>"
                redactNext = false
                continue
            }
            val eqIdx = arg.indexOf('=')
            if (eqIdx > 0) {
                val keyPart = arg.substring(0, eqIdx).lowercase()
                if (sensitiveArgNameTokens.any { it in keyPart }) {
                    out += "${arg.substring(0, eqIdx)}=<redacted>"
                    continue
                }
            }
            val lower = arg.lowercase()
            if (lower.startsWith("-") && sensitiveArgNameTokens.any { it in lower }) {
                out += arg
                redactNext = true
                continue
            }
            out += arg
        }
        return out
    }

    public fun buildSnapshot(
        runId: String,
        stepRunId: String,
        trackId: String,
        nodePath: String,
        step: LoopNode.Step,
        role: RoleSpec,
        iteration: Int,
        attempt: Int,
        maxAttempts: Int,
        timestampMs: Long,
        workspace: AllocatedWorkspace,
        serializedWorkspaceLock: Boolean,
        projectTrusted: Boolean,
        stepTimeoutMs: Long,
        wasInterruptedPreviously: Boolean,
        acquired: TrackSessionManager.AcquiredStepSession,
        cliSettings: CliBackendsSettings,
        assembledPrompt: AssembledStepPrompt,
        handoffFilePath: String?,
        previousHandoff: HandoffPacket?,
        blackboard: Map<String, BlackboardEntry>,
        peekedMailCount: Int,
        pendingDirectivesCount: Int,
        gitSummary: String?,
    ): LoopStepSessionDebugSnapshot {
        val session = acquired.session
        val model = session.model
        val isReadOnly = role.readOnly || workspace.readOnly
        val ctxWindow = model.contextWindow.coerceAtLeast(1)
        val ctxEst = session.currentContextTokenEstimate()
        val ctxRatio = (ctxEst.toDouble() / ctxWindow.toDouble()).coerceAtLeast(0.0)
        val isCli = model.isCliBackend
        // External CLI backends (e.g. agy-cli / codex-cli / claude-cli) discover workspace AGENTS.md & skills
        // natively and only receive the explicit role systemPrompt + appendSystemPrompt over the wire.
        val systemPrompt = if (isCli) {
            buildList {
                role.systemPrompt?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
                for (extra in role.appendSystemPrompt) {
                    extra.trim().takeIf { it.isNotEmpty() }?.let { add(it) }
                }
            }.joinToString("\n\n")
        } else {
            getCurrentSystemPrompt(session.messages.mapNotNull { it.asLlmOrNull() })
        }
        val cliCfg = if (isCli) cliSettings.configForProvider(model.provider) else null
        val effectiveCliProtocol = if (isCli) (session.cliProtocolOverride ?: cliCfg?.protocol) else null
        val effectiveCliPerm = if (isCli) session.effectiveCliPermissionPolicy() else null
        val remoteBindingId = if (isCli) session.currentCliBinding(model.provider)?.remoteSessionId else null

        val relevantBlackboardKeys = if (step.readSlots.isNotEmpty()) {
            step.readSlots.filter { it in blackboard }
        } else {
            blackboard.keys.take(8)
        }

        return LoopStepSessionDebugSnapshot(
            runId = runId,
            stepRunId = stepRunId,
            trackId = trackId,
            nodePath = nodePath,
            stepId = step.id,
            roleId = role.id,
            iteration = iteration,
            attempt = attempt,
            maxAttempts = maxAttempts,
            timestampMs = timestampMs,
            sessionPolicy = formatSessionPolicy(step.sessionPolicy),
            acquisitionMode = acquired.acquisitionMode,
            isEphemeral = acquired.isEphemeral,
            sessionId = session.sessionId,
            sessionFile = session.sessionFile,
            parentSessionFile = acquired.parentSessionFile,
            stepsOnCurrentSession = acquired.stepsOnCurrentSession,
            contextTokensEstimate = ctxEst,
            contextWindow = model.contextWindow,
            contextRatio = ctxRatio,
            stepTimeoutMs = stepTimeoutMs,
            onError = step.onError,
            wasInterruptedPreviously = wasInterruptedPreviously,
            effectiveCwd = workspace.effectiveCwd,
            isWorktree = workspace.isWorktree,
            worktreeBranch = workspace.branchName,
            commitEachStep = workspace.commitEachStep,
            serializedWorkspaceLock = serializedWorkspaceLock,
            readOnly = isReadOnly,
            roleReadOnly = role.readOnly,
            workspaceReadOnly = workspace.readOnly,
            projectTrusted = projectTrusted,
            requestedModelSpec = role.modelSpec,
            requestedProvider = role.provider,
            requestedCliBackend = role.cliBackend,
            requestedThinkingLevel = role.thinkingLevel,
            resolvedProvider = model.provider,
            resolvedModelId = model.id,
            resolvedApi = model.api,
            resolvedMaxTokens = model.maxTokens,
            resolvedThinkingLevel = session.thinkingLevel,
            isCliBackend = isCli,
            executesToolsExternally = session.agent.activeCapabilities.executesToolsExternally,
            cliCommand = cliCfg?.command,
            cliExtraArgs = cliCfg?.let { redactExtraArgs(it.extraArgs) }.orEmpty(),
            cliExtraEnvKeys = cliCfg?.extraEnv?.keys?.sorted().orEmpty(),
            cliDisallowedTools = cliCfg?.disallowedTools.orEmpty(),
            cliRequestedPermission = role.cliPermission,
            cliEffectivePermission = effectiveCliPerm,
            cliProtocol = effectiveCliProtocol,
            cliEnvPolicy = if (isCli) cliSettings.envPolicy else null,
            cliMcpMode = if (isCli) cliSettings.mcpMode else null,
            cliSandbox = cliCfg?.sandbox,
            cliNoServer = cliCfg?.noServer,
            cliRemoteSessionId = remoteBindingId,
            cliWireLogFile = acquired.cliWireLogFile,
            noTools = role.noTools,
            configuredToolNames = role.toolNames,
            effectiveToolNames = session.tools.map { it.name },
            enableMcp = acquired.effectiveEnableMcp,
            forwardedMcpServers = session.forwardedMcpServers.map { "${it.name}(${it.transport})" },
            contextFiles = session.resources.contextFiles.map { it.path },
            skills = session.resources.skills.map { it.name },
            hasCustomSystemPrompt = role.systemPrompt != null,
            appendSystemPromptCount = role.appendSystemPrompt.size,
            systemPromptChars = systemPrompt.length,
            stepPromptChars = assembledPrompt.text.length,
            stepPromptMaxChars = LoopPromptAssembler.MAX_TOTAL_PROMPT_CHARS,
            handoffFilePath = handoffFilePath,
            hasPreviousHandoff = previousHandoff != null,
            previousHandoffFrom = previousHandoff?.let { "${it.stepId}(${it.verdict})" },
            readSlots = step.readSlots,
            writeSlot = step.writeSlot,
            blackboardKeys = relevantBlackboardKeys,
            consumeMailbox = step.consumeMailbox,
            publishToMailbox = step.publishToMailbox,
            peekedMailCount = peekedMailCount,
            deliveredMailCount = assembledPrompt.deliveredMailIds.size,
            pendingDirectivesCount = pendingDirectivesCount,
            gitSummaryChars = gitSummary?.length ?: 0,
            verifierCommand = step.verifier?.command,
            verifierTimeoutMs = step.verifier?.timeoutMs,
            systemPrompt = systemPrompt,
            assembledPrompt = assembledPrompt.text,
        )
    }

    public fun formatOneLineSummary(s: LoopStepSessionDebugSnapshot): String {
        val permTag = if (s.readOnly) "RO" else "RW"
        val cliTag = if (s.isCliBackend) {
            " cli=${s.cliProtocol?.name?.lowercase() ?: "-"}/${s.cliEffectivePermission?.name?.lowercase() ?: "-"}"
        } else {
            ""
        }
        val dumpTag = (s.readableDumpFile ?: s.dumpFile)?.let { " dump=${shortFileName(it)}" }.orEmpty()
        return "[${s.trackId}/${s.roleId}/${s.stepId}#${s.iteration}] " +
            "${formatAcquisitionTag(s.acquisitionMode)} · " +
            "${s.resolvedProvider}/${s.resolvedModelId}(${s.resolvedThinkingLevel.name.lowercase()})$cliTag · " +
            "$permTag tools=${s.effectiveToolNames.size} mcp=${if (s.enableMcp) s.forwardedMcpServers.size else 0} · " +
            "sys=${s.systemPromptChars}ch prompt=${s.stepPromptChars}/${s.stepPromptMaxChars}ch$dumpTag"
    }

    public fun formatCompactLines(s: LoopStepSessionDebugSnapshot): List<String> {
        val lines = ArrayList<String>(4)
        val shortSess = s.sessionId.take(12)
        val ctxPct = formatPercent(s.contextRatio)
        val timeoutSec = s.stepTimeoutMs / 1_000L
        val attemptTag = if (s.maxAttempts > 1 || s.attempt > 1) " try=${s.attempt}/${s.maxAttempts}" else ""
        lines += "[debug] acq=${formatAcquisitionTag(s.acquisitionMode)} policy=${s.sessionPolicy} sess=$shortSess (#${s.stepsOnCurrentSession} ctx=${s.contextTokensEstimate}/${s.contextWindow} $ctxPct) timeout=${timeoutSec}s$attemptTag"

        val backendTag = if (s.isCliBackend) {
            val cmd = s.cliCommand ?: s.resolvedProvider
            val proto = s.cliProtocol?.name?.lowercase() ?: "auto"
            val perm = s.cliEffectivePermission?.name?.lowercase() ?: "-"
            val env = s.cliEnvPolicy?.name?.lowercase() ?: "-"
            val mcp = s.cliMcpMode?.name?.lowercase() ?: "-"
            val remote = s.cliRemoteSessionId?.take(10)?.let { " remote=$it" }.orEmpty()
            "cli[$cmd $proto/$perm env=$env mcp=$mcp$remote]"
        } else {
            "local[${s.resolvedApi}]"
        }
        val reqOverride = listOfNotNull(
            s.requestedModelSpec?.let { "spec=$it" },
            s.requestedProvider?.let { "prov=$it" },
            s.requestedCliBackend?.let { "cli=$it" },
        ).takeIf { it.isNotEmpty() }?.joinToString(",")?.let { " (req:$it)" }.orEmpty()
        lines += "model=${s.resolvedProvider}/${s.resolvedModelId} think=${s.resolvedThinkingLevel.name.lowercase()} $backendTag$reqOverride"

        val permTag = if (s.readOnly) "RO" else "RW"
        val wtTag = s.worktreeBranch?.let { " wt:$it" }.orEmpty()
        val toolsPreview = when {
            s.noTools -> "none(noTools)"
            s.effectiveToolNames.isEmpty() -> if (s.executesToolsExternally) "external" else "0"
            else -> {
                val head = s.effectiveToolNames.take(5).joinToString(",")
                val more = if (s.effectiveToolNames.size > 5) "+${s.effectiveToolNames.size - 5}" else ""
                "${s.effectiveToolNames.size}[$head$more]"
            }
        }
        val mcpTag = if (s.enableMcp) "on(${s.forwardedMcpServers.size})" else "off"
        lines += "cwd=${s.effectiveCwd} [$permTag$wtTag] tools=$toolsPreview mcp=$mcpTag ctxFiles=${s.contextFiles.size} skills=${s.skills.size}"

        val mailPart = if (s.consumeMailbox != null || s.peekedMailCount > 0) {
            " mail=${s.deliveredMailCount}/${s.peekedMailCount}"
        } else {
            ""
        }
        val handoffPart = s.previousHandoffFrom?.let { " prev=$it" }.orEmpty()
        val dumpPart = (s.readableDumpFile ?: s.dumpFile)?.let { " dump=$it" }.orEmpty()
        lines += "prompt: sys=${s.systemPromptChars}ch step=${s.stepPromptChars}/${s.stepPromptMaxChars}ch bb=${s.blackboardKeys.size} dir=${s.pendingDirectivesCount} git=${s.gitSummaryChars}ch$mailPart$handoffPart$dumpPart"
        return lines
    }

    public fun formatDetailedReport(
        s: LoopStepSessionDebugSnapshot,
        maxPromptPreviewChars: Int = 1_800,
    ): String = buildString {
        appendLine("Loop Session Debug — [${s.trackId}] ${s.stepId}#${s.iteration} (role=${s.roleId}, stepRunId=${s.stepRunId})")
        appendLine("  Node / Attempt : ${s.nodePath} · attempt ${s.attempt}/${s.maxAttempts} · interruptedPrev=${s.wasInterruptedPreviously}")
        appendLine("  Session Policy : ${s.sessionPolicy} · acquisition=${formatAcquisitionTag(s.acquisitionMode)} · ephemeral=${s.isEphemeral}")
        appendLine("  Session State  : id=${s.sessionId} · stepsOnSession=${s.stepsOnCurrentSession} · ctx=${s.contextTokensEstimate}/${s.contextWindow} (${formatPercent(s.contextRatio)})")
        appendLine("  Session Files  : file=${s.sessionFile ?: "(in-memory)"} · parent=${s.parentSessionFile ?: "-"}")
        appendLine("  Timeout / Err  : timeout=${s.stepTimeoutMs}ms · onError=${s.onError}")
        appendLine("  Workspace      : cwd=${s.effectiveCwd} · readOnly=${s.readOnly} (role=${s.roleReadOnly}, ws=${s.workspaceReadOnly}) · trusted=${s.projectTrusted}")
        if (s.isWorktree || s.serializedWorkspaceLock) {
            appendLine("  Worktree/Lock  : isWorktree=${s.isWorktree} · branch=${s.worktreeBranch ?: "-"} · commitEachStep=${s.commitEachStep} · serializedLock=${s.serializedWorkspaceLock}")
        }
        appendLine("  Model Resolved : ${s.resolvedProvider}/${s.resolvedModelId} (api=${s.resolvedApi}, maxTokens=${s.resolvedMaxTokens}, thinking=${s.resolvedThinkingLevel.name.lowercase()})")
        if (s.requestedModelSpec != null || s.requestedProvider != null || s.requestedCliBackend != null || s.requestedThinkingLevel != null) {
            appendLine("  Model Requested: spec=${s.requestedModelSpec ?: "-"} · provider=${s.requestedProvider ?: "-"} · cliBackend=${s.requestedCliBackend ?: "-"} · thinking=${s.requestedThinkingLevel?.name?.lowercase() ?: "-"}")
        }
        if (s.isCliBackend) {
            appendLine("  CLI Backend    : cmd=${s.cliCommand ?: "-"} · protocol=${s.cliProtocol?.name?.lowercase() ?: "-"} · permission=${s.cliEffectivePermission?.name?.lowercase() ?: "-"} (role=${s.cliRequestedPermission?.name?.lowercase() ?: "-"})")
            appendLine("  CLI Policy     : env=${s.cliEnvPolicy?.name?.lowercase() ?: "-"} · mcpMode=${s.cliMcpMode?.name?.lowercase() ?: "-"} · sandbox=${s.cliSandbox} · noServer=${s.cliNoServer} · remoteSession=${s.cliRemoteSessionId ?: "-"}")
            if (s.cliExtraArgs.isNotEmpty()) appendLine("  CLI Extra Args : ${s.cliExtraArgs.joinToString(" ")}")
            if (s.cliExtraEnvKeys.isNotEmpty()) appendLine("  CLI Extra Env  : keys=[${s.cliExtraEnvKeys.joinToString(", ")}]")
            if (s.cliDisallowedTools.isNotEmpty()) appendLine("  CLI Disallowed : ${s.cliDisallowedTools.joinToString(", ")}")
            if (!s.cliWireLogFile.isNullOrBlank()) appendLine("  CLI Wire Log   : ${s.cliWireLogFile}")
        }
        appendLine("  Tools          : noTools=${s.noTools} · external=${s.executesToolsExternally} · configured=${s.configuredToolNames?.joinToString(",") ?: "(default)"} · effective(${s.effectiveToolNames.size})=[${s.effectiveToolNames.joinToString(", ")}]")
        appendLine("  MCP            : enabled=${s.enableMcp} · forwarded(${s.forwardedMcpServers.size})=[${s.forwardedMcpServers.joinToString(", ")}]")
        appendLine("  Resources      : contextFiles(${s.contextFiles.size})=[${s.contextFiles.joinToString(", ")}] · skills(${s.skills.size})=[${s.skills.joinToString(", ")}]")
        appendLine("  Prompt Budget  : system=${s.systemPromptChars}ch (custom=${s.hasCustomSystemPrompt}, append=${s.appendSystemPromptCount}) · step=${s.stepPromptChars}/${s.stepPromptMaxChars}ch · git=${s.gitSummaryChars}ch")
        appendLine("  Loop Context   : prevHandoff=${s.previousHandoffFrom ?: "-"} · handoffFile=${s.handoffFilePath ?: "-"} · bb(${s.blackboardKeys.size})=[${s.blackboardKeys.joinToString(", ")}] · mail=${s.deliveredMailCount}/${s.peekedMailCount} (${s.consumeMailbox ?: "-"} -> ${s.publishToMailbox ?: "-"}) · directives=${s.pendingDirectivesCount}")
        if (!s.verifierCommand.isNullOrBlank()) {
            appendLine("  Verifier       : `${s.verifierCommand}` (timeout=${s.verifierTimeoutMs ?: 0L}ms)")
        }
        if (!s.readableDumpFile.isNullOrBlank() || !s.dumpFile.isNullOrBlank()) {
            appendLine("  Dump Files     : md=${s.readableDumpFile ?: "-"} · json=${s.dumpFile ?: "-"}")
        }
        if (s.systemPrompt.isNotBlank()) {
            appendLine("  --- System Prompt (${s.systemPromptChars} chars) ---")
            appendLine(previewPayload(s.systemPrompt, maxPromptPreviewChars))
        }
        if (s.assembledPrompt.isNotBlank()) {
            appendLine("  --- Assembled Step Prompt (${s.stepPromptChars} chars) ---")
            appendLine(previewPayload(s.assembledPrompt, maxPromptPreviewChars))
        }
    }.trimEnd()

    public fun formatMarkdownDump(s: LoopStepSessionDebugSnapshot): String = buildString(
        2048 + s.systemPrompt.length + s.assembledPrompt.length,
    ) {
        appendLine("# Loop Step Session Debug: `${s.stepId}` (#${s.iteration})")
        appendLine()
        appendLine("| Field | Value |")
        appendLine("| --- | --- |")
        fun row(k: String, v: Any?) {
            val safe = (v?.toString() ?: "-").replace("\r", "").replace("\n", " ").replace("|", "\\|")
            appendLine("| $k | `$safe` |")
        }
        row("runId", s.runId)
        row("stepRunId", s.stepRunId)
        row("trackId", s.trackId)
        row("nodePath", s.nodePath)
        row("stepId", s.stepId)
        row("roleId", s.roleId)
        row("iteration", s.iteration)
        row("attempt", "${s.attempt}/${s.maxAttempts}")
        row("timestampMs", s.timestampMs)
        row("sessionPolicy", s.sessionPolicy)
        row("acquisitionMode", formatAcquisitionTag(s.acquisitionMode))
        row("isEphemeral", s.isEphemeral)
        row("sessionId", s.sessionId)
        row("sessionFile", s.sessionFile)
        row("parentSessionFile", s.parentSessionFile)
        row("stepsOnCurrentSession", s.stepsOnCurrentSession)
        row("contextEstimate", "${s.contextTokensEstimate} / ${s.contextWindow} (${formatPercent(s.contextRatio)})")
        row("stepTimeoutMs", s.stepTimeoutMs)
        row("onError", s.onError)
        row("wasInterruptedPreviously", s.wasInterruptedPreviously)
        row("effectiveCwd", s.effectiveCwd)
        row("isWorktree", s.isWorktree)
        row("worktreeBranch", s.worktreeBranch)
        row("commitEachStep", s.commitEachStep)
        row("serializedWorkspaceLock", s.serializedWorkspaceLock)
        row("readOnly", "${s.readOnly} (role=${s.roleReadOnly}, workspace=${s.workspaceReadOnly})")
        row("projectTrusted", s.projectTrusted)
        row("requestedModelSpec", s.requestedModelSpec)
        row("requestedProvider", s.requestedProvider)
        row("requestedCliBackend", s.requestedCliBackend)
        row("requestedThinkingLevel", s.requestedThinkingLevel)
        row("resolvedModel", "${s.resolvedProvider}/${s.resolvedModelId}")
        row("resolvedApi", s.resolvedApi)
        row("resolvedMaxTokens", s.resolvedMaxTokens)
        row("resolvedThinkingLevel", s.resolvedThinkingLevel)
        row("isCliBackend", s.isCliBackend)
        row("executesToolsExternally", s.executesToolsExternally)
        if (s.isCliBackend) {
            row("cliCommand", s.cliCommand)
            row("cliExtraArgs", s.cliExtraArgs.joinToString(" "))
            row("cliExtraEnvKeys", s.cliExtraEnvKeys.joinToString(", "))
            row("cliDisallowedTools", s.cliDisallowedTools.joinToString(", "))
            row("cliRequestedPermission", s.cliRequestedPermission)
            row("cliEffectivePermission", s.cliEffectivePermission)
            row("cliProtocol", s.cliProtocol)
            row("cliEnvPolicy", s.cliEnvPolicy)
            row("cliMcpMode", s.cliMcpMode)
            row("cliSandbox", s.cliSandbox)
            row("cliNoServer", s.cliNoServer)
            row("cliRemoteSessionId", s.cliRemoteSessionId)
            row("cliWireLogFile", s.cliWireLogFile)
        }
        row("noTools", s.noTools)
        row("configuredToolNames", s.configuredToolNames?.joinToString(", "))
        row("effectiveToolNames", s.effectiveToolNames.joinToString(", "))
        row("enableMcp", s.enableMcp)
        row("forwardedMcpServers", s.forwardedMcpServers.joinToString(", "))
        row("contextFiles", s.contextFiles.joinToString(", "))
        row("skills", s.skills.joinToString(", "))
        row("hasCustomSystemPrompt", s.hasCustomSystemPrompt)
        row("appendSystemPromptCount", s.appendSystemPromptCount)
        row("systemPromptChars", s.systemPromptChars)
        row("stepPromptChars", "${s.stepPromptChars} / ${s.stepPromptMaxChars}")
        row("handoffFilePath", s.handoffFilePath)
        row("previousHandoffFrom", s.previousHandoffFrom)
        row("readSlots", s.readSlots.joinToString(", "))
        row("writeSlot", s.writeSlot)
        row("blackboardKeys", s.blackboardKeys.joinToString(", "))
        row("consumeMailbox", s.consumeMailbox)
        row("publishToMailbox", s.publishToMailbox)
        row("mailboxDelivery", "${s.deliveredMailCount} / ${s.peekedMailCount}")
        row("pendingDirectivesCount", s.pendingDirectivesCount)
        row("gitSummaryChars", s.gitSummaryChars)
        row("verifierCommand", s.verifierCommand)
        row("verifierTimeoutMs", s.verifierTimeoutMs)
        row("dumpFile", s.dumpFile)

        appendLine()
        appendLine("## System Prompt (${s.systemPromptChars} chars)")
        appendLine()
        appendLine("````text")
        appendLine(s.systemPrompt)
        appendLine("````")
        appendLine()
        appendLine("## Assembled Step Prompt (${s.stepPromptChars} chars)")
        appendLine()
        appendLine("````text")
        appendLine(s.assembledPrompt)
        appendLine("````")
    }

    private fun previewPayload(text: String, maxChars: Int): String {
        val trimmed = text.trimEnd()
        if (trimmed.length <= maxChars) return trimmed
        return trimmed.take(maxChars) + "\n... (truncated ${trimmed.length - maxChars} chars; see dump file for full content)"
    }

    private fun shortFileName(path: String): String {
        val slash = maxOf(path.lastIndexOf('/'), path.lastIndexOf('\\'))
        return if (slash >= 0 && slash + 1 < path.length) path.substring(slash + 1) else path
    }

    private fun formatPercent(ratio: Double): String {
        val pct = (ratio * 100.0).roundToInt().coerceIn(0, 999)
        return "$pct%"
    }
}
