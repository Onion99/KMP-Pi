package dev.pik.coding.cli

import dev.pik.ai.auth.ApiKeyCredential
import dev.pik.ai.auth.AuthCheckResult
import dev.pik.ai.auth.AuthCheckStatus
import dev.pik.ai.auth.AuthEvent
import dev.pik.ai.auth.AuthInteraction
import dev.pik.ai.auth.AuthManager
import dev.pik.ai.auth.AuthPrompt
import dev.pik.ai.auth.AuthResult
import dev.pik.ai.auth.AuthSelectOption
import dev.pik.ai.auth.AuthType
import dev.pik.ai.auth.OAuthCredential
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.ModelRegistry
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.isCliProvider
import dev.pik.ai.util.currentTimeMillis
import dev.pik.cli.config.CliBackendsSettings
import dev.pik.cli.config.CliEnvPolicy
import dev.pik.cli.config.CliEnvSanitizer
import dev.pik.cli.process.runCliInteractiveInheritTty
import dev.pik.cli.session.CliBackendRegistry
import dev.pik.coding.platform.FileSystem
import dev.pik.coding.platform.resolveAgentDir
import dev.pik.coding.resources.SettingsManager
import dev.pik.coding.sdk.selectPostLoginDefaultModel
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Platform-independent terminal abstraction for `pik auth` CLI subcommands.
 */
public interface AuthTerminal {
    public val isInteractive: Boolean
    public fun stdout(text: String)
    public fun stderr(text: String)
    public suspend fun readLine(prompt: String): String?
    public suspend fun readSecret(prompt: String): String?
    public fun openBrowser(url: String): Boolean
}

private val DURATION_REGEX = Regex("^(\\d+(?:\\.\\d+)?)(ms|s|m|h|d)?$")
private const val MAX_DURATION_MS: Long = 365L * 86_400_000L

/**
 * Parses duration strings such as `30s`, `5m`, `1h`, `500ms`, `2d`, or bare seconds (`60`).
 * Rejects non-finite, negative, or > 1 year values by returning `null`.
 */
public fun parseDurationMs(raw: String): Long? {
    val trimmed = raw.trim().lowercase()
    if (trimmed.isEmpty()) return null
    val match = DURATION_REGEX.matchEntire(trimmed) ?: return null
    val amount = match.groupValues[1].toDoubleOrNull() ?: return null
    if (!amount.isFinite() || amount < 0.0) return null
    val unit = match.groupValues[2].ifEmpty { "s" }
    val multiplier = when (unit) {
        "ms" -> 1.0
        "s" -> 1_000.0
        "m" -> 60_000.0
        "h" -> 3_600_000.0
        "d" -> 86_400_000.0
        else -> return null
    }
    val product = amount * multiplier
    if (!product.isFinite() || product > MAX_DURATION_MS.toDouble()) return null
    return product.toLong().coerceIn(0L, MAX_DURATION_MS)
}

public fun formatAuthHelp(): String = """
pik auth - Manage provider authentication (GPT / OpenAI, Codex, Gemini, Vertex AI, Z.AI / GLM)

Usage:
  pik auth <command> [options]

Commands:
  login [provider] [--api-key] [--no-browser]
      Log in to a provider and save credentials to ~/.pik/agent/auth.json.
      Providers & aliases:
        openai (gpt, chatgpt)        OpenAI ChatGPT OAuth (browser) or API key
        openai-codex (codex)         OpenAI Codex OAuth (browser PKCE or headless device code)
        google (gemini)              Google Gemini API key
        google-ai-ultra (ai-ultra)   Google AI Ultra plan OAuth (browser PKCE + DPoP)
        google-vertex (vertex)       Google Vertex AI (API key, gcloud ADC, or service account JSON)
        zai (glm, z-ai)              Z.AI Global GLM Coding Plan API key (api.z.ai)
        zai-coding-cn (glm-cn, zhipu, bigmodel)  Z.AI China GLM Coding Plan API key (open.bigmodel.cn)
        anthropic, deepseek, groq, openrouter, xai
        codex-cli, claude-cli, agy-cli           Local subscription CLI backends (delegates to vendor login)

  logout [provider]
      Remove saved credentials for a provider from ~/.pik/agent/auth.json.

  check [--provider <name>] [--model <spec>] [--json] [--credentials] [--no-refresh]
      Check authentication status. Exit codes: 0=ready, 1=not ready, 2=usage error.

  print-api-key [--provider <name>] [--model <spec>]
      Print the resolved API key or OAuth access token to stdout.

  print-bearer-token [--provider <name>] [--model <spec>] [--min-expiry <dur>]
      Print a bearer token, refreshing OAuth tokens expiring within <dur> (e.g. 5m, 30s).

  status
      Show authentication summary for all registered providers.

  help
      Show this help message.
""".trimIndent()

