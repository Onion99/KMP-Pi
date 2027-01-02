package dev.pik.coding.loop

import dev.pik.agent.AgentEvent
import dev.pik.agent.asAssistantOrNull
import dev.pik.ai.model.Context
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.SimpleStreamOptions
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.UserMessage
import dev.pik.ai.model.isCliBackend
import dev.pik.ai.stream.AssistantMessageEvent
import dev.pik.ai.util.normalizeContext
import dev.pik.cli.config.CliPermissionPolicy
import dev.pik.coding.platform.FileSystem
import dev.pik.coding.platform.defaultFileSystem
import dev.pik.coding.runtime.AgentSession
import dev.pik.coding.runtime.AgentSessionEvent
import dev.pik.coding.sdk.CreateAgentSessionOptions
import dev.pik.coding.sdk.createAgentSession
import dev.pik.coding.session.SessionManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

public enum class LoopAiDraftPhase {
    DRAFTING,
    REPAIRING,
    VALIDATING,
}

public data class LoopAiDraftProgress(
    val phase: LoopAiDraftPhase,
    val receivedChars: Int = 0,
    val attempt: Int = 1,
    val statusHint: String = "",
)

/**
 * Isolated single-turn text completer used by [LoopPlanAiDrafter].
 * Accepts an optional streaming [onDelta] callback for live progress feedback.
 */
public fun interface LoopPlanTextCompleter {
    public suspend fun complete(
        systemPrompt: String,
        userPrompt: String,
        onDelta: ((String) -> Unit)?,
    ): String
}

public data class LoopAiDraftRequest(
    val prompt: String,
    val availableRoles: List<RoleEntry>,
    val availableModels: List<String> = emptyList(),
    val defaultModelSpec: String? = null,
    val workspaceEntries: List<String> = emptyList(),
    val currentPlan: LoopPlan? = null,
    val cwd: String,
    val projectTrusted: Boolean,
    val fs: FileSystem = defaultFileSystem(),
    val onProgress: ((LoopAiDraftProgress) -> Unit)? = null,
)

public data class LoopAiDraftOutcome(
    val plan: LoopPlan,
    val validation: LoopValidationResult,
    val aiGeneratedRoleIds: Set<String>,
    val reusedExistingRoleIds: Set<String>,
    val repaired: Boolean,
    val attempts: Int,
    val rawJson: String,
    val warnings: List<String> = emptyList(),
)

/**
 * One-sentence AI LoopPlan drafter (`一句话起草`).
 *
 * Capabilities:
 * - Domain-complete Role & Blueprint synthesis: given a broad domain goal such as
 *   `"定制godot循环开发蓝图"`, architects complete domain-specialized [RoleSpec]s (rich `systemPrompt`,
 *   `thinkingLevel`, `readOnly`, `toolNames`, `cliPermission`) AND maps them into a full recursive
 *   [LoopPlan] AST (`Sequence`, `Repeat`, `Parallel`, `Branch`, `Step`, `StepVerifierSpec`).
 * - Explicit Role-mapped pipeline drafting: when the user names existing roles (e.g. `planner`,
 *   `coder`, `reviewer`, `auditor`), reuses discovered Role cards and wires verifiers/branches/lanes.
 * - Live streaming progress via `onProgress` without touching the main chat session history.
 * - Strict fail-closed sanitization + 1-round automatic [LoopPlanValidator] self-repair.
 * - Never auto-starts execution: always lands the validated [LoopPlan] back in Loop Studio.
 */
public object LoopPlanAiDrafter {
    private val WRITE_TOOL_NAMES: Set<String> = setOf("write", "edit", "bash", "powershell")
    private val IGNORED_WORKSPACE_DIRS: Set<String> = setOf(
        ".git",
        ".gradle",
        ".idea",
        "build",
        "out",
        "target",
        "node_modules",
        ".godot",
        ".agy-loop",
    )

    private val PRETTY_JSON: Json = Json(PikAiJson) {
        prettyPrint = true
        encodeDefaults = true
        explicitNulls = false
    }

    public fun collectWorkspaceEntries(
        cwd: String,
        fs: FileSystem = defaultFileSystem(),
        maxEntries: Int = 40,
    ): List<String> {
        if (!fs.exists(cwd) || !fs.isDirectory(cwd)) return emptyList()
        return runCatching {
            fs.listDir(cwd)
                .filter { it.name !in IGNORED_WORKSPACE_DIRS }
                .sortedWith(compareBy<dev.pik.coding.platform.DirEntry> { !it.isDirectory }.thenBy { it.name.lowercase() })
                .take(maxEntries)
                .map { if (it.isDirectory) "${it.name}/" else it.name }
        }.getOrDefault(emptyList())
    }

    public fun collectAvailableModelSpecs(
        session: AgentSession,
        maxModels: Int = 24,
    ): List<String> {
        val all = runCatching { session.modelRegistry.getAll() }.getOrDefault(emptyList())
        if (all.isEmpty()) return emptyList()
        val active = session.model
        val ordered = buildList {
            add("${active.provider}/${active.id}")
            for (m in all) {
                val spec = "${m.provider}/${m.id}"
                if (spec !in this) add(spec)
                if (size >= maxModels) break
            }
        }
        return ordered
    }

