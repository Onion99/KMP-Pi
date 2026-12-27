# KMP-Pi 循环模式（Loop Mode）完整架构设计方案

- **文档版本**：v1.0
- **创建时间**：2026-12-26 20:57 (UTC+8)
- **适用仓库**：`F:\Github\KMP-Pi`
- **设计范围**：一步到位（单会话自循环 + 多角色串联/条件接力 + 嵌套阶段自循环 + 多轨并行自循环），以 **TUI（`InteractiveMode`）为首要交互面**，同时支持声明式配置文件（`.pi/loops/*.json`）与快捷命令启动，并无缝复用至 Headless CLI / JSON / RPC。

---

## 1. 设计目标与硬不变量

### 1.1 目标覆盖的四大循环形态

所有循环形态必须由**同一套正交领域模型**表达，禁止为某种形态写特判分支：

1. **单会话自循环（Fresh-session Self-Loop）**：单角色会话结束（自然完结、主动发出交接信号、或上下文/轮次达到阈值）后自动 `newSession()` 开启干净新会话，携紧凑交接上下文持续迭代，对抗长上下文腐烂（Context Rot）。
2. **多角色接力与条件路由（Role Pipeline / Ring Loop）**：如 `A -> B -> C -> A -> B`，支持不同角色使用不同模型（API / OAuth / `codex-cli` / `claude-cli` / `agy-cli` / 自定义 ACP）、独立系统提示词、独立工具权限，支持按执行结果或评审结论条件跳转（如 `Reviewer` 打回 `Coder`、通过进入 `Planner`）。
3. **嵌套阶段自循环（Nested Stage Self-Loop）**：外层 `A -> B -> A`，但进入 `A` 后连续自循环开启多个新会话直到阶段目标收敛，再交棒 `B` 自循环直至验证通过。
4. **多轨并行自循环（Multi-Lane Concurrent Self-Loop）**：如 `Lane 1 (角色 A 持续开新会话自循环)` 与 `Lane 2 (角色 B 持续开新会话自循环)` 并发推进，通过显式工作区隔离策略（单写多读 / Git Worktree）与持久化黑板信箱（Blackboard + Mailbox）安全协同。

### 1.2 硬不变量（Hard Invariants）

1. **单一状态所有权**：基础设施池归 `SharedLoopRuntime`，单会话历史归 `RoleSessionSlot`，循环进度与跳转归 `LoopOrchestrator`，绝不跨层互改内部状态。
2. **零破坏现有单会话路径**：不开启循环模式时，TUI、Print、JSON、RPC、`AgentSession` 的行为、性能与 JSONL v3 会话格式保持 100% 兼容。
3. **不污染全局设置**：循环内切换角色模型或推理深度时一律使用 `persist = false`，不覆写 `~/.pi/agent/settings.json`。
4. **默认写隔离**：编排器启动前静态校验工作区写权限；默认禁止两条并发 Lane 对同一 `cwd` 同时执行写操作。
5. **信任门禁（Fail-Closed）**：未通过 `ProjectTrustStore` 信任的项目目录，禁止加载项目级 `.pi/loops/*.json`、禁止自动执行 `verificationGate` Shell 命令、禁止隐式提升至 `yolo` 权限。
6. **所有权隔离**：关闭单个角色会话绝不能关闭共享的 `CliBackendRegistry`（含 `CliProcessPool`）或 `McpManager`。
7. **崩溃可续跑**：每次节点迁跃与交接均以原子写入落盘（`run-state.json`），进程中断后可通过 `/loop resume <runId>` 幂等续跑。

---

## 2. 总体分层架构与形态选型

### 2.1 三层循环职责边界

KMP-Pi 现有代码已经稳定实现 L1 与 L2，循环模式作为独立的 **L3 编排层**架在 `AgentSession` 之上，不侵入单会话核心：

| 层级 | 职责 | 现有 / 新增载体 |
| --- | --- | --- |
| **L1 · 单次 Prompt 工具循环** | LLM 调用工具 → 执行工具 → 回传结果 → 续写，直到无工具调用或 `terminate = true` | 已有：`pi-agent-core` 的 `AgentLoop.kt`、`pi-cli-backend` 的 `CliTurnRunner.kt` |
| **L2 · 单会话生命周期** | 管理单份 JSONL 会话、`prompt()`、自动 compaction、瞬态错误重试、`newSession()`、CLI 远端绑定 | 已有：`pi-coding-agent` 的 `AgentSession.kt`、`SessionManager.kt` |
| **L3 · 跨会话 / 多角色编排** | 管理 `LoopPlan`、多 Lane 并发协程、角色槽位池、会话轮换策略、交接信封、Blackboard/Mailbox、验真门禁、预算与停滞熔断、状态持久化 | **新增**：`pi-coding-agent` 内 `dev.pi.coding.loop.*`（后续如被外部 SDK 复用可零成本拆为 `:pi-loop`） |

### 2.2 架构形态决策

对比两种候选方案：

- **否决方案 A（单 `AgentSession` 原地换皮轮转）**：复用单个 `AgentSession`，每轮调用 `newSession()` 并动态修改 model/systemPrompt/tools。
  - **否决原因**：
    1. 现有 `AgentSession` 中 `customSystemPrompt`、`appendSystemPrompt`、`baseTools` 以及 `CliTurnRuntimeContext` 均为不可变构造参数，原地改写破坏并发与快照不变量。
    2. `AgentSession.sessionLock` 强制单 prompt 串行，无法运行「角色 A 自循环 + 角色 B 自循环」并行双轨。
    3. 混合会话策略（A 保留会话上下文，B 每次开新会话）在单实例上需反复 `switchSession()`，容易打乱 `SessionManagerCliBindingStore` 的远端绑定和 TUI 渲染缓存。
- **采用方案 B（`LoopOrchestrator` + `SharedLoopRuntime` + `Lane/StageGraph` + `RoleSessionSlot`）**：
  - 共享一份 `SharedLoopRuntime`（复用 `ModelRegistry`、`AuthManager`、`ApiRegistry`、`CliBackendRegistry/CliProcessPool`、`McpManager`、`SettingsManager`）。
  - 每个 `(laneId, roleId)` 独占一个 `RoleSessionSlot`，持有该角色的 `AgentSession` 实例并按 `SessionPolicy` 独立决定复用或 `newSession()`。
  - 顶层 `LoopOrchestrator` 并发驱动一条或多条 `LoopLane`，向 TUI / JSON / RPC 发出统一 `LoopEvent` 流。

### 2.3 系统总览图

```mermaid
flowchart TB
    subgraph Entry ["入口与配置层"]
        JsonPlan["声明式计划 (.pi/loops/*.json / ~/.pi/agent/loops/*.json)"]
        TuiCmd["TUI /loop 命令 & LoopLauncherModal & Ctrl+K"]
        CliCmd["CLI pi --loop / pi loop run|resume"]
    end

    Compiler["LoopPlanLoader & ShorthandCompiler & LoopPlanValidator"]
    JsonPlan & TuiCmd & CliCmd --> Compiler

    Compiler --> Orch["LoopOrchestrator (调度内核 / 预算 / 熔断 / 暂停接管)"]
    Orch --> Store["LoopStoreActor (单写者原子持久化 run-state.json / mailbox / handoffs)"]
    Orch --> Infra["SharedLoopRuntime (Borrowed ModelRegistry / Auth / CliProcessPool / MCP)"]
    Orch --> EventBus["LoopEventBus (SharedFlow / Subscriber)"]

    subgraph Lanes ["并发轨道执行池 (CoroutineScope)"]
        direction LR
        subgraph L1 ["Lane 1 (例: A -> B -> C -> A)"]
            R1["LaneRunner 1"] --> S1A["RoleSessionSlot(A)"]
            R1 --> S1B["RoleSessionSlot(B)"]
            R1 --> S1C["RoleSessionSlot(C)"]
            R1 --> G1["VerificationGate"]
        end
        subgraph L2 ["Lane 2 (例: 角色 D 独立自循环)"]
            R2["LaneRunner 2"] --> S2D["RoleSessionSlot(D)"]
            R2 --> WT2["WorkspaceManager (ReadOnly / GitWorktree)"]
        end
    end

    Orch --> L1 & L2
    S1A & S1B & S1C & S2D -.->|共享热进程与鉴权| Infra
    R1 & R2 <-->|结构化 Handoff & Mailbox| Store

    subgraph Surfaces ["消费控制面"]
        TUI["InteractiveMode (LoopStrip + Inspector LOOP + 视角切换 + 人工插话)"]
        JSON["Print/JSON Mode (NDJSON LoopEvent 流)"]
        RPC["RpcMode (loop_start / pause / resume / steer / stop)"]
    end

    EventBus --> TUI & JSON & RPC
```

### 2.4 模块与源码目录规划

全部编排核心置于 `pi-coding-agent/src/commonMain`（纯 KMP，可直接在 `commonTest` + `InMemoryFileSystem` + `FauxProvider` 下做确定性多轨并发测试）：

