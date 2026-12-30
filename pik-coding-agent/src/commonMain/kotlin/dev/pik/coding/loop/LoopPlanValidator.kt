package dev.pik.coding.loop

import dev.pik.cli.config.CliPermissionPolicy
import dev.pik.coding.platform.FileSystem
import dev.pik.coding.platform.defaultFileSystem
import kotlinx.serialization.Serializable

@Serializable
public enum class ValidationSeverity {
    ERROR,
    WARNING,
}

@Serializable
public data class LoopValidationIssue(
    val severity: ValidationSeverity,
    val code: String,
    val path: String,
    val message: String,
)

@Serializable
public data class LoopValidationResult(
    val issues: List<LoopValidationIssue>,
) {
    public val isValid: Boolean get() = issues.none { it.severity == ValidationSeverity.ERROR }
    public val errors: List<LoopValidationIssue> get() = issues.filter { it.severity == ValidationSeverity.ERROR }
    public val warnings: List<LoopValidationIssue> get() = issues.filter { it.severity == ValidationSeverity.WARNING }
}

public object LoopPlanValidator {
    private val SAFE_GIT_REF_REGEX = Regex("^[A-Za-z0-9._/-]+$")
    private val SAFE_ID_REGEX = Regex("^[A-Za-z0-9._-]+$")
    private val WRITE_TOOL_NAMES = setOf("write", "edit", "bash", "powershell")

    public fun validate(
        plan: LoopPlan,
        baseCwd: String,
        projectTrusted: Boolean = true,
        fromProjectConfig: Boolean = false,
        fs: FileSystem = defaultFileSystem(),
    ): LoopValidationResult {
        val issues = mutableListOf<LoopValidationIssue>()

        if (plan.version != CURRENT_LOOP_PLAN_VERSION) {
            issues += error("UNSUPPORTED_VERSION", "plan.version", "Unsupported plan version ${plan.version}; expected $CURRENT_LOOP_PLAN_VERSION")
        }
        if (plan.id.isBlank() || !isSafeId(plan.id)) {
            issues += error("INVALID_PLAN_ID", "plan.id", "Plan id '${plan.id}' must be a safe identifier matching ${SAFE_ID_REGEX.pattern} without path traversal segments")
        }
        if (plan.roles.isEmpty()) {
            issues += error("NO_ROLES", "plan.roles", "Plan must declare at least one role")
        }

        validateGuardrails(plan.guardrails, "plan.guardrails", issues)

        for ((key, role) in plan.roles) {
            val rolePath = "plan.roles.$key"
            if (role.id.isBlank()) {
                issues += error("EMPTY_ROLE_ID", rolePath, "Role id cannot be blank")
            }
            if (role.id != key) {
                issues += warning("ROLE_KEY_MISMATCH", rolePath, "Role map key '$key' differs from role.id '${role.id}'")
            }
            if (fromProjectConfig && !projectTrusted) {
                if (role.cliPermission == CliPermissionPolicy.ACCEPT_EDITS ||
                    role.cliPermission == CliPermissionPolicy.AUTO ||
                    role.cliPermission == CliPermissionPolicy.YOLO
                ) {
                    issues += error(
                        "UNTRUSTED_CLI_PERMISSION",
                        "$rolePath.cliPermission",
                        "Untrusted project loop config cannot escalate role '${role.id}' to ${role.cliPermission}",
                    )
                }
                if (role.enableMcp == true) {
                    issues += error(
                        "UNTRUSTED_MCP_ACCESS",
                        "$rolePath.enableMcp",
                        "Untrusted project loop config cannot enable MCP tools for role '${role.id}'; trust this project first",
                    )
                }
                if (!role.readOnly && !role.noTools) {
                    val configuredTools = role.toolNames ?: listOf("read", "bash", "edit", "write")
                    val dangerousTools = configuredTools.filter { it.lowercase() in WRITE_TOOL_NAMES }
                    if (dangerousTools.isNotEmpty()) {
                        issues += error(
                            "UNTRUSTED_WRITE_TOOLS",
                            "$rolePath.toolNames",
                            "Untrusted project loop config cannot grant write/shell tools ($dangerousTools) to role '${role.id}'; trust this project first or mark role readOnly=true",
                        )
                    }
                }
            }
            if (role.readOnly && role.toolNames != null && role.toolNames.any { it.lowercase() in WRITE_TOOL_NAMES }) {
                issues += warning(
                    "READONLY_WRITE_TOOLS_STRIPPED",
                    "$rolePath.toolNames",
                    "Role '${role.id}' is marked readOnly=true; write tools (${role.toolNames.filter { it.lowercase() in WRITE_TOOL_NAMES }}) will be stripped at runtime",
                )
            }
        }

        val seenNodeIds = HashSet<String>()
        validateNode(
            node = plan.root,
            path = "root",
            plan = plan,
            baseCwd = baseCwd,
            anchorCwd = baseCwd,
            enclosingReadOnly = false,
            projectTrusted = projectTrusted,
            fromProjectConfig = fromProjectConfig,
            seenNodeIds = seenNodeIds,
            ancestorTrackIds = emptySet(),
            fs = fs,
            issues = issues,
        )

        return LoopValidationResult(issues)
    }

