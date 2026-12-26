package dev.pi.cli.driver

import dev.pi.ai.model.ImageContent
import dev.pi.ai.model.StopReason
import dev.pi.ai.model.Usage
import dev.pi.cli.normalize.CliEventAssembler
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Standard Agent Client Protocol (ACP) JSON-RPC 2.0 payload builders and `session/update` parser.
 */
public object AcpProtocol {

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
    ): JsonObject = buildJsonObject {
        put("cwd", cwd)
        put("mcpServers", buildMcpServersArray(mcpServers))
    }

    public fun buildSessionLoadParams(
        sessionId: String,
        cwd: String,
        mcpServers: List<CliMcpServerSpec>,
    ): JsonObject = buildJsonObject {
        put("sessionId", sessionId)
        put("cwd", cwd)
        put("mcpServers", buildMcpServersArray(mcpServers))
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
        return (caps["loadSession"] as? JsonPrimitive)?.booleanOrNull == true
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
                val rawInput = (update["rawInput"] as? JsonObject) ?: JsonObject(emptyMap())
                assembler.onToolStart(
                    callId = id,
                    rawName = rawName,
                    rawArgs = rawInput,
                    acpKind = toolKind,
                    title = title,
                )
            }
            "tool_call_update" -> {
                val id = update.str("toolCallId") ?: update.str("id") ?: return
                val status = update.str("status")?.lowercase()
                val diff = extractDiffFromAcpContent(update["content"])
                val outputText = extractOutputFromAcpUpdate(update)
                when (status) {
                    "completed" -> assembler.onToolEnd(callId = id, output = outputText, isError = false, diff = diff)
                    "failed", "error", "cancelled", "rejected" ->
                        assembler.onToolEnd(callId = id, output = outputText.ifBlank { status }, isError = true, diff = diff)
                    else -> {
                        if (outputText.isNotEmpty() || !diff.isNullOrBlank()) {
                            assembler.onToolUpdate(callId = id, outputDelta = outputText, diff = diff)
                        }
                    }
                }
            }
            "usage_update" -> {
                parseUsageFromPayload(update)?.let { assembler.updateUsage(it) }
            }
        }
    }

    public fun parseUsageFromPayload(payload: JsonObject?): Usage? {
        if (payload == null) return null
        val metaTurnUsage = ((payload["_meta"] as? JsonObject)
            ?.get("antigravity") as? JsonObject)
            ?.get("turnUsage") as? JsonObject
        val candidate = (payload["usage"] as? JsonObject)
            ?: metaTurnUsage
            ?: payload
        val input = candidate.lng("inputTokens") ?: candidate.lng("input_tokens")
        val output = candidate.lng("outputTokens") ?: candidate.lng("output_tokens")
        val cacheRead = candidate.lng("cachedReadTokens") ?: candidate.lng("cache_read_input_tokens") ?: 0L
        val cacheWrite = candidate.lng("cachedWriteTokens") ?: candidate.lng("cache_creation_input_tokens") ?: 0L
        val reasoning = candidate.lng("thoughtTokens") ?: candidate.lng("reasoningOutputTokens")
        val total = candidate.lng("totalTokens") ?: candidate.lng("used")
        if (input == null && output == null && total == null) return null
        val inVal = input ?: 0L
        val outVal = output ?: 0L
        return Usage(
            input = inVal,
            output = outVal,
            cacheRead = cacheRead,
            cacheWrite = cacheWrite,
            reasoning = reasoning,
            totalTokens = total ?: (inVal + outVal),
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
            detail = rawInput.toString().take(300),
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

    private fun extractDiffFromAcpContent(el: JsonElement?): String? {
        val arr = el as? JsonArray ?: return null
        for (item in arr) {
            val obj = item as? JsonObject ?: continue
            if (obj.str("type") == "diff") {
                val oldText = obj.str("oldText").orEmpty()
                val newText = obj.str("newText").orEmpty()
                val sb = StringBuilder()
                sb.append("@@ -1 +1 @@\n")
                if (oldText.isNotEmpty()) for (l in oldText.lines()) sb.append('-').append(l).append('\n')
                if (newText.isNotEmpty()) for (l in newText.lines()) sb.append('+').append(l).append('\n')
                return sb.toString().trimEnd()
            }
        }
        return null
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
    private fun JsonObject.lng(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull
}
