package dev.pik.coding.loop

import dev.pik.ai.model.Model
import dev.pik.ai.model.ModelRegistry
import dev.pik.ai.model.isCliBackend
import dev.pik.cli.config.CliBackendsSettings
import dev.pik.cli.config.CliPermissionPolicy
import dev.pik.cli.config.resolveEffectivePermissionPolicy

/**
 * Zero-side-effect compiled preview of the exact prompts, tool allowlist, MCP gate, and CLI
 * permission policy that a Loop [LoopNode.Step] will receive at runtime.
 */
public data class LoopStepDryRunPreview(
    val stepId: String,
    val roleId: String,
    val trackId: String,
    val iteration: Int,
    val resolvedModelLabel: String,
    val isCliBackend: Boolean,
    val executesToolsExternally: Boolean,
    val effectiveReadOnly: Boolean,
    val effectiveNoTools: Boolean,
    val effectiveToolNames: List<String>?,
    val effectiveEnableMcp: Boolean,
    val effectiveCliPermission: CliPermissionPolicy?,
    val preferInlineContract: Boolean,
    val sessionPolicyLabel: String,
    val systemPrompt: String,
    val assembledUserPrompt: String,
    val systemPromptChars: Int,
    val userPromptChars: Int,
    val estimatedTotalTokens: Int,
    val duplicatedSystemInStep: Boolean,
    val runtimePlaceholdersNote: String,
)

/**
 * Pure, deterministic Dry-Run prompt compiler sharing the exact production [resolveEffectiveRoleRuntime]
 * and [LoopPromptAssembler.assembleStepPrompt] logic with zero I/O, zero network, and zero subprocesses.
 */
public object LoopPromptDryRunCompiler {

