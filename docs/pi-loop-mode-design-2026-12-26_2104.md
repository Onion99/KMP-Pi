# KMP-Pi 循环模式（Loop Mode）架构与 TUI 交互设计方案

- **文档版本**：v1.0
- **创建时间**：2026-12-26 21:04 (+08:00)
- **适用范围**：`KMP-Pi`（`:pi-coding-agent`、`:pi-cli-backend`、TUI 交互模式为主，兼容 CLI/RPC/持久化续跑）
- **核心目标**：在同一套可组合内核上，完整支持「单会话结束自动开新会话」「多角色串行轮转（A-B-C-...-A-B）」「串行嵌套自循环（A* -> B*）」「并行多轨自循环（A* || B*，含 git worktree 隔离与邮箱唤醒）」，并提供原生融入现有 GRIS / Split Workspace 风格的 TUI 交互体验。

---

## 1. 背景与设计原则

当前 `KMP-Pi` 的执行模型面向**单会话（Single-Session）**：
- [`AgentLoop.kt`](../pi-agent-core/src/commonMain/kotlin/dev/pi/agent/AgentLoop.kt) 负责**会话内（Intra-Session）**的多轮工具调用与 steer/follow-up 队列。
- [`AgentSession.kt`](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/runtime/AgentSession.kt) 绑定单个 `Agent` 与单个 `SessionManager`，负责单会话的持久化、自动压缩、重试与 MCP/CLI 绑定。
- [`InteractiveMode.kt`](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/modes/interactive/InteractiveMode.kt) 静态持有单个 `val session: AgentSession` 并在单条时间线上渲染。

循环模式需要的是**跨会话、多角色、可并发、可观测、可恢复的编排层（Inter-Session Orchestration）**。本方案遵循以下 5 条架构红线：

1. **零侵入 `pi-agent-core`**：`AgentLoop` 继续只做会话内回合循环，不耦合跨会话编排、角色调度或并行控制。
2. **五轴正交分离**：角色定义（Role）、会话策略（SessionPolicy）、控制流拓扑（LoopNode AST）、跨会话状态（Blackboard/Mailbox/Workspace）、触发与护栏（Trigger/Stop/Guardrails）各自独立建模，每份状态只有一个 Owner。
3. **纯 `commonMain` 编排核心**：基于现有的 `FileSystem`、`ProcessExecutor`、`AgentSession` 实现，保证 JVM / Native / Android / iOS / JS 跨平台与离线确定性单测能力。
4. **复用共享重资源、隔离轻量会话**：热 CLI 进程池（`CliProcessPool`）、MCP 连接（`McpManager`）、模型与认证注册表跨轮次共享，避免每轮开新会话产生冷启动惩罚；每个角色/轮次的会话上下文与工具集严格隔离。
5. **向后兼容现有 Pi v3 会话生态与安全红线**：每个子会话仍写入标准 Pi v3 JSONL（`/resume`、`/tree`、`--export` 全部可用）；仓库内 `.pi/loops/*.json` 受 `ProjectTrustStore` 约束，禁止未受信任仓库静默执行命令校验或提权。

---

## 2. 架构选型对比：扁平图 FSM vs. 结构化循环 AST

| 维度 | 方案 A：扁平有向图 FSM + 外层 ParallelGroup | 方案 B（采用）：结构化循环树（Loop AST）+ 共享黑板 |
| --- | --- | --- |
| **控制流表达** | 节点 + 条件跳转边（允许任意 `goto`） | 5 个封闭原语：`Step` / `Sequence` / `Repeat` / `Parallel` / `Branch` |
| **非法状态防护** | 容易出现孤立节点、悬空边、歧义汇合点 | 树结构天然合法，非法拓扑在构造期即不可表达 |
| **并发与取消** | 需额外维护外层并发容器与图节点同步 | `Parallel` 1:1 映射 Kotlin 结构化并发（`coroutineScope` + `async`） |
| **作用域预算/暂停** | 内外层计数器、局部熔断需挂在边上，易散落 | 每个 `Repeat` 节点自有 `iteration`、`StopCondition` 与 `LoopGuardrails` |
| **崩溃断点续跑** | 需序列化复杂活跃边集合 | 仅需记录树路径栈（`NodePath`）+ 各节点游标 + 黑板快照 |
| **TUI 可视化** | 终端窄宽下难以直观绘制任意有向图 | 树形层级 + 轨道列表天然适配右侧 Inspector 与单行 Footer |

### 四大核心场景在统一 AST 中的映射

```text
场景 1：单角色新会话自循环（会话结束自动开启新会话 / Ralph Loop）
Repeat(id="main", trigger=Immediate, max=20, until=AllOf(Verdict("DONE"), CommandExitZero("./gradlew test")))
  └─ Step(id="work", role="coder", session=Fresh)

场景 2：多角色串行轮转（A -> B -> C -> ... -> A -> B，支持可选前置初始化）
Sequence(id="root")
  ├─ Step(id="init", role="planner", session=Fresh)                      // 可选：仅执行一次
  └─ Repeat(id="cycle", max=10, until=Verdict("APPROVED", from="review"))
       └─ Sequence(id="round")
            ├─ Step(id="code",   role="coder",    session=Fresh)
            ├─ Step(id="review", role="reviewer", session=Fresh)
            └─ Step(id="verify", role="tester",   session=Fresh)

场景 3：角色 A 自循环 + 角色 B 自循环（串行嵌套版：A* -> B* -> A* -> B*）
Repeat(id="outer", max=5, until=BlackboardFlag("release_ready", "true"))
  └─ Sequence(id="phases")
       ├─ Repeat(id="dev-loop", max=8, until=Verdict("READY_FOR_QA", from="dev"))
       │    └─ Step(id="dev", role="coder", session=Fresh)
       └─ Repeat(id="qa-loop", max=4, until=AnyOf(Verdict("PASS", from="qa"), Verdict("REJECT", from="qa")))
            └─ Step(id="qa", role="reviewer", session=Fresh)

场景 4：角色 A 自循环 + 角色 B 自循环（并行多轨版：A* || B*）
Parallel(id="dual", join=WAIT_ALL, isolation=GIT_WORKTREE_PER_TRACK)     // 或 SHARED_IF_SINGLE_WRITER（B 只读）
  ├─ Repeat(id="track-A", trigger=Immediate, max=20, until=Verdict("DONE", from="impl"))
  │    └─ Step(id="impl", role="coder", session=Fresh, publishToMailbox="review_queue")
  └─ Repeat(id="track-B", trigger=OnMailbox("review_queue"), max=20, until=BlackboardFlag("track_A_closed"))
       └─ Step(id="audit", role="reviewer", session=Fresh, consumeMailbox="review_queue", publishToMailbox="fix_queue")
```

> **提示**：审校打回模式（Coder -> Reviewer，不通过回 Coder，通过去 Release）无需 `goto`，即 `Sequence(Repeat(until=Verdict("PASS"), Sequence(Coder, Reviewer)), Releaser)`；条件分派（Triage -> BugFixer / FeatureDev）由 `Branch` 节点表达。

---

## 3. 总体分层与模块边界

