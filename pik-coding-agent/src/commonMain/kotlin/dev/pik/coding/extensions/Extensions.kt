package dev.pik.coding.extensions

import dev.pik.agent.AfterToolCallContext
import dev.pik.agent.AfterToolCallResult
import dev.pik.agent.AgentMessage
import dev.pik.agent.AgentTool
import dev.pik.agent.BeforeToolCallContext
import dev.pik.agent.BeforeToolCallResult
import dev.pik.ai.model.ContentBlock
import dev.pik.ai.model.ImageContent
import dev.pik.ai.model.TextContent
import dev.pik.coding.runtime.AgentSession
import dev.pik.coding.runtime.AgentSessionEvent
import dev.pik.coding.session.SessionEntry
import kotlinx.serialization.json.JsonElement

/**
 * Action returned by a [PikExtensionApi.onInput] hook.
 */
public enum class InputHookAction {
    /** Continue normal prompt/command processing unchanged. */
    CONTINUE,

    /** Replace the input text and/or images and continue through remaining hooks. */
    TRANSFORM,

    /** Input was fully handled by the extension; do not send to the agent. */
    HANDLED,
}

public data class InputHookContext(
    val text: String,
    val images: List<ImageContent> = emptyList(),
    val source: String = "prompt",
    val ui: ExtensionUiContext = NoOpExtensionUiContext,
)

public data class InputHookResult(
    val action: InputHookAction = InputHookAction.CONTINUE,
    val text: String? = null,
    val images: List<ImageContent>? = null,
    val message: String? = null,
)

public data class BeforeCompactContext(
    val branchEntries: List<SessionEntry>,
    val customInstructions: String?,
    val reason: String,
    val ui: ExtensionUiContext = NoOpExtensionUiContext,
)

public data class BeforeCompactResult(
    val cancel: Boolean = false,
    val customSummary: String? = null,
    val customInstructions: String? = null,
    val details: JsonElement? = null,
)

public data class BeforeTreeNavigateContext(
    val oldLeafId: String?,
    val targetId: String?,
    val summarize: Boolean,
    val customInstructions: String?,
    val ui: ExtensionUiContext = NoOpExtensionUiContext,
)

public data class BeforeTreeNavigateResult(
    val cancel: Boolean = false,
    val summarize: Boolean? = null,
    val customSummary: String? = null,
    val customInstructions: String? = null,
    val details: JsonElement? = null,
)

/**
 * Notification severity level for [ExtensionUiContext.notify].
 */
public enum class ExtensionUiNotifyLevel {
    INFO,
    WARNING,
    ERROR,
}

/**
 * Interactive UI bridge exposed to extensions, hooks, and tools via [ExtensionContext.ui] and
 * [AgentSession.uiContext]. Implemented by JSONL `extension_ui_request`/`extension_ui_response`
 * in [dev.pik.coding.modes.runRpcMode], interactive modals in [dev.pik.coding.modes.interactive.InteractiveMode],
 * and [NoOpExtensionUiContext] in headless/print modes.
 */
public interface ExtensionUiContext {
    public val hasUi: Boolean get() = false

    public suspend fun select(
        title: String,
        options: List<String>,
        timeoutMs: Long? = null,
    ): String? = null

    public suspend fun confirm(
        title: String,
        message: String,
        timeoutMs: Long? = null,
    ): Boolean = false

    public suspend fun input(
        title: String,
        placeholder: String? = null,
        timeoutMs: Long? = null,
    ): String? = null

    public suspend fun editor(
        title: String,
        prefill: String? = null,
    ): String? = null

    public fun notify(
        message: String,
        level: ExtensionUiNotifyLevel = ExtensionUiNotifyLevel.INFO,
    ) {}

    public fun setStatus(key: String, text: String?) {}
    public fun setWidget(key: String, lines: List<String>?) {}
    public fun setTitle(title: String) {}
    public fun setEditorText(text: String) {}
}

/**
 * Default no-op [ExtensionUiContext] for headless/print/non-interactive sessions.
 */
public object NoOpExtensionUiContext : ExtensionUiContext

/**
 * Runtime context passed to [ExtensionCommand] handlers.
 */
