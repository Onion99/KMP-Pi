# KMP-Pi 循环模式（Loop Mode）架构设计方案

- **文档版本**：v1.0
- **设计时间**：2026-12-26 21:30 (+08:00)
- **适用仓库**：`F:\Github\KMP-Pi`（Kotlin Multiplatform `commonMain` 架构）
- **状态**：架构设计提案（待评审确认后实施）

---

## 1. 背景与设计目标

当前 KMP-Pi 已具备完整的单会话执行能力：`:pi-agent-core` 负责单次 `AgentLoop`（多轮 LLM 调用、并行/串行工具执行、steering/followUp 队列），`:pi-coding-agent` 的 `AgentSession` 负责会话持久化（Pi v3 JSONL 树）、自动压缩、错误重试、MCP 与外部 CLI 后端路由。

本方案旨在在其之上引入**跨会话、多角色、可并发的循环编排架构（Loop Mode）**，统一覆盖以下场景及未来扩展：

1. **单会话自循环（Fresh-Session Self-Loop）**：一个会话执行结算后自动开启全新会话，清空历史上下文窗口，携带目标与精炼交接状态持续推进，直至目标达成或命中护栏。
2. **多角色顺序轮转与条件回环（`A -> B -> C -> ... -> A -> B`）**：支持按序轮转（如 `Planner -> Coder -> Reviewer -> Planner`），并支持基于产出信号或测试结果的非对称跳转（如审核不通过打回给 `Coder`，通过才流转给 `Planner`）。
3. **多轨并行循环（`角色 A 会话自循环 + 角色 B 会话自循环`）**：多个独立循环轨道并发运行，各自管理独立的会话生命周期，并可通过共享状态板与异步信箱协同。
4. **混合与嵌套拓扑**：例如 `[Coder <-> Reviewer 轮转]` 与 `[Monitor 自循环]` 并行，或 `角色 A 自循环直至收敛 -> 流转至角色 B`，无需针对每种组合硬编码专用模式。

### 核心设计原则

- **领域模型正交化**：用最少的一组正交原语表达全部拓扑，不靠 `enum LoopMode` + 大量布尔开关堆砌特判。
- **单一状态归属**：单次对话状态归 `AgentSession`，跨会话/跨轨道编排状态归 `LoopOrchestrator` 与独立 `LoopLedger`。
- **结构化并发与确定性**：用协程挂起拉式驱动，禁止在异步事件回调里重入会话生命周期。
- **纯 `commonMain` 跨平台**：全部核心逻辑复用 `FileSystem`、`ProcessExecutor`、`PiLock`、`kotlinx.coroutines` 与 `kotlinx.serialization`，兼容 JVM / Android / iOS / Native / JS。
- **安全失败与可恢复**：预算、停滞、权限均有硬护栏；进程崩溃或中断后可通过 JSONL 账本精确续跑。

---

## 2. 现有代码边界分析与架构选型

### 2.1 基于 KMP-Pi 源码的 5 个关键约束（必须显式规避）

在落地循环模式前，必须尊重当前代码库已有的状态机与并发不变量：