public suspend fun runAuthCli(
    args: List<String>,
    authManager: AuthManager,
    modelRegistry: ModelRegistry = ModelRegistry(),
    terminal: AuthTerminal,
    cwd: String? = null,
    agentDir: String? = null,
    fs: FileSystem? = null,
    cliBackendRegistry: CliBackendRegistry? = null,
    cliSettings: CliBackendsSettings = CliBackendsSettings(),
    interactiveCommandRunner: (command: String, args: List<String>, cwd: String?, env: Map<String, String>, removeEnvKeys: Set<String>) -> Int =
        ::runCliInteractiveInheritTty,
): Int {
    val subcommand = args.firstOrNull()?.lowercase()
    if (subcommand == null || subcommand == "help" || subcommand == "-h" || subcommand == "--help") {
        terminal.stdout(formatAuthHelp() + "\n")
        return 0
    }
    val rest = args.drop(1)
    return when (subcommand) {
        "login" -> runAuthLogin(
            args = rest,
            authManager = authManager,
            modelRegistry = modelRegistry,
            terminal = terminal,
            cwd = cwd,
            agentDir = agentDir,
            fs = fs,
            cliBackendRegistry = cliBackendRegistry,
            cliSettings = cliSettings,
            interactiveCommandRunner = interactiveCommandRunner,
        )
        "logout" -> runAuthLogout(rest, authManager, terminal)
        "check" -> runAuthCheck(rest, authManager, modelRegistry, terminal, cliBackendRegistry, cliSettings)
        "print-api-key" -> runPrintToken(rest, authManager, modelRegistry, terminal, bearerMode = false)
        "print-bearer-token" -> runPrintToken(rest, authManager, modelRegistry, terminal, bearerMode = true)
        "status" -> runAuthStatus(authManager, terminal, cliBackendRegistry, cliSettings)
        else -> {
            terminal.stderr("Unknown auth command: $subcommand\nRun `pik auth help` for usage.\n")
            2
        }
    }
}

