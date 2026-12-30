package dev.pi.coding.loop

import dev.pi.agent.AgentTool
import dev.pi.agent.AgentToolResult
import dev.pi.agent.BeforeToolCallResult
import dev.pi.ai.model.AssistantMessage
import dev.pi.ai.model.PiAiJson
import dev.pi.ai.model.StopReason
import dev.pi.ai.model.TextContent
import dev.pi.coding.extensions.PiExtension
import dev.pi.coding.extensions.PiExtensionApi
import dev.pi.coding.platform.FileSystem
import dev.pi.coding.platform.ProcessExecutor
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.concurrent.Volatile

private val BLOCKED_READONLY_TOOLS: Set<String> = setOf("write", "edit", "bash", "powershell")

@Serializable
public data class StructuredLoopSignal(
    val verdict: String = "CONTINUE",
    val summary: String = "",
    val done: Boolean = false,
    val nextFocus: String? = null,
    val blackboardWrites: Map<String, String> = emptyMap(),
    val mailChannel: String? = null,
    val mailMessage: String? = null,
)

/**
 * Per-session extension injected into loop child [dev.pi.coding.runtime.AgentSession]s:
 * - Registers `loop_handoff` (returns `AgentToolResult(terminate = true)` for zero-extra-roundtrip early exit)
 * - Registers `loop_read_blackboard` for on-demand read-only blackboard inspection
 * - Enforces runtime write-tool blocking when [readOnly] is true (defense in depth)
 */
