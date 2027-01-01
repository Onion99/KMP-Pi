package dev.pik.cli.driver

import dev.pik.ai.model.ImageContent
import dev.pik.ai.model.Model
import dev.pik.ai.model.ModelCost
import dev.pik.ai.model.ModelInputModality
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.model.Usage
import dev.pik.cli.config.CliPermissionPolicy
import dev.pik.cli.normalize.CliEventAssembler
import dev.pik.cli.normalize.CliToolNormalizer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Standard Agent Client Protocol (ACP) JSON-RPC 2.0 payload builders and `session/update` parser.
 */
public object AcpProtocol {

    public data class AcpConfigOption(
        val id: String,
        val category: String?,
        val currentValue: String?,
        val optionValues: List<String>,
    )

    public fun parseConfigOptions(payload: JsonObject?): Map<String, AcpConfigOption> {
        val arr = payload?.get("configOptions") as? JsonArray ?: return emptyMap()
        val out = LinkedHashMap<String, AcpConfigOption>()
        for (el in arr) {
            val obj = el as? JsonObject ?: continue
            val id = obj.str("id")?.takeIf { it.isNotBlank() } ?: continue
            val category = obj.str("category")?.takeIf { it.isNotBlank() }
            val currentValue = obj.str("currentValue")?.takeIf { it.isNotBlank() }
            val values = (obj["options"] as? JsonArray)?.mapNotNull { opt ->
                (opt as? JsonObject)?.str("value")?.takeIf { it.isNotBlank() }
            }.orEmpty()
            out[id] = AcpConfigOption(
                id = id,
                category = category,
                currentValue = currentValue,
                optionValues = values,
            )
        }
        return out
    }

    public fun buildSetConfigOptionParams(
        sessionId: String,
        configId: String,
        value: String,
    ): JsonObject = buildJsonObject {
        put("sessionId", sessionId)
        put("configId", configId)
        put("value", value)
    }

    private val THOUGHT_ORDER: List<ThinkingLevel> = listOf(
        ThinkingLevel.OFF,
        ThinkingLevel.MINIMAL,
        ThinkingLevel.LOW,
        ThinkingLevel.MEDIUM,
        ThinkingLevel.HIGH,
        ThinkingLevel.XHIGH,
        ThinkingLevel.MAX,
    )

    /**
     * Maps a requested [ThinkingLevel] onto the exact option value advertised by an ACP agent's
     * `thought_level` config option, clamping cleanly to the nearest supported tier.
     */
    public fun resolveThoughtLevelValue(
        requested: ThinkingLevel,
        allowedValues: List<String>,
    ): String? {
        if (allowedValues.isEmpty()) return null
        val byLevel = LinkedHashMap<ThinkingLevel, String>()
        for (raw in allowedValues) {
            val level = when (raw.trim().lowercase()) {
                "off", "none" -> ThinkingLevel.OFF
                "minimal", "min" -> ThinkingLevel.MINIMAL
                "low" -> ThinkingLevel.LOW
                "medium", "med" -> ThinkingLevel.MEDIUM
                "high" -> ThinkingLevel.HIGH
                "xhigh", "extra", "extra_high", "xhi" -> ThinkingLevel.XHIGH
                "max" -> ThinkingLevel.MAX
                else -> null
            } ?: continue
            byLevel[level] = raw
        }
        if (byLevel.isEmpty()) return null
        byLevel[requested]?.let { return it }
        val reqIdx = THOUGHT_ORDER.indexOf(requested).coerceAtLeast(0)
        for (i in reqIdx until THOUGHT_ORDER.size) {
            byLevel[THOUGHT_ORDER[i]]?.let { return it }
        }
        for (i in reqIdx - 1 downTo 0) {
            byLevel[THOUGHT_ORDER[i]]?.let { return it }
        }
        return byLevel.values.firstOrNull()
    }

    /** Returns true if the ACP agent advertises an explicit `"off"` or `"none"` thought level option. */
    public fun supportsExplicitOffThoughtLevel(allowedValues: List<String>): Boolean =
        allowedValues.any { v ->
            val norm = v.trim().lowercase()
            norm == "off" || norm == "none"
        }

