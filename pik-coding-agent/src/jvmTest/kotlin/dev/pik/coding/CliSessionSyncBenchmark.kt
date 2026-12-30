package dev.pik.coding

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
import dev.pik.coding.platform.InMemoryFileSystem
import dev.pik.coding.runtime.SessionManagerCliBindingStore
import dev.pik.coding.session.SessionManager
import java.lang.management.ManagementFactory
import java.util.Locale

/**
 * Vetted JVM benchmark for Axis 3: `SessionManagerCliBindingStore` + `planCliSessionSync`
 * over a realistic multi-branch 5,000-entry `SessionManager` tree.
 */
object CliSessionSyncBenchmark {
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

    @JvmStatic
    fun main(args: Array<String>) {
        val label = args.getOrNull(0) ?: "baseline"
        val runs = args.getOrNull(1)?.toIntOrNull()?.coerceAtLeast(5) ?: 7
        val warmup = args.getOrNull(2)?.toIntOrNull()?.coerceAtLeast(1) ?: 2

        val fs = InMemoryFileSystem()
        val sm = SessionManager.inMemory("/bench-repo", fs)
        val store = SessionManagerCliBindingStore { sm }
        val caps = RuntimeCapabilities(
            executesToolsExternally = true,
            supportsSessionResume = true,
            supportsSessionFork = true,
            supportsTurnLevelFork = true,
        )

        // Build 5,000-entry multi-branch session tree (10 branches x ~500 entries each)
        val rootMsgId = sm.appendMessage(UserMessage("root", timestamp = 1L).toAgentMessage())
        val branchLeaves = mutableListOf<String>()
        var sharedForkPointLeaf = ""
        for (b in 0 until 10) {
            if (b > 0) sm.branch(rootMsgId)
            val remoteId = if (b < 2) "th-shared-fork" else "th-branch-$b"
            for (step in 0 until 240) {
                sm.appendMessage(UserMessage("u-$b-$step", timestamp = (b * 1000 + step).toLong()).toAgentMessage())
                val aId = sm.appendMessage(
                    AssistantMessage(
                        content = listOf(TextContent("a-$b-$step")),
                        api = KnownApi.CLI_CODEX,
                        provider = KnownProvider.CODEX_CLI,
                        model = "gpt-6-luna",
                        stopReason = StopReason.STOP,
                        timestamp = (b * 1000 + step).toLong(),
                    ).toAgentMessage(),
                )
                if (step % 20 == 19 || step == 239) {
                    store.appendBinding(
                        CliSessionBinding(
                            providerId = KnownProvider.CODEX_CLI,
                            protocol = "codex-app-server",
                            remoteSessionId = remoteId,
                            lastTurnId = "turn-$b-$step",
                            syncedLeafEntryId = aId,
                            cwd = "/bench-repo",
                            modelId = "gpt-6-luna",
                        ),
                    )
                    if (b == 0 && step == 199) {
                        sharedForkPointLeaf = sm.getLeafId()!!
                    }
                }
            }
            branchLeaves += sm.getLeafId()!!
        }

        val totalEntries = sm.getEntries().size
        val pathALeaf = branchLeaves.last() // ExactResume on unique remoteSessionId
        val pathBLeaf = sharedForkPointLeaf // NativeFork (superseded on branch 1)

        println("SYNC_BENCH_ENV|label=$label|entries=$totalEntries|branches=10|runs=$runs|warmup=$warmup")

        fun runCase(name: String, targetLeaf: String, expectedType: String) {
            sm.branch(targetLeaf)
            val threadBean = ManagementFactory.getThreadMXBean()
            if (threadBean.isThreadCpuTimeSupported && !threadBean.isThreadCpuTimeEnabled) {
                runCatching { threadBean.isThreadCpuTimeEnabled = true }
            }
            val ops = 500
            fun oneRun(): Triple<Long, Long, Long> {
                var errs = 0L
                var chk = 0L
                repeat(ops) {
                    val plan = planCliSessionSync(KnownProvider.CODEX_CLI, "/bench-repo", store, caps)
                    val ok = when (expectedType) {
                        "ExactResume" -> plan is CliSyncPlan.ExactResume
                        "NativeFork" -> plan is CliSyncPlan.NativeFork
                        else -> false
                    }
                    if (!ok) errs++
                    chk += plan.javaClass.simpleName.length
                }
                return Triple(ops.toLong(), errs, chk)
            }

            repeat(warmup) { blackhole = blackhole xor oneRun().third }
            val walls = DoubleArray(runs)
            val allocs = DoubleArray(runs)
            var totalGc = 0L
            var totalErr = 0L
            var lastChk = 0L
            for (r in 0 until runs) {
                val gc0 = gcCount()
                val a0 = threadAllocBytes()
                val t0 = System.nanoTime()
                val (_, err, chk) = oneRun()
                val t1 = System.nanoTime()
                val a1 = threadAllocBytes()
                val gc1 = gcCount()
                walls[r] = (t1 - t0) / 1_000_000.0
                allocs[r] = if (a0 >= 0 && a1 >= 0) (a1 - a0) / (1024.0 * 1024.0) else -1.0
                totalGc += (gc1 - gc0)
                totalErr += err
                lastChk = chk
                blackhole = blackhole xor chk
            }
            walls.sort()
            allocs.sort()
            val mid = runs / 2
            val usPerOp = (walls[mid] * 1_000.0) / ops
            println(
                String.format(
                    Locale.US,
                    "SYNC_BENCH|name=%s|label=%s|runs=%d|ops=%d|medianMs=%.4f|rangeMs=%.4f..%.4f|medianUsPerOp=%.2f|allocMB=%.3f|gc=%d|errors=%d|chk=%d",
                    name,
                    label,
                    runs,
                    ops,
                    walls[mid],
                    walls.first(),
                    walls.last(),
                    usPerOp,
                    allocs[mid],
                    totalGc,
                    totalErr,
                    lastChk,
                ),
            )
        }

        runCase("axis3_sync_5k_tree_pathA_exact_resume", pathALeaf, "ExactResume")
        runCase("axis3_sync_5k_tree_pathB_native_fork", pathBLeaf, "NativeFork")
    }
}
