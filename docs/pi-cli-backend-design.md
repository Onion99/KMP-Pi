# KMP-Pi CLI 后端模式架构设计（定稿）

- 状态：定稿（可直接按波次实施）
- 适用版本：`kmp-pi` `0.1.0-kmp`
- 新增模块：`:pi-cli-backend`（包名 `dev.pi.cli`，Android 命名空间 `dev.pi.cli`，与仓库根目录未注册的遗留目录 `pi-cli/` 独立）
- 基线实测环境：`codex-cli 0.177.4`（通过 `codex app-server generate-json-schema` 校验 v2 Schema）、`agy 1.6.4`（通过 `agy --help`、`agy help acp`、`agy help login`、`agy models` 校验）、Claude Code CLI `stream-json` 双向控制协议

本文档定义在 `kmp-pi` 中新增独立 KMP 模块 `:pi-cli-backend` 的最终架构方案。该模块直接调用用户本机已订阅的官方平台 CLI（OpenAI `codex`、Anthropic `claude`、Google Antigravity `agy` 以及任意兼容 ACP 的外部代理），复用 `kmp-pi` 现有的 TUI、Print、JSON、RPC 前端、Pi v3 JSONL 树形会话、Skills、Prompt Templates 与 Kotlin SDK。

---

## 1. 背景、目标与已锁定决策

### 1.1 问题背景

对已经购买 ChatGPT Plus/Pro、Claude Pro/Max、Google AI Pro/Ultra 或 Workspace Team 订阅的用户，当前直连 HTTP API 与第三方 OAuth 路径存在三类限制：

1. 按量 API Key 与平台订阅额度隔离，高频编码会话产生重复付费。
2. 第三方 OAuth 客户端受模型白名单、客户端校验与协议变动影响。仓库现有 [GoogleAiUltraOAuth.kt](../pi-ai/src/commonMain/kotlin/dev/pi/ai/auth/GoogleAiUltraOAuth.kt) 需要单独审批的 Desktop OAuth Client 且仅限 Ultra 套餐，[OpenAiCodexResponsesApi.kt](../pi-ai/src/commonMain/kotlin/dev/pi/ai/api/OpenAiCodexResponsesApi.kt) 依赖私有请求头，[AuthManager.kt](../pi-ai/src/commonMain/kotlin/dev/pi/ai/auth/AuthManager.kt) 对 Anthropic 仅提供 API Key 路径。
3. 部分最新模型与聚合配额（如 `agy models` 实测返回的 `gemini-4-neon-xhigh`、`claude-opus-5-5-high`）只通过官方 CLI 开放。

官方平台 CLI（`codex`、`claude`、`agy`）均由厂商维护登录、自动续期、订阅路由、Prompt Cache 与工具沙箱，并提供机器可读的常驻双向 `stdio` 协议。

### 1.2 已锁定设计决策

1. **模块边界**：新增独立 9-target Gradle KMP 模块 `:pi-cli-backend`（包名 `dev.pi.cli`），与 `:pi-mcp` 并列，不向 `:pi-ai` 引入子进程或工作目录语义，也不把驱动与平台子进程代码堆入 `:pi-coding-agent`。
2. **核心切口**：保留 [Agent.kt](../pi-agent-core/src/commonMain/kotlin/dev/pi/agent/Agent.kt) 作为唯一内存状态所有者，仅在其内部抽出极简 `AgentTurnRunner` SPI（支持 `Prompt` 与 `Continue`，保持 `steer()` 与 `abort()` 同步签名兼容）。
3. **防误扣 API 余额**：默认采用 `CliEnvPolicy.SUBSCRIPTION_ONLY`，启动子进程前主动剥离三家厂商的 API Key 环境变量与嵌套防护变量，可通过 `--keep-api-env` 或全局设置 `envPolicy = "inherit"` 显式放行。
4. **分场景默认权限策略**：不强行对所有前端与三家平台套用单一无沙箱策略。交互式前端（TUI/RPC）默认 `ask` 弹窗审批，非交互 `-p` 模式默认 `accept-edits` 并对未决审批快速拒绝（Fail-Closed），未信任项目默认收紧至只读沙箱；同时支持通过 `--cli-permission auto`、全局 `settings.json` 或 `/cli permission` 切换为 `auto`、`plan`、`yolo`。
5. **双通道容错**：三家后端均以常驻双向协议为主通道，并保留单轮/流式降级通道（`codex exec --json`、Claude 单轮 `stream-json`、`agy -p stream-json`），避免上游实验协议变更导致彻底不可用。
6. **交付顺序**：先落地底座、SPI 与本机可实测的 `agy`（ACP）与 `codex`（`app-server`），再补齐 `claude`（`stream-json`）驱动、会话同步与 TUI/RPC 全链路。

### 1.3 一期非目标

- 不读取、解密或复用 `~/.codex/`、`~/.claude/`、`~/.gemini/antigravity-cli/` 下的私有凭证文件；登录与状态检查一律委派官方 CLI 子命令。
- 不把外部 CLI 伪装成无状态 HTTP Completion 端点去驱动 Pi 本地 `BuiltInTools`。
- 一期不拦截外部 CLI 内部工具去回调 Pi 进程内的 Kotlin `customTools` 与 `beforeToolCall` / `afterToolCall` 钩子（协议层保留 MCP 入口，供二期按需接入本地环回 MCP Bridge）。
- 不破坏现有 API/OAuth 链路、Pi v3 JSONL 磁盘格式以及全部 9 个 KMP 编译目标。

---

## 2. 总体架构与模块边界

### 2.1 切口选择

核查仓库代码可知：

- [InteractiveMode.kt](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/modes/interactive/InteractiveMode.kt)、[PrintMode.kt](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/modes/PrintMode.kt)、[RpcMode.kt](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/modes/RpcMode.kt) 与 [Main.kt](../pi-coding-agent/src/jvmMain/kotlin/dev/pi/coding/cli/Main.kt) 全部只消费 [AgentSession.kt](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/runtime/AgentSession.kt) 及其 `AgentSessionEvent` 流。
- [Agent.kt](../pi-agent-core/src/commonMain/kotlin/dev/pi/agent/Agent.kt) 已集中维护 `MessageHistory`（支撑 `AgentSession.getSessionStats()` 的 O(1) 增量统计）、O(1) 热路径 `stateFlow`、`steeringQueue`、`followUpQueue`、`CoroutineStart.LAZY` 防竞态取消锁、`handleRunFailure` 成对事件兜底与 `idleSignal`。
- 全仓库仅测试文件 `Batch4RegressionTest.kt` 直接访问 `session.agent.messages`。

对比三种切口：

- **否决 `:pi-ai` 的 `ApiStreamProvider`**：官方 CLI 自带工具循环与会话状态，放入 [ApiProvider.kt](../pi-ai/src/commonMain/kotlin/dev/pi/ai/api/ApiProvider.kt) 会造成工具双重执行或 TUI 工具卡片失明、击穿 Prompt Cache，并把子进程与工作目录污染进纯协议层 `:pi-ai`。
- **否决在 `AgentSession` 外包一层 `AgentRuntime` 替换 `Agent`**：CLI 运行时会被迫重写 `Agent` 的全部并发状态机与队列逻辑，跨后端 `/model` 切换需在多个运行时之间同步历史与代理 `StateFlow`，且破坏 `AgentSession.agent` 公开类型。
- **采纳在 `Agent` 内部抽出 `AgentTurnRunner`**：`Agent` 保持为全部会话内存态的唯一所有者。原有路径由 `LocalLoopTurnRunner` 零改动承载，CLI 路径由 `:pi-cli-backend` 的 `CliTurnRunner` 驱动子进程并产出标准 `AgentEvent` 流，由 `RoutingAgentTurnRunner` 按 `model.api` 热分发。

### 2.2 分层架构图

```mermaid
flowchart TD
	UI["InteractiveMode / PrintMode / RpcMode / Kotlin SDK"]
	Session["AgentSession (:pi-coding-agent)"]
	Agent["Agent (:pi-agent-core, 单一状态所有者)"]
	Router["RoutingAgentTurnRunner (:pi-coding-agent)"]
	Local["LocalLoopTurnRunner (runAgentLoop + :pi-ai)"]
	CliRunner["CliTurnRunner (:pi-cli-backend)"]
	Pool["CliProcessPool (:pi-cli-backend)"]
	Codex["CodexCliDriver (app-server / exec)"]
	Claude["ClaudeCliDriver (stream-json / oneshot)"]
	Agy["AgyCliDriver via AcpCliDriver (acp / stream-json)"]
	Proc["StdioLineProcess (KMP expect/actual)"]

	UI --> Session
	Session --> Agent
	Agent --> Router
	Router -->|"HTTP or SDK api"| Local
	Router -->|"cli-* api"| CliRunner
	CliRunner --> Pool
	Pool --> Codex
	Pool --> Claude
	Pool --> Agy
	Codex --> Proc
	Claude --> Proc
	Agy --> Proc
```

### 2.3 与前端模式的正交性

[CliArgs.kt](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/cli/CliArgs.kt) 中的 `--mode` 表示前端交互形态（`tui | text | json | rpc`）。CLI 后端属于 Provider 与执行引擎维度，两者正交组合：