    public fun mapPermissionPolicyToAcpMode(
        policy: CliPermissionPolicy,
        allowedModes: List<String>,
    ): String? {
        val candidates = when (policy) {
            CliPermissionPolicy.PLAN -> listOf("plan")
            CliPermissionPolicy.ACCEPT_EDITS -> listOf("accept-edits", "acceptEdits")
            CliPermissionPolicy.ASK -> listOf("default")
            CliPermissionPolicy.AUTO -> listOf("auto", "bypassPermissions", "bypass-permissions", "bypass")
            CliPermissionPolicy.YOLO -> listOf("yolo", "bypassPermissions", "bypass-permissions", "bypass", "auto")
        }
        return candidates.firstNotNullOfOrNull { pref ->
            allowedModes.firstOrNull { it.equals(pref, ignoreCase = true) }
        }
    }

    public fun buildInitializeParams(clientName: String, clientVersion: String): JsonObject = buildJsonObject {
        put("protocolVersion", 1)
        put(
            "clientInfo",
            buildJsonObject {
                put("name", clientName)
                put("version", clientVersion)
            },
        )
        put(
            "clientCapabilities",
            buildJsonObject {
                put(
                    "fs",
                    buildJsonObject {
                        put("readTextFile", false)
                        put("writeTextFile", false)
                    },
                )
                put("terminal", false)
            },
        )
    }

    public fun buildSessionNewParams(
        cwd: String,
        mcpServers: List<CliMcpServerSpec>,
        systemPromptAppend: String? = null,
    ): JsonObject = buildJsonObject {
        put("cwd", cwd)
        put("mcpServers", buildMcpServersArray(mcpServers))
        putAntigravitySystemPromptMeta(systemPromptAppend)
    }

    public fun buildSessionLoadParams(
        sessionId: String,
        cwd: String,
        mcpServers: List<CliMcpServerSpec>,
        systemPromptAppend: String? = null,
    ): JsonObject = buildJsonObject {
        put("sessionId", sessionId)
        put("cwd", cwd)
        put("mcpServers", buildMcpServersArray(mcpServers))
        putAntigravitySystemPromptMeta(systemPromptAppend)
    }

    public fun buildSessionResumeParams(
        sessionId: String,
        cwd: String,
        mcpServers: List<CliMcpServerSpec>,
        systemPromptAppend: String? = null,
    ): JsonObject = buildJsonObject {
        put("sessionId", sessionId)
        put("cwd", cwd)
        put("mcpServers", buildMcpServersArray(mcpServers))
        putAntigravitySystemPromptMeta(systemPromptAppend)
    }

    public fun buildSessionForkParams(
        sessionId: String,
        cwd: String,
        mcpServers: List<CliMcpServerSpec>,
        systemPromptAppend: String? = null,
    ): JsonObject = buildJsonObject {
        put("sessionId", sessionId)
        put("cwd", cwd)
        put("mcpServers", buildMcpServersArray(mcpServers))
        putAntigravitySystemPromptMeta(systemPromptAppend)
    }

    private fun kotlinx.serialization.json.JsonObjectBuilder.putAntigravitySystemPromptMeta(
        systemPromptAppend: String?,
    ) {
        val clean = systemPromptAppend?.trim()?.takeIf { it.isNotEmpty() } ?: return
        put(
            "_meta",
            buildJsonObject {
                put(
                    "antigravity",
                    buildJsonObject {
                        put(
                            "systemPrompt",
                            buildJsonObject {
                                put("append", clean)
                            },
                        )
                    },
                )
            },
        )
    }

    public fun buildPromptParams(
        sessionId: String,
        text: String,
        images: List<ImageContent>,
    ): JsonObject = buildJsonObject {
        put("sessionId", sessionId)
        put(
            "prompt",
            buildJsonArray {
                add(buildJsonObject {
                    put("type", "text")
                    put("text", text)
                })
                for (img in images) {
                    add(buildJsonObject {
                        put("type", "image")
                        put("mimeType", img.mimeType)
                        put("data", img.data)
                    })
                }
            },
        )
    }

    public fun buildPermissionResponse(optionId: String?): JsonObject = buildJsonObject {
        put(
            "outcome",
            if (optionId != null) {
                buildJsonObject {
                    put("outcome", "selected")
                    put("optionId", optionId)
                }
            } else {
                buildJsonObject {
                    put("outcome", "cancelled")
                }
            },
        )
    }

