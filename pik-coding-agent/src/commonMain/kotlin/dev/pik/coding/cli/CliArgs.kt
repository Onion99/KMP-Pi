package dev.pik.coding.cli

import dev.pik.ai.model.ThinkingLevel
import dev.pik.cli.config.CliPermissionPolicy
import dev.pik.cli.config.CliProtocolMode

public const val PIK_VERSION: String = "0.1.0"

public enum class CliMode {
    TUI,
    TEXT,
    JSON,
    RPC,
}

public data class CliArgs(
    val mode: CliMode? = null,
    val print: Boolean = false,
    val fullscreen: Boolean = false,
    val demo: Boolean = false,
    val provider: String? = null,
    val model: String? = null,
    val cliBackend: String? = null,
    val cliPermission: CliPermissionPolicy? = null,
    val cliProtocol: CliProtocolMode? = null,
    val keepApiEnv: Boolean = false,
    val cliDebugLog: String? = null,
    val baseUrl: String? = null,
    val apiKey: String? = null,
    val thinking: ThinkingLevel? = null,
    val systemPrompt: String? = null,
    val appendSystemPrompt: List<String> = emptyList(),
    val tools: List<String>? = null,
    val noTools: Boolean = false,
    val noMcp: Boolean = false,
    val trustProject: Boolean? = null,
    val session: String? = null,
    val noSession: Boolean = false,
    val continueRecent: Boolean = false,
    val resume: Boolean = false,
    val resumeQuery: String? = null,
    val forkEntryId: String? = null,
    val exportHtmlPath: String? = null,
    val modelsPath: String? = null,
    val agentDir: String? = null,
    val theme: String? = null,
    val sessionDir: String? = null,
    val name: String? = null,
    val noSkills: Boolean = false,
    val noPromptTemplates: Boolean = false,
    val noContextFiles: Boolean = false,
    val listModels: Boolean = false,
    val help: Boolean = false,
    val version: Boolean = false,
    val loopSpec: String? = null,
    val resumeLoopId: String? = null,
    val messages: List<String> = emptyList(),
    val fileArgs: List<String> = emptyList(),
    val errors: List<String> = emptyList(),
)

private val VALID_BUILTIN_TOOLS = setOf("read", "bash", "powershell", "edit", "write", "grep", "find", "ls")

public fun parseCliArgs(args: Array<String>): CliArgs = parseCliArgs(args.toList())

