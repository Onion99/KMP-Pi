package dev.pik.coding.loop

import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.ThinkingLevel
import dev.pik.cli.config.CliPermissionPolicy
import dev.pik.coding.platform.FileSystem
import dev.pik.coding.platform.defaultFileSystem
import dev.pik.coding.platform.resolveAgentDir
import dev.pik.coding.resources.parseFrontmatter
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

public enum class RoleSource {
    PROJECT,
    GLOBAL,
    AI_DRAFT,
    PLAN_INLINE,
    BUILT_IN,
}

public data class RoleEntry(
    val spec: RoleSpec,
    val source: RoleSource,
    val sourcePath: String? = null,
)

/**
 * Pure KMP repository for reusable Loop Role cards (`<agentDir>/agents/` and `<cwd>/.pik/agents/`)
 * and saved LoopPlan JSON files (`<agentDir>/loops/` and `<cwd>/.pik/loops/`).
 *
 * Security invariant: never reads or writes project-local `.pik/agents/` or `.pik/loops/` unless
 * `projectTrusted` is true (fail-closed with [LoopSecurityException]).
 */
public object LoopRoleStore {
    public val SAFE_ID_REGEX: Regex = Regex("^[A-Za-z0-9._-]+$")

    private val PRETTY_JSON: Json = Json(PikAiJson) {
        prettyPrint = true
        encodeDefaults = true
        explicitNulls = false
    }

    private val STRING_LIST_SERIALIZER = ListSerializer(String.serializer())

    public val builtInRoles: List<RoleEntry> = listOf(
        RoleEntry(
            spec = RoleSpec(
                id = "planner",
                description = "任务拆解与方案规划（默认只读）",
                systemPrompt = "Analyze the workspace and goal carefully, decompose clear milestones with concrete acceptance criteria, and hand off actionable steps.",
                toolNames = listOf("read", "grep", "find", "ls"),
                cliPermission = CliPermissionPolicy.PLAN,
                readOnly = true,
            ),
            source = RoleSource.BUILT_IN,
        ),
        RoleEntry(
            spec = RoleSpec(
                id = "coder",
                description = "主力编码与测试实现",
                systemPrompt = "Implement focused, minimal, well-tested changes advancing the current milestone. Verify edits before handoff.",
                toolNames = listOf("read", "edit", "write", "bash", "grep", "find", "ls"),
                cliPermission = CliPermissionPolicy.ACCEPT_EDITS,
                readOnly = false,
            ),
            source = RoleSource.BUILT_IN,
        ),
        RoleEntry(
            spec = RoleSpec(
                id = "reviewer",
                description = "代码审校与验收门禁（只读）",
                systemPrompt = "Inspect diffs and verification evidence critically. Return verdict=\"APPROVED\" (or \"DONE\") only when every requirement passes; otherwise return verdict=\"REVISE\" with exact fixes.",
                toolNames = listOf("read", "grep", "find", "ls"),
                cliPermission = CliPermissionPolicy.PLAN,
                readOnly = true,
            ),
            source = RoleSource.BUILT_IN,
        ),
        RoleEntry(
            spec = RoleSpec(
                id = "auditor",
                description = "并行只读巡检员（安全/边界/回归）",
                systemPrompt = "Continuously audit recent workspace changes for security risks, regressions, and edge cases in strict read-only mode. Report concrete findings over mailbox.",
                toolNames = listOf("read", "grep", "find", "ls"),
                cliPermission = CliPermissionPolicy.PLAN,
                readOnly = true,
            ),
            source = RoleSource.BUILT_IN,
        ),
        RoleEntry(
            spec = RoleSpec(
                id = "worker",
                description = "通用自主执行角色（Self Loop）",
                systemPrompt = "Advance the goal incrementally in clean verifiable steps. Call `loop_handoff` with verdict=\"DONE\" and done=true once verified.",
                cliPermission = CliPermissionPolicy.ACCEPT_EDITS,
                readOnly = false,
            ),
            source = RoleSource.BUILT_IN,
        ),
        RoleEntry(
            spec = RoleSpec(
                id = "explorer-a",
                description = "分叉探索 A（保守/稳健方案）",
                systemPrompt = "Explore a conservative, minimal-risk implementation approach and write your concrete findings to the blackboard.",
                cliPermission = CliPermissionPolicy.ACCEPT_EDITS,
                readOnly = false,
            ),
            source = RoleSource.BUILT_IN,
        ),
        RoleEntry(
            spec = RoleSpec(
                id = "explorer-b",
                description = "分叉探索 B（替代/创新方案）",
                systemPrompt = "Explore an alternative architectural approach and write tradeoffs and evidence to the blackboard.",
                cliPermission = CliPermissionPolicy.ACCEPT_EDITS,
                readOnly = false,
            ),
            source = RoleSource.BUILT_IN,
        ),
        RoleEntry(
            spec = RoleSpec(
                id = "judge",
                description = "分叉汇合裁判（综合择优）",
                systemPrompt = "Compare all exploration proposals on the blackboard, synthesize the winning plan, and record the final decision.",
                toolNames = listOf("read", "grep", "find", "ls"),
                cliPermission = CliPermissionPolicy.PLAN,
                readOnly = true,
            ),
            source = RoleSource.BUILT_IN,
        ),
    )

