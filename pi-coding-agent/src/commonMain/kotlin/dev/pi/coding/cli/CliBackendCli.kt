package dev.pi.coding.cli

import dev.pi.ai.model.Model
import dev.pi.ai.model.PiAiJson
import dev.pi.ai.model.ThinkingLevel
import dev.pi.ai.model.availableThinkingLevels
import dev.pi.cli.config.CliBackendsSettings
import dev.pi.cli.config.CliEnvPolicy
import dev.pi.cli.config.CliEnvSanitizer
import dev.pi.cli.config.resolveCliBackendProviderId
import dev.pi.cli.driver.CliAvailabilityState
import dev.pi.cli.driver.CliProbeStatus
import dev.pi.cli.process.runCliInteractiveInheritTty
import dev.pi.cli.session.CliBackendRegistry
import kotlinx.serialization.builtins.ListSerializer

public fun formatCliBackendHelp(): String = """
pi cli - Manage local subscription CLI backends (codex, claude, agy, custom ACP)

Usage:
  pi cli <command> [options]

Commands:
  status [--json] [--cached]  Probe installation, version, protocol, and login status of local CLI backends
  models [name] [--refresh]   List dynamically discovered models for a CLI backend (codex | claude | agy)
  login <name>                Delegate login to the official CLI (codex login / claude auth login / agy login)
  help                        Show this help message
""".trimIndent()

public suspend fun runCliBackendCli(
    args: List<String>,
    registry: CliBackendRegistry,
    settings: CliBackendsSettings,
    terminal: AuthTerminal,
    cwd: String? = null,
    interactiveRunner: (command: String, args: List<String>, cwd: String?, env: Map<String, String>, removeEnvKeys: Set<String>) -> Int =
        ::runCliInteractiveInheritTty,
): Int {
    val sub = args.firstOrNull()?.lowercase()
    if (sub == null || sub == "help" || sub == "-h" || sub == "--help") {
        terminal.stdout(formatCliBackendHelp() + "\n")
        return 0
    }
    val rest = args.drop(1)
    return when (sub) {
        "status" -> {
            val jsonOut = "--json" in rest
            val useCached = "--cached" in rest
            val statuses = registry.probeAll(settings, forceRefresh = !useCached)
            if (jsonOut) {
                terminal.stdout(PiAiJson.encodeToString(ListSerializer(CliProbeStatus.serializer()), statuses) + "\n")
            } else {
                terminal.stdout("Local CLI Backend Status:\n")
                for (st in statuses) {
                    val mark = if (st.isReady) "[OK]" else "[  ]"
                    val stateLabel = st.state.name.lowercase()
                    val ver = st.version?.let { " ($it)" }.orEmpty()
                    val proto = st.protocol?.let { " [$it]" }.orEmpty()
                    val path = st.executablePath?.let { " -> $it" }.orEmpty()
                    val detail = st.detail?.takeIf { it.isNotBlank() }?.let { " — $it" }.orEmpty()
                    terminal.stdout("  $mark ${st.providerId.padEnd(14)} $stateLabel$ver$proto$path$detail\n")
                }
            }
            if (statuses.any { it.state == CliAvailabilityState.READY }) 0 else 1
        }
        "models" -> {
            val targetArg = rest.firstOrNull { !it.startsWith("-") }
            val forceRefresh = "--refresh" in rest || "-r" in rest
            if (targetArg != null) {
                val providerId = resolveCliBackendProviderId(targetArg, settings.customAcp)
                if (providerId == null) {
                    terminal.stderr("Unknown CLI backend '$targetArg'. Try: codex, claude, agy.\n")
                    return 2
                }
                val models = registry.discoverModels(providerId, settings, forceRefresh = forceRefresh)
                if (models.isEmpty()) {
                    val fallback = registry.fallbackDefaultModelFor(providerId, settings)
                    if (fallback != null) {
                        printCliModelLine(terminal, fallback, isFallback = true)
                    } else {
                        terminal.stdout("No dynamic CLI models discovered for '$providerId'.\n")
                    }
                    return 0
                }
                for (m in models) {
                    printCliModelLine(terminal, m, isFallback = false)
                }
                return 0
            }

            val discoveredByProvider = registry.discoverModelsByProvider(settings, forceRefresh = forceRefresh)
            var printed = 0
            for ((providerId, models) in discoveredByProvider) {
                if (!settings.configForProvider(providerId).enabled) continue
                if (models.isNotEmpty()) {
                    for (m in models) {
                        printCliModelLine(terminal, m, isFallback = false)
                        printed++
                    }
                } else {
                    registry.fallbackDefaultModelFor(providerId, settings)?.let { fallback ->
                        printCliModelLine(terminal, fallback, isFallback = true)
                        printed++
                    }
                }
            }
            if (printed == 0) {
                terminal.stdout("No CLI backends enabled.\n")
            }
            0
        }
        "login" -> {
            val target = rest.firstOrNull { !it.startsWith("-") }
            if (target == null) {
                terminal.stderr("Usage: pi cli login <codex|claude|agy>\n")
                return 2
            }
            val providerId = resolveCliBackendProviderId(target, settings.customAcp)
            if (providerId == null) {
                terminal.stderr("Unknown CLI backend '$target'. Try: codex, claude, agy.\n")
                return 2
            }
            registry.syncCustomAcpDrivers(settings)
            val driver = registry.getDriver(providerId)
            if (driver == null) {
                terminal.stderr("No driver registered for '$providerId'.\n")
                return 2
            }
            val cfg = settings.configForProvider(providerId)
            val (cmd, cmdArgs) = driver.loginCommand(cfg)
            val envPlan = CliEnvSanitizer.buildPlan(providerId, CliEnvPolicy.SUBSCRIPTION_ONLY, cfg.extraEnv)
            terminal.stdout("Delegating login to `$cmd ${cmdArgs.joinToString(" ")}`...\n")
            val exitCode = interactiveRunner(cmd, cmdArgs, cwd, envPlan.overrideEnv, envPlan.removeKeys)
            registry.invalidateCaches(providerId)
            exitCode
        }
        else -> {
            terminal.stderr("Unknown cli subcommand: $sub\nRun `pi cli help` for usage.\n")
            2
        }
    }
}

private fun printCliModelLine(terminal: AuthTerminal, m: Model, isFallback: Boolean) {
    val levels = availableThinkingLevels(m)
    val effortTag = if (m.reasoning && levels.any { it != ThinkingLevel.OFF }) {
        ", effort=${levels.joinToString("|") { it.name.lowercase() }}"
    } else {
        ""
    }
    val fallbackTag = if (isFallback) ", fallback" else ""
    terminal.stdout("${m.provider}/${m.id}\t${m.name} (ctx=${m.contextWindow}$effortTag$fallbackTag)\n")
}
