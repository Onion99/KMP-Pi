package dev.pik.coding

import dev.pik.agent.asUserOrNull
import dev.pik.ai.auth.ApiKeyCredential
import dev.pik.ai.auth.AuthManager
import dev.pik.ai.auth.InMemoryCredentialStore
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.ImageContent
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.Model
import dev.pik.ai.model.ModelInputModality
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.Usage
import dev.pik.ai.model.UserMessage
import dev.pik.ai.stream.AssistantMessageEvent
import dev.pik.ai.stream.AssistantMessageEventStream
import dev.pik.ai.util.transformMessages
import dev.pik.coding.modes.interactive.InteractiveMode
import dev.pik.ai.util.transformMessages
import dev.pik.coding.modes.interactive.InteractiveModeOptions
import dev.pik.coding.modes.interactive.InteractiveTheme
import dev.pik.coding.modes.interactive.PikThemePalettes
import dev.pik.coding.platform.ClipboardImage
import dev.pik.coding.platform.ClipboardPayload
import dev.pik.coding.platform.InMemoryFileSystem
import dev.pik.coding.resources.ImageSniffResult
import dev.pik.coding.resources.LoadedAttachment
import dev.pik.coding.resources.SettingsManager
import dev.pik.coding.resources.extractPastedFilePaths
import dev.pik.coding.resources.loadMultimodalFile
import dev.pik.coding.resources.parseImageDimensions
import dev.pik.coding.resources.sniffImageFormat
import dev.pik.coding.sdk.CreateAgentSessionOptions
import dev.pik.coding.sdk.createAgentSession
import dev.pik.coding.session.SessionManager
import dev.pik.tui.core.TuiMode
import dev.pik.tui.core.VirtualTerminal
import dev.pik.tui.input.BRACKETED_PASTE_END
import dev.pik.tui.input.BRACKETED_PASTE_START
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalEncodingApi::class)
class MultimodalPasteTest {
    private fun minimalPng(width: Int = 320, height: Int = 200): ByteArray {
        val sig = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val ihdrLen = byteArrayOf(0, 0, 0, 13)
        val ihdrType = "IHDR".encodeToByteArray()
        val ihdrData = byteArrayOf(
            (width ushr 24).toByte(), (width ushr 16).toByte(), (width ushr 8).toByte(), width.toByte(),
            (height ushr 24).toByte(), (height ushr 16).toByte(), (height ushr 8).toByte(), height.toByte(),
            8, 2, 0, 0, 0,
        )
        val ihdrCrc = byteArrayOf(0, 0, 0, 0)
        val idat = byteArrayOf(0, 0, 0, 0, 'I'.code.toByte(), 'D'.code.toByte(), 'A'.code.toByte(), 'T'.code.toByte(), 0, 0, 0, 0)
        val iend = byteArrayOf(0, 0, 0, 0, 'I'.code.toByte(), 'E'.code.toByte(), 'N'.code.toByte(), 'D'.code.toByte(), 0, 0, 0, 0)
        return sig + ihdrLen + ihdrType + ihdrData + ihdrCrc + idat + iend
    }

    private fun minimalApng(): ByteArray {
        val sig = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val ihdr = byteArrayOf(
            0, 0, 0, 13, 'I'.code.toByte(), 'H'.code.toByte(), 'D'.code.toByte(), 'R'.code.toByte(),
            0, 0, 0, 16, 0, 0, 0, 16, 8, 2, 0, 0, 0,
            0, 0, 0, 0,
        )
        val actl = byteArrayOf(
            0, 0, 0, 8, 'a'.code.toByte(), 'c'.code.toByte(), 'T'.code.toByte(), 'L'.code.toByte(),
            0, 0, 0, 2, 0, 0, 0, 0,
            0, 0, 0, 0,
        )
        val idat = byteArrayOf(0, 0, 0, 0, 'I'.code.toByte(), 'D'.code.toByte(), 'A'.code.toByte(), 'T'.code.toByte(), 0, 0, 0, 0)
        return sig + ihdr + actl + idat
    }

