package dev.pik.coding

import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.Model
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.UserMessage
import dev.pik.agent.toAgentMessage
import dev.pik.coding.modes.interactive.InteractiveMode
import dev.pik.coding.modes.interactive.InteractiveModeOptions
import dev.pik.coding.modes.interactive.InteractiveTheme
import dev.pik.coding.modes.interactive.PikThemePalettes
import dev.pik.coding.platform.InMemoryFileSystem
import dev.pik.coding.resources.SettingsManager
import dev.pik.coding.sdk.CreateAgentSessionOptions
import dev.pik.coding.sdk.createAgentSession
import dev.pik.coding.session.SessionManager
import dev.pik.tui.components.EditorInputFeedbackMode
import dev.pik.tui.core.TuiMode
import dev.pik.tui.core.VirtualTerminal
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.lang.management.ManagementFactory
import java.util.Locale

/**
 * Alternating Before (OFF) vs After (FULL Direction A) benchmark on a realistic 120x36 split-pane
 * InteractiveMode workload (typing burst + 60fps animation stepping + backspace fireworks + settle),
 * vetted against benchmark-checklist (alternating runs, warmup, real work, error count, byte count,
 * and idle zero-write verification).
 */
object InputFeedbackBenchmark {
    private data class RunSample(
        val wallMs: Double,
        val cpuMs: Double,
        val allocMB: Double,
        val totalFrames: Int,
        val totalBytesWritten: Long,
        val idleExtraWrites: Int,
        val errors: Int,
        val checksum: Long,
    )

    private fun threadAllocBytes(): Long {
        val bean = ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean ?: return -1L
        if (!bean.isThreadAllocatedMemorySupported) return -1L
        if (!bean.isThreadAllocatedMemoryEnabled) runCatching { bean.isThreadAllocatedMemoryEnabled = true }
        @Suppress("DEPRECATION")
        return bean.getThreadAllocatedBytes(Thread.currentThread().id)
    }

