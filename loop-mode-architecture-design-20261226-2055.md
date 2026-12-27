# KMP-Pi 循环模式架构设计方案（TUI + 并行多泳道）

- 文档版本：v1.0
- 创建时间：2026-12-26 20:55 (+08:00)
- 目标仓库：`F:\Github\KMP-Pi`
- 核心入口：交互式 TUI（`/loop` 与 `InteractiveMode`）
- 核心能力：新会话自动衔接自循环、多角色轮转/流水线循环（`A -> B -> C -> A -> B`）、并行多泳道自循环（`A* || B*`）及任意嵌套组合

---

## 1. 目标与边界

### 1.1 要解决的场景

本方案为 KMP-Pi 引入跨会话、多角色、可并行的循环编排架构，覆盖四类核心运行形态：

1. **单角色新会话自循环**：当前会话结束后自动开启全新 `SessionManager` 会话继续执行，避免长对话上下文腐化，直到满足停止条件或触达预算上限。
2. **多角色流水线与轮转循环**：支持 `A -> B -> C -> A -> B` 轮转、初始化加循环（`Init -> (B -> C)*`），以及按角色输出信号触发条件打回（如 `Reviewer` 返回 `NEEDS_FIX` 时回到 `Coder`）。
3. **并行多泳道自循环（核心）**：多个角色泳道同时独立运行各自的会话自循环（例如 `Lane A` 跑 `Coder` 自循环，`Lane B` 跑 `Reviewer` 或 `Tester` 自循环），通过持久化黑板交换信息，并在必要时使用独立 `git worktree` 隔离文件写入。
4. **嵌套阶段循环**：支持 `A` 自循环达标后再进入 `B` 自循环，再循环回 `A`（即 `(A* -> B*)*`），以及“并行探索 -> 单角色汇总 -> 下一轮循环”等组合拓扑。

### 1.2 设计目标

1. **TUI 头等支持**：在 `InteractiveMode` 中原生提供 `/loop` 命令、配置向导、多泳道标签栏、独立泳道实时转录视图、跨泳道总览时间线、分栏 Inspector 状态面板、中途引导（steer）与优雅停止。
2. **纯 KMP 核心引擎**：编排引擎位于 `commonMain`，不依赖任何 TUI 类型。后续可直接复用到 `--mode json`、`--mode rpc`、CLI 无人值守模式和 Kotlin SDK。
3. **兼容双执行后端**：同时兼容 KMP-Pi 本地 HTTP/SDK 模型与 `:pi-cli-backend` 外部 CLI 后端（`codex-cli`、`claude-cli`、`agy-cli`、`acp-*`）。
4. **可恢复与可控成本**：每次循环落盘追加式检查点日志（`ledger.jsonl`），支持硬预算熔断、外部命令验收闸门和进程中断后的续跑。

### 1.3 非目标（第一阶段不做）

- 不做跨机器分布式集群调度，聚焦单机多协程并发与本地 `git worktree` 隔离。
- 不把循环调度逻辑下沉到 `:pi-agent-core` 的 `AgentLoop`（该层只负责单个请求内的工具调用循环）。
- 不做图形化拖拽节点编辑器；TUI 内提供快速预设向导，复杂拓扑通过项目或全局 JSON 模板加载。

---

## 2. 分层架构与模块边界

### 2.1 在 KMP-Pi 现有分层中的位置

KMP-Pi 当前运行时已明确分为两层：

- `:pi-agent-core`（`dev.pi.agent.AgentLoop`）：单次 `prompt` 内的多轮 LLM 流与工具调用循环。
- `:pi-coding-agent`（`dev.pi.coding.runtime.AgentSession`）：单个会话的完整生命周期，持有 1 个 `Agent` 与 1 个 `SessionManager`，通过 `sessionLock` 与 `promptRunning` 强制单会话串行执行。

循环编排器作为第三层架在 `AgentSession` 之上，负责跨会话创建、角色装配、拓扑调度、并行泳道管理、黑板存储和事件多路复用：

```text
+-----------------------------------------------------------------------+
|  Presentation / Entry Layer                                           |
|  InteractiveMode (TUI /loop)   |   CLI / Print / JSON   |   RPC / SDK |
+--------------------------------+------------------------+-------------+
                                 | LoopHandle + Flow<LoopEvent>
                                 v
+-----------------------------------------------------------------------+
|  Loop Orchestrator Layer  (dev.pi.coding.loop, pure commonMain)       |
|  +-----------------------+  +--------------------+  +---------------+ |
|  | TopologyExecutor      |  | LaneScheduler      |  | Budget &      | |
|  | Step/Seq/Repeat/      |  | Coroutine lanes +  |  | StopEvaluator | |
|  | Switch/Parallel       |  | WorkspaceAllocator |  | + Verifier    | |
|  +-----------+-----------+  +---------+----------+  +-------+-------+ |
|              |                        |                     |         |
|  +-----------v------------------------v---------------------v-------+ |
|  | LoopStore (run.json, ledger.jsonl, blackboard/, lanes/)          | |
|  +--------------------------------+---------------------------------+ |
+-----------------------------------|-----------------------------------+
                                    | LoopSessionFactory (per lane / per step)
                                    v
+-----------------------------------------------------------------------+
|  Existing Runtime Layer (dev.pi.coding.runtime / sdk / session)       |
|  AgentSession  +  SessionManager (v3 JSONL)  +  RoutingAgentTurnRunner|
+------------------------+-----------------------------+----------------+
                         |                             |
                         v                             v
         Shared Read-Only / Auth / Models     Per-Lane CliBackendRegistry
         (AuthManager, ModelRegistry,         (isolated CliProcessPool,
          SettingsManager, shared McpManager)  shared discovery cache)
```

### 2.2 Gradle 模块落点

按 `settings.gradle.kts` 当前结构，`:pi-coding-agent` 同时包含 `runtime`、`sdk`、`modes` 和 `cli`（不存在独立的 `:pi-cli` 模块）。为避免循环依赖和额外构建开销：

- 核心循环引擎放在 `:pi-coding-agent` 的 `src/commonMain/kotlin/dev/pi/coding/loop/`。
- TUI 循环视图与控制器放在 `:pi-coding-agent` 的 `src/commonMain/kotlin/dev/pi/coding/modes/interactive/loop/`。
- 所有 `dev.pi.coding.loop.*` 代码严禁引用 `dev.pi.tui.*` 或 `dev.pi.coding.modes.interactive.*`。如果未来拆分 `:pi-cli`，`dev.pi.coding.loop` 可零改动提取为独立模块。