- `pi --cli codex`：在 Pi TUI 中驱动 Codex CLI。
- `pi --cli agy -p "总结 README.md"`：在 Print 文本模式驱动 AGY CLI。
- `pi --cli claude --mode json "检查构建脚本"`：输出标准 Pi JSONL 事件流。
- `pi --cli codex --mode rpc`：将 Codex CLI 暴露为标准 Pi RPC JSONL 服务。
- 会话中途执行 `/model` 可在直连 API、OAuth、`codex-cli`、`claude-cli`、`agy-cli` 之间热切换，不重建 `Agent`，不断开 `stateFlow`。

### 2.4 模块依赖与 KMP 平台支持矩阵

`:pi-cli-backend` 只依赖 `:pi-agent-core`、`:pi-ai`、`:pi-schema`、Coroutines 与 Serialization，**不依赖 `:pi-coding-agent`、`:pi-tui`、`:pi-mcp` 和 Ktor**。不直接复用 `:pi-mcp` 的 `JsonRpcMessage` 解析器，原因是实测 `codex app-server` 的线协议不携带 `"jsonrpc": "2.0"` 字段，且 Claude 使用非 JSON-RPC 的纯 NDJSON。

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

全平台编译与运行矩阵（对齐 [pi-agent-core/build.gradle.kts](../pi-agent-core/build.gradle.kts) 全部 9 个 KMP Target）：

| KMP Target | `StdioLineProcess` 实现 | 本地 CLI 可用性 |
| --- | --- | --- |
| `jvm`（Windows / macOS / Linux） | `ProcessBuilder` + `PATHEXT` + npm `.cmd` shim 直解 `node.exe` + `ProcessHandle.descendants()` 进程树清理 | 完整支持（Wave 1 首期落地） |
| `macosArm64` / `linuxX64` | POSIX `pipe` + `fork`/`execvp` + 独立进程组 `kill(-pgid)` | 完整支持（Wave 1 先提供可编译 stub，后续按 `:pi-mcp` 模式补齐） |
| `mingwX64` | Win32 `CreatePipe` + `CreateProcessW` + Job Object | 完整支持（同上） |
| `js`（Node.js） | `child_process.spawn(..., { shell: false })` | Node.js 支持；Browser 返回 `isSupported = false` |
| `android` | 真机返回 `isSupported = false`；`androidHostTest` 走 JVM 测试 | 安全降级，`/model` 自动隐藏 CLI 模型 |
| `iosArm64` / `iosSimulatorArm64` / `iosX64` | 沙箱不支持外部进程，`isSupported = false` | 安全降级，零编译错误 |

Gradle 与测试入口同步改动：

1. [settings.gradle.kts](../settings.gradle.kts)：新增 `include(":pi-cli-backend")`。
2. [build.gradle.kts](../build.gradle.kts)：将 `":pi-cli-backend"` 加入 `allKmpModules`，新增聚合任务 `testCli`（运行 `:pi-cli-backend:jvmTest` 与 `:pi-coding-agent:jvmTest` 中的 CLI 集成测试）。
3. [pitest.cmd](../pitest.cmd)：新增 `pitest cli` 快捷入口，并在 `:filter`（`pitest -k`）中加入 `:pi-cli-backend:jvmTest`。
4. [pi-coding-agent/build.gradle.kts](../pi-coding-agent/build.gradle.kts)：`commonMain.dependencies` 增加 `api(projects.piCliBackend)`。

---

## 3. 核心契约与 Kotlin 类型设计

### 3.1 `:pi-ai` 最小增量

不引入任何子进程或 IO 依赖，仅补充标识符、认证枚举与目录解析规则：

- [AiTypes.kt](../pi-ai/src/commonMain/kotlin/dev/pi/ai/model/AiTypes.kt)：

```kotlin
public object KnownApi {
	// ... 既有常量 ...
	public const val CLI_CODEX: String = "cli-codex"
	public const val CLI_CLAUDE: String = "cli-claude"
	public const val CLI_AGY: String = "cli-agy"
	public const val CLI_ACP: String = "cli-acp"
}

public object KnownProvider {
	// ... 既有常量 ...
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
	- 每个 CLI Provider 预置 `default` 虚拟模型（`codex-cli/default`、`claude-cli/default`、`agy-cli/default`）并设为 `defaultModelIdByProvider` 默认项。选中 `default` 时不传 `-m`/`--model`，直接沿用本机 CLI 的订阅默认模型，并在回合收到首帧或结果帧后将真实模型名写入已有的 `AssistantMessage.responseModel`。
	- 同时预置离线兜底主力模型（`cost = ModelCost(0.0, 0.0, 0.0, 0.0)`），启动后由 `CliBackendRegistry.discoverModels()` 异步刷新，不阻塞冷启动。
	- `defaultApiForProvider` 与 `defaultBaseUrlForProvider`（返回 `""`，与现有 `GOOGLE_VERTEX` 一致）支持 `ModelRegistry.resolve("codex-cli/<any-id>")` 动态解析未预置的新模型 ID。
	- `ModelRegistry.getPreferredAvailableModel()` 保持优先已有认证的远程 API/OAuth Provider；仅当用户显式指定 `--cli`/`--provider`、`settings.json` 默认指向 CLI、或无任何可用 API/OAuth 凭据而本机 CLI 已就绪时，自动选用 CLI 模型。
- [AuthManager.kt](../pi-ai/src/commonMain/kotlin/dev/pi/ai/auth/AuthManager.kt)：`resolveProviderId` 仅把显式带 `-cli` 的别名（`codex-cli`、`claude-cli`、`agy-cli`、`antigravity-cli`、`acp-cli`）映射到 CLI Provider，不抢占既有的 `codex`（`openai-codex`）和 `claude`（`anthropic`）。

### 3.2 `:pi-agent-core` 最小 SPI（与同步 `steer`/`abort` 严格兼容）

在 [AgentTypes.kt](../pi-agent-core/src/commonMain/kotlin/dev/pi/agent/AgentTypes.kt) 新增以下契约：

```kotlin
public data class RuntimeCapabilities(
	val executesToolsExternally: Boolean = false,
	val managesOwnCompaction: Boolean = false,
	val managesOwnRetries: Boolean = false,
	val supportsLiveSteer: Boolean = false,
	val supportsGracefulInterrupt: Boolean = false,
	val supportsSessionResume: Boolean = false,
	val supportsSessionFork: Boolean = false,
	val supportsTurnLevelFork: Boolean = false,
	val supportsNativeCompact: Boolean = false,
	val supportsImages: Boolean = true,
	val supportsMcpPassthrough: Boolean = false,
) {
	public companion object {
		public val LOCAL_DEFAULT: RuntimeCapabilities = RuntimeCapabilities()
	}
}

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

public interface AgentTurnRunner {
	public fun capabilitiesFor(model: Model): RuntimeCapabilities = RuntimeCapabilities.LOCAL_DEFAULT

	public suspend fun run(
		request: AgentTurnRequest,
		emit: AgentEventSink,
	): List<AgentMessage>

	/**
	 * 非挂起实时插话钩子，由同步的 Agent.steer() 在 runActive == true 时调用。
	 * 若当前活跃后端支持运行中插话（如 Codex turn/steer），接管消息入队异步投递并返回 true；
	 * 返回 false 时由 Agent 留存在 steeringQueue 中等待回合间隙排空。
	 */
	public fun tryDeliverLiveSteer(message: AgentMessage): Boolean = false

	public suspend fun close() {}
}

