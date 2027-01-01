package dev.pik.coding.loop

import dev.pik.ai.api.FauxProvider
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.BuiltInModels
import dev.pik.ai.model.ModelRegistry
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ToolCall
import dev.pik.ai.model.ToolResultMessage
import dev.pik.ai.model.Usage
import dev.pik.ai.model.UserMessage
import dev.pik.ai.util.contentText
import dev.pik.coding.platform.defaultFileSystem
import dev.pik.coding.platform.defaultProcessExecutor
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
        val tempRoot = Files.createTempDirectory("pik-loop-wt-test-").toAbsolutePath().toString()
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
                                    """<pik_loop_result>{"verdict":"DONE","summary":"Wrote feature.txt","mailChannel":"review_queue","mailMessage":"Check feature.txt"}</pik_loop_result>""",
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
                                TextContent("""<pik_loop_result>{"verdict":"DONE","summary":"Verified worktree file"}</pik_loop_result>"""),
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
            val basePlan = LoopTestFixtures.parallelDual("Worktree test", maxIterations = 3, useWorktree = true)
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
            // Main repo must stay completely clean (no .pik/loops pollution inside repoDir!)
            val gitStatus = proc.execute("git status --porcelain", repoDir)
            assertEquals("", gitStatus.output.trim(), "Loop ledger/worktrees must not pollute target git status")
        } finally {
            runCatching { java.io.File(tempRoot).deleteRecursively() }
        }
    }

    @Test
    fun exportPatchToBlackboardCapturesCommittedAndUntrackedWithoutDuplicationAndPersistsToLedger(): Unit = runBlocking {
        val fs = defaultFileSystem()
        val proc = defaultProcessExecutor()
        val tempRoot = Files.createTempDirectory("pik-loop-patch-test-").toAbsolutePath().toString()
        val repoDir = fs.resolve(tempRoot, "repo")
        val sessionsDir = fs.resolve(tempRoot, "sessions")
        fs.mkdirs(repoDir)
        fs.mkdirs(sessionsDir)

        try {
            assertEquals(0, proc.execute("git init", repoDir).exitCode)
            fs.writeText(fs.resolve(repoDir, "README.md"), "base line\n")
            assertEquals(0, proc.execute("git add -A", repoDir).exitCode)
            assertEquals(
                0,
                proc.execute("git -c user.name=test -c user.email=test@local commit -m \"init\"", repoDir).exitCode,
            )

            var stepRound = 0
            val faux = FauxProvider { model, ctx, _ ->
                val hasToolResult = ctx.messages.any { it is ToolResultMessage }
                if (!hasToolResult) {
                    stepRound++
                    if (stepRound == 1) {
                        AssistantMessage(
                            content = listOf(
                                ToolCall(
                                    id = "patch-w1",
                                    name = "write",
                                    arguments = buildJsonObject {
                                        put("path", "committed.txt")
                                        put("content", "committed content\n")
                                    },
                                ),
                            ),
                            api = model.api,
                            provider = model.provider,
                            model = model.id,
                            usage = Usage(input = 30, output = 15, totalTokens = 45),
                            stopReason = StopReason.TOOL_USE,
                            timestamp = 1L,
                        )
                    } else {
                        AssistantMessage(
                            content = listOf(
                                ToolCall(
                                    id = "patch-w2",
                                    name = "write",
                                    arguments = buildJsonObject {
                                        put("path", "untracked.txt")
                                        put("content", "untracked content\n")
                                    },
                                ),
                            ),
                            api = model.api,
                            provider = model.provider,
                            model = model.id,
                            usage = Usage(input = 30, output = 15, totalTokens = 45),
                            stopReason = StopReason.TOOL_USE,
                            timestamp = 2L,
                        )
                    }
                } else {
                    val verdict = if (stepRound >= 2) "DONE" else "CONTINUE"
                    AssistantMessage(
                        content = listOf(TextContent("""<pik_loop_result>{"verdict":"$verdict","summary":"step $stepRound"}</pik_loop_result>""")),
                        api = model.api,
                        provider = model.provider,
                        model = model.id,
                        usage = Usage(input = 20, output = 10, totalTokens = 30),
                        stopReason = StopReason.STOP,
                        timestamp = 3L,
                    )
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

            // commitEachStep = false on final untracked? Set commitEachStep = true: step 1 commits committed.txt,
            // step 2 commits untracked.txt; AND let's verify baseCommitSha diff captures both!
            // Also test commitEachStep = false vs true: first test commitEachStep = true with committed.txt + README edit.
            val plan = LoopPlan(
                id = "export-patch-plan",
                goal = "Export worktree patch",
                roles = mapOf("writer" to RoleSpec("writer")),
                root = LoopNode.Parallel(
                    id = "par",
                    workspacePolicy = ParallelWorkspacePolicy.GIT_WORKTREE_PER_TRACK,
                    branches = listOf(
                        ParallelBranch(
                            trackId = "track-writer",
                            workspace = WorkspaceBinding.GitWorktree(
                                commitEachStep = true,
                                mergePolicy = WorktreeMergePolicy.EXPORT_PATCH_TO_BLACKBOARD,
                                cleanupOnSuccess = true,
                            ),
                            node = LoopNode.Repeat(
                                id = "rep",
                                stopWhen = StopCondition.VerdictEquals("DONE", fromStepId = "work"),
                                guardrails = LoopGuardrails(maxIterations = 3),
                                body = LoopNode.Step("work", "writer"),
                            ),
                        ),
                    ),
                ),
            )

            val snap = LoopOrchestrator.start(host, plan, LoopStartOptions(runId = "wt-patch-1"), scope = this).awaitCompletion()
            host.close()

            assertEquals(LoopRunStatus.COMPLETED, snap.status)
            val patch = snap.blackboard["worktree_patch_track-writer"]?.value.orEmpty()
            assertTrue("committed content" in patch, "Patch must include changes committed on worktree branch, got:\n$patch")
            assertTrue("untracked content" in patch, "Patch must include step 2 changes, got:\n$patch")
            // Verify zero duplication of hunks
            assertEquals(1, Regex("diff --git a/committed\\.txt").findAll(patch).count(), "Must not duplicate diffs:\n$patch")

            // Verify patch was persisted to ledger.jsonl so resume/replay retains it
            val store = LoopLedgerStore.forRun("wt-patch-1", repoDir, fs = fs, sessionDir = sessionsDir)
            assertEquals(patch, store.replayState().blackboard["worktree_patch_track-writer"]?.value)

            // Also verify commitEachStep = false captures staged + untracked files without duplication
            val wm = LoopWorkspaceManager("wt-patch-2", repoDir, fs.resolve(sessionsDir, "loops/wt-patch-2"), fs, proc)
            val allocated = wm.allocateSingle(
                trackId = "track-uncommitted",
                binding = WorkspaceBinding.GitWorktree(
                    commitEachStep = false,
                    mergePolicy = WorktreeMergePolicy.EXPORT_PATCH_TO_BLACKBOARD,
                    cleanupOnSuccess = true,
                ),
            )
            fs.writeText(fs.resolve(allocated.effectiveCwd, "README.md"), "modified staged line\n")
            assertEquals(0, proc.execute("git add README.md", allocated.effectiveCwd).exitCode)
            fs.writeText(fs.resolve(allocated.effectiveCwd, "brand_new.txt"), "hello untracked\n")
            val fin = wm.finalizeWorktree(allocated, succeeded = true)
            val uncommittedPatch = fin.patchText.orEmpty()
            assertTrue("modified staged line" in uncommittedPatch, "Must include staged README change:\n$uncommittedPatch")
            assertEquals(
                1,
                Regex("diff --git a/README\\.md").findAll(uncommittedPatch).count(),
                "Must NOT duplicate staged changes:\n$uncommittedPatch",
            )
            assertTrue("hello untracked" in uncommittedPatch, "Must include untracked new file:\n$uncommittedPatch")
            assertTrue("diff --git a/brand_new.txt b/brand_new.txt" in uncommittedPatch)
            // Cleanup uncommitted worktree directory cleanly
            runCatching { proc.execute("git worktree remove --force '${allocated.effectiveCwd.replace("'", "''")}'", repoDir) }
        } finally {
            runCatching { java.io.File(tempRoot).deleteRecursively() }
        }
    }

    @Test
    fun fastForwardMergeCommitsUncommittedWorktreeChangesAndRepeatUsesFreshBaseHead(): Unit = runBlocking {
        val fs = defaultFileSystem()
        val proc = defaultProcessExecutor()
        val tempRoot = Files.createTempDirectory("pik-loop-wt-ff-repeat-").toAbsolutePath().toString()
        val repoDir = fs.resolve(tempRoot, "repo")
        val sessionsDir = fs.resolve(tempRoot, "sessions")
        fs.mkdirs(repoDir)
        fs.mkdirs(sessionsDir)

        try {
            assertEquals(0, proc.execute("git init", repoDir).exitCode)
            fs.writeText(fs.resolve(repoDir, "README.md"), "base\n")
            assertEquals(0, proc.execute("git add -A", repoDir).exitCode)
            assertEquals(
                0,
                proc.execute("git -c user.name=test -c user.email=test@local commit -m \"init\"", repoDir).exitCode,
            )

            // 1. commitEachStep = false + FAST_FORWARD_IF_CLEAN must still commit & merge uncommitted edits (no silent drop!)
            val fauxSingle = FauxProvider { model, ctx, _ ->
                if (ctx.messages.none { it is ToolResultMessage }) {
                    AssistantMessage(
                        content = listOf(
                            ToolCall("w-uncomm", "write", buildJsonObject { put("path", "uncommitted_work.txt"); put("content", "must survive\n") }),
                        ),
                        api = model.api,
                        provider = model.provider,
                        model = model.id,
                        usage = Usage(20, 10, totalTokens = 30),
                        stopReason = StopReason.TOOL_USE,
                        timestamp = 1L,
                    )
                } else {
                    AssistantMessage(
                        content = listOf(TextContent("""<pik_loop_result>{"verdict":"DONE","summary":"wrote file"}</pik_loop_result>""")),
                        api = model.api,
                        provider = model.provider,
                        model = model.id,
                        usage = Usage(20, 10, totalTokens = 30),
                        stopReason = StopReason.STOP,
                        timestamp = 2L,
                    )
                }
            }
            val host1 = LoopRuntimeHost.create(
                cwd = repoDir,
                agentDir = fs.resolve(tempRoot, "agent"),
                sessionDir = sessionsDir,
                fs = fs,
                processExecutor = proc,
                modelRegistry = ModelRegistry(),
                streamFn = { m, c, o -> fauxSingle.stream(m, c, o) },
                defaultModel = BuiltInModels.all.first(),
                trustProjectConfig = true,
                enableMcp = false,
                persistSessions = false,
            )
            val plan1 = LoopPlan(
                id = "wt-ff-uncommitted",
                goal = "Fast-forward uncommitted worktree",
                roles = mapOf("w" to RoleSpec("w")),
                root = LoopNode.Parallel(
                    id = "par",
                    workspacePolicy = ParallelWorkspacePolicy.GIT_WORKTREE_PER_TRACK,
                    branches = listOf(
                        ParallelBranch(
                            trackId = "t1",
                            workspace = WorkspaceBinding.GitWorktree(
                                commitEachStep = false,
                                mergePolicy = WorktreeMergePolicy.FAST_FORWARD_IF_CLEAN,
                                cleanupOnSuccess = true,
                            ),
                            node = LoopNode.Step("s1", "w"),
                        ),
                    ),
                ),
            )
            val snap1 = LoopOrchestrator.start(host1, plan1, LoopStartOptions("wt-ff-1"), scope = this).awaitCompletion()
            host1.close()
            assertEquals(LoopRunStatus.COMPLETED, snap1.status)
            assertTrue(fs.exists(fs.resolve(repoDir, "uncommitted_work.txt")), "Uncommitted worktree file must be committed and FF-merged into base repo")
            assertEquals("must survive", fs.readText(fs.resolve(repoDir, "uncommitted_work.txt")).trim())

            // 2. Repeat wrapping Sequence(Parallel(GitWorktree), main-repo advance step) across 2 rounds!
            // Between round 1 and round 2, base repo HEAD advances via a Sequence step before round 2 allocates its worktree.
            var wtRound = 0
            var mainAdvanceCalls = 0
            val fauxRepeat = FauxProvider { model, ctx, _ ->
                val prompt = ctx.messages.filterIsInstance<UserMessage>().joinToString("\n") { contentText(it.content) }
                val isAdvanceStep = """<loop_step[^>]*step="advance-main"""".toRegex().containsMatchIn(prompt)
                if (isAdvanceStep) {
                    mainAdvanceCalls++
                    if (mainAdvanceCalls == 1) {
                        fs.writeText(fs.resolve(repoDir, "between_rounds.txt"), "advanced\n")
                        assertEquals(0, proc.execute("git add -A", repoDir).exitCode)
                        assertEquals(
                            0,
                            proc.execute("git -c user.name=test -c user.email=test@local commit -m \"between\"", repoDir).exitCode,
                        )
                    }
                    AssistantMessage(
                        content = listOf(TextContent("""<pik_loop_result>{"verdict":"CONTINUE","summary":"advanced main #$mainAdvanceCalls"}</pik_loop_result>""")),
                        api = model.api,
                        provider = model.provider,
                        model = model.id,
                        usage = Usage(10, 5, totalTokens = 15),
                        stopReason = StopReason.STOP,
                        timestamp = (20 + mainAdvanceCalls).toLong(),
                    )
                } else if (ctx.messages.none { it is ToolResultMessage }) {
                    wtRound++
                    AssistantMessage(
                        content = listOf(
                            ToolCall("w-r$wtRound", "write", buildJsonObject { put("path", "round_$wtRound.txt"); put("content", "round $wtRound\n") }),
                        ),
                        api = model.api,
                        provider = model.provider,
                        model = model.id,
                        usage = Usage(20, 10, totalTokens = 30),
                        stopReason = StopReason.TOOL_USE,
                        timestamp = wtRound.toLong(),
                    )
                } else {
                    AssistantMessage(
                        content = listOf(TextContent("""<pik_loop_result>{"verdict":"CONTINUE","summary":"round $wtRound done"}</pik_loop_result>""")),
                        api = model.api,
                        provider = model.provider,
                        model = model.id,
                        usage = Usage(20, 10, totalTokens = 30),
                        stopReason = StopReason.STOP,
                        timestamp = (10 + wtRound).toLong(),
                    )
                }
            }
            val host2 = LoopRuntimeHost.create(
                cwd = repoDir,
                agentDir = fs.resolve(tempRoot, "agent"),
                sessionDir = sessionsDir,
                fs = fs,
                processExecutor = proc,
                modelRegistry = ModelRegistry(),
                streamFn = { m, c, o -> fauxRepeat.stream(m, c, o) },
                defaultModel = BuiltInModels.all.first(),
                trustProjectConfig = true,
                enableMcp = false,
                persistSessions = false,
            )
            val plan2 = LoopPlan(
                id = "wt-repeat-fresh-head",
                goal = "Repeat around Parallel(GitWorktree) + main-repo advance",
                roles = mapOf("w" to RoleSpec("w")),
                root = LoopNode.Repeat(
                    id = "outer",
                    stopWhen = StopCondition.Never,
                    guardrails = LoopGuardrails(maxIterations = 2, noProgressLimit = 0),
                    body = LoopNode.Sequence(
                        id = "round-seq",
                        steps = listOf(
                            LoopNode.Parallel(
                                id = "par",
                                workspacePolicy = ParallelWorkspacePolicy.GIT_WORKTREE_PER_TRACK,
                                branches = listOf(
                                    ParallelBranch(
                                        trackId = "t1",
                                        workspace = WorkspaceBinding.GitWorktree(
                                            commitEachStep = true,
                                            mergePolicy = WorktreeMergePolicy.FAST_FORWARD_IF_CLEAN,
                                            cleanupOnSuccess = true,
                                        ),
                                        node = LoopNode.Step("s1", "w"),
                                    ),
                                ),
                            ),
                            LoopNode.Step("advance-main", "w"),
                        ),
                    ),
                ),
                guardrails = LoopGuardrails(maxIterations = 2, noProgressLimit = 0),
            )
            val snap2 = LoopOrchestrator.start(host2, plan2, LoopStartOptions("wt-repeat-1"), scope = this).awaitCompletion()
            host2.close()

            assertEquals(LoopRunStatus.COMPLETED, snap2.status, "Round 2 must branch from fresh HEAD without stale branch conflict, reason=${snap2.statusReason}")
            assertTrue(fs.exists(fs.resolve(repoDir, "round_1.txt")))
            assertTrue(fs.exists(fs.resolve(repoDir, "between_rounds.txt")))
            assertTrue(fs.exists(fs.resolve(repoDir, "round_2.txt")))
        } finally {
            runCatching { java.io.File(tempRoot).deleteRecursively() }
        }
    }

    @Test
    fun repeatParallelGitWorktreeKeepBranchesAllocatesFreshWorktreePerRound(): Unit = runBlocking {
        val fs = defaultFileSystem()
        val proc = defaultProcessExecutor()
        val tempRoot = Files.createTempDirectory("pik-loop-wt-keep-repeat-").toAbsolutePath().toString()
        val repoDir = fs.resolve(tempRoot, "repo")
        val sessionsDir = fs.resolve(tempRoot, "sessions")
        fs.mkdirs(repoDir)
        fs.mkdirs(sessionsDir)

        try {
            assertEquals(0, proc.execute("git init", repoDir).exitCode)
            fs.writeText(fs.resolve(repoDir, "README.md"), "base\n")
            assertEquals(0, proc.execute("git add -A", repoDir).exitCode)
            assertEquals(
                0,
                proc.execute("git -c user.name=test -c user.email=test@local commit -m \"init\"", repoDir).exitCode,
            )

            var round1Cwd: String? = null
            var round2Cwd: String? = null
            var round2SawBetweenFile = false
            var round2SawStaleRound1File = false
            var wtCall = 0

            val faux = FauxProvider { model, ctx, _ ->
                val prompt = ctx.messages.filterIsInstance<UserMessage>().joinToString("\n") { contentText(it.content) }
                val isAdvance = """step="advance"""" in prompt
                if (isAdvance) {
                    if (!fs.exists(fs.resolve(repoDir, "between.txt"))) {
                        fs.writeText(fs.resolve(repoDir, "between.txt"), "fresh head commit\n")
                        assertEquals(0, proc.execute("git add -A", repoDir).exitCode)
                        assertEquals(
                            0,
                            proc.execute("git -c user.name=test -c user.email=test@local commit -m \"between\"", repoDir).exitCode,
                        )
                    }
                    AssistantMessage(
                        content = listOf(TextContent("""<pik_loop_result>{"verdict":"CONTINUE","summary":"advanced"}</pik_loop_result>""")),
                        api = model.api,
                        provider = model.provider,
                        model = model.id,
                        usage = Usage(10, 5, totalTokens = 15),
                        stopReason = StopReason.STOP,
                        timestamp = 10L,
                    )
                } else if (ctx.messages.none { it is ToolResultMessage }) {
                    wtCall++
                    AssistantMessage(
                        content = listOf(
                            ToolCall("w-$wtCall", "write", buildJsonObject { put("path", "only_round_$wtCall.txt"); put("content", "round $wtCall\n") }),
                        ),
                        api = model.api,
                        provider = model.provider,
                        model = model.id,
                        usage = Usage(15, 5, totalTokens = 20),
                        stopReason = StopReason.TOOL_USE,
                        timestamp = wtCall.toLong(),
                    )
                } else {
                    AssistantMessage(
                        content = listOf(TextContent("""<pik_loop_result>{"verdict":"CONTINUE","summary":"wt $wtCall"}</pik_loop_result>""")),
                        api = model.api,
                        provider = model.provider,
                        model = model.id,
                        usage = Usage(15, 5, totalTokens = 20),
                        stopReason = StopReason.STOP,
                        timestamp = (wtCall + 5).toLong(),
                    )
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
                persistSessions = false,
            )
            val plan = LoopPlan(
                id = "wt-keep-repeat",
                goal = "Repeat Parallel(GitWorktree KEEP_BRANCHES) must allocate fresh worktree on round 2",
                roles = mapOf("w" to RoleSpec("w")),
                root = LoopNode.Repeat(
                    id = "outer",
                    stopWhen = StopCondition.Never,
                    guardrails = LoopGuardrails(maxIterations = 2, noProgressLimit = 0),
                    body = LoopNode.Sequence(
                        id = "seq",
                        steps = listOf(
                            LoopNode.Parallel(
                                id = "par",
                                workspacePolicy = ParallelWorkspacePolicy.GIT_WORKTREE_PER_TRACK,
                                branches = listOf(
                                    ParallelBranch(
                                        trackId = "t1",
                                        workspace = WorkspaceBinding.GitWorktree(
                                            commitEachStep = true,
                                            mergePolicy = WorktreeMergePolicy.KEEP_BRANCHES,
                                            cleanupOnSuccess = false,
                                        ),
                                        node = LoopNode.Step("s1", "w"),
                                    ),
                                ),
                            ),
                            LoopNode.Step("advance", "w"),
                        ),
                    ),
                ),
                guardrails = LoopGuardrails(maxIterations = 2, noProgressLimit = 0),
            )

            val handle = LoopOrchestrator.start(host, plan, LoopStartOptions("wt-keep-rep-1"), scope = this)
            handle.eventFlow(replayLifecycle = true).collect { ev ->
                if (ev is LoopEvent.StepStarted && ev.stepId == "s1") {
                    if (round1Cwd == null) {
                        round1Cwd = ev.effectiveCwd
                    } else {
                        round2Cwd = ev.effectiveCwd
                        round2SawBetweenFile = fs.exists(fs.resolve(ev.effectiveCwd, "between.txt"))
                        round2SawStaleRound1File = fs.exists(fs.resolve(ev.effectiveCwd, "only_round_1.txt"))
                    }
                }
            }
            val snap = handle.awaitCompletion()
            host.close()

            assertEquals(LoopRunStatus.COMPLETED, snap.status)
            assertTrue(round1Cwd != null && round2Cwd != null && round1Cwd != round2Cwd, "Round 2 must allocate a new worktree dir, got r1=$round1Cwd r2=$round2Cwd")
            assertTrue(round2SawBetweenFile, "Round 2 worktree must branch from fresh main HEAD containing between.txt")
            assertTrue(!round2SawStaleRound1File, "Round 2 worktree must not inherit unmerged files from Round 1 kept worktree")
        } finally {
            runCatching { java.io.File(tempRoot).deleteRecursively() }
        }
    }

    @Test
    fun p0_5_postCommitWorkspaceStateExposesStepCommitDeltaAndInvalidateCacheSeesManualEdits(): Unit = runBlocking {
        val fs = defaultFileSystem()
        val realProc = defaultProcessExecutor()
        val tempRoot = Files.createTempDirectory("pik-loop-git-delta-").toAbsolutePath().toString()
        val repoDir = fs.resolve(tempRoot, "repo")
        val runDir = fs.resolve(tempRoot, "run")
        fs.mkdirs(repoDir)
        fs.mkdirs(runDir)

        try {
            assertEquals(0, realProc.execute("git init", repoDir).exitCode)
            fs.writeText(fs.resolve(repoDir, "README.md"), "base\n")
            assertEquals(0, realProc.execute("git add -A", repoDir).exitCode)
            assertEquals(
                0,
                realProc.execute("git -c user.name=test -c user.email=test@local commit -m \"init\"", repoDir).exitCode,
            )

            var directSpawns = 0
            val countingProc = object : dev.pik.coding.platform.ProcessExecutor {
                override suspend fun execute(
                    command: String,
                    cwd: String,
                    timeoutMs: Long?,
                    onOutputChunk: suspend (String) -> Unit,
                ) = realProc.execute(command, cwd, timeoutMs, onOutputChunk)

                override suspend fun executeDirect(
                    binary: String,
                    args: List<String>,
                    cwd: String,
                    timeoutMs: Long?,
                ): dev.pik.coding.platform.ProcessResult {
                    directSpawns++
                    return realProc.executeDirect(binary, args, cwd, timeoutMs)
                }
            }

            val wm = LoopWorkspaceManager("git-delta-1", repoDir, runDir, fs, countingProc)

            // Initial summary populates HEAD cache
            val initialSummary = wm.gitShortSummary(repoDir, preferCached = true).orEmpty()
            assertTrue("branch:" in initialSummary && "Clean working tree." in initialSummary, "Clean repo should still report branch/HEAD:\n$initialSummary")
            val preHead = wm.currentCachedHeadOid(repoDir)
            assertTrue(!preHead.isNullOrBlank(), "HEAD OID must be cached")

            // No-op commit delta check when HEAD is unchanged must perform ZERO git spawns
            val spawnsBeforeNoop = directSpawns
            wm.recordStepCommitDeltaIfHeadChanged(repoDir, preHead, preHead)
            assertEquals(spawnsBeforeNoop, directSpawns, "Unchanged HEAD must incur zero extra git spawns")

            // Simulate a step committing a new file
            fs.writeText(fs.resolve(repoDir, "committed_feature.txt"), "feature line 1\nfeature line 2\n")
            assertEquals(0, realProc.execute("git add -A", repoDir).exitCode)
            assertEquals(
                0,
                realProc.executeDirect(
                    "git",
                    listOf("-c", "user.name=test", "-c", "user.email=test@local", "commit", "-m", "add feature"),
                    repoDir,
                ).exitCode,
            )

            val (postHead, _) = wm.collectGitProgressSnapshot(repoDir, isReadOnly = false)
            assertTrue(postHead.isNotEmpty() && postHead != preHead)
            wm.recordStepCommitDeltaIfHeadChanged(repoDir, preHead, postHead)

            // Downstream cached summary (including read-only reviewer / FollowTrack) now exposes Recent step commits!
            val postCommitSummary = wm.gitShortSummary(repoDir, preferCached = true).orEmpty()
            assertTrue("Clean working tree." in postCommitSummary)
            assertTrue("Recent step commits:" in postCommitSummary, "Post-commit summary must expose recent step commits:\n$postCommitSummary")
            assertTrue("committed_feature.txt" in postCommitSummary, "Commit delta must list changed file:\n$postCommitSummary")
            assertTrue("add feature" in postCommitSummary, "Commit delta must list commit subject:\n$postCommitSummary")

            // Simulate manual edit while paused -> invalidateCache() makes it immediately visible
            fs.writeText(fs.resolve(repoDir, "manual_pause_edit.txt"), "edited while paused\n")
            wm.invalidateCache()
            val afterResumeSummary = wm.gitShortSummary(repoDir, preferCached = true).orEmpty()
            assertTrue("manual_pause_edit.txt" in afterResumeSummary, "Cache invalidation on resume must observe manual edits:\n$afterResumeSummary")
        } finally {
            runCatching { java.io.File(tempRoot).deleteRecursively() }
        }
    }
}
