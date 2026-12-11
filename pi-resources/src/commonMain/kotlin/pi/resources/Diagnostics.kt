package pi.resources

/** Identifies the configuration layer that supplied or contributed to an effective setting. */
enum class SettingSource {
    DEFAULT,
    USER,
    PROJECT,
    EXPLICIT,
}

/** Severity attached to non-fatal resource loading, trust, or settings diagnostics. */
enum class DiagnosticSeverity {
    INFO,
    WARNING,
    ERROR,
}

/** Diagnostic emitted while parsing settings, resolving project trust, or discovering context files. */
data class ResourceDiagnostic(
    val severity: DiagnosticSeverity,
    val message: String,
    val path: String? = null,
    val source: SettingSource? = null,
)

/** Fatal configuration error such as an invalid workspace root or an escaping working directory. */
class ResourceAccessException(message: String, cause: Throwable? = null) : Exception(message, cause)