    private fun validateNode(
        node: LoopNode,
        path: String,
        plan: LoopPlan,
        baseCwd: String,
        anchorCwd: String,
        enclosingReadOnly: Boolean,
        projectTrusted: Boolean,
        fromProjectConfig: Boolean,
        seenNodeIds: MutableSet<String>,
        ancestorTrackIds: Set<String>,
        fs: FileSystem,
        issues: MutableList<LoopValidationIssue>,
    ) {
        if (node.id.isBlank() || !isSafeId(node.id)) {
            issues += error("INVALID_NODE_ID", "$path.id", "Node id '${node.id}' must be a safe identifier matching ${SAFE_ID_REGEX.pattern} without path traversal segments")
        } else if (!seenNodeIds.add(node.id)) {
            issues += error("DUPLICATE_NODE_ID", "$path.id", "Duplicate node id '${node.id}'")
        }

        when (node) {
            is LoopNode.Step -> {
                val role = plan.roles[node.roleId]
                if (role == null) {
                    issues += error("UNKNOWN_ROLE", "$path.roleId", "Step '${node.id}' references unknown role '${node.roleId}'")
                }
                if (node.sessionPolicy is SessionPolicy.ReuseRole) {
                    val ratio = node.sessionPolicy.maxContextRatio
                    if (ratio != null && (ratio <= 0.0 || ratio > 1.0)) {
                        issues += error("INVALID_CONTEXT_RATIO", "$path.sessionPolicy.maxContextRatio", "maxContextRatio must be in (0.0, 1.0]")
                    }
                    val maxSteps = node.sessionPolicy.maxStepsPerSession
                    if (maxSteps != null && maxSteps <= 0) {
                        issues += error("INVALID_MAX_STEPS", "$path.sessionPolicy.maxStepsPerSession", "maxStepsPerSession must be > 0")
                    }
                }
                if (node.maxStepRetries < 0) {
                    issues += error("INVALID_RETRIES", "$path.maxStepRetries", "maxStepRetries must be >= 0")
                }
                if (node.stepTimeoutMs != null && node.stepTimeoutMs <= 0L) {
                    issues += error("INVALID_STEP_TIMEOUT", "$path.stepTimeoutMs", "stepTimeoutMs must be > 0")
                }
                val verifier = node.verifier
                if (verifier != null) {
                    if (verifier.command.isBlank()) {
                        issues += error("EMPTY_VERIFIER_COMMAND", "$path.verifier.command", "Verifier command cannot be blank")
                    }
                    if (verifier.timeoutMs <= 0L) {
                        issues += error("INVALID_VERIFIER_TIMEOUT", "$path.verifier.timeoutMs", "Verifier timeoutMs must be > 0")
                    }
                    if (fromProjectConfig && !projectTrusted) {
                        issues += error(
                            "UNTRUSTED_SHELL_VERIFIER",
                            "$path.verifier",
                            "Untrusted project loop config cannot run shell verifier '${verifier.command}'",
                        )
                    }
                }
            }

            is LoopNode.Sequence -> {
                if (node.steps.isEmpty()) {
                    issues += error("EMPTY_SEQUENCE", "$path.steps", "Sequence '${node.id}' must contain at least one child node")
                }
                for ((idx, child) in node.steps.withIndex()) {
                    validateNode(child, "$path.steps[$idx]", plan, baseCwd, anchorCwd, enclosingReadOnly, projectTrusted, fromProjectConfig, seenNodeIds, ancestorTrackIds, fs, issues)
                }
            }

            is LoopNode.Repeat -> {
                node.guardrails?.let { validateGuardrails(it, "$path.guardrails", issues) }
                validateTrigger(node.trigger, "$path.trigger", issues)
                validateStopCondition(node.stopWhen, "$path.stopWhen", projectTrusted, fromProjectConfig, issues)
                validateNode(node.body, "$path.body", plan, baseCwd, anchorCwd, enclosingReadOnly, projectTrusted, fromProjectConfig, seenNodeIds, ancestorTrackIds, fs, issues)
            }

            is LoopNode.Branch -> {
                if (node.cases.isEmpty() && node.otherwise == null) {
                    issues += error("EMPTY_BRANCH", path, "Branch '${node.id}' must have at least one case or otherwise")
                }
                for ((k, child) in node.cases) {
                    validateNode(child, "$path.cases[$k]", plan, baseCwd, anchorCwd, enclosingReadOnly, projectTrusted, fromProjectConfig, seenNodeIds, ancestorTrackIds, fs, issues)
                }
                node.otherwise?.let {
                    validateNode(it, "$path.otherwise", plan, baseCwd, anchorCwd, enclosingReadOnly, projectTrusted, fromProjectConfig, seenNodeIds, ancestorTrackIds, fs, issues)
                }
            }

            is LoopNode.Parallel -> {
                if (node.branches.isEmpty()) {
                    issues += error("EMPTY_PARALLEL", "$path.branches", "Parallel '${node.id}' must contain at least one branch")
                }
                val trackIds = LinkedHashSet<String>()
                for ((idx, branch) in node.branches.withIndex()) {
                    val bPath = "$path.branches[$idx]"
                    if (branch.trackId.isBlank() || !isSafeId(branch.trackId)) {
                        issues += error("INVALID_TRACK_ID", "$bPath.trackId", "Track id '${branch.trackId}' must be a safe identifier matching ${SAFE_ID_REGEX.pattern} without path traversal segments")
                    } else if (branch.trackId in ancestorTrackIds) {
                        issues += error("NESTED_DUPLICATE_TRACK_ID", "$bPath.trackId", "Nested parallel branch cannot reuse enclosing trackId '${branch.trackId}'")
                    } else if (!trackIds.add(branch.trackId)) {
                        issues += error("DUPLICATE_TRACK_ID", "$bPath.trackId", "Duplicate trackId '${branch.trackId}' in parallel '${node.id}'")
                    }
                    validateWorkspaceBinding(
                        binding = branch.workspace,
                        path = "$bPath.workspace",
                        baseCwd = baseCwd,
                        anchorCwd = anchorCwd,
                        projectTrusted = projectTrusted,
                        fromProjectConfig = fromProjectConfig,
                        fs = fs,
                        issues = issues,
                    )
                    val (childAnchor, childReadOnly) = resolveBranchStaticContext(branch.workspace, anchorCwd, enclosingReadOnly, fs)
                    validateNode(branch.node, "$bPath.node", plan, baseCwd, childAnchor, childReadOnly, projectTrusted, fromProjectConfig, seenNodeIds, ancestorTrackIds + branch.trackId, fs, issues)
                }
                validateParallelWorkspaces(node, path, plan, anchorCwd, enclosingReadOnly, trackIds, fs, issues)
            }
        }
    }

