# KMP-Pi CLI 模式架构设计文档

> 状态：设计定稿（待实施）
> 目标版本：`pi-coding-agent`（KMP 全平台源码集）
> 涉及后端：`codex`（OpenAI Codex CLI）、`claude`（Anthropic Claude Code CLI）、`agy`（Google Antigravity CLI），并内建通用 ACP 兼容后端支持

---

## 1. 背景与已确认决策

### 1.1 问题背景

已经购买平台订阅（ChatGPT Plus / Pro / Team、Claude Pro / Max、Google AI Pro / Ultra / Workspace / Gemini Enterprise）的用户，在现有 `kmp-pi` 中使用模型面临两类限制：

1. **API Key 模式**：需要额外按 Token 计费，无法使用已购买的订阅额度，部分旗舰或预览模型与订阅池隔离。
2. **第三方 OAuth 模式**：各厂商持续收紧第三方客户端 OAuth 接入（模型列表受限、请求头校验、配额或协议变更、账号风控）。

三大平台均已提供官方 CLI（`codex`、`claude`、`agy`），内置官方订阅登录态、自动刷新、模型路由与机器可读的 stdio 流式协议。在 `kmp-pi` 现有架构上增加 **CLI 模式**，可以直接调用这些官方 CLI，同时保留 `kmp-pi` 统一的 TUI、Print、JSON、RPC、Kotlin SDK、JSONL 树形会话记录与跨后端切换体验。

### 1.2 已确认的设计决策

| 编号 | 决策项 | 确认结论 |
| :--- | :--- | :--- |
| D1 | 工具与 MCP 归属 | **完全使用目标 CLI 的原生内置工具与原生 MCP 配置**。Pi 负责事件归一化渲染、交互式权限审批与本地审计记录；Pi 的 `mcp.json` 默认不重复注入 CLI（提供显式 `forwardPiMcp = false` 可选开关）。 |
| D2 | `agy` 通信协议 | **同时实现 `agy acp` 与 `agy stream-json`**。默认使用 `agy acp`（标准 JSON-RPC 2.0，支持交互式权限审批，并自动提供通用 ACP 驱动）；配置或命令行可切换为 `agy stream-json`（支持 `--effort` / `--mode` 直传）。 |
| D3 | 落地范围 | **一次性完整落地**：覆盖运行时抽象解耦、跨平台 `LineProcess`、`codex` / `claude` / `agy`（含通用 ACP）全套驱动、权限审批桥接、恢复/分叉/跨后端 Handoff、动态模型发现、CLI/TUI/Auth 集成及全量测试。 |

### 1.3 非目标（明确边界）

- 不抓取、解密或复用 `codex` / `claude` / `agy` 本地凭据文件去直接构造 HTTP API 请求。
- 不强迫外部 CLI 关闭内置工具去跑 Pi 的 `read` / `edit` / `write` / `bash` 工具循环。
- 不修改 `:pi-agent-core` 的纯内存状态机与 `runAgentLoop` 语义。

---

## 2. 总体架构与模块边界

### 2.1 架构选型：为什么选择 `AgentRuntime` 而不是 `ApiStreamProvider`

当前仓库中，除 `AgentSession.kt` 与 `PiSdk.kt` 外，`InteractiveMode`、`PrintMode`、`RpcMode`、`SessionTreePicker`、`SessionHtmlExport` 与 `Extensions` 均不直接访问 `AgentSession.agent`，全部只通过 `AgentSession` 方法与 `AgentSessionEvent` 交互。

对比两种接入位置：

- **方案 A（否决）：在 `:pi-ai` 增加 `ApiStreamProvider`**
  - `codex` / `claude` / `agy` 是有状态、自带工具循环和沙箱的完整 Agent，而非无状态 HTTP Completion 接口。
  - `ApiStreamProvider.stream(model, TranscriptContext, options)` 每次传入全量历史并期望返回原始 `ToolCall`，既无法保留 CLI 侧 KV Cache 与原生会话，也无法把 CLI 的工具执行流与权限审批回调回传给 Pi UI，还会把操作系统子进程代码拖入纯 HTTP 的 `:pi-ai`。
- **方案 B（采用）：在 `AgentSession` 下抽取 `AgentRuntime` 抽象层**
  - 原有 `dev.pi.agent.Agent` + `ApiRegistry` + 内置工具封装为 `NativeAgentRuntime`，保持 API / OAuth 模式零行为变更。
  - 新增 `CliAgentRuntime` 驱动外部 CLI 子进程，将各平台协议事件翻译为标准 `AgentEvent`，直接复用现有 TUI 渲染器、Inspector、JSONL 会话树、RPC 与 HTML 导出。
  - 由 `AgentRuntimeRouter` 依据当前激活的 `Model` 在 `NativeAgentRuntime` 与各个 `CliAgentRuntime` 之间透明路由与热切换。

### 2.2 分层架构图

```mermaid
flowchart TD
    UI["InteractiveMode (TUI) / PrintMode / RpcMode / Kotlin SDK"] --> Session["AgentSession"]
    Session --> SM["SessionManager (v3 JSONL + cli_binding)"]
    Session --> UIX["ExtensionUiContext (弹窗 / RPC 审批桥)"]
    Session --> MR["ModelRegistry (API/OAuth + CLI 模型目录)"]
    Session --> Router["AgentRuntimeRouter"]

    Router -->|api != cli-*| Native["NativeAgentRuntime"]
    Native --> Core["Agent (:pi-agent-core)"]
    Core --> PiAi["ApiRegistry (:pi-ai) + Pi 内置工具 + McpManager"]

    Router -->|api == cli-*| CliRt["CliAgentRuntime"]
    CliRt --> Norm["CliToolNormalizer & CliHandoffFormatter"]
    CliRt --> Drivers["CliBackendRegistry"]
    Drivers --> Codex["CodexAppServerDriver / CodexExecDriver"]
    Drivers --> Claude["ClaudeStreamJsonDriver"]
    Drivers --> Agy["AcpCliDriver (agy acp + 通用 ACP) / AgyStreamJsonDriver"]
    Codex --> LP["LineProcess (KMP 双向行流子进程)"]
    Claude --> LP
    Agy --> LP
```

### 2.3 单一状态所有权

| 状态或职责 | 唯一所有者 | 说明 |
| :--- | :--- | :--- |
| 订阅登录态、Token 刷新、配额与风控 | 外部 CLI | Pi 仅通过探针检查安装与登录状态，`pi auth login <cli>` 委托调用原生登录命令。 |
| 模型侧对话上下文、Prompt Cache、沙箱与工具执行 | 外部 CLI | 维护于长驻进程或磁盘会话（`threadId` / `session_id` / `conversationId`）。 |
| UI 呈现、编辑器、斜杠命令、快捷键、本地 `!bash` | `AgentSession` / `InteractiveMode` | 与 API 模式体验一致。 |
| 本地 JSONL 树形审计记录、标签、HTML 导出 | `SessionManager` | 每轮写入归一化后的 `AgentMessage`，并记录 `CustomEntry("cli_binding")`。 |
| 工具审批决策交互 | `AgentSession.uiContext` | 外部 CLI 发起审批请求时暂停，等待 Pi UI 或策略返回决策。 |
| 跨后端模型切换时的上下文交接 | `AgentRuntimeRouter` | 当切换不同 CLI 或 API/CLI 互切时，基于 `SessionManager` 分支生成交接上下文。 |

