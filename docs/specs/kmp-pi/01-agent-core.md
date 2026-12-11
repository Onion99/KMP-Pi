# 阶段 1 · Agent 内核

Kotlin 公共 Agent 循环已实现。以脚本化 provider 和内存工具验证从输入到最终回答的全链路。上游依据是固定检出中的 `pi/packages/agent/src/agent-loop.ts`、`agent.ts`、`types.ts` 和 `pi/packages/ai/src/types.ts`。

## 模块和公共契约

1. `settings.gradle.kts` 注册 `:pi-ai` 和 `:pi-agent-core`，复用版本目录中的协程、序列化与测试依赖。公共实现位于 `commonMain`，测试位于 `commonTest`，两模块配置 `jvm()`。
2. `:pi-ai` 的 `pi.ai` 包定义 `ModelId`、`ModelRequest`、`ModelEvent`、`Message`、`ContentBlock` 和 `StopReason`。消息角色为 system、user、assistant 和 tool result。内容块覆盖文本、思考和工具调用。`Usage` 和各用量字段可缺省，区分未知值与零。提供 Kotlin 序列化契约供边界适配器使用。
3. `:pi-agent-core` 的 `pi.agent.core` 包定义 `AgentRunner`、`AgentState`、`AgentEvent` 和 `ToolRegistry`。宿主构造 runner 时提供协程作用域、provider、模型、工具注册表和可选时钟，并可传入 system 消息及已有上下文。

```kotlin
fun interface ModelProvider {
    fun stream(request: ModelRequest): Flow<ModelEvent>
}

interface AgentTool {
    val definition: ToolDefinition
    fun validate(arguments: JsonObject): String?
    suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult
}
```

每次收集 provider 流对应一次逻辑模型请求。适配器提供带索引的文本和思考增量，同一索引的内容类型固定。内核在收到第一个 `ModelEvent.Finished` 时捕获其中的 assistant 消息，再结束收集并等待流清理和 provider 子协程退出。清理期间的取消或异常不替换已收到的正文、停止原因、用量与工具调用，回复仍经过正常调用校验。`ModelFailure` 区分 provider 报告的错误、流异常、缺失终止及无效响应。未收到终止回复时沿用流错误及取消规则；失败或取消的最终消息没有内容时，内核按内容索引合并已收到的文本和思考增量并提交到会话。

`:pi-ai` 的 `JsonObject.hasValidJsonLiterals()` 和 `JsonElement.hasValidJsonLiterals()` 校验标准 JSON 标量字面量，供 HTTP 参数、会话日志与导入边界复用。后者也接受数组和原始标量，工具结果的 `details` 可采用这些合法 JSON 形态。带引号的文本与非法裸值严格区分。`:pi-ai` 同时提供 `isContextOverflowErrorMessage`、`ModelFailure.isContextOverflow()` 与 `Message.Assistant.isRecoverableLength(contextWindow, maxOutputTokens)`，用于识别服务端上下文超限错误文言（排除限流/节流报错），以及零输出上下文耗尽（prompt 用量达到窗口 99%）或输出量严格低于 `maxOutputTokens` 的可恢复长度停止。

工具调用包含稳定的 ID、名称与已解析的 `JsonObject`。`Stop`、`ToolUse` 和 `Length` 回复中的调用 ID 必须非空且唯一，名称必须非空。`Error` 和 `Aborted` 回复保留原终止原因与已有内容，仅生成消息和运行收尾事件。适配器可通过 `argumentsError` 指示解析失败。工具注册表按注册顺序提供模型可见定义并拒绝重名。工具的 `validate` 按自身定义校验参数，返回 `null` 表示通过，返回诊断文本生成 `INVALID_ARGUMENTS` 结果。`ToolContext.reportProgress` 用于发布当前调用的进度。`Message.ToolResult.durationMs` 记录 `AgentTool.execute` 从进入到返回或抛出时由单调时钟测得的整毫秒数。未执行的调用和旧序列化记录允许该字段缺省。

## 运行顺序

