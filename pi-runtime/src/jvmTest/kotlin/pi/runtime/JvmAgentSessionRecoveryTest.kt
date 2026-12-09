package pi.runtime

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.StandardOpenOption.CREATE
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import pi.agent.core.RunStopReason
import pi.agent.core.ToolRegistry
import pi.agent.core.ToolResult
import pi.ai.ContentBlock
import pi.ai.Message
import pi.ai.ModelEvent
import pi.ai.ModelProvider
import pi.ai.ModelRequest
import pi.ai.StopReason
import pi.ai.ToolFailure
import pi.session.ContextBudget
import pi.session.JvmSessionStorage
import pi.session.RunOutcome
import pi.session.SessionLog
import pi.session.SessionOpenResult
import pi.session.SessionRecord.Kind

class JvmAgentSessionRecoveryTest {
    @Test
    fun persistsSelectedLeafBeforeTheNextPromptAndRestoresANewRoot() = runBlocking {
        val directory = Files.createTempDirectory("pi-runtime-branch-")
        val path = directory.resolve("session.jsonl")
        try {
            val log = SessionLog.create(JvmSessionStorage(path), "session", "workspace", 1)
            log.append(log.snapshot().position, "selected", 2, Message.User("Selected branch"))
            log.append(log.snapshot().position, "abandoned", 3, Message.User("Abandoned continuation"))
            val requests = mutableListOf<ModelRequest>()
            val provider = ModelProvider { request ->
                requests.add(request)
                flowOf(answer("Resumed"))
            }
            val session = AgentSession.attach(this, log, provider, fixtureModel)
            val selected = session.setLeaf("selected")
            val reopened = assertIs<SessionOpenResult.Ready>(SessionLog.open(JvmSessionStorage(path), "workspace")).log
            assertEquals(selected, reopened.snapshot().position)
            assertEquals(session.project(), reopened.project())
            assertEquals(listOf("selected", "abandoned"), reopened.snapshot().entries.map { it.id })
            val attached = AgentSession.attach(this, reopened, provider, fixtureModel)
            attached.prompt("Continue").accepted().awaitResult()
            assertEquals(listOf(Message.User("Selected branch"), Message.User("Continue")), requests.single().messages)
            assertEquals("selected", attached.snapshot().entries[2].parentId)
            attached.setLeaf(null)
            val reset = assertIs<SessionOpenResult.Ready>(SessionLog.open(JvmSessionStorage(path), "workspace")).log
            val resetSession = AgentSession.attach(this, reset, provider, fixtureModel)
            assertTrue(resetSession.agentState().messages.isEmpty())
            assertEquals(5, reset.snapshot().entries.size)
            resetSession.prompt("New root").accepted().awaitResult()
            assertNull(resetSession.snapshot().entries[5].parentId)
            assertEquals(listOf(Message.User("New root")), requests.last().messages)
        } finally {
            Files.deleteIfExists(path)
            Files.deleteIfExists(directory.resolve("session.jsonl.lock"))
            Files.delete(directory)
        }
    }

