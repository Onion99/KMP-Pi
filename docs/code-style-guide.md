---
trigger: always_on
---

# Kotlin Multiplatform 项目编码规范

当前状态：2026-12-11

## 模块与依赖

- 在 `commonMain` 定义模型契约、Agent 循环、会话投影和公共生命周期接口。JVM 进程、平台文件与 HTTP 引擎由宿主或平台 source set 提供。
- 通过构造参数提供 provider、存储、工具及宿主策略。CLI 和后续界面从同一运行时读取状态，界面 ViewModel 负责映射显示状态。
- JVM CLI 使用 Gradle Application 插件。参数、环境变量、会话路径、进程关闭、JSONL 投影和 UTF-8 标准流处理位于 `pi-cli/src/main`。内存运行使用 `:pi-agent-core`，持久会话使用 `:pi-runtime` 与 `:pi-session`，端点协议共用 `:pi-provider-http`。
- `:pi-resources` 在 `commonMain` 定义设置合并、每项来源追踪、项目信任策略、上下文指令发现、YAML frontmatter 解析、Skill 与 Prompt Template 发现及命令展开、`SYSTEM.md`/`APPEND_SYSTEM.md` 加载与不可变 `ResourceSnapshot`，`jvmMain` 负责基于真实路径的工作区边界校验（含项目 Skill 按需读取时的复检）、严格 UTF-8 读取与文件锁保护的 `trust.json` 持久化。
- 复用 Gradle 版本目录中的 Kotlin、协程、序列化和测试依赖。JVM 库和 CLI 从同一版本目录读取字节码目标，目前为 Java 11。新增模块、依赖和入口随对应阶段引入。 [架构蓝图](designs/kmp-pi-architecture.md)

## 状态与数据

