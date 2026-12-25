# KMP-Pi CLI 模式架构设计

- 状态：设计稿（待评审）
- 目标仓库：`kmp-pi`（`0.1.0-kmp`）
- 本机实测基线：`codex-cli 0.177.4`、`agy 1.6.4`、Claude Code CLI `stream-json` 双向控制协议
- 核心决议：
  1. 执行方式：**委托给目标平台 CLI**（由 `codex` / `claude` / `agy` 负责自身的代理循环、工具执行、订阅鉴权与 Prompt Cache，Pi 作为统一交互壳层、会话树真源与多平台编排层）。
  2. 模块组织：**独立 Gradle KMP 模块 `:pi-cli-runtime`**，与仓库既有 6 个模块保持一致的多平台构建配置。

---

## 1. 背景、目标与边界

### 1.1 背景

当前 `kmp-pi` 在 `:pi-ai` 中通过 API Key 与 OAuth 直连调用模型，对已购买平台订阅（ChatGPT Plus/Pro、Claude Pro/Max、Google AI Pro/Ultra 或 Workspace Team）的用户存在两类限制：

1. 按量 API Key 与订阅额度隔离，高频编码会话产生重复付费。
2. 第三方客户端直连 OAuth 接口受模型白名单、客户端校验与限流策略约束，维护成本高。

平台官方 CLI（`codex`、`claude`、`agy`）原生承载用户的订阅凭据、令牌刷新、工具沙箱与服务端缓存，并且都提供结构化双向 stdio 协议。在现有架构上增加 CLI 模式后，订阅用户无需暴露私有 token，也无需额外购买 API 额度，即可使用 `kmp-pi` 的全套能力：交互式 TUI（分栏布局、Markdown、思考折叠、工具卡片与 Inspector）、Print/JSON/RPC 模式、Pi v3 JSONL 会话树与 `/tree` 分支导航、跨平台模型热切换、Skills/Prompt Templates 与 Kotlin SDK。

### 1.2 设计目标

1. **正交接入**：CLI 模式不占用现有的 `--mode <tui|text|json|rpc>`，而是作为执行后端与 Provider 家族接入，使 TUI、Print、JSON、RPC 与 SDK 自动获得 CLI 模式支持。
2. **单一状态归属**：现有 `Agent`（`:pi-agent-core`）继续唯一拥有消息历史、响应式 `stateFlow`、队列与取消状态；`SessionManager` 继续作为 Pi v3 JSONL 会话树的唯一真源。
3. **跨后端热切换**：同一个 Pi 会话内，用户可以通过 `/model` 在 `cli-codex`、`cli-claude`、`cli-agy` 以及原有 API/OAuth 模型之间自由切换，不丢失上下文与分支历史。
4. **防误计费与安全默认**：启动子进程前默认剥离父进程中的厂商 API Key 环境变量，强制走订阅额度；默认不开启跳过审批选项，并严格遵守 `ProjectTrustStore` 安全红线。
5. **多平台可编译**：协议解析与状态机全部位于 `commonMain`，支持 JVM、macOS/Linux/MinGW Native 与 Node.js；iOS 与 Browser 端安全降级为不可用。

### 1.3 一期非目标

1. 不读取、解析或拷贝 `~/.codex/`、`~/.claude/`、`~/.gemini/` 下的认证凭据文件；认证状态完全交由各官方 CLI 自身管理。
2. 一期不拦截外部 CLI 内部执行的工具去回调 Pi 进程内的 Kotlin `customTools` 或 `beforeToolCall`/`afterToolCall` 钩子（在设计上为后续阶段预留本地 MCP Server 反向桥接扩展点）。
3. 不在 `:pi-ai` 引入任何本地子进程、工作目录或权限审批概念，保持 `:pi-ai` 为纯 HTTP/SSE 模型协议层。

---

## 2. 总体架构与模块边界

### 2.1 切口选型：为什么选 `AgentTurnRunner`

代码核查结果：

- `InteractiveMode`、`PrintMode`、`RpcMode`、`SessionManager`、`ToolRenderers` 全部只依赖 `AgentSession` 与 `AgentEvent`，没有任何前端文件直接访问 `session.agent`。
- `Agent`（`pi-agent-core/src/commonMain/kotlin/dev/pi/agent/Agent.kt`）已经集中管理了 `MessageHistory`、`MutableStateFlow<AgentStateSnapshot>`、`steeringQueue`、`followUpQueue`、`activeJob`、`idleSignal` 和事件广播。

对比三个可能的架构切口：

| 方案 | 接入点 | 结论与理由 |
| --- | --- | --- |
| 方案 A | `:pi-ai` 的 `ApiStreamProvider` | **排除**。`ApiStreamProvider` 是无状态单轮推理接口，没有 `cwd`、审批回调与工具执行事件通道。把完整 Agent CLI 塞进 `stream()` 会导致工具卡片全程失明，或者被迫每轮重放全量文本击穿缓存。 |
| 方案 B | 在 `AgentSession` 中替换整个 `Agent` 接口 | **排除**。`CliAgentRuntime` 需要重复实现 `MessageHistory`、`StateFlow`、`steering/followUp` 队列、`abort()` 锁与 `idleSignal`，造成两套并发状态机，且破坏 `AgentSession.agent` 的公开属性类型。 |
| **方案 C（采纳）** | **在 `Agent`（`:pi-agent-core`）内抽出 `AgentTurnRunner` 接口，由 `RoutingAgentRunner` 按 `model.api` 分发** | **最优**。`Agent` 保持为全部会话运行态的唯一所有者；原有直连路径由 `LocalLoopRunner` 零改动承载；CLI 路径由 `:pi-cli-runtime` 的 `CliAgentRunner` 驱动子进程并产出标准 `AgentEvent` 流；跨后端切换无需重建 `Agent` 或断开 `stateFlow` 订阅。 |

### 2.2 分层架构图

```mermaid
flowchart TB
    subgraph FRONTEND["前端模式与 SDK"]
        TUI["InteractiveMode (TUI)"]
        PRINT["PrintMode (TEXT / JSON)"]
        RPC["RpcMode (JSONL RPC)"]
        SDK["Kotlin SDK (createAgentSession)"]
    end

    subgraph SESSION["AgentSession (:pi-coding-agent)"]
        SM["SessionManager (Pi v3 JSONL 真源)"]
        CFG["Settings / Resources / ProjectTrust"]
        UICTX["ExtensionUiContext (弹窗 / RPC 审批桥)"]
    end

    subgraph CORE["Agent (:pi-agent-core)"]
        STATE["状态唯一所有者 (history / stateFlow / queues / abort)"]
        ROUTER["RoutingAgentRunner (按 model.api 路由)"]
    end

    subgraph DIRECT["直连引擎 (API / OAuth)"]
        LOCAL["LocalLoopRunner (runAgentLoop + BuiltInTools + MCP)"]
        AI["ApiRegistry (:pi-ai HTTP / Official SDK)"]
    end

    subgraph CLIRUNTIME["CLI 执行引擎 (:pi-cli-runtime)"]
        RUNNER["CliAgentRunner (会话同步 / 事件归一化 / 审批桥接)"]
        POOL["CliProcessPool (常驻进程池 / 空闲回收 / 进程树清理)"]
        CODEX["CodexCliAdapter (app-server + exec --json 降级)"]
        CLAUDE["ClaudeCliAdapter (stream-json 双向控制协议)"]
        AGY["AgyCliAdapter (AcpCliAdapter + stream-json 降级)"]
        PROC["StdioLineProcess (全平台双向行流子进程)"]
    end

    FRONTEND --> SESSION
    SESSION --> STATE
    STATE --> ROUTER
    ROUTER -->|"HTTP / SDK api"| LOCAL
    LOCAL --> AI
    ROUTER -->|"cli-* api"| RUNNER
    RUNNER -.->|"审批请求与用户输入"| UICTX
    RUNNER -.->|"读写 cli_session_binding"| SM
    RUNNER --> POOL
    POOL --> CODEX
    POOL --> CLAUDE
    POOL --> AGY
    CODEX --> PROC
    CLAUDE --> PROC
    AGY --> PROC
```

