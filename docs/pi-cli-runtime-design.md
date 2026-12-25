# KMP-Pi CLI 模式架构设计

本文档定义在 `kmp-pi` 中新增独立模块 `:pi-cli-backend` 的完整架构方案。该模块直接调用用户本机已订阅的官方平台 CLI（OpenAI `codex`、Anthropic `claude`、Google Antigravity `agy`），同时复用 `kmp-pi` 现有的 TUI、Print、JSON、RPC 前端、Pi v3 JSONL 树形会话、Skills、Prompt Templates 与 Kotlin SDK。

基线验证环境：`kmp-pi` `0.1.0-kmp`、`codex-cli 0.177.4`（通过 `codex app-server generate-json-schema` 校验 v2 协议）、`agy 1.6.4`（通过 `agy --help`、`agy help acp`、`agy help login`、`agy models` 校验）、Claude Code CLI `stream-json` 双向控制协议。

---

## 1. 背景与已锁定决策

### 1.1 问题背景

对已经购买 ChatGPT Plus/Pro、Claude Pro/Max、Google AI Pro/Ultra 或 Workspace Team 订阅的用户，当前直连 HTTP API 与第三方 OAuth 路径存在三类限制：

1. **按量二次付费**：API Key 与订阅额度隔离，高频编码会话产生额外账单。
2. **OAuth 客户端与策略限制**：仓库现有实现中，[GoogleAiUltraOAuth.kt](../pi-ai/src/commonMain/kotlin/dev/pi/ai/auth/GoogleAiUltraOAuth.kt) 需要 Google 单独审批的 Desktop OAuth Client 且仅限 Ultra 套餐；[OpenAiCodexResponsesApi.kt](../pi-ai/src/commonMain/kotlin/dev/pi/ai/api/OpenAiCodexResponsesApi.kt) 依赖私有 ChatGPT 后端头；[AuthManager.kt](../pi-ai/src/commonMain/kotlin/dev/pi/ai/auth/AuthManager.kt) 对 Anthropic 仅提供 API Key 路径。
3. **模型与配额割裂**：部分最新模型或聚合配额（例如 `agy` 提供的 `gemini-4-neon-xhigh`、`claude-opus-5-5-high`）只通过官方客户端开放。

官方 CLI（`codex`、`claude`、`agy`）均由厂商维护第一方登录、令牌刷新、订阅路由与工具沙箱，且均提供机器可读的常驻双向 `stdio` 协议。

### 1.2 已锁定设计决策

1. **模块组织：独立 Gradle KMP 模块 `:pi-cli-backend`**（包名 `dev.pi.cli`），与 `:pi-mcp` 并列，编译目标与仓库现有 6 个模块保持一致。
2. **默认执行策略：自动执行（`CliPermissionPolicy.AUTO`）**。子进程默认在各平台工作区自动审批策略下连续执行，不频繁弹窗中断；同时保留 `--cli-permission` 与全局 `settings.json` 选项，支持切换到 `accept-edits`、`ask`、`plan` 或 `yolo`。
3. **防误扣 API 余额：默认剥离厂商 API Key 环境变量（`CliEnvPolicy.SUBSCRIPTION_ONLY`）**。子进程启动前主动清除 `OPENAI_API_KEY`、`ANTHROPIC_API_KEY`、`GEMINI_API_KEY`、`GOOGLE_API_KEY` 等按量计费变量，防止已付费订阅用户被静默切回 API 计费；可通过 `--keep-api-env` 或全局 `envPolicy = "inherit"` 显式关闭。
4. **交付节奏**：先完成底座与本机可实测的 `agy`（ACP）与 `codex`（`app-server`）全链路，再同步完成 `claude`（`stream-json`）协议实现与录包测试。

### 1.3 非目标（一期明确不做）

- 不读取、解密或复用 `~/.codex/`、`~/.claude/`、`~/.gemini/antigravity-cli/` 中的私有认证凭证；登录与状态探测一律委派给官方 CLI 子命令。
- 不把外部 CLI 伪装成无状态 LLM Completion API 来驱动 Pi 本地的 `BuiltInTools`。
- 一期不向外部 CLI 回调 Pi 进程内注册的 Kotlin `customTools` 与 `beforeToolCall` / `afterToolCall` 扩展钩子（在协议层为二期本地环回 MCP Bridge 预留接入点）。
- 不破坏现有 API/OAuth 链路、Pi v3 JSONL 磁盘格式以及 9 个 KMP 编译目标。

---

## 2. 总体架构与模块边界

### 2.1 为什么不把 CLI 放入 `:pi-ai` 的 `ApiStreamProvider`

`codex`、`claude`、`agy` 都是内置完整 Agent Loop、原生工具执行器、权限沙箱与服务端/本地会话状态的独立运行时，而不是无状态单轮推理端点。如果强行封装为 [ApiProvider.kt](../pi-ai/src/commonMain/kotlin/dev/pi/ai/api/ApiProvider.kt) 中的 `ApiStreamProvider`：

- **工具循环冲突**：[AgentLoop.kt](../pi-agent-core/src/commonMain/kotlin/dev/pi/agent/AgentLoop.kt) 期望收到 `ToolCall` 后由 Pi 本地执行工具并回填 `ToolResultMessage`，但外部 CLI 会在单次调用内自行执行文件读写与 Shell 命令。结果要么在前端长时间黑屏、丢失实时工具卡片，要么破坏工具执行所有权。
- **缓存与状态失效**：`ApiStreamProvider.stream()` 每轮接收完整 `TranscriptContext`，必须把多轮历史压平重发或自行做差分猜测，击穿各平台原生的 Prompt Cache，同时丢失思考签名与原生工具调用轨迹。
- **模块污染**：纯网络协议层 `:pi-ai` 会被迫引入子进程、工作目录 `cwd`、审批回调与沙箱配置，破坏 iOS 与浏览器端的轻量边界。

### 2.2 推荐架构：保留 `Agent` 单状态拥有者 + 抽出 `AgentTurnExecutor`

检查仓库现有调用链可以看到：

- [InteractiveMode.kt](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/modes/interactive/InteractiveMode.kt)、[PrintMode.kt](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/modes/PrintMode.kt)、[RpcMode.kt](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/modes/RpcMode.kt) 与 [Main.kt](../pi-coding-agent/src/jvmMain/kotlin/dev/pi/coding/cli/Main.kt) 全部只消费 [AgentSession.kt](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/runtime/AgentSession.kt) 及其 `AgentSessionEvent` 流。
- 全仓库仅有一处测试（`Batch4RegressionTest.kt:285`）直接访问 `session.agent.messages`。
- `AgentSession` 已经具备统一的 UI 交互桥 [ExtensionUiContext](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/extensions/Extensions.kt)（TUI 弹窗与 RPC `extension_ui_request`）和通用持久化槽位 [CustomEntry](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/session/SessionTypes.kt)。

因此，最佳切口位于 [Agent.kt](../pi-agent-core/src/commonMain/kotlin/dev/pi/agent/Agent.kt) 内部：

- `Agent` 继续作为**唯一**的内存状态拥有者（持有 `stateFlow`、`MessageHistory`、`pendingToolCalls`、`steeringQueue`、`followUpQueue`、`abort` 锁与监听器）。
- 将原本写死调用 `runAgentLoop` / `runAgentLoopContinue` 的执行步骤抽象为 `AgentTurnExecutor` 接口。
- [PiSdk.kt](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/sdk/PiSdk.kt) 装配 `RoutingAgentTurnExecutor`，按当前 `model.api` 自动路由：HTTP/SDK 模型走 `LocalLoopTurnExecutor`，`cli-*` 模型走 `:pi-cli-backend` 的 `CliTurnExecutor`。

```mermaid
flowchart TD
    UI["InteractiveMode / PrintMode / RpcMode / Kotlin SDK"]
    Session["AgentSession (:pi-coding-agent)"]
    Agent["Agent (:pi-agent-core)"]
    Router["RoutingAgentTurnExecutor (:pi-coding-agent)"]
    Local["LocalLoopTurnExecutor (runAgentLoop + :pi-ai)"]
    CliExec["CliTurnExecutor (:pi-cli-backend)"]
    Pool["CliProcessPool (:pi-cli-backend)"]
    Codex["CodexCliDriver (app-server / exec)"]
    Claude["ClaudeCliDriver (stream-json)"]
    Agy["AgyCliDriver via AcpCliDriver (acp / stream-json)"]
    Proc["StdioLineProcess (KMP expect/actual)"]

    UI --> Session
    Session --> Agent
    Agent --> Router
    Router -->|HTTP or SDK api| Local
    Router -->|cli-* api| CliExec
    CliExec --> Pool
    Pool --> Codex
    Pool --> Claude
    Pool --> Agy
    Codex --> Proc
    Claude --> Proc
    Agy --> Proc
```