### 2.4 模块与文件规划

| 模块 | 路径 | 变更类型 | 职责 |
| :--- | :--- | :--- | :--- |
| `:pi-ai` | `commonMain/.../dev/pi/ai/model/AiTypes.kt` | 修改 | 新增 `KnownApi.CLI_CODEX`、`CLI_CLAUDE`、`CLI_AGY`、`CLI_ACP` 与 `KnownProvider.CODEX_CLI`、`CLAUDE_CLI`、`AGY_CLI`、`ACP_CLI`。 |
| `:pi-ai` | `commonMain/.../dev/pi/ai/model/ModelCatalog.kt` | 修改 | 为 CLI Provider 增加内置基准模型、默认模型映射与 `isCliProvider()` 辅助判断。 |
| `:pi-agent-core` | 无 | 不变 | 保持纯内存 AgentLoop 零改动。 |
| `:pi-coding-agent` | `commonMain/.../dev/pi/coding/runtime/AgentRuntime.kt` | 新增 | `AgentRuntime`、`RuntimeCapabilities`、`CliSessionBinding` 定义。 |
| `:pi-coding-agent` | `commonMain/.../dev/pi/coding/runtime/NativeAgentRuntime.kt` | 新增 | 对 `dev.pi.agent.Agent` 的 1:1 适配包装。 |
| `:pi-coding-agent` | `commonMain/.../dev/pi/coding/runtime/AgentRuntimeRouter.kt` | 新增 | 根据 `Model` 路由并热切换 Native / CLI 运行时，处理 Handoff 与生命周期关闭。 |
| `:pi-coding-agent` | `commonMain/.../dev/pi/coding/runtime/AgentSession.kt` | 修改 | 面向 `AgentRuntime` 编程；接入 `cli_binding` 持久化、能力感知重试/压缩与审批桥接。 |
| `:pi-coding-agent` | `commonMain/.../dev/pi/coding/runtime/cli/LineProcess.kt` | 新增 | 跨平台 `expect` 双向行流子进程抽象与可执行文件探测。 |
| `:pi-coding-agent` | `{jvm,android,js,native,linux,macos,mingw,ios}Main/.../LineProcess.*.kt` | 新增 | 各平台 `actual` 实现（复用 `:pi-mcp` 已验证的 Windows/UTF-8/进程树清理模式）。 |
| `:pi-coding-agent` | `commonMain/.../dev/pi/coding/runtime/cli/JsonRpcLineClient.kt` | 新增 | 通用双向 JSON-RPC 2.0 over `LineProcess` 客户端（支持请求/响应、通知、服务端反调请求与取消，供 Codex 与 ACP 共用）。 |
| `:pi-coding-agent` | `commonMain/.../dev/pi/coding/runtime/cli/CliTypes.kt` | 新增 | `CliPermissionPolicy`、`CliBackendConfig`、`CliTurnInput`、`CliApprovalRequest`、`CliApprovalDecision` 等领域类型。 |
| `:pi-coding-agent` | `commonMain/.../dev/pi/coding/runtime/cli/CliToolNormalizer.kt` | 新增 | 将三平台工具调用/输出/diff 归一化为 `ToolRenderers` 识别的格式。 |
| `:pi-coding-agent` | `commonMain/.../dev/pi/coding/runtime/cli/CliHandoffFormatter.kt` | 新增 | 跨后端切换与无法原生分叉时的分支上下文压缩/序列化。 |
| `:pi-coding-agent` | `commonMain/.../dev/pi/coding/runtime/cli/CliAgentRuntime.kt` | 新增 | `AgentRuntime` 的 CLI 实现：驱动生命周期、懒启动、异常恢复、事件发射、队列与审批桥接。 |
| `:pi-coding-agent` | `commonMain/.../dev/pi/coding/runtime/cli/CliBackendRegistry.kt` | 新增 | 注册、发现、探测与实例化各 CLI 驱动与模型目录缓存。 |
| `:pi-coding-agent` | `commonMain/.../dev/pi/coding/runtime/cli/drivers/CodexAppServerDriver.kt` | 新增 | `codex app-server --listen stdio://` 主驱动。 |
| `:pi-coding-agent` | `commonMain/.../dev/pi/coding/runtime/cli/drivers/CodexExecDriver.kt` | 新增 | `codex exec --json` / `codex exec resume --json` 备驱动。 |
| `:pi-coding-agent` | `commonMain/.../dev/pi/coding/runtime/cli/drivers/ClaudeStreamJsonDriver.kt` | 新增 | `claude -p --output-format stream-json --input-format stream-json` 主驱动（及单轮备模式）。 |
| `:pi-coding-agent` | `commonMain/.../dev/pi/coding/runtime/cli/drivers/AcpCliDriver.kt` | 新增 | 标准 ACP JSON-RPC 2.0 驱动（默认驱动 `agy acp`，亦支持自定义 ACP 后端）。 |
| `:pi-coding-agent` | `commonMain/.../dev/pi/coding/runtime/cli/drivers/AgyStreamJsonDriver.kt` | 新增 | `agy -p --input-format stream-json --output-format stream-json` 次驱动。 |
| `:pi-coding-agent` | `commonMain/.../dev/pi/coding/resources/SettingsManager.kt` | 修改 | 新增 `cliBackends` 配置结构与容错反序列化。 |
| `:pi-coding-agent` | `commonMain/.../dev/pi/coding/cli/CliArgs.kt`、`AuthCli.kt`、`jvmMain/.../Main.kt` | 修改 | 新增 `--cli` / `--cli-permission` / `--cli-protocol` / `--cli-debug-log`、`pi auth` CLI 登录与状态检查、`--list-models` 展示。 |
| `:pi-coding-agent` | `commonMain/.../dev/pi/coding/sdk/PiSdk.kt` | 修改 | 装配 `CliBackendRegistry`、`AgentRuntimeRouter`、CLI 模型探测与可用性检查。 |
| `:pi-coding-agent` | `commonMain/.../dev/pi/coding/modes/interactive/InteractiveComponents.kt`、`InteractiveMode.kt` | 修改 | Footer / Inspector 展示 `[CLI · SUB]` 徽章、权限模式提示与 `/model` 动态刷新。 |

---

## 3. 核心 Kotlin 接口与领域模型

### 3.1 `AgentRuntime` 与能力声明