    private fun resolveBranchStaticContext(
        binding: WorkspaceBinding?,
        anchorCwd: String,
        enclosingReadOnly: Boolean,
        fs: FileSystem,
    ): Pair<String, Boolean> = when (binding) {
        is WorkspaceBinding.ReadOnlyCwd -> anchorCwd to true
        is WorkspaceBinding.CustomCwd -> {
            val nextCwd = if (binding.path.isBlank()) anchorCwd else fs.resolve(anchorCwd, binding.path)
            nextCwd to (enclosingReadOnly || binding.readOnly)
        }
        is WorkspaceBinding.FollowTrack -> anchorCwd to (enclosingReadOnly || binding.readOnly)
        else -> anchorCwd to enclosingReadOnly
    }

    private fun validateWorkspaceBinding(
        binding: WorkspaceBinding?,
        path: String,
        baseCwd: String,
        anchorCwd: String,
        projectTrusted: Boolean,
        fromProjectConfig: Boolean,
        fs: FileSystem,
        issues: MutableList<LoopValidationIssue>,
    ) {
        when (binding) {
            is WorkspaceBinding.GitWorktree -> {
                if (!isSafeGitRef(binding.baseRef)) {
                    issues += error("UNSAFE_GIT_REF", "$path.baseRef", "Invalid or unsafe git baseRef '${binding.baseRef}'")
                }
                if (!isSafeGitRef(binding.branchPrefix)) {
                    issues += error("UNSAFE_GIT_REF", "$path.branchPrefix", "Invalid or unsafe git branchPrefix '${binding.branchPrefix}'")
                }
            }
            is WorkspaceBinding.CustomCwd -> {
                if (binding.path.isBlank()) {
                    issues += error("EMPTY_CUSTOM_CWD", "$path.path", "CustomCwd path cannot be blank")
                } else if (fromProjectConfig && !projectTrusted) {
                    val resolved = fs.resolve(anchorCwd, binding.path)
                    val normBase = normalizeKey(fs.normalize(baseCwd))
                    val normTarget = normalizeKey(resolved)
                    val realBase = normalizeKey(fs.realPath(baseCwd))
                    val realTarget = normalizeKey(fs.realPath(resolved))
                    val insideNorm = normTarget == normBase || normTarget.startsWith("$normBase/")
                    val insideReal = realTarget == realBase || realTarget.startsWith("$realBase/")
                    if (!insideNorm || !insideReal) {
                        issues += error(
                            "UNTRUSTED_CUSTOM_CWD_ESCAPE",
                            "$path.path",
                            "Untrusted project loop config cannot escape workspace '$baseCwd' via CustomCwd '${binding.path}'",
                        )
                    }
                }
            }
            is WorkspaceBinding.FollowTrack -> {
                if (binding.targetTrackId.isBlank()) {
                    issues += error("EMPTY_FOLLOW_TRACK", "$path.targetTrackId", "FollowTrack targetTrackId cannot be blank")
                }
            }
            else -> Unit
        }
    }