### 2.3 与前端模式的完全正交性

[CliArgs.kt](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/cli/CliArgs.kt) 中的 `--mode` 表示前端交互形态（`tui | text | json | rpc`）。CLI 模式属于模型后端维度，两者保持正交：

- `pi --cli codex`：在 Pi 全屏 TUI 中驱动 Codex CLI。
- `pi --cli agy -p "总结 README.md"`：单轮 Print 文本模式驱动 AGY CLI。
- `pi --cli claude --mode json "检查构建脚本"`：输出标准 Pi JSONL 事件流。
- `pi --cli codex --mode rpc`：将 Codex CLI 暴露为标准 Pi JSONL RPC 服务。
- 会话中途通过 `/model` 可在 API、OAuth、`codex-cli`、`claude-cli`、`agy-cli` 之间热切换，不中断 `Agent.stateFlow` 订阅。

### 2.4 模块依赖与 KMP 平台支持矩阵

`:pi-cli-backend` 只依赖 `:pi-agent-core`、`:pi-ai`、`:pi-schema`、Coroutines 与 Serialization，**不依赖 `:pi-coding-agent`、`:pi-tui`、`:pi-mcp` 与 Ktor**。不直接复用 `:pi-mcp` 的 `JsonRpcMessage` 解析器，因为实测 `codex app-server` 的线协议不携带 `"jsonrpc": "2.0"` 字段，而 Claude 使用非 JSON-RPC 的纯 NDJSON。`:pi-cli-backend` 内置轻量 `NdjsonLineReader` 与支持版本字段开关的 `JsonRpcStdioClient`，统一覆盖三家协议。

```mermaid
flowchart LR
    Schema[":pi-schema"]
    Ai[":pi-ai"]
    Core[":pi-agent-core"]
    Cli[":pi-cli-backend"]
    Mcp[":pi-mcp"]
    Tui[":pi-tui"]
    Coding[":pi-coding-agent"]

    Schema --> Ai
    Schema --> Core
    Ai --> Core
    Ai --> Cli
    Core --> Cli
    Schema --> Mcp
    Ai --> Mcp
    Core --> Coding
    Ai --> Coding
    Cli --> Coding
    Mcp --> Coding
    Tui --> Coding
```

跨平台目标编译与运行矩阵（对齐仓库现有 9 个 KMP target）：

| KMP Target | `StdioLineProcess` 实现 | 本地 CLI 运行状态 |
| --- | --- | --- |
| `jvm`（Windows / macOS / Linux） | `ProcessBuilder` + `PATHEXT`/`.cmd` shim 解析 + `ProcessHandle.descendants()` 进程树清理 | 完整支持（Phase 1 首期落地） |
| `macosArm64` / `linuxX64` | POSIX `pipe` + `fork`/`execvp` + 进程组 `kill(-pgid)` | 完整支持（Phase 3 补齐，首期提供可编译 stub） |
| `mingwX64` | Win32 `CreatePipe` + `CreateProcessW` + Job Object | 完整支持（Phase 3 补齐，首期提供可编译 stub） |
| `js`（Node.js） | `child_process.spawn(..., { shell: false })` | Node.js 支持；Browser 返回 `isSupported = false` |
| `android` | 真机返回 `isSupported = false`；`androidHostTest` 走 JVM 测试 | 安全降级，`/model` 自动隐藏 CLI 模型 |
| `iosArm64` / `iosSimulatorArm64` / `iosX64` | 沙箱不支持外部子进程，`isSupported = false` | 安全降级，零编译错误 |

Gradle 与测试入口同步更新：

1. [settings.gradle.kts](../settings.gradle.kts)：新增 `include(":pi-cli-backend")`。
2. [build.gradle.kts](../build.gradle.kts)：将 `":pi-cli-backend"` 加入 `allKmpModules`，新增聚合任务 `testCli`（运行 `:pi-cli-backend:jvmTest` 与 `:pi-coding-agent:jvmTest` 中的 CLI 集成测试）。
3. [pitest.cmd](../pitest.cmd)：新增 `pitest cli` 快捷入口，并在 `:filter`（`pitest -k`）列表中加入 `:pi-cli-backend:jvmTest`。
4. [pi-coding-agent/build.gradle.kts](../pi-coding-agent/build.gradle.kts)：`commonMain.dependencies` 增加 `api(projects.piCliBackend)`。

---

## 3. 核心契约与 Kotlin 类型设计

### 3.1 `:pi-ai` 最小增量

不引入任何子进程或平台 IO 依赖，仅补充标识符与认证类型：

- [AiTypes.kt](../pi-ai/src/commonMain/kotlin/dev/pi/ai/model/AiTypes.kt)：

```kotlin
public object KnownApi {
    // ... 现有常量 ...
    public const val CLI_CODEX: String = "cli-codex"
    public const val CLI_CLAUDE: String = "cli-claude"
    public const val CLI_AGY: String = "cli-agy"
    public const val CLI_ACP: String = "cli-acp"
}

public object KnownProvider {
    // ... 现有常量 ...
    public const val CODEX_CLI: String = "codex-cli"
    public const val CLAUDE_CLI: String = "claude-cli"
    public const val AGY_CLI: String = "agy-cli"
    public const val ACP_CLI: String = "acp-cli"
}

public val Model.isCliBackend: Boolean
    get() = api == KnownApi.CLI_CODEX ||
        api == KnownApi.CLI_CLAUDE ||
        api == KnownApi.CLI_AGY ||
        api == KnownApi.CLI_ACP
```

- [AuthTypes.kt](../pi-ai/src/commonMain/kotlin/dev/pi/ai/auth/AuthTypes.kt)：`AuthType` 新增 `@SerialName("cli_delegated") CLI_DELEGATED`。
- [ModelCatalog.kt](../pi-ai/src/commonMain/kotlin/dev/pi/ai/model/ModelCatalog.kt)：
  - 预置离线兜底模型清单（`codex-cli`、`claude-cli`、`agy-cli`，`cost = ModelCost(0.0, 0.0, 0.0, 0.0)`），确保未完成异步模型拉取前 CLI 仍可直接启动。
  - `ModelRegistry.resolve()` 支持对 `codex-cli/<any-id>`、`claude-cli/<any-id>`、`agy-cli/<any-id>` 按默认 CLI `api` 与空 `baseUrl` 动态解析未预置的新模型 ID。
- [AuthManager.kt](../pi-ai/src/commonMain/kotlin/dev/pi/ai/auth/AuthManager.kt)：仅把显式带 `-cli` 的别名（`codex-cli`、`claude-cli`、`agy-cli`、`antigravity-cli`）映射到 CLI Provider，不抢占现有 OAuth/API 别名 `codex`（`openai-codex`）和 `claude`（`anthropic`）。

### 3.2 `:pi-agent-core` 最小 SPI

在 [AgentTypes.kt](../pi-agent-core/src/commonMain/kotlin/dev/pi/agent/AgentTypes.kt) 新增回合执行器与实时控制句柄：

```kotlin
public sealed interface AgentTurnRequest {
    public val context: AgentContext
    public val config: AgentLoopConfig

    public data class Prompt(
        val prompts: List<AgentMessage>,
        override val context: AgentContext,
        override val config: AgentLoopConfig,
    ) : AgentTurnRequest

    public data class Continue(
        override val context: AgentContext,
        override val config: AgentLoopConfig,
    ) : AgentTurnRequest
}

/**
 * 活动回合的控制句柄，由执行器在回合启动后注册给 Agent。
 */
public interface AgentTurnController {
    /**
     * 底层运行时支持运行中插话时（如 Codex turn/steer）立即注入并返回 true；
     * 返回 false 时由 Agent 留存至 steeringQueue 在回合间隙排空。
     */
    public suspend fun trySteer(message: AgentMessage): Boolean = false

    /**
     * 发送协议级软中断（turn/interrupt、control_request:interrupt、session/cancel）。
     * 返回 true 表示中断帧已发出，Agent 给予宽限期后再取消协程。
     */
    public suspend fun requestInterrupt(): Boolean = false
}

public fun interface AgentTurnExecutor {
    public suspend fun execute(
        request: AgentTurnRequest,
        emit: AgentEventSink,
        registerController: (AgentTurnController) -> Unit,
    ): List<AgentMessage>
}

public class LocalLoopTurnExecutor(
    private val streamFnProvider: () -> StreamFn,
) : AgentTurnExecutor {
    override suspend fun execute(
        request: AgentTurnRequest,
        emit: AgentEventSink,
        registerController: (AgentTurnController) -> Unit,
    ): List<AgentMessage> = when (request) {
        is AgentTurnRequest.Prompt -> runAgentLoop(
            prompts = request.prompts,
            context = request.context,
            config = request.config,
            emit = emit,
            streamFn = streamFnProvider(),
        )
        is AgentTurnRequest.Continue -> runAgentLoopContinue(
            context = request.context,
            config = request.config,
            emit = emit,
            streamFn = streamFnProvider(),
        )
    }
}
```

