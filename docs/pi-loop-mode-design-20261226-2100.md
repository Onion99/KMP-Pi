# KMP-Pi 循环模式（Loop Mode）架构设计方案

- **文档版本**：v1.0
- **创建日期**：2026-12-26 21:00 (UTC+8)
- **目标模块**：`:pi-coding-agent`（`dev.pi.coding.loop` 及配套底座与 TUI 集成，保持纯 KMP `commonMain`）
- **核心定位**：TUI 优先、默认 Ralph Loop（每步结束后自动开启干净新会话）、同时兼容同仓库并发隔离与跨目录/纯分析并发的多形态循环编排架构

---

## 1. 背景与设计目标

KMP-Pi 当前具备单次对话内的工具循环（`:pi-agent-core` 的 `runAgentLoop`）与单会话生命周期管理（`:pi-coding-agent` 的 `AgentSession` + Pi v3 JSONL `SessionManager`）。在长周期任务中，仅依赖单一会话存在三个结构性瓶颈：

1. **上下文腐化（Context Rot）**：单会话持续累积历史消息后，注意力退化、成本上升，即使触发 `compact()` 也会引入有损压缩。
2. **CLI 后端远程线程膨胀**：当模型运行在 `codex-cli`、`claude-cli` 或 `agy-cli` 上时，单会话持续复用同一远程线程会导致远端上下文越来越重，无法自动切到干净线程。
3. **缺少跨会话与多角色编排**：无法自动执行“旧会话结束 -> 自动开新会话继续”、“角色 A -> B -> C -> A -> B 轮转”以及“角色 A 会话自循环 + 角色 B 会话自循环并发运行”。

本方案达成以下目标：

- **统一拓扑模型**：用同一套领域模型表达单角色自循环、多角色轮转（含条件分支）与多泳道并发循环，不按模式堆叠 `if/else`。
- **Ralph Loop 默认语义**：每轮 `prompt()` 结束后默认开启全新 `SessionManager` 会话，通过磁盘状态（工作区代码 + 外部黑板 + 结构化交接包）传递上下文，保留 `ReusePerRole` 与 `SharedPerLane` 作为可选策略。
- **TUI 一等公民体验**：在现有 `InteractiveMode`（Adaptive Split Workspace / Regular / Monolith）中原生支持启动、实时观察、多泳道切换、中途引导（Steer）、软暂停、硬中止与人工确认点。
- **双场景并发工作区兼容**：兼容同仓库多泳道并发（自动 `git worktree` 隔离或一写多读）以及不同目录/纯分析任务并发，并在启动前静态拦截不安全的并发写冲突。
- **跨平台与协议兼容**：编排核心留在 `commonMain`（JVM / Android / iOS / Native / JS 均可编译运行）；不破坏 Pi v3 JSONL 会话格式与 `:pi-agent-core` 纯净性。

---

## 2. 方案选型与架构分层

### 2.1 为什么不将循环寄生在单个 `AgentSession` 内

在现有代码上直接用 `PiExtension` 监听 `AgentSessionEvent.AgentSettled` 并触发 `newSession()` 存在三处硬伤：

1. **并发能力缺失**：`AgentSession`（`pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/runtime/AgentSession.kt`）围绕单个 `Agent`、`sessionLock` 和 `promptRunning` 串行执行，无法在单个实例内并发运行“角色 A 自循环 + 角色 B 自循环”。
2. **事件时序冲突**：`AgentSession.runPrompt()` 在 `finally { promptRunning = false }` **之前** emit `AgentSessionEvent.AgentSettled`（`AgentSession.kt` 第 880-891 行）。监听器在回调中调用 `newSession()`（内部调用 `requireIdle()`）或 `prompt()` 会触发忙态异常。
3. **跨角色可变状态污染**：在单个 `AgentSession` 上反复改写 `model`、`systemPrompt`、`tools` 与 `cliPermission` 容易残留脏状态，且单会话 JSONL 难以记录多泳道断点恢复信息。

### 2.2 选定架构：位于 `AgentSession` 之上的编排层

循环编排层位于 `AgentSession` 之上、交互入口之下，向下驱动多个独立的 `AgentSession`，向上输出统一的 `LoopEvent` 流与 `StateFlow<LoopRunSnapshot>`。

```text
┌───────────────────────────────────────────────────────────────────────────┐
│ 交互与入口层                                                              │
│  InteractiveMode (TUI, 一等入口) │ PrintMode / JSON │ RpcMode │ Kotlin SDK│
│  · /loop 命令与配置向导          │ · NDJSON 事件流  │ · RPC   │ · DSL API │
│  · 单泳道流式会话分隔 / 多泳道切屏│                  │   控制  │           │
└────────────────────────────────────┬──────────────────────────────────────┘
                                     ▼
┌───────────────────────────────────────────────────────────────────────────┐
│ 循环编排层: dev.pi.coding.loop (:pi-coding-agent commonMain)              │
│  ├─ LoopOrchestrator : 管理多条并发 Lane、全局预算、暂停/恢复/取消        │
│  ├─ LaneRunner       : 单泳道状态机（选节点 -> 建会话 -> 执行 -> 交接 -> 跳转）│
│  ├─ HandoffEngine    : 跨新会话上下文提取、预算裁剪与工作区事实注入       │
│  ├─ WorkspaceManager : 工作区冲突校验、只读收口、git worktree 隔离与清理  │
│  ├─ LoopJournal      : append-only journal.jsonl 持久化与幂等恢复         │
│  ├─ LoopBlackboard   : 跨步骤/跨泳道 KV 状态、产物索引与事件通知          │
│  └─ RoleLoader       : 发现 ~/.pi/agent/agents/*.md 与 .pi/agents/*.md    │
└──────────────────┬───────────────────────────────────┬────────────────────┘
                   ▼                                   ▼
┌─────────────────────────────────────┐ ┌───────────────────────────────────┐
│ PiSharedRuntime (共享服务容器)      │ │ AgentSession (按 Lane/Step 独立)  │
│ · SettingsManager / ModelRegistry   │ │ · 独立 Agent + SessionManager     │
│ · AuthManager / ApiRegistry         │ │ · parentSession 串联新旧 JSONL    │
│ · CliBackendRegistry (CliProcessPool)│ │ · CLI 后端新会话自动 ColdStart   │
│ · McpManager (共享连接，步级不误关) │ └─────────────────┬─────────────────┘
└─────────────────────────────────────┘                   ▼
                                        ┌───────────────────────────────────┐
                                        │ :pi-agent-core (零改动)           │
                                        │ runAgentLoop / steer / followUp   │
                                        └───────────────────────────────────┘
```

### 2.3 两个正交原语统一所有循环形态

编排模型只包含两个正交概念：**泳道内状态机（`LaneSpec`）** 与 **多泳道并发编排（`LoopSpec.lanes`）**。