private suspend fun runAuthLogin(
    args: List<String>,
    authManager: AuthManager,
    modelRegistry: ModelRegistry,
    terminal: AuthTerminal,
    cwd: String? = null,
    agentDir: String? = null,
    fs: FileSystem? = null,
    cliBackendRegistry: CliBackendRegistry? = null,
    cliSettings: CliBackendsSettings = CliBackendsSettings(),
    interactiveCommandRunner: (command: String, args: List<String>, cwd: String?, env: Map<String, String>, removeEnvKeys: Set<String>) -> Int =
        ::runCliInteractiveInheritTty,
): Int {
    var providerArg: String? = null
    var forceApiKey = false
    var noBrowser = false

    var i = 0
    while (i < args.size) {
        when (val a = args[i]) {
            "-h", "--help" -> {
                terminal.stdout(formatAuthHelp() + "\n")
                return 0
            }
            "--api-key" -> forceApiKey = true
            "--no-browser" -> noBrowser = true
            "--provider", "-p" -> {
                if (i + 1 >= args.size) {
                    terminal.stderr("Error: $a requires a value\n")
                    return 2
                }
                providerArg = args[++i]
            }
            else -> {
                if (a.startsWith("-")) {
                    terminal.stderr("Error: Unknown option for auth login: $a\n")
                    return 2
                }
                if (providerArg == null) {
                    providerArg = a
                } else {
                    terminal.stderr("Error: Unexpected argument: $a\n")
                    return 2
                }
            }
        }
        i++
    }

    val providerId = if (providerArg != null) {
        if (
            providerArg.equals("glm", ignoreCase = true) &&
            terminal.isInteractive &&
            authManager.getProvider(KnownProvider.ZAI) != null &&
            authManager.getProvider(KnownProvider.ZAI_CODING_CN) != null
        ) {
            try {
                promptSelect(
                    terminal = terminal,
                    message = "Select GLM (Z.AI) region/endpoint",
                    options = listOf(
                        AuthSelectOption(
                            id = KnownProvider.ZAI,
                            label = "zai — Z.AI (GLM Global)",
                            description = "https://api.z.ai/api/coding/paas/v4",
                        ),
                        AuthSelectOption(
                            id = KnownProvider.ZAI_CODING_CN,
                            label = "zai-coding-cn — Z.AI Coding CN (GLM China)",
                            description = "https://open.bigmodel.cn/api/coding/paas/v4",
                        ),
                    ),
                ) ?: return 1
            } catch (e: IllegalArgumentException) {
                terminal.stderr("Error: ${e.message}\n")
                return 2
            }
        } else {
            val resolved = authManager.resolveProviderId(providerArg)
            if (resolved == null) {
                terminal.stderr(
                    "Unknown provider: $providerArg\nSupported providers: ${authManager.getProviders().joinToString(", ") { it.id }}\n",
                )
                return 2
            }
            resolved
        }
    } else {
        if (!terminal.isInteractive) {
            terminal.stderr("Error: Specify a provider in non-interactive mode (e.g. `pik auth login openai` or `pik auth login google`).\n")
            return 2
        }
        val providers = authManager.getProviders()
        try {
            promptSelect(
                terminal = terminal,
                message = "Select provider to log in",
                options = providers.map { def ->
                    val modes = buildList {
                        if (def.oauth != null) add("OAuth")
                        if (def.apiKey != null) add("API key")
                    }.joinToString(" / ")
                    AuthSelectOption(
                        id = def.id,
                        label = "${def.id} — ${def.name}",
                        description = modes,
                    )
                },
            ) ?: return 1
        } catch (e: IllegalArgumentException) {
            terminal.stderr("Error: ${e.message}\n")
            return 2
        }
    }

    if (isCliProvider(providerId)) {
        val reg = cliBackendRegistry
        if (reg == null) {
            terminal.stderr("CLI backend login is unavailable in this environment.\n")
            return 1
        }
        reg.syncCustomAcpDrivers(cliSettings)
        val driver = reg.getDriver(providerId)
        if (driver == null) {
            terminal.stderr("Unknown CLI backend provider: $providerId\n")
            return 2
        }
        val cfg = cliSettings.configForProvider(providerId)
        val (cmd, cmdArgs) = driver.loginCommand(cfg)
        val envPlan = CliEnvSanitizer.buildPlan(providerId, CliEnvPolicy.SUBSCRIPTION_ONLY, cfg.extraEnv)
        terminal.stdout("Delegating login to `$cmd ${cmdArgs.joinToString(" ")}`...\n")
        val exit = interactiveCommandRunner(cmd, cmdArgs, cwd, envPlan.overrideEnv, envPlan.removeKeys)
        reg.invalidateCaches(providerId)
        if (exit == 0) {
            val discovered = runCatching {
                reg.discoverModels(providerId, cliSettings, forceRefresh = true)
            }.getOrDefault(emptyList())
            reg.syncModelsToRegistry(modelRegistry, mapOf(providerId to discovered), cliSettings)
        }
        if (exit == 0 && fs != null) {
            val settingsManager = SettingsManager.load(
                cwd = cwd ?: "",
                agentDir = agentDir,
                fs = fs,
                includeProjectSettings = false,
            )
            val selected = selectPostLoginDefaultModel(
                loggedProviderId = providerId,
                savedDefaultProvider = settingsManager.getDefaultProvider(),
                savedDefaultModel = settingsManager.getDefaultModel(),
                modelRegistry = modelRegistry,
                authManager = authManager,
            )
            if (selected != null) {
                settingsManager.setDefaultModel(selected.provider, selected.id)
                runCatching { settingsManager.saveGlobal() }
                    .onSuccess { terminal.stdout("Default model set to ${selected.provider}/${selected.id}\n") }
            }
        }
        return exit
    }

    val interaction = TerminalAuthInteraction(terminal = terminal, noBrowser = noBrowser)
    return try {
        val (def, saved) = authManager.login(
            providerRef = providerId,
            interaction = interaction,
            preferApiKey = forceApiKey,
            preferBrowser = !noBrowser,
        )
        val authPathLabel = if (fs != null) {
            fs.resolve(resolveAgentDir(agentDir, fs), "auth.json")
        } else {
            "~/.pik/agent/auth.json"
        }
        val signedInLabel = if (saved is OAuthCredential) def.oauth?.signedInLabel?.takeIf { it.isNotBlank() } else null
        if (signedInLabel != null) {
            terminal.stdout("\n$signedInLabel. Credentials saved to $authPathLabel\n")
        } else {
            val kind = when (saved) {
                is OAuthCredential -> "OAuth"
                is ApiKeyCredential -> if (saved.key.isNullOrBlank()) "Environment/ADC" else "API key"
            }
            terminal.stdout("\nSuccessfully logged in to ${def.id} ($kind). Credentials saved to $authPathLabel\n")
        }
        if (fs != null) {
            val settingsManager = SettingsManager.load(
                cwd = cwd ?: "",
                agentDir = agentDir,
                fs = fs,
                includeProjectSettings = false,
            )
            val selected = selectPostLoginDefaultModel(
                loggedProviderId = def.id,
                savedDefaultProvider = settingsManager.getDefaultProvider(),
                savedDefaultModel = settingsManager.getDefaultModel(),
                modelRegistry = modelRegistry,
                authManager = authManager,
            )
            if (selected != null) {
                settingsManager.setDefaultModel(selected.provider, selected.id)
                runCatching { settingsManager.saveGlobal() }
                    .onSuccess {
                        terminal.stdout("Default model set to ${selected.provider}/${selected.id}\n")
                    }
                    .onFailure { err ->
                        terminal.stderr(
                            "Warning: Could not persist default model to settings.json: ${err.message ?: err}\n",
                        )
                    }
            }
        }
        0
    } catch (e: Throwable) {
        terminal.stderr("Login failed for $providerId: ${e.message ?: e}\n")
        1
    }
}

