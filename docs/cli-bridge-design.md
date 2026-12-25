# KMP-Pi CLI 桥接模式架构设计

状态：设计评审中
适用版本：`kmp-pi` `0.1.0-kmp`
基线实测工具：`codex-cli 0.177.4`、`agy 1.6.4`、Claude Code CLI `stream-json` 双向协议

---

## 1. 背景、目标与已确认约束

### 1.1 问题背景

当前 `kmp-pi` 通过 `:pi-ai` 支持 API Key 与 OAuth 直连调用模型，但在实际编码场景中，对已购买平台订阅（ChatGPT Plus/Pro、Claude Pro/Max、Google AI Pro/Ultra/Workspace Team）的用户仍存在两类限制：

1. API Key 与订阅额度隔离，高频编码会话产生额外按量费用。
2. 第三方客户端直连 OAuth 私有端点面临模型白名单限制、风控限流、客户端指纹校验以及协议频繁变更问题。

各大平台官方 CLI（`codex`、`claude`、`agy`）均由厂商维护认证刷新、订阅额度路由、Prompt Caching 与工具沙箱，且均提供机器可读的常驻双向 stdio 协议。`kmp-pi` 直接驱动这些官方 CLI，可以让订阅用户在不增加额外 API 费用、不触碰 OAuth 限制的前提下，复用 `kmp-pi` 的统一 TUI 工作区、Pi v3 JSONL 会话树、多平台模型热切换、Skills/Prompt Templates、Print/JSON/RPC 模式及 Kotlin SDK。

### 1.2 已确认设计决策

1. **协议形态：直接采用常驻双向协议**
   - Codex：`codex app-server --stdio`（JSON-RPC 2.0）
   - Claude：`claude -p --input-format stream-json --output-format stream-json --verbose --include-partial-messages`（双向 NDJSON）
   - Antigravity：`agy acp --stdio`（基于开放标准 Agent Client Protocol 的 JSON-RPC 2.0，由通用 `AcpCliDriver` 实现）
2. **模块边界：独立 Gradle KMP 模块 `:pi-cli-bridge`**
   - 与 `:pi-mcp` 并列，编译目标与仓库现有 6 个模块保持一致。
3. **防误计费策略：默认屏蔽厂商 API Key 环境变量**
   - 子进程环境默认采用 `CliEnvPolicy.SUBSCRIPTION_ONLY`，自动剥离父进程中的 `OPENAI_API_KEY`、`ANTHROPIC_API_KEY`、`GEMINI_API_KEY`、`GOOGLE_API_KEY` 等按量计费凭据，防止付费订阅用户被静默切回 API 计费；同时在全局 `settings.json` 中提供显式放行配置。

### 1.3 非目标（一期明确不做）

1. 不读取、解密或拷贝 `~/.codex/`、`~/.claude/`、`~/.gemini/` 中的私有认证 token。
2. 一期不通过外部 CLI 拦截或回调 `kmp-pi` 进程内注册的 Kotlin `customTools` 与 `beforeToolCall`/`afterToolCall` 扩展钩子（架构上为二期本地环回 MCP Bridge 预留接入点）。
3. iOS 与浏览器端不支持拉起本地 CLI 子进程，在运行期通过能力探测自动隐藏 CLI Provider。

---

## 2. 总体架构与模块边界

### 2.1 CLI 模式的定位：正交的执行后端

现有 `pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/cli/CliArgs.kt` 中 `--mode` 已定义为前端交互模式（`tui | text | json | rpc`）。CLI 模式不占用 `--mode`，而是作为与前端模式正交的 **Provider / Execution Backend** 家族接入：

- Provider ID：`codex-cli`、`claude-cli`、`agy-cli`
- API ID：`cli-codex`、`cli-claude`、`cli-agy`
- CLI 快捷参数：`--cli <codex|claude|agy>`（语法糖，等价于选择对应 CLI Provider 并应用 CLI 默认参数）

这种设计带来两个直接结果：

1. 所有前端形态自动支持 CLI 后端：`pi --cli codex`（TUI）、`pi --cli agy -p "..."`（Print）、`pi --cli claude --mode json "..."`（JSON）、`pi --cli codex --mode rpc`（RPC）。
2. 同一个 Pi 会话内，用户可随时通过 `/model` 或 `Ctrl+P` 在 `codex-cli`、`claude-cli`、`agy-cli` 以及原有 API/OAuth 模型之间热切换，不丢失会话树与上下文。

### 2.2 切口选择：为何放在 `:pi-agent-core` 的 `AgentTurnRunner`

仓库核查表明，`InteractiveMode`、`PrintMode`、`RpcMode` 全部只依赖 `AgentSession` 与 `AgentSessionEvent`（封装 `AgentEvent`），没有任何前端代码直接触碰 `Agent` 内部或 HTTP 传输层。

在三个候选切口中：

| 方案 | 切口位置 | 问题与评估 |
| --- | --- | --- |
| 方案 A（排除） | `:pi-ai` 的 `ApiStreamProvider` | 官方 CLI 是自带工具循环与状态管理的 Agent Runtime，并非无状态 LLM 端点。放进 `ApiStreamProvider` 会导致工具双重执行或 TUI 工具卡片失明、每轮重放全量历史击穿 KV Cache、且把 `cwd`/子进程/权限审批污染进纯协议层 `:pi-ai`。 |
| 方案 B（排除） | 在 `AgentSession` 中替换整个 `Agent` | `CliAgentBackend` 必须重复实现 `StateFlow<AgentStateSnapshot>`、`MessageHistory`、`steering/followUp` 队列、`abort` 竞态与 `idleSignal`，还会破坏 `AgentSession.agent` 公开契约。 |
| **方案 C（采纳）** | **在 `Agent`（`:pi-agent-core`）内部抽出 `AgentTurnRunner` 接口，由 `RoutingAgentRunner` 按 `model.api` 路由** | `Agent` 继续作为 `history`、`stateFlow`、队列、`abort`、事件广播的**唯一所有者**。`CliAgentRunner` 只负责驱动子进程并产出标准 `AgentEvent` 流，现有 API/OAuth 路径零改动，跨后端 `/model` 切换无需重建 `Agent` 或断掉 `stateFlow` 订阅。 |

### 2.3 分层架构图

```mermaid
flowchart TB
    subgraph UI["前端模式与 SDK"]
        TUI["InteractiveMode (TUI)"]
        PRINT["PrintMode (TEXT / JSON)"]
        RPC["RpcMode (JSONL RPC)"]
        SDK["Kotlin SDK (createAgentSession)"]
    end

    subgraph SESSION["AgentSession (:pi-coding-agent)"]
        SM["SessionManager (Pi v3 JSONL 真源)"]
        RES["Settings / Resources / Skills / ProjectTrust"]
        UICTX["ExtensionUiContext (弹窗 / RPC 审批桥)"]
    end

    subgraph CORE["Agent (:pi-agent-core)"]
        STATE["单一状态所有者: history / stateFlow / queues / abort"]
        ROUTER["RoutingAgentRunner (按 model.api 分发)"]
    end

    subgraph LOCAL["直连引擎 (现有)"]
        LOOP["LocalLoopRunner (runAgentLoop + BuiltInTools + MCP)"]
        AI["ApiRegistry (:pi-ai HTTP / Official SDK)"]
    end

    subgraph BRIDGE["CLI 桥接引擎 (:pi-cli-bridge)"]
        RUNNER["CliAgentRunner (事件翻译 + 会话绑定校验)"]
        POOL["CliProcessPool (常驻进程复用与进程树回收)"]
        CODEX["CodexAppServerDriver (codex app-server --stdio)"]
        CLAUDE["ClaudeStreamJsonDriver (claude stream-json)"]
        AGY["AcpCliDriver (agy acp --stdio)"]
    end

    UI --> SESSION
    SESSION --> STATE
    STATE --> ROUTER
    ROUTER -->|"HTTP / SDK api"| LOOP
    LOOP --> AI
    ROUTER -->|"cli-* api"| RUNNER
    RUNNER --> POOL
    RUNNER -.->|"权限请求 / 用户输入"| UICTX
    RUNNER -.->|"读写 CliSessionBinding"| SM
    POOL --> CODEX
    POOL --> CLAUDE
    POOL --> AGY
```