    /**
     * Builds an isolated [LoopPlanTextCompleter] backed by [session]'s active model & auth config.
     * Does NOT mutate [session.messages] or [session.sessionManager].
     */
    public fun completerForSession(session: AgentSession): LoopPlanTextCompleter =
        LoopPlanTextCompleter { systemPrompt, userPrompt, onDelta ->
            val model = session.model

            if (model.isCliBackend) {
                val ephemeral = createAgentSession(
                    CreateAgentSessionOptions(
                        cwd = session.cwd,
                        agentDir = session.agentDir,
                        model = model,
                        systemPrompt = systemPrompt,
                        noTools = true,
                        cliPermission = CliPermissionPolicy.PLAN,
                        enableMcp = false,
                        sessionManager = SessionManager.inMemory(session.cwd),
                        settingsManager = session.settingsManager,
                        modelRegistry = session.modelRegistry,
                        skipModelRegistryMutation = true,
                        authManager = session.authManager,
                        streamFn = session.turnStreamFn,
                        cliBackendRegistry = session.cliBackendRegistry,
                        ownsCliBackendRegistry = false,
                        includeContextFiles = false,
                        includeSkills = false,
                        includePromptTemplates = false,
                        fs = session.fs,
                        processExecutor = session.processExecutor,
                    ),
                )
                val unsubscribe = ephemeral.subscribe { ev ->
                    if (ev is AgentSessionEvent.Agent) {
                        val ae = ev.event
                        if (ae is AgentEvent.MessageUpdate) {
                            val ame = ae.assistantMessageEvent
                            if (ame is AssistantMessageEvent.TextDelta && ame.delta.isNotEmpty()) {
                                onDelta?.invoke(ame.delta)
                            }
                        }
                    }
                }
                try {
                    ephemeral.prompt(userPrompt)
                    val lastAssistant = ephemeral.messages.lastOrNull { it.role == "assistant" }
                        ?.asAssistantOrNull()
                        ?: throw IllegalStateException("AI drafter CLI backend returned no assistant response.")
                    if (lastAssistant.stopReason == StopReason.ERROR || lastAssistant.stopReason == StopReason.ABORTED) {
                        throw IllegalStateException(
                            "AI drafter failed: ${lastAssistant.errorMessage ?: lastAssistant.stopReason}",
                        )
                    }
                    lastAssistant.content.filterIsInstance<TextContent>().joinToString("") { it.text }.trim()
                } finally {
                    unsubscribe()
                    withContext(NonCancellable) {
                        runCatching { ephemeral.close() }
                    }
                }
            } else {
                val explicitKey = session.modelRegistry.getApiKeyOverride(model.provider)
                val authRes = if (explicitKey == null) session.authManager?.resolveAuth(model.provider) else null
                val apiKey = explicitKey ?: authRes?.auth?.apiKey ?: session.modelRegistry.resolveApiKey(model.provider)
                val ctx = normalizeContext(
                    Context(
                        systemPrompt = systemPrompt,
                        messages = listOf(UserMessage(userPrompt)),
                    ),
                )
                val maxTokens = minOf(12_288, model.maxTokens.coerceAtLeast(4_096))
                val stream = session.turnStreamFn(
                    model,
                    ctx,
                    SimpleStreamOptions(
                        apiKey = apiKey,
                        headers = authRes?.auth?.headers,
                        providerEnv = authRes?.env,
                        maxTokens = maxTokens,
                    ),
                )
                try {
                    stream.collect { ev ->
                        if (ev is AssistantMessageEvent.TextDelta && ev.delta.isNotEmpty()) {
                            onDelta?.invoke(ev.delta)
                        }
                    }
                    val response = stream.result()
                    if (response.stopReason == StopReason.ERROR || response.stopReason == StopReason.ABORTED) {
                        throw IllegalStateException(
                            "AI drafter failed: ${response.errorMessage ?: response.stopReason}",
                        )
                    }
                    response.content.filterIsInstance<TextContent>().joinToString("") { it.text }.trim()
                } catch (ce: CancellationException) {
                    stream.cancel()
                    throw ce
                }
            }
        }

