package dev.pik.ai.util

import dev.pik.ai.model.Context
import dev.pik.ai.model.Message
import dev.pik.ai.model.SystemMessage
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.Tool
import dev.pik.ai.model.ToolReference
import dev.pik.ai.model.TranscriptContext
import dev.pik.schema.jsonDeepEqual

/**
 * Build the leading [SystemMessage] for a prompt and tool set, or null when both are empty.
 */
public fun createInitialSystemMessage(
    systemPrompt: String?,
    tools: List<Tool>?,
): SystemMessage? {
    val hasSystemPrompt = !systemPrompt.isNullOrEmpty()
    val hasTools = !tools.isNullOrEmpty()
    if (!hasSystemPrompt && !hasTools) return null
    return SystemMessage(
        content = if (hasSystemPrompt) listOf(TextContent(systemPrompt)) else emptyList(),
        toolsAdded = if (hasTools) tools else null,
        timestamp = 0L,
    )
}

/**
 * Fold [Context.systemPrompt] and [Context.tools] into a leading [SystemMessage].
 */
public fun normalizeContext(context: Context): TranscriptContext {
    val initial = createInitialSystemMessage(context.systemPrompt, context.tools)
    val msgs = if (initial != null) listOf(initial) + context.messages else context.messages
    return TranscriptContext(msgs)
}

/** Wrap an already-normalized message list as a [TranscriptContext]. */
public fun transcriptContextOf(messages: List<Message>): TranscriptContext = TranscriptContext(messages)

public fun getInitialSystemMessage(messages: List<Message>): SystemMessage? =
    messages.firstOrNull() as? SystemMessage

public fun withoutInitialSystemMessage(messages: List<Message>): List<Message> =
    if (messages.firstOrNull() is SystemMessage) messages.drop(1) else messages

/** Resolve active tools after replaying every [SystemMessage] delta in order. */
public fun getCurrentTools(messages: List<Message>): List<Tool> {
    val tools = LinkedHashMap<String, Tool>()
    for (msg in messages) {
        if (msg !is SystemMessage) continue
        msg.toolsRemoved?.forEach { tools.remove(it.name) }
        msg.toolsAdded?.forEach { tools[it.name] = it }
    }
    return tools.values.toList()
}

/**
 * Replay every [SystemMessage] into a single leading [SystemMessage] holding the current prompt and tools.
 */
public fun getCurrentSystemMessage(messages: List<Message>): SystemMessage? {
    val contentParts = mutableListOf<String>()
    val sections = LinkedHashMap<String, String>()
    val tools = LinkedHashMap<String, Tool>()
    var timestamp: Long? = null
    for (msg in messages) {
        if (msg !is SystemMessage) continue
        if (timestamp == null) timestamp = msg.timestamp
        val text = contentText(msg.content)
        if (text.isNotEmpty()) contentParts += text
        msg.sections?.forEach { (name, value) ->
            if (value == null) sections.remove(name) else sections[name] = value
        }
        msg.toolsRemoved?.forEach { tools.remove(it.name) }
        msg.toolsAdded?.forEach { tools[it.name] = it }
    }
    val toolList = tools.values.toList()
    if (timestamp == null && toolList.isEmpty()) return null
    val mergedContent = contentParts.joinToString("\n\n")
    return SystemMessage(
        content = if (mergedContent.isEmpty()) emptyList() else listOf(TextContent(mergedContent)),
        sections = sections.takeIf { it.isNotEmpty() },
        toolsAdded = toolList.takeIf { it.isNotEmpty() },
        timestamp = timestamp ?: 0L,
    )
}

/** Render the current system prompt text after replaying every [SystemMessage]. */
public fun getCurrentSystemPrompt(messages: List<Message>): String =
    getCurrentSystemMessage(messages)?.let(::getSystemMessageText) ?: ""

/** Collapse all system messages into one leading system message for APIs without mid-conversation system support. */
public fun collapseSystemMessages(context: TranscriptContext): TranscriptContext {
    val head = getCurrentSystemMessage(context.messages)
    val rest = context.messages.filterNot { it is SystemMessage }
    return TranscriptContext(if (head != null) listOf(head) + rest else rest)
}

public fun resolveTranscript(
    context: TranscriptContext,
    supportsMidConvoSystemMessages: Boolean?,
): TranscriptContext =
    if (supportsMidConvoSystemMessages == true) context else collapseSystemMessages(context)

public fun toToolDeclaration(tool: Tool): Tool = Tool(
    name = tool.name,
    description = tool.description,
    parameters = tool.parameters,
)

public fun declarationsEqual(left: Tool, right: Tool): Boolean {
    if (left === right) return true
    return left.name == right.name &&
        left.description == right.description &&
        jsonDeepEqual(left.parameters, right.parameters)
}

public data class ToolStateChanges(
    val toolsAdded: List<Tool> = emptyList(),
    val toolsRemoved: List<ToolReference> = emptyList(),
) {
    public val isEmpty: Boolean get() = toolsAdded.isEmpty() && toolsRemoved.isEmpty()
}

/** Compare two complete tool states. A changed definition is a removal followed by an addition. */
public fun getToolStateChanges(previous: List<Tool>, current: List<Tool>): ToolStateChanges {
    if (previous.isEmpty() && current.isEmpty()) return ToolStateChanges()
    val prevMap = LinkedHashMap<String, Tool>(previous.size * 2)
    for (t in previous) prevMap[t.name] = t

    val added = mutableListOf<Tool>()
    val unchangedNames = HashSet<String>(current.size * 2)
    for (tool in current) {
        val prev = prevMap[tool.name]
        if (prev != null && declarationsEqual(prev, tool)) {
            unchangedNames.add(tool.name)
        } else {
            added += toToolDeclaration(tool)
        }
    }
    val removed = mutableListOf<ToolReference>()
    for (tool in previous) {
        if (tool.name !in unchangedNames) {
            removed += ToolReference(tool.name)
        }
    }
    return ToolStateChanges(toolsAdded = added, toolsRemoved = removed)
}

public fun getDeclaredTools(messages: List<Message>): List<Tool> {
    val definitions = LinkedHashMap<String, Tool>()
    for (msg in messages) {
        if (msg !is SystemMessage) continue
        msg.toolsAdded?.forEach { definitions[it.name] = it }
    }
    return definitions.values.toList()
}
