package dev.pik.coding.loop

import dev.pik.ai.model.PikAiJson
import dev.pik.coding.modes.interactive.InteractiveTheme
import dev.pik.coding.modes.interactive.PikThemePalette
import dev.pik.coding.modes.interactive.PikThemePalettes
import dev.pik.coding.modes.interactive.PikTuiStyle
import dev.pik.coding.modes.interactive.loop.LoopLaneBarComponent
import dev.pik.coding.modes.interactive.loop.LoopNodeEditorModal
import dev.pik.coding.modes.interactive.loop.LoopOverviewComponent
import dev.pik.coding.modes.interactive.loop.LoopStudioModal
import dev.pik.coding.modes.interactive.loop.LoopTrackViewportComponent
import dev.pik.coding.modes.interactive.loop.StudioFocus
import dev.pik.coding.modes.interactive.loop.TrackCompletedStepView
import dev.pik.coding.modes.interactive.loop.TrackToolEntry
import dev.pik.coding.modes.interactive.loop.TrackViewSnapshot
import dev.pik.coding.platform.InMemoryFileSystem
import dev.pik.tui.components.BorderStyle
import dev.pik.tui.components.Box
import dev.pik.tui.core.Component
import dev.pik.tui.util.AnsiColors
import dev.pik.tui.util.stripAnsi
import dev.pik.tui.util.truncateToWidth
import dev.pik.tui.util.visibleWidth
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test

class LoopUiDirectionPreviewHarnessTest {

    private val artifactDir = File("C:/Users/Administrator/.gemini/antigravity-cli/brain/d05e08c6-dc33-4dea-af0b-630e09a27b6a")
    private val scratchDir = File(artifactDir, "scratch")

    private val bannedSymbols = listOf("✦", "↻", "∥", "⎇", "◆", "◌", "‖", "✖", "⚠", "◂", "▸", "↵", "::", "->")

    private fun countBannedSymbols(lines: List<String>): Map<String, Int> {
        val text = lines.joinToString("\n") { stripAnsi(it) }
        val counts = LinkedHashMap<String, Int>()
        for (sym in bannedSymbols) {
            var idx = 0
            var c = 0
            while (true) {
                idx = text.indexOf(sym, idx)
                if (idx < 0) break
                c++
                idx += sym.length
            }
            if (c > 0) counts[sym] = c
        }
        return counts
    }

    private fun buildGodotDraft(): Pair<LoopStudioDraft, InMemoryFileSystem> {
        val fs = InMemoryFileSystem("/repo")
        fs.writeText("/repo/project.godot", "[application]\nconfig/name=\"FrameZero\"\n")
        val json = """
        {
          "version": 1,
          "id": "godot-vertical-slice-studio",
          "name": "Godot 4 垂直切片循环开发工作室",
          "description": "概念并行探索 -> 迭代切片主循环",
          "goal": "在 Godot 4 中迭代构建可运行的原创 2.5D 垂直切片，贯通核心玩法状态机、无 HUD 着色器视觉、自适应音频与无头验证。",
          "roles": {
            "godot-architect": {
              "id": "godot-architect",
              "description": "Phase 0 只读玩法与 Godot 4 场景树架构师",
              "systemPrompt": "以严格只读模式分析工作区并制定场景树分层、信号总线 Autoload 与核心玩法契约，写入 arch_spec。",
              "thinkingLevel": "xhigh",
              "toolNames": ["read", "grep", "find", "ls"],
              "cliPermission": "plan",
              "readOnly": true
            },
            "narrative-designer": {
              "id": "narrative-designer",
              "description": "Phase 0 只读叙事与关卡节奏策划",
              "systemPrompt": "设计本切片的规则线索、对话节拍与谜题状态图，写入 narrative_spec。",
              "thinkingLevel": "high",
              "toolNames": ["read", "grep", "find", "ls"],
              "cliPermission": "plan",
              "readOnly": true
            },
            "gdscript-coder": {
              "id": "gdscript-coder",
              "description": "Godot 4 核心玩法与状态机 GDScript 工程师",
              "systemPrompt": "依据 arch_spec 与 revision_directive 编写强类型 GDScript 与 .tscn 场景骨架，确保零语法报错。",
              "thinkingLevel": "high",
              "cliPermission": "accept-edits",
              "readOnly": false
            },
            "ui-shader-artist": {
              "id": "ui-shader-artist",
              "description": "并行轨道 A：无 HUD 界面与 Godot 4 Shader 美术",
              "systemPrompt": "在独立 worktree 中制作场景内投影 UI、材质与后处理 .gdshader，输出 ui_art/manifest.json。",
              "thinkingLevel": "high",
              "cliPermission": "accept-edits",
              "readOnly": false
            },
            "audio-composer": {
              "id": "audio-composer",
              "description": "并行轨道 B：自适应音频与音效桥接工程师",
              "systemPrompt": "在独立 worktree 中编写自适应音景脚本与 audio_midi/manifest.json，绑定张力曲线。",
              "thinkingLevel": "medium",
              "cliPermission": "accept-edits",
              "readOnly": false
            },
            "slice-integrator": {
              "id": "slice-integrator",
              "description": "垂直切片场景集成与自动化验证工程师",
              "systemPrompt": "装配 ui_art/ 与 audio_midi/ 进主场景 .tscn，跑通无头验证脚本，写入 integration_report。",
              "thinkingLevel": "high",
              "cliPermission": "accept-edits",
              "readOnly": false
            },
            "godot-critic": {
              "id": "godot-critic",
              "description": "只读品质评委与多路条件返工裁判",
              "systemPrompt": "严格只读审查切片质量，返回 APPROVED / REVISE_LOGIC / REVISE_ART。",
              "thinkingLevel": "xhigh",
              "toolNames": ["read", "grep", "find", "ls"],
              "cliPermission": "plan",
              "readOnly": true
            }
          },
          "root": {
            "type": "sequence",
            "id": "godot-master-seq",
            "steps": [
              {
                "type": "parallel",
                "id": "phase0-concept-fork",
                "join": "WAIT_ALL",
                "workspacePolicy": "SHARED_IF_SINGLE_WRITER",
                "branches": [
                  {
                    "trackId": "track-arch",
                    "label": "Godot Architecture",
                    "workspace": { "type": "read_only" },
                    "node": {
                      "type": "step",
                      "id": "step-arch",
                      "roleId": "godot-architect",
                      "promptTemplate": "制定 Godot 4 场景树与信号总线架构，写入 arch_spec。",
                      "writeSlot": "arch_spec"
                    }
                  },
                  {
                    "trackId": "track-narrative",
                    "label": "Narrative & Puzzle Graph",
                    "workspace": { "type": "read_only" },
                    "node": {
                      "type": "step",
                      "id": "step-narrative",
                      "roleId": "narrative-designer",
                      "promptTemplate": "输出第一切片叙事节拍与谜题图谱，写入 narrative_spec。",
                      "writeSlot": "narrative_spec"
                    }
                  }
                ]
              },
              {
                "type": "repeat",
                "id": "vertical-slice-loop",
                "trigger": { "type": "immediate" },
                "stopWhen": { "type": "verdict_in", "verdicts": ["APPROVED", "DONE"], "fromStepId": "step-critic" },
                "guardrails": { "maxIterations": 6, "maxTotalSteps": 48 },
                "body": {
                  "type": "sequence",
                  "id": "slice-iteration-seq",
                  "steps": [
                    {
                      "type": "step",
                      "id": "step-gdscript",
                      "roleId": "gdscript-coder",
                      "promptTemplate": "实现当前切片的核心 GDScript 玩法与场景逻辑。",
                      "readSlots": ["arch_spec", "narrative_spec", "revision_directive"]
                    },
                    {
                      "type": "parallel",
                      "id": "parallel-sensory",
                      "join": "WAIT_ALL",
                      "workspacePolicy": "GIT_WORKTREE_PER_TRACK",
                      "branches": [
                        {
                          "trackId": "track-art",
                          "label": "UI & Shaders",
                          "workspace": { "type": "git_worktree", "baseRef": "HEAD", "branchPrefix": "pik-godot-art" },
                          "node": {
                            "type": "step",
                            "id": "step-art",
                            "roleId": "ui-shader-artist",
                            "promptTemplate": "制作无 HUD 着色器与视觉资源并生成 ui_art/manifest.json。",
                            "readSlots": ["arch_spec"]
                          }
                        },
                        {
                          "trackId": "track-audio",
                          "label": "Adaptive Audio",
                          "workspace": { "type": "git_worktree", "baseRef": "HEAD", "branchPrefix": "pik-godot-audio" },
                          "node": {
                            "type": "step",
                            "id": "step-audio",
                            "roleId": "audio-composer",
                            "promptTemplate": "制作自适应音频与 audio_midi/manifest.json。",
                            "readSlots": ["narrative_spec"]
                          }
                        }
                      ]
                    },
                    {
                      "type": "step",
                      "id": "step-integrate",
                      "roleId": "slice-integrator",
                      "promptTemplate": "装配视听资产进 Godot 主场景并运行切片验证脚本。",
                      "writeSlot": "integration_report",
                      "verifier": { "command": "python tools/verify_slice.py --stage integration", "timeoutMs": 60000, "runOnlyOnVerdicts": [] }
                    },
                    {
                      "type": "step",
                      "id": "step-critic",
                      "roleId": "godot-critic",
                      "promptTemplate": "五维只读评审当前切片，输出 APPROVED / REVISE_LOGIC / REVISE_ART。",
                      "readSlots": ["arch_spec", "integration_report"]
                    },
                    {
                      "type": "branch",
                      "id": "branch-critic-rework",
                      "selector": { "type": "last_verdict", "stepId": "step-critic" },
                      "cases": {
                        "REVISE_LOGIC": {
                          "type": "step",
                          "id": "step-fix-logic",
                          "roleId": "gdscript-coder",
                          "promptTemplate": "按 revision_directive 定向修复 GDScript 玩法逻辑。",
                          "readSlots": ["revision_directive"]
                        },
                        "REVISE_ART": {
                          "type": "step",
                          "id": "step-fix-art",
                          "roleId": "ui-shader-artist",
                          "promptTemplate": "按 revision_directive 定向打磨 Shader 与视觉层次。",
                          "readSlots": ["revision_directive"]
                        }
                      }
                    }
                  ]
                }
              }
            ]
          },
          "guardrails": { "maxIterations": 10, "maxTotalSteps": 80 },
          "initialBlackboard": { "current_slice": "slice_01" }
        }
        """.trimIndent()
        val plan = PikAiJson.decodeFromString(LoopPlan.serializer(), json)
        val discovered = LoopRoleStore.discoverAll("/repo", "/agent", projectTrusted = true, fs = fs)
        val aiRoleIds = plan.roles.keys
        val draft = LoopStudioDraft.fromPlan(plan, discovered, fromProjectConfig = false, aiDraftRoleIds = aiRoleIds)
            .copy(dirty = true, lastAiDraftPrompt = "定制 godot 4 垂直切片循环开发蓝图")
        return draft to fs
    }