    public suspend fun draft(
        request: LoopAiDraftRequest,
        completer: LoopPlanTextCompleter,
    ): LoopAiDraftOutcome {
        val cleanPrompt = request.prompt.trim()
        require(cleanPrompt.isNotEmpty()) { "Draft prompt cannot be blank." }

        val systemPrompt = buildSystemPrompt()
        val userPrompt = buildUserPrompt(request)

        var receivedAttempt1 = 0
        request.onProgress?.invoke(
            LoopAiDraftProgress(
                phase = LoopAiDraftPhase.DRAFTING,
                receivedChars = 0,
                attempt = 1,
                statusHint = "正在生成角色与蓝图...",
            ),
        )
        val raw1 = completer.complete(systemPrompt, userPrompt) { delta ->
            receivedAttempt1 += delta.length
            request.onProgress?.invoke(
                LoopAiDraftProgress(
                    phase = LoopAiDraftPhase.DRAFTING,
                    receivedChars = receivedAttempt1,
                    attempt = 1,
                    statusHint = "接收模型响应 (${receivedAttempt1} chars)...",
                ),
            )
        }

        request.onProgress?.invoke(
            LoopAiDraftProgress(
                phase = LoopAiDraftPhase.VALIDATING,
                receivedChars = receivedAttempt1,
                attempt = 1,
                statusHint = "解析并校验 LoopPlan...",
            ),
        )

        val attempt1Result = runCatching {
            val json1 = extractJsonObject(raw1)
            val decoded1 = PikAiJson.decodeFromString(LoopPlan.serializer(), json1)
            val hydrated1 = hydrateAndSanitize(decoded1, request)
            val val1 = LoopPlanValidator.validate(
                plan = hydrated1.plan,
                baseCwd = request.cwd,
                projectTrusted = request.projectTrusted,
                fromProjectConfig = false,
                fs = request.fs,
            )
            Triple(json1, hydrated1, val1)
        }

        if (attempt1Result.isSuccess) {
            val (json1, hydrated1, val1) = attempt1Result.getOrThrow()
            if (val1.isValid) {
                return LoopAiDraftOutcome(
                    plan = hydrated1.plan,
                    validation = val1,
                    aiGeneratedRoleIds = hydrated1.aiGeneratedRoleIds,
                    reusedExistingRoleIds = hydrated1.reusedExistingRoleIds,
                    repaired = false,
                    attempts = 1,
                    rawJson = json1,
                    warnings = hydrated1.warnings,
                )
            }

            // Attempt 2: 1-round automatic repair for validation errors
            val repairPrompt = buildRepairPrompt(
                originalPrompt = cleanPrompt,
                previousOutput = json1,
                diagnostics = val1.errors.joinToString("\n") { "- [${it.code}] ${it.path}: ${it.message}" },
            )
            return runRepairAttempt(
                systemPrompt = systemPrompt,
                repairPrompt = repairPrompt,
                request = request,
                completer = completer,
                fallbackPlan = hydrated1.plan,
                fallbackValidation = val1,
                fallbackHydrated = hydrated1,
                fallbackJson = json1,
            )
        } else {
            // Attempt 2: 1-round automatic repair for JSON parse / schema decode errors
            val errMsg = attempt1Result.exceptionOrNull()?.message ?: "Malformed JSON response"
            val repairPrompt = buildRepairPrompt(
                originalPrompt = cleanPrompt,
                previousOutput = raw1.take(6_000),
                diagnostics = "- [JSON_DECODE_ERROR] $errMsg",
            )
            return runRepairAttempt(
                systemPrompt = systemPrompt,
                repairPrompt = repairPrompt,
                request = request,
                completer = completer,
                fallbackPlan = null,
                fallbackValidation = null,
                fallbackHydrated = null,
                fallbackJson = raw1,
            )
        }
    }

    private suspend fun runRepairAttempt(
        systemPrompt: String,
        repairPrompt: String,
        request: LoopAiDraftRequest,
        completer: LoopPlanTextCompleter,
        fallbackPlan: LoopPlan?,
        fallbackValidation: LoopValidationResult?,
        fallbackHydrated: HydratedPlanResult?,
        fallbackJson: String,
    ): LoopAiDraftOutcome {
        var receivedAttempt2 = 0
        request.onProgress?.invoke(
            LoopAiDraftProgress(
                phase = LoopAiDraftPhase.REPAIRING,
                receivedChars = 0,
                attempt = 2,
                statusHint = "检测到校验问题，自动修复中...",
            ),
        )
        val raw2 = completer.complete(systemPrompt, repairPrompt) { delta ->
            receivedAttempt2 += delta.length
            request.onProgress?.invoke(
                LoopAiDraftProgress(
                    phase = LoopAiDraftPhase.REPAIRING,
                    receivedChars = receivedAttempt2,
                    attempt = 2,
                    statusHint = "自动修复 (${receivedAttempt2} chars)...",
                ),
            )
        }
        request.onProgress?.invoke(
            LoopAiDraftProgress(
                phase = LoopAiDraftPhase.VALIDATING,
                receivedChars = receivedAttempt2,
                attempt = 2,
                statusHint = "二次校验 LoopPlan...",
            ),
        )
        val parsed2 = runCatching {
            val json2 = extractJsonObject(raw2)
            val decoded2 = PikAiJson.decodeFromString(LoopPlan.serializer(), json2)
            val hydrated2 = hydrateAndSanitize(decoded2, request)
            val val2 = LoopPlanValidator.validate(
                plan = hydrated2.plan,
                baseCwd = request.cwd,
                projectTrusted = request.projectTrusted,
                fromProjectConfig = false,
                fs = request.fs,
            )
            Triple(json2, hydrated2, val2)
        }
        if (parsed2.isSuccess) {
            val (json2, hydrated2, val2) = parsed2.getOrThrow()
            return LoopAiDraftOutcome(
                plan = hydrated2.plan,
                validation = val2,
                aiGeneratedRoleIds = hydrated2.aiGeneratedRoleIds,
                reusedExistingRoleIds = hydrated2.reusedExistingRoleIds,
                repaired = true,
                attempts = 2,
                rawJson = json2,
                warnings = hydrated2.warnings,
            )
        }
        if (fallbackPlan != null && fallbackValidation != null && fallbackHydrated != null) {
            return LoopAiDraftOutcome(
                plan = fallbackPlan,
                validation = fallbackValidation,
                aiGeneratedRoleIds = fallbackHydrated.aiGeneratedRoleIds,
                reusedExistingRoleIds = fallbackHydrated.reusedExistingRoleIds,
                repaired = false,
                attempts = 2,
                rawJson = fallbackJson,
                warnings = fallbackHydrated.warnings + "Auto-repair decode failed: ${parsed2.exceptionOrNull()?.message}",
            )
        }
        throw IllegalStateException(
            "AI drafter failed to produce a valid LoopPlan JSON after 2 attempts: ${parsed2.exceptionOrNull()?.message}",
        )
    }

