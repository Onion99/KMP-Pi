# KMP Pi Agent

KMP Pi Agent 以 TypeScript 版 Pi 为行为基线，使用 Kotlin Multiplatform 实现 Agent 循环、模型流、工作区工具和可恢复会话。先交付桌面 JVM CLI，再把同一运行时接入 Kotlin SDK、Compose Desktop、Android 和 iOS。

阶段 1 已交付 `:pi-ai` 模型契约和 `:pi-agent-core` 运行内核，可用脚本化 provider 验证工具调用、输入队列与取消。阶段 2 已交付 `:pi-provider-http` 的 Chat Completions 流式适配器、`:pi-tools` 的工作区工具及 `:pi-cli` 的 JVM 单次 print 和 JSONL 模式。阶段 3 已交付 `:pi-session` 的 JSONL 会话日志和 `:pi-runtime` 的嵌入式 `AgentSession`，支持在工具执行前同步意图，并在重启后从活跃分支恢复上下文和报告结果未知的调用。 [会话运行时](docs/specs/kmp-pi/03-sessions-context-rpc.md#会话运行时)

## 运行 CLI

CLI 需要 Java 11 或更新版本。安装发行包后，将示例端点和模型替换为可用的 Chat Completions 配置。端点需要 Bearer 凭据时，在当前环境设置 `KMP_PI_API_KEY`。

```powershell
.\gradlew.bat --offline :pi-cli:installDist
.\pi-cli\build\install\kmp-pi\bin\kmp-pi.bat -p --endpoint 'http://127.0.0.1:8080/v1/chat/completions' --model 'your-model' --cwd '.' '概括工作区 README'
```

将 `-p` 换成 `--mode json` 可在 stdout 逐行读取会话头、消息、工具执行与收尾事件。实际调用的工具在结束记录中带有 `durationMs`。单次 CLI 模式在内存中运行，持久会话入口随阶段 3 后续切片交付。默认开放 `read`、`ls`、`find`、`grep`，`--tools` 可以收窄工具集合。macOS 和 Linux 使用 `./gradlew` 及 `./pi-cli/build/install/kmp-pi/bin/kmp-pi`。用 `--help` 查看全部选项。 [CLI 契约与退出码](docs/specs/kmp-pi/02-provider-tools-cli.md#cli)

## 开发文档

- [架构蓝图](docs/designs/kmp-pi-architecture.md)记录 TypeScript 对照、模块依赖、会话和平台边界。
- [分阶段实现](docs/specs/kmp-pi/README.md)列出阶段 0–6 的实现步骤、交付物和验收命令。
- [仓库整备](docs/specs/kmp-pi/00-repository-baseline.md)记录清理范围及 `pi/` 的固定检出方式。
- [自主迭代脚本](docs/agents/auto-loop.md)说明 Codex CLI 与 Antigravity CLI 的自循环及自驱动运行方式。
- [工程规范](AGENTS.MD)和 [CHANGELOG](CHANGELOG.md)记录开发约定与版本历史。

## 构建与验证

最新全量回归使用 Windows 11、Corretto 17、JBR 11 和 Gradle 8.11.1。在 PowerShell 运行以下任务，构建项目、执行七个模块的 JVM 测试并列出项目清单。 [实测版本与回归结果](docs/specs/kmp-pi/03-sessions-context-rpc.md#第-009-轮验收)

```powershell
.\gradlew.bat --offline clean build projects
```

首次填充依赖缓存时省略 `--offline`。在 macOS 和 Linux 上使用 `./gradlew` 运行相同任务。

## 许可证

项目许可证见 [LICENSE](LICENSE)。上游 Pi 的来源与固定版本见 [架构蓝图](docs/designs/kmp-pi-architecture.md)。
