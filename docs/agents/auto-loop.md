# Codex CLI 与 Antigravity CLI 自循环与自驱动开发指南

> 更新时间：2026-12-02

`scripts/auto-loop/` 为 **KMP Pi Agent** 提供跨 **Codex CLI (`codex`)** 与 **Antigravity CLI (`agy`)** 的多轮自循环（外层控制器持续开启全新会话）与单会话自驱动（完成后自动提交并调用续跑脚本开启新会话）工程能力。

## 架构与文件清单

| 路径 | 用途 |
| --- | --- |
| `.gitattributes` | 强制 `*.sh` 与 `gradlew` 保持 `LF` 行尾，防止 Windows `core.autocrlf=true` 导致 Bash/WSL 解析失败。 |
| `scripts/auto-loop/lib/loop_engine.py` | 仅依赖 Python 标准库的核心调度引擎：CLI 发现、提示词渲染、JSON/JSONL 解析、实时进度摘要与空闲心跳、Gradle 校验、兜底自动提交、锁与交接状态持久化。 |
| `scripts/auto-loop/lib/test_loop_engine.py` | 核心引擎单元测试，覆盖 CLI 轮换、命令行构造、输出解析与防重入逻辑。 |
| `scripts/auto-loop/run-loop.ps1` / `run-loop.sh` | 自循环主入口（Windows PowerShell 与 Git Bash / Linux / macOS）。每轮启动全新会话，支持 `codex`、`agy` 与 `alternate` 双 CLI 交替。 |
| `scripts/auto-loop/continue-next.ps1` / `continue-next.sh` | 独立会话自驱动续跑入口：在提交代码后启动下一轮新会话（当处于 `run-loop` 托管环境变量 `AUTO_LOOP_MANAGED=1` 下时自动跳过，避免嵌套启动）。 |
| `scripts/auto-loop/stop-loop.ps1` / `stop-loop.sh` | 写入或清理 `.auto-loop/STOP` 哨兵文件，使运行中的循环在当前轮结束后安全退出。 |
| `scripts/auto-loop/prompts/kmp-pi-drive.md` | 迭代开发主驱动提示词模板：加载规范文档、推进垂直切片、双向 Review 与文档同步、Gradle 验证、`CHANGELOG.md` 更新、自动提交与结构化交接。 |
| `scripts/auto-loop/prompts/kmp-pi-review.md` | 双向 Review 专项提示词模板（默认每 3 轮自动触发一次，也可通过 `-Mode review` 显式指定）。 |
| `scripts/auto-loop/prompts/standalone-self-drive.md` | 可直接复制给单次交互或 headless 会话使用的自驱动提示词。 |

运行日志、动态渲染的提示词、`.auto-loop/state.json`、`.auto-loop/handoff.md` 与锁文件统一存放在 `.auto-loop/`，该目录已加入 `.gitignore`，不会被自动提交进仓库。

## 实测环境与 CLI 适配细节

在 Windows 开发机实测确认以下平台行为，已在 `loop_engine.py` 中内置适配：

1. **Codex CLI (`codex-cli 0.173.0`)**
   - 若 `codex` 不在默认 `PATH`，脚本会自动检查 `CODEX_BIN` 与 `%LOCALAPPDATA%\Programs\OpenAI\Codex\bin\codex.exe`。
   - Windows 上若使用 `-s workspace-write` 沙盒，受限 SID 访问仓库外 `GRADLE_USER_HOME`（如 `H:\Cache\.gradle`）及 `.git` 所有权校验会出现权限拒绝。因此自循环默认使用 `--codex-sandbox bypass`（对应 `exec --dangerously-bypass-approvals-and-sandbox --trust`），也可通过参数显式切换为 `approve-for-me`、`workspace-write`、`danger-full-access` 或 `read-only`。
   - 提示词通过 UTF-8 stdin（`-`）传入，避免 Windows 命令行长度和转义问题，事件通过 `--json` 与 `-o` 捕获。
   - 若本机 `~/.codex/config.toml` 配置了较高推理强度（如 `model_reasoning_effort = "max"`），单次思考可能持续十余分钟。引擎默认开启 UTF-8 行缓冲输出、Codex JSONL 实时事件摘要与空闲心跳（`--heartbeat-seconds 30` / `-HeartbeatSeconds 30`，设为 `0` 可关闭），并可通过 `--codex-effort medium`（或 `-CodexEffort medium`）与 `--stream-output`（或 `-StreamOutput`）加快迭代和查看原始行输出。
   - **Windows `cmd` 注意事项**：不要直接在 `cmd` 中敲 `.sh` 文件名（会触发 `.sh` 文件关联弹出新 `git-bash.exe` 窗口并在结束或报错后瞬间关闭），也不要直接敲 `bash`（默认 `PATH` 可能命中 WSL `bash.exe`）。在 `cmd` 内请直接运行 `powershell -NoProfile -ExecutionPolicy Bypass -File scripts\auto-loop\run-loop.ps1 ...` 或显式调用 `"C:\Program Files\Git\bin\bash.exe" scripts/auto-loop/run-loop.sh ...`。

