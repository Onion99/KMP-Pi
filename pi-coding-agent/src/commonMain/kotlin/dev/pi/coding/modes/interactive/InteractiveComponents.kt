package dev.pi.coding.modes.interactive

import dev.pi.agent.AgentMessage
import dev.pi.agent.AgentToolResult
import dev.pi.ai.model.AssistantMessage
import dev.pi.ai.model.Model
import dev.pi.ai.model.PiAiJson
import dev.pi.ai.model.StopReason
import dev.pi.ai.model.TextContent
import dev.pi.ai.model.ThinkingContent
import dev.pi.ai.model.ThinkingLevel
import dev.pi.coding.cli.PI_KMP_VERSION
import dev.pi.coding.compaction.estimateContextTokens
import dev.pi.coding.platform.ProcessResult
import dev.pi.coding.runtime.AgentSession
import dev.pi.coding.runtime.SessionStats
import dev.pi.tui.components.Box
import dev.pi.tui.components.Markdown
import dev.pi.tui.components.Text
import dev.pi.tui.core.Component
import dev.pi.tui.util.AnsiColors
import dev.pi.tui.util.padToWidth
import dev.pi.tui.util.truncateToWidth
import dev.pi.tui.util.visibleWidth
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlin.math.roundToInt

/**
 * Top banner showing Pi KMP version, active model, workspace, MCP status, and quick shortcuts.
 */
public class HeaderComponent(
    private val session: AgentSession,
) : Component {
    private var cachedWidth: Int = -1
    private var cachedModel: Model? = null
    private var cachedMcpConnected: Int = -1
    private var cachedMcpTotal: Int = -1
    private var cachedThemeVersion: Long = -1L
    private var cachedLines: List<String>? = null

    override fun invalidate() {
        cachedWidth = -1
        cachedLines = null
    }

    override fun render(width: Int): List<String> {
        val (mcpConnected, mcpTotal) = session.mcpManager?.getStatusCounts() ?: (0 to 0)
        val model = session.model
        val themeVer = InteractiveTheme.version
        if (
            cachedLines != null &&
            cachedWidth == width &&
            cachedModel == model &&
            cachedMcpConnected == mcpConnected &&
            cachedMcpTotal == mcpTotal &&
            cachedThemeVersion == themeVer
        ) {
            return cachedLines!!
        }

        val mcpInfo = if (mcpTotal == 0) "" else " • MCP $mcpConnected/$mcpTotal"
        val title = InteractiveTheme.accentBold("π pi-kmp") + " " + InteractiveTheme.dim("v$PI_KMP_VERSION") +
            "  " + InteractiveTheme.dim("${model.provider}/${model.id}$mcpInfo")
        val hints = InteractiveTheme.dim(
            "/help commands • !cmd bash • Shift+Tab thinking • Ctrl+O tools • Ctrl+T thinking • Ctrl+G editor • Esc abort",
        )
        val lines = listOf(
            truncateToWidth(title, width),
            truncateToWidth(hints, width),
            InteractiveTheme.dim("─".repeat(width.coerceAtLeast(10))),
        )
        cachedWidth = width
        cachedModel = model
        cachedMcpConnected = mcpConnected
        cachedMcpTotal = mcpTotal
        cachedThemeVersion = themeVer
        cachedLines = lines
        return lines
    }
}

/**
 * Styled user message block in the chat transcript.
 */
public class UserMessageComponent(
    private val text: String,
    private val imageCount: Int = 0,
) : Component {
    private val md = Markdown(text = text, paddingX = 2, theme = InteractiveTheme.markdownTheme)
    private var cachedWidth: Int = -1
    private var cachedLines: List<String>? = null

    override fun invalidate() {
        cachedWidth = -1
        cachedLines = null
        md.invalidate()
    }

    override fun render(width: Int): List<String> {
        if (cachedWidth == width && cachedLines != null) {
            return cachedLines!!
        }
        val mdLines = if (text.isBlank()) emptyList() else md.render(width)
        val out = ArrayList<String>(mdLines.size + 2)
        out += ""
        val attachmentBadge = when {
            imageCount == 1 -> " " + InteractiveTheme.dim("[+1 image]")
            imageCount > 1 -> " " + InteractiveTheme.dim("[+$imageCount images]")
            else -> ""
        }
        out += InteractiveTheme.userLabel("▸ You") + attachmentBadge
        out.addAll(mdLines)
        cachedWidth = width
        cachedLines = out
        return out
    }
}