public class LocalLoopTurnRunner(
	private val streamFnProvider: () -> StreamFn,
) : AgentTurnRunner {
	override suspend fun run(
		request: AgentTurnRequest,
		emit: AgentEventSink,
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

[Agent.kt](../pi-agent-core/src/commonMain/kotlin/dev/pi/agent/Agent.kt) 的精确改动点：

1. `AgentOptions` 增加 `val turnRunner: AgentTurnRunner? = null`；为 `null` 时构造 `LocalLoopTurnRunner { this.streamFn }`。
2. 新增只读属性 `public val activeCapabilities: RuntimeCapabilities get() = effectiveRunner.capabilitiesFor(_model)`。
3. `prompt()` 与 `continueRun()` 统一委托给 `effectiveRunner.run(request, ::processEvent)`。
4. `steer(message)` 保持同步签名：当 `runActive` 为 `true` 时先调用 `effectiveRunner.tryDeliverLiveSteer(message)`，返回 `false` 时才进入 `steeringQueue.enqueue(message)`。
5. `abort()` 保持现有同步签名（设 `abortRequested = true` 并取消 `activeJob`），不引入挂起阻塞或泄露后台协程。优雅协议中断由 `CliTurnRunner.run()` 在捕获 `CancellationException` 后于 `withContext(NonCancellable)` 中执行（最多等待 1500 ms），既让 `AgentSession.abort()` 内的 `agent.waitForIdle()` 自然等待协议中断完成，又能保活常驻子进程。若优雅中断超时，强杀进程树并向上抛出 `CancellationException`，由 `Agent.handleRunFailure()` 闭合剩余事件。
6. 新增 `public suspend fun close() = effectiveRunner.close()`，由 `AgentSession.close()` 在 `NonCancellable` 块中调用。

### 3.3 `:pi-cli-backend` 包结构与核心类型

```text
pi-cli-backend/
├── build.gradle.kts
└── src/
	├── commonMain/kotlin/dev/pi/cli/
	│   ├── config/
	│   │   ├── CliBackendConfig.kt       # CliPermissionPolicy, CliEnvPolicy, CliProtocolMode, CliMcpMode, CliBackendsSettings
	│   │   └── CliEnvSanitizer.kt        # API Key 剥离、防嵌套、NO_COLOR/UTF-8 清洗
	│   ├── process/
	│   │   ├── StdioLineProcess.kt       # expect/actual 行级双向子进程与二进制探测
	│   │   ├── NdjsonLineReader.kt       # 有界单行缓冲 + 16 KiB stderr 环形尾部 + 可选 debug 日志落盘
	│   │   ├── JsonRpcStdioClient.kt     # 全双工 JSON-RPC 客户端（支持省略/保留 jsonrpc 字段与反向请求）
	│   │   └── CliProcessPool.kt         # 常驻进程复用池、回合互斥、空闲回收与四阶段销毁
	│   ├── driver/
	│   │   ├── CliDriver.kt              # CliDriver SPI、ProbeStatus、ApprovalRequest/Decision、Turn 模型
	│   │   ├── CodexAppServerDriver.kt   # codex app-server --stdio（含 codex exec --json 降级）
	│   │   ├── CodexExecJsonlParser.kt   # codex exec --json 回退解析器
	│   │   ├── ClaudeStreamJsonDriver.kt # claude stream-json 双向控制协议（含单轮降级）
	│   │   ├── AcpProtocol.kt            # 标准 ACP JSON-RPC 2.0 编解码
	│   │   ├── AcpCliDriver.kt           # 通用 ACP 客户端驱动基类
	│   │   └── AgyCliDriver.kt           # agy acp --stdio + agy models 动态发现 + agy stream-json 回退
	│   ├── session/
	│   │   ├── CliSessionBinding.kt      # 持久化于 CustomEntry("pi.cli.binding") 的锚点（含 lastTurnId）
	│   │   ├── CliHandoffBuilder.kt      # 跨后端切换与分支漂移的上下文交接与增量同步构造器
	│   │   ├── CliTurnRunner.kt          # AgentTurnRunner 实现与 RoutingAgentTurnRunner
	│   │   └── CliBackendRegistry.kt     # 注册中心、探测缓存、模型聚合与资源回收
	│   └── normalize/
	│       ├── CliToolNormalizer.kt      # 三家工具名、参数、Unified Diff 归一化到 Pi ToolRenderers
	│       └── CliEventAssembler.kt      # 保证成对闭合的 AgentEvent 与 Message 组装状态机
	├── jvmMain/kotlin/dev/pi/cli/process/StdioLineProcess.jvm.kt
	├── macosMain/ / linuxMain/ / mingwMain/ / jsMain/ / androidMain/ / iosMain/
	│   └── kotlin/dev/pi/cli/process/StdioLineProcess.<target>.kt
	├── commonTest/kotlin/dev/pi/cli/
	│   ├── FakeStdioLineProcess.kt
	│   ├── CliEnvSanitizerTest.kt
	│   ├── JsonRpcStdioClientTest.kt
	│   ├── CodexAppServerDriverTest.kt
	│   ├── ClaudeStreamJsonDriverTest.kt
	│   ├── AcpCliDriverTest.kt
	│   ├── CliSessionSyncTest.kt
	│   └── CliToolNormalizerTest.kt
	└── jvmTest/kotlin/dev/pi/cli/
		├── JvmStdioLineProcessTest.kt
		└── CliRealSmokeTest.kt
```

核心领域模型：

```kotlin
@Serializable
public enum class CliPermissionPolicy {
	@SerialName("ask") ASK,                   // 全部敏感动作经 ExtensionUiContext 弹窗确认
	@SerialName("accept-edits") ACCEPT_EDITS, // 工作区文件编辑自动通过，Shell 与越界命令确认
	@SerialName("auto") AUTO,                 // 工作区沙箱内自动执行（详见第 4 节三家映射与边界）
	@SerialName("plan") PLAN,                 // 只读探索与规划，禁止写入
	@SerialName("yolo") YOLO,                 // 显式跳过全部审批与沙箱
}

@Serializable
public enum class CliEnvPolicy {
	@SerialName("subscription-only") SUBSCRIPTION_ONLY,
	@SerialName("inherit") INHERIT,
}

@Serializable
public enum class CliProtocolMode {
	@SerialName("auto") AUTO,
	@SerialName("primary") PRIMARY,
	@SerialName("fallback") FALLBACK,
}

@Serializable
public enum class CliMcpMode {
	@SerialName("inherit") INHERIT,
	@SerialName("merge-pi") MERGE_PI,
}

public const val CLI_SESSION_BINDING_CUSTOM_TYPE: String = "pi.cli.binding"

@Serializable
public data class CliSessionBinding(
	val providerId: String,          // "codex-cli" | "claude-cli" | "agy-cli" | "acp-cli"
	val protocol: String,            // "codex-app-server" | "codex-exec-json" | "claude-stream-json" | "agy-acp" | "agy-stream-json"
	val remoteSessionId: String,     // Codex threadId / Claude session_id / ACP sessionId
	val lastTurnId: String? = null,  // Codex turnId，支撑 thread/fork 精确回合级分叉
	val syncedLeafEntryId: String,   // 对应 Pi SessionManager 树上的叶子 ID
	val cwd: String,
	val modelId: String,
)

public data class CliApprovalRequest(
	val requestId: String,
	val providerId: String,
	val kind: Kind,
	val title: String,
	val detail: String,
	val command: String? = null,
	val filePath: String? = null,
	val rawArguments: JsonObject = JsonObject(emptyMap()),
	val options: List<Option> = emptyList(),
) {
	public enum class Kind { COMMAND, FILE_CHANGE, PERMISSION, USER_INPUT }
	public data class Option(val id: String, val label: String, val effect: Effect)
	public enum class Effect { ALLOW_ONCE, ALLOW_SESSION, DENY_CONTINUE, DENY_ABORT }
}

public sealed interface CliApprovalDecision {
	public data class AllowOnce(val optionId: String? = null, val updatedInput: JsonObject? = null) : CliApprovalDecision
	public data class AllowForSession(val optionId: String? = null) : CliApprovalDecision
	public data class Deny(val reason: String? = null, val optionId: String? = null) : CliApprovalDecision
	public data class CancelTurn(val reason: String? = null, val optionId: String? = null) : CliApprovalDecision
	public data class TextAnswer(val answers: Map<String, String>) : CliApprovalDecision
}

public fun interface CliApprovalHandler {
	public suspend fun requestApproval(request: CliApprovalRequest): CliApprovalDecision
}

public interface CliDriver {
	public val providerId: String
	public val api: String
	public val capabilities: RuntimeCapabilities

	public suspend fun probeStatus(config: SingleCliBackendConfig): CliProbeStatus
	public suspend fun discoverModels(config: SingleCliBackendConfig): List<Model>
	public suspend fun executeTurn(
		request: CliTurnRequest,
		emit: AgentEventSink,
		onLiveSteerSink: ((suspend (AgentMessage) -> Boolean)?) -> Unit,
	): CliTurnOutcome

	public suspend fun compactSession(binding: CliSessionBinding, cwd: String): Boolean = false
	public suspend fun close()
}
```

### 3.4 全双工 `JsonRpcStdioClient`

Codex `app-server` 与 AGY `acp` 均采用全双工通信，服务端会在 `turn/start` 或 `session/prompt` 在途期间反向发起带 `id` 的服务端请求（权限审批、用户输入）。`JsonRpcStdioClient` 遵守四条约束：

1. **版本字段可配**：`includeJsonRpcVersion = false` 对应 `codex app-server`（不发送且不强制校验 `"jsonrpc": "2.0"`）；`includeJsonRpcVersion = true` 对应标准 ACP JSON-RPC 2.0。
2. **读写分离且读循环永不阻塞**：单一 `writeMutex` 串行写 `stdin`；读循环收到服务端反向 Request（同时含 `id` 和 `method`）时在独立子协程调用处理器并回写响应，防止等待用户操作审批弹窗期间阻塞流式通知或中断响应。
3. **可选原始线协议日志**：若配置 `--cli-debug-log <path>`，在读写边界追加带时间戳与方向标记（`->` / `<-`）的原始 NDJSON 行，便于排查上游 CLI 协议变更。
4. **故障快速传播**：底层进程 EOF 或读异常时，立即用 `CliProcessExitedException(exitCode, stderrTail)` 结束所有未决 `CompletableDeferred`。

---

## 4. 三大平台 CLI 协议接入规范

### 4.1 权限策略与分场景默认规则

当用户未通过 `--cli-permission` 或全局 `settings.json` 指定明确策略时，按运行环境与项目信任状态自动选择默认策略：

| 运行场景 | 默认策略 | 说明 |
| --- | --- | --- |
| 未信任工作区（`projectTrusted == false` 且无显式参数） | `PLAN` | 强制只读沙箱，防止恶意仓库诱导写入或执行命令 |
| 交互式前端（`TUI` / `RPC`，`uiContext.hasUi == true`，工作区已信任） | `ASK` | 敏感操作通过 `ExtensionUiContext` 弹窗或 RPC 询问；用户可通过 `/cli permission auto` 或全局配置改为自动 |
| 非交互前端（`-p` / `TEXT` / `JSON`，`uiContext.hasUi == false`，工作区已信任） | `ACCEPT_EDITS` | 避免挂起等待人工输入；文件编辑自动放行，若仍收到需确认的 Shell 审批则立即 Fail-Closed 并提示改用 `--cli-permission auto` 或 `yolo` |

用户显式配置全局 `"permissionPolicy": "auto"` 或传入 `--cli-permission auto` 时直接生效。

### 4.2 Codex CLI（`codex-cli`）

所有方法名、参数键、大小写与枚举值均对照本机 `codex-cli 0.177.4` 生成的 `JSONRPCRequest.json`、`JSONRPCResponse.json`、`ServerNotification.json`、`ServerRequest.json` 与 `v2/*.json` 核验。

#### 探测与模型发现

- 二进制探测：查找 `codex`（Windows 下经 `PATHEXT` 命中 npm `codex.cmd` shim，并直接解包启动底层 `node.exe`）。
- 认证探测：执行 `codex login status`，退出码为 `0` 判定 `READY`，否则 `NOT_AUTHENTICATED`；`pi auth login codex-cli` 继承 TTY 执行 `codex login`。
- 动态模型列表：常驻握手后分页调用 `model/list`（`cursor` / `nextCursor`），提取模型 ID、显示名、输入模态与支持的 `ReasoningEffort`。

#### 主通道：`codex app-server --stdio`

1. **线协议**：`JsonRpcStdioClient(includeJsonRpcVersion = false)`（实测 `JSONRPCRequest.json` 与 `JSONRPCResponse.json` 不含 `"jsonrpc"` 字段）。
2. **握手**：发送 Request `initialize`（`clientInfo = { name: "kmp-pi", version: PI_KMP_VERSION }`），收到响应后发送 Notification `initialized`。
3. **线程建立、续接与分叉**（`ThreadStartParams.sandbox` 为 kebab-case）：
	- 精确续接：`thread/resume`（`threadId`、`cwd`、可选 `model`、`approvalPolicy`、`approvalsReviewer`、`sandbox`）。
	- 历史节点分叉：`thread/fork`（`threadId`、可选 `lastTurnId` 实现精确回合分叉、`cwd`、可选 `model`、`approvalPolicy`、`approvalsReviewer`、`sandbox`）。
	- 新线程：`thread/start`（`cwd`、可选 `model`、`approvalPolicy`、`approvalsReviewer`、`sandbox`、仅在用户显式传入时设 `developerInstructions`、仅在 `mcpMode == MERGE_PI` 时通过 `config` 注入 MCP 服务器）。
	- `model.id == "default"` 时省略 `model` 字段，交由 Codex 使用账户默认模型。
4. **回合执行与控制**（`TurnStartParams.sandboxPolicy.type` 为 camelCase）：
	- 启动回合：`turn/start`（`threadId`、`input`、可选 `model`、`effort`、`cwd`、`approvalPolicy`、`approvalsReviewer`、`sandboxPolicy`）。
	- 图片附件：以受限权限写入临时文件传 `{"type":"localImage","path":"<tmp>"}`，回合 `finally` 块立即删除。
	- 实时插话：`turn/steer`（`threadId`、`expectedTurnId`、`input`）；若返回 `activeTurnNotSteerable`，退回 `steeringQueue` 等回合结束后续跑。
	- 优雅中断：`turn/interrupt`（`threadId`、`turnId`）。
	- 原生压缩：`thread/compact/start`（`threadId`），等待 `thread/compacted` 通知。

#### 权限策略映射（Codex）

实测 `codex-cli 0.177.4` 的 `AskForApproval` 仅允许 `"untrusted"`、`"on-request"`、`"never"`（及 `granular`），**不存在 `"on-failure"`**；且符合条件的 OpenAI 会话默认 `approvalsReviewer = "auto_review"`。因此需要人工弹窗审批的模式**必须显式传入 `approvalsReviewer = "user"`**：

| `CliPermissionPolicy` | `approvalPolicy` | `approvalsReviewer` | `Thread.sandbox` | `Turn.sandboxPolicy.type` | 行为说明 |
| --- | --- | --- | --- | --- | --- |
| `ASK` | `"untrusted"` | `"user"` | `"workspace-write"` | `"workspaceWrite"` | 非受信任命令与文件变更全部发 `ServerRequest` 桥接 `uiContext` |
| `ACCEPT_EDITS` | `"on-request"` | `"user"` | `"workspace-write"` | `"workspaceWrite"` | 工作区写自动放行；越界或高危命令回调 `uiContext` |
| `AUTO` | `"never"` | `"user"` | `"workspace-write"` | `"workspaceWrite"` | 工作区沙箱内全自动执行，无弹窗打断 |
| `PLAN` | `"never"` | `"user"` | `"read-only"` | `"readOnly"` | 只读沙箱，禁止写盘 |
| `YOLO` | `"never"` | `"user"` | `"danger-full-access"` | `"dangerFullAccess"` | 跳过审批与沙箱（需显式开启） |

服务端反向审批请求（`item/commandExecution/requestApproval`、`item/fileChange/requestApproval`、`item/permissions/requestApproval`、`item/tool/requestUserInput`）转交 `CliApprovalHandler`，按实测 Schema 回写 `{"decision": "accept" | "acceptForSession" | "decline" | "cancel"}` 或用户回答。

#### 通知事件到 Pi `AgentEvent` 映射（Codex）

| Codex `ServerNotification` | 映射后的 Pi 事件与字段 |
| --- | --- |
| `turn/started` | 记录 `turn.id`，发出 `TurnStart` |
| `item/reasoning/summaryTextDelta`、`item/reasoning/textDelta` | `MessageUpdate(ThinkingDelta)` |
| `item/agentMessage/delta` | `MessageUpdate(TextDelta)` |
| `item/started`（`commandExecution` / `fileChange` / `mcpToolCall` / `collabAgentToolCall` / `webSearch` / `imageView`） | 经 `CliToolNormalizer` 归一化后发出 `ToolCallStart/End` + `ToolExecutionStart` |
| `item/commandExecution/outputDelta`、`item/fileChange/outputDelta`、`item/fileChange/patchUpdated`、`item/mcpToolCall/progress` | `ToolExecutionUpdate`（实时刷新终端输出与 Diff 预览） |
| `item/completed`（工具类 item） | `ToolExecutionEnd` + `MessageStart/End(ToolResultMessage)` |
| `thread/tokenUsage/updated` | 将 `tokenUsage.last`（`inputTokens`、`cachedInputTokens`、`cacheWriteInputTokens`、`outputTokens`、`reasoningOutputTokens`、`totalTokens`）写入 `AssistantMessage.usage` |
| `turn/completed` | 按 `turn.status`（`completed` / `interrupted` / `failed`）映射 `StopReason`，记录 `lastTurnId`，闭合发出 `MessageEnd`、`TurnEnd`、`AgentEnd` |
| `error` | 产出 `StopReason.ERROR` 的 `AssistantMessage` 结束回合 |

#### 降级通道：`codex exec --json`

当 `protocol = FALLBACK` 或实验性 `app-server` 握手失败时自动降级为单轮 JSONL：

- 新会话：`codex exec --json -C <cwd> [-m <model>] -s <sandbox> [-c model_reasoning_effort=<effort>] [--skip-git-repo-check] [--ignore-rules] [-i <imgFile>...] -`（Prompt 全部经 `stdin` 传入）。
- 续会话：`codex exec resume --json <thread_id> [-m <model>] [-i <imgFile>...] -`。
- 解析 `thread.started`、`turn.started`、`item.started`/`item.updated`/`item.completed`、`turn.completed`、`turn.failed`。

---

### 4.3 Claude Code CLI（`claude-cli`）

#### 探测与模型发现

- 二进制探测：查找 `claude`（Windows 兼容 `claude.exe` 与 npm `claude.cmd` shim 直解）。
- 认证探测：执行 `claude auth status`（旧版本不支持时降级检查 `--version`）；`pi auth login claude-cli` 继承 TTY 执行 `claude auth login`（不支持该子命令时回退 `claude login`）。
- 模型清单：内置 `claude-cli/default` 以及 `claude-opus-4-6`、`claude-sonnet-4-6`、`claude-haiku-4-5`、`opus`、`sonnet`，支持 `-m claude-cli/<id>` 透传任意模型 ID。

#### 主通道：常驻双向 `stream-json` 控制协议

启动参数数组（不经 shell）：

```text
claude -p
	--input-format stream-json
	--output-format stream-json
	--verbose
	--include-partial-messages
	[--model <modelId>]
	[--effort <low|medium|high|max>]
	--permission-mode <default|acceptEdits|plan|bypassPermissions>
	[--permission-prompt-tool stdio]
	[--resume <session_id>]
	[--fork-session]
	[--append-system-prompt <extraPrompt> | --system-prompt <prompt>]
	[--mcp-config <tempMcpJsonPath>]
	[--disallowedTools <toolList>]
```

- 仅当 `permissionPolicy` 为 `ASK` 或 `ACCEPT_EDITS` 时附加 `--permission-prompt-tool stdio`，使 Claude 将待审批工具经 `control_request(can_use_tool)` 发往 `stdout`。
- **发送帧（Pi 写 `stdin` NDJSON）**：
	- 用户回合（原生内联 base64 图片，无需落临时文件）：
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
	- 优雅中断：
		```json
		{
			"type": "control_request",
			"request_id": "<uuid>",
			"request": { "subtype": "interrupt" }
		}
		```
	- 在线切换模型（免重启常驻进程）：
		```json
		{
			"type": "control_request",
			"request_id": "<uuid>",
			"request": { "subtype": "set_model", "model": "claude-sonnet-4-6" }
		}
		```
	- 审批响应（严格嵌套 `response` 包装结构）：
		```json
		{
			"type": "control_response",
			"response": {
				"subtype": "success",
				"request_id": "<request_id>",
				"response": { "behavior": "allow", "updatedInput": {} }
			}
		}
		```
		拒绝时内层 `response` 为 `{"behavior": "deny", "message": "<reason>", "interrupt": false}`。

#### 权限策略映射（Claude）

| `CliPermissionPolicy` | `--permission-mode` | `--permission-prompt-tool` | 说明 |
| --- | --- | --- | --- |
| `ASK` | `default` | `stdio` | 全部敏感工具经 `can_use_tool` 桥接 `uiContext` |
| `ACCEPT_EDITS` | `acceptEdits` | `stdio` | 文件编辑自动通过，Bash 等命令经 `can_use_tool` 询问（无 UI 时 Fail-Closed） |
| `AUTO` | `bypassPermissions` | 不传 | Claude Code CLI 在无头模式下不提供带沙箱且放行 Bash 的独立模式；状态栏显式标示 `cli:auto(unsandboxed)`，支持通过全局 `settings.json` 的 `disallowedTools` 收紧黑名单 |
| `PLAN` | `plan` | 不传 | 只读规划模式 |
| `YOLO` | `bypassPermissions` | 不传 | 显式跳过全部审批 |

#### 输出事件映射与单轮降级（Claude）

| Claude `stdout` NDJSON `type` | 映射行为 |
| --- | --- |
| `system`（`subtype = "init"`） | 提取权威 `session_id` 与真实 `model`（写入 `AssistantMessage.responseModel`） |
| `stream_event`（`content_block_start/delta/stop`） | 实时发出 `ThinkingStart/Delta/End`、`TextStart/Delta/End`、`ToolCallStart/Delta/End` |
| `assistant`（含 `tool_use`） | 对齐完整参数（不重复叠加已流式输出的文本）并发出 `ToolExecutionStart` |
| `user`（含 `tool_result`） | 按 `tool_use_id` 匹配并发出 `ToolExecutionEnd` + `ToolResultMessage` |
| `control_request`（`request.subtype = "can_use_tool"`） | 转发 `CliApprovalHandler` 并异步回写嵌套 `control_response` |
| `result` | 提取 `usage`（`input_tokens`、`output_tokens`、`cache_read_input_tokens`、`cache_creation_input_tokens`）、`is_error`、`session_id`，订阅模式下 `cost.total` 保持 `0.0`，封口发出 `MessageEnd`、`TurnEnd`、`AgentEnd` |

- **单轮降级**：当 `protocol = FALLBACK` 或双向控制协议握手失败时，回退至单轮 `claude -p --output-format stream-json --verbose --include-partial-messages [--resume <session_id>]`，Prompt 经 `stdin` 传入。
- 当 `permissionPolicy` 或 `mcpConfig` 变更导致启动参数不一致时，`CliProcessPool` 优雅关闭旧进程并以 `--resume <session_id>` 拉起新常驻进程。

---

### 4.4 Antigravity CLI（`agy-cli`）与通用 `AcpCliDriver`

所有子命令与参数均对照本机实测 `agy 1.6.4` 核验。

#### 探测与动态模型发现

- 二进制探测：查找 `agy`（Windows 命中 `agy.EXE`）。
- 认证探测：执行 `agy login --status`（实测退出码 `0` 表示已登录，`1` 表示未登录）；`pi auth login agy-cli` 继承 TTY 执行 `agy login`。
- 动态模型发现：异步执行 `agy models`（超时 5 秒，内存缓存 5 分钟，`/reload` 手动刷新，永不阻塞 TUI 首帧），按行解析 `<model_id>\t<display_name>`（本机实测返回 22 个条目，覆盖 `gemini-4-neon-{low,medium,high,xhigh}`、`gemini-4-carbon-*`、`gemini-helium-*`、`gemini-4-hydrogen-*`、`gemini-pro-orchestrator*`、`claude-opus-5-5-*`、`claude-sonnet-5-5-*`），并按后缀生成 `Model.thinkingLevelMap` 供 `Shift+Tab` 与 `--thinking` 切换。

#### 主通道：`agy acp --stdio`（复用通用 `AcpCliDriver`）

`AcpCliDriver` 实现标准 Agent Client Protocol JSON-RPC 2.0（`JsonRpcStdioClient(includeJsonRpcVersion = true)`），不硬编码 AGY 逻辑。用户在全局 `settings.json` 的 `cliBackends.customAcp` 中声明的其他 ACP 兼容命令（如 `gemini`、`opencode`、`codex-acp`）直接复用该驱动。

1. **握手**：发送 `initialize`（声明 `protocolVersion`、`clientInfo`、`clientCapabilities`；`fs`/`terminal` 回调能力默认 `false`，由外部 CLI 自行执行工具）。
2. **创建或恢复会话**：
	- 新会话：`session/new`（`cwd`、`mcpServers`），保存 `sessionId`。
	- 恢复会话：若 `initialize` 能力声明支持 `loadSession`，调用 `session/load(sessionId, cwd, mcpServers)`；否则走第 5 节的 `<pi_session_handoff>` 冷启接力。
	- 模型与推理档位：仅在 `model.id != "default"` 或思考等级非默认时调用 `session/set_model` / `session/set_config_option`。
3. **执行回合**：调用 `session/prompt(sessionId, prompt)`（原生支持 `text` 与 base64 `image` 块），等待返回 `stopReason`（`end_turn`、`max_tokens`、`cancelled`、`refusal`）。
4. **优雅中断**：发送 Notification `session/cancel(sessionId)`。

#### 权限策略映射（AGY / ACP）

本机 `agy help acp` 实测支持 `--sandbox`、`--dangerously-skip-permissions`、`--add-dir`、`--stdio`。为消除与 Codex 的沙箱不对称，`AUTO` 保留 `--sandbox` 终端限制，仅 `YOLO` 同时去掉 `--sandbox`：

| `CliPermissionPolicy` | `agy acp` 附加标志 | `session/request_permission` 回调策略 |
| --- | --- | --- |
| `ASK` | 无 | 全部请求转交 `CliApprovalHandler` 弹窗或 RPC 审批 |
| `ACCEPT_EDITS` | 无 | `kind` 为 `read`/`edit`/`search` 自动 `allow_once`；`execute`/`delete` 走 `CliApprovalHandler`（无 UI 时 Fail-Closed） |
| `AUTO` | `--sandbox --dangerously-skip-permissions` | 保留终端沙箱并自动放行工作区动作；若仍收到请求则选 `allow_once` |
| `PLAN` | `--sandbox` | 仅放行 `read`/`search`/`think`，写与执行返回 `reject_once` |
| `YOLO` | `--dangerously-skip-permissions` | 显式跳过全部审批与终端沙箱 |

#### ACP `session/update` 到 Pi `AgentEvent` 映射

| ACP `sessionUpdate` | 映射后的 Pi 事件 |
| --- | --- |
| `agent_thought_chunk` | `MessageUpdate(ThinkingDelta)` |
| `agent_message_chunk` | `MessageUpdate(TextDelta)` |
| `tool_call` | 结合 `kind`、`title`、`rawInput` 归一化后发出 `ToolCallStart/End` + `ToolExecutionStart` |
| `tool_call_update`（`in_progress`） | 发出 `ToolExecutionUpdate` |
| `tool_call_update`（`completed` / `failed`） | 发出 `ToolExecutionEnd` + `MessageStart/End(ToolResultMessage)` |
| `usage_update` | 更新 `AssistantMessage.usage` |
| `session/prompt` 响应 | 按 `stopReason` 封口发出 `MessageEnd`、`TurnEnd`、`AgentEnd` |

#### 降级通道：`agy -p --input-format stream-json --output-format stream-json`

当配置 `protocol = FALLBACK`、`--cli-protocol stream-json` 或 ACP 握手失败时，切换至 `agy 1.6.4` 实测支持的流式管道：

```text
agy -p
	--input-format stream-json
	--output-format stream-json
	[--model <modelId>]
	[--effort <none|low|medium|high|xhigh|max>]
	--mode <plan|accept-edits|auto>
	[--conversation <conversationId>]
	[--disable-slash-commands]
	[--sandbox]
	[--dangerously-skip-permissions]
	[--no-server]
	[--add-dir <dir>...]
```

该通道不支持逐次交互审批回调，启用时若用户策略为 `ASK`，状态栏与诊断提示会告知自动按 `accept-edits` 执行并建议切回 `acp` 获取交互审批。

---

## 5. 会话树同步、跨后端切换与 `AgentSession` 协同

### 5.1 单一真源与锚点持久化

- Pi [SessionManager.kt](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/session/SessionManager.kt)（v3 JSONL）始终是唯一真源。CLI 驱动产出的 `UserMessage`、`AssistantMessage`、`ToolResultMessage` 全部经 `Agent.processEvent()` 与 `AgentSession.bindAgentPersistence()` 正常落盘，因此 `/tree`、`/fork`、`/stats`、`--export`（HTML 导出）与 `--resume` 全部无差别可用。
- 每轮 CLI 回合成功结束后，`AgentSession` 追加一条 `CustomEntry(customType = "pi.cli.binding", data = CliSessionBinding)`，将 `syncedLeafEntryId` 锚定到刚落盘的最终消息节点 ID，并在 Codex 下同时记录 `lastTurnId`。

### 5.2 五路径同步状态机

每次 `CliTurnRunner.run()` 启动前，沿当前分支向上扫描执行确定性决策：

```mermaid
flowchart TD
	Start["准备执行 CLI 回合: 读取 currentLeafId 与 targetProvider"] --> Scan["沿当前分支查找最新同 provider 的 pi.cli.binding"]
	Scan -->|"未找到"| Cold["路径 C: 新建外部会话并按需注入 handoff"]
	Scan -->|"找到 binding"| CheckCwd{"binding.cwd == 当前 cwd?"}
	CheckCwd -->|"否"| Cold
	CheckCwd -->|"是"| CheckLeaf{"binding.syncedLeafEntryId == currentLeafId?"}
	CheckLeaf -->|"是"| Fast["路径 A: 精确命中, 直接复用 remoteSessionId 发本轮消息"]
	CheckLeaf -->|"否"| CheckFork{"锚点在当前分支祖先, 其后无跨模型消息且驱动支持 Fork?"}
	CheckFork -->|"是"| Fork["路径 B: 原生 Fork (Codex thread/fork 含 lastTurnId 或 Claude --fork-session)"]
	CheckFork -->|"否"| CheckDelta{"同后端仅有少量本地增量如 !bash 且支持 resume?"}
	CheckDelta -->|"是"| ResumeDelta["路径 A2: 复用 remoteSessionId 并前置紧凑增量块"]
	CheckDelta -->|"否"| Cold
	Fast --> Run["执行双向协议 Turn"]
	Fork --> Run
	ResumeDelta --> Run
	Cold --> Run
	Run -->|"远端返回 session 不存在或过期"| FallbackCold["路径 D: 自动降级路径 C 重试一次"]
	FallbackCold --> Commit
	Run -->|"成功"| Commit["追加新 pi.cli.binding 锚点"]
```

### 5.3 `<pi_session_handoff>` 上下文交接规范

仅在路径 C（跨后端切换、分支回溯无法原生 fork 或远端会话过期）触发一次：

1. 调用 `sessionManager.buildSessionContext()` 获取当前分支有效历史（自动尊重已有 `CompactionEntry` 与 `BranchSummaryEntry`）。
2. 组装紧凑的 `<pi_session_handoff>` 前缀：保留最近若干轮完整用户与助手正文；旧工具结果压缩为单行摘要（工具名、目标路径或命令、成败状态、最多前 20 行输出）。
3. 字符预算默认上限 `24_000` chars（可通过 `settings.json` 调整），超限时从最早消息裁剪并标注省略轮次。
4. 路径 A2（同后端夹杂 `!bash` 等少量本地条目）仅封装 `syncedLeafEntryId` 之后的增量消息为 `<pi_context_sync>`，保留外部 CLI 的 KV Cache。
5. 从 CLI 切回直连 API/OAuth 模式无需额外转换，因为全部归一化消息已落盘于 `SessionManager`。

### 5.4 工具归一化映射（`CliToolNormalizer`）

为直接复用 [ToolRenderers.kt](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/modes/interactive/ToolRenderers.kt) 的语法高亮、词级行内 Diff、行数统计与 Inspector 时间线，外部工具在发射 `ToolExecutionStart`/`Update`/`End` 前统一归一化，并在 `details["externalTool"]` 保留原始名：

| Pi 规范工具名 | Codex 来源 | Claude 来源 | AGY / ACP 来源 | 关键字段映射 |
| --- | --- | --- | --- | --- |
| `bash` | `commandExecution` | `Bash` | `run_command` / `kind=execute` | `args.command`、`details.exitCode` |
| `read` | `imageView` / 只读命令 | `Read` | `read_file` / `kind=read` | `args.path`、`args.offset`、`args.limit` |
| `edit` | `fileChange`（modify） | `Edit` / `MultiEdit` | `edit_file` / `kind=edit` | `args.path`、`details.diff` |
| `write` | `fileChange`（create） | `Write` | `write_file` | `args.path`、`args.content` |
| `grep` | 搜索类 action | `Grep` | `grep` / `kind=search` | `args.pattern`、`args.path`、`details.matchCount` |
| `find` | 文件匹配 action | `Glob` | `find_by_name` | `args.pattern`、`args.path`、`details.count` |
| `ls` | 列目录 action | `LS` | `list_dir` | `args.path`、`details.count` |
| `mcp__<srv>__<tool>` | `mcpToolCall` | `mcp__*` | `call_mcp_tool` | `details.server`、`details.tool` |
| `cli:<vendor>:<name>` | `webSearch` / `collabAgentToolCall` 等 | `WebSearch` / `Task` 等 | 其余工具 | 走 `ToolRenderers` 默认卡片渲染 |

### 5.5 `AgentSession` 运行期协同规则

- **系统提示词去重**：外部 CLI 自行扫描工作区的 `AGENTS.md` / `CLAUDE.md` 并携带各自工具说明。CLI 模式下**不发送** Pi 默认内置工具说明与重复的上下文文件，只透传用户显式传入的 `--system-prompt` / `--append-system-prompt`；输入框触发的 `/skill:<name>` 与 Prompt Templates 仍在 `AgentSession.expandUserInput()` 中展开为用户提示。
- **Compaction 与 Auto-Retry**：[AgentSession.handlePostRunRecovery()](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/runtime/AgentSession.kt) 检查 `agent.activeCapabilities.managesOwnCompaction` 与 `managesOwnRetries`，为 `true` 时跳过 Pi 侧溢出压缩与 HTTP 重试。手动 `/compact` 在支持原生压缩的驱动（Codex）上调用 `thread/compact/start`，其余驱动执行交接摘要重置。
- **Steering 与 Follow-Up**：Codex 主通道通过 `AgentTurnRunner.tryDeliverLiveSteer()` 实时发送 `turn/steer`；Claude 与 AGY 返回 `false`，由 `AgentSession.runPrompt()` 现有的 `while (!abortRequested && agent.pendingQueueCount() > 0) { agent.continueRun() }` 循环在回合结束后自动续跑。
- **MCP 协作模式**：支持 `cliBackends.mcpMode`：
	- `inherit`（默认）：使用外部 CLI 自身配置的 MCP 服务器。
	- `merge-pi`：将已受信任的 Pi `mcp.json` 导出为会话级配置，透传至 ACP `session/new.mcpServers`、Claude `--mcp-config` 或 Codex `config` 覆盖。
- **统计与费用显示**：记录 CLI 回报的 `input`、`output`、`cacheRead`、`cacheWrite`、`reasoning` token 数；订阅模式下 `cost` 默认记 `0.0`，状态栏与 `/stats` 标注 `[CLI · sub]`。

---

## 6. 进程池、安全边界与 Windows 工程规范

### 6.1 `CliProcessPool`、崩溃边界与四阶段销毁

每个 `AgentSession` 持有一个 `CliProcessPool`，在 `AgentSession.close()` 与 [Main.kt](../pi-coding-agent/src/jvmMain/kotlin/dev/pi/coding/cli/Main.kt) 的 JVM ShutdownHook 中统一释放：

1. **复用键**：`ProcessKey(providerId, normalizedCwd, configFingerprint)`。`configFingerprint` 覆盖二进制路径、`extraArgs`、`envPolicy`、`mcpMode` 以及必须在启动参数中固化的配置（如 Claude 的 `permissionMode`、`mcpConfigHash`、`systemPromptHash`）。支持在线换模的驱动（Codex `turn/start`、Claude `set_model`、ACP `session/set_model`）同 provider 换模型不重启进程。
2. **回合互斥与无锁中断**：每个常驻进程实例持有回合 `Mutex`，保证同时最多一个在途 turn；中断帧绕过回合锁直接写入 `stdin`。
3. **空闲回收**：默认 10 分钟无活动（`idleTimeoutMs = 600_000L`）自动关闭后台子进程，下轮请求到来时按 `pi.cli.binding` 透明重连恢复。
4. **崩溃自愈边界**：
	- 进程在发送本轮请求前已闲置断开：透明重启进程并自动重试一次。
	- 进程在工具已经开始执行后崩溃：**禁止自动重放**（防止重复写盘或重复执行破坏性命令），立即摘除坏进程并返回附带最近 16 KiB `stderr` 摘要的 `StopReason.ERROR`。
5. **四阶段关闭顺序**：
	1. 发送协议级软中断（`turn/interrupt` / `control_request:interrupt` / `session/cancel`），等待 `1500 ms`。
	2. 关闭子进程 `stdin` 触发 EOF，等待 `500 ms`。
	3. 遍历销毁进程树（JVM 使用 `process.toHandle().descendants().forEach { it.destroy() }` + 主进程 `destroy()`），等待 `2000 ms`。
	4. 仍未退出则对后代与主进程执行 `destroyForcibly()`。

### 6.2 防误计费环境变量清洗（`CliEnvSanitizer`）

当 `envPolicy == CliEnvPolicy.SUBSCRIPTION_ONLY`（默认）时，启动子进程前构造清洗后的环境副本：

| 目标后端 | 默认剥离的变量 | 原因 |
| --- | --- | --- |
| `codex-cli` | `OPENAI_API_KEY`、`OPENAI_BASE_URL`、`OPENAI_ORG_ID`、`OPENAI_PROJECT`、`CODEX_API_KEY` | 防止绕过 ChatGPT 订阅改走 OpenAI API 按量计费 |
| `claude-cli` | `ANTHROPIC_API_KEY`、`ANTHROPIC_AUTH_TOKEN`、`ANTHROPIC_BASE_URL`、`CLAUDE_API_KEY`、`CLAUDECODE`、`CLAUDE_CODE_ENTRYPOINT`、`CLAUDE_CODE_SSE_PORT` | 防止绕过 Claude 订阅扣费，并避免触发嵌套会话拒绝启动 |
| `agy-cli` | `GEMINI_API_KEY`、`GOOGLE_API_KEY`、`GOOGLE_CLOUD_API_KEY`、`GOOGLE_GENAI_USE_VERTEXAI` | 防止环境变量劫持个人或 Team 订阅路由 |

同时始终注入输出卫生变量：`NO_COLOR=1`、`FORCE_COLOR=0`、`CLICOLOR=0`、`TERM=dumb`、`PYTHONUTF8=1`。用户全局配置中的 `extraEnv` 在剥离之后注入。错误日志与 `--cli-debug-log` 严禁打印环境变量值。

### 6.3 项目信任安全红线（对齐 `ProjectTrustStore`）

遵循 [ProjectTrust.kt](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/resources/ProjectTrust.kt) 的信任边界：

1. **禁止项目级劫持 CLI 配置**：仓库内 `<cwd>/.pi/settings.json` 中的 `cliBackends` 高危字段一律剔除并记录 warning，**即使该仓库已被标记为 trusted**，包括 `command`、`extraArgs`、`extraEnv`、`permissionPolicy`、`envPolicy`、`customAcp`。上述字段只能来自全局 `~/.pi/agent/settings.json` 或本次命令行参数。
2. **未信任目录自动收紧**：当 `projectTrusted == false` 且用户未显式传入 `--cli-permission` 时，默认锁定 `PLAN` 只读模式并附加隔离标志（Codex `read-only` / `--ignore-rules`，AGY `--sandbox`，Claude `plan`）。
3. **禁止 Shell 拼接**：子进程全部通过参数数组启动（`ProcessBuilder(List<String>)` / `spawn(cmd, args, { shell: false })`）。
4. **无 UI 审批防死锁**：在 `uiContext.hasUi == false` 时收到交互审批请求，一律 Fail-Closed 返回拒绝并附明确提示，绝不阻塞挂起。

### 6.4 Windows 专项工程规范

- **npm `.cmd` Shim 直解**：复用并增强 [StdioTransport.jvm.kt](../pi-mcp/src/jvmMain/kotlin/dev/pi/mcp/transport/StdioTransport.jvm.kt) 的 `PATHEXT` 查找。当目标命中 npm 生成的 `.cmd` 包装脚本（如本机 `codex.cmd` 或 `claude.cmd`）时，优先解析脚本内指向的 `node.exe` 与 `.js` 入口直接启动，避开 `cmd.exe` 的参数转义失真、信号吞没与孤儿 `node.exe` 残留。
- **载荷全走 `stdin`**：Prompt 与控制帧全部通过 UTF-8 `stdin` 传输，彻底规避 Windows 32 KiB 命令行长度上限。
- **临时文件权限与清理**：传给 Codex 的临时图片文件与传给 Claude 的临时 `mcp-config.json` 以受限权限创建，并在回合 `finally` 或进程关闭时删除。

---

## 7. CLI 参数、配置 Schema 与交互界面

### 7.1 命令行参数与子命令（[CliArgs.kt](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/cli/CliArgs.kt)）

| 参数 / 子命令 | 取值 | 说明 |
| --- | --- | --- |
| `--cli <name>` | `codex \| claude \| agy \| <customAcp>` | 快捷选择 CLI 后端（等价于 `--provider <name>-cli` 并启用对应默认模型） |
| `--cli-permission <policy>` | `ask \| accept-edits \| auto \| plan \| yolo` | 覆盖本次运行的权限审批策略 |
| `--cli-protocol <mode>` | `auto \| primary \| fallback \| acp \| stream-json \| exec` | 指定通信协议（默认 `auto`，主协议握手失败可自动降级） |
| `--keep-api-env` | 布尔开关 | 关闭默认 API Key 环境变量剥离，保留宿主环境变量 |
| `--cli-debug-log <path>` | 文件路径 | 将子进程双向原始 JSONL 帧写入日志文件，便于排查协议升级问题 |
| `pi cli status [--json]` | — | 探测 `codex`、`claude`、`agy` 与自定义 ACP 的路径、版本、登录态与协议可用性 |
| `pi cli models [name]` | — | 列出指定或全部 CLI 后端当前发现的模型清单 |
| `pi auth login <name>-cli` | `codex-cli \| claude-cli \| agy-cli` | 继承 TTY 拉起官方登录流程（`codex login` / `claude auth login` / `agy login`） |

### 7.2 全局配置文件（`~/.pi/agent/settings.json`）

在 [SettingsManager.kt](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/resources/SettingsManager.kt) 的 `PiSettings` 中新增可选字段 `cliBackends`，兼容 `decodeSettingsTolerant` 容错解码，并在合并项目级 `.pi/settings.json` 前剥离受保护字段：

```json
{
	"defaultProvider": "codex-cli",
	"defaultModel": "default",
	"cliBackends": {
		"permissionPolicy": null,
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

> `permissionPolicy` 为 `null` 时按第 4.1 节分场景默认策略生效；显式设为 `"auto"`、`"accept-edits"`、`"ask"`、`"plan"` 或 `"yolo"` 时全局生效。

### 7.3 TUI 与 RPC 交互集成

- **`/model` 与 `--list-models`**：CLI 模型带 `[cli]` 徽章与登录就绪星标 `*`，每个 CLI Provider 将 `default` 排在首位。
- **状态栏与 Inspector**：激活 CLI 模型时，底栏展示 `codex-cli/<model> · cli:ask`（当 Claude 处于 `auto` 时明确显示 `cli:auto(unsandboxed)`），计费区标注 `SUB`，`/tools` 面板提示工具由外部 CLI 托管。
- **新增 `/cli` 斜杠命令**：即时查看各 CLI 探测状态、当前 `remoteSessionId` 与协议名，并支持运行期切换权限策略（`/cli permission ask|accept-edits|auto|plan`）。
- **审批弹窗复用**：收到审批请求时经 `session.uiContext.select` 在 TUI 弹出选择窗，或在 `RpcMode` 自动转为标准 `extension_ui_request`，返回 `Allow once`、`Allow for session`、`Deny` 或 `Cancel turn`。

---

## 8. 文件改动清单

### 8.1 新建文件（`:pi-cli-backend` 模块）

| 路径 | 职责 |
| --- | --- |
| `pi-cli-backend/build.gradle.kts` | 9-target KMP 模块构建配置（依赖 `:pi-agent-core`、`:pi-ai`、`:pi-schema`） |
| `pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/config/CliBackendConfig.kt` | 权限、环境、协议、MCP 枚举与配置模型 |
| `pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/config/CliEnvSanitizer.kt` | 三家 API Key 剥离、防嵌套与无色/UTF-8 清洗 |
| `pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/process/StdioLineProcess.kt` | 跨平台双向行流子进程接口与 `expect` 工厂 |
| `pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/process/NdjsonLineReader.kt` | 有界单行读取、16 KiB `stderr` 环形缓冲与 debug 日志钩子 |
| `pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/process/JsonRpcStdioClient.kt` | 全双工 JSON-RPC 客户端（支持 Codex 无 `jsonrpc` 字段与 ACP 2.0） |
| `pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/process/CliProcessPool.kt` | 常驻进程池、回合锁、空闲回收与四阶段销毁 |
| `pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/driver/CliDriver.kt` | 统一驱动 SPI 与审批/探测/回合结果模型 |
| `pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/driver/CodexAppServerDriver.kt` | Codex `app-server --stdio`（含 `approvalsReviewer="user"`、`lastTurnId` 与 `exec --json` 降级） |
| `pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/driver/CodexExecJsonlParser.kt` | `codex exec --json` 事件解析器 |
| `pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/driver/ClaudeStreamJsonDriver.kt` | Claude `stream-json` 双向控制协议（含 `--permission-prompt-tool stdio`、嵌套 `control_response`、`set_model` 与单轮降级） |
| `pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/driver/AcpProtocol.kt` | 标准 ACP JSON-RPC 2.0 编解码 |
| `pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/driver/AcpCliDriver.kt` | 通用 ACP 客户端驱动基类 |
| `pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/driver/AgyCliDriver.kt` | AGY 驱动（`agy acp --stdio` + `agy models` 解析 + `agy stream-json` 降级） |
| `pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/session/CliSessionBinding.kt` | 外部会话绑定模型（含 `lastTurnId`）与读写契约 |
| `pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/session/CliHandoffBuilder.kt` | 路径 C `<pi_session_handoff>` 与路径 A2 `<pi_context_sync>` 构造器 |
| `pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/session/CliTurnRunner.kt` | `AgentTurnRunner` 实现、五路径同步编排与 `NonCancellable` 软中断 |
| `pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/session/CliBackendRegistry.kt` | 注册中心、探测缓存、模型聚合与资源关闭 |
| `pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/normalize/CliToolNormalizer.kt` | 三家工具事件与 Diff 归一化 |
| `pi-cli-backend/src/commonMain/kotlin/dev/pi/cli/normalize/CliEventAssembler.kt` | 标准成对 `AgentEvent` 组装状态机 |
| `pi-cli-backend/src/jvmMain/kotlin/dev/pi/cli/process/StdioLineProcess.jvm.kt` | JVM 子进程实现（Windows `PATHEXT` + npm `.cmd` shim 直解 + 进程树清理） |
| `pi-cli-backend/src/{macos,linux,mingw,js,android,ios}Main/.../StdioLineProcess.*.kt` | 其余 KMP 目标实现或降级 stub |

### 8.2 现有文件修改

| 路径 | 修改内容 |
| --- | --- |
| [settings.gradle.kts](../settings.gradle.kts) | 注册 `:pi-cli-backend` |
| [build.gradle.kts](../build.gradle.kts) | 将 `:pi-cli-backend` 加入 `allKmpModules`，新增 `testCli` |
| [pitest.cmd](../pitest.cmd) | 新增 `pitest cli` 并在 `-k` 过滤列表中加入 `:pi-cli-backend` |
| [AiTypes.kt](../pi-ai/src/commonMain/kotlin/dev/pi/ai/model/AiTypes.kt) | 新增 `KnownApi.CLI_*`、`KnownProvider.*_CLI`、`Model.isCliBackend` |
| [AuthTypes.kt](../pi-ai/src/commonMain/kotlin/dev/pi/ai/auth/AuthTypes.kt) | 新增 `AuthType.CLI_DELEGATED` |
| [ModelCatalog.kt](../pi-ai/src/commonMain/kotlin/dev/pi/ai/model/ModelCatalog.kt) | 预置各 CLI Provider 的 `default` 虚拟模型与兜底目录、支持动态解析 |
| [AuthManager.kt](../pi-ai/src/commonMain/kotlin/dev/pi/ai/auth/AuthManager.kt) | 增加 `*-cli` 别名解析（不冲突现有 `codex`/`claude` 别名） |
| [AgentTypes.kt](../pi-agent-core/src/commonMain/kotlin/dev/pi/agent/AgentTypes.kt) | 新增 `RuntimeCapabilities`、`AgentTurnRequest`、`AgentTurnRunner`、`LocalLoopTurnRunner` |
| [Agent.kt](../pi-agent-core/src/commonMain/kotlin/dev/pi/agent/Agent.kt) | 接入 `turnRunner`、`activeCapabilities`、同步 `tryDeliverLiveSteer` 与 `close()` |
| [pi-coding-agent/build.gradle.kts](../pi-coding-agent/build.gradle.kts) | 依赖 `projects.piCliBackend` |
| [SettingsManager.kt](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/resources/SettingsManager.kt) | 新增 `CliBackendsSettings`，并在合并项目配置前剥离高危字段 |
| [CliArgs.kt](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/cli/CliArgs.kt) | 新增 `--cli`、`--cli-permission`、`--cli-protocol`、`--keep-api-env`、`--cli-debug-log` |
| [AuthCli.kt](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/cli/AuthCli.kt) | 集成 CLI 状态展示与官方登录命令委派 |
| [PiSdk.kt](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/sdk/PiSdk.kt) | 装配 `RoutingAgentTurnRunner`、`CliBackendRegistry`、审批桥接与模型可用性组合 |
| [AgentSession.kt](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/runtime/AgentSession.kt) | 持久化 `pi.cli.binding`、按 `activeCapabilities` 路由压缩与重试、`close()` 释放 `agent.close()` |
| [InteractiveMode.kt](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/modes/interactive/InteractiveMode.kt) 与 [InteractiveComponents.kt](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/modes/interactive/InteractiveComponents.kt) | `/model` `[cli]` 徽章、状态栏与 `SUB` 标识、`/cli` 命令与审批弹窗 |
| [Main.kt](../pi-coding-agent/src/jvmMain/kotlin/dev/pi/coding/cli/Main.kt) | 分发 `pi cli status/models` 并透传 CLI 参数 |

---

## 9. 分波次实施计划与验证矩阵

### 9.1 实施波次

| 波次 | 范围 | 核心产出 | 验收门禁 |
| --- | --- | --- | --- |
| **Wave 1：核心切口与模块脚手架** | `settings.gradle.kts`、`build.gradle.kts`、`pitest.cmd`、`:pi-ai`、`:pi-agent-core`、新建 `:pi-cli-backend` | 常量、`default` 虚拟模型、`AgentTurnRunner` 切口；9-target `:pi-cli-backend`；`StdioLineProcess`（JVM 含 `.cmd` shim 解包 + 其余目标编译通过）；`CliEnvSanitizer`；`JsonRpcStdioClient`；`CliProcessPool` | `pitest all` 全绿，现有 6 模块零回归 |
| **Wave 2：AGY（ACP）与 Codex（app-server）驱动** | `:pi-cli-backend` | `AcpProtocol`、`AcpCliDriver`、`AgyCliDriver`（含 `agy models` 解析与 `stream-json` 回退）；`CodexAppServerDriver`（含 `approvalsReviewer="user"`、`turn/steer`、`turn/interrupt`、`thread/fork(lastTurnId)` 与 `exec --json` 回退）；`CliToolNormalizer`；`CliEventAssembler` | `commonTest` 基于 `FakeStdioLineProcess` 的状态机、并发审批、软中断与崩溃测试全绿 |
| **Wave 3：Claude 驱动与 `AgentSession` 全链路集成** | `:pi-cli-backend`、`:pi-coding-agent` | `ClaudeStreamJsonDriver`（双向控制协议 + 嵌套 `control_response` + `set_model` + 单轮降级）；`CliTurnRunner`、`RoutingAgentTurnRunner`、五路径同步与 handoff；`CliArgs`、`SettingsManager`、`AuthCli`、`PiSdk`、`AgentSession` | 跨后端热切换、`/tree` 分叉回溯、`!bash` 增量同步、`--resume`、防误计费、项目投毒拦截与无 UI Fail-Closed 测试全绿 |
| **Wave 4：TUI / RPC 交互打磨与本机真机冒烟** | `:pi-coding-agent`、`jvmTest` | `/model` `[cli]` 徽章、状态栏、`/cli` 命令、审批弹窗与 RPC 透传、`--cli-debug-log`、`ToolRenderers` Diff 联动 | `pitest all` 全绿 + 本机 `agy` 与 `codex` 端到端冒烟通过且退出无残留子进程 |

### 9.2 自动化与本机实测验收清单

1. **`commonTest`（零外部依赖，覆盖 JVM / Android Host / JS Node / MinGW Native）**：
	- `CliEnvSanitizerTest`：默认剥离三家全部 API Key 与嵌套变量、`INHERIT` 保留原值、`extraEnv` 覆写顺序、`NO_COLOR`/`PYTHONUTF8` 注入。
	- `JsonRpcStdioClientTest`：无 `jsonrpc` 字段与 2.0 双模式解析、在途请求期间并发处理服务端反向 Request 不死锁、进程异常退出唤醒所有未决请求、`--cli-debug-log` 落盘。
	- `CodexAppServerDriverTest`：回放 `codex-cli 0.177.4` 真实协议帧（无 `jsonrpc` 字段握手、`approvalsReviewer="user"`、`thread/start` kebab-case vs `turn/start` camelCase、`turn/steer`、`turn/interrupt`、`thread/fork(lastTurnId)`、`item/*`、`thread/tokenUsage/updated`、`accept`/`decline`/`cancel` 审批回写）与 `codex exec --json` 降级。
	- `AcpCliDriverTest`：回放 ACP 协议帧（握手、`session/new` 含 `mcpServers`、`session/prompt`、`session/update`、`session/request_permission`、`session/cancel`）、`agy models` 解析与 `thinkingLevelMap` 映射、`agy stream-json` 降级。
	- `ClaudeStreamJsonDriverTest`：回放双向 NDJSON（`--permission-prompt-tool stdio`、`system/init` 更新 `responseModel`、`stream_event` 增量、`assistant` `tool_use`、`user` `tool_result`、嵌套 `control_response`、`set_model`、`interrupt`、`result`）与单轮降级。
	- `CliSessionSyncTest`：覆盖路径 A（精确命中）、A2（`!bash` 局部增量保缓存）、B（`lastTurnId` 原生 fork）、C（跨后端 handoff 预算截断）、D（远端会话过期降级重连）。
	- `CliSecurityTest`：验证受信任与未受信任仓库的 `.pi/settings.json` 均无法覆写高危字段、未信任仓库自动收紧只读沙箱、无 UI 审批 Fail-Closed、工具已执行后崩溃禁止重放。
2. **`jvmTest`（真实进程生命周期测试）**：
	- 验证 Windows `PATHEXT` 与 npm `.cmd` shim 直解 `node.exe`、UTF-8 多字节跨 chunk 分包、空闲超时回收、四阶段关闭后进程树无残余。
3. **本机实测验收命令**：

```powershell
# 全平台自动化检查
pitest all

# 安装独立 pi 并检查 CLI 后端状态
pitest install
pi cli status
pi cli models agy

# 非交互单次调用（校验订阅路径与默认安全策略）
pi --cli agy -p "总结 README.md"
pi --cli codex -p "列出仓库顶级模块"

# 交互式 TUI 验证流式输出、工具卡片、审批弹窗、/model 跨后端切换、Esc 软中断与 debug 日志
pi --cli codex --cli-debug-log .\codex-wire.jsonl
```
