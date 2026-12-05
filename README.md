# KMP Pi Agent

KMP Pi Agent 以 TypeScript 版 Pi 为行为基线，使用 Kotlin Multiplatform 实现 Agent 循环、模型流、工作区工具和可恢复会话。先交付桌面 JVM CLI，再把同一运行时接入 Kotlin SDK、Compose Desktop、Android 和 iOS。

阶段 1 已交付 `:pi-ai` 模型契约和 `:pi-agent-core` 运行内核，可用脚本化 provider 验证工具调用、输入队列与取消。阶段 2 已交付 `:pi-provider-http` 的 Chat Completions 流式适配器、`:pi-tools` 的工作区工具及 `:pi-cli` 的 JVM 单次 print 和 JSONL 模式。阶段 3 已交付 `:pi-session` 会话日志、`:pi-runtime` 的 `AgentSession` 和 JVM CLI 持久会话入口。Kotlin 宿主可显式压缩早期完整 turn，或提供预算在接纳新提示前自动压缩，并通过 `SessionSettled` 等待会话收尾。CLI 重启后按活跃分支的摘要和保留消息继续运行，并报告结果未知的工具调用。 [会话收尾事件](docs/specs/kmp-pi/03-sessions-context-rpc.md#会话收尾事件) · [提示前自动压缩](docs/specs/kmp-pi/03-sessions-context-rpc.md#提示前自动压缩)

Kotlin 宿主可在 `AgentSession` 空闲时调用 `setModel(model, provider, automaticCompactionBudget)`。运行时同步保存显式选择后，再发布实际请求模型、宿主提供的 provider 和新预算；省略预算会关闭自动压缩。模型切换与提示、工具、摘要及日志收尾互斥，RPC 模型切换尚待实现。 [运行时模型切换](docs/specs/kmp-pi/03-sessions-context-rpc.md#运行时模型切换)

## 运行 CLI

CLI 需要 Java 11 或更新版本。安装发行包后，将示例端点和模型替换为可用的 Chat Completions 配置。端点需要 Bearer 凭据时，在当前环境设置 `KMP_PI_API_KEY`。

```powershell
.\gradlew.bat --offline :pi-cli:installDist
$piEndpoint = 'http://127.0.0.1:8080/v1/chat/completions'
$piModel = 'your-model'
.\pi-cli\build\install\kmp-pi\bin\kmp-pi.bat -p --endpoint $piEndpoint --model $piModel --cwd '.' --new-session 'review-session.jsonl' '概括工作区 README'
.\pi-cli\build\install\kmp-pi\bin\kmp-pi.bat --mode json --endpoint $piEndpoint --model $piModel --cwd '.' --session 'review-session.jsonl' '根据刚才的摘要列出构建步骤'
```

`--new-session` 在现有目录创建日志。`--session` 在同一规范工作区打开日志并继续对话。print、JSON 和 RPC 均支持这些参数，省略时在内存中运行。`--mode json` 在 stdout 逐行写出会话头、消息、工具执行和收尾事件，实际调用的工具在结束记录中带有 `durationMs`。默认开放 `read`、`ls`、`find`、`grep`，`--tools` 可以收窄工具集合。macOS 和 Linux 使用 `./gradlew` 及 `./pi-cli/build/install/kmp-pi/bin/kmp-pi`。用 `--help` 查看全部选项。 [CLI 契约与退出码](docs/specs/kmp-pi/02-provider-tools-cli.md#cli)

`--mode rpc` 从 stdin 读取 UTF-8 JSONL 命令。客户端用 `id` 关联 stdout 响应，运行中可用 `steer`、`follow_up` 或带 `streamingBehavior` 的 `prompt` 排入新输入，也可发出 `get_state` 或 `abort`。收到 `agent_settled` 后可开启下一次运行。下面的命令查询状态，随后管道关闭 stdin。 [RPC 命令与收尾](docs/specs/kmp-pi/03-sessions-context-rpc.md#rpc-子集)

```powershell
'{"id":"state-1","type":"get_state"}' |
    .\pi-cli\build\install\kmp-pi\bin\kmp-pi.bat --mode rpc --endpoint $piEndpoint --model $piModel --cwd '.'
```

空闲时发送 `{"id":"new-1","type":"new_session"}` 开启新对话。持久模式在当前日志目录创建 `<sessionId>.jsonl`。收到成功回执后，用 `get_state` 查询新路径，下次启动可用 `--session` 从该路径恢复。 [RPC 新建会话](docs/specs/kmp-pi/03-sessions-context-rpc.md#rpc-新建会话)

空闲时发送 `{"id":"resume-1","type":"switch_session","sessionPath":"review-session.jsonl"}` 恢复同一工作区的已有会话。相对路径按 `--cwd` 解析。若发现半写尾行或未确认调用，成功回执之后会发出 `session_recovery`。 [RPC 切换会话](docs/specs/kmp-pi/03-sessions-context-rpc.md#rpc-切换会话)

用 `--context-window <数量>` 为持久会话提供模型的实际上下文窗口并启用自动压缩。窗口必须大于 `--max-output-tokens`。提示前尝试生成摘要时，JSONL 在运行开始前报告摘要结果。每次已接纳的运行在 `agent_end` 后发出 `agent_settled`。配置窗口后，空闲的持久 RPC 连接也可发送 `{"id":"compact-1","type":"compact"}`，等待摘要提交或预算内跳过的响应后再关闭 stdin。 [JVM CLI 持久会话](docs/specs/kmp-pi/03-sessions-context-rpc.md#jvm-cli-持久会话) · [RPC 显式压缩](docs/specs/kmp-pi/03-sessions-context-rpc.md#rpc-显式压缩)

### 导入 Pi 会话

用已安装的 `kmp-pi` 将 Pi JSONL v3 会话写成新的 KMP 日志。支持文本、工具批次、按分支合并的 system 段落补丁、自定义文本消息、分支摘要，以及带完整 system 快照的压缩摘要。自定义消息的 `display=false` 只表示界面隐藏，正文仍供模型读取，元数据和详情保存在日志中；它不构成新的用户 turn。分支摘要保留离开路径的摘要文本，沿父链继承返回路径的指令。压缩可保留部分旧消息或省略全部旧消息；缺少快照的旧压缩记录不回放此前的 system 指令。上下文编辑支持文本替换与省略，按父链和压缩范围生效，保留原始记录及恢复诊断。显式模型选择保存为 `model_change`，Kotlin 宿主可读取 `SessionProjection.lastModelChange`；继续对话的实际模型仍由 `--model` 配置。上述新增能力已通过会话、运行时及 CLI 发行包回归。导入仅需本地文件，并在成功后输出目标路径。随后在同一 `--cwd` 下用 `--session 'imported-session.jsonl'` 继续对话，或在空闲的 RPC 连接中切换到该文件。图像与非文本编辑等暂不支持的记录会收到源路径和行号诊断。 [支持范围](docs/specs/kmp-pi/03-sessions-context-rpc.md#pi-jsonl-v3-导入)

```powershell
.\pi-cli\build\install\kmp-pi\bin\kmp-pi.bat --import-session 'pi-session.jsonl' --new-session 'imported-session.jsonl' --cwd '.'
```

## 开发文档

- [架构蓝图](docs/designs/kmp-pi-architecture.md)记录 TypeScript 对照、模块依赖、会话和平台边界。
- [分阶段实现](docs/specs/kmp-pi/README.md)列出阶段 0–6 的实现步骤、交付物和验收命令。
- [仓库整备](docs/specs/kmp-pi/00-repository-baseline.md)记录清理范围及 `pi/` 的固定检出方式。
- [自主迭代脚本](docs/agents/auto-loop.md)说明 Codex CLI 与 Antigravity CLI 的自循环及自驱动运行方式。
- [工程规范](AGENTS.MD)和 [CHANGELOG](CHANGELOG.md)记录开发约定与版本历史。

## 构建与验证

2026-12-05 在 Windows 11、Microsoft OpenJDK 21.0.9 与 Gradle 8.11.1 上通过完整离线构建，七个模块共 270 项测试通过，失败、错误及跳过均为 0。既定 `slf4j-nop:2.0.17` 缓存已通过一次联网发行包构建补齐，依赖版本保持不变；此前受阻的 55 项 CLI 发行包测试已补跑。本轮修复 provider 清理期间取消导致终止回复丢失的问题，新增回归覆盖停止原因、用量、工具意图、子协程回收与会话恢复。JDK 11 通过内核及运行时 63 项测试，另以校验一致的 C 盘临时发行包及测试 classpath 通过全部 55 项 CLI 测试；本机 F 盘的 JDK 11 类加载 I/O 超时详见验收记录。在 PowerShell 运行以下任务可执行全量验收。 [本轮审查与验证](docs/specs/kmp-pi/03-sessions-context-rpc.md#2026-12-05-终止回复清理边界验收)

```powershell
.\gradlew.bat --offline clean build projects
```

首次填充依赖缓存时省略 `--offline`。在 macOS 和 Linux 上使用 `./gradlew` 运行相同任务。

## 许可证

项目许可证见 [LICENSE](LICENSE)。上游 Pi 的来源与固定版本见 [架构蓝图](docs/designs/kmp-pi-architecture.md)。
