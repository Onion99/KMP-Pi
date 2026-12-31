package dev.pik.coding.cli

import dev.pik.ai.model.ThinkingLevel
import dev.pik.cli.config.CliPermissionPolicy
import dev.pik.cli.config.CliProtocolMode
import dev.pik.coding.i18n.PikI18n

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
    val language: String? = null,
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
    var language: String? = null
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
            "--lang", "--language" -> language = requireNext(arg)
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
                when {
                    arg.startsWith("--agent-dir=") -> {
                        val v = arg.substringAfter('=')
                        if (v.isEmpty()) errors += "Missing value for --agent-dir" else agentDir = v
                    }
                    arg.startsWith("--lang=") || arg.startsWith("--language=") -> {
                        val v = arg.substringAfter('=')
                        if (v.isEmpty()) errors += "Missing value for ${arg.substringBefore('=')}" else language = v
                    }
                    arg.startsWith("-") -> errors += "Unknown option: $arg"
                    arg.startsWith("@") && arg.length > 1 -> fileArgs += arg.substring(1)
                    else -> messages += arg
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
        language = language,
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

public data class SubcommandDispatch(
    val subcommand: String?,
    val subcommandArgs: List<String>,
    val agentDir: String?,
    val language: String?,
    val errors: List<String> = emptyList(),
)

private fun isCliSubcommand(token: String?): Boolean =
    token == "auth" || token == "cli" || token == "mcp" || token == "loop"

/**
 * Extracts global `--agent-dir` and `--lang` / `--language` options for CLI subcommands
 * (`auth`, `cli`, `mcp`, `loop`) whether placed before or after the subcommand name
 * (stopping option extraction at `--`), returning `subcommand = null` for main CLI invocations.
 */
public fun extractSubcommandDispatch(args: List<String>): SubcommandDispatch {
    var i = 0
    var agentDir: String? = null
    var language: String? = null
    val errors = mutableListOf<String>()

    while (i < args.size) {
        val tok = args[i]
        when {
            tok == "--agent-dir" -> {
                if (i + 1 < args.size) {
                    agentDir = args[i + 1]
                    i += 2
                } else {
                    errors.add("Missing value for --agent-dir")
                    i++
                }
            }
            tok.startsWith("--agent-dir=") -> {
                val v = tok.substringAfter('=')
                if (v.isEmpty()) errors.add("Missing value for --agent-dir") else agentDir = v
                i++
            }
            tok == "--lang" || tok == "--language" -> {
                if (i + 1 < args.size) {
                    language = args[i + 1]
                    i += 2
                } else {
                    errors.add("Missing value for $tok")
                    i++
                }
            }
            tok.startsWith("--lang=") || tok.startsWith("--language=") -> {
                val v = tok.substringAfter('=')
                if (v.isEmpty()) errors.add("Missing value for ${tok.substringBefore('=')}") else language = v
                i++
            }
            else -> break
        }
    }

    val candidate = args.getOrNull(i)
    if (!isCliSubcommand(candidate)) {
        return SubcommandDispatch(
            subcommand = null,
            subcommandArgs = args,
            agentDir = null,
            language = null,
        )
    }

    val subArgs = ArrayList<String>(args.size - i - 1)
    var j = i + 1
    var stopGlobalStrip = false
    while (j < args.size) {
        val tok = args[j]
        if (stopGlobalStrip) {
            subArgs.add(tok)
            j++
            continue
        }
        when {
            tok == "--" -> {
                stopGlobalStrip = true
                subArgs.add(tok)
                j++
            }
            tok == "--lang" || tok == "--language" -> {
                if (j + 1 < args.size) {
                    language = args[j + 1]
                    j += 2
                } else {
                    errors.add("Missing value for $tok")
                    j++
                }
            }
            tok.startsWith("--lang=") || tok.startsWith("--language=") -> {
                val v = tok.substringAfter('=')
                if (v.isEmpty()) errors.add("Missing value for ${tok.substringBefore('=')}") else language = v
                j++
            }
            tok == "--agent-dir" -> {
                if (j + 1 < args.size) {
                    agentDir = args[j + 1]
                    j += 2
                } else {
                    errors.add("Missing value for --agent-dir")
                    j++
                }
            }
            tok.startsWith("--agent-dir=") -> {
                val v = tok.substringAfter('=')
                if (v.isEmpty()) errors.add("Missing value for --agent-dir") else agentDir = v
                j++
            }
            else -> {
                subArgs.add(tok)
                j++
            }
        }
    }

    return SubcommandDispatch(
        subcommand = candidate,
        subcommandArgs = subArgs,
        agentDir = agentDir,
        language = language,
        errors = errors,
    )
}

public fun formatCliHelp(): String = PikI18n.strings.cliHelp(PIK_VERSION)
