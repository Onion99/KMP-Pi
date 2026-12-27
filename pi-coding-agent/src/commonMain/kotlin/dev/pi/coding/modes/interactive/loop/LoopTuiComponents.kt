package dev.pi.coding.modes.interactive.loop

import dev.pi.coding.loop.LoopRunSnapshot
import dev.pi.coding.loop.LoopRunStatus
import dev.pi.coding.loop.StepExecutionRecord
import dev.pi.coding.loop.TrackRunStatus
import dev.pi.coding.modes.interactive.InteractiveTheme
import dev.pi.tui.core.Component
import dev.pi.tui.util.AnsiColors
import dev.pi.tui.util.truncateToWidth

/**
 * Single-line multi-lane tab bar displayed directly beneath the header while Loop Mode is active.
 * Renders zero lines when no loop is active so normal single-session layout has zero overhead.
 */
public class LoopLaneBarComponent(
    private val snapshotProvider: () -> LoopRunSnapshot?,
    private val focusedTrackProvider: () -> String?, // null = Overview (0)
) : Component {
    private var cachedSnap: LoopRunSnapshot? = null
    private var cachedFocus: String? = null
    private var cachedWidth: Int = -1
    private var cachedThemeVer: Long = -1L
    private var cachedLines: List<String>? = null

    override fun invalidate() {
        cachedWidth = -1
        cachedLines = null
    }

    override fun render(width: Int): List<String> {
        val snap = snapshotProvider() ?: return emptyList()
        val focus = focusedTrackProvider()
        val themeVer = InteractiveTheme.version
        if (cachedLines != null && cachedSnap === snap && cachedFocus == focus && cachedWidth == width && cachedThemeVer == themeVer) {
            return cachedLines!!
        }

        val statusBadge = when (snap.status) {
            LoopRunStatus.RUNNING -> InteractiveTheme.success("● LOOP")
            LoopRunStatus.PAUSED, LoopRunStatus.PAUSED_CONFLICT -> InteractiveTheme.warning("‖ PAUSED")
            LoopRunStatus.COMPLETED -> InteractiveTheme.accent("✓ DONE")
            LoopRunStatus.FAILED -> InteractiveTheme.error("✗ FAIL")
            else -> InteractiveTheme.muted("· ${snap.status.name}")
        }

        val tabs = buildList {
            val ovLabel = "0:Overview"
            add(if (focus == null) AnsiColors.bold(InteractiveTheme.accent("[$ovLabel]")) else InteractiveTheme.muted(ovLabel))
            snap.tracks.values.forEachIndexed { idx, tr ->
                val icon = when (tr.status) {
                    TrackRunStatus.RUNNING -> "●"
                    TrackRunStatus.WAITING -> "◌"
                    TrackRunStatus.PAUSED -> "‖"
                    TrackRunStatus.COMPLETED -> "✓"
                    TrackRunStatus.FAILED -> "✗"
                    else -> "·"
                }
                val tag = "${idx + 1}:${tr.label} $icon#${tr.iteration}"
                add(
                    if (focus == tr.trackId) {
                        AnsiColors.bold(InteractiveTheme.primary("[$tag]"))
                    } else {
                        InteractiveTheme.secondary(tag)
                    },
                )
            }
        }.joinToString("  ")

        val meta = InteractiveTheme.muted("  ·  ${snap.totalSteps} steps  ·  Alt+0..9 · Alt+P")
        val line = truncateToWidth("  $statusBadge  $tabs$meta", width.coerceAtLeast(10))
        val out = listOf(InteractiveTheme.fillCanvas(line, width))

        cachedSnap = snap
        cachedFocus = focus
        cachedWidth = width
        cachedThemeVer = themeVer
        cachedLines = out
        return out
    }
}

/**
 * Compact horizontal divider marking a fresh-session boundary inside a loop track transcript.
 */
public class LoopStepDividerComponent(
    private val trackId: String,
    private val roleId: String,
    private val stepId: String,
    private val iteration: Int,
    private var verdict: String? = null,
) : Component {
    private var collapsed: Boolean = false
    private var cachedWidth: Int = -1
    private var cachedLines: List<String>? = null

    public fun setVerdict(v: String) {
        if (verdict != v) {
            verdict = v
            cachedLines = null
        }
    }

    public fun collapse() {
        if (!collapsed) {
            collapsed = true
            cachedLines = null
        }
    }

    override fun invalidate() {
        cachedWidth = -1
        cachedLines = null
    }

    override fun render(width: Int): List<String> {
        if (collapsed) return emptyList()
        if (cachedLines != null && cachedWidth == width) return cachedLines!!
        val badge = verdict?.let { " -> $it" }.orEmpty()
        val label = "─ Loop [$trackId · $roleId · $stepId #$iteration$badge] "
        val pad = (width - label.length - 2).coerceAtLeast(2)
        val raw = "  " + InteractiveTheme.accent(label) + InteractiveTheme.borderSubtle("─".repeat(pad))
        val out = listOf(InteractiveTheme.fillCanvas(truncateToWidth(raw, width), width))
        cachedWidth = width
        cachedLines = out
        return out
    }
}