### 2.4 Gradle 模块依赖与 KMP 目标平台

在 `settings.gradle.kts` 中新增 `include(":pi-cli-bridge")`，并更新根 `build.gradle.kts` 中的 `allKmpModules` 列表。模块依赖保持严格无环：

```text
:pi-schema
    ↑
:pi-ai
    ↑
:pi-agent-core
    ↑
:pi-cli-bridge  (依赖 :pi-agent-core, :pi-ai, :pi-schema; 不依赖 :pi-coding-agent, 不依赖 :pi-mcp)
    ↑
:pi-coding-agent (装配 RoutingAgentRunner, CliSessionBinding, ExtensionUiContext, McpConfig 映射)
```

`:pi-cli-bridge` 不依赖 `:pi-coding-agent`（避免循环依赖），也不强耦合 `:pi-mcp` 的 `JsonRpcMessage` 强类型约束，因为 Claude 协议为裸 NDJSON（无 `"jsonrpc": "2.0"` 字段）。`:pi-cli-bridge` 自行提供轻量的 `StdioLineProcess` 作为行级异步通道，协议解析与业务编排全部落在 `commonMain`。

| KMP Target | 子进程通道实现 | 二进制查找与能力开关 |
| --- | --- | --- |
| `jvm` | `ProcessBuilder` + UTF-8 独立读线程 + `ProcessHandle.descendants()` 进程树销毁 | 支持；Windows 复用 `PATHEXT` 路径解析 |
| `macosArm64` / `linuxX64` | POSIX `pipe` + `fork`/`execvp` + 进程组 `kill(-pgid, ...)` | 支持 |
| `mingwX64` | Win32 `CreateProcessW` + 匿名管道 + Job Object 进程树清理 | 支持 |
| `js` (Node.js) | `child_process.spawn`（`shell: false`） | Node.js 支持；Browser 返回 `isSupported = false` |
| `android` | 仅在 `androidHostTest`（JVM）支持，真机默认关闭 | `isSupported = false` |
| `iosArm64` / `iosSimulatorArm64` / `iosX64` | 沙箱禁止外部进程 | `isSupported = false` |

`:pi-cli-bridge/build.gradle.kts` 骨架与 `pi-mcp/build.gradle.kts` 保持一致（`namespace = "dev.pi.clibridge"`，统一 `compileSdk = 35`、`minSdk = 24`、`withHostTest {}`，`commonMain` 依赖 `projects.piAgentCore`、`projects.piAi`、`libs.kotlinx.coroutines.core`、`libs.kotlinx.serialization.json`）。

---

## 3. 核心契约与 Kotlin 类型设计

### 3.1 `:pi-ai` 增量变更

仅增加标识符与认证枚举，不引入任何进程或 IO 代码。

1. `pi-ai/src/commonMain/kotlin/dev/pi/ai/model/AiTypes.kt`：
   ```kotlin
   public object KnownApi {
       // ...现有常量...
       public const val CLI_CODEX: String = "cli-codex"
       public const val CLI_CLAUDE: String = "cli-claude"
       public const val CLI_AGY: String = "cli-agy"
   }

   public object KnownProvider {
       // ...现有常量...
       public const val CODEX_CLI: String = "codex-cli"
       public const val CLAUDE_CLI: String = "claude-cli"
       public const val AGY_CLI: String = "agy-cli"
   }

   public fun isCliApi(api: String): Boolean =
       api == KnownApi.CLI_CODEX || api == KnownApi.CLI_CLAUDE || api == KnownApi.CLI_AGY
   ```
2. `pi-ai/src/commonMain/kotlin/dev/pi/ai/auth/AuthTypes.kt`：
   ```kotlin
   @Serializable
   public enum class AuthType {
       @SerialName("api_key") API_KEY,
       @SerialName("oauth") OAUTH,
       @SerialName("cli_delegated") CLI_DELEGATED,
   }
   ```
3. `pi-ai/src/commonMain/kotlin/dev/pi/ai/model/ModelCatalog.kt`：
   - 新增静态兜底 CLI 模型目录（如 `codex-cli/gpt-6.2-sol`、`claude-cli/claude-opus-4-6`、`claude-cli/claude-sonnet-4-6`、`agy-cli/gemini-4-neon-high`、`agy-cli/gemini-helium-high`、`agy-cli/claude-opus-5-5-high`），确保离线和冷启动时零阻塞可用；启动后可由 `CliDriver.discoverModels()` 异步刷新注册表。
   - `ModelRegistry.hasAuthenticatedRemoteProvider()` 与 `getPreferredAvailableModel()` 保持原语义；当平台支持且 CLI 探测就绪时，CLI Provider 视为可用。

### 3.2 `:pi-agent-core` 增量变更

在 `AgentTypes.kt` 新增 `AgentTurnRunner` 契约，在 `Agent.kt` 替换硬编码的 `runAgentLoop` 调用：

```kotlin
public sealed interface AgentRunRequest {
    public val context: AgentContext
    public val config: AgentLoopConfig

    public data class Prompt(
        val prompts: List<AgentMessage>,
        override val context: AgentContext,
        override val config: AgentLoopConfig,
    ) : AgentRunRequest

    public data class Continue(
        override val context: AgentContext,
        override val config: AgentLoopConfig,
    ) : AgentRunRequest
}

public interface AgentTurnRunner {
    public suspend fun run(
        request: AgentRunRequest,
        emit: AgentEventSink,
    ): List<AgentMessage>
}

public class LocalLoopRunner(
    private val streamFnProvider: () -> StreamFn,
) : AgentTurnRunner {
    override suspend fun run(
        request: AgentRunRequest,
        emit: AgentEventSink,
    ): List<AgentMessage> = when (request) {
        is AgentRunRequest.Prompt -> runAgentLoop(
            prompts = request.prompts,
            context = request.context,
            config = request.config,
            emit = emit,
            streamFn = streamFnProvider(),
        )
        is AgentRunRequest.Continue -> runAgentLoopContinue(
            context = request.context,
            config = request.config,
            emit = emit,
            streamFn = streamFnProvider(),
        )
    }
}
```

`AgentOptions` 新增 `val turnRunner: AgentTurnRunner? = null`，`Agent` 内部在 `prompt()` 和 `continueRun()` 中统一调用 `effectiveRunner.run(request, ::processEvent)`。所有既有调用方无需改动。

