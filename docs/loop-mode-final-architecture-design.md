# KMP-Pi 循环模式（Loop Mode）最终定稿架构设计方案

- **文档版本**：v2.0 Final（六方案评审融合定稿）
- **定稿时间**：2026-12-26 (+08:00)
- **适用仓库**：`F:\Github\KMP-Pi`（Pure KMP `commonMain` 核心，跨 JVM / Android / iOS / Desktop Native / JS）
- **实施基线**：以结构化循环 AST（D5）为主骨架，融合单一事件溯源账本与两阶段邮箱（D6）、每泳道独立 CLI 进程池（D1）、`terminate=true` 早停与四端协议（D2）、Worktree 工程化与差值计费（D4）、不脏仓选址与 `CustomCwd`（D3），并一并修复源码核验发现的 5 个隐藏暗坑。

---

## 1. 目标范围与硬不变量

### 1.1 覆盖的五大循环拓扑（统一原语表达，零模式特判）

1. **单会话自循环（Fresh-Session / Ralph Loop）**：单角色会话自然结束或主动交接后，自动以全新 `SessionManager` 开启新会话，携精炼交接包继续推进，对抗上下文腐化。
2. **多角色轮转与条件打回（`A -> B -> C -> A -> B`）**：不同角色独立模型（HTTP API / OAuth / `codex-cli` / `claude-cli` / `agy-cli` / `acp-*`）、系统提示词、工具白名单、CLI 权限策略与会话策略，支持基于 `verdict` / `blackboard` / `verifier` 条件路由与审校打回。
3. **嵌套阶段自循环（`(A* -> B*)*`）**：内层每个 `Repeat` 拥有独立迭代计数、停止条件、单步超时与预算护栏。
4. **并行多轨自循环（`A* || B*`）**：多条独立 `ParallelBranch` 并发运行，支持 `Immediate` / `Cooldown` / `OnMailbox` / `Interval` 触发与事件驱动唤醒，避免只读审计轨盲目空转。
5. **分叉汇合（Fork-Join，`Init -> (A* || B*) -> Judge`）**：`Sequence` 与 `Parallel` 自由组合，支持 `WAIT_ALL` / `FIRST_COMPLETE_CANCEL_OTHERS` / `FAIL_FAST` 三种汇合策略。

### 1.2 硬不变量（Hard Invariants）

1. **零侵入 `:pi-agent-core`**：`AgentLoop` 保持纯粹的单次 turn-loop 语义；编排核心位于 `:pi-coding-agent` 的 `dev.pi.coding.loop`（纯 `commonMain`，严禁引用 `dev.pi.tui.*` 或 `dev.pi.coding.modes.interactive.*`）。
2. **禁止事件回调重入**：所有步推进均在编排协程中 `await session.prompt(...)` 正常返回后执行，绝不在 `AgentSettled` 或 `AgentEnd` 回调中同步调用 `newSession()` / `prompt()`（规避 `AgentSession.kt:807-890` 中 `promptRunning` 与 `activePrompts` 在 `finally` 才复位导致的 `requireIdle()` 异常）。
3. **严格资源所有权隔离**：
   - `LoopRuntimeHost` 统一持有并管理共享长生命周期设施（`SettingsManager`、`ModelRegistry`、`AuthManager`、`ApiRegistry`、`McpManager`、`forwardedMcpSpecs`、根 `CliBackendRegistry`）。
   - 子会话设 `ownsMcpManager = false` 与 `ownsCliBackendRegistry = false`（并透传至 `CliTurnRunner.ownsRegistry`），关闭单步会话绝不销毁共享池或共享 MCP 连接。
   - 共享 `ModelRegistry` 在 `LoopRuntimeHost` 初始化时一次性完成模型与 CLI 缓存同步，子会话创建时设置 `skipModelRegistryMutation = true`，消除并发写竞争（修复 `PiSdk.kt:127-167`）。
   - 共享 `McpManager` 时显式透传 `forwardedMcpSpecs`（修复 `PiSdk.kt:349-380` 外部注入 `mcpManager` 导致 CLI 后端丢失 MCP 透传的缺陷）。
