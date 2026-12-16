package dev.pi.coding.modes.interactive

import dev.pi.agent.AgentToolResult
import dev.pi.ai.model.AssistantMessage
import dev.pi.ai.model.PiAiJson
import dev.pi.ai.model.StopReason
import dev.pi.ai.model.TextContent
import dev.pi.ai.model.ThinkingContent
import dev.pi.coding.cli.PI_KMP_VERSION
import dev.pi.coding.compaction.estimateContextTokens
import dev.pi.coding.mcp.McpConnectionStatus
import dev.pi.coding.platform.ProcessResult
import dev.pi.coding.runtime.AgentSession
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
    override fun render(width: Int): List<String> {
        val mcpSnaps = session.mcpManager?.getSnapshots().orEmpty()
        val mcpInfo = if (mcpSnaps.isEmpty()) "" else {
            val connected = mcpSnaps.count { it.status == McpConnectionStatus.CONNECTED }
            " • MCP $connected/${mcpSnaps.size}"
        }
        val title = InteractiveTheme.accentBold("π pi-kmp") + " " + InteractiveTheme.dim("v$PI_KMP_VERSION") +
            "  " + InteractiveTheme.dim("${session.model.provider}/${session.model.id}$mcpInfo")
        val hints = InteractiveTheme.dim(
            "/help commands • !cmd bash • Shift+Tab thinking • Ctrl+O tools • Ctrl+T thinking view • Esc abort • Ctrl+C clear/quit",
        )
        return listOf(
            truncateToWidth(title, width),
            truncateToWidth(hints, width),
            InteractiveTheme.dim("─".repeat(width.coerceAtLeast(10))),
        )
    }
}

/**
 * Styled user message block in the chat transcript.
 */
public class UserMessageComponent(
    private val text: String,
) : Component {
    private val md = Markdown(text = text, paddingX = 2, theme = InteractiveTheme.markdownTheme)

    override fun render(width: Int): List<String> {
        val out = mutableListOf<String>()
        out += ""
        out += InteractiveTheme.userLabel("▸ You")
        out.addAll(md.render(width))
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
    private val markdown = Markdown(text = "", paddingX = 2, theme = InteractiveTheme.markdownTheme)

    public fun update(next: AssistantMessage) {
        message = next
        markdown.setText(extractText(next))
    }

    public fun setShowThinking(show: Boolean) {
        showThinking = show
    }

    override fun render(width: Int): List<String> {
        val out = mutableListOf<String>()
        out += ""
        out += InteractiveTheme.accentBold("◆ Assistant") + " " + InteractiveTheme.dim("(${message.model})")

        val thinkingText = message.content.filterIsInstance<ThinkingContent>()
            .joinToString("\n\n") { it.thinking }
            .trim()
        if (thinkingText.isNotEmpty()) {
            if (showThinking) {
                val innerW = (width - 4).coerceAtLeast(8)
                val preview = thinkingText.lines().take(20)
                for (line in preview) {
                    out += "  " + InteractiveTheme.thinking("│ " + truncateToWidth(line, innerW))
                }
                if (thinkingText.lines().size > 20) {
                    out += "  " + InteractiveTheme.dim("│ … (${thinkingText.lines().size - 20} more thinking lines; Ctrl+T to fold)")
                }
            } else {
                out += "  " + InteractiveTheme.dim("▸ Thinking… (${thinkingText.length} chars; press Ctrl+T to expand)")
            }
        }

        val text = extractText(message)
        if (text.isNotEmpty()) {
            markdown.setText(text)
            out.addAll(markdown.render(width))
        }

        when (message.stopReason) {
            StopReason.ERROR -> out += "  " + InteractiveTheme.error("✖ Error: ${message.errorMessage ?: "Request failed"}")
            StopReason.ABORTED -> out += "  " + InteractiveTheme.warning("◼ Aborted")
            StopReason.LENGTH -> out += "  " + InteractiveTheme.warning("⚠ Output truncated (max token limit reached)")
            else -> Unit
        }
        return out
    }

    private fun extractText(msg: AssistantMessage): String =
        msg.content.filterIsInstance<TextContent>().joinToString("") { it.text }.trim()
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

    public fun setExpanded(value: Boolean) {
        expanded = value
    }

    public fun updatePartial(result: AgentToolResult) {
        outputText = result.content.filterIsInstance<TextContent>().joinToString("\n") { it.text }
    }

    public fun complete(result: AgentToolResult, isError: Boolean) {
        state = if (isError || result.isError) ToolBoxState.ERROR else ToolBoxState.SUCCESS
        outputText = result.content.filterIsInstance<TextContent>().joinToString("\n") { it.text }
    }

    override fun render(width: Int): List<String> {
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
        return box.render(width)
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
    public fun setResult(res: ProcessResult) {
        result = res
    }

    override fun render(width: Int): List<String> {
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
        return box.render(width)
    }
}

/**
 * Simple informational / notice line inside the transcript.
 */
public class SystemNoticeComponent(
    private val text: String,
    private val style: (String) -> String = InteractiveTheme::dim,
) : Component {
    override fun render(width: Int): List<String> =
        Text(style(text), paddingX = 1).render(width)
}

/**
 * Two-line bottom status bar displaying workspace, session name, cumulative tokens/cost,
 * context window usage percentage, active model, thinking level, and connected MCP servers.
 */
public class FooterComponent(
    private val session: AgentSession,
) : Component {
    override fun render(width: Int): List<String> {
        val stats = session.getSessionStats()
        val estTokens = estimateContextTokens(session.messages)
        val ctxWindow = session.model.contextWindow.coerceAtLeast(1)
        val pct = ((estTokens.toDouble() / ctxWindow) * 100.0).roundToInt().coerceIn(0, 999)
        val pctLabel = "${pct}%/${ctxWindow / 1000}k"
        val pctStyled = when {
            pct >= 90 -> InteractiveTheme.error(pctLabel)
            pct >= 70 -> InteractiveTheme.warning(pctLabel)
            else -> InteractiveTheme.dim(pctLabel)
        }

        val sessionTag = session.sessionName?.takeIf { it.isNotBlank() }?.let { " • $it" }.orEmpty()
        val line1 = InteractiveTheme.dim(truncateToWidth("${session.cwd}$sessionTag", width))

        val costStr = formatUsd(stats.cost)
        val left = InteractiveTheme.dim(
            "↑${formatCount(stats.tokens.input)} ↓${formatCount(stats.tokens.output)} $costStr ",
        ) + pctStyled

        val mcpSnaps = session.mcpManager?.getSnapshots().orEmpty()
        val mcpBadge = if (mcpSnaps.isEmpty()) "" else {
            val ok = mcpSnaps.count { it.status == McpConnectionStatus.CONNECTED }
            " • mcp:$ok/${mcpSnaps.size}"
        }
        val right = InteractiveTheme.dim(
            "(${session.model.provider}) ${session.model.id} • ${session.thinkingLevel.name.lowercase()}$mcpBadge",
        )

        val leftW = visibleWidth(left)
        val rightW = visibleWidth(right)
        val line2 = if (leftW + rightW + 2 <= width) {
            left + " ".repeat(width - leftW - rightW) + right
        } else {
            truncateToWidth("$left  $right", width)
        }
        return listOf(padToWidth(line1, width), padToWidth(line2, width))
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
