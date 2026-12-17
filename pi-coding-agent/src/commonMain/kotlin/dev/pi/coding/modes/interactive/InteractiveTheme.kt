package dev.pi.coding.modes.interactive

import dev.pi.ai.model.PiAiJson
import dev.pi.ai.model.ThinkingLevel
import dev.pi.coding.platform.FileSystem
import dev.pi.coding.platform.defaultFileSystem
import dev.pi.coding.platform.userHomeDir
import dev.pi.tui.components.EditorTheme
import dev.pi.tui.components.MarkdownTheme
import dev.pi.tui.components.SelectListTheme
import dev.pi.tui.input.KeybindingsManager
import dev.pi.tui.input.TUI_DEFAULT_KEYBINDINGS
import dev.pi.tui.util.AnsiColors
import dev.pi.tui.util.SyntaxHighlight
import dev.pi.tui.util.SyntaxTheme
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlin.concurrent.Volatile

public data class PiThemePalette(
    val name: String,
    val accentFg: String,
    val successFg: String,
    val warningFg: String,
    val errorFg: String,
    val userLabelFg: String,
    val thinkingFg: String,
    val bashBorderFg: String,
    val borderDimFg: String,
    val diffAddFg: String,
    val diffRemoveFg: String,
    val diffAddHighlightBg: String,
    val diffRemoveHighlightBg: String,
    val toolBadgeFg: String,
    val dirFg: String,
    val syntax: SyntaxTheme = SyntaxTheme(),
)

public object PiThemePalettes {
    public val DARK: PiThemePalette = PiThemePalette(
        name = "dark",
        accentFg = AnsiColors.fg256(39),
        successFg = AnsiColors.fg256(78),
        warningFg = AnsiColors.fg256(214),
        errorFg = AnsiColors.fg256(203),
        userLabelFg = AnsiColors.fg256(117),
        thinkingFg = AnsiColors.fg256(245),
        bashBorderFg = AnsiColors.fg256(214),
        borderDimFg = AnsiColors.fg256(240),
        diffAddFg = AnsiColors.fg256(114),
        diffRemoveFg = AnsiColors.fg256(203),
        diffAddHighlightBg = AnsiColors.bg256(22),
        diffRemoveHighlightBg = AnsiColors.bg256(52),
        toolBadgeFg = AnsiColors.fg256(141),
        dirFg = AnsiColors.fg256(75),
        syntax = SyntaxTheme(),
    )

    public val LIGHT: PiThemePalette = PiThemePalette(
        name = "light",
        accentFg = AnsiColors.fg256(25),
        successFg = AnsiColors.fg256(28),
        warningFg = AnsiColors.fg256(130),
        errorFg = AnsiColors.fg256(160),
        userLabelFg = AnsiColors.fg256(24),
        thinkingFg = AnsiColors.fg256(242),
        bashBorderFg = AnsiColors.fg256(130),
        borderDimFg = AnsiColors.fg256(248),
        diffAddFg = AnsiColors.fg256(28),
        diffRemoveFg = AnsiColors.fg256(160),
        diffAddHighlightBg = AnsiColors.bg256(194),
        diffRemoveHighlightBg = AnsiColors.bg256(224),
        toolBadgeFg = AnsiColors.fg256(91),
        dirFg = AnsiColors.fg256(25),
        syntax = SyntaxTheme(
            keyword = { AnsiColors.fg256(127) + it + AnsiColors.RESET },
            type = { AnsiColors.fg256(24) + it + AnsiColors.RESET },
            string = { AnsiColors.fg256(28) + it + AnsiColors.RESET },
            number = { AnsiColors.fg256(130) + it + AnsiColors.RESET },
            comment = { AnsiColors.fg256(244) + it + AnsiColors.RESET },
            function = { AnsiColors.fg256(25) + it + AnsiColors.RESET },
            property = { AnsiColors.fg256(30) + it + AnsiColors.RESET },
            annotation = { AnsiColors.fg256(136) + it + AnsiColors.RESET },
            diffAdd = { AnsiColors.fg256(28) + it + AnsiColors.RESET },
            diffRemove = { AnsiColors.fg256(160) + it + AnsiColors.RESET },
            diffHeader = { AnsiColors.fg256(25) + it + AnsiColors.RESET },
            default = { AnsiColors.fg256(235) + it + AnsiColors.RESET },
        ),
    )

