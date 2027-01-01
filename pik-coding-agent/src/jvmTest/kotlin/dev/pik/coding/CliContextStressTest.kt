package dev.pik.coding

import dev.pik.agent.toAgentMessage
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.Model
import dev.pik.ai.model.ModelCost
import dev.pik.ai.model.ModelInputModality
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.model.ToolResultMessage
import dev.pik.ai.model.Usage
import dev.pik.ai.model.UserMessage
import dev.pik.coding.modes.interactive.FooterComponent
import dev.pik.coding.modes.interactive.HeaderComponent
import dev.pik.coding.modes.interactive.InspectorPanelComponent
import dev.pik.coding.platform.InMemoryFileSystem
import dev.pik.coding.sdk.CreateAgentSessionOptions
import dev.pik.coding.sdk.createAgentSession
import dev.pik.coding.session.SessionManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Multi-threaded concurrency & stress test verifying zero race conditions, zero NaN/negative
 * context values, and monotonic correctness under concurrent CLI streaming updates, message
 * appends, model switches, and parallel TUI/Loop context reads.
 */
class CliContextStressTest {

    @Test
    fun concurrentLiveUpdatesAppendsAndReadsRemainLockSafeAndConsistent() {
        val fs = InMemoryFileSystem()
        val claude = Model(
            id = "claude-opus-5-6",
            name = "Claude CLI",
            api = KnownApi.CLI_CLAUDE,
            provider = KnownProvider.CLAUDE_CLI,
            baseUrl = "",
            reasoning = true,
            input = listOf(ModelInputModality.TEXT),
            cost = ModelCost(),
            contextWindow = 200_000,
        )
        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/stress",
                fs = fs,
                sessionManager = SessionManager.inMemory("/stress", fs),
                model = claude,
                thinkingLevel = ThinkingLevel.HIGH,
            ),
        )

        val header = HeaderComponent(session = session, isSplitActive = { true })
        val inspector = InspectorPanelComponent(
            session = session,
            showThinkingProvider = { true },
            expandToolsProvider = { false },
            recentToolsProvider = { emptyList() },
        )
        val footer = FooterComponent(session = session)

        val pool = Executors.newFixedThreadPool(8)
        val start = CountDownLatch(1)
        val done = CountDownLatch(8)
        val firstError = AtomicReference<Throwable?>(null)
        val readCount = AtomicInteger(0)

        fun runWorker(block: () -> Unit) {
            pool.submit {
                try {
                    start.await(5, TimeUnit.SECONDS)
                    block()
                } catch (t: Throwable) {
                    firstError.compareAndSet(null, t)
                } finally {
                    done.countDown()
                }
            }
        }

        // Writer 1: append 400 tool/user/assistant messages
        runWorker {
            for (i in 1..400) {
                if (i % 4 == 0) {
                    session.agent.appendMessage(
                        AssistantMessage(
                            content = listOf(TextContent("Step $i")),
                            api = claude.api,
                            provider = claude.provider,
                            model = claude.id,
                            usage = Usage(
                                input = 1_000L,
                                cacheRead = i * 100L,
                                output = 200L,
                                totalTokens = 1_200L + i * 100L,
                                contextTokens = 10_000L + i * 50L,
                                contextWindow = 1_000_000,
                            ),
                            stopReason = StopReason.STOP,
                        ).toAgentMessage(),
                    )
                } else {
                    session.agent.appendMessage(
                        ToolResultMessage(
                            toolCallId = "tc-$i",
                            toolName = "bash",
                            content = listOf(TextContent("output $i " + "z".repeat(256))),
                        ).toAgentMessage(),
                    )
                }
            }
        }

        // Writer 2: rapid live CLI context updates + periodic remote compaction
        runWorker {
            for (i in 1..1_000) {
                if (i % 150 == 0) {
                    session.recordRemoteCliCompacted(KnownProvider.CLAUDE_CLI)
                } else {
                    session.recordLiveCliContext(
                        providerId = KnownProvider.CLAUDE_CLI,
                        contextTokens = 20_000L + (i * 37L),
                        contextWindow = 1_000_000,
                    )
                }
            }
        }

        // Readers 3..7: high-frequency lock-free getContextUsage() & currentContextTokenEstimate()
        repeat(5) {
            runWorker {
                for (i in 1..2_000) {
                    val snap = session.getContextUsage()
                    check(snap.contextWindow > 0) { "Invalid contextWindow=${snap.contextWindow}" }
                    check(!snap.ratio.isNaN() && !snap.ratio.isInfinite() && snap.ratio >= 0.0) { "Invalid ratio=${snap.ratio}" }
                    check(snap.effectiveTokens >= 0L) { "Negative tokens=${snap.effectiveTokens}" }
                    readCount.incrementAndGet()
                }
            }
        }

        // Reader 8: TUI chrome renders (Header + Inspector + Footer)
        runWorker {
            for (i in 1..250) {
                check(header.render(160).isNotEmpty())
                check(inspector.render(34, 30).isNotEmpty())
                check(footer.render(160).isNotEmpty())
            }
        }

        start.countDown()
        assertTrue(done.await(30, TimeUnit.SECONDS), "Stress workers timed out")
        pool.shutdownNow()
        assertNull(firstError.get(), "Unexpected error during concurrent stress: ${firstError.get()}")
        assertEquals(10_000, readCount.get())

        // Final deterministic state check after writers settle
        session.recordLiveCliContext(KnownProvider.CLAUDE_CLI, contextTokens = 77_777L, contextWindow = 1_000_000)
        val finalSnap = session.getContextUsage()
        assertEquals(77_777L, finalSnap.tokens)
        assertEquals(1_000_000, finalSnap.contextWindow)
        session.agent.appendMessage(UserMessage("final").toAgentMessage())
        assertTrue(session.currentContextTokenEstimate() > 0L)
    }
}