public class LoopSessionExtension(
    private val readOnly: Boolean,
    blackboardReader: () -> Map<String, BlackboardEntry>,
) : PiExtension {
    override val name: String = "pi-loop-session"
    override val description: String = "Loop control tools (loop_handoff, loop_read_blackboard) and read-only guard"

    @Volatile
    private var currentStepRunId: String = ""

    @Volatile
    private var currentBlackboardReader: () -> Map<String, BlackboardEntry> = blackboardReader

    @Volatile
    private var capturedSignal: StructuredLoopSignal? = null

    public fun resetForStep(
        stepRunId: String,
        blackboardReader: () -> Map<String, BlackboardEntry>,
    ) {
        currentStepRunId = stepRunId
        currentBlackboardReader = blackboardReader
        capturedSignal = null
    }

    public fun consumeCapturedSignal(): StructuredLoopSignal? = capturedSignal

    override fun register(api: PiExtensionApi) {
        api.registerTool(LoopHandoffTool())
        api.registerTool(LoopReadBlackboardTool())
        if (readOnly) {
            api.onBeforeToolCall { ctx ->
                if (ctx.toolCall.name.lowercase() in BLOCKED_READONLY_TOOLS) {
                    BeforeToolCallResult(
                        block = true,
                        reason = "Tool '${ctx.toolCall.name}' is blocked because this loop role is read-only.",
                    )
                } else {
                    null
                }
            }
        }
    }

    private inner class LoopHandoffTool : AgentTool {
        override val name: String = "loop_handoff"
        override val description: String =
            "Report structured step completion for the current loop iteration and hand off to the next step/session."
        override val parameters: JsonObject = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("verdict") {
                    put("type", "string")
                    put("description", "Outcome tag such as CONTINUE, DONE, APPROVED, REVISE, REJECT, READY_FOR_QA, BLOCKED.")
                }
                putJsonObject("summary") {
                    put("type", "string")
                    put("description", "Concise factual summary of work done and current state for the next session.")
                }
                putJsonObject("done") {
                    put("type", "boolean")
                    put("description", "Set true when the step's goal is completely finished.")
                }
                putJsonObject("next_focus") {
                    put("type", "string")
                    put("description", "Optional concrete next action for the following step.")
                }
                putJsonObject("blackboard_writes") {
                    put("type", "object")
                    put("description", "Optional key-value string map to publish to the shared loop blackboard.")
                }
                putJsonObject("mail_channel") {
                    put("type", "string")
                    put("description", "Optional mailbox channel name to publish a message to another track.")
                }
                putJsonObject("mail_message") {
                    put("type", "string")
                    put("description", "Optional message body to post to mail_channel.")
                }
            }
            put("required", buildJsonArray { add(JsonPrimitive("summary")) })
        }

        override suspend fun execute(
            toolCallId: String,
            params: JsonObject,
            onUpdate: suspend (AgentToolResult) -> Unit,
        ): AgentToolResult {
            val done = (params["done"] as? JsonPrimitive)?.booleanOrNull ?: false
            val rawVerdict = (params["verdict"] as? JsonPrimitive)?.contentOrNull?.trim()
                ?.takeIf { it.isNotEmpty() }
            val verdict = rawVerdict ?: if (done) "DONE" else "CONTINUE"
            val summary = (params["summary"] as? JsonPrimitive)?.contentOrNull.orEmpty().trim()
            val nextFocus = (params["next_focus"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                ?: (params["nextFocus"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            val bbWrites = LinkedHashMap<String, String>()
            val bbObj = (params["blackboard_writes"] ?: params["blackboardWrites"]) as? JsonObject
            if (bbObj != null) {
                for ((k, v) in bbObj) {
                    bbWrites[k] = (v as? JsonPrimitive)?.contentOrNull ?: v.toString()
                }
            }
            val mailChannel = (params["mail_channel"] ?: params["mailChannel"])
                ?.let { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { s -> s.isNotEmpty() } }
            val mailMessage = (params["mail_message"] ?: params["mailMessage"])
                ?.let { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { s -> s.isNotEmpty() } }

            capturedSignal = StructuredLoopSignal(
                verdict = verdict,
                summary = summary,
                done = done || verdict.equals("DONE", ignoreCase = true) || verdict.equals("APPROVED", ignoreCase = true),
                nextFocus = nextFocus,
                blackboardWrites = bbWrites,
                mailChannel = mailChannel,
                mailMessage = mailMessage,
            )
            return AgentToolResult(
                content = listOf(TextContent("Recorded loop handoff (verdict=$verdict, stepRunId=$currentStepRunId).")),
                terminate = true,
            )
        }
    }

    private inner class LoopReadBlackboardTool : AgentTool {
        override val name: String = "loop_read_blackboard"
        override val description: String = "Read current key-value entries from the shared loop blackboard."
        override val parameters: JsonObject = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("keys") {
                    put("type", "array")
                    putJsonObject("items") { put("type", "string") }
                    put("description", "Optional list of blackboard keys to filter; omit to read all entries.")
                }
            }
        }

        override suspend fun execute(
            toolCallId: String,
            params: JsonObject,
            onUpdate: suspend (AgentToolResult) -> Unit,
        ): AgentToolResult {
            val all = currentBlackboardReader()
            val filterKeys = (params["keys"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                ?.toSet()
            val selected = if (filterKeys.isNullOrEmpty()) all else all.filterKeys { it in filterKeys }
            val text = if (selected.isEmpty()) {
                "(blackboard is empty)"
            } else {
                selected.values.joinToString("\n") { e ->
                    "${e.key} (v${e.version}, by ${e.updatedByTrack}/${e.updatedByRole}): ${e.value}"
                }
            }
            return AgentToolResult(content = listOf(TextContent(text)))
        }
    }
}

/**
 * 4-tier StepOutcome extraction pipeline supporting both local HTTP/SDK models and external CLI backends
 * (`executesToolsExternally == true`) including read-only PLAN roles.
 */
public object LoopOutcomeExtractor {
    private const val RESULT_OPEN_TAG: String = "<pi_loop_result>"
    private const val RESULT_CLOSE_TAG: String = "</pi_loop_result>"
    private const val MAX_FALLBACK_SUMMARY_CHARS: Int = 4_000
    public const val MAX_HANDOFF_FILE_BYTES: Long = 1L * 1024L * 1024L

    public fun extract(
        step: LoopNode.Step,
        capturedToolSignal: StructuredLoopSignal?,
        lastAssistant: AssistantMessage?,
        handoffFilePath: String?,
        fs: FileSystem,
    ): StepOutcome {
        val assistantText = lastAssistant?.content
            ?.filterIsInstance<TextContent>()
            ?.joinToString("\n") { it.text }
            .orEmpty()
            .trim()

        // Hard error / abort check before fallback
        if (lastAssistant != null && (lastAssistant.stopReason == StopReason.ERROR || lastAssistant.stopReason == StopReason.ABORTED)) {
            if (capturedToolSignal == null) {
                return StepOutcome(
                    verdict = if (lastAssistant.stopReason == StopReason.ABORTED) "ABORTED" else "ERROR",
                    summary = lastAssistant.errorMessage ?: assistantText.takeLast(1000),
                    done = false,
                    source = "stop_reason",
                    failed = true,
                    errorMessage = lastAssistant.errorMessage ?: "Model stopped with ${lastAssistant.stopReason}",
                )
            }
        }

        // Tier 1: Built-in `loop_handoff` tool capture (local models)
        if (capturedToolSignal != null) {
            return signalToOutcome(step, capturedToolSignal, source = "tool:loop_handoff")
        }

        // Tier 2: External CLI contract JSON file `<runDir>/handoffs/<stepRunId>.json`
        val rawHandoffFile = readBoundedHandoffFile(handoffFilePath, fs)
        if (rawHandoffFile != null) {
            val parsed = parseSignalJson(rawHandoffFile)
            if (parsed != null) {
                return signalToOutcome(step, parsed, source = "file:handoff")
            }
        }

        // Tier 3: Trailing `<pi_loop_result>{...}</pi_loop_result>` block (read-only CLI / zero-tool models)
        val parsedBlock = extractTrailingResultBlock(assistantText)
        if (parsedBlock != null) {
            return signalToOutcome(step, parsedBlock, source = "tag:pi_loop_result")
        }

        // Tier 4: Natural completion fallback
        val boundedSummary = if (assistantText.length > MAX_FALLBACK_SUMMARY_CHARS) {
            "...(truncated)\n" + assistantText.takeLast(MAX_FALLBACK_SUMMARY_CHARS)
        } else {
            assistantText
        }
        val writes = buildMap {
            if (!step.writeSlot.isNullOrBlank() && boundedSummary.isNotBlank()) {
                put(step.writeSlot, boundedSummary)
            }
        }
        val mails = buildList {
            if (!step.publishToMailbox.isNullOrBlank() && boundedSummary.isNotBlank()) {
                add(OutgoingMail(channel = step.publishToMailbox, body = boundedSummary))
            }
        }
        return StepOutcome(
            verdict = "CONTINUE",
            summary = boundedSummary,
            done = false,
            source = "fallback",
            failed = false,
            blackboardWrites = writes,
            outgoingMails = mails,
        )
    }

    public suspend fun runVerifier(
        verifier: StepVerifierSpec,
        effectiveCwd: String,
        outcome: StepOutcome,
        processExecutor: ProcessExecutor,
    ): StepOutcome {
        if (outcome.failed) return outcome
        if (verifier.runOnlyOnVerdicts.isNotEmpty() &&
            verifier.runOnlyOnVerdicts.none { it.equals(outcome.verdict, ignoreCase = true) }
        ) {
            return outcome
        }
        val res = try {
            processExecutor.executeWithSpill(
                command = verifier.command,
                cwd = effectiveCwd,
                timeoutMs = verifier.timeoutMs,
                maxTailBytes = verifier.maxOutputChars.coerceAtLeast(1024),
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            return outcome.copy(
                verdict = if (outcome.verdict.equals("DONE", true) || outcome.verdict.equals("APPROVED", true)) "REVISE" else outcome.verdict,
                done = false,
                verifierPassed = false,
                verifierOutput = "Verifier execution error: ${t.message ?: t}",
            )
        }
        val passed = !res.timedOut && !res.cancelled && res.exitCode == 0
        val tail = res.output.trim().let { out ->
            if (out.length > verifier.maxOutputChars) out.takeLast(verifier.maxOutputChars) else out
        }
        return if (passed) {
            outcome.copy(verifierPassed = true, verifierOutput = tail)
        } else {
            // Verifier failure vetoes DONE / APPROVED claims so the loop fixes the failure first
            val downgradedVerdict = if (outcome.verdict.equals("DONE", true) || outcome.verdict.equals("APPROVED", true)) {
                "REVISE"
            } else {
                outcome.verdict
            }
            outcome.copy(
                verdict = downgradedVerdict,
                done = false,
                verifierPassed = false,
                verifierOutput = buildString {
                    if (res.timedOut) appendLine("[VERIFIER TIMED OUT after ${verifier.timeoutMs}ms]")
                    else appendLine("[VERIFIER FAILED exit=${res.exitCode}]")
                    if (tail.isNotEmpty()) append(tail)
                }.trim(),
            )
        }
    }

    internal fun readBoundedHandoffFile(handoffFilePath: String?, fs: FileSystem, deleteAfterRead: Boolean = true): String? {
        if (handoffFilePath.isNullOrBlank() || !fs.exists(handoffFilePath) || !fs.isFile(handoffFilePath)) return null
        val size = runCatching { fs.fileSize(handoffFilePath) }.getOrDefault(-1L)
        val raw = if (size > MAX_HANDOFF_FILE_BYTES) {
            null
        } else {
            runCatching { fs.readText(handoffFilePath).removePrefix("\uFEFF").trim() }.getOrNull()?.takeIf { it.isNotEmpty() }
        }
        if (deleteAfterRead) {
            runCatching { fs.delete(handoffFilePath) }
        }
        return raw
    }

    /**
     * Strips the trailing `<pi_loop_result>...</pi_loop_result>` envelope from an assistant message
     * so persisted step reports contain clean human/agent-readable Markdown.
     */
    public fun stripTrailingResultBlock(text: String): String {
        if (text.isEmpty()) return ""
        val closeIdx = text.lastIndexOf(RESULT_CLOSE_TAG)
        if (closeIdx < 0) return text.trim()
        val openIdx = text.lastIndexOf(RESULT_OPEN_TAG, startIndex = closeIdx)
        if (openIdx < 0) return text.trim()
        val before = text.substring(0, openIdx).trimEnd()
        val after = text.substring(closeIdx + RESULT_CLOSE_TAG.length).trimStart()
        return when {
            before.isEmpty() -> after.trim()
            after.isEmpty() -> before.trim()
            else -> "$before\n\n$after".trim()
        }
    }

    public fun shouldPersistStepReport(
        outcome: StepOutcome,
        cleanAssistantText: String,
    ): Boolean {
        if (cleanAssistantText.isNotBlank() && cleanAssistantText != outcome.summary) return true
        if (outcome.summary.length > 500) return true
        if (!outcome.nextFocus.isNullOrBlank()) return true
        if (outcome.blackboardWrites.isNotEmpty()) return true
        if (!outcome.verifierOutput.isNullOrBlank()) return true
        return false
    }

    public fun buildStepReportMarkdown(
        stepRunId: String,
        trackId: String,
        stepId: String,
        roleId: String,
        iteration: Int,
        outcome: StepOutcome,
        cleanAssistantText: String,
        sessionFile: String?,
        partialAttemptNote: String? = null,
    ): String = buildString(maxOf(1024, outcome.summary.length + cleanAssistantText.length + 512)) {
        appendLine("# Loop Step Report: `$stepId` (#$iteration)")
        appendLine()
        appendLine("- stepRunId: `$stepRunId`")
        appendLine("- trackId: `$trackId`")
        appendLine("- roleId: `$roleId`")
        appendLine("- verdict: `${outcome.verdict}` (done=${outcome.done}, failed=${outcome.failed}, source=${outcome.source})")
        if (!sessionFile.isNullOrBlank()) {
            appendLine("- sessionFile: `$sessionFile`")
        }
        if (!partialAttemptNote.isNullOrBlank()) {
            appendLine("- statusNote: $partialAttemptNote")
        }
        if (outcome.summary.isNotBlank()) {
            appendLine()
            appendLine("## Summary")
            appendLine()
            appendLine(outcome.summary)
        }
        if (!outcome.nextFocus.isNullOrBlank()) {
            appendLine()
            appendLine("## Next Focus")
            appendLine()
            appendLine(outcome.nextFocus)
        }
        if (outcome.blackboardWrites.isNotEmpty()) {
            appendLine()
            appendLine("## Blackboard Writes")
            appendLine()
            for ((k, v) in outcome.blackboardWrites) {
                appendLine("### `$k`")
                appendLine()
                appendLine(v)
                appendLine()
            }
        }
        if (!outcome.verifierOutput.isNullOrBlank()) {
            appendLine()
            appendLine("## Verifier Output (passed=${outcome.verifierPassed})")
            appendLine()
            appendLine("```text")
            appendLine(outcome.verifierOutput)
            appendLine("```")
        }
        if (cleanAssistantText.isNotBlank() && cleanAssistantText != outcome.summary) {
            appendLine()
            appendLine("## Full Assistant Output")
            appendLine()
            appendLine(cleanAssistantText)
        }
    }

    internal fun extractTrailingResultBlock(text: String): StructuredLoopSignal? {
        if (text.isEmpty()) return null
        val closeIdx = text.lastIndexOf(RESULT_CLOSE_TAG)
        if (closeIdx < 0) return null
        val openIdx = text.lastIndexOf(RESULT_OPEN_TAG, startIndex = closeIdx)
        if (openIdx < 0) return null
        val inner = text.substring(openIdx + RESULT_OPEN_TAG.length, closeIdx).trim()
        return parseSignalJson(inner)
    }

    private fun parseSignalJson(raw: String): StructuredLoopSignal? {
        if (raw.isBlank()) return null
        // Try strict serialization first, then flexible snake_case fallback
        runCatching { PiAiJson.decodeFromString(StructuredLoopSignal.serializer(), raw) }.getOrNull()?.let { return it }
        val obj = runCatching { PiAiJson.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return null
        val done = (obj["done"] as? JsonPrimitive)?.booleanOrNull ?: false
        val verdict = (obj["verdict"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            ?: if (done) "DONE" else "CONTINUE"
        val summary = (obj["summary"] as? JsonPrimitive)?.contentOrNull.orEmpty().trim()
        val nextFocus = ((obj["nextFocus"] ?: obj["next_focus"]) as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        val bbWrites = LinkedHashMap<String, String>()
        val bbObj = (obj["blackboardWrites"] ?: obj["blackboard_writes"]) as? JsonObject
        if (bbObj != null) {
            for ((k, v) in bbObj) {
                bbWrites[k] = (v as? JsonPrimitive)?.contentOrNull ?: v.toString()
            }
        }
        val mailChannel = ((obj["mailChannel"] ?: obj["mail_channel"]) as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        val mailMessage = ((obj["mailMessage"] ?: obj["mail_message"]) as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        return StructuredLoopSignal(
            verdict = verdict,
            summary = summary,
            done = done || verdict.equals("DONE", true) || verdict.equals("APPROVED", true),
            nextFocus = nextFocus,
            blackboardWrites = bbWrites,
            mailChannel = mailChannel,
            mailMessage = mailMessage,
        )
    }

    private fun signalToOutcome(
        step: LoopNode.Step,
        signal: StructuredLoopSignal,
        source: String,
    ): StepOutcome {
        val writes = LinkedHashMap<String, String>(signal.blackboardWrites)
        if (!step.writeSlot.isNullOrBlank() && step.writeSlot !in writes && signal.summary.isNotBlank()) {
            writes[step.writeSlot] = signal.summary
        }
        val mails = mutableListOf<OutgoingMail>()
        if (!signal.mailChannel.isNullOrBlank() && !signal.mailMessage.isNullOrBlank()) {
            mails += OutgoingMail(channel = signal.mailChannel, body = signal.mailMessage)
        } else if (!step.publishToMailbox.isNullOrBlank() && signal.summary.isNotBlank()) {
            mails += OutgoingMail(channel = step.publishToMailbox, body = signal.summary)
        }
        return StepOutcome(
            verdict = signal.verdict,
            summary = signal.summary,
            done = signal.done,
            nextFocus = signal.nextFocus,
            source = source,
            failed = false,
            blackboardWrites = writes,
            outgoingMails = mails,
        )
    }
}
