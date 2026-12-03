# KMP Pi Agent 分阶段实现

系统边界、模块依赖和上游映射见 [架构蓝图](../../designs/kmp-pi-architecture.md)。

| 阶段 | 依赖 | 可验收的交付 | 状态 |
| --- | --- | --- | --- |
| [0 · 仓库整备](00-repository-baseline.md) | 工作区中的 Pi 源码检出 | 出清旧应用和原生构建，固定参考版本，验证纯 Kotlin/Gradle 基线 | 已完成 |
| [1 · Agent 内核](01-agent-core.md) | 0 | 脚本化 provider 驱动完整 tool-calling 循环、排队和取消 | 已完成 |
| [2 · Provider、工具与 CLI](02-provider-tools-cli.md) | 1 | JVM 命令行使用一个远程 provider 在临时工作区完成代码任务 | 进行中，HTTP provider、工作区工具与 JVM CLI print、JSONL 已通过本地验证，待真实端点验收 |
| [3 · 会话、上下文与 RPC](03-sessions-context-rpc.md) | 2 | 重启后恢复会话树，按分支做压缩，RPC 客户端等待稳定态 | 进行中，会话日志、`AgentSession`、CLI 新建与续跑、上下文预算及完整 turn 切点已通过本地验收，下一切片为压缩摘要写入与恢复投影 |
| [4 · 资源、SDK 与扩展](04-resources-sdk-extensions.md) | 3 | 项目指令、Skill、模板、Kotlin SDK 与经过授权的 MCP 工具 | 待实现 |
| [5 · 交互终端和多端宿主](05-interactive-multiplatform.md) | 4 | 交互终端和新 Compose 宿主复用 Kotlin 运行时与 HTTP provider | 待实现 |
| [6 · 兼容性与发布验证](06-compatibility-release.md) | 5 | 以固定上游夹具验证已承诺的行为和平台能力 | 待实现 |

当前构建注册六个 JVM 目标库模块 `:pi-ai`、`:pi-agent-core`、`:pi-provider-http`、`:pi-tools`、`:pi-session`、`:pi-runtime`，以及 JVM 应用 `:pi-cli`。
阶段 2 的整体验收仍需真实端点、模型和所需凭据。阶段 3 已用本地夹具验证竞争写入、半写尾行、工具结果关联、运行时提交顺序、进程中断、CLI 跨进程恢复及活跃分支的预算和切点。阶段文档中的待实现模块和命令对应后续验收。 [本轮验收](03-sessions-context-rpc.md#第-011-轮验收) · [工程规范](../../../AGENTS.MD) · [CHANGELOG](../../../CHANGELOG.md)
