package pi.cli

import com.sun.net.httpserver.HttpExchange
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import pi.ai.ContentBlock
import pi.ai.Message
import pi.ai.StopReason
import pi.session.JvmSessionStorage
import pi.session.RunOutcome
import pi.session.SessionLog
import pi.session.SessionOpenResult
import pi.session.SessionRecord.Kind

private const val OVERFLOW_RPC_MODELS = """[{"id":"unbudgeted","maxOutputTokens":128},{"id":"budgeted","maxOutputTokens":64,"contextWindow":1000}]"""

class OverflowRecoveryCliTest {
    @Test
    fun validatesOverflowRecoveryOptionsBeforeTouchingSessionOrNetwork() = withTempDirectory { workspace ->
        val sessionFile = workspace.resolve("uncreated.jsonl")
        val modelsFile = workspace.resolve("unbudgeted-models.json")
        Files.writeString(modelsFile, """[{"id":"u","maxOutputTokens":64}]""")
        val importSource = workspace.resolve("source.jsonl")
        Files.writeString(importSource, "")

        ChatFixture { _, exchange -> exchange.sendResponseHeaders(500, -1) }.use { fixture ->
            val invalidInvocations = listOf(
                arrayOf("-p", "--endpoint", fixture.endpoint, "--model", "fixture-model", "--overflow-recovery", "Hi") to
                    "--overflow-recovery requires --new-session or --session.",
                arrayOf(
                    "-p", "--cwd", workspace.toString(), "--endpoint", fixture.endpoint, "--model", "fixture-model",
                    "--new-session", sessionFile.toString(), "--overflow-recovery", "Hi",
                ) to "--overflow-recovery requires --context-window.",
                arrayOf(
                    "--mode", "json", "--cwd", workspace.toString(), "--endpoint", fixture.endpoint, "--model", "fixture-model",
                    "--new-session", sessionFile.toString(), "--overflow-recovery", "Hi",
                ) to "--overflow-recovery requires --context-window.",
                arrayOf(
                    "--mode", "rpc", "--cwd", workspace.toString(), "--endpoint", fixture.endpoint, "--model", "fixture-model",
                    "--new-session", sessionFile.toString(), "--overflow-recovery",
                ) to "--overflow-recovery requires --context-window or a budgeted --rpc-models entry.",
                arrayOf(
                    "--mode", "rpc", "--cwd", workspace.toString(), "--endpoint", fixture.endpoint, "--model", "fixture-model",
                    "--new-session", sessionFile.toString(), "--rpc-models", modelsFile.fileName.toString(), "--overflow-recovery",
                ) to "--overflow-recovery requires --context-window or a budgeted --rpc-models entry.",
                arrayOf(
                    "--import-session", importSource.toString(), "--new-session", sessionFile.toString(),
                    "--cwd", workspace.toString(), "--overflow-recovery",
                ) to "--import-session accepts only --cwd and --new-session.",
            )
            for ((args, expectedPrefix) in invalidInvocations) {
                val result = runBlocking { runCli(args, apiKey = null) }
                assertEquals(2, result.exitCode, args.joinToString(" "))
                assertTrue(result.diagnostic.orEmpty().startsWith(expectedPrefix), "${args.joinToString(" ")} -> ${result.diagnostic}")
                assertFalse(Files.exists(sessionFile), args.joinToString(" "))
            }
            assertTrue(fixture.requests.isEmpty())
        }
    }

