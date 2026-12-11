package pi.resources

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking

class JvmProjectTrustStoreTest {
    @Test
    fun storesCanonicalDecisionsInheritsParentsAndHandlesConcurrentWrites() = runBlocking {
        withTempDir("pi-trust-store") { root ->
            val agentDir = root.resolve("agent")
            val parentDir = Files.createDirectories(root.resolve("trusted-parent"))
            val childDir = Files.createDirectories(parentDir.resolve("nested/project"))

            val store = JvmProjectTrustStore(agentDir)
            // Pure read when agentDir doesn't exist must not create agentDir or lock files.
            assertNull(store.getEntry(childDir.toString()))
            assertFalse(Files.exists(agentDir))

            store.set(parentDir.toString(), true)
            assertEquals(true, store.get(childDir.toString()))
            assertEquals(parentDir.toRealPath().toString(), store.getEntry(childDir.toString())?.path)

            store.set(childDir.toString(), false)
            assertEquals(false, store.get(childDir.toString()))

            // Clearing child restores inherited parent decision.
            store.set(childDir.toString(), null)
            assertEquals(true, store.get(childDir.toString()))

            // Concurrent updates serialize cleanly without leaving temp files behind.
            val projects = (1..8).map { index -> Files.createDirectories(root.resolve("proj-$index")) }
            projects.mapIndexed { index, dir ->
                async {
                    store.set(dir.toString(), index % 2 == 0)
                }
            }.awaitAll()

            for ((index, dir) in projects.withIndex()) {
                assertEquals(index % 2 == 0, store.get(dir.toString()))
            }
            val tmpLeftovers = Files.list(agentDir).use { stream ->
                stream.filter { it.fileName.toString().endsWith(".tmp") }.count()
            }
            assertEquals(0L, tmpLeftovers)
        }
    }

    @Test
    fun rejectsCorruptTrustFileWithoutOverwritingOriginalBytes() = runBlocking {
        withTempDir("pi-trust-corrupt") { root ->
            val agentDir = Files.createDirectories(root.resolve("agent"))
            val projectDir = Files.createDirectories(root.resolve("proj"))
            val trustFile = agentDir.resolve("trust.json")

            for (badContent in listOf("{broken", """{"/p":"yes"}""", """{"/p":bare}""", "[]")) {
                val badBytes = badContent.encodeToByteArray()
                Files.write(trustFile, badBytes)
                val store = JvmProjectTrustStore(agentDir)
                val readErr = assertFailsWith<ProjectTrustException> {
                    store.get(projectDir.toString())
                }
                assertEquals(ProjectTrustException.Code.INVALID_STORE, readErr.code)
                val writeErr = assertFailsWith<ProjectTrustException> {
                    store.set(projectDir.toString(), true)
                }
                assertEquals(ProjectTrustException.Code.INVALID_STORE, writeErr.code)
                assertContentEquals(badBytes, Files.readAllBytes(trustFile))
            }
        }
    }

    @Test
    fun detectsTrustRequiringProjectResourcesAndIgnoresUserAgentsSkills() = withTempDir("pi-trust-detect") { root ->
        val fakeHome = Files.createDirectories(root.resolve("home"))
        Files.createDirectories(fakeHome.resolve(".agents/skills"))
        val workspace = Files.createDirectories(fakeHome.resolve("workspace"))
        val cwd = Files.createDirectories(workspace.resolve("app"))

        // User's ~/.agents/skills must not count as a project trust-requiring resource, even when cwd is home or below it.
        assertTrue(detectTrustRequiringProjectResources(cwd, workspaceRoot = fakeHome, userHome = fakeHome).isEmpty())
        assertTrue(detectTrustRequiringProjectResources(fakeHome, workspaceRoot = fakeHome, userHome = fakeHome).isEmpty())

        // Bare .pi directory does not require trust.
        val piDir = Files.createDirectories(cwd.resolve(".pi"))
        assertTrue(detectTrustRequiringProjectResources(cwd, workspaceRoot = workspace, userHome = fakeHome).isEmpty())

        Files.writeString(piDir.resolve("settings.json"), "{}")
        assertEquals(
            listOf(TrustRequiringResourceKind.SETTINGS),
            detectTrustRequiringProjectResources(cwd, workspaceRoot = workspace, userHome = fakeHome),
        )

        Files.createDirectories(workspace.resolve(".agents/skills"))
        assertEquals(
            listOf(TrustRequiringResourceKind.SETTINGS, TrustRequiringResourceKind.PROJECT_AGENTS_SKILLS),
            detectTrustRequiringProjectResources(cwd, workspaceRoot = workspace, userHome = fakeHome),
        )
    }

    @Test
    fun deduplicatesCaseVariantKeysInTrustFileOnWindows() = runBlocking {
        if (!isWindowsOs()) return@runBlocking
        withTempDir("pi-trust-case") { root ->
            val agentDir = Files.createDirectories(root.resolve("agent"))
            val mixedProject = Files.createDirectories(root.resolve("Project-Mixed"))
            val store = JvmProjectTrustStore(agentDir)

            store.set(mixedProject.toString(), true)
            val lowerPath = mixedProject.toString().lowercase()
            assertEquals(true, store.get(lowerPath))

            store.set(lowerPath, false)
            assertEquals(false, store.get(mixedProject.toString()))
            val trustText = Files.readString(store.trustFilePath)
            assertEquals(1, trustText.lines().count { it.contains("project-mixed", ignoreCase = true) })
        }
    }

    private inline fun withTempDir(prefix: String, block: (Path) -> Unit) {
        val dir = Files.createTempDirectory(prefix)
        try {
            block(dir)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
