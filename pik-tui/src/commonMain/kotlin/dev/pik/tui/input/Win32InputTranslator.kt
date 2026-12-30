package dev.pik.tui.input

/**
 * Translates Win32 console `KEY_EVENT_RECORD` and `MOUSE_EVENT_RECORD` fields into canonical
 * VT / CSI-u / SGR-mouse terminal sequences understood by [StdinBuffer], [parseKey], and [parseMouseEvent].
 *
 * Shared by both JVM (`Kernel32.readConsoleInputHelper`) and Windows Native (`ReadConsoleInputW`)
 * terminal drivers, and kept pure Kotlin so the entire Win32 event matrix is unit-testable on all targets.
 */
internal class Win32ConsoleInputTranslator {
    internal data class KeyEvent(
        val keyDown: Boolean,
        val keyCode: Int,
        val uchar: Char,
        val controlKeyState: Int,
        val repeatCount: Int = 1,
    )

    internal data class MouseEventRecord(
        val x: Int,
        val y: Int,
        val buttonState: Int,
        val controlKeyState: Int,
        val eventFlags: Int,
    )

    private var prevButtonState: Int = 0

    fun reset() {
        prevButtonState = 0
    }

    /**
     * Fast zero-allocation pre-filter for Win32 `MOUSE_EVENT` records that are guaranteed to be
     * ignored (mouse tracking off, hover movement with no button held, or horizontal wheel).
     */
    fun isIgnorableMouseRecord(
        buttonState: Int,
        eventFlags: Int,
        mouseTrackingEnabled: Boolean,
    ): Boolean {
        if (!mouseTrackingEnabled) return true
        if ((eventFlags and MOUSE_HWHEELED) != 0) return true
        if ((eventFlags and MOUSE_MOVED) != 0 && buttonState == 0) return true
        return false
    }

    /**
     * Translates a contiguous batch of Win32 `MOUSE_EVENT_RECORD`s while dropping hover moves and
     * coalescing consecutive drag `MOUSE_MOVED` records with identical button/modifier state down
     * to the final `(x, y)` coordinate so high-DPI 1000Hz mice never flood the TUI render queue.
     */
    fun translateMouseBatch(
        events: List<MouseEventRecord>,
        mouseTrackingEnabled: Boolean,
    ): List<String> {
        if (events.isEmpty()) return emptyList()
        if (!mouseTrackingEnabled) {
            prevButtonState = events.last().buttonState
            return emptyList()
        }
        val out = ArrayList<String>(events.size.coerceAtMost(8))
        var i = 0
        val n = events.size
        while (i < n) {
            val cur = events[i]
            if ((cur.eventFlags and MOUSE_HWHEELED) != 0) {
                i++
                continue
            }
            if ((cur.eventFlags and MOUSE_MOVED) != 0) {
                if (cur.buttonState == 0) {
                    prevButtonState = 0
                    i++
                    continue
                }
                // Collapse consecutive drag-motion records with unchanged button & modifier masks to latest (x, y)
                var latest = cur
                var j = i + 1
                while (j < n) {
                    val next = events[j]
                    if ((next.eventFlags and MOUSE_MOVED) != 0 &&
                        next.buttonState == cur.buttonState &&
                        next.controlKeyState == cur.controlKeyState
                    ) {
                        latest = next
                        j++
                    } else if ((next.eventFlags and MOUSE_HWHEELED) != 0) {
                        j++
                    } else {
                        break
                    }
                }
                val seq = translateMouseEvent(
                    x = latest.x,
                    y = latest.y,
                    buttonState = latest.buttonState,
                    controlKeyState = latest.controlKeyState,
                    eventFlags = latest.eventFlags,
                    mouseTrackingEnabled = true,
                )
                if (!seq.isNullOrEmpty()) out.add(seq)
                i = j
                continue
            }
            val seq = translateMouseEvent(
                x = cur.x,
                y = cur.y,
                buttonState = cur.buttonState,
                controlKeyState = cur.controlKeyState,
                eventFlags = cur.eventFlags,
                mouseTrackingEnabled = true,
            )
            if (!seq.isNullOrEmpty()) out.add(seq)
            i++
        }
        return out
    }

