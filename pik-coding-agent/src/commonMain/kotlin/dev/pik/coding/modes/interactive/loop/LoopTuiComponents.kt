package dev.pik.coding.modes.interactive.loop

import dev.pik.coding.i18n.S
import dev.pik.coding.loop.LoopRunSnapshot
import dev.pik.coding.loop.LoopRunStatus
import dev.pik.coding.loop.LoopSessionDebugFormatter
import dev.pik.coding.loop.LoopStepSessionDebugSnapshot
import dev.pik.coding.loop.StepExecutionRecord
import dev.pik.coding.loop.TrackRunStatus
import dev.pik.coding.modes.interactive.InteractiveTheme
import dev.pik.coding.modes.interactive.uiRenderVersion
import dev.pik.tui.core.Component
import dev.pik.tui.util.AnsiColors
import dev.pik.tui.util.truncateToWidth

public data class TrackToolEntry(
    val toolCallId: String,
    val toolName: String,
    val running: Boolean,
    val isError: Boolean = false,
)

public data class TrackCompletedStepView(
    val record: StepExecutionRecord,
    val tools: List<TrackToolEntry>,
    val textTail: String,
    val debugSnapshot: LoopStepSessionDebugSnapshot? = null,
)

public data class TrackViewSnapshot(
    val trackId: String,
    val activeStepId: String? = null,
    val activeRoleId: String? = null,
    val activeIteration: Int = 0,
    val activeDebugSnapshot: LoopStepSessionDebugSnapshot? = null,
    val liveText: String = "",
    val liveThinking: String = "",
    val liveTools: List<TrackToolEntry> = emptyList(),
    val expandedSteps: List<TrackCompletedStepView> = emptyList(),
    val foldedSteps: List<StepExecutionRecord> = emptyList(),
    val droppedFoldedCount: Int = 0,
    val version: Long = 0L,
)

/**
 * Single-line multi-lane tab bar displayed directly beneath the header while Loop Mode is active.
 * Renders zero lines when no loop is active so normal single-session layout has zero overhead.
 */