    public fun mapStopReason(raw: String?): StopReason = when (raw?.lowercase()) {
        "cancelled", "canceled" -> StopReason.ABORTED
        "max_tokens" -> StopReason.LENGTH
        "refusal", "error" -> StopReason.ERROR
        else -> StopReason.STOP
    }

    public fun supportsLoadSession(initResult: JsonObject?): Boolean {
        val caps = initResult?.get("agentCapabilities") as? JsonObject ?: return false
        return (caps["loadSession"] as? JsonPrimitive)?.booleanOrNull == true ||
            (caps["load_session"] as? JsonPrimitive)?.booleanOrNull == true
    }

    public fun supportsResumeSession(initResult: JsonObject?): Boolean {
        val caps = initResult?.get("agentCapabilities") as? JsonObject ?: return false
        val sessCaps = (caps["sessionCapabilities"] as? JsonObject)
            ?: (caps["session_capabilities"] as? JsonObject)
            ?: return false
        return sessCaps["resume"] != null
    }

    public fun supportsForkSession(initResult: JsonObject?): Boolean {
        val caps = initResult?.get("agentCapabilities") as? JsonObject ?: return false
        val sessCaps = (caps["sessionCapabilities"] as? JsonObject)
            ?: (caps["session_capabilities"] as? JsonObject)
            ?: return false
        return sessCaps["fork"] != null
    }

    public fun supportsCloseSession(initResult: JsonObject?): Boolean {
        val caps = initResult?.get("agentCapabilities") as? JsonObject ?: return false
        val sessCaps = (caps["sessionCapabilities"] as? JsonObject)
            ?: (caps["session_capabilities"] as? JsonObject)
            ?: return false
        return sessCaps["close"] != null
    }

    public fun supportsAntigravitySystemPromptAppend(initResult: JsonObject?): Boolean {
        val caps = initResult?.get("agentCapabilities") as? JsonObject ?: return false
        val agyMeta = (caps["_meta"] as? JsonObject)?.get("antigravity") as? JsonObject ?: return false
        val sp = agyMeta["systemPrompt"] as? JsonObject ?: return false
        return (sp["append"] as? JsonPrimitive)?.booleanOrNull == true
    }

    /**
     * Extracts available models advertised in an ACP `session/new` (or `session/load`) response.
     * Prefers `configOptions` (`category == "model"` / `id == "model"` + optional `thought_level`)
     * and falls back to `models.availableModels`, placing the server's active/default model first.
     */
    public fun parseDiscoveredModels(
        sessionPayload: JsonObject?,
        providerId: String,
        api: String,
        displaySuffix: String,
    ): List<Model> {
        if (sessionPayload == null) return emptyList()
        val configArr = sessionPayload["configOptions"] as? JsonArray
        var modelCfgObj: JsonObject? = null
        var thoughtCfgObj: JsonObject? = null
        if (configArr != null) {
            for (el in configArr) {
                val obj = el as? JsonObject ?: continue
                val id = obj.str("id")?.lowercase()
                val cat = obj.str("category")?.lowercase()
                if (modelCfgObj == null && (cat == "model" || id == "model")) {
                    modelCfgObj = obj
                }
                if (thoughtCfgObj == null && (cat == "thought_level" || id == "thought_level")) {
                    thoughtCfgObj = obj
                }
            }
        }

        val effortMap = parseThoughtConfigOptionMap(thoughtCfgObj)
        val hasEffort = effortMap == null || effortMap.values.any { it != null && it != "none" && it != "off" }

        val rawEntries = mutableListOf<Triple<String, String, Int?>>()
        var currentId: String? = null

        if (modelCfgObj != null) {
            currentId = modelCfgObj.str("currentValue")?.takeIf { it.isNotBlank() }
            val opts = modelCfgObj["options"] as? JsonArray
            if (opts != null) {
                for (opt in opts) {
                    val o = opt as? JsonObject ?: continue
                    val value = o.str("value")?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                    val name = o.str("name")?.trim()?.takeIf { it.isNotEmpty() } ?: value
                    val ctxWin = extractContextWindow(o)
                    rawEntries += Triple(value, name, ctxWin)
                }
            }
        }

        if (rawEntries.isEmpty()) {
            val modelsObj = sessionPayload["models"] as? JsonObject
            if (modelsObj != null) {
                currentId = modelsObj.str("currentModelId")?.takeIf { it.isNotBlank() }
                val avail = modelsObj["availableModels"] as? JsonArray
                if (avail != null) {
                    for (item in avail) {
                        val o = item as? JsonObject ?: continue
                        val id = (o.str("modelId") ?: o.str("id") ?: o.str("value"))?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                        val name = (o.str("name") ?: o.str("displayName"))?.trim()?.takeIf { it.isNotEmpty() } ?: id
                        val ctxWin = extractContextWindow(o)
                        rawEntries += Triple(id, name, ctxWin)
                    }
                }
            }
        }

        if (rawEntries.isEmpty()) return emptyList()
        val seen = HashSet<String>()
        val firstList = mutableListOf<Model>()
        val restList = mutableListOf<Model>()
        for ((id, display, ctxWin) in rawEntries) {
            if (!seen.add(id.lowercase())) continue
            val model = Model(
                id = id,
                name = "$display ($displaySuffix)",
                api = api,
                provider = providerId,
                baseUrl = "",
                reasoning = hasEffort,
                thinkingLevelMap = effortMap,
                input = listOf(ModelInputModality.TEXT, ModelInputModality.IMAGE),
                cost = ModelCost(0.0, 0.0, 0.0, 0.0),
                contextWindow = ctxWin ?: 128_000,
            )
            if (currentId != null && id.equals(currentId, ignoreCase = true)) {
                firstList += model
            } else {
                restList += model
            }
        }
        return firstList + restList
    }

