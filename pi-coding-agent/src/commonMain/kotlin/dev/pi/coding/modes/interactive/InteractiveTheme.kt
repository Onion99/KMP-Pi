package dev.pi.coding.modes.interactive

import dev.pi.ai.model.PiAiJson
import dev.pi.ai.model.ThinkingLevel
import dev.pi.coding.platform.FileSystem
import dev.pi.coding.platform.defaultFileSystem
import dev.pi.coding.platform.userHomeDir
import dev.pi.tui.components.BorderStyle
import dev.pi.tui.components.EditorKineticPalette
import dev.pi.tui.components.EditorTheme
import dev.pi.tui.components.MarkdownTheme
import dev.pi.tui.components.SelectListTheme
import dev.pi.tui.components.SettingsListTheme
import dev.pi.tui.input.KeybindingsManager
import dev.pi.tui.input.TUI_DEFAULT_KEYBINDINGS
import dev.pi.tui.util.AnsiColors
import dev.pi.tui.util.RgbColor
import dev.pi.tui.util.SyntaxHighlight
import dev.pi.tui.util.SyntaxTheme
import dev.pi.tui.util.truncateToWidth
import dev.pi.tui.util.visibleWidth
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
    val fgPrimary: String = "",
    val fgSecondary: String = AnsiColors.fg256(248),
    val fgMuted: String = AnsiColors.fg256(243),
    val bgSurface1: String = "",
    val bgSurface2: String = "",
    val bgSelected: String = AnsiColors.bg256(24),
    val bgBadge: String = AnsiColors.bg256(236),
    val borderFocusFg: String = accentFg,
    val diffAddBg: String = "",
    val diffRemoveBg: String = "",
    val codeInlineFg: String = AnsiColors.fg256(215),
    val codeBlockDefaultFg: String = fgPrimary,
    val thinkingLowFg: String = accentFg,
    val thinkingMediumFg: String = accentFg,
    val thinkingHighFg: String = toolBadgeFg,
    val thinkingMaxFg: String = warningFg,
    val trackMutedFg: String = borderDimFg,
)

public object PiThemePalettes {
    private fun precomputedSyntaxTheme(
        keywordHex: String,
        typeHex: String,
        stringHex: String,
        numberHex: String,
        commentHex: String,
        functionHex: String,
        propertyHex: String,
        annotationHex: String,
        diffAddHex: String,
        diffRemoveHex: String,
        diffHeaderHex: String,
        defaultHex: String,
    ): SyntaxTheme {
        val kw = AnsiColors.fgHex(keywordHex)
        val ty = AnsiColors.fgHex(typeHex)
        val st = AnsiColors.fgHex(stringHex)
        val nu = AnsiColors.fgHex(numberHex)
        val co = AnsiColors.fgHex(commentHex)
        val fn = AnsiColors.fgHex(functionHex)
        val pr = AnsiColors.fgHex(propertyHex)
        val an = AnsiColors.fgHex(annotationHex)
        val da = AnsiColors.fgHex(diffAddHex)
        val dr = AnsiColors.fgHex(diffRemoveHex)
        val dh = AnsiColors.fgHex(diffHeaderHex)
        val df = AnsiColors.fgHex(defaultHex)
        return SyntaxTheme(
            keyword = { "$kw$it\u001B[39m" },
            type = { "$ty$it\u001B[39m" },
            string = { "$st$it\u001B[39m" },
            number = { "$nu$it\u001B[39m" },
            comment = { "$co$it\u001B[39m" },
            function = { "$fn$it\u001B[39m" },
            property = { "$pr$it\u001B[39m" },
            annotation = { "$an$it\u001B[39m" },
            diffAdd = { "$da$it\u001B[39m" },
            diffRemove = { "$dr$it\u001B[39m" },
            diffHeader = { "$dh$it\u001B[39m" },
            default = { "$df$it\u001B[39m" },
        )
    }

