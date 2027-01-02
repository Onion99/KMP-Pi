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
import dev.pik.cli.config.CliMcpMode
import dev.pik.cli.config.CliPermissionPolicy
import dev.pik.coding.compaction.ContextEstimateSource
import dev.pik.coding.compaction.ContextUsageSnapshot
import dev.pik.coding.i18n.S
import dev.pik.coding.loop.LoopRunSnapshot
import dev.pik.coding.loop.LoopRunStatus
import dev.pik.coding.loop.TrackRunStatus
import dev.pik.coding.mcp.McpConnectionStatus
import dev.pik.coding.platform.ProcessResult
import dev.pik.coding.platform.userHomeDir
import dev.pik.coding.resources.LoadedResources
import dev.pik.coding.runtime.AgentSession
import dev.pik.coding.runtime.SessionStats
import dev.pik.tui.components.BorderStyle
import dev.pik.tui.components.Box
import dev.pik.tui.components.Markdown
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
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlin.concurrent.Volatile
import kotlin.math.roundToInt
import kotlin.math.roundToLong

internal fun compactWorkspacePath(cwd: String): String {
    val normCwd = cwd.replace('\\', '/')
    val home = runCatching { userHomeDir().replace('\\', '/').trimEnd('/') }.getOrNull().orEmpty()
    if (home.isNotEmpty()) {
        if (normCwd.startsWith(home, ignoreCase = true)) {
            val rest = normCwd.removePrefix(normCwd.substring(0, home.length))
            if (rest.isEmpty() || rest.startsWith('/')) {
                return "~$rest"
            }
        }
        // Handle InMemoryFileSystem-normalized Windows drive paths like `/C:/Users/...`
        if (normCwd.startsWith('/') && normCwd.length > home.length &&
            normCwd.regionMatches(1, home, 0, home.length, ignoreCase = true)
        ) {
            val rest = normCwd.substring(1 + home.length)
            if (rest.isEmpty() || rest.startsWith('/')) {
                return "~$rest"
            }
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

internal fun truncatePathTail(path: String, maxWidth: Int): String {
    if (maxWidth <= 0) return ""
    if (visibleWidth(path) <= maxWidth) return path
    if (maxWidth <= 2) return truncateToWidth(path, maxWidth, ellipsis = "")
    val budget = maxWidth - 1 // reserve 1 cell for leading '…'
    var accW = 0
    var startIdx = path.length
    var i = path.length
    while (i > 0) {
        val prev = if (i >= 2 && path[i - 1].isLowSurrogate() && path[i - 2].isHighSurrogate()) i - 2 else i - 1
        val chW = visibleWidth(path.substring(prev, i))
        if (accW + chW > budget) break
        accW += chW
        startIdx = prev
        i = prev
    }
    var tail = path.substring(startIdx)
    val slashIdx = tail.indexOf('/')
    if (slashIdx in 1..4 && startIdx > 0 && path[startIdx - 1] != '/') {
        tail = tail.substring(slashIdx)
    }
    return "…$tail"
}

internal fun formatBottomKeyHints(
    maxWidth: Int,
    includeInspector: Boolean,
    isGrisPalette: Boolean,
    isBusy: Boolean = false,
): String {
    if (maxWidth <= 0) return ""
    val s = S
    val stageWord = if (isGrisPalette) s.keyHintStage else s.keyHintThinking
    val items = buildList {
        if (isBusy) add("Esc" to s.keyHintAbort)
        add("Ctrl+K" to s.keyHintPalette)
        if (includeInspector) add("Ctrl+B" to s.keyHintInspector)
        add("Shift+Tab" to stageWord)
        if (!isBusy) {
            add("Ctrl+O" to s.keyHintTools)
            add("Ctrl+T" to s.keyHintFold)
        }
    }
    val sep = InteractiveTheme.muted(" · ")
    val sepW = 3
    val sb = StringBuilder()
    var used = 0
    for ((key, desc) in items) {
        val plainLen = visibleWidth(key) + 1 + visibleWidth(desc)
        val needed = if (used == 0) plainLen else sepW + plainLen
        if (used > 0 && used + needed > maxWidth) break
        if (used == 0 && needed > maxWidth) {
            return truncateToWidth(InteractiveTheme.secondary(key) + InteractiveTheme.muted(" $desc"), maxWidth)
        }
        if (used > 0) sb.append(sep)
        sb.append(InteractiveTheme.secondary(key)).append(InteractiveTheme.muted(" $desc"))
        used += needed
    }
    return sb.toString()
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
 * Formats the whisper-quiet capability pulse (`12 skills · ● 2 mcp`) for [HeaderComponent]
 * and `MONOLITH` composer footer. Contains zero file paths (Version 1 "Invisible Plumbing").
 */
internal fun formatHeaderCapabilityPulse(
    activeSession: AgentSession,
    mcpConnecting: Boolean,
    spinnerGlyph: String,
): String {
    val s = S
    val skillsPart = InteractiveTheme.muted(s.headerSkillsPulse(activeSession.resources.skills.size))
    val model = activeSession.model
    val isCliInherit = model.isCliBackend && activeSession.effectiveCliMcpMode() == CliMcpMode.INHERIT
    val snaps = activeSession.mcpManager?.getSnapshots().orEmpty()
    val mcpPart = when {
        isCliInherit -> InteractiveTheme.muted(s.headerMcpPulseCliInherit)
        !activeSession.enableMcp -> ""
        mcpConnecting || snaps.any { it.status == McpConnectionStatus.CONNECTING } ->
            InteractiveTheme.warning(s.headerMcpPulseConnecting(spinnerGlyph.ifEmpty { "⠹" }))
        snaps.isEmpty() && activeSession.projectTrustBlockedMcp ->
            InteractiveTheme.warning(s.headerMcpPulseWarn(0, 0))
        snaps.isEmpty() ->
            InteractiveTheme.muted(s.headerMcpPulseZero)
        else -> {
            val ok = snaps.count { it.status == McpConnectionStatus.CONNECTED }
            val enabled = snaps.count { it.config.enabled }
            val hasFailure = snaps.any {
                it.status == McpConnectionStatus.FAILED || it.status == McpConnectionStatus.NEEDS_AUTH
            }
            when {
                ok > 0 && !hasFailure && ok >= enabled -> {
                    val label = s.headerMcpPulseReady(ok)
                    if (label.startsWith("●")) {
                        InteractiveTheme.success("●") + InteractiveTheme.muted(label.removePrefix("●"))
                    } else {
                        InteractiveTheme.muted(label)
                    }
                }
                ok == 0 && !hasFailure && snaps.all { it.status == McpConnectionStatus.DISCONNECTED } ->
                    InteractiveTheme.muted(s.headerMcpPulseConfigured(snaps.size))
                else ->
                    InteractiveTheme.warning(s.headerMcpPulseWarn(ok, snaps.size))
            }
        }
    }
    return if (mcpPart.isEmpty()) skillsPart else skillsPart + InteractiveTheme.muted(" · ") + mcpPart
}

/**
 * Slim adaptive top header bar (v2 GRIS pure-orthogonal system + Version 1 Invisible Plumbing):
 * - Top-left displays the current project workspace directory.
 * - Top-right displays a whisper-quiet clickable capability pulse (`N skills · ● M mcp`) with zero file paths,
 *   yielding priority to the scroll-detached indicator (`↓ N new · Ctrl+End`) when scrolled up in split mode.
 * - `MONOLITH` wide mode: symmetrical 3-part horizon (`<cwd>` | context meter | `model · thinking`)
 *   over a full-width continuous RGB-feathered hairline.
 */
public class HeaderComponent(
    private val session: AgentSession,
    private val isSplitActive: () -> Boolean = { false },
    private val toolCountProvider: () -> Int = { 0 },
    private val scrollInfoProvider: () -> Pair<Boolean, Int> = { true to 0 },
    private val sessionProvider: () -> AgentSession = { session },
    private val mcpConnectingProvider: () -> Boolean = { false },
    private val spinnerGlyphProvider: () -> String = { "⠹" },
) : Component {
    private var cachedCwdRaw: String? = null
    private var cachedShortCwd: String = ""
    private var cachedSessionRef: AgentSession? = null
    private var cachedContextUsage: ContextUsageSnapshot? = null
    private var cachedWidth: Int = -1
    private var cachedModel: Model? = null
    private var cachedThinking: ThinkingLevel? = null
    private var cachedSplit: Boolean = false
    private var cachedFollowing: Boolean = true
    private var cachedLinesBelow: Int = 0
    private var cachedResourcesRef: LoadedResources? = null
    private var cachedMcpSnaps: List<dev.pik.coding.mcp.McpServerSnapshot>? = null
    private var cachedMcpConnecting: Boolean = false
    private var cachedSpinnerGlyph: String = ""
    private var cachedCliMcpMode: CliMcpMode? = null
    private var cachedEnableMcp: Boolean = true
    private var cachedProjectTrustBlockedMcp: Boolean = false
    private var cachedThemeVersion: Long = -1L
    private var cachedLines: List<String>? = null

    /**
     * Exact column range `[start, endExclusive)` of the clickable capability pulse on row 0,
     * or `null` when hidden (narrow terminal, `MONOLITH` wide mode, or scroll-detached indicator active).
     */
    @Volatile
    public var lastPulseColRange: IntRange? = null
        private set

    private fun currentShortCwd(activeSession: AgentSession): String {
        val raw = activeSession.cwd
        if (raw != cachedCwdRaw) {
            cachedCwdRaw = raw
            cachedShortCwd = compactWorkspacePath(raw)
        }
        return cachedShortCwd
    }

    override fun invalidate() {
        cachedWidth = -1
        cachedLines = null
    }

    override fun render(width: Int): List<String> {
        val activeSession = sessionProvider()
        val shortCwd = currentShortCwd(activeSession)
        val model = activeSession.model
        val thinking = activeSession.thinkingLevel
        val split = isSplitActive()
        val (following, linesBelow) = scrollInfoProvider()
        val resources = activeSession.resources
        val mcpSnaps = activeSession.mcpManager?.getSnapshots() ?: EMPTY_MCP_SNAPS
        val mcpConnecting = mcpConnectingProvider() || mcpSnaps.any { it.status == McpConnectionStatus.CONNECTING }
        val spinnerGlyph = if (mcpConnecting) spinnerGlyphProvider() else ""
        val cliMcpMode = if (model.isCliBackend) activeSession.effectiveCliMcpMode() else null
        val enableMcp = activeSession.enableMcp
        val untrustedMcp = activeSession.projectTrustBlockedMcp
        val themeVer = uiRenderVersion()
        val style = InteractiveTheme.current.style
        val isMonolithWide = style == PikTuiStyle.MONOLITH && width >= InteractiveMode.SPLIT_MIN_WIDTH
        val ctxUsage = if (isMonolithWide) activeSession.getContextUsage() else cachedContextUsage

        if (
            cachedLines != null &&
            cachedSessionRef === activeSession &&
            cachedWidth == width &&
            cachedModel == model &&
            cachedThinking == thinking &&
            cachedSplit == split &&
            cachedFollowing == following &&
            cachedLinesBelow == linesBelow &&
            cachedResourcesRef === resources &&
            cachedMcpSnaps === mcpSnaps &&
            cachedMcpConnecting == mcpConnecting &&
            cachedSpinnerGlyph == spinnerGlyph &&
            cachedCliMcpMode == cliMcpMode &&
            cachedEnableMcp == enableMcp &&
            cachedProjectTrustBlockedMcp == untrustedMcp &&
            cachedThemeVersion == themeVer &&
            (!isMonolithWide || ctxUsage == cachedContextUsage)
        ) {
            return cachedLines!!
        }
        cachedSessionRef = activeSession
        if (isMonolithWide) {
            cachedContextUsage = ctxUsage
        }

        val stageColor = InteractiveTheme.effortColor(thinking)
        val stageRgb = InteractiveTheme.chapterRgb(thinking)

        val row0: String
        val row1: String
        var pulseRange: IntRange? = null
        if (style == PikTuiStyle.CLASSIC_BOXED) {
            val right: String
            if (split && !following && linesBelow > 0) {
                right = InteractiveTheme.warning(S.headerNewLinesBelow(linesBelow)) + " "
            } else if (width >= 46) {
                val pulse = formatHeaderCapabilityPulse(activeSession, mcpConnecting, spinnerGlyph)
                val pulseW = visibleWidth(pulse)
                if (width - 1 - pulseW - 3 >= 16) {
                    right = "$pulse "
                    val endCol = (width - 1).coerceAtLeast(0)
                    val startCol = (endCol - pulseW).coerceAtLeast(0)
                    if (startCol < endCol) pulseRange = startCol until endCol
                } else {
                    right = ""
                }
            } else {
                right = ""
            }
            val leftBudget = (width - visibleWidth(right) - if (right.isNotEmpty()) 2 else 1).coerceAtLeast(1)
            val left = " " + InteractiveTheme.accentBold(truncatePathTail(shortCwd, leftBudget))
            row0 = truncateToWidth(spreadLeftRight(left, right, width), width)
            row1 = InteractiveTheme.borderSubtle("─".repeat(width.coerceAtLeast(1)))
        } else if (isMonolithWide) {
            val resolvedCtx = ctxUsage ?: activeSession.getContextUsage()
            val ctxWindow = resolvedCtx.contextWindow.coerceAtLeast(1)
            val isUnknownCtx = resolvedCtx.source == ContextEstimateSource.UNKNOWN || resolvedCtx.tokens == null
            val estTokens = resolvedCtx.effectiveTokens
            val pct = resolvedCtx.percentInt
            val pctStyled = when {
                isUnknownCtx -> InteractiveTheme.muted("?%")
                pct >= 90 -> InteractiveTheme.error("$pct%")
                pct >= 70 -> InteractiveTheme.warning("$pct%")
                else -> InteractiveTheme.secondary("$pct%")
            }
            val left = "   " + AnsiColors.bold(
                InteractiveTheme.primary(truncatePathTail(shortCwd, (width / 3).coerceAtLeast(14))),
            )
            val center = if (!following && linesBelow > 0) {
                InteractiveTheme.warning("↓ $linesBelow new · Ctrl+End")
            } else {
                val tokText = if (isUnknownCtx) "—" else formatTokenCount(estTokens)
                "$pctStyled" + InteractiveTheme.muted("  ·  $tokText / ${ctxWindow / 1000}k")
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
            val leftPad = if (width >= 20) "   " else " "
            val rightPad = if (width >= 20) 3 else 1
            val right: String
            if (split && !following && linesBelow > 0) {
                right = InteractiveTheme.warning("↓ $linesBelow new · Ctrl+End") + " ".repeat(rightPad)
            } else if (width >= 46) {
                val pulse = formatHeaderCapabilityPulse(activeSession, mcpConnecting, spinnerGlyph)
                val pulseW = visibleWidth(pulse)
                if (width - leftPad.length - pulseW - rightPad - 2 >= 16) {
                    right = pulse + " ".repeat(rightPad)
                    val endCol = (width - rightPad).coerceAtLeast(0)
                    val startCol = (endCol - pulseW).coerceAtLeast(0)
                    if (startCol < endCol) pulseRange = startCol until endCol
                } else {
                    right = ""
                }
            } else {
                right = ""
            }
            val rightPadReserve = if (right.isNotEmpty()) visibleWidth(right) + 1 else rightPad
            val leftBudget = (width - leftPad.length - rightPadReserve).coerceAtLeast(1)
            val left = leftPad + AnsiColors.bold(InteractiveTheme.primary(truncatePathTail(shortCwd, leftBudget)))
            row0 = InteractiveTheme.fillCanvas(spreadLeftRight(left, right, width), width)
            val margin = if (width >= 32) 3 else 0
            val ruleW = (width - margin * 2).coerceAtLeast(1)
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
        lastPulseColRange = pulseRange
        cachedWidth = width
        cachedModel = model
        cachedThinking = thinking
        cachedSplit = split
        cachedFollowing = following
        cachedLinesBelow = linesBelow
        cachedResourcesRef = resources
        cachedMcpSnaps = mcpSnaps
        cachedMcpConnecting = mcpConnecting
        cachedSpinnerGlyph = spinnerGlyph
        cachedCliMcpMode = cliMcpMode
        cachedEnableMcp = enableMcp
        cachedProjectTrustBlockedMcp = untrustedMcp
        cachedThemeVersion = themeVer
        cachedLines = lines
        return lines
    }

    private companion object {
        val EMPTY_MCP_SNAPS: List<dev.pik.coding.mcp.McpServerSnapshot> = emptyList()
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
        val themeVer = uiRenderVersion()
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
                title = InteractiveTheme.accentBold("π pik"),
            ).apply {
                addChild(
                    Text(
                        InteractiveTheme.primary(S.welcomeStartCodingPrefix) +
                            InteractiveTheme.accentBold("${model.provider}/${model.id}"),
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
                InteractiveTheme.fillCanvas(
                    "  " + truncateToWidth(
                        AnsiColors.bold(InteractiveTheme.primary("pik")) + InteractiveTheme.muted(S.welcomeReady),
                        innerBudget,
                    ),
                    width,
                ),
                InteractiveTheme.fillCanvas(
                    "  " + InteractiveTheme.secondary(truncateToWidth("${model.provider}/${model.id}", innerBudget)),
                    width,
                ),
            )
        } else {
            val (colL, colW, _) = InteractiveTheme.contentColumnBounds(width)
            val cardW = minOf(colW - 6, 72).coerceAtLeast(52)
            val innerLeftPad = ((colW - cardW) / 2).coerceAtLeast(0)
            val totalLeft = colL + innerLeftPad
            val totalRight = (width - totalLeft - cardW).coerceAtLeast(0)
            val pal = InteractiveTheme.current
            val isWatercolor = pal.style == PikTuiStyle.WATERCOLOR
            val isRounded = pal.cornerStyle != PikCornerStyle.SHARP
            val cardBg = if (isRounded || isWatercolor) {
                pal.bgSurface2.ifEmpty { pal.bgCanvas }
            } else {
                pal.bgCanvas
            }
            val titleRow = AnsiColors.bold(InteractiveTheme.primary("pik")) + InteractiveTheme.muted(S.welcomeReady)
            val modelRow = InteractiveTheme.secondary(S.welcomeStartCodingPrefix) +
                InteractiveTheme.primary("${model.provider}/${model.id}")

            if (isRounded) {
                val wallL = InteractiveTheme.canvasBorderWall("│", pal.accentSoftFg)
                val wallRFg = InteractiveTheme.elevatedBorderFg(pal)
                val wallR = InteractiveTheme.canvasBorderWall("│", wallRFg)
                fun roundedRow(content: String): String {
                    val inner = InteractiveTheme.fillSurface("  $content", (cardW - 2).coerceAtLeast(4), cardBg)
                    return InteractiveTheme.wrapWithColumnMargins(wallL + inner + wallR, totalLeft, totalRight)
                }
                val topRule = InteractiveTheme.wrapWithColumnMargins(
                    InteractiveTheme.roundedFeatheredBar(
                        width = cardW,
                        tl = "╭",
                        tr = "╮",
                        peakRgb = stageRgb,
                        leftCornerFg = pal.accentSoftFg,
                        rightCornerFg = wallRFg,
                        peakRatio = 0.5,
                        peakStrength = if (pal.isGrisPalette || pal.isNevaPalette) 0.72 else 0.55,
                        baseRgb = pal.ruleSoftRgb,
                    ),
                    totalLeft,
                    totalRight,
                )
                val botRule = InteractiveTheme.wrapWithColumnMargins(
                    InteractiveTheme.roundedFeatheredBar(
                        width = cardW,
                        tl = "╰",
                        tr = "╯",
                        peakRgb = pal.ruleSoftRgb,
                        leftCornerFg = pal.accentSoftFg,
                        rightCornerFg = wallRFg,
                        peakRatio = 0.5,
                        peakStrength = 0.48,
                        baseRgb = pal.ruleSoftRgb,
                    ),
                    totalLeft,
                    totalRight,
                )
                listOf(blank, topRule, roundedRow(titleRow), roundedRow(modelRow), botRule)
            } else {
                fun cardRow(content: String): String {
                    val inner = InteractiveTheme.fillSurface("  $content", cardW, cardBg)
                    return InteractiveTheme.wrapWithColumnMargins(inner, totalLeft, totalRight)
                }
                val topRule = InteractiveTheme.wrapWithColumnMargins(
                    InteractiveTheme.featheredRule(cardW, peakRgb = stageRgb, peakRatio = 0.5, peakStrength = if (pal.isGrisPalette) 0.68 else 0.52),
                    totalLeft,
                    totalRight,
                )
                val botRule = InteractiveTheme.wrapWithColumnMargins(
                    InteractiveTheme.featheredRule(cardW, peakRgb = pal.ruleSoftRgb, peakRatio = 0.5, peakStrength = 0.45),
                    totalLeft,
                    totalRight,
                )
                buildList {
                    add(blank)
                    if (!isWatercolor) add(topRule) else add(cardRow(""))
                    add(cardRow(titleRow))
                    add(cardRow(modelRow))
                    if (!isWatercolor) add(botRule) else add(cardRow(""))
                }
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
        if (cachedThemeVersion != uiRenderVersion()) {
            md?.invalidate()
        }
    }

    override fun render(width: Int): List<String> {
        val themeVer = uiRenderVersion()
        if (cachedWidth == width && cachedThemeVersion == themeVer && cachedLines != null) {
            return cachedLines!!
        }
        val pal = InteractiveTheme.current
        val style = pal.style
        val corner = pal.cornerStyle
        val surfaceBg = pal.bgSurface1

        val (leftM, cardW, rightM) = when (style) {
            PikTuiStyle.MONOLITH -> InteractiveTheme.contentColumnBounds(width)
            PikTuiStyle.CLASSIC_BOXED -> Triple(0, width.coerceAtLeast(8), 0)
            PikTuiStyle.HAIRLINE, PikTuiStyle.WATERCOLOR -> {
                val maxM = if (corner != PikCornerStyle.SHARP) 2 else 3
                val m = minOf(maxM, ((width - 28) / 2).coerceAtLeast(0))
                Triple(m, (width - m * 2).coerceAtLeast(8), m)
            }
        }
        val leadCols = when {
            style == PikTuiStyle.CLASSIC_BOXED -> 2 // "▎ "
            corner == PikCornerStyle.SOFT_ROUNDED -> 4 // "│  ... │"
            corner == PikCornerStyle.OPEN_ARC -> 3 // "│  "
            corner == PikCornerStyle.MATTE_PILL -> 4 // "  ▏ "
            style == PikTuiStyle.HAIRLINE -> 3 // "▏  "
            style == PikTuiStyle.WATERCOLOR -> 2 // "  "
            else -> 3 // "   "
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

        val attachmentBadge = if (imageCount > 0) " " + InteractiveTheme.muted(S.userImageBadge(imageCount)) else ""
        val labelTag = "${InteractiveTheme.userLabel(S.userLabel)}$attachmentBadge"

        val out = ArrayList<String>(bodyLines.size + 4)
        out += InteractiveTheme.canvasBlank(width)

        when {
            style == PikTuiStyle.CLASSIC_BOXED -> {
                val rail = InteractiveTheme.accent("▎")
                out += InteractiveTheme.fillSurface("$rail $labelTag", cardW, surfaceBg)
                for (line in bodyLines) {
                    out += InteractiveTheme.fillSurface("$rail $line", cardW, surfaceBg)
                }
            }
            corner == PikCornerStyle.OPEN_ARC -> {
                val topArc = InteractiveTheme.openArcTopRule(
                    width = cardW,
                    cornerFg = pal.accentFg,
                    peakRgb = pal.ruleAccentRgb,
                    leftTag = labelTag,
                    peakStrength = 0.58,
                )
                out += InteractiveTheme.wrapWithColumnMargins(topArc, leftM, rightM)
                val rail = InteractiveTheme.canvasBorderWall("│", pal.accentFg)
                val bodyW = (cardW - 1).coerceAtLeast(4)
                if (bodyLines.isEmpty()) {
                    out += InteractiveTheme.wrapWithColumnMargins(rail + InteractiveTheme.fillSurface("", bodyW, surfaceBg), leftM, rightM)
                } else {
                    for (line in bodyLines) {
                        val row = rail + InteractiveTheme.fillSurface("  $line", bodyW, surfaceBg)
                        out += InteractiveTheme.wrapWithColumnMargins(row, leftM, rightM)
                    }
                }
                val botArc = InteractiveTheme.openArcBottomRule(
                    width = cardW,
                    cornerFg = pal.accentSoftFg,
                    peakRgb = pal.ruleSoftRgb,
                    peakStrength = 0.30,
                )
                out += InteractiveTheme.wrapWithColumnMargins(botArc, leftM, rightM)
            }
            corner == PikCornerStyle.SOFT_ROUNDED -> {
                val topBar = InteractiveTheme.roundedFeatheredBar(
                    width = cardW,
                    tl = "╭",
                    tr = "╮",
                    peakRgb = pal.ruleAccentRgb,
                    leftCornerFg = pal.accentFg,
                    rightCornerFg = pal.borderDimFg,
                    leftTag = labelTag,
                    peakRatio = 0.08,
                    peakStrength = 0.72,
                )
                out += InteractiveTheme.wrapWithColumnMargins(topBar, leftM, rightM)
                val lWall = InteractiveTheme.canvasBorderWall("│", pal.accentFg)
                val rWall = InteractiveTheme.canvasBorderWall("│", pal.borderDimFg)
                val bodyW = (cardW - 2).coerceAtLeast(4)
                if (bodyLines.isEmpty()) {
                    out += InteractiveTheme.wrapWithColumnMargins(lWall + InteractiveTheme.fillSurface("", bodyW, surfaceBg) + rWall, leftM, rightM)
                } else {
                    for (line in bodyLines) {
                        val row = lWall + InteractiveTheme.fillSurface("  $line", bodyW, surfaceBg) + rWall
                        out += InteractiveTheme.wrapWithColumnMargins(row, leftM, rightM)
                    }
                }
                val botBar = InteractiveTheme.roundedFeatheredBar(
                    width = cardW,
                    tl = "╰",
                    tr = "╯",
                    peakRgb = pal.ruleSoftRgb,
                    leftCornerFg = pal.accentSoftFg,
                    rightCornerFg = pal.borderDimFg,
                    peakRatio = 0.12,
                    peakStrength = 0.35,
                )
                out += InteractiveTheme.wrapWithColumnMargins(botBar, leftM, rightM)
            }
            corner == PikCornerStyle.MATTE_PILL -> {
                out += InteractiveTheme.wrapWithColumnMargins(InteractiveTheme.mattePillTop(cardW, surfaceBg), leftM, rightM)
                if (bodyLines.isEmpty()) {
                    out += InteractiveTheme.wrapWithColumnMargins(
                        InteractiveTheme.fillSurface("  ${InteractiveTheme.accent("▏")} $labelTag", cardW, surfaceBg),
                        leftM,
                        rightM,
                    )
                } else {
                    for ((idx, line) in bodyLines.withIndex()) {
                        val rowText = if (idx == 0) "  ${InteractiveTheme.accent("▏")} $labelTag  $line" else "    $line"
                        out += InteractiveTheme.wrapWithColumnMargins(InteractiveTheme.fillSurface(rowText, cardW, surfaceBg), leftM, rightM)
                    }
                }
                out += InteractiveTheme.wrapWithColumnMargins(InteractiveTheme.mattePillBottom(cardW, surfaceBg), leftM, rightM)
            }
            style == PikTuiStyle.MONOLITH -> {
                val leftPart = InteractiveTheme.accentSoft("── ") + labelTag + " "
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
            style == PikTuiStyle.WATERCOLOR -> {
                val headerRow = InteractiveTheme.fillSurface("  $labelTag", cardW, surfaceBg)
                out += InteractiveTheme.wrapWithColumnMargins(headerRow, leftM, rightM)
                for (line in bodyLines) {
                    val row = InteractiveTheme.fillSurface("  $line", cardW, surfaceBg)
                    out += InteractiveTheme.wrapWithColumnMargins(row, leftM, rightM)
                }
            }
            else -> {
                val headEdge = InteractiveTheme.accent("▏")
                val bodyEdge = InteractiveTheme.accentSoft("▏")
                val headerRow = InteractiveTheme.fillSurface("$headEdge  $labelTag", cardW, surfaceBg)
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
        if (cachedMarkdownThemeVersion != uiRenderVersion()) {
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
        val themeVer = uiRenderVersion()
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
                spreadLeftRight(leftHdr, InteractiveTheme.muted("Ctrl+T ${S.thinkingFoldedLabel}  "), colW)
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
                val isRoundedArc = !isClassicBoxed &&
                    (pal.cornerStyle == PikCornerStyle.OPEN_ARC || pal.cornerStyle == PikCornerStyle.SOFT_ROUNDED)
                val isHairline = pal.style == PikTuiStyle.HAIRLINE
                val leadPad = " ".repeat((bodyIndent - 2).coerceAtLeast(0))
                val indentStr = when {
                    isClassicBoxed -> "  " + InteractiveTheme.borderSubtle("┆ ")
                    isRoundedArc -> leadPad + InteractiveTheme.borderSubtle("│  ")
                    isHairline -> leadPad + InteractiveTheme.borderSubtle("▏ ")
                    else -> " ".repeat(bodyIndent)
                }
                if (showThinking) {
                    if (isRoundedArc) {
                        built += InteractiveTheme.wrapWithColumnMargins(
                            InteractiveTheme.fillCanvas(leadPad + InteractiveTheme.borderSubtle("╭─ ") + InteractiveTheme.muted(S.thinkingFoldedLabel), colW),
                            leftM,
                            rightM,
                        )
                    } else if (!isClassicBoxed) {
                        val eyebrowIndent = if (isHairline) indentStr else " ".repeat(bodyIndent)
                        built += InteractiveTheme.wrapWithColumnMargins(
                            InteractiveTheme.fillCanvas(eyebrowIndent + InteractiveTheme.muted(S.thinkingFoldedLabel), colW),
                            leftM,
                            rightM,
                        )
                    }
                    val innerW = (colW - bodyIndent - if (isRoundedArc) 3 else 2).coerceAtLeast(8)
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
                                    truncateToWidth(S.thinkingTruncatedHead(thinkingExtraLines), innerW),
                                ),
                                colW,
                            ),
                            leftM,
                            rightM,
                        )
                    }
                    if (isRoundedArc) {
                        built += InteractiveTheme.wrapWithColumnMargins(
                            InteractiveTheme.fillCanvas(leadPad + InteractiveTheme.borderSubtle("╰─"), colW),
                            leftM,
                            rightM,
                        )
                    }
                } else {
                    val collapsedW = (colW - bodyIndent - 3).coerceAtLeast(8)
                    val collapsedLead = if (isRoundedArc) leadPad + InteractiveTheme.borderSubtle("╭─ ") else indentStr
                    built += InteractiveTheme.wrapWithColumnMargins(
                        InteractiveTheme.fillCanvas(
                            collapsedLead + InteractiveTheme.muted(
                                truncateToWidth("${S.thinkingHeading}… ${S.thinkingFoldedWords(thinkingCharCount)}", collapsedW),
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
                val errText = "${S.stopError}: ${message.errorMessage ?: "Request failed"}"
                wrapTextWithAnsi(InteractiveTheme.error(errText), stopInnerW).map {
                    InteractiveTheme.wrapWithColumnMargins(InteractiveTheme.fillCanvas("$stopIndent$it", colW), leftM, rightM)
                }
            }
            StopReason.ABORTED -> listOf(
                InteractiveTheme.wrapWithColumnMargins(
                    InteractiveTheme.fillCanvas(stopIndent + InteractiveTheme.warning(S.stopAborted), colW),
                    leftM,
                    rightM,
                ),
            )
            StopReason.LENGTH -> wrapTextWithAnsi(
                InteractiveTheme.warning(S.stopOutputTruncated),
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
    // Incremental exact newline counter for streaming shell tools + reusable raw line offset index for virtualized read
    private var trackedNewlineOutput: String = ""
    private var trackedNewlineCount: Int = -1
    private var trackedCleanRawPrefix: String = ""
    private var cachedReadLineStarts: IntArray? = null
    private var cachedReadLineEnds: IntArray? = null
    private var cachedReadLineCount: Int = 0
    private var cachedReadIndexedOutput: String? = null

    private fun invalidateContent() {
        cachedHeader = null
        cachedMeta = null
        cachedBody = null
        cachedBodyComputed = false
        cachedWrappedBodyLines = null
        cachedLines = null
    }

    private fun isLikelyStreamingAppend(prev: String, next: String): Boolean {
        val pLen = prev.length
        if (pLen == 0 || next.length < pLen) return false
        if (pLen <= 1024) return next.startsWith(prev)
        // O(1) three-anchor prefix verification (head 64 + mid 64 + tail 64) eliminates O(N^2) prefix scans
        // during 400KB+ streaming bash updates; complete() always performs an exact final count.
        val sample = 64
        val mid = (pLen - sample) ushr 1
        val tail = pLen - sample
        return next.regionMatches(0, prev, 0, sample) &&
            next.regionMatches(mid, prev, mid, sample) &&
            next.regionMatches(tail, prev, tail, sample)
    }

    private fun countNewlinesRange(text: String, fromIndex: Int, endExclusive: Int): Int {
        var count = 0
        var nl = text.indexOf('\n', fromIndex)
        while (nl in fromIndex until endExclusive) {
            count++
            nl = text.indexOf('\n', nl + 1)
        }
        return count
    }

    private fun updateTrackedNewlineCount(next: String, exact: Boolean) {
        if (toolName != "bash" && toolName != "powershell") {
            trackedNewlineOutput = ""
            trackedNewlineCount = -1
            return
        }
        val prev = trackedNewlineOutput
        val prevCount = trackedNewlineCount
        if (!exact && prevCount >= 0 && isLikelyStreamingAppend(prev, next)) {
            trackedNewlineCount = prevCount + countNewlinesRange(next, prev.length, next.length)
            trackedNewlineOutput = next
        } else {
            trackedNewlineCount = countNewlinesRange(next, 0, next.length)
            trackedNewlineOutput = next
        }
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
        val next = extractToolOutputText(result, incremental = true)
        val detailsChanged = details != result.details
        val textChanged = outputText.length != next.length || outputText != next
        if (textChanged || detailsChanged) {
            updateTrackedNewlineCount(next, exact = false)
            outputText = next
            details = result.details
            if (detailsChanged || (toolName != "bash" && toolName != "powershell")) {
                invalidateContent()
            } else {
                // Streaming bash/powershell header & elapsed meta do not depend on outputText
                cachedBody = null
                cachedBodyComputed = false
                cachedWrappedBodyLines = null
                cachedLines = null
            }
        }
    }

    public fun complete(result: AgentToolResult, isError: Boolean, elapsedText: String? = null) {
        val nextState = if (isError || result.isError) ToolBoxState.ERROR else ToolBoxState.SUCCESS
        val nextOutput = extractToolOutputText(result, incremental = false)
        if (state != nextState || outputText != nextOutput || details != result.details || elapsedLabel != elapsedText) {
            updateTrackedNewlineCount(nextOutput, exact = true)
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
        if (cachedWrappedBodyThemeVersion != uiRenderVersion()) {
            cachedWrappedBodyLines = null
        }
    }

    override fun render(width: Int): List<String> {
        val themeVer = uiRenderVersion()
        if (cachedWidth == width && cachedThemeVersion == themeVer && cachedLines != null) {
            return cachedLines!!
        }
        val showBody = expanded || ToolRenderers.shouldShowBodyWhenCollapsed(toolName, state)
        val useVirtualizedRead = expanded &&
            toolName == "read" &&
            state != ToolBoxState.ERROR &&
            outputText.isNotBlank() &&
            outputText.length > 2_048

        if (cachedContentThemeVersion != themeVer || cachedHeader == null || cachedMeta == null) {
            cachedHeader = ToolRenderers.renderHeader(toolName, args, state, details, spinnerGlyph = spinnerGlyph)
            cachedMeta = ToolRenderers.renderTimelineMeta(toolName, args, outputText, state, details, elapsedLabel)
            cachedContentThemeVersion = themeVer
        }
        if (!useVirtualizedRead && (cachedBodyThemeVersion != themeVer || !cachedBodyComputed)) {
            cachedBody = if (showBody) {
                ToolRenderers.renderBody(
                    toolName,
                    args,
                    outputText,
                    details,
                    expanded,
                    state = state,
                    knownNewlineCount = trackedNewlineCount,
                )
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
        } else if (useVirtualizedRead) {
            val bodyIndent = headIndent + 2
            val bodyW = (colW - bodyIndent - rightPad).coerceAtLeast(1)
            val prefCanvas = InteractiveTheme.canvasSpaces(leftM + bodyIndent)
            val suffCanvas = InteractiveTheme.canvasSpaces(rightM + rightPad)
            val built = buildVirtualizedReadBody(bodyW, prefCanvas, suffCanvas)
            cachedWrappedBodyLines = built
            cachedWrappedBodyWidth = width
            cachedWrappedBodyThemeVersion = themeVer
            cachedWrappedBodyState = state
            built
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
                val useRoundedDiff = isDiff && checkDiffBg && pal.style != PikTuiStyle.CLASSIC_BOXED &&
                    pal.cornerStyle != PikCornerStyle.SHARP && bodyW >= 8
                val linesOut = ArrayList<String>(18)
                var firstDiffRowBg = ""
                var lastDiffRowBg = ""
                if (useRoundedDiff) {
                    val softWallFg = InteractiveTheme.elevatedBorderFg(pal)
                    when (pal.cornerStyle) {
                        PikCornerStyle.OPEN_ARC -> linesOut += prefCanvas + InteractiveTheme.openArcTopRule(bodyW, pal.borderDimFg, pal.ruleSoftRgb, peakStrength = 0.28) + suffCanvas
                        PikCornerStyle.SOFT_ROUNDED -> linesOut += prefCanvas + InteractiveTheme.roundedFeatheredBar(bodyW, "╭", "╮", pal.ruleSoftRgb, leftCornerFg = softWallFg, rightCornerFg = softWallFg, peakRatio = 0.5, peakStrength = 0.42, baseRgb = pal.ruleSoftRgb) + suffCanvas
                        else -> Unit
                    }
                }
                val diffTopSlotIdx = if (useRoundedDiff && pal.cornerStyle == PikCornerStyle.MATTE_PILL) {
                    linesOut += ""
                    linesOut.lastIndex
                } else {
                    -1
                }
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
                        if (firstDiffRowBg.isEmpty()) firstDiffRowBg = rowBg
                        lastDiffRowBg = rowBg
                        if (useRoundedDiff && pal.cornerStyle == PikCornerStyle.OPEN_ARC) {
                            val edgeFg = when (diffClass) {
                                '+' -> pal.diffAddFg
                                '-' -> pal.diffRemoveFg
                                else -> pal.borderDimFg
                            }
                            val rail = InteractiveTheme.canvasBorderWall("│", edgeFg)
                            val innerBodyW = (bodyW - 1).coerceAtLeast(1)
                            val wrapped = wrapTextWithAnsi(rawLine, (innerBodyW - 1).coerceAtLeast(1))
                            for (wl in wrapped) {
                                val closed = if ('\u001B' in wl && !wl.endsWith(AnsiColors.RESET)) wl + AnsiColors.RESET else wl
                                linesOut += prefCanvas + rail + InteractiveTheme.fillSurface(" $closed", innerBodyW, rowBg) + suffCanvas
                            }
                        } else if (useRoundedDiff && pal.cornerStyle == PikCornerStyle.SOFT_ROUNDED) {
                            val softWallFg = InteractiveTheme.elevatedBorderFg(pal)
                            val edgeFg = when (diffClass) {
                                '+' -> pal.diffAddFg
                                '-' -> pal.diffRemoveFg
                                else -> softWallFg
                            }
                            val lRail = InteractiveTheme.canvasBorderWall("│", edgeFg)
                            val rRail = InteractiveTheme.canvasBorderWall("│", softWallFg)
                            val innerBodyW = (bodyW - 2).coerceAtLeast(1)
                            val wrapped = wrapTextWithAnsi(rawLine, (innerBodyW - 1).coerceAtLeast(1))
                            for (wl in wrapped) {
                                val closed = if ('\u001B' in wl && !wl.endsWith(AnsiColors.RESET)) wl + AnsiColors.RESET else wl
                                linesOut += prefCanvas + lRail + InteractiveTheme.fillSurface(" $closed", innerBodyW, rowBg) + rRail + suffCanvas
                            }
                        } else {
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
                        }
                    } else if (useRoundedDiff && pal.cornerStyle == PikCornerStyle.OPEN_ARC) {
                        val rail = InteractiveTheme.canvasBorderWall("│", pal.borderDimFg)
                        val innerBodyW = (bodyW - 1).coerceAtLeast(1)
                        val wrapped = wrapTextWithAnsi(rawLine, (innerBodyW - 1).coerceAtLeast(1))
                        for (wl in wrapped) {
                            linesOut += prefCanvas + rail + InteractiveTheme.fillCanvas(" $wl", innerBodyW) + suffCanvas
                        }
                    } else if (useRoundedDiff && pal.cornerStyle == PikCornerStyle.SOFT_ROUNDED) {
                        val rail = InteractiveTheme.canvasBorderWall("│", InteractiveTheme.elevatedBorderFg(pal))
                        val innerBodyW = (bodyW - 2).coerceAtLeast(1)
                        val wrapped = wrapTextWithAnsi(rawLine, (innerBodyW - 1).coerceAtLeast(1))
                        for (wl in wrapped) {
                            linesOut += prefCanvas + rail + InteractiveTheme.fillCanvas(" $wl", innerBodyW) + rail + suffCanvas
                        }
                    } else {
                        val wrapped = wrapTextWithAnsi(rawLine, bodyW)
                        for (wl in wrapped) {
                            linesOut += prefCanvas + InteractiveTheme.fillCanvas(wl, bodyW) + suffCanvas
                        }
                    }
                }
                if (useRoundedDiff) {
                    val softWallFg = InteractiveTheme.elevatedBorderFg(pal)
                    when (pal.cornerStyle) {
                        PikCornerStyle.OPEN_ARC -> linesOut += prefCanvas + InteractiveTheme.openArcBottomRule(bodyW, pal.borderDimFg, pal.ruleSoftRgb, peakStrength = 0.28) + suffCanvas
                        PikCornerStyle.SOFT_ROUNDED -> linesOut += prefCanvas + InteractiveTheme.roundedFeatheredBar(bodyW, "╰", "╯", pal.ruleSoftRgb, leftCornerFg = softWallFg, rightCornerFg = softWallFg, peakRatio = 0.5, peakStrength = 0.42, baseRgb = pal.ruleSoftRgb) + suffCanvas
                        PikCornerStyle.MATTE_PILL -> {
                            val topBg = firstDiffRowBg.ifEmpty { hunkBg }
                            val botBg = lastDiffRowBg.ifEmpty { hunkBg }
                            if (diffTopSlotIdx >= 0) {
                                linesOut[diffTopSlotIdx] = prefCanvas + InteractiveTheme.mattePillTop(bodyW, topBg) + suffCanvas
                            }
                            linesOut += prefCanvas + InteractiveTheme.mattePillBottom(bodyW, botBg) + suffCanvas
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

    private fun ensureReadLineIndex() {
        val text = outputText
        if (cachedReadIndexedOutput === text && cachedReadLineStarts != null && cachedReadLineEnds != null) return
        val len = text.length
        var cap = 256
        var starts = IntArray(cap)
        var ends = IntArray(cap)
        var count = 0
        var pos = 0
        while (true) {
            val nl = text.indexOf('\n', pos)
            val rawEnd = if (nl < 0) len else nl
            val trimEnd = if (rawEnd > pos && text[rawEnd - 1] == '\r') rawEnd - 1 else rawEnd
            if (count == cap) {
                cap = cap shl 1
                starts = starts.copyOf(cap)
                ends = ends.copyOf(cap)
            }
            starts[count] = pos
            ends[count] = trimEnd
            count++
            if (nl < 0) break
            pos = nl + 1
        }
        cachedReadLineStarts = starts
        cachedReadLineEnds = ends
        cachedReadLineCount = count
        cachedReadIndexedOutput = text
    }

    private fun buildVirtualizedReadBody(
        bodyW: Int,
        prefCanvas: String,
        suffCanvas: String,
    ): List<String> {
        ensureReadLineIndex()
        val text = outputText
        val starts = cachedReadLineStarts!!
        val ends = cachedReadLineEnds!!
        val lineCount = cachedReadLineCount
        val pathArg = (args["path"] as? JsonPrimitive)?.contentOrNull
        val lang = dev.pik.tui.util.SyntaxHighlight.detectLanguageFromPath(pathArg)
        val startOffset = ((args["offset"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 1).coerceAtLeast(1)
        val gutterWidth = (startOffset + (lineCount - 1).coerceAtLeast(0)).toString().length.coerceAtLeast(4)
        val gutterCols = gutterWidth + 2

        fun isBannerAt(s: Int, e: Int): Boolean {
            val l = e - s
            if (l < 14) return false
            val c0 = text[s]
            return (c0 == '[' && (text.startsWith("[Showing lines ", s) || text.startsWith("[More lines remain", s))) ||
                (c0 == 'S' && text.startsWith("Showing lines ", s))
        }

        // Compute exact line-number assignment and wrapped-row heights without syntax-highlighting offscreen rows.
        val lineNumbers = IntArray(lineCount)
        var curNum = startOffset
        var allSingleRow = true
        var rowEnds: IntArray? = null
        var accRows = 0
        for (i in 0 until lineCount) {
            val s = starts[i]
            val e = ends[i]
            val banner = isBannerAt(s, e)
            val assignedNum = if (banner) -1 else curNum++
            lineNumbers[i] = assignedNum
            val rawLen = e - s
            val maxAsciiFit = if (banner) bodyW else (bodyW - gutterCols)
            var h = 1
            var fastAsciiOk = rawLen <= maxAsciiFit
            if (fastAsciiOk) {
                for (k in s until e) {
                    val ch = text[k].code
                    if (ch < 0x20 || ch >= 0x7F) {
                        fastAsciiOk = false
                        break
                    }
                }
            }
            if (!fastAsciiOk) {
                val raw = text.substring(s, e)
                val styled = formatReadSourceLine(raw, assignedNum, gutterWidth, lang)
                h = wrapTextWithAnsi(styled, bodyW).size
                if (h != 1 && allSingleRow) {
                    allSingleRow = false
                    rowEnds = IntArray(lineCount)
                    for (j in 0 until i) rowEnds[j] = j + 1
                    accRows = i
                }
            }
            accRows += h
            if (rowEnds != null) rowEnds[i] = accRows
        }

        val totalRows = if (allSingleRow) lineCount else accRows
        val syntaxTheme = InteractiveTheme.current.syntax
        return object : AbstractList<String>() {
            // Bounded direct-mapped cache (256 slots) keeps repeated viewport reads O(1) with tiny RAM
            private val cacheKeys = IntArray(256) { -1 }
            private val cacheVals = arrayOfNulls<String>(256)

            override val size: Int get() = totalRows

            override fun get(index: Int): String {
                if (index !in 0 until totalRows) throw IndexOutOfBoundsException("Index $index out of bounds for length $totalRows")
                val slot = index and 255
                if (cacheKeys[slot] == index) {
                    cacheVals[slot]?.let { return it }
                }
                val srcIdx: Int
                val subRow: Int
                if (allSingleRow) {
                    srcIdx = index
                    subRow = 0
                } else {
                    val re = rowEnds!!
                    var lo = 0
                    var hi = lineCount - 1
                    while (lo < hi) {
                        val mid = (lo + hi) ushr 1
                        if (re[mid] <= index) lo = mid + 1 else hi = mid
                    }
                    srcIdx = lo
                    val segStart = if (lo == 0) 0 else re[lo - 1]
                    subRow = index - segStart
                }
                val raw = text.substring(starts[srcIdx], ends[srcIdx])
                val styled = formatReadSourceLine(raw, lineNumbers[srcIdx], gutterWidth, lang, syntaxTheme)
                val renderedRow = if (allSingleRow) {
                    prefCanvas + InteractiveTheme.fillCanvas(styled, bodyW) + suffCanvas
                } else {
                    val wrapped = wrapTextWithAnsi(styled, bodyW)
                    val wl = wrapped.getOrElse(subRow) { wrapped.lastOrNull().orEmpty() }
                    prefCanvas + InteractiveTheme.fillCanvas(wl, bodyW) + suffCanvas
                }
                cacheKeys[slot] = index
                cacheVals[slot] = renderedRow
                return renderedRow
            }
        }
    }

    private fun formatReadSourceLine(
        raw: String,
        lineNum: Int,
        gutterWidth: Int,
        lang: String?,
        syntaxTheme: dev.pik.tui.util.SyntaxTheme = InteractiveTheme.current.syntax,
    ): String {
        if (lineNum < 0) return InteractiveTheme.dim(raw)
        val num = InteractiveTheme.muted(lineNum.toString().padStart(gutterWidth) + "  ")
        val highlighted = if (lang != null) {
            dev.pik.tui.util.SyntaxHighlight.highlightLine(raw, lang, syntaxTheme)
        } else {
            raw
        }
        return num + InteractiveTheme.primary(highlighted)
    }

    private fun sanitizeUntrustedToolText(raw: String, incremental: Boolean): String {
        val prev = trackedCleanRawPrefix
        val scanFrom = if (incremental && prev.isNotEmpty() && isLikelyStreamingAppend(prev, raw)) prev.length else 0
        if (raw.indexOf('\u001B', scanFrom) < 0) {
            trackedCleanRawPrefix = raw
            return raw
        }
        if (raw.indexOf("\u001B_pi:", scanFrom) < 0) {
            if (scanFrom > 0 || raw.indexOf("\u001B_pi:") < 0) {
                trackedCleanRawPrefix = raw
                return raw
            }
        }
        trackedCleanRawPrefix = ""
        return raw.replace(dev.pik.tui.util.CURSOR_MARKER, "")
            .replace(dev.pik.tui.util.FAKE_CURSOR_START, "")
            .replace(dev.pik.tui.util.FAKE_CURSOR_END, "")
    }

    private fun extractToolOutputText(result: AgentToolResult, incremental: Boolean = false): String {
        val blocks = result.content
        if (blocks.isEmpty()) return ""
        if (blocks.size == 1) {
            return sanitizeUntrustedToolText((blocks[0] as? TextContent)?.text.orEmpty(), incremental)
        }
        trackedCleanRawPrefix = ""
        val sb = StringBuilder()
        var first = true
        for (block in blocks) {
            if (block is TextContent) {
                if (!first) sb.append('\n')
                first = false
                sb.append(block.text)
            }
        }
        return sanitizeUntrustedToolText(sb.toString(), incremental = false)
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
        if (cachedBodyThemeVersion != uiRenderVersion()) {
            bodyDirty = true
        }
    }

    override fun render(width: Int): List<String> {
        val themeVer = uiRenderVersion()
        if (cachedWidth == width && cachedThemeVersion == themeVer && cachedLines != null) {
            return cachedLines!!
        }
        val res = result
        val pal = InteractiveTheme.current
        val (leftM, colW, rightM) = InteractiveTheme.contentColumnBounds(width)
        val isMonolith = pal.style == PikTuiStyle.MONOLITH
        val indent = if (isMonolith) 4 else 5
        val rightPad = if (isMonolith) 2 else 3
        val isRoundedArc = pal.style != PikTuiStyle.CLASSIC_BOXED &&
            (pal.cornerStyle == PikCornerStyle.OPEN_ARC || pal.cornerStyle == PikCornerStyle.SOFT_ROUNDED)
        val railStyle: (String) -> String = when {
            excludedFromContext -> InteractiveTheme::muted
            res == null -> InteractiveTheme::bashBorder
            res.cancelled -> InteractiveTheme::warning
            res.exitCode == 0 && !res.timedOut -> InteractiveTheme::success
            else -> InteractiveTheme::error
        }
        val bodyLines = if (!bodyDirty && cachedBodyWidth == width && cachedBodyThemeVersion == themeVer) {
            cachedBodyLines
        } else {
            val shown = if (res != null && res.output.isNotBlank()) {
                formatCollapsedTailPreview(res.output, maxTailLines = 14)
            } else {
                formatLiveRingPreview(maxTailLines = 14)
            }
            val built = if (shown.isNotBlank()) {
                val bodyW = (colW - indent - 4 - rightPad).coerceAtLeast(10)
                val wrappedAll = ArrayList<String>(16)
                for (line in shown.lineSequence()) {
                    for (wl in wrapTextWithAnsi(InteractiveTheme.secondary(line), bodyW)) {
                        wrappedAll += wl
                    }
                }
                val acc = ArrayList<String>(wrappedAll.size)
                val indentSpaces = " ".repeat(indent)
                for (idx in wrappedAll.indices) {
                    val glyph = when {
                        !isRoundedArc -> "▏"
                        idx == wrappedAll.lastIndex -> "╰"
                        else -> "│"
                    }
                    acc += InteractiveTheme.wrapWithColumnMargins(
                        InteractiveTheme.fillCanvas(indentSpaces + railStyle(glyph) + "   " + wrappedAll[idx], colW),
                        leftM,
                        rightM,
                    )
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

        val headGlyph = when {
            !isRoundedArc -> "▏"
            bodyLines.isNotEmpty() -> "╭"
            else -> "╰"
        }
        val prefix = if (excludedFromContext) "!! " else "$ "
        val status = when {
            res == null -> {
                val timePart = elapsedLabel?.let { " $it" }.orEmpty()
                InteractiveTheme.warning("$spinnerGlyph (${S.bashRunning}$timePart · ${S.escAbortHint})")
            }
            res.cancelled -> InteractiveTheme.warning(S.bashCancelled)
            res.timedOut -> InteractiveTheme.error("(timed out)")
            else -> InteractiveTheme.muted("(${S.bashExitCode(res.exitCode ?: -1)})")
        }
        val headLeft = " ".repeat(indent) + "${railStyle(headGlyph)} " + AnsiColors.bold(InteractiveTheme.primary(prefix + command))
        val headerRow = InteractiveTheme.wrapWithColumnMargins(
            InteractiveTheme.fillCanvas(spreadLeftRight(headLeft, status + " ".repeat(rightPad), colW), colW),
            leftM,
            rightM,
        )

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
        val themeVer = uiRenderVersion()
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
        val themeVer = uiRenderVersion()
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
                "   " + InteractiveTheme.accentSoft("▏ ") + InteractiveTheme.muted(S.moreWidgetLines(omitted)),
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
    private var cachedSessionRef: AgentSession? = null
    private var cachedLoopSnap: LoopRunSnapshot? = null
    private var cachedFocusedTrack: String? = null
    private var cachedLoopDebugEnabled: Boolean = false
    private var cachedContextUsage: ContextUsageSnapshot? = null
    private var cachedStats: SessionStats? = null

    private var cachedWidth: Int = -1
    private var cachedHeight: Int = -1
    private var cachedModel: Model? = null
    private var cachedThinking: ThinkingLevel? = null
    private var cachedSessionId: String? = null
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
        val ctxUsage = activeSession.getContextUsage()
        val contextChanged = ctxUsage != cachedContextUsage || activeSession !== cachedSessionRef
        val stats = activeSession.getSessionStats()
        val statsChanged = stats !== cachedStats || activeSession !== cachedSessionRef
        if (contextChanged) cachedContextUsage = ctxUsage
        if (statsChanged) cachedStats = stats

        val model = activeSession.model
        val thinking = activeSession.thinkingLevel
        val sessionId = activeSession.sessionId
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
        val themeVer = uiRenderVersion()

        if (
            !contextChanged &&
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
            cachedSessionId == sessionId &&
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
        val corner = pal.cornerStyle
        val isRoundedInsp = pal.style != PikTuiStyle.CLASSIC_BOXED && corner != PikCornerStyle.SHARP
        val hasRail = !isWatercolor || isRoundedInsp
        val panelW = when {
            isRoundedInsp && (corner == PikCornerStyle.SOFT_ROUNDED || corner == PikCornerStyle.MATTE_PILL) -> (width - 2).coerceAtLeast(10)
            hasRail -> (width - 1).coerceAtLeast(10)
            else -> width.coerceAtLeast(10)
        }
        val innerW = when {
            isRoundedInsp && corner == PikCornerStyle.SOFT_ROUNDED -> (panelW - 6).coerceAtLeast(8)
            isRoundedInsp && corner == PikCornerStyle.OPEN_ARC -> (panelW - 5).coerceAtLeast(8)
            else -> (panelW - 4).coerceAtLeast(8)
        }
        val compact = height <= 22
        val rows = ArrayList<String>(height)

        fun section(title: String) {
            if (rows.isNotEmpty() && !compact) rows += ""
            rows += if (isWatercolor) AnsiColors.italic(InteractiveTheme.muted(title)) else InteractiveTheme.muted(title)
        }

        // SESSION
        section(S.inspectorSectionSession)
        val shortSessionId = activeSession.sessionId.take(8).ifEmpty { S.inspectorActiveFallback }
        val sessionLabel = if (!sessionName.isNullOrBlank()) {
            InteractiveTheme.primary(sessionName)
        } else {
            val turnSuffix = if (stats.userMessages > 0) {
                InteractiveTheme.muted(" · ${S.inspectorTurns(stats.userMessages)}")
            } else {
                ""
            }
            InteractiveTheme.secondary("#$shortSessionId") + turnSuffix
        }
        rows += if (pendingQueueCount > 0) {
            val queueBadge = InteractiveTheme.accent(S.inspectorQueued(pendingQueueCount))
            spreadLeftRight(sessionLabel, queueBadge, innerW)
        } else {
            truncateToWidth(sessionLabel, innerW)
        }

        // MODEL
        section(S.inspectorSectionModel)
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
            InteractiveTheme.muted(if (pal.isGrisPalette) S.inspectorStageLabel else S.inspectorThinkingLabel) + stageColor(stageText),
            innerW,
        )

        // CONTEXT
        section(S.inspectorSectionContext)
        val ctxWindow = ctxUsage.contextWindow.coerceAtLeast(1)
        val isUnknownCtx = ctxUsage.source == ContextEstimateSource.UNKNOWN || ctxUsage.tokens == null
        val estTokens = ctxUsage.effectiveTokens
        val pct = ctxUsage.percentInt
        val barW = (innerW - 7).coerceIn(6, 18)
        val pctStyled = when {
            isUnknownCtx -> InteractiveTheme.muted("?%")
            pct >= 90 -> InteractiveTheme.error("$pct%")
            pct >= 70 -> InteractiveTheme.warning("$pct%")
            else -> InteractiveTheme.secondary("$pct%")
        }
        rows += InteractiveTheme.progressBar(if (isUnknownCtx) 0 else pct, barW) + "  " + pctStyled
        val costLabel = if (model.isCliBackend && stats.cost == 0.0) "SUB" else formatCostUsd(stats.cost)
        val tokText = if (isUnknownCtx) "—" else formatTokenCount(estTokens)
        rows += truncateToWidth(
            InteractiveTheme.muted("$tokText / ${ctxWindow / 1000}k · $costLabel"),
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
        section(if (tools.isEmpty()) S.inspectorSectionTools else "${S.inspectorSectionTools} · ${tools.size}")
        if (tools.isEmpty()) {
            val emptyToolText = if (model.isCliBackend) "CLI: ${model.provider}" else S.inspectorNoToolsYet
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
            section(S.inspectorSectionLoop)
            val statusStyled = when (loopSnap.status) {
                LoopRunStatus.RUNNING -> InteractiveTheme.success(S.loopStatusRunning)
                LoopRunStatus.PAUSED, LoopRunStatus.PAUSED_CONFLICT -> InteractiveTheme.warning(S.loopStatusPaused)
                LoopRunStatus.COMPLETED -> InteractiveTheme.accent(S.loopStatusDone)
                LoopRunStatus.FAILED -> InteractiveTheme.error(S.loopStatusFail)
                else -> InteractiveTheme.muted(loopSnap.status.name)
            }
            rows += truncateToWidth("$statusStyled " + InteractiveTheme.muted("· ${S.loopStepsCount(loopSnap.totalSteps)}"), innerW)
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
                    InteractiveTheme.warning(S.inspectorLoopDebugOn),
                    innerW,
                )
            }
        }

        // MCP
        section(S.inspectorSectionMcp)
        if (mcpSnaps.isEmpty()) {
            rows += InteractiveTheme.muted(S.inspectorMcpNone)
        } else {
            for (snap in mcpSnaps.take(if (compact) 2 else 4)) {
                val nameStyled = when (snap.status) {
                    McpConnectionStatus.CONNECTED -> InteractiveTheme.secondary(snap.name)
                    McpConnectionStatus.CONNECTING -> InteractiveTheme.warning(snap.name)
                    else -> InteractiveTheme.error(snap.name)
                }
                rows += truncateToWidth(
                    "$nameStyled " + InteractiveTheme.muted(S.inspectorToolCount(snap.tools.size)),
                    innerW,
                )
            }
        }

        // EXTENSION STATUSES & WIDGETS
        if (extStatuses.isNotEmpty() || extWidgets.isNotEmpty()) {
            section(S.inspectorSectionExtensions)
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

        val bgInsp = pal.bgInspector
        val canvasSpacer = InteractiveTheme.canvasSpaces(1)
        val titleStyled = AnsiColors.bold(InteractiveTheme.primary(S.inspectorTitle))
        val out = ArrayList<String>(height.coerceAtLeast(2))

        when {
            isRoundedInsp && corner == PikCornerStyle.OPEN_ARC && height >= 4 -> {
                val addOuterPad = height >= 8
                if (addOuterPad) out += InteractiveTheme.canvasBlank(width)
                out += canvasSpacer + InteractiveTheme.openArcTopRule(
                    width = panelW,
                    cornerFg = pal.borderDimFg,
                    peakRgb = pal.ruleSoftRgb,
                    leftTag = titleStyled,
                    peakStrength = 0.45,
                )
                val bodyRows = (height - if (addOuterPad) 4 else 2).coerceAtLeast(0)
                val wall = InteractiveTheme.canvasBorderWall("│", pal.borderDimFg)
                val fillW = (panelW - 1).coerceAtLeast(4)
                for (r in 0 until bodyRows) {
                    val content = if (r < rows.size) "  " + truncateToWidth(rows[r], innerW) else ""
                    out += canvasSpacer + wall + InteractiveTheme.fillSurface(content, fillW, bgInsp)
                }
                out += canvasSpacer + InteractiveTheme.openArcBottomRule(
                    width = panelW,
                    cornerFg = pal.borderDimFg,
                    peakRgb = pal.ruleSoftRgb,
                    peakStrength = 0.32,
                )
                if (addOuterPad) out += InteractiveTheme.canvasBlank(width)
            }
            isRoundedInsp && corner == PikCornerStyle.SOFT_ROUNDED && height >= 4 -> {
                val addOuterPad = height >= 8
                if (addOuterPad) out += InteractiveTheme.canvasBlank(width)
                out += canvasSpacer + InteractiveTheme.roundedFeatheredBar(
                    width = panelW,
                    tl = "╭",
                    tr = "╮",
                    peakRgb = pal.ruleSoftRgb,
                    leftTag = titleStyled,
                    peakRatio = 0.18,
                    peakStrength = 0.50,
                ) + canvasSpacer
                val bodyRows = (height - if (addOuterPad) 4 else 2).coerceAtLeast(0)
                val wall = InteractiveTheme.canvasBorderWall("│", pal.borderDimFg)
                val fillW = (panelW - 2).coerceAtLeast(4)
                for (r in 0 until bodyRows) {
                    val content = if (r < rows.size) "  " + truncateToWidth(rows[r], innerW) else ""
                    out += canvasSpacer + wall + InteractiveTheme.fillSurface(content, fillW, bgInsp) + wall + canvasSpacer
                }
                out += canvasSpacer + InteractiveTheme.roundedFeatheredBar(
                    width = panelW,
                    tl = "╰",
                    tr = "╯",
                    peakRgb = pal.ruleSoftRgb,
                    peakRatio = 0.5,
                    peakStrength = 0.35,
                ) + canvasSpacer
                if (addOuterPad) out += InteractiveTheme.canvasBlank(width)
            }
            isRoundedInsp && corner == PikCornerStyle.MATTE_PILL && height >= 6 -> {
                val addOuterPad = height >= 8
                if (addOuterPad) out += InteractiveTheme.canvasBlank(width)
                out += canvasSpacer + InteractiveTheme.mattePillTop(panelW, bgInsp) + canvasSpacer
                out += canvasSpacer + InteractiveTheme.fillSurface("  $titleStyled", panelW, bgInsp) + canvasSpacer
                val divW = (panelW - 4).coerceAtLeast(4)
                val div = InteractiveTheme.featheredRule(divW, pal.ruleSoftRgb, pal.ruleEdgeRgb, pal.ruleMidRgb, peakRatio = 0.15, bgCode = bgInsp, peakStrength = 0.45)
                out += canvasSpacer + InteractiveTheme.fillSurface("  $div  ", panelW, bgInsp) + canvasSpacer
                val bodyRows = (height - if (addOuterPad) 6 else 4).coerceAtLeast(0)
                for (r in 0 until bodyRows) {
                    val content = if (r < rows.size) "  " + truncateToWidth(rows[r], innerW) else ""
                    out += canvasSpacer + InteractiveTheme.fillSurface(content, panelW, bgInsp) + canvasSpacer
                }
                out += canvasSpacer + InteractiveTheme.mattePillBottom(panelW, bgInsp) + canvasSpacer
                if (addOuterPad) out += InteractiveTheme.canvasBlank(width)
            }
            else -> {
                val titleRow = "  $titleStyled"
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
            }
        }

        cachedSessionRef = activeSession
        cachedLoopSnap = loopSnap
        cachedFocusedTrack = focusedTrack
        cachedLoopDebugEnabled = loopDebugEnabled
        cachedWidth = width
        cachedHeight = height
        cachedModel = model
        cachedThinking = thinking
        cachedSessionId = sessionId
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
    private var cachedSessionRef: AgentSession? = null
    private var cachedLoopHud: String? = null
    private var cachedContextUsage: ContextUsageSnapshot? = null
    private var cachedStats: SessionStats? = null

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
        val ctxUsage = activeSession.getContextUsage()
        val contextChanged = ctxUsage != cachedContextUsage || activeSession !== cachedSessionRef
        val stats = activeSession.getSessionStats()
        val statsChanged = stats !== cachedStats || activeSession !== cachedSessionRef
        if (contextChanged) cachedContextUsage = ctxUsage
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
        val themeVer = uiRenderVersion()

        if (
            !contextChanged &&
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

        val ctxWindow = ctxUsage.contextWindow.coerceAtLeast(1)
        val isUnknownCtx = ctxUsage.source == ContextEstimateSource.UNKNOWN || ctxUsage.tokens == null
        val pct = ctxUsage.percentInt
        val pctLabel = if (isUnknownCtx) "?%/${ctxWindow / 1000}k" else "${pct}%/${ctxWindow / 1000}k"
        val pctStyled = when {
            isUnknownCtx -> InteractiveTheme.muted(pctLabel)
            pct >= 90 -> InteractiveTheme.error(pctLabel)
            pct >= 70 -> InteractiveTheme.warning(pctLabel)
            else -> InteractiveTheme.secondary(pctLabel)
        }

        val line = if (width < 64) {
            val modelBudget = (width / 3).coerceIn(10, 22)
            val right = InteractiveTheme.accent(truncateToWidth(model.id, modelBudget)) + " "
            val left = when {
                !toast.isNullOrBlank() -> " " + truncateToWidth(toast, (width - modelBudget - 3).coerceAtLeast(8))
                !following && linesBelow > 0 -> " " + InteractiveTheme.warning(S.headerNewLinesBelow(linesBelow))
                else -> " " + InteractiveTheme.progressBar(if (isUnknownCtx) 0 else pct, 6) + " " +
                    InteractiveTheme.muted(if (isUnknownCtx) "?%" else "$pct%")
            }
            spreadLeftRight(left, right, width)
        } else {
            val left = when {
                !toast.isNullOrBlank() -> " $toast"
                !following && linesBelow > 0 ->
                    " " + InteractiveTheme.warning(S.footerLinesBelowFull(linesBelow)) +
                        InteractiveTheme.muted(S.footerLinesBelowHint)
                !extStatus.isNullOrBlank() -> " " + InteractiveTheme.secondary(extStatus)
                else -> {
                    val sessionPrefix = if (width >= 80 && !sessionName.isNullOrBlank()) {
                        InteractiveTheme.secondary(truncateToWidth(sessionName, 18)) + InteractiveTheme.muted(" · ")
                    } else {
                        ""
                    }
                    val bar = InteractiveTheme.progressBar(if (isUnknownCtx) 0 else pct, 8)
                    val costLabel = if (model.isCliBackend && stats.cost == 0.0) "SUB" else formatCostUsd(stats.cost)
                    " " + sessionPrefix + "$bar $pctStyled" + InteractiveTheme.muted(" · $costLabel")
                }
            }
            val cliSuffix = if (cliBadge.isNotEmpty() && width >= 78) InteractiveTheme.accent(" · $cliBadge") else ""
            val mcpBadge = if (mcpTotal == 0 || width < 104) "" else InteractiveTheme.muted(" · mcp:$mcpConnected/$mcpTotal")
            val modelDisplay = if (width < 92) truncateToWidth(model.id, (width / 4).coerceIn(14, 24)) else model.id
            val rightCore = InteractiveTheme.secondary(modelDisplay) +
                InteractiveTheme.muted(" · ") + InteractiveTheme.accent(thinking.name.lowercase()) +
                cliSuffix + mcpBadge
            val pal = InteractiveTheme.current
            val keyHintPart = if (pal.style != PikTuiStyle.CLASSIC_BOXED) {
                val remBudget = width - visibleWidth(left) - visibleWidth(rightCore) - 11
                if (remBudget >= 14) {
                    val hints = formatBottomKeyHints(
                        maxWidth = remBudget,
                        includeInspector = width >= InteractiveMode.SPLIT_MIN_WIDTH,
                        isGrisPalette = pal.isGrisPalette,
                    )
                    if (hints.isNotEmpty()) InteractiveTheme.muted("  ·  ") + hints else ""
                } else {
                    ""
                }
            } else {
                ""
            }
            val right = rightCore + keyHintPart + " "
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
        InteractiveTheme.muted(S.earlierLines(earlierLines)) + "\n" + cleanTail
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
