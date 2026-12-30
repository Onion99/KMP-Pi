package dev.pik.coding.loop

import dev.pik.ai.model.PikAiJson
import dev.pik.coding.platform.FileSystem
import dev.pik.coding.platform.defaultFileSystem
import dev.pik.coding.platform.resolveAgentDir

public class LoopSecurityException(message: String) : IllegalStateException(message)

public data class LoadedLoopPlan(
    val plan: LoopPlan,
    val fromProjectConfig: Boolean,
    val sourceLabel: String,
)

public object LoopPlanLoader {
    /**
     * Resolves a loop specification in priority order:
     * 1. Explicit file path (if it exists on [fs] or ends with `.json`)
     * 2. Project `<cwd>/.pik/loops/<spec>.json` (ONLY when [projectTrusted] is true)
     * 3. Global `<agentDir>/loops/<spec>.json`
     * 4. Shorthand or built-in preset (`self`, `ring[:a,b,c]`, `phased[:a,b]`, `parallel[:a,b]`, `fork-join`)
     */
    public fun resolve(
        spec: String,
        goal: String,
        cwd: String,
        agentDir: String? = null,
        projectTrusted: Boolean = false,
        defaultModelSpec: String? = null,
        maxIterationsOverride: Int? = null,
        verifierCommandOverride: String? = null,
        fs: FileSystem = defaultFileSystem(),
    ): LoadedLoopPlan {
        val trimmed = spec.trim()
        val discoveredRoles = loadMarkdownRoles(cwd = cwd, agentDir = agentDir, projectTrusted = projectTrusted, fs = fs)

        // 1. Explicit JSON path
        val explicitCandidate = if (trimmed.endsWith(".json", ignoreCase = true) || '/' in trimmed || '\\' in trimmed) {
            fs.resolve(cwd, trimmed)
        } else {
            null
        }
        if (explicitCandidate != null && fs.exists(explicitCandidate) && fs.isFile(explicitCandidate)) {
            val raw = fs.readText(explicitCandidate).removePrefix("\uFEFF")
            val decoded = PikAiJson.decodeFromString(LoopPlan.serializer(), raw)
            val isInsideProject = isProjectPlanPath(explicitCandidate, cwd, agentDir, fs)
            return LoadedLoopPlan(
                plan = applyOverrides(
                    plan = mergeDiscoveredRoles(decoded, discoveredRoles).copy(sourcePath = explicitCandidate),
                    goal = goal,
                    maxIterations = maxIterationsOverride,
                ),
                fromProjectConfig = isInsideProject,
                sourceLabel = explicitCandidate,
            )
        }

        // 2. Project-local .pik/loops/<name>.json
        val projectCandidate = fs.resolve(cwd, ".pik/loops/$trimmed.json")
        if (fs.exists(projectCandidate) && fs.isFile(projectCandidate)) {
            if (!projectTrusted) {
                throw LoopSecurityException(
                    "Refusing to load project loop config '$projectCandidate' from untrusted workspace '$cwd'. " +
                        "Trust this project first or pass --trust-project.",
                )
            }
            val raw = fs.readText(projectCandidate).removePrefix("\uFEFF")
            val decoded = PikAiJson.decodeFromString(LoopPlan.serializer(), raw)
            return LoadedLoopPlan(
                plan = applyOverrides(
                    plan = mergeDiscoveredRoles(decoded, discoveredRoles).copy(sourcePath = projectCandidate),
                    goal = goal,
                    maxIterations = maxIterationsOverride,
                ),
                fromProjectConfig = true,
                sourceLabel = projectCandidate,
            )
        }

        // 3. Global ~/.pik/agent/loops/<name>.json
        val globalDir = fs.resolve(resolveAgentDir(agentDir, fs), "loops")
        val globalCandidate = fs.resolve(globalDir, "$trimmed.json")
        if (fs.exists(globalCandidate) && fs.isFile(globalCandidate)) {
            val raw = fs.readText(globalCandidate).removePrefix("\uFEFF")
            val decoded = PikAiJson.decodeFromString(LoopPlan.serializer(), raw)
            return LoadedLoopPlan(
                plan = applyOverrides(
                    plan = mergeDiscoveredRoles(decoded, discoveredRoles).copy(sourcePath = globalCandidate),
                    goal = goal,
                    maxIterations = maxIterationsOverride,
                ),
                fromProjectConfig = false,
                sourceLabel = globalCandidate,
            )
        }

        // 4. Shorthand or built-in preset
        val compiled = compileShorthand(
            shorthand = trimmed,
            goal = goal,
            defaultModelSpec = defaultModelSpec,
            maxIterations = maxIterationsOverride,
            verifierCommand = verifierCommandOverride,
            discoveredRoles = discoveredRoles,
        )
        return LoadedLoopPlan(
            plan = compiled,
            fromProjectConfig = false,
            sourceLabel = "preset:$trimmed",
        )
    }

