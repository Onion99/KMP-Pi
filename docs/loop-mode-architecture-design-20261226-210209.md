# KMP-Pi 循环模式架构设计方案

- 文档日期：2026-12-26 21:02:09 (+08:00)
- 适用仓库：`KMP-Pi`（以 `:pi-coding-agent` 为主，涉及 `:pi-cli-backend` 小幅扩展）
- 状态：设计稿（未改动业务代码）

---

## 1. 背景与目标

当前 KMP-Pi 具备单次 Turn 内的 `AgentLoop`（`pi-agent-core`）与单会话生命周期管理 `AgentSession`（`pi-coding-agent`），尚未内置跨会话、多角色的自治循环编排层。本方案设计一套原生运行在 KMP `commonMain` 的循环模式架构，完整覆盖以下能力：

1. **单会话自循环**：一次会话结束后自动开启全新会话（或按轮次/Token 阈值轮换），通过结构化交接持续推进目标，避免上下文腐化。
2. **多角色串行环路**：支持 `A -> B -> C -> A -> B` 形式的流水线循环，支持前置初始化步骤与基于执行结果的条件路由（例如 Reviewer 打回 Coder）。
3. **多角色并发独立自循环**：支持 `角色 A 自循环 + 角色 B 自循环` 等多通道并行运行，通道间可通过持久化黑板松耦合协作。
4. **任意嵌套组合**：例如“`A` 自循环直到测试通过，再交 `B` 审查，未通过则回到 `A`”。
5. **双配置入口**：同时支持 JSON 配置文件（配可选 Markdown 角色卡）与 CLI 快捷语法，两者编译为同一份 `LoopPlan` 抽象语法树。
6. **双并发工作区兼容**：同时兼容**一写多读**（共享目录 + 强制只读/路径守卫）与**多写并发**（自动创建和管理 `git worktree` 隔离与汇合）。
7. **可恢复与可控**：支持预算熔断、无进展检测、崩溃后断点续跑、运行期暂停/注入/中止，以及 CLI / JSONL / RPC / TUI 全模式接入。

### 非目标（第一期不做）

- 不做跨主机分布式调度或远程 Worker 队列。
- 不向 `commonMain` 引入 JVM 专用 YAML 依赖（结构化计划用 JSON，角色卡沿用现有 `ResourceLoader.parseFrontmatter`）。
- 不修改 `:pi-agent-core` 的单次 `runAgentLoop` 语义。

---

## 2. 架构选型与分层边界

### 2.1 方案对比：扁平状态图 vs 组合式编排原语

| 维度 | 方案 A：扁平有向图 + 多游标（Graph Walker） | 方案 B：组合式编排原语（Loop AST）+ 正交策略（采用） |
| --- | --- | --- |
| 表达力 | 节点与边任意连接 | 用 `Step`、`Sequence`、`Repeat`、`Parallel`、`Route` 5 个原语覆盖全部单/多角色、串/并发与嵌套循环 |
| 并发与所有权 | 多游标可能同时命中同一节点或同一会话，取消边界复杂 | `Parallel` 直接映射到 Kotlin 结构化并发，每条 `Lane` 独占协程、游标和会话池 |
| 配置校验与恢复 | 易出现悬空边、不可达环、游标难序列化 | 树形结构天然闭合，节点路径栈可直接持久化并支持断点恢复 |
| 扩展成本 | 新增组合模式常需加特殊边类型或全局标志 | 新增策略只需扩展正交轴，调度器无组合爆炸 |

### 2.2 四个正交设计轴

为了避免用布尔开关拼接各种循环模式，将整个问题拆成 4 个互不耦合的维度：

1. **角色定义（`RoleSpec`）**：模型、思考等级、提示词、工具白名单、CLI 权限、工作区隔离策略。
2. **编排拓扑（`LoopNode`）**：执行顺序、循环嵌套、并发通道与条件跳转。
3. **会话连续性（`SessionPolicy`）**：每次开新会话、复用角色会话，还是按轮次/Token 轮换。
4. **交接与通信（`HandoffPolicy` / `LoopBlackboard`）**：串行上下游通过结构化交接包传递状态，并发通道通过共享黑板通信。

### 2.3 KMP-Pi 模块分层与状态所有权

```mermaid
flowchart TD
    subgraph Entry["入口与展示层（消费统一 LoopEvent）"]
        CLI["pi loop run / resume / merge"]
        RPC["RpcMode (loop_* 命令与事件)"]
        TUI["InteractiveMode (Inspector Lanes 面板)"]
    end

    subgraph LoopPkg["新增编排层: dev.pi.coding.loop (:pi-coding-agent)"]
        COMPILER["LoopPlanCompiler (JSON + Roles + CLI -> LoopPlan)"]
        VALIDATOR["LoopPlanValidator (静态合法性与写冲突校验)"]
        HOST["LoopRuntimeHost (长生命周期共享基础设施)"]
        ORCH["LoopOrchestrator (调度器 + 预算熔断 + 控制面)"]
        STORE["LoopRunStore (.pi/loops/runId 持久化 + Blackboard)"]
        WS["WorkspaceManager (SharedCwd / ReadOnly / PathGuard / GitWorktree)"]
        LANE1["LaneRuntime A (独占协程 + RoleSessionPool)"]
        LANE2["LaneRuntime B (独占协程 + RoleSessionPool)"]
    end

    subgraph Existing["现有核心层（保持职责单一）"]
        AS1["AgentSession #1 + SessionManager (v3 JSONL)"]
        AS2["AgentSession #2 + SessionManager (v3 JSONL)"]
        CORE["pi-agent-core: Agent / runAgentLoop"]
    end

    CLI --> COMPILER
    RPC --> ORCH
    TUI --> ORCH
    COMPILER --> VALIDATOR --> ORCH
    ORCH --> STORE
    ORCH --> WS
    ORCH --> LANE1
    ORCH --> LANE2
    HOST -.共享注入.-> LANE1
    HOST -.共享注入.-> LANE2
    LANE1 --> AS1 --> CORE
    LANE2 --> AS2 --> CORE
```

**包放置决策**：首期置于 `:pi-coding-agent` 内的独立包 `dev.pi.coding.loop`（纯 `commonMain`）。理由如下：

- 与 `dev.pi.coding.modes`、`dev.pi.coding.runtime`、`dev.pi.coding.session` 保持现有 7 模块粒度，无需在 `settings.gradle.kts` 立刻增设跨平台模块与发布配置。
- 直接访问 `createAgentSession`、`SessionManager`、`ResourceLoader`、`ProjectTrustStore`、`CliArgs`、`RpcMode` 与 `InteractiveMode`。
- 内部代码严格单向依赖 `dev.pi.coding.runtime` 与 `dev.pi.coding.sdk`，不反向耦合；未来需要独立 SDK 分发时可零改动抽离为 `:pi-loop`。

**单一所有权不变量**：