### 2.3 拓扑建模选型：结构化组合子 AST vs 自由有向图

| 对比维度 | 方案 A：自由有向图（Nodes + Edges + 多 Token） | 方案 B：结构化组合子 AST + 条件路由（采用） |
| --- | --- | --- |
| 并发与取消安全 | 多 Token 在共享图上并发移动，易产生孤儿协程与死锁 | 与 Kotlin 结构化并发（`coroutineScope` + `async`）一一对应，中止和超时自动回收所有子泳道与子进程 |
| 非法状态防护 | 需要额外图校验防止悬空边、不可达节点、零工作死循环 | 类型系统直接保证结构闭合，非法拓扑不可构造 |
| TUI 展示与恢复 | 并发多游标难映射为简洁进度栏 | 树路径游标（如 `root/par/lane-A/repeat#4/step-coder`）清晰可读，易于渲染和断点恢复 |
| 表达力 | 支持任意 `goto` 跳转 | `Step`、`Sequence`、`Repeat`、`Switch`、`Parallel` 覆盖全部目标模式 |

本方案采用**方案 B**，并在配置层和 TUI 向导层提供高层 Preset（`self`、`ring`、`parallel`、`phased`），自动编译为 `LoopNode` AST。

---

## 3. 核心领域模型

将“谁在做”、“何时开新会话”、“怎么编排”、“何时停下”拆为 4 个独立模型，避免模式枚举与布尔开关组合爆炸。

### 3.1 角色定义 (`RoleSpec`)

```kotlin
package dev.pi.coding.loop

import dev.pi.ai.model.ThinkingLevel
import dev.pi.cli.config.CliPermissionPolicy
import kotlinx.serialization.Serializable

@Serializable
public enum class WorkspaceAccess {
    READ_ONLY,
    READ_WRITE,
}

@Serializable
public data class RoleSpec(
    val id: String,
    val displayName: String = id,
    val modelSpec: String? = null,                  // 例如 "openai/gpt-5.4"、"cli-codex/default"
    val provider: String? = null,
    val cliBackend: String? = null,
    val thinkingLevel: ThinkingLevel? = null,
    val systemPrompt: String? = null,
    val appendSystemPrompt: List<String> = emptyList(),
    val tools: List<String>? = null,                // null 表示继承默认；READ_ONLY 角色默认裁剪写工具
    val cliPermission: CliPermissionPolicy? = null, // 例如 Reviewer 用 PLAN，Coder 用 ACCEPT_EDITS/YOLO
    val workspaceAccess: WorkspaceAccess = WorkspaceAccess.READ_WRITE,
    val defaultPromptTemplate: String = "",
    val maxTurnsHint: Int? = null,
)
```

### 3.2 会话生命周期策略 (`SessionPolicy`)

把“会话是否重开”与角色解耦，让同一角色既能每轮自动开全新会话，也能在必要时按预算滚动新建会话：

```kotlin
@Serializable
public sealed interface SessionPolicy {
    /** 每进入一次 Step 自动创建全新 SessionManager 会话，parentSession 指向同泳道上一轮会话 */
    @Serializable
    public data object FreshEachRun : SessionPolicy

    /** 复用泳道内同角色的当前会话，达到次数或估算上下文 token 上限时自动切新会话 */
    @Serializable
    public data class ReuseWithRollover(
        val maxRunsPerSession: Int = 5,
        val maxContextTokens: Long? = null,
    ) : SessionPolicy

    /** 每次从指定基线会话/节点 fork 出干净会话执行 */
    @Serializable
    public data class ForkFromCheckpoint(
        val baseSessionFile: String,
        val entryId: String? = null,
    ) : SessionPolicy
}
```

### 3.3 可组合拓扑原语 (`LoopNode`)

```kotlin
@Serializable
public enum class WorkspaceIsolation {
    /** 共享主工作目录；多个 READ_WRITE 并行泳道同时选 SHARED 时启动前校验拒绝 */
    SHARED,
    /** 为该泳道创建独立 git worktree 与分支，互不干扰 */
    GIT_WORKTREE,
}

@Serializable
public enum class JoinPolicy {
    /** 等待所有并行泳道自然结束 */
    WAIT_ALL,
    /** 任一泳道达成 DONE 后，优雅取消其余泳道 */
    CANCEL_ON_FIRST_DONE,
    /** 任一泳道非预期失败时立即取消其余泳道 */
    FAIL_FAST,
}

@Serializable
public data class LaneSpec(
    val id: String,
    val label: String = id,
    val body: LoopNode,
    val workspaceIsolation: WorkspaceIsolation = WorkspaceIsolation.SHARED,
    val worktreeBranchPrefix: String? = null,
    val budgetOverride: LoopBudget? = null,
)

@Serializable
public sealed interface LoopNode {
    public val id: String

    @Serializable
    public data class Step(
        override val id: String,
        val roleId: String,
        val promptTemplate: String? = null,
        val sessionPolicy: SessionPolicy = SessionPolicy.FreshEachRun,
        val inputSlots: List<String> = emptyList(),   // 从黑板注入哪些槽位
        val outputSlot: String? = null,               // 本步产出写入黑板哪个槽位
        val requireExplicitReport: Boolean = false,   // 是否要求显式回传 StepOutcome
    ) : LoopNode

    @Serializable
    public data class Sequence(
        override val id: String,
        val nodes: List<LoopNode>,
    ) : LoopNode

    @Serializable
    public data class Repeat(
        override val id: String,
        val body: LoopNode,
        val stopPolicy: StopPolicy = StopPolicy(),
        val cooldownMs: Long = 0L,
    ) : LoopNode

    @Serializable
    public data class Switch(
        override val id: String,
        val sourceSlot: String? = null,               // null 表示取同泳道上一步的 StepOutcome.signal
        val cases: Map<String, LoopNode>,
        val defaultNode: LoopNode? = null,
    ) : LoopNode

    @Serializable
    public data class Parallel(
        override val id: String,
        val lanes: List<LaneSpec>,
        val joinPolicy: JoinPolicy = JoinPolicy.WAIT_ALL,
    ) : LoopNode
}
```

#### 典型场景映射到 `LoopNode`

