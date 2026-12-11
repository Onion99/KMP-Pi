package pi.resources

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class JvmResourceLoaderTest {
    @Test
    fun enforcesWorkspaceBoundaryAndDiscoversMultiLevelContextWithPriority() = runBlocking {
        withTempDir("pi-res-context") { root ->
            val userHome = Files.createDirectories(root.resolve("home"))
            val agentDir = Files.createDirectories(userHome.resolve(".pi/agent"))
            val outerParent = Files.createDirectories(root.resolve("outer"))
            val workspace = Files.createDirectories(outerParent.resolve("workspace"))
            val serviceDir = Files.createDirectories(workspace.resolve("services"))
            val cwd = Files.createDirectories(serviceDir.resolve("auth"))

            // Context file outside workspaceRoot must NOT be loaded.
            Files.writeString(outerParent.resolve("AGENTS.md"), "outer secret instructions")
            Files.writeString(agentDir.resolve("AGENTS.md"), "\uFEFFuser global instructions")
            Files.writeString(workspace.resolve("AGENTS.MD"), "workspace root instructions")
            Files.createDirectories(serviceDir.resolve("AGENTS.override.md"))
            Files.createDirectories(serviceDir.resolve("AGENTS.md"))
            Files.writeString(serviceDir.resolve("CLAUDE.md"), "service claude instructions")
            Files.writeString(cwd.resolve("AGENTS.md"), "auth regular")
            Files.writeString(cwd.resolve("AGENTS.override.md"), "auth override")

            val loader = JvmResourceLoader.create(
                workspaceRoot = workspace,
                cwd = cwd,
                agentDir = agentDir,
                userHome = userHome,
            )
            val snap = loader.reload()

            assertTrue(snap.projectTrusted)
            assertEquals(
                listOf(
                    "user global instructions",
                    "workspace root instructions",
                    "service claude instructions",
                    "auth override",
                ),
                snap.contextFiles.map { it.content },
            )
            assertEquals(
                listOf(ContextFileScope.USER, ContextFileScope.WORKSPACE, ContextFileScope.WORKSPACE, ContextFileScope.WORKSPACE),
                snap.contextFiles.map { it.scope },
            )
            assertEquals(
                listOf(null, "AGENTS.MD", "services/CLAUDE.md", "services/auth/AGENTS.override.md"),
                snap.contextFiles.map { it.relativePath },
            )
            assertTrue(snap.contextFiles.none { it.content.contains("outer secret") })
        }
    }

    @Test
    fun rejectsEscapingCwdAndOutOfBoundsSymlinksOrJunctions() = runBlocking {
        withTempDir("pi-res-escape") { root ->
            val userHome = Files.createDirectories(root.resolve("home"))
            val agentDir = Files.createDirectories(userHome.resolve(".pi/agent"))
            val outside = Files.createDirectories(root.resolve("outside"))
            Files.writeString(outside.resolve("AGENTS.md"), "escaped context")
            val outsidePi = Files.createDirectories(outside.resolve(".pi"))
            Files.writeString(outsidePi.resolve("settings.json"), """{"defaultModel":"escaped-model"}""")

            val workspace = Files.createDirectories(root.resolve("workspace"))

            // Direct outside cwd fails immediately.
            assertFailsWith<ResourceAccessException> {
                JvmResourceLoader.create(workspaceRoot = workspace, cwd = outside, agentDir = agentDir, userHome = userHome)
            }

            if (isWindowsOs()) {
                // Escaping directory junction used as cwd fails immediately.
                val cwdJunction = workspace.resolve("escape-cwd")
                createWindowsJunction(cwdJunction, outside)
                assertFailsWith<ResourceAccessException> {
                    JvmResourceLoader.create(workspaceRoot = workspace, cwd = cwdJunction, agentDir = agentDir, userHome = userHome)
                }

                // Escaping junction inside workspace for .pi/settings.json is blocked with ERROR diagnostic.
                val piJunction = workspace.resolve(".pi")
                createWindowsJunction(piJunction, outsidePi)
                val loader = JvmResourceLoader.create(
                    workspaceRoot = workspace,
                    cwd = workspace,
                    agentDir = agentDir,
                    userHome = userHome,
                    trustOverride = true,
                )
                val snap = loader.reload()
                assertEquals(null, snap.settings.defaultModel)
                assertTrue(snap.diagnostics.any { it.severity == DiagnosticSeverity.ERROR && it.message.contains("escapes") })

                // Escaping junction inside subdir containing AGENTS.md does not leak content.
                val sub = Files.createDirectories(workspace.resolve("sub"))
                val escapedSub = sub.resolve("linked")
                createWindowsJunction(escapedSub, outside)
                assertFailsWith<ResourceAccessException> {
                    JvmResourceLoader.create(workspaceRoot = workspace, cwd = escapedSub, agentDir = agentDir, userHome = userHome)
                }
            }

            // On systems allowing file symlinks, verify escaping AGENTS.md symlink is rejected.
            val symTarget = outside.resolve("AGENTS.md")
            val symLink = workspace.resolve("AGENTS.md")
            if (tryCreateSymbolicLink(symLink, symTarget)) {
                val symLoader = JvmResourceLoader.create(
                    workspaceRoot = workspace,
                    cwd = workspace,
                    agentDir = agentDir,
                    userHome = userHome,
                    trustOverride = false,
                )
                val snap = symLoader.reload()
                assertTrue(snap.contextFiles.isEmpty())
                assertTrue(snap.diagnostics.any { it.severity == DiagnosticSeverity.ERROR && it.message.contains("escapes") })
            }
        }
    }

    @Test
    fun reportsInvalidUtf8ContextFilesAndHandlesTrustLifecycleWithRealSettingsFiles() = runBlocking {
        withTempDir("pi-res-e2e") { root ->
            val userHome = Files.createDirectories(root.resolve("home"))
            val agentDir = Files.createDirectories(userHome.resolve(".pi/agent"))
            val workspace = Files.createDirectories(root.resolve("workspace"))
            val projectPi = Files.createDirectories(workspace.resolve(".pi"))

            // Do not create user settings yet -> verify absent files don't fail or dirty disk.
            Files.writeString(
                projectPi.resolve("settings.json"),
                """{"defaultModel":"proj-model","defaultProjectTrust":"always","compaction":{"reserveTokens":9000}}""",
            )
            // Invalid UTF-8 in AGENTS.override.md should emit warning diagnostic and fall back to valid AGENTS.md.
            Files.write(workspace.resolve("AGENTS.override.md"), byteArrayOf(0xff.toByte(), 0xfe.toByte(), 0x41))
            Files.writeString(workspace.resolve("AGENTS.md"), "valid fallback context")

            val loader = JvmResourceLoader.create(
                workspaceRoot = workspace,
                cwd = workspace,
                agentDir = agentDir,
                userHome = userHome,
            )

            // Non-interactive undecided -> untrusted, project settings skipped, no trust.json created yet.
            val untrusted = loader.reload()
            assertFalse(untrusted.projectTrusted)
            assertEquals(ProjectTrustReason.NON_INTERACTIVE_UNDECIDED, untrusted.trustStatus.reason)
            assertEquals(null, untrusted.settings.defaultModel)
            assertEquals(SettingsDefaults.COMPACTION_RESERVE_TOKENS, untrusted.settings.compaction.reserveTokens)
            assertFalse(Files.exists(agentDir.resolve("trust.json")))
            assertEquals(listOf("valid fallback context"), untrusted.contextFiles.map { it.content })
            assertTrue(untrusted.diagnostics.any { it.severity == DiagnosticSeverity.WARNING && it.path?.endsWith("AGENTS.override.md") == true })

            // Write user settings and grant trust via interactive prompt -> persisted to trust.json.
            Files.createDirectories(agentDir)
            Files.writeString(agentDir.resolve("settings.json"), """{"defaultProvider":"openai","defaultModel":"user-model"}""")

            val trusted = loader.reload(
                ResourceLoaderOptions(
                    explicitSettings = SettingsLayer(quietStartup = true),
                    prompter = ProjectTrustPrompter { _, options ->
                        val trustOption = options.first { it.label == "Trust" }
                        TrustPromptResolution.Selected(trustOption.trusted, trustOption.updates)
                    },
                ),
            )
            assertTrue(trusted.projectTrusted)
            assertTrue(Files.exists(agentDir.resolve("trust.json")))
            assertEquals("openai", trusted.settings.defaultProvider)
            assertEquals("proj-model", trusted.settings.defaultModel)
            assertEquals(9000, trusted.settings.compaction.reserveTokens)
            assertEquals(DefaultProjectTrust.ASK, trusted.settings.defaultProjectTrust)
            assertTrue(trusted.settings.quietStartup)
            assertEquals(SettingSource.USER, trusted.settings.sourceOf(SettingKey.DEFAULT_PROVIDER))
            assertEquals(SettingSource.PROJECT, trusted.settings.sourceOf(SettingKey.DEFAULT_MODEL))
            assertEquals(SettingSource.EXPLICIT, trusted.settings.sourceOf(SettingKey.QUIET_STARTUP))
            assertTrue(trusted.diagnostics.any { it.message.contains("defaultProjectTrust") })

            // Fresh loader in new process reads persisted trust.json without prompting.
            val secondLoader = JvmResourceLoader.create(
                workspaceRoot = workspace,
                cwd = workspace,
                agentDir = agentDir,
                userHome = userHome,
            )
            val resumed = secondLoader.reload()
            assertTrue(resumed.projectTrusted)
            assertEquals(ProjectTrustReason.SAVED_DECISION, resumed.trustStatus.reason)
            assertEquals("proj-model", resumed.settings.defaultModel)
        }
    }

    @Test
    fun shadowsMainRepoContextFileInsideNestedGitWorktreeAndResolvesAgentDirEnv() = runBlocking {
        withTempDir("pi-res-worktree") { root ->
            val userHome = Files.createDirectories(root.resolve("home"))
            val envAgentDir = JvmResourceLoader.defaultAgentDir(
                env = mapOf("PI_CODING_AGENT_DIR" to "~/custom-agent"),
                userHome = userHome,
            )
            assertEquals(userHome.resolve("custom-agent"), envAgentDir)

            val repo = Files.createDirectories(root.resolve("repo"))
            val mainGit = Files.createDirectories(repo.resolve(".git"))
            Files.writeString(mainGit.resolve("HEAD"), "ref: refs/heads/main\n")
            val wtGitDir = Files.createDirectories(mainGit.resolve("worktrees/feat"))
            Files.writeString(wtGitDir.resolve("HEAD"), "ref: refs/heads/feat\n")
            Files.writeString(wtGitDir.resolve("commondir"), "../..\n")

            val worktree = Files.createDirectories(repo.resolve(".worktrees/feat"))
            Files.writeString(worktree.resolve(".git"), "gitdir: ${wtGitDir.toRealPath()}\n")
            val wtSub = Files.createDirectories(worktree.resolve("sub"))

            Files.writeString(repo.resolve("AGENTS.md"), "main repo instructions")
            Files.writeString(worktree.resolve("AGENTS.md"), "worktree instructions")
            Files.writeString(wtSub.resolve("AGENTS.md"), "sub instructions")

            val loader = JvmResourceLoader.create(
                workspaceRoot = repo,
                cwd = wtSub,
                agentDir = envAgentDir,
                userHome = userHome,
            )
            val snap = loader.reload()
            assertEquals(
                listOf("worktree instructions", "sub instructions"),
                snap.contextFiles.map { it.content },
            )
        }
    }

    @Test
    fun loadsSkillsAgentsSkillsPromptsAndSystemPromptsRespectingTrustIgnoreAndDeduplication() = runBlocking {
        withTempDir("pi-res-skills-e2e") { root ->
            val userHome = Files.createDirectories(root.resolve("home"))
            val agentDir = Files.createDirectories(userHome.resolve(".pi/agent"))
            val workspace = Files.createDirectories(root.resolve("workspace"))
            val repo = Files.createDirectories(workspace.resolve("repo"))
            Files.createDirectories(repo.resolve(".git"))
            val cwd = Files.createDirectories(repo.resolve("packages/app"))

            // User ~/.agents/skills + linked ~/.pi/agent/skills (via Windows junction or symlink) dedupes cleanly.
            val userAgentsSkill = Files.createDirectories(userHome.resolve(".agents/skills/user-agents-skill"))
            Files.writeString(
                userAgentsSkill.resolve("SKILL.md"),
                "---\nname: user-agents-skill\ndescription: User agents skill\n---\nUser agents body",
            )
            val agentSkillsDir = agentDir.resolve("skills")
            if (isWindowsOs()) {
                createWindowsJunction(agentSkillsDir, userHome.resolve(".agents/skills"))
            } else {
                Files.createDirectories(agentDir)
                tryCreateSymbolicLink(agentSkillsDir, userHome.resolve(".agents/skills"))
            }

            // User prompts & SYSTEM.md & APPEND_SYSTEM.md
            val userPrompts = Files.createDirectories(agentDir.resolve("prompts"))
            Files.writeString(userPrompts.resolve("deploy.md"), "---\ndescription: User deploy\n---\nUser deploy \$1")
            Files.writeString(agentDir.resolve("SYSTEM.md"), "\uFEFFUser system prompt")
            Files.writeString(agentDir.resolve("APPEND_SYSTEM.md"), "User append prompt")

            // Project skills, .agents/skills, prompts, SYSTEM.md, APPEND_SYSTEM.md, plus parent .gitignore
            Files.writeString(cwd.resolve(".gitignore"), ".pi\n")
            val projectPi = Files.createDirectories(cwd.resolve(".pi"))
            val projectSkill = Files.createDirectories(projectPi.resolve("skills/proj-skill"))
            Files.writeString(
                projectSkill.resolve("SKILL.md"),
                "---\nname: proj-skill\ndescription: Project skill <tag> & \"q\"\n---\nProject skill body",
            )
            val ignoredProjSkill = Files.createDirectories(projectPi.resolve("skills/venv/ignored"))
            Files.writeString(projectPi.resolve("skills/.gitignore"), "venv\n")
            Files.writeString(
                ignoredProjSkill.resolve("SKILL.md"),
                "---\nname: ignored\ndescription: Should be ignored\n---\n",
            )

            // Ancestor .agents/skills above repo root must be skipped, inside repo root loaded when trusted.
            val aboveRepoAgents = Files.createDirectories(workspace.resolve(".agents/skills/above-repo"))
            Files.writeString(aboveRepoAgents.resolve("SKILL.md"), "---\nname: above-repo\ndescription: Above\n---\n")
            val repoAgents = Files.createDirectories(repo.resolve(".agents/skills/repo-agent"))
            Files.writeString(repoAgents.resolve("SKILL.md"), "---\nname: repo-agent\ndescription: Repo agent\n---\n")

            val projectPrompts = Files.createDirectories(projectPi.resolve("prompts"))
            Files.writeString(
                projectPrompts.resolve("deploy.md"),
                "---\ndescription: Project deploy\nargument-hint: \"<env>\"\n---\nDeploy to \$1",
            )
            Files.writeString(projectPi.resolve("SYSTEM.md"), "Project system prompt")
            Files.writeString(projectPi.resolve("APPEND_SYSTEM.md"), "Project append prompt")

            val loader = JvmResourceLoader.create(
                workspaceRoot = workspace,
                cwd = cwd,
                agentDir = agentDir,
                userHome = userHome,
            )

            // 1. Untrusted: project .pi/* and .agents/skills skipped; user ~/.agents/skills + ~/.pi/agent/* loaded.
            val untrusted = loader.reload()
            assertFalse(untrusted.projectTrusted)
            assertEquals(listOf("user-agents-skill"), untrusted.skills.map { it.name })
            assertEquals("User deploy", untrusted.prompts.single().description)
            assertEquals("User system prompt", untrusted.systemPrompt)
            assertEquals(listOf("User append prompt"), untrusted.appendSystemPrompt)
            assertFalse(untrusted.diagnostics.any { it.kind == DiagnosticKind.COLLISION })

            // 2. Trusted: parent .gitignore does not block .pi/skills, local .gitignore blocks venv, repo .agents/skills loads, above-repo skipped.
            val trusted = loader.reload(ResourceLoaderOptions(trustOverride = true))
            assertTrue(trusted.projectTrusted)
            assertEquals(setOf("proj-skill", "repo-agent", "user-agents-skill"), trusted.skills.map { it.name }.toSet())
            assertTrue(trusted.skills.none { it.name == "ignored" || it.name == "above-repo" })

            val deployPrompt = trusted.prompts.first { it.name == "deploy" }
            assertEquals("Project deploy", deployPrompt.description)
            assertEquals("<env>", deployPrompt.argumentHint)
            assertTrue(trusted.diagnostics.any { it.kind == DiagnosticKind.COLLISION && it.collision?.resourceType == CollidingResourceType.PROMPT })

            assertEquals("Project system prompt", trusted.systemPrompt)
            assertEquals(projectPi.resolve("SYSTEM.md").toRealPath().toString(), trusted.systemPromptSource)
            assertEquals(listOf("Project append prompt"), trusted.appendSystemPrompt)
            assertEquals(listOf(projectPi.resolve("APPEND_SYSTEM.md").toRealPath().toString()), trusted.appendSystemPromptSources)

            val xml = trusted.formatSkillsForPrompt()
            assertTrue(xml.contains("<description>Project skill &lt;tag&gt; &amp; &quot;q&quot;</description>"))

            val skillExpanded = loader.expandUserInput("/skill:proj-skill arg1", trusted)
            assertTrue(skillExpanded.expanded)
            assertTrue(skillExpanded.text.contains("Project skill body"))
            assertTrue(skillExpanded.text.endsWith("\n\narg1"))

            val promptExpanded = loader.expandUserInput("/deploy prod", trusted)
            assertTrue(promptExpanded.expanded)
            assertEquals("Deploy to prod", promptExpanded.text)
        }
    }

    @Test
    fun blocksEscapingProjectSkillsPromptsSystemFilesAndHandlesInvalidUtf8() = runBlocking {
        withTempDir("pi-res-sec-resources") { root ->
            val userHome = Files.createDirectories(root.resolve("home"))
            val agentDir = Files.createDirectories(userHome.resolve(".pi/agent"))
            val outside = Files.createDirectories(root.resolve("outside"))
            val outsideSkill = Files.createDirectories(outside.resolve("secret-skill"))
            Files.writeString(
                outsideSkill.resolve("SKILL.md"),
                "---\nname: secret-skill\ndescription: Secret\n---\nSecret",
            )
            Files.writeString(outside.resolve("SYSTEM.md"), "Secret system")
            Files.writeString(outside.resolve("secret-prompt.md"), "Secret prompt")

            val workspace = Files.createDirectories(root.resolve("workspace"))
            val projectPi = Files.createDirectories(workspace.resolve(".pi"))
            // Project settings trying to escape via relative ../outside
            Files.writeString(
                projectPi.resolve("settings.json"),
                """{"skills":["../../outside/secret-skill"],"prompts":["../../outside/secret-prompt.md"]}""",
            )
            val skillsDir = Files.createDirectories(projectPi.resolve("skills"))
            val promptsDir = Files.createDirectories(projectPi.resolve("prompts"))
            // Invalid UTF-8 SKILL.md and prompt file
            val badUtf8Skill = Files.createDirectories(skillsDir.resolve("bad-utf8"))
            Files.write(badUtf8Skill.resolve("SKILL.md"), byteArrayOf(0xff.toByte(), 0xfe.toByte(), 0x41))
            Files.write(promptsDir.resolve("bad-utf8.md"), byteArrayOf(0xff.toByte(), 0xfe.toByte()))
            Files.writeString(promptsDir.resolve("good.md"), "Good prompt.")
            val safeSkill = Files.createDirectories(skillsDir.resolve("safe"))
            Files.writeString(safeSkill.resolve("SKILL.md"), "---\nname: safe\ndescription: Safe\n---\nSafe content")

            if (isWindowsOs()) {
                createWindowsJunction(skillsDir.resolve("escaped-junction"), outsideSkill)
            } else {
                tryCreateSymbolicLink(skillsDir.resolve("escaped-link"), outsideSkill)
            }

            // Explicit file-backed systemPrompt via PromptInput.PathOrText
            val customSysPath = root.resolve("custom-system.md")
            Files.writeString(customSysPath, "Custom file system prompt")

            val loader = JvmResourceLoader.create(
                workspaceRoot = workspace,
                cwd = workspace,
                agentDir = agentDir,
                userHome = userHome,
                trustOverride = true,
                systemPrompt = PromptInput.PathOrText(customSysPath.toString()),
            )
            val snap = loader.reload()

            assertEquals(listOf("safe"), snap.skills.map { it.name })
            assertEquals(listOf("good"), snap.prompts.map { it.name })
            assertEquals("Custom file system prompt", snap.systemPrompt)
            assertEquals(customSysPath.toAbsolutePath().normalize().toString(), snap.systemPromptSource)
            assertTrue(snap.diagnostics.count { it.severity == DiagnosticSeverity.ERROR && it.message.contains("escapes") } >= 3)
            assertTrue(snap.diagnostics.any { it.path?.endsWith("bad-utf8\\SKILL.md") == true || it.path?.endsWith("bad-utf8/SKILL.md") == true })
            assertTrue(snap.diagnostics.any { it.path?.endsWith("bad-utf8.md") == true })

            // Missing explicit skill/prompt path reports ERROR while existing explicit works.
            val customSkillPath = root.resolve("extra-skill")
            Files.createDirectories(customSkillPath)
            Files.writeString(customSkillPath.resolve("SKILL.md"), "---\nname: extra-explicit\ndescription: Extra\n---\nExtra")
            val explicitSnap = loader.reload(
                ResourceLoaderOptions(
                    trustOverride = true,
                    noSkills = true,
                    additionalSkillPaths = listOf(customSkillPath.toString(), root.resolve("missing-skill").toString()),
                ),
            )
            assertEquals(listOf("extra-explicit"), explicitSnap.skills.map { it.name })
            assertNotNull(explicitSnap.diagnostics.firstOrNull { it.severity == DiagnosticSeverity.ERROR && it.message.contains("does not exist") })
            assertNull(explicitSnap.systemPrompt)
        }
    }

    private fun createWindowsJunction(link: Path, target: Path) {
        val process = ProcessBuilder("cmd", "/c", "mklink", "/J", link.toString(), target.toString())
            .redirectErrorStream(true)
            .start()
        val exit = process.waitFor()
        check(exit == 0) { "mklink /J failed: ${process.inputStream.bufferedReader().readText()}" }
    }

    private fun tryCreateSymbolicLink(link: Path, target: Path): Boolean =
        try {
            Files.createSymbolicLink(link, target)
            true
        } catch (_: Exception) {
            false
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