/**
 * Live streaming assistant turn rendering Markdown text + collapsible Thinking blocks + stop reason notices.
 */
public class AssistantMessageComponent(
    private var message: AssistantMessage,
    private var showThinking: Boolean = true,
) : Component {
    private var lastRawSingleText: Any? = singleTextRefOrNull(message)
    private var extractedText: String = extractText(message)
    private var hasNonBlankText: Boolean = extractedText.isNotEmpty()
    private var textStreamedDirect: Boolean = false
    private var lastRawSingleThinking: Any? = singleThinkingRefOrNull(message)
    private var lastThinkingText: String = extractThinking(message)
    private var thinkingStreamedDirect: Boolean = false
    private var thinkingBlockStartedCount: Int = message.content.count { it is ThinkingContent }
    private val thinkingPreviewLines = ArrayList<StringBuilder>(MAX_THINKING_PREVIEW_LINES)
    private var thinkingExtraLines: Int = 0
    private var thinkingCharCount: Int = 0
    private var lastModel: String = message.model
    private var lastStopReason: StopReason = message.stopReason
    private var lastErrorMessage: String? = message.errorMessage
    private val markdown = Markdown(text = extractedText, paddingX = 2, theme = InteractiveTheme.markdownTheme)
    private var cachedWidth: Int = -1
    private var cachedThemeVersion: Long = -1L
    private var cachedLines: List<String>? = null
    private var cachedHeaderLine: String? = null
    private var cachedHeaderModel: String? = null
    private var cachedHeaderThemeVersion: Long = -1L
    private var cachedThinkingLines: List<String>? = null
    private var cachedThinkingWidth: Int = -1
    private var cachedThinkingThemeVersion: Long = -1L
    private var cachedThinkingShow: Boolean = showThinking

    init {
        resetThinkingPreviewFrom(lastThinkingText)
    }

    /**
     * O(delta) streaming text fast path: appends directly to [Markdown] without trimming,
     * scanning, or comparing the full accumulated response string on every token.
     */
    public fun appendTextDelta(delta: String) {
        if (delta.isEmpty()) return
        val toAppend = if (!hasNonBlankText) {
            val trimmedStart = delta.trimStart()
            if (trimmedStart.isEmpty()) return
            hasNonBlankText = true
            trimmedStart
        } else {
            delta
        }
        markdown.appendText(toAppend)
        textStreamedDirect = true
        cachedLines = null
    }

    public fun startNextThinkingBlock() {
        if (thinkingBlockStartedCount > 0 && thinkingCharCount > 0) {
            appendThinkingDelta("\n\n")
        }
        thinkingBlockStartedCount++
    }

    /**
     * O(delta) streaming thinking fast path: maintains only the first 20 preview lines and exact
     * remaining line/char counters so long thinking streams never rescan previous lines.
     */
    public fun appendThinkingDelta(delta: String) {
        if (delta.isEmpty()) return
        var startIdx = 0
        if (thinkingCharCount == 0) {
            while (startIdx < delta.length && delta[startIdx].isWhitespace()) startIdx++
            if (startIdx >= delta.length) return
        }
        thinkingStreamedDirect = true
        var visibleChanged = !showThinking
        var i = startIdx
        val len = delta.length
        while (i < len) {
            val ch = delta[i]
            thinkingCharCount++
            if (ch == '\r') {
                i++
                continue
            }
            if (ch == '\n') {
                if (thinkingPreviewLines.isEmpty()) {
                    thinkingPreviewLines.add(StringBuilder())
                }
                if (thinkingPreviewLines.size < MAX_THINKING_PREVIEW_LINES) {
                    thinkingPreviewLines.add(StringBuilder())
                    visibleChanged = true
                } else {
                    thinkingExtraLines++
                    visibleChanged = true
                }
            } else {
                if (thinkingPreviewLines.isEmpty()) {
                    thinkingPreviewLines.add(StringBuilder())
                }
                if (thinkingExtraLines == 0 && thinkingPreviewLines.size <= MAX_THINKING_PREVIEW_LINES) {
                    val cur = thinkingPreviewLines.last()
                    if (cur.length < MAX_THINKING_PREVIEW_LINE_CHARS) {
                        cur.append(ch)
                        visibleChanged = true
                    }
                }
            }
            i++
        }
        if (visibleChanged) {
            cachedThinkingLines = null
            cachedLines = null
        }
    }

    public fun update(next: AssistantMessage) {
        if (message === next && !textStreamedDirect && !thinkingStreamedDirect) return
        val nextSingleText = singleTextRefOrNull(next)
        val textUnchanged = !textStreamedDirect && nextSingleText != null && nextSingleText === lastRawSingleText
        val nextText = if (textUnchanged) extractedText else extractText(next)

        val nextSingleThinking = singleThinkingRefOrNull(next)
        val thinkingUnchanged = !thinkingStreamedDirect && nextSingleThinking != null && nextSingleThinking === lastRawSingleThinking
        val nextThinking = if (thinkingUnchanged) lastThinkingText else extractThinking(next)

        val metaChanged = next.model != lastModel ||
            next.stopReason != lastStopReason ||
            next.errorMessage != lastErrorMessage
        val textChanged = !textUnchanged && (textStreamedDirect || nextText != extractedText)
        val thinkingChanged = !thinkingUnchanged && (thinkingStreamedDirect || nextThinking != lastThinkingText)

        message = next
        if (!metaChanged && !textChanged && !thinkingChanged) {
            // Zero visible change (e.g. toolcall_delta streaming): preserve cachedLines & avoid re-render
            return
        }

        lastRawSingleText = nextSingleText
        lastRawSingleThinking = nextSingleThinking
        lastModel = next.model
        lastStopReason = next.stopReason
        lastErrorMessage = next.errorMessage

        if (thinkingChanged) {
            lastThinkingText = nextThinking
            thinkingStreamedDirect = false
            resetThinkingPreviewFrom(nextThinking)
            cachedThinkingLines = null
        }

        if (textChanged) {
            if (textStreamedDirect) {
                textStreamedDirect = false
                if (markdown.text.trim() != nextText) {
                    markdown.setText(nextText)
                }
            } else if (extractedText.isNotEmpty() &&
                nextText.length > extractedText.length &&
                nextText.startsWith(extractedText)
            ) {
                markdown.appendText(nextText.substring(extractedText.length))
            } else {
                markdown.setText(nextText)
            }
            extractedText = nextText
            hasNonBlankText = nextText.isNotEmpty()
        }
        cachedLines = null
    }

    private fun resetThinkingPreviewFrom(thinkingText: String) {
        thinkingPreviewLines.clear()
        thinkingExtraLines = 0
        thinkingCharCount = thinkingText.length
        if (thinkingText.isEmpty()) return
        var pos = 0
        val len = thinkingText.length
        while (pos <= len && thinkingPreviewLines.size < MAX_THINKING_PREVIEW_LINES) {
            val nl = thinkingText.indexOf('\n', pos)
            val end = if (nl < 0) len else nl
            val trimEnd = if (end > pos && thinkingText[end - 1] == '\r') end - 1 else end
            val capEnd = minOf(trimEnd, pos + MAX_THINKING_PREVIEW_LINE_CHARS)
            thinkingPreviewLines.add(StringBuilder(capEnd - pos).append(thinkingText, pos, capEnd))
            if (nl < 0) {
                pos = len + 1
                break
            }
            pos = nl + 1
        }
        if (pos <= len) {
            var extra = 1
            var scan = pos
            while (scan < len) {
                if (thinkingText[scan] == '\n') extra++
                scan++
            }
            thinkingExtraLines = extra
        }
    }

    public fun setShowThinking(show: Boolean) {
        if (showThinking != show) {
            showThinking = show
            cachedThinkingLines = null
            cachedLines = null
        }
    }

    override fun invalidate() {
        cachedWidth = -1
        cachedLines = null
        cachedHeaderLine = null
        cachedThinkingLines = null
        markdown.invalidate()
    }

    override fun render(width: Int): List<String> {
        val themeVer = InteractiveTheme.version
        if (cachedWidth == width && cachedThemeVersion == themeVer && cachedLines != null) {
            return cachedLines!!
        }
        val headerLine = if (cachedHeaderLine != null && cachedHeaderModel == message.model && cachedHeaderThemeVersion == themeVer) {
            cachedHeaderLine!!
        } else {
            (InteractiveTheme.accentBold("◆ Assistant") + " " + InteractiveTheme.dim("(${message.model})")).also {
                cachedHeaderLine = it
                cachedHeaderModel = message.model
                cachedHeaderThemeVersion = themeVer
            }
        }
        val mdLines = if (hasNonBlankText) markdown.render(width) else emptyList()
        val thinkingRendered = if (thinkingCharCount > 0) {
            val existingThinking = cachedThinkingLines
            if (existingThinking != null &&
                cachedThinkingWidth == width &&
                cachedThinkingThemeVersion == themeVer &&
                cachedThinkingShow == showThinking
            ) {
                existingThinking
            } else {
                val built = ArrayList<String>(if (showThinking) thinkingPreviewLines.size + 1 else 1)
                if (showThinking) {
                    val innerW = (width - 4).coerceAtLeast(8)
                    for (i in thinkingPreviewLines.indices) {
                        val line = thinkingPreviewLines[i].toString()
                        built += "  " + InteractiveTheme.thinking("│ " + truncateToWidth(line, innerW))
                    }
                    if (thinkingExtraLines > 0) {
                        built += "  " + InteractiveTheme.dim("│ … ($thinkingExtraLines more thinking lines; Ctrl+T to fold)")
                    }
                } else {
                    built += "  " + InteractiveTheme.dim("▸ Thinking… ($thinkingCharCount chars; press Ctrl+T to expand)")
                }
                cachedThinkingLines = built
                cachedThinkingWidth = width
                cachedThinkingThemeVersion = themeVer
                cachedThinkingShow = showThinking
                built
            }
        } else {
            emptyList()
        }

        val out = ArrayList<String>(2 + thinkingRendered.size + mdLines.size + 1)
        out += ""
        out += headerLine
        if (thinkingRendered.isNotEmpty()) {
            out.addAll(thinkingRendered)
        }
        if (mdLines.isNotEmpty()) {
            out.addAll(mdLines)
        }

        when (message.stopReason) {
            StopReason.ERROR -> out += "  " + InteractiveTheme.error("✖ Error: ${message.errorMessage ?: "Request failed"}")
            StopReason.ABORTED -> out += "  " + InteractiveTheme.warning("◼ Aborted")
            StopReason.LENGTH -> out += "  " + InteractiveTheme.warning("⚠ Output truncated (max token limit reached)")
            else -> Unit
        }
        cachedWidth = width
        cachedThemeVersion = themeVer
        cachedLines = out
        return out
    }

    private fun singleTextRefOrNull(msg: AssistantMessage): Any? {
        var found: Any? = NO_BLOCK_SENTINEL
        for (block in msg.content) {
            if (block is TextContent) {
                if (found !== NO_BLOCK_SENTINEL) return null
                found = block.text
            }
        }
        return found
    }

    private fun singleThinkingRefOrNull(msg: AssistantMessage): Any? {
        var found: Any? = NO_BLOCK_SENTINEL
        for (block in msg.content) {
            if (block is ThinkingContent) {
                if (found !== NO_BLOCK_SENTINEL) return null
                found = block.thinking
            }
        }
        return found
    }

    private fun extractText(msg: AssistantMessage): String {
        var single: String? = null
        var sb: StringBuilder? = null
        for (block in msg.content) {
            if (block is TextContent) {
                if (sb != null) {
                    sb.append(block.text)
                } else if (single == null) {
                    single = block.text
                } else {
                    sb = StringBuilder(single.length + block.text.length).append(single).append(block.text)
                }
            }
        }
        return (sb?.toString() ?: single ?: "").trim()
    }

    private fun extractThinking(msg: AssistantMessage): String {
        var single: String? = null
        var sb: StringBuilder? = null
        for (block in msg.content) {
            if (block is ThinkingContent) {
                if (sb != null) {
                    sb.append("\n\n").append(block.thinking)
                } else if (single == null) {
                    single = block.thinking
                } else {
                    sb = StringBuilder(single.length + block.thinking.length + 2).append(single).append("\n\n").append(block.thinking)
                }
            }
        }
        return (sb?.toString() ?: single ?: "").trim()
    }

    private companion object {
        val NO_BLOCK_SENTINEL: Any = Any()
        const val MAX_THINKING_PREVIEW_LINES: Int = 20
        const val MAX_THINKING_PREVIEW_LINE_CHARS: Int = 512
    }
}

