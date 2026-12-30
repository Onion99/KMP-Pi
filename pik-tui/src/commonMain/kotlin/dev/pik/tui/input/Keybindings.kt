package dev.pik.tui.input

public val TUI_DEFAULT_KEYBINDINGS: Map<String, List<String>> = linkedMapOf(
    // Editor & input actions
    "tui.editor.submit" to listOf("enter"),
    "tui.editor.newline" to listOf("shift+enter", "alt+enter", "ctrl+j"),
    "tui.editor.backspace" to listOf("backspace"),
    "tui.editor.deleteForward" to listOf("delete", "ctrl+d"),
    "tui.editor.deleteWordBackward" to listOf("ctrl+w", "alt+backspace", "ctrl+backspace"),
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
    // App actions
    "app.models.save" to listOf("ctrl+s"),
)

public class KeybindingsManager(
    defaults: Map<String, List<String>> = TUI_DEFAULT_KEYBINDINGS,
    overrides: Map<String, List<String>> = emptyMap(),
) {
    private val resolved = LinkedHashMap<String, List<String>>()
    private val keyToActions = HashMap<String, MutableSet<String>>()

    init {
        defaults.forEach { (k, v) -> register(k, v) }
        overrides.forEach { (k, v) -> register(k, v) }
    }

    public fun register(action: String, keys: List<String>) {
        resolved[action]?.forEach { oldKey ->
            keyToActions[oldKey]?.let { set ->
                set.remove(action)
                if (set.isEmpty()) keyToActions.remove(oldKey)
            }
        }
        val normalized = keys.map(::normalizeKeyId)
        resolved[action] = normalized
        for (key in normalized) {
            keyToActions.getOrPut(key) { LinkedHashSet(2) }.add(action)
        }
    }

    public fun getKeys(action: String): List<String> = resolved[action].orEmpty()

    /**
     * Returns all actions bound to an already-normalized key ID (such as the return value of [parseKey]).
     */
    public fun actionsForParsedKey(parsedKey: String): Set<String> =
        keyToActions[parsedKey] ?: emptySet()

    public fun matchesParsed(parsedKey: String?, action: String): Boolean =
        parsedKey != null && keyToActions[parsedKey]?.contains(action) == true

    public fun matches(data: String, action: String): Boolean {
        val parsed = parseKey(data) ?: return false
        return keyToActions[parsed]?.contains(action) == true
    }
}