    private fun buildRuntimeSample(): Pair<LoopRunSnapshot, TrackViewSnapshot> {
        val rec1 = StepExecutionRecord(
            stepRunId = "sr-1",
            trackId = "track-art",
            nodePath = "root.steps[1].body.steps[1].branches[0].node",
            stepId = "step-art",
            roleId = "ui-shader-artist",
            iteration = 1,
            verdict = "REVISE_ART",
            summary = "初版投影着色器已完成，但边缘对比度在暗场偏低需加强",
            failed = false,
            verifierPassed = true,
            deltaTokens = 4_820L,
            startedAtMs = 1_000L,
            finishedAtMs = 19_000L,
        )
        val rec2 = StepExecutionRecord(
            stepRunId = "sr-2",
            trackId = "track-art",
            nodePath = "root.steps[1].body.steps[1].branches[0].node",
            stepId = "step-art",
            roleId = "ui-shader-artist",
            iteration = 2,
            verdict = "ART_READY",
            summary = "已补强雾效与景深高光，导出 ui_art/manifest.json 并通过检查",
            failed = false,
            verifierPassed = true,
            deltaTokens = 3_640L,
            startedAtMs = 20_000L,
            finishedAtMs = 36_000L,
        )
        val rec3 = StepExecutionRecord(
            stepRunId = "sr-3",
            trackId = "track-audio",
            nodePath = "root.steps[1].body.steps[1].branches[1].node",
            stepId = "step-audio",
            roleId = "audio-composer",
            iteration = 2,
            verdict = "AUDIO_READY",
            summary = "完成张力曲线交叉淡变，生成 audio_midi/manifest.json",
            failed = false,
            verifierPassed = true,
            deltaTokens = 2_910L,
            startedAtMs = 21_000L,
            finishedAtMs = 35_000L,
        )
        val snap = LoopRunSnapshot(
            runId = "run-0429",
            planId = "godot-vertical-slice-studio",
            planName = "Godot 4 垂直切片循环开发工作室",
            goal = "在 Godot 4 中迭代构建可运行的原创 2.5D 垂直切片",
            status = LoopRunStatus.RUNNING,
            totalSteps = 12,
            totalTokens = 48_320L,
            totalCostUsd = 0.24,
            tracks = linkedMapOf(
                "track-art" to TrackSnapshot(
                    trackId = "track-art",
                    label = "UI & Shaders",
                    status = TrackRunStatus.RUNNING,
                    activeRoleId = "ui-shader-artist",
                    activeStepId = "step-art",
                    iteration = 3,
                    completedSteps = 5,
                    worktreeBranch = "pik-godot-art",
                    lastVerdict = "ART_READY",
                    lastSummary = "调整主场景雾效分层与材质高光过渡",
                    totalTokens = 22_400L,
                ),
                "track-audio" to TrackSnapshot(
                    trackId = "track-audio",
                    label = "Adaptive Audio",
                    status = TrackRunStatus.WAITING,
                    activeRoleId = "audio-composer",
                    activeStepId = "step-audio",
                    iteration = 2,
                    completedSteps = 4,
                    worktreeBranch = "pik-godot-audio",
                    lastVerdict = "AUDIO_READY",
                    lastSummary = "等待主循环进入下一轮切片混音",
                    totalTokens = 14_210L,
                ),
                "main" to TrackSnapshot(
                    trackId = "main",
                    label = "Integrator",
                    status = TrackRunStatus.COMPLETED,
                    iteration = 2,
                    completedSteps = 3,
                    lastVerdict = "INTEGRATED",
                    lastSummary = "场景装配与 headless 校验全部通过",
                    totalTokens = 11_710L,
                ),
            ),
            blackboard = linkedMapOf(
                "arch_spec" to BlackboardEntry("arch_spec", "SceneTree v2: Main -> World25D + SignalBus + HUDlessOverlay", 2, "track-arch", "godot-architect", 1000L),
                "integration_report" to BlackboardEntry("integration_report", "headless check: 0 errors, 60.0 fps avg, shader compile ok", 3, "main", "slice-integrator", 2000L),
            ),
            recentSteps = listOf(rec1, rec2, rec3),
        )
        val trackView = TrackViewSnapshot(
            trackId = "track-art",
            activeStepId = "step-art",
            activeRoleId = "ui-shader-artist",
            activeIteration = 3,
            liveText = "正在微调 post_fog.gdshader 的边缘衰减参数，确保在暗场下前景轮廓清晰可读...\n更新 ui_art/manifest.json 并准备交由 slice-integrator 装配。",
            liveTools = listOf(
                TrackToolEntry("t1", "read", running = false, isError = false),
                TrackToolEntry("t2", "edit", running = false, isError = false),
                TrackToolEntry("t3", "bash", running = true, isError = false),
            ),
            expandedSteps = listOf(
                TrackCompletedStepView(
                    record = rec2,
                    tools = listOf(
                        TrackToolEntry("e1", "read", false, false),
                        TrackToolEntry("e2", "write", false, false),
                    ),
                    textTail = "已更新雾效 shader 与前景高光曲线，manifest 校验无误。",
                ),
            ),
            foldedSteps = listOf(rec1),
            droppedFoldedCount = 2,
            version = 7L,
        )
        return snap to trackView
    }

    // Mirrors InteractiveMode.showModalComponent EXACTLY so all directions share genuine modal chrome
    private fun wrapInPikModalBox(
        title: String,
        titleRight: String?,
        content: Component,
        modalWidth: Int,
        noColor: Boolean = false,
    ): List<String> {
        val pal = InteractiveTheme.current
        val bg = pal.bgModal
        val isMinimalOrNoColor = bg.isEmpty() || noColor
        val horizonTopFn: (Int, String?, String?) -> String = { w, tL, tR ->
            fun paintFrag(s: String): String = if (bg.isEmpty()) s else InteractiveTheme.applyBg(s, bg)
            val lPart = if (!tL.isNullOrBlank()) " $tL " else ""
            val rPart = if (!tR.isNullOrBlank()) " $tR " else ""
            val lW = visibleWidth(lPart)
            val rW = visibleWidth(rPart)
            val strength = if (pal.isGrisPalette) 0.65 else 0.55
            if (lW + rW + 4 <= w) {
                val mid = (w - 4 - lW - rW).coerceAtLeast(0)
                InteractiveTheme.featheredRule(2, pal.ruleAccentRgb, pal.ruleMidRgb, pal.ruleSoftRgb, peakRatio = 1.0, bgCode = bg, peakStrength = strength) +
                    paintFrag(lPart) +
                    InteractiveTheme.featheredRule(mid, pal.ruleSoftRgb, pal.ruleMidRgb, pal.ruleSoftRgb, peakRatio = 0.0, bgCode = bg, peakStrength = 0.45) +
                    paintFrag(rPart) +
                    InteractiveTheme.featheredRule(2, pal.ruleMidRgb, pal.ruleMidRgb, pal.ruleMidRgb, peakRatio = 0.0, bgCode = bg, peakStrength = 0.25)
            } else {
                InteractiveTheme.featheredRule(w, pal.ruleAccentRgb, pal.ruleMidRgb, pal.ruleSoftRgb, peakRatio = 0.5, bgCode = bg, peakStrength = strength)
            }
        }
        val horizonBottomFn: (Int) -> String = { w ->
            InteractiveTheme.featheredRule(w, pal.ruleSoftRgb, pal.ruleMidRgb, pal.ruleMidRgb, peakRatio = 0.5, bgCode = bg, peakStrength = 0.35)
        }
        val box = Box(
            paddingX = 2,
            paddingY = 0,
            bordered = true,
            borderStyle = if (isMinimalOrNoColor) BorderStyle.SQUARE else BorderStyle.HORIZON,
            borderColorFn = if (isMinimalOrNoColor) InteractiveTheme::borderSubtle else InteractiveTheme::borderFocus,
            bgFn = InteractiveTheme::modalBg,
            title = InteractiveTheme.accentBold(title),
            titleRight = titleRight,
            topBorderFn = if (isMinimalOrNoColor) null else horizonTopFn,
            bottomBorderFn = if (isMinimalOrNoColor) null else horizonBottomFn,
        ).apply { addChild(content) }
        return box.render(modalWidth)
    }

    private fun spread(left: String, right: String, width: Int): String {
        val lw = visibleWidth(left)
        val rw = visibleWidth(right)
        if (lw + rw + 1 <= width) {
            return left + " ".repeat(width - lw - rw) + right
        }
        val leftBudget = (width - rw - 1).coerceAtLeast(4)
        val fittedLeft = truncateToWidth(left, leftBudget, ellipsis = "…")
        val gap = (width - visibleWidth(fittedLeft) - rw).coerceAtLeast(1)
        return truncateToWidth(fittedLeft + " ".repeat(gap) + right, width, ellipsis = "…")
    }

    private fun modalRule(width: Int, accentPeak: Boolean = false): String {
        val pal = InteractiveTheme.current
        return InteractiveTheme.featheredRule(
            width = width,
            peakRgb = if (accentPeak) pal.ruleAccentRgb else pal.ruleSoftRgb,
            edgeRgb = pal.ruleEdgeRgb,
            midRgb = pal.ruleMidRgb,
            peakRatio = if (accentPeak) 0.12 else 0.5,
            bgCode = pal.bgModal,
            peakStrength = if (accentPeak) 0.62 else 0.40,
        )
    }

    private fun cleanStopText(stop: StopCondition): String = when (stop) {
        StopCondition.Never -> "不自动停止"
        is StopCondition.VerdictEquals -> "达成 ${stop.verdict} 停止"
        is StopCondition.VerdictIn -> "达成 ${stop.verdicts.joinToString(" / ")} 停止"
        is StopCondition.BlackboardEquals -> "${stop.key} = ${stop.expected} 时停止"
        is StopCondition.CommandExitZero -> "命令通过时停止"
        is StopCondition.AllOf -> "满足全部 ${stop.conditions.size} 条件停止"
        is StopCondition.AnyOf -> "满足任一条件停止"
        is StopCondition.Not -> "条件反转停止"
    }

    private fun cleanWsText(ws: WorkspaceBinding?): String? = when (ws) {
        null, WorkspaceBinding.SharedCwd -> null
        WorkspaceBinding.ReadOnlyCwd -> "只读"
        is WorkspaceBinding.GitWorktree -> "独立分支"
        is WorkspaceBinding.FollowTrack -> "跟随 ${ws.targetTrackId}"
        is WorkspaceBinding.CustomCwd -> if (ws.readOnly) "外部只读" else "外部目录"
    }

    private fun shortPrompt(raw: String): String =
        raw.replace("\r", "").replace("\n", " ").trim().trimEnd('。', '.')