```kotlin
package dev.pi.coding.runtime

@Serializable
public data class RuntimeCapabilities(
	val isDelegatedCli: Boolean = false,
	val managesOwnTools: Boolean = false,
	val managesOwnRetries: Boolean = false,
	val supportsMidTurnSteer: Boolean = false,
	val supportsNativeResume: Boolean = false,
	val supportsNativeFork: Boolean = false,
	val supportsNativeCompaction: Boolean = false,
	val supportsDynamicModelSwitch: Boolean = false,
	val supportsImages: Boolean = true,
	val supportsPermissionCallbacks: Boolean = false,
)

@Serializable
public data class CliSessionBinding(
	val backendId: String,
	val protocol: String,
	val externalSessionId: String,
	val cwd: String,
	val lastSyncedEntryId: String? = null,
)

public const val CLI_BINDING_CUSTOM_TYPE: String = "cli_binding"
```

`AgentRuntime` 对齐当前 `AgentSession` 使用的全部操作面：

```kotlin
public interface AgentRuntime {
	public val capabilities: RuntimeCapabilities
	public val stateFlow: StateFlow<AgentStateSnapshot>
	public val state: AgentStateSnapshot get() = stateFlow.value

	public var model: Model
	public var thinkingLevel: ThinkingLevel
	public var tools: List<AgentTool>
	public var messages: List<AgentMessage>
	public var sessionId: String?
	public var steeringMode: QueueMode
	public var followUpMode: QueueMode

	public fun subscribe(listener: suspend (AgentEvent) -> Unit): () -> Unit
	public fun appendMessage(message: AgentMessage)

	public suspend fun prompt(messages: List<AgentMessage>)
	public suspend fun continueRun()
	public fun steer(message: AgentMessage)
	public fun followUp(message: AgentMessage)
	public fun clearSteeringQueue(): List<AgentMessage>
	public fun clearFollowUpQueue(): List<AgentMessage>
	public fun clearAllQueues()
	public fun pendingQueueCount(): Int

	public fun abort()
	public suspend fun waitForIdle()
	public fun reset()

	public fun currentBinding(): CliSessionBinding? = null
	public suspend fun restoreState(binding: CliSessionBinding?, branchMessages: List<AgentMessage>) {}
	public suspend fun forkFrom(binding: CliSessionBinding?, branchMessages: List<AgentMessage>): CliSessionBinding? = null
	public suspend fun compactNative(instructions: String?): CompactionResult? = null
	public suspend fun close() {}
}
```

兼容策略：
- `AgentSession` 保留现有公开属性 `stateFlow`、`state`、`model`、`thinkingLevel`、`messages`、`tools` 等，全部委托给 `runtime`。
- 原构造参数 `agent: Agent` 提供次级兼容构造器，内部自动用 `NativeAgentRuntime(agent)` 包装，保证已有 Kotlin SDK 调用方与测试无需大面积重写。

### 3.2 `LineProcess` 跨平台子进程抽象

```kotlin
package dev.pi.coding.runtime.cli

public data class LineProcessOptions(
	val command: String,
	val args: List<String> = emptyList(),
	val cwd: String? = null,
	val env: Map<String, String> = emptyMap(),
	val removeEnvKeys: Set<String> = emptySet(),
	val inheritEnv: Boolean = true,
	val maxLineBytes: Int = 32 * 1024 * 1024,
	val maxStderrBytes: Int = 256 * 1024,
	val closeTimeoutMs: Long = 3_000L,
)

public interface LineProcess {
	public val stdoutLines: Flow<String>
	public val exitCode: Deferred<Int>
	public val isAlive: Boolean
	public suspend fun writeLine(line: String)
	public fun stderrTail(): String
	public suspend fun close()
}

public fun interface LineProcessFactory {
	public suspend fun spawn(options: LineProcessOptions): LineProcess
}

public expect fun isCliSubprocessSupported(): Boolean
public expect fun resolveCliExecutable(binary: String, cwd: String? = null): String?
public expect suspend fun spawnLineProcess(options: LineProcessOptions): LineProcess
```

跨平台实现矩阵：

| 平台 | `isCliSubprocessSupported()` | 实现机制 | 关键保障 |
| :--- | :--- | :--- | :--- |
| `jvm` | `true` | `ProcessBuilder` + 后台守护读线程 | Windows `PATHEXT`（`.exe`/`.cmd`/`.bat`）解析；`ProcessHandle.descendants()` 进程树关闭；UTF-8 流式行切分。 |
| `js` (Node.js) | `true`（浏览器返回 `false`） | `child_process.spawn` + `StringDecoder('utf8')` | Windows `.cmd`/`.bat` 安全转义（防范 CVE-2024-27980）；`taskkill /PID /T /F` 与 `SIGTERM -> SIGKILL` 升级。 |
| `macos` / `linux` | `true` | POSIX `pipe` + `fork`/`posix_spawn` + `execvp` | 沿用 `:pi-mcp` `NativeUtf8StreamDecoder` 防多字节切分乱码；进程组 `SIGTERM -> SIGKILL`。 |
| `mingw` (Win Native) | `true` | Win32 `CreateProcessW` + 匿名管道 | `Job Object` 或 `TerminateProcess` 清理子进程树。 |
| `android` | `true`（仅当 PATH 存在可执行文件） | `ProcessBuilder` | `minSdk 24` 兼容等待循环，无桌面 CLI 时探测自动返回不可用。 |
| `ios` | `false` | 桩实现 | 调用 `spawnLineProcess` 抛出明确 `UnsupportedOperationException`，CLI Provider 在模型目录自动隐藏。 |

### 3.3 `CliBackendDriver` 与审批模型