| 目标场景 | 对应的数据结构表达 | 默认会话策略 |
| :--- | :--- | :--- |
| 会话结束自动开启新会话（单角色自循环） | 1 条 `Lane`：节点 `[A]`，转移 `Always("A")` | `FreshEveryStep`（Ralph Loop） |
| 角色 `A -> B -> C -> ... -> A -> B` 轮转 | 1 条 `Lane`：节点 `[A, B, C]`，转移 `A->B->C->A` | `FreshEveryStep`（可按节点选 `ReusePerRole`） |
| 带验收/驳回的条件循环 | 1 条 `Lane`：`Reviewer` 使用 `ByVerdict(APPROVE -> null, REVISE -> coder, REPLAN -> planner)` | `FreshEveryStep` |
| 角色 A 会话自循环 + 角色 B 会话自循环 | 2 条并发 `Lane`：`Lane("a": A->A)` 与 `Lane("b": B->B)` | 每条 Lane 独立 `FreshEveryStep` |
| 复合拓扑（`A->B` 开发环 + `C` 巡检自循环） | `Lane("dev": A->B->A)` 与 `Lane("watch": C->C)`，通过 `LoopBlackboard` 联动 | 按节点独立配置 |

---

## 3. 核心领域模型（`dev.pi.coding.loop`）

所有配置与状态快照均使用 `@Serializable` 不可变数据类定义，放在 `:pi-coding-agent` 的 `commonMain` 下。

### 3.1 角色定义与发现（`RoleSpec`）

沿用 TS Pi `examples/extensions/subagent/agents.ts` 的文件格式，在 `~/.pi/agent/agents/*.md`（用户级）与受信任项目的 `<cwd>/.pi/agents/*.md`（项目级，受 `ProjectTrustStore` 管控）发现角色定义；同时支持在循环配置 JSON 或 Kotlin SDK 中内联定义或覆写。

```markdown
---
name: reviewer
description: 只读代码审查员，输出结构化评审意见与 verdict
model: anthropic/claude-5.6-sonnet
thinking: high
tools: read, grep, find, ls, bash
---

你是严格的代码审查员。审查当前工作区的改动并运行验证命令。
完成后调用 `loop_handoff`，在 `verdict` 中填写 `APPROVE`、`REVISE` 或 `REPLAN`。
```

```kotlin
@Serializable
public data class RoleSpec(
    val id: String,
    val description: String = "",
    val systemPrompt: String? = null,
    val appendSystemPrompt: List<String> = emptyList(),
    val modelSpec: String? = null,
    val thinkingLevel: ThinkingLevel? = null,
    val tools: List<String>? = null,
    val cliBackend: String? = null,
    val cliPermission: CliPermissionPolicy? = null,
    val includeContextFiles: Boolean = true,
    val includeSkills: Boolean = true,
    val source: RoleSource = RoleSource.INLINE,
)

@Serializable
public enum class RoleSource { BUILTIN, USER, PROJECT, INLINE }
```

约定内置默认角色 `"default"`：不覆盖任何模型/工具，直接继承当前 TUI 会话的活跃模型、思考等级、工具与上下文设置，确保最简 `/loop self` 零配置即可启动。

### 3.2 会话生命周期策略（`SessionPolicy`）

默认采用 **Ralph Loop 风格（`FreshEveryStep`）**，并保留按角色或泳道复用的能力：

```kotlin
@Serializable
public sealed interface SessionPolicy {
    /** Ralph Loop 默认策略：每轮 prompt() 结束即结束当前会话，下一步自动开全新会话。 */
    @Serializable
    public data object FreshEveryStep : SessionPolicy

    /** 每个角色维护各自独立的会话文件，直到上下文占比或步数达阈值才滚动新会话。 */
    @Serializable
    public data class ReusePerRole(
        val rolloverContextRatio: Double = 0.75,
        val maxStepsPerSession: Int? = null,
    ) : SessionPolicy

    /** 同一泳道内不同角色共享一条会话，仅满载时滚动新会话。 */
    @Serializable
    public data class SharedPerLane(
        val rolloverContextRatio: Double = 0.75,
        val maxStepsPerSession: Int? = null,
    ) : SessionPolicy
}
```

### 3.3 拓扑、步骤节点与转移规则（`LoopSpec` / `LaneSpec` / `StepNode`）

```kotlin
@Serializable
public data class LoopSpec(
    val id: String,
    val name: String? = null,
    val goal: String,
    val roles: Map<String, RoleSpec> = emptyMap(),
    val lanes: List<LaneSpec>,
    val initialBlackboard: Map<String, String> = emptyMap(),
    val globalBudget: BudgetPolicy = BudgetPolicy(),
    val failurePolicy: GlobalFailurePolicy = GlobalFailurePolicy.CONTINUE_OTHER_LANES,
)

@Serializable
public enum class GlobalFailurePolicy {
    /** 某条 Lane 失败不影响其他独立 Lane 继续运行（适合 A 自循环 + B 自循环）。 */
    CONTINUE_OTHER_LANES,
    /** 任一 Lane 致命失败时中止全部 Lane（适合紧耦合流水线）。 */
    FAIL_FAST_ALL,
}

@Serializable
public data class LaneSpec(
    val id: String,
    val displayName: String = id,
    val entryNodeId: String,
    val nodes: Map<String, StepNode>,
    val workspace: WorkspacePolicy = WorkspacePolicy.SharedReadWrite,
    val trigger: LaneTrigger = LaneTrigger.Immediate,
    val budget: BudgetPolicy = BudgetPolicy(),
    val checkpoint: HumanCheckpointPolicy = HumanCheckpointPolicy.Never,
)

@Serializable
public data class StepNode(
    val id: String,
    val roleId: String,
    val promptTemplate: String,
    val sessionPolicy: SessionPolicy = SessionPolicy.FreshEveryStep,
    val handoff: HandoffPolicy = HandoffPolicy.StructuredOrLastMessage(),
    val gate: VerificationGate? = null,
    val transition: TransitionRule,
)

@Serializable
public sealed interface TransitionRule {
    /** 固定跳转，null 表示执行完当前步即正常结束本 Lane。 */
    @Serializable
    public data class Always(val nextNodeId: String?) : TransitionRule

    /** 按结构化 verdict 路由（大小写不敏感匹配）；值为 null 表示正常完成本 Lane。 */
    @Serializable
    public data class ByVerdict(
        val routes: Map<String, String?>,
        val defaultNextNodeId: String? = null,
    ) : TransitionRule
}

@Serializable
public sealed interface LaneTrigger {
    @Serializable public data object Immediate : LaneTrigger
    /** 每轮结束后等待固定间隔再开下一新会话（适合巡检/监控自循环）。 */
    @Serializable public data class Interval(val delayMs: Long) : LaneTrigger
    /** 订阅 LoopBlackboard 事件，被其他 Lane 触发后再开启下一新会话。 */
    @Serializable public data class OnBlackboardEvent(
        val eventName: String,
        val runImmediatelyOnce: Boolean = false,
    ) : LaneTrigger
}
```

### 3.4 交接策略、硬验收闸门与预算熔断

