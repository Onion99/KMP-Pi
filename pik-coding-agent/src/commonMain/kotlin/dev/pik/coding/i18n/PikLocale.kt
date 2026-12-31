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
 * Immutable atomic snapshot of the active localization state so concurrent readers
 * never observe a torn `(locale, setting, strings, version)` combination.
 */
public class LocaleSnapshot(
    public val locale: PikLocale,
    public val setting: String,
    public val strings: PikStrings,
    public val version: Long,
)

/**
 * Unified monotonic render-invalidation clock incremented by both theme changes and
 * locale changes while keeping `InteractiveTheme.version` strictly dedicated to theme mutations.
 */
internal object UiRenderClock {
    private val lock = createPikLock()

    @Volatile
    var version: Long = 0L
        private set

    fun bump(): Long = lock.withLock {
        val next = version + 1L
        version = next
        next
    }
}

private fun stringsForLocale(locale: PikLocale): PikStrings = when (locale) {
    PikLocale.EN -> EnStrings
    PikLocale.ZH -> ZhStrings
}

/**
 * Normalizes persisted or user-supplied language setting values into `"auto"`, `"en"`, or `"zh"`.
 */
public fun normalizeLanguageSetting(raw: String?): String {
    if (raw == null) return LANGUAGE_AUTO
    // Fast zero-allocation exact checks for already-canonical values
    when (raw) {
        LANGUAGE_AUTO -> return LANGUAGE_AUTO
        "en" -> return PikLocale.EN.tag
        "zh" -> return PikLocale.ZH.tag
    }
    val cleaned = raw.trim().lowercase().replace('_', '-')
    if (cleaned.isEmpty()) return LANGUAGE_AUTO
    return when {
        cleaned == LANGUAGE_AUTO || cleaned == "system" || cleaned == "default" || cleaned == "自动" || cleaned == "跟随系统" -> LANGUAGE_AUTO
        cleaned == "zh" || cleaned.startsWith("zh-") || cleaned == "chinese" || cleaned == "cn" || cleaned == "中文" || cleaned == "简体中文" -> PikLocale.ZH.tag
        cleaned == "en" || cleaned.startsWith("en-") || cleaned == "english" -> PikLocale.EN.tag
        else -> LANGUAGE_AUTO
    }
}

/**
 * Returns `true` when [raw] is a recognized user language token (canonical code, alias, or BCP-47 tag)
 * without allocating temporary collections.
 */
public fun isValidLanguageInput(raw: String): Boolean {
    when (raw) {
        LANGUAGE_AUTO, "en", "zh" -> return true
    }
    val cleaned = raw.trim().lowercase().replace('_', '-')
    return when (cleaned) {
        LANGUAGE_AUTO, "system", "default", "自动", "跟随系统",
        "en", "english",
        "zh", "chinese", "cn", "中文", "简体中文",
        -> true
        else -> cleaned.startsWith("en-") || cleaned.startsWith("zh-")
    }
}

/**
 * Parses a BCP-47 / POSIX locale tag (such as `zh_CN.UTF-8`, `zh-Hans`, `en-US`) into a [PikLocale],
 * returning `null` for neutral/unknown tags (`C`, `POSIX`, empty, etc.).
 */
public fun parseLocaleTagOrNull(raw: String?): PikLocale? {
    if (raw.isNullOrEmpty()) return null
    when (raw) {
        "en", "en-US", "en_US", "en-GB", "en_GB" -> return PikLocale.EN
        "zh", "zh-CN", "zh_CN", "zh-Hans", "zh-TW", "zh_TW" -> return PikLocale.ZH
        "C", "POSIX", LANGUAGE_AUTO -> return null
    }
    val cleaned = raw.trim()
        .substringBefore('.')
        .substringBefore('@')
        .lowercase()
        .replace('_', '-')
    if (cleaned.isEmpty() || cleaned == "c" || cleaned == "posix" || cleaned == LANGUAGE_AUTO || cleaned == "system") {
        return null
    }
    return when {
        cleaned == "zh" || cleaned.startsWith("zh-") || cleaned == "chinese" || cleaned == "中文" || cleaned == "简体中文" -> PikLocale.ZH
        cleaned == "en" || cleaned.startsWith("en-") || cleaned == "english" -> PikLocale.EN
        else -> null
    }
}

@Volatile
private var cachedDefaultAutoLocale: PikLocale? = null

internal fun clearAutoLocaleCache() {
    cachedDefaultAutoLocale = null
}

