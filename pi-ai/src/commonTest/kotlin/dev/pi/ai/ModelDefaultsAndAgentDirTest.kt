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
}
