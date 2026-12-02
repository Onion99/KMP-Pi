# Kotlin Multiplatform Pi Agent 架构蓝图

> 2026-12-02。阶段 0–1 已完成。阶段 2 已交付 HTTP provider 与只读 `read` 工作区工具，写入/进程工具与 JVM CLI 待实现。阶段 3–6 为后续设计。

KMP Pi Agent 首先交付可在本地项目中运行的 JVM CLI。它流式请求模型，执行获准的工具，并把结果交回模型。随后加入历史会话恢复，并将 Kotlin 公共模块接入 SDK、Compose Desktop、Android 和 iOS。

## 上游基线

工作区的 `pi/` 是独立 Git 检出，设计和兼容性夹具以 `cb4589849c018d39d096ebe8b1ccf61a90579f7c` 为基线。上游采用 MIT 许可证，若移植其代码或测试，随相应内容保留版权和许可声明。 [Pi 源码基线](https://github.com/earendil-works/pi/tree/cb4589849c018d39d096ebe8b1ccf61a90579f7c)

| TypeScript 入口 | 行为参照 | Kotlin 落点 |
| --- | --- | --- |
| `packages/ai/src/types.ts`、`api/openai-completions.ts` | 公共消息、流式事件、停止原因、用量和工具参数 | 阶段 1 的 `:pi-ai`，阶段 2 的 `:pi-provider-http` |
| `packages/agent/src/agent-loop.ts`、`agent.ts` | Agent turn、上下文转换、工具反馈、steering、follow-up 和取消 | 阶段 1 的 `:pi-agent-core` |
| `packages/coding-agent/src/core/tools/`、`src/modes/` | 代码工作区工具、print、JSON、RPC、交互模式 | 阶段 2 的 `:pi-tools`、`:pi-cli`，阶段 3 的 RPC，阶段 5 的交互终端 |
| `packages/coding-agent/src/core/session-manager.ts`、`core/compaction/`、`packages/durable/src/session/` | 会话树、恢复、主动分支及上下文压缩 | 阶段 3 的 `:pi-session` 和 `:pi-runtime` |
| `packages/coding-agent/src/core/sdk.ts`、`resource-loader.ts`、`extensions/`、`mcp-servers.ts` | SDK、项目资源发现、生命周期钩子与外部工具 | 阶段 4 的 `:pi-resources`、`:pi-runtime` SDK 和接入适配器 |
| `packages/tui/`、`packages/coding-agent/src/modes/interactive/` | 消息、工具进度、输入队列及分支导航 | 阶段 5 的 JVM 交互模式和 Compose 客户端 |

首轮兼容范围是 tool-calling、会话语义、可移植文本资源和明确定义的 JSON/RPC 子集。TypeScript 扩展、npm 包、codemode、tool search、上游应用及全量 provider 目录进入后续需求评估，每项能力以独立的兼容性用例确认。

## 模块与依赖

```mermaid
flowchart TD
    CLI["pi-cli · JVM CLI / RPC"] --> Runtime["pi-runtime · AgentSession / Kotlin SDK"]
    UI["pi-app · Desktop / Android / iOS"] --> Runtime
    Runtime --> Core["pi-agent-core · Run / Turn / 工具契约"]
    Runtime --> Session["pi-session · 会话树 / JSONL / 压缩"]
    Runtime --> Resources["pi-resources · 设置 / 上下文 / Skill"]
    Session --> Core
    Tools["pi-tools · 工作区工具 / 权限策略"] --> Core
    Core --> AI["pi-ai · 统一消息 / ModelProvider"]
    HTTP["pi-provider-http · Ktor"] --> AI
```

箭头指向编译依赖。各宿主装配 provider 和工具实现并传入运行时。阶段 2 的 CLI 直接装配内核，阶段 3 迁入 `AgentSession`。各模块随阶段引入。

| 层 | 责任 |
| --- | --- |
| `:pi-ai` | 定义角色、内容块、`ModelRequest`、`ModelEvent`、停止原因和 provider 接口。provider 私有字段由适配器保管。 |
| `:pi-agent-core` | 串行协调一个会话的运行、消息队列和工具调用。公共代码使用 Kotlin、协程和序列化。 |
| `:pi-session`、`:pi-runtime` | 前者记录会话树并构造模型上下文，后者编排会话、核心运行、模型切换、压缩和宿主事件。 |
| `:pi-tools`、`:pi-resources` | 前者执行工具并检查宿主能力，后者解析资源、计算覆盖顺序并记录来源。 |
| `:pi-provider-http` | 在 `commonMain` 用 Ktor 将 `:pi-ai` 的模型请求与 Chat Completions SSE 互相映射。宿主创建 HTTP 客户端并注入端点、模型配置和凭据。CIO 由 JVM 回环测试装配。 |
| 宿主 | CLI 管理进程和标准流，Compose 管理界面和平台生命周期。在宿主进入点组装运行时。 |

## 从输入到结果

1. 宿主提交 `prompt`，运行时选择一个活跃分支并生成运行 ID。根据分支历史、设置、工具规格和模型能力构造请求。
2. 内核消费 provider 流。文本和思考增量用于界面反馈，最终 assistant 消息确定本轮的正文、工具调用、用量和停止原因。
3. 以 `toolCallId` 关联调用和结果。在工具参数验证、宿主策略与必要确认之后执行工具。完成的工具结果进入会话并参加下一轮模型调用。
4. 内核在当前工具批次结束后取 steering，在原运行即将结束时取 follow-up。取消由运行拥有的协程作用域传播到 HTTP、文件操作或子进程。
5. `RunEnded` 表示一次内核运行结束。阶段 3 起，运行时在重试、压缩和队列均已结束后发布 `SessionSettled`。CLI、RPC 和 Compose 消费同一语义。

## 数据和兼容性

- 阶段 1 的 `AgentRunner` 以协程互斥锁协调同一会话的输入、工具结果和运行结束。宿主持有按运行 ID 读取的事件流和最终结果，也可通过 `snapshot()` 获取已提交消息和活动进度。事件流保留有界回放窗口，取消和状态收尾独立于消费速度。 [阶段 1 公共契约](../specs/kmp-pi/01-agent-core.md)
- 工具参数用 `JsonObject` 表示，工具结果包含有序内容和可选的结构化详情。工具规格、能力声明和执行器来自同一个注册表。
- 界面消费只读状态和增量事件。JSONL 日志记录已提交的消息、分支和工具意图及结果，界面可从快照恢复。工具重放只读取既有结果。
- KMP 会话文件使用单独版本序列。Pi JSONL v3 导入与 JSON/RPC 投影固定在协议适配层，兼容范围由上游夹具定义。
- 阶段 2 的 HTTP 切片支持文本和函数工具调用。`OpenAiChatCompletionsProvider` 收齐显式停止原因、工具参数和可用的用量后提交最终消息。可恢复错误的重试仅发生在可见输出、工具片段和停止原因出现前。阶段 5 在桌面及移动宿主中复用该适配器，宿主按模型能力开放输入与工具并提供凭据。 [阶段 2 HTTP provider](../specs/kmp-pi/02-provider-tools-cli.md#http-provider)
- 项目信任、工作区路径和工具权限由宿主赋予。项目文档、模型输出和工具结果都作为普通输入处理。

## 平台路线

| 宿主 | 首次交付 | 能力范围 |
| --- | --- | --- |
| JVM CLI · Windows、macOS、Linux | 阶段 2 | print、JSON、工作区文件工具，获准时运行当前平台的 shell |
| JVM SDK / RPC | 阶段 3–4 | 同一会话树、运行与工具事件，SDK 提供类型安全入口 |
| Compose Desktop / 交互 CLI | 阶段 5 | 会话、停止、差异和工具确认 |
| Android / iOS | 阶段 5 | 应用目录及显式选择的工作区、模型和会话，能力由各平台宿主声明 |

阶段 0 提供 Gradle Wrapper、Kotlin 插件和版本目录。阶段 1 起按职责新增模块。Android、iOS 与 Compose 构建配置随阶段 5 的新客户端加入。

每阶段的文件改动、测试命令和验收条件见 [分阶段实现文档](../specs/kmp-pi/README.md)。
