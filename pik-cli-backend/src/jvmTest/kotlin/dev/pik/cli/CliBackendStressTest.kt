package dev.pik.cli

import dev.pik.agent.AgentEvent
import dev.pik.agent.AgentMessage
import dev.pik.agent.toAgentMessage
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.Model
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.model.UserMessage
import dev.pik.cli.config.CliBackendsSettings
import dev.pik.cli.config.CliPermissionPolicy
import dev.pik.cli.config.SingleCliBackendConfig
import dev.pik.cli.driver.AgyCliDriver
import dev.pik.cli.driver.ClaudeStreamJsonDriver
import dev.pik.cli.driver.CliApprovalDecision
import dev.pik.cli.driver.CliApprovalHandler
import dev.pik.cli.driver.CliAvailabilityState
import dev.pik.cli.driver.CliDriver
import dev.pik.cli.driver.CliProbeStatus
import dev.pik.cli.driver.CliTurnOutcome
import dev.pik.cli.driver.CliTurnRequest
import dev.pik.cli.driver.CodexAppServerDriver
import dev.pik.cli.session.CliBackendRegistry
import java.nio.file.Files
import dev.pik.cli.process.CliProcessExitedException
import dev.pik.cli.process.CliProcessPool
import dev.pik.cli.process.JsonRpcRemoteException
import dev.pik.cli.process.JsonRpcStdioClient
import dev.pik.cli.process.LineProcessFactory
import dev.pik.cli.process.LineProcessOptions
import dev.pik.cli.process.NdjsonLineReader
import dev.pik.cli.process.PooledCliResource
import dev.pik.cli.process.ProcessKey
import dev.pik.cli.process.StdioLineProcess
import dev.pik.cli.process.spawnStdioLineProcess
import dev.pik.cli.session.CliHandoffBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Real JVM subprocess helper that echoes every UTF-8 line until EOF.
 */
public object MultiLineEchoTestSubprocess {
    @JvmStatic
    public fun main(args: Array<String>) {
        val reader = BufferedReader(InputStreamReader(System.`in`, StandardCharsets.UTF_8), 65_536)
        val writer = BufferedWriter(OutputStreamWriter(System.out, StandardCharsets.UTF_8), 65_536)
        val flushEvery = args.firstOrNull()?.toIntOrNull()?.coerceAtLeast(1) ?: 1
        var count = 0
        while (true) {
            val line = reader.readLine() ?: break
            writer.write(line)
            writer.newLine()
            count++
            if (count % flushEvery == 0) {
                writer.flush()
            }
        }
        writer.flush()
    }
}

/**
 * Lock-free, bounded-memory in-memory [StdioLineProcess] safe for high-concurrency stress & benchmarks.
 */
internal class ConcurrentFakeStdioProcess(
    private val onStdinLine: (suspend ConcurrentFakeStdioProcess.(String) -> Unit)? = null,
) : StdioLineProcess {
    private val stdout = Channel<String>(Channel.UNLIMITED)
    private val aliveFlag = AtomicBoolean(true)
    val closeCount = AtomicInteger(0)

    override val exitCode: CompletableDeferred<Int> = CompletableDeferred()
    override val isAlive: Boolean get() = aliveFlag.get()

    fun emitStdout(line: String) {
        stdout.trySend(line)
    }

    fun finish(code: Int = 0) {
        aliveFlag.set(false)
        exitCode.complete(code)
        stdout.close()
    }

    override suspend fun readLine(): String? = stdout.receiveCatching().getOrNull()

    override suspend fun writeLine(line: String) {
        if (!aliveFlag.get()) {
            throw CliProcessExitedException(if (exitCode.isCompleted) exitCode.await() else null, "")
        }
        onStdinLine?.invoke(this, line)
    }

    override fun closeStdin() = Unit
    override fun stderrTail(): String = ""

    override suspend fun close(graceMs: Long, destroyGraceMs: Long) {
        closeCount.incrementAndGet()
        aliveFlag.set(false)
        if (!exitCode.isCompleted) exitCode.complete(0)
        stdout.close()
    }
}

/**
 * High-concurrency, large-payload, crash-recovery, and real-subprocess stress tests for `:pik-cli-backend`.
 */
class CliBackendStressTest {

    @Test
    fun jsonRpcDuplexConcurrencyAndServerRequestStorm(): Unit = runBlocking(Dispatchers.Default) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val serverRespCount = AtomicInteger(0)
        val serverErrCount = AtomicInteger(0)
        val notifOrderErrors = AtomicInteger(0)
        val lastNotifSeq = AtomicInteger(-1)
        val notifReceived = AtomicInteger(0)
        val serverRequestsHandled = AtomicInteger(0)

        val proc = ConcurrentFakeStdioProcess(
            onStdinLine = { line ->
                val obj = PikAiJson.parseToJsonElement(line).jsonObject
                val method = obj["method"]?.jsonPrimitive?.contentOrNull
                val idEl = obj["id"]?.jsonPrimitive
                if (method != null && idEl != null) {
                    val seq = obj["params"]?.jsonObject?.get("seq")?.jsonPrimitive?.intOrNull ?: 0
                    emitStdout("""{"jsonrpc":"2.0","id":${idEl.content},"result":{"echo":$seq}}""")
                } else if (idEl != null && method == null) {
                    if (obj["error"] != null) {
                        serverErrCount.incrementAndGet()
                    } else {
                        serverRespCount.incrementAndGet()
                    }
                }
            },
        )

