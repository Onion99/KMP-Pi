package pi.tools

import java.nio.file.Path
import java.util.Locale

const val DEFAULT_MAX_CAPTURE_BYTES: Int = 1024 * 1024

enum class JvmShellPreference {
    AUTO,
    POWERSHELL,
    GIT_BASH,
    BASH,
}

data class JvmShellConfig(
    val preference: JvmShellPreference = JvmShellPreference.AUTO,
    val bashExecutable: Path? = null,
    val powerShellExecutable: Path? = null,
    val allowedEnvVars: Set<String> = emptySet(),
    val extraEnvironment: Map<String, String> = emptyMap(),
    val defaultTimeoutSeconds: Double? = null,
    val maxCaptureBytes: Int = DEFAULT_MAX_CAPTURE_BYTES,
) {
    init {
        require(maxCaptureBytes > 0) { "maxCaptureBytes must be positive" }
        if (defaultTimeoutSeconds != null) {
            require(
                defaultTimeoutSeconds.isFinite() &&
                    defaultTimeoutSeconds > 0.0 &&
                    defaultTimeoutSeconds <= MAX_PROCESS_TIMEOUT_SECONDS,
            ) {
                "defaultTimeoutSeconds must be in (0, $MAX_PROCESS_TIMEOUT_SECONDS]"
            }
        }
    }
}

internal fun isWindowsOperatingSystem(osName: String = System.getProperty("os.name").orEmpty()): Boolean =
    osName.lowercase(Locale.ROOT).contains("win")

internal fun buildFilteredEnvironment(
    sourceEnv: Map<String, String>,
    config: JvmShellConfig,
    isWindows: Boolean,
): Map<String, String> {
    val baselineAllowed = if (isWindows) {
        COMMON_ALLOWED_ENV + WINDOWS_ALLOWED_ENV
    } else {
        COMMON_ALLOWED_ENV + UNIX_ALLOWED_ENV
    }
    val extraAllowed = if (isWindows) {
        config.allowedEnvVars.map { it.uppercase(Locale.ROOT) }.toSet()
    } else {
        config.allowedEnvVars
    }

    val filtered = LinkedHashMap<String, String>()
    for ((key, value) in sourceEnv) {
        if (key.isEmpty()) continue
        if (isBlockedInheritedEnvKey(key)) continue

        val allowedByBaseline = if (isWindows) {
            key.uppercase(Locale.ROOT) in baselineAllowed
        } else {
            key in baselineAllowed
        }
        val allowedByHost = if (isWindows) key.uppercase(Locale.ROOT) in extraAllowed else key in extraAllowed
        if (allowedByBaseline || allowedByHost) {
            putEnvEntry(filtered, key, value, isWindows)
        }
    }

    for ((key, value) in config.extraEnvironment) {
        if (key.isEmpty()) continue
        putEnvEntry(filtered, key, value, isWindows)
    }

    return filtered
}

private fun putEnvEntry(
    target: MutableMap<String, String>,
    key: String,
    value: String,
    isWindows: Boolean,
) {
    if (isWindows) {
        val existingKey = target.keys.firstOrNull { it.equals(key, ignoreCase = true) }
        if (existingKey != null && existingKey != key) {
            target.remove(existingKey)
        }
    }
    target[key] = value
}

private fun isBlockedInheritedEnvKey(key: String): Boolean {
    val upper = key.uppercase(Locale.ROOT)
    if (upper in BLOCKED_EXACT_ENV_KEYS) return true
    if (BLOCKED_PREFIXES.any { upper.startsWith(it) }) return true
    return BLOCKED_SUBSTRINGS.any { upper.contains(it) }
}

private val COMMON_ALLOWED_ENV = setOf(
    "PATH",
    "HOME",
    "USER",
    "LOGNAME",
    "TMPDIR",
    "TEMP",
    "TMP",
    "TERM",
    "LANG",
    "LC_ALL",
    "LC_CTYPE",
    "TZ",
    "CI",
    "NO_COLOR",
    "COLORTERM",
    "JAVA_HOME",
    "GRADLE_USER_HOME",
    "GRADLE_OPTS",
    "CARGO_HOME",
    "RUSTUP_HOME",
    "GOPATH",
    "GOROOT",
    "PYTHONUTF8",
    "PYTHONIOENCODING",
)

private val WINDOWS_ALLOWED_ENV = setOf(
    "SYSTEMROOT",
    "WINDIR",
    "COMSPEC",
    "PATHEXT",
    "OS",
    "SYSTEMDRIVE",
    "USERPROFILE",
    "HOMEDRIVE",
    "HOMEPATH",
    "APPDATA",
    "LOCALAPPDATA",
    "PROGRAMDATA",
    "PROGRAMFILES",
    "PROGRAMFILES(X86)",
    "PROGRAMW6432",
    "COMMONPROGRAMFILES",
    "COMMONPROGRAMFILES(X86)",
    "COMMONPROGRAMW6432",
    "PROCESSOR_ARCHITECTURE",
    "PROCESSOR_IDENTIFIER",
    "NUMBER_OF_PROCESSORS",
    "PSMODULEPATH",
    "MSYSTEM",
    "CHERE_INVOKING",
)

private val UNIX_ALLOWED_ENV = setOf(
    "SHELL",
    "XDG_CACHE_HOME",
    "XDG_CONFIG_HOME",
    "XDG_DATA_HOME",
    "XDG_RUNTIME_DIR",
    "DISPLAY",
)

private val BLOCKED_EXACT_ENV_KEYS = setOf(
    "BASH_ENV",
    "ENV",
    "CDPATH",
    "IFS",
    "PROMPT_COMMAND",
    "GLOBIGNORE",
    "SHELLOPTS",
    "BASHOPTS",
    "PS4",
    "LD_PRELOAD",
    "LD_LIBRARY_PATH",
    "LD_AUDIT",
    "JAVA_TOOL_OPTIONS",
    "_JAVA_OPTIONS",
    "JDK_JAVA_OPTIONS",
    "NODE_OPTIONS",
    "PYTHONPATH",
    "RUBYOPT",
    "PERL5OPT",
    "SSH_AUTH_SOCK",
    "PWD",
)

private val BLOCKED_PREFIXES = listOf(
    "KMP_PI_",
    "DYLD_",
    "AWS_SECRET",
    "AWS_SESSION",
)

private val BLOCKED_SUBSTRINGS = listOf(
    "API_KEY",
    "APIKEY",
    "SECRET",
    "TOKEN",
    "PASSWORD",
    "PASSWD",
    "PRIVATE_KEY",
    "CREDENTIAL",
    "AUTHORIZATION",
)
