# 阶段 1 · Agent 内核

Kotlin 公共 Agent 循环已实现。以脚本化 provider 和内存工具验证从输入到最终回答的全链路。上游依据是固定检出中的 `pi/packages/agent/src/agent-loop.ts`、`agent.ts`、`types.ts` 和 `pi/packages/ai/src/types.ts`。

## 模块和公共契约

1. `settings.gradle.kts` 注册 `:pi-ai` 和 `:pi-agent-core`，复用版本目录中的协程、序列化与测试依赖。公共实现位于 `commonMain`，测试位于 `commonTest`，两模块配置 `jvm()`。
2. `:pi-ai` 的 `pi.ai` 包定义 `ModelId`、`ModelRequest`、`ModelEvent`、`Message`、`ContentBlock` 和 `StopReason`。消息角色为 system、user、assistant 和 tool result。内容块覆盖文本、思考和工具调用。`Usage` 和各用量字段可缺省，区分未知值与零。提供 Kotlin 序列化契约供边界适配器使用。
3. `:pi-agent-core` 的 `pi.agent.core` 包定义 `AgentRunner`、`AgentState`、`AgentEvent` 和 `ToolRegistry`。宿主构造 runner 时提供协程作用域、provider、模型、工具注册表和可选时钟，并可传入 system 消息及已有上下文。

```kotlin
interface ModelProvider {
    fun stream(request: ModelRequest): Flow<ModelEvent>
}

interface AgentTool {
    val definition: ToolDefinition
    fun validate(arguments: JsonObject): String?
    suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult
}
```

每次收集 provider 流对应一个模型请求。适配器提供带内容索引的文本和思考增量，并发送 `ModelEvent.Finished`。内核收集到第一个终止事件时，以其中的完整 assistant 消息和停止原因结束收集。`ModelFailure` 区分 provider 报告的错误、流异常、缺失终止及无效响应。

工具调用包含稳定的 ID、名称与已解析的 `JsonObject`。同一回复中的调用 ID 必须唯一。适配器可通过 `argumentsError` 指示解析失败。工具注册表按注册顺序提供模型可见定义并拒绝重名。工具的 `validate` 按自身定义校验参数，返回 `null` 表示通过，返回诊断文本生成 `INVALID_ARGUMENTS` 结果。`ToolContext.reportProgress` 用于发布当前调用的进度。

## 运行顺序

1. `prompt` 接收输入并返回 `Accepted`，其 `AgentRun` 带有运行 ID、事件流和 `awaitResult()`。同一 runner 的并发普通 prompt 返回 `Busy`，宿主作用域关闭时返回 `ScopeClosed`。`steer` 和 `followUp` 按运行 ID 排队，返回输入是否受理。
2. 内核构造包含已提交消息和工具定义的模型请求。每个 turn 发布 `MessageStarted`、`MessageUpdated`、`MessageEnded`，以最终 assistant 消息作为提交版本。
3. 同轮工具按声明顺序执行，对照上游的 `sequential` 模式。工具执行始于完整终止消息，截断或无效参数、未知工具和执行异常生成带原调用 ID 的错误结果。每个 `ToolStarted` 对应一个 `ToolEnded`，期间可发布多次进度。
4. 工具结果进入下一轮上下文。当前 turn 完成后先取 steering。在无需继续处理工具结果、steering 已耗尽时取 follow-up。两队列分别支持 `ONE_AT_A_TIME` 和 `ALL` 模式，默认各取一条，均保持 FIFO。
5. `RunResult.reason` 区分完成、取消、模型错误、长度停止和达到 turn 上限。默认上限为 32，在仍需发起下一次模型请求时生效。长度停止结束本次运行，并为本轮保留的工具调用生成截断错误。`RunResult.pendingInputs` 交还未消费的输入。

取消传播到活动模型流和工具协程。`abortAndJoin(runId)` 等待目标运行的收尾，包括子协程退出。正在流式输出的 assistant 以 `Aborted` 收尾，已提交的工具调用逐一补齐结果。每次受理的运行恰好发布一次 `RunEnded`，结束后的 `awaitResult()` 可重复读取。

`snapshot()` 由同一协调器读取，返回已提交的会话消息、活动运行、队列、模型增量及当前工具进度。每个运行按递增序号回放最近事件，容量 `eventReplay` 默认为 128。缓冲满时淘汰旧事件，保留末尾的 `RunEnded`。消费者发现序号缺口时，可以当前快照为基准处理更大的序号。事件消费速度独立于运行取消。模型和工具进度只有在其运行与对应处理仍活动时才发布。

## 验收

```sh
./gradlew :pi-ai:jvmTest :pi-agent-core:jvmTest
```

- 脚本化流覆盖直接回答、多工具同名不同 ID、工具错误后继续生成及错误终止。核对事件顺序和第二次模型请求里的结果 ID。
- 用固定时钟验证 steering 在当前工具批次之后进入，follow-up 在待处理工作耗尽后进入。覆盖两种队列模式和重复提交时的 Busy。
- 在模型流、工具执行和阻塞事件消费者三个位置验证取消。运行能够进入空闲，取消后的调用方可取回排队消息。
- 对照 `pi/packages/agent/test/agent-loop.test.ts` 提取对应行为夹具。公共模块的测试只使用合成模型输出。

2026-12-02 在 Windows JDK 21 运行 `.\gradlew.bat --offline :pi-ai:jvmTest :pi-agent-core:jvmTest`，两个模块共 17 项测试通过。夹具覆盖消息序列化、工具 ID 回灌、截断停止、两种队列模式、工具协程收尾，以及事件缓冲溢出后的快照恢复。`.\gradlew.bat --offline clean build projects` 通过，项目清单包含两个新模块。