    public fun compileShorthand(
        shorthand: String,
        goal: String,
        defaultModelSpec: String? = null,
        maxIterations: Int? = null,
        verifierCommand: String? = null,
        discoveredRoles: Map<String, RoleSpec> = emptyMap(),
    ): LoopPlan {
        val raw = shorthand.trim().ifEmpty { "self" }
        val colonIdx = raw.indexOf(':')
        val kind = (if (colonIdx > 0) raw.substring(0, colonIdx) else raw).lowercase()
        val argList = if (colonIdx > 0) {
            raw.substring(colonIdx + 1).split(',').map { it.trim() }.filter { it.isNotEmpty() }
        } else {
            emptyList()
        }

        val base = when (kind) {
            "self", "ralph" -> LoopPresets.selfLoop(
                goal = goal,
                modelSpec = defaultModelSpec,
                maxIterations = maxIterations ?: 20,
                verifierCommand = verifierCommand,
                roleId = argList.firstOrNull() ?: "worker",
            )
            "ring", "pipeline" -> LoopPresets.ringPipeline(
                goal = goal,
                roleIds = argList.ifEmpty { listOf("planner", "coder", "reviewer") },
                modelSpec = defaultModelSpec,
                maxIterations = maxIterations ?: 10,
                verifierCommand = verifierCommand,
            )
            "phased", "nested" -> LoopPresets.phasedNested(
                goal = goal,
                devRoleId = argList.getOrElse(0) { "coder" },
                qaRoleId = argList.getOrElse(1) { "reviewer" },
                modelSpec = defaultModelSpec,
                maxOuterRounds = maxIterations ?: 5,
            )
            "parallel", "dual" -> LoopPresets.parallelDual(
                goal = goal,
                writerRoleId = argList.getOrElse(0) { "coder" },
                auditorRoleId = argList.getOrElse(1) { "auditor" },
                modelSpec = defaultModelSpec,
                maxIterations = maxIterations ?: 15,
            )
            "parallel-worktree", "dual-worktree" -> LoopPresets.parallelDual(
                goal = goal,
                writerRoleId = argList.getOrElse(0) { "coder" },
                auditorRoleId = argList.getOrElse(1) { "auditor" },
                modelSpec = defaultModelSpec,
                maxIterations = maxIterations ?: 15,
                useWorktree = true,
            )
            "fork-join", "forkjoin" -> LoopPresets.forkJoin(
                goal = goal,
                modelSpec = defaultModelSpec,
                maxBranchIterations = maxIterations ?: 3,
            )
            else -> throw IllegalArgumentException(
                "Unknown loop preset or file '$shorthand'. Valid presets: self, ring[:a,b,c], phased[:dev,qa], parallel[:a,b], parallel-worktree[:a,b], fork-join",
            )
        }
        return mergeDiscoveredRoles(base, discoveredRoles)
    }

    /**
     * Discovers Markdown role cards from `<agentDir>/agents/` and (when [projectTrusted]) `<cwd>/.pik/agents/`.
     */
    public fun loadMarkdownRoles(
        cwd: String,
        agentDir: String? = null,
        projectTrusted: Boolean = false,
        fs: FileSystem = defaultFileSystem(),
    ): Map<String, RoleSpec> {
        val out = LinkedHashMap<String, RoleSpec>()
        val dirs = buildList {
            add(fs.resolve(resolveAgentDir(agentDir, fs), "agents"))
            if (projectTrusted) {
                add(fs.resolve(cwd, ".pik/agents"))
            }
        }
        for (dir in dirs) {
            if (!fs.exists(dir) || !fs.isDirectory(dir)) continue
            val entries = runCatching { fs.listDir(dir) }.getOrDefault(emptyList())
                .filter { !it.isDirectory && it.name.endsWith(".md", ignoreCase = true) }
                .sortedBy { it.name }
            for (entry in entries) {
                val text = runCatching { fs.readText(entry.path) }.getOrNull() ?: continue
                val fallbackId = entry.name.removeSuffix(".md").removeSuffix(".MD")
                val spec = LoopRoleStore.parseRoleMarkdown(text = text, fallbackId = fallbackId)
                out[spec.id] = spec
            }
        }
        return out
    }