    private fun shortVerifier(cmd: String): String {
        val file = cmd.split(' ').firstOrNull { '.' in it || '/' in it }
        return file?.substringAfterLast('/') ?: cmd.take(18)
    }

    // =========================================================================
    // DIRECTION A: 静谧排版工作台 (Editorial Typographic · Dual-Pane Refined)
    // =========================================================================
    private inner class DirectionALoopStudio(
        private val draft: LoopStudioDraft,
        private val validation: LoopValidationResult,
        private val viewportHeight: Int,
        private val focused: StudioFocus = StudioFocus.STEPS,
        private val selectedRoleId: String = "gdscript-coder",
        private val selectedAstPath: AstPath = AstPath(listOf(AstSegment.SequenceChild(1), AstSegment.RepeatBody, AstSegment.SequenceChild(0))),
    ) : Component {
        private val flatRows = draft.flattenAst(validation)

        override fun render(width: Int): List<String> {
            val safeW = width.coerceAtLeast(36)
            return if (safeW < 88) renderNarrow(safeW) else renderWide(safeW)
        }

        private fun renderWide(width: Int): List<String> {
            val out = ArrayList<String>(30)
            val aiFocused = focused == StudioFocus.AI_DRAFT
            val aiEdge = if (aiFocused) InteractiveTheme.accentBold("▏ ") else InteractiveTheme.accentSoft("▏ ")
            val aiLabel = if (aiFocused) InteractiveTheme.accentBold("AI 起草  ") else InteractiveTheme.secondary("AI 起草  ")
            val promptVal = draft.lastAiDraftPrompt.orEmpty().ifBlank { "输入一句话定制完整角色与蓝图..." }
            val promptStyled = if (draft.lastAiDraftPrompt.isNullOrBlank()) InteractiveTheme.muted(promptVal) else InteractiveTheme.primary(promptVal)
            val aiHint = InteractiveTheme.muted(if (aiFocused) "Enter 生成  Ctrl+E 展开" else "Alt+G 聚焦")
            val aiRow = spread(aiEdge + aiLabel + promptStyled, aiHint, width)
            out += InteractiveTheme.fillSurface(
                aiRow,
                width,
                if (aiFocused) InteractiveTheme.current.bgSelected else InteractiveTheme.current.bgSurface1,
            )
            out += modalRule(width, accentPeak = true)

            val leftW = ((width * 36) / 100).coerceIn(28, 44)
            val rightW = (width - leftW - 3).coerceAtLeast(36)
            val middleRows = (viewportHeight - 9).coerceIn(11, 20)

            val leftLines = buildRolesPaneA(leftW, middleRows)
            val rightLines = buildStepsPaneA(rightW, middleRows)
            val sep = " " + InteractiveTheme.borderSubtle("│") + " "
            for (i in 0 until maxOf(leftLines.size, rightLines.size)) {
                val l = truncateToWidth(leftLines.getOrElse(i) { "" }, leftW, ellipsis = "…", pad = true)
                val r = truncateToWidth(rightLines.getOrElse(i) { "" }, rightW, ellipsis = "…", pad = true)
                out += l + sep + r
            }

            out += modalRule(width)
            val goalLine = InteractiveTheme.secondary("  目标  ") + InteractiveTheme.primary(draft.goal)
            out += truncateToWidth(goalLine, width, ellipsis = "…")

            val statusLeft = if (validation.isValid) {
                InteractiveTheme.success("  就绪") +
                    InteractiveTheme.muted("  ${draft.usedRoleIds().size} 角色 · ${draft.stepCount()} 步骤 · ${draft.unsavedAiDraftRoles().size} AI 待保存")
            } else {
                InteractiveTheme.error("  阻断") +
                    InteractiveTheme.error("  ${validation.errors.first().message}")
            }
            val hintsRight = InteractiveTheme.muted("E 编辑  R 换角色  P 并行  B 路由  W 存AI  Ctrl+Enter 启动")
            out += spread(statusLeft, hintsRight, width)
            return out
        }

        private fun buildRolesPaneA(width: Int, totalRows: Int): List<String> {
            val out = ArrayList<String>(totalRows)
            val isPaneFocused = focused == StudioFocus.ROLES
            val usedIds = draft.usedRoleIds()
            val roles = draft.orderedRolesForDisplay()
            val aiCount = draft.unsavedAiDraftRoles().size

            val hdrLeft = if (isPaneFocused) InteractiveTheme.accentBold("  角色") else InteractiveTheme.secondary("  角色")
            val hdrRight = InteractiveTheme.muted("${usedIds.size}/${roles.size}") +
                if (aiCount > 0) InteractiveTheme.accentSoft(" · $aiCount AI") else ""
            out += spread(hdrLeft, hdrRight, width)

            val filterLine = InteractiveTheme.muted("  / 筛选角色...")
            out += InteractiveTheme.fillSurface(filterLine, width, InteractiveTheme.current.bgSurface1)

            val inspectorRows = 4
            val listRows = (totalRows - 2 - inspectorRows).coerceAtLeast(4)
            val displayEntries = ArrayList<RoleEntry?>(roles.size + 1)
            var dividerInserted = false
            for (r in roles) {
                if (r.spec.id !in usedIds && !dividerInserted && displayEntries.isNotEmpty()) {
                    displayEntries += null
                    dividerInserted = true
                }
                displayEntries += r
            }
            for (i in 0 until listRows) {
                val item = displayEntries.getOrNull(i)
                if (item == null) {
                    out += if (i < displayEntries.size) InteractiveTheme.muted("  其他可用角色") else ""
                    continue
                }
                val isSel = item.spec.id == selectedRoleId
                val isUsed = item.spec.id in usedIds
                val lead = when {
                    isSel && isPaneFocused -> InteractiveTheme.accentBold("▏ ")
                    isSel -> InteractiveTheme.accentSoft("▏ ")
                    else -> "  "
                }
                val nameStyled = when {
                    isSel -> AnsiColors.bold(InteractiveTheme.primary(item.spec.id))
                    isUsed -> InteractiveTheme.primary(item.spec.id)
                    else -> InteractiveTheme.muted(item.spec.id)
                }
                val tags = buildList {
                    if (item.spec.readOnly) add(InteractiveTheme.toolBadge("只读"))
                    if (item.source == RoleSource.AI_DRAFT) add(InteractiveTheme.accentSoft("AI"))
                }.joinToString(InteractiveTheme.muted(" · "))
                val line = if (tags.isNotEmpty()) spread(lead + nameStyled, "$tags ", width) else truncateToWidth(lead + nameStyled, width)
                out += if (isSel) {
                    InteractiveTheme.fillSurface(
                        line,
                        width,
                        if (isPaneFocused) InteractiveTheme.current.bgSelected else InteractiveTheme.current.bgSurface1,
                    )
                } else {
                    line
                }
            }

            out += modalRule(width)
            val active = draft.roles[selectedRoleId] ?: roles.first()
            val s = active.spec
            val model = s.modelSpec ?: "默认模型"
            val think = s.thinkingLevel?.name?.lowercase() ?: "default"
            out += truncateToWidth(
                "  " + AnsiColors.bold(InteractiveTheme.primary(s.id)) + InteractiveTheme.muted("  $model · $think"),
                width,
                ellipsis = "…",
            )
            val permText = if (s.readOnly) InteractiveTheme.toolBadge("只读") else InteractiveTheme.success("读写")
            val toolsStr = when {
                s.noTools -> "无工具"
                s.toolNames != null -> s.toolNames.joinToString(", ")
                s.readOnly -> "read, grep, find, ls"
                else -> "全部工作区工具"
            }
            out += truncateToWidth("  $permText  " + InteractiveTheme.muted(toolsStr), width, ellipsis = "…")
            val desc = s.description.ifBlank { shortPrompt(s.systemPrompt.orEmpty()) }
            out += truncateToWidth("  " + InteractiveTheme.secondary(desc), width, ellipsis = "…")
            return out
        }

        private fun buildStepsPaneA(width: Int, totalRows: Int): List<String> {
            val out = ArrayList<String>(totalRows)
            val isPaneFocused = focused == StudioFocus.STEPS
            val hdrLeft = if (isPaneFocused) InteractiveTheme.accentBold("  流程") else InteractiveTheme.secondary("  流程")
            val hdrRight = InteractiveTheme.muted("${draft.planName} · ${draft.stepCount()} 步")
            out += spread(hdrLeft, hdrRight, width)

            val inspectorRows = 4
            val listRows = (totalRows - 1 - inspectorRows).coerceAtLeast(4)

            val visibleRows = flatRows.filterNot { it.path == AstPath.ROOT && it.node is LoopNode.Sequence }
            for (i in 0 until listRows) {
                val row = visibleRows.getOrNull(i)
                if (row == null) {
                    out += ""
                    continue
                }
                val isSel = row.path == selectedAstPath
                val lead = when {
                    isSel && isPaneFocused -> InteractiveTheme.accentBold("▏ ")
                    isSel -> InteractiveTheme.accentSoft("▏ ")
                    else -> "  "
                }
                val depth = (row.depth - 1).coerceAtLeast(0).coerceAtMost(4)
                val indent = "  ".repeat(depth)
                val (mainText, rightBadge) = formatCleanAstRowA(row)
                val line = if (rightBadge.isNotEmpty()) {
                    spread(lead + indent + mainText, " $rightBadge ", width)
                } else {
                    truncateToWidth(lead + indent + mainText, width, ellipsis = "…")
                }
                out += if (isSel) {
                    InteractiveTheme.fillSurface(
                        line,
                        width,
                        if (isPaneFocused) InteractiveTheme.current.bgSelected else InteractiveTheme.current.bgSurface1,
                    )
                } else {
                    line
                }
            }

            out += modalRule(width)
            val selRow = flatRows.firstOrNull { it.path == selectedAstPath }
            if (selRow != null) {
                val n = selRow.node
                if (n is LoopNode.Step) {
                    val slots = buildList {
                        if (n.readSlots.isNotEmpty()) add("读 ${n.readSlots.joinToString(", ")}")
                        n.writeSlot?.let { add("写 $it") }
                    }.joinToString(" · ")
                    out += truncateToWidth(
                        "  " + AnsiColors.bold(InteractiveTheme.primary(n.roleId)) +
                            InteractiveTheme.muted("  ${n.id}"),
                        width,
                        ellipsis = "…",
                    )
                    out += truncateToWidth(
                        "  " + InteractiveTheme.muted(slots.ifEmpty { "无黑板依赖" }),
                        width,
                        ellipsis = "…",
                    )
                    out += truncateToWidth(
                        "  " + InteractiveTheme.secondary(shortPrompt(n.promptTemplate)),
                        width,
                        ellipsis = "…",
                    )
                } else {
                    out += truncateToWidth("  " + InteractiveTheme.primary(n.id), width, ellipsis = "…")
                    out += InteractiveTheme.muted("  按 E 编辑节点配置")
                    out += ""
                }
            } else {
                out += ""; out += ""; out += ""
            }
            return out
        }

        private fun formatCleanAstRowA(row: FlatAstRow): Pair<String, String> {
            val isChildOfMasterRoot = row.path.segments.size == 1
            val cleanPrefix = when {
                row.path.segments.lastOrNull() is AstSegment.SequenceChild && !isChildOfMasterRoot -> {
                    val idx = (row.path.segments.last() as AstSegment.SequenceChild).index + 1
                    InteractiveTheme.muted(idx.toString().padStart(2, '0') + "  ")
                }
                row.path.segments.lastOrNull() is AstSegment.ParallelBranchNode -> {
                    val tr = row.prefixLabel.removePrefix("∥ ").removeSuffix(": ").trim()
                    InteractiveTheme.accentSoft(tr.padEnd(14)) + " "
                }
                row.path.segments.lastOrNull() is AstSegment.BranchCase -> {
                    val v = (row.path.segments.last() as AstSegment.BranchCase).verdict
                    InteractiveTheme.warning("若 $v".padEnd(15)) + " "
                }
                row.path.segments.lastOrNull() is AstSegment.BranchOtherwise -> {
                    InteractiveTheme.muted("否则".padEnd(15)) + " "
                }
                else -> ""
            }
            val wsText = row.workspaceTag?.let { tag ->
                when (tag) {
                    "worktree" -> InteractiveTheme.accentSoft("独立分支")
                    "RO" -> InteractiveTheme.toolBadge("只读")
                    else -> InteractiveTheme.muted(tag)
                }
            }.orEmpty()

            return when (val n = row.node) {
                is LoopNode.Repeat -> {
                    val maxIt = n.guardrails?.maxIterations ?: draft.guardrails.maxIterations
                    val text = cleanPrefix + InteractiveTheme.accentBold("循环") +
                        InteractiveTheme.muted("  最多 $maxIt 轮 · ${cleanStopText(n.stopWhen)}")
                    text to wsText
                }
                is LoopNode.Sequence -> {
                    val text = InteractiveTheme.muted("顺序组  ${n.steps.size} 步")
                    text to wsText
                }
                is LoopNode.Parallel -> {
                    val wsDesc = if (n.workspacePolicy == ParallelWorkspacePolicy.GIT_WORKTREE_PER_TRACK) "独立工作区" else "共享只读"
                    val text = cleanPrefix + InteractiveTheme.accentBold("并行") +
                        InteractiveTheme.muted("  ${n.branches.size} 条轨道 · $wsDesc")
                    text to wsText
                }
                is LoopNode.Branch -> {
                    val selDesc = when (val s = n.selector) {
                        is BranchSelector.LastVerdict -> "按 ${s.stepId ?: "上一步"} 评审结果分流"
                        is BranchSelector.BlackboardKey -> "按黑板 ${s.key} 分流"
                        is BranchSelector.LastVerifierPassed -> "按验证结果分流"
                    }
                    val text = cleanPrefix + InteractiveTheme.warning("路由") + InteractiveTheme.muted("  $selDesc")
                    text to wsText
                }
                is LoopNode.Step -> {
                    val rolePart = if (row.roleMissing) {
                        InteractiveTheme.error("${n.roleId} 缺失")
                    } else {
                        InteractiveTheme.primary(n.roleId)
                    }
                    val summary = shortPrompt(n.promptTemplate)
                    val right = buildList {
                        n.verifier?.command?.let { add(InteractiveTheme.success("校验 ${shortVerifier(it)}")) }
                        if (wsText.isNotEmpty()) add(wsText)
                        else if (row.roleReadOnly == true) add(InteractiveTheme.toolBadge("只读"))
                    }.joinToString(InteractiveTheme.muted(" · "))
                    (cleanPrefix + rolePart + "  " + InteractiveTheme.secondary(summary)) to right
                }
            }
        }

        private fun renderNarrow(width: Int): List<String> {
            val out = ArrayList<String>(22)
            val tabs = InteractiveTheme.muted("  角色   ") +
                InteractiveTheme.accentBold("▏ 流程   ") +
                InteractiveTheme.muted("目标与运行")
            out += spread(tabs, InteractiveTheme.accentSoft("Alt+G AI起草"), width)
            out += modalRule(width, accentPeak = true)

            val bodyRows = (viewportHeight - 7).coerceIn(10, 16)
            out.addAll(buildStepsPaneA(width, bodyRows).drop(1)) // already have top tab

            out += modalRule(width)
            val footer = spread(
                InteractiveTheme.success("  就绪") + InteractiveTheme.muted("  ${draft.stepCount()} 步"),
                InteractiveTheme.muted("Tab 切页  E 编辑  Ctrl+Enter 启动"),
                width,
            )
            out += footer
            return out
        }
    }