```kotlin
@Serializable
public sealed interface HandoffPolicy {
    val includeGitStatus: Boolean
    val includeBlackboard: Boolean
    val maxSummaryChars: Int

    /** 优先使用 loop_handoff 工具提交的结构化报告，未调用时回退到最后一条助手消息。 */
    @Serializable
    public data class StructuredOrLastMessage(
        override val includeGitStatus: Boolean = true,
        override val includeBlackboard: Boolean = true,
        override val maxSummaryChars: Int = 12_000,
    ) : HandoffPolicy

    /** 旧会话结束前用指定模型（默认当前模型或轻量模型）定向提炼下一会话 Prompt。 */
    @Serializable
    public data class LlmSynthesized(
        val synthesizerModelSpec: String? = null,
        override val includeGitStatus: Boolean = true,
        override val includeBlackboard: Boolean = true,
        override val maxSummaryChars: Int = 12_000,
    ) : HandoffPolicy

    /** 仅传递磁盘状态（goal + git status + blackboard），不携带上一会话对话正文。 */
    @Serializable
    public data class WorkspaceOnly(
        override val includeGitStatus: Boolean = true,
        override val includeBlackboard: Boolean = true,
        override val maxSummaryChars: Int = 4_000,
    ) : HandoffPolicy
}

@Serializable
public data class VerificationGate(
    val name: String,
    val command: String,
    val timeoutMs: Long = 120_000L,
    /** 闸门失败时：强制将失败日志注入交接包并阻止 DONE，路由到 failNextNodeId（null 则回到当前节点重试）。 */
    val failNextNodeId: String? = null,
    val runOnlyOnDoneClaim: Boolean = false,
)

@Serializable
public data class BudgetPolicy(
    val maxIterations: Int? = 20,
    val maxWallTimeMs: Long? = null,
    val maxTotalTokens: Long? = null,
    val maxTotalCostUsd: Double? = null,
    val maxConsecutiveErrors: Int = 3,
    val maxNoProgressSteps: Int? = 3,
    val stepDelayMs: Long = 500L,
)

@Serializable
public sealed interface HumanCheckpointPolicy {
    @Serializable public data object Never : HumanCheckpointPolicy
    @Serializable public data object BeforeEverySession : HumanCheckpointPolicy
    @Serializable public data class BeforeRoles(val roleIds: Set<String>) : HumanCheckpointPolicy
    @Serializable public data object OnErrorOrNoProgress : HumanCheckpointPolicy
}
```

---

## 4. Ralph Loop 执行引擎与交接机制

### 4.1 单泳道 Ralph Loop 生命周期

在 `SessionPolicy.FreshEveryStep` 下，每一轮迭代严格对应一个完整的独立会话，步骤如下：

```text
Step #k 开始 (LaneRunner)
  │
  ├─ 1. 预算与状态检查
  │     · 检查暂停信号（软暂停在此处优雅挂起，等待 resume）
  │     · 检查 maxIterations / maxWallTimeMs / maxTotalTokens / maxTotalCostUsd
  │     · 检查 Trigger（Immediate / Interval / OnBlackboardEvent）
  │     · 检查 HumanCheckpointPolicy（若命中，经 ExtensionUiContext.confirm 询问）
  │
  ├─ 2. 组装干净会话（Fresh Session）
  │     · 通过 PiSharedRuntime + SessionFactory 构造本步独立 AgentSession
  │     · SessionManager.create(..., parentSession = previousSessionFile)
  │     · 写入 CustomEntry("pi.loop.meta", {runId, laneId, nodeId, roleId, iteration})
  │     · 注入内置控制工具 `loop_handoff`（及只读工具 `loop_read_blackboard`）
  │     · 若 RoleSpec 指定了 model/thinking/tools/cliBackend，按本步配置绑定（persist = false）
  │
  ├─ 3. 渲染首条 Prompt（Handoff -> Next Session）
  │     · 固定锚定顶层 <loop_goal>（防止目标漂移）
  │     · 注入 <previous_handoff>（上一轮摘要、下一步聚焦、未解决项）
  │     · 注入 <workspace_state>（可选：git status --short / git diff --stat，有界截断）
  │     · 注入 <loop_blackboard>（当前共享 KV 与产物路径索引）
  │     · 渲染 node.promptTemplate 与用户中途追加的 `/loop note` 指令
  │
  ├─ 4. 驱动执行
  │     · 订阅 session.subscribe(...)，将 AgentSessionEvent 包装为 LoopEvent.SessionEvent 上报
  │     · suspend 调用 session.prompt(renderedPrompt)
  │     · 模型可正常执行任意次 tool calls、被 TUI 用户实时 steer、直到本次 prompt 返回
  │
  ├─ 5. 产出判定与硬验收闸门
  │     · 优先读取本步捕获的 `loop_handoff` 工具参数；否则按 HandoffPolicy 提取结果
  │     · 若命中 VerificationGate：在对应工作区执行验证命令，失败则拒绝 done 并附失败输出
  │     · 防空转判定：计算 (git diff hash + summary normalized hash + error signature)，
  │       连续 maxNoProgressSteps 轮无进展则触发告警并暂停或停止
  │
  ├─ 6. 落盘与资源回收
  │     · 更新 LoopBlackboard（合并本步写入的键值与事件）
  │     · 原子追加 StepFinished 到 journal.jsonl（含 nextNodeId、handoffPath、stats）
  │     · 调用 session.dispose()（仅释放本步 SessionManager 与监听器，不关闭共享池）
  │
  └─ 7. 路由转移
        · 若 outcome == Done -> Lane 正常结束
        · 否则根据 TransitionRule 计算 nextNodeId -> 回到步骤 1 开启 Step #(k+1) 全新会话
```

### 4.2 内置循环控制工具 `loop_handoff`

为了避免依赖不可靠的正则解析模型输出，编排层自动向每步会话注入内置工具 `loop_handoff`（通过 `:pi-schema` 定义 JSON Schema）：

| 参数 | 类型 | 必填 | 作用 |
| :--- | :--- | :--- | :--- |
| `summary` | `string` | 是 | 本会话已完成的工作、关键发现与已修改文件 |
| `next_focus` | `string` | 是 | 下一个新会话（或下一角色）应立即着手的具体事项 |
| `verdict` | `string` | 否 | 路由标签（如 `APPROVE`、`REVISE`、`REPLAN`、`BLOCKED`），供 `ByVerdict` 转移使用 |
| `done` | `boolean` | 否 | 声明本泳道任务目标已彻底达成（默认 `false`） |
| `blackboard_updates` | `object<string, string>` | 否 | 写入跨步骤/跨泳道共享黑板的键值对 |
| `emit_events` | `array<string>` | 否 | 向其他监听 `OnBlackboardEvent` 的泳道发送触发事件 |
| `artifacts` | `array<string>` | 否 | 本步产出的关键文件路径列表 |

工具返回 `AgentToolResult(terminate = true)`：模型调用 `loop_handoff` 后，`:pi-agent-core` 会在当前 tool turn 立即收束，避免额外消耗一次无意义的收尾 LLM 请求。如果模型未调用该工具而是自然完成输出，引擎自动回退到 `lastAssistantText` 作为交接摘要，确保对所有模型（包括外部 CLI 后端 `codex-cli`/`claude-cli`/`agy-cli`）完全兼容。

