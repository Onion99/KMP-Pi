package dev.pi.coding.loop

import dev.pi.ai.api.FauxProvider
import dev.pi.ai.model.AssistantMessage
import dev.pi.ai.model.BuiltInModels
import dev.pi.ai.model.ModelRegistry
import dev.pi.ai.model.StopReason
import dev.pi.ai.model.TextContent
import dev.pi.ai.model.ToolCall
import dev.pi.ai.model.ToolResultMessage
import dev.pi.ai.model.Usage
import dev.pi.ai.model.UserMessage
import dev.pi.ai.util.contentText
import dev.pi.coding.platform.defaultFileSystem
import dev.pi.coding.platform.defaultProcessExecutor
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LoopWorktreeJvmTest {

    @Test
    fun realGitWorktreeIsolatesWriterAndFollowTrackLetsReadOnlyAuditorSeeChanges() = runBlocking {
        val fs = defaultFileSystem()
        val proc = defaultProcessExecutor()
        val tempRoot = Files.createTempDirectory("pi-loop-wt-test-").toAbsolutePath().toString()
        val repoDir = fs.resolve(tempRoot, "repo")
        val sessionsDir = fs.resolve(tempRoot, "sessions")
        fs.mkdirs(repoDir)
        fs.mkdirs(sessionsDir)

        try {
            // Initialize real git repository with one initial commit
            assertEquals(0, proc.execute("git init", repoDir).exitCode)
            fs.writeText(fs.resolve(repoDir, "README.md"), "initial\n")
            assertEquals(0, proc.execute("git add -A", repoDir).exitCode)
            assertEquals(
                0,
                proc.execute("git -c user.name=test -c user.email=test@local commit -m \"init\"", repoDir).exitCode,
            )

            var auditorSawWorktreeFile = false
            var coderCalled = false

            val faux = FauxProvider { model, ctx, _ ->
                val prompt = ctx.messages.filterIsInstance<UserMessage>().joinToString("\n") { contentText(it.content) }
                val hasToolResult = ctx.messages.any { it is ToolResultMessage }
                when {
                    """role="coder"""" in prompt && !hasToolResult -> {
                        coderCalled = true
                        AssistantMessage(
                            content = listOf(
                                ToolCall(
                                    id = "wt-write-1",
                                    name = "write",
                                    arguments = buildJsonObject {
                                        put("path", "feature.txt")
                                        put("content", "created inside worktree\n")
                                    },
                                ),
                            ),
                            api = model.api,
                            provider = model.provider,
                            model = model.id,
                            usage = Usage(input = 50, output = 20, totalTokens = 70),
                            stopReason = StopReason.TOOL_USE,
                            timestamp = 1L,
                        )
                    }
                    """role="coder"""" in prompt -> {
                        AssistantMessage(
                            content = listOf(
                                TextContent(
                                    """<pi_loop_result>{"verdict":"DONE","summary":"Wrote feature.txt","mailChannel":"review_queue","mailMessage":"Check feature.txt"}</pi_loop_result>""",
                                ),
                            ),
                            api = model.api,
                            provider = model.provider,
                            model = model.id,
                            usage = Usage(input = 50, output = 20, totalTokens = 70),
                            stopReason = StopReason.STOP,
                            timestamp = 2L,
                        )
                    }
                    """role="auditor"""" in prompt && !hasToolResult -> {
                        // Auditor is FollowTrack(track-coder, readOnly=true) -> reads feature.txt from coder's worktree!
                        AssistantMessage(
                            content = listOf(
                                ToolCall(
                                    id = "wt-read-1",
                                    name = "read",
                                    arguments = buildJsonObject {
                                        put("path", "feature.txt")
                                    },
                                ),
                            ),
                            api = model.api,
                            provider = model.provider,
                            model = model.id,
                            usage = Usage(input = 40, output = 15, totalTokens = 55),
                            stopReason = StopReason.TOOL_USE,
                            timestamp = 3L,
                        )
                    }
                    else -> {
                        val toolText = ctx.messages.filterIsInstance<ToolResultMessage>().joinToString("\n") { contentText(it.content) }
                        if ("created inside worktree" in toolText) {
                            auditorSawWorktreeFile = true
                        }
                        AssistantMessage(
                            content = listOf(
                                TextContent("""<pi_loop_result>{"verdict":"DONE","summary":"Verified worktree file"}</pi_loop_result>"""),
                            ),
                            api = model.api,
                            provider = model.provider,
                            model = model.id,
                            usage = Usage(input = 40, output = 15, totalTokens = 55),
                            stopReason = StopReason.STOP,
                            timestamp = 4L,
                        )
                    }
                }
            }

            val host = LoopRuntimeHost.create(
                cwd = repoDir,
                agentDir = fs.resolve(tempRoot, "agent"),
                sessionDir = sessionsDir,
                fs = fs,
                processExecutor = proc,
                modelRegistry = ModelRegistry(),
                streamFn = { m, c, o -> faux.stream(m, c, o) },
                defaultModel = BuiltInModels.all.first(),
                trustProjectConfig = true,
                enableMcp = false,
                persistSessions = true,
            )

            // Use parallelDual with useWorktree = true (which pairs GitWorktree + FollowTrack)
            val basePlan = LoopPresets.parallelDual("Worktree test", maxIterations = 3, useWorktree = true)
            // Configure fast-forward merge & cleanup on success for full lifecycle verification
            val par = basePlan.root as LoopNode.Parallel
            val updatedBranches = par.branches.map { b ->
                val ws = b.workspace
                if (ws is WorkspaceBinding.GitWorktree) {
                    b.copy(
                        workspace = ws.copy(
                            commitEachStep = true,
                            mergePolicy = WorktreeMergePolicy.FAST_FORWARD_IF_CLEAN,
                            cleanupOnSuccess = true,
                        ),
                    )
                } else {
                    b
                }
            }
            val plan = basePlan.copy(root = par.copy(branches = updatedBranches))

            val handle = LoopOrchestrator.start(host, plan, LoopStartOptions(runId = "wt-real-1"), scope = this)
            val snap = handle.awaitCompletion()
            host.close()

            assertEquals(LoopRunStatus.COMPLETED, snap.status)
            assertTrue(coderCalled, "Coder must have run")
            assertTrue(auditorSawWorktreeFile, "Read-only FollowTrack auditor must see file written inside coder's git worktree!")
            // Fast-forward merge brought feature.txt into main repo cleanly
            val mergedFile = fs.resolve(repoDir, "feature.txt")
            assertTrue(fs.exists(mergedFile), "FAST_FORWARD_IF_CLEAN must merge worktree commit back to repoDir")
            assertEquals("created inside worktree", fs.readText(mergedFile).trim())
            // Main repo must stay completely clean (no .pi/loops pollution inside repoDir!)
            val gitStatus = proc.execute("git status --porcelain", repoDir)
            assertEquals("", gitStatus.output.trim(), "Loop ledger/worktrees must not pollute target git status")
        } finally {
            runCatching { java.io.File(tempRoot).deleteRecursively() }
        }
    }
}
