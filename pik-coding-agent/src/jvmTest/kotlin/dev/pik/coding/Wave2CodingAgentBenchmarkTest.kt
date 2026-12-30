package dev.pik.coding

import dev.pik.ai.api.FauxProvider
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.BuiltInModels
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ToolCall
import dev.pik.ai.model.Usage
import dev.pik.coding.compaction.collectEntriesForBranchSummary
import dev.pik.coding.mcp.McpManager
import dev.pik.coding.platform.InMemoryFileSystem
import dev.pik.coding.platform.defaultFileSystem
import dev.pik.coding.resources.ProjectTrustStore
import dev.pik.coding.resources.TrustStatus
import dev.pik.coding.sdk.CreateAgentSessionOptions
import dev.pik.coding.sdk.createAgentSession
import dev.pik.coding.session.SessionManager
import dev.pik.coding.tools.GrepTool
import dev.pik.mcp.config.McpExposure
import dev.pik.mcp.config.McpHttpServerConfig
import dev.pik.mcp.protocol.JsonRpcRequest
import dev.pik.mcp.protocol.JsonRpcSuccessResponse
import dev.pik.mcp.transport.McpSendOptions
import dev.pik.mcp.transport.TransportEvents
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Vetted JVM benchmark harness for Wave 2 `:pik-coding-agent` optimizations (Axes A & B + MCP glob).
 * Run with `-Dpi.wave2.bench=true -Dpi.bench.label=baseline|after`.
 */
