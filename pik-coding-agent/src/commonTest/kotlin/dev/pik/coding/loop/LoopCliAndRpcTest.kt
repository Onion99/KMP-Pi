package dev.pik.coding.loop

import dev.pik.ai.api.FauxProvider
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.BuiltInModels
import dev.pik.ai.model.ModelRegistry
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.Usage
import dev.pik.ai.model.UserMessage
import dev.pik.ai.util.contentText
import dev.pik.coding.cli.parseCliArgs
import dev.pik.coding.modes.runRpcMode
import dev.pik.coding.platform.InMemoryFileSystem
import dev.pik.coding.platform.ProcessExecutor
import dev.pik.coding.platform.ProcessResult
import dev.pik.coding.resources.SettingsManager
import dev.pik.coding.sdk.CreateAgentSessionOptions
import dev.pik.coding.sdk.createAgentSession
import dev.pik.coding.session.SessionManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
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
                content = listOf(TextContent("""<pik_loop_result>{"verdict":"$v","summary":"cli round $round"}</pik_loop_result>""")),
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
        val valCode = runLoopCli(listOf("validate", "ring", "--print-plan"), config, { valOut.append(it) }, { valErr.append(it) })
        assertEquals(0, valCode, valErr.toString())
        assertTrue("\"ring-pipeline\"" in valOut.toString())

        // Removed legacy preset subcommand must be rejected
        val removedErr = StringBuilder()
        assertEquals(1, runLoopCli(listOf("self", "Removed preset"), config, {}, { removedErr.append(it) }))
        assertTrue("Unknown loop subcommand" in removedErr.toString())

        // 2. ring --mode json --run-id cli-run-1
        val runLines = mutableListOf<String>()
        val runErr = StringBuilder()
        val runCode = runLoopCli(
            listOf("ring", "Complete CLI goal", "--mode", "json", "--run-id", "cli-run-1", "--max-iterations", "5"),
            config,
            { s -> runLines += s.trim() },
            { runErr.append(it) },
        )
        assertEquals(0, runCode, runErr.toString())
        val parsedEvents = runLines.filter { it.isNotEmpty() }.map { PikAiJson.parseToJsonElement(it).jsonObject }
        assertTrue(parsedEvents.any { it["type"]?.jsonPrimitive?.contentOrNull == "loop_run_started" })
        assertTrue(parsedEvents.any { it["type"]?.jsonPrimitive?.contentOrNull == "loop_step_completed" })
        assertTrue(parsedEvents.any { it["type"]?.jsonPrimitive?.contentOrNull == "loop_run_completed" })
        assertEquals(
            "ring",
            SettingsManager.load("/repo", "/agent", fs).getLoopLastTemplate(),
            "CLI loop run should persist last used template",
        )

        // 3. list --json
        val listOut = StringBuilder()
        assertEquals(0, runLoopCli(listOf("list", "--json"), config, { listOut.append(it) }, {}))
        assertTrue("cli-run-1" in listOut.toString())

        // 4. status cli-run-1 --json
        val statusOut = StringBuilder()
        assertEquals(0, runLoopCli(listOf("status", "cli-run-1", "--json"), config, { statusOut.append(it) }, {}))
        val statusObj = PikAiJson.parseToJsonElement(statusOut.toString()).jsonObject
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
                content = listOf(TextContent("""<pik_loop_result>{"verdict":"$v","summary":"rpc step $stepCount"}</pik_loop_result>""")),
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
        inCh.send("""{"id":"1","type":"loop_start","spec":"ring","goal":"RPC loop goal","runId":"rpc-loop-1","startPaused":true}""")
        val startResp = PikAiJson.parseToJsonElement(readUntil { "\"id\":\"1\"" in it }).jsonObject
        assertEquals(true, startResp["success"]?.jsonPrimitive?.booleanOrNull)

        // Inject directive while paused
        inCh.send("""{"id":"2","type":"loop_steer","text":"Check logs"}""")
        val steerResp = PikAiJson.parseToJsonElement(readUntil { "\"id\":\"2\"" in it }).jsonObject
        assertEquals(true, steerResp["success"]?.jsonPrimitive?.booleanOrNull)

        // Resume and wait for loop_run_completed event
        inCh.send("""{"id":"3","type":"loop_resume"}""")
        readUntil { "\"id\":\"3\"" in it }
        readUntil { "\"type\":\"loop_run_completed\"" in it }

        // Query state and list
        inCh.send("""{"id":"4","type":"loop_get_state"}""")
        val stateResp = PikAiJson.parseToJsonElement(readUntil { "\"id\":\"4\"" in it }).jsonObject
        assertEquals(true, stateResp["success"]?.jsonPrimitive?.booleanOrNull)
        assertEquals("COMPLETED", stateResp["data"]?.jsonObject?.get("status")?.jsonPrimitive?.contentOrNull)

        inCh.send("""{"id":"5","type":"loop_list"}""")
        val listResp = PikAiJson.parseToJsonElement(readUntil { "\"id\":\"5\"" in it }).jsonObject
        assertEquals(true, listResp["success"]?.jsonPrimitive?.booleanOrNull)
        assertTrue("rpc-loop-1" in listResp.toString())

        inCh.close()
        rpcJob.join()
        session.close()
    }

    @Test
    fun rpcRejectsConcurrentLoopStartWithoutSpawningOrphanAndAllowsImmediateRestartAfterStop() = runTest {
        val fs = InMemoryFileSystem("/repo")
        var rogueExecutions = 0
        var restartExecutions = 0
        val faux = FauxProvider { model, ctx, _ ->
            val prompt = ctx.messages.filterIsInstance<UserMessage>().joinToString("\n") { contentText(it.content) }
            if ("ROGUE_ORPHAN_GOAL" in prompt) rogueExecutions++
            if ("CLEAN_RESTART_GOAL" in prompt) {
                restartExecutions++
                AssistantMessage(
                    content = listOf(TextContent("""<pik_loop_result>{"verdict":"DONE","summary":"restarted cleanly"}</pik_loop_result>""")),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    usage = Usage(10, 5, totalTokens = 15),
                    stopReason = StopReason.STOP,
                    timestamp = 2L,
                )
            } else {
                delay(120)
                AssistantMessage(
                    content = listOf(TextContent("""<pik_loop_result>{"verdict":"CONTINUE","summary":"still running"}</pik_loop_result>""")),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    usage = Usage(10, 5, totalTokens = 15),
                    stopReason = StopReason.STOP,
                    timestamp = 1L,
                )
            }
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
        suspend fun readUntil(predicate: (String) -> Boolean): String = withContext(Dispatchers.Default) {
            withTimeout(10_000L) {
                while (true) {
                    val line = outCh.receive()
                    if (predicate(line)) return@withTimeout line
                }
                @Suppress("UNREACHABLE_CODE")
                ""
            }
        }

        // 1. Start active run #1
        inCh.send("""{"id":"1","type":"loop_start","spec":"ring:coder","goal":"ACTIVE_RUN_1","runId":"rpc-race-1"}""")
        val r1 = PikAiJson.parseToJsonElement(readUntil { "\"id\":\"1\"" in it }).jsonObject
        assertEquals(true, r1["success"]?.jsonPrimitive?.booleanOrNull)

        // 2. Concurrent loop_start must fail AND MUST NOT launch an orphaned rogue orchestrator!
        inCh.send("""{"id":"2","type":"loop_start","spec":"ring:coder","goal":"ROGUE_ORPHAN_GOAL","runId":"rpc-rogue-2"}""")
        val r2 = PikAiJson.parseToJsonElement(readUntil { "\"id\":\"2\"" in it }).jsonObject
        assertEquals(false, r2["success"]?.jsonPrimitive?.booleanOrNull)
        withContext(Dispatchers.Default) { delay(200) }
        assertEquals(0, rogueExecutions, "Rejected loop_start must never spawn an orphaned LoopOrchestrator")

        // 3. Back-to-back loop_stop -> immediate loop_start must succeed deterministically (no race!)
        inCh.send("""{"id":"3","type":"loop_stop"}""")
        val r3 = PikAiJson.parseToJsonElement(readUntil { "\"id\":\"3\"" in it }).jsonObject
        assertEquals(true, r3["success"]?.jsonPrimitive?.booleanOrNull)

        inCh.send("""{"id":"4","type":"loop_start","spec":"ring:coder","goal":"CLEAN_RESTART_GOAL","runId":"rpc-restart-3"}""")
        val r4 = PikAiJson.parseToJsonElement(readUntil { "\"id\":\"4\"" in it }).jsonObject
        assertEquals(true, r4["success"]?.jsonPrimitive?.booleanOrNull, "Immediate loop_start after loop_stop must succeed: $r4")
        readUntil { "\"type\":\"loop_run_completed\"" in it && "\"rpc-restart-3\"" in it }
        assertEquals(1, restartExecutions)
        assertEquals(
            "ring:coder",
            SettingsManager.load("/repo", "/agent", fs).getLoopLastTemplate(),
            "RPC loop_start with spec should persist last used template",
        )

        inCh.close()
        rpcJob.join()
        session.close()
    }
}
