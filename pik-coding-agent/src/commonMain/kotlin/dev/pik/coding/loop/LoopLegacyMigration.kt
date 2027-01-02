package dev.pik.coding.loop

import dev.pik.coding.i18n.S

/**
 * Single source of truth for detecting and migrating historical Loop Studio / LoopPreset leftovers:
 * - Removed legacy preset IDs (`self`, `ralph`, `phased`, `parallel`, `parallel-worktree`, `fork-join`)
 * - Stale auto-generated built-in ring plan names (`多角色接力环 (...)` / `Role Ring (...)`) and descriptions
 * - Pre-deduplication generic step boilerplate prompts that conflict with a role's real `systemPrompt`
 */
public object LoopLegacyMigration {
    public val REMOVED_LEGACY_PRESET_IDS: Set<String> = setOf(
        "self",
        "ralph",
        "phased",
        "parallel",
        "parallel-worktree",
        "fork-join",
    )

    private val BUILTIN_RING_DESCRIPTIONS_LOWER: Set<String> = setOf(
        "多角色按序接力，审校通过后结束",
        "多角色按序接力循环推进，达标后结束",
        "规划、编码、审查依次接力，未过打回重改",
        "规划分析短板与百倍优化点，编码实现、压测对比并提交推送",
        "rotating multi-role pipeline iterating until approved",
        "rotating multi-role pipeline iterating until complete",
        "plan gaps & 100x perf wins -> implement, benchmark & push",
    )

    public fun isRemovedLegacyPresetSpec(spec: String?): Boolean {
        val trimmed = spec?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        if ('/' in trimmed || '\\' in trimmed || trimmed.endsWith(".json", ignoreCase = true)) {
            return false
        }
        val colonIdx = trimmed.indexOf(':')
        val kind = (if (colonIdx > 0) trimmed.substring(0, colonIdx) else trimmed).lowercase()
        return kind in REMOVED_LEGACY_PRESET_IDS
    }

    public fun isBuiltInRingPlanId(planId: String): Boolean {
        val trimmed = planId.trim()
        return trimmed.equals("ring-pipeline", ignoreCase = true) ||
            trimmed.equals("ring", ignoreCase = true)
    }

    public fun isBuiltInRingPlanName(name: String): Boolean {
        val trimmed = name.trim()
        if (!trimmed.endsWith(")")) return false
        return trimmed.startsWith("多角色接力环 (") ||
            trimmed.startsWith("Role Ring (", ignoreCase = true)
    }

    public fun extractBuiltInRingTitleRoles(name: String): List<String>? {
        val trimmed = name.trim()
        val inner = when {
            trimmed.startsWith("多角色接力环 (") && trimmed.endsWith(")") ->
                trimmed.removePrefix("多角色接力环 (").removeSuffix(")")
            trimmed.startsWith("Role Ring (", ignoreCase = true) && trimmed.endsWith(")") ->
                trimmed.substring("Role Ring (".length, trimmed.length - 1)
            else -> return null
        }
        val tokens = inner
            .replace("->", "→")
            .split("→")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { token ->
                when (token) {
                    "规划" -> "planner"
                    "编码" -> "coder"
                    "审查" -> "reviewer"
                    else -> token
                }
            }
        return tokens.takeIf { it.isNotEmpty() }
    }

    public fun isBuiltInRingDescription(description: String): Boolean {
        val trimmed = description.trim()
        if (trimmed.isEmpty()) return false
        val lower = trimmed.lowercase()
        if (lower in BUILTIN_RING_DESCRIPTIONS_LOWER) return true
        return trimmed == S.loopPresetRingPlanDesc ||
            trimmed == S.loopPresetDesc("ring", "")
    }

    public fun isStaleBuiltInRingPlanName(
        planId: String,
        planName: String,
        usedRoleIds: Collection<String>,
    ): Boolean {
        if (!isBuiltInRingPlanName(planName)) return false
        if (!isBuiltInRingPlanId(planId)) return true
        val actual = usedRoleIds.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct()
        if (actual.isEmpty()) return false
        val declared = extractBuiltInRingTitleRoles(planName)?.map { it.lowercase() } ?: return true
        return declared != actual
    }

    public fun resolveEffectivePlanName(
        planId: String,
        planName: String,
        templateSpec: String?,
        usedRoleIds: Collection<String>,
    ): String {
        val cleanId = planId.trim()
        val cleanName = planName.trim()
        val rolesList = usedRoleIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val isDefaultTwoRoleRing = rolesList.map { it.lowercase() } == listOf("planner", "coder")
        val isRingSpec = templateSpec?.trim()?.equals("ring", ignoreCase = true) == true

        if (cleanName.isEmpty()) {
            return cleanId.ifEmpty { "Custom Loop" }
        }
        if (isBuiltInRingPlanName(cleanName)) {
            if (!isBuiltInRingPlanId(cleanId)) {
                return cleanId
            }
            if (isRingSpec && isDefaultTwoRoleRing) {
                return S.loopPresetName("ring", cleanName)
            }
            return if (rolesList.isNotEmpty()) S.loopPresetRingPlanName(rolesList) else cleanName
        }
        return cleanName
    }

    public fun isLegacyBoilerplateStepPrompt(roleId: String, promptTemplate: String): Boolean {
        val trimmed = promptTemplate.trim()
        val rid = roleId.trim()
        if (trimmed.isEmpty() || rid.isEmpty()) return false
        return trimmed == S.loopDefaultReadOnlyStepPrompt(rid) ||
            trimmed == S.loopDefaultWriterStepPrompt(rid) ||
            trimmed == S.loopPresetRingStageStepPrompt(rid) ||
            trimmed == "作为 @$rid 只读检查当前状态；达标返回 APPROVED，需修改返回 REVISE 并附原因。" ||
            trimmed == "作为 @$rid 推进本步任务并自测，写明交接摘要。" ||
            trimmed == "完成「$rid」阶段任务，并向下一角色交接关键结果。" ||
            trimmed == "Review current state read-only as @$rid. Return APPROVED if ready, or REVISE with fixes." ||
            trimmed == "Execute this step as @$rid, verify changes, and leave clear handoff notes." ||
            trimmed == "Complete the '$rid' stage and pass clear handoff notes to the next step."
    }

    public fun prepareDraftForSave(
        draft: LoopStudioDraft,
        targetPlanId: String,
    ): LoopStudioDraft {
        val oldId = draft.planId.trim()
        val cleanId = targetPlanId.trim().ifEmpty { oldId.ifEmpty { "custom-loop" } }
        val renamed = cleanId != oldId
        val oldName = draft.planName.trim()
        val used = draft.usedRoleIds()

        val nextName = when {
            oldName.isEmpty() -> cleanId
            renamed && oldName.equals(oldId, ignoreCase = true) -> cleanId
            isStaleBuiltInRingPlanName(cleanId, oldName, used) ->
                resolveEffectivePlanName(cleanId, oldName, templateSpec = null, usedRoleIds = used)
            else -> oldName
        }
        val nextDesc = if (!isBuiltInRingPlanId(cleanId) && isBuiltInRingDescription(draft.description)) {
            ""
        } else {
            draft.description
        }
        return draft.copy(
            planId = cleanId,
            planName = nextName,
            description = nextDesc,
        )
    }
}