    public fun isValidSafeId(id: String): Boolean {
        val trimmed = id.trim()
        if (trimmed.isEmpty()) return false
        if (trimmed == "." || trimmed == "..") return false
        if ('/' in trimmed || '\\' in trimmed || ".." in trimmed) return false
        return SAFE_ID_REGEX.matches(trimmed)
    }

    public fun cliPermissionWireName(policy: CliPermissionPolicy): String = when (policy) {
        CliPermissionPolicy.ASK -> "ask"
        CliPermissionPolicy.ACCEPT_EDITS -> "accept-edits"
        CliPermissionPolicy.AUTO -> "auto"
        CliPermissionPolicy.PLAN -> "plan"
        CliPermissionPolicy.YOLO -> "yolo"
    }

    public fun globalAgentsDir(agentDir: String? = null, fs: FileSystem = defaultFileSystem()): String =
        fs.resolve(resolveAgentDir(agentDir, fs), "agents")

    public fun projectAgentsDir(cwd: String, fs: FileSystem = defaultFileSystem()): String =
        fs.resolve(cwd, ".pik/agents")

    public fun globalLoopsDir(agentDir: String? = null, fs: FileSystem = defaultFileSystem()): String =
        fs.resolve(resolveAgentDir(agentDir, fs), "loops")

    public fun projectLoopsDir(cwd: String, fs: FileSystem = defaultFileSystem()): String =
        fs.resolve(cwd, ".pik/loops")