    private fun parseThoughtConfigOptionMap(thoughtCfg: JsonObject?): Map<ThinkingLevel, String?>? {
        val opts = thoughtCfg?.get("options") as? JsonArray ?: return null
        if (opts.isEmpty()) return null
        val supported = LinkedHashMap<ThinkingLevel, String>()
        for (el in opts) {
            val raw = (el as? JsonObject)?.str("value")?.trim()?.lowercase() ?: continue
            val level = when (raw) {
                "off", "none" -> ThinkingLevel.OFF
                "minimal", "min" -> ThinkingLevel.MINIMAL
                "low" -> ThinkingLevel.LOW
                "medium", "med" -> ThinkingLevel.MEDIUM
                "high" -> ThinkingLevel.HIGH
                "xhigh", "extra", "extra_high", "xhi" -> ThinkingLevel.XHIGH
                "max" -> ThinkingLevel.MAX
                else -> null
            } ?: continue
            supported[level] = raw
        }
        if (supported.isEmpty()) return null
        return ThinkingLevel.entries.associateWith { supported[it] }
    }

    public suspend fun handleSessionUpdate(
        params: JsonObject,
        assembler: CliEventAssembler,
    ) {
        val update = params["update"] as? JsonObject ?: params
        val kind = update.str("sessionUpdate") ?: update.str("type") ?: return
        when (kind) {
            "agent_thought_chunk" -> {
                val text = extractContentText(update["content"]) ?: update.str("text")
                if (!text.isNullOrEmpty()) assembler.onThinkingDelta(text)
            }
            "agent_message_chunk" -> {
                val text = extractContentText(update["content"]) ?: update.str("text")
                if (!text.isNullOrEmpty()) assembler.onTextDelta(text)
            }
            "tool_call" -> {
                val id = update.str("toolCallId") ?: update.str("id") ?: return
                val title = update.str("title")
                val toolKind = update.str("kind")
                val rawName = update.str("name") ?: title ?: toolKind ?: "tool"
                val rawInput = (update["rawInput"] as? JsonObject)
                    ?: (update["args"] as? JsonObject)
                    ?: JsonObject(emptyMap())
                assembler.onToolStart(
                    callId = id,
                    rawName = rawName,
                    rawArgs = rawInput,
                    acpKind = toolKind,
                    title = title,
                )
                applyAcpToolStatus(id = id, update = update, assembler = assembler, emitPendingDelta = false)
            }
            "tool_call_update" -> {
                val id = update.str("toolCallId") ?: update.str("id") ?: return
                applyAcpToolStatus(id = id, update = update, assembler = assembler, emitPendingDelta = true)
            }
            "usage_update" -> {
                // Standard ACP `usage_update` carries point-in-time context occupancy (`used`, `size`).
                val used = update.lng("used") ?: update.lng("contextTokens") ?: update.lng("context_tokens")
                val size = extractContextWindow(update)
                if (used != null || size != null) {
                    assembler.updateContextOccupancy(contextTokens = used, contextWindow = size)
                }
                // Only update billing counters if explicit token breakdown fields are also present.
                val hasBillingFields = update["usage"] is JsonObject ||
                    update["inputTokens"] != null || update["input_tokens"] != null ||
                    update["outputTokens"] != null || update["output_tokens"] != null
                if (hasBillingFields) {
                    parseUsageFromPayload(update)?.let { assembler.updateUsage(it) }
                }
            }
        }
    }

