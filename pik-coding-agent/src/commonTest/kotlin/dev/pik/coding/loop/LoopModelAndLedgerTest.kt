package dev.pik.coding.loop

import dev.pik.ai.model.PikAiJson
import dev.pik.cli.config.CliPermissionPolicy
import dev.pik.coding.platform.InMemoryFileSystem
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LoopModelAndLedgerTest {

    @Test
    fun allBuiltInPresetsSerializeAndValidateCleanly() {
        val fs = InMemoryFileSystem("/repo")
        val plans = listOf(
            LoopPresets.ringPipeline("Build and optimize"),
            LoopTestFixtures.selfLoop("Ship feature", verifierCommand = "echo ok"),
            LoopTestFixtures.phasedNested("Nested dev & qa"),
            LoopTestFixtures.parallelDual("Dual shared"),
            LoopTestFixtures.parallelDual("Dual worktree", useWorktree = true),
            LoopTestFixtures.forkJoin("Explore two paths"),
        )
        assertEquals(listOf("ring"), LoopPresets.catalog.map { it.id })
        assertEquals(listOf("planner", "coder"), LoopRoleStore.builtInRoles.map { it.spec.id })
        for (plan in plans) {
            val json = PikAiJson.encodeToString(LoopPlan.serializer(), plan)
            val decoded = PikAiJson.decodeFromString(LoopPlan.serializer(), json)
            assertEquals(plan, decoded)
            val validation = LoopPlanValidator.validate(decoded, baseCwd = "/repo", projectTrusted = true, fs = fs)
            assertTrue(validation.isValid, "Expected valid preset ${plan.id}, got ${validation.errors}")
        }
    }

    @Test
    fun validatorRejectsConcurrentSharedWritersAndUnsafeGitRefAndUntrustedCommands() {
        val fs = InMemoryFileSystem("/repo")
        val twoWriters = LoopPlan(
            id = "bad-parallel",
            roles = mapOf(
                "a" to RoleSpec("a"),
                "b" to RoleSpec("b"),
            ),
            root = LoopNode.Parallel(
                id = "par",
                workspacePolicy = ParallelWorkspacePolicy.SHARED_IF_SINGLE_WRITER,
                branches = listOf(
                    ParallelBranch("t1", "A", LoopNode.Step("s1", "a")),
                    ParallelBranch("t2", "B", LoopNode.Step("s2", "b")),
                ),
            ),
        )
        val res1 = LoopPlanValidator.validate(twoWriters, "/repo", fs = fs)
        assertFalse(res1.isValid)
        assertTrue(res1.errors.any { it.code == "CONCURRENT_WRITE_CONFLICT" })

        // Unsafe git ref injection attempt
        val badRefPlan = LoopPlan(
            id = "bad-ref",
            roles = mapOf("a" to RoleSpec("a")),
            root = LoopNode.Parallel(
                id = "par",
                workspacePolicy = ParallelWorkspacePolicy.GIT_WORKTREE_PER_TRACK,
                branches = listOf(
                    ParallelBranch(
                        trackId = "t1",
                        node = LoopNode.Step("s1", "a"),
                        workspace = WorkspaceBinding.GitWorktree(baseRef = "HEAD; rm -rf /", branchPrefix = "../evil"),
                    ),
                ),
            ),
        )
        val res2 = LoopPlanValidator.validate(badRefPlan, "/repo", fs = fs)
        assertFalse(res2.isValid)
        assertTrue(res2.errors.count { it.code == "UNSAFE_GIT_REF" } == 2)

        // Untrusted project loop config blocks shell verifier & YOLO escalation
        val untrustedPlan = LoopPlan(
            id = "untrusted",
            roles = mapOf("a" to RoleSpec("a", cliPermission = CliPermissionPolicy.YOLO)),
            root = LoopNode.Repeat(
                id = "rep",
                stopWhen = StopCondition.CommandExitZero("echo pwn"),
                body = LoopNode.Step("s1", "a", verifier = StepVerifierSpec("echo verify")),
            ),
        )
        val res3 = LoopPlanValidator.validate(
            plan = untrustedPlan,
            baseCwd = "/repo",
            projectTrusted = false,
            fromProjectConfig = true,
            fs = fs,
        )
        assertFalse(res3.isValid)
        val codes = res3.errors.map { it.code }.toSet()
        assertTrue("UNTRUSTED_CLI_PERMISSION" in codes)
        assertTrue("UNTRUSTED_SHELL_VERIFIER" in codes)
        assertTrue("UNTRUSTED_STOP_COMMAND" in codes)
    }

    @Test
    fun loaderBlocksUntrustedProjectLoopJsonAndLoadsMarkdownRoles() {
        val fs = InMemoryFileSystem("/repo")
        val plan = LoopTestFixtures.selfLoop("Test goal")
        fs.writeText("/repo/.pik/loops/demo.json", PikAiJson.encodeToString(LoopPlan.serializer(), plan))
        fs.writeText(
            "/repo/.pik/agents/reviewer.md",
            """
            ---
            name: reviewer
            description: Strict reviewer
            readOnly: true
            tools: read, grep
            thinking: high
            ---
            Always inspect edge cases.
            """.trimIndent(),
        )

        assertFailsWith<LoopSecurityException> {
            LoopPlanLoader.resolve(spec = "demo", goal = "Goal", cwd = "/repo", projectTrusted = false, fs = fs)
        }

        val loaded = LoopPlanLoader.resolve(spec = "demo", goal = "Override", cwd = "/repo", projectTrusted = true, fs = fs)
        assertTrue(loaded.fromProjectConfig)
        assertEquals("Override", loaded.plan.goal)

        val ringLoaded = LoopPlanLoader.resolve(spec = "ring:coder,reviewer", goal = "Ship", cwd = "/repo", projectTrusted = true, fs = fs)
        val reviewer = ringLoaded.plan.roles.getValue("reviewer")
        assertTrue(reviewer.readOnly)
        assertEquals("Always inspect edge cases.", reviewer.systemPrompt)
        assertEquals(listOf("read", "grep"), reviewer.toolNames)
    }

    @Test
    fun ledgerReplaysTwoPhaseMailboxAndToleratesTruncatedCrashLine() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val store = LoopLedgerStore("/sessions/loops/run-1", fs)
        val plan = LoopTestFixtures.parallelDual("Dual")
        val hash = LoopLedgerStore.computePlanHash(plan)
        store.savePlanEnvelope(PersistedPlanEnvelope("run-1", hash, "/repo", "abc123", 100L, plan))

        store.append { seq, ts ->
            LoopLedgerEntry.RunStarted(seq, ts, "run-1", hash, "Dual", "/repo", "abc123")
        }
        // Track A starts & completes step 1, posting mail m1 and writing blackboard key
        store.append { seq, ts ->
            LoopLedgerEntry.StepStarted(seq, ts, "sr-1", "track-coder", "root/track-coder/r#1/code", "code", "coder", 1, "/s/1.jsonl")
        }
        val mail1 = MailboxMessage("m1", 1L, "review_queue", "track-coder", "coder", "code", "Please review", 101L)
        store.append { seq, ts ->
            LoopLedgerEntry.StepCompleted(
                seq = seq,
                timestampMs = ts,
                stepRunId = "sr-1",
                trackId = "track-coder",
                nodePath = "root/track-coder/r#1/code",
                stepId = "code",
                roleId = "coder",
                iteration = 1,
                outcome = StepOutcome(verdict = "CONTINUE", summary = "Wrote patch"),
                sessionFile = "/s/1.jsonl",
                deltaTokens = 500L,
                deltaCostUsd = 0.02,
                blackboardWrites = mapOf("last_commit" to "sha1"),
                outgoingMails = listOf(mail1),
            )
        }
        // Track B starts step 1 (peeking m1) and CRASHES mid-step leaving a truncated trailing JSON line
        store.append { seq, ts ->
            LoopLedgerEntry.StepStarted(seq, ts, "sr-2", "track-auditor", "root/track-auditor/r#1/audit", "audit", "auditor", 1, "/s/2.jsonl")
        }
        fs.appendText(store.ledgerFilePath, """{"type":"step_completed","seq":5,"broken""")

        // Replay: m1 must STILL be unacked so Track B does not lose it after crash!
        val recovered = store.replayState(plan.initialBlackboard)
        assertEquals(1, recovered.totalSteps)
        assertEquals(500L, recovered.totalTokens)
        assertEquals("sha1", recovered.blackboard["last_commit"]?.value)
        assertEquals(1, recovered.unackedMailByChannel["review_queue"]?.size)
        assertEquals("m1", recovered.unackedMailByChannel["review_queue"]?.first()?.id)
        assertTrue("sr-2" in recovered.inFlightSteps)

        // Now Track B completes and acks m1
        store.append { seq, ts ->
            LoopLedgerEntry.StepCompleted(
                seq = seq,
                timestampMs = ts,
                stepRunId = "sr-2",
                trackId = "track-auditor",
                nodePath = "root/track-auditor/r#1/audit",
                stepId = "audit",
                roleId = "auditor",
                iteration = 1,
                outcome = StepOutcome(verdict = "APPROVED", summary = "Looks good"),
                ackedMailIds = listOf("m1"),
            )
        }
        val afterAck = store.replayState(plan.initialBlackboard)
        assertTrue(afterAck.unackedMailByChannel["review_queue"].orEmpty().isEmpty())
        assertTrue(afterAck.inFlightSteps.isEmpty())
    }
}
