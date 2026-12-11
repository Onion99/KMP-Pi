package pi.resources

import java.nio.file.Path

/** Convenience factory for creating a JVM-backed [ResourceLoader]. */
object JvmResourceLoader {
    fun defaultAgentDir(
        env: Map<String, String> = System.getenv(),
        userHome: Path = defaultUserHomePath(),
    ): Path = resolveAgentDirPath(env, userHome)

    fun create(
        workspaceRoot: Path,
        cwd: Path = workspaceRoot,
        agentDir: Path = defaultAgentDir(),
        userHome: Path = defaultUserHomePath(),
        explicitSettings: SettingsLayer = SettingsLayer(),
        trustOverride: Boolean? = null,
        prompter: ProjectTrustPrompter? = null,
        useTrustStore: Boolean = true,
    ): ResourceLoader {
        val fileSystem = JvmResourceFileSystem(
            workspaceRoot = workspaceRoot,
            cwd = cwd,
            agentDir = agentDir,
            userHome = userHome,
        )
        val trustStore = if (useTrustStore) JvmProjectTrustStore(agentDir) else null
        return ResourceLoader(
            fileSystem = fileSystem,
            trustStore = trustStore,
            initialOptions = ResourceLoaderOptions(
                explicitSettings = explicitSettings,
                trustOverride = trustOverride,
                prompter = prompter,
            ),
        )
    }
}
