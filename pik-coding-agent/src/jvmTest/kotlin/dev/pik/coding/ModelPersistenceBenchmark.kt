package dev.pik.coding

import dev.pik.ai.auth.ApiKeyCredential
import dev.pik.ai.auth.InMemoryCredentialStore
import dev.pik.ai.auth.OAuthCredential
import dev.pik.ai.model.BuiltInModels
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.Model
import dev.pik.ai.model.ModelRegistry
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.util.currentTimeMillis
import dev.pik.coding.platform.InMemoryFileSystem
import dev.pik.coding.platform.PIK_CODING_AGENT_DIR_ENV
import dev.pik.coding.platform.defaultFileSystem
import dev.pik.coding.platform.resolveAgentDir
import dev.pik.coding.resources.SettingsManager
import dev.pik.coding.sdk.CreateAgentSessionOptions
import dev.pik.coding.sdk.createAgentSession
import dev.pik.coding.sdk.createCodingAgentAuthManager
import dev.pik.coding.sdk.selectPostLoginDefaultModel
import dev.pik.coding.session.SessionManager
import java.io.File
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.util.Locale

/**
 * Vetted JVM benchmark for default model persistence, tolerant settings decoding, startup model
 * resolution/fallback, post-login default model selection, and `PIK_CODING_AGENT_DIR` resolution.
 *
 * Follows benchmark-checklist: warmup, >=7 alternating paired runs, wall/CPU/alloc/byte counters,
 * explicit error counting, and anti-DCE checksums proving real work executed inside the timed window.
 */
object ModelPersistenceBenchmark {
    @Volatile
    private var blackhole: Long = 0L

    private data class Sample(
        val wallMs: Double,
        val cpuMs: Double,
        val allocMB: Double,
        val ops: Long,
        val bytes: Long,
        val errors: Long,
        val checksum: Long,
    )

    private fun threadAllocBytes(): Long {
        val bean = ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean ?: return -1L
        if (!bean.isThreadAllocatedMemorySupported) return -1L
        if (!bean.isThreadAllocatedMemoryEnabled) runCatching { bean.isThreadAllocatedMemoryEnabled = true }
        @Suppress("DEPRECATION")
        return bean.getThreadAllocatedBytes(Thread.currentThread().id)
    }

    private fun measureOne(block: () -> Triple<Long, Long, Pair<Long, Long>>): Sample {
        val threadBean = ManagementFactory.getThreadMXBean()
        if (threadBean.isThreadCpuTimeSupported && !threadBean.isThreadCpuTimeEnabled) {
            runCatching { threadBean.isThreadCpuTimeEnabled = true }
        }
        val alloc0 = threadAllocBytes()
        val cpu0 = if (threadBean.isThreadCpuTimeEnabled) threadBean.currentThreadCpuTime else -1L
        val t0 = System.nanoTime()
        val (ops, bytes, errChk) = block()
        val t1 = System.nanoTime()
        val cpu1 = if (threadBean.isThreadCpuTimeEnabled) threadBean.currentThreadCpuTime else -1L
        val alloc1 = threadAllocBytes()
        blackhole = blackhole xor errChk.second
        return Sample(
            wallMs = (t1 - t0) / 1_000_000.0,
            cpuMs = if (cpu0 >= 0 && cpu1 >= 0) (cpu1 - cpu0) / 1_000_000.0 else -1.0,
            allocMB = if (alloc0 >= 0 && alloc1 >= 0) (alloc1 - alloc0) / (1024.0 * 1024.0) else -1.0,
            ops = ops,
            bytes = bytes,
            errors = errChk.first,
            checksum = errChk.second,
        )
    }

    private fun report(name: String, samples: List<Sample>) {
        val walls = samples.map { it.wallMs }.sorted()
        val cpus = samples.map { it.cpuMs }.sorted()
        val allocs = samples.map { it.allocMB }.sorted()
        val med = walls.size / 2
        val ops = samples.last().ops
        val perOpUs = (walls[med] * 1_000.0) / ops.coerceAtLeast(1L)
        val minUs = (walls.first() * 1_000.0) / ops.coerceAtLeast(1L)
        val maxUs = (walls.last() * 1_000.0) / ops.coerceAtLeast(1L)
        println(
            String.format(
                Locale.US,
                "MODEL_BENCH|name=%s|runs=%d|ops=%d|medianMs=%.3f|rangeMs=%.3f..%.3f|medianUsPerOp=%.2f|rangeUsPerOp=%.2f..%.2f|medianCpuMs=%.3f|medianAllocMB=%.2f|bytes=%d|errors=%d|checksum=%d",
                name,
                samples.size,
                ops,
                walls[med],
                walls.first(),
                walls.last(),
                perOpUs,
                minUs,
                maxUs,
                cpus[med],
                allocs[med],
                samples.last().bytes,
                samples.sumOf { it.errors },
                blackhole,
            ),
        )
    }