    private fun minimalJpeg(width: Int = 640, height: Int = 480): ByteArray = byteArrayOf(
        0xFF.toByte(), 0xD8.toByte(),
        0xFF.toByte(), 0xC0.toByte(), 0x00, 0x0B, 0x08,
        (height ushr 8).toByte(), height.toByte(),
        (width ushr 8).toByte(), width.toByte(),
        0x01, 0x01, 0x11, 0x00,
        0xFF.toByte(), 0xD9.toByte(),
    )

    private fun minimalJpegLs(): ByteArray = byteArrayOf(
        0xFF.toByte(), 0xD8.toByte(),
        0xFF.toByte(), 0xF7.toByte(), 0x00, 0x0B, 0x08, 0x00, 0x10, 0x00, 0x10, 0x01, 0x01, 0x11, 0x00,
        0xFF.toByte(), 0xD9.toByte(),
    )

    private fun minimalGif(width: Int = 128, height: Int = 96): ByteArray = byteArrayOf(
        'G'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), '8'.code.toByte(), '9'.code.toByte(), 'a'.code.toByte(),
        (width and 0xFF).toByte(), (width ushr 8).toByte(),
        (height and 0xFF).toByte(), (height ushr 8).toByte(),
        0, 0, 0,
    )

    private fun minimalWebpVp8x(width: Int = 1024, height: Int = 768): ByteArray {
        val wMinus1 = width - 1
        val hMinus1 = height - 1
        return byteArrayOf(
            'R'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 'F'.code.toByte(),
            22, 0, 0, 0,
            'W'.code.toByte(), 'E'.code.toByte(), 'B'.code.toByte(), 'P'.code.toByte(),
            'V'.code.toByte(), 'P'.code.toByte(), '8'.code.toByte(), 'X'.code.toByte(),
            10, 0, 0, 0,
            0, 0, 0, 0,
            (wMinus1 and 0xFF).toByte(), ((wMinus1 ushr 8) and 0xFF).toByte(), ((wMinus1 ushr 16) and 0xFF).toByte(),
            (hMinus1 and 0xFF).toByte(), ((hMinus1 ushr 8) and 0xFF).toByte(), ((hMinus1 ushr 16) and 0xFF).toByte(),
        )
    }

    private fun minimalBmp(width: Int = 24, height: Int = 16): ByteArray = byteArrayOf(
        'B'.code.toByte(), 'M'.code.toByte(),
        54, 0, 0, 0, 0, 0, 0, 0, 54, 0, 0, 0,
        40, 0, 0, 0,
        width.toByte(), 0, 0, 0,
        height.toByte(), 0, 0, 0,
        1, 0, 24, 0,
    )

    private fun visionModel(supportsImages: Boolean = true): Model = Model(
        id = if (supportsImages) "claude-sonnet-4-5" else "text-only-mini",
        name = if (supportsImages) "Claude Sonnet 4.5" else "Text Only Mini",
        api = KnownApi.ANTHROPIC_MESSAGES,
        provider = "anthropic",
        baseUrl = "https://api.anthropic.com",
        reasoning = true,
        input = if (supportsImages) listOf(ModelInputModality.TEXT, ModelInputModality.IMAGE) else listOf(ModelInputModality.TEXT),
        contextWindow = 200_000,
        maxTokens = 8192,
    )

    private fun staticAssistantReplyStream(
        model: Model,
        replyText: String = "Got it.",
    ): AssistantMessageEventStream {
        val stream = AssistantMessageEventStream()
        val msg = AssistantMessage(
            content = listOf(TextContent(replyText)),
            api = model.api,
            provider = model.provider,
            model = model.id,
            usage = Usage(),
            stopReason = StopReason.STOP,
            timestamp = 1L,
        )
        stream.push(AssistantMessageEvent.Start(msg))
        stream.push(AssistantMessageEvent.TextDelta(0, replyText, msg))
        stream.push(AssistantMessageEvent.Done(StopReason.STOP, msg))
        stream.end(msg)
        return stream
    }

    @Test
    fun magicByteSnifferAndDimensionParserClassifyImagesAndRejectUnsupportedContainers() {
        val png = minimalPng(640, 360)
        assertEquals(ImageSniffResult.Supported("image/png"), sniffImageFormat(png))
        assertEquals(640 to 360, parseImageDimensions(png, "image/png"))

        assertIs<ImageSniffResult.Unsupported>(sniffImageFormat(minimalApng()))

        val jpg = minimalJpeg(800, 600)
        assertEquals(ImageSniffResult.Supported("image/jpeg"), sniffImageFormat(jpg))
        assertEquals(800 to 600, parseImageDimensions(jpg, "image/jpeg"))

        assertIs<ImageSniffResult.Unsupported>(sniffImageFormat(minimalJpegLs()))

        val gif = minimalGif(128, 96)
        assertEquals(ImageSniffResult.Supported("image/gif"), sniffImageFormat(gif))
        assertEquals(128 to 96, parseImageDimensions(gif, "image/gif"))

        val webp = minimalWebpVp8x(1024, 768)
        assertEquals(ImageSniffResult.Supported("image/webp"), sniffImageFormat(webp))
        assertEquals(1024 to 768, parseImageDimensions(webp, "image/webp"))

        val bmp = minimalBmp(24, 16)
        assertEquals(ImageSniffResult.Supported("image/bmp"), sniffImageFormat(bmp))
        assertEquals(24 to 16, parseImageDimensions(bmp, "image/bmp"))

        val pdf = "%PDF-1.7\n1 0 obj".encodeToByteArray()
        val pdfRes = assertIs<ImageSniffResult.Unsupported>(sniffImageFormat(pdf))
        assertTrue("PDF" in pdfRes.reason)

        val heic = byteArrayOf(0, 0, 0, 24, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(), 'h'.code.toByte(), 'e'.code.toByte(), 'i'.code.toByte(), 'c'.code.toByte())
        val heicRes = assertIs<ImageSniffResult.Unsupported>(sniffImageFormat(heic))
        assertTrue("HEIC" in heicRes.reason)

        // Misnamed extension (.png containing JPEG bytes) uses authoritative magic-byte MIME
        val fs = InMemoryFileSystem("/ws")
        fs.writeBytes("/ws/misnamed.png", jpg)
        val loaded = assertIs<LoadedAttachment.Image>(loadMultimodalFile("/ws/misnamed.png", "/ws", fs))
        assertEquals("image/jpeg", loaded.imageContent.mimeType)
        assertEquals(800, loaded.width)
        assertEquals(600, loaded.height)
    }

    @Test
    fun extractPastedFilePathsHandlesWindowsPowerShellPosixUrisAndGuardsProse() {
        val fs = InMemoryFileSystem("/ws")
        fs.writeBytes("/ws/My Shot.png", minimalPng())
        fs.writeBytes("/ws/sub/Screen Shot 2026.webp", minimalWebpVp8x())
        fs.writeText("/ws/notes 1.kt", "fun main() = Unit")
        fs.writeBytes("/ws/截图 1.png", minimalPng())
        fs.writeBytes("/home/alice/avatar.jpg", minimalJpeg())
        fs.writeText("/ws/README", "hello")
        fs.mkdirs("/ws/src")

        // Double-quoted path
        val q = extractPastedFilePaths("\"/ws/My Shot.png\"", "/ws", fs, homeDir = "/home/alice")
        assertEquals(listOf("/ws/My Shot.png"), q.map { it.absPath })

        // PowerShell drag-and-drop (& '...')
        val ps = extractPastedFilePaths("& '/ws/My Shot.png'", "/ws", fs, homeDir = "/home/alice")
        assertEquals(listOf("/ws/My Shot.png"), ps.map { it.absPath })

        // Unquoted single-line path with spaces
        val unquoted = extractPastedFilePaths("/ws/My Shot.png", "/ws", fs, homeDir = "/home/alice")
        assertEquals(listOf("/ws/My Shot.png"), unquoted.map { it.absPath })

        // Multi-file POSIX backslash-escaped spaces on one line
        val posixMulti = extractPastedFilePaths(
            "/ws/sub/Screen\\ Shot\\ 2026.webp /ws/notes\\ 1.kt",
            "/ws",
            fs,
            homeDir = "/home/alice",
        )
        assertEquals(listOf("/ws/sub/Screen Shot 2026.webp", "/ws/notes 1.kt"), posixMulti.map { it.absPath })

        // Multi-line text/uri-list with UTF-8 percent encoding & comment line
        val uris = extractPastedFilePaths(
            "# copied files\nfile:///ws/%E6%88%AA%E5%9B%BE%201.png\nfile:///ws/notes%201.kt",
            "/ws",
            fs,
            homeDir = "/home/alice",
        )
        assertEquals(listOf("/ws/截图 1.png", "/ws/notes 1.kt"), uris.map { it.absPath })

        // Home tilde expansion
        val home = extractPastedFilePaths("~/avatar.jpg", "/ws", fs, homeDir = "/home/alice")
        assertEquals(listOf("/home/alice/avatar.jpg"), home.map { it.absPath })

        // Guardrails: plain word matching file in cwd, prose, missing file, or directory must NOT be hijacked
        assertTrue(extractPastedFilePaths("README", "/ws", fs).isEmpty())
        assertTrue(extractPastedFilePaths("please check /ws/My Shot.png soon", "/ws", fs).isEmpty())
        assertTrue(extractPastedFilePaths("/ws/does-not-exist.png", "/ws", fs).isEmpty())
        assertTrue(extractPastedFilePaths("/ws/src", "/ws", fs).isEmpty())
    }

    @Test
    fun interactiveModeHandlesCtrlVClipboardImagesUndoDeletionAndImageOnlySubmit() = runTest {
        val prevTheme = InteractiveTheme.current
        try {
            InteractiveTheme.applyTheme(PikThemePalettes.DARK)
            val fs = InMemoryFileSystem("/ws")
            val png = minimalPng(640, 360)
            val capturedMessages = mutableListOf<UserMessage>()
            val model = visionModel(supportsImages = true)

            val session = createAgentSession(
                CreateAgentSessionOptions(
                    cwd = "/ws",
                    agentDir = "/agent",
                    model = model,
                    noTools = true,
                    enableMcp = false,
                    sessionManager = SessionManager.inMemory("/ws", fs),
                    settingsManager = SettingsManager.inMemory(),
                    fs = fs,
                    streamFn = { m, ctx, _ ->
                        ctx.messages.filterIsInstance<UserMessage>().lastOrNull()?.let { capturedMessages += it }
                        staticAssistantReplyStream(m)
                    },
                ),
            )
            var currentClipboard: ClipboardPayload? = ClipboardPayload(image = ClipboardImage(png, "image/png"))
            val terminal = VirtualTerminal(columns = 120, rows = 28)
            val mode = InteractiveMode(
                session = session,
                terminal = terminal,
                options = InteractiveModeOptions(
                    tuiMode = TuiMode.FULLSCREEN,
                    connectMcpOnStart = false,
                    clipboardRead = { currentClipboard },
                ),
                parentScope = this,
            )
            val job = async { mode.run() }
            advanceUntilIdle()

            // 1. Ctrl+V pastes clipboard screenshot as atomic [image #1 ...] marker
            terminal.sendInput("\u0016")
            advanceUntilIdle()
            val afterPaste = mode.editor.getText()
            assertTrue("[image #1 " in afterPaste && "640x360" in afterPaste, "Expected atomic image marker, got: $afterPaste")

            // 2. Backspace (trailing space + marker) removes it cleanly; Undo restores it
            terminal.sendInput("\u007F")
            terminal.sendInput("\u007F")
            advanceUntilIdle()
            assertEquals("", mode.editor.getText())
            terminal.sendInput("\u001F") // Undo marker deletion
            advanceUntilIdle()
            assertTrue("[image #1 " in mode.editor.getText())

            // 3. Submit image-only prompt -> sends ImageContent + non-empty fallback text
            terminal.sendInput("\r")
            advanceUntilIdle()
            assertEquals(1, capturedMessages.size)
            val firstMsg = capturedMessages.single()
            val firstImages = firstMsg.content.filterIsInstance<ImageContent>()
            assertEquals(1, firstImages.size)
            assertEquals("image/png", firstImages.single().mimeType)
            assertEquals(Base64.encode(png), firstImages.single().data)
            val firstTexts = firstMsg.content.filterIsInstance<TextContent>()
            assertTrue(firstTexts.any { it.text.isNotBlank() }, "Image-only submission must supply non-empty text for strict providers")

            // 4. Alt+V prioritizes clipboard image even when text is also present; Ctrl+V prioritizes text
            currentClipboard = ClipboardPayload(
                image = ClipboardImage(png, "image/png"),
                text = "excel cell text",
            )
            terminal.sendInput("\u0016") // Ctrl+V -> text wins when both text & image exist
            advanceUntilIdle()
            assertEquals("excel cell text", mode.editor.getText())

            mode.editor.clear()
            terminal.sendInput("\u001Bv") // Alt+V -> explicit image paste wins
            advanceUntilIdle()
            assertTrue("[image #2 " in mode.editor.getText())

            mode.requestExit(0)
            assertEquals(0, job.await())
            session.dispose()
        } finally {
            InteractiveTheme.applyTheme(prevTheme)
        }
    }

    @Test
    fun interactiveModeHandlesCopiedFilesDragDropBashGuardTextOnlyWarningAndModalPaste() = runTest {
        val prevTheme = InteractiveTheme.current
        try {
            InteractiveTheme.applyTheme(PikThemePalettes.DARK)
            val fs = InMemoryFileSystem("/ws")
            val jpg = minimalJpeg(800, 600)
            fs.writeBytes("/ws/ui shot.jpg", jpg)
            fs.writeText("/ws/App.kt", "fun greet() = \"hi\"")
            fs.writeBytes("/ws/spec.pdf", "%PDF-1.7\nbody".encodeToByteArray())

            val capturedMessages = mutableListOf<UserMessage>()
            val textOnlyModel = visionModel(supportsImages = false)
            val credStore = InMemoryCredentialStore()
            val authManager = AuthManager(credentialStore = credStore)

            val session = createAgentSession(
                CreateAgentSessionOptions(
                    cwd = "/ws",
                    agentDir = "/agent",
                    model = textOnlyModel,
                    noTools = true,
                    enableMcp = false,
                    authManager = authManager,
                    sessionManager = SessionManager.inMemory("/ws", fs),
                    settingsManager = SettingsManager.inMemory(),
                    fs = fs,
                    streamFn = { m, ctx, _ ->
                        ctx.messages.filterIsInstance<UserMessage>().lastOrNull()?.let { capturedMessages += it }
                        staticAssistantReplyStream(m)
                    },
                ),
            )
            var currentClipboard: ClipboardPayload? = ClipboardPayload(
                filePaths = listOf("/ws/ui shot.jpg", "/ws/App.kt", "/ws/spec.pdf"),
            )
            val terminal = VirtualTerminal(columns = 120, rows = 30)
            val mode = InteractiveMode(
                session = session,
                terminal = terminal,
                options = InteractiveModeOptions(
                    tuiMode = TuiMode.FULLSCREEN,
                    connectMcpOnStart = false,
                    clipboardRead = { currentClipboard },
                ),
                parentScope = this,
            )
            val job = async { mode.run() }
            advanceUntilIdle()

            // 1. Right-click (button 2) in fullscreen triggers clipboard paste for copied OS file list
            terminal.sendInput("\u001B[<2;10;10M")
            advanceUntilIdle()
            val editorText = mode.editor.getText()
            assertTrue("[image #1 ui shot.jpg 800x600]" in editorText, "Expected image chip in: $editorText")
            assertTrue("[file #2 App.kt 1L]" in editorText, "Expected text file chip in: $editorText")
            val frameText = terminal.plainScreenText()
            assertTrue("Text-only model" in frameText, "Expected text-only model warning toast in viewport: $frameText")

            // Type prompt and submit -> session & context receive ImageContent + <file>, and transformMessages downgrades for text-only model
            terminal.sendInput("review both")
            terminal.sendInput("\r")
            advanceUntilIdle()
            assertEquals(1, capturedMessages.size)
            val recordedUser = session.messages.mapNotNull { it.asUserOrNull() }.last()
            assertEquals(1, recordedUser.content.filterIsInstance<ImageContent>().size)
            assertEquals("image/jpeg", recordedUser.content.filterIsInstance<ImageContent>().single().mimeType)
            val wireMsg = capturedMessages.single()
            assertEquals(1, wireMsg.content.filterIsInstance<ImageContent>().size)
            val downgraded = transformMessages(listOf(wireMsg), textOnlyModel).single() as UserMessage
            assertEquals(0, downgraded.content.filterIsInstance<ImageContent>().size, "transformMessages must downgrade images for text-only models")
            val combinedText = wireMsg.content.filterIsInstance<TextContent>().joinToString("\n") { it.text }
            assertTrue("""<file name="/ws/App.kt">""" in combinedText, "Expected <file> block in: $combinedText")
            assertTrue("fun greet()" in combinedText)
            assertTrue("review both" in combinedText)

            // 2. Bracketed drag-and-drop of file:// URI auto-attaches image, while !bash keeps raw path literal
            terminal.sendInput("${BRACKETED_PASTE_START}file:///ws/ui%20shot.jpg$BRACKETED_PASTE_END")
            advanceUntilIdle()
            assertTrue("[image #3 ui shot.jpg 800x600]" in mode.editor.getText())

            mode.editor.clear()
            terminal.sendInput("!ls ")
            terminal.sendInput("$BRACKETED_PASTE_START\"/ws/ui shot.jpg\"$BRACKETED_PASTE_END")
            advanceUntilIdle()
            assertEquals("!ls \"/ws/ui shot.jpg\"", mode.editor.getText())
            mode.editor.clear()

            // 3. Dragging unsupported PDF shows warning toast AND preserves raw path text so user can ask tools to inspect it
            terminal.sendInput("$BRACKETED_PASTE_START/ws/spec.pdf$BRACKETED_PASTE_END")
            advanceUntilIdle()
            assertEquals("/ws/spec.pdf", mode.editor.getText())
            assertTrue("PDF" in terminal.plainScreenText())
            mode.editor.clear()

            // 4. Ctrl+V inside /login modal pastes & trims secret API key cleanly (masked in UI)
            currentClipboard = ClipboardPayload(text = "  sk-demo-pasted-secret-999\r\n")
            terminal.sendInput("/login zai")
            terminal.sendInput("\r")
            advanceUntilIdle()
            terminal.sendInput("\u0016") // Ctrl+V inside InteractiveLoginModal
            advanceUntilIdle()
            val modalFrame = terminal.plainScreenText()
            assertFalse("sk-demo-pasted-secret-999" in modalFrame, "Pasted secret must stay masked in login modal")
            assertTrue("••••" in modalFrame, "Expected masked bullets after Ctrl+V in login modal")
            terminal.sendInput("\r")
            advanceUntilIdle()
            val savedCred = credStore.read("zai") as? ApiKeyCredential
            assertEquals("sk-demo-pasted-secret-999", savedCred?.key)

            mode.requestExit(0)
            assertEquals(0, job.await())
            session.dispose()
        } finally {
            InteractiveTheme.applyTheme(prevTheme)
        }
    }
}