public class ExtensionContext(
    public val session: AgentSession,
    public val cwd: String = session.cwd,
) {
    /** Active interactive or RPC UI bridge for dialogs, notifications, status, and editor updates. */
    public val ui: ExtensionUiContext get() = session.uiContext

    /** Appends an opaque extension state entry to the active session JSONL log. */
    public fun appendCustomEntry(customType: String, data: JsonElement? = null): String =
        session.appendCustomEntry(customType, data)

    /** Appends a custom message visible in the transcript/LLM context according to [display]. */
    public fun sendCustomMessage(
        customType: String,
        content: List<ContentBlock>,
        display: Boolean = true,
        details: JsonElement? = null,
    ): String = session.sendCustomMessage(customType, content, display, details)

    /** Convenience overload for plain text custom messages. */
    public fun sendCustomMessage(
        customType: String,
        text: String,
        display: Boolean = true,
        details: JsonElement? = null,
    ): String = sendCustomMessage(customType, listOf(TextContent(text)), display, details)
}

public data class ExtensionCommand(
    val name: String,
    val description: String = "",
    val handler: suspend (args: String, ctx: ExtensionContext) -> String?,
)

/**
 * Registration API handed to each [PikExtension] during session construction.
 * Mirrors TS `@earendil-works/pik-coding-agent` extension hooks with strongly-typed KMP handlers.
 */
public interface PikExtensionApi {
    public fun registerTool(tool: AgentTool)
    public fun registerCommand(command: ExtensionCommand)
    public fun onBeforeToolCall(handler: suspend (BeforeToolCallContext) -> BeforeToolCallResult?)
    public fun onAfterToolCall(handler: suspend (AfterToolCallContext) -> AfterToolCallResult?)
    public fun onTransformContext(handler: suspend (List<AgentMessage>) -> List<AgentMessage>)
    public fun onInput(handler: suspend (InputHookContext) -> InputHookResult?)
    public fun onBeforeCompact(handler: suspend (BeforeCompactContext) -> BeforeCompactResult?)
    public fun onBeforeTreeNavigate(handler: suspend (BeforeTreeNavigateContext) -> BeforeTreeNavigateResult?)
    public fun onSessionEvent(handler: suspend (AgentSessionEvent) -> Unit)
}

/**
 * First-class Pik extension interface for adding custom tools, slash commands, and lifecycle hooks.
 */
public interface PikExtension {
    public val name: String
    public val version: String get() = "1.0.0"
    public val description: String get() = ""

    public fun register(api: PikExtensionApi)
}

public data class LoadedExtensionInfo(
    val name: String,
    val version: String,
    val description: String,
    val toolNames: List<String>,
    val commandNames: List<String>,
)

/**
 * Composes zero or more [PikExtension]s into deterministic tool, command, and hook chains.
 */
