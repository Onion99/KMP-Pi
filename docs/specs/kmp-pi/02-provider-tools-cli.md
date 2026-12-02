# 阶段 2 · Provider、工作区工具与 JVM CLI

将阶段 1 的循环接入一个配置明确的 OpenAI Chat Completions 兼容端点，交付可在临时仓库运行的 `kmp-pi` CLI。上游依据为 `pi/packages/ai/src/api/openai-completions.ts`、`pi/packages/ai/src/api/transform-messages.ts`、`pi/packages/coding-agent/src/core/tools/` 和 `pi/packages/coding-agent/src/modes/print-mode.ts`。

## HTTP provider

`:pi-provider-http` 已实现。生产代码位于 `commonMain`，编译依赖 `:pi-ai` 和 Ktor 客户端。版本目录使用 Ktor 3.2.3 与 `kotlinx-serialization` 1.8.1。JVM 回环测试装配 CIO 与 `AgentRunner`。

1. 宿主创建 `HttpClient`，配置引擎和超时，然后构造 `OpenAiChatCompletionsProvider(client, endpoint, model, apiKey, maxRetries)`。`endpoint` 指向完整的 Chat Completions URL，`OpenAiChatModel` 声明 `ModelId`、上下文窗口、最大输出 token 和工具能力。输出上限写入 `max_completion_tokens`，输入超限由服务端判定。`apiKey` 为 `null` 或空白字符串时不发送 `Authorization` 头；后续 CLI 可从 `KMP_PI_API_KEY` 读取非空密钥并注入 Bearer 凭据。
2. 请求使用单 choice 的文本和 `tool_calls` 协议，并设置 `stream_options.include_usage`。系统、用户和可重放的 assistant 文本保留原角色。历史投影略过 `Aborted`、`Error` 的 assistant 回复，并按前一条有效 assistant 中的调用 ID 选取连续的工具结果。已完成的调用与结果以原 `tool_call_id` 回灌。失败回复、思考和结构化工具详情保留在会话中。 [Chat Completions API](https://developers.openai.com/api/reference/resources/chat/subresources/completions/methods/create/)
3. SSE 按 UTF-8 解码，以 LF、CRLF 或 CR 分行，以空行分隔事件并合并多行 `data`。单行正文最多 1 MiB，每个事件合并后的 `data` 最多 1,048,576 个 UTF-16 代码单元。文本和思考按各自首次出现的顺序排列，工具调用随后按索引排序。完整调用须有非空名称，ID 须非空且唯一。参数无法解析为 JSON 对象时携带 `argumentsError`，由内核回灌 `INVALID_ARGUMENTS`。达到长度上限时保留已有 ID 和名称的调用，供内核回灌截断结果。 [SSE 帧格式](https://html.spec.whatwg.org/multipage/server-sent-events.html#event-stream-interpretation)
4. 收到 `finish_reason` 后继续读取用量尾帧，直到 `[DONE]` 或事件完整的 EOF。用量保留未知值与零的区别，`inputTokens` 为扣除已知缓存读写后的输入量。缺失停止原因返回 `MissingTerminal`，不完整帧和无效增量返回 `InvalidResponse`，传输断开返回 `Stream`。收到可读取的 `Content-Length` 时，EOF 会校验声明的字节数。调用方取消以协程取消向上传播。 [Ktor 响应流](https://ktor.io/docs/client-responses.html#streaming)
5. `ModelFailure.Provider.code` 以 `authentication`、`rate_limit`、`insufficient_quota`、`timeout`、`context_length_exceeded` 和 `unavailable` 区分鉴权、限流、配额、超时、上下文长度和服务可用性。本地模型配置不符使用 `invalid_request`，内容过滤使用 `content_filter`，SSE 错误和未分类的 HTTP 状态分别使用 `remote_error` 或 `http_<状态码>`。诊断来自固定消息与 HTTP 状态码。`maxRetries` 默认为 `0`。启用后，可恢复的超时、限流和服务端暂时错误仅在可见增量、工具片段或停止原因出现前重试。默认等待 250 ms。HTTP 错误响应的 `Retry-After` 可指定 0–10 秒的整数，其他值直接返回错误。

## 工具

已注册 `:pi-tools`，公开依赖 `:pi-agent-core`。`commonMain` 定义 `ToolErrorCode`、`TruncationResult`、`truncateHead`、`WorkspaceReadOperations`、`ReadTool`、`WorkspaceWriteOperations`、`WriteTool`、`EditTool`、`EditDiff` 统一 diff 生成和 `WorkspaceTools` 注册入口。`jvmMain` 的 `JvmWorkspace` 以工作区真实根路径 `rootPath` 执行文件访问，默认保持只读（`allowWrite = false`）。只读辅助工具（`ls`、`find`、`grep`）与平台进程工具待后续切片补充。

| 边界 | 实施 |
| --- | --- |
| 工作区 | `JvmWorkspace` 先做词法与盘符检查，再沿规范化路径逐段校验真实路径，核对符号链接、Windows NTFS junction、悬空链接和跨卷路径。解析到工作区内的常规文件后，打开时禁用跟随最终路径分量的链接。部署隔离负责约束可并发修改目录树的外部进程。`WorkspaceTools.readOnlyRegistry` 和 `JvmWorkspace.readOnlyRegistry()` 默认仅暴露只读 `read`；`JvmWorkspace.registry()` 在 `allowWrite = false` 时同样仅暴露 `read`，显式启用 `allowWrite = true` 后开放 `read`、`write` 与 `edit`。 |
| 修改 | 宿主通过 `JvmWorkspace(root, allowWrite = true)` 或 `WorkspaceWriteOperations` 显式授予 `write`、`edit`，未授权时返回 `policy_denied`。`write` 按 UTF-8 创建或原子覆盖常规文件，自动创建工作区内缺失父目录；拒绝以 `/` 或 `\` 结尾的路径（`invalid_arguments`）以及目录、`.`/`..` 末段路径和非常规文件（`execution_failed` / `policy_denied`）。`edit` 对正文归一化换行符后要求唯一的 `oldText` 匹配（含重叠检查），保留原有 UTF-8 BOM 与行尾风格（CRLF/LF），生成带上下文与 `firstChangedLine` 的统一 diff（保留文件末尾无换行符的增删过渡并严格受 `maxDiffBytes` 约束）。两种工具均在提交前验证目标与内容，在 `JvmWorkspace` 按规范目标路径（Windows 上大小写不敏感归一）持有协程 `Mutex` 串行化修改，写入同目录 `.kmp-pi-*.tmp` 临时文件并在原子移动前校验 `FileStamp`（存在性、大小、修改时间与 SHA-256）；外部并发改动返回 `file_conflict` 并清理临时文件，匹配失败或无变更返回 `execution_failed`。 |
| 进程 | 后续切片由宿主授权。Unix 使用配置的 `bash`，Windows 使用独立的 `powershell` 工具或配置的 Git Bash。进程使用工作区 cwd、筛选后的环境和有限输出，超时或取消时回收子进程。OS 级隔离由部署环境提供。 |
| 结果 | `ReadTool` 将内容限制在 `2000` 行与 `51200` 个 UTF-8 字节内。`ReadToolDetails`、`WriteToolDetails` 与 `EditToolDetails` 分别记录读取截断与范围、写入字节与新建标记、编辑 diff、首行变更位置与写入字节数。路径、范围、权限、冲突或 I/O 失败可通过 `not_found`、`invalid_arguments`、`policy_denied`、`file_conflict` 和 `execution_failed` 区分。内核在参数校验阶段拒绝请求时返回 `ToolFailure.Kind.INVALID_ARGUMENTS`。 |

`offset` 和 `limit` 可省略或传 `null`，实际数值须为 1 至 `Int.MAX_VALUE` 的整数。流读取至 EOF，以便校验 UTF-8 并计算总行数。指定行范围时用 LF 连接所选行。完整范围将文件末尾的 LF 纳入字节预算。超出预算导致后续行未显示时，返回续读偏移。首行超过预算时返回单行超限提示。仅省略末尾 LF 时记录字节截断，所有行均已显示。`TruncationResult.totalBytes` 的序列化字段沿用 `Int`，流统计超过上限时记录 `Int.MAX_VALUE`。

`WorkspaceReadOperations.openRead` 成功时将流交给调用者关闭。若 JVM 协程在交接前取消，`JvmWorkspace` 关闭已打开的句柄。`ReadTool` 在读取结束或取消时关闭流，保留先发生的错误。独立的关闭失败使用 `execution_failed`。

## CLI

计划新增 JVM 应用 `:pi-cli`，装配 provider、工具和单次内存运行。用 `--cwd`、`--provider`、`--model` 选择工作区和模型，用 `--tools` 选择已授予的工具子集。写工具和进程工具分别由 `--allow-write`、`--allow-shell` 授权，权限失败出现在工具结果和 CLI 诊断中。

- `-p` 输出最终回答，失败或取消返回非零退出码。
- `--mode json` 输出上游形状的 UTF-8 JSONL 会话头及本阶段支持的 agent、turn、message 和 tool 事件，诊断写 stderr。事件投影随 [阶段 3](03-sessions-context-rpc.md) 复用于 RPC。
- 使用单独的输出 writer 串行写完整记录。接入时保证 JSONL 生命周期事件完整有序，并验收慢 writer 场景。现有内核的有界回放流供实时订阅与快照恢复。Ctrl+C 调用取消入口并等待工作清理。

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

### 阶段整体验收

工作区工具与 JVM CLI 接入后，执行临时工作区与真实端点的整体验收。

```sh
./gradlew :pi-provider-http:jvmTest :pi-tools:jvmTest :pi-cli:test :pi-cli:installDist
```

- 用本地 SSE 夹具覆盖跨块 JSON、Unicode、用量、取消和 EOF。模型先请求读取工作区文本，再请求编辑并核对回灌，最终 CLI 输出预期摘要和文件 diff。
- 验证默认只读、修改冲突、越界路径、进程超时与输出截断。所有文件操作在临时工作区执行。
- 以子进程验证 print stdout、JSONL 字节分帧、stderr 和退出码。真实端点 smoke test 使用工作区外提供的凭据。
