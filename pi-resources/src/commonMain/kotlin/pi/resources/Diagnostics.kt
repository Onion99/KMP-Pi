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

/** Classifies whether a diagnostic reports a general issue or a resource name collision. */
enum class DiagnosticKind {
    GENERAL,
    COLLISION,
}

/** Resource categories that can emit name collision diagnostics. */
enum class CollidingResourceType {
    SKILL,
    PROMPT,
    THEME,
}

/** Details of a resource name collision where [winnerPath] shadowed [loserPath]. */
data class ResourceCollision(
    val resourceType: CollidingResourceType,
    val name: String,
    val winnerPath: String,
    val loserPath: String,
)

/** Diagnostic scope indicating whether a resource originated from user, project, or temporary paths. */
enum class ResourceScope {
    USER,
    PROJECT,
    TEMPORARY,
}

/** Origin classification matching upstream source metadata. */
enum class ResourceOrigin {
    PACKAGE,
    TOP_LEVEL,
}

/** Provenance metadata attached to loaded skills, prompt templates, and system prompt sources. */
data class ResourceSourceInfo(
    val path: String,
    val source: String,
    val scope: ResourceScope,
    val origin: ResourceOrigin = ResourceOrigin.TOP_LEVEL,
    val baseDir: String? = null,
)

/** Diagnostic emitted while parsing settings, resolving project trust, or discovering resources. */
data class ResourceDiagnostic(
    val severity: DiagnosticSeverity,
    val message: String,
    val path: String? = null,
    val source: SettingSource? = null,
    val kind: DiagnosticKind = DiagnosticKind.GENERAL,
    val collision: ResourceCollision? = null,
)

/** Fatal configuration error such as an invalid workspace root or an escaping working directory. */
class ResourceAccessException(message: String, cause: Throwable? = null) : Exception(message, cause)
