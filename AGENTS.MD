# 项目工程规范

> **版本**：1.2.42
> **更新时间**：2026-12-11

## KMP Pi Agent 实施入口

- [架构蓝图](docs/designs/kmp-pi-architecture.md)记录固定的 TypeScript 上游版本、模块边界和平台路线。
- [分阶段实现](docs/specs/kmp-pi/README.md)记录每阶段的改动范围及验收命令。开始实施时加载对应阶段与相关设计。
- `pi/` 是独立的上游参考检出。兼容性审查读取架构蓝图固定的提交。构建基线使用 Kotlin Multiplatform、Gradle、协程和序列化。
- 阶段 1 的 `:pi-ai` 提供模型契约与上下文超限识别，`:pi-agent-core` 提供公共运行循环、`continueRun` 续跑及工具契约。内核收到首个终止回复时捕获正文、停止原因、用量与调用，等待 provider 清理及子协程结束；期间的取消或清理异常不会覆盖该回复，取消仍补齐已接纳调用的结果。实现与测试分别位于 `commonMain` 和 `commonTest`。 [Agent 内核](docs/specs/kmp-pi/01-agent-core.md)
- 阶段 2 的 `:pi-provider-http` 提供公共 OpenAI Chat Completions 适配器。宿主负责创建 Ktor 客户端并注入凭据，适配器为请求历史中的未闭合工具调用补齐结果、按索引拼接 SSE 工具参数，并将无 code 的服务端超限消息脱敏归类为 `context_length_exceeded`。协议测试位于 `commonTest`，JVM 回环测试位于 `jvmTest`。 [Provider、工作区工具与 JVM CLI](docs/specs/kmp-pi/02-provider-tools-cli.md)
- 阶段 2 的 `:pi-tools` 定义 `read`、`ls`、`find`、`grep`、`write`、`edit`、`bash`、`powershell` 契约。`JvmWorkspace` 默认开放只读注册表（`allowWrite = false`、`allowShell = false`），平台实现负责真实路径校验、`.gitignore` 遍历、分块读取、路径锁与原子提交，以及筛选进程环境、保留有界输出和回收子进程。 [工具回归](docs/specs/kmp-pi/02-provider-tools-cli.md#2026-12-03-双向审查回归)
- 阶段 2 的 `:pi-cli` 是 JVM 应用。`installDist` 生成 `kmp-pi`，用 `-p` 输出最终回答，或用 `--mode json` 流式输出一次运行的 JSONL 事件及实际调用的工具耗时。凭据从 `KMP_PI_API_KEY` 注入，工作区默认只读。`src/test` 用本地 SSE 与发行包子进程验证工具回灌、标准流、背压和退出码。 [CLI 契约与验收](docs/specs/kmp-pi/02-provider-tools-cli.md#cli)
- 阶段 3 的 `:pi-session` 在 `commonMain` 定义会话日志、工具意图与结果。写入与恢复复用 `:pi-ai` 的标准 JSON 字面量校验，完整坏记录保留原文件和有效前缀。`SessionProjector` 从活跃分支生成模型历史和未确认调用清单。`JvmSessionStorage` 在宿主指定的路径加锁、同步追加和修复半写尾行。 [会话日志](docs/specs/kmp-pi/03-sessions-context-rpc.md#会话日志)
- 阶段 3 的 `:pi-session` 提供 JVM `importPiSessionV3`。CLI 用 `--import-session` 与 `--new-session` 将支持的 Pi JSONL v3 文本和分支写为新日志，以 `--cwd` 绑定工作区，并保留可选的非负整数工具耗时 `durationMs`。无法映射的记录报告源路径和行号。导入后的日志可通过 `--session` 或 `switch_session` 恢复。 [Pi JSONL v3 导入](docs/specs/kmp-pi/03-sessions-context-rpc.md#pi-jsonl-v3-导入)
- 阶段 3 的 `system_checkpoint` 保存分支上的完整 system 提示，空文本可清空此前指令，投影将最近 checkpoint 放在首部。Pi 导入按父链合并正文与具名段落补丁，工具声明仍由宿主授权。checkpoint 不结束工具意图，并使此前的 provider 用量失效。 [System checkpoint](docs/specs/kmp-pi/03-sessions-context-rpc.md#system-checkpoint)
- 阶段 3 的 `model_change` 与 `SessionLog.appendModelChange` 保存显式模型选择，Pi v3 导入保留来源 ID、父链和时间。`SessionProjection.lastModelChange` 从完整活跃分支读取最近选择，不受压缩或文本编辑影响；记录不产生模型消息、用户 turn 或工具批次边界，并使此前用量失效。`AgentSession.setModel` 在空闲时先同步日志，再一起发布宿主提供的 provider、模型和自动压缩预算；省略预算会关闭自动压缩。重新挂接仍由宿主选择配置。RPC 用 `--rpc-models` 预配置目录，空闲时 `set_model` 复用此接口，`get_available_models` 返回已授权的模型字段。 [模型变更记录](docs/specs/kmp-pi/03-sessions-context-rpc.md#模型变更记录) · [运行时切换](docs/specs/kmp-pi/03-sessions-context-rpc.md#运行时模型切换)
- 阶段 3 的 Pi v3 `compaction` 导入用 `source=pi_v3` 保存摘要、可未知的摘要模型来源和完整 system 快照。支持祖先切点与自引用省略全部旧消息，元数据切点向后续保留条目映射。模型投影过滤孤立工具结果，恢复诊断仍覆盖完整分支；原生压缩继续使用完整用户 turn 切点。 [Pi 压缩导入](docs/specs/kmp-pi/03-sessions-context-rpc.md#pi-jsonl-v3-导入)
- 阶段 3 的 Pi v3 `branch_summary` 导入保存摘要与来源 `fromId`，按 `parentId` 继承目标分支的 system 状态，允许来源不在导出文件中或为 `root`。公共投影采用上游摘要包裹文本，闭合此前工具批次，规划时不将摘要计作用户 turn。 [分支摘要](docs/specs/kmp-pi/03-sessions-context-rpc.md#分支摘要)
- 阶段 3 的 Pi v3 `custom_message` 导入保存文本、`customType`、`display` 和可选 JSON 详情。无论是否显示，正文都进入模型上下文并闭合工具批次；自定义消息不计作真实用户 turn。原生压缩写入与规划共同校验可见的真实 turn。 [自定义消息](docs/specs/kmp-pi/03-sessions-context-rpc.md#自定义消息)
- 阶段 3 的 `context_edit` 与 `SessionLog.appendContextEdit` 只替换或省略祖先消息的模型可见文本，保留原始日志。投影按活跃父链和压缩保留范围选择最后一次编辑，省略消息仍保留原工具批次边界，防止旧 `message` 结果因复用调用 ID 关联到其他批次；省略首个有效结果也不允许后续重复结果补位。编辑条目不结束原始工具意图，恢复诊断读取未编辑分支，编辑前用量失效。JVM Pi 导入支持字符串、纯文本块和 null 省略。 [上下文编辑](docs/specs/kmp-pi/03-sessions-context-rpc.md#上下文编辑)
- 阶段 3 的 `:pi-runtime` 提供公共 `AgentSession`。宿主传入已打开的日志和工具注册表。运行时在工具执行前同步意图，在下一项工具或模型请求前同步结果。JVM CLI 可用 `--new-session` 创建日志，用 `--session` 在同一工作区恢复活跃分支。结果未知的调用以 `OUTCOME_UNKNOWN` 回灌，并在恢复时向用户报告。 [JVM CLI 持久会话](docs/specs/kmp-pi/03-sessions-context-rpc.md#jvm-cli-持久会话)
- 阶段 3 的首条用户消息以 `runStart` 标记局部运行 ID，`run_end` 保存停止原因、轮数与未消费队列。内核冻结终态后等待日志再交付收尾，提交期间取消不改写原因。`runDiagnostics` 按完整活跃分支报告异常及无终止记录的 `OUTCOME_UNKNOWN`，CLI 恢复展示诊断，队列和工具不自动重放。 [运行终止记录](docs/specs/kmp-pi/03-sessions-context-rpc.md#运行终止记录)
- 阶段 3 的 `AgentSession.setLeaf(leafId)` 在空闲时选择已有条目，null 开始空分支。同步 `set_leaf` 后刷新内核历史和恢复投影，保留宿主模型、预算与运行 ID。选择后用量重新估算，只有新回复可恢复复用。模型或分支提交期间拒绝提示和规划，压缩返回忙碌；提交中的取消完成同步与刷新，写入失败要求重开日志。 [运行时分支选择](docs/specs/kmp-pi/03-sessions-context-rpc.md#运行时分支选择)
- 阶段 3 的 `AgentSession.planContext` 按模型窗口、输出预留和工具定义规划完整用户 turn 切点。宿主可在空闲时调用 `AgentSession.compact`，摘要按计划位置同步写入。后续请求从最近摘要和保留的工具批次继续，恢复诊断覆盖完整活跃分支。 [上下文构建与压缩](docs/specs/kmp-pi/03-sessions-context-rpc.md#上下文构建与压缩)
- 阶段 3 的显式与提示前摘要先捕获首个终止回复，再等待 provider 清理和子协程退出；清理异常不替换已收到的摘要或停止原因。提交前的调用方或挂接作用域取消仍丢弃摘要及未接纳提示，进入提交区后完成同步和投影刷新。 [摘要生成与提交](docs/specs/kmp-pi/03-sessions-context-rpc.md#摘要生成与提交)
- 阶段 3 的 `AgentSession` 接受宿主提供的提示前自动压缩预算及显式 `--overflow-recovery` / `overflowRecovery` 单次超限恢复开关。超限后保留已提交工具批次、以 `context_edit` 省略失败回复并生成摘要（无需局部超限），再通过 `continueRun` 单次重试，延迟提交唯一 `run_end` 并在恢复阶段维持 `steer`/`follow_up` 归属与 `abort` 语义（重试阶段 `agentState().activeRun` 保持同一 `runId` 并累加 `turn`）。持久 CLI 用 `--context-window` 与 `--overflow-recovery` 启用。`promptWithSessionEvents` 在日志和内核运行收尾后交付 `SessionSettled`，CLI 将其投影为 `agent_settled` 及 `session_compaction`。 [会话收尾事件](docs/specs/kmp-pi/03-sessions-context-rpc.md#会话收尾事件) · [提示前自动压缩](docs/specs/kmp-pi/03-sessions-context-rpc.md#提示前自动压缩) · [超限恢复与单次重试](docs/specs/kmp-pi/03-sessions-context-rpc.md#超限恢复与单次重试)
- 阶段 3 的 JVM CLI 用 `--mode rpc` 从 stdin 接收 `prompt`、`steer`、`follow_up`、`compact`、`new_session`、`switch_session`、`abort` 和 `get_state`。响应回显命令 ID，队列归属已接纳的运行（含恢复压缩阶段），`get_state` 报告 `isCompacting`、`overflowRecoveryEnabled` 与待处理条数，`agent_settled` 交还仍在队列中的输入。空闲时可新建会话或挂接同一工作区的现有日志，切换回执后可交付恢复诊断。配置 `--context-window` 的空闲持久会话可显式压缩。取消和 stdin EOF 等待提示、运行或摘要收尾，摘要回执反映已提交的日志。 [RPC 子集](docs/specs/kmp-pi/03-sessions-context-rpc.md#rpc-子集) · [RPC 切换会话](docs/specs/kmp-pi/03-sessions-context-rpc.md#rpc-切换会话)
- 阶段 3 的 RPC 模型目录从宿主指定的 UTF-8 JSON 文件读取，各模型显式配置输出上限和可选窗口，共用宿主端点及凭据。切换保留历史和运行 ID，持久模式先写日志再发布配置；新建与切换会话继承当前选择，独立进程仍按启动参数配置。 [RPC 模型切换](docs/specs/kmp-pi/03-sessions-context-rpc.md#rpc-模型切换)
- 阶段 3 的持久 RPC 用 `get_entries` 从同一快照返回 KMP 原始条目和 leaf，可选 `since` 游标按追加顺序增量读取，包含废弃分支和压缩前历史。空闲时 `set_leaf` 同步选择已有节点或显式 null，再回执位置及可选恢复诊断；保留当前宿主模型与预算。后续 abort、查询及 EOF 等待选择提交与输出，历史工具不重跑。 [RPC 条目与分支选择](docs/specs/kmp-pi/03-sessions-context-rpc.md#rpc-条目与分支选择)
- 阶段 4 的 `:pi-resources` 在 `commonMain` 提供设置合并（`DEFAULT -> USER -> PROJECT -> EXPLICIT`，支持每项 `SettingKey` 来源追踪、`defaultTools` 修饰符及宿主授权过滤、用户独占 `defaultProjectTrust`/`httpProxy`）、项目信任策略与 `InMemoryProjectTrustStore`、按 `AGENTS.override.md`、`AGENTS.md`、`AGENTS.MD`、`CLAUDE.md`、`CLAUDE.MD` 优先级发现工作区指令、纯 Kotlin YAML `Frontmatter` 解析、Skill（含 `~/.agents/skills` 与受信任祖先 `.agents/skills`）、Prompt Template 发现（支持 `.gitignore`/`.ignore`/`.fdignore`、settings `!`/`+`/`-` 过滤及重名/格式诊断）、`<available_skills>` XML 提示渲染、`/skill:name` 按需读取展开与 bash 风格 `/template` 参数替换展开、`SYSTEM.md`/`APPEND_SYSTEM.md` 解析并生成不可变运行快照。`jvmMain` 提供严格工作区边界校验（拦截项目设置/上下文/Skill/Prompt/系统提示越界符号链接与 NTFS 联接、`.git` 停止边界与 TOCTOU 复检、非法 UTF-8 警告）、文件锁原子写入的 `JvmProjectTrustStore` 与嵌套 git worktree 遮蔽。 [资源发现与信任](docs/specs/kmp-pi/04-resources-sdk-extensions.md#资源发现)
- JVM 字节码目标由 `gradle/libs.versions.toml` 统一为 Java 11。Kotlin 与 Gradle Kotlin DSL 格式由 [.editorconfig](.editorconfig) 记录。
- 面向 Codex CLI 与 Antigravity CLI 的多轮自循环/自驱动开发脚本位于 `scripts/auto-loop/`，运行状态与日志隔离在 `.auto-loop/`（已忽略提交）。 [自主迭代脚本](docs/agents/auto-loop.md)


## 🧭 核心规范落地指南

### 1. 仓库即记录系统（Repo as System of Record）

> 不在仓库里的东西，对智能体不存在

**核心实践：**
1. 一切架构决策、设计取舍必须以 Markdown 提交到 `docs/`和所有的 API 设计、数据库 Scheme 变更、重构方案必须沉淀到 `docs/` 目录下（如 `docs/specs/`, `docs/designs/`）
2. 黄金规则代码化：代码规范不应仅仅是一份说明，必须转译为 `.editorconfig`, `detekt.yml` 或自定义 Lint 规则
3. 实施路径双向同步：Agent 的每一次架构修改，必须伴随对应设计文档的更新
4. 变更有迹可循, [CHANGELOG.md](CHANGELOG.md) 记录每个版本的重要变更


### 2. 渐进式上下文管理 (Progressive Context Management)

> 为了防止 Agent 的上下文窗口被无关代码或过于庞大的规则文档污染（导致推理延迟和精度下降），本项目采用**渐进式披露（Progressive Disclosure）**原则。


我们建立两层导航结构：
1. **全局导航入口 `AGENTS.MD`**
   工程规范给出当前技术栈和设计入口。
2. **项目设计与分阶段实施文档**
```
docs/
├── code-style-guide.md
├── designs/kmp-pi-architecture.md
└── specs/kmp-pi/README.md
```

> 始终加载 `docs/code-style-guide.md`。通过阶段索引查阅当前任务相关文档，每次按需加载。


### 3. 智能体任务交付标准 (Definition of Done - DoD)

智能体在完成任何编程任务时，**必须且只能**在满足以下交付标准后方能向人类报告完成。未完成文档同步的变更，一律视为“任务未完成”。

#### 📋 任务执行三步走协议（强制执行）

```mermaid
graph TD
    A[收到任务] --> B[第一步：代码实现与验证]
    B --> C[第二步：文档与记录同步]
    C --> D[第三步：交付检查与总结]
    D --> E[交付人类审查]
```

1. **第一步：代码实现与验证**
   * 按照编码规范编写/修改代码，并通过编译及核心逻辑自测。
2. **第二步：文档与记录同步（核心原则落地）**
   * 检查修改是否涉及：数据结构（Schema）、公共接口、API、新页面或架构设计。如果是，**必须**在 `docs/`（如 `docs/specs/`, `docs/designs/` 或 `docs/agents/`）中更新或新建对应的 Markdown 说明。
   * **必须**更新 `CHANGELOG.md`，追加一条以当前日期开头的版本变更记录，格式如下：
     ```markdown
     ## [2026-06-24] - 任务/功能简述
     - [新增/修复/修改] 详细说明具体做出的改动及涉及的类与文件。
     ```
3. **第三步：交付检查与总结**
   * 在最终向人类回复时，必须以单独的 **「交付清单」** 形式汇报：
     - [ ] 代码修改列表及影响范围
     - [ ] `docs/` 下被更新或创建的 Markdown 文件路径
     - [ ] `CHANGELOG.md` 更新状态

---

> [!NOTE]
> 本规范应随着项目演进持续更新。当引入新模块、新约束或新反馈回路时，**必须**同步更新本文档。
> 规范腐烂 = 智能体行为漂移。