    public fun buildSystemPrompt(): String = """
You are the Pik Loop Blueprint Architect.
Your job is to transform a user's natural-language requirement into a COMPLETE, PRODUCTION-READY, EXECUTABLE `LoopPlan` JSON (schema version 1) with BOTH:
1. Complete, high-signal `roles` definitions (`RoleSpec` map) tailored to the domain, AND
2. Exact, coherent `root` AST mapping (`Sequence`, `Repeat`, `Parallel`, `Branch`, `Step`) where EVERY `Step.roleId` maps cleanly to an entry in `roles`.

CRITICAL OUTPUT RULE:
- Output ONLY ONE raw JSON object matching `LoopPlan` version 1.
- Do NOT wrap in prose or explanations. No trailing comments.

ROLE ARCHITECTURE RULES:
1. **Domain / Project Blueprint Requests** (e.g., "定制godot循环开发蓝图", "全栈微服务迭代闭环", "游戏引擎渲染器优化循环"):
   - Do NOT lazily dump everything onto generic `planner`/`coder`/`reviewer` with 1-line stub descriptions!
   - Architect 4 to 8 cohesive, domain-specialized Roles (for example in Godot: `godot-architect`, `narrative-designer`, `gdscript-coder`, `ui-shader-artist`, `audio-composer`, `slice-integrator`, `godot-critic`).
   - EVERY Role MUST include:
     - `id`: safe kebab-case matching `^[A-Za-z0-9._-]+${'$'}` (and matching its key in `roles`)
     - `description`: concise role responsibility & stage cue (in the user's language)
     - `systemPrompt`: rich, actionable multi-point instructions defining domain craft standards, expected files/outputs, verification expectations, and exact `loop_handoff` verdicts / `blackboard_writes` keys
     - `thinkingLevel`: `"xhigh"` or `"high"` for architects/critics/directors, `"medium"` or `"high"` for coders/artists/integrators
     - `readOnly`, `toolNames`, `cliPermission`:
       - Read-only roles (explorers, architects, reviewers, critics, auditors): `"readOnly": true`, `"toolNames": ["read", "grep", "find", "ls"]`, `"cliPermission": "plan"`
       - Writer roles (coders, integrators, artists, audio): `"readOnly": false`, `"cliPermission": "accept-edits"`
     - `modelSpec`: ONLY use an exact `"provider/id"` from `<available_models>` if specializing a role, otherwise OMIT `modelSpec` so it inherits the active model. NEVER invent model IDs.
2. **Explicit Role-Named Pipeline Requests** (e.g., "让 planner 拆任务，coder 写完跑 piktest，reviewer 不过打回 coder，同时开只读 auditor 巡检"):
   - Reuse the exact matching Role IDs from `<available_roles>` and wire exact verifiers, mailboxes, branches, and parallel lanes.
3. **Every Role in `roles` MUST be mapped by at least one `Step` in `root`, and EVERY `Step.roleId` MUST exist in `roles`.**

LOOPPLAN V1 JSON SCHEMA (polymorphic discriminator is `"type"`):
- Top-level fields:
  - `"version": 1`
  - `"id"`: safe slug matching `^[A-Za-z0-9._-]+${'$'}`
  - `"name"`: concise human-readable blueprint title
  - `"description"`: 1-2 sentence overview of topology & roles
  - `"goal"`: rich executable goal statement derived from user's prompt (in user's language)
  - `"roles"`: map of `<roleId>` -> `{ "id", "description", "systemPrompt", "thinkingLevel"?, "toolNames"?, "noTools"?, "enableMcp"?, "cliPermission"?, "readOnly" }`
  - `"root"`: one of the 5 `LoopNode` types below
  - `"guardrails"`: `{ "maxIterations": 10, "maxTotalSteps": 80, "stepTimeoutMs": 600000 }`
  - `"initialBlackboard"`: optional string-to-string map for shared state slots (e.g. `project_scope`, `current_slice`)

- `LoopNode` types (EVERY node MUST have a unique safe `"id"` matching `^[A-Za-z0-9._-]+${'$'}`):
  1. `Step`: `{ "type": "step", "id": "...", "roleId": "...", "promptTemplate": "...", "sessionPolicy": { "type": "fresh" } | { "type": "reuse_role", "maxStepsPerSession": 4 }, "readSlots": [...], "writeSlot": "...", "consumeMailbox": "...", "publishToMailbox": "...", "verifier": { "command": "...", "timeoutMs": 120000, "runOnlyOnVerdicts": [] } }`
  2. `Sequence`: `{ "type": "sequence", "id": "...", "steps": [ <LoopNode>... ], "stopOnVerdicts": [] }`
  3. `Repeat`: `{ "type": "repeat", "id": "...", "body": <LoopNode>, "trigger": { "type": "immediate" } | { "type": "cooldown", "delayMs": 3000 } | { "type": "on_mailbox", "channel": "review-mail", "runFirstImmediately": false }, "stopWhen": { "type": "verdict_equals", "verdict": "DONE", "fromStepId": "..." } | { "type": "verdict_in", "verdicts": ["APPROVED", "DONE"], "fromStepId": "..." } | { "type": "blackboard_equals", "key": "...", "expected": "..." } | { "type": "never" }, "guardrails": { "maxIterations": 8, "maxTotalSteps": 40 }, "closeMailboxesOnExit": [] }`
  4. `Parallel`: `{ "type": "parallel", "id": "...", "join": "WAIT_ALL" | "FIRST_COMPLETE_CANCEL_OTHERS" | "FAIL_FAST", "workspacePolicy": "SHARED_IF_SINGLE_WRITER" | "GIT_WORKTREE_PER_TRACK" | "SERIALIZE_WORKSPACE_LOCK", "branches": [ { "trackId": "...", "label": "...", "workspace": { "type": "shared" } | { "type": "read_only" } | { "type": "git_worktree", "baseRef": "HEAD", "branchPrefix": "pik-loop" } | { "type": "follow_track", "targetTrackId": "...", "readOnly": true }, "node": <LoopNode> } ] }`
  5. `Branch`: `{ "type": "branch", "id": "...", "selector": { "type": "last_verdict", "stepId": "..." } | { "type": "blackboard", "key": "..." } | { "type": "last_verifier_passed", "stepId": "..." }, "cases": { "REVISE": <LoopNode>, ... }, "otherwise": <LoopNode>? }`

HARD VALIDATION INVARIANTS (MUST SATISFY):
1. All `plan.id`, `node.id`, `role.id`, and `branch.trackId` MUST be unique safe IDs (`^[A-Za-z0-9._-]+${'$'}`).
2. `Parallel` workspace safety:
   - If >= 2 parallel branches contain non-readOnly writer roles, set `"workspacePolicy": "GIT_WORKTREE_PER_TRACK"` and give EVERY writer branch `"workspace": { "type": "git_worktree" }` (and read-only branches `"workspace": { "type": "read_only" }` or `{ "type": "follow_track", "targetTrackId": "<writerTrackId>", "readOnly": true }`).
   - If only 1 branch writes and others are read-only, use `"workspacePolicy": "SHARED_IF_SINGLE_WRITER"`, give the writer `{ "type": "shared" }`, and give read-only branches `{ "type": "follow_track", "targetTrackId": "<writerTrackId>", "readOnly": true }` or `{ "type": "read_only" }`.
   - If ALL branches are read-only, give every branch `"workspace": { "type": "read_only" }`.
3. `Branch` MUST have at least one entry in `cases` or a non-null `otherwise`. Every `Sequence` MUST have >= 1 step. Every `Parallel` MUST have >= 1 branch.
4. `readOnly: true` roles MUST NOT include `write`, `edit`, `bash`, or `powershell` in `toolNames`, and MUST NOT use `accept-edits`, `auto`, or `yolo` for `cliPermission`.
5. Never use `"cliPermission": "yolo"` or `"auto"`.
6. **Strict Static Semantic Graph Invariants (ALL are hard validation errors)**:
   - Every `Repeat.stopWhen.fromStepId` (when non-null) MUST reference a `Step.id` inside that `Repeat`'s own `body` subtree.
   - Every `Branch.selector.stepId` (when non-null) MUST reference an existing `Step.id` in `root`.
   - Every key in `Step.readSlots` MUST be declared in `initialBlackboard`, a `Step.writeSlot`, or a `Repeat.emitOnExitSlot`.
   - Every `TriggerPolicy.OnMailbox.channel` and `Step.consumeMailbox` MUST have a matching `Step.publishToMailbox` or `Repeat.closeMailboxesOnExit` (or `idleTimeoutMs`, or live inside a `FIRST_COMPLETE_CANCEL_OTHERS` parallel).
   - Never copy a role's `systemPrompt` verbatim into `Step.promptTemplate`; leave `promptTemplate` empty `""` to inherit `role.systemPrompt` or provide a concise stage-specific instruction.

COMPACT CANONICAL EXAMPLE (Domain Studio Pattern):
{
  "version": 1,
  "id": "godot-slice-studio",
  "name": "Godot 4 垂直切片迭代工作室",
  "description": "概念并行探索 -> 架构骨架初始化 -> 切片主循环(GDScript核心实现 -> 美术/音频双轨并行 -> 场景集成 -> 只读评委条件返工)",
  "goal": "在 Godot 4 中持续迭代可运行的垂直切片，贯通核心玩法、视觉着色器、自适应音效与自动化校验。",
  "roles": {
    "godot-architect": {
      "id": "godot-architect",
      "description": "只读玩法与 Godot 4 场景树架构师",
      "systemPrompt": "你是资深 Godot 4 架构总监。以只读模式审视工作区并输出场景树分层、信号总线、Autoload 与里程碑契约到 Blackboard 槽位 `arch_spec`，完成后返回 verdict=\"SPEC_READY\"。",
      "thinkingLevel": "high",
      "toolNames": ["read", "grep", "find", "ls"],
      "cliPermission": "plan",
      "readOnly": true
    },
    "gdscript-coder": {
      "id": "gdscript-coder",
      "description": "Godot 4 核心玩法与状态机 GDScript 工程师",
      "systemPrompt": "根据 `arch_spec` 与 `revision_directive` 编写强类型 GDScript 与 `.tscn` 场景逻辑，确保零语法错误并可无头检查，完成后返回 verdict=\"CODE_READY\"。",
      "thinkingLevel": "high",
      "cliPermission": "accept-edits",
      "readOnly": false
    },
    "godot-critic": {
      "id": "godot-critic",
      "description": "只读 QA 评委与条件返工门禁",
      "systemPrompt": "只读审查本轮切片代码、场景配置与验证报告。未达标返回 verdict=\"REVISE_LOGIC\" 并在 blackboard_writes 写入 `revision_directive`；全部达标返回 verdict=\"APPROVED\"。",
      "thinkingLevel": "xhigh",
      "toolNames": ["read", "grep", "find", "ls"],
      "cliPermission": "plan",
      "readOnly": true
    }
  },
  "root": {
    "type": "sequence",
    "id": "master-flow",
    "steps": [
      {
        "type": "step",
        "id": "step-arch",
        "roleId": "godot-architect",
        "promptTemplate": "梳理工作区并制定当前 Godot 4 切片架构与验证规范，写入 `arch_spec`。",
        "writeSlot": "arch_spec"
      },
      {
        "type": "repeat",
        "id": "slice-loop",
        "trigger": { "type": "immediate" },
        "stopWhen": { "type": "verdict_in", "verdicts": ["APPROVED", "DONE"], "fromStepId": "step-critic" },
        "guardrails": { "maxIterations": 6, "maxTotalSteps": 30 },
        "body": {
          "type": "sequence",
          "id": "slice-body",
          "steps": [
            {
              "type": "step",
              "id": "step-code",
              "roleId": "gdscript-coder",
              "promptTemplate": "按 `arch_spec` 与 `revision_directive` 实现当前切片玩法逻辑。",
              "readSlots": ["arch_spec", "revision_directive"]
            },
            {
              "type": "step",
              "id": "step-critic",
              "roleId": "godot-critic",
              "promptTemplate": "审查切片实现质量与完整性，输出 APPROVED 或 REVISE_LOGIC。",
              "readSlots": ["arch_spec"],
              "writeSlot": "revision_directive"
            },
            {
              "type": "branch",
              "id": "branch-rework",
              "selector": { "type": "last_verdict", "stepId": "step-critic" },
              "cases": {
                "REVISE_LOGIC": {
                  "type": "step",
                  "id": "step-rework-code",
                  "roleId": "gdscript-coder",
                  "promptTemplate": "按 `revision_directive` 修复所有缺陷。",
                  "readSlots": ["revision_directive"]
                }
              }
            }
          ]
        }
      }
    ]
  },
  "guardrails": { "maxIterations": 10, "maxTotalSteps": 60 },
  "initialBlackboard": { "current_slice": "slice_01" }
}
""".trimIndent()