4. **并发 CLI 进程池零竞争**：通过 `CliBackendRegistry.forkForLane()` 为每条并行分支创建独立 `CliProcessPool`（共享驱动工厂与磁盘发现缓存），彻底避免 `CliProcessPool.kt:22-82` 同 `(providerId, normalizedCwd)` 的 `slotMutex` 串行阻塞与异构指纹驱逐；分支退出时关闭自有池并释放 Windows 目录句柄。
5. **Fail-Closed 安全边界**：
   - `ProjectTrustStore.detectProjectConfigFiles` 纳入 `.pi/loops/` 目录下的计划文件。
   - 未受信任项目禁止自动加载项目级 `.pi/loops/*.json`、禁止自动执行 Shell Verifier 命令、禁止隐式提升至 `AUTO`/`YOLO` 权限（不依赖 `CliBackendConfig.kt:147-156` 当前默认回退 `YOLO` 的行为，循环引擎显式覆写权限）。
   - `RoleSpec.readOnly == true` 在**运行期强制收口**：强制裁除 `write`/`edit`/`bash`/`powershell` 工具、默认关闭 MCP（除非显式只读白名单）、强制设置 `cliPermission = CliPermissionPolicy.PLAN`，杜绝静态校验绕过。
   - 无人值守模式显式受 `UnattendedApprovalPolicy`（默认 `FAIL_CLOSED`）管控，不因等待交互确认而死挂。
6. **单一事实源与不脏仓持久化**：
   - 运行账本落盘于 `<sessionDir>/loops/<runId>/`（默认不污染目标代码仓的 `git status`，不破坏写角色防空转指纹）。
   - `ledger.jsonl` 为**单一 append-only 事件溯源日志**（进程内单 `Mutex` 串行追加），配合 `plan.json` 冻结快照与 `checkpoint.json` 原子覆写缓存；Mailbox 采用**两阶段 `peek` -> `StepCompleted.ackedMailIds` 确认**，崩溃绝不丢消息。
7. **默认写隔离与跨 Worktree 可见性**：
   - 启动前 `LoopPlanValidator` 静态校验并发写分支数量；2 条及以上写分支共享同一目录时默认阻断（除非使用 `GIT_WORKTREE_PER_TRACK`、`SERIALIZE_WORKSPACE_LOCK` 或 `CustomCwd` 不同目录）。
   - 支持只读审计轨显式绑定到目标写轨工作区（`WorkspaceBinding.FollowTrack(trackId)`），彻底解决并行 `GitWorktree` 下只读审计轨在主目录看不到写轨改动的悖论。

---

## 2. 总体分层与模块边界

