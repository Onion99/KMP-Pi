package pi.resources

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest

class ResourceLoaderCommonTest {
    @Test
    fun resolvesProjectTrustPrecedenceAndNonInteractiveFailClosed() = runTest {
        val fs = InMemoryResourceFileSystem(
            rawWorkspaceRoot = "/repo",
            rawCwd = "/repo/apps/cli",
            rawAgentDir = "/home/user/.pi/agent",
        )
        fs.setUserSettingsJson("""{"defaultModel":"user-model","defaultProjectTrust":"ask"}""")
        fs.setProjectSettingsJson("""{"defaultModel":"project-model","defaultProjectTrust":"always"}""")
        val trustStore = InMemoryProjectTrustStore()

        // 1. Non-interactive with ASK and no saved decision -> fail closed (untrusted).
        val loader = ResourceLoader(fs, trustStore)
        val first = loader.reload()
        assertFalse(first.projectTrusted)
        assertEquals(ProjectTrustReason.NON_INTERACTIVE_UNDECIDED, first.trustStatus.reason)
        assertTrue(first.trustStatus.requiresTrustDecision)
        assertEquals("user-model", first.settings.defaultModel)
        assertEquals(SettingSource.USER, first.settings.sourceOf(SettingKey.DEFAULT_MODEL))
        assertTrue(first.diagnostics.any { it.severity == DiagnosticSeverity.WARNING && it.path == fs.projectSettingsPath }
            .not())

        // 2. Explicit override = true grants trust and warns if project tried to override defaultProjectTrust.
        val overrideTrusted = loader.reload(ResourceLoaderOptions(trustOverride = true))
        assertTrue(overrideTrusted.projectTrusted)
        assertEquals(ProjectTrustReason.EXPLICIT_OVERRIDE, overrideTrusted.trustStatus.reason)
        assertEquals("project-model", overrideTrusted.settings.defaultModel)
        assertEquals(SettingSource.PROJECT, overrideTrusted.settings.sourceOf(SettingKey.DEFAULT_MODEL))
        assertEquals(DefaultProjectTrust.ASK, overrideTrusted.settings.defaultProjectTrust)
        assertTrue(overrideTrusted.diagnostics.any { it.message.contains("defaultProjectTrust") })

        // 3. Interactive prompt persists trust for parent folder and reloads cleanly without override.
        var promptSeenOptions = emptyList<ProjectTrustPromptOption>()
        val prompted = loader.reload(
            ResourceLoaderOptions(
                prompter = ProjectTrustPrompter { cwd, options ->
                    promptSeenOptions = options
                    val parentOption = options.first { it.label.startsWith("Trust parent folder") }
                    assertEquals("/repo/apps/cli", cwd)
                    TrustPromptResolution.Selected(parentOption.trusted, parentOption.updates)
                },
            ),
        )
        assertTrue(prompted.projectTrusted)
        assertEquals(ProjectTrustReason.INTERACTIVE_PROMPT, prompted.trustStatus.reason)
        assertTrue(promptSeenOptions.any { it.label == "Trust (this session only)" })
        assertEquals(true, trustStore.get("/repo/apps"))

        // 4. Child override false beats inherited parent true; clearing it restores parent inheritance.
        trustStore.set("/repo/apps/cli", false)
        val deniedChild = loader.reload(ResourceLoaderOptions())
        assertFalse(deniedChild.projectTrusted)
        assertEquals(ProjectTrustReason.SAVED_DECISION, deniedChild.trustStatus.reason)
        assertEquals("/repo/apps/cli", deniedChild.trustStatus.matchedRulePath)
        assertEquals("user-model", deniedChild.settings.defaultModel)

        trustStore.set("/repo/apps/cli", null)
        val restoredParent = loader.reload(ResourceLoaderOptions())
        assertTrue(restoredParent.projectTrusted)
        assertEquals("/repo/apps", restoredParent.trustStatus.matchedRulePath)
        assertEquals("project-model", restoredParent.settings.defaultModel)
    }

    @Test
    fun treatsProjectWithoutTrustRequiringResourcesAsTrustedUnlessExplicitlyDenied() = runTest {
        val fs = InMemoryResourceFileSystem(rawWorkspaceRoot = "/repo", rawCwd = "/repo")
        val trustStore = InMemoryProjectTrustStore()
        val loader = ResourceLoader(fs, trustStore)

        val initial = loader.reload()
        assertTrue(initial.projectTrusted)
        assertEquals(ProjectTrustReason.NO_TRUST_REQUIRING_RESOURCES, initial.trustStatus.reason)
        assertFalse(initial.trustStatus.requiresTrustDecision)

        trustStore.set("/repo", false)
        val denied = loader.reload()
        assertFalse(denied.projectTrusted)
        assertEquals(ProjectTrustReason.SAVED_DECISION, denied.trustStatus.reason)
    }