    /**
     * Translates a single Win32 `MOUSE_EVENT_RECORD` into an SGR mouse sequence (`\x1b[<cb;col;rowM`/`m`),
     * preserving motion bit (`32`) on drag moves, wheel direction on `MOUSE_WHEELED`, and double-click presses.
     */
    fun translateMouseEvent(
        x: Int,
        y: Int,
        buttonState: Int,
        controlKeyState: Int,
        eventFlags: Int,
        mouseTrackingEnabled: Boolean,
    ): String? {
        if (!mouseTrackingEnabled) {
            prevButtonState = buttonState
            return null
        }

        val col = (x + 1).coerceAtLeast(1)
        val row = (y + 1).coerceAtLeast(1)
        val mods = mouseModifierBits(controlKeyState)

        // Wheel events do not change held button state
        if ((eventFlags and MOUSE_WHEELED) != 0) {
            val delta = buttonState shr 16
            val cb = (if (delta >= 0) 64 else 65) or mods
            return "\u001B[<$cb;$col;${row}M"
        }
        if ((eventFlags and MOUSE_HWHEELED) != 0) {
            return null
        }

        val prev = prevButtonState
        prevButtonState = buttonState

        // Drag / motion event (button-event tracking ?1002h emits motion only while a button is held)
        if ((eventFlags and MOUSE_MOVED) != 0) {
            val btn = firstPressedButton(buttonState)
            if (btn < 0) return null
            val cb = 32 or btn or mods
            return "\u001B[<$cb;$col;${row}M"
        }

        // Win32 delivers the 2nd click of a double-click with DOUBLE_CLICK flag instead of flag 0
        if ((eventFlags and DOUBLE_CLICK) != 0) {
            val btn = firstPressedButton(buttonState)
            if (btn < 0) return null
            val cb = btn or mods
            return "\u001B[<$cb;$col;${row}M"
        }

        val newlyPressed = buttonState and prev.inv()
        if (newlyPressed != 0) {
            val btn = firstPressedButton(newlyPressed)
            if (btn >= 0) {
                val cb = btn or mods
                return "\u001B[<$cb;$col;${row}M"
            }
        }

        val newlyReleased = prev and buttonState.inv()
        if (newlyReleased != 0) {
            val btn = firstPressedButton(newlyReleased)
            if (btn >= 0) {
                val cb = btn or mods
                return "\u001B[<$cb;$col;${row}m"
            }
        }

        return null
    }

