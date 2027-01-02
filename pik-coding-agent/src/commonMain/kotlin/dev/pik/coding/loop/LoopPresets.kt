package dev.pik.coding.loop

import dev.pik.cli.config.CliPermissionPolicy
import dev.pik.coding.i18n.S

public data class LoopPresetInfo(
    val id: String,
    val name: String,
    val description: String,
)

/**
 * Built-in starter loop preset used by Loop Studio and `/loop ring`.
 * Keeps the default `planner -> coder` rotating ring starter flow while removing
 * legacy multi-template presets so users draft or save custom plans freely.
 */
public object LoopPresets {
    private val READ_ONLY_TOOLS: List<String> = listOf("read", "grep", "find", "ls")

    public val catalog: List<LoopPresetInfo> = listOf(
        LoopPresetInfo("ring", "Role Ring (Planner -> Coder)", "Plan gaps & 100x perf wins -> implement, benchmark & push"),
    )

    private fun resolvePresetRole(
        roleId: String,
        modelSpec: String?,
        forceReadOnly: Boolean = false,
        fallbackDescription: String = S.loopRoleCustomDesc(roleId),
        fallbackSystemPrompt: String? = null,
    ): RoleSpec {
        val builtIn = LoopRoleStore.builtInRoleSpecOrNull(roleId, S)
        if (builtIn != null) {
            val readOnly = builtIn.readOnly || forceReadOnly
            return builtIn.copy(
                modelSpec = modelSpec ?: builtIn.modelSpec,
                readOnly = readOnly,
                toolNames = if (readOnly && builtIn.toolNames == null) READ_ONLY_TOOLS else builtIn.toolNames,
                cliPermission = if (readOnly) CliPermissionPolicy.PLAN else builtIn.cliPermission,
            )
        }
        return RoleSpec(
            id = roleId,
            description = fallbackDescription,
            systemPrompt = fallbackSystemPrompt,
            modelSpec = modelSpec,
            readOnly = forceReadOnly,
            toolNames = if (forceReadOnly) READ_ONLY_TOOLS else null,
            cliPermission = if (forceReadOnly) CliPermissionPolicy.PLAN else CliPermissionPolicy.YOLO,
        )
    }

    public fun ringPipeline(
        goal: String,
        roleIds: List<String> = listOf("planner", "coder"),
        modelSpec: String? = null,
        maxIterations: Int = 10,
        verifierCommand: String? = null,
        discoveredRoles: Map<String, RoleSpec> = emptyMap(),
    ): LoopPlan {
        val cleanRoles = roleIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct().ifEmpty {
            listOf("planner", "coder")
        }
        val rolesMap = LinkedHashMap<String, RoleSpec>()
        for (rid in cleanRoles) {
            val isReviewer = rid.contains("review", ignoreCase = true) ||
                rid.contains("audit", ignoreCase = true)
            val isPlanner = rid.contains("plan", ignoreCase = true)
            rolesMap[rid] = resolvePresetRole(
                roleId = rid,
                modelSpec = modelSpec,
                forceReadOnly = isReviewer || isPlanner,
                fallbackSystemPrompt = if (isPlanner) S.loopRolePlannerPrompt else null,
            )
        }
        val lastRoleId = cleanRoles.last()
        val steps = cleanRoles.mapIndexed { idx, rid ->
            val isLast = idx == cleanRoles.lastIndex
            val isReviewer = rid.contains("review", ignoreCase = true) ||
                rid.contains("audit", ignoreCase = true)
            val hasRolePrompt = !rolesMap[rid]?.systemPrompt.isNullOrBlank() ||
                !discoveredRoles[rid]?.systemPrompt.isNullOrBlank()
            val stepPrompt = when {
                // Built-in planner/coder and custom role cards carrying authoritative systemPrompt
                // leave promptTemplate blank to inherit cleanly without duplicate/boilerplate prompt text.
                hasRolePrompt -> ""
                isReviewer -> S.loopDefaultReadOnlyStepPrompt(rid)
                else -> S.loopPresetRingStageStepPrompt(rid)
            }
            LoopNode.Step(
                id = "step-$rid",
                roleId = rid,
                promptTemplate = stepPrompt,
                sessionPolicy = SessionPolicy.Fresh,
                verifier = if (isLast && !verifierCommand.isNullOrBlank()) {
                    StepVerifierSpec(command = verifierCommand.trim(), runOnlyOnVerdicts = listOf("APPROVED", "DONE"))
                } else {
                    null
                },
            )
        }
        return LoopPlan(
            id = "ring-pipeline",
            name = S.loopPresetRingPlanName(cleanRoles),
            description = S.loopPresetRingPlanDesc,
            goal = goal,
            roles = rolesMap,
            root = LoopNode.Repeat(
                id = "ring-repeat",
                stopWhen = StopCondition.VerdictIn(
                    verdicts = listOf("APPROVED", "DONE"),
                    fromStepId = "step-$lastRoleId",
                ),
                guardrails = LoopGuardrails(maxIterations = maxIterations),
                body = LoopNode.Sequence(
                    id = "ring-round",
                    steps = steps,
                ),
            ),
            guardrails = LoopGuardrails(maxIterations = maxIterations, maxTotalSteps = maxIterations * cleanRoles.size + 5),
        )
    }
}