public enum class ToolBoxState {
    PENDING,
    SUCCESS,
    ERROR,
}

/**
 * Tool execution status box showing tool name, compact args, live partial output, and expand/collapse preview.
 */
public class ToolExecutionComponent(
    public val toolCallId: String,
    public val toolName: String,
    private val args: JsonObject,
    private var expanded: Boolean = false,
) : Component {
    private var state: ToolBoxState = ToolBoxState.PENDING
    private var outputText: String = ""
    private var details: JsonElement? = null
    private var cachedContentThemeVersion: Long = -1L
    private var cachedHeader: String? = null
    private var cachedBody: String? = null
    private var cachedBodyComputed: Boolean = false
    private var cachedWidth: Int = -1
    private var cachedThemeVersion: Long = -1L
    private var cachedLines: List<String>? = null

    private fun invalidateContent() {
        cachedHeader = null
        cachedBody = null
        cachedBodyComputed = false
        cachedLines = null
    }

    public fun setExpanded(value: Boolean) {
        if (expanded != value) {
            expanded = value
            cachedBody = null
            cachedBodyComputed = false
            cachedLines = null
        }
    }

    public fun updatePartial(result: AgentToolResult) {
        val next = extractToolOutputText(result)
        if (outputText != next || details != result.details) {
            outputText = next
            details = result.details
            invalidateContent()
        }
    }

    public fun complete(result: AgentToolResult, isError: Boolean) {
        val nextState = if (isError || result.isError) ToolBoxState.ERROR else ToolBoxState.SUCCESS
        val nextOutput = extractToolOutputText(result)
        if (state != nextState || outputText != nextOutput || details != result.details) {
            state = nextState
            outputText = nextOutput
            details = result.details
            invalidateContent()
        }
    }

    override fun invalidate() {
        cachedWidth = -1
        cachedLines = null
    }

    override fun render(width: Int): List<String> {
        val themeVer = InteractiveTheme.version
        if (cachedWidth == width && cachedThemeVersion == themeVer && cachedLines != null) {
            return cachedLines!!
        }
        if (cachedContentThemeVersion != themeVer || cachedHeader == null || !cachedBodyComputed) {
            cachedHeader = ToolRenderers.renderHeader(toolName, args, state, details)
            cachedBody = ToolRenderers.renderBody(toolName, args, outputText, details, expanded)
            cachedBodyComputed = true
            cachedContentThemeVersion = themeVer
        }
        val borderColor = when (state) {
            ToolBoxState.PENDING -> InteractiveTheme::warning
            ToolBoxState.SUCCESS -> InteractiveTheme::success
            ToolBoxState.ERROR -> InteractiveTheme::error
        }
        val box = Box(paddingX = 1, paddingY = 0, bordered = true, borderColorFn = borderColor)
        box.addChild(Text(cachedHeader!!))

        val body = cachedBody
        if (!body.isNullOrBlank()) {
            box.addChild(Text(body))
        }
        val rendered = box.render(width)
        cachedWidth = width
        cachedThemeVersion = themeVer
        cachedLines = rendered
        return rendered
    }

    private fun extractToolOutputText(result: AgentToolResult): String {
        val blocks = result.content
        if (blocks.isEmpty()) return ""
        if (blocks.size == 1) {
            return (blocks[0] as? TextContent)?.text.orEmpty()
        }
        val sb = StringBuilder()
        var first = true
        for (block in blocks) {
            if (block is TextContent) {
                if (!first) sb.append('\n')
                first = false
                sb.append(block.text)
            }
        }
        return sb.toString()
    }
}