### 3.3 `:pi-cli-bridge` 包结构与核心接口

```text
pi-cli-bridge/
├── build.gradle.kts
└── src/
    ├── commonMain/kotlin/dev/pi/clibridge/
    │   ├── config/
    │   │   ├── CliBridgeConfig.kt       # CliEnvPolicy, CliApprovalMode, CliSandboxMode, CliBackendConfig
    │   │   └── CliEnvSanitizer.kt       # 默认屏蔽 API Key 与嵌套变量逻辑
    │   ├── process/
    │   │   ├── StdioLineProcess.kt      # expect/actual 行级异步子进程与二进制探测
    │   │   ├── JsonRpcStdioClient.kt    # 通用双向 JSON-RPC 2.0 客户端（支持 Server->Client 请求）
    │   │   └── CliProcessPool.kt        # 常驻进程池、健康检查、空闲回收、进程树销毁
    │   ├── driver/
    │   │   ├── CliDriver.kt             # 统一驱动契约与 Probe/Turn/Outcome 模型
    │   │   ├── CodexAppServerDriver.kt  # codex app-server --stdio 驱动
    │   │   ├── ClaudeStreamJsonDriver.kt# claude stream-json 双向驱动
    │   │   └── AcpCliDriver.kt          # 通用 ACP 驱动（默认供 agy acp --stdio 使用）
    │   ├── session/
    │   │   ├── CliSessionBinding.kt     # 持久化在 Pi CustomEntry 中的绑定结构
    │   │   ├── CliHandoffBuilder.kt     # 跨模型/分支漂移上下文接力构造器
    │   │   └── CliAgentRunner.kt        # AgentTurnRunner 实现与 RoutingAgentRunner
    │   ├── normalize/
    │   │   ├── CliToolNormalizer.kt     # 工具名/参数/Diff 归一化到 Pi ToolRenderers 格式
    │   │   └── CliEventAccumulator.kt   # 将离散增量事件组装为合法 AgentEvent 与 Message 序列
    │   └── approval/
    │       └── CliApprovalHandler.kt    # 统一审批与用户输入回调契约
    ├── jvmMain/kotlin/dev/pi/clibridge/process/StdioLineProcess.jvm.kt
    ├── posixMain/... / mingwMain/... / jsMain/... / androidMain/... / iosMain/...
    └── commonTest/kotlin/dev/pi/clibridge/
        ├── FakeStdioLineProcess.kt      # 内存双向假进程，支持录制/回放真实 CLI 协议帧
        ├── CodexAppServerDriverTest.kt
        ├── ClaudeStreamJsonDriverTest.kt
        ├── AcpCliDriverTest.kt
        ├── CliSessionSyncTest.kt
        ├── CliEnvSanitizerTest.kt
        └── CliToolNormalizerTest.kt
```

#### 核心接口签名

```kotlin
public enum class CliEnvPolicy {
    /** 默认：启动子进程前屏蔽对应厂商 API Key，强制走订阅额度 */
    SUBSCRIPTION_ONLY,
    /** 透传当前进程全部环境变量（允许 CLI 使用 API Key） */
    INHERIT,
}

public enum class CliApprovalMode {
    PROMPT,        // 通过 CliApprovalHandler 弹窗或 RPC 询问用户
    PLAN,          // 只读探索模式
    ACCEPT_EDITS,  // 自动允许工作区编辑，危险命令仍询问或受沙箱约束
    AUTO_ALLOW,    // 全自动（仅限显式命令行或全局配置开启）
}

public enum class CliSandboxMode {
    READ_ONLY,
    WORKSPACE_WRITE,
    DANGER_FULL_ACCESS,
}

public data class CliMcpServerSpec(
    val name: String,
    val transport: String, // "stdio" | "http"
    val command: String? = null,
    val args: List<String> = emptyList(),
    val url: String? = null,
    val env: Map<String, String> = emptyMap(),
    val headers: Map<String, String> = emptyMap(),
)

public data class CliApprovalRequest(
    val requestId: String,
    val providerId: String,
    val kind: Kind,
    val title: String,
    val detail: String,
    val command: String? = null,
    val filePath: String? = null,
    val options: List<Option>,
) {
    public enum class Kind { COMMAND, FILE_CHANGE, PERMISSION, USER_INPUT }
    public data class Option(
        val id: String,
        val label: String,
        val effect: Effect,
    )
    public enum class Effect { ALLOW_ONCE, ALLOW_SESSION, DENY_CONTINUE, DENY_ABORT }
}

public sealed interface CliApprovalDecision {
    public data class Selected(val optionId: String, val effect: CliApprovalRequest.Effect) : CliApprovalDecision
    public data class TextAnswer(val answers: Map<String, String>) : CliApprovalDecision
    public data object Cancelled : CliApprovalDecision
}

public fun interface CliApprovalHandler {
    public suspend fun requestApproval(request: CliApprovalRequest): CliApprovalDecision
}

public interface CliSessionBindingStore {
    public fun currentLeafId(): String?
    public fun findLatestBindingOnBranch(providerId: String): Pair<String, CliSessionBinding>? // (entryId, binding)
    public fun isAncestorOrEqual(ancestorEntryId: String, descendantEntryId: String): Boolean
    public fun appendBinding(binding: CliSessionBinding)
    public fun buildHandoffMessages(): List<AgentMessage>
}
```

#### `JsonRpcStdioClient`（同时服务 Codex App Server 与 AGY ACP）

不同于 `:pi-mcp` 中偏向客户端发起请求的单向模型，Codex App Server 与 AGY ACP 都是**全双工 JSON-RPC 2.0**：服务端会在 `turn/start` 或 `session/prompt` 正在进行期间，反向发送带 `id` 的 JSON-RPC Request（审批请求、用户输入请求）。

`JsonRpcStdioClient` 的核心职责：
1. 维护单写协程互斥锁（`writeMutex`）串行化所有发往 `stdin` 的请求、响应与通知。
2. 独立读循环按行分发三类消息：
   - 带 `id` 且无 `method` → 唤醒 `pendingRequests[id]`（`CompletableDeferred<JsonRpcResponse>`）。
   - 无 `id` 且有 `method` → 投递给 `onNotification(method, params)`。
   - 带 `id` 且有 `method` → 在独立子协程调用 `onServerRequest(id, method, params)` 并回写 `{"jsonrpc":"2.0","id":...,"result":...}`，**绝不阻塞读循环**（否则在等待用户点击审批弹窗期间会卡死心跳、流式取消或其他并发通知）。
3. 进程异常退出时立即以 `CliProcessExitedException(exitCode, stderrTail)` 结束全部未决请求。

---

## 4. 三大平台常驻双向协议详细设计

### 4.1 Codex CLI：`CodexAppServerDriver`（基于 `codex-cli 0.177.4` 实测 Schema）

#### 启动命令与握手
- 命令：`codex app-server --stdio`（工作目录 `cwd`，经 `CliEnvSanitizer` 清洗环境）
- 握手序列（严格遵循 `v1/InitializeParams.json` 与 `ClientNotification.json`）：
  1. Client → Server（Request）：
     ```json
     {
       "jsonrpc": "2.0",
       "id": 1,
       "method": "initialize",
       "params": {
         "clientInfo": { "name": "kmp-pi", "title": "KMP Pi", "version": "0.1.0-kmp" },
         "capabilities": { "experimentalApi": false }
       }
     }
     ```
  2. Server → Client（Response）：校验握手成功。
  3. Client → Server（Notification，必须发送）：
     ```json
     { "jsonrpc": "2.0", "method": "initialized" }
     ```