2. **Antigravity CLI (`agy 1.5.17`)**
   - `agy -p` / `--print` 参数必须绑定提示词（`-p=...`），且 `-p` 若置于其他标志之前会吞掉后续标志；`-p -` 不会读取 stdin。脚本将 `-p=<prompt>` 始终置于命令行末尾；超过 6000 字符时自动落盘并改传引导指令读取 `.auto-loop/runs/.../iter-XXX.prompt.md`。
   - Windows 主机不支持终端沙盒时 `--mode auto` 会退回默认模式并输出警告，因此自循环默认使用 `--agy-mode accept-edits` 并配合 `--dangerously-skip-permissions` 与 `--output-format json`。
   - 自循环脚本默认传入 `--model gemini-4-hydrogen-xhigh`（对应 `Gemini 4 Hydrogen (XHigh)`）；如需切换其他档位或回退由 `agy` 自身配置决定，可传 `--agy-model <id>`（或 `--agy-model default`，PowerShell 下对应 `-AgyModel`）。

## 常用运行方式

### 1. 先做 Dry-Run 检查命令与提示词渲染（不调用模型）

```powershell
# PowerShell（交替使用 codex 与 agy，第 3 轮自动触发双向 Review）
powershell -ExecutionPolicy Bypass -File scripts/auto-loop/run-loop.ps1 -Cli alternate -MaxIterations 3 -DryRun
```

```bash
# Git Bash / Linux / macOS
bash scripts/auto-loop/run-loop.sh --cli agy --max-iterations 3 --dry-run
```

### 2. 启动自循环开发（每轮自动开启全新会话）

```powershell
# 使用 Codex CLI 连续迭代 5 轮
powershell -ExecutionPolicy Bypass -File scripts/auto-loop/run-loop.ps1 -Cli codex -MaxIterations 5

# 使用 Antigravity CLI 连续迭代 5 轮（默认模型 gemini-4-hydrogen-xhigh），并指定推理强度
powershell -ExecutionPolicy Bypass -File scripts/auto-loop/run-loop.ps1 -Cli agy -AgyEffort xhigh -MaxIterations 5

# Codex 与 Antigravity 交替迭代（实现 + 跨模型双向 Review），每 3 轮专项 Review
powershell -ExecutionPolicy Bypass -File scripts/auto-loop/run-loop.ps1 -Cli alternate -AlternateStart codex -ReviewEvery 3 -MaxIterations 6
```

### 3. 单会话自驱动模式（独立会话内调用续跑脚本）

在独立开启的 Codex 或 Antigravity 会话中直接粘贴 `scripts/auto-loop/prompts/standalone-self-drive.md`，Agent 会在完成测试、文档同步与 `git commit` 后调用：

```powershell
powershell -ExecutionPolicy Bypass -File scripts/auto-loop/continue-next.ps1 -Cli auto -Remaining 3 -NextStep "..." -Completed "..."
```

### 4. 安全停止循环

```powershell
powershell -ExecutionPolicy Bypass -File scripts/auto-loop/stop-loop.ps1
# 下次启动前清除 STOP 标记（或 run-loop 传入 -ResetState）
powershell -ExecutionPolicy Bypass -File scripts/auto-loop/stop-loop.ps1 -Clear
```

## 自动提交与校验守卫

- 默认提交策略 `-CommitPolicy agent-or-script`：优先由执行迭代的 Agent 按 `AGENTS.MD` 完成验证、文档同步、更新 `CHANGELOG.md` 与 `git commit`；若 Agent 留下未提交的合法改动，外层脚本会先执行校验命令（默认 `.\gradlew.bat --offline clean build projects` 或 `./gradlew --offline clean build projects`），校验通过后才执行兜底提交，校验失败则拒绝提交并记录错误。
- 默认不自动 `git push`（仅当显式传入 `-AutoPush` / `--auto-push` 时执行推送）。
- 连续失败达到 `-MaxFailures`（默认 3）、连续空转达到 `-MaxNoOp`（默认 2），或 Agent 在 `auto-loop-result` 中声明 `"status": "done"` / `"blocked"` 时，循环会自动终止。