    private fun build200ModelCatalog(): List<Model> = buildList(220) {
        add(
            Model(
                id = "llama3",
                name = "Llama 3",
                api = KnownApi.OPENAI_COMPLETIONS,
                provider = KnownProvider.OLLAMA,
                baseUrl = "http://localhost:11434/v1",
            ),
        )
        addAll(BuiltInModels.all)
        for (i in 1..180) {
            val prov = when (i % 4) {
                0 -> KnownProvider.OPENAI
                1 -> KnownProvider.ANTHROPIC
                2 -> KnownProvider.ZAI
                else -> KnownProvider.GOOGLE_AI_ULTRA
            }
            add(
                Model(
                    id = "bench-model-$i",
                    name = "Bench Model $i",
                    api = KnownApi.OPENAI_RESPONSES,
                    provider = prov,
                    baseUrl = "https://bench.invalid/v1",
                    reasoning = i % 2 == 0,
                ),
            )
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val runs = args.getOrElse(0) { "7" }.toInt().coerceAtLeast(5)
        val warmup = 2
        println(
            "MODEL_BENCH_ENV|cores=${Runtime.getRuntime().availableProcessors()}|runs=$runs|warmup=$warmup|java=${System.getProperty("java.version")}|os=${System.getProperty("os.name")}",
        )

        val catalog = build200ModelCatalog()
        val authStore = InMemoryCredentialStore(
            mapOf(
                KnownProvider.ZAI to ApiKeyCredential(key = "sk-zai-bench"),
                KnownProvider.OPENAI to ApiKeyCredential(key = "sk-openai-bench"),
                KnownProvider.GOOGLE_AI_ULTRA to OAuthCredential(
                    access = "ultra-bench-token",
                    refresh = "ultra-bench-refresh",
                    expires = currentTimeMillis() + 3_600_000L,
                ),
            ),
        )
        val auth = createCodingAgentAuthManager(credentialStore = authStore)

        // 1. Alternating SettingsManager.load: strict valid TS+KMP JSON vs tolerant fallback JSON (500 loads/run)
        val memFs = InMemoryFileSystem("/workspace")
        val cleanJson = """
            {
              "defaultProvider": "zai",
              "defaultModel": "glm-5.4",
              "defaultThinkingLevel": "high",
              "steeringMode": "one-at-a-time",
              "followUpMode": "all",
              "compaction": { "enabled": true, "reserveTokens": 16384, "keepRecentTokens": 20000 },
              "retry": { "enabled": true, "maxRetries": 3, "baseDelayMs": 2000, "provider": { "maxRetryDelayMs": 60000 } },
              "theme": "dark",
              "tuiMode": "fullscreen",
              "modelThinkingLevels": { "zai/glm-5.4": "high", "google-ai-ultra/gemini-helium": "xhigh" },
              "packages": ["npm:demo-ext"],
              "cacheWarming": "idle"
            }
        """.trimIndent()
        val dirtyJson = cleanJson
            .replace("\"defaultThinkingLevel\": \"high\"", "\"defaultThinkingLevel\": \"turbo-bad\"")
            .replace("\"theme\": \"dark\"", "\"theme\": { \"dark\": \"night\" }")
        memFs.writeText("/clean-agent/settings.json", cleanJson)
        memFs.writeText("/dirty-agent/settings.json", dirtyJson)
        val cleanBytes = cleanJson.encodeToByteArray().size.toLong()
        val dirtyBytes = dirtyJson.encodeToByteArray().size.toLong()

        fun benchSettingsClean(): Sample = measureOne {
            var err = 0L
            var chk = 0L
            val env = mapOf(PIK_CODING_AGENT_DIR_ENV to "/clean-agent")
            repeat(500) {
                val mgr = SettingsManager.load("/workspace", agentDir = null, fs = memFs, envLookup = { env[it] })
                if (mgr.getDefaultProvider() != "zai" || mgr.getDefaultModel() != "glm-5.4" || mgr.loadWarnings.isNotEmpty()) err++
                chk = chk * 31L + (mgr.getDefaultModel()?.length ?: 0)
            }
            Triple(500L, cleanBytes * 500L, err to chk)
        }

        fun benchSettingsTolerant(): Sample = measureOne {
            var err = 0L
            var chk = 0L
            val env = mapOf(PIK_CODING_AGENT_DIR_ENV to "/dirty-agent")
            repeat(500) {
                val mgr = SettingsManager.load("/workspace", agentDir = null, fs = memFs, envLookup = { env[it] })
                if (mgr.getDefaultProvider() != "zai" || mgr.getDefaultModel() != "glm-5.4" || mgr.loadWarnings.size < 2) err++
                chk = chk * 31L + mgr.loadWarnings.size
            }
            Triple(500L, dirtyBytes * 500L, err to chk)
        }

        repeat(warmup) {
            benchSettingsClean()
            benchSettingsTolerant()
        }
        val cleanSamples = ArrayList<Sample>(runs)
        val dirtySamples = ArrayList<Sample>(runs)
        for (i in 0 until runs) {
            if (i % 2 == 0) {
                cleanSamples += benchSettingsClean()
                dirtySamples += benchSettingsTolerant()
            } else {
                dirtySamples += benchSettingsTolerant()
                cleanSamples += benchSettingsClean()
            }
        }
        report("settings_load_strict_clean", cleanSamples)
        report("settings_load_tolerant_dirty", dirtySamples)

        // 2. Alternating session.setModel: persist=false vs persist=true (in-memory JSON merge) AND real NTFS disk
        val mA = BuiltInModels.all.first { it.provider == KnownProvider.ZAI && it.id == "glm-5.4" }
        val mB = BuiltInModels.all.first { it.provider == KnownProvider.OPENAI && it.id == "gpt-6.2-sol" }
        val memSession = createAgentSession(
            CreateAgentSessionOptions(
                cwd = "/workspace",
                agentDir = "/clean-agent",
                model = mA,
                noTools = true,
                enableMcp = false,
                modelRegistry = ModelRegistry(initialModels = catalog, authAvailabilityChecker = auth::isProviderConfiguredSync),
                authManager = auth,
                sessionManager = SessionManager.inMemory("/workspace", memFs),
                includeContextFiles = false,
                includeSkills = false,
                includePromptTemplates = false,
                fs = memFs,
            ),
        )

        fun benchSwitchInMem(persist: Boolean): Sample = measureOne {
            var err = 0L
            var chk = 0L
            repeat(500) { i ->
                val target = if (i % 2 == 0) mB else mA
                memSession.setModel(target, persist = persist)
                if (memSession.model.id != target.id) err++
                if (persist && memSession.settingsManager.getDefaultModel() != target.id) err++
                chk = chk * 31L + target.id.length
            }
            val bytes = if (persist) memFs.readText("/clean-agent/settings.json").encodeToByteArray().size.toLong() * 500L else 0L
            Triple(500L, bytes, err to chk)
        }

        repeat(warmup) {
            benchSwitchInMem(false)
            benchSwitchInMem(true)
        }
        val noPersistSamples = ArrayList<Sample>(runs)
        val inMemPersistSamples = ArrayList<Sample>(runs)
        for (i in 0 until runs) {
            if (i % 2 == 0) {
                noPersistSamples += benchSwitchInMem(false)
                inMemPersistSamples += benchSwitchInMem(true)
            } else {
                inMemPersistSamples += benchSwitchInMem(true)
                noPersistSamples += benchSwitchInMem(false)
            }
        }
        report("set_model_no_persist_inmem", noPersistSamples)
        report("set_model_persist_inmem", inMemPersistSamples)
        memSession.dispose()

        // 2b. Real disk atomic writePrivateText persistence (50 switches/run on real temp NTFS dir)
        val tempDir = Files.createTempDirectory("pik-model-persist-bench-").toFile()
        try {
            val realFs = defaultFileSystem()
            val realAgentDir = File(tempDir, "agent").apply { mkdirs() }.absolutePath
            realFs.writeText(File(realAgentDir, "settings.json").absolutePath, cleanJson)
            val diskSession = createAgentSession(
                CreateAgentSessionOptions(
                    cwd = tempDir.absolutePath,
                    agentDir = realAgentDir,
                    model = mA,
                    noTools = true,
                    enableMcp = false,
                    modelRegistry = ModelRegistry(initialModels = catalog, authAvailabilityChecker = auth::isProviderConfiguredSync),
                    authManager = auth,
                    sessionManager = SessionManager.inMemory(tempDir.absolutePath, realFs),
                    includeContextFiles = false,
                    includeSkills = false,
                    includePromptTemplates = false,
                    fs = realFs,
                ),
            )

            fun benchSwitchRealDisk(): Sample = measureOne {
                var err = 0L
                var chk = 0L
                repeat(50) { i ->
                    val target = if (i % 2 == 0) mB else mA
                    diskSession.setModelAndThinkingLevel(
                        target,
                        if (i % 2 == 0) ThinkingLevel.HIGH else ThinkingLevel.MEDIUM,
                        persist = true,
                    )
                    if (diskSession.model.id != target.id) err++
                    chk = chk * 31L + target.id.length
                }
                val persisted = realFs.readText(File(realAgentDir, "settings.json").absolutePath)
                if ("modelThinkingLevels" !in persisted || "\"defaultModel\":\"glm-5.4\"" !in persisted) err++
                Triple(50L, persisted.encodeToByteArray().size.toLong() * 50L, err to chk)
            }

            repeat(warmup) { benchSwitchRealDisk() }
            val diskSamples = List(runs) { benchSwitchRealDisk() }
            report("set_model_persist_real_disk", diskSamples)
            diskSession.dispose()
        } finally {
            tempDir.deleteRecursively()
        }

        // 3. Alternating startup createAgentSession: saved alias default vs unsupported TS provider fallback (100 starts/run)
        memFs.writeText("/alias-agent/settings.json", """{"defaultProvider":"glm","defaultModel":"glm-5.4"}""")
        memFs.writeText("/fallback-agent/settings.json", """{"defaultProvider":"github-copilot","defaultModel":"gpt-6.1-sol"}""")

        fun benchStartup(agentDir: String, expectFallback: Boolean): Sample = measureOne {
            var err = 0L
            var chk = 0L
            repeat(100) {
                val s = createAgentSession(
                    CreateAgentSessionOptions(
                        cwd = "/workspace",
                        agentDir = agentDir,
                        noTools = true,
                        enableMcp = false,
                        modelRegistry = ModelRegistry(initialModels = catalog, authAvailabilityChecker = auth::isProviderConfiguredSync),
                        authManager = auth,
                        sessionManager = SessionManager.inMemory("/workspace", memFs),
                        includeContextFiles = false,
                        includeSkills = false,
                        includePromptTemplates = false,
                        fs = memFs,
                    ),
                )
                if (expectFallback) {
                    if (s.modelFallbackMessage == null || s.model.provider == KnownProvider.OLLAMA) err++
                } else {
                    if (s.model.provider != KnownProvider.ZAI || s.model.id != "glm-5.4" || s.modelFallbackMessage != null) err++
                }
                chk = chk * 31L + s.model.id.length
                s.dispose()
            }
            Triple(100L, 100L * catalog.size, err to chk)
        }

        repeat(warmup) {
            benchStartup("/alias-agent", expectFallback = false)
            benchStartup("/fallback-agent", expectFallback = true)
        }
        val savedStartupSamples = ArrayList<Sample>(runs)
        val fallbackStartupSamples = ArrayList<Sample>(runs)
        for (i in 0 until runs) {
            if (i % 2 == 0) {
                savedStartupSamples += benchStartup("/alias-agent", expectFallback = false)
                fallbackStartupSamples += benchStartup("/fallback-agent", expectFallback = true)
            } else {
                fallbackStartupSamples += benchStartup("/fallback-agent", expectFallback = true)
                savedStartupSamples += benchStartup("/alias-agent", expectFallback = false)
            }
        }
        report("startup_resolve_saved_alias", savedStartupSamples)
        report("startup_resolve_fallback_200m", fallbackStartupSamples)

        // 4. Post-login default selection + PIK_CODING_AGENT_DIR resolution (1,000 ops/run)
        val reg200 = ModelRegistry(initialModels = catalog, authAvailabilityChecker = auth::isProviderConfiguredSync)
        val providers = arrayOf("glm", KnownProvider.ZAI, KnownProvider.OPENAI, KnownProvider.GOOGLE_AI_ULTRA, KnownProvider.ANTHROPIC)
        val envMap = mapOf(PIK_CODING_AGENT_DIR_ENV to "~/custom-pik-agent")

        fun benchPostLoginAndAgentDir(): Sample = measureOne {
            var err = 0L
            var chk = 0L
            repeat(1_000) { i ->
                val p = providers[i % providers.size]
                val chosen = selectPostLoginDefaultModel(
                    loggedProviderId = p,
                    modelRegistry = reg200,
                    authManager = auth,
                )
                val dir = resolveAgentDir(agentDir = null, fs = memFs, envLookup = { envMap[it] })
                if (chosen == null || !dir.endsWith("custom-pik-agent")) err++
                chk = chk * 31L + (chosen?.id?.length ?: 0) + dir.length
            }
            Triple(1_000L, 1_000L, err to chk)
        }

        repeat(warmup) { benchPostLoginAndAgentDir() }
        val postLoginSamples = List(runs) { benchPostLoginAndAgentDir() }
        report("post_login_and_agent_dir_1k", postLoginSamples)
    }
}