> **针对外部 CLI 后端的适配说明**：外部 CLI 后端（`CliTurnRunner`）由远端 CLI 自己执行内置工具，不会直接回调本地 Kotlin `AgentTool`。因此，当某步骤绑定的是 `cliBackend` 时，Prompt 模板末尾附带约定的结构化尾块协议（例如 `<pi_loop_handoff>{...json...}</pi_loop_handoff>`），由 `HandoffEngine` 优先解析该 JSON 块，未提供时再安全回退到最终文本输出。

### 4.3 `ReusePerRole` 与 `SharedPerLane` 兼容机制

当用户为特定节点显式配置 `ReusePerRole` 或 `SharedPerLane` 时：

- `LaneRunner` 维护 `activeSessionByKey: MutableMap<String, String>`（`ReusePerRole` 以 `roleId` 为 key，`SharedPerLane` 以 `laneId` 为 key），记录对应的 JSONL 文件路径。
- 下次进入同一 key 时先评估上次会话的上下文占比（`estimateContextTokens(messages) / model.contextWindow`）和已执行步数：
  - 未超阈值：通过 `SessionManager.open(sessionPath, ...)` 恢复该会话继续 `prompt()`，不触发全量重建。
  - 达到 `rolloverContextRatio` 或 `maxStepsPerSession`：自动触发一次交接摘要并 `SessionManager.create(..., parentSession = prevSessionFile)` 滚动到新会话，同时更新映射表。

---

## 5. 双场景并发工作区兼容设计

为同时支持**同仓库并发**与**不同目录/纯分析任务并发**，`WorkspacePolicy` 作为每条 `LaneSpec` 的显式字段，并在启动前由 `WorkspaceManager` 执行静态冲突校验。

### 5.1 `WorkspacePolicy` 类型定义

```kotlin
@Serializable
public sealed interface WorkspacePolicy {
    /** 共享主工作区且允许写入。同一路径下最多允许 1 条写入型 Lane。 */
    @Serializable
    public data object SharedReadWrite : WorkspacePolicy

    /** 共享主工作区但强制只读：剥离 write/edit 工具，适合审查、巡检、纯分析自循环。 */
    @Serializable
    public data object SharedReadOnly : WorkspacePolicy

    /** 为本 Lane 自动创建独立 git worktree，彻底隔离多条写入型同仓库自循环。 */
    @Serializable
    public data class IsolatedWorktree(
        val baseRef: String = "HEAD",
        val branchPrefix: String = "pi-loop",
        val cleanup: WorktreeCleanupPolicy = WorktreeCleanupPolicy.KEEP_ON_CHANGES,
        val integration: WorktreeIntegrationPolicy = WorktreeIntegrationPolicy.MANUAL_REVIEW,
    ) : WorkspacePolicy

    /** 指向独立目录（不同项目、monorepo 不同子目录、独立沙箱目录）。 */
    @Serializable
    public data class CustomCwd(
        val path: String,
        val readOnly: Boolean = false,
    ) : WorkspacePolicy
}

@Serializable
public enum class WorktreeCleanupPolicy {
    /** 若有未合并提交或脏改动则保留 worktree 供用户检查；无改动则自动清理。 */
    KEEP_ON_CHANGES,
    /** 运行结束始终保留 worktree 与分支。 */
    ALWAYS_KEEP,
    /** 仅在无未合并提交时自动清理，永不静默丢弃改动。 */
    CLEAN_IF_MERGED,
}

@Serializable
public enum class WorktreeIntegrationPolicy {
    /** 默认安全策略：保留分支 `pi-loop/<runId>/<laneId>`，在 TUI 中展示 diff 摘要供用户决定合并。 */
    MANUAL_REVIEW,
    /** 仅当可无冲突 fast-forward 时自动合回目标分支，否则保留分支并提示冲突。 */
    AUTO_FF_ONLY,
}
```

### 5.2 启动前静态冲突校验矩阵

在 `LoopOrchestrator.start()` 启动任何协程之前，`WorkspaceManager.validate(spec, rootCwd)` 将所有 Lane 归一化到实际物理路径并校验，**拒绝静默踩文件**：

| 并发 Lane 组合 | 物理路径关系 | 校验结果与处理 |
| :--- | :--- | :--- |
| 多条 `SharedReadOnly` | 同一 `cwd` | **通过**（纯分析/巡检并发，强制去除写工具） |
| 1 条 `SharedReadWrite` + N 条 `SharedReadOnly` | 同一 `cwd` | **通过**（如 A 写代码自循环 + B 只读审查自循环） |
| 2+ 条 `SharedReadWrite`（或写入型 `CustomCwd` 指向同一目录） | 同一目录 | **启动前拒绝**，在 TUI 提示一键切换为 `IsolatedWorktree` 或指定不同目录 |
| 2+ 条 `IsolatedWorktree` | 同一 git 仓库 -> 各自独立 worktree 目录 | **通过**；预检 `git rev-parse --is-inside-work-tree`，非 git 仓库或无进程执行能力平台直接报错 |
| 多条 `CustomCwd` 指向互不重叠目录 | 不同目录（含嵌套路径检测） | **通过**；若 A 的目录是 B 的祖先目录且两者皆可写，发出冲突警告并需显式确认 |

### 5.3 只读模式与 CLI 后端权限收口

当某 Lane 的 `WorkspacePolicy` 为只读（`SharedReadOnly` 或 `CustomCwd(readOnly = true)`）时：

- **内置工具**：从该 Lane 的工具列表中强制移除 `write` 与 `edit`；若配置允许 `bash`/`powershell`，在系统提示词追加只读约束，或在 `beforeToolCall` 钩子中可按配置拦截写操作。
- **CLI 后端**：若该只读 Lane 绑定了外部 CLI 后端（`codex-cli` / `claude-cli` / `agy-cli`），将其有效权限策略收口为 `CliPermissionPolicy.PLAN`（或提示用户显式放行），防止绕过本地工具白名单修改文件。

### 5.4 `IsolatedWorktree` 生命周期

1. **创建**：`git worktree add -b pi-loop/<runId>/<laneId> <worktreeRoot>/<runId>/<laneId> <baseRef>`（`<worktreeRoot>` 默认 `<cwd>/.pi/worktrees`，并确保不污染主工作区 `git status`）。
2. **运行**：该 Lane 的每步 `AgentSession` 的 `cwd` 指向对应 worktree 路径，同时 `SessionManager` 仍归档在主仓库对应的 session 目录中并通过 `pi.loop.meta` 记录 `worktreePath` 与 `branchName`。
3. **收尾**：运行结束后检查 `git status --porcelain` 与 `git rev-list --count <baseRef>..HEAD`：
   - 无改动且无新提交：`git worktree remove` + 删除空分支；
   - 有改动或新提交：按 `WorktreeCleanupPolicy` 保留，并在 TUI 总结卡片中列出分支名、变更文件数与一键查看 `git diff` / `git merge` 的指令，**永不静默丢弃用户或 Agent 的代码改动**。

---