```text
+------------------------------------------------------------------------------+
| 入口与消费层 (pi-coding-agent)                                                 |
|  InteractiveMode (/loop, HUD, Tabs, Overview) | CLI (pi loop) | JSON | RPC   |
+----------------------------------+-------------------------------------------+
                                   | LoopRunHandle + StateFlow<LoopRunSnapshot> + Flow<LoopEvent>
                                   v
+------------------------------------------------------------------------------+
| 循环编排核心层: dev.pi.coding.loop (pure commonMain, 无 TUI 依赖)               |
|  +------------------+  +------------------+  +----------------------------+  |
|  | LoopPlan & AST   |  | LoopPlanValidator|  | LoopPresets & Shorthand    |  |
|  | Step/Seq/Repeat/ |  | (静态合法性/写冲  |  | (self/ring/phased/parallel)|  |
|  | Parallel/Branch  |  |  突/安全门控)     |  |                            |  |
|  +--------+---------+  +--------+---------+  +-------------+--------------+  |
|           +---------------------+--------------------------+                 |
|                                 v                                            |
|  +------------------------------------------------------------------------+  |
|  | LoopOrchestrator (协程调度 / 预算与停滞护栏 / 暂停·单步·Steer·中止)      |  |
|  +-----+-------------------+----------------------+-------------------+---+  |
|        |                   |                      |                   |      |
|        v                   v                      v                   v      |
|  +-----------+      +-------------+       +---------------+    +----------+  |
|  | LoopLedger|      | LoopComms   |       | WorkspaceMgr  |    | Outcome  |  |
|  | (append-  |      | (Blackboard |       | (Shared/RO/   |    | Extractor|  |
|  |  only     |      |  + 2-Phase  |       |  Lock/Custom/ |    | (4-Tier  |  |
|  |  JSONL)   |      |  Mailbox)   |       |  GitWorktree) |    | +Gate)   |  |
|  +-----+-----+      +-------------+       +-------+-------+    +----+-----+  |
|        |                                          |                 |        |
+--------|------------------------------------------|-----------------|--------+
         |                                          v                 v
         |            +--------------------------------------------------------+
         |            | LoopRuntimeHost & RoleSessionPool                      |
         |            | - 共享 ModelRegistry(冻结)/Auth/Api/McpManager+Specs   |
         |            | - 按 Track forkForLane() 独立 CliBackendRegistry/Pool  |
         |            | - AgentSession(ownsMcp=false, ownsCliRegistry=false)   |
         |            +--------------------------+-----------------------------+
         v                                       v
+------------------+               +-------------------------------------------+
| <sessionDir>/    |               | 现有底层 (最小侵入)                        |
|   loops/<runId>/ |               | - :pi-agent-core (零改动)                  |
|   plan.json      |               | - :pi-cli-backend (+ownsRegistry/+fork)   |
|   ledger.jsonl   |               | - :pi-coding-agent (PiSdk/Session/IO/TUI) |
+------------------+               +-------------------------------------------+
```

---

## 3. 核心领域模型（`package dev.pi.coding.loop`）

全部配置与事件类型使用 `@Serializable`（兼容 `PiAiJson`），统一放在 `pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/loop/`。

### 3.1 角色、会话策略与工作区绑定（`LoopTypes.kt`）

- **`RoleSpec`**：
  - `id: String`、`description: String = ""`、`systemPrompt: String? = null`、`appendSystemPrompt: List<String> = emptyList()`
  - `modelSpec: String? = null`、`provider: String? = null`、`cliBackend: String? = null`、`thinkingLevel: ThinkingLevel? = null`
  - `toolNames: List<String>? = null`、`noTools: Boolean = false`、`enableMcp: Boolean? = null`
  - `cliPermission: CliPermissionPolicy? = null`、`readOnly: Boolean = false`
- **`SessionPolicy`**（封闭多态）：
  - `Fresh`（默认 Ralph Loop：每步开启新 `SessionManager`，`parentSession` 指向同轨上一步）
  - `ReuseRole(maxStepsPerSession: Int? = null, maxContextRatio: Double? = 0.75)`（同轨同角色复用会话，达阈值自动滚动新会话；成本/Token 使用**差值统计**防止重复累加）
- **`WorkspaceBinding`**（支持单仓共享、只读、跨目录、锁隔离、Git Worktree 与跨 Worktree 追踪）：
  - `SharedCwd`
  - `ReadOnlyCwd`
  - `CustomCwd(path: String, readOnly: Boolean = false)`
  - `GitWorktree(baseRef: String = "HEAD", branchPrefix: String = "pi-loop", commitEachStep: Boolean = false, mergePolicy: WorktreeMergePolicy = WorktreeMergePolicy.KEEP_BRANCHES, cleanupOnSuccess: Boolean = false)`
  - `FollowTrack(targetTrackId: String, readOnly: Boolean = true)`（只读审计轨动态解析并绑定到目标写轨的 worktree 或 cwd，消除不可见悖论）
- **`ParallelWorkspacePolicy`**：
  - `SHARED_IF_SINGLE_WRITER`（默认，静态预检写轨 `<= 1`）
  - `GIT_WORKTREE_PER_TRACK`（每个写轨自动分配独立 worktree，只读轨可 `FollowTrack` 或共享）
  - `SERIALIZE_WORKSPACE_LOCK`（非 Git 仓退路，单步获取全局写锁）

