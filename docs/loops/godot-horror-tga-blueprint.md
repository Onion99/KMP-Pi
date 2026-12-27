# 《回廊第零格（FRAME ZERO）》Godot 4 恐怖游戏开发 KMP-Pi Loop 编排蓝图

> **定位**：冲击 TGA 年度最佳游戏 / 最佳独立游戏 / 最佳叙事奖项的心理与感官恐怖杰作全链路开发配置。  
> **配套可执行配置**：[godot-horror-tga-loop.json](file:///F:/Github/KMP-Pi/docs/loops/godot-horror-tga-loop.json)  
> **配套确定性门禁**：[verify_slice.py](file:///F:/Github/KMP-Pi/docs/loops/verify_slice.py)

---

## 一、原创游戏核心概念：为什么这样融合，才能冲击 TGA？

很多“多作融合”项目会沦为生硬的小游戏拼盘。要具备 TGA 年度级艺术完整度，所有参考作品的精髓必须被收束为**同一套世界观隐喻与统一交互文法**。

### 1.1 高概念（High Concept）

- **原创舞台**：一座停业四十年的实验性**“零号记忆洗印暗房 / 折叠疗养回廊”**——不是传统鬼屋，而是人类曾用来“剪除创伤记忆”的影像因果处理建筑。
- **玩家身份**：醒来成为**“第 19 号审校员”**。每当暗房钟摆将停，红灯自动在墙面投影一份绝对不可违抗的**《放映契约》（Rule-Horror）**，冷酷宣告若干条字面守则与“必然发生的死亡画面”。
- **对黑色火种《地狱公寓》的精确致敬边界**：
  - **绝对不照搬**：不沿用鬼公寓世界观、住户血字任务外壳、原著人物或任何具体桥段。
  - **深度汲取玩法精髓**：吃透其最令人窒息的**“绝对规则不可违背 + 字面歧义隐藏唯一生路 + 倒计时博弈 + 前任参与者残缺遗留档案（线索与误导并存） + 庇护安全区逐步被规则反向侵蚀”**的智力与心理压迫机制。

### 1.2 八大参考名作的设计精髓与统一交互文法

| 参考作品 | 抽取的设计精髓 | 在《回廊第零格》中的统一落地形态（Godot 4 2.5D） |
| :--- | :--- | :--- |
| **《地狱公寓》** | 绝对生路契约、字面逻辑死局、档案留痕、安全区瓦解 | **《放映契约》规则引擎**：规则从不说谎但藏有逻辑前提；解谜必须严格满足每一条字面约束 |
| **《致命框架》** | 拖拽重排动态分镜改写事件因果时序 | **剪辑台分镜重排**：拖动/交换 4~6 格动态胶片，改写角色与异常触发的先后因果 |
| **《画中世界》** | 图像缩放、抽离前景图层与跨时空几何叠印 | **暗房抽层叠印**：拉出镜框、门洞、百叶窗光影叠印到另一格记忆上，视觉对齐直接打通新通路 |
| **《纪念碑谷》** | 视错觉与不可能几何拓扑 | **不可靠透视回廊**：借视角遮挡拼接逃生路径，但每次“空间欺骗”会反向扭曲庇护暗房本身 |
| **《幽灵诡计》** | 死前四分钟回溯 + 附身器物策划物理微连锁 | **停格 240 秒器物连锁**：在触犯死律的最后 4 分钟切入黑白红停格长镜头，附身微小物（拉绳/唱针/滴水阀/胶片卡扣）触发无环连锁 |
| **《逆转裁判》** | 高压听证、证词与物证拍合指证、心理崩塌爆发 | **破契审校听证**：当字面规则构成逻辑死局时，用画面/声波物证精准拍合条文矛盾（“此处显影不成立！”）击碎死律 |
| **《艾迪·芬奇的记忆》** | 一幕一机制的体感叙事共情（Kinesthetic Empathy） | **前任审校员遗留记忆切片**：每章一段专属体感操作（双轨分心摇片、显影池盲捞证词等），操作手感本身即情绪语言 |
| **《Inside》 / 《Limbo》** | 极简无 HUD、光影剪影纵深、沉默压迫与物理质感 | **全场景内叙事（Diegetic UI）与暗房光影美学**：零传统血条/任务栏，靠红灯投影、阴影 0.3s 滞后与呼吸感留白建立顶级恐怖氛围 |

### 1.3 五幕垂直切片与终章 Meta-Narrative 核爆反转

1. **`slice_01`（TGA Demo 核心垂直切片）《第一卷：红灯三秒》**：零文字教学，完整打通“分镜因果重排 → 镜面抽层叠印 → 死前 240 秒停格微连锁 → 首次破契指证”全闭环。
2. **`slice_02`《第二卷：错位长廊》**：引入不可靠透视与空间声源误导，首次打破“回到暗房剪辑台就绝对安全”的心理预期。
3. **`slice_03`《第三卷：双轨放映员》**：引入艾迪·芬奇式双轨分心操控记忆片段 + 双证人交叉矛盾指证，揭示前任审校员笔记字迹与玩家笔迹的惊悚重叠。
4. **`slice_04`《第四卷：显影池底》**：《放映契约》开始动态读取并反制玩家前三章的操作习惯（Meta-Horror 压迫峰值）。
5. **`slice_05`（终章 & Gold Master）《第零卷：未剪辑原片》**：支持跨章抽取前四卷胶片重新叠印——最终破契揭晓核心反转：**《放映契约》并非恶灵诅咒，而是玩家自己为逃避无法承受的真实创伤而写下的潜意识防卫协议；每一条死亡禁律都是阻止你想起真相的心理防线。** 音乐盒主题以**逆行倒影变奏**重响，收束于“剪断原片继续第 20 次安全遗忘”或“带着破碎却完整的真实走出暗房”的灵魂抉择。

---

## 二、心理与感官五段递增架构（剧情 × 逻辑 × 视觉/UI × MIDI 强绑定）

所有阶段通过 Godot Autoload `SensoryDirector` 共享同一状态机，彻底消除“剧情吓人但音乐出戏”或“UI 破坏沉浸感”的割裂问题：

| 心理阶段 | 叙事与玩法状态 | 视觉 / Diegetic UI / Shader 推进 | 自适应 SMF Type-1 MIDI 推进 |
| :--- | :--- | :--- | :--- |
| **Stage 0 · 静谧异样** | 暗房初醒、翻阅静默胶片 | 炭黑/银盐冷灰高对比剪影，极轻胶片颗粒，零文字 UI | 60 BPM 单音音乐盒 / 孤独钢琴 Leitmotif，大量留白休止 |
| **Stage 1 · 规则逼近** | 红灯亮起，投影《放映契约》 | 契约文字以红灯显影方式浮于墙面，暗角随心跳微呼吸 | 加入 Track 2 次低频 Sub-bass Drone，BPM 缓升至 72，半音微失谐 |
| **Stage 2 · 认知裂隙** | 图层叠印、视错觉与前任异常档案 | 边缘色差 `chromatic_aberration` 递增，角色/器物阴影产生 `0.3s` 异常滞后 | Track 0 切换 **5/4 或 7/8 失衡拍号**，Track 3 叠入三全音与小二度摩擦和弦 |
| **Stage 3 · 死线连锁与破契** | 死前 240 秒停格连锁 → 规则法庭拍合指证 | 高对比黑白红剪影 + 胶片高速抖动；指证拍合瞬间触发 **反色定格脉冲** | 心跳/秒表轨逼近 118 BPM + Shepard 无限升调 PitchBend；**高潮前 400ms+ 全频 Silence Drop 静音骤停**，随后一记干脆胶片卡扣/钟锤重击 |
| **Stage 4 · 真相余震** | 破契崩解、记忆真容显影 | 红灯熄灭，暖银色自然光穿过暗房尘埃，所有扭曲几何归位 | 主题音乐盒动机以**逆行倒影（Retrograde Inversion）**缓缓重奏，情绪由窒息恐怖升华为震撼与余哀 |

---

## 三、KMP-Pi Loop 模式拓扑与工程架构

该配置文件严格符合 KMP-Pi `dev.pi.coding.loop.LoopPlan` v1 Schema，融合了 KMP-Pi Loop Mode 的**全部五大核心原语**：`Parallel`（分叉并行）、`Sequence`（串行流水线）、`Repeat`（多层嵌套自循环）、`Branch`（条件精准返工）与 `Step`（独立角色/模型/权限/验证器）。

```mermaid
flowchart TD
    Start(["启动 pi loop run"]) --> P0Fork

    subgraph P0 ["Phase 0 · 概念探索分叉汇合 (Fork-Join)"]
        P0Fork{"Parallel (ReadOnly)"}
        P0Fork --> HA["track-horror-architect<br/>恐怖机制与规则诡计探索"]
        P0Fork --> SV["track-sensory-visionary<br/>无 HUD 视觉与 MIDI 规范探索"]
        HA --> Dir["step-director-bootstrap<br/>总导演定稿圣经 + Godot骨架 + verify_slice.py"]
        SV --> Dir
    end

    Dir --> OuterLoop

    subgraph P1 ["Phase 1 · 垂直切片迭代大循环 (production-slice-cycle)"]
        OuterLoop{"Branch: 依据 critic-audit 上轮裁决路由"}

        OuterLoop -->|"首轮 / NEXT_SLICE"| S1["环节 1: stage1-narrative-loop<br/>narrative-architect (剧情+puzzle_graph)"]
        S1 --> S2["环节 2: stage2-logic-loop<br/>godot-logic-engineer (GDScript+双端契约)"]
        S2 --> S3{"环节 3: Parallel (disjoint CustomCwd)"}
        S3 --> S3A["track-ui-art (cwd: ui_art)<br/>UI/Shader + 图片生成管线"]
        S3 --> S3B["track-midi-audio (cwd: audio_midi)<br/>SMF Type-1 MIDI + 声景合成"]
        S3A --> S4["环节 4: step-integrate<br/>slice-integrator (Godot 装配+集成校验)"]
        S3B --> S4

        OuterLoop -->|"REVISE_NARRATIVE"| RN["定向返工: 剧情 -> 逻辑同步 -> 并行感官 -> 重集成"]
        OuterLoop -->|"REVISE_LOGIC"| RL["定向返工: 逻辑修复 -> 重集成"]
        OuterLoop -->|"REVISE_SENSORY"| RS["定向返工: Parallel(UI/图 || MIDI) -> 重集成"]

        S4 --> Critic["环节 5: critic-audit (ReadOnly, Fresh Session)<br/>TGA 恐怖大师五维评审门禁"]
        RN --> Critic
        RL --> Critic
        RS --> Critic
    end

    Critic -->|"REVISE_* / NEXT_SLICE"| OuterLoop
    Critic -->|"GOLD_MASTER_APPROVED + gold_master verifier PASS"| End(["Loop 完成 · 交付 TGA 级版本"])
```

### 3.1 关键工程设计与防坑机制（完全贴合 KMP-Pi 运行时内核）

1. **为什么视觉/图片生成（3A）与 MIDI 设计（3B）能真正并行且零冲突？**
   - KMP-Pi 的 `LoopPlanValidator` 在 `SHARED_IF_SINGLE_WRITER` 下会静态拦截重叠目录的并发写入；而 `GitWorktree` 嵌套在外层 `Repeat` 多轮循环中会出现跨轮复用分支管理复杂度。
   - 本配置采用 **隔离无重叠子目录 `CustomCwd("ui_art")` 与 `CustomCwd("audio_midi")`**，恰好一一映射 Godot 项目的 `res://ui_art/` 与 `res://audio_midi/`！
   - 前置的 `step-director-bootstrap` 保证两目录在进入并行前已存在；`step-logic` 在结束前向 `ui_art/_slice_contract.md`、`audio_midi/_slice_contract.md` 及 Blackboard 槽位 `logic_hooks_contract` 写入完整接口契约，因此即使在严格沙箱限制下两条并行轨也完全自洽、零写锁阻塞、可无限次跨章迭代。
2. **为什么评审角色（`horror-tga-critic`）必须 `readOnly: true` + `SessionPolicy.Fresh`？**
   - `readOnly: true` + `cliPermission: "plan"` + `enableMcp: false` 在运行期强制裁除一切写工具，防止评委“既当裁判又偷偷改代码降标准”。
   - 每轮采用 `Fresh` 全新会话，彻底避免上下文惯性导致的自我确认偏差（Self-Confirmation Bias）；同时其终极 `GOLD_MASTER_APPROVED` 裁决仍绑定了确定性外部脚本门禁 `verify_slice.py --stage gold_master`，杜绝“幻觉通过”。
3. **精准条件返工（`Branch(last_verdict)`）省去 60%+ 无效返工 Token**
   - 若评委判定剧情和机制极佳、仅 MIDI 张力或 UI 质感不够，裁决 `REVISE_SENSORY` 会直接跳过剧情与逻辑阶段，并行唤起 `ui_art` 与 `audio_midi` 精修并重新集成，极大加速迭代收敛。
4. **控制 Blackboard 体积，避免触发 16,000 字符 Prompt 截断**
   - `LoopPromptAssembler` 的 Blackboard 注入上限为 3,500 chars；因此所有长文本剧本、解谜图、接口契约全部落盘至项目文件（`design/`、`ui_art/_slice_contract.md`、`audio_midi/_slice_contract.md`），Blackboard 仅存放**精炼摘要、当前切片 ID (`current_slice`)、五维评分卡 (`critic_scorecard`) 与返工指令 (`revision_directive`)**，且每个 `Step` 显式声明 `readSlots` 按需订阅。

---

## 四、角色与多模型混编建议（适配本机 `agy-cli` + `codex-cli`）

`godot-horror-tga-loop.json` 默认留空 `modelSpec`，开箱即继承您 `~/.pi/agent/settings.json` 中的默认模型（当前为 `agy-cli/gemini-4-neon`）或命令行 `--model` 参数。

如果您希望发挥不同模型的特长做**多模型强强联手**，可在对应 `roles.<id>` 中填入 `modelSpec`（或在 Godot 项目创建 `.pi/agents/<roleId>.md` 角色卡覆盖）：

| 角色 ID | 职责 | 权限 & 会话 | 思考深度 | 推荐多模型混编方案 |
| :--- | :--- | :--- | :--- | :--- |
| `horror-architect` | 概念探索：规则诡计与多反转架构 | 只读 `plan` / `fresh` | `xhigh` | `agy-cli/gemini-4-neon` 或 `agy-cli/claude-opus-5-5` |
| `sensory-visionary` | 概念探索：无 HUD 美学与 MIDI 声学 | 只读 `plan` / `fresh` | `xhigh` | `agy-cli/gemini-4-neon` |
| `game-director` | 定稿圣经、Godot 骨架与验证门禁 | 可写 `accept-edits` / `fresh` | `xhigh` | `agy-cli/gemini-4-neon` |
| `narrative-architect` | **环节 1 · 剧情/契约/分镜/矛盾剧本** | 可写 `accept-edits` / `reuse_role(3)` | `xhigh` | `agy-cli/claude-opus-5-5` 或 `agy-cli/gemini-4-neon` |
| `godot-logic-engineer` | **环节 2 · Godot 4 GDScript 核心逻辑** | 可写 `accept-edits` / `reuse_role(3)` | `high` | `codex-cli/gpt-6-luna` 或 `agy-cli/gemini-4-neon` |
| `ui-art-director` | **环节 3A · UI / Shader / 图片生成** | 可写 `accept-edits` / `reuse_role(3)` | `high` | `agy-cli/gemini-4-neon`（可挂载图像生成 MCP） |
| `midi-sound-designer` | **环节 3B · SMF MIDI / 恐怖声景合成** | 可写 `accept-edits` / `reuse_role(3)` | `high` | `codex-cli/gpt-6-luna` 或 `agy-cli/gemini-4-neon` |
| `slice-integrator` | **环节 4 · 切片装配与 Godot 构建校验** | 可写 `accept-edits` / `fresh` | `high` | `codex-cli/gpt-6-luna` |
| `horror-tga-critic` | **环节 5 · 只读 TGA 恐怖大师评委** | 只读 `plan` / `fresh` | `xhigh` | `agy-cli/claude-opus-5-5`（异构模型互审防盲区！） |

> **生图 MCP 扩展提示**：若您的 Godot 工作区 `.pi/mcp.json` 配置了图像生成 MCP Server（如 Nano Banana / Flux / ComfyUI MCP），`ui-art-director` 会自动透传调用（已设 `readOnly: false` 且未禁用 MCP）；未配置时则自动回退到高美学 Python 分层剪影/光照/胶片颗粒程序化生成脚本，且由 `verify_slice.py` 强制拦截低熵单色占位图！

---

## 五、确定性七阶段验证门禁（`tools/verify_slice.py`）

[verify_slice.py](file:///F:/Github/KMP-Pi/docs/loops/verify_slice.py) 零第三方依赖（仅 Python 3 标准库），为每个关键环节提供不可作弊的机器门禁：

- `--stage bootstrap`：校验圣经/路线图/声景文档、`project.godot`（Godot 4 `config_version=5`）以及 `ui_art/`、`audio_midi/` 并行目录已就绪。
- `--stage narrative`：解析 `puzzle_graph.json`，严格检验 `covenant_rules >= 3`、`panels >= 3`、`layer_overlaps >= 1`、`rewind_timeline_sec >= 60`、`possession_chain` **有向无环图（DFS 判环与悬空引用检测）**、`contradictions >= 1`、`sensory_beats` 覆盖 `0..4` 全五级以及 `solvable_path` 生路证明。
- `--stage logic`：校验 GDScript 与切片 `.tscn` 存在、非空、`ui_art/_slice_contract.md` 与 `audio_midi/_slice_contract.md` 双端契约齐全，若本机 PATH 有 `godot`/`godot4` 自动执行 `--headless --quit` 检查。
- `--stage ui_art`：校验 `ui_art/manifest.json` 至少含 3 张图片与 1 个 `.gdshader`；**二进制解压 PNG IDAT 通道做色彩熵检测**，直接拦截偷懒的纯色占位块！
- `--stage midi`：校验 `audio_midi/manifest.json`、WAV 头部及 Godot 桥接脚本；**字节级解析 SMF Type-1 `.mid` 文件**（验证 `MThd` 格式=1、音轨数 >= 3、有效音符 >= 24、Tempo Meta 事件存在、含 PitchBend 心理张力弯音、且存在 >= 0.5 拍的全局 **Silence Drop** 静音骤停空档）。
- `--stage integration`：联动执行以上全部检验 + 全仓扫描 `.tscn/.tres/.gd/.json` 中每一条 `res://` 路径防止断链。
- `--stage gold_master`：校验 `CHAPTER_ROADMAP.json` 中**全部切片**均完成可玩闭环且全链路零断链、Godot 无头检查零错误。

---

## 六、在 Godot 项目中启动与操控指南

### 1. 部署到你的 Godot 4 游戏项目仓库

```powershell
# 假设你的 Godot 游戏项目在 F:\Games\FrameZero
New-Item -ItemType Directory -Force F:\Games\FrameZero\.pi\loops, F:\Games\FrameZero\tools | Out-Null
Copy-Item F:\Github\KMP-Pi\docs\loops\godot-horror-tga-loop.json F:\Games\FrameZero\.pi\loops\horror-tga.json
Copy-Item F:\Github\KMP-Pi\docs\loops\verify_slice.py F:\Games\FrameZero\tools\verify_slice.py
```

*(可选：若想在任意目录复用为全局模板，也可复制到 `$HOME\.pi\agent\loops\horror-tga.json`。)*

### 2. 校验与启动

```powershell
cd F:\Games\FrameZero

# 1) 静态合法性、写冲突与安全边界校验
pi loop validate horror-tga --trust-project

# 2) TUI 交互模式启动（推荐！可实时查看 0:Overview 总览与 ui_art / audio_midi 双并行泳道）
pi --loop horror-tga --trust-project
# 或在已打开的 pi TUI 中直接输入：
# /loop run horror-tga

# 3) Headless / JSON 事件流模式运行（适合无人值守夜间跑批）
pi loop run horror-tga --trust-project --mode text
```

### 3. 运行中实时导演介入（TUI 快捷键与命令）

- `Alt+0`：切回 **Overview** 跨轨总览，同时监控视觉轨与 MIDI 轨进度及 Blackboard 评分卡。
- `Alt+1..9`：切换查看单条并行泳道的实时输出。
- `Alt+P` 或 `/loop pause` / `/loop resume`：随时暂停审看生成的剧本、图片与 `.mid` 文件，再恢复推进。
- `/loop steer <指令>`：作为总制作人随时注入创意修正（例如：`把第一章红灯三秒的破契物证改成留声机倒放的半秒杂音`），系统会在当前步或下一步无缝吸收！
- 中断后随时幂等续跑：`pi loop resume <runId> --trust-project`（账本落盘在 `<sessionDir>/loops/<runId>/ledger.jsonl`，绝不污染 Godot 项目的 `git status`）。