```text
pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/loop/
├── LoopTypes.kt                 # LoopPlan, RoleSpec, SessionPolicy, StageNode, TransitionRule, LoopBudget
├── LoopRuntimeTypes.kt          # HandoffPacket, GateResult, LoopRunState, LaneRuntimeState, LoopEvent
├── LoopPlanValidator.kt         # 静态图校验、写冲突校验、安全策略校验
├── LoopPlanLoader.kt            # .pi/loops/*.json 与全局目录加载、模板发现、内置预设
├── LoopShorthandCompiler.kt     # /loop self|ring|parallel 快捷语法编译到 LoopPlan
├── SharedLoopRuntime.kt         # 共享 ModelRegistry / Auth / CliBackendRegistry / MCP 生命周期容器
├── LoopStore.kt                 # 单写者互斥持久化：run-state.json、handoffs、blackboard、mailbox
├── WorkspaceIsolationManager.kt # SHARED_CWD / READ_ONLY / GIT_WORKTREE 分配、diff 哈希、清理
├── LoopHandoffTool.kt           # 内置 loop_handoff 工具（terminate=true）与双通道提取器
├── LoopPromptComposer.kt        # 新会话首条 prompt 组装（模板变量 + Handoff + Mailbox + 预算裁剪）
├── VerificationGateRunner.kt    # 确定性 Shell 门禁执行器（超时 + 尾截断）
├── RoleSessionSlot.kt           # 单 (laneId, roleId) 的 AgentSession 封装、rollover 判定、事件转发
├── LoopOrchestrator.kt          # 核心编排引擎：启动、多 Lane 调度、暂停/恢复、插话、熔断、续跑
└── LoopPresets.kt               # 内置开箱即用预设（self-loop / plan-code-review / coder-plus-reviewer）

pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/modes/interactive/
├── LoopTuiController.kt         # TUI 循环控制器：focusedLaneId、视角切换、审批弹窗路由、热键处理
├── LoopTuiComponents.kt         # LoopStripComponent、HandoffBannerComponent、LoopBoundaryComponent
└── LoopTuiModals.kt             # LoopLauncherModal、LoopDashboardModal
```

---

## 3. 统一领域模型与 Kotlin 类型规范

### 3.1 声明式编排模型（`LoopTypes.kt`）

```kotlin
package dev.pi.coding.loop

import dev.pi.ai.model.ThinkingLevel
import dev.pi.cli.config.CliPermissionPolicy
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

public const val CURRENT_LOOP_SCHEMA_VERSION: Int = 1

@Serializable
public enum class WorkspaceAccess {
	@SerialName("read-write") READ_WRITE,
	@SerialName("read-only") READ_ONLY,
}

/**
 * 纯声明式角色规格，不持有任何运行态。
 * 同一个 RoleSpec 可被多条 Lane 或多个 StageNode 引用，每个 (laneId, roleId) 各自实例化独立 RoleSessionSlot。
 */
@Serializable
public data class RoleSpec(
	val id: String,
	val name: String = id,
	val description: String = "",
	val provider: String? = null,
	val modelSpec: String? = null,              // 例: "anthropic/claude-sonnet-4-6" 或 "codex-cli/default"
	val cliBackend: String? = null,             // 例: "codex" / "claude" / "agy"
	val thinkingLevel: ThinkingLevel? = null,
	val systemPrompt: String? = null,           // 替换默认 system prompt（可选）
	val appendSystemPrompt: List<String> = emptyList(),
	val tools: List<String>? = null,            // null 表示按 workspaceAccess 推导默认工具集
	val noTools: Boolean = false,
	val enableMcp: Boolean = true,
	val cliPermission: CliPermissionPolicy? = null,
	val workspaceAccess: WorkspaceAccess = WorkspaceAccess.READ_WRITE,
	val includeContextFiles: Boolean = true,
	val includeSkills: Boolean = true,
)

/**
 * 决定角色槽位何时调用 newSession() 开启干净新会话。
 */
@Serializable
public sealed interface SessionPolicy {
	/** 每次进入该节点/每轮迭代都强制开启新会话（最稳妥的抗 Context Rot 策略）。 */
	@Serializable
	@SerialName("fresh_every_iteration")
	public data object FreshEveryIteration : SessionPolicy

	/** 复用当前角色会话，直到命中任一阈值或主动请求 rollover 才开启新会话。 */
	@Serializable
	@SerialName("reuse_until_rollover")
	public data class ReuseUntilRollover(
		val maxIterationsPerSession: Int? = null,
		val maxContextRatio: Double? = 0.65,
		val rolloverOnHandoff: Boolean = true,
		val rolloverOnRoleSwitch: Boolean = false,
	) : SessionPolicy

	/** 始终复用该角色的同一会话，仅依赖 AgentSession 内置 compaction。 */
	@Serializable
	@SerialName("reuse_continuous")
	public data object ReuseContinuous : SessionPolicy
}

/**
 * 决定新会话启动时如何构造上下文输入。
 */
@Serializable
public enum class HandoffInputMode {
	/** 仅注入 Goal + 上轮 HandoffPacket + 未读 Mailbox + 黑板路径（推荐默认）。 */
	@SerialName("blackboard_and_packet") BLACKBOARD_AND_PACKET,
	/** 仅注入 Goal + 角色模板，完全依赖磁盘文件作为状态源。 */
	@SerialName("disk_only") DISK_ONLY,
	/** 在 BLACKBOARD_AND_PACKET 基础上附带最近 N 条裁剪摘要。 */
	@SerialName("packet_with_recent_tail") PACKET_WITH_RECENT_TAIL,
}

@Serializable
public data class VerificationGate(
	val name: String,
	val command: String,
	val timeoutMs: Long = 120_000L,
	val maxOutputChars: Int = 8_000,
	val runInLaneCwd: Boolean = true,
)

@Serializable
public sealed interface OutcomeMatcher {
	@Serializable @SerialName("always")
	public data object Always : OutcomeMatcher

	@Serializable @SerialName("signal_done")
	public data object OnSignalDone : OutcomeMatcher

	@Serializable @SerialName("signal_blocked")
	public data object OnSignalBlocked : OutcomeMatcher

	@Serializable @SerialName("route_tag")
	public data class OnRouteTag(val tag: String) : OutcomeMatcher

	@Serializable @SerialName("gate_pass")
	public data object OnGatePass : OutcomeMatcher

	@Serializable @SerialName("gate_fail")
	public data object OnGateFail : OutcomeMatcher

	@Serializable @SerialName("error")
	public data object OnError : OutcomeMatcher

	/** 节点内连续执行达到 count 轮后命中，用于限制单阶段自循环次数上限。 */
	@Serializable @SerialName("node_streak_reached")
	public data class OnNodeStreakReached(val count: Int) : OutcomeMatcher
}

@Serializable
public sealed interface TransitionTarget {
	@Serializable @SerialName("self")
	public data object Self : TransitionTarget

	@Serializable @SerialName("goto")
	public data class GotoNode(val nodeId: String) : TransitionTarget

	@Serializable @SerialName("stop_lane")
	public data class StopLane(val reason: String = "completed") : TransitionTarget

	@Serializable @SerialName("stop_all")
	public data class StopAll(val reason: String = "completed") : TransitionTarget
}

@Serializable
public data class TransitionRule(
	val whenOutcome: OutcomeMatcher,
	val target: TransitionTarget,
	val startFreshSession: Boolean? = null,     // 非空时覆盖目标节点默认的 SessionPolicy 判定
	val postToMailbox: List<String> = emptyList(), // 跳转时顺带把本轮 Handoff 投递给指定目标 Lane 或 Role
)

@Serializable
public data class StageNode(
	val id: String,
	val roleId: String,
	val promptTemplate: String,
	val sessionPolicy: SessionPolicy = SessionPolicy.FreshEveryIteration,
	val handoffInputMode: HandoffInputMode = HandoffInputMode.BLACKBOARD_AND_PACKET,
	val consumeMailbox: Boolean = true,
	val verificationGate: VerificationGate? = null,
	val transitions: List<TransitionRule>,
	val cooldownMs: Long? = null,
)

@Serializable
public sealed interface WorkspaceStrategy {
	/** 直接在主工作目录运行（同时间全计划只允许至多一条写 Lane 使用）。 */
	@Serializable @SerialName("shared_cwd")
	public data object SharedCwd : WorkspaceStrategy

	/** 只读挂载主工作目录；强制所有角色工具白名单为只读子集，报告仅写 .pi/loops/.runs/<runId>/。 */
	@Serializable @SerialName("read_only_cwd")
	public data object ReadOnlyCwd : WorkspaceStrategy

	/** 自动创建独立 git worktree 供本 Lane 独占读写。 */
	@Serializable @SerialName("git_worktree")
	public data class GitWorktree(
		val baseRef: String = "HEAD",
		val branchPrefix: String = "pi-loop",
		val cleanupOnSuccess: Boolean = false,  // 默认保留分支供人工审查/合入，不静默删工作成果
	) : WorkspaceStrategy
}

@Serializable
public data class LoopLane(
	val id: String,
	val name: String = id,
	val entryNodeId: String,
	val nodes: Map<String, StageNode>,
	val workspace: WorkspaceStrategy = WorkspaceStrategy.SharedCwd,
	val maxIterations: Int? = null,
	val startDelayMs: Long = 0L,
)

@Serializable
public data class StagnationPolicy(
	val enabled: Boolean = true,
	val maxUnchangedIterations: Int = 3,        // 连续 N 轮无工作区变更且摘要重复则触发熔断
	val action: StagnationAction = StagnationAction.PAUSE,
)

@Serializable
public enum class StagnationAction {
	@SerialName("pause") PAUSE,                 // TUI 下默认暂停等待人工介入
	@SerialName("stop_lane") STOP_LANE,
	@SerialName("stop_all") STOP_ALL,
}

@Serializable
public data class LoopBudget(
	val maxTotalIterations: Int = 50,
	val maxDurationMs: Long = 4L * 60L * 60L * 1000L, // 默认 4 小时护栏
	val maxCostUsd: Double? = null,
	val maxConsecutiveErrors: Int = 3,
	val defaultCooldownMs: Long = 1_500L,
	val stagnation: StagnationPolicy = StagnationPolicy(),
)

@Serializable
public data class LoopPlan(
	val schemaVersion: Int = CURRENT_LOOP_SCHEMA_VERSION,
	val id: String,
	val name: String = id,
	val description: String = "",
	val goal: String = "",
	val roles: Map<String, RoleSpec>,
	val lanes: List<LoopLane>,
	val budget: LoopBudget = LoopBudget(),
)
```