    /**
     * Translates a batch of Win32 `KEY_EVENT` records returned from a single `ReadConsoleInput` call.
     * Detects non-bracketed classic conhost multi-line pastes (multiple printable/newline key-downs
     * arriving together in one syscall batch without a leading ESC sequence) and wraps them as a
     * bracketed paste so pasted newlines insert into the editor instead of submitting line by line.
     */
    fun translateKeyBatch(events: List<KeyEvent>, alreadyInPaste: Boolean = false): String {
        if (events.isEmpty()) return ""

        // Detect classic conhost paste / drag-and-drop bursts arriving without VT bracketed-paste framing:
        // - multi-line burst (>=2 key-downs with printable text + Enter/newline), OR
        // - single-line burst (>=6 key-downs with >=2 distinct printable chars, e.g. dragged file path or pasted URL/snippet).
        // Leading ESC, Ctrl/Alt shortcuts (excluding AltGr), and navigation keys disqualify paste wrap,
        // and active VT pastes spanning >1 syscall batch (`alreadyInPaste`) pass through untouched.
        if (!alreadyInPaste && events.size >= 2) {
            var hasPrintable = false
            var hasNewline = false
            var firstPrintable: Char? = null
            var hasDistinctPrintable = false
            var eligibleForPasteWrap = true
            var keyDownCount = 0
            val pasteBuf = StringBuilder(events.size + 8)
            for (ev in events) {
                if (!ev.keyDown) continue
                val code = ev.uchar.code
                val ctrl = (ev.controlKeyState and CTRL_MASK) != 0
                val alt = (ev.controlKeyState and ALT_MASK) != 0
                val isAltGr = (ev.controlKeyState and ALTGR_CHECK_MASK) == ALTGR_VALUE
                if (code == 0x1B || ((ctrl || alt) && !isAltGr && code != 0x0D && code != 0x0A)) {
                    eligibleForPasteWrap = false
                    break
                }
                if (code == 0x0D || code == 0x0A) {
                    keyDownCount++
                    hasNewline = true
                    repeat(ev.repeatCount.coerceIn(1, 32)) { pasteBuf.append('\n') }
                } else if (code >= 0x20 || code == 0x09) {
                    keyDownCount++
                    hasPrintable = true
                    val prev = firstPrintable
                    if (prev == null) {
                        firstPrintable = ev.uchar
                    } else if (ev.uchar != prev) {
                        hasDistinctPrintable = true
                    }
                    repeat(ev.repeatCount.coerceIn(1, 32)) { pasteBuf.append(ev.uchar) }
                } else if (code == 0) {
                    // Modifier-only key-down (e.g. Shift) inside a paste is ignored; navigation keys disqualify paste wrap
                    if (!isModifierOnlyVk(ev.keyCode)) {
                        eligibleForPasteWrap = false
                        break
                    }
                } else {
                    eligibleForPasteWrap = false
                    break
                }
            }
            val isMultiLineBurst = hasNewline && keyDownCount >= 2
            val isSingleLinePasteBurst = keyDownCount >= 6 && hasDistinctPrintable
            if (eligibleForPasteWrap && hasPrintable && (isMultiLineBurst || isSingleLinePasteBurst)) {
                return "$BRACKETED_PASTE_START$pasteBuf$BRACKETED_PASTE_END"
            }
        }

        val sb = StringBuilder(events.size * 4)
        for (ev in events) {
            val translated = translateKeyEvent(
                keyDown = ev.keyDown,
                keyCode = ev.keyCode,
                uchar = ev.uchar,
                controlKeyState = ev.controlKeyState,
                repeatCount = ev.repeatCount,
            )
            if (!translated.isNullOrEmpty()) sb.append(translated)
        }
        return sb.toString()
    }

    /**
     * Translates a single Win32 `KEY_EVENT_RECORD` into a VT / CSI-u / UTF-16 character sequence.
     */
    fun translateKeyEvent(
        keyDown: Boolean,
        keyCode: Int,
        uchar: Char,
        controlKeyState: Int,
        repeatCount: Int = 1,
    ): String? {
        // Alt+Numpad Unicode characters are delivered on Alt key-up with keyCode == VK_MENU (0x12)
        if (!keyDown) {
            return if (keyCode == VK_MENU && uchar.code > 0) uchar.toString() else null
        }

        val count = repeatCount.coerceIn(1, 32)
        val unit = translateSingleKeyDown(keyCode, uchar, controlKeyState) ?: return null
        return if (count == 1) unit else unit.repeat(count)
    }

