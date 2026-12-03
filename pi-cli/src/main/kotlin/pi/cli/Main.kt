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
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import pi.agent.core.AgentRunner
import pi.agent.core.PromptResult
import pi.agent.core.RunResult
import pi.agent.core.RunStopReason
import pi.agent.core.ToolRegistry
import pi.ai.ContentBlock
import pi.ai.Message
import pi.ai.ModelFailure
import pi.provider.http.OpenAiChatCompletionsProvider
import pi.tools.JvmWorkspace

fun main(args: Array<String>) {
    val lifetime = Job()
    val runtime = Runtime.getRuntime()
    val shutdownHook = Thread({ runBlocking { lifetime.cancelAndJoin() } }, "kmp-pi-shutdown")
    runtime.addShutdownHook(shutdownHook)

    val result = try {
        runBlocking(lifetime) { runCli(args, System.getenv("KMP_PI_API_KEY")) }
    } catch (_: CancellationException) {
        CliResult(1)
    } catch (_: Exception) {
        CliResult(1, diagnostic = "The CLI could not complete the run.")
    } finally {
        lifetime.complete()
    }

    // A blocked pipe must not hold up the shutdown hook after the run has settled.
    val stdout = System.out.writer(Charsets.UTF_8).buffered()
    val stderr = System.err.writer(Charsets.UTF_8).buffered()
    result.text.forEach { stdout.appendLine(it) }
    stdout.flush()
    result.diagnostic?.let { stderr.appendLine("kmp-pi: $it") }
    val exitCode = if (System.out.checkError()) {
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

internal data class CliResult(val exitCode: Int, val text: List<String> = emptyList(), val diagnostic: String? = null)

internal suspend fun runCli(args: Array<String>, apiKey: String?): CliResult = try {
    when (val command = parseCommand(args)) {
        CliCommand.Help -> CliResult(0, listOf(CLI_HELP))
        is CliCommand.Print -> printResult(runPrompt(command, command.toolRegistry(), apiKey))
    }
} catch (failure: UsageError) {
    CliResult(2, diagnostic = "${failure.message}\n$CLI_USAGE")
}

private fun CliCommand.Print.toolRegistry(): ToolRegistry {
    val workspace = try {
        JvmWorkspace(Path.of(cwd), allowWrite = allowWrite, allowShell = allowShell)
    } catch (failure: Exception) {
        when (failure) {
            is IllegalArgumentException, is IOException, is SecurityException ->
                throw UsageError("--cwd must identify an accessible directory.")
            else -> throw failure
        }
    }
    val tools = workspace.tools()
    val selection = toolNames ?: return ToolRegistry(tools)
    val unavailable = selection - tools.map { it.definition.name }.toSet()
    if (unavailable.isNotEmpty()) {
        throw UsageError("--tools requested unavailable tools: ${unavailable.joinToString()}.")
    }
    return ToolRegistry(tools.filter { it.definition.name in selection })
}

private suspend fun runPrompt(command: CliCommand.Print, tools: ToolRegistry, apiKey: String?): RunResult {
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
            val prompt = runner.prompt(command.prompt)
            check(prompt is PromptResult.Accepted) { "The CLI run could not start" }
            prompt.run.awaitResult()
        }
    } finally {
        client.close()
        withContext(NonCancellable) { client.coroutineContext.job.join() }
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

    val diagnostic = when (val reason = result.reason) {
        RunStopReason.Completed -> return CliResult(0, text)
        RunStopReason.Cancelled -> "The run was cancelled."
        RunStopReason.Length -> "The response was truncated at the model's output token limit."
        RunStopReason.TurnLimit -> "The agent reached its turn limit."
        is RunStopReason.ModelError -> when (val failure = reason.failure) {
            is ModelFailure.Provider -> failure.message
            is ModelFailure.InvalidResponse -> failure.message
            is ModelFailure.Stream -> "The model stream failed."
            ModelFailure.MissingTerminal -> "The model ended its response without a stop reason."
        }
        is RunStopReason.InternalError -> "The agent could not complete the run."
    }
    return CliResult(1, text, diagnostic)
}