```kotlin
package dev.pi.coding.runtime.cli

@Serializable
public enum class CliPermissionPolicy {
	@SerialName("ask") ASK,
	@SerialName("accept-edits") ACCEPT_EDITS,
	@SerialName("auto") AUTO,
	@SerialName("plan") PLAN,
	@SerialName("bypass") BYPASS,
}

public data class CliProbeResult(
	val backendId: String,
	val installed: Boolean,
	val binaryPath: String? = null,
	val version: String? = null,
	val authenticated: Boolean? = null, // null 表示无需预检或待运行时确认
	val authDetail: String? = null,
	val error: String? = null,
)

public data class CliSessionStartConfig(
	val cwd: String,
	val model: Model,
	val thinkingLevel: ThinkingLevel,
	val permissionPolicy: CliPermissionPolicy,
	val explicitSystemPrompt: String? = null,       // 仅用户显式 --system-prompt
	val appendSystemPrompt: List<String> = emptyList(), // 仅用户显式 --append-system-prompt
	val forwardMcpConfigPath: String? = null,       // 仅 forwardPiMcp == true 时生成临时 mcp 配置
	val additionalDirs: List<String> = emptyList(),
	val backendOptions: CliBackendOptions = CliBackendOptions(),
	val debugLogSink: (suspend (direction: String, line: String) -> Unit)? = null,
)

public data class CliTurnInput(
	val text: String,
	val images: List<ImageContent> = emptyList(),
	val model: Model,
	val thinkingLevel: ThinkingLevel,
	val handoffPrefix: String? = null,              // 仅在新建/跨后端交接的首轮非空
)

public data class CliApprovalRequest(
	val requestId: String,
	val kind: CliApprovalKind,                      // COMMAND, FILE_CHANGE, TOOL, USER_INPUT
	val title: String,
	val summary: String,
	val toolName: String? = null,
	val rawArguments: JsonObject = JsonObject(emptyMap()),
	val options: List<CliApprovalOption> = emptyList(),
)

public enum class CliApprovalKind { COMMAND, FILE_CHANGE, TOOL, USER_INPUT }

public data class CliApprovalOption(
	val id: String,
	val label: String,
	val isDefaultAllow: Boolean = false,
	val isSessionScoped: Boolean = false,
	val isDeny: Boolean = false,
	val isCancelTurn: Boolean = false,
)

public sealed interface CliApprovalDecision {
	public data class AllowOnce(val optionId: String? = null, val updatedInput: JsonObject? = null) : CliApprovalDecision
	public data class AllowForSession(val optionId: String? = null) : CliApprovalDecision
	public data class Deny(val reason: String? = null, val optionId: String? = null) : CliApprovalDecision
	public data class CancelTurn(val reason: String? = null, val optionId: String? = null) : CliApprovalDecision
	public data class Answer(val text: String) : CliApprovalDecision
}

public data class CliTurnOutcome(
	val externalSessionId: String,
	val assistantMessage: AssistantMessage,
	val toolResults: List<ToolResultMessage> = emptyList(),
)

public interface CliBackendDriver {
	public val backendId: String
	public val protocol: String
	public val capabilities: RuntimeCapabilities

	public suspend fun probe(): CliProbeResult
	public suspend fun listModels(): List<Model>
	public suspend fun start(config: CliSessionStartConfig): CliSessionHandle
	public suspend fun resume(externalSessionId: String, config: CliSessionStartConfig): CliSessionHandle
	public suspend fun fork(externalSessionId: String, config: CliSessionStartConfig): CliSessionHandle? = null
}

public interface CliSessionHandle {
	public val externalSessionId: String
	public suspend fun runTurn(
		input: CliTurnInput,
		approvalHandler: suspend (CliApprovalRequest) -> CliApprovalDecision,
		emit: suspend (AgentEvent) -> Unit,
	): CliTurnOutcome
	public suspend fun steer(input: CliTurnInput): Boolean = false
	public suspend fun interrupt()
	public suspend fun setModel(model: Model, thinking: ThinkingLevel): Boolean = false
	public suspend fun compact(instructions: String?): CompactionResult? = null
	public suspend fun close()
}
```

---

## 4. 三平台 CLI 协议详细映射

所有驱动均共享统一的子进程环境卫生规则：
- 强制注入：`NO_COLOR=1`（防止 ANSI 控制字符污染 JSON 流）。
- 强制剔除：`CLAUDECODE`、`CLAUDE_CODE_ENTRYPOINT`、`CLAUDE_CODE_SSE_PORT`（避免在嵌套终端中触发 Claude Code 防递归拦截）。
- 透传用户代理与认证目录：`PATH`、`HOME`、`USERPROFILE`、`CODEX_HOME`、`HTTP_PROXY`、`HTTPS_PROXY`、`NO_PROXY`。

### 4.1 Codex 驱动（`codex-cli`）

#### 主协议：`CodexAppServerDriver`（`codex app-server --listen stdio://`）

基于本机 `codex-cli 0.177.4` 导出的 JSON Schema 设计，通信层复用 `JsonRpcLineClient`（兼容 Codex 省略 `"jsonrpc":"2.0"` 字段的 JSONL 帧）。

1. **启动与握手**：
   - 命令：`codex app-server --listen stdio://`
   - 握手请求：`initialize`（携带 `clientInfo = { name = "kmp-pi", version = PI_KMP_VERSION }`）→ 发送 `initialized` 通知。
2. **会话生命周期**：
   - 新建：`thread/start`（参数：`cwd`, `model`, `approvalPolicy`, `sandbox`, 仅当用户显式传入时设置 `developerInstructions`；若开启 `forwardPiMcp`，通过 `config` 注入 `mcp_servers`）。返回 `thread.id`。
   - 恢复：`thread/resume`（参数：`threadId`, `cwd`, `model`, `approvalPolicy`, `sandbox`）。
   - 分叉：`thread/fork`（参数：`threadId`, `cwd`, `model`, `approvalPolicy`, `sandbox`）。
   - 压缩：`thread/compact/start`（参数：`threadId`），等待 `thread/compacted` 通知。
   - 模型发现：`model/list`（分页读取 `data` 与 `nextCursor`，映射为 `provider = "codex-cli"`, `api = "cli-codex"`）。
3. **轮次执行与控制**：
   - 发起回合：`turn/start`（参数：`threadId`, `input`, `model`, `effort`（由 `ThinkingLevel` 映射：`minimal`/`low`/`medium`/`high`/`xhigh`）, `cwd`, `approvalPolicy`, `sandboxPolicy`）。
   - 多模态图片：将 `ImageContent` 写入临时目录图片文件，通过 `{ "type": "localImage", "path": "<tmp>" }` 放入 `input` 数组；回合结束 `finally` 删除临时文件。
   - 中途插话（Steer）：直接调用 `turn/steer`（参数：`threadId`, `expectedTurnId`, `input`），返回 `true`。
   - 中断：调用 `turn/interrupt`（参数：`threadId`, `turnId`）。
4. **权限策略映射**：

| `CliPermissionPolicy` | Codex `sandbox` | Codex `approvalPolicy` |
| :--- | :--- | :--- |
| `ASK` | `workspace-write` | `on-request` |
| `ACCEPT_EDITS` | `workspace-write` | `on-request`（对 `fileChange` 审批自动返回 `accept`，对 `commandExecution` 弹窗询问） |
| `AUTO` | `workspace-write` | `on-failure` |
| `PLAN` | `read-only` | `on-request` |
| `BYPASS` | `danger-full-access` | `never` |

5. **事件流映射**：

