package dev.pi.coding

import dev.pi.agent.toAgentMessage
import dev.pi.ai.api.FauxProvider
import dev.pi.ai.model.AssistantMessage
import dev.pi.ai.model.KnownApi
import dev.pi.ai.model.KnownProvider
import dev.pi.ai.model.Model
import dev.pi.ai.model.StopReason
import dev.pi.ai.model.TextContent
import dev.pi.ai.model.ToolCall
import dev.pi.ai.model.ToolResultMessage
import dev.pi.ai.model.Usage
import dev.pi.ai.model.UserMessage
import dev.pi.coding.compaction.CompactionSettings
import dev.pi.coding.compaction.compactBranch
import dev.pi.coding.messages.convertCodingMessagesToLlm
import dev.pi.coding.platform.InMemoryFileSystem
import dev.pi.coding.platform.ProcessExecutor
import dev.pi.coding.platform.ProcessResult
import dev.pi.coding.resources.ResourceLoader
import dev.pi.coding.resources.expandPromptTemplate
import dev.pi.coding.session.SessionManager
import dev.pi.coding.tools.BashTool
import dev.pi.coding.tools.EditTool
import dev.pi.coding.tools.FindTool
import dev.pi.coding.tools.GrepTool
import dev.pi.coding.tools.LsTool
import dev.pi.coding.tools.ReadTool
import dev.pi.coding.tools.WriteTool
import kotlinx.coroutines.test.runTest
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
                put("newText", "println(\"kmp-pi\")")
            },
        )
        val editRes = edit.execute("e1", prepared)
        assertFalse(editRes.isError)
        val updated = fs.readText("/repo/src/Main.kt")
        assertEquals("fun main() {\r\n    println(\"kmp-pi\")\r\n}\r\n", updated)

        // Grep, Find, Ls
        val grepRes = grep.execute("g1", buildJsonObject { put("pattern", "kmp-pi") })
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
        assertTrue(keptEntry !is dev.pi.coding.session.SessionMessageEntry || keptEntry.message.role != "toolResult")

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
            "/repo/.pi/skills/testing/SKILL.md",
            "---\nname: testing\ndescription: Run gradle verification checks\n---\nUse ./gradlew check.",
        )
        fs.writeText(
            "/repo/.pi/prompts/review.md",
            "---\ndescription: Review code\n---\nReview \$1 focusing on \${2:-correctness} with all: \$ARGUMENTS",
        )

        val res = ResourceLoader.load(cwd = "/repo", agentDir = "/home/.pi/agent", fs = fs)
        assertEquals(1, res.contextFiles.size)
        assertTrue(res.contextFiles[0].content.contains("Kotlin official style"))
        assertEquals(listOf("testing"), res.skills.map { it.name })
        assertEquals(listOf("review"), res.promptTemplates.map { it.name })

        val expanded = expandPromptTemplate("/review Main.kt \"edge cases\"", res.promptTemplates)
        assertEquals("Review Main.kt focusing on edge cases with all: Main.kt edge cases", expanded)

        val withDefault = expandPromptTemplate("/review Main.kt", res.promptTemplates)
        assertEquals("Review Main.kt focusing on correctness with all: Main.kt", withDefault)
    }
}