private suspend fun runAuthLogout(
    args: List<String>,
    authManager: AuthManager,
    terminal: AuthTerminal,
): Int {
    var providerArg: String? = null
    var i = 0
    while (i < args.size) {
        when (val a = args[i]) {
            "-h", "--help" -> {
                terminal.stdout(formatAuthHelp() + "\n")
                return 0
            }
            "--provider", "-p" -> {
                if (i + 1 >= args.size) {
                    terminal.stderr("Error: $a requires a value\n")
                    return 2
                }
                providerArg = args[++i]
            }
            else -> {
                if (a.startsWith("-")) {
                    terminal.stderr("Error: Unknown option for auth logout: $a\n")
                    return 2
                }
                if (providerArg == null) providerArg = a
                else {
                    terminal.stderr("Error: Unexpected argument: $a\n")
                    return 2
                }
            }
        }
        i++
    }

    val providerId = if (providerArg != null) {
        authManager.resolveProviderId(providerArg) ?: providerArg
    } else {
        val stored = authManager.credentialStore.list().map { it.providerId }.sorted()
        if (stored.isEmpty()) {
            terminal.stdout("No stored credentials to remove.\n")
            return 0
        }
        if (!terminal.isInteractive) {
            terminal.stderr("Error: Specify a provider to log out (stored: ${stored.joinToString(", ")}).\n")
            return 2
        }
        try {
            promptSelect(
                terminal = terminal,
                message = "Select provider to log out",
                options = stored.map { AuthSelectOption(id = it, label = it) },
            ) ?: return 1
        } catch (e: IllegalArgumentException) {
            terminal.stderr("Error: ${e.message}\n")
            return 2
        }
    }

    val existed = authManager.logout(providerId)
    if (existed) {
        terminal.stdout("Removed stored credentials for $providerId.\n")
    } else {
        terminal.stdout("No stored credentials found for $providerId.\n")
    }
    return 0
}