    @Test
    fun recoversFromContextOverflowInJsonAndPrintModesWithoutReplayingTools() = withTempDirectory { workspace ->
        val jsonSession = workspace.resolve("json-session.jsonl")
        seedTwoTurnCliSession(jsonSession, workspace)

        ChatFixture { index, exchange ->
            when (index) {
                0 -> exchange.respondSse(
                    toolCall("w1", "write", """{"path":"once.txt","content":"only-once"}"""),
                    finish("tool_calls"),
                )
                1 -> exchange.respondJsonError(400, "This model's maximum context length is 8192 tokens.")
                2 -> exchange.respondSse(delta("Compacted earlier turn."), finish())
                3 -> exchange.respondSse(delta("Done after recovery"), finish())
                else -> error("Unexpected request $index")
            }
        }.use { fixture ->
            val outcome = runCliProcess(
                "--mode", "json", "--cwd", workspace.toString(), "--endpoint", fixture.endpoint, "--model", "fixture-model",
                "--session", jsonSession.toString(), "--context-window", "25000", "--max-output-tokens", "64",
                "--allow-write", "--overflow-recovery", "Write once and answer",
            )
            assertEquals(0, outcome.code, outcome.stderr)
            assertEquals("", outcome.stderr)
            assertEquals("only-once", Files.readString(workspace.resolve("once.txt")))

            val requests = fixture.requests.toList()
            assertEquals(4, requests.size)
            assertFalse("tools" in requests[2].body)
            val summaryPrompt = requests[2].body.messages().last().string("content")
            assertTrue("Earlier prompt" in summaryPrompt)
            assertFalse("Write once and answer" in summaryPrompt)
            val retryRoles = requests[3].body.messages().map { it.string("role") }
            assertEquals(listOf("user", "user", "assistant", "tool"), retryRoles)

            val records = outcome.jsonRecords()
            val types = records.map { it.string("type") }
            val firstAgentEndIndex = types.indexOf("agent_end")
            val compactionIndex = types.indexOf("session_compaction")
            val secondAgentStartIndex = types.lastIndexOf("agent_start")
            val secondAgentEndIndex = types.lastIndexOf("agent_end")
            val settledIndex = types.indexOf("agent_settled")
            assertEquals(listOf("session"), listOf(types.first()))
            assertEquals(1, types.count { it == "tool_execution_start" })
            assertEquals(1, types.count { it == "tool_execution_end" })
            assertEquals(1, types.count { it == "session_compaction" })
            assertEquals(1, types.count { it == "agent_settled" })
            assertTrue(firstAgentEndIndex in 1 until compactionIndex)
            assertTrue(compactionIndex in (firstAgentEndIndex + 1) until secondAgentStartIndex)
            assertTrue(secondAgentStartIndex < secondAgentEndIndex)
            assertEquals(types.lastIndex, settledIndex)

            val compaction = records[compactionIndex]
            assertEquals("applied", compaction.string("status"))
            assertEquals("overflow", compaction.string("reason"))
            assertTrue(compaction.getValue("willRetry").jsonPrimitive.boolean)

            val retryEndMessages = records[secondAgentEndIndex].messages()
            assertEquals(1, retryEndMessages.size)
            assertEquals("assistant", retryEndMessages.single().string("role"))
            assertFalse(records[settledIndex].getValue("aborted").jsonPrimitive.boolean)

            val (projection, entries) = runBlocking {
                val reopened = assertIs<SessionOpenResult.Ready>(
                    SessionLog.open(JvmSessionStorage(jsonSession), expectedWorkspaceId = workspace.toRealPath().toString()),
                ).log
                reopened.project() to reopened.snapshot().entries
            }
            assertTrue(projection.runDiagnostics.isEmpty())
            assertTrue(projection.unconfirmedToolCalls.isEmpty())
            assertEquals(1, entries.count { it.kind == Kind.RUN_END })
            assertEquals(RunOutcome.COMPLETED, entries.last().runEnd?.outcome)
        }

        val lengthSession = workspace.resolve("length-session.jsonl")
        seedTwoTurnCliSession(lengthSession, workspace)
        ChatFixture { index, exchange ->
            when (index) {
                0 -> exchange.respondSse(
                    """{"choices":[{"delta":{},"finish_reason":"length"}],"usage":{"prompt_tokens":12000,"completion_tokens":0,"total_tokens":12000}}""",
                )
                1 -> exchange.respondSse(delta("Compacted after empty length."), finish())
                2 -> exchange.respondSse(delta("Recovered text"), finish())
                else -> error("Unexpected request $index")
            }
        }.use { fixture ->
            val outcome = runCliProcess(
                "-p", "--cwd", workspace.toString(), "--endpoint", fixture.endpoint, "--model", "fixture-model",
                "--session", lengthSession.toString(), "--context-window", "25000", "--max-output-tokens", "64",
                "--overflow-recovery", "Retry length stop",
            )
            assertEquals(ProcessResult(0, "Recovered text\n", ""), outcome)
            assertEquals(3, fixture.requests.size)
        }

        val failedSession = workspace.resolve("failed-session.jsonl")
        seedTwoTurnCliSession(failedSession, workspace)
        ChatFixture { index, exchange ->
            when (index) {
                0 -> exchange.respondJsonError(400, "prompt is too long: 9000 > 8192")
                1 -> exchange.respondJsonError(500, "summary backend down")
                else -> error("Unexpected request $index")
            }
        }.use { fixture ->
            val outcome = runCliProcess(
                "-p", "--cwd", workspace.toString(), "--endpoint", fixture.endpoint, "--model", "fixture-model",
                "--session", failedSession.toString(), "--context-window", "25000", "--max-output-tokens", "64",
                "--overflow-recovery", "Fail summary",
            )
            assertEquals(1, outcome.code)
            assertEquals("", outcome.stdout)
            assertTrue("kmp-pi: Context overflow recovery failed." in outcome.stderr, outcome.stderr)
            assertTrue("kmp-pi: Chat Completions rejected the input size" in outcome.stderr, outcome.stderr)
            assertEquals(2, fixture.requests.size)
        }
    }