```text
┌────────────────────────────────────────────────────────────────────────────┐
│ 交互与入口层（pi-coding-agent）                                               │
│  ┌────────────────────────────────────┐   ┌──────────────────────────────┐ │
│  │ InteractiveMode (TUI 优先)          │   │ CLI / RpcMode / PrintMode    │ │
│  │ - LoopTuiController                │   │ - pi loop ... / --loop <cfg> │ │
│  │ - LoopLauncherModal (/loop)        │   │ - loop_* JSONL RPC 协议       │ │
│  │ - Inspector Loop HUD & Track Tabs  │   │ - 复用同一 LoopOrchestrator   │ │
│  │ - LoopStepDivider & SummaryCard    │   └──────────────────────────────┘ │
│  └─────────────────┬──────────────────┘                                    │
│                    ▼                                                       │
│ 编排引擎层（dev.pi.coding.loop.*，纯 commonMain）                             │
│  ┌─────────────────────┐  ┌─────────────────────┐  ┌────────────────────┐ │
│  │ LoopPlan & Validator │  │ LoopOrchestrator    │  │ LoopRunStore       │ │
│  │ (AST/Preset/Trust)  │  │ (Coroutines 调度器)   │  │ (Journal/Checkpoint│ │
│  └──────────┬──────────┘  └──────────┬──────────┘  └─────────┬──────────┘ │
│             │                        │                       │            │
│  ┌──────────┴──────────┐  ┌──────────┴──────────┐  ┌─────────┴──────────┐ │
│  │ Blackboard & Mailbox│  │ OutcomeExtractor &  │  │ GitWorktreeManager │ │
│  │ & PromptAssembler   │  │ VerifierEvaluator   │  │ (并发写隔离与合并)    │ │
│  └─────────────────────┘  └─────────────────────┘  └────────────────────┘ │
│                    ▼                                                       │
│ 会话与资源宿主层（dev.pi.coding.runtime / sdk）                               │
│  ┌────────────────────────────────────┐   ┌──────────────────────────────┐ │
│  │ AgentRuntimeHost（共享长生命周期）    │   │ RoleSessionFactory           │ │
│  │ - ModelRegistry / AuthManager      │◄──┤ - 按 RoleSpec 创建轻量        │ │
│  │ - ApiRegistry / CliBackendRegistry │   │   AgentSession(ownsShared=F) │ │
│  │ - McpManager / Settings / Resources│   │ - 管理 Fresh/ReuseRole/Fork  │ │
│  └────────────────────────────────────┘   └──────────────┬───────────────┘ │
└──────────────────────────────────────────────────────────┼─────────────────┘
                                                           ▼
┌────────────────────────────────────────────────────────────────────────────┐
│ 现有底层（最小改动）                                                          │
│  - pi-agent-core：零修改（继续做单会话回合循环）                                │
│  - pi-cli-backend：ProcessKey 增加可选 laneId: String? = null 支持同 cwd 并行  │
└────────────────────────────────────────────────────────────────────────────┘
```

---

## 4. 核心领域模型与类型契约（`dev.pi.coding.loop`）

### 4.1 顶层计划与角色规格

```kotlin
package dev.pi.coding.loop

@Serializable
public data class LoopPlan(
    val version: Int = 1,
    val name: String,
    val description: String = "",
    val goal: String = "",                              // 全局任务目标（可被启动参数覆盖）
    val roles: Map<String, RoleSpec>,                   // roleId -> RoleSpec
    val root: LoopNode,                                 // 入口拓扑树
    val globalGuardrails: LoopGuardrails = LoopGuardrails(),
    val handoffConfig: HandoffConfig = HandoffConfig(),
    val initialBlackboard: Map<String, JsonElement> = emptyMap(),
)

@Serializable
public data class RoleSpec(
    val id: String,
    val displayName: String = id,
    val badgeColor: String? = null,                     // 语义色：accent / success / warning / secondary
    val provider: String? = null,                       // 覆盖默认 provider，如 "codex-cli", "anthropic"
    val modelSpec: String? = null,                      // 如 "claude-cli/sonnet" 或 "gpt-5.4"
    val cliBackend: String? = null,                     // 快捷指定 codex / claude / agy / custom-acp
    val thinkingLevel: ThinkingLevel? = null,
    val systemPrompt: String? = null,                   // 完整替换系统提示词（为空则沿用默认）
    val appendSystemPrompt: List<String> = emptyList(), // 追加角色职责、约束与输出规范
    val toolNames: List<String>? = null,                // null=沿用默认；如 Reviewer=["read","grep","find","ls"]
    val noTools: Boolean = false,
    val enableMcp: Boolean = true,
    val cliPermission: CliPermissionPolicy? = null,     // 如 Reviewer 强制 CliPermissionPolicy.PLAN
    val skills: List<String> = emptyList(),             // 自动注入指定 skill 名称
    val defaultPromptTemplate: String? = null,          // Step 未显式写 promptTemplate 时的默认模板
    val readOnly: Boolean = false,                      // 声明为只读角色（用于并行静态安全检查）
)
```

### 4.2 会话策略与控制流 AST

```kotlin
@Serializable
public sealed interface SessionPolicy {
    /** 每次步骤执行均开启全新空上下文会话（通过 parentSession 链接前驱会话文件） */
    @Serializable @SerialName("fresh")
    public data object Fresh : SessionPolicy

    /** 在同一轨道内按 roleId 复用该角色自己的持久会话；不同角色仍各自隔离 */
    @Serializable @SerialName("reuse_role")
    public data object ReuseRole : SessionPolicy

    /** 同一轨道内连续复用同一会话（适合单角色连续推进 + auto-compaction） */
    @Serializable @SerialName("reuse_track")
    public data object ReuseTrack : SessionPolicy

    /** 每次从指定的基线会话文件分叉出新会话（适合探索式重试/对比） */
    @Serializable @SerialName("fork_anchor")
    public data class ForkAnchor(val anchorSessionPath: String) : SessionPolicy
}

@Serializable
public sealed interface LoopNode {
    public val id: String

    @Serializable @SerialName("step")
    public data class Step(
        override val id: String,
        val roleId: String,
        val title: String? = null,
        val sessionPolicy: SessionPolicy = SessionPolicy.Fresh,
        val promptTemplate: String? = null,
        val readSlots: List<String> = emptyList(),      // 从黑板读取哪些槽位注入上下文
        val writeSlot: String? = null,                  // 将本步 StepOutcome 写入哪个黑板槽位
        val consumeMailbox: String? = null,             // 启动前原子拉取指定邮箱消息（最多 N 条）
        val consumeMaxMessages: Int = 8,
        val publishToMailbox: String? = null,           // 结束后自动向指定邮箱投递交接消息
        val stepTimeoutMs: Long? = null,
        val continueOnError: Boolean = false,
    ) : LoopNode

    @Serializable @SerialName("sequence")
    public data class Sequence(
        override val id: String,
        val children: List<LoopNode>,
    ) : LoopNode

    @Serializable @SerialName("repeat")
    public data class Repeat(
        override val id: String,
        val body: LoopNode,
        val trigger: TriggerPolicy = TriggerPolicy.Immediate,
        val stopWhen: StopCondition = StopCondition.Never,
        val guardrails: LoopGuardrails = LoopGuardrails(),
        val emitOnExitSlot: String? = null,             // 退出时向黑板写入状态标记（便于唤醒/终止并行轨道）
    ) : LoopNode

    @Serializable @SerialName("parallel")
    public data class Parallel(
        override val id: String,
        val branches: List<ParallelBranch>,
        val join: JoinPolicy = JoinPolicy.WAIT_ALL,
        val isolation: ParallelWorkspacePolicy = ParallelWorkspacePolicy.SHARED_IF_SINGLE_WRITER,
        val mergePolicy: WorktreeMergePolicy = WorktreeMergePolicy.KEEP_BRANCHES,
    ) : LoopNode

    @Serializable @SerialName("branch")
    public data class Branch(
        override val id: String,
        val selector: BranchSelector,
        val cases: Map<String, LoopNode>,
        val otherwise: LoopNode? = null,
    ) : LoopNode
}

@Serializable
public data class ParallelBranch(
    val trackId: String,                                // TUI 轨道标签与 worktree 名称，如 "coder", "auditor"
    val label: String = trackId,
    val node: LoopNode,
    val worktreeBaseRef: String? = null,                // null = 当前 HEAD
)

@Serializable
public enum class JoinPolicy {
    WAIT_ALL,                                           // 等全部轨道完成
    FIRST_COMPLETE_CANCEL_OTHERS,                       // 任一轨道满足终止条件则优雅取消其余轨道
    FAIL_FAST,                                          // 任一轨道失败即中止整组
}

@Serializable
public enum class ParallelWorkspacePolicy {
    SHARED_IF_SINGLE_WRITER,                            // 静态校验至多 1 条写轨道，其余必须 readOnly
    GIT_WORKTREE_PER_TRACK,                             // 每条写轨道自动分配独立 git worktree（只读轨道可共享主目录或独立只读 worktree）
    SERIALIZE_WORKSPACE_LOCK,                           // 共享同一目录但按 Step 互斥（不推荐用于高频并行，保留作为非 git 目录退路）
}

@Serializable
public enum class WorktreeMergePolicy {
    KEEP_BRANCHES,                                      // 保留 pi-loop/<runId>/<trackId> 分支，由用户通过 /loop merge 或后续角色合并
    EXPORT_PATCH_TO_BLACKBOARD,                         // 导出 diff patch 到 artifacts/ 并写入黑板槽位
    FAST_FORWARD_IF_CLEAN,                              // 仅当无冲突可快进时自动合回，否则保留分支并提示用户
}
```

