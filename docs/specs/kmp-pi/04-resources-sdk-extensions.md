# 阶段 4 · 项目资源、Kotlin SDK 与扩展

将资源发现、运行钩子和 MCP 接到 `AgentSession`。CLI 与嵌入式调用使用同一套规则。上游依据为 `pi/packages/coding-agent/src/core/resource-loader.ts`、`core/sdk.ts`、`core/extensions/` 及 `docs/configuration.md`、`docs/skills.md`、`docs/mcp.md`。

## 资源发现

1. 新增 `:pi-resources`（首切片已交付）。宿主传入用户配置目录（`agentDir`）、工作区根与 `cwd`（`JvmResourceFileSystem` 校验 `cwd` 真实路径位于 `workspaceRoot` 内）以及信任状态或 `ProjectTrustPrompter`。`SettingsMerger` 与 `SettingsParser` 按默认值（`DEFAULT`）、用户配置（`USER`）、受信任的项目配置（`PROJECT`）、显式运行参数（`EXPLICIT`）合并设置；每项有效 `SettingKey` 可通过 `EffectiveSettings.provenanceOf` / `sourceOf` 查询最终来源与参与层级（`SettingProvenance`），资源列表条目同时保留各自所属来源（`ScopedSettingValue`）。
2. `discoverOrderedContextFiles` 读取用户上下文（`agentDir`）及从工作区根到 `cwd` 的每级目录指令文件（已交付）。在同一目录按 `AGENTS.override.md`、`AGENTS.md`、`AGENTS.MD`、`CLAUDE.md`、`CLAUDE.MD` 的顺序取首个存在的常规文件（忽略同名子目录、跳过嵌套 git linked worktree 遮蔽的主仓同名文件、按规范路径去重并剔除 UTF-8 BOM）。`ContextFile` 记录绝对路径、工作区相对路径、目录及 `USER`/`WORKSPACE` 作用域，`renderContextInstructions` 输出带 `<project_instructions path="...">` 归属标记的上下文文本。`noContextFiles = true` 禁用上下文发现；项目信任拒绝不影响上下文文件发现，但上下文文本与项目设置均不可授予或提升宿主工具权限（`EffectiveSettings.resolveAuthorizedTools`）。
3. 从许可目录读取 `SKILL.md` 和 prompt templates（已交付）。通过纯 Kotlin `parseFrontmatter` 解析名称、说明、`disable-model-invocation`、`argument-hint`、块文本与行列语法报错，按 `EXPLICIT -> PROJECT -> USER` 优先级发现 `~/.pi/agent/skills`、`~/.agents/skills`、受信任 `<cwd>/.pi/skills` 与 `<ancestor>/.agents/skills`（至 `.git` 根或 `workspaceRoot`）及常规/配置目录中的 `.md` 模板，尊重目录内 `.gitignore`/`.ignore`/`.fdignore` 与 `!`/`+`/`-` 过滤规则并报告重名（`DiagnosticKind.COLLISION`）与格式诊断；经由规范路径去重（如 `~/.pi/agent/skills` 指向 `~/.agents/skills` 的软链或联接）不误报重名。运行时通过 `formatSkillsForPrompt` / `formatSkillsForSystemPrompt` 仅将可见 Skill 摘要放入基础提示，在 `/skill:name` 选中时通过 `readSkillContent` / `expandSkillCommand` 按需读取并复检项目边界后展开完整内容；`/template` 经 `parseCommandArgs` 与 `substituteArgs` 完成 bash 风格引号解析和单次非递归参数展开。
4. 通过经校验的资源路径和稳定排序生成不可变 `ResourceSnapshot`（已交付，涵盖设置、信任、上下文指令、Skill、Prompt Templates 以及受信任 `.pi/{SYSTEM.md,APPEND_SYSTEM.md}` 与显式 `PromptInput`）。`ResourceLoader.snapshotForRun()` 在运行开始时固定快照；修改设置、文件或信任状态后，下一次 `reload()` 发布递增代际（`generation`）的新快照，取消重载保持原快照与待生效配置不变。项目文件提供的资源无法授予工具权限。

项目侧 `.pi/` 配置（`.pi/{settings.json, mcp.json, extensions, skills, prompts, themes, SYSTEM.md, APPEND_SYSTEM.md}`）及非用户目录的 `.agents/skills` 的装载以宿主信任决定为前提（空 `.pi/` 目录与 `~/.agents/skills` 不触发信任询问）。`ProjectTrustResolver` 按显式覆盖、`ProjectTrustStore`（JVM 实现 `JvmProjectTrustStore` 加锁原子读写 `<agentDir>/trust.json` 并按最近祖先及平台路径大小写规则匹配）、仅允许用户/显式设置的 `defaultProjectTrust`（`ask`/`always`/`never`）与可选交互回调依次解析；非交互模式在 `ask` 且无保存决定时默认拒绝（`NON_INTERACTIVE_UNDECIDED`），`trust.json` 损坏时以失败关闭（`CORRUPT_STORE`）并保留原文件字节。`defaultProjectTrust` 与 `httpProxy` 在项目层被忽略并生成警告诊断。