private suspend fun runAuthCheck(
    args: List<String>,
    authManager: AuthManager,
    modelRegistry: ModelRegistry,
    terminal: AuthTerminal,
    cliBackendRegistry: CliBackendRegistry? = null,
    cliSettings: CliBackendsSettings = CliBackendsSettings(),
): Int {
    var providerArg: String? = null
    var modelArg: String? = null
    var jsonOutput = false
    var includeCredentials = false
    var refresh = true

    var i = 0
    while (i < args.size) {
        when (val a = args[i]) {
            "-h", "--help" -> {
                terminal.stdout(formatAuthHelp() + "\n")
                return 0
            }
            "--provider", "-p" -> {
                if (i + 1 >= args.size) {
                    terminal.stderr("Error: $a requires a value\n")
                    return 2
                }
                providerArg = args[++i]
            }
            "--model", "-m" -> {
                if (i + 1 >= args.size) {
                    terminal.stderr("Error: $a requires a value\n")
                    return 2
                }
                modelArg = args[++i]
            }
            "--json" -> jsonOutput = true
            "--credentials" -> includeCredentials = true
            "--no-refresh" -> refresh = false
            else -> {
                if (a.startsWith("-")) {
                    terminal.stderr("Error: Unknown option for auth check: $a\n")
                    return 2
                }
                if (providerArg == null) providerArg = a
                else {
                    terminal.stderr("Error: Unexpected argument: $a\n")
                    return 2
                }
            }
        }
        i++
    }

    val resolvedProvider = resolveProviderFromArgs(providerArg, modelArg, authManager, modelRegistry)
    if (providerArg != null || modelArg != null) {
        if (resolvedProvider == null) {
            terminal.stderr("Error: Could not resolve provider from arguments.\n")
            return 2
        }
        if (isCliProvider(resolvedProvider) && cliBackendRegistry != null) {
            val probe = cliBackendRegistry.probeStatus(resolvedProvider, cliSettings, forceRefresh = true)
            val check = AuthCheckResult(
                status = if (probe.isReady) AuthCheckStatus.READY else AuthCheckStatus.NOT_READY,
                provider = resolvedProvider,
                reason = if (probe.isReady) null else (probe.detail ?: probe.state.name.lowercase()),
                authType = if (probe.isReady) AuthType.CLI_DELEGATED else null,
                source = probe.executablePath ?: probe.protocol,
            )
            if (jsonOutput) {
                terminal.stdout(PikAiJson.encodeToString(checkToJson(check, null, null)) + "\n")
            } else {
                terminal.stdout(formatCheckHuman(check, null) + "\n")
            }
            return if (check.status == AuthCheckStatus.READY) 0 else 1
        }
        val check = authManager.checkAuth(resolvedProvider, refresh = refresh)
        val storedCred = authManager.credentialStore.read(resolvedProvider)
        val authRes = if (includeCredentials && check.status == AuthCheckStatus.READY) {
            runCatching { authManager.resolveAuth(resolvedProvider, allowRefresh = false) }.getOrNull()
        } else null
        if (jsonOutput) {
            terminal.stdout(PikAiJson.encodeToString(checkToJson(check, storedCred, authRes)) + "\n")
        } else {
            terminal.stdout(formatCheckHuman(check, storedCred) + "\n")
        }
        return if (check.status == AuthCheckStatus.READY) 0 else 1
    }

    val results = coroutineScope {
        authManager.getProviders().map { def ->
            async {
                val check = authManager.checkAuth(def.id, refresh = refresh)
                val storedCred = authManager.credentialStore.read(def.id)
                val authRes = if (includeCredentials && check.status == AuthCheckStatus.READY) {
                    runCatching { authManager.resolveAuth(def.id, allowRefresh = false) }.getOrNull()
                } else null
                Triple(check, storedCred, authRes)
            }
        }.awaitAll()
    }
    if (jsonOutput) {
        val arr = JsonArray(results.map { (c, cred, res) -> checkToJson(c, cred, res) })
        terminal.stdout(PikAiJson.encodeToString(arr) + "\n")
    } else {
        for ((check, storedCred, _) in results) {
            terminal.stdout(formatCheckHuman(check, storedCred) + "\n")
        }
    }
    return if (results.any { it.first.status == AuthCheckStatus.READY }) 0 else 1
}