    /**
     * Discovers all available roles in deterministic precedence:
     * built-in defaults -> global `<agentDir>/agents/` -> project `<cwd>/.pik/agents/` (only if [projectTrusted])
     * -> [inlineRoles] (preserving custom disk source unless marked in [aiDraftRoleIds] or newly defined).
     */
    public fun discoverAll(
        cwd: String,
        agentDir: String? = null,
        projectTrusted: Boolean = false,
        inlineRoles: Map<String, RoleSpec> = emptyMap(),
        aiDraftRoleIds: Set<String> = emptySet(),
        fs: FileSystem = defaultFileSystem(),
    ): List<RoleEntry> {
        val byId = LinkedHashMap<String, RoleEntry>()
        for (entry in builtInRoles) {
            byId[entry.spec.id] = entry
        }

        loadDirRoles(globalAgentsDir(agentDir, fs), RoleSource.GLOBAL, fs).forEach { entry ->
            byId[entry.spec.id] = entry
        }
        if (projectTrusted) {
            loadDirRoles(projectAgentsDir(cwd, fs), RoleSource.PROJECT, fs).forEach { entry ->
                byId[entry.spec.id] = entry
            }
        }

        for ((rawKey, spec) in inlineRoles) {
            val id = spec.id.trim().ifEmpty { rawKey.trim() }
            if (id.isEmpty()) continue
            val normalized = spec.copy(id = id)
            val existing = byId[id]
            val targetSource = when {
                id in aiDraftRoleIds -> RoleSource.AI_DRAFT
                existing == null || existing.source == RoleSource.BUILT_IN -> RoleSource.PLAN_INLINE
                else -> existing.source
            }
            val merged = if (existing != null && id !in aiDraftRoleIds) {
                normalized.copy(
                    description = normalized.description.ifBlank { existing.spec.description },
                    systemPrompt = normalized.systemPrompt ?: existing.spec.systemPrompt,
                    appendSystemPrompt = normalized.appendSystemPrompt.ifEmpty { existing.spec.appendSystemPrompt },
                    modelSpec = normalized.modelSpec ?: existing.spec.modelSpec,
                    provider = normalized.provider ?: existing.spec.provider,
                    cliBackend = normalized.cliBackend ?: existing.spec.cliBackend,
                    thinkingLevel = normalized.thinkingLevel ?: existing.spec.thinkingLevel,
                    toolNames = normalized.toolNames ?: existing.spec.toolNames,
                    noTools = normalized.noTools || existing.spec.noTools,
                    enableMcp = normalized.enableMcp ?: existing.spec.enableMcp,
                    cliPermission = normalized.cliPermission ?: existing.spec.cliPermission,
                    readOnly = normalized.readOnly || existing.spec.readOnly,
                )
            } else {
                normalized
            }
            byId[id] = RoleEntry(
                spec = merged,
                source = targetSource,
                sourcePath = if (targetSource == RoleSource.AI_DRAFT) null else existing?.sourcePath,
            )
        }
        return byId.values.toList()
    }

    private fun loadDirRoles(dir: String, source: RoleSource, fs: FileSystem): List<RoleEntry> {
        if (!fs.exists(dir) || !fs.isDirectory(dir)) return emptyList()
        val entries = runCatching { fs.listDir(dir) }.getOrDefault(emptyList())
            .filter { !it.isDirectory && it.name.endsWith(".md", ignoreCase = true) }
            .sortedBy { it.name.lowercase() }
        val out = ArrayList<RoleEntry>(entries.size)
        for (e in entries) {
            val text = runCatching { fs.readText(e.path) }.getOrNull() ?: continue
            val fallbackId = e.name.removeSuffix(".md").removeSuffix(".MD")
            val spec = parseRoleMarkdown(text = text, fallbackId = fallbackId)
            out += RoleEntry(spec = spec, source = source, sourcePath = e.path)
        }
        return out
    }

