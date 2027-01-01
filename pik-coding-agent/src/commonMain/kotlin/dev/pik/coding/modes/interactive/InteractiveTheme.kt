package dev.pik.coding.modes.interactive

import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.util.PikLock
import dev.pik.ai.util.createPikLock
import dev.pik.coding.i18n.S
import dev.pik.coding.i18n.UiRenderClock
import dev.pik.coding.platform.FileSystem
import dev.pik.coding.platform.defaultFileSystem
import dev.pik.coding.platform.resolveAgentDir
import dev.pik.tui.components.BorderStyle
import dev.pik.tui.components.EditorKineticPalette
import dev.pik.tui.components.EditorTheme
import dev.pik.tui.components.MarkdownTheme
import dev.pik.tui.components.SelectListTheme
import dev.pik.tui.components.SettingsListTheme
import dev.pik.tui.input.KeybindingsManager
import dev.pik.tui.input.TUI_DEFAULT_KEYBINDINGS
import dev.pik.tui.util.AnsiColors
import dev.pik.tui.util.RgbColor
import dev.pik.tui.util.SyntaxHighlight
import dev.pik.tui.util.SyntaxTheme
import dev.pik.tui.util.truncateToWidth
import dev.pik.tui.util.visibleWidth
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlin.concurrent.Volatile
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Spatial and border grammar for Pik interactive themes:
 * - [HAIRLINE]: Direction A / v2 hairline — inset 1/8 hairline left edge (`▏`), unbroken RGB-feathered
 *   horizontal hairlines, quiet split Inspector rail.
 * - [WATERCOLOR]: Direction B (水彩宣纸) — borderless watercolor wash surfaces, continuous top-rule
 *   composer plinth, borderless parchment Inspector rail.
 * - [MONOLITH]: Direction C (圣殿长廊) — centered 88-col symmetrical reading corridor with generous
 *   negative space, horizontal stanza rules, and on-demand `Ctrl+B` Inspector drawer.
 * - [CLASSIC_BOXED]: Legacy classic rounded-box design — 4-sided `╭─╮│╰─╯` rounded composer & modals,
 *   full-width `▎` user rail, semi-open rounded code blocks, and `┆` thinking guide.
 */
public enum class PikTuiStyle {
    HAIRLINE,
    WATERCOLOR,
    MONOLITH,
    CLASSIC_BOXED,
}

/**
 * Corner and surface framing geometry decoupled from color palette and layout mode:
 * - [OPEN_ARC]: Direction B (柔弧半开放 · Architectural Open-Arc) — full 4-corner feathered rounded
 *   frames (`╭─╮│╰─╯`) on interactive/floating surfaces (Composer, Modals, Welcome card,
 *   Autocomplete) and open-right curved editorial arcs (`╭─` / `│` / `╰─`) on reading-flow blocks
 *   (User card, Thinking, Code, Diff, Bash, Inspector) to preserve maximum line width.
 * - [SOFT_ROUNDED]: Direction A (微光圆角绘卷 · Luminous Soft-Rounded) — full 4-corner feathered
 *   rounded frames across both interactive containers and content cards.
 * - [MATTE_PILL]: Direction C (磨砂胶囊块 · Half-Block Matte Pill) — borderless `▗▄▖`/`▝▀▘` soft-
 *   cornered matte surfaces on static content cards with feathered rounded focus containers.
 * - [SHARP]: Pure orthogonal flat hairlines (`─`, `│`, `▏`) with zero rounded corners.
 */
public enum class PikCornerStyle {
    OPEN_ARC,
    SOFT_ROUNDED,
    MATTE_PILL,
    SHARP,
}

public data class PikThemePalette(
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
    val style: PikTuiStyle = PikTuiStyle.HAIRLINE,
    val cornerStyle: PikCornerStyle = PikCornerStyle.OPEN_ARC,
    val description: String = "",
    val isLight: Boolean = false,
    val isGrisPalette: Boolean = false,
    val isNevaPalette: Boolean = false,
    val bgCanvas: String = "",
    val bgInspector: String = bgSurface2,
    val bgComposer: String = bgSurface1,
    val bgModal: String = bgSurface2,
    val accentSoftFg: String = accentFg,
    val useFeatheredRules: Boolean = true,
    val ruleEdgeRgb: RgbColor = RgbColor(26, 28, 39),
    val ruleMidRgb: RgbColor = RgbColor(45, 44, 60),
    val ruleSoftRgb: RgbColor = RgbColor(79, 73, 94),
    val ruleAccentRgb: RgbColor = RgbColor(222, 126, 145),
    val chapterOffRgb: RgbColor = RgbColor(143, 139, 153),
    val chapterLowRgb: RgbColor = RgbColor(132, 176, 202),
    val chapterMediumRgb: RgbColor = RgbColor(126, 183, 160),
    val chapterHighRgb: RgbColor = RgbColor(222, 126, 145),
    val chapterMaxRgb: RgbColor = RgbColor(232, 201, 130),
    val bashRgb: RgbColor = RgbColor(229, 198, 130),
)

public object PikThemePalettes {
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

    /**
     * Built-in `dark` theme: Direction A Neva Dark (`墨蚀玄夜 · Atmospheric Hairline`).
     * Sumi-obsidian painted canvas (`#0F1115`), luminous wolf-snow ink (`#F2EFE9`), single Alba
     * vermilion focus thread (`#E86A58`) decoupled from cool carmine errors (`#F26D8F`), and
     * Neva four-season thinking effort progression (Winter / Summer / Autumn / Dawn).
     */
    public val DARK: PikThemePalette = PikThemePalette(
        name = "dark",
        description = "Neva Dark · 墨蚀玄夜 (Obsidian hairline)",
        style = PikTuiStyle.HAIRLINE,
        isLight = false,
        isGrisPalette = false,
        isNevaPalette = true,
        accentFg = AnsiColors.fgHex("#E86A58"),
        accentSoftFg = AnsiColors.fgHex("#B3594D"),
        successFg = AnsiColors.fgHex("#72BD98"),
        warningFg = AnsiColors.fgHex("#E5B869"),
        errorFg = AnsiColors.fgHex("#F26D8F"),
        userLabelFg = AnsiColors.fgHex("#EC7867"),
        thinkingFg = AnsiColors.fgHex("#878596"),
        bashBorderFg = AnsiColors.fgHex("#E5B869"),
        borderDimFg = AnsiColors.fgHex("#2D313D"),
        diffAddFg = AnsiColors.fgHex("#7ED4A8"),
        diffRemoveFg = AnsiColors.fgHex("#F58AA6"),
        diffAddHighlightBg = AnsiColors.bgHex("#204535"),
        diffRemoveHighlightBg = AnsiColors.bgHex("#522335"),
        toolBadgeFg = AnsiColors.fgHex("#B89AD4"),
        dirFg = AnsiColors.fgHex("#7FB3CC"),
        syntax = precomputedSyntaxTheme(
            keywordHex = "#E86A58",
            typeHex = "#72BD98",
            stringHex = "#E5B869",
            numberHex = "#7FB3CC",
            commentHex = "#858492",
            functionHex = "#93C4DB",
            propertyHex = "#CBC6BE",
            annotationHex = "#C99AD8",
            diffAddHex = "#7ED4A8",
            diffRemoveHex = "#F58AA6",
            diffHeaderHex = "#7FB3CC",
            defaultHex = "#F2EFE9",
        ),
        fgPrimary = AnsiColors.fgHex("#F2EFE9"),
        fgSecondary = AnsiColors.fgHex("#ABA8A2"),
        fgMuted = AnsiColors.fgHex("#898892"),
        bgCanvas = AnsiColors.bgHex("#0F1115"),
        bgSurface1 = AnsiColors.bgHex("#181B22"),
        bgSurface2 = AnsiColors.bgHex("#14171D"),
        bgInspector = AnsiColors.bgHex("#14171D"),
        bgComposer = AnsiColors.bgHex("#181B22"),
        bgModal = AnsiColors.bgHex("#1E222C"),
        bgSelected = AnsiColors.bgHex("#342126"),
        bgBadge = AnsiColors.bgHex("#232733"),
        borderFocusFg = AnsiColors.fgHex("#E86A58"),
        diffAddBg = AnsiColors.bgHex("#13231C"),
        diffRemoveBg = AnsiColors.bgHex("#27151C"),
        codeInlineFg = AnsiColors.fgHex("#E5B869"),
        codeBlockDefaultFg = AnsiColors.fgHex("#F2EFE9"),
        thinkingLowFg = AnsiColors.fgHex("#7FB3CC"),
        thinkingMediumFg = AnsiColors.fgHex("#72BD98"),
        thinkingHighFg = AnsiColors.fgHex("#E86A58"),
        thinkingMaxFg = AnsiColors.fgHex("#E5B869"),
        trackMutedFg = AnsiColors.fgHex("#54596B"),
        useFeatheredRules = true,
        ruleEdgeRgb = RgbColor(22, 25, 32),
        ruleMidRgb = RgbColor(45, 49, 61),
        ruleSoftRgb = RgbColor(82, 86, 102),
        ruleAccentRgb = RgbColor(232, 106, 88),
        chapterOffRgb = RgbColor(137, 136, 146),
        chapterLowRgb = RgbColor(127, 179, 204),
        chapterMediumRgb = RgbColor(114, 189, 152),
        chapterHighRgb = RgbColor(232, 106, 88),
        chapterMaxRgb = RgbColor(229, 184, 105),
        bashRgb = RgbColor(229, 184, 105),
    )

    /**
     * Built-in `light` theme: Direction A Neva Light (`冬雪晴岚 · Atmospheric Hairline`).
     * Crisp alpine-snow painted canvas (`#F3F5F7`) with glacier-mist rail (`#E8EDF2`), warm birch
     * user/composer plinth (`#ECEAE8`), Alba vermilion focus (`#B63729`) decoupled from cool deep
     * carmine errors (`#A61C48`), and Neva four-season thinking effort progression.
     */
    public val LIGHT: PikThemePalette = PikThemePalette(
        name = "light",
        description = "Neva Light · 冬雪晴岚 (Alpine snow hairline)",
        style = PikTuiStyle.HAIRLINE,
        isLight = true,
        isGrisPalette = false,
        isNevaPalette = true,
        accentFg = AnsiColors.fgHex("#B63729"),
        accentSoftFg = AnsiColors.fgHex("#C97A70"),
        successFg = AnsiColors.fgHex("#1E6A4D"),
        warningFg = AnsiColors.fgHex("#8C560D"),
        errorFg = AnsiColors.fgHex("#A61C48"),
        userLabelFg = AnsiColors.fgHex("#B63729"),
        thinkingFg = AnsiColors.fgHex("#5E6470"),
        bashBorderFg = AnsiColors.fgHex("#8C560D"),
        borderDimFg = AnsiColors.fgHex("#C7D0DA"),
        diffAddFg = AnsiColors.fgHex("#16593F"),
        diffRemoveFg = AnsiColors.fgHex("#8C183E"),
        diffAddHighlightBg = AnsiColors.bgHex("#C1E2CE"),
        diffRemoveHighlightBg = AnsiColors.bgHex("#ECC2CF"),
        toolBadgeFg = AnsiColors.fgHex("#6E4685"),
        dirFg = AnsiColors.fgHex("#245B7A"),
        syntax = precomputedSyntaxTheme(
            keywordHex = "#B63729",
            typeHex = "#1E6A4D",
            stringHex = "#8C560D",
            numberHex = "#245B7A",
            commentHex = "#606773",
            functionHex = "#245B7A",
            propertyHex = "#4A515A",
            annotationHex = "#6E4685",
            diffAddHex = "#16593F",
            diffRemoveHex = "#8C183E",
            diffHeaderHex = "#245B7A",
            defaultHex = "#1A1D22",
        ),
        fgPrimary = AnsiColors.fgHex("#1A1D22"),
        fgSecondary = AnsiColors.fgHex("#4E555E"),
        fgMuted = AnsiColors.fgHex("#5C636E"),
        bgCanvas = AnsiColors.bgHex("#F3F5F7"),
        bgSurface1 = AnsiColors.bgHex("#ECEAE8"),
        bgSurface2 = AnsiColors.bgHex("#E8EDF2"),
        bgInspector = AnsiColors.bgHex("#E8EDF2"),
        bgComposer = AnsiColors.bgHex("#ECEAE8"),
        bgModal = AnsiColors.bgHex("#DEE5EC"),
        bgSelected = AnsiColors.bgHex("#EED5D2"),
        bgBadge = AnsiColors.bgHex("#E2E7ED"),
        borderFocusFg = AnsiColors.fgHex("#B63729"),
        diffAddBg = AnsiColors.bgHex("#E3F1E9"),
        diffRemoveBg = AnsiColors.bgHex("#F7E3E9"),
        codeInlineFg = AnsiColors.fgHex("#8C560D"),
        codeBlockDefaultFg = AnsiColors.fgHex("#1A1D22"),
        thinkingLowFg = AnsiColors.fgHex("#245B7A"),
        thinkingMediumFg = AnsiColors.fgHex("#1E6A4D"),
        thinkingHighFg = AnsiColors.fgHex("#B63729"),
        thinkingMaxFg = AnsiColors.fgHex("#8C560D"),
        trackMutedFg = AnsiColors.fgHex("#8F9BA8"),
        useFeatheredRules = true,
        ruleEdgeRgb = RgbColor(233, 237, 241),
        ruleMidRgb = RgbColor(199, 208, 218),
        ruleSoftRgb = RgbColor(158, 171, 184),
        ruleAccentRgb = RgbColor(182, 55, 41),
        chapterOffRgb = RgbColor(92, 99, 110),
        chapterLowRgb = RgbColor(36, 91, 122),
        chapterMediumRgb = RgbColor(30, 106, 77),
        chapterHighRgb = RgbColor(182, 55, 41),
        chapterMaxRgb = RgbColor(140, 86, 13),
        bashRgb = RgbColor(140, 86, 13),
    )