## 6. TUI 一等公民交互设计（`InteractiveMode`）

完全融入 `InteractiveMode.kt` 现有的三套响应式形态（宽屏分栏 `>= 110 cols`、窄屏/Regular 滚动模式、Monolith 抽屉模式），复用 `HeaderComponent`、`FooterComponent`、`InspectorPanelComponent`、`CommandPaletteComponent`、`FilterableSelectModal`、`ConfirmModal` 和 `TextInputModal`。

### 6.1 启动与配置入口

提供三层渐进式入口，零配置到复杂拓扑全覆盖：

1. **快捷斜杠命令（最常用）**：
   - `/loop`（无参数）：打开交互式 **Loop 启动弹窗**（基于 `FilterableSelectModal`），提供预设：
     - `Self Loop (Ralph)` — 当前角色每轮自动开新会话
     - `Role Ring (A -> B -> C)` — 多选角色顺序轮转
     - `Parallel Self Loops (A || B)` — 多选角色并发自循环（自动引导选择 Worktree / 只读 / 自定义目录）
     - `Load Preset (.pi/loops/*.json)` — 加载项目/全局循环配置文件
     - `Resume Previous Run` — 从 `LoopJournal` 列表恢复未完成的循环
   - `/loop self [goal]` — 直接以当前模型/角色启动单泳道 Ralph Loop
   - `/loop ring <roleA,roleB,...> [goal]` — 直接启动多角色轮转
   - `/loop parallel <roleA,roleB,...> [goal]` — 启动多角色并发自循环
   - `/loop run <file.json>` — 运行指定循环配置文件
   - `/loop resume [runId]` — 恢复历史循环
2. **Command Palette（`Ctrl+K`）**：新增 `Loop` 分组条目（Start Self Loop、Start Role Ring、Start Parallel Loops、Pause/Resume Loop、Switch Lane、Stop Loop、Inspect Worktrees）。
3. **CLI 直进 TUI**：`pi --loop self "修复全部测试"`、`pi --loop ring planner,coder,reviewer "..."`、`pi --loop .pi/loops/dual.json`（在 TTY 下默认进入 `TUI` 模式，配合 `--mode json` 或 `-p` 时走 Headless 输出）。

### 6.2 宽屏分栏布局（`>= 110 cols`）

```text
┌────────────────────────────────────────────────────────┬─────────────────────────────┐
│ pi · LOOP RUNNING [dual-loop] · $0.38 · 04:12          │ LOOP RUNNER        [2/2]    │
├────────────────────────────────────────────────────────┤                             │
│ ── Session #1 · Lane: coder · Role: coder (fresh) ───  │ ▸ [1] coder (running #3)  │
│ [User] Goal + Handoff #0 ...                           │   role: coder · gpt-6.3     │
│ [Assistant] 完成了模块拆分并更新了测试...                │   ws: worktree/coder        │
│   ✓ edit SessionManager.kt   ✓ bash pitest             │   ctx: 18% · $0.24          │
│   ✓ loop_handoff (next: 补齐边界测试)                   │                             │
│                                                        │   [2] audit (running #2)  │
│ ── Session #2 · Lane: coder · Role: coder (fresh) ───  │   role: reviewer · claude   │
│ [User] Goal + Handoff #1 (parent: ..._019b.jsonl)      │   ws: shared (ro)           │
│ [Assistant] 正在补齐并发竞态回归测试...                  │   ctx: 12% · $0.14          │
│   ⠋ bash pitest -k LoopEngineTest                      │                             │
│                                                        │ ─── BLACKBOARD ───────────  │
│                                                        │ tests_green: true           │
│                                                        │ open_issues: 2              │
│                                                        │                             │
│                                                        │ ─── CONTROLS ─────────────  │
│                                                        │ Alt+1..9 切泳道 · Ctrl+P 暂停│
├────────────────────────────────────────────────────────┴─────────────────────────────┤
│ > [Steer lane:coder] 输入消息引导当前会话，或 /loop pause | note | stop              │
│ LOOP #3/20 · coder (fresh) · Ctrl+P pause-after-step · Esc abort · Alt+1/2 lanes     │
└──────────────────────────────────────────────────────────────────────────────────────┘
```

### 6.3 窄屏、Regular 与 Monolith 模式适配

- **窄屏 / Regular 滚动模式**：不显示右侧 Inspector，在 Header 下方渲染 1 行紧凑 **Loop Status Strip**：
  `[LOOP] [1*]coder:#3(run)  [2]audit:#2(run)  | $0.38 | Alt+1/2 切泳道 · /loop pause`
- **Monolith 模式**：保持零跳转画布，`Ctrl+B` 抽屉内展示 `LoopLanesSection` 与 `Blackboard` 摘要，Composer 外置 Footer 展示当前聚焦 Lane 状态与快捷键提示。

### 6.4 渲染性能与多泳道视图切换机制

为保证多泳道并发流式输出时不卡顿终端、不丢失后台泳道日志：

1. **按泳道隔离转录缓冲（`LaneTranscriptBuffer`）**：
   - 编排层为每条 Lane 维护有界环形历史（最近 N 个步骤的紧凑摘要 + 当前活跃步骤的完整渲染组件列表），切换聚焦泳道（`Alt+1..9` 或 `/loop focus <laneId>`）时直接替换 `chatContainer` 内容并重绘，**不重新解析 JSONL**。
   - 非聚焦泳道收到 `AgentEvent.MessageUpdate`（高频 delta）时仅更新轻量状态（spinner、token 计数、最近工具名），节流刷新 Inspector（与现有 `tui.requestRender()` 合并），避免 O(lanes × deltas) 全屏重绘。
2. **会话切换视觉分隔组件（`LoopStepDividerComponent`）**：
   - 在 `InteractiveComponents.kt` 新增专用分隔组件，每当聚焦泳道开启新会话时追加到 `chatContainer`：显示 `Step #k · Role · Model · SessionPolicy(fresh/reused) · parentSession短ID`，旧步骤组件默认折叠为摘要块（`Ctrl+O` 可展开查看工具输出），防止运行 50 轮后 `chatContainer` 内存无限增长。
   - 当已完成步骤数超过视图窗口上限（例如默认 10 步）时，最早的步骤自动归档出内存组件树（原始记录完整保留在各自的 JSONL 会话文件与 `journal.jsonl` 中，随时可用 `/resume` 打开查看）。

### 6.5 运行期交互语义（Steer / Note / Pause / Abort）

| 用户操作 | 行为 |
| :--- | :--- |
| 在输入框发送普通文本 | 对**当前聚焦 Lane 的活跃会话**执行 `steer()`，即时纠偏当前轮次 |
| `/loop note <text>`（或 `/loop note <laneId> <text>`） | 写入该 Lane 的待投递交接备注，在**下一个新会话**启动时注入 Prompt |
| `Ctrl+P` 或 `/loop pause [laneId]` | **软暂停**：让当前正在跑的会话干净完成并生成交接包，在开启下一个新会话前挂起 |
| `/loop resume [laneId]` | 恢复已暂停的泳道或全局循环 |
| `Esc`（循环运行中） | 弹出轻量操作菜单（`ConfirmModal` / `FilterableSelectModal`）：1) 跑完本步后暂停；2) 立即中止当前聚焦泳道；3) 立即中止全部泳道 |
| `Ctrl+C` 两次 | 沿用现有 `pendingCtrlCConfirm` 双击保护，触发全部泳道优雅取消、`journal.jsonl` 刷盘并释放 Worktree 锁 |
| 命中 `HumanCheckpointPolicy` | 复用现有 `ExtensionUiContext.confirm / input` 弹模态框，用户可确认放行、修改下一步交接指令或中止 |