## SDK 和生命周期

在阶段 3 的 `AgentSession.attach` 基础上扩展 Kotlin SDK 工厂。SDK 配置包含 provider、会话存储、工作区、注册工具、资源解析、权限委托，以及可选的自动压缩预算与单次超限恢复开关。SDK 复用 `promptWithSessionEvents`、`steer`、`followUp`、`abortAndJoin`、`planContext`、`compact`、空闲时的 `setModel`（宿主提供 provider、模型、预算及超限恢复开关）和 `setLeaf`，以 `SessionSettled` 等待会话收尾，再提供关闭入口。通过 `project().runDiagnostics` 向宿主交还历史异常、终态未知及已保存的未消费队列；跨进程关联使用开始条目 ID，恢复不自动重放。关闭释放运行作用域、provider 会话、订阅和扩展资源。 [会话收尾事件](03-sessions-context-rpc.md#会话收尾事件) · [提示前自动压缩](03-sessions-context-rpc.md#提示前自动压缩) · [超限恢复与单次重试](03-sessions-context-rpc.md#超限恢复与单次重试) · [运行时模型切换](03-sessions-context-rpc.md#运行时模型切换) · [运行时分支选择](03-sessions-context-rpc.md#运行时分支选择)

首批扩展使用 Kotlin 注册接口，支持提供工具、命令，以及会话开始、输入转换、工具调用和工具结果钩子。按明确顺序执行钩子，拒绝和超时走类型化结果。执行前的宿主授权总是生效。扩展版本与 SDK 版本一起记录，宿主显式装配扩展。

## MCP 接入

将 MCP client 封装成工具注册适配器。首批支持 JVM stdio 和显式配置的 Streamable HTTP。通过固定测试服务验证握手、工具发现和调用，再发布适配器。配置中保存服务名、传输方式和允许工具，凭据由宿主提供。

- 工具名由服务和原始工具名生成确定的受限标识，启动时报告冲突。
- 请求按同一工具策略授权并传递取消和超时。服务断开时相关调用返回结构化失败。
- 工具列表更新在下一个模型请求的快照生效。会话关闭时关闭连接及本地服务进程。

## 验收

```sh
./gradlew :pi-resources:jvmTest :pi-runtime:jvmTest :pi-cli:test
```

- 用临时目录覆盖同目录覆盖规则、多级指令合并、越界资源、未知信任决定和重复 Skill 名。核对非交互授权状态下的行为。（同目录覆盖、多级指令合并、越界符号链接/NTFS 联接拦截、未知信任决定、重复 Skill 与模板名碰撞、`.gitignore` 过滤、无效 YAML 行列诊断与 `SYSTEM.md`/`APPEND_SYSTEM.md` 信任加载均已通过 `:pi-resources:jvmTest` 验收。）
- 同一输入走 Kotlin SDK 与 CLI，得到一致的模型请求和运行结果。记录扩展收到的调用顺序、拒绝及关闭行为。
- 用本地测试服务验证工具发现、并发会话的权限隔离、列表更新、调用失败和进程关闭。

### 2026-12-11 第 037 轮资源发现首切片验收与双向审查

本轮对照架构蓝图固定上游提交 `cb4589849c018d39d096ebe8b1ccf61a90579f7c` 的 `packages/coding-agent/src/core/resource-loader.ts`、`settings-manager.ts`、`settings-defaults.ts`、`settings-schema.ts`、`project-trust.ts`、`trust-manager.ts`、`system-prompt.ts`，以及 `docs/configuration.md`、`docs/security.md`、`docs/settings.md`，完成阶段 4 首个垂直切片 `:pi-resources` 的实现与双向审查：

- **模块边界与实现**：在 `settings.gradle.kts` 注册 `:pi-resources`（KMP JVM 目标，依赖 `:pi-ai` 复用 `hasValidJsonLiterals` 并保持 Java 11 字节码）。`commonMain` 交付 `Diagnostics.kt`、`Settings.kt`、`SettingsLoader.kt`、`ProjectTrust.kt`、`ContextFiles.kt` 与 `ResourceLoader.kt`（含 `InMemoryProjectTrustStore`、`InMemoryResourceFileSystem` 和可跨平台复用的 `discoverOrderedContextFiles`）；`jvmMain` 交付 `JvmResourcePaths.kt`、`JvmProjectTrustStore.kt`、`JvmResourceFileSystem.kt` 与 `JvmResourceLoader.kt`。
- **关键兼容与安全差异**：
  - KMP 默认工具列表 `SettingsDefaults.DEFAULT_TOOL_NAMES` 沿用阶段 2 只读基线 `["read", "ls", "find", "grep"]`（区别于上游 `["read", "bash", "edit", "write"]`），且 `EffectiveSettings.resolveAuthorizedTools` 始终受宿主工具授权收敛。
  - `JvmResourceFileSystem` 要求工作区上下文与 `.pi/settings.json` 严格位于规范 `workspaceRoot` 内（拦截越界符号链接与 Windows NTFS 联接并报告 `ERROR` 诊断，同时不泄露或上溯工作区之外的父目录 `AGENTS.md`）。
  - `JvmProjectTrustStore` 对损坏 `trust.json` 采用失败关闭策略（`CORRUPT_STORE`、`trusted = false`、保留原文件字节），仅在写入时创建 `<agentDir>` 与锁文件，不因只读查询脏化磁盘。
- **双向审查定位并修复的问题**：
  1. 修复 `JvmResourceFileSystem` 中 `Stream.toList()`（JDK 16+ API）以兼容 Java 11（改用 `Collectors.toList()`），并规避 Kotlin `MutableList += Path` 误解析为 `Iterable<Path>` 重载的问题。
  2. 修复 `ResourceLoader.reload(reloadOptions)` 在提交前修改 `options` 导致的取消污染，确保重载取消时原快照与配置均不被改写，并新增 `cancellationDuringReloadLeavesPreviousSnapshotAndOptionsIntact` 回归验证。
  3. 增加目录清单每目录一次读取缓存，避免对同一目录的 5 候选文件名重复枚举；完善 Windows 下 `detectTrustRequiringProjectResources` 与 `trust.json` 大小写键去重及真实文件名大小写保留测试。
- **验证命令与实测结果**（Windows 11、Gradle 8.11.1）：
  - Microsoft OpenJDK 21.0.9 完整离线干净构建：`.\gradlew.bat --offline clean build projects --no-build-cache "-Dorg.gradle.java.home=C:\Users\Administrator\.jdks\ms-21.0.9"`（82 个任务全部成功，列出全部 8 个模块）。
  - JBR 11.0.16 强制重跑全仓测试：`.\gradlew.bat --offline --rerun-tasks :pi-ai:jvmTest :pi-agent-core:jvmTest :pi-provider-http:jvmTest :pi-tools:jvmTest :pi-session:jvmTest :pi-runtime:jvmTest :pi-resources:jvmTest :pi-cli:test "-Dorg.gradle.java.home=C:\Users\Administrator\.jdks\jbr_dcevm-11.0.16"`（42 个任务全部成功）。
  - 实测通过 354 项测试（0 失败、0 错误、0 跳过）：`:pi-ai` 5、`:pi-agent-core` 28、`:pi-provider-http` 20、`:pi-tools` 48、`:pi-session` 88、`:pi-runtime` 75、`:pi-resources` 17（`commonTest` 6 + `jvmTest` 11）、`:pi-cli` 73；8 个模块 JAR 共 859 个 `.class` 文件全部为 Java 11 字节码（major version 55）。
- **下一切片建议**：将 `ResourceSnapshot`、上下文指令渲染、Skill 摘要提示与 `/skill:name`/模板展开接入 `:pi-runtime`（`AgentSession`）及 `:pi-cli`，并开始 Kotlin SDK 工厂与首批扩展注册契约。

### 2026-12-11 第 038 轮资源发现第二切片验收与双向审查

本轮对照架构蓝图固定上游提交 `cb4589849c018d39d096ebe8b1ccf61a90579f7c` 的 `packages/coding-agent/src/utils/frontmatter.ts`、`src/core/skills.ts`、`src/core/prompt-templates.ts`、`src/core/package-manager.ts`、`src/core/resource-loader.ts`、`src/core/system-prompt.ts`、`src/core/agent-session.ts`，以及 `docs/skills.md`、`docs/prompt-templates.md`、`test/{frontmatter,skills,prompt-templates,resource-loader,package-manager}.test.ts`，完成 `:pi-resources` 第二切片（Skill、Prompt Templates 与 `SYSTEM.md`/`APPEND_SYSTEM.md` 加载与展开）并执行双向审查：

- **新增与扩展文件**：
  - `commonMain` 新增 `Frontmatter.kt`、`ResourcePatterns.kt`、`Skills.kt`、`PromptTemplates.kt`、`ResourceDiscovery.kt`，并扩展 `Diagnostics.kt`（`DiagnosticKind.COLLISION`、`ResourceCollision`、`ResourceScope`/`ResourceOrigin`/`ResourceSourceInfo`）与 `ResourceLoader.kt`（`ResourceLoaderOptions` 的 `additionalSkillPaths`/`additionalPromptPaths`/`noSkills`/`noPromptTemplates`/`systemPrompt`/`appendSystemPrompt`，`ResourceSnapshot` 的 `skills`/`prompts`/`systemPrompt`/`appendSystemPrompt` 及格式化/展开方法，`ResourceLoader.readSkillContent`/`expandSkillCommand`/`expandUserInput` 和分段解析软链的 `InMemoryResourceFileSystem`）。
  - `jvmMain` 扩展 `JvmResourcePaths.kt`（`findGitRepoRoot`）、`JvmResourceFileSystem.kt`（`JvmTreeBackend` 与按需复检 `readSkillContent`）与 `JvmResourceLoader.kt`（新选项透传）。
- **关键兼容与安全边界**：
  - **纯 Kotlin YAML frontmatter**：不引入额外外部 YAML 依赖，原生支持标量、多行块（`|`/`>` 及 `-`/`+` 裁切）、嵌套映射/序列、流式 `[...]`/`{...}` 与行列语法错误（如未闭合 `[`、未加引号的 `: ` 嵌套映射与前导制表符），缺省或未闭合围栏保留原始未裁切正文。
  - **严格工作区边界与 TOCTOU 防护**：所有 `PROJECT` 级 Skill、`.agents/skills`、Prompt Templates、`settings.json` 资源条目及 `.pi/{SYSTEM.md,APPEND_SYSTEM.md}` 均在发现与加载前校验位于规范 `workspaceRoot` 内，拦截 `../`、越界符号链接与 Windows NTFS 联接并报告 `ERROR` 诊断；在运行期间执行 `/skill:name` 按需读取项目 Skill 时复检 `resolveExistingFileBounded(..., realWorkspaceRoot)` 阻断软链替换逃逸。
  - **双向审查定位并修复的问题**：
    1. 修复 `JvmResourcePaths` 中仅检查 `.git/HEAD` 的 `findGitPaths` 无法识别仅存在 `.git` 目录的测试仓库边界问题，新增与上游 `findGitRepoRoot` 一致的 `.git` 判定并限制不超过 `workspaceRoot`。
    2. 修复 `ResourcePatterns` 中 `relativePortablePath` 未传递 `ignoreCase = caseInsensitivePaths` 导致 Windows 盘符或目录大小写差异下 `-skills/...` 精确覆盖失效的缺陷；修复 `InMemoryResourceFileSystem` 目录级软链前缀解析未逐段重定向导致 `listDirectory` 丢失软链子目录的问题。
    3. 提取 `matchAndExpandPromptTemplate` 统一 `/template` 匹配，避免模板展开后与原指令相同文本时丢失 `matchedPrompt` 元数据，并清零 `:pi-resources` 全部 Kotlin 编译警告。
- **验证命令与实测结果**（Windows 11、Gradle 8.11.1）：
  - Microsoft OpenJDK 21.0.9 完整离线干净构建：`.\gradlew.bat --offline clean build projects --no-build-cache "-Dorg.gradle.java.home=C:\Users\Administrator\.jdks\ms-21.0.9"`（82 个任务全部成功，列出全部 8 个模块）。
  - JBR 11.0.16 强制重跑全仓测试：`.\gradlew.bat --offline --rerun-tasks :pi-ai:jvmTest :pi-agent-core:jvmTest :pi-provider-http:jvmTest :pi-tools:jvmTest :pi-session:jvmTest :pi-runtime:jvmTest :pi-resources:jvmTest :pi-cli:test "-Dorg.gradle.java.home=C:\Users\Administrator\.jdks\jbr_dcevm-11.0.16"`（42 个任务全部成功）。
  - 实测通过 363 项测试（0 失败、0 错误、0 跳过）：`:pi-ai` 5、`:pi-agent-core` 28、`:pi-provider-http` 20、`:pi-tools` 48、`:pi-session` 88、`:pi-runtime` 75、`:pi-resources` 26（`commonTest` 16 + `jvmTest` 10）、`:pi-cli` 73；8 个模块 JAR 共 970 个 `.class` 文件全部为 Java 11 字节码（major version 55）。
- **下一切片建议**：将 `:pi-resources` 的 `ResourceSnapshot`（上下文指令、Skill 摘要、`/skill:name` 与模板展开、系统提示与配置合并）接入 `:pi-runtime` 与 `:pi-cli`，并逐步落地 Kotlin SDK 工厂及扩展钩子契约。