| 用户场景 | 编译后的 `LoopNode` 拓扑 |
| --- | --- |
| 新会话结束自动开新会话自循环 | `Repeat(Step("worker", FreshEachRun))` |
| `A -> B -> C -> A -> B` 轮转循环 | `Repeat(Sequence(Step("A"), Step("B"), Step("C")))` |
| 先规划再 `Coder <-> Reviewer` 循环 | `Sequence(Step("planner"), Repeat(Sequence(Step("coder"), Step("reviewer")), stopOn = "APPROVED"))` |
| **并行 `A 自循环 + B 自循环`** | `Parallel(Lane("A", Repeat(Step("A"))), Lane("B", Repeat(Step("B"))))` |
| **嵌套 `A 自循环 -> B 自循环`** | `Repeat(Sequence(Repeat(Step("A")), Repeat(Step("B"))))` |
| 并行双轨探索后汇总评审 | `Repeat(Sequence(Parallel(Lane("A", Step("A")), Lane("B", Step("B"))), Step("judge")))` |

### 3.4 交接信号、预算与停止策略 (`StepOutcome` / `StopPolicy`)

```kotlin
@Serializable
public enum class StepStatus {
    CONTINUE, // 正常完成本轮，继续后续循环
    DONE,     // 声称达成目标，进入退出或验收闸门检查
    RETRY,    // 主动要求重试当前阶段
    BLOCKED,  // 需要人工介入或等待外部依赖
    FAILED,   // 执行失败（API 错误、超时、进程异常等）
}

@Serializable
public data class StepOutcome(
    val status: StepStatus,
    val signal: String? = null,                // 路由键，如 "APPROVED" / "NEEDS_FIX" / "DONE"
    val summary: String,                       // 注入下一轮的精简摘要
    val nextInstructions: String? = null,      // 写给下一轮角色的具体行动建议
    val artifactPaths: List<String> = emptyList(),
)

@Serializable
public data class LoopBudget(
    val maxIterations: Int = 20,
    val maxTotalTokens: Long? = null,
    val maxTotalCostUsd: Double? = null,
    val maxWallTimeMs: Long? = null,
    val perStepTimeoutMs: Long = 15 * 60_000L,
    val maxConsecutiveFailures: Int = 3,
)

@Serializable
public data class StopPolicy(
    val budget: LoopBudget = LoopBudget(),
    val stopOnSignals: Set<String> = setOf("DONE", "APPROVED"),
    val stopOnNoProgressRounds: Int? = 2,      // 连续 N 轮无 git diff 且无黑板槽位变更时停止
    val verifierCommand: String? = null,       // 声称 DONE 时先在对应工作区跑校验命令
    val confirmBeforeNextIteration: Boolean = false,
)
```

### 3.5 显式三级状态机

为避免出现 `isRunning` / `isPaused` / `isStopping` 多个布尔位不同步的问题，运行态统一用密封状态表示：

```kotlin
@Serializable
public enum class LoopRunState {
    IDLE,
    RUNNING,
    PAUSING,        // 已请求暂停，等待各泳道当前 Step 自然收尾
    PAUSED,         // 所有泳道停在安全边界，可 resume 或 steer
    STOPPING,       // 正在优雅停机或强制中断
    COMPLETED,      // 满足停止条件正常结束
    BUDGET_REACHED, // 触达轮次/Token/费用/时长上限
    FAILED,         // 触发连续失败熔断或不可恢复异常
    CANCELLED,      // 用户主动中止
}

@Serializable
public enum class LaneRunState {
    PENDING,
    RUNNING_STEP,
    VERIFYING,      // 正在执行 verifierCommand
    COOLDOWN,       // 等待 cooldownMs
    WAITING_INPUT,  // 正在等待 TUI 弹窗确认/审批
    PAUSED,
    COMPLETED,
    FAILED,
    CANCELLED,
}
```

---

## 4. 并行多泳道执行与 KMP-Pi 源码级约束改造

并行自循环（例如 `Lane A: Coder*` 与 `Lane B: Reviewer*` 同时运行）在 KMP-Pi 现有代码上会直接撞到 5 个具体边界。设计阶段必须把它们全部解决，而不是写完再打补丁。

### 4.1 约束 1：`AgentSession` 严格单活，不能跨泳道共享

现状：`AgentSession`（`pi-coding-agent/.../runtime/AgentSession.kt`）用 `sessionLock` + `promptRunning` 强制同一实例一次只能运行一个 `prompt`。

方案：引入 `LoopRuntimeResources` + `LoopSessionFactory`：

- **跨泳道共享（线程安全/只读基础设施）**：`AuthManager`、`ModelRegistry`、`SettingsManager`、`FileSystem`、`ProcessExecutor`、可选共享 `McpManager`。
- **每泳道/每轮独占**：每个 `Step` 根据 `SessionPolicy` 通过 `createAgentSession(...)` 创建独立 `AgentSession` 和独立 `SessionManager`；`FreshEachRun` 在一轮结束后立即关闭该 `AgentSession`，下一轮新建实例。

### 4.2 约束 2：`AgentSession.close()` 会连带关闭 `CliBackendRegistry`（P0 级并发陷阱）

源码调用链核实：

- `AgentSession.close()`（`AgentSession.kt`）调用 `agent.close()`。
- `Agent.close()` 调用 `turnRunner.close()`。
- `CliTurnRunner.close()`（`pi-cli-backend/.../session/CliTurnRunner.kt`）直接调用 `registry.closeAll()`。
- 此外，`CliProcessPool`（`pi-cli-backend/.../process/CliProcessPool.kt`）以 `ProcessKey(providerId, normalizedCwd, configFingerprint)` 加 `slotMutex` 串行借用进程，并自动驱逐同 `providerId + normalizedCwd` 下指纹不同的空闲槽位。

如果并行泳道 A 和 B 共享同一个 `CliBackendRegistry`，会出现两个严重故障：
1. 泳道 A 结束第 1 轮调用 `session.close()` 时，会调用 `registry.closeAll()`，**直接杀掉泳道 B 正在运行的 CLI 子进程**。
2. 即使不关池，泳道 A 和 B 同用 `cli-codex` 且同目录时，也会在 `slotMutex` 上退化为串行执行。

**改造方案（两步到位）**：

1. **所有权解耦**：在 `CreateAgentSessionOptions` 与 `AgentSession` 增加两个显式所有权标志（默认 `true`，保持既有调用方行为 100% 不变）：
   - `ownsCliBackendRegistry: Boolean = true`
   - `ownsMcpManager: Boolean = true`
   当 `ownsCliBackendRegistry == false` 时，`CliTurnRunner.close()` 不调用 `registry.closeAll()`；当 `ownsMcpManager == false` 时，`AgentSession.close()` 不调用 `mcpManager.closeAll()`。