private suspend fun runPrintToken(
    args: List<String>,
    authManager: AuthManager,
    modelRegistry: ModelRegistry,
    terminal: AuthTerminal,
    bearerMode: Boolean,
): Int {
    var providerArg: String? = null
    var modelArg: String? = null
    var minExpiryMs: Long? = null

    var i = 0
    while (i < args.size) {
        when (val a = args[i]) {
            "-h", "--help" -> {
                terminal.stdout(formatAuthHelp() + "\n")
                return 0
            }
            "--provider", "-p" -> {
                if (i + 1 >= args.size) {
                    terminal.stderr("Error: $a requires a value\n")
                    return 2
                }
                providerArg = args[++i]
            }
            "--model", "-m" -> {
                if (i + 1 >= args.size) {
                    terminal.stderr("Error: $a requires a value\n")
                    return 2
                }
                modelArg = args[++i]
            }
            "--min-expiry" -> {
                if (!bearerMode) {
                    terminal.stderr("Error: --min-expiry is only valid for print-bearer-token\n")
                    return 2
                }
                if (i + 1 >= args.size) {
                    terminal.stderr("Error: --min-expiry requires a duration (e.g. 5m, 30s)\n")
                    return 2
                }
                val parsed = parseDurationMs(args[++i])
                if (parsed == null) {
                    terminal.stderr("Error: Invalid duration for --min-expiry\n")
                    return 2
                }
                minExpiryMs = parsed
            }
            else -> {
                if (a.startsWith("-")) {
                    terminal.stderr("Error: Unknown option: $a\n")
                    return 2
                }
                if (providerArg == null) providerArg = a
                else {
                    terminal.stderr("Error: Unexpected argument: $a\n")
                    return 2
                }
            }
        }
        i++
    }

    val provider = resolveProviderFromArgs(providerArg, modelArg, authManager, modelRegistry)
    if (provider == null) {
        terminal.stderr("Error: Specify --provider <name> or --model <spec>\n")
        return 2
    }

    return try {
        val result = authManager.resolveAuth(
            providerRef = provider,
            minOAuthValidityMs = minExpiryMs ?: (5 * 60 * 1000L),
        )
        val token = extractAuthCredentialToken(result)
        if (token == null) {
            terminal.stderr("No API key/token available for $provider. Run `pik auth login $provider`.\n")
            1
        } else {
            terminal.stdout(token + "\n")
            0
        }
    } catch (e: Throwable) {
        terminal.stderr("Failed to resolve credentials for $provider: ${e.message ?: e}\n")
        1
    }
}