    public val MINIMAL: PiThemePalette = PiThemePalette(
        name = "minimal",
        accentFg = AnsiColors.fg256(252),
        successFg = AnsiColors.fg256(250),
        warningFg = AnsiColors.fg256(248),
        errorFg = AnsiColors.fg256(203),
        userLabelFg = AnsiColors.fg256(255),
        thinkingFg = AnsiColors.fg256(244),
        bashBorderFg = AnsiColors.fg256(246),
        borderDimFg = AnsiColors.fg256(240),
        diffAddFg = AnsiColors.fg256(108),
        diffRemoveFg = AnsiColors.fg256(174),
        diffAddHighlightBg = AnsiColors.bg256(236),
        diffRemoveHighlightBg = AnsiColors.bg256(236),
        toolBadgeFg = AnsiColors.fg256(248),
        dirFg = AnsiColors.fg256(252),
        syntax = SyntaxTheme(
            keyword = { AnsiColors.bold(it) },
            type = { it },
            string = { AnsiColors.fg256(248) + it + AnsiColors.RESET },
            number = { AnsiColors.fg256(250) + it + AnsiColors.RESET },
            comment = { AnsiColors.dim(it) },
            function = { it },
            property = { it },
            annotation = { AnsiColors.dim(it) },
            diffAdd = { AnsiColors.fg256(108) + it + AnsiColors.RESET },
            diffRemove = { AnsiColors.fg256(174) + it + AnsiColors.RESET },
            diffHeader = { AnsiColors.bold(it) },
            default = { it },
        ),
    )

    public val BUILT_IN: Map<String, PiThemePalette> = linkedMapOf(
        "dark" to DARK,
        "light" to LIGHT,
        "minimal" to MINIMAL,
    )
}

/**
 * Loads built-in (`dark`, `light`, `minimal`) and custom JSON themes from `<agentDir>/themes/<name>.json`.
 */
public object ThemeLoader {
    public fun themesDir(agentDir: String? = null, fs: FileSystem = defaultFileSystem()): String {
        val dir = agentDir ?: fs.resolve(userHomeDir(), ".pi/agent")
        return fs.resolve(dir, "themes")
    }

    public fun listAvailableNames(agentDir: String? = null, fs: FileSystem = defaultFileSystem()): List<String> {
        val names = LinkedHashSet<String>(PiThemePalettes.BUILT_IN.keys)
        val dir = themesDir(agentDir, fs)
        if (fs.exists(dir) && fs.isDirectory(dir)) {
            for (entry in fs.listDir(dir)) {
                if (!entry.isDirectory && entry.name.endsWith(".json", ignoreCase = true)) {
                    names += entry.name.removeSuffix(".json")
                }
            }
        }
        return names.toList()
    }

    public fun load(
        name: String,
        agentDir: String? = null,
        fs: FileSystem = defaultFileSystem(),
    ): PiThemePalette? {
        val clean = name.trim().lowercase()
        if (clean.isEmpty()) return null
        val customPath = fs.resolve(themesDir(agentDir, fs), "$clean.json")
        if (fs.exists(customPath) && fs.isFile(customPath)) {
            val raw = runCatching { fs.readText(customPath) }.getOrNull()
            if (raw != null) {
                parseThemeJson(clean, raw)?.let { return it }
            }
        }
        return PiThemePalettes.BUILT_IN[clean]
    }