[Agent.kt](../pi-agent-core/src/commonMain/kotlin/dev/pi/agent/Agent.kt) 精确改动：

1. `AgentOptions` 增加 `val turnExecutor: AgentTurnExecutor? = null`；为 `null` 时默认使用 `LocalLoopTurnExecutor { streamFn }`。
2. `Agent` 持有 `@Volatile private var activeController: AgentTurnController? = null`，并在 `executeAcquiredLifecycle` 的 `finally` 中清零。
3. `Agent.abort()` 在取消 `activeJob` 前触发 `activeController?.requestInterrupt()`（附短宽限等待如 1500 ms），让外部 CLI 有机会干净结束当前回合而保活常驻进程与上下文。
4. `Agent` 增加 `suspend fun steerLive(message: AgentMessage): Boolean`，优先尝试 `activeController?.trySteer(message)`，失败时自动落回 `steeringQueue`。

### 3.3 `:pi-cli-backend` 包结构与核心类型

```text
pi-cli-backend/
├── build.gradle.kts
└── src/
    ├── commonMain/kotlin/dev/pi/cli/
    │   ├── config/
    │   │   ├── CliBackendConfig.kt      # CliPermissionPolicy, CliEnvPolicy, CliProtocolMode, CliBackendSettings
    │   │   └── CliEnvSanitizer.kt       # 默认剥离 API Key、嵌套防重与无色 UTF-8 清洗
    │   ├── process/
    │   │   ├── StdioLineProcess.kt      # expect/actual 行级双向子进程与可执行文件查找
    │   │   ├── NdjsonLineReader.kt      # 有界行缓冲 + 16 KiB stderr 环形尾部
    │   │   ├── JsonRpcStdioClient.kt    # 全双工 JSON-RPC 客户端（支持无 jsonrpc 字段与反向请求）
    │   │   └── CliProcessPool.kt        # 常驻进程池、并发锁、空闲回收与四阶段关闭
    │   ├── driver/
    │   │   ├── CliDriver.kt             # CliDriver 契约、Capabilities、Status、Approval 与 Turn 模型
    │   │   ├── CodexAppServerDriver.kt  # codex app-server --stdio（含 exec --json 降级）
    │   │   ├── CodexExecJsonlParser.kt  # codex exec --json 回退解析器
    │   │   ├── ClaudeStreamJsonDriver.kt# claude -p stream-json 双向控制协议驱动
    │   │   ├── AcpProtocol.kt           # 标准 Agent Client Protocol JSON-RPC 2.0 编解码
    │   │   ├── AcpCliDriver.kt          # 通用 ACP 驱动基类
    │   │   └── AgyCliDriver.kt          # agy acp --stdio + agy models 动态发现 + stream-json 回退
    │   ├── session/
    │   │   ├── CliSessionBinding.kt     # 持久化于 CustomEntry 的外部会话绑定（含 lastTurnId）
    │   │   ├── CliHandoffBuilder.kt     # 跨后端切换与分支漂移的结构化交接上下文构造器
    │   │   ├── CliTurnExecutor.kt       # 实现 AgentTurnExecutor 的统一编排器
    │   │   └── CliBackendRegistry.kt    # 驱动注册、状态探测缓存、模型发现与资源释放
    │   └── normalize/
    │       ├── CliToolNormalizer.kt     # 三家工具名、参数、Unified Diff 归一化到 Pi ToolRenderers
    │       └── CliEventAssembler.kt     # 保证输出合法闭合的 AgentEvent 与 Message 序列
    ├── jvmMain/kotlin/dev/pi/cli/process/StdioLineProcess.jvm.kt
    ├── macosMain/ / linuxMain/ / mingwMain/ / jsMain/ / androidMain/ / iosMain/
    │   └── kotlin/dev/pi/cli/process/StdioLineProcess.<target>.kt
    ├── commonTest/kotlin/dev/pi/cli/
    │   ├── FakeStdioLineProcess.kt      # 内存脚本化伪进程（回放真实录包）
    │   ├── CliEnvSanitizerTest.kt
    │   ├── JsonRpcStdioClientTest.kt
    │   ├── CodexAppServerDriverTest.kt
    │   ├── ClaudeStreamJsonDriverTest.kt
    │   ├── AcpCliDriverTest.kt
    │   ├── CliSessionSyncTest.kt
    │   └── CliToolNormalizerTest.kt
    └── jvmTest/kotlin/dev/pi/cli/
        ├── JvmStdioLineProcessTest.kt
        └── CliRealSmokeTest.kt          # 环境变量开启的本机 codex/agy 冒烟测试
```

核心模型签名：

```kotlin
@Serializable
public enum class CliPermissionPolicy {
    @SerialName("auto") AUTO,               // 默认：工作区自动执行，不弹窗打断
    @SerialName("accept-edits") ACCEPT_EDITS, // 文件编辑自动通过，危险命令审批
    @SerialName("ask") ASK,                 // 全部敏感动作经 ExtensionUiContext 弹窗确认
    @SerialName("plan") PLAN,               // 只读探索与规划，禁止写入
    @SerialName("yolo") YOLO,               // 显式跳过全部审批与沙箱
}

@Serializable
public enum class CliEnvPolicy {
    @SerialName("subscription-only") SUBSCRIPTION_ONLY, // 默认：剥离厂商 API Key 变量
    @SerialName("inherit") INHERIT,                     // 保留父进程全部环境变量
}

@Serializable
public enum class CliProtocolMode {
    @SerialName("auto") AUTO,         // 默认：首选常驻双向协议，握手失败可降级
    @SerialName("primary") PRIMARY,   // 强制常驻双向协议
    @SerialName("fallback") FALLBACK, // 强制单轮 JSONL/stream-json 回退通道
}

public data class CliDriverCapabilities(
    val managesOwnTools: Boolean = true,
    val managesOwnCompaction: Boolean = true,
    val supportsLiveSteer: Boolean = false,
    val supportsGracefulInterrupt: Boolean = true,
    val supportsSessionResume: Boolean = true,
    val supportsSessionFork: Boolean = false,
    val supportsTurnLevelFork: Boolean = false,
    val supportsNativeCompact: Boolean = false,
    val supportsMcpPassthrough: Boolean = true,
)

@Serializable
public data class CliSessionBinding(
    val providerId: String,          // "codex-cli" | "claude-cli" | "agy-cli"
    val protocol: String,            // "codex-app-server" | "claude-stream-json" | "agy-acp"
    val remoteSessionId: String,     // Codex threadId / Claude session_id / ACP sessionId
    val lastTurnId: String? = null,  // Codex turnId，用于精确历史节点 thread/fork
    val syncedLeafEntryId: String,   // 对应 Pi SessionManager 树上的叶子 ID
    val cwd: String,
    val modelId: String,
)

public data class CliApprovalRequest(
    val requestId: String,
    val providerId: String,
    val kind: Kind,                  // COMMAND | FILE_CHANGE | PERMISSION | USER_INPUT
    val title: String,
    val detail: String,
    val command: String? = null,
    val filePath: String? = null,
    val options: List<Option> = emptyList(),
) {
    public enum class Kind { COMMAND, FILE_CHANGE, PERMISSION, USER_INPUT }
    public data class Option(val id: String, val label: String, val effect: Effect)
    public enum class Effect { ALLOW_ONCE, ALLOW_SESSION, DENY_CONTINUE, DENY_ABORT }
}

public fun interface CliApprovalHandler {
    public suspend fun requestApproval(request: CliApprovalRequest): CliApprovalDecision
}

public interface CliDriver {
    public val providerId: String
    public val api: String
    public val capabilities: CliDriverCapabilities

    public suspend fun probeStatus(config: SingleCliBackendConfig): CliProbeStatus
    public suspend fun discoverModels(config: SingleCliBackendConfig): List<Model>
    public suspend fun executeTurn(
        request: CliTurnRequest,
        emit: AgentEventSink,
        registerController: (AgentTurnController) -> Unit,
    ): CliTurnOutcome

    public suspend fun compactSession(binding: CliSessionBinding, cwd: String): Boolean = false
    public suspend fun close()
}
```

