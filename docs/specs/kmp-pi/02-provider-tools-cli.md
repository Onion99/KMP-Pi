# 阶段 2 · Provider、工作区工具与 JVM CLI

将阶段 1 的循环接入一个配置明确的 OpenAI Chat Completions 兼容端点，交付可在临时仓库运行的 `kmp-pi` CLI。上游依据为 `pi/packages/ai/src/api/openai-completions.ts`、`packages/coding-agent/src/core/tools/` 和 `src/modes/print-mode.ts`。

## HTTP provider

`:pi-provider-http` 已实现。生产代码位于 `commonMain`，编译依赖 `:pi-ai` 和 Ktor 客户端。版本目录使用 Ktor 3.2.3 与 `kotlinx-serialization` 1.8.1。JVM 回环测试装配 CIO 与 `AgentRunner`。

1. 宿主创建 `HttpClient`，配置引擎和超时，然后构造 `OpenAiChatCompletionsProvider(client, endpoint, model, apiKey, maxRetries)`。`endpoint` 指向完整的 Chat Completions URL，`OpenAiChatModel` 声明 `ModelId`、上下文窗口、最大输出 token 和工具能力。输出上限写入 `max_completion_tokens`，输入超限由服务端判定。后续 CLI 可从 `KMP_PI_API_KEY` 读取密钥并注入 Bearer 凭据。
2. 请求使用单 choice 的文本和 `tool_calls` 协议，并设置 `stream_options.include_usage`。系统、用户和 assistant 文本保留原角色，工具定义映射为函数 schema，工具结果通过原 `tool_call_id` 回灌文本。思考和结构化工具详情保留在内核消息中。 [Chat Completions API](https://developers.openai.com/api/reference/resources/chat/subresources/completions/methods/create/)
3. SSE 按 UTF-8、LF 或 CRLF 解帧，以空行分隔事件，合并同一事件的多行 `data`。单行最多 1 MiB，每个事件的 `data` 最多 1,048,576 个 UTF-16 代码单元。文本和思考先按各自出现顺序累积，工具调用随后按索引排序。完整调用须有非空名称，ID 须非空且唯一。参数无法解析为 JSON 对象时携带 `argumentsError`，由内核回灌 `INVALID_ARGUMENTS`。达到长度上限时保留已有 ID 和名称的调用，供内核回灌截断结果。 [SSE 帧格式](https://html.spec.whatwg.org/multipage/server-sent-events.html#event-stream-interpretation)
4. 收到 `finish_reason` 后继续读取用量尾帧，直到 `[DONE]` 或事件完整的 EOF。用量保留未知值与零的区别，`inputTokens` 为扣除已知缓存读写后的输入量。缺失停止原因返回 `MissingTerminal`，不完整帧和无效增量返回 `InvalidResponse`，传输断开返回 `Stream`。收到可读取的 `Content-Length` 时，EOF 会校验声明的字节数。调用方取消以协程取消向上传播。 [Ktor 响应流](https://ktor.io/docs/client-responses.html#streaming)
5. `ModelFailure.Provider.code` 以 `authentication`、`rate_limit`、`insufficient_quota`、`timeout`、`context_length_exceeded` 和 `unavailable` 区分鉴权、限流、配额、超时、上下文长度和服务可用性。诊断来自固定消息与 HTTP 状态码。`maxRetries` 默认为 `0`。启用后，可恢复的超时、限流和服务端暂时错误仅在可见增量、工具片段或停止原因出现前重试。无 `Retry-After` 时等待 250 ms。`Retry-After` 接受 0–10 秒的整数，其他值直接返回错误。

## 工具

已注册 `:pi-tools`（编译依赖 `:pi-agent-core`）并交付只读 `read` 工具切片；`edit`、`write`、只读辅助工具（`ls`、`find`、`grep`）与平台进程工具待后续切片补充。`commonMain` 定义 `ToolErrorCode`、`TruncationResult` / `truncateHead`、`WorkspaceReadOperations`、`ReadTool` 与 `WorkspaceTools.readOnlyRegistry`；`jvmMain` 的 `JvmWorkspace` 操作规范化后的工作区真实根路径 `rootPath`，并通过 `ToolRegistry` 一次生成模型可见 schema 与执行映射。

| 边界 | 实施 |
| --- | --- |
| 工作区 | `JvmWorkspace` 读取时先做词法与盘符/根检查，再沿父路径逐段解析真实路径，核对符号链接、Windows NTFS junction（含悬空 link/junction）与跨卷/盘符相对路径。`WorkspaceTools.readOnlyTools` / `JvmWorkspace.readOnlyRegistry()` 默认仅暴露只读 `read` 工具。 |
| 修改 | 待实现：`edit` 要求唯一且可验证的旧文本匹配。写入前验证目标及原内容，使用同目录临时文件提交，路径锁串行化同一文件的修改。写入权限由宿主显式授予。 |
| 进程 | 待实现：启用后，Unix 使用配置的 `bash`，Windows 通过独立的 `powershell` 工具或配置的 Git Bash。进程使用工作区 cwd、筛选后的环境和有限输出，超时或取消时回收子进程。OS 级隔离由部署环境提供。 |
| 结果 | `ReadTool` 按 `2000` 行与 `50.0KB`（`51200` 字节）双预算流式读取 UTF-8 文本，截断或 `limit` 未读完时附带 `offset=` 续读提示（首行超限返回单行超限提示），`ReadToolDetails` 携带截断信息或 `ToolErrorCode` 区分 `not_found`、`invalid_arguments`、`policy_denied`、`file_conflict` 与 `execution_failed`。 |

## CLI

新增 JVM 应用 `:pi-cli`，装配 provider、工具和单次内存运行。用 `--cwd`、`--provider`、`--model` 选择工作区和模型，用 `--tools` 选择已授予的工具子集。写工具和进程工具分别由 `--allow-write`、`--allow-shell` 授权，权限失败出现在工具结果和 CLI 诊断中。

- `-p` 输出最终回答，失败或取消返回非零退出码。
- `--mode json` 输出上游形状的 UTF-8 JSONL 会话头及本阶段支持的 agent、turn、message 和 tool 事件，诊断写 stderr。事件投影随 [阶段 3](03-sessions-context-rpc.md) 复用于 RPC。
- 使用单独的输出 writer 串行写完整记录，事件顺序受背压保护。Ctrl+C 调用取消入口并等待工作清理。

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

### 阶段整体验收

工作区工具与 JVM CLI 接入后，执行临时工作区与真实端点的整体验收。

```sh
./gradlew :pi-provider-http:jvmTest :pi-tools:jvmTest :pi-cli:test :pi-cli:installDist
```

- 用本地 SSE 夹具覆盖跨块 JSON、Unicode、用量、取消和 EOF。模型先请求读取工作区文本，再请求编辑并核对回灌，最终 CLI 输出预期摘要和文件 diff。
- 验证默认只读、修改冲突、越界路径、进程超时与输出截断。所有文件操作在临时工作区执行。
- 以子进程验证 print stdout、JSONL 字节分帧、stderr 和退出码。真实端点 smoke test 使用工作区外提供的凭据。