    public fun compile(
        plan: LoopPlan,
        step: LoopNode.Step,
        role: RoleSpec,
        modelRegistry: ModelRegistry? = null,
        defaultModel: Model? = null,
        cliSettings: CliBackendsSettings = CliBackendsSettings(),
        projectTrusted: Boolean = true,
        hasUi: Boolean = false,
        hasMcpManager: Boolean = false,
        forceReadOnly: Boolean = false,
        trackId: String = "main",
        iteration: Int = 1,
        handoffFilePath: String? = null,
        gitSummary: String? = null,
        previousHandoff: HandoffPacket? = null,
        pendingDirectives: List<LoopDirective> = emptyList(),
        peekedMails: List<MailboxMessage> = emptyList(),
    ): LoopStepDryRunPreview {
        val runtimeCfg = resolveEffectiveRoleRuntime(
            role = role,
            forceReadOnly = forceReadOnly,
            projectTrusted = projectTrusted,
            hasMcpManager = hasMcpManager,
        )

        val resolvedModel: Model? = resolveModelPreview(role, modelRegistry, defaultModel)
        val isCli = resolvedModel?.isCliBackend
            ?: (role.cliBackend != null || role.modelSpec?.contains("-cli/", ignoreCase = true) == true)
        val executesExternal = isCli && !runtimeCfg.effectiveNoTools
        val cliProviderId = resolvedModel?.provider
            ?: role.provider
            ?: role.modelSpec?.substringBefore('/', missingDelimiterValue = "")?.takeIf { it.isNotEmpty() }
            ?: role.cliBackend
        val effectiveCliPerm = if (isCli) {
            resolveEffectivePermissionPolicy(
                explicitOverride = runtimeCfg.effectiveCliPermission,
                settingsPolicy = cliSettings.permissionPolicy,
                hasUi = hasUi,
                projectTrusted = projectTrusted,
            )
        } else {
            null
        }
        val preferInlineContract = if (executesExternal) {
            val cliCfg = cliProviderId?.let { cliSettings.configForProvider(it) }
            runtimeCfg.effectiveReadOnly || (cliCfg?.sandbox == true) || effectiveCliPerm != CliPermissionPolicy.YOLO
        } else {
            false
        }

        val initialBb: Map<String, BlackboardEntry> = buildMap(plan.initialBlackboard.size) {
            for ((k, v) in plan.initialBlackboard) {
                put(
                    k,
                    BlackboardEntry(
                        key = k,
                        value = v,
                        version = 1L,
                        updatedByTrack = "init",
                        updatedByRole = "init",
                        updatedAtMs = 0L,
                    ),
                )
            }
        }

        val effectiveHandoffPath = if (executesExternal && !runtimeCfg.effectiveReadOnly) {
            handoffFilePath ?: "<runDir>/handoffs/<stepRunId>.json"
        } else {
            null
        }

        val assembled = LoopPromptAssembler.assembleStepPrompt(
            plan = plan,
            step = step,
            role = role,
            trackId = trackId,
            iteration = iteration,
            previousHandoff = previousHandoff,
            blackboard = initialBb,
            peekedMails = peekedMails,
            pendingDirectives = pendingDirectives,
            gitSummary = gitSummary,
            executesToolsExternally = executesExternal,
            isReadOnly = runtimeCfg.effectiveReadOnly,
            handoffFilePath = effectiveHandoffPath,
            preferInlineContract = preferInlineContract,
        )

        val effectiveSystemPrompt = buildList {
            role.systemPrompt?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
            for (extra in role.appendSystemPrompt) {
                extra.trim().takeIf { it.isNotEmpty() }?.let { add(it) }
            }
        }.joinToString("\n\n")

        val stepTrim = step.promptTemplate.trim()
        val roleTrim = role.systemPrompt?.trim().orEmpty()
        val duplicated = stepTrim.isNotEmpty() && roleTrim.isNotEmpty() && stepTrim == roleTrim

        val totalChars = effectiveSystemPrompt.length + assembled.text.length
        // Conservative mixed CJK/ASCII token estimate (~3 chars/token)
        val estTokens = ((totalChars + 2) / 3).coerceAtLeast(1)

        val modelLabel = when {
            resolvedModel != null -> "${resolvedModel.provider}/${resolvedModel.id}"
            !role.modelSpec.isNullOrBlank() -> role.modelSpec.trim()
            !role.cliBackend.isNullOrBlank() -> "cli:${role.cliBackend.trim()}"
            !role.provider.isNullOrBlank() -> "${role.provider.trim()} (default)"
            else -> "(session default)"
        }

        val placeholders = buildList {
            if (previousHandoff == null) add("<previous_handoff> (filled at runtime, max 4k+ chars)")
            if (gitSummary == null) add("<workspace_state> (live git status at runtime, max 2k chars)")
            if (!step.consumeMailbox.isNullOrBlank() && peekedMails.isEmpty()) {
                add("<mailbox_messages channel=\"${step.consumeMailbox}\"> (runtime queue, max 3.5k chars)")
            }
        }.joinToString(" · ")

        val effectiveToolNames: List<String>? = when {
            runtimeCfg.effectiveNoTools -> emptyList()
            isCli -> runtimeCfg.effectiveTools
            else -> {
                val base = runtimeCfg.effectiveTools ?: listOf("read", "bash", "edit", "write")
                (base + listOf("loop_handoff", "loop_read_blackboard")).distinct()
            }
        }

        return LoopStepDryRunPreview(
            stepId = step.id,
            roleId = role.id,
            trackId = trackId,
            iteration = iteration,
            resolvedModelLabel = modelLabel,
            isCliBackend = isCli,
            executesToolsExternally = executesExternal,
            effectiveReadOnly = runtimeCfg.effectiveReadOnly,
            effectiveNoTools = runtimeCfg.effectiveNoTools,
            effectiveToolNames = effectiveToolNames,
            effectiveEnableMcp = runtimeCfg.effectiveEnableMcp,
            effectiveCliPermission = effectiveCliPerm,
            preferInlineContract = preferInlineContract,
            sessionPolicyLabel = LoopSessionDebugFormatter.formatSessionPolicy(step.sessionPolicy),
            systemPrompt = effectiveSystemPrompt,
            assembledUserPrompt = assembled.text,
            systemPromptChars = effectiveSystemPrompt.length,
            userPromptChars = assembled.text.length,
            estimatedTotalTokens = estTokens,
            duplicatedSystemInStep = duplicated,
            runtimePlaceholdersNote = placeholders,
        )
    }

    private fun resolveModelPreview(
        role: RoleSpec,
        modelRegistry: ModelRegistry?,
        defaultModel: Model?,
    ): Model? {
        if (role.modelSpec.isNullOrBlank() && role.provider.isNullOrBlank() && role.cliBackend.isNullOrBlank()) {
            return defaultModel
        }
        if (modelRegistry == null) return null
        role.modelSpec?.trim()?.takeIf { it.isNotEmpty() }?.let { spec ->
            modelRegistry.resolve(spec, providerHint = role.provider)?.let { return it }
        }
        role.provider?.trim()?.takeIf { it.isNotEmpty() }?.let { prov ->
            modelRegistry.findDefaultForProvider(prov)?.let { return it }
        }
        return defaultModel
    }
}
