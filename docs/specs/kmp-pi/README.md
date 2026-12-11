# KMP Pi Agent 分阶段实现

系统边界、模块依赖和上游映射见 [架构蓝图](../../designs/kmp-pi-architecture.md)。

| 阶段 | 依赖 | 可验收的交付 | 状态 |
| --- | --- | --- | --- |
| [0 · 仓库整备](00-repository-baseline.md) | 工作区中的 Pi 源码检出 | 出清旧应用和原生构建，固定参考版本，验证纯 Kotlin/Gradle 基线 | 已完成 |
| [1 · Agent 内核](01-agent-core.md) | 0 | 脚本化 provider 驱动完整 tool-calling 循环、排队和取消 | 已完成 |
| [2 · Provider、工具与 CLI](02-provider-tools-cli.md) | 1 | JVM 命令行使用一个远程 provider 在临时工作区完成代码任务 | 进行中，HTTP provider、工作区工具与 JVM CLI print、JSONL 已通过本地验证，待真实端点验收 |
| [3 · 会话、上下文与 RPC](03-sessions-context-rpc.md) | 2 | 重启后恢复会话树，按分支做压缩，RPC 客户端等待稳定态 | 进行中，运行终止记录与完整分支恢复诊断、持久会话、显式和提示前自动压缩、单次上下文超限恢复与重试、运行时空闲模型与分支切换、`SessionSettled`、Pi JSONL v3 文本、system 段落补丁、自定义消息、分支摘要及压缩导入，以及 RPC 提示、输入队列、显式压缩、新建和切换会话、条目游标查询与分支选择、模型目录及空闲切换、取消和状态查询已通过本地验收 |
| [4 · 资源、SDK 与扩展](04-resources-sdk-extensions.md) | 3 | 项目指令、Skill、模板、Kotlin SDK 与经过授权的 MCP 工具 | 待实现 |
| [5 · 交互终端和多端宿主](05-interactive-multiplatform.md) | 4 | 交互终端和新 Compose 宿主复用 Kotlin 运行时与 HTTP provider | 待实现 |
| [6 · 兼容性与发布验证](06-compatibility-release.md) | 5 | 以固定上游夹具验证已承诺的行为和平台能力 | 待实现 |

第 `034`–`036` 轮完成并双向审查了会话级上下文超限恢复与单次重试：新增服务端超限识别、`AgentRunner.continueRun` 续跑、`SessionLog.planContext(..., requireOverLimit)`、`AgentSession` 的 `ActiveSessionRun` 单次恢复协调（保留已执行工具、省略失败回复、延迟 `run_end`、保持恢复期 `isCompacting` 连续与队列归属，并在重试期间累加 `agentState().activeRun.turn`），以及 CLI/RPC `--overflow-recovery` 与 `session_compaction` 投影；第 `036` 轮全仓双向审查补齐 `activeRun.turn` 累计与并发可见性防护、`runRecovery()` 首次规划 `CancellationException` 透传、回归校验与全仓工程/文档一致性同步。JDK 21 完整离线干净构建与 JBR 11 强制重跑全仓七个模块均通过 337 项测试。阶段 3 本地验收目标已全部覆盖，下一切片进入阶段 4 `:pi-resources`（设置合并、项目指令发现与信任策略）。 [本轮审查](03-sessions-context-rpc.md#2026-12-11-第-036-轮全仓双向审查与同步)

当前构建注册六个 JVM 目标库模块 `:pi-ai`、`:pi-agent-core`、`:pi-provider-http`、`:pi-tools`、`:pi-session`、`:pi-runtime`，以及 JVM 应用 `:pi-cli`。Kotlin 宿主和持久 RPC 共用会话内分支选择，取消、存储和标准流顺序已通过回归。 [分支选择验收](03-sessions-context-rpc.md#2026-12-09-rpc-条目与分支选择验收)
阶段 2 的整体验收仍需真实端点、模型和所需凭据。阶段 3 已用本地夹具验证竞争写入、半写尾行、工具结果关联、标准 JSON 字面量校验、进程中断、CLI 跨进程恢复，以及自动摘要的提交、失败回退与提示取消。Pi v3 导入夹具覆盖原文件保护、活跃分支、system 段落补丁及清空、checkpoint 的分支恢复和取消、工具结果及耗时保留和跨进程回灌。自定义消息覆盖隐藏正文可见性、展示及详情元数据、空正文、父链提示、工具批次、真实 turn 校验和跨进程恢复。分支摘要覆盖来源归属、父链 system 继承、工具批次闭合、真实用户 turn 校验及独立进程恢复。压缩导入覆盖完整 system 快照及后续补丁、祖先与自引用切点、元数据及工具批次内切点、未知摘要模型、再次原生压缩和全分支恢复诊断。重复压缩还覆盖保留旧压缩条目时只投影最近摘要、保持工具关联、准确计量及重新选择旧分支。RPC 发行包测试覆盖多次对话、请求关联、队列顺序与待处理输入交还、显式摘要提交与跳过、空闲时新建和切换会话、模型目录与切换、恢复诊断与跨进程恢复、活动状态查询、运行与摘要取消，以及标准流关闭。 [本轮验收](03-sessions-context-rpc.md#2026-12-09-rpc-模型切换验收) · [工程规范](../../../AGENTS.MD) · [CHANGELOG](../../../CHANGELOG.md)