    public val DARK: PiThemePalette = PiThemePalette(
        name = "dark",
        accentFg = AnsiColors.fgHex("#58A6FF"),
        successFg = AnsiColors.fgHex("#3FB950"),
        warningFg = AnsiColors.fgHex("#D29922"),
        errorFg = AnsiColors.fgHex("#F85149"),
        userLabelFg = AnsiColors.fgHex("#79C0FF"),
        thinkingFg = AnsiColors.fgHex("#8B949E"),
        bashBorderFg = AnsiColors.fgHex("#D29922"),
        borderDimFg = AnsiColors.fgHex("#303848"),
        diffAddFg = AnsiColors.fgHex("#7EE787"),
        diffRemoveFg = AnsiColors.fgHex("#FFA198"),
        diffAddHighlightBg = AnsiColors.bgHex("#1F5236"),
        diffRemoveHighlightBg = AnsiColors.bgHex("#61232B"),
        toolBadgeFg = AnsiColors.fgHex("#BC8CFF"),
        dirFg = AnsiColors.fgHex("#79C0FF"),
        syntax = precomputedSyntaxTheme(
            keywordHex = "#FF7B72",
            typeHex = "#79C0FF",
            stringHex = "#A5D6FF",
            numberHex = "#79C0FF",
            commentHex = "#8B949E",
            functionHex = "#D2A8FF",
            propertyHex = "#79C0FF",
            annotationHex = "#E3B341",
            diffAddHex = "#7EE787",
            diffRemoveHex = "#FFA198",
            diffHeaderHex = "#58A6FF",
            defaultHex = "#E6EDF3",
        ),
        fgPrimary = AnsiColors.fgHex("#E6EDF3"),
        fgSecondary = AnsiColors.fgHex("#9DA7B3"),
        fgMuted = AnsiColors.fgHex("#848D9A"),
        bgSurface1 = AnsiColors.bgHex("#181E29"),
        bgSurface2 = AnsiColors.bgHex("#141923"),
        bgSelected = AnsiColors.bgHex("#1E334D"),
        bgBadge = AnsiColors.bgHex("#232B3A"),
        borderFocusFg = AnsiColors.fgHex("#58A6FF"),
        diffAddBg = AnsiColors.bgHex("#12261E"),
        diffRemoveBg = AnsiColors.bgHex("#2B1619"),
        codeInlineFg = AnsiColors.fgHex("#FFA657"),
        codeBlockDefaultFg = AnsiColors.fgHex("#E6EDF3"),
        thinkingLowFg = AnsiColors.fgHex("#58A6FF"),
        thinkingMediumFg = AnsiColors.fgHex("#79C0FF"),
        thinkingHighFg = AnsiColors.fgHex("#BC8CFF"),
        thinkingMaxFg = AnsiColors.fgHex("#E3B341"),
        trackMutedFg = AnsiColors.fgHex("#444D5E"),
    )

    public val LIGHT: PiThemePalette = PiThemePalette(
        name = "light",
        accentFg = AnsiColors.fgHex("#0969DA"),
        successFg = AnsiColors.fgHex("#1A7F37"),
        warningFg = AnsiColors.fgHex("#9A6700"),
        errorFg = AnsiColors.fgHex("#CF222E"),
        userLabelFg = AnsiColors.fgHex("#0550AE"),
        thinkingFg = AnsiColors.fgHex("#57606A"),
        bashBorderFg = AnsiColors.fgHex("#9A6700"),
        borderDimFg = AnsiColors.fgHex("#C8D1DA"),
        diffAddFg = AnsiColors.fgHex("#116329"),
        diffRemoveFg = AnsiColors.fgHex("#82071E"),
        diffAddHighlightBg = AnsiColors.bgHex("#ABF2BC"),
        diffRemoveHighlightBg = AnsiColors.bgHex("#FFCECB"),
        toolBadgeFg = AnsiColors.fgHex("#8250DF"),
        dirFg = AnsiColors.fgHex("#0550AE"),
        syntax = precomputedSyntaxTheme(
            keywordHex = "#CF222E",
            typeHex = "#0550AE",
            stringHex = "#0A3069",
            numberHex = "#0550AE",
            commentHex = "#6E7781",
            functionHex = "#8250DF",
            propertyHex = "#0550AE",
            annotationHex = "#953800",
            diffAddHex = "#116329",
            diffRemoveHex = "#82071E",
            diffHeaderHex = "#0969DA",
            defaultHex = "#1F2328",
        ),
        fgPrimary = AnsiColors.fgHex("#1F2328"),
        fgSecondary = AnsiColors.fgHex("#57606A"),
        fgMuted = AnsiColors.fgHex("#57606A"),
        bgSurface1 = AnsiColors.bgHex("#EEF2F7"),
        bgSurface2 = AnsiColors.bgHex("#F1F4F8"),
        bgSelected = AnsiColors.bgHex("#D8EAFE"),
        bgBadge = AnsiColors.bgHex("#E4E9F0"),
        borderFocusFg = AnsiColors.fgHex("#0969DA"),
        diffAddBg = AnsiColors.bgHex("#E6FFEC"),
        diffRemoveBg = AnsiColors.bgHex("#FFEBE9"),
        codeInlineFg = AnsiColors.fgHex("#953800"),
        codeBlockDefaultFg = AnsiColors.fgHex("#1F2328"),
        thinkingLowFg = AnsiColors.fgHex("#0969DA"),
        thinkingMediumFg = AnsiColors.fgHex("#1B7C83"),
        thinkingHighFg = AnsiColors.fgHex("#8250DF"),
        thinkingMaxFg = AnsiColors.fgHex("#9A6700"),
        trackMutedFg = AnsiColors.fgHex("#B8C2CC"),
    )