    private fun translateSingleKeyDown(keyCode: Int, uchar: Char, controlKeyState: Int): String? {
        val code = uchar.code
        val ctrl = (controlKeyState and CTRL_MASK) != 0
        val alt = (controlKeyState and ALT_MASK) != 0
        val shift = (controlKeyState and SHIFT_PRESSED) != 0
        val isAltGr = (controlKeyState and ALTGR_CHECK_MASK) == ALTGR_VALUE
        val modBits = (if (shift) 1 else 0) or (if (alt) 2 else 0) or (if (ctrl) 4 else 0)

        // Synthetic ConPTY VT characters arrive with keyCode == 0 and literal UnicodeChar
        if (keyCode == 0 && code > 0) {
            return uchar.toString()
        }

        // European AltGr (RightAlt + LeftCtrl) typing a printable symbol must pass through verbatim
        if (code > 0 && isAltGr) {
            return uchar.toString()
        }

        when (keyCode) {
            VK_RETURN -> return when {
                ctrl && shift && !alt -> "\u001B[13;6u"
                ctrl && !shift && !alt -> "\u001B[13;5u"
                shift && !ctrl && !alt -> "\u001B[13;2u"
                alt && !ctrl && !shift -> "\u001B\r"
                alt && ctrl -> "\u001B[13;${modBits + 1}u"
                else -> "\r"
            }
            VK_TAB -> return when {
                shift -> "\u001B[Z"
                ctrl || alt -> "\u001B[9;${modBits + 1}u"
                else -> "\t"
            }
            VK_BACK -> return when {
                ctrl && alt -> "\u001B[127;${modBits + 1}u"
                alt -> "\u001B\u007F"
                ctrl -> "\u001B[127;5u"
                else -> "\u007F"
            }
            VK_ESCAPE -> return "\u001B"
            VK_PRIOR -> return csiTilde(5, modBits)
            VK_NEXT -> return csiTilde(6, modBits)
            VK_END -> return csiFinal('F', modBits)
            VK_HOME -> return csiFinal('H', modBits)
            VK_LEFT -> return csiFinal('D', modBits)
            VK_UP -> return csiFinal('A', modBits)
            VK_RIGHT -> return csiFinal('C', modBits)
            VK_DOWN -> return csiFinal('B', modBits)
            VK_INSERT -> return csiTilde(2, modBits)
            VK_DELETE -> return csiTilde(3, modBits)
            VK_F1 -> return csiFunctionKey('P', modBits)
            VK_F2 -> return csiFunctionKey('Q', modBits)
            VK_F3 -> return csiFunctionKey('R', modBits)
            VK_F4 -> return csiFunctionKey('S', modBits)
            VK_F5 -> return csiTilde(15, modBits)
            VK_F6 -> return csiTilde(17, modBits)
            VK_F7 -> return csiTilde(18, modBits)
            VK_F8 -> return csiTilde(19, modBits)
            VK_F9 -> return csiTilde(20, modBits)
            VK_F10 -> return csiTilde(21, modBits)
            VK_F11 -> return csiTilde(23, modBits)
            VK_F12 -> return csiTilde(24, modBits)
        }

        // Ctrl+Space -> NUL (`ctrl+space`)
        if (ctrl && keyCode == VK_SPACE) {
            return if (alt) "\u001B\u0000" else "\u0000"
        }

        // Ctrl+- / Ctrl+_ -> US 0x1F (`ctrl+_`, editor undo)
        if (ctrl && keyCode == VK_OEM_MINUS) {
            return if (alt) "\u001B\u001F" else "\u001F"
        }

        // Ctrl+Shift+A..Z -> Kitty CSI-u so `ctrl+shift+d` etc. do not collide with `ctrl+d`
        if (ctrl && shift && keyCode in 'A'.code..'Z'.code) {
            val lowerCode = keyCode + 32
            return "\u001B[$lowerCode;${modBits + 1}u"
        }

        // Ctrl+J -> CSI-u (`ctrl+j`, universal newline fallback alongside Shift+Enter)
        if (ctrl && !shift && !alt && keyCode == 'J'.code) {
            return "\u001B[106;5u"
        }

        // Ctrl+A..Z (with optional Alt)
        if (ctrl && keyCode in 'A'.code..'Z'.code) {
            val ctrlChar = (keyCode - 0x40).toChar()
            return if (alt) "\u001B$ctrlChar" else ctrlChar.toString()
        }

        // Ctrl+/ (`VK_OEM_2` = 0xBF) -> DEL / ctrl+_ compatibility
        if (ctrl && keyCode == VK_OEM_2) {
            return if (alt) "\u001B\u001F" else "\u001F"
        }

        if (code > 0) {
            if (alt && !ctrl) {
                return "\u001B$uchar"
            }
            if (ctrl && code in 1..26) {
                return if (alt) "\u001B$uchar" else uchar.toString()
            }
            return uchar.toString()
        }

        return null
    }

    private fun csiTilde(num: Int, modBits: Int): String =
        if (modBits == 0) "\u001B[$num~" else "\u001B[$num;${modBits + 1}~"