### 2.3 独立 Gradle 模块与依赖拓扑

在 `settings.gradle.kts` 中新增 `include(":pi-cli-runtime")`，在根 `build.gradle.kts` 的 `allKmpModules` 与 `pitest.cmd` 的 `-k` 过滤器中同步加入 `:pi-cli-runtime`（新增快捷命令 `pitest cli`）。

模块依赖保持严格单向无环：

```text
:pi-schema
    ↑
:pi-ai
    ↑
:pi-agent-core
    ↑
:pi-cli-runtime  (仅依赖 :pi-agent-core, :pi-ai, :pi-schema; 不依赖 :pi-coding-agent, 不依赖 :pi-mcp)
    ↑
:pi-coding-agent (装配 RoutingAgentRunner, CliSessionBindingStore, ExtensionUiContext 审批桥, McpConfig 映射)
```

说明为何 `:pi-cli-runtime` 不直接依赖 `:pi-mcp` 的 `StdioTransport`：

- `:pi-mcp` 的 `StdioTransport` 与强类型 `JsonRpcMessage` 绑定，要求每条消息都符合 JSON-RPC 2.0 结构；而 Claude Code CLI 与 `codex exec --json` / `agy --output-format stream-json` 使用的是不带 `"jsonrpc": "2.0"` 字段的裸 NDJSON。
- `:pi-cli-runtime` 提供通用的行级双向原语 `StdioLineProcess`，并复用仓库已在 `pi-mcp` 验证成熟的多平台子进程实践（Windows `PATHEXT` 解析、流式 UTF-8 跨 chunk 解码、有界单行长度与 stderr 环形缓冲、进程树强杀）。后续若需消除两处底层重复，可将 `StdioLineProcess` 平滑抽至内部共享模块，不影响上层 API。

### 2.4 `:pi-cli-runtime/build.gradle.kts` 与 KMP 目标矩阵

`:pi-cli-runtime/build.gradle.kts` 与现有 `pi-mcp/build.gradle.kts` 对齐：

- 插件：`kotlin.multiplatform`、`kotlin.serialization`、`android.kmp.library`
- Android 命名空间：`dev.pi.cliruntime`（`compileSdk = 35`，`minSdk = 24`，`withHostTest {}`）
- 依赖：`commonMain` 引入 `api(projects.piAgentCore)`、`api(projects.piAi)`、`api(projects.piSchema)`、`api(libs.kotlinx.coroutines.core)`、`api(libs.kotlinx.serialization.json)`

各平台支持情况：

| KMP Target | `StdioLineProcess` 实现方式 | 运行期可用性 |
| --- | --- | --- |
| `jvm` | `ProcessBuilder` + 独立 stdout/stderr UTF-8 读线程 + `ProcessHandle.descendants()` 进程树回收 | 完整支持（首发重点） |
| `macosArm64` / `linuxX64` | POSIX `pipe` + `fork`/`execvp` + 独立进程组 `kill(-pgid, ...)` | 支持 |
| `mingwX64` | Win32 `CreateProcessW` + 匿名管道 + Job Object 进程树回收 | 支持 |
| `js` (Node.js) | `child_process.spawn(cmd, args, { shell: false })` | Node.js 支持；Browser 返回 `isSupported = false` |
| `android` | `androidHostTest`（JVM）支持；Android 真机应用沙箱默认关闭 | 真机返回 `isSupported = false` |
| `iosArm64` / `iosSimulatorArm64` / `iosX64` | 沙箱禁止外部进程 | 返回 `isSupported = false` |

---

## 3. 核心契约与 Kotlin 类型设计

### 3.1 `:pi-ai` 最小增量

仅新增协议/Provider 常量、认证枚举与静态兜底目录，不引入任何进程依赖。

1. `pi-ai/src/commonMain/kotlin/dev/pi/ai/model/AiTypes.kt`：

```kotlin
public object KnownApi {
	// ...既有常量...
	public const val CLI_CODEX: String = "cli-codex"
	public const val CLI_CLAUDE: String = "cli-claude"
	public const val CLI_AGY: String = "cli-agy"
}

public object KnownProvider {
	// ...既有常量...
	public const val CLI_CODEX: String = "cli-codex"
	public const val CLI_CLAUDE: String = "cli-claude"
	public const val CLI_AGY: String = "cli-agy"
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
   - 每个 CLI Provider 内置一个 **`default` 虚拟模型**（`cli-codex/default`、`cli-claude/default`、`cli-agy/default`），作为默认首选。使用 `default` 时启动 CLI 不传 `-m`/`--model`，直接沿用用户本地 CLI 自己的默认模型，并在收到 CLI 首帧或结果帧后将真实模型名写入 `AssistantMessage.responseModel`。这可以避免厂商改模型名导致硬编码目录立刻失效。
   - 同时内置少量常用静态模型（如 `cli-claude/claude-opus-4-6`、`cli-claude/claude-sonnet-4-6`、`cli-codex/gpt-6.2-sol`、`cli-agy/gemini-4-neon-high`、`cli-agy/gemini-helium-high`），并支持后台异步用 `discoverModels()` 刷新 `ModelRegistry`。
   - 所有 CLI 模型在目录中默认 `cost = ModelCost(0.0, 0.0, 0.0, 0.0)`，避免订阅流量被误算成按量 API 费用。
   - `ModelRegistry.resolve()` 识别 `cli-codex/<any>`、`cli-claude/<any>`、`cli-agy/<any>` 时，允许透传用户手填的新模型 ID（映射到对应的 `KnownApi.CLI_*`），不必等静态目录更新。

### 3.2 `:pi-agent-core` 最小增量

在 `AgentTypes.kt` 新增执行器契约，在 `Agent.kt` 替换硬编码的 `runAgentLoop` 调用，并补齐实时 `steer` 唤醒与资源关闭能力：

```kotlin
public data class RuntimeCapabilities(
	val executesToolsExternally: Boolean = false,
	val supportsLiveSteer: Boolean = false,
	val supportsClientCompaction: Boolean = true,
	val supportsNativeFork: Boolean = false,
	val supportsImages: Boolean = true,
) {
	public companion object {
		public val LOCAL_DEFAULT: RuntimeCapabilities = RuntimeCapabilities()
	}
}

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
	public fun capabilitiesFor(model: Model): RuntimeCapabilities = RuntimeCapabilities.LOCAL_DEFAULT

	public suspend fun run(
		request: AgentRunRequest,
		emit: AgentEventSink,
	): List<AgentMessage>

	/**
	 * 当用户在运行中途调用 Agent.steer() 时触发。
	 * 若当前活跃后端支持原生实时插话（如 Codex app-server 的 turn/steer），
	 * 返回 true 表示已接管该消息（不再滞留于 steeringQueue 等待下轮）。
	 */
	public fun tryDeliverLiveSteer(message: AgentMessage): Boolean = false

	public suspend fun close() {}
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