    public fun buildUserPrompt(request: LoopAiDraftRequest): String = buildString {
        appendLine("<user_request>")
        appendLine(request.prompt.trim())
        appendLine("</user_request>")
        appendLine()

        if (request.workspaceEntries.isNotEmpty()) {
            appendLine("<workspace_snapshot>")
            appendLine("Top-level entries in current workspace (${request.workspaceEntries.size}):")
            appendLine(request.workspaceEntries.joinToString(", "))
            appendLine("</workspace_snapshot>")
            appendLine()
        }

        appendLine("<available_models>")
        appendLine("Active default model: ${request.defaultModelSpec ?: "(session default)"}")
        if (request.availableModels.isNotEmpty()) {
            appendLine("Registered models (ONLY use exact entries below if specifying role.modelSpec; otherwise omit modelSpec):")
            for (m in request.availableModels) {
                appendLine("  - $m")
            }
        }
        appendLine("</available_models>")
        appendLine()

        appendLine("<available_roles>")
        for (entry in request.availableRoles) {
            val s = entry.spec
            val perm = if (s.readOnly) "RO" else "RW"
            val model = s.modelSpec ?: "default"
            val src = entry.source.name.lowercase()
            appendLine("  - ${s.id} [$perm · $src · model=$model]: ${s.description}")
        }
        appendLine("</available_roles>")

        val current = request.currentPlan
        if (current != null) {
            appendLine()
            appendLine("<current_blueprint_summary>")
            appendLine("Plan id=${current.id}, name=${current.name}, roles=${current.roles.keys.joinToString(",")}")
            if (current.goal.isNotBlank()) {
                appendLine("Current goal: ${current.goal.take(240)}")
            }
            appendLine("If the user is asking for a brand-new domain blueprint, replace freely with domain-specialized roles & AST. If asking to refine/add to the current blueprint, evolve it smoothly.")
            appendLine("</current_blueprint_summary>")
        }
        appendLine()
        appendLine("Return ONLY the complete valid LoopPlan v1 JSON object now.")
    }