### 3.4 全双工 `JsonRpcStdioClient`

Codex `app-server` 与 AGY `acp` 都是全双工通信：服务端在 `turn/start` 或 `session/prompt` 执行期间，会反向发起带 `id` 的服务端请求（审批、用户输入）。`JsonRpcStdioClient` 必须遵守三条并发规则：

1. **线格式可配**：`includeJsonRpcVersion = false` 时匹配 `codex app-server`（省略 `"jsonrpc"` 字段）；`includeJsonRpcVersion = true` 时匹配标准 ACP JSON-RPC 2.0。
2. **读写分离且非阻塞**：单 `writeMutex` 串行写 `stdin`；读循环收到服务端反向 Request 时在独立子协程执行回调并回写 Response，严禁阻塞读循环（否则等待审批弹窗或用户输入时会卡死后续流式通知与中断响应）。
3. **快速失败传播**：子进程意外退出或 EOF 时，以 `CliProcessExitedException(exitCode, stderrTail)` 立即完成所有挂起的 `CompletableDeferred`。

---

## 4. 三大平台 CLI 协议接入规范

### 4.1 Codex CLI（`codex-cli`）

以下方法名、参数键与枚举值均对照本机 `codex-cli 0.177.4` 生成的 `codex_app_server_protocol.v2.schemas.json`、`ClientRequest.json`、`ServerNotification.json`、`ServerRequest.json` 校验。

#### 探测与模型发现

- 二进制探测：查找 `codex`（Windows 下经 `PATHEXT` 命中 `codex.exe`）。
- 登录态探测：执行 `codex login status`，退出码为 `0` 判定 `READY`，否则 `NOT_AUTHENTICATED`；`pi auth login codex-cli` 继承 TTY 执行 `codex login`。
- 模型列表：常驻握手后调用 `model/list` 获取账户真实可用模型与支持的 `ReasoningEffort` 档位；未连接时回退静态兜底列表。

#### 主通道：`codex app-server --stdio`

1. **握手**：
   - Request：`initialize`（`params = { "clientInfo": { "name": "kmp-pi", "version": "0.1.0-kmp" } }`）。
   - 收到 Response 后立即发送 Notification：`initialized`。
2. **线程建立与续接**（注意 `ThreadStartParams.sandbox` 使用 kebab-case）：
   - 精确续接：`thread/resume`（`threadId`、`cwd`、`model`、`approvalPolicy`、`sandbox`）。
   - 历史节点分叉：`thread/fork`（`threadId`、可选 `lastTurnId` 实现精确回合分叉、`cwd`、`model`、`approvalPolicy`、`sandbox`）。
   - 新线程：`thread/start`（`cwd`、`model`、`approvalPolicy`、`sandbox`、`developerInstructions`、`config`）。
   - 响应提取 `thread.id` 写入 `CliSessionBinding.remoteSessionId`。
3. **回合执行与实时控制**（注意 `TurnStartParams.sandboxPolicy` 使用 camelCase 对象）：
   - 启动回合：`turn/start`（`threadId`、`input`、`model`、`effort`、`cwd`、`approvalPolicy`、`sandboxPolicy`）。
   - `UserInput` 映射：文本传 `{"type": "text", "text": "..."}`；图片落受限权限临时文件传 `{"type": "localImage", "path": "..."}`，回合结束在 `finally` 删除。
   - **原生 Steering**：`AgentTurnController.trySteer` 调用 `turn/steer`（`threadId`、`expectedTurnId`、`input`）。
   - **原生中断**：`AgentTurnController.requestInterrupt` 调用 `turn/interrupt`（`threadId`、`turnId`）。
   - **原生压缩**：`compactSession` 调用 `thread/compact/start`（`threadId`），等待 `thread/compacted`。

#### 权限策略映射（Codex）

| `CliPermissionPolicy` | `approvalPolicy` | `Thread.sandbox` | `Turn.sandboxPolicy.type` | 行为说明 |
| --- | --- | --- | --- | --- |
| `AUTO`（默认） | `"never"` | `"workspace-write"` | `"workspaceWrite"` | 工作区沙箱内全自动执行，无弹窗打断 |
| `ACCEPT_EDITS` | `"on-request"` | `"workspace-write"` | `"workspaceWrite"` | 工作区内自动，越界操作触发审批请求 |
| `ASK` | `"untrusted"` | `"workspace-write"` | `"workspaceWrite"` | 敏感命令与文件变更经 `ServerRequest` 桥接 `uiContext` |
| `PLAN` | `"never"` | `"read-only"` | `"readOnly"` | 只读沙箱，禁止写文件 |
| `YOLO` | `"never"` | `"danger-full-access"` | `"dangerFullAccess"` | 跳过审批与沙箱（需用户显式开启） |

服务端反向审批请求（`item/commandExecution/requestApproval`、`item/fileChange/requestApproval`、`item/permissions/requestApproval`、`item/tool/requestUserInput`）在 `ASK` / `ACCEPT_EDITS` 模式下转发给 `CliApprovalHandler` 并回写 `accept` / `acceptForSession` / `decline` / `cancel`。

#### 通知事件到 Pi `AgentEvent` 映射（Codex）

| Codex `ServerNotification` | 映射后的 Pi 事件与字段 |
| --- | --- |
| `turn/started` | 记录 `turn.id`，发出 `TurnStart` |
| `item/reasoning/summaryTextDelta`、`item/reasoning/textDelta` | `MessageUpdate(ThinkingDelta)` |
| `item/agentMessage/delta` | `MessageUpdate(TextDelta)` |
| `item/started`（`commandExecution` / `fileChange` / `mcpToolCall` / `collabAgentToolCall`） | 经 `CliToolNormalizer` 归一化后发出 `ToolCallStart/End` + `ToolExecutionStart` |
| `item/commandExecution/outputDelta`、`item/fileChange/outputDelta`、`item/fileChange/patchUpdated`、`item/mcpToolCall/progress` | `ToolExecutionUpdate`（实时刷新终端输出与 diff 预览） |
| `item/completed`（工具类） | `ToolExecutionEnd` + 发出 `ToolResultMessage`（`MessageStart`/`MessageEnd`） |
| `thread/tokenUsage/updated` | 将 `tokenUsage.last`（`inputTokens`、`cachedInputTokens`、`cacheWriteInputTokens`、`outputTokens`、`reasoningOutputTokens`、`totalTokens`）写入 `AssistantMessage.usage` |
| `turn/completed` | 映射 `turn.status`（`completed` → `STOP`，`interrupted` → `ABORTED`，`failed` → `ERROR`），记录 `lastTurnId`，封口发出 `MessageEnd`、`TurnEnd`、`AgentEnd` |
| `error` | 组装 `StopReason.ERROR` 的 `AssistantMessage` 结束回合 |

#### 降级通道：`codex exec --json`

当 `protocol = FALLBACK` 或 `app-server` 握手失败时回退单轮 JSONL：

- 新会话：`codex exec --json -C <cwd> -m <model> -s <sandbox> [-c model_reasoning_effort=<effort>] [--skip-git-repo-check] -`（Prompt 从 `stdin` 输入，图片通过 `-i <tempFile>` 传入）。
- 续会话：`codex exec resume --json <thread_id> -m <model> -`。
- 解析 `thread.started`、`turn.started`、`item.started`/`item.updated`/`item.completed`、`turn.completed`、`turn.failed`。

---

### 4.2 Claude Code CLI（`claude-cli`）

#### 探测与模型发现

- 二进制探测：查找 `claude`（Windows 下兼容 `claude.exe` 与 npm `claude.cmd` shim）。
- 登录态探测：执行 `claude auth status`（不支持该子命令的旧版本降级检查 `--version`）；`pi auth login claude-cli` 继承 TTY 执行 `claude login`。
- 模型清单：内置 `claude-opus-4-6`、`claude-sonnet-4-6`、`claude-haiku-4-5` 等模型，支持 `-m claude-cli/<id>` 透传任意别名或模型名。

