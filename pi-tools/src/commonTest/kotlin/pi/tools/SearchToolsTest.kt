package pi.tools

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import pi.agent.core.AgentRunner
import pi.agent.core.AgentTool
import pi.agent.core.PromptResult
import pi.agent.core.RunStopReason
import pi.agent.core.ToolRegistry
import pi.ai.ContentBlock
import pi.ai.Message
import pi.ai.ModelEvent
import pi.ai.ModelId
import pi.ai.ModelProvider
import pi.ai.ModelRequest
import pi.ai.StopReason
import pi.ai.ToolFailure

class SearchToolsTest {
    @Test
    fun globMatcherAndGitIgnoreRulesHandleNestedPatternsBracesAndNegation() {
        val ktGlob = GlobMatcher.compile("*.kt")
        assertTrue(ktGlob.matches("App.kt"))
        assertTrue(ktGlob.matches("src/main/App.kt"))
        assertFalse(ktGlob.matches("src/main/App.kts"))

        val deepGlob = GlobMatcher.compile("src/**/*.kt")
        assertTrue(deepGlob.matches("src/App.kt"))
        assertTrue(deepGlob.matches("src/a/b/App.kt"))
        assertFalse(deepGlob.matches("test/App.kt"))
        assertFalse(deepGlob.matches("src2/App.kt"))

        val braceGlob = GlobMatcher.compile("{src,test}/**/*.{kt,kts}")
        assertTrue(braceGlob.matches("src/App.kt"))
        assertTrue(braceGlob.matches("test/build.gradle.kts"))
        assertFalse(braceGlob.matches("docs/readme.md"))

        val windowsSlashGlob = GlobMatcher.compile(".\\src\\*.kt")
        assertTrue(windowsSlashGlob.matches("src/App.kt"))
        assertFalse(windowsSlashGlob.matches("src/nested/App.kt"))

        val charClassGlob = GlobMatcher.compile("[!a]*.kt")
        assertTrue(charClassGlob.matches("beta.kt"))
        assertFalse(charClassGlob.matches("alpha.kt"))

        val dirOnlyGlob = GlobMatcher.compile("sub/")
        assertTrue(dirOnlyGlob.matches("sub", isDirectory = true))
        assertFalse(dirOnlyGlob.matches("sub", isDirectory = false))

        val rootIgnore = ScopedGitIgnore.parse(
            basePrefix = "",
            content = """
                # Build artifacts
                build/
                *.log
                !important.log
                /root-only.txt
                \#hashfile
            """.trimIndent(),
        )
        val subIgnore = ScopedGitIgnore.parse(basePrefix = "sub", content = "*.tmp\n!keep.tmp\n")
        val scopes = listOf(rootIgnore, subIgnore)

        assertTrue(isGitIgnored(scopes, "build", isDirectory = true))
        assertFalse(isGitIgnored(scopes, "build", isDirectory = false))
        assertTrue(isGitIgnored(scopes, "debug.log", isDirectory = false))
        assertFalse(isGitIgnored(scopes, "important.log", isDirectory = false))
        assertTrue(isGitIgnored(scopes, "root-only.txt", isDirectory = false))
        assertFalse(isGitIgnored(scopes, "sub/root-only.txt", isDirectory = false))
        assertTrue(isGitIgnored(scopes, "#hashfile", isDirectory = false))
        assertTrue(isGitIgnored(scopes, "sub/cache.tmp", isDirectory = false))
        assertFalse(isGitIgnored(scopes, "sub/keep.tmp", isDirectory = false))
        assertFalse(isGitIgnored(scopes, "top.tmp", isDirectory = false))
    }