    public val MINIMAL: PiThemePalette = PiThemePalette(
        name = "minimal",
        accentFg = AnsiColors.fg256(252),
        successFg = AnsiColors.fg256(108),
        warningFg = AnsiColors.fg256(215),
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
            string = { AnsiColors.fg256(248) + it + "\u001B[39m" },
            number = { AnsiColors.fg256(250) + it + "\u001B[39m" },
            comment = { AnsiColors.dim(it) },
            function = { it },
            property = { it },
            annotation = { AnsiColors.dim(it) },
            diffAdd = { AnsiColors.fg256(108) + it + "\u001B[39m" },
            diffRemove = { AnsiColors.fg256(174) + it + "\u001B[39m" },
            diffHeader = { AnsiColors.bold(it) },
            default = { it },
        ),
        fgPrimary = "",
        fgSecondary = AnsiColors.fg256(246),
        fgMuted = AnsiColors.fg256(242),
        bgSurface1 = "",
        bgSurface2 = "",
        bgSelected = AnsiColors.bg256(238),
        bgBadge = AnsiColors.bg256(236),
        borderFocusFg = AnsiColors.fg256(252),
        diffAddBg = "",
        diffRemoveBg = "",
        codeInlineFg = AnsiColors.fg256(252),
        codeBlockDefaultFg = "",
        thinkingLowFg = AnsiColors.fg256(248),
        thinkingMediumFg = AnsiColors.fg256(250),
        thinkingHighFg = AnsiColors.fg256(253),
        thinkingMaxFg = AnsiColors.fg256(255),
        trackMutedFg = AnsiColors.fg256(240),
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