### 3.2 五原语结构化循环 AST（`LoopNode`）

1. **`Step`**：`id`, `roleId`, `promptTemplate`, `sessionPolicy = Fresh`, `readSlots`, `writeSlot?`, `consumeMailbox?`, `publishToMailbox?`, `verifier?`, `requireHumanApproval = false`, `stepTimeoutMs?`, `onError: StepErrorPolicy = RETRY_THEN_PAUSE`, `maxStepRetries = 1`
2. **`Sequence`**：`id`, `steps: List<LoopNode>`, `stopOnVerdict: Set<String> = emptySet()`（显式支持在 `Sequence` 内遇终止信号提前跳出，消除歧义）
3. **`Repeat`**：`id`, `body: LoopNode`, `trigger: TriggerPolicy = Immediate`, `stopWhen: StopCondition = Never`, `guardrails: LoopGuardrails? = null`, `emitOnExitSlot: Pair<String, String>? = null`, `closeMailboxesOnExit: List<String> = emptyList()`（补齐 D5 缺失字段，防止下游 `OnMailbox` 死等）
4. **`Parallel`**：`id`, `branches: List<ParallelBranch>`, `join: JoinPolicy = WAIT_ALL`, `workspacePolicy: ParallelWorkspacePolicy = SHARED_IF_SINGLE_WRITER`
   - `ParallelBranch(trackId, label, node, workspace: WorkspaceBinding? = null)`
5. **`Branch`**：`id`, `selector: BranchSelector`（`LastVerdict(stepId?)` / `BlackboardEquals(key)` / `LastVerifierPassed(stepId?)`）, `cases: Map<String, LoopNode>`, `otherwise: LoopNode? = null`

### 3.3 触发器、停止条件与护栏

- **`TriggerPolicy`**：`Immediate`、`Cooldown(delayMs)`、`Interval(intervalMs)`、`OnMailbox(channel, runFirstImmediately = false, idleTimeoutMs: Long? = null)`（显式消除首轮是否等待的歧义；当通道关闭且队列为空时干净结束所在 `Repeat`）。
- **`StopCondition`**：`Never`、`VerdictEquals(verdict, fromStepId?)`、`VerdictIn(verdicts, fromStepId?)`、`BlackboardEquals(key, expected)`、`CommandExitZero(command, timeoutMs = 120_000L)`、`AllOf(conditions)`、`AnyOf(conditions)`、`Not(condition)`。
- **`LoopGuardrails`**：
  - `maxIterations: Int = 20`、`maxTotalSteps: Int = 100`、`maxTotalTokens: Long? = null`、`maxTotalCostUsd: Double? = null`
  - `maxWallClockMs: Long? = null`、`stepTimeoutMs: Long = 900_000L`
  - `maxConsecutiveFailures: Int = 3`、`errorBackoffBaseMs: Long = 2_000L`、`errorBackoffMaxMs: Long = 60_000L`
  - `noProgressLimit: Int = 3`、`onStagnation: StagnationAction = PAUSE`
  - `unattendedApproval: UnattendedApprovalPolicy = FAIL_CLOSED`

---

## 4. 四级结果提取、工具早停与防空转

### 4.1 跨后端四级 `StepOutcome` 提取管线（`LoopOutcomeExtractor.kt`）

1. **Tier 1 · 内置控制工具 `loop_handoff`（本地 HTTP/SDK 模型首选）**：
   - 通过 `LoopSessionExtension` 注册 `loop_handoff(verdict, summary, done, nextFocus, blackboardWrites, mailChannel, mailMessage)` 与只读查询工具 `loop_read_blackboard`。
   - `loop_handoff` 捕获结构化结果并返回 `AgentToolResult(..., terminate = true)`；利用 `AgentLoop.kt:435-455` 跳过多余 LLM 续写往返。同时在 `StepContext` 中记录捕获结果，即便模型并行调用了其他未设 `terminate=true` 的工具导致 `shouldTerminateToolBatch`（`all` 语义）未立即早停，最终提取仍以捕获的显式信号为准。