### 3.2 运行态、交接包与事件协议（`LoopRuntimeTypes.kt`）

```kotlin
package dev.pi.coding.loop

import dev.pi.coding.runtime.AgentSessionEvent
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
public enum class HandoffStatus {
	@SerialName("continue") CONTINUE,           // 正常交棒下一轮/下一节点
	@SerialName("rollover") ROLLOVER,           // 主动请求下轮开新会话
	@SerialName("done") DONE,                   // 宣布任务/阶段目标已完成
	@SerialName("blocked") BLOCKED,             // 遇阻，需人工介入或转其他角色
}

@Serializable
public data class HandoffPacket(
	val status: HandoffStatus = HandoffStatus.CONTINUE,
	val routeTag: String? = null,               // 例: "approve" / "reject" / "stage_done"
	val summary: String,                        // 本轮做了什么、当前结论（限长 4000 chars）
	val nextHint: String? = null,               // 给下一轮或下一角色的具体建议
	val artifacts: List<String> = emptyList(),  // 关键产出文件路径
	val sourceChannel: String = "settled",      // "tool" | "file" | "fence" | "settled"
)

@Serializable
public data class GateResult(
	val gateName: String,
	val command: String,
	val passed: Boolean,
	val exitCode: Int?,
	val timedOut: Boolean = false,
	val durationMs: Long,
	val outputTail: String,
)

@Serializable
public data class MailboxMessage(
	val seq: Long,
	val timestampMs: Long,
	val fromLaneId: String,
	val fromRoleId: String,
	val toTarget: String,                       // laneId 或 roleId 或 "*"
	val iteration: Int,
	val routeTag: String? = null,
	val summary: String,
	val artifacts: List<String> = emptyList(),
)

@Serializable
public enum class LaneStatus {
	@SerialName("pending") PENDING,
	@SerialName("running") RUNNING,
	@SerialName("paused") PAUSED,
	@SerialName("completed") COMPLETED,
	@SerialName("failed") FAILED,
	@SerialName("stopped") STOPPED,
}

@Serializable
public data class SlotSnapshot(
	val roleId: String,
	val sessionFile: String? = null,
	val sessionId: String? = null,
	val iterationsInCurrentSession: Int = 0,
	val totalSessionsCreated: Int = 0,
)

@Serializable
public data class LaneRuntimeState(
	val laneId: String,
	val status: LaneStatus = LaneStatus.PENDING,
	val currentNodeId: String,
	val iteration: Int = 0,
	val nodeStreak: Int = 0,                    // 在当前节点连续执行的轮数
	val consecutiveErrors: Int = 0,
	val unchangedStreak: Int = 0,
	val lastWorkspaceFingerprint: String? = null,
	val lastSummaryHash: String? = null,
	val resolvedCwd: String,
	val worktreeBranch: String? = null,
	val forceFreshNext: Boolean = false,
	val mailboxCursorSeq: Long = 0L,
	val lastHandoff: HandoffPacket? = null,
	val lastGateResult: GateResult? = null,
	val slots: Map<String, SlotSnapshot> = emptyMap(),
	val stopReason: String? = null,
	val totalCostUsd: Double = 0.0,
	val totalTokens: Long = 0L,
)

@Serializable
public data class LoopRunState(
	val runId: String,
	val planId: String,
	val planName: String,
	val goal: String,
	val rootCwd: String,
	val createdAtMs: Long,
	val updatedAtMs: Long,
	val status: LaneStatus = LaneStatus.PENDING,
	val totalIterations: Int = 0,
	val totalCostUsd: Double = 0.0,
	val totalTokens: Long = 0L,
	val lanes: Map<String, LaneRuntimeState>,
	val stopReason: String? = null,
)

/**
 * 统一事件协议：TUI、JSON 输出模式、RPC 模式共享同一事件流。
 */
public sealed interface LoopEvent {
	public val runId: String
	public val timestampMs: Long

	public data class LoopStarted(
		override val runId: String,
		val plan: LoopPlan,
		override val timestampMs: Long,
	) : LoopEvent

	public data class LaneStateChanged(
		override val runId: String,
		val laneId: String,
		val status: LaneStatus,
		val reason: String? = null,
		override val timestampMs: Long,
	) : LoopEvent

	public data class SessionOpened(
		override val runId: String,
		val laneId: String,
		val nodeId: String,
		val roleId: String,
		val iteration: Int,
		val sessionId: String,
		val sessionFile: String?,
		val parentSessionFile: String?,
		val isFresh: Boolean,
		override val timestampMs: Long,
	) : LoopEvent

	public data class IterationStarted(
		override val runId: String,
		val laneId: String,
		val nodeId: String,
		val roleId: String,
		val iteration: Int,
		val handoffSummary: String?,
		override val timestampMs: Long,
	) : LoopEvent

	public data class AgentEventForwarded(
		override val runId: String,
		val laneId: String,
		val nodeId: String,
		val roleId: String,
		val iteration: Int,
		val sessionEvent: AgentSessionEvent,
		override val timestampMs: Long,
	) : LoopEvent

	public data class GateEvaluated(
		override val runId: String,
		val laneId: String,
		val nodeId: String,
		val iteration: Int,
		val result: GateResult,
		override val timestampMs: Long,
	) : LoopEvent

	public data class TransitionTaken(
		override val runId: String,
		val laneId: String,
		val fromNodeId: String,
		val toTarget: TransitionTarget,
		val iteration: Int,
		val handoff: HandoffPacket,
		override val timestampMs: Long,
	) : LoopEvent

	public data class CircuitBroken(
		override val runId: String,
		val laneId: String?,
		val kind: String,                           // "budget_iterations" | "budget_cost" | "budget_time" | "stagnation" | "consecutive_errors"
		val detail: String,
		val action: StagnationAction,
		override val timestampMs: Long,
	) : LoopEvent

	public data class LoopFinished(
		override val runId: String,
		val finalState: LoopRunState,
		override val timestampMs: Long,
	) : LoopEvent
}
```

### 3.3 静态校验器（`LoopPlanValidator`）

在启动任何 `AgentSession` 或创建任何目录前，`LoopPlanValidator.validate(plan, context)` 必须拦截全部非法配置，返回结构化错误列表：

1. **图完整性**：`lanes` 非空；`lane.id` 唯一；`entryNodeId` 必须存在于 `lane.nodes`；每个 `StageNode.roleId` 必须存在于 `plan.roles`；所有 `GotoNode(nodeId)` 目标存在；每个节点至少有一条兜底转移规则（否则自动警告或拒绝）。
2. **并行写冲突防护**：统计所有 `workspace == WorkspaceStrategy.SharedCwd` 且包含至少一个 `WorkspaceAccess.READ_WRITE` 角色的 Lane。若数量 `> 1`，直接校验失败，并给出明确修复建议（将其中一条改为 `read_only_cwd` 或将写 Lane 改为 `git_worktree`）。
3. **只读角色工具收口**：当 `lane.workspace == ReadOnlyCwd` 或 `role.workspaceAccess == READ_ONLY` 时，禁止配置写工具（`edit` / `write` / `bash` / `powershell`），若 `tools == null` 则自动收窄为 `["read", "grep", "find", "ls"]` 且 CLI 后端权限强制降为 `CliPermissionPolicy.PLAN`。
4. **信任边界校验**：若 `!projectTrusted`，拒绝执行来自项目 `.pi/loops/*.json` 的任意 `verificationGate` 命令，并阻断未确认的 `CliPermissionPolicy.YOLO`。
5. **预算护栏校验**：`maxTotalIterations >= 1`，`maxDurationMs >= 10_000L`，`maxConsecutiveErrors >= 1`，防止无护栏死循环。

