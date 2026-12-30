package dev.pik.coding

import dev.pik.coding.platform.FileSystem
import dev.pik.coding.platform.defaultFileSystem
import dev.pik.coding.resources.ResourceLoader
import dev.pik.coding.session.SessionManager
import dev.pik.coding.tools.FindTool
import dev.pik.coding.tools.GrepTool
import dev.pik.coding.tools.normalizeToLF
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.lang.management.ManagementFactory
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.Locale

/**
 * Reproducible JVM benchmark harness for Cycle 2 non-interactive pik-coding-agent axes:
 * 1) Cold SessionManager.list() (unindexed cold scan + cold-process indexed scan + warm scan)
 * 2) ResourceLoader.loadSkills() across 100 large (60KB) SKILL.md files
 * 3) Kotlin GrepTool regex search over 300 CRLF files (via wrapped FileSystem bypassing rg)
 * 4) Kotlin FindTool / walkFiles over a 1,500-file / 150-dir nested tree (via wrapped FileSystem bypassing fd)
 * 5) normalizeToLF on large CRLF source payloads
 */
object Cycle2CodingAgentBenchmark {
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

    private inline fun bench(
        name: String,
        label: String,
        warmup: Int,
        runs: Int,
        crossinline block: () -> Triple<Long, Long, Long>, // (workCount, errors, checksum)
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
        val work = samples.last().workCount
        println(
            String.format(
                Locale.US,
                "CYCLE2_BENCH|name=%s|label=%s|runs=%d|medianMs=%.3f|minMs=%.3f|maxMs=%.3f|cpuMs=%.3f|allocMB=%.2f|gc=%d|work=%d|err=%d|chk=%d",
                name, label, runs, medianWall, minWall, maxWall, medianCpu, medianAlloc, totalGc, work, totalErr, bh,
            ),
        )
    }

