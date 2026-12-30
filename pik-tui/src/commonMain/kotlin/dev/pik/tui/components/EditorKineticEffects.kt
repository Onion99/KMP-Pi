package dev.pik.tui.components

import dev.pik.tui.util.AnsiColors
import dev.pik.tui.util.RgbColor
import dev.pik.tui.util.ansiCodeLength
import dev.pik.tui.util.graphemeWidth
import dev.pik.tui.util.nextGraphemeEnd
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.sin
import kotlin.time.TimeSource

/**
 * Tactile/kinetic visual feedback intensity for [Editor] input.
 * - [OFF]: completely static rendering (zero kinetic state, zero background ticker, zero extra ANSI).
 * - [SUBTLE]: crisp spring cursor + light character wake + compact sparks.
 * - [FULL]: Direction A Inline Ballistic Rail (4-phase jumping cursor + muzzle jet + inline bouncing
 *   bullets + chamber-slam character wake + 3-row firework backspace bursts).
 */
public enum class EditorInputFeedbackMode {
    OFF,
    SUBTLE,
    FULL,
}

/**
 * Theme-aware RGB palette for [Editor] kinetic bullet/firework feedback.
 * Degrades cleanly across TrueColor, 256-color, 16-color, and `NO_COLOR` via TUI's SGR adapter.
 */
public data class EditorKineticPalette(
    val hot: RgbColor,
    val peak: RgbColor,
    val accent: RgbColor,
    val combo: RgbColor,
    val casing: RgbColor,
    val casingCool: RgbColor,
    val fireworkCore: RgbColor,
    val fireworkGold: RgbColor,
    val fireworkPeony1: RgbColor,
    val fireworkPeony2: RgbColor,
    val fireworkPeony3: RgbColor,
    val fireworkEmber: RgbColor,
    val primaryText: RgbColor,
    val mutedText: RgbColor,
    val surfaceBg: RgbColor?,
    val pillHighlightBg: RgbColor?,
    val pillComboBg: RgbColor?,
) {
    public companion object {
        public val DARK: EditorKineticPalette = EditorKineticPalette(
            hot = RgbColor(244, 251, 255),
            peak = RgbColor(121, 216, 255),
            accent = RgbColor(88, 166, 255),
            combo = RgbColor(188, 140, 255),
            casing = RgbColor(255, 224, 130),
            casingCool = RgbColor(138, 102, 46),
            fireworkCore = RgbColor(255, 252, 232),
            fireworkGold = RgbColor(255, 214, 102),
            fireworkPeony1 = RgbColor(255, 110, 128),
            fireworkPeony2 = RgbColor(188, 140, 255),
            fireworkPeony3 = RgbColor(121, 192, 255),
            fireworkEmber = RgbColor(102, 74, 96),
            primaryText = RgbColor(230, 237, 243),
            mutedText = RgbColor(132, 141, 154),
            surfaceBg = RgbColor(24, 30, 41),
            pillHighlightBg = RgbColor(40, 74, 120),
            pillComboBg = RgbColor(56, 98, 154),
        )

        public val LIGHT: EditorKineticPalette = EditorKineticPalette(
            hot = RgbColor(9, 72, 178),
            peak = RgbColor(9, 105, 218),
            accent = RgbColor(26, 127, 196),
            combo = RgbColor(130, 80, 223),
            casing = RgbColor(154, 103, 0),
            casingCool = RgbColor(180, 145, 78),
            fireworkCore = RgbColor(180, 83, 9),
            fireworkGold = RgbColor(194, 120, 3),
            fireworkPeony1 = RgbColor(207, 34, 46),
            fireworkPeony2 = RgbColor(130, 80, 223),
            fireworkPeony3 = RgbColor(9, 105, 218),
            fireworkEmber = RgbColor(140, 125, 145),
            primaryText = RgbColor(31, 35, 40),
            mutedText = RgbColor(87, 96, 106),
            surfaceBg = RgbColor(238, 242, 247),
            pillHighlightBg = RgbColor(206, 228, 252),
            pillComboBg = RgbColor(186, 216, 250),
        )

        public val MINIMAL: EditorKineticPalette = EditorKineticPalette(
            hot = RgbColor(255, 255, 255),
            peak = RgbColor(225, 225, 225),
            accent = RgbColor(196, 196, 196),
            combo = RgbColor(240, 240, 240),
            casing = RgbColor(215, 195, 145),
            casingCool = RgbColor(128, 128, 128),
            fireworkCore = RgbColor(255, 255, 255),
            fireworkGold = RgbColor(235, 210, 140),
            fireworkPeony1 = RgbColor(220, 140, 140),
            fireworkPeony2 = RgbColor(205, 205, 205),
            fireworkPeony3 = RgbColor(180, 210, 225),
            fireworkEmber = RgbColor(110, 110, 110),
            primaryText = RgbColor(225, 225, 225),
            mutedText = RgbColor(135, 135, 135),
            surfaceBg = null,
            pillHighlightBg = null,
            pillComboBg = null,
        )
    }
}

internal enum class PromptKickKind {
    NONE,
    TYPE_SINGLE,
    TYPE_COMBO,
    DELETE,
    EMPTY_BUMP,
}

internal data class KineticCursorSnapshot(
    val blockGlyph: String?,
    val blockFg: RgbColor?,
    val blockBg: RgbColor?,
    val blockBold: Boolean,
    val midLineFg: RgbColor?,
    val midLineBold: Boolean,
    val muzzleJetGlyph: String?,
    val muzzleJetFg: RgbColor?,
    val muzzleJetBold: Boolean,
    val ceilingTapGlyph: String?,
    val ceilingTapFg: RgbColor?,
    val floorTickGlyph: String?,
    val floorTickFg: RgbColor?,
)

