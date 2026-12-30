package dev.pik.cli

import dev.pik.agent.AgentEvent
import dev.pik.agent.asAssistantOrNull
import dev.pik.agent.toAgentMessage
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.Model
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.model.UserMessage
import dev.pik.cli.config.CliEnvPolicy
import dev.pik.cli.config.CliPermissionPolicy
import dev.pik.cli.config.SingleCliBackendConfig
import dev.pik.cli.driver.AcpCliDriver
import dev.pik.cli.driver.ClaudeStreamJsonDriver
import dev.pik.cli.driver.CliApprovalDecision
import dev.pik.cli.driver.CliApprovalHandler
import dev.pik.cli.driver.CliTurnRequest
import dev.pik.cli.driver.CodexAppServerDriver
import dev.pik.cli.process.CliProcessPool
import dev.pik.cli.process.LineProcessFactory
import dev.pik.cli.process.LineProcessOptions
import dev.pik.cli.process.PooledCliResource
import dev.pik.cli.process.ProcessKey
import dev.pik.cli.process.spawnStdioLineProcess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AuditFixCliBackendTest {

    private fun codexRequest(modelId: String = "gpt-5.3-codex"): CliTurnRequest = CliTurnRequest(
        model = Model(
            id = modelId,
            name = modelId,
            api = KnownApi.CLI_CODEX,
            provider = KnownProvider.CODEX_CLI,
            baseUrl = "cli://codex-cli",
        ),
        cwd = "/repo",
        thinkingLevel = ThinkingLevel.OFF,
        initialPrompts = listOf(UserMessage("hi").toAgentMessage()),
        promptText = "hi",
        permissionPolicy = CliPermissionPolicy.YOLO,
        envPolicy = CliEnvPolicy.SUBSCRIPTION_ONLY,
        backendConfig = SingleCliBackendConfig(command = "codex"),
        approvalHandler = CliApprovalHandler { CliApprovalDecision.AllowOnce() },
    )

    @Test
    fun codexMidTurnCrashFailsPromptlyWithoutHanging(): Unit = runBlocking(Dispatchers.Default) {
        val pool = CliProcessPool(enableBackgroundReaper = false)
        val driver = CodexAppServerDriver(
            processPool = pool,
            executableResolver = { cmd, _ -> cmd },
            backgroundDispatcher = Dispatchers.Default,
            processFactory = LineProcessFactory { opts ->
                FakeStdioLineProcess(
                    options = opts,
                    onStdinLine = { line ->
                        val obj = PikAiJson.parseToJsonElement(line).jsonObject
                        val method = obj["method"]?.jsonPrimitive?.contentOrNull
                        val id = obj["id"]?.jsonPrimitive?.contentOrNull
                        when (method) {
                            "initialize" -> emitStdout("""{"id":$id,"result":{"userAgent":"codex/1.0"}}""")
                            "thread/start" -> emitStdout("""{"id":$id,"result":{"thread":{"id":"th-crash"}}}""")
                            "turn/start" -> {
                                emitStdout("""{"id":$id,"result":{"turn":{"id":"turn-crash"}}}""")
                                emitStdout("""{"method":"item/agentMessage/delta","params":{"threadId":"th-crash","delta":"partial"}}""")
                                // Simulate sudden child crash right after turn/start succeeded
                                finish(137)
                            }
                        }
                    },
                )
            },
        )

        val events = mutableListOf<AgentEvent>()
        try {
            val outcome = withTimeout(3_000L) {
                driver.executeTurn(codexRequest(), emit = { events += it }, onLiveSteerSink = {})
            }
            val lastAsst = outcome.messages.lastOrNull()?.asAssistantOrNull()
            assertEquals(StopReason.ERROR, lastAsst?.stopReason, "Mid-turn crash must terminate with ERROR, got $outcome")
        } finally {
            driver.close()
            pool.closeAll()
        }
    }

    @Test
    fun jvmStdioLineProcessCloseDoesNotDeadlockWhenWriteLineBlockedOnFullPipe(): Unit = runBlocking(Dispatchers.IO) {
        val javaExe = File(System.getProperty("java.home"), "bin/java").let { base ->
            if (File(base.path + ".exe").exists()) base.path + ".exe" else base.path
        }
        // Spawn a JVM child that sleeps without reading stdin (using jshell/java or standard classless sleep)
        // We invoke `java -version`? No, we need a process that stays alive without draining stdin.
        val isWin = System.getProperty("os.name").lowercase().contains("win")
        val opts = if (isWin) {
            LineProcessOptions(
                command = "powershell.exe",
                args = listOf("-NoProfile", "-NonInteractive", "-Command", "Start-Sleep -Seconds 30"),
            )
        } else {
            LineProcessOptions(command = "sleep", args = listOf("30"))
        }
        val proc = spawnStdioLineProcess(opts)
        val payload = "A".repeat(32_768)
        val writerStarted = CompletableDeferred<Unit>()
        val writerJob = launch(Dispatchers.IO) {
            writerStarted.complete(Unit)
            runCatching {
                repeat(200) {
                    proc.writeLine(payload)
                }
            }
        }
        writerStarted.await()
        delay(150L) // let writer fill OS pipe buffer and block inside BufferedOutputStream.write/flush

        withTimeout(4_000L) {
            proc.close(graceMs = 100L, destroyGraceMs = 500L)
            writerJob.join()
        }
        assertTrue(!proc.isAlive, "Process must be dead after close()")
    }

    @Test
    fun cliProcessPoolDecrementsActiveBorrowersOnCancelUnderContention(): Unit = runBlocking(Dispatchers.Default) {
        val pool = CliProcessPool(maxEntries = 2, idleTimeoutMs = 1L, enableBackgroundReaper = false)
        val closedCount = AtomicInteger(0)
        val enteredBlock = CompletableDeferred<Unit>()
        val key = ProcessKey("codex-cli", "/repo", "fp-cancel")

        val borrower = launch {
            pool.withResource(
                key = key,
                create = {
                    object : PooledCliResource {
                        private val c = AtomicBoolean(false)
                        override var isAlive: Boolean = true
                        override suspend fun close() {
                            if (c.compareAndSet(false, true)) {
                                isAlive = false
                                closedCount.incrementAndGet()
                            }
                        }
                    }
                },
                block = { _, _ ->
                    enteredBlock.complete(Unit)
                    delay(10_000L)
                },
            )
        }
        enteredBlock.await()

        // Race cancellation against poolMutex contention from invalidate / evictIdleAndDead
        val contender = launch {
            repeat(50) {
                pool.evictIdleAndDead()
            }
        }
        borrower.cancel()
        withTimeout(3_000L) {
            borrower.join()
            contender.join()
        }

        // If activeBorrowers leaked, invalidate() would NOT close the resource!
        pool.invalidate(key)
        assertEquals(1, closedCount.get(), "Cancelled borrower must release activeBorrowers so invalidate closes resource")
        assertEquals(0, pool.activeCount())
        pool.closeAll()
    }

    @Test
    fun persistentCliDriversRethrowCancellationExceptionInsteadOfSwallowing(): Unit = runBlocking(Dispatchers.Default) {
        // 1. CodexAppServerDriver
        run {
            val pool = CliProcessPool(enableBackgroundReaper = false)
            val turnStarted = CompletableDeferred<Unit>()
            val driver = CodexAppServerDriver(
                processPool = pool,
                backgroundDispatcher = Dispatchers.Default,
                processFactory = LineProcessFactory { opts ->
                    FakeStdioLineProcess(
                        options = opts,
                        onStdinLine = { line ->
                            val obj = PikAiJson.parseToJsonElement(line).jsonObject
                            val method = obj["method"]?.jsonPrimitive?.contentOrNull
                            val id = obj["id"]?.jsonPrimitive?.contentOrNull
                            when (method) {
                                "initialize" -> emitStdout("""{"id":$id,"result":{"userAgent":"codex/1.0"}}""")
                                "thread/start" -> emitStdout("""{"id":$id,"result":{"thread":{"id":"th-1"}}}""")
                                "turn/start" -> {
                                    emitStdout("""{"id":$id,"result":{"turn":{"id":"turn-1"}}}""")
                                    turnStarted.complete(Unit)
                                }
                                "turn/interrupt" -> {
                                    emitStdout("""{"id":$id,"result":{}}""")
                                    emitStdout("""{"method":"turn/completed","params":{"threadId":"th-1","turn":{"id":"turn-1","status":"interrupted"}}}""")
                                }
                            }
                        },
                    )
                },
            )
            try {
                val job = async {
                    driver.executeTurn(codexRequest(), emit = {}, onLiveSteerSink = {})
                }
                withTimeout(3_000L) { turnStarted.await() }
                job.cancel(CancellationException("user cancelled codex"))
                assertFailsWith<CancellationException> { job.await() }
            } finally {
                driver.close()
                pool.closeAll()
            }
        }

        // 2. ClaudeStreamJsonDriver
        run {
            val pool = CliProcessPool(enableBackgroundReaper = false)
            val turnStarted = CompletableDeferred<Unit>()
            val driver = ClaudeStreamJsonDriver(
                processPool = pool,
                executableResolver = { cmd, _ -> cmd },
                processFactory = LineProcessFactory { opts ->
                    FakeStdioLineProcess(
                        options = opts,
                        onStdinLine = { line ->
                            val obj = PikAiJson.parseToJsonElement(line).jsonObject
                            when (obj["type"]?.jsonPrimitive?.contentOrNull) {
                                "user" -> {
                                    emitStdout("""{"type":"system","subtype":"init","session_id":"cl-1"}""")
                                    emitStdout("""{"type":"stream_event","event":{"type":"content_block_delta","delta":{"type":"text_delta","text":"hi"}}}""")
                                    turnStarted.complete(Unit)
                                }
                                "control_request" -> {
                                    emitStdout("""{"type":"result","subtype":"error_during_execution","is_error":true,"result":"interrupted"}""")
                                }
                            }
                        },
                    )
                },
            )
            try {
                val req = CliTurnRequest(
                    model = Model("claude-sonnet-4-6", "Claude", KnownApi.CLI_CLAUDE, KnownProvider.CLAUDE_CLI, "cli://claude-cli"),
                    cwd = "/repo",
                    thinkingLevel = ThinkingLevel.OFF,
                    initialPrompts = listOf(UserMessage("hi").toAgentMessage()),
                    promptText = "hi",
                    permissionPolicy = CliPermissionPolicy.YOLO,
                    envPolicy = CliEnvPolicy.SUBSCRIPTION_ONLY,
                    backendConfig = SingleCliBackendConfig(command = "claude"),
                    approvalHandler = CliApprovalHandler { CliApprovalDecision.AllowOnce() },
                )
                val job = async { driver.executeTurn(req, emit = {}, onLiveSteerSink = {}) }
                withTimeout(3_000L) { turnStarted.await() }
                job.cancel(CancellationException("user cancelled claude"))
                assertFailsWith<CancellationException> { job.await() }
            } finally {
                driver.close()
                pool.closeAll()
            }
        }

        // 3. AcpCliDriver
        run {
            val pool = CliProcessPool(enableBackgroundReaper = false)
            val turnStarted = CompletableDeferred<Unit>()
            val driver = AcpCliDriver(
                providerId = KnownProvider.ACP_CLI,
                api = KnownApi.CLI_ACP,
                protocolLabel = "acp-test",
                defaultCommand = "acp",
                defaultLaunchArgs = listOf("--experimental-acp"),
                processPool = pool,
                executableResolver = { cmd, _ -> cmd },
                backgroundDispatcher = Dispatchers.Default,
                processFactory = LineProcessFactory { opts ->
                    FakeStdioLineProcess(
                        options = opts,
                        onStdinLine = { line ->
                            val obj = PikAiJson.parseToJsonElement(line).jsonObject
                            val method = obj["method"]?.jsonPrimitive?.contentOrNull
                            val id = obj["id"]?.jsonPrimitive?.contentOrNull
                            when (method) {
                                "initialize" -> emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":1,"agentCapabilities":{}}}""")
                                "session/new" -> emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"sessionId":"acp-1"}}""")
                                "session/set_model", "session/set_config_option" -> emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{}}""")
                                "session/prompt" -> {
                                    turnStarted.complete(Unit)
                                }
                                "session/cancel" -> {
                                    emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"stopReason":"cancelled"}}""")
                                }
                            }
                        },
                    )
                },
            )
            try {
                val req = CliTurnRequest(
                    model = Model("gemini-2.5-pro", "Gemini", KnownApi.CLI_ACP, KnownProvider.ACP_CLI, "cli://acp-cli"),
                    cwd = "/repo",
                    thinkingLevel = ThinkingLevel.OFF,
                    initialPrompts = listOf(UserMessage("hi").toAgentMessage()),
                    promptText = "hi",
                    permissionPolicy = CliPermissionPolicy.YOLO,
                    envPolicy = CliEnvPolicy.SUBSCRIPTION_ONLY,
                    backendConfig = SingleCliBackendConfig(command = "acp"),
                    approvalHandler = CliApprovalHandler { CliApprovalDecision.AllowOnce() },
                )
                val job = async { driver.executeTurn(req, emit = {}, onLiveSteerSink = {}) }
                withTimeout(3_000L) { turnStarted.await() }
                job.cancel(CancellationException("user cancelled acp"))
                assertFailsWith<CancellationException> { job.await() }
            } finally {
                driver.close()
                pool.closeAll()
            }
        }
    }
}