public class LoopLaneBarComponent(
    private val snapshotProvider: () -> LoopRunSnapshot?,
    private val focusedTrackProvider: () -> String?, // null = Overview (0)
    private val debugEnabledProvider: () -> Boolean = { false },
) : Component {
    private var cachedSnap: LoopRunSnapshot? = null
    private var cachedFocus: String? = null
    private var cachedDebugEnabled: Boolean = false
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
        val debugEnabled = debugEnabledProvider()
        val themeVer = uiRenderVersion()
        val cached = cachedLines
        if (cached != null &&
            cachedSnap === snap &&
            cachedFocus == focus &&
            cachedDebugEnabled == debugEnabled &&
            cachedWidth == width &&
            cachedThemeVer == themeVer
        ) {
            return cached
        }

        val statusBadge = when (snap.status) {
            LoopRunStatus.RUNNING -> InteractiveTheme.success(S.loopStatusRunning)
            LoopRunStatus.PAUSED, LoopRunStatus.PAUSED_CONFLICT -> InteractiveTheme.warning(S.loopStatusPaused)
            LoopRunStatus.COMPLETED -> InteractiveTheme.accent(S.loopStatusDone)
            LoopRunStatus.FAILED -> InteractiveTheme.error(S.loopStatusFail)
            else -> InteractiveTheme.muted("· ${snap.status.name}")
        } + if (debugEnabled) " " + InteractiveTheme.warning("[DBG]") else ""

        val tabs = buildList {
            val ovLabel = S.loopOverviewTab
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

        val meta = InteractiveTheme.muted("  ·  ${S.loopStepsCount(snap.totalSteps)}  ·  Alt+0..9 · Alt+P")
        val line = truncateToWidth("  $statusBadge  $tabs$meta", width.coerceAtLeast(10))
        val out = listOf(InteractiveTheme.fillCanvas(line, width))

        cachedSnap = snap
        cachedFocus = focus
        cachedDebugEnabled = debugEnabled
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
        val cached = cachedLines
        if (cached != null && cachedWidth == width) return cached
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
        val cached = cachedLines
        if (cached != null && cachedWidth == width) return cached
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
    private val debugEnabledProvider: () -> Boolean = { false },
    private val recentDebugSnapshotsProvider: () -> List<LoopStepSessionDebugSnapshot> = { emptyList() },
) : Component {
    private var cachedSnap: LoopRunSnapshot? = null
    private var cachedDebugEnabled: Boolean = false
    private var cachedDebugSnapshotsRef: List<LoopStepSessionDebugSnapshot>? = null
    private var cachedWidth: Int = -1
    private var cachedThemeVer: Long = -1L
    private var cachedLines: List<String>? = null

    override fun invalidate() {
        cachedWidth = -1
        cachedLines = null
    }

    override fun render(width: Int): List<String> {
        val snap = snapshotProvider() ?: return emptyList()
        val debugEnabled = debugEnabledProvider()
        val debugSnapshots = recentDebugSnapshotsProvider()
        val themeVer = uiRenderVersion()
        val cached = cachedLines
        if (cached != null &&
            cachedSnap === snap &&
            cachedDebugEnabled == debugEnabled &&
            cachedDebugSnapshotsRef === debugSnapshots &&
            cachedWidth == width &&
            cachedThemeVer == themeVer
        ) {
            return cached
        }

        val lines = mutableListOf<String>()
        fun addRow(text: String) {
            lines += InteractiveTheme.fillCanvas(truncateToWidth("  $text", width), width)
        }

        addRow(AnsiColors.bold(InteractiveTheme.primary(S.loopOverviewHeading(snap.planName, snap.runId))))
        addRow(InteractiveTheme.secondary(S.loopOverviewGoal(snap.goal.take(120))))
        addRow(
            InteractiveTheme.muted(
                S.loopOverviewMeta(snap.status.name, snap.totalSteps, snap.totalTokens, snap.statusReason),
            ),
        )
        addRow("")

        if (snap.tracks.isNotEmpty()) {
            addRow(AnsiColors.bold(InteractiveTheme.accent(S.loopOverviewTracks)))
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
            addRow(AnsiColors.bold(InteractiveTheme.accent(S.loopOverviewBlackboard(snap.blackboard.size))))
            for (bb in snap.blackboard.values.take(6)) {
                addRow("- ${bb.key} (v${bb.version}): ${bb.value.replace('\n', ' ').take(90)}")
            }
            addRow("")
        }

        if (snap.recentSteps.isNotEmpty()) {
            addRow(AnsiColors.bold(InteractiveTheme.accent(S.loopOverviewTimeline(snap.recentSteps.size))))
            for (rec in snap.recentSteps.takeLast(12)) {
                val sum = rec.summary.replace('\n', ' ').trim().take(72)
                addRow("• [${rec.trackId}] ${rec.roleId}/${rec.stepId}#${rec.iteration} -> ${rec.verdict} :: $sum")
            }
        }

        if (debugEnabled || debugSnapshots.isNotEmpty()) {
            addRow("")
            val stateLabel = if (debugEnabled) S.on.uppercase() else S.off.uppercase()
            addRow(AnsiColors.bold(InteractiveTheme.warning(S.loopOverviewDebugHeader(stateLabel, debugSnapshots.size))))
            if (debugSnapshots.isEmpty()) {
                addRow(InteractiveTheme.muted(S.loopOverviewWaitingDebug))
            } else {
                for (dbg in debugSnapshots.takeLast(3)) {
                    addRow(InteractiveTheme.secondary("• ${LoopSessionDebugFormatter.formatOneLineSummary(dbg)}"))
                }
                val latestDump = debugSnapshots.last().let { it.readableDumpFile ?: it.dumpFile }
                if (!latestDump.isNullOrBlank()) {
                    addRow(InteractiveTheme.muted(S.loopOverviewLatestDump(latestDump)))
                }
            }
        }

        cachedSnap = snap
        cachedDebugEnabled = debugEnabled
        cachedDebugSnapshotsRef = debugSnapshots
        cachedWidth = width
        cachedThemeVer = themeVer
        cachedLines = lines
        return lines
    }
}

/**
 * Live per-track viewport rendered when the user focuses a specific track (`Alt+1..9` / `/loop focus`),
 * displaying folded older cards, the active sliding window of recent steps (K=3), and live streaming
 * text/tool activity from [dev.pik.coding.loop.LoopEvent.StepSessionEvent].
 */
public class LoopTrackViewportComponent(
    private val snapshotProvider: () -> LoopRunSnapshot?,
    private val focusedTrackProvider: () -> String?,
    private val trackViewProvider: (trackId: String) -> TrackViewSnapshot?,
) : Component {
    private var cachedSnap: LoopRunSnapshot? = null
    private var cachedTrackId: String? = null
    private var cachedViewVer: Long = -1L
    private var cachedWidth: Int = -1
    private var cachedThemeVer: Long = -1L
    private var cachedLines: List<String>? = null

    override fun invalidate() {
        cachedWidth = -1
        cachedLines = null
    }

    override fun render(width: Int): List<String> {
        val snap = snapshotProvider() ?: return emptyList()
        val trackId = focusedTrackProvider() ?: return emptyList()
        val view = trackViewProvider(trackId)
        val viewVer = view?.version ?: -1L
        val themeVer = uiRenderVersion()
        val cached = cachedLines
        if (cached != null &&
            cachedSnap === snap &&
            cachedTrackId == trackId &&
            cachedViewVer == viewVer &&
            cachedWidth == width &&
            cachedThemeVer == themeVer
        ) {
            return cached
        }

        val trackSnap = snap.tracks[trackId]
        val lines = mutableListOf<String>()
        val safeW = width.coerceAtLeast(16)
        fun addRow(text: String) {
            lines += InteractiveTheme.fillCanvas(truncateToWidth("  $text", safeW), width)
        }

        val label = trackSnap?.label ?: trackId
        val statusTag = trackSnap?.status?.name ?: "IDLE"
        val wtTag = trackSnap?.worktreeBranch?.let { " · wt:$it" }.orEmpty()
        addRow(
            AnsiColors.bold(InteractiveTheme.primary("Track [$label] ($trackId)")) +
                InteractiveTheme.muted("  ·  $statusTag  ·  iter=#${trackSnap?.iteration ?: 0}  ·  steps=${trackSnap?.completedSteps ?: 0}$wtTag"),
        )
        trackSnap?.statusMessage?.takeIf { it.isNotBlank() }?.let { msg ->
            addRow(InteractiveTheme.secondary("Status: $msg"))
        }
        addRow("")

        if (view != null) {
            if (view.droppedFoldedCount > 0) {
                addRow(InteractiveTheme.muted("... +${view.droppedFoldedCount} earlier step(s) archived in ledger.jsonl"))
            }
            for (rec in view.foldedSteps) {
                val icon = when {
                    rec.failed -> InteractiveTheme.error("✗")
                    rec.verifierPassed == false -> InteractiveTheme.warning("!")
                    rec.verdict.equals("DONE", true) || rec.verdict.equals("APPROVED", true) -> InteractiveTheme.success("✓")
                    else -> InteractiveTheme.accent("•")
                }
                val sum = rec.summary.replace('\n', ' ').trim().take(80)
                addRow("$icon ${InteractiveTheme.secondary("${rec.roleId}/${rec.stepId}#${rec.iteration}")} ${InteractiveTheme.primary(rec.verdict)} ${InteractiveTheme.muted("(+${rec.deltaTokens} tok) :: $sum")}")
            }
            if (view.foldedSteps.isNotEmpty() || view.droppedFoldedCount > 0) {
                addRow("")
            }
            for (exp in view.expandedSteps) {
                val rec = exp.record
                addRow(InteractiveTheme.accent("─ [${rec.trackId} · ${rec.roleId} · ${rec.stepId} #${rec.iteration} -> ${rec.verdict}]"))
                exp.debugSnapshot?.let { dbg ->
                    for (dbgLine in LoopSessionDebugFormatter.formatCompactLines(dbg)) {
                        addRow(InteractiveTheme.muted("  $dbgLine"))
                    }
                }
                if (exp.tools.isNotEmpty()) {
                    val toolSummary = exp.tools.takeLast(8).joinToString("  ") { t ->
                        val mark = if (t.isError) "✗" else "✓"
                        "$mark${t.toolName}"
                    }
                    addRow(InteractiveTheme.muted("  tools: $toolSummary"))
                }
                val body = exp.textTail.ifBlank { rec.summary }
                for (rawLine in body.lineSequence().take(6)) {
                    val trimmed = rawLine.trimEnd()
                    if (trimmed.isNotEmpty()) {
                        addRow(InteractiveTheme.secondary("  $trimmed"))
                    }
                }
            }
            if (view.activeStepId != null) {
                if (view.expandedSteps.isNotEmpty()) addRow("")
                addRow(
                    AnsiColors.bold(
                        InteractiveTheme.success(
                            "● LIVE [${view.trackId} · ${view.activeRoleId.orEmpty()} · ${view.activeStepId} #${view.activeIteration}]",
                        ),
                    ),
                )
                view.activeDebugSnapshot?.let { dbg ->
                    val dbgLines = LoopSessionDebugFormatter.formatCompactLines(dbg)
                    dbgLines.forEachIndexed { idx, dbgLine ->
                        val styled = if (idx == 0) InteractiveTheme.warning("  $dbgLine") else InteractiveTheme.muted("  $dbgLine")
                        addRow(styled)
                    }
                }
                if (view.liveTools.isNotEmpty()) {
                    val toolLine = view.liveTools.takeLast(8).joinToString("  ") { t ->
                        val badge = when {
                            t.running -> InteractiveTheme.accent("●${t.toolName}")
                            t.isError -> InteractiveTheme.error("✗${t.toolName}")
                            else -> InteractiveTheme.success("✓${t.toolName}")
                        }
                        badge
                    }
                    addRow("  tools: $toolLine")
                }
                if (view.liveThinking.isNotBlank() && view.liveText.isBlank()) {
                    for (tl in extractLastLinesFast(view.liveThinking, 3)) {
                        addRow(InteractiveTheme.muted("  [thinking] ${tl.trimEnd()}"))
                    }
                }
                if (view.liveText.isNotBlank()) {
                    for (tl in extractLastLinesFast(view.liveText, 14)) {
                        addRow("  ${tl.trimEnd()}")
                    }
                } else if (view.liveTools.isEmpty() && view.liveThinking.isBlank()) {
                    addRow(InteractiveTheme.muted(S.loopTrackWaitingOutput))
                }
            }
        } else {
            addRow(InteractiveTheme.muted(S.loopTrackNoSteps(trackId)))
        }

        cachedSnap = snap
        cachedTrackId = trackId
        cachedViewVer = viewVer
        cachedWidth = width
        cachedThemeVer = themeVer
        cachedLines = lines
        return lines
    }
}

private fun extractLastLinesFast(text: String, maxLines: Int): List<String> {
    if (text.isEmpty() || maxLines <= 0) return emptyList()
    var end = text.length
    var count = 0
    var pos = end - 1
    var start = 0
    while (pos >= 0) {
        val nl = text.lastIndexOf('\n', pos)
        count++
        if (nl < 0) {
            start = 0
            break
        }
        if (count >= maxLines) {
            start = nl + 1
            break
        }
        pos = nl - 1
        if (pos < 0) {
            start = 0
            break
        }
    }
    val out = ArrayList<String>(maxLines)
    var cur = start
    while (cur <= end) {
        val nl = text.indexOf('\n', cur)
        val lineEnd = if (nl < 0 || nl >= end) end else nl
        val trimEnd = if (lineEnd > cur && text[lineEnd - 1] == '\r') lineEnd - 1 else lineEnd
        out.add(text.substring(cur, trimEnd))
        if (nl < 0 || nl >= end) break
        cur = nl + 1
    }
    return out
}

/**
 * Reactive Loop Mode main viewport switching seamlessly between live `0: Overview` and
 * per-track streaming [LoopTrackViewportComponent]. Renders zero lines when no loop is active.
 */
public class LoopActiveViewportComponent(
    private val snapshotProvider: () -> LoopRunSnapshot?,
    private val focusedTrackProvider: () -> String?,
    private val overviewComponent: LoopOverviewComponent,
    private val trackViewportComponent: LoopTrackViewportComponent,
) : Component {
    override fun invalidate() {
        overviewComponent.invalidate()
        trackViewportComponent.invalidate()
    }

    override fun render(width: Int): List<String> {
        if (snapshotProvider() == null) return emptyList()
        return if (focusedTrackProvider() == null) {
            overviewComponent.render(width)
        } else {
            trackViewportComponent.render(width)
        }
    }
}
