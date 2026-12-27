# TGA 心理恐怖 Godot 4 游戏开发 Loop 模式配置指南

本目录提供两套完全对齐 KMP-Pi `dev.pi.coding.loop`（`version = 1`）真实 Schema 与校验器的声明式 Loop 计划，覆盖 **剧情 → 逻辑 → UI/图片生成 → MIDI 声景 → 声画合流 → TGA 五维毒舌审校** 全链路：

1. **主方案（0→1 垂直切片与 TGA 级打磨）**：[tga-horror-godot-master.json](file:///F:/Github/KMP-Pi/docs/loops/tga-horror-godot-master.json)
   - 不要求目标目录预先 `git init`，适合空目录或新 Godot 4 工程冷启动；
   - 组合运用 KMP-Pi 全部五种 AST 原语：`Parallel`（Fork-Join 竞标 + 美术/MIDI 双轨 `SERIALIZE_WORKSPACE_LOCK`）、嵌套 `Repeat`、`Sequence(stopOnVerdicts)`、`Branch(last_verdict)` 与 `StepVerifierSpec(runOnlyOnVerdicts)`。
2. **进阶方案（多章节双轨并行量产）**：[tga-horror-godot-chapter-dual.json](file:///F:/Github/KMP-Pi/docs/loops/tga-horror-godot-chapter-dual.json)
   - 适合已完成垂直切片并纳入 Git 管理的 Godot 工程，推进 Act 2 ~ Finale；
   - 生产主轨运行在独立 `GitWorktree(commitEachStep = true)`，只读实时审计轨通过 `FollowTrack` 零延迟读取同一工作树，由 `OnMailbox("review_queue")` 事件唤醒并把整改票据写入黑板 `open_audit_tickets` + 定向邮箱（`fix_narrative` / `fix_logic` / `fix_art` / `fix_audio` / `fix_queue`）。

---

## 一、核心创意蓝图：九大经典精髓如何融合为单一文法

避免“把 8 个游戏硬拼成缝合怪”的关键，是把全部参考作品收束到一个统一母题——**“感知与规则的错位（Perceptual & Rule Dissonance）：不可力敌绝境，唯有操纵视窗、视角、时间切片、微物因果与逻辑矛盾，切出唯一生路。”**

| 参考来源 | 提炼的设计精髓（不照搬具体剧情） | 落入 Godot 4 Loop 的具体载体 |
| :--- | :--- | :--- |
| **《地狱公寓》（仅参考玩法）** | 绝对不可力敌的规则压迫、带语义陷阱的歧义条款、看似死局实则唯一的极窄“生路”、每次求生带来的认知污染与信任崩塌 | `design/01_rule_grammar.md` + `puzzle_truth_table.json` + `RuleStateMachine`（硬红线严禁照搬公寓/住户/血字原剧情） |
| **《致命框架》系列** | 漫画分镜顺序即因果时间线，微调窗格顺序彻底改写生死结局与黑色电影剪影质感 | `FrameBoard`（2~4 块可拖拽重排的观测窗格） |
| **《画中世界》** | 视窗缩放、前景剥离、跨时空边缘严丝合缝叠合连通，零文字的视觉隐喻押韵 | `ObservationFrame` 图层剥离 + `art_manifest.json` 像素级对齐锚点 + `frame_alignment_resonance.gdshader` |
| **《纪念碑谷》** | 埃舍尔式非欧几何旋转，让视觉错觉成为真实拓扑连通，并以转角视线遮挡规避不可直视的存在 | `non_euclidean_veil.gdshader` + 视角拓扑状态切换 |
| **《幽灵诡计》** | 触发死亡不走普通 Game Over，而是强制倒带至“死前 4 分钟 / 关键时间窗”，附身微小物态引发鲁布·戈德堡连锁因果逆转宿命 | `FatalEchoController` + `PossessableItem` 因果链状态机 |
| **《逆转裁判》** | 高张力的“证物指认逻辑矛盾”爆发感——恐怖化为**将观测窗格直接钉在规则条款/记忆的谎言词语上**，撕裂表象显露毛骨悚然的真相与隐藏生路 | `ContradictionPinner` + 120ms Hit-Stop + `paper_mandate_tear.gdshader` + 真空静默后的对位爆发乐段 |
| **《艾迪芬奇的记忆》** | “一室一命、机制即叙事”——每幕拥有一段专属心理隐喻微交互，让玩家用操作手感亲手体会角色的失重与宿命 | `act1_metaphor_mechanic.gd`（每章独立升级） |
| **《深入 Inside》/《地狱边境 Limbo》** | 零传统 HUD（Diegetic-First）、极简冷灰剪影负空间、压迫式肢体/环境反馈与极度克制的声音留白 | `SensoryDirector` 总线 + `sensory_post_process.gdshader` + 零弹窗 Diegetic UI + 1.5~3s `CUE_DEAD_SILENCE` |

---

## 二、主方案 Loop 拓扑总览（`tga-horror-godot-master.json`）

```mermaid
flowchart TD
    P0A["Track 1: concept-spatial (RO)<br/>FRAMED × Gorogoa × 纪念碑谷 × Inside"] --> P0J
    P0B["Track 2: concept-rule (RO)<br/>规则生路 × Ghost Trick × 逆转 × 艾迪芬奇"] --> P0J
    P0J["Phase 0 合成: horror-director<br/>立项宪章 & 反抄袭/感官曲线"] --> P1

    P1["Phase 1: godot-architect<br/>Godot 4 工程底座 + tools/verify_godot_loop.py<br/>Gate: --stage bootstrap"] --> S1

    subgraph P2 ["Phase 2: 四环节垂直切片生产"]
        S1["环节 1 剧情: horror-director (ReuseRole)"] --> S1G["只读审校: tga-horror-critic"]
        S1G -- "REVISE_NARRATIVE" --> S1
        S1G -- "NARRATIVE_LOCKED" --> S2

        S2["环节 2 逻辑: godot-architect (Fresh)<br/>Gate: --stage logic + 求解器无死锁"] --> S2CHK{"LOGIC_VERIFIED?"}
        S2CHK -- "否 / Verifier 否决" --> S2
        S2CHK -- "是" --> PAR

        subgraph PAR ["环节 3 & 4 并行双轨 (SERIALIZE_WORKSPACE_LOCK)"]
            S3["Lane 1: art-ui-director<br/>MCP生图 / Python+Shader + 零HUD<br/>Gate: --stage art"]
            S4["Lane 2: midi-sound-designer<br/>SMF Type-1 MIDI + 真空静默 + WAV分轨<br/>Gate: --stage midi"]
        end

        PAR --> S5["Stage 5 声画合流: godot-architect<br/>Hit-Stop / 节拍光影 / 主场景装配<br/>Gate: --stage integration"]
    end

    S5 --> P3G

    subgraph P3 ["Phase 3: TGA 毒舌五维审校 & 精准路由返工 (Repeat ≤ 8)"]
        P3G["tga-final-gate (只读)<br/>TGA_GOLD 时自动触发 --stage full 硬校验"]
        P3G -- "FIX_NARRATIVE" --> R1["剧情重写 -> 逻辑同步"]
        P3G -- "FIX_LOGIC" --> R2["逻辑返工"]
        P3G -- "FIX_ART_UI" --> R3["美术/UI/Shader 返工"]
        P3G -- "FIX_AUDIO_MIDI" --> R4["MIDI/静默/音频返工"]
        P3G -- "FIX_SENSORY_SYNC / Verifier失败" --> R5["声画整合与全量修复"]
        R1 & R2 & R3 & R4 & R5 --> P3G
    end

    P3G -- "TGA_GOLD + full PASS" --> P4["Phase 4: horror-director<br/>输出 TGA_SLICE_DOSSIER.md 参评交付档案"]
```

---

## 三、四大环节的工程闭环与防幻觉设计

1. **环节 1 · 剧情（Narrative Loop）**：
   - 不只写散文剧本，必须同步交付机器可校验的 `puzzle_truth_table.json`（含 `initial_state`、`transitions`、`death_traps`、`survival_state` 与 `golden_path`）以及 `sensory_beat_sheet.json`（逐拍 `tension`/`dread`/`midi_cue_marker`）；
   - 由硬只读的 `tga-horror-critic`（`readOnly: true`、`cliPermission: "plan"`）当场把关，避免后续编码在漏洞剧本上白干。
2. **环节 2 · 逻辑（Godot 4 Logic Loop）**：
   - 强类型 GDScript 4 数据驱动，严禁 Godot 3 废弃 API；
   - `StepVerifierSpec` 运行 `python tools/verify_godot_loop.py --stage logic`：图搜索验证 `puzzle_truth_table.json` 必达生路且无软锁 + 校验 `.tscn`/`.gd` 资源断链 + 若本机已装 Godot 4 则运行 `godot --headless --quit` 实机检查；任何报错自动否决 `LOGIC_VERIFIED` 并带日志重修。
3. **环节 3 · UI 或图片生成（Art / Diegetic UI / Shader Lane）**：
   - 严格写入边界：`assets/art/`、`assets/ui/`、`shaders/`、`scenes/ui/`、`tools/gen_art*`、`design/art_manifest.json`（与 MIDI 轨零文件冲突）；
   - `enableMcp: true` 支持**双轨落地**：已挂载生图 MCP（如 ComfyUI / Flux / Nano Banana 等）时直接调用并做色板与对齐锚点后处理；无外部生图 MCP 时以可复现 Python 精细矢量/纹理绘图 + Godot 4 `.gdshader` 产出高质感分层图幅，校验脚本自动拦截纯色占位块与传统 HUD 违规节点。
4. **环节 4 · MIDI 设计（Adaptive MIDI & Psychological Soundscape Lane）**：
   - 严格写入边界：`audio/`、`scripts/audio/`、`tools/gen_midi*`、`design/audio_manifest.json`；
   - 生成真实可检验的 **SMF Type-1 二进制 `.mid`**（含 7/8 与 15/16 不对称拍号、三全音/微音程张力、多轨 Channel 与 `CUE_DEAD_SILENCE` / `CUE_CONTRADICTION_BREAK` Meta Marker），同时渲染 **44.1kHz WAV/OGG 垂直分轨 Stems**（优先本地 FluidSynth/SoundFont，无依赖时使用内置纯 Python 物理建模/FM 合成器）并接入 Godot 4 `AdaptiveMidiDirector` 与 `audio_bus_layout.tres`，确保 Godot 4 开箱即响且节拍与光影共振。

---

## 四、运行、异构模型编排与 TUI 人工介入指南

### 1. 校验与启动命令

将目标 JSON 复制到你的 Godot 游戏项目 `.pi/loops/`，或直接通过路径运行：

```powershell
# 1) 静态校验计划（0 Error / 0 Warning 才会退出 0）
pi loop validate F:\Github\KMP-Pi\docs\loops\tga-horror-godot-master.json --trust-project

# 2) 在你的 Godot 项目根目录启动 0->1 主循环（无头文本/JSON流模式）
cd F:\Games\MyTgaHorrorGame
pi loop run F:\Github\KMP-Pi\docs\loops\tga-horror-godot-master.json --trust-project

# 3) 在 Pi 交互式 TUI 中启动（推荐：支持多泳道切换与实时导演介入）
/loop run F:\Github\KMP-Pi\docs\loops\tga-horror-godot-master.json

# 4) Act 1 通过并 git commit 后，推进 Act 2+ 双轨并行章节量产
/loop run F:\Github\KMP-Pi\docs\loops\tga-horror-godot-chapter-dual.json "制作 Act 2：钟楼镜像回廊与第二层身份反转"
```

> **安全与信任提示**：若把 JSON 放入 `<godot-project>/.pi/loops/`，由于配置包含 `tools/verify_godot_loop.py` Shell Verifier，按 KMP-Pi Fail-Closed 安全边界需首次信任该项目或传 `--trust-project`。

### 2. 推荐异构多模型分配（发挥最大跨模型对抗红利）

两份 JSON 刻意未写死 `provider`/`modelSpec`，默认继承你的当前模型，并支持在 `<godot-project>/.pi/agents/<roleId>.md` 放置轻量角色路由卡按需为单个角色覆盖模型（无需改 JSON）：

| 角色 ID | 推荐模型倾向 | 理由 |
| :--- | :--- | :--- |
| `horror-director` | 长上下文文学与强推理旗舰模型（`thinking: xhigh`） | 伏笔回收、语义双关、心理暗涌与文字克制力最强 |
| `godot-architect` | 强代码与工程执行模型 / `codex-cli` | GDScript 4 强类型、`.tscn` 结构精确度与校验脚本稳定性最高 |
| `art-ui-director` | 视觉/Shader 强模型 + 挂载生图 MCP | 兼顾视觉审美、Shader 数学与外部生图管线后处理 |
| `midi-sound-designer` | 强逻辑+音乐结构模型（Python 二进制 MIDI + 音频合成） | 乐理对位严谨、不对称拍号与合成器 DSP 代码一次成型 |
| `tga-horror-critic` / `continuous-sensory-critic` | **务必选用与主创不同家族的旗舰模型** | 消除同源模型“自己夸自己”的品味盲区，实现真正跨模型对抗审校 |

示例 `<godot-project>/.pi/agents/tga-horror-critic.md`（仅覆盖模型，保留 JSON 中的完整评审提示词）：
```markdown
---
name: tga-horror-critic
provider: claude-cli
model: claude-opus-4-6
thinking: xhigh
readOnly: true
---
```

### 3. TUI 运行期导演调控快捷键

- **`Alt+0`**：切回 `Overview` 全局总览（同时盯住 Art/UI 与 MIDI 并行泳道或双轨进度）
- **`Alt+1` ~ `Alt+9`**：切换聚焦具体泳道（如 `lane-art-ui` / `lane-midi-audio` / `track-sensory-critic`）
- **`Alt+P`** 或 **`Esc`（轻按一次）**：软暂停循环，检查刚生成的剧本、Godot 场景或试听 WAV/MIDI
- **`/loop steer <导演指令>`** 或 **`/loop note <下轮重点>`**：无需中断重启，直接向当前焦点泳道注入创意微调（例如：`把 Act 1 真空静默延长到 2.4 秒，并在恢复瞬间加入 40Hz 低频心脏重击`）
- **`pi loop resume <runId>`**：断电/退出后基于 `ledger.jsonl` 幂等续跑，零进度丢失。
