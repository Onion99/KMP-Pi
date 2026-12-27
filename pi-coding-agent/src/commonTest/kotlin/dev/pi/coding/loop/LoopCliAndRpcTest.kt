package dev.pi.coding.loop

import dev.pi.ai.api.FauxProvider
import dev.pi.ai.model.AssistantMessage
import dev.pi.ai.model.BuiltInModels
import dev.pi.ai.model.ModelRegistry
import dev.pi.ai.model.PiAiJson
import dev.pi.ai.model.StopReason
import dev.pi.ai.model.TextContent
import dev.pi.ai.model.Usage
import dev.pi.coding.cli.parseCliArgs
import dev.pi.coding.modes.runRpcMode
import dev.pi.coding.platform.InMemoryFileSystem
import dev.pi.coding.platform.ProcessExecutor
import dev.pi.coding.platform.ProcessResult
import dev.pi.coding.sdk.CreateAgentSessionOptions
import dev.pi.coding.sdk.createAgentSession
import dev.pi.coding.session.SessionManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LoopCliAndRpcTest {

    private val noopProc = object : ProcessExecutor {
        override suspend fun execute(
            command: String,
            cwd: String,
            timeoutMs: Long?,
            onOutputChunk: suspend (String) -> Unit,
        ): ProcessResult = ProcessResult("", exitCode = 1)
    }

    @Test
    fun cliArgsParsesLoopAndResumeLoopFlags() {
        val parsed = parseCliArgs(listOf("--loop", "ring:coder,reviewer", "--resume-loop", "loop-abc", "Ship it"))
        assertTrue(parsed.errors.isEmpty())
        assertEquals("ring:coder,reviewer", parsed.loopSpec)
        assertEquals("loop-abc", parsed.resumeLoopId)
        assertEquals(listOf("Ship it"), parsed.messages)
    }

    @Test
    fun loopCliValidateRunJsonListAndStatusWorkEndToEnd() = runTest {
        val fs = InMemoryFileSystem("/repo")
        var round = 0
        val faux = FauxProvider { model, _, _ ->
            round++
            val v = if (round >= 2) "DONE" else "CONTINUE"
            AssistantMessage(
                content = listOf(TextContent("""<pi_loop_result>{"verdict":"$v","summary":"cli round $round"}</pi_loop_result>""")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(input = 30, output = 10, totalTokens = 40),
                stopReason = StopReason.STOP,
                timestamp = round.toLong(),
            )
        }
        val config = LoopCliRunConfig(
            cwd = "/repo",
            agentDir = "/agent",
            sessionDir = "/sessions",
            fs = fs,
            processExecutor = noopProc,
            hostFactory = { trusted, _ ->
                LoopRuntimeHost.create(
                    cwd = "/repo",
                    agentDir = "/agent",
                    sessionDir = "/sessions",
                    fs = fs,
                    processExecutor = noopProc,
                    modelRegistry = ModelRegistry(),
                    streamFn = { m, c, o -> faux.stream(m, c, o) },
                    defaultModel = BuiltInModels.all.first(),
                    trustProjectConfig = trusted,
                    enableMcp = false,
                )
            },
        )

        // 1. validate --print-plan
        val valOut = StringBuilder()
        val valErr = StringBuilder()
        val valCode = runLoopCli(listOf("validate", "self", "--print-plan"), config, { valOut.append(it) }, { valErr.append(it) })
        assertEquals(0, valCode, valErr.toString())
        assertTrue("\"self-loop\"" in valOut.toString())

        // 2. self --mode json --run-id cli-run-1
        val runLines = mutableListOf<String>()
        val runErr = StringBuilder()
        val runCode = runLoopCli(
            listOf("self", "Complete CLI goal", "--mode", "json", "--run-id", "cli-run-1", "--max-iterations", "5"),
            config,
            { s -> runLines += s.trim() },
            { runErr.append(it) },
        )
        assertEquals(0, runCode, runErr.toString())
        val parsedEvents = runLines.filter { it.isNotEmpty() }.map { PiAiJson.parseToJsonElement(it).jsonObject }
        assertTrue(parsedEvents.any { it["type"]?.jsonPrimitive?.contentOrNull == "loop_run_started" })
        assertTrue(parsedEvents.any { it["type"]?.jsonPrimitive?.contentOrNull == "loop_step_completed" })
        assertTrue(parsedEvents.any { it["type"]?.jsonPrimitive?.contentOrNull == "loop_run_completed" })

        // 3. list --json
        val listOut = StringBuilder()
        assertEquals(0, runLoopCli(listOf("list", "--json"), config, { listOut.append(it) }, {}))
        assertTrue("cli-run-1" in listOut.toString())

        // 4. status cli-run-1 --json
        val statusOut = StringBuilder()
        assertEquals(0, runLoopCli(listOf("status", "cli-run-1", "--json"), config, { statusOut.append(it) }, {}))
        val statusObj = PiAiJson.parseToJsonElement(statusOut.toString()).jsonObject
        assertEquals("COMPLETED", statusObj["status"]?.jsonPrimitive?.contentOrNull)
    }

    @Test
    fun rpcModeLoopCommandsExecuteFullLifecycleAndStreamEvents() = runTest {
        val fs = InMemoryFileSystem("/repo")
        var stepCount = 0
        val faux = FauxProvider { model, _, _ ->
            stepCount++
            val v = if (stepCount >= 2) "DONE" else "CONTINUE"
            AssistantMessage(
                content = listOf(TextContent("""<pi_loop_result>{"verdict":"$v","summary":"rpc step $stepCount"}</pi_loop_result>""")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(input = 25, output = 15, totalTokens = 40),
                stopReason = StopReason.STOP,
                timestamp = stepCount.toLong(),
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

        val inCh = Channel<String>(Channel.UNLIMITED)
        val outCh = Channel<String>(Channel.UNLIMITED)

        val rpcJob = launch(Dispatchers.Default) {
            runRpcMode(
                session = session,
                readLine = { inCh.receiveCatching().getOrNull() },
                writeLine = { line -> outCh.send(line) },
            )
        }

        val collected = mutableListOf<String>()
        suspend fun readUntil(predicate: (String) -> Boolean): String = withContext(Dispatchers.Default) {
            withTimeout(10_000L) {
                while (true) {
                    val line = outCh.receive()
                    collected += line
                    if (predicate(line)) return@withTimeout line
                }
                @Suppress("UNREACHABLE_CODE")
                ""
            }
        }

        // Start paused loop via RPC
        inCh.send("""{"id":"1","type":"loop_start","spec":"self","goal":"RPC loop goal","runId":"rpc-loop-1","startPaused":true}""")
        val startResp = PiAiJson.parseToJsonElement(readUntil { "\"id\":\"1\"" in it }).jsonObject
        assertEquals(true, startResp["success"]?.jsonPrimitive?.booleanOrNull)

        // Inject directive while paused
        inCh.send("""{"id":"2","type":"loop_steer","text":"Check logs"}""")
        val steerResp = PiAiJson.parseToJsonElement(readUntil { "\"id\":\"2\"" in it }).jsonObject
        assertEquals(true, steerResp["success"]?.jsonPrimitive?.booleanOrNull)

        // Resume and wait for loop_run_completed event
        inCh.send("""{"id":"3","type":"loop_resume"}""")
        readUntil { "\"id\":\"3\"" in it }
        readUntil { "\"type\":\"loop_run_completed\"" in it }

        // Query state and list
        inCh.send("""{"id":"4","type":"loop_get_state"}""")
        val stateResp = PiAiJson.parseToJsonElement(readUntil { "\"id\":\"4\"" in it }).jsonObject
        assertEquals(true, stateResp["success"]?.jsonPrimitive?.booleanOrNull)
        assertEquals("COMPLETED", stateResp["data"]?.jsonObject?.get("status")?.jsonPrimitive?.contentOrNull)

        inCh.send("""{"id":"5","type":"loop_list"}""")
        val listResp = PiAiJson.parseToJsonElement(readUntil { "\"id\":\"5\"" in it }).jsonObject
        assertEquals(true, listResp["success"]?.jsonPrimitive?.booleanOrNull)
        assertTrue("rpc-loop-1" in listResp.toString())

        inCh.close()
        rpcJob.join()
        session.close()
    }
}