    private fun validateParallelWorkspaces(
        parallel: LoopNode.Parallel,
        path: String,
        plan: LoopPlan,
        anchorCwd: String,
        enclosingReadOnly: Boolean,
        trackIds: Set<String>,
        fs: FileSystem,
        issues: MutableList<LoopValidationIssue>,
    ) {
        // Validate FollowTrack references and detect cycles
        val followMap = LinkedHashMap<String, String>()
        for (branch in parallel.branches) {
            val ws = branch.workspace
            if (ws is WorkspaceBinding.FollowTrack) {
                if (ws.targetTrackId !in trackIds) {
                    issues += error(
                        "UNKNOWN_FOLLOW_TRACK",
                        "$path.branches[${branch.trackId}].workspace.targetTrackId",
                        "FollowTrack targets unknown track '${ws.targetTrackId}'",
                    )
                } else if (ws.targetTrackId == branch.trackId) {
                    issues += error(
                        "SELF_FOLLOW_TRACK",
                        "$path.branches[${branch.trackId}].workspace.targetTrackId",
                        "Track '${branch.trackId}' cannot follow itself",
                    )
                } else {
                    followMap[branch.trackId] = ws.targetTrackId
                }
            }
        }
        for (start in followMap.keys) {
            val visited = HashSet<String>()
            var cur: String? = start
            while (cur != null) {
                if (!visited.add(cur)) {
                    issues += error("FOLLOW_TRACK_CYCLE", path, "Cyclic FollowTrack dependency involving track '$start'")
                    break
                }
                cur = followMap[cur]
            }
        }

        // Write conflict detection across branches
        val normalizedBase = normalizeKey(fs.normalize(anchorCwd))
        val writersOnPath = mutableListOf<Pair<String, String>>() // trackId to normalizedPath

        for (branch in parallel.branches) {
            val branchCanWrite = branchHasWriterRole(branch.node, plan)
            val ws = branch.workspace
            val effectiveReadOnly = enclosingReadOnly || when (ws) {
                is WorkspaceBinding.ReadOnlyCwd -> true
                is WorkspaceBinding.CustomCwd -> ws.readOnly
                is WorkspaceBinding.FollowTrack -> ws.readOnly
                else -> false
            }
            if (!branchCanWrite || effectiveReadOnly) continue

            when (ws) {
                is WorkspaceBinding.GitWorktree -> Unit // isolated worktree per track
                is WorkspaceBinding.CustomCwd -> {
                    val target = normalizeKey(fs.resolve(anchorCwd, ws.path))
                    writersOnPath += branch.trackId to target
                }
                is WorkspaceBinding.FollowTrack -> {
                    issues += error(
                        "FOLLOW_TRACK_WRITER",
                        "$path.branches[${branch.trackId}]",
                        "FollowTrack branch '${branch.trackId}' must be readOnly=true to avoid concurrent writes",
                    )
                }
                else -> {
                    if (parallel.workspacePolicy == ParallelWorkspacePolicy.SHARED_IF_SINGLE_WRITER) {
                        writersOnPath += branch.trackId to normalizedBase
                    }
                }
            }
        }

        // Check pairwise overlapping directories among active writers
        for (i in writersOnPath.indices) {
            for (j in i + 1 until writersOnPath.size) {
                val (t1, p1) = writersOnPath[i]
                val (t2, p2) = writersOnPath[j]
                if (pathsOverlap(p1, p2)) {
                    issues += error(
                        "CONCURRENT_WRITE_CONFLICT",
                        path,
                        "Parallel tracks '$t1' ($p1) and '$t2' ($p2) may concurrently write overlapping directories; " +
                            "set workspacePolicy=GIT_WORKTREE_PER_TRACK, SERIALIZE_WORKSPACE_LOCK, separate CustomCwd, or mark one track readOnly",
                    )
                }
            }
        }
    }

