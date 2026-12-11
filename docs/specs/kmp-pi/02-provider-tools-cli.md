# 阶段 2 · Provider、工作区工具与 JVM CLI

将阶段 1 的循环接入一个配置明确的 OpenAI Chat Completions 兼容端点，交付可在临时仓库运行的 `kmp-pi` CLI。上游依据为 `pi/packages/ai/src/api/openai-completions.ts`、`pi/packages/ai/src/api/transform-messages.ts`、`pi/packages/coding-agent/src/core/tools/` 和 `pi/packages/coding-agent/src/modes/` 的 `print-mode.ts` 与 `json-event.ts`。

## HTTP provider

`:pi-provider-http` 已实现。生产代码位于 `commonMain`，编译依赖 `:pi-ai` 和 Ktor 客户端。版本目录使用 Ktor 3.2.3 与 `kotlinx-serialization` 1.8.1。JVM 回环测试装配 CIO 与 `AgentRunner`。

1. 宿主创建 `HttpClient`，配置引擎和超时，然后构造 `OpenAiChatCompletionsProvider(client, endpoint, model, apiKey, maxRetries)`。`endpoint` 指向完整的 Chat Completions URL，`OpenAiChatModel` 声明 `ModelId`、上下文窗口、最大输出 token 和工具能力。输出上限写入 `max_completion_tokens`，输入超限由服务端判定。`apiKey` 为 `null` 或空白字符串时省略 `Authorization` 头。CLI 从 `KMP_PI_API_KEY` 读取 Bearer 凭据。
2. 请求使用单 choice 的文本和 `tool_calls` 协议，并设置 `stream_options.include_usage`。历史投影略过 `Aborted`、`Error` 回复以及仅含思考或空白文本的回复。每个工具批次按调用 ID 回灌一次结果。未匹配的结果和重复结果略过，缺失结果在下一条用户或 assistant 消息或请求历史结束前补上 `No result provided`。批次中的 system 消息暂存到该批次闭合后发送。空白工具输出以 `(no tool output)` 发送。合成结果和消息排序只用于请求投影。会话保留原有回复、思考和结构化工具详情。 [Chat Completions API](https://developers.openai.com/api/reference/resources/chat/subresources/completions/methods/create/)
3. SSE 按 UTF-8 解码，以 LF、CRLF 或 CR 分行，以空行分隔事件并合并多行 `data`。单行正文最多 1 MiB，每个事件合并后的 `data` 最多 1,048,576 个 UTF-16 代码单元。文本和思考按各自首次出现的顺序排列，工具调用随后按索引排序。按索引拼接工具参数时，`id` 与 `function.name` 可缺失或为空字符串，已有值继续有效。同一索引的非空标识冲突返回 `InvalidResponse`。完整调用须有非空白名称，ID 须非空白且唯一。参数无法解析为 JSON 对象时携带 `argumentsError`，由内核回灌 `INVALID_ARGUMENTS`。达到长度上限时保留已有 ID 和名称的调用，供内核回灌截断结果。 [SSE 帧格式](https://html.spec.whatwg.org/multipage/server-sent-events.html#event-stream-interpretation)
4. 收到 `finish_reason` 后继续读取用量尾帧，直到 `[DONE]` 或事件完整的 EOF。用量保留未知值与零的区别，`inputTokens` 为扣除已知缓存读写后的输入量。缺失停止原因返回 `MissingTerminal`，不完整帧和无效增量返回 `InvalidResponse`，传输断开返回 `Stream`。收到可读取的 `Content-Length` 时，EOF 会校验声明的字节数。调用方取消以协程取消向上传播。 [Ktor 响应流](https://ktor.io/docs/client-responses.html#streaming)
5. `ModelFailure.Provider.code` 以 `authentication`、`rate_limit`、`insufficient_quota`、`timeout`、`context_length_exceeded` 和 `unavailable` 区分鉴权、限流、配额、超时、上下文长度和服务可用性。当响应错误缺少明确 `code` / `type` 时，若 `error.message` 满足 `isContextOverflowErrorMessage` 且不含限流/节流文言，仍归类为 `context_length_exceeded`（固定脱敏消息 `Chat Completions rejected the input size`）。本地模型配置不符使用 `invalid_request`，内容过滤使用 `content_filter`，SSE 错误和未分类的 HTTP 状态分别使用 `remote_error` 或 `http_<状态码>`。诊断来自固定消息与 HTTP 状态码。`maxRetries` 默认为 `0`。启用后，可恢复的超时、限流和服务端暂时错误仅在可见增量、工具片段或停止原因出现前重试。默认等待 250 ms。HTTP 错误响应的 `Retry-After` 可指定 0–10 秒的整数，其他值直接返回错误。

## 工具

已注册 `:pi-tools`，公开依赖 `:pi-agent-core`。`commonMain` 提供 `WorkspaceReadOperations`、`WorkspaceSearchOperations`、`WorkspaceWriteOperations`、`WorkspaceProcessOperations` 宿主契约，以及 `WorkspaceTools` 装配入口、工具类、结构化结果与 `truncateHead` / `truncateTail`。统一 diff、glob、UTF-8 解码和有界进程捕获在模块内部实现。`jvmMain` 的公开入口 `JvmWorkspace` 使用内部的 `JvmWorkspaceSearch` 与 `JvmShellRunner`，以真实根路径 `rootPath` 执行文件、检索与进程操作。默认权限为 `allowWrite = false` 和 `allowShell = false`，暴露 `read`、`ls`、`find`、`grep`。

| 边界 | 实施 |
| --- | --- |
| 工作区 | `JvmWorkspace` 先做词法与盘符检查，再沿规范化路径逐段校验真实路径，核对符号链接、Windows NTFS junction、悬空链接和跨卷路径。解析到工作区内的常规文件或目录后，打开常规文件时禁用跟随最终路径分量的链接。部署隔离负责约束可并发修改目录树的外部进程。`WorkspaceTools.readOnlyRegistry(readOps)` 仅传读操作时暴露 `read`，传入 `searchOperations` 时暴露 `read`、`ls`、`find`、`grep`；`JvmWorkspace.readOnlyRegistry()` 及 `JvmWorkspace.registry()`（在 `allowWrite = false` 且 `allowShell = false` 时）默认暴露 `read`、`ls`、`find`、`grep`，分别按 `allowWrite = true` 开放 `write`/`edit`、按 `allowShell = true` 开放当前配置平台的 `bash` 或 `powershell`。 |
| 检索 | `ls` 接受可选目录 `path`（默认 `"."`）与正整数 `limit`（默认 `500`）。结果包含点文件，目录加 `/` 后缀，按大小写不敏感的字典序排列。越界链接和不可验证的 junction 被跳过，词法目标位于工作区内的悬空符号链接按文件条目显示。`find` 接受 glob `pattern`、可选目录 `path` 与 `limit`（默认 `1000`）。全小写模式忽略大小写，含大写时按大小写匹配。无 `/` 的模式匹配文件名，含 `/` 的模式匹配相对路径并兼容 `\` 分隔符。`grep` 支持单文件或目录、正则或 `literal = true` 字面量、`ignoreCase`、`glob`、去重的 `context` 上下文与 `limit`（默认 `100`）。`find` 与 `grep` 在证实存在额外匹配时提示数量上限。 |
| 修改 | 宿主通过 `JvmWorkspace(root, allowWrite = true)` 或 `WorkspaceWriteOperations` 授予 `write`、`edit`。拒绝授权时返回 `policy_denied`。`write` 按 UTF-8 创建或原子覆盖常规文件，并按需创建父目录。目录、`.`/`..` 末段、非常规文件与带 `/` 或 `\` 后缀的路径按原因拒绝。`edit` 在归一化 CRLF 后要求 `oldText` 唯一匹配，保留 BOM 和替换范围外的原始字节，新插入的换行符沿用匹配起始行的行尾。结果包含统一 diff 与 `firstChangedLine`，diff 遵守 `maxDiffBytes` 并标注文件末尾的无换行变化。`JvmWorkspace` 按规范目标路径持有 `Mutex`，在同目录写 `.kmp-pi-*.tmp`，原子移动前校验 `FileStamp`（存在性、大小、修改时间及 SHA-256）。发现外部改动时返回 `file_conflict`。I/O 交接处取消也会清理暂存文件。目标文件系统缺少原子移动能力时返回 `execution_failed`。 |
| 进程 | 宿主通过 `JvmWorkspace(root, allowShell = true, shellConfig = ...)` 或 `WorkspaceProcessOperations` 授予 `bash` 或 `powershell`。拒绝授权时返回 `policy_denied`。`JvmShellPreference` 决定默认工具，Unix 默认 Bash，Windows 默认 PowerShell，可显式配置 Git Bash。Bash 通过 `-c` 执行。PowerShell 使用 `-NoLogo -NoProfile -NonInteractive -Command`，设置 UTF-8 并保留退出码，超长命令通过 `-Command -` 传入。子进程以 `rootPath` 为 `cwd`，从平台基线和 `allowedEnvVars` 选择继承变量并执行筛选，随后合并宿主显式提供的 `extraEnvironment`。计时和合并 stdout/stderr 的读取在写入 stdin 前启动。`RollingOutputBuffer`（默认 `1 MiB`）按 UTF-8 边界保留尾部并发布 `ToolContext.reportProgress`。支持可选正数秒级 `timeout`（最大 `86400` 秒），超时或取消时终止 shell 和可追踪的后代进程并关闭句柄。协程取消抛出 `CancellationException`。OS 级隔离由部署环境提供。 |
| 结果 | `ReadTool` 将内容限制在 `2000` 行与 `51200` 个 UTF-8 字节内（`truncateHead`），`LsTool`/`FindTool`/`GrepTool` 均受条目/匹配上限、`2000` 行与 `51200` 字节限制（`truncateHead`），`ShellTool`（`BashTool`/`PowerShellTool`）将输出限制在末尾 `2000` 行与 `51200` 字节内（`truncateTail`，末行单行超限时按 UTF-8 边界截尾并标记 `lastLinePartial`）。`ReadToolDetails`、`LsToolDetails`、`FindToolDetails`、`GrepToolDetails`、`WriteToolDetails`、`EditToolDetails` 与 `ShellToolDetails` 分别记录读取截断与范围、目录条目与上限、匹配路径与上限、命中计数/长行截断与上限、写入字节与新建标记、编辑 diff/首行变更/写入字节数，以及 shell 类型、命令、退出码、`timedOut`、截断信息与总输出字节数。路径、范围、权限、冲突、超限或进程执行失败可通过 `not_found`、`invalid_arguments`、`policy_denied`、`file_conflict` 和 `execution_failed` 区分。内核在参数校验阶段拒绝请求时返回 `ToolFailure.Kind.INVALID_ARGUMENTS`。 |

`offset` 和 `limit` 可省略或传 `null`，实际数值须为 1 至 `Int.MAX_VALUE` 的整数。流读取至 EOF，以便校验 UTF-8 并计算总行数。指定行范围时用 LF 连接所选行。完整范围将文件末尾的 LF 纳入字节预算。超出预算导致后续行未显示时，返回续读偏移。首行超过预算时返回单行超限提示。仅省略末尾 LF 时记录字节截断，所有行均已显示。`TruncationResult.totalBytes` 的序列化字段沿用 `Int`，流统计超过上限时记录 `Int.MAX_VALUE`。

`WorkspaceReadOperations.openRead` 成功时将流交给调用者关闭。`read` 与 `grep` 共用 JVM 文件流交接，交接前取消时关闭已打开的句柄。`ReadTool` 在读取结束或取消时关闭流，保留先发生的错误。独立的关闭失败使用 `execution_failed`。

`find` 的 glob 支持 `*`、`**`、`?`、字符类及 `{a,b}` 展开。`find` 与目录 `grep` 加载祖先和子目录的 `.gitignore`，跳过无法编译的规则、`.git` 与 `.kmp-pi-*.tmp`，仅递归进入工作区内的常规目录。用户提供的 glob 无法编译时返回 `invalid_arguments`。`grep` 对候选文件逐块校验 UTF-8，识别匹配后仍扫描后续字节以排除含 NUL 或非法 UTF-8 的文件。匹配行用 `:` 分隔，上下文行用 `-` 分隔。行内容默认截到前 `500` 个 UTF-16 代码单元，截断位置落在代理对中间时退到字符边界，再附截断提示。两种搜索保留 JVM 自带实现，上游 `find` / `grep` 的行为参照分别来自 `fd` 与 `ripgrep`。

阶段 2 的 `edit` 契约按单个 `oldText` / `newText` 处理一次替换。固定上游使用 `edits[]`。阶段 6 的兼容性用例按承诺的工具参数和输出行为编写。 [兼容性验收](06-compatibility-release.md)

从父进程继承的环境变量会滤掉 `KMP_PI_*`、常见凭据及 `BASH_ENV`、`LD_PRELOAD`、`LD_LIBRARY_PATH`、`LD_AUDIT`、`DYLD_*`、`JAVA_TOOL_OPTIONS`、`NODE_OPTIONS`、`PWD` 等变量。`extraEnvironment` 是由宿主构造的显式覆盖值，Windows 按不区分大小写的键合并。Windows 探测 Git Bash 时跳过 `System32` 与 `SysWOW64` 的 WSL 启动器。若取消发生在进程已启动而调用方尚未收到句柄时，`JvmShellRunner` 负责终止和清理该进程。

## CLI

已注册 JVM 应用 `:pi-cli`。CLI 和发行包内六个项目库从版本目录读取 Java 11 字节码目标。`installDist` 生成 `bin/kmp-pi` 和 `bin/kmp-pi.bat`。`-p`、`--print` 或 `--mode json` 接收一个非空提示并启动一次运行，同时指定 `-p` 和 `--mode json` 时输出 JSONL。`--` 可传以 `-` 开头的提示。`--help` 显示参数说明。

默认使用内存会话。阶段 3 为 print、JSON 和 RPC 提供 `--new-session <文件>` 和 `--session <文件>`，分别创建持久日志和继续同一工作区的会话。恢复请求使用当前分支的摘要及保留消息，恢复诊断覆盖完整活跃分支。RPC 用 stdin JSONL 接收提示、运行中入队、显式压缩、空闲时新建和切换会话、取消和状态查询。 [JVM CLI 持久会话](03-sessions-context-rpc.md#jvm-cli-持久会话) · [RPC 子集](03-sessions-context-rpc.md#rpc-子集)

- `--import-session <Pi 文件> --new-session <文件> [--cwd <目录>]` 可独立导入支持的 Pi JSONL v3 会话，成功时向 stdout 写出目标路径。导入不连接模型，后续加载沿用持久会话契约。 [Pi JSONL v3 导入](03-sessions-context-rpc.md#pi-jsonl-v3-导入)
- `--rpc-models <文件>` 仅用于 RPC，在创建会话前读取宿主的 UTF-8 JSON 模型目录。各项包含 `id`、`maxOutputTokens` 和可选 `contextWindow`，共用启动时端点与凭据。空闲时 `set_model` 选择目录项，`get_available_models` 返回目录；省略窗口关闭该模型的压缩。 [RPC 模型切换](03-sessions-context-rpc.md#rpc-模型切换)
- 持久 RPC 的 `get_entries` 查询原始 KMP 条目和 leaf，支持追加顺序的 `since` 游标；空闲时 `set_leaf` 选择已有节点或显式 null，回执同步位置后交付可选恢复诊断。保留宿主模型与工具授权，历史调用不执行。 [RPC 条目与分支选择](03-sessions-context-rpc.md#rpc-条目与分支选择)
- `--endpoint` 指定完整 HTTP(S) Chat Completions URL，端点必须含主机，用户名、密码和片段会被拒绝。`--model` 指定该端点的模型 ID，`--provider` 默认且当前只接受 `openai`。`--max-output-tokens` 接受正整数，默认 `4096`。持久会话可用大于输出预算的 `--context-window <数量>` 启用提示前自动压缩和 RPC 显式压缩，输入长度仍由服务端核验；另可用 `--overflow-recovery` 显式启用单次上下文超限恢复与重试（要求搭配 `--new-session`/`--session` 以及 `--context-window`，或 RPC 下至少一个含窗口的 `--rpc-models` 项；不得与 `--import-session` 混用，参数非法时在建文件及发请求前以退出码 `2` 拒绝）。CIO 的连接超时为 10 秒、socket 空闲超时为 60 秒，HTTP 重定向返回诊断。环境变量 `KMP_PI_API_KEY` 为空白时无需鉴权头。 [自动压缩契约](03-sessions-context-rpc.md#提示前自动压缩) · [超限恢复与单次重试](03-sessions-context-rpc.md#超限恢复与单次重试) · [RPC 显式压缩](03-sessions-context-rpc.md#rpc-显式压缩)
- `--cwd` 默认为当前目录。默认模型可见且可执行的工具为 `read`、`ls`、`find`、`grep`。`--allow-write` 授权 `write` 与 `edit`，`--allow-shell` 授权当前平台工具。`--tools` 按逗号分隔的名称收窄已授权集合，`--no-tools` 选择空集合。显式选择未授权工具会在发送请求前报参数错误。模型请求注册表外工具时，内核按调用 ID 回灌 `UNKNOWN_TOOL`。
- print 等待内存运行的 `AgentRun.awaitResult()` 或持久运行的 `SessionRun.awaitSettled()`，从最后一条助手消息提取文本块，逐块追加 LF 并以 UTF-8 写 stdout。成功退出为 `0`。达到输出上限时保留已收到的文本，诊断写 stderr 并返回 `1`。模型、运行故障或内核取消返回 `1`，参数和工作区配置错误返回 `2`。工具结果、中间轮次和思考块留在运行记录中。
- Ctrl+C 触发 JVM 关闭时，钩子取消宿主协程并等待内核、工具和 CIO 客户端清理。print 在运行作用域结束后输出。JSONL 的写线程独立于运行作用域，关闭钩子在运行清理后最多等待 500 ms 排空。接收端持续读取时可收到取消的收尾事件。管道持续阻塞时，进程清理后退出，接收端可能只收到前缀或不完整的末行。

### JSONL 事件契约

`--mode json` 以 UTF-8 写 stdout，每条记录以 LF 结束。消费者按 LF 分帧，消息正文的 Unicode 行分隔符属于字符串。首条记录是 `type: "session"`、`version: 3`、会话 `id`、UTC ISO 8601 创建时间 `timestamp` 和规范路径 `cwd`。CLI 新建会话使用 UUID，持久会话续用日志的 ID 与创建时间。事件字段对照固定上游的 `docs/json.md`、`json-event.ts` 和 `session-manager.ts`。

| 事件 | 字段与顺序 |
| --- | --- |
| `session_recovery` | 恢复时如修复半写尾行、发现未确认工具调用或运行终止诊断，在会话头之后和 `agent_start` 之前输出 KMP 恢复记录。 [恢复字段](03-sessions-context-rpc.md#jvm-cli-持久会话) |
| `session_compaction` | KMP 扩展。提示前压缩在会话头和可选恢复记录之后、`agent_start` 之前报告（`status` 为 `applied`、`failed` 或 `aborted`）；开启 `--overflow-recovery` 时，首次失败后的恢复压缩在首次 `agent_end` 之后、重试 `agent_start` 或 `agent_settled` 之前输出（`status` 为 `applied`、`failed`、`aborted` 或 `skipped`，并携带 `reason: "overflow"` 与布尔 `willRetry`）。`failed` 携带脱敏 `errorMessage`。 |
| `agent_start`、`turn_start` | 仅含 `type`。每次模型调用占一个 turn。 |
| `message_start`、`message_end` | `message` 携带毫秒时间戳和角色内容。同一消息的时间戳保持一致。assistant 以 `pending` 开始，结束记录包含权威内容、`model`、`provider`、`api`、`usage` 和 `stopReason`。模型故障附脱敏的 `errorMessage`。 |
| `message_update` | 携带 `usage` 和 `assistantMessageEvent`。文本与思考各有带 `contentIndex` 的开始、增量和结束事件。参数片段由 HTTP provider 汇总，解析后的工具块在消息提交时产生 `toolcall_start`（`id`、`toolName`）与 `toolcall_end`（`toolCall`）。计量字段采用 Pi 的 `input`、`output`、`cacheRead`、`cacheWrite`、`totalTokens` 和 `cost`。未知计量及成本填 0，最终消息使用服务端已上报的 token 数。 |
| `tool_execution_start`、`tool_execution_update`、`tool_execution_end` | 用相同的 `toolCallId` 与 `toolName` 关联。开始和进度携带原始 `args`，进度带 `partialResult`。结束事件携带含 `content` 与可选 `details` 的 `result`，以及 `isError`。当实际进入 `AgentTool.execute` 时，结束事件和随后的 `toolResult` 消息均携带单调时钟测得的 `durationMs`。未知工具、参数校验拒绝、截断和执行前取消均省略该字段。Chat Completions 请求的工具结果仍按调用 ID 发送文本。 |
| `turn_end`、`agent_end`、`agent_settled` | 每轮结束携带最终 assistant `message` 和按执行顺序排列的 `toolResults`。每次内核运行结束输出 `agent_end`（携带本次运行独立清理后的 `messages` 与 `willRetry: false`）。恢复重试成功后会产出第二对 `agent_start` / `agent_end`。CIO 关闭后对整个会话运行输出唯一一次 `agent_settled`。持久运行取会话的 `SessionSettled`，内存运行取内核终态。`aborted` 表示运行以取消收尾。 |

JSON 模式通过 `promptWithOrderedEvents` 或有序的 `promptWithSessionEvents` 从第一条运行事件开始收集。单一写线程按顺序逐行刷新。消费落后时，进度、工具启动和轮次推进在锁外等待容量。已接收的终止回复、已完成的工具结果和取消收尾仍可提交。取消时为已接纳批次中尚未完成的调用补齐结果。内核默认的 `prompt` 继续提供用于实时订阅和快照恢复的有界回放。 [内核契约](01-agent-core.md#运行顺序) · [会话收尾事件](03-sessions-context-rpc.md#会话收尾事件)

JSON 协议写完后返回 `0`，模型错误、模型取消和长度停止由 `stopReason` 表示。参数或工作区配置错误返回 `2`。内核故障、达到 turn 上限或 stdout 写失败返回 `1`，诊断写 stderr。Windows Ctrl+C 的进程退出码为 `130`。

RPC 复用运行、消息、工具和收尾事件。开启新运行的 `started` 回执出现在该运行事件之前，入队的 `queued` 回执可与当前运行事件交错。显式压缩的摘要结果由 `compact` 命令响应交付。连接空闲时，可用 `new_session` 开始新对话，也可用 `switch_session` 恢复已有日志。切换成功回执后交付可选的 `session_recovery`。RPC 的退出码反映进程内的标准流和会话写入故障。 [RPC 子集](03-sessions-context-rpc.md#rpc-子集) · [RPC 切换会话](03-sessions-context-rpc.md#rpc-切换会话)

## 验收

### HTTP provider 切片

2026-12-02 在 Windows JDK 17 执行以下命令。三个模块共 31 项 JVM 测试通过，其中 provider 14 项。干净构建通过，项目清单包含 `:pi-provider-http`。

```powershell
.\gradlew.bat --offline --rerun-tasks :pi-ai:jvmTest :pi-agent-core:jvmTest :pi-provider-http:jvmTest
.\gradlew.bat --offline clean build projects
```

- 回环 SSE 覆盖跨 HTTP 块的 Unicode、多行数据、用量尾帧和可接受的 EOF。`AgentRunner` 按索引执行两个合成工具调用，在下一次请求验证原 ID、参数与结果。
- 协议和传输测试覆盖缺失终止、残帧、无效 UTF-8、错误参数、长度停止、连接提前关闭及超时。取消和下游异常会结束当前收集。
- 用合成凭据验证鉴权、上下文超限、配额与节流的脱敏错误。重试测试覆盖输出前恢复、输出后终止及 `Retry-After` 上限。

### 只读 read 工具切片

2026-12-02 在 Windows JDK 17 执行以下命令。四个模块共 40 项 JVM 测试通过（其中 `:pi-tools` 9 项，6 项 `commonTest`、3 项 `jvmTest`），干净构建通过，项目清单包含 `:pi-tools`。

```powershell
.\gradlew.bat --offline --rerun-tasks :pi-ai:jvmTest :pi-agent-core:jvmTest :pi-provider-http:jvmTest :pi-tools:jvmTest
.\gradlew.bat --offline clean build projects
```

- `commonTest` 验证 `truncateHead` 行/字节预算、参数校验、`Utf8ChunkDecoder` 跨块多字节 UTF-8 与截断异常、空文件/单行超限/`offset`+`limit` 提示、协程取消时流关闭，以及 `AgentRunner` 工具结果与 `ReadToolDetails` 回灌。
- `jvmTest` 在临时工作区验证多轮 `read` 工具回灌、`2100` 行与超 `50.0KB` 截断、相对/绝对越界、跨卷及盘符相对路径拦截、符号链接（含越界目录/悬空链接）与 Windows NTFS junction（含越界/内部/悬空 junction）的真实路径约束。

### 写入与编辑工具切片

2026-12-02 在 Windows（默认 JDK 11 与 JDK 21）运行以下命令。四个模块共 54 项 JVM 测试全部通过（其中 `:pi-tools` 共 20 项：新增 `WriteAndEditToolTest` 5 项、`JvmWorkspaceWriteEditTest` 4 项），失败、错误和跳过均为 0；离线干净构建与项目清单通过。

```powershell
.\gradlew.bat --offline --rerun-tasks :pi-ai:jvmTest :pi-agent-core:jvmTest :pi-provider-http:jvmTest :pi-tools:jvmTest "-Dorg.gradle.java.home=G:\App\JDK\21"
.\gradlew.bat --offline clean build projects
```

- `commonTest`（`WriteAndEditToolTest`）覆盖 `write`/`edit` 参数 schema 与校验、唯一匹配与重叠/多处匹配/无变更拒绝、UTF-8 BOM 与 CRLF 保留、统一 diff（含上下文裁剪、尾换行变化、`contextLines = 0` 边界与超大 diff 截断）、`FILE_CONFLICT` 与协程取消传播，以及 `AgentRunner` 多轮工具回灌。
- `jvmTest`（`JvmWorkspaceWriteEditTest`）覆盖默认只读拒绝（`allowWrite = false`）、临时工作区 `read` -> `edit` -> `write` 多轮回灌与 BOM/CRLF 保留、越界/跨卷/只读/非目录父路径/悬空或越界符号链接与 Windows NTFS junction 拦截、同路径多别名（含大小写别名、相对跳转与内部链接/junction）并发编辑路径锁串行化、外部并发创建/改写触发 `file_conflict`，以及取消后临时文件与路径锁清理。

### 平台进程工具切片

2026-12-02 在 Windows（默认 JDK 与 JDK 21）运行以下命令。四个模块共 68 项 JVM 测试全部通过（其中 `:pi-ai` 2 项、`:pi-agent-core` 17 项、`:pi-provider-http` 17 项、`:pi-tools` 共 32 项：含新增 `ShellToolTest` 5 项、`JvmShellRunnerTest` 7 项），失败、错误和跳过均为 0；离线干净构建与项目清单通过。

```powershell
.\gradlew.bat --offline --rerun-tasks :pi-ai:jvmTest :pi-agent-core:jvmTest :pi-provider-http:jvmTest :pi-tools:jvmTest
.\gradlew.bat --offline clean build projects
.\gradlew.bat --offline clean build projects --rerun-tasks "-Dorg.gradle.java.home=G:\App\JDK\21"
```

- `commonTest`（`ShellToolTest`）覆盖 `truncateTail` 行/字节预算与末行 UTF-8 边界截尾（`lastLinePartial`）、`RollingOutputBuffer` 跨块 CRLF 归一化与有界尾缓存、`BashTool` / `PowerShellTool` 参数 schema 与校验（`command` 非空无 NUL、`timeout` 有限正数/null）、空输出 `(no output)`、实时 `ToolUpdated` 进度上报、非零退出码与超时局部输出保留、捕获缓冲截断提示、`WorkspaceTools` 注册以及协程取消传播。
- `jvmTest`（`JvmShellRunnerTest`）覆盖 `allowShell = false` 默认拦截、平台环境变量筛选（剥离 `KMP_PI_*`/凭据/注入变量及父 `PWD`、Windows 大小写不敏感与 Unix 大小写敏感匹配）、真实平台 shell 在临时工作区 `cwd` 下的 UTF-8/stderr/退出码/超长命令执行、超时与 `AgentRunner.abortAndJoin` 取消时的 `ProcessHandle` 父子进程树立即回收、小 `maxCaptureBytes` 内存界限，以及无效配置可执行文件与各平台 `JvmShellPreference` 诊断。

### 只读辅助工具切片

2026-12-02 在 Windows（默认 JDK 11 与 JDK 21）运行以下命令。四个模块共 78 项 JVM 测试全部通过（其中 `:pi-ai` 2 项、`:pi-agent-core` 17 项、`:pi-provider-http` 17 项、`:pi-tools` 共 42 项：含新增 `SearchToolsTest` 6 项、`JvmWorkspaceSearchTest` 4 项），失败、错误和跳过均为 0；离线干净构建与项目清单通过。

```powershell
.\gradlew.bat --offline --rerun-tasks :pi-ai:jvmTest :pi-agent-core:jvmTest :pi-provider-http:jvmTest :pi-tools:jvmTest
.\gradlew.bat --offline clean build projects
.\gradlew.bat --offline clean build projects --rerun-tasks "-Dorg.gradle.java.home=G:\App\JDK\21"
```

- `commonTest`（`SearchToolsTest`）覆盖 `GlobMatcher`（`*`/`**`/`?`/`[...]`/`{a,b}`、Windows 分隔符归一与目录限定）与 `ScopedGitIgnore`（注释、空格、转义、否定与嵌套作用域）规则、三大工具参数 schema 与校验（含正则表达式合法性校验与 `literal=true` 放行）、`LsTool` 排序/空目录/条目上限/`truncateHead`、`FindTool` 空结果/数量与字节截断、`scanGrepStream` 跨块 UTF-8 与 CRLF/NUL 二进制跳过及流关闭/上下文去重/长行截断/`GrepTool` 组合提示，以及 `WorkspaceTools.readOnlyRegistry` 与 `AgentRunner` 多轮协作及取消收尾。
- `jvmTest`（`JvmWorkspaceSearchTest`）覆盖临时工作区内 `ls` -> `find` -> `grep` -> `read` 协同回路、`.git` 跳过与根/子目录 `.gitignore`（含 `!` 取反）过滤、二进制与非法 UTF-8 文件跳过、越界/文件当目录/缺失目录/跨卷与盘符相对路径拦截、Windows NTFS junction 与符号链接防逃逸及不递归重复、单文件 `grep`、上下文行、`glob`、`ignoreCase`、`literal`、`500` 字符行截断、匹配上限以及协程取消立即收尾。

### 双向审查回归

2026-12-02 在 Windows（默认 JDK 11 与 JDK 21）执行以下全量回归与离线干净构建。四个模块共 56 项 JVM 测试全部通过，测试报告中失败、错误和跳过均为 0；项目清单包含 `:pi-ai`、`:pi-agent-core`、`:pi-provider-http` 和 `:pi-tools`。

```powershell
.\gradlew.bat --offline --rerun-tasks :pi-ai:jvmTest :pi-agent-core:jvmTest :pi-provider-http:jvmTest :pi-tools:jvmTest
.\gradlew.bat --offline clean build projects
.\gradlew.bat --offline clean build projects --rerun-tasks "-Dorg.gradle.java.home=G:\App\JDK\21"
```

构建使用 Gradle 8.11.1，Kotlin 2.4.0 的配置日志提示未来升级到 2.5.0 时需提高 Gradle 版本。

| 模块 | JVM 测试数 | 回归验证范围 |
| --- | ---: | --- |
| `:pi-ai` | 2 | 消息、事件和错误的序列化契约 |
| `:pi-agent-core` | 17 | 保留取消或流错误前的增量，`Stop` 携带工具调用与 `ToolUse` 缺失调用拒绝，工具自身超时后继续处理批次 |
| `:pi-provider-http` | 17 | CR、CRLF 与行长上限，失败或取消回复之后的请求历史，空白 `apiKey` 省略 Bearer 头与空增量后可重试边界 |
| `:pi-tools` | 20 | 参数 schema、尾换行边界、UTF-8 与流关闭错误分类，`EditDiff` 文件末尾无换行符增删过渡与极小 `maxDiffBytes` 边界，`JvmWorkspace` `.`/`..` 末段目录拒绝与 `FileStamp` 哈希字节一致性 |

### 2026-12-03 双向审查回归

运行 `20261203-102438-codex` 第 `003` 轮读取 `pi/` 中固定的 `cb4589849c018d39d096ebe8b1ccf61a90579f7c`，复核了 Agent 工具生命周期、Chat Completions 请求投影和工作区工具。Windows 11 / Corretto 17.0.11 / Gradle 8.11.1 的四模块回归共 85 项 JVM 测试，失败、错误和跳过均为 0。离线干净构建成功，项目清单与 `settings.gradle.kts` 一致。Kotlin 插件提示 2.5.0 将要求 Gradle 8.14.4 或更新版本。

```powershell
.\gradlew.bat --offline clean build projects
.\gradlew.bat --offline --rerun-tasks :pi-ai:jvmTest :pi-agent-core:jvmTest :pi-provider-http:jvmTest :pi-tools:jvmTest
```

| 模块 | JVM 测试数 | 本轮覆盖 |
| --- | ---: | --- |
| `:pi-ai` | 2 | 消息、事件和错误的序列化契约 |
| `:pi-agent-core` | 18 | 带工具块的 `Error` 和 `Aborted` 回复保留原终止原因，仅发布消息及收尾事件 |
| `:pi-provider-http` | 18 | 回环请求验证缺失结果补齐、批次内 system 消息顺序、重复结果过滤和空白工具输出回放 |
| `:pi-tools` | 47 | 搜索额外命中与非法 glob、达到预算后排除二进制、混合行尾编辑、调度器交接处取消后的暂存文件与进程清理、跨块 UTF-8 输出尾部、平台进程超时和取消 |

### JVM CLI print 切片

运行 `20261203-102438-codex` 第 `004` 轮对照固定上游的 `print-mode.ts` 与测试，核对最终文本、模型错误和长度停止。Windows 11 / Corretto 17.0.11 / Gradle 8.11.1 下离线干净构建通过。Corretto 17.0.11 和 JBR 11.0.16 各通过五个模块的 96 项 JVM 测试，失败、错误和跳过均为 0。

```powershell
.\gradlew.bat --offline clean build projects
.\gradlew.bat --offline --rerun-tasks :pi-ai:jvmTest :pi-agent-core:jvmTest :pi-provider-http:jvmTest :pi-tools:jvmTest :pi-cli:test :pi-cli:installDist
$piRegressionJdk = Join-Path $env:USERPROFILE '.jdks\jbr_dcevm-11.0.16'
.\gradlew.bat --offline --rerun-tasks :pi-ai:jvmTest :pi-agent-core:jvmTest :pi-provider-http:jvmTest :pi-tools:jvmTest :pi-cli:test :pi-cli:installDist "-Dorg.gradle.java.home=$piRegressionJdk"
```

- `:pi-cli:test` 的 11 项用例使用发行包、本地 SSE 和临时工作区。覆盖默认只读 `read` 回灌、显式授权后的 `read` → `edit` 回灌及文件内容、平台 shell 选择、未授权写入反馈、空凭据、UTF-8 标准流、错误与截断退出码、端点及参数校验、重定向诊断和协程取消后的 HTTP 连接收尾。
- `:pi-ai`、`:pi-agent-core`、`:pi-provider-http`、`:pi-tools` 的 JVM 回归分别通过 2、18、18、47 项测试。
- Corretto 17 构建的同一份发行包中，五个项目 JAR 的字节码均为 Java 11。用 `kmp-pi.bat` 分别在 JBR 11.0.16 和 Corretto 17.0.11 启动本地 SSE `read` 回灌，均输出预期 UTF-8 文本并返回 `0`。Windows 启动脚本的帮助和参数错误分别返回 `0` 和 `2`。
- 在独立 Windows 控制台发送 Ctrl+C，活动 SSE 连接关闭且进程返回 `130`。stdout 管道阻塞时同样返回 `130`。接收端关闭 stdout 时返回 `1`，诊断写 stderr。

### JVM CLI JSONL 切片

运行 `20261203-102438-codex` 第 `005` 轮对照固定上游的 `print-mode.ts`、`json-event.ts` 与 `docs/json.md`，核对会话头、增量字段、工具执行顺序和模型终态。原有回放流会淘汰慢消费者尚未读取的记录，JSONL 接入了按序背压的完整交付路径。Windows 11 / Gradle 8.11.1 下，Corretto 17.0.11 和 JBR 11.0.16 各通过五个模块的 105 项 JVM 测试，失败、错误和跳过均为 0。Corretto 17 的离线干净构建与项目清单通过。

```powershell
.\gradlew.bat --offline clean build projects
.\gradlew.bat --offline --rerun-tasks :pi-ai:jvmTest :pi-agent-core:jvmTest :pi-provider-http:jvmTest :pi-tools:jvmTest :pi-cli:test :pi-cli:installDist
$piRegressionJdk = Join-Path $env:USERPROFILE '.jdks\jbr_dcevm-11.0.16'
.\gradlew.bat --offline --rerun-tasks :pi-ai:jvmTest :pi-agent-core:jvmTest :pi-provider-http:jvmTest :pi-tools:jvmTest :pi-cli:test :pi-cli:installDist "-Dorg.gradle.java.home=$piRegressionJdk"
```

- 五个模块分别通过 2、21、18、47、17 项测试。新增的 6 项 CLI 用例验证 UTF-8 与 LF 分帧、首条会话头、两轮消息顺序、工具回灌及进度、用量、模型错误和截断、慢 stdout、阻塞时取消，以及 stdout 写失败时的连接清理。
- 慢管道子进程在 SSE 回复完成前收到了首条文本增量。恢复读取后收到其余 320 条增量及完整的 `turn_end`、`agent_end`、`agent_settled`。内核夹具另验证事件队列满时可取消并保留尾部。
- Corretto 17 构建的五个项目 JAR 均为 Java 11 字节码。同一 `kmp-pi.bat` 发行包分别在 JBR 11 和 Corretto 17 上完成本地 SSE `read` 回灌和 JSONL 输出。
- 独立 Windows 控制台发送 Ctrl+C 后，可读和已阻塞的 stdout 均关闭活动 SSE 并返回 `130`。可读管道收到了带 `aborted: true` 的收尾。接收端关闭管道时，进程取消活动 SSE，返回 `1` 并在 stderr 报告写入失败。

### 第 006 轮双向审查

运行 `20261203-145922-codex` 第 `006` 轮对照固定提交 `cb4589849c018d39d096ebe8b1ccf61a90579f7c` 的 `agent-loop.ts`、`openai-completions.ts`、`truncate.ts`、`json-event.ts` 和 `docs/json.md`。Windows 11 / Gradle 8.11.1 下，Corretto 17.0.11 的离线干净构建通过，项目清单与 `settings.gradle.kts` 一致。Corretto 17.0.11 和 JBR 11.0.16 各通过 109 项 JVM 测试，失败、错误和跳过均为 0。

```powershell
.\gradlew.bat --offline clean build projects
$piRegressionJdk = Join-Path $env:USERPROFILE '.jdks\jbr_dcevm-11.0.16'
.\gradlew.bat --offline --rerun-tasks :pi-ai:jvmTest :pi-agent-core:jvmTest :pi-provider-http:jvmTest :pi-tools:jvmTest :pi-cli:test :pi-cli:installDist "-Dorg.gradle.java.home=$piRegressionJdk"
```

| 模块 | JVM 测试数 | 本轮覆盖 |
| --- | ---: | --- |
| `:pi-ai` | 3 | 无耗时的旧工具结果可解码，零毫秒耗时可往返 |
| `:pi-agent-core` | 22 | 有序队列背压期间取消，保留模型终止回复与用量，为未执行的调用补齐结果并保留连续事件序号。验证成功、抛错和执行中取消的工具耗时 |
| `:pi-provider-http` | 19 | 工具参数续帧中的空标识占位、非空标识冲突和缺失身份校验 |
| `:pi-tools` | 48 | `grep` 的截断位置落在代理对中间时保全字符边界 |
| `:pi-cli` | 17 | 发行包经本地 SSE 接收空标识续帧并完成 `read` 回灌。工具结束事件与工具消息共用耗时字段，截断调用省略该字段 |

同一 `kmp-pi.bat --help` 在两个 JDK 上均返回 `0`，发行包中五个项目 JAR 的字节码目标均为 Java 11。核对 110 条本地 Markdown 链接及锚点，并验证托管模式渲染的驱动模板路径。

### 阶段整体验收

print 与 JSONL 已完成本地 SSE 验收。真实端点 smoke test 等待工作区外提供端点、模型和所需凭据。

```sh
./gradlew :pi-provider-http:jvmTest :pi-tools:jvmTest :pi-cli:test :pi-cli:installDist
```

- 用本地 SSE 夹具覆盖跨块 JSON、Unicode、用量、取消和 EOF。模型先请求读取工作区文本，再请求编辑并核对回灌，核对最终摘要与编辑后的文件。统一 diff 在工具结构化详情及其测试中验收。
- 验证默认只读、修改冲突、越界路径、进程超时与输出截断。所有文件操作在临时工作区执行。
- 以子进程验证 print stdout、JSONL 字节分帧、stderr 和退出码。真实端点 smoke test 在临时工作区核对工具回灌、最终回复与 JSONL 终态。