/**
 * Compact folded card replacing older loop iterations beyond the active sliding window (K=3)
 * to prevent memory/rendering growth during long-running autonomous loops.
 */
public class LoopStepSummaryCardComponent(
    private val record: StepExecutionRecord,
) : Component {
    private var cachedWidth: Int = -1
    private var cachedLines: List<String>? = null

    override fun invalidate() {
        cachedWidth = -1
        cachedLines = null
    }

    override fun render(width: Int): List<String> {
        if (cachedLines != null && cachedWidth == width) return cachedLines!!
        val statusIcon = when {
            record.failed -> InteractiveTheme.error("✗")
            record.verifierPassed == false -> InteractiveTheme.warning("!")
            record.verdict.equals("DONE", true) || record.verdict.equals("APPROVED", true) -> InteractiveTheme.success("✓")
            else -> InteractiveTheme.accent("•")
        }
        val summary = record.summary.replace('\n', ' ').trim().take(90)
        val line = "  $statusIcon ${InteractiveTheme.secondary("${record.trackId}/${record.roleId}#${record.iteration}")} " +
            "${InteractiveTheme.primary(record.verdict)} " +
            InteractiveTheme.muted("(+${record.deltaTokens} tok) :: $summary")
        val out = listOf(InteractiveTheme.fillCanvas(truncateToWidth(line, width), width))
        cachedWidth = width
        cachedLines = out
        return out
    }
}

/**
 * Global cross-lane Overview timeline rendered when the user selects `0: Overview` (`Alt+0`).
 */
public class LoopOverviewComponent(
    private val snapshotProvider: () -> LoopRunSnapshot?,
) : Component {
    private var cachedSnap: LoopRunSnapshot? = null
    private var cachedWidth: Int = -1
    private var cachedThemeVer: Long = -1L
    private var cachedLines: List<String>? = null

    override fun invalidate() {
        cachedWidth = -1
        cachedLines = null
    }

    override fun render(width: Int): List<String> {
        val snap = snapshotProvider() ?: return emptyList()
        val themeVer = InteractiveTheme.version
        if (cachedLines != null && cachedSnap === snap && cachedWidth == width && cachedThemeVer == themeVer) {
            return cachedLines!!
        }

        val lines = mutableListOf<String>()
        fun addRow(text: String) {
            lines += InteractiveTheme.fillCanvas(truncateToWidth("  $text", width), width)
        }

        addRow(AnsiColors.bold(InteractiveTheme.primary("Loop Overview — ${snap.planName} (${snap.runId})")))
        addRow(InteractiveTheme.secondary("Goal: ${snap.goal.take(120)}"))
        addRow(
            InteractiveTheme.muted(
                "Status: ${snap.status} | Steps: ${snap.totalSteps} | Tokens: ${snap.totalTokens}" +
                    (snap.statusReason?.let { " | $it" }.orEmpty()),
            ),
        )
        addRow("")

        if (snap.tracks.isNotEmpty()) {
            addRow(AnsiColors.bold(InteractiveTheme.accent("Tracks")))
            snap.tracks.values.forEachIndexed { idx, tr ->
                val wt = tr.worktreeBranch?.let { " [wt:$it]" }.orEmpty()
                val summary = tr.lastSummary?.take(70)?.let { " :: $it" }.orEmpty()
                addRow(
                    "${idx + 1}. ${InteractiveTheme.primary(tr.label)} " +
                        "[${tr.status}] iter=#${tr.iteration} steps=${tr.completedSteps} " +
                        "verdict=${tr.lastVerdict ?: "-"}$wt$summary",
                )
            }
            addRow("")
        }

        if (snap.blackboard.isNotEmpty()) {
            addRow(AnsiColors.bold(InteractiveTheme.accent("Blackboard (${snap.blackboard.size})")))
            for (bb in snap.blackboard.values.take(6)) {
                addRow("- ${bb.key} (v${bb.version}): ${bb.value.replace('\n', ' ').take(90)}")
            }
            addRow("")
        }

        if (snap.recentSteps.isNotEmpty()) {
            addRow(AnsiColors.bold(InteractiveTheme.accent("Recent Timeline (${snap.recentSteps.size})")))
            for (rec in snap.recentSteps.takeLast(12)) {
                val sum = rec.summary.replace('\n', ' ').trim().take(72)
                addRow("• [${rec.trackId}] ${rec.roleId}/${rec.stepId}#${rec.iteration} -> ${rec.verdict} :: $sum")
            }
        }

        cachedSnap = snap
        cachedWidth = width
        cachedThemeVer = themeVer
        cachedLines = lines
        return lines
    }
}
