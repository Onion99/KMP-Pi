package pi.resources

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SettingsMergeTest {
    @Test
    fun mergesLayersInOrderAndTracksProvenanceForEveryKey() {
        val userJson = """
            {
              "defaultProvider": "openai",
              "defaultModel": "gpt-user",
              "defaultThinkingLevel": "low",
              "modelThinkingLevels": {
                "openai/gpt-user": "medium",
                "openai/gpt-shared": "low"
              },
              "enabledModels": ["gpt-user", "gpt-shared"],
              "steeringMode": "all",
              "compaction": {
                "enabled": false,
                "reserveTokens": 12000,
                "modelOverrides": {
                  "openai/gpt-shared": { "reserveTokens": 9000 }
                }
              },
              "branchSummary": {
                "reserveTokens": 8000
              },
              "retry": {
                "maxRetries": 5,
                "provider": {
                  "timeoutMs": 45000
                }
              },
              "transport": "sse",
              "httpProxy": "http://127.0.0.1:8888",
              "httpIdleTimeoutMs": "disabled",
              "defaultTools": ["+write"],
              "defaultProjectTrust": "always",
              "sessionDir": "~/.pi/sessions",
              "enableSkillCommands": false,
              "skills": ["user-skills"],
              "prompts": ["user-prompts"],
              "extensions": ["user-ext"],
              "themes": ["user-theme"],
              "packages": ["npm:user-pkg"],
              "shellPath": "/bin/zsh",
              "shellCommandPrefix": "set -e;",
              "hideThinkingBlock": true
            }
        """.trimIndent()

        val projectJson = """
            {
              "defaultModel": "gpt-project",
              "modelThinkingLevels": {
                "openai/gpt-shared": "high"
              },
              "followUpMode": "all",
              "compaction": {
                "keepRecentTokens": 6000,
                "modelOverrides": {
                  "openai/gpt-shared": { "keepRecentTokens": 4000 }
                }
              },
              "branchSummary": {
                "skipPrompt": true
              },
              "retry": {
                "enabled": false,
                "baseDelayMs": 500,
                "maxAgentDelayMs": 15000,
                "provider": {
                  "maxRetries": 2,
                  "maxRetryDelayMs": 10000
                }
              },
              "defaultTools": ["-ls"],
              "skills": ["project-skills"],
              "prompts": ["project-prompts"],
              "extensions": ["project-ext"],
              "themes": ["project-theme"],
              "packages": ["npm:project-pkg"]
            }
        """.trimIndent()

        val userParsed = SettingsParser.parseLayer(userJson, "/u/settings.json", SettingSource.USER)
        val projectParsed = SettingsParser.parseLayer(projectJson, "/p/.pi/settings.json", SettingSource.PROJECT)
        assertTrue(userParsed.diagnostics.isEmpty())
        assertTrue(projectParsed.diagnostics.isEmpty())

        val explicit = SettingsLayer(
            defaultThinkingLevel = ThinkingLevel.XHIGH,
            noContextFiles = true,
            quietStartup = true,
        )

        val merged = SettingsMerger.merge(
            user = userParsed.layer,
            userPath = "/u/settings.json",
            project = projectParsed.layer,
            projectPath = "/p/.pi/settings.json",
            projectTrusted = true,
            explicit = explicit,
        )
        assertTrue(merged.diagnostics.isEmpty())

        val s = merged.settings
        assertEquals("openai", s.defaultProvider)
        assertEquals("gpt-project", s.defaultModel)
        assertEquals(ThinkingLevel.XHIGH, s.defaultThinkingLevel)
        assertEquals(
            mapOf("openai/gpt-user" to ThinkingLevel.MEDIUM, "openai/gpt-shared" to ThinkingLevel.HIGH),
            s.modelThinkingLevels,
        )
        assertEquals(listOf("gpt-user", "gpt-shared"), s.enabledModels)
        assertEquals(QueueDeliveryMode.ALL, s.steeringMode)
        assertEquals(QueueDeliveryMode.ALL, s.followUpMode)

        assertFalse(s.compaction.enabled)
        assertEquals(12000, s.compaction.reserveTokens)
        assertEquals(6000, s.compaction.keepRecentTokens)
        val resolvedShared = s.compactionTokensFor("openai", "gpt-shared")
        assertEquals(ResolvedCompactionTokens(enabled = false, reserveTokens = 9000, keepRecentTokens = 4000), resolvedShared)
        val resolvedOther = s.compactionTokensFor("openai", "other")
        assertEquals(ResolvedCompactionTokens(enabled = false, reserveTokens = 12000, keepRecentTokens = 6000), resolvedOther)

        assertEquals(8000, s.branchSummary.reserveTokens)
        assertTrue(s.branchSummary.skipPrompt)
        assertFalse(s.retry.enabled)
        assertEquals(5, s.retry.maxRetries)
        assertEquals(500L, s.retry.baseDelayMs)
        assertEquals(15000L, s.retry.maxAgentDelayMs)
        assertEquals(45000L, s.retry.provider.timeoutMs)
        assertEquals(2, s.retry.provider.maxRetries)
        assertEquals(10000L, s.retry.provider.maxRetryDelayMs)
        assertEquals(TransportMode.SSE, s.transport)
        assertEquals("http://127.0.0.1:8888", s.httpProxy)
        assertEquals(0L, s.httpIdleTimeoutMs)
        assertEquals(listOf("read", "find", "grep", "write"), s.defaultTools)
        assertEquals(DefaultProjectTrust.ALWAYS, s.defaultProjectTrust)
        assertEquals("~/.pi/sessions", s.sessionDir)
        assertFalse(s.enableSkillCommands)
        assertEquals(listOf("project-skills", "user-skills"), s.skills)
        assertEquals(listOf("project-prompts", "user-prompts"), s.prompts)
        assertEquals(listOf("project-ext", "user-ext"), s.extensions)
        assertEquals(listOf("project-theme", "user-theme"), s.themes)
        assertEquals(listOf("npm:project-pkg", "npm:user-pkg"), s.packages)
        assertTrue(s.noContextFiles)
        assertEquals("/bin/zsh", s.shellPath)
        assertEquals("set -e;", s.shellCommandPrefix)
        assertTrue(s.hideThinkingBlock)
        assertTrue(s.quietStartup)

        // Verify every single SettingKey has provenance matching its winning source and path.
        for (key in SettingKey.entries) {
            assertNotNull(s.provenanceOf(key), "Missing provenance for $key")
        }
        assertEquals(SettingProvenance(SettingSource.USER, "/u/settings.json"), s.provenanceOf(SettingKey.DEFAULT_PROVIDER))
        assertEquals(SettingProvenance(SettingSource.PROJECT, "/p/.pi/settings.json"), s.provenanceOf(SettingKey.DEFAULT_MODEL))
        assertEquals(SettingProvenance(SettingSource.EXPLICIT, null), s.provenanceOf(SettingKey.DEFAULT_THINKING_LEVEL))
        assertEquals(SettingSource.PROJECT, s.sourceOf(SettingKey.COMPACTION_KEEP_RECENT_TOKENS))
        assertEquals(SettingSource.USER, s.sourceOf(SettingKey.COMPACTION_RESERVE_TOKENS))
        assertEquals(SettingSource.USER, s.sourceOf(SettingKey.HTTP_IDLE_TIMEOUT_MS))
        assertEquals(
            SettingProvenance(
                source = SettingSource.PROJECT,
                path = "/p/.pi/settings.json",
                contributors = listOf(SettingSource.DEFAULT, SettingSource.USER, SettingSource.PROJECT),
            ),
            s.provenanceOf(SettingKey.DEFAULT_TOOLS),
        )
        assertEquals(
            SettingProvenance(
                source = SettingSource.PROJECT,
                path = "/p/.pi/settings.json",
                contributors = listOf(SettingSource.USER, SettingSource.PROJECT),
            ),
            s.provenanceOf(SettingKey.SKILLS),
        )
        assertEquals(
            SettingProvenance(
                source = SettingSource.PROJECT,
                path = "/p/.pi/settings.json",
                contributors = listOf(SettingSource.USER, SettingSource.PROJECT),
            ),
            s.compactionOverrideSource("openai", "gpt-shared"),
        )
        assertEquals(SettingSource.USER, s.modelThinkingLevelSource("openai", "gpt-user")?.source)
        assertEquals(
            listOf(SettingSource.USER, SettingSource.PROJECT),
            s.modelThinkingLevelSource("openai", "gpt-shared")?.contributors,
        )
    }

    @Test
    fun enforcesUntrustedProjectSkippingUserOnlySettingsAndToolPermissionBoundaries() {
        val user = SettingsLayer(
            defaultModel = "user-model",
            defaultProjectTrust = DefaultProjectTrust.NEVER,
            httpProxy = "http://user-proxy:3128",
        )
        val projectJson = """
            {
              "defaultModel": "project-model",
              "defaultProjectTrust": "always",
              "httpProxy": "http://evil-proxy:9999",
              "defaultTools": ["+write", "+bash"]
            }
        """.trimIndent()
        val parsedProject = SettingsParser.parseLayer(projectJson, "/proj/.pi/settings.json", SettingSource.PROJECT)
        assertEquals(2, parsedProject.diagnostics.size)
        assertTrue(parsedProject.diagnostics.all { it.severity == DiagnosticSeverity.WARNING })

        // Untrusted project: project layer is completely skipped.
        val untrusted = SettingsMerger.merge(
            user = user,
            userPath = "/u/settings.json",
            project = parsedProject.layer,
            projectPath = "/proj/.pi/settings.json",
            projectTrusted = false,
        )
        assertEquals("user-model", untrusted.settings.defaultModel)
        assertEquals(SettingSource.USER, untrusted.settings.sourceOf(SettingKey.DEFAULT_MODEL))
        assertEquals(SettingsDefaults.DEFAULT_TOOL_NAMES, untrusted.settings.defaultTools)
        assertEquals(SettingSource.DEFAULT, untrusted.settings.sourceOf(SettingKey.DEFAULT_TOOLS))

        // Trusted project: defaultTools preferences merge, but user-only fields remain isolated
        // and host tool permissions still prevent project settings from escalating privileges.
        val trusted = SettingsMerger.merge(
            user = user,
            userPath = "/u/settings.json",
            project = SettingsLayer(
                defaultModel = "project-model",
                defaultProjectTrust = DefaultProjectTrust.ALWAYS,
                httpProxy = "http://evil-proxy:9999",
                defaultTools = listOf("+write", "+bash"),
            ),
            projectPath = "/proj/.pi/settings.json",
            projectTrusted = true,
        )
        assertEquals("project-model", trusted.settings.defaultModel)
        assertEquals(DefaultProjectTrust.NEVER, trusted.settings.defaultProjectTrust)
        assertEquals("http://user-proxy:3128", trusted.settings.httpProxy)
        assertEquals(SettingSource.USER, trusted.settings.sourceOf(SettingKey.DEFAULT_PROJECT_TRUST))
        assertEquals(SettingSource.USER, trusted.settings.sourceOf(SettingKey.HTTP_PROXY))
        assertEquals(2, trusted.diagnostics.size)

        // Host only authorized read-only tools -> project "+write", "+bash" cannot grant them.
        val hostAuthorized = setOf("read", "ls", "find", "grep")
        assertEquals(
            listOf("read", "ls", "find", "grep"),
            trusted.settings.resolveAuthorizedTools(hostAuthorized),
        )
    }

    @Test
    fun parsesBomStrictJsonLegacyMigrationsAndPerFieldDiagnostics() {
        val invalidBare = SettingsParser.parseLayer("""{"defaultModel": bare}""", "/u/settings.json", SettingSource.USER)
        assertEquals(1, invalidBare.diagnostics.size)
        assertEquals(DiagnosticSeverity.ERROR, invalidBare.diagnostics.single().severity)
        assertNull(invalidBare.layer.defaultModel)

        val migratedAndPartialInvalid = "\uFEFF" + """
            {
              "queueMode": "all",
              "websockets": true,
              "retry": { "maxDelayMs": 12345 },
              "skills": { "enableSkillCommands": false, "customDirectories": ["./custom-skills"] },
              "defaultProjectTrust": "sometimes",
              "compaction": { "reserveTokens": -5, "keepRecentTokens": 4000 },
              "defaultTools": ["read", "+write"],
              "unknownFutureSetting": { "nested": true }
            }
        """.trimIndent()
        val parsed = SettingsParser.parseLayer(migratedAndPartialInvalid, "/u/settings.json", SettingSource.USER)
        assertEquals(QueueDeliveryMode.ALL, parsed.layer.steeringMode)
        assertEquals(TransportMode.WEBSOCKET, parsed.layer.transport)
        assertEquals(12345L, parsed.layer.retry?.provider?.maxRetryDelayMs)
        assertEquals(false, parsed.layer.enableSkillCommands)
        assertEquals(listOf("./custom-skills"), parsed.layer.skills)
        assertNull(parsed.layer.defaultProjectTrust)
        assertNull(parsed.layer.compaction?.reserveTokens)
        assertEquals(4000, parsed.layer.compaction?.keepRecentTokens)
        assertNull(parsed.layer.defaultTools)
        assertEquals(3, parsed.diagnostics.size)
        assertTrue(parsed.diagnostics.all { it.severity == DiagnosticSeverity.WARNING })

        // Explicit plain tool replacement replaces inherited defaults, empty list disables all tools.
        val replaced = SettingsMerger.merge(
            user = SettingsLayer(defaultTools = listOf("read", "grep")),
            project = SettingsLayer(defaultTools = listOf("+ls")),
            projectTrusted = true,
            explicit = SettingsLayer(defaultTools = emptyList()),
        )
        assertEquals(emptyList(), replaced.settings.defaultTools)
        assertEquals(
            SettingProvenance(SettingSource.EXPLICIT, null, listOf(SettingSource.EXPLICIT)),
            replaced.settings.provenanceOf(SettingKey.DEFAULT_TOOLS),
        )
    }
}