    /** Lists available project/global JSON plans + built-in presets for UI/CLI discovery. */
    public fun listAvailableTemplates(
        cwd: String,
        agentDir: String? = null,
        projectTrusted: Boolean = false,
        fs: FileSystem = defaultFileSystem(),
    ): List<LoopPresetInfo> {
        val out = mutableListOf<LoopPresetInfo>()
        if (projectTrusted) {
            val projDir = fs.resolve(cwd, ".pik/loops")
            if (fs.exists(projDir) && fs.isDirectory(projDir)) {
                runCatching { fs.listDir(projDir) }.getOrDefault(emptyList())
                    .filter { !it.isDirectory && it.name.endsWith(".json", ignoreCase = true) }
                    .sortedBy { it.name }
                    .forEach { e ->
                        val name = e.name.removeSuffix(".json")
                        out += LoopPresetInfo(id = name, name = "$name (project)", description = e.path)
                    }
            }
        }
        val globalDir = fs.resolve(resolveAgentDir(agentDir, fs), "loops")
        if (fs.exists(globalDir) && fs.isDirectory(globalDir)) {
            runCatching { fs.listDir(globalDir) }.getOrDefault(emptyList())
                .filter { !it.isDirectory && it.name.endsWith(".json", ignoreCase = true) }
                .sortedBy { it.name }
                .forEach { e ->
                    val name = e.name.removeSuffix(".json")
                    if (out.none { it.id == name }) {
                        out += LoopPresetInfo(id = name, name = "$name (global)", description = e.path)
                    }
                }
        }
        out += LoopPresets.catalog
        return out
    }

    private fun mergeDiscoveredRoles(plan: LoopPlan, discovered: Map<String, RoleSpec>): LoopPlan {
        if (discovered.isEmpty()) return plan
        val merged = LinkedHashMap<String, RoleSpec>(plan.roles)
        for ((roleId, existing) in plan.roles) {
            val card = discovered[roleId] ?: continue
            merged[roleId] = existing.copy(
                description = existing.description.ifBlank { card.description },
                systemPrompt = existing.systemPrompt ?: card.systemPrompt,
                appendSystemPrompt = existing.appendSystemPrompt.ifEmpty { card.appendSystemPrompt },
                modelSpec = existing.modelSpec ?: card.modelSpec,
                provider = existing.provider ?: card.provider,
                cliBackend = existing.cliBackend ?: card.cliBackend,
                thinkingLevel = existing.thinkingLevel ?: card.thinkingLevel,
                toolNames = existing.toolNames ?: card.toolNames,
                noTools = existing.noTools || card.noTools,
                enableMcp = existing.enableMcp ?: card.enableMcp,
                cliPermission = existing.cliPermission ?: card.cliPermission,
                readOnly = existing.readOnly || card.readOnly,
            )
        }
        return plan.copy(roles = merged)
    }

    private fun applyOverrides(plan: LoopPlan, goal: String, maxIterations: Int?): LoopPlan {
        val nextGoal = goal.trim().ifEmpty { plan.goal }
        val nextGuardrails = if (maxIterations != null && maxIterations > 0) {
            plan.guardrails.copy(maxIterations = maxIterations)
        } else {
            plan.guardrails
        }
        return plan.copy(goal = nextGoal, guardrails = nextGuardrails)
    }

    internal fun isProjectPlanPath(
        candidate: String?,
        cwd: String,
        agentDir: String?,
        fs: FileSystem,
    ): Boolean {
        if (candidate.isNullOrBlank()) return false
        val globalLoopsDir = fs.resolve(resolveAgentDir(agentDir, fs), "loops")
        val realCandidate = fs.realPath(candidate)
        val realCwd = fs.realPath(cwd)
        val realGlobalLoopsDir = fs.realPath(globalLoopsDir)
        val isGlobalLoop = isPathUnder(candidate, globalLoopsDir, fs) ||
            isPathUnder(realCandidate, realGlobalLoopsDir, fs)
        return !isGlobalLoop && (
            isPathUnder(candidate, cwd, fs) ||
                isPathUnder(realCandidate, realCwd, fs)
            )
    }

    private fun isPathUnder(candidate: String, dir: String, fs: FileSystem): Boolean {
        val c = fs.normalize(candidate).replace('\\', '/').lowercase()
        val d = fs.normalize(dir).replace('\\', '/').trimEnd('/').lowercase()
        return c == d || c.startsWith("$d/")
    }
}