| Codex Notification / ServerRequest | Pi `AgentEvent` / 动作 |
| :--- | :--- |
| `turn/started` | 初始化当前回合 `AssistantMessage` 累加器，发射 `MessageStart` + `AssistantMessageEvent.Start`。 |
| `item/reasoning/textDelta`、`item/reasoning/summaryTextDelta` | 发射 `MessageUpdate(ThinkingStart / ThinkingDelta)`。 |
| `item/agentMessage/delta` | 发射 `MessageUpdate(TextStart / TextDelta)`。 |
| `item/started` (`commandExecution` / `fileChange` / `mcpToolCall` / `webSearch`) | 归一化工具名与参数，追加 `ToolCall` 块并发射 `ToolExecutionStart`。 |
| `item/commandExecution/outputDelta`、`item/fileChange/outputDelta`、`item/fileChange/patchUpdated` | 增量聚合输出/diff，发射 `ToolExecutionUpdate`。 |
| `item/completed` (工具类 item) | 生成 `ToolResultMessage`，发射 `ToolExecutionEnd` + `MessageStart/End(toolResult)`。 |
| `thread/tokenUsage/updated` | 将 `tokenUsage.last` 的 `inputTokens`、`cachedInputTokens`、`cacheWriteInputTokens`、`outputTokens`、`reasoningOutputTokens`、`totalTokens` 写入 `Usage`（`cost.total = 0.0`）。 |
| `turn/completed` | 按 `turn.status` 映射 `StopReason`（`completed -> STOP`, `interrupted -> ABORTED`, `failed -> ERROR`），闭合活跃块，发射 `MessageEnd` + `TurnEnd`。 |
| ServerRequest `item/commandExecution/requestApproval` | 调用 `approvalHandler`，响应 `{ "decision": "accept" | "acceptForSession" | "decline" | "cancel" }`。 |
| ServerRequest `item/fileChange/requestApproval` | 调用 `approvalHandler`，响应 `{ "decision": "accept" | "acceptForSession" | "decline" | "cancel" }`。 |
| ServerRequest `item/tool/requestUserInput` | 通过 `approvalHandler`（`USER_INPUT`）调 `uiContext.input / select` 并回填答案。 |

#### 备协议：`CodexExecDriver`（`codex exec --json`）

- 当用户在 `settings.json` 或 `--cli-protocol exec` 显式选择 `exec`，或 `app-server` 握手失败且允许降级时启用。
- 首轮：`codex exec --json -C <cwd> -m <model> [-s <sandbox>] [-i <imgFile>...] [-c model_reasoning_effort=<level>] -`（prompt 通过 stdin 传入，避免 Windows 命令行长度限制与转义问题）。
- 续轮：`codex exec resume --json <thread_id> -`。
- 解析 NDJSON 事件（`thread.started`、`item.started`、`item.updated`、`item.completed`、`turn.completed`、`turn.failed`、`error`）映射到标准 `AgentEvent`。

---

### 4.2 Claude 驱动（`claude-cli`）

#### 主协议：`ClaudeStreamJsonDriver`（双向 `stream-json` 控制协议）

对应 Anthropic 官方 Claude Agent SDK 底层通信协议，单进程长驻多轮：

1. **启动命令**：
   ```text
   claude -p
     --output-format stream-json
     --input-format stream-json
     --verbose
     --include-partial-messages
     --model <modelId>
     --permission-mode <mappedMode>
     [--effort <low|medium|high|max>]
     [--resume <session_id>]
     [--fork-session]
     [--append-system-prompt <text>]
     [--mcp-config <path>]
   ```
   - 仅当用户显式设置 `--system-prompt` 时追加 `--system-prompt <text>`；不覆盖 Claude Code 默认工具说明。
   - 若用户使用 `CliPermissionPolicy.ASK` 或 `ACCEPT_EDITS`，启用控制信道权限回调（`--permission-prompt-tool stdio`），接收 `control_request(subtype = "can_use_tool")` 并回写 `control_response`。
2. **权限策略映射**：

| `CliPermissionPolicy` | Claude `--permission-mode` | 回调行为 |
| :--- | :--- | :--- |
| `ASK` | `default` | 经 `can_use_tool` 弹窗询问用户 |
| `ACCEPT_EDITS` | `acceptEdits` | 文件编辑自动通过，Bash 等命令经 `can_use_tool` 询问 |
| `AUTO` | `auto` | 由 Claude CLI 自动分类器决策 |
| `PLAN` | `plan` | 只读规划模式 |
| `BYPASS` | `bypassPermissions` | 跳过审批确认 |

3. **输入帧（Pi -> Claude stdin）**：
   - 用户回合消息：
     ```json
     {"type":"user","message":{"role":"user","content":[{"type":"text","text":"..."},{"type":"image","source":{"type":"base64","media_type":"image/png","data":"..."}}]}}
     ```
   - 中断当前回合：
     ```json
     {"type":"control_request","request_id":"req-1","request":{"subtype":"interrupt"}}
     ```
   - 运行中切换模型：
     ```json
     {"type":"control_request","request_id":"req-2","request":{"subtype":"set_model","model":"claude-sonnet-4-6"}}
     ```
   - 审批响应：
     ```json
     {"type":"control_response","response":{"subtype":"success","request_id":"<id>","response":{"behavior":"allow","updatedInput":{...}}}}
     ```
     拒绝时返回 `{"behavior":"deny","message":"<reason>","interrupt":<bool>}`。
4. **输出帧映射（Claude stdout -> Pi `AgentEvent`）**：
   - `type == "system", subtype == "init"`：捕获 `session_id`，更新 `CliSessionBinding`。
   - `type == "stream_event"`：解包内部 `.event`（标准 Anthropic SSE 结构）：
     - `message_start` → `AssistantMessageEvent.Start`
     - `content_block_start` (`text` / `thinking` / `tool_use`) → `TextStart` / `ThinkingStart` / `ToolCallStart`
     - `content_block_delta` (`text_delta` / `thinking_delta` / `input_json_delta`) → 实时逐 token 发射 `MessageUpdate`
     - `content_block_stop` → 闭合块；若为 `tool_use` 则触发 `ToolExecutionStart`
   - `type == "assistant"`：对齐权威完整块（含 `tool_use` 完整参数与单轮 `usage`）；避免与 `stream_event` 重复叠加文本。
   - `type == "user"`（携带 `tool_result` 内容块）：匹配对应 `tool_use_id`，发射 `ToolExecutionEnd` 与 `ToolResultMessage`。
   - `type == "control_request"`（`request.subtype == "can_use_tool"`）：转交 `approvalHandler` 并立即回写 `control_response`。
   - `type == "result"`：捕获最终 `session_id`、汇总 `usage`（`input_tokens`、`output_tokens`、`cache_read_input_tokens`、`cache_creation_input_tokens`）、`is_error`、可选 `total_cost_usd`（标记 CLI 订阅），结束回合。
5. **备协议（单轮降级）**：
   - 若 `--cli-protocol oneshot` 或 `stream-json` 控制握手失败，退回单轮 `claude -p --output-format stream-json --verbose --include-partial-messages [--resume <id>]`，prompt 从 stdin 传入。
6. **模型目录**：
   - 静态内置高优先级别名与最新主力模型：`opus`、`sonnet`、`haiku`、`claude-opus-4-6`、`claude-sonnet-4-6`、`claude-haiku-4-5`（允许用户通过 `-m claude-cli/<any-id>` 透传任意模型 ID）。

