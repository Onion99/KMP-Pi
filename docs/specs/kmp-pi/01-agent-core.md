# 阶段 1 · Agent 内核

完成 Kotlin 公共 Agent 循环。以脚本化 provider 和内存工具验证从输入到最终回答的全链路。上游依据是 `pi/packages/agent/src/agent-loop.ts`、`agent.ts`、`types.ts` 和 `packages/ai/src/types.ts`。

## 模块和公共契约

1. 在 `settings.gradle.kts` 注册 `:pi-ai`、`:pi-agent-core`，在版本目录复用协程、序列化与测试依赖。公共实现位于 `commonMain`，测试放在 `commonTest`，首阶段以 `jvm()` 编译和运行测试。
2. 在 `:pi-ai` 定义 `ModelId`、`ModelRequest`、`ModelEvent`、`Message`、`ContentBlock` 和 `StopReason`。消息角色为 system、user、assistant 和 tool result。内容块首批覆盖文本、可选思考块和工具调用。用量可缺省，区分未知值与零。
3. 在 `:pi-agent-core` 定义 `AgentRunner`、`AgentState`、`AgentEvent`、`ToolRegistry` 和有序的 steering / follow-up 队列。通过构造参数注入 provider、工具和时钟，使事件夹具可重复。

```kotlin
interface ModelProvider {
    fun stream(request: ModelRequest): Flow<ModelEvent>
}

interface AgentTool {
    val definition: ToolDefinition
    suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult
}
```

每次收集 provider 流对应一个模型请求。适配器提供有序的文本和思考增量，以及一次完整的终止事件。终止事件携带最终 assistant 消息及停止原因。流异常和缺失终止都映射为类型错误。工具调用包含稳定的 ID、名称与已解析的 `JsonObject`，结果以相同 ID 关联。

## 运行顺序

1. 接收输入并返回运行 ID。每个 `AgentRunner` 同时持有一个运行。活动期间的普通 prompt 返回 Busy，显式 steering / follow-up 才进入队列。
2. 按模型请求投影现有消息和可用工具。创建 turn，收集输出并发布 `MessageStarted`、`MessageUpdated`、`MessageEnded`。最终消息作为当前 turn 的提交版本。
3. 同轮工具按模型声明顺序执行，对照上游的 `sequential` 模式。只有完整终止消息可以开始执行，截断参数、未知工具和验证失败生成带调用 ID 的错误结果。每次开始的工具处理都有一个终止事件，进度事件可以有多次。
4. 将工具结果加入上下文。当前 turn 完成后先取 steering，工具和 steering 耗尽时再取 follow-up。提供 `one-at-a-time` 和 `all` 两种队列模式，每种队列内保持 FIFO。
5. 遇到用户取消、模型错误、长度停止或宿主设置的最大 turn 数时返回对应原因。长度停止时若带有未完成工具调用，生成错误结果以保留调用上下文。停止或取消时，未消费队列交还宿主恢复输入。

取消传播到活动模型流与工具协程，`abortAndJoin` 等待当前运行收尾。状态快照由同一个运行协调器更新，`RunEnded` 对每次受理的运行恰好发出一次。终止原因和完整消息进入快照，取消入口独立于事件消费者的背压。慢消费者可从快照恢复，被取消或已结束运行的迟到增量按运行 ID 丢弃。

## 验收

```sh
./gradlew :pi-ai:jvmTest :pi-agent-core:jvmTest
```

- 脚本化流覆盖直接回答、多工具同名不同 ID、工具错误后继续生成及错误终止。核对事件顺序和第二次模型请求里的结果 ID。
- 用固定时钟验证 steering 在当前工具批次之后进入，follow-up 在待处理工作耗尽后进入。覆盖两种队列模式和重复提交时的 Busy。
- 在模型流、工具执行和阻塞事件消费者三个位置验证取消。运行能够进入空闲，取消后的调用方可取回排队消息。
- 对照 `pi/packages/agent/test/agent-loop.test.ts` 提取对应行为夹具。公共模块的测试只使用合成模型输出。