internal data class KineticCellOverlay(
    val col: Int,
    val glyph: String,
    val fg: RgbColor,
    val bold: Boolean,
)

internal data class KineticCharStyle(
    val fg: RgbColor,
    val bg: RgbColor?,
    val bold: Boolean,
)

/**
 * Zero-GC fixed-capacity inline ballistic & firework physics engine for Direction A ([Editor]).
 *
 * Operates in editor-local 3-row coordinates:
 * - Row 0 (`py in [0, 4)`): top border rail (`╭───╮`)
 * - Row 1 (`py in [4, 8)`): active cursor text line (particles strictly clamped to empty cells right of text/cursor!)
 * - Row 2 (`py in [8, 12)`): bottom border rail (`╰───╯`)
 *
 * Uses Unicode Braille 2x4 sub-pixel bitmasks (`px = col * 2`, `py = row * 4`) for silky elastic
 * bullet hops and radial firework sparks with gravity droop, cooling color ramps, and twinkle decay.
 */
internal class EditorKineticEngine(
    private val clockMs: () -> Long = defaultMonotonicMs(),
) {
    private enum class ImpulseKind { NONE, TYPE, DELETE, EMPTY_BUMP }
    private enum class ParticleKind { LINE_BULLET, TOP_CASING, FW_CORE, FW_SPARK }

    private class ParticleSlot {
        var alive: Boolean = false
        var kind: ParticleKind = ParticleKind.LINE_BULLET
        var x: Double = 0.0
        var y: Double = 0.0
        var prevX: Double = 0.0
        var prevY: Double = 0.0
        var vx: Double = 0.0
        var vy: Double = 0.0
        var gravity: Double = 0.0
        var drag: Double = 0.0
        var age: Double = 0.0
        var ttl: Double = 0.0
        var floorY: Double = -1.0
        var ceilY: Double = -1.0
        var restitution: Double = 0.62
        var bouncesLeft: Int = 0
        var paletteId: Int = 0
        var twinklePhase: Double = 0.0
    }

    private class CharFlashSlot {
        var alive: Boolean = false
        var lineIndex: Int = 0
        var charOffset: Int = 0
        var age: Double = 0.0
        var ttl: Double = 0.19
        var combo: Int = 0
    }

    private class BorderRippleSlot {
        var alive: Boolean = false
        var col: Int = 0
        var age: Double = 0.0
        var ttl: Double = 0.17
        var isFirework: Boolean = false
    }

    private val particles: Array<ParticleSlot> = Array(MAX_PARTICLES) { ParticleSlot() }
    private val charFlashes: Array<CharFlashSlot> = Array(MAX_CHAR_FLASHES) { CharFlashSlot() }
    private val ripples: Array<BorderRippleSlot> = Array(MAX_RIPPLES) { BorderRippleSlot() }
    private var nextEvictIdx: Int = 0
    private var nextFlashEvictIdx: Int = 0
    private var nextRippleEvictIdx: Int = 0
    private var activeParticleCount: Int = 0
    private var activeFlashCount: Int = 0
    private var activeRippleCount: Int = 0

    // Monotonic physics clock tracking
    private var hasLastStep: Boolean = false
    private var lastStepMs: Long = 0L
    private var simTimeSec: Double = 0.0

    // Typing cadence & cursor spring impulse
    private var lastTypeMs: Long = Long.MIN_VALUE
    private var combo: Int = 0
    private var impulseKind: ImpulseKind = ImpulseKind.NONE
    private var impulseAgeSec: Double = 9.0
    private var impulseCombo: Int = 0
    private var impulseCursorCol: Int = 0

    // Deterministic LCG RNG (reproducible in tests, zero allocation)
    private var rngState: UInt = 0x51A7C0DEu

    // Reusable per-render scratch buffers for sub-pixel Braille cell composition (zero per-frame Map churn)
    private val cellRow = IntArray(MAX_OVERLAY_CELLS)
    private val cellCol = IntArray(MAX_OVERLAY_CELLS)
    private val cellMask = IntArray(MAX_OVERLAY_CELLS)
    private val cellGlyph = arrayOfNulls<String>(MAX_OVERLAY_CELLS)
    private val cellPrio = IntArray(MAX_OVERLAY_CELLS)
    private val cellR = IntArray(MAX_OVERLAY_CELLS)
    private val cellG = IntArray(MAX_OVERLAY_CELLS)
    private val cellB = IntArray(MAX_OVERLAY_CELLS)
    private val cellBold = BooleanArray(MAX_OVERLAY_CELLS)
    private var cellCount: Int = 0

    fun nowMs(): Long = clockMs()

    fun isActive(): Boolean =
        activeParticleCount > 0 ||
            activeFlashCount > 0 ||
            activeRippleCount > 0 ||
            (impulseKind != ImpulseKind.NONE && impulseAgeSec < CURSOR_IMPULSE_TTL_SEC)

    fun activeParticles(): Int = activeParticleCount
    fun currentCombo(): Int = combo

    fun reset() {
        for (p in particles) p.alive = false
        for (f in charFlashes) f.alive = false
        for (r in ripples) r.alive = false
        activeParticleCount = 0
        activeFlashCount = 0
        activeRippleCount = 0
        impulseKind = ImpulseKind.NONE
        impulseAgeSec = 9.0
        impulseCombo = 0
        combo = 0
        hasLastStep = false
    }

    private fun nextFloat(): Double {
        rngState = rngState * 1664525u + 1013904223u
        return (rngState.toDouble()) / 4294967296.0
    }

    private fun syncClock(now: Long) {
        if (!hasLastStep) {
            hasLastStep = true
            lastStepMs = now
            return
        }
        val deltaMs = (now - lastStepMs).coerceAtLeast(0L)
        if (deltaMs > 0L) {
            advanceBySec((deltaMs / 1000.0).coerceAtMost(0.5))
            lastStepMs = now
        }
    }

    fun advanceTo(now: Long = clockMs()): Boolean {
        if (!isActive()) {
            hasLastStep = true
            lastStepMs = now
            return false
        }
        syncClock(now)
        return isActive()
    }

    private fun advanceBySec(totalDt: Double) {
        if (totalDt <= 0.0) return
        // Sub-step at <= 25ms so fast bouncing bullets never tunnel through floor/ceiling rails
        var rem = totalDt
        while (rem > 1e-6) {
            val dt = minOf(rem, 0.025)
            stepOnce(dt)
            rem -= dt
        }
    }

    private fun stepOnce(dt: Double) {
        simTimeSec += dt
        if (impulseKind != ImpulseKind.NONE) {
            impulseAgeSec += dt
            if (impulseAgeSec >= CURSOR_IMPULSE_TTL_SEC) {
                impulseKind = ImpulseKind.NONE
            }
        }

        if (activeFlashCount > 0) {
            var aliveF = 0
            for (f in charFlashes) {
                if (!f.alive) continue
                f.age += dt
                if (f.age >= f.ttl) {
                    f.alive = false
                } else {
                    aliveF++
                }
            }
            activeFlashCount = aliveF
        }

        if (activeRippleCount > 0) {
            var aliveR = 0
            for (r in ripples) {
                if (!r.alive) continue
                r.age += dt
                if (r.age >= r.ttl) {
                    r.alive = false
                } else {
                    aliveR++
                }
            }
            activeRippleCount = aliveR
        }

        if (activeParticleCount > 0) {
            var aliveP = 0
            for (p in particles) {
                if (!p.alive) continue
                p.age += dt
                if (p.age >= p.ttl) {
                    p.alive = false
                    continue
                }
                p.prevX = p.x
                p.prevY = p.y
                val damp = if (p.drag > 0.0) exp(-p.drag * dt) else 1.0
                p.vx *= damp
                p.vy = p.vy * damp + p.gravity * dt
                p.x += p.vx * dt
                p.y += p.vy * dt
                if (p.ceilY >= 0.0 && p.y < p.ceilY) {
                    p.y = p.ceilY
                    if (p.vy < 0.0) p.vy = -p.vy * 0.45
                }
                if (p.floorY >= 0.0 && p.y >= p.floorY && p.vy > 0.0) {
                    p.y = p.floorY
                    if (p.bouncesLeft > 0) {
                        p.vy = -p.vy * p.restitution
                        p.vx *= 0.85
                        p.bouncesLeft--
                        if (p.kind == ParticleKind.TOP_CASING) {
                            spawnRipple(floor(p.x * 0.5).toInt(), ttl = 0.10, isFirework = false)
                        }
                    } else {
                        p.vy = 0.0
                        p.vx *= 0.72
                    }
                }
                aliveP++
            }
            activeParticleCount = aliveP
        }
    }

    private fun allocParticle(): ParticleSlot {
        for (p in particles) {
            if (!p.alive) {
                p.alive = true
                activeParticleCount++
                return p
            }
        }
        val slot = particles[nextEvictIdx]
        nextEvictIdx = (nextEvictIdx + 1) % particles.size
        slot.alive = true
        return slot
    }

    private fun spawnFlash(lineIndex: Int, charOffset: Int, ttl: Double, combo: Int) {
        for (f in charFlashes) {
            if (!f.alive) {
                f.alive = true
                f.lineIndex = lineIndex
                f.charOffset = charOffset
                f.age = 0.0
                f.ttl = ttl
                f.combo = combo
                activeFlashCount++
                return
            }
        }
        val slot = charFlashes[nextFlashEvictIdx]
        nextFlashEvictIdx = (nextFlashEvictIdx + 1) % charFlashes.size
        slot.alive = true
        slot.lineIndex = lineIndex
        slot.charOffset = charOffset
        slot.age = 0.0
        slot.ttl = ttl
        slot.combo = combo
    }

    private fun spawnRipple(col: Int, ttl: Double, isFirework: Boolean) {
        for (r in ripples) {
            if (!r.alive) {
                r.alive = true
                r.col = col
                r.age = 0.0
                r.ttl = ttl
                r.isFirework = isFirework
                activeRippleCount++
                return
            }
        }
        val slot = ripples[nextRippleEvictIdx]
        nextRippleEvictIdx = (nextRippleEvictIdx + 1) % ripples.size
        slot.alive = true
        slot.col = col
        slot.age = 0.0
        slot.ttl = ttl
        slot.isFirework = isFirework
    }

    /**
     * Records a printable character strike at [strikeScreenCol] (cursor now sits at [cursorScreenCol]).
     */
    fun onTypeChar(
        mode: EditorInputFeedbackMode,
        lineIndex: Int,
        charOffset: Int,
        strikeScreenCol: Int,
        cursorScreenCol: Int,
        now: Long = clockMs(),
    ) {
        if (mode == EditorInputFeedbackMode.OFF) return
        syncClock(now)

        combo = if (lastTypeMs != Long.MIN_VALUE && (now - lastTypeMs) in 0L..220L) {
            (combo + 1).coerceAtMost(6)
        } else {
            0
        }
        lastTypeMs = now

        impulseKind = ImpulseKind.TYPE
        impulseAgeSec = 0.0
        impulseCombo = combo
        impulseCursorCol = cursorScreenCol

        val isFull = mode == EditorInputFeedbackMode.FULL
        spawnFlash(lineIndex, charOffset, ttl = if (isFull) 0.19 else 0.13, combo = combo)
        spawnRipple(cursorScreenCol, ttl = if (isFull) 0.17 else 0.12, isFirework = false)

        val boost = 1.0 + combo * 0.10

        // 1) Primary inline bouncing bullet launching straight ahead of the jumping cursor on row 1!
        val lx = (cursorScreenCol + 1.0) * 2.0 + 0.2
        val ly = 4.0 + 1.5
        allocParticle().apply {
            kind = ParticleKind.LINE_BULLET
            x = lx; y = ly; prevX = lx; prevY = ly
            vx = (if (isFull) 34.0 else 24.0) * boost
            vy = (if (isFull) -28.0 else -20.0) * boost
            gravity = 290.0
            drag = 1.1
            age = 0.0
            ttl = if (isFull) 0.23 else 0.16
            floorY = 7.85
            ceilY = 4.05
            restitution = 0.72
            bouncesLeft = if (isFull) 3 else 1
            paletteId = 0
            twinklePhase = 0.0
        }

        // 2) Secondary top-border ricochet spark riding along row 0 (FULL mode)
        if (isFull) {
            val bx = strikeScreenCol * 2.0 + 1.0
            val by = 3.0
            allocParticle().apply {
                kind = ParticleKind.TOP_CASING
                x = bx; y = by; prevX = bx; prevY = by
                vx = 20.0 * boost
                vy = -20.0
                gravity = 180.0
                drag = 1.1
                age = 0.0
                ttl = 0.18
                floorY = 3.55
                ceilY = 0.1
                restitution = 0.60
                bouncesLeft = 1
                paletteId = 0
                twinklePhase = 0.0
            }
        }
    }

    /**
     * Records deletion of [spanCols] display columns starting at [startScreenCol].
     * Spawns 1-node micro-firework for single Backspace/Delete, or multi-node barrage for word/line kill.
     */
    fun onDelete(
        mode: EditorInputFeedbackMode,
        startScreenCol: Int,
        spanCols: Int,
        now: Long = clockMs(),
    ) {
        if (mode == EditorInputFeedbackMode.OFF || spanCols <= 0) return
        syncClock(now)

        impulseKind = ImpulseKind.DELETE
        impulseAgeSec = 0.0
        impulseCombo = 0
        impulseCursorCol = startScreenCol

        val isFull = mode == EditorInputFeedbackMode.FULL
        val clampedSpan = spanCols.coerceAtMost(32)
        val nodeCount = when {
            clampedSpan <= 2 -> 1
            !isFull -> minOf(2, (clampedSpan + 3) / 4)
            clampedSpan <= 10 -> minOf(3, maxOf(2, (clampedSpan + 2) / 3))
            else -> 4
        }

        for (n in 0 until nodeCount) {
            val frac = if (nodeCount == 1) 0.0 else n.toDouble() / (nodeCount - 1).toDouble()
            val nodeCol = startScreenCol + (frac * (clampedSpan - 1).coerceAtLeast(0)).toInt()
            val intensity = when {
                !isFull -> 0.72
                nodeCount == 1 -> 1.0
                n == nodeCount / 2 -> 1.30
                else -> 0.90
            }
            spawnFireworkNode(nodeCol, intensity, isFull)
        }
    }

    private fun spawnFireworkNode(screenCol: Int, intensity: Double, isFull: Boolean) {
        spawnRipple(screenCol, ttl = if (isFull) 0.22 else 0.15, isFirework = true)
        val cx = screenCol * 2.0 + 1.0
        val cy = 4.0 + 2.0

        // Blazing ignition core right at the vacated cell
        allocParticle().apply {
            kind = ParticleKind.FW_CORE
            x = cx; y = cy; prevX = cx; prevY = cy
            vx = 0.0; vy = 0.0
            gravity = 0.0; drag = 0.0
            age = 0.0; ttl = 0.055
            floorY = -1.0; ceilY = -1.0
            bouncesLeft = 0
            paletteId = 0
            twinklePhase = 0.0
        }

        val baseSparks = if (isFull) 10 else 6
        val sparkCount = (baseSparks * intensity).toInt().coerceIn(5, 16)
        for (k in 0 until sparkCount) {
            val angle = (2.0 * PI * k / sparkCount) + (nextFloat() - 0.5) * 0.22
            val spd = (28.0 + nextFloat() * 14.0) * intensity
            allocParticle().apply {
                kind = ParticleKind.FW_SPARK
                x = cx; y = cy; prevX = cx; prevY = cy
                vx = cos(angle) * spd * 1.25
                vy = sin(angle) * spd * 0.85
                gravity = 42.0
                drag = 3.8
                age = 0.0
                ttl = (if (isFull) 0.25 else 0.19) + nextFloat() * 0.07
                floorY = -1.0; ceilY = -1.0
                bouncesLeft = 0
                paletteId = k % 3
                twinklePhase = nextFloat() * 6.28
            }
        }
    }

    /**
     * Records a no-op backspace at buffer start: spawns ZERO firework particles (hard invariant),
     * emitting only a brief muted edge nudge.
     */
    fun onEmptyBackspace(mode: EditorInputFeedbackMode, now: Long = clockMs()) {
        if (mode == EditorInputFeedbackMode.OFF) return
        syncClock(now)
        impulseKind = ImpulseKind.EMPTY_BUMP
        impulseAgeSec = 0.0
        impulseCombo = 0
    }

    /**
     * Records a bracketed paste: clears any active per-char sparks (zero bullet storm!) and
     * pulses a single calm border confirmation ripple.
     */
    fun onPaste(mode: EditorInputFeedbackMode, cursorScreenCol: Int, now: Long = clockMs()) {
        if (mode == EditorInputFeedbackMode.OFF) return
        reset()
        syncClock(now)
        spawnRipple(cursorScreenCol, ttl = 0.14, isFirework = false)
    }

    fun promptKickKind(): PromptKickKind {
        if (impulseKind == ImpulseKind.NONE || impulseAgeSec >= 0.08) return PromptKickKind.NONE
        return when (impulseKind) {
            ImpulseKind.TYPE -> if (impulseCombo >= 2) PromptKickKind.TYPE_COMBO else PromptKickKind.TYPE_SINGLE
            ImpulseKind.DELETE -> PromptKickKind.DELETE
            ImpulseKind.EMPTY_BUMP -> PromptKickKind.EMPTY_BUMP
            ImpulseKind.NONE -> PromptKickKind.NONE
        }
    }

    fun charFlashStyle(
        lineIndex: Int,
        charOffset: Int,
        palette: EditorKineticPalette,
    ): KineticCharStyle? {
        if (activeFlashCount <= 0) return null
        var bestU = 2.0
        var bestCombo = 0
        for (f in charFlashes) {
            if (!f.alive || f.lineIndex != lineIndex || f.charOffset != charOffset) continue
            val u = (f.age / f.ttl).coerceIn(0.0, 1.0)
            if (u < bestU) {
                bestU = u
                bestCombo = f.combo
            }
        }
        if (bestU > 1.0) return null
        val surf = palette.surfaceBg
        val pillHi = if (bestCombo >= 2) palette.pillComboBg ?: palette.pillHighlightBg else palette.pillHighlightBg
        return if (bestU < 0.28) {
            val t = bestU / 0.28
            val fg = lerpRgb(palette.hot, palette.peak, t)
            val bg = if (pillHi != null && surf != null) lerpRgb(pillHi, surf, t * 0.7) else pillHi
            KineticCharStyle(fg = fg, bg = bg, bold = true)
        } else {
            val t = (bestU - 0.28) / 0.72
            val fg = lerpRgb(palette.peak, palette.primaryText, t)
            val bg = if (pillHi != null && surf != null) {
                val midBg = lerpRgb(pillHi, surf, 0.7)
                lerpRgb(midBg, surf, t)
            } else {
                null
            }
            KineticCharStyle(fg = fg, bg = bg, bold = false)
        }
    }

    /**
     * Computes the 4-phase spring-jump cursor visual, muzzle jet, and top/bottom rail tracking ticks.
     */
    fun cursorSnapshot(
        mode: EditorInputFeedbackMode,
        palette: EditorKineticPalette,
    ): KineticCursorSnapshot? {
        if (mode == EditorInputFeedbackMode.OFF || impulseKind == ImpulseKind.NONE || impulseAgeSec >= CURSOR_IMPULSE_TTL_SEC) {
            return null
        }
        val age = impulseAgeSec
        val isFull = mode == EditorInputFeedbackMode.FULL
        return when (impulseKind) {
            ImpulseKind.EMPTY_BUMP -> {
                if (age >= 0.09) null
                else KineticCursorSnapshot(
                    blockGlyph = "▎",
                    blockFg = palette.mutedText,
                    blockBg = null,
                    blockBold = false,
                    midLineFg = palette.mutedText,
                    midLineBold = false,
                    muzzleJetGlyph = null,
                    muzzleJetFg = null,
                    muzzleJetBold = false,
                    ceilingTapGlyph = null,
                    ceilingTapFg = null,
                    floorTickGlyph = null,
                    floorTickFg = null,
                )
            }
            ImpulseKind.DELETE -> {
                when {
                    age < 0.055 -> KineticCursorSnapshot(
                        blockGlyph = if (age < 0.028) "✸" else "✦",
                        blockFg = palette.fireworkCore,
                        blockBg = null,
                        blockBold = true,
                        midLineFg = palette.fireworkGold,
                        midLineBold = true,
                        muzzleJetGlyph = null,
                        muzzleJetFg = null,
                        muzzleJetBold = false,
                        ceilingTapGlyph = "═",
                        ceilingTapFg = palette.fireworkGold,
                        floorTickGlyph = null,
                        floorTickFg = null,
                    )
                    age < 0.115 -> KineticCursorSnapshot(
                        blockGlyph = "▂",
                        blockFg = palette.fireworkGold,
                        blockBg = null,
                        blockBold = true,
                        midLineFg = palette.fireworkGold,
                        midLineBold = false,
                        muzzleJetGlyph = null,
                        muzzleJetFg = null,
                        muzzleJetBold = false,
                        ceilingTapGlyph = null,
                        ceilingTapFg = null,
                        floorTickGlyph = null,
                        floorTickFg = null,
                    )
                    age < 0.165 -> KineticCursorSnapshot(
                        blockGlyph = "▅",
                        blockFg = palette.fireworkPeony1,
                        blockBg = null,
                        blockBold = false,
                        midLineFg = palette.fireworkPeony1,
                        midLineBold = false,
                        muzzleJetGlyph = null,
                        muzzleJetFg = null,
                        muzzleJetBold = false,
                        ceilingTapGlyph = null,
                        ceilingTapFg = null,
                        floorTickGlyph = null,
                        floorTickFg = null,
                    )
                    else -> null
                }
            }
            ImpulseKind.TYPE -> {
                val c = impulseCombo
                val hot = if (c >= 3) palette.fireworkCore else palette.hot
                val peak = if (c >= 4) palette.fireworkGold else palette.peak
                val land = if (c >= 5) palette.combo else palette.accent
                when {
                    age < 0.028 -> KineticCursorSnapshot(
                        blockGlyph = "█",
                        blockFg = hot,
                        blockBg = palette.pillComboBg ?: palette.pillHighlightBg,
                        blockBold = true,
                        midLineFg = hot,
                        midLineBold = true,
                        muzzleJetGlyph = if (isFull) (if (c >= 2) "»" else "▸") else "▸",
                        muzzleJetFg = hot,
                        muzzleJetBold = true,
                        ceilingTapGlyph = "▁",
                        ceilingTapFg = peak,
                        floorTickGlyph = if (isFull) "━" else null,
                        floorTickFg = peak,
                    )
                    age < 0.076 -> {
                        val t = (age - 0.028) / 0.048
                        val rgb = lerpRgb(hot, peak, t)
                        val glyph = if (isFull && t < 0.55 && c >= 2) "▔" else "▀"
                        val ceilGlyph = if (isFull && t < 0.55 && c >= 3) "▄" else "▁"
                        KineticCursorSnapshot(
                            blockGlyph = glyph,
                            blockFg = rgb,
                            blockBg = null,
                            blockBold = true,
                            midLineFg = rgb,
                            midLineBold = true,
                            muzzleJetGlyph = if (isFull) (if (t > 0.5) "╸" else "▸") else null,
                            muzzleJetFg = lerpRgb(peak, palette.accent, t),
                            muzzleJetBold = false,
                            ceilingTapGlyph = ceilGlyph,
                            ceilingTapFg = peak,
                            floorTickGlyph = if (isFull && t < 0.65) "━" else null,
                            floorTickFg = lerpRgb(peak, palette.accent, t),
                        )
                    }
                    age < 0.126 -> {
                        val t = (age - 0.076) / 0.050
                        val rgb = lerpRgb(peak, land, t)
                        KineticCursorSnapshot(
                            blockGlyph = if (t < 0.55) "▃" else "▄",
                            blockFg = rgb,
                            blockBg = null,
                            blockBold = true,
                            midLineFg = rgb,
                            midLineBold = false,
                            muzzleJetGlyph = null,
                            muzzleJetFg = null,
                            muzzleJetBold = false,
                            ceilingTapGlyph = null,
                            ceilingTapFg = null,
                            floorTickGlyph = null,
                            floorTickFg = null,
                        )
                    }
                    else -> {
                        val t = ((age - 0.126) / (CURSOR_IMPULSE_TTL_SEC - 0.126)).coerceIn(0.0, 1.0)
                        val rgb = lerpRgb(land, palette.primaryText, t)
                        val glyph = when {
                            t < 0.40 -> "▀"
                            t < 0.78 -> "▇"
                            else -> "█"
                        }
                        KineticCursorSnapshot(
                            blockGlyph = glyph,
                            blockFg = rgb,
                            blockBg = null,
                            blockBold = false,
                            midLineFg = rgb,
                            midLineBold = false,
                            muzzleJetGlyph = null,
                            muzzleJetFg = null,
                            muzzleJetBold = false,
                            ceilingTapGlyph = null,
                            ceilingTapFg = null,
                            floorTickGlyph = null,
                            floorTickFg = null,
                        )
                    }
                }
            }
            ImpulseKind.NONE -> null
        }
    }

    /**
     * Composes all active particles, ripples, ceiling taps, and floor ticks into editor-local cells
     * (`row 0` = top border, `row 1` = active text row trailing empties, `row 2` = bottom border).
     */
    fun collectRowOverlays(
        targetRow: Int,
        minCol: Int,
        maxColInclusive: Int,
        palette: EditorKineticPalette,
        cursorSnap: KineticCursorSnapshot?,
        cursorCol: Int,
        muzzleJetCol: Int,
        out: MutableList<KineticCellOverlay>,
    ) {
        out.clear()
        if (maxColInclusive < minCol) return
        cellCount = 0

        // 1. Border shockwave ripples (row 0 = top border; row 2 = bottom border floor tick)
        if (targetRow == 0 && activeRippleCount > 0) {
            for (rp in ripples) {
                if (!rp.alive) continue
                val u = (rp.age / rp.ttl).coerceIn(0.0, 1.0)
                for (dc in -1..1) {
                    val col = rp.col + dc
                    if (col !in minCol..maxColInclusive) continue
                    if (dc != 0 && u < 0.22) continue
                    val rgb = if (rp.isFirework) {
                        lerpRgb(palette.fireworkGold, palette.accent, u)
                    } else {
                        lerpRgb(palette.hot, palette.accent, u)
                    }
                    val glyph = when {
                        rp.isFirework && dc == 0 && u < 0.5 -> "═"
                        !rp.isFirework && dc == 0 && u < 0.48 -> "▔"
                        else -> "─"
                    }
                    putGlyphCell(0, col, glyph, rgb, bold = u < 0.5, prio = 2)
                }
            }
        }

        // 2. Cursor ceiling tap (row 0) & floor tick (row 2)
        if (cursorSnap != null && cursorCol in minCol..maxColInclusive) {
            if (targetRow == 0 && cursorSnap.ceilingTapGlyph != null && cursorSnap.ceilingTapFg != null) {
                putGlyphCell(0, cursorCol, cursorSnap.ceilingTapGlyph, cursorSnap.ceilingTapFg, bold = true, prio = 9)
            } else if (targetRow == 2 && cursorSnap.floorTickGlyph != null && cursorSnap.floorTickFg != null) {
                putGlyphCell(2, cursorCol, cursorSnap.floorTickGlyph, cursorSnap.floorTickFg, bold = true, prio = 7)
            }
        }

        // 3. Muzzle jet immediately ahead of cursor on row 1
        if (targetRow == 1 && cursorSnap?.muzzleJetGlyph != null && cursorSnap.muzzleJetFg != null && muzzleJetCol in minCol..maxColInclusive) {
            putGlyphCell(1, muzzleJetCol, cursorSnap.muzzleJetGlyph, cursorSnap.muzzleJetFg, bold = cursorSnap.muzzleJetBold, prio = 11)
        }

        // 4. Particles (Braille sub-pixel + crisp star/pellet launch glyphs)
        if (activeParticleCount > 0) {
            for (p in particles) {
                if (!p.alive) continue
                val u = (p.age / p.ttl).coerceIn(0.0, 1.0)
                if (p.kind == ParticleKind.FW_SPARK && u > 0.72) {
                    if (sin(simTimeSec * 58.0 + p.twinklePhase) < -0.15) continue
                }
                val rgb = particleColor(p, u, palette)
                val ix = floor(p.x).toInt()
                val iy = floor(p.y).toInt()
                val col = ix shr 1
                val row = iy shr 2

                if (p.kind == ParticleKind.FW_CORE) {
                    if (row == targetRow && col in minCol..maxColInclusive) {
                        putGlyphCell(row, col, if (u < 0.5) "✸" else "✦", rgb, bold = true, prio = 10)
                    }
                    continue
                }
                if (p.kind == ParticleKind.LINE_BULLET && u < 0.22) {
                    if (row == targetRow && col in minCol..maxColInclusive && col != muzzleJetCol) {
                        putGlyphCell(row, col, if (u < 0.14) "•" else "▪", rgb, bold = true, prio = 9)
                    }
                    continue
                }
                if (p.kind == ParticleKind.FW_SPARK && u < 0.30) {
                    if (row == targetRow && col in minCol..maxColInclusive) {
                        putGlyphCell(row, col, if (u < 0.16) "✳" else "⋆", rgb, bold = true, prio = 6)
                    }
                    continue
                }

                val prio = if (p.kind == ParticleKind.LINE_BULLET) 8 else 4
                plotSubpx(targetRow, minCol, maxColInclusive, muzzleJetCol, p.x, p.y, rgb, prio)
                val speedSq = p.vx * p.vx + p.vy * p.vy
                if (speedSq > 180.0 && u < 0.65) {
                    val tailRgb = lerpRgb(rgb, palette.mutedText, 0.45)
                    plotSubpx(
                        targetRow = targetRow,
                        minCol = minCol,
                        maxColInclusive = maxColInclusive,
                        muzzleJetCol = muzzleJetCol,
                        px = (p.x + p.prevX) * 0.5,
                        py = (p.y + p.prevY) * 0.5,
                        rgb = tailRgb,
                        prio = prio - 1,
                    )
                }
            }
        }

        for (i in 0 until cellCount) {
            val g = cellGlyph[i] ?: (0x2800 or cellMask[i]).toChar().toString()
            out.add(
                KineticCellOverlay(
                    col = cellCol[i],
                    glyph = g,
                    fg = RgbColor(cellR[i], cellG[i], cellB[i]),
                    bold = cellBold[i],
                ),
            )
        }
        if (out.size > 1) {
            out.sortBy { it.col }
        }
    }

    private fun findOrAllocCell(row: Int, col: Int): Int {
        for (i in 0 until cellCount) {
            if (cellRow[i] == row && cellCol[i] == col) return i
        }
        if (cellCount >= MAX_OVERLAY_CELLS) return -1
        val idx = cellCount++
        cellRow[idx] = row
        cellCol[idx] = col
        cellMask[idx] = 0
        cellGlyph[idx] = null
        cellPrio[idx] = -1
        cellBold[idx] = false
        return idx
    }

    private fun putGlyphCell(row: Int, col: Int, glyph: String, rgb: RgbColor, bold: Boolean, prio: Int) {
        val idx = findOrAllocCell(row, col)
        if (idx < 0) return
        if (prio >= cellPrio[idx]) {
            cellGlyph[idx] = glyph
            cellPrio[idx] = prio
            cellR[idx] = rgb.r
            cellG[idx] = rgb.g
            cellB[idx] = rgb.b
            cellBold[idx] = bold
        }
    }

    private fun plotSubpx(
        targetRow: Int,
        minCol: Int,
        maxColInclusive: Int,
        muzzleJetCol: Int,
        px: Double,
        py: Double,
        rgb: RgbColor,
        prio: Int,
    ) {
        val ix = floor(px).toInt()
        val iy = floor(py).toInt()
        val row = iy shr 2
        if (row != targetRow) return
        val col = ix shr 1
        if (col !in minCol..maxColInclusive) return
        if (row == 1 && col == muzzleJetCol) return
        val sx = ix and 1
        val sy = iy and 3
        val idx = findOrAllocCell(row, col)
        if (idx < 0) return
        cellMask[idx] = cellMask[idx] or BRAILLE_BITS[sy][sx]
        if (prio >= cellPrio[idx] && cellGlyph[idx] == null) {
            cellPrio[idx] = prio
            cellR[idx] = rgb.r
            cellG[idx] = rgb.g
            cellB[idx] = rgb.b
            cellBold[idx] = false
        }
    }

    private fun particleColor(p: ParticleSlot, u: Double, pal: EditorKineticPalette): RgbColor = when (p.kind) {
        ParticleKind.LINE_BULLET -> when {
            u < 0.20 -> lerpRgb(pal.hot, pal.peak, u / 0.20)
            u < 0.60 -> lerpRgb(pal.peak, pal.accent, (u - 0.20) / 0.40)
            else -> lerpRgb(pal.accent, pal.mutedText, (u - 0.60) / 0.40)
        }
        ParticleKind.TOP_CASING -> lerpRgb(pal.casing, pal.casingCool, u)
        ParticleKind.FW_CORE -> pal.fireworkCore
        ParticleKind.FW_SPARK -> {
            val peony = when (p.paletteId % 3) {
                0 -> pal.fireworkPeony1
                1 -> pal.fireworkPeony2
                else -> pal.fireworkPeony3
            }
            when {
                u < 0.16 -> lerpRgb(pal.fireworkCore, pal.fireworkGold, u / 0.16)
                u < 0.45 -> lerpRgb(pal.fireworkGold, peony, (u - 0.16) / 0.29)
                else -> lerpRgb(peony, pal.fireworkEmber, (u - 0.45) / 0.55)
            }
        }
    }

    internal companion object {
        private const val MAX_PARTICLES = 48
        private const val MAX_CHAR_FLASHES = 12
        private const val MAX_RIPPLES = 10
        private const val MAX_OVERLAY_CELLS = 40
        private const val CURSOR_IMPULSE_TTL_SEC = 0.195

        private val BRAILLE_BITS: Array<IntArray> = arrayOf(
            intArrayOf(0x01, 0x08),
            intArrayOf(0x02, 0x10),
            intArrayOf(0x04, 0x20),
            intArrayOf(0x40, 0x80),
        )

        fun defaultMonotonicMs(): () -> Long {
            val mark = TimeSource.Monotonic.markNow()
            return { mark.elapsedNow().inWholeMilliseconds }
        }
    }
}