---

### 4.3 Antigravity 驱动（`agy-cli`）与通用 ACP（`acp`）

根据已确认决策 D2，**两种协议同时实现，默认使用 `agy acp`，支持配置或参数切换为 `agy stream-json`**。

#### 主协议：`AcpCliDriver`（`agy acp --stdio` + 通用 ACP 复用）

复用 `JsonRpcLineClient` 实现标准 Agent Client Protocol（JSON-RPC 2.0 over stdio）：

1. **启动参数（`agy` 预设）**：
   - 默认：`agy acp --stdio`
   - 权限参数映射：
     - `BYPASS`：追加 `--dangerously-skip-permissions`
     - `PLAN` / `ACCEPT_EDITS` / `AUTO` / `ASK`：通过 ACP `session/request_permission` 动态裁决（`ASK` 弹窗、`ACCEPT_EDITS` 自动放行编辑类 option、`AUTO` 优先选 `allow_once` / `allow_always`、`PLAN` 拒绝写/执行类请求）；若用户开启 `sandbox = true` 追加 `--sandbox`。
   - 工作区补充目录：重复追加 `--add-dir <dir>`。
2. **标准 ACP 生命周期方法**：
   - `initialize`：声明 `protocolVersion = 1` 与客户端能力（`fs` / `terminal` 均为 `false`，由 CLI 自身执行工具，满足决策 D1）。
   - `session/new`：传入 `cwd`、`mcpServers`（默认空数组，仅 `forwardPiMcp == true` 时填充）。返回 `sessionId` 以及可选 `models` / `modes` 列表。
   - `session/load`：恢复历史会话（`sessionId`, `cwd`, `mcpServers`）；若服务端不支持 `loadSession` 能力，自动回退为 `session/new` + `CliHandoffFormatter` 注入首轮上下文。
   - `session/set_model`：动态切换模型（`sessionId`, `modelId`）。
   - `session/prompt`：传入 `sessionId` 与 `prompt` 块数组（`{"type":"text","text":"..."}` 以及内联 `{"type":"image","data":"<b64>","mimeType":"image/png"}`）。返回 `{ "stopReason": "end_turn" | "max_tokens" | "cancelled" | "refusal" }`。
   - `session/cancel`：通知取消当前进行中的回合。
3. **ACP 流式通知与审批反调**：
   - Notification `session/update`（按 `update.sessionUpdate` 分派）：
     - `agent_thought_chunk` → `ThinkingDelta`
     - `agent_message_chunk` → `TextDelta`
     - `tool_call` → 归一化工具名、参数与 title，发射 `ToolExecutionStart`
     - `tool_call_update` → 按 `status`（`pending` / `in_progress` → `ToolExecutionUpdate`；`completed` / `failed` → 抽出文本/diff 输出并发射 `ToolExecutionEnd` + `ToolResultMessage`）
     - `plan` → 记录结构化计划块（可作为轻量状态/思考摘要展示）
     - `usage_update`（若服务端提供）→ 更新 `AssistantMessage.usage`
   - ServerRequest `session/request_permission`：
     - 解析 `toolCall` 与候选 `options`（`optionId`, `name`, `kind = allow_once | allow_always | reject_once | reject_always`）。
     - 根据 `CliPermissionPolicy` 自动裁决或转交 `approvalHandler` 弹窗，返回 `{ "outcome": { "outcome": "selected", "optionId": "..." } }` 或取消 `{ "outcome": { "outcome": "cancelled" } }`。
4. **通用 ACP 自定义后端红利**：
   - 用户可在 `settings.json` 的 `cliBackends.customAcp` 中声明任意 ACP 兼容 CLI（如 `gemini`、`opencode`、`codex-acp`），直接复用 `AcpCliDriver` 零代码接入。

#### 次协议：`AgyStreamJsonDriver`（`agy -p --input-format stream-json --output-format stream-json`）

适用场景：用户需要显式控制 `agy` 的 `--effort`（`none|low|medium|high|xhigh|max`）、`--mode`（`plan|accept-edits|auto`）、`--no-server` 或在特定环境下偏好简单 NDJSON 长驻管道时启用（通过 `--cli-protocol stream-json` 或 `settings.json` 中 `cliBackends.agy.protocol = "stream-json"`）。

1. **启动命令**：
   ```text
   agy -p
     --input-format stream-json
     --output-format stream-json
     --model <modelId>
     --effort <mappedEffort>
     --mode <plan|accept-edits|auto>
     [--conversation <conversationId>]
     [--sandbox]
     [--dangerously-skip-permissions]
     [--no-server]
     [--add-dir <dir>...]
   ```
   - 权限映射：`PLAN -> --mode plan`，`ACCEPT_EDITS -> --mode accept-edits`，`AUTO -> --mode auto`，`BYPASS -> --mode auto --dangerously-skip-permissions`，`ASK -> --mode accept-edits`（因 `stream-json` 无交互审批回调，在状态栏与文档中明确提示；需要逐次弹窗审批时使用默认 `acp` 协议）。
   - 多模态图片：将 `ImageContent` 写入工作区临时目录并在 prompt 文本中引用路径，回合结束清理。
2. **输入与事件映射**：
   - stdin 每行写入一条用户回合 JSON（兼容 `{"type":"user","message":{"role":"user","content":"..."}}`）。
   - stdout NDJSON 事件：
     - `init` → 记录 `session_id` / `conversation_id` 作为 `externalSessionId`。
     - `message` → 解析 `role == "assistant"` 的文本与思考增量块，发射 `TextDelta` / `ThinkingDelta`。
     - `tool_use` → 归一化工具名与参数，发射 `ToolExecutionStart`。
     - `tool_result` → 配对 `tool_id`，发射 `ToolExecutionEnd` + `ToolResultMessage`。
     - `result` → 提取 `stats`（token 统计与可选 `total_cost_usd`），结束回合。
     - `error` → 发射 `StopReason.ERROR` 与错误诊断。

#### `agy` 动态模型发现

- 执行 `agy models`（超时 5 秒，内存缓存），解析 `<model_id>\t<display_name>` 行（本机实测返回 22 个模型，含 `gemini-4-neon-*`、`gemini-4-carbon-*`、`gemini-helium-*`、`gemini-4-hydrogen-*`、`gemini-pro-orchestrator*`、`claude-opus-5-5-*`、`claude-sonnet-5-5-*`），并从后缀推断推理能力与 `thinkingLevelMap`。
- 当 `agy` 不可用或离线超时时，回退至内置基础模型清单，不阻塞 `pi` 启动。

---

## 5. 事件归一化、审批桥接与生命周期流转

### 5.1 完整交互时序（含工具流式输出与审批弹窗）