#### 模型发现、认证检查与会话控制
- 认证探测：执行短超时 `codex login status`（或握手后调用 `account/read`）；登录委派执行 `codex login`。
- 模型列表：调用 `model/list`（支持 `nextCursor` 分页），映射 `ModelListResponse.data` 中的 `id`、`displayName`、`inputModalities`、`defaultReasoningEffort`、`supportedReasoningEfforts` 到 `dev.pi.ai.model.Model`。
- 线程生命周期：
  - 新建：`thread/start`（参数：`cwd`、`model`、`sandbox`（`read-only | workspace-write | danger-full-access`）、`approvalPolicy`（`untrusted | on-request | never`）、`approvalsReviewer: "user"`、`developerInstructions`、`config`（注入 MCP 配置覆盖））。
  - 恢复：`thread/resume`（参数：`threadId`、`cwd`、`model`、`sandbox`、`approvalPolicy`）。
  - 原生分叉：`thread/fork`（用于 `/tree` 回溯到祖先节点时零损分叉）。
  - 原生压缩：`thread/compact/start`，等待 `thread/compacted` 通知。
- 回合执行：
  - 启动：`turn/start`（参数：`threadId`、`model`、`effort`、`sandboxPolicy`、`approvalPolicy`、`input: UserInput[]`）。
  - `UserInput` 映射：文本用 `{"type":"text","text":"..."}`，图片优先写入临时文件传 `{"type":"localImage","path":"..."}`（或 data URL `{"type":"image","url":"data:<mime>;base64,..."}`），回合结束 `finally` 删除临时文件。
  - **实时 Steering（原生支持）**：当 `Agent` 收到 `steer()` 且当前有活跃 `turnId` 时，直接调用 `turn/steer`（参数：`threadId`、`expectedTurnId`、`input`）；若服务端返回 `activeTurnNotSteerable`，退化为下轮 `turn/start`。
  - **中断**：`Agent.abort()` 触发时发送 `turn/interrupt`（参数：`threadId`、`turnId`），等待 `turn/completed(status="interrupted")`，超时（如 3 秒）再杀进程重建。

#### 服务端通知 → Pi `AgentEvent` 映射

| Codex `ServerNotification` | 关键字段 | 映射为 Pi `AgentEvent` |
| --- | --- | --- |
| `turn/started` | `threadId`, `turn.id` | 记录 `activeTurnId`，开启 `TurnStart` |
| `item/started` (`item.type == "reasoning"`) | `item.id` | 若未开助手消息则发 `MessageStart(AssistantMessage)`，发 `ThinkingStart` |
| `item/reasoning/textDelta` / `item/reasoning/summaryTextDelta` | `itemId`, `delta` | `MessageUpdate(..., ThinkingDelta)` |
| `item/started` (`item.type == "agentMessage"`) | `item.id` | `TextStart` |
| `item/agentMessage/delta` | `itemId`, `delta` | `MessageUpdate(..., TextDelta)` |
| `item/started` (`item.type == "commandExecution"`) | `item.id`, `command`, `cwd` | 在当前助手消息追加 `ToolCall(name="bash")`，发 `ToolCallStart/End` + `ToolExecutionStart` |
| `item/commandExecution/outputDelta` | `itemId`, `delta` | 累积输出并发 `ToolExecutionUpdate`（实时刷新 TUI 终端卡片） |
| `item/started` (`item.type == "fileChange"`) | `item.id`, `changes[]` | 归一化为 `ToolCall(name="edit")` + `ToolExecutionStart` |
| `item/fileChange/patchUpdated` / `outputDelta` | `itemId`, diff | `ToolExecutionUpdate`（携带 `details.diff`） |
| `item/started` (`item.type == "mcpToolCall" \| "webSearch" \| "imageView"`) | `item.id`, 工具信息 | 经 `CliToolNormalizer` 映射并触发 `ToolExecutionStart` |
| `item/completed` | `item`（含最终状态与输出） | 对工具类 item 发出 `ToolExecutionEnd` + `MessageStart/End(ToolResultMessage)`；对文本/思考发出 `TextEnd`/`ThinkingEnd` |
| `thread/tokenUsage/updated` | `tokenUsage.last` (`inputTokens`, `cachedInputTokens`, `cacheWriteInputTokens`, `outputTokens`, `reasoningOutputTokens`, `totalTokens`) | 更新当前 `AssistantMessage.usage` |
| `turn/completed` | `turn.status` (`completed \| interrupted \| failed`) | 封口 `AssistantMessage`（`StopReason.STOP / ABORTED / ERROR`），发出 `MessageEnd`、`TurnEnd`、`AgentEnd` |
| `error` | `message`, `codexErrorInfo` | 记录错误并在终态回报 `AssistantMessage(stopReason = ERROR)` |

#### 服务端反向审批请求处理

| Codex `ServerRequest` | 映射到 `CliApprovalHandler` | 回写 JSON-RPC Response |
| --- | --- | --- |
| `item/commandExecution/requestApproval` | `Kind.COMMAND`（展示 `command`、`cwd`、`reason`、`kind`） | `{"decision": "accept" \| "acceptForSession" \| "decline" \| "cancel"}` |
| `item/fileChange/requestApproval` | `Kind.FILE_CHANGE`（展示变更路径与 `reason`） | `{"decision": "accept" \| "acceptForSession" \| "decline" \| "cancel"}` |
| `item/tool/requestUserInput` | `Kind.USER_INPUT`（调用 `uiContext.input` / `select`） | 返回 `ToolRequestUserInputResponse` |

---

### 4.2 Claude CLI：`ClaudeStreamJsonDriver`

#### 启动命令（常驻双向 NDJSON）
```text
claude -p \
  --input-format stream-json \
  --output-format stream-json \
  --verbose \
  --include-partial-messages \
  --model <modelId> \
  --permission-mode <default|plan|acceptEdits|bypassPermissions> \
  [--resume <session_id>] \
  [--fork-session] \
  [--append-system-prompt <extraPrompt>] \
  [--mcp-config <tempMcpJsonPath>]
```

关键说明：
- `--verbose` 与 `--include-partial-messages` 配合，Claude CLI 才会逐 token 吐出底层 Anthropic `stream_event`（含 `thinking_delta` 和 `text_delta`）。
- 切换 `--model`、`--resume`、`--fork-session` 或 `permission-mode` 变化时，如常驻进程不支持在线切换，由 `CliProcessPool` 优雅关闭旧进程并按新参数拉起新常驻进程（延续同一 `session_id`）。
- 认证探测：`claude auth status`（若版本不支持则退化为检查二进制版本与快速只读探测）；登录委派执行 `claude login`。

#### 双向 NDJSON 协议

