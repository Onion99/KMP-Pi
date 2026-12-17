package dev.pi.coding.modes

import dev.pi.agent.asAssistantOrNull
import dev.pi.ai.model.ImageContent
import dev.pi.ai.model.PiAiJson
import dev.pi.ai.model.StopReason
import dev.pi.ai.model.TextContent
import dev.pi.coding.runtime.AgentSession
import dev.pi.coding.runtime.PromptOptions
import dev.pi.coding.runtime.toJsonWireObject
import dev.pi.coding.session.FileEntry
import kotlinx.serialization.encodeToString

public enum class PrintOutputMode {
    TEXT,
    JSON,
}

public data class PrintModeOptions(
    val mode: PrintOutputMode = PrintOutputMode.TEXT,
    val initialMessage: String? = null,
    val initialImages: List<ImageContent> = emptyList(),
    val messages: List<String> = emptyList(),
)

/**
 * Single-shot Print / JSON mode runner.
 * Mirrors TS `packages/coding-agent/src/modes/print-mode.ts`.
 */
public suspend fun runPrintMode(
    session: AgentSession,
    options: PrintModeOptions,
    writeStdout: suspend (String) -> Unit,
    writeStderr: suspend (String) -> Unit,
): Int {
    val unsub = if (options.mode == PrintOutputMode.JSON) {
        session.subscribe { event ->
            writeStdout(PiAiJson.encodeToString(event.toJsonWireObject()) + "\n")
        }
    } else {
        null
    }

    return try {
        if (options.mode == PrintOutputMode.JSON) {
            session.sessionManager.getHeader()?.let { header ->
                writeStdout(PiAiJson.encodeToString<FileEntry>(header) + "\n")
            }
        }

        if (!options.initialMessage.isNullOrEmpty() || options.initialImages.isNotEmpty()) {
            session.prompt(options.initialMessage.orEmpty(), PromptOptions(images = options.initialImages))
        }
        for (msg in options.messages) {
            session.prompt(msg)
        }

        var exitCode = 0
        if (options.mode == PrintOutputMode.TEXT) {
            val lastAsst = session.messages.lastOrNull()?.asAssistantOrNull()
            if (lastAsst != null) {
                when (lastAsst.stopReason) {
                    StopReason.ERROR, StopReason.ABORTED -> {
                        writeStderr((lastAsst.errorMessage ?: "Request ${lastAsst.stopReason.name.lowercase()}") + "\n")
                        exitCode = 1
                    }
                    else -> {
                        for (block in lastAsst.content) {
                            if (block is TextContent) {
                                writeStdout(block.text + "\n")
                            }
                        }
                        if (lastAsst.stopReason == StopReason.LENGTH) {
                            writeStderr("Response was truncated: the model reached its output token limit.\n")
                            exitCode = 1
                        }
                    }
                }
            }
        }
        exitCode
    } catch (e: Throwable) {
        writeStderr((e.message ?: e.toString()) + "\n")
        1
    } finally {
        unsub?.invoke()
    }
}
