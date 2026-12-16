package dev.pi.tui.input

public val TUI_DEFAULT_KEYBINDINGS: Map<String, List<String>> = linkedMapOf(
    // Editor & input actions
    "tui.editor.submit" to listOf("enter"),
    "tui.editor.newline" to listOf("shift+enter", "alt+enter"),
    "tui.editor.backspace" to listOf("backspace"),
    "tui.editor.deleteForward" to listOf("delete", "ctrl+d"),
    "tui.editor.deleteWordBackward" to listOf("ctrl+w", "alt+backspace"),
    "tui.editor.deleteWordForward" to listOf("alt+d"),
    "tui.editor.deleteToLineStart" to listOf("ctrl+u"),
    "tui.editor.deleteToLineEnd" to listOf("ctrl+k"),
    "tui.editor.yank" to listOf("ctrl+y"),
    "tui.editor.yankPop" to listOf("alt+y"),
    "tui.editor.undo" to listOf("ctrl+-", "ctrl+_"),
    "tui.editor.cursorLeft" to listOf("left", "ctrl+b"),
    "tui.editor.cursorRight" to listOf("right", "ctrl+f"),
    "tui.editor.cursorUp" to listOf("up", "ctrl+p"),
    "tui.editor.cursorDown" to listOf("down", "ctrl+n"),
    "tui.editor.wordLeft" to listOf("alt+left", "ctrl+left", "alt+b"),
    "tui.editor.wordRight" to listOf("alt+right", "ctrl+right", "alt+f"),
    "tui.editor.lineStart" to listOf("home", "ctrl+a"),
    "tui.editor.lineEnd" to listOf("end", "ctrl+e"),
    "tui.editor.tab" to listOf("tab"),
    // Select / list actions
    "tui.select.up" to listOf("up", "ctrl+p"),
    "tui.select.down" to listOf("down", "ctrl+n"),
    "tui.select.pageUp" to listOf("pageup"),
    "tui.select.pageDown" to listOf("pagedown"),
    "tui.select.confirm" to listOf("enter"),
    "tui.select.cancel" to listOf("escape", "ctrl+c"),
    // Viewport / alt screen
    "tui.viewport.pageUp" to listOf("pageup"),
    "tui.viewport.pageDown" to listOf("pagedown"),
    "tui.viewport.scrollTop" to listOf("ctrl+home"),
    "tui.viewport.scrollBottom" to listOf("ctrl+end"),
)

public class KeybindingsManager(
    defaults: Map<String, List<String>> = TUI_DEFAULT_KEYBINDINGS,
    overrides: Map<String, List<String>> = emptyMap(),
) {
    private val resolved = LinkedHashMap<String, List<String>>()

    init {
        defaults.forEach { (k, v) -> resolved[k] = v.map(::normalizeKeyId) }
        overrides.forEach { (k, v) -> resolved[k] = v.map(::normalizeKeyId) }
    }

    public fun register(action: String, keys: List<String>) {
        resolved[action] = keys.map(::normalizeKeyId)
    }

    public fun getKeys(action: String): List<String> = resolved[action].orEmpty()

    public fun matches(data: String, action: String): Boolean {
        val keys = resolved[action] ?: return false
        val parsed = parseKey(data)?.let(::normalizeKeyId) ?: return false
        return parsed in keys
    }
}
