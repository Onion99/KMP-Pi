package dev.pik.coding.i18n

import dev.pik.ai.util.createPikLock
import dev.pik.ai.util.getEnv
import dev.pik.coding.platform.detectSystemLocaleTag
import kotlin.concurrent.Volatile

/** Environment variable overriding Pik UI language (`auto`, `en`, `zh`). */
public const val PIK_LANG_ENV: String = "PIK_LANG"

/** Canonical setting value that follows `PIK_LANG` / OS locale automatically. */
public const val LANGUAGE_AUTO: String = "auto"

/**
 * Supported UI and CLI languages for Pik.
 */
public enum class PikLocale(
    public val tag: String,
    public val nativeName: String,
    public val shortName: String,
) {
    EN(tag = "en", nativeName = "English", shortName = "EN"),
    ZH(tag = "zh", nativeName = "简体中文", shortName = "中文"),
}

/**
 * Normalizes persisted or user-supplied language setting values into `"auto"`, `"en"`, or `"zh"`.
 */
public fun normalizeLanguageSetting(raw: String?): String {
    val cleaned = raw?.trim()?.lowercase()?.replace('_', '-').orEmpty()
    if (cleaned.isEmpty()) return LANGUAGE_AUTO
    return when {
        cleaned == LANGUAGE_AUTO || cleaned == "system" || cleaned == "default" || cleaned == "自动" || cleaned == "跟随系统" -> LANGUAGE_AUTO
        cleaned == "zh" || cleaned.startsWith("zh-") || cleaned == "chinese" || cleaned == "cn" || cleaned == "中文" || cleaned == "简体中文" -> PikLocale.ZH.tag
        cleaned == "en" || cleaned.startsWith("en-") || cleaned == "english" -> PikLocale.EN.tag
        else -> LANGUAGE_AUTO
    }
}

/**
 * Parses a BCP-47 / POSIX locale tag (such as `zh_CN.UTF-8`, `zh-Hans`, `en-US`) into a [PikLocale],
 * returning `null` for neutral/unknown tags (`C`, `POSIX`, empty, etc.).
 */
public fun parseLocaleTagOrNull(raw: String?): PikLocale? {
    val cleaned = raw?.trim()
        ?.substringBefore('.')
        ?.substringBefore('@')
        ?.lowercase()
        ?.replace('_', '-')
        .orEmpty()
    if (cleaned.isEmpty() || cleaned == "c" || cleaned == "posix" || cleaned == LANGUAGE_AUTO || cleaned == "system") {
        return null
    }
    return when {
        cleaned == "zh" || cleaned.startsWith("zh-") || cleaned == "chinese" || cleaned == "中文" || cleaned == "简体中文" -> PikLocale.ZH
        cleaned == "en" || cleaned.startsWith("en-") || cleaned == "english" -> PikLocale.EN
        else -> null
    }
}

/**
 * Resolves the effective [PikLocale] from a persisted [setting] (`auto` / `en` / `zh`),
 * checking `PIK_LANG`, POSIX locale env vars, and host OS locale when set to `auto`.
 */
public fun resolveLocaleFromSetting(
    setting: String?,
    envLookup: (String) -> String? = ::getEnv,
    systemLocaleProvider: () -> String? = ::detectSystemLocaleTag,
): PikLocale {
    return when (normalizeLanguageSetting(setting)) {
        PikLocale.ZH.tag -> PikLocale.ZH
        PikLocale.EN.tag -> PikLocale.EN
        else -> resolveAutoLocale(envLookup, systemLocaleProvider)
    }
}

/**
 * Resolves the effective [PikLocale] for `auto` mode without altering global state.
 */
public fun resolveAutoLocale(
    envLookup: (String) -> String? = ::getEnv,
    systemLocaleProvider: () -> String? = ::detectSystemLocaleTag,
): PikLocale {
    parseLocaleTagOrNull(envLookup(PIK_LANG_ENV))?.let { return it }
    parseLocaleTagOrNull(envLookup("LC_ALL"))?.let { return it }
    parseLocaleTagOrNull(envLookup("LC_MESSAGES"))?.let { return it }
    parseLocaleTagOrNull(envLookup("LANG"))?.let { return it }
    parseLocaleTagOrNull(systemLocaleProvider())?.let { return it }
    return PikLocale.EN
}

/**
 * Global reactive localization registry mirroring [dev.pik.coding.modes.interactive.InteractiveTheme].
 * Every locale switch increments [version] so cached TUI components re-render immediately.
 */
public object PikI18n {
    private val lock = createPikLock()

    @Volatile
    public var locale: PikLocale = PikLocale.EN
        private set

    @Volatile
    public var setting: String = LANGUAGE_AUTO
        private set

    @Volatile
    public var version: Long = 0L
        private set

    public val strings: PikStrings
        get() = when (locale) {
            PikLocale.EN -> EnStrings
            PikLocale.ZH -> ZhStrings
        }

    public val isChinese: Boolean
        get() = locale == PikLocale.ZH

    public val supportedSettings: List<String> = listOf(LANGUAGE_AUTO, PikLocale.EN.tag, PikLocale.ZH.tag)

    public fun setLocale(target: PikLocale) {
        lock.withLock {
            val changed = locale != target || setting != target.tag
            locale = target
            setting = target.tag
            if (changed) version++
        }
    }

    public fun applySetting(
        rawSetting: String?,
        envLookup: (String) -> String? = ::getEnv,
        systemLocaleProvider: () -> String? = ::detectSystemLocaleTag,
    ): PikLocale {
        val norm = normalizeLanguageSetting(rawSetting)
        val resolved = resolveLocaleFromSetting(norm, envLookup, systemLocaleProvider)
        lock.withLock {
            val changed = locale != resolved || setting != norm
            setting = norm
            locale = resolved
            if (changed) version++
        }
        return resolved
    }

    public fun restoreState(targetLocale: PikLocale, targetSetting: String) {
        val norm = normalizeLanguageSetting(targetSetting)
        lock.withLock {
            val changed = locale != targetLocale || setting != norm
            locale = targetLocale
            setting = norm
            if (changed) version++
        }
    }

    public inline fun <T> withLocale(target: PikLocale, block: () -> T): T {
        val prevLocale = locale
        val prevSetting = setting
        setLocale(target)
        return try {
            block()
        } finally {
            restoreState(prevLocale, prevSetting)
        }
    }
}

/** Convenience accessor for the active [PikStrings] bundle. */
internal inline val S: PikStrings get() = PikI18n.strings