    @Test
    fun validateRejectsInvalidArgumentsAndAcceptsNullableOptionals() {
        val ops = UnusedSearchOperations()
        val ls = LsTool(ops)
        val find = FindTool(ops)
        val grep = GrepTool(ops)

        assertEquals(
            listOf("string", "null"),
            ls.definition.parameters.getValue("properties").jsonObject.getValue("path").jsonObject
                .getValue("type").jsonArray.map { it.jsonPrimitive.content },
        )
        assertNull(ls.validate(buildJsonObject {}))
        assertNull(ls.validate(buildJsonObject {
            put("path", JsonNull)
            put("limit", JsonNull)
        }))
        assertNull(ls.validate(buildJsonObject {
            put("path", "src")
            put("limit", 10)
        }))
        assertNotNull(ls.validate(buildJsonObject { put("path", " ") }))
        assertNotNull(ls.validate(buildJsonObject { put("path", "a\u0000b") }))
        assertNotNull(ls.validate(buildJsonObject { put("limit", 0) }))
        assertNotNull(ls.validate(buildJsonObject { put("limit", "10") }))
        assertNotNull(ls.validate(buildJsonObject { put("unknown", true) }))

        assertNotNull(find.validate(buildJsonObject {}))
        assertNotNull(find.validate(buildJsonObject { put("pattern", "  ") }))
        assertNotNull(find.validate(buildJsonObject { put("pattern", "a\u0000") }))
        assertNotNull(find.validate(buildJsonObject {
            put("pattern", "*.kt")
            put("limit", 0)
        }))
        assertNull(find.validate(buildJsonObject {
            put("pattern", "*.kt")
            put("path", JsonNull)
            put("limit", JsonNull)
        }))

        assertNotNull(grep.validate(buildJsonObject {}))
        assertNotNull(grep.validate(buildJsonObject { put("pattern", "") }))
        assertNotNull(grep.validate(buildJsonObject { put("pattern", "a\u0000b") }))
        assertNotNull(grep.validate(buildJsonObject { put("pattern", "[unclosed") }))
        assertNull(grep.validate(buildJsonObject {
            put("pattern", "[unclosed")
            put("literal", true)
        }))
        assertNull(grep.validate(buildJsonObject {
            put("pattern", "  ")
            put("literal", true)
            put("ignoreCase", JsonNull)
            put("context", JsonNull)
            put("limit", JsonNull)
        }))
        assertNotNull(grep.validate(buildJsonObject {
            put("pattern", "ok")
            put("ignoreCase", "true")
        }))
        assertNotNull(grep.validate(buildJsonObject {
            put("pattern", "ok")
            put("context", -1)
        }))
        assertNotNull(grep.validate(buildJsonObject {
            put("pattern", "ok")
            put("limit", 0)
        }))
    }

    @Test
    fun lsToolSortsEntriesAppendsDirectorySlashAndAppliesLimitAndByteTruncation() = runTest {
        val entries = listOf(
            WorkspaceDirectoryEntry("zeta.txt", isDirectory = false),
            WorkspaceDirectoryEntry("AlphaDir", isDirectory = true),
            WorkspaceDirectoryEntry(".gitignore", isDirectory = false),
            WorkspaceDirectoryEntry("alpha.txt", isDirectory = false),
        )
        val ops = FakeSearchOperations(
            listHandler = { path, limit ->
                when (path) {
                    "empty" -> ListDirectoryResult.Listed("empty", emptyList(), hasMore = false)
                    else -> ListDirectoryResult.Listed(
                        path,
                        entries.sortedWith(compareBy<WorkspaceDirectoryEntry> { it.name.lowercase() }.thenBy { it.name })
                            .take(limit),
                        hasMore = entries.size > limit,
                    )
                }
            },
        )

        val ls = LsTool(ops, defaultLimit = 500, maxLines = 100, maxBytes = 1024)
        val emptyResult = runSingleTool(ls, "ls", buildJsonObject { put("path", "empty") })
        assertNull(emptyResult.failure)
        assertEquals("(empty directory)", emptyResult.content.single().text)
        assertEquals(0, decodeLsDetails(emptyResult).entryCount)

        val fullResult = runSingleTool(ls, "ls", buildJsonObject {})
        assertNull(fullResult.failure)
        assertEquals(".gitignore\nalpha.txt\nAlphaDir/\nzeta.txt", fullResult.content.single().text)
        assertNull(decodeLsDetails(fullResult).entryLimitReached)

        val limitedResult = runSingleTool(ls, "ls", buildJsonObject { put("limit", 2) })
        assertNull(limitedResult.failure)
        assertEquals(
            ".gitignore\nalpha.txt\n\n[2 entries limit reached. Use limit=4 for more]",
            limitedResult.content.single().text,
        )
        val limitedDetails = decodeLsDetails(limitedResult)
        assertEquals(2, limitedDetails.entryCount)
        assertEquals(2, limitedDetails.entryLimitReached)

        val tightBytesLs = LsTool(ops, defaultLimit = 500, maxLines = 100, maxBytes = 20)
        val byteTruncated = runSingleTool(tightBytesLs, "ls", buildJsonObject {})
        assertEquals(
            ".gitignore\nalpha.txt\n\n[20B limit reached]",
            byteTruncated.content.single().text,
        )
        assertEquals(TruncatedBy.BYTES, decodeLsDetails(byteTruncated).truncation?.truncatedBy)
    }