        val accent = fg("accent", base.accentFg)
        return base.copy(
            name = (obj["name"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: name,
            accentFg = accent,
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
            fgPrimary = fg("fgPrimary", base.fgPrimary),
            fgSecondary = fg("fgSecondary", base.fgSecondary),
            fgMuted = fg("fgMuted", base.fgMuted),
            bgSurface1 = bg("surface1", base.bgSurface1),
            bgSurface2 = bg("surface2", base.bgSurface2),
            bgSelected = bg("selectedBg", base.bgSelected),
            bgBadge = bg("badgeBg", base.bgBadge),
            borderFocusFg = fg("borderFocus", accent),
            diffAddBg = bg("diffAddBg", base.diffAddBg),
            diffRemoveBg = bg("diffRemoveBg", base.diffRemoveBg),
            codeInlineFg = fg("codeInline", base.codeInlineFg),
            codeBlockDefaultFg = fg("codeBlock", base.codeBlockDefaultFg),
            thinkingLowFg = fg("thinkingLow", accent),
            thinkingMediumFg = fg("thinkingMedium", base.thinkingMediumFg),
            thinkingHighFg = fg("thinkingHigh", base.thinkingHighFg),
            thinkingMaxFg = fg("thinkingMax", base.thinkingMaxFg),
            trackMutedFg = fg("trackMuted", base.trackMutedFg),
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

    private fun fgWrap(code: String, text: String): String =
        if (code.isEmpty()) text else "$code$text\u001B[39m"

    public fun primary(text: String): String = fgWrap(current.fgPrimary, text)
    public fun secondary(text: String): String = fgWrap(current.fgSecondary, text)
    public fun muted(text: String): String = fgWrap(current.fgMuted, text)
    public fun borderSubtle(text: String): String = fgWrap(current.borderDimFg, text)
    public fun borderFocus(text: String): String = fgWrap(current.borderFocusFg, text)

    public fun accent(text: String): String = current.accentFg + text + AnsiColors.RESET
    public fun accentBold(text: String): String = AnsiColors.bold(current.accentFg + text + AnsiColors.RESET)
    public fun dim(text: String): String = if (current.fgMuted.isNotEmpty()) fgWrap(current.fgMuted, text) else AnsiColors.dim(text)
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

    public fun fillSurface(line: String, width: Int, bgCode: String): String {
        val fitted = truncateToWidth(line, width, ellipsis = "", pad = true)
        return applyBg(fitted, bgCode)
    }

    public fun applyBg(text: String, bgCode: String): String {
        if (bgCode.isEmpty()) return text
        val reset = AnsiColors.RESET
        val first = text.indexOf(reset)
        if (first < 0) {
            return buildString(bgCode.length + text.length + reset.length) {
                append(bgCode)
                append(text)
                append(reset)
            }
        }
        val sb = StringBuilder(bgCode.length * 4 + text.length + reset.length)
        sb.append(bgCode)
        var pos = 0
        var idx = first
        val resetLen = reset.length
        while (idx >= 0) {
            val after = idx + resetLen
            sb.append(text, pos, after)
            sb.append(bgCode)
            pos = after
            idx = text.indexOf(reset, pos)
        }
        if (pos < text.length) sb.append(text, pos, text.length)
        sb.append(reset)
        return sb.toString()
    }

    public fun surface1Bg(text: String): String = applyBg(text, current.bgSurface1)
    public fun surface2Bg(text: String): String = applyBg(text, current.bgSurface2)
    public fun selectedBg(text: String): String = applyBg(text, current.bgSelected)

    public fun progressBar(pct: Int, barWidth: Int): String {
        val safeW = barWidth.coerceAtLeast(4)
        val filled = ((pct.coerceIn(0, 100) / 100.0) * safeW).toInt().coerceIn(0, safeW)
        val fillFg = when {
            pct >= 90 -> current.errorFg
            pct >= 70 -> current.warningFg
            else -> current.accentFg
        }
        return fillFg + "━".repeat(filled) + current.trackMutedFg + "─".repeat(safeW - filled) + "\u001B[39m"
    }

    public fun trackMuted(text: String): String = fgWrap(current.trackMutedFg, text)

    public fun effortColor(level: ThinkingLevel): (String) -> String = when (level) {
        ThinkingLevel.OFF -> ::secondary
        ThinkingLevel.MINIMAL, ThinkingLevel.LOW -> { s -> fgWrap(current.thinkingLowFg, s) }
        ThinkingLevel.MEDIUM -> { s -> fgWrap(current.thinkingMediumFg, s) }
        ThinkingLevel.HIGH -> { s -> fgWrap(current.thinkingHighFg, s) }
        ThinkingLevel.XHIGH, ThinkingLevel.MAX -> { s -> fgWrap(current.thinkingMaxFg, s) }
    }

    public fun thinkingBorder(level: ThinkingLevel): (String) -> String = when (level) {
        ThinkingLevel.OFF -> { s -> fgWrap(current.borderDimFg, s) }
        ThinkingLevel.MINIMAL, ThinkingLevel.LOW -> { s -> fgWrap(current.thinkingLowFg, s) }
        ThinkingLevel.MEDIUM -> { s -> fgWrap(current.thinkingMediumFg, s) }
        ThinkingLevel.HIGH -> { s -> fgWrap(current.thinkingHighFg, s) }
        ThinkingLevel.XHIGH, ThinkingLevel.MAX -> { s -> fgWrap(current.thinkingMaxFg, s) }
    }

    public fun selectListTheme(): SelectListTheme = SelectListTheme(
        selectedPrefix = { AnsiColors.bold(fgWrap(current.accentFg, it)) },
        selectedText = { AnsiColors.bold(fgWrap(current.fgPrimary.ifEmpty { current.accentFg }, it)) },
        selectedBg = { row -> applyBg(row, current.bgSelected) },
        normalText = { primary(it) },
        description = { secondary(it) },
        scrollInfo = { muted(it) },
        noMatch = { muted(it) },
    )

    public fun settingsListTheme(): SettingsListTheme = SettingsListTheme(
        selectedPrefix = { AnsiColors.bold(fgWrap(current.accentFg, it)) },
        selectedText = { AnsiColors.bold(primary(it)) },
        selectedBg = { row -> applyBg(row, current.bgSelected) },
        normalText = { primary(it) },
        valueSelected = { AnsiColors.bold(fgWrap(current.accentFg, it)) },
        valueNormal = { secondary(it) },
        description = { secondary(it) },
        hint = { muted(it) },
    )

    public fun editorKineticPalette(isBashMode: Boolean = false): EditorKineticPalette {
        val base = when (current.name.lowercase()) {
            "light" -> EditorKineticPalette.LIGHT
            "minimal" -> EditorKineticPalette.MINIMAL
            else -> EditorKineticPalette.DARK
        }
        if (!isBashMode) return base
        return when (current.name.lowercase()) {
            "light" -> base.copy(
                hot = RgbColor(154, 78, 0),
                peak = RgbColor(180, 108, 0),
                accent = RgbColor(154, 103, 0),
                pillHighlightBg = RgbColor(250, 232, 196),
                pillComboBg = RgbColor(246, 218, 168),
            )
            "minimal" -> base
            else -> base.copy(
                hot = RgbColor(255, 248, 220),
                peak = RgbColor(255, 206, 108),
                accent = RgbColor(210, 153, 34),
                pillHighlightBg = RgbColor(86, 62, 24),
                pillComboBg = RgbColor(112, 78, 28),
            )
        }
    }

    public fun editorTheme(
        level: ThinkingLevel,
        isBashMode: Boolean = false,
        autocompleteAbove: Boolean = false,
    ): EditorTheme = EditorTheme(
        borderColor = if (isBashMode) ::bashBorder else thinkingBorder(level),
        selectList = selectListTheme(),
        borderStyle = BorderStyle.ROUNDED,
        surfaceBg = { row -> applyBg(row, current.bgSurface1) },
        promptPrefix = if (isBashMode) AnsiColors.bold(fgWrap(current.bashBorderFg, "!")) + " " else AnsiColors.bold(fgWrap(current.accentFg, "›")) + " ",
        placeholderStyle = { muted(it) },
        autocompleteAbove = autocompleteAbove,
        autocompleteBg = { row -> applyBg(row, current.bgSurface2) },
        kineticPalette = editorKineticPalette(isBashMode),
    )

    public val markdownTheme: MarkdownTheme
        get() = MarkdownTheme(
            heading = { level, txt ->
                val col = if (level <= 2) current.accentFg else current.userLabelFg
                AnsiColors.bold(fgWrap(col, txt))
            },
            codeInline = { fgWrap(current.codeInlineFg, it) },
            codeBlock = { fgWrap(current.codeBlockDefaultFg, it) },
            highlightCodeLine = { line, lang ->
                SyntaxHighlight.highlightLineIfSupported(line, lang, current.syntax)
            },
            codeBlockBorder = { borderSubtle(it) },
            codeBlockHeader = { lang, innerW ->
                val boxW = innerW.coerceAtLeast(8)
                val langTag = if (lang.isNotEmpty()) " ${fgWrap(current.accentFg, lang)} " else ""
                val dashes = (boxW - 2 - visibleWidth(langTag)).coerceAtLeast(0)
                borderSubtle("╭─") + langTag + borderSubtle("─".repeat(dashes))
            },
            codeBlockFooter = { innerW ->
                val boxW = innerW.coerceAtLeast(8)
                borderSubtle("╰" + "─".repeat((boxW - 1).coerceAtLeast(1)))
            },
            codeBlockLinePrefix = { borderSubtle("│") },
            codeBlockLineBg = { styledCode, codeW ->
                val targetW = (codeW - 2).coerceAtLeast(4)
                val inner = " " + truncateToWidth(styledCode, targetW, ellipsis = "", pad = true) + " "
                applyBg(inner, current.bgSurface2)
            },
            quote = { AnsiColors.italic(secondary(it)) },
            quoteBorder = { borderSubtle(it) },
            listBullet = { fgWrap(current.accentFg, it) },
            link = { text, url -> AnsiColors.underline(fgWrap(current.accentFg, AnsiColors.hyperlink(text, url))) },
            hr = { borderSubtle(it) },
            tableBorder = { borderSubtle(it) },
            tableHeader = { AnsiColors.bold(primary(it)) },
            defaultText = { primary(it) },
        )
}