/**
 * Renders direct `!bash` / `!!bash` command output in the transcript with live streaming chunks.
 */
public class BashExecutionComponent(
    private val command: String,
    private val excludedFromContext: Boolean,
    private var result: ProcessResult? = null,
) : Component {
    private val liveOutput = StringBuilder()
    private var cachedWidth: Int = -1
    private var cachedThemeVersion: Long = -1L
    private var cachedLines: List<String>? = null

    public fun appendLiveChunk(chunk: String) {
        if (chunk.isEmpty()) return
        liveOutput.append(chunk)
        if (liveOutput.length > 64 * 1024) {
            liveOutput.deleteRange(0, liveOutput.length - 48 * 1024)
        }
        cachedLines = null
    }

    public fun setResult(res: ProcessResult) {
        result = res
        cachedLines = null
    }

    override fun invalidate() {
        cachedWidth = -1
        cachedLines = null
    }

    override fun render(width: Int): List<String> {
        val themeVer = InteractiveTheme.version
        if (cachedWidth == width && cachedThemeVersion == themeVer && cachedLines != null) {
            return cachedLines!!
        }
        val res = result
        val borderFn: (String) -> String = when {
            excludedFromContext -> InteractiveTheme::dim
            res == null -> InteractiveTheme::bashBorder
            res.cancelled -> InteractiveTheme::warning
            res.exitCode == 0 && !res.timedOut -> InteractiveTheme::success
            else -> InteractiveTheme::error
        }
        val box = Box(paddingX = 1, bordered = true, borderColorFn = borderFn)
        val prefix = if (excludedFromContext) "!! " else "! "
        val status = when {
            res == null -> InteractiveTheme.warning("(running… Esc to cancel)")
            res.cancelled -> InteractiveTheme.warning("(cancelled)")
            res.timedOut -> InteractiveTheme.error("(timed out)")
            else -> InteractiveTheme.dim("(exit ${res.exitCode ?: "?"})")
        }
        box.addChild(Text("${AnsiColors.bold(prefix + command)} $status"))
        val outputToShow = res?.output?.takeIf { it.isNotBlank() } ?: liveOutput.toString()
        if (outputToShow.isNotBlank()) {
            val shown = formatCollapsedTailPreview(outputToShow, maxTailLines = 16)
            box.addChild(Text(shown))
        }
        val rendered = box.render(width)
        cachedWidth = width
        cachedThemeVersion = themeVer
        cachedLines = rendered
        return rendered
    }
}