    /**
     * Built-in `minimal` theme rebuilt on v2 monochrome orthogonal clarity (transparent canvas).
     */
    public val MINIMAL: PikThemePalette = PikThemePalette(
        name = "minimal",
        description = "Minimal · transparent mono (v2 hairline)",
        style = PikTuiStyle.HAIRLINE,
        isLight = false,
        isGrisPalette = false,
        accentFg = AnsiColors.fg256(252),
        accentSoftFg = AnsiColors.fg256(245),
        successFg = AnsiColors.fg256(108),
        warningFg = AnsiColors.fg256(180),
        errorFg = AnsiColors.fg256(174),
        userLabelFg = AnsiColors.fg256(255),
        thinkingFg = AnsiColors.fg256(244),
        bashBorderFg = AnsiColors.fg256(248),
        borderDimFg = AnsiColors.fg256(239),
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
        bgCanvas = "",
        bgSurface1 = "",
        bgSurface2 = "",
        bgInspector = "",
        bgComposer = "",
        bgModal = "",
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
        trackMutedFg = AnsiColors.fg256(242),
        useFeatheredRules = false,
    )

    /**
     * Built-in `classic-boxed` theme: preserves the original pre-v2 GitHub Dark rounded-box design
     * (4-sided rounded composer & modals, full-width `▎` user rail, semi-open rounded code blocks),
     * decoupled cleanly from the Neva-remade `DARK` palette.
     */
    public val CLASSIC_BOXED: PikThemePalette = PikThemePalette(
        name = "classic-boxed",
        description = "Classic Boxed · GitHub Dark rounded",
        style = PikTuiStyle.CLASSIC_BOXED,
        cornerStyle = PikCornerStyle.SOFT_ROUNDED,
        isLight = false,
        isGrisPalette = false,
        isNevaPalette = false,
        accentFg = AnsiColors.fgHex("#58A6FF"),
        accentSoftFg = AnsiColors.fgHex("#4A7BB8"),
        successFg = AnsiColors.fgHex("#3FB950"),
        warningFg = AnsiColors.fgHex("#D29922"),
        errorFg = AnsiColors.fgHex("#F85149"),
        userLabelFg = AnsiColors.fgHex("#79C0FF"),
        thinkingFg = AnsiColors.fgHex("#8B949E"),
        bashBorderFg = AnsiColors.fgHex("#D29922"),
        borderDimFg = AnsiColors.fgHex("#303848"),
        diffAddFg = AnsiColors.fgHex("#7EE787"),
        diffRemoveFg = AnsiColors.fgHex("#FFA198"),
        diffAddHighlightBg = AnsiColors.bgHex("#1D4A33"),
        diffRemoveHighlightBg = AnsiColors.bgHex("#59232C"),
        toolBadgeFg = AnsiColors.fgHex("#B392F0"),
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
        bgCanvas = "",
        bgSurface1 = AnsiColors.bgHex("#161C27"),
        bgSurface2 = AnsiColors.bgHex("#121721"),
        bgInspector = AnsiColors.bgHex("#121721"),
        bgComposer = AnsiColors.bgHex("#161C27"),
        bgModal = AnsiColors.bgHex("#1C2536"),
        bgSelected = AnsiColors.bgHex("#254166"),
        bgBadge = AnsiColors.bgHex("#232C3D"),
        borderFocusFg = AnsiColors.fgHex("#58A6FF"),
        diffAddBg = AnsiColors.bgHex("#12241C"),
        diffRemoveBg = AnsiColors.bgHex("#27161B"),
        codeInlineFg = AnsiColors.fgHex("#FFA657"),
        codeBlockDefaultFg = AnsiColors.fgHex("#E6EDF3"),
        thinkingLowFg = AnsiColors.fgHex("#58A6FF"),
        thinkingMediumFg = AnsiColors.fgHex("#79C0FF"),
        thinkingHighFg = AnsiColors.fgHex("#B392F0"),
        thinkingMaxFg = AnsiColors.fgHex("#E3B341"),
        trackMutedFg = AnsiColors.fgHex("#4B566B"),
        useFeatheredRules = false,
        ruleEdgeRgb = RgbColor(19, 24, 34),
        ruleMidRgb = RgbColor(48, 56, 72),
        ruleSoftRgb = RgbColor(68, 84, 112),
        ruleAccentRgb = RgbColor(88, 166, 255),
        chapterOffRgb = RgbColor(132, 141, 154),
        chapterLowRgb = RgbColor(88, 166, 255),
        chapterMediumRgb = RgbColor(121, 192, 255),
        chapterHighRgb = RgbColor(168, 138, 232),
        chapterMaxRgb = RgbColor(227, 179, 65),
        bashRgb = RgbColor(210, 153, 34),
    )

    /** Direction A: 星穹暗墨 · Nocturne Hairline (Gris velvet ink + five-chapter dusty rose/sage/cerulean/starlight) */
    public val GRIS_NOCTURNE: PikThemePalette = PikThemePalette(
        name = "gris-nocturne",
        description = "A · 星穹暗墨 (Gris hairline split)",
        style = PikTuiStyle.HAIRLINE,
        isLight = false,
        isGrisPalette = true,
        accentFg = AnsiColors.fgHex("#DE7E91"),
        accentSoftFg = AnsiColors.fgHex("#A96373"),
        successFg = AnsiColors.fgHex("#7EB7A0"),
        warningFg = AnsiColors.fgHex("#E5C682"),
        errorFg = AnsiColors.fgHex("#DE7E91"),
        userLabelFg = AnsiColors.fgHex("#DE7E91"),
        thinkingFg = AnsiColors.fgHex("#827E8E"),
        bashBorderFg = AnsiColors.fgHex("#E5C682"),
        borderDimFg = AnsiColors.fgHex("#2D2C3C"),
        diffAddFg = AnsiColors.fgHex("#86C4AB"),
        diffRemoveFg = AnsiColors.fgHex("#E890A1"),
        diffAddHighlightBg = AnsiColors.bgHex("#24473D"),
        diffRemoveHighlightBg = AnsiColors.bgHex("#4D2736"),
        toolBadgeFg = AnsiColors.fgHex("#C99ECB"),
        dirFg = AnsiColors.fgHex("#86B0C9"),
        syntax = precomputedSyntaxTheme(
            keywordHex = "#C99ECB",
            typeHex = "#7EB7A0",
            stringHex = "#E5C682",
            numberHex = "#86B0C9",
            commentHex = "#827E8E",
            functionHex = "#86B0C9",
            propertyHex = "#AEA8A2",
            annotationHex = "#DE7E91",
            diffAddHex = "#86C4AB",
            diffRemoveHex = "#E890A1",
            diffHeaderHex = "#86B0C9",
            defaultHex = "#EBE6DD",
        ),
        fgPrimary = AnsiColors.fgHex("#EBE6DD"),
        fgSecondary = AnsiColors.fgHex("#AEA8A2"),
        fgMuted = AnsiColors.fgHex("#878394"),
        bgCanvas = AnsiColors.bgHex("#11131A"),
        bgSurface1 = AnsiColors.bgHex("#181B26"),
        bgSurface2 = AnsiColors.bgHex("#141721"),
        bgInspector = AnsiColors.bgHex("#141721"),
        bgComposer = AnsiColors.bgHex("#181B26"),
        bgModal = AnsiColors.bgHex("#1E2333"),
        bgSelected = AnsiColors.bgHex("#2E344D"),
        bgBadge = AnsiColors.bgHex("#1E2230"),
        borderFocusFg = AnsiColors.fgHex("#DE7E91"),
        diffAddBg = AnsiColors.bgHex("#14231E"),
        diffRemoveBg = AnsiColors.bgHex("#251821"),
        codeInlineFg = AnsiColors.fgHex("#E5C682"),
        codeBlockDefaultFg = AnsiColors.fgHex("#EBE6DD"),
        thinkingLowFg = AnsiColors.fgHex("#84B0CA"),
        thinkingMediumFg = AnsiColors.fgHex("#7EB7A0"),
        thinkingHighFg = AnsiColors.fgHex("#DE7E91"),
        thinkingMaxFg = AnsiColors.fgHex("#E8C982"),
        trackMutedFg = AnsiColors.fgHex("#52506A"),
        useFeatheredRules = true,
        ruleEdgeRgb = RgbColor(26, 28, 39),
        ruleMidRgb = RgbColor(45, 44, 60),
        ruleSoftRgb = RgbColor(79, 73, 94),
        ruleAccentRgb = RgbColor(222, 126, 145),
        chapterOffRgb = RgbColor(143, 139, 153),
        chapterLowRgb = RgbColor(132, 176, 202),
        chapterMediumRgb = RgbColor(126, 183, 160),
        chapterHighRgb = RgbColor(222, 126, 145),
        chapterMaxRgb = RgbColor(232, 201, 130),
        bashRgb = RgbColor(229, 198, 130),
    )

