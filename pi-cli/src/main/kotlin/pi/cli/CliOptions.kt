package pi.cli

import io.ktor.http.Url
import java.net.URI
import java.net.URISyntaxException
import pi.ai.ModelId
import pi.provider.http.OpenAiChatModel
import pi.session.ContextBudget

internal sealed interface CliCommand {
    data object Help : CliCommand

    data class ImportSession(val cwd: String, val source: String, val target: String) : CliCommand

    data class Run(
        val mode: CliMode,
        val cwd: String,
        val endpoint: Url,
        val model: OpenAiChatModel,
        val toolNames: Set<String>?,
        val session: SessionOption?,
        val compactionBudget: ContextBudget?,
        val rpcModels: List<CliModelOptions>,
        val allowWrite: Boolean,
        val allowShell: Boolean,
        val overflowRecovery: Boolean = false,
    ) : CliCommand
}

internal sealed interface CliMode {
    data class OneShot(val prompt: String, val json: Boolean) : CliMode
    data object Rpc : CliMode
}

internal data class SessionOption(val path: String, val create: Boolean)

internal class UsageError(override val message: String) : IllegalArgumentException(message)

private const val DEFAULT_PROVIDER = "openai"
private const val DEFAULT_MAX_OUTPUT_TOKENS = 4096
internal const val DEFAULT_KEEP_RECENT_TOKENS = 20_000

private val valueOptions = setOf(
    "--mode", "--cwd", "--endpoint", "--provider", "--model", "--max-output-tokens", "--context-window",
    "--tools", "--new-session", "--session", "--import-session", "--rpc-models",
)
private val flagOptions = setOf("-p", "--print", "--allow-write", "--allow-shell", "--no-tools", "--overflow-recovery")
private val importOptions = setOf("--import-session", "--new-session", "--cwd")

internal const val CLI_USAGE =
    "Usage: kmp-pi (-p | --mode json | --mode rpc) --endpoint <url> --model <id> [options] [<prompt>]\n" +
        "       kmp-pi --import-session <pi-v3-file> --new-session <file> [--cwd <directory>]"
internal val CLI_HELP = """
      -p, --print                  Send one prompt and print the final answer
      --mode json                  Send one prompt and stream JSONL events
      --mode rpc                   Read JSONL commands from stdin and stream responses and events
      -h, --help                   Show this help
      --endpoint <url>             Full HTTP(S) Chat Completions endpoint
      --provider <name>            Provider ($DEFAULT_PROVIDER)
      --model <id>                 Model ID at the endpoint
      --max-output-tokens <count>  Output token limit (default $DEFAULT_MAX_OUTPUT_TOKENS)
      --context-window <count>     Set the persistent session's model window for pre-prompt and RPC compaction
      --overflow-recovery          Retry once after compacting on context overflow (requires a persistent session and window)
      --rpc-models <file>          JSON file of additional RPC models (relative to --cwd or absolute)
      --cwd <directory>            Workspace root (default current directory)
      --new-session <file>         Create a session file (relative to --cwd or absolute)
      --session <file>             Resume an existing session file for the same workspace
      --import-session <file>      Convert a Pi JSONL v3 file into --new-session without contacting a model
      --tools <name,...>           Restrict the registry to these tool names
      --no-tools                   Disable workspace tools
      --allow-write                Enable write and edit
      --allow-shell                Enable the platform shell tool
      --                           Treat the following argument as the prompt

    Set KMP_PI_API_KEY in the environment if the endpoint requires a Bearer token.
    The default tool registry contains read, ls, find, and grep.
""".trimIndent().let { "$CLI_USAGE\n\n$it" }