---

## 4. 四大循环形态的配置映射与快捷语法

### 4.1 场景 1：新会话结束自动开启新会话（单角色自循环）

```json
{
	"schemaVersion": 1,
	"id": "self-loop",
	"name": "Fresh-Session Self Loop",
	"goal": "逐项完成 TODO.md 中未勾选的任务并保持全部测试通过",
	"roles": {
		"worker": {
			"id": "worker",
			"name": "Worker",
			"modelSpec": "codex-cli/default",
			"thinkingLevel": "high",
			"appendSystemPrompt": [
				"每轮只专注完成一个最小可验证任务。完成后更新 TODO.md 并调用 loop_handoff 汇总进展；若全部完成将 status 设为 done。"
			]
		}
	},
	"lanes": [
		{
			"id": "main",
			"entryNodeId": "work",
			"nodes": {
				"work": {
					"id": "work",
					"roleId": "worker",
					"promptTemplate": "目标: {{goal}}\n上轮交接: {{prev.summary}}\n门禁反馈: {{gate.output}}\n请推进下一项任务。",
					"sessionPolicy": { "type": "fresh_every_iteration" },
					"verificationGate": {
						"name": "unit-tests",
						"command": "./gradlew :pi-coding-agent:jvmTest"
					},
					"transitions": [
						{ "whenOutcome": { "type": "gate_fail" }, "target": { "type": "self" } },
						{ "whenOutcome": { "type": "signal_done" }, "target": { "type": "stop_all", "reason": "all_tasks_done" } },
						{ "whenOutcome": { "type": "always" }, "target": { "type": "self" } }
					]
				}
			}
		}
	],
	"budget": { "maxTotalIterations": 30, "maxDurationMs": 7200000 }
}
```

### 4.2 场景 2：角色 `A -> B -> C -> A -> B` 接力循环（含打回路由与混合会话策略）

例如 `Planner (A) -> Coder (B) -> Reviewer (C)`：
- `A` 每次开新会话拆下一个子任务；
- `B` 采用 `reuse_until_rollover`（打回修 Bug 时保留自己的上下文，直到 `C` 通过或超过 65% 上下文才换新会话）；
- `C` 使用只读工具集、每次强制开新会话独立审视 `git diff`（避免带入实现偏见），输出 `routeTag = "reject"` 时直接回 `B`，输出 `routeTag = "approve"` 时回 `A` 并强制 `B` 下次开新会话。

```json
{
	"schemaVersion": 1,
	"id": "plan-code-review",
	"name": "Planner -> Coder -> Reviewer Ring",
	"goal": "按 docs/roadmap.md 迭代实现模块并保证零回归",
	"roles": {
		"planner": {
			"id": "planner",
			"modelSpec": "anthropic/claude-opus-4-6",
			"thinkingLevel": "high",
			"workspaceAccess": "read-only"
		},
		"coder": {
			"id": "coder",
			"modelSpec": "codex-cli/default",
			"thinkingLevel": "high",
			"workspaceAccess": "read-write"
		},
		"reviewer": {
			"id": "reviewer",
			"modelSpec": "google/gemini-2.5-pro",
			"thinkingLevel": "high",
			"workspaceAccess": "read-only",
			"tools": ["read", "grep", "find", "ls"]
		}
	},
	"lanes": [
		{
			"id": "relay",
			"entryNodeId": "plan",
			"nodes": {
				"plan": {
					"id": "plan",
					"roleId": "planner",
					"promptTemplate": "目标: {{goal}}\n上轮结论: {{prev.summary}}\n请拆解下一个可验证工作单元写入 .pi/loops/current-task.md。",
					"sessionPolicy": { "type": "fresh_every_iteration" },
					"transitions": [
						{ "whenOutcome": { "type": "signal_done" }, "target": { "type": "stop_all", "reason": "roadmap_complete" } },
						{ "whenOutcome": { "type": "always" }, "target": { "type": "goto", "nodeId": "code" }, "startFreshSession": true }
					]
				},
				"code": {
					"id": "code",
					"roleId": "coder",
					"promptTemplate": "按交接实现或修复:\n{{prev.summary}}\n提示: {{prev.nextHint}}\n测试反馈: {{gate.output}}",
					"sessionPolicy": { "type": "reuse_until_rollover", "maxIterationsPerSession": 4, "maxContextRatio": 0.65 },
					"verificationGate": { "name": "test", "command": "./gradlew jvmTest" },
					"transitions": [
						{ "whenOutcome": { "type": "gate_fail" }, "target": { "type": "self" } },
						{ "whenOutcome": { "type": "always" }, "target": { "type": "goto", "nodeId": "review" } }
					]
				},
				"review": {
					"id": "review",
					"roleId": "reviewer",
					"promptTemplate": "独立审查最近改动与测试结果。\n通过请返回 routeTag=approve；发现缺陷返回 routeTag=reject 并列出具体文件与行号。",
					"sessionPolicy": { "type": "fresh_every_iteration" },
					"transitions": [
						{ "whenOutcome": { "type": "route_tag", "tag": "reject" }, "target": { "type": "goto", "nodeId": "code" } },
						{ "whenOutcome": { "type": "route_tag", "tag": "approve" }, "target": { "type": "goto", "nodeId": "plan" }, "startFreshSession": true },
						{ "whenOutcome": { "type": "always" }, "target": { "type": "goto", "nodeId": "plan" } }
					]
				}
			}
		}
	]
}
```

### 4.3 场景 3：嵌套阶段自循环（`A 自循环直到收口 -> B 自循环直到通过 -> 回 A`）

只需在 `StageNode` 的 `transitions` 里组合 `OnRouteTag("stage_done")` + `OnNodeStreakReached(k)` + `Self`：
- `stage_a`：`[OnRouteTag("stage_done") -> GotoNode("stage_b"), OnNodeStreakReached(5) -> GotoNode("stage_b"), Always -> Self]`
- `stage_b`：`[OnRouteTag("stage_done") -> GotoNode("stage_a"), OnNodeStreakReached(4) -> GotoNode("stage_a"), Always -> Self]`
- 两个阶段均配置 `FreshEveryIteration`，每次自循环都开全新会话，阶段内连跑多轮新会话后再交棒另一角色。

### 4.4 场景 4：角色 A 自循环 + 角色 B 自循环（双轨并行）

支持两种隔离形态，按是否需要双方都写代码选择：

- **形态 4a · 单写 + 只读并发自循环（推荐默认）**：
  - `Lane 1 (builder)`：`workspace = SharedCwd`，`builder -> builder` 持续开发与提交；每轮消费来自 `auditor` 的 Mailbox 缺陷单。
  - `Lane 2 (auditor)`：`workspace = ReadOnlyCwd`，`auditor -> auditor` 持续审计新变更 / 写测试建议 / 巡检性能，每次 `transitions` 带 `postToMailbox = ["builder"]` 把发现投递到共享信箱。
- **形态 4b · 双 Git Worktree 真并行自循环**：
  - `Lane 1 (feat_a)`：`workspace = GitWorktree(branchPrefix = "pi-loop/feat-a")`，独占目录 1 自循环；
  - `Lane 2 (feat_b)`：`workspace = GitWorktree(branchPrefix = "pi-loop/feat-b")`，独占目录 2 自循环；
  - 两轨各自跑独立构建测试，互不争抢文件锁或 Git 索引，完成后各留独立分支（或再启串行 Integrator 合并）。

```json
{
	"schemaVersion": 1,
	"id": "dual-self-loop",
	"name": "Builder Self-Loop + Auditor Self-Loop",
	"goal": "持续推进特性开发并同步开展独立代码与安全巡检",
	"roles": {
		"builder": {
			"id": "builder",
			"modelSpec": "codex-cli/default",
			"workspaceAccess": "read-write"
		},
		"auditor": {
			"id": "auditor",
			"modelSpec": "claude-cli/default",
			"workspaceAccess": "read-only",
			"tools": ["read", "grep", "find", "ls"]
		}
	},
	"lanes": [
		{
			"id": "builder-lane",
			"entryNodeId": "build",
			"workspace": { "type": "shared_cwd" },
			"nodes": {
				"build": {
					"id": "build",
					"roleId": "builder",
					"promptTemplate": "目标: {{goal}}\n收到审查意见:\n{{mailbox}}\n上轮交接: {{prev.summary}}\n优先修复高优先级审查缺陷，再推进下一特性。",
					"sessionPolicy": { "type": "fresh_every_iteration" },
					"transitions": [
						{ "whenOutcome": { "type": "signal_done" }, "target": { "type": "stop_all" } },
						{ "whenOutcome": { "type": "always" }, "target": { "type": "self" }, "postToMailbox": ["auditor-lane"] }
					]
				}
			}
		},
		{
			"id": "auditor-lane",
			"entryNodeId": "audit",
			"workspace": { "type": "read_only_cwd" },
			"startDelayMs": 15000,
			"nodes": {
				"audit": {
					"id": "audit",
					"roleId": "auditor",
					"promptTemplate": "检查最新变更和 builder 汇报:\n{{mailbox}}\n找出边界缺陷、安全隐患或缺失测试，输出结构化修复建议。",
					"sessionPolicy": { "type": "fresh_every_iteration" },
					"cooldownMs": 10000,
					"transitions": [
						{ "whenOutcome": { "type": "always" }, "target": { "type": "self" }, "postToMailbox": ["builder-lane"] }
					]
				}
			}
		}
	]
}
```