`Agent`（`Agent.kt`）的改动点：

1. `AgentOptions` 增加 `val turnRunner: AgentTurnRunner? = null`，缺省构造 `LocalLoopRunner { this.streamFn }`。
2. 暴露只读属性 `public val activeCapabilities: RuntimeCapabilities get() = effectiveRunner.capabilitiesFor(_model)`，供 `AgentSession` 判断是否关闭 Pi 侧自动压缩或展示工具托管提示。
3. `Agent.steer(message)`：当 `runActive == true` 时先尝试 `effectiveRunner.tryDeliverLiveSteer(message)`；返回 `false` 时再放入原有 `steeringQueue`。
4. 新增 `public suspend fun close() = effectiveRunner.close()`，由 `AgentSession.close()` 调用以优雅释放子进程池。

### 3.3 `:pi-cli-runtime` 目录结构与核心 SPI

```text
pi-cli-runtime/
├── build.gradle.kts
└── src/
    ├── commonMain/kotlin/dev/pi/cliruntime/
    │   ├── config/
    │   │   ├── CliRuntimeConfig.kt       # CliEnvPolicy, CliPermissionPolicy, CliSandboxMode, CliMcpPolicy, CliBackendConfig
    │   │   └── CliEnvSanitizer.kt        # 默认剥离 API Key 与嵌套会话环境变量
    │   ├── process/
    │   │   ├── StdioLineProcess.kt       # expect/actual 双向行流子进程 + PATH 二进制探测
    │   │   ├── JsonRpcStdioClient.kt     # 全双工 JSON-RPC 2.0 客户端（支持反向审批 Request）
    │   │   └── CliProcessPool.kt         # 常驻进程复用、并发互斥、空闲回收、崩溃自愈
    │   ├── adapter/
    │   │   ├── CliBackendAdapter.kt      # 适配器 SPI、ProbeResult、LaunchConfig、BackendEvent
    │   │   ├── CodexCliAdapter.kt        # codex app-server --stdio（含 codex exec --json 降级）
    │   │   ├── ClaudeCliAdapter.kt       # claude stream-json 双向控制协议（含单轮 --resume 降级）
    │   │   ├── AcpCliAdapter.kt          # 通用 ACP JSON-RPC 2.0 适配器
    │   │   └── AgyCliAdapter.kt          # 组合 AcpCliAdapter(agy acp) + AgyStreamJsonFallback
    │   ├── session/
    │   │   ├── CliSessionBinding.kt      # 写入 Pi CustomEntry 的会话锚点
    │   │   ├── CliHandoffBuilder.kt      # 跨后端 / 分支漂移的上下文接力构造器
    │   │   └── CliAgentRunner.kt         # AgentTurnRunner 实现与 RoutingAgentRunner
    │   ├── normalize/
    │   │   ├── CliToolNormalizer.kt      # 工具名、参数与 Diff 归一化到 Pi ToolRenderers 约定
    │   │   └── CliEventTranslator.kt     # 将 CliBackendEvent 组装为严格合法的 AgentEvent 序列
    │   └── approval/
    │       └── CliApprovalHandler.kt     # 审批与用户输入回调契约
    ├── jvmMain/kotlin/dev/pi/cliruntime/process/StdioLineProcess.jvm.kt
    ├── androidMain/kotlin/dev/pi/cliruntime/process/StdioLineProcess.android.kt
    ├── linuxMain/kotlin/dev/pi/cliruntime/process/StdioLineProcess.linux.kt
    ├── macosMain/kotlin/dev/pi/cliruntime/process/StdioLineProcess.macos.kt
    ├── mingwMain/kotlin/dev/pi/cliruntime/process/StdioLineProcess.mingw.kt
    ├── iosMain/kotlin/dev/pi/cliruntime/process/StdioLineProcess.ios.kt
    ├── jsMain/kotlin/dev/pi/cliruntime/process/StdioLineProcess.js.kt
    └── commonTest/kotlin/dev/pi/cliruntime/
        ├── FakeStdioLineProcess.kt       # 内存双向假进程，支持真实协议帧回放
        ├── CliEnvSanitizerTest.kt
        ├── JsonRpcStdioClientTest.kt
        ├── CodexCliAdapterTest.kt
        ├── ClaudeCliAdapterTest.kt
        ├── AcpCliAdapterTest.kt
        ├── CliSessionSyncTest.kt
        └── CliToolNormalizerTest.kt
```

核心接口定义：

```kotlin
public enum class CliEnvPolicy {
	/** 默认：启动子进程前剥离对应厂商 API Key，防止误走按量计费 */
	SUBSCRIPTION_ONLY,
	/** 显式放行：继承父进程全部环境变量 */
	INHERIT,
}

public enum class CliPermissionPolicy {
	INTERACTIVE,      // 通过 CliApprovalHandler 弹窗或 RPC 询问用户（TUI / RPC 默认）
	PLAN,             // 只读探索模式
	WORKSPACE_WRITE,  // 沙箱内允许写工作区（无交互 -p 模式默认）
	BYPASS_ALL,       // 跳过所有审批（仅允许命令行或全局设置显式启用）
}

public enum class CliSandboxMode {
	READ_ONLY,
	WORKSPACE_WRITE,
	DANGER_FULL_ACCESS,
}

public enum class CliMcpPolicy {
	INHERIT_CLI,      // 默认：使用目标 CLI 自身配置的 MCP
	FORWARD_PI,       // 附加透传 Pi 已信任的 mcp.json 服务器
	STRICT_PI,        // 仅允许 Pi 管理的 MCP（目标 CLI 支持时生效）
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

public data class CliProbeResult(
	val providerId: String,
	val installed: Boolean,
	val resolvedBinary: String? = null,
	val version: String? = null,
	val authenticated: Boolean? = null, // null = 未做耗时网络检查或 CLI 不提供无感探测
	val detail: String? = null,
)

public data class CliSessionLaunchConfig(
	val cwd: String,
	val modelId: String?,                 // null 或 "default" 时交由 CLI 自身默认模型
	val thinkingLevel: ThinkingLevel,
	val permissionPolicy: CliPermissionPolicy,
	val sandboxMode: CliSandboxMode,
	val envPolicy: CliEnvPolicy,
	val mcpPolicy: CliMcpPolicy,
	val appendSystemPrompt: String? = null,
	val resumeRemoteSessionId: String? = null,
	val forkFromRemoteSessionId: String? = null,
	val forwardedMcpServers: List<CliMcpServerSpec> = emptyList(),
	val binaryOverride: String? = null,
	val extraArgs: List<String> = emptyList(),
	val extraEnv: Map<String, String> = emptyMap(),
)

public sealed interface CliBackendEvent {
	public data class SessionBound(
		val remoteSessionId: String,
		val protocol: String,
		val resolvedModel: String? = null,
	) : CliBackendEvent

	public data class ThinkingDelta(val text: String) : CliBackendEvent
	public data class TextDelta(val text: String) : CliBackendEvent

	public data class ToolStarted(
		val callId: String,
		val rawName: String,
		val kind: String? = null,
		val args: JsonObject = JsonObject(emptyMap()),
	) : CliBackendEvent

	public data class ToolOutputDelta(
		val callId: String,
		val chunk: String,
		val diff: String? = null,
	) : CliBackendEvent

	public data class ToolCompleted(
		val callId: String,
		val output: String,
		val isError: Boolean,
		val details: JsonElement? = null,
	) : CliBackendEvent

	public data class ApprovalRequested(
		val requestId: String,
		val request: CliApprovalRequest,
		val reply: suspend (CliApprovalDecision) -> Unit,
	) : CliBackendEvent

	public data class TurnCompleted(
		val stopReason: StopReason,
		val usage: Usage? = null,
		val resolvedModel: String? = null,
		val errorMessage: String? = null,
	) : CliBackendEvent
}

public interface CliSessionHandle {
	public val remoteSessionId: String?
	public val protocolName: String

	public suspend fun sendTurn(
		prompt: String,
		images: List<ImageContent>,
		onEvent: suspend (CliBackendEvent) -> Unit,
	)

	public suspend fun steer(prompt: String): Boolean = false
	public suspend fun interrupt()
	public suspend fun compact(instructions: String? = null): Boolean = false
	public suspend fun close()
}

public interface CliBackendAdapter {
	public val providerId: String         // "cli-codex" | "cli-claude" | "cli-agy"
	public val apiId: String              // "cli-codex" | "cli-claude" | "cli-agy"
	public val defaultBinary: String      // "codex" | "claude" | "agy"
	public val capabilities: RuntimeCapabilities

	public suspend fun probe(binaryOverride: String? = null, checkAuth: Boolean = false): CliProbeResult
	public suspend fun discoverModels(binaryOverride: String? = null): List<Model> = emptyList()
	public suspend fun openSession(
		config: CliSessionLaunchConfig,
		processPool: CliProcessPool,
	): CliSessionHandle
}
```