    @Test
    fun resumesFromSyncedResultsAfterTheSessionProcessIsKilledDuringAToolCall() = runBlocking {
        val directory = Files.createTempDirectory("pi-runtime-")
        val path = directory.resolve("session.jsonl")
        val entered = directory.resolve("interrupted.ready")
        val effects = directory.resolve("effects.txt")
        val output = directory.resolve("child.txt")
        try {
            val javaName = if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java"
            val java = Path.of(System.getProperty("java.home"), "bin", javaName).toString()
            val classpath = checkNotNull(System.getProperty("pi.runtime.testClasspath"))
            val process = ProcessBuilder(java, "-cp", classpath, InterruptedAgentFixture::class.java.name, directory.toString())
                .redirectErrorStream(true)
                .redirectOutput(output.toFile())
                .start()
            try {
                withTimeout(20_000) {
                    while (!Files.exists(entered)) {
                        check(process.isAlive) { "Fixture process exited: ${Files.readString(output)}" }
                        delay(20)
                    }
                }
                assertTrue(process.isAlive)
                process.destroyForcibly()
                assertTrue(process.waitFor(5, SECONDS))
            } finally {
                if (process.isAlive) {
                    process.destroyForcibly()
                    check(process.waitFor(5, SECONDS)) { "Fixture process did not exit" }
                }
            }

            assertEquals(listOf("confirmed", "interrupted"), Files.readAllLines(effects))
            val originalBytes = Files.readAllBytes(path)
            val ready = assertIs<SessionOpenResult.Ready>(SessionLog.open(JvmSessionStorage(path)))
            assertEquals(0L, ready.discardedTailBytes)
            val requests = mutableListOf<ModelRequest>()
            val provider = ModelProvider { request ->
                requests.add(request)
                flowOf(answer("Recovered"))
            }
            var executions = 0
            val tool = recordTool {
                executions++
                ToolResult(emptyList())
            }
            val session = AgentSession.attach(this, ready.log, provider, fixtureModel, ToolRegistry(listOf(tool)))
            val entries = session.snapshot().entries
            assertEquals(listOf(Kind.MESSAGE, Kind.TOOL_INTENT, Kind.TOOL_RESULT), entries.map { it.kind })
            assertEquals(entries[1].id, entries[2].intentId)
            val recovered = session.project()
            val interruptedRun = recovered.runDiagnostics.single()
            assertEquals(entries.first().id, interruptedRun.startEntryId)
            assertEquals(1L, interruptedRun.runId)
            assertNull(interruptedRun.termination)
            assertEquals(listOf("interrupted", "unstarted"), recovered.unconfirmedToolCalls.map { it.call.id })
            val budget = ContextBudget(40, 8, 20)
            val interruptedPlan = session.planContext(budget)
            assertTrue(interruptedPlan.estimate.exceedsInputLimit)
            assertNull(interruptedPlan.cut)
            assertContentEquals(originalBytes, Files.readAllBytes(path))
            assertTrue(requests.isEmpty())
            assertEquals(0, executions)

            val nextPrompt = Message.User("Continue without repeating the interrupted work")
            assertEquals(RunStopReason.Completed, session.prompt(nextPrompt).accepted().awaitResult().reason)
            val request = requests.single()
            assertEquals(recovered.messages + nextPrompt, request.messages)
            val results = request.messages.filterIsInstance<Message.ToolResult>()
            assertEquals(listOf("confirmed", "interrupted", "unstarted"), results.map { it.toolCallId })
            assertEquals(
                listOf(null, ToolFailure.Kind.OUTCOME_UNKNOWN, ToolFailure.Kind.OUTCOME_UNKNOWN),
                results.map { it.failure?.kind },
            )
            assertEquals(entries[2].payload, results.first())
            assertEquals(0, executions)
            assertEquals(listOf("confirmed", "interrupted"), Files.readAllLines(effects))
            val reopened = assertIs<SessionOpenResult.Ready>(SessionLog.open(JvmSessionStorage(path)))
            val finalSnapshot = reopened.log.snapshot()
            val finalEntries = finalSnapshot.entries
            assertEquals(RunOutcome.COMPLETED, finalEntries.last().runEnd?.outcome)
            assertEquals(listOf(interruptedRun), reopened.log.project().runDiagnostics)
            assertEquals(entries, finalEntries.dropLast(3))
            assertEquals(listOf(nextPrompt, answer("Recovered").message), finalEntries.dropLast(1).takeLast(2).map { it.payload })
            val finalBytes = Files.readAllBytes(path)
            val cut = assertNotNull(reopened.log.planContext(budget, listOf(tool.definition)).cut)
            assertEquals(finalEntries[3].id, cut.firstKeptEntryId)
            assertEquals(recovered.messages, cut.messagesToSummarize)
            assertEquals(listOf(nextPrompt, answer("Recovered").message), cut.retainedMessages)
            assertContentEquals(finalBytes, Files.readAllBytes(path))
        } finally {
            for (file in listOf(entered, effects, output, path, directory.resolve("session.jsonl.lock"))) {
                Files.deleteIfExists(file)
            }
            Files.delete(directory)
        }
    }
}

internal object InterruptedAgentFixture {
    @JvmStatic
    fun main(args: Array<String>) {
        runBlocking {
            val directory = Path.of(args.single())
            val log = SessionLog.create(JvmSessionStorage(directory.resolve("session.jsonl")), "session", "workspace", 1)
            val calls = listOf(call("confirmed"), call("interrupted"), call("unstarted"))
            val provider = ModelProvider { flowOf(ModelEvent.Finished(Message.Assistant(calls, StopReason.ToolUse))) }
            val tool = recordTool { context ->
                Files.writeString(directory.resolve("effects.txt"), "${context.toolCallId}\n", CREATE, APPEND)
                if (context.toolCallId == "interrupted") {
                    Files.createFile(directory.resolve("interrupted.ready"))
                    awaitCancellation()
                }
                ToolResult(listOf(ContentBlock.Text("Recorded ${context.toolCallId}")))
            }
            val session = AgentSession.attach(this, log, provider, fixtureModel, ToolRegistry(listOf(tool)))
            val result = session.prompt("Start the batch").accepted().awaitResult()
            error("The fixture should have been terminated while the second tool was running: ${result.reason}")
        }
    }
}