    public fun extractContextWindow(obj: JsonObject?): Int? {
        if (obj == null) return null
        return obj.int("size")?.takeIf { it > 0 }
            ?: obj.int("contextWindow")?.takeIf { it > 0 }
            ?: obj.int("maxContextWindow")?.takeIf { it > 0 }
            ?: obj.int("context_window")?.takeIf { it > 0 }
            ?: obj.int("max_context_window")?.takeIf { it > 0 }
            ?: obj.int("modelContextWindow")?.takeIf { it > 0 }
            ?: obj.int("inputTokenLimit")?.takeIf { it > 0 }
    }

    public fun parseUsageFromPayload(payload: JsonObject?): Usage? {
        if (payload == null) return null
        val metaTurnUsage = ((payload["_meta"] as? JsonObject)
            ?.get("antigravity") as? JsonObject)
            ?.get("turnUsage") as? JsonObject
        val candidate = (payload["usage"] as? JsonObject)
            ?: metaTurnUsage
            ?: payload
        val rawInput = candidate.lng("inputTokens") ?: candidate.lng("input_tokens")
        val output = candidate.lng("outputTokens") ?: candidate.lng("output_tokens")
        val hasAnthropicCacheKeys = candidate["cache_read_input_tokens"] != null || candidate["cache_creation_input_tokens"] != null
        val cacheRead = candidate.lng("cachedReadTokens") ?: candidate.lng("cached_tokens") ?: candidate.lng("cache_read_input_tokens") ?: 0L
        val cacheWrite = candidate.lng("cachedWriteTokens") ?: candidate.lng("cache_creation_input_tokens") ?: 0L
        val reasoning = candidate.lng("thoughtTokens") ?: candidate.lng("reasoningOutputTokens") ?: candidate.lng("thinking_tokens")
        val explicitUsed = candidate.lng("used") ?: payload.lng("used")
        val explicitTotal = candidate.lng("totalTokens") ?: candidate.lng("total_tokens")
        val ctxWindow = extractContextWindow(candidate) ?: extractContextWindow(payload)
        if (rawInput == null && output == null && explicitTotal == null && explicitUsed == null) return null

        val inVal = rawInput ?: 0L
        val outVal = output ?: 0L
        // Determine whether rawInput already includes cacheRead (Google/AGY/OpenAI semantics) vs
        // excludes cacheRead (Anthropic semantics), matching pik-ai's uncached Usage.input invariant.
        val inputIsExclusive = when {
            cacheRead <= 0L && cacheWrite <= 0L -> true
            explicitTotal != null -> {
                val sumExclusive = inVal + outVal + cacheRead + cacheWrite
                val sumInclusive = inVal + outVal
                kotlin.math.abs(sumExclusive - explicitTotal) < kotlin.math.abs(sumInclusive - explicitTotal)
            }
            else -> hasAnthropicCacheKeys
        }
        val uncachedInput = if (inputIsExclusive) {
            inVal
        } else {
            val deductWrite = if (cacheWrite > 0L && explicitTotal != null && inVal >= cacheRead + cacheWrite && inVal + outVal == explicitTotal) {
                cacheWrite
            } else {
                0L
            }
            (inVal - cacheRead - deductWrite).coerceAtLeast(0L)
        }
        val computedTotal = explicitTotal
            ?: explicitUsed
            ?: if (inputIsExclusive) (inVal + outVal + cacheRead + cacheWrite) else (inVal + outVal)

        return Usage(
            input = uncachedInput,
            output = outVal,
            cacheRead = cacheRead,
            cacheWrite = cacheWrite,
            reasoning = reasoning,
            totalTokens = computedTotal,
            contextTokens = explicitUsed?.takeIf { it > 0L },
            contextWindow = ctxWindow,
        )
    }