class Wave2CodingAgentBenchmarkTest {
    private data class WorkResult(val workCount: Long, val errors: Long, val checksum: Long)
    private data class Sample(
        val wallMs: Double,
        val cpuMs: Double,
        val allocMB: Double,
        val gcCount: Long,
        val workCount: Long,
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

    private fun bench(name: String, label: String, warmup: Int = 1, runs: Int = 5, block: () -> WorkResult) {
        val tb = ManagementFactory.getThreadMXBean()
        if (tb.isThreadCpuTimeSupported && !tb.isThreadCpuTimeEnabled) runCatching { tb.isThreadCpuTimeEnabled = true }
        var bh = 0L
        repeat(warmup) { bh = bh * 31L + block().checksum }
        val samples = ArrayList<Sample>(runs)
        repeat(runs) {
            val gc0 = gcCount()
            val alloc0 = threadAllocBytes()
            val cpu0 = if (tb.isThreadCpuTimeEnabled) tb.currentThreadCpuTime else -1L
            val t0 = System.nanoTime()
            val r = block()
            val t1 = System.nanoTime()
            val cpu1 = if (tb.isThreadCpuTimeEnabled) tb.currentThreadCpuTime else -1L
            val alloc1 = threadAllocBytes()
            val gc1 = gcCount()
            bh = bh * 31L + r.checksum
            samples += Sample(
                wallMs = (t1 - t0) / 1_000_000.0,
                cpuMs = if (cpu0 >= 0 && cpu1 >= 0) (cpu1 - cpu0) / 1_000_000.0 else -1.0,
                allocMB = if (alloc0 >= 0 && alloc1 >= 0) (alloc1 - alloc0) / (1024.0 * 1024.0) else -1.0,
                gcCount = gc1 - gc0,
                workCount = r.workCount,
                errors = r.errors,
                checksum = r.checksum,
            )
        }
        val walls = samples.map { it.wallMs }.sorted()
        val cpus = samples.map { it.cpuMs }.sorted()
        val allocs = samples.map { it.allocMB }.sorted()
        val mid = samples.size / 2
        val errs = samples.sumOf { it.errors }
        val gcs = samples.sumOf { it.gcCount }
        println(
            String.format(
                Locale.US,
                "W2_CODING|name=%s|label=%s|runs=%d|medianMs=%.4f|rangeMs=%.4f..%.4f|cpuMs=%.4f|allocMB=%.3f|gc=%d|work=%d|errors=%d|chk=%d|bh=%d",
                name, label, runs, walls[mid], walls.first(), walls.last(), cpus[mid], allocs[mid], gcs,
                samples.last().workCount, errs, samples.last().checksum, bh,
            ),
        )
        assertEquals(0L, errs, "Benchmark $name reported errors")
    }

    private fun buildLargeLazySessionJsonl(
        entryPairs: Int,
        withCompactionAtEnd: Boolean,
        withSiblingBranch: Boolean = false,
    ): String {
        val sb = StringBuilder(entryPairs * 4500)
        sb.append("""{"type":"session","version":3,"id":"sess-w2","timestamp":"2026-12-29T00:00:00Z","cwd":"/repo"}""").append('\n')
        val bigToolPayload = "line of realistic tool output 0123456789abcdef ".repeat(70) // ~3.3 KB per tool result
        var prevId: String? = null
        var seq = 0
        for (i in 0 until entryPairs) {
            val uId = "e${++seq}"
            val parentJson = prevId?.let { "\"$it\"" } ?: "null"
            sb.append("""{"type":"message","id":"$uId","parentId":$parentJson,"timestamp":"2026-12-29T00:00:01Z","message":{"role":"user","content":[{"type":"text","text":"user prompt #$i"}],"timestamp":100}}""").append('\n')
            val aId = "e${++seq}"
            sb.append("""{"type":"message","id":"$aId","parentId":"$uId","timestamp":"2026-12-29T00:00:02Z","message":{"role":"assistant","content":[{"type":"text","text":"ok $i"}],"api":"openai-responses","provider":"openai","model":"gpt-4o","usage":{"input":10,"output":5,"cacheRead":0,"cacheWrite":0,"totalTokens":15,"cost":{"input":0.0,"output":0.0,"cacheRead":0.0,"cacheWrite":0.0,"total":0.001}},"stopReason":"stop","timestamp":101}}""").append('\n')
            val tId = "e${++seq}"
            sb.append("""{"type":"message","id":"$tId","parentId":"$aId","timestamp":"2026-12-29T00:00:03Z","message":{"role":"toolResult","toolCallId":"tc$i","toolName":"read","content":[{"type":"text","text":"$bigToolPayload"}],"isError":false,"timestamp":102}}""").append('\n')
            prevId = tId
        }
        val anchorId = prevId!!
        if (withCompactionAtEnd) {
            val cId = "e_compact"
            sb.append("""{"type":"compaction","id":"$cId","parentId":"$anchorId","timestamp":"2026-12-29T00:10:00Z","summary":"Compacted history","firstKeptEntryId":"$anchorId","tokensBefore":100000}""").append('\n')
            val tailU = "e_tail_u"
            sb.append("""{"type":"message","id":"$tailU","parentId":"$cId","timestamp":"2026-12-29T00:10:01Z","message":{"role":"user","content":[{"type":"text","text":"after compaction"}],"timestamp":200}}""").append('\n')
            val tailA = "e_tail_a"
            sb.append("""{"type":"message","id":"$tailA","parentId":"$tailU","timestamp":"2026-12-29T00:10:02Z","message":{"role":"assistant","content":[{"type":"text","text":"fresh reply"}],"api":"openai-responses","provider":"openai","model":"gpt-4o","usage":{"input":5,"output":5,"cacheRead":0,"cacheWrite":0,"totalTokens":10,"cost":{"input":0.0,"output":0.0,"cacheRead":0.0,"cacheWrite":0.0,"total":0.001}},"stopReason":"stop","timestamp":201}}""").append('\n')
        }
        if (withSiblingBranch) {
            var p1 = anchorId
            for (k in 1..5) {
                val id = "b1_$k"
                sb.append("""{"type":"message","id":"$id","parentId":"$p1","timestamp":"2026-12-29T00:11:00Z","message":{"role":"user","content":[{"type":"text","text":"branch1 $k"}],"timestamp":300}}""").append('\n')
                p1 = id
            }
            var p2 = anchorId
            for (k in 1..5) {
                val id = "b2_$k"
                sb.append("""{"type":"message","id":"$id","parentId":"$p2","timestamp":"2026-12-29T00:12:00Z","message":{"role":"user","content":[{"type":"text","text":"branch2 $k"}],"timestamp":301}}""").append('\n')
                p2 = id
            }
        }
        return sb.toString()
    }

    @Test
    fun runWave2CodingAgentBenchmarks() {
        if (System.getenv("PIK_WAVE2_BENCH") != "true" && System.getProperty("pik.wave2.bench") != "true") return
        val label = System.getenv("PIK_BENCH_LABEL") ?: System.getProperty("pik.bench.label") ?: "run"

        // 1. GrepTool default literal=false with plain identifier pattern on 20 x 410KB files
        val largeFs = InMemoryFileSystem()
        val bigLine = "INFO 2026-12-29 request processed cleanly without matching token here 0123456789\n"
        val bigFile = bigLine.repeat(5_200) // ~410 KB
        for (i in 0 until 20) largeFs.writeText("/large/log_$i.txt", bigFile)
        val grepTool = GrepTool("/large", largeFs)
        bench("coding_w2_grep_default_literal_regex_20x410kb", label) {
            var chk = 0L
            var errs = 0L
            runBlocking {
                val res = grepTool.execute(
                    "tc",
                    buildJsonObject {
                        put("pattern", "FATAL_UNMATCHED_NEEDLE_XYZ")
                        // literal omitted -> false (default!)
                    },
                ) {}
                val m = (res.details as? JsonObject)?.get("matches")?.jsonPrimitive?.intOrNull ?: -1
                if (m != 0) errs++
                chk = m.toLong() + 1L
            }
            WorkResult(workCount = 20L, errors = errs, checksum = chk)
        }

        // 2a. Session open + restoreFromSessionManager on lazy v3 session compacted at end (1800 pre-compaction entries)
        val sessionFs = InMemoryFileSystem("/repo")
        val heavyJsonl = buildLargeLazySessionJsonl(entryPairs = 600, withCompactionAtEnd = true)
        sessionFs.writeText("/sessions/heavy.jsonl", heavyJsonl)
        val model = BuiltInModels.all.first()
        val faux = FauxProvider { m, _, _ ->
            AssistantMessage(
                content = listOf(TextContent("ok")),
                api = m.api,
                provider = m.provider,
                model = m.id,
                stopReason = StopReason.STOP,
            )
        }
        bench("coding_w2_session_restore_compacted_1800", label) {
            val sm = SessionManager.open("/sessions/heavy.jsonl", "/repo", "/sessions", sessionFs)
            val session = createAgentSession(
                CreateAgentSessionOptions(
                    cwd = "/repo",
                    agentDir = "/agent",
                    model = model,
                    sessionManager = sm,
                    streamFn = faux::stream,
                    fs = sessionFs,
                ),
            )
            val msgCount = session.messages.size
            val errs = if (msgCount >= 3) 0L else 1L
            runBlocking { session.close() }
            WorkResult(workCount = 1803L, errors = errs, checksum = msgCount.toLong())
        }

        // 2b. AgentSession.getSessionStats() on freshly opened lazy v3 session (600 x 3 = 1800 entries, ~2MB)
        bench("coding_w2_session_lazy_stats_1800", label) {
            val sm = SessionManager.open("/sessions/heavy.jsonl", "/repo", "/sessions", sessionFs)
            val session = createAgentSession(
                CreateAgentSessionOptions(
                    cwd = "/repo",
                    agentDir = "/agent",
                    model = model,
                    sessionManager = sm,
                    streamFn = faux::stream,
                    fs = sessionFs,
                ),
            )
            val stats = session.getSessionStats()
            val errs = if (stats.userMessages == 601 && stats.assistantMessages == 601 && stats.toolResults == 600) 0L else 1L
            runBlocking { session.close() }
            WorkResult(workCount = 1803L, errors = errs, checksum = stats.tokens.total + stats.toolResults)
        }

        // 3. collectEntriesForBranchSummary LCA on two sibling branches sharing 1800 ancestors
        val branchJsonl = buildLargeLazySessionJsonl(entryPairs = 600, withCompactionAtEnd = false, withSiblingBranch = true)
        sessionFs.writeText("/sessions/branch.jsonl", branchJsonl)
        bench("coding_w2_branch_summary_lca_1800", label) {
            val sm = SessionManager.open("/sessions/branch.jsonl", "/repo", "/sessions", sessionFs)
            val res = collectEntriesForBranchSummary(sm, "b1_5", "b2_5")
            val errs = if (res.entries.size == 5 && res.commonAncestorId == "e1800") 0L else 1L
            WorkResult(workCount = 5L, errors = errs, checksum = res.entries.size.toLong())
        }

        // 4. SessionManager.createBranchedSession on lazy v3 session (1800 entries)
        bench("coding_w2_create_branched_session_1800", label) {
            val sm = SessionManager.open("/sessions/heavy.jsonl", "/repo", "/sessions", sessionFs)
            val branched = sm.createBranchedSession("e_tail_a")
            val count = branched.getEntryCountAndLastId().first
            val errs = if (count == 1803) 0L else 1L
            WorkResult(workCount = count.toLong(), errors = errs, checksum = count.toLong())
        }

        // 5. SessionManager.list warm calls on 40 sessions with 12KB firstMessage (>8KB cache bypass)
        val tmpListDir = Files.createTempDirectory("pik-w2-sess-list-")
        try {
            val realFs = defaultFileSystem()
            val hugePrompt = "P".repeat(12_000)
            for (i in 1..40) {
                Files.writeString(
                    tmpListDir.resolve("s$i.jsonl"),
                    """{"type":"session","version":3,"id":"id-$i","timestamp":"2026-12-29T00:00:00Z","cwd":"/repo"}""" + "\n" +
                        """{"type":"message","id":"m1","parentId":null,"timestamp":"2026-12-29T00:00:01Z","message":{"role":"user","content":[{"type":"text","text":"$hugePrompt"}],"timestamp":1}}""" + "\n",
                )
            }
            SessionManager.clearSessionInfoCacheForTesting()
            // Warm initial list
            val first = SessionManager.list(tmpListDir.toString(), realFs)
            assertEquals(40, first.size)
            bench("coding_w2_session_list_12kb_warm_40", label) {
                val listed = SessionManager.list(tmpListDir.toString(), realFs)
                val errs = if (listed.size == 40 && listed.first().firstMessage.length == 12_000) 0L else 1L
                WorkResult(workCount = listed.size.toLong(), errors = errs, checksum = listed.sumOf { it.firstMessage.length.toLong() })
            }
        } finally {
            SessionManager.clearSessionInfoCacheForTesting()
            tmpListDir.toFile().deleteRecursively()
        }

        // 6. InMemoryFileSystem.forEachLineBounded reading first line of a 4MB file x 200
        val bigMemFs = InMemoryFileSystem()
        bigMemFs.writeText("/big.txt", "header-line-0\n" + "x".repeat(4 * 1024 * 1024))
        bench("coding_w2_inmem_first_line_4mb_x200", label) {
            var chk = 0L
            var errs = 0L
            repeat(200) {
                var firstLine: String? = null
                bigMemFs.forEachLineBounded("/big.txt", maxLineBytes = 4096) { line, _ ->
                    firstLine = line
                    false
                }
                if (firstLine != "header-line-0") errs++
                chk += firstLine?.length ?: 0
            }
            WorkResult(workCount = 200L, errors = errs, checksum = chk)
        }

        // 7. ProjectTrustStore.getStatus on 50 trusted paths x 200 calls (cached trust.json)
        val tmpTrustDir = Files.createTempDirectory("pik-w2-trust-")
        try {
            val realFs = defaultFileSystem()
            val trustStore = ProjectTrustStore(agentDir = tmpTrustDir.toString(), fs = realFs)
            val dirs = (1..50).map { i ->
                val d = tmpTrustDir.resolve("proj_$i")
                Files.createDirectories(d)
                d.toString()
            }
            for (d in dirs) trustStore.trust(d)
            val target = dirs.last()
            bench("coding_w2_project_trust_get_status_50x200", label) {
                var chk = 0L
                var errs = 0L
                repeat(200) {
                    val st = trustStore.getStatus(target)
                    if (st != TrustStatus.TRUSTED) errs++
                    chk++
                }
                WorkResult(workCount = 200L, errors = errs, checksum = chk)
            }
        } finally {
            tmpTrustDir.toFile().deleteRecursively()
        }

        // 8. McpManager compileToolExposure glob ReDoS
        val redosGlob = "*a*a*a*a*a*a*a*a*a*b"
        val badToolName = "a".repeat(24)
        val fakeTransport = object : TransportEvents() {
            override suspend fun start() {}
            override suspend fun send(message: dev.pik.mcp.protocol.JsonRpcMessage, options: McpSendOptions) {
                val req = message as? JsonRpcRequest ?: return
                val result = when (req.method) {
                    "initialize" -> buildJsonObject {
                        put("protocolVersion", "2025-11-25")
                        put("capabilities", buildJsonObject { put("tools", buildJsonObject {}) })
                        put("serverInfo", buildJsonObject { put("name", "bench"); put("version", "1.0") })
                    }
                    "tools/list" -> buildJsonObject {
                        put(
                            "tools",
                            buildJsonArray {
                                add(
                                    buildJsonObject {
                                        put("name", badToolName)
                                        put("description", "bench tool")
                                        put("inputSchema", buildJsonObject { put("type", "object") })
                                    },
                                )
                            },
                        )
                    }
                    else -> buildJsonObject {}
                }
                emitMessage(JsonRpcSuccessResponse(id = req.id, result = result))
            }
            override suspend fun close() {}
        }
        val mcpCfg = McpHttpServerConfig(
            url = "https://example.com/mcp",
            toolExposure = mapOf(redosGlob to McpExposure.HIDDEN),
        )
        bench("coding_w2_mcp_tool_exposure_glob_redos", label, warmup = 1, runs = 5) {
            var chk = 0L
            var errs = 0L
            runBlocking<Unit> {
                val mgr = McpManager(
                    cwd = "/repo",
                    initialServers = mapOf("srv" to mcpCfg),
                    fs = sessionFs,
                    transportFactory = { _, _, _ -> fakeTransport },
                )
                mgr.connectServer("srv")
                val tools = mgr.buildAgentTools()
                if (tools.size != 1) errs++
                chk = tools.size.toLong()
                mgr.closeAll()
            }
            WorkResult(workCount = 1L, errors = errs, checksum = chk)
        }
    }
}