2. **Tier 2 · 外部 CLI 契约文件（外部可写 CLI 后端首选）**：
   - 当 `agent.activeCapabilities.executesToolsExternally == true` 且非 `readOnly` 时，在 `<loop_contract>` 中提供步级唯一路径 `<runDir>/handoffs/<stepRunId>.json`。
3. **Tier 3 · 结构化文本尾块（外部只读 CLI `PLAN` / 零工具角色首选）**：
   - 解析末条 `AssistantMessage` 文本中最后一个 `<pi_loop_result>{...}</pi_loop_result>` JSON 块（要求位于闭合标签对内且合法 JSON，防止正文中示例文本误解析）。
4. **Tier 4 · 自然结束兜底**：
   - 取末条 `AssistantMessage` 尾部截断文本（上限 4,000 chars）；`StopReason.ERROR`/`ABORTED` 标 `FAILED`，其余默认 `verdict = "CONTINUE"`。

随后若该 `Step` 配置了 `StepVerifierSpec`（Shell 命令），在目标工作区运行 `ProcessExecutor.executeWithSpill(..., timeoutMs)`；校验失败时强制标记 `verifierPassed = false`，阻止 `DONE`/`APPROVED` 触发停止，并把截尾日志附加到 `HandoffPacket` 交下一轮修复。

### 4.2 读写分离的防空转指纹

- **写角色**：`sha256(gitHead + gitStatusPorcelain + normalizedVerdictAndSummary + blackboardVersion)`
- **只读角色**：`sha256(normalizedVerdictAndSummary + latestAckedMailSeq + blackboardVersion)`（避免主仓其他写轨修改导致只读轨误判为有进展，也避免无 Git 目录失效）。

---

## 5. 单一事件溯源持久化、两阶段邮箱与崩溃恢复

### 5.1 存储布局（不污染项目仓库）

默认位于 `<sessionDir>/loops/<runId>/`（测试/自定义模式可指定 `storageDir`）：
```text
<sessionDir>/loops/<runId>/
├── plan.json            # 启动冻结的 LoopPlan + baseCommitSha + planHash (原子写)
├── ledger.jsonl         # 唯一事实源：单 Mutex 追加的 LoopLedgerEntry 事件流
├── checkpoint.json      # 由 LoopStateReducer.reduce(ledger) 派生的恢复加速快照 (原子写)
└── handoffs/            # 仅外部可写 CLI 使用的步级临时交接文件
```

### 5.2 事件溯源与两阶段 Mailbox 协议

`LoopLedgerEntry`（单调 `seq: Long`、`timestampMs: Long`）：
- `RunStarted(runId, planHash, goal, baseCwd, baseCommitSha)`
- `TrackWorkspaceBound(trackId, effectiveCwd, branchName?, isWorktree)`
- `StepStarted(stepRunId, trackId, nodePath, nodeId, roleId, iteration, sessionFile?)`
- `StepCompleted(stepRunId, trackId, nodePath, nodeId, roleId, iteration, outcome, sessionFile?, deltaTokens, deltaCostUsd, ackedMailIds, blackboardWrites, outgoingMails)`
- `DirectiveEnqueued(directiveId, trackId?, text, mode)` / `DirectiveConsumed(directiveId, stepRunId)`（纯追加，不就地改写旧记录）
- `MailboxClosed(channel)`
- `RunStatusChanged(status, reason?)`

**两阶段 Mailbox 保证不丢不重**：
1. 步骤启动前调用 `mailbox.peek(channel, limit)` 读取未确认消息并拼入首条 Prompt，**不消费游标**。
2. 步骤完成后，将 `ackedMailIds` 与步内产生的 `outgoingMails`、`blackboardWrites` 打包进**同一条 `StepCompleted` 账本记录**一次提交（提交成功后再唤醒等待 `OnMailbox` 的下游协程）。
3. 进程在步中崩溃时，`StepStarted` 无对应 `StepCompleted`，重启恢复重放 `ledger.jsonl`（自动忽略末行断电截断半行 JSON）：已完成的步骤不重跑，未确认的邮件重新可见，`Fresh` 步骤按新会话幂等重跑（`parentSession` 指向中断会话），复用尚存的 worktree。