    public fun parsePermissionRequest(providerId: String, params: JsonObject): Pair<CliApprovalRequest, List<ParsedAcpOption>> {
        val toolCall = params["toolCall"] as? JsonObject
        val callId = toolCall?.str("toolCallId") ?: params.str("toolCallId") ?: "perm"
        val title = toolCall?.str("title") ?: params.str("title") ?: "Agent requests permission"
        val kindStr = toolCall?.str("kind")?.lowercase()
        val rawInput = (toolCall?.get("rawInput") as? JsonObject) ?: JsonObject(emptyMap())

        val optionsRaw = params["options"] as? JsonArray ?: JsonArray(emptyList())
        val parsedOpts = optionsRaw.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val optId = o.str("optionId") ?: o.str("id") ?: return@mapNotNull null
            val label = o.str("name") ?: o.str("label") ?: optId
            val optKind = o.str("kind")?.lowercase().orEmpty()
            val effect = when (optKind) {
                "allow_once" -> CliApprovalRequest.Effect.ALLOW_ONCE
                "allow_always" -> CliApprovalRequest.Effect.ALLOW_SESSION
                "reject_always" -> CliApprovalRequest.Effect.DENY_ABORT
                else -> CliApprovalRequest.Effect.DENY_CONTINUE
            }
            ParsedAcpOption(optId, label, optKind, effect)
        }

        val reqKind = when (kindStr) {
            "execute" -> CliApprovalRequest.Kind.COMMAND
            "edit", "delete", "move" -> CliApprovalRequest.Kind.FILE_CHANGE
            else -> CliApprovalRequest.Kind.PERMISSION
        }