### 4.3 触发器、终止条件、护栏与分支选择器

```kotlin
@Serializable
public sealed interface TriggerPolicy {
    /** 上一轮结束立刻启动下一轮 */
    @Serializable @SerialName("immediate")
    public data object Immediate : TriggerPolicy

    /** 固定冷却间隔后启动下一轮 */
    @Serializable @SerialName("cooldown")
    public data class Cooldown(val delayMs: Long) : TriggerPolicy

    /** 邮箱非空才唤醒（零空转烧 token）；可选 idleTimeoutMs 避免永久挂起 */
    @Serializable @SerialName("on_mailbox")
    public data class OnMailbox(
        val channel: String,
        val idleTimeoutMs: Long? = null,
        val stopWhenChannelClosed: Boolean = true,
    ) : TriggerPolicy

    /** 工作区 git status / HEAD 发生变化时唤醒 */
    @Serializable @SerialName("on_workspace_change")
    public data class OnWorkspaceChange(val pollIntervalMs: Long = 3_000L) : TriggerPolicy

    /** 周期定时唤醒 */
    @Serializable @SerialName("interval")
    public data class Interval(val periodMs: Long) : TriggerPolicy
}

@Serializable
public sealed interface StopCondition {
    @Serializable @SerialName("never")
    public data object Never : StopCondition

    @Serializable @SerialName("verdict")
    public data class VerdictEquals(
        val value: String,
        val fromStepId: String? = null,                 // null = 匹配本 Repeat 轮次中最后一步
    ) : StopCondition

    @Serializable @SerialName("blackboard")
    public data class BlackboardEquals(val key: String, val expected: String) : StopCondition

    @Serializable @SerialName("command")
    public data class CommandExitZero(
        val command: String,
        val timeoutMs: Long = 120_000L,
        val cwdMode: String = "track",                  // "track" | "root"
    ) : StopCondition

    @Serializable @SerialName("all_of")
    public data class AllOf(val conditions: List<StopCondition>) : StopCondition

    @Serializable @SerialName("any_of")
    public data class AnyOf(val conditions: List<StopCondition>) : StopCondition

    @Serializable @SerialName("not")
    public data class Not(val condition: StopCondition) : StopCondition
}

@Serializable
public sealed interface BranchSelector {
    @Serializable @SerialName("last_verdict")
    public data class LastVerdict(val fromStepId: String? = null) : BranchSelector

    @Serializable @SerialName("blackboard_key")
    public data class BlackboardKey(val key: String) : BranchSelector

    @Serializable @SerialName("command_exit")
    public data class CommandExit(val command: String, val timeoutMs: Long = 60_000L) : BranchSelector
}

@Serializable
public data class LoopGuardrails(
    val maxIterations: Int = 20,                        // 强约束上限（<= 0 仅在明确配置 allowUnbounded 时放行并给 TUI 警告）
    val maxTotalTokens: Long? = null,
    val maxTotalCostUsd: Double? = null,
    val maxWallClockMs: Long? = null,
    val maxConsecutiveFailures: Int = 3,
    val noProgressLimit: Int? = 3,                      // 连续 N 轮 (git tree hash + blackboard digest) 未变化则熔断
    val onStepError: StepErrorPolicy = StepErrorPolicy.RETRY_THEN_PAUSE,
    val maxStepRetries: Int = 1,
)

@Serializable
public enum class StepErrorPolicy {
    RETRY_THEN_PAUSE,                                   // 重试 N 次仍失败则进入 PAUSED 等人工介入（TUI 推荐默认）
    RETRY_THEN_ABORT,                                   // 重试失败后中止当前轨道
    SKIP_AND_CONTINUE,                                  // 记录错误到黑板并继续下一节点
    PAUSE_IMMEDIATELY,                                  // 立刻暂停
}
```

---

## 5. 跨会话交接、结构化产出与双后端兼容协议

新会话自循环成败的核心在于**既不能让新会话失忆重做，也不能把上一会话的全量历史塞回新会话导致上下文腐烂**。

### 5.1 三层状态模型

1. **Workspace / Git（客观事实层）**：文件变更、`git diff --stat`、测试输出始终是第一事实源。
2. **Blackboard（结构化共享黑板层）**：持久化于 `.pi/loops/<runId>/blackboard.json`，由单锁保护的线程安全键值存储 + `artifacts/` 目录构成。
   - 内置保留字段：`goal`、`lastOutcome`、`stepHistory`（有界环形摘要，默认保留最近 12 步紧凑记录）、`injectedNotes`（用户通过 `/loop inject` 注入的待消费指令）。
   - 自定义槽位：`slots[key]`（由 `Step.writeSlot` 写入，按 `Step.readSlots` 按需注入）。
3. **Mailbox（并行轨道异步消息队列）**：持久化于 `.pi/loops/<runId>/mailboxes/<channel>.jsonl`。
   - 支持 `publish(channel, envelope)`、`consume(channel, maxCount)`、`closeChannel(channel)`。
   - 配合 `TriggerPolicy.OnMailbox` 使用 Kotlin `Channel` / `SharedFlow` 实时唤醒等待中的轨道，无轮询开销。

### 5.2 统一结构化产出协议（同时兼容本地 HTTP API 与外部 CLI 后端！）

> **关键代码洞察**：在 `KMP-Pi` 中，本地 HTTP/SDK 模型运行在 `LocalLoopTurnRunner` 下，可以直接调用 Pi 注入的进程内 `AgentTool`；但外部 CLI 后端（`codex-cli`、`claude-cli`、`agy-cli`、`acp-cli`）的 `RuntimeCapabilities.executesToolsExternally == true`，它们在外部进程里运行自身工具，**不会直接回调 Pi 进程内的自定义 `AgentTool`**。

因此本方案设计**四级降级、双后端一致的 `StepOutcome` 提取管线**：

```kotlin
@Serializable
public data class StepOutcome(
    val stepRunId: String,
    val stepId: String,
    val trackId: String,
    val roleId: String,
    val iteration: Int,
    val sessionId: String,
    val sessionFile: String?,
    val status: StepStatus,                             // SUCCEEDED / FAILED / TIMED_OUT / ABORTED
    val verdict: String = "CONTINUE",                   // 如 "CONTINUE" / "DONE" / "PASS" / "REJECT" / 自定义路由键
    val summary: String = "",                           // 面向下一会话的紧凑交接摘要（默认 <= 2000 chars）
    val nextHint: String? = null,                       // 给下一轮或下一角色的具体行动建议
    val changedFiles: List<String> = emptyList(),
    val openIssues: List<String> = emptyList(),
    val artifacts: List<String> = emptyList(),
    val mailboxPayloads: Map<String, String> = emptyMap(),
    val usage: SessionTokenStats = SessionTokenStats(),
    val costUsd: Double = 0.0,
    val durationMs: Long = 0L,
    val errorMessage: String? = null,
)
```

**提取优先级（从高到低）：**
1. **本地内置工具调用（HTTP/SDK 模型首选）**：编排器为非 CLI 模型自动注入两个轻量内置工具：
   - `loop_finish(verdict, summary, next_hint?, open_issues?, artifacts?)`（设置 `terminate = true` 或在回合末记录结构化结果）
   - `loop_send(channel, message)`（步骤中途实时向并行轨道的 Mailbox 发送消息）
