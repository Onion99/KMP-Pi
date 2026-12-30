package dev.pik.coding

import dev.pik.coding.tools.RollingTailBuffer
import dev.pik.schema.CompileOptions
import dev.pik.schema.ParseResult
import dev.pik.schema.compileSchema
import dev.pik.tui.components.ScrollFollow
import dev.pik.tui.components.ScrollView
import dev.pik.tui.components.Text
import dev.pik.tui.components.VStack
import dev.pik.tui.core.Component
import dev.pik.tui.core.OverlayOptions
import dev.pik.tui.core.ScrollHistory
import dev.pik.tui.core.TUI
import dev.pik.tui.core.TuiMode
import dev.pik.tui.core.VirtualTerminal
import dev.pik.tui.input.CombinedAutocompleteProvider
import dev.pik.tui.input.parseKey
import dev.pik.tui.input.parseMouseEvent
import dev.pik.tui.util.SyntaxHighlight
import dev.pik.tui.util.truncateToWidth
import dev.pik.tui.util.visibleWidth
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.lang.management.ManagementFactory
import java.util.Locale

/**
 * Reproducible JVM benchmark harness for Cycle 5 optimizations (binary/source-compatible with baseline `15e7c48`):
 * 1) `schema_multipleof_big`: >18-digit multipleOf divisor against huge exponent (`1e50000`) x 3
 * 2) `schema_recursive_union_coerce`: recursive AST schema union coercion (>32 nodes) x 5
 * 3) `schema_mixed_type_union`: 16-branch type-disjoint `anyOf` x 10,000 checks
 * 4) `scrollhistory_render_2k`: `ScrollHistory.render(100)` across 2,000 entries x 20 frames
 * 5) `tui_fullscreen_overlay_nav`: fullscreen `TUI` with 2,000-entry history + overlay navigating 30 frames
 * 6) `syntax_highlight_1k_lines`: `SyntaxHighlight.highlightCode` on 1,000 Kotlin lines x 10
 * 7) `ansi_box_border_width`: `visibleWidth` + `truncateToWidth` on 5,000 box-drawing lines
 * 8) `autocomplete_fuzzy_3k`: `CombinedAutocompleteProvider.getSuggestions` (`@`) over 3,000 paths x 20
 * 9) `keys_sgr_mouse_burst`: `parseMouseEvent` + `parseKey` on 50,000 SGR mouse / Kitty CSI-u events
 * 10) `bash_rolling_tail_10mb`: `RollingTailBuffer` ingesting 10 MB of 8 KB build-log chunks + 200 live ticks
 */
object Cycle5Benchmark {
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

    private fun bench(
        name: String,
        label: String,
        warmup: Int,
        runs: Int,
        block: () -> Triple<Long, Long, Long>, // work, errors, checksum
    ) {
        val threadBean = ManagementFactory.getThreadMXBean()
        if (threadBean.isThreadCpuTimeSupported && !threadBean.isThreadCpuTimeEnabled) {
            runCatching { threadBean.isThreadCpuTimeEnabled = true }
        }
        var bh = 0L
        repeat(warmup) {
            val r = block()
            bh = bh * 31L + r.third
        }
        val samples = ArrayList<Sample>(runs)
        repeat(runs) {
            val gc0 = gcCount()
            val alloc0 = threadAllocBytes()
            val cpu0 = if (threadBean.isThreadCpuTimeEnabled) threadBean.currentThreadCpuTime else -1L
            val t0 = System.nanoTime()

            val (work, err, chk) = block()

            val t1 = System.nanoTime()
            val cpu1 = if (threadBean.isThreadCpuTimeEnabled) threadBean.currentThreadCpuTime else -1L
            val alloc1 = threadAllocBytes()
            val gc1 = gcCount()
            bh = bh * 31L + chk
            samples += Sample(
                wallMs = (t1 - t0) / 1_000_000.0,
                cpuMs = if (cpu0 >= 0 && cpu1 >= 0) (cpu1 - cpu0) / 1_000_000.0 else -1.0,
                allocMB = if (alloc0 >= 0 && alloc1 >= 0) (alloc1 - alloc0) / (1024.0 * 1024.0) else -1.0,
                gcCount = gc1 - gc0,
                workCount = work,
                errors = err,
                checksum = chk,
            )
        }
        val sorted = samples.map { it.wallMs }.sorted()
        val medianWall = sorted[sorted.size / 2]
        val minWall = sorted.first()
        val maxWall = sorted.last()
        val medianCpu = samples.map { it.cpuMs }.sorted()[samples.size / 2]
        val medianAlloc = samples.map { it.allocMB }.sorted()[samples.size / 2]
        val totalGc = samples.sumOf { it.gcCount }
        val totalErr = samples.sumOf { it.errors }
        val last = samples.last()
        println(
            String.format(
                Locale.US,
                "CYCLE5_BENCH|name=%s|label=%s|runs=%d|medianMs=%.3f|minMs=%.3f|maxMs=%.3f|cpuMs=%.3f|allocMB=%.2f|gc=%d|work=%d|err=%d|chk=%d",
                name, label, runs, medianWall, minWall, maxWall, medianCpu, medianAlloc, totalGc, last.workCount, totalErr, bh,
            ),
        )
    }