    private fun branchHasWriterRole(node: LoopNode, plan: LoopPlan): Boolean = when (node) {
        is LoopNode.Step -> {
            val role = plan.roles[node.roleId]
            role != null && !role.readOnly
        }
        is LoopNode.Sequence -> node.steps.any { branchHasWriterRole(it, plan) }
        is LoopNode.Repeat -> branchHasWriterRole(node.body, plan)
        is LoopNode.Parallel -> node.branches.any { branchHasWriterRole(it.node, plan) }
        is LoopNode.Branch -> node.cases.values.any { branchHasWriterRole(it, plan) } ||
            (node.otherwise?.let { branchHasWriterRole(it, plan) } ?: false)
    }

    private fun validateTrigger(trigger: TriggerPolicy, path: String, issues: MutableList<LoopValidationIssue>) {
        when (trigger) {
            is TriggerPolicy.Immediate -> Unit
            is TriggerPolicy.Cooldown -> if (trigger.delayMs < 0L) {
                issues += error("INVALID_COOLDOWN", "$path.delayMs", "Cooldown delayMs must be >= 0")
            }
            is TriggerPolicy.Interval -> if (trigger.intervalMs <= 0L) {
                issues += error("INVALID_INTERVAL", "$path.intervalMs", "Interval intervalMs must be > 0")
            }
            is TriggerPolicy.OnMailbox -> {
                if (trigger.channel.isBlank()) {
                    issues += error("EMPTY_MAILBOX_CHANNEL", "$path.channel", "OnMailbox channel cannot be blank")
                }
                if (trigger.idleTimeoutMs != null && trigger.idleTimeoutMs <= 0L) {
                    issues += error("INVALID_IDLE_TIMEOUT", "$path.idleTimeoutMs", "OnMailbox idleTimeoutMs must be > 0")
                }
            }
        }
    }

