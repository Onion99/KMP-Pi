package dev.pik.coding.modes.interactive.loop

import dev.pik.coding.i18n.S
import dev.pik.coding.loop.LoopRoleStore
import dev.pik.coding.loop.LoopStepDryRunPreview
import dev.pik.coding.modes.interactive.InteractiveTheme
import dev.pik.tui.core.Component
import dev.pik.tui.input.KeybindingsManager
import dev.pik.tui.input.MouseEvent
import dev.pik.tui.input.MouseEventKind
import dev.pik.tui.input.isKeyRelease
import dev.pik.tui.input.parseKey
import dev.pik.tui.util.AnsiColors
import dev.pik.tui.util.truncateToWidth
import dev.pik.tui.util.visibleWidth

/**
 * Scrollable zero-side-effect Dry-Run Prompt Preview modal launched via `V` from Loop Studio.
 * Displays the exact resolved model/tools/permissions, `System Prompt`, and compiled `User Prompt`
 * produced by [dev.pik.coding.loop.LoopPromptDryRunCompiler] so operators verify step payloads
 * in < 2ms without spending tokens.
 */
public class LoopStepDryRunModal(
    private val preview: LoopStepDryRunPreview,
    private val keybindings: KeybindingsManager = KeybindingsManager(),
    private val viewportHeightProvider: () -> Int = { 26 },
    private val onClose: () -> Unit,
) : Component {
    override val capturesViewportInput: Boolean = true

    private var scrollOffset: Int = 0
    private var cachedWidth: Int = -1
    private var cachedBodyLines: List<String> = emptyList()

    override fun invalidate() {
        cachedWidth = -1
    }

    override fun handleMouse(event: MouseEvent, localRow: Int, localCol: Int): Boolean {
        return when (event.kind) {
            MouseEventKind.WHEEL_UP -> {
                scrollBy(-3)
                true
            }
            MouseEventKind.WHEEL_DOWN -> {
                scrollBy(3)
                true
            }
            else -> false
        }
    }

    private fun scrollBy(delta: Int) {
        val visibleRows = (viewportHeightProvider() - 7).coerceIn(6, 32)
        val maxScroll = (cachedBodyLines.size - visibleRows).coerceAtLeast(0)
        scrollOffset = (scrollOffset + delta).coerceIn(0, maxScroll)
    }

    override fun handleInput(data: String) {
        if (isKeyRelease(data)) return
        val parsed = parseKey(data)
        val actions = if (parsed != null) keybindings.actionsForParsedKey(parsed) else emptySet()
        when {
            parsed == "escape" || parsed == "ctrl+c" || parsed == "enter" || parsed == "v" || parsed == "q" -> onClose()
            parsed == "up" || "tui.select.up" in actions -> scrollBy(-1)
            parsed == "down" || "tui.select.down" in actions -> scrollBy(1)
            parsed == "pageup" -> scrollBy(-10)
            parsed == "pagedown" -> scrollBy(10)
            parsed == "home" -> scrollOffset = 0
            parsed == "end" -> scrollBy(10_000)
        }
    }

    private fun buildBodyLines(width: Int): List<String> {
        if (cachedWidth == width && cachedBodyLines.isNotEmpty()) return cachedBodyLines
        val out = ArrayList<String>(48)
        val wrapW = (width - 2).coerceAtLeast(24)

        fun appendWrappedBlock(raw: String, styleFn: (String) -> String) {
            if (raw.isBlank()) {
                out += "  " + InteractiveTheme.muted(S.studioDryRunEmpty)
                return
            }
            for (rawLine in raw.replace("\r\n", "\n").split('\n')) {
                if (rawLine.isEmpty()) {
                    out += ""
                    continue
                }
                var cursor = 0
                while (cursor < rawLine.length) {
                    var end = cursor
                    var cols = 0
                    while (end < rawLine.length) {
                        val ch = rawLine[end]
                        val count = if (ch.isHighSurrogate() && end + 1 < rawLine.length && rawLine[end + 1].isLowSurrogate()) 2 else 1
                        val cw = visibleWidth(rawLine.substring(end, end + count)).coerceAtLeast(1)
                        if (cols + cw > wrapW && end > cursor) break
                        cols += cw
                        end += count
                    }
                    out += "  " + styleFn(rawLine.substring(cursor, end))
                    cursor = end
                }
            }
        }

        val accessBadge = if (preview.effectiveReadOnly) {
            InteractiveTheme.toolBadge("RO")
        } else {
            InteractiveTheme.success("RW")
        }
        val modeLabel = if (preview.isCliBackend) S.studioDryRunModeCli else S.studioDryRunModeApi
        val permLabel = preview.effectiveCliPermission?.let(LoopRoleStore::cliPermissionWireName) ?: S.defaultTag
        val toolsLabel = when {
            preview.effectiveNoTools -> "noTools"
            preview.effectiveToolNames != null -> preview.effectiveToolNames.joinToString(", ")
            else -> S.studioRoleAllTools
        }
        val mcpLabel = if (preview.effectiveEnableMcp) "ON" else "OFF"

        out += truncateToWidth(
            InteractiveTheme.accentBold("@${preview.roleId}") +
                InteractiveTheme.muted(" · ${preview.stepId} · $accessBadge · ${preview.resolvedModelLabel} ($modeLabel)"),
            width,
        )
        out += truncateToWidth(
            InteractiveTheme.secondary(S.studioDryRunRuntimeLine(toolsLabel, permLabel, mcpLabel, preview.sessionPolicyLabel)),
            width,
        )
        out += truncateToWidth(
            InteractiveTheme.muted(
                S.studioDryRunMetricsLine(
                    sysChars = preview.systemPromptChars,
                    userChars = preview.userPromptChars,
                    estTokens = preview.estimatedTotalTokens,
                ),
            ),
            width,
        )
        if (preview.duplicatedSystemInStep) {
            out += truncateToWidth(InteractiveTheme.warning(S.studioDryRunDuplicateWarn), width)
        }
        if (preview.runtimePlaceholdersNote.isNotBlank()) {
            out += truncateToWidth(InteractiveTheme.muted(S.studioDryRunPlaceholders(preview.runtimePlaceholdersNote)), width)
        }

        out += InteractiveTheme.borderSubtle("─".repeat(width))
        out += AnsiColors.bold(InteractiveTheme.accent(S.studioDryRunSystemHeading(preview.systemPromptChars)))
        appendWrappedBlock(preview.systemPrompt, InteractiveTheme::primary)

        out += ""
        out += InteractiveTheme.borderSubtle("─".repeat(width))
        out += AnsiColors.bold(InteractiveTheme.accent(S.studioDryRunUserHeading(preview.userPromptChars)))
        appendWrappedBlock(preview.assembledUserPrompt, InteractiveTheme::secondary)

        cachedWidth = width
        cachedBodyLines = out
        return out
    }

    override fun render(width: Int): List<String> {
        val safeW = width.coerceAtLeast(36)
        val body = buildBodyLines(safeW)
        val visibleRows = (viewportHeightProvider() - 6).coerceIn(6, 32)
        val maxScroll = (body.size - visibleRows).coerceAtLeast(0)
        scrollOffset = scrollOffset.coerceIn(0, maxScroll)

        val out = ArrayList<String>(visibleRows + 3)
        val slice = body.subList(scrollOffset, minOf(body.size, scrollOffset + visibleRows))
        out.addAll(slice)
        while (out.size < visibleRows) out += ""

        out += InteractiveTheme.borderSubtle("─".repeat(safeW))
        val posTag = if (maxScroll > 0) " (${scrollOffset + 1}-${minOf(body.size, scrollOffset + visibleRows)}/${body.size})" else ""
        out += InteractiveTheme.muted(truncateToWidth(S.studioDryRunFooter(posTag), safeW))
        return out
    }
}