    private fun runOnce(feedbackMode: EditorInputFeedbackMode): RunSample = runBlocking {
        val threadBean = ManagementFactory.getThreadMXBean()
        if (threadBean.isThreadCpuTimeSupported && !threadBean.isThreadCpuTimeEnabled) {
            runCatching { threadBean.isThreadCpuTimeEnabled = true }
        }
        val model = Model(
            id = "gpt-5.4",
            name = "gpt-5.4",
            api = KnownApi.FAUX,
            provider = "openai",
            baseUrl = "https://faux.local",
            reasoning = true,
            contextWindow = 128_000,
            maxTokens = 8192,
        )
        val fs = InMemoryFileSystem("/bench")
        val history = SessionManager.inMemory("/bench", fs)
        repeat(60) { i ->
            history.appendMessage(UserMessage("Turn $i: reviewing split-pane fullscreen diff performance").toAgentMessage())
            history.appendMessage(
                AssistantMessage(
                    content = listOf(TextContent("Response $i with `code($i)` and **bold** summary line.")),
                    api = KnownApi.FAUX,
                    provider = "openai",
                    model = "gpt-5.4",
                    stopReason = StopReason.STOP,
                ).toAgentMessage(),
            )
        }
        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/bench",
                agentDir = "/agent",
                model = model,
                noTools = true,
                enableMcp = false,
                sessionManager = history,
                settingsManager = SettingsManager.inMemory(),
                fs = fs,
                streamFn = { _, _, _ -> error("unexpected") },
            ),
        )
        var fakeNow = 1_000L
        val benchScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val vt = VirtualTerminal(columns = 120, rows = 36, isTty = true)
        val mode = InteractiveMode(
            session = session,
            terminal = vt,
            options = InteractiveModeOptions(
                tuiMode = TuiMode.FULLSCREEN,
                connectMcpOnStart = false,
                inputFeedback = feedbackMode,
                nowMs = { fakeNow },
            ),
            parentScope = benchScope,
        )
        val job = benchScope.async(start = CoroutineStart.UNDISPATCHED) { mode.run() }
        try {
            vt.clearWrites()
            val alloc0 = threadAllocBytes()
            val cpu0 = if (threadBean.isThreadCpuTimeEnabled) threadBean.currentThreadCpuTime else -1L
            val t0 = System.nanoTime()

            var frames = 0
            var errors = 0
            var chk = 0L

            // 1. Realistic typing burst: 20 characters spaced 48ms apart (3 frames per keystroke @ 60fps = 60 frames)
            val text = "implement bullet fix"
            for (ch in text) {
                vt.sendInput(ch.toString())
                frames++
                repeat(2) {
                    fakeNow += 16L
                    mode.editor.stepInputFeedback(fakeNow)
                    mode.tui.renderNow()
                    frames++
                }
                fakeNow += 16L
            }
            if (mode.editor.getText() != text) errors++

            // 2. 6 single backspaces + 60fps stepping (30 frames)
            repeat(6) {
                vt.sendInput("\u007F")
                frames++
                repeat(4) {
                    fakeNow += 16L
                    mode.editor.stepInputFeedback(fakeNow)
                    mode.tui.renderNow()
                    frames++
                }
            }

            // 3. Ctrl+W word kill + full settle through 24 animation frames
            vt.sendInput("\u0017")
            frames++
            repeat(24) {
                fakeNow += 16L
                mode.editor.stepInputFeedback(fakeNow)
                mode.tui.renderNow()
                frames++
            }
            if (mode.editor.isInputFeedbackActive() || mode.editor.activeInputFeedbackParticles() != 0) {
                errors++
            }
            for (ln in vt.getRenderedLines()) chk = chk * 31L + ln.length

            val t1 = System.nanoTime()
            val cpu1 = if (threadBean.isThreadCpuTimeEnabled) threadBean.currentThreadCpuTime else -1L
            val alloc1 = threadAllocBytes()
            val bytesWritten = vt.writes.sumOf { it.length.toLong() }

            // 4. Idle zero-write verification: 10 additional idle renderNow calls must emit 0 bytes!
            val writesBeforeIdle = vt.writes.size
            repeat(10) {
                fakeNow += 16L
                mode.editor.stepInputFeedback(fakeNow)
                mode.tui.renderNow()
            }
            val idleWrites = vt.writes.size - writesBeforeIdle
            if (idleWrites != 0) errors++

            RunSample(
                wallMs = (t1 - t0) / 1_000_000.0,
                cpuMs = if (cpu0 >= 0 && cpu1 >= 0) (cpu1 - cpu0) / 1_000_000.0 else -1.0,
                allocMB = if (alloc0 >= 0 && alloc1 >= 0) (alloc1 - alloc0) / (1024.0 * 1024.0) else -1.0,
                totalFrames = frames,
                totalBytesWritten = bytesWritten,
                idleExtraWrites = idleWrites,
                errors = errors,
                checksum = chk,
            )
        } finally {
            mode.requestExit(0)
            job.await()
            benchScope.cancel()
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val runs = args.getOrElse(0) { "7" }.toInt().coerceAtLeast(5)
        val prevTheme = InteractiveTheme.current
        try {
            InteractiveTheme.applyTheme(PikThemePalettes.DARK)
            // Warmup both sides
            repeat(2) {
                runOnce(EditorInputFeedbackMode.OFF)
                runOnce(EditorInputFeedbackMode.FULL)
            }
            val offSamples = ArrayList<RunSample>(runs)
            val fullSamples = ArrayList<RunSample>(runs)
            // Strictly alternating OFF / FULL runs
            for (i in 0 until runs) {
                if (i % 2 == 0) {
                    offSamples += runOnce(EditorInputFeedbackMode.OFF)
                    fullSamples += runOnce(EditorInputFeedbackMode.FULL)
                } else {
                    fullSamples += runOnce(EditorInputFeedbackMode.FULL)
                    offSamples += runOnce(EditorInputFeedbackMode.OFF)
                }
            }
            fun summarize(label: String, list: List<RunSample>) {
                val walls = list.map { it.wallMs }.sorted()
                val perFrameMs = walls.map { it / list.first().totalFrames }
                val cpus = list.map { it.cpuMs }.sorted()
                val allocs = list.map { it.allocMB }.sorted()
                val bytes = list.map { it.totalBytesWritten }.sorted()
                val medIdx = list.size / 2
                println(
                    String.format(
                        Locale.US,
                        "FX_BENCH|mode=%s|runs=%d|frames=%d|medianTotalMs=%.3f|rangeTotalMs=%.3f..%.3f|medianPerFrameMs=%.4f|rangePerFrameMs=%.4f..%.4f|medianCpuMs=%.3f|medianAllocMB=%.2f|medianBytesPerFrame=%d|idleWrites=%d|errors=%d",
                        label,
                        list.size,
                        list.first().totalFrames,
                        walls[medIdx],
                        walls.first(),
                        walls.last(),
                        perFrameMs[medIdx],
                        perFrameMs.first(),
                        perFrameMs.last(),
                        cpus[medIdx],
                        allocs[medIdx],
                        bytes[medIdx] / list.first().totalFrames,
                        list.sumOf { it.idleExtraWrites },
                        list.sumOf { it.errors },
                    ),
                )
            }
            summarize("OFF", offSamples)
            summarize("FULL", fullSamples)
        } finally {
            InteractiveTheme.applyTheme(prevTheme)
        }
    }
}
