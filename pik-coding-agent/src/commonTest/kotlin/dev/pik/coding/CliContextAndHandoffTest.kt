package dev.pik.coding

import dev.pik.agent.toAgentMessage
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.Model
import dev.pik.ai.model.ModelCost
import dev.pik.ai.model.ModelInputModality
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.SystemMessage
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.model.ToolCall
import dev.pik.ai.model.ToolResultMessage
import dev.pik.ai.model.Usage
import dev.pik.ai.model.UserMessage
import dev.pik.cli.session.CliHandoffBuilder
import dev.pik.cli.session.CliSessionBinding
import dev.pik.cli.session.CliSyncPlan
import dev.pik.cli.session.planCliSessionSync
import dev.pik.coding.compaction.ContextEstimateSource
import dev.pik.coding.compaction.calculateContextTokens
import dev.pik.coding.compaction.estimateContextUsage
import dev.pik.coding.compaction.estimateMessageTokens
import dev.pik.coding.modes.interactive.FooterComponent
import dev.pik.coding.modes.interactive.HeaderComponent
import dev.pik.coding.modes.interactive.InspectorPanelComponent
import dev.pik.coding.modes.interactive.InteractiveTheme
import dev.pik.coding.modes.interactive.PikThemePalettes
import dev.pik.coding.platform.InMemoryFileSystem
import dev.pik.coding.runtime.SessionManagerCliBindingStore
import dev.pik.coding.sdk.CreateAgentSessionOptions
import dev.pik.coding.sdk.createAgentSession
import dev.pik.coding.session.ContextEditReplacement
import dev.pik.coding.session.SessionManager
import dev.pik.tui.util.stripAnsi
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * End-to-end tests for Axis 1 (O(1) incremental ContextUsage tracker + TUI chrome),
 * Axis 2 (post-compaction invalidation, cross-backend handoff capping, CJK fallback accuracy,
 * live CLI context & runtime contextWindow), and Axis 3 (backward bounded lazy handoff decoding).
 */
class CliContextAndHandoffTest {

    private fun claudeCliModel(ctx: Int = 200_000) = Model(
        id = "default",
        name = "Claude CLI",
        api = KnownApi.CLI_CLAUDE,
        provider = KnownProvider.CLAUDE_CLI,
        baseUrl = "",
        reasoning = true,
        input = listOf(ModelInputModality.TEXT, ModelInputModality.IMAGE),
        cost = ModelCost(),
        contextWindow = ctx,
        maxTokens = 64_000,
    )

    private fun codexCliModel(ctx: Int = 272_000) = Model(
        id = "default",
        name = "Codex CLI",
        api = KnownApi.CLI_CODEX,
        provider = KnownProvider.CODEX_CLI,
        baseUrl = "",
        reasoning = true,
        input = listOf(ModelInputModality.TEXT, ModelInputModality.IMAGE),
        cost = ModelCost(),
        contextWindow = ctx,
        maxTokens = 128_000,
    )