    // =========================================================================
    // DIRECTION B: 全宽单栏画布 + 按需角色抽屉 (Single-Canvas Stage)
    // =========================================================================
    private inner class DirectionBLoopStudio(
        private val draft: LoopStudioDraft,
        private val validation: LoopValidationResult,
        private val viewportHeight: Int,
        private val selectedAstPath: AstPath = AstPath(listOf(AstSegment.SequenceChild(1), AstSegment.RepeatBody, AstSegment.SequenceChild(0))),
    ) : Component {
        private val flatRows = draft.flattenAst(validation)

        override fun render(width: Int): List<String> {
            val safeW = width.coerceAtLeast(36)
            val out = ArrayList<String>(30)
            val aiCount = draft.unsavedAiDraftRoles().size

            // Top quiet view tabs — NO vertical split, full 100% width for the blueprint!
            val navLeft = if (safeW < 88) {
                "  " + InteractiveTheme.accentBold("▏ 流程画布") + "   " +
                    InteractiveTheme.muted("角色库(${draft.usedRoleIds().size})") + "   " +
                    InteractiveTheme.muted("目标")
            } else {
                "  " +
                    InteractiveTheme.accentBold("▏ 流程画布") +
                    "     " +
                    InteractiveTheme.muted("角色库 (${draft.usedRoleIds().size}/${draft.roles.size}") +
                    (if (aiCount > 0) InteractiveTheme.accentSoft(" · $aiCount AI") else "") +
                    InteractiveTheme.muted(")") +
                    "     " +
                    InteractiveTheme.muted("目标与护栏")
            }
            val navRight = InteractiveTheme.muted(if (safeW < 88) "Alt+G AI起草" else "Tab 切换视图  ·  Alt+G AI 起草")
            out += spread(navLeft, navRight, safeW)

            // Compact quiet AI draft bar
            val aiPrompt = draft.lastAiDraftPrompt.orEmpty()
            val aiLine = spread(
                InteractiveTheme.secondary("  AI 需求  ") + InteractiveTheme.primary(aiPrompt),
                InteractiveTheme.muted("Enter 重新起草"),
                safeW,
            )
            out += InteractiveTheme.fillSurface(aiLine, safeW, InteractiveTheme.current.bgSurface1)
            out += modalRule(safeW, accentPeak = true)

            val listBudget = (viewportHeight - 9).coerceIn(10, 20)
            val canvasLines = buildFullWidthCanvas(safeW, listBudget)
            out.addAll(canvasLines)

            // Single-line subtle context line for selected step
            out += modalRule(safeW)
            val sel = flatRows.firstOrNull { it.path == selectedAstPath }?.node as? LoopNode.Step
            if (sel != null) {
                val slots = if (sel.readSlots.isNotEmpty()) "读取 ${sel.readSlots.joinToString(", ")}" else "无黑板依赖"
                val roleSpec = draft.roles[sel.roleId]?.spec
                val modelInfo = "${roleSpec?.modelSpec ?: "默认模型"} · ${roleSpec?.thinkingLevel?.name?.lowercase() ?: "default"}"
                out += spread(
                    "  " + InteractiveTheme.secondary("当前步骤 ") + AnsiColors.bold(InteractiveTheme.primary(sel.id)) +
                        InteractiveTheme.muted("  ·  $slots"),
                    InteractiveTheme.muted("角色模型 $modelInfo"),
                    safeW,
                )
            }

            // Goal + Action bar
            val goalClip = truncateToWidth("  " + InteractiveTheme.muted("目标  ") + InteractiveTheme.secondary(draft.goal), safeW, ellipsis = "…")
            out += goalClip
            val statusLeft = if (validation.isValid) {
                InteractiveTheme.success("  就绪") + InteractiveTheme.muted("  已校验 ${draft.usedRoleIds().size} 角色 · ${draft.stepCount()} 步")
            } else {
                InteractiveTheme.error("  阻断  ${validation.errors.first().message}")
            }
            val rightActions = InteractiveTheme.muted(
                if (safeW < 88) "Tab 角色库  E 编辑  Ctrl+Enter 启动"
                else "Tab 角色库  E 编辑  R 换角色  P 并行  B 路由  W 存AI  Ctrl+Enter 启动",
            )
            out += spread(statusLeft, rightActions, safeW)
            return out
        }

        private fun buildFullWidthCanvas(width: Int, maxRows: Int): List<String> {
            val lines = ArrayList<String>(maxRows)
            val displayNodes = flatRows.filterNot { it.node is LoopNode.Sequence }
            val roleColW = if (width >= 96) 20 else 16

            for (row in displayNodes) {
                if (lines.size >= maxRows) break
                val n = row.node
                if (lines.isNotEmpty() && (n is LoopNode.Repeat || (n is LoopNode.Parallel && row.depth <= 1)) && lines.size + 2 < maxRows) {
                    lines += ""
                }
                val isSel = row.path == selectedAstPath
                val lead = if (isSel) InteractiveTheme.accentBold("▏ ") else "  "
                val indentLevel = when {
                    row.depth <= 1 -> 0
                    row.depth == 2 -> 0
                    row.depth == 3 -> 1
                    else -> 2
                }
                val indent = "   ".repeat(indentLevel)
                val seqIdx = (row.path.segments.lastOrNull() as? AstSegment.SequenceChild)?.index?.plus(1)
                val seqPrefix = if (seqIdx != null && row.path.segments.size > 1) {
                    InteractiveTheme.muted(seqIdx.toString().padStart(2, '0') + "  ")
                } else {
                    ""
                }

                val renderedLine = when (n) {
                    is LoopNode.Repeat -> {
                        val maxIt = n.guardrails?.maxIterations ?: draft.guardrails.maxIterations
                        val title = InteractiveTheme.accentBold("循环阶段") +
                            InteractiveTheme.muted("  最多 $maxIt 轮 · ${cleanStopText(n.stopWhen)}")
                        truncateToWidth(lead + indent + title, width, ellipsis = "…")
                    }
                    is LoopNode.Parallel -> {
                        val wsLabel = if (n.workspacePolicy == ParallelWorkspacePolicy.GIT_WORKTREE_PER_TRACK) "独立工作区隔离 · 全部完成汇合" else "只读并行探索 · 全部完成汇合"
                        val title = seqPrefix + InteractiveTheme.accentBold("并行阶段") +
                            InteractiveTheme.muted("  ${n.branches.size} 条轨道 · $wsLabel")
                        truncateToWidth(lead + indent + title, width, ellipsis = "…")
                    }
                    is LoopNode.Branch -> {
                        val selDesc = when (val s = n.selector) {
                            is BranchSelector.LastVerdict -> "按 ${s.stepId ?: "上一步"} 评审结果条件分流"
                            is BranchSelector.BlackboardKey -> "按黑板 ${s.key} 条件分流"
                            is BranchSelector.LastVerifierPassed -> "按验证结果条件分流"
                        }
                        val title = seqPrefix + InteractiveTheme.warning("条件分流") + InteractiveTheme.muted("  $selDesc")
                        truncateToWidth(lead + indent + title, width, ellipsis = "…")
                    }
                    is LoopNode.Step -> {
                        val tagCol = when (val lastSeg = row.path.segments.lastOrNull()) {
                            is AstSegment.ParallelBranchNode -> {
                                val tr = row.prefixLabel.removePrefix("∥ ").removeSuffix(": ").trim()
                                InteractiveTheme.accentSoft(tr.padEnd(14))
                            }
                            is AstSegment.BranchCase -> InteractiveTheme.warning(lastSeg.verdict.padEnd(14))
                            is AstSegment.BranchOtherwise -> InteractiveTheme.muted("otherwise".padEnd(14))
                            else -> seqPrefix.ifEmpty { InteractiveTheme.muted("    ") }
                        }
                        val roleText = padRightVisible(
                            if (isSel) AnsiColors.bold(InteractiveTheme.primary(n.roleId)) else InteractiveTheme.primary(n.roleId),
                            roleColW,
                        )
                        val descText = InteractiveTheme.secondary(shortPrompt(n.promptTemplate))
                        val metaBadge = buildList {
                            n.verifier?.command?.let { add(InteractiveTheme.success("校验 ${shortVerifier(it)}")) }
                            n.writeSlot?.let { if (width >= 100 && n.verifier == null) add(InteractiveTheme.muted("写入 $it")) }
                            when (row.workspaceTag) {
                                "worktree" -> add(InteractiveTheme.accentSoft("独立分支"))
                                "RO" -> add(InteractiveTheme.toolBadge("只读"))
                                else -> if (row.roleReadOnly == true) add(InteractiveTheme.toolBadge("只读"))
                            }
                        }.joinToString(InteractiveTheme.muted(" · "))
                        val leftComposite = "$lead$indent$tagCol $roleText $descText"
                        if (metaBadge.isNotEmpty()) spread(leftComposite, " $metaBadge ", width)
                        else truncateToWidth(leftComposite, width, ellipsis = "…")
                    }
                    is LoopNode.Sequence -> ""
                }
                lines += if (isSel) {
                    InteractiveTheme.fillSurface(renderedLine, width, InteractiveTheme.current.bgSelected)
                } else {
                    renderedLine
                }
            }
            while (lines.size < maxRows) lines += ""
            return lines
        }
    }

