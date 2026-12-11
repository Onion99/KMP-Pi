package pi.cli

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import java.io.IOException
import java.io.InputStream
import java.nio.file.Path
import kotlin.system.exitProcess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import pi.agent.core.AgentRunner
import pi.agent.core.PromptResult
import pi.agent.core.RunResult
import pi.agent.core.RunStopReason
import pi.agent.core.ToolRegistry
import pi.ai.ContentBlock
import pi.ai.Message
import pi.provider.http.OpenAiChatCompletionsProvider
import pi.runtime.AgentSession
import pi.runtime.CompactionResult
import pi.runtime.SessionPromptResult
import pi.session.SessionLogException
import pi.session.SessionLogException.Code
import pi.tools.JvmWorkspace

fun main(args: Array<String>) {
    val lifetime = Job()
    val runtime = Runtime.getRuntime()
    val jsonOutput = JsonOutput(System.out)
    val shutdownHook = Thread({
        runBlocking {
            lifetime.cancelAndJoin()
            jsonOutput.drainOnShutdown()
        }
    }, "kmp-pi-shutdown")
    runtime.addShutdownHook(shutdownHook)

    val result = try {
        runBlocking(lifetime) { runCli(args, System.getenv("KMP_PI_API_KEY"), jsonOutput) }
    } catch (_: CancellationException) {
        CliResult(1)
    } catch (_: Exception) {
        CliResult(1, diagnostic = "The CLI could not complete the run.")
    } finally {
        lifetime.complete()
    }

    // A blocked pipe must not hold up the shutdown hook after the run has settled.
    val stderr = System.err.writer(Charsets.UTF_8).buffered()
    result.notices.forEach { stderr.appendLine("kmp-pi: $it") }
    result.diagnostic?.let { stderr.appendLine("kmp-pi: $it") }
    val exitCode = if (result.text.isNotEmpty() && !writeText(result.text)) {
        stderr.appendLine("kmp-pi: Could not write to stdout.")
        1
    } else {
        result.exitCode
    }
    stderr.flush()

    val removed = try {
        runtime.removeShutdownHook(shutdownHook)
    } catch (_: IllegalStateException) {
        // JVM shutdown has started, so its hook will finish cleanup and the JVM will exit.
        false
    }
    if (removed && exitCode != 0) exitProcess(exitCode)
}

private fun writeText(text: List<String>): Boolean {
    val stdout = System.out.writer(Charsets.UTF_8).buffered()
    text.forEach { stdout.appendLine(it) }
    stdout.flush()
    return !System.out.checkError()
}

internal data class CliResult(
    val exitCode: Int,
    val text: List<String> = emptyList(),
    val diagnostic: String? = null,
    val notices: List<String> = emptyList(),
)

internal suspend fun runCli(
    args: Array<String>,
    apiKey: String?,
    jsonOutput: JsonOutput = JsonOutput(System.out),
    stdin: InputStream = System.`in`,
): CliResult = try {
    when (val command = parseCommand(args)) {
        CliCommand.Help -> CliResult(0, listOf(CLI_HELP))
        is CliCommand.ImportSession -> importCliSession(command, workspace(command.cwd).rootPath)
        is CliCommand.Run -> {
            val workspace = workspace(command.cwd, command.allowWrite, command.allowShell)
            val tools = command.toolRegistry(workspace)
            val session = openCliSession(command.session, workspace.rootPath)
            val result = runAgent(command, session, tools, apiKey, jsonOutput, stdin)
            jsonOutput.await()
            result
        }
    }
} catch (failure: UsageError) {
    usageResult(failure.message)
} catch (failure: SessionLogException) {
    when (failure.code) {
        Code.ALREADY_EXISTS -> usageResult("The --new-session file already exists.")
        Code.NOT_FOUND -> usageResult("The session file or its parent directory does not exist.")
        Code.CONFLICT -> CliResult(1, diagnostic = "The session file is in use. Try opening it again.")
        Code.INVALID_RECORD, Code.IO -> CliResult(1, diagnostic = "Could not open or create the session file.")
    }
} catch (failure: StdoutFailure) {
    CliResult(1, diagnostic = failure.message)
} catch (failure: StdinFailure) {
    CliResult(1, diagnostic = failure.message)
}

private fun usageResult(message: String): CliResult = CliResult(2, diagnostic = "$message\n$CLI_USAGE")

private fun workspace(cwd: String, allowWrite: Boolean = false, allowShell: Boolean = false): JvmWorkspace = try {
    JvmWorkspace(Path.of(cwd), allowWrite = allowWrite, allowShell = allowShell)
} catch (failure: Exception) {
    when (failure) {
        is IllegalArgumentException, is IOException, is SecurityException ->
            throw UsageError("--cwd must identify an accessible directory.")
        else -> throw failure
    }
}

private fun CliCommand.Run.toolRegistry(workspace: JvmWorkspace): ToolRegistry {
    val tools = workspace.tools()
    val selection = toolNames ?: return ToolRegistry(tools)
    val unavailable = selection - tools.map { it.definition.name }.toSet()
    if (unavailable.isNotEmpty()) {
        throw UsageError("--tools requested unavailable tools: ${unavailable.joinToString()}.")
    }
    return ToolRegistry(tools.filter { it.definition.name in selection })
}

internal const val REOPEN_SESSION = "Could not persist the session. Reopen it with --session."