---

## 7. 底座改造与代码边界（精确落点）

为支撑多 `AgentSession` 并发与高频会话轮转，现有代码需要 4 处精准、低侵入的底座调整：

### 7.1 抽出 `PiSharedRuntime` 并明确资源所有权

**现状问题**：
- `PiSdk.kt` 的 `createAgentSession()` 在未传入外部实例时会各自构造 `ApiRegistry`、`AuthManager`、`CliBackendRegistry`（内含 `CliProcessPool`）和 `McpManager`。
- `AgentSession.kt` 第 1874-1883 行的 `close()` 无条件执行 `mcpManager?.closeAll()`。如果多条并发 Lane 共享同一个 `McpManager`，一条 Lane 结束一步调用 `close()` 会断开全部 Lane 的 MCP 连接。

**改造方案**：
1. 在 `dev.pi.coding.sdk` 新增 `PiSharedRuntime`（实现挂起 `close()`），集中持有跨会话共享的长生命周期资源：`SettingsManager`、`ModelRegistry`、`AuthManager`、`ApiRegistry`、`CliBackendRegistry`、`McpManager`、`FileSystem`、`ProcessExecutor`。
2. `AgentSession` 增加显式所有权标志（`ownsMcpManager: Boolean = true`、`ownsCliBackendRegistry: Boolean = false`）：
   - 独立调用 `createAgentSession()` 保持默认 `ownsMcpManager = true`，100% 向后兼容；
   - 由 `PiSharedRuntime.createSession(...)` 派生的步级会话设置 `ownsMcpManager = false`，单步结束调用 `session.close()` 时只取消该步 `agent`、刷盘并关闭该步 `SessionManager` 的 `AppendWriter`，绝不关闭共享的 MCP、HTTP 连接池与 `CliProcessPool`。
3. 角色模型切换一律通过 `CreateAgentSessionOptions(modelSpec = ..., thinkingLevel = ...)` 在会话构造期注入，或在必要时调用 `setModel(model, persist = false)`（`AgentSession.kt` 第 1042 行），严禁并发写 `~/.pi/agent/settings.json`。

### 7.2 角色发现接入 `ResourceLoader`

在 `ResourceLoader.kt` 新增 `loadRoles(cwd, agentDir, includeProjectRoles, fs): List<RoleSpec>`（放在 `LoadedResources` 中或由 `RoleLoader` 复用现有的 `parseFrontmatter` 与 `ProjectTrustStore` 校验）：
- 全局角色目录：`~/.pi/agent/agents/*.md`
- 项目角色目录：`<cwd>/.pi/agents/*.md`（仅当 `projectTrusted == true` 时加载，与 `.pi/mcp.json` 和 `.pi/settings.json` 安全模型保持一致）
- 同名角色优先级：`Inline > Project > User > Builtin`。

### 7.3 与现有 Session JSONL 和 CLI 后端的零破坏衔接

- **会话谱系**：沿用 `SessionHeader.parentSession`（`SessionTypes.kt` 第 33 行），每次 Ralph Loop 新开会话将 `parentSession` 设为上一步会话文件路径；并在新会话开头追加 `CustomEntry(customType = "pi.loop.meta", data = ...)` 记录 `{ runId, laneId, nodeId, roleId, iteration, worktreePath, branchName }`。Pi v3 JSONL 解析器无需改 schema。
- **CLI 后端冷启**：新 `SessionManager` 无旧 `pi.cli.binding` 条目，`SessionManagerCliBindingStore.planSyncFast()` 自动返回 `CliSyncPlan.ColdStart`，为 `codex-cli`、`claude-cli`、`agy-cli` 打开干净远端线程，同时复用共享 `CliProcessPool` 中的热进程避免冷启动开销。

### 7.4 `InteractiveMode` 的宿主接入方式

- `InteractiveMode` 保持单会话交互作为默认形态，不破坏任何现有命令和单会话测试。
- 在 `InteractiveMode` 内部持有可选的 `activeLoopController: TuiLoopController?`（由外部传入共享 `PiSharedRuntime` 或从当前 `session` 的服务字段组装 `PiSharedRuntime.borrowFrom(session)`）。
- 当没有活跃 Loop 时，行为与现在完全一致；启动 Loop 后，TUI 自动切换到 Loop 视图，Loop 结束退出后可一键留在最后一步的会话继续人工对话，或切回原主会话。

---

## 8. 持久化格式与断点恢复（`LoopJournal`）

每次循环运行分配唯一 `runId`（格式 `<yyyyMMdd-HHmmss>-<shortHex>`，如 `20261226-210512-a3f9c1`），数据存储在 `<sessionDir>/loops/<runId>/`：

```text
<sessionDir>/loops/<runId>/
├── spec.json               # 冻结的 LoopSpec 快照（含已解析的 RoleSpec）
├── journal.jsonl           # append-only 状态机事件日志（恢复的唯一权威来源）
├── blackboard.json         # 最新共享黑板快照（方便外部工具与模型直接查阅）
└── handoffs/
    ├── <laneId>-step-0001.json
    ├── <laneId>-step-0002.json
    └── ...
```

### 8.1 `journal.jsonl` 记录类型

```kotlin
@Serializable
@JsonClassDiscriminator("type")
public sealed interface LoopJournalEntry {
    val seq: Long
    val timestampMs: Long

    @Serializable @SerialName("run_started")
    data class RunStarted(override val seq: Long, override val timestampMs: Long, val runId: String, val rootCwd: String) : LoopJournalEntry

    @Serializable @SerialName("lane_workspace_bound")
    data class LaneWorkspaceBound(override val seq: Long, override val timestampMs: Long, val laneId: String, val effectiveCwd: String, val branchName: String? = null) : LoopJournalEntry

    @Serializable @SerialName("step_started")
    data class StepStarted(
        override val seq: Long,
        override val timestampMs: Long,
        val laneId: String,
        val stepIndex: Int,
        val nodeId: String,
        val roleId: String,
        val sessionId: String,
        val sessionFile: String?,
        val parentSessionFile: String?,
    ) : LoopJournalEntry

    @Serializable @SerialName("step_finished")
    data class StepFinished(
        override val seq: Long,
        override val timestampMs: Long,
        val laneId: String,
        val stepIndex: Int,
        val outcome: StepOutcomeSummary,
        val nextNodeId: String?,
        val handoffFile: String?,
        val inputTokens: Long,
        val outputTokens: Long,
        val costUsd: Double,
        val progressFingerprint: String?,
    ) : LoopJournalEntry

    @Serializable @SerialName("blackboard_patch")
    data class BlackboardPatch(override val seq: Long, override val timestampMs: Long, val laneId: String?, val updates: Map<String, String>, val emittedEvents: List<String> = emptyList()) : LoopJournalEntry

    @Serializable @SerialName("lane_finished")
    data class LaneFinished(override val seq: Long, override val timestampMs: Long, val laneId: String, val status: LaneStatus, val reason: String?) : LoopJournalEntry

    @Serializable @SerialName("run_finished")
    data class RunFinished(override val seq: Long, override val timestampMs: Long, val status: LoopRunStatus, val reason: String?) : LoopJournalEntry
}
```