1. `prompt` 接收输入并返回 `Accepted`，其 `AgentRun` 带有运行 ID、事件流和 `awaitResult()`。同一 runner 的并发普通 prompt 返回 `Busy`，宿主作用域关闭时返回 `ScopeClosed`。`steer` 和 `followUp` 按运行 ID 排队，返回输入是否受理。
2. 内核构造包含已提交消息和工具定义的模型请求。每个 turn 发布 `MessageStarted`、`MessageUpdated`、`MessageEnded`，以最终 assistant 消息作为提交版本。
3. `Stop` 或 `ToolUse` 的工具批次按声明顺序串行执行，对照上游的 `sequential` 模式。无效参数、未知工具、执行异常和工具自身的协程超时生成带原调用 ID 的错误结果。后续工具可继续执行。每个 `ToolStarted` 对应一个 `ToolEnded`，期间可发布多次进度。
4. 工具结果进入下一轮上下文。当前 turn 完成后先取 steering。在无需继续处理工具结果、steering 已耗尽时取 follow-up。两队列分别支持 `ONE_AT_A_TIME` 和 `ALL` 模式，默认各取一条，均保持 FIFO。
5. `RunResult.reason` 区分完成、取消、模型错误、长度停止、达到 turn 上限和内核异常。默认上限为 32，在仍需发起下一次模型请求时生效。长度停止结束本次运行，并为本轮保留的工具调用生成 `TRUNCATED_ARGUMENTS` 结果。`RunResult.pendingInputs` 交还未消费的输入。

取消传播到活动模型流和工具协程。`abortAndJoin(runId)` 等待匹配的活动运行收尾，包括子协程退出。针对已结束的运行，可返回匹配的最近一次结果。模型仍在流式输出时，assistant 以 `Aborted` 收尾。已接收的终止回复在流清理及子协程退出后保留其停止原因、内容和用量，清理期间的取消不将其替换成草稿。已接纳的执行批次保留完成的工具结果，剩余调用逐一补齐 `CANCELLED` 结果。每次受理的运行恰好发布一次 `RunEnded`，结束后的 `awaitResult()` 可重复读取。

`snapshot()` 由同一协调器读取，返回已提交的会话消息、活动运行、队列、模型增量及当前工具进度。`activeRunId()` 在同一状态锁内读取活动运行 ID。`prompt` 按递增序号回放最近事件，容量 `eventReplay` 默认为 128。缓冲满时淘汰旧事件，保留末尾的 `RunEnded`。消费者发现序号缺口时，可以当前快照为基准处理更大的序号。模型和工具进度只有在其运行与对应处理仍活动时才发布。

`promptWithOrderedEvents(message, pendingEventLimit = 64)` 供需要完整顺序的宿主使用。受理后应立即启动单一收集者，按连续序号收到从 `RunStarted` 到 `RunEnded` 的全部事件。未交付事件达到阈值时，进度更新、工具启动和轮次推进在锁外等待。初始输入、已接收的终止回复、已完成的工具结果和取消收尾可原子提交到队尾。取消收尾关闭流，状态快照和取消独立于消费速度。收集者提前退出会取消尚未结束的运行。