---

## 6. 底座改造与真实源码暗坑修复清单

| 模块 / 文件 | 精确改动点 | 解决的源码问题 |
| :--- | :--- | :--- |
| `pi-coding-agent/.../platform/PlatformIo.kt` + 5 个平台/内存实现 | `FileSystem` 新增带默认实现的 `writeAtomicText(path, content)` 与 `delete(path): Boolean`；在 JVM（含 Windows 3 次重试退避）/ Android / Native / JS / `InMemoryFileSystem`（加 `PiLock` 并发安全）实现 | 保障 `plan.json`/`checkpoint.json` 跨平台原子替换、worktree/临时文件清理及并发 `commonTest` 线程安全 |
| `pi-cli-backend/.../session/CliTurnRunner.kt` | 新增 `ownsRegistry: Boolean = true`；`close()` 仅在 `ownsRegistry == true` 时调用 `registry.closeAll()` | 阻止单步 `AgentSession.close()` 永久不可逆销毁共享 `CliProcessPool` |
| `pi-cli-backend/.../session/CliBackendRegistry.kt` | 新增 `forkForLane(idleTimeoutMs)`：复用驱动工厂/发现缓存路径与 customAcp 配置，创建独立 `CliProcessPool` | 彻底解决同 `cwd` 并行泳道在 `CliProcessPool.slotMutex` 串行阻塞与异构指纹驱逐 |
| `pi-coding-agent/.../runtime/AgentSession.kt` | 新增 `ownsMcpManager: Boolean = true`、`ownsCliBackendRegistry: Boolean = true`（`close()` 按所有权释放）；新增只读 `currentContextTokenEstimate(): Long` | 防止步级会话误关共享 `McpManager` 与 `CliBackendRegistry` |
| `pi-coding-agent/.../sdk/PiSdk.kt` | `CreateAgentSessionOptions` 新增 `ownsMcpManager: Boolean?`、`ownsCliBackendRegistry: Boolean?`、`forwardedMcpServers: List<CliMcpServerSpec>?`、`skipModelRegistryMutation: Boolean = false` | 修复共享 `McpManager` 丢 `forwardedMcpSpecs`（`PiSdk.kt:349-380`）与并发改共享 `ModelRegistry`（`PiSdk.kt:127-167`） |
| `pi-coding-agent/.../resources/ProjectTrust.kt` | `detectProjectConfigFiles(cwd, fs)` 检测 `<cwd>/.pi/loops` 下的 `*.json`；新增 `hasProjectLoopConfig(cwd, fs)` | 未信任仓库自动阻断项目级循环配置、Shell Verifier 与权限提权 |
| `pi-coding-agent/.../cli/CliArgs.kt` & `jvmMain/.../cli/Main.kt` | 新增一级子命令 `pi loop <run|self|ring|parallel|resume|list|status|validate>` 与 `--loop <spec>` / `--resume-loop <runId>` | 完整 CLI 与 Headless / JSON / TUI 启动入口 |
| `pi-coding-agent/.../modes/RpcMode.kt` | 新增 `loop_start` / `loop_resume` / `loop_pause` / `loop_step_once` / `loop_steer` / `loop_stop` / `loop_get_state` 命令与 `loop_event` 推送 | 完整 JSONL RPC 控制面 |
| `pi-coding-agent/.../modes/interactive/InteractiveComponents.kt` / `InteractiveModals.kt` / `InteractiveMode.kt` | 4 个 Chrome 组件向后兼容支持 `sessionProvider: () -> AgentSession` + `loopSnapshotProvider`；新增 `PaletteCategory.LOOP`、`LoopLaneBarComponent`、`LoopStepDividerComponent`、`LoopStepSummaryCardComponent`、`/loop` 命令族、快捷键、`0: Overview` 跨轨总览与 3 轮折叠防 OOM | 原生融入 GRIS Split / Monolith / Regular 三布局，支持零冷启热切换与人工介入 |

