package dev.pi.ai.stream

import dev.pi.ai.model.AssistantMessage
import dev.pi.ai.model.TextContent
import dev.pi.ai.model.ThinkingContent
import dev.pi.ai.util.currentTimeMillis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.consumeAsFlow
import kotlin.concurrent.Volatile
import kotlin.time.TimeSource

/**
 * Async push/consume event stream with a resolved final result [R].
 * Mirrors TS `@earendil-works/pi-ai` `EventStream<T, R>`.
 */
public open class EventStream<T, R>(
    private val isComplete: (T) -> Boolean,
    private val extractResult: (T) -> R,
) {
    private val channel = Channel<T>(Channel.UNLIMITED)
    private val finalResult = CompletableDeferred<R>()

    @Volatile
    private var producerJob: Job? = null

    @Volatile
    private var cancelRequested: Boolean = false

    @Volatile
    private var discardNonTerminal: Boolean = false

    @Volatile
    protected var done: Boolean = false
        private set

    /**
     * Marks this stream as result-only (used by `complete()`), dropping buffered non-terminal
     * delta snapshots so long streams stay O(1) in live heap instead of retaining O(N^2) prefixes.
     */
    internal fun discardEventsForResultOnly() {
        discardNonTerminal = true
        while (channel.tryReceive().isSuccess) {
            // Drain any deltas buffered before result-only mode was enabled
        }
    }

    public fun attachJob(job: Job) {
        producerJob = job
        if (cancelRequested) {
            job.cancel()
        }
    }

    public fun cancel() {
        cancelRequested = true
        producerJob?.cancel()
    }

    public open fun push(event: T) {
        if (done) return
        val completing = isComplete(event)
        if (completing) {
            done = true
            finalResult.complete(extractResult(event))
        }
        if (!discardNonTerminal || completing) {
            channel.trySend(event)
        }
        if (completing) {
            channel.close()
        }
    }

    public open fun end(result: R? = null) {
        done = true
        if (result != null) {
            finalResult.complete(result)
        } else if (!finalResult.isCompleted) {
            finalResult.completeExceptionally(CancellationException("EventStream ended without a terminal result"))
        }
        channel.close()
    }

    public open fun fail(cause: Throwable) {
        done = true
        if (!finalResult.isCompleted) {
            finalResult.completeExceptionally(cause)
        }
        channel.close(cause)
    }

    public fun asFlow(): Flow<T> = channel.consumeAsFlow()

    public suspend fun collect(collector: suspend (T) -> Unit) {
        for (event in channel) {
            collector(event)
        }
    }

    public suspend fun result(): R = finalResult.await()
}

/**
 * Event stream for a single [AssistantMessage] response.
 * Automatically stamps monotonic [AssistantMessage.durationMs] on the terminal message unless already set.
 */
public class AssistantMessageEventStream : EventStream<AssistantMessageEvent, AssistantMessage>(
    isComplete = { it is AssistantMessageEvent.Done || it is AssistantMessageEvent.Error },
    extractResult = { event ->
        when (event) {
            is AssistantMessageEvent.Done -> event.message
            is AssistantMessageEvent.Error -> event.error
            else -> error("Unexpected terminal event: $event")
        }
    },
) {
    private val startedAtWallMs: Long = currentTimeMillis()
    private val startedMark = TimeSource.Monotonic.markNow()

    @Volatile
    private var lastPartial: AssistantMessage? = null
    private val pendingTextDeltas = LinkedHashMap<Int, StringBuilder>()
    private val pendingThinkingDeltas = LinkedHashMap<Int, StringBuilder>()

    internal fun latestPartial(): AssistantMessage? {
        val base = lastPartial ?: return null
        if (pendingTextDeltas.isEmpty() && pendingThinkingDeltas.isEmpty()) return base
        val merged = base.content.toMutableList()
        var changed = false
        for ((idx, sb) in pendingTextDeltas) {
            if (sb.isEmpty() || idx !in merged.indices) continue
            val block = merged[idx] as? TextContent ?: continue
            merged[idx] = block.copy(text = block.text + sb.toString())
            changed = true
        }
        for ((idx, sb) in pendingThinkingDeltas) {
            if (sb.isEmpty() || idx !in merged.indices) continue
            val block = merged[idx] as? ThinkingContent ?: continue
            merged[idx] = block.copy(thinking = block.thinking + sb.toString())
            changed = true
        }
        return if (changed) base.copy(content = merged) else base
    }

    override fun push(event: AssistantMessageEvent) {
        when (event) {
            is AssistantMessageEvent.Start -> lastPartial = event.partial
            is AssistantMessageEvent.TextStart -> {
                pendingTextDeltas.remove(event.contentIndex)
                lastPartial = event.partial
            }
            is AssistantMessageEvent.TextDelta -> {
                val prevTextRef = (lastPartial?.content?.getOrNull(event.contentIndex) as? TextContent)?.text
                val nextTextRef = (event.partial.content.getOrNull(event.contentIndex) as? TextContent)?.text
                if (nextTextRef !== prevTextRef) {
                    pendingTextDeltas.remove(event.contentIndex)
                } else if (event.delta.isNotEmpty()) {
                    pendingTextDeltas.getOrPut(event.contentIndex) { StringBuilder() }.append(event.delta)
                }
                lastPartial = event.partial
            }
            is AssistantMessageEvent.TextEnd -> {
                pendingTextDeltas.remove(event.contentIndex)
                lastPartial = event.partial
            }
            is AssistantMessageEvent.ThinkingStart -> {
                pendingThinkingDeltas.remove(event.contentIndex)
                lastPartial = event.partial
            }
            is AssistantMessageEvent.ThinkingDelta -> {
                val prevThinkRef = (lastPartial?.content?.getOrNull(event.contentIndex) as? ThinkingContent)?.thinking
                val nextThinkRef = (event.partial.content.getOrNull(event.contentIndex) as? ThinkingContent)?.thinking
                if (nextThinkRef !== prevThinkRef) {
                    pendingThinkingDeltas.remove(event.contentIndex)
                } else if (event.delta.isNotEmpty()) {
                    pendingThinkingDeltas.getOrPut(event.contentIndex) { StringBuilder() }.append(event.delta)
                }
                lastPartial = event.partial
            }
            is AssistantMessageEvent.ThinkingEnd -> {
                pendingThinkingDeltas.remove(event.contentIndex)
                lastPartial = event.partial
            }
            is AssistantMessageEvent.ToolCallStart -> lastPartial = event.partial
            is AssistantMessageEvent.ToolCallDelta -> lastPartial = event.partial
            is AssistantMessageEvent.ToolCallEnd -> lastPartial = event.partial
            is AssistantMessageEvent.Done, is AssistantMessageEvent.Error -> Unit
        }
        val timed = when (event) {
            is AssistantMessageEvent.Done -> event.copy(message = withDuration(event.message))
            is AssistantMessageEvent.Error -> event.copy(error = withDuration(event.error))
            else -> event
        }
        super.push(timed)
    }

    override fun end(result: AssistantMessage?) {
        super.end(result?.let(::withDuration))
    }

    private fun withDuration(message: AssistantMessage): AssistantMessage {
        if (done || message.durationMs != null || message.timestamp < startedAtWallMs) {
            return message
        }
        return message.copy(durationMs = startedMark.elapsedNow().inWholeMilliseconds.coerceAtLeast(0L))
    }
}