    // =========================================================================
    // DIRECTION C: 空间故事板 (Swimlane Storyboard · Side-by-Side Parallel Cards)
    // =========================================================================
    private inner class DirectionCLoopStudio(
        private val draft: LoopStudioDraft,
        private val validation: LoopValidationResult,
        private val viewportHeight: Int,
        private val selectedStepId: String = "step-gdscript",
    ) : Component {
        override fun render(width: Int): List<String> {
            val safeW = width.coerceAtLeast(36)
            val out = ArrayList<String>(30)

            // 1. Compact AI draft header + horizontal mapped Role Roster ribbon (no vertical split!)
            val aiLine = spread(
                InteractiveTheme.accentSoft("▏ ") + InteractiveTheme.secondary("AI 起草  ") + InteractiveTheme.primary(draft.lastAiDraftPrompt.orEmpty()),
                InteractiveTheme.muted("Alt+G 聚焦  Enter 生成"),
                safeW,
            )
            out += InteractiveTheme.fillSurface(aiLine, safeW, InteractiveTheme.current.bgSurface1)

            val usedRoles = draft.usedRoleIds().toList()
            val showCount = if (safeW >= 96) 4 else 2
            val shown = usedRoles.take(showCount)
            val rest = (usedRoles.size - shown.size).coerceAtLeast(0)
            val roleRibbon = buildString {
                append(InteractiveTheme.muted("  已映射角色  "))
                shown.forEachIndexed { idx, rid ->
                    if (idx > 0) append(InteractiveTheme.muted(" · "))
                    val isRO = draft.roles[rid]?.spec?.readOnly == true
                    append(if (isRO) InteractiveTheme.toolBadge(rid) else InteractiveTheme.primary(rid))
                }
                if (rest > 0) append(InteractiveTheme.muted("  +$rest 个"))
            }
            out += spread(roleRibbon, InteractiveTheme.accentSoft("${draft.unsavedAiDraftRoles().size} AI  R 管理角色"), safeW)
            out += modalRule(safeW, accentPeak = true)

            // 2. Storyboard Spatial Body
            val bodyBudget = (viewportHeight - 9).coerceIn(10, 20)
            val story = ArrayList<String>(bodyBudget)
            val isWide = safeW >= 88

            val masterSeq = draft.root as LoopNode.Sequence
            val phase0 = masterSeq.steps[0] as LoopNode.Parallel
            val mainLoop = masterSeq.steps[1] as LoopNode.Repeat
            val loopSeq = mainLoop.body as LoopNode.Sequence

            // Phase 0: Parallel Concept Fork — rendered side-by-side on wide!
            story += truncateToWidth(
                "  " + InteractiveTheme.secondary("阶段 1  并行探索") + InteractiveTheme.muted("  只读 · 全部完成后进入主循环"),
                safeW,
            )
            if (isWide) {
                story.addAll(renderParallelTwinCards(phase0, safeW, indent = "  ", rail = ""))
            } else {
                for (b in phase0.branches) {
                    val st = b.node as LoopNode.Step
                    story += spread("    " + InteractiveTheme.primary(st.roleId) + "  " + InteractiveTheme.secondary(shortPrompt(st.promptTemplate)), InteractiveTheme.toolBadge("只读"), safeW)
                }
            }

            if (story.size + 1 < bodyBudget) story += ""

            // Phase 2: Main Repeat Loop with continuous left accent rail `▏`!
            val maxIt = mainLoop.guardrails?.maxIterations ?: draft.guardrails.maxIterations
            story += truncateToWidth(
                "  " + InteractiveTheme.accentBold("阶段 2  迭代循环") +
                    InteractiveTheme.muted("  最多 $maxIt 轮 · ${cleanStopText(mainLoop.stopWhen)}"),
                safeW,
            )
            val rail = "  " + InteractiveTheme.accentSoft("▏ ")
            var stepNo = 0
            for (node in loopSeq.steps) {
                if (story.size >= bodyBudget) break
                when (node) {
                    is LoopNode.Step -> {
                        stepNo++
                        val isSel = node.id == selectedStepId
                        val num = InteractiveTheme.muted(stepNo.toString().padStart(2, '0') + "  ")
                        val roleStr = padRightVisible(
                            if (isSel) AnsiColors.bold(InteractiveTheme.primary(node.roleId)) else InteractiveTheme.primary(node.roleId),
                            if (isWide) 19 else 15,
                        )
                        val descStr = InteractiveTheme.secondary(shortPrompt(node.promptTemplate))
                        val badge = buildList {
                            node.verifier?.command?.let { add(InteractiveTheme.success("校验 ${shortVerifier(it)}")) }
                            if (draft.roles[node.roleId]?.spec?.readOnly == true) add(InteractiveTheme.toolBadge("只读"))
                        }.joinToString(InteractiveTheme.muted(" · "))
                        val prefixRail = if (isSel) "  " + InteractiveTheme.accentBold("▏ ") else rail
                        val rawLine = if (badge.isNotEmpty()) {
                            spread(prefixRail + num + roleStr + " " + descStr, "$badge ", safeW)
                        } else {
                            truncateToWidth(prefixRail + num + roleStr + " " + descStr, safeW, ellipsis = "…")
                        }
                        story += if (isSel) {
                            InteractiveTheme.fillSurface(rawLine, safeW, InteractiveTheme.current.bgSelected)
                        } else {
                            rawLine
                        }
                    }
                    is LoopNode.Parallel -> {
                        stepNo++
                        val num = InteractiveTheme.muted(stepNo.toString().padStart(2, '0') + "  ")
                        story += truncateToWidth(
                            rail + num + InteractiveTheme.accentBold("并行双轨") + InteractiveTheme.muted("  各自独立 git worktree 隔离开发"),
                            safeW,
                        )
                        if (isWide) {
                            story.addAll(renderParallelTwinCards(node, safeW, indent = "    ", rail = rail))
                        } else {
                            for (b in node.branches) {
                                val st = b.node as LoopNode.Step
                                story += spread(rail + "    " + InteractiveTheme.primary(st.roleId) + "  " + InteractiveTheme.secondary(shortPrompt(st.promptTemplate)), InteractiveTheme.accentSoft("独立分支"), safeW)
                            }
                        }
                    }
                    is LoopNode.Branch -> {
                        story += truncateToWidth(
                            rail + "    " + InteractiveTheme.warning("按评审结果分流"),
                            safeW,
                        )
                        for ((verdict, target) in node.cases) {
                            if (story.size >= bodyBudget) break
                            val st = target as? LoopNode.Step
                            val rText = st?.let {
                                InteractiveTheme.primary(it.roleId) + "  " + InteractiveTheme.secondary(shortPrompt(it.promptTemplate))
                            } ?: InteractiveTheme.primary(target.id)
                            story += truncateToWidth(
                                rail + "      " + InteractiveTheme.warning(verdict.padEnd(14)) + " " + rText,
                                safeW,
                                ellipsis = "…",
                            )
                        }
                    }
                    else -> Unit
                }
            }
            while (story.size < bodyBudget) story += ""
            out.addAll(story.take(bodyBudget))

            out += modalRule(safeW)
            out += truncateToWidth("  " + InteractiveTheme.muted("目标  ") + InteractiveTheme.secondary(draft.goal), safeW, ellipsis = "…")
            val leftStatus = InteractiveTheme.success("  就绪") +
                InteractiveTheme.muted("  ${draft.usedRoleIds().size} 角色 · ${draft.stepCount()} 步骤 · 可直接启动")
            val rightHint = InteractiveTheme.muted(
                if (isWide) "R 角色库  E 编辑节点  W 保存AI角色  Ctrl+S 保存  Ctrl+Enter 启动"
                else "R 角色  E 编辑  Ctrl+Enter 启动",
            )
            out += spread(leftStatus, rightHint, safeW)
            return out
        }

        private fun renderParallelTwinCards(parallel: LoopNode.Parallel, totalWidth: Int, indent: String, rail: String): List<String> {
            val prefixW = visibleWidth(rail) + visibleWidth(indent)
            val avail = (totalWidth - prefixW - 2).coerceAtLeast(36)
            val gap = 2
            val colW = (avail - gap) / 2
            val leftBr = parallel.branches.getOrNull(0) ?: return emptyList()
            val rightBr = parallel.branches.getOrNull(1)
            val lStep = leftBr.node as LoopNode.Step
            val rStep = rightBr?.node as? LoopNode.Step

            fun cardLines(br: ParallelBranch, st: LoopNode.Step, w: Int): List<String> {
                val ws = cleanWsText(br.workspace)
                val wsTag = when (ws) {
                    "独立分支" -> InteractiveTheme.accentSoft("独立分支")
                    "只读" -> InteractiveTheme.toolBadge("只读")
                    null -> ""
                    else -> InteractiveTheme.muted(ws)
                }
                val l1 = spread(
                    InteractiveTheme.accentSoft("▏ ") + AnsiColors.bold(InteractiveTheme.primary(st.roleId)) +
                        InteractiveTheme.muted("  ${br.label.ifBlank { br.trackId }}"),
                    if (wsTag.isNotEmpty()) " $wsTag " else "",
                    w - 1,
                )
                val l2 = truncateToWidth(
                    InteractiveTheme.accentSoft("▏ ") + InteractiveTheme.secondary(shortPrompt(st.promptTemplate)),
                    w - 2,
                    ellipsis = "…",
                )
                return listOf(
                    InteractiveTheme.fillSurface(" $l1", w, InteractiveTheme.current.bgSurface1),
                    InteractiveTheme.fillSurface(" $l2", w, InteractiveTheme.current.bgSurface1),
                )
            }

            val leftCard = cardLines(leftBr, lStep, colW)
            val rightCard = if (rightBr != null && rStep != null) cardLines(rightBr, rStep, colW) else listOf("", "")
            return leftCard.indices.map { i ->
                rail + indent + leftCard[i] + " ".repeat(gap) + rightCard[i]
            }
        }
    }

