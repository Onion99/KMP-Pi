# KMP Pi CLI 后端模式架构设计

本文档定义如何在 KMP Pi 中新增独立模块 `:pi-cli-backends`，让 `kmp-pi` 直接调用用户本机已付费订阅的官方平台 CLI（OpenAI `codex`、Anthropic `claude`、Google Antigravity `agy`），并复用 Pi 现有的 TUI、Print、JSON、RPC 前端与树形会话账本。

## 1. 背景与已锁定决策

### 1.1 问题背景

对已经购买 ChatGPT Plus/Pro、Claude Pro/Max、Google AI Pro/Ultra 或 Workspace 订阅的用户而言，当前直连 HTTP API 与第三方 OAuth 路径存在明显限制：

- 直连 API Key 需要额外按量付费，与已购订阅割裂。
- 第三方 OAuth 流程受客户端标识校验、配额限制、可用模型差异以及协议变动影响，部分平台甚至没有公开 OAuth 入口。
- 官方平台 CLI（`codex`、`claude`、`agy`）天然使用用户已付费订阅的官方认证、自动续期与配额，并都提供了面向程序化调用的结构化 `stdio` 流式协议。

### 1.2 已锁定设计决策

以下三项决策已在设计阶段确认，后续实现按此执行：

1. **模块组织**：新增独立 KMP Gradle 模块 `:pi-cli-backends`（包名 `dev.pi.cli`），与 `:pi-ai`、`:pi-agent-core`、`:pi-coding-agent` 清晰解耦。
2. **首期范围**：一次性打通 `codex-cli`、`claude-cli`、`agy-cli` 三大后端的完整链路，并复用标准 ACP 客户端实现为通用扩展能力。
3. **环境变量与审批默认策略**：
	- **默认剥离 API Key 环境变量**（`stripApiKeys = true`），防止本机已有 `OPENAI_API_KEY`、`ANTHROPIC_API_KEY` 等环境变量导致官方 CLI 误走按量 API 计费，并剥离 `CLAUDECODE` 避免嵌套拒绝启动。
	- **默认自动执行**（`CliApprovalPolicy.AUTO`），在各平台默认工作区沙箱与自动审批策略下连续执行，同时保留 `--cli-approval` 参数与配置项支持切换为 `ask`、`auto-edit`、`plan` 或 `yolo`。

### 1.3 非目标

- 不读取、解密或改写 `~/.codex/`、`~/.claude/`、`~/.gemini/antigravity-cli/` 的私有凭证文件；登录与状态检查一律委托对应官方 CLI 子命令。
- 不把外部 CLI 伪装成无状态 LLM Completions API 来强行驱动 Pi 本地 `BuiltInTools`。
- 不破坏现有 API/OAuth 路径、`SessionManager` v3 JSONL 磁盘格式以及 iOS/Android/Native/JS 全平台编译。

---

## 2. 总体架构与模块边界

### 2.1 为什么不放在 `:pi-ai` 的 `ApiStreamProvider`

`codex`、`claude`、`agy` 都是内置完整 Agent Loop、工具执行器、权限沙箱与有状态会话线程的外部运行时，不提供“接受调用方自定义 JSON Schema tools 并返回 `toolUse` 交由调用方执行”的无状态 CLI 模式。

若把 CLI 强行塞进 [ApiProvider.kt](../pi-ai/src/commonMain/kotlin/dev/pi/ai/api/ApiProvider.kt) 的 `ApiStreamProvider`：

- `AssistantMessageEventStream` 无法表达实时 `ToolExecutionStart/Update/End`，要么长时间黑屏隐藏工具执行，要么导致 [AgentLoop.kt](../pi-agent-core/src/commonMain/kotlin/dev/pi/agent/AgentLoop.kt) 二次执行工具。
- `ApiStreamProvider` 无状态且不持有 `SessionManager`、`cwd`、`ExtensionUiContext`，外部 `thread_id`/`session_id` 与审批弹窗只能通过副作用偷渡。
- 纯 HTTP/SSE 的 `:pi-ai` 会被子进程、工作目录与沙箱语义污染。

### 2.2 推荐架构：单状态拥有者 + 可插拔 `AgentRunExecutor` 路由

仓库现有前端 [InteractiveMode.kt](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/modes/interactive/InteractiveMode.kt)、[PrintMode.kt](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/modes/PrintMode.kt)、[RpcMode.kt](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/modes/RpcMode.kt) 和 [Main.kt](../pi-coding-agent/src/jvmMain/kotlin/dev/pi/coding/cli/Main.kt) 均只消费 [AgentSession.kt](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/runtime/AgentSession.kt) 及其 `AgentSessionEvent` / `AgentEvent` 流。

本设计保留 [Agent.kt](../pi-agent-core/src/commonMain/kotlin/dev/pi/agent/Agent.kt) 作为**唯一**的内存状态拥有者（`stateFlow`、`MessageHistory`、`pendingToolCalls`、`listeners`、队列与取消锁），仅将其内部的回合执行动作抽成极简 SPI `AgentRunExecutor`。`createAgentSession` 注入一个按 `Model.api` 路由的执行器：

- API/OAuth 模型继续走现有 `runAgentLoop(...)`。
- CLI 模型路由到 `:pi-cli-backends` 的 `CliBackendExecutor`，将外部 CLI 的流式输出与工具调用翻译为标准 `AgentEvent`。

```mermaid
flowchart TD
	UI["InteractiveMode / PrintMode / RpcMode / Kotlin SDK"]
	Session["AgentSession (:pi-coding-agent)<br/>SessionManager JSONL树 / Settings / Extensions / uiContext"]
	Agent["Agent (:pi-agent-core)<br/>单一状态机: stateFlow / MessageHistory / 队列 / 取消锁"]
	Router["RoutingAgentRunExecutor (:pi-coding-agent)"]
	Local["runAgentLoop (:pi-agent-core + :pi-ai)<br/>直连 API / OAuth 模式"]
	CliExec["CliBackendExecutor (:pi-cli-backends)<br/>生命周期 / 树形绑定 / 工具规范化 / 审批桥接"]
	Codex["CodexCliBackend<br/>app-server JSON-RPC / exec --json"]
	Claude["ClaudeCliBackend<br/>stream-json + control_request"]
	Agy["AgyCliBackend / AcpCliBackend<br/>agy acp --stdio / stream-json"]
	Proc["StdioLineProcess (KMP expect/actual)<br/>JVM / macOS / Linux / MinGW / Node.js"]

	UI --> Session
	Session --> Agent
	Agent --> Router
	Router -->|API/OAuth Model| Local
	Router -->|CLI Model| CliExec
	CliExec --> Codex
	CliExec --> Claude
	CliExec --> Agy
	Codex --> Proc
	Claude --> Proc
	Agy --> Proc
```

### 2.3 正交性原则

[CliArgs.kt](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/cli/CliArgs.kt) 中的 `--mode` 已经代表前端交互模式（`tui | text | json | rpc`）。CLI 后端属于执行引擎维度，两者保持完全正交：

- `pi --cli codex --mode tui`：在 Pi 的全屏 TUI 里驱动 Codex CLI。
- `pi --cli claude --mode rpc`：将 Claude CLI 包装为标准 Pi RPC JSONL 服务。
- `pi --cli agy -p --mode json "检查构建配置"`：用 AGY CLI 跑单轮结构化输出。
- 在同一会话内执行 `/model`，可在直连 API、`codex-cli`、`claude-cli`、`agy-cli` 之间热切换。

### 2.4 模块依赖图与 KMP 平台矩阵

`:pi-cli-backends` **不依赖 Ktor、`:pi-tui` 和 `:pi-mcp`**。不复用 `:pi-mcp` 的严格 JSON-RPC 解析器，原因是实测 `codex app-server` 在报文中省略了 `"jsonrpc": "2.0"` 字段，而 `claude` 使用的是非 JSON-RPC 的纯 NDJSON 协议。`:pi-cli-backends` 内置轻量 `NdjsonLineReader` 与可配版本号开关的 `JsonRpcPeer`，同时覆盖三家协议。