public fun parseCliArgs(args: List<String>): CliArgs {
    var mode: CliMode? = null
    var print = false
    var fullscreen = false
    var demo = false
    var provider: String? = null
    var model: String? = null
    var cliBackend: String? = null
    var cliPermission: CliPermissionPolicy? = null
    var cliProtocol: CliProtocolMode? = null
    var keepApiEnv = false
    var cliDebugLog: String? = null
    var baseUrl: String? = null
    var apiKey: String? = null
    var thinking: ThinkingLevel? = null
    var systemPrompt: String? = null
    val appendSystemPrompt = mutableListOf<String>()
    var tools: List<String>? = null
    var noTools = false
    var noMcp = false
    var trustProject: Boolean? = null
    var session: String? = null
    var noSession = false
    var continueRecent = false
    var resume = false
    var resumeQuery: String? = null
    var forkEntryId: String? = null
    var exportHtmlPath: String? = null
    var modelsPath: String? = null
    var agentDir: String? = null
    var theme: String? = null
    var sessionDir: String? = null
    var name: String? = null
    var noSkills = false
    var noPromptTemplates = false
    var noContextFiles = false
    var listModels = false
    var help = false
    var version = false
    var loopSpec: String? = null
    var resumeLoopId: String? = null
    val messages = mutableListOf<String>()
    val fileArgs = mutableListOf<String>()
    val errors = mutableListOf<String>()

    var i = 0
    while (i < args.size) {
        val arg = args[i]
        fun requireNext(flag: String): String? {
            if (i + 1 >= args.size) {
                errors += "$flag requires a value"
                return null
            }
            return args[++i]
        }

        when (arg) {
            "--" -> {
                for (j in (i + 1) until args.size) {
                    messages += args[j]
                }
                break
            }
            "-h", "--help" -> help = true
            "-v", "--version" -> version = true
            "-p", "--print" -> print = true
            "--fullscreen" -> fullscreen = true
            "--demo" -> demo = true
            "-c", "--continue" -> continueRecent = true
            "-r", "--resume" -> {
                resume = true
                if (i + 1 < args.size && !args[i + 1].startsWith("-") && !args[i + 1].startsWith("@")) {
                    resumeQuery = args[++i]
                }
            }
            "--fork" -> forkEntryId = requireNext(arg)
            "--export" -> exportHtmlPath = requireNext(arg)
            "--models" -> modelsPath = requireNext(arg)
            "--agent-dir" -> agentDir = requireNext(arg)
            "--theme" -> theme = requireNext(arg)
            "--no-session" -> noSession = true
            "-nt", "--no-tools" -> noTools = true
            "--no-mcp" -> noMcp = true
            "--trust-project" -> trustProject = true
            "--no-trust-project" -> trustProject = false
            "-ns", "--no-skills" -> noSkills = true
            "-np", "--no-prompt-templates" -> noPromptTemplates = true
            "-nc", "--no-context-files" -> noContextFiles = true
            "--list-models" -> listModels = true
            "--mode" -> {
                val raw = requireNext(arg)
                when (raw?.lowercase()) {
                    "tui", "interactive" -> mode = CliMode.TUI
                    "text" -> mode = CliMode.TEXT
                    "json" -> mode = CliMode.JSON
                    "rpc" -> mode = CliMode.RPC
                    null -> Unit
                    else -> {
                        val hint = if ('/' in raw) " (did you mean --model $raw?)" else ""
                        errors += """Invalid mode "$raw". Valid values: tui, text, json, rpc$hint"""
                    }
                }
            }
            "--provider" -> provider = requireNext(arg)
            "--model", "-m" -> model = requireNext(arg)
            "--cli" -> cliBackend = requireNext(arg)
            "--cli-permission" -> {
                val raw = requireNext(arg)
                if (raw != null) {
                    val parsed = CliPermissionPolicy.parseOrNull(raw)
                    if (parsed == null) {
                        errors += """Invalid --cli-permission "$raw". Valid values: ask, accept-edits, auto, plan, yolo"""
                    } else {
                        cliPermission = parsed
                    }
                }
            }
            "--cli-protocol" -> {
                val raw = requireNext(arg)
                if (raw != null) {
                    val parsed = CliProtocolMode.parseOrNull(raw)
                    if (parsed == null) {
                        errors += """Invalid --cli-protocol "$raw". Valid values: auto, primary, fallback, acp, stream-json, exec"""
                    } else {
                        cliProtocol = parsed
                    }
                }
            }
            "--keep-api-env" -> keepApiEnv = true
            "--cli-debug-log" -> cliDebugLog = requireNext(arg)
            "--base-url" -> baseUrl = requireNext(arg)
            "--api-key" -> apiKey = requireNext(arg)
            "--thinking" -> {
                val raw = requireNext(arg)
                if (raw != null) {
                    val parsed = ThinkingLevel.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
                    if (parsed == null) errors += """Invalid thinking level "$raw""""
                    else thinking = parsed
                }
            }
            "--system-prompt" -> systemPrompt = requireNext(arg)
            "--append-system-prompt" -> requireNext(arg)?.let { appendSystemPrompt += it }
            "-t", "--tools" -> {
                val raw = requireNext(arg)
                if (raw != null) {
                    val list = raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                    val unknown = list.filterNot { it in VALID_BUILTIN_TOOLS }
                    if (unknown.isNotEmpty()) {
                        errors += "Unknown tool(s): ${unknown.joinToString(", ")}. Valid: ${VALID_BUILTIN_TOOLS.joinToString(", ")}"
                    } else {
                        tools = list
                    }
                }
            }
            "--session" -> session = requireNext(arg)
            "--session-dir" -> sessionDir = requireNext(arg)
            "-n", "--name" -> name = requireNext(arg)
            "--loop" -> loopSpec = requireNext(arg)
            "--resume-loop" -> resumeLoopId = requireNext(arg)
            else -> {
                if (arg.startsWith("-")) {
                    errors += "Unknown option: $arg"
                } else if (arg.startsWith("@") && arg.length > 1) {
                    fileArgs += arg.substring(1)
                } else {
                    messages += arg
                }
            }
        }
        i++
    }

    return CliArgs(
        mode = mode,
        print = print,
        fullscreen = fullscreen,
        demo = demo,
        provider = provider,
        model = model,
        cliBackend = cliBackend,
        cliPermission = cliPermission,
        cliProtocol = cliProtocol,
        keepApiEnv = keepApiEnv,
        cliDebugLog = cliDebugLog,
        baseUrl = baseUrl,
        apiKey = apiKey,
        thinking = thinking,
        systemPrompt = systemPrompt,
        appendSystemPrompt = appendSystemPrompt,
        tools = tools,
        noTools = noTools,
        noMcp = noMcp,
        trustProject = trustProject,
        session = session,
        noSession = noSession,
        continueRecent = continueRecent,
        resume = resume,
        resumeQuery = resumeQuery,
        forkEntryId = forkEntryId,
        exportHtmlPath = exportHtmlPath,
        modelsPath = modelsPath,
        agentDir = agentDir,
        theme = theme,
        sessionDir = sessionDir,
        name = name,
        noSkills = noSkills,
        noPromptTemplates = noPromptTemplates,
        noContextFiles = noContextFiles,
        listModels = listModels,
        help = help,
        version = version,
        loopSpec = loopSpec,
        resumeLoopId = resumeLoopId,
        messages = messages,
        fileArgs = fileArgs,
        errors = errors,
    )
}

public fun resolveEffectiveCliMode(
    parsed: CliArgs,
    isInteractiveTty: Boolean,
): CliMode {
    if (parsed.mode != null) return parsed.mode
    val hasInlinePrompt = parsed.messages.isNotEmpty() || parsed.fileArgs.isNotEmpty()
    return when {
        parsed.print || hasInlinePrompt -> CliMode.TEXT
        isInteractiveTty -> CliMode.TUI
        else -> CliMode.TEXT
    }
}

