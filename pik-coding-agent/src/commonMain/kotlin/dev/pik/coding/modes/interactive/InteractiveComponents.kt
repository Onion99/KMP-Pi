package dev.pik.coding.modes.interactive

import dev.pik.agent.AgentMessage
import dev.pik.agent.AgentToolResult
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.Model
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ThinkingContent
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.model.isCliBackend
import dev.pik.cli.config.CliPermissionPolicy
import dev.pik.coding.cli.PIK_VERSION
import dev.pik.coding.compaction.estimateContextTokens
import dev.pik.coding.loop.LoopRunSnapshot
import dev.pik.coding.loop.LoopRunStatus
import dev.pik.coding.loop.TrackRunStatus
import dev.pik.coding.mcp.McpConnectionStatus
import dev.pik.coding.platform.ProcessResult
import dev.pik.coding.platform.userHomeDir
import dev.pik.coding.runtime.AgentSession
import dev.pik.coding.runtime.SessionStats
import dev.pik.tui.components.BorderStyle
import dev.pik.tui.components.Box
import dev.pik.tui.components.Markdown
import dev.pik.tui.components.Spacer
import dev.pik.tui.components.Text
import dev.pik.tui.core.Component
import dev.pik.tui.core.SizedComponent
import dev.pik.tui.util.AnsiColors
import dev.pik.tui.util.padToWidth
import dev.pik.tui.util.stripAnsi
import dev.pik.tui.util.truncateToWidth
import dev.pik.tui.util.visibleWidth
import dev.pik.tui.util.wrapTextWithAnsi
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlin.concurrent.Volatile
import kotlin.math.roundToInt
import kotlin.math.roundToLong

internal fun compactWorkspacePath(cwd: String): String {
    val normCwd = cwd.replace('\\', '/')
    val home = runCatching { userHomeDir().replace('\\', '/').trimEnd('/') }.getOrNull().orEmpty()
    if (home.isNotEmpty() && normCwd.startsWith(home, ignoreCase = true)) {
        val rest = normCwd.removePrefix(normCwd.substring(0, home.length))
        if (rest.isEmpty() || rest.startsWith('/')) {
            return "~$rest"
        }
    }
    return normCwd
}

internal fun spreadLeftRight(left: String, right: String, width: Int): String {
    if (width <= 0) return ""
    val lw = visibleWidth(left)
    val rw = visibleWidth(right)
    if (lw + rw + 1 <= width) {
        return left + " ".repeat(width - lw - rw) + right
    }
    if (rw == 0) {
        return truncateToWidth(left, width, pad = true)
    }
    val naturalLeft = width - rw - 1
    if (naturalLeft >= 12 || lw <= naturalLeft) {
        val leftBudget = naturalLeft.coerceAtLeast(1)
        val fittedLeft = truncateToWidth(left, leftBudget)
        val gap = (width - visibleWidth(fittedLeft) - rw).coerceAtLeast(1)
        return fittedLeft + " ".repeat(gap) + right
    }
    val minLeft = minOf(lw, maxOf(8, width * 55 / 100)).coerceAtMost((width - 2).coerceAtLeast(1))
    val rightBudget = width - minLeft - 1
    return if (rightBudget >= 4) {
        val fittedLeft = truncateToWidth(left, minLeft)
        val fittedRight = truncateToWidth(right, rightBudget)
        val gap = (width - visibleWidth(fittedLeft) - visibleWidth(fittedRight)).coerceAtLeast(1)
        fittedLeft + " ".repeat(gap) + fittedRight
    } else {
        truncateToWidth(left, width, pad = true)
    }
}

internal fun formatTokenCount(n: Long): String = when {
    n >= 1_000_000L -> "${(n / 100_000L) / 10.0}M"
    n >= 1_000L -> "${(n / 100L) / 10.0}k"
    else -> n.toString()
}

internal fun formatCostUsd(cost: Double): String {
    if (!cost.isFinite() || cost <= 0.0) return "$0.0000"
    val tenThousandths = (cost * 10_000.0).roundToLong()
    val whole = tenThousandths / 10_000L
    val frac = (tenThousandths % 10_000L).toString().padStart(4, '0')
    return "$$whole.$frac"
}

/**
 * Slim adaptive top header bar (v2 GRIS pure-orthogonal system):
 * - Single-column / split mode (`HAIRLINE` & `WATERCOLOR`): understated `pik` wordmark + stage/model
 *   over an inset continuous RGB-feathered horizontal hairline.
 * - `MONOLITH` wide mode: symmetrical 3-part horizon (`pik  <cwd>` | context meter | `model · thinking`)
 *   over a full-width continuous RGB-feathered hairline.
 */
public class HeaderComponent(
    private val session: AgentSession,
    private val isSplitActive: () -> Boolean = { false },
    private val toolCountProvider: () -> Int = { 0 },
    private val scrollInfoProvider: () -> Pair<Boolean, Int> = { true to 0 },
    private val sessionProvider: () -> AgentSession = { session },
) : Component {
    private val shortCwd: String = compactWorkspacePath(session.cwd)
    private var cachedSessionRef: AgentSession? = null
    private var cachedMessagesRef: List<AgentMessage>? = null
    private var cachedEstTokens: Long = 0L
    private var cachedWidth: Int = -1
    private var cachedModel: Model? = null
    private var cachedThinking: ThinkingLevel? = null
    private var cachedMcpConnected: Int = -1
    private var cachedMcpTotal: Int = -1
    private var cachedSplit: Boolean = false
    private var cachedToolCount: Int = -1
    private var cachedFollowing: Boolean = true
    private var cachedLinesBelow: Int = 0
    private var cachedCliBadge: String = ""
    private var cachedThemeVersion: Long = -1L
    private var cachedLines: List<String>? = null

    override fun invalidate() {
        cachedWidth = -1
        cachedLines = null
    }

    override fun render(width: Int): List<String> {
        val activeSession = sessionProvider()
        val (mcpConnected, mcpTotal) = activeSession.mcpManager?.getStatusCounts() ?: (0 to 0)
        val model = activeSession.model
        val thinking = activeSession.thinkingLevel
        val split = isSplitActive()
        val toolCount = toolCountProvider()
        val (following, linesBelow) = scrollInfoProvider()
        val themeVer = InteractiveTheme.version
        val style = InteractiveTheme.current.style
        val msgs = activeSession.messages
        val prevEstTokens = cachedEstTokens
        val msgsChanged = msgs !== cachedMessagesRef || activeSession !== cachedSessionRef
        val estTokens = if (style == PikTuiStyle.MONOLITH) {
            if (msgsChanged) {
                estimateContextTokens(msgs)
            } else {
                prevEstTokens
            }
        } else {
            prevEstTokens
        }

        if (
            cachedLines != null &&
            cachedSessionRef === activeSession &&
            cachedWidth == width &&
            cachedModel == model &&
            cachedThinking == thinking &&
            cachedMcpConnected == mcpConnected &&
            cachedMcpTotal == mcpTotal &&
            cachedSplit == split &&
            cachedToolCount == toolCount &&
            cachedFollowing == following &&
            cachedLinesBelow == linesBelow &&
            cachedThemeVersion == themeVer &&
            (style != PikTuiStyle.MONOLITH || (!msgsChanged && estTokens == prevEstTokens))
        ) {
            return cachedLines!!
        }
        cachedSessionRef = activeSession
        if (style == PikTuiStyle.MONOLITH) {
            cachedMessagesRef = msgs
            cachedEstTokens = estTokens
        }

        val stageColor = InteractiveTheme.effortColor(thinking)
        val stageRgb = InteractiveTheme.chapterRgb(thinking)

        val row0: String
        val row1: String
        if (style == PikTuiStyle.CLASSIC_BOXED) {
            val left = if (split) {
                " " + InteractiveTheme.accentBold("π pik") + InteractiveTheme.muted(" · Conversation")
            } else {
                " " + InteractiveTheme.accentBold("π pik") + " " + InteractiveTheme.muted("v$PIK_VERSION")
            }
            val right = if (split) {
                val scrollPart = if (!following && linesBelow > 0) {
                    InteractiveTheme.warning("↓ $linesBelow new · Ctrl+End")
                } else {
                    InteractiveTheme.muted(if (toolCount > 0) "$toolCount tool(s) · bottom" else "bottom")
                }
                "$scrollPart "
            } else {
                val mcpPart = if (mcpTotal == 0) {
                    ""
                } else {
                    InteractiveTheme.muted(" · ") + InteractiveTheme.secondary("MCP $mcpConnected/$mcpTotal")
                }
                val scrollPart = if (!following && linesBelow > 0) {
                    InteractiveTheme.warning("↓ $linesBelow new") + InteractiveTheme.muted(" · ")
                } else {
                    ""
                }
                scrollPart + InteractiveTheme.secondary("${model.provider}/${model.id}") +
                    InteractiveTheme.muted(" · ${thinking.name.lowercase()}") + mcpPart + " "
            }
            row0 = truncateToWidth(spreadLeftRight(left, right, width), width)
            row1 = InteractiveTheme.borderSubtle("─".repeat(width.coerceAtLeast(10)))
        } else if (style == PikTuiStyle.MONOLITH && width >= InteractiveMode.SPLIT_MIN_WIDTH) {
            val ctxWindow = model.contextWindow.coerceAtLeast(1)
            val pct = ((estTokens.toDouble() / ctxWindow) * 100.0).roundToInt().coerceIn(0, 999)
            val pctStyled = when {
                pct >= 90 -> InteractiveTheme.error("$pct%")
                pct >= 70 -> InteractiveTheme.warning("$pct%")
                else -> InteractiveTheme.secondary("$pct%")
            }
            val left = "   " + AnsiColors.bold(InteractiveTheme.primary("pik")) +
                InteractiveTheme.muted("  ${truncateToWidth(shortCwd, (width / 4).coerceAtLeast(12))}")
            val center = if (!following && linesBelow > 0) {
                InteractiveTheme.warning("↓ $linesBelow new · Ctrl+End")
            } else {
                "$pctStyled" + InteractiveTheme.muted("  ·  ${formatTokenCount(estTokens)} / ${ctxWindow / 1000}k")
            }
            val right = InteractiveTheme.secondary(model.id) +
                InteractiveTheme.muted("  ·  ") + stageColor(thinking.name.lowercase()) + "   "

            val lw = visibleWidth(left)
            val cw = visibleWidth(center)
            val rw = visibleWidth(right)
            val combined = if (lw + cw + rw + 4 <= width) {
                val cStart = ((width - cw) / 2).coerceIn(lw + 2, width - rw - cw - 2)
                val g1 = (cStart - lw).coerceAtLeast(1)
                val g2 = (width - cStart - cw - rw).coerceAtLeast(1)
                left + " ".repeat(g1) + center + " ".repeat(g2) + right
            } else {
                spreadLeftRight(left, right, width)
            }
            row0 = InteractiveTheme.fillCanvas(combined, width)
            row1 = InteractiveTheme.featheredRule(
                width = width,
                peakRgb = stageRgb,
                peakRatio = 0.5,
                peakSpread = 0.34,
                peakStrength = 0.68,
            )
        } else {
            val left = if (split) {
                "   " + AnsiColors.bold(InteractiveTheme.primary("pik"))
            } else {
                "   " + AnsiColors.bold(InteractiveTheme.primary("pik")) + InteractiveTheme.muted("  v$PIK_VERSION")
            }
            val right = if (split) {
                val scrollPart = if (!following && linesBelow > 0) {
                    InteractiveTheme.warning("↓ $linesBelow new · Ctrl+End")
                } else {
                    val stageTag = when {
                        !InteractiveTheme.current.isGrisPalette -> stageColor("thinking: ${thinking.name.lowercase()}")
                        style == PikTuiStyle.WATERCOLOR -> stageColor(InteractiveTheme.chapterTitle(thinking))
                        else -> stageColor("${thinking.name.lowercase()} · ${InteractiveTheme.chapterLabel(thinking)}")
                    }
                    val toolTag = if (toolCount > 0) InteractiveTheme.muted("   $toolCount tools") else ""
                    stageTag + toolTag
                }
                "$scrollPart   "
            } else {
                val mcpPart = if (mcpTotal == 0) {
                    ""
                } else {
                    InteractiveTheme.muted(" · ") + InteractiveTheme.secondary("mcp $mcpConnected/$mcpTotal")
                }
                val scrollPart = if (!following && linesBelow > 0) {
                    InteractiveTheme.warning("↓ $linesBelow new") + InteractiveTheme.muted(" · ")
                } else {
                    ""
                }
                scrollPart + InteractiveTheme.secondary("${model.provider}/${model.id}") +
                    InteractiveTheme.muted(" · ") + stageColor(thinking.name.lowercase()) + mcpPart + "   "
            }
            row0 = InteractiveTheme.fillCanvas(spreadLeftRight(left, right, width), width)
            val margin = if (width >= 32) 3 else 0
            val ruleW = (width - margin * 2).coerceAtLeast(4)
            val rule = InteractiveTheme.featheredRule(
                width = ruleW,
                peakRgb = stageRgb,
                peakRatio = 0.5,
                peakSpread = 0.38,
                peakStrength = if (InteractiveTheme.current.isGrisPalette) 0.66 else 0.50,
            )
            row1 = InteractiveTheme.wrapWithColumnMargins(rule, margin, margin)
        }

        val lines = listOf(row0, row1)
        cachedWidth = width
        cachedModel = model
        cachedThinking = thinking
        cachedMcpConnected = mcpConnected
        cachedMcpTotal = mcpTotal
        cachedSplit = split
        cachedToolCount = toolCount
        cachedFollowing = following
        cachedLinesBelow = linesBelow
        cachedThemeVersion = themeVer
        cachedLines = lines
        return lines
    }
}

