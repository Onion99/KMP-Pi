# KMP Pi Agent 变更记录

## [2026-12-11] - 第 038 轮 · 阶段 4 第二切片 :pi-resources Skill、模板与系统提示加载及双向审查

- [新增] `:pi-resources` 的 `commonMain` 新增 `Frontmatter.kt`、`ResourcePatterns.kt`、`Skills.kt`、`PromptTemplates.kt`、`ResourceDiscovery.kt`，并扩展 `Diagnostics.kt` 与 `ResourceLoader.kt`：实现纯 Kotlin YAML frontmatter 解析（标量、`|`/`>` 块文本、嵌套集合、流式集合与行列错误报告）、`SKILL.md`（含 `~/.agents/skills` 与受信任祖先 `.agents/skills` 至 `.git` 根）及 Prompt Templates 发现（支持 `.gitignore`/`.ignore`/`.fdignore`、`!`/`+`/`-` 覆盖规则、重名 `DiagnosticKind.COLLISION` 与格式诊断）、`<available_skills>` XML 提示渲染、`/skill:name` 按需加载展开与 bash 风格引号解析和单次非递归 `/template` 占位符展开，以及受信任 `.pi/{SYSTEM.md,APPEND_SYSTEM.md}` 和 `PromptInput` 加载与不可变 `ResourceSnapshot`。
- [新增] `:pi-resources` 的 `jvmMain` 扩展 `JvmResourcePaths.kt`（`findGitRepoRoot`）、`JvmResourceFileSystem.kt`（`JvmTreeBackend` 与项目 Skill 按需读取边界复检）与 `JvmResourceLoader.kt`，确保项目 Skill、模板、`.pi/settings.json` 路径及 `.pi/{SYSTEM.md,APPEND_SYSTEM.md}` 严格受限于规范 `workspaceRoot` 内（拦截 `../`、越界符号链接与 Windows NTFS 联接），并支持 `~/.pi/agent/skills -> ~/.agents/skills` 软链/联接去重与无效 UTF-8 诊断。
- [修复] 双向审查修复 `findGitPaths` 仅凭 `.git/HEAD` 无法在空 `.git` 仓库目录下止步的问题（补充 `findGitRepoRoot`）、`relativePortablePath` 在 Windows 大小写路径下遗漏 `ignoreCase` 导致精确 `-skills/...` 过滤失效、内存文件系统 `InMemoryResourceFileSystem` 目录软链未逐段重定向的问题，以及 `/template` 展开结果与原指令文本相同时丢失 `matchedPrompt` 的边界问题；清零 `:pi-resources` 全部 Kotlin 编译警告。
- [新增] 新增 `FrontmatterAndTemplatesTest`（3 项 `commonTest`）、`SkillsAndResourcesCommonTest`（4 项 `commonTest`）并扩充 `JvmResourceLoaderTest`（+2 项 `jvmTest`），`:pi-resources` 合计 26 项自包含测试全部通过；JDK 21 完整离线干净构建与 JBR 11 强制重跑全仓 8 个模块均通过 363 项测试（8 个 JAR 共 970 个 `.class` 文件均为 Java 11 字节码）。
- [文档] 同步 `AGENTS.MD`（1.2.42）、`README.md`、`docs/code-style-guide.md`、`docs/designs/kmp-pi-architecture.md`、`docs/specs/kmp-pi/README.md`、`docs/specs/kmp-pi/04-resources-sdk-extensions.md` 与 `docs/specs/kmp-pi/06-compatibility-release.md`。 [本轮验收](docs/specs/kmp-pi/04-resources-sdk-extensions.md#2026-12-11-第-038-轮资源发现第二切片验收与双向审查)

## [2026-12-11] - 第 037 轮 · 阶段 4 首切片 :pi-resources 与双向审查

- [新增] 在 `settings.gradle.kts` 新建并注册 `:pi-resources` 模块（`pi-resources/build.gradle.kts`，Kotlin Multiplatform JVM 目标，依赖 `:pi-ai` 并保持 Java 11 字节码与既有版本目录）。
- [新增] `:pi-resources` 的 `commonMain` 交付 `Diagnostics.kt`、`Settings.kt`、`SettingsLoader.kt`、`ProjectTrust.kt`、`ContextFiles.kt` 与 `ResourceLoader.kt`：实现 `DEFAULT -> USER -> 受信任 PROJECT -> EXPLICIT` 四层设置合并、每项 `SettingKey` 来源追踪（`SettingProvenance`）及 scoped 资源条目、严格 JSON 字面量校验与旧格式迁移、`defaultTools` 修饰符与 `resolveAuthorizedTools` 宿主权限边界、用户独占 `defaultProjectTrust`/`httpProxy` 隔离、项目信任策略解析与 `InMemoryProjectTrustStore`、五级优先级（`AGENTS.override.md > AGENTS.md > AGENTS.MD > CLAUDE.md > CLAUDE.MD`）上下文指令发现与 `<project_instructions>` 渲染，以及运行期固定的不可变 `ResourceSnapshot`。
- [新增] `:pi-resources` 的 `jvmMain` 交付 `JvmResourcePaths.kt`、`JvmProjectTrustStore.kt`、`JvmResourceFileSystem.kt` 与 `JvmResourceLoader.kt`：实现规范工作区与 `cwd` 边界校验（拦截越界符号链接与 Windows NTFS 联接）、严格 UTF-8 解码与 BOM 剥离、文件锁保护的 `<agentDir>/trust.json` 原子持久化与祖先路径继承（支持 Windows 大小写键去重及 `~/.agents/skills` 排除）、只读不脏盘保证以及嵌套 git linked worktree 主仓同名指令遮蔽。
- [修复] 双向审查修复 `JvmResourceFileSystem` 中 `Stream.toList()`（JDK 16+）改用 `Collectors.toList()` 以确保 Java 11 兼容、规避 `MutableList += Path` 的 `Iterable<Path>` 重载歧义、补充每目录候选文件列表缓存，并修复 `ResourceLoader.reload(reloadOptions)` 在重载取消时提前覆盖待生效 `options` 的状态泄漏。
- [新增] 新增 17 项自包含回归测试（`SettingsMergeTest`、`ResourceLoaderCommonTest`、`JvmProjectTrustStoreTest`、`JvmResourceLoaderTest`），覆盖四层设置与每项来源、非信任与越界阻断、损坏 `trust.json` 失败关闭、撤销重载原子性、多级目录指令与 git worktree 遮蔽；JDK 21 完整离线干净构建与 JBR 11 强制重跑全仓 8 个模块均通过 354 项测试（859 个类均为 Java 11 字节码）。
- [文档] 同步 `AGENTS.MD`（1.2.41）、`README.md`、`docs/code-style-guide.md`、`docs/designs/kmp-pi-architecture.md`、`docs/specs/kmp-pi/README.md`、`docs/specs/kmp-pi/04-resources-sdk-extensions.md` 与 `docs/specs/kmp-pi/06-compatibility-release.md`。 [本轮验收](docs/specs/kmp-pi/04-resources-sdk-extensions.md#2026-12-11-第-037-轮资源发现首切片验收与双向审查)

## [2026-12-11] - 第 036 轮 · 全仓双向审查与架构/规格文档同步

- [修复] `:pi-runtime` 的 `AgentSession.agentState()` 在超限恢复重试阶段除保留同一 `runId` 外同步累加 `attempt1Turns` 至 `activeRun.turn`，避免 `agentState()` 与 RPC `get_state` 在续跑阶段 `turn` 回退，并防卫 `activeSessionRun` 尚未完成 `launch` 时并发读取 `0L`；为无锁跨线程读取的 `activeSessionRun`、`lastSettled`、`attempt1Turns` 与 `recoveryCompaction` 补齐 `@Volatile`。
- [修复] `:pi-runtime` 的 `ActiveSessionRun.runRecovery()` 为首次 `planContext` 异常兜底补齐 `CancellationException` 透传，与二次规划异常处理保持一致，避免规划期取消被误报为 `CompactionResult.Failed`。
- [新增] `:pi-runtime` 的 `AgentSessionOverflowRecoveryTest` 清理残留未用变量并新增 `reportsCumulativeTurnsInAgentStateDuringOverflowRetry` 回归验证多轮超限后重试阶段 `agentState().activeRun` 的 `runId` 与累计 `turn`。
- [文档] 双向审查并同步 `AGENTS.MD`（1.2.40）、`README.md`、`docs/designs/kmp-pi-architecture.md`、`docs/specs/kmp-pi/README.md`、`01-agent-core.md`、`03-sessions-context-rpc.md` 与 `06-compatibility-release.md`，修正 `ModelProvider` 的 `fun interface` 声明并补充第 `036` 轮审查及验收记录；JDK 21 全量离线干净构建与 JBR 11 强制重跑全部 7 个模块均通过 337 项测试。 [本轮审查](docs/specs/kmp-pi/03-sessions-context-rpc.md#2026-12-11-第-036-轮全仓双向审查与同步)

## [2026-12-11] - 第 034–035 轮 · 上下文超限恢复、单次重试与双向审查加固

- [新增] `:pi-ai` 的 `ContextOverflow.kt`（`isContextOverflowErrorMessage`、`ModelFailure.isContextOverflow`、`Message.Assistant.isRecoverableLength`）识别服务端上下文超限文言（排除限流/节流报错）、零输出上下文耗尽（99% 窗口）与低于 `maxOutputTokens` 的可恢复 `Length` 停止；`:pi-provider-http` 的 `ChatCompletionFailure.kt` 将无 code 的超限消息脱敏归类为 `context_length_exceeded`。
- [新增] `:pi-agent-core` 的 `AgentRunner.kt` 增加 `replaceIdleMessages`、`continueRun` 与 `continueRunWithOrderedEvents`，支持在空闲分支历史基础上不重复追加用户提示续跑并携带队列；`:pi-session` 的 `SessionLog.planContext` 与 `ContextCompactor.plan` 增加 `requireOverLimit` 参数支持超限恢复下的强制完整 turn 切点规划。
- [新增] `:pi-runtime` 的 `AgentSession.kt`、`SessionRun.kt` 与 `OrderedSessionEvents.kt` 实现显式启用的单次超限恢复重试协调：延迟 `run_end`、用 `context_edit` 省略失败回复而不重放已执行工具、`RECOVERY_COMPACTION` 期间保持 `steer`/`follow_up` 归属与 `isCompacting`/`pendingInputCount` 状态、提交唯一 `run_end` 与 `SessionSettled`，并在 `attach` 与 `setModel` 公开 `overflowRecovery` / `maxOutputTokens` 策略校验及 `overflowRecoveryEnabled`。
- [新增] `:pi-cli` 的 `CliOptions.kt`、`CliSession.kt`、`Main.kt`、`JsonEventProjection.kt`、`JsonOutput.kt` 与 `RpcMode.kt` 接入 `--overflow-recovery`，支持 print/JSONL/RPC 恢复事件 `session_compaction`（含 `reason: "overflow"`、`willRetry`）及 `get_state`、`set_model`、`new_session`、`switch_session` 策略继承。
- [修复] 双向审查修复 `AgentSession.startPrompt` 提示前 `finally` 可能在即时超限下误清 `RECOVERY_COMPACTION` 的 `compacting` 标志、`ActiveSessionRun` 在 `startAttempt2` 之前释放 `compacting` 导致的短暂空闲窗口、`startAttempt2` 返回边界取消时漏发 `SessionEvent.Compaction(..., willRetry = true)`、首轮到恢复期过渡取消丢失 `pendingInputs`、`runRecovery` 二次 `planContext` 异常未捕获，以及 `ContextOverflow.isRecoverableLength` 零输出提示 token 计数漏算 `cacheWriteTokens` 的问题。
- [新增] 补齐并验证 20 项回归测试（`ContextOverflowTest` 2 项、`AgentRunnerTest` 1 项、`OpenAiChatCompletionsProviderTest` 1 项、`ContextCompactorTest` 1 项、`AgentSessionOverflowRecoveryTest` 11 项、`OverflowRecoveryCliTest` 4 项），覆盖即时超限状态连续性、仅 `follow_up` 续跑、切换期与提交期取消、摘要模型中止恢复与无 `--context-window` 时 `--rpc-models` 动态开关。
- [文档] 同步 `AGENTS.MD`、`README.md`、`docs/code-style-guide.md`、`docs/designs/kmp-pi-architecture.md`、`docs/specs/kmp-pi/README.md` 及阶段 1–4、6 文档并补齐 `2026-12-11` 验收记录。JDK 21 完整离线干净构建执行 72 项任务通过 336 项测试，JBR 11 强制重跑受影响六个模块通过 288 项测试，7 个发行包 JAR 的 749 个类均为 Java 11 字节码。 [本轮验收](docs/specs/kmp-pi/03-sessions-context-rpc.md#2026-12-11-超限恢复与双向审查验收)

## [2026-12-09] - 第 033 轮双向审查 · 摘要终止回复与清理边界

- [修复] `AgentSession.compactBranch` 在独立的结构化收集作用域内捕获首个终止回复，等待 provider 流清理及子协程退出。清理异常不再使完整摘要丢失或覆盖原停止原因及校验结果，子协程失败不再泄漏到提示提交方；摘要生成期间保持会话互斥。
- [修复] 显式与提示前自动摘要在写入前核验调用方及宿主取消，即使已收到摘要回复仍撤回可选摘要及未接纳提示，进入提交区后沿用同步与投影更新契约。
- [新增] `AgentSessionSummaryCleanupTest` 的 8 项公共回归覆盖首个回复、模型失败/截断/工具/空白校验、provider 局部取消、子协程清理及失败隔离、调用方和宿主取消、自动摘要与运行终止及唯一会话收尾的顺序和日志重开。两项缺陷回归在修复前失败，修复后通过。
- [文档] 同步 `AGENTS.MD`、README、编码规范、架构蓝图、阶段索引及阶段 3、6，明确摘要与内核回复在提交前取消时的不同处理。JDK 21 完整离线干净构建通过 316 项测试；JBR 11 强制重跑内核、会话、运行时及 CLI 的 246 项测试全部通过。保持七个模块、既有依赖与 Java 11 目标。 [本轮验收](docs/specs/kmp-pi/03-sessions-context-rpc.md#2026-12-09-摘要清理边界验收)

## [2026-12-09] - 第 032 轮双向审查 · 运行终止记录与恢复诊断

- [新增] `:pi-session` 的 `RunStartMetadata`、`RunEndMetadata`、`RunOutcome` 与追加接口，以首条用户消息 ID 关联跨进程运行，保存六种停止原因、轮数、类型化失败和冻结的未消费队列。完整活跃分支的 `runDiagnostics` 报告异常及无终止记录的 `OUTCOME_UNKNOWN`，不改变模型历史、工具结果、turn 或用量。
- [修改] `AgentRunJournal` 增加默认生命周期钩子，`AgentRunner` 在锁外等待终止同步后交付唯一收尾，期间保持忙碌并拒绝晚到队列；提交中的取消不覆盖冻结结果。`AgentSession` 接通同步写入，终止写入失败要求重开，以文件中的完整记录为准。
- [新增] CLI 恢复与分支选择通过 `session_recovery.runs` 交付运行诊断，print 报告原因及已记录队列数量。恢复不重放队列和工具；进程没有完整收尾时，尚未成为 turn 的队列文本不保证落盘。
- [验证] 新增 2 项内核、5 项会话和 4 项运行时公共回归，扩充强制结束 JVM/CLI 进程、RPC 队列恢复及原始条目查询。JDK 21 完整离线干净构建通过 308 项测试，JBR 11 强制重跑内核、会话、运行时及 CLI 的 238 项测试全部通过。同步工程入口、README、编码规范、架构、阶段索引及阶段 1、2、3、4、6；保持七个模块、既有依赖和 Java 11 目标。 [本轮验收](docs/specs/kmp-pi/03-sessions-context-rpc.md#2026-12-09-运行终止记录验收)

## [2026-12-09] - 第 031 轮双向审查 · RPC 条目查询与分支选择

- [新增] 持久 RPC 的 `get_entries` 从同一快照返回追加顺序的原始 KMP schema 1 条目及 leaf，支持稳定 ID 的 `since` 游标，包含压缩前历史、编辑原文和废弃分支。运行或摘要期间可查询，未知游标及内存会话返回错误。
- [新增] `set_leaf` 在空闲时复用 `AgentSession.setLeaf`，同步选择已有节点或显式 null 后回执 leaf 与序号，再交付完整分支的可选恢复诊断。保留当前宿主模型、provider、预算、工具和运行 ID；后续 abort、查询及 EOF 等待提交和输出，历史工具不执行。
- [新增] `RpcBranchTest` 的 6 项回归与 `RpcSessionEntries.kt` 快照编码。覆盖字段及 Unicode 校验、原始条目及元数据往返、增量游标、摘要及编辑重新投影、工具结果、模型与运行 ID、新根重开、运行及两类摘要互斥、查询、写入冲突恢复和受控写入的命令顺序。
- [文档] 同步 `AGENTS.MD`、README、编码规范、架构、阶段索引和阶段 2、3、4、6，明确 KMP 条目字段、显式 null、故障后查询范围与回执顺序；修正 SDK 分支入口的过期描述。JDK 21 完整离线干净构建通过 297 项测试，JBR 11 强制重跑运行时及 CLI 通过 120 项。保持七个模块、既有依赖和 Java 11 字节码目标。 [本轮验收](docs/specs/kmp-pi/03-sessions-context-rpc.md#2026-12-09-rpc-条目与分支选择验收)

## [2026-12-09] - 第 030 轮双向审查 · 运行时会话内分支选择

- [新增] `AgentSession.setLeaf(leafId)` 在空闲时选择已有条目或 null 空分支，先同步 `set_leaf`，再按父链刷新内核历史、摘要、编辑与恢复诊断。保留宿主 provider、实际模型、预算、工具及递增运行 ID，历史工具只回放日志，原始条目完整保留。
- [修复] 分支回退可能绕过其他路径上的模型变更，原挂接位置不足以证明旧 provider 用量可复用。成功选择后重置用量基线，后续新回复可重新计量；规划在接纳锁内读取基线与位置，模型或分支提交期间拒绝规划及提示，压缩返回忙碌。
- [新增] `AgentSessionBranchTest` 的 12 项公共回归与 `JvmAgentSessionRecoveryTest` 的 1 项文件回归，扩充模型切换的互斥断言。覆盖分支、新根、历史投影、工具结果、配置与用量、两类摘要、取消、最终写入、同句柄及其他句柄冲突、I/O、结果未知和重新挂接。
- [验证] JDK 21 完整离线干净构建通过 291 项测试，JBR 11 强制重跑运行时和 CLI 通过 114 项。同步 `AGENTS.MD`、README、编码规范、架构、阶段索引及阶段 1、3、6；保持既有依赖与 Java 11 目标。下一切片建议接入持久 RPC 的条目查询与分支选择。 [本轮验收](docs/specs/kmp-pi/03-sessions-context-rpc.md#2026-12-09-运行时分支选择验收)

## [2026-12-09] - 阶段 3 · RPC 模型目录与空闲切换

- [新增] `CliModels.kt` 与 `--rpc-models <文件>` 在创建会话前读取宿主 UTF-8 JSON 目录，各模型显式配置输出上限与可选窗口，共用端点及凭据。`get_available_models` 返回目录，`set_model` 仅在空闲且此前收尾输出结束后接纳。
- [修改] `RpcAgent` 使用当前不可变模型配置驱动实际请求、两类摘要、状态及新建/切换会话。内存模式保留同一内核、历史和运行 ID；持久模式复用 `AgentSession.setModel` 同步记录后发布配置及回执。省略窗口关闭该模型的压缩，重复选择仍写日志，独立进程重启以启动参数为准。
- [修复] 显式压缩的配置校验与诊断同时支持启动窗口和模型目录预算。模型选择写入冲突后保留旧配置并要求重开，已接纳写入在后续 abort、状态和 EOF 前完成；连接更换会话后仍保留此前写入故障的退出码。
- [新增] `RpcModelTest` 的 8 项回归覆盖目录格式、路径、UTF-8、失败不建日志、命令校验、工具反馈、模型及输出上限、摘要与预算、运行 ID、忙碌互斥、重复选择、日志替换与重启、冲突恢复和受控提交时的命令顺序。
- [验证] JDK 21 完整离线干净构建通过 278 项测试，JBR 11 运行时和 CLI 通过 101 项；安装后的 Windows 脚本通过模型目录、切换和状态探针。同步工程入口、README、编码规范、架构、阶段索引及阶段 2、3、6。 [本轮验收](docs/specs/kmp-pi/03-sessions-context-rpc.md#2026-12-09-rpc-模型切换验收)

## [2026-12-05] - 双向审查 · 终止回复清理边界与完整验收

- [修复] `AgentRunner.readAssistant` 在收到首个 `Finished` 时捕获回复，再等待 provider 流清理与子协程退出，避免清理期间取消或异常将完整回复覆盖成旧草稿或流错误。正文、停止原因、用量及工具调用保留，正常校验和取消时禁止执行工具的约束继续有效。
- [新增] `AgentCancellationTest` 的 3 项公共回归覆盖全部停止原因、资源与子协程清理、清理异常、工具结果及唯一收尾；`AgentSessionModelChangeTest` 增加 1 项回归，验证模型切换后取消仍同步完整工具意图、会话收尾、用量及重新打开后的未知结果回灌。缺陷回归在修复前失败，修复后通过。
- [验证] 通过一次联网发行包构建补齐既定 `slf4j-nop:2.0.17` 缓存，随后 JDK 21 完整离线构建通过 270 项测试，含此前受阻的 55 项 CLI 发行包回归。JDK 11 内核及运行时 63 项通过，CLI 在校验字节一致的 C 盘临时发行包和完整 classpath 下通过全部 55 项；本机 F 盘类加载 I/O 超时保留为环境限制，未放宽测试超时或排除用例。依赖版本及仓库构建配置未变。
- [文档] 同步 `AGENTS.MD`、README、编码规范、架构蓝图、阶段索引及阶段 1、3、4、6，更新首个终止回复契约、SDK 模型选择入口及当前缓存状态，保留历史失败记录。RPC 模型切换继续留待下一切片。 [本轮验收](docs/specs/kmp-pi/03-sessions-context-rpc.md#2026-12-05-终止回复清理边界验收)

## [2026-12-05] - 阶段 3 · 运行时空闲模型切换

- [新增] `AgentSession.setModel(model, provider, automaticCompactionBudget)` 在空闲时同步 `model_change`，再以同一不可变配置发布宿主提供的 provider、模型与预算。只读 `model` 和 `automaticCompactionBudget` 反映已发布配置，省略预算关闭自动压缩，重新挂接继续由宿主选择配置。
- [修复] 默认显式摘要在接纳锁内捕获 provider 和模型，普通请求与自动摘要使用已发布配置。切换与提示、工具、队列、压缩及日志收尾互斥；进入写入区后取消仍完成配置发布，冲突或结果未知的写入要求重新打开。相同 ID 的 provider 替换同样使旧用量失效；挂接与切换校验非空白和有效 Unicode 模型字段。
- [新增] `AgentSessionModelChangeTest` 的 11 项公共回归覆盖实际工具循环、历史和运行 ID、两类摘要与预算、用量重新计量、互斥、最终日志写入、取消、无效字段、冲突、I/O 及结果未知后的恢复。
- [文档] 同步工程入口、编码规范、README、架构蓝图、阶段索引和阶段 3、6。JDK 21 六库 211 项测试、JDK 11 会话及运行时 119 项测试，以及 CLI 测试源码编译通过；CLI 发行包和全量离线构建仍受基线 `slf4j-nop:2.0.17` 缓存缺失阻塞。RPC 模型切换留待下一切片。 [本轮验收](docs/specs/kmp-pi/03-sessions-context-rpc.md#2026-12-05-运行时模型切换验收)

## [2026-12-05] - 阶段 3 · 显式模型选择的日志与分支恢复

- [新增] `SessionRecord.Kind.MODEL_CHANGE`、`modelChange: ModelId` 与 `SessionLog.appendModelChange` 保存显式选择，JVM Pi v3 导入保留源字段、ID、父链及时间。`SessionProjection.lastModelChange` 从完整活跃分支读取，不受压缩或文本编辑影响；请求配置仍由宿主提供，运行时及 RPC 切换留待后续切片。
- [修复] 模型记录不再被导入器静默省略，不产生模型消息、真实 turn 或工具批次边界；规划让模型变更前的 provider 用量失效。修正 CLI 的过期上下文省略拒绝断言，改用不支持的图像替换，并扩充已有导入夹具的模型与分支断言。
- [新增] 5 项公共会话、3 项 JVM 导入及 1 项公共运行时回归，覆盖分支、压缩、编辑、工具配对、计量、同步取消、半写及完整坏记录、非法字段与源文件保护，以及恢复请求使用宿主模型。
- [文档] 同步工程入口、编码规范、README、架构蓝图、阶段索引及阶段 3、6。JDK 21 六库 200 项测试、JDK 11 受影响两模块 108 项测试及 CLI 测试源码编译通过；CLI 发行包和全量离线构建仍受基线 `slf4j-nop:2.0.17` 缓存缺失阻塞。 [本轮验收](docs/specs/kmp-pi/03-sessions-context-rpc.md#2026-12-05-模型变更记录验收)

## [2026-12-05] - 双向审查 · 省略消息后的旧日志工具归属

- [修复] `SessionProjector` 在工具批次遍历期间应用上下文编辑，省略 user、assistant 或自定义消息仍保留原批次边界，避免旧 `kind=message` 的工具结果因调用 ID 复用而错误确认更早的调用。省略首个有效结果也不再使后续重复结果补位；错名结果不占用调用。编辑条目仍不结束原始意图，原始日志与恢复诊断保持有效。
- [新增] `SessionContextEditTest` 增加 3 项回归，`AgentSessionTest` 增加 1 项回归，覆盖同 ID 的多个批次、孤立及重复结果、错名结果、Pi 压缩保留区、分支重选、重新打开及实际模型请求。两项缺陷回归在修复前失败，修复后通过。
- [文档] 同步 `AGENTS.MD`、README、编码规范、架构蓝图、阶段索引和阶段 3、6，补齐旧日志配对策略及上下文编辑的用量失效边界。JDK 21 强制重跑六库共 191 项测试，JDK 11 通过受影响两模块的 99 项测试，CLI 测试源码编译通过；CLI 发行包和完整离线构建仍被现有 `slf4j-nop:2.0.17` 缓存缺失阻塞。 [本轮验收](docs/specs/kmp-pi/03-sessions-context-rpc.md#2026-12-05-省略消息的工具批次验收)

## [2026-12-05] - 阶段 3 · 分支上下文文本编辑

- [新增] `ContextEditMetadata`、`SessionRecord.Kind.CONTEXT_EDIT` 与 `SessionLog.appendContextEdit` 保存祖先消息的替换文本或省略标记。JVM Pi v3 导入支持 null、省略与空文本的区别及纯文本块 LF 合并，按源父链验证目标，非法输入保留源文件且不发布目标。
- [修复] `SessionProjector` 先按压缩范围选择最后一次编辑，再生成模型历史，保留原角色及元数据、过滤孤立结果。编辑不关闭原始工具意图，完整分支恢复诊断仍按落盘结果判断。`ContextCompactor` 让编辑前用量失效，规划与原生提交继续使用编辑后的可见真实 turn。
- [新增] 4 项公共会话、3 项 JVM 导入、1 项公共运行时回归，以及 1 项 CLI 发行包回归和合成夹具，覆盖分支、压缩、工具批次、角色和元数据、恢复请求、坏记录保护与预算。
- [文档] 同步工程入口、编码规范、README、架构蓝图、阶段索引和阶段 3、6 契约。JDK 11 与 21 各通过会话及运行时的 95 项测试，CLI 测试源编译通过；CLI 发行包及全量离线构建仍受现有 `slf4j-nop:2.0.17` 缓存缺失阻塞，未计为通过。 [本轮验收](docs/specs/kmp-pi/03-sessions-context-rpc.md#2026-12-05-上下文编辑验收)

## [2026-12-05] - 阶段 3 · 重复压缩的最近摘要投影

- [修复] `SessionProjector` 只在切点投影最近压缩摘要，保留范围内的旧原生/Pi 摘要不再重复发送、不再提前闭合工具批次，避免丢失已确认工具结果及污染 token 预算和后续摘要输入。原始日志、分支选择和完整分支恢复诊断保持有效。
- [新增] 2 项公共回归、1 项 JVM 导入回归、1 项 CLI 发行包回归及合成夹具，覆盖三种切点、已确认与缺失结果、耗时、system 快照与补丁、旧分支重选及再次原生压缩。
- [文档] 同步架构蓝图、阶段索引、阶段 3 与兼容矩阵，记录双向审查与实际验证。JDK 21 和 JDK 11 各通过会话及运行时的 87 项测试，CLI 测试源编译通过；CLI 执行及全量离线构建因现有基线依赖 `slf4j-nop:2.0.17` 未缓存而阻塞，未计为通过。 [本轮验证](docs/specs/kmp-pi/03-sessions-context-rpc.md#2026-12-05-重复压缩验收)

## [2026-12-04] - 阶段 3 · Pi v3 自定义文本消息导入与可见 turn 校验

- [新增] `SessionRecord.Kind.CUSTOM_MESSAGE` 与 `CustomMessageMetadata` 保存文本、`customType`、`display` 和可选 JSON 详情。`PiSessionImporter` 支持字符串、纯文本块及空正文回退，沿父链继承 system 状态；隐藏与显示正文均进入模型，展示元数据及详情保留在日志中。
- [修复] 自定义消息闭合此前工具批次且不产生真实用户 turn。`SessionState` 原生压缩校验复用规划器的可见投影，拒绝只省略注入上下文或使用已被 Pi 摘要省略的旧 turn 的计划。
- [新增] 3 项公共恢复回归、3 项 JVM 导入回归、1 项 CLI 发行包回归及合成夹具，覆盖空正文、详情校验、父链与分支隔离、工具批次、直接及元数据压缩切点、坏记录保护和两次独立进程恢复。历史工具不会执行，非法导入保留原文件且不发布目标。
- [文档] 同步工程入口、编码规范、README、架构蓝图、阶段索引及阶段 3、6 契约。Corretto 17 离线干净构建通过 229 项测试，受影响三个模块在 JBR 11 下通过 137 项测试。 [第 028 轮验收](docs/specs/kmp-pi/03-sessions-context-rpc.md#第-028-轮验收)

## [2026-12-04] - 阶段 3 · Pi v3 分支摘要导入与双向审查

- [新增] `SessionRecord.Kind.BRANCH_SUMMARY` 与 `BranchSummaryMetadata` 保存摘要原文及 `fromId` 来源。`PiSessionImporter` 按 `parentId` 保留分支与 system 状态，支持 `root` 或导出文件未包含的来源，继续应用后续段落补丁。
- [修复] `SessionProjector` 按上游格式投影分支摘要并闭合此前工具批次，保留缺失结果诊断。上下文规划不将摘要计作用户 turn；`SessionState` 收紧原生切点校验，拒绝只省略分支摘要的计划。
- [新增] 3 项公共恢复回归、3 项 JVM 导入回归、1 项 CLI 发行包回归及合成夹具，覆盖父链指令隔离、工具关联、后续压缩、坏记录与源文件保护，以及两次独立进程恢复。恢复不执行历史工具，来源分支指令不进入模型请求。
- [文档] 同步工程入口、编码规范、README、架构蓝图、阶段索引及阶段 3、6 契约。Corretto 17 离线干净构建通过 222 项测试，受影响三个模块在 JBR 11 下通过 130 项测试。 [第 027 轮验收](docs/specs/kmp-pi/03-sessions-context-rpc.md#第-027-轮验收)

## [2026-12-04] - 阶段 3 · Pi v3 压缩摘要导入

- [新增] `CompactionMetadata` 按 `CompactionSource` 区分原生与 Pi v3 摘要，导入保留未知摘要模型、非负 token 计数及完整 system 快照。`PiSessionImporter` 验证源父链切点，支持自引用省略旧对话，并将元数据切点映射到保留范围内的首个已导入条目。
- [修复] `SessionProjector` 按压缩快照重建 system 首部，支持快照后的段落补丁；模型历史只回放可见调用对应的结果，未确认调用诊断仍覆盖完整分支。`ContextCompactor` 不将摘要视为新用户 turn，导入后可继续按完整 turn 原生压缩，旧请求用量回退估算。
- [新增] 2 项公共恢复回归、4 项 JVM 导入回归及 1 项 CLI 发行包回归，覆盖分支、工具批次内切点、零计数、未知来源、坏记录、源文件保护和两次跨进程恢复，历史工具不会执行。
- [文档] 同步工程入口、编码规范、README、架构蓝图、阶段索引及阶段 3、6 契约。Corretto 17 离线干净构建通过 215 项测试，受影响的三个模块在 JBR 11 下通过 123 项测试。 [第 026 轮验收](docs/specs/kmp-pi/03-sessions-context-rpc.md#第-026-轮验收)

## [2026-12-04] - 阶段 3 · System checkpoint 与 Pi 段落补丁导入

- [新增] `SessionRecord.Kind.SYSTEM_CHECKPOINT` 与 `SessionLog.appendSystemCheckpoint` 保存完整 system 提示，公共投影从活跃分支选取最近快照，支持清空和后续普通 system 追加。checkpoint 穿插工具批次时保留意图与结果关联，沿用日志的同步、取消和坏记录恢复边界。
- [新增] JVM Pi v3 导入沿源父链累积 system 正文，按名称替换、删除或重新加入段落，并写为完整 checkpoint。元数据继承对应父节点状态，兄弟分支互不影响。新增 7 项会话测试、1 项 CLI 发行包测试与合成夹具，验证两次跨进程恢复和宿主工具授权。
- [修复] `ContextCompactor` 在 system checkpoint 改变请求前缀后回退估算，只采用晚于最近摘要及 checkpoint 的 provider 用量。覆盖 checkpoint 在原生压缩前后的恢复行为。
- [文档] 同步工程入口、编码规范、README、架构、阶段索引与阶段 3、6 契约。Corretto 17 离线干净构建通过 208 项测试，受影响三个模块在 JBR 11 下通过 116 项测试。Pi 压缩记录导入仍待后续切片。 [第 025 轮验收](docs/specs/kmp-pi/03-sessions-context-rpc.md#第-025-轮验收)

## [2026-12-04] - 第 024 轮双向审查 · 会话 JSON 校验与导入耗时

- [修复] `SessionLog` 在写入前校验工具参数与结构化详情中的 JSON 字面量，恢复时先校验原始 JSON 树。非法裸值返回 `INVALID_RECORD` 或带有效前缀的 `Corrupt`，保留原位置及文件字节。`:pi-ai` 为数组和标量详情增加校验入口，并保留已有对象入口。
- [修复] `PiSessionMessage` 保留工具结果的可选 `durationMs`，区分零与缺省，拒绝负数、小数、字符串、null 及越界数值。新增 3 项会话回归并扩充导入与 CLI 发行包夹具，核对错误行号、源文件保护和恢复后的工具元数据。
- [修改] 补记提交 `a2ce80c` 已交付的 JVM Pi JSONL v3 文本导入、CLI `--import-session`、分支及工具结果映射与原文件保护。以本轮重新验证的结果补齐验收记录，修复指向不存在的第 021 轮记录的链接。
- [文档] 同步 `AGENTS.MD`、README、编码规范、架构蓝图、阶段 1、3、6 与阶段索引。Corretto 17 离线干净构建通过 200 项测试；受影响的五个模块在 JBR 11 重新通过 130 项测试。 [第 024 轮验收](docs/specs/kmp-pi/03-sessions-context-rpc.md#第-024-轮验收)

## [2026-12-04] - 阶段 3 · JVM RPC 切换会话

- [新增] `RpcConnection` 接纳空闲时的 `switch_session`，复用 `CliSession` 的路径校验和恢复流程。成功后 `get_state` 显示目标会话及活跃分支状态，半写尾行和未确认调用在回执后的 `session_recovery` 中报告。
- [修复] 目标打开失败时连接继续使用原会话。写入冲突后可在同一连接重开当前日志并继续提交，已发生的故障仍计入退出状态。
- [修改] `RpcModeTest` 新增 4 项发行包回归并扩充 3 处忙碌检查。Corretto 17 和 JBR 11 各通过 191 项 JVM 测试，离线干净构建和 JBR 11 发行包跨进程恢复通过。
- [文档] 同步工程入口、架构、阶段索引、CLI 与会话契约及兼容矩阵，记录固定上游对照和实测结果。 [第 020 轮验收](docs/specs/kmp-pi/03-sessions-context-rpc.md#第-020-轮验收)

## [2026-12-04] - 阶段 3 · JVM RPC 新建会话

- [新增] `RpcConnection` 接纳空闲时的 `new_session`。`CliSession` 复用启动时的创建和挂接路径，持久模式同步提交同目录的 `<sessionId>.jsonl`，内存模式创建空会话。`get_state` 报告新标识。
- [修复] 创建前等待上一项操作的终态输出，活动运行、提示接纳或压缩期间返回忙碌。创建失败后连接仍可使用当前会话，替换前的日志写入故障继续计入进程退出状态。
- [修改] `RpcModeTest` 新增 3 项发行包用例并扩充忙碌与写入故障的回归。Corretto 17 和 JBR 11 各通过 187 项 JVM 测试，离线干净构建及 JBR 11 跨进程恢复验证通过。
- [文档] 同步工程入口、架构、阶段索引、CLI 与会话契约和兼容矩阵，记录固定上游对照和实测结果。 [第 019 轮验收](docs/specs/kmp-pi/03-sessions-context-rpc.md#第-019-轮验收)

## [2026-12-04] - 阶段 3 · JVM RPC 显式压缩

- [新增] `RpcConnection` 接纳持久会话的 `compact`，通过 `RpcCompaction` 复用启动时的上下文预算与 `AgentSession.compact`，回执报告已提交摘要、切点和计量，或预算内跳过。
- [修复] 显式压缩期间拒绝并发提示和压缩，状态查询仍可使用。`abort` 和 EOF 等待摘要收尾。`SessionLog.activeLeaf()` 让 RPC 在写入区取消时依据实际提交的摘要回执。
- [新增] `RpcModeTest` 新增 5 项回归并扩充忙碌检查。Corretto 17 与 JBR 11 各通过 184 项 JVM 测试，离线干净构建及 Java 11 发行包验证通过。
- [文档] 同步工程入口、架构蓝图、阶段索引、CLI 与会话契约及兼容矩阵，记录固定上游的手动压缩行为与本地验收。 [第 018 轮验收](docs/specs/kmp-pi/03-sessions-context-rpc.md#第-018-轮验收)

## [2026-12-04] - 阶段 3 · JVM RPC 输入队列

- [新增] `RpcConnection` 接纳 `steer`、`follow_up` 和 `prompt.streamingBehavior`。内存与持久会话沿用运行 ID 入队及 `get_state` 的待处理计数，RPC 通过 `agent_settled.pendingInputs` 交还未消费文本。
- [修复] 将工程入口、架构和兼容矩阵中的失效 RPC 验收链接更新到已验证的轮次。 [本轮验收](docs/specs/kmp-pi/03-sessions-context-rpc.md#第-017-轮验收)
- [修改] `RpcModeTest` 新增队列顺序、写入时机及模型失败回归，扩充取消、恢复和参数校验。Corretto 17 与 JBR 11 各通过 179 项 JVM 测试，离线干净构建通过。
- [文档] 同步工程规范、架构蓝图、阶段总览、CLI 契约和兼容矩阵，记录固定上游对照与实测命令。

## [2026-12-03] - 阶段 3 · 提示前自动压缩与会话收尾

- [新增] `AgentSession` 可按宿主预算在接纳新提示前压缩完整用户 turn。`SessionRun` 提供摘要结果和 `SessionSettled`，持久 CLI 用 `--context-window` 启用自动压缩并输出 `session_compaction`。
- [修复] 保全取消期间已进入写入区的摘要并丢弃待接纳提示。摘要模型失败时沿原分支继续。接纳前在读取内核状态后检查日志写入结果，写入失败时要求重新打开日志。
- [修改] JSONL 持久运行从 `SessionSettled` 生成 `agent_settled`。新增 11 项回归，Corretto 17 与 JBR 11 各通过 170 项 JVM 测试，离线干净构建通过。
- [文档] 同步工程入口、架构、CLI 和运行时契约、SDK 接线与兼容矩阵，并记录双向审查及实测结果。 [第 013 轮验收](docs/specs/kmp-pi/03-sessions-context-rpc.md#第-013-轮验收)

## [2026-12-03] - 阶段 3 · 压缩摘要提交与恢复投影

- [新增] `AgentSession.compact` 在空闲时按完整用户 turn 生成摘要，`SessionLog.appendCompaction` 校验计划位置，在 schema 1 日志保存摘要、首个保留 turn、压缩前计数和摘要模型来源。
- [修复] `SessionProjector` 根据最近摘要重建模型历史，同时从完整活跃分支报告未确认的工具调用。`ContextCompactor` 用摘要后的历史选择切点，并从新请求前缀重新计量。`AgentRunner.replaceIdleMessages` 同步内核消息及后续请求所用上下文。
- [新增] 会话、运行时和 CLI 增加 11 项回归用例，覆盖重复压缩、过期计划、坏记录、生成失败、取消及跨进程恢复。Corretto 17 和 JBR 11 各通过 159 项 JVM 测试，离线干净构建通过。
- [文档] 同步工程入口、README、编码规范、架构及受影响阶段的契约与实测结果。 [第 012 轮验收](docs/specs/kmp-pi/03-sessions-context-rpc.md#第-012-轮验收)

## [2026-12-03] - 阶段 3 · 上下文预算与完整 turn 切点

- [新增] `:pi-session` 的 `ContextBudget` 根据模型窗口、输出预留及当前工具 schema 评估超限。匹配当前配置的 provider 用量优先，缺失时估算投影消息。分量计量涵盖输入、输出和缓存读写。
- [新增] `SessionLog.planContext` 与 `AgentSession.planContext` 提供只读规划。`ContextCompactor` 在活跃分支上按完整用户 turn 选择切点，保留最近的工具批次及 system 消息，并返回计划对应的日志位置。
- [修改] `SessionProjector` 为规划传递实际投影消息的落盘位置，切点复用原有的工具关联和 `OUTCOME_UNKNOWN` 反馈。运行时按当前挂接范围采用可比用量，历史回复按当前配置估算。
- [新增] 9 项公共测试覆盖计量和规划，JVM 进程中断夹具增验恢复规划。Corretto 17 与 JBR 11 各通过 148 项 JVM 测试，离线干净构建通过。
- [文档] 同步工程入口、README、编码规范、架构及阶段 3 和阶段 6 的契约与验收。 [第 011 轮验收](docs/specs/kmp-pi/03-sessions-context-rpc.md#第-011-轮验收)

## [2026-12-03] - 阶段 3 · JVM CLI 持久会话

- [新增] `:pi-cli` 在 print 和 JSONL 模式支持 `--new-session` 创建会话及 `--session` 恢复活跃分支。`AgentSession` 回灌已确认结果和结果未知的历史调用，JSONL 沿用会话 ID 与创建时间，并用 `session_recovery` 报告恢复结果。
- [修复] `SessionLog.open` 支持在文件锁内校验工作区标识，在处理半写尾行前拒绝工作区不符的日志。CLI 在运行中写入失败时完成流式收尾，并以退出码 `1` 报告故障。
- [新增] `SessionModeTest` 的 5 项发行包测试覆盖跨进程续跑、强制终止、工具结果恢复、工作区绑定和写入失败。Corretto 17 与 JBR 11 各通过 139 项 JVM 测试，离线干净构建和两套 JDK 的 `kmp-pi.bat` 创建与续跑均通过。
- [文档] 同步工程入口、README、架构、编码规范、阶段 2–3 契约与阶段 6 兼容矩阵。 [第 010 轮验收](docs/specs/kmp-pi/03-sessions-context-rpc.md#第-010-轮验收)

## [2026-12-03] - 阶段 3 · AgentSession 持久运行与恢复审查

- [新增] 注册 `:pi-runtime` 的公共 `AgentSession`，从已打开的 `SessionLog` 挂接会话。每次模型请求投影活跃分支，保留已知结果并报告未确认调用。
- [修复] `AgentRunner` 通过 `AgentRunJournal` 等待工具意图和结果提交，写入失败时停止推进。取消期间同步已取得的结果和助手草稿，恢复时根据落盘记录补齐工具响应。
- [新增] 7 项运行时测试覆盖写入顺序、故障、取消和强制终止 JVM 子进程后的恢复。Corretto 17 和 JBR 11 各通过 134 项 JVM 测试，离线干净构建通过。
- [文档] 同步工程入口、架构依赖、阶段 1–4 与阶段 6 的相关契约及验收记录。 [第 009 轮验收](docs/specs/kmp-pi/03-sessions-context-rpc.md#第-009-轮验收)

## [2026-12-03] - 阶段 3 · 工具意图、结果与恢复投影

- [新增] `SessionLog` 按意图提交完整的 assistant 工具批次，按意图条目 ID 和 `toolCallId` 提交单个结果。`SessionState` 校验活跃分支上的关联和重复结果。
- [新增] `SessionProjector` 从活跃分支恢复模型消息，为已接纳批次中缺失的工具结果生成 `OUTCOME_UNKNOWN`，并返回未确认调用清单。已确认结果保留落盘的内容、错误、详情与耗时。
- [修改] Schema 1 支持既有消息日志继续追加工具记录。新增 7 项测试覆盖分支切换、调用 ID 复用、旧格式和中断恢复。JDK 17 和 JDK 11 各通过 127 项 JVM 测试，离线干净构建通过。
- [文档] 同步工程入口、编码规范、架构、阶段总览以及日志和投影契约。 [第 008 轮验收](docs/specs/kmp-pi/03-sessions-context-rpc.md#第-008-轮验收)

## [2026-12-03] - 阶段 3 · JSONL 会话日志与分支恢复

- [新增] `:pi-session` 的 `SessionLog` 追加版本化 header、消息和分支选择，校验连续序号、唯一条目 ID 与活跃 leaf，重启后恢复只读分支快照。
- [新增] `JvmSessionStorage` 在文件锁内同步追加并修复半写尾行，保留损坏或未来版本的原文件。11 项公共与 JVM 测试覆盖竞争写入、取消、损坏诊断和重启恢复。
- [修改] 在 Gradle 注册 `:pi-session`，复用 `:pi-ai` 的消息契约和版本目录中的 Java 11 目标。Corretto 17 与 JBR 11 各通过 120 项 JVM 测试，离线干净构建通过。
- [文档] 同步工程入口、编码规范、架构和阶段 3 的文件格式、API 与实际验收。 [第 007 轮验收](docs/specs/kmp-pi/03-sessions-context-rpc.md#第-007-轮验收)

## [2026-12-03] - 阶段 1–2 · 第 006 轮双向审查

- [修复] `AgentRunner` 在背压和取消期间提交已接收的终止回复，保留停止原因、内容和用量，并为已接纳批次中未完成的调用补齐结果。
- [修复] `ChatCompletionStream` 拼接同索引工具参数时保留空标识占位前的 ID 和名称。`GrepScanner` 缩短长行时保全 UTF-16 代理对。
- [新增] `Message.ToolResult.durationMs` 记录实际执行的工具耗时。`JsonEventProjection` 将该可选字段输出到工具结束事件和工具结果消息，旧记录可按原格式读取。
- [文档] 同步工程入口、架构依赖、阶段 1–3 契约和 Shell 继承环境约定，校正自循环驱动模板中的仓库根目录路径。Corretto 17 和 JBR 11 各通过 109 项 JVM 测试，离线干净构建通过。真实端点 smoke test 待配置。 [本轮回归](docs/specs/kmp-pi/02-provider-tools-cli.md#第-006-轮双向审查)

## [2026-12-03] - 阶段 2 · JVM CLI JSONL 事件模式

- [新增] `:pi-cli --mode json` 输出 Pi 形状的 UTF-8 JSONL 会话头、消息增量、工具生命周期和运行收尾。模型终态通过 `stopReason` 表达，宿主和输出故障由 stderr 与退出码报告。
- [修复] `AgentRunner.promptWithOrderedEvents` 为完整流提供连续序号和锁外背压，取消时可提交尾部。JVM 关闭钩子在模型和工具清理后限时等待 JSONL 写线程，断管时取消活动响应。
- [修改] print 和 JSON 模式共用工作区授权及 HTTP 客户端生命周期。CLI 生产代码复用版本目录中的 Kotlin JSON 序列化依赖。
- [新增] 内核和 CLI 新增 9 项测试，覆盖慢消费者、SSE 回灌、JSONL 顺序、阻塞取消及断管。JDK 11 和 17 各通过 105 项 JVM 测试，离线干净构建通过。
- [文档] 同步工程入口、编码规范、架构与阶段契约，记录本地 SSE、发行包及 Windows Ctrl+C 验收。真实端点 smoke test 待配置。 [JVM CLI JSONL 验收](docs/specs/kmp-pi/02-provider-tools-cli.md#jvm-cli-jsonl-切片)

## [2026-12-03] - 阶段 2 · JVM CLI 单次 print 模式

- [新增] 注册 JVM 应用 `:pi-cli`。`CliOptions` 解析端点、模型与工具参数，`Main` 校验工作区并装配 CIO、`AgentRunner` 和 `JvmWorkspace`，凭据从 `KMP_PI_API_KEY` 读取。`installDist` 生成 `kmp-pi` 的 Windows 与 Unix 启动脚本。
- [新增] CLI 默认授权 `read`、`ls`、`find`、`grep`，支持显式授权写入和平台 shell。print 等待运行结果，以 UTF-8 输出最终回复，使用 stderr 和退出码报告失败与截断。关闭钩子等待运行与客户端清理，标准流写入在运行作用域结束后进行。
- [修复] 通过版本目录将四个 KMP 库与 `:pi-cli` 的 JVM 字节码目标统一为 Java 11，避免发行包的运行要求随构建 JDK 变化。
- [新增] `PrintModeTest` 通过发行包子进程和本地 SSE 验证工具回灌、文件修改、权限门控、标准流和退出码，并覆盖协程取消时的连接收尾。JDK 11 和 17 各通过 96 项 JVM 测试，JDK 17 下离线干净构建通过。
- [文档] 同步工程入口、编码规范、架构蓝图、阶段总览与阶段 2 的 CLI 契约及实测记录。 [JVM CLI 验收](docs/specs/kmp-pi/02-provider-tools-cli.md#jvm-cli-print-切片)

## [2026-12-03] - 阶段 1–2 · 双向审查与契约同步

- [修复] `AgentRunner` 保留 `Error` 和 `Aborted` 回复的终止原因及内容，将工具事件限于已接受的工具批次。`OpenAiChatCompletionsProvider` 在请求历史中补齐缺失工具结果，并在批次闭合后回放暂存的 system 消息。
- [修复] `JvmWorkspaceSearch` 确认额外命中后报告 `find` 和 `grep` 上限，按上游规则处理 `find` 的大小写。`GrepScanner` 校验完整文件的 UTF-8 和 NUL 字节，仅为实际输出的长行设置截断标记。JVM 的 `read` 与 `grep` 共用取消安全的文件流交接。
- [修复] `EditTool` 保留混合行尾文件中未编辑的内容。`JvmWorkspace` 在 I/O 交接处取消时清理暂存文件，文件系统缺少原子移动能力时返回执行错误。`JvmShellRunner` 回收启动交接处取消的进程，并在传入 stdin 前启动超时计时和输出读取。`RollingOutputBuffer` 按 UTF-8 字节预算保留输出尾部。
- [文档] 同步工程入口、架构蓝图、阶段 0–2 规格与验收记录。Windows 11 Corretto 17 下四模块 85 项 JVM 测试与离线干净构建通过。 [架构蓝图](docs/designs/kmp-pi-architecture.md) · [本轮回归](docs/specs/kmp-pi/02-provider-tools-cli.md#2026-12-03-双向审查回归)

## [2026-12-02] - 阶段 2 · 只读辅助工具（ls / find / grep）

- [新增] 在 `:pi-tools` `commonMain` 新增 `GlobMatcher` 与 `ScopedGitIgnore`（[GlobMatcher.kt](pi-tools/src/commonMain/kotlin/pi/tools/GlobMatcher.kt)）、`scanGrepStream` 与 `truncateGrepLine`（[GrepScanner.kt](pi-tools/src/commonMain/kotlin/pi/tools/GrepScanner.kt)）、`WorkspaceSearchOperations`（[WorkspaceSearchOperations.kt](pi-tools/src/commonMain/kotlin/pi/tools/WorkspaceSearchOperations.kt)）、`LsTool`（[LsTool.kt](pi-tools/src/commonMain/kotlin/pi/tools/LsTool.kt)）、`FindTool`（[FindTool.kt](pi-tools/src/commonMain/kotlin/pi/tools/FindTool.kt)）、`GrepTool`（[GrepTool.kt](pi-tools/src/commonMain/kotlin/pi/tools/GrepTool.kt)）与 `LsToolDetails` / `FindToolDetails` / `GrepToolDetails`（[ToolDiagnostics.kt](pi-tools/src/commonMain/kotlin/pi/tools/ToolDiagnostics.kt)）；重构共享可选整数/布尔/字符串参数校验与有界检索提示辅助，消除 `ReadTool` 与新增工具的校验重复，并在 `WorkspaceTools` 新增 `searchTools` 与可选 `searchOperations` 装配入口（[WorkspaceTools.kt](pi-tools/src/commonMain/kotlin/pi/tools/WorkspaceTools.kt)）。
- [新增] 在 `:pi-tools` `jvmMain` 新增 `JvmWorkspaceSearch`（[JvmWorkspaceSearch.kt](pi-tools/src/jvmMain/kotlin/pi/tools/JvmWorkspaceSearch.kt)）并由 `JvmWorkspace` 实现 `WorkspaceSearchOperations`（[JvmWorkspace.kt](pi-tools/src/jvmMain/kotlin/pi/tools/JvmWorkspace.kt)），支持按工作区真实路径校验的排序列目录、`.gitignore` 感知与防越界/防循环符号链接及 NTFS junction 的 glob 查找、以及流式跳过 NUL/非法 UTF-8 二进制文件的内容搜索；`JvmWorkspace.readOnlyTools()` / `readOnlyRegistry()` / `tools()` / `registry()` 默认暴露 `read`、`ls`、`find`、`grep`。
- [新增] 新增 `SearchToolsTest`（6 项 `commonTest`）与 `JvmWorkspaceSearchTest`（4 项 `jvmTest`）并同步更新既有 `JvmWorkspace*`/`JvmShellRunnerTest` 工具列表断言，覆盖 glob/gitignore 语义、参数与正则校验、二进制文件流关闭、上下文去重、长行与输出预算截断、跨平台工作区防逃逸及协程取消收尾；四模块共 78 项 JVM 测试与离线干净构建在 JDK 11 与 JDK 21 下全部通过。
- [文档] 同步更新 [AGENTS.MD](AGENTS.MD)、[README.md](README.md)、[架构蓝图](docs/designs/kmp-pi-architecture.md)、[阶段总览](docs/specs/kmp-pi/README.md) 与 [阶段 2 实施](docs/specs/kmp-pi/02-provider-tools-cli.md)。

## [2026-12-02] - 阶段 2 · 平台进程工具（bash / powershell）

- [新增] 在 `:pi-tools` `commonMain` 新增 `truncateTail` 与 `truncateTrailingUtf8Bytes`（[Truncation.kt](pi-tools/src/commonMain/kotlin/pi/tools/Truncation.kt)）、`RollingOutputBuffer`（[RollingOutputBuffer.kt](pi-tools/src/commonMain/kotlin/pi/tools/RollingOutputBuffer.kt)）、`ProcessExecutionResult` 与 `WorkspaceProcessOperations`（[WorkspaceProcessOperations.kt](pi-tools/src/commonMain/kotlin/pi/tools/WorkspaceProcessOperations.kt)）、`ShellKind` / `ShellToolDetails` / 命令与超时参数校验辅助（[ToolDiagnostics.kt](pi-tools/src/commonMain/kotlin/pi/tools/ToolDiagnostics.kt)）以及 `ShellTool` / `BashTool` / `PowerShellTool`（[ShellTool.kt](pi-tools/src/commonMain/kotlin/pi/tools/ShellTool.kt)），并提取共享 `Utf8ChunkDecoder`（[Utf8ChunkDecoder.kt](pi-tools/src/commonMain/kotlin/pi/tools/Utf8ChunkDecoder.kt)）供 `ReadTool` 与进程流解码复用；在 `WorkspaceTools` 增加 `shellTool` 与可选进程工具注册入口（[WorkspaceTools.kt](pi-tools/src/commonMain/kotlin/pi/tools/WorkspaceTools.kt)）。
- [新增] 在 `:pi-tools` `jvmMain` 新增 `JvmShellPreference`、`JvmShellConfig` 与 `buildFilteredEnvironment`（[JvmShellConfig.kt](pi-tools/src/jvmMain/kotlin/pi/tools/JvmShellConfig.kt)）以及 `JvmShellRunner`（[JvmShellRunner.kt](pi-tools/src/jvmMain/kotlin/pi/tools/JvmShellRunner.kt)），并在 `JvmWorkspace` 增加 `allowShell = false` 默认门控、`defaultShellKind()` 与 `executeCommand` 授权转发（[JvmWorkspace.kt](pi-tools/src/jvmMain/kotlin/pi/tools/JvmWorkspace.kt)），支持工作区 `cwd`、筛选环境（剔除 `KMP_PI_*`、敏感凭据及注入环境变量）、UTF-8 有界流式输出与超时/协程取消时的 `ProcessHandle` 子进程树回收。
- [新增] 新增 `ShellToolTest`（5 项 `commonTest`）与 `JvmShellRunnerTest`（7 项 `jvmTest`），验证尾截断、跨块 CRLF 归一化、流式进度、非零退出/超时局部输出、筛选环境、真实工作区 shell 执行、超长命令回退、子进程树超时与取消立即回收；四模块共 68 项 JVM 测试与离线干净构建在默认 JDK 与 JDK 21 下全部通过。
- [文档] 同步更新 [AGENTS.MD](AGENTS.MD)、[README.md](README.md)、[架构蓝图](docs/designs/kmp-pi-architecture.md)、[阶段总览](docs/specs/kmp-pi/README.md) 与 [阶段 2 实施](docs/specs/kmp-pi/02-provider-tools-cli.md)。

## [2026-12-02] - 阶段 1–2 · 第二次双向审查与文档同步

- [修复] 在 `:pi-tools` 的 `EditDiff`（`computeEditDiff`、`normalizeTrailingEofEqualOps`、`boundDiffBytes`）修复文件末尾无换行符行在追加/删减尾行时丢失 `\ No newline at end of file` 标记及极小 `maxDiffBytes`（`<= 21`）超预算问题；在 `JvmWorkspace` 的 `resolveWriteTarget` 拦截以 `.` / `..` 结尾的目标路径（避免 `missing/.` 创建同名文件）并在 `captureFileStamp` 中按实际读取字节数记录 `FileStamp.size`。
- [修复] 在 `:pi-provider-http` 的 `OpenAiChatCompletionsProvider` 忽略空白 `apiKey`，避免发送空的 `Authorization: Bearer ` 请求头。
- [新增] 在 `AgentRunnerTest`、`OpenAiChatCompletionsProviderTest`、`WriteAndEditToolTest` 与 `JvmWorkspaceWriteEditTest` 补充 `StopReason.Stop` 携带工具调用、`StopReason.ToolUse` 缺失调用保留增量、空白 `apiKey` 与空增量重试、EOF 无换行符 diff 过渡、极小 `maxDiffBytes` 及 `.` / `..` 末段路径拒绝回归用例；四模块共 56 项 JVM 测试在 Windows 默认 JDK 11 与 JDK 21 下全部通过。
- [工程] 在 `.gitignore` 忽略 `__pycache__/` 与 `*.py[cod]`，避免运行 `scripts/auto-loop` 单测产生未跟踪字节码缓存。
- [文档] 同步更新 [README.md](README.md)、[架构蓝图](docs/designs/kmp-pi-architecture.md)、[阶段 1 实施](docs/specs/kmp-pi/01-agent-core.md) 与 [阶段 2 实施](docs/specs/kmp-pi/02-provider-tools-cli.md)。

## [2026-12-02] - 阶段 2 · 工作区写入与编辑工具

- [新增] 在 `:pi-tools` `commonMain` 新增 `WorkspaceWriteOperations`、`WriteTool`、`EditTool`、`EditDiff`（`computeEditDiff` 统一 diff 与 `firstChangedLine` 生成）、`WriteToolDetails` 与 `EditToolDetails`，并在 `ToolDiagnostics` 与 `WorkspaceTools` 抽离共享参数校验与 `writeTools` / `tools` / `registry` 注册入口。
- [新增] 在 `:pi-tools` `jvmMain` 的 `JvmWorkspace` 增加显式写权限门控（`allowWrite = false` 默认只读）、按规范目标路径的协程 `Mutex` 路径锁、`FileStamp`（存在性、大小、mtime、SHA-256）提交前校验、同目录 `.kmp-pi-*.tmp` 临时文件写入与原子移动提交，并发冲突返回 `ToolErrorCode.FILE_CONFLICT`。
- [新增] 补充 `WriteAndEditToolTest`（5 项 `commonTest`）与 `JvmWorkspaceWriteEditTest`（4 项 `jvmTest`），覆盖参数校验、唯一匹配、BOM/CRLF 保留、统一 diff、默认只读拦截、越界/链接/NTFS junction 防护、同文件多别名并发锁、外部修改冲突与取消临时文件清理；四模块 54 项 JVM 测试及离线干净构建通过。
- [文档] 同步更新 [AGENTS.MD](AGENTS.MD)、[README.md](README.md)、[架构蓝图](docs/designs/kmp-pi-architecture.md)、[阶段总览](docs/specs/kmp-pi/README.md) 与 [阶段 2 实施](docs/specs/kmp-pi/02-provider-tools-cli.md)。

## [2026-12-02] - 默认 Antigravity CLI 模型调整为 XHigh

- [修改] 将 `scripts/auto-loop/lib/loop_engine.py`（`DEFAULT_AGY_MODEL`）、`scripts/auto-loop/run-loop.ps1` 与 `scripts/auto-loop/continue-next.ps1` 的默认 `--agy-model` / `-AgyModel` 设为 `gemini-4-hydrogen-xhigh`（`Gemini 4 Hydrogen (XHigh)`），并支持显式传 `default` 或空字符串回退到 `agy` 自身配置；补充 `scripts/auto-loop/lib/test_loop_engine.py` 单测并同步 [自主迭代脚本](docs/agents/auto-loop.md)。

## [2026-12-02] - 阶段 1–2 · 双向审查与回归修复

- [修复] `AgentRunner` 在取消和模型流失败时保留已收到的文本与思考增量，将工具自身的协程超时作为可回灌的工具错误。
- [修复] `OpenAiChatCompletionsProvider` 的历史投影略过失败或取消的 assistant 回复及未匹配的工具结果。`SseEventReader` 支持 CR 行尾，并按正文计算单行字节上限。
- [修复] `ReadTool` 同步参数 schema 与校验，统一尾换行截断统计，保留读取或取消的原始异常。`JvmWorkspace` 在流交接取消时释放句柄，打开文件时禁用跟随最终路径分量的链接。
- [文档] 同步 `AGENTS.MD`、`README.md`、架构蓝图和阶段 0–2 的契约、依赖与验收结果。Windows 上四模块 45 项 JVM 测试及离线干净构建通过。 [双向审查回归](docs/specs/kmp-pi/02-provider-tools-cli.md#双向审查回归)

## [2026-12-02] - 阶段 2 · 只读 read 工作区工具

- [新增] 注册 `:pi-tools`，在 `commonMain` 实现 `ToolErrorCode`、`ReadToolDetails`、`TruncationResult` / `truncateHead`、`WorkspaceReadOperations`、`ReadTool`（含流式 `Utf8ChunkDecoder` 与 `2000` 行 / `50.0KB` 预算控制）以及默认只读注册入口 `WorkspaceTools`。
- [新增] 在 `:pi-tools` `jvmMain` 实现 `JvmWorkspace`，对工作区相对/绝对路径、父路径、符号链接、Windows NTFS junction 与跨卷/盘符相对路径进行规范真实路径校验并按块流式读取。
- [新增] 补充 `ReadToolTest`（6 项）与 `JvmWorkspaceReadTest`（3 项），覆盖跨块 UTF-8、预算截断、取消收尾、临时工作区多轮 `AgentRunner` 回灌、越界/跨卷拦截、符号链接及 Windows junction。
- [文档] 同步更新 [架构蓝图](docs/designs/kmp-pi-architecture.md)、[阶段总览](docs/specs/kmp-pi/README.md) 与 [阶段 2 实施](docs/specs/kmp-pi/02-provider-tools-cli.md)。

## [2026-12-02] - 阶段 2 · OpenAI Chat Completions HTTP provider

- [新增] 注册 `:pi-provider-http`，实现 `OpenAiChatModel` 和 `OpenAiChatCompletionsProvider`，支持 SSE 文本与思考增量、函数调用、用量尾帧、脱敏错误和可配置重试。
- [修复] 在 `ChatCompletionStream` 校验工具 ID 和参数 JSON，在 `SseEventReader` 检测 HTTP 正文截断，并验证超时与协程取消的不同收尾。
- [修改] 在版本目录加入 Ktor 3.2.3 并将序列化统一至 1.8.1。协议测试与 JVM 回环测试验证工具 ID 回灌、传输失败和重试边界。
- [文档] 同步架构、阶段状态和验证命令，记录已验证的 HTTP 切片、工作区工具与 CLI 的后续验收范围。 [阶段 2 实施](docs/specs/kmp-pi/02-provider-tools-cli.md)

## [2026-12-02] - 修复自循环脚本行尾、缓冲与进度心跳

- [修复] 新增 `.gitattributes` 锁定 `*.sh` 与 `gradlew` 为 `LF` 行尾，转换 `scripts/auto-loop/{run-loop,continue-next,stop-loop}.sh` 为 `LF` 并消除对外部 `dirname` 的依赖，避免在 Windows `cmd` / Git `usr/bin/bash` / WSL `bash` 下报错或窗口闪退。
- [新增] 在 `scripts/auto-loop/lib/loop_engine.py`（`format_codex_progress_line`、`run_subprocess_with_logs`、`_configure_stdio`、`_emit`）中强制实时行缓冲输出，为默认静默模式补充 Codex JSONL 实时进度摘要、stderr 转发与周期性空闲心跳（`--heartbeat-seconds` / `-HeartbeatSeconds`，默认 `30` 秒），并在入口脚本设置 `PYTHONUNBUFFERED=1`。
- [修改] 在 `scripts/auto-loop/lib/test_loop_engine.py` 补充进度格式化、心跳线程与参数解析单测，并同步更新 [自主迭代脚本](docs/agents/auto-loop.md)。

## [2026-12-02] - 自主迭代开发脚本（Codex CLI 与 Antigravity CLI）

- [新增] 在 `scripts/auto-loop/` 建立共享调度引擎 `lib/loop_engine.py`（及单元测试 `lib/test_loop_engine.py`）、PowerShell 与 Bash 入口（`run-loop.{ps1,sh}`、`continue-next.{ps1,sh}`、`stop-loop.{ps1,sh}`）以及驱动/专项 Review 提示词模板（`prompts/*.md`），支持 Codex CLI 与 Antigravity CLI 独立或交替开启全新会话迭代、双向 Review 文档同步及验证后自动提交。
- [修改] 更新 `.gitignore` 忽略 `.auto-loop/` 运行态目录，并在 [自主迭代脚本](docs/agents/auto-loop.md)、[AGENTS.MD](AGENTS.MD) 与 [README.md](README.md) 同步脚本设计与使用说明。

## [2026-12-02] - 阶段 1 · Agent 内核

- [新增] 注册 `:pi-ai` 与 `:pi-agent-core`。`ModelProvider`、`Message` 和 `ModelEvent` 定义统一模型流及可序列化的消息契约。
- [新增] `AgentRunner` 与 `ToolRegistry` 实现串行工具批次、按 ID 回灌结果、steering 和 follow-up 队列、状态快照及协程取消收尾。
- [新增] 用脚本化 provider 和内存工具验证模型流、工具错误、队列顺序与背压下的取消，并通过 `.editorconfig` 记录 Kotlin 格式约定。 [阶段 1 验收](docs/specs/kmp-pi/01-agent-core.md)

## [2026-12-01] - 合并 GitHub 初始提交

- [修复] 合并阶段 0 的本地基线与 GitHub 的初始提交，解决 `main` 首次推送被拒的问题。根目录 `LICENSE` 采用远端的 MIT 许可证。

## [2026-12-01] - 阶段 0 · 项目基线

- [新增] 建立 `kmp-pi` Gradle 构建基线，统一 Kotlin Multiplatform、协程、序列化和测试依赖的版本。
- [工程] 初始化独立的 Git 仓库，从阶段 0 开始提交记录。
- [文档] 固定 TypeScript Pi 参考提交 `cb4589849c018d39d096ebe8b1ccf61a90579f7c`，记录阶段 0–6 的实施与验收计划。 [架构蓝图](docs/designs/kmp-pi-architecture.md) · [分阶段实施](docs/specs/kmp-pi/README.md)