        val req = CliApprovalRequest(
            requestId = callId,
            providerId = providerId,
            kind = reqKind,
            title = title,
            detail = dev.pik.cli.util.formatJsonPreview(rawInput, 300),
            command = rawInput.str("command") ?: rawInput.str("CommandLine"),
            filePath = rawInput.str("path") ?: rawInput.str("TargetFile") ?: rawInput.str("file_path"),
            rawArguments = rawInput,
            options = parsedOpts.map { CliApprovalRequest.Option(it.optionId, it.label, it.effect) },
        )
        return req to parsedOpts
    }

    public data class ParsedAcpOption(
        val optionId: String,
        val label: String,
        val acpKind: String,
        val effect: CliApprovalRequest.Effect,
    )

    private fun buildMcpServersArray(servers: List<CliMcpServerSpec>): JsonArray = buildJsonArray {
        for (srv in servers) {
            add(buildJsonObject {
                put("name", srv.name)
                if (srv.transport == "stdio" && !srv.command.isNullOrBlank()) {
                    put("command", srv.command)
                    put("args", buildJsonArray { srv.args.forEach { add(JsonPrimitive(it)) } })
                    put(
                        "env",
                        buildJsonArray {
                            for ((k, v) in srv.env) {
                                add(buildJsonObject {
                                    put("name", k)
                                    put("value", v)
                                })
                            }
                        },
                    )
                } else if (!srv.url.isNullOrBlank()) {
                    put("type", "http")
                    put("url", srv.url)
                    put(
                        "headers",
                        buildJsonArray {
                            for ((k, v) in srv.headers) {
                                add(buildJsonObject {
                                    put("name", k)
                                    put("value", v)
                                })
                            }
                        },
                    )
                }
            })
        }
    }

    private fun extractContentText(el: JsonElement?): String? = when (el) {
        null -> null
        is JsonPrimitive -> el.contentOrNull
        is JsonObject -> el.str("text") ?: extractContentText(el["content"])
        is JsonArray -> el.mapNotNull(::extractContentText).joinToString("").takeIf { it.isNotEmpty() }
    }

    private suspend fun applyAcpToolStatus(
        id: String,
        update: JsonObject,
        assembler: CliEventAssembler,
        emitPendingDelta: Boolean,
    ) {
        val status = update.str("status")?.lowercase()
        val (diff, firstChangedLine) = extractDiffFromAcpContent(update["content"])
        val outputText = extractOutputFromAcpUpdate(update)
        val isShell = assembler.isShellTool(id)
        val exitCode = extractExitCodeFromAcpUpdate(update, outputText, isShell)
        when (status) {
            "completed" -> {
                val failedByExit = isShell && exitCode != null && exitCode != 0
                assembler.onToolEnd(
                    callId = id,
                    output = outputText,
                    isError = failedByExit,
                    exitCode = exitCode,
                    diff = diff,
                    firstChangedLine = firstChangedLine,
                )
            }
            "failed", "error", "cancelled", "rejected" -> {
                assembler.onToolEnd(
                    callId = id,
                    output = outputText.ifBlank { status },
                    isError = true,
                    exitCode = exitCode,
                    diff = diff,
                    firstChangedLine = firstChangedLine,
                )
            }
            else -> {
                if (emitPendingDelta && (outputText.isNotEmpty() || !diff.isNullOrBlank())) {
                    assembler.onToolUpdate(
                        callId = id,
                        outputDelta = outputText,
                        diff = diff,
                        firstChangedLine = firstChangedLine,
                    )
                }
            }
        }
    }

    /**
     * Parses a command exit code from explicit ACP fields or AGY's `run_command` header
     * (`Command exited with code N.`) before `Command output:`.
     */
    public fun extractExitCodeFromShellOutput(outputText: String): Int? {
        if (outputText.isEmpty()) return null
        val prefix = "Command exited with code "
        var pos = 0
        val len = outputText.length
        var linesChecked = 0
        while (pos < len && linesChecked < 10) {
            val nl = outputText.indexOf('\n', pos)
            val rawEnd = if (nl < 0) len else nl
            val end = if (rawEnd > pos && outputText[rawEnd - 1] == '\r') rawEnd - 1 else rawEnd
            val line = outputText.substring(pos, end).trim()
            if (line == "Command output:") break
            if (line.startsWith(prefix)) {
                val numPart = line.removePrefix(prefix).trimEnd('.').trim()
                return numPart.toIntOrNull()
            }
            linesChecked++
            if (nl < 0) break
            pos = nl + 1
        }
        return null
    }

    private fun extractExitCodeFromAcpUpdate(
        update: JsonObject,
        outputText: String,
        isShell: Boolean,
    ): Int? {
        update.int("exitCode")?.let { return it }
        update.int("exit_code")?.let { return it }
        (update["rawOutput"] as? JsonObject)?.let { rawOut ->
            rawOut.int("exitCode")?.let { return it }
            rawOut.int("exit_code")?.let { return it }
        }
        if (isShell) {
            return extractExitCodeFromShellOutput(outputText)
        }
        return null
    }

    private fun extractDiffFromAcpContent(el: JsonElement?): Pair<String?, Int?> {
        val arr = el as? JsonArray ?: return null to null
        for (item in arr) {
            val obj = item as? JsonObject ?: continue
            if (obj.str("type") == "diff") {
                val oldText = obj.str("oldText").orEmpty()
                val newText = obj.str("newText").orEmpty()
                val (diff, firstLine) = CliToolNormalizer.computeUnifiedDiff(oldText, newText)
                return diff.takeIf { it.isNotBlank() } to firstLine
            }
        }
        return null to null
    }

    private fun extractOutputFromAcpUpdate(update: JsonObject): String {
        update.str("output")?.takeIf { it.isNotEmpty() }?.let { return it }
        val rawOut = update["rawOutput"]
        if (rawOut is JsonPrimitive && rawOut.isString) return rawOut.content
        if (rawOut is JsonObject) {
            rawOut.str("output")?.let { return it }
            rawOut.str("text")?.let { return it }
            rawOut.str("stdout")?.let { return it }
        }
        val content = update["content"]
        if (content is JsonArray) {
            val texts = content.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                when (obj.str("type")) {
                    "content" -> extractContentText(obj["content"])
                    "text" -> obj.str("text")
                    "diff" -> obj.str("path")?.let { "Updated $it" }
                    else -> null
                }
            }
            if (texts.isNotEmpty()) return texts.joinToString("\n")
        }
        return ""
    }

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
    private fun JsonObject.lng(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull
}
