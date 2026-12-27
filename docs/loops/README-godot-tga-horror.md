# Godot 4 大师级恐怖游戏开发 Loop 模式配置指南

本目录提供两套基于 KMP-Pi Loop 引擎（`dev.pi.coding.loop.LoopPlan` v1）的声明式循环配置，专攻**TGA 年度最佳游戏水准的原创心理与感官恐怖游戏**，覆盖 **剧情 → 逻辑 → UI/图片生成 → MIDI 设计** 四大核心生产闭环。

---

## 1. 两套配置的定位与选型

| 配置文件 | 适用阶段 | 拓扑结构 | 优势与前置条件 |
| :--- | :--- | :--- | :--- |
| [`godot-tga-horror-master.json`](./godot-tga-horror-master.json) | **推荐主配置（0 → 1 → N 全周期）** | `Fork-Join 绿灯竞演` → `导演立项与验真脚手架` → 外层章节 `Repeat`（4 个带 `stage_gate_*` 零浪费跳过的内层自循环 + 集成构建 + 只读 TGA 严审 + 里程碑推进） | 零 Git 合并冲突、非 Git 目录也可直接运行、支持 TGA 审校定向只返工受影响的单个或多个环节（如仅返工 MIDI 或仅返工 UI） |
| [`godot-tga-horror-parallel-sprint.json`](./godot-tga-horror-parallel-sprint.json) | **进阶加速（单章多轨并行冲刺）** | `剧情契约锁定` → `Parallel(GIT_WORKTREE_PER_TRACK)` 四轨并发（`Logic` + `FollowTrack` 实时只读审计 || `Visual/UI/Image` || `MIDI/Audio`）→ `合并集成 + TGA 终审抛光` | 3 条生产写轨 + 1 条事件驱动只读审计轨真并发执行；需在已初始化 Git 且已有 `tools/verify_*.py` 骨架的 Godot 仓库中运行 |

---

## 2. 拓扑总览

### 2.1 主配置：`godot-tga-horror-master.json`

```mermaid
flowchart TD
    subgraph P0["Phase 0 · 绿灯竞演与立项定稿"]
        direction TB
        PA["Track A (ReadOnly)<br/>规则悖论与核心交互母语<br/>FRAMED / Gorogoa / Monument Valley<br/>Ghost Trick / Ace Attorney / 生存契约玩法"]
        PB["Track B (ReadOnly)<br/>心理下潜与感官推进<br/>Edith Finch / Inside / Limbo<br/>零HUD / 主题失谐 / 绝对静默"]
        DIR["Director 融合定稿 + Godot 4 骨架<br/>+ 6 个 Python 机械验真脚本<br/>verifier: verify_greenlight.py"]
        PA --> DIR
        PB --> DIR
    end

    subgraph P1["Phase 1..N · 外层里程碑/章节大循环 (Repeat)"]
        direction TB
        G1{"stage_gate_narrative?"}
        S1["① 剧情与规则谜题自循环<br/>契约条文 / BFS可解谜题图 / 质证 / 感官曲线<br/>verifier: verify_narrative.py"]
        G2{"stage_gate_logic?"}
        S2["② Godot 4 逻辑自循环<br/>强类型GDScript / 机制手感 / 无头通关测试<br/>verifier: verify_godot_logic.py"]
        G3{"stage_gate_art_ui?"}
        S3["③ UI / Shader / 图片生成自循环<br/>Diegetic UI / MCP生图优先+程序化兜底<br/>verifier: verify_visual_ui.py"]
        G4{"stage_gate_midi?"}
        S4["④ MIDI 与动态声学自循环<br/>多轨.mid / 非静音分轨渲染 / 绝对静默真空<br/>verifier: verify_midi_audio.py"]
        INT["⑤ 集成构建与全量验真<br/>verifier: verify_build_gate.py"]
        QA["⑥ TGA 恐怖大师只读审校 (ReadOnly)<br/>5维度>=8.5分方可放行，否则精确写 stage_gate_*"]
        ADV{"NEXT_MILESTONE?"}
        NEXT["导演推进下一里程碑<br/>重置 4 个 stage_gate_* 为 RUN"]

        G1 -->|RUN| S1 --> G2
        G1 -->|SKIP| G2
        G2 -->|RUN| S2 --> G3
        G2 -->|SKIP| G3
        G3 -->|RUN| S3 --> G4
        G3 -->|SKIP| G4
        G4 -->|RUN| S4 --> INT
        G4 -->|SKIP| INT
        INT --> QA --> ADV
        ADV -->|NEXT_MILESTONE| NEXT --> G1
        ADV -->|REVISE_*| G1
    end

    DIR --> G1
    QA -->|GOLD_APPROVED + verify_build_gate.py=0| DONE(["完成交付"])
```

### 2.2 为什么这样设计（贴合 KMP-Pi Loop 引擎特性）

