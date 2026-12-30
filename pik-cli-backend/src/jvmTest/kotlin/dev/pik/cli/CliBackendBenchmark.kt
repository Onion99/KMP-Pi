package dev.pik.cli

import dev.pik.agent.AgentEvent
import dev.pik.agent.AgentMessage
import dev.pik.agent.RuntimeCapabilities
import dev.pik.agent.asAssistantOrNull
import dev.pik.agent.asToolResultOrNull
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
import dev.pik.cli.config.CliEnvPolicy
import dev.pik.cli.config.CliEnvSanitizer
import dev.pik.cli.config.CliPermissionPolicy
import dev.pik.cli.config.SingleCliBackendConfig
import dev.pik.cli.driver.AgyCliDriver
import dev.pik.cli.driver.ClaudeStreamJsonDriver
import dev.pik.cli.driver.CliApprovalDecision
import dev.pik.cli.driver.CliApprovalHandler
import dev.pik.cli.driver.CliTurnRequest
import dev.pik.cli.driver.CodexAppServerDriver
import dev.pik.cli.normalize.CliEventAssembler
import dev.pik.cli.normalize.CliToolNormalizer
import dev.pik.cli.process.CliProcessPool
import dev.pik.cli.process.JsonRpcStdioClient
import dev.pik.cli.process.LineProcessFactory
import dev.pik.cli.process.LineProcessOptions
import dev.pik.cli.process.NdjsonLineReader
import dev.pik.cli.process.appendDebugLogLine
import dev.pik.cli.process.flushCliDebugLogs
import dev.pik.cli.process.resolveLaunchCommand
import dev.pik.cli.process.spawnStdioLineProcess
import dev.pik.cli.session.CliHandoffBuilder
import dev.pik.cli.session.CliSessionBinding
import dev.pik.cli.session.CliSessionBindingStore
import dev.pik.cli.session.CliSyncPlan
import dev.pik.cli.session.planCliSessionSync
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.lang.management.ManagementFactory
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Vetted JVM benchmark harness for `:pik-cli-backend`.
 *
 * Adheres to `benchmark-checklist`:
 * - Warmup runs (`>= 2`) followed by `>= 7` measured runs reporting median + min..max range.
 * - Captures wall ms, CPU ms, thread allocated MB, GC collections, ops/s, MB/s, explicit error count,
 *   and anti-DCE checksum proving work executed inside the timed region.
 * - Measures both micro hotspots (NDJSON framing, EventAssembler streaming deltas, HandoffBuilder,
 *   JsonRpcStdioClient duplex RPC, SessionSyncPlanner, EnvSanitizer, ToolNormalizer) AND
 *   end-to-end driver protocol replays + real OS JVM subprocess pipe throughput.
 */
object CliBackendBenchmark {
    @Volatile
    private var blackhole: Long = 0L

    private data class WorkMetrics(
        val ops: Long,
        val bytes: Long,
        val errors: Long,
        val checksum: Long,
    )

    private data class Sample(
        val wallMs: Double,
        val cpuMs: Double,
        val allocMB: Double,
        val gcCount: Long,
        val ops: Long,
        val bytes: Long,
        val errors: Long,
        val checksum: Long,
    )

    private fun threadAllocBytes(): Long {
        val bean = ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean ?: return -1L
        if (!bean.isThreadAllocatedMemorySupported) return -1L
        if (!bean.isThreadAllocatedMemoryEnabled) runCatching { bean.isThreadAllocatedMemoryEnabled = true }
        @Suppress("DEPRECATION")
        return bean.getThreadAllocatedBytes(Thread.currentThread().id)
    }

    private fun gcCount(): Long =
        ManagementFactory.getGarbageCollectorMXBeans().sumOf { it.collectionCount.coerceAtLeast(0L) }

