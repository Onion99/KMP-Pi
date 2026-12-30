package dev.pik.coding

import dev.pik.agent.RuntimeCapabilities
import dev.pik.agent.toAgentMessage
import dev.pik.ai.model.UserMessage
import dev.pik.cli.session.CliSyncPlan
import dev.pik.coding.loop.LoopLedgerEntry
import dev.pik.coding.loop.LoopStateMachine
import dev.pik.coding.loop.StepOutcome
import dev.pik.coding.modes.interactive.ToolRenderers
import dev.pik.coding.runtime.SessionManagerCliBindingStore
import dev.pik.coding.session.SessionManager
import java.lang.management.ManagementFactory
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Vetted JVM benchmark harness for Wave 2B `:pik-coding-agent` optimizations (Axes 2, 3, 4).
 * Run with `-Dpi.wave2b.bench=true -Dpi.bench.label=baseline|after`.
 */
class Wave2BLoopAndCodingBenchmarkTest {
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
                "W2B_CODING|name=%s|label=%s|runs=%d|medianMs=%.4f|rangeMs=%.4f..%.4f|cpuMs=%.4f|allocMB=%.3f|gc=%d|work=%d|errors=%d|chk=%d|bh=%d",
                name, label, runs, walls[mid], walls.first(), walls.last(), cpus[mid], allocs[mid], gcs,
                samples.last().workCount, errs, samples.last().checksum, bh,
            ),
        )
        assertEquals(0L, errs, "Benchmark $name reported errors")
    }

    @Test
    fun runWave2BLoopAndCodingBenchmarks() {
        if (System.getenv("PIK_WAVE2B_BENCH") != "true" && System.getProperty("pik.wave2b.bench") != "true") return
        val label = System.getenv("PIK_BENCH_LABEL") ?: System.getProperty("pik.bench.label") ?: "run"

        // 1. ToolRenderers word-diff expanded Ctrl+O on 400 paired lines of 150 distinct tokens each (150*150 DP cells * 400 = 9M cells)
        run {
            val diffText = buildString(120_000) {
                appendLine("@@ -1,400 +1,400 @@")
                repeat(400) { row ->
                    append('-')
                    repeat(75) { t -> append("old_${row}_$t ") }
                    append('\n')
                    append('+')
                    repeat(75) { t -> append("new_${row}_$t ") }
                    append('\n')
                }
            }
            bench("coding_w2b_worddiff_expanded_400x150", label, warmup = 1, runs = 5) {
                val rendered = ToolRenderers.renderInlineColoredDiff(diffText, maxLines = null)
                val errs = if (rendered.isEmpty()) 1L else 0L
                WorkResult(400L, errs, rendered.length.toLong())
            }
        }

        // 2. SessionManagerCliBindingStore empty-index backward walk over 6,000 non-CLI entries (compacted near tail so buildSessionContext is O(1))
        run {
            val sm = SessionManager.inMemory("/tmp/w2b")
            var lastId: String? = null
            repeat(6_000) { i ->
                lastId = sm.appendMessage(UserMessage("turn $i").toAgentMessage())
            }
            sm.appendCompaction("summary", lastId!!, 100L)
            sm.appendMessage(UserMessage("after compact").toAgentMessage())
            val store = SessionManagerCliBindingStore { sm }
            val caps = RuntimeCapabilities(supportsSessionResume = true)
            bench("coding_w2b_cli_binding_empty_index_6000x100", label, warmup = 1, runs = 5) {
                var work = 0L
                var errs = 0L
                var chk = 0L
                repeat(100) {
                    val plan = store.planSyncFast("cli-codex", "/tmp/w2b", caps)
                    if (plan !is CliSyncPlan.ColdStart) errs++
                    chk = chk * 31L + (plan as? CliSyncPlan.ColdStart)?.handoffMessages?.size.let { it ?: -1 }
                    work++
                }
                WorkResult(work, errs, chk)
            }
        }

        // 3. LoopStateMachine mailbox drain (2,000 published mails acked 1-by-1 -> O(Q^2) ArrayList shifting)
        run {
            bench("loop_w2b_mailbox_drain_2000", label, warmup = 1, runs = 5) {
                val machine = LoopStateMachine()
                machine.apply(
                    LoopLedgerEntry.RunStarted(
                        seq = 1L,
                        timestampMs = 1L,
                        runId = "r-mail",
                        planHash = "h1",
                        goal = "g",
                        baseCwd = ".",
                    ),
                )
                var seq = 2L
                val mails = List(2_000) { i ->
                    dev.pik.coding.loop.MailboxMessage(
                        id = "m-$i",
                        seq = (i + 1).toLong(),
                        channel = "tasks",
                        fromTrackId = "producer",
                        fromRoleId = "p",
                        fromStepId = "pub",
                        body = "item-$i",
                        timestampMs = seq,
                    )
                }
                machine.apply(
                    LoopLedgerEntry.StepCompleted(
                        seq = seq++,
                        timestampMs = seq,
                        stepRunId = "sr-pub",
                        trackId = "producer",
                        nodePath = "root/pub",
                        stepId = "pub",
                        roleId = "p",
                        iteration = 1,
                        outcome = StepOutcome(verdict = "CONTINUE", summary = "ok"),
                        outgoingMails = mails,
                    ),
                )
                var acked = 0L
                for (i in 0 until 2_000) {
                    machine.apply(
                        LoopLedgerEntry.StepCompleted(
                            seq = seq++,
                            timestampMs = seq,
                            stepRunId = "sr-c-$i",
                            trackId = "consumer",
                            nodePath = "root/c#$i",
                            stepId = "c",
                            roleId = "c",
                            iteration = i + 1,
                            outcome = StepOutcome(verdict = "CONTINUE", summary = "ok"),
                            ackedMailIds = listOf("m-$i"),
                        ),
                    )
                    acked++
                }
                val rem = machine.mailQueues["tasks"]?.size ?: 0
                val errs = if (rem != 0) 1L else 0L
                WorkResult(acked, errs, acked * 31L + rem)
            }
        }

        // 3. LoopStateMachine ancestor prefix lookup across 3,000 completed paths
        run {
            val machine = LoopStateMachine()
            machine.apply(
                LoopLedgerEntry.RunStarted(
                    seq = 1L,
                    timestampMs = 1L,
                    runId = "r1",
                    planHash = "h1",
                    goal = "g",
                    baseCwd = ".",
                ),
            )
            repeat(3_000) { i ->
                val np = "root/repeat#${i + 1}/seq/step-a"
                machine.apply(
                    LoopLedgerEntry.StepCompleted(
                        seq = (i + 2).toLong(),
                        timestampMs = (i + 2).toLong(),
                        stepRunId = "sr-$i",
                        trackId = "main",
                        nodePath = np,
                        stepId = "step-a",
                        roleId = "coder",
                        iteration = i + 1,
                        outcome = StepOutcome(verdict = "CONTINUE", summary = "ok"),
                    ),
                )
            }
            val prefixes = List(3_000) { i -> "root/repeat#${i + 1}" }
            bench("loop_w2b_has_completed_prefix_3000", label, warmup = 1, runs = 5) {
                var hits = 0L
                for (p in prefixes) {
                    if (machine.hasCompletedUnderPrefix(p)) hits++
                }
                val errs = if (hits != 3_000L) 1L else 0L
                WorkResult(prefixes.size.toLong(), errs, hits)
            }
        }
    }
}
