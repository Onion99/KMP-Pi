package dev.pik.coding

import dev.pik.agent.Agent
import dev.pik.agent.AgentOptions
import dev.pik.agent.asAssistantOrNull
import dev.pik.agent.asLlmOrNull
import dev.pik.agent.toAgentMessage
import dev.pik.ai.api.FauxProvider
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.BuiltInModels
import dev.pik.ai.model.ModelRegistry
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ToolResultMessage
import dev.pik.ai.model.Usage
import dev.pik.ai.model.UserMessage
import dev.pik.coding.modes.PrintModeOptions
import dev.pik.coding.modes.PrintOutputMode
import dev.pik.coding.modes.interactive.InteractiveTheme
import dev.pik.coding.modes.interactive.ToolBoxState
import dev.pik.coding.modes.interactive.ToolRenderers
import dev.pik.coding.modes.runPrintMode
import dev.pik.coding.modes.runRpcMode
import dev.pik.coding.platform.FileSystem
import dev.pik.coding.platform.InMemoryFileSystem
import dev.pik.coding.platform.ProcessExecutor
import dev.pik.coding.platform.ProcessResult
import dev.pik.coding.platform.ShellKind
import dev.pik.coding.resources.LoadedResources
import dev.pik.coding.resources.SettingsManager
import dev.pik.coding.runtime.AgentSession
import dev.pik.coding.runtime.AgentSessionEvent
import dev.pik.coding.session.SessionManager
import dev.pik.coding.session.exportSessionToHtml
import dev.pik.coding.tools.DEFAULT_MAX_BYTES
import dev.pik.coding.tools.GrepTool
import dev.pik.coding.tools.ReadTool
import dev.pik.coding.tools.globToRegex
import dev.pik.tui.util.stripAnsi
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.TimeSource

class Batch1RegressionTest {

    @Test
    fun readToolBoundsSingleLineMemoryAndSkipsOffsetInRawBytes() = runTest {
        val fs = InMemoryFileSystem("/repo")
        // 1. Single huge line (>50KB) must report firstLineExceedsLimit without OOM
        val hugeSingleLine = "x".repeat(DEFAULT_MAX_BYTES + 8192)
        fs.writeText("/repo/minified.js", hugeSingleLine)
        val readTool = ReadTool("/repo", fs)

        val hugeRes = readTool.execute("r1", buildJsonObject { put("path", "minified.js") }) {}
        val hugeText = (hugeRes.content.first() as TextContent).text
        assertTrue("exceeds" in hugeText, "Expected single-line limit message, got: $hugeText")

        // 2. Deep offset & exact EOF check on CRLF/LF mixed file
        val content = (1..200).joinToString("\r\n") { "line-$it" }
        fs.writeText("/repo/deep.txt", content)
        val pageRes = readTool.execute(
            "r2",
            buildJsonObject {
                put("path", "deep.txt")
                put("offset", 195)
                put("limit", 10)
            },
        ) {}
        val pageText = (pageRes.content.first() as TextContent).text
        assertEquals("line-195\nline-196\nline-197\nline-198\nline-199\nline-200", pageText)

        assertFailsWith<IllegalArgumentException> {
            readTool.execute(
                "r3",
                buildJsonObject {
                    put("path", "deep.txt")
                    put("offset", 201)
                },
            ) {}
        }
    }

    @Test
    fun grepToolMatchesDollarOnCrlfSupportsBraceCharClassGlobsAndDoesNotLeakBeforeContext() = runTest {
        val fs = InMemoryFileSystem("/repo")
        fs.writeText("/repo/win.kt", "alpha\r\nbeta_target\r\ngamma\r\ndelta\r\nepsilon_target\r\nzeta\r\n")
        fs.writeText("/repo/other.java", "beta_target\n")
        fs.writeText("/repo/ignored.txt", "beta_target\n")

        val grep = GrepTool("/repo", fs)

        // 1. `$` regex anchor must match on CRLF file
        val crlfRes = grep.execute(
            "g1",
            buildJsonObject {
                put("pattern", "target$")
                put("glob", "*.{kt,java}")
            },
        ) {}
        val crlfText = (crlfRes.content.first() as TextContent).text
        assertTrue("win.kt:2: beta_target" in crlfText, "Expected CRLF `$` match in win.kt: $crlfText")
        assertTrue("other.java:1: beta_target" in crlfText, "Expected brace glob match in other.java: $crlfText")
        assertFalse("ignored.txt" in crlfText, "Brace glob must exclude .txt: $crlfText")

        // 2. Character class glob `[ab]`
        assertTrue(globToRegex("file_[ab].kt").matches("file_a.kt"))
        assertFalse(globToRegex("file_[ab].kt").matches("file_c.kt"))
        assertTrue(globToRegex("file_[!a].kt").matches("file_b.kt"))

        // 3. Context limit must NOT leak `before`-context of dropped (limit+1)-th match
        val ctxRes = grep.execute(
            "g2",
            buildJsonObject {
                put("pattern", "target")
                put("path", "win.kt")
                put("context", 1)
                put("limit", 1)
            },
        ) {}
        val ctxText = (ctxRes.content.first() as TextContent).text
        assertTrue("win.kt-1- alpha" in ctxText, "Expected before-context of match 1: $ctxText")
        assertTrue("win.kt:2: beta_target" in ctxText, "Expected match 1: $ctxText")
        assertTrue("win.kt-3- gamma" in ctxText, "Expected after-context of match 1: $ctxText")
        assertFalse("delta" in ctxText, "Must NOT leak before-context of dropped match 2: $ctxText")
        assertFalse("epsilon_target" in ctxText, "Must NOT include dropped match 2: $ctxText")
    }

