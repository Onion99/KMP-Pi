package dev.pik.coding

import dev.pik.agent.AgentToolResult
import dev.pik.agent.toAgentMessage
import dev.pik.ai.api.FauxProvider
import dev.pik.ai.auth.AuthManager
import dev.pik.ai.auth.InMemoryCredentialStore
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.BuiltInModels
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.Model
import dev.pik.ai.model.ModelRegistry
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ToolCall
import dev.pik.ai.model.ToolResultMessage
import dev.pik.ai.model.UserMessage
import dev.pik.ai.util.contentText
import dev.pik.coding.compaction.CompactionSettings
import dev.pik.coding.compaction.compactBranch
import dev.pik.coding.compaction.findActiveCompactionStartIndex
import dev.pik.coding.compaction.findCutPointIndex
import dev.pik.coding.compaction.serializeConversationForSummary
import dev.pik.coding.extensions.BeforeCompactResult
import dev.pik.coding.extensions.PikExtension
import dev.pik.coding.extensions.PikExtensionApi
import dev.pik.coding.mcp.McpConfigLoader
import dev.pik.coding.mcp.McpConnectionStatus
import dev.pik.coding.mcp.McpManager
import dev.pik.coding.platform.FileStamp
import dev.pik.coding.platform.FileSystem
import dev.pik.coding.platform.InMemoryFileSystem
import dev.pik.coding.platform.PositionedFiles
import dev.pik.coding.resources.PikSettings
import dev.pik.coding.resources.ResourceLoader
import dev.pik.coding.resources.SettingsManager
import dev.pik.coding.resources.parseFrontmatter
import dev.pik.coding.sdk.CreateAgentSessionOptions
import dev.pik.coding.sdk.createAgentSession
import dev.pik.coding.session.ContextEditReplacement
import dev.pik.coding.session.SessionManager
import dev.pik.coding.tools.GrepTool
import dev.pik.coding.tools.OutputGuard
import dev.pik.coding.tools.isAcceptableRgExitCode
import dev.pik.coding.tools.normalizeToLF
import dev.pik.mcp.config.McpHttpServerConfig
import dev.pik.mcp.protocol.JsonRpcMessage
import dev.pik.mcp.protocol.JsonRpcRequest
import dev.pik.mcp.protocol.JsonRpcSuccessResponse
import dev.pik.mcp.protocol.LATEST_PROTOCOL_VERSION
import dev.pik.mcp.transport.McpSendOptions
import dev.pik.mcp.transport.McpTransport
import dev.pik.mcp.transport.createInMemoryTransportPair
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class Cycle2CodingAgentHardeningTest {

    @Test
    fun sessionListHandlesArbitraryJsonKeyOrderNestedStringsAndChunkBoundaries() {
        val baseFs = InMemoryFileSystem("/repo")
        val dir = "/repo/sessions"
        baseFs.mkdirs(dir)

        val bigFiller = "nested \\\"type\\\":\\\"session\\\" padding ".repeat(2400) // ~80 KB > 64 KB buffer
        // 1. Valid session with reversed key order, nested "type":"session", assistant text with "role":"user",
        //    multi-chunk >64KB payload, escaped unicode key, and session_info update
        val s1 = buildString {
            appendLine("""{"type":"session","version":3,"id":"s-complex","timestamp":"2026-12-23T00:00:00Z","cwd":"/repo"}""")
            // Custom entry whose nested data has "type":"session" BEFORE top-level "type":"custom"
            appendLine("""{"id":"c1","parentId":null,"timestamp":"2026-12-23T00:00:01Z","data":{"type":"session","role":"user"},"type":"custom","customType":"meta"}""")
            // Assistant message with content BEFORE role and "message" BEFORE "type", containing "role":"user" & >64KB text
            appendLine("""{"id":"a1","parentId":"c1","timestamp":"2026-12-23T00:00:02Z","message":{"content":[{"type":"text","text":"fake \"role\":\"user\" $bigFiller"}],"role":"assistant","api":"faux","provider":"faux","model":"m","stopReason":"stop","timestamp":1},"type":"message"}""")
            // First REAL user message after the >64KB line, with "message" before "type"
            appendLine("""{"id":"u1","parentId":"a1","timestamp":"2026-12-23T00:00:03Z","message":{"content":[{"type":"text","text":"Real first user prompt"}],"role":"user","timestamp":2},"type":"message"}""")
            // Escaped unicode key fallback ("typ\u0065":"message")
            appendLine("""{"typ\u0065":"message","id":"u2","parentId":"u1","timestamp":"2026-12-23T00:00:04Z","message":{"role":"user","content":[{"type":"text","text":"Second user prompt"}],"timestamp":3}}""")
            // Session info rename (without trailing newline to test EOF finalization!)
            append("""{"id":"si1","parentId":"u2","timestamp":"2026-12-23T00:00:05Z","name":"Final Name","type":"session_info"}""")
        }
        baseFs.writeText("$dir/complex.jsonl", s1)

        // 2. Invalid session with a real top-level duplicate header must still be rejected
        val s2 = buildString {
            appendLine("""{"type":"session","version":3,"id":"s-dup","timestamp":"2026-12-23T00:00:00Z","cwd":"/repo"}""")
            appendLine("""{"id":"bad","type":"session","version":3,"timestamp":"2026-12-23T00:00:01Z","cwd":"/repo"}""")
        }
        baseFs.writeText("$dir/dup.jsonl", s2)

        // Test BOTH PositionedFiles raw-byte path (InMemoryFileSystem) AND non-PositionedFiles forEachLine fallback
        val wrappedFs = object : FileSystem by baseFs {}
        for ((label, fs) in listOf("positioned-bytes" to baseFs, "foreach-line-fallback" to wrappedFs)) {
            val list = SessionManager.list(dir, fs)
            assertEquals(1, list.size, "$label: duplicate top-level header session must be excluded")
            val info = list.single()
            assertEquals("s-complex", info.id, label)
            assertEquals(3, info.messageCount, "$label: expected 3 messages (a1, u1, u2)")
            assertEquals("Real first user prompt", info.firstMessage, "$label: assistant nested role must not hijack firstMessage")
            assertEquals("Final Name", info.name, "$label: trailing session_info without newline must be parsed")
        }
    }

    @Test
    fun resourceLoaderFrontmatterStreamingStopsEarlyAndHandlesBomCrlfAndEdgeCases() {
        val baseFs = InMemoryFileSystem("/repo")
        val longBody = (1..500).joinToString("\r\n") { "Body line $it with --- dashes inside" }
        baseFs.writeText(
            "/repo/.pik/skills/alpha/SKILL.md",
            "\uFEFF---\r\nname: alpha-skill\r\ndescription: \"Alpha: ---not-closing\"\r\ndisable-model-invocation: true\r\n---\r\n\r\n$longBody",
        )
        baseFs.writeText(
            "/repo/.pik/skills/nofm/SKILL.md",
            "# No frontmatter at all\n$longBody",
        )
        baseFs.writeText(
            "/repo/.pik/skills/unclosed/SKILL.md",
            "---\nname: broken\ndescription: never closed\n$longBody",
        )

        // 1. PositionedFiles path
        val skillsPos = ResourceLoader.loadSkills("/repo", "/agent", baseFs)
        assertEquals(1, skillsPos.size)
        assertEquals("alpha-skill", skillsPos[0].name)
        assertEquals("Alpha: ---not-closing", skillsPos[0].description)
        assertTrue(skillsPos[0].disableModelInvocation)

        // 2. Non-PositionedFiles streaming forEachLine path must stop immediately after closing ---
        val linesReadByFile = LinkedHashMap<String, Int>()
        val countingFs = object : FileSystem by baseFs {
            override fun forEachLine(path: String, action: (String) -> Boolean) {
                var count = 0
                baseFs.forEachLine(path) { line ->
                    count++
                    action(line)
                }
                linesReadByFile[path] = count
            }
        }
        val skillsStream = ResourceLoader.loadSkills("/repo", "/agent", countingFs)
        assertEquals(skillsPos, skillsStream)
        val alphaLines = linesReadByFile["/repo/.pik/skills/alpha/SKILL.md"] ?: Int.MAX_VALUE
        val nofmLines = linesReadByFile["/repo/.pik/skills/nofm/SKILL.md"] ?: Int.MAX_VALUE
        assertTrue(alphaLines <= 6, "Expected early stop after frontmatter (<=6 lines), read $alphaLines")
        assertEquals(1, nofmLines, "Expected immediate stop on line 1 when no frontmatter present")

        // 3. parseFrontmatter preserves exact body with BOM and CRLF
        val (meta, body) = parseFrontmatter("\uFEFF---\r\nname: demo\r\n---\r\n\r\nHello\r\nWorld")
        assertEquals("demo", meta["name"])
        assertEquals("Hello\nWorld", body)
    }

    @Test
    fun pikSdkApiKeyIsScopedStrictlyToTargetProviderAndNeverLeaksAcrossProviders() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val seenKeys = mutableListOf<Pair<String, String?>>()
        val openaiModel = Model("gpt-5.4", "GPT-5.4", KnownApi.FAUX, "openai", "https://faux.local")
        val anthropicModel = Model("claude-sonnet-4-6", "Claude", KnownApi.FAUX, "anthropic", "https://faux.local")
        val registry = ModelRegistry(initialModels = listOf(openaiModel, anthropicModel))
        val auth = AuthManager(credentialStore = InMemoryCredentialStore())

        val provider = FauxProvider(scope = this) { model, _, opts ->
            seenKeys += model.provider to opts.apiKey
            AssistantMessage(
                content = listOf(TextContent("ok-${model.provider}")),
                api = model.api,
                provider = model.provider,
                model = model.id,
                stopReason = StopReason.STOP,
            )
        }

        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/repo",
                agentDir = "/agent",
                provider = "openai",
                apiKey = "sk-openai-only-secret",
                modelRegistry = registry,
                authManager = auth,
                settingsManager = SettingsManager.inMemory(PikSettings(defaultProvider = "openai"), fs),
                sessionManager = SessionManager.inMemory("/repo", fs),
                noTools = true,
                enableMcp = false,
                fs = fs,
                streamFn = provider::stream,
            ),
        )

        session.prompt("hello openai")
        session.setModel(anthropicModel)
        session.prompt("hello anthropic")
        session.dispose()

        assertEquals(listOf("openai" to "sk-openai-only-secret", "anthropic" to null), seenKeys)
        assertNull(registry.getApiKeyOverride("anthropic"))

        // Also verify --model anthropic/... --api-key ... does NOT pollute defaultProvider=openai
        val reg2 = ModelRegistry(initialModels = listOf(openaiModel, anthropicModel))
        val session2 = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/repo",
                agentDir = "/agent",
                modelSpec = "anthropic/claude-sonnet-4-6",
                apiKey = "sk-ant-only",
                modelRegistry = reg2,
                authManager = auth,
                settingsManager = SettingsManager.inMemory(PikSettings(defaultProvider = "openai"), fs),
                sessionManager = SessionManager.inMemory("/repo", fs),
                noTools = true,
                enableMcp = false,
                fs = fs,
                streamFn = provider::stream,
            ),
        )
        assertNull(reg2.getApiKeyOverride("openai"), "--api-key must not leak onto settings.defaultProvider when --model targets another provider")
        assertEquals("sk-ant-only", reg2.getApiKeyOverride("anthropic"))
        session2.dispose()
    }

    @Test
    fun outputGuardMcpConfigAndSettingsUsePrivateWritesAndSanitizeTraversal() {
        val baseFs = InMemoryFileSystem("/repo")
        val privateWritePaths = mutableListOf<String>()
        val plainWritePaths = mutableListOf<String>()
        val spyFs = object : FileSystem by baseFs {
            override fun writeText(path: String, content: String) {
                plainWritePaths += path
                baseFs.writeText(path, content)
            }

            override fun writePrivateText(path: String, content: String) {
                privateWritePaths += path
                baseFs.writePrivateText(path, content)
            }
        }

        // 1. OutputGuard path traversal sanitization + writePrivateText
        val huge = AgentToolResult(content = listOf(TextContent("A".repeat(20_000))))
        val guarded = OutputGuard.guardResult("../../etc/passwd\\..\\evil", huge, spyFs, maxBytes = 4096)
        val guardedText = (guarded.content.first() as TextContent).text
        assertTrue("Full output saved to:" in guardedText)
        val spillPath = privateWritePaths.lastOrNull()
        assertNotNull(spillPath, "OutputGuard must persist spill files via writePrivateText")
        assertTrue(spillPath.startsWith("/tmp/"), "Spill file must remain under /tmp, got: $spillPath")
        assertFalse(".." in spillPath, "Spill path must not contain '..': $spillPath")

        // 2. McpConfigLoader saveServerEntry & removeServerEntry use writePrivateText
        plainWritePaths.clear()
        privateWritePaths.clear()
        val mcpPath = "/agent/mcp.json"
        McpConfigLoader.saveServerEntry(
            mcpPath,
            "secret_srv",
            buildJsonObject {
                put("type", "http")
                put("url", "https://example.com/mcp")
                put("headers", buildJsonObject { put("Authorization", "Bearer top-secret") })
            },
            spyFs,
        )
        assertTrue(mcpPath in privateWritePaths, "McpConfigLoader.saveServerEntry must use writePrivateText")
        assertTrue(plainWritePaths.isEmpty(), "McpConfigLoader.saveServerEntry must not use plain writeText")

        privateWritePaths.clear()
        assertTrue(McpConfigLoader.removeServerEntry(mcpPath, "secret_srv", spyFs))
        assertTrue(mcpPath in privateWritePaths, "McpConfigLoader.removeServerEntry must use writePrivateText")
        assertTrue(plainWritePaths.isEmpty())

        // 3. SettingsManager.saveGlobal uses writePrivateText
        privateWritePaths.clear()
        val settingsMgr = SettingsManager.load("/repo", agentDir = "/agent", fs = spyFs, includeProjectSettings = false)
        settingsMgr.setTheme("dark")
        settingsMgr.saveGlobal()
        assertTrue("/agent/settings.json" in privateWritePaths, "SettingsManager.saveGlobal must use writePrivateText")
        assertTrue(plainWritePaths.isEmpty())
    }

    @Test
    fun compactionRespectsContextEditsSplitTurnsBranchSummariesAndHookStartIndex() = runTest {
        val fs = InMemoryFileSystem("/repo")
        val sm = SessionManager.inMemory("/repo", fs)
        val model = Model("faux-c2", "Faux C2", KnownApi.FAUX, "faux", "https://faux.local")

        val uSecret = sm.appendMessage(UserMessage("TOP_SECRET_PASSWORD_12345").toAgentMessage())
        val uReplace = sm.appendMessage(UserMessage("ORIGINAL_UNEDITED_TEXT").toAgentMessage())
        sm.appendContextEdit(uSecret, replacement = null) // omitted!
        sm.appendContextEdit(uReplace, replacement = ContextEditReplacement(listOf(TextContent("SAFE_REPLACED_TEXT"))))
        sm.appendBranchSummary(fromId = uReplace, summary = "BRANCH_FINDING_KEEP_ME")

        // Single multi-tool turn that will be split when keepRecentTokens is small
        sm.appendMessage(UserMessage("Fix authentication middleware bug").toAgentMessage())
        sm.appendMessage(
            AssistantMessage(
                content = listOf(ToolCall("tc1", "read", buildJsonObject { put("path", "Auth.kt") })),
                api = model.api,
                provider = model.provider,
                model = model.id,
                stopReason = StopReason.TOOL_USE,
            ).toAgentMessage(),
        )
        sm.appendMessage(
            ToolResultMessage("tc1", "read", listOf(TextContent("auth code " + "x".repeat(400)))).toAgentMessage(),
        )
        val splitAsstId = sm.appendMessage(
            AssistantMessage(
                content = listOf(TextContent("Applying fix now " + "y".repeat(300))),
                api = model.api,
                provider = model.provider,
                model = model.id,
                stopReason = StopReason.STOP,
            ).toAgentMessage(),
        )

        var capturedPrompt = ""
        val provider = FauxProvider(scope = this) { m, ctx, _ ->
            capturedPrompt = ctx.messages.filterIsInstance<UserMessage>().joinToString("\n") { contentText(it.content) }
            AssistantMessage(
                content = listOf(TextContent("## Goal\nFix auth\n## Current Turn Context\nFixing middleware")),
                api = m.api,
                provider = m.provider,
                model = m.id,
                stopReason = StopReason.STOP,
            )
        }

        val (comp1, sys1) = compactBranch(
            branchEntries = sm.getBranch(),
            model = model,
            streamFn = provider::stream,
            settings = CompactionSettings(keepRecentTokens = 40),
        )

        assertFalse("TOP_SECRET_PASSWORD_12345" in capturedPrompt, "Omitted context_edit entry leaked into summary prompt!")
        assertFalse("ORIGINAL_UNEDITED_TEXT" in capturedPrompt, "Replaced context_edit entry sent original content!")
        assertTrue("SAFE_REPLACED_TEXT" in capturedPrompt, "Replaced context_edit content missing from summary prompt")
        assertTrue("BRANCH_FINDING_KEEP_ME" in capturedPrompt, "BranchSummaryEntry was dropped during compaction")
        assertEquals(splitAsstId, comp1.firstKeptEntryId, "Cut should land on the kept assistant message")
        assertTrue("<current_turn_prefix>" in capturedPrompt, "Split turn must delineate <current_turn_prefix>:\n$capturedPrompt")
        assertTrue("Fix authentication middleware bug" in capturedPrompt, "Split turn user request missing from prompt")

        // Verify findCutPointIndex never picks an omitted entry even if it's the only entry at start
        val onlyOmittedSm = SessionManager.inMemory("/repo", fs)
        val e1 = onlyOmittedSm.appendMessage(UserMessage("omitted").toAgentMessage())
        val e2 = onlyOmittedSm.appendMessage(UserMessage("kept").toAgentMessage())
        onlyOmittedSm.appendContextEdit(e1, replacement = null)
        val cut = findCutPointIndex(onlyOmittedSm.getBranch(), 0, keepRecentTokens = 10_000)
        assertEquals(e2, onlyOmittedSm.getBranch()[cut].id)

        // Verify 2nd compaction via customSummary extension hook uses findActiveCompactionStartIndex (not 0)
        sm.appendCompaction(
            summary = comp1.summary,
            firstKeptEntryId = comp1.firstKeptEntryId,
            tokensBefore = comp1.tokensBefore,
            details = comp1.details,
            systemMessage = sys1,
        )
        sm.appendMessage(UserMessage("Follow-up after compaction 1").toAgentMessage())
        val expectedStartIdx = findActiveCompactionStartIndex(sm.getBranch())
        assertTrue(expectedStartIdx > 0, "Expected active start index > 0 after first compaction")

        val customHookExt = object : PikExtension {
            override val name = "custom-compact"
            override fun register(api: PikExtensionApi) {
                api.onBeforeCompact { BeforeCompactResult(customSummary = "Hook summary round 2") }
            }
        }
        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/repo",
                agentDir = "/agent",
                model = model,
                noTools = true,
                enableMcp = false,
                extensions = listOf(customHookExt),
                sessionManager = sm,
                settingsManager = SettingsManager.inMemory(
                    PikSettings(compaction = CompactionSettings(keepRecentTokens = 50_000)),
                    fs,
                ),
                fs = fs,
                streamFn = provider::stream,
            ),
        )
        val comp2 = session.compact()
        val branchAfter = sm.getBranch()
        val keptIdx2 = branchAfter.indexOfFirst { it.id == comp2.firstKeptEntryId }
        assertTrue(
            keptIdx2 >= expectedStartIdx,
            "2nd customSummary compaction must not rewind firstKeptEntryId ($keptIdx2) before active start ($expectedStartIdx)",
        )
        session.dispose()

        // Verify serializeConversationForSummary enforces maxChars even on a single huge message
        val serialized = serializeConversationForSummary(
            listOf(UserMessage("Z".repeat(50_000)).toAgentMessage()),
            maxChars = 1000,
        )
        assertTrue(serialized.length <= 1050, "Expected bounded summary input (<=1050 chars), got ${serialized.length}")
    }

    @Test
    fun mcpManagerCloseAllAndSupersedingConnectCloseInFlightTransportsWithoutLeaks() = runTest {
        val gate1 = CompletableDeferred<Unit>()
        var closed1 = 0
        val gatedTransport1 = object : McpTransport {
            override suspend fun start() {
                gate1.await()
            }
            override suspend fun send(message: JsonRpcMessage, options: McpSendOptions) {}
            override suspend fun close() { closed1++ }
            override fun onMessage(listener: (JsonRpcMessage) -> Unit): () -> Unit = {}
            override fun onError(listener: (Throwable) -> Unit): () -> Unit = {}
            override fun onClose(listener: () -> Unit): () -> Unit = {}
        }

        // Case A: closeAll() called while connectServer() is suspended in transport.start()
        val mgrA = McpManager(
            cwd = "/repo",
            initialServers = mapOf("srv" to McpHttpServerConfig(url = "https://example.com/mcp")),
            fs = InMemoryFileSystem("/repo"),
            transportFactory = { _, _, _ -> gatedTransport1 },
            scope = this,
        )
        val connectJobA = async(start = CoroutineStart.UNDISPATCHED) { mgrA.connectServer("srv") }
        mgrA.closeAll()
        assertTrue(closed1 >= 1, "closeAll() must immediately close in-flight transport")
        gate1.complete(Unit)
        val snapA = connectJobA.await()
        assertTrue(snapA.status != McpConnectionStatus.CONNECTED, "Closed manager must never transition to CONNECTED")
        assertEquals(0, mgrA.getStatusCounts().first)

        // Case B: superseding connectServer() closes the previous in-flight transport
        val gateB1 = CompletableDeferred<Unit>()
        var closedB1 = 0
        var calls = 0
        val (clientT2, serverT2) = createInMemoryTransportPair(this)
        serverT2.onMessage { msg ->
            if (msg is JsonRpcRequest) {
                launch {
                    val payload = when (msg.method) {
                        "initialize" -> buildJsonObject {
                            put("protocolVersion", LATEST_PROTOCOL_VERSION)
                            put("capabilities", buildJsonObject { put("tools", buildJsonObject {}) })
                            put("serverInfo", buildJsonObject { put("name", "srv2"); put("version", "1.0") })
                        }
                        "tools/list" -> buildJsonObject { put("tools", buildJsonArray {}) }
                        else -> buildJsonObject {}
                    }
                    serverT2.send(JsonRpcSuccessResponse(msg.id, payload))
                }
            }
        }
        launch { serverT2.start() }

        val mgrB = McpManager(
            cwd = "/repo",
            initialServers = mapOf("srv" to McpHttpServerConfig(url = "https://example.com/mcp")),
            fs = InMemoryFileSystem("/repo"),
            transportFactory = { _, _, _ ->
                calls++
                if (calls == 1) {
                    object : McpTransport {
                        override suspend fun start() { gateB1.await() }
                        override suspend fun send(message: JsonRpcMessage, options: McpSendOptions) {}
                        override suspend fun close() { closedB1++ }
                        override fun onMessage(listener: (JsonRpcMessage) -> Unit): () -> Unit = {}
                        override fun onError(listener: (Throwable) -> Unit): () -> Unit = {}
                        override fun onClose(listener: () -> Unit): () -> Unit = {}
                    }
                } else {
                    clientT2
                }
            },
            scope = this,
        )
        val firstJob = async(start = CoroutineStart.UNDISPATCHED) { mgrB.connectServer("srv") }
        val secondSnap = mgrB.connectServer("srv")
        assertEquals(McpConnectionStatus.CONNECTED, secondSnap.status)
        assertTrue(closedB1 >= 1, "Superseding connectServer must close previous in-flight transport")
        gateB1.complete(Unit)
        val firstSnap = firstJob.await()
        assertEquals(McpConnectionStatus.CLOSED, firstSnap.status)
        assertEquals(1, mgrB.getStatusCounts().first)
        mgrB.closeAll()
    }

    @Test
    fun grepRgExitCode2ClassificationCrlfRegexAndNormalizeToLfWork() = runTest {
        assertTrue(isAcceptableRgExitCode(exitCode = 0, matchCount = 1, sawSummary = true))
        assertTrue(isAcceptableRgExitCode(exitCode = 1, matchCount = 0, sawSummary = true))
        assertTrue(isAcceptableRgExitCode(exitCode = 2, matchCount = 2, sawSummary = false))
        assertTrue(isAcceptableRgExitCode(exitCode = 2, matchCount = 0, sawSummary = true))
        assertFalse(isAcceptableRgExitCode(exitCode = 2, matchCount = 0, sawSummary = false))
        assertFalse(isAcceptableRgExitCode(exitCode = 127, matchCount = 0, sawSummary = false))

        // normalizeToLF single-pass behavior & zero-copy fast path
        val lfOnly = "alpha\nbeta\ngamma"
        assertSame(lfOnly, normalizeToLF(lfOnly))
        assertEquals("a\nb\nc\nd\n", normalizeToLF("a\r\nb\rc\r\nd\r"))

        // GrepTool on CRLF files with both non-anchored and $-anchored regexes
        val fs = InMemoryFileSystem("/repo")
        fs.writeText("/repo/sample.kt", "fun alpha() = 1\r\nfun betaEnd() = 42\r\nfun gamma() = 3\r\n")
        val grep = GrepTool("/repo", fs)

        val nonAnchored = grep.execute("g1", buildJsonObject { put("pattern", "fun beta\\w+\\(\\)") }) {}
        assertTrue("sample.kt:2:" in (nonAnchored.content.single() as TextContent).text)

        val dollarAnchored = grep.execute("g2", buildJsonObject { put("pattern", "= 42$") }) {}
        assertTrue("sample.kt:2:" in (dollarAnchored.content.single() as TextContent).text)
    }

    @Test
    fun followUpAndSkillCommandExpandWithAnyWhitespace() = runTest {
        val fs = InMemoryFileSystem("/repo")
        fs.writeText(
            "/repo/.pik/skills/demo/SKILL.md",
            "---\nname: demo\ndescription: Demo skill\n---\nFollow demo steps.",
        )
        val model = Model("faux-s", "Faux S", KnownApi.FAUX, "faux", "https://faux.local")
        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/repo",
                agentDir = "/agent",
                model = model,
                noTools = true,
                enableMcp = false,
                sessionManager = SessionManager.inMemory("/repo", fs),
                settingsManager = SettingsManager.inMemory(),
                fs = fs,
                streamFn = { _, _, _ -> error("unused") },
            ),
        )
        session.followUp("/skill:demo\textra context")
        val (_, followUps) = session.clearQueue()
        assertEquals(1, followUps.size)
        assertTrue("Follow demo steps." in followUps[0], "followUp must expand /skill: commands with tab/newline whitespace")
        assertTrue("extra context" in followUps[0])
        session.dispose()
    }

    @Test
    fun sessionListShortChunkEndingOnNewlineDoesNotCorruptNextLine() {
        val baseFs = InMemoryFileSystem("/repo")
        val dir = "/repo/shortchunk"
        baseFs.mkdirs(dir)
        val header = """{"type":"session","version":3,"id":"s-short","timestamp":"2026-12-23T00:00:00Z","cwd":"/repo"}"""
        val userLine = """{"type":"message","id":"u1","parentId":null,"timestamp":"2026-12-23T00:00:01Z","message":{"role":"user","content":[{"type":"text","text":"Exact user prompt after short chunk"}],"timestamp":1}}"""
        val infoLine = """{"type":"session_info","id":"si1","parentId":"u1","timestamp":"2026-12-23T00:00:02Z","name":"Short Chunk Title"}"""
        val fullBytes = "$header\n$userLine\n$infoLine\n".encodeToByteArray()
        val headerChunkLen = header.encodeToByteArray().size + 1 // ends EXACTLY on '\n'
        val userChunkLen = userLine.encodeToByteArray().size + 1 // larger than headerChunkLen, also ends on '\n'
        val path = "$dir/short.jsonl"
        baseFs.writeBytes(path, fullBytes)

        // PositionedFiles delivering alternating short->long chunks where '\n' lands on the last byte of chunk 1.
        // Without resetting lineStartInBuf=0 when lineStartOffset==filePos, chunk 2 decodes buf[headerChunkLen..end]
        // and silently corrupts userLine/infoLine.
        val shortChunkFs = object : FileSystem by baseFs, PositionedFiles {
            override fun stamp(path: String): FileStamp = baseFs.positioned.stamp(path)
            override fun readChunks(path: String, offset: Long, buffer: ByteArray, consume: (Int) -> Boolean) {
                val data = baseFs.readBytes(path)
                val plan = intArrayOf(headerChunkLen, userChunkLen, data.size)
                var pos = offset.toInt().coerceAtMost(data.size)
                var step = 0
                while (pos < data.size) {
                    val limit = if (offset == 0L && step < plan.size) plan[step++] else buffer.size
                    val n = minOf(limit, buffer.size, data.size - pos)
                    data.copyInto(buffer, 0, pos, pos + n)
                    if (!consume(n)) break
                    pos += n
                }
            }
        }

        val list = SessionManager.list(dir, shortChunkFs)
        assertEquals(1, list.size)
        val info = list.single()
        assertEquals("s-short", info.id)
        assertEquals(1, info.messageCount)
        assertEquals("Exact user prompt after short chunk", info.firstMessage)
        assertEquals("Short Chunk Title", info.name)
    }

    @Test
    fun pikSdkApiKeyHonorsSettingsDefaultProviderWithoutDoubleRegisteringEarlierEnvProvider() = runTest {
        val fs = InMemoryFileSystem("/repo")
        // Put anthropic BEFORE openai (mirrors BuiltInModels order) and mark anthropic configured via auth.
        val anthropicModel = Model("claude-sonnet-4-6", "Claude", KnownApi.FAUX, "anthropic", "https://faux.local")
        val openaiModel = Model("gpt-5.4", "GPT-5.4", KnownApi.FAUX, "openai", "https://faux.local")
        val registry = ModelRegistry(initialModels = listOf(anthropicModel, openaiModel))
        registry.setAuthAvailabilityChecker { it == "anthropic" }
        val auth = AuthManager(credentialStore = InMemoryCredentialStore())

        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/repo",
                agentDir = "/agent",
                apiKey = "sk-openai-default-provider",
                modelRegistry = registry,
                authManager = auth,
                settingsManager = SettingsManager.inMemory(PikSettings(defaultProvider = "openai"), fs),
                sessionManager = SessionManager.inMemory("/repo", fs),
                noTools = true,
                enableMcp = false,
                fs = fs,
                streamFn = { _, _, _ -> error("unused") },
            ),
        )
        assertEquals("openai", session.model.provider, "settings.defaultProvider must win over earlier env provider when --api-key is passed")
        assertEquals("sk-openai-default-provider", registry.getApiKeyOverride("openai"))
        assertNull(registry.getApiKeyOverride("anthropic"), "--api-key must not be registered onto anthropic")
        session.dispose()
    }

    @Test
    fun mcpManagerCancellationRunsSuspendingTransportCloseUnderNonCancellable() = runTest {
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        var closedAfterYield = 0
        val suspendingCloseTransport = object : McpTransport {
            override suspend fun start() {
                started.complete(Unit)
                gate.await()
            }
            override suspend fun send(message: JsonRpcMessage, options: McpSendOptions) {}
            override suspend fun close() {
                // Suspending cleanup fails immediately if called in a cancelled context without NonCancellable.
                yield()
                closedAfterYield++
            }
            override fun onMessage(listener: (JsonRpcMessage) -> Unit): () -> Unit = {}
            override fun onError(listener: (Throwable) -> Unit): () -> Unit = {}
            override fun onClose(listener: () -> Unit): () -> Unit = {}
        }

        val mgr = McpManager(
            cwd = "/repo",
            initialServers = mapOf("srv" to McpHttpServerConfig(url = "https://example.com/mcp")),
            fs = InMemoryFileSystem("/repo"),
            transportFactory = { _, _, _ -> suspendingCloseTransport },
            scope = this,
        )
        val job = launch(start = CoroutineStart.UNDISPATCHED) { mgr.connectServer("srv") }
        started.await()
        job.cancelAndJoin()
        assertTrue(closedAfterYield >= 1, "Suspending transport.close() must complete under NonCancellable on cancellation")
        mgr.closeAll()
    }

    @Test
    fun serializeConversationForSummaryStopsImmediatelyWhenBudgetExhausted() {
        val msgs = (1..200).map { i ->
            UserMessage("Turn $i payload text abcdef").toAgentMessage()
        }
        val out = serializeConversationForSummary(msgs, maxChars = 120)
        assertTrue(out.length <= 220, "Summary input must stay strictly near maxChars budget, got ${out.length}")
        assertTrue("...[earlier transcript truncated to fit summarization budget]" in out)
    }
}