    @Test
    fun findToolFormatsMatchesEmptyStateLimitAndByteTruncation() = runTest {
        val ops = FakeSearchOperations(
            findHandler = { path, pattern, limit ->
                when (pattern) {
                    "*.missing" -> FindFilesResult.Found(path, emptyList(), limitReached = false)
                    else -> {
                        val all = listOf("a.kt", "b.kt", "c.kt")
                        val capped = all.take(limit)
                        FindFilesResult.Found(path, capped, limitReached = all.size > limit || capped.size >= limit)
                    }
                }
            },
        )

        val find = FindTool(ops, defaultLimit = 1000, maxLines = 100, maxBytes = 1024)
        val emptyResult = runSingleTool(find, "find", buildJsonObject { put("pattern", "*.missing") })
        assertEquals("No files found matching pattern", emptyResult.content.single().text)
        assertEquals(0, decodeFindDetails(emptyResult).matchCount)

        val limited = runSingleTool(
            find,
            "find",
            buildJsonObject {
                put("pattern", "*.kt")
                put("limit", 2)
            },
        )
        assertEquals(
            "a.kt\nb.kt\n\n[2 results limit reached. Use limit=4 for more, or refine pattern]",
            limited.content.single().text,
        )
        assertEquals(2, decodeFindDetails(limited).resultLimitReached)

        val byteLimitedFind = FindTool(ops, defaultLimit = 1000, maxLines = 100, maxBytes = 9)
        val byteTruncated = runSingleTool(byteLimitedFind, "find", buildJsonObject { put("pattern", "*.kt") })
        assertEquals("a.kt\nb.kt\n\n[9B limit reached]", byteTruncated.content.single().text)
        assertEquals(TruncatedBy.BYTES, decodeFindDetails(byteTruncated).truncation?.truncatedBy)
    }

    @Test
    fun grepScannerAndToolFormatMatchesContextLineTruncationAndSkipBinary() = runTest {
        val text = "header\r\nmatch 你好 one\r\nmatch two\r\nmiddle\r\n" + "x".repeat(30) +
            " match long\r\ntail\r\nmatch beyond limit\r\n"
        val stream = ChunkedByteStream(text.encodeToByteArray(), chunkSize = 3)
        val regex = assertIs<GrepRegexResult.Valid>(compileGrepRegex("match", ignoreCase = false, literal = false)).regex
        val scanned = assertIs<GrepStreamOutcome.Scanned>(
            scanGrepStream(
                stream = stream,
                filePath = "src/App.kt",
                regex = regex,
                contextLines = 1,
                remainingMatchBudget = 3,
                maxLineChars = 20,
            ),
        )
        assertTrue(stream.closed)
        assertEquals(3, scanned.matchCount)
        assertTrue(scanned.limitReached)
        assertTrue(scanned.linesTruncated)
        assertEquals(
            listOf(
                GrepMatchLine("src/App.kt", 1, "header", isMatch = false),
                GrepMatchLine("src/App.kt", 2, "match 你好 one", isMatch = true),
                GrepMatchLine("src/App.kt", 3, "match two", isMatch = true),
                GrepMatchLine("src/App.kt", 4, "middle", isMatch = false),
                GrepMatchLine("src/App.kt", 5, "x".repeat(20) + " ... [truncated]", isMatch = true),
                GrepMatchLine("src/App.kt", 6, "tail", isMatch = false),
            ),
            scanned.lines,
        )

        val binaryStream = ChunkedByteStream(byteArrayOf(0x41, 0x00, 0x42), chunkSize = 2)
        assertIs<GrepStreamOutcome.SkippedBinary>(
            scanGrepStream(binaryStream, "asset.bin", regex, contextLines = 0, remainingMatchBudget = 5),
        )
        assertTrue(binaryStream.closed)

        val invalidUtf8Stream = ChunkedByteStream(byteArrayOf(0xFF.toByte(), 0xFE.toByte()), chunkSize = 1)
        assertIs<GrepStreamOutcome.SkippedBinary>(
            scanGrepStream(invalidUtf8Stream, "bad.bin", regex, contextLines = 0, remainingMatchBudget = 5),
        )
        assertTrue(invalidUtf8Stream.closed)

        val grepOps = FakeSearchOperations(
            grepHandler = { query ->
                if (query.pattern == "absent") {
                    GrepResult.Matched(query.path, emptyList(), matchCount = 0, limitReached = false, linesTruncated = false)
                } else {
                    GrepResult.Matched(
                        displayPath = query.path,
                        lines = scanned.lines,
                        matchCount = scanned.matchCount,
                        limitReached = scanned.limitReached,
                        linesTruncated = scanned.linesTruncated,
                    )
                }
            },
        )
        val grep = GrepTool(grepOps, defaultLimit = 3, maxLines = 100, maxBytes = 4096, maxLineChars = 20)
        val absent = runSingleTool(grep, "grep", buildJsonObject { put("pattern", "absent") })
        assertEquals("No matches found", absent.content.single().text)

        val matched = runSingleTool(
            grep,
            "grep",
            buildJsonObject {
                put("pattern", "match")
                put("context", 1)
                put("limit", 3)
            },
        )
        assertNull(matched.failure)
        val textOutput = matched.content.single().text
        assertTrue(textOutput.contains("src/App.kt-1- header"))
        assertTrue(textOutput.contains("src/App.kt:2: match 你好 one"))
        assertTrue(textOutput.contains("src/App.kt:5: ${"x".repeat(20)} ... [truncated]"))
        assertTrue(textOutput.contains("[3 matches limit reached. Use limit=6 for more, or refine pattern]"))
        assertTrue(textOutput.contains("[Some lines truncated to 20 chars. Use read tool to view full lines]"))
        val details = decodeGrepDetails(matched)
        assertEquals(3, details.matchCount)
        assertEquals(3, details.matchLimitReached)
        assertEquals(true, details.linesTruncated)
    }