    @Test
    fun sessionManagerLegacyV1MigrationPersistsValidParentChainOnFirstAppend() {
        val fs = InMemoryFileSystem("/repo")
        val legacyPath = "/repo/sessions/legacy.jsonl"
        // Legacy v1 file without `id` / `parentId`
        fs.writeText(
            legacyPath,
            """
            {"type":"session","version":1,"id":"legacy-1","timestamp":"2026-01-01T00:00:00Z","cwd":"/repo"}
            {"type":"message","timestamp":"2026-01-01T00:00:01Z","message":{"role":"user","content":[{"type":"text","text":"old question"}],"timestamp":1000}}
            {"type":"message","timestamp":"2026-01-01T00:00:02Z","message":{"role":"assistant","content":[{"type":"text","text":"old answer"}],"api":"faux","provider":"faux","model":"m","usage":{"input":1,"output":1,"totalTokens":2},"stopReason":"stop","timestamp":2000}}
            """.trimIndent() + "\n",
        )

        val sm = SessionManager.open(path = legacyPath, sessionDir = "/repo/sessions", fs = fs)
        sm.appendMessage(UserMessage("new follow-up", timestamp = 3000L).toAgentMessage())

        // Reload from disk without calling flush(): all 3 messages must remain connected in one branch!
        val reloaded = SessionManager.open(path = legacyPath, sessionDir = "/repo/sessions", fs = fs)
        val ctx = reloaded.buildSessionContext()
        assertEquals(3, ctx.messages.size, "Legacy v1 entries must remain linked to newly appended v3 entry on reload")
        assertEquals("old question", (ctx.messages[0].asLlmOrNull() as UserMessage).content.filterIsInstance<TextContent>().first().text)
        assertEquals("new follow-up", (ctx.messages[2].asLlmOrNull() as UserMessage).content.filterIsInstance<TextContent>().first().text)
    }

    @Test
    fun agentSessionHandlesSilentStopOverflowWithoutCrashingAndUsesSpillForExecuteBash() = runTest {
        val fs = InMemoryFileSystem("/repo")
        var callCount = 0
        val smallModel = BuiltInModels.all.first().copy(id = "small-ctx", contextWindow = 1000)

        val provider = FauxProvider(scope = this) { model, _, _ ->
            callCount++
            if (callCount == 1) {
                // Silent overflow: StopReason.STOP with input > contextWindow
                AssistantMessage(
                    content = listOf(TextContent("Completed answer despite high input")),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    usage = Usage(input = 1500, output = 20, totalTokens = 1520),
                    stopReason = StopReason.STOP,
                )
            } else {
                // Compaction summary response
                AssistantMessage(
                    content = listOf(TextContent("## Summary\nCompacted context")),
                    api = model.api,
                    provider = model.provider,
                    model = model.id,
                    usage = Usage(input = 100, output = 30, totalTokens = 130),
                    stopReason = StopReason.STOP,
                )
            }
        }

        var usedSpill = false
        val spyExec = object : ProcessExecutor {
            override suspend fun execute(
                command: String,
                cwd: String,
                timeoutMs: Long?,
                onOutputChunk: suspend (String) -> Unit,
            ): ProcessResult = error("AgentSession.executeBash must use executeWithSpill")

            override suspend fun executeWithSpill(
                command: String,
                cwd: String,
                timeoutMs: Long?,
                maxTailBytes: Int,
                createSpillFile: (() -> String)?,
                shell: ShellKind,
                onOutputChunk: suspend (String) -> Unit,
            ): ProcessResult {
                usedSpill = true
                val spillPath = createSpillFile!!.invoke()
                fs.writeText(spillPath, "full spilled output")
                return ProcessResult(
                    output = "tail output",
                    exitCode = 0,
                    truncated = true,
                    totalBytes = 100_000L,
                    totalLines = 5_000,
                    fullOutputPath = spillPath,
                )
            }
        }

        val session = AgentSession(
            agent = Agent(
                AgentOptions(
                    initialState = dev.pik.agent.AgentInitialState(model = smallModel),
                    streamFn = provider::stream,
                ),
            ),
            sessionManager = SessionManager.inMemory("/repo", fs),
            settingsManager = SettingsManager.inMemory(),
            modelRegistry = ModelRegistry(listOf(smallModel)),
            resources = LoadedResources(),
            cwd = "/repo",
            agentDir = "/repo/.pik",
            fs = fs,
            processExecutor = spyExec,
            streamFn = provider::stream,
        )

        val events = mutableListOf<AgentSessionEvent>()
        session.subscribe { events += it }

        // Must NOT throw IllegalStateException("Cannot continue from message role: assistant")
        session.prompt("Tell me something")
        assertTrue(
            events.any { it is AgentSessionEvent.CompactionStart && it.reason == "overflow" },
            "Expected overflow compaction after silent STOP overflow",
        )
        assertEquals(2, callCount, "Expected 1 turn + 1 compaction summary (no retry continueRun on STOP)")

        val bashRes = session.executeBash("echo big")
        assertTrue(usedSpill, "AgentSession.executeBash must call executeWithSpill")
        assertTrue(bashRes.truncated, "Returned ProcessResult must reflect truncation")
        assertNotNull(bashRes.fullOutputPath, "Returned ProcessResult must preserve spill path")

        session.dispose()
    }