- `LoopRuntimeHost` 拥有长生命周期共享对象：`ModelRegistry`、`AuthManager`、`ApiRegistry`、`CliBackendRegistry`、`SettingsManager` 及可选共享 `McpManager`。
- `LaneRuntime` 拥有单条并发通道的执行协程、活动 `AgentSession` 与该通道内的 `RoleSessionPool`。任意时刻一个 `AgentSession` 只被一条 `LaneRuntime` 调用，严格满足 `AgentSession.requireIdle()` 约束。
- `LoopRunStore` 拥有 `.pi/loops/<runId>/` 下的计划快照、运行游标、事件日志、交接包和黑板文件；完整对话明细继续由现有 Pi v3 `SessionManager` JSONL 文件保存，不重复存储。

---

## 3. 核心领域模型（Kotlin `commonMain` 类型设计）

以下类型全部可由 `kotlinx.serialization.json` 序列化，并通过 `:pi-schema` 提供 JSON Schema 校验。

### 3.1 顶层计划与角色定义

```kotlin
package dev.pi.coding.loop

import dev.pi.ai.model.ThinkingLevel
import dev.pi.cli.config.CliPermissionPolicy
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

public const val CURRENT_LOOP_PLAN_VERSION: Int = 1

@Serializable
public data class LoopPlan(
    val version: Int = CURRENT_LOOP_PLAN_VERSION,
    val name: String,
    val goal: String,
    val roles: Map<String, RoleSpec>,
    val root: LoopNode,
    val defaults: LoopDefaults = LoopDefaults(),
    val budget: LoopBudget = LoopBudget(),
    val blackboard: BlackboardConfig = BlackboardConfig(),
    val worktree: WorktreeGlobalConfig = WorktreeGlobalConfig(),
    val allowUnsafeSharedWrite: Boolean = false,
)

@Serializable
public data class LoopDefaults(
    val sessionPolicy: SessionPolicy = SessionPolicy.FreshEachRun,
    val handoffMaxChars: Int = 16_000,
    val cooldownMs: Long = 1_000L,
    val retryBackoff: RetryBackoffPolicy = RetryBackoffPolicy(),
    val resumeInFlight: ResumeInFlightPolicy = ResumeInFlightPolicy.RestartFreshStep,
)

@Serializable
public data class RoleSpec(
    val id: String,
    val description: String = "",
    val provider: String? = null,
    val modelSpec: String? = null,
    val cliBackend: String? = null,
    val thinkingLevel: ThinkingLevel? = null,
    val systemPrompt: String? = null,
    val appendSystemPrompt: List<String> = emptyList(),
    val toolNames: List<String>? = null,
    val noTools: Boolean = false,
    val enableMcp: Boolean = true,
    val cliPermission: CliPermissionPolicy? = null,
    val workspace: WorkspacePolicy = WorkspacePolicy.SharedCwd,
    val sessionPolicy: SessionPolicy? = null,
)
```

### 3.2 工作区隔离策略与会话生命周期策略

```kotlin
@Serializable
public sealed interface WorkspacePolicy {
    /** 直接在主仓库 cwd 运行，可读写（串行模式默认，或一写多读中的唯一写者）。 */
    @Serializable
    @SerialName("shared_cwd")
    public data object SharedCwd : WorkspacePolicy

    /** 强制只读：裁剪写工具，CLI backend 强制 PLAN 权限，并在 onBeforeToolCall 拦截写操作。 */
    @Serializable
    @SerialName("read_only")
    public data object ReadOnly : WorkspacePolicy

    /** 共享目录但按路径白名单隔离写权限（通过 PiExtension.onBeforeToolCall 强制执行）。 */
    @Serializable
    @SerialName("path_guard")
    public data class PathGuard(
        val writableGlobs: List<String>,
        val allowBash: Boolean = false,
    ) : WorkspacePolicy

    /** 并发多写隔离：为所在 lane 自动创建独立 git worktree 与专属分支。 */
    @Serializable
    @SerialName("git_worktree")
    public data class GitWorktree(
        val baseRef: String = "HEAD",
        val branchPrefix: String = "pi-loop",
        val commitPolicy: WorktreeCommitPolicy = WorktreeCommitPolicy.CommitEachStep,
        val mergePolicy: WorktreeMergePolicy = WorktreeMergePolicy.KeepBranches,
    ) : WorkspacePolicy
}

@Serializable
public enum class WorktreeCommitPolicy {
    /** 每轮 Step 结束后若有变更自动生成 WIP commit，便于回溯与汇合。 */
    CommitEachStep,
    /** 由模型或用户自行决定是否提交。 */
    Manual,
}

@Serializable
public enum class WorktreeMergePolicy {
    /** 默认最安全：保留各 lane 分支并输出汇总，交由用户执行 `pi loop merge` 合并。 */
    KeepBranches,
    /** 通道完成后尝试快进或变基合入集成分支 `pi-loop/<runId>/integration`，冲突则暂停等待处理。 */
    IntegrateSequential,
}

@Serializable
public sealed interface SessionPolicy {
    /** 每次进入 Step 开启全新会话，通过 parentSession 链接上一会话。 */
    @Serializable
    @SerialName("fresh_each_run")
    public data object FreshEachRun : SessionPolicy

    /** 复用同一 lane 下该角色的上一次会话，超长时走 AgentSession 现有 auto-compaction。 */
    @Serializable
    @SerialName("reuse_role_session")
    public data object ReuseRoleSession : SessionPolicy

    /** 复用角色会话，但达到轮次或估算上下文 Token 上限时自动轮换新会话。 */
    @Serializable
    @SerialName("rotate_after")
    public data class RotateAfter(
        val maxRuns: Int = 5,
        val maxContextTokens: Long = 120_000L,
    ) : SessionPolicy
}
```

### 3.3 编排拓扑原语（`LoopNode`）

```kotlin
@Serializable
public sealed interface LoopNode {
    public val id: String

    /** 原子执行单元：用指定角色跑完一次会话交互。 */
    @Serializable
    @SerialName("step")
    public data class Step(
        override val id: String,
        val roleId: String,
        val promptTemplate: String = DEFAULT_STEP_PROMPT_TEMPLATE,
        val sessionPolicy: SessionPolicy? = null,
        val handoffIn: HandoffInput = HandoffInput.PreviousStep,
        val handoffOut: HandoffOutput = HandoffOutput.SignalOrLastText,
        val gate: StepGate = StepGate.None,
    ) : LoopNode

    /** 串行顺序执行：A -> B -> C。 */
    @Serializable
    @SerialName("sequence")
    public data class Sequence(
        override val id: String,
        val nodes: List<LoopNode>,
    ) : LoopNode

    /** 循环封装：反复执行 body，直到满足 until 或触发 budget 熔断。 */
    @Serializable
    @SerialName("repeat")
    public data class Repeat(
        override val id: String,
        val body: LoopNode,
        val until: StopCondition = StopCondition.SignalComplete,
        val budget: LoopBudget? = null,
        val cooldownMs: Long? = null,
    ) : LoopNode

    /** 并发多通道：每条 lane 独立运行自己的 LoopNode 子树。 */
    @Serializable
    @SerialName("parallel")
    public data class Parallel(
        override val id: String,
        val lanes: List<LoopLane>,
        val joinPolicy: JoinPolicy = JoinPolicy.WaitAll,
    ) : LoopNode

    /** 条件路由：依据最近一次 Step 的信号或 Gate 结果决定下一分支。 */
    @Serializable
    @SerialName("route")
    public data class Route(
        override val id: String,
        val cases: List<RouteCase>,
        val defaultNode: LoopNode? = null,
    ) : LoopNode
}

@Serializable
public data class LoopLane(
    val id: String,
    val body: LoopNode,
    val workspaceOverride: WorkspacePolicy? = null,
)

@Serializable
public enum class JoinPolicy {
    WaitAll,
    CancelOthersOnFirstComplete,
    FailFast,
}

@Serializable
public data class RouteCase(
    val whenStatus: List<LoopSignalStatus> = emptyList(),
    val whenGatePassed: Boolean? = null,
    val target: LoopNode,
)
```