/**
 * Resolves the effective [PikLocale] from a persisted [setting] (`auto` / `en` / `zh`),
 * checking `PIK_LANG`, POSIX locale env vars, and host OS locale when set to `auto`.
 */
public fun resolveLocaleFromSetting(
    setting: String?,
    envLookup: ((String) -> String?)? = null,
    systemLocaleProvider: (() -> String?)? = null,
): PikLocale {
    return when (normalizeLanguageSetting(setting)) {
        PikLocale.ZH.tag -> PikLocale.ZH
        PikLocale.EN.tag -> PikLocale.EN
        else -> resolveAutoLocale(envLookup, systemLocaleProvider)
    }
}

/**
 * Resolves the effective [PikLocale] for `auto` mode without altering global state.
 * When called with default providers (`null`), caches the process-level result so hot callers
 * avoid repeated `getenv` / OS locale syscalls; custom providers always bypass the cache for test isolation.
 */
public fun resolveAutoLocale(
    envLookup: ((String) -> String?)? = null,
    systemLocaleProvider: (() -> String?)? = null,
): PikLocale {
    if (envLookup == null && systemLocaleProvider == null) {
        cachedDefaultAutoLocale?.let { return it }
        val resolved = resolveAutoLocaleUncached(::getEnv, ::detectSystemLocaleTag)
        cachedDefaultAutoLocale = resolved
        return resolved
    }
    return resolveAutoLocaleUncached(
        envLookup ?: ::getEnv,
        systemLocaleProvider ?: ::detectSystemLocaleTag,
    )
}

private fun resolveAutoLocaleUncached(
    envLookup: (String) -> String?,
    systemLocaleProvider: () -> String?,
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
 * State is published through a single immutable [LocaleSnapshot] reference so concurrent readers
 * never observe torn `(locale, setting, strings, version)` combinations.
 */
public object PikI18n {
    private val lock = createPikLock()

    @Volatile
    public var state: LocaleSnapshot = LocaleSnapshot(
        locale = PikLocale.EN,
        setting = LANGUAGE_AUTO,
        strings = EnStrings,
        version = 0L,
    )
        private set

    public val locale: PikLocale
        get() = state.locale

    public val setting: String
        get() = state.setting

    public val version: Long
        get() = state.version

    public val strings: PikStrings
        get() = state.strings

    public val isChinese: Boolean
        get() = state.locale == PikLocale.ZH

    public val supportedSettings: List<String> = listOf(LANGUAGE_AUTO, PikLocale.EN.tag, PikLocale.ZH.tag)

    public fun setLocale(target: PikLocale) {
        lock.withLock {
            val cur = state
            if (cur.locale == target && cur.setting == target.tag) return@withLock
            val nextVer = cur.version + 1L
            state = LocaleSnapshot(
                locale = target,
                setting = target.tag,
                strings = stringsForLocale(target),
                version = nextVer,
            )
            UiRenderClock.bump()
        }
    }

    public fun applySetting(
        rawSetting: String?,
        envLookup: ((String) -> String?)? = null,
        systemLocaleProvider: (() -> String?)? = null,
    ): PikLocale {
        val norm = normalizeLanguageSetting(rawSetting)
        val resolved = resolveLocaleFromSetting(norm, envLookup, systemLocaleProvider)
        lock.withLock {
            val cur = state
            if (cur.locale == resolved && cur.setting == norm) return@withLock
            val nextVer = cur.version + 1L
            state = LocaleSnapshot(
                locale = resolved,
                setting = norm,
                strings = stringsForLocale(resolved),
                version = nextVer,
            )
            UiRenderClock.bump()
        }
        return resolved
    }

    public fun restoreState(targetLocale: PikLocale, targetSetting: String) {
        val norm = normalizeLanguageSetting(targetSetting)
        lock.withLock {
            val cur = state
            if (cur.locale == targetLocale && cur.setting == norm) return@withLock
            val nextVer = cur.version + 1L
            state = LocaleSnapshot(
                locale = targetLocale,
                setting = norm,
                strings = stringsForLocale(targetLocale),
                version = nextVer,
            )
            UiRenderClock.bump()
        }
    }

    public inline fun <T> withLocale(target: PikLocale, block: () -> T): T {
        val prev = state
        setLocale(target)
        return try {
            block()
        } finally {
            restoreState(prev.locale, prev.setting)
        }
    }
}

/** Convenience accessor for the active [PikStrings] bundle. */
internal inline val S: PikStrings get() = PikI18n.state.strings