    @Test
    fun grepChecksTrailingBytesAndReportsOnlyEmittedContextTruncation() = runTest {
        val regex = Regex("needle")
        val prefix = ("x".repeat(60) + "\nnearby\nneedle\ncontext\n").encodeToByteArray()
        for (suffix in listOf(byteArrayOf(0), byteArrayOf(0xFF.toByte()), byteArrayOf(0xC3.toByte()))) {
            val binary = ChunkedByteStream(prefix + suffix, chunkSize = 1)
            assertIs<GrepStreamOutcome.SkippedBinary>(scanGrepStream(binary, "file", regex, 1, 1))
            assertTrue(binary.closed)
        }

        val exact = ChunkedByteStream(prefix, chunkSize = 2)
        val scanned = assertIs<GrepStreamOutcome.Scanned>(scanGrepStream(exact, "file", regex, 1, 1, 20))
        assertEquals(listOf(2, 3, 4), scanned.lines.map { it.lineNumber })
        assertEquals(1, scanned.matchCount)
        assertFalse(scanned.limitReached)
        assertFalse(scanned.linesTruncated)
        assertTrue(exact.closed)
    }

    @Test
    fun propagatesCancellationAndIntegratesWithAgentRunner() = runTest {
        val readOps = WorkspaceReadOperations { error("unused") }
        val searchOps = FakeSearchOperations(
            listHandler = { path, _ ->
                ListDirectoryResult.Listed(path, listOf(WorkspaceDirectoryEntry("src", isDirectory = true)), hasMore = false)
            },
            findHandler = { path, _, _ ->
                FindFilesResult.Found(path, listOf("src/Main.kt"), limitReached = false)
            },
            grepHandler = { query ->
                GrepResult.Matched(
                    query.path,
                    listOf(GrepMatchLine("src/Main.kt", 1, "fun main() {}", isMatch = true)),
                    matchCount = 1,
                    limitReached = false,
                    linesTruncated = false,
                )
            },
        )
        val registry = WorkspaceTools.readOnlyRegistry(readOps, searchOperations = searchOps)
        assertEquals(listOf("read", "ls", "find", "grep"), registry.definitions.map { it.name })

        var turn = 0
        val requests = mutableListOf<ModelRequest>()
        val provider = ModelProvider { request ->
            requests.add(request)
            turn++
            when (turn) {
                1 -> flowOf(
                    ModelEvent.Finished(
                        Message.Assistant(
                            listOf(
                                ContentBlock.ToolCall("c-ls", "ls", buildJsonObject {}),
                                ContentBlock.ToolCall("c-find", "find", buildJsonObject { put("pattern", "*.kt") }),
                                ContentBlock.ToolCall("c-grep", "grep", buildJsonObject { put("pattern", "main") }),
                            ),
                            StopReason.ToolUse,
                        ),
                    ),
                )
                else -> flowOf(ModelEvent.Finished(Message.Assistant(listOf(ContentBlock.Text("Found main")), StopReason.Stop)))
            }
        }
        val runner = AgentRunner(this, provider, ModelId("test", "model"), registry)
        val result = assertIs<PromptResult.Accepted>(runner.prompt("Locate main")).run.awaitResult()
        assertEquals(RunStopReason.Completed, result.reason)
        val toolResults = result.messages.filterIsInstance<Message.ToolResult>()
        assertEquals(3, toolResults.size)
        assertEquals("src/", toolResults[0].content.single().text)
        assertEquals("src/Main.kt", toolResults[1].content.single().text)
        assertEquals("src/Main.kt:1: fun main() {}", toolResults[2].content.single().text)

        val started = CompletableDeferred<Unit>()
        val cancellingSearch = FakeSearchOperations(
            findHandler = { _, _, _ ->
                started.complete(Unit)
                awaitCancellation()
            },
        )
        val cancelRunner = AgentRunner(
            scope = this,
            provider = ModelProvider {
                flowOf(
                    ModelEvent.Finished(
                        Message.Assistant(
                            listOf(ContentBlock.ToolCall("c-cancel", "find", buildJsonObject { put("pattern", "*") })),
                            StopReason.ToolUse,
                        ),
                    ),
                )
            },
            model = ModelId("test", "model"),
            tools = WorkspaceTools.readOnlyRegistry(readOps, searchOperations = cancellingSearch),
        )
        val accepted = assertIs<PromptResult.Accepted>(cancelRunner.prompt("cancel find"))
        started.await()
        val cancelResult = assertNotNull(cancelRunner.abortAndJoin(accepted.run.id))
        assertEquals(RunStopReason.Cancelled, cancelResult.reason)
        assertEquals(ToolFailure.Kind.CANCELLED, cancelResult.messages.filterIsInstance<Message.ToolResult>().single().failure?.kind)
    }