1. **Client → CLI（`stdin`，每行一个 JSON）**：
   - 发送用户消息（支持文本与 base64 图片原生内联，无需落盘临时文件）：
     ```json
     {
       "type": "user",
       "message": {
         "role": "user",
         "content": [
           { "type": "text", "text": "..." },
           { "type": "image", "source": { "type": "base64", "media_type": "image/png", "data": "..." } }
         ]
       }
     }
     ```
   - 审批响应（回复 `can_use_tool`）：
     ```json
     {
       "type": "control_response",
       "request_id": "<request_id>",
       "response": {
         "subtype": "success",
         "behavior": "allow"
       }
     }
     ```
     拒绝时设 `"behavior": "deny"` 并附 `"message": "..."`。
   - 中断当前回合（`Agent.abort()`）：
     ```json
     {
       "type": "control_request",
       "request_id": "<generated_uuid>",
       "request": { "subtype": "interrupt" }
     }
     ```

2. **CLI → Client（`stdout`，NDJSON 映射到 Pi `AgentEvent`）**：

| Claude NDJSON `type` | 关键子字段 | 映射行为 |
| --- | --- | --- |
| `system` (`subtype == "init"`) | `session_id`, `model`, `tools`, `mcp_servers` | 捕获权威 `session_id` 用于 `CliSessionBinding` |
| `stream_event` (`content_block_start`) | `index`, `content_block.type` (`thinking \| text \| tool_use`) | 发出 `ThinkingStart` / `TextStart` / `ToolCallStart` |
| `stream_event` (`content_block_delta`) | `delta.type` (`thinking_delta \| text_delta \| input_json_delta`) | 发出 `ThinkingDelta` / `TextDelta` / `ToolCallDelta` |
| `stream_event` (`content_block_stop`) | `index` | 发出 `ThinkingEnd` / `TextEnd` / `ToolCallEnd` |
| `assistant` | `message.content[]`, `parent_tool_use_id` | 对含 `tool_use` 块发出 `ToolExecutionStart`（带归一化工具名与参数）；若 `parent_tool_use_id != null`，标记为子代理嵌套调用 |
| `user`（工具结果回传消息） | `message.content[]` 中的 `tool_result` 块 | 发出 `ToolExecutionEnd` + `MessageStart/End(ToolResultMessage)` |
| `control_request` (`request.subtype == "can_use_tool"`) | `request_id`, `request.tool_name`, `request.input` | 转发给 `CliApprovalHandler`，回写 `control_response` |
| `result` | `subtype` (`success \| error_*`), `session_id`, `is_error`, `usage`, `total_cost_usd` | 写入真实 `Usage` 与 `UsageCost(totalFromProvider = true)`，封口 `AssistantMessage`、`TurnEnd`、`AgentEnd` |

---

### 4.3 Antigravity CLI：`AcpCliDriver`（驱动 `agy acp --stdio`）

#### 启动命令与通用性
- 默认命令：`agy acp --stdio`（可通过 `settings.json` 的 `extraArgs` 透传 `--sandbox`、`--add-dir` 等参数；当用户显式选择 `CliApprovalMode.AUTO_ALLOW` 时附加 `--dangerously-skip-permissions`）。
- 因为 ACP 是开放标准，`AcpCliDriver` 面向标准 ACP JSON-RPC 2.0 编写，仅将「认证探测命令 (`agy login --status`)」与「动态模型发现命令 (`agy models`)」作为可配置策略注入。未来接入任何其他 ACP Agent 只需增加一个配置预设。

#### 模型发现与思考等级映射（基于本机 `agy 1.6.4` 实测）
实测 `agy models` 返回制表符分隔列表（`<model_id>\t<display_name>`），例如：
- `gemini-4-neon-high` / `gemini-4-neon-xhigh` / `gemini-4-neon-medium` / `gemini-4-neon-low`
- `gemini-4-carbon-high` / `gemini-helium-high` / `gemini-4-hydrogen-high`
- `gemini-pro-orchestrator-neon` / `gemini-pro-orchestrator`
- `claude-opus-5-5-high` / `claude-sonnet-5-5-high`

模型映射策略：
1. 将带思考后缀的模型 ID（如 `gemini-4-neon-{low,medium,high,xhigh}`）在 `ModelRegistry` 中聚合或保留精确模型 ID，并构造 `Model.thinkingLevelMap`，使 Pi 的 `Shift+Tab` / `--thinking` 可以精确切换到对应变体 ID 或 ACP `session/set_config_option`。
2. `discoverModels()` 结果做内存缓存（默认 5 分钟 TTL，可由 `/reload` 手动刷新），永不阻塞 TUI 首帧渲染。

#### ACP 双向 JSON-RPC 2.0 生命周期

1. **握手**：Client → Agent 发送 `initialize`（声明 `protocolVersion`、`clientInfo: { name: "kmp-pi", version: "0.1.0-kmp" }`、`clientCapabilities`）。
2. **创建 / 恢复会话**：
   - 新会话：`session/new`（参数：`cwd`、`mcpServers`（直接从 Pi 的 `McpConfigLoader` 转换传入！）、模型/模式选项）。响应返回 `sessionId` 与可用 modes/configOptions。
   - 恢复已有会话：若 Agent 在 `initialize` 能力中声明支持 `loadSession`，调用 `session/load`（参数：`sessionId`、`cwd`、`mcpServers`）；否则走第 5 节的 `<pi_session_handoff>` 冷启接力。
3. **发送回合**：Client → Agent 发送 `session/prompt`（参数：`sessionId`、`prompt: ContentBlock[]`，支持 `text` 与 base64 `image`）。该 RPC 请求在整轮完成时返回 `{ stopReason: "end_turn" | "max_tokens" | "cancelled" | ... }`。
4. **取消回合**：`Agent.abort()` 时 Client → Agent 发送 JSON-RPC Notification `session/cancel`（参数：`sessionId`），等待 `session/prompt` 返回 `stopReason = "cancelled"`。
5. **流式事件 `session/update`（Agent → Client Notification）映射**：

| ACP `params.update.sessionUpdate` | 关键字段 | 映射为 Pi `AgentEvent` |
| --- | --- | --- |
| `agent_thought_chunk` | `content.text` | `ThinkingStart` / `ThinkingDelta` |
| `agent_message_chunk` | `content.text` | `TextStart` / `TextDelta` |
| `tool_call` | `toolCallId`, `title`, `kind` (`read\|edit\|delete\|move\|search\|execute\|other`), `rawInput` | 按 `kind` + `title` 经 `CliToolNormalizer` 归一化，发出 `ToolCallStart/End` + `ToolExecutionStart` |
| `tool_call_update` | `toolCallId`, `status` (`in_progress\|completed\|failed`), `content` / `output` / `diff` | `in_progress` → `ToolExecutionUpdate`；`completed`/`failed` → `ToolExecutionEnd` + `MessageStart/End(ToolResultMessage)` |
| `plan` / `current_mode_update` | 计划或模式变更 | 记录到可选状态通知或自定义事件，不污染对话正文 |

6. **权限审批 `session/request_permission`（Agent → Client Request）**：
   - 将 ACP `options[]`（`allow_once` / `allow_always` / `reject_once` / `reject_always`）映射为 `CliApprovalRequest.Option`，交给 `CliApprovalHandler`（即 TUI 选择弹窗或 RPC `extension_ui_request`）。
   - 回写 `{"outcome": {"outcome": "selected", "optionId": "..."}}`（或按实际协商 ACP 版本回写 `{"outcome": {"kind": "allow_once" | "cancelled"}}`，由 `AcpCliDriver` 根据 `initialize` 协商的版本号与请求 `options` 结构做双版本兼容解析）。

