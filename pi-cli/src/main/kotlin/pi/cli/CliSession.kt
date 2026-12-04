package pi.cli

import java.io.File
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import pi.session.JvmSessionStorage
import pi.session.SessionLog
import pi.session.SessionOpenResult
import pi.session.UnconfirmedToolCall

internal data class CliSession(
    val id: String,
    val createdAt: Instant,
    val cwd: Path,
    val file: Path? = null,
    val log: SessionLog? = null,
    val recovery: SessionRecovery? = null,
)

internal data class SessionRecovery(val discardedTailBytes: Long, val unconfirmedCalls: List<UnconfirmedToolCall>) {
    fun notices(): List<String> = buildList {
        if (discardedTailBytes != 0L) add("Discarded the incomplete session tail ($discardedTailBytes bytes).")
        if (unconfirmedCalls.isNotEmpty()) {
            add("The resumed session has ${unconfirmedCalls.size} unconfirmed tool call(s) (OUTCOME_UNKNOWN).")
        }
    }
}

internal suspend fun openCliSession(option: SessionOption?, cwd: Path): CliSession {
    if (option == null) return CliSession(UUID.randomUUID().toString(), Instant.now(), cwd)

    val path = option.resolve(cwd)
    val storage = JvmSessionStorage(path)
    if (option.create) {
        val log = SessionLog.create(storage, UUID.randomUUID().toString(), cwd.toString(), System.currentTimeMillis())
        return log.forCli(cwd, path)
    }

    withContext(Dispatchers.IO) {
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) throw UsageError("--session requires an existing regular file.")
    }
    return when (val opened = SessionLog.open(storage, expectedWorkspaceId = cwd.toString())) {
        is SessionOpenResult.Ready -> {
            val unconfirmed = opened.log.project().unconfirmedToolCalls
            val recovery = if (opened.discardedTailBytes > 0 || unconfirmed.isNotEmpty()) {
                SessionRecovery(opened.discardedTailBytes, unconfirmed)
            } else null
            opened.log.forCli(cwd, path, recovery)
        }
        is SessionOpenResult.Corrupt -> throw UsageError("The session file is corrupt at line ${opened.line}. ${opened.reason}")
        is SessionOpenResult.UnsupportedVersion -> throw UsageError("Unsupported session schema ${opened.schemaVersion}.")
        SessionOpenResult.WorkspaceMismatch -> throw UsageError("The session file belongs to a different workspace.")
    }
}

private fun SessionOption.resolve(cwd: Path): Path {
    val flag = if (create) "--new-session" else "--session"
    val file = try {
        Path.of(path)
    } catch (_: InvalidPathException) {
        throw UsageError("$flag requires a valid file path.")
    }
    val name = file.fileName?.toString()
    if (path.endsWith('/') || path.endsWith(File.separatorChar) || name == null || name == "." || name == ".." ||
        (file.root != null && !file.isAbsolute)
    ) {
        throw UsageError("$flag requires a file path relative to --cwd or an absolute file path.")
    }
    return cwd.resolve(file)
}

private fun SessionLog.forCli(cwd: Path, path: Path, recovery: SessionRecovery? = null): CliSession =
    CliSession(header.sessionId, Instant.ofEpochMilli(header.createdAtMs), cwd, path, this, recovery)
