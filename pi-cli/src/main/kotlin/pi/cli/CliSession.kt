package pi.cli

import java.io.File
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import pi.agent.core.ToolRegistry
import pi.provider.http.OpenAiChatCompletionsProvider
import pi.runtime.AgentSession
import pi.session.ContextBudget
import pi.session.JvmSessionStorage
import pi.session.PiSessionImportException
import pi.session.SessionLog
import pi.session.SessionLogException
import pi.session.SessionLogException.Code
import pi.session.SessionOpenResult
import pi.session.SessionProjection
import pi.session.SessionRunDiagnostic
import pi.session.UnconfirmedToolCall
import pi.session.importPiSessionV3

internal data class CliSession(
    val id: String,
    val createdAt: Instant,
    val cwd: Path,
    val file: Path? = null,
    val log: SessionLog? = null,
    val recovery: SessionRecovery? = null,
) {
    suspend fun createNext(): CliSession {
        val id = UUID.randomUUID().toString()
        return createCliSession(cwd, file?.resolveSibling("$id.jsonl"), id)
    }

    suspend fun attach(
        scope: CoroutineScope,
        provider: OpenAiChatCompletionsProvider,
        tools: ToolRegistry,
        compactionBudget: ContextBudget?,
        overflowRecovery: Boolean = false,
    ): AgentSession? = log?.let {
        AgentSession.attach(
            scope, it, provider, provider.model.id, tools,
            automaticCompactionBudget = compactionBudget,
            overflowRecovery = overflowRecovery && compactionBudget != null,
            maxOutputTokens = compactionBudget?.let { provider.model.maxOutputTokens },
        )
    }
}

internal data class SessionRecovery(
    val discardedTailBytes: Long,
    val unconfirmedCalls: List<UnconfirmedToolCall>,
    val runs: List<SessionRunDiagnostic> = emptyList(),
) {
    fun notices(): List<String> = buildList {
        if (discardedTailBytes != 0L) add("Discarded the incomplete session tail ($discardedTailBytes bytes).")
        if (unconfirmedCalls.isNotEmpty()) {
            add("The resumed session has ${unconfirmedCalls.size} unconfirmed tool call(s) (OUTCOME_UNKNOWN).")
        }
        for (run in runs) {
            val end = run.termination
            val outcome = end?.outcome?.name ?: "OUTCOME_UNKNOWN"
            val pending = (end?.pendingSteering?.size ?: 0) + (end?.pendingFollowUp?.size ?: 0)
            add("Session run ${run.startEntryId}: $outcome; $pending recorded pending input(s).")
        }
    }
}

internal fun SessionProjection.recovery(discardedTailBytes: Long = 0): SessionRecovery? =
    if (discardedTailBytes > 0 || unconfirmedToolCalls.isNotEmpty() || runDiagnostics.isNotEmpty()) {
        SessionRecovery(discardedTailBytes, unconfirmedToolCalls, runDiagnostics)
    } else null

internal suspend fun openCliSession(option: SessionOption?, cwd: Path): CliSession {
    if (option == null) return createCliSession(cwd, path = null)
    if (option.create) return createCliSession(cwd, resolveSessionPath(cwd, option.path, "--new-session"))
    return resumeCliSession(cwd, option.path, "--session")
}

internal suspend fun importCliSession(command: CliCommand.ImportSession, cwd: Path): CliResult {
    val source = resolveSessionPath(cwd, command.source, "--import-session")
    val target = resolveSessionPath(cwd, command.target, "--new-session")
    val published = try {
        importPiSessionV3(source, target, cwd.toString())
    } catch (failure: PiSessionImportException) {
        throw UsageError(failure.message.orEmpty())
    } catch (failure: SessionLogException) {
        val diagnostic = failure.message.orEmpty()
        return when (failure.code) {
            Code.ALREADY_EXISTS, Code.NOT_FOUND, Code.INVALID_RECORD -> throw UsageError(diagnostic)
            Code.IO, Code.CONFLICT -> CliResult(1, diagnostic = diagnostic)
        }
    }
    return CliResult(0, listOf(published.toString()))
}

internal suspend fun resumeCliSession(cwd: Path, sessionPath: String, argument: String): CliSession {
    val path = resolveSessionPath(cwd, sessionPath, argument)
    withContext(Dispatchers.IO) {
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) throw UsageError("$argument requires an existing regular file.")
    }
    return when (val opened = SessionLog.open(JvmSessionStorage(path), expectedWorkspaceId = cwd.toString())) {
        is SessionOpenResult.Ready -> {
            val recovery = opened.log.project().recovery(opened.discardedTailBytes)
            opened.log.forCli(cwd, path, recovery)
        }
        is SessionOpenResult.Corrupt -> throw UsageError("The session file is corrupt at line ${opened.line}. ${opened.reason}")
        is SessionOpenResult.UnsupportedVersion -> throw UsageError("Unsupported session schema ${opened.schemaVersion}.")
        SessionOpenResult.WorkspaceMismatch -> throw UsageError("The session file belongs to a different workspace.")
    }
}

private suspend fun createCliSession(cwd: Path, path: Path?, id: String = UUID.randomUUID().toString()): CliSession {
    val createdAt = Instant.now()
    if (path == null) return CliSession(id, createdAt, cwd)
    val log = SessionLog.create(JvmSessionStorage(path), id, cwd.toString(), createdAt.toEpochMilli())
    return log.forCli(cwd, path)
}

private fun resolveSessionPath(cwd: Path, path: String, argument: String): Path {
    val file = try {
        Path.of(path)
    } catch (_: InvalidPathException) {
        throw UsageError("$argument requires a valid file path.")
    }
    val name = file.fileName?.toString()
    if (path.endsWith('/') || path.endsWith(File.separatorChar) || name == null || name == "." || name == ".." ||
        (file.root != null && !file.isAbsolute)
    ) {
        throw UsageError("$argument requires a file path relative to --cwd or an absolute file path.")
    }
    return cwd.resolve(file)
}

private fun SessionLog.forCli(cwd: Path, path: Path, recovery: SessionRecovery? = null): CliSession =
    CliSession(header.sessionId, Instant.ofEpochMilli(header.createdAtMs), cwd, path, this, recovery)