1. **零浪费定向返工（Blackboard `stage_gate_*` + `Branch`）**：`tga-horror-critic` 在发现例如“高潮前缺少 2.5 秒静默真空”时，只将 `stage_gate_midi` 设为 `RUN`、其余三项设为 `SKIP`，下一轮外循环直接 0 Token 跳过剧情/逻辑/UI，直奔 MIDI 环节精修后再集成复审。
2. **防上下文腐化与防重复开销平衡**：
   - 立项竞演、集成构建、TGA 严审采用 `SessionPolicy.Fresh`，保持绝对客观；
   - 四个内层生产自循环采用 `ReuseRole(maxStepsPerSession=3, maxContextRatio=0.72)`，允许在单阶段调试报错或精修审美时连贯收敛，超过 3 步或 72% 上下文自动清洁滚动。
3. **跨平台硬验真门禁（`StepVerifierSpec` + `runOnlyOnVerdicts`）**：
   - 全部门禁统一通过 `python tools/verify_*.py` 执行，天然兼容 Windows PowerShell 5.1 / macOS / Linux；
   - 仅在角色宣称本阶段就绪（`*_READY` / `DONE`）时触发机械校验，一旦校验失败自动否决停止条件并把错误尾日志注入下一轮 `<previous_handoff>`。
4. **规避引擎边界陷阱**：`parallel-sprint` 中的 `GitWorktree` 与 `OnMailbox` / `closeMailboxesOnExit` 均置于单次顶层 `Parallel` 内（绝不嵌套在外层 `Repeat` 中），并通过目录归属划分保证三路并行零合并冲突。

---

## 3. 快速上手

### 3.1 复制配置到目标 Godot 游戏目录

在你的目标 Godot 4 项目目录（例如 `F:\Games\MyHorrorGame`）中：

```powershell
# 1. 初始化项目目录（如使用并行 Worktree 冲刺模式，必须初始化 Git）
mkdir F:\Games\MyHorrorGame\.pi\loops -Force
Copy-Item F:\Github\KMP-Pi\docs\loops\godot-tga-horror-master.json F:\Games\MyHorrorGame\.pi\loops\
Copy-Item F:\Github\KMP-Pi\docs\loops\godot-tga-horror-parallel-sprint.json F:\Games\MyHorrorGame\.pi\loops\

cd F:\Games\MyHorrorGame
git init
git commit --allow-empty -m "chore: init godot horror project"
```

### 3.2 校验配置并启动

```powershell
# 校验配置合法性（需 --trust-project 放行项目级 .pi/loops 与 Shell Verifier）
pi loop validate godot-tga-horror-master --trust-project

# 方式 A：CLI 直接启动全周期开发循环
pi loop run godot-tga-horror-master --trust-project

# 方式 B：在 TUI 交互界面中启动（支持实时看多轨进度、Alt+P 暂停、人工 Steer 注入创意指示）
pi --trust-project
# 在 TUI 中输入：
# /loop run godot-tga-horror-master

# 方式 C：断点续跑（进程中断或人工暂停后零丢失恢复）
pi loop list
pi loop resume <runId> --trust-project
```

---

## 4. 进阶配置：按环节异构分配模型与生图 MCP

两套 JSON 均未硬编码 `modelSpec` / `cliBackend`，以便开箱即用；KMP-Pi 会自动将 `<project>/.pi/agents/<roleId>.md` 的 Frontmatter 合并到对应角色。你可以按环节特长自由混编最强模型：

示例：创建 `.pi/agents/narrative-designer.md`：
```markdown
---
name: narrative-designer
model: anthropic/claude-opus-4-6
thinking: high
---
```

示例：创建 `.pi/agents/godot-logic-engineer.md`：
```markdown
---
name: godot-logic-engineer
cliBackend: codex-cli
thinking: medium
---
```

示例：创建 `.pi/agents/tga-horror-critic.md`（使用异构模型家族做对抗评审，避免同模型自夸）：
```markdown
---
name: tga-horror-critic
model: google/gemini-2.5-pro
thinking: high
readOnly: true
---
```

### 生图 MCP 与工具环境建议
- **Godot 4**：将 `godot4` / `godot` 加入系统 `PATH`（或设置环境变量 `GODOT_BIN`），`tools/verify_godot_logic.py` 会自动调用无头模式执行语法与通关逻辑冒烟测试。
- **图片生成（UI / 原画）**：`visual-ui-artist` 已开启 `"enableMcp": true`。若你在 `.pi/mcp.json` 中接入了 Flux / Nano Banana / ComfyUI / Stable Diffusion 等生图 MCP，该角色会优先调用 MCP 按 `docs/asset_manifest.json` 批量生图并做风格统一；若未接入，则自动回退到高艺术度 Python 程序化绘画 + Godot Shader 管线（`verify_visual_ui.py` 会检测像素方差以拦截敷衍纯色占位图）。
- **MIDI 与音频合成**：建议安装 `pip install mido pillow`；若额外安装 `fluidsynth` 及任意 `.sf2` 音色库，MIDI 渲染音色质感会进一步跃升；无外部依赖时脚本仍可用纯 Python 零依赖生成合法 SMF Type-1 `.mid` 与 DSP 合成 `.wav` 分轨。
