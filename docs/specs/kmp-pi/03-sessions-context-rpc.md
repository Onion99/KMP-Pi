# 阶段 3 · 会话树、上下文与 RPC

新增 `:pi-session` 与 `:pi-runtime`，把 CLI 的内存会话升级为可恢复会话。上游依据为 `pi/packages/coding-agent/docs/session-format.md`、`compaction.md`、`json.md` 和 `rpc-commands.md`。

## 会话日志

会话在应用数据目录中按工作区和 session ID 存放。每个文件使用 UTF-8 JSONL，初始化时写入 header。其余记录带递增序号，消息和工具记录带 ID 与 parentId，构成可分支的树。

| 记录 | 最小字段与语义 |
| --- | --- |
| `header` | `schemaVersion=1`、`sessionId`、工作区标识、创建时间。 |
| `entry` | `seq`、`id`、`parentId`、时间、`kind`、`payload`。追加成功即将该条基础记录设为活跃 leaf。 |
| `set_leaf` | `seq`、目标 leaf ID。用于选择已有分支，下一条 entry 以它为 parent。 |

首批 entry kind 包括最终消息、模型切换、执行意图、工具结果、压缩摘要和运行终止。工具意图在执行有副作用的动作前写入，结果经确认写入后才进入下一轮模型请求。恢复时，已有意图但缺失结果的调用标记为结果未知，由宿主展示。重放从落盘数据重建消息，为未闭合的调用生成可解释的错误结果。再次执行需要由宿主发起新的调用。

首个实现切片在 `:pi-session` 完成 header、entry 和活跃 leaf 的追加与恢复，用本地文件夹具覆盖半写尾行和分支重建。工具结果沿用公共消息中的可选 `durationMs`，读取时接受字段缺省的结果。

写端按会话持有单写者锁，追加校验预期 seq 和活跃 leaf，并在持久化后发布状态。并发申请返回可读的冲突。读端依据完整 LF 记录恢复，最后半条记录在持有写锁后可截尾并报告，中段损坏进入只读诊断。对未知较高 schema 的会话仅开放读取提示。测试通过注入存储接口构造半写与重启场景。

导入 Pi JSONL v3 时以外部文件只读解析，把支持的消息、工具 ID、模型切换和摘要映射为 KMP 记录。支持范围由最小 v3 夹具固定。遇到影响上下文的未知记录时报告源文件与行号，整次导入得到明确失败。

## 上下文构建与压缩

1. 以活跃 leaf 回溯 parent 链并倒序投影，通过 `SessionProjector` 构建当前请求。切换、分支和重新生成按历史位置提交新分支。工具调用与完结结果作为同一个语义单元进入模型请求。
2. 由 `ContextBudget` 根据模型窗口、输出预留和有效工具 schema 衡量上下文。优先使用 provider 计量，缺失时使用保守估计。临近上限时整理已闭合的旧消息。
3. `ContextCompactor` 选取完整 turn 的切口，写入摘要、`firstKeptEntryId`、压缩前 token 计数和摘要模型来源。后续投影使用摘要与原路径上保留的尾部，审计历史可从完整树浏览。取消或压缩失败时沿用既有 leaf 并给出可恢复状态。
4. 在 `:pi-runtime` 的 `AgentSession` 中编排恢复、CLI 提交、取消和有界的重试／压缩。核心 `RunEnded` 映射为 `agent_end`，会话完成收尾后发出一次 `agent_settled`。沿用阶段 2 的 JSONL 字段，由会话运行时判断重试意图和稳定态。 [事件契约](02-provider-tools-cli.md#jsonl-事件契约)

## RPC 子集

在 `:pi-cli` 增加 `--mode rpc`。stdin 每行一个命令对象，stdout 每行一个响应或事件对象，stderr 仅写诊断。共用阶段 2 的事件投影，RPC 通过 `get_state` 获取会话信息。响应带 `type: "response"`、`command` 和 `success`，回显命令的可选 `id`，以及对应的 `data` 或 `error`。解析或未知命令返回失败响应。

| 命令 | 首批语义 |
| --- | --- |
| `prompt`、`steer`、`follow_up` | 回执表明已开始或已排队，模型最终状态从会话流获取。 |
| `abort`、`get_state` | 取消并等待空闲，或读取会话、模型和运行快照。 |
| `new_session`、`switch_session`、`compact` | 创建、选择、压缩当前会话，变更操作经同一运行时串行受理。 |

stdin 关闭触发关闭流程。接收端用完整 LF 记录分帧并支持 CRLF，输出端保留反压。客户端以请求 ID 关联响应，以 `agent_settled` 判断模型、队列和压缩工作均已收尾。

## 验收

```sh
./gradlew :pi-session:jvmTest :pi-runtime:jvmTest :pi-cli:test
```

- 重启后恢复相同活跃分支和上下文。验证分支切换、半写尾行、重复 ID、竞争写入及中段损坏。
- 从含执行意图的中断日志恢复，核对工具不会在打开时执行，用户能看到未确认结果。
- 压缩后的下一次请求保留完整工具关联，切换到其他分支能使用对应分支上下文。
- 启动 CLI 子进程，交错发出带 ID 的命令，验证响应关联、事件顺序、错误、取消与退出。