    private fun csiFinal(finalChar: Char, modBits: Int): String =
        if (modBits == 0) "\u001B[$finalChar" else "\u001B[1;${modBits + 1}$finalChar"

    private fun csiFunctionKey(finalChar: Char, modBits: Int): String =
        if (modBits == 0) "\u001BO$finalChar" else "\u001B[1;${modBits + 1}$finalChar"

    private fun mouseModifierBits(controlKeyState: Int): Int {
        var mods = 0
        if ((controlKeyState and SHIFT_PRESSED) != 0) mods = mods or 4
        if ((controlKeyState and ALT_MASK) != 0) mods = mods or 8
        if ((controlKeyState and CTRL_MASK) != 0) mods = mods or 16
        return mods
    }

    private fun firstPressedButton(mask: Int): Int = when {
        (mask and FROM_LEFT_1ST_BUTTON_PRESSED) != 0 -> 0
        (mask and FROM_LEFT_2ND_BUTTON_PRESSED) != 0 -> 1
        (mask and RIGHTMOST_BUTTON_PRESSED) != 0 -> 2
        else -> -1
    }

    private fun isModifierOnlyVk(vk: Int): Boolean =
        vk == 0x10 || vk == 0x11 || vk == 0x12 || vk in 0xA0..0xA5 || vk == 0x14 || vk == 0x90 || vk == 0x91

    companion object {
        const val RIGHT_ALT_PRESSED: Int = 0x0001
        const val LEFT_ALT_PRESSED: Int = 0x0002
        const val RIGHT_CTRL_PRESSED: Int = 0x0004
        const val LEFT_CTRL_PRESSED: Int = 0x0008
        const val SHIFT_PRESSED: Int = 0x0010

        const val ALT_MASK: Int = RIGHT_ALT_PRESSED or LEFT_ALT_PRESSED
        const val CTRL_MASK: Int = RIGHT_CTRL_PRESSED or LEFT_CTRL_PRESSED
        const val ALTGR_CHECK_MASK: Int = 0x000F
        const val ALTGR_VALUE: Int = RIGHT_ALT_PRESSED or LEFT_CTRL_PRESSED

        const val FROM_LEFT_1ST_BUTTON_PRESSED: Int = 0x0001
        const val RIGHTMOST_BUTTON_PRESSED: Int = 0x0002
        const val FROM_LEFT_2ND_BUTTON_PRESSED: Int = 0x0004

        const val MOUSE_MOVED: Int = 0x0001
        const val DOUBLE_CLICK: Int = 0x0002
        const val MOUSE_WHEELED: Int = 0x0004
        const val MOUSE_HWHEELED: Int = 0x0008

        const val VK_BACK: Int = 0x08
        const val VK_TAB: Int = 0x09
        const val VK_RETURN: Int = 0x0D
        const val VK_MENU: Int = 0x12
        const val VK_ESCAPE: Int = 0x1B
        const val VK_SPACE: Int = 0x20
        const val VK_PRIOR: Int = 0x21
        const val VK_NEXT: Int = 0x22
        const val VK_END: Int = 0x23
        const val VK_HOME: Int = 0x24
        const val VK_LEFT: Int = 0x25
        const val VK_UP: Int = 0x26
        const val VK_RIGHT: Int = 0x27
        const val VK_DOWN: Int = 0x28
        const val VK_INSERT: Int = 0x2D
        const val VK_DELETE: Int = 0x2E
        const val VK_F1: Int = 0x70
        const val VK_F2: Int = 0x71
        const val VK_F3: Int = 0x72
        const val VK_F4: Int = 0x73
        const val VK_F5: Int = 0x74
        const val VK_F6: Int = 0x75
        const val VK_F7: Int = 0x76
        const val VK_F8: Int = 0x77
        const val VK_F9: Int = 0x78
        const val VK_F10: Int = 0x79
        const val VK_F11: Int = 0x7A
        const val VK_F12: Int = 0x7B
        const val VK_OEM_MINUS: Int = 0xBD
        const val VK_OEM_2: Int = 0xBF
    }
}