两个提示入口均提供 `AgentRunJournal` 重载，用于按写入顺序保存已接纳的用户消息、assistant 回复、取消时的草稿和工具执行路径产生的结果。内核在状态锁外等待回调。输入保存后发起模型请求，意图保存后接纳工具批次，每个结果保存后推进运行。实时消息和工具事件可以先于对应写入，`RunEnded` 在写入完成或失败后发布。回调失败以 `InternalError` 结束运行。`AgentRunJournal` 的默认 `started(runId)` 在首条消息前调用，`finished(result)` 在队列冻结和消息保存、工具实时收尾后调用，仍在状态锁外等待。开始或消息回调失败跳过终止钩子；终止回调失败仍发布唯一 `RunEnded`。终止提交期间保持忙碌，晚到队列拒绝，取消不改写已冻结原因。 [持久终止契约](03-sessions-context-rpc.md#运行终止记录)取消、截断或内核故障时合成的工具结果用于当前运行的事件和内存消息。 [会话运行时](03-sessions-context-rpc.md#会话运行时)

`replaceIdleMessages(messages)` 允许会话宿主在两次运行之间同步已持久化的模型历史，沿用运行 ID 序列和最近的运行结果。内核在状态锁内替换消息，活动运行期间以 `IllegalStateException` 拒绝替换。`continueRun`、`continueRunWithOrderedEvents`（均含 `AgentRunJournal` 与 `PendingInputs` 重载）用于在空闲且存在非 system 历史时续跑，不重复插入用户消息；若队列非空则消费首批 steering（或末尾为 assistant 时的 follow-up）并将剩余输入并入新运行。`AgentSession` 在摘要、分支选择和超限恢复重试路径上复用这两个入口。 [摘要生成与提交](03-sessions-context-rpc.md#摘要生成与提交) · [运行时分支选择](03-sessions-context-rpc.md#运行时分支选择) · [超限恢复与单次重试](03-sessions-context-rpc.md#超限恢复与单次重试)

## 验收

```sh
./gradlew :pi-ai:jvmTest :pi-agent-core:jvmTest
```

- 脚本化流覆盖直接回答、多工具同名不同 ID、工具错误后继续生成及错误终止。核对事件顺序和第二次模型请求里的结果 ID。
- 用固定时钟验证 steering 在当前工具批次之后进入，follow-up 在待处理工作耗尽后进入。覆盖两种队列模式和重复提交时的 Busy。
- 在模型流、工具执行和阻塞事件消费者三个位置验证取消。运行能够进入空闲，取消后的调用方可取回排队消息。
- 对照 `pi/packages/agent/test/agent-loop.test.ts` 提取对应行为夹具。公共模块的测试只使用合成模型输出。

2026-12-02 在 Windows JDK 21 运行 `.\gradlew.bat --offline :pi-ai:jvmTest :pi-agent-core:jvmTest`，两个模块共 17 项测试通过。夹具覆盖消息序列化、工具 ID 回灌、截断停止、两种队列模式、工具协程收尾，以及事件缓冲溢出后的快照恢复。`.\gradlew.bat --offline clean build projects` 通过，项目清单包含两个新模块。

2026-12-02 双向审查后，`:pi-ai` 的 2 项与 `:pi-agent-core` 的 17 项 JVM 测试全部通过。回归验证取消、流异常和缺失终止时保留已有增量，验证 `Stop` 携带工具调用、`ToolUse` 缺失工具调用拒绝（同时保留已有增量）以及工具自身超时后批次可继续。 [全量回归命令](02-provider-tools-cli.md#双向审查回归)

2026-12-03 在 Windows 11 Corretto 17 的全量回归中，`:pi-ai` 的 2 项与 `:pi-agent-core` 的 18 项 JVM 测试通过。新增用例验证 provider 报告 `Error` 或 `Aborted` 时，即使回复带有不完整的调用块，也保留原终止原因与消息，工具执行事件仅对应已接受的批次。 [本轮回归](02-provider-tools-cli.md#2026-12-03-双向审查回归)

2026-12-03 的 JSONL 切片在 Corretto 17 和 JBR 11 上各通过 `:pi-agent-core` 的 21 项 JVM 测试。新增用例覆盖慢收集者的连续序号、队列达到阈值时的取消收尾与唯一收集者提前退出。 [全量回归命令](02-provider-tools-cli.md#jvm-cli-jsonl-切片)

2026-12-03 第 `006` 轮回归覆盖终止回复已到达而事件队列仍满时的取消、已接纳调用的结果配对、实际执行与跳过的耗时字段，以及旧工具结果的序列化兼容性。 [全量回归命令](02-provider-tools-cli.md#第-006-轮双向审查)

2026-12-03 第 `009` 轮用 `:pi-runtime` 验证有序事件、日志写入等待、写入故障及取消收尾，并重跑 `:pi-agent-core` 回归。 [本轮验收](03-sessions-context-rpc.md#第-009-轮验收)

2026-12-05 增加 provider 终止回复后的流清理异常、清理期间取消和子协程回收回归。取消后保留首个回复及用量，已接纳调用只生成取消结果；运行时回归验证模型切换后的工具意图同步、会话收尾及重新打开后的未知结果回灌。 [本轮双向审查](03-sessions-context-rpc.md#2026-12-05-终止回复清理边界验收)

2026-12-11 第 `034`–`036` 轮交付并复核 `:pi-ai` 上下文超限识别（`ContextOverflow.kt`，含服务端报错排除限流、零输出 99% 窗口统计补齐 `cacheWriteTokens` 与可恢复 `Length` 判定）及 `:pi-agent-core` 空闲替换和续跑入口（`replaceIdleMessages`、`continueRun`、`continueRunWithOrderedEvents`）；`:pi-ai` 5 项、`:pi-agent-core` 28 项 JVM 测试在 JDK 21 与 JBR 11 下全部通过。 [超限恢复验收](03-sessions-context-rpc.md#2026-12-11-第-036-轮全仓双向审查与同步)
