package dev.pi.coding.cli

import dev.pi.ai.model.PiAiJson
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
  status [--json]       Probe installation, version, protocol, and login status of local CLI backends
  models [name]         List dynamically discovered models for a CLI backend (codex | claude | agy)
  login <name>          Delegate login to the official CLI (codex login / claude auth login / agy login)
  help                  Show this help message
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
            val statuses = registry.probeAll(settings, forceRefresh = true)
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
            val models = if (targetArg != null) {
                val providerId = resolveCliBackendProviderId(targetArg, settings.customAcp)
                if (providerId == null) {
                    terminal.stderr("Unknown CLI backend '$targetArg'. Try: codex, claude, agy.\n")
                    return 2
                }
                registry.discoverModels(providerId, settings, forceRefresh = true)
            } else {
                registry.discoverAllModels(settings, forceRefresh = true)
            }
            if (models.isEmpty()) {
                terminal.stdout("No dynamic CLI models discovered (built-in `default` fallback models remain available).\n")
                return 0
            }
            for (m in models) {
                terminal.stdout("${m.provider}/${m.id}\t${m.name} (ctx=${m.contextWindow})\n")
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
            interactiveRunner(cmd, cmdArgs, cwd, envPlan.overrideEnv, envPlan.removeKeys)
        }
        else -> {
            terminal.stderr("Unknown cli subcommand: $sub\nRun `pi cli help` for usage.\n")
            2
        }
    }
}