private suspend fun runAuthStatus(
    authManager: AuthManager,
    terminal: AuthTerminal,
    cliBackendRegistry: CliBackendRegistry? = null,
    cliSettings: CliBackendsSettings = CliBackendsSettings(),
): Int {
    terminal.stdout("Provider Authentication Status:\n")
    for (def in authManager.getProviders()) {
        val check = authManager.checkAuth(def.id, refresh = false)
        val storedCred = authManager.credentialStore.read(def.id)
        terminal.stdout("  ${formatCheckHuman(check, storedCred)}\n")
    }
    if (cliBackendRegistry != null) {
        val statuses = cliBackendRegistry.probeAll(cliSettings, forceRefresh = true)
        if (statuses.isNotEmpty()) {
            terminal.stdout("\nCLI Backends (subscription):\n")
            for (st in statuses) {
                val mark = if (st.isReady) "[OK]" else "[  ]"
                val detail = buildString {
                    append(if (st.isReady) "cli_delegated" else st.state.name.lowercase())
                    st.version?.let { append(" (").append(it).append(")") }
                    st.executablePath?.let { append(" via ").append(it) }
                    if (!st.isReady && !st.detail.isNullOrBlank()) append(" — ").append(st.detail)
                }
                terminal.stdout("  $mark ${st.providerId.padEnd(16)} $detail\n")
            }
        }
    }
    return 0
}

private fun resolveProviderFromArgs(
    providerArg: String?,
    modelArg: String?,
    authManager: AuthManager,
    modelRegistry: ModelRegistry,
): String? {
    if (!providerArg.isNullOrBlank()) {
        return authManager.resolveProviderId(providerArg) ?: providerArg
    }
    if (!modelArg.isNullOrBlank()) {
        val slash = modelArg.indexOf('/')
        if (slash > 0) {
            val raw = modelArg.substring(0, slash)
            return authManager.resolveProviderId(raw) ?: raw
        }
        val found = modelRegistry.resolve(modelArg)
        if (found != null) return authManager.resolveProviderId(found.provider) ?: found.provider
    }
    return null
}

private fun formatCheckHuman(check: AuthCheckResult, storedCred: dev.pik.ai.auth.Credential?): String {
    val isReady = check.status == AuthCheckStatus.READY
    val mark = if (isReady) "[OK]" else "[  ]"
    val detail = when (check.status) {
        AuthCheckStatus.READY -> buildString {
            append(check.authType?.name?.lowercase() ?: "ready")
            check.source?.let { append(" via ").append(it) }
            if (storedCred is OAuthCredential) {
                val remainingSec = ((storedCred.expires - currentTimeMillis()) / 1000L)
                if (remainingSec > 0) append(" (expires in ${formatRemainingTime(remainingSec)})")
                else append(" (expired; will refresh)")
            }
        }
        AuthCheckStatus.INVALID -> "invalid: ${check.reason ?: "error"}"
        AuthCheckStatus.NOT_READY -> check.reason?.takeIf { it.isNotBlank() } ?: "not configured"
    }
    return "$mark ${check.provider.padEnd(16)} $detail"
}

private val BEARER_HEADER_REGEX = Regex("^Bearer\\s+(.+)$", RegexOption.IGNORE_CASE)

internal fun extractAuthCredentialToken(result: AuthResult?): String? {
    val apiKey = result?.auth?.apiKey?.takeIf { it.isNotBlank() }
    if (apiKey != null) return apiKey
    val authHeader = result?.auth?.headers?.entries
        ?.firstOrNull { it.key.equals("authorization", ignoreCase = true) }
        ?.value
        ?.trim()
        ?: return null
    return BEARER_HEADER_REGEX.matchEntire(authHeader)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
}

private fun formatRemainingTime(seconds: Long): String = when {
    seconds < 60 -> "${seconds}s"
    seconds < 3600 -> "${seconds / 60}m"
    seconds < 86_400 -> "${seconds / 3600}h ${(seconds % 3600) / 60}m"
    else -> "${seconds / 86_400}d"
}