2. **每泳道独立进程池**：在 `CliBackendRegistry` 新增 `forkForLane(): CliBackendRegistry`（或由 `LaneExecutor` 为每条并行泳道创建独立 `CliBackendRegistry(processPool = CliProcessPool(...), discoveryCachePath = ...)`）。
   - 泳道内第 1 轮到第 N 轮复用该泳道的温进程池，保留预热低延迟优势。
   - 泳道 A 与泳道 B 的 CLI 子进程物理隔离，真正并行运行，互不阻塞、互不误驱逐。
   - 泳道结束或被取消时，由 `LaneExecutor` 的 `finally` 块统一调用 `laneCliRegistry.closeAll()`。

### 4.3 约束 3：共享 `McpManager` 生命周期保护

源码核实：`AgentSession.close()` 会无条件执行 `runCatching { mcpManager?.closeAll() }`。如果循环模式把已连接的 `McpManager` 传给每轮新会话，第 1 轮结束就会断开所有 MCP 服务器。

**方案**：由 4.2 中的 `ownsMcpManager = false` 解决。循环期间各泳道复用主 `InteractiveMode` 已连接的 `McpManager`，循环结束也不破坏主会话的 MCP 连接。

### 4.4 约束 4：并行多写的工作区冲突与 `WorkspaceAllocator`

当 `Parallel` 包含多个泳道时，启动前必须做静态写冲突校验：

- **规则 1（1 写 + N 读）**：最多 1 条泳道包含 `WorkspaceAccess.READ_WRITE` 角色，其余泳道内全部角色均为 `WorkspaceAccess.READ_ONLY`。允许全部使用 `WorkspaceIsolation.SHARED`（同一 `cwd`）。对 `READ_ONLY` 角色强制执行双重兜底：
  - 内置工具自动剔除 `write`、`edit`、`bash`、`powershell`（除非用户显式放行只读命令白名单）。
  - 外部 CLI 后端强制限制 `cliPermission = CliPermissionPolicy.PLAN`。
- **规则 2（多写并行）**：存在 2 条及以上包含 `READ_WRITE` 角色的并行泳道时，**启动校验强制要求写泳道使用 `WorkspaceIsolation.GIT_WORKTREE`**（除非用户显式传入 `--unsafe-shared-workspace` 覆盖）。

```kotlin
public interface WorkspaceAllocator {
    public suspend fun acquire(runId: String, lane: LaneSpec, baseCwd: String): AllocatedWorkspace
    public suspend fun release(workspace: AllocatedWorkspace, keepOnDisk: Boolean)
}

public data class AllocatedWorkspace(
    val laneId: String,
    val cwd: String,
    val isWorktree: Boolean,
    val branchName: String? = null,
    val baseCommitSha: String? = null,
)
```

`GitWorktreeWorkspaceAllocator` 行为：
- 目录位置：`<baseCwd>/.pi/loops/<runId>/worktrees/<laneId>`（自动确保 `.pi/loops/` 在 `.gitignore` 或使用 git info exclude 避免污染主仓库状态）。
- 分支命名：`pi-loop/<runId>/<laneId>`（从当前 `HEAD` 切出）。
- 清理策略：默认**保留有新提交或未提交改动的 worktree 现场**并在 TUI 总结面板列出分支名与 diff 统计，供用户审阅合并；空改动 worktree 在释放时自动 `git worktree remove`。

### 4.5 约束 5：角色模型切换不得污染全局 `settings.json`

现状：`AgentSession.setModel(newModel, persist = true)` 默认写回 `~/.pi/agent/settings.json`。

**方案**：循环中每次按 `RoleSpec` 创建会话时，全部通过 `CreateAgentSessionOptions(modelSpec = ..., provider = ..., cliBackend = ..., thinkingLevel = ...)` 注入角色配置，且循环内调用任何模型调整都传 `persist = false`，确保用户的全局默认模型和思考等级不受影响。

---

## 5. 跨会话连续性、黑板通信与持久化 (`LoopStore`)

### 5.1 磁盘目录结构

每次循环运行生成 `uuidv7` 作为 `runId`（短 ID 取前 8 位供 TUI 显示），目录落盘于 `<cwd>/.pi/loops/<runId>/`（若无写权限或 `--no-session` 则回退至内存实现 `InMemoryLoopStore`）：

```text
.pi/loops/<runId>/
├── run.json                     # 不可变运行规范（LoopSpec + 元信息 + 创建时间）
├── ledger.jsonl                 # 追加式事件与检查点日志（崩溃恢复唯一事实源）
├── blackboard/
│   ├── goal.md                  # 初始总目标
│   ├── slots/
│   │   ├── coder.json           # 版本化黑板槽位（原子 write-temp + rename）
│   │   └── reviewer.json
│   └── steer-queue.jsonl        # 用户中途注入的引导指令队列（按 laneId 或 global）
├── lanes/
│   ├── lane-a/
│   │   ├── handoffs/
│   │   │   ├── 0001.json        # 外部 CLI 后端可选直写的交接文件
│   │   │   └── 0002.json
│   │   └── sessions/            # 该泳道产出的标准 Pi v3 JSONL 会话文件
│   └── lane-b/
│       ├── handoffs/
│       └── sessions/
└── worktrees/                   # 仅 GIT_WORKTREE 模式使用
    ├── lane-a/
    └── lane-b/
```

### 5.2 会话血缘串联

每次新会话（`FreshEachRun` 或 rollover）由 `SessionManager.create(cwd = laneCwd, sessionDir = laneSessionsDir)` 创建后：
1. 传入 `parentSession = previousLaneSessionFile`，把同泳道的每一次会话串成一条可追溯链。
2. 写入一条 `CustomEntry(customType = "loop_step_meta", data = ...)`，记录 `runId`、`laneId`、`roleId`、`iteration`、`nodePath`、`worktreeBranch`。
3. 任何一轮历史会话都可以直接用 KMP-Pi 现有的 `/resume`、`/tree`、`--export` 打开检视，无需额外格式转换。

### 5.3 双通道 `StepOutcome` 采集协议

为了同时在本地 API 模型和外部 CLI 后端上稳定拿到结构化交接信息，采用三级优先级采集：

1. **通道 1（本地 API 模型首选）：内置工具 `loop_report`**
   - `LoopSessionFactory` 为每轮本地会话通过 `customTools` 注入只读副作用工具 `loop_report`。
   - Schema 字段：`status`（`continue|done|retry|blocked`）、`signal`（可选字符串）、`summary`（必填）、`next_instructions`（可选）、`artifacts`（可选路径数组）。
   - 该工具将结果暂存到当前步的 `StepReportCapture` 中，并返回确认文本。模型可以在同一轮收尾时调用它。
