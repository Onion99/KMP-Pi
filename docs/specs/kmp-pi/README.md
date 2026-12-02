# KMP Pi Agent 分阶段实现

系统边界、模块依赖和上游映射见 [架构蓝图](../../designs/kmp-pi-architecture.md)。

| 阶段 | 依赖 | 可验收的交付 | 状态 |
| --- | --- | --- | --- |
| [0 · 仓库整备](00-repository-baseline.md) | 工作区中的 Pi 源码检出 | 出清旧应用和原生构建，固定参考版本，验证纯 Kotlin/Gradle 基线 | 已完成 |
| [1 · Agent 内核](01-agent-core.md) | 0 | 脚本化 provider 驱动完整 tool-calling 循环、排队和取消 | 已完成 |
| [2 · Provider、工具与 CLI](02-provider-tools-cli.md) | 1 | JVM 命令行使用一个远程 provider 在临时工作区完成代码任务 | 进行中，HTTP provider 与 read/write/edit/bash/powershell 工具已验证，只读辅助工具（ls/find/grep）与 JVM CLI 待实现 |
| [3 · 会话、上下文与 RPC](03-sessions-context-rpc.md) | 2 | 重启后恢复会话树，按分支做压缩，RPC 客户端等待稳定态 | 待实现 |
| [4 · 资源、SDK 与扩展](04-resources-sdk-extensions.md) | 3 | 项目指令、Skill、模板、Kotlin SDK 与经过授权的 MCP 工具 | 待实现 |
| [5 · 交互终端和多端宿主](05-interactive-multiplatform.md) | 4 | 交互终端和新 Compose 宿主复用 Kotlin 运行时与 HTTP provider | 待实现 |
| [6 · 兼容性与发布验证](06-compatibility-release.md) | 5 | 以固定上游夹具验证已承诺的行为和平台能力 | 待实现 |

当前构建注册 `:pi-ai`、`:pi-agent-core`、`:pi-provider-http` 和 `:pi-tools`，四个模块均配置 JVM 目标。
阶段 2 交付首个可用于本地代码任务的 CLI，阶段 3 补齐可恢复会话。阶段文档中的待实现模块和命令对应后续验收。每次实施将实测命令与行为回填到所属阶段。 [最新切片回归](02-provider-tools-cli.md#平台进程工具切片) · [工程规范](../../../AGENTS.MD) · [CHANGELOG](../../../CHANGELOG.md)