---

## 7. 六波实施路线与验收门禁

1. **Wave 1 · 底座与基础设施隔离改造**：
   - `PlatformIo`（`writeAtomicText` / `delete` / `InMemoryFileSystem` 线程安全）、`CliTurnRunner.ownsRegistry`、`CliBackendRegistry.forkForLane()`、`AgentSession` 所有权 + `currentContextTokenEstimate()`、`PiSdk` 共享透传与防并发写、`ProjectTrust.detectProjectConfigFiles` 纳入 `.pi/loops`。
   - **验收**：编写单元测试覆盖所有权隔离、进程池独立性、共享 MCP 透传、`ProjectTrust` 与 `FileSystem` 原子写/删，跑通 `:pi-cli-backend:jvmTest` 与 `:pi-coding-agent:jvmTest`。
2. **Wave 2 · 纯 KMP 循环核心模型、校验器、预设与事件溯源账本**：
   - `LoopTypes.kt`、`LoopEvents.kt`、`LoopPlanValidator.kt`、`LoopPresets.kt`、`LoopPlanLoader.kt`（含信任检查与 Role Markdown 加载）、`LoopLedger.kt`（单一 append-only JSONL + `LoopStateReducer` + 断电半行容错 + 两阶段 Mailbox + Blackboard）。
   - **验收**：`commonTest` 全覆盖序列/反序列化、静态写冲突/安全校验、账本重放、半行截断与两阶段 Mailbox 崩溃恢复。
3. **Wave 3 · 编排引擎、工作区管理、四级提取与安全护栏**：
   - `LoopRuntimeHost.kt`、`RoleSessionPool.kt`、`LoopWorkspaceManager.kt`（`Shared`/`ReadOnly`/`CustomCwd`/`FollowTrack`/`GitWorktree` 含 `baseCommitSha` 冻结、参数防注入校验与 Windows 重试清理）、`LoopOutcomeExtractor.kt`、`LoopPromptAssembler.kt`、`LoopOrchestrator.kt`（5 原语 AST 执行器、预算/差值计费/超时/指数退避/防空转/控制面 `pause`/`resume`/`stepOnce`/`steer`/`abort`）。
   - **验收**：离线 `commonTest`（`FauxProvider` + `InMemoryFileSystem`）全覆盖单角色自循环、A→B→C 条件打回、嵌套 `(A*→B*)*`、并行 `A* || B*` + `OnMailbox` 唤醒、Fork-Join、超时与预算熔断、只读硬剥离、崩溃续跑；`jvmTest` 实测真 `git worktree` 隔离与收敛。
4. **Wave 4 · CLI、JSON 与 RPC 多端协议接入**：
   - `LoopCli.kt`、`CliArgs.kt`、`Main.kt`、`PrintMode`/JSON NDJSON 流输出、`RpcMode.kt` 7 个 `loop_*` 命令与 `loop_event` 推送。
   - **验收**：CLI 参数解析、`pi loop validate/self/run/resume/list` 端到端测试、RPC 全命令闭环测试。
5. **Wave 5 · TUI 交互界面与多泳道视图集成**：
   - `InteractiveComponents.kt` 4 组件 `sessionProvider` 升级 + Inspector `LOOP`/`TRACKS` 区块、`InteractiveModals.kt` `PaletteCategory.LOOP` + `LoopLauncherModal`、`LoopTuiController.kt`（`TrackViewBuffer`、3 轮折叠防 OOM、`0: Overview` 全局时间线、分级 `Esc`、快捷键 `Alt+0..9`/`Alt+P`、`/loop` 全套命令、零冷启复用宿主底盘）。
   - **验收**：`VirtualTerminal` 下的 `InteractiveMode` TUI 渲染与交互集成测试（Split 宽屏 / Narrow / Monolith / Regular）。
6. **Wave 6 · 全量回归与跨平台编译验收**：
   - 运行全模块 JVM 测试、Android / JS / Native 跨平台编译验证，检查 `git diff` 零回归。