private fun checkToJson(
    check: AuthCheckResult,
    storedCred: dev.pik.ai.auth.Credential?,
    authRes: AuthResult?,
): JsonObject = buildJsonObject {
    put("provider", check.provider)
    put("status", when (check.status) {
        AuthCheckStatus.READY -> "ready"
        AuthCheckStatus.NOT_READY -> "not_ready"
        AuthCheckStatus.INVALID -> "invalid"
    })
    put("authenticated", check.status == AuthCheckStatus.READY)
    check.authType?.let {
        put(
            "authType",
            when (it) {
                AuthType.API_KEY -> "api_key"
                AuthType.OAUTH -> "oauth"
                AuthType.CLI_DELEGATED -> "cli_delegated"
            },
        )
    }
    check.source?.let { put("source", it) }
    if (storedCred is OAuthCredential) {
        put("expiresAt", storedCred.expires)
    }
    check.reason?.let { put("reason", it) }
    if (authRes != null) {
        put(
            "credentials",
            buildJsonObject {
                authRes.auth.apiKey?.let { put("apiKey", it) }
                authRes.auth.headers?.let { hdrs ->
                    put("headers", JsonObject(hdrs.mapValues { (_, v) -> JsonPrimitive(v ?: "") }))
                }
                authRes.env?.let { env ->
                    put("env", JsonObject(env.mapValues { (_, v) -> JsonPrimitive(v) }))
                }
            },
        )
    }
}

private suspend fun promptSelect(
    terminal: AuthTerminal,
    message: String,
    options: List<AuthSelectOption>,
): String? {
    terminal.stderr("$message\n")
    options.forEachIndexed { idx, opt ->
        val desc = opt.description?.let { " ($it)" } ?: ""
        terminal.stderr("  ${idx + 1}. ${opt.label}$desc\n")
    }
    val raw = terminal.readLine("Select [1-${options.size}]: ")?.trim() ?: return null
    if (raw.isEmpty()) return options.firstOrNull()?.id
    val num = raw.toIntOrNull()
    if (num != null && num in 1..options.size) {
        return options[num - 1].id
    }
    return options.firstOrNull {
        it.id.equals(raw, ignoreCase = true) || it.label.equals(raw, ignoreCase = true)
    }?.id ?: throw IllegalArgumentException("Invalid selection: $raw")
}

private class TerminalAuthInteraction(
    private val terminal: AuthTerminal,
    private val noBrowser: Boolean,
) : AuthInteraction {
    override suspend fun prompt(prompt: AuthPrompt): String = when (prompt) {
        is AuthPrompt.Text -> {
            val phHint = prompt.placeholder?.takeIf { it.isNotEmpty() }?.let { " [$it]" } ?: ""
            terminal.readLine("${prompt.message}$phHint: ")?.trim().orEmpty()
        }
        is AuthPrompt.ManualCode -> {
            val phHint = prompt.placeholder?.takeIf { it.isNotEmpty() }?.let { " ($it)" } ?: ""
            terminal.readLine("${prompt.message}$phHint: ")?.trim().orEmpty()
        }
        is AuthPrompt.Secret -> {
            terminal.readSecret("${prompt.message}: ")?.trim()
                ?: throw IllegalStateException("Input cancelled")
        }
        is AuthPrompt.Select -> {
            promptSelect(terminal, prompt.message, prompt.options)
                ?: throw IllegalStateException("Selection cancelled")
        }
    }

    override fun notify(event: AuthEvent) {
        when (event) {
            is AuthEvent.AuthUrl -> {
                terminal.stderr("\nAuthorize in browser:\n  ${event.url}\n")
                event.instructions?.let { terminal.stderr("  $it\n") }
                if (!noBrowser && terminal.openBrowser(event.url)) {
                    terminal.stderr("  (Opened browser automatically)\n")
                }
            }
            is AuthEvent.DeviceCode -> {
                terminal.stderr("\nOpen: ${event.verificationUri}\n")
                terminal.stderr("Enter code: ${event.userCode}\n")
                if (!noBrowser) {
                    terminal.openBrowser(event.verificationUri)
                }
            }
            is AuthEvent.Progress -> {
                terminal.stderr("\n${event.message}\n")
            }
            is AuthEvent.Info -> {
                terminal.stderr("${event.message}\n")
                for ((label, url) in event.links) {
                    terminal.stderr("  $label: $url\n")
                }
            }
        }
    }
}