internal fun lerpRgb(a: RgbColor, b: RgbColor, t: Double): RgbColor {
    val c = t.coerceIn(0.0, 1.0)
    return RgbColor(
        r = (a.r + (b.r - a.r) * c).toInt().coerceIn(0, 255),
        g = (a.g + (b.g - a.g) * c).toInt().coerceIn(0, 255),
        b = (a.b + (b.b - a.b) * c).toInt().coerceIn(0, 255),
    )
}

/**
 * Patches sparse kinetic [overlays] (sorted by ascending `col`) ONLY onto plain horizontal border
 * rail cells (`─`) in [borderLine] (or empty space cells when [allowSpaceCells] is true on rail-less
 * bottom bars such as Watercolor), preserving corners (`╭╮╰╯┌┐└┘`), embedded status/toast text,
 * overflow badges (`↑ N more` / `↓ N more`), and exact ANSI fg/bg state with zero per-SGR allocations!
 */
internal fun patchBorderLineWithKineticCells(
    borderLine: String,
    overlays: List<KineticCellOverlay>,
    borderColor: (String) -> String,
    allowSpaceCells: Boolean = false,
): String {
    if (overlays.isEmpty() || borderLine.isEmpty()) return borderLine
    val len = borderLine.length
    val sb = StringBuilder(len + overlays.size * 24)
    var i = 0
    var col = 0
    var ovIdx = 0
    val ovCount = overlays.size
    var activeFgStart = -1
    var activeFgEnd = -1
    var fallbackFgPrefix: String? = null
    var fallbackProbed = false

    fun appendFallbackBorderFg() {
        if (!fallbackProbed) {
            fallbackProbed = true
            val probe = borderColor("")
            val cut = probe.indexOf("\u001B[39m")
                .takeIf { it >= 0 }
                ?: probe.indexOf("\u001B[0m").takeIf { it >= 0 }
                ?: probe.indexOf("\u001B[m").takeIf { it >= 0 }
                ?: -1
            if (cut > 0) fallbackFgPrefix = probe.substring(0, cut)
        }
        fallbackFgPrefix?.let { sb.append(it) }
    }

    while (i < len) {
        if (borderLine[i] == '\u001B') {
            val ansiLen = ansiCodeLength(borderLine, i)
            if (ansiLen > 0) {
                val end = i + ansiLen
                sb.append(borderLine, i, end)
                if (ansiLen >= 3 && borderLine[i + 1] == '[' && borderLine[end - 1] == 'm') {
                    val bStart = i + 2
                    val bEnd = end - 1
                    if (bStart == bEnd ||
                        (bEnd - bStart == 1 && borderLine[bStart] == '0') ||
                        (bEnd - bStart == 2 && borderLine[bStart] == '3' && borderLine[bStart + 1] == '9')
                    ) {
                        activeFgStart = -1
                        activeFgEnd = -1
                    } else if (isForegroundSgrSlice(borderLine, bStart, bEnd)) {
                        activeFgStart = i
                        activeFgEnd = end
                    }
                }
                i = end
                continue
            }
        }
        val nextEnd = nextGraphemeEnd(borderLine, i)
        val gw = if (nextEnd == i + 1 && borderLine[i].code in 0x20..0x7E) 1 else graphemeWidth(borderLine, i, nextEnd)

        while (ovIdx < ovCount && overlays[ovIdx].col < col) ovIdx++
        val ov = if (ovIdx < ovCount && overlays[ovIdx].col == col) overlays[ovIdx] else null
        val cellChar = borderLine[i]
        val isPatchableCell = gw == 1 && nextEnd == i + 1 && (cellChar == '─' || (allowSpaceCells && cellChar == ' '))

        if (ov != null && isPatchableCell) {
            if (ov.bold) sb.append("\u001B[1m")
            sb.append(AnsiColors.fgRgb(ov.fg.r, ov.fg.g, ov.fg.b))
            sb.append(ov.glyph)
            if (ov.bold) sb.append("\u001B[22m")
            sb.append("\u001B[39m")
            if (activeFgStart >= 0) {
                sb.append(borderLine, activeFgStart, activeFgEnd)
            } else {
                appendFallbackBorderFg()
            }
            ovIdx++
        } else {
            sb.append(borderLine, i, nextEnd)
        }
        col += gw
        i = nextEnd
    }
    return sb.toString()
}

private fun isForegroundSgrSlice(s: String, start: Int, end: Int): Boolean {
    if (start >= end) return false
    val c0 = s[start]
    if (c0 !in '0'..'9') return false
    val c1 = if (start + 1 < end) s[start + 1] else '\u0000'
    // Match `38;...`, `38:...`, `30..37`, `90..97` (ignore pure bg `48;...`, `40..47`, `100..107`)
    return (c0 == '3' && c1 in '0'..'8') || (c0 == '9' && c1 in '0'..'7')
}
