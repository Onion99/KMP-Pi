# 阶段 2 · Provider、工作区工具与 JVM CLI

将阶段 1 的循环接入一个配置明确的 OpenAI Chat Completions 兼容端点，交付可在临时仓库运行的 `kmp-pi` CLI。上游依据为 `pi/packages/ai/src/api/openai-completions.ts`、`packages/coding-agent/src/core/tools/` 和 `src/modes/print-mode.ts`。

## HTTP provider

1. 新增 `:pi-provider-http`，在版本目录加入 Ktor 客户端和测试依赖。共享代码将统一消息、工具规格和模型参数转换为请求体，接受带身份、上下文窗口、输出限制与工具能力的模型配置。Ktor 引擎和密钥读取由宿主注入。
2. 将 SSE 流转换为统一事件。按 LF/CRLF 解析帧，拼接多行 data，按 tool call 索引拼接参数片段，结束时校验 ID、名称和 JSON。显式 `finish_reason` 后继续处理可能到达的用量记录，收到 `[DONE]` 或合法流结束时封帧。缺失停止原因、断流和非法增量输出类型错误。
3. 区分鉴权失败、限流、超时、协议错误、上下文超限和取消。重试只覆盖可恢复错误，且当前请求尚未发布可见增量或触发工具处理。HTTP 密钥从 `KMP_PI_API_KEY` 等宿主配置读取，诊断用脱敏字段。

## 工具

新增 `:pi-tools`，以阶段 1 的 `AgentTool` 接口提供 `read`、`edit`、`write`。读能力可补充 `ls`、`find`、`grep`。JVM 适配器操作验证过的工作区根路径。工具注册表一次生成模型可见 schema 和执行映射。

| 边界 | 实施 |
| --- | --- |
| 工作区 | 读取和写入统一解析实际路径，核对父路径、符号链接、Windows junction 和跨卷路径。默认暴露只读工具。 |
| 修改 | `edit` 要求唯一且可验证的旧文本匹配。写入前验证目标及原内容，使用同目录临时文件提交，路径锁串行化同一文件的修改。写入权限由宿主显式授予。 |
| 进程 | 启用后，Unix 使用配置的 `bash`，Windows 通过独立的 `powershell` 工具或配置的 Git Bash。进程使用工作区 cwd、筛选后的环境和有限输出，超时或取消时回收子进程。OS 级隔离由部署环境提供。 |
| 结果 | 文本输出带行数和字节预算，截断时附带定位信息，结构化详情区分未找到、参数错误、策略拒绝、文件冲突和工具失败。 |

## CLI

新增 JVM 应用 `:pi-cli`，装配 provider、工具和单次内存运行。用 `--cwd`、`--provider`、`--model` 选择工作区和模型，用 `--tools` 选择已授予的工具子集。写工具和进程工具分别由 `--allow-write`、`--allow-shell` 授权，权限失败出现在工具结果和 CLI 诊断中。

- `-p` 输出最终回答，失败或取消返回非零退出码。
- `--mode json` 输出上游形状的 UTF-8 JSONL 会话头及本阶段支持的 agent、turn、message 和 tool 事件，诊断写 stderr。事件投影随 [阶段 3](03-sessions-context-rpc.md) 复用于 RPC。
- 使用单独的输出 writer 串行写完整记录，事件顺序受背压保护。Ctrl+C 调用取消入口并等待工作清理。

## 验收

```sh
./gradlew :pi-provider-http:jvmTest :pi-tools:jvmTest :pi-cli:test :pi-cli:installDist
```

- 用本地 SSE 夹具覆盖跨块 JSON、Unicode、用量、取消和 EOF。模型先请求读取工作区文本，再请求编辑并核对回灌，最终 CLI 输出预期摘要和文件 diff。
- 验证默认只读、修改冲突、越界路径、进程超时与输出截断。所有文件操作在临时工作区执行。
- 以子进程验证 print stdout、JSONL 字节分帧、stderr 和退出码。真实端点 smoke test 使用工作区外提供的凭据。