    @JvmStatic
    fun main(args: Array<String>) = runBlocking {
        val label = args.getOrElse(0) { "baseline" }
        val warmup = args.getOrElse(1) { "2" }.toInt()
        val runs = args.getOrElse(2) { "7" }.toInt()
        val root = Files.createTempDirectory("pik-cycle2-bench").toFile()
        val fs = defaultFileSystem()
        try {
            // Dataset 1: 80 realistic session JSONL files (~24 MB total, with big tool results & assistant messages)
            val sessDir = File(root, "sessions").apply { mkdirs() }
            val bigToolOut = "tool-output-line-0123456789abcdef-".repeat(120) // ~4 KB per toolResult line
            for (s in 1..80) {
                val f = File(sessDir, "2026-12-23T08-00-${s.toString().padStart(2, '0')}_sess-$s.jsonl")
                f.bufferedWriter(StandardCharsets.UTF_8).use { w ->
                    w.write("""{"type":"session","version":3,"id":"sess-$s","timestamp":"2026-12-23T08:00:00Z","cwd":"/repo/app"}""")
                    w.write("\n")
                    w.write("""{"type":"message","id":"u1","parentId":null,"timestamp":"2026-12-23T08:00:01Z","message":{"role":"user","content":[{"type":"text","text":"Inspect module $s and fix latency"}],"timestamp":1766476801000}}""")
                    w.write("\n")
                    var prev = "u1"
                    for (t in 1..30) {
                        val aid = "a$t"
                        val tid = "tr$t"
                        w.write("""{"type":"message","id":"$aid","parentId":"$prev","timestamp":"2026-12-23T08:00:02Z","message":{"role":"assistant","content":[{"type":"text","text":"Running tool $t"}],"api":"anthropic-messages","provider":"anthropic","model":"claude-sonnet-4-6","stopReason":"toolUse","timestamp":1766476802000}}""")
                        w.write("\n")
                        w.write("""{"type":"message","id":"$tid","parentId":"$aid","timestamp":"2026-12-23T08:00:03Z","message":{"role":"toolResult","toolCallId":"tc$t","toolName":"read","content":[{"type":"text","text":"$bigToolOut"}],"isError":false,"timestamp":1766476803000}}""")
                        w.write("\n")
                        prev = tid
                    }
                    if (s % 5 == 0) {
                        w.write("""{"type":"session_info","id":"si1","parentId":"$prev","timestamp":"2026-12-23T08:00:04Z","name":"Named Session $s"}""")
                        w.write("\n")
                    }
                }
                f.setLastModified(1_766_476_800_000L + s * 1000L)
            }

            // 1a. Truly cold unindexed scan (delete any sidecar index + clear in-memory cache every iteration)
            val indexFile = File(sessDir, ".pik-sessions-index.v1.json")
            bench("session_list_cold_unindexed_80f_12mb", label, warmup, runs) {
                SessionManager.clearSessionInfoCacheForTesting()
                if (indexFile.exists()) indexFile.delete()
                val list = SessionManager.list(sessDir.absolutePath, fs)
                var err = 0L
                if (list.size != 80) err++
                var chk = 0L
                for (item in list) {
                    if (item.messageCount != 61) err++
                    if (item.firstMessage.isEmpty()) err++
                    chk = chk * 31L + item.id.hashCode() + item.messageCount * 17L + item.firstMessage.length
                }
                Triple(list.size.toLong(), err, chk)
            }

            // 1b. Cold-process restart scan (in-memory cache cleared, persistent sidecar index present if supported)
            SessionManager.clearSessionInfoCacheForTesting()
            SessionManager.list(sessDir.absolutePath, fs) // seed index if implemented
            bench("session_list_cold_process_80f_12mb", label, warmup, runs) {
                SessionManager.clearSessionInfoCacheForTesting()
                val list = SessionManager.list(sessDir.absolutePath, fs)
                var err = 0L
                if (list.size != 80) err++
                var chk = 0L
                for (item in list) {
                    if (item.messageCount != 61) err++
                    if (item.firstMessage.isEmpty()) err++
                    chk = chk * 31L + item.id.hashCode() + item.messageCount * 17L + item.firstMessage.length
                }
                Triple(list.size.toLong(), err, chk)
            }

            // 1c. Warm repeated SessionManager.list() (in-memory cache hot)
            bench("session_list_warm_80f_12mb", label, warmup, runs) {
                val list = SessionManager.list(sessDir.absolutePath, fs)
                var err = 0L
                if (list.size != 80) err++
                var chk = 0L
                for (item in list) {
                    chk = chk * 31L + item.id.hashCode() + item.messageCount * 17L
                }
                Triple(list.size.toLong(), err, chk)
            }

            // Dataset 2: 100 skills each with ~60 KB SKILL.md body (~6 MB total)
            val skillsRoot = File(root, "skills_project").apply { mkdirs() }
            val skillsDir = File(skillsRoot, ".pik/skills").apply { mkdirs() }
            val agentEmptyDir = File(root, "agent_empty").apply { mkdirs() }
            val bodyBlock = buildString {
                repeat(1000) { idx ->
                    append("Paragraph line $idx: detailed guidance, tables, and examples for agent workflows.\r\n")
                }
            }
            for (i in 1..100) {
                val sd = File(skillsDir, "skill-${i.toString().padStart(3, '0')}").apply { mkdirs() }
                File(sd, "SKILL.md").writeText(
                    "---\r\nname: skill-$i\r\ndescription: Specialized workflow skill number $i\r\ndisable-model-invocation: false\r\n---\r\n\r\n$bodyBlock",
                    StandardCharsets.UTF_8,
                )
            }
            bench("resource_load_skills_100x60kb", label, warmup, runs) {
                val skills = ResourceLoader.loadSkills(skillsRoot.absolutePath, agentEmptyDir.absolutePath, fs)
                var err = 0L
                val syntheticCount = skills.count { it.name.startsWith("skill-") }
                if (syntheticCount != 100) err++
                var chk = 0L
                for (s in skills) {
                    if (s.description.isEmpty()) err++
                    chk = chk * 31L + s.name.hashCode() + s.description.length
                }
                Triple(skills.size.toLong(), err, chk)
            }

            // Dataset 3: 300 CRLF Kotlin files (~2.4 MB) for GrepTool fallback regex (no rg)
            val grepRoot = File(root, "grep_crlf_repo").apply { mkdirs() }
            val grepSrc = File(grepRoot, "src/main/kotlin/pkg").apply { mkdirs() }
            for (i in 1..300) {
                val sb = StringBuilder(8192)
                sb.append("package pkg\r\n")
                for (ln in 1..120) {
                    if (i % 15 == 0 && ln == 77) {
                        sb.append("public fun computeTarget_$i(v: Int): Int = v + $i // MATCH_MARKER_$i\r\n")
                    } else {
                        sb.append("private fun helper_${i}_$ln(x: Int): Int = x * $ln + $i // regular line content\r\n")
                    }
                }
                File(grepSrc, "Service$i.kt").writeText(sb.toString(), StandardCharsets.UTF_8)
            }
            // Wrap FileSystem so `fs === defaultFileSystem()` is false and Kotlin GrepTool path is measured deterministically
            val nonDefaultFs = object : FileSystem by fs {}
            val grepTool = GrepTool(grepRoot.absolutePath, nonDefaultFs)
            bench("grep_fallback_regex_300_crlf_files", label, warmup, runs) {
                val res = runBlocking {
                    grepTool.execute(
                        "g-bench",
                        buildJsonObject {
                            put("pattern", "computeTarget_\\d+\\(v: Int\\)")
                            put("limit", 100)
                        },
                    ) {}
                }
                val text = (res.content.first() as dev.pik.ai.model.TextContent).text
                val lines = text.lines()
                val err = if (lines.size != 20) 1L else 0L
                val chk = lines.fold(0L) { acc, s -> acc * 31L + s.length }
                Triple(300L, err, chk)
            }

            // Dataset 4: Nested 150 directories / 1,500 files for walkFiles (FindTool fallback on real disk)
            val walkRoot = File(root, "walk_repo").apply { mkdirs() }
            for (d in 1..15) {
                for (sub in 1..10) {
                    val dir = File(walkRoot, "pkg$d/sub$sub").apply { mkdirs() }
                    for (f in 1..10) {
                        val ext = if (f == 10 && sub == 10) "target" else "kt"
                        File(dir, "File_${d}_${sub}_$f.$ext").writeText("package p$d\nval x = $f\n", StandardCharsets.UTF_8)
                    }
                }
            }
            // Note: we benchmark BOTH raw FileSystem (via FindTool when fd is absent or via helper) and
            // directly on real defaultFileSystem by testing FindTool on *.target
            val findToolFallback = FindTool(walkRoot.absolutePath, nonDefaultFs)
            bench("find_walk_1500f_150d_wrapped_fs", label, warmup, runs) {
                val res = runBlocking {
                    findToolFallback.execute(
                        "f-bench",
                        buildJsonObject {
                            put("pattern", "**/*.target")
                            put("limit", 1000)
                        },
                    ) {}
                }
                val text = (res.content.first() as dev.pik.ai.model.TextContent).text
                val lines = text.lines()
                val err = if (lines.size != 15) 1L else 0L
                val chk = lines.fold(0L) { acc, s -> acc * 31L + s.hashCode() }
                Triple(1500L, err, chk)
            }

            // Direct defaultFileSystem FindTool/walkFiles benchmark (measures DirectoryScanner syscall collapse)
            val findToolReal = FindTool(walkRoot.absolutePath, fs)
            bench("find_walk_1500f_150d_real_fs", label, warmup, runs) {
                val res = runBlocking {
                    findToolReal.execute(
                        "f-real",
                        buildJsonObject {
                            put("pattern", "**/*.target")
                            put("limit", 1000)
                        },
                    ) {}
                }
                val text = (res.content.first() as dev.pik.ai.model.TextContent).text
                val lines = text.lines()
                val err = if (lines.size != 15) 1L else 0L
                val chk = lines.fold(0L) { acc, s -> acc * 31L + s.hashCode() }
                Triple(1500L, err, chk)
            }

            // Direct defaultFileSystem GrepTool regex benchmark over 300 CRLF files (measures CRLF + DirectoryScanner)
            val grepToolReal = GrepTool(grepRoot.absolutePath, fs)
            bench("grep_real_fs_regex_300_crlf_files", label, warmup, runs) {
                val res = runBlocking {
                    grepToolReal.execute(
                        "g-real",
                        buildJsonObject {
                            put("pattern", "computeTarget_\\d+\\(v: Int\\)")
                            put("limit", 100)
                        },
                    ) {}
                }
                val text = (res.content.first() as dev.pik.ai.model.TextContent).text
                val lines = text.lines()
                val err = if (lines.size != 20) 1L else 0L
                val chk = lines.fold(0L) { acc, s -> acc * 31L + s.length }
                Triple(300L, err, chk)
            }

            // Direct defaultFileSystem listDir/walk test (for DirectoryScanner on real JvmFileSystem!)
            // Measure walkFiles via GrepTool on single-file/dir with pattern guaranteed to use defaultFileSystem directory enumeration
            bench("jvm_fs_listdir_walk_150d_1500f", label, warmup, runs) {
                var fileCount = 0L
                var dirCount = 0L
                val stack = ArrayDeque<String>()
                stack.addLast(walkRoot.absolutePath)
                while (stack.isNotEmpty()) {
                    val cur = stack.removeLast()
                    val entries = fs.listDir(cur)
                    for (e in entries) {
                        if (e.isDirectory) {
                            dirCount++
                            stack.addLast(e.path)
                        } else {
                            fileCount++
                        }
                    }
                }
                val err = if (fileCount != 1500L || dirCount != 165L) 1L else 0L
                Triple(fileCount + dirCount, err, fileCount * 31L + dirCount)
            }

            // Dataset 5: normalizeToLF on 2 MB CRLF source string (10 iterations per run)
            val bigCrlf = buildString(2_200_000) {
                for (i in 1..40_000) {
                    append("val sampleLine_$i = \"content-payload-abcdef0123456789\"\r\n")
                }
            }
            bench("normalize_to_lf_2mb_x10", label, warmup, runs) {
                var chk = 0L
                var err = 0L
                repeat(10) {
                    val out = normalizeToLF(bigCrlf)
                    if ('\r' in out) err++
                    chk = chk * 31L + out.length
                }
                Triple(10L, err, chk)
            }
        } finally {
            SessionManager.clearSessionInfoCacheForTesting()
            root.deleteRecursively()
        }
    }
}
