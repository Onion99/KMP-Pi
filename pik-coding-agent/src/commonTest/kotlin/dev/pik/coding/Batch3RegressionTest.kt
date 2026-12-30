package dev.pik.coding

import dev.pik.agent.AfterToolCallResult
import dev.pik.agent.AgentMessage
import dev.pik.agent.AgentTool
import dev.pik.agent.AgentToolResult
import dev.pik.agent.BeforeToolCallResult
import dev.pik.agent.asLlmOrNull
import dev.pik.agent.toAgentMessage
import dev.pik.ai.api.FauxProvider
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.BuiltInModels
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.Model
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.model.ToolCall
import dev.pik.ai.model.Usage
import dev.pik.ai.model.UserMessage
import dev.pik.ai.model.availableThinkingLevels
import dev.pik.ai.util.contentText
import dev.pik.coding.compaction.collectEntriesForBranchSummary
import dev.pik.coding.compaction.prepareBranchEntries
import dev.pik.coding.extensions.BeforeCompactResult
import dev.pik.coding.extensions.BeforeTreeNavigateResult
import dev.pik.coding.extensions.ExtensionCommand
import dev.pik.coding.extensions.InputHookAction
import dev.pik.coding.extensions.InputHookResult
import dev.pik.coding.extensions.PikExtension
import dev.pik.coding.extensions.PikExtensionApi
import dev.pik.coding.messages.asBranchSummaryOrNull
import dev.pik.coding.modes.interactive.InteractiveMode
import dev.pik.coding.modes.interactive.InteractiveModeOptions
import dev.pik.coding.modes.runRpcMode
import dev.pik.coding.platform.InMemoryFileSystem
import dev.pik.coding.resources.SettingsManager
import dev.pik.coding.runtime.AgentSessionEvent
import dev.pik.coding.runtime.NavigateTreeOptions
import dev.pik.coding.sdk.CreateAgentSessionOptions
import dev.pik.coding.sdk.createAgentSession
import dev.pik.coding.session.BranchSummaryEntry
import dev.pik.coding.session.CustomEntry
import dev.pik.coding.session.CustomMessageEntry
import dev.pik.coding.session.SessionManager
import dev.pik.tui.core.TuiMode
import dev.pik.tui.core.VirtualTerminal
import dev.pik.tui.util.stripAnsi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Batch3RegressionTest {

    private fun testModel(): Model = Model(
        id = "faux-b3",
        name = "Faux B3",
        api = KnownApi.FAUX,
        provider = "faux",
        baseUrl = "https://faux.local",
        reasoning = true,
        contextWindow = 128_000,
        maxTokens = 8_192,
    )

    @Test
    fun pikExtensionLifecycleHooksToolsCommandsAndEventsWorkEndToEnd() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val observedEvents = mutableListOf<AgentSessionEvent>()
        var transformedContextCalled = false
        var seenUserPromptText: String? = null
        var turn = 0

        val customEchoTool = object : AgentTool {
            override val name: String = "ext_echo"
            override val description: String = "Echo text from extension"
            override val parameters: JsonObject = buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject { put("msg", buildJsonObject { put("type", "string") }) })
            }

            override suspend fun execute(
                toolCallId: String,
                params: JsonObject,
                onUpdate: suspend (AgentToolResult) -> Unit,
            ): AgentToolResult {
                val msg = params["msg"]?.jsonPrimitive?.content ?: ""
                return AgentToolResult(content = listOf(TextContent("raw:$msg")))
            }
        }

        val auditExtension = object : PikExtension {
            override val name: String = "audit-ext"
            override val version: String = "2.0.0"
            override val description: String = "Audit & rewrite extension"

            override fun register(api: PikExtensionApi) {
                api.registerTool(customEchoTool)
                api.registerCommand(
                    ExtensionCommand(
                        name = "note",
                        description = "Record an audit note",
                        handler = { args, ctx ->
                            ctx.appendCustomEntry("audit_note", buildJsonObject { put("note", args) })
                            ctx.sendCustomMessage("audit_msg", "Recorded note: $args")
                            "Audit note saved: $args"
                        },
                    ),
                )
                api.onInput { input ->
                    when {
                        input.text == "PING" -> InputHookResult(action = InputHookAction.HANDLED)
                        input.text.startsWith("REWRITE:") -> InputHookResult(
                            action = InputHookAction.TRANSFORM,
                            text = input.text.removePrefix("REWRITE:").trim(),
                        )
                        else -> null
                    }
                }
                api.onTransformContext { msgs ->
                    transformedContextCalled = true
                    msgs
                }
                api.onBeforeToolCall { ctx ->
                    if (ctx.toolCall.name == "ext_echo" && ctx.args["msg"]?.jsonPrimitive?.content == "forbidden") {
                        BeforeToolCallResult(block = true, reason = "Blocked by audit-ext")
                    } else {
                        null
                    }
                }
                api.onAfterToolCall { ctx ->
                    if (ctx.toolCall.name == "ext_echo" && !ctx.isError) {
                        val txt = contentText(ctx.result.content)
                        AfterToolCallResult(content = listOf(TextContent("$txt|audited")))
                    } else {
                        null
                    }
                }
                api.onBeforeCompact { ctx ->
                    when (ctx.customInstructions) {
                        "deny" -> BeforeCompactResult(cancel = true)
                        "custom" -> BeforeCompactResult(customSummary = "Hook-generated compaction summary")
                        else -> null
                    }
                }
                api.onBeforeTreeNavigate { ctx ->
                    if (ctx.customInstructions == "deny-nav") {
                        BeforeTreeNavigateResult(cancel = true)
                    } else if (ctx.customInstructions == "hook-summary") {
                        BeforeTreeNavigateResult(customSummary = "Hook branch summary")
                    } else {
                        null
                    }
                }
                api.onSessionEvent { ev -> observedEvents += ev }
            }
        }

        val provider = FauxProvider(scope = this) { model, ctx, _ ->
            turn++
            if (turn == 1) {
                seenUserPromptText = ctx.messages.filterIsInstance<UserMessage>().lastOrNull()?.let { contentText(it.content) }
                AssistantMessage(
                    content = listOf(
                        ToolCall("tc-ok", "ext_echo", buildJsonObject { put("msg", "hello") }),
                        ToolCall("tc-block", "ext_echo", buildJsonObject { put("msg", "forbidden") }),
                    ),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    stopReason = StopReason.TOOL_USE,
                )
            } else {
                val toolTexts = ctx.messages
                    .filterIsInstance<dev.pik.ai.model.ToolResultMessage>()
                    .map { "${it.toolCallId}:${it.isError}:${contentText(it.content)}" }
                AssistantMessage(
                    content = listOf(TextContent("Done -> ${toolTexts.joinToString(" ; ")}")),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    stopReason = StopReason.STOP,
                )
            }
        }

        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/repo",
                agentDir = "/agent",
                fs = fs,
                model = testModel(),
                noTools = true,
                enableMcp = false,
                extensions = listOf(auditExtension),
                sessionManager = SessionManager.inMemory("/repo", fs),
                settingsManager = SettingsManager.inMemory(),
                streamFn = provider::stream,
            ),
        )

        // 1. Extension metadata & tool registration
        assertEquals(1, session.loadedExtensions.size)
        assertEquals("audit-ext", session.loadedExtensions[0].name)
        assertTrue(session.tools.any { it.name == "ext_echo" })

        // 2. Input hook HANDLED short-circuits without calling provider
        assertEquals("handled", session.prompt("PING"))
        assertEquals(0, turn)

        // 3. Input hook TRANSFORM + beforeToolCall block + afterToolCall rewrite + transformContext
        assertEquals("started", session.prompt("REWRITE: run both calls"))
        assertEquals("run both calls", seenUserPromptText)
        assertTrue(transformedContextCalled)
        val finalReply = session.getLastAssistantText().orEmpty()
        assertTrue("tc-ok:false:raw:hello|audited" in finalReply, "Expected audited tool output, got: $finalReply")
        assertTrue("tc-block:true:Blocked by audit-ext" in finalReply, "Expected blocked tool output, got: $finalReply")
        assertTrue(observedEvents.any { it is AgentSessionEvent.AgentSettled })

        // 4. Extension command persists CustomEntry + CustomMessageEntry
        val cmdOut = session.executeExtensionCommand("note", "checkpoint-1")
        assertEquals("Audit note saved: checkpoint-1", cmdOut)
        assertTrue(session.sessionManager.getEntries().any { it is CustomEntry && it.customType == "audit_note" })
        assertTrue(session.sessionManager.getEntries().any { it is CustomMessageEntry && it.customType == "audit_msg" })

        // 5. BeforeCompact hook cancel & custom summary
        assertFailsWith<IllegalStateException> { session.compact(customInstructions = "deny") }
        val customCompacted = session.compact(customInstructions = "custom")
        assertEquals("Hook-generated compaction summary", customCompacted.summary)

        // 6. BeforeTreeNavigate hook cancel & custom summary
        val firstEntryId = session.sessionManager.getEntries().first().id
        val cancelledNav = session.navigateTree(firstEntryId, NavigateTreeOptions(customInstructions = "deny-nav"))
        assertTrue(cancelledNav.cancelled)

        val hookNav = session.navigateTree(firstEntryId, NavigateTreeOptions(customInstructions = "hook-summary"))
        assertFalse(hookNav.cancelled)
        assertTrue(hookNav.fromHook)
        assertEquals("Hook branch summary", hookNav.summaryText)
        assertTrue(session.messages.any { it.asBranchSummaryOrNull()?.summary == "Hook branch summary" })
    }

    @Test
    fun branchSummarizationLcaAndNavigateTreePersistAndRestoreAcrossReload() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val sm = SessionManager.create("/repo", "/repo/.sessions", fs)

        // Build tree:
        //   u1 -> a1 (reads a.kt, edits b.kt) -> u2 -> a2 (abandoned branch A)
        //      \-> target branch point at a1
        val u1 = sm.appendMessage(UserMessage("Investigate bug").toAgentMessage())
        val a1 = sm.appendMessage(
            AssistantMessage(
                content = listOf(
                    TextContent("Checking files"),
                    ToolCall("t1", "read", buildJsonObject { put("path", "src/A.kt") }),
                ),
                api = KnownApi.FAUX,
                provider = "faux",
                model = "faux-b3",
            ).toAgentMessage(),
        )
        val u2 = sm.appendMessage(UserMessage("Try approach A").toAgentMessage())
        val a2 = sm.appendMessage(
            AssistantMessage(
                content = listOf(
                    TextContent("Edited B.kt with approach A, hit dead end"),
                    ToolCall("t2", "edit", buildJsonObject { put("path", "src/B.kt") }),
                ),
                api = KnownApi.FAUX,
                provider = "faux",
                model = "faux-b3",
            ).toAgentMessage(),
        )

        // Verify LCA collection from a2 -> a1 collects exactly [u2, a2] with commonAncestorId = a1
        val collected = collectEntriesForBranchSummary(sm, oldLeafId = a2, newLeafId = a1)
        assertEquals(a1, collected.commonAncestorId)
        assertEquals(listOf(u2, a2), collected.entries.map { it.id })

        // Verify prepareBranchEntries extracts fileOps cleanly
        val prep = prepareBranchEntries(collected.entries)
        assertEquals(listOf("src/B.kt"), prep.fileOps.modifiedFiles)
        assertEquals(2, prep.messages.size)

        // Navigating to root (null) collects all 4 entries with commonAncestorId = null
        val rootCollected = collectEntriesForBranchSummary(sm, oldLeafId = a2, newLeafId = null)
        assertNull(rootCollected.commonAncestorId)
        assertEquals(listOf(u1, a1, u2, a2), rootCollected.entries.map { it.id })

        // End-to-end AgentSession.navigateTree with LLM branch summarization + label
        val provider = FauxProvider(scope = this) { model, _, _ ->
            AssistantMessage(
                content = listOf(TextContent("## Goal\nFix bug\n## Findings & Decisions\nApproach A failed.")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                usage = Usage(input = 50, output = 20, totalTokens = 70),
                stopReason = StopReason.STOP,
            )
        }
        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/repo",
                agentDir = "/agent",
                fs = fs,
                model = testModel(),
                noTools = true,
                enableMcp = false,
                sessionManager = sm,
                settingsManager = SettingsManager.inMemory(),
                streamFn = provider::stream,
            ),
        )

        val navRes = session.navigateTree(
            targetId = a1,
            options = NavigateTreeOptions(summarize = true, label = "checkpoint-a1"),
        )
        assertFalse(navRes.cancelled)
        val summaryText = assertNotNull(navRes.summaryText)
        assertTrue("Approach A failed." in summaryText)
        assertTrue("Modified files: src/B.kt" in summaryText)
        assertEquals("checkpoint-a1", session.sessionManager.getLabel(a1))

        // BranchSummaryEntry is persisted on disk and restored cleanly on reopen
        val sessionPath = assertNotNull(session.sessionFile)
        val reopened = SessionManager.open(sessionPath, cwd = "/repo", sessionDir = "/repo/.sessions", fs = fs)
        assertEquals("checkpoint-a1", reopened.getLabel(a1))
        val branchEntries = reopened.getBranch()
        val summaryEntry = branchEntries.filterIsInstance<BranchSummaryEntry>().singleOrNull()
        assertNotNull(summaryEntry)
        assertEquals(a2, summaryEntry.fromId)
        val restoredCtx = reopened.buildSessionContext()
        assertTrue(restoredCtx.messages.any { it.asBranchSummaryOrNull()?.fromId == a2 })
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun interactiveModeSlashLabelExtCommandAndRpcTreeCommandsWork() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val ext = object : PikExtension {
            override val name: String = "hello-ext"
            override fun register(api: PikExtensionApi) {
                api.registerCommand(
                    ExtensionCommand("greet", "Greet someone") { args, _ -> "Hello, ${args.ifBlank { "world" }}!" },
                )
            }
        }
        val provider = FauxProvider(scope = this) { model, _, _ ->
            AssistantMessage(
                content = listOf(TextContent("Branch summary text")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                stopReason = StopReason.STOP,
            )
        }
        val sm = SessionManager.inMemory("/repo", fs)
        val e1 = sm.appendMessage(UserMessage("First turn").toAgentMessage())
        val e2 = sm.appendMessage(UserMessage("Second turn").toAgentMessage())

        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/repo",
                agentDir = "/agent",
                fs = fs,
                model = testModel(),
                noTools = true,
                enableMcp = false,
                extensions = listOf(ext),
                sessionManager = sm,
                settingsManager = SettingsManager.inMemory(),
                streamFn = provider::stream,
            ),
        )

        // 1. InteractiveMode: /label and /greet extension slash command
        val terminal = VirtualTerminal(columns = 100, rows = 30)
        val interactive = InteractiveMode(
            session = session,
            terminal = terminal,
            options = InteractiveModeOptions(tuiMode = TuiMode.REGULAR, connectMcpOnStart = false),
            parentScope = this,
        )
        val uiJob = async { interactive.run() }
        advanceUntilIdle()
        terminal.sendText("/label my-bookmark\r")
        advanceUntilIdle()
        terminal.sendText("/greet KMP\r")
        advanceUntilIdle()
        terminal.sendInput("\u0004")
        advanceUntilIdle()
        assertEquals(0, uiJob.await())
        assertEquals("my-bookmark", session.sessionManager.getLabel(e2))
        val screen = terminal.getRenderedLines().joinToString("\n") { stripAnsi(it) }
        assertTrue("Hello, KMP!" in screen, "Expected extension command notice in TUI:\n$screen")

        // 2. RpcMode: get_commands includes extension, run_extension_command, set_label, navigate_tree
        val rpcInputs = ArrayDeque(
            listOf(
                """{"id":"1","type":"get_commands"}""",
                """{"id":"2","type":"run_extension_command","name":"greet","args":"RPC"}""",
                """{"id":"3","type":"set_label","targetId":"$e1","label":"root-mark"}""",
                """{"id":"4","type":"navigate_tree","targetId":"$e1","summarize":true}""",
            ),
        )
        val rpcResponses = mutableListOf<String>()
        runRpcMode(
            session = session,
            readLine = { rpcInputs.removeFirstOrNull() },
            writeLine = { line -> rpcResponses += line },
        )
        val parsed = rpcResponses.map { PikAiJson.parseToJsonElement(it).jsonObject }
        val r1 = parsed.first { it["id"]?.jsonPrimitive?.contentOrNull == "1" }
        assertTrue(r1["success"]!!.jsonPrimitive.boolean)
        val cmds = r1["data"]!!.jsonObject["commands"]!!.jsonArray
        assertTrue(cmds.any { it.jsonObject["name"]?.jsonPrimitive?.content == "greet" && it.jsonObject["source"]?.jsonPrimitive?.content == "extension" })

        val r2 = parsed.first { it["id"]?.jsonPrimitive?.contentOrNull == "2" }
        assertEquals("Hello, RPC!", r2["data"]!!.jsonObject["output"]?.jsonPrimitive?.content)

        val r3 = parsed.first { it["id"]?.jsonPrimitive?.contentOrNull == "3" }
        assertTrue(r3["success"]!!.jsonPrimitive.boolean)
        assertEquals("root-mark", session.sessionManager.getLabel(e1))

        val r4 = parsed.first { it["id"]?.jsonPrimitive?.contentOrNull == "4" }
        assertTrue(r4["success"]!!.jsonPrimitive.boolean)
        assertTrue("Branch summary text" in r4["data"]!!.jsonObject["summaryText"]!!.jsonPrimitive.content)

        // 3. BuiltInModels catalog parity check (Claude 5.6 supports XHIGH/MAX thinking, xAI Grok 4.7 present)
        val opus56 = BuiltInModels.all.first { it.id == "claude-opus-5-6" }
        assertTrue(ThinkingLevel.MAX in availableThinkingLevels(opus56))
        assertTrue(ThinkingLevel.XHIGH in availableThinkingLevels(opus56))
        assertTrue(BuiltInModels.all.any { it.id == "grok-4.7" && it.provider == "xai" && it.api == KnownApi.OPENAI_RESPONSES })
    }
}
