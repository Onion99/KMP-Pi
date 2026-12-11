# Kotlin Multiplatform Pi Agent 架构蓝图

> 2026-12-11。阶段 0–1 已完成。阶段 2 的 HTTP provider、工作区工具和 JVM CLI print、JSONL 已通过本地验收，待真实端点 smoke test。阶段 3 已交付会话日志、分支投影、上下文编辑、Pi JSONL v3 文本与摘要导入、显式及提示前自动压缩、单次上下文超限恢复与重试、空闲模型与分支切换、运行终止记录与恢复诊断和会话收尾，以及 RPC 提示、队列、压缩、新建与切换会话、模型目录与切换、取消和状态查询。第 037–038 轮交付阶段 4 `:pi-resources` 模块的资源发现核心（设置合并优先级与每项来源追踪、项目信任边界与 `trust.json` 持久化、工作区指令发现、`Frontmatter`、`SKILL.md`/`~/.agents/skills`/受信任 `.agents/skills`、Prompt Template 发现与 `/skill:name`/模板展开、`SYSTEM.md`/`APPEND_SYSTEM.md` 与不可变运行快照）；JDK 21 完整离线干净构建与 JBR 11 强制重跑八个模块均通过 363 项测试。阶段 4 接入运行时/CLI、Kotlin SDK、扩展与 MCP 以及阶段 5–6 为后续设计。 [阶段 4 资源发现验收](../specs/kmp-pi/04-resources-sdk-extensions.md#2026-12-11-第-038-轮资源发现第二切片验收与双向审查)

KMP Pi Agent 首先交付可在本地项目中运行的 JVM CLI。它流式请求模型，执行获准的工具，并把结果交回模型。随后加入历史会话恢复，并将 Kotlin 公共模块接入 SDK、Compose Desktop、Android 和 iOS。

## 上游基线

工作区的 `pi/` 是独立 Git 检出，设计和兼容性夹具读取固定提交 `cb4589849c018d39d096ebe8b1ccf61a90579f7c` 中的文件。上游采用 MIT 许可证，若移植其代码或测试，随相应内容保留版权和许可声明。 [Pi 源码基线](https://github.com/earendil-works/pi/tree/cb4589849c018d39d096ebe8b1ccf61a90579f7c) · [本地复现](../specs/kmp-pi/00-repository-baseline.md#上游复现)

| TypeScript 入口 | 行为参照 | Kotlin 落点 |
| --- | --- | --- |
| `packages/ai/src/types.ts`、`packages/ai/src/api/openai-completions.ts`、`packages/ai/src/api/transform-messages.ts` | 公共消息、流式事件、停止原因、用量、工具参数和历史投影 | 阶段 1 的 `:pi-ai`，阶段 2 的 `:pi-provider-http` |
| `packages/agent/src/agent-loop.ts`、`packages/agent/src/agent.ts` | Agent turn、上下文转换、工具反馈、steering、follow-up 和取消 | 阶段 1 的 `:pi-agent-core` |
| `packages/coding-agent/src/core/tools/`、`packages/coding-agent/src/modes/` | 代码工作区工具、print、JSON、RPC、交互模式 | 阶段 2 的 `:pi-tools`、`:pi-cli`，阶段 3 的 RPC，阶段 5 的交互终端 |
| `packages/coding-agent/src/core/session-manager.ts`、`core/agent-session.ts`、`core/compaction/`、`packages/durable/src/session/` | JSONL v3 格式、会话树、消息与工具执行顺序、恢复、主动分支及上下文压缩 | 阶段 3 的 `:pi-session` 和 `:pi-runtime` |
| `packages/coding-agent/src/core/sdk.ts`、`resource-loader.ts`、`extensions/`、`mcp-servers.ts` | SDK、项目资源发现、生命周期钩子与外部工具 | 阶段 4 的 `:pi-resources`、`:pi-runtime` SDK 和接入适配器 |
| `packages/tui/`、`packages/coding-agent/src/modes/interactive/` | 消息、工具进度、输入队列及分支导航 | 阶段 5 的 JVM 交互模式和 Compose 客户端 |

首轮兼容范围是 tool-calling、会话语义、可移植文本资源和明确定义的 JSON/RPC 子集。TypeScript 扩展、npm 包、codemode、tool search、上游应用及全量 provider 目录进入后续需求评估，每项能力以独立的兼容性用例确认。

## 模块与依赖

```mermaid
flowchart TD
    CLI["pi-cli · JVM CLI / RPC"] --> Runtime["pi-runtime · AgentSession / Kotlin SDK"]
    CLI --> Session["pi-session · 会话树 / JSONL / 压缩"]
    CLI --> Core["pi-agent-core · Run / Turn / 工具契约"]
    CLI --> HTTP["pi-provider-http · Ktor"]
    CLI --> Tools["pi-tools · 工作区工具 / 权限策略"]
    UI["pi-app · Desktop / Android / iOS"] --> Runtime
    Runtime --> Core
    Runtime --> Session
    Runtime --> Resources["pi-resources · 设置 / 上下文 / Skill"]
    Resources --> AI
    Session --> AI
    Tools --> Core
    Core --> AI["pi-ai · 统一消息 / ModelProvider"]
    HTTP --> AI
```

图中箭头指向目标结构的编译依赖。当前 CLI 装配 HTTP provider 和 `JvmWorkspace`，用 `AgentRunner` 执行内存运行，或用 `JvmSessionStorage`、`SessionLog` 和 `AgentSession` 执行持久运行。

`settings.gradle.kts` 当前注册以下八个模块。七个库模块配置 Kotlin JVM 目标，公共实现放在 `commonMain`，平台文件访问放在 `jvmMain`。JVM 应用 `:pi-cli` 使用 `src/main`。库和应用共用版本目录中的 Java 11 字节码目标。版本目录固定 Kotlin 2.4.0、协程 1.10.2、序列化 1.8.1 和 Ktor 3.2.3，Wrapper 使用 Gradle 8.11.1。

| 已注册模块 | 主要生产依赖 | JVM 测试装配 |
| --- | --- | --- |
| `:pi-ai` | 协程 Core、序列化 JSON | 消息、事件序列化 |
| `:pi-agent-core` | `:pi-ai` | 脚本化 provider、内存工具 |
| `:pi-provider-http` | `:pi-ai`、Ktor Client Core | 协议夹具。`jvmTest` 引入 `:pi-agent-core` 和 CIO 进行回环集成 |
| `:pi-tools` | `:pi-agent-core` | 公共读取、列目录、glob 搜索、内容 grep、写入、编辑、diff 与进程工具夹具。`jvmTest` 使用临时工作区验证 `JvmWorkspace` 的只读与禁 shell 约束、`.gitignore` 过滤与真实路径防逃逸、路径锁、原子提交、冲突检测，以及 `JvmShellRunner` 的筛选环境、有界输出与进程树回收 |
| `:pi-cli` | `:pi-agent-core`、`:pi-provider-http`、`:pi-runtime`、`:pi-session`、`:pi-tools`、协程 Core、序列化 JSON、Ktor CIO、运行时 SLF4J NOP | `test` 用发行包子进程与本地 SSE 端点验证 print、JSONL、工具授权及回灌、工具耗时、慢管道、取消、退出码和跨进程恢复。导入回归覆盖 Pi 文件迁移、工具结果回放和恢复诊断。RPC 回归覆盖命令关联、队列交付、显式压缩与预算内跳过、新建会话与历史隔离、切换到已有会话的活跃分支及恢复诊断、写入边界、EOF 和断管 |
| `:pi-session` | `:pi-ai` | `commonTest` 注入存储验证序号、分支、工具结果关联、预算与完整 turn 切点，以及摘要提交、重复压缩和坏记录恢复。`jvmTest` 用临时文件验证 UTF-8 JSONL、文件锁、竞争写入、半写结果恢复及 Pi 导入的格式诊断、源文件保护和目标竞争 |
| `:pi-runtime` | `:pi-agent-core`、`:pi-session` | `commonTest` 覆盖日志提交顺序、恢复投影、挂接及分支选择后的用量、压缩与模型和分支切换的并发及取消、配置发布，以及队列和持久化结束后的会话收尾。`jvmTest` 强制中断脚本化会话进程并验证恢复运行与规划，另验证分支选择在下一次提示前已落盘及重开后新根恢复 |
| `:pi-resources` | `:pi-ai` | `commonTest` 覆盖四层设置合并优先级、每项 `SettingKey` 来源追踪、用户独占字段与宿主工具权限边界、非交互/持久化/父目录继承项目信任解析、同目录五级指令优先级、YAML frontmatter 解析与行列报错、Skill/Prompt Template 发现（含 `.agents/skills`、`!`/`+`/`-` 与 `.gitignore`）、碰撞与格式诊断、`<available_skills>` 渲染、`/skill:name` 与 `/template` 参数解析和单次替换展开、`SYSTEM.md`/`APPEND_SYSTEM.md` 信任加载、不可变运行快照及重载取消保留。`jvmTest` 使用临时工作区与文件锁验证 `trust.json` 原子提交、损坏拒写、Windows 大小写键去重、`~/.agents/skills` 排除与软链/联接去重、`.git` 停止边界、越界符号链接与 NTFS 联接拦截、非法 UTF-8 诊断及嵌套 git worktree 上下文遮蔽 |

| 层 | 责任 |
| --- | --- |
| `:pi-ai` | 定义角色、内容块、`ModelRequest`、`ModelEvent`、停止原因和 provider 接口。provider 私有字段由适配器保管。 |
| `:pi-agent-core` | 串行协调一个会话的运行、消息队列和工具调用。公共代码使用 Kotlin、协程和序列化。 |
| `:pi-session` | 维护已持久化的消息树与活跃位置。公共层从完整分支推导未确认调用，按最近摘要投影模型历史，并提供上下文规划与摘要条目校验。平台层通过 `SessionStorage` 提供文件事务。JVM 导入器验证外部 Pi 日志并发布一份工作区绑定的 schema 1 日志。 |
| `:pi-runtime` | 以 `AgentSession` 编排活跃分支、持久化和核心运行，提供上下文规划、显式压缩、宿主启用的提示前自动压缩与单次超限恢复重试、空闲模型与分支切换和会话收尾。 |
| `:pi-tools`、`:pi-resources` | 前者执行工具并检查宿主能力，后者解析资源、计算覆盖顺序并记录来源。 |
| `:pi-provider-http` | 在 `commonMain` 用 Ktor 将 `:pi-ai` 的模型请求与 Chat Completions SSE 互相映射。宿主创建 HTTP 客户端并注入端点、模型配置和凭据。JVM CLI 与回环测试装配 CIO。 |
| 宿主 | `:pi-cli` 管理参数、会话路径、工作区权限、客户端生命周期、进程关闭、UTF-8 标准流及 RPC 命令和事件传输。Compose 管理界面和平台生命周期。在宿主进入点组装运行时。 |

## 从输入到结果

1. 宿主将已打开的会话日志、provider 和工具注册表传给 `AgentSession`。配置自动压缩预算时，运行时先检查已提交的活跃分支，并同步写入成功生成的摘要，再接纳新提示。内核生成运行 ID，运行时从活跃分支构造模型请求历史。
2. 内核消费 provider 流。文本和思考增量用于界面反馈，最终 assistant 消息确定本轮的正文、工具调用、用量和停止原因。
3. 运行时在工具批次开始前同步完整意图，以意图条目 ID 和 `toolCallId` 关联结果，并在下一项工具或模型请求前同步每条结果。内核和宿主工具在执行时按各自契约应用参数和权限校验。
4. 内核在当前工具批次结束后取 steering，在原运行即将结束时取 follow-up。JVM RPC 向已接纳的运行 ID 提交队列输入。取消由运行拥有的协程作用域传播到 HTTP、文件操作或子进程。
5. `RunEnded` 表示一次内核运行结束，持久会话在此之前完成本次日志写入或报告失败。`SessionRun.events` 随后交付一次 `SessionSettled`，表示该运行的压缩、队列推进和取消收尾均已结束。单次 JSON 模式在 HTTP 客户端清理后投影 `agent_settled`。RPC 在同一进程中连续提交提示，每次运行收尾后写出 `agent_settled`，退出时关闭客户端。Compose 可复用会话收尾。 [会话收尾事件](../specs/kmp-pi/03-sessions-context-rpc.md#会话收尾事件) · [RPC 子集](../specs/kmp-pi/03-sessions-context-rpc.md#rpc-子集)

## 数据和兼容性

- `AgentRunner` 以协程互斥锁协调同一会话的输入、工具结果和运行结束。`snapshot()` 返回已提交消息与活动进度。`prompt` 提供有界回放和序号，`promptWithOrderedEvents` 为单一订阅者交付连续序号，在锁外等待消费。收到首个终止回复时先捕获正文、停止原因、用量与调用，再等待 provider 清理及子协程退出；清理期间的取消或异常不覆盖该回复，仍正常校验调用。已接收回复、已完成的工具结果与取消收尾在背压期间仍可提交，取消时为已接纳批次中未完成的调用补齐结果。 [内核公共契约](../specs/kmp-pi/01-agent-core.md) · [清理边界验收](../specs/kmp-pi/03-sessions-context-rpc.md#2026-12-05-终止回复清理边界验收)
- `:pi-cli` 的 print 模式提交一个提示，等待 `AgentRun.awaitResult()` 并以 UTF-8 输出最终助手文本。JSON 模式在 JVM 宿主投影固定上游的会话头及 agent、turn、message、tool 事件，每条记录以 LF 结束。单一写线程负责刷新，JVM 关闭钩子取消宿主作用域并等待内核、工具和客户端清理，给 JSONL 写端保留有限的排空时间。运行诊断经 stderr 输出。 [CLI 契约](../specs/kmp-pi/02-provider-tools-cli.md#cli)
- 工具参数用 `JsonObject` 表示，工具结果包含有序内容和可选的结构化详情。`Message.ToolResult.durationMs` 在工具实际执行时记录单调时钟测得的毫秒数，由 JSONL 投影随结果发送。宿主选取授权工具后，注册表以同一组工具提供模型可见定义和执行映射。
- `:pi-session` 追加 schema 1 JSONL，并通过显式 `set_leaf` 记录分支选择。文件锁保护创建、追加和修复，`SessionLog` 用序号和活跃 leaf 校验变更，在文件同步后发布状态。原生日志写入与恢复复用 `:pi-ai` 的 JSON 字面量校验，拒绝结构化参数和详情中的非法裸值。宿主可读取只读快照，或用 `activeLeaf()` 获取已提交的活跃条目。打开会话时可截掉完整前缀后的半写尾行，遇到完整坏记录时保留全部文件字节并报告有效前缀，未来 schema 返回版本诊断。 [会话日志](../specs/kmp-pi/03-sessions-context-rpc.md#会话日志)
- Schema 1 的 `tool_intent` 保存已接纳的整条 assistant 回复及调用批次。`tool_result` 以意图条目 ID 和 `toolCallId` 关联单个结果。`SessionProjector` 读取活跃分支的既有结果，以 `OUTCOME_UNKNOWN` 闭合已接纳批次中缺失结果的调用，并返回宿主可展示的未确认调用清单。 [工具意图与结果](../specs/kmp-pi/03-sessions-context-rpc.md#工具意图与结果)
- Schema 1 的 `system_checkpoint` 以 `Message.System` 保存完整提示。公共投影将活跃分支上的最近 checkpoint 放在首部，替换此前的 system 指令，保留后续普通 system 消息。空文本可清空指令，checkpoint 与压缩均不结束工具批次。具名段落的替换和删除在 JVM Pi 导入边界合并为 checkpoint，模型契约保持文本接口。 [System checkpoint](../specs/kmp-pi/03-sessions-context-rpc.md#system-checkpoint)
- Schema 1 的 `model_change` 以 `modelChange: ModelId` 保存显式选择，以空 user payload 满足既有记录结构。`SessionLog.appendModelChange` 同步追加；`SessionProjection.lastModelChange` 从完整活跃父链读取，不受压缩和文本编辑影响，不从 assistant 推断响应模型。记录不贡献模型消息、turn、token 或摘要输入，不结束工具批次，并使此前用量失效。Pi v3 导入保留字段、ID、父链和时间，宿主继续决定实际请求的 provider、凭据及模型。 [模型变更记录](../specs/kmp-pi/03-sessions-context-rpc.md#模型变更记录)
- `AgentSession.setModel(model, provider, automaticCompactionBudget)` 在空闲时追加模型选择，日志同步成功后以同一不可变快照发布宿主提供的 provider、模型与新预算。省略预算关闭自动压缩。运行、日志收尾、压缩及其他切换期间拒绝切换；切换写入期间拒绝新提示，显式压缩返回 `Busy`。普通模型请求和默认摘要使用已发布配置，压缩的默认值在接纳锁内读取。进入写入区后取消仍完成配置发布，写入失败保留旧配置并要求重新打开；重新挂接不从元数据推断端点或凭据。RPC 通过宿主目录提供切换入口。 [运行时模型切换](../specs/kmp-pi/03-sessions-context-rpc.md#运行时模型切换)
- Schema 1 的 `branch_summary` 以 `Message.User` 保存摘要原文，以 `BranchSummaryMetadata.fromId` 保存离开路径的来源。`parentId` 决定摘要与 system 状态归属；来源可为 `root` 或导出文件未包含的节点。公共投影采用上游分支摘要包裹文本，关闭此前工具批次并报告缺失结果。摘要参与 token 计量和后续摘要输入，规划与原生切点校验不把它计作用户 turn。 [分支摘要](../specs/kmp-pi/03-sessions-context-rpc.md#分支摘要)
- Schema 1 的 `custom_message` 以 `Message.User` 保存文本，以 `CustomMessageMetadata` 保存 `customType`、`display` 和可选 JSON 详情。正文不受展示标记影响，始终进入模型并闭合工具批次；元数据不进入模型。注入上下文不产生真实用户 turn，原生压缩提交与规划复用可见 turn 投影，Pi 切点可以保留自定义消息。 [自定义消息](../specs/kmp-pi/03-sessions-context-rpc.md#自定义消息)
- Schema 1 的 `context_edit` 以 user payload 保存替换文本，以 `ContextEditMetadata(targetId, omit)` 区分空文本与省略。目标必须是同一父链上可编辑的用户、助手、工具结果或自定义消息。公共投影在最近压缩保留范围内应用最后一次编辑，保持原角色与元数据；编辑自身不发给模型、不结束原始工具意图。原日志与恢复诊断保持未编辑语义，工具结果仍须有可见调用。规划与原生切点校验使用编辑后的真实 turn，编辑前 provider 用量失效。JVM 导入支持 null 省略及文本替换，文本块以 LF 合并，图像、思考与调用块替换仍不支持。 [上下文编辑](../specs/kmp-pi/03-sessions-context-rpc.md#上下文编辑)
- 上下文编辑在工具批次遍历期间应用，省略的 user、assistant 和自定义消息仍保留原批次边界。旧 `message` 日志缺少意图 ID，这一边界防止后续同 ID 结果被错误分配给更早的调用；省略首个有效结果也不会使后续重复结果补位。隐藏消息本身不贡献正文、turn 或 token；原始恢复诊断与显式 `tool_result.intentId` 的校验保持有效。 [编辑与工具归属验收](../specs/kmp-pi/03-sessions-context-rpc.md#2026-12-05-省略消息的工具批次验收)
- `AgentSession.setLeaf(leafId)` 在空闲时同步选择已有节点或 null 空分支，然后按父链刷新内核消息、摘要、编辑和恢复诊断。保留当前宿主配置、最近运行及运行 ID，历史工具只投影记录；下一次追加从所选节点或新根继续。模型、分支提交及压缩与运行互斥，选择提交中的取消仍完成同步和刷新；写入失败要求重开。选择重置用量复用基线，防止旧分支绕过当前 provider 的模型变更记录；模型或分支发布期间拒绝上下文规划，避免读到不匹配的基线。Kotlin 宿主及持久 RPC 共用此入口。 [运行时分支选择](../specs/kmp-pi/03-sessions-context-rpc.md#运行时分支选择)
- `ContextBudget` 用模型窗口扣除输出预留，按匹配当前请求配置的 provider 用量或保守估算衡量投影上下文。`AgentSession.planContext` 使用当前工具定义及挂接或最近分支选择之后产生的用量，同时要求晚于最近摘要、system 边界、上下文编辑和模型变更。`ContextCompactor` 从模型历史选取完整用户 turn 的切点，保全当前 system 提示、调用与结果，并返回对应日志位置。 [上下文构建与压缩](../specs/kmp-pi/03-sessions-context-rpc.md#上下文构建与压缩)
- `AgentSession.compact` 在空闲会话中请求摘要，以完整用户 turn 的计划位置校验并同步写入 `compaction`。摘要请求使用宿主选择的模型与空工具列表。收集在独立子作用域内捕获首个终止回复，等待 provider 清理和子协程退出；清理异常不替换已收到的正文与停止原因，仍校验摘要。提交前调用方或挂接作用域取消会丢弃摘要，进入写入区后完成同步及投影更新。下一次模型请求从活跃分支的最近摘要和保留消息继续，恢复诊断覆盖完整活跃分支。 [压缩记录](../specs/kmp-pi/03-sessions-context-rpc.md#压缩记录) · [摘要生成与提交](../specs/kmp-pi/03-sessions-context-rpc.md#摘要生成与提交)
- `CompactionMetadata.source` 缺省为 `native`，原生压缩记录实际摘要模型并校验完整用户 turn 切点。Pi 导入写入 `pi_v3`，摘要模型保持未知，token 计数可为零，切点可指向祖先或自身。其 `systemPrompt` 保存源完整快照，缺省时清除此前的 system 状态。公共投影按最近 system 边界重建提示，只为可见调用回放工具结果，并从完整分支推导恢复诊断。摘要不构成新的用户 turn。 [Pi 压缩导入](../specs/kmp-pi/03-sessions-context-rpc.md#pi-jsonl-v3-导入)
- Pi 切点可直接保留旧压缩条目，或保留穿过该条目的工具批次。模型历史只投影最近摘要；旧压缩条目保留在原始日志中，不贡献正文、不闭合工具批次，也不参与 token 计量或后续摘要输入。切换到旧分支时重新选择该分支最近摘要，完整分支的恢复诊断保持有效。 [重复压缩边界](../specs/kmp-pi/03-sessions-context-rpc.md#上下文构建与压缩)
- `AgentSession` 在启用自动压缩时为当前提示保留会话，可在提示前检查并在超限时生成摘要；若宿主显式启用 `overflowRecovery`，首次运行因上下文超限或可恢复长度停止失败且分支至少有两个完整用户 turn 时，会延迟 `run_end`、用 `context_edit(omit)` 省略失败助手回复（保留已落盘工具结果不重放副作用）、在不要求本地估算超限的前提下压缩早先 turn，并通过 `continueRun` 单次重试，随后在 `SessionSettled` 前同步唯一 `run_end`。摘要失败或中止沿已有省略结果交还恢复队列，提交协程或挂接作用域取消按进入提交区先后决定撤回或完成落盘。 [提示前自动压缩](../specs/kmp-pi/03-sessions-context-rpc.md#提示前自动压缩) · [超限恢复与单次重试](../specs/kmp-pi/03-sessions-context-rpc.md#超限恢复与单次重试)
- Schema 1 在首条普通 user 消息上以 `runStart` 保存局部运行 ID，`run_end` 保存停止原因、轮数和冻结的未消费队列，以开始条目 ID 跨进程关联。终止钩子在锁外等待同步，收尾和取消回执在其后交付，提交期间取消不覆盖冻结结果。`SessionProjection.runDiagnostics` 沿完整活跃父链报告异常及终态未知，不进入模型上下文、turn 或用量，也不证明工具结果。CLI 恢复记录携带诊断，队列与工具不自动重放，未完整收尾前的队列不保证落盘。 [运行终止记录](../specs/kmp-pi/03-sessions-context-rpc.md#运行终止记录)
- `AgentSession` 通过 `AgentRunJournal` 在内核状态锁外等待日志写入，模型请求从同一活跃分支投影历史。观察事件可以先于日志提交。取消时保存已完成的结果和助手草稿，清理过程生成的工具结果留在运行事件中。写入失败结束运行，宿主重新打开日志后可恢复。 [会话运行时](../specs/kmp-pi/03-sessions-context-rpc.md#会话运行时)
- JVM CLI 通过 `--new-session` 或 `--session` 显式选择日志路径，以规范工作区路径限制恢复范围。恢复持有文件锁并先检查工作区，再修复半写尾行。JSONL 会话头沿用已存的 ID 和创建时间，`session_recovery` 在新一轮事件前报告截尾和结果未知的调用。`--context-window` 为持久会话提供自动压缩预算，JSONL 通过 `session_compaction` 报告摘要结果。 [JVM CLI 持久会话](../specs/kmp-pi/03-sessions-context-rpc.md#jvm-cli-持久会话)
- `--mode rpc` 在 JVM 宿主接收 UTF-8 JSONL 命令。回执中的请求 ID 标识命令，模型和工具事件沿用单次 JSON 的投影。提示接纳期间，命令循环可读取状态或取消提交。`steer`、`follow_up` 和 `prompt.streamingBehavior` 为已接纳的活动运行入队，用户消息进入 turn 时沿原路径提交。收尾时通过 `agent_settled.pendingInputs` 交还仍在队列中的输入。`abort` 等待收尾记录后确认。独立的标准流线程允许协程清理模型和会话，单一 stdout 写线程保留背压。 [RPC 子集](../specs/kmp-pi/03-sessions-context-rpc.md#rpc-子集)
- RPC `set_model` 在空闲时选择宿主配置的模型，`get_available_models` 返回固定顺序的模型字段子集。`--rpc-models` 文件在启动时读取，预先装配同一端点与凭据下各模型的 provider、输出上限和可选窗口。持久模式先同步日志，再发布配置及回执；内存模式保留同一内核、历史与运行 ID。后续请求和两类摘要使用当前配置，新建和切换会话继承当前选择，独立进程仍以启动参数为准。 [RPC 模型切换](../specs/kmp-pi/03-sessions-context-rpc.md#rpc-模型切换)
- RPC `compact` 在配置窗口的空闲持久会话中复用 `AgentSession.compact`。摘要提交后从活跃条目与上下文估算构造回执，预算内或缺少切点时返回跳过。`abort` 及 EOF 等待摘要终态，写入开始后的取消按实际提交结果回执。 [RPC 显式压缩](../specs/kmp-pi/03-sessions-context-rpc.md#rpc-显式压缩)
- RPC `new_session` 在空闲时由 CLI 创建并挂接新会话。持久连接在当前日志目录同步提交新 header，原日志可用 `--session` 恢复。内存连接替换为新的内核运行器。两种模式沿用宿主装配的模型、工具和压缩配置，`get_state` 立即反映新会话。 [RPC 新建会话](../specs/kmp-pi/03-sessions-context-rpc.md#rpc-新建会话)
- RPC `switch_session` 在空闲时由 CLI 打开同一工作区的现有日志并挂接其活跃分支。目标发布后依次交付成功回执与可选的 `session_recovery`。打开失败时命令循环继续接受当前会话的请求。原会话的持久化故障仍计入进程退出状态。 [RPC 切换会话](../specs/kmp-pi/03-sessions-context-rpc.md#rpc-切换会话)
- 持久 RPC `get_entries` 从同一快照返回追加顺序的 KMP 原始条目及 leaf，`since` 游标覆盖全部分支和压缩前历史，运行及摘要期间也可查询。空闲时 `set_leaf` 同步选择节点或显式 null 并刷新投影，回执已提交的 leaf 和序号后再交付完整分支的恢复诊断。后续 abort、查询和 EOF 等待选择提交及输出，宿主模型、预算和运行 ID 保留。 [RPC 条目与分支选择](../specs/kmp-pi/03-sessions-context-rpc.md#rpc-条目与分支选择)
- `--import-session` 离线把支持的 Pi JSONL v3 文本记录、工具批次、自定义消息、分支摘要和压缩摘要写入新日志，按最后一条源记录的父链选择活跃分支，并保留工具结果的可选非负整数 `durationMs`。system 正文按父链累积，段落按名称替换或删除；压缩快照重置其分支上的完整提示，后续补丁从该快照继续，兄弟分支互不影响。分支摘要保留来源标记，继承父链上的提示，不读取来源分支的指令、工具结果或摘要生成用量。元数据切点映射到保留范围内的首个已导入条目，空范围映射为压缩自身。JVM 导入器复用公共日志校验，验证结束后同步暂存文件并排他发布。无法映射的记录报告源文件与行号，原文件保留。 [Pi JSONL v3 导入](../specs/kmp-pi/03-sessions-context-rpc.md#pi-jsonl-v3-导入)
- 阶段 2 的 `OpenAiChatCompletionsProvider` 依据显式停止原因、工具参数和用量构造最终消息。工具片段按索引合并，空字符串占位保留此前的调用标识。宿主提供的非空白 `apiKey` 用于 Bearer 鉴权。请求历史保留可重放的回复及对应的工具结果，在下一条用户或 assistant 消息前补齐缺失结果，再发送批次内暂存的 system 消息。可恢复错误仅在可见增量、工具片段和停止原因出现前重试。阶段 5 在桌面及移动宿主中复用该适配器。 [阶段 2 HTTP provider](../specs/kmp-pi/02-provider-tools-cli.md#http-provider)
- 项目信任、工作区路径和工具权限由宿主赋予。`JvmWorkspace` 默认授权 `read`、`ls`、`find`、`grep`，并在文件操作前校验真实路径。`read` 与 `grep` 使用取消安全的文件流交接。`find` 和 `grep` 逐目录应用 `.gitignore`，确认有额外命中后才报告条数上限。`grep` 验证候选文件的完整 UTF-8 字节流，缩短长行时保全字符边界。项目文档、模型输出和工具结果都作为普通输入处理。 [阶段 2 工作区工具](../specs/kmp-pi/02-provider-tools-cli.md#工具)
- 获准的写入和编辑按规范路径串行化，在同目录暂存并校验文件版本后原子提交。`edit` 保留替换范围外的原始字节，包括 BOM 和混合行尾。获准的进程使用工作区根作为 `cwd`，筛选继承环境后合并宿主显式提供的值，先启动计时和输出读取，再写入 stdin。进程工具按 UTF-8 字节保留输出尾部，并在启动交接取消、执行取消或超时时回收 shell 及当时可追踪的后代进程。部署环境提供操作系统级隔离。 [阶段 2 工作区工具](../specs/kmp-pi/02-provider-tools-cli.md#工具)
- 阶段 4 的 `:pi-resources` 按 `DEFAULT -> USER -> 受信任 PROJECT -> EXPLICIT` 合并设置，复用 `:pi-ai` 的严格 JSON 字面量校验并为每项 `SettingKey` 记录 `SettingProvenance`。`defaultProjectTrust` 与 `httpProxy` 仅允许用户或显式配置；`defaultTools`（默认只读 `read`、`ls`、`find`、`grep`）通过 `resolveAuthorizedTools` 受宿主工具授权约束，项目设置与资源不可提权。项目信任按显式覆盖、`trust.json` 最近祖先规则、用户 `defaultProjectTrust` 与交互回调（非交互未决默认拒绝）解析，文件损坏时失败关闭。上下文指令按用户目录与工作区根到 `cwd` 依次发现（每目录优先 `AGENTS.override.md > AGENTS.md > AGENTS.MD > CLAUDE.md > CLAUDE.MD`，忽略同名子目录、跳过嵌套 git worktree 遮蔽文件，并以真实路径校验拦截逃逸出工作区根的文件与 `cwd`）。`Frontmatter` 解析 YAML 标量、块文本、流式集合与行列错误；`ResourceDiscoveryEngine` 沿 `EXPLICIT -> PROJECT -> USER` 优先级发现 `SKILL.md`（含 `~/.agents/skills` 与受信任 `.agents/skills` 至 `.git` 根）、Prompt Templates 与受信任的 `.pi/{SYSTEM.md,APPEND_SYSTEM.md}`，支持 `.gitignore`/`.ignore`/`.fdignore`、`!`/`+`/`-` 过滤、规范路径去重与重名碰撞诊断，仅将可见 Skill 摘要以 XML 放入基础提示，选中 `/skill:name` 时按需读取（并复检项目工作区边界）与展开，`/template` 使用 bash 风格引号解析和单次非递归占位符替换，最终由 `ResourceLoader` 发布不可变 `ResourceSnapshot`。 [阶段 4 资源发现](../specs/kmp-pi/04-resources-sdk-extensions.md#资源发现)

## 平台路线

| 宿主 | 首次交付 | 能力范围 |
| --- | --- | --- |
| JVM CLI · Windows、macOS、Linux | 阶段 2–3 | print、JSON、RPC 提示、输入队列、显式压缩、单次超限恢复与重试、新建和切换会话、条目游标查询与分支选择、模型目录与空闲切换、取消、工作区文件工具，获准时运行当前平台的 shell，导入 Pi JSONL v3 文本会话并从同一工作区恢复 |
| JVM SDK / RPC | 阶段 3–4 | 同一会话树、运行与工具事件，SDK 提供类型安全入口 |
| Compose Desktop / 交互 CLI | 阶段 5 | 会话、停止、差异和工具确认 |
| Android / iOS | 阶段 5 | 应用目录及显式选择的工作区、模型和会话，能力由各平台宿主声明 |

阶段 0 提供 Gradle Wrapper、Kotlin 插件和版本目录。阶段 1 起按职责新增模块。Android、iOS 与 Compose 构建配置随阶段 5 的新客户端加入。

每阶段的文件改动、测试命令和验收条件见 [分阶段实现文档](../specs/kmp-pi/README.md)。