    @Test
    fun incrementalTrackerMatchesFullEstimateBitForBitAcrossAppendsErrorsAndAnchors() {
        val fs = InMemoryFileSystem()
        val model = claudeCliModel(200_000)
        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/repo",
                fs = fs,
                sessionManager = SessionManager.inMemory("/repo", fs),
                model = model,
                thinkingLevel = ThinkingLevel.HIGH,
            ),
        )

        fun assertMatchesFull(stepLabel: String) {
            val inc = session.getContextUsage()
            val full = estimateContextUsage(
                messages = session.messages,
                contextWindow = model.contextWindow,
                minValidUsageIndex = 0,
                activeProvider = model.provider,
                isCliBackend = true,
                cliHandoffMaxChars = session.settingsManager.getCliBackendsSettings().handoffMaxChars,
            )
            assertEquals(full, inc, "Incremental tracker diverged from full scan at $stepLabel")
        }

        assertMatchesFull("initial")

        // Appends without usage -> pure estimated (excluding local system prompt)
        for (i in 1..10) {
            session.agent.appendMessage(UserMessage("Prompt #$i with 中文测试 content").toAgentMessage())
            assertMatchesFull("user-$i")
            session.agent.appendMessage(
                AssistantMessage(
                    content = listOf(
                        TextContent("Calling tool $i"),
                        ToolCall("tc-$i", "read", buildJsonObject { put("path", "src/File$i.kt") }),
                    ),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    usage = Usage.empty(),
                    stopReason = StopReason.TOOL_USE,
                ).toAgentMessage(),
            )
            assertMatchesFull("toolCall-$i")
            session.agent.appendMessage(
                ToolResultMessage(
                    toolCallId = "tc-$i",
                    toolName = "read",
                    content = listOf(TextContent("Result body $i " + "x".repeat(400))),
                ).toAgentMessage(),
            )
            assertMatchesFull("toolResult-$i")
        }

        // Error assistant message must NOT become anchor
        session.agent.appendMessage(
            AssistantMessage(
                content = listOf(TextContent("err")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(input = 999_999L, totalTokens = 999_999L),
                stopReason = StopReason.ERROR,
                errorMessage = "boom",
            ).toAgentMessage(),
        )
        assertMatchesFull("error-assistant")

        // Valid final assistant message with decoupled contextTokens (52k) vs cumulative totalTokens (1M) + 1M window
        session.agent.appendMessage(
            AssistantMessage(
                content = listOf(TextContent("Done")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(
                    input = 10_000L,
                    output = 5_000L,
                    cacheRead = 985_000L,
                    totalTokens = 1_000_000L,
                    contextTokens = 52_000L,
                    contextWindow = 1_000_000,
                ),
                stopReason = StopReason.STOP,
            ).toAgentMessage(),
        )
        assertMatchesFull("anchored-stop")
        val anchored = session.getContextUsage()
        assertEquals(52_000L, anchored.tokens)
        assertEquals(1_000_000, anchored.contextWindow)
        assertEquals(ContextEstimateSource.EXACT, anchored.source)
        assertEquals(5, anchored.percentInt)

        // Trailing message after anchor -> HYBRID
        session.agent.appendMessage(UserMessage("Follow-up question").toAgentMessage())
        assertMatchesFull("trailing-followup")
        assertEquals(ContextEstimateSource.HYBRID, session.getContextUsage().source)
        assertTrue(session.getContextUsage().effectiveTokens > 52_000L)
    }

    @Test
    fun liveCliContextRuntimeWindowRemoteCompactionAndTuiChromeReflectAuthoritativeState() {
        val prevTheme = InteractiveTheme.current
        InteractiveTheme.applyTheme(PikThemePalettes.GRIS_MONOLITH)
        try {
            val fs = InMemoryFileSystem()
            val model = claudeCliModel(200_000)
            val session = createAgentSession(
                CreateAgentSessionOptions(
                    cwd = "/repo",
                    fs = fs,
                    sessionManager = SessionManager.inMemory("/repo", fs),
                    model = model,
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

            // Live mid-turn update with 60k tokens in a 1M runtime window (6% / 1000k)
            session.recordLiveCliContext(KnownProvider.CLAUDE_CLI, contextTokens = 60_000L, contextWindow = 1_000_000)
            val liveSnap = session.getContextUsage()
            assertEquals(60_000L, liveSnap.tokens)
            assertEquals(1_000_000, liveSnap.contextWindow)
            assertEquals(ContextEstimateSource.EXACT, liveSnap.source)
            assertEquals(6, liveSnap.percentInt)

            val hText = stripAnsi(header.render(160).joinToString("\n"))
            val iText = stripAnsi(inspector.render(34, 30).joinToString("\n"))
            val fText = stripAnsi(footer.render(160).joinToString("\n"))
            assertTrue("6%" in hText && "1000k" in hText, "Header should show 6% / 1000k, got:\n$hText")
            assertTrue("6%" in iText && "1000k" in iText, "Inspector should show 6% / 1000k, got:\n$iText")
            assertTrue("6%/1000k" in fText, "Footer should show 6%/1000k, got:\n$fText")

            // Mid-turn remote compaction -> UNKNOWN (?% / —)
            session.recordRemoteCliCompacted(KnownProvider.CLAUDE_CLI)
            val compSnap = session.getContextUsage()
            assertNull(compSnap.tokens)
            assertEquals(ContextEstimateSource.UNKNOWN, compSnap.source)
            val hComp = stripAnsi(header.render(160).joinToString("\n"))
            val fComp = stripAnsi(footer.render(160).joinToString("\n"))
            assertTrue("?%" in hComp, "Header should display ?% after remote compaction, got:\n$hComp")
            assertTrue("?%/1000k" in fComp, "Footer should display ?%/1000k after remote compaction, got:\n$fComp")

            // Cross-backend switch from claude-cli (with 180k history) to codex-cli -> must NOT trust 180k!
            session.agent.appendMessage(
                AssistantMessage(
                    content = listOf(TextContent("Big Claude reply " + "a".repeat(40_000))),
                    api = KnownApi.CLI_CLAUDE,
                    provider = KnownProvider.CLAUDE_CLI,
                    model = "claude-opus-5-6",
                    usage = Usage(input = 180_000L, totalTokens = 180_000L, contextTokens = 180_000L),
                    stopReason = StopReason.STOP,
                ).toAgentMessage(),
            )
            assertEquals(180_000L, session.getContextUsage().tokens)

            session.setModel(codexCliModel(272_000), persist = false)
            val afterSwitch = session.getContextUsage()
            assertEquals(ContextEstimateSource.ESTIMATED, afterSwitch.source)
            assertEquals(272_000, afterSwitch.contextWindow)
            // Bounded by handoffMaxChars (default 24,000 chars -> <= 6,000 tokens), NOT 180,000!
            assertTrue(
                afterSwitch.effectiveTokens <= 6_000L,
                "Cross-backend switch to Codex CLI must bound ColdStart estimate by handoff budget, got ${afterSwitch.effectiveTokens}",
            )
        } finally {
            InteractiveTheme.applyTheme(prevTheme)
        }
    }

    @Test
    fun cliAndLocalCompactionNeverLeakStalePreCompactionUsage() = runTest {
        val fs = InMemoryFileSystem()
        val sm = SessionManager.inMemory("/repo", fs)
        val model = claudeCliModel(200_000)

        // Seed history with a large 185k pre-compaction assistant message
        val uId = sm.appendMessage(UserMessage("Long debugging session").toAgentMessage())
        sm.appendMessage(
            AssistantMessage(
                content = listOf(TextContent("Summary of work so far.")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(input = 185_000L, totalTokens = 185_000L, contextTokens = 185_000L),
                stopReason = StopReason.STOP,
            ).toAgentMessage(),
        )
        // Compact keeping the pre-compaction assistant message in kept entries (like local /compact)
        sm.appendCompaction(summary = "Compacted session state.", firstKeptEntryId = uId, tokensBefore = 185_000L)

        // Reopen into a new AgentSession -> restored minValidUsageMessageIndex must ignore pre-compaction 185k usage!
        val restoredSession = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/repo",
                fs = fs,
                sessionManager = sm,
                model = model,
                thinkingLevel = ThinkingLevel.OFF,
            ),
        )
        val ctx = restoredSession.getContextUsage()
        assertEquals(ContextEstimateSource.ESTIMATED, ctx.source)
        assertTrue(
            ctx.effectiveTokens < 1_000L,
            "Post-compaction context estimate must ignore kept pre-compaction 185k usage, got ${ctx.effectiveTokens}",
        )

        // Manual CLI `/compact` on an active session transitions cleanly to UNKNOWN (not 185k)
        restoredSession.agent.appendMessage(
            AssistantMessage(
                content = listOf(TextContent("Fresh post-compaction answer.")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(input = 160_000L, totalTokens = 160_000L, contextTokens = 160_000L),
                stopReason = StopReason.STOP,
            ).toAgentMessage(),
        )
        assertEquals(160_000L, restoredSession.getContextUsage().tokens)
        restoredSession.compact()
        val afterCliCompact = restoredSession.getContextUsage()
        assertEquals(ContextEstimateSource.UNKNOWN, afterCliCompact.source)
        assertNull(afterCliCompact.tokens)
    }

    @Test
    fun cjkAwareFallbackEstimationFixes6xUnderestimateWhilePreservingAsciiFormula() {
        val asciiMsg = UserMessage("a".repeat(1_000)).toAgentMessage()
        assertEquals(250L, estimateMessageTokens(asciiMsg), "ASCII estimation must stay exact 4 chars/token")

        val chineseMsg = UserMessage("测试".repeat(500)).toAgentMessage() // 1,000 CJK characters
        val chineseEst = estimateMessageTokens(chineseMsg)
        assertEquals(1_500L, chineseEst, "1,000 Chinese chars should estimate ~1,500 tokens (1.5 tok/char), not 250")

        // calculateContextTokens prefers explicit contextTokens over cumulative totalTokens
        val decoupled = Usage(input = 10_000L, cacheRead = 900_000L, output = 5_000L, totalTokens = 915_000L, contextTokens = 48_000L)
        assertEquals(48_000L, calculateContextTokens(decoupled))
    }

    @Test
    fun lazyBoundedHandoffMatchesFullBuildSessionContextCharacterForCharacterAcrossAllEdgeCases() {
        val fs = InMemoryFileSystem()
        val path = "/sessions/handoff-eq.jsonl"
        val sm = SessionManager.open(path, "/repo", fs = fs)

        // 1. Mix of system messages, empty user messages, large tool outputs, branch summary, custom message, compaction, context_edit
        sm.appendMessage(SystemMessage("Local system prompt ignored by handoff").toAgentMessage())
        val e1 = sm.appendMessage(UserMessage("First prompt before compaction").toAgentMessage())
        sm.appendMessage(
            AssistantMessage(
                content = listOf(TextContent("Old reply " + "x".repeat(5_000))),
                api = KnownApi.CLI_CODEX,
                provider = KnownProvider.CODEX_CLI,
                model = "gpt-6-luna",
                stopReason = StopReason.STOP,
            ).toAgentMessage(),
        )
        val keptId = sm.appendMessage(UserMessage("Kept pre-compaction message").toAgentMessage())
        sm.appendCompaction(summary = "Compaction summary preserving key facts.", firstKeptEntryId = keptId, tokensBefore = 50_000L)
        sm.appendBranchSummary(fromId = e1, summary = "Abandoned branch summary.")
        sm.appendCustomMessageEntry(customType = "note", content = listOf(TextContent("Custom note text")))

        val editTargetDelete = sm.appendMessage(UserMessage("Message to be omitted by context_edit").toAgentMessage())
        val editTargetReplace = sm.appendMessage(UserMessage("Original text to be replaced").toAgentMessage())
        sm.appendContextEdit(targetId = editTargetDelete, replacement = null)
        sm.appendContextEdit(
            targetId = editTargetReplace,
            replacement = ContextEditReplacement(listOf(TextContent("Replaced context text"))),
        )

        // Add 250 more entries so total exceeds 24 KB handoff budget by ~15x
        for (i in 0 until 125) {
            sm.appendMessage(UserMessage(if (i % 25 == 0) "" else "User step #$i " + "u".repeat(200)).toAgentMessage())
            sm.appendMessage(
                ToolResultMessage(
                    toolCallId = "tc-$i",
                    toolName = "bash",
                    content = listOf(TextContent("line1\nline2\n" + "out_$i ".repeat(300))),
                ).toAgentMessage(),
            )
        }
        val bindStore = SessionManagerCliBindingStore { sm }
        bindStore.appendBinding(
            CliSessionBinding(
                providerId = KnownProvider.CODEX_CLI,
                protocol = "codex-app-server",
                remoteSessionId = "th-1",
                syncedLeafEntryId = sm.getLeafId()!!,
                cwd = "/repo",
                modelId = "gpt-6-luna",
            ),
        )
        sm.flush()

        for (budget in listOf(2_000, 8_000, 24_000, 200_000)) {
            val lazySm = SessionManager.open(path, "/repo", fs = fs)
            val fullSm = SessionManager.open(path, "/repo", fs = fs)

            val (lazyMsgs, omitted) = lazySm.buildRecentHandoffMessages(maxChars = budget)
            val lazyPrefix = CliHandoffBuilder.buildHandoffPrefix(lazyMsgs, maxChars = budget, priorOmittedCount = omitted)

            val fullPrefix = CliHandoffBuilder.buildHandoffPrefix(fullSm.buildSessionContext().messages, maxChars = budget)

            assertEquals(
                fullPrefix,
                lazyPrefix,
                "Lazy bounded handoff diverged from full buildSessionContext() at maxChars=$budget (omitted=$omitted, lazySize=${lazyMsgs.size})",
            )
            assertNotNull(lazyPrefix)
            if (budget <= 24_000) {
                assertTrue(omitted > 100, "Expected lazy path to omit >100 old entries without decoding, got omitted=$omitted")
                assertTrue(lazyMsgs.size < 40, "Expected lazy path to decode only tail messages, got ${lazyMsgs.size}")
            }
        }

        // Verify planCliSessionSync Path C ColdStart produces exact same handoff as full context
        val syncLazySm = SessionManager.open(path, "/repo", fs = fs)
        val syncStore = SessionManagerCliBindingStore { syncLazySm }
        val plan = planCliSessionSync(
            providerId = KnownProvider.CLAUDE_CLI,
            cwd = "/repo",
            store = syncStore,
            capabilities = dev.pik.agent.RuntimeCapabilities(executesToolsExternally = true, supportsSessionResume = true),
            maxHandoffChars = 24_000,
        ) as CliSyncPlan.ColdStart
        val fromPlan = CliHandoffBuilder.buildHandoffPrefix(plan.handoffMessages, maxChars = 24_000, priorOmittedCount = plan.omittedPriorMessages)
        val fromFull = CliHandoffBuilder.buildHandoffPrefix(SessionManager.open(path, "/repo", fs = fs).buildSessionContext().messages, maxChars = 24_000)
        assertEquals(fromFull, fromPlan)
    }
}