2. **通道 2（外部 CLI 后端首选）：约定的交接文件或 Fenced JSON 块**
   - 当模型 `isCliBackend`（`executesToolsExternally == true`）时，编排器在系统提示词追加段与本轮 prompt 中注入当前步的绝对路径 `handoffFile = .pi/loops/<runId>/lanes/<laneId>/handoffs/<seq>.json`，指示其结束前写入 JSON 或在回复末尾输出：
     ````markdown
     ```pi-loop-result
     {"status":"continue","signal":"READY_FOR_REVIEW","summary":"...","nextInstructions":"..."}
     ```
     ````
   - 步结束时先检查 `handoffFile` 是否存在且合法，再扫描最后一条 assistant 文本的 `pi-loop-result` 代码块。
3. **通道 3（兜底降级）**
   - 若前两通道均未产出结果（且 `requireExplicitReport == false`），自动提取 `session.getLastAssistantText()`（超长时复用 `CliHandoffBuilder` 做有界截断，默认上限 4,000 字符），生成 `StepOutcome(status = StepStatus.CONTINUE, summary = ...)`。
   - 若 `lastAssistant.stopReason` 为 `ERROR` 或 `ABORTED`，直接判定为 `StepStatus.FAILED`。

### 5.4 新会话 Prompt 组装模板（有界上下文）

每一轮新会话启动时，`LoopPromptBuilder` 按固定预算组装输入，保证第 50 轮与第 1 轮的上下文开销一致：

```text
<loop_context>
run_id: <runId> | lane: <laneId> | role: <roleName> | iteration: <n>/<max>
workspace: <laneCwd> (branch: <branch or shared>)
budget_remaining: iterations=<rem>, tokens=<rem>, cost=<rem>
</loop_context>

<goal>
...来自 blackboard/goal.md...
</goal>

<previous_handoff>
...上一轮 StepOutcome.summary + nextInstructions（如有）...
</previous_handoff>

<blackboard_slots>
...仅注入 Step.inputSlots 声明的槽位摘要，以及目标为本泳道/全局的未消费 steer 指令...
</blackboard_slots>

<role_task>
...角色默认任务模板 / Step.promptTemplate...
</role_task>

<loop_report_protocol>
...按当前后端类型注入 loop_report 工具指引或 handoffFile/pi-loop-result 指引...
</loop_report_protocol>
```

### 5.5 并行泳道间通信机制

并行泳道（如 `Lane A` 和 `Lane B`）之间**不直接共享内存中的 `AgentSession` 或消息队列**，全部通过 `LoopStore` 黑板槽位异步解耦：

- 每个槽位为带单调递增 `version: Long` 与 `updatedByLane` / `updatedAtMs` 的 JSON 文件，写操作走“同目录临时文件 + 原子覆盖重命名”，防止并发读到半截 JSON。
- 示例：
  - `Lane A`（`Coder` 自循环）每轮把改动摘要、commit SHA、待检文件写入 `slot: "latest_changes"`，同时在每轮开头读取 `slot: "review_findings"`。
  - `Lane B`（`Reviewer` 自循环，只读）每轮读取 `slot: "latest_changes"`（如果 `version` 未变化可进入短休眠或跳过重复审计），产出问题列表写回 `slot: "review_findings"`。
- 这样两条泳道按各自节奏自循环，无需互相死等，也没有共享状态锁竞争。

### 5.6 崩溃恢复与续跑

`ledger.jsonl` 采用每条记录一行 JSON 的追加写入（每步 start 与 end 各写一条并 flush）：

- `LoopRunStarted(runId, specHash, startedAtMs)`
- `LaneIterationStarted(laneId, nodePath, iteration, roleId, sessionId, sessionFile, workspaceCwd)`
- `LaneIterationFinished(laneId, nodePath, iteration, outcome, tokenDelta, costDelta, durationMs)`
- `BlackboardUpdated(slot, version, laneId)`
- `VerifierFinished(laneId, iteration, exitCode, passed, summary)`
- `LoopRunFinished(state, reason, totalTokens, totalCostUsd)`

执行 `/loop resume <runId>` 时：
1. 读取 `run.json` 与 `ledger.jsonl`，恢复每条泳道已完成的最大轮次、累计预算和最新黑板版本。
2. 对处于 `Started` 但无对应 `Finished` 的中断步，提供两种策略：默认从该 `Step` 重开新会话继续（幂等），或当 `sessionFile` 有效时允许恢复原会话补完。

---

## 6. TUI 交互与并行多泳道界面设计（核心）

本节严格对齐 `InteractiveMode.kt`、`InteractiveComponents.kt`、`InteractiveModals.kt` 的现有组件与布局机制。

### 6.1 布局集成与零侵入原则

`InteractiveMode` 当前在 `FULLSCREEN` 模式下使用 `VStack / HStack` 组合 `headerContainer`、`ScrollView(welcomeBanner + ScrollHistory)`、`inspectorPanel`（宽度 `>= 110` cols 时显示）、`editor` 和 `footerContainer`。

接入循环模式只需在现有布局树中增加**1 个条件可见组件**并把 `ScrollView` 的转录源抽象为按泳道索引的视图模型：

```text
+-----------------------------------------------------------------------------+------------+
| pi-kmp   ~/repo/KMP-Pi                           gpt-5.4 · medium           | LOOP       |
+-----------------------------------------------------------------------------+ [RUNNING]  |
| [0:All] [*1:A Coder #4 ⠹] [2:B Review #3 ●2]  | 7/40 it | 48k tok | $0.42   | 04:12      |
+-----------------------------------------------------------------------------+ $0.42/$5   |
|                                                                             |            |
|  ─── Iteration #3 · Coder · 019a8f12 · DONE (8.2k tok · 34s) [collapsed] ── | LANES      |
|                                                                             | ▸ A Coder  |
|  ─── Iteration #4 · Coder · 019a8f4c · running ──────────────────────────── |   #4 ⠹ 12s |
|                                                                             |   wt:lane-a|
|  [User · Loop Handoff]                                                      |   B Review |
|  Review finding #1 from Lane B: fix null guard in LoopStore...              |   #3 ●2    |
|                                                                             |   shared RO|
|  [Assistant · openai/gpt-5.4]                                               |            |
|  Inspecting LoopStore.kt and adding atomic rename fallback...               | ACTIVE     |
|  ▸ edit  pi-coding-agent/.../LoopStore.kt   ✓ 0.4s                          | model: ... |
|  ⠹ bash  pitest pi-coding-agent             1.8s                            | ctx: 18%   |
|                                                                             |            |
|                                                                             | TOOLS      |
|                                                                             | ✓ edit     |
|                                                                             | ⠹ bash     |
+-----------------------------------------------------------------------------+------------+
| [Lane A · Coder] > _                                                                     |
| Enter: steer next session · Alt+Enter: live steer · Alt+1-9: switch lane · /loop stop   |
+------------------------------------------------------------------------------------------+
```

