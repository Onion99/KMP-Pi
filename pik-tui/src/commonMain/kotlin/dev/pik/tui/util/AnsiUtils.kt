package dev.pik.tui.util

public const val SEGMENT_RESET: String = "\u001B[0m\u001B]8;;\u0007"
public const val CURSOR_MARKER: String = "\u001B_pi:c\u0007"
public const val FAKE_CURSOR_START: String = "\u001B_pi:fc\u0007"
public const val FAKE_CURSOR_END: String = "\u001B_pi:/fc\u0007"

public data class RgbColor(val r: Int, val g: Int, val b: Int)

/**
 * Host terminal color capability level used for automatic SGR degradation (`NO_COLOR`, 16-color,
 * 256-color, or 24-bit TrueColor).
 */
public enum class TerminalColorSupport {
    NONE,
    ANSI_16,
    ANSI_256,
    TRUECOLOR,
}

/**
 * Detects host terminal color depth from standard environment variables (`NO_COLOR`, `FORCE_COLOR`,
 * `COLORTERM`, `TERM`, `TERM_PROGRAM`, `WT_SESSION`) and platform VTP support.
 */
public fun detectTerminalColorSupport(
    noColorEnv: String? = null,
    forceColorEnv: String? = null,
    colorTermEnv: String? = null,
    termEnv: String? = null,
    termProgramEnv: String? = null,
    wtSessionEnv: String? = null,
    isWindows: Boolean = false,
    hasWindowsVtp: Boolean = true,
): TerminalColorSupport {
    // https://no-color.org/: any non-empty NO_COLOR disables ANSI colors unless explicitly overridden.
    if (!noColorEnv.isNullOrEmpty()) return TerminalColorSupport.NONE
    val force = forceColorEnv?.trim()?.lowercase()
    when (force) {
        "0", "false", "none" -> return TerminalColorSupport.NONE
        "1" -> return TerminalColorSupport.ANSI_16
        "2" -> return TerminalColorSupport.ANSI_256
        "3", "truecolor", "24bit" -> return TerminalColorSupport.TRUECOLOR
    }
    val term = termEnv?.trim()?.lowercase().orEmpty()
    if (term == "dumb") return TerminalColorSupport.NONE

    val colorTerm = colorTermEnv?.trim()?.lowercase().orEmpty()
    if ("truecolor" in colorTerm || "24bit" in colorTerm) {
        return TerminalColorSupport.TRUECOLOR
    }
    val termProgram = termProgramEnv?.trim()?.lowercase().orEmpty()
    if (termProgram == "apple_terminal") {
        return TerminalColorSupport.ANSI_256
    }
    if (termProgram in setOf("iterm.app", "wezterm", "vscode", "hyper", "warpterminal", "ghostty", "alacritty", "rio")) {
        return TerminalColorSupport.TRUECOLOR
    }
    if ("direct" in term || "truecolor" in term || "kitty" in term || "wezterm" in term || "alacritty" in term || "ghostty" in term) {
        return TerminalColorSupport.TRUECOLOR
    }
    if (isWindows) {
        if (!wtSessionEnv.isNullOrBlank()) return TerminalColorSupport.TRUECOLOR
        return if (hasWindowsVtp) TerminalColorSupport.TRUECOLOR else TerminalColorSupport.ANSI_16
    }
    if ("256color" in term || colorTerm.isNotEmpty()) {
        return TerminalColorSupport.ANSI_256
    }
    if (term.isNotEmpty()) {
        return TerminalColorSupport.ANSI_16
    }
    return TerminalColorSupport.TRUECOLOR
}

/**
 * Maps a 24-bit RGB triplet to its nearest xterm 256-color palette index (16..255).
 */
public fun rgbToAnsi256(r: Int, g: Int, b: Int): Int {
    val cr = r.coerceIn(0, 255)
    val cg = g.coerceIn(0, 255)
    val cb = b.coerceIn(0, 255)

    // Nearest 6x6x6 color cube point (indices 16..231)
    fun cubeLevel(v: Int): Int = when {
        v < 48 -> 0
        v < 115 -> 1
        else -> ((v - 35) / 40).coerceIn(0, 5)
    }
    fun cubeValue(idx: Int): Int = if (idx == 0) 0 else 55 + idx * 40
    val ri = cubeLevel(cr)
    val gi = cubeLevel(cg)
    val bi = cubeLevel(cb)
    val cubeIdx = 16 + 36 * ri + 6 * gi + bi
    val drC = cr - cubeValue(ri)
    val dgC = cg - cubeValue(gi)
    val dbC = cb - cubeValue(bi)
    val cubeDist = drC * drC + dgC * dgC + dbC * dbC

    // Nearest 24-step grayscale point (indices 232..255: 8, 18, ..., 238)
    val avg = (cr + cg + cb) / 3
    val grayStep = ((avg - 8 + 5) / 10).coerceIn(0, 23)
    val grayVal = 8 + grayStep * 10
    val drG = cr - grayVal
    val dgG = cg - grayVal
    val dbG = cb - grayVal
    val grayDist = drG * drG + dgG * dgG + dbG * dbG

    return if (grayDist < cubeDist) 232 + grayStep else cubeIdx
}

private val ANSI_16_R: IntArray = intArrayOf(0, 170, 0, 170, 0, 170, 0, 170, 85, 255, 85, 255, 85, 255, 85, 255)
private val ANSI_16_G: IntArray = intArrayOf(0, 0, 170, 85, 0, 0, 170, 170, 85, 85, 255, 255, 85, 85, 255, 255)
private val ANSI_16_B: IntArray = intArrayOf(0, 0, 0, 0, 170, 170, 170, 170, 85, 85, 85, 85, 255, 255, 255, 255)

private fun nearestAnsi16Index(r: Int, g: Int, b: Int): Int {
    val cr = r.coerceIn(0, 255)
    val cg = g.coerceIn(0, 255)
    val cb = b.coerceIn(0, 255)
    var bestIdx = 0
    var bestDist = Int.MAX_VALUE
    var i = 0
    while (i < 16) {
        val dr = cr - ANSI_16_R[i]
        val dg = cg - ANSI_16_G[i]
        val db = cb - ANSI_16_B[i]
        val dist = dr * dr + dg * dg + db * db
        if (dist < bestDist) {
            bestDist = dist
            bestIdx = i
        }
        i++
    }
    return bestIdx
}

private val ANSI_256_TO_16_INDEX: ByteArray = ByteArray(256) { idx ->
    when {
        idx < 16 -> idx.toByte()
        idx >= 232 -> {
            val gray = 8 + (idx - 232) * 10
            nearestAnsi16Index(gray, gray, gray).toByte()
        }
        else -> {
            val c = idx - 16
            val r = (c / 36).let { if (it == 0) 0 else 55 + it * 40 }
            val g = ((c / 6) % 6).let { if (it == 0) 0 else 55 + it * 40 }
            val b = (c % 6).let { if (it == 0) 0 else 55 + it * 40 }
            nearestAnsi16Index(r, g, b).toByte()
        }
    }
}

/**
 * Maps a 24-bit RGB triplet to the nearest ANSI 16-color SGR parameter (`30..37`/`90..97` for fg,
 * `40..47`/`100..107` for bg).
 */
public fun rgbToAnsi16Sgr(r: Int, g: Int, b: Int, isBackground: Boolean = false): Int =
    ansi16IndexToSgr(nearestAnsi16Index(r, g, b), isBackground)

/**
 * Maps an xterm 256-color index (0..255) to the nearest ANSI 16-color SGR parameter in O(1).
 */
public fun ansi256ToAnsi16Sgr(index: Int, isBackground: Boolean = false): Int =
    ansi16IndexToSgr(ANSI_256_TO_16_INDEX[index.coerceIn(0, 255)].toInt(), isBackground)

private fun ansi16IndexToSgr(idx: Int, isBackground: Boolean): Int {
    val bright = idx >= 8
    val slot = idx and 7
    return when {
        !isBackground && !bright -> 30 + slot
        !isBackground && bright -> 90 + slot
        isBackground && !bright -> 40 + slot
        else -> 100 + slot
    }
}

/**
 * Adapts ANSI SGR color sequences in [line] to the host terminal's [support] level.
 * Returns [line] untouched with zero allocations when [support] is [TerminalColorSupport.TRUECOLOR]
 * or no escape sequences are present.
 *
 * Uses a zero-allocation integer SGR scanner and elides redundant consecutive identical degraded
 * fg/bg color codes (critical for feathered 24-bit rules downgraded to 256/16-color terminals).
 */
public fun adaptAnsiColorsForSupport(line: String, support: TerminalColorSupport): String {
    if (support == TerminalColorSupport.TRUECOLOR) return line
    var esc = line.indexOf('\u001B')
    if (esc < 0) return line
    val len = line.length
    val initCap = if (support == TerminalColorSupport.NONE) minOf(len, 160) else minOf(len, 256)
    val sb = StringBuilder(initCap)
    val state = SgrAdaptState()
    var pos = 0
    while (esc >= 0) {
        if (esc > pos) sb.append(line, pos, esc)
        val ansiLen = ansiCodeLength(line, esc)
        if (ansiLen > 0) {
            val end = esc + ansiLen
            if (ansiLen >= 3 && line[esc + 1] == '[' && line[end - 1] == 'm') {
                appendAdaptedSgr(sb, line, esc + 2, end - 1, support, state)
            } else {
                sb.append(line, esc, end)
            }
            pos = end
        } else {
            sb.append('\u001B')
            pos = esc + 1
        }
        esc = if (pos < len) line.indexOf('\u001B', pos) else -1
    }
    if (pos < len) sb.append(line, pos, len)
    return sb.toString()
}

private class SgrAdaptState {
    // Encodes last emitted degraded fg/bg color key (-1 = unset/unknown) to skip consecutive duplicates.
    var lastFgKey: Int = -1
    var lastBgKey: Int = -1

    fun resetAll() {
        lastFgKey = -1
        lastBgKey = -1
    }
}

private const val SGR_KIND_256: Int = 1
private const val SGR_KIND_16: Int = 2

private fun parseAsciiInt(s: String, start: Int, end: Int): Int {
    if (start >= end) return -1
    var v = 0
    var i = start
    while (i < end) {
        val d = s[i].code - '0'.code
        if (d !in 0..9) return -1
        if (v > 214_748_364) return -1
        v = v * 10 + d
        i++
    }
    return v
}