```mermaid
flowchart LR
	Schema[":pi-schema"]
	Ai[":pi-ai"]
	Core[":pi-agent-core"]
	Cli[":pi-cli-backends"]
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

跨平台支持矩阵如下：

| 目标平台 | `StdioLineProcess` 实现 | 本地 CLI 可用性 |
| --- | --- | --- |
| `jvm`（Windows / macOS / Linux） | `ProcessBuilder` + `PATHEXT`/`.cmd` 解析 + 进程树清理 | 完整支持（首期落地） |
| `macosArm64` / `linuxX64` | POSIX `pipe` + `fork`/`execvp` + `waitpid` | 完整支持（三期补齐，首期先提供可编译 stub 或随 `pi-mcp` 模式同批实现） |
| `mingwX64` | Win32 `CreatePipe` + `CreateProcessW` + Job Object | 完整支持（同上） |
| `js`（Node.js） | `child_process.spawn` | 完整支持（同上） |
| `android` / `iosArm64` / `iosSimulatorArm64` / `iosX64` | 不可用 stub（`isCliProcessSupported = false`） | 安全降级，`/model` 自动隐藏 CLI 后端 |

### 2.5 Gradle 与测试脚手架变更

1. [settings.gradle.kts](../settings.gradle.kts)：新增 `include(":pi-cli-backends")`。
2. [build.gradle.kts](../build.gradle.kts)：将 `":pi-cli-backends"` 加入 `allKmpModules`，新增聚合任务 `testCli`（运行 `:pi-cli-backends:jvmTest` 与 `:pi-coding-agent:jvmTest` 的 CLI 集成测试）。
3. [pitest.cmd](../pitest.cmd)：新增 `pitest cli` 快捷命令，并将 `:pi-cli-backends:jvmTest` 加入 `-k` 过滤列表。
4. `pi-cli-backends/build.gradle.kts`：对齐 [pi-agent-core/build.gradle.kts](../pi-agent-core/build.gradle.kts) 的全部 9 个 KMP target（`jvm`、`androidLibrary(namespace = "dev.pi.cli")`、`ios*`、`macosArm64`、`linuxX64`、`mingwX64`、`js { nodejs() }`）。
5. [pi-coding-agent/build.gradle.kts](../pi-coding-agent/build.gradle.kts)：`commonMain.dependencies` 增加 `api(projects.piCliBackends)`。

---

## 3. 核心契约与类型设计

### 3.1 `:pi-ai` 最小增量

在 [AiTypes.kt](../pi-ai/src/commonMain/kotlin/dev/pi/ai/model/AiTypes.kt) 与 [ModelCatalog.kt](../pi-ai/src/commonMain/kotlin/dev/pi/ai/model/ModelCatalog.kt) 中仅增加常量与纯只读属性，不改动序列化结构：

```kotlin
public object KnownApi {
	// ... 保留现有常量 ...
	public const val CLI_CODEX: String = "cli-codex"
	public const val CLI_CLAUDE: String = "cli-claude"
	public const val CLI_AGY: String = "cli-agy"
	public const val CLI_ACP: String = "cli-acp"
}