/**
 * Calm empty-state onboarding sanctuary (v2 GRIS pure typography + continuous feathered hairlines).
 */
public class WelcomeBannerComponent(
    private val session: AgentSession,
    private val isSplitActive: () -> Boolean = { false },
    private val sessionProvider: () -> AgentSession = { session },
) : Component {
    private val shortCwd: String = compactWorkspacePath(session.cwd)
    private var cachedSessionRef: AgentSession? = null
    private var visible: Boolean = true
    private var cachedWidth: Int = -1
    private var cachedModel: Model? = null
    private var cachedThinking: ThinkingLevel? = null
    private var cachedSplit: Boolean = false
    private var cachedThemeVersion: Long = -1L
    private var cachedLines: List<String>? = null

    public fun setVisible(show: Boolean) {
        if (visible != show) {
            visible = show
            cachedLines = null
        }
    }

    override fun invalidate() {
        cachedWidth = -1
        cachedLines = null
    }

    override fun render(width: Int): List<String> {
        if (!visible) return emptyList()
        val activeSession = sessionProvider()
        val model = activeSession.model
        val thinking = activeSession.thinkingLevel
        val split = isSplitActive()
        val themeVer = InteractiveTheme.version
        if (
            cachedLines != null &&
            cachedSessionRef === activeSession &&
            cachedWidth == width &&
            cachedModel == model &&
            cachedThinking == thinking &&
            cachedSplit == split &&
            cachedThemeVersion == themeVer
        ) {
            return cachedLines!!
        }
        cachedSessionRef = activeSession

        val blank = InteractiveTheme.canvasBlank(width)
        val stageRgb = InteractiveTheme.chapterRgb(thinking)
        val stageColor = InteractiveTheme.effortColor(thinking)
        val style = InteractiveTheme.current.style

        val rendered = if (style == PikTuiStyle.CLASSIC_BOXED && width >= 60) {
            val cardW = minOf(width - 4, 68).coerceAtLeast(56)
            val card = Box(
                paddingX = 1,
                paddingY = 0,
                bordered = true,
                borderStyle = BorderStyle.ROUNDED,
                borderColorFn = InteractiveTheme::borderSubtle,
                bgFn = InteractiveTheme::surface2Bg,
                title = InteractiveTheme.accentBold("π Ready"),
                titleRight = InteractiveTheme.muted(shortCwd),
            ).apply {
                addChild(
                    Text(
                        InteractiveTheme.primary("Start coding with ") +
                            InteractiveTheme.accentBold("${model.provider}/${model.id}") +
                            InteractiveTheme.muted("  ·  ") +
                            stageColor("thinking: ${thinking.name.lowercase()}"),
                    ),
                )
                addChild(Spacer(1))
                addChild(
                    Text(
                        InteractiveTheme.accent("Ctrl+K  ") + InteractiveTheme.secondary("Command palette     ") +
                            InteractiveTheme.accent("/theme  ") + InteractiveTheme.secondary("Switch theme & style"),
                    ),
                )
                addChild(
                    Text(
                        InteractiveTheme.accent("/model  ") + InteractiveTheme.secondary("Switch model        ") +
                            InteractiveTheme.accent("Ctrl+B  ") + InteractiveTheme.secondary("Toggle inspector"),
                    ),
                )
                addChild(
                    Text(
                        InteractiveTheme.accent("!cmd    ") + InteractiveTheme.secondary("Local shell         ") +
                            InteractiveTheme.accent("Ctrl+V  ") + InteractiveTheme.secondary("Paste image or file"),
                    ),
                )
            }
            val leftPad = " ".repeat(((width - cardW) / 2).coerceAtLeast(0))
            buildList {
                add("")
                for (ln in card.render(cardW)) add(leftPad + ln)
            }
        } else if (width < 60) {
            val innerBudget = (width - 4).coerceAtLeast(1)
            listOf(
                blank,
                InteractiveTheme.fillCanvas("  " + AnsiColors.bold(InteractiveTheme.primary("pik")) + InteractiveTheme.muted("  $shortCwd"), width),
                InteractiveTheme.fillCanvas(
                    "  " + InteractiveTheme.secondary(truncateToWidth("${model.provider}/${model.id} · ${thinking.name.lowercase()}", innerBudget)),
                    width,
                ),
                blank,
                InteractiveTheme.fillCanvas(
                    "  " + truncateToWidth(
                        InteractiveTheme.accent("Ctrl+K") + InteractiveTheme.muted(" palette  ") +
                            InteractiveTheme.accent("/theme") + InteractiveTheme.muted(" style  ") +
                            InteractiveTheme.accent("/model") + InteractiveTheme.muted(" model"),
                        innerBudget,
                    ),
                    width,
                ),
            )
        } else {
            val (colL, colW, colR) = InteractiveTheme.contentColumnBounds(width)
            val cardW = minOf(colW - 6, 72).coerceAtLeast(52)
            val innerLeftPad = ((colW - cardW) / 2).coerceAtLeast(0)
            val totalLeft = colL + innerLeftPad
            val totalRight = (width - totalLeft - cardW).coerceAtLeast(0)
            val isWatercolor = InteractiveTheme.current.style == PikTuiStyle.WATERCOLOR
            val cardBg = if (isWatercolor) InteractiveTheme.current.bgSurface2 else InteractiveTheme.current.bgCanvas

            fun cardRow(content: String): String {
                val inner = InteractiveTheme.fillSurface("  $content", cardW, cardBg)
                return InteractiveTheme.wrapWithColumnMargins(inner, totalLeft, totalRight)
            }

            val topRule = InteractiveTheme.wrapWithColumnMargins(
                InteractiveTheme.featheredRule(cardW, peakRgb = stageRgb, peakRatio = 0.5, peakStrength = if (InteractiveTheme.current.isGrisPalette) 0.68 else 0.52),
                totalLeft,
                totalRight,
            )
            val botRule = InteractiveTheme.wrapWithColumnMargins(
                InteractiveTheme.featheredRule(cardW, peakRgb = InteractiveTheme.current.ruleSoftRgb, peakRatio = 0.5, peakStrength = 0.45),
                totalLeft,
                totalRight,
            )
            val titleRow = spreadLeftRight(
                AnsiColors.bold(InteractiveTheme.primary("pik")) + InteractiveTheme.muted("  ready"),
                InteractiveTheme.muted("$shortCwd  "),
                cardW - 2,
            )
            buildList {
                add(blank)
                if (!isWatercolor) add(topRule) else add(cardRow(""))
                add(cardRow(titleRow))
                val thinkingTag = if (InteractiveTheme.current.isGrisPalette) {
                    "${thinking.name.lowercase()} (${InteractiveTheme.chapterLabel(thinking)})"
                } else {
                    "thinking: ${thinking.name.lowercase()}"
                }
                add(
                    cardRow(
                        InteractiveTheme.secondary("Start coding with ") +
                            InteractiveTheme.primary("${model.provider}/${model.id}") +
                            InteractiveTheme.muted("  ·  ") +
                            stageColor(thinkingTag),
                    ),
                )
                add(cardRow(""))
                add(
                    cardRow(
                        InteractiveTheme.accent("Ctrl+K  ") + InteractiveTheme.secondary("Command palette     ") +
                            InteractiveTheme.accent("/theme  ") + InteractiveTheme.secondary("Switch theme & style"),
                    ),
                )
                add(
                    cardRow(
                        InteractiveTheme.accent("/model  ") + InteractiveTheme.secondary("Switch model        ") +
                            InteractiveTheme.accent("Ctrl+B  ") + InteractiveTheme.secondary("Toggle inspector"),
                    ),
                )
                add(
                    cardRow(
                        InteractiveTheme.accent("!cmd    ") + InteractiveTheme.secondary("Local shell         ") +
                            InteractiveTheme.accent("Ctrl+V  ") + InteractiveTheme.secondary("Paste image or file"),
                    ),
                )
                if (!isWatercolor) add(botRule) else add(cardRow(""))
            }
        }

        cachedWidth = width
        cachedModel = model
        cachedThinking = thinking
        cachedSplit = split
        cachedThemeVersion = themeVer
        cachedLines = rendered
        return rendered
    }
}

/**
 * v2 GRIS user message block adapting dynamically to [PikTuiStyle]:
 * - [PikTuiStyle.HAIRLINE]: inset 1/8 hairline left edge (`▏`) on seamless watercolor wash (`bgSurface1`).
 * - [PikTuiStyle.WATERCOLOR]: borderless inset warm blush paper wash (`bgSurface1`).
 * - [PikTuiStyle.MONOLITH]: centered 88-col horizontal architectural stanza (`── You ──` / wash / hairline).
 */