    /** Direction B: 水彩宣纸 · Alabaster Watercolor (Gris warm cotton paper + borderless watercolor washes) */
    public val GRIS_WATERCOLOR: PikThemePalette = PikThemePalette(
        name = "gris-watercolor",
        description = "B · 水彩宣纸 (Gris borderless paper)",
        style = PikTuiStyle.WATERCOLOR,
        isLight = true,
        isGrisPalette = true,
        accentFg = AnsiColors.fgHex("#A94459"),
        accentSoftFg = AnsiColors.fgHex("#C98E9B"),
        successFg = AnsiColors.fgHex("#2F6C59"),
        warningFg = AnsiColors.fgHex("#845C19"),
        errorFg = AnsiColors.fgHex("#A94459"),
        userLabelFg = AnsiColors.fgHex("#A94459"),
        thinkingFg = AnsiColors.fgHex("#6C6572"),
        bashBorderFg = AnsiColors.fgHex("#845C19"),
        borderDimFg = AnsiColors.fgHex("#D6CEC4"),
        diffAddFg = AnsiColors.fgHex("#265D4B"),
        diffRemoveFg = AnsiColors.fgHex("#8F3448"),
        diffAddHighlightBg = AnsiColors.bgHex("#C8E2D5"),
        diffRemoveHighlightBg = AnsiColors.bgHex("#E8C5CC"),
        toolBadgeFg = AnsiColors.fgHex("#7E4570"),
        dirFg = AnsiColors.fgHex("#3A6280"),
        syntax = precomputedSyntaxTheme(
            keywordHex = "#7E4570",
            typeHex = "#2F6C59",
            stringHex = "#845C19",
            numberHex = "#3A6280",
            commentHex = "#6C6572",
            functionHex = "#3A6280",
            propertyHex = "#56505B",
            annotationHex = "#A94459",
            diffAddHex = "#265D4B",
            diffRemoveHex = "#8F3448",
            diffHeaderHex = "#3A6280",
            defaultHex = "#262329",
        ),
        fgPrimary = AnsiColors.fgHex("#262329"),
        fgSecondary = AnsiColors.fgHex("#56505B"),
        fgMuted = AnsiColors.fgHex("#67606D"),
        bgCanvas = AnsiColors.bgHex("#F5F1EB"),
        bgSurface1 = AnsiColors.bgHex("#EDE2DF"),
        bgSurface2 = AnsiColors.bgHex("#EAE4DC"),
        bgInspector = AnsiColors.bgHex("#EFEAE2"),
        bgComposer = AnsiColors.bgHex("#EAE4DC"),
        bgModal = AnsiColors.bgHex("#E7DFD5"),
        bgSelected = AnsiColors.bgHex("#DECAC7"),
        bgBadge = AnsiColors.bgHex("#E5DDD4"),
        borderFocusFg = AnsiColors.fgHex("#A94459"),
        diffAddBg = AnsiColors.bgHex("#E3EFE8"),
        diffRemoveBg = AnsiColors.bgHex("#F3E2E5"),
        codeInlineFg = AnsiColors.fgHex("#7E4570"),
        codeBlockDefaultFg = AnsiColors.fgHex("#262329"),
        thinkingLowFg = AnsiColors.fgHex("#3A6280"),
        thinkingMediumFg = AnsiColors.fgHex("#2F6C59"),
        thinkingHighFg = AnsiColors.fgHex("#A94459"),
        thinkingMaxFg = AnsiColors.fgHex("#845C19"),
        trackMutedFg = AnsiColors.fgHex("#A89E93"),
        useFeatheredRules = true,
        ruleEdgeRgb = RgbColor(245, 241, 235),
        ruleMidRgb = RgbColor(218, 210, 200),
        ruleSoftRgb = RgbColor(196, 186, 174),
        ruleAccentRgb = RgbColor(169, 68, 89),
        chapterOffRgb = RgbColor(113, 106, 118),
        chapterLowRgb = RgbColor(58, 98, 128),
        chapterMediumRgb = RgbColor(47, 108, 89),
        chapterHighRgb = RgbColor(169, 68, 89),
        chapterMaxRgb = RgbColor(132, 92, 25),
        bashRgb = RgbColor(132, 92, 25),
    )

    /** Direction C: 圣殿长廊 · Sacred Monolith (centered 88-col corridor + on-demand Ctrl+B drawer) */
    public val GRIS_MONOLITH: PikThemePalette = PikThemePalette(
        name = "gris-monolith",
        description = "C · 圣殿长廊 (Gris centered monolith)",
        style = PikTuiStyle.MONOLITH,
        isLight = false,
        isGrisPalette = true,
        accentFg = AnsiColors.fgHex("#E08E89"),
        accentSoftFg = AnsiColors.fgHex("#966060"),
        successFg = AnsiColors.fgHex("#7DB499"),
        warningFg = AnsiColors.fgHex("#E8CA86"),
        errorFg = AnsiColors.fgHex("#DB7687"),
        userLabelFg = AnsiColors.fgHex("#E08E89"),
        thinkingFg = AnsiColors.fgHex("#7F7C8C"),
        bashBorderFg = AnsiColors.fgHex("#E8CA86"),
        borderDimFg = AnsiColors.fgHex("#2C2E3E"),
        diffAddFg = AnsiColors.fgHex("#88C4A8"),
        diffRemoveFg = AnsiColors.fgHex("#E68B9A"),
        diffAddHighlightBg = AnsiColors.bgHex("#214539"),
        diffRemoveHighlightBg = AnsiColors.bgHex("#4D2634"),
        toolBadgeFg = AnsiColors.fgHex("#7CB0BF"),
        dirFg = AnsiColors.fgHex("#7CB0BF"),
        syntax = precomputedSyntaxTheme(
            keywordHex = "#E08E89",
            typeHex = "#7DB499",
            stringHex = "#E8CA86",
            numberHex = "#7CB0BF",
            commentHex = "#7F7C8C",
            functionHex = "#7CB0BF",
            propertyHex = "#B0ABA4",
            annotationHex = "#E8CA86",
            diffAddHex = "#88C4A8",
            diffRemoveHex = "#E68B9A",
            diffHeaderHex = "#7CB0BF",
            defaultHex = "#EFECE6",
        ),
        fgPrimary = AnsiColors.fgHex("#EFECE6"),
        fgSecondary = AnsiColors.fgHex("#B0ABA4"),
        fgMuted = AnsiColors.fgHex("#848192"),
        bgCanvas = AnsiColors.bgHex("#0D0F14"),
        bgSurface1 = AnsiColors.bgHex("#141720"),
        bgSurface2 = AnsiColors.bgHex("#171B26"),
        bgInspector = AnsiColors.bgHex("#141720"),
        bgComposer = AnsiColors.bgHex("#141720"),
        bgModal = AnsiColors.bgHex("#1B202E"),
        bgSelected = AnsiColors.bgHex("#2A3147"),
        bgBadge = AnsiColors.bgHex("#1C202E"),
        borderFocusFg = AnsiColors.fgHex("#E08E89"),
        diffAddBg = AnsiColors.bgHex("#12221D"),
        diffRemoveBg = AnsiColors.bgHex("#25171E"),
        codeInlineFg = AnsiColors.fgHex("#E8CA86"),
        codeBlockDefaultFg = AnsiColors.fgHex("#EFECE6"),
        thinkingLowFg = AnsiColors.fgHex("#7CB0BF"),
        thinkingMediumFg = AnsiColors.fgHex("#7DB499"),
        thinkingHighFg = AnsiColors.fgHex("#E08E89"),
        thinkingMaxFg = AnsiColors.fgHex("#E8CA86"),
        trackMutedFg = AnsiColors.fgHex("#50546D"),
        useFeatheredRules = true,
        ruleEdgeRgb = RgbColor(21, 23, 32),
        ruleMidRgb = RgbColor(44, 46, 62),
        ruleSoftRgb = RgbColor(84, 80, 102),
        ruleAccentRgb = RgbColor(224, 142, 137),
        chapterOffRgb = RgbColor(138, 134, 148),
        chapterLowRgb = RgbColor(124, 176, 191),
        chapterMediumRgb = RgbColor(125, 180, 153),
        chapterHighRgb = RgbColor(224, 142, 137),
        chapterMaxRgb = RgbColor(232, 202, 134),
        bashRgb = RgbColor(232, 202, 134),
    )

    public val BUILT_IN: Map<String, PikThemePalette> = linkedMapOf(
        "dark" to DARK,
        "light" to LIGHT,
        "minimal" to MINIMAL,
        "classic-boxed" to CLASSIC_BOXED,
        "gris-nocturne" to GRIS_NOCTURNE,
        "gris-watercolor" to GRIS_WATERCOLOR,
        "gris-monolith" to GRIS_MONOLITH,
    )

    public fun descriptionFor(name: String): String {
        val exact = BUILT_IN[name]
        if (exact != null) {
            val fb = exact.description.ifEmpty { "custom JSON theme" }
            return S.themeDescription(name, fb)
        }
        val trimmed = name.trim()
        val fallback = BUILT_IN[trimmed.lowercase()]?.description?.takeIf { it.isNotBlank() } ?: "custom JSON theme"
        return S.themeDescription(trimmed, fallback)
    }
}

/**
 * Unified monotonic UI render version incremented on both theme and locale mutations via a single
 * volatile read, keeping [InteractiveTheme.version] strictly dedicated to theme mutations.
 */
internal fun uiRenderVersion(): Long = UiRenderClock.version

/**
 * Loads built-in (`dark`, `light`, `minimal`, `gris-nocturne`, `gris-watercolor`, `gris-monolith`)
 * and custom JSON themes from `<agentDir>/themes/<name>.json`.
 */
public object ThemeLoader {
    public fun themesDir(agentDir: String? = null, fs: FileSystem = defaultFileSystem()): String {
        val dir = resolveAgentDir(agentDir, fs)
        return fs.resolve(dir, "themes")
    }

    public fun listAvailableNames(agentDir: String? = null, fs: FileSystem = defaultFileSystem()): List<String> {
        val names = LinkedHashSet<String>(PikThemePalettes.BUILT_IN.keys)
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
    ): PikThemePalette? {
        val clean = name.trim().lowercase()
        if (clean.isEmpty()) return null
        val customPath = fs.resolve(themesDir(agentDir, fs), "$clean.json")
        if (fs.exists(customPath) && fs.isFile(customPath)) {
            val raw = runCatching { fs.readText(customPath) }.getOrNull()
            if (raw != null) {
                parseThemeJson(clean, raw)?.let { return it }
            }
        }
        return PikThemePalettes.BUILT_IN[clean]
    }

