package dev.pi.coding.cli

import dev.pi.ai.model.ThinkingLevel

public const val PI_KMP_VERSION: String = "0.1.0-kmp"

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
                    val pos = args[j]
                    if (pos.startsWith("@") && pos.length > 1) fileArgs += pos.substring(1)
                    else messages += pos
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
pi (KMP $PI_KMP_VERSION) - Coding agent harness

Usage:
  pi [options] [@file ...] [prompt ...]
  pi auth <login|logout|check|status|print-api-key|print-bearer-token|help>
  pi mcp <add|remove|list|login|logout|help>

Auth Commands:
  pi auth login [provider]        Log in via OAuth or API key (openai/gpt, openai-codex/codex, google/gemini, google-vertex/vertex)
  pi auth logout [provider]       Remove stored credentials from ~/.pi/agent/auth.json
  pi auth status                  Show auth status for all providers
  pi auth check [--json]          Check provider auth status (exit code 0/1/2)

MCP Commands:
  pi mcp add <name> ...           Add an HTTP or stdio MCP server to mcp.json
  pi mcp remove <name> [-l]       Remove an MCP server from mcp.json
  pi mcp list [--json]            Connect and list MCP servers & tools
  pi mcp login/logout <name>      Manage OAuth credentials for an HTTP MCP server

Options:
  -p, --print                     Run in print mode (non-interactive text output)
      --mode <tui|text|json|rpc>  Output/interaction mode (default: tui when interactive, text with prompt)
      --fullscreen                Force alternate-screen fullscreen TUI (default; switch via /settings or Ctrl+K)
      --demo                      Run with offline mock streaming model (no API key required)
      --provider <name>           Provider name or alias (openai/gpt, openai-codex/codex, google/gemini, google-vertex/vertex, anthropic, ...)
  -m, --model <id>                Model ID or provider/modelId
      --base-url <url>            Override provider API base URL
      --api-key <key>             Override API key (otherwise uses ~/.pi/agent/auth.json or env var)
      --thinking <level>          off | minimal | low | medium | high | xhigh | max
      --system-prompt <text>      Replace default system prompt
      --append-system-prompt <t>  Append text to system prompt (repeatable)
  -t, --tools <list>              Comma-separated built-in tools (read,bash,powershell,edit,write,grep,find,ls)
  -r, --resume [query|path]       Resume a recent session matching query or file path
      --fork <entryId>            Fork the opened session from a specific entry ID
      --export <file.html>        Export the opened session transcript to a self-contained HTML file
      --models <path>             Load custom providers/models from a models.json file
      --agent-dir <dir>           Override agent config directory (default: ~/.pi/agent)
      --theme <name>              UI theme name (dark, light, minimal, or custom JSON theme)
  -nt, --no-tools                 Disable all built-in tools
      --no-mcp                    Disable MCP server loading and tools
      --trust-project             Trust project-local .pi/mcp.json for this run
      --no-trust-project          Disallow project-local .pi/mcp.json for this run
      --session <path>            Open or create a specific JSONL session file
      --no-session                Run in-memory without writing session JSONL
  -c, --continue                  Continue most recent session in current directory
      --session-dir <dir>         Override session directory
  -n, --name <name>               Set session display name
  -ns, --no-skills                Disable skill discovery
  -np, --no-prompt-templates      Disable prompt template discovery
  -nc, --no-context-files         Disable AGENTS.md / CLAUDE.md discovery
      --list-models               List built-in models and auth status
  -v, --version                   Print version and exit
  -h, --help                      Show this help message
""".trimIndent()