internal fun parseCommand(args: Array<String>): CliCommand {
    if (args.singleOrNull() in setOf("-h", "--help")) return CliCommand.Help

    val values = mutableMapOf<String, String>()
    val flags = mutableSetOf<String>()
    var prompt: String? = null
    var positionalOnly = false
    val arguments = args.iterator()
    while (arguments.hasNext()) {
        val argument = arguments.next()
        when {
            !positionalOnly && argument == "--" -> positionalOnly = true
            !positionalOnly && argument in valueOptions -> {
                val value = if (arguments.hasNext()) arguments.next() else ""
                if (value.isBlank() || value.startsWith("-")) throw UsageError("$argument requires a value.")
                if (values.put(argument, value) != null) throw UsageError("$argument was given more than once.")
            }
            !positionalOnly && argument in flagOptions -> {
                val flag = if (argument == "--print") "-p" else argument
                if (!flags.add(flag)) throw UsageError("$flag was given more than once.")
            }
            !positionalOnly && argument.startsWith("-") ->
                throw UsageError("Unknown option '${argument.substringBefore('=')}'.")
            else -> {
                if (prompt != null) throw UsageError("Supply a single prompt argument.")
                prompt = argument
            }
        }
    }

    val cwd = values["--cwd"] ?: "."
    values["--import-session"]?.let { source ->
        if (flags.isNotEmpty() || prompt != null || values.keys.any { it !in importOptions }) {
            throw UsageError("--import-session accepts only --cwd and --new-session.")
        }
        val target = values["--new-session"] ?: throw UsageError("--import-session requires --new-session.")
        return CliCommand.ImportSession(cwd, source, target)
    }

    val modeValue = values["--mode"]
    val mode = when (modeValue) {
        "rpc" -> {
            if ("-p" in flags || prompt != null) {
                throw UsageError("--mode rpc reads prompts from stdin. Omit -p and the prompt argument.")
            }
            CliMode.Rpc
        }
        "json", null -> {
            if (modeValue == null && "-p" !in flags) throw UsageError("Select -p, --mode json, or --mode rpc.")
            if (prompt.isNullOrBlank()) throw UsageError("Supply a non-blank prompt.")
            CliMode.OneShot(prompt, json = modeValue == "json")
        }
        else -> throw UsageError("--mode must be json or rpc.")
    }
    val provider = values["--provider"] ?: DEFAULT_PROVIDER
    if (provider != DEFAULT_PROVIDER) throw UsageError("--provider must be $DEFAULT_PROVIDER.")
    val modelId = values["--model"] ?: throw UsageError("--model is required.")
    val endpoint = values["--endpoint"] ?: throw UsageError("--endpoint is required.")
    val maxOutputTokens = values["--max-output-tokens"]?.let { value ->
        value.toIntOrNull()?.takeIf { it > 0 }
            ?: throw UsageError("--max-output-tokens must be a positive integer.")
    } ?: DEFAULT_MAX_OUTPUT_TOKENS

    val toolNames = values["--tools"]?.split(',')?.map(String::trim)?.toSet()
    if (toolNames?.contains("") == true) throw UsageError("--tools requires a comma-separated list of tool names.")
    if ("--no-tools" in flags && toolNames != null) throw UsageError("Use either --tools or --no-tools.")
    val newSession = values["--new-session"]
    val savedSession = values["--session"]
    if (newSession != null && savedSession != null) throw UsageError("Use either --new-session or --session.")
    val session = newSession?.let { SessionOption(it, create = true) }
        ?: savedSession?.let { SessionOption(it, create = false) }
    val contextWindow = values["--context-window"]?.let { value ->
        if (session == null) throw UsageError("--context-window requires --new-session or --session.")
        value.toIntOrNull()?.takeIf { it > maxOutputTokens }
            ?: throw UsageError("--context-window must be an integer greater than --max-output-tokens.")
    }
    val rpcModels = values["--rpc-models"]?.let {
        if (mode != CliMode.Rpc) throw UsageError("--rpc-models requires --mode rpc.")
        loadRpcModels(it, cwd, provider, modelId)
    }.orEmpty()
    val overflowRecovery = "--overflow-recovery" in flags
    if (overflowRecovery && session == null) {
        throw UsageError("--overflow-recovery requires --new-session or --session.")
    }
    if (overflowRecovery && contextWindow == null && rpcModels.none { it.compactionBudget != null }) {
        val diagnostic = if (mode == CliMode.Rpc) {
            "--overflow-recovery requires --context-window or a budgeted --rpc-models entry."
        } else {
            "--overflow-recovery requires --context-window."
        }
        throw UsageError(diagnostic)
    }

    return CliCommand.Run(
        mode = mode,
        cwd = cwd,
        endpoint = parseEndpoint(endpoint),
        model = OpenAiChatModel(
            id = ModelId(provider, modelId),
            contextWindow = contextWindow ?: maxOutputTokens,
            maxOutputTokens = maxOutputTokens,
        ),
        toolNames = if ("--no-tools" in flags) emptySet() else toolNames,
        session = session,
        compactionBudget = contextWindow?.let { ContextBudget(it, maxOutputTokens, DEFAULT_KEEP_RECENT_TOKENS) },
        rpcModels = rpcModels,
        allowWrite = "--allow-write" in flags,
        allowShell = "--allow-shell" in flags,
        overflowRecovery = overflowRecovery,
    )
}

private fun parseEndpoint(value: String): Url {
    val error = "--endpoint must be an absolute HTTP(S) URL without a fragment or embedded credentials."
    val uri = try {
        URI(value)
    } catch (_: URISyntaxException) {
        throw UsageError(error)
    }
    if (uri.scheme?.lowercase() !in setOf("http", "https") || uri.host == null ||
        uri.rawUserInfo != null || uri.rawFragment != null || (uri.port != -1 && uri.port !in 1..65535)
    ) {
        throw UsageError(error)
    }
    return Url(uri.toASCIIString())
}