private fun appendAdaptedSgr(
    out: StringBuilder,
    line: String,
    bodyStart: Int,
    bodyEnd: Int,
    support: TerminalColorSupport,
    state: SgrAdaptState,
) {
    if (bodyStart >= bodyEnd) {
        out.append("\u001B[m")
        state.resetAll()
        return
    }
    // Preserve non-standard private CSI ...m untouched
    var hasColon = false
    for (k in bodyStart until bodyEnd) {
        val ch = line[k]
        if (ch == ':') {
            hasColon = true
        } else if (ch !in '0'..'9' && ch != ';') {
            out.append(line, bodyStart - 2, bodyEnd + 1)
            state.resetAll()
            return
        }
    }

    // Fast path for the overwhelmingly common single-command SGRs: `38;2;r;g;b`, `48;2;r;g;b`, `38;5;n`, `48;5;n`, `0`, `39`, `49`
    if (!hasColon) {
        val firstSemi = indexOfCharInRange(line, ';', bodyStart, bodyEnd)
        if (firstSemi < 0) {
            val p = parseAsciiInt(line, bodyStart, bodyEnd)
            when (p) {
                0 -> {
                    out.append("\u001B[0m")
                    state.resetAll()
                    return
                }
                39 -> {
                    if (support != TerminalColorSupport.NONE) {
                        if (state.lastFgKey != -2) {
                            out.append("\u001B[39m")
                            state.lastFgKey = -2
                        }
                    }
                    return
                }
                49 -> {
                    if (support != TerminalColorSupport.NONE) {
                        if (state.lastBgKey != -2) {
                            out.append("\u001B[49m")
                            state.lastBgKey = -2
                        }
                    }
                    return
                }
                59 -> {
                    if (support == TerminalColorSupport.ANSI_256) out.append("\u001B[59m")
                    return
                }
                in 30..37, in 90..97 -> {
                    if (support != TerminalColorSupport.NONE) {
                        val key = (SGR_KIND_16 shl 16) or p
                        if (state.lastFgKey != key) {
                            out.append("\u001B[").append(p).append('m')
                            state.lastFgKey = key
                        }
                    }
                    return
                }
                in 40..47, in 100..107 -> {
                    if (support != TerminalColorSupport.NONE) {
                        val key = (SGR_KIND_16 shl 16) or p
                        if (state.lastBgKey != key) {
                            out.append("\u001B[").append(p).append('m')
                            state.lastBgKey = key
                        }
                    }
                    return
                }
                else -> {
                    out.append(line, bodyStart - 2, bodyEnd + 1)
                    if (p == 7 || p == 27) state.resetAll()
                    return
                }
            }
        } else {
            // Check exact single extended color `38;2;r;g;b` / `48;2;r;g;b` / `38;5;n` / `48;5;n`
            val lead = parseAsciiInt(line, bodyStart, firstSemi)
            if (lead == 38 || lead == 48 || lead == 58) {
                val s2 = indexOfCharInRange(line, ';', firstSemi + 1, bodyEnd)
                val mode = if (s2 < 0) -1 else parseAsciiInt(line, firstSemi + 1, s2)
                if (mode == 2 && s2 >= 0) {
                    val s3 = indexOfCharInRange(line, ';', s2 + 1, bodyEnd)
                    val s4 = if (s3 >= 0) indexOfCharInRange(line, ';', s3 + 1, bodyEnd) else -1
                    val s5 = if (s4 >= 0) indexOfCharInRange(line, ';', s4 + 1, bodyEnd) else -1
                    if (s3 >= 0 && s4 >= 0 && s5 < 0) {
                        val r = parseAsciiInt(line, s2 + 1, s3)
                        val g = parseAsciiInt(line, s3 + 1, s4)
                        val b = parseAsciiInt(line, s4 + 1, bodyEnd)
                        if (r >= 0 && g >= 0 && b >= 0) {
                            emitSingleDegradedRgb(out, lead, r, g, b, support, state)
                            return
                        }
                    }
                } else if (mode == 5 && s2 >= 0) {
                    val s3 = indexOfCharInRange(line, ';', s2 + 1, bodyEnd)
                    if (s3 < 0) {
                        val cIdx = parseAsciiInt(line, s2 + 1, bodyEnd)
                        if (cIdx >= 0) {
                            emitSingleDegraded256(out, lead, cIdx, support, state)
                            return
                        }
                    }
                }
            }
        }
    }

    // General multi-parameter & colon-subparameter SGR scanner (zero substring/split/ArrayList allocations)
    val startLen = out.length
    var wroteAny = false
    fun beginParam() {
        if (!wroteAny) {
            out.append("\u001B[")
            wroteAny = true
        } else {
            out.append(';')
        }
    }

    var pos = bodyStart
    while (pos <= bodyEnd) {
        val nextSemi = indexOfCharInRange(line, ';', pos, bodyEnd)
        val tokEnd = if (nextSemi < 0) bodyEnd else nextSemi

        if (tokEnd == pos) {
            beginParam()
            out.append('0')
            state.resetAll()
            if (nextSemi < 0) break
            pos = nextSemi + 1
            continue
        }

        val colonIdx = if (hasColon) indexOfCharInRange(line, ':', pos, tokEnd) else -1
        if (colonIdx >= 0) {
            val lead = parseAsciiInt(line, pos, colonIdx)
            if (lead == 38 || lead == 48 || lead == 58) {
                val isBg = lead == 48
                val c2 = indexOfCharInRange(line, ':', colonIdx + 1, tokEnd)
                val mode = parseAsciiInt(line, colonIdx + 1, if (c2 < 0) tokEnd else c2)
                if (mode == 5 && c2 >= 0) {
                    val c3 = indexOfCharInRange(line, ':', c2 + 1, tokEnd)
                    val colorIdx = parseAsciiInt(line, c2 + 1, if (c3 < 0) tokEnd else c3)
                    if (colorIdx >= 0) {
                        when (support) {
                            TerminalColorSupport.NONE -> Unit
                            TerminalColorSupport.ANSI_16 -> if (lead != 58) {
                                val code16 = ansi256ToAnsi16Sgr(colorIdx, isBg)
                                beginParam(); out.append(code16)
                                updateTrackedColor(state, lead, (SGR_KIND_16 shl 16) or code16)
                            }
                            TerminalColorSupport.ANSI_256 -> {
                                beginParam(); out.append(lead).append(";5;").append(colorIdx)
                                updateTrackedColor(state, lead, (SGR_KIND_256 shl 16) or colorIdx)
                            }
                            TerminalColorSupport.TRUECOLOR -> {
                                beginParam(); out.append(line, pos, tokEnd)
                            }
                        }
                    }
                } else if (mode == 2 && c2 >= 0) {
                    // ITU T.416 `38:2:cs:r:g:b` (6 parts) or short `38:2:r:g:b` (5 parts)
                    val c3 = indexOfCharInRange(line, ':', c2 + 1, tokEnd)
                    val c4 = if (c3 >= 0) indexOfCharInRange(line, ':', c3 + 1, tokEnd) else -1
                    val c5 = if (c4 >= 0) indexOfCharInRange(line, ':', c4 + 1, tokEnd) else -1
                    val r: Int
                    val g: Int
                    val b: Int
                    if (c5 >= 0) {
                        val c6 = indexOfCharInRange(line, ':', c5 + 1, tokEnd)
                        r = parseAsciiInt(line, c3 + 1, c4)
                        g = parseAsciiInt(line, c4 + 1, c5)
                        b = parseAsciiInt(line, c5 + 1, if (c6 < 0) tokEnd else c6)
                    } else if (c4 >= 0) {
                        r = parseAsciiInt(line, c2 + 1, c3)
                        g = parseAsciiInt(line, c3 + 1, c4)
                        b = parseAsciiInt(line, c4 + 1, tokEnd)
                    } else {
                        r = -1; g = -1; b = -1
                    }
                    if (r >= 0 && g >= 0 && b >= 0) {
                        when (support) {
                            TerminalColorSupport.NONE -> Unit
                            TerminalColorSupport.ANSI_16 -> if (lead != 58) {
                                val code16 = rgbToAnsi16Sgr(r, g, b, isBg)
                                beginParam(); out.append(code16)
                                updateTrackedColor(state, lead, (SGR_KIND_16 shl 16) or code16)
                            }
                            TerminalColorSupport.ANSI_256 -> {
                                val idx256 = rgbToAnsi256(r, g, b)
                                beginParam(); out.append(lead).append(";5;").append(idx256)
                                updateTrackedColor(state, lead, (SGR_KIND_256 shl 16) or idx256)
                            }
                            TerminalColorSupport.TRUECOLOR -> {
                                beginParam(); out.append(line, pos, tokEnd)
                            }
                        }
                    }
                }
            } else {
                beginParam()
                out.append(line, pos, tokEnd)
                state.resetAll()
            }
            if (nextSemi < 0) break
            pos = nextSemi + 1
            continue
        }

        val p = parseAsciiInt(line, pos, tokEnd)
        if (p < 0) {
            beginParam()
            out.append(line, pos, tokEnd)
            state.resetAll()
            if (nextSemi < 0) break
            pos = nextSemi + 1
            continue
        }

        when (p) {
            38, 48, 58 -> {
                val isBg = p == 48
                if (nextSemi < 0) break
                val mStart = nextSemi + 1
                val mSemi = indexOfCharInRange(line, ';', mStart, bodyEnd)
                val mEnd = if (mSemi < 0) bodyEnd else mSemi
                val mode = parseAsciiInt(line, mStart, mEnd)
                if (mode == 5 && mSemi >= 0) {
                    val vStart = mSemi + 1
                    val vSemi = indexOfCharInRange(line, ';', vStart, bodyEnd)
                    val vEnd = if (vSemi < 0) bodyEnd else vSemi
                    val colorIdx = parseAsciiInt(line, vStart, vEnd)
                    if (colorIdx >= 0) {
                        when (support) {
                            TerminalColorSupport.NONE -> Unit
                            TerminalColorSupport.ANSI_16 -> if (p != 58) {
                                val code16 = ansi256ToAnsi16Sgr(colorIdx, isBg)
                                beginParam(); out.append(code16)
                                updateTrackedColor(state, p, (SGR_KIND_16 shl 16) or code16)
                            }
                            TerminalColorSupport.ANSI_256, TerminalColorSupport.TRUECOLOR -> {
                                beginParam(); out.append(p).append(";5;").append(colorIdx)
                                updateTrackedColor(state, p, (SGR_KIND_256 shl 16) or colorIdx)
                            }
                        }
                    }
                    if (vSemi < 0) break
                    pos = vSemi + 1
                } else if (mode == 2 && mSemi >= 0) {
                    val rStart = mSemi + 1
                    val rSemi = indexOfCharInRange(line, ';', rStart, bodyEnd)
                    val gSemi = if (rSemi >= 0) indexOfCharInRange(line, ';', rSemi + 1, bodyEnd) else -1
                    if (rSemi >= 0 && gSemi >= 0) {
                        val bStart = gSemi + 1
                        val bSemi = indexOfCharInRange(line, ';', bStart, bodyEnd)
                        val bEnd = if (bSemi < 0) bodyEnd else bSemi
                        val r = parseAsciiInt(line, rStart, rSemi)
                        val g = parseAsciiInt(line, rSemi + 1, gSemi)
                        val b = parseAsciiInt(line, bStart, bEnd)
                        if (r >= 0 && g >= 0 && b >= 0) {
                            when (support) {
                                TerminalColorSupport.NONE -> Unit
                                TerminalColorSupport.ANSI_16 -> if (p != 58) {
                                    val code16 = rgbToAnsi16Sgr(r, g, b, isBg)
                                    beginParam(); out.append(code16)
                                    updateTrackedColor(state, p, (SGR_KIND_16 shl 16) or code16)
                                }
                                TerminalColorSupport.ANSI_256 -> {
                                    val idx256 = rgbToAnsi256(r, g, b)
                                    beginParam(); out.append(p).append(";5;").append(idx256)
                                    updateTrackedColor(state, p, (SGR_KIND_256 shl 16) or idx256)
                                }
                                TerminalColorSupport.TRUECOLOR -> {
                                    beginParam(); out.append(p).append(";2;").append(r).append(';').append(g).append(';').append(b)
                                }
                            }
                        }
                        if (bSemi < 0) break
                        pos = bSemi + 1
                    } else {
                        pos = mStart
                    }
                } else {
                    pos = mStart
                }
            }
            in 30..37, 39, in 40..47, 49, 59, in 90..97, in 100..107 -> {
                if (support != TerminalColorSupport.NONE && !(support == TerminalColorSupport.ANSI_16 && p == 59)) {
                    beginParam()
                    out.append(line, pos, tokEnd)
                    when (p) {
                        39 -> state.lastFgKey = -2
                        49 -> state.lastBgKey = -2
                        in 30..37, in 90..97 -> state.lastFgKey = (SGR_KIND_16 shl 16) or p
                        in 40..47, in 100..107 -> state.lastBgKey = (SGR_KIND_16 shl 16) or p
                    }
                }
                if (nextSemi < 0) break
                pos = nextSemi + 1
            }
            else -> {
                beginParam()
                out.append(line, pos, tokEnd)
                if (p == 0 || p == 7 || p == 27) state.resetAll()
                if (nextSemi < 0) break
                pos = nextSemi + 1
            }
        }
    }

    if (wroteAny) {
        out.append('m')
    } else if (out.length != startLen) {
        out.setLength(startLen)
    }
}

private fun indexOfCharInRange(s: String, ch: Char, start: Int, end: Int): Int {
    var i = start
    while (i < end) {
        if (s[i] == ch) return i
        i++
    }
    return -1
}

private fun updateTrackedColor(state: SgrAdaptState, lead: Int, key: Int) {
    if (lead == 38) state.lastFgKey = key
    else if (lead == 48) state.lastBgKey = key
}