### 3.4 `JsonRpcStdioClient` 全双工并发模型

Codex App Server 与 AGY ACP 都是全双工 JSON-RPC 2.0：服务端会在 `turn/start` 或 `session/prompt` 阻塞等待期间，反向发起带 `id` 的审批 Request。

`JsonRpcStdioClient` 的关键设计约束：

1. **写串行化**：单个 `writeMutex` 保护 `stdin`，保证请求、响应与通知行不交错。
2. **读循环永不阻塞**：读循环按消息结构分流：
   - 有 `id`、无 `method`：唤醒 `pendingRequests.remove(id)` 对应的 `CompletableDeferred`。
   - 无 `id`、有 `method`：顺序投递给 `onNotification(method, params)`（保持流式文本 delta 的严格顺序）。
   - 有 `id`、有 `method`：**在独立子协程**调用 `onServerRequest(id, method, params)` 并回写结果，确保等待用户操作 TUI 审批弹窗时不会卡死取消信号或心跳帧。
3. **故障广播**：底层进程 EOF 或读异常时，立即用 `CliProcessExitedException(exitCode, stderrTail)` 结束所有未决 `pendingRequests`，防止协程永久挂起。

---

## 4. 三大平台 CLI 协议接入规范

### 4.1 协议选型总览

| 平台 | 主通道（常驻双向） | 自动降级通道（防实验接口变更） | 实时增量流 | 原生会话续接 / 分叉 | 审批桥接 | 图片输入 |
| --- | --- | --- | --- | --- | --- | --- |
| **Codex (`codex`)** | `codex app-server --stdio`（JSON-RPC 2.0） | `codex exec --json` / `codex exec resume <tid> --json` | 主通道逐 token；降级通道按 item | `thread/resume` / `thread/fork` | 主通道 JSON-RPC 反向审批 | 临时文件 `localImage` / `-i` |
| **Claude (`claude`)** | `claude -p --input-format stream-json --output-format stream-json --verbose --include-partial-messages` | 单轮 `claude -p --output-format stream-json --resume <sid>` | `stream_event` 逐 token | `--resume <sid>` / `--fork-session` | `control_request(can_use_tool)` | stdin JSON 原生 base64 `image` |
| **Antigravity (`agy`)** | `agy acp --stdio`（ACP JSON-RPC 2.0，由通用 `AcpCliAdapter` 驱动） | `agy -p --input-format stream-json --output-format stream-json --conversation <id>` | ACP `session/update` 逐块 | `session/load` / `--conversation <id>` | ACP `session/request_permission` | ACP `session/prompt` 原生 base64 `image` |

---

### 4.2 Codex 适配器：`CodexCliAdapter`

基于本机 `codex-cli 0.177.4` 实测命令与协议：

#### 主通道：`codex app-server --stdio`
1. **握手**：
   - 发送 Request `initialize`（携带 `clientInfo: { name: "kmp-pi", version: "0.1.0-kmp" }`）。
   - 收到响应后发送 Notification `initialized`。
2. **认证与模型发现**：
   - 探测：`codex login status` 或握手后调用 `account/read`；登录委派执行 `codex login`。
   - 模型列表：调用 `model/list`（处理 `nextCursor` 分页），填充模型 ID、显示名与支持的 reasoning efforts。
3. **线程与回合**：
   - 新建：`thread/start`（传入 `cwd`、可选 `model`、`sandbox`（`read-only | workspace-write | danger-full-access`）、`approvalPolicy`（`untrusted | on-request | never`）、`developerInstructions`（仅放用户显式追加或 handoff）、MCP `config` 覆盖）。
   - 续接：`thread/resume`；原生分叉：`thread/fork`；原生压缩：`thread/compact/start`。
   - 发起回合：`turn/start`（传入 `threadId`、`model`、`effort`、`input: UserInput[]`）。图片以受限权限写入临时文件，通过 `localImage` 传入，回合 `finally` 块立即删除。
   - **实时插话**：`steer()` 直接发送 `turn/steer(threadId, expectedTurnId, input)`；若返回 `activeTurnNotSteerable`，退回队列待下轮发送。
   - **中断**：`abort()` 发送 `turn/interrupt(threadId, turnId)`，等待 `turn/completed(status="interrupted")`，超时 3 秒则销毁进程树。
4. **通知与审批映射**：
   - `item/reasoning/textDelta` / `summaryTextDelta` → `CliBackendEvent.ThinkingDelta`
   - `item/agentMessage/delta` → `CliBackendEvent.TextDelta`
   - `item/started`（`commandExecution` / `fileChange` / `mcpToolCall` / `webSearch`）→ `CliBackendEvent.ToolStarted`
   - `item/commandExecution/outputDelta` / `item/fileChange/patchUpdated` → `CliBackendEvent.ToolOutputDelta`
   - `item/completed` → `CliBackendEvent.ToolCompleted`
   - `thread/tokenUsage/updated` → 更新 `Usage`（`input`、`cacheRead`、`cacheWrite`、`output`、`reasoning`、`totalTokens`）
   - `turn/completed` → `CliBackendEvent.TurnCompleted`
   - Server Request `item/commandExecution/requestApproval`、`item/fileChange/requestApproval`、`item/tool/requestUserInput` → 转发 `CliApprovalHandler` 并回写 decision JSON。

#### 降级通道：`codex exec --json`
`codex --help` 将 `app-server` 标为 `[experimental]`。当 `app-server` 启动失败、握手返回不支持错误或用户显式配置 `protocol = "exec-json"` 时，自动切换为单轮 JSONL 通道：