### 8.2 幂等断点恢复逻辑

执行 `/loop resume <runId>` 或 `pi loop resume <runId>` 时：

1. 读取 `spec.json` 并按顺序重放 `journal.jsonl`，重建每条 Lane 的状态：
   - 已收到 `LaneFinished`：跳过，不再重跑。
   - 最后一条为 `StepFinished`：直接从 `nextNodeId`、`stepIndex + 1` 和 `handoffFile` 继续开启新会话。
   - 最后一条为 `StepStarted`（进程在某步中途崩溃）：将未完成步标记为 `INTERRUPTED`，默认以相同 `nodeId` 和上一步 `handoffFile` 干净开启新会话继续（同时在 `HandoffPacket` 中注明上一次会话因进程中断而未正常结束，并附上最新 `git status` 供模型检查现场）。
2. 对于 `IsolatedWorktree` 泳道：若记录的 `effectiveCwd` 仍存在，直接复用原 worktree 目录继续，避免重复建分支。

---

## 9. 配置文件与典型场景示例

项目级配置放在 `<cwd>/.pi/loops/*.json`（全局放在 `~/.pi/agent/loops/*.json`）。以下展示三种典型场景如何用同一 Schema 表达：

### 9.1 场景 A：单会话 Ralph Loop（结束自动开新会话）

在 TUI 中只需输入 `/loop self 持续修复全部失败单元测试直到 pitest 通过`，等价配置如下：

```json
{
	"id": "fix-tests-ralph",
	"goal": "持续修复全部失败单元测试直到 pitest 全部通过",
	"lanes": [
		{
			"id": "main",
			"entryNodeId": "work",
			"workspace": { "type": "SharedReadWrite" },
			"budget": { "maxIterations": 15, "maxConsecutiveErrors": 3, "maxNoProgressSteps": 3 },
			"nodes": {
				"work": {
					"id": "work",
					"roleId": "default",
					"sessionPolicy": { "type": "FreshEveryStep" },
					"promptTemplate": "基于当前工作区与交接信息推进最小可验证一步，完成后调用 loop_handoff。",
					"gate": { "name": "pitest", "command": "pitest", "runOnlyOnDoneClaim": true },
					"transition": { "type": "Always", "nextNodeId": "work" }
				}
			}
		}
	]
}
```

### 9.2 场景 B：多角色轮转循环（`A -> B -> C -> A -> B`，带条件收敛）

```json
{
	"id": "plan-code-review-ring",
	"goal": "按设计文档实现并验证 Loop Mode Phase 1",
	"lanes": [
		{
			"id": "delivery",
			"entryNodeId": "plan",
			"workspace": { "type": "SharedReadWrite" },
			"budget": { "maxIterations": 18, "maxTotalCostUsd": 15.0 },
			"nodes": {
				"plan": {
					"id": "plan",
					"roleId": "planner",
					"sessionPolicy": { "type": "FreshEveryStep" },
					"promptTemplate": "拆分或更新下一最小里程碑，并将清单写入 blackboard['current_milestone']。",
					"transition": { "type": "Always", "nextNodeId": "code" }
				},
				"code": {
					"id": "code",
					"roleId": "coder",
					"sessionPolicy": { "type": "FreshEveryStep" },
					"promptTemplate": "实现 blackboard['current_milestone'] 并运行相关测试。",
					"transition": { "type": "Always", "nextNodeId": "review" }
				},
				"review": {
					"id": "review",
					"roleId": "reviewer",
					"sessionPolicy": { "type": "FreshEveryStep" },
					"promptTemplate": "只读审查改动并运行验收测试。verdict 填 APPROVE / REVISE / REPLAN。",
					"transition": {
						"type": "ByVerdict",
						"routes": {
							"APPROVE": null,
							"REVISE": "code",
							"REPLAN": "plan"
						},
						"defaultNextNodeId": "code"
					}
				}
			}
		}
	]
}
```

### 9.3 场景 C：并发双自循环（角色 A 自循环 + 角色 B 自循环，同时演示 Worktree 隔离与一写一读）

```json
{
	"id": "dual-self-loop",
	"goal": "泳道 A 持续重构核心模块，泳道 B 持续进行只读架构与安全巡检并向黑板汇报问题",
	"lanes": [
		{
			"id": "refactor-a",
			"entryNodeId": "a",
			"workspace": {
				"type": "IsolatedWorktree",
				"baseRef": "HEAD",
				"branchPrefix": "pi-loop",
				"cleanup": "KEEP_ON_CHANGES",
				"integration": "MANUAL_REVIEW"
			},
			"budget": { "maxIterations": 10 },
			"nodes": {
				"a": {
					"id": "a",
					"roleId": "coder",
					"sessionPolicy": { "type": "FreshEveryStep" },
					"promptTemplate": "读取 blackboard['audit_findings']（如有），推进一轮重构与测试，结束时 emit_events=['round_done']。",
					"transition": { "type": "Always", "nextNodeId": "a" }
				}
			}
		},
		{
			"id": "audit-b",
			"entryNodeId": "b",
			"workspace": { "type": "SharedReadOnly" },
			"trigger": { "type": "OnBlackboardEvent", "eventName": "round_done", "runImmediatelyOnce": true },
			"budget": { "maxIterations": 10 },
			"nodes": {
				"b": {
					"id": "b",
					"roleId": "reviewer",
					"sessionPolicy": { "type": "FreshEveryStep" },
					"promptTemplate": "只读扫描代码风险与回归点，将精简结论写入 blackboard['audit_findings']。",
					"transition": { "type": "Always", "nextNodeId": "b" }
				}
			}
		}
	]
}
```

如果角色 A 与角色 B 操作的是**两个独立目录**（如后端目录与前端目录），只需把两条 Lane 的 `workspace` 改为 `{"type": "CustomCwd", "path": "./backend"}` 与 `{"type": "CustomCwd", "path": "./frontend"}`，其余编排逻辑完全不变。

---

## 10. 计划新增/修改文件清单