    @Test
    fun failsClosedWhenTrustStoreIsCorrupt() = runTest {
        val fs = InMemoryResourceFileSystem(rawWorkspaceRoot = "/repo")
        val corruptStore = object : ProjectTrustStore {
            override suspend fun getEntry(cwd: String): TrustDecisionEntry? {
                throw ProjectTrustException(ProjectTrustException.Code.INVALID_STORE, "Corrupt trust.json")
            }

            override suspend fun setMany(updates: List<TrustUpdate>) = Unit
        }
        fs.setProjectSettingsJson("""{"defaultModel":"project-model"}""")
        val loader = ResourceLoader(fs, corruptStore)

        val snap = loader.reload()
        assertFalse(snap.projectTrusted)
        assertEquals(ProjectTrustReason.CORRUPT_STORE, snap.trustStatus.reason)
        assertNull(snap.settings.defaultModel)
        assertTrue(snap.diagnostics.any { it.severity == DiagnosticSeverity.ERROR && it.message.contains("Corrupt trust.json") })
    }

    @Test
    fun discoversContextFilesInDirectoryPriorityOrderAndRendersSources() = runTest {
        val fs = InMemoryResourceFileSystem(
            rawWorkspaceRoot = "/ws",
            rawCwd = "/ws/packages/core",
            rawAgentDir = "/user/.pi/agent",
        )
        // Untrusted project should still discover context instruction files.
        fs.setProjectSettingsJson("""{"defaultModel":"should-be-skipped"}""")
        fs.putContextFile("/user/.pi/agent", "CLAUDE.md", "user claude")
        fs.putContextFile("/user/.pi/agent", "AGENTS.md", "\uFEFFuser agents")
        fs.putContextFile("/ws", "AGENTS.MD", "workspace upper md")
        fs.putContextFile("/ws", "CLAUDE.MD", "workspace claude")
        fs.putContextDirectory("/ws/packages", "AGENTS.override.md")
        fs.putContextDirectory("/ws/packages", "AGENTS.md")
        fs.putContextFile("/ws/packages", "CLAUDE.md", "packages fallback claude")
        fs.putContextFile("/ws/packages/core", "AGENTS.md", "core agents")
        fs.putContextFile("/ws/packages/core", "AGENTS.override.md", "core override")
        fs.putOutOfBoundsContextFile("/ws/packages/core", "AGENTS.override.md", "Out of bounds test")

        // Replace core/AGENTS.override.md cleanly for normal check after confirming out-of-bounds diagnostic.
        val loader = ResourceLoader(fs)
        val withEscape = loader.reload()
        assertFalse(withEscape.projectTrusted)
        assertTrue(withEscape.diagnostics.any { it.severity == DiagnosticSeverity.ERROR && it.message == "Out of bounds test" })
        // Since AGENTS.override.md was rejected as out-of-bounds, AGENTS.md in /ws/packages/core is selected.
        assertEquals(
            listOf(
                "/user/.pi/agent/AGENTS.md",
                "/ws/AGENTS.MD",
                "/ws/packages/CLAUDE.md",
                "/ws/packages/core/AGENTS.md",
            ),
            withEscape.contextFiles.map { it.path },
        )

        // Restore a valid override in /ws/packages/core and test full priority.
        fs.putContextFile("/ws/packages/core", "AGENTS.override.md", "core override")
        val snap = loader.reload()
        assertEquals(
            listOf(
                ContextFile(
                    path = "/user/.pi/agent/AGENTS.md",
                    content = "user agents",
                    scope = ContextFileScope.USER,
                    directory = "/user/.pi/agent",
                    fileName = "AGENTS.md",
                    relativePath = null,
                ),
                ContextFile(
                    path = "/ws/AGENTS.MD",
                    content = "workspace upper md",
                    scope = ContextFileScope.WORKSPACE,
                    directory = "/ws",
                    fileName = "AGENTS.MD",
                    relativePath = "AGENTS.MD",
                ),
                ContextFile(
                    path = "/ws/packages/CLAUDE.md",
                    content = "packages fallback claude",
                    scope = ContextFileScope.WORKSPACE,
                    directory = "/ws/packages",
                    fileName = "CLAUDE.md",
                    relativePath = "packages/CLAUDE.md",
                ),
                ContextFile(
                    path = "/ws/packages/core/AGENTS.override.md",
                    content = "core override",
                    scope = ContextFileScope.WORKSPACE,
                    directory = "/ws/packages/core",
                    fileName = "AGENTS.override.md",
                    relativePath = "packages/core/AGENTS.override.md",
                ),
            ),
            snap.contextFiles,
        )

        val rendered = assertNotNull(snap.renderContextInstructions())
        assertTrue(rendered.contains("""<project_instructions path="/user/.pi/agent/AGENTS.md">"""))
        assertTrue(rendered.contains("""<project_instructions path="/ws/packages/core/AGENTS.override.md">"""))
        assertTrue(rendered.indexOf("user agents") < rendered.indexOf("workspace upper md"))
        assertTrue(rendered.indexOf("workspace upper md") < rendered.indexOf("packages fallback claude"))
        assertTrue(rendered.indexOf("packages fallback claude") < rendered.indexOf("core override"))

        // noContextFiles disables context discovery.
        val disabledContext = loader.reload(
            ResourceLoaderOptions(explicitSettings = SettingsLayer(noContextFiles = true)),
        )
        assertTrue(disabledContext.contextFiles.isEmpty())
        assertNull(disabledContext.renderContextInstructions())
    }