- 首轮：`codex exec --json --cd <cwd> -s <sandbox> [-m <model>] [-i <imgFile>...] --skip-git-repo-check -`（prompt 走 stdin 防止命令行长度限制与转义问题）。
- 续接：`codex exec resume <thread_id> --json [-m <model>] [-i <imgFile>...] -`。
- 事件解析：`thread.started`（捕获 `thread_id`）→ `turn.started` → `item.started/updated/completed`（`reasoning` / `command_execution` / `file_change` / `agent_message`）→ `turn.completed`（解析 `usage`）或 `turn.failed`。

---

### 4.3 Claude 适配器：`ClaudeCliAdapter`

#### 主通道：双向 `stream-json` 控制协议
启动参数数组（不经 shell）：

```text
claude -p \
  --input-format stream-json \
  --output-format stream-json \
  --verbose \
  --include-partial-messages \
  [--model <modelId>] \
  --permission-mode <default|plan|acceptEdits|bypassPermissions> \
  [--resume <session_id>] \
  [--fork-session] \
  [--append-system-prompt <extraPrompt>] \
  [--mcp-config <tempMcpJsonPath>] \
  [--strict-mcp-config]
```

通信帧规范：

1. **发往 `stdin`（NDJSON）**：
   - 用户消息（支持内联 base64 图片）：
     ```json
     {"type":"user","message":{"role":"user","content":[{"type":"text","text":"..."}]}}
     ```
   - 审批响应：
     ```json
     {"type":"control_response","request_id":"req_1","response":{"subtype":"success","behavior":"allow"}}
     ```
     拒绝时写 `"behavior": "deny"` 与 `"message"`。
   - 取消回合：
     ```json
     {"type":"control_request","request_id":"<uuid>","request":{"subtype":"interrupt"}}
     ```
2. **读取 `stdout`（NDJSON）映射**：
   - `type == "system"` 且 `subtype == "init"` → `SessionBound(remoteSessionId = session_id, resolvedModel = model)`。
   - `type == "stream_event"` → 解析内层 `content_block_start` / `content_block_delta`（`thinking_delta` / `text_delta` / `input_json_delta`）/ `content_block_stop`，驱动逐 token 流式渲染。
   - `type == "assistant"` → 为 `tool_use` 块发出 `ToolStarted`（携带完整参数对象；若 `parent_tool_use_id != null`，在 `details` 保留嵌套标记）。
   - `type == "user"` → 提取 `tool_result` 块发出 `ToolCompleted`。
   - `type == "control_request"` 且 `request.subtype == "can_use_tool"` → 转发 `CliApprovalHandler`，异步回写 `control_response`。
   - `type == "result"` → 读取 `usage`（`input_tokens`、`output_tokens`、`cache_read_input_tokens`、`cache_creation_input_tokens`）与 `is_error`，发出 `TurnCompleted`。

当用户在运行中切换模型或 `permissionPolicy` 变更而常驻进程不支持在线切换时，`CliProcessPool` 优雅关闭旧进程，再用新参数配合 `--resume <session_id>` 拉起新常驻进程，无缝保留上下文。

---

### 4.4 Antigravity 适配器：`AgyCliAdapter`（通用 `AcpCliAdapter` + `stream-json` 降级）

基于本机 `agy 1.6.4` 实测能力：

#### 主通道：`agy acp --stdio`（由通用 `AcpCliAdapter` 实现）
1. **启动命令**：`agy acp --stdio`（按策略附加 `--sandbox`、`--add-dir`；仅在显式 `BYPASS_ALL` 时附加 `--dangerously-skip-permissions`）。
2. **JSON-RPC 2.0 生命周期**：
   - `initialize`：协商 ACP 协议版本与能力（`loadSession`、图片能力、配置项能力）。
   - `session/new`：传入 `cwd` 与 `mcpServers`（当 `mcpPolicy` 为 `FORWARD_PI` / `STRICT_PI` 时直接映射 Pi 的 `mcp.json`）；返回 `sessionId` 及可选的 `modes` / `configOptions`。
   - `session/load`：续接已有 `sessionId`（当服务端不支持 `loadSession` 时自动走第 5 节的 `<pi_session_handoff>`）。
   - 模型与思考等级：通过 ACP `session/set_model` / `session/set_config_option` 下发所选模型与 effort。
   - `session/prompt`：发送 `prompt: ContentBlock[]`（支持 `text` 与 base64 `image`），等待返回 `stopReason`。
   - `session/cancel`：收到 `abort()` 时发送通知取消在途回合。
3. **`session/update` 通知映射**：
   - `agent_thought_chunk` → `ThinkingDelta`
   - `agent_message_chunk` → `TextDelta`
   - `tool_call`（含 `toolCallId`、`title`、`kind`、`rawInput`）→ `ToolStarted`
   - `tool_call_update`（`in_progress` → `ToolOutputDelta`；`completed`/`failed` → `ToolCompleted`）
4. **权限审批 `session/request_permission`**：
   - 将 ACP `options[]` 转为 `CliApprovalRequest`，经 `CliApprovalHandler` 交互选择后按协商版本格式回写 outcome。

#### 降级通道：`agy -p --input-format stream-json --output-format stream-json`
本机 `agy 1.6.4 --help` 显示 print 模式原生支持常驻多轮 `--input-format stream-json --output-format stream-json`，且显式暴露 `--model`、`--effort <none|low|medium|high|xhigh|max>`、`--mode <accept-edits|auto|plan>`、`--conversation <id>`、`--disable-slash-commands`。当 ACP 会话无法透传特定参数或 `agy acp` 握手失败时，可切换至 `AgyStreamJsonFallback`，保证 `agy` 始终可用。

#### 模型发现与思考等级映射
- 异步调用 `agy models` 解析可用模型 ID 与显示名，内存缓存 5 分钟（`/reload` 主动失效），绝不阻塞 TUI 启动。
- 认证探测执行 `agy usage` / `agy login --status`（视版本输出）并缓存状态；登录委派执行 `agy login`。

#### 通用 ACP 扩展红利
`AcpCliAdapter` 按标准 ACP 实现，仅将探测命令、登录命令和模型列表命令抽成 `AcpPreset`。因此后续用户无需改代码，即可通过配置文件接入 `gemini`、`opencode`、`claude-agent-acp` 或 `codex-acp`。

---

## 5. 会话树同步、提示词去重与 `AgentSession` 对齐

### 5.1 Pi v3 JSONL 真源与锚点结构

Pi `SessionManager` 始终记录完整消息树（用户消息、助手思考/正文/工具调用、工具结果）。外部 CLI 的 `remoteSessionId` 仅作为服务端缓存副本，通过现有的 `CustomEntry` 记录同步锚点，完全兼容现有 v3 JSONL 格式：

```kotlin
public const val CLI_SESSION_BINDING_CUSTOM_TYPE: String = "cli_session_binding"

@Serializable
public data class CliSessionBinding(
	val providerId: String,        // "cli-codex" | "cli-claude" | "cli-agy"
	val protocol: String,          // "codex-app-server" | "codex-exec-json" | "claude-stream-json" | "agy-acp" | "agy-stream-json"
	val remoteSessionId: String,
	val syncedLeafEntryId: String, // 远端会话已同步到的最后一个 Pi SessionEntry.id
	val cwd: String,
	val modelId: String,
)
```

