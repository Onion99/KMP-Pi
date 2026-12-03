package pi.cli

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import java.io.IOException
import java.nio.file.Path
import kotlin.system.exitProcess
import kotlinx.coroutines.CancellationException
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

internal data class CliResult(val exitCode: Int, val text: List<String> = emptyList(), val diagnostic: String? = null)

internal suspend fun runCli(
    args: Array<String>,
    apiKey: String?,
    jsonOutput: JsonOutput = JsonOutput(System.out),
): CliResult = try {
    when (val command = parseCommand(args)) {
        CliCommand.Help -> CliResult(0, listOf(CLI_HELP))
        is CliCommand.Prompt -> {
            val output = jsonOutput.takeIf { command.mode == OutputMode.JSON }
            val result = runPrompt(command, command.workspace(), apiKey, output)
            if (output == null) {
                printResult(result)
            } else {
                output.await()
                jsonResult(result)
            }
        }
    }
} catch (failure: UsageError) {
    CliResult(2, diagnostic = "${failure.message}\n$CLI_USAGE")
} catch (failure: StdoutFailure) {
    CliResult(1, diagnostic = failure.message)
}

private fun CliCommand.Prompt.workspace(): JvmWorkspace = try {
    JvmWorkspace(Path.of(cwd), allowWrite = allowWrite, allowShell = allowShell)
} catch (failure: Exception) {
    when (failure) {
        is IllegalArgumentException, is IOException, is SecurityException ->
            throw UsageError("--cwd must identify an accessible directory.")
        else -> throw failure
    }
}

private fun CliCommand.Prompt.toolRegistry(workspace: JvmWorkspace): ToolRegistry {
    val tools = workspace.tools()
    val selection = toolNames ?: return ToolRegistry(tools)
    val unavailable = selection - tools.map { it.definition.name }.toSet()
    if (unavailable.isNotEmpty()) {
        throw UsageError("--tools requested unavailable tools: ${unavailable.joinToString()}.")
    }
    return ToolRegistry(tools.filter { it.definition.name in selection })
}

private suspend fun runPrompt(
    command: CliCommand.Prompt,
    workspace: JvmWorkspace,
    apiKey: String?,
    output: JsonOutput?,
): RunResult {
    val tools = command.toolRegistry(workspace)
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
            val runner = AgentRunner(this, provider, command.model.id, tools)
            val prompt = if (output == null) {
                runner.prompt(command.prompt)
            } else {
                runner.promptWithOrderedEvents(Message.User(command.prompt))
            }
            check(prompt is PromptResult.Accepted) { "The CLI run could not start" }
            val outputMonitor = output?.let {
                it.start(workspace.rootPath, command.model.id, prompt.run)
                launch { it.await() }
            }
            try {
                prompt.run.awaitResult()
            } finally {
                outputMonitor?.cancel()
            }
        }
    } finally {
        try {
            client.close()
            withContext(NonCancellable) { client.coroutineContext.job.join() }
        } finally {
            output?.markRuntimeClosed()
        }
    }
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

private fun jsonResult(result: RunResult): CliResult = when (result.reason) {
    RunStopReason.TurnLimit, is RunStopReason.InternalError -> CliResult(1, diagnostic = result.reason.diagnostic())
    // Model termination is carried by the JSON protocol's final message.
    else -> CliResult(0)
}

private fun RunStopReason.diagnostic(): String? = when (this) {
    RunStopReason.Completed -> null
    RunStopReason.Cancelled -> "The run was cancelled."
    RunStopReason.Length -> "The response was truncated at the model's output token limit."
    RunStopReason.TurnLimit -> "The agent reached its turn limit."
    is RunStopReason.ModelError -> failure.diagnostic()
    is RunStopReason.InternalError -> "The agent could not complete the run."
}