    private suspend fun CoroutineScope.runSingleTool(
        tool: AgentTool,
        toolName: String,
        arguments: JsonObject,
    ): Message.ToolResult {
        var turn = 0
        val provider = ModelProvider {
            turn++
            if (turn == 1) {
                flowOf(
                    ModelEvent.Finished(
                        Message.Assistant(
                            listOf(ContentBlock.ToolCall("call-1", toolName, arguments)),
                            StopReason.ToolUse,
                        ),
                    ),
                )
            } else {
                flowOf(ModelEvent.Finished(Message.Assistant(listOf(ContentBlock.Text("ok")), StopReason.Stop)))
            }
        }
        val runner = AgentRunner(this, provider, ModelId("test", "model"), ToolRegistry(listOf(tool)))
        val run = assertIs<PromptResult.Accepted>(runner.prompt("run $toolName")).run
        return run.awaitResult().messages.filterIsInstance<Message.ToolResult>().single()
    }

    private fun decodeLsDetails(result: Message.ToolResult): LsToolDetails =
        Json.decodeFromJsonElement(result.details!!)

    private fun decodeFindDetails(result: Message.ToolResult): FindToolDetails =
        Json.decodeFromJsonElement(result.details!!)

    private fun decodeGrepDetails(result: Message.ToolResult): GrepToolDetails =
        Json.decodeFromJsonElement(result.details!!)

    private class UnusedSearchOperations : WorkspaceSearchOperations {
        override suspend fun listDirectory(path: String, limit: Int): ListDirectoryResult = error("unused")
        override suspend fun findFiles(path: String, pattern: String, limit: Int): FindFilesResult = error("unused")
        override suspend fun grepFiles(query: GrepQuery): GrepResult = error("unused")
    }

    private class FakeSearchOperations(
        private val listHandler: suspend (String, Int) -> ListDirectoryResult = { path, _ ->
            ListDirectoryResult.Listed(path, emptyList(), hasMore = false)
        },
        private val findHandler: suspend (String, String, Int) -> FindFilesResult = { path, _, _ ->
            FindFilesResult.Found(path, emptyList(), limitReached = false)
        },
        private val grepHandler: suspend (GrepQuery) -> GrepResult = { query ->
            GrepResult.Matched(query.path, emptyList(), matchCount = 0, limitReached = false, linesTruncated = false)
        },
    ) : WorkspaceSearchOperations {
        override suspend fun listDirectory(path: String, limit: Int): ListDirectoryResult = listHandler(path, limit)
        override suspend fun findFiles(path: String, pattern: String, limit: Int): FindFilesResult = findHandler(path, pattern, limit)
        override suspend fun grepFiles(query: GrepQuery): GrepResult = grepHandler(query)
    }

    private class ChunkedByteStream(
        private val bytes: ByteArray,
        private val chunkSize: Int,
    ) : ByteReadStream {
        private var offset = 0
        var closed: Boolean = false
            private set

        override suspend fun readChunk(): ByteArray? {
            if (offset >= bytes.size) return null
            val nextEnd = minOf(offset + chunkSize, bytes.size)
            return bytes.copyOfRange(offset, nextEnd).also { offset = nextEnd }
        }

        override suspend fun close() {
            closed = true
        }
    }
}