#### 主通道：常驻双向 `stream-json`

启动命令：

```text
claude -p
  --input-format stream-json
  --output-format stream-json
  --verbose
  --include-partial-messages
  --model <modelId>
  [--effort <low|medium|high|max>]
  [--resume <session_id>]
  [--fork-session]
  --permission-mode <mode>
  [--permission-prompt-tool stdio]
  [--append-system-prompt <extraPrompt> | --system-prompt <prompt>]
  [--mcp-config <tempMcpJsonPath>]
```

- **stdin 输入帧**：原生支持文本与 base64 `image` 块内联，无需落临时文件：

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

- **控制协议**：
  - 优雅中断（Pi → CLI）：`{"type":"control_request","request_id":"<uuid>","request":{"subtype":"interrupt"}}`。
  - 审批请求（CLI → Pi）：收到 `control_request(subtype="can_use_tool")` 后调用 `CliApprovalHandler`，回写 `control_response(behavior="allow"|"deny")`。

#### 权限策略映射（Claude）

| `CliPermissionPolicy` | `--permission-mode` | `--permission-prompt-tool` | 行为说明 |
| --- | --- | --- | --- |
| `AUTO`（默认） | `bypassPermissions` | 不传 | 免打断自动执行（注：无头模式下 `acceptEdits` 仍会拦截 `Bash` 导致挂起，可在 `settings.json` 配置 `disallowedTools` 收紧命令黑名单） |
| `ACCEPT_EDITS` | `acceptEdits` | `stdio` | 编辑自动放行，Shell 等工具经 `can_use_tool` 弹窗确认 |
| `ASK` | `default` | `stdio` | 全部敏感工具经 `can_use_tool` 桥接 `uiContext` |
| `PLAN` | `plan` | 不传 | 只读规划模式 |
| `YOLO` | `bypassPermissions` | 不传 | 跳过全部权限校验 |

#### 输出事件到 Pi `AgentEvent` 映射（Claude）

| Claude NDJSON `type` | 映射后的 Pi 事件 |
| --- | --- |
| `system`（`subtype = "init"`） | 提取权威 `session_id` 供绑定复用 |
| `stream_event`（`content_block_start/delta/stop`） | 实时发出 `ThinkingStart/Delta/End`、`TextStart/Delta/End`、`ToolCallStart/Delta/End` |
| `assistant`（含 `tool_use`） | 归一化工具名与参数，发出 `ToolExecutionStart` |
| `user`（含 `tool_result`） | 按 `tool_use_id` 匹配发出 `ToolExecutionEnd` + `ToolResultMessage` |
| `control_request`（`can_use_tool`） | 转发给 `CliApprovalHandler` 并回写 `control_response` |
| `result` | 提取 `usage`（`input_tokens`、`output_tokens`、`cache_read_input_tokens`、`cache_creation_input_tokens`）、`total_cost_usd`、`is_error`、`session_id`，封口发出 `MessageEnd`、`TurnEnd`、`AgentEnd` |

---

### 4.3 Antigravity CLI（`agy-cli`）与通用 `AcpCliDriver`

以下子命令与输出格式均对照本机实测 `agy 1.6.4` 校验。

#### 探测与动态模型发现

- 二进制探测：查找 `agy`（Windows 下命中 `agy.EXE`）。
- 登录态探测：执行 `agy login --status`，退出码 `0` 判定 `READY`，退出码 `1` 判定 `NOT_AUTHENTICATED`；`pi auth login agy-cli` 继承 TTY 执行 `agy login`。
- **动态模型发现**：执行 `agy models`，按行解析制表符分隔的 `<model_id>\t<display_name>`（实测返回 22 个条目，覆盖 `gemini-4-neon-{low,medium,high,xhigh}`、`gemini-4-carbon-*`、`gemini-helium-*`、`gemini-4-hydrogen-*`、`gemini-pro-orchestrator*`、`claude-opus-5-5-*`、`claude-sonnet-5-5-*`）。探测结果在内存中缓存 5 分钟，`/reload` 可手动刷新，永不阻塞 TUI 首帧渲染。

#### 主通道：`agy acp --stdio`（复用通用 `AcpCliDriver`）

`AcpCliDriver` 实现标准 Agent Client Protocol JSON-RPC 2.0 客户端，不硬编码 AGY 逻辑。除 `agy-cli` 外，用户在 `settings.json` 中配置的任意 ACP Agent（`customAcp`）均可直接复用。

1. **握手**：发送 `initialize`（声明 `protocolVersion`、`clientInfo`、`clientCapabilities`；`fs`/`terminal` 回调能力默认 `false`，由外部 CLI 使用自身工具）。
2. **创建或恢复会话**：
   - 新会话：`session/new`（传入 `cwd` 与转换后的 `mcpServers`），保存 `sessionId`。
   - 恢复会话：若 Agent 在 `initialize` 中声明支持 `loadSession`，调用 `session/load(sessionId, cwd, mcpServers)`；否则走第 5 节的 `<pi_session_handoff>` 冷启接力。
   - 模型与思考档位切换：调用 `session/set_model` 或 `session/set_config_option`。
3. **执行回合**：调用 `session/prompt(sessionId, prompt)`（支持 `text` 与 base64 `image` 块），等待响应中的 `stopReason`（`end_turn`、`max_tokens`、`cancelled`）。
4. **优雅中断**：发送 Notification `session/cancel(sessionId)`。

#### 权限策略映射（AGY / ACP）

| `CliPermissionPolicy` | `agy acp` 附加标志 | `session/request_permission` 回调策略 |
| --- | --- | --- |
| `AUTO`（默认） | `--dangerously-skip-permissions` | 若仍收到请求，自动选择 `allow_once` 或 `allow_always` |
| `ACCEPT_EDITS` | 无 | `kind` 为 `read`/`edit`/`search` 自动放行；`execute`/`delete` 走 `CliApprovalHandler` |
| `ASK` | 无 | 全部请求桥接 `CliApprovalHandler`（TUI 弹窗 / RPC 请求） |
| `PLAN` | `--sandbox` | 仅放行 `read`/`search`，写与执行返回 `reject_once` |
| `YOLO` | `--dangerously-skip-permissions` | 全部自动放行 |

#### ACP `session/update` 到 Pi `AgentEvent` 映射

| ACP `sessionUpdate` | 映射后的 Pi 事件 |
| --- | --- |
| `agent_thought_chunk` | `MessageUpdate(ThinkingDelta)` |
| `agent_message_chunk` | `MessageUpdate(TextDelta)` |
| `tool_call` | 结合 `kind`、`title`、`rawInput` 归一化后发出 `ToolCallStart/End` + `ToolExecutionStart` |
| `tool_call_update`（`in_progress`） | 发出 `ToolExecutionUpdate` |
| `tool_call_update`（`completed` / `failed`） | 发出 `ToolExecutionEnd` + `ToolResultMessage` |
| `usage_update` | 更新 `AssistantMessage.usage` |
| `session/prompt` 返回响应 | 按 `stopReason` 封口发出 `MessageEnd`、`TurnEnd`、`AgentEnd` |

#### 降级通道：`agy -p --input-format stream-json --output-format stream-json`

当配置 `protocol = FALLBACK` 或 ACP 握手失败时，回退到实测支持的流式 Print 模式，支持 `--model`、`--effort <none|low|medium|high|xhigh|max>`、`--mode <auto|accept-edits|plan>`、`--dangerously-skip-permissions`、`--resume <conversation_id>`。

---

## 5. 会话树同步、跨后端切换与运行时语义

### 5.1 单一真源与外部绑定锚点

- **Pi `SessionManager`（v3 JSONL）始终是唯一真源**。CLI 驱动产出的每条 `UserMessage`、`AssistantMessage`、`ToolResultMessage` 通过 `Agent` 正常写入 JSONL，因此 `/tree`、`/fork`、`/stats`、`--export`（HTML 导出）与 `--resume` 全部无差别可用。
- 每轮 CLI 回合成功结束后，`AgentSession` 写入一条 `CustomEntry(customType = "pi.cli.binding", data = CliSessionBinding)`，将 `syncedLeafEntryId` 锚定到刚写入的最终叶子节点 ID。

