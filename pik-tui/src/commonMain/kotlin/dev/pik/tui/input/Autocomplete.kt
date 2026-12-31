package dev.pik.tui.input

public data class AutocompleteItem(
    val value: String,
    val label: String = value,
    val description: String? = null,
)

public data class SlashCommand(
    val name: String,
    val description: String = "",
    val descriptionProvider: (() -> String)? = null,
    val getArgumentCompletions: ((prefix: String) -> List<AutocompleteItem>)? = null,
) {
    public fun effectiveDescription(): String = descriptionProvider?.invoke() ?: description
}

public data class AutocompleteSuggestions(
    val items: List<AutocompleteItem>,
    val prefix: String,
)

public data class AppliedCompletion(
    val lines: List<String>,
    val cursorLine: Int,
    val cursorCol: Int,
)

public interface AutocompleteProvider {
    public suspend fun getSuggestions(
        lines: List<String>,
        cursorLine: Int,
        cursorCol: Int,
        force: Boolean = false,
    ): AutocompleteSuggestions?

    public fun applyCompletion(
        lines: List<String>,
        cursorLine: Int,
        cursorCol: Int,
        item: AutocompleteItem,
        prefix: String,
    ): AppliedCompletion
}

/**
 * Combined autocomplete provider supporting `/slash` commands (with argument completions)
 * and `@file` fuzzy path completions.
 */
public class CombinedAutocompleteProvider(
    private val commandsProvider: () -> List<SlashCommand>,
    private val fileCandidatesProvider: suspend (query: String) -> List<String> = { emptyList() },
) : AutocompleteProvider {

    override suspend fun getSuggestions(
        lines: List<String>,
        cursorLine: Int,
        cursorCol: Int,
        force: Boolean,
    ): AutocompleteSuggestions? {
        val line = lines.getOrNull(cursorLine) ?: return null
        val beforeCursor = line.substring(0, cursorCol.coerceIn(0, line.length))

        // 1. Leading slash command completion on line 0
        if (cursorLine == 0 && beforeCursor.startsWith("/")) {
            val spaceIdx = beforeCursor.indexOf(' ')
            val commands = commandsProvider()
            if (spaceIdx < 0) {
                val query = beforeCursor.substring(1)
                val filtered = fuzzyFilter(commands, query) { it.name }
                if (filtered.isEmpty()) return null
                return AutocompleteSuggestions(
                    items = filtered.map { AutocompleteItem(value = "/${it.name}", label = "/${it.name}", description = it.effectiveDescription()) },
                    prefix = beforeCursor,
                )
            } else {
                val cmdName = beforeCursor.substring(1, spaceIdx)
                val argPrefix = beforeCursor.substring(spaceIdx + 1)
                val cmd = commands.firstOrNull { it.name == cmdName } ?: return null
                val argItems = cmd.getArgumentCompletions?.invoke(argPrefix).orEmpty()
                if (argItems.isEmpty()) return null
                return AutocompleteSuggestions(items = argItems, prefix = argPrefix)
            }
        }

        // 2. `@file` fuzzy reference completion
        val atIdx = beforeCursor.lastIndexOf('@')
        if (atIdx >= 0 && (atIdx == 0 || beforeCursor[atIdx - 1].isWhitespace())) {
            val token = beforeCursor.substring(atIdx + 1)
            if (' ' !in token) {
                val candidates = fileCandidatesProvider(token)
                val matched = fuzzyFilterIgnoreCase(candidates, token, limit = 20) { it }
                if (matched.isEmpty()) return null
                return AutocompleteSuggestions(
                    items = matched.map { AutocompleteItem(value = "@$it", label = it) },
                    prefix = "@$token",
                )
            }
        }

        return null
    }

    override fun applyCompletion(
        lines: List<String>,
        cursorLine: Int,
        cursorCol: Int,
        item: AutocompleteItem,
        prefix: String,
    ): AppliedCompletion {
        val nextLines = if (lines.isEmpty()) mutableListOf("") else lines.toMutableList()
        val safeLineIdx = cursorLine.coerceIn(0, nextLines.lastIndex)
        val line = nextLines[safeLineIdx]
        val safeCol = cursorCol.coerceIn(0, line.length)
        val replaceStart = if (prefix.isEmpty()) {
            safeCol
        } else if (safeCol >= prefix.length &&
            line.regionMatches(safeCol - prefix.length, prefix, 0, prefix.length, ignoreCase = true)
        ) {
            safeCol - prefix.length
        } else {
            // Re-anchor safely to nearest leading `/` or whitespace-delimited `@` if buffer changed before async apply
            val candidateAnchor = if (item.value.startsWith("/")) {
                if (line.startsWith("/") && !line.substring(0, safeCol).any { it.isWhitespace() }) 0 else safeCol
            } else if (item.value.startsWith("@")) {
                val at = line.lastIndexOf('@', (safeCol - 1).coerceAtLeast(0))
                val validBoundary = at >= 0 &&
                    (at == 0 || line[at - 1].isWhitespace()) &&
                    !line.substring(at + 1, safeCol).any { it.isWhitespace() }
                if (validBoundary) at else safeCol
            } else {
                (safeCol - prefix.length).coerceAtLeast(0)
            }
            candidateAnchor.coerceIn(0, safeCol)
        }
        val suffix = if (item.value.startsWith("/") && line.substring(safeCol).isEmpty()) " " else ""
        val insertion = item.value + suffix
        val updated = line.substring(0, replaceStart) + insertion + line.substring(safeCol)
        nextLines[safeLineIdx] = updated
        return AppliedCompletion(
            lines = nextLines,
            cursorLine = safeLineIdx,
            cursorCol = replaceStart + insertion.length,
        )
    }
}