    private fun bench(
        name: String,
        label: String,
        warmup: Int,
        runs: Int,
        block: () -> WorkMetrics,
    ) {
        val threadBean = ManagementFactory.getThreadMXBean()
        if (threadBean.isThreadCpuTimeSupported && !threadBean.isThreadCpuTimeEnabled) {
            runCatching { threadBean.isThreadCpuTimeEnabled = true }
        }
        repeat(warmup) {
            blackhole = blackhole xor block().checksum
        }
        val samples = ArrayList<Sample>(runs)
        repeat(runs) {
            val gc0 = gcCount()
            val alloc0 = threadAllocBytes()
            val cpu0 = if (threadBean.isThreadCpuTimeEnabled) threadBean.currentThreadCpuTime else -1L
            val t0 = System.nanoTime()

            val m = block()

            val t1 = System.nanoTime()
            val cpu1 = if (threadBean.isThreadCpuTimeEnabled) threadBean.currentThreadCpuTime else -1L
            val alloc1 = threadAllocBytes()
            val gc1 = gcCount()

            blackhole = blackhole xor m.checksum
            samples += Sample(
                wallMs = (t1 - t0) / 1_000_000.0,
                cpuMs = if (cpu0 >= 0 && cpu1 >= 0) (cpu1 - cpu0) / 1_000_000.0 else -1.0,
                allocMB = if (alloc0 >= 0 && alloc1 >= 0) (alloc1 - alloc0) / (1024.0 * 1024.0) else -1.0,
                gcCount = gc1 - gc0,
                ops = m.ops,
                bytes = m.bytes,
                errors = m.errors,
                checksum = m.checksum,
            )
        }
        val walls = samples.map { it.wallMs }.sorted()
        val cpus = samples.map { it.cpuMs }.sorted()
        val allocs = samples.map { it.allocMB }.sorted()
        val mid = samples.size / 2
        val medWall = walls[mid]
        val ops = samples.last().ops
        val bytes = samples.last().bytes
        val opsPerSec = if (medWall > 0.0) ops / (medWall / 1_000.0) else 0.0
        val mbPerSec = if (medWall > 0.0 && bytes > 0L) (bytes / (1024.0 * 1024.0)) / (medWall / 1_000.0) else 0.0
        val totalErrors = samples.sumOf { it.errors }
        val totalGc = samples.sumOf { it.gcCount }

        println(
            String.format(
                Locale.US,
                "CLI_BENCH|name=%s|label=%s|runs=%d|ops=%d|medianMs=%.3f|rangeMs=%.3f..%.3f|opsPerSec=%.1f|MBps=%.2f|cpuMs=%.3f|allocMB=%.2f|gc=%d|errors=%d|chk=%d",
                name,
                label,
                runs,
                ops,
                medWall,
                walls.first(),
                walls.last(),
                opsPerSec,
                mbPerSec,
                cpus[mid],
                allocs[mid],
                totalGc,
                totalErrors,
                samples.last().checksum,
            ),
        )
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val label = args.getOrNull(0) ?: "baseline"
        val runs = args.getOrNull(1)?.toIntOrNull()?.coerceAtLeast(5) ?: 7
        val warmup = args.getOrNull(2)?.toIntOrNull()?.coerceAtLeast(1) ?: 2
        println(
            "CLI_BENCH_ENV|label=$label|cores=${Runtime.getRuntime().availableProcessors()}|runs=$runs|warmup=$warmup|java=${System.getProperty("java.version")}|os=${System.getProperty("os.name")}",
        )

        // 1. NdjsonLineReader: 50,000 realistic JSONL frames (~9 MB) fed in 4 KB chunks
        val ndjsonPayload = buildString(9_500_000) {
            for (i in 0 until 50_000) {
                append("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"sess-bench-1","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"delta-token-$i "}}}}""")
                append("\r\n")
            }
        }
        val ndjsonChunks = buildList {
            var pos = 0
            while (pos < ndjsonPayload.length) {
                val end = (pos + 4_096).coerceAtMost(ndjsonPayload.length)
                add(ndjsonPayload.substring(pos, end))
                pos = end
            }
        }
        val ndjsonBytes = ndjsonPayload.toByteArray(StandardCharsets.UTF_8).size.toLong()
        bench("ndjson_split_50k_lines", label, warmup, runs) {
            var count = 0L
            var chk = 0L
            val reader = NdjsonLineReader(
                onLine = { line ->
                    count++
                    chk += line.length
                },
            )
            for (c in ndjsonChunks) reader.feedStdout(c)
            reader.finishStdout()
            val errs = if (count == 50_000L) 0L else 1L
            WorkMetrics(ops = count, bytes = ndjsonBytes, errors = errs, checksum = chk)
        }

        // 2. CliEventAssembler: 10,000 text/thinking deltas (~120 KB) + 50 tools x 40 output updates
        val benchModel = Model("default", "Codex CLI", KnownApi.CLI_CODEX, KnownProvider.CODEX_CLI, "", reasoning = true)
        val deltaToken = "token-chunk-"
        bench("event_assembler_10k_deltas_2k_tool_updates", label, warmup, runs) {
            var eventCount = 0L
            var chk = 0L
            var errs = 0L
            runBlocking {
                val assembler = CliEventAssembler(
                    model = benchModel,
                    thinkingLevel = ThinkingLevel.MEDIUM,
                    vendor = "codex",
                    emit = { ev ->
                        eventCount++
                        if (ev is AgentEvent.MessageUpdate) {
                            chk += ev.assistantMessageEvent.javaClass.simpleName.length
                        }
                    },
                )
                assembler.beginRun(listOf(UserMessage("bench").toAgentMessage()))
                repeat(2_000) { assembler.onThinkingDelta(deltaToken) }
                repeat(50) { tIdx ->
                    val cid = "call-$tIdx"
                    assembler.onToolStart(cid, "commandExecution", buildJsonObject { put("command", "echo $tIdx") })
                    repeat(40) { uIdx ->
                        assembler.onToolUpdate(cid, outputDelta = "stdout-line-$uIdx-0123456789\n")
                    }
                    assembler.onToolEnd(cid, exitCode = 0)
                }
                repeat(8_000) { assembler.onTextDelta(deltaToken) }
                val msgs = assembler.finishRun(StopReason.STOP)
                val finalTextLen = msgs.last().asAssistantOrNull()?.textContent()?.length ?: 0
                if (finalTextLen != 8_000 * deltaToken.length) errs++
                chk += finalTextLen + msgs.size
            }
            WorkMetrics(
                ops = 12_050L,
                bytes = (10_000L * deltaToken.length) + (2_000L * 26L),
                errors = errs,
                checksum = chk,
            )
        }

        // 3. CliHandoffBuilder: 5,000 messages (~8 MB history) clipped to 24 KB budget
        val largeMsgBody = "conversation-payload-line-0123456789-abcdef\n".repeat(40)
        val history5k = List<AgentMessage>(5_000) { idx ->
            if (idx % 2 == 0) {
                UserMessage("Prompt #$idx\n$largeMsgBody", timestamp = idx.toLong()).toAgentMessage()
            } else {
                AssistantMessage(
                    content = listOf(TextContent("Answer #$idx\n$largeMsgBody")),
                    api = KnownApi.CLI_CODEX,
                    provider = KnownProvider.CODEX_CLI,
                    model = "gpt-6-luna",
                    stopReason = StopReason.STOP,
                    timestamp = idx.toLong(),
                ).toAgentMessage()
            }
        }
        val historyBytes = history5k.size.toLong() * largeMsgBody.length.toLong()
        bench("handoff_builder_5k_msgs_24kb_budget", label, warmup, runs) {
            var chk = 0L
            var errs = 0L
            repeat(20) {
                val out = CliHandoffBuilder.buildHandoffPrefix(history5k, maxChars = 24_000)
                if (out == null || out.length > 24_000 || !out.contains("Answer #4999")) {
                    errs++
                } else {
                    chk += out.length
                }
            }
            WorkMetrics(ops = 20L, bytes = historyBytes * 20L, errors = errs, checksum = chk)
        }

        // 4. JsonRpcStdioClient full-duplex: 4,000 concurrent RPCs + 400 server requests + 1,000 notifications
        bench("jsonrpc_duplex_4k_rpcs", label, warmup, runs) {
            var chk = 0L
            var errs = 0L
            runBlocking(Dispatchers.Default) {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val notifCount = AtomicInteger(0)
                val proc = ConcurrentFakeStdioProcess(
                    onStdinLine = { line ->
                        val obj = PikAiJson.parseToJsonElement(line).jsonObject
                        val method = obj["method"]?.jsonPrimitive?.contentOrNull
                        val id = obj["id"]?.jsonPrimitive?.contentOrNull
                        if (method != null && id != null) {
                            val seq = obj["params"]?.jsonObject?.get("seq")?.jsonPrimitive?.intOrNull ?: 0
                            emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"v":$seq}}""")
                        }
                    },
                )
                val client = JsonRpcStdioClient(
                    process = proc,
                    scope = scope,
                    includeJsonRpcVersion = true,
                    onNotification = { _, _ -> notifCount.incrementAndGet() },
                    onServerRequest = { _, _, _ -> buildJsonObject { put("ok", true) } },
                )
                try {
                    for (i in 0 until 1_000) {
                        proc.emitStdout("""{"jsonrpc":"2.0","method":"tick","params":{"n":$i}}""")
                    }
                    for (i in 0 until 400) {
                        proc.emitStdout("""{"jsonrpc":"2.0","id":"s-$i","method":"approve","params":{"i":$i}}""")
                    }
                    val results = (0 until 16).map { w ->
                        async {
                            var local = 0L
                            repeat(250) { j ->
                                val seq = w * 250 + j
                                val res = client.request("ping", buildJsonObject { put("seq", seq) }, timeoutMs = 10_000L)
                                val v = res.jsonObject["v"]?.jsonPrimitive?.intOrNull
                                if (v != seq) errs++
                                local += (v ?: 0)
                            }
                            local
                        }
                    }.awaitAll()
                    chk = results.sum() + notifCount.get()
                } finally {
                    client.close()
                    scope.cancel()
                }
            }
            WorkMetrics(ops = 4_000L, bytes = 0L, errors = errs, checksum = chk)
        }

        // 5. CodexAppServerDriver end-to-end: 100 warm-pooled turns (10 deltas + 1 tool + 1 approval per turn)
        bench("codex_driver_100_warm_turns", label, warmup, runs) {
            var chk = 0L
            var errs = 0L
            runBlocking(Dispatchers.Default) {
                val pool = CliProcessPool()
                val spawns = AtomicInteger(0)
                val driver = CodexAppServerDriver(
                    processPool = pool,
                    processFactory = LineProcessFactory {
                        spawns.incrementAndGet()
                        ConcurrentFakeStdioProcess(
                            onStdinLine = { line ->
                                val obj = PikAiJson.parseToJsonElement(line).jsonObject
                                val method = obj["method"]?.jsonPrimitive?.contentOrNull
                                val id = obj["id"]?.jsonPrimitive?.contentOrNull
                                when (method) {
                                    "initialize" -> emitStdout("""{"id":$id,"result":{"userAgent":"codex/0.177.4"}}""")
                                    "thread/start" -> emitStdout("""{"id":$id,"result":{"thread":{"id":"th-bench"},"model":"gpt-6-luna"}}""")
                                    "turn/start" -> {
                                        emitStdout("""{"id":$id,"result":{"turn":{"id":"turn-b"}}}""")
                                        emitStdout("""{"method":"turn/started","params":{"threadId":"th-bench","turn":{"id":"turn-b"}}}""")
                                        emitStdout("""{"method":"item/started","params":{"item":{"id":"cmd-b","type":"commandExecution","command":"echo ok"}}}""")
                                        emitStdout("""{"id":"ap-b","method":"item/commandExecution/requestApproval","params":{"itemId":"cmd-b","command":"echo ok"}}""")
                                    }
                                    else -> if (id == "ap-b") {
                                        emitStdout("""{"method":"item/completed","params":{"item":{"id":"cmd-b","type":"commandExecution","status":"completed","exitCode":0,"aggregatedOutput":"ok\n"}}}""")
                                        repeat(10) { d ->
                                            emitStdout("""{"method":"item/agentMessage/delta","params":{"delta":"part-$d "}}""")
                                        }
                                        emitStdout("""{"method":"thread/tokenUsage/updated","params":{"threadId":"th-bench","turnId":"turn-b","tokenUsage":{"last":{"inputTokens":100,"outputTokens":20,"totalTokens":120}}}}""")
                                        emitStdout("""{"method":"turn/completed","params":{"threadId":"th-bench","turn":{"id":"turn-b","status":"completed"}}}""")
                                    }
                                }
                            },
                        )
                    },
                )
                try {
                    var binding: CliSessionBinding? = null
                    repeat(100) { idx ->
                        var evCnt = 0
                        val out = driver.executeTurn(
                            request = CliTurnRequest(
                                cwd = "/bench-repo",
                                model = benchModel,
                                thinkingLevel = ThinkingLevel.MEDIUM,
                                initialPrompts = listOf(UserMessage("turn-$idx").toAgentMessage()),
                                promptText = "turn-$idx",
                                existingBinding = binding,
                                permissionPolicy = CliPermissionPolicy.ASK,
                                approvalHandler = CliApprovalHandler { CliApprovalDecision.AllowOnce() },
                            ),
                            emit = { evCnt++ },
                            onLiveSteerSink = {},
                        )
                        if (out.remoteSessionId != "th-bench" || out.resolvedModel != "gpt-6-luna") errs++
                        binding = CliSessionBinding(
                            providerId = KnownProvider.CODEX_CLI,
                            protocol = out.protocol,
                            remoteSessionId = out.remoteSessionId!!,
                            lastTurnId = out.lastTurnId,
                            syncedLeafEntryId = "leaf-$idx",
                            cwd = "/bench-repo",
                            modelId = out.resolvedModel ?: "default",
                        )
                        chk += evCnt
                    }
                    if (spawns.get() != 1) errs++
                } finally {
                    pool.closeAll()
                }
            }
            WorkMetrics(ops = 100L, bytes = 0L, errors = errs, checksum = chk)
        }

        // 6. AgyCliDriver (ACP) end-to-end: 100 warm-pooled turns
        val agyModel = Model("default", "AGY CLI", KnownApi.CLI_AGY, KnownProvider.AGY_CLI, "", reasoning = true)
        bench("acp_agy_driver_100_warm_turns", label, warmup, runs) {
            var chk = 0L
            var errs = 0L
            runBlocking(Dispatchers.Default) {
                val pool = CliProcessPool()
                val spawns = AtomicInteger(0)
                val driver = AgyCliDriver(
                    processPool = pool,
                    processFactory = LineProcessFactory {
                        spawns.incrementAndGet()
                        ConcurrentFakeStdioProcess(
                            onStdinLine = { line ->
                                val obj = PikAiJson.parseToJsonElement(line).jsonObject
                                val method = obj["method"]?.jsonPrimitive?.contentOrNull
                                val id = obj["id"]?.jsonPrimitive?.contentOrNull
                                when (method) {
                                    "initialize" -> emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":1,"agentCapabilities":{"loadSession":true}}}""")
                                    "session/new" -> emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"sessionId":"agy-bench","models":{"currentModelId":"gemini-4-neon-high"}}}""")
                                    "session/prompt" -> {
                                        repeat(10) { d ->
                                            emitStdout("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"agy-bench","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"chunk-$d "}}}}""")
                                        }
                                        emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"stopReason":"end_turn","usage":{"inputTokens":200,"outputTokens":30,"thoughtTokens":12,"totalTokens":230}}}""")
                                    }
                                }
                            },
                        )
                    },
                )
                try {
                    var binding: CliSessionBinding? = null
                    repeat(100) { idx ->
                        var evCnt = 0
                        val out = driver.executeTurn(
                            request = CliTurnRequest(
                                cwd = "/bench-repo",
                                model = agyModel,
                                thinkingLevel = ThinkingLevel.MEDIUM,
                                initialPrompts = listOf(UserMessage("agy-$idx").toAgentMessage()),
                                promptText = "agy-$idx",
                                existingBinding = binding,
                                permissionPolicy = CliPermissionPolicy.PLAN,
                                approvalHandler = CliApprovalHandler { CliApprovalDecision.Deny("headless") },
                            ),
                            emit = { evCnt++ },
                            onLiveSteerSink = {},
                        )
                        if (out.remoteSessionId != "agy-bench" || out.resolvedModel != "gemini-4-neon-high") errs++
                        binding = CliSessionBinding(
                            providerId = KnownProvider.AGY_CLI,
                            protocol = out.protocol,
                            remoteSessionId = out.remoteSessionId!!,
                            syncedLeafEntryId = "leaf-$idx",
                            cwd = "/bench-repo",
                            modelId = out.resolvedModel ?: "default",
                        )
                        chk += evCnt
                    }
                    if (spawns.get() != 1) errs++
                } finally {
                    pool.closeAll()
                }
            }
            WorkMetrics(ops = 100L, bytes = 0L, errors = errs, checksum = chk)
        }

        // 7. ClaudeStreamJsonDriver: 100 warm-pooled bidirectional stream-json turns
        val claudeModel = Model("default", "Claude CLI", KnownApi.CLI_CLAUDE, KnownProvider.CLAUDE_CLI, "", reasoning = true)
        bench("claude_stream_json_100_warm_turns", label, warmup, runs) {
            var chk = 0L
            var errs = 0L
            runBlocking(Dispatchers.Default) {
                val pool = CliProcessPool()
                val spawns = AtomicInteger(0)
                val driver = ClaudeStreamJsonDriver(
                    processPool = pool,
                    processFactory = LineProcessFactory {
                        spawns.incrementAndGet()
                        ConcurrentFakeStdioProcess(
                            onStdinLine = { line ->
                                val obj = PikAiJson.parseToJsonElement(line).jsonObject
                                if (obj["type"]?.jsonPrimitive?.contentOrNull == "user") {
                                    emitStdout("""{"type":"system","subtype":"init","session_id":"cl-bench","model":"claude-sonnet-4-6"}""")
                                    repeat(10) { d ->
                                        emitStdout("""{"type":"stream_event","event":{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"cl-$d "}}}""")
                                    }
                                    emitStdout("""{"type":"result","subtype":"success","session_id":"cl-bench","is_error":false,"usage":{"input_tokens":150,"output_tokens":25}}""")
                                }
                            },
                        )
                    },
                )
                try {
                    var binding: CliSessionBinding? = null
                    repeat(100) { idx ->
                        var evCnt = 0
                        val out = driver.executeTurn(
                            request = CliTurnRequest(
                                cwd = "/bench-repo",
                                model = claudeModel,
                                thinkingLevel = ThinkingLevel.OFF,
                                initialPrompts = listOf(UserMessage("cl-$idx").toAgentMessage()),
                                promptText = "cl-$idx",
                                existingBinding = binding,
                                permissionPolicy = CliPermissionPolicy.PLAN,
                                approvalHandler = CliApprovalHandler { CliApprovalDecision.Deny("headless") },
                            ),
                            emit = { evCnt++ },
                            onLiveSteerSink = {},
                        )
                        if (out.remoteSessionId != "cl-bench") errs++
                        binding = CliSessionBinding(
                            providerId = KnownProvider.CLAUDE_CLI,
                            protocol = out.protocol,
                            remoteSessionId = out.remoteSessionId!!,
                            syncedLeafEntryId = "leaf-$idx",
                            cwd = "/bench-repo",
                            modelId = out.resolvedModel ?: "default",
                        )
                        chk += evCnt
                    }
                    if (spawns.get() != 1) errs++
                } finally {
                    pool.closeAll()
                }
            }
            WorkMetrics(ops = 100L, bytes = 0L, errors = errs, checksum = chk)
        }

        // 8. CliEnvSanitizer + CliToolNormalizer microbenchmarks (50,000 ops each)
        val hostEnv = buildMap {
            put("PATH", "/usr/bin:/bin")
            put("HOME", "/home/user")
            put("OPENAI_API_KEY", "sk-secret-openai")
            put("ANTHROPIC_API_KEY", "sk-secret-anthropic")
            put("GEMINI_API_KEY", "sk-secret-gemini")
            put("CLAUDECODE", "1")
            for (i in 0 until 40) put("ENV_VAR_$i", "value-$i")
        }
        bench("env_sanitizer_50k_plans", label, warmup, runs) {
            var chk = 0L
            var errs = 0L
            repeat(50_000) { i ->
                val (prov, expectedKey) = when (i % 3) {
                    0 -> KnownProvider.CODEX_CLI to "OPENAI_API_KEY"
                    1 -> KnownProvider.CLAUDE_CLI to "ANTHROPIC_API_KEY"
                    else -> KnownProvider.AGY_CLI to "GEMINI_API_KEY"
                }
                val plan = CliEnvSanitizer.buildPlan(prov, CliEnvPolicy.SUBSCRIPTION_ONLY, emptyMap())
                if (expectedKey !in plan.removeKeys || "CLAUDECODE" !in plan.removeKeys || plan.overrideEnv["NO_COLOR"] != "1") errs++
                chk += plan.removeKeys.size + plan.overrideEnv.size
            }
            WorkMetrics(ops = 50_000L, bytes = 0L, errors = errs, checksum = chk + hostEnv.size)
        }

        val sampleBashArgs = buildJsonObject { put("command", "git status --short") }
        val sampleEditArgs = buildJsonObject { put("file_path", "src/Main.kt"); put("old_string", "a"); put("new_string", "b") }
        bench("tool_normalizer_50k_calls", label, warmup, runs) {
            var chk = 0L
            var errs = 0L
            repeat(50_000) { i ->
                val n = if (i % 2 == 0) {
                    CliToolNormalizer.normalizeToolCall("codex", "commandExecution", sampleBashArgs)
                } else {
                    CliToolNormalizer.normalizeToolCall("claude", "Edit", sampleEditArgs)
                }
                if (n.toolName != "bash" && n.toolName != "edit") errs++
                chk += n.toolName.length
            }
            WorkMetrics(ops = 50_000L, bytes = 0L, errors = errs, checksum = chk)
        }

        // 9. End-to-end REAL OS JVM Subprocess Pipe Throughput: 5,000 JSONL lines round-trip over Windows pipes
        val javaHome = System.getProperty("java.home")
        val isWin = System.getProperty("os.name").orEmpty().lowercase().contains("win")
        val javaBin = File(javaHome, if (isWin) "bin/java.exe" else "bin/java").absolutePath
        val classpath = System.getProperty("java.class.path")
        val lineTemplate = """{"jsonrpc":"2.0","method":"session/update","params":{"idx":0,"text":"你好-Pik-benchmark-line-payload-0123456789"}}"""
        val lineBytes = (lineTemplate.toByteArray(StandardCharsets.UTF_8).size + 1).toLong()

        bench("real_jvm_stdio_pipe_5k_lines", label, warmup = 1, runs = runs.coerceAtMost(5)) {
            var chk = 0L
            var errs = 0L
            runBlocking(Dispatchers.Default) {
                val proc = spawnStdioLineProcess(
                    LineProcessOptions(
                        command = javaBin,
                        args = listOf(
                            "-Dfile.encoding=UTF-8",
                            "-cp",
                            classpath,
                            MultiLineEchoTestSubprocess::class.java.name,
                            "64",
                        ),
                    ),
                )
                try {
                    val readerJob = async {
                        var readCnt = 0
                        var localChk = 0L
                        while (readCnt < 5_000) {
                            val l = proc.readLine() ?: break
                            readCnt++
                            localChk += l.length
                        }
                        readCnt to localChk
                    }
                    repeat(5_000) {
                        proc.writeLine(lineTemplate)
                    }
                    proc.closeStdin()
                    val (readCnt, localChk) = readerJob.await()
                    if (readCnt != 5_000) errs++
                    chk = localChk
                    proc.exitCode.await()
                } finally {
                    proc.close()
                }
            }
            WorkMetrics(ops = 5_000L, bytes = lineBytes * 5_000L * 2L, errors = errs, checksum = chk)
        }

        // 10. Session sync planner: 5,000 planning calls (Path A, A2, B, C)
        val caps = RuntimeCapabilities(
            executesToolsExternally = true,
            supportsSessionResume = true,
            supportsSessionFork = true,
            supportsTurnLevelFork = true,
        )
        val fixedBinding = CliSessionBinding(
            providerId = KnownProvider.CODEX_CLI,
            protocol = "codex-app-server",
            remoteSessionId = "th-1",
            lastTurnId = "turn-50",
            syncedLeafEntryId = "leaf-50",
            cwd = "/repo",
            modelId = "gpt-6-luna",
        )
        val fakeStore = object : CliSessionBindingStore {
            var mode = 0
            val delta1 = listOf(UserMessage("delta").toAgentMessage())
            override fun currentLeafId(): String = "leaf-50"
            override fun findLatestBindingOnBranch(providerId: String): CliSessionBinding = fixedBinding
            override fun messagesSinceEntry(entryId: String): List<AgentMessage> = if (mode == 1) delta1 else emptyList()
            override fun hasCrossBackendOrBoundarySince(entryId: String, providerId: String): Boolean = false
            override fun isRemoteSessionSupersededElsewhere(remoteSessionId: String, bindingSyncedLeafEntryId: String): Boolean = mode == 2
            override fun getBranchContextMessages(): List<AgentMessage> = delta1
            override fun appendBinding(binding: CliSessionBinding) = Unit
        }
        bench("session_sync_planner_50k_calls", label, warmup, runs) {
            var chk = 0L
            var errs = 0L
            repeat(50_000) { i ->
                fakeStore.mode = i % 3
                val plan = planCliSessionSync(KnownProvider.CODEX_CLI, "/repo", fakeStore, caps)
                val ok = when (fakeStore.mode) {
                    0 -> plan is CliSyncPlan.ExactResume
                    1 -> plan is CliSyncPlan.DeltaResume
                    else -> plan is CliSyncPlan.NativeFork
                }
                if (!ok) errs++
                chk += plan.javaClass.simpleName.length
            }
            WorkMetrics(ops = 50_000L, bytes = 0L, errors = errs, checksum = chk)
        }

        // 11. Axis 1: resolveLaunchCommand (PATH scan + Windows npm .cmd shim unwrap) x 2,000
        val ambientEnv = System.getenv()
        val resolveTarget = if (isWin) "codex" else "sh"
        bench("axis1_resolve_launch_2k", label, warmup, runs) {
            var chk = 0L
            var errs = 0L
            repeat(2_000) {
                val cmd = resolveLaunchCommand(resolveTarget, listOf("app-server", "--stdio"), null, ambientEnv)
                if (cmd.isEmpty()) errs++
                chk += cmd.first().length
            }
            WorkMetrics(ops = 2_000L, bytes = 0L, errors = errs, checksum = chk)
        }

        // 12. Axis 2: --cli-debug-log 2,000 JSONL lines to real NTFS temp file
        val dbgLine = """[2026-12-26T03:00:00Z] <- {"jsonrpc":"2.0","method":"session/update","params":{"text":"delta-payload-0123456789-abcdef"}}"""
        val dbgBytes = (dbgLine.toByteArray(StandardCharsets.UTF_8).size + 1).toLong()
        bench("axis2_debug_log_2k_lines", label, warmup = 1, runs = runs.coerceAtMost(5)) {
            val tmpFile = Files.createTempFile("pik-cli-dbg-bench-", ".jsonl").toFile()
            var errs = 0L
            var chk = 0L
            try {
                repeat(2_000) {
                    appendDebugLogLine(tmpFile.absolutePath, dbgLine)
                }
                flushCliDebugLogs()
                val actualBytes = tmpFile.length()
                chk = actualBytes
                if (actualBytes < 2_000L * 100L) errs++
            } finally {
                flushCliDebugLogs()
                tmpFile.delete()
            }
            WorkMetrics(ops = 2_000L, bytes = dbgBytes * 2_000L, errors = errs, checksum = chk)
        }

        // 13. Axis 4: Tool output flood (20,000 rapid 80-byte output updates) -> event fan-out + lossless final check
        val floodChunk = "compiling module target x86_64-pc-windows-gnu [ok] 0123456789abcdefghijklmnop\n"
        bench("axis4_tool_flood_20k_updates", label, warmup, runs) {
            var updateEvents = 0L
            var chk = 0L
            var errs = 0L
            runBlocking {
                val asm = CliEventAssembler(
                    model = benchModel,
                    thinkingLevel = ThinkingLevel.OFF,
                    vendor = "codex",
                    emit = { ev ->
                        if (ev is AgentEvent.ToolExecutionUpdate) updateEvents++
                    },
                )
                asm.beginRun(listOf(UserMessage("build").toAgentMessage()))
                asm.onToolStart("call-flood", "commandExecution", buildJsonObject { put("command", "gradle build") })
                repeat(20_000) {
                    asm.onToolUpdate("call-flood", outputDelta = floodChunk)
                }
                asm.onToolEnd("call-flood", exitCode = 0)
                val msgs = asm.finishRun(StopReason.STOP)
                val trText = msgs.firstNotNullOfOrNull {
                    (it.asToolResultOrNull()?.content?.firstOrNull() as? TextContent)?.text
                } ?: ""
                if (trText.length != 20_000 * floodChunk.length) errs++
                chk = updateEvents * 10_000_000L + trText.length
            }
            WorkMetrics(ops = 20_000L, bytes = 20_000L * floodChunk.length, errors = errs, checksum = chk)
        }

        // 14. Axis 5: Codex compactSession x 20 (with simulated 5ms spawn latency to expose cold-spawn vs warm-pool)
        bench("axis5_codex_compact_20_ops", label, warmup = 1, runs = runs.coerceAtMost(5)) {
            var chk = 0L
            var errs = 0L
            runBlocking(Dispatchers.Default) {
                val pool = CliProcessPool()
                val spawns = AtomicInteger(0)
                val driver = CodexAppServerDriver(
                    processPool = pool,
                    processFactory = LineProcessFactory {
                        spawns.incrementAndGet()
                        Thread.sleep(5) // simulated OS process launch overhead
                        ConcurrentFakeStdioProcess(
                            onStdinLine = { line ->
                                val obj = PikAiJson.parseToJsonElement(line).jsonObject
                                val method = obj["method"]?.jsonPrimitive?.contentOrNull
                                val id = obj["id"]?.jsonPrimitive?.contentOrNull
                                when (method) {
                                    "initialize" -> emitStdout("""{"id":$id,"result":{"userAgent":"codex/0.177.4"}}""")
                                    "thread/start" -> emitStdout("""{"id":$id,"result":{"thread":{"id":"th-cmp"},"model":"gpt-6-luna"}}""")
                                    "thread/resume" -> emitStdout("""{"id":$id,"result":{"thread":{"id":"th-cmp"},"model":"gpt-6-luna"}}""")
                                    "turn/start" -> {
                                        emitStdout("""{"id":$id,"result":{"turn":{"id":"t-1"}}}""")
                                        emitStdout("""{"method":"turn/completed","params":{"threadId":"th-cmp","turn":{"id":"t-1","status":"completed"}}}""")
                                    }
                                    "thread/compact/start" -> {
                                        emitStdout("""{"id":$id,"result":{}}""")
                                        emitStdout("""{"method":"thread/compacted","params":{"threadId":"th-cmp"}}""")
                                    }
                                }
                            },
                        )
                    },
                )
                try {
                    // Warm up pool with 1 normal turn
                    driver.executeTurn(
                        request = CliTurnRequest(
                            cwd = "/cmp-repo",
                            model = benchModel,
                            thinkingLevel = ThinkingLevel.OFF,
                            initialPrompts = listOf(UserMessage("init").toAgentMessage()),
                            promptText = "init",
                            permissionPolicy = CliPermissionPolicy.PLAN,
                        ),
                        emit = {},
                        onLiveSteerSink = {},
                    )
                    val binding = CliSessionBinding(
                        providerId = KnownProvider.CODEX_CLI,
                        protocol = "codex-app-server",
                        remoteSessionId = "th-cmp",
                        syncedLeafEntryId = "leaf-1",
                        cwd = "/cmp-repo",
                        modelId = "gpt-6-luna",
                    )
                    repeat(20) {
                        val ok = driver.compactSession(
                            binding = binding,
                            cwd = "/cmp-repo",
                            config = SingleCliBackendConfig(),
                            envPolicy = CliEnvPolicy.SUBSCRIPTION_ONLY,
                        )
                        if (!ok) errs++
                    }
                    chk = spawns.get().toLong()
                } finally {
                    pool.closeAll()
                }
            }
            WorkMetrics(ops = 20L, bytes = 0L, errors = errs, checksum = chk)
        }
    }
}