    private fun buildRecursiveTree(depth: Int): JsonObject {
        if (depth <= 0) {
            return buildJsonObject {
                put("val", "42")
            }
        }
        return buildJsonObject {
            put("left", buildRecursiveTree(depth - 1))
            put("right", buildRecursiveTree(depth - 1))
        }
    }

    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @JvmStatic
    fun main(args: Array<String>) = runBlocking {
        val label = args.getOrElse(0) { "cycle5" }
        val warmup = args.getOrElse(1) { "2" }.toInt()
        val runs = args.getOrElse(2) { "7" }.toInt()

        // 1. CompiledMultipleOf big-mantissa (>18 sig digits) against large finite exponent (shift = 632)
        run {
            val schema = compileSchema(
                buildJsonObject {
                    put("type", "number")
                    put("multipleOf", kotlinx.serialization.json.JsonUnquotedLiteral("1.0000000000000000001e-305"))
                },
            )
            val hugeNonMultiple = kotlinx.serialization.json.JsonUnquotedLiteral("1e308")
            val hugeMultiple = kotlinx.serialization.json.JsonUnquotedLiteral("10000000000000000001e289")
            bench("schema_multipleof_big", label, warmup, runs) {
                var chk = 0L
                var err = 0L
                repeat(200) {
                    val a = schema.check(hugeNonMultiple)
                    val b = schema.check(hugeMultiple)
                    if (a || !b) err++
                    chk = chk * 31L + (if (b) 1L else 0L)
                }
                Triple(400L, err, chk)
            }
        }

        // 2. Recursive union coercion (>32 nodes so MemoRing(32) thrashes into exponential O(B^D))
        run {
            val schema = compileSchema(
                buildJsonObject {
                    put(
                        "\$defs",
                        buildJsonObject {
                            put(
                                "expr",
                                buildJsonObject {
                                    put(
                                        "anyOf",
                                        buildJsonArray {
                                            // Branch 1: untagged branch requiring extra field (descends left & right before failing)
                                            add(
                                                buildJsonObject {
                                                    put("type", "object")
                                                    put(
                                                        "properties",
                                                        buildJsonObject {
                                                            put("left", buildJsonObject { put("\$ref", "#/\$defs/expr") })
                                                            put("right", buildJsonObject { put("\$ref", "#/\$defs/expr") })
                                                            put("mustHaveTag", buildJsonObject { put("type", "string") })
                                                        },
                                                    )
                                                    put(
                                                        "required",
                                                        buildJsonArray {
                                                            add(JsonPrimitive("left"))
                                                            add(JsonPrimitive("right"))
                                                            add(JsonPrimitive("mustHaveTag"))
                                                        },
                                                    )
                                                },
                                            )
                                            // Branch 2: untagged branch succeeding after coercing children
                                            add(
                                                buildJsonObject {
                                                    put("type", "object")
                                                    put(
                                                        "properties",
                                                        buildJsonObject {
                                                            put("left", buildJsonObject { put("\$ref", "#/\$defs/expr") })
                                                            put("right", buildJsonObject { put("\$ref", "#/\$defs/expr") })
                                                        },
                                                    )
                                                    put(
                                                        "required",
                                                        buildJsonArray {
                                                            add(JsonPrimitive("left"))
                                                            add(JsonPrimitive("right"))
                                                        },
                                                    )
                                                },
                                            )
                                            // Branch 3: leaf with string -> integer coercion
                                            add(
                                                buildJsonObject {
                                                    put("type", "object")
                                                    put(
                                                        "properties",
                                                        buildJsonObject {
                                                            put("val", buildJsonObject { put("type", "integer") })
                                                        },
                                                    )
                                                    put(
                                                        "required",
                                                        buildJsonArray {
                                                            add(JsonPrimitive("val"))
                                                        },
                                                    )
                                                },
                                            )
                                        },
                                    )
                                },
                            )
                        },
                    )
                    put("\$ref", "#/\$defs/expr")
                },
                CompileOptions(coerce = true),
            )
            // Depth 6 = 127 nodes (>32 MemoRing cap); untagged 2-branch recursive union -> exponential thrash on baseline
            val tree = buildRecursiveTree(6)
            bench("schema_recursive_union_coerce", label, warmup = 1, runs = runs) {
                var chk = 0L
                var err = 0L
                repeat(2) {
                    val res = schema.parse(tree)
                    if (res is ParseResult.Ok) {
                        chk = chk * 31L + (res.value as JsonObject).size
                    } else {
                        err++
                    }
                }
                Triple(2L, err, chk)
            }
        }

        // 3. Mixed-type untagged anyOf (16 branches)
        run {
            val schema = compileSchema(
                buildJsonObject {
                    put(
                        "anyOf",
                        buildJsonArray {
                            repeat(5) { idx ->
                                add(
                                    buildJsonObject {
                                        put("type", "string")
                                        put("minLength", 10 + idx)
                                        put("pattern", "^prefix_${idx}_[a-z0-9]+$")
                                    },
                                )
                            }
                            repeat(5) { idx ->
                                add(
                                    buildJsonObject {
                                        put("type", "array")
                                        put("minItems", idx + 1)
                                        put("items", buildJsonObject { put("type", "integer") })
                                    },
                                )
                            }
                            repeat(5) { idx ->
                                add(
                                    buildJsonObject {
                                        put("type", "object")
                                        put(
                                            "properties",
                                            buildJsonObject {
                                                put("field_$idx", buildJsonObject { put("type", "string") })
                                            },
                                        )
                                        put("required", buildJsonArray { add(JsonPrimitive("field_$idx")) })
                                    },
                                )
                            }
                            add(buildJsonObject { put("type", "boolean") })
                        },
                    )
                },
            )
            val samples: List<JsonElement> = listOf(
                JsonPrimitive(true),
                JsonPrimitive(false),
                JsonPrimitive("prefix_4_abc123456"),
                buildJsonObject { put("field_4", "ok") },
                JsonArray(listOf(JsonPrimitive(1), JsonPrimitive(2), JsonPrimitive(3))),
            )
            bench("schema_mixed_type_union", label, warmup, runs) {
                var chk = 0L
                var err = 0L
                var work = 0L
                repeat(4_000) { i ->
                    val el = samples[i % samples.size]
                    if (schema.check(el)) chk++ else err++
                    work++
                }
                Triple(work, err, chk)
            }
        }

        // 4. ScrollHistory.render(100) across 2,000 cached entries
        run {
            val history = ScrollHistory()
            repeat(2_000) { i ->
                history.addChild(Text("Turn #$i: Implementing KMP multiplatform streaming diff engine cleanly.", paddingX = 1, paddingY = 0))
            }
            bench("scrollhistory_render_2k", label, warmup, runs) {
                var chk = 0L
                var work = 0L
                repeat(20) {
                    val lines = history.render(100)
                    chk = chk * 31L + lines.size + lines.last().length
                    work += lines.size
                }
                Triple(work, 0L, chk)
            }
        }

        // 5. Fullscreen TUI with 2,000-entry ScrollHistory + overlay modal navigating 30 frames
        run {
            val terminal = VirtualTerminal(columns = 120, rows = 36)
            val tui = TUI(terminal, mode = TuiMode.FULLSCREEN)
            val history = ScrollHistory()
            repeat(2_000) { i ->
                history.addChild(Text("Message #$i: Detailed agent analysis output with tokens and status.", paddingX = 1, paddingY = 0))
            }
            val scrollView = ScrollView(history, follow = ScrollFollow.END)
            val root = VStack().apply {
                add(Text("Pi Header · gpt-5 · medium · MCP 2/2", paddingX = 1, paddingY = 0), basis = 1, grow = 0.0, shrink = 0.0)
                add(scrollView, grow = 1.0, shrink = 1.0)
                add(Text("> composer prompt ready", paddingX = 1, paddingY = 0), basis = 1, grow = 0.0, shrink = 0.0)
            }
            var selectedIdx = 0
            val modal = object : Component {
                override fun render(width: Int): List<String> = List(12) { row ->
                    val marker = if (row == selectedIdx) "→" else " "
                    "$marker Option #$row — Switch model or action".take(width)
                }
            }
            tui.setLayoutRoot(root)
            tui.showOverlay(modal, OverlayOptions(widthPercent = 60, maxHeight = 14))
            tui.start()
            tui.renderNow(force = true)

            bench("tui_fullscreen_overlay_nav", label, warmup, runs) {
                var chk = 0L
                repeat(30) { step ->
                    selectedIdx = step % 12
                    tui.renderNow()
                    chk = chk * 31L + terminal.writes.size
                }
                Triple(30L, 0L, chk)
            }
            tui.stop()
        }

        // 6. SyntaxHighlight.highlightCode on 1,000 lines of Kotlin
        run {
            val code = buildString(64_000) {
                repeat(200) { i ->
                    appendLine("@Suppress(\"UNCHECKED_CAST\")")
                    appendLine("public fun processOrder_$i(items: List<String>, limit: Int = 1024): Result<Int> {")
                    appendLine("    val prefix = \"order-\${items.size}-status\" // compute normalized status")
                    appendLine("    if (items.isEmpty() || limit <= 0) return Result.failure(IllegalArgumentException(prefix))")
                    appendLine("    return Result.success(items.sumOf { it.length } + $i)")
                    appendLine("}")
                }
            }
            bench("syntax_highlight_1k_lines", label, warmup, runs) {
                var chk = 0L
                var work = 0L
                repeat(10) {
                    val out = SyntaxHighlight.highlightCode(code, "kotlin")
                    chk = chk * 31L + out.size + out.last().length
                    work += out.size
                }
                Triple(work, 0L, chk)
            }
        }

        // 7. AnsiUtils visibleWidth + truncateToWidth on 5,000 box-drawing UI lines
        run {
            val lines = List(5_000) { i ->
                when (i % 3) {
                    0 -> "╭" + "─".repeat(118) + "╮"
                    1 -> "│ ◆ Assistant · gpt-5 · medium · ● MCP 2/2 • ready → $i " + "─".repeat(40) + " │"
                    else -> "╰" + "─".repeat(50) + " Esc close · ↑↓ navigate " + "─".repeat(43) + "╯"
                }
            }
            bench("ansi_box_border_width", label, warmup, runs) {
                var chk = 0L
                var work = 0L
                for (line in lines) {
                    val w = visibleWidth(line)
                    val t = truncateToWidth(line, 96)
                    chk = chk * 31L + w + t.length
                    work++
                }
                Triple(work, 0L, chk)
            }
        }

        // 8. CombinedAutocompleteProvider `@file` fuzzy filtering over 3,000 workspace paths
        run {
            val paths = List(3_000) { i ->
                "pik-coding-agent/src/commonMain/kotlin/dev/pik/coding/module_${i / 30}/ServiceHandler$i.kt"
            }
            val provider = CombinedAutocompleteProvider(
                commandsProvider = { emptyList() },
                fileCandidatesProvider = { paths },
            )
            val queries = listOf("@s", "@sr", "@src", "@src/", "@src/m", "@src/mo", "@src/mod", "@src/mod_5", "@sh", "@sh12")
            bench("autocomplete_fuzzy_3k", label, warmup, runs) {
                var chk = 0L
                var work = 0L
                runBlocking {
                    repeat(2) {
                        for (q in queries) {
                            val res = provider.getSuggestions(listOf(q), cursorLine = 0, cursorCol = q.length)
                            chk = chk * 31L + (res?.items?.size ?: 0)
                            work += paths.size
                        }
                    }
                }
                Triple(work, 0L, chk)
            }
        }

        // 9. Keys.kt SGR mouse + Kitty CSI-u parsing burst (50,000 events)
        run {
            val mouseSeqs = Array(10) { i -> "\u001B[<64;${40 + i};${12 + i}M" }
            val kittySeqs = arrayOf(
                "\u001B[99;5u",
                "\u001B[13;2u",
                "\u001B[1;5A",
                "\u001B[5;2~",
                "\u001B[27;2;13~",
            )
            bench("keys_sgr_mouse_burst", label, warmup, runs) {
                var chk = 0L
                var err = 0L
                var work = 0L
                repeat(25_000) { i ->
                    val m = parseMouseEvent(mouseSeqs[i % mouseSeqs.size])
                    val k = parseKey(kittySeqs[i % kittySeqs.size])
                    if (m == null || k == null) err++
                    chk = chk * 31L + (m?.col ?: 0) + (k?.length ?: 0)
                    work += 2
                }
                Triple(work, err, chk)
            }
        }

        // 10. RollingTailBuffer ingesting 10 MB of 8 KB chunks (~160,000 lines) + 200 live ticks
        run {
            val chunk = buildString(8_192) {
                repeat(128) { i ->
                    append("[INFO] 2026-12-24 compiling module_chunk_line_$i target=jvm status=ok\n")
                }
            }
            val chunkCount = (10 * 1024 * 1024) / chunk.length
            bench("bash_rolling_tail_10mb", label, warmup, runs) {
                val buf = RollingTailBuffer()
                var chk = 0L
                repeat(chunkCount) { c ->
                    buf.append(chunk)
                    if (c % 6 == 0) {
                        chk = chk * 31L + buf.renderTail().length
                    }
                }
                val tail = buf.renderTail()
                chk = chk * 31L + tail.length
                Triple(chunkCount.toLong(), if (tail.isEmpty()) 1L else 0L, chk)
            }
        }
    }
}