```text
pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/
├── sdk/
│   └── PiSharedRuntime.kt                    # [新增] 共享运行时服务容器与 SessionFactory
├── runtime/
│   └── AgentSession.kt                       # [修改] 增加 ownsMcpManager 等所有权标志，防止步级 close 误关共享池
├── resources/
│   └── ResourceLoader.kt                     # [修改] 接入 agents/*.md 角色发现（受 ProjectTrustStore 保护）
├── loop/                                     # [新增] 纯 KMP commonMain 循环编排引擎
│   ├── LoopTypes.kt                          # RoleSpec, LoopSpec, LaneSpec, StepNode, Policy, Event, Snapshot
│   ├── LoopPresets.kt                        # selfLoop / ring / parallelSelfLoops 快捷构造器
│   ├── RoleLoader.kt                         # 加载 builtin / ~/.pi/agent/agents / .pi/agents 角色定义
│   ├── LoopConfigLoader.kt                   # 加载校验 .pi/loops/*.json 与 ~/.pi/agent/loops/*.json
│   ├── LoopBlackboard.kt                     # 线程安全共享黑板、事件触发器与快照落盘
│   ├── LoopJournal.kt                        # append-only journal.jsonl 写入与幂等重放恢复
│   ├── HandoffEngine.kt                      # loop_handoff 工具工厂、CLI 尾块解析、LlmSynthesized 与 git 事实注入
│   ├── WorkspaceManager.kt                   # 双场景冲突矩阵校验、只读收口、git worktree 创建/检查/清理
│   ├── LaneRunner.kt                         # 单泳道状态机（FreshEveryStep / ReusePerRole / SharedPerLane）
│   └── LoopOrchestrator.kt                   # 多泳道并发调度、全局预算熔断、软暂停/硬中止与统一事件流
├── modes/
│   ├── interactive/
│   │   ├── InteractiveMode.kt                # [修改] 接入 TuiLoopController、/loop 命令、Ctrl+K/Ctrl+P/Alt+1..9
│   │   ├── InteractiveComponents.kt          # [修改] 新增 LoopStepDividerComponent、Inspector LoopLanesSection
│   │   └── TuiLoopController.kt              # [新增] 订阅 LoopEvent、管理多泳道转录缓冲与交互弹窗
│   ├── PrintMode.kt                          # [修改] 支持 Headless / JSON 输出 LoopEvent
│   └── RpcMode.kt                            # [修改] 扩展 start_loop / pause_loop / resume_loop / stop_loop / get_loop_state
└── cli/
    └── CliArgs.kt                            # [修改] 解析 `--loop` / `pi loop <self|ring|parallel|run|resume>`
```

---

## 11. 分阶段实施计划与验证标准

每个阶段结束均可独立运行 `pitest` 验证，且不破坏现有单会话功能。

### Phase 1：共享底座与单泳道 Ralph Loop 闭环
- **交付**：`PiSharedRuntime`、`AgentSession` 所有权修复、`RoleLoader`、`LoopTypes`、`LoopJournal`、`HandoffEngine`（含 `loop_handoff` 工具与自然结束兜底）、`LaneRunner`（支持自循环 `A->A` 与轮转 `A->B->C->A` + `ByVerdict`）。
- **验证**：纯 `commonTest` 使用 `Faux` 流式模型与 `InMemoryFileSystem` 覆盖：
  1. 单角色自循环 3 轮：验证每轮创建独立 `SessionId` 且 `SessionHeader.parentSession` 严格成链；
  2. `A -> B -> C -> A` 与 `ByVerdict` 路由切换：验证角色模型/工具/systemPrompt 互不污染、不修改全局 `settings.json`；
  3. 模拟崩溃中断后的 `LoopJournal` 幂等恢复；
  4. `PiSharedRuntime` 多次步级 `close()` 后共享 `McpManager` 与 `CliProcessPool` 仍保持活跃。

### Phase 2：双场景并发工作区、硬闸门与多泳道编排
- **交付**：`LoopOrchestrator`（多 Lane 并发）、`LoopBlackboard` + `LaneTrigger`、`WorkspaceManager`（冲突矩阵静态校验、`SharedReadOnly` 收口、`IsolatedWorktree` 完整生命周期）、`VerificationGate`、`maxNoProgressSteps` 防空转。
- **验证**：
  1. `commonTest` 验证冲突矩阵：双 `SharedReadWrite` 同目录被拦截；1 写 + N 读放行且只读泳道无 `write`/`edit` 工具；不同 `CustomCwd` 放行；
  2. `commonTest` 验证双泳道并行自循环（`A 自循环 || B 自循环`）的黑板读写与事件唤醒无数据竞争；
  3. `jvmTest` 在临时 git 仓库上实测 `IsolatedWorktree` 创建、各自提交、无改动自动清理与有改动保留分支。

### Phase 3：TUI 一等公民集成（核心体验里程碑）
- **交付**：`TuiLoopController`、`LoopStepDividerComponent`、`InspectorPanelComponent` 多泳道面板、窄屏/Regular Status Strip、`/loop` 命令族与交互向导、`Ctrl+K` 面板条目、`Alt+1..9` 切换聚焦泳道、运行期 Steer / `/loop note` / `Ctrl+P` 软暂停 / `Esc` 分级中止菜单 / 人工 Checkpoint 弹窗。
- **验证**：使用 `VirtualTerminal` 编写端到端 TUI 集成测试（`pitest tui`）：
  1. 单泳道 Ralph Loop 跨 3 个会话渲染分隔线、统计累加与旧步折叠；
  2. 双泳道并发时宽屏分栏与窄屏模式切换聚焦泳道不花屏、不丢状态；
  3. 运行中 Steer、软暂停（当前步跑完后挂起）、恢复与取消均无死锁与悬挂协程。

### Phase 4：CLI / JSON / RPC 补齐与多平台编译验收
- **交付**：`CliArgs` 解析 `pi loop ...`、`PrintMode` NDJSON 循环事件流、`RpcMode` 循环控制协议、`LlmSynthesized` 交接模式。
- **验证**：运行 `pitest all`（JVM + Android Host + JS Node + MinGW Native）确保纯 KMP 跨平台全绿。

---

## 12. 风险与边界清单

| 风险点 | 应对机制 |
| :--- | :--- |
| 外部 CLI 后端（`codex`/`claude`/`agy`）无法调用本地 Kotlin `loop_handoff` 工具 | 自动切换为 `<pi_loop_handoff>` 尾块解析协议，未输出时安全回退到最终文本 |
| 非 git 目录或 iOS/Browser（无子进程）尝试使用 `IsolatedWorktree` | `WorkspaceManager` 在启动前校验 git 与进程能力，给出明确错误提示并引导改用 `CustomCwd` 或 `SharedReadOnly` |
| 长时间无人值守循环产生高额费用或死循环反复改同一处 | 默认开启 `maxIterations = 20`、`maxConsecutiveErrors = 3`、`maxNoProgressSteps = 3`，支持显式配置上限与软暂停 |
| 50+ 轮循环在 TUI 中导致终端渲染内存膨胀 | `TuiLoopController` 限制内存中保留的完整组件步数（默认 10 步），更早步骤自动折叠卸载，完整历史保留在各会话 JSONL 与 `journal.jsonl` |
| 并行 Worktree 留下孤立目录或未合并改动 | 默认 `KEEP_ON_CHANGES` 永不静默丢弃改动，TUI 结束卡片直接展示分支列表与合并/清理命令 |
