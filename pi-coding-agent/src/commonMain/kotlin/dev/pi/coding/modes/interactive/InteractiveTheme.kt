package dev.pi.coding.modes.interactive

import dev.pi.ai.model.ThinkingLevel
import dev.pi.tui.components.EditorTheme
import dev.pi.tui.components.MarkdownTheme
import dev.pi.tui.components.SelectListTheme
import dev.pi.tui.util.AnsiColors

/**
 * Color and style palette for Pi KMP interactive TUI mode.
 */
public object InteractiveTheme {
    public fun accent(text: String): String = AnsiColors.fg256(39) + text + AnsiColors.RESET
    public fun accentBold(text: String): String = AnsiColors.bold(AnsiColors.fg256(39) + text + AnsiColors.RESET)
    public fun dim(text: String): String = AnsiColors.dim(text)
    public fun success(text: String): String = AnsiColors.fg256(78) + text + AnsiColors.RESET
    public fun warning(text: String): String = AnsiColors.fg256(214) + text + AnsiColors.RESET
    public fun error(text: String): String = AnsiColors.fg256(203) + text + AnsiColors.RESET
    public fun userLabel(text: String): String = AnsiColors.bold(AnsiColors.fg256(117) + text + AnsiColors.RESET)
    public fun thinking(text: String): String = AnsiColors.italic(AnsiColors.fg256(245) + text + AnsiColors.RESET)
    public fun bashBorder(text: String): String = AnsiColors.fg256(214) + text + AnsiColors.RESET

    public fun thinkingBorder(level: ThinkingLevel): (String) -> String = when (level) {
        ThinkingLevel.OFF -> { s -> AnsiColors.fg256(240) + s + AnsiColors.RESET }
        ThinkingLevel.MINIMAL, ThinkingLevel.LOW -> { s -> AnsiColors.fg256(39) + s + AnsiColors.RESET }
        ThinkingLevel.MEDIUM -> { s -> AnsiColors.fg256(75) + s + AnsiColors.RESET }
        ThinkingLevel.HIGH -> { s -> AnsiColors.fg256(141) + s + AnsiColors.RESET }
        ThinkingLevel.XHIGH, ThinkingLevel.MAX -> { s -> AnsiColors.fg256(220) + s + AnsiColors.RESET }
    }

    public fun editorTheme(level: ThinkingLevel, isBashMode: Boolean = false): EditorTheme = EditorTheme(
        borderColor = if (isBashMode) ::bashBorder else thinkingBorder(level),
        selectList = SelectListTheme(),
    )

    public val markdownTheme: MarkdownTheme = MarkdownTheme()
}