### 5.2 四路径同步状态机

每次 `CliAgentRunner.run()` 发起前执行确定性校验：

```mermaid
flowchart TD
    START["回合开始: 读取当前 leafId 与目标 providerId"] --> FIND["沿当前分支查找最新同 provider 的 CliSessionBinding"]
    FIND -->|"未找到"| PATH_C["路径 C: 新建远端会话 + 注入 handoff 上下文"]
    FIND -->|"找到锚点"| CWD_OK{"锚点 cwd == 当前 cwd?"}
    CWD_OK -->|"否"| PATH_C
    CWD_OK -->|"是"| LEAF_EQ{"syncedLeafEntryId == 当前 leafId?"}
    LEAF_EQ -->|"是"| PATH_A["路径 A: 精确命中, 复用 remoteSessionId, 仅发本轮增量"]
    LEAF_EQ -->|"否"| CAN_FORK{"锚点在当前分支祖先, 且其后无跨后端消息, 且驱动支持原生 Fork?"}
    CAN_FORK -->|"是"| PATH_B["路径 B: 原生 Fork (Codex thread/fork / Claude --fork-session)"]
    CAN_FORK -->|"否"| PATH_C
    PATH_A --> EXEC["执行 CLI 回合"]
    PATH_B --> EXEC
    PATH_C --> EXEC
    EXEC -->|"远端返回 session 不存在或已过期"| PATH_D["路径 D: 透明降级为路径 C 重试一次"]
    PATH_D --> SAVE
    EXEC -->|"成功完成"| SAVE["写入新 CliSessionBinding (syncedLeafEntryId = 新 leafId)"]
```

### 5.3 `<pi_session_handoff>` 上下文接力规范

仅在路径 C（首次切入某 CLI、从 API 或其他 CLI 热切换、分支回溯无法原生 fork、远端会话失效）触发一次：

1. 调用 `sessionManager.buildSessionContext()` 获取当前活跃分支的有效上下文（自动继承已有的 `CompactionEntry` 与 `BranchSummaryEntry`）。
2. 将历史消息压缩为 `<pi_session_handoff>` 文本块：
   - 保留最近若干轮完整用户与助手正文；
   - 旧的工具调用结果折叠为单行或短摘录（工具名、关键路径/命令、成功或失败、最多前 20 行），避免大段日志撑爆新会话上下文；
   - 默认预算上限 `32_000` 字符（可在 `settings.json` 调整），超限时从最早轮次裁剪并标注省略数量。
3. 首轮完成并写下新的 `CliSessionBinding` 后，下一轮立刻回到路径 A，不再发送 handoff。
4. **从 CLI 切回 API/OAuth 模式**：无需额外逻辑，因为 `CliEventTranslator` 已将每轮对话与工具结果以标准 `Message` 落盘到 `SessionManager`。

### 5.4 系统提示词去重规则

`codex`、`claude`、`agy` 都会自动扫描工作区中的 `AGENTS.md` / `CLAUDE.md` 并携带各自内置工具说明。如果将 Pi 的 `SystemPromptBuilder` 全量灌入，会导致两份规则重复消耗上下文以及工具名冲突（例如 Pi 指导调用 `edit`，而 Claude 只有 `Edit`，Agy 只有 `edit_file`）。

因此 CLI 模式严格遵循：

- **不注入**：Pi 默认内置工具指令段落、Pi 读取的 `AGENTS.md`/`CLAUDE.md` 正文。
- **仅透传**：用户显式传入的 `--system-prompt` / `--append-system-prompt` 文本，以及路径 C 触发时的 `<pi_session_handoff>` 摘要。
- **照常生效**：用户在输入框触发的 Prompt Templates（`/template`）与 `/skill:<name>` 展开仍在 `AgentSession.expandUserInput()` 中完成，进入 CLI 时已是展开后的用户提示。

### 5.5 `AgentSession` 全操作行为对照

| `AgentSession` 操作 | 直连 API / OAuth 模式 | CLI 模式 |
| --- | --- | --- |
| `prompt()` | 走 `LocalLoopRunner` | 走 `CliAgentRunner`；`onInput`、Prompt Templates、`/skill:` 照常执行 |
| `steer()` | 排入 `steeringQueue`，工具间隙注入 | Codex 主通道立即调用 `turn/steer` 实时插话；其他驱动排入 `steeringQueue`，回合结束后立即自动续跑 |
| `followUp()` | 排入 `followUpQueue` | 回合结束后由 `CliAgentRunner` 排空并自动连续执行 |
| `abort()` | 取消协程中断 HTTP/工具 | 取消协程并在 `NonCancellable` 中发送协议取消帧；3 秒无响应则强杀子进程树 |
| `handlePostRunRecovery()` | 溢出自动压缩 + 瞬时错误退避重试 | 跳过 Pi 侧上下文溢出压缩与 HTTP 重试（交由外部 CLI 自身处理）；避免重复执行已产生副作用的工具回合 |
| `compact()` | 调 `compactBranch(..., streamFn)` | 若目标 CLI 支持原生压缩（Codex `thread/compact/start`）则优先调用；否则在 Pi 侧标记新摘要会话并在下轮重建 |
| `navigateTree()` | 切换分支指针并可选生成摘要 | 切换分支指针后，`syncedLeafEntryId` 自动失配，下轮按路径 B/C 自动对齐 |
| `getSessionStats()` | 累计所有消息 `Usage` 与估算费用 | 累计 CLI 回报的真实 Token（支持 cache read/write），费用记 `0.0` 并标注订阅覆盖 |

---

## 6. 常驻进程池与故障恢复（`CliProcessPool`）

每个 `AgentSession` 持有独立的 `CliProcessPool`，在 `AgentSession.close()` 和 `Main.kt` 的 JVM ShutdownHook 中统一释放。

1. **进程复用键**：`ProcessKey(providerId, normalizedCwd, configFingerprint)`。
   - `configFingerprint` 覆盖 binary 路径、`extraArgs`、`envPolicy`、`mcpPolicy` 与任何必须在启动参数锁定的配置（如 Claude 的 `permissionMode` 与 `mcpConfigHash`）。
   - 同 provider 下切换模型时，若驱动支持在线改模型（Codex `turn/start(model=...)`、ACP `session/set_model`），直接复用同一常驻进程；否则自动平滑重启到新 key 并回收旧进程。
2. **单回合互斥 + 无锁中断**：每个常驻进程实例持有回合 `Mutex`，严格保证同时最多一个在途 turn；`interrupt()` 不竞争回合锁，随时可直接写入取消帧或终止进程。
3. **空闲回收**：默认 10 分钟无交互（`idleTimeoutMs = 600_000L`）自动关闭后台进程释放内存与句柄；下次发言时按 `CliSessionBinding` 透明冷启恢复。
4. **崩溃自愈边界**：
   - 进程在发请求前已断开（闲置退出）：透明重拉进程并自动重试一次。
   - 进程在工具已经开始执行后崩溃：**禁止自动重放**（防止重复改文件或重复执行破坏性命令），立即摘除坏进程并返回附带最近 16 KiB `stderr` 诊断的 `StopReason.ERROR`。
5. **无孤儿进程清理**：关闭顺序固定为 `关闭 stdin（等 500ms）` → `优雅终止进程树（等 1000ms）` → `强制销毁进程树`（JVM `ProcessHandle.descendants()` / POSIX 进程组 / Win32 Job Object）。