### 5.2 回合前 4 路径同步状态机

```mermaid
flowchart TD
    Start["准备执行 CLI 回合: 获取 currentLeafId 与 targetProvider"] --> Scan["沿当前分支向上查找最新的同 provider 绑定"]
    Scan -->|未找到| Cold["路径 C: 新建外部会话并按需注入 handoff"]
    Scan -->|找到 binding| CheckCwd{"binding.cwd 等于当前 cwd?"}
    CheckCwd -->|否| Cold
    CheckCwd -->|是| CheckLeaf{"binding.syncedLeafEntryId 等于 currentLeafId?"}
    CheckLeaf -->|是| Fast["路径 A: 精确命中, 直接复用 remoteSessionId 增量发本轮消息"]
    CheckLeaf -->|否| CheckFork{"位于祖先节点, 无跨模型新消息且驱动支持 Fork?"}
    CheckFork -->|是| Fork["路径 B: 原生 Fork (Codex thread/fork 含 lastTurnId 或 Claude --fork-session)"]
    CheckFork -->|否| CheckDelta{"同后端仅有少量本地增量如 !bash 且支持 resume?"}
    CheckDelta -->|是| ResumeDelta["路径 A2: 恢复 remoteSessionId 并前置紧凑增量块"]
    CheckDelta -->|否| Cold
    Fast --> Run["执行双向协议 Turn"]
    Fork --> Run
    ResumeDelta --> Run
    Cold --> Run
    Run -->|远端返回 session 不存在| FallbackCold["路径 D: 自动降级路径 C 重试一次"]
    FallbackCold --> Commit
    Run -->|成功| Commit["追加新 pi.cli.binding 锚点"]
```

### 5.3 `<pi_session_handoff>` 上下文交接规则

仅在跨后端切换（如 `codex-cli` 额度用尽后 `/model` 切到 `agy-cli` 或直连 API）、`/tree` 回溯无法原生 fork 或远端会话过期时触发：

1. 调用 `sessionManager.buildSessionContext()` 获取当前分支有效上下文（自动继承最新 `CompactionEntry` 与 `BranchSummaryEntry`）。
2. 将历史组装为紧凑的 `<pi_session_handoff>` 前缀：保留最近若干轮用户与助手正文；工具执行结果压缩为单行摘要（工具名、目标路径/命令、状态、前 20 行输出）。
3. 字符预算上限默认 `24_000` chars（可通过 `settings.json` 调整），超出时从最早消息截断并标注省略轮次。
4. 仅在冷启首轮附带；写入新 `pi.cli.binding` 后，后续回合立刻切回路径 A 增量直发。

### 5.4 工具归一化与渲染复用（`CliToolNormalizer`）

为直接复用 [ToolRenderers.kt](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/modes/interactive/ToolRenderers.kt) 的语法高亮、词级行内 Diff、折叠规则与 Inspector 时间线，外部工具统一归一化为 Pi 规范名，并在 `details["externalTool"]` 保留原始名：

| Pi 规范工具名 | Codex 来源 | Claude 来源 | AGY / ACP 来源 | 关键字段映射 |
| --- | --- | --- | --- | --- |
| `bash` | `commandExecution` | `Bash` | `run_command` / `kind=execute` | `args.command`、`details.exitCode` |
| `read` | `imageView` / 读类命令 | `Read` | `read_file` / `kind=read` | `args.path`、`args.offset`、`args.limit` |
| `edit` | `fileChange`（modify） | `Edit` / `MultiEdit` | `edit_file` / `kind=edit` | `args.path`、`details.diff` |
| `write` | `fileChange`（create） | `Write` | `write_file` | `args.path`、`args.content` |
| `grep` | — | `Grep` | `grep` / `kind=search` | `args.pattern`、`args.path` |
| `find` | — | `Glob` | `find_by_name` | `args.pattern`、`args.path` |
| `ls` | — | `LS` | `list_dir` | `args.path` |
| `mcp__<srv>__<tool>` | `mcpToolCall` | `mcp__*` | `call_mcp_tool` | `details.server`、`details.tool` |
| `cli:<vendor>:<name>` | `webSearch` / `collabAgentToolCall` 等 | `WebSearch` / `Task` 等 | 其余工具 | 走默认工具卡片渲染 |

### 5.5 `AgentSession` 运行期协同规则

- **系统提示词去重**：外部 CLI 自身会自动加载项目根目录的 `AGENTS.md` / `CLAUDE.md`。CLI 模式下**不发送** Pi 默认内置工具说明与重复的上下文文件，只透传用户显式指定的 `--system-prompt` / `--append-system-prompt`。
- **Compaction 与 Auto-Retry**：[AgentSession.handlePostRunRecovery](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/runtime/AgentSession.kt) 检查当前后端 `capabilities.managesOwnCompaction`，为 `true` 时关闭 Pi 本地自动压缩与 HTTP 重试；手动 `/compact` 在支持原生压缩的驱动（Codex）上调用 `thread/compact/start`，其余驱动按需提示或执行交接重建。
- **Steering 与 Follow-Up**：Codex `app-server` 通过 `AgentTurnController.trySteer` 实时送入 `turn/steer`；Claude 与 AGY 在当前回合结束后自动排空 `steeringQueue` / `followUpQueue` 触发下一轮。
- **MCP 协作模式**：支持 `cliBackends.mcpMode`：
  - `inherit`（默认）：沿用外部 CLI 自身已配置的 MCP 服务器。
  - `merge-pi`：将已受信任的 Pi `mcp.json` 导出为会话级配置，透传至 ACP `session/new.mcpServers`、Claude `--mcp-config` 或 Codex `config` 覆盖。
- **统计与费用展示**：映射各 CLI 回报的 `input`/`output`/`cacheRead`/`cacheWrite`/`reasoning` token 数；订阅模式下 `cost` 默认记为 `0.0`，状态栏与 `/stats` 标注 `[CLI]`。

---

## 6. 进程池、安全边界与 Windows 工程规范

### 6.1 `CliProcessPool` 与四阶段关闭

每个 `AgentSession` 持有一个 `CliProcessPool`，在 `AgentSession.close()` 与 JVM ShutdownHook 中统一释放：

- **复用键**：`ProcessKey(providerId, normalizedCwd, configFingerprint)`。`configFingerprint` 包含可执行文件路径、额外参数、环境策略及需在启动参数中固化的配置（如 Claude 的 `permissionMode`、`mcpConfigHash`、`systemPromptHash`）。
- **空闲回收**：默认 10 分钟无活动（`idleTimeoutMs = 600_000L`）自动关闭后台子进程，下轮请求到来时按 `CliSessionBinding` 透明重连恢复。
- **异常自愈边界**：若常驻进程在闲置期间断开，下轮发请求前透明重启并恢复；若崩溃发生在工具已经开始执行之后，**禁止自动重放**（防止重复执行写盘或命令），直接返回带最近 16 KiB `stderr` 摘要的 `StopReason.ERROR`。
- **四阶段销毁顺序**：
  1. 发送协议级软中断（`turn/interrupt` / `control_request:interrupt` / `session/cancel`），等待 `1500 ms`。
  2. 关闭子进程 `stdin` 触发 EOF，等待 `500 ms`。
  3. 遍历销毁进程树（JVM 使用 `process.toHandle().descendants().forEach { it.destroy() }` + 主进程 `destroy()`），等待 `2000 ms`。
  4. 仍未退出则对后代与主进程执行 `destroyForcibly()`。

### 6.2 防误计费环境变量清洗（`CliEnvSanitizer`）

当 `envPolicy == CliEnvPolicy.SUBSCRIPTION_ONLY`（默认）时，启动子进程前按以下规则清洗环境副本：

| 目标后端 | 默认剥离的变量 | 原因 |
| --- | --- | --- |
| `codex-cli` | `OPENAI_API_KEY`、`OPENAI_BASE_URL`、`OPENAI_ORG_ID`、`OPENAI_PROJECT`、`CODEX_API_KEY` | 防止绕过 ChatGPT 订阅改走 OpenAI API 扣费 |
| `claude-cli` | `ANTHROPIC_API_KEY`、`ANTHROPIC_AUTH_TOKEN`、`ANTHROPIC_BASE_URL`、`CLAUDE_API_KEY`、`CLAUDECODE`、`CLAUDE_CODE_ENTRYPOINT` | 防止绕过 Claude 订阅扣费，并避免触发嵌套会话拒绝启动 |
| `agy-cli` | `GEMINI_API_KEY`、`GOOGLE_API_KEY`、`GOOGLE_CLOUD_API_KEY`、`GOOGLE_GENAI_USE_VERTEXAI` | 防止干扰个人或 Team 订阅账号路由 |