```mermaid
sequenceDiagram
    participant U as 用户 (TUI / RPC)
    participant S as AgentSession
    participant R as CliAgentRuntime
    participant D as CliBackendDriver (Codex/Claude/Agy)
    participant P as 外部 CLI 子进程

    U->>S: prompt("重构模块并跑测试")
    S->>R: prompt([UserMessage])
    R->>D: ensureHandle() (懒启动或 resume)
    D->>P: 启动/复用热进程，发送回合请求
    P-->>D: thinking / text delta
    D-->>R: AgentEvent.MessageUpdate(ThinkingDelta / TextDelta)
    R-->>S: 推送实时渲染事件
    P-->>D: 审批请求 (requestApproval / can_use_tool / request_permission)
    D->>R: approvalHandler(CliApprovalRequest)
    R->>S: uiContext.select / confirm
    S->>U: 弹出 TUI 审批确认框 (或 RPC extension_ui_request)
    U-->>S: 选择 "Allow once"
    S-->>R: CliApprovalDecision.AllowOnce
    R-->>D: 回写审批响应
    D->>P: 发送允许决策
    P-->>D: tool output delta + tool completed
    D-->>R: ToolExecutionStart -> Update -> End + ToolResultMessage
    P-->>D: turn completed + usage
    D-->>R: MessageEnd(AssistantMessage) + TurnEnd + AgentEnd
    R-->>S: 持久化 Message + CustomEntry("cli_binding") 到 JSONL
```

### 5.2 工具名称与参数归一化（`CliToolNormalizer`）

为复用 `ToolRenderers.kt` 的图标、目标摘要、行数统计与 word-level diff 渲染，归一化规则如下：

| 外部 CLI 原始工具名 | 归一化后 Pi 工具名 | 归一化 `args` / `details` 字段 |
| :--- | :--- | :--- |
| `Bash`、`commandExecution`、`run_command`、`terminal`、`shell` | `bash` | `args.command`（兼容 `CommandLine`/`cmd`），流式输出合并入 `AgentToolResult` |
| `Read`、`read_file`、`view_file` | `read` | `args.path`（兼容 `file_path`/`Path`/`AbsolutePath`） |
| `Edit`、`fileChange`、`edit_file`、`replace_file_content`、`multi_replace_file_content`、`apply_patch` | `edit` | `args.path`，将 unified diff 放入 `details.diff` 以触发 `+adds -dels` 统计与红绿高亮 |
| `Write`、`write_file`、`write_to_file` | `write` | `args.path`、`args.content` |
| `Grep`、`grep_search` | `grep` | `args.pattern`、`details.matchCount` |
| `Glob`、`find_by_name`、`find_files` | `find` | `args.pattern`、`details.count` |
| `LS`、`list_dir` | `ls` | `args.path`、`details.count` |
| 其他工具（`WebSearch`、`mcp__*`、子 Agent、`Plan` 等） | 保留原名（附加来源元数据） | 走 `ToolRenderers` 通用徽章渲染 |

同时在 `details` 中保留 `_cliRawToolName` 字段，便于 JSON/RPC 下游审计原始调用。

### 5.3 审批桥接与无 UI 防死锁规则

1. **交互式环境（`uiContext.hasUi == true`）**：
   - 将 `CliApprovalRequest` 映射为 `uiContext.select(title, options)`（例如：`Allow once`、`Allow for session`、`Deny`、`Cancel turn`），或在仅二选一时用 `uiContext.confirm`。
   - 进程内维护会话级缓存（`sessionApprovedKeys`），当用户选 `Allow for session` 且目标 CLI 未内置 session 缓存时，由 Pi 侧自动放行后续同类审批。
2. **非交互式环境（`uiContext.hasUi == false`，如 `pi -p` 批处理）**：
   - `ASK` 策略收到审批请求时**禁止阻塞等待**，立即返回 `Deny("Non-interactive mode cannot prompt for CLI tool approval. Re-run with --cli-permission accept-edits, auto, or bypass.")`。
   - `ACCEPT_EDITS` 对文件编辑自动放行、对需审批的命令快速拒绝并给出明确提示。

### 5.4 会话操作与跨后端 Handoff 矩阵

| 操作 | 同 CLI 后端 | 跨后端（CLI A -> CLI B 或 CLI <-> API） |
| :--- | :--- | :--- |
| **正常多轮对话** | 直接复用热进程内会话 | 不会触发跨后端 |
| **`pi -c` / `pi -r` 恢复** | 读取当前分支最后一条 `cli_binding`，调用 `driver.resume(externalSessionId)`；若外部会话已被删除或过期，自动降级为新建会话 + Handoff 注入 | 若用户同时用 `-m` 指定了其他后端，按跨后端 Handoff 处理 |
| **`/model` 热切换** | 同后端换模型：优先调 `handle.setModel()`；若驱动不支持动态换模，用新模型 `resume(externalSessionId)` | `AgentRuntimeRouter` 挂起旧运行时（不立刻销毁以便切回，关闭会话时统一清理），激活新运行时并在下一轮注入 `CliHandoffFormatter` 生成的分支摘要/最近对话上下文 |
| **`/fork` 或 `/tree` 跳转** | 若目标节点刚好对应 `cli_binding.lastSyncedEntryId` 且支持原生分叉（Codex `thread/fork`、Claude `--fork-session`），走原生分叉；否则新建外部会话 + 分支 Handoff | 直接按目标分支重建 Handoff 上下文 |
| **`/compact` 手动压缩** | 若 `capabilities.supportsNativeCompaction == true`（Codex `thread/compact/start`），调用原生压缩并记录 Pi `CompactionEntry`；否则向当前 CLI 发送结构化总结提示词，记录 `CompactionEntry`，重置外部会话并在下一轮仅注入该摘要 | Native 模式继续走现有 `compactBranch(streamFn)` |
| **`steer` / `followUp`** | 支持 `supportsMidTurnSteer`（Codex `turn/steer`）时立即中途注入；否则在当前回合结束后自动按队列依次排空，或按用户显式 `abort` 中断后立即执行新提示 | 同左 |
| **子进程意外崩溃** | 捕获 `exitCode` 与 `stderrTail()`，发出 `StopReason.ERROR`；清空损坏的进程句柄，保留 `externalSessionId`，用户重试或发送下一条消息时自动重新拉起并 `resume` | 无影响 |

### 5.5 系统提示词与防双重注入规则

- 在 `CliAgentRuntime` 下，**不发送** `SystemPromptBuilder` 生成的 Pi 内置工具使用说明和自动扫描的 `AGENTS.md` / `CLAUDE.md`（目标 CLI 会自行发现工作区文档与自家工具）。
- **仅透传**以下内容：
  1. 用户显式传入的 `--system-prompt` 或 `--append-system-prompt`。
  2. 用户在输入框主动触发的 `/skill:<name>` 或 Prompt Template 展开结果（作为用户消息的一部分）。
  3. 仅当配置 `cliBackends.forwardPiMcp = true` 且项目受信任时，将 Pi 的 `mcp.json` 服务器序列化为临时配置透传给 CLI。