/**
 * Simple informational / notice line inside the transcript.
 */
public class SystemNoticeComponent(
    private val text: String,
    private val style: (String) -> String = InteractiveTheme::dim,
) : Component {
    private val textComponent = Text(style(text), paddingX = 1)

    override fun invalidate() {
        textComponent.invalidate()
    }

    override fun render(width: Int): List<String> = textComponent.render(width)
}

/**
 * Two-line bottom status bar displaying workspace, session name, cumulative tokens/cost,
 * context window usage percentage, active model, thinking level, and connected MCP servers.
 */
public class FooterComponent(
    private val session: AgentSession,
) : Component {
    private var cachedMessagesRef: List<AgentMessage>? = null
    private var cachedStats: SessionStats? = null
    private var cachedEstTokens: Long = 0L

    private var cachedWidth: Int = -1
    private var cachedModel: Model? = null
    private var cachedThinkingLevel: ThinkingLevel? = null
    private var cachedSessionName: String? = null
    private var cachedMcpConnected: Int = -1
    private var cachedMcpTotal: Int = -1
    private var cachedThemeVersion: Long = -1L
    private var cachedLines: List<String>? = null

    override fun invalidate() {
        cachedWidth = -1
        cachedLines = null
    }

    override fun render(width: Int): List<String> {
        val msgs = session.messages
        val messagesChanged = msgs !== cachedMessagesRef
        val stats: SessionStats
        val estTokens: Long
        if (messagesChanged || cachedStats == null) {
            stats = session.getSessionStats()
            estTokens = estimateContextTokens(msgs)
            cachedMessagesRef = msgs
            cachedStats = stats
            cachedEstTokens = estTokens
        } else {
            stats = cachedStats!!
            estTokens = cachedEstTokens
        }

        val model = session.model
        val thinking = session.thinkingLevel
        val sessionName = session.sessionName
        val (mcpConnected, mcpTotal) = session.mcpManager?.getStatusCounts() ?: (0 to 0)
        val themeVer = InteractiveTheme.version

        if (
            !messagesChanged &&
            cachedLines != null &&
            cachedWidth == width &&
            cachedModel == model &&
            cachedThinkingLevel == thinking &&
            cachedSessionName == sessionName &&
            cachedMcpConnected == mcpConnected &&
            cachedMcpTotal == mcpTotal &&
            cachedThemeVersion == themeVer
        ) {
            return cachedLines!!
        }

        val ctxWindow = model.contextWindow.coerceAtLeast(1)
        val pct = ((estTokens.toDouble() / ctxWindow) * 100.0).roundToInt().coerceIn(0, 999)
        val pctLabel = "${pct}%/${ctxWindow / 1000}k"
        val pctStyled = when {
            pct >= 90 -> InteractiveTheme.error(pctLabel)
            pct >= 70 -> InteractiveTheme.warning(pctLabel)
            else -> InteractiveTheme.dim(pctLabel)
        }

        val sessionTag = sessionName?.takeIf { it.isNotBlank() }?.let { " • $it" }.orEmpty()
        val line1 = InteractiveTheme.dim(truncateToWidth("${session.cwd}$sessionTag", width))

        val costStr = formatUsd(stats.cost)
        val left = InteractiveTheme.dim(
            "↑${formatCount(stats.tokens.input)} ↓${formatCount(stats.tokens.output)} $costStr ",
        ) + pctStyled

        val mcpBadge = if (mcpTotal == 0) "" else " • mcp:$mcpConnected/$mcpTotal"
        val right = InteractiveTheme.dim(
            "(${model.provider}) ${model.id} • ${thinking.name.lowercase()}$mcpBadge",
        )

        val leftW = visibleWidth(left)
        val rightW = visibleWidth(right)
        val line2 = if (leftW + rightW + 2 <= width) {
            left + " ".repeat(width - leftW - rightW) + right
        } else {
            truncateToWidth("$left  $right", width)
        }
        val rendered = listOf(padToWidth(line1, width), padToWidth(line2, width))
        cachedWidth = width
        cachedModel = model
        cachedThinkingLevel = thinking
        cachedSessionName = sessionName
        cachedMcpConnected = mcpConnected
        cachedMcpTotal = mcpTotal
        cachedThemeVersion = themeVer
        cachedLines = rendered
        return rendered
    }

    private fun formatCount(n: Long): String = when {
        n >= 1_000_000L -> "${(n / 100_000L) / 10.0}M"
        n >= 1_000L -> "${(n / 100L) / 10.0}k"
        else -> n.toString()
    }

    private fun formatUsd(cost: Double): String {
        val cents = (cost * 10_000.0).roundToInt()
        val whole = cents / 10_000
        val frac = (cents % 10_000).toString().padStart(4, '0')
        return "$$whole.$frac"
    }
}