---

## 5. 会话树同步与状态机设计（Pi SSOT ↔ CLI 副本）

### 5.1 核心不变量

1. **Pi `SessionManager`（v3 JSONL）是唯一真源**。所有跨后端消息、思考块、工具调用与结果、分支、标签、压缩摘要均由 `Agent.processEvent` → `AgentSession.bindAgentPersistence()` 正常写入 Pi JSONL。
2. **外部 CLI 的 `remoteSessionId` 仅作为 KV-Cache 加速副本**，其有效性严格由 `syncedLeafEntryId` 校验。

### 5.2 绑定数据结构

使用现有 `CustomEntry(customType = "cli_session_binding", data = ...)` 持久化，无需修改 v3 JSONL schema 版本号：

```kotlin
public const val CLI_SESSION_BINDING_CUSTOM_TYPE: String = "cli_session_binding"

@Serializable
public data class CliSessionBinding(
    val providerId: String,        // "codex-cli" | "claude-cli" | "agy-cli"
    val protocol: String,          // "codex-app-server" | "claude-stream-json" | "agy-acp"
    val remoteSessionId: String,   // Codex threadId / Claude session_id / ACP sessionId
    val syncedLeafEntryId: String, // 远端会话已包含的最后一个 Pi SessionEntry.id
    val cwd: String,
    val modelId: String,
)
```

### 5.3 回合前 4 路径同步决策状态机

```mermaid
flowchart TD
    START["开始 CLI 回合: 读取当前 leafId 与目标 providerId"] --> FIND["沿当前分支查找最新同 provider 的 CliSessionBinding"]
    FIND -->|"未找到"| COLD["路径 C: 新建远端会话 + 注入 handoff 上下文"]
    FIND -->|"找到 binding"| CHECK_CWD{"binding.cwd == 当前 cwd?"}
    CHECK_CWD -->|"否"| COLD
    CHECK_CWD -->|"是"| CHECK_EXACT{"binding.syncedLeafEntryId == currentLeafId?"}
    CHECK_EXACT -->|"是"| FAST["路径 A: 精确命中, 复用 remoteSessionId, 仅发本轮新消息"]
    CHECK_EXACT -->|"否"| CHECK_FORK{"该 binding 位于当前分支祖先且驱动支持原生 Fork?"}
    CHECK_FORK -->|"是且无跨模型新消息"| NATIVE_FORK["路径 B: 原生 Fork (Codex thread/fork / Claude --fork-session)"]
    CHECK_FORK -->|"否 (已切过其他模型 / 已压缩 / 不可 fork)"| COLD
    FAST --> RUN["执行常驻双向协议 Turn"]
    NATIVE_FORK --> RUN
    COLD --> RUN
    RUN -->|"远端返回 session/thread 不存在"| RETRY_COLD["路径 D: 自动降级为路径 C 重试一次"]
    RETRY_COLD --> RECORD
    RUN -->|"成功"| RECORD["在 Pi Session 追加新 CliSessionBinding (syncedLeafEntryId = 新 leafId)"]
```

### 5.4 `<pi_session_handoff>` 上下文接力规则

仅在路径 C（首次切入某个 CLI、跨平台切换模型、分支回溯无法原生 fork、远端会话过期）时触发：

1. 直接调用 `sessionManager.buildSessionContext()` 获取当前活跃分支的有效消息（自动尊重已有 `CompactionEntry` 与 `BranchSummaryEntry`）。
2. 将历史消息渲染为紧凑的结构化 `<pi_session_handoff>` 文本块：
   - 保留最近 `N` 轮完整用户与助手文本；
   - 工具调用结果仅保留摘要（工具名、目标路径/命令、成功/失败状态、前 20 行关键输出），避免把几十 KB 旧日志塞爆上下文；
   - 默认字符预算上限 `32_000` chars（约 8K tokens，可在设置中调整），超出时从最早消息截断并注明已省略轮次。
3. 仅在冷启首轮注入，本轮结束写入新的 `CliSessionBinding` 后，下一轮立刻回到路径 A 的零冗余增量快路径。

### 5.5 `AgentSession` 运行期交互细则

| `AgentSession` 操作 | 走 API/OAuth 模型时 | 走 CLI 模型时 |
| --- | --- | --- |
| `prompt()` | 现有 `LocalLoopRunner` | 走 `CliAgentRunner`；前置 `InputHook`、`/skill:`、`/mcp:`、Prompt Templates 100% 保持原逻辑 |
| `steer()` | 排入 `steeringQueue`，工具间隙注入 | Codex `app-server` 实时走 `turn/steer`；Claude / ACP 排入队列在当前回合收尾后立即续跑（若 Claude 支持回合中 stdin 注入可后续打开） |
| `followUp()` | 排入 `followUpQueue` | `CliAgentRunner` 回合结束后按现有语义排空 `followUpQueue` |
| `abort()` | 取消协程中断 HTTP SSE / 工具 | 取消协程 → 在 `NonCancellable` 中发送协议取消（`turn/interrupt` / `control_request: interrupt` / `session/cancel`），超时 3 秒则强杀子进程并重建 |
| `handlePostRunRecovery()` | 溢出自动压缩 + 瞬时错误指数退避重试 | 跳过 Pi 侧溢出压缩与网络重试（由官方 CLI 内部托管），仅当**子进程意外崩溃且本轮未产生部分副作用**时允许报错提示或重启进程池条目 |
| `compact()` | `compactBranch(..., streamFn)` | 优先调用 CLI 原生压缩（如 Codex `thread/compact/start`）或发一次只读无工具摘要请求生成 Pi `CompactionEntry`；写入新 `CompactionEntry` 后自动令旧绑定失效 |
| `navigateTree(summarize)` | `generateBranchSummary(..., streamFn)` | 同上，若开启 `summarize=true` 则走只读摘要调用，随后分支指针变更自动通过 `syncedLeafEntryId` 触发重建或原生 fork |
| `getSessionStats()` | 统计所有消息 `Usage` 与 `cost` | 完全复用；若某 CLI 未返回 token 明细，记录 `0` 并在 UI 显示 `[CLI 订阅]` 避免误报费用 |

---

## 6. 常驻进程池、并发与生命周期管理

### 6.1 `CliProcessPool` 设计

每个 `AgentSession` 拥有一个 `CliProcessPool` 实例（在 `AgentSession.close()` 与 JVM ShutdownHook 中统一释放）：

- **复用键**：`ProcessKey(providerId, normalizedCwd, configFingerprint)`。
  - `configFingerprint` 包含 `command`、`extraArgs`、`envPolicy`、以及必须在启动参数中固定的项（如 Claude 的 `permissionMode`、`mcpConfigHash`、`appendSystemPromptHash`）。
  - 模型切换（同 provider 下换模型）在 Codex `turn/start(model=...)` 与 ACP 配置项中可免重启复用进程；若某驱动需要重启才能变更参数，新 key 自动拉起新进程并关闭旧 key。