private fun emitSingleDegradedRgb(
    out: StringBuilder,
    lead: Int,
    r: Int,
    g: Int,
    b: Int,
    support: TerminalColorSupport,
    state: SgrAdaptState,
) {
    when (support) {
        TerminalColorSupport.NONE -> Unit
        TerminalColorSupport.ANSI_16 -> if (lead != 58) {
            val isBg = lead == 48
            val code16 = rgbToAnsi16Sgr(r, g, b, isBg)
            val key = (SGR_KIND_16 shl 16) or code16
            if (isBg) {
                if (state.lastBgKey == key) return
                state.lastBgKey = key
            } else {
                if (state.lastFgKey == key) return
                state.lastFgKey = key
            }
            out.append("\u001B[").append(code16).append('m')
        }
        TerminalColorSupport.ANSI_256 -> {
            val idx256 = rgbToAnsi256(r, g, b)
            val key = (SGR_KIND_256 shl 16) or idx256
            if (lead == 48) {
                if (state.lastBgKey == key) return
                state.lastBgKey = key
            } else if (lead == 38) {
                if (state.lastFgKey == key) return
                state.lastFgKey = key
            }
            out.append("\u001B[").append(lead).append(";5;").append(idx256).append('m')
        }
        TerminalColorSupport.TRUECOLOR -> {
            out.append("\u001B[").append(lead).append(";2;").append(r).append(';').append(g).append(';').append(b).append('m')
        }
    }
}

private fun emitSingleDegraded256(
    out: StringBuilder,
    lead: Int,
    colorIdx: Int,
    support: TerminalColorSupport,
    state: SgrAdaptState,
) {
    when (support) {
        TerminalColorSupport.NONE -> Unit
        TerminalColorSupport.ANSI_16 -> if (lead != 58) {
            val isBg = lead == 48
            val code16 = ansi256ToAnsi16Sgr(colorIdx, isBg)
            val key = (SGR_KIND_16 shl 16) or code16
            if (isBg) {
                if (state.lastBgKey == key) return
                state.lastBgKey = key
            } else {
                if (state.lastFgKey == key) return
                state.lastFgKey = key
            }
            out.append("\u001B[").append(code16).append('m')
        }
        TerminalColorSupport.ANSI_256, TerminalColorSupport.TRUECOLOR -> {
            val safeIdx = colorIdx.coerceIn(0, 255)
            val key = (SGR_KIND_256 shl 16) or safeIdx
            if (lead == 48) {
                if (state.lastBgKey == key) return
                state.lastBgKey = key
            } else if (lead == 38) {
                if (state.lastFgKey == key) return
                state.lastFgKey = key
            }
            out.append("\u001B[").append(lead).append(";5;").append(colorIdx).append('m')
        }
    }
}

/**
 * ANSI SGR & OSC styling helpers (16-color, 256-color, and 24-bit truecolor).
 */
public object AnsiColors {
    public const val RESET: String = "\u001B[0m"
    public const val FG_RESET: String = "\u001B[39m"
    public const val BG_RESET: String = "\u001B[49m"
    private val FG_256_CACHE: Array<String> = Array(256) { "\u001B[38;5;${it}m" }
    private val BG_256_CACHE: Array<String> = Array(256) { "\u001B[48;5;${it}m" }

    public fun fg256(index: Int): String = FG_256_CACHE[index.coerceIn(0, 255)]
    public fun bg256(index: Int): String = BG_256_CACHE[index.coerceIn(0, 255)]
    public fun fgRgb(r: Int, g: Int, b: Int): String =
        "\u001B[38;2;${r.coerceIn(0, 255)};${g.coerceIn(0, 255)};${b.coerceIn(0, 255)}m"
    public fun bgRgb(r: Int, g: Int, b: Int): String =
        "\u001B[48;2;${r.coerceIn(0, 255)};${g.coerceIn(0, 255)};${b.coerceIn(0, 255)}m"

    public fun parseHexRgb(hex: String): RgbColor? {
        val raw = hex.trim().removePrefix("#")
        return when (raw.length) {
            3 -> {
                val r = raw[0].digitToIntOrNull(16) ?: return null
                val g = raw[1].digitToIntOrNull(16) ?: return null
                val b = raw[2].digitToIntOrNull(16) ?: return null
                RgbColor(r * 17, g * 17, b * 17)
            }
            6 -> {
                val r = raw.substring(0, 2).toIntOrNull(16) ?: return null
                val g = raw.substring(2, 4).toIntOrNull(16) ?: return null
                val b = raw.substring(4, 6).toIntOrNull(16) ?: return null
                RgbColor(r, g, b)
            }
            else -> null
        }
    }

    public fun fgHex(hex: String): String =
        parseHexRgb(hex)?.let { fgRgb(it.r, it.g, it.b) }.orEmpty()

    public fun bgHex(hex: String): String =
        parseHexRgb(hex)?.let { bgRgb(it.r, it.g, it.b) }.orEmpty()

    public fun bold(text: String): String = "\u001B[1m$text\u001B[22m"
    public fun dim(text: String): String = "\u001B[2m$text\u001B[22m"
    public fun italic(text: String): String = "\u001B[3m$text\u001B[23m"
    public fun underline(text: String): String = "\u001B[4m$text\u001B[24m"
    public fun inverse(text: String): String = "\u001B[7m$text\u001B[27m"
    public fun strikethrough(text: String): String = "\u001B[9m$text\u001B[29m"

    public fun style(
        text: String,
        fg: String? = null,
        bg: String? = null,
        bold: Boolean = false,
        dim: Boolean = false,
        italic: Boolean = false,
        underline: Boolean = false,
        strikethrough: Boolean = false,
        inverse: Boolean = false,
    ): String {
        val open = StringBuilder()
        val close = mutableListOf<String>()
        if (fg != null) { open.append(fg); close += "\u001B[39m" }
        if (bg != null) { open.append(bg); close += "\u001B[49m" }
        if (bold) { open.append("\u001B[1m"); close += "\u001B[22m" }
        if (dim) { open.append("\u001B[2m"); close += "\u001B[22m" }
        if (italic) { open.append("\u001B[3m"); close += "\u001B[23m" }
        if (underline) { open.append("\u001B[4m"); close += "\u001B[24m" }
        if (inverse) { open.append("\u001B[7m"); close += "\u001B[27m" }
        if (strikethrough) { open.append("\u001B[9m"); close += "\u001B[29m" }
        if (open.isEmpty()) return text
        return buildString(open.length + text.length + close.size * 5) {
            append(open)
            append(text)
            for (i in close.lastIndex downTo 0) append(close[i])
        }
    }

    public fun hyperlink(text: String, url: String): String {
        val safeUrl = buildString(url.length) {
            for (ch in url) {
                val code = ch.code
                if (code >= 0x20 && code != 0x7F && code !in 0x80..0x9F) append(ch)
            }
        }
        return "\u001B]8;;$safeUrl\u0007$text\u001B]8;;\u0007"
    }
}

private const val MAX_CSI_SEQUENCE_LEN: Int = 256
private const val MAX_OSC_APC_SEQUENCE_LEN: Int = 8192

/**
 * Returns the length of an ANSI CSI, OSC, or APC escape sequence starting at [pos], or `0` if none.
 * Strictly validates ECMA-48 CSI parameter/intermediate bytes, rejects nested unexpected ESC inside
 * OSC/APC, and bounds scan lengths so malformed/unterminated escape bursts never degrade to O(N^2).
 */
public fun ansiCodeLength(str: String, pos: Int): Int {
    val len = str.length
    if (pos >= len || str[pos] != '\u001B') return 0
    if (pos + 1 >= len) return 0
    return when (str[pos + 1]) {
        '[' -> {
            // CSI: ESC [ params(0x30..0x3F)* intermediates(0x20..0x2F)* final(0x40..0x7E)
            val limit = minOf(len, pos + MAX_CSI_SEQUENCE_LEN)
            var i = pos + 2
            var inIntermediates = false
            while (i < limit) {
                val c = str[i].code
                if (c in 0x40..0x7E) return (i - pos) + 1
                if (!inIntermediates && c in 0x30..0x3F) {
                    i++
                } else if (c in 0x20..0x2F) {
                    inIntermediates = true
                    i++
                } else {
                    return 0
                }
            }
            0
        }
        ']', '_', 'P', '^', 'X' -> {
            // OSC (ESC ]), APC (ESC _), DCS (ESC P), PM (ESC ^), SOS (ESC X): terminated by BEL or ST (ESC \)
            val limit = minOf(len, pos + MAX_OSC_APC_SEQUENCE_LEN)
            var i = pos + 2
            while (i < limit) {
                val ch = str[i]
                if (ch == '\u0007') return (i - pos) + 1
                if (ch == '\u001B') {
                    return if (i + 1 < len && str[i + 1] == '\\') (i - pos) + 2 else 0
                }
                i++
            }
            0
        }
        '(', ')', '*', '+', '#', '%' -> {
            // 3-byte nF / charset designation sequences such as `tput sgr0` (`\x1b(B`)
            if (pos + 2 < len && str[pos + 2].code in 0x20..0x7E) 3 else 0
        }
        else -> {
            val c1 = str[pos + 1].code
            // 2-byte ESC Fe/Fp/Fs final sequences (e.g., `\x1b7`, `\x1b8`, `\x1bc`, `\x1bM`)
            if (c1 in 0x30..0x7E) 2 else 0
        }
    }
}

public fun extractAnsiCode(str: String, pos: Int): String? {
    val len = ansiCodeLength(str, pos)
    return if (len > 0) str.substring(pos, pos + len) else null
}

public fun stripAnsi(str: String): String {
    if ('\u001B' !in str) return str
    val sb = StringBuilder(str.length)
    var i = 0
    while (i < str.length) {
        val len = ansiCodeLength(str, i)
        if (len > 0) {
            i += len
        } else {
            sb.append(str[i])
            i++
        }
    }
    return sb.toString()
}

/**
 * Sanitizes a rendered line before writing to the terminal:
 * - Expands visible tabs (outside escape sequences) to 3 spaces so hardware tab stops never shift layout width.
 * - Preserves only safe SGR CSI (`...m`), OSC-8 hyperlinks (`\x1b]8;...`), and internal APC markers (`\x1b_...`).
 * - Strips non-SGR CSI cursor/screen controls (e.g. `\x1b[2J`, `\x1b[H`, `\x1b[?1049l`), non-OSC-8 OSC sequences
 *   (e.g. OSC-52 clipboard writes, OSC-0 title changes), lone ESC bytes, bare `\r`, and C0/DEL control bytes.
 * Fast-paths clean lines in a single zero-allocation scan.
 */
public fun normalizeTerminalOutput(str: String): String {
    val len = str.length
    if (len == 0) return str

    var needsClean = false
    var i = 0
    while (i < len) {
        val c = str[i]
        val code = c.code
        if (code in 0x20..0x7E) {
            i++
            continue
        }
        if (c == '\u001B') {
            val ansiLen = ansiCodeLength(str, i)
            if (ansiLen > 0 && isSafeRenderedEscape(str, i, i + ansiLen)) {
                i += ansiLen
                continue
            }
            needsClean = true
            break
        }
        if (code < 0x20 || code == 0x7F || code in 0x80..0x9F) {
            needsClean = true
            break
        }
        i++
    }
    if (!needsClean) return str

    val sb = StringBuilder(len + 8)
    var runStart = 0
    i = 0
    while (i < len) {
        val c = str[i]
        val code = c.code
        if (c == '\u001B') {
            val ansiLen = ansiCodeLength(str, i)
            if (ansiLen > 0 && isSafeRenderedEscape(str, i, i + ansiLen)) {
                i += ansiLen
                continue
            }
            if (i > runStart) sb.append(str, runStart, i)
            i += if (ansiLen > 0) ansiLen else 1
            runStart = i
            continue
        }
        if (c == '\t') {
            if (i > runStart) sb.append(str, runStart, i)
            sb.append("   ")
            i++
            runStart = i
            continue
        }
        if (code < 0x20 || code == 0x7F || code in 0x80..0x9F) {
            if (i > runStart) sb.append(str, runStart, i)
            i++
            runStart = i
            continue
        }
        i++
    }
    if (runStart < len) sb.append(str, runStart, len)
    return sb.toString()
}

