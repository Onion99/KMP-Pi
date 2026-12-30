package dev.pik.coding

import dev.pik.ai.api.FauxProvider
import dev.pik.ai.auth.ApiKeyCredential
import dev.pik.ai.auth.AuthEvent
import dev.pik.ai.auth.AuthInteraction
import dev.pik.ai.auth.AuthManager
import dev.pik.ai.auth.AuthPrompt
import dev.pik.ai.auth.InMemoryCredentialStore
import dev.pik.ai.auth.LoginOptions
import dev.pik.ai.auth.ModelAuth
import dev.pik.ai.auth.OAuthAuthHandler
import dev.pik.ai.auth.OAuthCredential
import dev.pik.ai.auth.ProviderAuthDefinition
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.Model
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.coding.extensions.ExtensionCommand
import dev.pik.coding.extensions.ExtensionUiNotifyLevel
import dev.pik.coding.extensions.PikExtension
import dev.pik.coding.extensions.PikExtensionApi
import dev.pik.coding.modes.interactive.ConfirmModal
import dev.pik.coding.modes.interactive.InteractiveLoginModal
import dev.pik.coding.modes.interactive.InteractiveMode
import dev.pik.coding.modes.interactive.InteractiveModeOptions
import dev.pik.coding.modes.interactive.InteractiveTheme
import dev.pik.coding.modes.interactive.PikThemePalettes
import dev.pik.coding.modes.interactive.TextInputModal
import dev.pik.coding.modes.runRpcMode
import dev.pik.coding.platform.InMemoryFileSystem
import dev.pik.coding.resources.SettingsManager
import dev.pik.coding.sdk.CreateAgentSessionOptions
import dev.pik.coding.sdk.createAgentSession
import dev.pik.coding.session.SessionManager
import dev.pik.tui.core.TuiMode
import dev.pik.tui.core.VirtualTerminal
import dev.pik.tui.util.visibleWidth
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class Cycle6CodingAgentHardeningTest {

    private fun testModel(id: String = "gpt-5.4", provider: String = "openai"): Model = Model(
        id = id,
        name = id,
        api = KnownApi.FAUX,
        provider = provider,
        baseUrl = "https://faux.local",
        reasoning = true,
        contextWindow = 128_000,
        maxTokens = 8192,
    )

    @Test
    fun rpcModeExtensionUiBridgeHandlesDialogsNotificationsAndEofCancellation() = runTest {
        val fs = InMemoryFileSystem("/workspace")
        val ext = object : PikExtension {
            override val name: String = "ui-test-ext"
            override fun register(api: PikExtensionApi) {
                api.registerCommand(
                    ExtensionCommand("wizard", "Interactive UI wizard") { _, ctx ->
                        assertTrue(ctx.ui.hasUi)
                        ctx.ui.notify("Starting wizard", ExtensionUiNotifyLevel.INFO)
                        ctx.ui.setStatus("wizard", "running")
                        ctx.ui.setWidget("w1", listOf("line1", "line2"))
                        ctx.ui.setTitle("Wizard Title")
                        ctx.ui.setEditorText("prefilled draft")
                        val confirmed = ctx.ui.confirm("Deploy?", "Ship release v2?")
                        val env = ctx.ui.select("Target Env", listOf("staging", "prod"))
                        val note = ctx.ui.input("Release Note", placeholder = "Optional note")
                        val cancelledConfirm = ctx.ui.confirm("Danger?", "Delete db?")
                        "confirmed=$confirmed env=$env note=$note danger=$cancelledConfirm"
                    },
                )
                api.registerCommand(
                    ExtensionCommand("hang_until_eof", "Wait for confirm") { _, ctx ->
                        val ok = ctx.ui.confirm("Wait", "Never answered")
                        "eof_ok=$ok"
                    },
                )
            }
        }
        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/workspace",
                agentDir = "/agent",
                model = testModel(),
                noTools = true,
                enableMcp = false,
                extensions = listOf(ext),
                sessionManager = SessionManager.inMemory("/workspace", fs),
                settingsManager = SettingsManager.inMemory(),
                fs = fs,
                streamFn = { _, _, _ -> error("unexpected") },
            ),
        )

        val stdin = Channel<String>(Channel.UNLIMITED)
        val emitted = mutableListOf<JsonObject>()
        val rpcJob = launch {
            runRpcMode(
                session = session,
                readLine = { stdin.receiveCatching().getOrNull() },
                writeLine = { line ->
                    val obj = PikAiJson.parseToJsonElement(line).jsonObject
                    emitted += obj
                    if (obj["type"]?.jsonPrimitive?.contentOrNull == "extension_ui_request") {
                        val reqId = obj["id"]!!.jsonPrimitive.content
                        val method = obj["method"]!!.jsonPrimitive.content
                        val title = obj["title"]?.jsonPrimitive?.contentOrNull
                        when (method) {
                            "confirm" -> when (title) {
                                "Deploy?" -> stdin.trySend("""{"type":"extension_ui_response","id":"$reqId","confirmed":true}""")
                                "Danger?" -> stdin.trySend("""{"type":"extension_ui_response","id":"$reqId","cancelled":true}""")
                                "Wait" -> stdin.close() // EOF must cancel pending dialog cleanly!
                            }
                            "select" -> stdin.trySend("""{"type":"extension_ui_response","id":"$reqId","value":"prod"}""")
                            "input" -> stdin.trySend("""{"type":"extension_ui_response","id":"$reqId","value":"all green"}""")
                        }
                    }
                },
            )
        }

        stdin.send("""{"id":"c1","type":"run_extension_command","name":"wizard","args":""}""")
        advanceUntilIdle()
        val wizardResp = emitted.firstOrNull {
            it["type"]?.jsonPrimitive?.contentOrNull == "response" &&
                it["id"]?.jsonPrimitive?.contentOrNull == "c1"
        }
        assertNotNull(wizardResp, "Expected RPC response for wizard extension command")
        assertTrue(wizardResp["success"]?.jsonPrimitive?.booleanOrNull == true)
        assertEquals(
            "confirmed=true env=prod note=all green danger=false",
            wizardResp["data"]?.jsonObject?.get("output")?.jsonPrimitive?.contentOrNull,
        )

        // Verify fire-and-forget UI events emitted properly
        val uiMethods = emitted
            .filter { it["type"]?.jsonPrimitive?.contentOrNull == "extension_ui_request" }
            .mapNotNull { it["method"]?.jsonPrimitive?.contentOrNull }
        assertTrue("notify" in uiMethods && "setStatus" in uiMethods && "setWidget" in uiMethods && "setTitle" in uiMethods && "setEditorText" in uiMethods)

        // Now trigger dialog that hits stdin EOF -> must complete cleanly without deadlock!
        stdin.send("""{"id":"c2","type":"run_extension_command","name":"hang_until_eof","args":""}""")
        rpcJob.join()
        val eofResp = emitted.firstOrNull {
            it["type"]?.jsonPrimitive?.contentOrNull == "response" &&
                it["id"]?.jsonPrimitive?.contentOrNull == "c2"
        }
        assertNotNull(eofResp)
        assertEquals("eof_ok=false", eofResp["data"]?.jsonObject?.get("output")?.jsonPrimitive?.contentOrNull)
        assertFalse(session.uiContext.hasUi, "RPC mode must restore previous uiContext on exit")
        session.dispose()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun interactiveModeFullscreenMouseDragSelectionCopiesViaNativeAndOsc52AndClampsSplitPane() = runTest {
        val fs = InMemoryFileSystem("/workspace")
        val provider = FauxProvider(scope = this) { m, _, _ ->
            AssistantMessage(
                content = listOf(TextContent("ALPHA_COPY_TARGET_12345")),
                api = m.api,
                provider = m.provider,
                model = m.id,
                stopReason = StopReason.STOP,
            )
        }
        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/workspace",
                agentDir = "/agent",
                model = testModel(),
                noTools = true,
                enableMcp = false,
                sessionManager = SessionManager.inMemory("/workspace", fs),
                settingsManager = SettingsManager.inMemory(),
                fs = fs,
                streamFn = { m, c, o -> provider.stream(m, c, o) },
            ),
        )

        val copiedNative = mutableListOf<String>()
        val vt = VirtualTerminal(columns = 126, rows = 28, isTty = true)
        val mode = InteractiveMode(
            session = session,
            terminal = vt,
            options = InteractiveModeOptions(
                tuiMode = TuiMode.FULLSCREEN,
                connectMcpOnStart = false,
                clipboardCopy = { txt -> copiedNative += txt; true },
            ),
            parentScope = this,
        )
        val uiJob = async { mode.run() }
        advanceUntilIdle()

        // Generate an assistant message so known text is rendered in the left conversation pane
        vt.sendText("hello\r")
        advanceUntilIdle()

        val plainLines = vt.plainScreenText().lines()
        val targetRowIdx = plainLines.indexOfFirst { "ALPHA_COPY_TARGET_12345" in it }
        assertTrue(targetRowIdx >= 0, "Expected assistant text on screen:\n${vt.plainScreenText()}")
        val startCol = plainLines[targetRowIdx].indexOf("ALPHA_COPY_TARGET_12345")
        val endCol = startCol + "ALPHA_COPY_TARGET_12345".length - 1

        // SGR mouse press -> drag past split divider (col 120!) -> release: pane clamp must keep ONLY left pane!
        val r1 = targetRowIdx + 1
        vt.sendInput("\u001B[<0;${startCol + 1};${r1}M")
        vt.sendInput("\u001B[<32;120;${r1}M")
        vt.sendInput("\u001B[<0;${endCol + 1};${r1}m")
        advanceUntilIdle()

        assertEquals(1, copiedNative.size)
        assertEquals("ALPHA_COPY_TARGET_12345", copiedNative.single())
        assertTrue(vt.writes.any { "\u001B]52;c;" in it }, "Selection copy must also emit OSC 52 clipboard sequence")
        assertNotNull(mode.tui.getSelection())

        // Esc clears active selection cleanly
        vt.sendInput("\u001B")
        advanceUntilIdle()
        assertNull(mode.tui.getSelection())

        // /copy also works via OSC 52 even when native clipboard returns false
        val vtOscOnly = VirtualTerminal(columns = 100, rows = 24, isTty = true)
        val modeOsc = InteractiveMode(
            session = session,
            terminal = vtOscOnly,
            options = InteractiveModeOptions(
                tuiMode = TuiMode.FULLSCREEN,
                connectMcpOnStart = false,
                clipboardCopy = { false },
            ),
            parentScope = this,
        )
        val uiJob2 = async { modeOsc.run() }
        advanceUntilIdle()
        vtOscOnly.sendText("/copy\r")
        advanceUntilIdle()
        assertTrue(vtOscOnly.writes.any { "\u001B]52;c;" in it }, "/copy must fall back to OSC 52 when native clipboard fails")
        assertTrue("Copied last assistant response" in vtOscOnly.plainScreenText())

        modeOsc.requestExit(0)
        assertEquals(0, uiJob2.await())
        mode.requestExit(0)
        assertEquals(0, uiJob.await())
        session.dispose()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun interactiveModeLoginLogoutAndExtensionUiModalsWorkEndToEnd() = runTest {
        val fs = InMemoryFileSystem("/workspace")
        val credStore = InMemoryCredentialStore()
        val deviceGate = CompletableDeferred<Unit>()
        val mockOAuth = object : OAuthAuthHandler {
            override val name: String = "Mock OAuth"
            override suspend fun login(interaction: AuthInteraction, options: LoginOptions): OAuthCredential {
                interaction.notify(AuthEvent.DeviceCode(userCode = "ABCD-9999", verificationUri = "https://auth.example/device"))
                interaction.notify(AuthEvent.Progress("Waiting for code confirmation..."))
                deviceGate.await()
                val manual = interaction.prompt(AuthPrompt.ManualCode("Paste callback code", placeholder = "code"))
                return OAuthCredential(
                    access = "tok-$manual",
                    refresh = "ref-1",
                    expires = Long.MAX_VALUE / 2,
                )
            }
            override suspend fun refresh(credential: OAuthCredential): OAuthCredential = credential
            override suspend fun toAuth(credential: OAuthCredential): ModelAuth = ModelAuth(apiKey = credential.access)
        }
        val providers = AuthManager.defaultProviderAuthDefinitions().map { def ->
            if (def.id == "openai-codex") ProviderAuthDefinition(id = def.id, name = def.name, oauth = mockOAuth) else def
        }
        val authManager = AuthManager(credentialStore = credStore, providers = providers)

        val extResults = mutableListOf<String>()
        val uiExt = object : PikExtension {
            override val name: String = "tui-ui-ext"
            override fun register(api: PikExtensionApi) {
                api.registerCommand(
                    ExtensionCommand("askme", "Test TUI extension UI") { _, ctx ->
                        val ok = ctx.ui.confirm("Approve", "Proceed with action?")
                        val picked = ctx.ui.select("Pick Fruit", listOf("apple", "banana"))
                        val typed = ctx.ui.input("Enter Name", placeholder = "name")
                        ctx.ui.notify("All done!", ExtensionUiNotifyLevel.INFO)
                        val summary = "ok=$ok picked=$picked typed=$typed"
                        extResults += summary
                        summary
                    },
                )
            }
        }

        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/workspace",
                agentDir = "/agent",
                model = testModel(),
                noTools = true,
                enableMcp = false,
                authManager = authManager,
                extensions = listOf(uiExt),
                sessionManager = SessionManager.inMemory("/workspace", fs),
                settingsManager = SettingsManager.inMemory(),
                fs = fs,
                streamFn = { _, _, _ -> error("unexpected") },
            ),
        )

        val copied = mutableListOf<String>()
        val vt = VirtualTerminal(columns = 116, rows = 28, isTty = true)
        val mode = InteractiveMode(
            session = session,
            terminal = vt,
            options = InteractiveModeOptions(
                tuiMode = TuiMode.FULLSCREEN,
                connectMcpOnStart = false,
                clipboardCopy = { copied += it; true },
            ),
            parentScope = this,
        )
        val uiJob = async { mode.run() }
        advanceUntilIdle()

        // 1. In-TUI /login anthropic (API key masked secret input)
        vt.sendText("/login anthropic\r")
        advanceUntilIdle()
        assertTrue("Login · Anthropic" in vt.plainScreenText())
        vt.sendText("sk-ant-super-secret-42")
        advanceUntilIdle()
        val screenWhileTypingSecret = vt.plainScreenText()
        assertFalse("sk-ant-super-secret-42" in screenWhileTypingSecret, "Secret key must NEVER render in plaintext")
        assertTrue("••••" in screenWhileTypingSecret, "Secret key must render masked")
        vt.sendInput("\r")
        advanceUntilIdle()
        val storedAnt = credStore.read("anthropic") as? ApiKeyCredential
        assertEquals("sk-ant-super-secret-42", storedAnt?.key)

        // 2. In-TUI /login openai-codex (OAuth Device Code + Copy Code + ManualCode prompt)
        vt.sendText("/login codex\r")
        advanceUntilIdle()
        assertTrue("ABCD-9999" in vt.plainScreenText())
        assertTrue("https://auth.example/device" in vt.plainScreenText())
        vt.sendInput("c") // copy device code
        advanceUntilIdle()
        assertEquals("ABCD-9999", copied.lastOrNull())
        deviceGate.complete(Unit)
        advanceUntilIdle()
        vt.sendText("xyz789\r")
        advanceUntilIdle()
        val storedCodex = credStore.read("openai-codex") as? OAuthCredential
        assertEquals("tok-xyz789", storedCodex?.access)

        // 3. In-TUI /logout anthropic removes stored credential
        vt.sendText("/logout anthropic\r")
        advanceUntilIdle()
        assertNull(credStore.read("anthropic"))

        // 4. InteractiveExtensionUiContext modals via extension command `/askme`
        vt.sendText("/askme\r")
        advanceUntilIdle()
        assertTrue("Proceed with action?" in vt.plainScreenText())
        vt.sendInput("y") // confirm = true
        advanceUntilIdle()
        assertTrue("Pick Fruit" in vt.plainScreenText())
        vt.sendInput("\u001B[B") // down -> banana
        vt.sendInput("\r")
        advanceUntilIdle()
        assertTrue("Enter Name" in vt.plainScreenText())
        vt.sendText("PiUser\r")
        advanceUntilIdle()
        assertEquals(listOf("ok=true picked=banana typed=PiUser"), extResults)

        mode.requestExit(0)
        assertEquals(0, uiJob.await())
        session.dispose()
    }

    @Test
    fun cycle6NewModalsRespectWidthBoundsAcrossAllThemesAndNarrowViewports() {
        val prev = InteractiveTheme.current
        try {
            val themes = listOf(PikThemePalettes.DARK, PikThemePalettes.LIGHT, PikThemePalettes.MINIMAL)
            val widths = listOf(36, 48, 72, 100)
            for (theme in themes) {
                InteractiveTheme.applyTheme(theme)
                val confirm = ConfirmModal("Deploy production build to us-central1 cluster right now?", onResult = {})
                val input = TextInputModal("Enter your API key for provider authentication", placeholder = "sk-...", secret = true, onSubmit = {}, onCancel = {})
                input.handleInput("sk-test-1234567890")
                val login = InteractiveLoginModal(
                    providerId = "openai-codex",
                    providerName = "OpenAI Codex",
                    spinnerGlyphProvider = { "⠹" },
                    onCopyText = { true },
                    onCancel = {},
                )
                login.onAuthEvent(AuthEvent.DeviceCode("WXYZ-1234", "https://auth.openai.com/codex/device/verify"))
                for (w in widths) {
                    for (comp in listOf(confirm, input, login)) {
                        val lines = comp.render(w)
                        assertTrue(lines.isNotEmpty())
                        for (line in lines) {
                            assertTrue(
                                visibleWidth(line) <= w,
                                "${comp::class.simpleName} overflowed width $w in theme ${theme.name}: ${visibleWidth(line)}",
                            )
                        }
                    }
                }
            }
        } finally {
            InteractiveTheme.applyTheme(prev)
        }
    }

    @Test
    fun rpcModeExtensionUiBridgeSurvivesMalformedResponsesConcurrentRequestsAndAbort() = runTest {
        val fs = InMemoryFileSystem("/workspace")
        val ext = object : PikExtension {
            override val name: String = "rpc-stress-ext"
            override fun register(api: PikExtensionApi) {
                api.registerCommand(
                    ExtensionCommand("malformed_check", "Check malformed responses") { _, ctx ->
                        val c = ctx.ui.confirm("C", "Confirm?")
                        val s = ctx.ui.select("S", listOf("a", "b"))
                        val e = ctx.ui.editor("E", prefill = "draft")
                        "c=$c s=$s e=$e"
                    },
                )
                api.registerCommand(
                    ExtensionCommand("wait_abort", "Wait until aborted") { _, ctx ->
                        val ok = ctx.ui.confirm("WaitAbort", "Hold")
                        "ok=$ok"
                    },
                )
            }
        }
        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/workspace",
                agentDir = "/agent",
                model = testModel(),
                noTools = true,
                enableMcp = false,
                extensions = listOf(ext),
                sessionManager = SessionManager.inMemory("/workspace", fs),
                settingsManager = SettingsManager.inMemory(),
                fs = fs,
                streamFn = { _, _, _ -> error("unexpected") },
            ),
        )

        val stdin = Channel<String>(Channel.UNLIMITED)
        val emitted = mutableListOf<JsonObject>()
        val rpcJob = launch {
            runRpcMode(
                session = session,
                readLine = { stdin.receiveCatching().getOrNull() },
                writeLine = { line ->
                    val obj = PikAiJson.parseToJsonElement(line).jsonObject
                    emitted += obj
                    if (obj["type"]?.jsonPrimitive?.contentOrNull == "extension_ui_request") {
                        val reqId = obj["id"]!!.jsonPrimitive.content
                        val method = obj["method"]!!.jsonPrimitive.content
                        val title = obj["title"]?.jsonPrimitive?.contentOrNull
                        when (method) {
                            "confirm" -> if (title == "C") {
                                // Malformed non-primitive types must NOT crash RPC with IllegalArgumentException
                                stdin.trySend("""{"type":"extension_ui_response","id":"$reqId","confirmed":{"bad":true},"cancelled":[]}""")
                            } else if (title == "WaitAbort") {
                                stdin.trySend("""{"id":"ab1","type":"abort"}""")
                            }
                            "select" -> stdin.trySend("""{"type":"extension_ui_response","id":"$reqId","value":{"nested":1}}""")
                            "editor" -> stdin.trySend("""{"type":"extension_ui_response","id":"$reqId","value":"edited body"}""")
                        }
                    }
                },
            )
        }

        // Unknown response ID before any dialog must be ignored safely
        stdin.send("""{"type":"extension_ui_response","id":"ghost-id","confirmed":true}""")
        stdin.send("""{"id":"m1","type":"run_extension_command","name":"malformed_check","args":""}""")
        advanceUntilIdle()
        val m1 = emitted.firstOrNull { it["type"]?.jsonPrimitive?.contentOrNull == "response" && it["id"]?.jsonPrimitive?.contentOrNull == "m1" }
        assertNotNull(m1, "Expected response for malformed_check")
        assertTrue(m1["success"]?.jsonPrimitive?.booleanOrNull == true, "Malformed extension_ui_response must not crash command: $m1")
        assertEquals("c=false s=null e=edited body", m1["data"]?.jsonObject?.get("output")?.jsonPrimitive?.contentOrNull)

        // Abort while waiting on dialog must emit error response cleanly
        stdin.send("""{"id":"a1","type":"run_extension_command","name":"wait_abort","args":""}""")
        advanceUntilIdle()
        val a1 = emitted.firstOrNull { it["type"]?.jsonPrimitive?.contentOrNull == "response" && it["id"]?.jsonPrimitive?.contentOrNull == "a1" }
        assertNotNull(a1, "Expected aborted error response for wait_abort")
        assertFalse(a1["success"]?.jsonPrimitive?.booleanOrNull == true)

        stdin.close()
        rpcJob.join()
        session.dispose()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun interactiveModalsHandleKittyShiftKeysWideCharTailAndScrollbarFreeMultiLineSelection() = runTest {
        // 1. Kitty Shift+Y / Shift+N in ConfirmModal and Shift+C / Shift+U in InteractiveLoginModal
        var confirmRes: Boolean? = null
        val confirmYes = ConfirmModal("Proceed?", onResult = { confirmRes = it })
        confirmYes.handleInput("\u001B[121;2u") // Kitty Shift+Y
        assertEquals(true, confirmRes, "ConfirmModal must accept Kitty Shift+Y")

        var confirmNoRes: Boolean? = null
        val confirmNo = ConfirmModal("Proceed?", onResult = { confirmNoRes = it })
        confirmNo.handleInput("\u001B[110;2u") // Kitty Shift+N
        assertEquals(false, confirmNoRes, "ConfirmModal must accept Kitty Shift+N")

        val copiedKeys = mutableListOf<String>()
        val login = InteractiveLoginModal(
            providerId = "openai-codex",
            providerName = "OpenAI Codex",
            spinnerGlyphProvider = { "⠋" },
            onCopyText = { copiedKeys += it; true },
            onCancel = {},
        )
        login.onAuthEvent(AuthEvent.DeviceCode("CODE-777", "https://auth.example/verify"))
        login.handleInput("\u001B[99;2u") // Kitty Shift+C
        login.handleInput("\u001B[117;2u") // Kitty Shift+U
        assertEquals(listOf("CODE-777", "https://auth.example/verify"), copiedKeys)

        // 2. Bracketed paste into Secret prompt strips newlines without inserting spaces
        val secretDeferred = CompletableDeferred<String>()
        login.beginPrompt(AuthPrompt.Secret("API Key"), secretDeferred)
        login.handleInput("\u001B[200~sk-part1\npart2\r\n\u001B[201~")
        login.handleInput("\r")
        assertEquals("sk-part1part2", secretDeferred.await())

        // 3. CJK + emoji tail fit in TextInputModal never splits UTF-16 surrogate pairs or overflows width
        val emojiInput = TextInputModal("Label", onSubmit = {}, onCancel = {})
        emojiInput.handleInput("中文测试🚀🔥中文测试🚀🔥中文测试🚀🔥")
        for (w in listOf(20, 32, 48)) {
            val lines = emojiInput.render(w)
            for (line in lines) {
                assertTrue(visibleWidth(line) <= w, "Emoji TextInputModal overflowed width $w")
                for (i in line.indices) {
                    val ch = line[i]
                    if (ch.isHighSurrogate()) {
                        assertTrue(i + 1 < line.length && line[i + 1].isLowSurrogate(), "Unpaired high surrogate in rendered line")
                    } else if (ch.isLowSurrogate()) {
                        assertTrue(i > 0 && line[i - 1].isHighSurrogate(), "Unpaired low surrogate in rendered line")
                    }
                }
            }
        }

        // 4. Multi-line mouse drag selection when ScrollView scrollbar is visible must NOT copy scrollbar glyphs (│/┃)
        val fs = InMemoryFileSystem("/workspace")
        val longBody = (1..40).joinToString("\n") { i -> "LINE_${i.toString().padStart(2, '0')}_PAYLOAD" }
        val provider = FauxProvider(scope = this) { m, _, _ ->
            AssistantMessage(
                content = listOf(TextContent(longBody)),
                api = m.api,
                provider = m.provider,
                model = m.id,
                stopReason = StopReason.STOP,
            )
        }
        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/workspace",
                agentDir = "/agent",
                model = testModel(),
                noTools = true,
                enableMcp = false,
                sessionManager = SessionManager.inMemory("/workspace", fs),
                settingsManager = SettingsManager.inMemory(),
                fs = fs,
                streamFn = { m, c, o -> provider.stream(m, c, o) },
            ),
        )
        val copied = mutableListOf<String>()
        val vt = VirtualTerminal(columns = 120, rows = 20, isTty = true)
        val mode = InteractiveMode(
            session = session,
            terminal = vt,
            options = InteractiveModeOptions(
                tuiMode = TuiMode.FULLSCREEN,
                connectMcpOnStart = false,
                clipboardCopy = { copied += it; true },
            ),
            parentScope = this,
        )
        val uiJob = async { mode.run() }
        advanceUntilIdle()
        vt.sendText("go\r")
        advanceUntilIdle()

        val plain = vt.plainScreenText().lines()
        val firstPayloadRow = plain.indexOfFirst { "LINE_" in it && "_PAYLOAD" in it }
        assertTrue(firstPayloadRow >= 0 && firstPayloadRow + 2 < plain.size, "Expected multi-line scrollable payload:\n${vt.plainScreenText()}")
        val colStart = plain[firstPayloadRow].indexOf("LINE_")
        // Drag across 3 rows all the way to the right edge of left pane (into scrollbar column!)
        vt.sendInput("\u001B[<0;${colStart + 1};${firstPayloadRow + 1}M")
        vt.sendInput("\u001B[<32;118;${firstPayloadRow + 3}M")
        vt.sendInput("\u001B[<0;${colStart + 15};${firstPayloadRow + 3}m")
        advanceUntilIdle()
        assertEquals(1, copied.size)
        val copiedText = copied.single()
        assertFalse("│" in copiedText || "┃" in copiedText, "Multi-line selection must not scoop up ScrollView scrollbar glyph: '$copiedText'")

        // 5. Replacing an active extension UI dialog overlay via another modal (or Ctrl+C) must NOT hang it
        val confirmJob = async { session.uiContext.confirm("Pending", "Will be replaced") }
        advanceUntilIdle()
        assertFalse(confirmJob.isCompleted)
        // Triggering Ctrl+C closes the overlay cleanly and resolves the deferred as false
        vt.sendInput("\u0003")
        advanceUntilIdle()
        assertEquals(false, confirmJob.await())

        // Also test async overlay replacement: pending confirm() displaced when /logout opens another modal
        val confirmJob2 = async { session.uiContext.confirm("Pending2", "Displaced by Ctrl+C then /help") }
        advanceUntilIdle()
        assertFalse(confirmJob2.isCompleted)
        // Switching TUI mode or stopping/closing overlay via mode.requestExit must not deadlock pending dialog
        val vtReplace = VirtualTerminal(columns = 100, rows = 24, isTty = true)
        val modeReplace = InteractiveMode(
            session = session,
            terminal = vtReplace,
            options = InteractiveModeOptions(tuiMode = TuiMode.FULLSCREEN, connectMcpOnStart = false),
            parentScope = this,
        )
        val uiReplaceJob = async { modeReplace.run() }
        advanceUntilIdle()
        val replacedConfirm = async { session.uiContext.confirm("Displaced", "Close on exit") }
        advanceUntilIdle()
        assertFalse(replacedConfirm.isCompleted)
        modeReplace.requestExit(0)
        advanceUntilIdle()
        assertEquals(false, replacedConfirm.await())
        assertEquals(0, uiReplaceJob.await())

        vt.sendInput("\u0003")
        advanceUntilIdle()
        assertEquals(false, confirmJob2.await())

        mode.requestExit(0)
        assertEquals(0, uiJob.await())
        session.dispose()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun interactiveModeGlmLoginSupportsRegionSelectionDirectZaiAndFilterSearch() = runTest {
        val fs = InMemoryFileSystem("/workspace")
        val credStore = InMemoryCredentialStore()
        val authManager = AuthManager(credentialStore = credStore)
        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/workspace",
                agentDir = "/agent",
                model = testModel(),
                noTools = true,
                enableMcp = false,
                authManager = authManager,
                sessionManager = SessionManager.inMemory("/workspace", fs),
                settingsManager = SettingsManager.inMemory(),
                fs = fs,
                streamFn = { _, _, _ -> error("unexpected") },
            ),
        )

        val vt = VirtualTerminal(columns = 116, rows = 28, isTty = true)
        val mode = InteractiveMode(
            session = session,
            terminal = vt,
            options = InteractiveModeOptions(
                tuiMode = TuiMode.FULLSCREEN,
                connectMcpOnStart = false,
            ),
            parentScope = this,
        )
        val uiJob = async { mode.run() }
        advanceUntilIdle()

        // 1. `/login glm` opens GLM region selector (Global api.z.ai vs China open.bigmodel.cn)
        vt.sendText("/login glm\r")
        advanceUntilIdle()
        val regionScreen = vt.plainScreenText()
        assertTrue("Login · GLM (Z.AI)" in regionScreen, "Expected GLM region selector:\n$regionScreen")
        assertTrue("api.z.ai" in regionScreen && "open.bigmodel.cn" in regionScreen, "Expected both GLM endpoints:\n$regionScreen")

        // Move down to China (`zai-coding-cn`), confirm, enter masked API key
        vt.sendInput("\u001B[B")
        vt.sendInput("\r")
        advanceUntilIdle()
        val cnModalScreen = vt.plainScreenText()
        assertTrue("Z.AI Coding CN (GLM)" in cnModalScreen, "Expected China GLM login modal:\n$cnModalScreen")
        assertTrue("API Key" in cnModalScreen, "API-key-only provider modal should show API Key badge:\n$cnModalScreen")
        assertTrue("open.bigmodel.cn/api/coding/paas/v4" in cnModalScreen, "Expected China endpoint hint:\n$cnModalScreen")

        vt.sendText("sk-zhipu-secret-99")
        advanceUntilIdle()
        assertFalse("sk-zhipu-secret-99" in vt.plainScreenText(), "GLM API key must stay masked")
        vt.sendInput("\r")
        advanceUntilIdle()
        assertEquals("sk-zhipu-secret-99", (credStore.read("zai-coding-cn") as? ApiKeyCredential)?.key)
        assertTrue(session.modelRegistry.isProviderAvailable("zai-coding-cn"))

        // 2. `/login zai` goes directly to Global Z.AI API key modal
        vt.sendText("/login zai\r")
        advanceUntilIdle()
        val globalScreen = vt.plainScreenText()
        assertTrue("Login · Z.AI (GLM)" in globalScreen, "Expected direct Z.AI login modal:\n$globalScreen")
        assertTrue("api.z.ai/api/coding/paas/v4" in globalScreen, "Expected Global endpoint hint:\n$globalScreen")
        vt.sendText("sk-zai-global-88\r")
        advanceUntilIdle()
        assertEquals("sk-zai-global-88", (credStore.read("zai") as? ApiKeyCredential)?.key)
        assertTrue(session.modelRegistry.isProviderAvailable("zai"))

        // 3. `/login` (no args) fuzzy-filtering by "glm" surfaces both zai and zai-coding-cn as ready
        vt.sendText("/login\r")
        advanceUntilIdle()
        vt.sendText("glm")
        advanceUntilIdle()
        val filterScreen = vt.plainScreenText()
        assertTrue("zai — Z.AI (GLM)" in filterScreen, "Expected zai in filtered /login list:\n$filterScreen")
        assertTrue("zai-coding-cn" in filterScreen, "Expected zai-coding-cn in filtered /login list:\n$filterScreen")
        assertTrue("● ready" in filterScreen, "Expected ready badge visible in /login list:\n$filterScreen")
        vt.sendInput("\u001B") // clear query
        vt.sendInput("\u001B") // close modal
        advanceUntilIdle()

        mode.requestExit(0)
        assertEquals(0, uiJob.await())
        session.dispose()
    }
}