- 用类型化消息、事件和错误表示运行结果。稳定的 `toolCallId` 连接工具调用和结果，工具参数用 `JsonObject` 表示。
- 结构化协程管理运行、工具和取消。单一协调器更新同一会话状态，宿主读取只读快照和事件。
- 收到首个 `ModelEvent.Finished` 时先捕获权威回复，再等待 provider 的流清理和子协程退出。清理期间的取消或异常不替换已收到的正文、停止原因、用量和调用；回复仍经过正常调用校验。取消继续阻止工具执行，并在日志提交后交付运行及会话收尾；未收到终止回复时沿用草稿与流错误规则。 [内核契约](specs/kmp-pi/01-agent-core.md#运行顺序)
- 将序列化和协议映射放在接口边界，保持消息、会话存储和 provider 请求的职责清晰。版本化会话结构沿用对应阶段约定。
- 会话日志以预期序号和活跃 leaf 校验变更，文件同步成功后发布状态。公共层负责解析与分支投影，平台存储在同一文件锁内执行追加和截尾。 [阶段 3 会话日志](specs/kmp-pi/03-sessions-context-rpc.md#会话日志)
- 完整 system 提示用 `system_checkpoint` 保存，公共投影按活跃父链选取最近快照，保留后续普通 system 追加。checkpoint 不结束工具批次，规划时使此前的用量失效。Pi 具名段落补丁在 JVM 导入边界合并，导入不会授予源记录声明的工具权限。 [System checkpoint](specs/kmp-pi/03-sessions-context-rpc.md#system-checkpoint)
- 显式模型选择用 `model_change` 的 `modelChange: ModelId` 保存，schema 1 的必填 payload 使用空 user 占位，投影始终跳过该占位。`lastModelChange` 从完整活跃父链读取，不受压缩切点或文本编辑影响，也不从 assistant 回复推断模型来源。记录对工具批次透明，不形成 turn、token 或摘要输入，并使此前的用量失效；实际 provider、凭据和请求模型继续由宿主配置。 [模型变更记录](specs/kmp-pi/03-sessions-context-rpc.md#模型变更记录)
- 运行时模型切换仅在空闲时接纳，使用 `AgentSession.setModel(model, provider, automaticCompactionBudget, overflowRecovery, maxOutputTokens)` 同步记录后发布不可变配置。provider、凭据、新模型的预算与超限恢复开关由宿主明确提供，省略预算关闭自动压缩；导入元数据和重新挂接不隐式切换配置。提示、工具、取消收尾、显式与自动或恢复压缩和另一次模型切换期间不得修改配置。压缩默认配置在接纳锁内从同一快照选取，进入写入区后的取消须完成日志与配置发布；写入失败要求重新打开。模型字段在挂接和切换时校验非空白及有效 Unicode。 [运行时模型切换](specs/kmp-pi/03-sessions-context-rpc.md#运行时模型切换)
- 会话内分支选择使用 `AgentSession.setLeaf`，在空闲时同步记录后刷新内核消息；null 选择空分支，已有条目包含所选节点本身。模型、provider、预算、最近运行和运行 ID 保留，历史工具不重新执行。每次选择重置用量复用基线，避免旧分支绕过当前 provider 的变更记录。模型与分支提交期间拒绝提示及规划，压缩返回忙碌。取消完成已接纳提交，写入结果未知时重新打开并挂接。 [运行时分支选择](specs/kmp-pi/03-sessions-context-rpc.md#运行时分支选择)
- CLI 使用规范工作区路径作为会话的 `workspaceId`。恢复时在日志锁内校验工作区，再处理半写尾行。JSONL 会话头使用日志的 ID 与创建时间，恢复诊断与新运行的工具事件分别由宿主和内核生成。 [JVM CLI 持久会话](specs/kmp-pi/03-sessions-context-rpc.md#jvm-cli-持久会话)
- Pi JSONL 导入在 `:pi-session` 的 JVM 边界处理路径与源记录，复用公共行解码、记录编码和状态校验。原生日志写入与恢复、导入和 HTTP 工具参数共用 `:pi-ai` 的 JSON 字面量校验，覆盖对象、数组和标量详情。拒绝非法裸值后保留原位置和文件字节。导入保留可选的非负整数工具耗时，将源行号保留到错误诊断，通过目标目录内已同步的暂存文件发布新日志。 [Pi JSONL v3 导入](specs/kmp-pi/03-sessions-context-rpc.md#pi-jsonl-v3-导入)
- 压缩元数据按 `CompactionSource` 校验：原生摘要记录实际模型并保留完整用户 turn；Pi v3 摘要保留来源未知、祖先或自引用切点与完整 system 快照。导入的快照在 JVM 边界重置段落状态，公共层按最近边界投影。摘要不计作新的用户 turn，工具结果只随可见调用进入模型历史，未确认调用诊断读取完整分支。 [压缩记录](specs/kmp-pi/03-sessions-context-rpc.md#压缩记录)
- 分支摘要以独立的 `branch_summary` kind 保存正文与来源，`fromId` 仅作来源标记，父链由 `parentId` 决定。模型投影包裹正文并闭合工具批次；上下文规划和原生压缩校验仅把 `kind=message` 的用户消息作为真实 turn。system 状态继承父链，来源分支与摘要生成用量不进入当前请求。 [分支摘要](specs/kmp-pi/03-sessions-context-rpc.md#分支摘要)
- 自定义消息以 `custom_message` kind 保存 user 文本与 `CustomMessageMetadata`。`display` 只描述界面展示，正文始终参与模型投影及 token 计量，并闭合工具批次；元数据和详情不发给模型。自定义消息不产生真实 turn，原生压缩提交复用规划器的可见 turn 投影，避免把 Pi 切点前已省略的 turn 或注入上下文当成新 turn。 [自定义消息](specs/kmp-pi/03-sessions-context-rpc.md#自定义消息)
- 上下文编辑以 `context_edit` 保存替换文本和目标元数据。先按最近压缩选择可见编辑，再按目标应用最后一次编辑，保持原消息角色及元数据。编辑没有独立模型消息，不结束原始工具批次；工具结果仍只随可见调用投影，恢复诊断始终来自原始分支。规划与原生切点校验使用编辑后的真实 turn，编辑前用量回退估算。 [上下文编辑](specs/kmp-pi/03-sessions-context-rpc.md#上下文编辑)
- 模型投影在遍历原条目时应用编辑。省略的 user、assistant 和自定义消息仍分隔工具批次，防止没有意图 ID 的旧 `message` 结果因调用 ID 复用而确认更早的调用。省略首个有效结果仍占用该结果的关联位置，后续重复结果不能补位，错名结果也不能占用调用。省略的消息本身不贡献正文、用户 turn 或 token。`context_edit` 条目继续保持透明，允许之后提交原始意图的结果。
- 已接纳的工具批次在执行前持久化意图，结果通过意图条目 ID 和 `toolCallId` 关联。运行内核在状态锁外等待日志提交，提交失败时终止运行。恢复投影读取活跃分支，生成模型消息及未确认调用清单。 [会话运行时](specs/kmp-pi/03-sessions-context-rpc.md#会话运行时)
- 运行生命周期以首条 user 消息的 `runStart` 和独立 `run_end` 保存，跨进程使用开始条目 ID 关联。内核在状态锁外等待终止钩子，冻结队列后保持忙碌直到提交；提交中的取消不覆盖终态。完整分支诊断与模型投影分离，终止元数据不计 turn、token 或摘要，不改变工具结果和用量。缺少终止记录仅表示终态未知，未收尾队列无法保证落盘；恢复不自动重放。 [运行终止记录](specs/kmp-pi/03-sessions-context-rpc.md#运行终止记录)
- 上下文规划在同一日志位置捕获活跃分支，复用模型历史投影识别用户 turn 边界。provider 用量须与当前模型、工具及已计量的投影前缀匹配，压缩后的用量从新前缀重新计量。生成摘要后用计划位置校验提交，文件同步后更新内核消息，恢复诊断沿完整活跃分支推导。 [上下文构建与压缩](specs/kmp-pi/03-sessions-context-rpc.md#上下文构建与压缩)
- 自动压缩占用会话直到提交中的提示完成接纳。宿主显式启用 `--overflow-recovery` / `overflowRecovery` 且首次运行因上下文超限或可恢复长度截断失败时，会话进入单一 `ActiveSessionRun` 协调：先延迟 `run_end`、用 `context_edit(replacement = null)` 省略失败助手回复（保留已落盘工具结果以防重放副作用）、在不要求本地估算超限的前提下压缩至少一个完整早期 turn，再以 `continueRun` 单次重试，并保持 `RECOVERY_COMPACTION` 期间 `steer`/`follow_up` 与取消队列归属。仅有一个用户 turn 时跳过压缩与重试；每个提示最多重试一次。`SessionRun` 沿用背压规则并在唯一最终 `run_end` 后交付 `SessionSettled`。 [提示前自动压缩](specs/kmp-pi/03-sessions-context-rpc.md#提示前自动压缩) · [超限恢复与单次重试](specs/kmp-pi/03-sessions-context-rpc.md#超限恢复与单次重试) · [会话收尾事件](specs/kmp-pi/03-sessions-context-rpc.md#会话收尾事件)
- 显式和自动摘要在独立的结构化收集作用域内捕获首个 `Finished`，等待流清理与 provider 子协程退出；清理异常不替换已收到的回复，仍校验停止原因、正文与工具调用。未收到终止回复时保留流错误和取消规则；收到后也须在写入前检查调用方及挂接作用域取消，避免提交已撤回的可选摘要或接纳提示。 [摘要生成与提交](specs/kmp-pi/03-sessions-context-rpc.md#摘要生成与提交)
- RPC 在 JVM 宿主按 LF 读取 UTF-8 命令并用单一 stdout 写线程交付响应和事件。提交任务和有序事件收集分别受宿主作用域管理，使提示前取消能撤回待接纳的提示，使运行取消能保留内核与会话收尾。读取端和写入端使用有背压的协程通道交接，以便阻塞的标准流与运行资源独立收尾。 [RPC 子集](specs/kmp-pi/03-sessions-context-rpc.md#rpc-子集)
- RPC 队列命令使用已接纳的运行 ID 调用内核或 `AgentSession`，从内核快照统计待处理条数，从最终运行结果交还未消费文本。持久日志在输入成为 turn 的用户消息时写入。 [RPC 输入队列](specs/kmp-pi/03-sessions-context-rpc.md#rpc-输入队列)
- RPC 显式压缩复用 `AgentSession.compact` 和当前选中模型的压缩预算。摘要协程可取消，响应协程在摘要收尾后以已提交的活跃条目确认结果。 [RPC 显式压缩](specs/kmp-pi/03-sessions-context-rpc.md#rpc-显式压缩)
- RPC 命令循环独占活跃会话的替换，等上一项操作交付收尾后再创建或打开日志。持久新建先同步提交 header，切换复用 `--session` 的路径校验及恢复投影。挂接成功后发布目标，再依次交付回执与可选恢复诊断。已发生的日志写入故障仍计入连接退出状态。 [RPC 新建会话](specs/kmp-pi/03-sessions-context-rpc.md#rpc-新建会话) · [RPC 切换会话](specs/kmp-pi/03-sessions-context-rpc.md#rpc-切换会话)
- RPC 模型目录仅由宿主启动参数指定的 UTF-8 JSON 文件提供，各项显式设置输出上限和可选窗口，不允许目录或命令更改端点与凭据。模型配置在空闲且此前收尾输出结束后按命令顺序发布；持久模式先同步日志，内存模式保留同一内核和运行 ID。模型目录读取失败不得创建日志。新建和切换会话使用当前选择及预算，重启不从日志推断配置。 [RPC 模型切换](specs/kmp-pi/03-sessions-context-rpc.md#rpc-模型切换)
- RPC `get_entries` 从单个已提交快照返回追加顺序的原始 KMP 条目及 leaf，游标不按活跃父链过滤。持久会话的 `set_leaf` 复用运行时提交与投影刷新；显式 null 与缺省字段分别处理。回执后再交付完整分支的恢复诊断，后续命令与 EOF 按输入顺序等待；选择保留宿主配置且不执行历史工具。 [RPC 条目与分支选择](specs/kmp-pi/03-sessions-context-rpc.md#rpc-条目与分支选择)
- HTTP provider 将响应和传输异常映射为脱敏的 `ModelFailure`。凭据与超时由宿主配置，取消沿收集协程传播。
- `:pi-resources` 按 `DEFAULT -> USER -> 受信任 PROJECT -> EXPLICIT` 合并设置并记录所有参与层；`defaultProjectTrust` 与 `httpProxy` 仅允许用户或显式配置，项目配置、上下文指令、Skill、模板与 `.pi/{SYSTEM.md,APPEND_SYSTEM.md}` 不可越界读取或提升宿主工具授权。信任文件损坏时以失败关闭（`CORRUPT_STORE`）拒绝装载项目配置，重载取消保持原快照和配置不变；Skill 重名保持高优先级先到先得并报告碰撞诊断，仅按需读取并校验内容后展开 `/skill:name`。 [阶段 4 资源发现](specs/kmp-pi/04-resources-sdk-extensions.md#资源发现)
- 大集合处理保持线性，避免循环内重复解析或格式化。

## 验证与记录

- 公共逻辑以 `commonTest` 的脚本化 provider 和合成数据验证。平台能力用临时工作区或本地测试服务覆盖。会话恢复用临时日志与强制终止的 JVM 子进程验证。
- CLI 的标准流、JSONL 分帧、RPC 命令关联、慢管道、退出码和跨进程恢复用发行包子进程验收，协程取消和断管用本地流服务验证资源收尾。
- 交付时更新受影响的设计和阶段文档，记录实际运行的命令和结果，并更新 CHANGELOG。 [工程规范](../AGENTS.MD)