- **并发互斥**：每个 `ManagedCliProcess` 内置 `Mutex`，严格保证同一进程同一时刻只有一个活跃 turn（与 `Agent` 的单活跃 run 不变量一致），同时允许 `abort()` 绕过 turn 锁直接写入取消帧。
- **空闲回收**：默认 10 分钟无活动自动关闭后台常驻进程（`idleTimeoutMs = 600_000L`），释放内存与文件句柄；下轮请求到达时自动透明冷启并按 `CliSessionBinding` 恢复 `remoteSessionId`。
- **异常自愈**：
  - 读循环捕获 EOF 或非零退出码后，立即将该进程标记为 `DEAD` 并从池中摘除，保留最后 16 KiB `stderr` 作为诊断上下文。
  - 若崩溃发生在**请求发出前（闲置断连）**，透明重连一次再执行；若崩溃发生在**工具已开始执行之后**，不自动重放（防止重复执行写文件或 shell 命令），直接返回带 `stderr` 摘要的 `StopReason.ERROR`。
- **优雅关闭与进程树强杀**：
  1. 关闭 `stdin` 等待子进程自然退出（500ms 宽限）。
  2. 超时后递归销毁整个子进程树（JVM：`proc.toHandle().descendants().forEach { destroy() }` → 1000ms → `destroyForcibly()`；POSIX：进程组 `SIGTERM` → `SIGKILL`；Windows Native：Job Object `JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE`）。

---

## 7. 配置、CLI 参数、认证与 UI 集成

### 7.1 CLI 命令行参数扩展（`CliArgs.kt`）

保持所有既有参数 100% 兼容，新增 3 个可选参数：

| 参数 | 取值 | 作用 |
| --- | --- | --- |
| `--cli <name>` | `codex \| claude \| agy` | 快捷选择对应 CLI 后端（自动映射为 `--provider <name>-cli`） |
| `--cli-approval <mode>` | `prompt \| plan \| accept-edits \| auto` | 覆盖本次运行的审批策略（非交互 `TEXT`/`JSON` 模式默认不卡死等待输入，未显式指定时回落到安全模式或拒绝危险操作） |
| `--cli-sandbox <mode>` | `read-only \| workspace-write \| danger-full-access` | 覆盖本次运行的沙箱级别 |

### 7.2 全局设置扩展（`~/.pi/agent/settings.json`）

在 `PiSettings` 中新增向后兼容的可选字段 `cliBackends`：

```json
{
  "cliBackends": {
    "idleTimeoutMs": 600000,
    "handoffMaxChars": 32000,
    "codex": {
      "enabled": true,
      "command": "codex",
      "envPolicy": "subscription-only",
      "approvalMode": "prompt",
      "sandboxMode": "workspace-write",
      "extraArgs": []
    },
    "claude": {
      "enabled": true,
      "command": "claude",
      "envPolicy": "subscription-only",
      "approvalMode": "prompt",
      "extraArgs": []
    },
    "agy": {
      "enabled": true,
      "command": "agy",
      "envPolicy": "subscription-only",
      "approvalMode": "prompt",
      "sandboxMode": "workspace-write",
      "extraArgs": []
    }
  }
}
```

### 7.3 认证与模型发现集成

1. `pi auth status` / `pi auth check`：
   - 对 `codex-cli`、`claude-cli`、`agy-cli` 显示 `READY [cli_delegated]`（含检测到的二进制路径与版本号）或 `NOT_READY`（提示未安装或未登录，给出对应登录命令）。
2. `pi auth login codex-cli | claude-cli | agy-cli`：
   - 直接以继承 TTY 方式执行官方登录命令（`codex login` / `claude login` / `agy login`），登录态完全保存在官方 CLI 自身目录。
3. `--list-models` 与 TUI `/model` 选择器：
   - CLI 模型与 API/OAuth 模型统一展示，标注 `[cli]` 徽章，支持模糊搜索与一键切换。

### 7.4 TUI 与 RPC 交互集成

1. **状态标识**：
   - `InteractiveMode` 底部状态栏与右侧 Inspector 面板在当前为 CLI 模型时清晰展示 `CLI: codex` / `CLI: claude` / `CLI: agy`、当前 `approvalMode` 与缩短后的 `remoteSessionId`。
2. **交互审批桥接（复用现有 `ExtensionUiContext`）**：
   - `PiSdk.kt` 将 `CliApprovalHandler` 绑定到 `session.uiContext`：
     - **TUI 模式**：弹出 `uiContext.select(title, optionLabels)` 模态框，用户按方向键或回车选择允许一次 / 本会话允许 / 拒绝 / 中止。
     - **RPC 模式**：自动复走 `RpcExtensionUiContext`，向下游客户端发送标准 `extension_ui_request(method="select")` 并等待 `extension_ui_response`。
     - **Print/JSON 非交互模式（`uiContext.hasUi == false`）**：当 `approvalMode == PROMPT` 且收到审批请求时，**安全失败（Fail-Closed）**拒绝该操作并返回明确提示（告知用户使用 `--cli-approval accept-edits` 或 `plan`），绝不无限挂起。
3. **工具渲染归一化（`CliToolNormalizer`）**：

| Pi 规范工具名 | Codex `app-server` | Claude `stream-json` | AGY `acp` |
| --- | --- | --- | --- |
| `read` | `commandExecution`（只读 `read` action） / `imageView` | `Read` | `kind == "read"` |
| `edit` | `fileChange`（提取 `diff` 到 `details.diff`） | `Edit`, `MultiEdit` | `kind == "edit"` |
| `write` | `fileChange`（新增文件） | `Write` | `kind == "edit"`（新建） |
| `bash` | `commandExecution` | `Bash` | `kind == "execute"` |
| `grep` | `commandExecution`（`search` action） | `Grep` | `kind == "search"` |
| `find` | `commandExecution`（`listFiles` action） | `Glob` | `kind == "search"`（文件） |
| `ls` | `commandExecution`（`listFiles` action） | `LS` | `kind == "read"`（目录） |
| `cli:<vendor>:<name>` | `webSearch`, `mcpToolCall`, `collabAgentToolCall` | `WebSearch`, `WebFetch`, `Agent` 等 | `kind == "other"` 等 |

---

## 8. 安全边界与防误计费规范

### 8.1 默认环境变量屏蔽清单（`CliEnvSanitizer`）

当 `envPolicy == CliEnvPolicy.SUBSCRIPTION_ONLY`（默认值）时，启动子进程前构造干净的环境副本：

| 目标 CLI | 默认剔除的环境变量 | 剔除原因 |
| --- | --- | --- |
| `codex` | `OPENAI_API_KEY`, `OPENAI_BASE_URL`, `OPENAI_ORG_ID`, `OPENAI_PROJECT`, `CODEX_API_KEY` | 防止 Codex CLI 绕过 ChatGPT 订阅改走 OpenAI API Key 扣费 |
| `claude` | `ANTHROPIC_API_KEY`, `ANTHROPIC_AUTH_TOKEN`, `ANTHROPIC_BASE_URL`, `CLAUDE_API_KEY`, `CLAUDECODE`, `CLAUDE_CODE_ENTRYPOINT` | 防止 Claude Code 绕过 Pro/Max 订阅扣费，并避免触发嵌套会话拦截 |
| `agy` | `GEMINI_API_KEY`, `GOOGLE_API_KEY`, `GOOGLE_GENAI_USE_VERTEXAI`, `GOOGLE_CLOUD_API_KEY` | 防止走错计费路径或 Vertex 环境变量干扰个人/Team 订阅账号 |