private fun isSafeRenderedEscape(str: String, start: Int, end: Int): Boolean {
    val len = end - start
    if (len < 3 || str[start] != '\u001B') return false
    return when (str[start + 1]) {
        '[' -> {
            if (str[end - 1] != 'm') return false
            // Allow only standard SGR parameters (digits, `;`, `:`); reject private/intermediate CSI ...m
            // such as XTMODKEYS (`\x1b[>4;2m`) and XTQMODKEYS (`\x1b[?4m`).
            for (k in (start + 2) until (end - 1)) {
                val ch = str[k]
                if (ch !in '0'..'9' && ch != ';' && ch != ':') return false
            }
            true
        }
        ']' -> {
            // Allow only OSC-8 hyperlinks (`\x1b]8;params;uri\x07` or `\x1b]8;params;uri\x1b\\`)
            // and reject any C0/DEL/8-bit C1 controls (e.g. U+009C ST / U+009D OSC / U+009B CSI) inside payload.
            if (len < 5 || str[start + 2] != '8' || str[start + 3] != ';') return false
            val payloadEnd = when {
                str[end - 1] == '\u0007' -> end - 1
                len >= 6 && str[end - 2] == '\u001B' && str[end - 1] == '\\' -> end - 2
                else -> return false
            }
            for (k in (start + 4) until payloadEnd) {
                val code = str[k].code
                if (code < 0x20 || code == 0x7F || code in 0x80..0x9F) return false
            }
            true
        }
        else -> false
    }
}

/**
 * Computes terminal display column width of a Unicode code point (East Asian CJK/Fullwidth = 2,
 * common emoji = 2, control & combining marks = 0, standard printable = 1).
 */
public fun codePointWidth(cp: Int): Int {
    if (cp == '\t'.code) return 3
    if (cp < 0x20 || (cp in 0x7F..0x9F)) return 0
    if (isZeroWidthCodePoint(cp)) return 0
    if (isWideCodePoint(cp)) return 2
    return 1
}

private fun isZeroWidthCodePoint(cp: Int): Boolean =
    cp == 0x00AD || // Soft hyphen
        cp == 0x200B || cp == 0x200C || cp == 0x200D ||
        cp == 0x200E || cp == 0x200F || // LRM / RLM
        cp in 0x202A..0x202E || // Bidi embedding/override (Trojan Source)
        cp in 0x2060..0x2069 || // Word joiner & bidi isolates
        cp == 0x20E3 || // Combining enclosing keycap
        cp == 0xFEFF ||
        cp in 0x0300..0x036F ||
        cp in 0x0483..0x0489 || // Cyrillic combining marks
        cp in 0x0591..0x05BD || cp == 0x05BF || cp == 0x05C1 || cp == 0x05C2 ||
        cp == 0x05C4 || cp == 0x05C5 || cp == 0x05C7 ||
        cp in 0x0610..0x061A || cp in 0x064B..0x065F || cp == 0x0670 ||
        cp in 0x06D6..0x06DC || cp in 0x06DF..0x06E4 || cp == 0x06E7 || cp == 0x06E8 ||
        cp in 0x06EA..0x06ED ||
        cp in 0x0900..0x0902 || cp == 0x093A || cp == 0x093C || cp in 0x0941..0x0948 ||
        cp == 0x094D || cp in 0x0951..0x0957 ||
        cp in 0x0E31..0x0E31 || cp in 0x0E34..0x0E3A || cp in 0x0E47..0x0E4E ||
        cp in 0x1160..0x11FF || // Hangul Jamo medial vowels & trailing consonants
        cp in 0x1AB0..0x1AFF ||
        cp in 0x1DC0..0x1DFF ||
        cp in 0x20D0..0x20FF ||
        cp == 0x3099 || cp == 0x309A ||
        cp in 0xFE00..0xFE0F ||
        cp in 0xFE20..0xFE2F ||
        cp in 0xE0100..0xE01EF

private fun isRegionalIndicator(cp: Int): Boolean = cp in 0x1F1E6..0x1F1FF

private fun isSkinToneModifier(cp: Int): Boolean = cp in 0x1F3FB..0x1F3FF

private fun isGraphemeExtend(cp: Int): Boolean =
    isZeroWidthCodePoint(cp) ||
        cp == 0x20E3 || // Combining enclosing keycap
        isSkinToneModifier(cp) ||
        cp in 0xE0020..0xE007F // Tag characters for subdivision flags

/**
 * Returns the exclusive UTF-16 end index of the extended grapheme cluster starting at [start].
 * Handles Regional Indicator flag pairs, ZWJ emoji sequences, skin-tone modifiers, VS15/VS16,
 * keycap sequences, and combining marks while keeping an O(1) fast path for plain ASCII.
 */
public fun nextGraphemeEnd(str: String, start: Int): Int {
    val len = str.length
    if (start >= len) return len
    val c0 = str[start]
    val firstStep = codePointStep(str, start)
    var i = start + firstStep
    if (i >= len) return len

    // Fast path for plain printable ASCII followed by ASCII/ESC/newline
    if (c0.code in 0x20..0x7E) {
        val nextC = str[i]
        val nextCode = nextC.code
        if (nextCode in 0x20..0x7E || nextC == '\u001B' || nextC == '\n' || nextC == '\r') {
            return i
        }
    }

    val firstCp = if (firstStep == 1) c0.code else codePointAt(str, start)

    // Regional Indicator flag pair (e.g. 🇺🇸 = U+1F1FA U+1F1F8)
    if (isRegionalIndicator(firstCp)) {
        val nextCp = codePointAt(str, i)
        if (isRegionalIndicator(nextCp)) {
            i += codePointStep(str, i)
        }
        return i
    }

    while (i < len) {
        val ch = str[i]
        if (ch == '\u001B' || ch == '\n' || ch == '\r') break
        val step = codePointStep(str, i)
        val cp = if (step == 1) ch.code else codePointAt(str, i)
        if (cp == 0x200D) {
            // ZWJ joins the following emoji/glyph into this single grapheme cluster
            i += step
            if (i < len && str[i] != '\u001B' && str[i] != '\n' && str[i] != '\r') {
                i += codePointStep(str, i)
            }
            continue
        }
        if (isGraphemeExtend(cp)) {
            i += step
            continue
        }
        break
    }
    return i
}

/**
 * Computes terminal display column width of a single grapheme cluster `str[start until end]`.
 */
public fun graphemeWidth(str: String, start: Int, end: Int): Int {
    if (start >= end) return 0
    if (end - start == 1) {
        val code = str[start].code
        return if (code in 0x20..0x7E) 1 else codePointWidth(code)
    }
    val firstStep = codePointStep(str, start)
    val firstCp = if (firstStep == 1) str[start].code else codePointAt(str, start)
    if (start + firstStep == end) return codePointWidth(firstCp)
    if (isRegionalIndicator(firstCp)) return 2

    var hasVs16 = false
    var hasVs15 = false
    var hasEmojiJoinerOrMod = false
    var i = start + firstStep
    while (i < end) {
        val step = codePointStep(str, i)
        val cp = if (step == 1) str[i].code else codePointAt(str, i)
        when {
            cp == 0xFE0F -> hasVs16 = true
            cp == 0xFE0E -> hasVs15 = true
            cp == 0x200D || cp == 0x20E3 || isSkinToneModifier(cp) -> hasEmojiJoinerOrMod = true
        }
        i += step
    }
    if (hasEmojiJoinerOrMod) return 2
    if (hasVs16 && isVs16EmojiCandidate(firstCp)) return 2
    if (hasVs15) return 1
    return codePointWidth(firstCp)
}

private fun isVs16EmojiCandidate(cp: Int): Boolean =
    cp >= 0x203C || cp == 0x00A9 || cp == 0x00AE || cp == '#'.code || cp == '*'.code || cp in '0'.code..'9'.code

private fun isWideCodePoint(cp: Int): Boolean =
    cp >= 0x1100 && (
        cp <= 0x115F ||
            cp == 0x231A || cp == 0x231B ||
            cp == 0x2329 || cp == 0x232A ||
            cp in 0x23E9..0x23EC || cp == 0x23F0 || cp == 0x23F3 ||
            cp == 0x25FD || cp == 0x25FE ||
            cp == 0x2614 || cp == 0x2615 ||
            cp in 0x2648..0x2653 ||
            cp == 0x267F || cp == 0x2693 || cp == 0x26A1 ||
            cp == 0x26AA || cp == 0x26AB ||
            cp == 0x26BD || cp == 0x26BE ||
            cp == 0x26C4 || cp == 0x26C5 ||
            cp == 0x26CE || cp == 0x26D4 || cp == 0x26EA ||
            cp == 0x26F2 || cp == 0x26F3 || cp == 0x26F5 || cp == 0x26FA || cp == 0x26FD ||
            cp == 0x2705 || cp == 0x270A || cp == 0x270B || cp == 0x2728 ||
            cp == 0x274C || cp == 0x274E ||
            cp in 0x2753..0x2755 || cp == 0x2757 ||
            cp in 0x2795..0x2797 || cp == 0x27B0 || cp == 0x27BF ||
            cp == 0x2B1B || cp == 0x2B1C || cp == 0x2B50 || cp == 0x2B55 ||
            cp in 0x2E80..0x303E ||
            cp in 0x3040..0x4DBF ||
            cp in 0x4E00..0xA4CF ||
            cp in 0xAC00..0xD7A3 ||
            cp in 0xF900..0xFAFF ||
            cp in 0xFE10..0xFE19 ||
            cp in 0xFE30..0xFE6F ||
            cp in 0xFF00..0xFF60 ||
            cp in 0xFFE0..0xFFE6 ||
            cp == 0x1F004 || cp == 0x1F0CF || cp == 0x1F18E ||
            cp in 0x1F191..0x1F19A ||
            cp in 0x1F201..0x1F251 ||
            cp in 0x1F300..0x1F9FF ||
            cp in 0x1FA70..0x1FAFF ||
            cp in 0x20000..0x3FFFD
        )

private const val BMP_TAG_ZERO: Byte = 0
private const val BMP_TAG_W1: Byte = 1
private const val BMP_TAG_W2: Byte = 2
private const val BMP_TAG_SPECIAL: Byte = 3

/**
 * 64 KB O(1) BMP display-width & grapheme-safety lookup table:
 * - `1` / `2`: non-extending width-1 / width-2 BMP code point (ASCII, box-drawing, symbols, CJK, Hangul)
 * - `0`: zero-width / combining / control character
 * - `3`: ESC, tab, surrogates, or ZWJ requiring slow-path inspection
 */
private val BMP_WIDTH_TAG: ByteArray = ByteArray(65536) { cp ->
    when {
        cp == 0x1B || cp == '\t'.code || cp == 0x200D || cp in 0xD800..0xDFFF -> BMP_TAG_SPECIAL
        cp < 0x20 || cp in 0x7F..0x9F || isZeroWidthCodePoint(cp) -> BMP_TAG_ZERO
        isWideCodePoint(cp) -> BMP_TAG_W2
        else -> BMP_TAG_W1
    }
}

/**
 * Returns the UTF-16 start offset of the grapheme cluster immediately preceding [offset] in [str].
 * Fast-paths ASCII in O(1) without scanning from index 0.
 */
public fun prevGraphemeStart(str: String, offset: Int): Int {
    val clamped = offset.coerceIn(0, str.length)
    if (clamped <= 0) return 0
    val prevChar = str[clamped - 1]
    if (prevChar.code in 0x00..0x7F && (clamped < 2 || str[clamped - 2].code in 0x00..0x7F)) {
        return clamped - 1
    }
    // Fast O(1) boundary for ordinary BMP non-extending characters (e.g. CJK ideographs, Hiragana/Katakana)
    if (!prevChar.isSurrogate() && !isGraphemeExtend(prevChar.code) && prevChar.code != 0x200D) {
        if (clamped < 2) return 0
        val before = str[clamped - 2]
        if (!before.isSurrogate() && before.code != 0x200D) {
            return clamped - 1
        }
    }
    // Walk back to the nearest guaranteed grapheme break (ASCII or non-extending BMP non-ZWJ boundary)
    var pos = clamped - 1
    var steps = 0
    while (pos > 0 && steps < 64) {
        val c = str[pos]
        if (!c.isSurrogate() && !isGraphemeExtend(c.code) && c.code != 0x200D) {
            val prev = str[pos - 1]
            if (!prev.isSurrogate() && prev.code != 0x200D) {
                break
            }
        }
        pos--
        steps++
    }
    if (pos > 0 && str[pos].isLowSurrogate()) pos--
    if (steps >= 64 && pos > 0 && str[pos].code >= 0x80) pos = 0
    var lastStart = pos
    while (pos < clamped) {
        lastStart = pos
        val next = nextGraphemeEnd(str, pos)
        if (next <= pos) break
        pos = next
    }
    return lastStart
}