---

## 7. 安全边界与防误计费规范

### 7.1 默认环境变量清洗（`CliEnvSanitizer`）

当 `envPolicy == CliEnvPolicy.SUBSCRIPTION_ONLY`（默认）时，启动子进程前剔除以下变量，防止订阅用户被静默切到按量 API 计费或触发嵌套 CLI 限制：

| 目标 CLI | 默认剥离变量 | 目的 |
| --- | --- | --- |
| `codex` | `OPENAI_API_KEY`, `OPENAI_BASE_URL`, `OPENAI_ORG_ID`, `OPENAI_PROJECT`, `CODEX_API_KEY` | 强制走 ChatGPT 订阅鉴权，防止误耗 OpenAI API 余额 |
| `claude` | `ANTHROPIC_API_KEY`, `ANTHROPIC_AUTH_TOKEN`, `ANTHROPIC_BASE_URL`, `CLAUDE_API_KEY`, `CLAUDECODE`, `CLAUDE_CODE_ENTRYPOINT` | 强制走 Claude Pro/Max 订阅，且避免嵌套启动拦截 |
| `agy` | `GEMINI_API_KEY`, `GOOGLE_API_KEY`, `GOOGLE_GENAI_USE_VERTEXAI`, `GOOGLE_CLOUD_API_KEY` | 防止环境变量劫持个人/Team Antigravity 订阅账号 |

仅当用户在全局 `~/.pi/agent/settings.json` 中显式设置 `"envPolicy": "inherit"` 时跳过剥离。任何错误日志与诊断信息严禁打印环境变量值。

### 7.2 项目配置信任红线（`ProjectTrustStore` 对齐）

对齐 `ModelsConfigLoader` 既有安全策略：

1. 项目级 `<cwd>/.pi/settings.json` **严禁**覆写 `cliBackends` 中的高危字段，无论该项目是否已被标记为 trusted：
   - `command`（二进制路径）
   - `extraArgs`（任意启动参数）
   - `permissionPolicy = "bypass"` 或 `sandboxMode = "danger-full-access"`
   - `envPolicy = "inherit"`
2. 上述字段只接受来自全局 `~/.pi/agent/settings.json` 或本次用户显式输入的命令行参数。
3. 未信任目录中启动 CLI 时，默认收紧沙箱与配置隔离（如 Codex `read-only` + `--ignore-rules`，Claude `--strict-mcp-config`，Agy `--sandbox`），并在启动提示中告知原因。
4. 所有子进程调用必须传递参数列表（`ProcessBuilder(List)` / `spawn(..., { shell: false })`），禁止经由 shell 拼接命令字符串。
5. 临时文件（图片附件、临时 MCP 配置文件）使用私密权限创建，回合结束或进程关闭时强制删除。

### 7.3 无交互模式审批防死锁

在 `-p` / `TEXT` / `JSON` 模式下（`session.uiContext.hasUi == false`）：

- 未指定 `--cli-permission` 时，默认使用 `WORKSPACE_WRITE`（沙箱内工作区读写，危险越界动作受阻）。
- 若仍收到目标 CLI 的交互审批请求，**Fail-Closed**（直接回写拒绝并返回清晰提示，引导用户改用 `--cli-permission plan | workspace-write | bypass`），绝不阻塞挂死。

---

## 8. CLI 参数、配置、认证与 UI 集成细则

### 8.1 命令行参数（`CliArgs.kt`）

在保留所有现有参数的前提下新增：

| 参数 | 取值 | 说明 |
| --- | --- | --- |
| `--cli <vendor>` | `codex \| claude \| agy` | 快捷指定 CLI 后端（语法糖，等价于 `--provider cli-<vendor>`） |
| `--cli-permission <policy>` | `interactive \| plan \| workspace-write \| bypass` | 覆盖本次运行的审批策略 |
| `--cli-sandbox <mode>` | `read-only \| workspace-write \| danger-full-access` | 覆盖本次运行的沙箱模式 |
| `--cli-mcp <policy>` | `inherit \| forward-pi \| strict-pi` | 覆盖 MCP 透传策略 |

新增诊断子命令：`pi cli status [--json]`，输出各平台 CLI 的安装路径、版本、协议模式与登录就绪状态；同时整合到 `pi auth status`、`pi auth check` 与 `pi auth login cli-codex|cli-claude|cli-agy`（直接以继承 TTY 方式调用 `codex login` / `claude login` / `agy login`）。

### 8.2 全局配置文件（`~/.pi/agent/settings.json`）

在 `PiSettings`（`SettingsManager.kt`）新增向后兼容的可选块 `cliBackends`：

```json
{
	"cliBackends": {
		"idleTimeoutMs": 600000,
		"handoffMaxChars": 32000,
		"codex": {
			"enabled": true,
			"command": "codex",
			"protocol": "auto",
			"envPolicy": "subscription-only",
			"permissionPolicy": "interactive",
			"sandboxMode": "workspace-write",
			"mcpPolicy": "inherit",
			"extraArgs": []
		},
		"claude": {
			"enabled": true,
			"command": "claude",
			"protocol": "auto",
			"envPolicy": "subscription-only",
			"permissionPolicy": "interactive",
			"mcpPolicy": "inherit",
			"extraArgs": []
		},
		"agy": {
			"enabled": true,
			"command": "agy",
			"protocol": "auto",
			"envPolicy": "subscription-only",
			"permissionPolicy": "interactive",
			"sandboxMode": "workspace-write",
			"mcpPolicy": "inherit",
			"extraArgs": []
		}
	}
}
```

`SettingsManager` 解码时在合并项目级 `.pi/settings.json` 前主动剔除受保护的 `cliBackends` 字段并记录 warning。

### 8.3 TUI 与 RPC 集成（`InteractiveMode.kt`、`ToolRenderers.kt`、`RpcMode.kt`）

1. **模型选择与状态栏**：
   - TUI `/model` 选择器与 `--list-models` 展示已检测到二进制的 CLI 模型，带有 `[cli]` 标记，且将 `cli-*/default` 排在各 CLI Provider 首位。
   - 底部状态栏与右侧 Inspector 面板在 CLI 模式下显示 `CLI: codex (app-server)` / `CLI: claude` / `CLI: agy (acp)`、当前权限策略和外部会话短 ID。
2. **审批弹窗复用 `ExtensionUiContext`**：
   - `PiSdk.kt` 将 `CliApprovalHandler` 接入 `session.uiContext.select(title, optionLabels)`：
     - TUI 自动弹出原生选择模态框（支持方向键、回车、Esc 取消）。
     - RPC 模式自动经由 `RpcExtensionUiContext` 发出标准 `extension_ui_request` 并等待 `extension_ui_response`。
3. **工具名与参数归一化（`CliToolNormalizer`）**：
   为了让 `ToolRenderers.kt` 直接复用现有高亮、行号与内联 Diff 渲染，将三家 CLI 的工具事件归一化到 Pi 约定字段：

