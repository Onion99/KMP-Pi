# 项目工程规范

> **版本**：1.2.7
> **更新时间**：2026-12-02

## KMP Pi Agent 实施入口

- [架构蓝图](docs/designs/kmp-pi-architecture.md)记录固定的 TypeScript 上游版本、模块边界和平台路线。
- [分阶段实现](docs/specs/kmp-pi/README.md)记录每阶段的改动范围及验收命令。开始实施时加载对应阶段与相关设计。
- `pi/` 是独立的上游参考检出。构建基线使用 Kotlin Multiplatform、Gradle、协程和序列化。
- 阶段 1 的 `:pi-ai` 提供模型契约，`:pi-agent-core` 提供公共运行循环和工具契约。实现与测试分别位于 `commonMain` 和 `commonTest`。 [Agent 内核](docs/specs/kmp-pi/01-agent-core.md)
- 阶段 2 的 `:pi-provider-http` 提供公共 OpenAI Chat Completions 适配器，宿主负责创建 Ktor 客户端并注入凭据。协议测试位于 `commonTest`，JVM 回环测试位于 `jvmTest`。 [Provider、工作区工具与 JVM CLI](docs/specs/kmp-pi/02-provider-tools-cli.md)
- 阶段 2 的 `:pi-tools` 提供公共 `read`、`ls`、`find`、`grep`、`write`、`edit`、`bash`、`powershell` 工作区工具、统一 diff、`GlobMatcher` / `ScopedGitIgnore` / `scanGrepStream` 与头/尾截断生成，由 `jvmMain` 中的 `JvmWorkspace`、`JvmWorkspaceSearch` 与 `JvmShellRunner` 实现默认只读与禁 shell 隔离（`allowWrite = false`、`allowShell = false`）、工作区真实路径检查、分块读取、`.gitignore` 感知遍历、路径锁串行化与原子提交，以及工作区 `cwd`、筛选环境、有界输出和超时/取消时的子进程树回收。阶段规格记录四个 JVM 模块的回归命令与实测结果。 [只读辅助工具与验收](docs/specs/kmp-pi/02-provider-tools-cli.md#只读辅助工具切片)
- Kotlin 与 Gradle Kotlin DSL 格式由 [.editorconfig](.editorconfig) 记录。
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