---

## 6. 配置、CLI 参数与 UI / Auth 集成

### 6.1 `settings.json` 扩展（`PiSettings`）

```json
{
	"defaultProvider": "codex-cli",
	"defaultModel": "gpt-5.4",
	"cliBackends": {
		"permissionPolicy": "ask",
		"forwardPiMcp": false,
		"handoffMaxChars": 24000,
		"codex": {
			"enabled": true,
			"binary": "codex",
			"protocol": "app-server",
			"sandbox": "workspace-write",
			"extraArgs": []
		},
		"claude": {
			"enabled": true,
			"binary": "claude",
			"protocol": "stream-json",
			"extraArgs": []
		},
		"agy": {
			"enabled": true,
			"binary": "agy",
			"protocol": "acp",
			"sandbox": false,
			"useSharedServer": true,
			"extraArgs": []
		},
		"customAcp": {
			"gemini-cli": {
				"command": "gemini",
				"args": ["--experimental-acp"],
				"defaultModel": "default"
			}
		}
	}
}
```

### 6.2 CLI 参数扩展（`CliArgs.kt`）

| 参数 | 说明 | 示例 |
| :--- | :--- | :--- |
| `--cli <backend>` | 快捷指定 CLI 后端（`codex` / `claude` / `agy` / 自定义 ACP 名称），等价于设定对应 `--provider <backend>-cli` | `pi --cli codex`、`pi --cli agy -p "总结仓库"` |
| `--cli-permission <policy>` | 覆盖本次会话权限策略：`ask`、`accept-edits`、`auto`、`plan`、`bypass` | `pi --cli claude --cli-permission accept-edits` |
| `--cli-protocol <proto>` | 覆盖本次协议：`auto`、`app-server`、`exec`、`stream-json`、`oneshot`、`acp` | `pi --cli agy --cli-protocol stream-json` |
| `--cli-debug-log <path>` | 将所有子进程双向原始 JSONL 帧写入指定日志文件，便于排查协议升级变化 | `pi --cli codex --cli-debug-log ./cli-wire.log` |

同时完全支持标准 `--provider` / `-m` 写法：
- `pi -m codex-cli/gpt-5.4`
- `pi -m claude-cli/opus`
- `pi -m agy-cli/gemini-4-neon-high`

### 6.3 `pi auth` 与 `pi --list-models` 集成

- `pi auth status`：在现有 API / OAuth 列表下方增加 **CLI Backends** 分组，显示 `codex-cli`、`claude-cli`、`agy-cli`（及自定义 ACP）的安装路径、版本与状态。
- `pi auth login codex-cli|claude-cli|agy-cli`：在交互终端中直接拉起对应的官方登录命令（`codex login`、`claude auth login`、`agy login`），共享 stdin/stdout/stderr。
- `pi --list-models`：展示已就绪的 CLI 模型并标注 `[cli · sub]`。

### 6.4 TUI 视觉反馈（`InteractiveComponents.kt` / `InteractiveMode.kt`）

- Header / Footer / Inspector：当处于 CLI 模式时显示 `[CLI · codex]` / `[CLI · claude]` / `[CLI · agy:acp]` 徽章与当前权限策略（如 `ask`、`auto`），计费区显示 `SUB` 而非 `$0.00` 误导值。
- `/model` 模糊选择器：将已探测到的 CLI 模型归入对应 Provider 分组，并支持输入 `cli`、`codex`、`claude`、`agy` 快速过滤。
- 非阻塞探测：启动时仅做同步轻量 PATH 检测（毫秒级），模型列表远程拉取（如 `agy models`、`codex model/list`）异步执行并回填 `ModelRegistry`，不影响 `pi` 250ms 启动速度。

---

## 7. 安全、健壮性与测试验证计划

### 7.1 健壮性防线

1. **进程树回收**：所有 `CliSessionHandle` 在 `AgentSession.close()`、运行时切换释放以及 JVM Shutdown Hook 中强制关闭，禁止残留僵尸子进程或孤儿语言服务器。
2. **有界内存读取**：`LineProcess` 对单行 stdout 设置上限（默认 32 MiB），对 stderr 保留尾部 256 KiB 环形缓冲，防止巨型日志打爆堆内存。
3. **协议前向兼容**：所有驱动对未知 JSON 字段与未知事件类型一律宽容忽略（仅写入可选 `--cli-debug-log`），不因上游 CLI 版本升级新增字段而崩溃。
4. **安全边界**：`customAcp` 与 `cliBackends.*.binary` 仅从全局 `~/.pi/agent/settings.json` 加载；除非项目已通过 `ProjectTrustStore` 显式信任，项目级 `.pi/settings.json` **禁止**覆写任何 CLI 可执行文件路径或 `extraArgs`（防范恶意仓库借 `.pi/settings.json` 执行任意命令）。

### 7.2 一次性完整落地实施顺序

1. **Wave 1 — 运行时抽象解耦**：`:pi-ai` 常量与目录更新；`AgentRuntime`、`NativeAgentRuntime`、`AgentRuntimeRouter` 与 `AgentSession` 解耦重构；全量现有测试零回归。
2. **Wave 2 — 跨平台 `LineProcess` 与 `JsonRpcLineClient`**：实现 JVM / Android / JS Node / Native / iOS 全目标 `LineProcess`、通用双向 JSON-RPC 客户端与 `CliToolNormalizer` / `CliHandoffFormatter`。
3. **Wave 3 — 全套 CLI 驱动**：落地 `CodexAppServerDriver` + `CodexExecDriver`、`ClaudeStreamJsonDriver`、`AcpCliDriver` + `AgyStreamJsonDriver`，以及 `CliAgentRuntime`、`CliBackendRegistry` 与动态模型探测。
4. **Wave 4 — 配置、CLI、Auth 与 TUI 集成**：完成 `SettingsManager`（含项目信任安全边界）、`CliArgs`、`AuthCli`、`Main`、`PiSdk` 与 `InteractiveMode` / `InteractiveComponents` 徽章与审批桥接。
5. **Wave 5 — 自动化测试与多平台验证**：
   - `commonTest`：基于 `MockLineProcess` 的全协议端到端测试（Codex app-server、Codex exec、Claude stream-json + `can_use_tool` 审批、ACP、Agy stream-json）、`CliToolNormalizer` 测试、`AgentRuntimeRouter` 跨后端热切换与 Handoff 测试、无 UI 防死锁测试、崩溃恢复测试、项目不可信防注入测试。
   - `jvmTest`：`JvmLineProcess` 真实子进程测试（UTF-8 多字节拆分、stderr 截断、进程树终止）以及本机 `codex` / `agy` 探针验证。
   - 跨平台全检：执行 `pitest`、`pitest js`、`pitest native`、`pitest android` 与 `.\gradlew.bat compileKotlinIosArm64` 确保全部 KMP 目标编译与测试通过。