    // =========================================================================
    // CLEAN RUNTIME LOOP VIEWPORT (LaneBar + Overview + Track)
    // =========================================================================
    private fun renderCleanRuntimeSample(snap: LoopRunSnapshot, trackView: TrackViewSnapshot, width: Int): List<String> {
        val out = ArrayList<String>(24)
        // 1. Clean Lane Bar (zero brackets, zero ●#3 / ◌#2)
        val statusText = when (snap.status) {
            LoopRunStatus.RUNNING -> InteractiveTheme.success("运行中")
            LoopRunStatus.PAUSED, LoopRunStatus.PAUSED_CONFLICT -> InteractiveTheme.warning("已暂停")
            LoopRunStatus.COMPLETED -> InteractiveTheme.accent("已完成")
            LoopRunStatus.FAILED -> InteractiveTheme.error("失败")
            else -> InteractiveTheme.muted(snap.status.name)
        }
        val tabs = buildList {
            add(InteractiveTheme.muted("0 概览"))
            snap.tracks.values.forEachIndexed { idx, tr ->
                val isFocus = tr.trackId == trackView.trackId
                val stateWord = when (tr.status) {
                    TrackRunStatus.RUNNING -> InteractiveTheme.success("运行中")
                    TrackRunStatus.WAITING -> InteractiveTheme.muted("等待")
                    TrackRunStatus.COMPLETED -> InteractiveTheme.accentSoft("完成")
                    TrackRunStatus.FAILED -> InteractiveTheme.error("失败")
                    else -> InteractiveTheme.muted("就绪")
                }
                val label = "${idx + 1} ${tr.label}"
                val item = if (isFocus) {
                    InteractiveTheme.fillSurface(
                        " " + AnsiColors.bold(InteractiveTheme.primary(label)) + " " + stateWord + InteractiveTheme.muted(" · 第${tr.iteration}轮 "),
                        visibleWidth(" $label ") + visibleWidth(stateWord) + visibleWidth(" · 第${tr.iteration}轮 "),
                        InteractiveTheme.current.bgSelected,
                    )
                } else {
                    InteractiveTheme.secondary(label) + " " + stateWord
                }
                add(item)
            }
            }.joinToString("  ")
        val laneLine = spread(
            "  " + AnsiColors.bold(InteractiveTheme.primary("LOOP")) + " " + statusText + "   " + tabs,
            InteractiveTheme.muted("  ${snap.totalSteps} 步 · Alt+0..9 "),
            width,
        )
        out += InteractiveTheme.fillSurface(laneLine, width, InteractiveTheme.current.bgSurface1)
        out += InteractiveTheme.featheredRule(width, peakRatio = 0.25, peakStrength = 0.55)

        // 2. Clean Overview Section (aligned columns, zero [RUNNING] / :: / ->)
        out += InteractiveTheme.fillCanvas("  " + AnsiColors.bold(InteractiveTheme.primary("运行概览")) + InteractiveTheme.muted("  ${snap.planName}  ·  ${snap.totalSteps} 步 · ${snap.totalTokens / 1000}k tok"), width)
        out += InteractiveTheme.fillCanvas("", width)
        snap.tracks.values.forEachIndexed { idx, tr ->
            val stCol = padRightVisible(
                when (tr.status) {
                    TrackRunStatus.RUNNING -> InteractiveTheme.success("运行中")
                    TrackRunStatus.WAITING -> InteractiveTheme.muted("等待")
                    TrackRunStatus.COMPLETED -> InteractiveTheme.accent("已完成")
                    TrackRunStatus.FAILED -> InteractiveTheme.error("失败")
                    else -> InteractiveTheme.muted("空闲")
                },
                8,
            )
            val nameCol = padRightVisible(InteractiveTheme.primary(tr.label), 16)
            val roundCol = padRightVisible(InteractiveTheme.muted("第 ${tr.iteration} 轮 · ${tr.completedSteps} 步"), 15)
            val wtCol = tr.worktreeBranch?.let { InteractiveTheme.accentSoft(it) }.orEmpty()
            val summary = InteractiveTheme.secondary(tr.lastSummary.orEmpty())
            val row = spread("  ${InteractiveTheme.muted("${idx + 1}")}  $nameCol $stCol $roundCol $summary", "$wtCol  ", width)
            out += InteractiveTheme.fillCanvas(row, width)
        }
        out += InteractiveTheme.fillCanvas("", width)
        out += InteractiveTheme.featheredRule(width, peakRatio = 0.5, peakStrength = 0.35)

        // 3. Focused Track Live Stream (calm left accent rail, no `● LIVE [...]` or `✗tool`)
        out += InteractiveTheme.fillCanvas(
            spread(
                "  " + InteractiveTheme.accentBold("▏ ") + AnsiColors.bold(InteractiveTheme.primary("UI & Shaders")) +
                    InteractiveTheme.muted("  ui-shader-artist · 第 3 轮 · 独立分支 pik-godot-art"),
                InteractiveTheme.success("实时输出  "),
                width,
            ),
            width,
        )
        out += InteractiveTheme.fillCanvas(
            "    " + InteractiveTheme.muted("工具  ") +
                InteractiveTheme.success("read") + "   " +
                InteractiveTheme.success("edit") + "   " +
                InteractiveTheme.accentBold("bash 运行中"),
            width,
        )
        for (tl in trackView.liveText.lines()) {
            out += InteractiveTheme.fillCanvas("    " + InteractiveTheme.primary(tl), width)
        }
        out += InteractiveTheme.fillCanvas("", width)
        out += InteractiveTheme.fillCanvas(
            "    " + InteractiveTheme.muted("最近完成  第 2 轮 ") +
                InteractiveTheme.success("ART_READY") +
                InteractiveTheme.muted("  +3.6k tok  ") +
                InteractiveTheme.secondary("已补强雾效与景深高光，导出 ui_art/manifest.json 并通过检查"),
            width,
        )
        out += InteractiveTheme.fillCanvas(
            "    " + InteractiveTheme.muted("更早记录  第 1 轮 ") +
                InteractiveTheme.warning("REVISE_ART") +
                InteractiveTheme.muted("  +4.8k tok  ·  另有 2 步已归档至 ledger.jsonl"),
            width,
        )
        return out
    }

    // =========================================================================
    // CLEAN GROUPED NODE EDITOR (Step)
    // =========================================================================
    private fun renderCleanNodeEditor(step: LoopNode.Step, width: Int): List<String> {
        val out = ArrayList<String>(18)
        val labelW = 14
        fun fieldRow(label: String, value: String, focused: Boolean = false): String {
            val lead = if (focused) InteractiveTheme.accentBold("▏ ") else "  "
            val lbl = padRightVisible(if (focused) InteractiveTheme.accentBold(label) else InteractiveTheme.secondary(label), labelW)
            val line = "$lead$lbl  $value"
            return if (focused) InteractiveTheme.fillSurface(line, width, InteractiveTheme.current.bgSelected)
            else truncateToWidth(line, width, ellipsis = "…")
        }
        fun groupHdr(title: String): String =
            "  " + InteractiveTheme.muted(title)

        out += groupHdr("基础配置")
        out += fieldRow("步骤 ID", InteractiveTheme.primary(step.id))
        out += fieldRow("执行角色", InteractiveTheme.accentBold(step.roleId) + InteractiveTheme.muted("   读写 · 左右键切换"), focused = true)
        out += fieldRow("执行指令", InteractiveTheme.primary(shortPrompt(step.promptTemplate)) + InteractiveTheme.muted("  Ctrl+E 多行编辑"))
        out += fieldRow("会话策略", InteractiveTheme.primary("每轮全新会话") + InteractiveTheme.muted("   左右键切换"))
        out += ""
        out += groupHdr("验证与数据流")
        out += fieldRow("验证命令", InteractiveTheme.primary(step.verifier?.command ?: "未设置"))
        out += fieldRow("读取黑板", InteractiveTheme.muted(step.readSlots.joinToString(", ").ifEmpty { "无" }))
        out += fieldRow("写入黑板", InteractiveTheme.primary(step.writeSlot ?: "无"))
        out += ""
        out += groupHdr("安全与容错")
        out += fieldRow("人工审批", InteractiveTheme.muted("关闭") + "       " + InteractiveTheme.secondary("失败策略  ") + InteractiveTheme.primary("重试后暂停"))
        out += modalRule(width)
        out += InteractiveTheme.muted("  上下键切项  左右键切选项  Ctrl+E 多行指令  Ctrl+S 保存  Esc 取消")
        return out
    }