public class ExtensionRegistry private constructor(
    public val loadedExtensions: List<LoadedExtensionInfo>,
    public val tools: List<AgentTool>,
    private val commandsByName: Map<String, ExtensionCommand>,
    private val beforeToolCallHandlers: List<suspend (BeforeToolCallContext) -> BeforeToolCallResult?>,
    private val afterToolCallHandlers: List<suspend (AfterToolCallContext) -> AfterToolCallResult?>,
    private val transformContextHandlers: List<suspend (List<AgentMessage>) -> List<AgentMessage>>,
    private val inputHandlers: List<suspend (InputHookContext) -> InputHookResult?>,
    private val beforeCompactHandlers: List<suspend (BeforeCompactContext) -> BeforeCompactResult?>,
    private val beforeTreeNavigateHandlers: List<suspend (BeforeTreeNavigateContext) -> BeforeTreeNavigateResult?>,
    public val sessionEventHandlers: List<suspend (AgentSessionEvent) -> Unit>,
) {
    public val commands: List<ExtensionCommand> get() = commandsByName.values.toList()
    public val hasBeforeToolCall: Boolean get() = beforeToolCallHandlers.isNotEmpty()
    public val hasAfterToolCall: Boolean get() = afterToolCallHandlers.isNotEmpty()
    public val hasTransformContext: Boolean get() = transformContextHandlers.isNotEmpty()
    public val hasInputHooks: Boolean get() = inputHandlers.isNotEmpty()
    public val hasBeforeCompactHooks: Boolean get() = beforeCompactHandlers.isNotEmpty()
    public val hasBeforeTreeNavigateHooks: Boolean get() = beforeTreeNavigateHandlers.isNotEmpty()

    public fun getCommand(name: String): ExtensionCommand? =
        commandsByName[name.removePrefix("/").trim().lowercase()]

    public suspend fun runBeforeToolCall(ctx: BeforeToolCallContext): BeforeToolCallResult? {
        for (handler in beforeToolCallHandlers) {
            val res = handler(ctx) ?: continue
            if (res.block || res.terminate) return res
        }
        return null
    }

    public suspend fun runAfterToolCall(ctx: AfterToolCallContext): AfterToolCallResult? {
        var currentResult = ctx.result
        var currentIsError = ctx.isError
        var changed = false
        var finalStructured = ctx.result.structuredContent
        var finalUsage = ctx.result.usage
        var finalTerminate = ctx.result.terminate

        for (handler in afterToolCallHandlers) {
            val stepCtx = if (changed) {
                ctx.copy(result = currentResult, isError = currentIsError)
            } else {
                ctx
            }
            val res = handler(stepCtx) ?: continue
            val nextContent = res.content ?: currentResult.content
            val nextDetails = res.details ?: currentResult.details
            val nextStructured = res.structuredContent ?: finalStructured
            val nextIsError = res.isError ?: currentIsError
            val nextUsage = res.usage ?: finalUsage
            val nextTerminate = res.terminate ?: finalTerminate
            currentResult = currentResult.copy(
                content = nextContent,
                details = nextDetails,
                structuredContent = nextStructured,
                usage = nextUsage,
                isError = nextIsError,
                terminate = nextTerminate,
            )
            currentIsError = nextIsError
            finalStructured = nextStructured
            finalUsage = nextUsage
            finalTerminate = nextTerminate
            changed = true
        }

        return if (changed) {
            AfterToolCallResult(
                content = currentResult.content,
                details = currentResult.details,
                structuredContent = finalStructured,
                isError = currentIsError,
                usage = finalUsage,
                terminate = finalTerminate,
            )
        } else {
            null
        }
    }

    public suspend fun runTransformContext(messages: List<AgentMessage>): List<AgentMessage> {
        var current = messages
        for (handler in transformContextHandlers) {
            current = handler(current)
        }
        return current
    }

    public suspend fun runInputHooks(initial: InputHookContext): InputHookResult {
        var currentText = initial.text
        var currentImages = initial.images
        var transformed = false

        for (handler in inputHandlers) {
            val res = handler(InputHookContext(currentText, currentImages, initial.source, initial.ui)) ?: continue
            when (res.action) {
                InputHookAction.CONTINUE -> Unit
                InputHookAction.TRANSFORM -> {
                    if (res.text != null) currentText = res.text
                    if (res.images != null) currentImages = res.images
                    transformed = true
                }
                InputHookAction.HANDLED -> return InputHookResult(
                    action = InputHookAction.HANDLED,
                    text = res.text ?: currentText,
                    images = res.images ?: currentImages,
                    message = res.message,
                )
            }
        }
        return if (transformed) {
            InputHookResult(action = InputHookAction.TRANSFORM, text = currentText, images = currentImages)
        } else {
            InputHookResult(action = InputHookAction.CONTINUE, text = currentText, images = currentImages)
        }
    }

    public suspend fun runBeforeCompact(ctx: BeforeCompactContext): BeforeCompactResult? {
        var currentInstructions = ctx.customInstructions
        var customSummary: String? = null
        var details: JsonElement? = null
        var anyModified = false

        for (handler in beforeCompactHandlers) {
            val res = handler(ctx.copy(customInstructions = currentInstructions)) ?: continue
            if (res.cancel) return res
            if (res.customInstructions != null) {
                currentInstructions = res.customInstructions
                anyModified = true
            }
            if (res.customSummary != null) {
                customSummary = res.customSummary
                details = res.details
                anyModified = true
            }
        }
        return if (anyModified) {
            BeforeCompactResult(
                cancel = false,
                customSummary = customSummary,
                customInstructions = currentInstructions,
                details = details,
            )
        } else {
            null
        }
    }

    public suspend fun runBeforeTreeNavigate(ctx: BeforeTreeNavigateContext): BeforeTreeNavigateResult? {
        var currentSummarize = ctx.summarize
        var currentInstructions = ctx.customInstructions
        var customSummary: String? = null
        var details: JsonElement? = null
        var anyModified = false

        for (handler in beforeTreeNavigateHandlers) {
            val res = handler(ctx.copy(summarize = currentSummarize, customInstructions = currentInstructions)) ?: continue
            if (res.cancel) return res
            if (res.summarize != null) {
                currentSummarize = res.summarize
                anyModified = true
            }
            if (res.customInstructions != null) {
                currentInstructions = res.customInstructions
                anyModified = true
            }
            if (res.customSummary != null) {
                customSummary = res.customSummary
                details = res.details
                anyModified = true
            }
        }
        return if (anyModified) {
            BeforeTreeNavigateResult(
                cancel = false,
                summarize = currentSummarize,
                customSummary = customSummary,
                customInstructions = currentInstructions,
                details = details,
            )
        } else {
            null
        }
    }

    public companion object {
        public val EMPTY: ExtensionRegistry = ExtensionRegistry(
            loadedExtensions = emptyList(),
            tools = emptyList(),
            commandsByName = emptyMap(),
            beforeToolCallHandlers = emptyList(),
            afterToolCallHandlers = emptyList(),
            transformContextHandlers = emptyList(),
            inputHandlers = emptyList(),
            beforeCompactHandlers = emptyList(),
            beforeTreeNavigateHandlers = emptyList(),
            sessionEventHandlers = emptyList(),
        )

        public fun fromExtensions(extensions: List<PikExtension>): ExtensionRegistry {
            if (extensions.isEmpty()) return EMPTY

            val loaded = ArrayList<LoadedExtensionInfo>(extensions.size)
            val toolsByName = LinkedHashMap<String, AgentTool>()
            val commandsByName = LinkedHashMap<String, ExtensionCommand>()
            val beforeTool = ArrayList<suspend (BeforeToolCallContext) -> BeforeToolCallResult?>()
            val afterTool = ArrayList<suspend (AfterToolCallContext) -> AfterToolCallResult?>()
            val transformCtx = ArrayList<suspend (List<AgentMessage>) -> List<AgentMessage>>()
            val inputHooks = ArrayList<suspend (InputHookContext) -> InputHookResult?>()
            val compactHooks = ArrayList<suspend (BeforeCompactContext) -> BeforeCompactResult?>()
            val treeHooks = ArrayList<suspend (BeforeTreeNavigateContext) -> BeforeTreeNavigateResult?>()
            val eventHooks = ArrayList<suspend (AgentSessionEvent) -> Unit>()

            for (ext in extensions) {
                val extTools = ArrayList<String>()
                val extCmds = ArrayList<String>()
                val api = object : PikExtensionApi {
                    override fun registerTool(tool: AgentTool) {
                        val toolName = tool.name.trim()
                        require(toolName.isNotEmpty()) { "Extension tool name must not be blank (extension '${ext.name}')" }
                        toolsByName[toolName] = tool
                        extTools.add(toolName)
                    }

                    override fun registerCommand(command: ExtensionCommand) {
                        val normalized = command.name.removePrefix("/").trim().lowercase()
                        require(normalized.isNotEmpty()) { "Extension command name must not be blank (extension '${ext.name}')" }
                        commandsByName[normalized] = command.copy(name = normalized)
                        extCmds.add(normalized)
                    }

                    override fun onBeforeToolCall(handler: suspend (BeforeToolCallContext) -> BeforeToolCallResult?) {
                        beforeTool.add(handler)
                    }

                    override fun onAfterToolCall(handler: suspend (AfterToolCallContext) -> AfterToolCallResult?) {
                        afterTool.add(handler)
                    }

                    override fun onTransformContext(handler: suspend (List<AgentMessage>) -> List<AgentMessage>) {
                        transformCtx.add(handler)
                    }

                    override fun onInput(handler: suspend (InputHookContext) -> InputHookResult?) {
                        inputHooks.add(handler)
                    }

                    override fun onBeforeCompact(handler: suspend (BeforeCompactContext) -> BeforeCompactResult?) {
                        compactHooks.add(handler)
                    }

                    override fun onBeforeTreeNavigate(handler: suspend (BeforeTreeNavigateContext) -> BeforeTreeNavigateResult?) {
                        treeHooks.add(handler)
                    }

                    override fun onSessionEvent(handler: suspend (AgentSessionEvent) -> Unit) {
                        eventHooks.add(handler)
                    }
                }
                ext.register(api)
                loaded.add(
                    LoadedExtensionInfo(
                        name = ext.name,
                        version = ext.version,
                        description = ext.description,
                        toolNames = extTools,
                        commandNames = extCmds,
                    ),
                )
            }

            return ExtensionRegistry(
                loadedExtensions = loaded,
                tools = toolsByName.values.toList(),
                commandsByName = commandsByName,
                beforeToolCallHandlers = beforeTool,
                afterToolCallHandlers = afterTool,
                transformContextHandlers = transformCtx,
                inputHandlers = inputHooks,
                beforeCompactHandlers = compactHooks,
                beforeTreeNavigateHandlers = treeHooks,
                sessionEventHandlers = eventHooks,
            )
        }
    }
}