#### 自适应降级规则

- **宽屏 Fullscreen（`>= 110` cols，split 模式）**：上方显示 `LoopLaneBarComponent`（1 行高度），左侧 `ScrollView` 展示当前聚焦泳道转录流，右侧 `InspectorPanelComponent` 顶部增加 `LOOP` 与 `LANES` 折叠区段。
- **宽屏 Monolith 模式**：沿用主列宽度，`LoopLaneBarComponent` 居中对齐内容列；`Ctrl+B` 抽屉内展示 `LOOP` + `LANES` 详情。
- **窄屏 Fullscreen（`< 110` cols）**：隐藏侧栏，仅保留 1 行紧凑 `LoopLaneBarComponent`（按宽度截断只保留聚焦泳道与相邻胶囊 + 汇总进度）。
- **`REGULAR` 行内滚动模式**：不支持多泳道自由切屏，改为在 `Header` / `Footer` 展示多泳道状态，且只将聚焦泳道的新消息与全泳道里程碑摘要追加打印到终端滚动历史；启动并行循环时默认提示可按 `/tui fullscreen` 获得完整分泳道体验。
- **无活跃循环时**：`LoopLaneBarComponent` 的 `visible` 回调返回 `false`，`InspectorPanelComponent` 不渲染 `LOOP` 区段，整个 TUI 行为与现有版本完全一致。

### 6.2 `LoopTuiController` 与每泳道独立转录模型 (`LaneTranscriptModel`)

为防止并行泳道的流式输出互相交叉污染，拆分如下 TUI 状态归属：

```kotlin
internal class LaneTranscriptModel(
    val laneId: String,
    val label: String,
) {
    val scrollHistory: ScrollHistory = ScrollHistory { InteractiveTheme.version }
    val components: MutableList<Component> = mutableListOf()
    val assistantComponents: MutableList<AssistantMessageComponent> = mutableListOf()
    val toolComponents: LinkedHashMap<String, ToolExecutionComponent> = LinkedHashMap()
    val toolOrder: MutableList<ToolExecutionComponent> = mutableListOf()
    val activeTools: LinkedHashMap<String, ActiveToolRun> = LinkedHashMap()
    var activeAssistant: AssistantMessageComponent? = null

    var state: LaneRunState = LaneRunState.PENDING
    var currentRoleId: String? = null
    var currentIteration: Int = 0
    var currentModelLabel: String = ""
    var currentSessionFile: String? = null
    var worktreeBranch: String? = null
    var unreadEvents: Int = 0
    var lastHandoffSummary: String? = null
    var followEnd: Boolean = true
    var savedScrollOffset: Int = 0
}
```

关键交互与性能机制：

1. **O(1) 瞬时切泳道**：
   - 每个泳道独占一份 `ScrollHistory`。用户按 `Alt+1..9`、`Alt+[` / `Alt+]` 或鼠标点击 `LoopLaneBarComponent` 上的胶囊时，`InteractiveMode` 保存旧泳道 `scrollView` 滚动偏移，直接将 `scrollView` 子内容替换为目标泳道的 `ScrollHistory`，清零该泳道 `unreadEvents` 并恢复滚动位置。无需重新遍历或重建历史组件。
2. **新会话分隔与自动折叠（防内存与渲染膨胀）**：
   - 每次收到 `IterationStarted` 时，向该泳道追加 `SessionBoundaryDividerComponent`（显示迭代号、角色、短 sessionId、上一轮结果、耗时、token）。
   - 默认只保持最近 `K = 3` 轮完整消息组件展开；超过 `K` 轮的历史迭代自动折叠为单行摘要组件 `CollapsedIterationComponent`（记录 `sessionFile` 路径，光标或命令可直接打开检视），确保连续跑 50 轮新会话时内存与渲染帧率保持稳定。
3. **`0: Overview` 跨泳道时间线视图**：
   - 额外维护一份只读 `overviewTranscript: ScrollHistory`，按时间顺序记录全泳道里程碑事件（`IterationStarted`、`HandoffProduced`、`VerifierResult`、`BlackboardUpdated`、`LoopPaused`、`Error`）。
   - 按 `Alt+0` 即可一眼纵览所有并行泳道的协作节奏与交接链，无需来回翻找。
4. **并行高频流渲染节流**：
   - 收到 **聚焦泳道** 的 `AgentSessionEvent`：在 `tui.withRenderLock` 下更新组件并按现有流式路径调用 `tui.requestRender()`。
   - 收到 **后台泳道** 的 `MessageUpdate` 文本增量：仅更新后台 `LaneTranscriptModel` 的状态，**不立刻触发全屏重绘**；由现有 100ms spinner 节拍（或 250ms 汇总节拍）统一刷新 `LoopLaneBarComponent`（未读标记、spinner、当前工具）和 `InspectorPanelComponent`，消除多路并行输出导致的终端闪烁和 CPU 飙升。

### 6.3 TUI 命令面与快捷键

#### Slash 命令规范（加入 `InteractiveMode.handleSlashCommand` 与自动补全）

| 命令 | 作用 |
| --- | --- |
| `/loop` | 无活跃循环时打开 **Loop 启动向导弹窗**；有活跃循环时打开 **Loop 控制与状态弹窗** |
| `/loop self [max=N] [model=...] <goal>` | 一键启动单角色新会话自循环 |
| `/loop ring <roleA,roleB,roleC> [max=N] <goal>` | 一键启动多角色轮转循环（`A -> B -> C -> A -> B`） |
| `/loop parallel <roleA,roleB> [max=N] <goal>` | 一键启动多角色并行自循环（`A* || B*`） |
| `/loop load <preset-or-path.json>` | 从 `.pi/loops/presets/<name>.json` 或指定路径加载自定义拓扑 |
| `/loop pause [laneId]` | 暂停整个循环或指定泳道（等当前步安全收尾） |
| `/loop resume [runId]` | 恢复已暂停循环，或从历史 `runId` 断点续跑 |
| `/loop stop [--force]` | 默认优雅停止（等活跃步收尾并落盘）；`--force` 立即 `abort()` 所有活跃会话 |
| `/loop steer [laneId\|all] <instruction>` | 向下一轮新会话注入引导指令（写入黑板 `steer-queue`） |
| `/loop lane <index\|id\|overview>` | 切换当前聚焦泳道 |
| `/loop status` | 在当前视图插入结构化循环状态与预算快照 |
| `/loop history` | 列出 `.pi/loops/` 历史运行记录，选择后可查看详情或续跑 |