    public fun parseThemeJson(name: String, rawJson: String): PiThemePalette? {
        val obj = runCatching { PiAiJson.parseToJsonElement(rawJson) as? JsonObject }.getOrNull() ?: return null
        val baseName = (obj["extends"] as? JsonPrimitive)?.contentOrNull?.lowercase() ?: "dark"
        val base = PiThemePalettes.BUILT_IN[baseName] ?: PiThemePalettes.DARK
        val colors = (obj["colors"] as? JsonObject) ?: obj

        fun fg(key: String, fallback: String): String =
            parseColorToken((colors[key] as? JsonPrimitive)?.contentOrNull, isBg = false) ?: fallback

        fun bg(key: String, fallback: String): String =
            parseColorToken((colors[key] as? JsonPrimitive)?.contentOrNull, isBg = true) ?: fallback

        return base.copy(
            name = (obj["name"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: name,
            accentFg = fg("accent", base.accentFg),
            successFg = fg("success", base.successFg),
            warningFg = fg("warning", base.warningFg),
            errorFg = fg("error", base.errorFg),
            userLabelFg = fg("userLabel", base.userLabelFg),
            thinkingFg = fg("thinking", base.thinkingFg),
            bashBorderFg = fg("bashBorder", base.bashBorderFg),
            borderDimFg = fg("border", base.borderDimFg),
            diffAddFg = fg("diffAdd", base.diffAddFg),
            diffRemoveFg = fg("diffRemove", base.diffRemoveFg),
            diffAddHighlightBg = bg("diffAddHighlightBg", base.diffAddHighlightBg),
            diffRemoveHighlightBg = bg("diffRemoveHighlightBg", base.diffRemoveHighlightBg),
            toolBadgeFg = fg("toolBadge", base.toolBadgeFg),
            dirFg = fg("dir", base.dirFg),
        )
    }

    internal fun parseColorToken(raw: String?, isBg: Boolean): String? {
        val s = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (s.startsWith("#")) {
            val rgb = AnsiColors.parseHexRgb(s) ?: return null
            return if (isBg) AnsiColors.bgRgb(rgb.r, rgb.g, rgb.b) else AnsiColors.fgRgb(rgb.r, rgb.g, rgb.b)
        }
        val numeric = s.removePrefix("256:").toIntOrNull()
        if (numeric != null && numeric in 0..255) {
            return if (isBg) AnsiColors.bg256(numeric) else AnsiColors.fg256(numeric)
        }
        val namedIndex = when (s.lowercase()) {
            "black" -> 0
            "red" -> 1
            "green" -> 2
            "yellow" -> 3
            "blue" -> 4
            "magenta" -> 5
            "cyan" -> 6
            "white" -> 7
            "gray", "grey" -> 244
            else -> null
        } ?: return null
        return if (isBg) AnsiColors.bg256(namedIndex) else AnsiColors.fg256(namedIndex)
    }
}

/**
 * Loads user keybinding overrides from `<agentDir>/keybindings.json`.
 */
public object KeybindingsLoader {
    public fun configPath(agentDir: String? = null, fs: FileSystem = defaultFileSystem()): String {
        val dir = agentDir ?: fs.resolve(userHomeDir(), ".pi/agent")
        return fs.resolve(dir, "keybindings.json")
    }

    public fun load(agentDir: String? = null, fs: FileSystem = defaultFileSystem()): KeybindingsManager {
        val path = configPath(agentDir, fs)
        if (!fs.exists(path) || !fs.isFile(path)) {
            return KeybindingsManager(defaults = TUI_DEFAULT_KEYBINDINGS)
        }
        val raw = runCatching { fs.readText(path) }.getOrNull()
            ?: return KeybindingsManager(defaults = TUI_DEFAULT_KEYBINDINGS)
        return parseKeybindingsJson(raw)
    }

    public fun parseKeybindingsJson(rawJson: String): KeybindingsManager {
        val obj = runCatching { PiAiJson.parseToJsonElement(rawJson) as? JsonObject }.getOrNull()
            ?: return KeybindingsManager(defaults = TUI_DEFAULT_KEYBINDINGS)
        val overrides = LinkedHashMap<String, List<String>>()
        for ((action, value) in obj) {
            when (value) {
                is JsonPrimitive -> value.contentOrNull?.takeIf { it.isNotBlank() }?.let {
                    overrides[action] = listOf(it)
                }
                is JsonArray -> {
                    val keys = value.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf { s -> s.isNotBlank() } }
                    if (keys.isNotEmpty()) overrides[action] = keys
                }
                else -> Unit
            }
        }
        return KeybindingsManager(defaults = TUI_DEFAULT_KEYBINDINGS, overrides = overrides)
    }
}

/**
 * Dynamic color and style palette for Pi KMP interactive TUI mode.
 * Supports live switching across `dark`, `light`, `minimal`, and custom JSON themes.
 */
public object InteractiveTheme {
    @Volatile
    public var current: PiThemePalette = PiThemePalettes.DARK
        private set