    @Test
    fun htmlExportClosesCardHeaderDivOnErrorToolResult() {
        val fs = InMemoryFileSystem("/repo")
        val sm = SessionManager.inMemory("/repo", fs)
        sm.appendMessage(UserMessage("run it").toAgentMessage())
        sm.appendMessage(
            ToolResultMessage(
                toolCallId = "tc1",
                toolName = "bash",
                content = listOf(TextContent("boom")),
                isError = true,
            ).toAgentMessage(),
        )
        val html = exportSessionToHtml(sm)
        assertTrue(
            "<span class=\"badge-err\">ERROR</span></div>" in html,
            "Error tool result card-header must close its <div> tag",
        )
    }

    @Test
    fun rpcModeEmitsPromptErrorInsteadOfSwallowingAndPrintJsonModeExitsNonZeroOnError() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val model = BuiltInModels.all.first()

        // 1. PrintMode JSON exits 1 on StopReason.ERROR
        val errProvider = FauxProvider(scope = this) { m, _, _ ->
            AssistantMessage(
                content = listOf(TextContent("")),
                api = m.api,
                provider = m.provider,
                model = m.id,
                usage = Usage.empty(),
                stopReason = StopReason.ERROR,
                errorMessage = "upstream failed",
            )
        }
        val noopExec = object : ProcessExecutor {
            override suspend fun execute(
                command: String,
                cwd: String,
                timeoutMs: Long?,
                onOutputChunk: suspend (String) -> Unit,
            ): ProcessResult = ProcessResult("", 0)
        }
        val jsonSession = AgentSession(
            agent = Agent(
                AgentOptions(
                    initialState = dev.pik.agent.AgentInitialState(model = model),
                    streamFn = errProvider::stream,
                ),
            ),
            sessionManager = SessionManager.inMemory("/repo", fs),
            settingsManager = SettingsManager.inMemory(),
            modelRegistry = ModelRegistry(listOf(model)),
            resources = LoadedResources(),
            cwd = "/repo",
            agentDir = "/repo/.pik",
            fs = fs,
            processExecutor = noopExec,
            streamFn = errProvider::stream,
        )
        val jsonOut = mutableListOf<String>()
        val exitCode = runPrintMode(
            session = jsonSession,
            options = PrintModeOptions(mode = PrintOutputMode.JSON, initialMessage = "fail"),
            writeStdout = { jsonOut += it },
            writeStderr = {},
        )
        assertEquals(1, exitCode, "JSON print mode must return exit code 1 when stopReason is ERROR")
        jsonSession.dispose()

