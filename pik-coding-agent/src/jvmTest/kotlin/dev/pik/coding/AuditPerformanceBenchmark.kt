package dev.pik.coding

import dev.pik.agent.AgentToolResult
import dev.pik.agent.RuntimeCapabilities
import dev.pik.agent.toAgentMessage
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.UserMessage
import dev.pik.cli.session.CliSessionBinding
import dev.pik.cli.session.CliSyncPlan
import dev.pik.cli.session.planCliSessionSync
import dev.pik.coding.loop.LoopLedgerEntry
import dev.pik.coding.loop.LoopLedgerStore
import dev.pik.coding.loop.LoopStateMachine
import dev.pik.coding.loop.StepOutcome
import dev.pik.coding.modes.interactive.ToolExecutionComponent
import dev.pik.coding.platform.InMemoryFileSystem
import dev.pik.coding.platform.defaultFileSystem
import dev.pik.coding.runtime.SessionManagerCliBindingStore
import dev.pik.coding.session.SessionManager
import dev.pik.coding.tools.CompiledGlob
import dev.pik.coding.tools.GrepTool
import dev.pik.schema.CompileOptions
import dev.pik.schema.ParseResult
import dev.pik.schema.compileSchema
import dev.pik.tui.components.Markdown
import dev.pik.tui.components.ScrollFollow
import dev.pik.tui.components.ScrollView
import dev.pik.tui.core.Component
import dev.pik.tui.core.ScrollHistory
import dev.pik.tui.core.renderLayoutFrame
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.util.Locale

/**
 * Vetted JVM benchmark suite covering all 5 performance axes of the KMP-Pi full audit.
 * Every case checks correctness (`errors == 0`), computes a real work checksum (`chk`),
 * and reports median + min..max range + thread allocations + GC counts across [runs] runs.
 */
object AuditPerformanceBenchmark {
    @Volatile
    private var blackhole: Long = 0L

    private fun threadAllocBytes(): Long {
        val bean = ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean ?: return -1L
        if (!bean.isThreadAllocatedMemorySupported) return -1L
        if (!bean.isThreadAllocatedMemoryEnabled) runCatching { bean.isThreadAllocatedMemoryEnabled = true }
        @Suppress("DEPRECATION")
        return bean.getThreadAllocatedBytes(Thread.currentThread().id)
    }

    private fun gcCount(): Long =
        ManagementFactory.getGarbageCollectorMXBeans().sumOf { it.collectionCount.coerceAtLeast(0L) }

    private data class RunOutcome(val errors: Long, val checksum: Long, val workUnits: Long = 1L)