public fun resolveEffectiveTuiModeName(
    parsed: CliArgs,
    settingsTuiMode: String = "fullscreen",
): String {
    if (parsed.fullscreen) return "fullscreen"
    return if (settingsTuiMode.equals("regular", ignoreCase = true) || settingsTuiMode.equals("inline", ignoreCase = true)) {
        "regular"
    } else {
        "fullscreen"
    }
}

public fun formatCliHelp(): String = """
pik ($PIK_VERSION) - Coding agent harness

Usage:
  pik [options] [@file ...] [prompt ...]
  pik auth <login|logout|check|status|print-api-key|print-bearer-token|help>
  pik mcp <add|remove|list|login|logout|help>
  pik cli <status|models|login|help>
  pik loop <run|self|ring|phased|parallel|fork-join|resume|status|list|validate|help>

Auth Commands:
  pik auth login [provider]        Log in via OAuth or API key (openai/gpt, openai-codex/codex, google/gemini, google-vertex/vertex, zai/glm, zai-coding-cn/zhipu)
  pik auth logout [provider]       Remove stored credentials from ~/.pik/agent/auth.json
  pik auth status                  Show auth status for all providers
  pik auth check [--json]          Check provider auth status (exit code 0/1/2)

MCP Commands:
  pik mcp add <name> ...           Add an HTTP or stdio MCP server to mcp.json
  pik mcp remove <name> [-l]       Remove an MCP server from mcp.json
  pik mcp list [--json]            Connect and list MCP servers & tools
  pik mcp login/logout <name>      Manage OAuth credentials for an HTTP MCP server

CLI Backend Commands:
  pik cli status [--json]          Probe local codex, claude, agy, and custom ACP CLIs
  pik cli models [name]            Discover models exposed by local CLI backends
  pik cli login <name>             Run vendor login command (codex / claude / agy)

Options:
  -p, --print                     Run in print mode (non-interactive text output)
      --mode <tui|text|json|rpc>  Output/interaction mode (default: tui when interactive, text with prompt)
      --fullscreen                Force alternate-screen fullscreen TUI (default; switch via /settings or Ctrl+K)
      --demo                      Run with offline mock streaming model (no API key required)
      --provider <name>           Provider name or alias (openai/gpt, openai-codex/codex, google/gemini, google-vertex/vertex, zai/glm, zai-coding-cn/zhipu, anthropic, codex-cli, claude-cli, agy-cli, ...)
  -m, --model <id>                Model ID or provider/modelId
      --cli <name>                Shortcut for local CLI backend (codex, claude, agy, or custom ACP name)
      --cli-permission <policy>   CLI permission policy: ask | accept-edits | auto | plan | yolo (default: yolo)
      --cli-protocol <mode>       CLI wire protocol: auto | primary | fallback | acp | stream-json | exec
      --keep-api-env              Keep ambient API key env vars instead of stripping them for subscription CLIs
      --cli-debug-log <path>      Log raw bidirectional CLI JSONL frames to a file for debugging
      --base-url <url>            Override provider API base URL
      --api-key <key>             Override API key (otherwise uses ~/.pik/agent/auth.json or env var)
      --thinking <level>          off | minimal | low | medium | high | xhigh | max
      --system-prompt <text>      Replace default system prompt
      --append-system-prompt <t>  Append text to system prompt (repeatable)
  -t, --tools <list>              Comma-separated built-in tools (read,bash,powershell,edit,write,grep,find,ls)
  -r, --resume [query|path]       Resume a recent session matching query or file path
      --fork <entryId>            Fork the opened session from a specific entry ID
      --export <file.html>        Export the opened session transcript to a self-contained HTML file
      --models <path>             Load custom providers/models from a models.json file
      --agent-dir <dir>           Override agent config directory (default: ${'$'}PIK_CODING_AGENT_DIR or ~/.pik/agent)
      --theme <name>              UI theme name (dark, light, minimal, or custom JSON theme)
  -nt, --no-tools                 Disable all built-in tools
      --no-mcp                    Disable MCP server loading and tools
      --trust-project             Trust project-local .pik/mcp.json for this run
      --no-trust-project          Disallow project-local .pik/mcp.json for this run
      --session <path>            Open or create a specific JSONL session file
      --no-session                Run in-memory without writing session JSONL
  -c, --continue                  Continue most recent session in current directory
      --session-dir <dir>         Override session directory
  -n, --name <name>               Set session display name
  -ns, --no-skills                Disable skill discovery
  -np, --no-prompt-templates      Disable prompt template discovery
  -nc, --no-context-files         Disable AGENTS.md / CLAUDE.md discovery
      --list-models               List built-in models and auth status
      --loop <preset|plan.json>   Launch directly into Loop Mode with the given preset or JSON plan
      --resume-loop <runId>       Resume a persisted Loop Mode run by ID
  -v, --version                   Print version and exit
  -h, --help                      Show this help message
""".trimIndent()