internal fun readCodePoint(str: String, index: Int): Pair<Int, Int> {
    val c1 = str[index]
    if (c1.isHighSurrogate() && index + 1 < str.length) {
        val c2 = str[index + 1]
        if (c2.isLowSurrogate()) {
            val cp = 0x10000 + ((c1.code - 0xD800) shl 10) + (c2.code - 0xDC00)
            return cp to 2
        }
    }
    return c1.code to 1
}

internal fun codePointStep(str: String, index: Int): Int =
    if (str[index].isHighSurrogate() && index + 1 < str.length && str[index + 1].isLowSurrogate()) 2 else 1

internal fun codePointAt(str: String, index: Int): Int {
    val c1 = str[index]
    if (c1.isHighSurrogate() && index + 1 < str.length) {
        val c2 = str[index + 1]
        if (c2.isLowSurrogate()) {
            return 0x10000 + ((c1.code - 0xD800) shl 10) + (c2.code - 0xDC00)
        }
    }
    return c1.code
}

/**
 * Computes visible terminal column width of [str], ignoring ANSI CSI/OSC/APC escape sequences.
 * Uses a zero-allocation ASCII fast path for common printable text.
 */
public fun visibleWidth(str: String): Int {
    val len = str.length
    if (len == 0) return 0
    val table = BMP_WIDTH_TAG
    var width = 0
    var i = 0
    while (i < len) {
        val c = str[i]
        val tag = table[c.code]
        if (tag == BMP_TAG_W1 || tag == BMP_TAG_W2) {
            if (i + 1 >= len) {
                width += tag.toInt()
                break
            }
            val nextC = str[i + 1]
            val nextTag = table[nextC.code]
            if (nextTag == BMP_TAG_W1 || nextTag == BMP_TAG_W2 || nextC == '\u001B') {
                width += tag.toInt()
                i++
                continue
            }
            val nextEnd = nextGraphemeEnd(str, i)
            width += graphemeWidth(str, i, nextEnd)
            i = nextEnd
            continue
        }
        if (c == '\u001B') {
            val ansiLen = ansiCodeLength(str, i)
            i += if (ansiLen > 0) ansiLen else 1
            continue
        }
        if (c == '\t') {
            width += 3
            i++
            continue
        }
        if (tag == BMP_TAG_ZERO) {
            i++
            continue
        }
        val nextEnd = nextGraphemeEnd(str, i)
        width += graphemeWidth(str, i, nextEnd)
        i = nextEnd
    }
    return width
}

/**
 * Tracks active ANSI SGR formatting and OSC 8 hyperlinks across wrapped or sliced lines.
 */
public class AnsiCodeTracker {
    private var bold = false
    private var dim = false
    private var italic = false
    private var underline = false
    private var blink = false
    private var inverse = false
    private var hidden = false
    private var strikethrough = false
    // Color mode: 0 = none, 1 = basic SGR code, 2 = 256-color index, 3 = 24-bit RGB packed
    private var fgMode = 0
    private var fgVal = 0
    private var bgMode = 0
    private var bgVal = 0
    private var hyperlinkOpen: String? = null
    private var parsePos = 0

    public val hasActiveStyles: Boolean
        get() = bold || dim || italic || underline || blink || inverse || hidden || strikethrough ||
            fgMode != 0 || bgMode != 0 || hyperlinkOpen != null

    public fun process(code: String) {
        val len = code.length
        if (len < 3) return
        val firstLen = if (code[0] == '\u001B') ansiCodeLength(code, 0) else 0
        if (firstLen == len) {
            processSlice(code, 0, len)
            return
        }
        var i = 0
        while (i < len) {
            if (code[i] == '\u001B') {
                val seqLen = ansiCodeLength(code, i)
                if (seqLen > 0 && i + seqLen <= len) {
                    processSlice(code, i, i + seqLen)
                    i += seqLen
                    continue
                }
            }
            i++
        }
    }

    private fun nextSgrParam(str: String, bodyEnd: Int): Int {
        var pos = parsePos
        if (pos >= bodyEnd) return -1
        var value = 0
        var hasDigit = false
        while (pos < bodyEnd) {
            val ch = str[pos]
            if (ch == ';') {
                pos++
                break
            }
            if (ch == ':') {
                // Skip remaining colon sub-parameters within this semicolon group so e.g. `4:3`
                // returns primary `4` instead of concatenating into `43` (yellow background).
                while (pos < bodyEnd && str[pos] != ';') pos++
                if (pos < bodyEnd && str[pos] == ';') pos++
                break
            }
            if (ch in '0'..'9') {
                value = value * 10 + (ch - '0')
                hasDigit = true
            }
            pos++
        }
        parsePos = pos
        return if (hasDigit) value else 0
    }

    private fun parseColonSubInt(str: String, start: Int, end: Int): Int {
        if (start >= end) return -1
        var v = 0
        var i = start
        while (i < end) {
            val ch = str[i]
            if (ch !in '0'..'9') return -1
            v = v * 10 + (ch - '0')
            i++
        }
        return v
    }

    private fun processColonSgrGroup(str: String, grpStart: Int, grpEnd: Int) {
        val c1 = str.indexOf(':', grpStart)
        if (c1 < 0 || c1 >= grpEnd) return
        val primary = parseColonSubInt(str, grpStart, c1)
        when (primary) {
            4 -> {
                // Underline styles: 4:0 = off, 4:1..5 = underline variants
                val c2 = str.indexOf(':', c1 + 1).let { if (it in (c1 + 1) until grpEnd) it else grpEnd }
                val sub = parseColonSubInt(str, c1 + 1, c2)
                underline = sub != 0
            }
            38, 48 -> {
                // ITU T.416 colon colors: `38:5:idx`, `38:2:r:g:b`, or `38:2:cs:r:g:b`
                val subs = IntArray(6) { -1 }
                var count = 0
                var s = c1 + 1
                while (s <= grpEnd && count < subs.size) {
                    val nextC = str.indexOf(':', s).let { if (it in s until grpEnd) it else grpEnd }
                    subs[count++] = parseColonSubInt(str, s, nextC)
                    if (nextC >= grpEnd) break
                    s = nextC + 1
                }
                val mode = subs[0]
                if (mode == 5 && count >= 2 && subs[1] >= 0) {
                    if (primary == 38) { fgMode = 2; fgVal = subs[1] } else { bgMode = 2; bgVal = subs[1] }
                } else if (mode == 2) {
                    val r: Int
                    val g: Int
                    val b: Int
                    if (count >= 5) {
                        // 38:2:colorspace:r:g:b (colorspace may be empty -> -1)
                        r = subs[2]; g = subs[3]; b = subs[4]
                    } else if (count >= 4) {
                        // 38:2:r:g:b
                        r = subs[1]; g = subs[2]; b = subs[3]
                    } else {
                        r = -1; g = -1; b = -1
                    }
                    if (r >= 0 && g >= 0 && b >= 0) {
                        val packed = ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)
                        if (primary == 38) { fgMode = 3; fgVal = packed } else { bgMode = 3; bgVal = packed }
                    }
                }
            }
        }
    }

    internal fun processSlice(str: String, start: Int, end: Int) {
        val len = end - start
        if (len < 3 || str[start] != '\u001B') return
        if (str[start + 1] == ']') {
            if (len >= 5 && str[start + 2] == '8' && str[start + 3] == ';') {
                // OSC 8 format: ESC ] 8 ; params ; URI (BEL | ESC \)
                // Empty URI after the second ';' closes the hyperlink even when params (e.g. id=1) are present.
                val termStart = if (str[end - 1] == '\u0007') end - 1 else end - 2
                var secondSemi = -1
                var p = start + 4
                while (p < termStart) {
                    if (str[p] == ';') {
                        secondSemi = p
                        break
                    }
                    p++
                }
                val emptyLink = secondSemi >= 0 && (secondSemi + 1 == termStart)
                hyperlinkOpen = if (emptyLink) null else str.substring(start, end)
            }
            return
        }
        if (str[start + 1] != '[' || str[end - 1] != 'm') return

        val bodyStart = start + 2
        val bodyEnd = end - 1
        if (bodyStart == bodyEnd || (bodyEnd - bodyStart == 1 && str[bodyStart] == '0')) {
            resetSgr()
            return
        }
        // Reject private/intermediate CSI ...m sequences (e.g., XTMODKEYS `\x1b[>4;2m`, `\x1b[?4m`)
        for (k in bodyStart until bodyEnd) {
            val ch = str[k]
            if (ch !in '0'..'9' && ch != ';' && ch != ':') return
        }

        val trailingEmptyReset = str[bodyEnd - 1] == ';'
        parsePos = bodyStart
        while (parsePos < bodyEnd) {
            val grpStart = parsePos
            var colonPos = -1
            var scan = grpStart
            while (scan < bodyEnd && str[scan] != ';') {
                if (str[scan] == ':' && colonPos < 0) colonPos = scan
                scan++
            }
            if (colonPos >= 0) {
                processColonSgrGroup(str, grpStart, scan)
                parsePos = if (scan < bodyEnd) scan + 1 else bodyEnd
                continue
            }
            val p = nextSgrParam(str, bodyEnd)
            if (p < 0) break
            when (p) {
                0 -> resetSgr()
                1 -> bold = true
                2 -> dim = true
                3 -> italic = true
                4 -> underline = true
                5 -> blink = true
                7 -> inverse = true
                8 -> hidden = true
                9 -> strikethrough = true
                22 -> { bold = false; dim = false }
                23 -> italic = false
                24 -> underline = false
                25 -> blink = false
                27 -> inverse = false
                28 -> hidden = false
                29 -> strikethrough = false
                in 30..37, in 90..97 -> { fgMode = 1; fgVal = p }
                39 -> { fgMode = 0; fgVal = 0 }
                in 40..47, in 100..107 -> { bgMode = 1; bgVal = p }
                49 -> { bgMode = 0; bgVal = 0 }
                58 -> {
                    // Semicolon underline color (`58;5;n` / `58;2;r;g;b`): consume sub-args cleanly
                    val mode = nextSgrParam(str, bodyEnd)
                    if (mode == 5) {
                        nextSgrParam(str, bodyEnd)
                    } else if (mode == 2) {
                        nextSgrParam(str, bodyEnd)
                        nextSgrParam(str, bodyEnd)
                        nextSgrParam(str, bodyEnd)
                    }
                }
                38 -> {
                    val mode = nextSgrParam(str, bodyEnd)
                    if (mode == 5) {
                        val idxColor = nextSgrParam(str, bodyEnd)
                        if (idxColor >= 0) { fgMode = 2; fgVal = idxColor }
                    } else if (mode == 2) {
                        val r = nextSgrParam(str, bodyEnd)
                        val g = nextSgrParam(str, bodyEnd)
                        val b = nextSgrParam(str, bodyEnd)
                        if (r >= 0 && g >= 0 && b >= 0) {
                            fgMode = 3
                            fgVal = ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)
                        }
                    }
                }
                48 -> {
                    val mode = nextSgrParam(str, bodyEnd)
                    if (mode == 5) {
                        val idxColor = nextSgrParam(str, bodyEnd)
                        if (idxColor >= 0) { bgMode = 2; bgVal = idxColor }
                    } else if (mode == 2) {
                        val r = nextSgrParam(str, bodyEnd)
                        val g = nextSgrParam(str, bodyEnd)
                        val b = nextSgrParam(str, bodyEnd)
                        if (r >= 0 && g >= 0 && b >= 0) {
                            bgMode = 3
                            bgVal = ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)
                        }
                    }
                }
            }
        }
        if (trailingEmptyReset) resetSgr()
    }

    public fun getActiveCodes(): String {
        if (!hasActiveStyles) return ""
        val hasSgr = bold || dim || italic || underline || blink || inverse || hidden || strikethrough ||
            fgMode != 0 || bgMode != 0
        return buildString(32) {
            if (hasSgr) {
                append("\u001B[")
                var first = true
                fun sep() {
                    if (first) first = false else append(';')
                }
                if (bold) { sep(); append('1') }
                if (dim) { sep(); append('2') }
                if (italic) { sep(); append('3') }
                if (underline) { sep(); append('4') }
                if (blink) { sep(); append('5') }
                if (inverse) { sep(); append('7') }
                if (hidden) { sep(); append('8') }
                if (strikethrough) { sep(); append('9') }
                when (fgMode) {
                    1 -> { sep(); append(fgVal) }
                    2 -> { sep(); append("38;5;"); append(fgVal) }
                    3 -> {
                        sep(); append("38;2;")
                        append((fgVal ushr 16) and 0xFF).append(';')
                        append((fgVal ushr 8) and 0xFF).append(';')
                        append(fgVal and 0xFF)
                    }
                }
                when (bgMode) {
                    1 -> { sep(); append(bgVal) }
                    2 -> { sep(); append("48;5;"); append(bgVal) }
                    3 -> {
                        sep(); append("48;2;")
                        append((bgVal ushr 16) and 0xFF).append(';')
                        append((bgVal ushr 8) and 0xFF).append(';')
                        append(bgVal and 0xFF)
                    }
                }
                append('m')
            }
            hyperlinkOpen?.let(::append)
        }
    }

    public fun getLineEndReset(): String {
        if (!underline && !strikethrough && hyperlinkOpen == null) return ""
        return buildString {
            if (underline) append("\u001B[24m")
            if (strikethrough) append("\u001B[29m")
            if (hyperlinkOpen != null) append("\u001B]8;;\u0007")
        }
    }

    public fun reset() {
        resetSgr()
        hyperlinkOpen = null
    }

    private fun resetSgr() {
        bold = false
        dim = false
        italic = false
        underline = false
        blink = false
        inverse = false
        hidden = false
        strikethrough = false
        fgMode = 0
        fgVal = 0
        bgMode = 0
        bgVal = 0
    }
}