        val client = JsonRpcStdioClient(
            process = proc,
            scope = scope,
            includeJsonRpcVersion = true,
            onNotification = { _, params ->
                val seq = params?.jsonObject?.get("seq")?.jsonPrimitive?.intOrNull ?: -1
                val prev = lastNotifSeq.getAndSet(seq)
                if (seq != prev + 1) notifOrderErrors.incrementAndGet()
                notifReceived.incrementAndGet()
            },
            onServerRequest = { _, method, params ->
                serverRequestsHandled.incrementAndGet()
                val idx = params?.jsonObject?.get("idx")?.jsonPrimitive?.intOrNull ?: 0
                if (idx % 10 == 0) {
                    delay(1)
                }
                if (method == "server/fail") {
                    throw JsonRpcRemoteException(-32001, "expected failure #$idx")
                }
                buildJsonObject { put("approved", idx) }
            },
        )

        try {
            val totalNotifs = 1_000
            val totalServerReqs = 400
            val injector = launch {
                for (i in 0 until totalNotifs) {
                    proc.emitStdout("""{"jsonrpc":"2.0","method":"stream/tick","params":{"seq":$i}}""")
                    if (i < totalServerReqs) {
                        val m = if (i % 5 == 0) "server/fail" else "server/approve"
                        proc.emitStdout("""{"jsonrpc":"2.0","id":"srv-$i","method":"$m","params":{"idx":$i}}""")
                    }
                }
            }

            val clientJobs = (0 until 32).map { worker ->
                async {
                    repeat(50) { step ->
                        val seq = worker * 50 + step
                        val res = client.request(
                            "echo",
                            buildJsonObject { put("seq", seq) },
                            timeoutMs = 10_000L,
                        ).jsonObject
                        assertEquals(seq, res["echo"]?.jsonPrimitive?.intOrNull)
                    }
                }
            }

            withTimeout(15_000L) {
                injector.join()
                clientJobs.awaitAll()
                while (notifReceived.get() < totalNotifs || (serverRespCount.get() + serverErrCount.get()) < totalServerReqs) {
                    delay(5)
                }
            }

            assertEquals(totalNotifs, notifReceived.get())
            assertEquals(0, notifOrderErrors.get(), "Notifications must stay strictly ordered")
            assertEquals(totalServerReqs, serverRequestsHandled.get())
            assertEquals(totalServerReqs / 5, serverErrCount.get())
            assertEquals(totalServerReqs - (totalServerReqs / 5), serverRespCount.get())
        } finally {
            client.close()
            scope.cancel()
        }
    }

    @Test
    fun jsonRpcMidFlightEofFailsAllPendingCallersImmediately(): Unit = runBlocking(Dispatchers.Default) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val proc = ConcurrentFakeStdioProcess()
        val client = JsonRpcStdioClient(process = proc, scope = scope, includeJsonRpcVersion = false)
        try {
            val waiters = (0 until 64).map { idx ->
                async {
                    runCatching {
                        client.request("slow/op", buildJsonObject { put("i", idx) }, timeoutMs = 15_000L)
                    }.exceptionOrNull()
                }
            }
            delay(40)
            proc.finish(137)
            val errors = withTimeout(5_000L) { waiters.awaitAll() }
            assertEquals(64, errors.size)
            assertTrue(
                errors.all { it is CliProcessExitedException },
                "All pending callers must fail with CliProcessExitedException, got: ${errors.map { it?.javaClass?.simpleName }.distinct()}",
            )
        } finally {
            client.close()
            scope.cancel()
        }
    }

    @Test
    fun processPoolConcurrentMultiKeyContentionEvictionAndCloseStorm(): Unit = runBlocking(Dispatchers.Default) {
        val clock = AtomicLong(1_000L)
        val pool = CliProcessPool(idleTimeoutMs = 500L, clockMs = { clock.get() })
        val createdCount = AtomicInteger(0)
        val closedCount = AtomicInteger(0)

        class DummyResource(val id: Int) : PooledCliResource {
            private val aliveFlag = AtomicBoolean(true)
            val activeTurns = AtomicInteger(0)
            val maxConcurrentTurns = AtomicInteger(0)
            override val isAlive: Boolean get() = aliveFlag.get()
            override suspend fun close() {
                if (aliveFlag.compareAndSet(true, false)) {
                    closedCount.incrementAndGet()
                }
            }
        }

        // 1. Slow create on keyA must NOT stall unrelated keyB!
        val keyA = ProcessKey("codex-cli", "/repo-a", "fp-a")
        val keyB = ProcessKey("agy-cli", "/repo-b", "fp-b")
        val keyACreateEntered = CompletableDeferred<Unit>()
        val jobA = async {
            pool.withResource(
                key = keyA,
                create = {
                    keyACreateEntered.complete(Unit)
                    delay(350)
                    DummyResource(createdCount.incrementAndGet())
                },
                block = { res, _ -> res.id },
            )
        }
        keyACreateEntered.await()
        val t0 = System.nanoTime()
        val idB = pool.withResource(
            key = keyB,
            create = { DummyResource(createdCount.incrementAndGet()) },
            block = { res, _ -> res.id },
        )
        val keyBElapsedMs = (System.nanoTime() - t0) / 1_000_000L
        assertTrue(idB > 0)
        assertTrue(
            keyBElapsedMs < 200L,
            "Unrelated keyB should not be blocked by slow create() on keyA (took ${keyBElapsedMs}ms)",
        )
        assertTrue(jobA.await() > 0)

        // 2. Concurrent multi-key contention + idle eviction + invalidation storm
        val keys = (0 until 8).map { ProcessKey("codex-cli", "/repo-$it", "fp-$it") }
        val workers = (0 until 24).map { w ->
            async {
                repeat(20) { step ->
                    val k = keys[(w + step) % keys.size]
                    pool.withResource(
                        key = k,
                        create = { DummyResource(createdCount.incrementAndGet()) },
                        block = { res, _ ->
                            val cur = res.activeTurns.incrementAndGet()
                            res.maxConcurrentTurns.accumulateAndGet(cur, ::maxOf)
                            delay(1)
                            assertEquals(1, cur, "Single resource must serialize concurrent turns")
                            res.activeTurns.decrementAndGet()
                        },
                    )
                    if (step % 7 == 0) {
                        clock.addAndGet(600L)
                        pool.evictIdleAndDead()
                    }
                    if (step % 11 == 0) {
                        pool.invalidate(k)
                    }
                }
            }
        }
        withTimeout(15_000L) { workers.awaitAll() }
        pool.closeAll()
        assertEquals(0, pool.activeCount())
        assertEquals(createdCount.get(), closedCount.get(), "Every created pooled resource must be closed exactly once")
    }

    @Test
    fun driversRapidCancellationAndCrashStormMaintainsLifecycleSymmetry(): Unit = runBlocking(Dispatchers.Default) {
        val pool = CliProcessPool()
        val liveTempFiles = ConcurrentHashMap.newKeySet<String>()
        val codexModel = Model("default", "Codex CLI", KnownApi.CLI_CODEX, KnownProvider.CODEX_CLI, "", reasoning = true)
        val agyModel = Model("default", "AGY CLI", KnownApi.CLI_AGY, KnownProvider.AGY_CLI, "", reasoning = true)
        val claudeModel = Model("default", "Claude CLI", KnownApi.CLI_CLAUDE, KnownProvider.CLAUDE_CLI, "", reasoning = true)

        try {
            // 1. Codex: 15 rapid mid-turn cancellations + verify cancellation during handshake never falls back to exec
            val turnStartedSignals = java.util.concurrent.ConcurrentLinkedQueue<CompletableDeferred<Unit>>()
            val execFallbackCalls = AtomicInteger(0)
            val codexDriver = CodexAppServerDriver(
                processPool = pool,
                tempFileCreator = { prefix, suffix, _ ->
                    val name = "$prefix${System.nanoTime()}$suffix"
                    liveTempFiles.add(name)
                    name
                },
                tempFileDeleter = { liveTempFiles.remove(it) },
                processFactory = LineProcessFactory { opts ->
                    if (opts.args.firstOrNull() == "exec") {
                        execFallbackCalls.incrementAndGet()
                    }
                    ConcurrentFakeStdioProcess(
                        onStdinLine = { line ->
                            val obj = PikAiJson.parseToJsonElement(line).jsonObject
                            val method = obj["method"]?.jsonPrimitive?.contentOrNull
                            val id = obj["id"]?.jsonPrimitive?.contentOrNull
                            when (method) {
                                "initialize" -> emitStdout("""{"id":$id,"result":{"userAgent":"codex/0.177.4"}}""")
                                "thread/start" -> emitStdout("""{"id":$id,"result":{"thread":{"id":"th-stress"},"model":"gpt-6-luna"}}""")
                                "turn/start" -> {
                                    emitStdout("""{"id":$id,"result":{"turn":{"id":"turn-s"}}}""")
                                    emitStdout("""{"method":"turn/started","params":{"threadId":"th-stress","turn":{"id":"turn-s"}}}""")
                                    emitStdout("""{"method":"item/agentMessage/delta","params":{"delta":"working..."}}""")
                                    turnStartedSignals.poll()?.complete(Unit)
                                    // Intentionally stall until turn/interrupt or cancel
                                }
                                "turn/interrupt" -> {
                                    emitStdout("""{"id":$id,"result":{}}""")
                                    emitStdout("""{"method":"turn/completed","params":{"threadId":"th-stress","turn":{"id":"turn-s","status":"interrupted"}}}""")
                                }
                            }
                        },
                    )
                },
            )

            repeat(15) { idx ->
                val events = mutableListOf<AgentEvent>()
                val started = CompletableDeferred<Unit>()
                turnStartedSignals.add(started)
                val job = launch {
                    codexDriver.executeTurn(
                        request = CliTurnRequest(
                            cwd = "/stress-codex",
                            model = codexModel,
                            thinkingLevel = ThinkingLevel.OFF,
                            initialPrompts = listOf(UserMessage("cancel-$idx").toAgentMessage()),
                            promptText = "cancel-$idx",
                            permissionPolicy = CliPermissionPolicy.PLAN,
                            approvalHandler = CliApprovalHandler { CliApprovalDecision.Deny("headless") },
                        ),
                        emit = { synchronized(events) { events += it } },
                        onLiveSteerSink = {},
                    )
                }
                withTimeout(5_000L) { started.await() }
                delay(2)
                job.cancel(CancellationException("stress-abort-$idx"))
                withTimeout(5_000L) { job.join() }
                assertTrue(events.any { it is AgentEvent.AgentStart }, "Codex cancel #$idx missing AgentStart")
                assertTrue(events.any { it is AgentEvent.AgentEnd }, "Codex cancel #$idx missing AgentEnd")
            }
            assertEquals(0, execFallbackCalls.get(), "Cancellation must never trigger codex exec fallback")
            assertTrue(liveTempFiles.isEmpty(), "No leaked temp files after cancellation storm")

            // 1b. Cancellation during Codex app-server initialize handshake must propagate cleanly without exec fallback
            val handshakeStallDriver = CodexAppServerDriver(
                processPool = pool,
                processFactory = LineProcessFactory { opts ->
                    if (opts.args.firstOrNull() == "exec") execFallbackCalls.incrementAndGet()
                    ConcurrentFakeStdioProcess() // never replies to initialize
                },
            )
            val hsJob = launch {
                handshakeStallDriver.executeTurn(
                    request = CliTurnRequest(
                        cwd = "/stress-codex-hs",
                        model = codexModel,
                        thinkingLevel = ThinkingLevel.OFF,
                        initialPrompts = listOf(UserMessage("hs-cancel").toAgentMessage()),
                        promptText = "hs-cancel",
                        permissionPolicy = CliPermissionPolicy.PLAN,
                        approvalHandler = CliApprovalHandler { CliApprovalDecision.Deny("headless") },
                    ),
                    emit = {},
                    onLiveSteerSink = {},
                )
            }
            delay(25)
            hsJob.cancel(CancellationException("cancel-during-handshake"))
            withTimeout(5_000L) { hsJob.join() }
            assertEquals(0, execFallbackCalls.get(), "Handshake cancellation must not trigger fallback exec")

            // 2. AGY ACP: 10 sudden warm-process crash storms -> verify safe respawn and clean completion
            val agySpawns = AtomicInteger(0)
            val agyDriver = AgyCliDriver(
                processPool = pool,
                processFactory = LineProcessFactory {
                    val spawnNum = agySpawns.incrementAndGet()
                    var promptCount = 0
                    ConcurrentFakeStdioProcess(
                        onStdinLine = { line ->
                            val obj = PikAiJson.parseToJsonElement(line).jsonObject
                            val method = obj["method"]?.jsonPrimitive?.contentOrNull
                            val id = obj["id"]?.jsonPrimitive?.contentOrNull
                            when (method) {
                                "initialize" -> emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":1,"agentCapabilities":{"loadSession":false}}}""")
                                "session/new" -> emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"sessionId":"agy-s-$spawnNum","models":{"currentModelId":"gemini-4-neon-high"}}}""")
                                "session/prompt" -> {
                                    promptCount++
                                    if (promptCount == 2) {
                                        // Simulate warm process dying before any tool started
                                        finish(137)
                                    } else {
                                        emitStdout("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"agy-s-$spawnNum","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"ok-$spawnNum"}}}}""")
                                        emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"stopReason":"end_turn","usage":{"inputTokens":50,"outputTokens":10,"totalTokens":60}}}""")
                                    }
                                }
                            }
                        },
                    )
                },
            )
            repeat(10) { idx ->
                val events = mutableListOf<AgentEvent>()
                val res = runCatching {
                    agyDriver.executeTurn(
                        request = CliTurnRequest(
                            cwd = "/stress-agy",
                            model = agyModel,
                            thinkingLevel = ThinkingLevel.OFF,
                            initialPrompts = listOf(UserMessage("turn-$idx").toAgentMessage()),
                            promptText = "turn-$idx",
                            permissionPolicy = CliPermissionPolicy.PLAN,
                            approvalHandler = CliApprovalHandler { CliApprovalDecision.Deny("headless") },
                        ),
                        emit = { events += it },
                        onLiveSteerSink = {},
                    )
                }
                if (res.isSuccess) {
                    assertTrue(events.first() is AgentEvent.AgentStart)
                    assertTrue(events.last() is AgentEvent.AgentEnd)
                } else {
                    // Warm process crashed before tools and invalidated pool; next turn must succeed cleanly
                    assertTrue(res.exceptionOrNull() is CliProcessExitedException)
                }
            }
            assertTrue(agySpawns.get() >= 5, "AGY pool must respawn after warm crashes")

            // 3. Claude stream-json: 10 rapid mid-turn cancellations
            val claudeStartedSignals = java.util.concurrent.ConcurrentLinkedQueue<CompletableDeferred<Unit>>()
            val claudeDriver = ClaudeStreamJsonDriver(
                processPool = pool,
                processFactory = LineProcessFactory {
                    ConcurrentFakeStdioProcess(
                        onStdinLine = { line ->
                            val obj = PikAiJson.parseToJsonElement(line).jsonObject
                            when (obj["type"]?.jsonPrimitive?.contentOrNull) {
                                "user" -> {
                                    emitStdout("""{"type":"system","subtype":"init","session_id":"cl-stress"}""")
                                    emitStdout("""{"type":"stream_event","event":{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"partial"}}}""")
                                    claudeStartedSignals.poll()?.complete(Unit)
                                }
                                "control_request" -> {
                                    // Interrupt request
                                    emitStdout("""{"type":"result","subtype":"error_during_execution","session_id":"cl-stress","is_error":true,"errors":["Interrupted"]}""")
                                }
                            }
                        },
                    )
                },
            )
            repeat(10) { idx ->
                val events = mutableListOf<AgentEvent>()
                val started = CompletableDeferred<Unit>()
                claudeStartedSignals.add(started)
                val job = launch {
                    claudeDriver.executeTurn(
                        request = CliTurnRequest(
                            cwd = "/stress-claude",
                            model = claudeModel,
                            thinkingLevel = ThinkingLevel.OFF,
                            initialPrompts = listOf(UserMessage("cl-$idx").toAgentMessage()),
                            promptText = "cl-$idx",
                            permissionPolicy = CliPermissionPolicy.PLAN,
                            approvalHandler = CliApprovalHandler { CliApprovalDecision.Deny("headless") },
                        ),
                        emit = { synchronized(events) { events += it } },
                        onLiveSteerSink = {},
                    )
                }
                withTimeout(5_000L) { started.await() }
                delay(2)
                job.cancel(CancellationException("claude-cancel-$idx"))
                withTimeout(5_000L) { job.join() }
                assertTrue(events.any { it is AgentEvent.AgentStart }, "Claude cancel #$idx missing AgentStart")
                assertTrue(events.any { it is AgentEvent.AgentEnd }, "Claude cancel #$idx missing AgentEnd")
            }
        } finally {
            pool.closeAll()
        }
    }

    @Test
    fun ndjsonAndHandoffLargePayloadBoundedMemoryStress() {
        // 1. Feed >24 MB NDJSON including 3 oversized 6 MB lines interleaved with 10,000 valid lines
        var validLines = 0
        var overflowCount = 0
        val reader = NdjsonLineReader(
            maxLineChars = 1 * 1024 * 1024,
            onLine = { line ->
                if (line.startsWith("{\"ok\":")) validLines++
            },
            onOverflowLine = { overflowCount++ },
        )

        val chunk64k = "x".repeat(64 * 1024)
        repeat(3) { round ->
            // 1.5 MB oversized single line (exceeds 1 MB maxLineChars)
            repeat(24) { reader.feedStdout(chunk64k) }
            reader.feedStdout("\n")
            // Valid lines in mixed chunk boundaries
            val sb = StringBuilder()
            repeat(1_000) { i ->
                sb.append("""{"ok":${round * 1000 + i},"msg":"hello world"}""").append("\r\n")
            }
            val payload = sb.toString()
            var pos = 0
            while (pos < payload.length) {
                val end = (pos + 4_096).coerceAtMost(payload.length)
                reader.feedStdout(payload.substring(pos, end))
                pos = end
            }
        }
        reader.finishStdout()
        assertEquals(3, overflowCount)
        assertEquals(3_000, validLines)

        // 2. 5,000 large messages (~10 MB) -> handoff strictly bounded to 24 KB
        val hugeBody = "line-of-conversation-context-0123456789\n".repeat(50)
        val messages = List<AgentMessage>(5_000) { idx ->
            if (idx % 2 == 0) {
                UserMessage("User msg #$idx: $hugeBody", timestamp = idx.toLong()).toAgentMessage()
            } else {
                AssistantMessage(
                    content = listOf(TextContent("Assistant reply #$idx: $hugeBody")),
                    api = KnownApi.CLI_CODEX,
                    provider = KnownProvider.CODEX_CLI,
                    model = "gpt-6-luna",
                    stopReason = StopReason.STOP,
                    timestamp = idx.toLong(),
                ).toAgentMessage()
            }
        }
        val handoff = CliHandoffBuilder.buildHandoffPrefix(messages, maxChars = 24_000)
        assertTrue(!handoff.isNullOrBlank())
        assertTrue(handoff.length <= 24_000, "Handoff must respect maxChars (actual=${handoff.length})")
        assertTrue(handoff.contains("Assistant reply #4999"), "Most recent message must be retained")
        assertTrue(handoff.contains("omitted due to handoff character budget"))
    }

    @Test
    fun realJvmSubprocessMultiLineBurstAndKillStorm(): Unit = runBlocking(Dispatchers.Default) {
        val javaHome = System.getProperty("java.home")
        val isWin = System.getProperty("os.name").orEmpty().lowercase().contains("win")
        val javaBin = File(javaHome, if (isWin) "bin/java.exe" else "bin/java").absolutePath
        val classpath = System.getProperty("java.class.path")

        // Spawn 4 concurrent real OS processes, each round-tripping 250 UTF-8 JSONL lines then force-closed mid-idle
        val jobs = (0 until 4).map { worker ->
            async {
                val proc = spawnStdioLineProcess(
                    LineProcessOptions(
                        command = javaBin,
                        args = listOf(
                            "-Dfile.encoding=UTF-8",
                            "-cp",
                            classpath,
                            MultiLineEchoTestSubprocess::class.java.name,
                            "1",
                        ),
                    ),
                )
                try {
                    repeat(250) { seq ->
                        val payload = """{"worker":$worker,"seq":$seq,"text":"你好-Pik-$seq"}"""
                        proc.writeLine(payload)
                        val echoed = withTimeout(5_000L) { proc.readLine() }
                        assertEquals(payload, echoed)
                    }
                } finally {
                    proc.close(graceMs = 200L, destroyGraceMs = 500L)
                    assertFalse(proc.isAlive, "Subprocess #$worker must not remain alive after close()")
                    withTimeout(3_000L) { proc.exitCode.await() }
                }
            }
        }
        withTimeout(30_000L) { jobs.awaitAll() }
    }

    @Test
    fun concurrentDiskCacheWritesPreserveAllProvidersAndNegativeCacheInvalidatesOnAuthOrBinaryChange(): Unit = runBlocking(Dispatchers.Default) {
        val cacheFile = Files.createTempFile("pik-cli-cache-stress-", ".json").toFile()
        cacheFile.delete()
        try {
            // 1. P0-2: 16 providers completing concurrently must all persist without overwriting each other
            val customAcpMap = LinkedHashMap<String, dev.pik.cli.config.CustomAcpBackendConfig>()
            val drivers = (0 until 16).map { i ->
                val provId = "acp-worker-$i"
                customAcpMap[provId] = dev.pik.cli.config.CustomAcpBackendConfig(command = "bin-$i", enabled = true)
                object : CliDriver {
                    override val providerId = provId
                    override val api = KnownApi.CLI_ACP
                    override val capabilities = dev.pik.agent.RuntimeCapabilities(executesToolsExternally = true)
                    override suspend fun probeStatus(config: SingleCliBackendConfig) =
                        CliProbeStatus(providerId, CliAvailabilityState.READY, "/bin/bin-$i")
                    override suspend fun discoverModels(config: SingleCliBackendConfig): List<Model> {
                        delay((i % 5) * 2L)
                        return listOf(Model("model-$i", "Model $i", api, providerId, "", reasoning = true))
                    }
                    override suspend fun executeTurn(
                        request: CliTurnRequest,
                        emit: dev.pik.agent.AgentEventSink,
                        onLiveSteerSink: ((suspend (AgentMessage) -> Boolean)?) -> Unit,
                    ) = CliTurnOutcome(emptyList(), null, "acp")
                    override fun loginCommand(config: SingleCliBackendConfig) = "bin-$i" to listOf("login")
                }
            }
            val settings = CliBackendsSettings(customAcp = customAcpMap)
            val writerReg = CliBackendRegistry(
                processPool = CliProcessPool(enableBackgroundReaper = false),
                discoveryCachePath = cacheFile.absolutePath,
                executableResolver = { cmd, _ -> "/bin/$cmd" },
                fileFingerprintProvider = { "100|500" },
                authMetadataFingerprintProvider = { "auth:1" },
                pathEnvFingerprintProvider = { "path:v1" },
                platformSupported = { true },
                initialDrivers = drivers,
            )
            val discovered = writerReg.discoverModelsByProvider(settings, forceRefresh = true)
            assertEquals(16, discovered.size)
            writerReg.closeAll()

            // Fresh registry must read all 16 providers from disk with ZERO executableResolver calls (direct-stat fast path)
            val resolveCalls = AtomicInteger(0)
            val readerReg = CliBackendRegistry(
                processPool = CliProcessPool(enableBackgroundReaper = false),
                discoveryCachePath = cacheFile.absolutePath,
                executableResolver = { cmd, _ ->
                    resolveCalls.incrementAndGet()
                    "/bin/$cmd"
                },
                fileFingerprintProvider = { "100|500" },
                authMetadataFingerprintProvider = { "auth:1" },
                pathEnvFingerprintProvider = { "path:v1" },
                platformSupported = { true },
                initialDrivers = drivers,
            )
            val synced = readerReg.getCachedModelsByProviderSync(settings)
            assertEquals(16, synced.size, "All 16 concurrently written providers must survive in disk cache")
            assertEquals(0, resolveCalls.get(), "Direct-stat fast path must avoid PATH scans when pathEnvFingerprint matches")
            readerReg.closeAll()

            // 2. Axis 1b + 3: Negative disk cache avoids re-spawning, and invalidates immediately on auth/binary/PATH change
            val negFile = Files.createTempFile("pik-cli-neg-inval-", ".json").toFile()
            negFile.delete()
            try {
                var authFp = "cred:0"
                var binFp = "100|500"
                var pathFp = "path:v1"
                var shouldReturnModel = false
                val spawns = AtomicInteger(0)
                val negDriver = object : CliDriver {
                    override val providerId = KnownProvider.CLAUDE_CLI
                    override val api = KnownApi.CLI_CLAUDE
                    override val capabilities = dev.pik.agent.RuntimeCapabilities(executesToolsExternally = true)
                    override suspend fun probeStatus(config: SingleCliBackendConfig) =
                        CliProbeStatus(providerId, CliAvailabilityState.READY, "/bin/claude")
                    override suspend fun discoverModels(config: SingleCliBackendConfig): List<Model> {
                        spawns.incrementAndGet()
                        return if (shouldReturnModel) {
                            listOf(Model("claude-opus-4-6", "Opus 4.6", api, providerId, "", reasoning = true))
                        } else {
                            emptyList()
                        }
                    }
                    override suspend fun executeTurn(
                        request: CliTurnRequest,
                        emit: dev.pik.agent.AgentEventSink,
                        onLiveSteerSink: ((suspend (AgentMessage) -> Boolean)?) -> Unit,
                    ) = CliTurnOutcome(emptyList(), null, "claude")
                    override fun loginCommand(config: SingleCliBackendConfig) = "claude" to listOf("auth", "login")
                }
                val baseSettings = CliBackendsSettings()

                fun newReg() = CliBackendRegistry(
                    processPool = CliProcessPool(enableBackgroundReaper = false),
                    discoveryCachePath = negFile.absolutePath,
                    executableResolver = { cmd, _ -> if (cmd == "claude") "/bin/claude" else null },
                    fileFingerprintProvider = { binFp },
                    authMetadataFingerprintProvider = { authFp },
                    pathEnvFingerprintProvider = { pathFp },
                    platformSupported = { true },
                    initialDrivers = listOf(negDriver),
                )

                // Run 1: fails -> persists negative cache
                val r1 = newReg()
                assertTrue(r1.discoverModels(KnownProvider.CLAUDE_CLI, baseSettings).isEmpty())
                assertEquals(1, spawns.get())
                r1.closeAll()

                // Run 2 (new process): hits negative disk cache -> 0 spawns!
                val r2 = newReg()
                assertTrue(r2.discoverModels(KnownProvider.CLAUDE_CLI, baseSettings).isEmpty())
                assertEquals(1, spawns.get(), "Second process must hit negative disk cache without spawning")
                r2.closeAll()

                // User logs in -> auth file mtime changes -> instant invalidation!
                authFp = "cred:2000:512"
                shouldReturnModel = true
                val r3 = newReg()
                val live = r3.discoverModels(KnownProvider.CLAUDE_CLI, baseSettings)
                assertEquals(listOf("claude-opus-4-6"), live.map { it.id })
                assertEquals(2, spawns.get(), "Auth metadata change must immediately invalidate negative cache")
                r3.closeAll()

                // Binary upgrades -> fileFingerprint changes -> instant invalidation!
                binFp = "200|999"
                val r4 = newReg()
                assertEquals(listOf("claude-opus-4-6"), r4.discoverModels(KnownProvider.CLAUDE_CLI, baseSettings).map { it.id })
                assertEquals(3, spawns.get(), "Binary fingerprint change must immediately invalidate cache")
                r4.closeAll()

                // PATH changes -> pathEnvFingerprint changes -> instant re-resolution!
                pathFp = "path:v2"
                val r5 = newReg()
                assertTrue(r5.getCachedModelsByProviderSync(baseSettings).containsKey(KnownProvider.CLAUDE_CLI))
                r5.closeAll()
            } finally {
                negFile.delete()
            }
        } finally {
            cacheFile.delete()
        }
    }

    @Test
    fun diskCacheStaleWhileRevalidateRevalidatesAfterSoftTtlAndPreservesStaleOnTransientFailure(): Unit = runBlocking(Dispatchers.Default) {
        val cacheFile = Files.createTempFile("pik-cli-swr-", ".json").toFile()
        cacheFile.delete()
        try {
            var fakeNowMs = 1_000_000_000L
            val spawns = AtomicInteger(0)
            var liveModels: List<Model> = listOf(
                Model("gemini-helium", "Gemini Helium (AGY CLI)", KnownApi.CLI_AGY, KnownProvider.AGY_CLI, "", reasoning = true),
                Model("claude-opus-5-5", "Claude Opus 5.5 (AGY CLI)", KnownApi.CLI_AGY, KnownProvider.AGY_CLI, "", reasoning = true),
            )
            val agyDriver = object : CliDriver {
                override val providerId = KnownProvider.AGY_CLI
                override val api = KnownApi.CLI_AGY
                override val capabilities = dev.pik.agent.RuntimeCapabilities(executesToolsExternally = true)
                override suspend fun probeStatus(config: SingleCliBackendConfig) =
                    CliProbeStatus(providerId, CliAvailabilityState.READY, "/bin/agy")
                override suspend fun discoverModels(config: SingleCliBackendConfig): List<Model> =
                    discoverModels(config, forceRefresh = false)
                override suspend fun discoverModels(config: SingleCliBackendConfig, forceRefresh: Boolean): List<Model> {
                    spawns.incrementAndGet()
                    return liveModels
                }
                override suspend fun executeTurn(
                    request: CliTurnRequest,
                    emit: dev.pik.agent.AgentEventSink,
                    onLiveSteerSink: ((suspend (AgentMessage) -> Boolean)?) -> Unit,
                ) = CliTurnOutcome(emptyList(), null, "agy")
                override fun loginCommand(config: SingleCliBackendConfig) = "agy" to listOf("login")
            }
            val settings = CliBackendsSettings()

            fun newReg() = CliBackendRegistry(
                processPool = CliProcessPool(enableBackgroundReaper = false),
                discoveryCachePath = cacheFile.absolutePath,
                clockMs = { fakeNowMs },
                executableResolver = { cmd, _ -> if (cmd == "agy") "/bin/agy" else null },
                fileFingerprintProvider = { "100|500" },
                authMetadataFingerprintProvider = { "oauth_creds.json:0;settings.json:100:50" },
                pathEnvFingerprintProvider = { "path:v1" },
                platformSupported = { true },
                initialDrivers = listOf(agyDriver),
                diskModelsSoftTtlMs = 900_000L,
            )

            // 1. T=0: Cold discovery caches partial 2-model snapshot to disk.
            val r1 = newReg()
            assertEquals(listOf("gemini-helium", "claude-opus-5-5"), r1.discoverModels(KnownProvider.AGY_CLI, settings).map { it.id })
            assertEquals(1, spawns.get())
            r1.closeAll()

            // 2. T=+5m (<15m soft TTL): Fresh process hydrates synchronously AND background discoverModels hits cache (0 spawns).
            fakeNowMs += 300_000L
            val r2 = newReg()
            val syncFresh = r2.getCachedModelsByProviderSync(settings)
            assertEquals(listOf("gemini-helium", "claude-opus-5-5"), syncFresh[KnownProvider.AGY_CLI]?.map { it.id })
            assertEquals(listOf("gemini-helium", "claude-opus-5-5"), r2.discoverModels(KnownProvider.AGY_CLI, settings).map { it.id })
            assertEquals(1, spawns.get(), "Within soft TTL, background discovery must not re-spawn")
            r2.closeAll()

            // 3. T=+20m (>15m soft TTL, <24h ceiling):
            //    - Startup sync hydration STILL serves the 2 cached models immediately (0 spawns).
            //    - Transient live failure (emptyList) preserves the valid 2 cached models on disk and backs off 30s.
            fakeNowMs += 900_000L
            liveModels = emptyList()
            val r3 = newReg()
            val syncStale = r3.getCachedModelsByProviderSync(settings)
            assertEquals(listOf("gemini-helium", "claude-opus-5-5"), syncStale[KnownProvider.AGY_CLI]?.map { it.id })
            assertEquals(1, spawns.get(), "Sync hydration must never spawn")

            val afterTransientFail = r3.discoverModels(KnownProvider.AGY_CLI, settings, forceRefresh = false)
            assertEquals(listOf("gemini-helium", "claude-opus-5-5"), afterTransientFail.map { it.id })
            assertEquals(2, spawns.get(), "Stale entry past soft TTL must trigger background revalidation")

            // Immediate retry within 30s backoff must reuse preserved stale models without hammering CLI
            val withinBackoff = r3.discoverModels(KnownProvider.AGY_CLI, settings, forceRefresh = false)
            assertEquals(listOf("gemini-helium", "claude-opus-5-5"), withinBackoff.map { it.id })
            assertEquals(2, spawns.get(), "Transient failure must apply short backoff")
            r3.closeAll()

            // 4. T=+21m (past 30s backoff): Server recovers with full 4-model catalog -> SWR updates disk cache!
            fakeNowMs += 60_000L
            liveModels = listOf(
                Model("gemini-4-neon", "Gemini Neon (AGY CLI)", KnownApi.CLI_AGY, KnownProvider.AGY_CLI, "", reasoning = true),
                Model("gemini-4-carbon", "Gemini Carbon (AGY CLI)", KnownApi.CLI_AGY, KnownProvider.AGY_CLI, "", reasoning = true),
                Model("gemini-helium", "Gemini Helium (AGY CLI)", KnownApi.CLI_AGY, KnownProvider.AGY_CLI, "", reasoning = true),
                Model("claude-opus-5-5", "Claude Opus 5.5 (AGY CLI)", KnownApi.CLI_AGY, KnownProvider.AGY_CLI, "", reasoning = true),
            )
            val r4 = newReg()
            // Still hydrates the preserved 2-model disk cache synchronously (transient failure didn't wipe it)
            assertEquals(listOf("gemini-helium", "claude-opus-5-5"), r4.getCachedModelsByProviderSync(settings)[KnownProvider.AGY_CLI]?.map { it.id })
            // Background revalidation recovers all 4 models and persists them to disk
            val recovered = r4.discoverModels(KnownProvider.AGY_CLI, settings, forceRefresh = false)
            assertEquals(listOf("gemini-4-neon", "gemini-4-carbon", "gemini-helium", "claude-opus-5-5"), recovered.map { it.id })
            assertEquals(3, spawns.get())
            r4.closeAll()

            // 5. Next process immediately hydrates all 4 models synchronously with 0 spawns
            val r5 = newReg()
            assertEquals(
                listOf("gemini-4-neon", "gemini-4-carbon", "gemini-helium", "claude-opus-5-5"),
                r5.getCachedModelsByProviderSync(settings)[KnownProvider.AGY_CLI]?.map { it.id },
            )
            assertEquals(
                listOf("gemini-4-neon", "gemini-4-carbon", "gemini-helium", "claude-opus-5-5"),
                r5.discoverModels(KnownProvider.AGY_CLI, settings, forceRefresh = false).map { it.id },
            )
            assertEquals(3, spawns.get(), "Recovered fresh disk cache must serve next process with 0 spawns")
            r5.closeAll()
        } finally {
            cacheFile.delete()
        }
    }
}