    @Volatile
    public var version: Long = 0L
        private set

    public fun applyTheme(palette: PiThemePalette) {
        current = palette
        version++
    }

    public fun applyThemeByName(
        name: String,
        agentDir: String? = null,
        fs: FileSystem = defaultFileSystem(),
    ): Boolean {
        val loaded = ThemeLoader.load(name, agentDir, fs) ?: return false
        applyTheme(loaded)
        return true
    }

    public fun accent(text: String): String = current.accentFg + text + AnsiColors.RESET
    public fun accentBold(text: String): String = AnsiColors.bold(current.accentFg + text + AnsiColors.RESET)
    public fun dim(text: String): String = AnsiColors.dim(text)
    public fun success(text: String): String = current.successFg + text + AnsiColors.RESET
    public fun warning(text: String): String = current.warningFg + text + AnsiColors.RESET
    public fun error(text: String): String = current.errorFg + text + AnsiColors.RESET
    public fun userLabel(text: String): String = AnsiColors.bold(current.userLabelFg + text + AnsiColors.RESET)
    public fun thinking(text: String): String = AnsiColors.italic(current.thinkingFg + text + AnsiColors.RESET)
    public fun bashBorder(text: String): String = current.bashBorderFg + text + AnsiColors.RESET
    public fun toolBadge(text: String): String = current.toolBadgeFg + text + AnsiColors.RESET
    public fun dirEntry(text: String): String = AnsiColors.bold(current.dirFg + text + AnsiColors.RESET)
    public fun diffAdd(text: String): String = current.diffAddFg + text + AnsiColors.RESET
    public fun diffRemove(text: String): String = current.diffRemoveFg + text + AnsiColors.RESET
    public fun diffAddInline(text: String): String =
        current.diffAddHighlightBg + current.diffAddFg + AnsiColors.bold(text) + AnsiColors.RESET
    public fun diffRemoveInline(text: String): String =
        current.diffRemoveHighlightBg + current.diffRemoveFg + AnsiColors.bold(text) + AnsiColors.RESET

    public fun thinkingBorder(level: ThinkingLevel): (String) -> String = when (level) {
        ThinkingLevel.OFF -> { s -> current.borderDimFg + s + AnsiColors.RESET }
        ThinkingLevel.MINIMAL, ThinkingLevel.LOW -> { s -> current.accentFg + s + AnsiColors.RESET }
        ThinkingLevel.MEDIUM -> { s -> AnsiColors.fg256(75) + s + AnsiColors.RESET }
        ThinkingLevel.HIGH -> { s -> AnsiColors.fg256(141) + s + AnsiColors.RESET }
        ThinkingLevel.XHIGH, ThinkingLevel.MAX -> { s -> AnsiColors.fg256(220) + s + AnsiColors.RESET }
    }

    public fun editorTheme(level: ThinkingLevel, isBashMode: Boolean = false): EditorTheme = EditorTheme(
        borderColor = if (isBashMode) ::bashBorder else thinkingBorder(level),
        selectList = SelectListTheme(
            selectedPrefix = { current.accentFg + it + AnsiColors.RESET },
            selectedText = { AnsiColors.bold(current.accentFg + it + AnsiColors.RESET) },
        ),
    )

    public val markdownTheme: MarkdownTheme
        get() = MarkdownTheme(
            heading = { _, txt -> AnsiColors.bold(current.accentFg + txt + AnsiColors.RESET) },
            codeBlockBorder = { AnsiColors.dim(it) },
            highlightCodeLine = { line, lang ->
                if (SyntaxHighlight.isSupported(lang)) {
                    SyntaxHighlight.highlightLine(line, lang, current.syntax)
                } else {
                    null
                }
            },
        )
}