        // 2. RpcMode emits `prompt_error` when prompt throws
        val throwingSession = AgentSession(
            agent = Agent(
                AgentOptions(
                    initialState = dev.pik.agent.AgentInitialState(model = model),
                    streamFn = errProvider::stream,
                ),
            ),
            sessionManager = SessionManager.inMemory("/repo", fs),
            settingsManager = SettingsManager.inMemory(),
            modelRegistry = ModelRegistry(listOf(model)),
            resources = LoadedResources(),
            cwd = "/repo",
            agentDir = "/repo/.pik",
            fs = fs,
            processExecutor = noopExec,
            streamFn = errProvider::stream,
        )
        // Force prompt() to throw before agent loop by supplying an unknown streamingBehavior while streaming,
        // or by throwing inside a session listener during prompt processing.
        throwingSession.subscribe { ev ->
            if (ev is AgentSessionEvent.AgentSettled) {
                throw IllegalStateException("rpc listener boom")
            }
        }
        val lines = ArrayDeque(listOf("""{"id":"p1","type":"prompt","message":"hi"}"""))
        val emitted = mutableListOf<JsonObject>()
        runRpcMode(
            session = throwingSession,
            readLine = { lines.removeFirstOrNull() },
            writeLine = { raw -> emitted += PikAiJson.parseToJsonElement(raw).jsonObject },
        )
        assertTrue(
            emitted.any {
                it["type"]?.jsonPrimitive?.contentOrNull == "prompt_error" &&
                    it["id"]?.jsonPrimitive?.contentOrNull == "p1" &&
                    "rpc listener boom" in it["error"]?.jsonPrimitive?.contentOrNull.orEmpty()
            },
            "RpcMode must emit prompt_error event instead of silently swallowing exceptions; got: $emitted",
        )
        throwingSession.dispose()
    }

    @Test
    fun toolRenderersEarlyStopOnHugeDiffAndBoundCompactArgs() {
        val diffBuilder = StringBuilder(200_000)
        diffBuilder.appendLine("--- a/Huge.kt")
        diffBuilder.appendLine("+++ b/Huge.kt")
        diffBuilder.appendLine("@@ -1,1000 +1,1000 @@")
        repeat(1000) { i ->
            diffBuilder.appendLine("-val item_$i = computeAlphaBetaGammaDelta(oldArg_$i, sharedContextValue, 42)")
        }
        repeat(1000) { i ->
            diffBuilder.appendLine("+val item_$i = computeAlphaBetaGammaDelta(newArg_$i, sharedContextValue, 42)")
        }
        val hugeDiff = diffBuilder.toString().trimEnd()

        val t0 = TimeSource.Monotonic.markNow()
        val collapsed = ToolRenderers.renderInlineColoredDiff(hugeDiff, maxLines = 18)
        val elapsedMs = t0.elapsedNow().inWholeMilliseconds
        assertTrue(elapsedMs < 500, "Collapsed 2000-line word-diff should early-stop rapidly (took ${elapsedMs}ms)")

        val plain = stripAnsi(collapsed)
        val outLines = plain.split('\n')
        assertEquals(19, outLines.size, "Expected 18 visible diff lines + 1 summary line")
        assertTrue("(+1985 more diff lines" in outLines.last(), "Expected exact remaining count (+1985), got: ${outLines.last()}")

        // Prefix/suffix-trimmed highlightWordDiffPair preserves exact text and highlights changed token
        val (mLine, pLine) = ToolRenderers.highlightWordDiffPair(
            "val x = compute(oldName, 1, 2, 3)",
            "val x = compute(newName, 1, 2, 3)",
        )
        assertEquals("-val x = compute(oldName, 1, 2, 3)", stripAnsi(mLine))
        assertEquals("+val x = compute(newName, 1, 2, 3)", stripAnsi(pLine))
        assertTrue("\u001B[" in mLine && "\u001B[" in pLine)

        // compactArgs on huge 500KB payload must stay fast & bounded
        val hugeArgs = buildJsonObject {
            put("path", "big.txt")
            put("content", "A".repeat(500_000))
        }
        val t1 = TimeSource.Monotonic.markNow()
        val header = stripAnsi(ToolRenderers.renderHeader("custom_huge_tool", hugeArgs, ToolBoxState.SUCCESS, null))
        assertTrue(t1.elapsedNow().inWholeMilliseconds < 200, "compactArgs must not serialize 500KB payload")
        assertTrue(header.length < 160, "Header should stay compact: ${header.length}")

        // Shell tail collapse without splitting 100k lines
        val hugeShell = (1..20_000).joinToString("\n") { "out-$it" }
        val shellBody = stripAnsi(
            ToolRenderers.renderBody("bash", JsonObject(emptyMap()), hugeShell, null, expanded = false).orEmpty(),
        )
        assertTrue("19988 earlier lines" in shellBody, "Expected exact omitted count, got: $shellBody")
        assertTrue("out-20000" in shellBody && "out-19989" in shellBody)
        assertFalse("out-19988" in shellBody)
    }
}