public object KnownProvider {
	// ... 保留现有常量 ...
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

在 `ModelRegistry` 中：

- `defaultApiForProvider` 映射 `codex-cli -> cli-codex`、`claude-cli -> cli-claude`、`agy-cli -> cli-agy`、`acp-cli -> cli-acp`。
- `defaultBaseUrlForProvider` 对 CLI provider 返回 `""`（空字符串，允许 `resolve("codex-cli/any-model-id")` 动态解析未预置的新模型 ID）。
- `BuiltInModels` 提供各 CLI 后端的默认兜底模型列表（`cost = ModelCost(0.0, 0.0, 0.0, 0.0)`），并在启动/刷新时由 `CliBackendRegistry.discoverModels()` 动态合并最新模型。
- `AuthManager.resolveProviderId` 增加便捷别名映射：仅显式带 `-cli` 的标识映射到对应 CLI provider（如 `codex-cli`、`claude-cli`、`agy-cli`、`antigravity-cli`），避免与现有 OAuth provider `codex`（`openai-codex`）和 `claude`（`anthropic`）发生命名冲突。

### 3.2 `:pi-agent-core` 最小 SPI

在 [AgentTypes.kt](../pi-agent-core/src/commonMain/kotlin/dev/pi/agent/AgentTypes.kt) 新增两个接口：

```kotlin
/**
 * 活动回合的实时控制句柄，由具体执行器在回合启动后注册给 [Agent]。
 */
public interface AgentRunController {
	/**
	 * 若底层运行时支持在回合执行期间实时注入纠偏指令（如 Codex `turn/steer`），
	 * 立即消费并返回 true；否则返回 false，由 [Agent] 留存在 steeringQueue 中等待回合间隙排空。
	 */
	public suspend fun trySteer(message: AgentMessage): Boolean = false

	/**
	 * 向底层运行时发送协议级优雅中断请求（如 `turn/interrupt`、`control_request:interrupt`、`session/cancel`）。
	 * 返回 true 表示中断请求已发出；调用方等待短宽限后再取消协程。
	 */
	public suspend fun requestInterrupt(): Boolean = false
}

/**
 * 负责执行一轮完整的 Agent Prompt 生命周期并向 [emit] 发射标准 [AgentEvent] 流。
 */
public fun interface AgentRunExecutor {
	public suspend fun execute(
		prompts: List<AgentMessage>,
		context: AgentContext,
		config: AgentLoopConfig,
		emit: AgentEventSink,
		registerController: (AgentRunController) -> Unit,
	): List<AgentMessage>
}
```

[Agent.kt](../pi-agent-core/src/commonMain/kotlin/dev/pi/agent/Agent.kt) 的精确改动点：

1. `AgentOptions` 增加 `val runExecutor: AgentRunExecutor? = null`；为 `null` 时使用默认实现直接调用 `runAgentLoop`。
2. `Agent` 新增 `@Volatile private var activeController: AgentRunController? = null`，在 `executeAcquiredLifecycle` 的 `finally` 块中清零。
3. `Agent.steer(message)`：若 `runActive` 且存在 `activeController`，在非阻塞或挂起路径尝试实时注入；为了保持 `Agent.steer()` 非挂起签名兼容，新增 `suspend fun steerLive(message: AgentMessage): Boolean`，而同步 `steer()` 在控制器支持异步投递时通过非阻塞队列/回调直接推送，失败则回退到 `steeringQueue`。
4. `Agent.abort()`：先读取 `activeController`，以异步/宽限方式触发 `requestInterrupt()`，再取消 `activeJob`，确保外部 CLI 先收到优雅取消帧而非直接 `SIGKILL`。

### 3.3 `:pi-cli-backends` 模块包结构与公开契约

```text
pi-cli-backends/src/
├── commonMain/kotlin/dev/pi/cli/
│   ├── transport/
│   │   ├── StdioLineProcess.kt        # expect 进程工厂 + LineProcessOptions + LineProcess 接口
│   │   ├── NdjsonLineReader.kt        # 有界行缓冲 + stderr 环形尾部 + UTF-8 字节上限保护
│   │   ├── JsonRpcPeer.kt             # 双向 JSON-RPC 多路复用（支持省略/保留 jsonrpc="2.0"）
│   │   └── CliEnvironmentPolicy.kt    # API Key 剥离 + 嵌套防重 + 无色/UTF-8 卫生
│   ├── backend/
│   │   ├── CliBackendTypes.kt         # BackendCapabilities / CliApprovalPolicy / CliBackendBinding / CliTurnRequest
│   │   ├── CliBackend.kt              # CliBackend 接口
│   │   ├── CliBackendRegistry.kt      # 注册、可用性缓存探测、动态模型聚合、资源回收
│   │   └── CliContextSync.kt          # 树形分支漂移检测与增量同步文本构造
│   ├── normalize/
│   │   └── CliToolNormalizer.kt       # 三家工具名、参数、diff、错误输出统一规范化
│   ├── codex/
│   │   ├── CodexAppServerProtocol.kt  # codex app-server v2 编解码与状态机
│   │   ├── CodexExecJsonlParser.kt    # codex exec --json 回退解析器
│   │   └── CodexCliBackend.kt         # Codex 后端实现（常驻 app-server + exec 回退）
│   ├── claude/
│   │   ├── ClaudeStreamJsonProtocol.kt # stream-json + control_request 编解码与状态机
│   │   └── ClaudeCliBackend.kt        # Claude 后端实现（常驻双向 stream-json）
│   ├── acp/
│   │   ├── AcpProtocol.kt             # 标准 Agent Client Protocol JSON-RPC 2.0 编解码与状态机
│   │   └── AcpCliBackend.kt           # 通用 ACP 客户端后端基类
│   └── agy/
│       ├── AgyStreamJsonParser.kt     # agy -p --output-format stream-json 回退解析器
│       └── AgyCliBackend.kt           # AGY 后端（主走 agy acp --stdio，支持 stream-json 回退与 agy models 解析）
├── jvmMain/kotlin/dev/pi/cli/transport/
│   └── StdioLineProcess.jvm.kt        # ProcessBuilder + PATHEXT + Windows .cmd shim 解析 + 进程树清理
├── mingwMain/ / linuxMain/ / macosMain/ / jsMain/ / androidMain/ / iosMain/
│   └── StdioLineProcess.<target>.kt
├── commonTest/kotlin/dev/pi/cli/
│   ├── FakeStdioLineProcess.kt        # 确定性内存伪进程（脚本化回放真实 CLI 录包）
│   ├── CodexCliBackendTest.kt
│   ├── ClaudeCliBackendTest.kt
│   ├── AgyAcpBackendTest.kt
│   ├── CliToolNormalizerTest.kt
│   ├── CliContextSyncTest.kt
│   └── CliEnvironmentPolicyTest.kt
└── jvmTest/kotlin/dev/pi/cli/
	├── JvmStdioLineProcessTest.kt
	└── CliRealSmokeTest.kt            # 可选真机冒烟（由环境变量开关触发，默认跳过）
```

核心数据类型定义：

```kotlin
@Serializable
public enum class CliApprovalPolicy {
	@SerialName("auto") AUTO,           // 默认：工作区沙箱内自动执行
	@SerialName("auto-edit") AUTO_EDIT, // 自动读/改文件，Shell 与危险命令确认
	@SerialName("ask") ASK,             // 交互弹窗确认（桥接 ExtensionUiContext）
	@SerialName("plan") PLAN,           // 只读规划
	@SerialName("yolo") YOLO,           // 显式跳过全部审批与沙箱
}

@Serializable
public data class BackendCapabilities(
	val managesOwnTools: Boolean = true,
	val managesOwnCompaction: Boolean = true,
	val supportsLiveSteer: Boolean = false,
	val supportsGracefulInterrupt: Boolean = true,
	val supportsSessionResume: Boolean = true,
	val supportsSessionFork: Boolean = false,
	val supportsApprovals: Boolean = true,
	val supportsImages: Boolean = true,
	val supportsMcpPassthrough: Boolean = true,
)

@Serializable
public enum class CliAvailabilityState {
	@SerialName("ready") READY,
	@SerialName("not_installed") NOT_INSTALLED,
	@SerialName("not_authenticated") NOT_AUTHENTICATED,
	@SerialName("unsupported_platform") UNSUPPORTED_PLATFORM,
	@SerialName("error") ERROR,
}

@Serializable
public data class CliBackendStatus(
	val backendId: String,
	val state: CliAvailabilityState,
	val executablePath: String? = null,
	val version: String? = null,
	val protocol: String? = null,
	val detail: String? = null,
)

@Serializable
public data class CliBackendBinding(
	val backendId: String,
	val externalSessionId: String,
	val syncedLeafEntryId: String,
	val cwd: String,
	val protocol: String,
)

public data class CliApprovalRequest(
	val backendId: String,
	val toolName: String,
	val title: String,
	val commandOrPath: String? = null,
	val diffPreview: String? = null,
	val rawPayload: JsonObject = JsonObject(emptyMap()),
)

public enum class CliApprovalDecision {
	ALLOW_ONCE,
	ALLOW_SESSION,
	DENY,
}

public data class CliTurnRequest(
	val cwd: String,
	val model: Model,
	val thinkingLevel: ThinkingLevel,
	val promptText: String,
	val images: List<ImageContent> = emptyList(),
	val explicitSystemPrompt: String? = null,
	val appendSystemPrompt: List<String> = emptyList(),
	val contextSyncDelta: String? = null,
	val existingBinding: CliBackendBinding? = null,
	val forkFromBinding: CliBackendBinding? = null,
	val approvalPolicy: CliApprovalPolicy = CliApprovalPolicy.AUTO,
	val onApproval: suspend (CliApprovalRequest) -> CliApprovalDecision = { CliApprovalDecision.ALLOW_ONCE },
	val extraMcpServers: Map<String, JsonObject> = emptyMap(),
	val tempFileCreator: (prefix: String, suffix: String, bytes: ByteArray) -> String,
	val tempFileDeleter: (path: String) -> Unit = {},
)

public data class CliTurnResult(
	val messages: List<AgentMessage>,
	val updatedBinding: CliBackendBinding?,
)

public interface CliBackend {
	public val id: String
	public val providerId: String
	public val api: String
	public val capabilities: BackendCapabilities

	public suspend fun probeStatus(): CliBackendStatus
	public suspend fun discoverModels(): List<Model>
	public suspend fun executeTurn(
		request: CliTurnRequest,
		emit: AgentEventSink,
		registerController: (AgentRunController) -> Unit,
	): CliTurnResult

	public suspend fun compactExternalSession(binding: CliBackendBinding, cwd: String): Boolean = false
	public suspend fun close()
}
```

---

## 4. 三大平台 CLI 协议接入规范

### 4.1 Codex CLI（`codex-cli`）

以下方法名与字段均对照本机实测 `codex-cli 0.177.4` 生成的 `codex app-server generate-json-schema` v2 规范校验。

#### 探测与模型发现

- **二进制查找**：默认查找 `codex`（Windows 下通过 `PATHEXT` 命中 `codex.exe`）。
- **认证探测**：执行 `codex login status`，退出码为 `0` 判定为 `READY`（输出例如 `Logged in using ChatGPT`）。
- **动态模型列表**：通过 `app-server` 请求 `model/list`（返回 `{ data: [...], nextCursor }`），失败时回退到内置 Codex CLI 模型清单。

#### 主通道：`codex app-server`（常驻 stdio JSON-RPC）

- **协议帧特征**：换行分隔 JSON，**不携带 `"jsonrpc": "2.0"` 字段**（`JsonRpcPeer(includeJsonRpcVersion = false)`）。
- **启动命令**：`codex app-server`（工作目录为 `request.cwd`；启动环境经 `CliEnvironmentPolicy` 清洗）。
- **生命周期握手与调用序列**：
	1. Client -> Server：`initialize`（带 `clientInfo = { name: "kmp-pi", version: PI_KMP_VERSION }`）。
	2. Client -> Server 通知：`initialized`。
	3. 线程建立：
		- 有可复用 `existingBinding`：调用 `thread/resume`，参数 `{ threadId, cwd, model, approvalPolicy, sandbox }`。
		- 需要分支且有 `forkFromBinding`：调用 `thread/fork`，参数 `{ threadId, cwd, model, approvalPolicy, sandbox }`。
		- 否则：调用 `thread/start`，参数 `{ cwd, model, approvalPolicy, sandbox, baseInstructions?, developerInstructions?, config? }`。
		- 保存返回的 `thread.id` 作为 `externalSessionId`。
	4. 回合启动：调用 `turn/start`，参数：
		```json
		{
			"threadId": "<thread_id>",
			"input": [
				{ "type": "text", "text": "<prompt>" },
				{ "type": "localImage", "path": "<temp_png_path>" }
			],
			"model": "<model_id>",
			"effort": "<low|medium|high|xhigh>",
			"cwd": "<cwd>",
			"approvalPolicy": "never",
			"sandboxPolicy": { "type": "workspaceWrite" }
		}
		```
	5. 实时插话：在 `AgentRunController.trySteer` 中调用 `turn/steer`，参数 `{ threadId, expectedTurnId, input }`。
	6. 优雅中断：在 `AgentRunController.requestInterrupt` 中调用 `turn/interrupt`，参数 `{ threadId, turnId }`。
	7. 手动压缩：调用 `thread/compact/start`，参数 `{ threadId }`。

#### 审批策略映射（Codex）

| `CliApprovalPolicy` | `approvalPolicy` | `sandbox` | 说明 |
| --- | --- | --- | --- |
| `AUTO`（默认） | `"never"` | `"workspace-write"` | 工作区沙箱内全自动执行，无弹窗阻断 |
| `AUTO_EDIT` | `"on-request"` | `"workspace-write"` | 工作区写自动，越界或高危命令回调审批 |
| `ASK` | `"untrusted"` | `"workspace-write"` | 非受信任命令与补丁通过 `ServerRequest` 桥接 `uiContext` |
| `PLAN` | `"never"` | `"read-only"` | 只读沙箱，禁止写盘与危险修改 |
| `YOLO` | `"never"` | `"danger-full-access"` | 完全放行无沙箱（需用户显式指定） |

当 `approvalPolicy` 触发 Server 主动请求（`item/commandExecution/requestApproval`、`item/fileChange/requestApproval`、`item/permissions/requestApproval`）时，转换为 `CliApprovalRequest` 交给 `request.onApproval` 并将决策回写为 `JsonRpcSuccessResponse`。

#### 通知事件到 `AgentEvent` 映射（Codex）

| Codex `ServerNotification` / `ThreadItem` | 映射后的 Pi `AgentEvent` / 内容块 |
| --- | --- |
| `turn/started` | `AgentEvent.TurnStart` |
| `item/reasoning/summaryTextDelta` / `item/reasoning/textDelta` | `MessageUpdate(ThinkingDelta)` |
| `item/agentMessage/delta` | `MessageUpdate(TextDelta)` |
| `item/started`（`commandExecution` / `fileChange` / `mcpToolCall` / `webSearch` / `imageView`） | 经 `CliToolNormalizer` 规范化后发射 `ToolExecutionStart` |
| `item/commandExecution/outputDelta` / `item/fileChange/outputDelta` / `item/fileChange/patchUpdated` | `ToolExecutionUpdate`（增量输出或 diff 预览） |
| `item/completed`（工具类 item） | `ToolExecutionEnd` + 产出对应 `ToolResultMessage`（`MessageStart`/`MessageEnd`） |
| `item/completed`（`agentMessage`） | 封口当前 `AssistantMessage` |
| `thread/tokenUsage/updated` | 更新当前回合 `AssistantMessage.usage` |
| `turn/completed` | 发射最终 `MessageEnd`、`TurnEnd`、`AgentEnd` |
| `error` | 产出 `StopReason.ERROR` 的 `AssistantMessage` 并结束回合 |

#### 回退通道：`codex exec --json`

若配置指定 `protocol = "fallback"` 或 `app-server` 握手失败，自动回退到单轮 `codex exec`：

- 新会话：`codex exec --json -C <cwd> -m <model> -s <sandbox> [-c model_reasoning_effort=<effort>] [--skip-git-repo-check] -`（Prompt 通过 stdin 传入，图片通过 `-i <tempFile>` 传入）。
- 续会话：`codex exec resume --json <thread_id> -m <model> -`。
- 解析 JSONL 事件：`thread.started`、`turn.started`、`item.started`/`item.updated`/`item.completed`、`turn.completed`、`turn.failed`。

---

### 4.2 Claude Code CLI（`claude-cli`）

#### 探测与模型发现

- **二进制查找**：默认查找 `claude`（Windows 下兼容 `claude.exe` 与 npm 生成的 `claude.cmd` shim）。
- **认证探测**：执行 `claude auth status`，退出码为 `0` 且 JSON 表明已登录时判定为 `READY`；退出码非 `0` 判定为 `NOT_AUTHENTICATED`。
- **模型列表**：内置 Claude Code 常用模型别名与全名（如 `claude-opus-4-6`、`claude-sonnet-4-6`、`claude-haiku-4-5`、`sonnet`、`opus`），并支持通过 `models.json` 或 `-m claude-cli/<id>` 透传任意模型 ID。

#### 主通道：常驻双向 `stream-json`

- **启动命令**：
	```text
	claude -p
	  --input-format stream-json
	  --output-format stream-json
	  --verbose
	  --include-partial-messages
	  --model <model_id>
	  [--effort <low|medium|high|max>]
	  [--resume <session_id>]
	  [--fork-session]
	  [--permission-mode <mode>]
	  [--permission-prompt-tool stdio]   # 仅在 ASK / AUTO_EDIT 模式附加
	  [--append-system-prompt <text> | --system-prompt <text>]
	  [--mcp-config <temp_mcp_json>]
	```
- **工作目录**：通过子进程 `cwd = request.cwd` 设置。
- **输入帧格式（stdin NDJSON）**：支持内联图片，无需落临时文件：
	```json
	{
		"type": "user",
		"message": {
			"role": "user",
			"content": [
				{ "type": "text", "text": "<prompt>" },
				{ "type": "image", "source": { "type": "base64", "media_type": "image/png", "data": "<b64>" } }
			]
		}
	}
	```
- **控制协议（stdin/stdout NDJSON）**：
	- 优雅中断：发送 `{"type":"control_request","request_id":"<id>","request":{"subtype":"interrupt"}}`。
	- 审批请求（CLI -> Pi）：收到 `{"type":"control_request","request_id":"<id>","request":{"subtype":"can_use_tool","tool_name":"...","input":{...}}}` 后，调用 `request.onApproval` 并回写 `{"type":"control_response","response":{"subtype":"success","request_id":"<id>","response":{"behavior":"allow|deny",...}}}`。

#### 审批策略映射（Claude）

| `CliApprovalPolicy` | `--permission-mode` | `--permission-prompt-tool` | 说明 |
| --- | --- | --- | --- |
| `AUTO`（默认） | `bypassPermissions` 或 `dontAsk` + 工作区自动工具策略（见下方注） | 不传 | 免打断自动执行 |
| `AUTO_EDIT` | `acceptEdits` | `stdio` | 编辑自动通过，Bash 等走 `can_use_tool` 弹窗 |
| `ASK` | `default` | `stdio` | 全部敏感工具经 `can_use_tool` 桥接 `uiContext` |
| `PLAN` | `plan` | 不传 | 只读规划模式 |
| `YOLO` | `bypassPermissions` | 不传 | 跳过全部权限校验 |

> **注**：Claude Code CLI 当前版本中 `--permission-mode acceptEdits` 仍会拦截 `Bash` 工具导致无头执行挂起，而 `bypassPermissions` 会放行工作区内全部读写与命令。因此在 `AUTO` 模式下默认采用 `--permission-mode bypassPermissions` 并配合工作目录隔离（或支持在 `settings.json` 中配置 `disallowedTools` 黑名单）；需要严格人工审批时使用 `AUTO_EDIT` 或 `ASK`。

#### 输出事件到 `AgentEvent` 映射（Claude）

| Claude `stream-json` 事件 | 映射后的 Pi `AgentEvent` |
| --- | --- |
| `type = "system", subtype = "init"` | 提取 `session_id` 作为 `externalSessionId` |
| `type = "stream_event"` 内 `content_block_start/delta/stop`（`text_delta` / `thinking_delta`） | 实时发射 `MessageUpdate(TextDelta / ThinkingDelta)` |
| `type = "assistant"` 内 `tool_use` 块 | 经 `CliToolNormalizer` 规范化后发射 `ToolExecutionStart` |
| `type = "user"` 内 `tool_result` 块 | 按 `tool_use_id` 匹配并发射 `ToolExecutionEnd` + `ToolResultMessage` |
| `type = "result"` | 提取 `usage`（`input_tokens`、`output_tokens`、`cache_read_input_tokens`、`cache_creation_input_tokens`）、`total_cost_usd`、`is_error`、`session_id`，封口发射 `MessageEnd`、`TurnEnd`、`AgentEnd` |

---

### 4.3 Antigravity CLI（`agy-cli`）与通用 ACP 客户端

以下子命令与标志均对照本机实测 `agy.EXE` 输出校验。

#### 探测与模型发现

- **二进制查找**：默认查找 `agy`（Windows 下命中 `agy.EXE`）。
- **认证探测**：执行 `agy login --status`，退出码 `0` 判定为 `READY`，退出码 `1` 判定为 `NOT_AUTHENTICATED`。
- **动态模型列表**：执行 `agy models`，按行解析制表符分隔的 `<model_id>\t<display_name>`（实测示例：`gemini-4-neon-high`、`gemini-4-neon-xhigh`、`gemini-helium-high`、`claude-opus-5-5-high` 等），并自动根据后缀推断支持的 `ThinkingLevel`。

#### 主通道：`agy acp --stdio`（基于通用 `AcpCliBackend`）

- **协议帧特征**：标准 JSON-RPC 2.0 over stdio（`JsonRpcPeer(includeJsonRpcVersion = true)`）。
- **启动命令**：`agy acp --stdio [--dangerously-skip-permissions] [--sandbox]`。
- **生命周期握手与调用序列**：
	1. `initialize`：声明客户端名称、版本与能力（`fs`、`terminal` 能力默认设为 `false`，由 `agy` 内部执行工具；后续可扩展）。
	2. `session/new`（参数 `{ cwd, mcpServers }`）或恢复已有会话 `session/load`（参数 `{ sessionId, cwd, mcpServers }`）。保存 `sessionId` 作为 `externalSessionId`。
	3. 若当前 `Model` / `ThinkingLevel` 与会话默认值不同，调用 `session/set_model`（或按 ACP 协议 `session/set_config_option`）切换模型与推理档位。
	4. `session/prompt`：发送 `{ sessionId, prompt: [ { type: "text", text }, { type: "image", mimeType, data } ] }`。
	5. 优雅中断：发送通知 `session/cancel`（参数 `{ sessionId }`）。

#### 审批策略映射（AGY / ACP）

| `CliApprovalPolicy` | CLI 标志 | `session/request_permission` 处理 |
| --- | --- | --- |
| `AUTO`（默认） | `--dangerously-skip-permissions` | 若仍收到请求，优先选择 `allow_once` / `allow_always` |
| `AUTO_EDIT` | 无 | `kind` 为 `read`/`edit`/`search` 自动 `allow_once`，`execute`/`delete` 回调 `uiContext` |
| `ASK` | 无 | 全部请求转换为 `CliApprovalRequest` 桥接 `uiContext` |
| `PLAN` | `--sandbox` | 仅放行 `read`/`search`/`think`，写与执行返回 `reject_once` |
| `YOLO` | `--dangerously-skip-permissions` | 全部自动放行 |

#### ACP `session/update` 到 `AgentEvent` 映射

| ACP `sessionUpdate` 类型 | 映射后的 Pi `AgentEvent` |
| --- | --- |
| `agent_thought_chunk` | `MessageUpdate(ThinkingDelta)` |
| `agent_message_chunk` | `MessageUpdate(TextDelta)` |
| `tool_call` | 结合 `kind`、`title`、`rawInput` 规范化后发射 `ToolExecutionStart` |
| `tool_call_update`（`status = in_progress`） | 提取增量输出或 `diff` 内容发射 `ToolExecutionUpdate` |
| `tool_call_update`（`status = completed / failed`） | 发射 `ToolExecutionEnd` + `ToolResultMessage` |
| `usage_update` | 更新 `AssistantMessage.usage` |
| `session/prompt` 返回响应（`stopReason`） | 将 `end_turn` / `cancelled` / `max_tokens` 映射为 Pi `StopReason`，发射 `MessageEnd`、`TurnEnd`、`AgentEnd` |

#### 回退通道：`agy -p --input-format stream-json --output-format stream-json`

当 ACP 通道禁用或发生协议版本不兼容时，自动回退到实测支持的流式 print 模式：

- 命令：`agy -p --input-format stream-json --output-format stream-json --model <model_id> --effort <level> --mode <auto|accept-edits|plan> [--dangerously-skip-permissions] [--resume <conv_id>]`。
- 通用 ACP 扩展：用户可在 `settings.json` 的 `cliBackends.customAcp` 中声明任意兼容 ACP 的命令（如 `gemini --acp`、`opencode acp`），直接复用 `AcpCliBackend`。

---

## 5. 核心运行时机制

### 5.1 完整回合时序图

```mermaid
sequenceDiagram
	participant User as 用户 (TUI / Print / RPC)
	participant Session as AgentSession
	participant Agent as Agent
	participant Exec as CliBackendExecutor
	participant CLI as 外部 CLI 子进程 (codex/claude/agy)

	User->>Session: prompt(text, images)
	Session->>Session: 扩展 onInput 钩子 / 模板与技能展开
	Session->>Agent: agent.prompt(expanded, images)
	Agent->>Exec: execute(prompts, context, config, emit, registerController)
	Exec->>Session: 读取当前分支最新 CliBackendBinding
	Exec->>Exec: 计算 syncedLeafEntryId 漂移与 contextSyncDelta
	Exec->>CLI: 启动或复用常驻子进程并发送回合请求
	Exec-->>Agent: registerController(trySteer / requestInterrupt)

	loop 流式执行
		CLI-->>Exec: text/thinking delta
		Exec-->>Agent: emit(MessageUpdate)
		Agent-->>Session: 透传 AgentSessionEvent
		Session-->>User: 实时渲染文本与思考块

		CLI-->>Exec: tool started / output delta / completed
		Exec->>Exec: CliToolNormalizer 规范化工具与 diff
		Exec-->>Agent: emit(ToolExecutionStart / Update / End + ToolResultMessage)
		Agent-->>Session: 持久化 ToolResultMessage 并转发 UI
		Session-->>User: ToolRenderers 渲染工具卡片与行内 Diff
	end

	CLI-->>Exec: turn completed (usage + externalSessionId)
	Exec-->>Agent: emit(MessageEnd / TurnEnd / AgentEnd)
	Agent-->>Session: 持久化最终 AssistantMessage
	Session->>Session: 写入 CustomEntry("cli_backend_binding", newBinding)
	Session-->>User: emit(AgentSettled)
```

### 5.2 环境变量剥离策略（`CliEnvironmentPolicy`）

为确保已付费用户默认消耗订阅配额且不受宿主终端残留变量干扰，启动任何 CLI 子进程前统一经过 `CliEnvironmentPolicy.buildEnv()`：

1. **默认剥离的环境变量**（当 `stripApiKeys = true`，默认开启）：
	- OpenAI 系：`OPENAI_API_KEY`、`OPENAI_BASE_URL`、`OPENAI_ORG_ID`、`OPENAI_PROJECT`
	- Anthropic 系：`ANTHROPIC_API_KEY`、`ANTHROPIC_AUTH_TOKEN`、`ANTHROPIC_BASE_URL`
	- Google 系：`GEMINI_API_KEY`、`GOOGLE_API_KEY`、`GOOGLE_GENAI_USE_VERTEXAI`
2. **始终剥离的防嵌套变量**：
	- `CLAUDECODE`、`CLAUDE_CODE_ENTRYPOINT`（防止在 Claude Code 会话内部拉起 `claude` 时触发防递归报错）。
3. **始终强制注入的输出卫生变量**：
	- `NO_COLOR=1`、`FORCE_COLOR=0`、`CLICOLOR=0`、`TERM=dumb`（禁止向 JSONL `stdout` 输出 ANSI 颜色码）。
	- `PYTHONUTF8=1`（确保 Windows 子工具输出 UTF-8）。
4. **逃生舱与覆写顺序**：
	- 全局或单后端配置 `stripApiKeys = false`（或命令行 `--keep-api-env`）时保留宿主 API Key。
	- `extraEnv`（用户配置）优先级最高，在剥离之后注入，允许定向覆盖如 `CODEX_HOME`、`CLAUDE_CONFIG_DIR`、`HTTPS_PROXY`。

### 5.3 树形会话同步与跨后端切换规则（`CliContextSync`）

Pi 的 [SessionManager.kt](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/session/SessionManager.kt) 维护一棵可分叉的 JSONL v3 会话树。每当 CLI 后端成功结束一轮后，`AgentSession` 追加一条 `CustomEntry(customType = "cli_backend_binding", data = bindingJson)`，其中 `syncedLeafEntryId` 指向刚写入的最终消息节点 ID。

新一轮发送给目标后端 `B` 前，沿当前分支向上扫描，按以下 5 种情况决定执行方式：

| 场景 | 检测条件 | 执行动作 |
| --- | --- | --- |
| 1. 连续同后端对话 | 分支上存在 `B` 的绑定，且 `syncedLeafEntryId` 之后无其他非系统消息 | 直接复用常驻进程或 `--resume`/`thread/resume`/`session/load`，`contextSyncDelta = null` |
| 2. 重启后 `--continue` / `--resume` | 与场景 1 相同，仅内存无常驻进程 | 启动子进程并恢复 `externalSessionId`，`contextSyncDelta = null` |
| 3. 中途插队 `!bash` 或切换过别的后端后切回 `B` | 分支上存在 `B` 的绑定，且 `syncedLeafEntryId` 之后存在 1..N 条增量消息 | 恢复 `externalSessionId`，将增量消息压缩拼装为 `<pi_context_sync>` 附在本轮 prompt 之前 |
| 4. `/tree` 回跳到祖先节点或 `/fork` | 目标分支上不含旧绑定，或父节点上存在可分叉的绑定 | 若 `B.capabilities.supportsSessionFork` 且找到分叉点绑定则走原生 fork；否则新开外部线程并把当前分支历史整理为有界 handoff 摘要注入首轮 |
| 5. `/new` 新会话或首次切到 `B` | 当前分支无 `B` 绑定 | 若分支已有其他模型历史则带 handoff 摘要新开外部线程；否则直接开启空白外部线程 |

`<pi_context_sync>` 默认限制最大 24 KiB（超过时保留最近轮次并截断过长工具输出），避免上下文同步文本撑爆首次切换成本。

### 5.4 工具事件规范化映射（`CliToolNormalizer`）

为直接复用 [ToolRenderers.kt](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/modes/interactive/ToolRenderers.kt) 的语法高亮、行内词级 Diff 和退出码渲染，所有外部工具在发出 `ToolExecutionStart/Update/End` 前统一规范化，并在 `details["externalTool"]` 保留原始名称：

| Pi 规范工具名 | Codex CLI 来源 | Claude CLI 来源 | AGY / ACP 来源 | 关键 `args` / `details` 字段 |
| --- | --- | --- | --- | --- |
| `bash` | `commandExecution` | `Bash` | `run_command` / `kind=execute` | `args.command`、`details.exitCode` |
| `read` | `imageView` / 读类命令 | `Read` | `read_file` / `kind=read` | `args.path`、`args.offset`、`args.limit` |
| `edit` | `fileChange`（modify） | `Edit` / `MultiEdit` | `edit_file` / `kind=edit` | `args.path`、`details.diff`（unified diff） |
| `write` | `fileChange`（create） | `Write` | `write_file` | `args.path`、`args.content` |
| `grep` | — | `Grep` | `grep` / `kind=search` | `args.pattern`、`args.path`、`args.glob` |
| `find` | — | `Glob` | `find_by_name` | `args.pattern`、`args.path` |
| `ls` | — | `LS` | `list_dir` | `args.path` |
| `mcp__<srv>__<tool>` | `mcpToolCall` | `mcp__*` | `call_mcp_tool` | `details.server`、`details.tool` |
| 原始工具名透传 | `webSearch` / `collabAgentToolCall` 等 | `WebSearch` / `Task` 等 | 其余工具 | 走 `ToolRenderers` 默认卡片渲染 |

### 5.5 进程生命周期、取消与 Windows 专项处理

1. **进程复用池**：`CliBackendRegistry` 为每个 `(backendId, cwd)` 维护至多 1 个常驻子进程（空闲超过 `idleTimeoutMs`，默认 10 分钟，或切换工作目录/会话销毁时自动关闭）。
2. **四阶段关闭状态机**（对应取消、`close()` 与 JVM ShutdownHook）：
	1. 协议层优雅中断（`turn/interrupt` / `control_request:interrupt` / `session/cancel`），等待 1500 ms。
	2. 若进程仍存活，关闭子进程 `stdin` 触发 EOF，等待 500 ms。
	3. 遍历 `process.toHandle().descendants()` 逐一 `destroy()` 并对主进程 `destroy()`，等待 2000 ms。
	4. 仍未退出则对后代与主进程执行 `destroyForcibly()`。
3. **Windows `.cmd` Shim 解析**：
	- 复用并增强 [StdioTransport.jvm.kt](../pi-mcp/src/jvmMain/kotlin/dev/pi/mcp/transport/StdioTransport.jvm.kt#L125-L175) 的 `PATHEXT` 查找。
	- 当目标命中 npm 生成的 `.cmd` 包装脚本（常见于 `claude.cmd`）时，优先解析脚本内指向的 `node.exe` 与 `.js` 入口直接启动，避免 `cmd.exe` 中转带来的参数转义失真、控制台信号吞没与残余子进程。
	- 全部 Prompt 载荷均走 `stdin` 管道而非命令行参数，完全规避 Windows 32 KiB CreateProcess 命令行上限。
4. **避免重复注入与行为冲突**：
	- **系统提示词**：CLI 模式下不发送 Pi 的默认内置工具说明和 `AGENTS.md`/`CLAUDE.md`（外部 CLI 自己加载项目规范），仅透传用户显式传入的 `--system-prompt` / `--append-system-prompt`。
	- **自动压缩与重试**：[AgentSession.kt](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/runtime/AgentSession.kt#L1600-L1730) 的 `handlePostRunRecovery()` 检查当前后端 `capabilities.managesOwnCompaction`，为 `true` 时跳过本地 `compactBranch()`，防止误调不存在的 HTTP `streamFn`。
	- **MCP 协作模式**：支持 `cliBackends.mcpMode`：
		- `"inherit"`（默认）：使用外部 CLI 自己已配置的 MCP 服务器。
		- `"merge-pi"`：把当前已信任的 Pi `mcp.json` 导出为会话级临时配置文件，透传给 Claude `--mcp-config`、Codex `-c mcp_servers...` 或 ACP `session/new.mcpServers`。
	- **扩展钩子边界**：`onInput`、`onSessionEvent`、自定义斜杠命令、UI 对话框全部照常工作；`onBeforeToolCall` 仅在 `ASK` / `AUTO_EDIT` 审批回调链路中作为策略拦截器生效；`AUTO` 模式下文档与 `/tools` 面板明确提示工具由外部 CLI 托管。

---

## 6. CLI 参数、配置 Schema 与交互体验

### 6.1 命令行接口扩展（[CliArgs.kt](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/cli/CliArgs.kt) 与 [Main.kt](../pi-coding-agent/src/jvmMain/kotlin/dev/pi/coding/cli/Main.kt)）

新增选项：

```text
--cli <codex|claude|agy>              选择本地 CLI 后端及其默认模型（语法糖，等价 --provider <name>-cli）
--cli-approval <auto|auto-edit|ask|plan|yolo>
                                      覆盖 CLI 后端审批策略（默认：auto）
--cli-protocol <auto|primary|fallback>
                                      指定通信协议（默认：auto，主协议握手失败自动降级 fallback）
--keep-api-env                        禁用默认 API Key 环境变量剥离，保留宿主 API 环境变量
```

新增管理子命令：

```text
pi cli status [--json]                探测 codex / claude / agy 的安装路径、版本、登录态与协议可用性
pi cli models [codex|claude|agy]      列出各 CLI 后端当前发现的模型清单
pi cli login <codex|claude|agy>       透传执行官方登录命令（codex login / claude auth login / agy login）
```

### 6.2 `settings.json` 配置扩展（[SettingsManager.kt](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/resources/SettingsManager.kt)）

在 `PiSettings` 中新增可选字段 `cliBackends: CliBackendsSettings = CliBackendsSettings()`，遵循现有 `decodeSettingsTolerant` 容错机制，不破坏旧配置文件：

```json
{
	"defaultProvider": "codex-cli",
	"defaultModel": "gpt-5.4",
	"cliBackends": {
		"approvalPolicy": "auto",
		"stripApiKeys": true,
		"mcpMode": "inherit",
		"idleTimeoutMs": 600000,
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

### 6.3 交互 TUI 与 RPC 适配

- **`/model` 模型选择器**（[InteractiveMode.kt](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/modes/interactive/InteractiveMode.kt)）：将 `codex-cli`、`claude-cli`、`agy-cli` 模型清晰标记 `[cli]` 徽章和登录就绪星标 `*`，与 API/OAuth 模型统一过滤和切换。
- **状态栏与 Inspector**：当活动模型为 CLI 后端时，在底栏显示后端标识与当前审批模式（例如 `codex-cli/gpt-5.4 · cli:auto`），并在工具面板标注工具由对应 CLI 托管。
- **新增 `/cli` 斜杠命令**：在 TUI 内即时查看三大 CLI 的探测状态、当前绑定的 `externalSessionId`、协议类型，以及快捷切换审批模式（`/cli approval ask|auto|plan`）。
- **审批桥接**：当策略为 `ask` 或 `auto-edit` 且外部 CLI 发起权限请求时，通过 `session.uiContext.select` 在 TUI 弹出确认框（或在 `RpcMode` 下自动转为标准 `extension_ui_request`），返回 `Allow once`、`Allow for session` 或 `Deny`。

---

## 7. 文件改动清单

### 新建文件（`:pi-cli-backends` 模块）

| 路径 | 职责 |
| --- | --- |
| `pi-cli-backends/build.gradle.kts` | KMP 模块构建脚本（9 targets，依赖 `:pi-ai`、`:pi-agent-core`） |
| `pi-cli-backends/src/commonMain/kotlin/dev/pi/cli/transport/StdioLineProcess.kt` | 跨平台双向行流子进程抽象与 `expect` 工厂 |
| `pi-cli-backends/src/commonMain/kotlin/dev/pi/cli/transport/NdjsonLineReader.kt` | 有界行解析与 `stderr` 环形缓冲区 |
| `pi-cli-backends/src/commonMain/kotlin/dev/pi/cli/transport/JsonRpcPeer.kt` | 双向 JSON-RPC 多路复用器（支持 Codex 省略 `jsonrpc` 与 ACP 标准 2.0） |
| `pi-cli-backends/src/commonMain/kotlin/dev/pi/cli/transport/CliEnvironmentPolicy.kt` | 环境变量剥离与无色/UTF-8 清洗策略 |
| `pi-cli-backends/src/commonMain/kotlin/dev/pi/cli/backend/CliBackendTypes.kt` | 能力声明、审批策略、会话绑定、回合请求/结果模型 |
| `pi-cli-backends/src/commonMain/kotlin/dev/pi/cli/backend/CliBackend.kt` | 统一外部 CLI 后端接口 |
| `pi-cli-backends/src/commonMain/kotlin/dev/pi/cli/backend/CliBackendRegistry.kt` | 后端注册、状态探测缓存、模型聚合、进程回收 |
| `pi-cli-backends/src/commonMain/kotlin/dev/pi/cli/backend/CliContextSync.kt` | 树形分支绑定查找与增量上下文同步构造 |
| `pi-cli-backends/src/commonMain/kotlin/dev/pi/cli/normalize/CliToolNormalizer.kt` | 三大 CLI 工具名、参数、Diff 规范化 |
| `pi-cli-backends/src/commonMain/kotlin/dev/pi/cli/codex/CodexAppServerProtocol.kt` | Codex `app-server` v2 JSON-RPC 编解码与事件翻译 |
| `pi-cli-backends/src/commonMain/kotlin/dev/pi/cli/codex/CodexExecJsonlParser.kt` | Codex `exec --json` 回退解析器 |
| `pi-cli-backends/src/commonMain/kotlin/dev/pi/cli/codex/CodexCliBackend.kt` | Codex CLI 后端驱动 |
| `pi-cli-backends/src/commonMain/kotlin/dev/pi/cli/claude/ClaudeStreamJsonProtocol.kt` | Claude `stream-json` 与 `control_request` 协议编解码 |
| `pi-cli-backends/src/commonMain/kotlin/dev/pi/cli/claude/ClaudeCliBackend.kt` | Claude Code CLI 后端驱动 |
| `pi-cli-backends/src/commonMain/kotlin/dev/pi/cli/acp/AcpProtocol.kt` | 标准 ACP JSON-RPC 2.0 协议编解码 |
| `pi-cli-backends/src/commonMain/kotlin/dev/pi/cli/acp/AcpCliBackend.kt` | 通用 ACP 客户端后端基类 |
| `pi-cli-backends/src/commonMain/kotlin/dev/pi/cli/agy/AgyStreamJsonParser.kt` | AGY `stream-json` 回退解析器与 `agy models` 解析 |
| `pi-cli-backends/src/commonMain/kotlin/dev/pi/cli/agy/AgyCliBackend.kt` | AGY CLI 后端驱动 |
| `pi-cli-backends/src/jvmMain/kotlin/dev/pi/cli/transport/StdioLineProcess.jvm.kt` | JVM 子进程实现（含 Windows `PATHEXT`/`.cmd` 与进程树清理） |
| `pi-cli-backends/src/{android,ios,macos,linux,mingw,js}Main/.../StdioLineProcess.*.kt` | 各 KMP 目标 `actual` 实现或降级 stub |

### 现有文件修改

| 路径 | 修改内容 |
| --- | --- |
| [settings.gradle.kts](../settings.gradle.kts) | 注册 `:pi-cli-backends` |
| [build.gradle.kts](../build.gradle.kts) | 将 `:pi-cli-backends` 加入 `allKmpModules` 并新增 `testCli` |
| [pitest.cmd](../pitest.cmd) | 增加 `pitest cli` 快捷方式及 `-k` 模块覆盖 |
| [AiTypes.kt](../pi-ai/src/commonMain/kotlin/dev/pi/ai/model/AiTypes.kt) | 增加 `KnownApi.CLI_*`、`KnownProvider.*_CLI`、`Model.isCliBackend` |
| [ModelCatalog.kt](../pi-ai/src/commonMain/kotlin/dev/pi/ai/model/ModelCatalog.kt) | 预置 CLI 兜底模型目录、`defaultApiForProvider` / `defaultBaseUrlForProvider` 支持 |
| [AuthManager.kt](../pi-ai/src/commonMain/kotlin/dev/pi/ai/auth/AuthManager.kt) | 增加 `codex-cli` / `claude-cli` / `agy-cli` 别名解析（不与既有 OAuth 冲突） |
| [AgentTypes.kt](../pi-agent-core/src/commonMain/kotlin/dev/pi/agent/AgentTypes.kt) | 增加 `AgentRunController`、`AgentRunExecutor` |
| [Agent.kt](../pi-agent-core/src/commonMain/kotlin/dev/pi/agent/Agent.kt) | 支持可插拔 `runExecutor`、实时 `trySteer` 与优雅 `requestInterrupt` |
| [pi-coding-agent/build.gradle.kts](../pi-coding-agent/build.gradle.kts) | 依赖 `projects.piCliBackends` |
| [SettingsManager.kt](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/resources/SettingsManager.kt) | 增加 `CliBackendsSettings` 及容错解码 |
| [CliArgs.kt](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/cli/CliArgs.kt) | 增加 `--cli`、`--cli-approval`、`--cli-protocol`、`--keep-api-env` 与帮助文案 |
| [PiSdk.kt](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/sdk/PiSdk.kt) | 组装 `CliBackendRegistry`、注册 `RoutingAgentRunExecutor`、组合模型可用性检查 |
| [AgentSession.kt](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/runtime/AgentSession.kt) | 持久化 `cli_backend_binding`、`BackendCapabilities` 路由压缩与重试、`close()` 回收子进程 |
| [Main.kt](../pi-coding-agent/src/jvmMain/kotlin/dev/pi/coding/cli/Main.kt) | 接入 `pi cli status|models|login` 子命令与 CLI 启动参数透传 |
| [InteractiveMode.kt](../pi-coding-agent/src/commonMain/kotlin/dev/pi/coding/modes/interactive/InteractiveMode.kt) | `/model` 展示 `[cli]` 徽章、状态栏提示、`/cli` 命令 |
| 新增 `pi-coding-agent/.../cli/CliBackendCli.kt` | `pi cli status|models|login` 子命令实现 |
| 新增 `pi-coding-agent/.../runtime/CliBackendExecutor.kt` | 连接 `AgentSession` / `SessionManager` / `uiContext` 与 `CliBackendRegistry` 的桥接执行器 |

---

## 8. 实施顺序与验证计划

### 8.1 实施顺序（按可验证单元拆分）

1. **单元 1：底层 SPI 与 `:pi-cli-backends` 骨架**
	- 落地 `:pi-ai` 常量、`:pi-agent-core` `AgentRunExecutor`/`AgentRunController`、Gradle 模块注册、`StdioLineProcess`（JVM + 全平台 actual/stub）、`NdjsonLineReader`、`JsonRpcPeer`、`CliEnvironmentPolicy`、`CliToolNormalizer`、`CliContextSync`。
	- 门禁：`pitest` 全绿 + `./gradlew compileKotlinIosArm64` 通过。
2. **单元 2：三大后端协议驱动与回放单测**
	- 完整实现 `CodexCliBackend`（`app-server` + `exec --json`）、`ClaudeCliBackend`（`stream-json` + `control_request`）、`AcpCliBackend` + `AgyCliBackend`（`agy acp --stdio` + `stream-json` + `agy models`）。
	- 使用 `FakeStdioLineProcess` 编写覆盖三家协议的 `commonTest` 套件。
	- 门禁：`pitest cli` 全绿。
3. **单元 3：`AgentSession` / `PiSdk` / `CliArgs` / `InteractiveMode` / `RpcMode` 集成**
	- 打通路由执行器、树形 `cli_backend_binding` 持久化、`pi cli status|models|login`、`/cli`、`/model` 徽章与中途热切后端。
	- 编写 `pi-coding-agent` 端到端集成测试（覆盖 TUI、Print、JSON、RPC、`/tree`、`--continue`、多后端切换）。
	- 门禁：`pitest` 全绿 + `pitest all` 全平台检查。
4. **单元 4：本机真机冒烟验收**
	- 本机实测 `codex` 与 `agy`（已安装）以及 `claude`（安装后或使用录包验证）的真实执行：
		- `pi cli status` 准确识别安装路径与登录态。
		- `pi cli models` 准确拉取 `codex` 和 `agy` 实时模型列表。
		- `pi --cli codex -p "列出根目录文件"`、`pi --cli agy -p "列出根目录文件"` 返回正常且无 API Key 费用产生。
		- `pi --cli codex --mode tui` 与 `pi --cli agy --mode tui` 正常流式渲染文本、思考块、工具卡片与行内 diff，`Esc` 中断后无残留子进程。
		- 退出后执行 `pi --continue` 恢复外部线程；会话中途 `/model` 从 `codex-cli` 切换到 `agy-cli` 保持上下文连贯。

### 8.2 确定性测试覆盖重点

- **协议解析**：文本与思考流式增量分片、多字节 UTF-8 跨块切割、未知字段容忍、超长行截断防 OOM。
- **工具规范化**：Codex `commandExecution`/`fileChange`、Claude `Bash`/`Edit`/`Read`/`mcp__*`、ACP `tool_call`/`tool_call_update` 的 Diff 与错误码映射。
- **状态与并发**：`trySteer` 实时注入与回退排队、优雅中断超时强制兜底、非零退出码携带 `stderr` 尾部诊断、取消后子进程无泄漏。
- **环境变量卫生**：验证 `OPENAI_API_KEY`/`ANTHROPIC_API_KEY`/`GEMINI_API_KEY`/`CLAUDECODE` 默认已被剥离，`--keep-api-env` 与 `extraEnv` 按预期生效。
- **树形会话同步**：连续轮次零漂移、`!bash` 插入增量同步、`/tree` 回跳触发 fork 或摘要 handoff、`/new` 重置绑定。

---

## 9. 已知风险与缓解措施

| 风险 | 影响 | 缓解措施 |
| --- | --- | --- |
| `codex app-server` 处于实验演进期，字段可能随版本调整 | 升级 Codex 后握手或事件解析失败 | 开启 `ignoreUnknownKeys = true`，记录协议版本日志，并在 `protocol = "auto"` 下支持自动降级到 `codex exec --json` |
| Windows 下 npm 安装的 `claude.cmd` 在 `ProcessBuilder` 中吞信号或产生孤儿 `node.exe` | 取消回合后进程残留或长参数损坏 | Prompt 走 stdin；JVM 层直接解析 `.cmd` 底层 `node.exe <entry.js>` 并使用 `toHandle().descendants()` 递归清理 |
| 本机环境暂未安装 `claude` 二进制 | 首期真机联调仅能直接跑 `codex` 与 `agy` | Claude 通道使用官方 `stream-json` + `control_request` 完整协议单测验收，待本机安装 `claude` 后可直接执行真机冒烟脚本 |
| 订阅模式下 CLI 不返回精确美元成本 | `/stats` 成本显示为 `$0.00` 或仅含 token 数 | 保留 CLI 回传的 `usage` token 计数，成本字段在未提供时显示 `0`（标注订阅配额） |
| 非 JVM 桌面目标（MinGW/Linux/macOS Native 与 Node.js）首期进程实现工作量 | 拖慢 JVM 核心交付节奏 | 首期先落完整 JVM `StdioLineProcess` 与全平台可编译 stub，确保全平台 KLIB 编译门禁通过；随后按 `:pi-mcp` 已验证模式补齐 Native/Node `actual` |
