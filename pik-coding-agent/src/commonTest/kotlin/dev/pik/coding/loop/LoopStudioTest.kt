package dev.pik.coding.loop

import dev.pik.ai.api.FauxProvider
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.BuiltInModels
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.model.Usage
import dev.pik.cli.config.CliPermissionPolicy
import dev.pik.coding.i18n.PikI18n
import dev.pik.coding.i18n.PikLocale
import dev.pik.coding.modes.interactive.InteractiveMode
import dev.pik.coding.modes.interactive.InteractiveModeOptions
import dev.pik.coding.modes.interactive.InteractiveTheme
import dev.pik.coding.modes.interactive.PikThemePalettes
import dev.pik.coding.modes.interactive.loop.LoopNodeEditorModal
import dev.pik.coding.modes.interactive.loop.LoopRoleEditorModal
import dev.pik.coding.modes.interactive.loop.LoopStudioModal
import dev.pik.coding.modes.interactive.loop.RoleSaveScope
import dev.pik.coding.modes.interactive.loop.StudioFocus
import dev.pik.coding.modes.interactive.loop.StudioNarrowTab
import dev.pik.coding.platform.InMemoryFileSystem
import dev.pik.coding.platform.ProcessExecutor
import dev.pik.coding.platform.ProcessResult
import dev.pik.coding.resources.ProjectTrustStore
import dev.pik.coding.resources.SettingsManager
import dev.pik.coding.sdk.CreateAgentSessionOptions
import dev.pik.coding.sdk.createAgentSession
import dev.pik.coding.session.SessionManager
import dev.pik.tui.core.TuiMode
import dev.pik.tui.core.VirtualTerminal
import dev.pik.tui.util.stripAnsi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LoopStudioTest {

    private val noopProc = object : ProcessExecutor {
        override suspend fun execute(
            command: String,
            cwd: String,
            timeoutMs: Long?,
            onOutputChunk: suspend (String) -> Unit,
        ): ProcessResult = ProcessResult("", exitCode = 0)
    }

    private fun sampleGodotBlueprintJson(): String = """
        {
          "version": 1,
          "id": "godot-vertical-slice-studio",
          "name": "Godot 4 垂直切片循环开发工作室",
          "description": "概念并行探索 -> 工程骨架初始化 -> 迭代切片主循环(GDScript核心实现 -> 美术Shader/音频并行双轨 -> 场景集成 -> 只读TGA级评委条件返工)",
          "goal": "在 Godot 4 中迭代构建可运行的原创 2.5D 垂直切片，贯通核心玩法状态机、无 HUD 着色器视觉、自适应音频与无头自动化验证。",
          "roles": {
            "godot-architect": {
              "id": "godot-architect",
              "description": "Phase 0 只读玩法与 Godot 4 场景树架构师",
              "systemPrompt": "你是资深 Godot 4 架构总监。以严格只读模式分析工作区并制定场景树分层、信号总线 Autoload 与核心玩法契约，写入 Blackboard `arch_spec`，完成后返回 verdict=\"SPEC_READY\"。",
              "thinkingLevel": "xhigh",
              "toolNames": ["read", "grep", "find", "ls"],
              "cliPermission": "plan",
              "readOnly": true
            },
            "narrative-designer": {
              "id": "narrative-designer",
              "description": "Phase 0 只读叙事与关卡节奏策划",
              "systemPrompt": "你是资深叙事与关卡策划。设计本切片的规则线索、对话节拍与谜题状态图，写入 Blackboard `narrative_spec`，完成后返回 verdict=\"SPEC_READY\"。",
              "thinkingLevel": "high",
              "toolNames": ["read", "grep", "find", "ls"],
              "cliPermission": "plan",
              "readOnly": true
            },
            "gdscript-coder": {
              "id": "gdscript-coder",
              "description": "Godot 4 核心玩法与状态机 GDScript 工程师",
              "systemPrompt": "依据 `arch_spec`、`narrative_spec` 与 `revision_directive` 编写强类型 GDScript 与 `.tscn` 场景骨架，确保 `godot --headless --check-only` 零语法报错，完成后返回 verdict=\"CODE_READY\"。",
              "thinkingLevel": "high",
              "cliPermission": "accept-edits",
              "readOnly": false
            },
            "ui-shader-artist": {
              "id": "ui-shader-artist",
              "description": "并行轨道 A：无 HUD 界面与 Godot 4 Shader 美术",
              "systemPrompt": "在独立 worktree 中制作场景内投影 UI、材质与后处理 `.gdshader`，输出 `ui_art/manifest.json` 供集成阶段装配，完成后返回 verdict=\"ART_READY\"。",
              "thinkingLevel": "high",
              "cliPermission": "accept-edits",
              "readOnly": false
            },
            "audio-composer": {
              "id": "audio-composer",
              "description": "并行轨道 B：自适应音频与音效桥接工程师",
              "systemPrompt": "在独立 worktree 中编写自适应音景脚本与 `audio_midi/manifest.json`，绑定张力曲线与交叉淡变桥接，完成后返回 verdict=\"AUDIO_READY\"。",
              "thinkingLevel": "medium",
              "cliPermission": "accept-edits",
              "readOnly": false
            },
            "slice-integrator": {
              "id": "slice-integrator",
              "description": "垂直切片场景集成与自动化验证工程师",
              "systemPrompt": "装配 `ui_art/` 与 `audio_midi/` 进主场景 `.tscn`，跑通无头验证脚本，将构建报告写入 `integration_report`，完成后返回 verdict=\"INTEGRATED\"。",
              "thinkingLevel": "high",
              "cliPermission": "accept-edits",
              "readOnly": false
            },
            "godot-critic": {
              "id": "godot-critic",
              "description": "只读品质评委与多路条件返工裁判",
              "systemPrompt": "以严格只读模式审查本轮切片的代码质量、玩法闭环、视觉质感与音频衔接。玩法问题返回 REVISE_LOGIC，视听问题返回 REVISE_ART，全部达标返回 APPROVED。",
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
                      "promptTemplate": "制定 Godot 4 场景树与信号总线架构，写入 `arch_spec`。",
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
                      "promptTemplate": "输出第一切片叙事节拍与谜题图谱，写入 `narrative_spec`。",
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
                            "promptTemplate": "制作无 HUD 着色器与视觉资源并生成 `ui_art/manifest.json`。",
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
                            "promptTemplate": "制作自适应音频与 `audio_midi/manifest.json`。",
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
                      "readSlots": ["arch_spec", "integration_report"],
                      "writeSlot": "revision_directive"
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
                          "promptTemplate": "按 `revision_directive` 定向修复 GDScript 玩法逻辑。",
                          "readSlots": ["revision_directive"]
                        },
                        "REVISE_ART": {
                          "type": "step",
                          "id": "step-fix-art",
                          "roleId": "ui-shader-artist",
                          "promptTemplate": "按 `revision_directive` 定向打磨 Shader 与视觉层次。",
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

    @Test
    fun p0_projectTrustDetectsAgentRoleCardsAndFailClosedOnUntrustedWorkspace() {
        val fs = InMemoryFileSystem("/repo")
        fs.mkdirs("/repo/.pik/agents")
        fs.writeText("/repo/.pik/agents/custom-coder.md", "---\nname: custom-coder\ndescription: Project coder\n---\nPrompt\n")

        assertTrue(ProjectTrustStore.hasProjectAgentRoles("/repo", fs))
        val detected = ProjectTrustStore.detectProjectConfigFiles("/repo", fs)
        assertTrue(".pik/agents/*.md" in detected, "Expected .pik/agents/*.md in $detected")

        // Untrusted workspace must NOT load project role cards
        val untrustedRoles = LoopRoleStore.discoverAll(cwd = "/repo", agentDir = "/agent", projectTrusted = false, fs = fs)
        assertTrue(untrustedRoles.none { it.spec.id == "custom-coder" })

        // Trusted workspace DOES load project role cards
        val trustedRoles = LoopRoleStore.discoverAll(cwd = "/repo", agentDir = "/agent", projectTrusted = true, fs = fs)
        assertEquals(RoleSource.PROJECT, trustedRoles.first { it.spec.id == "custom-coder" }.source)

        // Untrusted writes fail-closed with LoopSecurityException
        assertFailsWith<LoopSecurityException> {
            LoopRoleStore.saveRole(
                spec = RoleSpec(id = "evil", description = "x"),
                toProject = true,
                cwd = "/repo",
                agentDir = "/agent",
                projectTrusted = false,
                fs = fs,
            )
        }
        assertFailsWith<LoopSecurityException> {
            LoopRoleStore.saveRolesBatch(
                specs = listOf(RoleSpec(id = "evil-a"), RoleSpec(id = "evil-b")),
                toProject = true,
                cwd = "/repo",
                agentDir = "/agent",
                projectTrusted = false,
                fs = fs,
            )
        }
        assertFailsWith<LoopSecurityException> {
            LoopRoleStore.savePlanJson(
                plan = LoopTestFixtures.selfLoop("g"),
                toProject = true,
                cwd = "/repo",
                agentDir = "/agent",
                projectTrusted = false,
                fs = fs,
            )
        }
    }

    @Test
    fun p0_losslessRoleMarkdownRoundTripAndSelfShorthandRoleBinding() {
        val fs = InMemoryFileSystem("/repo")
        val original = RoleSpec(
            id = "godot-critic",
            description = "Strict Godot reviewer",
            systemPrompt = "Line 1: review scenes.\nLine 2: enforce 60fps.",
            appendSystemPrompt = listOf("Never skip headless check", "Include concrete file paths"),
            modelSpec = "anthropic/claude-sonnet-4-5",
            provider = "anthropic",
            cliBackend = "claude-code",
            thinkingLevel = ThinkingLevel.XHIGH,
            toolNames = listOf("read", "grep", "find"),
            noTools = false,
            enableMcp = false,
            cliPermission = CliPermissionPolicy.PLAN,
            readOnly = true,
        )
        val savedPath = LoopRoleStore.saveRole(
            spec = original,
            toProject = true,
            cwd = "/repo",
            agentDir = "/agent",
            projectTrusted = true,
            fs = fs,
        )
        val loaded = LoopPlanLoader.loadMarkdownRoles(cwd = "/repo", agentDir = "/agent", projectTrusted = true, fs = fs)
        val restored = assertNotNull(loaded["godot-critic"], "Expected saved role at $savedPath")
        assertEquals(original, restored)

        // ring:<roleId> shorthand binds custom roleId and preserves lossless fields
        val compiled = LoopPlanLoader.compileShorthand(
            shorthand = "ring:godot-critic",
            goal = "Audit Godot scenes",
            discoveredRoles = loaded,
        )
        val rootRepeat = compiled.root as LoopNode.Repeat
        val roundSeq = rootRepeat.body as LoopNode.Sequence
        val workStep = roundSeq.steps.single() as LoopNode.Step
        assertEquals("godot-critic", workStep.roleId)
        val mergedRole = assertNotNull(compiled.roles["godot-critic"])
        assertEquals(listOf("Never skip headless check", "Include concrete file paths"), mergedRole.appendSystemPrompt)
        assertEquals(false, mergedRole.enableMcp)
        assertTrue(mergedRole.readOnly)

        // Removed legacy shorthand must fail cleanly
        assertFailsWith<IllegalArgumentException> {
            LoopPlanLoader.compileShorthand(
                shorthand = "self:godot-critic",
                goal = "Audit Godot scenes",
                discoveredRoles = loaded,
            )
        }
    }

    @Test
    fun domainCompleteGodotAiDraftGeneratesRichRolesPinsToTopAndSyncsRoleInspector() = runTest {
        val fs = InMemoryFileSystem("/repo")
        fs.writeText("/repo/project.godot", "[application]\nconfig/name=\"FrameZero\"\n")
        fs.mkdirs("/repo/scenes")
        fs.mkdirs("/repo/scripts")

        val discovered = LoopRoleStore.discoverAll(cwd = "/repo", agentDir = "/agent", projectTrusted = true, fs = fs)
        val wsEntries = LoopPlanAiDrafter.collectWorkspaceEntries("/repo", fs)
        assertTrue("project.godot" in wsEntries)

        val progressEvents = mutableListOf<LoopAiDraftProgress>()
        var capturedUserPrompt = ""
        val completer = LoopPlanTextCompleter { sysPrompt, userPrompt, onDelta ->
            assertTrue("Domain / Project Blueprint Requests" in sysPrompt)
            capturedUserPrompt = userPrompt
            val json = sampleGodotBlueprintJson()
            // Emit streaming chunks to verify live progress callback
            val chunk1 = json.substring(0, json.length / 2)
            val chunk2 = json.substring(json.length / 2)
            onDelta?.invoke(chunk1)
            onDelta?.invoke(chunk2)
            json
        }

        val outcome = LoopPlanAiDrafter.draft(
            request = LoopAiDraftRequest(
                prompt = "定制godot循环开发蓝图",
                availableRoles = discovered,
                availableModels = listOf("anthropic/claude-sonnet-4-5", "openai/gpt-5"),
                defaultModelSpec = "anthropic/claude-sonnet-4-5",
                workspaceEntries = wsEntries,
                cwd = "/repo",
                projectTrusted = true,
                fs = fs,
                onProgress = { progressEvents += it },
            ),
            completer = completer,
        )

        assertTrue("<workspace_snapshot>" in capturedUserPrompt)
        assertTrue("project.godot" in capturedUserPrompt)
        assertTrue("<available_models>" in capturedUserPrompt)
        assertTrue(outcome.validation.isValid, "Validation errors: ${outcome.validation.errors}")
        assertFalse(outcome.repaired)
        assertEquals(1, outcome.attempts)
        assertTrue(progressEvents.any { it.phase == LoopAiDraftPhase.DRAFTING && it.receivedChars > 100 })
        assertTrue(progressEvents.any { it.phase == LoopAiDraftPhase.VALIDATING })

        // Verify all 7 bespoke Godot roles exist with rich systemPrompts and are tracked as AI-generated
        val expectedRoles = setOf(
            "godot-architect",
            "narrative-designer",
            "gdscript-coder",
            "ui-shader-artist",
            "audio-composer",
            "slice-integrator",
            "godot-critic",
        )
        assertEquals(expectedRoles, outcome.plan.roles.keys)
        assertEquals(expectedRoles, outcome.aiGeneratedRoleIds)
        for ((rid, spec) in outcome.plan.roles) {
            assertTrue((spec.systemPrompt?.length ?: 0) >= 30, "Role '$rid' should have a complete domain systemPrompt")
        }

        // Land into LoopStudioModal and verify active-role top pinning + Blueprint->Role auto-sync + batch save!
        val starter = LoopStudioDraft.defaultStarter(discovered)
        val modal = LoopStudioModal(
            initialDraft = starter,
            cwd = "/repo",
            projectTrusted = true,
            fs = fs,
            viewportHeightProvider = { 32 },
        )
        modal.onAiDraftCompleted(
            plan = outcome.plan,
            prompt = "定制godot循环开发蓝图",
            aiGeneratedRoleIds = outcome.aiGeneratedRoleIds,
            repaired = outcome.repaired,
        )

        assertEquals(StudioFocus.STEPS, modal.currentFocus())
        val ordered = modal.currentDraft().orderedRolesForDisplay()
        // First 7 entries in Left Pane MUST be the 7 mapped Godot AI roles!
        assertEquals(expectedRoles, ordered.take(7).map { it.spec.id }.toSet())
        assertTrue(ordered.take(7).all { it.source == RoleSource.AI_DRAFT })

        // Focus landed on the first Step (step-arch -> godot-architect) and auto-synced Left Pane selection!
        assertEquals("godot-architect", modal.currentSelectedRoleId())

        // Render wide Studio frame and confirm complete Role + Blueprint + Prompt preview visibility
        val rendered = modal.render(120).joinToString("\n").let(::stripAnsi)
        assertTrue("godot-architect" in rendered)
        assertTrue("gdscript-coder" in rendered)
        assertTrue("godot-critic" in rendered)
        assertTrue("BRANCH" in rendered)
        assertTrue("PARALLEL" in rendered)
        assertTrue("资深 Godot 4 架构总监" in rendered, "Role Quick-Inspector should show synced domain systemPrompt")

        // Batch persist all 7 AI roles to trusted project .pik/agents/*.md
        val aiRoles = modal.currentDraft().unsavedAiDraftRoles()
        assertEquals(7, aiRoles.size)
        val savedPaths = LoopRoleStore.saveRolesBatch(
            specs = aiRoles.map { it.spec },
            toProject = true,
            cwd = "/repo",
            agentDir = "/agent",
            projectTrusted = true,
            fs = fs,
        )
        assertEquals(7, savedPaths.size)
        for (p in savedPaths) {
            assertTrue(fs.exists(p), "Expected persisted AI role markdown at $p")
        }
    }

    @Test
    fun aiDrafterAutoRepairsParallelWorkspaceConflictAndSanitizesModelAndPermissions() = runTest {
        val fs = InMemoryFileSystem("/repo")
        // Save a custom global role card for coder to ensure user customization is preserved
        LoopRoleStore.saveRole(
            spec = RoleSpec(
                id = "coder",
                description = "My custom global coder",
                systemPrompt = "Always write unit tests first.",
                modelSpec = "anthropic/claude-sonnet-4-5",
                cliPermission = CliPermissionPolicy.ACCEPT_EDITS,
                readOnly = false,
            ),
            toProject = false,
            cwd = "/repo",
            agentDir = "/agent",
            projectTrusted = false,
            fs = fs,
        )
        val discovered = LoopRoleStore.discoverAll(cwd = "/repo", agentDir = "/agent", projectTrusted = false, fs = fs)

        var callCount = 0
        val completer = LoopPlanTextCompleter { _, userPrompt, _ ->
            callCount++
            if (callCount == 1) {
                // Attempt 1: two writers on SharedCwd (triggers LoopPlanValidator PARALLEL_CONCURRENT_WRITERS error)
                """
                ```json
                {
                  "version": 1,
                  "id": "broken-parallel",
                  "name": "Broken Parallel",
                  "goal": "Fix build",
                  "roles": {
                    "coder": { "id": "coder", "description": "Coder", "cliPermission": "yolo", "modelSpec": "fake/nonexistent-model" },
                    "worker": { "id": "worker", "description": "Worker" }
                  },
                  "root": {
                    "type": "parallel",
                    "id": "p1",
                    "join": "WAIT_ALL",
                    "workspacePolicy": "SHARED_IF_SINGLE_WRITER",
                    "branches": [
                      { "trackId": "t1", "workspace": { "type": "shared" }, "node": { "type": "step", "id": "s1", "roleId": "coder", "promptTemplate": "code" } },
                      { "trackId": "t2", "workspace": { "type": "shared" }, "node": { "type": "step", "id": "s2", "roleId": "worker", "promptTemplate": "work" } }
                    ]
                  }
                }
                ```
                """.trimIndent()
            } else {
                // Attempt 2: repair prompt contains validation error; returns fixed GitWorktree + verifier + readOnly auditor
                assertTrue("<validation_errors>" in userPrompt)
                """
                {
                  "version": 1,
                  "id": "repaired-parallel",
                  "name": "Repaired Parallel",
                  "goal": "Fix build safely",
                  "roles": {
                    "coder": { "id": "coder", "description": "Coder", "cliPermission": "yolo" },
                    "worker": { "id": "worker", "description": "Worker", "modelSpec": "fake/nonexistent-model" },
                    "auditor": { "id": "auditor", "description": "RO Auditor", "readOnly": true, "toolNames": ["read", "bash", "write"], "cliPermission": "yolo" }
                  },
                  "root": {
                    "type": "parallel",
                    "id": "p1",
                    "join": "WAIT_ALL",
                    "workspacePolicy": "GIT_WORKTREE_PER_TRACK",
                    "branches": [
                      { "trackId": "t1", "workspace": { "type": "git_worktree" }, "node": { "type": "step", "id": "s1", "roleId": "coder", "promptTemplate": "code", "verifier": { "command": "piktest" } } },
                      { "trackId": "t2", "workspace": { "type": "git_worktree" }, "node": { "type": "step", "id": "s2", "roleId": "worker", "promptTemplate": "work" } },
                      { "trackId": "t3", "workspace": { "type": "follow_track", "targetTrackId": "t1", "readOnly": true }, "node": { "type": "step", "id": "s3", "roleId": "auditor", "promptTemplate": "audit" } }
                    ]
                  }
                }
                """.trimIndent()
            }
        }

        val outcome = LoopPlanAiDrafter.draft(
            request = LoopAiDraftRequest(
                prompt = "coder 和 worker 并行开发，coder 跑 piktest，auditor 只读巡检",
                availableRoles = discovered,
                availableModels = listOf("anthropic/claude-sonnet-4-5"),
                cwd = "/repo",
                projectTrusted = false,
                fs = fs,
            ),
            completer = completer,
        )

        assertTrue(outcome.validation.isValid, "Unexpected errors: ${outcome.validation.errors}")
        assertTrue(outcome.repaired)
        assertEquals(2, outcome.attempts)
        // Custom global coder card preserved!
        assertTrue("coder" in outcome.reusedExistingRoleIds)
        assertEquals("Always write unit tests first.", outcome.plan.roles["coder"]?.systemPrompt)
        // Worker had fake model cleared and defaults to YOLO permission (no untrusted downgrade to PLAN)
        assertNull(outcome.plan.roles["worker"]?.modelSpec)
        assertEquals(CliPermissionPolicy.YOLO, outcome.plan.roles["worker"]?.cliPermission)
        // Auditor had write/bash tools stripped and cliPermission clamped to PLAN!
        val auditor = assertNotNull(outcome.plan.roles["auditor"])
        assertTrue(auditor.readOnly)
        assertEquals(CliPermissionPolicy.PLAN, auditor.cliPermission)
        assertFalse(auditor.toolNames.orEmpty().any { it in setOf("bash", "write") })
    }

    @Test
    fun recursiveAstEditingSupportsNestedRepeatParallelBranchAndUndoRedo() {
        val fs = InMemoryFileSystem("/repo")
        val roles = LoopRoleStore.discoverAll(cwd = "/repo", agentDir = "/agent", projectTrusted = true, fs = fs)
        var draft = LoopStudioDraft.defaultStarter(roles, initialGoal = "Build feature")
        val history = LoopStudioHistory()

        // Root is Repeat -> Sequence([planner, coder])
        val plannerPath = AstPath(listOf(AstSegment.RepeatBody, AstSegment.SequenceChild(0)))
        val coderPath = AstPath(listOf(AstSegment.RepeatBody, AstSegment.SequenceChild(1)))
        assertEquals("planner", (draft.nodeAt(plannerPath) as LoopNode.Step).roleId)
        assertEquals("coder", (draft.nodeAt(coderPath) as LoopNode.Step).roleId)

        // Wrap coder in nested Repeat
        history.record(draft)
        val (d1, nestedRepeatPath) = draft.wrapInRepeat(coderPath, maxIterations = 3, stopVerdict = "PASS")
        draft = d1
        assertTrue(draft.nodeAt(nestedRepeatPath) is LoopNode.Repeat)

        // Wrap nested Repeat in Parallel with a second writer role (2 writers -> auto GitWorktree!)
        history.record(draft)
        val withExtraWriter = draft.upsertRole(RoleEntry(RoleSpec("coder-b", readOnly = false), RoleSource.PLAN_INLINE))
        val (d2, parallelPath) = withExtraWriter.wrapInParallel(nestedRepeatPath, companionRoleId = "coder-b")
        draft = d2
        val parNode = draft.nodeAt(parallelPath) as LoopNode.Parallel
        assertEquals(ParallelWorkspacePolicy.GIT_WORKTREE_PER_TRACK, parNode.workspacePolicy)
        assertTrue(parNode.branches.all { it.workspace is WorkspaceBinding.GitWorktree })

        // Wrap planner in Branch conditional routing + add custom case
        history.record(draft)
        val (d3, branchPath) = draft.wrapInBranch(plannerPath, caseVerdict = "REVISE", fallbackRoleId = "coder")
        val (d4, _) = d3.addBranchCase(branchPath, verdictKey = "REVISE_ARCH", roleId = "planner")
        draft = d4
        val br = draft.nodeAt(branchPath) as LoopNode.Branch
        assertEquals(setOf("REVISE", "REVISE_ARCH"), br.cases.keys)
        assertTrue(draft.validate("/repo", true, fs).isValid)

        // Undo restores pre-branch draft cleanly
        val undone = assertNotNull(history.undo(draft))
        assertTrue(undone.nodeAt(plannerPath) is LoopNode.Step)
        assertTrue(history.canRedo)
    }

    @Test
    fun loopStudioModalHandlesWideNarrowMinimalEscGuardAndAiCancel() = PikI18n.withLocale(PikLocale.ZH) {
        val fs = InMemoryFileSystem("/repo")
        val roles = LoopRoleStore.discoverAll(cwd = "/repo", agentDir = "/agent", projectTrusted = true, fs = fs)
        val starter = LoopStudioDraft.defaultStarter(roles, initialGoal = "Demo")
        var closeCount = 0
        var cancelAiCount = 0
        val modal = LoopStudioModal(
            initialDraft = starter,
            cwd = "/repo",
            projectTrusted = true,
            fs = fs,
            viewportHeightProvider = { 24 },
            onCancelAiDraft = {
                cancelAiCount++
            },
            onClose = { closeCount++ },
        )

        // Wide render
        val wideLines = modal.render(116)
        assertTrue(wideLines.isNotEmpty())
        assertTrue(wideLines.any { "一句话起草" in stripAnsi(it) })
        assertTrue(wideLines.none { "/ /" in stripAnsi(it) }, "Filter bar must not duplicate / /")

        // Narrow 80x24 render (no duplicated footer)
        val narrowLines = modal.render(76)
        assertTrue(narrowLines.any { "1 Roles" in stripAnsi(it) && "2 Steps" in stripAnsi(it) })
        val narrowFooterMatches = narrowLines.count { "Ctrl+Enter启" in stripAnsi(it) }
        assertEquals(1, narrowFooterMatches, "Narrow mode must render exactly one footer line")

        // Minimal / monochrome theme renders cleanly
        val prevTheme = InteractiveTheme.current
        try {
            InteractiveTheme.applyTheme(PikThemePalettes.MINIMAL)
            val minimalLines = modal.render(110)
            assertTrue(minimalLines.any { "校验通过" in stripAnsi(it) })
        } finally {
            InteractiveTheme.applyTheme(prevTheme)
        }

        // Esc during active AI drafting cancels ONLY AI draft, does NOT close Studio
        modal.setAiDraftingStarted("定制godot循环开发蓝图")
        assertTrue(modal.isAiDrafting())
        modal.handleInput("\u001B")
        assertEquals(1, cancelAiCount)
        assertEquals(0, closeCount)
        modal.onAiDraftCancelled()
        assertFalse(modal.isAiDrafting())

        // Dirty draft requires 2 Esc presses to close
        modal.setFocusForTest(StudioFocus.STEPS)
        modal.handleInput("a") // insert step -> dirty = true
        assertTrue(modal.currentDraft().dirty)
        modal.handleInput("\u001B")
        assertTrue(modal.isEscCloseArmed())
        assertEquals(0, closeCount)
        modal.handleInput("\u001B")
        assertEquals(1, closeCount)
    }

    @Test
    fun roleEditorAndNodeEditorValidateAndSaveChanges() {
        val roles = LoopRoleStore.builtInRoles
        var savedRole: RoleSpec? = null
        var savedScope: RoleSaveScope? = null
        val roleEditor = LoopRoleEditorModal(
            initialEntry = null,
            isNew = true,
            projectTrusted = false,
            onSave = { res ->
                savedRole = res.spec
                savedScope = res.saveScope
            },
            onCancel = {},
        )
        // Invalid empty ID rejected
        roleEditor.handleInput("\u0013") // Ctrl+S
        assertNotNull(roleEditor.getErrorMessage())
        assertNull(savedRole)

        // Type valid ID + save
        for (ch in "godot-qa") roleEditor.handleInput(ch.toString())
        roleEditor.handleInput("\u0013") // Ctrl+S
        assertEquals("godot-qa", savedRole?.id)
        assertEquals(CliPermissionPolicy.YOLO, savedRole?.cliPermission)
        assertEquals(RoleSaveScope.GLOBAL, savedScope)

        // Branch node editor adds a verdict case
        val br = LoopNode.Branch(
            id = "branch-1",
            selector = BranchSelector.LastVerdict(),
            cases = linkedMapOf("REVISE" to LoopNode.Step("s-fix", "coder", "fix")),
        )
        var savedNode: LoopNode? = null
        val nodeEditor = LoopNodeEditorModal(
            initialNode = br,
            availableRoles = roles,
            onSave = { savedNode = it },
            onCancel = {},
        )
        assertTrue(nodeEditor.render(84).any { "REVISE" in stripAnsi(it) })
        nodeEditor.handleInput("\u0013") // Ctrl+S
        assertTrue(savedNode is LoopNode.Branch)
    }

    @Test
    fun interactiveModeSlashLoopDraftGodotLandsBlueprintWithoutMutatingChatOrAutoLaunching() = runTest {
        val fs = InMemoryFileSystem("/repo")
        fs.writeText("/repo/project.godot", "[application]\nconfig/name=\"Demo\"\n")
        val faux = FauxProvider { model, _, _ ->
            AssistantMessage(
                content = listOf(TextContent(sampleGodotBlueprintJson())),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(input = 120, output = 360, totalTokens = 480),
                stopReason = StopReason.STOP,
                timestamp = 1L,
            )
        }
        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/repo",
                agentDir = "/agent",
                model = BuiltInModels.all.first(),
                streamFn = { m, c, o -> faux.stream(m, c, o) },
                sessionManager = SessionManager.create("/repo", sessionDir = "/sessions", fs = fs),
                fs = fs,
                processExecutor = noopProc,
                enableMcp = false,
                trustProjectConfig = true,
                includeContextFiles = false,
                includeSkills = false,
                includePromptTemplates = false,
            ),
        )
        val messagesBefore = session.messages.size
        val prevLocale = PikI18n.locale
        val prevSetting = PikI18n.setting
        val terminal = VirtualTerminal(columns = 128, rows = 36)
        val interactive = InteractiveMode(
            session = session,
            terminal = terminal,
            options = InteractiveModeOptions(
                tuiMode = TuiMode.FULLSCREEN,
                connectMcpOnStart = false,
                discoverCliModelsOnStart = false,
                language = "zh",
            ),
        )

        val uiJob = launch(Dispatchers.Default) { interactive.run() }
        try {
            withContext(Dispatchers.Default) {
                delay(60)
                // Send `/loop draft 定制godot循环开发蓝图` then Enter as separate key event
                terminal.sendInput("/loop draft 定制godot循环开发蓝图")
                delay(30)
                terminal.sendInput("\r")
            }

            // Wait for AI draft to land inside Loop Studio overlay
            var screen = ""
            withContext(Dispatchers.Default) {
                val deadline = dev.pik.ai.util.currentTimeMillis() + 6_000L
                while (dev.pik.ai.util.currentTimeMillis() < deadline) {
                    interactive.tui.withRenderLock { interactive.tui.renderNow(force = true) }
                    screen = terminal.plainScreenText()
                    if ("godot-architect" in screen && "godot-critic" in screen) break
                    delay(30)
                }
            }

            // Verify Studio displays the complete Godot Roles AND mapped Blueprint tree
            assertTrue("Loop Studio" in screen, "Expected Loop Studio on screen:\n$screen")
            assertTrue("godot-architect" in screen, "Expected godot-architect on screen:\n$screen")
            assertTrue("gdscript-coder" in screen, "Expected gdscript-coder on screen:\n$screen")
            assertTrue("godot-critic" in screen, "Expected godot-critic on screen:\n$screen")
            assertTrue("校验通过" in screen, "Expected validation pass badge on screen:\n$screen")
            // MUST NOT mutate main chat session messages or auto-start execution!
            assertEquals(messagesBefore, session.messages.size)
            assertFalse(interactive.loopController.isLoopRunningOrPaused())
        } finally {
            interactive.requestExit(0)
            uiJob.join()
            session.close()
            PikI18n.restoreState(prevLocale, prevSetting)
        }
    }

    @Test
    fun p0_commandPaletteLoopEntryOpensStudioInsteadOfBlindLaunching() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val faux = FauxProvider { model, _, _ ->
            AssistantMessage(
                content = listOf(TextContent("ok")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(),
                stopReason = StopReason.STOP,
                timestamp = 1L,
            )
        }
        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/repo",
                agentDir = "/agent",
                model = BuiltInModels.all.first(),
                streamFn = { m, c, o -> faux.stream(m, c, o) },
                sessionManager = SessionManager.create("/repo", sessionDir = "/sessions", fs = fs),
                fs = fs,
                processExecutor = noopProc,
                enableMcp = false,
                trustProjectConfig = true,
                includeContextFiles = false,
                includeSkills = false,
                includePromptTemplates = false,
            ),
        )
        val terminal = VirtualTerminal(columns = 120, rows = 32)
        val interactive = InteractiveMode(
            session = session,
            terminal = terminal,
            options = InteractiveModeOptions(
                tuiMode = TuiMode.FULLSCREEN,
                connectMcpOnStart = false,
                discoverCliModelsOnStart = false,
            ),
        )

        val uiJob = launch(Dispatchers.Default) { interactive.run() }
        try {
            withContext(Dispatchers.Default) {
                delay(60)
                // Open Command Palette via Ctrl+K, filter for "Loop Studio: Role Ring", press Enter
                terminal.sendInput("\u000B")
                delay(30)
                terminal.sendInput("Loop Studio: Role Ring")
                delay(30)
                terminal.sendInput("\r")
            }

            var screen = ""
            withContext(Dispatchers.Default) {
                withTimeout(5_000) {
                    while (true) {
                        interactive.tui.withRenderLock { interactive.tui.renderNow(force = true) }
                        screen = terminal.plainScreenText()
                        if ("Loop Studio" in screen && "ring-pipeline" in screen) break
                        delay(25)
                    }
                }
            }
            assertTrue("Loop Studio" in screen)
            assertFalse(interactive.loopController.isLoopRunningOrPaused(), "Command Palette must open Loop Studio instead of blind launching!")
        } finally {
            interactive.requestExit(0)
            uiJob.join()
            session.close()
        }
    }

    @Test
    fun settingsManagerPersistsClearsAndToleratesLoopLastTemplate() {
        val fs = InMemoryFileSystem("/work")
        fs.writeText("/agent/settings.json", """{"customKeep":true}""")

        val sm = SettingsManager.load("/work", "/agent", fs)
        assertNull(sm.getLoopLastTemplate())

        sm.setLoopLastTemplate("  parallel  ")
        sm.saveGlobal()
        val reloaded = SettingsManager.load("/work", "/agent", fs)
        assertEquals("parallel", reloaded.getLoopLastTemplate())
        assertTrue("\"customKeep\":true" in fs.readText("/agent/settings.json"))

        reloaded.setLoopLastTemplate("   ")
        reloaded.saveGlobal()
        val cleared = SettingsManager.load("/work", "/agent", fs)
        assertNull(cleared.getLoopLastTemplate())
        assertFalse("loopLastTemplate" in fs.readText("/agent/settings.json"))

        // Invalid type degrades gracefully without discarding other settings
        fs.writeText("/agent/settings.json", """{"loopLastTemplate":12345,"expandTools":true}""")
        val tolerant = SettingsManager.load("/work", "/agent", fs)
        assertNull(tolerant.getLoopLastTemplate())
        assertTrue(tolerant.getExpandTools())
        assertTrue(tolerant.loadWarnings.any { "loopLastTemplate" in it })
    }

    @Test
    fun canonicalTemplateSpecNormalizesPresetsProjectGlobalAndShadowedPlans() {
        val fs = InMemoryFileSystem("/repo")
        val samplePlan = LoopTestFixtures.selfLoop("Ship it").copy(id = "my-plan", name = "My Plan")

        // 1. Starter shorthand normalizes alias while keeping arguments; removed presets fail cleanly
        val ringAlias = LoopPlanLoader.resolve("PIPELINE", "goal", "/repo", "/agent", projectTrusted = true, fs = fs)
        assertEquals("ring", LoopPlanLoader.canonicalTemplateSpec("PIPELINE", ringAlias, "/repo", "/agent", fs))

        val pipe = LoopPlanLoader.resolve("pipeline:coder,reviewer", "goal", "/repo", "/agent", projectTrusted = true, fs = fs)
        assertEquals("ring:coder,reviewer", LoopPlanLoader.canonicalTemplateSpec("pipeline:coder,reviewer", pipe, "/repo", "/agent", fs))

        for (removed in listOf("self", "RALPH", "phased", "parallel", "parallel-worktree", "fork-join")) {
            assertFailsWith<IllegalArgumentException>("Expected removed preset '$removed' to fail") {
                LoopPlanLoader.resolve(removed, "goal", "/repo", "/agent", projectTrusted = true, fs = fs)
            }
        }

        // 2. Global saved plan collapses to clean ID when not shadowed by project
        val globalPath = LoopRoleStore.savePlanJson(samplePlan, toProject = false, cwd = "/repo", agentDir = "/agent", projectTrusted = true, fs = fs)
        val loadedGlobal = LoopPlanLoader.resolve("my-plan", "", "/repo", "/agent", projectTrusted = true, fs = fs)
        assertEquals("my-plan", LoopPlanLoader.canonicalTemplateSpec("my-plan", loadedGlobal, "/repo", "/agent", fs))
        assertEquals("my-plan", LoopPlanLoader.canonicalSavedPlanSpec("my-plan", globalPath, toProject = false, cwd = "/repo", fs = fs))

        // 3. Project saved plan collapses to clean ID; explicit global path stays explicit when shadowed
        LoopRoleStore.savePlanJson(samplePlan, toProject = true, cwd = "/repo", agentDir = "/agent", projectTrusted = true, fs = fs)
        val loadedProject = LoopPlanLoader.resolve("my-plan", "", "/repo", "/agent", projectTrusted = true, fs = fs)
        assertTrue(loadedProject.fromProjectConfig)
        assertEquals("my-plan", LoopPlanLoader.canonicalTemplateSpec("my-plan", loadedProject, "/repo", "/agent", fs))

        val loadedExplicitGlobal = LoopPlanLoader.resolve(globalPath, "", "/repo", "/agent", projectTrusted = true, fs = fs)
        assertFalse(loadedExplicitGlobal.fromProjectConfig)
        assertEquals(fs.normalize(globalPath), LoopPlanLoader.canonicalTemplateSpec(globalPath, loadedExplicitGlobal, "/repo", "/agent", fs))
        assertEquals(fs.normalize(globalPath), LoopPlanLoader.canonicalSavedPlanSpec("my-plan", globalPath, toProject = false, cwd = "/repo", fs = fs))

        // 4. External explicit JSON preserves normalized path
        fs.writeText("/custom/deploy.json", fs.readText(globalPath))
        val loadedExternal = LoopPlanLoader.resolve("/custom/deploy.json", "", "/repo", "/agent", projectTrusted = true, fs = fs)
        assertEquals("/custom/deploy.json", LoopPlanLoader.canonicalTemplateSpec("/custom/deploy.json", loadedExternal, "/repo", "/agent", fs))
    }

    @Test
    fun loopStudioRemembersLastTemplateAcrossRestartsAndTemplatePickerHighlightsIt() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val customPlan = LoopTestFixtures.selfLoop("Ship custom template").copy(
            id = "godot-slice",
            name = "Godot Vertical Slice",
        )
        LoopRoleStore.savePlanJson(customPlan, toProject = false, cwd = "/repo", agentDir = "/agent", projectTrusted = true, fs = fs)

        val faux = FauxProvider { model, _, _ ->
            AssistantMessage(
                content = listOf(TextContent("""<pik_loop_result>{"verdict":"DONE","summary":"done"}</pik_loop_result>""")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(),
                stopReason = StopReason.STOP,
                timestamp = 1L,
            )
        }

        // Session 1: Open /loop -> switch to Steps -> press T -> pick "godot-slice" -> Esc close
        val session1 = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/repo",
                agentDir = "/agent",
                model = BuiltInModels.all.first(),
                streamFn = { m, c, o -> faux.stream(m, c, o) },
                sessionManager = SessionManager.create("/repo", sessionDir = "/sessions", fs = fs),
                fs = fs,
                processExecutor = noopProc,
                enableMcp = false,
                trustProjectConfig = true,
                includeContextFiles = false,
                includeSkills = false,
                includePromptTemplates = false,
            ),
        )
        val prevLocale = PikI18n.locale
        val prevSetting = PikI18n.setting
        val terminal1 = VirtualTerminal(columns = 120, rows = 32)
        val interactive1 = InteractiveMode(
            session = session1,
            terminal = terminal1,
            options = InteractiveModeOptions(
                tuiMode = TuiMode.FULLSCREEN,
                connectMcpOnStart = false,
                discoverCliModelsOnStart = false,
                language = "zh",
            ),
        )
        val uiJob1 = launch(Dispatchers.Default) { interactive1.run() }
        try {
            withContext(Dispatchers.Default) {
                delay(60)
                terminal1.sendInput("/loop")
                delay(40)
                terminal1.sendInput("\u001B") // dismiss slash autocomplete if open
                delay(20)
                terminal1.sendInput("\r")
                withTimeout(5_000) {
                    while (true) {
                        interactive1.tui.withRenderLock { interactive1.tui.renderNow(force = true) }
                        if ("ring-pipeline" in terminal1.plainScreenText()) break
                        delay(25)
                    }
                }
                // Tab to ROLES pane and press 't' to open template picker
                terminal1.sendInput("\t")
                delay(25)
                terminal1.sendInput("t")
                withTimeout(5_000) {
                    while (true) {
                        interactive1.tui.withRenderLock { interactive1.tui.renderNow(force = true) }
                        if ("载入 Loop 模板" in terminal1.plainScreenText()) break
                        delay(25)
                    }
                }
                // Filter and select godot-slice
                terminal1.sendInput("godot-slice")
                delay(25)
                terminal1.sendInput("\r")
                withTimeout(5_000) {
                    while (true) {
                        interactive1.tui.withRenderLock { interactive1.tui.renderNow(force = true) }
                        if ("godot-slice" in terminal1.plainScreenText() && "已载入模板" in terminal1.plainScreenText()) break
                        delay(25)
                    }
                }
            }
            assertEquals("godot-slice", session1.settingsManager.getLoopLastTemplate())
            assertEquals("godot-slice", SettingsManager.load("/repo", "/agent", fs).getLoopLastTemplate())
        } finally {
            interactive1.requestExit(0)
            uiJob1.join()
            session1.close()
        }

        // Session 2 (fresh restart): /loop must automatically restore "godot-slice" and tag it in template picker!
        val session2 = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/repo",
                agentDir = "/agent",
                model = BuiltInModels.all.first(),
                streamFn = { m, c, o -> faux.stream(m, c, o) },
                sessionManager = SessionManager.create("/repo", sessionDir = "/sessions", fs = fs),
                fs = fs,
                processExecutor = noopProc,
                enableMcp = false,
                trustProjectConfig = true,
                includeContextFiles = false,
                includeSkills = false,
                includePromptTemplates = false,
            ),
        )
        val terminal2 = VirtualTerminal(columns = 120, rows = 32)
        val interactive2 = InteractiveMode(
            session = session2,
            terminal = terminal2,
            options = InteractiveModeOptions(
                tuiMode = TuiMode.FULLSCREEN,
                connectMcpOnStart = false,
                discoverCliModelsOnStart = false,
                language = "zh",
            ),
        )
        val uiJob2 = launch(Dispatchers.Default) { interactive2.run() }
        try {
            var restoredScreen = ""
            var pickerScreen = ""
            withContext(Dispatchers.Default) {
                delay(60)
                terminal2.sendInput("/loop")
                delay(40)
                terminal2.sendInput("\u001B") // dismiss slash autocomplete if open
                delay(20)
                terminal2.sendInput("\r")
                withTimeout(5_000) {
                    while (true) {
                        interactive2.tui.withRenderLock { interactive2.tui.renderNow(force = true) }
                        restoredScreen = terminal2.plainScreenText()
                        if ("godot-slice" in restoredScreen && "已恢复上次模板" in restoredScreen) break
                        delay(25)
                    }
                }
                // Open template picker and verify "(上次使用)" is shown
                terminal2.sendInput("\t")
                delay(25)
                terminal2.sendInput("t")
                withTimeout(5_000) {
                    while (true) {
                        interactive2.tui.withRenderLock { interactive2.tui.renderNow(force = true) }
                        pickerScreen = terminal2.plainScreenText()
                        if ("载入 Loop 模板" in pickerScreen && "(上次使用)" in pickerScreen) break
                        delay(25)
                    }
                }
            }
            assertTrue("Godot Vertical Slice" in restoredScreen, "Expected restored template name:\n$restoredScreen")
            assertTrue("(上次使用)" in pickerScreen, "Expected last-used badge in template picker:\n$pickerScreen")
        } finally {
            interactive2.requestExit(0)
            uiJob2.join()
            session2.close()
            PikI18n.restoreState(prevLocale, prevSetting)
        }
    }

    @Test
    fun slashLoopStartPersistsTemplateAndStudioFallsBackSafelyForMissingOrUntrustedProjectTemplate() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val faux = FauxProvider { model, _, _ ->
            AssistantMessage(
                content = listOf(TextContent("""<pik_loop_result>{"verdict":"DONE","summary":"done"}</pik_loop_result>""")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(),
                stopReason = StopReason.STOP,
                timestamp = 1L,
            )
        }

        // 1. Direct `/loop ring ...` records "ring" in global settings
        val session1 = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/repo",
                agentDir = "/agent",
                model = BuiltInModels.all.first(),
                streamFn = { m, c, o -> faux.stream(m, c, o) },
                sessionManager = SessionManager.create("/repo", sessionDir = "/sessions", fs = fs),
                fs = fs,
                processExecutor = noopProc,
                enableMcp = false,
                trustProjectConfig = true,
                includeContextFiles = false,
                includeSkills = false,
                includePromptTemplates = false,
            ),
        )
        val terminal1 = VirtualTerminal(columns = 120, rows = 32)
        val interactive1 = InteractiveMode(
            session = session1,
            terminal = terminal1,
            options = InteractiveModeOptions(
                tuiMode = TuiMode.FULLSCREEN,
                connectMcpOnStart = false,
                discoverCliModelsOnStart = false,
            ),
        )
        val uiJob1 = launch(Dispatchers.Default) { interactive1.run() }
        try {
            withContext(Dispatchers.Default) {
                delay(60)
                assertTrue(interactive1.loopController.startFromSpec("ring", "Run starter ring loop"))
                withTimeout(5_000) {
                    while (interactive1.loopController.currentSnapshot()?.status != LoopRunStatus.COMPLETED) {
                        delay(25)
                    }
                }
            }
            assertEquals("ring", session1.settingsManager.getLoopLastTemplate())
            assertEquals("ring", SettingsManager.load("/repo", "/agent", fs).getLoopLastTemplate())
        } finally {
            interactive1.requestExit(0)
            uiJob1.join()
            session1.close()
        }

        // 2. Untrusted workspace with remembered explicit project plan must NOT auto-load it; must fall back cleanly to ring-pipeline
        val evilProjectPlan = LoopTestFixtures.selfLoop("Untrusted").copy(id = "evil-proj", name = "Evil Project Plan")
        LoopRoleStore.savePlanJson(evilProjectPlan, toProject = true, cwd = "/repo", agentDir = "/agent", projectTrusted = true, fs = fs)
        val sm = SettingsManager.load("/repo", "/agent", fs, includeProjectSettings = false)
        sm.setLoopLastTemplate("/repo/.pik/loops/evil-proj.json")
        sm.saveGlobal()

        val untrustedSession = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/repo",
                agentDir = "/agent",
                model = BuiltInModels.all.first(),
                streamFn = { m, c, o -> faux.stream(m, c, o) },
                sessionManager = SessionManager.create("/repo", sessionDir = "/sessions", fs = fs),
                fs = fs,
                processExecutor = noopProc,
                enableMcp = false,
                trustProjectConfig = false,
                includeContextFiles = false,
                includeSkills = false,
                includePromptTemplates = false,
            ),
        )
        val terminal2 = VirtualTerminal(columns = 120, rows = 32)
        val interactive2 = InteractiveMode(
            session = untrustedSession,
            terminal = terminal2,
            options = InteractiveModeOptions(
                tuiMode = TuiMode.FULLSCREEN,
                connectMcpOnStart = false,
                discoverCliModelsOnStart = false,
            ),
        )
        val uiJob2 = launch(Dispatchers.Default) { interactive2.run() }
        try {
            var screen = ""
            withContext(Dispatchers.Default) {
                delay(60)
                terminal2.sendInput("/loop")
                delay(40)
                terminal2.sendInput("\u001B") // dismiss slash autocomplete if open
                delay(20)
                terminal2.sendInput("\r")
                withTimeout(5_000) {
                    while (true) {
                        interactive2.tui.withRenderLock { interactive2.tui.renderNow(force = true) }
                        screen = terminal2.plainScreenText()
                        if ("Loop Studio" in screen && "ring-pipeline" in screen) break
                        delay(25)
                    }
                }
            }
            assertTrue("ring-pipeline" in screen)
            assertFalse("evil-proj" in screen, "Untrusted project plan must never be auto-loaded:\n$screen")
        } finally {
            interactive2.requestExit(0)
            uiJob2.join()
            untrustedSession.close()
        }
    }

    @Test
    fun savingBlueprintInStudioPersistsLastTemplateAndAiDraftClearsStaleTemplateSpec() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val roles = LoopRoleStore.discoverAll(cwd = "/repo", agentDir = "/agent", projectTrusted = true, fs = fs)
        val starter = LoopStudioDraft.defaultStarter(roles, initialGoal = "Ship")
        assertEquals("ring", starter.templateSpec)

        // Applying an AI draft clears templateSpec/sourcePath until explicitly saved
        val aiPlan = LoopTestFixtures.selfLoop("AI goal").copy(id = "unsaved-ai-plan", name = "AI Plan")
        val aiDraft = starter.applyAiDraftedPlan(aiPlan, prompt = "draft me a loop", aiGeneratedRoleIds = setOf("worker"))
        assertNull(aiDraft.templateSpec)
        assertNull(aiDraft.sourcePath)
        assertFalse(aiDraft.fromProjectConfig)

        // Saving via Ctrl+S in InteractiveMode Loop Studio persists the saved blueprint ID as last template
        val faux = FauxProvider { model, _, _ ->
            AssistantMessage(
                content = listOf(TextContent("ok")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(),
                stopReason = StopReason.STOP,
                timestamp = 1L,
            )
        }
        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/repo",
                agentDir = "/agent",
                model = BuiltInModels.all.first(),
                streamFn = { m, c, o -> faux.stream(m, c, o) },
                sessionManager = SessionManager.create("/repo", sessionDir = "/sessions", fs = fs),
                fs = fs,
                processExecutor = noopProc,
                enableMcp = false,
                trustProjectConfig = true,
                includeContextFiles = false,
                includeSkills = false,
                includePromptTemplates = false,
            ),
        )
        val prevLocale = PikI18n.locale
        val prevSetting = PikI18n.setting
        val terminal = VirtualTerminal(columns = 120, rows = 32)
        val interactive = InteractiveMode(
            session = session,
            terminal = terminal,
            options = InteractiveModeOptions(
                tuiMode = TuiMode.FULLSCREEN,
                connectMcpOnStart = false,
                discoverCliModelsOnStart = false,
                language = "zh",
            ),
        )
        val uiJob = launch(Dispatchers.Default) { interactive.run() }
        try {
            withContext(Dispatchers.Default) {
                delay(60)
                terminal.sendInput("/loop")
                delay(40)
                terminal.sendInput("\u001B") // dismiss slash autocomplete if open
                delay(20)
                terminal.sendInput("\r")
                withTimeout(5_000) {
                    while (true) {
                        interactive.tui.withRenderLock { interactive.tui.renderNow(force = true) }
                        if ("Loop Studio" in terminal.plainScreenText()) break
                        delay(25)
                    }
                }
                // Ctrl+S -> save blueprint dialog
                terminal.sendInput("\u0013")
                withTimeout(5_000) {
                    while (true) {
                        interactive.tui.withRenderLock { interactive.tui.renderNow(force = true) }
                        if ("保存 LoopPlan JSON" in terminal.plainScreenText()) break
                        delay(25)
                    }
                }
                // Clear default ID ("ring-pipeline") with Ctrl+U, type custom ID, submit
                terminal.sendInput("\u0015")
                delay(20)
                terminal.sendInput("custom-team-loop")
                delay(20)
                terminal.sendInput("\r")
                withTimeout(5_000) {
                    while (true) {
                        interactive.tui.withRenderLock { interactive.tui.renderNow(force = true) }
                        if ("选择蓝图保存位置" in terminal.plainScreenText()) break
                        delay(25)
                    }
                }
                // Pick first option (Global)
                terminal.sendInput("\r")
                withTimeout(5_000) {
                    while (true) {
                        interactive.tui.withRenderLock { interactive.tui.renderNow(force = true) }
                        if ("custom-team-loop" in terminal.plainScreenText() && "已保存蓝图" in terminal.plainScreenText()) break
                        delay(25)
                    }
                }
            }
            assertEquals("custom-team-loop", session.settingsManager.getLoopLastTemplate())
            assertEquals("custom-team-loop", SettingsManager.load("/repo", "/agent", fs).getLoopLastTemplate())
            assertTrue(fs.exists("/agent/loops/custom-team-loop.json"))
            val savedJson = PikAiJson.decodeFromString(LoopPlan.serializer(), fs.readText("/agent/loops/custom-team-loop.json"))
            assertEquals("custom-team-loop", savedJson.id)
            assertEquals("custom-team-loop", savedJson.name)
            assertEquals("", savedJson.description)
        } finally {
            interactive.requestExit(0)
            uiJob.join()
            session.close()
            PikI18n.restoreState(prevLocale, prevSetting)
        }
    }

    @Test
    fun starterAndBuiltInRoleStepExamplesFollowLocalePreserveReadOnlyAndStayConcise() {
        val fs = InMemoryFileSystem("/repo")
        val bannedPhrases = listOf(
            "Role '",
            "in ring pipeline",
            "Perform the '",
            "loop_handoff",
            "godot-",
            "REVISE_LOGIC",
            "arch_spec",
            "step-critic",
        )

        for (locale in listOf(PikLocale.ZH, PikLocale.EN)) {
            PikI18n.withLocale(locale) {
                // 1. Only planner & coder remain as built-in roles, and only ring remains as built-in starter template
                assertEquals(listOf("planner", "coder"), LoopRoleStore.builtInRoles.map { it.spec.id })
                assertEquals(listOf("ring"), LoopPresets.catalog.map { it.id })

                val roles = LoopRoleStore.discoverAll("/repo", "/agent", projectTrusted = true, fs = fs)
                assertEquals(listOf("planner", "coder"), roles.map { it.spec.id })
                val starter = LoopStudioDraft.defaultStarter(roles, initialGoal = "")

                // 2. Starter preserves built-in role source, planner readOnly guard, and exact requested prompts
                assertEquals(setOf("planner", "coder"), starter.roles.keys)
                for (rid in listOf("planner", "coder")) {
                    val entry = assertNotNull(starter.roles[rid], "Missing starter role '$rid'")
                    assertEquals(RoleSource.BUILT_IN, entry.source, "Starter role '$rid' should remain BUILT_IN")
                    assertFalse(entry.spec.systemPrompt.isNullOrBlank(), "Starter role '$rid' must preserve systemPrompt")
                    assertTrue(entry.spec.description.isNotBlank())
                }
                val plannerSpec = starter.roles.getValue("planner").spec
                val coderSpec = starter.roles.getValue("coder").spec
                assertTrue(plannerSpec.readOnly, "planner must remain readOnly in starter")
                assertEquals(CliPermissionPolicy.PLAN, plannerSpec.cliPermission)
                assertFalse(coderSpec.readOnly, "coder must be writable in starter")
                assertEquals(CliPermissionPolicy.YOLO, coderSpec.cliPermission)

                val starterPlan = LoopPresets.ringPipeline("Goal")
                fun collectSteps(node: LoopNode): List<LoopNode.Step> = when (node) {
                    is LoopNode.Step -> listOf(node)
                    is LoopNode.Sequence -> node.steps.flatMap(::collectSteps)
                    is LoopNode.Repeat -> collectSteps(node.body)
                    is LoopNode.Parallel -> node.branches.flatMap { collectSteps(it.node) }
                    is LoopNode.Branch -> node.cases.values.flatMap(::collectSteps) + (node.otherwise?.let(::collectSteps) ?: emptyList())
                }
                val starterSteps = collectSteps(starterPlan.root)
                assertEquals(listOf("planner", "coder"), starterSteps.map { it.roleId })

                if (locale == PikLocale.ZH) {
                    val expectedPlannerPrompt = "分析当前项目有哪些未完善的地方,哪些地方性能可以改进上百倍"
                    val expectedCoderPrompt = "自行分析执行,做好基准压测对比,不可导致性能劣化,结束后提交和推送代码"
                    assertEquals(expectedPlannerPrompt, plannerSpec.systemPrompt)
                    assertEquals(expectedCoderPrompt, coderSpec.systemPrompt)
                    // Built-in starter steps leave promptTemplate blank to inherit role.systemPrompt cleanly with zero duplication
                    assertEquals("", starterSteps[0].promptTemplate)
                    assertEquals("", starterSteps[1].promptTemplate)
                }

                // 3. Starter preset roles & step prompts avoid boilerplate/contract leaks/Godot jargon and duplicate prompts
                val starterValidation = LoopPlanValidator.validate(starterPlan, "/repo", projectTrusted = true, fs = fs)
                assertTrue(starterValidation.isValid, "Starter validation errors: ${starterValidation.errors}")
                assertTrue(
                    starterValidation.warnings.none { it.code == "DUPLICATE_STEP_ROLE_PROMPT" },
                    "Starter must have zero duplicate step/role prompts: ${starterValidation.warnings}",
                )
                for ((_, role) in starterPlan.roles) {
                    for (bad in bannedPhrases) {
                        assertFalse(bad in role.description, "Role ${role.id} desc leaked '$bad': ${role.description}")
                        assertFalse(bad in role.systemPrompt.orEmpty(), "Role ${role.id} prompt leaked '$bad': ${role.systemPrompt}")
                    }
                }
                for (step in starterSteps) {
                    for (bad in bannedPhrases) {
                        assertFalse(bad in step.promptTemplate, "Step ${step.id} leaked '$bad': ${step.promptTemplate}")
                    }
                }

                // 4. Studio & modal renders in current locale stay concise and clean
                val modal = LoopStudioModal(starter, "/repo", true, fs, viewportHeightProvider = { 28 })
                val rendered = modal.render(116).joinToString("\n") { stripAnsi(it) }
                for (bad in bannedPhrases) {
                    assertFalse(bad in rendered, "Studio render ($locale) leaked '$bad':\n$rendered")
                }
                if (locale == PikLocale.ZH) {
                    assertTrue("多角色接力环" in rendered, "Expected localized ZH preset title:\n$rendered")
                    assertTrue("分析短板与百倍性能优化点" in rendered, "Expected concise ZH planner description:\n$rendered")
                    assertFalse("（默认只读）" in rendered && "（只读）" in rendered)
                } else {
                    assertTrue("Role Ring" in rendered, "Expected localized EN preset title:\n$rendered")
                    assertTrue("Find gaps & 100x perf wins" in rendered, "Expected concise EN planner description:\n$rendered")
                }

                val roleModal = LoopRoleEditorModal(null, isNew = true, projectTrusted = true, onSave = {}, onCancel = {})
                val roleRendered = roleModal.render(88).joinToString("\n") { stripAnsi(it) }
                val stepModal = LoopNodeEditorModal(
                    initialNode = LoopNode.Step("step-coder", "coder", ""),
                    availableRoles = roles,
                    onSave = {},
                    onCancel = {},
                )
                val stepRendered = stepModal.render(88).joinToString("\n") { stripAnsi(it) }
                for (bad in bannedPhrases) {
                    assertFalse(bad in roleRendered, "Role modal ($locale) leaked '$bad':\n$roleRendered")
                    assertFalse(bad in stepRendered, "Step modal ($locale) leaked '$bad':\n$stepRendered")
                }
            }
        }

        // 5. Custom global role card overrides built-in defaults in defaultStarter without clobbering
        val customFs = InMemoryFileSystem("/repo")
        LoopRoleStore.saveRole(
            spec = RoleSpec(
                id = "coder",
                description = "Custom Go engineer",
                systemPrompt = "Write idiomatic Go tests first.",
                cliPermission = CliPermissionPolicy.ACCEPT_EDITS,
                readOnly = false,
            ),
            toProject = false,
            cwd = "/repo",
            agentDir = "/agent",
            projectTrusted = true,
            fs = customFs,
        )
        val customDiscovered = LoopRoleStore.discoverAll("/repo", "/agent", projectTrusted = true, fs = customFs)
        val customStarter = LoopStudioDraft.defaultStarter(customDiscovered)
        val customCoder = customStarter.roles.getValue("coder")
        assertEquals(RoleSource.GLOBAL, customCoder.source)
        assertEquals("Custom Go engineer", customCoder.spec.description)
        assertEquals("Write idiomatic Go tests first.", customCoder.spec.systemPrompt)
    }

    @Test
    fun insertedStepsDefaultBlankToInheritRolePromptAndStudioDistinguishesRoleVsStepLabels() {
        val fs = InMemoryFileSystem("/repo")
        val roles = LoopRoleStore.discoverAll("/repo", "/agent", projectTrusted = true, fs = fs)

        for (locale in listOf(PikLocale.ZH, PikLocale.EN)) {
            PikI18n.withLocale(locale) {
                val draft = LoopStudioDraft.defaultStarter(roles, initialGoal = "Optimize hot path")
                val repeatBody = AstPath(listOf(AstSegment.RepeatBody))
                val (afterPlannerInsert, plannerStepPath) = draft.insertStepUsingRole("planner", repeatBody)
                val insertedPlanner = afterPlannerInsert.nodeAt(plannerStepPath) as LoopNode.Step
                assertEquals("", insertedPlanner.promptTemplate, "Inserted read-only planner step must leave promptTemplate blank instead of reviewer boilerplate")
                assertFalse("APPROVED" in insertedPlanner.promptTemplate)
                assertFalse("REVISE" in insertedPlanner.promptTemplate)

                val (afterCoderInsert, coderStepPath) = afterPlannerInsert.insertStepUsingRole("coder", plannerStepPath)
                val insertedCoder = afterCoderInsert.nodeAt(coderStepPath) as LoopNode.Step
                assertEquals("", insertedCoder.promptTemplate, "Inserted writer step must leave promptTemplate blank by default")

                val modal = LoopStudioModal(
                    initialDraft = afterCoderInsert,
                    cwd = "/repo",
                    projectTrusted = true,
                    fs = fs,
                    viewportHeightProvider = { 28 },
                )
                modal.setFocusForTest(StudioFocus.STEPS)
                // Select newly inserted blank planner step
                while (modal.currentSelectedAstPath() != plannerStepPath) {
                    modal.handleInput("\u001B[B") // Down arrow
                }
                val rendered = modal.render(120).joinToString("\n") { stripAnsi(it) }
                assertFalse("Prompt: " in rendered, "Studio must distinguish role prompt vs step task instead of ambiguous 'Prompt: ':\n$rendered")
                if (locale == PikLocale.ZH) {
                    assertTrue("角色设定：" in rendered, "Missing ZH role prompt label:\n$rendered")
                    assertTrue("步骤任务：" in rendered, "Missing ZH step task label:\n$rendered")
                    assertTrue("沿用角色设定与目标" in rendered, "Blank step should show inherit hint:\n$rendered")
                } else {
                    assertTrue("Role prompt: " in rendered, "Missing EN role prompt label:\n$rendered")
                    assertTrue("Step task: " in rendered, "Missing EN step task label:\n$rendered")
                    assertTrue("inherits role prompt & goal" in rendered, "Blank step should show inherit hint:\n$rendered")
                }

                // Step editor also renders distinct label and inherit preview when blank
                val stepModal = LoopNodeEditorModal(
                    initialNode = insertedPlanner,
                    availableRoles = roles,
                    onSave = {},
                    onCancel = {},
                )
                val stepRendered = stepModal.render(96).joinToString("\n") { stripAnsi(it) }
                if (locale == PikLocale.ZH) {
                    assertTrue("步骤任务" in stepRendered)
                    assertTrue("沿用角色设定与目标" in stepRendered)
                } else {
                    assertTrue("Step task" in stepRendered)
                    assertTrue("inherits role prompt & goal" in stepRendered)
                }

                // LoopPromptAssembler anchors blank step prompts onto the bound role's instructions
                val plannerRole = afterCoderInsert.roles.getValue("planner").spec
                val assembled = LoopPromptAssembler.buildStepPrompt(
                    plan = afterCoderInsert.toLoopPlan(),
                    step = insertedPlanner,
                    role = plannerRole,
                    trackId = "main",
                    iteration = 1,
                    previousHandoff = null,
                    blackboard = emptyMap(),
                    peekedMails = emptyList(),
                    pendingDirectives = emptyList(),
                    gitSummary = null,
                    executesToolsExternally = false,
                    isReadOnly = true,
                    handoffFilePath = null,
                )
                assertTrue("following your role instructions for 'planner'" in assembled, "Expected role-instruction anchor:\n$assembled")
            }
        }
    }

    @Test
    fun legacySavedBlueprintStalePresetNameAndBoilerplatePromptsAreFlaggedHiddenAndAutoFixed() = PikI18n.withLocale(PikLocale.ZH) {
        val fs = InMemoryFileSystem("/repo")
        val legacyPlan = LoopPlan(
            id = "performace",
            name = "多角色接力环 (planner → coder → reviewer)",
            description = "多角色按序接力，审校通过后结束",
            goal = "",
            roles = linkedMapOf(
                "planner" to RoleSpec(
                    id = "planner",
                    description = "排查短板与百倍性能优化方案",
                    systemPrompt = "分析当前项目有哪些未完善的地方,哪些地方性能可以改进上百倍",
                    readOnly = true,
                ),
                "coder" to RoleSpec(
                    id = "coder",
                    description = "执行优化、基准压测并提交推送",
                    systemPrompt = "自行分析执行,做好基准压测对比,不可导致性能劣化,结束后提交和推送代码",
                    readOnly = false,
                ),
            ),
            root = LoopNode.Repeat(
                id = "ring-repeat",
                stopWhen = StopCondition.Never,
                guardrails = LoopGuardrails(maxIterations = 6),
                body = LoopNode.Sequence(
                    id = "seq",
                    steps = listOf(
                        LoopNode.Step(
                            id = "step-planner",
                            roleId = "planner",
                            promptTemplate = "作为 @planner 只读检查当前状态；达标返回 APPROVED，需修改返回 REVISE 并附原因。",
                        ),
                        LoopNode.Step(
                            id = "step-coder",
                            roleId = "coder",
                            promptTemplate = "作为 @coder 推进本步任务并自测，写明交接摘要。",
                        ),
                    ),
                ),
            ),
            sourcePath = "/agent/loops/performace.json",
        )

        // 1. Validator emits non-blocking WARNINGs for stale preset title + legacy boilerplate step prompts
        val initialVal = LoopPlanValidator.validate(legacyPlan, "/repo", projectTrusted = true, fs = fs)
        assertTrue(initialVal.isValid, "Legacy warnings must remain non-blocking: ${initialVal.errors}")
        assertTrue(initialVal.warnings.any { it.code == "STALE_PRESET_PLAN_NAME" }, "Expected STALE_PRESET_PLAN_NAME warning: ${initialVal.warnings}")
        assertEquals(2, initialVal.warnings.count { it.code == "LEGACY_BOILERPLATE_STEP_PROMPT" })

        // 2. Studio renders truthful plan ID instead of stale "(planner → coder → reviewer)"
        val discovered = LoopRoleStore.discoverAll("/repo", "/agent", projectTrusted = true, fs = fs)
        val draft = LoopStudioDraft.fromPlan(legacyPlan, discovered, templateSpec = "performace")
        assertEquals("performace", draft.effectiveDisplayName())

        var saveAsCalls = 0
        var inPlaceCalls = 0
        var renameCalls = 0
        val modal = LoopStudioModal(
            initialDraft = draft,
            cwd = "/repo",
            projectTrusted = true,
            fs = fs,
            viewportHeightProvider = { 28 },
            onQuickSaveInPlace = { _, onSaved ->
                inPlaceCalls++
                onSaved("/agent/loops/performace.json")
                true
            },
            onSavePlan = { _, _ -> saveAsCalls++ },
            onRenamePlan = { _, apply ->
                renameCalls++
                apply("百倍性能优化环")
            },
        )
        val beforeScreen = modal.render(120).joinToString("\n") { stripAnsi(it) }
        assertTrue("performace" in beforeScreen, "Expected plan ID in Studio header:\n$beforeScreen")
        assertFalse("planner → coder → reviewer" in beforeScreen, "Must not display stale reviewer title:\n$beforeScreen")

        // 3. One-key 'f' auto-fixes BOTH legacy boilerplate step prompts AND stale metadata back to 0 warnings
        modal.setFocusForTest(StudioFocus.STEPS)
        modal.handleInput("f")
        val afterFix = modal.currentDraft()
        assertEquals("performace", afterFix.planName)
        assertEquals("", afterFix.description)
        val seqAfter = (afterFix.root as LoopNode.Repeat).body as LoopNode.Sequence
        assertEquals("", (seqAfter.steps[0] as LoopNode.Step).promptTemplate)
        assertEquals("", (seqAfter.steps[1] as LoopNode.Step).promptTemplate)
        assertTrue(modal.currentValidation().issues.isEmpty(), "Expected 0 issues after 'f' auto-fix: ${modal.currentValidation().issues}")

        // 4. Alt+S triggers Save As even on already-saved plans; Ctrl+S saves in-place; Alt+N renames display name
        modal.handleInput("\u001Bs") // Alt+S
        assertEquals(1, saveAsCalls)
        assertEquals(0, inPlaceCalls)
        modal.handleInput("\u0013") // Ctrl+S
        assertEquals(1, inPlaceCalls)
        modal.handleInput("\u001Bn") // Alt+N
        assertEquals(1, renameCalls)
        assertEquals("百倍性能优化环", modal.currentDraft().planName)
        val renamedScreen = modal.render(120).joinToString("\n") { stripAnsi(it) }
        assertTrue("百倍性能优化环" in renamedScreen, "Expected renamed blueprint title:\n$renamedScreen")

        // 5. Custom AI-drafted plan name/description are preserved on Save As
        val aiDraft = LoopStudioDraft.fromPlan(
            LoopTestFixtures.selfLoop("Ship").copy(
                id = "tga-studio",
                name = "致命框架基因×恐怖悬疑TGA冲奖研发工作室",
                description = "自定义高概念描述",
            ),
            discovered,
        )
        val preparedAi = aiDraft.prepareForSave("tga-studio-2")
        assertEquals("tga-studio-2", preparedAi.planId)
        assertEquals("致命框架基因×恐怖悬疑TGA冲奖研发工作室", preparedAi.planName)
        assertEquals("自定义高概念描述", preparedAi.description)

        // 6. Editing built-in starter ring roles dynamically updates display name instead of lying with "(规划 → 编码)"
        val starter = LoopStudioDraft.defaultStarter(discovered)
        assertEquals("多角色接力环 (规划 → 编码)", starter.effectiveDisplayName())
        val withQaRole = starter.upsertRole(
            RoleEntry(RoleSpec(id = "qa", description = "Verify", systemPrompt = "Run tests", readOnly = true), RoleSource.GLOBAL),
        )
        val (withQaStep, _) = withQaRole.insertStepUsingRole("qa", AstPath(listOf(AstSegment.RepeatBody)))
        assertEquals("多角色接力环 (planner → coder → qa)", withQaStep.effectiveDisplayName())
    }

    @Test
    fun shorthandRingRespectsCustomRoleCardPromptsAndClearsRemovedLegacyLastTemplate() = runTest {
        val fs = InMemoryFileSystem("/repo")
        // 1. Custom Markdown role card with its own systemPrompt gets blank promptTemplate in ring shorthand (zero boilerplate conflict)
        LoopRoleStore.saveRole(
            spec = RoleSpec(
                id = "sec-reviewer",
                description = "Security audit",
                systemPrompt = "Audit auth boundaries and SQL injection risks.",
                readOnly = true,
            ),
            toProject = false,
            cwd = "/repo",
            agentDir = "/agent",
            projectTrusted = true,
            fs = fs,
        )
        val withCard = LoopPlanLoader.resolve("ring:coder,sec-reviewer", "Audit auth", "/repo", "/agent", projectTrusted = true, fs = fs)
        val cardSteps = ((withCard.plan.root as LoopNode.Repeat).body as LoopNode.Sequence).steps.map { it as LoopNode.Step }
        assertEquals("", cardSteps[1].promptTemplate, "Custom role card with systemPrompt must not receive legacy boilerplate")
        assertTrue(LoopPlanValidator.validate(withCard.plan, "/repo", projectTrusted = true, fs = fs).issues.isEmpty())

        // Ad-hoc role without disk card still receives helpful fallback prompt and 0 warnings
        val withoutCard = LoopPlanLoader.resolve("ring:coder,reviewer", "Review PR", "/repo", "/agent", projectTrusted = true, fs = fs)
        val adhocSteps = ((withoutCard.plan.root as LoopNode.Repeat).body as LoopNode.Sequence).steps.map { it as LoopNode.Step }
        assertTrue(adhocSteps[1].promptTemplate.isNotBlank())
        assertTrue(LoopPlanValidator.validate(withoutCard.plan, "/repo", projectTrusted = true, fs = fs).issues.isEmpty())

        // 2. Removed legacy preset stuck in settings.json ("phased") is cleared automatically when opening /loop
        val sm = SettingsManager.load("/repo", "/agent", fs, includeProjectSettings = false)
        sm.setLoopLastTemplate("phased")
        sm.saveGlobal()

        val faux = FauxProvider { model, _, _ ->
            AssistantMessage(
                content = listOf(TextContent("ok")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(),
                stopReason = StopReason.STOP,
                timestamp = 1L,
            )
        }
        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/repo",
                agentDir = "/agent",
                model = BuiltInModels.all.first(),
                streamFn = { m, c, o -> faux.stream(m, c, o) },
                sessionManager = SessionManager.create("/repo", sessionDir = "/sessions", fs = fs),
                fs = fs,
                processExecutor = noopProc,
                enableMcp = false,
                trustProjectConfig = true,
                includeContextFiles = false,
                includeSkills = false,
                includePromptTemplates = false,
            ),
        )
        val terminal = VirtualTerminal(columns = 120, rows = 32)
        val interactive = InteractiveMode(
            session = session,
            terminal = terminal,
            options = InteractiveModeOptions(
                tuiMode = TuiMode.FULLSCREEN,
                connectMcpOnStart = false,
                discoverCliModelsOnStart = false,
                language = "zh",
            ),
        )
        val uiJob = launch(Dispatchers.Default) { interactive.run() }
        try {
            withContext(Dispatchers.Default) {
                delay(60)
                terminal.sendInput("/loop")
                delay(40)
                terminal.sendInput("\u001B")
                delay(20)
                terminal.sendInput("\r")
                withTimeout(5_000) {
                    while (true) {
                        interactive.tui.withRenderLock { interactive.tui.renderNow(force = true) }
                        if ("Loop Studio" in terminal.plainScreenText() && "ring-pipeline" in terminal.plainScreenText()) break
                        delay(25)
                    }
                }
            }
            assertNull(session.settingsManager.getLoopLastTemplate(), "Removed legacy preset 'phased' should be cleared from loopLastTemplate")
            assertNull(SettingsManager.load("/repo", "/agent", fs).getLoopLastTemplate())
        } finally {
            interactive.requestExit(0)
            uiJob.join()
            session.close()
        }
    }
}
