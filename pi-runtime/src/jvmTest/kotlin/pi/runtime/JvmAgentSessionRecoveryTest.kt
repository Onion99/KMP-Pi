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
import pi.session.JvmSessionStorage
import pi.session.SessionLog
import pi.session.SessionOpenResult
import pi.session.SessionRecord.Kind

class JvmAgentSessionRecoveryTest {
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
            assertEquals(listOf("interrupted", "unstarted"), recovered.unconfirmedToolCalls.map { it.call.id })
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
            val finalEntries = reopened.log.snapshot().entries
            assertEquals(entries, finalEntries.dropLast(2))
            assertEquals(listOf(nextPrompt, answer("Recovered").message), finalEntries.takeLast(2).map { it.payload })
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