同时始终注入输出卫生变量：`NO_COLOR=1`、`FORCE_COLOR=0`、`CLICOLOR=0`、`TERM=dumb`、`PYTHONUTF8=1`，避免 ANSI 转义码污染 JSONL 流或 Windows 编码乱码。用户显式配置的 `extraEnv` 在清洗之后注入。

### 6.3 项目信任安全红线（复用 `ProjectTrustStore`）

遵循 [ProjectTrust.kt](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/resources/ProjectTrust.kt) 的信任边界：

1. **禁止项目级劫持 CLI 配置**：仓库内 `<cwd>/.pi/settings.json` 中的 `cliBackends` 高危字段一律忽略（即使该仓库已标记 trusted），包括 `command`、`extraArgs`、`extraEnv`、`permissionPolicy`、`envPolicy`。上述字段只能来自全局 `~/.pi/agent/settings.json` 或当次命令行参数。
2. **禁止 Shell 拼接**：所有子进程全部通过参数数组启动（`ProcessBuilder(List<String>)` / `spawn(cmd, args, { shell: false })`），禁止字符串拼接。
3. **非交互审批防挂死**：当用户显式设置 `--cli-permission ask` 且处于无 UI 环境（`PrintMode` / `uiContext.hasUi == false`）时，审批回调必须安全拒绝（Fail-Closed）并给出明确诊断，绝不无限阻塞。

### 6.4 Windows 专项工程规范

- **`.cmd` Shim 直接解析**：复用并增强 [StdioTransport.jvm.kt](../pi-mcp/src/jvmMain/kotlin/dev/pi/mcp/transport/StdioTransport.jvm.kt) 的 `PATHEXT` 查找。当命中 npm 生成的 `.cmd` 包装脚本（常见于 `claude.cmd`）时，优先解析其中指向的 `node.exe` 与 `.js` 入口直接启动，避开 `cmd.exe` 的参数转义、信号吞没与孤儿进程问题。
- **全量载荷走 `stdin`**：所有 Prompt 与 JSON 控制消息统一经 UTF-8 `stdin` 传输，彻底规避 Windows 32 KiB 命令行长度上限。
- **临时文件权限与清理**：传给 Codex 的临时图片文件与传给 Claude 的临时 `mcp-config.json` 使用受限权限写入，并在回合 `finally` 或进程关闭时清理。

---

## 7. CLI 参数、配置 Schema 与交互界面

### 7.1 命令行参数（[CliArgs.kt](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/cli/CliArgs.kt)）

| 参数 / 子命令 | 取值 | 说明 |
| --- | --- | --- |
| `--cli <name>` | `codex \| claude \| agy` | 快捷选择对应 CLI 后端及默认模型（等价 `--provider <name>-cli`） |
| `--cli-permission <policy>` | `auto \| accept-edits \| ask \| plan \| yolo` | 覆盖本次运行的审批策略（默认 `auto`） |
| `--cli-protocol <mode>` | `auto \| primary \| fallback` | 指定协议模式（默认 `auto`，常驻协议握手失败时可降级） |
| `--keep-api-env` | 布尔开关 | 关闭默认 API Key 环境变量剥离，保留宿主环境变量 |
| `pi cli status [--json]` | — | 探测 `codex` / `claude` / `agy` 安装路径、版本、登录态与协议可用性 |
| `pi cli models [name]` | — | 列出各 CLI 后端动态发现的模型清单 |
| `pi auth login <name>-cli` | `codex-cli \| claude-cli \| agy-cli` | 继承 TTY 拉起官方登录流程（`codex login` / `claude login` / `agy login`） |

### 7.2 全局配置文件（`~/.pi/agent/settings.json`）

在 [SettingsManager.kt](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/resources/SettingsManager.kt) 的 `PiSettings` 中新增可选字段 `cliBackends`（兼容现有 `decodeSettingsTolerant` 容错解码，且仅从全局配置读取高危字段）：

```json
{
    "defaultProvider": "agy-cli",
    "defaultModel": "gemini-4-neon-high",
    "cliBackends": {
        "permissionPolicy": "auto",
        "envPolicy": "subscription-only",
        "mcpMode": "inherit",
        "idleTimeoutMs": 600000,
        "handoffMaxChars": 24000,
        "codex": {
            "enabled": true,
            "command": "codex",
            "protocol": "auto",
            "extraArgs": [],
            "extraEnv": {}
        },
        "claude": {
            "enabled": true,
            "command": "claude",
            "protocol": "auto",
            "disallowedTools": [],
            "extraArgs": [],
            "extraEnv": {}
        },
        "agy": {
            "enabled": true,
            "command": "agy",
            "protocol": "auto",
            "extraArgs": [],
            "extraEnv": {}
        },
        "customAcp": {}
    }
}
```

### 7.3 TUI 与 RPC 交互集成

- **`/model` 选择器与 `--list-models`**：CLI 模型带 `[cli]` 标签与就绪星标 `*`，与 API/OAuth 模型统一过滤和切换。
- **状态栏与 Inspector**：激活 CLI 模型时，在状态栏展示 `codex-cli/<model> · cli:auto`（或当前策略），在 `/tools` 面板标注工具由对应 CLI 托管。
- **新增 `/cli` 斜杠命令**：查看三个 CLI 后端探测状态、当前绑定的 `remoteSessionId`、协议类型，并支持运行期切换策略（`/cli permission auto|accept-edits|ask|plan`）。
- **审批弹窗复用**：当策略设为 `ask` 或 `accept-edits` 时，通过 `session.uiContext.select` 在 TUI 弹出选择窗，或在 `RpcMode` 自动转为标准 `extension_ui_request` 交给下游客户端。

---

## 8. 文件改动清单

### 8.1 新建文件（`:pi-cli-backend` 模块）

| 路径 | 职责 |
| --- | --- |
| `pi-cli-backend/build.gradle.kts` | KMP 模块构建配置（9 targets，依赖 `:pi-agent-core`、`:pi-ai`、`:pi-schema`） |
| `pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/config/CliBackendConfig.kt` | 策略枚举与配置数据类 |
| `pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/config/CliEnvSanitizer.kt` | API Key 剥离、防嵌套与 UTF-8 输出清洗 |
| `pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/process/StdioLineProcess.kt` | 跨平台双向行流子进程抽象与 `expect` 工厂 |
| `pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/process/NdjsonLineReader.kt` | 有界行解析器与 16 KiB `stderr` 环形缓冲区 |
| `pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/process/JsonRpcStdioClient.kt` | 全双工 JSON-RPC 客户端（支持 Codex 无版本字段与标准 2.0） |
| `pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/process/CliProcessPool.kt` | 常驻进程池、并发互斥、空闲回收与四阶段销毁 |
| `pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/driver/CliDriver.kt` | 统一驱动接口与审批/探测/回合模型 |
| `pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/driver/CodexAppServerDriver.kt` | Codex `app-server --stdio` 驱动与 `exec --json` 降级 |
| `pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/driver/CodexExecJsonlParser.kt` | `codex exec --json` 事件解析器 |
| `pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/driver/ClaudeStreamJsonDriver.kt` | Claude `stream-json` 双向协议驱动 |
| `pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/driver/AcpProtocol.kt` | 标准 ACP JSON-RPC 2.0 编解码 |
| `pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/driver/AcpCliDriver.kt` | 通用 ACP 客户端驱动基类 |
| `pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/driver/AgyCliDriver.kt` | AGY 后端（`agy acp --stdio` + `agy models` + `stream-json` 降级） |
| `pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/session/CliSessionBinding.kt` | 外部会话绑定模型与读写契约 |
| `pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/session/CliHandoffBuilder.kt` | 跨后端与分支漂移的交接上下文构造 |
| `pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/session/CliTurnExecutor.kt` | `AgentTurnExecutor` 实现与路由分发 |
| `pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/session/CliBackendRegistry.kt` | 注册中心、探测缓存、模型聚合与清理 |
| `pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/normalize/CliToolNormalizer.kt` | 三大 CLI 工具事件与 Diff 归一化 |
| `pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/normalize/CliEventAssembler.kt` | 标准 `AgentEvent` 闭合状态机 |
| `pi-cli-backend/src/jvmMain/kotlin/dev/pi/cli/process/StdioLineProcess.jvm.kt` | JVM 子进程实现（Windows `PATHEXT`/`.cmd` shim 与进程树清理） |
| `pi-cli-backend/src/{macos,linux,mingw,js,android,ios}Main/.../StdioLineProcess.*.kt` | 其余 KMP 平台实现与降级 stub |