    @Test
    fun pinsSnapshotForRunAndPublishesNewSnapshotAfterReload() = runTest {
        val fs = InMemoryResourceFileSystem(rawWorkspaceRoot = "/ws")
        fs.setUserSettingsJson("""{"defaultModel":"model-v1"}""")
        fs.putContextFile("/ws", "AGENTS.md", "v1 instructions")
        val loader = ResourceLoader(fs)

        assertFalse(loader.currentSnapshot().isLoaded)
        assertEquals(0L, loader.currentSnapshot().generation)

        val run1Snapshot = loader.snapshotForRun()
        assertTrue(run1Snapshot.isLoaded)
        assertEquals(1L, run1Snapshot.generation)
        assertEquals("model-v1", run1Snapshot.settings.defaultModel)
        assertEquals("v1 instructions", run1Snapshot.contextFiles.single().content)

        // Mutating underlying files or options does not mutate run1Snapshot or snapshotForRun() mid-run.
        fs.setUserSettingsJson("""{"defaultModel":"model-v2"}""")
        fs.putContextFile("/ws", "AGENTS.md", "v2 instructions")
        loader.updateOptions(ResourceLoaderOptions(explicitSettings = SettingsLayer(steeringMode = QueueDeliveryMode.ALL)))

        assertEquals(1L, loader.snapshotForRun().generation)
        assertEquals("model-v1", run1Snapshot.settings.defaultModel)
        assertEquals(QueueDeliveryMode.ONE_AT_A_TIME, run1Snapshot.settings.steeringMode)

        // Next submission reloads and sees the new snapshot.
        val run2Snapshot = loader.reload()
        assertEquals(2L, run2Snapshot.generation)
        assertEquals("model-v2", run2Snapshot.settings.defaultModel)
        assertEquals(QueueDeliveryMode.ALL, run2Snapshot.settings.steeringMode)
        assertEquals("v2 instructions", run2Snapshot.contextFiles.single().content)
        // run1Snapshot stays immutable.
        assertEquals("model-v1", run1Snapshot.settings.defaultModel)
    }

    @Test
    fun cancellationDuringReloadLeavesPreviousSnapshotAndOptionsIntact() = runTest {
        val fs = InMemoryResourceFileSystem(rawWorkspaceRoot = "/ws")
        fs.setUserSettingsJson("""{"defaultModel":"stable-model"}""")
        val loader = ResourceLoader(
            fileSystem = fs,
            initialOptions = ResourceLoaderOptions(
                explicitSettings = SettingsLayer(steeringMode = QueueDeliveryMode.ONE_AT_A_TIME),
            ),
        )
        val initial = loader.reload()
        assertEquals(1L, initial.generation)

        fs.setProjectSettingsJson("""{"defaultModel":"project-model"}""")
        val promptStarted = CompletableDeferred<Unit>()
        val job = async(start = CoroutineStart.UNDISPATCHED) {
            loader.reload(
                ResourceLoaderOptions(
                    explicitSettings = SettingsLayer(steeringMode = QueueDeliveryMode.ALL),
                    prompter = ProjectTrustPrompter { _, _ ->
                        promptStarted.complete(Unit)
                        awaitCancellation()
                    },
                ),
            )
        }
        promptStarted.await()
        job.cancel()
        val caught = runCatching { job.await() }.exceptionOrNull()
        assertTrue(caught is CancellationException)

        // Neither the published snapshot nor the persisted loader options were mutated by the cancelled reload.
        assertEquals(1L, loader.currentSnapshot().generation)
        assertEquals("stable-model", loader.currentSnapshot().settings.defaultModel)
        assertEquals(QueueDeliveryMode.ONE_AT_A_TIME, loader.currentSnapshot().settings.steeringMode)

        // Subsequent reload() without arguments uses the preserved original options, not the cancelled ones.
        val recovered = loader.reload()
        assertEquals(2L, recovered.generation)
        assertEquals(QueueDeliveryMode.ONE_AT_A_TIME, recovered.settings.steeringMode)
        assertFalse(recovered.projectTrusted)
    }
}