    private fun padRightVisible(styled: String, targetCols: Int): String {
        val vw = visibleWidth(styled)
        return if (vw >= targetCols) truncateToWidth(styled, targetCols, ellipsis = "…")
        else styled + " ".repeat(targetCols - vw)
    }

    // =========================================================================
    // TRUE 24-BIT ANSI TERMINAL TO HIGH-DPI PNG RENDERER (Pure JVM AWT)
    // =========================================================================
    private data class PanelRender(
        val caption: String,
        val lines: List<String>,
        val cols: Int,
        val bgDefault: Color,
        val fgDefault: Color,
    )

    private fun renderPanelToImage(panel: PanelRender): BufferedImage {
        val cellW = 10
        val cellH = 22
        val padX = 18
        val padY = 14
        val headerH = 30
        val imgW = panel.cols * cellW + padX * 2
        val imgH = headerH + panel.lines.size * cellH + padY * 2

        val img = BufferedImage(imgW, imgH, BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_LCD_HRGB)
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)

        // Outer terminal background
        g.color = panel.bgDefault
        g.fillRect(0, 0, imgW, imgH)

        // Subtle caption bar
        val isLight = panel.bgDefault.red > 200
        g.color = if (isLight) Color(238, 240, 244) else Color(22, 27, 36)
        g.fillRect(0, 0, imgW, headerH)
        g.color = if (isLight) Color(210, 215, 224) else Color(42, 50, 66)
        g.drawLine(0, headerH - 1, imgW, headerH - 1)

        val monoFamily = pickFont(listOf("Cascadia Mono", "Consolas", "JetBrains Mono", Font.MONOSPACED))
        val cjkFamily = pickFont(listOf("Microsoft YaHei UI", "Microsoft YaHei", "SimHei", "Dialog"))

        val capFont = Font(cjkFamily, Font.BOLD, 13)
        g.font = capFont
        g.color = if (isLight) Color(40, 48, 60) else Color(180, 194, 214)
        g.drawString(panel.caption, padX, 20)

        val monoPlain = Font(monoFamily, Font.PLAIN, 15)
        val monoBold = Font(monoFamily, Font.BOLD, 15)
        val monoItalic = Font(monoFamily, Font.ITALIC, 15)
        val cjkPlain = Font(cjkFamily, Font.PLAIN, 14)
        val cjkBold = Font(cjkFamily, Font.BOLD, 14)