public class UserMessageComponent(
    private val text: String,
    private val imageCount: Int = 0,
) : Component {
    private val trimmedText: String = text.trim()
    private val useMarkdown: Boolean = trimmedText.isNotEmpty() && mayContainMarkdown(trimmedText)
    private val isSimpleAscii: Boolean = !useMarkdown && trimmedText.all { it.code in 0x20..0x7E }
    private var md: Markdown? = null
    private var cachedWidth: Int = -1
    private var cachedThemeVersion: Long = -1L
    private var cachedLines: List<String>? = null

    override fun invalidate() {
        cachedWidth = -1
        cachedLines = null
        if (cachedThemeVersion != InteractiveTheme.version) {
            md?.invalidate()
        }
    }

    override fun render(width: Int): List<String> {
        val themeVer = InteractiveTheme.version
        if (cachedWidth == width && cachedThemeVersion == themeVer && cachedLines != null) {
            return cachedLines!!
        }
        val pal = InteractiveTheme.current
        val style = pal.style
        val surfaceBg = pal.bgSurface1

        val (leftM, cardW, rightM) = when (style) {
            PikTuiStyle.MONOLITH -> InteractiveTheme.contentColumnBounds(width)
            PikTuiStyle.CLASSIC_BOXED -> Triple(0, width.coerceAtLeast(8), 0)
            PikTuiStyle.HAIRLINE, PikTuiStyle.WATERCOLOR -> {
                val m = minOf(3, ((width - 28) / 2).coerceAtLeast(0))
                Triple(m, (width - m * 2).coerceAtLeast(8), m)
            }
        }
        val leadCols = when (style) {
            PikTuiStyle.CLASSIC_BOXED -> 2 // "▎ "
            PikTuiStyle.HAIRLINE -> 3 // "▏  "
            PikTuiStyle.WATERCOLOR -> 2 // "  "
            PikTuiStyle.MONOLITH -> 3 // "   "
        }
        val innerW = (cardW - leadCols - 2).coerceAtLeast(8)

        val bodyLines: List<String> = when {
            trimmedText.isEmpty() -> emptyList()
            useMarkdown -> {
                val m = md ?: Markdown(text = text, paddingX = 0, theme = InteractiveTheme.markdownTheme).also { md = it }
                if (cachedThemeVersion != themeVer) m.invalidate()
                m.render(innerW)
            }
            isSimpleAscii && trimmedText.length <= innerW -> listOf(InteractiveTheme.primary(trimmedText))
            else -> wrapTextWithAnsi(InteractiveTheme.primary(trimmedText), innerW)
        }

        val attachmentBadge = when (imageCount) {
            0 -> ""
            1 -> " " + InteractiveTheme.muted("[+1 image]")
            else -> " " + InteractiveTheme.muted("[+$imageCount images]")
        }

        val out = ArrayList<String>(bodyLines.size + 4)
        out += InteractiveTheme.canvasBlank(width)

        when (style) {
            PikTuiStyle.CLASSIC_BOXED -> {
                val rail = InteractiveTheme.accent("▎")
                out += InteractiveTheme.fillSurface(
                    "$rail ${InteractiveTheme.userLabel("You")}$attachmentBadge",
                    cardW,
                    surfaceBg,
                )
                for (line in bodyLines) {
                    out += InteractiveTheme.fillSurface("$rail $line", cardW, surfaceBg)
                }
            }
            PikTuiStyle.MONOLITH -> {
                val leftPart = InteractiveTheme.accentSoft("── ") + InteractiveTheme.userLabel("You") + attachmentBadge + " "
                val remW = (cardW - visibleWidth(leftPart)).coerceAtLeast(2)
                val topRule = leftPart + InteractiveTheme.featheredRule(
                    width = remW,
                    peakRgb = pal.ruleSoftRgb,
                    edgeRgb = pal.ruleMidRgb,
                    midRgb = pal.ruleMidRgb,
                    peakRatio = 0.0,
                )
                val paintedTop = if (pal.bgCanvas.isEmpty()) topRule else InteractiveTheme.applyBg(topRule, pal.bgCanvas)
                out += InteractiveTheme.wrapWithColumnMargins(paintedTop, leftM, rightM)
                for (line in bodyLines) {
                    val row = InteractiveTheme.fillSurface("   $line", cardW, surfaceBg)
                    out += InteractiveTheme.wrapWithColumnMargins(row, leftM, rightM)
                }
                val botRule = InteractiveTheme.featheredRule(
                    width = cardW,
                    peakRgb = pal.ruleSoftRgb,
                    edgeRgb = pal.ruleEdgeRgb,
                    midRgb = pal.ruleMidRgb,
                    peakRatio = 0.5,
                )
                out += InteractiveTheme.wrapWithColumnMargins(botRule, leftM, rightM)
            }
            PikTuiStyle.WATERCOLOR -> {
                val headerRow = InteractiveTheme.fillSurface(
                    "  ${InteractiveTheme.userLabel("You")}$attachmentBadge",
                    cardW,
                    surfaceBg,
                )
                out += InteractiveTheme.wrapWithColumnMargins(headerRow, leftM, rightM)
                for (line in bodyLines) {
                    val row = InteractiveTheme.fillSurface("  $line", cardW, surfaceBg)
                    out += InteractiveTheme.wrapWithColumnMargins(row, leftM, rightM)
                }
            }
            PikTuiStyle.HAIRLINE -> {
                val headEdge = InteractiveTheme.accent("▏")
                val bodyEdge = InteractiveTheme.accentSoft("▏")
                val headerRow = InteractiveTheme.fillSurface(
                    "$headEdge  ${InteractiveTheme.userLabel("You")}$attachmentBadge",
                    cardW,
                    surfaceBg,
                )
                out += InteractiveTheme.wrapWithColumnMargins(headerRow, leftM, rightM)
                for (line in bodyLines) {
                    val row = InteractiveTheme.fillSurface("$bodyEdge  $line", cardW, surfaceBg)
                    out += InteractiveTheme.wrapWithColumnMargins(row, leftM, rightM)
                }
            }
        }

        cachedWidth = width
        cachedThemeVersion = themeVer
        cachedLines = out
        return out
    }

    private companion object {
        fun mayContainMarkdown(s: String): Boolean {
            for (i in s.indices) {
                when (s[i]) {
                    '\n', '\r', '`', '*', '_', '[', ']', '#', '>', '~', '|', '\\', '<' -> return true
                    '-', '+', '.' -> if (i <= 4) return true
                }
            }
            return false
        }
    }
}