/**
 * Extracts at most [maxPreview] leading lines from [text] without splitting the entire payload,
 * counting remaining newlines in a single zero-allocation scan.
 */
private fun formatCollapsedHeadPreview(text: String, maxPreview: Int): String {
    val len = text.length
    val sb = StringBuilder(minOf(len, 1024))
    var pos = 0
    var lines = 0
    while (pos <= len && lines < maxPreview) {
        val nl = text.indexOf('\n', pos)
        val end = if (nl < 0) len else nl
        val trimEnd = if (end > pos && text[end - 1] == '\r') end - 1 else end
        if (lines > 0) sb.append('\n')
        sb.append(text, pos, trimEnd)
        lines++
        if (nl < 0) return sb.toString()
        pos = nl + 1
    }
    var remaining = 1
    var scan = pos
    while (scan < len) {
        if (text[scan] == '\n') remaining++
        scan++
    }
    sb.append('\n')
    sb.append(InteractiveTheme.dim("… ($remaining more lines; press Ctrl+O to toggle)"))
    return sb.toString()
}

/**
 * Extracts at most [maxTailLines] trailing lines from [raw] without splitting megabyte bash output.
 */
private fun formatCollapsedTailPreview(raw: String, maxTailLines: Int): String {
    var end = raw.length
    while (end > 0 && raw[end - 1].isWhitespace()) end--
    if (end == 0) return ""

    var pos = end
    var newlinesFound = 0
    var sliceStart = 0
    while (pos > 0) {
        val prevNl = raw.lastIndexOf('\n', pos - 1)
        if (prevNl < 0) {
            sliceStart = 0
            break
        }
        newlinesFound++
        if (newlinesFound == maxTailLines) {
            sliceStart = prevNl + 1
            break
        }
        pos = prevNl
    }

    var earlierLines = 0
    if (sliceStart > 0) {
        earlierLines = 1
        var scan = 0
        val stop = sliceStart - 1
        while (scan < stop) {
            if (raw[scan] == '\n') earlierLines++
            scan++
        }
    }

    val tailSlice = raw.substring(sliceStart, end)
    val cleanTail = if ('\r' in tailSlice) tailSlice.replace("\r\n", "\n") else tailSlice
    return if (earlierLines > 0) {
        InteractiveTheme.dim("… ($earlierLines earlier lines)\n") + cleanTail
    } else {
        cleanTail
    }
}