#### 快捷键与输入框行为

| 按键 / 操作 | 循环未启动 | 循环运行中 |
| --- | --- | --- |
| `Alt+1` .. `Alt+9` | 无 | 立即切换到第 `1..9` 条泳道转录流 |
| `Alt+0` | 无 | 切换到 `Overview` 跨泳道时间线 |
| `Alt+[` / `Alt+]` | 无 | 上一条 / 下一条泳道循环切换 |
| 鼠标点击顶部泳道栏胶囊 | 无 | 切换到被点击的泳道或 Overview |
| `Ctrl+K` Command Palette | 现有条目 | 新增 `LOOP` 分类快捷操作（Start / Pause / Resume / Stop / Switch Lane / Steer） |
| 编辑器输入普通文本 + `Enter` | 发送给当前单会话 | 路由为聚焦泳道的 `steerNext(focusedLaneId, text)`（Overview 下为全局 `all`），Composer 左侧清晰标出 `[Lane A · Coder]` |
| 编辑器输入普通文本 + `Alt+Enter` | 排队 follow-up | 若聚焦泳道当前会话正在流式执行，直接调用该会话 `steer(text)` 做实时干预 |
| 单次 `Esc` | 中断单次 prompt | 不直接杀死整个并行循环；若聚焦泳道在跑，弹出确认/提示“按 `/loop pause` 暂停或再次 `Esc` 暂停当前循环”，防止误触销毁长时任务 |
| 双击 `Ctrl+C` | 退出 TUI | 触发安全停机：取消所有泳道、等待 `ledger.jsonl` 刷盘、关闭每泳道 CLI 进程池、提示保留的 worktree 分支后退出 |

### 6.4 TUI 启动向导弹窗（`LoopSetupModal`）

为了让用户不手写 JSON 就能在 TUI 里快速拉起并行循环，复用 `InteractiveModals.kt` 的 `FilterableSelectModal` 与 `Editor` 模式，提供 3 步向导：

1. **Step 1：选择模式 / 预设模板**
   - `Self Loop (Fresh Session)`：单角色每轮新会话自循环
   - `Role Ring (A -> B -> C -> A)`：多角色轮转流水线
   - `Parallel Self-Loops (A* || B*)`：多角色并行各自循环（内置经典预设：`Coder + Reviewer(RO)`、`Coder + Tester(RO)`、`Dual Coder (Worktree)`）
   - `Load Saved Preset (.pi/loops/presets/*.json)`：从磁盘加载自定义拓扑
2. **Step 2：确认角色与参数**
   - 展示角色列表（每个角色可快速回车修改 Model、Thinking、ReadOnly/ReadWrite、Worktree 隔离策略）和预算参数（`maxIterations`、`maxTotalCostUsd`、`verifierCommand`）。
3. **Step 3：输入总目标 (`goal`) 并启动**
   - 预填当前编辑框文本（如果用户在启动前已经写了一段需求），确认后立刻初始化 `LoopStore` 并进入多泳道视图。

### 6.5 并行泳道的 `ExtensionUiContext` 弹窗复用

`InteractiveMode` 已有 `uiDialogMutex: Mutex` 对 `select` / `confirm` / `input` / `editor` 做串行化。并行循环复用该机制：

- 为每条泳道构造轻量代理 `LaneExtensionUiContext(laneId, roleName, delegate = interactiveUi)`：
  - `confirm` / `select` / `input` / `editor`：进入等待前将泳道状态标为 `LaneRunState.WAITING_INPUT`（顶部泳道栏胶囊亮琥珀色 `WAIT` 徽标），弹窗标题自动加上前缀 `[Lane B · Reviewer] `，弹窗完成后恢复 `RUNNING_STEP`。
  - `notify`：仅写对应泳道通知或非侵入式 toast，不覆盖其他泳道状态。
  - `setStatus` / `setWidget`：自动带 `lane:$laneId:` 命名空间隔离，避免并行泳道互相覆盖状态键。

---

## 7. 异常、熔断、验收与清理不变量

### 7.1 错误分层处理

1. **单步瞬态错误**：沿用 `AgentSession` 现有 `autoRetry` 与 `overflow` 自动压缩能力，编排器不重复造轮子。
2. **单步超时或不可恢复错误**：由 `withTimeout(perStepTimeoutMs)` 取消该步子协程，调用 `session.abort()` 与 `session.close()`，记录 `StepStatus.FAILED` 到 `ledger.jsonl`，增加该泳道 `consecutiveFailures` 计数。
3. **连续失败熔断**：达到 `maxConsecutiveFailures` 时，当前泳道转 `FAILED`；若外层 `Parallel.joinPolicy == FAIL_FAST`，立即取消其他兄弟泳道。
4. **验收闸门 (`verifierCommand`)**：当角色返回 `StepStatus.DONE` 或命中 `stopOnSignals` 时：
   - 若配置了 `verifierCommand`，编排器将泳道切为 `VERIFYING`，在对应 `AllocatedWorkspace.cwd` 执行该命令。
   - 退出码为 `0` 才放行结束；非 `0` 时截取失败输出尾段写入交接摘要，把 `StepStatus` 改写为 `CONTINUE` 并自动开启下一轮新会话修复，防止模型“自以为完成”。
5. **无进展收敛保护**：对 `READ_WRITE` 泳道在每轮结束后采集工作区指纹（`git status --porcelain` + `git rev-parse HEAD`）与黑板槽位版本号；连续 `stopOnNoProgressRounds` 轮均无变化则提前收敛结束，避免空转烧费。

### 7.2 退出清理不变量

无论循环正常结束、预算耗尽、异常失败还是用户强停，必须满足以下 4 条不变量：

1. 所有并行子协程在结构化 `coroutineScope` 退出前全部完成取消与回收。
2. 每条泳道独占的 `CliBackendRegistry` / `CliProcessPool` 全部完成 `closeAll()`，零僵尸子进程残留。
3. 共享 `McpManager` 与用户全局 `settings.json` 不被修改或关闭。
4. `ledger.jsonl` 写入最终 `LoopRunFinished` 记录并 flush；有产出的 `git worktree` 保留并在 TUI 总结卡片中明确列出分支名与路径，空改动 worktree 自动清理。