2. **契约文件产出（外部 CLI 后端首选，通用可靠）**：编排器为每步分配 `.pi/loops/<runId>/handoffs/<stepRunId>.json`，并在步级系统追加指令中告知模型：“结束前可将结构化结果写入该 JSON 文件”。所有 CLI 后端（Codex/Claude/AGY）都具备原生写文件能力，天然兼容。
3. **尾段标签提取（零工具/只读角色首选）**：若未调工具也未写契约文件，解析最后一条 Assistant 文本末尾的 `<pi_loop_result>{...}</pi_loop_result>` JSON 块。
4. **兜底文本摘要**：若以上均未出现，截取最后一条 Assistant 回复的尾部有界文本（遵循 `handoffConfig.maxStepSummaryChars`，默认 `2400` 字符）作为 `summary`，`verdict = "CONTINUE"`，并附加 `git diff --stat`（如有变更）。

### 5.3 有界 Prompt 装配器（`LoopPromptAssembler`）

每次启动一个 `Step` 时，按固定顺序和字符预算（默认总交接块 `<= 12,000 chars`，参考 [`CliHandoffBuilder.kt`](../pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/session/CliHandoffBuilder.kt) 的 O(budget) 裁剪策略）装配输入：

1. 渲染 `promptTemplate` 中的占位符：`{{goal}}`、`{{track}}`、`{{role}}`、`{{iteration}}`、`{{max_iterations}}`。
2. 注入 `<loop_context>` 区块：
   - 仅包含声明在 `step.readSlots` 中的黑板槽位 + 上一步 `lastOutcome`（若 `readSlots` 为空则默认注入上一步摘要）
   - 消费到的 `consumeMailbox` 消息列表
   - 人工注入指令 `injectedNotes`（最高优先级，消费后标记已读）
   - 近期步骤单行时间线（最多 8 行：`#1 coder -> CONTINUE: ...`），防止重复踩坑
3. 注入 `<loop_contract>` 区块：清晰说明当前角色的 `verdict` 允许取值、契约文件路径 / `loop_finish` 工具用法。

---

## 6. 并行多轨自循环与 Git Worktree 隔离

### 6.1 静态预检（启动前 Fail-Fast）

在进入 `RUNNING` 态之前，`LoopPlanValidator` 执行完整静态检查：
1. 所有 `Step.roleId` 均存在于 `plan.roles`；所有 `Branch.cases` 目标合法；`id` 在树内唯一。
2. 所有 `Repeat` 节点若 `stopWhen == Never` 且 `maxIterations <= 0`，明确拒绝或要求 `allowUnbounded = true` 并在 TUI 弹出确认。
3. **写冲突检查**：针对每个 `Parallel` 节点，递归统计每条分支是否包含非只读角色（`!role.readOnly` 且工具集含 `edit`/`write`/`bash`/`powershell` 或 CLI 策略非 `PLAN`）：
   - 若写分支数 `<= 1`：`SHARED_IF_SINGLE_WRITER` 合法放行（例如 `Track A = coder 读写自循环`，`Track B = reviewer 只读审计自循环`）。
   - 若写分支数 `>= 2` 且 `isolation == SHARED_IF_SINGLE_WRITER`：**直接报错拒绝**，并在 TUI 弹窗一键引导切换为 `GIT_WORKTREE_PER_TRACK`（或 `SERIALIZE_WORKSPACE_LOCK`）。