    /**
     * Parses a YAML-frontmatter Markdown role card losslessly into [RoleSpec].
     */
    public fun parseRoleMarkdown(text: String, fallbackId: String): RoleSpec {
        val (meta, body) = parseFrontmatter(text)
        val id = meta["name"]?.trim()?.takeIf { it.isNotEmpty() } ?: fallbackId.trim()
        val tools = meta["tools"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
            ?.takeIf { it.isNotEmpty() }
        val thinking = meta["thinking"]?.trim()?.let { rawT ->
            ThinkingLevel.entries.firstOrNull { it.name.equals(rawT, ignoreCase = true) }
        }
        val cliPerm = meta["cliPermission"]?.trim()?.let { CliPermissionPolicy.parseOrNull(it) }
        val readOnly = parseBooleanFlag(meta["readOnly"]) == true
        val noTools = parseBooleanFlag(meta["noTools"]) == true
        val enableMcp = parseBooleanFlag(meta["enableMcp"])
        val appendPrompts = parseAppendSystemPrompt(meta["appendSystemPrompt"])

        return RoleSpec(
            id = id,
            description = meta["description"].orEmpty().trim(),
            systemPrompt = body.trim().takeIf { it.isNotEmpty() },
            appendSystemPrompt = appendPrompts,
            modelSpec = meta["model"]?.trim()?.takeIf { it.isNotEmpty() },
            provider = meta["provider"]?.trim()?.takeIf { it.isNotEmpty() },
            cliBackend = meta["cliBackend"]?.trim()?.takeIf { it.isNotEmpty() },
            thinkingLevel = thinking,
            toolNames = tools,
            noTools = noTools,
            enableMcp = enableMcp,
            cliPermission = cliPerm,
            readOnly = readOnly,
        )
    }

    /**
     * Serializes a [RoleSpec] into canonical YAML-frontmatter Markdown preserving every field.
     */
    public fun serializeRoleMarkdown(spec: RoleSpec): String = buildString {
        appendLine("---")
        appendLine("name: ${escapeFrontmatterLine(spec.id.trim())}")
        if (spec.description.isNotBlank()) {
            appendLine("description: ${escapeFrontmatterLine(spec.description.trim())}")
        }
        spec.modelSpec?.trim()?.takeIf { it.isNotEmpty() }?.let {
            appendLine("model: ${escapeFrontmatterLine(it)}")
        }
        spec.provider?.trim()?.takeIf { it.isNotEmpty() }?.let {
            appendLine("provider: ${escapeFrontmatterLine(it)}")
        }
        spec.cliBackend?.trim()?.takeIf { it.isNotEmpty() }?.let {
            appendLine("cliBackend: ${escapeFrontmatterLine(it)}")
        }
        spec.thinkingLevel?.let {
            appendLine("thinking: ${it.name.lowercase()}")
        }
        spec.toolNames?.map { it.trim() }?.filter { it.isNotEmpty() }?.takeIf { it.isNotEmpty() }?.let { tools ->
            appendLine("tools: ${tools.joinToString(", ")}")
        }
        if (spec.noTools) {
            appendLine("noTools: true")
        }
        spec.enableMcp?.let { mcp ->
            appendLine("enableMcp: $mcp")
        }
        spec.cliPermission?.let { perm ->
            appendLine("cliPermission: ${cliPermissionWireName(perm)}")
        }
        appendLine("readOnly: ${spec.readOnly}")
        if (spec.appendSystemPrompt.isNotEmpty()) {
            val encoded = PikAiJson.encodeToString(STRING_LIST_SERIALIZER, spec.appendSystemPrompt)
            appendLine("appendSystemPrompt: $encoded")
        }
        appendLine("---")
        val body = spec.systemPrompt?.trim()
        if (!body.isNullOrEmpty()) {
            appendLine()
            appendLine(body)
        }
    }

    public fun saveRole(
        spec: RoleSpec,
        toProject: Boolean,
        cwd: String,
        agentDir: String? = null,
        projectTrusted: Boolean = false,
        fs: FileSystem = defaultFileSystem(),
    ): String {
        val cleanId = spec.id.trim()
        require(isValidSafeId(cleanId)) {
            "Role id '$cleanId' must match ${SAFE_ID_REGEX.pattern} without path traversal segments"
        }
        if (toProject && !projectTrusted) {
            throw LoopSecurityException(
                "Refusing to write project role card '.pik/agents/$cleanId.md' in untrusted workspace '$cwd'. " +
                    "Trust this project first or save to Global roles.",
            )
        }
        val dir = if (toProject) projectAgentsDir(cwd, fs) else globalAgentsDir(agentDir, fs)
        fs.mkdirs(dir)
        val target = fs.resolve(dir, "$cleanId.md")
        fs.writeText(target, serializeRoleMarkdown(spec.copy(id = cleanId)))
        return target
    }

    /**
     * Batch-persists multiple Role cards (e.g., all AI-drafted domain roles) to Global or trusted Project scope.
     */
    public fun saveRolesBatch(
        specs: List<RoleSpec>,
        toProject: Boolean,
        cwd: String,
        agentDir: String? = null,
        projectTrusted: Boolean = false,
        fs: FileSystem = defaultFileSystem(),
    ): List<String> {
        if (specs.isEmpty()) return emptyList()
        if (toProject && !projectTrusted) {
            throw LoopSecurityException(
                "Refusing to batch-write ${specs.size} project role card(s) to '.pik/agents' in untrusted workspace '$cwd'. " +
                    "Trust this project first or save to Global roles.",
            )
        }
        for (spec in specs) {
            val cleanId = spec.id.trim()
            require(isValidSafeId(cleanId)) {
                "Role id '$cleanId' must match ${SAFE_ID_REGEX.pattern} without path traversal segments"
            }
        }
        val savedPaths = ArrayList<String>(specs.size)
        for (spec in specs) {
            savedPaths += saveRole(
                spec = spec,
                toProject = toProject,
                cwd = cwd,
                agentDir = agentDir,
                projectTrusted = projectTrusted,
                fs = fs,
            )
        }
        return savedPaths
    }

    public fun deleteRole(
        roleId: String,
        fromProject: Boolean,
        cwd: String,
        agentDir: String? = null,
        projectTrusted: Boolean = false,
        fs: FileSystem = defaultFileSystem(),
    ): Boolean {
        val cleanId = roleId.trim()
        require(isValidSafeId(cleanId)) { "Invalid role id '$cleanId'" }
        if (fromProject && !projectTrusted) {
            throw LoopSecurityException("Refusing to delete project role card in untrusted workspace '$cwd'")
        }
        val dir = if (fromProject) projectAgentsDir(cwd, fs) else globalAgentsDir(agentDir, fs)
        val target = fs.resolve(dir, "$cleanId.md")
        if (!fs.exists(target) || !fs.isFile(target)) return false
        return fs.delete(target)
    }

    public fun savePlanJson(
        plan: LoopPlan,
        toProject: Boolean,
        cwd: String,
        agentDir: String? = null,
        projectTrusted: Boolean = false,
        fs: FileSystem = defaultFileSystem(),
    ): String {
        val cleanId = plan.id.trim()
        require(isValidSafeId(cleanId)) {
            "Plan id '$cleanId' must match ${SAFE_ID_REGEX.pattern} without path traversal segments"
        }
        if (toProject && !projectTrusted) {
            throw LoopSecurityException(
                "Refusing to write project loop plan '.pik/loops/$cleanId.json' in untrusted workspace '$cwd'. " +
                    "Trust this project first or save to Global plans.",
            )
        }
        val dir = if (toProject) projectLoopsDir(cwd, fs) else globalLoopsDir(agentDir, fs)
        fs.mkdirs(dir)
        val target = fs.resolve(dir, "$cleanId.json")
        val normalized = plan.copy(id = cleanId, sourcePath = null)
        fs.writeText(target, PRETTY_JSON.encodeToString(LoopPlan.serializer(), normalized) + "\n")
        return target
    }

    private fun parseBooleanFlag(raw: String?): Boolean? = when (raw?.trim()?.lowercase()) {
        "true", "yes", "1" -> true
        "false", "no", "0" -> false
        else -> null
    }

    private fun parseAppendSystemPrompt(raw: String?): List<String> {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return emptyList()
        if (trimmed.startsWith("[")) {
            val decoded = runCatching { PikAiJson.decodeFromString(STRING_LIST_SERIALIZER, trimmed) }.getOrNull()
            if (decoded != null) return decoded.filter { it.isNotBlank() }
        }
        return trimmed.split("||").map { it.trim() }.filter { it.isNotEmpty() }
    }

    private fun escapeFrontmatterLine(value: String): String =
        value.replace("\r", " ").replace("\n", " ").trim()
}