### 3.4 信号、停止条件、门控与熔断预算

```kotlin
@Serializable
public enum class LoopSignalStatus {
    CONTINUE,
    COMPLETE,
    HANDOFF,
    REVISE,
    APPROVED,
    BLOCKED,
}

@Serializable
public data class LoopSignal(
    val status: LoopSignalStatus,
    val summary: String,
    val nextHint: String? = null,
    val artifacts: List<String> = emptyList(),
)

@Serializable
public sealed interface StopCondition {
    @Serializable @SerialName("signal_complete")
    public data object SignalComplete : StopCondition

    @Serializable @SerialName("signal_status_in")
    public data class SignalStatusIn(val statuses: List<LoopSignalStatus>) : StopCondition

    @Serializable @SerialName("command_exit_zero")
    public data class CommandExitZero(val command: String, val timeoutMs: Long = 120_000L) : StopCondition

    @Serializable @SerialName("any_of")
    public data class AnyOf(val conditions: List<StopCondition>) : StopCondition

    @Serializable @SerialName("all_of")
    public data class AllOf(val conditions: List<StopCondition>) : StopCondition

    /** 永不靠条件结束，仅依赖预算上限或人工 stop（适合长期巡检/守卫通道）。 */
    @Serializable @SerialName("never")
    public data object Never : StopCondition
}

@Serializable
public sealed interface StepGate {
    @Serializable @SerialName("none")
    public data object None : StepGate

    /** Step 结束后运行校验命令（例如 `pitest`），退出码与尾部输出自动写入下一轮 handoff。 */
    @Serializable @SerialName("shell_verifier")
    public data class ShellVerifier(
        val command: String,
        val timeoutMs: Long = 180_000L,
        val failSignalsRevise: Boolean = true,
    ) : StepGate

    /** 触发 ExtensionUiContext.confirm，等待人工确认后再进入下一跳。 */
    @Serializable @SerialName("human_approval")
    public data class HumanApproval(val title: String) : StepGate
}

@Serializable
public data class LoopBudget(
    val maxIterations: Int? = 20,
    val maxTotalSteps: Int? = 200,
    val maxDurationMs: Long? = null,
    val maxTotalTokens: Long? = null,
    val maxTotalCostUsd: Double? = null,
    val maxConsecutiveErrors: Int = 3,
    val noProgressLimit: Int = 3,
)

@Serializable
public data class RetryBackoffPolicy(
    val baseDelayMs: Long = 2_000L,
    val maxDelayMs: Long = 60_000L,
)
```

### 3.5 启动前静态校验（`LoopPlanValidator`）

调度器启动前必须同步通过以下校验，任何失败立即给出可定位的错误列表并拒绝运行：

1. **引用完整性**：每个 `Step.roleId` 必须存在于 `plan.roles`；所有 `node.id` 与同层 `lane.id` 必须唯一。
2. **有界性保护**：任何 `Repeat` 若 `until == StopCondition.Never` 且本地与全局 `LoopBudget` 均未配置 `maxIterations`、`maxTotalSteps`、`maxDurationMs`、`maxTotalCostUsd` 之一，必须报错拒绝（防止无限烧钱），除非调用方显式传 `--unbounded`。
3. **并发写冲突检查**：检查每个 `Parallel` 下各 `lane` 所引用的全部角色的有效 `WorkspacePolicy`：
   - 仅含 0 个或 1 个 `SharedCwd` 写者，其余为 `ReadOnly`：合法（一写多读）。
   - 所有并发写者均使用 `GitWorktree`：合法（多写并发）。
   - 所有并发写者均使用 `PathGuard` 且 `writableGlobs` 静态不相交：合法。
   - 出现 2 个及以上 `SharedCwd` 写者：默认**拒绝启动**并提示将写者改为 `git_worktree` / `path_guard` 或将只读角色改为 `read_only`；仅当 `allowUnsafeSharedWrite == true` 时放行并发出警告。
4. **Git 仓库前置检查**：计划中只要包含 `GitWorktree`，启动前验证 `git rev-parse --is-inside-work-tree` 为真且 `baseRef` 可解析。

---

## 4. 双配置入口：配置文件与 CLI 快捷语法

配置文件与 CLI 快捷语法共用同一编译管线：`Input -> LoopPlanCompiler -> LoopPlan -> LoopPlanValidator -> LoopOrchestrator`。用户可随时执行 `pi loop plan ... --print-json` 把 CLI 快捷命令导出为完整 JSON 计划再手工微调。

### 4.1 配置文件与角色卡规范

**文件发现路径与优先级**：

1. 计划文件：
   - 显式路径：`pi loop run --file path/to/plan.json`
   - 项目级（受 `ProjectTrustStore` 校验，与 `.pi/mcp.json` 一致）：`<cwd>/.pi/loops/<name>.json`
   - 用户全局：`~/.pi/agent/loops/<name>.json`