4. **安全信任检查**（对齐 [`SettingsManager.kt`](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/resources/SettingsManager.kt#L428-L438) 与 `ProjectTrustStore`）：
   - 若编排文件位于项目目录 `<cwd>/.pi/loops/` 且当前项目未被信任：
     - 禁止静默执行 `StopCondition.CommandExitZero` / `BranchSelector.CommandExit`；
     - 禁止提升 `cliPermission` 到比全局设置更高的级别；
     - 在 TUI 中弹出明确风险提示与确认框（允许单次信任或永久信任）。

### 6.2 `GitWorktreeManager` 生命周期

基于 `ProcessExecutor` + `FileSystem` 实现（纯 `commonMain`，兼容 Windows / macOS / Linux）：

1. **前置检测**：执行 `git rev-parse --show-toplevel` 与 `git rev-parse HEAD`；检测是否存在未提交改动（若有脏工作区，记录提示：默认从 `HEAD` 拉取 worktree，不污染用户当前未暂存改动；可选通过 `git stash create` 生成快照 ref 作为基准）。
2. **创建 Worktree**：
   - 路径：`<cwd>/.pi/loops/<runId>/worktrees/<sanitizedTrackId>`（建议 `.pi/loops/` 自动加入 `.git/info/exclude` 或提示加入 `.gitignore`，避免污染 `git status`）。
   - 分支：`pi-loop/<shortRunId>/<sanitizedTrackId>`。
   - 命令：`git worktree add -b <branch> <path> <baseRef>`。
3. **运行期隔离**：该轨道内所有 `AgentSession` 的 `cwd` 绑定到对应 worktree 路径。此时：
   - 文件读写、测试构建、git commit 彼此完全隔离；
   - [`CliProcessPool`](../pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/process/CliProcessPool.kt#L23-L27) 中的 `ProcessKey.normalizedCwd` 也天然不同，**同 CLI 后端直接真并行，无需抢锁**。
4. **收敛与清理**：
   - 默认 `KEEP_BRANCHES`：轨道结束后保留 git 分支（若产生新 commit），安全移除 worktree 目录（Windows 上若遇文件句柄暂占用，退避重试 3 次，失败仅记告警不崩主流程）。
   - 在 TUI 中可通过 `/loop merge <trackId>` 查看 `git diff --stat` 并执行 merge / cherry-pick / 创建 patch。
   - 也可在 `Parallel` 之后接一个 `Step(role="integrator")` 自动审阅并合并多条轨道分支。

---

## 7. KMP-Pi 底层关键改造（精确到文件与符号）

实现循环模式前，需要对现有代码做 **4 处克制、向后兼容的底座重构**：

### 7.1 改造 1：拆分 `AgentRuntimeHost` 与会话所有权（解决共享资源被误杀）

- **现状问题**：
  - [`AgentSession.close()`](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/runtime/AgentSession.kt#L1874-L1883) 直接调用 `agent.close()` -> [`CliTurnRunner.close()`](../pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/session/CliTurnRunner.kt#L238-L240) -> `cliBackendRegistry.closeAll()` 以及 `mcpManager?.closeAll()`。
  - 若在循环中关闭上一轮 `AgentSession`，会立即杀死所有并行轨道和下一轮共享的 CLI 热进程池与 MCP Server 连接。
- **方案**：
  1. 在 `dev.pi.coding.sdk` 新增 `AgentRuntimeHost`：统一持有并拥有 `settingsManager`、`modelRegistry`、`authManager`、`apiRegistry`、`cliBackendRegistry`、`mcpManager`、`resources`、`fs`、`processExecutor` 的生命周期；提供 `suspend fun close()` 作为唯一释放入口。
  2. [`AgentSession`](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/runtime/AgentSession.kt#L516-L549) 新增参数 `private val ownsSharedResources: Boolean = true`（默认 `true` 保持现有全部单会话调用方行为 100% 不变）：
     - 当 `ownsSharedResources == false` 时，`AgentSession.close()` 仅中止自身正在运行的 `agent`、刷盘 `sessionManager.flush()`、解绑监听器，**不调用 `cliBackendRegistry.closeAll()` / `mcpManager.closeAll()` / `apiRegistry.close()`**。
  3. [`CliTurnRunner`](../pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/session/CliTurnRunner.kt#L58) 新增 `private val ownsRegistry: Boolean = true`，`ownsRegistry == false` 时 `close()` 为 no-op。
  4. 新增 `AgentRuntimeHost.fromExistingSession(session: AgentSession)` 适配方法：让已经在运行的 TUI 单会话可以直接复用自身现有 `ModelRegistry`/`CliBackendRegistry`/`McpManager` 零冷启切入 Loop Mode！

### 7.2 改造 2：`RoleSessionFactory` 按角色构建轻量 `AgentSession`

- **现状问题**：
  - [`AgentSession`](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/runtime/AgentSession.kt#L516-L549) 的 `baseTools`、`customSystemPrompt`、`appendSystemPrompt` 与 [`CliTurnRuntimeContext`](../pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/session/CliTurnRunner.kt#L33-L48) 的提示词字段在构造期固化。
  - [`AgentSession.newSession()`](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/runtime/AgentSession.kt#L1606-L1613) 无法切换角色工具集或同时运行多个角色。
- **方案**：
  - 新增 `RoleSessionFactory(host: AgentRuntimeHost)`：
    - `acquire(role: RoleSpec, policy: SessionPolicy, cwd: String, trackId: String, parentSessionFile: String?, loopMeta: LoopSessionMeta, extraTools: List<AgentTool>): AgentSession`
    - 复用 `host` 的全部重资源（零重复初始化 `ApiRegistry`/`CliBackendRegistry`/`McpManager`），仅按角色解析模型、思考等级、工具子集、提示词与权限策略，构造轻量 `AgentSession(ownsSharedResources = false)`。
    - 每次新建子会话时自动：
      - 设置 [`SessionHeader.parentSession`](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/session/SessionTypes.kt#L24-L31) = 上一步的 `sessionFile`；
      - 写入 [`CustomEntry`](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/session/SessionTypes.kt#L106-L113)（`customType = "pi.loop.meta"`，payload 含 `runId`, `trackId`, `nodePath`, `stepId`, `roleId`, `iteration`）。
    - `ReuseRole` / `ReuseTrack` 模式下按 `(trackId, roleId)` 或 `trackId` 缓存复用活跃 `AgentSession`，并在循环结束时统一 `dispose()`。

### 7.3 改造 3：`CliProcessPool` 支持同目录并发通道（`laneId`）

- **现状问题**：
  - [`CliProcessPool.kt`](../pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/process/CliProcessPool.kt#L23-L27) 的 `ProcessKey(providerId, normalizedCwd, configFingerprint)` 按 Key 加单把 `slotMutex`。当两个并行轨道在同一 `cwd`（如 `Track A` 写 + `Track B` 只读）且使用同一 CLI 后端时会被静默串行化。
- **方案**：
  - `ProcessKey` 增加可选字段 `val laneId: String? = null`（默认 `null`，单会话行为零变化）。
  - `CliTurnRuntimeContext` 增加可选 `val poolLaneId: String? = null`，由 `RoleSessionFactory` 传入并行轨道的 `trackId`（串行轨道传 `null` 保持最大进程复用率）。
  - `CliProcessPool` 在淘汰同 `(providerId, normalizedCwd)` 的过期配置槽位时，同时匹配 `laneId`，避免轨道 A 配置变动误淘汰轨道 B 的热进程。

### 7.4 改造 4：双层持久化与事件溯源续跑（`.pi/loops/<runId>/`）

每个循环运行实例在 `<cwd>/.pi/loops/<runId>/` 下独立落盘（与 `.pi/sessions/` 解耦）：

```text
<cwd>/.pi/loops/20261226-210412-a1b2c3/
├── plan.json                 # 不可变 LoopPlan 快照（含运行参数与解析后的角色规格）
├── journal.jsonl             # 只追加事件日志（Single-Writer 串行刷盘，崩溃安全）
├── checkpoint.json           # 原子写（tmp + rename）的归约快照，用于 O(1) 启动 /loop resume
├── blackboard.json           # 当前黑板槽位与最近步骤摘要
├── mailboxes/
│   ├── review_queue.jsonl    # 每条通道一个追加日志 + 消费游标
│   └── fix_queue.jsonl
├── handoffs/
│   └── <stepRunId>.json      # 外部 CLI 后端写入的结构化产出契约文件
├── artifacts/
│   └── <stepRunId>-verifier.log  # 外部校验器输出 / diff patch
└── worktrees/                # 仅 GIT_WORKTREE_PER_TRACK 时存在
    ├── track-A/
    └── track-B/
```

**崩溃恢复与 `/loop resume` 机制**：
- 每次状态变更先写 `journal.jsonl` 再更新 `checkpoint.json`（由纯函数 `LoopStateReducer.reduce(state, event)` 计算）。
- 异常退出/重连后，`/loop resume [runId]` 读取 `plan.json` + `checkpoint.json`（若 `checkpoint.json` 落后于 `journal.jsonl` 则重放尾部事件追平）：
  - 对崩溃时处于 `IN_PROGRESS` 的 `Step`：检查对应子会话 JSONL 最后一条消息，默认以“重试该步（保留黑板与 worktree，不再重复已完成的前驱步骤）”继续执行；
  - 对已存在的 worktree 目录自动验证并复用，不重复创建冲突分支。

---

## 8. TUI 交互与视觉体验设计（重点）

严格遵循当前 `KMP-Pi` 的 **Adaptive Split Workspace（GRIS 极简网格 + 可折叠右侧 Inspector + 底部紧凑状态栏 + `Ctrl+K` Command Palette）** 设计语言，不破坏单会话模式的一行既有交互。

### 8.1 现有组件解耦：动态会话绑定（Session Hot-Swapping）

当前 [`HeaderComponent`](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/modes/interactive/InteractiveComponents.kt#L102)、[`WelcomeBannerComponent`](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/modes/interactive/InteractiveComponents.kt#L305)、[`InspectorPanelComponent`](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/modes/interactive/InteractiveComponents.kt#L1863)、[`FooterComponent`](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/modes/interactive/InteractiveComponents.kt#L2168) 均直接持有 `private val session: AgentSession`。

**最小改动方案**：
- 将四者改为持有 `private val sessionProvider: () -> AgentSession`（保留原 `session: AgentSession` 辅助构造函数兼容旧测试）。
- 在各自的渲染缓存判断中增加 `cachedSessionRef === session`（引用相等即可 O(1) 判断是否切换了活跃会话/轨道）。
- `InteractiveMode` 引入 `private var activeSession: AgentSession = session` 与 `LoopTuiController`：
  - 未启动循环时，`activeSession === rootSession`，与现状 100% 等价。
  - 循环运行时，`activeSession` 动态指向**当前聚焦轨道正在运行的 `AgentSession`**，订阅句柄 `unsubSession` 自动热切，且只在聚焦轨道的事件到达时直接驱动主对话栏流式渲染；后台轨道只更新其 `TrackViewBuffer` 与 Inspector 摘要，保持 60fps 零卡顿。

### 8.2 TUI 布局原型

#### A. 宽屏 `--fullscreen`（`>= 110 cols`）双栏布局

```text
   pi-kmp  ·  ↻ dual-dev-audit (RUNNING · 04m12s)           coder · high · 3 tools   
─────────────────────────────────────────────────────────────────────────────────────
                                                   │  Inspector              Ctrl+B  
 ━━ ↻ Track 1/2 · coder · iter 3/20 · fresh ━━━━━ │  ────────────────────────────── 
    model: codex-cli/gpt-5.4 · handoff: #2 PASS    │                                 
                                                   │  LOOP · RUNNING                 
 ▏ You (Loop Prompt · #3)                          │  plan    dual-dev-audit         
 ▏ Goal: 实现循环模式核心引擎 ...                    │  budget  142k tok · $0.38       
                                                   │  guard   fail 0/3 · prog ok     
 pi · gpt-5.4                                      │                                 
   ▸ Thinking (4 lines)                            │  TRACKS (Alt+1..2)              
   已读取 LoopNode.kt，开始实现 Parallel 执行器...   │  ▸ [1] coder    ● run  3/20     
   ┌ edit  LoopOrchestrator.kt (+84 -12)           │    [2] auditor  ◌ wait 2/20     
   └ bash  ./gradlew :pi-coding-agent:jvmTest ✓    │        (waiting mailbox:review) 
                                                   │                                 
 ── ✓ Step #3 finished · verdict=CONTINUE ─────── │  SESSION                        
    wrote slot: impl · published -> review_queue   │  worktree: .pi/loops/.../coder  
                                                   │  MODEL                          
 ━━ ↻ Track 1/2 · coder · iter 4/20 · fresh ━━━━━ │  gpt-5.4 (cli:yolo · ab12cd)     
    ...                                            │  CONTEXT                        
                                                   │  ▓▓▓░░░░░░░  28% · 72k / 256k   
                                                   │  TOOLS · 3                      
                                                   │  edit  LoopOrchestrator.kt      
                                                   │  bash  ./gradlew ...            
                                                   │  KEYS                           
                                                   │  Alt+1..9  switch track         
                                                   │  Ctrl+P    pause/resume loop    
───────────────────────────────────────────────────┴─────────────────────────────────
 ⠹ [coder #4] Running edit (1.4s) · 2 tracks active
 › /loop inject 优先补齐 worktree 清理异常测试                                        
 ↻ [1/2] coder #4/20 · auditor wait · $0.38  [T:on][O:brief]  gpt-5.4 · high · cli:yolo
```

#### B. 窄屏（`< 110 cols`）或 `REGULAR` 模式
- Inspector 折叠后，顶部 Header 自动显示当前聚焦轨道与状态徽章；
- `FooterComponent` 左侧状态槽自动切换为紧凑 Loop HUD：`↻ [1/2] coder #4/20 · auditor wait · $0.38 · Alt+1..2 切轨 · Ctrl+P 暂停`。

### 8.3 对话主栏长跑防 OOM 机制（50+ 轮自循环必解）

连续跑几十上百轮新会话时，若把所有历史 `AssistantMessageComponent` / `Markdown` 渲染缓存全部常驻主对话栏，内存与滚动布局成本会线性增长。

- **设计**：
  - 新增 `LoopStepDividerComponent`：标识新一轮/新角色/新会话的边界（采用现有 GRIS feathered hairline + 角色色标）。
  - 新增 `LoopStepSummaryCardComponent`：将超出滑动窗口（默认保留最近 **3 轮完整对话组件**）的旧步骤自动折叠为 3–4 行紧凑卡片（`#1 coder · 18.2s · 4 tools · verdict=CONTINUE · "实现基础 AST..." · [session: a1b2c3d4]`）。
  - 所有完整历史都持久化在各自 Pi v3 JSONL 会话文件中，随时可通过 `/loop open <stepIndex>` 或 `/resume` 打开完整记录。

### 8.4 TUI 完整命令、弹窗与快捷键体系

#### 1. `/loop` Slash Command 族（同步注册到补全列表与 `Ctrl+K` `PaletteCategory.LOOP`）

| 命令 | 作用 |
| --- | --- |
| `/loop` | 打开 **`LoopLauncherModal`**（模糊搜索：内置预设 + `.pi/loops/*.json` + `~/.pi/agent/loops/*.json` + 最近可恢复的 Run） |
| `/loop start [opts] <goal>` | 一键启动单角色新会话自循环。支持 `--max N`、`--fresh\|--reuse`、`--until-cmd "<cmd>"`、`--cooldown 5s`、`--model <spec>` |
| `/loop cycle <r1,r2,...> [opts] <goal>` | 一键启动多角色串行轮转（如 `/loop cycle coder,reviewer --max-cycles 5 实现 X`），支持 `--session fresh\|reuse-role` |
| `/loop nested <r1*r2*> ...` 或 `/loop parallel <r1,r2>` | 快速构造串行嵌套自循环 / 并行双轨自循环（或通过向导弹窗配置） |
| `/loop run <preset\|path> [goal]` | 运行指定内置模板或 JSON 编排文件（支持覆盖 `goal`） |
| `/loop pause [trackId]` | 优雅暂停（默认等当前 Step 落盘完再停；`--now` 立即中止当前步并停在边界） |
| `/loop resume [runId]` | 继续当前已暂停循环，或从 `.pi/loops/` 恢复历史中断的循环（无参弹出可恢复列表） |
| `/loop stop [--force]` | 优雅停止整个循环并保留已落盘成果与 worktree 分支 |
| `/loop skip [trackId]` | 跳过当前步骤或当前等待触发器（如强制立刻唤醒 `OnMailbox` 轨道） |
| `/loop inject [--track <id>] <note>` | 向聚焦轨道（或指定轨道）注入人工指令；若正在运行且支持 steer 则可选择立即 steer 或挂入下一轮 `injectedNotes` |
| `/loop focus <trackId\|1..9>` | 切换主对话栏正在实时跟看的轨道 |
| `/loop status` | 在主栏输出完整状态摘要（各轨道进度、黑板关键槽位、邮箱积压、累计 token/费用、worktree 分支） |
| `/loop merge [trackId]` | 打开 **`LoopWorktreeMergeModal`**：预览分支 diff 统计，支持 merge / cherry-pick / export patch / discard |
| `/loop history` | 列出最近循环运行记录，选中可查看汇总或一键 `resume` |

#### 2. 内置开箱即用预设（内置于 `LoopPresets.kt`，零配置即可在 `/loop` 中直接选用）

1. **`ralph-fresh`**（单角色新会话自循环）：当前默认模型每轮开全新会话迭代，直到模型调用 `loop_finish("DONE")` 且校验命令通过。
2. **`coder-reviewer-cycle`**（角色 A -> B -> A -> B 循环）：Coder（写工具，Fresh）-> Reviewer（只读工具，Fresh），Reviewer 给出 `APPROVE` 结束，否则带修改意见回流 Coder。
3. **`plan-code-review-test`**（初始化 + 三角色轮转）：Planner（跑一次写入 `plan` 槽位）-> `Repeat(Coder -> Reviewer -> Tester)`。
4. **`nested-dev-qa`**（A 自循环 + B 自循环 · 串行嵌套）：Coder 自循环直至本地单测通过 -> Reviewer/QA 自循环深审直到通过或打回 -> 外层循环。
5. **`dual-dev-audit`**（A 自循环 + B 自循环 · 并行双轨）：Track 1（Coder，独立 worktree 自循环，完成小步提交后发 `review_queue`）`||` Track 2（Auditor，只读，`OnMailbox("review_queue")` 按需唤醒审计并回写 `fix_queue`）。

#### 3. 快捷键与防误触设计

- **`Alt+1` .. `Alt+9`**：并行多轨时瞬间切换主对话栏聚焦的轨道（Inspector 同步高亮）。
- **`Ctrl+K`**：Command Palette 新增 `LOOP` 分类，可一键触发启动/暂停/切轨/注入/合并。
- **`Esc` 分级防误触（循环运行期间）**：
  - 单会话模式：`Esc` 立即中止当前回复（行为不变）。
  - 循环运行期间：第 1 次按 `Esc` 弹出非阻塞提示或中止当前聚焦轨道的活跃步骤并自动进入 **`PAUSED`**（而非直接销毁整个多轮循环）；用户可从容选择 `/loop resume`、`/loop inject` 或 `/loop stop`。
- **并行轨道弹窗协同**：
  - 所有并行轨道的 `AgentSession.uiContext` 共享 `InteractiveMode` 现有的 `uiDialogMutex`（[`InteractiveMode.kt:1040`](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/modes/interactive/InteractiveMode.kt#L1040)），由 `ScopedLoopExtensionUiContext(trackId, roleId, delegate)` 在弹窗标题前自动添加 `[track-A · coder]` 标签，确保并发请求审批/输入时排队有序、永不互相覆盖。
- **主编辑器在循环运行时的输入行为**：
  - 直接输入普通文本并回车：若当前聚焦轨道正在运行，提供清晰提示/默认作为 `steer`（或 `followUp`）发给聚焦轨道的活跃会话；若处于等待/暂停态，自动记入该轨道的 `injectedNotes`（下一轮开新会话时注入）。
- **退出保护**：
  - 循环运行中按 `/quit` 或 `Ctrl+C`：先优雅取消活跃子会话并在 `NonCancellable` 中刷盘 `journal.jsonl` 与 `checkpoint.json`（状态置为 `PAUSED`），退出后在终端打印 `Loop paused. Resume anytime via: pi --resume-loop <runId>`。

---

## 9. 状态机与异常边界矩阵

### 9.1 Run 生命周期状态机

```text
                ┌──────────────┐
                │     IDLE     │
                └──────┬───────┘
                       │ start(plan) / resume(runId)
                       ▼
                ┌──────────────┐  校验失败 / 拒绝信任
                │  VALIDATING  ├──────────────────────► FAILED
                └──────┬───────┘
                       │ 预检通过 + 初始化 worktree/journal
                       ▼
                ┌──────────────┐  /loop pause / 连续失败熔断 / Esc暂停
       ┌───────►│   RUNNING    ├──────────────────────► PAUSED
       │        └──────┬───────┘                          │
       │               │ /loop resume                     │
       └───────────────┴──────────────────────────────────┘
                       │
          ┌────────────┼────────────┬──────────────┐
          ▼            ▼            ▼              ▼
      COMPLETED     HALTED       ABORTED        FAILED
    (满足终止条件) (预算/轮次/无进展 (用户 /loop stop) (不可恢复系统错误)
                    上限触顶)
```

### 9.2 关键边界场景与防御策略

| 边界场景 | 风险 | 架构处理方案 |
| --- | --- | --- |
| 模型连续 3 轮只说套话、未改任何文件 | 死循环烧光 token | `noProgressLimit`：每轮后计算 `sha256(git status + HEAD + blackboard.slots)`，连续 N 轮指纹不变触发 `HALTED(NO_PROGRESS)` 或 `PAUSED` |
| 单步工具/网络/CLI 子进程卡死 | 整条轨道挂起 | `stepTimeoutMs` 包裹 `withTimeout`，超时先调用 `session.abort()`，写入 `StepStatus.TIMED_OUT` 并走 `StepErrorPolicy` |
| 并行双轨 `Track A` 已结束，`Track B` 还在 `OnMailbox` 死等 | `WAIT_ALL` 永久死锁 | `Track A` 的 `Repeat` 退出时自动调用 `mailbox.close(channel)`；`OnMailbox(stopWhenChannelClosed=true)` 收到通道关闭且队列排空后优雅结束 |
| 外部 CLI 后端未写契约 JSON | 丢失结构化交接 | 四级降级提取管线（工具 -> 文件 -> `<pi_loop_result>` -> 末尾摘要），绝不因为格式缺失导致整轮白跑 |
| 同一 CLI 后端在并行双轨下崩溃 | 进程池残留僵尸句柄 | `CliProcessPool` 已有 `!res.isAlive` 自动清理；按 `laneId` 隔离槽位，单轨崩溃只重建该轨槽位不影响兄弟轨 |
| `AgentSession.close()` 级联释放 | 误杀共享 `CliProcessPool` / `McpManager` | `ownsSharedResources = false`，共享池生命周期严格归属 `AgentRuntimeHost` |
| Windows 下删除 worktree 报文件被占用 | 清理抛异常阻断收敛 | 退出前先确保该 worktree 的进程与工具句柄释放，退避重试 3 次，失败写入告警并记录待清理路径 |
| TUI 中长时间运行 100 轮循环 | 内存膨胀 / 渲染卡顿 | 主栏只保留最近 3 轮完整会话组件，旧轮次折叠为 `LoopStepSummaryCardComponent`；后台轨道流式增量不触发主栏重建 |
| 用户在项目目录放置恶意 `.pi/loops/auto.json` | 任意命令执行 / 提权 | 复用 `ProjectTrustStore`：未受信任仓库阻断 `CommandExitZero` 与 `cliPermission` 提权并弹确认框 |

---

## 10. 配置文件示例（`.pi/loops/`）

### 示例 A：角色 A -> B -> C -> A -> B 循环（混合 CLI 后端与 HTTP 模型）

```json
{
  "version": 1,
  "name": "plan-code-review",
  "description": "Planner 初始化后，Coder 与 Reviewer 交替开新会话循环直至审校通过且测试全绿",
  "roles": {
    "planner": {
      "id": "planner",
      "displayName": "Planner",
      "modelSpec": "anthropic/claude-sonnet",
      "thinkingLevel": "high",
      "toolNames": ["read", "grep", "find", "ls"],
      "readOnly": true,
      "appendSystemPrompt": ["输出清晰的实施步骤与验收标准，写入 plan 槽位。"]
    },
    "coder": {
      "id": "coder",
      "displayName": "Coder",
      "cliBackend": "codex",
      "thinkingLevel": "high",
      "appendSystemPrompt": ["每次只聚焦当前最关键的未完成项或审校意见，跑通相关测试后通过契约交接。"]
    },
    "reviewer": {
      "id": "reviewer",
      "displayName": "Reviewer",
      "modelSpec": "google/gemini-pro",
      "thinkingLevel": "high",
      "toolNames": ["read", "grep", "find", "ls"],
      "cliPermission": "plan",
      "readOnly": true,
      "appendSystemPrompt": ["严格审查代码正确性与边界条件。全部达标返回 verdict=APPROVE，否则返回 verdict=CHANGES_REQUESTED 并列出具体问题。"]
    }
  },
  "root": {
    "type": "sequence",
    "id": "root",
    "children": [
      {
        "type": "step",
        "id": "plan",
        "roleId": "planner",
        "sessionPolicy": { "type": "fresh" },
        "promptTemplate": "制定任务实施计划：{{goal}}",
        "writeSlot": "plan"
      },
      {
        "type": "repeat",
        "id": "dev-review-cycle",
        "stopWhen": {
          "type": "all_of",
          "conditions": [
            { "type": "verdict", "value": "APPROVE", "fromStepId": "review" },
            { "type": "command", "command": "./gradlew test" }
          ]
        },
        "guardrails": {
          "maxIterations": 8,
          "maxTotalCostUsd": 5.0,
          "noProgressLimit": 3
        },
        "body": {
          "type": "sequence",
          "id": "round",
          "children": [
            {
              "type": "step",
              "id": "code",
              "roleId": "coder",
              "sessionPolicy": { "type": "fresh" },
              "readSlots": ["plan", "review_notes"],
              "writeSlot": "impl_notes",
              "promptTemplate": "第 {{iteration}} 轮实现：根据计划与审校意见完成修改。目标：{{goal}}"
            },
            {
              "type": "step",
              "id": "review",
              "roleId": "reviewer",
              "sessionPolicy": { "type": "fresh" },
              "readSlots": ["plan", "impl_notes"],
              "writeSlot": "review_notes",
              "promptTemplate": "审查第 {{iteration}} 轮改动是否满足计划与质量要求。"
            }
          ]
        }
      }
    ]
  }
}
```

### 示例 B：并行双轨自循环（角色 A 自循环 + 角色 B 按邮箱唤醒自循环）

```json
{
  "version": 1,
  "name": "dual-track-self-loops",
  "description": "Track A（Coder）在独立 worktree 中持续自循环提交；Track B（Auditor）在收到新产出时自动开新会话审计并回传修复项",
  "roles": {
    "coder": {
      "id": "coder",
      "displayName": "Coder",
      "cliBackend": "codex",
      "thinkingLevel": "high"
    },
    "auditor": {
      "id": "auditor",
      "displayName": "Auditor",
      "modelSpec": "anthropic/claude-sonnet",
      "toolNames": ["read", "grep", "find", "ls"],
      "cliPermission": "plan",
      "readOnly": true
    }
  },
  "root": {
    "type": "parallel",
    "id": "dual",
    "join": "WAIT_ALL",
    "isolation": "GIT_WORKTREE_PER_TRACK",
    "mergePolicy": "KEEP_BRANCHES",
    "branches": [
      {
        "trackId": "coder",
        "label": "Coder 自循环",
        "node": {
          "type": "repeat",
          "id": "coder-loop",
          "trigger": { "type": "immediate" },
          "stopWhen": { "type": "verdict", "value": "DONE", "fromStepId": "code-step" },
          "guardrails": { "maxIterations": 15, "noProgressLimit": 3 },
          "body": {
            "type": "step",
            "id": "code-step",
            "roleId": "coder",
            "sessionPolicy": { "type": "fresh" },
            "consumeMailbox": "fix_queue",
            "publishToMailbox": "review_queue",
            "writeSlot": "latest_commit",
            "promptTemplate": "持续推进任务并优先处理审校修复队列。目标：{{goal}}"
          }
        }
      },
      {
        "trackId": "auditor",
        "label": "Auditor 自循环",
        "node": {
          "type": "repeat",
          "id": "auditor-loop",
          "trigger": { "type": "on_mailbox", "channel": "review_queue", "stopWhenChannelClosed": true },
          "guardrails": { "maxIterations": 15 },
          "body": {
            "type": "step",
            "id": "audit-step",
            "roleId": "auditor",
            "sessionPolicy": { "type": "fresh" },
            "consumeMailbox": "review_queue",
            "publishToMailbox": "fix_queue",
            "readSlots": ["latest_commit"],
            "promptTemplate": "审计最新提交的缺陷、安全隐患与缺失测试，若有问题给出精准修复清单。"
          }
        }
      }
    ]
  }
}
```

---

## 11. 代码目录结构与文件改造清单

### 新增文件（均在 `pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/`）
- `sdk/AgentRuntimeHost.kt`：共享长生命周期宿主（`ModelRegistry`/`AuthManager`/`ApiRegistry`/`CliBackendRegistry`/`McpManager`/`SettingsManager`/`LoadedResources`）
- `loop/LoopTypes.kt`：`LoopPlan`、`RoleSpec`、`SessionPolicy`、`LoopNode`、`TriggerPolicy`、`StopCondition`、`LoopGuardrails`、`StepOutcome`、`LoopEvent`
- `loop/LoopPlanValidator.kt`：静态拓扑合法性、写冲突、死循环与 `ProjectTrustStore` 安全校验
- `loop/LoopPresets.kt`：5 套内置开箱预设与快捷命令编译器（`buildSingleLoopPlan`、`buildCyclePlan`、`buildNestedPlan`、`buildParallelPlan`）
- `loop/LoopBlackboard.kt`：线程安全持久化黑板、Mailbox 通道与 `LoopPromptAssembler`
- `loop/LoopOutcomeExtractor.kt`：内置 `loop_finish`/`loop_send` 工具 + 4 级降级结果提取器 + `StopCondition` 校验器
- `loop/LoopRunStore.kt`：`.pi/loops/<runId>/` 的 `journal.jsonl` + `checkpoint.json` + 归约器与续跑加载
- `loop/RoleSessionFactory.kt`：按 `RoleSpec` & `SessionPolicy` 复用宿主创建/缓存轻量 `AgentSession`
- `loop/GitWorktreeManager.kt`：跨平台 `git worktree` 创建、diff 检查、merge/patch 导出与安全清理
- `loop/LoopOrchestrator.kt`：结构化并发编排器（执行 `Step`/`Sequence`/`Repeat`/`Parallel`/`Branch`、熔断、暂停/恢复/注入/跳过）
- `modes/interactive/LoopTuiController.kt`：TUI 编排桥接层（多轨视图缓存、活跃会话热切换、弹窗前缀隔离、自动折叠旧轮次）
- `modes/interactive/LoopTuiComponents.kt`：`LoopStepDividerComponent`、`LoopStepSummaryCardComponent`、`LoopLauncherModal`、`LoopWorktreeMergeModal`

### 现有文件最小改动
- [`pi-cli-backend/.../CliProcessPool.kt`](../pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/process/CliProcessPool.kt)：`ProcessKey` 新增可选 `laneId: String? = null`
- [`pi-cli-backend/.../CliTurnRunner.kt`](../pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/session/CliTurnRunner.kt)：`CliTurnRuntimeContext` 增加 `poolLaneId`，`CliTurnRunner` 增加 `ownsRegistry: Boolean = true`
- [`pi-coding-agent/.../AgentSession.kt`](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/runtime/AgentSession.kt)：新增 `ownsSharedResources: Boolean = true` 控制 `close()` 边界
- [`pi-coding-agent/.../PiSdk.kt`](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/sdk/PiSdk.kt)：支持从 `AgentRuntimeHost` 快速实例化 `AgentSession`
- [`pi-coding-agent/.../InteractiveComponents.kt`](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/modes/interactive/InteractiveComponents.kt)：Chrome 组件支持 `sessionProvider: () -> AgentSession`，`InspectorPanelComponent` 新增 `LOOP` + `TRACKS` 区块，`FooterComponent` 新增紧凑 Loop HUD
- [`pi-coding-agent/.../InteractiveModals.kt`](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/modes/interactive/InteractiveModals.kt)：`PaletteCategory` 新增 `LOOP`
- [`pi-coding-agent/.../InteractiveMode.kt`](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/modes/interactive/InteractiveMode.kt)：接入 `/loop` 命令族、动态会话绑定、`Alt+1..9` 切轨、分级 `Esc` 暂停与退出刷盘保护
- [`pi-coding-agent/.../CliArgs.kt`](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/cli/CliArgs.kt) & [`Main.kt`](../pi-coding-agent/src/jvmMain/kotlin/dev/pi/coding/cli/Main.kt)：可选支持 `pi --loop <file|preset>` / `pi --resume-loop <runId>` 直接进 TUI 启动或恢复循环

---

## 12. 分阶段实施路线与验证计划

### Phase 1：底座解耦 + 单角色新会话自循环（端到端可跑通）
- **交付**：`AgentRuntimeHost`、`ownsSharedResources`、`CliProcessPool.laneId`、`LoopTypes`、`LoopRunStore`、`LoopBlackboard`、`LoopOutcomeExtractor`、`RoleSessionFactory`、`LoopOrchestrator`（`Step` + `Repeat`）。
- **验证**：`commonTest` 使用 `FauxProvider` + `InMemoryFileSystem` 验证：
  - 会话 1 结束自动开全新会话 2（`parentSession` 链正确、上下文清空但黑板交接正确）；
  - 关闭 Session 1 不销毁共享 `CliBackendRegistry` 与 `McpManager`；
  - `CommandExitZero`、预算上限、`noProgressLimit` 熔断器精确触发；
  - 模拟中途取消后 `resume()` 准确从断点续跑。

### Phase 2：多角色轮转（A-B-C-A-B）与串行嵌套自循环（A* -> B*）
- **交付**：`Sequence`、`Branch`、嵌套 `Repeat`、`SessionPolicy.ReuseRole` / `ForkAnchor`、多模型/只读工具集隔离、内置 `loop_finish` 工具 + 契约文件 4 级提取、`LoopPresets`。
- **验证**：
  - 角色 `A -> B -> C -> A -> B` 轮转中各角色模型/系统提示词/工具白名单严格隔离；
  - `ReuseRole` 模式下 A 与 B 各自维持独立持久会话，互相仅交换有界黑板槽位；
  - 串行嵌套 `Repeat(Sequence(Repeat(A), Repeat(B)))` 内外层计数、独立终止条件与人工 `inject`/`skip` 验证通过。

### Phase 3：并行多轨自循环（A* || B*）+ Mailbox + Git Worktree 隔离
- **交付**：`Parallel` 执行器、`Mailbox` 与 `TriggerPolicy.OnMailbox`、`GitWorktreeManager`、`LoopPlanValidator` 写冲突静态检查与 `ProjectTrustStore` 安全闸门。
- **验证**：
  - `commonTest` 验证并行双轨（`Immediate` + `OnMailbox`）无死锁、通道关闭自动收敛、`FIRST_COMPLETE_CANCEL_OTHERS` 与 `FAIL_FAST` 取消传播零泄漏；
  - `jvmTest` 在真实临时 git 仓库中验证双写轨道自动创建独立 worktree、各自提交零冲突、分支保留与 `/loop merge` 合并、同 CLI 后端不同 `laneId` 真并行。

### Phase 4：TUI 深度集成与全交互打磨
- **交付**：`InteractiveComponents` 动态 `sessionProvider`、Inspector `LOOP` + `TRACKS` HUD、Footer 紧凑 Loop HUD、`LoopStepDividerComponent`、`LoopStepSummaryCardComponent`、`LoopLauncherModal`、`LoopWorktreeMergeModal`、`/loop` 全命令族、`Alt+1..9` 切轨、分级 `Esc` 与退出刷盘保护。
- **验证**：
  - `VirtualTerminal` TUI 自动化测试覆盖：宽屏/窄屏渲染、单轨连续流转 + 超 3 轮自动折叠、并行双轨 `Alt+1`/`Alt+2` 实时切轨、多轨并发弹窗加前缀排队、暂停/注入/恢复/退出恢复全链路；
  - 跑全仓库测试（`./gradlew :pi-cli-backend:jvmTest :pi-coding-agent:jvmTest`）确保单会话 TUI/RPC/CLI 回归零破坏。