1. **禁止在 `AgentSettled` 回调里触发新一轮循环**
   - 在 [AgentSession.kt](file:///F:/Github/KMP-Pi/pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/runtime/AgentSession.kt#L864-L885) 中，`emit(AgentSessionEvent.AgentSettled)` 位于 `finally { promptRunning = false }` **之前**；且外层 `activePrompts` 计数在 `prompt()` 的 `finally` 中才减一。
   - 若监听器直接调用 `session.newSession()` 或 `session.prompt()`，`requireIdle()` 会立即抛出 `IllegalStateException("Cannot switch session during a prompt or retry")`。
   - 同时，`AgentEvent.AgentEnd` 触发在 `handlePostRunRecovery()`（溢出自动压缩重试、瞬态错误自动重试）之前，不能作为会话结束信号。
   - **正确接缝**：编排器协程直接 `await session.prompt(...)` 正常返回后再推进下一步。

2. **单 `AgentSession` 严格单飞且角色上下文不可变**
   - [AgentSession.kt](file:///F:/Github/KMP-Pi/pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/runtime/AgentSession.kt#L514-L545) 与 [PiSdk.kt](file:///F:/Github/KMP-Pi/pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/sdk/PiSdk.kt#L411-L429) 将 `cwd`、`customSystemPrompt`、`appendSystemPrompt`、`baseTools` 捕获为不可变构造参数，且单实例不允许并发 `prompt`。
   - **正确接缝**：`LoopOrchestrator` 持有共享重资源底盘（`ApiRegistry` / `AuthManager` / `ModelRegistry` / `CliBackendRegistry` / `SettingsManager` / `McpManager`），按需为每个 Lane/角色构建轻量级 `AgentSession`。

3. **并行多 Lane 共用外部 CLI 进程池时的槽位竞争**
   - [CliProcessPool.kt](file:///F:/Github/KMP-Pi/pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/process/CliProcessPool.kt#L22-L90) 使用 `ProcessKey(providerId, normalizedCwd, configFingerprint)` 索引槽位：同一 `KeySlot` 上由 `slotMutex` 串行化，且会驱逐同 `(providerId, normalizedCwd)` 下指纹不同的空闲兄弟槽。
   - 若两条并行 Lane 在同一 `cwd` 使用同一 CLI 后端（如 `codex-cli`、`claude-cli`、`agy-cli`），会发生无意串行阻塞或进程池抖动。
   - **正确接缝**：给 `ProcessKey` 增加可选 `isolationKey: String? = null`（传入 `laneId`），同时对并行写入 Lane 使用独立 `GitWorktree` 目录（天然隔离 `normalizedCwd`）。

4. **外部 CLI 后端无法依赖 Pi 本地控制工具**
   - [AgentTypes.kt](file:///F:/Github/KMP-Pi/pi-agent-core/src/commonMain/kotlin/dev/pi/agent/AgentTypes.kt#L50-L62) 中外部 CLI 后端声明 `executesToolsExternally = true`，不会执行注册在 Pi 侧的自定义 `AgentTool`。
   - **正确接缝**：循环步结束信号（`StepOutcome`）采用三层降级链：**内置工具 `loop_yield` -> 结构化文本/文件标记 -> 确定性外部 Verifier**。

5. **项目级配置必须受 `ProjectTrustStore` 安全红线门控**
   - [SettingsManager.kt](file:///F:/Github/KMP-Pi/pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/resources/SettingsManager.kt#L430-L442) 与 [ProjectTrust.kt](file:///F:/Github/KMP-Pi/pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/resources/ProjectTrust.kt#L197-L208) 明确限制未信任仓库不得自动执行本地命令或放宽 CLI 权限。
   - **正确接缝**：项目目录 `.pi/loops/` 中包含 shell verifier、放宽 `cliPermission` 或自定义工具策略时，必须走 `ProjectTrustStore` 校验，未信任时 fail-closed。

### 2.2 架构形态对比与选择

| 对比维度 | 形态 A：枚举模式 + 回调外挂在 `AgentSession` | 形态 B（选定）：独立多轨状态机编排层 `LoopOrchestrator` |
| --- | --- | --- |
| 拓扑表达力 | `SELF_LOOP` / `ROUND_ROBIN` / `PARALLEL` 各自一套分支，组合场景失控 | 统一模型：`1..N` 条并发 `Lane` × 每条 `Lane` 一张有向状态图 |
| 会话复用与角色解耦 | 容易把“换角色”写死成“必开新会话” | `SessionPolicy` 与 `RoleSpec`、`LaneSpec` 完全正交 |
| 状态归属与恢复 | 状态分散在内存与单条会话里，多会话难以断点续跑 | 独立 `LoopLedger` JSONL 事件溯源，天然支持 `resume` |
| 对核心模块侵入度 | 污染 `AgentSession` 单会话语义 | 零改动 `:pi-agent-core`，极小改动 `:pi-cli-backend` 与 `:pi-coding-agent` |

### 2.3 模块归属与分层总览

- **不修改 `:pi-agent-core`**：保持其纯粹的单次 turn-loop 职责。
- **核心编排落位 `:pi-coding-agent` 的 `dev.pi.coding.loop` 包**：直接复用 `AgentSession`、`SessionManager`、`ResourceLoader`、`ProjectTrustStore`、`Compaction` 等全部基础设施；对外边界干净，未来可随时无痛抽离为独立 `:pi-loop` 模块。

```mermaid
flowchart TB
    subgraph Surfaces["交互与入口层"]
        CLI["CLI: pi loop ..."]
        RPC["RpcMode: loop_* commands"]
        TUI["InteractiveMode: Loop Bar + Multi-Lane Inspector"]
        SDK["Kotlin SDK: loopSpec { ... }"]
    end

    subgraph LoopLayer["dev.pi.coding.loop (纯 commonMain 编排层)"]
        Orch["LoopOrchestrator (控制面 + 护栏 + 调度)"]
        LaneExec["LaneRunner 1..N (并发协程 + 状态图推进)"]
        SharedState["LoopSharedState (Blackboard + Mailbox)"]
        Ledger["LoopLedgerStore (append-only JSONL 账本)"]
        WsMgr["WorkspaceManager (Shared / ReadOnly / GitWorktree / Lock)"]
        Eval["StepEvaluator (Tool Signal + Marker + Verifier)"]
        Runtime["SharedLoopRuntime (共享重资源池 + SessionFactory)"]
    end

    subgraph Existing["KMP-Pi 现有底层"]
        Session["AgentSession + SessionManager (v3 JSONL)"]
        CliPool["CliBackendRegistry + CliProcessPool"]
        Core["pi-agent-core + pi-ai + pi-mcp"]
    end

    CLI --> Orch
    RPC --> Orch
    TUI --> Orch
    SDK --> Orch

    Orch --> LaneExec
    Orch --> SharedState
    Orch --> Ledger
    LaneExec --> WsMgr
    LaneExec --> Eval
    LaneExec --> Runtime
    LaneExec <--> SharedState
    Runtime --> Session
    Runtime --> CliPool
    Session --> Core
```

---

## 3. 核心领域模型（5 个正交原语）

所有类型位于 `package dev.pi.coding.loop`，使用 `@Serializable`（兼容 `PiAiJson`）支持 JSON 声明式加载、RPC 传输与账本落盘。

### 3.1 原语一：`RoleSpec`（角色规格）

描述一个角色的身份、模型、权限、提示词、工具集与交接方式。角色本身不包含调度逻辑，可被任意 Lane 复用。

```kotlin
@Serializable
public data class RoleSpec(
    val id: String,
    val name: String,
    val description: String = "",
    val provider: String? = null,
    val modelSpec: String? = null,                   // 例: "openai/gpt-5", "codex-cli/default", "claude-cli/default"
    val cliBackend: String? = null,
    val thinkingLevel: ThinkingLevel? = null,
    val cliPermission: CliPermissionPolicy? = null,
    val systemPrompt: String? = null,                // 完全替换默认 system prompt（可选）
    val appendSystemPrompt: List<String> = emptyList(),
    val enabledTools: List<String>? = null,          // null=沿用默认; 例: ["read","grep","find","ls"]
    val noTools: Boolean = false,
    val enableMcp: Boolean = true,
    val includeContextFiles: Boolean = true,
    val includeSkills: Boolean = true,
    val promptTemplate: String,                      // 支持 {{goal}}, {{step}}, {{handoff}}, {{mailbox}}, {{blackboard}}
    val handoffPolicy: HandoffPolicy = HandoffPolicy.StructuredPacket(),
)
```

### 3.2 原语二：`LoopSpec` / `LaneSpec` / `LoopNode` / `TransitionRule`（并发维 × 时间维）

- **`LoopSpec`** 定义整次编排任务（共享目标、角色字典、1..N 条并发轨道、全局护栏与初始黑板）。
- **`LaneSpec`** 定义一条独立推进的并发轨道，内部是节点与条件转移边构成的有限状态机。

```kotlin
@Serializable
public data class LoopSpec(
    val schemaVersion: Int = 1,
    val id: String,
    val name: String = id,
    val goal: String,
    val roles: Map<String, RoleSpec>,
    val lanes: List<LaneSpec>,
    val initialBlackboard: Map<String, String> = emptyMap(),
    val guardrails: LoopGuardrails = LoopGuardrails(),
)

@Serializable
public data class LaneSpec(
    val id: String,
    val name: String = id,
    val entryNodeId: String,
    val nodes: Map<String, LoopNode>,
    val sessionPolicy: SessionPolicy = SessionPolicy.FreshEveryStep,
    val workspacePolicy: WorkspacePolicy = WorkspacePolicy.SharedCwd,
    val maxSteps: Int? = null,                       // null 表示仅受全局护栏约束
    val stepCooldownMs: Long = 0L,                   // 每步间隔冷却
    val consumeMailbox: Boolean = true,              // 本 Lane 是否自动消费投递到自身的 Mailbox 消息
    val startPaused: Boolean = false,
)

@Serializable
public data class LoopNode(
    val id: String,
    val roleId: String,
    val promptOverride: String? = null,              // 覆盖 RoleSpec.promptTemplate（同角色在不同节点承担不同子任务）
    val verifier: StepVerifierSpec? = null,          // 可选确定性外部校验器
    val transitions: List<TransitionRule>,           // 按序匹配第一条满足条件的边；若全未命中则结束本 Lane
)

@Serializable
@JsonClassDiscriminator("type")
public sealed interface TransitionTarget {
    @Serializable @SerialName("next_node")
    public data class NextNode(val nodeId: String) : TransitionTarget

    @Serializable @SerialName("stop_lane")
    public data class StopLane(val reason: String = "completed") : TransitionTarget

    @Serializable @SerialName("stop_run")
    public data class StopRun(val reason: String = "goal_achieved") : TransitionTarget

    @Serializable @SerialName("pause_lane")
    public data class PauseLane(val reason: String = "awaiting_human") : TransitionTarget
}

@Serializable
@JsonClassDiscriminator("when")
public sealed interface TransitionRule {
    public val target: TransitionTarget

    @Serializable @SerialName("always")
    public data class Always(override val target: TransitionTarget) : TransitionRule

    @Serializable @SerialName("signal")
    public data class OnSignal(
        val signal: String,                          // 大小写不敏感匹配，如 "DONE", "APPROVE", "REJECT", "BLOCKED"
        override val target: TransitionTarget,
    ) : TransitionRule

    @Serializable @SerialName("verifier")
    public data class OnVerifier(
        val passed: Boolean,
        override val target: TransitionTarget,
    ) : TransitionRule

    @Serializable @SerialName("error")
    public data class OnError(
        val minConsecutive: Int = 1,
        override val target: TransitionTarget,
    ) : TransitionRule
}
```

### 3.3 原语三：`SessionPolicy`（会话生命周期策略，与角色切换正交）

把“切换角色”与“是否开启新会话”彻底解耦：

```kotlin
@Serializable
@JsonClassDiscriminator("kind")
public sealed interface SessionPolicy {
    /**
     * 每一步执行结束后关闭当前会话；下一步开启全新 SessionManager，
     * 其 SessionHeader.parentSession 指向本 Lane 上一轮 JSONL 文件。
     */
    @Serializable @SerialName("fresh_every_step")
    public data object FreshEveryStep : SessionPolicy

    /**
     * 每个 (laneId, roleId) 维护一条持久会话；A -> B -> A 轮转时，A 回到自己的会话继续。
     * 可配置步数或上下文占比阈值，超限时自动旋转新会话并做 handoff，兼顾 prompt cache 与防上下文腐化。
     */
    @Serializable @SerialName("sticky_per_role")
    public data class StickyPerRole(
        val rotateAfterSteps: Int? = null,
        val rotateAboveContextRatio: Double? = 0.75,
    ) : SessionPolicy

    /**
     * 整条 Lane 复用同一条会话历史，仅在上下文超限时按需旋转新会话。
     */
    @Serializable @SerialName("shared_lane_session")
    public data class SharedLaneSession(
        val rotateAboveContextRatio: Double? = 0.80,
    ) : SessionPolicy
}
```

### 3.4 原语四：`WorkspacePolicy`、`HandoffPolicy` 与 `SharedState`

#### 工作区并发策略（`WorkspacePolicy`）
```kotlin
@Serializable
@JsonClassDiscriminator("kind")
public sealed interface WorkspacePolicy {
    /** 直接在主工作目录运行（适用于单 Lane 顺序循环，或用户确认不冲突的场景） */
    @Serializable @SerialName("shared_cwd")
    public data object SharedCwd : WorkspacePolicy

    /** 在主工作目录以只读模式运行：强制过滤掉 write/edit/bash/powershell 等写入类工具 */
    @Serializable @SerialName("read_only")
    public data object ReadOnly : WorkspacePolicy

    /** 通过独立互斥锁串行化进入主工作目录执行（多个写 Lane 轮流安全操作同一仓库） */
    @Serializable @SerialName("exclusive_lock")
    public data class ExclusiveLock(val lockName: String = "workspace") : WorkspacePolicy

    /** 为该 Lane 分配独立 Git Worktree 目录与分支，实现真正无冲突的并发读写 */
    @Serializable @SerialName("git_worktree")
    public data class GitWorktree(
        val branchPrefix: String = "pi-loop",
        val baseRef: String = "HEAD",
        val worktreeRoot: String? = null,            // 默认 <cwd>/.pi/worktrees/<runId>/<laneId>
        val cleanupOnComplete: Boolean = false,      // 默认保留分支产物供人工/汇总角色审查合并
    ) : WorkspacePolicy
}
```

#### 跨会话交接策略（`HandoffPolicy`）
```kotlin
@Serializable
@JsonClassDiscriminator("kind")
public sealed interface HandoffPolicy {
    /** 仅引用工作区文件（如约定状态文件/git diff），不搬运对话文本 */
    @Serializable @SerialName("workspace_as_truth")
    public data class WorkspaceAsTruth(
        val stateFiles: List<String> = emptyList(),
    ) : HandoffPolicy

    /** 将上一轮提取的结构化 StepOutcome（signal/summary/nextHint/verifierOutput）有界注入 */
    @Serializable @SerialName("structured_packet")
    public data class StructuredPacket(
        val maxChars: Int = 8_000,
        val includeRecentSteps: Int = 1,
    ) : HandoffPolicy

    /** 调用 Compaction 摘要（复用 generateBranchSummary / CliHandoffBuilder）生成有界接力摘要 */
    @Serializable @SerialName("rolling_summary")
    public data class RollingSummary(
        val maxChars: Int = 12_000,
    ) : HandoffPolicy
}
```

#### 跨轨道异步协同（`Blackboard` + `Mailbox`）
- **`Blackboard`**：`Map<String, BlackboardEntry(value, updatedByLane, updatedAtMs, version)>`，支持乐观版本或原子覆盖，所有写入通过 `LoopLedger` 持久化。
- **`Mailbox`**：按 `targetLaneId`（或广播 `targetRoleId`）投递的有序队列 `MailboxMessage(id, fromLaneId, fromRoleId, targetLaneId, topic, body, artifacts, createdAtMs)`。消费采用 **peek -> step 执行 -> 完成后 ack** 两阶段语义，保证崩溃重跑时消息不会提前丢失。

### 3.5 原语五：`StepOutcome`、`StepVerifier` 与 `LoopGuardrails`

#### 三层信号提取与 `StepOutcome`
```kotlin
@Serializable
public data class StepOutcome(
    val status: StepStatus,                          // SUCCEEDED, FAILED, ABORTED, TIMED_OUT
    val signal: String,                              // 归一化信号，如 "CONTINUE", "DONE", "APPROVE", "REJECT", "BLOCKED"
    val summary: String,
    val nextHint: String? = null,
    val artifacts: List<String> = emptyList(),
    val blackboardWrites: Map<String, String> = emptyMap(),
    val outgoingMessages: List<OutgoingMail> = emptyList(),
    val verifierPassed: Boolean? = null,
    val verifierOutput: String? = null,
    val stopReason: StopReason? = null,
    val errorMessage: String? = null,
    val signalSource: SignalSource,                  // TOOL | TEXT_MARKER | HANDOFF_FILE | DEFAULT
)
```

信号解析优先级（解决本地模型与外部 CLI 后端统一体验）：
1. **Tier 1（本地模型默认）**：编排层向会话注入内置控制工具 `loop_yield`（及可选 `loop_post_mail` / `loop_set_state`），模型调用后直接产出结构化 `StepOutcome`。
2. **Tier 2（外部 CLI 后端自动降级）**：当 `agent.activeCapabilities.executesToolsExternally == true` 时，系统在 prompt 末尾自动附加轻量协议说明，从最后一条 Assistant 文本尾部解析 `<pi_loop_result>{...}</pi_loop_result>` 或约定交接文件 `.pi/loops/<runId>/handoff-<laneId>-<step>.json`。
3. **Tier 3（兜底 + 确定性校验）**：若模型未发出显式信号，默认记为 `signal = "CONTINUE"` 并取最后一段文本作为 `summary`；若节点配置了 `StepVerifierSpec`，随后运行确定性命令（如 `pitest`），其退出码直接写入 `verifierPassed` 与截断后的 `verifierOutput`，供 `TransitionRule.OnVerifier` 精确路由。

#### 护栏配置（`LoopGuardrails`）
```kotlin
@Serializable
public data class LoopGuardrails(
    val maxTotalSteps: Int = 50,
    val maxWallClockMs: Long? = null,
    val maxTotalCostUsd: Double? = null,
    val maxTotalTokens: Long? = null,
    val maxConsecutiveErrorsPerLane: Int = 3,
    val errorBackoffBaseMs: Long = 2_000L,
    val errorBackoffMaxMs: Long = 60_000L,
    val stagnationThreshold: Int = 3,                // 连续 N 步无工作区变更且信号/摘要哈希无变化
    val onStagnation: StagnationAction = StagnationAction.PAUSE_LANE,
    val unattendedApprovalPolicy: UnattendedApprovalPolicy = UnattendedApprovalPolicy.FAIL_CLOSED,
)

@Serializable
public enum class UnattendedApprovalPolicy {
    FAIL_CLOSED,                                     // 拒绝待审批操作并记录错误
    PAUSE_LANE_FOR_USER,                             // 挂起当前 Lane 并向 TUI/RPC 发通知等待人工介入
    ALLOW_BY_ROLE_CLI_POLICY,                        // 严格按角色显式配置的 cliPermission 执行（需已信任项目）
}
```

---

## 4. 典型循环拓扑映射验证

同一套 `LoopSpec` 模型无需新增任何特判代码，即可覆盖所有目标场景：

### 4.1 场景一：单会话自循环（会话结束自动开新会话）

- **结构**：`1` 条 Lane，节点 `work`，`sessionPolicy = FreshEveryStep`。
- **转移**：`OnSignal("DONE") -> StopRun`；`Always -> NextNode("work")`。
- **特点**：每轮会话干净启动，自动继承上一轮的 `StructuredPacket` 或工作区 `state.md`，避免长上下文衰减。

### 4.2 场景二：多角色轮转 + 条件回环（`A -> B -> C -> ... -> A -> B`）

以 `Planner(A) -> Coder(B) -> Reviewer(C)` 为例：
- **结构**：`1` 条 Lane，3 个节点 `plan` / `code` / `review`，`workspacePolicy = SharedCwd`。
- **转移**：
  - `plan`：`OnSignal("ALL_DONE") -> StopRun`，`Always -> code`
  - `code`：`OnVerifier(false) -> code`（单测挂了先自修），`Always -> review`
  - `review`：`OnSignal("REJECT") -> code`（打回修改），`OnSignal("APPROVE") -> plan`（进入下一个任务循环）
- **会话策略可选**：
  - 选 `FreshEveryStep`：每次换角色都开全新会话（最强防偏见、上下文最轻）。
  - 选 `StickyPerRole(rotateAboveContextRatio = 0.75)`：A、B、C 各自保留自己的会话记忆，超窗自动轮换。

### 4.3 场景三：`角色 A 会话自循环 + 角色 B 会话自循环`（多轨并行）

- **结构**：`2` 条并行 Lane，同时启动：
  - `Lane-A`：节点 `a_loop`（`role = A`，`Always -> a_loop`），`sessionPolicy = FreshEveryStep`，`workspacePolicy = GitWorktree(branchPrefix = "loop-a")`（或 `SharedCwd`）。
  - `Lane-B`：节点 `b_loop`（`role = B`，`Always -> b_loop`），`sessionPolicy = FreshEveryStep`，`workspacePolicy = ReadOnly`（如持续代码审计/监控）或 `GitWorktree(branchPrefix = "loop-b")`（独立开发线）。
- **协同方式**：
  - 两者互不阻塞地独立开新会话、独立推进步数；
  - `Lane-A` 完成阶段产出后可通过 `loop_post_mail(toLane = "lane-b", ...)` 或写 `Blackboard` 通知 `Lane-B`；
  - 若任一 Lane 发出 `StopRun` 或全局预算触顶，编排器统一收敛全部 Lane。

### 4.4 场景四：混合与嵌套拓扑

- **`[Coder <-> Reviewer 轮转]` + `[Docs/Audit 自循环]` 并行**：`Lane-1` 放 `code <-> review` 双节点环，`Lane-2` 放 `audit -> audit` 单节点自环。
- **阶段自收敛再交接（`A 自循环至 READY -> B 自循环至 PASS -> 回到 A`）**：节点 `A` 配 `OnSignal("READY") -> B` + `Always -> A`；节点 `B` 配 `OnSignal("PASS") -> A` + `Always -> B`。

---

## 5. 运行时执行模型与并发状态机

### 5.1 顶层与单轨状态机

```mermaid
stateDiagram-v2
    [*] --> IDLE
    IDLE --> RUNNING: start() / resume()
    RUNNING --> PAUSING: pause()
    PAUSING --> PAUSED: all active steps settled
    PAUSED --> RUNNING: resume() / stepOnce()
    RUNNING --> STOPPING: stop() / StopRun / guardrail
    PAUSED --> STOPPING: stop()
    STOPPING --> COMPLETED: graceful goal achieved
    STOPPING --> ABORTED: user cancel / abort
    STOPPING --> FAILED: unrecoverable error
    COMPLETED --> [*]
    ABORTED --> [*]
    FAILED --> [*]
```

每个 `Lane` 维护独立的子状态：`WAITING_START` / `PREPARING_STEP` / `RUNNING_SESSION` / `VERIFYING` / `COOLDOWN` / `PAUSED` / `COMPLETED` / `FAILED` / `ABORTED`，单 Lane 暂停或单步调试不影响其他并行 Lane。

### 5.2 单步执行精确时序（解决重入与会话轮换）

```mermaid
sequenceDiagram
    participant Orch as LoopOrchestrator
    participant Lane as LaneRunner
    participant Ledger as LoopLedgerStore
    participant Fac as SessionFactory
    participant Sess as AgentSession
    participant Eval as StepEvaluator

    Lane->>Orch: checkGuardrails() & awaitUnpaused()
    Lane->>Lane: acquireWorkspace() & peekMailbox()
    Lane->>Fac: acquireSession(laneId, roleSpec, sessionPolicy)
    Note over Fac,Sess: FreshEveryStep -> 新建 SessionManager(parentSession=prevFile)<br/>StickyPerRole -> 复用或超窗轮换
    Lane->>Ledger: append(StepStarted)
    Lane->>Sess: prompt(renderedPrompt)
    Note over Sess: 内部跑完 AgentLoop + 自动压缩 + 自动重试<br/>发射 AgentSettled 并退出 finally 释放 promptRunning
    Sess-->>Lane: prompt() 正常返回
    Lane->>Eval: extractOutcome(session, verifierSpec)
    Eval-->>Lane: StepOutcome + SessionStatsDelta
    Lane->>Ledger: append(StepCompleted, blackboardWrites, outgoingMails, ackedMails)
    Lane->>Orch: updateGlobalBudget(statsDelta)
    Lane->>Fac: releaseOrCloseSession(sessionPolicy)
    Lane->>Lane: resolveTransition(node, outcome)
```

### 5.3 共享底盘（`SharedLoopRuntime`）资源生命周期

为了避免每开启一个新会话就重复初始化 HTTP 客户端、OAuth 刷新器、模型目录、MCP 连接和 CLI 进程池，编排器引入 `SharedLoopRuntime`：

- **Run 级共享（一次创建，Run 结束统一释放）**：
  - `ApiRegistry`
  - `AuthManager`
  - `ModelRegistry`
  - `CliBackendRegistry`（含 `CliProcessPool`）
  - `SettingsManager`
  - `McpManager?`（按需共享连接，按角色白名单暴露对应工具子集）
  - `FileSystem`、`ProcessExecutor`
- **Step / Role 级独占（轻量创建与释放）**：
  - `SessionManager`（每个新会话一个独立 JSONL 文件）
  - `Agent` 与 `AgentSession`（退出或轮换时仅 `dispose()` 该会话，**绝不关闭共享底盘**；注意需确保 [PiSdk.kt](file:///F:/Github/KMP-Pi/pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/sdk/PiSdk.kt#L540-L545) 外部传入 `apiRegistry` / `mcpManager` / `cliBackendRegistry` 时，`AgentSession.close()` 仅关闭自有资源而不误关外部共享实例——这是实现 Phase 1 时要显式守住的一条不变量）。

### 5.4 `CliProcessPool` 并行隔离改造

针对 [CliProcessPool.kt](file:///F:/Github/KMP-Pi/pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/process/CliProcessPool.kt#L22-L90) 的最小侵入式扩展：

```kotlin
public data class ProcessKey(
    val providerId: String,
    val normalizedCwd: String,
    val configFingerprint: String,
    val isolationKey: String? = null, // 默认 null 保持现有单会话行为完全不变；并行 Lane 传入 laneId
)
```

- 在驱逐兄弟槽时，增加 `k.isolationKey == key.isolationKey` 约束，使不同 Lane 拥有互不干扰的 warm process 槽位。
- 在 `CliTurnRuntimeContext` 中透传可选 `processIsolationKey: String? = null`，由 `AcpCliDriver`、`ClaudeStreamJsonDriver`、`CodexAppServerDriver` 写入 `ProcessKey`。

### 5.5 人工介入（Pause / StepOnce / Inject）

- **`pause(laneId?)`**：默认优雅暂停——等待当前 `session.prompt()` 结算并写入 `StepCompleted` 后挂起；支持 `immediate = true` 立即调用 `session.abort()`。
- **`stepOnce(laneId)`**：将暂停中的 Lane 放行 1 步，步末自动重新进入 `PAUSED`（用于调试复杂多角色流程）。
- **`inject(laneId, text, immediateSteer)`**：
  - `immediateSteer = true` 且 Lane 正在执行：直接调用活跃会话的 `session.steer(text)` 实现中途纠偏；
  - 否则写入该 Lane 的人工指令队列，并记入账本，在下一轮开新会话时作为最高优先级 `<human_directive>` 注入 prompt。

---

## 6. 持久化账本与断点续跑

### 6.1 存储布局

```text
<sessionDir>/
  2026-12-26T13-30-00Z_<sessionId1>.jsonl    # 普通 Pi v3 会话（单步会话仍完全兼容现有工具）
  2026-12-26T13-32-10Z_<sessionId2>.jsonl    # parentSession -> sessionId1.jsonl
  loops/
    <runId>.jsonl                            # 编排层 append-only 事件溯源账本
    <runId>/
      handoff-<laneId>-<step>.json           # 可选交接文件（供 CLI 后端与人工审计）
```

同时，每轮开启的子会话 JSONL 中追加一条 `CustomEntry("pi.loop.step", { runId, laneId, nodeId, roleId, stepIndex })`，实现 **Run <-> Session 双向可追溯**。

### 6.2 `LoopLedgerEntry`（事件溯源记录）

```kotlin
@Serializable
@JsonClassDiscriminator("type")
public sealed interface LoopLedgerEntry {
    public val seq: Long
    public val timestamp: String

    @Serializable @SerialName("run_created")
    public data class RunCreated(
        override val seq: Long,
        override val timestamp: String,
        val runId: String,
        val cwd: String,
        val spec: LoopSpec,
    ) : LoopLedgerEntry

    @Serializable @SerialName("step_started")
    public data class StepStarted(
        override val seq: Long,
        override val timestamp: String,
        val laneId: String,
        val stepIndex: Int,
        val nodeId: String,
        val roleId: String,
        val sessionId: String,
        val sessionFile: String?,
        val workspacePath: String,
        val rotatedNewSession: Boolean,
    ) : LoopLedgerEntry

    @Serializable @SerialName("step_completed")
    public data class StepCompleted(
        override val seq: Long,
        override val timestamp: String,
        val laneId: String,
        val stepIndex: Int,
        val nodeId: String,
        val roleId: String,
        val outcome: StepOutcome,
        val nextTarget: TransitionTarget,
        val tokenDelta: SessionTokenStats,
        val costDeltaUsd: Double,
        val workspaceFingerprint: String?,
        val ackedMailIds: List<String> = emptyList(),
    ) : LoopLedgerEntry

    @Serializable @SerialName("blackboard_updated")
    public data class BlackboardUpdated(
        override val seq: Long,
        override val timestamp: String,
        val key: String,
        val value: String,
        val authorLaneId: String,
        val version: Long,
    ) : LoopLedgerEntry

    @Serializable @SerialName("mailbox_posted")
    public data class MailboxPosted(
        override val seq: Long,
        override val timestamp: String,
        val message: MailboxMessage,
    ) : LoopLedgerEntry

    @Serializable @SerialName("directive_injected")
    public data class DirectiveInjected(
        override val seq: Long,
        override val timestamp: String,
        val laneId: String,
        val text: String,
        val consumedAtStep: Int? = null,
    ) : LoopLedgerEntry

    @Serializable @SerialName("run_status_changed")
    public data class RunStatusChanged(
        override val seq: Long,
        override val timestamp: String,
        val status: LoopRunStatus,
        val reason: String? = null,
    ) : LoopLedgerEntry
}
```

### 6.3 崩溃恢复与幂等续跑（`resume(runId)`）

重放 `<runId>.jsonl` 重建 `LoopRunState` 时，对每种崩溃边界有确定性处理：
- **已完成步（有 `StepStarted` + `StepCompleted`）**：直接推进该 Lane 的游标到 `nextTarget`，累加花费与黑板/邮箱状态，绝不重复执行。
- **半途中断步（有 `StepStarted` 但无 `StepCompleted`）**：
  - 打开该步对应的 `sessionFile` 检查最后一条消息；
  - 若 `SessionPolicy == FreshEveryStep`，标记中断步为 `INTERRUPTED` 并开启全新重试会话（保留 `parentSession` 指向中断会话以便排查），未 ack 的 Mailbox 消息重新可见；
  - 若 `SessionPolicy == StickyPerRole`，可直接在该会话断点继续或按配置重开该步。

---

## 7. 安全边界与无人值守治理

1. **项目信任门控**：
   - 全局预设存放于 `~/.pi/agent/loops/*.json`，默认受信任；
   - 项目预设存放于 `<cwd>/.pi/loops/*.json`，将其纳入 [ProjectTrustStore.detectProjectConfigFiles](file:///F:/Github/KMP-Pi/pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/resources/ProjectTrust.kt#L197-L208) 检测范围；
   - 未信任项目中：禁止自动运行 `StepVerifierSpec.ShellCommand`，禁止角色覆写 `cliPermission` 为 `AUTO` / `YOLO`，强制回退安全基线。
2. **只读工作区硬约束**：
   - `WorkspacePolicy.ReadOnly` 不仅靠提示词约束，而是在创建 `AgentSession` 时直接从工具集中剥离 `write`、`edit`、`bash`、`powershell`（及未标记只读的 MCP 写工具），外部 CLI 后端同步降级到 `CliPermissionPolicy.PLAN`。
3. **防空转与烧钱熔断**：
   - 每步计算轻量工作区指纹（如修改文件列表哈希或 `git status --porcelain` 哈希）+ `(signal, summaryHash)`；
   - 连续 `stagnationThreshold` 步指纹无变化时触发 `StagnationAction`（默认 `PAUSE_LANE` 并发告警事件），避免死循环消耗大量 token。
   - 预算检查在 **每步开始前与结束后** 双重执行，触顶时优雅停止所有 Lane 并完整落盘账本。

---

## 8. 配置格式、SDK DSL 与三端接入

### 8.1 声明式 JSON 配置示例

#### 示例 A：单会话自循环（每轮自动开新会话）
```json
{
  "schemaVersion": 1,
  "id": "self-refine",
  "goal": "逐个修复 TODO.md 中的剩余任务，每轮解决一项并确保 pitest 通过",
  "roles": {
    "worker": {
      "id": "worker",
      "name": "Worker",
      "modelSpec": "openai/gpt-5",
      "promptTemplate": "目标：{{goal}}\n当前轮次：#{{step}}\n上一轮交接：\n{{handoff}}\n完成后调用 loop_yield(signal='CONTINUE' 或 'DONE')。"
    }
  },
  "lanes": [
    {
      "id": "main",
      "entryNodeId": "work",
      "sessionPolicy": { "kind": "fresh_every_step" },
      "maxSteps": 10,
      "nodes": {
        "work": {
          "id": "work",
          "roleId": "worker",
          "transitions": [
            { "when": "signal", "signal": "DONE", "target": { "type": "stop_run", "reason": "all_tasks_done" } },
            { "when": "always", "target": { "type": "next_node", "nodeId": "work" } }
          ]
        }
      }
    }
  ],
  "guardrails": { "maxTotalSteps": 10, "maxTotalCostUsd": 5.0 }
}
```

#### 示例 B：多角色循环（`Planner -> Coder -> Reviewer -> Planner`，打回重做）
```json
{
  "schemaVersion": 1,
  "id": "plan-code-review",
  "goal": "按计划迭代实现并审查模块重构",
  "roles": {
    "planner": { "id": "planner", "name": "Planner", "enabledTools": ["read", "grep", "find", "ls"], "promptTemplate": "规划下一步最小可验证改动...\n{{handoff}}" },
    "coder":   { "id": "coder",   "name": "Coder",   "enabledTools": ["read", "write", "edit", "bash", "grep", "find", "ls"], "promptTemplate": "按计划实现并自测...\n{{handoff}}" },
    "reviewer":{ "id": "reviewer","name": "Reviewer","enabledTools": ["read", "grep", "find", "ls", "bash"], "promptTemplate": "严格审查改动，通过发 APPROVE，打回发 REJECT...\n{{handoff}}" }
  },
  "lanes": [
    {
      "id": "pipeline",
      "entryNodeId": "plan",
      "sessionPolicy": { "kind": "fresh_every_step" },
      "workspacePolicy": { "kind": "shared_cwd" },
      "nodes": {
        "plan": {
          "id": "plan", "roleId": "planner",
          "transitions": [
            { "when": "signal", "signal": "ALL_DONE", "target": { "type": "stop_run", "reason": "completed" } },
            { "when": "always", "target": { "type": "next_node", "nodeId": "code" } }
          ]
        },
        "code": {
          "id": "code", "roleId": "coder",
          "verifier": { "type": "shell", "command": "pitest", "timeoutMs": 120000 },
          "transitions": [
            { "when": "verifier", "passed": false, "target": { "type": "next_node", "nodeId": "code" } },
            { "when": "always", "target": { "type": "next_node", "nodeId": "review" } }
          ]
        },
        "review": {
          "id": "review", "roleId": "reviewer",
          "transitions": [
            { "when": "signal", "signal": "REJECT", "target": { "type": "next_node", "nodeId": "code" } },
            { "when": "signal", "signal": "APPROVE", "target": { "type": "next_node", "nodeId": "plan" } },
            { "when": "always", "target": { "type": "pause_lane", "reason": "ambiguous_review" } }
          ]
        }
      }
    }
  ]
}
```

#### 示例 C：多轨并行自循环（`角色 A 会话自循环 + 角色 B 会话自循环`）
```json
{
  "schemaVersion": 1,
  "id": "dual-self-loops",
  "goal": "角色 A 持续实现功能，角色 B 持续巡检安全与回归测试并通过信箱反馈",
  "roles": {
    "builder": { "id": "builder", "name": "Role-A Builder", "promptTemplate": "目标：{{goal}}\n来自 Role-B 的最新反馈：\n{{mailbox}}\n上一轮交接：\n{{handoff}}" },
    "auditor": { "id": "auditor", "name": "Role-B Auditor", "enabledTools": ["read", "grep", "find", "ls"], "promptTemplate": "持续审查最新代码与测试风险，发现问题请发邮件给 lane-a。\n{{handoff}}" }
  },
  "lanes": [
    {
      "id": "lane-a",
      "entryNodeId": "build",
      "sessionPolicy": { "kind": "fresh_every_step" },
      "workspacePolicy": { "kind": "git_worktree", "branchPrefix": "pi-role-a" },
      "nodes": {
        "build": {
          "id": "build", "roleId": "builder",
          "transitions": [
            { "when": "signal", "signal": "DONE", "target": { "type": "stop_lane", "reason": "build_done" } },
            { "when": "always", "target": { "type": "next_node", "nodeId": "build" } }
          ]
        }
      }
    },
    {
      "id": "lane-b",
      "entryNodeId": "audit",
      "sessionPolicy": { "kind": "fresh_every_step" },
      "workspacePolicy": { "kind": "read_only" },
      "stepCooldownMs": 5000,
      "nodes": {
        "audit": {
          "id": "audit", "roleId": "auditor",
          "transitions": [
            { "when": "signal", "signal": "DONE", "target": { "type": "stop_lane", "reason": "audit_done" } },
            { "when": "always", "target": { "type": "next_node", "nodeId": "audit" } }
          ]
        }
      }
    }
  ]
}
```

### 8.2 Kotlin SDK 构造 DSL（语法糖）

对常见模式提供零样板快捷工厂（底层统一编译成 `LoopSpec`）：
- `LoopPresets.selfLoop(goal, role, maxSteps, sessionPolicy)`
- `LoopPresets.roleCycle(goal, roles = listOf(A, B, C), sessionPolicy)`
- `LoopPresets.parallelSelfLoops(goal, tracks = listOf(trackA, trackB))`
- `loopSpec(id, goal) { role(...) ; lane(...) { node(...) { ... } } }`

### 8.3 三端接口设计

#### 1. CLI 子命令（`dev.pi.coding.cli`）
```text
pi loop self [--max-steps N] [--max-cost USD] [--mode text|json|tui] "<goal>"
pi loop run <spec.json> [--mode text|json|tui] [--paused]
pi loop resume <runId> [--mode text|json|tui]
pi loop list [--json]
pi loop status <runId> [--json]
```

#### 2. RPC 协议扩展（[RpcMode.kt](file:///F:/Github/KMP-Pi/pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/modes/RpcMode.kt)）
- 新增命令：`loop_start`、`loop_resume`、`loop_pause`、`loop_step_once`、`loop_inject`、`loop_stop`、`loop_get_state`。
- 事件推送：所有 `LoopEvent` 序列化为 NDJSON，包含 `type`、`runId`、`laneId`、`roleId`、`stepIndex` 字段，底层 `AgentSessionEvent` 透传时自动携带 `laneId` 前缀封装，不破坏原有单会话 RPC 协议兼容性。

#### 3. Interactive TUI（[InteractiveMode.kt](file:///F:/Github/KMP-Pi/pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/modes/interactive/InteractiveMode.kt)）
- **单 Lane 视图**：
  - 顶栏/底栏新增 Loop Status Badge：`[Loop #3/10 · Role: Reviewer · $0.42 · RUNNING]`；
  - 每次开启新会话时在对话流插入清晰分隔条：`──── Step #4 · Coder (new session: 019b...a4) ────`；
  - 输入框支持 `/loop pause`、`/loop resume`、`/loop step`、`/loop stop` 及直接输入纠偏指令。
- **多 Lane 并行视图（如 `A 自循环 + B 自循环`）**：
  - 右侧 Inspector（或窄屏顶部紧凑栏）渲染 Lane 列表（状态点 + 轨道名 + 当前角色 + 步数 + 未读告警数）；
  - 支持快捷键切换当前聚焦的 Lane 实时输出，后台 Lane 独立缓冲并在切换时平滑渲染最新上下文。

---

## 9. 代码布局、最小侵入点与实施路线

### 9.1 新增文件布局（`pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/loop/`）

```text
dev/pi/coding/loop/
  LoopTypes.kt               # LoopSpec, RoleSpec, LaneSpec, LoopNode, TransitionRule, SessionPolicy, Guardrails
  LoopPresets.kt             # selfLoop / roleCycle / parallelSelfLoops 快捷工厂 + Kotlin DSL
  LoopEvents.kt              # LoopEvent, LoopRunSnapshot, LaneSnapshot, JSONL wire serializer
  LoopLedger.kt              # LoopLedgerEntry + append-only JSONL 读写与重放状态构建
  LoopSharedState.kt         # Blackboard + 两阶段 Mailbox（peek/ack）
  LoopHandoff.kt             # Prompt 模板渲染 + 三种 HandoffPolicy 实现
  StepEvaluator.kt           # 内置 loop_yield 工具 + 文本/文件标记解析 + StepVerifier 执行
  WorkspaceManager.kt        # SharedCwd / ReadOnly 工具过滤 / ExclusiveLock / GitWorktree 管理
  SharedLoopRuntime.kt       # 共享底盘 + 轻量级 AgentSession 工厂
  LoopOrchestrator.kt        # 顶层调度器、多 Lane 协程执行、护栏、pause/resume/step/inject/stop
  LoopConfigLoader.kt        # 加载 ~/.pi/agent/loops 与 .pi/loops + ProjectTrust 安全过滤
  LoopCli.kt                 # `pi loop ...` CLI 子命令实现
```

### 9.2 对现有代码的最小改动清单

| 现有文件 | 改动内容 | 风险评估 |
| --- | --- | --- |
| [CliProcessPool.kt](file:///F:/Github/KMP-Pi/pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/process/CliProcessPool.kt#L22-L90) | `ProcessKey` 增加默认参数 `isolationKey: String? = null`，驱逐逻辑比对 `isolationKey` | 极低（向后兼容） |
| [CliTurnRunner.kt](file:///F:/Github/KMP-Pi/pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/session/CliTurnRunner.kt#L32-L48) + 3 个 Driver | `CliTurnRuntimeContext` 透传可选 `processIsolationKey` | 极低 |
| [PiSdk.kt](file:///F:/Github/KMP-Pi/pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/sdk/PiSdk.kt#L540-L545) / [AgentSession.kt](file:///F:/Github/KMP-Pi/pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/runtime/AgentSession.kt#L1831-L1841) | 明确资源所有权：`close()` 仅关闭本 `AgentSession` 自有资源，不关闭外部注入共享的 `mcpManager` / `cliBackendRegistry` | 低（需补单测守卫） |
| [ProjectTrust.kt](file:///F:/Github/KMP-Pi/pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/resources/ProjectTrust.kt#L197-L208) | `detectProjectConfigFiles` 增加 `.pi/loops/` 检测 | 极低 |
| [CliArgs.kt](file:///F:/Github/KMP-Pi/pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/cli/CliArgs.kt) / [Main.kt](file:///F:/Github/KMP-Pi/pi-coding-agent/src/jvmMain/kotlin/dev/pi/coding/cli/Main.kt#L78-L90) | 增加 `pi loop` 子命令分发 | 低 |
| [RpcMode.kt](file:///F:/Github/KMP-Pi/pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/modes/RpcMode.kt) / [InteractiveMode.kt](file:///F:/Github/KMP-Pi/pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/modes/interactive/InteractiveMode.kt) | Phase 3 接入 RPC `loop_*` 指令与 TUI Loop 视图 | 中（独立阶段交付） |

### 9.3 分阶段实施与验证计划

| 阶段 | 交付范围 | 核心验证点（`commonTest` + `pitest`） |
| --- | --- | --- |
| **Phase 1：单轨核心闭环** | `LoopTypes`、`LoopPresets`、`LoopLedger`、`LoopHandoff`、`StepEvaluator`（含 `loop_yield` + 文本标记 + Shell Verifier）、`SharedLoopRuntime`、`LoopOrchestrator`（单 Lane）、`pi loop self/run/resume` | 1. 单会话自循环每轮生成独立 JSONL 且 `parentSession` 链完整<br>2. `A -> B -> C -> A` 轮转 + `REJECT` 打回 + Verifier 失败重跑<br>3. `FreshEveryStep` vs `StickyPerRole` 上下文隔离与按阈值轮换<br>4. 模拟中途崩溃后 `resume(runId)` 幂等续跑<br>5. 预算/最大步数/连续报错退避/停滞检测全部触发准确 |
| **Phase 2：多轨并发与协同** | 多 Lane 并发调度、`Blackboard` + 两阶段 `Mailbox`、`WorkspaceManager`（`ReadOnly` / `ExclusiveLock` / `GitWorktree`）、`CliProcessPool.ProcessKey.isolationKey`、`ProjectTrust` 门控 | 1. `A 自循环 + B 自循环` 并发推进互不阻塞，共享底盘零误关<br>2. Mailbox 崩溃重放不丢消息且不重复消费<br>3. `ReadOnly` 轨道无法调用写工具；未信任项目 `.pi/loops/` 拒绝执行 shell verifier<br>4. 并行 CLI 后端不同 `isolationKey` 不串行竞争/不互驱逐 |
| **Phase 3：交互与控制面** | `pause` / `resume` / `stepOnce` / `inject`、RPC `loop_*` 命令集与事件流、TUI 单轨分隔条与多轨 Inspector 焦点切换 | 1. `VirtualTerminal` TUI 集成测试验证多轨切换、分隔条、暂停与人工插话<br>2. `RpcMode` 协议端到端测试<br>3. 全平台编译测试 `pitest all`（JVM + Android + Native + JS）通过 |
