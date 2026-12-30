package dev.pik.ai

import dev.pik.ai.api.AnthropicMessagesApi
import dev.pik.ai.api.GoogleGenerativeAiApi
import dev.pik.ai.api.OpenAiCompletionsApi
import dev.pik.ai.api.buildOpenAiResponsesPayload
import dev.pik.ai.auth.PIK_CODING_AGENT_DIR_ENV
import dev.pik.ai.auth.resolveExplicitOrEnvAgentDir
import dev.pik.ai.model.BuiltInModels
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.Model
import dev.pik.ai.model.ModelRegistry
import dev.pik.ai.model.SimpleStreamOptions
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.model.TranscriptContext
import dev.pik.ai.model.UserMessage
import dev.pik.ai.model.availableThinkingLevels
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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
    fun builtInCatalogMatchesTsPiLatestGenerationsAndNonBigThreeCap() {
        val registry = ModelRegistry()

        // Big Three: latest 2 generations (+ Google AI Ultra's fixed 5-model plan)
        assertEquals(
            listOf(
                "claude-opus-5-6",
                "claude-sonnet-5-6",
                "claude-opus-5-5",
                "claude-sonnet-5-5",
                "claude-haiku-5-5",
                "claude-fable-5-2",
                "claude-fable-5-1",
            ),
            registry.getAll(KnownProvider.ANTHROPIC).map { it.id },
        )
        assertEquals(
            listOf("gpt-6.3-astra", "gpt-6.2-sol", "gpt-6.2-astra"),
            registry.getAll(KnownProvider.OPENAI).map { it.id },
        )
        assertEquals(
            listOf("gpt-6.3-astra", "gpt-6.2-sol", "gpt-6.2-astra"),
            registry.getAll(KnownProvider.OPENAI_CODEX).map { it.id },
        )
        assertEquals(
            listOf("gemini-helium", "gemini-4-neon", "gemini-4-hydrogen", "gemini-4-carbon"),
            registry.getAll(KnownProvider.GOOGLE).map { it.id },
        )
        assertEquals(
            listOf("gemini-helium", "gemini-4-hydrogen", "gemini-4-neon", "gemini-4-carbon", "gemini-3.5-flash-lite"),
            registry.getAll(KnownProvider.GOOGLE_AI_ULTRA).map { it.id },
        )
        assertEquals(
            listOf("gemini-4-neon", "gemini-4-hydrogen", "gemini-4-carbon", "gemini-4-argon", "gemini-3.8-flash"),
            registry.getAll(KnownProvider.GOOGLE_VERTEX).map { it.id },
        )

        // Non-Big-Three: strictly at most 2 latest models per provider
        val nonBigThree = listOf(
            KnownProvider.DEEPSEEK to listOf("deepseek-v4-pro", "deepseek-flash"),
            KnownProvider.GROQ to listOf("openai/gpt-oss-120b", "qwen/qwen3.8-27b"),
            KnownProvider.XAI to listOf("grok-4.7", "grok-4.6"),
            KnownProvider.ZAI to listOf("glm-5.4", "glm-5.3"),
            KnownProvider.ZAI_CODING_CN to listOf("glm-5.4", "glm-5.3"),
        )
        for ((provider, expectedIds) in nonBigThree) {
            val models = registry.getAll(provider)
            assertTrue(models.size <= 2, "Non-Big-Three provider '$provider' must have at most 2 built-in models")
            assertEquals(expectedIds, models.map { it.id })
        }

        // Legacy models removed
        assertNull(registry.find(KnownProvider.ANTHROPIC, "claude-opus-4-6"))
        assertNull(registry.find(KnownProvider.OPENAI, "gpt-4.1"))
        assertNull(registry.find(KnownProvider.OPENAI, "gpt-5"))
        assertNull(registry.find(KnownProvider.GOOGLE, "gemini-2.5-pro"))
        assertNull(registry.find(KnownProvider.DEEPSEEK, "deepseek-chat"))
        assertNull(registry.find(KnownProvider.GROQ, "llama-3.3-70b-versatile"))
        assertNull(registry.find(KnownProvider.XAI, "grok-3"))
        assertNull(registry.find(KnownProvider.ZAI, "glm-5.3-flash"))

        // Slash-bearing Groq IDs resolve cleanly with and without provider prefix
        assertEquals(KnownProvider.GROQ, registry.resolve("groq/openai/gpt-oss-120b")?.provider)
        assertEquals(KnownProvider.GROQ, registry.resolve("openai/gpt-oss-120b")?.provider)
        assertEquals(KnownProvider.GROQ, registry.resolve("qwen/qwen3.8-27b")?.provider)

        // xAI uses OpenAI Responses API
        assertEquals(KnownApi.OPENAI_RESPONSES, registry.find(KnownProvider.XAI, "grok-4.7")?.api)
        assertEquals(KnownApi.OPENAI_RESPONSES, registry.resolve("xai/grok-next")?.api)
    }

    @Test
    fun wireAdaptersHonorNewCatalogThinkingLevelsAndCompatFlags() = runTest {
        val dummyClient = HttpClient(MockEngine { respond("", HttpStatusCode.OK) })
        val ctx = TranscriptContext(messages = listOf(UserMessage("hi")))
        try {
            // 1. Anthropic Claude 5.6: adaptive thinking + xhigh/max + no temperature + cannot disable thinking
            val anthropicApi = AnthropicMessagesApi(dummyClient, this)
            val opus56 = BuiltInModels.all.first { it.provider == KnownProvider.ANTHROPIC && it.id == "claude-opus-5-6" }
            assertEquals(
                listOf(ThinkingLevel.LOW, ThinkingLevel.MEDIUM, ThinkingLevel.HIGH, ThinkingLevel.XHIGH, ThinkingLevel.MAX),
                availableThinkingLevels(opus56),
            )
            val antXhigh = anthropicApi.buildRequestPayload(opus56, ctx, SimpleStreamOptions(reasoning = ThinkingLevel.XHIGH, temperature = 0.5))
            assertEquals("adaptive", antXhigh["thinking"]?.jsonObject?.get("type")?.jsonPrimitive?.content)
            assertEquals("xhigh", antXhigh["output_config"]?.jsonObject?.get("effort")?.jsonPrimitive?.content)
            assertFalse("temperature" in antXhigh)

            val antOff = anthropicApi.buildRequestPayload(opus56, ctx, SimpleStreamOptions(reasoning = ThinkingLevel.OFF, temperature = 0.5))
            assertEquals("adaptive", antOff["thinking"]?.jsonObject?.get("type")?.jsonPrimitive?.content)
            assertEquals("low", antOff["output_config"]?.jsonObject?.get("effort")?.jsonPrimitive?.content)
            assertFalse("temperature" in antOff)

            val haiku55 = BuiltInModels.all.first { it.provider == KnownProvider.ANTHROPIC && it.id == "claude-haiku-5-5" }
            assertTrue(ThinkingLevel.OFF in availableThinkingLevels(haiku55))
            val haikuOff = anthropicApi.buildRequestPayload(haiku55, ctx, SimpleStreamOptions(reasoning = ThinkingLevel.OFF, temperature = 0.5))
            assertNull(haikuOff["thinking"])
            assertFalse("temperature" in haikuOff)

            // 2. Google Gemini Helium & Gemini 4 Neon: discrete thinkingLevel with XHIGH
            val googleApi = GoogleGenerativeAiApi(dummyClient, this)
            val helium = BuiltInModels.all.first { it.provider == KnownProvider.GOOGLE && it.id == "gemini-helium" }
            val gPayload = googleApi.buildRequestPayload(helium, ctx, SimpleStreamOptions(reasoning = ThinkingLevel.XHIGH))
            val gThinking = gPayload["generationConfig"]?.jsonObject?.get("thinkingConfig")?.jsonObject
            assertEquals("XHIGH", gThinking?.get("thinkingLevel")?.jsonPrimitive?.content)
            assertNull(gThinking?.get("thinkingBudget"))

            // 3. OpenAI GPT-6.3 Astra sends "max", Codex GPT-6.2 Sol maps MINIMAL -> "low", xAI Grok 4.7 sends "xhigh"
            val astra63 = BuiltInModels.all.first { it.provider == KnownProvider.OPENAI && it.id == "gpt-6.3-astra" }
            val astraPayload = buildOpenAiResponsesPayload(astra63, ctx, SimpleStreamOptions(reasoning = ThinkingLevel.MAX), codexMode = false)
            assertEquals("max", astraPayload["reasoning"]?.jsonObject?.get("effort")?.jsonPrimitive?.content)

            val codexSol = BuiltInModels.all.first { it.provider == KnownProvider.OPENAI_CODEX && it.id == "gpt-6.2-sol" }
            val codexPayload = buildOpenAiResponsesPayload(codexSol, ctx, SimpleStreamOptions(reasoning = ThinkingLevel.MINIMAL), codexMode = true)
            assertEquals("low", codexPayload["reasoning"]?.jsonObject?.get("effort")?.jsonPrimitive?.content)

            val grok47 = BuiltInModels.all.first { it.provider == KnownProvider.XAI && it.id == "grok-4.7" }
            val grokPayload = buildOpenAiResponsesPayload(grok47, ctx, SimpleStreamOptions(reasoning = ThinkingLevel.XHIGH), codexMode = false)
            assertEquals("xhigh", grokPayload["reasoning"]?.jsonObject?.get("effort")?.jsonPrimitive?.content)

            // 4. DeepSeek V4 Pro & Flash send DeepSeek thinking toggle + reasoning_effort; Groq Qwen sends "none" on OFF
            val completionsApi = OpenAiCompletionsApi(dummyClient, this)
            val dsPro = BuiltInModels.all.first { it.provider == KnownProvider.DEEPSEEK && it.id == "deepseek-v4-pro" }
            val dsOn = completionsApi.buildRequestPayload(dsPro, ctx, SimpleStreamOptions(reasoning = ThinkingLevel.MAX))
            assertEquals("enabled", dsOn["thinking"]?.jsonObject?.get("type")?.jsonPrimitive?.content)
            assertEquals("max", dsOn["reasoning_effort"]?.jsonPrimitive?.content)
            val dsOff = completionsApi.buildRequestPayload(dsPro, ctx, SimpleStreamOptions(reasoning = ThinkingLevel.OFF))
            assertEquals("disabled", dsOff["thinking"]?.jsonObject?.get("type")?.jsonPrimitive?.content)
            assertNull(dsOff["reasoning_effort"])

            val groqQwen = BuiltInModels.all.first { it.provider == KnownProvider.GROQ && it.id == "qwen/qwen3.8-27b" }
            val qwenOff = completionsApi.buildRequestPayload(groqQwen, ctx, SimpleStreamOptions(reasoning = ThinkingLevel.OFF))
            assertEquals("none", qwenOff["reasoning_effort"]?.jsonPrimitive?.content)
        } finally {
            dummyClient.close()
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
            it.provider == KnownProvider.ANTHROPIC && it.id == "claude-sonnet-5-6"
        }
        val anthropicOpus = BuiltInModels.all.first {
            it.provider == KnownProvider.ANTHROPIC && it.id == "claude-opus-5-6"
        }
        val registry = ModelRegistry(
            initialModels = listOf(ollamaModel, anthropicSonnet, anthropicOpus),
            authAvailabilityChecker = { provider -> provider == KnownProvider.ANTHROPIC },
        )

        // Even though ollama comes first and is unconditionally available, authenticated Anthropic wins,
        // and curated default claude-opus-5-6 wins over catalog-first claude-sonnet-5-6.
        val preferred = registry.getPreferredAvailableModel()
        assertEquals(KnownProvider.ANTHROPIC, preferred?.provider)
        assertEquals("claude-opus-5-6", preferred?.id)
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
        val env = mapOf(PIK_CODING_AGENT_DIR_ENV to "  /env/pik-agent  ")
        assertEquals("/cli/agent", resolveExplicitOrEnvAgentDir(" /cli/agent ") { env[it] })
        assertEquals("/env/pik-agent", resolveExplicitOrEnvAgentDir(null) { env[it] })
        assertEquals("/env/pik-agent", resolveExplicitOrEnvAgentDir("   ") { env[it] })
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