    @Test
    fun supportsRpcQueueingDuringRecoveryAbortOrderingAndSetModelToggle() = withTempDirectory { workspace ->
        val rpcSession = workspace.resolve("rpc.jsonl")
        seedTwoTurnCliSession(rpcSession, workspace)
        Files.writeString(workspace.resolve("models.json"), OVERFLOW_RPC_MODELS)

        val recoverySummaryEntered = CountDownLatch(1)
        val releaseRecoverySummary = CountDownLatch(1)
        val abortSummaryEntered = CountDownLatch(1)
        val releaseAbortSummary = CountDownLatch(1)

        ChatFixture { index, exchange ->
            when (index) {
                0 -> exchange.respondJsonError(400, "This model's maximum context length is 8192 tokens.")
                1 -> {
                    recoverySummaryEntered.countDown()
                    assertTrue(releaseRecoverySummary.await(15, SECONDS))
                    exchange.respondSse(delta("Compacted in RPC."), finish())
                }
                2 -> exchange.respondSse(delta("Handled steer"), finish())
                3 -> exchange.respondSse(delta("Handled followUp"), finish())
                4 -> exchange.respondJsonError(400, "prompt is too long")
                5 -> {
                    abortSummaryEntered.countDown()
                    exchange.beginSse()
                    assertTrue(releaseAbortSummary.await(15, SECONDS))
                }
                6 -> exchange.respondJsonError(400, "prompt is too long")
                else -> error("Unexpected request $index")
            }
        }.use { fixture ->
            fixture.rpcProcess(
                workspace,
                "--session", rpcSession.toString(),
                "--context-window", "25000",
                "--max-output-tokens", "64",
                "--rpc-models", "models.json",
                "--overflow-recovery",
            ).use { rpc ->
                rpc.send("get_state", id = "s0")
                val s0 = rpc.response("s0", "get_state").getValue("data").jsonObject
                assertTrue(s0.getValue("autoCompactionEnabled").jsonPrimitive.boolean)
                assertTrue(s0.getValue("overflowRecoveryEnabled").jsonPrimitive.boolean)
                assertFalse(s0.getValue("isCompacting").jsonPrimitive.boolean)

                rpc.send("prompt", id = "p1", message = "Trigger recovery")
                rpc.expectDisposition("p1", "prompt", "started")
                assertTrue(recoverySummaryEntered.await(15, SECONDS))

                rpc.send("get_state", id = "s1")
                val s1 = rpc.response("s1", "get_state").getValue("data").jsonObject
                assertFalse(s1.getValue("isStreaming").jsonPrimitive.boolean)
                assertTrue(s1.getValue("isCompacting").jsonPrimitive.boolean)
                assertTrue(s1.getValue("overflowRecoveryEnabled").jsonPrimitive.boolean)
                assertEquals(0, s1.getValue("pendingMessageCount").jsonPrimitive.int)

                rpc.send("steer", id = "st1", message = "Steered in recovery")
                rpc.expectDisposition("st1", "steer", "queued")
                rpc.send("follow_up", id = "fu1", message = "Followed up in recovery")
                rpc.expectDisposition("fu1", "follow_up", "queued")

                rpc.send("get_state", id = "s2")
                val s2 = rpc.response("s2", "get_state").getValue("data").jsonObject
                assertFalse(s2.getValue("isStreaming").jsonPrimitive.boolean)
                assertTrue(s2.getValue("isCompacting").jsonPrimitive.boolean)
                assertEquals(2, s2.getValue("pendingMessageCount").jsonPrimitive.int)

                rpc.setModel("busy-m", "unbudgeted")
                val busyResponse = rpc.response("busy-m", "set_model", success = false)
                assertTrue("busy" in busyResponse.string("error"))

                releaseRecoverySummary.countDown()
                val compaction = rpc.until("session_compaction")
                assertEquals("applied", compaction.string("status"))
                assertEquals("overflow", compaction.string("reason"))
                assertTrue(compaction.getValue("willRetry").jsonPrimitive.boolean)
                val settled1 = rpc.until("agent_settled")
                assertFalse(settled1.getValue("aborted").jsonPrimitive.boolean)
                assertEquals("Handled followUp", rpc.lastAssistant().textContent())

                rpc.send("prompt", id = "p2", message = "Abort during recovery")
                rpc.expectDisposition("p2", "prompt", "started")
                assertTrue(abortSummaryEntered.await(15, SECONDS))
                rpc.send("steer", id = "st2", message = "Saved pending steer")
                rpc.expectDisposition("st2", "steer", "queued")

                val beforeAbortCount = rpc.records.size
                rpc.send("abort", id = "ab1")
                val abortResponse = rpc.response("ab1", "abort")
                releaseAbortSummary.countDown()

                val abortRecords = rpc.records.subList(beforeAbortCount, rpc.records.size)
                val abortedCompaction = abortRecords.first { it.string("type") == "session_compaction" }
                assertEquals("aborted", abortedCompaction.string("status"))
                assertEquals("overflow", abortedCompaction.string("reason"))
                assertFalse(abortedCompaction.getValue("willRetry").jsonPrimitive.boolean)

                val settled2 = abortRecords.first { it.string("type") == "agent_settled" }
                assertTrue(settled2.getValue("aborted").jsonPrimitive.boolean)
                assertEquals(
                    listOf("Saved pending steer"),
                    settled2.getValue("pendingInputs").jsonObject.getValue("steering").jsonArray.map { it.jsonPrimitive.content },
                )
                assertTrue(
                    abortRecords.indexOf(abortedCompaction) < abortRecords.indexOf(settled2) &&
                        abortRecords.indexOf(settled2) < abortRecords.indexOf(abortResponse),
                )

                rpc.setModel("sm-off", "unbudgeted")
                rpc.response("sm-off", "set_model")
                rpc.send("get_state", id = "s-off")
                val stateOff = rpc.response("s-off", "get_state").getValue("data").jsonObject
                assertFalse(stateOff.getValue("autoCompactionEnabled").jsonPrimitive.boolean)
                assertFalse(stateOff.getValue("overflowRecoveryEnabled").jsonPrimitive.boolean)

                val beforeUnbudgeted = rpc.records.size
                rpc.send("prompt", id = "p3", message = "Overflow without budget")
                rpc.expectDisposition("p3", "prompt", "started")
                val settled3 = rpc.until("agent_settled")
                assertFalse(settled3.getValue("aborted").jsonPrimitive.boolean)
                assertTrue(rpc.records.subList(beforeUnbudgeted, rpc.records.size).none { it.string("type") == "session_compaction" })

                rpc.setModel("sm-on", "budgeted")
                rpc.response("sm-on", "set_model")
                rpc.send("get_state", id = "s-on")
                val stateOn = rpc.response("s-on", "get_state").getValue("data").jsonObject
                assertTrue(stateOn.getValue("autoCompactionEnabled").jsonPrimitive.boolean)
                assertTrue(stateOn.getValue("overflowRecoveryEnabled").jsonPrimitive.boolean)

                rpc.send("new_session", id = "ns1")
                rpc.response("ns1", "new_session")
                rpc.send("get_state", id = "s-ns")
                val stateNext = rpc.response("s-ns", "get_state").getValue("data").jsonObject
                assertTrue(stateNext.getValue("autoCompactionEnabled").jsonPrimitive.boolean)
                assertTrue(stateNext.getValue("overflowRecoveryEnabled").jsonPrimitive.boolean)

                rpc.switchSession("sw1", rpcSession.toString())
                rpc.response("sw1", "switch_session")
                val switchRecovery = rpc.until("session_recovery")
                assertEquals(2, switchRecovery.getValue("runs").jsonArray.size)
                rpc.send("get_state", id = "s-sw")
                val stateSwitched = rpc.response("s-sw", "get_state").getValue("data").jsonObject
                assertTrue(stateSwitched.getValue("autoCompactionEnabled").jsonPrimitive.boolean)
                assertTrue(stateSwitched.getValue("overflowRecoveryEnabled").jsonPrimitive.boolean)

                rpc.finish()
            }

            val requests = fixture.requests.toList()
            assertEquals(7, requests.size)
            assertEquals(
                listOf("Trigger recovery", "Steered in recovery"),
                requests[2].body.messages().drop(1).map { it.string("content") },
            )
            assertTrue("Followed up in recovery" in requests[3].body.messages().last().string("content"))

            val projection = runBlocking {
                assertIs<SessionOpenResult.Ready>(
                    SessionLog.open(JvmSessionStorage(rpcSession), expectedWorkspaceId = workspace.toRealPath().toString()),
                ).log.project()
            }
            assertEquals(
                listOf(RunOutcome.CANCELLED, RunOutcome.MODEL_ERROR),
                projection.runDiagnostics.map { it.termination?.outcome },
            )
            assertEquals(
                listOf("Saved pending steer"),
                projection.runDiagnostics[0].termination?.pendingSteering?.map { it.text },
            )
            assertTrue(projection.unconfirmedToolCalls.isEmpty())
        }
    }