/**
 * Word-wraps [text] to fit within [width] display columns while preserving active ANSI codes
 * across line breaks and allowing breaks around CJK wide characters.
 */
public fun wrapTextWithAnsi(text: String, width: Int): List<String> {
    if (width <= 0) return listOf("")
    if ('\r' !in text && '\n' !in text) {
        if (visibleWidth(text) <= width) {
            if ('\u001B' !in text || !mayNeedLineEndReset(text)) return listOf(text)
            val tracker = AnsiCodeTracker()
            updateTrackerSlice(text, 0, text.length, tracker)
            val endReset = tracker.getLineEndReset()
            return listOf(if (endReset.isEmpty()) text else text + endReset)
        }
        val tracker = AnsiCodeTracker()
        val result = ArrayList<String>(4)
        wrapSingleLineInto(text, width, tracker, result)
        return result
    }
    val normalized = if ('\r' in text) text.replace("\r\n", "\n").replace("\r", "\n") else text
    val tracker = AnsiCodeTracker()
    val result = ArrayList<String>(8)

    var lineStart = 0
    while (lineStart <= normalized.length) {
        val nl = normalized.indexOf('\n', lineStart)
        val rawLine = if (nl < 0) normalized.substring(lineStart) else normalized.substring(lineStart, nl)
        if (rawLine.isEmpty()) {
            val active = tracker.getActiveCodes()
            val endReset = tracker.getLineEndReset()
            result += if (endReset.isEmpty()) active else active + endReset
        } else if (visibleWidth(rawLine) <= width) {
            val active = tracker.getActiveCodes()
            if ('\u001B' in rawLine) updateTrackerSlice(rawLine, 0, rawLine.length, tracker)
            val endReset = tracker.getLineEndReset()
            result += when {
                active.isEmpty() && endReset.isEmpty() -> rawLine
                active.isEmpty() -> rawLine + endReset
                endReset.isEmpty() -> active + rawLine
                else -> active + rawLine + endReset
            }
        } else {
            wrapSingleLineInto(rawLine, width, tracker, result)
        }
        if (nl < 0) break
        lineStart = nl + 1
    }
    return result
}

/**
 * Fast O(N) scan checking whether [text] can possibly leave underline (`4m`), strikethrough (`9m`),
 * or an OSC 8 hyperlink (`\x1b]8;`) open at line end. Avoids allocating an [AnsiCodeTracker] on
 * common color-only SGR lines (such as syntax-highlighted code).
 */
private fun mayNeedLineEndReset(text: String): Boolean {
    val len = text.length
    var i = text.indexOf('\u001B')
    while (i >= 0 && i + 1 < len) {
        val next = text[i + 1]
        if (next == ']') {
            if (i + 3 < len && text[i + 2] == '8' && text[i + 3] == ';') return true
        } else if (next == '[') {
            // Look for SGR parameter '4' or '9' inside ESC [ ... m (not part of 38/48/39/49/24/29/256 color params)
            var j = i + 2
            var param = 0
            var hasDigits = false
            var skipColorArgs = 0
            while (j < len) {
                val c = text[j]
                if (c in '0'..'9') {
                    param = param * 10 + (c.code - '0'.code)
                    hasDigits = true
                    j++
                    continue
                }
                if (c == ':') {
                    // Colon SGR sub-parameters (e.g. `4:3` curly underline, `38:2::r:g:b`, `58:5:n`)
                    if (hasDigits && skipColorArgs == 0 && (param == 4 || param == 9)) {
                        return true
                    }
                    // Skip remaining colon sub-params in this semicolon group
                    while (j < len && text[j] != ';' && text[j] != 'm' && text[j].code !in 0x40..0x7E) j++
                    param = 0
                    hasDigits = false
                    if (j < len && text[j] == ';') {
                        j++
                        continue
                    }
                    break
                }
                if (c == ';' || c == 'm') {
                    if (hasDigits) {
                        if (skipColorArgs > 0) {
                            skipColorArgs--
                        } else if (param == 38 || param == 48 || param == 58) {
                            // 38;5;n (2 args) or 38;2;r;g;b (4 args): peek next param
                            skipColorArgs = if (c == ';' && j + 1 < len && text[j + 1] == '2') 4 else 2
                        } else if (param == 4 || param == 9) {
                            return true
                        }
                    }
                    param = 0
                    hasDigits = false
                    if (c == 'm') break
                    j++
                    continue
                }
                if (c.code in 0x40..0x7E) break
                j++
            }
        }
        i = text.indexOf('\u001B', i + 1)
    }
    return false
}

internal class WrappedLineWithStarts(
    val lines: List<String>,
    val lineStarts: IntArray,
)

/**
 * Wraps a single newline-free [line] at [width] using the exact same rules as [wrapTextWithAnsi],
 * while also recording the exact character start offset in [line] for each produced wrapped row
 * (`-1` if a row started mid-token or without a clean token boundary).
 */
internal fun wrapSingleLineWithStarts(line: String, width: Int): WrappedLineWithStarts {
    val safeW = width.coerceAtLeast(1)
    if (line.isEmpty()) return WrappedLineWithStarts(listOf(""), intArrayOf(0))
    if (visibleWidth(line) <= safeW) {
        val outLine = if (mayNeedLineEndReset(line)) {
            val tracker = AnsiCodeTracker()
            updateTrackerSlice(line, 0, line.length, tracker)
            val reset = tracker.getLineEndReset()
            if (reset.isEmpty()) line else line + reset
        } else {
            line
        }
        return WrappedLineWithStarts(listOf(outLine), intArrayOf(0))
    }
    val out = ArrayList<String>(8)
    val starts = ArrayList<Int>(8)
    wrapSingleLineInto(line, safeW, AnsiCodeTracker(), out, starts)
    return WrappedLineWithStarts(out, IntArray(starts.size) { starts[it] })
}

private fun wrapSingleLineInto(
    line: String,
    width: Int,
    tracker: AnsiCodeTracker,
    out: MutableList<String>,
    lineStarts: MutableList<Int>? = null,
) {
    val curLine = StringBuilder(line.length + 16)
    val initialActive = tracker.getActiveCodes()
    if (initialActive.isNotEmpty()) curLine.append(initialActive)
    var lineWidth = 0
    var curLineHasStart = false
    if (lineStarts != null) {
        lineStarts.add(0)
        curLineHasStart = true
    }

    fun finishLine() {
        val lineReset = tracker.getLineEndReset()
        if (lineReset.isNotEmpty()) curLine.append(lineReset)
        out += curLine.toString()
        curLine.clear()
        val active = tracker.getActiveCodes()
        if (active.isNotEmpty()) curLine.append(active)
        lineWidth = 0
        curLineHasStart = false
    }

    var i = 0
    val len = line.length
    while (i < len) {
        // Stream one token slice [tokStart, tokEnd) directly from `line` without allocating WrapToken/String per word or CJK char
        val tokStart = i
        var tokWidth = 0
        var tokHasNonSpace = false
        var tokHasAnsi = false
        // kind: 0 = undecided, 1 = spaces, 2 = word
        var tokKind = 0

        while (i < len) {
            val c = line[i]
            val code = c.code
            if (code in 0x20..0x7E && (i + 1 >= len || line[i + 1].code in 0x20..0x7E || line[i + 1] == '\u001B')) {
                if (c == ' ') {
                    if (tokKind == 2) break
                    tokKind = 1
                    tokWidth++
                    i++
                } else {
                    if (tokKind == 1) break
                    tokKind = 2
                    tokWidth++
                    tokHasNonSpace = true
                    i++
                }
                continue
            }
            if (c == '\u001B') {
                val ansiLen = ansiCodeLength(line, i)
                if (ansiLen > 0) {
                    tokHasAnsi = true
                    i += ansiLen
                    continue
                }
            }
            val nextEnd = nextGraphemeEnd(line, i)
            val cw = if (nextEnd == i + 1 && code in 0x20..0x7E) 1 else graphemeWidth(line, i, nextEnd)

            if (cw == 2) {
                if (tokKind != 0) break
                tokWidth += cw
                tokHasNonSpace = true
                i = nextEnd
                break
            } else if (c == ' ' && nextEnd == i + 1) {
                if (tokKind == 2) break
                tokKind = 1
                tokWidth += cw
                i = nextEnd
            } else {
                if (tokKind == 1) break
                tokKind = 2
                tokWidth += cw
                if (c != '\t') tokHasNonSpace = true
                i = nextEnd
            }
        }
        val tokEnd = i
        if (tokEnd == tokStart) continue

        if (tokWidth > width) {
            if (lineWidth > 0) finishLine()
            var ti = tokStart
            while (ti < tokEnd) {
                if (line[ti] == '\u001B') {
                    val ansiLen = ansiCodeLength(line, ti)
                    if (ansiLen > 0 && ti + ansiLen <= tokEnd) {
                        tracker.processSlice(line, ti, ti + ansiLen)
                        curLine.append(line, ti, ti + ansiLen)
                        ti += ansiLen
                        continue
                    }
                }
                val nextEnd = nextGraphemeEnd(line, ti).coerceAtMost(tokEnd)
                val cw = if (nextEnd == ti + 1 && line[ti].code in 0x20..0x7E) 1 else graphemeWidth(line, ti, nextEnd)
                if (lineWidth + cw > width && lineWidth > 0) {
                    finishLine()
                }
                if (lineStarts != null && !curLineHasStart) {
                    lineStarts.add(-1) // mid-word split: do not treat as clean word-boundary commit point
                    curLineHasStart = true
                }
                curLine.append(line, ti, nextEnd)
                lineWidth += cw
                ti = nextEnd
            }
            continue
        }

        if (lineWidth + tokWidth > width && lineWidth > 0) {
            finishLine()
            if (!tokHasNonSpace) {
                if (tokHasAnsi) {
                    updateTrackerSlice(line, tokStart, tokEnd, tracker)
                    curLine.clear()
                    val active = tracker.getActiveCodes()
                    if (active.isNotEmpty()) curLine.append(active)
                }
                continue
            }
        }
        if (lineStarts != null && !curLineHasStart) {
            // Only record clean non-space token starts (when active ANSI state is empty) as safe commit points
            val safeOffset = if (tokHasNonSpace && tracker.getActiveCodes().isEmpty()) tokStart else -1
            lineStarts.add(safeOffset)
            curLineHasStart = true
        }
        if (tokHasAnsi) updateTrackerSlice(line, tokStart, tokEnd, tracker)
        curLine.append(line, tokStart, tokEnd)
        lineWidth += tokWidth
    }

    val endReset = tracker.getLineEndReset()
    if (endReset.isNotEmpty()) curLine.append(endReset)
    if (lineStarts != null && !curLineHasStart) {
        lineStarts.add(-1)
    }
    out += curLine.toString()
}

