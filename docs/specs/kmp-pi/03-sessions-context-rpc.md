# 阶段 3 · 会话树、上下文与 RPC

阶段 3 已交付 `:pi-session` 的运行终止记录与恢复诊断、JSONL 日志、活跃分支投影、上下文规划、摘要恢复和 Pi JSONL v3 文本、system 段落补丁、自定义消息、分支摘要及压缩导入，以及 `:pi-runtime` 的可恢复 `AgentSession`、显式压缩、提示前自动压缩、空闲模型与分支切换和会话收尾事件。上下文文本编辑与显式模型选择的日志保存、导入及分支投影已通过公共、JVM 与 CLI 发行包回归。JVM CLI 可创建、导入与恢复会话，以明确的模型窗口启用自动压缩，并通过 RPC 接纳提示、向当前运行排入输入、显式压缩、新建和切换会话、切换宿主预配置的模型、查询状态和取消。持久 RPC 可按游标查询全部原始条目，在空闲时选择会话内节点或新根。会话树与运行顺序参考固定上游的 `session-format.md`、`session-manager.ts` 和 `agent-session.ts`，压缩与 RPC 参考其 `compaction.md`、`json.md` 和 `rpc-commands.md`。 [上游基线](../../designs/kmp-pi-architecture.md#上游基线)

## 会话日志

宿主通过 `JvmSessionStorage(path)` 指定已存在目录中的会话文件。`SessionLog.create` 写入 header，`SessionLog.header` 提供不可变的会话元数据。公共层定义 JSONL 记录和恢复逻辑，使用 UTF-8 和 LF 提交记录，读取时兼容 CRLF。每行的 `type` 指定记录类型。 [JVM CLI 会话路径](#jvm-cli-持久会话)

| 记录 | 最小字段与语义 |
| --- | --- |
| `header` | `schemaVersion=1`、非空白 `sessionId` 与 `workspaceId`、`createdAtMs`。只出现在首行。 |
| `entry` | `seq`、唯一且非空白的 `id`、`parentId`、`timestampMs`、`kind`、`payload`。`parentId` 必须等于写入前的活跃 leaf。追加成功后将新条目设为活跃 leaf。 |
| `set_leaf` | `seq`、`leafId`。选择已有条目或用 `null` 清空活跃 leaf。清空后下一条 entry 以 `null` 为 parent，形成新根。 |

新会话的 `SessionPosition` 为 `seq=0`、`leafId=null`。每次追加 entry 或 `set_leaf` 共用一个连续递增的 64 位序号，时间字段为 Unix 毫秒。`kind=message` 的 `payload` 复用 `:pi-ai` 的 `Message`，包括早期日志中的 `Message.ToolResult` 及其可选 `durationMs`。`SessionLog.snapshot` 返回 header、位置、追加顺序的全部条目，以及从根到活跃节点的只读分支。`SessionLog.activeLeaf()` 在同一状态锁内读取已提交的活跃条目，空分支返回 `null`。消息中的列表和结构化 JSON 与调用方集合隔离。

`append` 和 `setLeaf` 校验调用方传入的序号与活跃 leaf，提交后返回新的 `SessionPosition`。JVM 存储在同目录保留 `<文件名>.lock`，创建、打开、修复和追加均在该文件的独占锁下进行。宿主通过该存储维护追加式日志，写端在锁内校验文件长度，识别其他句柄的追加和半写记录。竞争或过期位置返回 `SessionLogException.Code.CONFLICT`，文件发生变化后通过 `open` 获取当前位置。文件同步成功后才发布状态。写入进入提交区后完成同步与状态发布，取消仍沿调用协程传播。若 I/O 故障使提交结果未知，重新打开文件以完整记录为准。

`SessionLog.open` 按完整 LF 记录恢复。header 和完整记录均有效时，在同一锁内删除未以 LF 结束的尾行，并以 `Ready.discardedTailBytes` 报告字节数。完整行的 UTF-8、JSON 或树约束失效，或 header 缺失、半写时，返回 `Corrupt`，带行号、原因和可读取的有效前缀。未知较高 schema 返回 `UnsupportedVersion`。这两种诊断均保留原数据文件。`SessionStorage` 可注入测试或平台实现。

原生日志和 Pi 导入、HTTP 工具参数共用 `:pi-ai` 的标准 JSON 字面量校验。工具参数和结构化详情中的非法裸值在序列化之前以 `INVALID_RECORD` 拒绝，日志位置和文件字节保持不变。恢复完整行时先校验原始 JSON 树，再解码记录，避免把非法裸值转成字符串；发现坏记录后保留有效前缀及全部原文件字节，包括后续半写尾行。合法的布尔、null、数字和带引号文本均可用于任意深度的对象、数组或标量详情。

宿主可向 `SessionLog.open(storage, expectedWorkspaceId)` 传入预期的工作区标识。恢复在文件锁内读取有效 header 后比较标识，发现不一致时返回 `WorkspaceMismatch`，并保留原始日志字节。

### 工具意图与结果

工具批次使用 schema 1 的两种 entry kind。当前读端可打开已有 schema 1 日志并追加新记录。较早的读端遇到未知 kind 时返回 `Corrupt` 与有效前缀，并保留原文件。

| `kind` | 数据与提交接口 |
| --- | --- |
| `tool_intent` | `SessionLog.appendToolIntent(expected, id, timestampMs, assistant)` 以 `Message.Assistant` 为 `payload`，一次写入完整回复和调用批次。支持 `Stop` 和 `ToolUse`，要求至少一个调用，每个调用有非空白名称及批次内唯一的非空白 ID。 |
| `tool_result` | `SessionLog.appendToolResult(expected, id, timestampMs, intentId, result)` 以 `Message.ToolResult` 为 `payload`，`intentId` 指向当前分支上的意图条目。用 `toolCallId` 与工具名称匹配尚未提交结果的调用，保存原始内容、错误、详情和可选耗时。 |

系统消息、system checkpoint 与模型变更记录可穿插在工具批次中。下一个用户、assistant 消息、分支摘要或自定义消息结束当前批次。每个调用在同一分支的批次内接纳一个结果，`setLeaf` 从所选路径恢复待确认调用。同一调用 ID 可在不同意图中复用。写入或恢复会校验这些关联，普通 `message` 的工具结果用于早期消息批次。

`AgentSession` 在工具批次开始前同步意图，在后续工具或模型请求开始前同步已产生的结果。恢复投影读取已提交的结果和未确认调用，后续工具执行由新模型回复中的调用触发。 [会话运行时](#会话运行时)

### 运行终止记录

新运行的首条普通 user 消息使用 `runStart: RunStartMetadata(runId)` 标记，仍为 `kind=message`。`SessionLog.appendRunStart(expected, id, timestampMs, message, runId)` 同步消息及标记后才允许模型或工具工作。`runId` 为正整数，仅在当前内核递增；重新挂接可以从 1 开始。首条消息的稳定条目 ID 是跨进程关联键。后续 steering 与 follow-up 成为 turn 时按普通消息提交。提示前摘要尚未接纳的提示被取消时，不创建运行标记。

`SessionLog.appendRunEnd(expected, id, timestampMs, termination)` 追加 schema 1 的 `kind=run_end` 条目。其 `payload=Message.User("")` 仅满足既有必填结构，`runEnd: RunEndMetadata` 保存以下字段：

| 字段 | 契约 |
| --- | --- |
| `startEntryId` | 同一活跃父链上的最近运行开始条目，且该路径尚无对应终止记录。选择到开始之后、终止之前时，该路径重新呈现终态未知。 |
| `outcome` | JSON 值为 `completed`、`cancelled`、`length`、`turn_limit`、`model_error` 或 `internal_error`，对应内核六种停止原因。 |
| `turns` | 正整数，保存冻结的 `RunResult.turns`。 |
| `modelFailure` / `internalError` | 前者仅在模型错误时必填，复用 `ModelFailure`；后者仅在内核异常时必填，保存诊断文本。其他原因不得携带这两个字段。 |
| `pendingSteering` / `pendingFollowUp` | 各自保持 FIFO 的 `List<Message.User>`，默认空列表。保存终止时未消费的队列文本，列表与调用方集合隔离。 |

`runStart` 只允许附着在普通 user 消息，`runEnd` 只允许出现在终止条目。缺失元数据、非法引用、重复终止、非正计数或不匹配的失败字段以 `INVALID_RECORD` 拒绝。完整坏记录保留源文件和有效前缀，半写终止行沿既有截尾规则修复。无标记的旧 schema 1 和 Pi 导入消息继续投影，不推断历史运行状态。新增字段和 kind 使较早严格读端报告 `Corrupt` 并保留原文件。

`SessionProjection.runDiagnostics` 从完整活跃父链读取，返回 `SessionRunDiagnostic(startEntryId, runId, endEntryId, termination)`。没有完整终止记录时后两项为 null，表示 `OUTCOME_UNKNOWN`，不能据此断言模型失败或进程崩溃；活动运行提交终止前也呈现此状态。完成且队列为空的运行不进入诊断；其他停止原因及仍有待处理输入的完成记录均保留。压缩和上下文编辑不隐藏诊断，兄弟分支及空根只报告所选路径。不写诊断确认记录，每次恢复或重新选择均可再次报告同一历史诊断。

终止记录不贡献模型消息、真实用户 turn、token 或摘要输入，不使 provider 用量失效，也不结束工具批次。恢复仍用真实落盘结果及 `OUTCOME_UNKNOWN` 补齐缺失工具结果，运行终止原因不能证明工具副作用是否完成。`get_entries` 可查询终止记录及开始元数据；开始消息仍可按上下文编辑规则替换或省略模型文本。

`AgentRunJournal.started(runId)` 初始化首条消息标记，`finished(result)` 保存终止元数据。两个钩子均在内核状态锁外调用，默认实现为空以保留原有 SAM 回调。收尾时冻结队列，补齐待保存的回复、已完成结果和取消草稿，再生成实时工具收尾，最后在不可取消区同步终止记录。`RunEnded`、`awaitResult()`、`SessionSettled` 和 `abortAndJoin` 等待该提交完成或报告失败；期间保持忙碌并拒绝晚到队列。终态冻结后的取消不改写原因，冻结前的取消继续按内核契约产生 `Cancelled`。

开始或消息写入失败时跳过终止钩子；终止写入失败仍发布唯一 `InternalError` 收尾并设置 `persistenceFailure`，后续修改必须重开日志。完整记录已经追加、但存储随后报错时，实时收尾仍报错，重新打开后以完整记录为准。若没有完整终止记录，保持终态未知，不补写猜测的取消或失败。

终止记录只在收尾时保存未消费队列。强制结束进程而没有完整终止记录时，已接纳但尚未成为 turn 的队列文本可能丢失，无法从日志推断数量或正文。恢复、分支选择与新提示均不自动重放持久队列，也不重新执行工具。宿主读取诊断后决定如何交还或重新提交文本。 [CLI 恢复字段](#jvm-cli-持久会话)

### 压缩记录

Schema 1 的 `kind=compaction` 沿用 `entry` 的序号、条目 ID、父节点和时间戳。`payload` 以 `Message.User` 保存非空白摘要原文。`CompactionMetadata` 的 `source` 缺省为 `native`；现有原生日志按相同语义恢复，原生编码继续省略新增字段。包含新增来源及快照字段的导入记录使早期严格读端返回 `Corrupt` 与有效前缀，原文件保留。

| 来源 | 元数据与切点约束 |
| --- | --- |
| `native` | `firstKeptEntryId` 为活跃分支上首个保留用户 turn，`tokensBefore` 为正整数，`summaryModel` 记录实际摘要模型的非空白 `provider` 和 `id`，`systemPrompt` 须缺省。 |
| `pi_v3` | JVM 导入器写入。`firstKeptEntryId` 可为任何已导入祖先或压缩自身；自引用表示不保留压缩前的对话。`tokensBefore` 为非负 64 位整数，`summaryModel` 为未知（缺省或 null），可选 `systemPrompt: Message.System` 保存源完整快照，缺省与空文本均清除之前的 system。 |

`SessionLog.appendCompaction(plan, id, timestampMs, summary, summaryModel)` 以 `ContextPlan.position` 核验序号及 leaf，在文件同步后将摘要条目设为新 leaf。该接口始终写入原生来源，写入和重放要求切点保留当前活跃分支的用户 turn，并至少省略一个之前可见的完整 turn。原生多次压缩沿分支向前推进切点。两种来源的摘要条目均可穿插在工具意图和结果之间，关联仍使用原意图 ID。完整坏记录返回 `Corrupt` 与有效前缀，半写摘要沿用日志截尾恢复。

### 分支摘要

Schema 1 的 `kind=branch_summary` 以 `Message.User` 保存非空白摘要原文，`branchSummary: BranchSummaryMetadata` 保存非空白 `fromId`。该元数据仅允许出现在分支摘要上，且不得携带意图或压缩元数据。较早读端遇到新增 kind 或字段时返回 `Corrupt` 与有效前缀，并保留原文件。

- `parentId` 决定分支归属，`fromId` 只标记离开的路径，不参与父链、system 继承、工具关联或节点存在性校验。它可以是 `root`，也可以指向单分支导出文件未包含的节点。摘要继承父链 system 状态，之后的段落补丁继续作用于该状态。
- 模型投影把正文包裹为上游 `messages.ts` 的分支摘要用户文本：`The following is a summary of a branch that this conversation came back from:`、空行、`<summary>` 换行、原文和 `</summary>`。来源 ID、扩展详情、`fromHook` 与摘要生成用量不进入模型消息。
- 分支摘要关闭此前工具批次，缺失结果以 `OUTCOME_UNKNOWN` 回灌并报告。摘要之后不能为此前意图提交结果，切换回摘要之前的意图分支仍可接纳其结果。与 `compaction` 和 `system_checkpoint` 穿插工具批次的语义不同。
- 规划计量包裹后的消息，但不将摘要认作用户 turn。后续原生压缩可以总结分支摘要，切点仍须保留真实用户 turn 并省略此前的完整 turn。Pi 压缩切点可直接指向分支摘要；元数据切点也可向其映射。

### 自定义消息

Schema 1 的 `kind=custom_message` 以 `Message.User` 保存文本，`customMessage: CustomMessageMetadata` 保存非空白 `customType`、必填布尔 `display` 和可选 JSON `details`。元数据只能出现在该 kind，不能同时携带意图、压缩或分支摘要元数据。较早读端遇到新增 kind 或字段时返回 `Corrupt` 与有效前缀，并保留原文件。

- `display` 只控制上游界面展示，`true` 与 `false` 的正文均按 user 角色进入模型历史，没有额外包裹文本。类型、展示标记及详情保存在日志中，不发给模型；详情复用标准 JSON 字面量校验，支持对象、数组、标量和显式 null。
- JVM 导入支持字符串或纯文本块数组，块间以 LF 连接，沿用当前文本适配层的映射。空字符串、空数组、缺省或 null 正文均保留为空 user 消息，与上游 `sessionEntryToContextMessages` 的空数组回退一致。非法标量、对象、非文本块或混合图像数组拒绝整个导入，不静默丢弃内容。
- 自定义消息继承父链 system 状态，之后的段落补丁继续应用，兄弟分支相互隔离。无论正文和展示标记为何，均结束此前工具批次；未落盘结果以 `OUTCOME_UNKNOWN` 回灌并报告。该边界之后的结果不能关联旧意图，选择原意图分支后可继续提交结果。
- 正文参与 token 计量和后续摘要输入，但不构成真实用户 turn。原生切点必须保留普通用户消息，且至少省略一个当前投影中可见的真实 turn；规划、写入和重放复用同一投影。Pi 压缩可以直接保留自定义消息，元数据切点可向其映射，已被 Pi 摘要省略的旧 turn 不能用于放宽下一次原生压缩校验。

### 上下文编辑

Schema 1 的 `kind=context_edit` 用 `payload: Message.User` 保存替换文本，用 `contextEdit: ContextEditMetadata(targetId, omit=false)` 保存目标与省略标记。`SessionLog.appendContextEdit(expected, id, timestampMs, targetId, replacement: String?)` 追加编辑，null 表示省略，空字符串表示保留空文本消息。省略的 payload 必须为空；元数据只允许出现在该 kind，不得与意图、摘要或自定义消息元数据混用。较早严格读端遇到新增 kind 返回 `Corrupt` 和有效前缀，原文件保留。

- 目标须是当前父链上的先前 `message`（user、assistant 或 tool result）、`tool_intent`、`tool_result` 或 `custom_message`。拒绝不存在的目标、兄弟分支、system、摘要、编辑和仅映射到祖先的源元数据。编辑不改变原条目、不授予工具权限、不触发历史工具执行，沿用位置校验、同步提交及取消边界。已挂接运行时由宿主独占日志；外部修改后重新挂接。
- 先选择最近压缩的保留范围，再按目标应用该范围内的最后一次编辑。编辑本身没有模型消息和用户 turn；其目标已经被切点省略时，编辑不能恢复该目标。压缩后追加的编辑可以修改压缩前保留的目标。切换分支后重新选取编辑，无编辑的旧分支投影原文。
- 文本替换只改变原消息内容，保留角色、停止原因、用量、工具结果 ID、名称、错误、详情和耗时，以及自定义消息的元数据。assistant 和工具结果转换成单个 Text 块；省略 assistant 调用或替换成无调用文本后，孤立工具结果被过滤。省略已有结果而保留调用时，模型历史合成 `OUTCOME_UNKNOWN`，但宿主恢复清单仍按实际落盘结果判断。
- 编辑不结束原始工具意图，之后仍可提交该批次结果；父链恢复同样跳过编辑条目。恢复诊断从完整、未编辑的原始分支推导：省略未确认的调用仍需报告，已经落盘的结果不会被误报为未确认。该规则与用于模型请求的工具配对分开执行。
- 省略的 user、assistant 或自定义消息仍保留原工具批次的分隔边界，先闭合此前可见调用，再过滤后续孤立结果。旧 `kind=message` 的工具结果没有意图 ID，因此不能先删除省略目标再按调用 ID 配对，否则两个批次复用同一 ID 时会把后一个批次的结果回灌给前一个调用。省略目标不产生独立模型消息、用户 turn 或 token；`context_edit` 编辑条目本身仍不结束原始工具意图。该配对约束是 KMP 对旧日志的恢复策略。
- 省略首个有效工具结果后，该调用在模型历史中仍使用 `OUTCOME_UNKNOWN`，后续旧日志中的重复结果不能被提升为有效结果。省略错名或其他原本无效的结果不会占用调用，之后原本有效的结果仍可回灌。恢复诊断始终按原始结果判断，不因模型省略而报告已确认调用。
- 上下文计量、摘要输入及原生切点校验复用编辑后的可见投影；省略的真实用户消息不计作 turn。当前分支最近编辑之前的 provider 用量失效，只有同时晚于编辑、system 边界及压缩的用量可以复用。
- Pi v3 `context_edit` 必须携带非空白 `targetId` 和 `replacement`。null 为省略，对象必须带字符串或纯文本块数组 `content`，空字符串及空数组保留为空文本。文本块以 LF 合并，这是 KMP 文本适配层的规范化，与上游保留原块结构有差异。图像、思考、工具调用块、非法标量、缺失 content 或 replacement 拒绝导入，报告源路径和物理行号，保留源文件且不发布目标。编辑继承父链 system 状态，可作为 Pi 压缩的保留切点。

### System checkpoint

Schema 1 新增 `kind=system_checkpoint`，`payload` 必须是 `Message.System`。`SessionLog.appendSystemCheckpoint(expected, id, timestampMs, message)` 保存完整 system 提示，替换当前分支上此前的全部 system 消息和 checkpoint。空文本表示清空此前的 system 指令。较早读端遇到该 kind 会返回 `Corrupt` 与有效前缀，并保留原文件。

- 投影只将活跃分支上最近 checkpoint 的非空文本放在模型历史首部；后续普通 system 消息保持原有追加和工具批次延后语义。原始快照保留所有记录，切换 leaf 后重新选取该分支的 checkpoint。没有 checkpoint 的旧日志保持既有行为。
- checkpoint 不结束工具批次，恢复父链时仍可为原意图追加结果。上下文规划只计入实际投影的 system 文本，checkpoint 前的 provider 用量不再用于新前缀。原生压缩前后均保留当前 checkpoint，未确认调用仍由完整活跃分支推导。
- checkpoint 复用日志的位置校验、同步提交和取消边界：提交前取消不写入；进入写入区后完成提交并发布状态。完整坏记录保留有效前缀和文件字节，半写尾行可截尾恢复。

### 模型变更记录

Schema 1 的 `kind=model_change` 以 `modelChange: ModelId(provider, id)` 保存显式模型选择。`SessionLog.appendModelChange(expected, id, timestampMs, model)` 复用日志的位置校验、同步提交和取消边界。`provider` 和模型 `id` 必须非空白。为满足 schema 1 的必填消息结构，`payload` 须为 `Message.User("")`，且不得携带意图、摘要、编辑或其他种类的元数据。较早严格读端遇到新 kind 或字段返回 `Corrupt` 与有效前缀，保留原文件。

- `SessionProjection.lastModelChange: ModelId?` 从完整活跃父链读取最后一条显式选择；没有记录时返回 null。它不受压缩保留范围、system 快照或上下文文本编辑影响。选择旧分支恢复该分支的选择，新根不继承其他根或兄弟分支的模型。摘要生成使用的模型不改变该字段。
- 元数据与空 payload 不产生模型消息、用户 turn、token 或后续摘要输入。记录不结束工具批次，原生 `tool_result` 与旧 `message` 结果均可在其后确认原调用；重新打开及 `setLeaf` 同样保持关联。它不能作为上下文编辑目标或原生用户 turn 切点；Pi 压缩可以直接保留该记录，切点前的孤立工具结果仍被过滤。
- 最近模型变更之前的 provider 用量失效，重复选择相同 ID 也保守回退估算；只有同时晚于该记录、压缩、system 边界及编辑的回复用量可以复用。宿主提供的 `usageAfter` 仍须保证实际请求配置一致。
- JVM 导入将源 `provider`、`modelId` 映射为 `ModelId`，保留源 ID、父链和时间，并沿父链继承 system 状态。字段缺失、空白或非字符串报告物理源行号，不发布目标且保留原文件。原先把该类型映射到祖先的导入结果仍可读取，重新导入源文件才会获得新记录。
- 当前字段只表示最后一次显式选择，不从 assistant 推断实际响应模型。固定上游的 `buildSessionContext().model` 还可被后续 assistant 的模型来源覆盖，两者含义不同。`AgentSession.attach`、CLI `--model` 和 RPC `get_state.model` 使用宿主配置的 provider 与模型；导入元数据不会切换端点或凭据。Kotlin 宿主可在挂接后显式调用 `setModel`，RPC 客户端可选择启动时预配置的模型。 [运行时模型切换](#运行时模型切换) · [RPC 模型切换](#rpc-模型切换)

### 运行时模型切换

`AgentSession.setModel(model: ModelId, provider: ModelProvider, automaticCompactionBudget: ContextBudget? = null, overflowRecovery: Boolean = false, maxOutputTokens: Int? = automaticCompactionBudget?.reservedOutputTokens?.takeIf { it > 0 }): SessionPosition` 仅在会话空闲时接受选择。宿主负责构造已有授权和凭据的 provider，并提供新模型的实际预算、是否启用单次超限恢复及其输出上限。挂接和切换均要求模型的 provider 与 ID 非空白且为有效 Unicode，且仅允许在提供 `automaticCompactionBudget` 时启用 `overflowRecovery`（若提供 `maxOutputTokens` 须位于 `1..budget.contextWindow`）；非法字段或不一致策略以 `IllegalArgumentException` 拒绝，不写入日志或设置持久化故障。该切片不执行模型发现、鉴权探测、全局默认值保存或 provider 资源关闭。

- 先以当前日志位置同步追加 `model_change`，再以一个不可变配置发布 provider、模型、预算、超限恢复开关与输出上限，并返回已提交位置。`AgentSession.model`、`automaticCompactionBudget` 和 `overflowRecoveryEnabled` 提供当前只读值；写入完成前仍可读到原值。重复选择同一 ID 仍写入记录，使此前用量失效，也允许宿主替换相同 ID 所用的 provider。省略或传 null 预算会关闭自动压缩，并须保持 `overflowRecovery = false`，避免沿用旧模型的窗口；显式 `compact(budget)` 仍可使用调用方预算。
- 活动模型请求、工具执行、恢复压缩阶段、队列推进及取消或正常收尾的日志写入期间，`setModel` 以 `IllegalStateException` 拒绝。显式摘要、提示前自动摘要和另一项模型或分支切换期间同样拒绝，原配置、队列和日志不变。切换提交期间，三种提示入口、分支选择和上下文规划以 `IllegalStateException` 拒绝，`compact` 返回 `CompactionResult.Busy`；读取模型属性和内核状态不等待文件同步。切换不生成运行或会话收尾事件，不重置消息、最近运行或运行 ID 序列。
- 普通请求由运行时的 provider 边界从同一配置快照选择实际 provider 和 `ModelRequest.model`，继续使用当前分支投影及同一授权工具。默认显式摘要在接纳锁内捕获 provider 和模型；`compact` 的两个可选覆盖参数现在接受 null，表示采用该快照。自动摘要与其后的提示共用已选配置及新预算。独立摘要模型不写入模型选择记录。
- 提交前检查调用方和挂接作用域取消，不写入记录；进入写入区后，即使调用方或挂接作用域取消，仍完成同步及配置发布。调用方取消仍沿原协程传播，宿主重新读取属性和日志即可确认已提交结果。挂接作用域关闭后不接纳新请求。模型选择不改变原 provider 的资源归属，宿主在请求收尾后管理其生命周期。
- 冲突、I/O 或结果未知的写入以 `SessionLogException` 报告，运行时保留旧请求配置，并将 `persistenceFailure` 用于拒绝之后的提示、压缩和模型切换。重新打开日志后以完整记录确认结果；记录已落盘但存储仍返回错误时，也必须重新挂接。模型选择使旧用量回退估算，新配置产生的回复用量可重新使用。
- 重新挂接仍显式使用宿主传入的 provider、模型和预算，`lastModelChange` 只供宿主决策，不授予访问其他端点的权限。RPC `set_model` 复用此接口，CLI 负责预配置的模型目录和 provider 生命周期。固定上游 `setModel` 的鉴权和全局设置由其模型运行时管理；KMP 将这些职责保留在宿主边界。 [RPC 模型切换](#rpc-模型切换)

### 运行时分支选择

`AgentSession.setLeaf(leafId: String?): SessionPosition` 仅在空闲时选择日志中的已有条目。`leafId=null` 选择空分支，下一条用户消息形成新根；非空目标包含所选条目本身，可为祖先、兄弟分支或元数据节点。宿主继续独占日志句柄，已挂接时通过运行时入口选择分支。

- 先检查运行时位置与日志快照一致，再验证目标存在，随后以当前序号和 leaf 同步追加 `set_leaf`。同步成功后清除运行时工具意图指针，按目标父链刷新内核消息并返回已提交位置。原始条目不改写或删除，重复选择当前 leaf 也提交一条选择记录。未知目标以 `IllegalArgumentException` 拒绝，日志、消息和 `persistenceFailure` 不变。
- `agentState().messages` 更新为所选分支的模型投影，`project()` 返回该分支的消息、未确认调用与 `lastModelChange`。system checkpoint、最近摘要及上下文编辑均重新按父链选择。缺失工具结果以 `OUTCOME_UNKNOWN` 闭合，恢复清单仍覆盖完整原始分支。历史调用不执行，后续工具执行由新模型回复触发。
- 选择保留当前宿主 provider、实际模型、自动压缩预算、授权工具、最近运行结果和递增运行 ID。所选分支的模型元数据只用于宿主决策，不自动恢复配置。每次成功选择后，provider 用量的复用基线前移至该 `set_leaf` 位置，包括重复选择；否则旧分支可能绕过其他路径上的模型变更，误用旧 provider 的用量。之后产生的新回复可重新计量。后续显式和自动压缩按所选分支规划。
- 活动模型请求、工具、队列推进、取消或正常日志收尾、显式及自动压缩和模型或分支切换期间，以 `IllegalStateException` 拒绝选择。模型或分支提交期间，三种提示入口、另一项选择和 `planContext` 同样拒绝，`compact` 返回 `Busy`。规划在接纳锁内读取用量基线及日志位置，避免跨选择读取不匹配的前缀；快照和投影仍可读取已提交状态。
- 提交前检查调用方和挂接作用域取消；进入写入区后，即使其中之一取消，仍完成日志同步和内核消息刷新。调用方取消沿原协程传播，重新读取快照确认结果。挂接作用域关闭后不接纳新运行。选择本身不生成运行或会话收尾事件。
- 内存位置过期、其他句柄追加、I/O 或提交结果未知均以 `SessionLogException` 报告并设置 `persistenceFailure`，后续提示、压缩、模型与分支选择通过同一异常拒绝。运行时保留原内核消息；即使选择已到达存储，仍须重新打开日志并挂接，以完整记录确认活跃分支。

固定上游 `SessionManager.branch` 与 `resetLeaf` 提供对应的指针操作。KMP 额外同步选择记录和运行时投影。此接口直接选择日志节点；上游 `AgentSession.navigateTree` 还有用户消息移到父节点并返回编辑文本、离开分支摘要和模型恢复等宿主策略，留待独立切片。持久 RPC 通过 `set_leaf` 复用此接口。 [RPC 条目与分支](#rpc-条目与分支选择)

### Pi JSONL v3 导入

`pi.session.importPiSessionV3(source: Path, target: Path, workspaceId: String)` 位于 `:pi-session` 的 `jvmMain`。CLI 通过独立的 `--import-session <源文件> --new-session <目标文件> [--cwd <目录>]` 调用。两个路径均接受绝对路径或相对于规范 `--cwd` 的路径。源路径的末段必须是常规文件。目标目录须已存在并支持硬链接。CLI 使用 `--cwd` 的真实路径绑定新日志，并在成功时将目标路径写入 stdout。导入在本地完成。之后可用 `--session` 或 RPC `switch_session` 继续。 [JVM CLI 持久会话](#jvm-cli-持久会话) · [RPC 切换会话](#rpc-切换会话)

- 首行须为 `type=session`、`version=3` 的 Pi 会话头。新日志保留会话 ID 和创建时间，以宿主提供的 `workspaceId` 绑定迁移后的工作区。正文以 UTF-8 读取，接受 LF、CRLF、空白行及缺少结尾 LF 的完整末行。会话头与条目的 ISO 8601 时间转换为 Unix 毫秒。源 `cwd` 和分叉来源保存在原文件中。
- 支持 system、user、assistant 和 toolResult 的文本记录。用户和 system 的文本块按 LF 连接。system 正文沿父链以空行累积，`sections` 按名称替换，`null` 删除，空字符串保留名称但不渲染。替换保持原有段落顺序，删除后重新加入的名称排到末尾；全部正文在段落之前渲染，非空片段间用空行。每次有效更新将完整文本写为 `system_checkpoint`，支持没有前导 system 的晚到补丁和清空全部段落。空正文且无段落变化的工具声明仍映射到最近已导入祖先。保留 assistant 文本、可读思考、工具参数与 token 用量，以及工具结果的文本、详情和错误标记。宿主选择下一次请求的模型、推理配置和工具。
- 条目 ID 必须唯一，父节点须在文件中先出现。消息及 `model_change` 沿原父链写入，`set_leaf` 恢复分支和多个根。`label`、`session_info`、`custom`、`usage`、`thinking_level_change` 及空的工具声明 system 消息映射到最近的已导入祖先。按上游重开规则，以源文件最后一条树记录对应的路径确定目标活跃分支。源文件中的工具声明只用于原记录，导入时不会授予工作区工具权限。
- 含调用的 `stop` 和 `toolUse` 回复写为 `tool_intent`，对应 `tool_result` 以活跃分支的意图 ID、调用 ID 和名称关联。每个调用在该分支接纳一个结果。缺少结果时由标准恢复投影报告 `OUTCOME_UNKNOWN`。导入和挂接只读取历史，工具调用随新模型回复产生。
- 工具结果的可选 `durationMs` 保留为非负 64 位整毫秒数，保留 `0` 与缺省的区别。负数、小数、字符串、null 或超出范围的值报告源文件与行号，目标文件不发布。该元数据保存在日志中，模型请求仍只发送调用 ID 与结果正文。
- `compaction` 保存非空白 `summary`、必填的非负整数 `tokensBefore`，并标注 `source=pi_v3`。源格式没有可靠的摘要模型字段，导入不使用最后一次对话模型或宿主模型填补 `summaryModel`。源摘要的用量、扩展详情与 `fromHook` 保留在原日志中，不用作对话请求用量。
- 必填的 `firstKeptEntryId` 须为源父链上的条目或压缩自身。源祖先可为 user、assistant、toolResult、system 或元数据，且允许保留第一条消息。元数据切点映射到该保留范围内的首个已导入条目；若范围没有可导入条目，映射为压缩自身，避免错误保留其前驱。自引用省略全部旧对话。工具结果仅与可见调用配对，切点前的孤立结果不进入模型历史；恢复诊断仍从完整活跃分支读取未确认调用。
- 可选的 `systemMessage` 须为 system 角色的文本消息，正文与 `sections` 以全新状态解析，保存合并后的 `systemPrompt`；快照中没有的旧段落不会继承。缺省或显式空快照清除此前的 system，保留区内压缩前的 system 消息也不回放。后续段落补丁从该快照继续，兄弟分支保留自己的状态。快照内的工具声明不改变宿主授权。
- `branch_summary` 的非空白 `summary` 与必填非空白字符串 `fromId` 写入独立摘要条目，按父链保留分支与 system 状态。源摘要生成用量、扩展详情和 `fromHook` 保留在原文件。 [分支摘要](#分支摘要)
- `custom_message` 保存文本、非空白 `customType`、布尔 `display` 和可选 JSON 详情。隐藏的正文仍进入模型历史，空正文保留边界；自定义消息不计作真实用户 turn。 [自定义消息](#自定义消息)
- `context_edit` 支持文本替换与 null 省略，按源父链验证目标和恢复编辑范围。 [上下文编辑](#上下文编辑)
- 图像、非文本上下文替换、命名空间工具调用、含工具调用的 `length` 回复，以及未知记录、角色和停止原因暂不支持。仅保留文本适配层可用的内容，provider 签名、成本和嵌套模型工作统计保留在原日志中。段落名称与补丁保留在原文件，KMP 日志保存合并后的完整提示。
- 格式、树或工具关联错误通过 `PiSessionImportException` 报告源路径、从 1 开始的物理行号和原因。完成解析和校验后，同步目标目录内的暂存文件，再以新文件名一次发布。竞争创建时只允许一个导入发布，已有文件和源文件字节均保留。CLI 对格式或路径错误返回 `2`，对文件访问或发布 I/O 错误返回 `1`。

### 后续日志切片

模型变更记录已纳入公共日志与 JVM 导入，运行时及 RPC 已支持空闲切换，运行终止记录已通过公共日志、内核提交、运行时及 CLI 恢复接通；后续推进会话级超限恢复与重试。Pi 上下文文本编辑及重复压缩已纳入公共投影和 JVM 导入回归。非文本编辑另行定义支持范围。 [运行时模型切换](#运行时模型切换) · [RPC 模型切换](#rpc-模型切换) · [模型变更记录](#模型变更记录) · [上下文编辑](#上下文编辑) · [压缩记录](#压缩记录) · [System checkpoint](#system-checkpoint) · [分支摘要](#分支摘要) · [自定义消息](#自定义消息)

## 会话运行时

`:pi-runtime` 在 `commonMain` 提供 `AgentSession.attach(scope, log, provider, model, tools)`，公开依赖 `:pi-agent-core` 和 `:pi-session`。宿主从创建或成功打开的 `SessionLog` 装配会话，保留对协程作用域、provider 和工具授权的所有权，委托 `AgentSession` 写入该日志句柄。挂接读取活跃分支并建立初始消息。宿主可继续提交新提示，历史调用的结果来自恢复投影。

- `prompt` 提供有界回放，`promptWithOrderedEvents` 供单一订阅者连续收集。`promptWithSessionEvents` 在同一接纳路径上提供会话收尾。`steer`、`followUp` 与 `abortAndJoin` 沿用内核的运行 ID 和队列语义。队列消息在进入模型 turn 时提交。`agentState()` 提供实时内核状态，`snapshot()` 提供已持久化的原始日志，`project()` 提供模型历史和未确认调用清单。 [内核契约](01-agent-core.md#运行顺序)
- `AgentRunJournal` 在内核状态锁外同步写入。首次请求前保存用户消息，工具执行前提交工具意图，每次工具执行路径产生的结果在下一项工具或模型请求前提交。普通消息沿用 `message`，工具批次沿用 schema 1 的 `tool_intent` 和 `tool_result`。运行时生成条目 UUID，与日志的预期序号及活跃 leaf 一起提交。
- 每次模型请求使用已提交活跃分支的投影。`SessionLog.project()` 取该分支的只读条目，避免复制其他分支的记录。进程中断后，已提交结果保留，模型历史中的缺失结果以 `OUTCOME_UNKNOWN` 回灌。`project()` 报告完整活跃分支上的未确认调用，包括切点前的批次。恢复阶段只读日志，后续调用由模型的新回复触发。
- 内核收到首个终止回复时捕获其正文、停止原因、用量和调用，等待 provider 流清理及子协程退出。期间的取消或清理异常不替换该回复；取消仍阻止工具执行，`Stop`/`ToolUse` 调用保存为意图，缺失结果在恢复时报告 `OUTCOME_UNKNOWN`。未收到终止回复时保存取消前的草稿。取消、截断或故障时合成的工具收尾消息保留在实时状态和事件中，运行时的请求历史使用日志投影补齐缺失记录。观察事件可先于写入。`RunEnded` 和 `awaitResult()` 在日志提交完成或写入失败后结束。`abortAndJoin` 同样等待 provider 与写入收尾。
- 写入失败时，内核以 `InternalError` 收尾，`persistenceFailure` 保留相应的 `SessionLogException`。运行时在检查活动运行后读取该错误，后续提示、压缩、模型与分支选择通过同一异常拒绝。宿主需重新打开日志并挂接新会话，以完整记录恢复。

### 会话收尾事件

`AgentSession.promptWithSessionEvents(message, pendingEventLimit)` 返回 `SessionPromptResult`。`Accepted` 提供 `SessionRun`，`Busy` 携带当前内核运行 ID，`ScopeClosed` 表示挂接作用域已关闭。`SessionRun.id` 用于队列操作与 `abortAndJoin`。省略 `pendingEventLimit` 时沿用内核的有界回放，传入正整数时在同一流启用单一订阅者的连续交付和背压。

- 每个接纳的提示在 `SessionRun.events` 中依次交付 `SessionEvent.Agent` 包装的内核事件；若启用超限恢复并进入恢复摘要，还在首次与重试之间交付一次 `SessionEvent.Compaction(result, willRetry)`（`SessionRun.recoveryCompaction` 保存同一结果）；最后在终态 `RunEnded` 之后交付唯一一次 `SessionSettled`。此时终止元数据已同步或持久化故障已发布，已冻结终态不因提交期间取消而改变。提示前压缩、恢复压缩以及该运行的模型、工具、队列推进和日志收尾均已结束。`SessionSettled.result` 携带合并后的 `RunResult`，包括终止时仍待处理的队列输入，`aborted` 表示运行以 `Cancelled` 收尾。
- `SessionRun.awaitSettled()` 等待同一终态。有序模式的宿主须及时收集事件，以便推进受背压的运行，收集者提前退出或挂接作用域取消会解除内部背压阻塞并触发 `abortAndJoin`。提示接纳之前的取消与存储故障直接交给提交方处理，只有已接纳的运行产生 `SessionSettled`。
- `AgentSession.isCompacting` 在提示前压缩、显式压缩及恢复压缩阶段为 `true`；`AgentSession.pendingInputCount()` 统一统计活动运行或恢复压缩阶段队列中的待处理输入条数。

## JVM CLI 持久会话

- `--new-session <文件>` 在现有目录创建新日志，文件已存在时拒绝覆盖。`--session <文件>` 恢复同一工作区的现有常规文件。路径为绝对路径或相对于规范的 `--cwd`，恢复时校验最终路径分量。两个参数互斥，均省略时在内存中运行。持久文件使用 KMP schema 1。Pi v3 文件可先转换为同一格式。 [Pi JSONL v3 导入](#pi-jsonl-v3-导入)
- CLI 以规范的工作区路径字符串作为 `workspaceId`。每次调用显式提供 endpoint、model 和工具授权，恢复活跃分支上最近一次压缩的摘要及保留的消息与工具结果。模型历史中的未确认调用以 `OUTCOME_UNKNOWN` 闭合，诊断覆盖完整活跃分支。只有模型在本次运行请求的新调用会进入工具执行。 [工作区授权](02-provider-tools-cli.md#cli)
- `--context-window <数量>` 搭配 `--new-session` 或 `--session` 启用提示前自动压缩和 RPC 显式压缩。窗口必须大于 `--max-output-tokens`，后者用于输出预留，近期对话预算为 20,000 tokens，受实际输入额度和完整 turn 边界约束。省略窗口时可继续使用保存的摘要。搭配 `--overflow-recovery` 时显式启用单次上下文超限恢复与重试；RPC 下若启动参数未提供 `--context-window`，只要 `--rpc-models` 目录至少包含一项带窗口的模型也允许启动，并按当前选中模型切换启用状态。 [提示前自动压缩](#提示前自动压缩) · [超限恢复与单次重试](#超限恢复与单次重试) · [RPC 显式压缩](#rpc-显式压缩)
- print 在 stderr 报告截尾字节数和结果未知的调用数量，以及失败或中止的恢复摘要提示（`Context overflow recovery failed.` / `The summary model aborted context overflow recovery.`）。JSONL 的首条 `session` 记录使用日志的 ID、创建时间与规范工作区路径。若有半写尾行、未确认调用或运行诊断，紧随其后的 `session_recovery` 携带 `discardedTailBytes`、`unconfirmedToolCalls` 和 `runs`。每个调用包含 `assistantEntryId`、`toolCallId`、`toolName` 与 `outcome`，其中 `outcome` 为 `OUTCOME_UNKNOWN`。当只有截尾时，调用数组为空。`runs` 为完整活跃分支的运行诊断数组，每项含 `startEntryId`、局部 `runId`、可 null 的 `endEntryId`、大写 `outcome`（六种已知原因或 `OUTCOME_UNKNOWN`），以及可 null 的 `termination`。`termination` 沿用原始 `RunEndMetadata` JSON，其中原因值为小写，缺省列表和可空字段按 schema 编码省略，队列文本为 user 消息对象；无运行诊断时数组为空。print 以 stderr 报告每项原因与已记录队列数量。恢复记录属于 KMP 扩展。实时工具事件与 `agent_end.messages` 对应各自内核运行。 [JSONL 事件契约](02-provider-tools-cli.md#jsonl-事件契约)
- 单次 JSON 模式在提示获接纳后开始写出，按会话头、可选恢复记录、可选提示前 `session_compaction`、首次运行的内核事件（以 `agent_end` 结束）、可选恢复 `session_compaction`（带 `reason: "overflow"` 与 `willRetry`）、可选重试运行事件，以及最终 `agent_settled` 的顺序输出。`JsonEventProjection` 在每次运行起止清理当次 `messages` 与 `toolResults`，避免首次失败内容混入重试 `agent_end`。print 通过 stderr 报告摘要失败或摘要模型中止。RPC 在启动后或切换成功回执后输出可选恢复记录，每个已接纳的提示独立交付收尾。 [RPC 子集](#rpc-子集)
- 参数冲突、指定的文件缺失、目标已存在、工作区不符、已结束的坏记录或未来 schema 返回 `2`，诊断写 stderr。文件锁冲突和存储 I/O 错误返回 `1`。运行中写入失败时，JSONL 完成本次收尾，随后进程以 `1` 退出并提示重新打开日志。自动摘要提交失败时，CLI 在提示接纳前以 `1` 退出，诊断写 stderr。Ctrl+C 沿用 CLI 的协程取消和标准流清理，持久运行同时等待内核的日志提交收尾。 [CLI 退出码](02-provider-tools-cli.md#cli)

## 上下文构建与压缩

`SessionLog.snapshot` 沿活跃 leaf 的父链提供从根到叶的 `activeBranch`。`SessionProjector.project(snapshot)` 从该路径返回只读 `SessionProjection.messages` 供模型请求使用，以及 `unconfirmedToolCalls` 供宿主定位。投影保留匹配的落盘结果及其顺序，延后批次中的普通 system 消息，直到工具结果全部齐备。最近的完整 system checkpoint 按前述规则放在模型历史首部。

- 遇到下一个用户消息、assistant 消息、分支摘要、自定义消息或分支末尾时，按调用的声明顺序为缺失结果生成 `OUTCOME_UNKNOWN` 工具错误，并以 `UnconfirmedToolCall(assistantEntryId, call)` 标识对应调用。合成结果只存在于投影中。
- 早期 `message` 记录按批次匹配调用 ID 与工具名。模型历史取同一 ID 的首个有效调用及首个匹配结果。孤立、重复结果和 `Aborted`、`Error` 回复仍可从原始快照查看。`Length` 回复缺失的结果投影为 `TRUNCATED_ARGUMENTS`。
- 活跃分支包含摘要时，模型历史按最近 system checkpoint 或 Pi 压缩快照选取首部，在切点处插入标记为 `Summary of earlier conversation` 的用户消息，并从最近一次压缩的 `firstKeptEntryId` 起保留后续消息及工具关联。原生压缩继续保留有效的普通 system 消息，Pi 压缩丢弃其边界前的 system。自引用切点仅保留摘要与压缩之后的消息。切换 leaf 重新按其父链选取摘要。原始快照保留全部条目，未确认调用清单沿完整活跃分支推导。
- 保留范围可以包含旧的原生或 Pi 压缩条目，Pi 切点也可以直接指向旧压缩条目。只有最近一次摘要贡献模型消息，旧摘要不贡献正文、不结束工具批次，不参与计量及后续摘要输入。切点指向旧摘要而省略原调用时，后续孤立结果仍被过滤；恢复诊断继续读取完整分支。旧条目及其 system 快照保留在原始日志中，选择旧分支后按该分支重新投影。

### 上下文预算与完整 turn 切点

`:pi-session` 在 `commonMain` 提供 `ContextBudget(contextWindow, reservedOutputTokens, keepRecentTokens)` 和 `SessionLog.planContext(budget, tools, usageAfter, requireOverLimit)`（默认 `requireOverLimit = true`）。`:pi-runtime` 的 `AgentSession.planContext(budget)` 使用当前注册表中发给模型的工具定义且默认要求超限。宿主提供实际模型窗口、输出预留及希望保留的近期对话预算。计划包含同一次捕获的 `SessionPosition`、`ContextEstimate` 和可选的 `CompactionCut`，供后续提交核验活跃位置。

- `inputLimit` 为模型窗口减去输出预留，`contextTokens` 严格大于该值时报告超限。模型窗口为正，输出预留可在 0 至模型窗口之间，`keepRecentTokens` 为非负值。显式与提示前压缩在 `requireOverLimit = true` 时仅当 `contextTokens > inputLimit` 且至少有两个完整用户 turn 时生成切点；超限恢复调用传入 `requireOverLimit = false`，只要活跃分支至少有两个完整用户 turn 即选取切点，不依赖本地估算是否已超过 `inputLimit`。
- 优先采用同一模型、工具及稳定投影前缀下最近一条有效 assistant 回复的用量，包括工具意图中的回复。正数 `totalTokens` 优先，缺省或非正时采用输入、输出及独立记录的缓存读写分量之和。输入和输出均已计量且各分量非负、总和为正时，该分量计数可用。计数不可用时继续向前查找。`providerTokens` 报告涵盖该前缀、工具定义和回复的计数，`contextTokens` 还包括投影尾部的估算。
- Schema 1 的回复缺少原请求配置的来源记录。`AgentSession` 以挂接或最近一次成功分支选择的日志位置为界采用之后产生的用量。`SessionLog.planContext` 的 `usageAfter` 可由掌握相同配置和稳定投影前缀的宿主提供。压缩、system checkpoint 和上下文编辑改变请求前缀，模型变更记录使此前请求的配置失效；只有同时晚于最近摘要、system 边界、编辑及模型变更的回复用量可用于估算。缺省时按当前配置估算整个模型历史。
- 保守估算按 ASCII 每三字符向上取整，非 ASCII 按 UTF-8 字节宽度留量，UTF-16 代理对的两个代码单元各自留量。计算消息和工具封装、文本与思考、工具调用 ID、名称、参数和结果正文，以及工具定义的名称、描述和紧凑参数 schema。`toolSchemaTokens` 单独报告当前 schema 的估算，provider 用量已覆盖同一套 schema 时计入一次。工具结果的详情和执行耗时留在日志和事件中。
- `ContextCompactor` 复用活跃分支投影，超限且至少有两个用户 turn 时提供切点。一个 turn 从普通用户消息开始，覆盖下一条普通用户消息前的助手回复、工具批次和注入上下文；各类摘要与自定义消息都不计作新的用户 turn。原生写入与重放按同一可见投影校验 turn。始终保留最新 turn，并在扣除 system 消息及工具定义后的输入额度内，按 `keepRecentTokens` 向前保留其他完整 turn，至少留一个旧 turn 可供摘要。最新 turn 自身超限时仍完整保留。
- 原生规划的 `firstKeptEntryId` 指向活跃分支上首条保留的用户消息。`messagesToSummarize` 包含当前模型历史在切点前的用户、助手和工具消息，已有摘要随早期内容进入下次摘要请求。切点前的 system 消息按投影顺序移入 `retainedMessages` 的开头。`OUTCOME_UNKNOWN` 等合成反馈随对应调用。计划可直接读取现有 schema 1 日志，选取过程只读。

### 摘要生成与提交

Kotlin 宿主调用 `AgentSession.compact(budget, summaryProvider, summaryModel)`。后两个参数默认复用会话模型配置。运行时使用当前工具定义规划上下文，将选中的历史整理为带角色、工具 ID 和结果类型的文本。摘要请求由固定 system 指令与一条历史文本用户消息构成，工具列表为空。历史文本包括可见回复、工具参数与结果正文，每条工具输出最多取前 2000 个 UTF-16 代码单元，遇到代理对时退到完整字符边界。

- 活动运行或另一次压缩占用会话时返回 `CompactionResult.Busy`。摘要生成和提交期间，普通与有序 prompt 均以 `IllegalStateException` 拒绝此次输入。预算内或缺少可用切点时返回携带计划的 `Skipped`。
- 在独立的结构化收集作用域内捕获首个 `ModelEvent.Finished`，随后停止收集并等待 provider 流清理及子协程退出。等待期间持续占用会话，不能提前写摘要或接纳提示。已收到回复后，清理异常（含 provider 局部抛出的取消）不替换该回复；未收到时，流异常映射为固定脱敏的 `ModelFailure.Stream`，正常结束但无终止为 `MissingTerminal`，取消继续传播。
- 正常 `Stop` 回复以非空白可见文本生成摘要。模型出错、截断、无有效文本或请求调用工具返回 `Failed` 和 `ModelFailure`，清理异常不覆盖这些校验结果。模型终止原因为 `Aborted` 时返回 `CompactionResult.Aborted`。这些结果均沿用原 leaf，宿主可以直接继续提交提示或重试。
- 调用协程或挂接作用域取消会取消摘要收集，等待清理及子协程收尾；即使已收到终止回复，提交区之前仍丢弃可选摘要与未接纳提示。清理异常不绕过写入前的取消检查。进入提交区后完成文件同步和内核消息更新。成功返回携带新位置的 `Applied`，下一次请求沿用压缩后的投影及正常的工具授权。提交发生位置冲突或存储故障时以 `SessionLogException` 报告，宿主重新打开日志恢复。

### 提示前自动压缩

宿主向 `AgentSession.attach` 提供 `automaticCompactionBudget` 时，普通提示、有序提示和会话事件入口都在接纳新提示前检查一次已提交的活跃分支和当前工具定义。超限且存在完整用户 turn 切点时，复用会话模型发送无工具摘要请求。摘要同步提交并刷新投影后，运行时接纳新提示。运行中的 steering 与 follow-up 沿原运行推进。

- 预算内或缺少切点时直接继续。摘要模型失败或返回 `Aborted` 时，只要提交方与挂接作用域仍然有效，提示沿原活跃分支继续。`SessionRun.compaction` 提供 `Applied`、`Skipped`、`Failed` 或 `Aborted`，缺省关闭时为 `null`。
- 自动压缩与其后的提示接纳占用同一个会话。期间其他新提示以 `IllegalStateException` 拒绝，显式压缩返回 `Busy`。当前内核运行结束后，新的提示可再次评估上下文。
- 提示接纳前，提交方可取消提交协程，宿主可关闭挂接作用域。两者都会丢弃该提示并收尾摘要请求。若已进入摘要提交区，继续完成摘要落盘和投影更新。摘要写入冲突或 I/O 失败通过 `SessionLogException` 拒绝新提示，并要求重新打开日志。提示接纳后用运行 ID 取消并收尾。

### 超限恢复与单次重试

宿主通过 `AgentSession.attach(..., automaticCompactionBudget, overflowRecovery = true, maxOutputTokens)`（或 `setModel` 与 CLI `--overflow-recovery`）显式启用会话级上下文超限恢复与单次重试。标准 `prompt` / `promptWithOrderedEvents` 保持单次内核运行；超限恢复仅在具备 `SessionSettled` 协调边界的 `promptWithSessionEvents` 路径生效，并与 `ActiveSessionRun` 独占同一会话。

1. **触发条件**：未收到取消且首次运行产生持久化助手回复后，仅当停止原因为 `ModelError` 且 `ModelFailure.isContextOverflow()` 为真（含无 code 的 provider 超限报错文言，排除限流与节流报错），或停止原因为 `Length` 且 `Message.Assistant.isRecoverableLength(budget.contextWindow, maxOutputTokens)` 为真（零输出时 prompt 计数达到窗口的 99%，或截断输出量严格小于已配置的正整数 `maxOutputTokens`；达到输出上限的常规截断不触发）时，允许进入恢复。
2. **延迟 `run_end` 与队列延续**：首次运行命中恢复条件时，`AgentRunJournal.finished` 冻结并暂存该次失败回复条目 ID 与首次收集到的待处理 `steering`/`followUp` 队列，暂不写入 `run_end`，随后立即进入 `RECOVERY_COMPACTION` 阶段（`isCompacting = true`、`agentState().activeRun == null`）。在此阶段内，客户端针对原 `runId` 发出的 `steer` / `follow_up` / `prompt.streamingBehavior` 仍被接纳并保留在恢复队列，`pendingInputCount()` 同步计入两条队列总数；开启的新运行 `new_session` / `switch_session` / `set_model` / `set_leaf` / `compact` 均按忙碌拒绝。
3. **不重放已执行工具的规划、省略与摘要提交**：运行时以 `requireOverLimit = false` 规划上下文。若当前分支只有一个完整用户 turn（`cut == null`），无法安全分割单 turn，运行时不写入 `context_edit`，发布 `SessionEvent.Compaction(Skipped, willRetry = false)`，冻结所有待处理队列并同步写入首次运行原因的 `run_end`，随后交付 `SessionSettled` 结束本次提示。若存在可分割的早期 turn，先同步追加 `context_edit(..., targetId = failedAssistantEntryId, replacement = null)` 只省略该次失败回复（保留同一提示此前已落盘并完成的 `tool_intent` 与 `tool_result`），刷新内核历史，再以 `requireOverLimit = false` 重新规划并发起无工具摘要请求与同步写入 `compaction`。
4. **单次重试与收尾归属**：每个被接纳的 `SessionRun` 最多重试一次。若摘要提交成功且未取消，将冻结后的恢复队列通过 `AgentRunner.continueRun` / `continueRunWithOrderedEvents` 带入第二次运行（不重复追加首条用户提示，保持同一 `runId`、`runStartId` 与累计 `turns`，重试期间 `agentState().activeRun` 与 RPC `get_state` 同步映射同一 `runId` 并累加 `attempt1Turns`），发送 `SessionEvent.Compaction(Applied, willRetry = true)` 后继续交付第二次 `AgentEvent` 直到由其写入唯一 `run_end` 与 `SessionSettled`。若摘要生成失败（`Failed`）或被取消/中止（`Aborted`），保留已落盘的 `context_edit` 省略记录（不回滚日志），发布 `SessionEvent.Compaction(..., willRetry = false)`，写入最终 `run_end` 交还首次与恢复期间排入的全部待处理队列，并交付 `SessionSettled`。
5. **取消与写入故障边界**：在摘要进入 `NonCancellable` 写入区之前收到 `abortAndJoin` 或挂接作用域取消，取消摘要并停止收集，发送 `Compaction(Aborted, willRetry = false)`，写入 `run_end(CANCELLED)` 与待处理队列并交付 `SessionSettled(aborted = true)`；若摘要已进入写入区且同步提交成功，即使随即收到取消也不启动第二次运行，以 `Compaction(Applied, willRetry = false)` 与 `run_end(CANCELLED)` 收尾；恢复阶段 `context_edit` 或 `compaction` 持久化失败会设置 `persistenceFailure`，以 `InternalError` 写入收尾并要求宿主重开日志。强制终止进程时，完整 `run_end` 缺失仍由完整父链的 `runDiagnostics` 报告 `OUTCOME_UNKNOWN`。

### 后续上下文切片

会话级超限恢复与单次重试、运行终止记录及运行时分支选择均已接通；后续按需补充面向用户编辑的重新生成、离开分支摘要及模型自动选择恢复。 [运行终止记录](#运行终止记录) · [运行时分支选择](#运行时分支选择) · [超限恢复与单次重试](#超限恢复与单次重试) · [事件契约](02-provider-tools-cli.md#jsonl-事件契约) · [RPC 子集](#rpc-子集)

## RPC 子集

用 `--mode rpc --endpoint <URL> --model <ID>` 启动长驻 JVM 进程，通过 stdin 提交提示。模型、凭据、工作区、工具授权和持久会话参数沿用 CLI 约定。同一进程在多次提示间保留对话历史，可用 `--new-session` 或 `--session` 选择持久模式。连接空闲时可用 `new_session` 开启新对话，或用 `switch_session` 恢复已有日志。会话身份通过 `get_state` 获取。启动恢复时如有诊断，stdout 首条记录为 `session_recovery`，随后交付命令响应和运行事件。 [CLI 参数](02-provider-tools-cli.md#cli) · [恢复字段](#jvm-cli-持久会话)

stdin 每个 UTF-8 LF 记录是一个带 `type` 的命令对象，接受 CRLF。字符串中的 U+2028 和 U+2029 属于正文。响应以 `type` 为 `response`，携带 `command`、`success`，并回显可选的字符串 `id`。成功时按命令提供 `data`，失败时提供 `error`。无有效命令类型时以 `parse` 标识失败，未知命令保留其类型及有效的请求 ID。错误请求得到一次响应，连接可继续接收命令。

| 命令 | 当前行为 |
| --- | --- |
| `prompt` | 空闲时开启新运行，先回执 `data.disposition: "started"`，再发出可选的 `session_compaction` 和运行事件（包含超限恢复期间的 `session_compaction` 与续跑事件）。运行中（含恢复摘要阶段）可用 `streamingBehavior: "steer"` 或 `"followUp"` 入队，省略时返回忙碌错误。 |
| `steer` | 在已接纳的活动运行或恢复摘要阶段排入 steering，成功回执 `data.disposition: "queued"`。 |
| `follow_up` | 在已接纳的活动运行或恢复摘要阶段排入 follow-up，成功回执 `data.disposition: "queued"`。 |
| `compact` | 空闲且配置上下文窗口的持久会话可显式压缩。命令完成时通过 `data.status` 报告 `applied` 或 `skipped`，失败时返回 `error`。 [RPC 显式压缩](#rpc-显式压缩) |
| `new_session` | 在空闲连接上创建并启用空会话，成功回执携带 `data.cancelled: false`。持久模式同步创建新日志，并继承当前模型的压缩预算与 `--overflow-recovery` 策略。 [RPC 新建会话](#rpc-新建会话) |
| `switch_session` | 在空闲连接上按 `sessionPath` 打开并挂接同一工作区的现有日志，成功回执携带 `data.cancelled: false`，并继承当前模型的压缩预算与 `--overflow-recovery` 策略。 [RPC 切换会话](#rpc-切换会话) |
| `set_model` | 空闲时按 `provider` 和 `modelId` 选择启动时已配置的模型，返回模型对象。持久会话先同步模型选择，并按新模型是否配置 `contextWindow` 与 `--overflow-recovery` 同步开关自动压缩和超限恢复。 [RPC 模型切换](#rpc-模型切换) |
| `get_available_models` | 返回 `data.models`，包含启动模型和 `--rpc-models` 文件中的模型，顺序固定，可在运行或摘要期间查询。 |
| `get_entries` | 持久会话返回追加顺序的原始 `data.entries` 及同一快照的 `data.leafId`；可选 `since` 仅返回指定条目之后的记录。运行或摘要期间也可查询。 [条目查询](#rpc-条目与分支选择) |
| `set_leaf` | 空闲持久会话选择 `leafId` 指定的已有节点或显式 null 空分支，同步并刷新投影后返回 `data.leafId` 与 `data.seq`，再交付可选恢复诊断。此命令为 KMP 扩展。 [分支选择](#rpc-条目与分支选择) |
| `abort` | 取消待接纳的提示、活动运行、超限恢复摘要或显式压缩，并等待清理。待接纳的 `prompt` 先收到取消错误，活动运行或恢复摘要先交付 `session_compaction`（如进入恢复）与 `agent_settled`，显式压缩先收到其命令响应。随后返回 `abort` 成功响应。会话空闲时直接成功。 |
| `get_state` | 返回 `sessionId`、可选 `sessionFile`，以及 `model` 的 `provider`、`id`、`api`、`maxTokens` 和配置的 `contextWindow`。其中 `isStreaming` 表示内核运行活跃，`isCompacting` 表示提示前检查、恢复压缩或显式压缩尚未完成且当前不在内核流式输出中，`autoCompactionEnabled` 表示已设置压缩预算，`overflowRecoveryEnabled` 表示当前持久化模型同时开启了 `--overflow-recovery` 与压缩窗口。`messageCount` 来自内核快照，`pendingMessageCount` 统计活动运行或恢复压缩阶段两条队列里的待处理输入。活动运行还包含 `runId` 与累计 `turn`。 |

stdout 以 UTF-8 LF 写出全部协议记录，stderr 写诊断。响应可与运行事件交错，客户端以请求 ID 关联响应。内存运行用内核终态，持久运行用 `SessionSettled` 在 `agent_end` 后发送一次 `agent_settled`。接纳后的模型故障由 assistant 消息报告。内核故障或写入失败在收尾记录中携带 `error`。写入失败后可查询状态。继续使用该日志前须重新打开，可在当前连接上发送 `switch_session`，也可用 `--session` 启动新进程。 [事件契约](02-provider-tools-cli.md#jsonl-事件契约)

stdin EOF 丢弃未结束的尾行，按 `abort` 的资源清理顺序收尾，再排空已完成命令的响应和已接纳运行的事件，最后关闭 CIO。独立的 stdout 写线程逐条递交记录。客户端持续读取 stdout 时可获得完整事件，较慢的消费会给命令和事件生产端施加背压。正常关闭返回 `0`，标准流或会话写入故障返回 `1`，启动参数错误返回 `2`。

### RPC 输入队列

`prompt`、`steer` 和 `follow_up` 接受非空白 UTF-8 文本 `message`。携带 `images`、无效的 `streamingBehavior`，或在 `steer` 和 `follow_up` 中使用 `streamingBehavior` 时返回错误。空闲会话中的 `prompt` 可携带任一受支持的 `streamingBehavior`，仍按普通提示启动。直接入队命令在空闲时返回错误。提示接纳前的上下文检查或提示前摘要期间、显式压缩期间以及目标运行已经开始最终收尾时，入队请求返回错误；在超限恢复的 `RECOVERY_COMPACTION` 阶段，队列仍对原运行 ID 开放接纳，随后顺延进入续跑或于中止/失败时在 `agent_settled.pendingInputs` 中交还。

- `steer` 与带 `streamingBehavior: "steer"` 的 `prompt` 使用同一条队列，在当前 turn 的工具批次完成后进入下一次模型请求。`follow_up` 与带 `streamingBehavior: "followUp"` 的 `prompt` 在工具与 steering 均处理完后进入模型请求。两条队列分别按提交顺序每次取一条，均归属同一运行 ID。
- `queued` 回执确认内核接纳，消息可在回执被客户端读取前进入 turn。取出的输入通过该运行的用户消息事件交付，并在下一次模型请求前随普通用户消息同步写入持久日志。
- 运行终止时如仍有待处理输入，`agent_settled.pendingInputs` 以 `steering` 和 `followUp` 两个文本数组按各自队列顺序交还给客户端。该字段是 KMP 的 RPC 扩展，仅在至少一个数组含有消息时出现。已进入 turn 的输入由消息事件及持久日志记录。后续运行由新 `prompt` 接纳的输入和已提交的历史构造。

### RPC 显式压缩

在当前模型已配置上下文窗口的持久连接中发送 `{"id":"compact-1","type":"compact"}`。窗口可来自启动参数 `--context-window` 或选中模型的目录配置。CLI 以当前模型、工具定义和当前模型预算调用 `AgentSession.compact`，由运行时生成无工具摘要请求并提交完整用户 turn 的切点。命令使用固定摘要指令，提供 `customInstructions` 字段会得到参数错误。

- 活动运行、提示接纳或另一次显式压缩占用会话时，`compact` 返回忙碌错误。显式压缩期间可查询状态，`isCompacting` 为 `true`。新提示及入队请求在压缩期间返回错误。
- 摘要同步落盘并刷新内核投影后，回执带 `data.status` 为 `applied`，包含 `summary`、`firstKeptEntryId`、`tokensBefore` 和 `estimatedTokensAfter`。前三项读取已提交条目，压缩后的计数由同一预算估算新投影及当前工具定义。预算内或缺少可用切点时，回执带 `data.status` 为 `skipped`，保留原日志且无需请求模型。
- 摘要模型失败或中止时，通过原命令 ID 返回错误，会话仍可接纳新命令。写入冲突或 I/O 失败时，压缩回执要求重新打开日志，进程在 EOF 后以 `1` 退出。
- `abort` 或 stdin EOF 会取消摘要请求并等待收尾。进入写入区前取消时，压缩回执报告取消并保留原 leaf。进入写入区后的取消仍等待同步和投影更新，以实际提交结果返回 `applied` 或写入错误。显式压缩的终态通过命令响应交付。客户端应保持 stdin 开放至收到响应。 [摘要提交边界](#摘要生成与提交)

### RPC 新建会话

空闲时发送 `{"id":"new-1","type":"new_session"}`。成功响应回显请求 ID，`data.cancelled` 为 `false`。携带上游的 `parentSession` 字段时返回参数错误。新建后的 `get_state` 返回新的 `sessionId`，消息数和待处理输入数均为零。CLI 复用本连接的工作区、模型、授权工具和压缩预算。

- 持久连接在当前日志的目录里排他创建 `<sessionId>.jsonl`，其中 `sessionId` 是新生成的 UUID。CLI 同步写入 schema 1 header 并挂接空日志后才发布新会话。`get_state.sessionFile` 提供该文件的绝对路径，新旧日志均可通过 `--session` 在同一工作区恢复。内存连接创建空的 `AgentRunner`，会话身份通过新 ID 表示。
- 运行、提示接纳或显式压缩仍在进行时返回忙碌错误。空闲时，命令循环等待上一项操作的终态输出，再以输入顺序处理创建和后续命令。收到 stdin EOF 时，已完整分帧的新建命令随其他已读取命令一起完成，响应进入正常排空流程。
- 新日志创建失败时返回 `error`，连接继续使用当前会话。若当前日志已有写入故障，空闲后仍可新建会话并继续对话，该故障仍计入进程退出状态，关闭时返回 `1`。 [会话日志](#会话日志) · [RPC 子集](#rpc-子集)

### RPC 切换会话

空闲时发送 `{"id":"resume-1","type":"switch_session","sessionPath":"review-session.jsonl"}`。`sessionPath` 必须是非空白字符串，接受绝对路径及相对于规范 `--cwd` 的路径。CLI 复用 `--session` 的恢复流程，校验现有常规文件和目标日志的工作区标识，再修复半写尾行。 [JVM CLI 持久会话](#jvm-cli-持久会话)

- 内存和持久连接均可挂接目标日志。运行、提示接纳或显式压缩期间返回忙碌错误。空闲时，命令循环等上一项操作的终态输出后再打开目标，挂接成功后才发布目标会话。下一项命令沿用同一工作区、当前选中的模型、工具授权及该模型的压缩配置。
- 成功响应回显请求 ID，`data.cancelled` 为 `false`。若恢复发现半写尾行或未确认调用，下一条 stdout 记录为 `session_recovery`，随后才交付后续命令的输出。`get_state` 反映目标 `sessionId`、绝对 `sessionFile` 和活跃分支的投影消息数。后续提示按该分支继续，历史未确认调用以 `OUTCOME_UNKNOWN` 回灌。后续 `new_session` 在目标目录创建日志，目标也可由另一进程通过 `--session` 恢复。
- 目标缺失、文件无效、工作区不符、日志损坏、schema 不受支持、锁冲突或 I/O 故障时返回 `error`，连接继续使用当前会话。工作区不符、已有完整坏记录或 schema 不受支持时保留目标日志字节。命令可用相同路径重新打开当前日志。成功重新挂接后可继续写入，连接关闭时仍以 `1` 报告此前发生的会话写入故障。
- stdin EOF 会排空已完整读取的切换命令及其回执和恢复诊断。 [RPC 子集](#rpc-子集)

### RPC 模型切换

启动时 `--model` 及其输出上限、可选窗口构成目录第一项。仅 RPC 模式接受 `--rpc-models <文件>`，路径相对于 `--cwd` 或为绝对路径。CLI 在创建或打开会话前读取 UTF-8 JSON 文件，只读取一次；文件变化在下次启动生效。示例：

```json
[
    {"id": "second-model", "maxOutputTokens": 4096, "contextWindow": 128000},
    {"id": "small-model", "maxOutputTokens": 2048}
]
```

- 文件须为非空数组，每项仅接受非空白且为有效 Unicode 的字符串 `id`、正整数字面量 `maxOutputTokens` 和可选的整数 `contextWindow`。窗口必须大于输出上限；省略窗口表示该模型不启用压缩，不继承前一个模型的窗口。拒绝 null、字符串或小数计数、越界数值、未知字段、与启动模型或其他项重复的 ID。无效路径、UTF-8 或配置返回启动退出码 `2`，不创建会话，不连接模型，诊断不回显配置正文。
- 所有项使用启动时的 `openai` provider、同一 endpoint、`KMP_PI_API_KEY`、HTTP 客户端和工具授权。目录不能声明端点或凭据，RPC 请求也不能覆盖这些设置。窗口与输出上限由宿主给出，不做远程发现或探测。`get_available_models` 返回 `data.models`，每项含 `provider`、`id`、`api: "openai-completions"`、`maxTokens` 及配置时的 `contextWindow`；该对象是 KMP 支持的模型字段子集。端点和凭据不进入响应。
- 空闲时发送 `{"id":"model-1","type":"set_model","provider":"openai","modelId":"second-model"}`。请求仅接受 `id`、`type`、`provider`、`modelId`，后两项必须为非空白有效 Unicode 字符串并匹配目录。成功回执的 `data` 为选中的模型对象，与 `get_state.model` 和目录项一致。
- 运行、工具执行、输入队列推进、提示接纳或显式/自动摘要期间返回忙碌错误。空闲后等待此前的收尾输出，再按命令顺序切换。持久模式调用 `AgentSession.setModel`，同步 `model_change` 后一起发布模型、provider 和预算，再交付回执；相同 ID 的选择也追加记录。内存模式更新同一内核 provider 边界使用的配置，不重建内核，保留消息、队列策略和运行 ID 序列。切换不请求模型，不产生运行或会话收尾事件。
- 后续普通请求、工具回灌、默认显式摘要、提示前摘要与超限恢复均使用当前配置。`get_state` 立即反映模型、压缩开关和 `overflowRecoveryEnabled`。内存会话即使选中带窗口的模型也不启用压缩和超限恢复；之后挂接持久日志才按 `--context-window` / 模型目录窗口和 `--overflow-recovery` 生效。`new_session` 和 `switch_session` 继承当前选择与模型目录，不从目标日志的模型元数据切换配置。独立进程启动仍以新的 `--model` 参数为准。
- 已接纳的同步切换按输入顺序完成；排在它后面的 `abort`、状态查询和 EOF 均等待写入、配置发布及回执，不撤销模型选择。进程关闭取消进入写入区的任务时，日志与配置仍同步完成。文件冲突或 I/O 故障返回重新打开错误并保留旧配置，之后拒绝再次切换；可用 `switch_session` 重新挂接后重试，既有写入故障仍计入最终退出码 `1`。

### RPC 条目与分支选择

两个命令仅用于持久会话。内存连接可先通过 `switch_session` 挂接同一工作区的日志。响应沿用请求 ID 和当前会话身份，命令不能打开其他路径或修改工具授权。

- 发送 `{"id":"entries-1","type":"get_entries"}` 获取追加顺序的全部原始条目，包含压缩切点前的历史、兄弟分支和上下文编辑的原文。条目使用 KMP schema 1 的 `SessionRecord.Entry` JSON，含 `type: "entry"`、`seq`、`id`、`parentId`、`timestampMs`、`kind`、`payload` 及对应元数据；不是 Pi v3 的消息字段布局。header 和 `set_leaf` 控制记录不在数组中，因此条目 `seq` 可以不连续。
- 可选 `since` 必须是当前会话已存在条目的非空白有效 Unicode 字符串。返回严格位于该条目之后的全部条目，不受活跃父链影响；游标指向最后条目时返回空数组，未知游标返回错误。`data.leafId` 从同一已提交快照获取，空分支显式返回 null；即使数组为空，leaf 仍可能因选择发生变化。游标仅在同一会话内复用，跨 `new_session` 或 `switch_session` 应重建缓存。
- 查询不写日志，可与运行、日志收尾或摘要交错，所得快照不包含尚未同步的记录。发生持久化故障后仍可查询当前句柄已发布的快照，但不会重新扫描文件或包含其他句柄的追加；先重新打开再获取最新数据。只接受 `id`、`type`、`since`，不提供分页上限或嵌套树投影。
- 空闲时发送 `{"id":"select-1","type":"set_leaf","leafId":"entry-id"}`，或以显式 null 选择空分支。非空 ID 必须非空白且为有效 Unicode，并已存在于当前日志；缺省 `leafId`、非法类型和未知字段返回错误。包含目标自身，允许元数据节点；不把用户消息移回编辑框，也不自动生成离开路径摘要或恢复模型。
- CLI 等此前运行或摘要的终态输出后，调用 `AgentSession.setLeaf`。同步 `set_leaf` 并刷新历史后，成功回执给出实际提交的 `leafId` 和 64 位 `seq`。保留会话 ID、路径、当前宿主模型、provider、预算、工具和运行 ID。重复选择仍递增序号；null 后的新提示形成新根，原条目继续可查询。
- 所选完整分支有未确认调用或运行诊断时，成功回执后的下一条记录为 `session_recovery`，`discardedTailBytes=0`。恢复清单不受压缩或上下文编辑隐藏影响。两类诊断均为空时不发此事件；每次重新选择均重新判断，不重复报告启动时的截尾字节。历史工具不执行，后续模型请求按所选投影补齐 `OUTCOME_UNKNOWN`。
- 提示接纳、模型请求、工具、队列推进、取消或日志收尾、显式及自动摘要期间返回忙碌。选择本身不生成运行或会话收尾事件。接纳后按输入顺序完成；后续 abort、查询和 stdin EOF 等待提交、投影刷新、回执及恢复诊断，不能撤销选择。EOF 排空已完整分帧的命令和输出。
- 未知节点不设置持久化故障，原历史和日志不变。冲突或 I/O 失败返回重新打开错误，后续修改拒绝执行；用 `switch_session` 重新打开后可恢复。已发生的写入故障仍使最终退出码为 `1`。 [运行时提交与取消边界](#运行时分支选择)

## 验收

### 2026-12-11 第 036 轮全仓双向审查与同步

第 `036` 轮对全部七个已注册模块、测试、`.editorconfig`、`settings.gradle.kts`、`gradle/libs.versions.toml`、`AGENTS.MD`、`README.md`、`CHANGELOG.md`、架构蓝图及阶段规格执行专门的双向审查与文档同步（对照 `pi/` 固定提交 `cb4589849c018d39d096ebe8b1ccf61a90579f7c` 的 `overflow.ts`、`agent-loop.ts`、`openai-completions.ts`、`messages.ts`、`agent-session.ts`）：

- **代码与并发边界修复**：修复 `AgentSession.agentState()` 在超限恢复重试阶段仅映射 `runId` 而未累加 `attempt1Turns` 导致活动 `turn` 计数回退、且在 `activeSessionRun` 尚未启动 `launch` 的微窗口内可能读出 `0L` 的问题；为无锁跨线程读取的状态字段（`activeSessionRun`、`lastSettled`、`attempt1Turns`、`recoveryCompaction`）补齐 `@Volatile` 内存可见性；修复 `ActiveSessionRun.runRecovery()` 首次 `planContext` 遗漏 `CancellationException` 透传、与二次规划异常语义不一致的问题，确保取消映射为 `Aborted` 而非 `Failed`；清理 `AgentSessionOverflowRecoveryTest` 中的冗余残留变量，并新增 `reportsCumulativeTurnsInAgentStateDuringOverflowRetry` 回归验证多轮超限后重试阶段 `agentState().activeRun.runId` 与累计 `turn` 的一致性。
- **工程与文档核对**：确认 `ModelProvider` 的 `fun interface` 声明与 `01-agent-core.md` 一致；补充 `agentState().activeRun` / `get_state` 重试期累计 `turn` 契约至阶段 3、阶段 6 与 `AGENTS.MD`；核验全仓 121 个 Kotlin/Gradle Kotlin DSL 文件的 UTF-8 无 BOM、空格缩进、尾行换行与无尾随空白（0 项问题），以及 17 个 Markdown 文件的 349 条本地链接与锚点（0 项断链或大小写偏差）。

```powershell
.\gradlew.bat --offline clean build projects --no-build-cache "-Dorg.gradle.java.home=C:\Users\Administrator\.jdks\ms-21.0.9"
.\gradlew.bat --offline --rerun-tasks :pi-ai:jvmTest :pi-agent-core:jvmTest :pi-provider-http:jvmTest :pi-tools:jvmTest :pi-session:jvmTest :pi-runtime:jvmTest :pi-cli:test "-Dorg.gradle.java.home=C:\Users\Administrator\.jdks\jbr_dcevm-11.0.16"
git diff --check
```

Windows 11、Gradle 8.11.1、Microsoft OpenJDK 21.0.9 完整离线干净构建执行全部 72 项任务，7 个模块共 337 项测试全部通过（`:pi-ai` 5、`:pi-agent-core` 28、`:pi-provider-http` 20、`:pi-tools` 48、`:pi-session` 88、`:pi-runtime` 75、`:pi-cli` 73），失败、错误和跳过均为 0；JBR 11.0.16 强制重跑全部 7 个模块共 337 项测试全部通过，失败、错误和跳过均为 0；发行包 7 个项目 JAR 均为 Java 11 字节码，`git diff --check` 无异常，独立 `pi/` 检出未修改。

### 2026-12-11 超限恢复与双向审查验收

第 `034`–`035` 轮对照固定上游 `cb4589849c018d39d096ebe8b1ccf61a90579f7c` 的 `packages/ai/src/utils/overflow.ts`、`packages/ai/test/overflow.test.ts`、`packages/coding-agent/src/core/agent-session.ts`、`packages/coding-agent/test/suite/regressions/request-size-overflow.test.ts` 与 `packages/coding-agent/test/suite/agent-session-compaction.test.ts`，完成会话级上下文超限恢复与单次重试，以及后续生命周期/取消边界双向审查：

- `:pi-ai` 新增 `ContextOverflow.kt`（`isContextOverflowErrorMessage`、`ModelFailure.isContextOverflow`、`Message.Assistant.isRecoverableLength`）；`:pi-provider-http` 将无 code 的服务端超限消息脱敏归类为 `context_length_exceeded`（保留限流/节流排除）；`:pi-agent-core` 新增 `replaceIdleMessages`、`continueRun` 与 `continueRunWithOrderedEvents`；`:pi-session` 为 `SessionLog.planContext` 增加 `requireOverLimit` 参数；`:pi-runtime` 与 `:pi-cli` 接入 `ActiveSessionRun`、`OrderedSessionEvents`、`SessionEvent.Compaction`、`overflowRecovery` / `--overflow-recovery`、`isCompacting`、`overflowRecoveryEnabled` 与 `session_compaction`。
- 双向审查发现并修复以下实现边界：`ContextOverflow.isRecoverableLength` 零输出提示计数补齐 `cacheWriteTokens`，与 Chat Completions 从 `prompt_tokens` 扣除缓存分量的口径一致；`AgentSession.startPrompt` 改在 `runState.launch` 之前清零提示前 `compacting` 标志，防止立即超限进入 `RECOVERY_COMPACTION` 时被 `finally` 误清；`ActiveSessionRun` 在 `NonCancellable` 中完成 `enterRecovery` 与 `startAttempt2`，保证取消不丢失首轮待处理队列、切换期间 `isCompacting`/`isStreaming` 无空窗、且取消落在 `startAttempt2` 返回边界时仍优先发布 `SessionEvent.Compaction(..., willRetry = true)`；二次 `planContext` 增加异常处理与位置核验。
- 相比 round 033（316 项），新增 20 项回归测试：`ContextOverflowTest` 2 项、`AgentRunnerTest` 1 项、`OpenAiChatCompletionsProviderTest` 1 项、`ContextCompactorTest` 1 项、`AgentSessionOverflowRecoveryTest` 11 项（含无分发器即时超限、仅 `follow_up` 续跑、切换期作用域取消及摘要模型主动中止恢复）、`OverflowRecoveryCliTest` 4 项（含无 `--context-window` 时通过 `--rpc-models` 动态启用恢复）。

```powershell
.\gradlew.bat --offline clean build projects --no-build-cache "-Dorg.gradle.java.home=C:\Users\Administrator\.jdks\ms-21.0.9"
.\gradlew.bat --offline --rerun-tasks :pi-ai:jvmTest :pi-agent-core:jvmTest :pi-provider-http:jvmTest :pi-session:jvmTest :pi-runtime:jvmTest :pi-cli:test "-Dorg.gradle.java.home=C:\Users\Administrator\.jdks\jbr_dcevm-11.0.16"
git diff --check
```

Windows 11、Gradle 8.11.1、Microsoft OpenJDK 21.0.9 完整离线干净构建执行全部 72 项任务，7 个模块共 336 项测试全部通过（`:pi-ai` 5、`:pi-agent-core` 28、`:pi-provider-http` 20、`:pi-tools` 48、`:pi-session` 88、`:pi-runtime` 74、`:pi-cli` 73），失败、错误和跳过均为 0。JBR 11.0.16 强制重跑受影响的 6 个模块（`:pi-ai`、`:pi-agent-core`、`:pi-provider-http`、`:pi-session`、`:pi-runtime`、`:pi-cli`）共 288 项测试全部通过，失败、错误与跳过均为 0；JBR 11 启动已安装 `kmp-pi` `--help` 确认 `--overflow-recovery` 选项生效。发行包 7 个项目 JAR 的 749 个类字节码均为 Java 11，121 个追踪的 Kotlin/Gradle Kotlin DSL 文件格式与全仓 Markdown 本地链接及锚点校验通过，`git diff --check` 无异常，未修改 `pi/` 检出。阶段 3 本地验收全部闭合，下一切片转入阶段 4 `:pi-resources`（设置合并、`AGENTS.md`/`CLAUDE.md` 项目指令发现与工作区信任策略）。

### 2026-12-09 摘要清理边界验收

第 `033` 轮双向审查对照固定上游 `cb4589849c018d39d096ebe8b1ccf61a90579f7c` 的 `packages/coding-agent/src/core/compaction/compaction.ts`：`completeSummarization` 等待完成响应，`generateSummaryWithUsage` 按停止原因与工具调用校验摘要。KMP 已在内核明确首个终止回复的权威性，但摘要直接使用 `firstOrNull()`，会在清理异常时丢弃已收到回复，且未在提交前独立等待 provider 子协程。本轮让显式与提示前自动摘要共用结构化收集及首个回复捕获，保留 KMP 的提交前取消、完整 turn 切点、空工具列表和原子写入契约。上游的摘要请求重试仍不属于当前切片。

`AgentSessionSummaryCleanupTest` 新增 8 项公共回归，覆盖首个回复及正文、错误/截断/工具/空白校验、provider 局部取消、子协程清理等待及失败隔离、调用方及宿主取消、提示前摘要取消后的运行 ID、摘要到 `runStart` / `run_end` / 唯一 `SessionSettled` 的顺序，以及重新打开日志。两项清理异常回归在修复前失败，修复后通过。原有提示前、写入期间和 RPC 取消回归继续约束既有边界。

Windows JDK 21 执行完整离线干净构建，禁用构建缓存，共 316 项测试通过（`:pi-ai` 3、`:pi-agent-core` 27、`:pi-provider-http` 19、`:pi-tools` 48、`:pi-session` 87、`:pi-runtime` 63、`:pi-cli` 69），失败、错误与跳过均为 0，72 项任务全部执行。

```powershell
.\gradlew.bat --offline clean build projects --no-build-cache "-Dorg.gradle.java.home=C:\Users\Administrator\.jdks\ms-21.0.9"
.\gradlew.bat --offline --rerun-tasks :pi-agent-core:jvmTest :pi-session:jvmTest :pi-runtime:jvmTest :pi-cli:test "-Dorg.gradle.java.home=C:\Users\Administrator\.jdks\jbr_dcevm-11.0.16"
python .auto-loop/review-033-check.py
git diff --check
```

JBR 11.0.16 强制重跑内核、会话、运行时和 CLI 的 246 项测试全部通过（27、87、63、69），失败、错误和跳过均为 0，31 项任务全部执行。静态核验通过 17 个 Markdown 文件的 336 条本地链接（含 250 个标题锚点）、116 个 Kotlin/Gradle Kotlin DSL 文件的编码与格式，以及发行包七个项目 JAR 的 703 个 Java 11 class。`git diff --check` 通过。保持七个模块、既有依赖和 Java 11 字节码目标，未修改上游独立检出。下一切片继续定义宿主显式启用的会话级超限恢复与一次重试，避免重放工具副作用，保持运行终止和会话收尾的归属。

### 2026-12-09 运行终止记录验收

运行 `20261209-170622-codex` 第 `032` 轮通过 `git -C pi show` 读取蓝图固定提交 `cb4589849c018d39d096ebe8b1ccf61a90579f7c` 的 `packages/agent/src/agent-loop.ts` 中 `agent_end`、错误及取消，以及 `packages/coding-agent/src/core/agent-session.ts` 中消息持久化和稳定态。KMP 单独定义生命周期持久记录，不将其声称为 Pi JSONL v3 格式，也不在导入时合成运行标记。

文档到代码审查确认既有日志保存消息和工具结果，但没有可恢复的运行停止原因及待交还队列。本轮新增首条用户消息标记与 `run_end`，复用现有期望位置、文件同步和恢复校验。内核改为先冻结结果，在状态锁外保存终止元数据，再发布 `RunEnded`。代码到文档审查明确局部运行 ID 与跨进程关联 ID 的区别、历史日志无标记的兼容边界、活动运行也可能暂呈终态未知、诊断沿完整父链保留、队列不自动重放，以及强制中断前队列不保证落盘。存储在完整追加后报错时，实时错误与重新打开后的已记录原因可以不同，恢复以完整文件为准。

新增 `AgentRunJournalTest` 2 项、`SessionRunTerminationTest` 5 项、`AgentSessionTerminationTest` 4 项公共回归。覆盖默认钩子与失败收尾、六种停止原因、重复与错分支终止、非法字段、调用方集合隔离、完整坏记录保护、半写修复、压缩与编辑及分支、工具意图透明性、用量复用、两类队列、终止写入期间互斥和取消，以及写入前与完整写入后的 I/O 故障。已有进程测试扩充强制结束后的未知终态、继续运行后的完整终止记录、RPC 取消后的队列恢复与不重放，以及 `get_entries` 返回运行元数据。更新原先假定日志末条必为助手或工具结果的断言，模型历史断言保留。

Windows 11、Gradle 8.11.1、Microsoft OpenJDK 21.0.9 完整离线干净构建通过 308 项测试：`:pi-ai` 3、`:pi-agent-core` 27、`:pi-provider-http` 19、`:pi-tools` 48、`:pi-session` 87、`:pi-runtime` 55、`:pi-cli` 69。JBR 11.0.16 强制重跑内核、会话、运行时及 CLI，共 238 项全部通过，失败、错误和跳过均为 0。实际命令：

```powershell
.\gradlew.bat --offline clean build projects --no-build-cache "-Dorg.gradle.java.home=C:\Users\Administrator\.jdks\ms-21.0.9"
.\gradlew.bat --offline --rerun-tasks :pi-agent-core:jvmTest :pi-session:jvmTest :pi-runtime:jvmTest :pi-cli:test "-Dorg.gradle.java.home=C:\Users\Administrator\.jdks\jbr_dcevm-11.0.16"
python .auto-loop/review-032-check.py
git diff --cached --check
```

静态核验通过 17 个 Markdown 文件的 331 条本地链接（含 245 个标题锚点）、115 个 Kotlin/Gradle Kotlin DSL 文件的编码与格式，以及发行包七个项目 JAR 的 700 个 Java 11 class。`git diff --check` 通过，上游检出无改动。保持七个模块、现有版本目录、依赖及 Java 11 字节码目标。同步工程入口、README、编码规范、架构、阶段索引和阶段 1、2、3、4、6。下一切片建议定义会话级超限恢复与一次重试策略，复用每次运行已持久化的原因、稳定态和历史投影；阶段 2 的真实端点验收仍需要可用端点、模型及所需凭据。

### 2026-12-09 RPC 条目与分支选择验收

运行 `20261209-170622-codex` 第 `031` 轮通过 `git -C pi show` 查阅固定提交 `cb4589849c018d39d096ebe8b1ccf61a90579f7c` 的 `packages/coding-agent/docs/rpc-commands.md` 和 `src/modes/rpc/rpc-mode.ts` 中 `get_entries`、`get_tree` 的查询边界。沿用追加顺序、稳定 ID 游标和同一快照的活跃 leaf；条目返回明确的 KMP schema 1。选择使用 KMP `set_leaf` 扩展复用公共运行时，不声称兼容上游完整导航策略。

文档到代码审查确认运行时已实现分支提交、投影和用量基线，CLI 只需接通空闲选择。代码到文档审查补齐显式 null、游标与控制记录的区别、失败后查询的快照范围、宿主模型保留，以及成功回执、恢复诊断和后续命令的顺序。新增 `RpcSessionEntries.kt` 从单个快照编码条目和 leaf，避免跨读取构造不一致响应。

`RpcBranchTest` 新增 6 项回归，使用发行包子进程、本地 SSE、导入夹具和受控存储，覆盖空日志、非法字段和 Unicode、未知游标及节点、内存拒绝、原始条目及元数据往返、废弃分支和增量游标、摘要与编辑重新投影、已确认及未知工具结果、历史工具不执行、显式选中模型及预算保留、运行 ID 递增、新根重开、忙碌拒绝、运行及两类摘要期间查询、写入冲突与重新打开，以及选择提交、恢复诊断、abort、查询和 EOF 顺序。

Windows 11、Gradle 8.11.1、Microsoft OpenJDK 21.0.9 完整离线干净构建通过七个模块的 297 项测试：`:pi-ai` 3、`:pi-agent-core` 25、`:pi-provider-http` 19、`:pi-tools` 48、`:pi-session` 82、`:pi-runtime` 51、`:pi-cli` 69。JBR 11.0.16 强制重跑运行时与 CLI，通过 120 项，失败、错误及跳过均为 0。实际命令：

```powershell
.\gradlew.bat --offline :pi-cli:test --tests pi.cli.RpcBranchTest "-Dorg.gradle.java.home=C:\Users\Administrator\.jdks\ms-21.0.9"
.\gradlew.bat --offline clean build projects --no-build-cache "-Dorg.gradle.java.home=C:\Users\Administrator\.jdks\ms-21.0.9"
.\gradlew.bat --offline --rerun-tasks :pi-runtime:jvmTest :pi-cli:test "-Dorg.gradle.java.home=C:\Users\Administrator\.jdks\jbr_dcevm-11.0.16"
python .auto-loop/review-031-check.py
git diff --cached --check
```

静态审查核对全仓 Markdown 本地链接及标题锚点、112 个 Kotlin/Gradle Kotlin DSL 文件的 UTF-8、缩进及结尾换行，发行包七个项目 JAR 的 688 个类均为 Java 11 字节码。模块、版本目录和依赖不变。同步工程入口、README、编码规范、蓝图、阶段索引及阶段 2、3、4、6；阶段 4 SDK 说明改为复用已交付的 `setLeaf`。`git diff --check` 通过，上游检出无改动。下一切片建议补齐会话运行终止记录，按现有稳定态定义取消、失败、队列交还和进程中断后的持久诊断。

### 2026-12-09 运行时分支选择验收

运行 `20261209-170622-codex` 第 `030` 轮通过 `git -C pi show` 读取蓝图固定提交 `cb4589849c018d39d096ebe8b1ccf61a90579f7c` 的 `packages/coding-agent/src/core/session-manager.ts` 中 `branch`、`resetLeaf`，以及 `src/core/agent-session.ts` 的 `navigateTree`。KMP 本切片选择包含目标本身的原始日志路径，单独定义持久化和取消边界；用户消息返回编辑框、离开分支摘要和模型自动恢复仍留给宿主策略。RPC 当前的 `switch_session` 继续表示打开另一份日志，会话内选择尚未暴露为命令。

文档到代码审查确认日志层已有 `setLeaf`，运行时缺少位置及内核历史的同步入口。新增 `AgentSession.setLeaf`，按空闲、位置、目标、同步日志和刷新投影的顺序接纳。代码到文档审查发现用量来源还需额外边界：切回旧父链时可能避开当前 provider 的模型变更记录，原挂接位置不足以证明用量可复用。每次成功选择后将复用基线前移至已提交位置，规划与接纳共用锁，发布期间拒绝规划，避免交叉读取旧基线和新分支。

新增 12 项公共运行时回归与 1 项 JVM 文件回归，扩充原模型切换的互斥断言。覆盖祖先、兄弟分支和新根、重复及无效选择、system 与编辑和摘要投影、已确认及未知工具结果、历史调用不重跑、运行 ID 与宿主配置保留、旧用量失效和新用量恢复、两类摘要、队列与最终写入互斥、提交前取消、提交中调用方及挂接作用域取消、同句柄及其他句柄冲突、I/O、结果未知和重开恢复。JVM 文件回归在未提交新提示前重新打开日志，确认选择已同步，随后验证正确父链及新根。

Microsoft OpenJDK 21.0.9 完整离线干净构建通过七个模块的 291 项测试：`:pi-ai` 3、`:pi-agent-core` 25、`:pi-provider-http` 19、`:pi-tools` 48、`:pi-session` 82、`:pi-runtime` 51、`:pi-cli` 63。JBR 11.0.16 强制重跑运行时和 CLI，通过 114 项；失败、错误及跳过均为 0。实际命令：

```powershell
.\gradlew.bat --offline :pi-runtime:jvmTest "-Dorg.gradle.java.home=C:\Users\Administrator\.jdks\ms-21.0.9"
.\gradlew.bat --offline clean build projects --no-build-cache "-Dorg.gradle.java.home=C:\Users\Administrator\.jdks\ms-21.0.9"
.\gradlew.bat --offline --rerun-tasks :pi-runtime:jvmTest :pi-cli:test "-Dorg.gradle.java.home=C:\Users\Administrator\.jdks\jbr_dcevm-11.0.16"
```

工程审查核对 `.editorconfig`、模块注册、实际依赖和版本目录，保持七个模块及 Java 11 目标。同步工程入口、README、编码规范、架构、阶段索引和阶段 1、3、6；静态核验通过 17 个 Markdown 文件的 311 条本地链接（含 225 个锚点）、110 个 Kotlin/Gradle Kotlin DSL 文件的编码与格式，以及发行包七个项目 JAR 的 682 个 Java 11 class。`git diff --check` 通过，上游检出无变更。下一切片可将会话内分支选择接入持久 RPC，先提供条目查询及明确的选择回执，再交付恢复诊断，沿用当前宿主模型配置。

### 2026-12-09 RPC 模型切换验收

运行 `20261209-170622-codex` 第 `029` 轮对照固定提交 `cb4589849c018d39d096ebe8b1ccf61a90579f7c` 的 `packages/coding-agent/docs/rpc-commands.md`、`src/modes/rpc/rpc-mode.ts` 和 `src/core/agent-session.ts`，复核 `set_model`、`get_available_models` 的字段和目录选择行为。KMP 的目录由 CLI 在启动时提供，模型对象只返回已实现的字段，运行或摘要期间拒绝切换。

文档到代码审查确认公共运行时已支持切换，RPC 仍把 provider 和预算固定在启动配置，显式摘要及替换会话也沿用旧值。本轮通过不可变模型配置接通目录、实际请求、预算、状态与新建/切换会话；内存运行使用同一内核的 provider 边界，避免重建后丢失历史与运行 ID。代码到文档审查补齐宿主目录、文件错误不创建日志、省略窗口关闭压缩、同 ID 记录、独立进程重新选择，以及同步写入期间命令与 EOF 的顺序。

`RpcModelTest` 新增 8 项回归，覆盖非法目录及配置正文保护、非法命令、目录字段、内存工具循环和历史、运行 ID、忙碌互斥、两类摘要的实际模型及输出上限、预算关闭、模型选择落盘、日志替换与重启、重复选择、写入冲突恢复与退出码，以及受控写入期间的回执、abort、状态和 EOF。测试不需要真实端点或凭据。Windows 11、Gradle 8.11.1、Microsoft OpenJDK 21.0.9 的完整离线干净构建通过 278 项测试：六库分别为 3、25、19、48、82、38 项，CLI 为 63 项，失败、错误及跳过均为 0。JBR 11.0.16 强制重跑运行时与 CLI，共 101 项通过，本轮仓库标准路径无需临时 classpath 副本。安装后的 `kmp-pi.bat` 通过模型目录、切换和状态查询的管道探针。

```powershell
.\gradlew.bat --offline :pi-cli:test --tests pi.cli.RpcModelTest "-Dorg.gradle.java.home=C:\Users\Administrator\.jdks\ms-21.0.9"
.\gradlew.bat --offline clean build projects --no-build-cache "-Dorg.gradle.java.home=C:\Users\Administrator\.jdks\ms-21.0.9"
.\gradlew.bat --offline --rerun-tasks :pi-runtime:jvmTest :pi-cli:test "-Dorg.gradle.java.home=C:\Users\Administrator\.jdks\jbr_dcevm-11.0.16"
.\gradlew.bat --offline :pi-cli:test "-Dorg.gradle.java.home=C:\Users\Administrator\.jdks\ms-21.0.9"
.\gradlew.bat --offline :pi-cli:test --tests pi.cli.RpcModelTest --tests pi.cli.RpcModeTest "-Dorg.gradle.java.home=C:\Users\Administrator\.jdks\jbr_dcevm-11.0.16"
```

最终补齐目录文件缺失、目录路径和非法 UTF-8 的断言，并将显式压缩诊断改为当前模型的已配置窗口；JDK 21 重新通过全部 63 项 CLI 测试，JBR 11 重新通过两个 RPC 类的 29 项测试。静态核验通过 13 个 Markdown 文件的 301 条本地链接（含 215 个锚点）、109 个 Kotlin/Gradle Kotlin DSL 文件的编码与格式，以及发行包七个项目 JAR 的 679 个 Java 11 class。`git diff --check` 无错误，上游检出无变更。下一切片优先交付 `AgentSession` 空闲时的会话内分支选择，复用日志位置校验、投影刷新和恢复诊断，实际模型仍由宿主选择。

### 2026-12-05 终止回复清理边界验收

运行 `20261205-192759-codex` 第 `006` 轮对照蓝图固定提交 `cb4589849c018d39d096ebe8b1ccf61a90579f7c`，通过 `git -C pi show` 读取 `packages/agent/src/agent-loop.ts` 的 `streamAssistantResponse`，复核首个终止回复与工具取消语义；同时审查运行时模型切换、日志投影、上下文编辑后的工具归属和用量失效。核对 `.editorconfig`、七个模块的实际依赖、版本目录及 Java 11 目标，没有修改上游检出、依赖版本或构建配置。

文档到代码审查复现一项契约漏洞：provider 已交付 `Finished`，但 `firstOrNull` 仍等待流的 `finally` 或 provider 子协程退出；此时取消导致方法未返回该回复，内核转而保存较早的 `Aborted` 草稿，丢失正文、停止原因、用量与工具意图。新增回归在修复前失败，预期完整终止回复，实际得到无用量的旧草稿。`AgentRunner.readAssistant` 现在先捕获首个回复，再等待清理，清理期间取消或异常不覆盖它；流错误与未收到终止回复的取消仍按原契约处理，调用校验继续生效。

新增 3 项公共内核与 1 项公共运行时回归。内核覆盖所有停止原因、正文与用量保留、取消时不执行工具、调用结果配对、等待资源清理和子协程、清理异常及唯一运行收尾。运行时覆盖空闲切换模型后收到工具意图、清理期间拒绝再次切换、取消后同步完整意图、会话收尾、用量可重新计量、重新打开及下一次请求回灌 `OUTCOME_UNKNOWN`。

本轮最初的完整离线构建仍在解析既定 `org.slf4j:slf4j-nop:2.0.17` 时失败。按 README 的首次缓存填充方式，运行一次联网 `:pi-cli:installDist` 补齐该依赖，随后完整离线构建成功。Microsoft OpenJDK 21.0.9 下，`:pi-ai`、`:pi-agent-core`、`:pi-provider-http`、`:pi-tools`、`:pi-session`、`:pi-runtime`、`:pi-cli` 分别通过 3、25、19、48、82、38、55 项测试，共 270 项，失败、错误及跳过均为 0。此前受阻的重复压缩、上下文编辑及模型选择导入 CLI 回归均已补跑。

Corretto 11.0.20.1 强制重跑内核和运行时，共 63 项测试通过。该 JVM 从本机 F 盘加载 CLI 类时出现 15/20 秒超时，原盘 CLI 验收不计为通过；现场线程栈停在 `RandomAccessFile`/`ZipFile` 类加载，`get_state` 启动探针在 F 盘约 6.4 秒、同发行包复制至 C 盘后约 0.6 秒。仅迁移发行包的中间复测通过 54/55 项，剩余进程内 stdout 故障用例仍因测试 classpath 的 F 盘类加载超时。将完整测试 classpath 也复制到 C 盘后，全部 55 项 CLI 测试通过，失败、错误及跳过均为 0。共验证 30 个发行包 JAR 和 198 个 classpath 文件 SHA-256 一致，没有修改源码、断言、超时或筛选用例。

本轮临时初始化脚本在 `gradle.projectsEvaluated` 中为 `:pi-cli:test` 复制每项 classpath 及 `testClassesDirs`，并设置其 C 盘副本和 `pi.cli.installedLibs`。脚本与副本位于 `C:/Users/Administrator/AppData/Local/Temp/kmp-pi-review-006-a89b4eaf50ef44bc9b1045b2d87ed9d8/`，未修改仓库构建配置。JDK 11 CLI 的通过范围限于这一相同内容的本机临时副本，F 盘启动 I/O 延迟仍是环境限制；JDK 21 的标准路径全量验收无需此配置。实际命令：

```powershell
.\gradlew.bat :pi-cli:installDist "-Dorg.gradle.java.home=G:\App\JDK\21"
.\gradlew.bat --offline :pi-agent-core:jvmTest "-Dorg.gradle.java.home=G:\App\JDK\21"
.\gradlew.bat --offline clean build projects "-Dorg.gradle.java.home=G:\App\JDK\21"
.\gradlew.bat --offline --rerun-tasks :pi-agent-core:jvmTest :pi-runtime:jvmTest :pi-cli:test "-Dorg.gradle.java.home=G:\App\JDK\11"
$env:JAVA_HOME = 'G:\App\JDK\21'
.\gradlew.bat --offline :pi-cli:test --no-configuration-cache --init-script C:/Users/Administrator/AppData/Local/Temp/kmp-pi-review-006-a89b4eaf50ef44bc9b1045b2d87ed9d8/cli-local-disk.gradle "-Dorg.gradle.java.home=G:\App\JDK\11"
```

静态核验通过 17 个 Markdown 文件的 289 条本地链接（含 203 个标题锚点）、107 个 Kotlin/Gradle Kotlin DSL 文件的编码与格式，以及 7 个 JSONL 夹具检查。发行包七个项目 JAR 的 673 个 class major 均为 55（Java 11），`git diff --check` 无错误。

代码到文档同步首个终止回复的捕获时机、provider 清理与取消的优先顺序、意图及恢复边界，并将当前工程入口与兼容矩阵中的缓存阻塞状态更新为已补跑。历史验收中原先失败的离线记录保留。下一切片继续 RPC 模型切换，先明确宿主授权的模型配置、预算和 `get_state`；阶段 2 的真实端点验收仍需可用端点、模型与凭据。

### 2026-12-05 运行时模型切换验收

运行 `20261205-192759-codex` 第 `005` 轮通过 `git -C pi show` 查阅固定提交 `cb4589849c018d39d096ebe8b1ccf61a90579f7c` 的 `packages/coding-agent/src/core/agent-session.ts` 中 `setModel`。对照显式选择、日志和实际请求模型之间的关系；上游的鉴权、全局默认值与 thinking 配置由其模型运行时处理，KMP 要求宿主提供已配置的 provider。本轮未修改 `pi/`、依赖版本或构建基线。

文档到代码审查确认，上一轮 `lastModelChange` 仅记录选择，运行时仍固定使用挂接配置。本轮增加 `AgentSession.setModel`、只读 `model` 和 `automaticCompactionBudget`，先同步模型记录，再一起发布 provider、模型及新预算。默认显式压缩改为在接纳锁内选取配置，避免在模型切换与压缩并发时读取过期默认参数。代码到文档审查明确省略预算关闭自动压缩、相同 ID 仍记录并使旧用量失效、重新挂接继续使用宿主配置，以及 CLI/RPC 模型切换尚未实现。

新增 11 项公共运行时回归，覆盖实际工具循环和工具定义、消息与运行 ID 保留、显式和自动摘要使用新配置、预算替换及关闭、旧用量失效与重新计量、相同 ID 更换 provider、恢复时宿主模型优先、工具和排队期间拒绝、正常收尾日志尚未同步时拒绝、提交前取消、写入中的调用方及挂接作用域取消、非法字段、位置冲突、I/O 与记录已提交后的结果未知。错误后的恢复通过重新打开日志和重新挂接验证。

Microsoft OpenJDK 21.0.9 强制重跑六个库模块，`:pi-ai`、`:pi-agent-core`、`:pi-provider-http`、`:pi-tools`、`:pi-session`、`:pi-runtime` 分别通过 3、22、19、48、82、37 项测试，共 211 项，失败、错误及跳过均为 0。Corretto 11.0.20.1 强制重跑会话及运行时的 119 项测试全部通过。CLI 测试源码编译通过。实际命令：

```powershell
.\gradlew.bat --offline --rerun-tasks :pi-ai:jvmTest :pi-agent-core:jvmTest :pi-provider-http:jvmTest :pi-tools:jvmTest :pi-session:jvmTest :pi-runtime:jvmTest :pi-cli:compileTestKotlin "-Dorg.gradle.java.home=G:\App\JDK\21"
.\gradlew.bat --offline --rerun-tasks :pi-session:jvmTest :pi-runtime:jvmTest "-Dorg.gradle.java.home=G:\App\JDK\11"
.\gradlew.bat --offline :pi-cli:test --tests pi.cli.SessionImportTest "-Dorg.gradle.java.home=G:\App\JDK\21"
.\gradlew.bat --offline clean build projects "-Dorg.gradle.java.home=G:\App\JDK\21"
```

静态核验通过 107 个 Kotlin/Gradle Kotlin DSL 文件的 UTF-8、缩进与结尾换行检查，17 个 Markdown 文件的 281 条本地链接（含 195 个标题锚点）及 7 个 JSONL 夹具检查。七个项目 JVM JAR 的 674 个 class major 均为 55（Java 11），`git diff --check` 无错误。

后两项仍在解析现有 `org.slf4j:slf4j-nop:2.0.17` 时因离线缓存缺失失败，未计为通过。本轮保持离线，没有替换依赖或排除发行包测试。CLI 最近几轮的待执行回归及全量构建须在补齐基线缓存后重新验收。下一切片可将宿主授权的模型选择接入 RPC；阶段 2 真实端点验收仍需可用端点、模型及凭据。

### 2026-12-05 模型变更记录验收

运行 `20261205-192759-codex` 第 `004` 轮通过 `git -C pi show` 读取固定提交 `cb4589849c018d39d096ebe8b1ccf61a90579f7c` 的 `session-format.md`、`session-manager.ts` 的 `ModelChangeEntry`、`appendModelChange` 和模型投影，以及 `test/session-manager/build-context.test.ts`。保留上游显式选择的字段与父链，明确 KMP 的 `lastModelChange` 与上游可被 assistant 来源覆盖的 `model` 的区别；实际请求配置继续由宿主负责，没有修改 `pi/` 或依赖基线。

文档到代码审查发现导入器忽略 `model_change`，无法保存选择来源及其分支位置。本轮增加公共追加接口、schema 元数据和完整父链投影，并让工具状态机与消息投影跳过该记录，让规划忽略旧用量。代码到文档审查明确空 user payload 仅为 schema 占位、压缩与编辑不能清除选择，以及此切片尚不提供运行时或 RPC 模型切换。另修复一项过期 CLI 断言：已支持的 null 上下文省略不再用作“不支持”输入，改为验证图像替换的拒绝及源行号。

新增 5 项公共会话、3 项 JVM 导入及 1 项公共运行时回归。覆盖分支及新根、原生与 Pi 压缩、以模型记录为切点、自引用省略、文本编辑、意图和旧日志工具结果、用量失效及重新计量、非 turn 切点、坏记录和半写尾行保护、提交前及同步期间取消、非法导入不发布，以及恢复请求继续使用宿主模型。扩充现有 CLI 分支夹具断言，保留模型记录且验证 `--model` 仍决定请求。

Microsoft OpenJDK 21.0.9 强制重跑六个库模块，`:pi-ai`、`:pi-agent-core`、`:pi-provider-http`、`:pi-tools`、`:pi-session`、`:pi-runtime` 分别通过 3、22、19、48、82、26 项测试，共 200 项，失败、错误和跳过均为 0。Corretto 11.0.20.1 强制重跑会话与运行时的 108 项测试全部通过。CLI 测试源码编译通过。实际命令：

```powershell
.\gradlew.bat --offline --rerun-tasks :pi-ai:jvmTest :pi-agent-core:jvmTest :pi-provider-http:jvmTest :pi-tools:jvmTest :pi-session:jvmTest :pi-runtime:jvmTest :pi-cli:compileTestKotlin "-Dorg.gradle.java.home=G:\App\JDK\21"
.\gradlew.bat --offline --rerun-tasks :pi-session:jvmTest :pi-runtime:jvmTest "-Dorg.gradle.java.home=G:\App\JDK\11"
.\gradlew.bat --offline :pi-cli:test --tests pi.cli.SessionImportTest "-Dorg.gradle.java.home=G:\App\JDK\21"
.\gradlew.bat --offline clean build projects "-Dorg.gradle.java.home=G:\App\JDK\21"
```

静态核验通过 106 个 Kotlin/Gradle Kotlin DSL 文件的 UTF-8、缩进和结尾换行检查，17 个 Markdown 文件的 272 条本地链接（含 186 个标题锚点）及 7 个 JSONL 夹具检查。七个项目 JVM JAR 的 671 个 class major 均为 55（Java 11），`git diff --check` 无错误。

后两项仍因现有 `org.slf4j:slf4j-nop:2.0.17` 缺少离线缓存，在依赖解析阶段失败，未计为通过。本轮保持离线，既未替换依赖，也未排除发行包测试。CLI 最近几轮的待执行回归、两项调整后的导入断言及全量构建须在补齐该基线缓存后重新验收。阶段 2 真实端点验收仍需端点、模型和所需凭据。

### 2026-12-05 省略消息的工具批次验收

运行 `20261205-192759-codex` 第 `003` 轮对照蓝图固定提交 `cb4589849c018d39d096ebe8b1ccf61a90579f7c` 的 `session-manager.ts`（编辑范围和来源投影）、`test/session-context-edit.test.ts`、`transform-messages.ts`（工具批次）及 `agent-loop.ts`（工具执行和取消）。本地 `pi/` 的 HEAD 为其他提交，审查直接通过 `git -C pi show <固定提交>:<路径>` 读取，没有切换上游检出。

文档到代码审查发现，先移除省略目标会丢失旧日志的批次边界：两个 `kind=message` assistant 复用调用 ID，第二个已有结果而第一个结果未知时，省略第二个 assistant 会把它的结果配给第一个调用。另一个回归复现了省略首个有效结果后，后续重复结果被提升为有效结果的问题；两项缺陷回归均在修复前失败。`SessionProjector` 改为在遍历工具批次期间应用编辑；省略 user、assistant 或自定义消息仍先闭合此前批次，省略有效结果仍保留结果关联，后续孤立及重复结果继续过滤。编辑条目本身保持透明，原始日志及恢复诊断沿用未编辑语义。

新增 3 项公共会话回归和 1 项公共运行时回归，覆盖复用调用 ID、用户及自定义消息的省略、重复和错名结果、Pi 压缩保留区、原记录保护、重新打开、分支重选和恢复后的实际模型请求。模型收到正确的 `OUTCOME_UNKNOWN`，历史工具不会执行。代码到文档审查同步这一 KMP 旧日志配对约束，并补齐预算章节中编辑使旧用量失效的说明。核对七个已注册模块、实际生产依赖、`.editorconfig` 和统一 Java 11 字节码目标，没有变更构建或依赖基线。

Microsoft OpenJDK 21.0.9 下强制重跑六个库模块，`:pi-ai`、`:pi-agent-core`、`:pi-provider-http`、`:pi-tools`、`:pi-session`、`:pi-runtime` 分别通过 3、22、19、48、74、25 项测试，共 191 项，失败、错误和跳过均为 0。Corretto 11.0.20.1 下强制重跑会话及运行时的 99 项测试同样通过。CLI 测试源码重新编译通过，七个项目 JAR 的 class major 均为 55（Java 11）。实际命令：

```powershell
.\gradlew.bat --offline --rerun-tasks :pi-ai:jvmTest :pi-agent-core:jvmTest :pi-provider-http:jvmTest :pi-tools:jvmTest :pi-session:jvmTest :pi-runtime:jvmTest :pi-cli:compileTestKotlin "-Dorg.gradle.java.home=G:\App\JDK\21"
.\gradlew.bat --offline --rerun-tasks :pi-session:jvmTest :pi-runtime:jvmTest "-Dorg.gradle.java.home=G:\App\JDK\11"
.\gradlew.bat --offline :pi-cli:test --tests pi.cli.SessionImportTest "-Dorg.gradle.java.home=G:\App\JDK\21"
.\gradlew.bat --offline clean build projects "-Dorg.gradle.java.home=G:\App\JDK\21"
```

静态核验覆盖 17 个 Markdown 文件的 265 条本地链接（含 179 个标题锚点）、105 个 Kotlin/Gradle Kotlin DSL 文件的 UTF-8 与空白格式，以及 7 个 JSONL 夹具；全部通过，`git diff --check` 无错误。

后两项仍在解析现有 `org.slf4j:slf4j-nop:2.0.17` 时因离线缓存缺失失败，未计为通过。已请求仅联网补齐现有基线依赖缓存的授权；收到前保持离线，不移除或替换依赖。最近三轮的 CLI 发行包及全量验收仍待重跑，下一轮应先补齐该验收，再开始阶段 3 模型切换。阶段 2 的真实端点验收仍需外部端点、模型和凭据。

### 2026-12-05 上下文编辑验收

运行 `20261205-175228-codex` 第 `002` 轮读取固定提交 `cb4589849c018d39d096ebe8b1ccf61a90579f7c` 的 `ContextEditEntry`、`appendContextEdit`、`buildContextEntries`、`projectContextEntry`、`buildSessionProjection` 与 `test/session-context-edit.test.ts`，以合成夹具核对只编辑模型上下文、最后编辑优先、分支及压缩范围和编辑前用量失效。本轮不修改 `pi/` 检出或依赖基线。

文档到代码审查明确了两个不同的工具视图：模型历史按编辑后的调用和结果配对，恢复诊断按原始落盘意图与结果判断。新增编辑条目在原始状态机中不关闭工具批次，在投影中不形成独立消息或真实 turn。代码到文档审查同步了 schema 元数据、追加接口、空文本与省略的区别、文本块 LF 合并差异、禁止编辑的目标及非文本替换范围。原生规划、写入和重放继续共用可见真实 turn 校验。

新增 4 项公共会话测试、3 项 JVM 导入测试、1 项公共运行时测试、1 项 CLI 发行包测试及合成夹具。前 8 项通过，覆盖原始字节保护、角色与元数据、空文本、省略与恢复、分支、工具意图穿插、已确认及未知结果、切点选择、编辑后用量与摘要输入、非法记录不发布，以及恢复后实际模型请求。CLI 测试源已编译，发行包测试设计为两次独立进程恢复，因现有基线依赖未缓存而尚未执行。

JDK 21 与 JDK 11 各通过 `:pi-session` 的 71 项和 `:pi-runtime` 的 24 项测试，失败、错误与跳过均为 0。JDK 21 下 CLI 测试源编译通过。核验 237 条本地 Markdown 链接（含 155 个标题锚点）、10 个改动的 Kotlin 文件格式与新增 JSONL 夹具。实际验证命令：

```powershell
.\gradlew.bat --offline :pi-session:jvmTest :pi-runtime:jvmTest :pi-cli:compileTestKotlin "-Dorg.gradle.java.home=G:\App\JDK\21"
.\gradlew.bat --offline --rerun-tasks :pi-session:jvmTest :pi-runtime:jvmTest "-Dorg.gradle.java.home=G:\App\JDK\11"
.\gradlew.bat --offline :pi-session:jvmTest :pi-cli:test --tests pi.cli.SessionImportTest "-Dorg.gradle.java.home=G:\App\JDK\21"
.\gradlew.bat --offline clean build projects --no-build-cache "-Dorg.gradle.java.home=G:\App\JDK\21"
```

后两项验收仍受 `org.slf4j:slf4j-nop:2.0.17` 缓存缺失阻塞，未计为通过。已请求仅为补齐现有基线依赖进行一次联网解析的授权；收到前保持 `--offline`，不移除或替换该依赖。阶段 2 的真实端点验收仍需可用端点、模型和凭据。

### 2026-12-05 重复压缩验收

运行 `20261205-093407-codex` 第 `001` 轮对照固定提交 `cb4589849c018d39d096ebe8b1ccf61a90579f7c` 的 `session-manager.ts` 中 `buildContextEntries`、`buildSessionProjection` 和 `test/session-manager/build-context.test.ts` 的重复压缩用例。上游明确保留旧压缩条目的来源，但仅让最新压缩贡献 checkpoint 与摘要。文档到代码审查发现，KMP 原有循环会再次渲染保留范围内的旧摘要，在工具批次中合成未知结果并丢弃稍后的已确认结果。旧摘要还污染预算与后续摘要输入：新增回归在修复前将预期的 37 tokens 计为 5386。

`SessionProjector` 现在仅在切点插入最新摘要，跳过历史压缩条目的正文。保持完整原始日志、system 边界选择和恢复诊断。代码到文档审查补充了切点直接指向旧摘要、切点穿过旧摘要及工具批次、分支重选和再次原生压缩的边界；未新增模块、依赖、公共接口或 schema 字段，工程入口和编码规范继续适用。

新增 2 项公共测试（其中一项覆盖原生/Pi 旧摘要与三种切点的 6 个组合）、1 项 JVM 导入测试和 1 项 CLI 发行包测试及合成夹具。公共测试与导入测试通过，覆盖准确计量、旧 provider 用量失效、已确认结果及耗时、孤立结果过滤、完整分支未确认调用、原文件与只读字节保护、system 快照及补丁、分支重选和再次原生压缩。CLI 测试已编译，设计为连续两次独立进程恢复；其执行与全量构建当前被环境缓存缺失阻塞，尚不计为通过。

本机使用 Microsoft OpenJDK 21.0.9 和 Corretto 11.0.20.1。两套 JDK 各通过 `:pi-session` 的 64 项与 `:pi-runtime` 的 23 项测试，失败、错误及跳过均为 0。JDK 21 下 CLI 测试源编译通过。核验 171 条本地 Markdown 链接（含 106 个标题锚点）、4 个改动的 Kotlin 文件格式和新增 JSONL 夹具。以下命令实际执行：

```powershell
.\gradlew.bat --offline :pi-session:jvmTest "-Dorg.gradle.java.home=G:\App\JDK\21"
.\gradlew.bat --offline :pi-runtime:jvmTest :pi-cli:compileTestKotlin "-Dorg.gradle.java.home=G:\App\JDK\21"
.\gradlew.bat --offline --rerun-tasks :pi-session:jvmTest :pi-runtime:jvmTest "-Dorg.gradle.java.home=G:\App\JDK\11"
.\gradlew.bat --offline :pi-session:jvmTest :pi-cli:test --tests pi.cli.SessionImportTest "-Dorg.gradle.java.home=G:\App\JDK\21"
.\gradlew.bat --offline clean build projects --no-build-cache "-Dorg.gradle.java.home=G:\App\JDK\21"
```

后两条命令在解析 `:pi-cli:runtimeClasspath` 时报告现有基线依赖 `org.slf4j:slf4j-nop:2.0.17` 未缓存，未进入测试执行。未修改依赖版本，也未去掉 `--offline`。需在允许补齐基线缓存后重跑 CLI 与全量验收；阶段 2 的真实端点验收仍需端点、模型和凭据。

### 第 028 轮验收

运行 `20261204-170038-codex` 第 `028` 轮读取固定提交 `cb4589849c018d39d096ebe8b1ccf61a90579f7c` 的 `packages/coding-agent/docs/session-format.md`、`src/core/session-manager.ts` 的 `CustomMessageEntry`、`sessionEntryToContextMessages`、`buildContextEntries`，以及 `src/core/messages.ts` 的 `CustomMessage` 与 `convertToLlm`。确认 `display` 只影响界面，正文始终以 user 角色供模型读取，缺省或 null 正文回退为空数组。KMP 文本适配层将纯文本块用 LF 连接，拒绝包含图像或未知块的记录；不引入扩展执行能力。

文档到代码审查发现，原生压缩曾用旧切点的序号推进判断是否省略真实 turn。Pi 切点落在自定义消息等注入上下文时，这会把已经省略的旧 turn 计入下一次原生压缩。修复后规划、提交和重放共同使用当前模型投影中的普通用户消息，拒绝只省略注入上下文的伪造计划。代码到文档审查补齐独立 kind、展示与详情元数据、空正文边界及块映射差异，并同步支持范围和兼容矩阵。

Windows 11、Gradle 8.11.1 与 Corretto 17.0.11 上，关闭构建缓存的离线干净构建执行全部 72 项任务，列出七个模块，通过 229 项 JVM 测试。`:pi-session`、`:pi-runtime` 和 `:pi-cli` 在 JBR 11.0.16 下重新通过 137 项测试。两次运行失败、错误及跳过均为 0。

```powershell
.\gradlew.bat --offline :pi-session:jvmTest :pi-cli:test --tests pi.cli.SessionImportTest
.\gradlew.bat --offline clean build projects --no-build-cache
$piRegressionJdk = Join-Path $env:USERPROFILE '.jdks\jbr_dcevm-11.0.16'
.\gradlew.bat --offline --rerun-tasks :pi-session:jvmTest :pi-runtime:jvmTest :pi-cli:test "-Dorg.gradle.java.home=$piRegressionJdk"
```

- 新增 3 项公共回归，验证隐藏空正文仍可见并关闭工具批次、切回原分支后继续提交结果、重开恢复、Pi 切点后的真实 turn 规划与校验、后续原生压缩、非法元数据和详情的有效前缀与坏记录字节保护。
- 新增 3 项 JVM 导入回归，覆盖隐藏和显示正文、纯文本块、缺省/null/空数组正文、JSON 详情、父链 system 与后续补丁、兄弟分支隔离、自定义消息及元数据压缩切点。非法类型、展示字段、混合图像块、详情裸值和跨边界工具结果在原物理行号失败，不发布目标或遗留暂存文件。旧回归将缺字段的自定义消息诊断更新为 `customType`。
- 新增 `pi-v3-custom-message.jsonl` 和 1 项 CLI 发行包回归，经两次独立进程恢复，验证正文、唯一 system 首部、元数据与兄弟分支隔离、`session_recovery`、宿主工具授权，以及源文件字节和修改时间。历史工具不执行。
- 全量测试按模块为 `:pi-ai` 3、`:pi-agent-core` 22、`:pi-provider-http` 19、`:pi-tools` 48、`:pi-session` 61、`:pi-runtime` 23、`:pi-cli` 53 项。阶段 2 真实端点 smoke test 仍等待可用 URL、模型及所需凭据。
- 发行包七个项目 JAR 的 668 个类均为 Java 11 字节码。核验 224 条本地 Markdown 链接（其中 142 条带标题锚点），8 个改动 Kotlin 文件通过 UTF-8、缩进、尾空白和结尾换行检查。`pi/` 参考检出保持干净，变更范围不含 `.auto-loop/` 或导入暂存文件。

### 第 027 轮验收

运行 `20261204-170038-codex` 第 `027` 轮对照固定提交 `cb4589849c018d39d096ebe8b1ccf61a90579f7c` 的 `packages/coding-agent/src/core/session-manager.ts` 中 `BranchSummaryEntry`、`branchWithSummary`、`createBranchedSession`、`sessionEntryToContextMessages`，以及 `src/core/messages.ts` 的摘要包裹与 `convertToLlm`。确认 `fromId` 标记离开的 leaf 或 `root`，单分支导出可能不包含来源节点，摘要上下文沿 `parentId` 构造。KMP 用独立 kind 保留来源与正文，在投影为用户文本时维持摘要与真实用户 turn 的区别。

Windows 11、Gradle 8.11.1 与 Corretto 17.0.11 上，关闭构建缓存的离线干净构建执行全部 72 项任务，列出七个模块，通过 222 项 JVM 测试。`:pi-session`、`:pi-runtime` 和 `:pi-cli` 在 JBR 11.0.16 下重新通过 130 项测试。两次运行失败、错误和跳过均为 0。

```powershell
.\gradlew.bat --offline :pi-session:jvmTest :pi-cli:test --tests pi.cli.SessionImportTest
.\gradlew.bat --offline clean build projects --no-build-cache
$piRegressionJdk = Join-Path $env:USERPROFILE '.jdks\jbr_dcevm-11.0.16'
.\gradlew.bat --offline --rerun-tasks :pi-session:jvmTest :pi-runtime:jvmTest :pi-cli:test "-Dorg.gradle.java.home=$piRegressionJdk"
```

- 新增 3 项公共回归，验证分支摘要闭合工具批次、缺失结果诊断、切回原意图分支后仍可补齐结果、摘要计量与后续原生压缩，以及完整坏记录保留有效前缀与原文件字节。修复原生压缩校验把任意用户 payload 视作真实 turn 的边界，拒绝只省略分支摘要的伪造计划。
- 新增 3 项 JVM 导入回归，覆盖离开分支与父链 system 的隔离、后续段落补丁、`root` 及导出文件缺失的来源、以分支摘要为压缩切点，以及非法摘要、来源字段和越过摘要的工具结果。格式失败保留源文件，在物理行号报告原因且不发布目标或遗留暂存文件。
- 新增 `pi-v3-branch-summary.jsonl` 与 1 项 CLI 发行包回归。两次独立进程恢复验证父链指令、准确的摘要包裹文本、工具结果未知诊断、宿主工具授权及源文件保护。来源分支的指令、调用、扩展详情及摘要生成用量不进入当前请求。
- 全量测试按模块为 `:pi-ai` 3、`:pi-agent-core` 22、`:pi-provider-http` 19、`:pi-tools` 48、`:pi-session` 55、`:pi-runtime` 23、`:pi-cli` 52 项。阶段 2 真实端点 smoke test 仍等待可用 URL、模型及所需凭据。
- 核对 `settings.gradle.kts`、各模块依赖、版本目录及 `.editorconfig`，七模块与架构描述一致。发行包七个项目 JAR 的 665 个类均为 Java 11 字节码；220 条本地 Markdown 链接（其中 141 条带标题锚点）及 7 个改动 Kotlin 文件的格式检查通过。`pi/` 保持干净，变更范围不含 `.auto-loop/`。

### 第 026 轮验收

运行 `20261204-170038-codex` 第 `026` 轮对照固定提交 `cb4589849c018d39d096ebe8b1ccf61a90579f7c` 的 `packages/coding-agent/docs/session-format.md`、`src/core/session-manager.ts`、`src/core/compaction/compaction.ts` 与 `test/session-manager/build-context.test.ts`。核对完整 system 快照、缺少快照的旧记录、自引用省略全部旧消息、非用户及元数据切点，并确认源格式没有可靠的摘要模型来源。KMP 以 `source=pi_v3` 保存这些差异，原生摘要接口继续要求实际模型和完整用户 turn 切点。

Windows 11、Gradle 8.11.1 与 Corretto 17.0.11 上，关闭构建缓存的离线干净构建执行全部 72 项任务，列出七个模块，通过 215 项 JVM 测试。`:pi-session`、`:pi-runtime` 和 `:pi-cli` 在 JBR 11.0.16 下重新通过 123 项测试。两次运行失败、错误和跳过均为 0。

```powershell
.\gradlew.bat --offline :pi-session:compileKotlinJvm
.\gradlew.bat --offline :pi-session:jvmTest
.\gradlew.bat --offline :pi-cli:test --tests pi.cli.SessionImportTest :pi-runtime:jvmTest
.\gradlew.bat --offline clean build projects --no-build-cache
$piRegressionJdk = Join-Path $env:USERPROFILE '.jdks\jbr_dcevm-11.0.16'
.\gradlew.bat --offline --rerun-tasks :pi-session:jvmTest :pi-runtime:jvmTest :pi-cli:test "-Dorg.gradle.java.home=$piRegressionJdk"
```

- 新增 2 项公共回归，验证自引用摘要仍接受原工具意图的结果、切换 leaf 后的未确认调用，以及非法来源、计数、跨分支切点和原生元数据的坏记录保护。
- 新增 4 项 JVM 导入回归，覆盖完整快照替换、后续具名段落补丁及兄弟分支、无快照时清除旧提示、metadata 切点向保留区映射及空范围、assistant 和 toolResult 切点、工具结果只随可见调用投影、零计数和未知摘要模型。用单个实际用户 turn 验证摘要不成为额外 turn，并验证第二个 turn 后可原生压缩和恢复。非法字段、无效快照和跨分支切点在原行失败，不发布目标文件。
- 新增 `pi-v3-compaction.jsonl` 和 1 项 CLI 发行包回归，导入后经两次独立进程恢复，核对唯一 system 首部、摘要及工具结果、切点前的 `session_recovery`、宿主工具授权和原文件字节与修改时间。历史工具不会执行。
- 全量测试按模块为 `:pi-ai` 3、`:pi-agent-core` 22、`:pi-provider-http` 19、`:pi-tools` 48、`:pi-session` 49、`:pi-runtime` 23、`:pi-cli` 51 项。阶段 2 真实端点 smoke test 仍等待可用 URL、模型及所需凭据。
- 发行包七个项目 JAR 的 662 个类均为 Java 11 字节码。核验 208 条本地 Markdown 链接（其中 126 条带标题锚点），9 个改动 Kotlin 文件通过 UTF-8、缩进、尾空白和结尾换行检查。`pi/` 参考检出保持干净，变更范围不含 `.auto-loop/` 或暂存导入文件。

### 第 025 轮验收

运行 `20261204-170038-codex` 第 `025` 轮对照固定提交 `cb4589849c018d39d096ebe8b1ccf61a90579f7c` 的 `packages/ai/src/types.ts`、`src/utils/transcript.ts`、`src/utils/text.ts`、`test/system-message-replay.test.ts`，以及 `packages/coding-agent/src/core/session-manager.ts`。核对正文累积、具名段落替换与删除、顺序和上游默认将 system 合并到首部的行为。KMP 在 JVM 导入边界合并段落，在公共日志中保存完整 checkpoint；普通原生 system 消息继续追加。Pi 压缩记录的来源快照及切点差异保留为下一切片。

Windows 11、Gradle 8.11.1 与 Corretto 17.0.11 上，关闭构建缓存的离线干净构建执行全部 72 项任务，列出七个模块，通过 208 项 JVM 测试。`:pi-session`、`:pi-runtime` 和 `:pi-cli` 在 JBR 11.0.16 下重新通过 116 项测试。两次运行失败、错误及跳过均为 0。

```powershell
.\gradlew.bat --offline :pi-session:compileKotlinJvm
.\gradlew.bat --offline :pi-session:jvmTest
.\gradlew.bat --offline :pi-cli:test --tests pi.cli.SessionImportTest :pi-runtime:jvmTest
.\gradlew.bat --offline clean build projects --no-build-cache
$piRegressionJdk = Join-Path $env:USERPROFILE '.jdks\jbr_dcevm-11.0.16'
.\gradlew.bat --offline --rerun-tasks :pi-session:jvmTest :pi-runtime:jvmTest :pi-cli:test "-Dorg.gradle.java.home=$piRegressionJdk"
```

- 新增 5 项公共 checkpoint 回归，覆盖替换、清空、兄弟分支、工具意图恢复、压缩前后投影、旧用量失效与新用量接纳、完整坏记录、半写尾行，以及提交前和同步期间的取消。原生日志沿用 schema 1，旧读端遇到新 kind 时保留原文件并报告有效前缀。
- 新增 2 项 JVM 导入回归，验证正文与段落顺序、删除后重新加入、空段落、晚到补丁、无效果的工具声明、元数据父节点与分支隔离。扩充无效段落类型的源行号与未发布目标检查。
- 新增合成夹具 `pi-v3-system-patches.jsonl` 和 1 项 CLI 发行包回归，经导入及两次跨进程恢复核对唯一 system 首部、已确认工具结果、宿主授权工具集合和原文件字节。历史工具未执行。
- 全量测试按模块为 `:pi-ai` 3、`:pi-agent-core` 22、`:pi-provider-http` 19、`:pi-tools` 48、`:pi-session` 43、`:pi-runtime` 23、`:pi-cli` 50 项。阶段 2 真实端点 smoke test 仍等待可用 URL、模型及所需凭据。
- 发行包七个项目 JAR 的 660 个类均为 Java 11 字节码。核验 202 条本地 Markdown 链接（其中 120 条带标题锚点），以及 10 个改动 Kotlin 文件的 UTF-8、缩进、尾空白和结尾换行。

### 第 024 轮验收

运行 `20261204-170038-codex` 第 `024` 轮对照固定提交 `cb4589849c018d39d096ebe8b1ccf61a90579f7c` 的 `packages/ai/src/types.ts`、`packages/agent/src/agent-loop.ts`、`packages/coding-agent/docs/session-format.md`、`src/core/session-manager.ts` 和 `test/session-manager/load-entries.test.ts`。核对工具耗时、消息父链、最后一条树记录选取的分支、元数据映射及导入后的恢复行为，并审查原生日志的格式边界。重新验收提交 `a2ce80c` 中的 Pi v3 导入，用本轮实测记录修复不存在的第 021 轮验收链接，并补齐 CHANGELOG。

Windows 11、Gradle 8.11.1 与 Corretto 17.0.11 上，离线干净构建列出七个模块并通过 200 项 JVM 测试。受影响的 `:pi-ai`、`:pi-provider-http`、`:pi-session`、`:pi-runtime` 和 `:pi-cli` 在 JBR 11.0.16 上重新通过 130 项测试。两次运行失败、错误和跳过均为 0。

```powershell
.\gradlew.bat --offline :pi-session:jvmTest --tests 'pi.session.SessionLogTest' --tests 'pi.session.PiSessionImporterTest' :pi-cli:test --tests 'pi.cli.SessionImportTest'
.\gradlew.bat --offline clean build projects
.\gradlew.bat --offline clean build projects --no-build-cache
$piRegressionJdk = Join-Path $env:USERPROFILE '.jdks\jbr_dcevm-11.0.16'
.\gradlew.bat --offline --rerun-tasks :pi-ai:jvmTest :pi-provider-http:jvmTest :pi-session:jvmTest :pi-runtime:jvmTest :pi-cli:test "-Dorg.gradle.java.home=$piRegressionJdk"
```

- 新增 2 项公共日志回归，验证非法工具参数、对象/数组/标量详情在写入前被拒绝，位置与文件字节保持不变；完整坏记录返回行号和有效前缀，后续半写尾行也保留。合法布尔、null、数字和带引号文本正常往返。
- 新增 1 项 JVM 导入回归，验证工具耗时的正数、零与缺省，扩充非法耗时的源行号及未发布目标检查。发行包导入夹具保留 `durationMs`，通过另一进程恢复所选分支，核对已确认结果、`OUTCOME_UNKNOWN` 反馈及历史工具不执行。
- 全量测试按模块为 `:pi-ai` 3、`:pi-agent-core` 22、`:pi-provider-http` 19、`:pi-tools` 48、`:pi-session` 36、`:pi-runtime` 23、`:pi-cli` 49 项。模块依赖、JVM 11 目标、格式配置与工程入口保持一致。阶段 2 的真实端点 smoke test 仍等待可用 URL、模型及所需凭据。
- 最终关闭构建缓存的干净构建执行全部 72 项任务并通过。发行包七个项目 JAR 的 658 个类均为 Java 11 字节码。核验 219 条本地 Markdown 链接（其中 133 条带标题锚点），以及 6 个改动 Kotlin 文件的 UTF-8、缩进、尾空白和结尾换行。

### 第 020 轮验收

运行 `20261204-105029-codex` 第 `020` 轮对照固定提交 `cb4589849c018d39d096ebe8b1ccf61a90579f7c` 的 `rpc-commands.md`、`rpc-types.ts`、`rpc-mode.ts`、`agent-session-runtime.ts`、`session-manager.ts`、`agent-session-runtime.test.ts` 和 `10470-rpc-session-replacement-start-once.test.ts`。核对 `sessionPath`、回执、切换后使用目标历史，以及替换和旧运行收尾的关系。KMP 在空闲时复用 `--session` 恢复及工作区校验，并在切换成功回执后交付诊断。文档明确了同一路径重新挂接和内存连接切入持久模式的行为。

Windows 11 和 Gradle 8.11.1 上，Corretto 17.0.11 的离线干净构建列出七个模块。Corretto 17.0.11 和 JBR 11.0.16 各通过 191 项 JVM 测试，失败、错误及跳过均为 0。发行包七个项目 JAR 的 644 个类均为 Java 11 字节码。JBR 11 构建报告了弃用提示，Gradle 9 将要求 JVM 17 或更高版本运行 Gradle。

```powershell
$piVerificationJdk = Join-Path $env:USERPROFILE '.jdks\corretto-17.0.11'
.\gradlew.bat --offline :pi-cli:test --tests 'pi.cli.RpcModeTest' :pi-session:jvmTest :pi-runtime:jvmTest "-Dorg.gradle.java.home=$piVerificationJdk"
.\gradlew.bat --offline clean build projects --no-build-cache "-Dorg.gradle.java.home=$piVerificationJdk"
$piRegressionJdk = Join-Path $env:USERPROFILE '.jdks\jbr_dcevm-11.0.16'
.\gradlew.bat --offline --rerun-tasks :pi-ai:jvmTest :pi-agent-core:jvmTest :pi-provider-http:jvmTest :pi-tools:jvmTest :pi-session:jvmTest :pi-runtime:jvmTest :pi-cli:test :pi-cli:installDist "-Dorg.gradle.java.home=$piRegressionJdk"
```

- `RpcModeTest` 通过 21 项用例。4 项新增发行包回归验证活跃分支选择、已确认与未确认工具结果回灌、恢复记录顺序、同工作区校验、打开失败后的继续与重试、同路径重开后的写入与退出码、内存会话切换，以及管道关闭和跨进程恢复。既有活动运行、提示前摘要和显式摘要用例增验忙碌期间的切换拒绝。
- 用 JBR 11 的 `java.exe -cp '.\pi-cli\build\install\kmp-pi\lib\*' pi.cli.MainKt --mode rpc` 直接启动发行包。先以 `--new-session` 准备目标日志及半写尾行，再从另一个会话依次发送 `get_state`、`switch_session` 和 `get_state`，核对目标 ID、截尾字节数和 stdin EOF 退出。用第三个进程以 `--session` 打开目标后，状态与切换结果一致。
- `:pi-cli` 通过 47 项测试。`:pi-ai`、`:pi-agent-core`、`:pi-provider-http`、`:pi-tools`、`:pi-session` 和 `:pi-runtime` 分别通过 3、22、19、48、29、23 项。阶段 2 真实端点 smoke test 等待可用 URL、模型和所需凭据。
- 核验 195 条本地 Markdown 链接，其中 112 条带标题锚点。核对固定提交中的 7 个上游路径，以及 3 个改动的 Kotlin 文件的 UTF-8、缩进和结尾换行。

### 第 019 轮验收

运行 `20261204-105029-codex` 第 `019` 轮对照固定提交 `cb4589849c018d39d096ebe8b1ccf61a90579f7c` 的 `rpc-commands.md`、`rpc-mode.ts`、`agent-session-runtime.ts`、`session-manager.ts`、`agent-session-runtime.test.ts` 和 `rpc-replacement-diagnostics.test.ts`。核对空历史、持久策略、请求 ID、`get_state` 和 `data.cancelled`。KMP 在连接空闲后接纳命令，并在发布新会话前同步写入新日志。上游 `parentSession` 与生命周期钩子属于后续兼容范围。

Windows 11 和 Gradle 8.11.1 上，Corretto 17.0.11 离线干净构建列出七个模块。Corretto 17.0.11 与 JBR 11.0.16 各通过 187 项 JVM 测试，失败、错误和跳过均为 0。发行包七个项目 JAR 的 640 个类均为 Java 11 字节码。

```powershell
$piVerificationJdk = Join-Path $env:USERPROFILE '.jdks\corretto-17.0.11'
.\gradlew.bat --offline :pi-cli:test --tests 'pi.cli.RpcModeTest' :pi-session:jvmTest :pi-runtime:jvmTest "-Dorg.gradle.java.home=$piVerificationJdk"
.\gradlew.bat --offline clean build projects --no-build-cache "-Dorg.gradle.java.home=$piVerificationJdk"
$piRegressionJdk = Join-Path $env:USERPROFILE '.jdks\jbr_dcevm-11.0.16'
.\gradlew.bat --offline --rerun-tasks :pi-ai:jvmTest :pi-agent-core:jvmTest :pi-provider-http:jvmTest :pi-tools:jvmTest :pi-session:jvmTest :pi-runtime:jvmTest :pi-cli:test :pi-cli:installDist "-Dorg.gradle.java.home=$piRegressionJdk"
```

- `RpcModeTest` 通过 17 项用例。新增发行包回归覆盖同目录首条日志记录、历史隔离、模型与工具配置复用、跨进程恢复、内存会话重置、`parentSession` 参数错误、EOF 排空，以及文件目录暂不可用时沿原会话继续并重试。
- 扩充活动运行、提示前摘要和显式摘要的忙碌回归。日志写入失败后可开始新对话，进程仍以 `1` 报告故障。Windows 目录归属断言比较实际文件位置，覆盖长路径与 8.3 路径指向同一目录的情形。
- 用 JBR 11 的 `java.exe -cp '.\pi-cli\build\install\kmp-pi\lib\*' pi.cli.MainKt --mode rpc` 直接启动发行包，在一次 stdin 管道提交 `get_state`、`new_session` 和 `get_state`，验证新 ID、已同步的 header 与 EOF 退出。另起进程用 `--session` 打开新路径并核对状态。
- `:pi-cli` 通过 43 项测试。`:pi-ai`、`:pi-agent-core`、`:pi-provider-http`、`:pi-tools`、`:pi-session` 和 `:pi-runtime` 分别通过 3、22、19、48、29、23 项。阶段 2 真实端点 smoke test 等待可用 URL、模型和所需凭据。
- 核验 185 条本地 Markdown 链接，其中 102 条带标题锚点。核对固定上游的 6 个引用路径及 4 个改动的 Kotlin 文件的 UTF-8、缩进和结尾换行。

### 第 018 轮验收

运行 `20261204-105029-codex` 第 `018` 轮对照固定提交 `cb4589849c018d39d096ebe8b1ccf61a90579f7c` 的 `rpc-commands.md`、`rpc-mode.ts`、`agent-session.ts`，以及 `7150-rpc-prompt-during-compaction.test.ts`、`7253-manual-compact-during-response.test.ts` 和 `7048-compaction-truncated-summary.test.ts`。核对命令 ID、摘要回执字段、压缩期间的提示互斥、取消和截断保护。上游手动压缩会先取消活动回复。KMP 保留 `AgentSession.compact` 的空闲前提，使用配置窗口和完整用户 turn 切点，回执明确区分 `applied` 与 `skipped`。同时核对已实现模块的直接依赖、JVM 目标、工具结果与取消路径及对应规格。

Windows 11 和 Gradle 8.11.1 上，Corretto 17.0.11 的离线干净构建列出七个模块。Corretto 17.0.11 与 JBR 11.0.16 各通过 184 项 JVM 测试，失败、错误和跳过均为 0。发行包中七个项目 JAR 的 636 个类均为 Java 11 字节码。

```powershell
$piVerificationJdk = Join-Path $env:USERPROFILE '.jdks\corretto-17.0.11'
.\gradlew.bat --offline :pi-cli:test --tests 'pi.cli.RpcModeTest' :pi-session:jvmTest :pi-runtime:jvmTest "-Dorg.gradle.java.home=$piVerificationJdk"
.\gradlew.bat --offline clean build projects --no-build-cache "-Dorg.gradle.java.home=$piVerificationJdk"
$piRegressionJdk = Join-Path $env:USERPROFILE '.jdks\jbr_dcevm-11.0.16'
.\gradlew.bat --offline --rerun-tasks :pi-ai:jvmTest :pi-agent-core:jvmTest :pi-provider-http:jvmTest :pi-tools:jvmTest :pi-session:jvmTest :pi-runtime:jvmTest :pi-cli:test :pi-cli:installDist "-Dorg.gradle.java.home=$piRegressionJdk"
```

- `RpcModeTest` 通过 14 项用例。新增发行包用例覆盖摘要落盘、预算内跳过、从摘要重启、窗口前提、`abort` 与 EOF 取消、截断摘要和写入锁冲突。扩充活动运行与提示前摘要用例，确认忙碌时原运行或待接纳提示继续由其宿主控制。
- 可暂停的存储夹具验证写入开始后的取消。原 `compact` 回执先交付已提交摘要，`abort` 随后确认。`:pi-session` 的分支回归核对所选 leaf 与空分支。JBR 11 直接启动发行包，空日志返回 `skipped`，状态查询正常，stdin EOF 后返回 `0`。
- `:pi-cli` 通过 40 项测试。`:pi-ai`、`:pi-agent-core`、`:pi-provider-http`、`:pi-tools`、`:pi-session` 和 `:pi-runtime` 分别通过 3、22、19、48、29、23 项。阶段 2 真实端点 smoke test 等待可用 URL、模型和所需凭据。
- 核验 188 条本地 Markdown 链接，其中 102 条带标题锚点。核对固定上游的 24 个引用路径及七个改动的 Kotlin 文件的 UTF-8、缩进和结尾换行。

### 第 017 轮验收

运行 `20261204-105029-codex` 第 `017` 轮对照固定提交 `cb4589849c018d39d096ebe8b1ccf61a90579f7c` 的 `rpc-commands.md`、`rpc-mode.ts`、`agent-session.ts`、`rpc-prompt-response-semantics.test.ts` 和 `agent-session-queue.test.ts`，核对 `started`、`queued` 的回执语义、队列消费顺序和待处理计数。KMP 使用已接纳的运行 ID，按内核已有的单条 FIFO 消费语义交付输入，并通过 `agent_settled.pendingInputs` 返回取消或故障时仍在队列中的文本。阶段 3 的入口链接指向本轮验收记录。

Windows 11 与 Gradle 8.11.1 上，Corretto 17.0.11 完成离线干净构建并列出七个模块。Corretto 17.0.11 与 JBR 11.0.16 各通过 179 项 JVM 测试，失败、错误和跳过均为 0。发行包中七个项目 JAR 的 627 个类均为 Java 11 字节码。

```powershell
$piVerificationJdk = Join-Path $env:USERPROFILE '.jdks\corretto-17.0.11'
.\gradlew.bat --offline :pi-cli:test --tests 'pi.cli.RpcModeTest' "-Dorg.gradle.java.home=$piVerificationJdk"
.\gradlew.bat --offline clean build projects --no-build-cache "-Dorg.gradle.java.home=$piVerificationJdk"
$piRegressionJdk = Join-Path $env:USERPROFILE '.jdks\jbr_dcevm-11.0.16'
.\gradlew.bat --offline --rerun-tasks :pi-ai:jvmTest :pi-agent-core:jvmTest :pi-provider-http:jvmTest :pi-tools:jvmTest :pi-session:jvmTest :pi-runtime:jvmTest :pi-cli:test :pi-cli:installDist "-Dorg.gradle.java.home=$piRegressionJdk"
$piJava11 = Join-Path $piRegressionJdk 'bin\java.exe'
'{"id":"state-java11","type":"get_state"}' |
    & $piJava11 -cp '.\pi-cli\build\install\kmp-pi\lib\*' pi.cli.MainKt --mode rpc --endpoint 'http://127.0.0.1:1/v1/chat/completions' --model 'fixture-model' --cwd '.'
```

- `RpcModeTest` 的 9 项回归包含 2 项新增发行包用例。持久会话验证两条队列的 FIFO、工具反馈先于下一条 steering、follow-up 等待工具收尾，以及消息进入 turn 时才持久化。内存会话验证模型失败后的未消费输入交还及下一运行的历史。
- 扩充已有用例，覆盖无效命令参数、空闲与提示接纳期间的入队拒绝、活动运行取消时的队列交还，以及跨进程恢复保留已提交消息。JBR 11 启动发行包后，`get_state` 回显请求 ID、报告空队列，并在 stdin EOF 时正常退出。
- `:pi-cli` 共通过 35 项测试。`:pi-ai`、`:pi-agent-core`、`:pi-provider-http`、`:pi-tools`、`:pi-session` 和 `:pi-runtime` 分别通过 3、22、19、48、29、23 项。阶段 2 真实端点 smoke test 等待可用 URL、模型和所需凭据。
- 核验 164 条本地 Markdown 链接，其中 81 条带标题锚点。3 个改动的 Kotlin 文件通过 UTF-8、缩进和结尾换行检查。

### 第 013 轮验收

运行 `20261203-165451-codex` 第 `013` 轮读取固定提交 `cb4589849c018d39d096ebe8b1ccf61a90579f7c` 的 `agent-session.ts`、`compaction.md`、`json.md`、`agent-session-auto-compaction-queue.test.ts` 及压缩取消与会话收尾回归。KMP 复用提示前检查顺序和 `agent_end` 至 `agent_settled` 的事件边界，以宿主提供的预算检查已提交历史，并沿完整用户 turn 选择切点。

Windows 11 与 Gradle 8.11.1 上，Corretto 17.0.11 的离线干净构建列出七个模块。Corretto 17.0.11 与 JBR 11.0.16 各通过 170 项 JVM 测试，失败、错误及跳过均为 0。发行包七个项目 JAR 的 587 个类均为 Java 11 字节码。

```powershell
.\gradlew.bat --offline :pi-runtime:compileKotlinJvm :pi-cli:compileKotlin
.\gradlew.bat --offline :pi-runtime:jvmTest :pi-cli:test --tests pi.cli.SessionModeTest
.\gradlew.bat --offline clean build projects --no-build-cache
$piRegressionJdk = Join-Path $env:USERPROFILE '.jdks\jbr_dcevm-11.0.16'
.\gradlew.bat --offline --rerun-tasks :pi-ai:jvmTest :pi-agent-core:jvmTest :pi-provider-http:jvmTest :pi-tools:jvmTest :pi-session:jvmTest :pi-runtime:jvmTest :pi-cli:test :pi-cli:installDist "-Dorg.gradle.java.home=$piRegressionJdk"
```

- `:pi-runtime` 的 23 项测试包含 8 项新回归，核对预算与切点、摘要先于新提示提交、摘要失败与模型中止后的提示回退、提交方及挂接作用域取消、摘要提交期间取消、写入失败，以及队列和日志收尾后的事件顺序。
- `:pi-cli` 的 26 项测试包含 3 项新发行包子进程回归。用本地 SSE 验证持久会话自动压缩、截断摘要回退和摘要写入锁冲突，并覆盖 `--context-window` 参数错误。正常 JSONL 在 `agent_end` 之后仅输出一次 `agent_settled`。`:pi-ai`、`:pi-agent-core`、`:pi-provider-http`、`:pi-tools` 和 `:pi-session` 分别通过 3、22、19、48、29 项测试。
- 用 JBR 11 启动安装分发包的 `kmp-pi.bat --help`，确认 `--context-window` 已出现在帮助中。核验 161 条本地 Markdown 链接，其中 75 条带标题锚点，并检查 8 个改动的 Kotlin 文件格式。
- 阶段 2 真实端点 smoke test 等待可用 URL、模型和所需凭据。

### 第 012 轮验收

运行 `20261203-165451-codex` 第 `012` 轮读取固定提交 `cb4589849c018d39d096ebe8b1ccf61a90579f7c` 的 `compaction.md`、`compaction.ts`、`session-manager.ts` 及会话投影、截断摘要、压缩期间提示和取消回归。KMP 沿用追加摘要、最近摘要投影和失败保护，切点保持在完整用户 turn 边界。

Windows 11 与 Gradle 8.11.1 上，Corretto 17.0.11 的离线干净构建列出七个模块。Corretto 17.0.11 和 JBR 11.0.16 各通过 159 项 JVM 测试，失败、错误及跳过均为 0。发行包七个项目 JAR 的 563 个类均以 Java 11 为目标。

```powershell
.\gradlew.bat --offline :pi-agent-core:jvmTest :pi-session:jvmTest :pi-runtime:jvmTest :pi-cli:test --tests pi.cli.SessionModeTest
.\gradlew.bat --offline clean build projects --no-build-cache
$piRegressionJdk = Join-Path $env:USERPROFILE '.jdks\jbr_dcevm-11.0.16'
.\gradlew.bat --offline --rerun-tasks :pi-ai:jvmTest :pi-agent-core:jvmTest :pi-provider-http:jvmTest :pi-tools:jvmTest :pi-session:jvmTest :pi-runtime:jvmTest :pi-cli:test :pi-cli:installDist "-Dorg.gradle.java.home=$piRegressionJdk"
```

- `:pi-session` 的 29 项测试覆盖同 leaf 不同序号的计划冲突、切点及分支校验、重复压缩、计量前缀重置、半写摘要修复和完整坏记录诊断。恢复旧分支和摘要分支均保留对应的工具关联。
- `:pi-runtime` 的 15 项测试验证摘要输入和模型来源、普通提示与压缩互斥、生成失败后继续、关闭挂接作用域、计划失效，以及进入写入阶段后取消仍完成提交。压缩成功后，新请求和内核快照使用同一投影。
- `:pi-cli` 的 23 项测试包含已压缩日志的进程恢复夹具。本地 SSE 请求只回放摘要和保留的工具批次，JSONL 恢复记录同时报告切点前后的未确认调用。`:pi-ai`、`:pi-agent-core`、`:pi-provider-http` 和 `:pi-tools` 分别通过 3、22、19、48 项测试。
- 核验 150 条本地 Markdown 链接，其中 64 条带标题锚点，并检查 13 个改动的 Kotlin 文件的 UTF-8、缩进和结尾换行。
- 阶段 2 真实端点 smoke test 等待可用 URL、模型和所需凭据。

### 第 011 轮验收

运行 `20261203-165451-codex` 第 `011` 轮读取固定提交 `cb4589849c018d39d096ebe8b1ccf61a90579f7c` 的 `compaction.md`、`compaction.ts`、`compaction.test.ts` 和 `8328-zero-usage-auto-compaction.test.ts`。对照最近有效用量、估算回退与工具批次关联。KMP 以完整用户 turn 为界，并用挂接范围约束可采用的 provider 用量。

Windows 11 与 Gradle 8.11.1 上，Corretto 17.0.11 的离线干净构建列出七个模块。Corretto 17.0.11 和 JBR 11.0.16 各通过 148 项 JVM 测试，失败、错误及跳过均为 0。七个 JVM JAR 的 538 个类均以 Java 11 为目标。

```powershell
$piBuildJdk = Join-Path $env:USERPROFILE '.jdks\corretto-17.0.11'
.\gradlew.bat --offline :pi-session:jvmTest :pi-runtime:jvmTest "-Dorg.gradle.java.home=$piBuildJdk"
.\gradlew.bat --offline clean build projects --no-build-cache "-Dorg.gradle.java.home=$piBuildJdk"
$piRegressionJdk = Join-Path $env:USERPROFILE '.jdks\jbr_dcevm-11.0.16'
.\gradlew.bat --offline --rerun-tasks :pi-ai:jvmTest :pi-agent-core:jvmTest :pi-provider-http:jvmTest :pi-tools:jvmTest :pi-session:jvmTest :pi-runtime:jvmTest :pi-cli:test :pi-cli:installDist "-Dorg.gradle.java.home=$piRegressionJdk"
```

- `:pi-session` 的 26 项测试覆盖用量优先级、缺失或部分分量回退、缓存计量、输出预留和 schema 压力，以及活跃分支、完整 turn、处于批次内的 system 消息和重复工具 ID 的切点。其中上下文预算与切点为新增的 8 项公共测试。
- `:pi-runtime` 的 8 项测试验证当前注册表与挂接用量、配置切换后的回退，以及强制终止 JVM 子进程后对已确认和未确认工具结果的恢复规划。计划前后日志字节一致，跨进程恢复可继续提交。
- `:pi-ai`、`:pi-agent-core`、`:pi-provider-http`、`:pi-tools` 和 `:pi-cli` 分别通过 3、22、19、48、22 项 JVM 测试。阶段 2 真实端点 smoke test 等待可用 URL、模型和所需凭据。
- 核验 144 条本地 Markdown 链接，其中 58 条带标题锚点，并检查 9 个 Kotlin 文件的 UTF-8、缩进及结尾换行。

### 第 010 轮验收

运行 `20261203-145922-codex` 第 `010` 轮读取固定提交 `cb4589849c018d39d096ebe8b1ccf61a90579f7c` 的 `cli/args.ts`、`main.ts`、`session-manager.ts`、`print-mode.ts`、`session-format.md`、`json.md` 和 `print-mode-session-start-events.test.ts`。核对按路径选择既有会话、首条 JSONL 会话头及后续事件顺序。KMP 使用显式路径创建或续跑，并在恢复前校验工作区。

Windows 11 与 Gradle 8.11.1 上，Corretto 17.0.11 完成离线干净构建并列出七个模块。Corretto 17.0.11 和 JBR 11.0.16 各通过 139 项 JVM 测试，失败、错误和跳过均为 0。七个项目 JAR 的字节码均为 Java 11。

```powershell
$piBuildJdk = Join-Path $env:USERPROFILE '.jdks\corretto-17.0.11'
.\gradlew.bat --offline :pi-cli:compileKotlin "-Dorg.gradle.java.home=$piBuildJdk"
.\gradlew.bat --offline :pi-session:jvmTest :pi-runtime:jvmTest :pi-cli:test --tests 'pi.cli.SessionModeTest' "-Dorg.gradle.java.home=$piBuildJdk"
.\gradlew.bat --offline clean build projects --no-build-cache "-Dorg.gradle.java.home=$piBuildJdk"
$piRegressionJdk = Join-Path $env:USERPROFILE '.jdks\jbr_dcevm-11.0.16'
.\gradlew.bat --offline --rerun-tasks :pi-ai:jvmTest :pi-agent-core:jvmTest :pi-provider-http:jvmTest :pi-tools:jvmTest :pi-session:jvmTest :pi-runtime:jvmTest :pi-cli:test :pi-cli:installDist "-Dorg.gradle.java.home=$piRegressionJdk"
```

- `:pi-cli` 通过 22 项测试，其中 5 项持久会话用例使用发行包子进程与本地 SSE。覆盖 print 创建并由 JSONL 进程续跑、跨进程复用会话头和已确认工具结果、强制终止后的提示恢复、半写尾行修复和活跃分支的 `OUTCOME_UNKNOWN` 反馈、工作区绑定、无效日志，以及写入故障后的 JSONL 收尾和退出码。
- 同一 `kmp-pi.bat` 发行包分别用 Corretto 17 和 JBR 11 新建并恢复会话。两次运行的 JSONL 会话头一致，UTF-8 回答、历史内容及收尾事件符合预期。
- `:pi-ai`、`:pi-agent-core`、`:pi-provider-http`、`:pi-tools`、`:pi-session` 和 `:pi-runtime` 分别通过 3、22、19、48、18、7 项 JVM 测试。阶段 2 真实端点 smoke test 等待可用 URL、模型和所需凭据。
- 核验 138 条本地 Markdown 链接，其中 52 条带锚点，并检查 7 个改动的 Kotlin 与 Gradle Kotlin DSL 文件的格式。

### 第 009 轮验收

运行 `20261203-145922-codex` 第 `009` 轮读取固定提交 `cb4589849c018d39d096ebe8b1ccf61a90579f7c` 的 `agent-loop.ts`、`agent-session.ts`、`session-manager.ts`、`transform-messages.ts` 与会话事件收尾回归 `1717-2113-agent-session-event-settlement.test.ts`。核对工具执行前的助手提交、工具结果的消息顺序、活跃分支投影及运行结束后的稳定态。Kotlin 通过内核等待日志写入保持顺序，保留供宿主独立订阅的事件流。

在 Windows 11 和 Gradle 8.11.1 上，Corretto 17.0.11 完成离线干净构建并列出七个模块。Corretto 17.0.11 与 JBR 11.0.16 各通过 134 项 JVM 测试，失败、错误和跳过均为 0。七个项目 JAR 的字节码均为 Java 11。

```powershell
$piBuildJdk = Join-Path $env:USERPROFILE '.jdks\corretto-17.0.11'
.\gradlew.bat --offline :pi-agent-core:jvmTest :pi-session:jvmTest :pi-runtime:jvmTest "-Dorg.gradle.java.home=$piBuildJdk"
.\gradlew.bat --offline clean build projects --no-build-cache "-Dorg.gradle.java.home=$piBuildJdk"
$piRegressionJdk = Join-Path $env:USERPROFILE '.jdks\jbr_dcevm-11.0.16'
.\gradlew.bat --offline --rerun-tasks :pi-ai:jvmTest :pi-agent-core:jvmTest :pi-provider-http:jvmTest :pi-tools:jvmTest :pi-session:jvmTest :pi-runtime:jvmTest :pi-cli:test :pi-cli:installDist "-Dorg.gradle.java.home=$piRegressionJdk"
```

- `:pi-runtime` 的 6 项公共测试覆盖意图和结果的写入等待、日志冲突和写入失败、取消期间已完成结果与助手草稿的提交、队列与活跃分支选择，以及同一运行时后续提示的恢复投影。
- JVM 子进程在第二个工具产生副作用后被强制终止。重新打开日志后，第一个工具的结果仍可读取，第二个及尚未开始的第三个调用投影为 `OUTCOME_UNKNOWN`。新提示成功生成答复，工具副作用记录保持原顺序和数量。
- `:pi-ai`、`:pi-agent-core`、`:pi-provider-http`、`:pi-tools`、`:pi-session` 和 `:pi-cli` 分别通过 3、22、19、48、18、17 项 JVM 测试。阶段 2 真实端点 smoke test 等待可用 URL、模型及所需凭据。
- 核验 129 条本地 Markdown 链接、其中 43 个锚点，以及 11 个改动的 Kotlin 与 Gradle Kotlin DSL 文件的空白格式。

### 第 008 轮验收

运行 `20261203-145922-codex` 第 `008` 轮对照固定提交 `cb4589849c018d39d096ebe8b1ccf61a90579f7c` 的 `session-manager.ts`、`test/session-manager/build-context.test.ts` 和 `transform-messages.ts`，核对父链选取、缺失结果补齐、system 消息延后，以及 `Aborted`、`Error` 回复的上下文过滤。实现审查确认 `:pi-session` 在公共层生成模型历史与未确认调用，宿主侧的实际执行接线属于下一切片。

在 Windows 11 和 Gradle 8.11.1 上，Corretto 17.0.11 完成离线干净构建并列出六个模块。Corretto 17.0.11 与 JBR 11.0.16 各通过 127 项 JVM 测试，失败、错误与跳过均为 0。六个项目 JAR 的字节码均为 Java 11。

```powershell
$piBuildJdk = Join-Path $env:USERPROFILE '.jdks\corretto-17.0.11'
.\gradlew.bat --offline :pi-session:jvmTest "-Dorg.gradle.java.home=$piBuildJdk"
.\gradlew.bat --offline clean build projects --no-build-cache "-Dorg.gradle.java.home=$piBuildJdk"
$piRegressionJdk = Join-Path $env:USERPROFILE '.jdks\jbr_dcevm-11.0.16'
.\gradlew.bat --offline --rerun-tasks :pi-ai:jvmTest :pi-agent-core:jvmTest :pi-provider-http:jvmTest :pi-tools:jvmTest :pi-session:jvmTest :pi-cli:test :pi-cli:installDist "-Dorg.gradle.java.home=$piRegressionJdk"
```

- `:pi-session` 的 14 项公共测试和 4 项 JVM 测试通过。新增夹具覆盖意图与结果往返、可变输入隔离、无效关联与损坏诊断、同一调用 ID 在分支和批次中的关联、旧日志追加、投影结果顺序及半写结果恢复。
- 临时文件测试恢复到已同步的意图，投影报告 `OUTCOME_UNKNOWN`。会话文件仅移除半写尾行，工具目标文件保持原样。
- `:pi-ai`、`:pi-agent-core`、`:pi-provider-http`、`:pi-tools`、`:pi-cli` 分别通过 3、22、19、48、17 项 JVM 测试。阶段 2 真实端点验收等待 URL、模型和所需凭据。
- 核验 119 条本地 Markdown 链接及其文档锚点，8 个改动的 Kotlin 文件通过 `.editorconfig` 空白检查。

### 第 007 轮验收

运行 `20261203-145922-codex` 第 `007` 轮读取固定提交 `cb4589849c018d39d096ebe8b1ccf61a90579f7c`，核对当前 leaf 作为父节点、沿父链还原分支以及清空 leaf 后创建新根的行为。KMP 以 `set_leaf` 持久化分支选择。代码审查确认 `:pi-session` 直接依赖 `:pi-ai`，文件锁与同步写入位于 `jvmMain`。

Windows 11 / Gradle 8.11.1 下，Corretto 17.0.11 的离线干净构建与六模块清单通过。Corretto 17.0.11 和 JBR 11.0.16 各通过 120 项 JVM 测试，失败、错误与跳过均为 0。六个项目 JAR 的字节码目标均为 Java 11。

```powershell
$piBuildJdk = Join-Path $env:USERPROFILE '.jdks\corretto-17.0.11'
.\gradlew.bat --offline :pi-session:jvmTest "-Dorg.gradle.java.home=$piBuildJdk"
.\gradlew.bat --offline clean build projects --no-build-cache "-Dorg.gradle.java.home=$piBuildJdk"
$piRegressionJdk = Join-Path $env:USERPROFILE '.jdks\jbr_dcevm-11.0.16'
.\gradlew.bat --offline --rerun-tasks :pi-ai:jvmTest :pi-agent-core:jvmTest :pi-provider-http:jvmTest :pi-tools:jvmTest :pi-session:jvmTest :pi-cli:test :pi-cli:installDist "-Dorg.gradle.java.home=$piRegressionJdk"
```

- `SessionLogTest` 的 8 项公共测试覆盖跨记录连续序号、活跃分支切换与新根恢复、缺省工具耗时、快照集合隔离、半写尾行、损坏与未来 schema、部分写入后的重试，以及竞争与提交期间的取消。
- `JvmSessionStorageTest` 的 3 项 JVM 测试使用临时文件验证跨读缓冲区的 UTF-8 与 CRLF 恢复、精确截尾、同时写入时单条提交、过期句柄拒写、文件锁，以及重复创建保留原 header。
- 既有的 `:pi-ai`、`:pi-agent-core`、`:pi-provider-http`、`:pi-tools`、`:pi-cli` 分别通过 3、22、19、48、17 项 JVM 测试。阶段 2 真实端点验收等待端点、模型和所需凭据。

### 阶段整体验收

```sh
./gradlew :pi-session:jvmTest :pi-runtime:jvmTest :pi-cli:test
```

- 重启后恢复相同活跃分支和上下文。验证分支切换、半写尾行、重复 ID、竞争写入及中段损坏。
- 导入固定上游格式的 Pi v3 树，核对源文件保护、活跃分支、system 段落补丁及 checkpoint 清空、工具结果配对和跨进程回灌。验证自定义消息的展示与模型可见性、JSON 详情、空正文、父链提示和工具批次，不将其计作真实用户 turn。验证分支摘要的来源标记、父链提示、包裹文本、工具批次闭合和真实用户 turn 切点。验证压缩的完整快照与后续段落补丁、元数据及工具批次内切点、自引用、来源未知、再次原生压缩和切点前的恢复诊断。原生切点仅计入当前投影的真实 turn。验证 checkpoint 的分支、压缩及取消边界，变更前的用量须回退估算。无效或暂不支持的记录须报告源路径与行号。
- 从含执行意图的中断日志恢复，核对工具不会在打开时执行，用户能看到未确认结果。
- 验证模型变更记录沿父链恢复、不受压缩和编辑影响，不产生消息、turn 或工具批次边界，旧用量回退估算。非法模型字段保留源文件和有效前缀；实际请求模型继续由宿主决定。验证运行时空闲切换的日志与配置发布顺序、provider 与预算替换、提示和压缩互斥、最终写入及取消边界、结果未知时重新打开，以及切换后重新采用有效用量。
- 按模型窗口、输出预留和有效工具定义计量上下文，验证无用量、分支回退及超限时完整用户 turn 的切点。
- 压缩后的下一次请求保留完整工具关联，切换到其他分支能使用对应分支上下文。
- 在提示接纳前验证自动压缩的摘要提交、失败回退与取消，观察 `RunEnded` 后的唯一 `SessionSettled` 以及该事件对应的队列和持久状态。
- 启动 CLI 子进程，交错发出带 ID 的提示、入队、显式压缩、新建及切换会话、取消与状态查询命令，验证响应关联、事件顺序、队列交付与恢复、摘要提交与跳过、会话身份与历史隔离、切换后的活跃分支与恢复诊断、错误时沿原会话继续，以及取消和退出。
- 持久 RPC 查询验证全部原始条目、稳定 ID 游标、控制记录排除和同一快照的 leaf；会话内选择验证显式 null、已有及未知节点、重复选择、原始记录保护、摘要及编辑重新投影、恢复诊断顺序、宿主模型与运行 ID、忙碌拒绝、冲突重开及 EOF 排空。