private suspend fun runAgent(
    command: CliCommand.Run,
    session: CliSession,
    tools: ToolRegistry,
    apiKey: String?,
    jsonOutput: JsonOutput,
    stdin: InputStream,
): CliResult {
    val client = HttpClient(CIO) {
        followRedirects = false
        install(HttpTimeout) {
            connectTimeoutMillis = 10_000
            socketTimeoutMillis = 60_000
        }
    }
    return try {
        coroutineScope {
            val provider = OpenAiChatCompletionsProvider(client, command.endpoint, command.model, apiKey)
            val persistent = session.attach(this, provider, tools, command.compactionBudget, command.overflowRecovery)
            when (val mode = command.mode) {
                is CliMode.OneShot -> runPrompt(
                    Message.User(mode.prompt), session, persistent, provider, tools, jsonOutput.takeIf { mode.json },
                )
                CliMode.Rpc -> runRpc(
                    session, persistent, provider, tools, command.compactionBudget, jsonOutput, stdin,
                    models = listOf(
                        RpcModelConfiguration(
                            provider, command.compactionBudget, command.overflowRecovery && command.compactionBudget != null,
                        ),
                    ) + command.rpcModels.map {
                        RpcModelConfiguration(
                            OpenAiChatCompletionsProvider(client, command.endpoint, it.model, apiKey),
                            it.compactionBudget,
                            command.overflowRecovery && it.compactionBudget != null,
                        )
                    },
                )
            }
        }
    } finally {
        try {
            client.close()
            withContext(NonCancellable) { client.coroutineContext.job.join() }
        } finally {
            jsonOutput.markRuntimeClosed()
        }
    }
}

private suspend fun CoroutineScope.runPrompt(
    message: Message.User,
    session: CliSession,
    persistent: AgentSession?,
    provider: OpenAiChatCompletionsProvider,
    tools: ToolRegistry,
    output: JsonOutput?,
): CliResult {
    val model = provider.model.id
    val notices = if (output == null) session.recovery?.notices().orEmpty().toMutableList() else mutableListOf()
    val awaitResult: suspend () -> RunResult = if (persistent == null) {
        val runner = AgentRunner(this, provider, model, tools)
        val prompt = if (output == null) runner.prompt(message) else runner.promptWithOrderedEvents(message)
        check(prompt is PromptResult.Accepted) { "The CLI run could not start" }
        output?.start(session, model, prompt.run)
        prompt.run::awaitResult
    } else {
        val prompt = try {
            persistent.promptWithSessionEvents(message, pendingEventLimit = if (output == null) null else 64)
        } catch (failure: SessionLogException) {
            if (persistent.persistenceFailure == null) throw failure
            return CliResult(1, diagnostic = REOPEN_SESSION, notices = notices)
        }
        check(prompt is SessionPromptResult.Accepted) { "The CLI session run could not start" }
        if (output == null) prompt.run.compaction.notice()?.let(notices::add)
        output?.start(session, model, prompt.run)
        suspend {
            val settled = prompt.run.awaitSettled()
            if (output == null) prompt.run.recoveryCompaction.recoveryNotice()?.let(notices::add)
            settled.result
        }
    }
    val outputMonitor = output?.let { launch { it.await() } }
    val result = try {
        awaitResult()
    } finally {
        outputMonitor?.cancel()
    }
    val cliResult = when {
        persistent?.persistenceFailure != null -> CliResult(1, diagnostic = REOPEN_SESSION)
        output == null -> printResult(result)
        else -> {
            val diagnostic = result.jsonDiagnostic()
            CliResult(if (diagnostic == null) 0 else 1, diagnostic = diagnostic)
        }
    }
    return cliResult.copy(notices = notices)
}

private fun CompactionResult?.notice(): String? = when (this) {
    is CompactionResult.Failed -> "Automatic compaction failed. ${failure.diagnostic()}"
    CompactionResult.Aborted -> "The summary model aborted automatic compaction."
    else -> null
}

private fun CompactionResult?.recoveryNotice(): String? = when (this) {
    is CompactionResult.Failed -> "Context overflow recovery failed. ${failure.diagnostic()}"
    CompactionResult.Aborted -> "The summary model aborted context overflow recovery."
    else -> null
}

private fun printResult(result: RunResult): CliResult {
    val text = when (result.reason) {
        RunStopReason.Completed, RunStopReason.Length -> {
            val assistant = result.messages.lastOrNull { it is Message.Assistant } as? Message.Assistant
            assistant?.content.orEmpty().mapNotNull { (it as? ContentBlock.Text)?.text }
        }
        else -> emptyList()
    }

    val diagnostic = result.reason.diagnostic()
    return CliResult(if (diagnostic == null) 0 else 1, text, diagnostic)
}

internal fun RunResult.jsonDiagnostic(): String? = when (reason) {
    RunStopReason.TurnLimit, is RunStopReason.InternalError -> reason.diagnostic()
    // Model termination is carried by the JSON protocol's final message.
    else -> null
}

private fun RunStopReason.diagnostic(): String? = when (this) {
    RunStopReason.Completed -> null
    RunStopReason.Cancelled -> "The run was cancelled."
    RunStopReason.Length -> "The response was truncated at the model's output token limit."
    RunStopReason.TurnLimit -> "The agent reached its turn limit."
    is RunStopReason.ModelError -> failure.diagnostic()
    is RunStopReason.InternalError -> "The agent could not complete the run."
}
