package pi.resources

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class SkillsAndResourcesCommonTest {
    @Test
    fun validatesSkillsDiscoveryRulesDiagnosticsAndFormatting() = runTest {
        val fs = InMemoryResourceFileSystem(
            rawWorkspaceRoot = "/ws",
            rawCwd = "/ws/app",
            rawAgentDir = "/user/.pi/agent",
            rawUserHome = "/user",
        )
        val userSkills = "/user/.pi/agent/skills"
        // Valid skill relying on parent directory name
        fs.putFile("$userSkills/dir-named/SKILL.md", "---\ndescription: Uses parent dir name\n---\nBody")
        // Root standalone skill with description vs without description
        fs.putFile("$userSkills/standalone.md", "---\nname: standalone\ndescription: Standalone root skill\n---\nHi")
        fs.putFile("$userSkills/README.md", "# Plain readme without frontmatter")
        // Root SKILL.md wins over nested child SKILL.md
        fs.putFile("$userSkills/root-wins/SKILL.md", "---\nname: root-wins\ndescription: Root wins\n---\nRoot")
        fs.putFile("$userSkills/root-wins/child/SKILL.md", "---\nname: child-lost\ndescription: Ignored child\n---\nChild")
        // Extra markdown files inside subdirectory are ignored
        fs.putFile("$userSkills/pack/helper/SKILL.md", "---\nname: helper\ndescription: Helper\n---\nMain")
        fs.putFile("$userSkills/pack/helper/EXTRA.md", "No frontmatter here")
        // Reference inside nested dir without SKILL.md is ignored in PI mode
        fs.putFile("$userSkills/nested-notes/note.md", "---\nname: ignored-note\ndescription: Not at root\n---\nNote")
        // Warnings on invalid name still load; missing description / invalid YAML on SKILL.md skips
        fs.putFile("$userSkills/bad--name/SKILL.md", "---\ndescription: Bad name warning\n---\nBody")
        fs.putFile("$userSkills/no-desc/SKILL.md", "---\nname: no-desc\n---\nBody")
        fs.putFile("$userSkills/bad-yaml/SKILL.md", "---\nname: bad-yaml\ndescription: [unclosed\n---\nBody")
        // Hidden from model prompt via disable-model-invocation
        fs.putFile(
            "$userSkills/manual-only/SKILL.md",
            "---\nname: manual-only\ndescription: Only via command\ndisable-model-invocation: true\n---\nManual steps",
        )
        // Ignored via .gitignore inside skills root
        fs.putFile("$userSkills/.gitignore", "venv/\n*.draft.md\n")
        fs.putFile("$userSkills/venv/ignored-skill/SKILL.md", "---\nname: ignored-skill\ndescription: Skip\n---\n")
        fs.putFile("$userSkills/temp.draft.md", "---\nname: temp-draft\ndescription: Skip\n---\n")

        val loader = ResourceLoader(fs)
        val snap = loader.reload()

        val names = snap.skills.map { it.name }.toSet()
        assertEquals(setOf("dir-named", "standalone", "root-wins", "helper", "bad--name", "manual-only"), names)
        assertFalse(names.contains("child-lost"))
        assertFalse(names.contains("ignored-note"))
        assertFalse(names.contains("no-desc"))
        assertFalse(names.contains("bad-yaml"))
        assertFalse(names.contains("ignored-skill"))
        assertFalse(names.contains("temp-draft"))

        assertTrue(snap.diagnostics.any { it.message.contains("consecutive hyphens") && it.path!!.endsWith("bad--name/SKILL.md") })
        assertTrue(snap.diagnostics.any { it.message.contains("description is required") && it.path!!.endsWith("no-desc/SKILL.md") })
        assertTrue(snap.diagnostics.any { it.message.contains("at line 2") && it.path!!.endsWith("bad-yaml/SKILL.md") })
        assertTrue(snap.diagnostics.none { it.path?.endsWith("README.md") == true })
        assertTrue(snap.diagnostics.none { it.path?.endsWith("EXTRA.md") == true })

        val xml = snap.formatSkillsForPrompt()
        assertTrue(xml.contains("<name>dir-named</name>"))
        assertFalse(xml.contains("<name>manual-only</name>"))
        assertTrue(xml.contains("Use the read tool to load a skill's file"))
        assertTrue(snap.formatSkillsForSystemPrompt(selectedTools = listOf("bash")).contains("Use bash to load"))
        assertTrue(
            snap.formatSkillsForSystemPrompt(selectedTools = listOf("read", "run"), hiddenTools = listOf("read"))
                .contains("Load a skill's file when the task matches its description."),
        )
        assertEquals("", snap.formatSkillsForSystemPrompt(selectedTools = listOf("write")))

        // Explicit /skill:name expansion loads full content even for disable-model-invocation skills.
        val expanded = loader.expandUserInput("/skill:manual-only check status", snap)
        assertTrue(expanded.expanded)
        assertEquals("manual-only", expanded.matchedSkill?.name)
        assertEquals(
            "<skill name=\"manual-only\" location=\"$userSkills/manual-only/SKILL.md\">\n" +
                "References are relative to $userSkills/manual-only.\n\n" +
                "Manual steps\n</skill>\n\ncheck status",
            expanded.text,
        )
    }

    @Test
    fun enforcesAgentsSkillsModesGitStopTrustGatingAndCollisions() = runTest {
        val fs = InMemoryResourceFileSystem(
            rawWorkspaceRoot = "/ws",
            rawCwd = "/ws/repo/sub",
            rawAgentDir = "/user/.pi/agent",
            rawUserHome = "/user",
        )
        fs.gitRepoRoot = "/ws/repo"

        // Above gitRepoRoot should NOT be loaded for ancestor .agents/skills.
        fs.putFile("/ws/.agents/skills/above-git/SKILL.md", "---\nname: above-git\ndescription: Above\n---\nAbove")
        // Root markdown in .agents/skills is ignored, nested markdown is loaded.
        fs.putFile("/ws/repo/.agents/skills/root-ignored.md", "---\nname: root-ignored\ndescription: Ignored\n---\n")
        fs.putFile("/ws/repo/.agents/skills/vendor/nested.md", "---\nname: nested-agent\ndescription: Nested\n---\nNested")
        fs.putFile("/ws/repo/sub/.agents/skills/shared/SKILL.md", "---\nname: shared\ndescription: Sub agents wins\n---\nSub")
        fs.putFile("/ws/repo/.agents/skills/shared/SKILL.md", "---\nname: shared\ndescription: Repo agents loses\n---\nRepo")

        // User ~/.agents/skills + symlinked ~/.pi/agent/skills dedupes silently without collision.
        fs.putFile("/user/.agents/skills/user-skill/SKILL.md", "---\nname: user-skill\ndescription: User skill\n---\nUser")
        fs.putSymlink("/user/.pi/agent/skills", "/user/.agents/skills")
        // User also defines 'shared' -> collides with trusted project 'shared'
        fs.putFile("/user/.agents/skills/shared/SKILL.md", "---\nname: shared\ndescription: User shared loses\n---\nUser")

        // Untrusted project: .agents/skills and .pi/SYSTEM.md are skipped, ~/.agents/skills still loads!
        fs.putFile("/ws/repo/sub/.pi/SYSTEM.md", "Project system prompt")
        fs.putFile("/user/.pi/agent/SYSTEM.md", "User system prompt")
        fs.putFile("/ws/repo/sub/.pi/APPEND_SYSTEM.md", "Project append")
        fs.putFile("/user/.pi/agent/APPEND_SYSTEM.md", "User append")

        val loader = ResourceLoader(fs)
        val untrusted = loader.reload()
        assertFalse(untrusted.projectTrusted)
        assertEquals(listOf("shared", "user-skill"), untrusted.skills.map { it.name })
        assertEquals("User shared loses", untrusted.skills.first { it.name == "shared" }.description)
        assertEquals("User system prompt", untrusted.systemPrompt)
        assertEquals("/user/.pi/agent/SYSTEM.md", untrusted.systemPromptSource)
        assertEquals(listOf("User append"), untrusted.appendSystemPrompt)
        // Symlinked user-skill must NOT produce a collision diagnostic.
        assertFalse(untrusted.diagnostics.any { it.kind == DiagnosticKind.COLLISION && it.collision?.name == "user-skill" })

        // Trusted project: project resources load, closer .agents/skills wins collisions, above-git stays excluded.
        val trusted = loader.reload(ResourceLoaderOptions(trustOverride = true))
        assertTrue(trusted.projectTrusted)
        assertEquals("Project system prompt", trusted.systemPrompt)
        assertEquals("/ws/repo/sub/.pi/SYSTEM.md", trusted.systemPromptSource)
        assertEquals(listOf("Project append"), trusted.appendSystemPrompt)
        assertEquals(listOf("/ws/repo/sub/.pi/APPEND_SYSTEM.md"), trusted.appendSystemPromptSources)

        assertTrue(trusted.skills.none { it.name == "above-git" })
        assertTrue(trusted.skills.none { it.name == "root-ignored" })
        assertTrue(trusted.skills.any { it.name == "nested-agent" })
        val winningShared = trusted.skills.first { it.name == "shared" }
        assertEquals("Sub agents wins", winningShared.description)
        assertEquals(ResourceScope.PROJECT, winningShared.sourceInfo.scope)

        val sharedCollisions = trusted.diagnostics.filter {
            it.kind == DiagnosticKind.COLLISION && it.collision?.name == "shared"
        }
        assertEquals(2, sharedCollisions.size)
        assertTrue(sharedCollisions.all { it.collision?.winnerPath == "/ws/repo/sub/.agents/skills/shared/SKILL.md" })
    }

    @Test
    fun loadsPromptTemplatesWithOverridesCollisionsAndNoFlags() = runTest {
        val fs = InMemoryResourceFileSystem(
            rawWorkspaceRoot = "/ws",
            rawCwd = "/ws",
            rawAgentDir = "/user/.pi/agent",
            rawUserHome = "/user",
        )
        fs.setUserSettingsJson(
            """{"prompts":["-prompts/skip.md","./extra-prompts"],"skills":["-skills/skip-skill"]}""",
        )
        fs.putFile("/user/.pi/agent/prompts/skip.md", "Should be skipped")
        fs.putFile("/user/.pi/agent/prompts/invalid.md", "---\ndescription: Broken: unquoted colon\n---\nBad")
        fs.putFile("/user/.pi/agent/prompts/valid.md", "First line becomes fallback description beyond sixty characters length.\n\nBody")
        fs.putFile("/user/.pi/agent/prompts/nested/ignored.md", "Conventional prompts dir is non-recursive")
        fs.putFile("/user/.pi/agent/extra-prompts/sub/nested-ok.md", "---\ndescription: Nested settings prompt\nargument-hint: \"[target]\"\n---\nCheck \$1")
        fs.putFile("/user/.pi/agent/prompts/review.md", "---\ndescription: User review\n---\nUser \$ARGUMENTS")
        fs.putFile("/ws/.pi/prompts/review.md", "---\ndescription: Project review\nargument-hint: \"<pr>\"\n---\nProject \$1")

        fs.putFile("/user/.pi/agent/skills/skip-skill/SKILL.md", "---\nname: skip-skill\ndescription: Skip\n---\nBody")
        fs.putFile("/user/.pi/agent/skills/keep-skill/SKILL.md", "---\nname: keep-skill\ndescription: Keep\n---\nKeep body")

        fs.putFile("/extra/cli-skill/SKILL.md", "---\nname: cli-skill\ndescription: CLI skill\n---\nCLI")
        fs.putFile("/extra/cli-prompts/quick.md", "---\ndescription: Quick prompt\n---\nQuick \$1")

        val loader = ResourceLoader(fs)
        val snap = loader.reload(ResourceLoaderOptions(trustOverride = true))

        assertEquals(listOf("keep-skill"), snap.skills.map { it.name })
        assertTrue(snap.prompts.none { it.name == "skip" })
        assertTrue(snap.prompts.none { it.name == "ignored" })
        assertTrue(snap.prompts.any { it.name == "nested-ok" && it.argumentHint == "[target]" })

        val valid = snap.prompts.first { it.name == "valid" }
        assertTrue(valid.description.endsWith("..."))
        assertEquals(63, valid.description.length)

        val review = snap.prompts.first { it.name == "review" }
        assertEquals("Project review", review.description)
        assertEquals("<pr>", review.argumentHint)
        assertTrue(snap.diagnostics.any { it.kind == DiagnosticKind.COLLISION && it.collision?.resourceType == CollidingResourceType.PROMPT })
        assertTrue(snap.diagnostics.any { it.path == "/user/.pi/agent/prompts/invalid.md" && it.message.contains("line 1") })

        val expandedPrompt = loader.expandUserInput("/review #42", snap)
        assertTrue(expandedPrompt.expanded)
        assertEquals("Project #42", expandedPrompt.text)
        assertEquals("review", expandedPrompt.matchedPrompt?.name)

        // noSkills & noPromptTemplates still load explicit additional paths and report missing ones.
        val minimal = loader.reload(
            ResourceLoaderOptions(
                noSkills = true,
                noPromptTemplates = true,
                additionalSkillPaths = listOf("/extra/cli-skill", "/missing/skill"),
                additionalPromptPaths = listOf("/extra/cli-prompts", "/missing/prompt"),
                systemPrompt = PromptInput.PathOrText("Literal system prompt."),
                appendSystemPrompt = listOf(PromptInput.Text("Append literal")),
            ),
        )
        assertEquals(listOf("cli-skill"), minimal.skills.map { it.name })
        assertEquals(listOf("quick"), minimal.prompts.map { it.name })
        assertEquals("Literal system prompt.", minimal.systemPrompt)
        assertNull(minimal.systemPromptSource)
        assertEquals(listOf("Append literal"), minimal.appendSystemPrompt)
        assertTrue(minimal.appendSystemPromptSources.isEmpty())
        assertTrue(minimal.diagnostics.any { it.severity == DiagnosticSeverity.ERROR && it.path == "/missing/skill" })
        assertTrue(minimal.diagnostics.any { it.severity == DiagnosticSeverity.ERROR && it.path == "/missing/prompt" })
    }

    @Test
    fun blocksEscapingProjectSymlinksAndPreservesToctouSkillReadGuard() = runTest {
        val fs = InMemoryResourceFileSystem(
            rawWorkspaceRoot = "/ws",
            rawCwd = "/ws",
            rawAgentDir = "/user/.pi/agent",
            rawUserHome = "/user",
        )
        fs.putFile("/outside/secret/SKILL.md", "---\nname: secret\ndescription: Secret\n---\nTop secret")
        fs.putFile("/outside/SYSTEM.md", "Escaped system")
        fs.putSymlink("/ws/.pi/skills/escape", "/outside/secret")
        fs.putSymlink("/ws/.pi/SYSTEM.md", "/outside/SYSTEM.md")
        fs.putFile("/ws/.pi/skills/safe/SKILL.md", "---\nname: safe\ndescription: Safe\n---\nSafe body")

        val loader = ResourceLoader(fs)
        val snap = loader.reload(ResourceLoaderOptions(trustOverride = true))

        assertEquals(listOf("safe"), snap.skills.map { it.name })
        assertNull(snap.systemPrompt)
        assertTrue(snap.diagnostics.count { it.severity == DiagnosticSeverity.ERROR && it.message.contains("escapes") } >= 2)

        // Simulate TOCTOU swap after reload where safe/SKILL.md is replaced by an escaping symlink.
        val safeSkill = snap.skills.single()
        fs.putSymlink("/ws/.pi/skills/safe/SKILL.md", "/outside/secret/SKILL.md")
        val expanded = loader.expandSkillCommand("/skill:safe run", snap)
        assertFalse(expanded.expanded)
        assertEquals("/skill:safe run", expanded.text)
        assertTrue(expanded.diagnostics.any { it.severity == DiagnosticSeverity.ERROR && it.message.contains("escapes") })
        assertNotNull(expanded.matchedSkill)
        assertEquals(safeSkill.name, expanded.matchedSkill.name)
    }
}