    public fun parseThemeJson(name: String, rawJson: String): PikThemePalette? {
        val obj = runCatching { PikAiJson.parseToJsonElement(rawJson) as? JsonObject }.getOrNull() ?: return null
        val baseName = (obj["extends"] as? JsonPrimitive)?.contentOrNull?.lowercase() ?: "dark"
        val base = PikThemePalettes.BUILT_IN[baseName] ?: PikThemePalettes.DARK
        val colors = (obj["colors"] as? JsonObject) ?: obj

        fun fg(key: String, fallback: String): String =
            parseColorToken((colors[key] as? JsonPrimitive)?.contentOrNull, isBg = false) ?: fallback

        fun bg(key: String, fallback: String): String =
            parseColorToken((colors[key] as? JsonPrimitive)?.contentOrNull, isBg = true) ?: fallback

        val styleName = (obj["style"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()
        val parsedStyle = when (styleName) {
            "hairline", "a", "nocturne" -> PikTuiStyle.HAIRLINE
            "watercolor", "b", "alabaster" -> PikTuiStyle.WATERCOLOR
            "monolith", "c", "centered" -> PikTuiStyle.MONOLITH
            "classic-boxed", "boxed", "rounded" -> PikTuiStyle.CLASSIC_BOXED
            else -> base.style
        }
        val cornerName = ((obj["corners"] ?: obj["cornerStyle"]) as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()
        val parsedCornerStyle = when (cornerName) {
            "open-arc", "open", "arc", "b" -> PikCornerStyle.OPEN_ARC
            "soft-rounded", "rounded", "full", "a" -> PikCornerStyle.SOFT_ROUNDED
            "matte-pill", "pill", "matte", "c" -> PikCornerStyle.MATTE_PILL
            "sharp", "none", "flat", "square" -> PikCornerStyle.SHARP
            else -> base.cornerStyle
        }

        val accentRaw = (colors["accent"] as? JsonPrimitive)?.contentOrNull
        val accent = parseColorToken(accentRaw, isBg = false) ?: base.accentFg
        val accentRgb = accentRaw?.trim()?.takeIf { it.startsWith("#") }?.let(AnsiColors::parseHexRgb) ?: base.ruleAccentRgb
        val s1 = bg("surface1", base.bgSurface1)
        val s2 = bg("surface2", base.bgSurface2)
        return base.copy(
            name = (obj["name"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: name,
            description = (obj["description"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: base.description,
            style = parsedStyle,
            cornerStyle = parsedCornerStyle,
            accentFg = accent,
            accentSoftFg = fg("accentSoft", base.accentSoftFg),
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
            bgCanvas = bg("canvasBg", base.bgCanvas),
            bgSurface1 = s1,
            bgSurface2 = s2,
            bgInspector = bg("inspectorBg", if (s2 != base.bgSurface2) s2 else base.bgInspector),
            bgComposer = bg("composerBg", if (s1 != base.bgSurface1) s1 else base.bgComposer),
            bgModal = bg("modalBg", if (s2 != base.bgSurface2) s2 else base.bgModal),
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
            ruleAccentRgb = accentRgb,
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
        val dir = resolveAgentDir(agentDir, fs)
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
        val obj = runCatching { PikAiJson.parseToJsonElement(rawJson) as? JsonObject }.getOrNull()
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
 * Dynamic color and style palette for Pik interactive TUI mode (v2 GRIS pure-orthogonal system).
 * Supports live switching across `dark`, `light`, `minimal`, `gris-nocturne` (A), `gris-watercolor` (B),
 * `gris-monolith` (C), and custom JSON themes.
 */
public object InteractiveTheme {
    private class RuleCacheEntry(
        val width: Int,
        val peakRgb: RgbColor,
        val edgeRgb: RgbColor,
        val midRgb: RgbColor,
        val peakRatioBits: Int,
        val peakSpreadBits: Int,
        val bgCode: String,
        val peakStrengthBits: Int,
        val result: String,
    )

    private class ThemeRenderCache(
        val palette: PikThemePalette,
        val version: Long,
    ) {
        val blankCache: Array<String?> = arrayOfNulls(257)
        val spacesCache: Array<String?> = arrayOfNulls(257)
        val ruleCache: Array<RuleCacheEntry?> = arrayOfNulls(64)
    }

    private val themeLock: PikLock = createPikLock()

    @Volatile
    private var themeState: ThemeRenderCache = ThemeRenderCache(PikThemePalettes.DARK, 0L)

    public val current: PikThemePalette
        get() = themeState.palette

    public val version: Long
        get() = themeState.version

    public const val MONOLITH_MAX_COL: Int = 88

    public fun applyTheme(palette: PikThemePalette) {
        themeLock.withLock {
            themeState = ThemeRenderCache(palette, themeState.version + 1L)
            UiRenderClock.bump()
        }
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

    private const val FG_RESET: String = "\u001B[39m"

    private fun fgWrap(code: String, text: String): String {
        if (code.isEmpty()) return text
        val firstReset = text.indexOf(FG_RESET)
        if (firstReset < 0) return "$code$text$FG_RESET"
        val sb = StringBuilder(code.length * 4 + text.length + FG_RESET.length)
        sb.append(code)
        var pos = 0
        var idx = firstReset
        val resetLen = FG_RESET.length
        while (idx >= 0) {
            sb.append(text, pos, idx)
            val after = idx + resetLen
            if (after < text.length && !text.startsWith("\u001B[38;", after)) {
                sb.append(code)
            }
            pos = after
            idx = text.indexOf(FG_RESET, pos)
        }
        if (pos < text.length) sb.append(text, pos, text.length)
        sb.append(FG_RESET)
        return sb.toString()
    }

    public fun primary(text: String): String = fgWrap(current.fgPrimary, text)
    public fun secondary(text: String): String = fgWrap(current.fgSecondary, text)
    public fun muted(text: String): String = fgWrap(current.fgMuted, text)
    public fun borderSubtle(text: String): String = fgWrap(current.borderDimFg, text)
    public fun borderFocus(text: String): String = fgWrap(current.borderFocusFg, text)
    public fun accentSoft(text: String): String = fgWrap(current.accentSoftFg, text)

    public fun accent(text: String): String = fgWrap(current.accentFg, text)
    public fun accentBold(text: String): String = AnsiColors.bold(fgWrap(current.accentFg, text))
    public fun dim(text: String): String = if (current.fgMuted.isNotEmpty()) fgWrap(current.fgMuted, text) else AnsiColors.dim(text)
    public fun success(text: String): String = fgWrap(current.successFg, text)
    public fun warning(text: String): String = fgWrap(current.warningFg, text)
    public fun error(text: String): String = fgWrap(current.errorFg, text)
    public fun userLabel(text: String): String = AnsiColors.bold(fgWrap(current.userLabelFg, text))
    public fun thinking(text: String): String = AnsiColors.italic(fgWrap(current.thinkingFg, text))
    public fun bashBorder(text: String): String = fgWrap(current.bashBorderFg, text)
    public fun toolBadge(text: String): String = fgWrap(current.toolBadgeFg, text)
    public fun dirEntry(text: String): String = AnsiColors.bold(fgWrap(current.dirFg, text))
    public fun diffAdd(text: String): String = fgWrap(current.diffAddFg, text)
    public fun diffRemove(text: String): String = fgWrap(current.diffRemoveFg, text)
    public fun diffHunk(text: String): String = fgWrap(current.dirFg, text)
    public fun diffAddInline(text: String): String =
        current.diffAddHighlightBg + current.diffAddFg + AnsiColors.bold(text) + AnsiColors.RESET
    public fun diffRemoveInline(text: String): String =
        current.diffRemoveHighlightBg + current.diffRemoveFg + AnsiColors.bold(text) + AnsiColors.RESET

    public fun fillSurface(line: String, width: Int, bgCode: String): String {
        val fitted = truncateToWidth(line, width, ellipsis = "", pad = true)
        return applyBg(fitted, bgCode)
    }

    public fun fillCanvas(line: String, width: Int): String {
        val bg = current.bgCanvas
        if (bg.isEmpty()) return truncateToWidth(line, width, ellipsis = "")
        return fillSurface(line, width, bg)
    }

    public fun canvasBlank(width: Int): String {
        if (width <= 0) return ""
        val cache = themeState
        val bg = cache.palette.bgCanvas
        if (bg.isEmpty()) return ""
        if (width < cache.blankCache.size) {
            cache.blankCache[width]?.let { return it }
            val built = bg + " ".repeat(width) + AnsiColors.RESET
            cache.blankCache[width] = built
            return built
        }
        return bg + " ".repeat(width) + AnsiColors.RESET
    }

    public fun canvasSpaces(count: Int): String {
        if (count <= 0) return ""
        val cache = themeState
        val bg = cache.palette.bgCanvas
        if (count < cache.spacesCache.size) {
            cache.spacesCache[count]?.let { return it }
            val sp = " ".repeat(count)
            val built = if (bg.isEmpty()) sp else bg + sp + AnsiColors.RESET
            cache.spacesCache[count] = built
            return built
        }
        val sp = " ".repeat(count)
        return if (bg.isEmpty()) sp else bg + sp + AnsiColors.RESET
    }

    /**
     * Computes `(leftMargin, innerWidth, rightMargin)` for the active [PikTuiStyle].
     * In [PikTuiStyle.MONOLITH] on wide viewports, centers into an 88-col symmetrical sanctuary;
     * in [PikTuiStyle.HAIRLINE] and [PikTuiStyle.WATERCOLOR], uses full width cleanly.
     */
    public fun contentColumnBounds(totalWidth: Int): Triple<Int, Int, Int> {
        if (current.style == PikTuiStyle.MONOLITH && totalWidth >= MONOLITH_MAX_COL + 8) {
            val left = (totalWidth - MONOLITH_MAX_COL) / 2
            val right = totalWidth - MONOLITH_MAX_COL - left
            return Triple(left, MONOLITH_MAX_COL, right)
        }
        return Triple(0, totalWidth.coerceAtLeast(1), 0)
    }

    public fun wrapWithColumnMargins(innerLine: String, leftMargin: Int, rightMargin: Int): String {
        if (leftMargin <= 0 && rightMargin <= 0) return innerLine
        return canvasSpaces(leftMargin) + innerLine + canvasSpaces(rightMargin)
    }

    public fun applyBg(text: String, bgCode: String): String =
        applyBg(text, bgCode, current.fgPrimary)

    public fun applyBg(text: String, bgCode: String, defaultFg: String): String {
        if (bgCode.isEmpty()) return text
        val reset = AnsiColors.RESET
        val needLeadFg = defaultFg.isNotEmpty() && !text.startsWith("\u001B[38;")
        val firstReset = text.indexOf(reset)
        val firstFgReset = if (defaultFg.isNotEmpty()) text.indexOf(FG_RESET) else -1
        if (firstReset < 0 && firstFgReset < 0) {
            return buildString(bgCode.length + (if (needLeadFg) defaultFg.length else 0) + text.length + reset.length) {
                append(bgCode)
                if (needLeadFg) append(defaultFg)
                append(text)
                append(reset)
            }
        }
        val sb = StringBuilder(bgCode.length * 4 + defaultFg.length * 4 + text.length + reset.length)
        sb.append(bgCode)
        if (needLeadFg) sb.append(defaultFg)
        var pos = 0
        var nextReset = firstReset
        var nextFgReset = firstFgReset
        val resetLen = reset.length
        val fgResetLen = FG_RESET.length
        while (nextReset >= 0 || nextFgReset >= 0) {
            val pickReset = nextReset >= 0 && (nextFgReset < 0 || nextReset < nextFgReset)
            if (pickReset) {
                val after = nextReset + resetLen
                sb.append(text, pos, after)
                if (after < text.length) {
                    sb.append(bgCode)
                    if (defaultFg.isNotEmpty() && !text.startsWith("\u001B[38;", after)) {
                        sb.append(defaultFg)
                    }
                }
                pos = after
                nextReset = text.indexOf(reset, pos)
            } else {
                sb.append(text, pos, nextFgReset)
                val after = nextFgReset + fgResetLen
                if (after < text.length && !text.startsWith("\u001B[38;", after)) {
                    sb.append(defaultFg)
                }
                pos = after
                nextFgReset = text.indexOf(FG_RESET, pos)
            }
        }
        if (pos < text.length) sb.append(text, pos, text.length)
        sb.append(reset)
        return sb.toString()
    }

    public fun surface1Bg(text: String): String = applyBg(text, current.bgSurface1)
    public fun surface2Bg(text: String): String = applyBg(text, current.bgSurface2)
    public fun composerBg(text: String): String = applyBg(text, current.bgComposer)
    public fun modalBg(text: String): String = applyBg(text, current.bgModal)
    public fun selectedBg(text: String): String = applyBg(text, current.bgSelected)

    public fun chapterRgb(level: ThinkingLevel): RgbColor = when (level) {
        ThinkingLevel.OFF -> current.chapterOffRgb
        ThinkingLevel.MINIMAL, ThinkingLevel.LOW -> current.chapterLowRgb
        ThinkingLevel.MEDIUM -> current.chapterMediumRgb
        ThinkingLevel.HIGH -> current.chapterHighRgb
        ThinkingLevel.XHIGH, ThinkingLevel.MAX -> current.chapterMaxRgb
    }

    public fun chapterLabel(level: ThinkingLevel): String {
        if (!current.isGrisPalette) return level.name.lowercase()
        return when (level) {
            ThinkingLevel.OFF -> "ash"
            ThinkingLevel.MINIMAL, ThinkingLevel.LOW -> "cerulean"
            ThinkingLevel.MEDIUM -> "sage"
            ThinkingLevel.HIGH -> if (current.style == PikTuiStyle.MONOLITH) "rose-gold" else "rose"
            ThinkingLevel.XHIGH, ThinkingLevel.MAX -> "starlight"
        }
    }

    public fun chapterTitle(level: ThinkingLevel): String {
        if (!current.isGrisPalette) return "thinking: ${level.name.lowercase()}"
        return when (level) {
            ThinkingLevel.OFF -> "chapter 0 · ash"
            ThinkingLevel.MINIMAL, ThinkingLevel.LOW -> "chapter III · cerulean"
            ThinkingLevel.MEDIUM -> "chapter II · sage"
            ThinkingLevel.HIGH -> if (current.style == PikTuiStyle.MONOLITH) "rose-gold" else "chapter I · rose"
            ThinkingLevel.XHIGH, ThinkingLevel.MAX -> "chapter IV · starlight"
        }
    }

    private fun lerpRgb(a: RgbColor, b: RgbColor, t: Double): RgbColor {
        val u = t.coerceIn(0.0, 1.0)
        return RgbColor(
            (a.r + (b.r - a.r) * u).roundToInt().coerceIn(0, 255),
            (a.g + (b.g - a.g) * u).roundToInt().coerceIn(0, 255),
            (a.b + (b.b - a.b) * u).roundToInt().coerceIn(0, 255),
        )
    }

    /**
     * Renders a continuous unbroken orthogonal horizontal stroke (`─`) with smooth 24-bit RGB
     * feathering at both ends and a soft luminance peak at [peakRatio]. Quantizes imperceptible
     * sub-6 channel deltas to slash VT byte output (~5-6x fewer SGRs) and memoizes results in a
     * lock-free per-theme cache so unchanged dividers keep exact `===` reference identity.
     */
    public fun featheredRule(
        width: Int,
        peakRgb: RgbColor = current.ruleAccentRgb,
        edgeRgb: RgbColor = current.ruleEdgeRgb,
        midRgb: RgbColor = current.ruleMidRgb,
        peakRatio: Double = 0.5,
        peakSpread: Double = 0.40,
        bgCode: String = current.bgCanvas,
        peakStrength: Double = 0.72,
    ): String {
        if (width <= 0) return ""
        val cache = themeState
        val pal = cache.palette
        val peakRatioBits = (peakRatio.coerceIn(0.0, 1.0) * 1000.0).roundToInt()
        val peakSpreadBits = (peakSpread * 1000.0).roundToInt()
        val peakStrengthBits = (peakStrength.coerceIn(0.0, 1.0) * 1000.0).roundToInt()
        val slot = (
            width * 31 +
                peakRgb.hashCode() * 17 +
                edgeRgb.hashCode() * 7 +
                midRgb.hashCode() * 13 +
                peakRatioBits * 23 +
                peakSpreadBits * 29 +
                peakStrengthBits * 37 +
                bgCode.hashCode()
            ).let { h -> (h xor (h ushr 16)) and 63 }
        val hit = cache.ruleCache[slot]
        if (hit != null &&
            hit.width == width &&
            hit.peakRgb == peakRgb &&
            hit.edgeRgb == edgeRgb &&
            hit.midRgb == midRgb &&
            hit.peakRatioBits == peakRatioBits &&
            hit.peakSpreadBits == peakSpreadBits &&
            hit.peakStrengthBits == peakStrengthBits &&
            hit.bgCode == bgCode
        ) {
            return hit.result
        }

        val built = if (!pal.useFeatheredRules) {
            val base = fgWrap(pal.borderDimFg, "─".repeat(width))
            if (bgCode.isEmpty()) base else applyBg(base, bgCode)
        } else if (width <= 3) {
            val t = if (peakRatio >= 0.5) peakStrength.coerceIn(0.0, 1.0) else (peakStrength * peakRatio).coerceIn(0.0, 1.0)
            val r = (midRgb.r + (peakRgb.r - midRgb.r) * t).roundToInt().coerceIn(0, 255)
            val g = (midRgb.g + (peakRgb.g - midRgb.g) * t).roundToInt().coerceIn(0, 255)
            val b = (midRgb.b + (peakRgb.b - midRgb.b) * t).roundToInt().coerceIn(0, 255)
            val base = fgWrap(AnsiColors.fgRgb(r, g, b), "─".repeat(width))
            if (bgCode.isEmpty()) base else applyBg(base, bgCode)
        } else {
            val center = (width - 1) * peakRatio.coerceIn(0.0, 1.0)
            val peakDenom = (width * peakSpread).coerceAtLeast(1.0)
            val edgeDenom = (width * 0.16).coerceAtLeast(1.0)
            val strength = peakStrength.coerceIn(0.0, 1.0)
            val eR = edgeRgb.r; val eG = edgeRgb.g; val eB = edgeRgb.b
            val dMidR = midRgb.r - eR; val dMidG = midRgb.g - eG; val dMidB = midRgb.b - eB
            val pR = peakRgb.r; val pG = peakRgb.g; val pB = peakRgb.b
            val peakEndR = (midRgb.r + (pR - midRgb.r) * strength).roundToInt()
            val peakEndG = (midRgb.g + (pG - midRgb.g) * strength).roundToInt()
            val peakEndB = (midRgb.b + (pB - midRgb.b) * strength).roundToInt()
            val maxSpan = maxOf(
                maxOf(eR, midRgb.r, peakEndR) - minOf(eR, midRgb.r, peakEndR),
                maxOf(eG, midRgb.g, peakEndG) - minOf(eG, midRgb.g, peakEndG),
                maxOf(eB, midRgb.b, peakEndB) - minOf(eB, midRgb.b, peakEndB),
            )
            // Keep coarse step=6 on rich gradients for minimal VT bytes; tighten smoothly down to 3 on ultra-subtle fades
            val rgbStep = (maxSpan / 8).coerceIn(3, FEATHER_RGB_STEP)
            val sb = StringBuilder(width * 3 + 64)
            if (bgCode.isNotEmpty()) sb.append(bgCode)
            var lastR = -1
            var lastG = -1
            var lastB = -1
            for (i in 0 until width) {
                val peakT = (1.0 - abs(i - center) / peakDenom).coerceIn(0.0, 1.0)
                val edgeT = (minOf(i, width - 1 - i) / edgeDenom).coerceAtLeast(0.0).coerceAtMost(1.0)
                val baseR = eR + dMidR * edgeT
                val baseG = eG + dMidG * edgeT
                val baseB = eB + dMidB * edgeT
                val k = peakT * peakT * strength
                val r = (baseR + (pR - baseR) * k).roundToInt().coerceIn(0, 255)
                val g = (baseG + (pG - baseG) * k).roundToInt().coerceIn(0, 255)
                val b = (baseB + (pB - baseB) * k).roundToInt().coerceIn(0, 255)
                if (lastR < 0 ||
                    abs(r - lastR) >= rgbStep ||
                    abs(g - lastG) >= rgbStep ||
                    abs(b - lastB) >= rgbStep
                ) {
                    sb.append("\u001B[38;2;").append(r).append(';').append(g).append(';').append(b).append('m')
                    lastR = r
                    lastG = g
                    lastB = b
                }
                sb.append('─')
            }
            if (bgCode.isNotEmpty()) sb.append(AnsiColors.RESET) else sb.append("\u001B[39m")
            sb.toString()
        }
        cache.ruleCache[slot] = RuleCacheEntry(
            width = width,
            peakRgb = peakRgb,
            edgeRgb = edgeRgb,
            midRgb = midRgb,
            peakRatioBits = peakRatioBits,
            peakSpreadBits = peakSpreadBits,
            bgCode = bgCode,
            peakStrengthBits = peakStrengthBits,
            result = built,
        )
        return built
    }

    private const val FEATHER_RGB_STEP: Int = 6

    private fun parseAnsiBgRgb(sgr: String): RgbColor? {
        val rgbIdx = sgr.indexOf("\u001B[48;2;")
        if (rgbIdx >= 0) {
            val start = rgbIdx + 7
            val end = sgr.indexOf('m', start)
            if (end < 0) return null
            val s1 = sgr.indexOf(';', start)
            if (s1 < 0 || s1 >= end) return null
            val s2 = sgr.indexOf(';', s1 + 1)
            if (s2 < 0 || s2 >= end) return null
            val r = sgr.substring(start, s1).toIntOrNull() ?: return null
            val g = sgr.substring(s1 + 1, s2).toIntOrNull() ?: return null
            val b = sgr.substring(s2 + 1, end).toIntOrNull() ?: return null
            return RgbColor(r.coerceIn(0, 255), g.coerceIn(0, 255), b.coerceIn(0, 255))
        }
        val idx256 = sgr.indexOf("\u001B[48;5;")
        if (idx256 >= 0) {
            val start = idx256 + 7
            val end = sgr.indexOf('m', start)
            if (end < 0) return null
            val n = sgr.substring(start, end).toIntOrNull()?.takeIf { it in 0..255 } ?: return null
            return ansi256IndexToRgb(n)
        }
        return null
    }

    private fun ansi256IndexToRgb(idx: Int): RgbColor = when {
        idx < 16 -> ANSI_16_RGB[idx]
        idx >= 232 -> {
            val gray = 8 + (idx - 232) * 10
            RgbColor(gray, gray, gray)
        }
        else -> {
            val c = idx - 16
            val r = (c / 36).let { if (it == 0) 0 else 55 + it * 40 }
            val g = ((c / 6) % 6).let { if (it == 0) 0 else 55 + it * 40 }
            val b = (c % 6).let { if (it == 0) 0 else 55 + it * 40 }
            RgbColor(r, g, b)
        }
    }

    private val ANSI_16_RGB: Array<RgbColor> = arrayOf(
        RgbColor(0, 0, 0), RgbColor(170, 0, 0), RgbColor(0, 170, 0), RgbColor(170, 85, 0),
        RgbColor(0, 0, 170), RgbColor(170, 0, 170), RgbColor(0, 170, 170), RgbColor(170, 170, 170),
        RgbColor(85, 85, 85), RgbColor(255, 85, 85), RgbColor(85, 255, 85), RgbColor(255, 255, 85),
        RgbColor(85, 85, 255), RgbColor(255, 85, 255), RgbColor(85, 255, 255), RgbColor(255, 255, 255),
    )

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
        val base = when {
            current.name.equals("minimal", ignoreCase = true) -> EditorKineticPalette.MINIMAL
            current.isNevaPalette && current.isLight -> EditorKineticPalette(
                hot = RgbColor(142, 34, 24),
                peak = RgbColor(182, 55, 41),
                accent = RgbColor(182, 55, 41),
                combo = RgbColor(36, 91, 122),
                casing = RgbColor(140, 86, 13),
                casingCool = RgbColor(174, 146, 108),
                fireworkCore = RgbColor(140, 86, 13),
                fireworkGold = RgbColor(168, 110, 26),
                fireworkPeony1 = RgbColor(182, 55, 41),
                fireworkPeony2 = RgbColor(30, 106, 77),
                fireworkPeony3 = RgbColor(36, 91, 122),
                fireworkEmber = RgbColor(146, 136, 144),
                primaryText = RgbColor(26, 29, 34),
                mutedText = RgbColor(92, 99, 110),
                surfaceBg = RgbColor(236, 234, 232),
                pillHighlightBg = RgbColor(242, 218, 214),
                pillComboBg = RgbColor(236, 200, 196),
            )
            current.isNevaPalette -> EditorKineticPalette(
                hot = RgbColor(255, 244, 236),
                peak = RgbColor(246, 152, 128),
                accent = RgbColor(232, 106, 88),
                combo = RgbColor(127, 179, 204),
                casing = RgbColor(229, 184, 105),
                casingCool = RgbColor(138, 112, 74),
                fireworkCore = RgbColor(255, 247, 230),
                fireworkGold = RgbColor(229, 184, 105),
                fireworkPeony1 = RgbColor(232, 106, 88),
                fireworkPeony2 = RgbColor(114, 189, 152),
                fireworkPeony3 = RgbColor(127, 179, 204),
                fireworkEmber = RgbColor(102, 74, 80),
                primaryText = RgbColor(242, 239, 233),
                mutedText = RgbColor(137, 136, 146),
                surfaceBg = RgbColor(24, 27, 34),
                pillHighlightBg = RgbColor(62, 37, 42),
                pillComboBg = RgbColor(84, 46, 52),
            )
            !current.isGrisPalette -> if (current.isLight) EditorKineticPalette.LIGHT else EditorKineticPalette.DARK
            current.isLight -> EditorKineticPalette(
                hot = RgbColor(138, 42, 64),
                peak = RgbColor(182, 78, 99),
                accent = RgbColor(182, 78, 99),
                combo = RgbColor(136, 78, 122),
                casing = RgbColor(168, 123, 50),
                casingCool = RgbColor(186, 166, 134),
                fireworkCore = RgbColor(168, 108, 36),
                fireworkGold = RgbColor(182, 134, 58),
                fireworkPeony1 = RgbColor(182, 78, 99),
                fireworkPeony2 = RgbColor(60, 122, 103),
                fireworkPeony3 = RgbColor(70, 110, 140),
                fireworkEmber = RgbColor(156, 142, 152),
                primaryText = RgbColor(38, 35, 41),
                mutedText = RgbColor(138, 131, 142),
                surfaceBg = RgbColor(234, 228, 220),
                pillHighlightBg = RgbColor(237, 220, 218),
                pillComboBg = RgbColor(232, 204, 206),
            )
            current.style == PikTuiStyle.MONOLITH -> EditorKineticPalette(
                hot = RgbColor(250, 240, 232),
                peak = RgbColor(232, 202, 134),
                accent = RgbColor(224, 142, 137),
                combo = RgbColor(124, 176, 191),
                casing = RgbColor(232, 202, 134),
                casingCool = RgbColor(136, 114, 78),
                fireworkCore = RgbColor(252, 244, 224),
                fireworkGold = RgbColor(232, 202, 134),
                fireworkPeony1 = RgbColor(224, 142, 137),
                fireworkPeony2 = RgbColor(125, 180, 153),
                fireworkPeony3 = RgbColor(124, 176, 191),
                fireworkEmber = RgbColor(102, 86, 98),
                primaryText = RgbColor(239, 236, 230),
                mutedText = RgbColor(112, 109, 122),
                surfaceBg = RgbColor(20, 23, 32),
                pillHighlightBg = RgbColor(52, 38, 46),
                pillComboBg = RgbColor(72, 48, 56),
            )
            else -> EditorKineticPalette(
                hot = RgbColor(248, 236, 238),
                peak = RgbColor(238, 170, 184),
                accent = RgbColor(222, 126, 145),
                combo = RgbColor(232, 201, 130),
                casing = RgbColor(229, 198, 130),
                casingCool = RgbColor(138, 116, 82),
                fireworkCore = RgbColor(252, 246, 232),
                fireworkGold = RgbColor(232, 201, 130),
                fireworkPeony1 = RgbColor(222, 126, 145),
                fireworkPeony2 = RgbColor(126, 183, 160),
                fireworkPeony3 = RgbColor(134, 176, 201),
                fireworkEmber = RgbColor(104, 86, 102),
                primaryText = RgbColor(235, 230, 221),
                mutedText = RgbColor(116, 112, 128),
                surfaceBg = RgbColor(24, 27, 38),
                pillHighlightBg = RgbColor(56, 38, 48),
                pillComboBg = RgbColor(76, 48, 60),
            )
        }
        val matchedSurfaceBg = parseAnsiBgRgb(current.bgComposer)
        val alignedBase = if (matchedSurfaceBg != null && base.surfaceBg != matchedSurfaceBg) {
            base.copy(surfaceBg = matchedSurfaceBg)
        } else if (current.bgComposer.isEmpty() && base.surfaceBg != null) {
            base.copy(surfaceBg = null)
        } else {
            base
        }
        if (!isBashMode) return alignedBase
        return when {
            current.name.equals("minimal", ignoreCase = true) -> alignedBase
            current.isNevaPalette && current.isLight -> alignedBase.copy(
                hot = RgbColor(118, 68, 8),
                peak = RgbColor(140, 86, 13),
                accent = RgbColor(140, 86, 13),
                pillHighlightBg = RgbColor(242, 229, 204),
                pillComboBg = RgbColor(235, 215, 176),
            )
            current.isNevaPalette -> alignedBase.copy(
                hot = RgbColor(255, 246, 222),
                peak = RgbColor(240, 204, 132),
                accent = RgbColor(229, 184, 105),
                pillHighlightBg = RgbColor(68, 56, 34),
                pillComboBg = RgbColor(90, 72, 40),
            )
            !current.isGrisPalette && current.isLight -> alignedBase.copy(
                hot = RgbColor(154, 78, 0),
                peak = RgbColor(180, 108, 0),
                accent = RgbColor(154, 103, 0),
                pillHighlightBg = RgbColor(250, 232, 196),
                pillComboBg = RgbColor(246, 218, 168),
            )
            !current.isGrisPalette -> alignedBase.copy(
                hot = RgbColor(255, 248, 220),
                peak = RgbColor(255, 206, 108),
                accent = RgbColor(210, 153, 34),
                pillHighlightBg = RgbColor(86, 62, 24),
                pillComboBg = RgbColor(112, 78, 28),
            )
            current.isLight -> alignedBase.copy(
                hot = RgbColor(134, 88, 18),
                peak = RgbColor(168, 123, 50),
                accent = RgbColor(168, 123, 50),
                pillHighlightBg = RgbColor(240, 228, 204),
                pillComboBg = RgbColor(234, 216, 180),
            )
            else -> alignedBase.copy(
                hot = RgbColor(252, 244, 220),
                peak = RgbColor(238, 210, 142),
                accent = RgbColor(229, 198, 130),
                pillHighlightBg = RgbColor(66, 56, 34),
                pillComboBg = RgbColor(88, 72, 42),
            )
        }
    }

    /**
     * Paints a border glyph (`╭`, `╮`, `╰`, `╯`, `│`) strictly on [bgCode] (defaulting to
     * `current.bgCanvas`) so inner surface tints never bleed outside curved rounded arcs.
     */
    /**
     * Elevated frame border foreground for floating modals, rounded autocomplete popups,
     * composer enclosures, welcome cards, and full-enclosure `SOFT_ROUNDED` blocks.
     * Uses each theme's medium-contrast `ruleSoftRgb` so floating rounded walls separate
     * cleanly over live background text without visual drop-outs.
     */
    public fun elevatedBorderFg(pal: PikThemePalette = current): String =
        if (pal.bgCanvas.isEmpty()) pal.borderDimFg
        else AnsiColors.fgRgb(pal.ruleSoftRgb.r, pal.ruleSoftRgb.g, pal.ruleSoftRgb.b)

    public fun canvasBorderWall(
        glyph: String,
        fgCode: String = current.borderDimFg,
        bgCode: String = current.bgCanvas,
    ): String {
        val painted = fgWrap(fgCode, glyph)
        return if (bgCode.isEmpty()) painted else applyBg(painted, bgCode, defaultFg = "")
    }

    /**
     * Renders a complete rounded horizontal frame bar (`╭─ ... ─╮` or `╰─ ... ─╯`) whose corner
     * glyphs sit strictly on [bgCode] (`bgCanvas`), connected by an RGB-feathered horizontal stroke.
     */
    public fun roundedFeatheredBar(
        width: Int,
        tl: String,
        tr: String,
        peakRgb: RgbColor = current.ruleAccentRgb,
        leftCornerFg: String = current.borderDimFg,
        rightCornerFg: String = current.borderDimFg,
        leftTag: String = "",
        rightTag: String = "",
        peakRatio: Double = 0.14,
        peakStrength: Double = 0.72,
        bgCode: String = current.bgCanvas,
        baseRgb: RgbColor = current.ruleMidRgb,
    ): String {
        if (width <= 0) return ""
        if (width == 1) return canvasBorderWall(tl, leftCornerFg, bgCode)
        val innerW = (width - 2).coerceAtLeast(0)
        val cLeft = canvasBorderWall(tl, leftCornerFg, bgCode)
        val cRight = canvasBorderWall(tr, rightCornerFg, bgCode)
        if (innerW == 0) return cLeft + cRight
        fun paintFrag(s: String): String = if (bgCode.isEmpty()) s else applyBg(s, bgCode)
        val lPart = if (leftTag.isNotBlank()) " $leftTag " else ""
        val rPart = if (rightTag.isNotBlank()) " $rightTag " else ""
        val lW = visibleWidth(lPart)
        val rW = visibleWidth(rPart)
        val edgeColor = baseRgb
        val mid = when {
            lPart.isNotEmpty() && rPart.isNotEmpty() && lW + rW + 2 <= innerW -> {
                val gap = (innerW - 2 - lW - rW).coerceAtLeast(0)
                featheredRule(1, peakRgb, edgeColor, baseRgb, peakRatio = 1.0, bgCode = bgCode, peakStrength = peakStrength) +
                    paintFrag(lPart) +
                    featheredRule(gap, peakRgb, baseRgb, baseRgb, peakRatio = 0.0, bgCode = bgCode, peakStrength = peakStrength * 0.65) +
                    paintFrag(rPart) +
                    featheredRule(1, baseRgb, edgeColor, baseRgb, peakRatio = 0.0, bgCode = bgCode, peakStrength = 0.25)
            }
            lPart.isNotEmpty() && lW + 2 <= innerW -> {
                val rem = (innerW - 1 - lW).coerceAtLeast(0)
                featheredRule(1, peakRgb, edgeColor, baseRgb, peakRatio = 1.0, bgCode = bgCode, peakStrength = peakStrength) +
                    paintFrag(lPart) +
                    featheredRule(rem, peakRgb, edgeColor, baseRgb, peakRatio = 0.0, bgCode = bgCode, peakStrength = peakStrength * 0.60)
            }
            rPart.isNotEmpty() && rW + 2 <= innerW -> {
                val rem = (innerW - 1 - rW).coerceAtLeast(0)
                featheredRule(rem, peakRgb, edgeColor, baseRgb, peakRatio = 1.0, bgCode = bgCode, peakStrength = peakStrength * 0.60) +
                    paintFrag(rPart) +
                    featheredRule(1, baseRgb, edgeColor, baseRgb, peakRatio = 0.0, bgCode = bgCode, peakStrength = 0.25)
            }
            lPart.isNotEmpty() && innerW >= 4 -> {
                val clipped = truncateToWidth(lPart, (innerW - 2).coerceAtLeast(1))
                val rem = (innerW - 1 - visibleWidth(clipped)).coerceAtLeast(0)
                featheredRule(1, peakRgb, edgeColor, baseRgb, peakRatio = 1.0, bgCode = bgCode, peakStrength = peakStrength) +
                    paintFrag(clipped) +
                    featheredRule(rem, peakRgb, edgeColor, baseRgb, peakRatio = 0.0, bgCode = bgCode, peakStrength = 0.35)
            }
            else -> featheredRule(
                width = innerW,
                peakRgb = peakRgb,
                edgeRgb = edgeColor,
                midRgb = baseRgb,
                peakRatio = peakRatio,
                peakSpread = 0.46,
                bgCode = bgCode,
                peakStrength = peakStrength,
            )
        }
        return cLeft + mid + cRight
    }

    /**
     * Renders an open-right curved top arc (`╭─ <leftTag> ─────`) tapering cleanly into [bgCode].
     */
    public fun openArcTopRule(
        width: Int,
        cornerFg: String = current.borderDimFg,
        peakRgb: RgbColor = current.ruleSoftRgb,
        leftTag: String = "",
        peakStrength: Double = 0.48,
        bgCode: String = current.bgCanvas,
    ): String {
        if (width <= 0) return ""
        val pal = current
        if (width <= 2) return canvasBorderWall("╭" + "─".repeat((width - 1).coerceAtLeast(0)), cornerFg, bgCode)
        fun paintFrag(s: String): String = if (bgCode.isEmpty()) s else applyBg(s, bgCode)
        if (leftTag.isBlank()) {
            val lead = canvasBorderWall("╭", cornerFg, bgCode)
            val tailW = (width - 1).coerceAtLeast(0)
            return lead + featheredRule(tailW, peakRgb, pal.ruleEdgeRgb, pal.ruleMidRgb, peakRatio = 0.0, bgCode = bgCode, peakStrength = peakStrength)
        }
        val lead = canvasBorderWall("╭─", cornerFg, bgCode)
        val tagPart = " $leftTag "
        val tagW = visibleWidth(tagPart)
        val avail = (width - 2).coerceAtLeast(1)
        return if (tagW < avail) {
            val tailW = (avail - tagW).coerceAtLeast(0)
            lead + paintFrag(tagPart) + featheredRule(tailW, peakRgb, pal.ruleEdgeRgb, pal.ruleMidRgb, peakRatio = 0.0, bgCode = bgCode, peakStrength = peakStrength)
        } else {
            lead + paintFrag(truncateToWidth(tagPart, avail))
        }
    }

    /**
     * Renders an open-right curved bottom arc (`╰─────────────`) tapering cleanly into [bgCode].
     */
    public fun openArcBottomRule(
        width: Int,
        cornerFg: String = current.borderDimFg,
        peakRgb: RgbColor = current.ruleSoftRgb,
        peakStrength: Double = 0.30,
        bgCode: String = current.bgCanvas,
    ): String {
        if (width <= 0) return ""
        val pal = current
        val lead = canvasBorderWall("╰", cornerFg, bgCode)
        val tailW = (width - 1).coerceAtLeast(0)
        if (tailW == 0) return lead
        return lead + featheredRule(tailW, peakRgb, pal.ruleEdgeRgb, pal.ruleMidRgb, peakRatio = 0.0, bgCode = bgCode, peakStrength = peakStrength)
    }

    /**
     * Renders a Unicode half-block chamfered top/bottom cap (`▗▄▖` / `▝▀▘`) for [PikCornerStyle.MATTE_PILL].
     */
    public fun mattePillTop(width: Int, surfaceBgSgr: String, bgCode: String = current.bgCanvas): String {
        if (width <= 0) return ""
        val rgb = parseAnsiBgRgb(surfaceBgSgr) ?: return canvasBlank(width)
        val fgCode = AnsiColors.fgRgb(rgb.r, rgb.g, rgb.b)
        val glyphs = if (width == 1) "▄" else "▗" + "▄".repeat((width - 2).coerceAtLeast(0)) + "▖"
        return canvasBorderWall(glyphs, fgCode, bgCode)
    }

    public fun mattePillBottom(width: Int, surfaceBgSgr: String, bgCode: String = current.bgCanvas): String {
        if (width <= 0) return ""
        val rgb = parseAnsiBgRgb(surfaceBgSgr) ?: return canvasBlank(width)
        val fgCode = AnsiColors.fgRgb(rgb.r, rgb.g, rgb.b)
        val glyphs = if (width == 1) "▀" else "▝" + "▀".repeat((width - 2).coerceAtLeast(0)) + "▘"
        return canvasBorderWall(glyphs, fgCode, bgCode)
    }

    public fun roundedModalTopBorder(width: Int, titleLeft: String?, titleRight: String?): String {
        val pal = current
        val strength = when {
            pal.isGrisPalette -> 0.80
            pal.isNevaPalette -> 0.80
            else -> 0.68
        }
        return roundedFeatheredBar(
            width = width,
            tl = "╭",
            tr = "╮",
            peakRgb = pal.ruleAccentRgb,
            leftCornerFg = pal.accentSoftFg,
            rightCornerFg = elevatedBorderFg(pal),
            leftTag = titleLeft.orEmpty(),
            rightTag = titleRight.orEmpty(),
            peakRatio = 0.14,
            peakStrength = strength,
            bgCode = pal.bgCanvas,
            baseRgb = pal.ruleSoftRgb,
        )
    }

    public fun roundedModalBottomBorder(width: Int): String {
        val pal = current
        val wallFg = elevatedBorderFg(pal)
        return roundedFeatheredBar(
            width = width,
            tl = "╰",
            tr = "╯",
            peakRgb = pal.ruleSoftRgb,
            leftCornerFg = wallFg,
            rightCornerFg = wallFg,
            peakRatio = 0.5,
            peakStrength = 0.55,
            bgCode = pal.bgCanvas,
            baseRgb = pal.ruleSoftRgb,
        )
    }

    /**
     * Builds the [EditorTheme] for the active [PikTuiStyle], [PikCornerStyle], and [ThinkingLevel].
     * Rounded corner styles (`OPEN_ARC`, `SOFT_ROUNDED`, `MATTE_PILL`) use inset/centered
     * `BorderStyle.ROUNDED` frames with RGB-feathered top/bottom arcs, `bgCanvas` corner isolation,
     * and rounded autocomplete popups; `SHARP` retains flat `BorderStyle.HORIZON`.
     */
    public fun editorTheme(
        level: ThinkingLevel,
        isBashMode: Boolean = false,
        autocompleteAbove: Boolean = false,
        externalFooterRenderer: ((width: Int) -> String?)? = null,
    ): EditorTheme {
        val pal = current
        val stageBorderFn: (String) -> String = if (isBashMode) ::bashBorder else thinkingBorder(level)
        val stageFgCode = if (isBashMode) {
            pal.bashBorderFg
        } else {
            when (level) {
                ThinkingLevel.OFF -> pal.borderDimFg
                ThinkingLevel.MINIMAL, ThinkingLevel.LOW -> pal.thinkingLowFg
                ThinkingLevel.MEDIUM -> pal.thinkingMediumFg
                ThinkingLevel.HIGH -> pal.thinkingHighFg
                ThinkingLevel.XHIGH, ThinkingLevel.MAX -> pal.thinkingMaxFg
            }
        }

        val canvasBgFn: (String) -> String = { s ->
            val bg = current.bgCanvas
            if (bg.isEmpty()) s else applyBg(s, bg)
        }
        val surfaceBgFn: (String) -> String = { s ->
            val bg = current.bgComposer
            if (bg.isEmpty()) s else applyBg(s, bg)
        }
        val acBgFn: (String) -> String = { s ->
            val bg = current.bgModal
            if (bg.isEmpty()) s else applyBg(s, bg)
        }

        if (pal.style == PikTuiStyle.CLASSIC_BOXED) {
            return EditorTheme(
                borderColor = stageBorderFn,
                selectList = selectListTheme(),
                borderStyle = BorderStyle.ROUNDED,
                surfaceBg = surfaceBgFn,
                promptPrefix = if (isBashMode) AnsiColors.bold(fgWrap(pal.bashBorderFg, "!")) + " " else AnsiColors.bold(fgWrap(pal.accentFg, "›")) + " ",
                placeholderStyle = { muted(it) },
                autocompleteAbove = autocompleteAbove,
                autocompleteBg = acBgFn,
                kineticPalette = editorKineticPalette(isBashMode),
            )
        }

        if (pal.cornerStyle != PikCornerStyle.SHARP) {
            val roundedTopRenderer: (Int, String, String) -> String = { boxW, leftLabel, rightLabel ->
                val livePal = current
                val liveRgb = if (isBashMode) livePal.bashRgb else chapterRgb(level)
                val liveStageFg = if (isBashMode) livePal.bashBorderFg else when (level) {
                    ThinkingLevel.OFF -> livePal.borderDimFg
                    ThinkingLevel.MINIMAL, ThinkingLevel.LOW -> livePal.thinkingLowFg
                    ThinkingLevel.MEDIUM -> livePal.thinkingMediumFg
                    ThinkingLevel.HIGH -> livePal.thinkingHighFg
                    ThinkingLevel.XHIGH, ThinkingLevel.MAX -> livePal.thinkingMaxFg
                }
                val strength = when {
                    livePal.isGrisPalette -> 0.84
                    livePal.isNevaPalette -> 0.82
                    else -> 0.72
                }
                roundedFeatheredBar(
                    width = boxW,
                    tl = "╭",
                    tr = "╮",
                    peakRgb = liveRgb,
                    leftCornerFg = liveStageFg.ifEmpty { livePal.accentFg },
                    rightCornerFg = elevatedBorderFg(livePal),
                    leftTag = leftLabel,
                    rightTag = rightLabel,
                    peakRatio = if (livePal.style == PikTuiStyle.MONOLITH) 0.5 else 0.14,
                    peakStrength = strength,
                    bgCode = livePal.bgCanvas,
                    baseRgb = livePal.ruleSoftRgb,
                )
            }
            val roundedBottomRenderer: (Int, Int) -> String = { boxW, belowCount ->
                val livePal = current
                val belowTag = if (belowCount > 0 && boxW >= 18) muted("↓ $belowCount more") else ""
                roundedFeatheredBar(
                    width = boxW,
                    tl = "╰",
                    tr = "╯",
                    peakRgb = livePal.ruleSoftRgb,
                    leftCornerFg = livePal.accentSoftFg,
                    rightCornerFg = elevatedBorderFg(livePal),
                    leftTag = belowTag,
                    peakRatio = 0.14,
                    peakStrength = 0.48,
                    bgCode = livePal.bgCanvas,
                    baseRgb = livePal.ruleSoftRgb,
                )
            }
            val leftWallFn: (String) -> String = { s ->
                val livePal = current
                val liveFg = if (isBashMode) livePal.bashBorderFg else when (level) {
                    ThinkingLevel.OFF -> livePal.borderDimFg
                    ThinkingLevel.MINIMAL, ThinkingLevel.LOW -> livePal.thinkingLowFg
                    ThinkingLevel.MEDIUM -> livePal.thinkingMediumFg
                    ThinkingLevel.HIGH -> livePal.thinkingHighFg
                    ThinkingLevel.XHIGH, ThinkingLevel.MAX -> livePal.thinkingMaxFg
                }
                canvasBorderWall(s, liveFg.ifEmpty { livePal.accentFg }, livePal.bgCanvas)
            }
            val rightWallFn: (String) -> String = { s ->
                val livePal = current
                canvasBorderWall(s, elevatedBorderFg(livePal), livePal.bgCanvas)
            }
            return EditorTheme(
                borderColor = stageBorderFn,
                selectList = selectListTheme(),
                borderStyle = BorderStyle.ROUNDED,
                surfaceBg = surfaceBgFn,
                promptPrefix = if (isBashMode) AnsiColors.bold(fgWrap(pal.bashBorderFg, "!")) + " " else AnsiColors.bold(fgWrap(stageFgCode.ifEmpty { pal.accentFg }, "›")) + " ",
                placeholderStyle = { muted(it) },
                autocompleteAbove = autocompleteAbove,
                autocompleteBg = acBgFn,
                kineticPalette = editorKineticPalette(isBashMode),
                horizontalInset = 2,
                maxContentWidth = if (pal.style == PikTuiStyle.MONOLITH) MONOLITH_MAX_COL else null,
                canvasBg = canvasBgFn,
                leftEdgeAccent = "",
                topBorderRenderer = roundedTopRenderer,
                bottomBorderRenderer = roundedBottomRenderer,
                externalFooterRenderer = externalFooterRenderer,
                leftBorderColor = leftWallFn,
                rightBorderColor = rightWallFn,
                autocompleteRounded = true,
                autocompleteBorderColor = rightWallFn,
            )
        }

        val topRenderer: (Int, String, String) -> String = { boxW, leftLabel, rightLabel ->
            val livePal = current
            val liveRgb = if (isBashMode) livePal.bashRgb else chapterRgb(level)
            renderComposerTopHorizon(
                boxW = boxW,
                leftLabel = leftLabel,
                rightLabel = rightLabel,
                stageRgb = liveRgb,
                pal = livePal,
            )
        }

        val bottomRenderer: (Int, Int) -> String = { boxW, belowCount ->
            renderComposerBottomHorizon(
                boxW = boxW,
                belowCount = belowCount,
                isBashMode = isBashMode,
                pal = current,
            )
        }

        return when (pal.style) {
            PikTuiStyle.HAIRLINE -> EditorTheme(
                borderColor = stageBorderFn,
                selectList = selectListTheme(),
                borderStyle = BorderStyle.HORIZON,
                surfaceBg = surfaceBgFn,
                promptPrefix = if (isBashMode) AnsiColors.bold(fgWrap(pal.bashBorderFg, "!")) + " " else "",
                placeholderStyle = { muted(it) },
                autocompleteAbove = autocompleteAbove,
                autocompleteBg = acBgFn,
                kineticPalette = editorKineticPalette(isBashMode),
                horizontalInset = 3,
                maxContentWidth = null,
                canvasBg = canvasBgFn,
                leftEdgeAccent = fgWrap(stageFgCode.ifEmpty { pal.accentFg }, "▏") + "  ",
                topBorderRenderer = topRenderer,
                bottomBorderRenderer = bottomRenderer,
                externalFooterRenderer = externalFooterRenderer,
            )
            PikTuiStyle.WATERCOLOR -> EditorTheme(
                borderColor = stageBorderFn,
                selectList = selectListTheme(),
                borderStyle = BorderStyle.HORIZON,
                surfaceBg = surfaceBgFn,
                promptPrefix = if (isBashMode) AnsiColors.bold(fgWrap(pal.bashBorderFg, "!")) + " " else AnsiColors.bold(fgWrap(stageFgCode.ifEmpty { pal.accentFg }, "›")) + " ",
                placeholderStyle = { muted(it) },
                autocompleteAbove = autocompleteAbove,
                autocompleteBg = acBgFn,
                kineticPalette = editorKineticPalette(isBashMode),
                horizontalInset = 3,
                maxContentWidth = null,
                canvasBg = canvasBgFn,
                leftEdgeAccent = "",
                topBorderRenderer = topRenderer,
                bottomBorderRenderer = bottomRenderer,
                externalFooterRenderer = externalFooterRenderer,
            )
            PikTuiStyle.MONOLITH, PikTuiStyle.CLASSIC_BOXED -> EditorTheme(
                borderColor = stageBorderFn,
                selectList = selectListTheme(),
                borderStyle = BorderStyle.HORIZON,
                surfaceBg = surfaceBgFn,
                promptPrefix = if (isBashMode) AnsiColors.bold(fgWrap(pal.bashBorderFg, "!")) + " " else AnsiColors.bold(fgWrap(stageFgCode.ifEmpty { pal.accentFg }, "›")) + " ",
                placeholderStyle = { muted(it) },
                autocompleteAbove = autocompleteAbove,
                autocompleteBg = acBgFn,
                kineticPalette = editorKineticPalette(isBashMode),
                horizontalInset = 2,
                maxContentWidth = MONOLITH_MAX_COL,
                canvasBg = canvasBgFn,
                leftEdgeAccent = "",
                topBorderRenderer = topRenderer,
                bottomBorderRenderer = bottomRenderer,
                externalFooterRenderer = externalFooterRenderer,
            )
        }
    }

    private fun renderComposerTopHorizon(
        boxW: Int,
        leftLabel: String,
        rightLabel: String,
        stageRgb: RgbColor,
        pal: PikThemePalette,
    ): String {
        val peakRatio = if (pal.style == PikTuiStyle.MONOLITH) 0.5 else 0.08
        val midRgb = pal.ruleMidRgb
        val strength = when {
            pal.isGrisPalette -> 0.84
            pal.isNevaPalette -> 0.80
            else -> 0.72
        }
        if (leftLabel.isBlank() && rightLabel.isBlank()) {
            return featheredRule(
                width = boxW,
                peakRgb = stageRgb,
                edgeRgb = pal.ruleEdgeRgb,
                midRgb = midRgb,
                peakRatio = peakRatio,
                peakSpread = 0.48,
                bgCode = pal.bgCanvas,
                peakStrength = strength,
            )
        }
        val lPart = if (leftLabel.isNotBlank()) " $leftLabel " else ""
        val rPart = if (rightLabel.isNotBlank()) " $rightLabel " else ""
        val lW = visibleWidth(lPart)
        val rW = visibleWidth(rPart)
        val bg = pal.bgCanvas
        fun paintFrag(s: String): String = if (bg.isEmpty()) s else applyBg(s, bg)
        return when {
            lW + rW + 4 <= boxW -> {
                val midW = (boxW - 4 - lW - rW).coerceAtLeast(0)
                featheredRule(2, stageRgb, pal.ruleEdgeRgb, midRgb, peakRatio = 1.0, bgCode = bg) +
                    paintFrag(lPart) +
                    featheredRule(midW, stageRgb, pal.ruleMidRgb, midRgb, peakRatio = 0.0, bgCode = bg) +
                    paintFrag(rPart) +
                    featheredRule(2, pal.ruleMidRgb, pal.ruleEdgeRgb, pal.ruleMidRgb, peakRatio = 0.0, bgCode = bg)
            }
            lPart.isNotEmpty() && boxW >= 6 -> {
                val clipped = truncateToWidth(lPart, (boxW - 3).coerceAtLeast(1))
                val rem = (boxW - 2 - visibleWidth(clipped)).coerceAtLeast(0)
                featheredRule(2, stageRgb, pal.ruleEdgeRgb, midRgb, peakRatio = 1.0, bgCode = bg) +
                    paintFrag(clipped) +
                    featheredRule(rem, stageRgb, pal.ruleEdgeRgb, pal.ruleMidRgb, peakRatio = 0.0, bgCode = bg)
            }
            else -> featheredRule(boxW, stageRgb, pal.ruleEdgeRgb, midRgb, peakRatio = peakRatio, bgCode = bg)
        }
    }

    private fun renderComposerBottomHorizon(
        boxW: Int,
        belowCount: Int,
        isBashMode: Boolean,
        pal: PikThemePalette,
    ): String {
        if (pal.style == PikTuiStyle.WATERCOLOR) {
            val leftMeta = when {
                belowCount > 0 -> "    " + muted("↓ $belowCount more")
                isBashMode -> "    " + AnsiColors.italic(warning("shell mode"))
                else -> ""
            }
            return fillSurface(leftMeta, boxW, pal.bgComposer)
        }
        if (belowCount > 0 && boxW >= 18) {
            val tag = " ↓ $belowCount more "
            val tagW = visibleWidth(tag)
            if (tagW + 4 <= boxW) {
                val rem = (boxW - 2 - tagW).coerceAtLeast(0)
                val bg = pal.bgCanvas
                val paintedTag = if (bg.isEmpty()) muted(tag) else applyBg(muted(tag), bg)
                return featheredRule(2, pal.ruleSoftRgb, pal.ruleEdgeRgb, pal.ruleMidRgb, peakRatio = 1.0, bgCode = bg) +
                    paintedTag +
                    featheredRule(rem, pal.ruleSoftRgb, pal.ruleEdgeRgb, pal.ruleMidRgb, peakRatio = 0.5, bgCode = bg)
            }
        }
        return featheredRule(
            width = boxW,
            peakRgb = pal.ruleSoftRgb,
            edgeRgb = pal.ruleEdgeRgb,
            midRgb = pal.ruleMidRgb,
            peakRatio = 0.5,
            peakSpread = 0.45,
            bgCode = pal.bgCanvas,
            peakStrength = 0.45,
        )
    }

    public val markdownTheme: MarkdownTheme = MarkdownTheme(
            heading = { level, txt ->
                val col = if (level <= 2) current.accentFg else current.fgPrimary
                AnsiColors.bold(fgWrap(col, txt))
            },
            codeInline = { fgWrap(current.codeInlineFg, it) },
            codeBlock = { fgWrap(current.codeBlockDefaultFg, it) },
            highlightCodeLine = { line, lang ->
                val highlighted = SyntaxHighlight.highlightLineIfSupported(line, lang, current.syntax)
                if (highlighted != null) {
                    fgWrap(current.codeBlockDefaultFg.ifEmpty { current.fgPrimary }, highlighted)
                } else {
                    null
                }
            },
            codeBlockBorder = { borderSubtle(it) },
            codeBlockHeader = { lang, innerW ->
                val boxW = innerW.coerceAtLeast(8)
                val pal = current
                when {
                    pal.style == PikTuiStyle.CLASSIC_BOXED -> {
                        val langTag = if (lang.isNotEmpty()) " ${fgWrap(pal.accentFg, lang)} " else ""
                        val dashes = (boxW - 2 - visibleWidth(langTag)).coerceAtLeast(0)
                        borderSubtle("╭─") + langTag + borderSubtle("─".repeat(dashes))
                    }
                    pal.cornerStyle == PikCornerStyle.OPEN_ARC -> {
                        val langStyled = if (lang.isNotEmpty()) fgWrap(pal.dirFg, lang) else ""
                        openArcTopRule(
                            width = boxW,
                            cornerFg = pal.borderDimFg,
                            peakRgb = pal.ruleSoftRgb,
                            leftTag = langStyled,
                            peakStrength = 0.48,
                        )
                    }
                    pal.cornerStyle == PikCornerStyle.SOFT_ROUNDED -> {
                        val langStyled = if (lang.isNotEmpty()) fgWrap(pal.dirFg, lang) else ""
                        val wallFg = elevatedBorderFg(pal)
                        roundedFeatheredBar(
                            width = boxW,
                            tl = "╭",
                            tr = "╮",
                            peakRgb = pal.ruleSoftRgb,
                            leftCornerFg = wallFg,
                            rightCornerFg = wallFg,
                            rightTag = langStyled,
                            peakRatio = 0.85,
                            peakStrength = 0.55,
                            baseRgb = pal.ruleSoftRgb,
                        )
                    }
                    pal.cornerStyle == PikCornerStyle.MATTE_PILL -> {
                        mattePillTop(boxW, pal.bgSurface2)
                    }
                    pal.style == PikTuiStyle.WATERCOLOR -> {
                        val tag = if (lang.isNotEmpty()) AnsiColors.italic(muted("$lang  ")) else ""
                        fillSurface(spreadLeftRight("  ", tag, boxW), boxW, pal.bgSurface2)
                    }
                    pal.style == PikTuiStyle.MONOLITH -> {
                        if (lang.isEmpty()) {
                            featheredRule(boxW, pal.ruleSoftRgb, pal.ruleEdgeRgb, pal.ruleMidRgb, peakRatio = 0.5, peakStrength = 0.55)
                        } else {
                            val prefix = borderSubtle("── ") + fgWrap(pal.dirFg, "$lang ")
                            val rem = (boxW - visibleWidth(prefix)).coerceAtLeast(0)
                            val rule = featheredRule(rem, pal.ruleSoftRgb, pal.ruleEdgeRgb, pal.ruleMidRgb, peakRatio = 0.0, peakStrength = 0.45)
                            val combined = prefix + rule
                            if (pal.bgCanvas.isEmpty()) combined else applyBg(combined, pal.bgCanvas)
                        }
                    }
                    else -> {
                        if (lang.isEmpty()) {
                            featheredRule(boxW, pal.ruleSoftRgb, pal.ruleEdgeRgb, pal.ruleMidRgb, peakRatio = 0.5, peakStrength = 0.50)
                        } else {
                            val tag = " " + fgWrap(pal.dirFg, lang)
                            val ruleW = (boxW - visibleWidth(tag)).coerceAtLeast(2)
                            val rule = featheredRule(ruleW, pal.ruleSoftRgb, pal.ruleEdgeRgb, pal.ruleMidRgb, peakRatio = 0.9, peakStrength = 0.65)
                            rule + if (pal.bgCanvas.isEmpty()) tag else applyBg(tag, pal.bgCanvas)
                        }
                    }
                }
            },
            codeBlockFooter = { innerW ->
                val boxW = innerW.coerceAtLeast(8)
                val pal = current
                when {
                    pal.style == PikTuiStyle.CLASSIC_BOXED -> borderSubtle("╰" + "─".repeat((boxW - 1).coerceAtLeast(1)))
                    pal.cornerStyle == PikCornerStyle.OPEN_ARC -> openArcBottomRule(boxW, pal.borderDimFg, pal.ruleSoftRgb, peakStrength = 0.30)
                    pal.cornerStyle == PikCornerStyle.SOFT_ROUNDED -> {
                        val wallFg = elevatedBorderFg(pal)
                        roundedFeatheredBar(
                            width = boxW,
                            tl = "╰",
                            tr = "╯",
                            peakRgb = pal.ruleSoftRgb,
                            leftCornerFg = wallFg,
                            rightCornerFg = wallFg,
                            peakRatio = 0.5,
                            peakStrength = 0.42,
                            baseRgb = pal.ruleSoftRgb,
                        )
                    }
                    pal.cornerStyle == PikCornerStyle.MATTE_PILL -> mattePillBottom(boxW, pal.bgSurface2)
                    pal.style == PikTuiStyle.WATERCOLOR -> fillSurface("", boxW, pal.bgSurface2)
                    else -> featheredRule(boxW, pal.ruleSoftRgb, pal.ruleEdgeRgb, pal.ruleMidRgb, peakRatio = 0.5, peakStrength = 0.45)
                }
            },
            codeBlockLinePrefix = {
                val pal = current
                when {
                    pal.style == PikTuiStyle.CLASSIC_BOXED -> borderSubtle("│")
                    pal.cornerStyle == PikCornerStyle.OPEN_ARC -> canvasBorderWall("│", pal.borderDimFg)
                    pal.cornerStyle == PikCornerStyle.SOFT_ROUNDED -> canvasBorderWall("│", elevatedBorderFg(pal))
                    else -> ""
                }
            },
            codeBlockLineBg = { styledCode, codeW ->
                val pal = current
                val defFg = pal.codeBlockDefaultFg.ifEmpty { pal.fgPrimary }
                when {
                    pal.style != PikTuiStyle.CLASSIC_BOXED && pal.cornerStyle == PikCornerStyle.SOFT_ROUNDED && codeW >= 5 -> {
                        val innerW = (codeW - 1).coerceAtLeast(4)
                        val inner = " " + truncateToWidth(styledCode, (innerW - 1).coerceAtLeast(3), ellipsis = "", pad = true)
                        applyBg(inner, pal.bgSurface2, defFg) + canvasBorderWall("│", elevatedBorderFg(pal))
                    }
                    else -> {
                        val pad = if (pal.style == PikTuiStyle.CLASSIC_BOXED) " " else "  "
                        val targetW = (codeW - pad.length).coerceAtLeast(4)
                        val inner = pad + truncateToWidth(styledCode, targetW, ellipsis = "", pad = true)
                        applyBg(inner, pal.bgSurface2, defFg)
                    }
                }
            },
            quote = { AnsiColors.italic(secondary(it)) },
            quoteBorder = {
                val pal = current
                when {
                    pal.style == PikTuiStyle.CLASSIC_BOXED -> borderSubtle(it)
                    pal.cornerStyle == PikCornerStyle.OPEN_ARC || pal.cornerStyle == PikCornerStyle.SOFT_ROUNDED -> accentSoft("│ ")
                    else -> accentSoft("▏ ")
                }
            },
            listBullet = {
                when {
                    current.style == PikTuiStyle.CLASSIC_BOXED -> fgWrap(current.accentFg, it)
                    it == "• " -> accentSoft("– ")
                    else -> accentSoft(it)
                }
            },
            link = { text, url -> AnsiColors.underline(fgWrap(current.dirFg, AnsiColors.hyperlink(text, url))) },
            hr = { featheredRule(it.length.coerceAtLeast(8), current.ruleSoftRgb, current.ruleEdgeRgb, current.ruleMidRgb) },
            tableBorder = { borderSubtle(it) },
            tableHeader = { AnsiColors.bold(primary(it)) },
            defaultText = { primary(it) },
        )
}
