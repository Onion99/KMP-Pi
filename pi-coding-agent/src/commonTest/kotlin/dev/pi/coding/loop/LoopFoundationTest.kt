package dev.pi.coding.loop

import dev.pi.ai.api.FauxProvider
import dev.pi.ai.model.AssistantMessage
import dev.pi.ai.model.BuiltInModels
import dev.pi.ai.model.ModelRegistry
import dev.pi.ai.model.StopReason
import dev.pi.ai.model.TextContent
import dev.pi.ai.model.Usage
import dev.pi.cli.config.CliBackendsSettings
import dev.pi.cli.driver.CliMcpServerSpec
import dev.pi.cli.process.CliProcessPool
import dev.pi.cli.process.PooledCliResource
import dev.pi.cli.process.ProcessKey
import dev.pi.cli.session.CliBackendRegistry
import dev.pi.coding.mcp.McpManager
import dev.pi.coding.platform.InMemoryFileSystem
import dev.pi.coding.resources.ProjectTrustStore
import dev.pi.coding.sdk.CreateAgentSessionOptions
import dev.pi.coding.sdk.createAgentSession
import dev.pi.coding.session.SessionManager
import dev.pi.mcp.config.McpStdioServerConfig
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

class LoopFoundationTest {

    @Test
    fun inMemoryFileSystemAtomicWriteAndDeleteWork() {
        val fs = InMemoryFileSystem("/workspace")
        val path = "/workspace/state/checkpoint.json"
        fs.writeAtomicText(path, """{"v":1}""")
        assertTrue(fs.exists(path))
        assertEquals("""{"v":1}""", fs.readText(path))

        fs.writeAtomicText(path, """{"v":2}""")
        assertEquals("""{"v":2}""", fs.readText(path))

        assertTrue(fs.delete(path))
        assertFalse(fs.exists(path))
        assertFalse(fs.delete(path))
        assertTrue(fs.delete("/workspace/state"))
        assertFalse(fs.exists("/workspace/state"))
    }

    @Test
    fun closingChildSessionDoesNotDestroySharedCliRegistryOrMcpManager() = runTest {
        val fs = InMemoryFileSystem("/workspace")
        val sharedPool = CliProcessPool(enableBackgroundReaper = false)
        val sharedRegistry = CliBackendRegistry(processPool = sharedPool, discoveryCachePath = null)
        val sharedMcp = McpManager(
            cwd = "/workspace",
            initialServers = mapOf("docs" to McpStdioServerConfig(command = "echo")),
            fs = fs,
        )
        val forwarded = listOf(CliMcpServerSpec(name = "docs", transport = "stdio", command = "echo"))
        val modelRegistry = ModelRegistry()
        val testModel = BuiltInModels.all.first()
        val faux = FauxProvider { m, _, _ ->
            AssistantMessage(
                content = listOf(TextContent("ok")),
                api = m.api,
                provider = m.provider,
                model = m.id,
                usage = Usage(input = 10, output = 5, totalTokens = 15),
                stopReason = StopReason.STOP,
                timestamp = 1L,
            )
        }

        val session = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/workspace",
                model = testModel,
                streamFn = { m, c, o -> faux.stream(m, c, o) },
                modelRegistry = modelRegistry,
                skipModelRegistryMutation = true,
                cliBackendRegistry = sharedRegistry,
                ownsCliBackendRegistry = false,
                mcpManager = sharedMcp,
                ownsMcpManager = false,
                forwardedMcpServers = forwarded,
                sessionManager = SessionManager.inMemory("/workspace"),
                fs = fs,
                includeContextFiles = false,
                includeSkills = false,
                includePromptTemplates = false,
            ),
        )

        assertEquals(forwarded, session.forwardedMcpServers)
        assertTrue(session.currentContextTokenEstimate() >= 0L)

        session.close()

        // Shared CliProcessPool must still be open and usable after child session closes.
        val key = ProcessKey("codex-cli", "/workspace", "fp1")
        var created = 0
        val result = sharedPool.withResource(
            key = key,
            create = {
                created++
                object : PooledCliResource {
                    override val isAlive: Boolean = true
                    override suspend fun close() = Unit
                }
            },
            block = { _, _ -> "ok" },
        )
        assertEquals("ok", result)
        assertEquals(1, created)

        sharedRegistry.closeAll()
        sharedMcp.closeAll()
    }

    @Test
    fun cliBackendRegistryForkForLaneIsolatesProcessPool() = runTest {
        val parentPool = CliProcessPool(enableBackgroundReaper = false)
        val parent = CliBackendRegistry(processPool = parentPool, discoveryCachePath = null)
        val laneA = parent.forkForLane(CliBackendsSettings())
        val laneB = parent.forkForLane(CliBackendsSettings())

        assertNotSame(parent.processPool, laneA.processPool)
        assertNotSame(laneA.processPool, laneB.processPool)

        laneA.closeAll()

        // Closing laneA must not close parent or laneB pools.
        val key = ProcessKey("codex-cli", "/workspace", "fp")
        val laneBResult = laneB.processPool.withResource(
            key = key,
            create = {
                object : PooledCliResource {
                    override val isAlive: Boolean = true
                    override suspend fun close() = Unit
                }
            },
            block = { _, _ -> "alive" },
        )
        assertEquals("alive", laneBResult)

        laneB.closeAll()
        parent.closeAll()
    }

    @Test
    fun projectTrustDetectsProjectLoopConfigs() {
        val fs = InMemoryFileSystem("/repo")
        assertFalse(ProjectTrustStore.hasProjectLoopConfig("/repo", fs))
        assertTrue(ProjectTrustStore.detectProjectConfigFiles("/repo", fs).isEmpty())

        fs.writeText("/repo/.pi/loops/ci-fix.json", "{}")
        assertTrue(ProjectTrustStore.hasProjectLoopConfig("/repo", fs))
        assertTrue(".pi/loops/*.json" in ProjectTrustStore.detectProjectConfigFiles("/repo", fs))
    }
}
