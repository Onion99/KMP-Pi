package pi.resources

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Project-local resource types whose loading requires an affirmative trust decision. */
enum class TrustRequiringResourceKind {
    SETTINGS,
    MCP,
    EXTENSIONS,
    SKILLS,
    PROMPTS,
    THEMES,
    SYSTEM_PROMPT,
    APPEND_SYSTEM_PROMPT,
    PROJECT_AGENTS_SKILLS,
}

data class TrustDecisionEntry(
    val path: String,
    val decision: Boolean,
)

data class TrustUpdate(
    val path: String,
    val decision: Boolean?,
)

data class ProjectTrustPromptOption(
    val label: String,
    val trusted: Boolean,
    val updates: List<TrustUpdate>,
    val savedPath: String? = null,
)

sealed interface TrustPromptResolution {
    data class Selected(
        val trusted: Boolean,
        val persistUpdates: List<TrustUpdate> = emptyList(),
    ) : TrustPromptResolution

    data object Declined : TrustPromptResolution
}

fun interface ProjectTrustPrompter {
    suspend fun requestDecision(
        cwd: String,
        options: List<ProjectTrustPromptOption>,
    ): TrustPromptResolution
}

enum class ProjectTrustReason {
    EXPLICIT_OVERRIDE,
    NO_TRUST_REQUIRING_RESOURCES,
    SAVED_DECISION,
    DEFAULT_POLICY,
    INTERACTIVE_PROMPT,
    NON_INTERACTIVE_UNDECIDED,
    CORRUPT_STORE,
}

data class ProjectTrustStatus(
    val trusted: Boolean,
    val reason: ProjectTrustReason,
    val requiresTrustDecision: Boolean,
    val detectedResources: List<TrustRequiringResourceKind>,
    val matchedRulePath: String? = null,
)