    @Test
    fun reportsFailedRecoveryInPrintModeAndTogglesViaRpcModelsWithoutCliWindow() = withTempDirectory { workspace ->
        val printSession = workspace.resolve("print-missing-terminal.jsonl")
        seedTwoTurnCliSession(printSession, workspace)
        ChatFixture { index, exchange ->
            when (index) {
                0 -> exchange.respondJsonError(400, "prompt is too long: 9000 > 8192")
                1 -> exchange.respondSse(delta("partial"))
                else -> error("Unexpected request $index")
            }
        }.use { fixture ->
            val outcome = runCliProcess(
                "-p", "--cwd", workspace.toString(), "--endpoint", fixture.endpoint, "--model", "fixture-model",
                "--session", printSession.toString(), "--context-window", "25000", "--max-output-tokens", "64",
                "--overflow-recovery", "Missing terminal recovery",
            )
            assertEquals(1, outcome.code)
            assertTrue("kmp-pi: Context overflow recovery failed." in outcome.stderr, outcome.stderr)
        }

        val rpcSession = workspace.resolve("rpc-unbudgeted-start.jsonl")
        seedTwoTurnCliSession(rpcSession, workspace)
        Files.writeString(workspace.resolve("models.json"), OVERFLOW_RPC_MODELS)
        ChatFixture { index, exchange ->
            when (index) {
                0 -> exchange.respondJsonError(400, "This model's maximum context length is 8192 tokens.")
                1 -> exchange.respondJsonError(400, "This model's maximum context length is 8192 tokens.")
                2 -> exchange.respondSse(delta("Recovered on budgeted model."), finish())
                else -> exchange.respondSse(delta("Success on budgeted model."), finish())
            }
        }.use { fixture ->
            fixture.rpcProcess(
                workspace,
                "--session", rpcSession.toString(),
                "--rpc-models", "models.json",
                "--no-tools",
                "--overflow-recovery",
            ).use { rpc ->
                rpc.send("get_state", id = "s0")
                val s0 = rpc.response("s0", "get_state").getValue("data").jsonObject
                assertFalse(s0.getValue("autoCompactionEnabled").jsonPrimitive.boolean)
                assertFalse(s0.getValue("overflowRecoveryEnabled").jsonPrimitive.boolean)

                val beforeInitial = rpc.records.size
                rpc.send("prompt", id = "p1", message = "No recovery yet")
                rpc.expectDisposition("p1", "prompt", "started")
                assertFalse(rpc.until("agent_settled").getValue("aborted").jsonPrimitive.boolean)
                assertTrue(rpc.records.subList(beforeInitial, rpc.records.size).none { it.string("type") == "session_compaction" })

                rpc.setModel("m1", "budgeted")
                rpc.response("m1", "set_model")
                rpc.send("get_state", id = "s1")
                val s1 = rpc.response("s1", "get_state").getValue("data").jsonObject
                assertTrue(s1.getValue("autoCompactionEnabled").jsonPrimitive.boolean)
                assertTrue(s1.getValue("overflowRecoveryEnabled").jsonPrimitive.boolean)

                rpc.send("prompt", id = "p2", message = "Recover now")
                rpc.expectDisposition("p2", "prompt", "started")
                val comp = rpc.until("session_compaction")
                assertEquals("applied", comp.string("status"))
                assertEquals("overflow", comp.string("reason"))
                assertTrue(comp.getValue("willRetry").jsonPrimitive.boolean)
                assertFalse(rpc.until("agent_settled").getValue("aborted").jsonPrimitive.boolean)
                assertEquals("Success on budgeted model.", rpc.lastAssistant().textContent())
                rpc.finish()
            }
            assertEquals(4, fixture.requests.size)
        }
    }
}

private fun seedTwoTurnCliSession(path: Path, workspace: Path) = runBlocking {
    val opened = SessionLog.create(JvmSessionStorage(path), "cli-two-turn", workspace.toRealPath().toString(), 100)
    val u1 = opened.append(opened.snapshot().position, "old-user", 101, Message.User("Earlier prompt"))
    opened.append(u1, "old-assistant", 102, Message.Assistant(listOf(ContentBlock.Text("Earlier answer")), StopReason.Stop))
    opened.snapshot()
}

private fun HttpExchange.respondJsonError(status: Int, message: String) {
    val body = """{"error":{"message":${JsonPrimitive(message)}}}""".encodeToByteArray()
    responseHeaders.set("Content-Type", "application/json")
    sendResponseHeaders(status, body.size.toLong())
    responseBody.use { it.write(body) }
}

private fun JsonObject.textContent(): String =
    getValue("content").jsonArray.single().jsonObject.string("text")