当用户显式设置 `envPolicy = "inherit"` 时跳过剔除；`extraEnv` 允许额外注入非敏感配置。日志与错误输出严禁打印任何环境变量值。

### 8.2 项目配置信任红线

沿用 `ProjectTrustStore` 与 `ModelsConfigLoader` 的安全边界：

1. `<cwd>/.pi/settings.json` 中的 `cliBackends` 字段默认被忽略，即便项目已标记 trusted，也**严禁**项目级配置覆写：
   - `command`（二进制可执行文件路径）
   - `extraArgs`（任意命令行参数）
   - `approvalMode = "auto"` 或 `sandboxMode = "danger-full-access"`
   - `envPolicy`
2. 上述高危字段只允许来自全局 `~/.pi/agent/settings.json` 或用户当次显式传入的命令行参数。
3. 进程启动全部使用参数数组（`ProcessBuilder(list)` / `spawn(cmd, args, { shell: false })`），禁止拼接 shell 字符串，避免命令注入。
4. 临时文件（如传递给 Codex 的本地图片、传递给 Claude 的临时 `mcp-config.json`）使用受限权限创建，并在回合结束或进程关闭时立即删除。

### 8.3 能力边界与二期演进预留

1. **工具与扩展钩子边界**：一期中，`InputHook`、`/skill:`、`AGENTS.md`、Prompt Templates 与 MCP 服务器配置均生效；但外部 CLI 内部执行的工具不会回调 Pi 进程内的 `beforeToolCall`/`afterToolCall` 与 Kotlin `customTools`。在 TUI `/tools` 面板中明确提示当前由外部 CLI 托管工具。
2. **二期演进点（`PiToolMcpBridge`）**：因为三家协议均原生支持 MCP（Codex `config` 覆盖、Claude `--mcp-config`、AGY ACP `session/new` `mcpServers`），二期可在 `kmp-pi` 内按需启动本地环回 MCP Server，将 Pi 的 Kotlin `customTools` 与扩展能力以标准 MCP 工具形式暴露给外部 CLI，无需修改一期任何核心契约。

---

## 9. 实施路线与验证测试矩阵

### 9.1 分波次实施计划

| Wave | 改动范围 | 交付物 | 完成门禁 |
| --- | --- | --- | --- |
| **Wave 1：核心切口与模块脚手架** | `settings.gradle.kts`, `build.gradle.kts`, `:pi-ai`, `:pi-agent-core`, 新建 `:pi-cli-bridge` | `KnownApi/KnownProvider/AuthType` 增量；`AgentTurnRunner` + `LocalLoopRunner`；`:pi-cli-bridge` KMP 多平台构建配置、`StdioLineProcess`（全平台 `expect/actual`）、`CliEnvSanitizer`、`JsonRpcStdioClient` | `.\gradlew.bat testJvm testAndroid testJs testNative` 全绿，现有 6 模块零回归 |
| **Wave 2：三大常驻双向驱动与归一化** | `:pi-cli-bridge` | `CodexAppServerDriver`、`ClaudeStreamJsonDriver`、`AcpCliDriver`、`CliProcessPool`、`CliToolNormalizer`、`CliEventAccumulator` | 基于 `FakeStdioLineProcess` 的全量协议状态机、审批回写、流式 Delta、中断、崩溃自愈测试在 `commonTest` 全绿 |
| **Wave 3：会话同步与 `AgentSession` 集成** | `:pi-cli-bridge`, `:pi-coding-agent` (`PiSdk.kt`, `AgentSession.kt`, `SettingsManager.kt`, `CliArgs.kt`, `AuthCli.kt`) | `CliAgentRunner`、`RoutingAgentRunner`、`CliSessionBinding` 持久化与 4 路径同步、`<pi_session_handoff>`、`--cli` / `--cli-approval` / `--cli-sandbox`、`pi auth` 探测与登录委派、`settings.json` 信任过滤 | 跨后端切换（API ↔ Codex ↔ Claude ↔ AGY）、`/tree` 分叉回溯、`--resume`、防误计费、项目配置投毒拦截测试全绿 |
| **Wave 4：TUI / RPC 交互打磨与真机冒烟** | `:pi-coding-agent` (`InteractiveMode.kt`, `InteractiveComponents.kt`, `Main.kt`) | TUI 状态栏/Inspector `[CLI: ...]` 徽章、权限审批弹窗与 RPC 透传、`agy models` / Codex `model/list` 动态目录刷新、工具 Diff 渲染联动 | `pitest all` 全绿 + 本机 `codex` 与 `agy` 真实端到端冒烟（流式输出、工具执行、审批、`Esc` 中断、多轮复用、退出无残留子进程） |

### 9.2 测试验证矩阵

1. **`commonTest`（无外部 CLI 依赖，覆盖 JVM / Android Host / JS Node / MinGW Native）**：
   - `CliEnvSanitizerTest`：验证默认剥离三家 API Key 与嵌套变量、`INHERIT` 模式保留原值。
   - `JsonRpcStdioClientTest`：验证全双工并发（服务端在请求进行中发反向审批 Request 不死锁）、乱序响应、进程异常退出唤醒所有等待者。
   - `CodexAppServerDriverTest`：回放真实 `codex-cli 0.177.4` 帧（`initialize`/`initialized`、`thread/start`、`turn/start`、`turn/steer`、`turn/interrupt`、`item/*`、`thread/tokenUsage/updated`、`commandExecution/requestApproval`、`fileChange/requestApproval`）。
   - `ClaudeStreamJsonDriverTest`：回放双向 NDJSON 帧（`system/init`、`stream_event` thinking/text/tool delta、`can_use_tool` 审批 allow/deny、`interrupt`、`result` usage/cost）。
   - `AcpCliDriverTest`：回放 ACP JSON-RPC 帧（`initialize`、`session/new` 含 `mcpServers`、`session/prompt`、`session/update` 思考/文本/工具、`session/request_permission`、`session/cancel`）。
   - `CliSessionSyncTest`：覆盖路径 A（增量命中）、路径 B（原生 fork）、路径 C（跨模型切换与 `/compact` 接力）、路径 D（远端 session 丢失自动冷启重试）。
   - `CliSettingsTrustTest`：验证未受信任及受信任仓库的 `.pi/settings.json` 均无法覆写 `command`/`extraArgs`/`auto` 审批。
2. **`jvmTest`（真实子进程生命周期测试）**：
   - 启动轻量本地测试子进程验证 Windows `PATHEXT` 解析、UTF-8 中文/Emoji 跨 chunk 分包、空闲超时回收、以及 `closeAndKillTree()` 后确认子进程及其派生进程均已退出（无孤儿进程泄漏）。
3. **本机实测验收命令（需用户本地已登录 `codex` / `agy` / `claude`）**：
   ```powershell
   # 跨平台自动化测试
   pitest all

   # 本机实测验证（需已安装并登录对应 CLI）
   pi --list-models
   pi --cli codex -p "列出根目录主要模块"
   pi --cli agy -p "总结 README.md"
   pi --cli codex   # 进入 TUI 验证实时流式输出、工具卡片、审批弹窗、/model 热切换与 Esc 中断
   ```
