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
import dev.pi.coding.mcp.McpConnectionStatus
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
    private var cachedLines: List<String>? = null

    override fun invalidate() {
        cachedWidth = -1
        cachedLines = null
    }

    override fun render(width: Int): List<String> {
        val mcpSnaps = session.mcpManager?.getSnapshots().orEmpty()
        val mcpTotal = mcpSnaps.size
        val mcpConnected = if (mcpTotal == 0) 0 else mcpSnaps.count { it.status == McpConnectionStatus.CONNECTED }
        val model = session.model
        if (
            cachedLines != null &&
            cachedWidth == width &&
            cachedModel == model &&
            cachedMcpConnected == mcpConnected &&
            cachedMcpTotal == mcpTotal
        ) {
            return cachedLines!!
        }

        val mcpInfo = if (mcpTotal == 0) "" else " • MCP $mcpConnected/$mcpTotal"
        val title = InteractiveTheme.accentBold("π pi-kmp") + " " + InteractiveTheme.dim("v$PI_KMP_VERSION") +
            "  " + InteractiveTheme.dim("${model.provider}/${model.id}$mcpInfo")
        val hints = InteractiveTheme.dim(
            "/help commands • !cmd bash • Shift+Tab thinking • Ctrl+O tools • Ctrl+T thinking view • Esc abort • Ctrl+C clear/quit",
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
    private var extractedText: String = extractText(message)
    private val markdown = Markdown(text = extractedText, paddingX = 2, theme = InteractiveTheme.markdownTheme)
    private var cachedWidth: Int = -1
    private var cachedLines: List<String>? = null

    public fun update(next: AssistantMessage) {
        if (message === next) return
        message = next
        val nextText = extractText(next)
        extractedText = nextText
        markdown.setText(nextText)
        cachedLines = null
    }

    public fun setShowThinking(show: Boolean) {
        if (showThinking != show) {
            showThinking = show
            cachedLines = null
        }
    }

    override fun invalidate() {
        cachedWidth = -1
        cachedLines = null
        markdown.invalidate()
    }

    override fun render(width: Int): List<String> {
        if (cachedWidth == width && cachedLines != null) {
            return cachedLines!!
        }
        val out = mutableListOf<String>()
        out += ""
        out += InteractiveTheme.accentBold("◆ Assistant") + " " + InteractiveTheme.dim("(${message.model})")

        val thinkingText = extractThinking(message)
        if (thinkingText.isNotEmpty()) {
            if (showThinking) {
                val innerW = (width - 4).coerceAtLeast(8)
                val thinkingLines = thinkingText.lines()
                val previewCount = minOf(thinkingLines.size, 20)
                for (i in 0 until previewCount) {
                    out += "  " + InteractiveTheme.thinking("│ " + truncateToWidth(thinkingLines[i], innerW))
                }
                if (thinkingLines.size > 20) {
                    out += "  " + InteractiveTheme.dim("│ … (${thinkingLines.size - 20} more thinking lines; Ctrl+T to fold)")
                }
            } else {
                out += "  " + InteractiveTheme.dim("▸ Thinking… (${thinkingText.length} chars; press Ctrl+T to expand)")
            }
        }

        if (extractedText.isNotEmpty()) {
            out.addAll(markdown.render(width))
        }

        when (message.stopReason) {
            StopReason.ERROR -> out += "  " + InteractiveTheme.error("✖ Error: ${message.errorMessage ?: "Request failed"}")
            StopReason.ABORTED -> out += "  " + InteractiveTheme.warning("◼ Aborted")
            StopReason.LENGTH -> out += "  " + InteractiveTheme.warning("⚠ Output truncated (max token limit reached)")
            else -> Unit
        }
        cachedWidth = width
        cachedLines = out
        return out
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
    args: JsonObject,
    private var expanded: Boolean = false,
) : Component {
    private var state: ToolBoxState = ToolBoxState.PENDING
    private var argsSummary: String = formatArgsSummary(args)
    private var outputText: String = ""
    private var cachedWidth: Int = -1
    private var cachedLines: List<String>? = null

    public fun setExpanded(value: Boolean) {
        if (expanded != value) {
            expanded = value
            cachedLines = null
        }
    }

    public fun updatePartial(result: AgentToolResult) {
        val next = result.content.filterIsInstance<TextContent>().joinToString("\n") { it.text }
        if (outputText != next) {
            outputText = next
            cachedLines = null
        }
    }

    public fun complete(result: AgentToolResult, isError: Boolean) {
        val nextState = if (isError || result.isError) ToolBoxState.ERROR else ToolBoxState.SUCCESS
        val nextOutput = result.content.filterIsInstance<TextContent>().joinToString("\n") { it.text }
        if (state != nextState || outputText != nextOutput) {
            state = nextState
            outputText = nextOutput
            cachedLines = null
        }
    }

    override fun invalidate() {
        cachedWidth = -1
        cachedLines = null
    }

    override fun render(width: Int): List<String> {
        if (cachedWidth == width && cachedLines != null) {
            return cachedLines!!
        }
        val (icon, borderColor) = when (state) {
            ToolBoxState.PENDING -> InteractiveTheme.warning("⋯") to InteractiveTheme::warning
            ToolBoxState.SUCCESS -> InteractiveTheme.success("✓") to InteractiveTheme::success
            ToolBoxState.ERROR -> InteractiveTheme.error("✗") to InteractiveTheme::error
        }
        val box = Box(paddingX = 1, paddingY = 0, bordered = true, borderColorFn = borderColor)
        val header = "$icon ${AnsiColors.bold(toolName)} ${InteractiveTheme.dim(argsSummary)}"
        box.addChild(Text(header))

        if (outputText.isNotBlank()) {
            val allLines = outputText.replace("\r\n", "\n").split('\n')
            val maxPreview = 8
            val shown = if (expanded || allLines.size <= maxPreview) {
                allLines.joinToString("\n")
            } else {
                allLines.take(maxPreview).joinToString("\n") +
                    "\n" + InteractiveTheme.dim("… (${allLines.size - maxPreview} more lines; press Ctrl+O to toggle)")
            }
            box.addChild(Text(InteractiveTheme.dim(shown)))
        }
        val rendered = box.render(width)
        cachedWidth = width
        cachedLines = rendered
        return rendered
    }

    private fun formatArgsSummary(args: JsonObject): String {
        if (args.isEmpty()) return "{}"
        val raw = PiAiJson.encodeToString(JsonObject.serializer(), args)
        return if (raw.length > 80) raw.take(77) + "..." else raw
    }
}

/**
 * Renders direct `!bash` / `!!bash` command output in the transcript.
 */
public class BashExecutionComponent(
    private val command: String,
    private val excludedFromContext: Boolean,
    private var result: ProcessResult? = null,
) : Component {
    private var cachedWidth: Int = -1
    private var cachedLines: List<String>? = null

    public fun setResult(res: ProcessResult) {
        result = res
        cachedLines = null
    }

    override fun invalidate() {
        cachedWidth = -1
        cachedLines = null
    }

    override fun render(width: Int): List<String> {
        if (cachedWidth == width && cachedLines != null) {
            return cachedLines!!
        }
        val res = result
        val borderFn: (String) -> String = when {
            excludedFromContext -> InteractiveTheme::dim
            res == null -> InteractiveTheme::bashBorder
            res.exitCode == 0 && !res.timedOut -> InteractiveTheme::success
            else -> InteractiveTheme::error
        }
        val box = Box(paddingX = 1, bordered = true, borderColorFn = borderFn)
        val prefix = if (excludedFromContext) "!! " else "! "
        val status = when {
            res == null -> InteractiveTheme.warning("(running...)")
            res.timedOut -> InteractiveTheme.error("(timed out)")
            else -> InteractiveTheme.dim("(exit ${res.exitCode ?: "?"})")
        }
        box.addChild(Text("${AnsiColors.bold(prefix + command)} $status"))
        if (res != null && res.output.isNotBlank()) {
            val lines = res.output.replace("\r\n", "\n").trimEnd().split('\n')
            val shown = if (lines.size > 16) {
                InteractiveTheme.dim("… (${lines.size - 16} earlier lines)\n") + lines.takeLast(16).joinToString("\n")
            } else {
                lines.joinToString("\n")
            }
            box.addChild(Text(shown))
        }
        val rendered = box.render(width)
        cachedWidth = width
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
        val mcpSnaps = session.mcpManager?.getSnapshots().orEmpty()
        val mcpTotal = mcpSnaps.size
        val mcpConnected = if (mcpTotal == 0) 0 else mcpSnaps.count { it.status == McpConnectionStatus.CONNECTED }

        if (
            !messagesChanged &&
            cachedLines != null &&
            cachedWidth == width &&
            cachedModel == model &&
            cachedThinkingLevel == thinking &&
            cachedSessionName == sessionName &&
            cachedMcpConnected == mcpConnected &&
            cachedMcpTotal == mcpTotal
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