class ProjectTrustException(
    val code: Code,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {
    enum class Code {
        INVALID_STORE,
        IO,
        LOCK_CONFLICT,
    }
}

/** Persistence store for canonical project trust decisions. */
interface ProjectTrustStore {
    suspend fun getEntry(cwd: String): TrustDecisionEntry?

    suspend fun get(cwd: String): Boolean? = getEntry(cwd)?.decision

    suspend fun set(cwd: String, decision: Boolean?) {
        setMany(listOf(TrustUpdate(cwd, decision)))
    }

    suspend fun setMany(updates: List<TrustUpdate>)
}

/** In-memory [ProjectTrustStore] supporting nearest-ancestor inheritance and case-folding tests. */
class InMemoryProjectTrustStore(
    private val caseInsensitivePaths: Boolean = false,
) : ProjectTrustStore {
    private val mutex = Mutex()
    private val entries = linkedMapOf<String, Boolean>()

    override suspend fun getEntry(cwd: String): TrustDecisionEntry? = mutex.withLock {
        var current: String? = normalizePortablePath(cwd)
        while (current != null) {
            val matchedKey = findMatchingKey(current)
            if (matchedKey != null) {
                val decision = entries[matchedKey]
                if (decision != null) {
                    return@withLock TrustDecisionEntry(matchedKey, decision)
                }
            }
            current = parentPortablePath(current)
        }
        null
    }

    override suspend fun setMany(updates: List<TrustUpdate>) {
        mutex.withLock {
            for ((rawPath, decision) in updates) {
                val normalized = normalizePortablePath(rawPath)
                val existing = findMatchingKey(normalized)
                if (existing != null) {
                    entries.remove(existing)
                }
                if (decision != null) {
                    entries[normalized] = decision
                }
            }
        }
    }

    suspend fun snapshot(): Map<String, Boolean> = mutex.withLock {
        entries.toMap()
    }

    private fun findMatchingKey(normalizedPath: String): String? {
        if (!caseInsensitivePaths) {
            return if (normalizedPath in entries) normalizedPath else null
        }
        return entries.keys.firstOrNull { it.equals(normalizedPath, ignoreCase = true) }
    }
}

data class ProjectTrustResolutionOutput(
    val status: ProjectTrustStatus,
    val diagnostics: List<ResourceDiagnostic> = emptyList(),
)

/** Resolves effective project trust in upstream priority order without reading project settings. */
object ProjectTrustResolver {
    fun defaultOptions(cwd: String): List<ProjectTrustPromptOption> {
        val normalized = normalizePortablePath(cwd)
        val options = mutableListOf(
            ProjectTrustPromptOption(
                label = "Trust",
                trusted = true,
                updates = listOf(TrustUpdate(normalized, true)),
                savedPath = normalized,
            ),
        )
        val parent = parentPortablePath(normalized)
        if (parent != null) {
            options += ProjectTrustPromptOption(
                label = "Trust parent folder ($parent)",
                trusted = true,
                updates = listOf(
                    TrustUpdate(parent, true),
                    TrustUpdate(normalized, null),
                ),
                savedPath = parent,
            )
        }
        options += ProjectTrustPromptOption(
            label = "Trust (this session only)",
            trusted = true,
            updates = emptyList(),
        )
        options += ProjectTrustPromptOption(
            label = "Do not trust",
            trusted = false,
            updates = listOf(TrustUpdate(normalized, false)),
            savedPath = normalized,
        )
        options += ProjectTrustPromptOption(
            label = "Do not trust (this session only)",
            trusted = false,
            updates = emptyList(),
        )
        return options
    }

    suspend fun resolve(
        cwd: String,
        trustOverride: Boolean?,
        defaultProjectTrust: DefaultProjectTrust,
        detectedResources: List<TrustRequiringResourceKind>,
        trustStore: ProjectTrustStore?,
        prompter: ProjectTrustPrompter? = null,
    ): ProjectTrustResolutionOutput {
        val requiresDecision = detectedResources.isNotEmpty()
        if (trustOverride != null) {
            return ProjectTrustResolutionOutput(
                status = ProjectTrustStatus(
                    trusted = trustOverride,
                    reason = ProjectTrustReason.EXPLICIT_OVERRIDE,
                    requiresTrustDecision = requiresDecision,
                    detectedResources = detectedResources,
                ),
            )
        }

        val diagnostics = mutableListOf<ResourceDiagnostic>()
        val savedEntry = if (trustStore != null) {
            try {
                trustStore.getEntry(cwd)
            } catch (error: ProjectTrustException) {
                diagnostics += ResourceDiagnostic(
                    severity = DiagnosticSeverity.ERROR,
                    message = error.message ?: "Failed to read project trust store.",
                )
                return ProjectTrustResolutionOutput(
                    status = ProjectTrustStatus(
                        trusted = false,
                        reason = ProjectTrustReason.CORRUPT_STORE,
                        requiresTrustDecision = requiresDecision,
                        detectedResources = detectedResources,
                    ),
                    diagnostics = diagnostics,
                )
            }
        } else {
            null
        }

        if (!requiresDecision) {
            return if (savedEntry != null) {
                ProjectTrustResolutionOutput(
                    status = ProjectTrustStatus(
                        trusted = savedEntry.decision,
                        reason = ProjectTrustReason.SAVED_DECISION,
                        requiresTrustDecision = false,
                        detectedResources = emptyList(),
                        matchedRulePath = savedEntry.path,
                    ),
                )
            } else {
                ProjectTrustResolutionOutput(
                    status = ProjectTrustStatus(
                        trusted = true,
                        reason = ProjectTrustReason.NO_TRUST_REQUIRING_RESOURCES,
                        requiresTrustDecision = false,
                        detectedResources = emptyList(),
                    ),
                )
            }
        }

        if (savedEntry != null) {
            return ProjectTrustResolutionOutput(
                status = ProjectTrustStatus(
                    trusted = savedEntry.decision,
                    reason = ProjectTrustReason.SAVED_DECISION,
                    requiresTrustDecision = true,
                    detectedResources = detectedResources,
                    matchedRulePath = savedEntry.path,
                ),
            )
        }

        when (defaultProjectTrust) {
            DefaultProjectTrust.ALWAYS -> {
                return ProjectTrustResolutionOutput(
                    status = ProjectTrustStatus(
                        trusted = true,
                        reason = ProjectTrustReason.DEFAULT_POLICY,
                        requiresTrustDecision = true,
                        detectedResources = detectedResources,
                    ),
                )
            }
            DefaultProjectTrust.NEVER -> {
                return ProjectTrustResolutionOutput(
                    status = ProjectTrustStatus(
                        trusted = false,
                        reason = ProjectTrustReason.DEFAULT_POLICY,
                        requiresTrustDecision = true,
                        detectedResources = detectedResources,
                    ),
                )
            }
            DefaultProjectTrust.ASK -> Unit
        }

        if (prompter == null) {
            return ProjectTrustResolutionOutput(
                status = ProjectTrustStatus(
                    trusted = false,
                    reason = ProjectTrustReason.NON_INTERACTIVE_UNDECIDED,
                    requiresTrustDecision = true,
                    detectedResources = detectedResources,
                ),
            )
        }

        return when (val resolution = prompter.requestDecision(cwd, defaultOptions(cwd))) {
            TrustPromptResolution.Declined -> ProjectTrustResolutionOutput(
                status = ProjectTrustStatus(
                    trusted = false,
                    reason = ProjectTrustReason.INTERACTIVE_PROMPT,
                    requiresTrustDecision = true,
                    detectedResources = detectedResources,
                ),
            )
            is TrustPromptResolution.Selected -> {
                if (resolution.persistUpdates.isNotEmpty() && trustStore != null) {
                    try {
                        trustStore.setMany(resolution.persistUpdates)
                    } catch (error: ProjectTrustException) {
                        diagnostics += ResourceDiagnostic(
                            severity = DiagnosticSeverity.ERROR,
                            message = error.message ?: "Failed to persist project trust decision.",
                        )
                    }
                }
                ProjectTrustResolutionOutput(
                    status = ProjectTrustStatus(
                        trusted = resolution.trusted,
                        reason = ProjectTrustReason.INTERACTIVE_PROMPT,
                        requiresTrustDecision = true,
                        detectedResources = detectedResources,
                    ),
                    diagnostics = diagnostics,
                )
            }
        }
    }
}

internal fun normalizePortablePath(rawPath: String): String {
    val unified = rawPath.trim().replace('\\', '/')
    if (unified == "/" || isDriveRoot(unified)) {
        return if (unified == "/") "/" else "${unified.substring(0, 2)}/"
    }
    val segments = mutableListOf<String>()
    val isWindowsDrive = unified.length >= 2 && unified[1] == ':' && unified[0].isLetter()
    val isUnc = unified.startsWith("//")
    val prefix = when {
        isWindowsDrive -> {
            val hasSlash = unified.length >= 3 && unified[2] == '/'
            if (hasSlash) "${unified.substring(0, 2)}/" else unified.substring(0, 2)
        }
        isUnc -> "//"
        unified.startsWith("/") -> "/"
        else -> ""
    }
    val remainder = unified.removePrefix(prefix)
    for (part in remainder.split('/')) {
        when (part) {
            "", "." -> Unit
            ".." -> {
                if (segments.isNotEmpty() && segments.last() != "..") {
                    segments.removeAt(segments.lastIndex)
                } else if (prefix.isEmpty()) {
                    segments += ".."
                }
            }
            else -> segments += part
        }
    }
    val joined = segments.joinToString("/")
    return when {
        prefix.isEmpty() && joined.isEmpty() -> "."
        prefix.endsWith("/") -> "$prefix$joined"
        prefix.isNotEmpty() && joined.isNotEmpty() -> "$prefix/$joined"
        prefix.isNotEmpty() -> prefix
        else -> joined
    }
}

internal fun parentPortablePath(normalizedPath: String): String? {
    val clean = normalizePortablePath(normalizedPath)
    if (clean == "/" || clean == "." || isDriveRoot(clean) || clean == "//") {
        return null
    }
    val lastSlash = clean.lastIndexOf('/')
    if (lastSlash < 0) return null
    val candidate = clean.substring(0, lastSlash)
    return when {
        candidate.isEmpty() -> "/"
        candidate.length == 2 && candidate[1] == ':' && candidate[0].isLetter() -> "$candidate/"
        else -> candidate
    }
}

private fun isDriveRoot(path: String): Boolean =
    path.length == 3 && path[0].isLetter() && path[1] == ':' && (path[2] == '/' || path[2] == '\\')
