package dev.pik.coding

import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.Model
import dev.pik.coding.i18n.PikI18n
import dev.pik.coding.i18n.PikLocale
import dev.pik.coding.mcp.McpConnectionStatus
import dev.pik.coding.modes.interactive.CapabilitiesModal
import dev.pik.coding.modes.interactive.CapabilitiesSheetData
import dev.pik.coding.modes.interactive.CapabilitiesTab
import dev.pik.coding.modes.interactive.CapabilityRow
import dev.pik.coding.modes.interactive.CapabilityRowAction
import dev.pik.coding.modes.interactive.CapabilityTone
import dev.pik.coding.modes.interactive.HeaderComponent
import dev.pik.coding.modes.interactive.InteractiveMode
import dev.pik.coding.modes.interactive.InteractiveModeOptions
import dev.pik.coding.modes.interactive.InteractiveTheme
import dev.pik.coding.modes.interactive.PikThemePalettes
import dev.pik.coding.platform.InMemoryFileSystem
import dev.pik.coding.resources.SettingsManager
import dev.pik.coding.sdk.CreateAgentSessionOptions
import dev.pik.coding.sdk.createAgentSession
import dev.pik.coding.session.SessionManager
import dev.pik.mcp.protocol.JsonRpcRequest
import dev.pik.mcp.protocol.JsonRpcSuccessResponse
import dev.pik.mcp.protocol.LATEST_PROTOCOL_VERSION
import dev.pik.mcp.transport.createInMemoryTransportPair
import dev.pik.tui.core.TuiMode
import dev.pik.tui.core.VirtualTerminal
import dev.pik.tui.util.stripAnsi
import dev.pik.tui.util.visibleWidth
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class CapabilitiesPulseAndSheetTest {

    private fun apiModel(): Model = Model(
        id = "faux-sonnet",
        name = "Faux Sonnet",
        api = KnownApi.FAUX,
        provider = "anthropic",
        baseUrl = "https://faux.local",
        reasoning = true,
        contextWindow = 200_000,
        maxTokens = 8192,
    )

    private fun cliModel(): Model = Model(
        id = "claude-sonnet-4-5",
        name = "Claude CLI Sonnet",
        api = KnownApi.CLI_CLAUDE,
        provider = KnownProvider.CLAUDE_CLI,
        baseUrl = "",
        reasoning = true,
        contextWindow = 200_000,
        maxTokens = 8192,
    )

    private fun createMockMcpTransport(scope: CoroutineScope, toolName: String = "hot_tool"): dev.pik.mcp.transport.InMemoryTransport {
        val (clientT, serverT) = createInMemoryTransportPair(scope)
        serverT.onMessage { msg ->
            if (msg is JsonRpcRequest) {
                scope.launch {
                    when (msg.method) {
                        "initialize" -> serverT.send(
                            JsonRpcSuccessResponse(
                                msg.id,
                                buildJsonObject {
                                    put("protocolVersion", LATEST_PROTOCOL_VERSION)
                                    put("capabilities", buildJsonObject { put("tools", buildJsonObject {}) })
                                    put("serverInfo", buildJsonObject { put("name", "mock-mcp"); put("version", "1.0") })
                                },
                            ),
                        )
                        "tools/list" -> serverT.send(
                            JsonRpcSuccessResponse(
                                msg.id,
                                buildJsonObject {
                                    put("tools", buildJsonArray {
                                        add(buildJsonObject {
                                            put("name", toolName)
                                            put("description", "Mock tool")
                                            put("inputSchema", buildJsonObject { put("type", "object") })
                                        })
                                    })
                                },
                            ),
                        )
                        else -> serverT.send(JsonRpcSuccessResponse(msg.id, buildJsonObject {}))
                    }
                }
            }
        }
        scope.launch { serverT.start() }
        return clientT
    }

    @Test
    fun mainCanvasShowsOnlyQuietPulseWithZeroPathsAndPulseClickOpensCapabilitiesSheet() = runTest {
        val prevTheme = InteractiveTheme.current
        val prevLocale = PikI18n.locale
        try {
            InteractiveTheme.applyTheme(PikThemePalettes.DARK)
            val fs = InMemoryFileSystem("/workspace")
            fs.writeText("/workspace/AGENTS.md", "# Repo Rules\nBe concise.")
            fs.writeText(
                "/custom-agent/skills/alpha/SKILL.md",
                "---\nname: alpha\ndescription: Alpha skill\n---\nAlpha body",
            )
            fs.writeText(
                "/custom-agent/prompts/deploy.md",
                "---\ndescription: Deploy release\n---\nRun deployment",
            )
            fs.writeText(
                "/custom-agent/mcp.json",
                """{"mcpServers":{"demo":{"type":"http","url":"https://demo.local/mcp"}}}""",
            )

            val copied = mutableListOf<String>()
            val session = createAgentSession(
                CreateAgentSessionOptions(
                    cwd = "/workspace",
                    agentDir = "/custom-agent",
                    model = apiModel(),
                    noTools = true,
                    enableMcp = true,
                    sessionManager = SessionManager.inMemory("/workspace", fs),
                    settingsManager = SettingsManager.inMemory(),
                    streamFn = { _, _, _ -> error("unexpected") },
                    mcpTransportFactory = { _, _, _ -> createMockMcpTransport(this, "echo") },
                    fs = fs,
                ),
            )

            val vt = VirtualTerminal(columns = 128, rows = 30, isTty = true)
            val mode = InteractiveMode(
                session = session,
                terminal = vt,
                options = InteractiveModeOptions(
                    tuiMode = TuiMode.FULLSCREEN,
                    connectMcpOnStart = true,
                    language = "en",
                    systemLocaleProvider = { "en-US" },
                    clipboardCopy = { text -> copied += text; true },
                ),
                parentScope = this,
            )
            val uiJob = async(start = CoroutineStart.UNDISPATCHED) { mode.run() }
            advanceUntilIdle()

            // 1. Version 1 "Invisible Plumbing": main canvas has quiet pulse, intact welcome, and ZERO file paths!
            val mainScreen = vt.plainScreenText()
            val row0 = mainScreen.lineSequence().firstOrNull().orEmpty()
            assertTrue("1 skill · ● 1 mcp" in row0, "Top header row must show quiet capability pulse:\n$row0")
            assertTrue("pik" in mainScreen && "ready" in mainScreen, "Welcome banner must remain clean and intact:\n$mainScreen")
            assertFalse("MCP connected:" in mainScreen, "Startup MCP connect must not spam transcript:\n$mainScreen")
            assertFalse("/custom-agent/mcp.json" in mainScreen, "Main canvas must not show config paths:\n$mainScreen")
            assertFalse("~/.agents/skills" in mainScreen, "Main canvas must not show skill directory paths:\n$mainScreen")

            // 2. Clicking the top-right capability pulse in row 0 opens the unified Capabilities Sheet
            val pulseCol1Based = row0.indexOf("1 skill") + 2
            assertTrue(pulseCol1Based > 10, "Pulse should be positioned on right of row 0:\n$row0")
            vt.sendInput("\u001B[<0;${pulseCol1Based};1M")
            vt.sendInput("\u001B[<0;${pulseCol1Based};1m")
            advanceUntilIdle()

            val sheetOverview = vt.plainScreenText()
            assertTrue("Capabilities & Directories" in sheetOverview, "Clicking pulse must open Capabilities Sheet:\n$sheetOverview")
            assertTrue("~/.agents/skills" in sheetOverview, "Sheet must show universal ~/.agents/skills dir:\n$sheetOverview")
            assertTrue("/custom-agent/skills" in sheetOverview, "Sheet must show custom agent skills dir:\n$sheetOverview")
            assertTrue("/custom-agent/mcp.json" in sheetOverview, "Sheet must show global mcp.json path:\n$sheetOverview")
            assertTrue("AGENTS.md" in sheetOverview, "Sheet must show loaded context file:\n$sheetOverview")

            // 3. Pressing C copies the selected directory path to clipboard
            vt.sendInput("c")
            advanceUntilIdle()
            assertTrue(copied.isNotEmpty(), "Pressing C in Capabilities Sheet must copy selected path")
            assertTrue(copied.last().replace('\\', '/').endsWith("/.agents/skills"), "Expected copied global shared skills path, got: ${copied.last()}")

            // 4. Press Tab -> Skills tab -> Enter inserts `/skill:alpha ` into editor
            vt.sendInput("\t")
            advanceUntilIdle()
            val skillsTabScreen = vt.plainScreenText()
            assertTrue("alpha" in skillsTabScreen && "Alpha skill" in skillsTabScreen, "Skills tab must list loaded skills:\n$skillsTabScreen")
            vt.sendInput("\r")
            advanceUntilIdle()
            assertEquals("/skill:alpha ", mode.editor.getText())

            // 5. Open via `/env`, press '4' (Prompts & Context tab), Enter inserts `/deploy `
            mode.editor.setText("/env")
            vt.sendInput("\r")
            advanceUntilIdle()
            vt.sendInput("4")
            advanceUntilIdle()
            val promptsScreen = vt.plainScreenText()
            assertTrue("/deploy" in promptsScreen, "Prompts & Context tab must list /deploy template:\n$promptsScreen")
            vt.sendInput("\r")
            advanceUntilIdle()
            assertEquals("/deploy ", mode.editor.getText())

            mode.requestExit(0)
            assertEquals(0, uiJob.await())
            session.close()
        } finally {
            InteractiveTheme.applyTheme(prevTheme)
            PikI18n.setLocale(prevLocale)
        }
    }

    @Test
    fun capabilitiesSheetEditMcpValidatesJsonHotReloadsAndSupportsInSheetReload() = runTest {
        val prevTheme = InteractiveTheme.current
        val prevLocale = PikI18n.locale
        try {
            InteractiveTheme.applyTheme(PikThemePalettes.DARK)
            val fs = InMemoryFileSystem("/workspace")
            var nextEditorReturn: String? = null
            val seenEditorInputs = mutableListOf<String>()

            val session = createAgentSession(
                CreateAgentSessionOptions(
                    cwd = "/workspace",
                    agentDir = "/agent",
                    model = apiModel(),
                    noTools = true,
                    enableMcp = true,
                    sessionManager = SessionManager.inMemory("/workspace", fs),
                    settingsManager = SettingsManager.inMemory(),
                    streamFn = { _, _, _ -> error("unexpected") },
                    mcpTransportFactory = { _, _, _ -> createMockMcpTransport(this, "hot_tool") },
                    fs = fs,
                ),
            )
            assertNull(session.mcpManager)

            val vt = VirtualTerminal(columns = 128, rows = 30, isTty = true)
            val mode = InteractiveMode(
                session = session,
                terminal = vt,
                options = InteractiveModeOptions(
                    tuiMode = TuiMode.FULLSCREEN,
                    connectMcpOnStart = true,
                    language = "en",
                    systemLocaleProvider = { "en-US" },
                    externalEditor = { initial ->
                        seenEditorInputs += initial
                        nextEditorReturn
                    },
                ),
                parentScope = this,
            )
            val uiJob = async(start = CoroutineStart.UNDISPATCHED) { mode.run() }
            advanceUntilIdle()

            assertTrue("0 skills · 0 mcp" in vt.plainScreenText().lineSequence().firstOrNull().orEmpty())

            // Open Capabilities Sheet on MCP tab via `/mcp`
            vt.sendText("/mcp\r")
            advanceUntilIdle()
            assertTrue("Capabilities & Directories" in vt.plainScreenText())

            // 1. Press E with invalid JSON -> refused safely, file not written
            nextEditorReturn = "{ not valid json"
            vt.sendInput("e")
            advanceUntilIdle()
            assertEquals(1, seenEditorInputs.size)
            assertTrue("\"mcpServers\"" in seenEditorInputs[0], "Missing mcp.json should seed valid template in editor")
            assertFalse(fs.exists("/agent/mcp.json"), "Invalid JSON must not be written to mcp.json")
            assertTrue("Invalid JSON" in vt.plainScreenText(), "Invalid JSON warning must appear in sheet:\n${vt.plainScreenText()}")

            // 2. Press E with valid mcp.json -> written, auto hot-reloaded, connected, tools registered!
            nextEditorReturn = """{"mcpServers":{"live":{"type":"http","url":"https://live.local/mcp"}}}"""
            vt.sendInput("e")
            advanceUntilIdle()
            assertTrue(fs.exists("/agent/mcp.json"))
            val activeMgr = assertNotNull(session.mcpManager, "Saving valid mcp.json via E must hot-load McpManager")
            assertEquals(McpConnectionStatus.CONNECTED, activeMgr.getSnapshots().single().status)
            assertTrue(session.tools.any { it.name == "mcp__live__hot_tool" })
            val afterEditScreen = vt.plainScreenText()
            assertTrue("● 1 mcp" in afterEditScreen.lineSequence().firstOrNull().orEmpty(), "Header pulse must update to ● 1 mcp:\n$afterEditScreen")
            assertTrue("MCP (1/1)" in afterEditScreen, "Capabilities sheet tab must live-update to MCP (1/1):\n$afterEditScreen")

            // 3. Add a skill on disk and press R inside the open sheet -> live updates to 1 skill!
            fs.writeText(
                "/agent/skills/live-skill/SKILL.md",
                "---\nname: live-skill\ndescription: Added live\n---\nBody",
            )
            vt.sendInput("r")
            advanceUntilIdle()
            assertEquals(listOf("live-skill"), session.resources.skills.map { it.name })
            val afterReloadSheet = vt.plainScreenText()
            assertTrue("1 skill · ● 1 mcp" in afterReloadSheet.lineSequence().firstOrNull().orEmpty(), "Header pulse must live-update on R:\n$afterReloadSheet")
            assertTrue("Skills (1)" in afterReloadSheet, "Sheet Skills tab count must live-update on R:\n$afterReloadSheet")

            // Close sheet, remove MCP server, run `/reload` -> mcpManager cleared & tools removed
            vt.sendInput("\u001B")
            advanceUntilIdle()
            fs.writeText("/agent/mcp.json", """{"mcpServers":{}}""")
            vt.sendText("/reload\r")
            advanceUntilIdle()
            assertNull(session.mcpManager, "Removing all MCP servers and running /reload must clear mcpManager")
            assertFalse(session.tools.any { it.name == "mcp__live__hot_tool" })
            assertTrue("1 skill · 0 mcp" in vt.plainScreenText().lineSequence().firstOrNull().orEmpty())

            mode.requestExit(0)
            assertEquals(0, uiJob.await())
            session.close()
        } finally {
            InteractiveTheme.applyTheme(prevTheme)
            PikI18n.setLocale(prevLocale)
        }
    }

    @Test
    fun cliInheritAndUntrustedProjectMcpRenderHonestHeaderPulseAndSheetNotices() = runTest {
        val prevTheme = InteractiveTheme.current
        val prevLocale = PikI18n.locale
        try {
            InteractiveTheme.applyTheme(PikThemePalettes.DARK)
            val fs = InMemoryFileSystem("/repo")

            // 1. CLI backend with default mcpMode=INHERIT
            val cliSession = createAgentSession(
                CreateAgentSessionOptions(
                    cwd = "/repo",
                    agentDir = "/custom-agent",
                    model = cliModel(),
                    noTools = true,
                    enableMcp = true,
                    sessionManager = SessionManager.inMemory("/repo", fs),
                    settingsManager = SettingsManager.inMemory(),
                    streamFn = { _, _, _ -> error("unexpected") },
                    fs = fs,
                ),
            )
            PikI18n.withLocale(PikLocale.EN) {
                val hdr = HeaderComponent(cliSession)
                val row0 = stripAnsi(hdr.render(100).first())
                assertTrue("cli:inherit" in row0, "Header pulse must honestly show cli:inherit:\n$row0")
                assertFalse("0 mcp" in row0, "CLI inherit mode must not claim 0 local mcp:\n$row0")
            }
            cliSession.close()

            // 2. Untrusted project `.pik/mcp.json`
            fs.writeText(
                "/repo/.pik/mcp.json",
                """{"mcpServers":{"proj":{"type":"stdio","command":"echo","args":["hi"]}}}""",
            )
            val untrustedSession = createAgentSession(
                CreateAgentSessionOptions(
                    cwd = "/repo",
                    agentDir = "/custom-agent",
                    model = apiModel(),
                    noTools = true,
                    enableMcp = true,
                    sessionManager = SessionManager.inMemory("/repo", fs),
                    settingsManager = SettingsManager.inMemory(),
                    streamFn = { _, _, _ -> error("unexpected") },
                    fs = fs,
                ),
            )
            PikI18n.withLocale(PikLocale.EN) {
                val hdr = HeaderComponent(untrustedSession)
                val row0 = stripAnsi(hdr.render(100).first())
                assertTrue("⚠ mcp" in row0, "Header pulse must warn when project mcp.json is untrusted:\n$row0")
            }

            val vt = VirtualTerminal(columns = 110, rows = 28, isTty = true)
            val mode = InteractiveMode(
                session = untrustedSession,
                terminal = vt,
                options = InteractiveModeOptions(
                    tuiMode = TuiMode.FULLSCREEN,
                    connectMcpOnStart = false,
                    language = "en",
                    systemLocaleProvider = { "en-US" },
                ),
                parentScope = this,
            )
            val uiJob = async(start = CoroutineStart.UNDISPATCHED) { mode.run() }
            advanceUntilIdle()
            vt.sendText("/mcp\r")
            advanceUntilIdle()
            val sheet = vt.plainScreenText()
            assertTrue("untrusted" in sheet.lowercase(), "Capabilities sheet MCP tab must flag untrusted project mcp.json:\n$sheet")

            mode.requestExit(0)
            assertEquals(0, uiJob.await())
            untrustedSession.close()
        } finally {
            InteractiveTheme.applyTheme(prevTheme)
            PikI18n.setLocale(prevLocale)
        }
    }

    @Test
    fun headerPulseAndCapabilitiesModalNeverOverflowAcrossWidthsThemesLocalesAndLongPaths() = runTest {
        val prevTheme = InteractiveTheme.current
        val prevLocale = PikI18n.locale
        try {
            val fs = InMemoryFileSystem("/workspace")
            val longAgentDir = "C:/Users/Administrator/AppData/Roaming/very-long-company-namespace/pik-custom-agent-dir"
            val session = createAgentSession(
                CreateAgentSessionOptions(
                    cwd = "/workspace",
                    agentDir = longAgentDir,
                    model = apiModel(),
                    noTools = true,
                    enableMcp = true,
                    sessionManager = SessionManager.inMemory("/workspace", fs),
                    settingsManager = SettingsManager.inMemory(),
                    streamFn = { _, _, _ -> error("unexpected") },
                    fs = fs,
                ),
            )
            val header = HeaderComponent(session)
            val sampleData = CapabilitiesSheetData(
                skillsCount = 12,
                mcpConnected = 2,
                mcpTotal = 2,
                promptsCount = 3,
                contextCount = 1,
                globalMcpPath = "$longAgentDir/mcp.json",
                overviewRows = listOf(
                    CapabilityRow("SKILLS DIRECTORIES", "12", isHeader = true),
                    CapabilityRow(
                        primary = "$longAgentDir/skills",
                        secondary = "exists · 12",
                        badge = "[global]",
                        badgeTone = CapabilityTone.ACCENT,
                        copyPath = "$longAgentDir/skills",
                        action = CapabilityRowAction.CopyPath("$longAgentDir/skills"),
                        actionHint = "copy",
                    ),
                    CapabilityRow("MCP CONFIG FILES", "2/2", isHeader = true),
                    CapabilityRow(
                        primary = "$longAgentDir/mcp.json",
                        secondary = "exists",
                        badge = "[global]",
                        badgeTone = CapabilityTone.ACCENT,
                        copyPath = "$longAgentDir/mcp.json",
                        action = CapabilityRowAction.EditMcpConfig("$longAgentDir/mcp.json"),
                        actionHint = "edit",
                    ),
                ),
                skillsRows = emptyList(),
                mcpRows = emptyList(),
                promptsContextRows = emptyList(),
            )
            val modal = CapabilitiesModal(
                dataProvider = { sampleData },
                onAction = {},
                onEditGlobalMcp = {},
                onReload = {},
                onCopyPath = {},
                onClose = {},
            )

            val themes = listOf(
                PikThemePalettes.DARK,
                PikThemePalettes.LIGHT,
                PikThemePalettes.MINIMAL,
                PikThemePalettes.CLASSIC_BOXED,
                PikThemePalettes.GRIS_NOCTURNE,
                PikThemePalettes.GRIS_WATERCOLOR,
                PikThemePalettes.GRIS_MONOLITH,
            )

            for (locale in listOf(PikLocale.EN, PikLocale.ZH)) {
                PikI18n.setLocale(locale)
                for (theme in themes) {
                    InteractiveTheme.applyTheme(theme)
                    for (w in listOf(16, 40, 46, 76, 80, 130)) {
                        val hLines = header.render(w)
                        assertEquals(2, hLines.size, "Header must remain strictly 2 rows")
                        for (ln in hLines) {
                            assertTrue(
                                visibleWidth(ln) <= w,
                                "Header overflow theme=${theme.name} locale=$locale w=$w (got ${visibleWidth(ln)}): '${stripAnsi(ln)}'",
                            )
                        }
                    }
                    for (mw in listOf(40, 60, 76, 92)) {
                        val mLines = modal.render(mw)
                        assertTrue(mLines.isNotEmpty())
                        for (ln in mLines) {
                            assertTrue(
                                visibleWidth(ln) <= mw,
                                "CapabilitiesModal overflow theme=${theme.name} locale=$locale w=$mw (got ${visibleWidth(ln)}): '${stripAnsi(ln)}'",
                            )
                        }
                    }
                }
            }
            session.close()
        } finally {
            InteractiveTheme.applyTheme(prevTheme)
            PikI18n.setLocale(prevLocale)
        }
    }
}