### 8.2 现有文件修改

| 路径 | 修改内容 |
| --- | --- |
| [settings.gradle.kts](../settings.gradle.kts) | 注册 `:pi-cli-backend` |
| [build.gradle.kts](../build.gradle.kts) | 将 `:pi-cli-backend` 加入 `allKmpModules`，新增 `testCli` |
| [pitest.cmd](../pitest.cmd) | 新增 `pitest cli` 并在 `-k` 过滤列表中包含 `:pi-cli-backend` |
| [AiTypes.kt](../pi-ai/src/commonMain/kotlin/dev/pi/ai/model/AiTypes.kt) | 新增 `KnownApi.CLI_*`、`KnownProvider.*_CLI`、`Model.isCliBackend` |
| [AuthTypes.kt](../pi-ai/src/commonMain/kotlin/dev/pi/ai/auth/AuthTypes.kt) | 新增 `AuthType.CLI_DELEGATED` |
| [ModelCatalog.kt](../pi-ai/src/commonMain/kotlin/dev/pi/ai/model/ModelCatalog.kt) | 预置 CLI 兜底模型目录与动态 ID 解析 |
| [AuthManager.kt](../pi-ai/src/commonMain/kotlin/dev/pi/ai/auth/AuthManager.kt) | 新增 `codex-cli` / `claude-cli` / `agy-cli` 别名解析 |
| [AgentTypes.kt](../pi-agent-core/src/commonMain/kotlin/dev/pi/agent/AgentTypes.kt) | 新增 `AgentTurnRequest`、`AgentTurnController`、`AgentTurnExecutor`、`LocalLoopTurnExecutor` |
| [Agent.kt](../pi-agent-core/src/commonMain/kotlin/dev/pi/agent/Agent.kt) | 接入可插拔 `turnExecutor`、实时 `steerLive` 与宽限软中断 |
| [pi-coding-agent/build.gradle.kts](../pi-coding-agent/build.gradle.kts) | 依赖 `projects.piCliBackend` |
| [SettingsManager.kt](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/resources/SettingsManager.kt) | 新增 `CliBackendsSettings`（严格仅从全局配置加载高危字段） |
| [CliArgs.kt](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/cli/CliArgs.kt) | 新增 `--cli`、`--cli-permission`、`--cli-protocol`、`--keep-api-env` |
| [AuthCli.kt](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/cli/AuthCli.kt) | 集成 CLI 后端状态检查与官方登录命令委派 |
| [PiSdk.kt](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/sdk/PiSdk.kt) | 装配 `RoutingAgentTurnExecutor`、`CliBackendRegistry`、审批桥接与 MCP 导出 |
| [AgentSession.kt](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/runtime/AgentSession.kt) | 持久化 `pi.cli.binding`、CLI 模式下跳过本地自动压缩、回收进程池 |
| [InteractiveMode.kt](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/modes/interactive/InteractiveMode.kt) | `/model` 徽章、状态栏标识、`/cli` 命令、审批弹窗桥接 |
| [Main.kt](../pi-coding-agent/src/jvmMain/kotlin/dev/pi/coding/cli/Main.kt) | 分发 `pi cli status/models` 与透传 CLI 参数 |

---

## 9. 分波次实施计划与验证矩阵

### 9.1 实施波次

| 波次 | 范围 | 核心产出 | 验收门禁 |
| --- | --- | --- | --- |
| **Wave 1：核心切口与模块脚手架** | `settings.gradle.kts`、`build.gradle.kts`、`pitest.cmd`、`:pi-ai`、`:pi-agent-core`、新建 `:pi-cli-backend` | 常量与 `AgentTurnExecutor` 切口；9-target `:pi-cli-backend` 脚手架；`StdioLineProcess`（JVM 完整实现 + 其余目标编译通过）；`CliEnvSanitizer`；`JsonRpcStdioClient`；`CliProcessPool` | `pitest all` 全绿，现有 6 模块零回归 |
| **Wave 2：AGY（ACP）与 Codex（app-server）驱动** | `:pi-cli-backend` | `AcpProtocol`、`AcpCliDriver`、`AgyCliDriver`（含 `agy models` 解析与 `stream-json` 回退）；`CodexAppServerDriver`（含 `turn/steer`、`turn/interrupt`、`thread/fork` 与 `exec --json` 回退）；`CliToolNormalizer`；`CliEventAssembler` | 基于 `FakeStdioLineProcess` 的全量状态机、并发审批、中断与崩溃测试全绿 |
| **Wave 3：Claude 驱动与 `AgentSession` 全链路集成** | `:pi-cli-backend`、`:pi-coding-agent` | `ClaudeStreamJsonDriver`（双向 NDJSON + `control_request`）；`CliTurnExecutor`、`RoutingAgentTurnExecutor`、`CliSessionBinding` 4 路径同步与 `<pi_session_handoff>`；`CliArgs`、`SettingsManager`、`AuthCli`、`PiSdk`、`AgentSession` | 跨后端切换（API / Codex / Claude / AGY）、`/tree` 分叉回溯、`--resume`、防误计费、项目配置投毒拦截测试全绿 |
| **Wave 4：TUI / RPC 交互打磨与本机真机冒烟** | `:pi-coding-agent`、`jvmTest` | `/model` `[cli]` 徽章、状态栏、`/cli` 斜杠命令、审批弹窗与 RPC 透传、`ToolRenderers` Diff 联动 | `pitest all` 全绿 + 本机 `agy` 与 `codex` 真机端到端冒烟（流式输出、自动执行工具、多轮会话复用、`Esc` 软中断、退出无残留子进程） |

### 9.2 自动化与实测验证清单

1. **`commonTest`（零外部依赖，覆盖 JVM / Android Host / JS Node / MinGW Native）**：
   - `CliEnvSanitizerTest`：默认剥离三家 API Key 与 `CLAUDECODE`、`INHERIT` 保留原值、`extraEnv` 覆写顺序。
   - `JsonRpcStdioClientTest`：无 `jsonrpc` 字段与 2.0 双模式解析、请求进行中并发处理服务端反向 Request 不死锁、进程异常退出唤醒全部挂起请求。
   - `CodexAppServerDriverTest`：回放 `codex-cli 0.177.4` 协议帧（握手、`thread/start`、`turn/start`、`turn/steer`、`turn/interrupt`、`thread/fork(lastTurnId)`、`item/*`、`thread/tokenUsage/updated`、审批请求）。
   - `AcpCliDriverTest`：回放 ACP 协议帧（握手、`session/new` 含 `mcpServers`、`session/prompt`、`session/update` 思考/文本/工具、`session/request_permission`、`session/cancel`）以及 `agy models` 制表符输出解析。
   - `ClaudeStreamJsonDriverTest`：回放双向 NDJSON（`system/init`、`stream_event` 增量、`assistant` `tool_use`、`user` `tool_result`、`can_use_tool`、`interrupt`、`result` 用量与错误）。
   - `CliSessionSyncTest`：覆盖路径 A（精确命中）、A2（本地增量同步）、B（原生 fork）、C（跨后端 handoff 预算截断）、D（远端会话过期降级重连）。
   - `CliSettingsTrustTest`：验证受信任与未受信任仓库的 `.pi/settings.json` 均无法覆写 `command`、`extraArgs`、`permissionPolicy`、`envPolicy`。
2. **`jvmTest`（真实进程生命周期测试）**：
   - 验证 Windows `PATHEXT` 与 `.cmd` shim 解析、UTF-8 中文跨 chunk 分包、空闲超时回收、四阶段关闭后确认子进程树无残余。
3. **本机实测验收命令**：
   ```powershell
   # 跨平台自动化验证
   pitest all

   # 本机实测验证（需已安装并登录对应 CLI）
   pi cli status
   pi cli models agy
   pi --cli agy -p "总结 README.md"
   pi --cli codex -p "列出仓库顶级模块"
   pi --cli codex   # 进入 TUI 验证实时流式输出、工具卡片、/model 切到 agy-cli、Esc 软中断
   ```