---

## 8. 代码目录规划与分阶段实施计划

### 8.1 新增与改动文件清单

#### 新增核心引擎（`pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/loop/`）
- `LoopSpec.kt`：`RoleSpec`、`SessionPolicy`、`LoopNode`、`LaneSpec`、`StopPolicy`、`LoopBudget`、`StepOutcome`、`LoopPreset` 定义与静态校验器（含并读写冲突校验）。
- `LoopEvents.kt`：`LoopRunState`、`LaneRunState`、`LoopEvent`、`LoopSnapshot`、`LaneSnapshot`、`LoopResult`。
- `LoopStore.kt`：`LoopStore` 接口、`FileLoopStore`（`run.json`、`ledger.jsonl`、原子槽位、steer 队列、续跑重放）、`InMemoryLoopStore`（测试与 `--no-session`）。
- `LoopPromptBuilder.kt`：有界新会话 Prompt 组装与双通道 `StepOutcome` 提取器（`loop_report` 工具 + 文件/fenced 块 + `CliHandoffBuilder` 兜底）。
- `WorkspaceAllocator.kt`：`SharedWorkspaceAllocator`、`GitWorktreeWorkspaceAllocator`。
- `LoopSessionFactory.kt`：共享基础设施装配、每泳道 `CliBackendRegistry` 隔离、按 `SessionPolicy` 创建或复用 `AgentSession`。
- `LoopEngine.kt`：`LoopHandle` 与递归结构化拓扑执行器（`Step` / `Sequence` / `Repeat` / `Switch` / `Parallel` + 预算检查 + `verifierCommand` + 无进展收敛）。
- `LoopPresets.kt`：内置 Preset 工厂（`self`、`ring`、`parallel`、`phased`）与 `.pi/loops/presets/*.json` 加载器。

#### 新增 TUI 适配层（`pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/modes/interactive/loop/`）
- `LaneTranscriptModel.kt`：每泳道独立 `ScrollHistory`、工具态、未读计数与旧轮次自动折叠。
- `LoopTuiComponents.kt`：`LoopLaneBarComponent`、`SessionBoundaryDividerComponent`、`CollapsedIterationComponent`、`LoopInspectorSection`。
- `LoopModals.kt`：`LoopSetupModal`（3 步启动向导）、`LoopControlModal`（状态/暂停/切换/停止/历史续跑）。
- `LoopTuiController.kt`：连接 `LoopHandle.events` 与 `InteractiveMode`，实现聚焦/后台渲染节流、快捷键路由、输入框 steer 路由、`LaneExtensionUiContext` 弹窗队列代理。

#### 既有文件最小改动点
- `pi-coding-agent/.../sdk/PiSdk.kt` 与 `runtime/AgentSession.kt`：增加 `ownsCliBackendRegistry`、`ownsMcpManager` 标志（默认 `true`），防止单轮会话关闭误伤并行泳道或共享 MCP。
- `pi-cli-backend/.../session/CliBackendRegistry.kt`：新增 `forkForLane()` 方法，复用发现缓存、隔离每泳道 `CliProcessPool`。
- `pi-coding-agent/.../modes/interactive/InteractiveMode.kt`：挂载条件可见 `LoopLaneBarComponent`、注册 `/loop` 命令与补全、接入 `Alt+0..9` / `Alt+[` / `Alt+]` 与编辑器 steer 路由、对接 `LoopTuiController`。
- `pi-coding-agent/.../modes/interactive/InteractiveComponents.kt`：在 `InspectorPanelComponent` 增加可选 `loopSnapshotProvider` 参数以渲染 `LOOP` / `LANES` 区段。

### 8.2 分阶段交付与验证计划

#### Phase 1：并行核心引擎与持久化闭环
- 交付：`LoopSpec`、`LoopStore`、`LoopPromptBuilder`、`WorkspaceAllocator`、`LoopSessionFactory`、`LoopEngine`（完整支持 `Step` / `Sequence` / `Repeat` / `Switch` / `Parallel`）、`ownsCliBackendRegistry` / `ownsMcpManager` / `CliBackendRegistry.forkForLane()` 改造。
- 验证（纯 `commonTest` + `jvmTest`，使用 `FauxProvider` 与 `InMemoryFileSystem`）：
  - 单角色连续 5 轮 `FreshEachRun` 验证上下文隔离、`parentSession` 血缘与黑板传递。
  - `A -> B -> C -> A -> B` 轮转 + `Reviewer` 打回 `Coder` 条件路由测试。
  - **并行 `A* || B*` 测试**：验证两泳道真正并发执行、一泳道关闭单轮会话不杀死另一泳道进程池、黑板原子槽位无撕裂、双写无 worktree 被静态校验拒绝、多写 `GIT_WORKTREE` 隔离互不覆盖。
  - 预算熔断、`verifierCommand` 打回、中断后从 `ledger.jsonl` 恢复续跑测试。

#### Phase 2：TUI 并行多泳道完整交互（首要交付体验）
- 交付：`LaneTranscriptModel`、`LoopTuiComponents`、`LoopModals`、`LoopTuiController`、`InteractiveMode` 与 `InspectorPanelComponent` 集成。
- 验证（基于 KMP-Pi 现有 `VirtualTerminal` + `InteractiveMode` 集成测试，`pitest tui`）：
  - 无循环时渲染输出与现有快照 100% 一致（零回归）。
  - 并行 `A* || B*` 运行时，`LoopLaneBarComponent` 正确展示双泳道状态与未读数；`Alt+1`/`Alt+2`/`Alt+0` 切换转录流无串线；超过 3 轮的旧会话自动折叠。
  - 后台泳道请求审批弹窗时，标题正确带 `[Lane B]` 前缀且泳道显示 `WAIT`；主泳道输入文本正确路由至 `steerNext`。
  - 宽屏（`140x40`）、窄屏（`80x24`）、`MONOLITH` 与 `REGULAR` 模式下布局无溢出与截断错位。
  - `Ctrl+C` / `/loop stop` 退出后验证无泄漏协程、无残留子进程、`settings.json` 未被污染。

#### Phase 3：CLI / JSON / RPC 模式扩展（按需延展）
- 交付：在 `CliArgs.kt` / `Main.kt` 增加 `--loop` / `--resume-loop`，在 `RpcMode.kt` 增加 `start_loop` / `pause_loop` / `stop_loop` / `steer_loop` 指令，直接复用 Phase 1 引擎。
