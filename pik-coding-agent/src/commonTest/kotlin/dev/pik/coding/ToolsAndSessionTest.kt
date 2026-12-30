package dev.pik.coding

import dev.pik.agent.QueueMode
import dev.pik.agent.toAgentMessage
import dev.pik.ai.api.FauxProvider
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.Model
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.model.ToolCall
import dev.pik.ai.model.ToolResultMessage
import dev.pik.ai.model.Usage
import dev.pik.ai.model.UserMessage
import dev.pik.coding.compaction.CompactionDetails
import dev.pik.coding.compaction.CompactionSettings
import dev.pik.coding.compaction.compactBranch
import dev.pik.coding.messages.convertCodingMessagesToLlm
import dev.pik.coding.platform.FileSystem
import dev.pik.coding.platform.InMemoryFileSystem
import dev.pik.coding.platform.ProcessExecutor
import dev.pik.coding.platform.ProcessResult
import dev.pik.coding.resources.ResourceLoader
import dev.pik.coding.resources.SettingsManager
import dev.pik.coding.resources.expandPromptTemplate
import dev.pik.coding.session.SessionManager
import dev.pik.coding.tools.BashTool
import dev.pik.coding.tools.EditTool
import dev.pik.coding.tools.FindTool
import dev.pik.coding.tools.GrepTool
import dev.pik.coding.tools.LsTool
import dev.pik.coding.tools.ReadTool
import dev.pik.coding.tools.WriteTool
import dev.pik.coding.tools.truncateTail
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ToolsAndSessionTest {
    @Test
    fun readWriteEditGrepFindLsToolsWorkEndToEnd() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val cwd = "/repo"
        val write = WriteTool(cwd, fs)
        val read = ReadTool(cwd, fs)
        val edit = EditTool(cwd, fs)
        val grep = GrepTool(cwd, fs)
        val find = FindTool(cwd, fs)
        val ls = LsTool(cwd, fs)

        write.execute(
            "w1",
            buildJsonObject {
                put("path", "src/Main.kt")
                put("content", "fun main() {\r\n    println(\"hello\")\r\n}\r\n")
            },
        )
        assertTrue(fs.exists("/repo/src/Main.kt"))

        // Read with offset & limit
        val readRes = read.execute("r1", buildJsonObject { put("path", "src/Main.kt"); put("offset", 2); put("limit", 1) })
        assertTrue((readRes.content.first() as TextContent).text.contains("println(\"hello\")"))

        // Edit using legacy oldText/newText via prepareArguments while preserving CRLF
        val prepared = edit.prepareArguments(
            buildJsonObject {
                put("path", "src/Main.kt")
                put("oldText", "println(\"hello\")")
                put("newText", "println(\"pik\")")
            },
        )
        val editRes = edit.execute("e1", prepared)
        assertFalse(editRes.isError)
        val updated = fs.readText("/repo/src/Main.kt")
        assertEquals("fun main() {\r\n    println(\"pik\")\r\n}\r\n", updated)

        // Grep, Find, Ls
        val grepRes = grep.execute("g1", buildJsonObject { put("pattern", "pik") })
        assertTrue((grepRes.content.first() as TextContent).text.contains("src/Main.kt:2:"))

        val findRes = find.execute("f1", buildJsonObject { put("pattern", "**/*.kt") })
        assertTrue((findRes.content.first() as TextContent).text.contains("src/Main.kt"))

        val lsRes = ls.execute("l1", buildJsonObject {})
        assertEquals("src/", (lsRes.content.first() as TextContent).text)
    }

    @Test
    fun bashToolStreamsAndTruncatesTailToTempFile() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val longLines = (1..2500).joinToString("\n") { "line-$it" }
        val fakeExec = object : ProcessExecutor {
            override suspend fun execute(command: String, cwd: String, timeoutMs: Long?, onOutputChunk: suspend (String) -> Unit): ProcessResult {
                onOutputChunk("partial\n")
                return ProcessResult(output = longLines, exitCode = 0)
            }
        }
        val bash = BashTool("/repo", fs, fakeExec)
        var updates = 0
        val res = bash.execute("b1", buildJsonObject { put("command", "seq 1 2500") }) { updates++ }
        assertFalse(res.isError)
        assertEquals(1, updates)
        val txt = (res.content.first() as TextContent).text
        assertTrue(txt.contains("line-2500"))
        assertTrue(txt.contains("Full output saved to:"))
    }

    @Test
    fun sessionManagerPersistsBranchesAndCompactionBoundaries() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val mgr = SessionManager.create("/repo", "/repo/.sessions", fs)

        val u1 = mgr.appendMessage(UserMessage("First question").toAgentMessage())
        val a1 = mgr.appendMessage(
            AssistantMessage(
                content = listOf(
                    TextContent("Reading"),
                    ToolCall("tc1", "read", buildJsonObject { put("path", "a.kt") }),
                ),
                api = KnownApi.FAUX,
                provider = KnownProvider.FAUX,
                model = "faux-1",
                usage = Usage(input = 500, output = 100, totalTokens = 600),
                stopReason = StopReason.TOOL_USE,
            ).toAgentMessage(),
        )
        mgr.appendMessage(
            ToolResultMessage("tc1", "read", listOf(TextContent("file body"))).toAgentMessage(),
        )
        val a2 = mgr.appendMessage(
            AssistantMessage(
                content = listOf(TextContent("Done reading")),
                api = KnownApi.FAUX,
                provider = KnownProvider.FAUX,
                model = "faux-1",
                usage = Usage(input = 800, output = 50, totalTokens = 850),
                stopReason = StopReason.STOP,
            ).toAgentMessage(),
        )
        mgr.appendModelChange("openai", "gpt-4.1")
        mgr.appendThinkingLevelChange("medium")
        mgr.flush()

        // Reload from JSONL file and verify state + tree
        val reloaded = SessionManager.open(mgr.getSessionFile()!!, "/repo", fs = fs)
        val ctx = reloaded.buildSessionContext()
        assertEquals(4, ctx.messages.size)
        assertEquals("medium", ctx.thinkingLevel)
        assertEquals("gpt-4.1", ctx.model?.modelId)

        // Compact branch using FauxProvider
        val model = Model("faux-1", "Faux", KnownApi.FAUX, KnownProvider.FAUX, "faux://local")
        val faux = FauxProvider(scope = this) { m, _, _ ->
            AssistantMessage(
                content = listOf(TextContent("## Goal\nSummarized earlier work")),
                api = m.api,
                provider = m.provider,
                model = m.id,
                stopReason = StopReason.STOP,
            )
        }
        val (compResult, sysMsg) = compactBranch(
            branchEntries = reloaded.getBranch(),
            model = model,
            streamFn = { m, c, o -> faux.stream(m, c, o) },
            settings = CompactionSettings(keepRecentTokens = 5),
        )
        assertTrue(compResult.summary.contains("Summarized earlier work"))
        assertTrue(compResult.summary.contains("a.kt"))
        val keptEntry = reloaded.getEntry(compResult.firstKeptEntryId)
        assertTrue(keptEntry !is dev.pik.coding.session.SessionMessageEntry || keptEntry.message.role != "toolResult")

        reloaded.appendCompaction(
            summary = compResult.summary,
            firstKeptEntryId = compResult.firstKeptEntryId,
            tokensBefore = compResult.tokensBefore,
            details = compResult.details,
            usage = compResult.usage,
            systemMessage = sysMsg,
        )
        val compactedCtx = reloaded.buildSessionContext()
        val llmAfter = convertCodingMessagesToLlm(compactedCtx.messages)
        assertTrue(llmAfter.any { it is UserMessage && (it.content.first() as TextContent).text.contains("<summary>") })

        // Branch back from u1
        reloaded.branch(u1)
        reloaded.appendMessage(UserMessage("Alternative branch").toAgentMessage())
        val tree = reloaded.getTree()
        assertEquals(1, tree.size)
        assertEquals(2, tree[0].children.size)
        assertTrue(a1.isNotEmpty() && a2.isNotEmpty())
    }

    @Test
    fun resourceLoaderLoadsContextSkillsAndExpandsTemplates() {
        val fs = InMemoryFileSystem("/repo")
        fs.writeText("/repo/AGENTS.md", "Follow Kotlin official style.")
        fs.writeText(
            "/repo/.pik/skills/testing/SKILL.md",
            "---\nname: testing\ndescription: Run gradle verification checks\n---\nUse ./gradlew check.",
        )
        fs.writeText(
            "/repo/.pik/prompts/review.md",
            "---\ndescription: Review code\n---\nReview \$1 focusing on \${2:-correctness} with all: \$ARGUMENTS",
        )

        val res = ResourceLoader.load(cwd = "/repo", agentDir = "/home/.pik/agent", fs = fs)
        assertEquals(1, res.contextFiles.size)
        assertTrue(res.contextFiles[0].content.contains("Kotlin official style"))
        assertEquals(listOf("testing"), res.skills.map { it.name })
        assertEquals(listOf("review"), res.promptTemplates.map { it.name })

        val expanded = expandPromptTemplate("/review Main.kt \"edge cases\"", res.promptTemplates)
        assertEquals("Review Main.kt focusing on edge cases with all: Main.kt edge cases", expanded)

        val withDefault = expandPromptTemplate("/review Main.kt", res.promptTemplates)
        assertEquals("Review Main.kt focusing on correctness with all: Main.kt", withDefault)
    }

    @Test
    fun editToolPreservesUntouchedSmartQuotesCrlfAndEmitsCompactMultiHunkDiff() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val lines = mutableListOf<String>()
        lines += "val preserved = \u201Csmart quotes untouched\u201D   "
        lines += "val targetFuzzy = \u201Cold\u201D   "
        for (i in 3..120) {
            lines += "val filler$i = $i"
        }
        lines += "val targetExact = 1"
        val original = lines.joinToString("\r\n") + "\r\n"
        fs.writeText("/repo/sample.kt", original)

        val edit = EditTool("/repo", fs)
        val res = edit.execute(
            "e-mixed",
            buildJsonObject {
                put("path", "sample.kt")
                put(
                    "edits",
                    buildJsonArray {
                        add(
                            buildJsonObject {
                                put("oldText", "val targetFuzzy = \"old\"")
                                put("newText", "val targetFuzzy = \"new\"")
                            },
                        )
                        add(
                            buildJsonObject {
                                put("oldText", "val targetExact = 1")
                                put("newText", "val targetExact = 2")
                            },
                        )
                    },
                )
            },
        )
        assertFalse(res.isError)
        val after = fs.readText("/repo/sample.kt")
        assertTrue(after.startsWith("val preserved = \u201Csmart quotes untouched\u201D   \r\n"), "Untouched line corrupted:\n$after")
        assertTrue(after.contains("val targetFuzzy = \"new\"\r\n"))
        assertTrue(after.contains("val targetExact = 2\r\n"))

        val diff = (res.content.first() as TextContent).text
        val hunkHeaders = diff.lineSequence().count { it.startsWith("@@ ") }
        assertEquals(2, hunkHeaders, "Expected 2 compact diff hunks, got:\n$diff")
        assertFalse(diff.contains("filler60"), "Diff should not include distant unchanged lines")
    }

    @Test
    fun secondCompactionRetainsPreviouslyKeptTurnsAndMergesFileTracking() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val mgr = SessionManager.inMemory("/repo", fs)
        val model = Model("faux-1", "Faux", KnownApi.FAUX, KnownProvider.FAUX, "faux://local")

        mgr.appendMessage(UserMessage("Turn 1 request").toAgentMessage())
        mgr.appendMessage(
            AssistantMessage(
                content = listOf(ToolCall("t1", "read", buildJsonObject { put("path", "early.kt") })),
                api = model.api,
                provider = model.provider,
                model = model.id,
                stopReason = StopReason.TOOL_USE,
            ).toAgentMessage(),
        )
        mgr.appendMessage(ToolResultMessage("t1", "read", listOf(TextContent("early body"))).toAgentMessage())
        mgr.appendMessage(UserMessage("Turn 2 kept-by-first-compaction unique marker XYZ").toAgentMessage())
        mgr.appendMessage(
            AssistantMessage(
                content = listOf(TextContent("Reply to turn 2 with details")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                stopReason = StopReason.STOP,
            ).toAgentMessage(),
        )

        val seenPrompts = mutableListOf<String>()
        val faux = FauxProvider(scope = this) { m, ctx, _ ->
            val promptTxt = ctx.messages.filterIsInstance<UserMessage>()
                .joinToString("\n") { (it.content.first() as TextContent).text }
            seenPrompts += promptTxt
            AssistantMessage(
                content = listOf(TextContent("## Goal\nSummary #${seenPrompts.size}")),
                api = m.api,
                provider = m.provider,
                model = m.id,
                stopReason = StopReason.STOP,
            )
        }

        // First compaction keeps Turn 2
        val (comp1, sys1) = compactBranch(
            branchEntries = mgr.getBranch(),
            model = model,
            streamFn = { m, c, o -> faux.stream(m, c, o) },
            settings = CompactionSettings(keepRecentTokens = 15),
        )
        mgr.appendCompaction(
            summary = comp1.summary,
            firstKeptEntryId = comp1.firstKeptEntryId,
            tokensBefore = comp1.tokensBefore,
            details = comp1.details,
            usage = comp1.usage,
            systemMessage = sys1,
        )

        // Add later turns modifying another file
        mgr.appendMessage(UserMessage("Turn 3 new work").toAgentMessage())
        mgr.appendMessage(
            AssistantMessage(
                content = listOf(ToolCall("t2", "edit", buildJsonObject { put("path", "later.kt") })),
                api = model.api,
                provider = model.provider,
                model = model.id,
                stopReason = StopReason.TOOL_USE,
            ).toAgentMessage(),
        )
        mgr.appendMessage(ToolResultMessage("t2", "edit", listOf(TextContent("edited"))).toAgentMessage())
        mgr.appendMessage(UserMessage("Turn 4 latest turn to keep now").toAgentMessage())
        mgr.appendMessage(
            AssistantMessage(
                content = listOf(TextContent("Latest answer")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                stopReason = StopReason.STOP,
            ).toAgentMessage(),
        )

        // Second compaction MUST include Turn 2 (previously kept) and preserve early.kt in CompactionDetails
        val (comp2, _) = compactBranch(
            branchEntries = mgr.getBranch(),
            model = model,
            streamFn = { m, c, o -> faux.stream(m, c, o) },
            settings = CompactionSettings(keepRecentTokens = 10),
        )
        assertEquals(2, seenPrompts.size)
        assertTrue(
            seenPrompts[1].contains("Turn 2 kept-by-first-compaction unique marker XYZ"),
            "Second compaction dropped turns kept by first compaction:\n${seenPrompts[1]}",
        )
        val details = dev.pik.ai.model.PikAiJson.decodeFromJsonElement(CompactionDetails.serializer(), comp2.details!!)
        assertTrue("early.kt" in details.readFiles, "Lost prior readFiles: $details")
        assertTrue("later.kt" in details.modifiedFiles, "Missing new modifiedFiles: $details")
    }

    @Test
    fun sessionManagerLightweightListContinueRecentAndIterativeDeepTree() {
        val fs = InMemoryFileSystem("/repo")
        val dir = "/repo/.sessions"
        val s1 = SessionManager.create("/repo", dir, fs)
        s1.appendSessionInfo("Older Session")
        s1.appendMessage(UserMessage("Hello older").toAgentMessage())
        s1.flush()

        val s2 = SessionManager.create("/repo", dir, fs)
        s2.appendSessionInfo("Newest Session")
        s2.appendMessage(UserMessage("Hello newest").toAgentMessage())
        s2.flush()

        val infos = SessionManager.list(dir, fs)
        assertEquals(2, infos.size)
        val newestInfo = infos.first { it.id == s2.getSessionId() }
        assertEquals("Newest Session", newestInfo.name)
        assertEquals(1, newestInfo.messageCount)
        assertEquals("Hello newest", newestInfo.firstMessage)

        val continued = SessionManager.continueRecent("/repo", dir, fs)
        assertTrue(continued.getSessionId() in setOf(s1.getSessionId(), s2.getSessionId()))

        // Deep 2500-node chain must not StackOverflowError in getTree()
        val deep = SessionManager.inMemory("/repo", fs)
        repeat(2500) { idx ->
            deep.appendMessage(UserMessage("msg-$idx").toAgentMessage())
        }
        val tree = deep.getTree()
        assertEquals(1, tree.size)
    }

    @Test
    fun grepAndFindHonorGitIgnoreAndEarlyLimit() = runTest {
        val fs = InMemoryFileSystem("/repo")
        fs.writeText("/repo/.gitignore", "*.log\nignored_dir/\n")
        fs.writeText("/repo/debug.log", "needle inside ignored log\n")
        fs.writeText("/repo/ignored_dir/a.kt", "needle inside ignored dir\n")
        fs.writeText("/repo/src/a.kt", "needle one\n")
        fs.writeText("/repo/src/b.kt", "needle two\n")

        val grep = GrepTool("/repo", fs)
        val grepRes = grep.execute("g", buildJsonObject { put("pattern", "needle"); put("limit", 1) })
        val grepText = (grepRes.content.first() as TextContent).text
        assertTrue("src/a.kt" in grepText)
        assertFalse("debug.log" in grepText)
        assertFalse("ignored_dir" in grepText)
        assertTrue("1 matches limit reached" in grepText)

        val find = FindTool("/repo", fs)
        val findRes = find.execute("f", buildJsonObject { put("pattern", "**/*") })
        val findText = (findRes.content.first() as TextContent).text
        assertFalse("debug.log" in findText)
        assertFalse("ignored_dir" in findText)
        assertTrue("src/a.kt" in findText)
        assertTrue("src/b.kt" in findText)
    }

    @Test
    fun settingsManagerDeepMergesProjectOverridesWithoutClobberingOrLeakingGlobal() {
        val fs = InMemoryFileSystem("/repo")
        fs.writeText(
            "/home/.pik/agent/settings.json",
            """{"defaultProvider":"anthropic","defaultThinkingLevel":"high","steeringMode":"all","compaction":{"keepRecentTokens":32000},"retry":{"maxRetries":5}}""",
        )
        fs.writeText(
            "/repo/.pik/settings.json",
            """{"defaultModel":"claude-sonnet-4-5","compaction":{"reserveTokens":8192}}""",
        )

        val mgr = SettingsManager.load(cwd = "/repo", agentDir = "/home/.pik/agent", fs = fs)
        assertEquals("anthropic", mgr.getDefaultProvider())
        assertEquals("claude-sonnet-4-5", mgr.getDefaultModel())
        assertEquals(ThinkingLevel.HIGH, mgr.getDefaultThinkingLevel())
        assertEquals(QueueMode.ALL, mgr.getSteeringMode())
        assertEquals(32000, mgr.getCompactionSettings().keepRecentTokens)
        assertEquals(8192, mgr.getCompactionSettings().reserveTokens)
        assertEquals(5, mgr.getRetrySettings().maxRetries)

        // Saving global must NOT leak project-only overrides (defaultModel / reserveTokens)
        mgr.setFollowUpMode(QueueMode.ALL)
        mgr.saveGlobal()
        val reloadedGlobalOnly = SettingsManager.load(cwd = "/other-repo", agentDir = "/home/.pik/agent", fs = fs)
        assertEquals(null, reloadedGlobalOnly.getDefaultModel())
        assertEquals(16_384, reloadedGlobalOnly.getCompactionSettings().reserveTokens)
        assertEquals(QueueMode.ALL, reloadedGlobalOnly.getFollowUpMode())
        assertEquals(ThinkingLevel.HIGH, reloadedGlobalOnly.getDefaultThinkingLevel())
    }

    @Test
    fun truncateChunkedScannerHandlesSurrogatesAcross8KbChunkBoundaries() {
        // Place a 4-byte UTF-8 surrogate pair (😀 = \uD83D\uDE00) straddling the 8,192-char chunk boundary
        val emoji = "\uD83D\uDE00"
        val lineStraddlingBoundary = "a".repeat(8_191) + emoji + "b".repeat(8_191)
        val expectedBytes = lineStraddlingBoundary.encodeToByteArray().size
        val res = truncateTail(lineStraddlingBoundary, maxLines = 10, maxBytes = 8_194)
        assertTrue(res.truncated)
        assertTrue(res.lastLinePartial)
        assertEquals(expectedBytes, res.totalBytes)
        assertEquals(1, res.totalLines)
        assertEquals(res.content.encodeToByteArray().size, res.outputBytes)
        assertTrue(res.outputBytes <= 8_194)
        // Must never split the surrogate pair (no unpaired leading low surrogate)
        assertFalse(res.content.first().isLowSurrogate())

        val multi = (1..200).joinToString("\n") { i -> "line-$i-${"x".repeat(60)}-$emoji" } + "\n"
        val tail = truncateTail(multi, maxLines = 10, maxBytes = 100_000)
        assertEquals(200, tail.totalLines)
        assertEquals(multi.encodeToByteArray().size, tail.totalBytes)
        assertEquals(10, tail.outputLines)
        assertEquals(tail.content.encodeToByteArray().size, tail.outputBytes)
        assertTrue(tail.content.endsWith("line-200-${"x".repeat(60)}-$emoji"))
    }

    @Test
    fun readToolAndSessionContinueRecentStreamWithoutFullFileRead() = runTest {
        val delegate = InMemoryFileSystem("/repo")
        var fullReads = 0
        var streamedLinesVisited = 0

        val hugeContent = (1..5000).joinToString("\n") { "log-entry-$it-payload" }
        delegate.writeText("/repo/huge.log", hugeContent)

        val spyFs = object : FileSystem by delegate {
            override fun readText(path: String): String {
                fullReads++
                return delegate.readText(path)
            }

            override fun forEachLine(path: String, action: (String) -> Boolean) {
                delegate.forEachLine(path) { line ->
                    streamedLinesVisited++
                    action(line)
                }
            }

            override fun forEachLineBounded(
                path: String,
                skipLines: Int,
                maxLineBytes: Int,
                action: (line: String, exceededLimit: Boolean) -> Boolean,
            ): Int = delegate.forEachLineBounded(path, skipLines, maxLineBytes) { line, exceeded ->
                streamedLinesVisited++
                action(line, exceeded)
            }
        }

        // 1. ReadTool streams and stops immediately after offset+limit without calling readText
        val read = ReadTool("/repo", spyFs)
        val res = read.execute("r-stream", buildJsonObject { put("path", "huge.log"); put("offset", 1); put("limit", 25) })
        val text = (res.content.first() as TextContent).text
        assertEquals(0, fullReads, "ReadTool must stream lines rather than calling readText()")
        assertEquals(26, streamedLinesVisited, "ReadTool should stop immediately after confirming 1 extra line")
        assertTrue("log-entry-1-payload" in text)
        assertTrue("log-entry-25-payload" in text)
        assertFalse("log-entry-26-payload" in text)
        assertTrue("Use offset=26 to continue." in text)

        // 2. SessionManager.continueRecent checks only the first line of candidates via streaming
        val sm = SessionManager.create("/repo", "/repo/.sessions", delegate)
        repeat(20) { i -> sm.appendMessage(UserMessage("msg $i").toAgentMessage()) }
        sm.flush()
        fullReads = 0
        val resumed = SessionManager.continueRecent("/repo", "/repo/.sessions", spyFs)
        assertEquals(0, fullReads, "SessionManager.continueRecent/open must stream JSONL via forEachLine")
        assertEquals(20, resumed.buildSessionContext().messages.size)
    }

    @Test
    fun grepDeduplicatesContextSupportsGitIgnoreNegationAndBashUsesSpillToDisk() = runTest {
        val fs = InMemoryFileSystem("/repo")
        fs.writeText("/repo/.gitignore", "*.log\n!important.log\n")
        fs.writeText("/repo/drop.log", "needle here\n")
        fs.writeText("/repo/important.log", "needle kept\n")
        fs.writeText(
            "/repo/src/adjacent.kt",
            listOf("line1", "needle A", "needle B", "line4", "line5").joinToString("\n"),
        )
        // Multiple files to exercise parallel batch scanning
        for (i in 1..12) {
            fs.writeText("/repo/src/file$i.kt", "package demo\nfun f$i() = ${if (i == 9) "\"needle hit\"" else "\"other\""}\n")
        }

        val grep = GrepTool("/repo", fs)
        val res = grep.execute(
            "g-ctx",
            buildJsonObject {
                put("pattern", "needle")
                put("literal", true)
                put("context", 2)
            },
        )
        val out = (res.content.first() as TextContent).text
        assertFalse("drop.log" in out, "Ignored .log should be skipped")
        assertTrue("important.log:1: needle kept" in out, "Negated !important.log must be included")
        assertTrue("src/file9.kt:2: fun f9() = \"needle hit\"" in out)

        // Adjacent matches on lines 2 and 3 with context=2 must not duplicate line 1, 2, 3, or 4
        val adjLines = out.lines().filter { it.startsWith("src/adjacent.kt") }
        assertEquals(
            listOf(
                "src/adjacent.kt-1- line1",
                "src/adjacent.kt:2: needle A",
                "src/adjacent.kt:3: needle B",
                "src/adjacent.kt-4- line4",
                "src/adjacent.kt-5- line5",
            ),
            adjLines,
        )

        // BashTool respects executeWithSpill pre-spilled output without re-writing
        val spillFs = InMemoryFileSystem("/repo")
        spillFs.writeText("/tmp/spilled.log", "full huge log on disk")
        var executeSpillCalled = false
        val spillExec = object : ProcessExecutor {
            override suspend fun execute(command: String, cwd: String, timeoutMs: Long?, onOutputChunk: suspend (String) -> Unit): ProcessResult =
                error("BashTool should call executeWithSpill")

            override suspend fun executeWithSpill(
                command: String,
                cwd: String,
                timeoutMs: Long?,
                maxTailBytes: Int,
                createSpillFile: (() -> String)?,
                shell: dev.pik.coding.platform.ShellKind,
                onOutputChunk: suspend (String) -> Unit,
            ): ProcessResult {
                executeSpillCalled = true
                return ProcessResult(
                    output = "tail-line-1\ntail-line-2",
                    exitCode = 0,
                    truncated = true,
                    totalBytes = 10_000_000L,
                    totalLines = 200_000,
                    fullOutputPath = "/tmp/spilled.log",
                )
            }
        }
        val bash = BashTool("/repo", spillFs, spillExec)
        val bashRes = bash.execute("b-spill", buildJsonObject { put("command", "big-build") })
        assertTrue(executeSpillCalled)
        val bashText = (bashRes.content.first() as TextContent).text
        assertTrue("tail-line-2" in bashText)
        assertTrue("of 200000 lines" in bashText)
        assertTrue("Full output saved to: /tmp/spilled.log" in bashText)
    }

    @Test
    fun editDiffGeneratesAccurateLocalHunksOnLargeFile() {
        val base = (1..2000).joinToString("\n") { "val line$it = $it" }
        val applied = dev.pik.coding.tools.applyEditsToNormalizedContent(
            normalizedContent = base,
            edits = listOf(
                dev.pik.coding.tools.TextEdit("val line10 = 10", "val line10 = 100"),
                dev.pik.coding.tools.TextEdit("val line1500 = 1500", "val line1500 = 15000\nval extra = true"),
            ),
            filePath = "Big.kt",
        )
        assertEquals(10, applied.firstChangedLine)
        assertTrue("@@ -7,7 +7,7 @@" in applied.diff, applied.diff)
        assertTrue("-val line10 = 10" in applied.diff)
        assertTrue("+val line10 = 100" in applied.diff)
        assertTrue("@@ -1497,7 +1497,8 @@" in applied.diff, applied.diff)
        assertTrue("-val line1500 = 1500" in applied.diff)
        assertTrue("+val line1500 = 15000" in applied.diff)
        assertTrue("+val extra = true" in applied.diff)
    }

    @Test
    fun wave1GrepJumpContextGitIgnoreNegationInMemoryFsAndAssistantUpdateCache() = runTest {
        // 1. Grep jump-to-match with overlapping context=2, CRLF lines, and .gitignore negation blocks
        val fs = InMemoryFileSystem("/repo")
        fs.writeText("/repo/.gitignore", "*.log\n!keep.log\nignored_dir/\n")
        fs.writeText("/repo/skip.log", "hit-ignored\r\n")
        fs.writeText("/repo/keep.log", "line1\r\nline2\r\nhit-first\r\nline4\r\nhit-second\r\nline6\r\nline7\r\n")
        fs.writeText("/repo/ignored_dir/nope.kt", "hit-dir\n")

        val grep = GrepTool("/repo", fs)
        val res = grep.execute(
            "g-ctx",
            buildJsonObject {
                put("pattern", "hit-")
                put("context", 2)
                put("literal", true)
            },
        )
        val out = (res.content.first() as TextContent).text
        assertFalse("skip.log" in out)
        assertFalse("ignored_dir" in out)
        val expectedLines = listOf(
            "keep.log-1- line1",
            "keep.log-2- line2",
            "keep.log:3: hit-first",
            "keep.log-4- line4",
            "keep.log:5: hit-second",
            "keep.log-6- line6",
            "keep.log-7- line7",
        )
        assertEquals(expectedLines.joinToString("\n"), out)

        // 2. InMemoryFileSystem growable appendText + indexed listDir
        repeat(400) { i ->
            fs.appendText("/repo/sub/log.jsonl", "{\"i\":$i}\n")
        }
        val lines = mutableListOf<String>()
        fs.forEachLine("/repo/sub/log.jsonl") { lines += it; true }
        assertEquals(400, lines.size)
        assertEquals("{\"i\":0}", lines.first())
        assertEquals("{\"i\":399}", lines.last())
        assertEquals(fs.readText("/repo/sub/log.jsonl").encodeToByteArray().size.toLong(), fs.fileSize("/repo/sub/log.jsonl"))
        assertTrue(fs.listDir("/repo/sub").any { it.name == "log.jsonl" && !it.isDirectory })

        // 3. SessionManager O(1) cached session name + flush() idempotency when already persisted
        var writeCalls = 0
        val countingFs = object : FileSystem by fs {
            override fun writeText(path: String, content: String) {
                writeCalls++
                fs.writeText(path, content)
            }
        }
        val sm = SessionManager.create("/repo", "/repo/.sessions", countingFs)
        sm.appendMessage(UserMessage("hi").toAgentMessage())
        sm.appendSessionInfo("Cached Title")
        assertEquals("Cached Title", sm.getSessionName())
        val writesBeforeFlush = writeCalls
        sm.flush() // already flushedToDisk && !dirtyOnDisk -> should NOT rewrite whole file
        assertEquals(writesBeforeFlush, writeCalls)

        // 4. AssistantMessageComponent preserves cachedLines on zero-visible-change toolcall_delta updates
        val sharedText = "Checking files..."
        val msg1 = AssistantMessage(
            content = listOf(TextContent(sharedText), ToolCall("tc1", "read", buildJsonObject { put("path", "a") })),
            api = KnownApi.FAUX,
            provider = KnownProvider.FAUX,
            model = "faux-1",
            stopReason = StopReason.TOOL_USE,
        )
        val msg2 = msg1.copy(
            content = listOf(TextContent(sharedText), ToolCall("tc1", "read", buildJsonObject { put("path", "a.kt") })),
        )
        val comp = dev.pik.coding.modes.interactive.AssistantMessageComponent(msg1, showThinking = true)
        val rendered1 = comp.render(80)
        comp.update(msg2)
        val rendered2 = comp.render(80)
        assertTrue(rendered1 === rendered2, "ToolCall delta with unchanged text/thinking must preserve cachedLines")
        val msg3 = msg2.copy(content = listOf(TextContent("$sharedText done!"), ToolCall("tc1", "read", buildJsonObject { put("path", "a.kt") })))
        comp.update(msg3)
        val rendered3 = comp.render(80)
        assertFalse(rendered1 === rendered3)
        assertTrue(rendered3.any { "done!" in it })
    }
}