/**
 * Live streaming assistant turn rendering Markdown text + collapsible Thinking blocks + stop reason notices.
 * Re-invalidates its internal [Markdown] cache automatically whenever [InteractiveTheme.version] changes.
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
    private var cachedMarkdownThemeVersion: Long = -1L
    private var cachedLines: List<String>? = null
    private var cachedHeaderLine: String? = null
    private var cachedHeaderWidth: Int = -1
    private var cachedHeaderModel: String? = null
    private var cachedHeaderThemeVersion: Long = -1L
    private var cachedHeaderHasThinking: Boolean = false
    private var cachedMdWrapWidth: Int = -1
    private var cachedMdWrapThemeVersion: Long = -1L
    private var cachedMdWrapIn: Array<String?> = emptyArray()
    private var cachedMdWrapOut: Array<String?> = emptyArray()
    private val mdWrapGenBox: LongArray = LongArray(1)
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
     * Returns `true` if any visible rendered line changed (letting callers skip no-op renders).
     */
    public fun appendThinkingDelta(delta: String): Boolean {
        if (delta.isEmpty()) return false
        var startIdx = 0
        if (thinkingCharCount == 0) {
            while (startIdx < delta.length && delta[startIdx].isWhitespace()) startIdx++
            if (startIdx >= delta.length) return false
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
        return visibleChanged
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
                if (!trimmedEquals(markdown.text, nextText)) {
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

    internal fun isErrorStop(): Boolean = message.stopReason == StopReason.ERROR

    override fun invalidate() {
        cachedWidth = -1
        cachedLines = null
        if (cachedMarkdownThemeVersion != InteractiveTheme.version) {
            cachedHeaderLine = null
            cachedHeaderWidth = -1
            cachedMdWrapWidth = -1
            cachedMdWrapIn = emptyArray()
            cachedMdWrapOut = emptyArray()
            cachedThinkingLines = null
            markdown.invalidate()
        }
    }

    override fun render(width: Int): List<String> {
        val themeVer = InteractiveTheme.version
        if (cachedWidth == width && cachedThemeVersion == themeVer && cachedLines != null) {
            return cachedLines!!
        }
        val pal = InteractiveTheme.current
        val (leftM, colW, rightM) = InteractiveTheme.contentColumnBounds(width)
        val isMonolith = pal.style == PikTuiStyle.MONOLITH
        val leadCols = if (isMonolith) 2 else 3
        val bodyIndent = if (isMonolith) 4 else 5

        if (cachedMarkdownThemeVersion != themeVer) {
            val canvasBg = pal.bgCanvas
            markdown.bgFn = if (canvasBg.isEmpty()) null else { row -> InteractiveTheme.applyBg(row, canvasBg) }
            markdown.invalidate()
            cachedMarkdownThemeVersion = themeVer
            cachedMdWrapWidth = -1
        }
        val showMonolithThinkingHint = isMonolith && thinkingCharCount > 0 && colW >= 54
        val headerLine = if (
            cachedHeaderLine != null &&
            cachedHeaderWidth == width &&
            cachedHeaderModel == message.model &&
            cachedHeaderThemeVersion == themeVer &&
            cachedHeaderHasThinking == showMonolithThinkingHint
        ) {
            cachedHeaderLine!!
        } else {
            val leftHdr = " ".repeat(leadCols) + AnsiColors.bold(InteractiveTheme.primary("Assistant")) +
                "   " + InteractiveTheme.muted(message.model)
            val rawHeaderLine = if (showMonolithThinkingHint) {
                spreadLeftRight(leftHdr, InteractiveTheme.muted("Ctrl+T thinking  "), colW)
            } else {
                truncateToWidth(leftHdr, colW)
            }
            InteractiveTheme.wrapWithColumnMargins(
                InteractiveTheme.fillCanvas(rawHeaderLine, colW),
                leftM,
                rightM,
            ).also {
                cachedHeaderLine = it
                cachedHeaderWidth = width
                cachedHeaderModel = message.model
                cachedHeaderThemeVersion = themeVer
                cachedHeaderHasThinking = showMonolithThinkingHint
            }
        }

        val mdPad = (bodyIndent - 2).coerceAtLeast(0) // markdown already uses paddingX = 2
        val mdTargetW = (colW - mdPad - 1).coerceAtLeast(10)
        val rawMdLines = if (hasNonBlankText) markdown.render(mdTargetW) else emptyList()
        val mdLines: List<String> = if (rawMdLines.isEmpty()) {
            emptyList()
        } else {
            val mdLeft = leftM + mdPad
            val mdRight = (width - mdLeft - mdTargetW).coerceAtLeast(0)
            if (mdLeft == 0 && mdRight == 0 && pal.bgCanvas.isEmpty()) {
                rawMdLines
            } else {
                val pref = InteractiveTheme.canvasSpaces(mdLeft)
                val suff = InteractiveTheme.canvasSpaces(mdRight)
                val canvasBg = pal.bgCanvas
                if (cachedMdWrapWidth != width || cachedMdWrapThemeVersion != themeVer) {
                    val initCap = maxOf(rawMdLines.size, 32)
                    cachedMdWrapIn = arrayOfNulls(initCap)
                    cachedMdWrapOut = arrayOfNulls(initCap)
                    cachedMdWrapWidth = width
                    cachedMdWrapThemeVersion = themeVer
                } else if (rawMdLines.size > cachedMdWrapIn.size) {
                    val nextCap = maxOf(rawMdLines.size, cachedMdWrapIn.size * 2)
                    cachedMdWrapIn = cachedMdWrapIn.copyOf(nextCap)
                    cachedMdWrapOut = cachedMdWrapOut.copyOf(nextCap)
                }
                val nextGen = ++mdWrapGenBox[0]
                MemoizedMarginLines(
                    rawLines = rawMdLines,
                    targetW = mdTargetW,
                    prefix = pref,
                    suffix = suff,
                    canvasBg = canvasBg,
                    cacheIn = cachedMdWrapIn,
                    cacheOut = cachedMdWrapOut,
                    gen = nextGen,
                    activeGenBox = mdWrapGenBox,
                )
            }
        }

        val thinkingRendered = if (thinkingCharCount > 0) {
            val existingThinking = cachedThinkingLines
            if (existingThinking != null &&
                cachedThinkingWidth == width &&
                cachedThinkingThemeVersion == themeVer &&
                cachedThinkingShow == showThinking
            ) {
                existingThinking
            } else {
                val built = ArrayList<String>(if (showThinking) thinkingPreviewLines.size + 5 else 1)
                val isClassicBoxed = pal.style == PikTuiStyle.CLASSIC_BOXED
                val isHairline = pal.style == PikTuiStyle.HAIRLINE
                val indentStr = when {
                    isClassicBoxed -> "  " + InteractiveTheme.borderSubtle("┆ ")
                    isHairline -> " ".repeat((bodyIndent - 2).coerceAtLeast(0)) + InteractiveTheme.borderSubtle("▏ ")
                    else -> " ".repeat(bodyIndent)
                }
                if (showThinking) {
                    if (!isClassicBoxed) {
                        val eyebrowIndent = if (isHairline) indentStr else " ".repeat(bodyIndent)
                        built += InteractiveTheme.wrapWithColumnMargins(
                            InteractiveTheme.fillCanvas(eyebrowIndent + InteractiveTheme.muted("thinking"), colW),
                            leftM,
                            rightM,
                        )
                    }
                    val innerW = (colW - bodyIndent - 2).coerceAtLeast(8)
                    for (i in thinkingPreviewLines.indices) {
                        val line = thinkingPreviewLines[i].toString()
                        if (line.length <= innerW && isSimplePrintableAscii(line)) {
                            built += InteractiveTheme.wrapWithColumnMargins(
                                InteractiveTheme.fillCanvas(indentStr + InteractiveTheme.thinking(line), colW),
                                leftM,
                                rightM,
                            )
                        } else {
                            val wrapped = wrapTextWithAnsi(InteractiveTheme.thinking(line), innerW)
                            for (wl in wrapped) {
                                built += InteractiveTheme.wrapWithColumnMargins(
                                    InteractiveTheme.fillCanvas(indentStr + wl, colW),
                                    leftM,
                                    rightM,
                                )
                            }
                        }
                    }
                    if (thinkingExtraLines > 0) {
                        built += InteractiveTheme.wrapWithColumnMargins(
                            InteractiveTheme.fillCanvas(
                                indentStr + InteractiveTheme.muted(
                                    truncateToWidth("… ($thinkingExtraLines more thinking lines; Ctrl+T to fold)", innerW),
                                ),
                                colW,
                            ),
                            leftM,
                            rightM,
                        )
                    }
                } else {
                    val collapsedW = (colW - bodyIndent - 2).coerceAtLeast(8)
                    built += InteractiveTheme.wrapWithColumnMargins(
                        InteractiveTheme.fillCanvas(
                            indentStr + InteractiveTheme.muted(
                                truncateToWidth("Thinking… ($thinkingCharCount chars; press Ctrl+T to expand)", collapsedW),
                            ),
                            colW,
                        ),
                        leftM,
                        rightM,
                    )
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

        val stopInnerW = (colW - bodyIndent - 2).coerceAtLeast(8)
        val stopIndent = " ".repeat(bodyIndent)
        val stopLines: List<String> = when (message.stopReason) {
            StopReason.ERROR -> {
                val errText = "error: ${message.errorMessage ?: "Request failed"}"
                wrapTextWithAnsi(InteractiveTheme.error(errText), stopInnerW).map {
                    InteractiveTheme.wrapWithColumnMargins(InteractiveTheme.fillCanvas("$stopIndent$it", colW), leftM, rightM)
                }
            }
            StopReason.ABORTED -> listOf(
                InteractiveTheme.wrapWithColumnMargins(
                    InteractiveTheme.fillCanvas(stopIndent + InteractiveTheme.warning("aborted"), colW),
                    leftM,
                    rightM,
                ),
            )
            StopReason.LENGTH -> wrapTextWithAnsi(
                InteractiveTheme.warning("output truncated (max token limit reached)"),
                stopInnerW,
            ).map {
                InteractiveTheme.wrapWithColumnMargins(InteractiveTheme.fillCanvas("$stopIndent$it", colW), leftM, rightM)
            }
            else -> emptyList()
        }

        // Suppress orphan `Assistant` header when a finalized turn contains only tool calls
        // (zero text, zero thinking, zero stop notice) so tool rows flow cleanly without dead headers.
        val out: List<String> = if (
            mdLines.isEmpty() &&
            thinkingRendered.isEmpty() &&
            stopLines.isEmpty() &&
            message.toolCalls().isNotEmpty()
        ) {
            emptyList()
        } else {
            CompositeAssistantLines(
                blankLine = InteractiveTheme.canvasBlank(width),
                headerLine = headerLine,
                thinking = thinkingRendered,
                body = mdLines,
                stopLines = stopLines,
            )
        }
        cachedWidth = width
        cachedThemeVersion = themeVer
        cachedLines = out
        return out
    }

    private fun trimmedEquals(raw: String, alreadyTrimmed: String): Boolean {
        var s = 0
        var e = raw.length
        while (s < e && raw[s].isWhitespace()) s++
        while (e > s && raw[e - 1].isWhitespace()) e--
        val trimmedLen = e - s
        if (trimmedLen != alreadyTrimmed.length) return false
        return raw.regionMatches(s, alreadyTrimmed, 0, trimmedLen)
    }

    private fun isSimplePrintableAscii(s: String): Boolean {
        for (i in 0 until s.length) {
            if (s[i].code !in 0x20..0x7E) return false
        }
        return true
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
        const val MAX_THINKING_PREVIEW_LINE_CHARS: Int = 4096
    }
}

private class MemoizedMarginLines(
    private val rawLines: List<String>,
    private val targetW: Int,
    private val prefix: String,
    private val suffix: String,
    private val canvasBg: String,
    private val cacheIn: Array<String?>,
    private val cacheOut: Array<String?>,
    private val gen: Long,
    private val activeGenBox: LongArray,
) : AbstractList<String>() {
    override val size: Int get() = rawLines.size

    override fun get(index: Int): String {
        val raw = rawLines[index]
        if (index < cacheIn.size && cacheIn[index] === raw) {
            val hit = cacheOut[index]
            if (hit != null) return hit
        }
        val fitted = if (canvasBg.isEmpty()) {
            truncateToWidth(raw, targetW, ellipsis = "")
        } else if (raw.isEmpty()) {
            InteractiveTheme.canvasBlank(targetW)
        } else {
            // Markdown already applies bgCanvas when set; preserve code block bgSurface2!
            truncateToWidth(raw, targetW, ellipsis = "", pad = true)
        }
        val built = if (prefix.isEmpty() && suffix.isEmpty()) fitted else prefix + fitted + suffix
        // Only the active generation writes into the shared memo cache so older TUI diff snapshots
        // never clobber the freshly rendered tail line back to the previous frame's value.
        if (gen == activeGenBox[0] && index < cacheIn.size) {
            cacheIn[index] = raw
            cacheOut[index] = built
        }
        return built
    }
}

private class CompositeAssistantLines(
    private val blankLine: String,
    private val headerLine: String,
    private val thinking: List<String>,
    private val body: List<String>,
    private val stopLines: List<String>,
) : AbstractList<String>() {
    private val thinkingEnd: Int = 2 + thinking.size
    private val bodyEnd: Int = thinkingEnd + body.size
    override val size: Int = bodyEnd + stopLines.size

    override fun get(index: Int): String = when {
        index == 0 -> blankLine
        index == 1 -> headerLine
        index < thinkingEnd -> thinking[index - 2]
        index < bodyEnd -> body[index - thinkingEnd]
        index < size -> stopLines[index - bodyEnd]
        else -> throw IndexOutOfBoundsException("Index $index out of bounds for length $size")
    }
}

public enum class ToolBoxState {
    PENDING,
    SUCCESS,
    ERROR,
}

/**
 * Editorial Rail tool execution row: compact left-accent timeline with live spinner/elapsed status,
 * inline word-diffs for edits, live tails for shell commands, and Ctrl+O full expansion.
 */
public class ToolExecutionComponent(
    public val toolCallId: String,
    public val toolName: String,
    private val args: JsonObject,
    private var expanded: Boolean = false,
) : Component {
    public var state: ToolBoxState = ToolBoxState.PENDING
        private set
    public val targetSummary: String = ToolRenderers.compactTarget(toolName, args)
    private var outputText: String = ""
    private var details: JsonElement? = null
    private var spinnerGlyph: String = "⠹"
    private var elapsedLabel: String? = null

    private var cachedContentThemeVersion: Long = -1L
    private var cachedHeader: String? = null
    private var cachedMeta: String? = null
    private var cachedBody: String? = null
    private var cachedBodyComputed: Boolean = false
    private var cachedBodyThemeVersion: Long = -1L
    private var cachedWrappedBodyLines: List<String>? = null
    private var cachedWrappedBodyWidth: Int = -1
    private var cachedWrappedBodyThemeVersion: Long = -1L
    private var cachedWrappedBodyState: ToolBoxState? = null
    private var cachedWidth: Int = -1
    private var cachedThemeVersion: Long = -1L
    private var cachedLines: List<String>? = null

    private fun invalidateContent() {
        cachedHeader = null
        cachedMeta = null
        cachedBody = null
        cachedBodyComputed = false
        cachedWrappedBodyLines = null
        cachedLines = null
    }

    public fun setExpanded(value: Boolean) {
        if (expanded != value) {
            expanded = value
            cachedBody = null
            cachedBodyComputed = false
            cachedWrappedBodyLines = null
            cachedLines = null
        }
    }

    public fun setSpinner(glyph: String, elapsedText: String?) {
        if (state != ToolBoxState.PENDING) return
        if (spinnerGlyph != glyph || elapsedLabel != elapsedText) {
            spinnerGlyph = glyph
            elapsedLabel = elapsedText
            // Decouple spinner/elapsed header updates from cached body & wrapped lines (O(1) per 10Hz tick!)
            cachedHeader = null
            cachedMeta = null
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

    public fun complete(result: AgentToolResult, isError: Boolean, elapsedText: String? = null) {
        val nextState = if (isError || result.isError) ToolBoxState.ERROR else ToolBoxState.SUCCESS
        val nextOutput = extractToolOutputText(result)
        if (state != nextState || outputText != nextOutput || details != result.details || elapsedLabel != elapsedText) {
            state = nextState
            outputText = nextOutput
            details = result.details
            elapsedLabel = elapsedText
            invalidateContent()
        }
    }

    override fun invalidate() {
        cachedWidth = -1
        cachedLines = null
        if (cachedWrappedBodyThemeVersion != InteractiveTheme.version) {
            cachedWrappedBodyLines = null
        }
    }

    override fun render(width: Int): List<String> {
        val themeVer = InteractiveTheme.version
        if (cachedWidth == width && cachedThemeVersion == themeVer && cachedLines != null) {
            return cachedLines!!
        }
        val showBody = expanded || ToolRenderers.shouldShowBodyWhenCollapsed(toolName, state)
        if (cachedContentThemeVersion != themeVer || cachedHeader == null || cachedMeta == null) {
            cachedHeader = ToolRenderers.renderHeader(toolName, args, state, details, spinnerGlyph = spinnerGlyph)
            cachedMeta = ToolRenderers.renderTimelineMeta(toolName, args, outputText, state, details, elapsedLabel)
            cachedContentThemeVersion = themeVer
        }
        if (cachedBodyThemeVersion != themeVer || !cachedBodyComputed) {
            cachedBody = if (showBody) {
                ToolRenderers.renderBody(toolName, args, outputText, details, expanded, state = state)
            } else {
                null
            }
            cachedBodyComputed = true
            cachedBodyThemeVersion = themeVer
            cachedWrappedBodyLines = null
        }

        val pal = InteractiveTheme.current
        val (leftM, colW, rightM) = InteractiveTheme.contentColumnBounds(width)
        val isMonolith = pal.style == PikTuiStyle.MONOLITH
        val compactSplit = !isMonolith && colW < 90
        val headIndent = when {
            compactSplit -> 3
            isMonolith -> 4
            else -> 5
        }
        val rightPad = when {
            compactSplit -> 1
            isMonolith -> 2
            else -> 3
        }
        val headPrefix = " ".repeat(headIndent)
        val rightMeta = cachedMeta?.takeIf { it.isNotBlank() }?.let { it + " ".repeat(rightPad) }.orEmpty()
        val headerRow = InteractiveTheme.wrapWithColumnMargins(
            InteractiveTheme.fillCanvas(spreadLeftRight(headPrefix + cachedHeader!!, rightMeta, colW), colW),
            leftM,
            rightM,
        )

        val wrappedBody: List<String> = if (
            cachedWrappedBodyLines != null &&
            cachedWrappedBodyWidth == width &&
            cachedWrappedBodyThemeVersion == themeVer &&
            cachedWrappedBodyState == state
        ) {
            cachedWrappedBodyLines!!
        } else {
            val body = cachedBody
            val built: List<String> = if (body.isNullOrBlank()) {
                emptyList()
            } else {
                val bodyIndent = headIndent + 2
                val bodyW = (colW - bodyIndent - rightPad).coerceAtLeast(1)
                val isDiff = toolName == "edit"
                val addBg = pal.diffAddBg
                val remBg = pal.diffRemoveBg
                val hunkBg = pal.bgSurface2
                val checkDiffBg = isDiff && (addBg.isNotEmpty() || remBg.isNotEmpty())
                val prefCanvas = InteractiveTheme.canvasSpaces(leftM + bodyIndent)
                val suffCanvas = InteractiveTheme.canvasSpaces(rightM + rightPad)
                val linesOut = ArrayList<String>(16)
                for (rawLine in body.lineSequence()) {
                    val diffClass = if (isDiff) classifyDiffPrefix(rawLine) else '\u0000'
                    val isHunk = isDiff && diffClass == '@'
                    val rowBg = when {
                        checkDiffBg && diffClass == '+' -> addBg
                        checkDiffBg && diffClass == '-' -> remBg
                        isHunk && hunkBg.isNotEmpty() -> hunkBg
                        else -> ""
                    }
                    if (rowBg.isNotEmpty()) {
                        val edgePrefix = when {
                            isMonolith && (diffClass == '+' || diffClass == '-') -> {
                                val edge = if (diffClass == '+') InteractiveTheme.diffAdd("▏") else InteractiveTheme.diffRemove("▏")
                                "$edge "
                            }
                            isMonolith && isHunk -> "  "
                            else -> " "
                        }
                        val edgeW = if (isMonolith && (diffClass == '+' || diffClass == '-' || isHunk)) 2 else 1
                        val wrapped = wrapTextWithAnsi(rawLine, (bodyW - edgeW).coerceAtLeast(1))
                        for (wl in wrapped) {
                            // Close any mid-wrap inline highlight bg before fillSurface pads trailing spaces with rowBg
                            val closed = if ('\u001B' in wl && !wl.endsWith(AnsiColors.RESET)) wl + AnsiColors.RESET else wl
                            linesOut += prefCanvas + InteractiveTheme.fillSurface("$edgePrefix$closed", bodyW, rowBg) + suffCanvas
                        }
                    } else {
                        val wrapped = wrapTextWithAnsi(rawLine, bodyW)
                        for (wl in wrapped) {
                            linesOut += prefCanvas + InteractiveTheme.fillCanvas(wl, bodyW) + suffCanvas
                        }
                    }
                }
                linesOut
            }
            cachedWrappedBodyLines = built
            cachedWrappedBodyWidth = width
            cachedWrappedBodyThemeVersion = themeVer
            cachedWrappedBodyState = state
            built
        }

        val out: List<String> = if (wrappedBody.isEmpty()) {
            listOf(headerRow)
        } else {
            HeaderPlusBodyLines(headerRow, wrappedBody)
        }
        cachedWidth = width
        cachedThemeVersion = themeVer
        cachedLines = out
        return out
    }

    /**
     * Inspects the first visible non-ANSI characters of a diff line without allocating a `stripAnsi` String.
     * Returns `'+'` for added lines at column 0 (excluding `"+++"`), `'-'` for removed lines at column 0
     * (excluding `"---"`), `'@'` for hunk headers (`"@@"` at column 0), or `'\u0000'`.
     */
    private fun classifyDiffPrefix(line: String): Char {
        val len = line.length
        var i = 0
        var first = '\u0000'
        var repeatCount = 0
        while (i < len) {
            val c = line[i]
            if (c == '\u001B') {
                val next = i + 1
                if (next < len && line[next] == '[') {
                    var j = next + 1
                    while (j < len && line[j].code !in 0x40..0x7E) j++
                    i = if (j < len) j + 1 else len
                    continue
                }
            }
            if (first == '\u0000') {
                if (c != '+' && c != '-' && c != '@') return '\u0000'
                first = c
                repeatCount = 1
            } else if (first == '@') {
                return if (c == '@') '@' else '\u0000'
            } else if (c == first) {
                repeatCount++
                if (repeatCount >= 3) return '\u0000' // +++ or --- header
            } else {
                return first
            }
            i++
        }
        return if (first == '@') '\u0000' else first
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
 * Renders direct `!bash` / `!!bash` command output in the Editorial Rail timeline with live streaming chunks.
 */
public class BashExecutionComponent(
    private val command: String,
    private val excludedFromContext: Boolean,
    private var result: ProcessResult? = null,
) : Component {
    private val liveRingLines = ArrayDeque<String>(LIVE_RING_CAPACITY + 1)
    private val liveCurrentLine = StringBuilder()
    private var liveEarlierLines: Int = 0
    private var pendingCarriageReturn: Boolean = false
    private var spinnerGlyph: String = "⠹"
    private var elapsedLabel: String? = null
    private var bodyDirty: Boolean = true
    private var cachedBodyWidth: Int = -1
    private var cachedBodyThemeVersion: Long = -1L
    private var cachedBodyLines: List<String> = emptyList()
    private var cachedWidth: Int = -1
    private var cachedThemeVersion: Long = -1L
    private var cachedLines: List<String>? = null

    public fun setSpinner(glyph: String, elapsedText: String?) {
        if (result != null) return
        if (spinnerGlyph != glyph || elapsedLabel != elapsedText) {
            spinnerGlyph = glyph
            elapsedLabel = elapsedText
            cachedLines = null
        }
    }

    public fun appendLiveChunk(chunk: String) {
        if (chunk.isEmpty()) return
        for (i in 0 until chunk.length) {
            when (val ch = chunk[i]) {
                '\n' -> {
                    pendingCarriageReturn = false
                    liveRingLines.addLast(liveCurrentLine.toString())
                    liveCurrentLine.setLength(0)
                    if (liveRingLines.size > LIVE_RING_CAPACITY) {
                        liveRingLines.removeFirst()
                        liveEarlierLines++
                    }
                }
                '\r' -> {
                    // Defer clearing until a non-'\n' character arrives so split CRLF across chunks
                    // never wipes the completed line and trailing bare '\r' progress bars stay visible.
                    pendingCarriageReturn = true
                }
                else -> {
                    if (pendingCarriageReturn) {
                        liveCurrentLine.setLength(0)
                        pendingCarriageReturn = false
                    }
                    if (liveCurrentLine.length < MAX_LIVE_LINE_CHARS) {
                        liveCurrentLine.append(ch)
                    }
                }
            }
        }
        bodyDirty = true
        cachedLines = null
    }

    private fun formatLiveRingPreview(maxTailLines: Int): String {
        val hasCurrent = liveCurrentLine.isNotEmpty()
        val totalInRing = liveRingLines.size + if (hasCurrent) 1 else 0
        if (totalInRing == 0) return ""
        val dropFromRing = (totalInRing - maxTailLines).coerceAtLeast(0)
        val omitted = liveEarlierLines + dropFromRing
        return buildString {
            if (omitted > 0) {
                append("… (").append(omitted).append(" earlier lines)\n")
            }
            var emitted = 0
            for (i in dropFromRing until liveRingLines.size) {
                if (emitted > 0) append('\n')
                append(liveRingLines[i])
                emitted++
            }
            if (hasCurrent) {
                if (emitted > 0) append('\n')
                append(liveCurrentLine)
            }
        }
    }

    public fun setResult(res: ProcessResult) {
        result = res
        if (res.output.isNotBlank()) {
            liveRingLines.clear()
            liveCurrentLine.setLength(0)
            liveEarlierLines = 0
            pendingCarriageReturn = false
        }
        bodyDirty = true
        cachedLines = null
    }

    override fun invalidate() {
        cachedWidth = -1
        cachedLines = null
        if (cachedBodyThemeVersion != InteractiveTheme.version) {
            bodyDirty = true
        }
    }

    override fun render(width: Int): List<String> {
        val themeVer = InteractiveTheme.version
        if (cachedWidth == width && cachedThemeVersion == themeVer && cachedLines != null) {
            return cachedLines!!
        }
        val res = result
        val pal = InteractiveTheme.current
        val (leftM, colW, rightM) = InteractiveTheme.contentColumnBounds(width)
        val isMonolith = pal.style == PikTuiStyle.MONOLITH
        val indent = if (isMonolith) 4 else 5
        val rightPad = if (isMonolith) 2 else 3
        val rail = when {
            excludedFromContext -> InteractiveTheme.muted("▏")
            res == null -> InteractiveTheme.bashBorder("▏")
            res.cancelled -> InteractiveTheme.warning("▏")
            res.exitCode == 0 && !res.timedOut -> InteractiveTheme.success("▏")
            else -> InteractiveTheme.error("▏")
        }
        val prefix = if (excludedFromContext) "!! " else "$ "
        val status = when {
            res == null -> {
                val timePart = elapsedLabel?.let { " $it" }.orEmpty()
                InteractiveTheme.warning("$spinnerGlyph (running$timePart · Esc cancel)")
            }
            res.cancelled -> InteractiveTheme.warning("(cancelled)")
            res.timedOut -> InteractiveTheme.error("(timed out)")
            else -> InteractiveTheme.muted("(exit ${res.exitCode ?: "?"})")
        }
        val headLeft = " ".repeat(indent) + "$rail " + AnsiColors.bold(InteractiveTheme.primary(prefix + command))
        val headerRow = InteractiveTheme.wrapWithColumnMargins(
            InteractiveTheme.fillCanvas(spreadLeftRight(headLeft, status + " ".repeat(rightPad), colW), colW),
            leftM,
            rightM,
        )

        val bodyLines = if (!bodyDirty && cachedBodyWidth == width && cachedBodyThemeVersion == themeVer) {
            cachedBodyLines
        } else {
            val shown = if (res != null && res.output.isNotBlank()) {
                formatCollapsedTailPreview(res.output, maxTailLines = 14)
            } else {
                formatLiveRingPreview(maxTailLines = 14)
            }
            val built = if (shown.isNotBlank()) {
                val bodyPrefix = " ".repeat(indent) + "$rail   "
                val bodyW = (colW - indent - 4 - rightPad).coerceAtLeast(10)
                val acc = ArrayList<String>(16)
                for (line in shown.lineSequence()) {
                    for (wl in wrapTextWithAnsi(InteractiveTheme.secondary(line), bodyW)) {
                        acc += InteractiveTheme.wrapWithColumnMargins(
                            InteractiveTheme.fillCanvas(bodyPrefix + wl, colW),
                            leftM,
                            rightM,
                        )
                    }
                }
                acc
            } else {
                emptyList()
            }
            cachedBodyLines = built
            cachedBodyWidth = width
            cachedBodyThemeVersion = themeVer
            bodyDirty = false
            built
        }

        val out: List<String> = BlankHeaderPlusBodyLines(InteractiveTheme.canvasBlank(width), headerRow, bodyLines)
        cachedWidth = width
        cachedThemeVersion = themeVer
        cachedLines = out
        return out
    }

    private companion object {
        const val LIVE_RING_CAPACITY: Int = 64
        const val MAX_LIVE_LINE_CHARS: Int = 4096
    }
}

private class HeaderPlusBodyLines(
    private val header: String,
    private val body: List<String>,
) : AbstractList<String>() {
    override val size: Int = 1 + body.size
    override fun get(index: Int): String = when {
        index == 0 -> header
        index in 1..body.size -> body[index - 1]
        else -> throw IndexOutOfBoundsException("Index $index out of bounds for length $size")
    }
}

private class BlankHeaderPlusBodyLines(
    private val blank: String,
    private val header: String,
    private val body: List<String>,
) : AbstractList<String>() {
    override val size: Int = 2 + body.size
    override fun get(index: Int): String = when {
        index == 0 -> blank
        index == 1 -> header
        index in 2 until size -> body[index - 2]
        else -> throw IndexOutOfBoundsException("Index $index out of bounds for length $size")
    }
}

/**
 * Informational / notice line inside the transcript, dynamically re-styled on live theme switches.
 */
public class SystemNoticeComponent(
    private val text: String,
    private val style: (String) -> String = InteractiveTheme::dim,
) : Component {
    private var cachedWidth: Int = -1
    private var cachedThemeVersion: Long = -1L
    private var cachedLines: List<String>? = null

    override fun invalidate() {
        cachedWidth = -1
        cachedLines = null
    }

    override fun render(width: Int): List<String> {
        val themeVer = InteractiveTheme.version
        if (cachedWidth == width && cachedThemeVersion == themeVer && cachedLines != null) {
            return cachedLines!!
        }
        val (leftM, colW, rightM) = InteractiveTheme.contentColumnBounds(width)
        val innerW = (colW - 6).coerceAtLeast(8)
        val styled = style(text)
        val wrapped = wrapTextWithAnsi(styled, innerW)
        val out = ArrayList<String>(wrapped.size)
        val lead = "   " + InteractiveTheme.accentSoft("– ")
        for (idx in wrapped.indices) {
            val prefix = if (idx == 0) lead else "     "
            out += InteractiveTheme.wrapWithColumnMargins(
                InteractiveTheme.fillCanvas(prefix + wrapped[idx], colW),
                leftM,
                rightM,
            )
        }
        cachedWidth = width
        cachedThemeVersion = themeVer
        cachedLines = out
        return out
    }
}

/**
 * Snapshot of a tool execution shown in the Direction C right-hand Inspector panel.
 */
public data class InspectorToolEntry(
    val toolName: String,
    val target: String,
    val state: ToolBoxState,
    val spinnerGlyph: String = "⠹",
    val elapsedText: String? = null,
)

/**
 * Snapshot of a keyed extension widget registered via [dev.pik.coding.extensions.ExtensionUiContext.setWidget].
 */
public data class ExtensionWidgetSnapshot(
    val key: String,
    val lines: List<String>,
)

/**
 * Snapshot of a persistent keyed extension status registered via [dev.pik.coding.extensions.ExtensionUiContext.setStatus].
 */
public data class ExtensionStatusSnapshot(
    val key: String,
    val text: String,
)

/**
 * Compact HUD strip displaying active extension widgets above the composer in single-column
 * (narrow fullscreen or regular scrollback) layouts. Renders zero lines when no widgets exist.
 */
public class ExtensionWidgetsHudComponent(
    private val widgetsProvider: () -> List<ExtensionWidgetSnapshot>,
    private val maxDisplayLines: Int = 6,
) : Component {
    private var cachedWidth: Int = -1
    private var cachedThemeVersion: Long = -1L
    private var cachedWidgets: List<ExtensionWidgetSnapshot>? = null
    private var cachedLines: List<String>? = null

    override fun invalidate() {
        cachedWidth = -1
        cachedLines = null
    }

    override fun render(width: Int): List<String> {
        val widgets = widgetsProvider()
        if (widgets.isEmpty() || width <= 0) {
            cachedWidgets = widgets
            cachedLines = emptyList()
            return emptyList()
        }
        val themeVer = InteractiveTheme.version
        val existing = cachedLines
        if (existing != null && cachedWidth == width && cachedThemeVersion == themeVer && cachedWidgets === widgets) {
            return existing
        }

        val (leftM, colW, rightM) = InteractiveTheme.contentColumnBounds(width)
        val rawRows = ArrayList<String>(maxDisplayLines + 2)
        var omitted = 0
        for (w in widgets) {
            for (lnIdx in w.lines.indices) {
                if (rawRows.size >= maxDisplayLines) {
                    omitted++
                    continue
                }
                val prefix = if (lnIdx == 0) InteractiveTheme.accent("[${w.key}] ") else "  "
                val row = InteractiveTheme.fillCanvas("   " + InteractiveTheme.accentSoft("▏ ") + prefix + InteractiveTheme.secondary(w.lines[lnIdx]), colW)
                rawRows += InteractiveTheme.wrapWithColumnMargins(row, leftM, rightM)
            }
        }
        if (omitted > 0) {
            val row = InteractiveTheme.fillCanvas(
                "   " + InteractiveTheme.accentSoft("▏ ") + InteractiveTheme.muted("… (+$omitted more widget line(s))"),
                colW,
            )
            rawRows += InteractiveTheme.wrapWithColumnMargins(row, leftM, rightM)
        }
        cachedWidth = width
        cachedThemeVersion = themeVer
        cachedWidgets = widgets
        cachedLines = rawRows
        return rawRows
    }
}

/**
 * Collapsible wide-screen Inspector side rail (Direction C) displaying live session metadata,
 * active model & toggles, context usage meter, recent tool checklist, MCP status, extension widgets/statuses, and quick keys.
 */
public class InspectorPanelComponent(
    private val session: AgentSession,
    private val showThinkingProvider: () -> Boolean,
    private val expandToolsProvider: () -> Boolean,
    private val recentToolsProvider: () -> List<InspectorToolEntry>,
    private val extensionWidgetsProvider: () -> List<ExtensionWidgetSnapshot> = { emptyList() },
    private val extensionStatusesProvider: () -> List<ExtensionStatusSnapshot> = { emptyList() },
    private val sessionProvider: () -> AgentSession = { session },
    private val loopSnapshotProvider: () -> LoopRunSnapshot? = { null },
    private val focusedLoopTrackProvider: () -> String? = { null },
    private val loopDebugEnabledProvider: () -> Boolean = { false },
) : SizedComponent {
    private val shortCwd: String = compactWorkspacePath(session.cwd)
    private var cachedSessionRef: AgentSession? = null
    private var cachedLoopSnap: LoopRunSnapshot? = null
    private var cachedFocusedTrack: String? = null
    private var cachedLoopDebugEnabled: Boolean = false
    private var cachedMessagesRef: List<AgentMessage>? = null
    private var cachedStats: SessionStats? = null
    private var cachedEstTokens: Long = 0L

    private var cachedWidth: Int = -1
    private var cachedHeight: Int = -1
    private var cachedModel: Model? = null
    private var cachedThinking: ThinkingLevel? = null
    private var cachedSessionName: String? = null
    private var cachedShowThinking: Boolean = true
    private var cachedExpandTools: Boolean = false
    private var cachedTools: List<InspectorToolEntry> = emptyList()
    private var cachedPendingQueueCount: Int = 0
    private var cachedMcpSnaps: List<dev.pik.coding.mcp.McpServerSnapshot>? = null
    private var cachedExtWidgets: List<ExtensionWidgetSnapshot>? = null
    private var cachedExtStatuses: List<ExtensionStatusSnapshot>? = null
    private var cachedCliPolicy: dev.pik.cli.config.CliPermissionPolicy? = null
    private var cachedCliBindingId: String? = null
    private var cachedThemeVersion: Long = -1L
    private var cachedLines: List<String>? = null

    override fun invalidate() {
        cachedWidth = -1
        cachedHeight = -1
        cachedLines = null
    }

    override fun render(width: Int): List<String> = render(width, 26)

    override fun render(width: Int, height: Int): List<String> {
        val activeSession = sessionProvider()
        val loopSnap = loopSnapshotProvider()
        val focusedTrack = focusedLoopTrackProvider()
        val loopDebugEnabled = loopDebugEnabledProvider()
        val msgs = activeSession.messages
        val messagesChanged = msgs !== cachedMessagesRef || activeSession !== cachedSessionRef
        val stats = activeSession.getSessionStats()
        val statsChanged = stats !== cachedStats || activeSession !== cachedSessionRef
        val estTokens: Long = if (messagesChanged || cachedStats == null) {
            estimateContextTokens(msgs).also {
                cachedMessagesRef = msgs
                cachedEstTokens = it
            }
        } else {
            cachedEstTokens
        }
        if (statsChanged) cachedStats = stats

        val model = activeSession.model
        val thinking = activeSession.thinkingLevel
        val sessionName = activeSession.sessionName
        val showThinking = showThinkingProvider()
        val expandTools = expandToolsProvider()
        val tools = recentToolsProvider()
        val pendingQueueCount = activeSession.pendingMessageCount
        val mcpSnaps = activeSession.mcpManager?.getSnapshots() ?: EMPTY_MCP_SNAPS
        val extWidgets = extensionWidgetsProvider()
        val extStatuses = extensionStatusesProvider()
        val cliPolicy = if (model.isCliBackend) activeSession.effectiveCliPermissionPolicy() else null
        val cliBindingId = if (model.isCliBackend) activeSession.currentCliBinding(model.provider)?.remoteSessionId?.take(10) else null
        val themeVer = InteractiveTheme.version

        if (
            !messagesChanged &&
            !statsChanged &&
            cachedLines != null &&
            cachedSessionRef === activeSession &&
            cachedLoopSnap === loopSnap &&
            cachedFocusedTrack == focusedTrack &&
            cachedLoopDebugEnabled == loopDebugEnabled &&
            cachedWidth == width &&
            cachedHeight == height &&
            cachedModel == model &&
            cachedThinking == thinking &&
            cachedSessionName == sessionName &&
            cachedShowThinking == showThinking &&
            cachedExpandTools == expandTools &&
            cachedTools == tools &&
            cachedPendingQueueCount == pendingQueueCount &&
            cachedMcpSnaps === mcpSnaps &&
            cachedExtWidgets === extWidgets &&
            cachedExtStatuses === extStatuses &&
            cachedCliPolicy == cliPolicy &&
            cachedCliBindingId == cliBindingId &&
            cachedThemeVersion == themeVer
        ) {
            return cachedLines!!
        }

        val pal = InteractiveTheme.current
        val isWatercolor = pal.style == PikTuiStyle.WATERCOLOR
        val hasRail = !isWatercolor
        val panelW = if (hasRail) (width - 1).coerceAtLeast(10) else width.coerceAtLeast(10)
        val innerW = (panelW - 4).coerceAtLeast(8)
        val compact = height <= 22
        val rows = ArrayList<String>(height)

        fun section(title: String) {
            if (rows.isNotEmpty() && !compact) rows += ""
            rows += if (isWatercolor) AnsiColors.italic(InteractiveTheme.muted(title)) else InteractiveTheme.muted(title)
        }

        // SESSION
        section("SESSION")
        val pathPart = if (!sessionName.isNullOrBlank()) {
            InteractiveTheme.primary(sessionName) + InteractiveTheme.muted(" · $shortCwd")
        } else {
            InteractiveTheme.secondary(shortCwd)
        }
        rows += if (pendingQueueCount > 0) {
            val queueBadge = InteractiveTheme.accent("$pendingQueueCount queued")
            spreadLeftRight(pathPart, queueBadge, innerW)
        } else {
            truncateToWidth(pathPart, innerW)
        }

        // MODEL
        section("MODEL")
        rows += truncateToWidth(AnsiColors.bold(InteractiveTheme.primary(model.id)), innerW)
        if (model.isCliBackend && cliPolicy != null) {
            val policyTag = formatCliPolicyBadge(model.provider, cliPolicy)
            val cliMeta = if (cliBindingId != null) "$policyTag · $cliBindingId" else policyTag
            rows += truncateToWidth(InteractiveTheme.accent(cliMeta), innerW)
        }
        val stageColor = InteractiveTheme.effortColor(thinking)
        val stageText = if (pal.isGrisPalette) {
            "${thinking.name.lowercase()} · ${InteractiveTheme.chapterLabel(thinking)}"
        } else {
            thinking.name.lowercase()
        }
        rows += truncateToWidth(
            InteractiveTheme.muted(if (pal.isGrisPalette) "stage   " else "thinking: ") + stageColor(stageText),
            innerW,
        )

        // CONTEXT
        section("CONTEXT")
        val ctxWindow = model.contextWindow.coerceAtLeast(1)
        val pct = ((estTokens.toDouble() / ctxWindow) * 100.0).roundToInt().coerceIn(0, 999)
        val barW = (innerW - 7).coerceIn(6, 18)
        val pctStyled = when {
            pct >= 90 -> InteractiveTheme.error("$pct%")
            pct >= 70 -> InteractiveTheme.warning("$pct%")
            else -> InteractiveTheme.secondary("$pct%")
        }
        rows += InteractiveTheme.progressBar(pct, barW) + "  " + pctStyled
        val costLabel = if (model.isCliBackend && stats.cost == 0.0) "SUB" else formatCostUsd(stats.cost)
        rows += truncateToWidth(
            InteractiveTheme.muted("${formatTokenCount(estTokens)} / ${ctxWindow / 1000}k · $costLabel"),
            innerW,
        )
        if (!compact && (stats.tokens.input > 0 || stats.tokens.output > 0 || stats.tokens.cacheRead > 0)) {
            val totalPromptTok = stats.tokens.input + stats.tokens.cacheRead + stats.tokens.cacheWrite
            val cachePart = if (stats.tokens.cacheRead > 0 && totalPromptTok > 0) {
                val hitPct = ((stats.tokens.cacheRead.toDouble() / totalPromptTok) * 100.0).roundToInt().coerceIn(0, 100)
                " · cache $hitPct%"
            } else {
                ""
            }
            rows += truncateToWidth(
                InteractiveTheme.muted("↑${formatTokenCount(stats.tokens.input)} ↓${formatTokenCount(stats.tokens.output)}$cachePart"),
                innerW,
            )
        }

        // TOOLS
        section(if (tools.isEmpty()) "TOOLS" else "TOOLS · ${tools.size}")
        if (tools.isEmpty()) {
            val emptyToolText = if (model.isCliBackend) "managed by ${model.provider}" else "none yet"
            rows += InteractiveTheme.muted(emptyToolText)
        } else {
            val maxTools = if (compact) 3 else 5
            for (t in tools.takeLast(maxTools)) {
                val verbStyle: (String) -> String = when (t.state) {
                    ToolBoxState.PENDING -> InteractiveTheme::warning
                    ToolBoxState.ERROR -> InteractiveTheme::error
                    ToolBoxState.SUCCESS -> if (t.toolName == "edit" || t.toolName == "write") InteractiveTheme::accent else InteractiveTheme::success
                }
                val suffix = if (t.state == ToolBoxState.PENDING && !t.elapsedText.isNullOrBlank()) {
                    " " + InteractiveTheme.warning(t.elapsedText)
                } else {
                    " " + InteractiveTheme.secondary(t.target)
                }
                rows += truncateToWidth(verbStyle(t.toolName.padEnd(5)) + suffix, innerW)
            }
        }

        // LOOP ORCHESTRATOR HUD (zero overhead when idle)
        if (loopSnap != null) {
            section("LOOP")
            val statusStyled = when (loopSnap.status) {
                LoopRunStatus.RUNNING -> InteractiveTheme.success("● RUNNING")
                LoopRunStatus.PAUSED, LoopRunStatus.PAUSED_CONFLICT -> InteractiveTheme.warning("‖ ${loopSnap.status.name}")
                LoopRunStatus.COMPLETED -> InteractiveTheme.accent("✓ COMPLETED")
                LoopRunStatus.FAILED -> InteractiveTheme.error("✗ FAILED")
                else -> InteractiveTheme.muted(loopSnap.status.name)
            }
            rows += truncateToWidth("$statusStyled " + InteractiveTheme.muted("· ${loopSnap.totalSteps} steps"), innerW)
            val tokLabel = if (loopSnap.totalTokens >= 1_000L) "${loopSnap.totalTokens / 1_000L}k tok" else "${loopSnap.totalTokens} tok"
            rows += truncateToWidth(
                InteractiveTheme.secondary(loopSnap.planName) + InteractiveTheme.muted(" · $tokLabel"),
                innerW,
            )
            if (loopSnap.tracks.isNotEmpty()) {
                for ((idx, tr) in loopSnap.tracks.values.take(if (compact) 3 else 5).withIndex()) {
                    val isFocused = focusedTrack == tr.trackId
                    val prefix = if (isFocused) InteractiveTheme.accent("▸") else InteractiveTheme.muted(" ")
                    val icon = when (tr.status) {
                        TrackRunStatus.RUNNING -> InteractiveTheme.success("●")
                        TrackRunStatus.WAITING -> InteractiveTheme.warning("◌")
                        TrackRunStatus.PAUSED -> InteractiveTheme.warning("‖")
                        TrackRunStatus.COMPLETED -> InteractiveTheme.accent("✓")
                        TrackRunStatus.FAILED -> InteractiveTheme.error("✗")
                        else -> InteractiveTheme.muted("·")
                    }
                    val detail = tr.activeRoleId?.let { "$it#${tr.iteration}" } ?: tr.lastVerdict.orEmpty()
                    rows += truncateToWidth(
                        "$prefix${idx + 1}:$icon ${InteractiveTheme.primary(tr.label)} ${InteractiveTheme.muted(detail)}",
                        innerW,
                    )
                }
            }
            if (loopSnap.mailboxDepths.values.any { it > 0 }) {
                val mbSummary = loopSnap.mailboxDepths.entries.filter { it.value > 0 }
                    .joinToString(" ") { "${it.key}:${it.value}" }
                rows += truncateToWidth(InteractiveTheme.muted("mail: $mbSummary"), innerW)
            }
            if (loopDebugEnabled) {
                rows += truncateToWidth(
                    InteractiveTheme.warning("debug: on") + InteractiveTheme.muted(" (/loop debug)"),
                    innerW,
                )
            }
        }

        // MCP
        section("MCP")
        if (mcpSnaps.isEmpty()) {
            rows += InteractiveTheme.muted("none configured")
        } else {
            for (snap in mcpSnaps.take(if (compact) 2 else 4)) {
                val nameStyled = when (snap.status) {
                    McpConnectionStatus.CONNECTED -> InteractiveTheme.secondary(snap.name)
                    McpConnectionStatus.CONNECTING -> InteractiveTheme.warning(snap.name)
                    else -> InteractiveTheme.error(snap.name)
                }
                rows += truncateToWidth(
                    "$nameStyled " + InteractiveTheme.muted("· ${snap.tools.size} tools"),
                    innerW,
                )
            }
        }

        // EXTENSION STATUSES & WIDGETS
        if (extStatuses.isNotEmpty() || extWidgets.isNotEmpty()) {
            section("EXTENSIONS")
            for (st in extStatuses.take(if (compact) 2 else 3)) {
                rows += truncateToWidth(
                    InteractiveTheme.accent(st.key) + InteractiveTheme.muted(": ") + InteractiveTheme.secondary(st.text),
                    innerW,
                )
            }
            val maxWidgetRows = if (compact) 3 else 6
            var renderedWidgetRows = 0
            for (w in extWidgets) {
                if (renderedWidgetRows >= maxWidgetRows) break
                rows += truncateToWidth(InteractiveTheme.primary(w.key), innerW)
                renderedWidgetRows++
                for (ln in w.lines) {
                    if (renderedWidgetRows >= maxWidgetRows) break
                    rows += truncateToWidth("  " + InteractiveTheme.secondary(ln), innerW)
                    renderedWidgetRows++
                }
            }
        }

        // KEYS (shown when vertical space allows)
        if (!compact && rows.size + 6 < height - 2) {
            section("KEYS")
            val keyStyle: (String) -> String = { InteractiveTheme.dirEntry(it) }
            rows += keyStyle("Ctrl+K  ") + InteractiveTheme.muted("palette")
            rows += keyStyle("Ctrl+O  ") + InteractiveTheme.muted("expand tools")
            rows += keyStyle("Ctrl+T  ") + InteractiveTheme.muted("fold thinking")
        }

        val bgInsp = pal.bgInspector
        val canvasSpacer = InteractiveTheme.canvasSpaces(1)
        val titleRow = spreadLeftRight(
            "  " + AnsiColors.bold(InteractiveTheme.primary("Inspector")),
            InteractiveTheme.muted("Ctrl+B  "),
            panelW,
        )
        val dividerW = (panelW - 4).coerceAtLeast(4)
        val dividerInner = InteractiveTheme.featheredRule(
            width = dividerW,
            peakRgb = pal.ruleSoftRgb,
            edgeRgb = pal.ruleEdgeRgb,
            midRgb = pal.ruleMidRgb,
            peakRatio = 0.15,
            bgCode = bgInsp,
            peakStrength = 0.45,
        )
        val dividerRow = InteractiveTheme.fillSurface("  $dividerInner  ", panelW, bgInsp)

        val out = ArrayList<String>(height.coerceAtLeast(2))
        out += (if (hasRail) canvasSpacer else "") + InteractiveTheme.fillSurface(titleRow, panelW, bgInsp)
        if (height >= 2) {
            out += (if (hasRail) canvasSpacer else "") + dividerRow
        }
        val bodyRows = (height - 2).coerceAtLeast(0)
        for (r in 0 until bodyRows) {
            val content = if (r < rows.size) "  " + truncateToWidth(rows[r], innerW) else ""
            val railCell = if (!hasRail) {
                ""
            } else {
                val vStr = when {
                    r == 0 || r >= bodyRows - 2 -> if (pal.useFeatheredRules) AnsiColors.fgRgb(pal.ruleEdgeRgb.r, pal.ruleEdgeRgb.g, pal.ruleEdgeRgb.b) + "│\u001B[39m" else InteractiveTheme.borderSubtle("│")
                    else -> InteractiveTheme.borderSubtle("│")
                }
                if (pal.bgCanvas.isEmpty()) vStr else InteractiveTheme.applyBg(vStr, pal.bgCanvas)
            }
            out += railCell + InteractiveTheme.fillSurface(content, panelW, bgInsp)
        }

        cachedSessionRef = activeSession
        cachedLoopSnap = loopSnap
        cachedFocusedTrack = focusedTrack
        cachedLoopDebugEnabled = loopDebugEnabled
        cachedWidth = width
        cachedHeight = height
        cachedModel = model
        cachedThinking = thinking
        cachedSessionName = sessionName
        cachedShowThinking = showThinking
        cachedExpandTools = expandTools
        cachedTools = tools
        cachedPendingQueueCount = pendingQueueCount
        cachedMcpSnaps = mcpSnaps
        cachedExtWidgets = extWidgets
        cachedExtStatuses = extStatuses
        cachedCliPolicy = cliPolicy
        cachedCliBindingId = cliBindingId
        cachedThemeVersion = themeVer
        cachedLines = out
        return out
    }

    private companion object {
        val EMPTY_MCP_SNAPS: List<dev.pik.coding.mcp.McpServerSnapshot> = emptyList()
    }
}

/**
 * Compact single-line adaptive status bar displaying workspace/session, visual context meter,
 * active model & thinking level, toggle states, transient toast alerts, and scroll-detached indicator.
 */
public class FooterComponent(
    private val session: AgentSession,
    private val showThinkingProvider: () -> Boolean = { true },
    private val expandToolsProvider: () -> Boolean = { false },
    private val toastProvider: () -> String? = { null },
    private val scrollInfoProvider: () -> Pair<Boolean, Int> = { true to 0 },
    private val extensionStatusTextProvider: () -> String? = { null },
    private val sessionProvider: () -> AgentSession = { session },
    private val loopHudProvider: () -> String? = { null },
) : Component {
    private val shortCwd: String = compactWorkspacePath(session.cwd)
    private var cachedSessionRef: AgentSession? = null
    private var cachedLoopHud: String? = null
    private var cachedMessagesRef: List<AgentMessage>? = null
    private var cachedStats: SessionStats? = null
    private var cachedEstTokens: Long = 0L

    private var cachedWidth: Int = -1
    private var cachedModel: Model? = null
    private var cachedThinkingLevel: ThinkingLevel? = null
    private var cachedSessionName: String? = null
    private var cachedMcpConnected: Int = -1
    private var cachedMcpTotal: Int = -1
    private var cachedShowThinking: Boolean = true
    private var cachedExpandTools: Boolean = false
    private var cachedToast: String? = null
    private var cachedExtStatus: String? = null
    private var cachedFollowing: Boolean = true
    private var cachedLinesBelow: Int = 0
    private var cachedCliBadge: String = ""
    private var cachedThemeVersion: Long = -1L
    private var cachedLines: List<String>? = null

    override fun invalidate() {
        cachedWidth = -1
        cachedLines = null
    }

    override fun render(width: Int): List<String> {
        val activeSession = sessionProvider()
        val loopHud = loopHudProvider()
        val msgs = activeSession.messages
        val messagesChanged = msgs !== cachedMessagesRef || activeSession !== cachedSessionRef
        val stats = activeSession.getSessionStats()
        val statsChanged = stats !== cachedStats || activeSession !== cachedSessionRef
        val estTokens: Long = if (messagesChanged || cachedStats == null) {
            estimateContextTokens(msgs).also {
                cachedMessagesRef = msgs
                cachedEstTokens = it
            }
        } else {
            cachedEstTokens
        }
        if (statsChanged) cachedStats = stats

        val model = activeSession.model
        val thinking = activeSession.thinkingLevel
        val sessionName = activeSession.sessionName
        val (mcpConnected, mcpTotal) = activeSession.mcpManager?.getStatusCounts() ?: (0 to 0)
        val showThinking = showThinkingProvider()
        val expandTools = expandToolsProvider()
        val toast = toastProvider()
        val extStatus = loopHud ?: extensionStatusTextProvider()
        val (following, linesBelow) = scrollInfoProvider()
        val cliBadge = if (model.isCliBackend) {
            formatCliPolicyBadge(model.provider, activeSession.effectiveCliPermissionPolicy())
        } else {
            ""
        }
        val themeVer = InteractiveTheme.version

        if (
            !messagesChanged &&
            !statsChanged &&
            cachedLines != null &&
            cachedSessionRef === activeSession &&
            cachedLoopHud == loopHud &&
            cachedWidth == width &&
            cachedModel == model &&
            cachedThinkingLevel == thinking &&
            cachedSessionName == sessionName &&
            cachedMcpConnected == mcpConnected &&
            cachedMcpTotal == mcpTotal &&
            cachedShowThinking == showThinking &&
            cachedExpandTools == expandTools &&
            cachedToast == toast &&
            cachedExtStatus == extStatus &&
            cachedFollowing == following &&
            cachedLinesBelow == linesBelow &&
            cachedCliBadge == cliBadge &&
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
            else -> InteractiveTheme.secondary(pctLabel)
        }

        val line = if (width < 64) {
            val modelBudget = (width / 3).coerceIn(10, 22)
            val right = InteractiveTheme.accent(truncateToWidth(model.id, modelBudget)) + " "
            val left = when {
                !toast.isNullOrBlank() -> " " + truncateToWidth(toast, (width - modelBudget - 3).coerceAtLeast(8))
                !following && linesBelow > 0 -> " " + InteractiveTheme.warning("↓ $linesBelow new · Ctrl+End")
                else -> " " + InteractiveTheme.secondary(truncateToWidth(shortCwd, 12)) + " " +
                    InteractiveTheme.progressBar(pct, 6) + " " + InteractiveTheme.muted("$pct%")
            }
            spreadLeftRight(left, right, width)
        } else {
            val left = when {
                !toast.isNullOrBlank() -> " $toast"
                !following && linesBelow > 0 ->
                    " " + InteractiveTheme.warning("↓ $linesBelow lines below") +
                        InteractiveTheme.muted(" (press Ctrl+End to jump to bottom)")
                !extStatus.isNullOrBlank() -> " " + InteractiveTheme.secondary(extStatus)
                else -> {
                    val sessionTag = if (width >= 94 && !sessionName.isNullOrBlank()) " · $sessionName" else ""
                    val bar = InteractiveTheme.progressBar(pct, 8)
                    val costLabel = if (model.isCliBackend && stats.cost == 0.0) "SUB" else formatCostUsd(stats.cost)
                    " " + InteractiveTheme.secondary(truncateToWidth(shortCwd, 22)) +
                        InteractiveTheme.muted("$sessionTag  ") +
                        "$bar $pctStyled" +
                        InteractiveTheme.muted(" · $costLabel")
                }
            }
            val toggles = if (width >= 86) {
                InteractiveTheme.muted(
                    " [T:${if (showThinking) "on" else "off"}][O:${if (expandTools) "full" else "brief"}]",
                )
            } else {
                ""
            }
            val cliSuffix = if (cliBadge.isNotEmpty() && width >= 78) InteractiveTheme.accent(" · $cliBadge") else ""
            val mcpBadge = if (mcpTotal == 0 || width < 104) "" else InteractiveTheme.muted(" · mcp:$mcpConnected/$mcpTotal")
            val modelDisplay = if (width < 92) truncateToWidth(model.id, (width / 4).coerceIn(14, 24)) else model.id
            val right = InteractiveTheme.secondary(modelDisplay) +
                InteractiveTheme.muted(" · ") + InteractiveTheme.accent(thinking.name.lowercase()) +
                cliSuffix + toggles + mcpBadge + " "
            spreadLeftRight(left, right, width)
        }

        val rendered = listOf(
            if (InteractiveTheme.current.bgCanvas.isEmpty()) {
                padToWidth(truncateToWidth(line, width, ellipsis = ""), width)
            } else {
                InteractiveTheme.fillCanvas(line, width)
            },
        )
        cachedSessionRef = activeSession
        cachedLoopHud = loopHud
        cachedWidth = width
        cachedModel = model
        cachedThinkingLevel = thinking
        cachedSessionName = sessionName
        cachedMcpConnected = mcpConnected
        cachedMcpTotal = mcpTotal
        cachedShowThinking = showThinking
        cachedExpandTools = expandTools
        cachedToast = toast
        cachedExtStatus = extStatus
        cachedFollowing = following
        cachedLinesBelow = linesBelow
        cachedCliBadge = cliBadge
        cachedThemeVersion = themeVer
        cachedLines = rendered
        return rendered
    }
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
        InteractiveTheme.muted("… ($earlierLines earlier lines)") + "\n" + cleanTail
    } else {
        cleanTail
    }
}

internal fun formatCliPolicyBadge(providerId: String, policy: CliPermissionPolicy): String {
    val label = when (policy) {
        CliPermissionPolicy.ASK -> "ask"
        CliPermissionPolicy.ACCEPT_EDITS -> "accept-edits"
        CliPermissionPolicy.AUTO -> if (providerId.equals(KnownProvider.CLAUDE_CLI, ignoreCase = true)) {
            "auto(unsandboxed)"
        } else {
            "auto"
        }
        CliPermissionPolicy.PLAN -> "plan"
        CliPermissionPolicy.YOLO -> "yolo"
    }
    return "cli:$label"
}
