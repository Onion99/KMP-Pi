# 阶段 6 · 兼容性与发布验证

以 [蓝图固定的 TypeScript 版本](../../designs/kmp-pi-architecture.md) 为兼容参考，验证阶段 1–5 已交付的行为。维护夹具来源、测试结果、平台能力和已知差异。

## 兼容性矩阵

| 契约 | 基线 | 对照用例 |
| --- | --- | --- |
| Agent | `packages/agent/test/agent-loop.test.ts` | 多轮工具、同名不同 ID、steering / follow-up、失败和取消。比较事件顺序和下轮请求。 |
| 终止回复与 provider 清理 | `packages/agent/src/agent-loop.ts` 的 `streamAssistantResponse` 首个终止回复语义 | KMP 在收到 `Finished` 时捕获回复，再等待结构化协程及流清理；清理期间取消或异常不覆盖正文、停止原因、用量与调用。取消阻止工具执行，运行与会话收尾等待意图写入，恢复以 `OUTCOME_UNKNOWN` 闭合缺失结果。3 项内核及 1 项运行时回归覆盖资源清理、子协程、所有停止原因、模型切换后的意图和恢复请求。 [本轮验收](03-sessions-context-rpc.md#2026-12-05-终止回复清理边界验收) |
| 工具 | `packages/coding-agent/src/core/tools/` | 读写和编辑语义、冲突或截断结果、同一平台 shell 的退出与资源回收。 |
| Pi JSONL v3 导入 | `packages/coding-agent/docs/session-format.md`、`packages/coding-agent/docs/message-types.md`、`packages/coding-agent/src/core/session-manager.ts`、`packages/coding-agent/test/session-manager/load-entries.test.ts` | 合成 v3 夹具核对最后一条树记录选择的分支、已确认工具结果及缺失结果诊断，保留可选的非负整数工具耗时，验证新日志可跨进程恢复。图像、非文本上下文编辑等暂不兼容的记录及非法耗时报告源路径和行号，并保留原文件。 [导入契约](03-sessions-context-rpc.md#pi-jsonl-v3-导入) · [耗时验收](03-sessions-context-rpc.md#第-024-轮验收) |
| 显式模型选择记录 | `packages/coding-agent/docs/session-format.md` 的 `ModelChangeEntry`、`src/core/session-manager.ts` 的 `appendModelChange` 和模型投影、`test/session-manager/build-context.test.ts` | 合成夹具覆盖模型字段、来源 ID 与父链、分支和新根、压缩切点与编辑、透明工具关联、用量失效、取消及坏记录保护。KMP 的 `lastModelChange` 只表示最后一次显式选择，与上游可被 assistant 来源覆盖的 `model` 含义不同；实际请求仍由宿主选择。公共、JVM 与 CLI 分支恢复回归均通过，发行包夹具已在本轮全量离线构建补跑。 [补跑验收](03-sessions-context-rpc.md#2026-12-05-终止回复清理边界验收) [记录契约](03-sessions-context-rpc.md#模型变更记录) · [本轮验收](03-sessions-context-rpc.md#2026-12-05-模型变更记录验收) |
| 运行时模型切换 | `packages/coding-agent/src/core/agent-session.ts` 的 `setModel` | KMP 宿主在空闲时显式提供 provider、模型和预算，日志同步后发布同一配置。省略预算关闭自动压缩；默认摘要在接纳锁内读取配置。12 项公共回归覆盖工具循环、用量、预算、并发互斥、最终写入、取消、冲突、I/O、结果未知后的重新挂接及清理期间取消后保留意图。鉴权及资源生命周期留给宿主，重新挂接不自动使用元数据，RPC 已接通预配置目录和空闲切换。JDK 11 和 21 回归通过。 [切换契约](03-sessions-context-rpc.md#运行时模型切换) · [本轮验收](03-sessions-context-rpc.md#2026-12-05-运行时模型切换验收) |
| 上下文文本编辑 | `packages/coding-agent/src/core/session-manager.ts` 的 `appendContextEdit`、`projectContextEntry`、`buildSessionProjection`，以及 `test/session-context-edit.test.ts` | 合成夹具验证最后编辑优先、null 省略与空文本、父链和压缩范围、角色与元数据保留、编辑前用量失效及可见 turn 规划。KMP 将文本块以 LF 合并，只支持文本替换；编辑不关闭原始工具意图，模型配对按可见调用过滤结果，恢复诊断保留未编辑的落盘语义。会话与运行时回归在 JDK 11 和 21 通过，CLI 两次独立进程恢复夹具已在本轮全量离线构建补跑通过。 [补跑验收](03-sessions-context-rpc.md#2026-12-05-终止回复清理边界验收) [编辑契约](03-sessions-context-rpc.md#上下文编辑) · [验证与环境限制](03-sessions-context-rpc.md#2026-12-05-上下文编辑验收) |
| 编辑与旧日志工具归属 | 同上，另参照 `packages/ai/src/api/transform-messages.ts` 的工具批次闭合 | KMP 保留被省略 user、assistant 和自定义消息的原批次边界，旧 `message` 结果不能因复用调用 ID 而确认其他批次。省略首个有效结果不提升后续重复结果，错名结果不占用调用。合成回归覆盖原始记录保护、分支重选、Pi 压缩保留区、重新打开及 `AgentSession` 的下一次模型请求；隐藏消息不计为新 turn。此项为 KMP 的旧日志配对策略。 [本轮验收](03-sessions-context-rpc.md#2026-12-05-省略消息的工具批次验收) |
| Pi 压缩导入 | `packages/coding-agent/src/core/session-manager.ts` 的 `buildContextEntries`、`sessionEntryToContextMessages`、`appendCompaction`，以及 `test/session-manager/build-context.test.ts` | 合成夹具验证完整 system 快照、缺省时清除旧提示、快照后的段落补丁、祖先及自引用切点、元数据切点向保留区映射、未知摘要模型和零计数。KMP 只回放可见调用对应的结果，完整分支仍提供恢复诊断；后续原生压缩按完整用户 turn 规划，摘要不计作新 turn。验证跨进程恢复、宿主工具授权和失败不发布目标。 [导入契约](03-sessions-context-rpc.md#pi-jsonl-v3-导入) · [本轮验收](03-sessions-context-rpc.md#第-026-轮验收) |
| 重复压缩保留旧摘要 | `packages/coding-agent/src/core/session-manager.ts` 的 `buildContextEntries`、`buildSessionProjection` | 保留范围含旧原生/Pi 摘要或切点直接指向旧摘要时，仅最近摘要进入模型，旧摘要不闭合工具批次、不参与计量或再次摘要。公共与 JVM 导入回归覆盖已确认及未知结果、system 快照、旧分支重选及后续原生压缩。CLI 两次独立进程恢复夹具已在本轮全量离线构建补跑通过。 [补跑验收](03-sessions-context-rpc.md#2026-12-05-终止回复清理边界验收) [投影契约](03-sessions-context-rpc.md#上下文构建与压缩) · [本轮验证与环境限制](03-sessions-context-rpc.md#2026-12-05-重复压缩验收) |
| Pi 分支摘要导入 | `packages/coding-agent/src/core/session-manager.ts` 的 `branchWithSummary`、`createBranchedSession` 与 `sessionEntryToContextMessages`，以及 `src/core/messages.ts` 的 `convertToLlm` | 合成夹具验证 `parentId` 的分支归属、`fromId` 的来源标记、缺失来源与 `root`、父链 system 继承、包裹后的模型文本及后续段落补丁。KMP 闭合摘要前的工具批次，不将摘要计作用户 turn，允许后续原生压缩和 Pi 摘要切点。坏记录保留前缀与文件字节，非法导入不发布目标；两次独立进程恢复验证历史工具隔离和诊断。 [摘要契约](03-sessions-context-rpc.md#分支摘要) · [本轮验收](03-sessions-context-rpc.md#第-027-轮验收) |
| Pi 自定义消息导入 | `packages/coding-agent/docs/session-format.md` 的 `CustomMessageEntry`、`src/core/session-manager.ts` 的 `sessionEntryToContextMessages`、`src/core/messages.ts` 的 `convertToLlm` | 合成夹具核对隐藏与显示正文均进入模型、文本块映射、空正文回退、父链 system 及分支隔离，保留展示标记与 JSON 详情且不发给模型。KMP 闭合此前工具批次，不将注入上下文计作真实 turn；原生提交按可见真实 turn 校验，Pi 切点可保留自定义消息。覆盖非法内容与详情的源行号、失败不发布、坏记录保护和两次独立进程恢复。 [消息契约](03-sessions-context-rpc.md#自定义消息) · [本轮验收](03-sessions-context-rpc.md#第-028-轮验收) |
| System 段落补丁 | `packages/ai/src/utils/transcript.ts`、`packages/ai/src/utils/text.ts`、`packages/ai/test/system-message-replay.test.ts` | 合成导入夹具覆盖正文累积、按名称替换和删除、段落顺序、晚到补丁与分支隔离。KMP 以公共 `system_checkpoint` 保存完整提示并投影为首部，普通原生 system 继续追加。验证工具关联、空 checkpoint、压缩、旧用量失效、取消和跨进程恢复；源工具声明不改变宿主授权。 [Checkpoint 契约](03-sessions-context-rpc.md#system-checkpoint) · [本轮验收](03-sessions-context-rpc.md#第-025-轮验收) |
| 运行时会话内分支选择 | `packages/coding-agent/src/core/session-manager.ts` 的 `branch`、`resetLeaf` 与 `src/core/agent-session.ts` 的 `navigateTree` | KMP 的 `AgentSession.setLeaf` 在空闲时同步选择包含目标本身的父链或 null 空分支，再刷新模型历史和恢复诊断。13 项新回归覆盖原始记录、摘要和编辑、工具结果、宿主配置及运行 ID、用量失效、两类压缩、互斥与取消、冲突、未知提交及文件重开。保留当前实际模型及预算；用户消息移到编辑框、离开分支摘要和模型自动恢复留待后续切片。持久 RPC 已接通 `set_leaf`。 [选择契约](03-sessions-context-rpc.md#运行时分支选择) · [本轮验收](03-sessions-context-rpc.md#2026-12-09-运行时分支选择验收) |
| 会话运行时 | `packages/coding-agent/test/suite/regressions/1717-2113-agent-session-event-settlement.test.ts` | 验证工具调用前的意图提交、下一轮请求前的结果提交，以及强制终止后从日志继续提交。 [本地运行时验收](03-sessions-context-rpc.md#第-009-轮验收) |
| JVM CLI 恢复 | `packages/coding-agent/src/modes/print-mode.ts`、`packages/coding-agent/docs/json.md` | 续跑沿用会话头，当前事件对应新提示。KMP 的 `session_recovery` 扩展报告半写尾行和结果未知的调用。 [CLI 恢复验收](03-sessions-context-rpc.md#第-010-轮验收) |
| 上下文规划 | `packages/coding-agent/test/compaction.test.ts`、`test/suite/regressions/8328-zero-usage-auto-compaction.test.ts` | 验证用量回退与工具批次的保留。KMP 以完整用户 turn 为切点，使用当前工具 schema 和投影位置规划。 [上下文规划验收](03-sessions-context-rpc.md#第-011-轮验收) |
| 压缩与重启 | `packages/coding-agent/test/session-manager/build-context.test.ts`、`test/suite/regressions/7048-compaction-truncated-summary.test.ts` | 验证最近摘要、迭代压缩、截断保护和压缩期间的输入互斥。KMP 还核对切点前的未确认调用和恢复请求中的保留工具批次。 [压缩验收](03-sessions-context-rpc.md#第-012-轮验收) |
| 提示前自动压缩与收尾 | `packages/coding-agent/src/core/agent-session.ts`、`test/agent-session-auto-compaction-queue.test.ts`、`test/suite/regressions/9340-9777-auto-compaction-cancellation.test.ts` | 验证提示前的阈值检查、摘要取消与内核结束后的稳定事件。KMP 通过可选预算启用阈值检查，在接纳后用 `session_compaction` 报告结果，并在 `agent_end` 后输出 `agent_settled`。 [本轮验收](03-sessions-context-rpc.md#第-013-轮验收) |
| RPC 协议子集 | `packages/coding-agent/docs/rpc-commands.md`、`src/modes/rpc/jsonl.ts`、`test/rpc-prompt-response-semantics.test.ts`、`5868-rpc-unknown-command-id.test.ts` | JVM 发行包验证 `prompt`、`get_state`、`abort`、请求 ID、接纳回执、收尾事件和 LF/CRLF 及 Unicode 边界。KMP 在 EOF 丢弃未以 LF 结束的尾行。 [本地 RPC 验收](03-sessions-context-rpc.md#第-017-轮验收) |
| RPC 模型目录与切换 | `packages/coding-agent/docs/rpc-commands.md`、`src/modes/rpc/rpc-mode.ts` 与 `src/core/agent-session.ts` | KMP 使用宿主 UTF-8 JSON 目录装配同一端点与凭据下的模型，响应只含已支持的模型字段。8 项回归验证请求与工具循环、历史和运行 ID、两类摘要与各模型预算、忙碌拒绝、日志同步、冲突恢复、重复选择、会话替换、重启和 EOF 顺序。 [切换契约](03-sessions-context-rpc.md#rpc-模型切换) · [本轮验收](03-sessions-context-rpc.md#2026-12-09-rpc-模型切换验收) |
| RPC 条目查询与分支选择 | `packages/coding-agent/docs/rpc-commands.md` 和 `src/modes/rpc/rpc-mode.ts` 的 `get_entries` | 沿用追加顺序、稳定 ID 游标和同一快照的 leaf，返回 KMP schema 1 原始条目；仅持久会话支持，未提供 `get_tree`。`set_leaf` 为 KMP 扩展，显式 null 创建空分支，保留宿主配置并在回执后交付恢复诊断。6 项回归覆盖游标、摘要和编辑、工具历史、忙碌与查询、冲突重开、运行 ID 和 EOF。 [命令契约](03-sessions-context-rpc.md#rpc-条目与分支选择) · [本轮验收](03-sessions-context-rpc.md#2026-12-09-rpc-条目与分支选择验收) |
| RPC 输入队列 | `packages/coding-agent/src/modes/rpc/rpc-mode.ts`、`test/rpc-prompt-response-semantics.test.ts`、`test/suite/agent-session-queue.test.ts` | 验证 `steer`、`follow_up`、`prompt.streamingBehavior` 的 `queued` 回执和队列顺序。KMP 将队列绑定到活动运行，收尾时在 `pendingInputs` 交还未消费文本。 [RPC 输入队列](03-sessions-context-rpc.md#rpc-输入队列) |
| RPC 显式压缩 | `packages/coding-agent/docs/rpc-commands.md`、`src/core/agent-session.ts`、`test/suite/regressions/7150-rpc-prompt-during-compaction.test.ts`、`test/suite/regressions/7253-manual-compact-during-response.test.ts` | 核对提示互斥、取消和已提交摘要的回执字段。上游手动压缩先取消当前回复。KMP 活动运行返回忙碌，使用配置窗口规划，并通过 `data.status` 报告应用或跳过。 [RPC 显式压缩](03-sessions-context-rpc.md#rpc-显式压缩) · [本轮验收](03-sessions-context-rpc.md#第-018-轮验收) |
| RPC 新建会话 | `packages/coding-agent/docs/rpc-commands.md`、`packages/coding-agent/src/core/agent-session-runtime.ts`、`packages/coding-agent/test/suite/agent-session-runtime.test.ts` | 对照新会话的空历史、持久模式、`get_state` 和 `data.cancelled`。KMP 在空闲时同步创建同目录日志并更新活跃会话，携带上游 `parentSession` 时返回参数错误。 [RPC 新建会话](03-sessions-context-rpc.md#rpc-新建会话) · [本轮验收](03-sessions-context-rpc.md#第-019-轮验收) |
| RPC 切换会话 | `packages/coding-agent/docs/rpc-commands.md`、`packages/coding-agent/src/core/agent-session-runtime.ts`、`packages/coding-agent/test/suite/regressions/10470-rpc-session-replacement-start-once.test.ts` | 对照 `sessionPath`、`data.cancelled` 及切换后使用目标会话。上游将旧运行的收尾纳入替换流程。KMP 仅在空闲时打开同一工作区的日志，成功回执后交付可选的 `session_recovery`。 [RPC 切换会话](03-sessions-context-rpc.md#rpc-切换会话) · [本轮验收](03-sessions-context-rpc.md#第-020-轮验收) |
| 资源 | `packages/coding-agent/docs/configuration.md`、`skills.md` | 指令发现、Skill 按需加载、模板展开和项目授权。 |

夹具用合成消息、临时工作区与本地 mock 服务。比较时归一化运行 ID、时间戳、临时目录及 provider 可变字段。每次更新上游基线，同时记录发生变化的字段和迁移结果。Kotlin 专有的工具授权、平台能力和扩展接入单独以公开契约描述。

## 发布验证

1. 在 Windows、macOS、Linux 的 JDK 21 runner 上运行 JVM 测试、安装分发包并以子进程验证 print、JSON 和 RPC。记录每个系统的 shell 与文件语义。
2. Android 构建和移动 smoke test 运行在配置 Android SDK 的 runner，iOS 使用 macOS 和 Xcode 构建。按已测试的设备、模拟器和 CPU 架构建立发布矩阵。
3. 固定模型夹具测试首事件时延、取消到空闲的延迟、长会话恢复和大工具输出的内存上限。用第一轮测量数据确定后续回归阈值。
4. 检查分发包命名、版本、手工安装和卸载、校验和、断网行为、许可证条目和 SDK API 文档。CLI 使用 `kmp-pi` 命令。Pi 应用使用自身的应用标识和数据目录，以工作区为默认入口。
5. 在当前阶段文档记录测试和兼容范围，更新 README 命令、变更记录及迁移说明。按实际通过的矩阵发布构建产物。

## 验收

- 各已支持平台从干净环境安装，执行文本问答及一次工作区工具循环，并从已保存会话恢复。
- 稳态测试使用可复现夹具，记录真实 HTTP provider 的 smoke test 结果，以及离线打开会话与模型不可用时的反馈。
- RPC、会话 schema 和 SDK 的版本提升都有向前读取或导入用例。失败的导入保有可诊断的原始文件。
