# KMP Pi Agent

KMP Pi Agent 以 TypeScript 版 Pi 为行为基线，使用 Kotlin Multiplatform 实现 Agent 循环、模型流、工作区工具和可恢复会话。先交付桌面 JVM CLI，再把同一运行时接入 Kotlin SDK、Compose Desktop、Android 和 iOS。

阶段 1 已交付 `:pi-ai` 模型契约和 `:pi-agent-core` 运行内核，可用脚本化 provider 验证工具调用、输入队列与取消。阶段 2 已交付 `:pi-provider-http` 的 Chat Completions 流式适配器、`:pi-tools` 的工作区工具及 `:pi-cli` 的 JVM 单次 print 和 JSONL 模式。阶段 3 已交付 `:pi-session` 会话日志、`:pi-runtime` 的 `AgentSession` 和 JVM CLI 持久会话入口。阶段 4 已交付 `:pi-resources` 资源发现核心，提供四层设置合并与来源追踪、项目信任决策及持久化、工作区上下文指令发现、YAML frontmatter 解析、`SKILL.md`/`.agents/skills` 与 Prompt Templates 发现及 `/skill:name`/模板展开、`SYSTEM.md`/`APPEND_SYSTEM.md` 加载与不可变运行快照。Kotlin 宿主可显式压缩早期完整 turn，或提供预算在接纳新提示前自动压缩，并通过 `SessionSettled` 等待会话收尾。CLI 重启后按活跃分支的摘要和保留消息继续运行，并报告结果未知的工具调用、异常终止和缺少终止记录的运行。终止日志保存未消费队列供宿主交还，恢复不会自动重放这些输入。 [会话收尾事件](docs/specs/kmp-pi/03-sessions-context-rpc.md#会话收尾事件) · [提示前自动压缩](docs/specs/kmp-pi/03-sessions-context-rpc.md#提示前自动压缩) · [资源发现与信任](docs/specs/kmp-pi/04-resources-sdk-extensions.md#资源发现)

Kotlin 宿主可在 `AgentSession` 空闲时调用 `setModel(model, provider, automaticCompactionBudget)`。运行时同步保存显式选择后，再发布实际请求模型、宿主提供的 provider 和新预算；省略预算会关闭自动压缩。模型切换与提示、工具、摘要及日志收尾互斥，RPC 已支持从宿主预配置的目录选择模型。 [运行时模型切换](docs/specs/kmp-pi/03-sessions-context-rpc.md#运行时模型切换)

Kotlin 宿主可在空闲时调用 `AgentSession.setLeaf(leafId)` 选择会话内已有节点，传 null 从空分支开始。选择先同步日志，再更新模型历史和恢复诊断；保留当前 provider、模型、压缩预算及运行 ID，旧工具调用只回放记录。每次选择后重新估算上下文用量。持久 RPC 通过 `set_leaf` 使用同一入口。 [运行时分支选择](docs/specs/kmp-pi/03-sessions-context-rpc.md#运行时分支选择)

显式和提示前自动摘要会等待 provider 清理及子协程退出，再提交有效的首个终止回复；清理异常不丢弃已完成的摘要。提交前取消仍撤回摘要和尚未接纳的提示，提交开始后完成日志同步及投影更新。 [摘要生成与提交](docs/specs/kmp-pi/03-sessions-context-rpc.md#摘要生成与提交)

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

持久连接用 `{"id":"entries-1","type":"get_entries"}` 查询全部原始 KMP 条目与活跃 `leafId`，包含压缩前历史及废弃分支。可选 `since` 指定最后已见条目的 ID，按追加顺序增量读取。空闲时用 `{"id":"select-1","type":"set_leaf","leafId":"entry-id"}` 选择包含目标本身的父链，显式 `"leafId":null` 开始空分支。选择同步后返回 `leafId` 与 `seq`，再交付可选的 `session_recovery`，当前模型与工具授权保留。 [RPC 条目与分支选择](docs/specs/kmp-pi/03-sessions-context-rpc.md#rpc-条目与分支选择)

RPC 可用 `get_available_models` 查看目录，空闲时用 `{"id":"model-1","type":"set_model","provider":"openai","modelId":"second-model"}` 切换。启动参数 `--rpc-models models.json` 指定相对于 `--cwd` 或绝对路径的 UTF-8 JSON 文件，例如 `[{"id":"second-model","maxOutputTokens":4096,"contextWindow":128000}]`。各模型共用宿主端点和凭据；省略某项窗口会关闭该模型的压缩。切换保留历史，持久会话同步选择后才回执，新建和切换会话继承当前选择。 [RPC 模型切换](docs/specs/kmp-pi/03-sessions-context-rpc.md#rpc-模型切换)

用 `--context-window <数量>` 为持久会话提供模型的实际上下文窗口并启用自动压缩。窗口必须大于 `--max-output-tokens`。提示前尝试生成摘要时，JSONL 在运行开始前报告摘要结果。每次已接纳的运行在 `agent_end` 后发出 `agent_settled`。搭配 `--overflow-recovery` 可在服务端返回上下文超限或可恢复长度停止时自动省略失败回复、压缩早先 turn 并单次重试，保留已落盘工具结果不重放副作用（RPC 下若已配置含窗口的 `--rpc-models` 项也可启用）。配置窗口后，空闲的持久 RPC 连接也可发送 `{"id":"compact-1","type":"compact"}`，等待摘要提交或预算内跳过的响应后再关闭 stdin。 [JVM CLI 持久会话](docs/specs/kmp-pi/03-sessions-context-rpc.md#jvm-cli-持久会话) · [超限恢复与单次重试](docs/specs/kmp-pi/03-sessions-context-rpc.md#超限恢复与单次重试) · [RPC 显式压缩](docs/specs/kmp-pi/03-sessions-context-rpc.md#rpc-显式压缩)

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

2026-12-11 在 Windows 11、Microsoft OpenJDK 21.0.9 与 Gradle 8.11.1 上通过完整离线干净构建，八个模块共 363 项测试通过，失败、错误及跳过均为 0。第 037–038 轮交付阶段 4 `:pi-resources` 资源发现核心（设置合并优先级与来源追踪、项目信任边界与持久化、工作区指令发现、frontmatter、Skill/模板/`SYSTEM.md` 发现与展开以及不可变运行快照），JBR 11.0.16 强制重跑全部八个模块同样通过 363 项测试（8 个产物 JAR 共 970 个类均为 Java 11 字节码）。依赖版本及构建基线不变。在 PowerShell 运行以下任务可执行全量验收。 [本轮审查与验证](docs/specs/kmp-pi/04-resources-sdk-extensions.md#2026-12-11-第-038-轮资源发现第二切片验收与双向审查)

```powershell
.\gradlew.bat --offline clean build projects
```

首次填充依赖缓存时省略 `--offline`。在 macOS 和 Linux 上使用 `./gradlew` 运行相同任务。

## 许可证

项目许可证见 [LICENSE](LICENSE)。上游 Pi 的来源与固定版本见 [架构蓝图](docs/designs/kmp-pi-architecture.md)。
