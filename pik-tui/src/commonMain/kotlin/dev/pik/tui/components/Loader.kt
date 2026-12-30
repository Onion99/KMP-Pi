package dev.pik.tui.components

import dev.pik.tui.core.Component
import dev.pik.tui.core.TUI
import dev.pik.tui.input.KeybindingsManager
import dev.pik.tui.util.AnsiColors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile

public val BRAILLE_SPINNER_FRAMES: List<String> = listOf("⠋", "⠙", "⠹", "⠸", "⠼", "⠴", "⠦", "⠧", "⠇", "⠏")

/**
 * Animated braille spinner loader component (mirrors TS `@earendil-works/pik-tui` `loader.ts`).
 */
public open class Loader(
    private val tui: TUI? = null,
    message: String = "Working...",
    private val frames: List<String> = BRAILLE_SPINNER_FRAMES,
    private val intervalMs: Long = 80L,
    private val spinnerStyle: (String) -> String = { AnsiColors.fg256(39) + it + AnsiColors.RESET },
    private val messageStyle: (String) -> String = { AnsiColors.dim(it) },
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) : Component {
    private val loaderScope = scope
    private val effectiveFrames: List<String> = frames.ifEmpty { BRAILLE_SPINNER_FRAMES }
    @Volatile
    private var frameIdx = 0
    private var tickJob: Job? = null
    @Volatile
    private var messageText: String = message

    public fun setMessage(newMessage: String) {
        messageText = newMessage
        tui?.requestRender()
    }

    public fun currentSpinnerFrame(): String = effectiveFrames[frameIdx % effectiveFrames.size]

    public fun start() {
        if (tickJob?.isActive == true) return
        tickJob = loaderScope.launch {
            while (isActive) {
                delay(intervalMs)
                frameIdx = (frameIdx + 1) % effectiveFrames.size
                tui?.requestRender()
            }
        }
    }

    public fun stop() {
        tickJob?.cancel()
        tickJob = null
    }

    override fun render(width: Int): List<String> {
        val frame = spinnerStyle(currentSpinnerFrame())
        val label = messageStyle(messageText)
        return listOf("", "$frame $label")
    }
}

/**
 * Loader that cancels via `tui.select.cancel` (`Esc` / `Ctrl+C`).
 */
public class CancellableLoader(
    tui: TUI? = null,
    message: String = "Working... (Esc to cancel)",
    private val keybindings: KeybindingsManager = KeybindingsManager(),
    private val onAbort: () -> Unit = {},
) : Loader(tui = tui, message = message) {
    public var aborted: Boolean = false
        private set

    override fun handleInput(data: String) {
        if (keybindings.matches(data, "tui.select.cancel") && !aborted) {
            aborted = true
            stop()
            onAbort()
        }
    }
}