### 4.5 快捷命令行语法糖（`LoopShorthandCompiler`）

用户无需每次手写 JSON，TUI `/loop` 与 CLI 均可直接启动并编译为标准 `LoopPlan`（同时支持 `/loop export <file.json>` 导出微调）：

| 快捷命令 | 编译后的拓扑 |
| --- | --- |
| `/loop self [--max 20] [--gate "<cmd>"] <goal>` | 1 Lane，当前模型自循环，每轮 `FreshEveryIteration` |
| `/loop ring planner:opus,coder:codex,reviewer:gemini <goal>` | 1 Lane，`A -> B -> C -> A` 环形接力（可附加 `:fresh` / `:reuse` / `:ro` 后缀） |
| `/loop parallel coder:codex:rw + reviewer:claude:ro <goal>` | 2 条并发 Lane，各自 `FreshEveryIteration` 自循环并通过 Mailbox 双向通信 |
| `/loop worktree a:codex + b:claude <goal>` | 2 条并发 `GitWorktree` Lane，各自独立分支自循环 |
| `/loop run <preset-or-file.json> [goal]` | 加载 `.pi/loops/<name>.json`、`~/.pi/agent/loops/<name>.json` 或内置预设 |

---

## 5. 核心运行时机制

### 5.1 单 Lane 状态机

```mermaid
stateDiagram-v2
    [*] --> InitWorkspace
    InitWorkspace --> WaitIfPaused
    WaitIfPaused --> BudgetCheck : Running
    BudgetCheck --> Stopped : BudgetExceeded
    BudgetCheck --> ResolveSession : WithinBudget

    ResolveSession --> OpenNewSession : FreshPolicy / Rollover / FirstVisit
    ResolveSession --> ReuseSession : ReusePolicy
    OpenNewSession --> ComposePrompt
    ReuseSession --> ComposePrompt

    ComposePrompt --> RunPrompt
    RunPrompt --> ExtractHandoff : Settled / Terminated
    RunPrompt --> ErrorRecovery : Error / Exception

    ErrorRecovery --> Cooldown : UnderErrorLimit
    ErrorRecovery --> CircuitBreak : ConsecutiveErrorLimit

    ExtractHandoff --> RunGate : GateConfigured
    ExtractHandoff --> StagnationCheck : NoGate
    RunGate --> StagnationCheck

    StagnationCheck --> CircuitBreak : StagnationTriggered
    StagnationCheck --> MatchTransition : ProgressDetected

    MatchTransition --> PersistAndPostMailbox
    PersistAndPostMailbox --> Completed : StopLane / StopAll
    PersistAndPostMailbox --> Cooldown : Self / GotoNode
    Cooldown --> WaitIfPaused

    CircuitBreak --> WaitIfPaused : Action=PAUSE
    CircuitBreak --> Stopped : Action=STOP
    Completed --> [*]
    Stopped --> [*]
```

### 5.2 `SharedLoopRuntime` 与 Borrowed Resource 所有权修复（关键工程切口）

