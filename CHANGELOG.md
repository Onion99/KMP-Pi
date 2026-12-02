# KMP Pi Agent 变更记录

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