2. 可选角色卡（支持在计划中仅写 `"roles": {}` 或按 `roleId` 自动加载并覆盖字段）：
   - `<cwd>/.pi/roles/<roleId>.md`
   - `~/.pi/agent/roles/<roleId>.md`
   - 角色卡格式复用现有 [ResourceLoader.kt](file:///f:/Github/KMP-Pi/pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/resources/ResourceLoader.kt#L39-L66) 的 `parseFrontmatter`：

```markdown
---
model: openai-codex/gpt-5.3-codex
thinking: high
tools: read,grep,find,ls
workspace: read_only
sessionPolicy: fresh_each_run
---
你是一名严格的代码审查者。你只读代码并运行只读检查，不修改业务文件。
每轮审查结束后必须调用 `loop_signal` 工具提交 APPROVED 或 REVISE 结论。
```

### 4.2 四种典型场景的 JSON 计划示例

#### 场景 1：单会话结束自动开启新会话（自循环）

```json
{
  "version": 1,
  "name": "single-fresh-loop",
  "goal": "持续推进 TODO.md 中的任务，每轮完成一项并通过 pitest 验证",
  "roles": {
    "worker": {
      "id": "worker",
      "modelSpec": "openai-codex/gpt-5.3-codex",
      "sessionPolicy": { "type": "fresh_each_run" }
    }
  },
  "root": {
    "type": "repeat",
    "id": "main-loop",
    "until": { "type": "signal_complete" },
    "body": {
      "type": "step",
      "id": "work",
      "roleId": "worker",
      "gate": { "type": "shell_verifier", "command": "pitest" }
    }
  },
  "budget": {
    "maxIterations": 15,
    "maxTotalCostUsd": 8.0,
    "noProgressLimit": 3
  }
}
```

#### 场景 2：角色 `A -> B -> C -> A -> B` 串行环路（带条件路由）

```json
{
  "version": 1,
  "name": "plan-code-review-ring",
  "goal": "按计划、实现、审查三阶段迭代完成需求",
  "roles": {
    "planner": {
      "id": "planner",
      "modelSpec": "google/gemini-2.5-pro",
      "workspace": { "type": "read_only" },
      "sessionPolicy": { "type": "fresh_each_run" }
    },
    "coder": {
      "id": "coder",
      "modelSpec": "openai-codex/gpt-5.3-codex",
      "workspace": { "type": "shared_cwd" },
      "sessionPolicy": { "type": "fresh_each_run" }
    },
    "reviewer": {
      "id": "reviewer",
      "modelSpec": "anthropic/claude-sonnet-4-6",
      "workspace": { "type": "read_only" },
      "sessionPolicy": { "type": "reuse_role_session" }
    }
  },
  "root": {
    "type": "repeat",
    "id": "ring",
    "until": { "type": "signal_status_in", "statuses": ["APPROVED", "COMPLETE"] },
    "body": {
      "type": "sequence",
      "id": "abc-seq",
      "nodes": [
        { "type": "step", "id": "step-a", "roleId": "planner" },
        { "type": "step", "id": "step-b", "roleId": "coder", "gate": { "type": "shell_verifier", "command": "pitest" } },
        { "type": "step", "id": "step-c", "roleId": "reviewer" }
      ]
    }
  },
  "budget": { "maxIterations": 10, "maxTotalCostUsd": 12.0 }
}
```

#### 场景 3：角色 `A` 自循环 + 角色 `B` 自循环（并发，一写多读 + 黑板协作）

```json
{
  "version": 1,
  "name": "coder-and-reviewer-parallel",
  "goal": "Coder 持续推进功能实现，Reviewer 持续异步巡检并向黑板反馈问题",
  "roles": {
    "coder": {
      "id": "coder",
      "workspace": { "type": "shared_cwd" },
      "sessionPolicy": { "type": "fresh_each_run" }
    },
    "reviewer": {
      "id": "reviewer",
      "workspace": { "type": "read_only" },
      "sessionPolicy": { "type": "fresh_each_run" }
    }
  },
  "blackboard": { "enabled": true },
  "root": {
    "type": "parallel",
    "id": "dual-self",
    "joinPolicy": "CancelOthersOnFirstComplete",
    "lanes": [
      {
        "id": "lane-coder",
        "body": {
          "type": "repeat",
          "id": "coder-loop",
          "until": { "type": "signal_complete" },
          "body": { "type": "step", "id": "coder-step", "roleId": "coder" }
        }
      },
      {
        "id": "lane-reviewer",
        "body": {
          "type": "repeat",
          "id": "reviewer-loop",
          "until": { "type": "never" },
          "cooldownMs": 5000,
          "body": { "type": "step", "id": "reviewer-step", "roleId": "reviewer" }
        }
      }
    ]
  },
  "budget": { "maxIterations": 30, "maxTotalCostUsd": 15.0 }
}
```

#### 场景 4：角色 `A` 自循环 + 角色 `B` 自循环（并发多写，`GitWorktree` 隔离）

```json
{
  "version": 1,
  "name": "dual-feature-worktree",
  "goal": "并行开发模块 A 和模块 B，各自独立 worktree 自循环，完成后保留分支待合入",
  "roles": {
    "feat_a": {
      "id": "feat_a",
      "workspace": {
        "type": "git_worktree",
        "baseRef": "main",
        "commitPolicy": "CommitEachStep",
        "mergePolicy": "KeepBranches"
      },
      "sessionPolicy": { "type": "fresh_each_run" }
    },
    "feat_b": {
      "id": "feat_b",
      "workspace": {
        "type": "git_worktree",
        "baseRef": "main",
        "commitPolicy": "CommitEachStep",
        "mergePolicy": "KeepBranches"
      },
      "sessionPolicy": { "type": "fresh_each_run" }
    }
  },
  "blackboard": { "enabled": true },
  "root": {
    "type": "parallel",
    "id": "parallel-writers",
    "joinPolicy": "WaitAll",
    "lanes": [
      {
        "id": "lane-a",
        "body": {
          "type": "repeat",
          "id": "loop-a",
          "until": { "type": "signal_complete" },
          "body": { "type": "step", "id": "step-a", "roleId": "feat_a", "promptTemplate": "实现模块 A：{{goal}}\n{{handoff}}" }
        }
      },
      {
        "id": "lane-b",
        "body": {
          "type": "repeat",
          "id": "loop-b",
          "until": { "type": "signal_complete" },
          "body": { "type": "step", "id": "step-b", "roleId": "feat_b", "promptTemplate": "实现模块 B：{{goal}}\n{{handoff}}" }
        }
      }
    ]
  },
  "budget": { "maxIterations": 20, "maxTotalCostUsd": 20.0 }
}
```

### 4.3 CLI 快捷语法规范（`pi loop`）

在 [Main.kt](file:///f:/Github/KMP-Pi/pi-coding-agent/src/jvmMain/kotlin/dev/pi/coding/cli/Main.kt#L92-L100) 增加与 `auth`、`mcp`、`cli` 平级的一级子命令 `loop`：

```text
pi loop run [options] [goal...]
pi loop resume <runId> [--mode tui|text|json]
pi loop status [runId] [--json]
pi loop list [--json]
pi loop pause <runId> [--lane <id>]
pi loop stop <runId> [--lane <id>]
pi loop inject <runId> [--lane <id>] <message>
pi loop validate <plan.json | name>
pi loop merge <runId> [--lane <id>] [--cleanup]
```

**CLI 快捷参数到 `LoopPlan` 的确定性编译映射**：

| CLI 用法 | 编译生成的 `LoopNode` 拓扑 |
| --- | --- |
| `pi loop run --self "重构支付模块"` | `Repeat(Step(default, FreshEachRun))` |
| `pi loop run --ring planner,coder,reviewer "完成功能 X"` | `Repeat(Sequence(Step(planner), Step(coder), Step(reviewer)))` |
| `pi loop run --init architect --ring coder,reviewer "完成功能 X"` | `Sequence(Step(architect), Repeat(Sequence(Step(coder), Step(reviewer))))` |
| `pi loop run --parallel-self coder,reviewer --workspace reviewer=read-only "持续开发并巡检"` | `Parallel([Lane(coder, Repeat(Step(coder))), Lane(reviewer, Repeat(Step(reviewer)))])` |
| `pi loop run --parallel-self feat_a,feat_b --worktree "并行实现 A 与 B"` | `Parallel([Lane(feat_a, Repeat(Step(feat_a, GitWorktree))), Lane(feat_b, Repeat(Step(feat_b, GitWorktree)))])` |
| `pi loop run --file .pi/loops/my-loop.json` | 直接加载 JSON 计划，并允许用 CLI 标志覆盖 `--max-iters` / `--max-cost` / `--mode` |

**常用 CLI 快捷选项**：

- `--role <id>=<modelSpec>`（可重复）：行内覆盖角色模型，或自动绑定 `.pi/roles/<id>.md`。
- `--session-policy <fresh|reuse|rotate:N>`（或按角色 `reviewer=reuse`）：覆盖 `SessionPolicy`。
- `--workspace <shared|read-only|worktree|guard:glob1;glob2>`（支持 `roleId=...` 前缀）：覆盖工作区策略。
- `--max-iters <N>`、`--max-cost <USD>`、`--max-tokens <N>`、`--max-duration <sec>`、`--no-progress <N>`。
- `--until-cmd "<cmd>"`、`--verify-cmd "<cmd>"`、`--cooldown-ms <ms>`。
- `--join <wait-all|first-complete|fail-fast>`、`--blackboard`。
- `--mode <tui|text|json|rpc>`：控制交互与输出模式。
- `--print-plan`：仅编译并校验，将规范化 `LoopPlan` JSON 打印到 stdout 后退出（方便转成配置文件）。

---

## 5. 运行时引擎与 KMP-Pi 改造清单

### 5.1 单轮 `Step` 执行时序

```mermaid
sequenceDiagram
    participant O as LoopOrchestrator
    participant L as LaneRuntime
    participant W as WorkspaceManager
    participant S as AgentSession
    participant G as StepGate / Guardrails
    participant D as LoopRunStore

    O->>L: dispatch(step, cursor, handoffIn)
    L->>W: ensureWorkspace(laneId, role.workspace)
    W-->>L: effectiveCwd
    L->>L: acquireOrRotateSession(role, step.sessionPolicy)
    alt FreshEachRun 且同角色复用 AgentSession
        L->>S: session.newSession(parentSession = prevSessionFile)
    else 首次或切换角色
        L->>S: createAgentSession(sharedHost + roleSpec + loopExtension)
    end
    L->>S: appendCustomEntry("pi.loop.meta", runMeta)
    L->>L: renderPrompt(goal, handoffIn, blackboardDelta, injectedNotes)
    L->>S: prompt(renderedPrompt)
    S-->>O: stream LoopEvent.SessionEvent(laneId, AgentSessionEvent)
    S-->>L: AgentSettled (或 loop_signal 触发 terminate)
    L->>L: extractSignalOrFallbackHandoff(S)
    L->>G: evaluateGateAndBudget(S.getSessionStats(), gitFingerprint)
    G-->>L: StepOutcome(signal, gateResult, usageDelta, progressHash)
    opt GitWorktree 且 CommitEachStep
        L->>W: commitWorktreeChanges(laneId, step, summary)
    end
    L->>D: saveHandoff + appendEvent + atomicSaveState(nextCursor)
    D-->>L: persisted
    L-->>O: StepOutcome
```

### 5.2 资源复用与 `RoleSessionPool`

为了在跑 50 至 100 轮时避免重复加载模型目录、重复认证刷新或泄漏子进程/MCP 句柄：

1. **`LoopRuntimeHost`**：由 `LoopOrchestrator` 启动时创建一次，持有：
   - 共享 `SettingsManager`、`ModelRegistry`、`AuthManager`、`ApiRegistry`、`CliBackendRegistry`（含 `CliProcessPool`）、可选共享 `McpManager`。
   - 整个 `LoopRun` 结束时统一释放。
2. **`RoleSessionPool`（每条 `LaneRuntime` 独占）**：
   - 以 `(roleId, effectiveCwd)` 为 key 缓存该 lane 的 `AgentSession`。
   - **同角色 `FreshEachRun`**：调用 `session.newSession(parentSession = prevSessionFile)`，零重建切新 JSONL 会话文件并清空 `Agent` 消息历史。
   - **角色切换 `A -> B`**：`A` 的 `AgentSession` 可保留在池中（受每 lane LRU 上限如 4 个限制，超出则 `close()`），切到 `B` 时按 `B` 的 `SessionPolicy` 决定 `newSession(parentSession = A.sessionFile)` 还是复用 `B` 自己的旧会话。
   - **会话血缘链路**：每当 `FreshEachRun` 或 `RotateAfter` 触发开新会话时，新会话的 `SessionHeader.parentSession` 指向同一 lane 上一轮的 `sessionFile`，并写入 `CustomEntry("pi.loop.meta", ...)`，使既有 `/tree`、会话列表与 HTML 导出能直接串联整条循环链。

### 5.3 对 KMP-Pi 现有代码的 4 处必要改造

阅读现有代码后，发现 4 处必须配合循环模式补齐的最小改动，全部向后兼容：

1. **共享 `McpManager` 所有权标志（避免误杀连接）**
   - 现状：[AgentSession.kt](file:///f:/Github/KMP-Pi/pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/runtime/AgentSession.kt#L1830-L1839) 中 `AgentSession.close()` 无条件调用 `mcpManager?.closeAll()`。多角色/多 lane 共享 `McpManager` 时，关闭任一角色会话会断开所有其他 lane 的 MCP 服务。
   - 改造：在 `AgentSession` 构造函数新增 `private val ownsMcpManager: Boolean = true`，`PiSdk.kt` 在 `options.mcpManager != null` 时传 `ownsMcpManager = false`（与现有 `ownedApiRegistryLazy` 语义一致）；`close()` 仅在 `ownsMcpManager == true` 时关闭 MCP。

2. **`CliProcessPool` 并发隔离键（避免并行 CLI backend 串行阻塞）**
   - 现状：[CliProcessPool.kt](file:///f:/Github/KMP-Pi/pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/process/CliProcessPool.kt#L23-L27) 的 `ProcessKey(providerId, normalizedCwd, configFingerprint)` 在同目录同 provider 下复用同一个 `KeySlot` 并加 `slotMutex` 串行锁。当并发一写多读（共享 `SharedCwd`）且两条 lane 都使用同一 CLI backend（如 `codex-cli` 或 `claude-cli`）时，两条 lane 会被互相阻塞，且 `reusableIf` 会互相驱逐暖进程。
   - 改造：在 `ProcessKey` 增加 `val poolScope: String = ""`，由 `CliTurnRuntimeContext` / `CreateAgentSessionOptions` 可选传入 `cliPoolScope = laneId`；非循环场景默认空串，行为零变化。

3. **跨平台原子文件写入与删除能力（保障崩溃恢复不损 `state.json`）**
   - 现状：[PlatformIo.kt](file:///f:/Github/KMP-Pi/pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/platform/PlatformIo.kt#L21-L78) 的 `FileSystem` 仅有 `writeText` / `appendText`，无原子替换与删除方法。直接覆盖写 `state.json` 在进程异常退出时可能留下半截 JSON。
   - 改造：沿用 `PlatformIo.kt` 现有的可选能力接口模式（如 `PositionedFiles`），补充 `AtomicFileOps`（`atomicWriteText(path, content)`、`deleteIfExists(path)`）：JVM 使用 `Files.move(..., REPLACE_EXISTING, ATOMIC_MOVE)`（Windows 失败回退 `REPLACE_EXISTING`），Native 使用临时文件 + `rename`/`MoveFileExW`，JS/InMemory 使用内存替换。

4. **CLI 一级子命令分发**
   - 现状：[Main.kt](file:///f:/Github/KMP-Pi/pi-coding-agent/src/jvmMain/kotlin/dev/pi/coding/cli/Main.kt#L92-L100) 与 [CliArgs.kt](file:///f:/Github/KMP-Pi/pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/cli/CliArgs.kt#L305-L315) 仅分发 `auth`、`mcp`、`cli`。
   - 改造：增加 `loop` 分支转交 `LoopCli.kt` 处理，不污染常规单会话参数解析。

---

## 6. 工作区隔离与并发写兼容设计

### 6.1 四种工作区模式对照

| 模式 | 适用场景 | 写权限隔离机制 | 并发写安全 | 额外开销 |
| --- | --- | --- | --- | --- |
| `SharedCwd` | 串行环路，或并发中的唯一写者 | 无限制（沿用会话权限） | 仅限单写者 | 零 |
| `ReadOnly` | 并发 Reviewer / Monitor / Planner | 内置工具强制裁剪为 `read/grep/find/ls` + CLI `PLAN` + `onBeforeToolCall` 拦截写工具 | 安全（无写操作） | 零 |
| `PathGuard` | 共享目录但按目录切分职责（如 `docs/**` vs `src/**`） | `onBeforeToolCall` 校验 `write`/`edit` 目标路径必须匹配 `writableGlobs`；默认禁用 `bash`/`powershell` | 路径不相交时安全 | 极低 |
| `GitWorktree` | 多写并发（`feat_a` 自循环 + `feat_b` 自循环） | 独立工作树目录 + 独立 Git 分支 + 独立 `cwd` | 完全隔离 | 创建 worktree（秒级一次） |

### 6.2 一写多读（`SharedCwd` + `ReadOnly`）细节

- **只读双层强制**：
  1. 工具层：`RoleSpec` 生效为 `ReadOnly` 时，强制将内置工具收窄为 `["read", "grep", "find", "ls"]`，移除 `write`、`edit`、`bash`、`powershell`；CLI backend 强制设置 `CliPermissionPolicy.PLAN`。
  2. Hook 层：循环内置 `PiExtension.onBeforeToolCall`（[Extensions.kt](file:///f:/Github/KMP-Pi/pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/extensions/Extensions.kt#L186)）兜底拦截所有修改型工具调用（包括 MCP 写工具若被标记只读约束），返回 `BeforeToolCallResult(block = true, reason = ...)`。
- **读一致性提示**：只读 lane 注入系统提示说明当前工作树可能正被写者修改；若需稳定快照，可通过 `blackboard` 等待写者发出 `checkpoint` 事件或只读 `git diff HEAD`。

### 6.3 多写并发（`GitWorktree`）完整生命周期

1. **目录与分支命名**：
   - Worktree 目录：`<repoRoot>/.pi/worktrees/<runId>/<laneId>`（创建前检查 `.pi/` 是否在 `.gitignore`，未忽略则写入 `.git/info/exclude` 防止主仓库出现未跟踪污染）。
   - 分支名：`<branchPrefix>/<runId>/<laneId>`，基线为启动时解析冻结的 `baseCommitSha`。
2. **创建与恢复幂等性**：
   - 创建命令：`git worktree add -b <branch> <worktreePath> <baseCommitSha>`。
   - `resume` 时若目录已存在且 `git rev-parse --is-inside-work-tree` 指向同一分支，直接复用；若目录缺失但分支存在，使用 `git worktree add <worktreePath> <branch>` 重挂。
3. **每轮提交策略（`CommitEachStep`）**：
   - `Step` 结束后执行 `git status --porcelain`；若有改动则 `git add -A` 并提交 `pi-loop(<runId>/<laneId>): iter <N> - <summary>`（设置 `GIT_AUTHOR_NAME` / `GIT_COMMITTER_NAME` 兜底防止无全局 git user 配置报错）。
   - 未改动则不生成空提交。
4. **汇合与冲突处理**：
   - `KeepBranches`（默认）：循环结束后输出每条 lane 的分支名、提交数、变更文件统计，用户随时执行 `pi loop merge <runId>` 交互式逐条合入或人工审阅。
   - `IntegrateSequential`：在专用集成 worktree 中基于 `baseCommitSha` 创建 `pi-loop/<runId>/integration`，按完成顺序依次 `git merge --no-ff <laneBranch>`。若返回冲突退出码，立即 `git merge --abort` 保留原分支现场，发出 `LoopEvent.MergeConflict(laneId, branch, conflictedFiles)` 并把 run 置为 `PAUSED_CONFLICT`，绝不强制覆盖用户代码。
5. **Windows 清理兜底**：
   - 清理 worktree 前必须先关闭该 lane 绑定的 `AgentSession` 与该 `poolScope` 下的 CLI 子进程，释放目录句柄；随后执行 `git worktree remove <path>`（仅当分支已合入且工作树干净时允许自动清理），失败时记录可手动执行的 `git worktree prune` 提示而不吞异常。

---

## 7. 上下文交接、内置扩展工具与防失控机制

### 7.1 循环内置扩展（`LoopSessionExtension`）

每个由 `LoopOrchestrator` 驱动的 `AgentSession` 自动挂载一个轻量 `PiExtension`，注册 3 个强类型工具（遵循 `pi-schema`）：

1. **`loop_signal`**：
   - 参数：`status`（枚举：`CONTINUE | COMPLETE | HANDOFF | REVISE | APPROVED | BLOCKED`）、`summary`（必填，简洁说明本轮成果与遗留项）、`next_hint`（可选，给下一轮或下一角色的具体入口建议）、`artifacts`（可选，关键文件路径列表）。
   - 执行机制：工具本身将结构化结果写入当前 `StepContext`；在 `onAfterToolCall` 中返回 `AfterToolCallResult(terminate = true)`（复用 [PiSdk.kt](file:///f:/Github/KMP-Pi/pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/sdk/PiSdk.kt#L489-L504) 已有能力），使本轮会话立刻收口，避免模型继续多余对话。
   - 兜底策略：若模型未调 `loop_signal` 就自然结束（`StopReason.STOP`），编排器自动合成 `LoopSignal(status = CONTINUE, summary = boundedLastAssistantText)`，不中断循环。
2. **`board_post`**（启用黑板时注册）：
   - 参数：`topic`、`kind`（`NOTE | FINDING | REQUEST | DONE`）、`content`、`target_lane?`。
   - 写入 `.pi/loops/<runId>/blackboard.jsonl`，分配单调递增 `seq`。
3. **`board_read`**（启用黑板时注册）：
   - 参数：`since_seq`、`topic?`、`limit`（默认 20）。
   - 返回目标 lane 尚未读过的增量消息。

### 7.2 交接包（`HandoffPacket`）与有界裁剪

为防止新会话被超长历史撑爆，交接内容严格有界（默认 `handoffMaxChars = 16_000`）：

```kotlin
@Serializable
public data class HandoffPacket(
    val runId: String,
    val laneId: String,
    val fromStepId: String,
    val fromRoleId: String,
    val iteration: Int,
    val sourceSessionId: String,
    val sourceSessionFile: String?,
    val signal: LoopSignal,
    val gatePassed: Boolean? = null,
    val gateOutputTail: String? = null,
    val changedFiles: List<String> = emptyList(),
    val humanNotes: List<String> = emptyList(),
    val createdAtMs: Long,
)
```

渲染到下一轮新会话 prompt 时，采用结构化 XML 标签块（延续 [CliHandoffBuilder.kt](file:///f:/Github/KMP-Pi/pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/session/CliHandoffBuilder.kt#L15-L45) 的有界构造风格）：
- `<loop_goal>`：原始总目标与当前角色职责。
- `<loop_handoff>`：上一跳 `HandoffPacket`（摘要、`nextHint`、门控失败尾部日志、改动文件列表、来源 `sessionFile` 指针）。
- `<loop_blackboard>`：若启用黑板，仅附带自本 lane 上次 `boardCursor` 以来的最新若干条消息。
- `<human_notes>`：运行期通过 `pi loop inject` 注入的人工指令。

### 7.3 熔断器与死循环检测（`LoopGuardrails`）

每轮 `Step` 结束后按以下顺序判定，任一触发立即收口：

1. **硬预算熔断**：
   - `iteration >= maxIterations`、`totalSteps >= maxTotalSteps`、`elapsedMs >= maxDurationMs`。
   - 从 `AgentSession.getSessionStats()` 累加每轮增量 `tokens.total` 与 `cost`（处理 `ReuseRoleSession` 时按差值增量计费，避免重复累加），超过 `maxTotalTokens` 或 `maxTotalCostUsd` 立刻停机。
2. **错误熔断与退避**：
   - 识别 `StopReason.ERROR`、进程异常或工具级不可恢复失败，递增 `consecutiveErrors`；未达 `maxConsecutiveErrors` 时按 `RetryBackoffPolicy` 指数退避后重试下一轮，达到上限置为 `FAILED_ERROR_BUDGET`。
3. **无进展熔断（防原地打转）**：
   - 每轮结束后计算 `progressFingerprint`：
     - 写角色：`sha256(gitHead + "\n" + gitStatusPorcelain + "\n" + normalizedSignalSummary)`。
     - 只读角色：`sha256(normalizedSignalSummary + "\n" + latestBlackboardSeq)`。
   - 若连续 `noProgressLimit` 轮指纹完全一致且状态未变为 `COMPLETE`/`APPROVED`，触发 `STOPPED_NO_PROGRESS`。

---

## 8. 持久化、断点恢复与幂等性

### 8.1 磁盘目录布局（`<cwd>/.pi/loops/<runId>/`）

```text
.pi/loops/
  20261226-210209-a1b2c3/
    plan.json                  # 冻结后的完整 LoopPlan（恢复时校验版本与完整性）
    state.json                 # 原子更新的最新运行态快照与各 lane 游标
    events.jsonl               # append-only 编排事件流（供回放、status、审计）
    blackboard.jsonl           # append-only 并发通道共享消息箱
    handoffs/
      lane-a-0001-step-a.json
      lane-b-0001-step-b.json
```

### 8.2 确定性游标与恢复语义

由于 `LoopNode` 是静态树结构，每条通道的执行位置可以用紧凑的 `LaneCheckpoint` 精确表示：

```kotlin
@Serializable
public data class LoopRunState(
    val runId: String,
    val planHash: String,
    val status: LoopRunStatus,         // RUNNING | PAUSED | PAUSED_CONFLICT | COMPLETED | STOPPED | FAILED
    val stopReason: String? = null,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val totalSteps: Int = 0,
    val totalTokens: Long = 0L,
    val totalCostUsd: Double = 0.0,
    val lanes: Map<String, LaneState> = emptyMap(),
)

@Serializable
public data class LaneState(
    val laneId: String,
    val status: LaneStatus,            // PENDING | RUNNING | PAUSED | COMPLETED | FAILED | CANCELLED
    val activeFrames: List<ExecutionFrame> = emptyList(), // 节点路径栈（如 Repeat(iter=3) -> Sequence(idx=1)）
    val inFlightStepId: String? = null,
    val activeSessionFile: String? = null,
    val roleSessionFiles: Map<String, String> = emptyMap(),
    val roleRunCounts: Map<String, Int> = emptyMap(),
    val lastHandoffPath: String? = null,
    val blackboardCursor: Long = 0L,
    val consecutiveErrors: Int = 0,
    val consecutiveNoProgress: Int = 0,
    val lastProgressHash: String? = null,
    val worktreePath: String? = null,
    val worktreeBranch: String? = null,
    val pendingHumanNotes: List<String> = emptyList(),
)
```

**崩溃恢复（`pi loop resume <runId>`）规则**：

1. 读取 `plan.json` 与 `state.json`，验证 `planHash`；若存在 `GitWorktree`，验证并按需重新挂载工作树。
2. 对状态已为 `COMPLETED` 的 lane 直接跳过。
3. 对崩溃时停在 `inFlightStepId != null` 的 lane：
   - 默认 `RestartFreshStep`：将未落盘完成的半截 Step 视为未完成，基于 `lastHandoffPath` 开启新会话重跑该 Step（幂等、安全）。
   - 若配置 `ContinueExistingSession` 且 `activeSessionFile` 存在：重新打开该 `SessionManager` 发送续跑提示继续完成本轮。
4. 跨进程控制命令（`pi loop pause/stop/inject <runId>`）：通过写入 `.pi/loops/<runId>/control.jsonl`（带单调命令 ID）并由运行中的 `LoopOrchestrator` 定时轮询或通过本地通知消费，使纯 CLI 无守护进程场景也能从第二个终端暂停或注入指令。

---

## 9. 事件流、RPC 与 TUI 集成

### 9.1 统一事件流（`LoopEvent`）

所有模式（TEXT / JSONL / RPC / TUI）订阅同一套强类型事件：

```kotlin
@Serializable
public sealed interface LoopEvent {
    public val runId: String
    public val timestampMs: Long

    @Serializable data class RunStarted(override val runId: String, override val timestampMs: Long, val planName: String, val laneIds: List<String>) : LoopEvent
    @Serializable data class LaneStateChanged(override val runId: String, override val timestampMs: Long, val laneId: String, val status: LaneStatus) : LoopEvent
    @Serializable data class StepStarted(override val runId: String, override val timestampMs: Long, val laneId: String, val stepId: String, val roleId: String, val iteration: Int, val sessionId: String, val sessionFile: String?) : LoopEvent
    @Serializable data class StepSessionEvent(override val runId: String, override val timestampMs: Long, val laneId: String, val stepId: String, val eventJson: String) : LoopEvent
    @Serializable data class StepFinished(override val runId: String, override val timestampMs: Long, val laneId: String, val stepId: String, val roleId: String, val iteration: Int, val signal: LoopSignal, val gatePassed: Boolean?, val stepCostUsd: Double, val stepTokens: Long) : LoopEvent
    @Serializable data class BlackboardPosted(override val runId: String, override val timestampMs: Long, val seq: Long, val laneId: String, val topic: String) : LoopEvent
    @Serializable data class GuardrailTriggered(override val runId: String, override val timestampMs: Long, val laneId: String?, val kind: String, val message: String) : LoopEvent
    @Serializable data class MergeConflict(override val runId: String, override val timestampMs: Long, val laneId: String, val branch: String, val files: List<String>) : LoopEvent
    @Serializable data class RunFinished(override val runId: String, override val timestampMs: Long, val status: LoopRunStatus, val reason: String?, val totalSteps: Int, val totalTokens: Long, val totalCostUsd: Double) : LoopEvent
}
```

### 9.2 `RpcMode` 扩展协议

在 [RpcMode.kt](file:///f:/Github/KMP-Pi/pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/modes/RpcMode.kt) 保持现有单会话命令完全不变，新增循环控制命令族：

- `loop_start`：传入内联 `plan` JSON 或 `planPath`，返回 `{ runId, lanes }` 并持续推送带 `"type": "loop_*"` 的 JSONL 事件。
- `loop_state`：返回当前 `LoopRunState` 快照。
- `loop_pause` / `loop_resume` / `loop_stop`：可选 `laneId`，精确控制单条通道或全局。
- `loop_inject`：传入 `laneId` 与 `message`；通道运行中直接调用 `session.steer(message)`，空闲或暂停时写入 `pendingHumanNotes` 供下一轮注入。

### 9.3 `InteractiveMode` TUI 集成

复用 [InteractiveMode.kt](file:///f:/Github/KMP-Pi/pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/modes/interactive/InteractiveMode.kt#L155-L161) 现有的 Adaptive Split Workspace，不重构核心渲染器：

- **右侧 Inspector 增加 `Lanes` 区段**：展示每条 `laneId`、当前 `roleId`、第几轮、状态图标（运行/冷却/暂停/完成/冲突）、单通道与全局累计费用。
- **主对话区焦点切换**：默认跟随第一条活跃 lane；用户通过快捷键或 `/loop focus <laneId>` 切换查看任意并行通道的当前会话流，互不干扰。
- **交互斜杠命令**：
  - `/loop status`：查看各 lane 状态、worktree 分支和剩余预算。
  - `/loop pause [laneId]`、`/loop resume [laneId]`、`/loop stop [laneId]`。
  - 在输入框直接发消息时，默认向当前焦点 lane 执行 `inject`（运行中转 `steer`，轮间写入下轮 `humanNotes`）。

---

## 10. 测试策略与分阶段实施路线

### 10.1 测试与验证矩阵

1. **纯 `commonTest` 确定性单元测试（零外部 API 调用，覆盖 JVM / Android / Native / JS）**：
   - 使用 `FauxProvider` + `InMemoryFileSystem` + Fake `ProcessExecutor`。
   - 覆盖场景：
     - 单角色 `FreshEachRun` 自动开新会话并校验 `SessionHeader.parentSession` 链条完整。
     - `A -> B -> C` 串行环路、`Route` 条件打回、`ReuseRoleSession` 与 `RotateAfter` 轮换。
     - `Parallel` 双通道 `A 自循环 + B 自循环`、`JoinPolicy` 三种汇聚模式、`LoopBlackboard` 并发写入顺序一致性。
     - `LoopPlanValidator` 阻断并发 `SharedCwd` 写冲突、未知角色与无界死循环。
     - 预算熔断（迭代数、费用、Token）、连续错误退避、无进展指纹熔断。
     - 模拟中途取消/崩溃后 `resume` 从上一原子游标续跑，不重复执行已完成 Step。
2. **真实环境集成测试（`jvmTest`）**：
   - `GitWorktree` 真 git 仓并发多写测试：两条 lane 同时修改不同文件正常汇合；同时修改同一文件触发 `MergeConflict` 并保留双分支现场不丢代码。
   - `CliProcessPool` 并发 `poolScope` 测试：验证同一 CLI backend 在同一目录下两条 lane 并行不死锁、不互相驱逐暖进程。
   - `McpManager` 共享所有权测试：验证关闭单轮会话不会断开共享 MCP 连接。
   - `RpcMode` 与 `InteractiveMode`（`VirtualTerminal`）循环事件与控制命令端到端测试。

### 10.2 分阶段落地计划

| 阶段 | 交付内容 | 主要涉及文件 | 验收命令 |
| --- | --- | --- | --- |
| **Phase 1：基础改造与串行核心引擎** | `AgentSession.ownsMcpManager`、`AtomicFileOps`、`dev.pi.coding.loop` 核心模型、`LoopPlanValidator`、`LoopRuntimeHost`、`Step/Sequence/Repeat/Route`、`loop_signal` 工具、`LoopRunStore`、CLI `pi loop run --self/--ring/--file` | `AgentSession.kt`、`PiSdk.kt`、`PlatformIo*.kt`、`dev/pi/coding/loop/*`、`Main.kt` | `pitest -k LoopCore` |
| **Phase 2：并发通道、黑板与双工作区隔离** | `CliProcessPool` `poolScope`、`Parallel` 结构化并发、`LoopBlackboard` 工具、`ReadOnly`/`PathGuard`/`GitWorktree`、`pi loop run --parallel-self`、`pi loop merge` | `CliProcessPool.kt`、`CliTurnRunner.kt`、`dev/pi/coding/loop/WorkspaceManager.kt`、`Blackboard.kt` | `pitest -k LoopParallel` + `pitest -k LoopWorktree` |
| **Phase 3：断点续跑、角色卡与防空转** | `pi loop resume/status/list/pause/stop/inject`、跨进程 `control.jsonl`、`.pi/roles/*.md` 加载、`noProgressLimit`、JSON Schema 校验 | `dev/pi/coding/loop/LoopRecovery.kt`、`RoleLoader.kt`、`LoopCli.kt` | `pitest -k LoopRecovery` |
| **Phase 4：RPC 与 TUI 控制面集成** | `RpcMode` `loop_*` 命令与事件、`InteractiveMode` Inspector Lanes 面板与 `/loop` 斜杠命令 | `RpcMode.kt`、`InteractiveMode.kt`、`InteractiveComponents.kt` | `pitest tui` + `pitest all` |