    private fun validateStopCondition(
        condition: StopCondition,
        path: String,
        projectTrusted: Boolean,
        fromProjectConfig: Boolean,
        issues: MutableList<LoopValidationIssue>,
    ) {
        when (condition) {
            is StopCondition.Never -> Unit
            is StopCondition.VerdictEquals -> if (condition.verdict.isBlank()) {
                issues += error("EMPTY_VERDICT", "$path.verdict", "VerdictEquals.verdict cannot be blank")
            }
            is StopCondition.VerdictIn -> if (condition.verdicts.isEmpty()) {
                issues += error("EMPTY_VERDICTS", "$path.verdicts", "VerdictIn.verdicts cannot be empty")
            }
            is StopCondition.BlackboardEquals -> if (condition.key.isBlank()) {
                issues += error("EMPTY_BLACKBOARD_KEY", "$path.key", "BlackboardEquals.key cannot be blank")
            }
            is StopCondition.CommandExitZero -> {
                if (condition.command.isBlank()) {
                    issues += error("EMPTY_STOP_COMMAND", "$path.command", "CommandExitZero.command cannot be blank")
                }
                if (condition.timeoutMs <= 0L) {
                    issues += error("INVALID_STOP_TIMEOUT", "$path.timeoutMs", "CommandExitZero.timeoutMs must be > 0")
                }
                if (fromProjectConfig && !projectTrusted) {
                    issues += error(
                        "UNTRUSTED_STOP_COMMAND",
                        path,
                        "Untrusted project loop config cannot execute stop command '${condition.command}'",
                    )
                }
            }
            is StopCondition.AllOf -> condition.conditions.forEachIndexed { idx, c ->
                validateStopCondition(c, "$path.conditions[$idx]", projectTrusted, fromProjectConfig, issues)
            }
            is StopCondition.AnyOf -> condition.conditions.forEachIndexed { idx, c ->
                validateStopCondition(c, "$path.conditions[$idx]", projectTrusted, fromProjectConfig, issues)
            }
            is StopCondition.Not -> validateStopCondition(condition.condition, "$path.condition", projectTrusted, fromProjectConfig, issues)
        }
    }

    private fun validateGuardrails(g: LoopGuardrails, path: String, issues: MutableList<LoopValidationIssue>) {
        if (g.maxIterations <= 0) issues += error("INVALID_GUARDRAIL", "$path.maxIterations", "maxIterations must be > 0")
        if (g.maxTotalSteps <= 0) issues += error("INVALID_GUARDRAIL", "$path.maxTotalSteps", "maxTotalSteps must be > 0")
        if (g.stepTimeoutMs <= 0L) issues += error("INVALID_GUARDRAIL", "$path.stepTimeoutMs", "stepTimeoutMs must be > 0")
        if (g.maxTotalTokens != null && g.maxTotalTokens <= 0L) {
            issues += error("INVALID_GUARDRAIL", "$path.maxTotalTokens", "maxTotalTokens must be > 0")
        }
        if (g.maxTotalCostUsd != null && g.maxTotalCostUsd <= 0.0) {
            issues += error("INVALID_GUARDRAIL", "$path.maxTotalCostUsd", "maxTotalCostUsd must be > 0")
        }
        if (g.maxWallClockMs != null && g.maxWallClockMs <= 0L) {
            issues += error("INVALID_GUARDRAIL", "$path.maxWallClockMs", "maxWallClockMs must be > 0")
        }
        if (g.maxConsecutiveFailures <= 0) {
            issues += error("INVALID_GUARDRAIL", "$path.maxConsecutiveFailures", "maxConsecutiveFailures must be > 0")
        }
        if (g.noProgressLimit < 0) {
            issues += error("INVALID_GUARDRAIL", "$path.noProgressLimit", "noProgressLimit must be >= 0")
        }
    }

    public fun isSafeId(id: String): Boolean {
        if (id.isBlank() || id.length > 128) return false
        if (id == "." || id == ".." || ".." in id) return false
        if (id.startsWith('.') || id.endsWith('.')) return false
        return SAFE_ID_REGEX.matches(id)
    }

    public fun isSafeGitRef(ref: String): Boolean {
        if (ref.isBlank() || ref.length > 128) return false
        if (ref.startsWith("-") || ref.startsWith("/") || ref.endsWith("/") || ref.endsWith(".")) return false
        if (".." in ref || "@{" in ref || "//" in ref) return false
        return SAFE_GIT_REF_REGEX.matches(ref)
    }

    private fun normalizeKey(path: String): String {
        val slash = path.replace('\\', '/').trimEnd('/')
        return if (slash.isEmpty()) "/" else slash.lowercase()
    }

    private fun pathsOverlap(a: String, b: String): Boolean {
        if (a == b) return true
        if (a == "/" || b == "/") return true
        return a.startsWith("$b/") || b.startsWith("$a/")
    }

    private fun error(code: String, path: String, message: String) =
        LoopValidationIssue(ValidationSeverity.ERROR, code, path, message)

    private fun warning(code: String, path: String, message: String) =
        LoopValidationIssue(ValidationSeverity.WARNING, code, path, message)
}