private fun updateTrackerSlice(str: String, start: Int, end: Int, tracker: AnsiCodeTracker) {
    var i = start
    while (i < end) {
        if (str[i] == '\u001B') {
            val ansiLen = ansiCodeLength(str, i)
            if (ansiLen > 0 && i + ansiLen <= end) {
                tracker.processSlice(str, i, i + ansiLen)
                i += ansiLen
                continue
            }
        }
        i++
    }
}

/**
 * Truncates [text] to fit within [maxWidth] columns, appending [ellipsis] if truncated,
 * and optionally padding to exact [maxWidth] with spaces.
 */
public fun truncateToWidth(
    text: String,
    maxWidth: Int,
    ellipsis: String = "…",
    pad: Boolean = false,
): String {
    if (maxWidth <= 0) return ""
    val len = text.length
    if (len == 0) return if (pad) " ".repeat(maxWidth) else ""

    val rawEllipsisWidth = if (ellipsis.isEmpty()) 0 else visibleWidth(ellipsis)
    val effectiveEllipsis = if (rawEllipsisWidth <= maxWidth) ellipsis else ""
    val ellipsisWidth = if (rawEllipsisWidth <= maxWidth) rawEllipsisWidth else 0
    val budget = (maxWidth - ellipsisWidth).coerceAtLeast(0)

    val table = BMP_WIDTH_TAG
    var totalWidth = 0
    var cutIdx = -1
    var widthAtCut = 0
    var hasAnsi = false
    var hasAnsiBeforeCut = false
    var i = 0
    while (i < len) {
        val c = text[i]
        val tag = table[c.code]
        val nextEnd: Int
        val cw: Int
        if (tag == BMP_TAG_W1 || tag == BMP_TAG_W2) {
            if (i + 1 >= len) {
                nextEnd = i + 1
                cw = tag.toInt()
            } else {
                val nextC = text[i + 1]
                val nextTag = table[nextC.code]
                if (nextTag == BMP_TAG_W1 || nextTag == BMP_TAG_W2 || nextC == '\u001B') {
                    nextEnd = i + 1
                    cw = tag.toInt()
                } else {
                    nextEnd = nextGraphemeEnd(text, i)
                    cw = graphemeWidth(text, i, nextEnd)
                }
            }
        } else if (c == '\u001B') {
            val ansiLen = ansiCodeLength(text, i)
            if (ansiLen > 0) {
                hasAnsi = true
                i += ansiLen
                continue
            }
            nextEnd = i + 1
            cw = 0
        } else if (tag == BMP_TAG_ZERO) {
            nextEnd = i + 1
            cw = 0
        } else {
            nextEnd = nextGraphemeEnd(text, i)
            cw = graphemeWidth(text, i, nextEnd)
        }
        if (cutIdx < 0 && totalWidth + cw > budget) {
            cutIdx = i
            widthAtCut = totalWidth
            hasAnsiBeforeCut = hasAnsi
        }
        totalWidth += cw
        if (totalWidth > maxWidth) {
            val sb = StringBuilder(cutIdx + ellipsis.length + 16)
            if (cutIdx > 0) {
                val prefix = text.substring(0, cutIdx)
                // Prevent orphaned FAKE_CURSOR_START if truncation split a fake-cursor span
                val lastFcStart = prefix.lastIndexOf(FAKE_CURSOR_START)
                if (lastFcStart >= 0 && prefix.indexOf(FAKE_CURSOR_END, lastFcStart) < 0) {
                    sb.append(prefix, 0, lastFcStart)
                    sb.append(prefix, lastFcStart + FAKE_CURSOR_START.length, prefix.length)
                } else {
                    sb.append(prefix)
                }
            }
            if (hasAnsiBeforeCut) sb.append(SEGMENT_RESET)
            val addedEllipsisW = if (effectiveEllipsis.isNotEmpty()) {
                sb.append(effectiveEllipsis)
                ellipsisWidth
            } else {
                0
            }
            if (pad) {
                val padCount = maxWidth - (widthAtCut + addedEllipsisW)
                if (padCount > 0) sb.append(" ".repeat(padCount))
            }
            return sb.toString()
        }
        i = nextEnd
    }
    return if (pad && totalWidth < maxWidth) text + " ".repeat(maxWidth - totalWidth) else text
}

public fun padToWidth(text: String, width: Int): String {
    val w = visibleWidth(text)
    return if (w >= width) text else text + " ".repeat(width - w)
}

/**
 * Extracts a horizontal slice `[startCol, startCol + length)` preserving ANSI styles active before [startCol].
 */
public fun sliceByColumn(
    line: String,
    startCol: Int,
    length: Int,
    strict: Boolean = false,
): String {
    if (length <= 0 || line.isEmpty()) return ""
    val endCol = startCol + length
    val tracker = AnsiCodeTracker()
    val out = StringBuilder()
    var col = 0
    var started = false
    var i = 0
    val len = line.length
    while (i < len) {
        val c = line[i]
        val code = c.code
        val nextEnd: Int
        val cw: Int
        if (code in 0x20..0x7E && (i + 1 >= len || line[i + 1].code in 0x20..0x7E || line[i + 1] == '\u001B')) {
            nextEnd = i + 1
            cw = 1
        } else if (c == '\u001B') {
            val ansiLen = ansiCodeLength(line, i)
            if (ansiLen > 0) {
                val isApc = i + 1 < len && line[i + 1] == '_'
                if (!isApc) tracker.processSlice(line, i, i + ansiLen)
                if (started) out.append(line, i, i + ansiLen)
                i += ansiLen
                continue
            }
            nextEnd = i + 1
            cw = 0
        } else {
            nextEnd = nextGraphemeEnd(line, i)
            cw = if (nextEnd == i + 1 && code in 0x20..0x7E) 1 else graphemeWidth(line, i, nextEnd)
        }
        if (col >= endCol) break
        if (col + cw > startCol) {
            if (!started) {
                started = true
                val active = tracker.getActiveCodes()
                if (active.isNotEmpty()) out.append(active)
            }
            if (strict && col + cw > endCol) {
                break
            }
            if (col < startCol && cw == 2) {
                out.append(' ')
            } else {
                out.append(line, i, nextEnd)
            }
        }
        col += cw
        i = nextEnd
    }
    if (started) {
        val endReset = tracker.getLineEndReset()
        if (endReset.isNotEmpty()) out.append(endReset)
    }
    return out.toString()
}

public data class LineSegments(
    val before: String,
    val after: String,
)

/**
 * True single-pass slicer for overlay compositing: returns prefix `[0, beforeEnd)` and suffix
 * `[afterStart, afterStart + afterLen)` with inherited ANSI formatting.
 */
public fun extractSegments(
    line: String,
    beforeEnd: Int,
    afterStart: Int,
    afterLen: Int,
): LineSegments {
    val wantBefore = beforeEnd > 0
    val wantAfter = afterLen > 0
    if ((!wantBefore && !wantAfter) || line.isEmpty()) {
        return LineSegments(before = "", after = "")
    }
    val afterEnd = if (wantAfter) afterStart + afterLen else 0
    val stopCol = maxOf(if (wantBefore) beforeEnd else 0, afterEnd)

    val tracker = AnsiCodeTracker()
    val beforeSb = if (wantBefore) StringBuilder(beforeEnd + 16) else null
    val afterSb = if (wantAfter) StringBuilder(afterLen + 16) else null
    var col = 0
    var beforeStarted = false
    var afterStarted = false
    var i = 0
    val len = line.length

    while (i < len) {
        val c = line[i]
        val code = c.code
        val nextEnd: Int
        val cw: Int
        if (code in 0x20..0x7E && (i + 1 >= len || line[i + 1].code in 0x20..0x7E || line[i + 1] == '\u001B')) {
            if (col >= stopCol) break
            nextEnd = i + 1
            cw = 1
        } else if (c == '\u001B') {
            val ansiLen = ansiCodeLength(line, i)
            if (ansiLen > 0) {
                val isApc = i + 1 < len && line[i + 1] == '_'
                if (!isApc) {
                    tracker.processSlice(line, i, i + ansiLen)
                    if (beforeSb != null && beforeStarted && col < beforeEnd) {
                        beforeSb.append(line, i, i + ansiLen)
                    }
                    if (afterSb != null && afterStarted && col < afterEnd) {
                        afterSb.append(line, i, i + ansiLen)
                    }
                }
                i += ansiLen
                continue
            }
            if (col >= stopCol) break
            nextEnd = i + 1
            cw = 0
        } else {
            if (col >= stopCol) break
            nextEnd = nextGraphemeEnd(line, i)
            cw = if (nextEnd == i + 1 && code in 0x20..0x7E) 1 else graphemeWidth(line, i, nextEnd)
        }

        if (beforeSb != null && col < beforeEnd && col + cw <= beforeEnd) {
            if (!beforeStarted) {
                beforeStarted = true
                val active = tracker.getActiveCodes()
                if (active.isNotEmpty()) beforeSb.append(active)
            }
            beforeSb.append(line, i, nextEnd)
        }
        if (afterSb != null && col < afterEnd && col + cw > afterStart) {
            if (!afterStarted) {
                afterStarted = true
                val active = tracker.getActiveCodes()
                if (active.isNotEmpty()) afterSb.append(active)
            }
            if (col + cw <= afterEnd) {
                if (col < afterStart && cw == 2) {
                    afterSb.append(' ')
                } else {
                    afterSb.append(line, i, nextEnd)
                }
            }
        }
        col += cw
        i = nextEnd
    }

    return LineSegments(
        before = beforeSb?.toString().orEmpty(),
        after = afterSb?.toString().orEmpty(),
    )
}

/**
 * Composites [overlayLine] onto [baseLine] at horizontal column [col] within [totalWidth].
 */
public fun compositeTuiLine(
    baseLine: String,
    overlayLine: String,
    col: Int,
    overlayWidth: Int,
    totalWidth: Int,
): String {
    val clampedCol = col.coerceIn(0, totalWidth)
    val availW = (totalWidth - clampedCol).coerceAtLeast(0)
    val targetOverlayW = overlayWidth.coerceIn(0, availW)
    val clippedOverlay = truncateToWidth(overlayLine, targetOverlayW, ellipsis = "", pad = true)
    val afterStart = clampedCol + targetOverlayW
    val afterLen = (totalWidth - afterStart).coerceAtLeast(0)
    val segs = extractSegments(baseLine, beforeEnd = clampedCol, afterStart = afterStart, afterLen = afterLen)
    val beforeGap = (clampedCol - visibleWidth(segs.before)).coerceAtLeast(0)
    return buildString(segs.before.length + beforeGap + clippedOverlay.length + segs.after.length + 24) {
        append(segs.before)
        append(SEGMENT_RESET)
        if (beforeGap > 0) append(" ".repeat(beforeGap))
        append(clippedOverlay)
        append(SEGMENT_RESET)
        append(segs.after)
    }
}

/**
 * Applies [highlightStart]..[highlightEnd] (reverse-video by default) to the visible display column
 * range `[startCol, endColExclusive)` of [line] while preserving ANSI styles outside and inside the
 * selection and never shifting display column width or tearing wide characters.
 */
