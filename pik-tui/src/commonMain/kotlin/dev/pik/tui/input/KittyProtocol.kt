package dev.pik.tui.input

import dev.pik.tui.core.TuiLock
import dev.pik.tui.core.createTuiLock
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * Kitty keyboard protocol escape sequences (https://sw.kovidgoyal.net/kitty/keyboard-protocol/).
 */
public const val KITTY_QUERY_SEQUENCE: String = "\u001B[?u"
public const val KITTY_DA1_QUERY_SEQUENCE: String = "\u001B[c"
public const val KITTY_PUSH_DISAMBIGUATE: String = "\u001B[>1u"
public const val KITTY_POP_SEQUENCE: String = "\u001B[<u"

private const val DEFAULT_MAX_OSC52_BYTES: Int = 100_000
private const val GNU_SCREEN_DCS_CHUNK_BYTES: Int = 760

/**
 * Outer terminal multiplexer environment affecting DCS passthrough for OSC 52 clipboard writes.
 */
public enum class TerminalMultiplexer {
    NONE,
    TMUX,
    SCREEN,
}

/**
 * Detects whether the current process is running inside `tmux` or GNU `screen` from standard
 * environment variables (`TMUX`, `STY`, `TERM`).
 */
public fun detectTerminalMultiplexer(
    tmuxEnv: String?,
    styEnv: String?,
    termEnv: String?,
): TerminalMultiplexer {
    if (!tmuxEnv.isNullOrBlank()) return TerminalMultiplexer.TMUX
    if (!styEnv.isNullOrBlank()) return TerminalMultiplexer.SCREEN
    val term = termEnv?.trim()?.lowercase().orEmpty()
    if (term == "screen" || term.startsWith("screen.") || term.startsWith("screen-")) {
        return TerminalMultiplexer.SCREEN
    }
    return TerminalMultiplexer.NONE
}

/**
 * Parses a Kitty keyboard protocol query reply (`ESC [ ? <flags> u`), returning `<flags>` or `null`.
 */
public fun parseKittyQueryResponse(seq: String): Int? {
    val len = seq.length
    if (len < 5 || seq[0] != '\u001B' || seq[1] != '[' || seq[2] != '?' || seq[len - 1] != 'u') {
        return null
    }
    var flags = 0
    for (i in 3 until len - 1) {
        val d = seq[i].code - '0'.code
        if (d !in 0..9) return null
        if (flags > 214_748_364 || (flags == 214_748_364 && d > 7)) return null
        flags = flags * 10 + d
    }
    return flags
}

/**
 * Returns `true` if [seq] is a VT Primary Device Attributes (DA1) reply (`ESC [ ? <params> c`),
 * used as a zero-delay sentinel so non-Kitty terminals terminate capability probing immediately.
 */
public fun isPrimaryDeviceAttributesResponse(seq: String): Boolean {
    val len = seq.length
    if (len < 5 || seq[0] != '\u001B' || seq[1] != '[' || seq[2] != '?' || seq[len - 1] != 'c') {
        return false
    }
    var hasDigit = false
    for (i in 3 until len - 1) {
        val ch = seq[i]
        if (ch in '0'..'9') {
            hasDigit = true
        } else if (ch != ';') {
            return false
        }
    }
    return hasDigit
}

/**
 * Returns `true` when Kitty keyboard capability probing is safe for the terminal environment.
 * Honors `PIK_DISABLE_KITTY_PROTOCOL=1|true` and skips `TERM=dumb`.
 */
public fun shouldProbeKittyProtocol(termEnv: String?, disableFlag: String?): Boolean {
    val disabled = disableFlag?.trim()?.lowercase()
    if (disabled == "1" || disabled == "true" || disabled == "yes") return false
    val term = termEnv?.trim()?.lowercase()
    if (term == "dumb") return false
    return true
}

/**
 * Encodes [text] as an OSC 52 system-clipboard write sequence (`ESC ] 52 ; c ; <base64> BEL`),
 * wrapping in DCS passthrough when running inside `tmux` (`ESC P tmux ; ... ESC \`) or GNU `screen`
 * (chunked `ESC P ... ESC \` segments respecting screen's 768-byte string buffer limit).
 * Returns `null` if [text] is empty or exceeds [maxBytes] UTF-8 bytes.
 */
@OptIn(ExperimentalEncodingApi::class)
public fun encodeOsc52Clipboard(
    text: String,
    maxBytes: Int = DEFAULT_MAX_OSC52_BYTES,
    multiplexer: TerminalMultiplexer = TerminalMultiplexer.NONE,
): String? {
    if (text.isEmpty() || maxBytes <= 0) return null
    val bytes = text.encodeToByteArray()
    if (bytes.size > maxBytes) return null
    val rawOsc = "\u001B]52;c;${Base64.encode(bytes)}\u0007"
    return when (multiplexer) {
        TerminalMultiplexer.NONE -> rawOsc
        // Base64 payload never contains ESC, so only the leading ESC of rawOsc needs doubling for tmux DCS
        TerminalMultiplexer.TMUX -> "\u001BPtmux;\u001B$rawOsc\u001B\\"
        TerminalMultiplexer.SCREEN -> {
            if (rawOsc.length <= GNU_SCREEN_DCS_CHUNK_BYTES) {
                "\u001BP$rawOsc\u001B\\"
            } else {
                val chunks = (rawOsc.length + GNU_SCREEN_DCS_CHUNK_BYTES - 1) / GNU_SCREEN_DCS_CHUNK_BYTES
                buildString(rawOsc.length + chunks * 4) {
                    var offset = 0
                    while (offset < rawOsc.length) {
                        val end = minOf(rawOsc.length, offset + GNU_SCREEN_DCS_CHUNK_BYTES)
                        append("\u001BP")
                        append(rawOsc, offset, end)
                        append("\u001B\\")
                        offset = end
                    }
                }
            }
        }
    }
}

/**
 * Non-blocking capability-probing state machine for the Kitty keyboard protocol:
 * 1. [beginProbe] writes `CSI ? u` followed by DA1 sentinel `CSI c`.
 * 2. If the terminal replies with `CSI ? <flags> u`, [handleInput] pushes disambiguation mode
 *    (`CSI > 1 u`), marks [isActive] = true, and consumes both the Kitty reply and trailing DA1.
 * 3. If the terminal replies only with DA1 `CSI ? ... c` (or a user keystroke arrives first),
 *    [handleInput] settles cleanly to unsupported without leaking probe replies or dropping keys.
 * 4. [restore] idempotently pops the keyboard stack (`CSI < u`) only if previously pushed.
 */
public class KittyProtocolNegotiator(
    private val pushSequence: String = KITTY_PUSH_DISAMBIGUATE,
) {
    private enum class State { IDLE, PROBING, ACTIVE, UNSUPPORTED }

    private val lock: TuiLock = createTuiLock()
    private var state: State = State.IDLE
    private var awaitingTrailingDa1: Boolean = false

    public val isActive: Boolean
        get() = lock.withLock { state == State.ACTIVE }

    public val isProbing: Boolean
        get() = lock.withLock { state == State.PROBING }

    public fun beginProbe(write: (String) -> Unit) {
        val shouldWrite = lock.withLock {
            if (state != State.IDLE) return@withLock false
            state = State.PROBING
            awaitingTrailingDa1 = true
            true
        }
        if (shouldWrite) {
            write(KITTY_QUERY_SEQUENCE + KITTY_DA1_QUERY_SEQUENCE)
        }
    }

    /**
     * Inspects an incoming terminal sequence [seq]. Returns `true` if [seq] was a Kitty/DA1
     * capability-probe reply and has been consumed (must not be delivered to components).
     */
    public fun handleInput(seq: String, write: (String) -> Unit): Boolean {
        if (seq.isEmpty() || seq[0] != '\u001B') {
            lock.withLock {
                if (state == State.PROBING) {
                    // Keep awaitingTrailingDa1 = true so a delayed DA1 reply arriving after early
                    // typeahead (e.g. over SSH) is still consumed once instead of leaking into input.
                    state = State.UNSUPPORTED
                }
            }
            return false
        }
        val kittyFlags = parseKittyQueryResponse(seq)
        if (kittyFlags != null) {
            val shouldPush = lock.withLock {
                if (state == State.PROBING) {
                    state = State.ACTIVE
                    true
                } else {
                    false
                }
            }
            if (shouldPush) {
                write(pushSequence)
            }
            return true
        }
        if (isPrimaryDeviceAttributesResponse(seq)) {
            return lock.withLock {
                when {
                    state == State.PROBING -> {
                        state = State.UNSUPPORTED
                        awaitingTrailingDa1 = false
                        true
                    }
                    awaitingTrailingDa1 -> {
                        awaitingTrailingDa1 = false
                        true
                    }
                    else -> false
                }
            }
        }
        lock.withLock {
            if (state == State.PROBING) {
                state = State.UNSUPPORTED
            }
        }
        return false
    }

    /**
     * Pops Kitty keyboard flags (`CSI < u`) if active and resets negotiator state to idle.
     */
    public fun restore(write: (String) -> Unit) {
        val wasActive = lock.withLock {
            val active = state == State.ACTIVE
            state = State.IDLE
            awaitingTrailingDa1 = false
            active
        }
        if (wasActive) {
            write(KITTY_POP_SEQUENCE)
        }
    }
}