    private fun buildRepairPrompt(
        originalPrompt: String,
        previousOutput: String,
        diagnostics: String,
    ): String = buildString {
        appendLine("Your previous LoopPlan v1 JSON for the request below failed schema/validation checks.")
        appendLine()
        appendLine("<original_request>")
        appendLine(originalPrompt)
        appendLine("</original_request>")
        appendLine()
        appendLine("<validation_errors>")
        appendLine(diagnostics)
        appendLine("</validation_errors>")
        appendLine()
        appendLine("<previous_output>")
        appendLine(previousOutput.take(8_000))
        appendLine("</previous_output>")
        appendLine()
        appendLine("Fix ALL errors while preserving the rich domain Roles, their systemPrompts, and the full AST intent. Return ONLY the corrected valid LoopPlan v1 JSON object.")
    }

    /**
     * Extracts the outermost balanced JSON object from raw model output, stripping `<think>...</think>`
     * blocks and Markdown code fences safely.
     */
    public fun extractJsonObject(raw: String): String {
        val withoutThink = raw.replace(Regex("<think>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE), "").trim()
        val fenceRegex = Regex("```(?:json)?\\s*\\n?([\\s\\S]*?)```", RegexOption.IGNORE_CASE)
        val candidates = buildList {
            fenceRegex.findAll(withoutThink).forEach { m -> add(m.groupValues[1].trim()) }
            add(withoutThink)
        }
        for (candidate in candidates) {
            extractFirstBalancedBraces(candidate)?.let { return it }
        }
        throw IllegalArgumentException("No JSON object found in model output")
    }

    private fun extractFirstBalancedBraces(text: String): String? {
        val start = text.indexOf('{')
        if (start < 0) return null
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until text.length) {
            val ch = text[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    inString = false
                }
            } else {
                when (ch) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) {
                            return text.substring(start, i + 1)
                        }
                    }
                }
            }
        }
        return null
    }

    private data class HydratedPlanResult(
        val plan: LoopPlan,
        val aiGeneratedRoleIds: Set<String>,
        val reusedExistingRoleIds: Set<String>,
        val warnings: List<String>,
    )

    private fun hydrateAndSanitize(
        decoded: LoopPlan,
        request: LoopAiDraftRequest,
    ): HydratedPlanResult {
        val warnings = mutableListOf<String>()
        val availableById = request.availableRoles.associateBy { it.spec.id }
        val availableModelSet = request.availableModels.map { it.lowercase() }.toSet()

        val cleanPlanId = LoopStudioDraft.sanitizeIdSegment(
            decoded.id.ifBlank { decoded.name },
            fallback = "ai-draft-loop",
        )
        val cleanGoal = decoded.goal.trim().ifBlank { request.prompt.trim() }
        val cleanName = decoded.name.trim().ifBlank { cleanPlanId }

        // Ensure unique safe node IDs across the whole AST
        val seenNodeIds = HashSet<String>()
        val sanitizedRoot = sanitizeNodeIds(decoded.root, seenNodeIds)

        // Collect all roleIds actually referenced by Step nodes
        val referencedRoleIds = LinkedHashSet<String>()
        fun collectRoleIds(node: LoopNode) {
            when (node) {
                is LoopNode.Step -> if (node.roleId.isNotBlank()) referencedRoleIds += node.roleId.trim()
                is LoopNode.Sequence -> node.steps.forEach(::collectRoleIds)
                is LoopNode.Repeat -> collectRoleIds(node.body)
                is LoopNode.Parallel -> node.branches.forEach { collectRoleIds(it.node) }
                is LoopNode.Branch -> {
                    node.cases.values.forEach(::collectRoleIds)
                    node.otherwise?.let(::collectRoleIds)
                }
            }
        }
        collectRoleIds(sanitizedRoot)

        val rawRoles = LinkedHashMap<String, RoleSpec>()
        for ((k, v) in decoded.roles) {
            val id = LoopStudioDraft.sanitizeIdSegment(v.id.ifBlank { k }, fallback = "role")
            rawRoles[id] = v.copy(id = id)
        }

        val finalRoles = LinkedHashMap<String, RoleSpec>()
        val aiGeneratedRoleIds = LinkedHashSet<String>()
        val reusedExistingRoleIds = LinkedHashSet<String>()

        val allNeededRoleIds = LinkedHashSet<String>().apply {
            addAll(referencedRoleIds)
            if (isEmpty()) addAll(rawRoles.keys)
        }

        for (rid in allNeededRoleIds) {
            val aiRole = rawRoles[rid]
            val existing = availableById[rid]
            val baseSpec: RoleSpec = when {
                // User-defined PROJECT or GLOBAL role card: preserve user's custom configuration & prompt
                existing != null && (existing.source == RoleSource.PROJECT || existing.source == RoleSource.GLOBAL) -> {
                    reusedExistingRoleIds += rid
                    val ex = existing.spec
                    ex.copy(
                        description = ex.description.ifBlank { aiRole?.description.orEmpty() },
                        systemPrompt = ex.systemPrompt ?: aiRole?.systemPrompt,
                        thinkingLevel = ex.thinkingLevel ?: aiRole?.thinkingLevel,
                    )
                }
                // AI generated a brand-new role OR enriched a generic built-in stub with domain instructions
                aiRole != null && (
                    existing == null ||
                        !aiRole.systemPrompt.isNullOrBlank() ||
                        (aiRole.description.isNotBlank() && aiRole.description != existing.spec.description)
                    ) -> {
                    aiGeneratedRoleIds += rid
                    val fallback = existing?.spec
                    aiRole.copy(
                        id = rid,
                        description = aiRole.description.ifBlank { fallback?.description ?: "AI drafted role '$rid'" },
                        systemPrompt = aiRole.systemPrompt?.trim()?.takeIf { it.isNotEmpty() } ?: fallback?.systemPrompt,
                        toolNames = aiRole.toolNames ?: fallback?.toolNames,
                        cliPermission = aiRole.cliPermission ?: fallback?.cliPermission,
                        readOnly = aiRole.readOnly || (fallback?.readOnly == true && aiRole.toolNames == null && aiRole.cliPermission == null),
                    )
                }
                // Sparse reference to an existing built-in / inline role -> hydrate cleanly
                existing != null -> {
                    reusedExistingRoleIds += rid
                    existing.spec
                }
                // Step referenced a roleId missing from decoded.roles -> synthesize cleanly
                else -> {
                    aiGeneratedRoleIds += rid
                    val inferredReadOnly = rid.contains("review", ignoreCase = true) ||
                        rid.contains("audit", ignoreCase = true) ||
                        rid.contains("critic", ignoreCase = true) ||
                        rid.contains("planner", ignoreCase = true)
                    warnings += "Synthesized missing role definition for '$rid'"
                    RoleSpec(
                        id = rid,
                        description = "Auto-synthesized role '$rid'",
                        readOnly = inferredReadOnly,
                        toolNames = if (inferredReadOnly) listOf("read", "grep", "find", "ls") else null,
                        cliPermission = if (inferredReadOnly) CliPermissionPolicy.PLAN else CliPermissionPolicy.ACCEPT_EDITS,
                    )
                }
            }

            finalRoles[rid] = sanitizeRoleSpec(
                spec = baseSpec,
                availableModelSet = availableModelSet,
                warnings = warnings,
            )
        }

        val finalPlan = decoded.copy(
            version = CURRENT_LOOP_PLAN_VERSION,
            id = cleanPlanId,
            name = cleanName,
            description = decoded.description.trim(),
            goal = cleanGoal,
            roles = finalRoles,
            root = sanitizedRoot,
            sourcePath = null,
        )
        return HydratedPlanResult(
            plan = finalPlan,
            aiGeneratedRoleIds = aiGeneratedRoleIds,
            reusedExistingRoleIds = reusedExistingRoleIds,
            warnings = warnings,
        )
    }

    private fun sanitizeRoleSpec(
        spec: RoleSpec,
        availableModelSet: Set<String>,
        warnings: MutableList<String>,
    ): RoleSpec {
        var next = spec
        // Strip write tools & clamp cliPermission on readOnly roles
        if (next.readOnly) {
            val cleanedTools = next.toolNames?.filter { it.lowercase() !in WRITE_TOOL_NAMES }
            val safePerm = when (next.cliPermission) {
                CliPermissionPolicy.ACCEPT_EDITS, CliPermissionPolicy.AUTO, CliPermissionPolicy.YOLO -> CliPermissionPolicy.PLAN
                else -> next.cliPermission ?: CliPermissionPolicy.PLAN
            }
            next = next.copy(
                toolNames = cleanedTools?.takeIf { it.isNotEmpty() } ?: listOf("read", "grep", "find", "ls"),
                cliPermission = safePerm,
            )
        }

        // Clamp AI-drafted YOLO / AUTO permissions uniformly without downgrading ACCEPT_EDITS on untrusted projects
        if (next.cliPermission == CliPermissionPolicy.YOLO || next.cliPermission == CliPermissionPolicy.AUTO) {
            val clamped = if (next.readOnly) CliPermissionPolicy.PLAN else CliPermissionPolicy.ACCEPT_EDITS
            warnings += "Clamped role '${next.id}' cliPermission from ${next.cliPermission} to $clamped"
            next = next.copy(cliPermission = clamped)
        }

        // Validate modelSpec against registered models when known
        val ms = next.modelSpec?.trim()?.takeIf { it.isNotEmpty() }
        if (ms != null && availableModelSet.isNotEmpty()) {
            val lower = ms.lowercase()
            val valid = lower in availableModelSet || availableModelSet.any { it.endsWith("/$lower") }
            if (!valid) {
                warnings += "Cleared unrecognized modelSpec '$ms' on role '${next.id}' (using active default model)"
                next = next.copy(modelSpec = null)
            }
        }
        return next
    }

    private fun sanitizeNodeIds(node: LoopNode, seen: MutableSet<String>): LoopNode {
        fun uniqueId(raw: String, fallback: String): String {
            val base = LoopStudioDraft.sanitizeIdSegment(raw, fallback)
            if (seen.add(base)) return base
            var i = 2
            while (!seen.add("$base-$i")) i++
            return "$base-$i"
        }
        return when (node) {
            is LoopNode.Step -> node.copy(
                id = uniqueId(node.id, "step"),
                roleId = LoopStudioDraft.sanitizeIdSegment(node.roleId, "coder"),
            )
            is LoopNode.Sequence -> node.copy(
                id = uniqueId(node.id, "seq"),
                steps = node.steps.map { sanitizeNodeIds(it, seen) },
            )
            is LoopNode.Repeat -> node.copy(
                id = uniqueId(node.id, "repeat"),
                body = sanitizeNodeIds(node.body, seen),
            )
            is LoopNode.Parallel -> {
                val trackSeen = HashSet<String>()
                val branches = node.branches.mapIndexed { idx, b ->
                    val baseTrack = LoopStudioDraft.sanitizeIdSegment(b.trackId, "track-${idx + 1}")
                    var tid = baseTrack
                    var n = 2
                    while (!trackSeen.add(tid)) {
                        tid = "$baseTrack-$n"
                        n++
                    }
                    b.copy(trackId = tid, node = sanitizeNodeIds(b.node, seen))
                }
                node.copy(id = uniqueId(node.id, "parallel"), branches = branches)
            }
            is LoopNode.Branch -> {
                val nextCases = LinkedHashMap<String, LoopNode>()
                for ((k, v) in node.cases) {
                    val ck = k.trim().ifEmpty { "REVISE" }
                    nextCases[ck] = sanitizeNodeIds(v, seen)
                }
                node.copy(
                    id = uniqueId(node.id, "branch"),
                    cases = nextCases,
                    otherwise = node.otherwise?.let { sanitizeNodeIds(it, seen) },
                )
            }
        }
    }

    public fun formatPlanJson(plan: LoopPlan): String =
        PRETTY_JSON.encodeToString(LoopPlan.serializer(), plan)
}