        val baselineOffset = 16
        for ((rowIdx, rawLine) in panel.lines.withIndex()) {
            val y = headerH + padY + rowIdx * cellH
            var col = 0
            var fg = panel.fgDefault
            var bg: Color? = null
            var bold = false
            var italic = false

            var i = 0
            val len = rawLine.length
            while (i < len && col < panel.cols) {
                val ch = rawLine[i]
                if (ch == '\u001B' && i + 1 < len) {
                    val next = rawLine[i + 1]
                    if (next == '[') {
                        // CSI sequence: ends at byte in 0x40..0x7E
                        var j = i + 2
                        while (j < len && rawLine[j].code !in 0x40..0x7E) j++
                        if (j < len) {
                            if (rawLine[j] == 'm') {
                                val codes = rawLine.substring(i + 2, j).split(';').mapNotNull { it.toIntOrNull() }
                                var k = 0
                                if (codes.isEmpty()) {
                                    fg = panel.fgDefault; bg = null; bold = false; italic = false
                                }
                                while (k < codes.size) {
                                    when (codes[k]) {
                                        0 -> { fg = panel.fgDefault; bg = null; bold = false; italic = false }
                                        1 -> bold = true
                                        2 -> fg = Color((fg.red * 7) / 10, (fg.green * 7) / 10, (fg.blue * 7) / 10)
                                        3 -> italic = true
                                        7 -> {
                                            val oldFg = fg
                                            fg = bg ?: panel.bgDefault
                                            bg = oldFg
                                        }
                                        22 -> bold = false
                                        23 -> italic = false
                                        39 -> fg = panel.fgDefault
                                        49 -> bg = null
                                        38 -> if (k + 1 < codes.size && codes[k + 1] == 2 && k + 4 < codes.size) {
                                            fg = Color(codes[k + 2].coerceIn(0, 255), codes[k + 3].coerceIn(0, 255), codes[k + 4].coerceIn(0, 255))
                                            k += 4
                                        } else if (k + 2 < codes.size && codes[k + 1] == 5) {
                                            fg = xterm256Color(codes[k + 2])
                                            k += 2
                                        }
                                        48 -> if (k + 1 < codes.size && codes[k + 1] == 2 && k + 4 < codes.size) {
                                            bg = Color(codes[k + 2].coerceIn(0, 255), codes[k + 3].coerceIn(0, 255), codes[k + 4].coerceIn(0, 255))
                                            k += 4
                                        } else if (k + 2 < codes.size && codes[k + 1] == 5) {
                                            bg = xterm256Color(codes[k + 2])
                                            k += 2
                                        }
                                    }
                                    k++
                                }
                            }
                            i = j + 1
                            continue
                        }
                    } else if (next == ']' || next == '_' || next == 'P') {
                        // OSC / APC / DCS sequence: terminated by BEL (\u0007) or ST (\u001B\\)
                        var j = i + 2
                        while (j < len) {
                            if (rawLine[j] == '\u0007') {
                                j++
                                break
                            }
                            if (rawLine[j] == '\u001B' && j + 1 < len && rawLine[j + 1] == '\\') {
                                j += 2
                                break
                            }
                            j++
                        }
                        i = j
                        continue
                    }
                }
                val cp = rawLine.codePointAt(i)
                val charCount = Character.charCount(cp)
                val glyph = rawLine.substring(i, i + charCount)
                val wCells = visibleWidth(glyph).coerceIn(1, 2)
                val x = padX + col * cellW

                if (bg != null) {
                    g.color = bg
                    g.fillRect(x, y, wCells * cellW, cellH)
                }

                // Crisp vector strokes for box-drawing hairlines so feathered rules look seamless
                if (!drawVectorBoxGlyph(g, glyph, x, y, cellW, cellH, fg)) {
                    if (glyph != " ") {
                        val isCjk = cp >= 0x2E80 || cp in 0xFF00..0xFFEF
                        g.font = when {
                            isCjk && bold -> cjkBold
                            isCjk -> cjkPlain
                            bold -> monoBold
                            italic -> monoItalic
                            else -> monoPlain
                        }
                        g.color = fg
                        g.drawString(glyph, x, y + baselineOffset)
                    }
                }
                col += wCells
                i += charCount
            }
        }
        g.dispose()
        return img
    }

    private fun drawVectorBoxGlyph(g: Graphics2D, glyph: String, x: Int, y: Int, cw: Int, ch: Int, fg: Color): Boolean {
        g.color = fg
        val midY = y + ch / 2
        val midX = x + cw / 2
        val prevStroke = g.stroke
        return when (glyph) {
            "─" -> {
                g.stroke = BasicStroke(1.2f)
                g.drawLine(x, midY, x + cw, midY)
                g.stroke = prevStroke
                true
            }
            "│" -> {
                g.stroke = BasicStroke(1.2f)
                g.drawLine(midX, y, midX, y + ch)
                g.stroke = prevStroke
                true
            }
            "▏" -> {
                g.fillRect(x + 1, y, 2, ch)
                true
            }
            "┌" -> {
                g.stroke = BasicStroke(1.2f)
                g.drawLine(midX, midY, x + cw, midY)
                g.drawLine(midX, midY, midX, y + ch)
                g.stroke = prevStroke
                true
            }
            "┐" -> {
                g.stroke = BasicStroke(1.2f)
                g.drawLine(x, midY, midX, midY)
                g.drawLine(midX, midY, midX, y + ch)
                g.stroke = prevStroke
                true
            }
            "└" -> {
                g.stroke = BasicStroke(1.2f)
                g.drawLine(midX, y, midX, midY)
                g.drawLine(midX, midY, x + cw, midY)
                g.stroke = prevStroke
                true
            }
            "┘" -> {
                g.stroke = BasicStroke(1.2f)
                g.drawLine(midX, y, midX, midY)
                g.drawLine(x, midY, midX, midY)
                g.stroke = prevStroke
                true
            }
            else -> false
        }
    }

    private fun stitchVertical(images: List<BufferedImage>, gap: Int = 18, bg: Color = Color(9, 12, 18)): BufferedImage {
        val w = images.maxOf { it.width }
        val h = images.sumOf { it.height } + gap * (images.size - 1)
        val out = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
        val g = out.createGraphics()
        g.color = bg
        g.fillRect(0, 0, w, h)
        var y = 0
        for (im in images) {
            g.drawImage(im, 0, y, null)
            y += im.height + gap
        }
        g.dispose()
        return out
    }

    private fun stitchGrid2x2(tl: BufferedImage, tr: BufferedImage, bl: BufferedImage, br: BufferedImage, gap: Int = 16, bg: Color = Color(9, 12, 18)): BufferedImage {
        val col1W = maxOf(tl.width, bl.width)
        val col2W = maxOf(tr.width, br.width)
        val row1H = maxOf(tl.height, tr.height)
        val row2H = maxOf(bl.height, br.height)
        val out = BufferedImage(col1W + gap + col2W, row1H + gap + row2H, BufferedImage.TYPE_INT_ARGB)
        val g = out.createGraphics()
        g.color = bg
        g.fillRect(0, 0, out.width, out.height)
        g.drawImage(tl, 0, 0, null)
        g.drawImage(tr, col1W + gap, 0, null)
        g.drawImage(bl, 0, row1H + gap, null)
        g.drawImage(br, col1W + gap, row1H + gap, null)
        g.dispose()
        return out
    }

    private fun pickFont(candidates: List<String>): String {
        val available = java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().availableFontFamilyNames.toSet()
        return candidates.firstOrNull { it in available } ?: Font.MONOSPACED
    }

    private fun xterm256Color(n: Int): Color = when {
        n in 232..255 -> {
            val v = 8 + (n - 232) * 10
            Color(v, v, v)
        }
        n in 16..231 -> {
            val idx = n - 16
            val r = (idx / 36) * 51
            val gr = ((idx % 36) / 6) * 51
            val b = (idx % 6) * 51
            Color(r, gr, b)
        }
        else -> Color(200, 208, 220)
    }

    @Test
    fun generateRealRenderedComparisonFrames() {
        artifactDir.mkdirs()
        scratchDir.mkdirs()

        val prevTheme = InteractiveTheme.current
        try {
            InteractiveTheme.applyTheme(PikThemePalettes.DARK)
            val (draft, fs) = buildGodotDraft()
            val validation = draft.validate("/repo", true, fs)
            val (runSnap, trackView) = buildRuntimeSample()

            val selectedPath = AstPath(listOf(AstSegment.SequenceChild(1), AstSegment.RepeatBody, AstSegment.SequenceChild(0)))

            // BEFORE: real production LoopStudioModal
            val beforeModal = LoopStudioModal(
                initialDraft = draft,
                cwd = "/repo",
                projectTrusted = true,
                fs = fs,
                viewportHeightProvider = { 30 },
            ).apply {
                setFocusForTest(StudioFocus.STEPS)
            }
            val dirA = DirectionALoopStudio(draft, validation, viewportHeight = 30, focused = StudioFocus.STEPS, selectedRoleId = "gdscript-coder", selectedAstPath = selectedPath)
            val dirB = DirectionBLoopStudio(draft, validation, viewportHeight = 30, selectedAstPath = selectedPath)
            val dirC = DirectionCLoopStudio(draft, validation, viewportHeight = 30, selectedStepId = "step-gdscript")

            val wideCols = 116
            val beforeWide = wrapInPikModalBox("Loop Studio · Role-First 蓝图工作台", beforeModal.titleRightText(), beforeModal, wideCols)
            val dirAWide = wrapInPikModalBox("Loop Studio", "godot-vertical-slice-studio · 未保存", dirA, wideCols)
            val dirBWide = wrapInPikModalBox("Loop Studio", "godot-vertical-slice-studio · 未保存", dirB, wideCols)
            val dirCWide = wrapInPikModalBox("Loop Studio", "godot-vertical-slice-studio · 未保存", dirC, wideCols)

            val darkBg = Color(13, 17, 23)
            val darkFg = Color(230, 237, 243)

            // 1. Wide Studio PNGs: Before vs A, and B vs C
            val imgBeforeWide = renderPanelToImage(PanelRender("BEFORE (Current Production) · ${wideCols}x${beforeWide.size} · DARK · 杂乱符号数=${countBannedSymbols(beforeWide).values.sum()}", beforeWide, wideCols, darkBg, darkFg))
            val imgAWide = renderPanelToImage(PanelRender("DIRECTION A · 静谧排版双栏 (Editorial Typographic) · ${wideCols}x${dirAWide.size} · 杂乱符号数=${countBannedSymbols(dirAWide).values.sum()}", dirAWide, wideCols, darkBg, darkFg))
            val imgBWide = renderPanelToImage(PanelRender("DIRECTION B · 全宽单栏画布 + 按需角色抽屉 (Single-Canvas) · ${wideCols}x${dirBWide.size} · 杂乱符号数=${countBannedSymbols(dirBWide).values.sum()}", dirBWide, wideCols, darkBg, darkFg))
            val imgCWide = renderPanelToImage(PanelRender("DIRECTION C · 空间故事板 + 并行双轨卡片 (Storyboard) · ${wideCols}x${dirCWide.size} · 杂乱符号数=${countBannedSymbols(dirCWide).values.sum()}", dirCWide, wideCols, darkBg, darkFg))

            ImageIO.write(stitchVertical(listOf(imgBeforeWide, imgAWide)), "png", File(artifactDir, "loop_studio_before_vs_a.png"))
            ImageIO.write(stitchVertical(listOf(imgBWide, imgCWide)), "png", File(artifactDir, "loop_studio_b_vs_c.png"))

            // 2. Narrow 80x24 Comparison (2x2 Grid)
            val narrowCols = 78
            val beforeNarrowModal = LoopStudioModal(draft, "/repo", true, fs, viewportHeightProvider = { 23 }).apply { setFocusForTest(StudioFocus.STEPS) }
            val dirANarrow = DirectionALoopStudio(draft, validation, viewportHeight = 23)
            val dirBNarrow = DirectionBLoopStudio(draft, validation, viewportHeight = 23)
            val dirCNarrow = DirectionCLoopStudio(draft, validation, viewportHeight = 23)

            val bNar = wrapInPikModalBox("Loop Studio", "未保存", beforeNarrowModal, narrowCols)
            val aNar = wrapInPikModalBox("Loop Studio", "未保存", dirANarrow, narrowCols)
            val bbNar = wrapInPikModalBox("Loop Studio", "未保存", dirBNarrow, narrowCols)
            val cNar = wrapInPikModalBox("Loop Studio", "未保存", dirCNarrow, narrowCols)

            ImageIO.write(
                stitchGrid2x2(
                    renderPanelToImage(PanelRender("BEFORE · Narrow 80x24", bNar, narrowCols, darkBg, darkFg)),
                    renderPanelToImage(PanelRender("DIRECTION A · Narrow 80x24", aNar, narrowCols, darkBg, darkFg)),
                    renderPanelToImage(PanelRender("DIRECTION B · Narrow 80x24", bbNar, narrowCols, darkBg, darkFg)),
                    renderPanelToImage(PanelRender("DIRECTION C · Narrow 80x24", cNar, narrowCols, darkBg, darkFg)),
                ),
                "png",
                File(artifactDir, "loop_studio_narrow_80x24.png"),
            )

            // 3. Runtime Loop UI (Before vs Clean After) + Step Node Editor (Before vs Grouped After)
            val rtCols = 116
            val beforeLane = LoopLaneBarComponent({ runSnap }, { "track-art" }).render(rtCols)
            val beforeOv = LoopOverviewComponent({ runSnap }).render(rtCols).take(10)
            val beforeTr = LoopTrackViewportComponent({ runSnap }, { "track-art" }, { trackView }).render(rtCols).take(12)
            val beforeRtAll = beforeLane + listOf("") + beforeOv + listOf(InteractiveTheme.borderSubtle("─".repeat(rtCols))) + beforeTr
            val afterRtAll = renderCleanRuntimeSample(runSnap, trackView, rtCols)

            val imgRtBefore = renderPanelToImage(PanelRender("RUNTIME BEFORE (LaneBar + Overview + TrackViewport) · 杂乱符号数=${countBannedSymbols(beforeRtAll).values.sum()}", beforeRtAll, rtCols, darkBg, darkFg))
            val imgRtAfter = renderPanelToImage(PanelRender("RUNTIME AFTER (统一静谧排版 · 零符号堆叠) · 杂乱符号数=${countBannedSymbols(afterRtAll).values.sum()}", afterRtAll, rtCols, darkBg, darkFg))

            val integrateStep = ((draft.root as LoopNode.Sequence).steps[1] as LoopNode.Repeat).body
                .let { (it as LoopNode.Sequence).steps[2] as LoopNode.Step }
            val beforeNodeEd = wrapInPikModalBox(
                "编辑节点 · ${integrateStep.id}",
                null,
                LoopNodeEditorModal(integrateStep, draft.orderedRolesForDisplay(), onSave = {}, onCancel = {}),
                92,
            )
            val afterNodeEd = wrapInPikModalBox(
                "编辑步骤 · ${integrateStep.id}",
                null,
                object : Component { override fun render(width: Int) = renderCleanNodeEditor(integrateStep, width) },
                92,
            )
            val imgEdBefore = renderPanelToImage(PanelRender("NODE EDITOR BEFORE (12项未分组 + ◂▸/[RW]) · 杂乱符号数=${countBannedSymbols(beforeNodeEd).values.sum()}", beforeNodeEd, 92, darkBg, darkFg))
            val imgEdAfter = renderPanelToImage(PanelRender("NODE EDITOR AFTER (3组分节 · 零怪符号) · 杂乱符号数=${countBannedSymbols(afterNodeEd).values.sum()}", afterNodeEd, 92, darkBg, darkFg))

            ImageIO.write(stitchVertical(listOf(imgRtBefore, imgRtAfter)), "png", File(artifactDir, "loop_runtime_before_vs_after.png"))
            ImageIO.write(stitchVertical(listOf(imgEdBefore, imgEdAfter)), "png", File(artifactDir, "loop_node_editor_before_vs_after.png"))

            // 4. MINIMAL (no-color degradation) verification for A, B, C
            InteractiveTheme.applyTheme(PikThemePalettes.MINIMAL)
            val minA = wrapInPikModalBox("Loop Studio", "godot-vertical-slice-studio · 未保存", dirA, wideCols, noColor = true)
            val minB = wrapInPikModalBox("Loop Studio", "godot-vertical-slice-studio · 未保存", dirB, wideCols, noColor = true)
            val minC = wrapInPikModalBox("Loop Studio", "godot-vertical-slice-studio · 未保存", dirC, wideCols, noColor = true)
            val minBg = Color(18, 18, 18)
            val minFg = Color(220, 220, 220)
            ImageIO.write(
                stitchVertical(
                    listOf(
                        renderPanelToImage(PanelRender("DIRECTION A · MINIMAL (无色降级校验)", minA, wideCols, minBg, minFg)),
                        renderPanelToImage(PanelRender("DIRECTION B · MINIMAL (无色降级校验)", minB, wideCols, minBg, minFg)),
                        renderPanelToImage(PanelRender("DIRECTION C · MINIMAL (无色降级校验)", minC, wideCols, minBg, minFg)),
                    ),
                ),
                "png",
                File(artifactDir, "loop_minimal_no_color.png"),
            )

            // 5. Save exact plain-text rendered frames + quantitative metrics
            val sb = StringBuilder()
            fun dumpSection(name: String, lines: List<String>, targetCols: Int) {
                val symMap = countBannedSymbols(lines)
                val maxW = lines.maxOfOrNull { visibleWidth(it) } ?: 0
                sb.appendLine("================================================================================")
                sb.appendLine("$name | rows=${lines.size} | maxVisibleWidth=$maxW/$targetCols | bannedSymbols=${symMap.values.sum()} $symMap")
                sb.appendLine("================================================================================")
                for (l in lines) sb.appendLine(stripAnsi(l))
                sb.appendLine()
            }
            dumpSection("BEFORE_STUDIO_WIDE_116", beforeWide, wideCols)
            dumpSection("DIR_A_STUDIO_WIDE_116", dirAWide, wideCols)
            dumpSection("DIR_B_STUDIO_WIDE_116", dirBWide, wideCols)
            dumpSection("DIR_C_STUDIO_WIDE_116", dirCWide, wideCols)
            dumpSection("BEFORE_STUDIO_NARROW_78", bNar, narrowCols)
            dumpSection("DIR_A_STUDIO_NARROW_78", aNar, narrowCols)
            dumpSection("DIR_B_STUDIO_NARROW_78", bbNar, narrowCols)
            dumpSection("DIR_C_STUDIO_NARROW_78", cNar, narrowCols)
            dumpSection("RUNTIME_BEFORE_116", beforeRtAll, rtCols)
            dumpSection("RUNTIME_AFTER_116", afterRtAll, rtCols)
            dumpSection("NODE_EDITOR_BEFORE_92", beforeNodeEd, 92)
            dumpSection("NODE_EDITOR_AFTER_92", afterNodeEd, 92)

            File(scratchDir, "rendered_frames.txt").writeText(sb.toString(), Charsets.UTF_8)
        } finally {
            InteractiveTheme.applyTheme(prevTheme)
        }
    }
}
