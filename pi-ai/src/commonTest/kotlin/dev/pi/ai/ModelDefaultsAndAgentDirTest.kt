package dev.pi.ai

import dev.pi.ai.auth.PI_CODING_AGENT_DIR_ENV
import dev.pi.ai.auth.resolveExplicitOrEnvAgentDir
import dev.pi.ai.model.BuiltInModels
import dev.pi.ai.model.KnownApi
import dev.pi.ai.model.KnownProvider
import dev.pi.ai.model.Model
import dev.pi.ai.model.ModelRegistry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ModelDefaultsAndAgentDirTest {

    @Test
    fun curatedDefaultModelIdsAllExistInBuiltInCatalog() {
        val registry = ModelRegistry()
        for ((provider, modelId) in BuiltInModels.defaultModelIdByProvider) {
            val found = registry.find(provider, modelId)
            assertNotNull(found, "Curated default '$provider/$modelId' must exist in BuiltInModels.all")
            val resolved = registry.findDefaultForProvider(provider)
            assertEquals(found, resolved)
        }
    }

    @Test
    fun preferredAvailableModelPrioritizesCuratedDefaultAndRemoteOverLocal() {
        val ollamaModel = Model(
            id = "llama3",
            name = "Llama 3",
            api = KnownApi.OPENAI_COMPLETIONS,
            provider = KnownProvider.OLLAMA,
            baseUrl = "http://localhost:11434/v1",
        )
        val anthropicSonnet = BuiltInModels.all.first {
            it.provider == KnownProvider.ANTHROPIC && it.id == "claude-sonnet-4-5"
        }
        val anthropicOpus = BuiltInModels.all.first {
            it.provider == KnownProvider.ANTHROPIC && it.id == "claude-opus-4-6"
        }
        val registry = ModelRegistry(
            initialModels = listOf(ollamaModel, anthropicSonnet, anthropicOpus),
            authAvailabilityChecker = { provider -> provider == KnownProvider.ANTHROPIC },
        )

        // Even though ollama comes first and is unconditionally available, authenticated Anthropic wins,
        // and curated default claude-opus-4-6 wins over catalog-first claude-sonnet-4-5.
        val preferred = registry.getPreferredAvailableModel()
        assertEquals(KnownProvider.ANTHROPIC, preferred?.provider)
        assertEquals("claude-opus-4-6", preferred?.id)
        assertTrue(registry.hasAuthenticatedRemoteProvider())

        // When only ollama is available, falls back cleanly to ollama
        val localOnly = ModelRegistry(
            initialModels = listOf(ollamaModel, anthropicSonnet),
            authAvailabilityChecker = { false },
        )
        assertEquals(KnownProvider.OLLAMA, localOnly.getPreferredAvailableModel()?.provider)
    }

    @Test
    fun resolveExplicitOrEnvAgentDirHonorsPriorityAndTrims() {
        val env = mapOf(PI_CODING_AGENT_DIR_ENV to "  /env/pi-agent  ")
        assertEquals("/cli/agent", resolveExplicitOrEnvAgentDir(" /cli/agent ") { env[it] })
        assertEquals("/env/pi-agent", resolveExplicitOrEnvAgentDir(null) { env[it] })
        assertEquals("/env/pi-agent", resolveExplicitOrEnvAgentDir("   ") { env[it] })
        assertNull(resolveExplicitOrEnvAgentDir(null) { null })
        assertNull(resolveExplicitOrEnvAgentDir(null) { "   " })
    }

    @Test
    fun builtInCliCatalogOnlyContainsDefaultFallbacksAndReplacePreservesOrder() {
        val registry = ModelRegistry()
        for (provider in listOf(KnownProvider.CODEX_CLI, KnownProvider.CLAUDE_CLI, KnownProvider.AGY_CLI)) {
            val models = registry.getAll(provider)
            assertEquals(listOf("default"), models.map { it.id }, "Built-in $provider must only ship 'default' fallback")
        }

        val dynamicA = Model("gpt-6-luna", "GPT-6-Luna (Codex CLI)", KnownApi.CLI_CODEX, KnownProvider.CODEX_CLI, "", reasoning = true)
        val dynamicB = Model("gpt-5.6-luna", "GPT-5.6-Luna (Codex CLI)", KnownApi.CLI_CODEX, KnownProvider.CODEX_CLI, "", reasoning = true)
        registry.replaceProviderModels(KnownProvider.CODEX_CLI, listOf(dynamicA, dynamicB))

        assertEquals(listOf("gpt-6-luna", "gpt-5.6-luna"), registry.getAll(KnownProvider.CODEX_CLI).map { it.id })
        assertNull(registry.find(KnownProvider.CODEX_CLI, "default"))
        // findDefaultForProvider picks the first dynamically discovered model when default was replaced
        assertEquals("gpt-6-luna", registry.findDefaultForProvider(KnownProvider.CODEX_CLI)?.id)
        // Explicit resolve("codex-cli/default") still succeeds with built-in CLI fallback metadata
        val explicitDefault = registry.resolve("codex-cli/default")
        assertNotNull(explicitDefault)
        assertEquals("default", explicitDefault.id)
        assertEquals("Codex CLI (Default)", explicitDefault.name)
        assertEquals(272_000, explicitDefault.contextWindow)
        // Catalog order preserved: codex-cli remains before claude-cli
        val allProviders = registry.getAll().map { it.provider }
        assertTrue(allProviders.indexOf(KnownProvider.CODEX_CLI) < allProviders.indexOf(KnownProvider.CLAUDE_CLI))
    }
}