检查现有代码发现一个**必须前置修复的真实生命周期陷阱**：
- `AgentSession.close()`（[AgentSession.kt](file:///F:/Github/KMP-Pi/pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/runtime/AgentSession.kt#L1868-L1877)）会无条件执行 `agent.close()` 与 `mcpManager?.closeAll()`。
- `agent.close()`（[Agent.kt](file:///F:/Github/KMP-Pi/pi-agent-core/src/commonMain/kotlin/dev/pi/agent/Agent.kt#L332-L334)）会调用 `RoutingAgentTurnRunner.close()` → `CliTurnRunner.close()`（[CliTurnRunner.kt](file:///F:/Github/KMP-Pi/pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/session/CliTurnRunner.kt#L246-L248)）→ `registry.closeAll()`。
- 如果多个 `RoleSessionSlot` 共享同一个 `CliBackendRegistry` 或 `McpManager`，关闭其中一个角色会话会直接杀死所有其他活跃角色的 CLI 热进程与 MCP 连接！

**修复方案**：
1. 在 `CreateAgentSessionOptions`（[PiSdk.kt](file:///F:/Github/KMP-Pi/pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/sdk/PiSdk.kt#L68-L110)）中增加所有权控制（默认自动推导，保持向后兼容）：
   - `val ownsCliBackendRegistry: Boolean = (cliBackendRegistry == null)`
   - `val ownsMcpManager: Boolean = (mcpManager == null)`
2. 在 `CliTurnRunner` 中新增 `private val ownsRegistry: Boolean = true`；当 `ownsRegistry == false` 时，`CliTurnRunner.close()` 仅清理本 runner 状态，**不调用** `registry.closeAll()`。
3. 在 `AgentSession` 中记录 `ownsMcpManager: Boolean`；仅当 `ownsMcpManager == true` 时在 `close()` 中调用 `mcpManager?.closeAll()`。
4. `SharedLoopRuntime` 统一持有共享的 `modelRegistry`、`authManager`、`apiRegistry`、`cliBackendRegistry`、`mcpManager`、`settingsManager`，在整次 Loop 退出且 TUI 不再使用时统一释放（若复用自 TUI 宿主 `AgentSession`，则整个 Loop 结束时也不关闭宿主资源）。

### 5.3 会话结束判定与双通道结构化 Handoff

每轮 `RoleSessionSlot.runIteration()` 结束后，按以下确定性优先级提取 `HandoffPacket`：

1. **通道 1 · 原生工具 `loop_handoff`（本地 HTTP/OAuth 模型首选）**
   - 编排器通过 `PiExtension` 给本地角色自动注入轻量工具 `loop_handoff`，参数：`status`（`continue|rollover|done|blocked`）、`route_tag`、`summary`、`next_hint`、`artifacts`。
   - 工具执行时将结构化结果写入当前迭代槽位，并返回 `AgentToolResult(content = ..., terminate = true)`。
   - 依赖 [AgentLoop.kt](file:///F:/Github/KMP-Pi/pi-agent-core/src/commonMain/kotlin/dev/pi/agent/AgentLoop.kt#L455) 已有机制（`hasMoreToolCalls = !batch.terminate`），工具调用完成即刻终止本轮 prompt，**零额外 LLM 往返开销**。
2. **通道 2 · 约定交接文件（外部 CLI 后端首选：`codex-cli` / `claude-cli` / `agy-cli`）**
   - 外部 CLI 工具在子进程执行（`executesToolsExternally = true`），无法直接调用 Pi 进程内 `AgentTool`。
   - `LoopPromptComposer` 会在系统追加指令与首条提示词中给出本轮唯一文件路径：`.pi/loops/.runs/<runId>/handoffs/<laneId>-<iter>.json`。模型只需写出该 JSON 文件即可精准传递 `status / routeTag / summary / nextHint / artifacts`。
3. **通道 3 · 尾标结构化块（零工具降级）**
   - 解析最终 `AssistantMessage` 文本中最后一个 `<loop_handoff>{...}</loop_handoff>` JSON 块。
4. **通道 4 · 自然完结兜底（`AgentSettled`）**
   - 若前 3 个通道均未命中，以 `StopReason.STOP` 视为 `HandoffStatus.CONTINUE`，抽取最后一条 assistant 文本（截断至 4000 字符）作为 `summary`。

**关于外部 CLI 后端自动开新会话**：
- 当 `RoleSessionSlot` 执行 `session.newSession(parentSession = prevSessionFile)` 时，`SessionManager` 创建全新 JSONL 文件且 `slots` 清空。
- 下轮触发 `CliTurnRunner` 时，[SessionManagerCliBindingStore.kt](file:///F:/Github/KMP-Pi/pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/runtime/SessionCliBindingStore.kt#L130-L152) 在新会话分支上查不到旧 `pi.cli.binding`，自动走 Path C `ColdStart`，在 Codex / Claude / AGY 远端创建全新干净会话；同时因为新会话里不包含旧消息，`CliHandoffBuilder` 不会拼接历史对话，只送入本轮由 `LoopPromptComposer` 构造的紧凑首条 prompt。

### 5.4 Rollover 判定（`SessionPolicy` 执行规则）

进入节点 `node` 前，由 `RoleSessionSlot.shouldOpenFreshSession(...)` 做唯一决策：

1. 该槽位尚未初始化会话 → 开新会话；
2. 入口边 `transition.startFreshSession == true` → 强制开新会话；
3. `laneState.forceFreshNext == true`（人工触发 `/loop rollover`）→ 强制开新会话并清零标志；
4. `node.sessionPolicy`：
   - `FreshEveryIteration` → 总是开新会话；
   - `ReuseContinuous` → 复用；
   - `ReuseUntilRollover(maxIters, maxRatio, rolloverOnHandoff, rolloverOnRoleSwitch)` → 满足任一条件即开新会话：
     - `slot.iterationsInCurrentSession >= maxIters`
     - `estimateContextTokens(session.messages) / model.contextWindow >= maxRatio`
     - `rolloverOnHandoff && prevHandoff.status == HandoffStatus.ROLLOVER`
     - `rolloverOnRoleSwitch && switchedFromAnotherRole`

每次开启新会话后，立即向该会话 JSONL 追加一条 `CustomEntry(customType = "pi.loop.meta", data = ...)`（记录 `runId / laneId / nodeId / roleId / iteration`），并在 `SessionHeader.parentSession` 指向本 Lane 上一个会话文件路径。这样每个迭代会话依然是标准 TS Pi v3 JSONL，既能用 `/resume` 或 `--export` 单独打开查看，也能按 `parentSession` 完整追溯整条演化链。

### 5.5 新会话上下文组装（`LoopPromptComposer`）

为防止新会话重新塞满垃圾上下文，首条 prompt 采用严格分片与字符预算控制（默认总预算 16,000 chars）：

```text
<loop_context run="<runId>" lane="<laneId>" node="<nodeId>" role="<roleId>" iteration="<N>">
Goal: <goal>
Blackboard: .pi/loops/.runs/<runId>/blackboard.md
Handoff File (optional for CLI backends): .pi/loops/.runs/<runId>/handoffs/<laneId>-<N>.json
</loop_context>

<previous_handoff status="..." route_tag="...">
<上轮 summary / nextHint / artifacts>
</previous_handoff>

<verification_gate_feedback passed="false" exit_code="1">
<门禁失败尾截断日志>
</verification_gate_feedback>

<mailbox unread_count="2">
<发给本 Lane/Role 的未读消息>
</mailbox>

<stage_instruction>
<渲染后的 node.promptTemplate>
</stage_instruction>
```

### 5.6 并发隔离、Blackboard 与原子存储

#### 运行目录结构

```text
<cwd>/.pi/loops/.runs/<runId>/
├── plan.json                        # 启动时快照（即使后续用户改了模板，resume 仍按快照一致执行）
├── run-state.json                   # 当前全局与各 Lane 状态快照（原子覆写）
├── journal.jsonl                    # 仅追加的 LoopEvent 审计日志
├── blackboard.md                    # 共享任务进展/共识文档（所有角色可读，约定分区写）
├── mailbox.jsonl                    # 仅追加的跨 Lane 结构化消息总线（带递增 seq）
├── handoffs/
│   └── <laneId>-<iter>.json         # 各轮结构化交接归档
└── worktrees/                       # GitWorktree 模式默认放置于系统临时/独立目录或 .pi/loops/.worktrees/<runId>/<laneId>
```

> 建议在首次写入 `.pi/loops/.runs/` 时检查仓库 `.gitignore`，若未忽略则向 TUI 显示一次性 toast 提示将其加入 `.gitignore`，避免污染 `git status` 和工作区变更指纹。

#### 并发写安全与 `FileSystem` 原子写扩展

检查 [PlatformIo.kt](file:///F:/Github/KMP-Pi/pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/platform/PlatformIo.kt#L17-L79) 可知，当前 `FileSystem` 缺少原子写与删除原语。需要做两层保护：
1. **平台接口层**：在 `FileSystem` 新增两个方法（含 `InMemoryFileSystem` 与 JVM / Native / JS 实现）：
   - `fun writeAtomicText(path: String, content: String)`：同目录创建临时文件写盘并 flush 后执行 `ATOMIC_MOVE` + `REPLACE_EXISTING`（Windows 上若目标短暂占用做最多 3 次短退避重试并回退标准 `REPLACE_EXISTING`）。
   - `fun delete(path: String): Boolean`：清理临时或过期锁文件。
2. **进程内单写者序列化**：`LoopStore` 内部使用单把 `Mutex` 串行化所有 `run-state.json`、`journal.jsonl`、`mailbox.jsonl` 写入，并为 `mailbox.jsonl` 分配全局单调递增 `seq`。所有 Lane 的邮箱读取只推进自己的 `mailboxCursorSeq`，做到崩溃重启后不重不漏（at-least-once / 幂等消费）。

#### Git Worktree 生命周期（`WorkspaceIsolationManager`）

- 仅对 `WorkspaceStrategy.GitWorktree` 的 Lane 执行：
  - 启动前校验 `git rev-parse --is-inside-work-tree`；
  - 执行 `git worktree add -b <branchPrefix>/<runId>/<laneId> <worktreePath> <baseRef>`；
  - 将 `worktreePath` 作为该 Lane 所有 `RoleSessionSlot` 与 `VerificationGate` 的 `cwd`；
  - 运行结束默认保留 worktree 分支供用户审阅与合并（在结束摘要中打印分支名与路径）；仅当显式配置 `cleanupOnSuccess = true` 且工作区干净时自动 `git worktree remove`。

### 5.7 验真门禁、停滞检测与熔断恢复

1. **确定性门禁（`VerificationGateRunner`）**：
   - 使用 `ProcessExecutor.executeWithSpill(...)` 在 Lane 对应 `cwd` 执行 `gate.command`，强制带 `timeoutMs` 超时与尾截断（`maxOutputChars`）。
   - 产出 `GateResult` 并触发 `LoopEvent.GateEvaluated`；随后进入 `TransitionRule` 匹配（`OnGateFail` 优先级高于 `OnSignalDone`，**模型不能绕过失败测试自行宣布完成**）。
2. **停滞检测（Stagnation Breaker）**：
   - 每轮结束后计算该 Lane 工作区指纹：Git 仓库下用 `git status --porcelain` + `git diff HEAD --stat`（轻量快速）的哈希；非 Git 目录用关键产物 mtime/size 摘要。
   - 若连续 `maxUnchangedIterations` 轮工作区指纹未变、且 `HandoffPacket.summary` 规范化哈希未变、且无新 Mailbox 消息到达，则触发 `LoopEvent.CircuitBroken(kind = "stagnation")`，按策略暂停（TUI 默认 `PAUSE`，防止空烧 token）或停止。
3. **跨会话成本汇总**：
   - `RoleSessionSlot` 每次 `newSession()` 前将即将关闭的 `AgentSession.getSessionStats()` 累加到 `LaneRuntimeState.totalCostUsd / totalTokens`，确保换新会话后总费用与总 token 统计严格单调递增不归零。
4. **断点恢复（`/loop resume <runId>`）**：
   - 读取 `.pi/loops/.runs/<runId>/plan.json` 与 `run-state.json`；
   - 按 `SlotSnapshot.sessionFile` 对 `Reuse*` 策略的槽位调用 `SessionManager.open(...)` 恢复现场，对 `FreshEveryIteration` 槽位直接进入下一轮新会话；
   - 已 `COMPLETED` 的 Lane 保持跳过，仅继续 `RUNNING` / `PAUSED` 的 Lane。

---

## 6. TUI 优先交互架构设计（深度对齐 Gris v2）

### 6.1 视角切换模型（不混流、零冗余渲染）

现有 [InteractiveMode.kt](file:///F:/Github/KMP-Pi/pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/modes/interactive/InteractiveMode.kt#L170-L235) 强绑定单一 `session: AgentSession`。引入循环模式后，**绝不**把多条并发 Lane 的流式 token 交叉打印到同一个聊天窗口，而是采用 **Viewport Focus（焦点轨道视角）**：

1. 将 `HeaderComponent`、`FooterComponent`、`InspectorPanelComponent` 构造参数升级为 `sessionProvider: () -> AgentSession`（保留旧构造重载实现 100% 源码兼容），再注入可选的 `loopUiProvider: () -> LoopUiSnapshot?`。
2. `InteractiveMode` 新增 `LoopTuiController`：
   - **未运行 Loop**：`viewedSession()` 返回宿主 `session`，界面与现有 TUI 丝毫不差。
   - **运行 Loop**：`LoopTuiController` 持有 `focusedLaneId: String`：
     - `viewedSession()` 返回 `orchestrator.activeSessionFor(focusedLaneId) ?: hostSession`。
     - 仅当 `LoopEvent.AgentEventForwarded.laneId == focusedLaneId` 时，才把流式 `MessageUpdate` / `ToolExecution*` 喂给主聊天区（后台 Lane 静默更新状态快照与 Inspector 摘要，不消耗 TUI 排版 CPU）。
     - 当聚焦 Lane 发生 `SessionOpened(isFresh = true)` 时，主聊天区自动刷新为新会话并在顶部挂载一条可折叠的 **`HandoffBannerComponent`**（显示来源角色、迭代号、上轮摘要、门禁结果，`Ctrl+O` 展开全文），保持清爽阅读态；若用户开启「时间线视图（`/loop view timeline`）」，则在同窗内保留前序迭代的折叠摘要卡 + **`LoopBoundaryComponent`** 分界线。
     - 当用户切换焦点 Lane（`Alt+1..9`、`Alt+[` / `Alt+]`、或在 `LoopDashboardModal` 选择）时，调用已有 `rebuildTranscriptFromSession()` 瞬时切换到目标 Lane 的实时会话现场。

### 6.2 TUI 布局草图

#### 宽屏分栏模式（`FULLSCREEN` 且 `width >= 110 cols`，Gris v2 Adaptive Split Workspace）

```text
┌──────────────────────────────────────────────────────────────────────────────┬────────────────────────────┐
│  pi-kmp                                           high · coder · 4 tools     │  Inspector         Ctrl+B  │
│  ──────────────────────────────────────────────────────────────────────────  │  ────────────────────────  │
│  ● [1:builder #4/30]  ◐ [2:auditor #3/30]  │ RUNNING · 14m · $0.42           │  LOOP · dual-self-loop     │
│  ──────────────────────────────────────────────────────────────────────────  │  ● 1 builder  #4  codex    │
│  ╭─ Handoff · iter #4 · fresh session (from builder#3 + 1 mailbox) ────────╮ │    └─ build ↻ (fresh)      │
│  │ 上轮完成了 LoopStore 原子写；auditor#2 指出 Windows rename 需加退避重试。  │ │  ◐ 2 auditor  #3  claude   │
│  ╰─────────────────────────────────────────────────────────────────────────╯ │    └─ audit ↻ (ro)         │
│                                                                              │  GATE                      │
│  You                                                                         │  ✓ jvmTest (11.8s)         │
│  优先修复高优先级审查缺陷，再推进下一特性...                                    │  MAILBOX  1 pending        │
│                                                                              │  BUDGET   7/50 · $0.42     │
│  Assistant (codex-cli)                                                       │                            │
│  正在修改 PlatformIo.jvm.kt 中的原子重命名重试逻辑...                          │  SESSION (focused lane)    │
│  ▸ edit  PlatformIo.jvm.kt                                      1.2s         │  codex-cli/default · high  │
│                                                                              │  ctx 18% · cli:yolo        │
│                                                                              │  TOOLS (4)                 │
│  ──────────────────────────────────────────────────────────────────────────  │  ✓ read PlatformIo.kt      │
│  ⠹ Loop [builder #4 · build] · 18.4s     Alt+←/→ lane · Alt+P pause · Alt+L │  ⠹ edit PlatformIo.jvm.kt  │
│  › （暂停后可输入人工指令 steer 当前 Lane，或直接输入 /loop ...）               │                            │
└──────────────────────────────────────────────────────────────────────────────┴────────────────────────────┘
```

#### 窄屏 / `REGULAR` 模式（`< 110 cols` 或 inline 模式）

- 不渲染右侧 Inspector，仅在 Header 下方保留 1 行紧凑 `LoopStripComponent`：
  `● 1:builder#4  ◐ 2:auditor#3  │ 7/50 · $0.42 · Alt+L`
- 按 `Alt+L`（或 `/loop status`）随时呼出居中覆层 `LoopDashboardModal` 查看完整拓扑、门禁日志、Mailbox 与操控按钮。

### 6.3 交互命令与快捷键体系

#### `/loop` 完整命令集（接入补全系统与 `Ctrl+K` `PaletteCategory.LOOP`）

| 命令 | 行为 |
| --- | --- |
| `/loop` | 无运行中循环时打开 `LoopLauncherModal`；运行中时打开 `LoopDashboardModal` |
| `/loop self [--max N] [--gate "<cmd>"] <goal>` | 一键启动当前模型的单会话自循环 |
| `/loop ring <r1,r2,...> <goal>` | 一键启动多角色接力环（支持 `:model`、`:fresh`/`:reuse`、`:ro` 修饰） |
| `/loop parallel <r1> + <r2> <goal>` | 一键启动多轨并行自循环 |
| `/loop run <name-or-path> [goal]` | 加载配置模板或预设并启动 |
| `/loop resume [runId]` | 列出历史可恢复 Run（或直接恢复指定 `runId`） |
| `/loop focus <laneId \| index>` | 切换主视口观察指定 Lane |
| `/loop pause [laneId \| all]` | 暂停指定 Lane（或全部）；本轮完成后停在安全边界 |
| `/loop resume-lane [laneId \| all]` | 恢复暂停的 Lane |
| `/loop steer [laneId] <text>` | 向指定（默认当前聚焦）Lane 注入人工引导指令（运行中走 `session.steer()`，暂停中挂入下轮首条提示词） |
| `/loop rollover [laneId]` | 标记该 Lane 下轮强制开启全新会话 |
| `/loop skip [laneId]` | 中止当前轮并按兜底边跳向下一节点 |
| `/loop stop [--now]` | 默认优雅停机（等当前轮写完 Handoff 后退出）；`--now` 立即 `abort()` 全部 Lane |
| `/loop mailbox` | 覆层查看当前运行的 Blackboard 与 Mailbox 全部条目 |
| `/loop export <path.json>` | 将当前活跃（含快捷命令编译的）`LoopPlan` 导出为 JSON 文件以便长期复用 |

#### 快捷键（不与现有 `Ctrl+K / Ctrl+B / Ctrl+O / Ctrl+T / Shift+Tab / Ctrl+C` 冲突）

| 快捷键 | 动作（仅在 Loop 激活时生效） |
| --- | --- |
| `Alt+L` | 打开/关闭 `LoopDashboardModal`（未启动时打开 `LoopLauncherModal`） |
| `Alt+1` .. `Alt+9` | 快速聚焦第 1..9 条 Lane |
| `Alt+[` / `Alt+]`（或 `Alt+←` / `Alt+→` 在空编辑器时） | 上一条 / 下一条 Lane 循环切换 |
| `Alt+P` | 暂停 / 恢复当前聚焦 Lane |
| `Esc`（Loop 运行且无 Modal 时） | 弹出轻确认：暂停本轮 / 优雅停止循环 / 立即强停（防止误触一次 Esc 毁掉长跑任务） |

### 6.4 弹窗与多轨并发审批协同

1. **`LoopLauncherModal`（启动向导）**：
   - 基于 `FilterableSelectModal` 风格，分组列出：**快速模式**（单会话自循环 / A→B→C 接力 / A+B 并行自循环）、**项目模板**（`.pi/loops/*.json`）、**全局模板**（`~/.pi/agent/loops/*.json`）、**恢复历史运行**（`.pi/loops/.runs/*`）。
   - 选中后可在轻量表单中确认 Goal、最大轮次、是否开启 Gate，按 Enter 立即启动。
2. **`LoopDashboardModal`（实时控制台）**：
   - 分 Tab（`Tab` 键切换）：**Lanes & Graph**（查看拓扑、进度、切换焦点、暂停/恢复/Rollover/Stop）、**Mailbox & Blackboard**（查看跨轨道交接与缺陷单）、**Gates & Budget**（查看门禁输出与分角色费用统计）。
3. **多轨并行审批防混淆**：
   - 为每条 Lane 构造包装版 `ExtensionUiContext`（`LaneTaggedExtensionUiContext`），所有 `select / confirm / input` 弹窗标题自动加上前缀 `[<laneId> · <roleId>]`，仍复用 `InteractiveMode.uiDialogMutex` 串行展示，避免两条并发 Lane 同时弹窗互相覆盖，同时提示用户具体是哪个角色在请求审批。

### 6.5 Headless CLI / JSON / RPC 复用面

因为 `LoopOrchestrator` 与 TUI 完全解耦，其余入口仅做薄包装：
- **CLI 入口（[CliArgs.kt](file:///F:/Github/KMP-Pi/pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/cli/CliArgs.kt) + [Main.kt](file:///F:/Github/KMP-Pi/pi-coding-agent/src/jvmMain/kotlin/dev/pi/coding/cli/Main.kt)）**：
  - 支持 `pi --loop <plan.json> [goal]`（交互 TTY 默认进 TUI 并自动启动该 Loop；`--mode json` 或 `--print` 走无头流式执行）；
  - 支持子命令 `pi loop run <plan.json>`、`pi loop resume <runId>`、`pi loop list`、`pi loop validate <plan.json>`。
- **JSON 模式**：将每条 `LoopEvent` 序列化为单行 NDJSON（带 `runId / laneId / nodeId / roleId / iteration` 字段，内嵌既有 `AgentSessionEvent.toJsonWireString()` 零 DOM 序列化），便于外部调度器与 CI 采集。
- **RPC 模式（[RpcMode.kt](file:///F:/Github/KMP-Pi/pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/modes/RpcMode.kt)）**：新增 `loop_start`、`loop_pause`、`loop_resume`、`loop_steer`、`loop_rollover`、`loop_stop`、`loop_status` 指令，复用同一 `LoopEvent` 推送通道。

---

## 7. 配置发现与安全信任边界

### 7.1 计划模板搜索优先级

当用户传入名称（如 `/loop run plan-code-review`）时按如下顺序解析：
1. 显式文件路径（相对 `cwd` 或绝对路径）；
2. 项目级目录：`<cwd>/.pi/loops/<name>.json`（**仅当 `projectTrusted == true` 时允许加载**）；
3. 全局目录：`<agentDir>/loops/<name>.json`（默认 `~/.pi/agent/loops/`）；
4. 内置代码预设：`LoopPresets.byId(name)`（`self-loop`、`plan-code-review`、`dual-self-loop`、`nested-build-verify`）。

### 7.2 与 `ProjectTrustStore` 集成

在 [ProjectTrust.kt](file:///F:/Github/KMP-Pi/pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/resources/ProjectTrust.kt) 中扩展 `detectProjectConfigFiles(cwd, fs)`，纳入 `.pi/loops/` 检测：
- 打开包含 `.pi/loops/*.json` 的未信任仓库时，与 `.pi/mcp.json` 一致走启动信任确认；
- 若用户拒绝信任：拒绝自动加载 `.pi/loops/*.json`，且用户通过内置预设启动时，仍需显式确认任意 `verificationGate` 命令。

---

## 8. 现有代码最小改动清单

| 现有文件 | 精确改动点 | 原因 |
| --- | --- | --- |
| [PlatformIo.kt](file:///F:/Github/KMP-Pi/pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/platform/PlatformIo.kt) + 各平台 `PlatformIo.*.kt` + `InMemoryFileSystem.kt` | 新增 `writeAtomicText(path, content)` 与 `delete(path)` | 保障 `run-state.json`、`handoffs` 崩溃一致与跨平台纯内存单测 |
| [CliTurnRunner.kt](file:///F:/Github/KMP-Pi/pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/session/CliTurnRunner.kt) | 构造新增 `ownsRegistry: Boolean = true`，`close()` 按所有权释放 | 防止单个角色会话关闭时误杀共享 `CliProcessPool` |
| [PiSdk.kt](file:///F:/Github/KMP-Pi/pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/sdk/PiSdk.kt) | `CreateAgentSessionOptions` 新增 `ownsCliBackendRegistry` 与 `ownsMcpManager`（默认按入参是否为空自动推导） | 支撑 `SharedLoopRuntime` 安全复用基础设施池 |
| [AgentSession.kt](file:///F:/Github/KMP-Pi/pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/runtime/AgentSession.kt) | `close()` 仅释放自有 `mcpManager`；暴露只读 `currentContextTokenEstimate()` 供 rollover 判定复用 | 消除重复 token 扫描与共享资源误关 |
| [ProjectTrust.kt](file:///F:/Github/KMP-Pi/pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/resources/ProjectTrust.kt) | `detectProjectConfigFiles` 纳入 `.pi/loops` | 防止恶意仓库通过循环配置执行任意门禁命令 |
| [InteractiveComponents.kt](file:///F:/Github/KMP-Pi/pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/modes/interactive/InteractiveComponents.kt) | `HeaderComponent` / `FooterComponent` / `InspectorPanelComponent` 支持 `sessionProvider: () -> AgentSession` 与可选 `loopSnapshotProvider`；Inspector 增加 `LOOP` 区块 | 支撑多 Lane 视角无缝切换与实时循环状态展示 |
| [InteractiveModals.kt](file:///F:/Github/KMP-Pi/pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/modes/interactive/InteractiveModals.kt) | `PaletteCategory` 新增 `LOOP("LOOP")` | `Ctrl+K` 面板一键触发循环操作 |
| [InteractiveMode.kt](file:///F:/Github/KMP-Pi/pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/modes/interactive/InteractiveMode.kt) | 接入 `LoopTuiController`、挂载 `LoopStripComponent`、扩展 `/loop` 命令与 `Alt+L / Alt+1..9 / Alt+[ / Alt+] / Alt+P` 快捷键 | TUI 核心循环交互面 |
| [CliArgs.kt](file:///F:/Github/KMP-Pi/pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/cli/CliArgs.kt) + [Main.kt](file:///F:/Github/KMP-Pi/pi-coding-agent/src/jvmMain/kotlin/dev/pi/coding/cli/Main.kt) + [RpcMode.kt](file:///F:/Github/KMP-Pi/pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/modes/RpcMode.kt) | 新增 `--loop` / `pi loop` 子命令与 RPC `loop_*` 指令 | Headless / JSON / RPC 一致复用 |

---

## 9. 分波次实施顺序与验收矩阵

虽然架构一步到位设计完毕，为保证每次提交都处于可编译、可验证的绿色状态，建议按 4 个连续 Wave 落地：

### Wave 1：基础设施所有权与持久化原语
- **交付**：`FileSystem.writeAtomicText / delete`、`ownsCliBackendRegistry / ownsMcpManager`、`LoopTypes.kt`、`LoopRuntimeTypes.kt`、`LoopPlanValidator.kt`、`LoopStore.kt`。
- **验收测试**：
  - 共享 `CliBackendRegistry` / `McpManager` 创建两个 `AgentSession`，关闭 A 后验证 B 仍可正常执行且共享池未关闭；
  - `LoopPlanValidator` 单测覆盖：非法节点跳转、双写 `SharedCwd` 拦截、只读工具自动收窄、未信任项目门禁阻断；
  - `LoopStore` 并发写入压测（多协程同时写 `mailbox.jsonl` 与更新 `run-state.json`），验证 `seq` 严格递增且 JSON 可完整反序列化。

### Wave 2：核心编排引擎（单轨 + 接力 + 嵌套 + 多轨并行）
- **交付**：`SharedLoopRuntime`、`RoleSessionSlot`、`LoopHandoffTool`、`LoopPromptComposer`、`VerificationGateRunner`、`WorkspaceIsolationManager`、`LoopOrchestrator`、`LoopShorthandCompiler`、`LoopPresets`。
- **验收测试**（`commonTest` + `FauxProvider` + `InMemoryFileSystem`，零外部网络依赖）：
  1. **单会话自循环**：连续 3 轮触发 `newSession()`，验证生成 3 个不同 `sessionId`、`SessionHeader.parentSession` 逐级串联、每轮都携带 `CustomEntry("pi.loop.meta")` 且历史上下文被正确清空；
  2. **A → B → C 接力 + 打回路由**：模拟 `Reviewer` 第 1 次返回 `routeTag="reject"` 回到 `Coder`（且 `Coder` 按 `ReuseUntilRollover` 保留会话），第 2 次返回 `approve` 回到 `Planner` 并触发 `Coder` 下轮开新会话；
  3. **嵌套阶段自循环**：验证 `OnNodeStreakReached` 与 `stage_done` 精准控制阶段切出；
  4. **A 自循环 + B 自循环双轨并行**：两条 Lane 并发跑 5 轮，验证 Mailbox 跨轨投递顺序、不漏读、不阻塞、总费用与 token 跨会话准确累加；
  5. **门禁 + 停滞熔断 + 断点续跑**：门禁失败阻断 `signal_done` 并把错误尾日志送入下轮；工作区连续 3 轮无变更触发 `stagnation` 暂停；模拟中途取消后 `resume(runId)` 准确从中断迭代续跑；
  6. **Worktree 集成测试（`jvmTest` 临时 git 仓库）**：验证两条 `GitWorktree` Lane 并行修改同一文件无冲突并保留各自独立分支。

### Wave 3：TUI 交互面（`InteractiveMode` 深度集成）
- **交付**：`LoopTuiController`、`LoopTuiComponents`（`LoopStripComponent`、`HandoffBannerComponent`、`LoopBoundaryComponent`）、`LoopTuiModals`（`LoopLauncherModal`、`LoopDashboardModal`）、Inspector `LOOP` 区块、`/loop` 全部子命令与快捷键、`Ctrl+K` Palette 入口。
- **验收测试**（`VirtualTerminal` 确定性快照测试）：
  - 宽屏（130×40）与窄屏（80×24）下循环激活时 `LoopStripComponent`、Inspector `LOOP` 区块与 `HandoffBannerComponent` 渲染无越界、无闪烁；
  - 双轨并行时按 `Alt+1` / `Alt+2` 切换焦点 Lane，验证聊天区瞬时重建为目标 Lane 会话且后台 Lane 持续推进；
  - 暂停 → `/loop steer` 注入人工指令 → 恢复，验证下轮 prompt 收到人工引导；
  - 并发审批弹窗验证 `[laneId · roleId]` 前缀清晰且无竞态死锁。

### Wave 4：CLI / JSON / RPC 接入与端到端回归
- **交付**：`--loop`、`pi loop run|resume|list|validate`、NDJSON `LoopEvent` 输出、RPC `loop_*` 命令、项目信任检测扩展。
- **验收测试**：
  - CLI `--loop` 在 `--mode json` 下输出合法 NDJSON 序列；
  - RPC `loop_start` → `loop_pause` → `loop_steer` → `loop_resume` → `loop_stop` 完整协议闭环；
  - 全仓回归 `./gradlew jvmTest` 零退化。