| Pi 规范名 | `ToolRenderers` 期望参数 / 详情 | Codex 来源 | Claude 来源 | AGY ACP 来源 |
| --- | --- | --- | --- | --- |
| `read` | `args.path` | `imageView` / 只读 `commandExecution` | `Read` (`file_path` → `path`) | `kind == "read"` |
| `edit` | `args.path`, `details.diff` | `fileChange`（提取 unified diff） | `Edit`, `MultiEdit` | `kind == "edit"`（已有文件） |
| `write` | `args.path`, `args.content` | `fileChange`（新增文件） | `Write` (`file_path` → `path`) | `kind == "edit"`（新建文件） |
| `bash` | `args.command` | `commandExecution` | `Bash` | `kind == "execute"` |
| `grep` | `args.pattern` | 搜索类 action | `Grep` | `kind == "search"`（内容搜索） |
| `find` | `args.pattern` | 列表类 action | `Glob` | `kind == "search"`（文件匹配） |
| `ls` | `args.path` | 列目录 action | `LS` | `kind == "read"`（目录） |
| `cli:<vendor>:<raw>` | 通用工具卡片 | `webSearch`, `mcpToolCall`, 子代理 | `WebSearch`, `WebFetch`, `Agent` | `kind == "other"` |

原始工具名与原始参数完整保存在 `details.rawToolName` 与 `details.rawInput` 中，不丢信息。

---

## 9. 能力差异与后续演进

| 能力项 | API / OAuth 模式 | CLI 模式（本期） |
| --- | --- | --- |
| TUI / Print / JSON / RPC / HTML 导出 / `/tree` | 完整支持 | 完整支持 |
| 官方订阅额度、认证刷新与服务端 Prompt Cache | 受限或需额外付费 | 原生完整享受 |
| `onInput` / `onSessionEvent` / `ExtensionCommand` | 完整支持 | 完整支持 |
| 权限审批（TUI 弹窗 / RPC 透传） | 由扩展钩子实现 | 原生桥接三家 CLI 审批请求 |
| Kotlin `customTools` 与 `beforeToolCall`/`afterToolCall` | 完整支持 | 本期不支持拦截 CLI 内部工具（`/tools` 明确标注外部托管） |
| 中途 `steer` | 任意工具间隙注入 | Codex 主通道实时插话；Claude 与 AGY 回合结束后立即续跑 |
| 二期演进：让外部 CLI 调用 Pi 的 Kotlin 自定义工具 | 已原生支持 | 可选在 `kmp-pi` 内按需启动本地环回 MCP Server，利用三家协议原生 MCP 能力将 Pi 扩展工具暴露给外部 CLI，无需改动一期契约 |

---

## 10. 分阶段实施路线与验收测试矩阵

### 10.1 实施波次

| 阶段 | 涉及模块与文件 | 交付范围 | 验收门禁 |
| --- | --- | --- | --- |
| **Wave 1：核心切口与独立模块脚手架** | `settings.gradle.kts`、`build.gradle.kts`、`pitest.cmd`、`:pi-ai`（`AiTypes.kt`, `AuthTypes.kt`, `ModelCatalog.kt`）、`:pi-agent-core`（`AgentTypes.kt`, `Agent.kt`）、新建 `:pi-cli-runtime` | `AgentTurnRunner` + `LocalLoopRunner`；`KnownApi.CLI_*` / `KnownProvider.CLI_*`；`:pi-cli-runtime` 全平台 `StdioLineProcess`、`CliEnvSanitizer`、`JsonRpcStdioClient` | `.\gradlew.bat testJvm testAndroid testJs testNative` 全绿，既有 6 模块零回归 |
| **Wave 2：三大适配器与进程池** | `:pi-cli-runtime` | `CodexCliAdapter`（`app-server` + `exec --json` 降级）、`ClaudeCliAdapter`（`stream-json` 双向 + 单轮降级）、`AcpCliAdapter` + `AgyCliAdapter`（`acp` + `stream-json` 降级）、`CliProcessPool`、`CliToolNormalizer`、`CliEventTranslator` | `commonTest` 使用 `FakeStdioLineProcess` 回放全部协议帧、审批、中断、崩溃自愈测试全绿 |
| **Wave 3：会话同步与 `coding-agent` 装配** | `:pi-cli-runtime`、`:pi-coding-agent`（`PiSdk.kt`, `AgentSession.kt`, `SettingsManager.kt`, `CliArgs.kt`, `AuthCli.kt`, `Main.kt`） | `CliAgentRunner`、`RoutingAgentRunner`、`CliSessionBinding` 4 路径同步、`<pi_session_handoff>`、`--cli` / `--cli-permission` / `--cli-sandbox` / `pi cli status`、项目配置信任过滤 | 跨后端热切换、`/tree` 分叉回溯、`--resume`、防误计费、项目投毒拦截、无交互 Fail-Closed 测试全绿 |
| **Wave 4：TUI / RPC 交互打磨与本机端到端验证** | `:pi-coding-agent`（`InteractiveMode.kt`, `InteractiveComponents.kt`, `ToolRenderers.kt`） | TUI `/model` CLI 分组、状态栏与 Inspector `[CLI]` 徽章、审批弹窗、RPC `extension_ui_request` 联调、`agy models` / Codex `model/list` 异步发现 | `pitest all` 全绿 + 本机 `codex` 与 `agy` 真实端到端冒烟通过且退出无残留子进程 |

### 10.2 自动化与实机验证清单

1. **`commonTest`（零外部 CLI 依赖，覆盖 JVM / Android Host / JS Node / MinGW Native）**：
   - `CliEnvSanitizerTest`：默认剥离三家 API Key 与嵌套会话变量；`INHERIT` 模式保留原值。
   - `JsonRpcStdioClientTest`：验证在途请求期间接收反向审批 Request 不死锁、乱序响应正确匹配、进程异常退出唤醒所有等待协程。
   - `CodexCliAdapterTest`：回放 `codex app-server` 完整握手/流式思考与正文/工具输出/审批/`turn/steer`/`turn/interrupt`/`tokenUsage`，以及 `app-server` 失败自动降级到 `codex exec --json`。
   - `ClaudeCliAdapterTest`：回放 `stream-json` `system/init`、`stream_event` 增量、`tool_use`/`tool_result`、`can_use_tool` 允许与拒绝、`interrupt`、`result` 用量。
   - `AcpCliAdapterTest`：回放 `initialize`、`session/new`（含 `mcpServers`）、`session/prompt`、`session/update`、`session/request_permission`、`session/cancel`，以及 `AgyStreamJsonFallback` 回放。
   - `CliSessionSyncTest`：覆盖路径 A（增量命中）、路径 B（原生 fork）、路径 C（跨后端切换与 handoff 裁剪）、路径 D（远端 session 丢失自动冷启重试）。
   - `CliSettingsTrustTest`：验证受信任与未受信任仓库的 `.pi/settings.json` 均无法注入 `command` / `extraArgs` / `bypass` / `inherit`。
2. **`jvmTest`（真实子进程生命周期测试）**：
   - 验证 Windows `PATHEXT` 命令解析、UTF-8 多字节字符跨 pipe 分包、空闲超时回收、以及进程关闭后确认目标子进程与派生孙进程全部退出（无孤儿进程）。
3. **本机实机冒烟（安装 `pi` 后在真实登录环境下执行）**：

```powershell
# 全平台自动化检查
pitest all

# 安装独立 pi 并检查 CLI 后端状态
pitest install
pi cli status
pi --list-models

# 非交互单次调用
pi --cli codex -p "列出仓库主要 Gradle 模块"
pi --cli agy -p "总结 README.md"

# 交互式 TUI 验证流式输出、工具卡片、审批弹窗、/model 热切换与 Esc 中断
pi --cli codex
```