public fun highlightColumnRangeWithAnsi(
    line: String,
    startCol: Int,
    endColExclusive: Int,
    highlightStart: String = "\u001B[7m",
    highlightEnd: String = "\u001B[27m",
): String {
    if (line.isEmpty() || endColExclusive <= startCol) return line
    val safeStart = startCol.coerceAtLeast(0)
    val len = line.length
    val out = StringBuilder(len + highlightStart.length + highlightEnd.length + 16)
    var col = 0
    var inHighlight = false
    var i = 0

    while (i < len) {
        if (inHighlight && col >= endColExclusive) {
            out.append(highlightEnd)
            inHighlight = false
        }
        val c = line[i]
        if (c == '\u001B') {
            val ansiLen = ansiCodeLength(line, i)
            if (ansiLen > 0) {
                out.append(line, i, i + ansiLen)
                if (inHighlight && i + 1 < len && line[i + 1] == '[' && line[i + ansiLen - 1] == 'm') {
                    // Re-assert reverse highlight if an inline SGR reset cleared it mid-selection
                    if (sgrMayClearReverse(line, i + 2, i + ansiLen - 1)) {
                        out.append(highlightStart)
                    }
                }
                i += ansiLen
                continue
            }
        }
        val nextEnd: Int
        val cw: Int
        val code = c.code
        if (code in 0x20..0x7E && (i + 1 >= len || line[i + 1].code in 0x20..0x7E || line[i + 1] == '\u001B')) {
            nextEnd = i + 1
            cw = 1
        } else {
            nextEnd = nextGraphemeEnd(line, i)
            cw = if (nextEnd == i + 1 && code in 0x20..0x7E) 1 else graphemeWidth(line, i, nextEnd)
        }
        val cellEnd = col + cw
        val overlaps = cw > 0 && cellEnd > safeStart && col < endColExclusive
        if (overlaps && !inHighlight) {
            out.append(highlightStart)
            inHighlight = true
        } else if (!overlaps && inHighlight && col >= endColExclusive) {
            out.append(highlightEnd)
            inHighlight = false
        }
        out.append(line, i, nextEnd)
        col = cellEnd
        i = nextEnd
    }
    if (inHighlight) {
        out.append(highlightEnd)
    }
    return out.toString()
}

private fun sgrMayClearReverse(str: String, start: Int, end: Int): Boolean {
    if (start >= end) return true // ESC [ m == reset
    var param = 0
    var hasDigits = false
    var skipColorArgs = 0
    var i = start
    while (i <= end) {
        val ch = if (i < end) str[i] else ';'
        if (ch in '0'..'9') {
            param = param * 10 + (ch.code - '0'.code)
            hasDigits = true
        } else if (ch == ':') {
            while (i < end && str[i] != ';') i++
            param = 0
            hasDigits = false
        } else if (ch == ';') {
            if (!hasDigits) {
                if (skipColorArgs == 0) return true
                skipColorArgs--
            } else if (skipColorArgs > 0) {
                skipColorArgs--
            } else if (param == 38 || param == 48 || param == 58) {
                skipColorArgs = if (i + 1 < end && str[i + 1] == '2') 4 else 2
            } else if (param == 0 || param == 27) {
                return true
            }
            param = 0
            hasDigits = false
        }
        i++
    }
    return false
}

/**
 * Extracts plain text (stripped of ANSI escape sequences) overlapping display columns
 * `[startCol, endColExclusive)` from a rendered terminal row.
 */
public fun extractPlainColumnRange(
    line: String,
    startCol: Int,
    endColExclusive: Int,
): String {
    if (line.isEmpty() || endColExclusive <= startCol) return ""
    val safeStart = startCol.coerceAtLeast(0)
    val len = line.length
    val out = StringBuilder(minOf(len, (endColExclusive - safeStart).coerceAtLeast(0) * 2))
    var col = 0
    var i = 0
    while (i < len) {
        val c = line[i]
        if (c == '\u001B') {
            val ansiLen = ansiCodeLength(line, i)
            if (ansiLen > 0) {
                i += ansiLen
                continue
            }
        }
        val nextEnd: Int
        val cw: Int
        val code = c.code
        if (code in 0x20..0x7E && (i + 1 >= len || line[i + 1].code in 0x20..0x7E || line[i + 1] == '\u001B')) {
            nextEnd = i + 1
            cw = 1
        } else {
            nextEnd = nextGraphemeEnd(line, i)
            cw = if (nextEnd == i + 1 && code in 0x20..0x7E) 1 else graphemeWidth(line, i, nextEnd)
        }
        if (col >= endColExclusive) break
        val cellEnd = col + cw
        if (cw > 0 && cellEnd > safeStart && col < endColExclusive) {
            out.append(line, i, nextEnd)
        }
        col = cellEnd
        i = nextEnd
    }
    return out.toString()
}

private fun classifySelectionGrapheme(line: String, start: Int, end: Int): Int {
    val first = line[start]
    if (first == ' ' || first == '\t') return 0 // whitespace
    val code = first.code
    if (code < 0x80) {
        return if (first.isLetterOrDigit() || first == '_') 1 else 2 // 1 = word/ident, 2 = punctuation
    }
    // Non-ASCII: whitespace (NBSP, ideographic space, Unicode spaces) = 0;
    // arrows, box-drawing, block/geometric/misc symbols, dingbats, CJK/fullwidth punctuation & emoji = 2;
    // CJK/Unicode letters & digits = 1.
    val cp = codePointAt(line, start)
    if (cp == 0x00A0 || cp == 0x3000 || cp in 0x2000..0x200B) return 0
    val isBoxOrSymbol = cp in 0x200C..0x206F || cp in 0x2190..0x21FF || cp in 0x2500..0x27BF ||
        cp in 0x3001..0x303F || cp in 0xFF00..0xFF0F || cp in 0xFF1A..0xFF20 || cp in 0xFF3B..0xFF40 ||
        cp in 0xFF5B..0xFF65 || cp in 0x1F000..0x1FAFF
    return if (isBoxOrSymbol) 2 else 1
}

/**
 * Locates the display-column range `(startColInclusive, endColExclusive)` of the word/token
 * containing screen column [col] on [line] within `[minCol, maxCol]` (inclusive).
 * Skips ANSI escape sequences, preserves CJK/emoji wide graphemes without splitting, and returns
 * `null` when [col] lands on blank padding or outside visible text.
 */
public fun findWordColumnRange(
    line: String,
    col: Int,
    minCol: Int = 0,
    maxCol: Int = Int.MAX_VALUE,
): Pair<Int, Int>? {
    if (line.isEmpty() || maxCol < minCol) return null
    val safeMin = minCol.coerceAtLeast(0)
    val targetCol = col.coerceIn(safeMin, maxCol)

    val starts = IntArray(64)
    val ends = IntArray(64)
    val classes = IntArray(64)
    var sArr = starts
    var eArr = ends
    var cArr = classes
    var count = 0
    var hitIdx = -1

    val len = line.length
    var curCol = 0
    var i = 0
    while (i < len) {
        val c = line[i]
        if (c == '\u001B') {
            val ansiLen = ansiCodeLength(line, i)
            if (ansiLen > 0) {
                i += ansiLen
                continue
            }
        }
        val nextEnd: Int
        val cw: Int
        val code = c.code
        if (code in 0x20..0x7E && (i + 1 >= len || line[i + 1].code in 0x20..0x7E || line[i + 1] == '\u001B')) {
            nextEnd = i + 1
            cw = 1
        } else {
            nextEnd = nextGraphemeEnd(line, i)
            cw = if (nextEnd == i + 1 && code in 0x20..0x7E) 1 else graphemeWidth(line, i, nextEnd)
        }
        val cellEnd = curCol + cw
        if (curCol > maxCol) break
        if (cw > 0 && curCol >= safeMin && cellEnd - 1 <= maxCol) {
            if (count == sArr.size) {
                val nextCap = sArr.size * 2
                sArr = sArr.copyOf(nextCap)
                eArr = eArr.copyOf(nextCap)
                cArr = cArr.copyOf(nextCap)
            }
            sArr[count] = curCol
            eArr[count] = cellEnd
            cArr[count] = classifySelectionGrapheme(line, i, nextEnd)
            if (targetCol in curCol until cellEnd) {
                hitIdx = count
            }
            count++
        }
        curCol = cellEnd
        i = nextEnd
    }
    if (hitIdx < 0) return null
    val targetClass = cArr[hitIdx]
    // Clicking trailing/leading blank space should not copy blank padding
    if (targetClass == 0) return null

    var left = hitIdx
    while (left > 0 && cArr[left - 1] == targetClass && eArr[left - 1] == sArr[left]) {
        left--
    }
    var right = hitIdx
    while (right + 1 < count && cArr[right + 1] == targetClass && eArr[right] == sArr[right + 1]) {
        right++
    }
    return sArr[left] to eArr[right]
}

/**
 * Locates the trimmed display-column range `(startColInclusive, endColExclusive)` of all non-blank
 * content on [line] within `[minCol, maxCol]` (inclusive), or `null` if the region is completely blank.
 */
public fun findLineColumnRange(
    line: String,
    minCol: Int = 0,
    maxCol: Int = Int.MAX_VALUE,
): Pair<Int, Int>? {
    if (line.isEmpty() || maxCol < minCol) return null
    val safeMin = minCol.coerceAtLeast(0)
    val len = line.length
    var curCol = 0
    var firstNonBlank = -1
    var lastNonBlankEnd = -1
    var i = 0
    while (i < len) {
        val c = line[i]
        if (c == '\u001B') {
            val ansiLen = ansiCodeLength(line, i)
            if (ansiLen > 0) {
                i += ansiLen
                continue
            }
        }
        val nextEnd: Int
        val cw: Int
        val code = c.code
        if (code in 0x20..0x7E && (i + 1 >= len || line[i + 1].code in 0x20..0x7E || line[i + 1] == '\u001B')) {
            nextEnd = i + 1
            cw = 1
        } else {
            nextEnd = nextGraphemeEnd(line, i)
            cw = if (nextEnd == i + 1 && code in 0x20..0x7E) 1 else graphemeWidth(line, i, nextEnd)
        }
        val cellEnd = curCol + cw
        if (curCol > maxCol) break
        if (cw > 0 && curCol >= safeMin && cellEnd - 1 <= maxCol) {
            if (classifySelectionGrapheme(line, i, nextEnd) != 0) {
                if (firstNonBlank < 0) firstNonBlank = curCol
                lastNonBlankEnd = cellEnd
            }
        }
        curCol = cellEnd
        i = nextEnd
    }
    return if (firstNonBlank >= 0 && lastNonBlankEnd > firstNonBlank) firstNonBlank to lastNonBlankEnd else null
}

public fun renderFakeCursor(text: String): String = "$FAKE_CURSOR_START$text$FAKE_CURSOR_END"

internal fun resolveFakeCursorsInLine(line: String, showHardwareCursor: Boolean): String {
    val startPos = line.indexOf(FAKE_CURSOR_START)
    if (startPos < 0) return line
    val sb = StringBuilder(line.length)
    if (startPos > 0) sb.append(line, 0, startPos)
    var i = startPos
    while (i < line.length) {
        if (line.startsWith(FAKE_CURSOR_START, i)) {
            val endIdx = line.indexOf(FAKE_CURSOR_END, i + FAKE_CURSOR_START.length)
            if (endIdx < 0) {
                sb.append(line, i + FAKE_CURSOR_START.length, line.length)
                break
            }
            val innerStart = i + FAKE_CURSOR_START.length
            val immediatelyAfterCursorMarker =
                i >= CURSOR_MARKER.length && line.startsWith(CURSOR_MARKER, i - CURSOR_MARKER.length)
            if (showHardwareCursor && immediatelyAfterCursorMarker) {
                sb.append(line, innerStart, endIdx)
            } else {
                sb.append("\u001B[7m").append(line, innerStart, endIdx).append("\u001B[27m")
            }
            i = endIdx + FAKE_CURSOR_END.length
        } else {
            sb.append(line[i])
            i++
        }
    }
    return sb.toString()
}

/**
 * Resolves [FAKE_CURSOR_START]..[FAKE_CURSOR_END] markers to reverse video (or strips the focused
 * fake cursor immediately following [CURSOR_MARKER] when [showHardwareCursor] is enabled).
 */
public fun resolveFakeCursors(lines: List<String>, showHardwareCursor: Boolean): List<String> {
    var result: ArrayList<String>? = null
    for (idx in lines.indices) {
        val line = lines[idx]
        val resolved = resolveFakeCursorsInLine(line, showHardwareCursor)
        if (resolved === line) {
            result?.add(line)
            continue
        }
        if (result == null) {
            result = ArrayList<String>(lines.size)
            if (idx > 0) result.addAll(lines.subList(0, idx))
        }
        result.add(resolved)
    }
    return result ?: lines
}