    private fun measure(
        name: String,
        label: String,
        runs: Int,
        warmup: Int,
        beforeEach: () -> Unit = {},
        block: () -> RunOutcome,
    ) {
        repeat(warmup) {
            beforeEach()
            blackhole = blackhole xor block().checksum
        }
        val walls = DoubleArray(runs)
        val allocs = DoubleArray(runs)
        var totalGc = 0L
        var totalErr = 0L
        var lastChk = 0L
        var lastWork = 0L
        for (r in 0 until runs) {
            beforeEach()
            val gc0 = gcCount()
            val a0 = threadAllocBytes()
            val t0 = System.nanoTime()
            val res = block()
            val t1 = System.nanoTime()
            val a1 = threadAllocBytes()
            val gc1 = gcCount()
            walls[r] = (t1 - t0) / 1_000_000.0
            allocs[r] = if (a0 >= 0 && a1 >= 0) (a1 - a0) / (1024.0 * 1024.0) else -1.0
            totalGc += (gc1 - gc0)
            totalErr += res.errors
            lastChk = res.checksum
            lastWork = res.workUnits
            blackhole = blackhole xor res.checksum
        }
        walls.sort()
        allocs.sort()
        val mid = runs / 2
        println(
            String.format(
                Locale.US,
                "AUDIT_BENCH|name=%s|label=%s|runs=%d|medianMs=%.4f|rangeMs=%.4f..%.4f|allocMB=%.3f|gc=%d|errors=%d|work=%d|chk=%d",
                name,
                label,
                runs,
                walls[mid],
                walls.first(),
                walls.last(),
                allocs[mid],
                totalGc,
                totalErr,
                lastWork,
                lastChk,
            ),
        )
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val label = args.getOrNull(0) ?: "baseline"
        val runs = args.getOrNull(1)?.toIntOrNull()?.coerceAtLeast(5) ?: 7
        val warmup = args.getOrNull(2)?.toIntOrNull()?.coerceAtLeast(1) ?: 2
        val filter = args.getOrNull(3)?.takeIf { it.isNotBlank() && it != "all" }

        fun shouldRun(name: String): Boolean = filter == null || name.contains(filter, ignoreCase = true) || filter.contains(name, ignoreCase = true)
        fun shouldRunGroup(prefix: String): Boolean = filter == null || filter.startsWith(prefix, ignoreCase = true) || prefix.startsWith(filter, ignoreCase = true)

        println("AUDIT_BENCH_ENV|label=$label|runs=$runs|warmup=$warmup|cpus=${Runtime.getRuntime().availableProcessors()}|filter=${filter ?: "all"}")

        // =========================================================================
        // AXIS 1: SessionManager, CLI Binding Sync & Tree / Rewrite
        // =========================================================================
        if (shouldRunGroup("A1_")) {
            val tmpDir = Files.createTempDirectory("pik-audit-a1-").toFile()
            try {
                val fs = defaultFileSystem()
                val sessionDir = tmpDir.absolutePath

                // Build a realistic 15MB / 3,000-entry session with a CLI binding near the root
                val bigSession = SessionManager.create("/bench-repo", sessionDir, fs)
                val storeSetup = SessionManagerCliBindingStore { bigSession }
                val firstUserId = bigSession.appendMessage(UserMessage("initial root prompt", timestamp = 1L).toAgentMessage())
                val cliAsstId = bigSession.appendMessage(
                    AssistantMessage(
                        content = listOf(TextContent("cli initial reply")),
                        api = KnownApi.CLI_CODEX,
                        provider = KnownProvider.CODEX_CLI,
                        model = "gpt-6-luna",
                        stopReason = StopReason.STOP,
                        timestamp = 2L,
                    ).toAgentMessage(),
                )
                storeSetup.appendBinding(
                    CliSessionBinding(
                        providerId = KnownProvider.CODEX_CLI,
                        protocol = "codex-app-server",
                        remoteSessionId = "th-deep-delta",
                        lastTurnId = "turn-1",
                        syncedLeafEntryId = cliAsstId,
                        cwd = "/bench-repo",
                        modelId = "gpt-6-luna",
                    ),
                )
                val payloadChunk = "x".repeat(4_000)
                for (i in 1..1_500) {
                    bigSession.appendMessage(UserMessage("user turn $i: $payloadChunk", timestamp = 100L + i * 2L).toAgentMessage())
                    bigSession.appendMessage(
                        AssistantMessage(
                            content = listOf(TextContent("assistant turn $i: $payloadChunk")),
                            api = KnownApi.OPENAI_RESPONSES,
                            provider = KnownProvider.OPENAI,
                            model = "gpt-4.1",
                            stopReason = StopReason.STOP,
                            timestamp = 101L + i * 2L,
                        ).toAgentMessage(),
                    )
                }
                bigSession.flush()
                val bigFile = bigSession.getSessionFile()!!

                // A1_planSyncFast_deepDelta: reload lazily from disk so EntrySlots are undecoded
                if (shouldRun("A1_planSyncFast_deepDelta")) {
                    val caps = RuntimeCapabilities(
                        executesToolsExternally = true,
                        supportsSessionResume = true,
                        supportsSessionFork = true,
                        supportsTurnLevelFork = true,
                    )
                    var reopened: SessionManager? = null
                    measure(
                        name = "A1_planSyncFast_deepDelta",
                        label = label,
                        runs = runs,
                        warmup = warmup,
                        beforeEach = { reopened = SessionManager.open(bigFile, "/bench-repo", sessionDir, fs) },
                    ) {
                        val sm = reopened!!
                        val st = SessionManagerCliBindingStore { sm }
                        val plan = planCliSessionSync(KnownProvider.CODEX_CLI, "/bench-repo", st, caps)
                        val errs = if (plan is CliSyncPlan.ColdStart) 0L else 1L
                        RunOutcome(errs, plan.javaClass.simpleName.length.toLong(), 1L)
                    }
                }

                // A1_getTree_largeSession: reload lazily from disk and call getTree()
                if (shouldRun("A1_getTree_largeSession")) {
                    var reopened: SessionManager? = null
                    measure(
                        name = "A1_getTree_largeSession",
                        label = label,
                        runs = runs,
                        warmup = warmup,
                        beforeEach = { reopened = SessionManager.open(bigFile, "/bench-repo", sessionDir, fs) },
                    ) {
                        val sm = reopened!!
                        val tree = sm.getTree()
                        fun countNodes(list: List<dev.pik.coding.session.SessionTreeNode>): Int {
                            var c = 0
                            for (n in list) c += 1 + countNodes(n.children)
                            return c
                        }
                        val cnt = countNodes(tree)
                        val errs = if (cnt >= 3_000) 0L else 1L
                        RunOutcome(errs, cnt.toLong(), cnt.toLong())
                    }
                }

                // A1_sessionList_incremental: 40 small sessions + 1 big ~13MB session appending 1 entry
                if (shouldRun("A1_sessionList_incremental")) {
                    val listDir = File(tmpDir, "list-dir").apply { mkdirs() }.absolutePath
                    for (s in 1..40) {
                        val sm = SessionManager.create("/bench-repo", listDir, fs)
                        sm.appendMessage(UserMessage("small session $s", timestamp = s.toLong()).toAgentMessage())
                        sm.flush()
                    }
                    val activeBig = SessionManager.create("/bench-repo", listDir, fs)
                    val bigLine = "y".repeat(6_000)
                    for (i in 1..2_000) {
                        activeBig.appendMessage(UserMessage("msg $i $bigLine", timestamp = 1_000L + i).toAgentMessage())
                    }
                    activeBig.flush()
                    // Warm index once
                    SessionManager.list(listDir, fs)
                    var appendCounter = 0L
                    measure(
                        name = "A1_sessionList_incremental",
                        label = label,
                        runs = runs,
                        warmup = warmup,
                        beforeEach = {
                            appendCounter++
                            activeBig.appendMessage(UserMessage("inc #$appendCounter", timestamp = 10_000L + appendCounter).toAgentMessage())
                            activeBig.flush()
                        },
                    ) {
                        val listed = SessionManager.list(listDir, fs)
                        val bigInfo = listed.firstOrNull { it.path == activeBig.getSessionFile() }
                        val expectedMsgs = 2_000 + appendCounter.toInt()
                        val errs = if (listed.size == 41 && bigInfo != null && bigInfo.messageCount == expectedMsgs) 0L else 1L
                        RunOutcome(errs, (bigInfo?.messageCount ?: 0).toLong() + listed.size, listed.size.toLong())
                    }
                }

                // A1_rewriteFile_largeSession: real ~12.5MB full rewrite via createBranchedSession(leafId)
                if (shouldRun("A1_rewriteFile_largeSession")) {
                    val rwDir = File(tmpDir, "rw-dir").apply { mkdirs() }.absolutePath
                    val openedSource = SessionManager.open(bigFile, "/bench-repo", rwDir, fs)
                    val leaf = openedSource.getLeafId()!!
                    var lastBranchedFile: String? = null
                    measure(
                        name = "A1_rewriteFile_largeSession",
                        label = label,
                        runs = runs,
                        warmup = warmup,
                        beforeEach = {
                            lastBranchedFile?.let { runCatching { File(it).delete() } }
                            lastBranchedFile = null
                        },
                    ) {
                        val branched = openedSource.createBranchedSession(leaf)
                        val outFile = branched.getSessionFile()!!
                        lastBranchedFile = outFile
                        val sz = fs.fileSize(outFile)
                        val errs = if (sz > 10_000_000L) 0L else 1L
                        RunOutcome(errs, sz, sz)
                    }
                    lastBranchedFile?.let { runCatching { File(it).delete() } }
                }
            } finally {
                tmpDir.deleteRecursively()
            }
        }

        // =========================================================================
        // AXIS 2: TUI Streaming Markdown, Tool Virtualization & ScrollHistory
        // =========================================================================
        if (shouldRunGroup("A2_")) {
            if (shouldRun("A2_markdown_fenceNoBlankLine")) {
                val codeLines = List(500) { i -> "    val item$i = computeValue($i, \"sample_key_$i\") // line $i" }
                val chunks = ArrayList<String>(260).apply {
                    add("Here is the implementation:\n```kotlin\n")
                    for (i in codeLines.indices step 2) {
                        add(codeLines[i] + "\n" + codeLines[i + 1] + "\n")
                    }
                    add("```\n")
                }
                measure("A2_markdown_fenceNoBlankLine", label, runs, warmup) {
                    val md = Markdown("")
                    var totalLines = 0L
                    var lastLines: List<String> = emptyList()
                    for (c in chunks) {
                        md.appendText(c)
                        lastLines = md.render(100)
                        totalLines += lastLines.size
                    }
                    val errs = if (lastLines.size >= 500) 0L else 1L
                    val chk = totalLines xor (lastLines.lastOrNull()?.hashCode()?.toLong() ?: 0L)
                    RunOutcome(errs, chk, chunks.size.toLong())
                }
            }

            if (shouldRun("A2_markdown_bracketParagraph")) {
                val chunks = List(180) { i -> "Sentence $i references items[$i] and [TODO] inside a long prose paragraph. " }
                measure("A2_markdown_bracketParagraph", label, runs, warmup) {
                    val md = Markdown("")
                    var totalLines = 0L
                    var lastLines: List<String> = emptyList()
                    for (c in chunks) {
                        md.appendText(c)
                        lastLines = md.render(100)
                        totalLines += lastLines.size
                    }
                    val errs = if (lastLines.size >= 80) 0L else 1L
                    val chk = totalLines xor (lastLines.lastOrNull()?.hashCode()?.toLong() ?: 0L)
                    RunOutcome(errs, chk, chunks.size.toLong())
                }
            }

            if (shouldRun("A2_toolExecution_expanded10kLines_viewport")) {
                val bigReadText = buildString(650_000) {
                    for (i in 1..10_000) {
                        append("fun processItem").append(i).append("(input: String): Int = input.length + ").append(i).append('\n')
                    }
                }
                val argsObj = buildJsonObject { put("path", "src/Main.kt") }
                val res = AgentToolResult(content = listOf(TextContent(bigReadText)))
                var widthToggle = 100
                measure("A2_toolExecution_expanded10kLines_viewport", label, runs, warmup) {
                    val tool = ToolExecutionComponent("tc-1", "read", argsObj, expanded = true)
                    tool.complete(res, isError = false, elapsedText = "12ms")
                    val hist = ScrollHistory()
                    hist.addChild(tool)
                    val sv = ScrollView(hist, follow = ScrollFollow.END)
                    widthToggle = if (widthToggle == 100) 101 else 100
                    val frame = renderLayoutFrame(sv, widthToggle, 40)
                    val errs = if (frame.lines.size == 40 && sv.getContentHeight() >= 10_000) 0L else 1L
                    var chk = sv.getContentHeight().toLong()
                    for (l in frame.lines) chk = chk * 31L + l.hashCode()
                    RunOutcome(errs, chk, 40L)
                }
            }

            if (shouldRun("A2_toolExecution_streamingBash400KB")) {
                val argsObj = buildJsonObject { put("command", "gradle build --info") }
                val lineText = "2027-01-02T12:00:00Z [INFO] Compiling source unit module_alpha_beta_gamma_delta.kt -> OK\n"
                val chunkUnit = buildString(2_200) { repeat(25) { append(lineText) } } // ~2.2KB per chunk
                val cumulative = ArrayList<AgentToolResult>(180)
                val sb = StringBuilder(420_000)
                for (i in 0 until 180) {
                    sb.append(chunkUnit)
                    cumulative.add(AgentToolResult(content = listOf(TextContent(sb.toString()))))
                }
                measure("A2_toolExecution_streamingBash400KB", label, runs, warmup) {
                    val tool = ToolExecutionComponent("tc-bash", "bash", argsObj, expanded = false)
                    var sumRows = 0L
                    var lastLines: List<String> = emptyList()
                    for (partial in cumulative) {
                        tool.updatePartial(partial)
                        lastLines = tool.render(120)
                        sumRows += lastLines.size
                    }
                    val errs = if (lastLines.size in 3..25) 0L else 1L
                    val chk = sumRows xor (lastLines.lastOrNull()?.hashCode()?.toLong() ?: 0L)
                    RunOutcome(errs, chk, cumulative.size.toLong())
                }
            }

            if (shouldRun("A2_scrollHistory_sub128Resize")) {
                class CostlyBlock(val id: Int) : Component {
                    override fun render(width: Int): List<String> =
                        List(125) { r -> "Entry #$id Row #$r width=$width " + "a".repeat((width - 32).coerceAtLeast(8)) }
                }
                val hist = ScrollHistory()
                for (i in 0 until 80) hist.addChild(CostlyBlock(i))
                val sv = ScrollView(hist, follow = ScrollFollow.END)
                renderLayoutFrame(sv, 100, 40)
                var w = 100
                measure("A2_scrollHistory_sub128Resize", label, runs, warmup) {
                    w = if (w == 100) 101 else 100
                    val frame = renderLayoutFrame(sv, w, 40)
                    val errs = if (frame.lines.size == 40) 0L else 1L
                    var chk = 0L
                    for (l in frame.lines) chk = chk * 31L + l.hashCode()
                    RunOutcome(errs, chk, 40L)
                }
            }

            if (shouldRun("A2_scrollHistory_scrolledUpStreaming")) {
                class SimpleBlock(val id: Int) : Component {
                    var tick: Int = 0
                    override fun render(width: Int): List<String> =
                        List(20) { r -> "Block #$id row $r tick=$tick" }
                }
                val blocks = List(250) { SimpleBlock(it) }
                val hist = ScrollHistory()
                for (b in blocks) hist.addChild(b)
                val sv = ScrollView(hist, follow = ScrollFollow.END)
                renderLayoutFrame(sv, 100, 40)
                sv.scrollBy(-2_500)
                renderLayoutFrame(sv, 100, 40)
                val tail = blocks.last()
                measure("A2_scrollHistory_scrolledUpStreaming", label, runs, warmup) {
                    var chk = 0L
                    var errs = 0L
                    for (f in 0 until 100) {
                        tail.tick++
                        hist.changed(tail)
                        val frame = renderLayoutFrame(sv, 100, 40)
                        if (frame.lines.size != 40) errs++
                        chk = chk * 31L + frame.lines[0].hashCode()
                    }
                    RunOutcome(errs, chk, 100L)
                }
            }
        }

        // =========================================================================
        // AXIS 3: pik-schema Coercion, Union Dispatch, Contains & ReDoS
        // =========================================================================
        if (shouldRunGroup("A3_")) {
            if (shouldRun("A3_schema_nestedUnionCoerce")) {
                // Recursive tree node with untagged anyOf (leaf vs node), depth 150, coercible "42" at leaf
                val schema = buildJsonObject {
                    put("\$defs", buildJsonObject {
                        put("node", buildJsonObject {
                            put("anyOf", buildJsonArray {
                                add(buildJsonObject {
                                    put("type", "object")
                                    put("properties", buildJsonObject {
                                        put("val", buildJsonObject { put("type", "integer") })
                                    })
                                    put("required", buildJsonArray { add(JsonPrimitive("val")) })
                                    put("additionalProperties", false)
                                })
                                add(buildJsonObject {
                                    put("type", "object")
                                    put("properties", buildJsonObject {
                                        put("next", buildJsonObject { put("\$ref", "#/\$defs/node") })
                                        put("meta", buildJsonObject { put("type", "string") })
                                    })
                                    put("required", buildJsonArray { add(JsonPrimitive("next")) })
                                    put("additionalProperties", false)
                                })
                            })
                        })
                    })
                    put("\$ref", "#/\$defs/node")
                }
                val validator = compileSchema(schema, CompileOptions(coerce = true))
                var input: JsonObject = buildJsonObject { put("val", "42") }
                for (d in 0 until 150) {
                    val child = input
                    input = buildJsonObject {
                        put("next", child)
                        put("meta", "d$d")
                    }
                }
                measure("A3_schema_nestedUnionCoerce", label, runs, warmup) {
                    val r = validator.parse(input)
                    var depthCount = 0L
                    var leafVal = -1L
                    if (r is ParseResult.Ok) {
                        var cur = r.value as? JsonObject
                        while (cur != null) {
                            val nextObj = cur["next"] as? JsonObject
                            if (nextObj != null) {
                                depthCount++
                                cur = nextObj
                            } else {
                                leafVal = (cur["val"] as? JsonPrimitive)?.content?.toLongOrNull() ?: -1L
                                break
                            }
                        }
                    }
                    val errs = if (r is ParseResult.Ok && depthCount == 150L && leafVal == 42L) 0L else 1L
                    RunOutcome(errs, depthCount * 1000L + leafVal, 150L)
                }
            }

            if (shouldRun("A3_schema_500ConstUnionCoerce")) {
                val schema = buildJsonObject {
                    put("anyOf", buildJsonArray {
                        for (i in 0 until 500) {
                            add(buildJsonObject { put("const", "v$i") })
                        }
                    })
                }
                val validator = compileSchema(schema, CompileOptions(coerce = true))
                val miss = JsonPrimitive("not_in_union")
                val num = JsonPrimitive(499)
                measure("A3_schema_500ConstUnionCoerce", label, runs, warmup) {
                    var errs = 0L
                    var chk = 0L
                    repeat(200) {
                        val r1 = validator.parse(miss)
                        val r2 = validator.parse(num)
                        if (r1 !is ParseResult.Err || r2 !is ParseResult.Err) errs++
                        chk += 1L
                    }
                    RunOutcome(errs, chk, 400L)
                }
            }

            if (shouldRun("A3_schema_containsShortCircuit")) {
                val schema = buildJsonObject {
                    put("type", "array")
                    put("maxItems", 10)
                    put("contains", buildJsonObject { put("type", "number") })
                    put("minContains", 1)
                }
                val validator = compileSchema(schema)
                val arr = JsonArray(List(50_000) { i -> if (i == 0) JsonPrimitive(1) else JsonPrimitive("s$i") })
                measure("A3_schema_containsShortCircuit", label, runs, warmup) {
                    val errsList = validator.errors(arr)
                    val errs = if (errsList.size == 1 && errsList[0].keyword == "maxItems") 0L else 1L
                    RunOutcome(errs, errsList.size.toLong(), 50_000L)
                }
            }

            if (shouldRun("A3_schema_allOfDropNulls")) {
                val schema = buildJsonObject {
                    put("type", "array")
                    put("items", buildJsonObject {
                        put("allOf", buildJsonArray {
                            add(buildJsonObject {
                                put("type", "object")
                                put("properties", buildJsonObject {
                                    put("id", buildJsonObject { put("type", "string") })
                                    put("opt", buildJsonObject { put("type", "integer") })
                                })
                                put("required", buildJsonArray { add(JsonPrimitive("id")) })
                            })
                            add(buildJsonObject {
                                put("type", "object")
                                put("properties", buildJsonObject {
                                    put("tag", buildJsonObject { put("type", "string") })
                                })
                            })
                        })
                    })
                }
                val validator = compileSchema(schema, CompileOptions(coerce = true))
                val arr = JsonArray(
                    List(5_000) { i ->
                        buildJsonObject {
                            put("id", "item-$i")
                            put("opt", JsonNull)
                            put("tag", "t$i")
                        }
                    },
                )
                measure("A3_schema_allOfDropNulls", label, runs, warmup) {
                    val res = validator.parse(arr)
                    val ok = res is ParseResult.Ok && (res.value as? JsonArray)?.size == 5_000
                    val errs = if (ok) 0L else 1L
                    RunOutcome(errs, if (ok) 5_000L else 0L, 5_000L)
                }
            }

            if (shouldRun("A3_schema_redosGuard")) {
                val schema = buildJsonObject {
                    put("type", "string")
                    put("pattern", "^(a|aa)+$")
                }
                val validator = compileSchema(schema)
                val evil = JsonPrimitive("a".repeat(30) + "!")
                measure("A3_schema_redosGuard", label, runs, warmup = 1) {
                    val ok = validator.check(evil)
                    val errs = if (!ok) 0L else 1L
                    RunOutcome(errs, if (ok) 1L else 0L, 1L)
                }
            }
        }

        // =========================================================================
        // AXIS 4: Loop Checkpoints, Repeat Resume Fast-Forward & Tail Read
        // =========================================================================
        if (shouldRunGroup("A4_")) {
            if (shouldRun("A4_loopRepeatResume_2000Iters")) {
                val sm = LoopStateMachine()
                sm.apply(LoopLedgerEntry.RunStarted(1L, 1L, "run-1", "hash", "goal", "/repo"))
                var seq = 2L
                for (iter in 1..2_000) {
                    for (s in 1..3) {
                        val np = "root/loop#$iter/step$s"
                        sm.apply(
                            LoopLedgerEntry.StepCompleted(
                                seq = seq++,
                                timestampMs = seq * 1_000L,
                                stepRunId = "sr-$iter-$s",
                                trackId = "main",
                                nodePath = np,
                                stepId = "step$s",
                                roleId = "coder",
                                iteration = iter,
                                outcome = StepOutcome(verdict = "DONE", summary = "done $iter/$s"),
                            ),
                        )
                    }
                }
                val queries = Array(2_000) { iter -> "root/loop#${iter + 1}" }
                measure("A4_loopRepeatResume_2000Iters", label, runs, warmup) {
                    var hits = 0L
                    for (q in queries) {
                        if (sm.latestCompletedOutcomeUnderPrefix(q) != null) hits++
                    }
                    val errs = if (hits == 2_000L) 0L else 1L
                    RunOutcome(errs, hits, 2_000L)
                }
            }

            if (shouldRun("A4_loopCheckpoint_realClock300Steps")) {
                val tmpDir = Files.createTempDirectory("pik-audit-a4-").toFile()
                try {
                    val fs = defaultFileSystem()
                    measure("A4_loopCheckpoint_realClock300Steps", label, runs, warmup) {
                        val runDir = File(tmpDir, "run-${System.nanoTime()}").apply { mkdirs() }.absolutePath
                        val store = LoopLedgerStore(runDir, fs)
                        val machine = LoopStateMachine()
                        var seq = 1L
                        var writes = 0L
                        val verifierOut = "v".repeat(2_000)
                        runBlocking {
                            machine.apply(LoopLedgerEntry.RunStarted(seq++, 1_000L, "r1", "h", "g", "/repo"))
                            for (step in 1..300) {
                                val entry = store.append { s, now ->
                                    LoopLedgerEntry.StepCompleted(
                                        seq = s,
                                        timestampMs = now,
                                        stepRunId = "sr-$step",
                                        trackId = "main",
                                        nodePath = "root/loop#$step/code",
                                        stepId = "code",
                                        roleId = "coder",
                                        iteration = step,
                                        outcome = StepOutcome(
                                            verdict = "DONE",
                                            summary = "step summary $step " + "s".repeat(200),
                                            verifierOutput = verifierOut,
                                        ),
                                        sessionFile = "/sessions/run/step-$step.jsonl",
                                    )
                                }
                                machine.apply(entry)
                                // Mirror production LoopOrchestrator.saveCurrentCheckpoint: check isCheckpointDue first
                                if (store.isCheckpointDue(machine.totalSteps, minStepInterval = 50, minElapsedMs = 0L) &&
                                    store.saveCheckpointIfDue(
                                        state = machine.toReducedState(),
                                        planId = "p1",
                                        planName = "p1",
                                        minStepInterval = 50,
                                        minElapsedMs = 0L,
                                    )
                                ) {
                                    writes++
                                }
                            }
                            store.saveCheckpointIfDue(machine.toReducedState(), "p1", "p1", force = true)
                            store.close()
                        }
                        val ckSize = fs.fileSize(store.checkpointFilePath)
                        val errs = if (ckSize > 0L) 0L else 1L
                        File(runDir).deleteRecursively()
                        RunOutcome(errs, ckSize + writes, 300L)
                    }
                } finally {
                    tmpDir.deleteRecursively()
                }
            }

            if (shouldRun("A4_loopReadTailEntries_1MB")) {
                val tmpDir = Files.createTempDirectory("pik-audit-a4-tail-").toFile()
                try {
                    val fs = defaultFileSystem()
                    val store = LoopLedgerStore(tmpDir.absolutePath, fs)
                    val machine = LoopStateMachine()
                    val hugePayload = "p".repeat(1_000_000)
                    runBlocking {
                        val startEntry = store.append { s, now ->
                            LoopLedgerEntry.RunStarted(s, now, "run-tail", "h", "g", "/repo")
                        }
                        machine.apply(startEntry)
                        store.saveCheckpoint(machine.toReducedState(), "p1", "p1")
                        store.append { s, now ->
                            LoopLedgerEntry.BlackboardWritten(s, now, "main", "coder", "big_patch", hugePayload)
                        }
                        store.close()
                    }
                    measure("A4_loopReadTailEntries_1MB", label, runs, warmup) {
                        val reduced = store.replayState(useCheckpoint = true)
                        val vLen = reduced.blackboard["big_patch"]?.value?.length ?: 0
                        val errs = if (vLen == 1_000_000) 0L else 1L
                        RunOutcome(errs, reduced.lastSeq + vLen, 1_000_000L)
                    }
                } finally {
                    tmpDir.deleteRecursively()
                }
            }
        }

        // =========================================================================
        // AXIS 5: BuiltInTools Glob & Grep Fallback
        // =========================================================================
        if (shouldRunGroup("A5_")) {
            if (shouldRun("A5_compiledGlob_50kPaths")) {
                val paths = List(50_000) { i ->
                    val ext = when (i % 5) {
                        0 -> "kt"
                        1 -> "java"
                        2 -> "md"
                        3 -> "json"
                        else -> "kts"
                    }
                    "module-${i % 12}/src/commonMain/kotlin/dev/pik/pkg${i % 40}/File$i.$ext"
                }
                val basenames = paths.map { it.substringAfterLast('/') }
                val glob1 = CompiledGlob.compile("**/*.kt")
                val glob2 = CompiledGlob.compile("*.kt")
                measure("A5_compiledGlob_50kPaths", label, runs, warmup) {
                    var matches = 0L
                    for (i in paths.indices) {
                        if (glob1.matches(paths[i])) matches++
                        if (glob2.matches(basenames[i])) matches++
                    }
                    val errs = if (matches == 20_000L) 0L else 1L
                    RunOutcome(errs, matches, 100_000L)
                }
            }

            if (shouldRun("A5_grepTool_regexFallback")) {
                val memFs = InMemoryFileSystem()
                val filler = "val standardLineOfKotlinCode = computeSomething(alpha, beta, gamma)\n".repeat(120) // ~8.4KB
                for (i in 0 until 1_500) {
                    val dir = "/repo/mod${i % 15}/src/pkg${i % 10}"
                    val content = if (i % 150 == 0) {
                        filler + "// TODO: optimize path $i\nfun createService$i() = Unit\n"
                    } else {
                        filler
                    }
                    memFs.writeText("$dir/File$i.kt", content)
                }
                val grep = GrepTool(cwd = "/repo", fs = memFs)
                val args1 = buildJsonObject {
                    put("pattern", "TODO|FIXME")
                    put("path", "/repo")
                }
                val args2 = buildJsonObject {
                    put("pattern", "fun\\s+create\\w+")
                    put("path", "/repo")
                }
                measure("A5_grepTool_regexFallback", label, runs, warmup) {
                    var errs = 0L
                    var chk = 0L
                    runBlocking {
                        val r1 = grep.execute("g1", args1)
                        val r2 = grep.execute("g2", args2)
                        val t1 = (r1.content.firstOrNull() as? TextContent)?.text.orEmpty()
                        val t2 = (r2.content.firstOrNull() as? TextContent)?.text.orEmpty()
                        if (!t1.contains("TODO") || !t2.contains("createService")) errs++
                        chk = t1.length.toLong() + t2.length.toLong()
                    }
                    RunOutcome(errs, chk, 3_000L)
                }
            }
        }
    }
}
