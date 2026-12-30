package dev.pik.ai.stream

import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ThinkingContent
import dev.pik.ai.util.PikLock
import dev.pik.ai.util.createPikLock
import dev.pik.ai.util.currentTimeMillis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.selects.select
import kotlin.concurrent.Volatile
import kotlin.time.TimeSource

/**
 * Async push/consume event stream with a resolved final result [R].
 * Mirrors TS `@earendil-works/pik-ai` `EventStream<T, R>`.
 */
public open class EventStream<T, R>(
    private val isComplete: (T) -> Boolean,
    private val extractResult: (T) -> R,
) {
    private enum class Mode { NEW, COLLECTING, RESULT_ONLY, TERMINAL_ONLY }

    private val channel = Channel<T>(64)
    private val mode = MutableStateFlow(Mode.NEW)
    private val finalResult = CompletableDeferred<R>()
    private val full = CompletableDeferred<Unit>()
    private val cancelled = CompletableDeferred<Unit>()

    @Volatile
    private var producerJob: Job? = null

    @Volatile
    protected var done: Boolean = false
        private set

    // Keep the terminal event outside the data queue. Even a cancelled producer with a full
    // buffer can resolve result() and close, and the collector sees it after the last delta.
    private var terminal: (() -> T)? = null

    internal fun discardEventsForResultOnly() {
        if (mode.compareAndSet(Mode.NEW, Mode.RESULT_ONLY)) {
            while (channel.tryReceive().isSuccess) { /* release buffered snapshots */ }
        }
    }

    public fun attachJob(job: Job) {
        producerJob = job
        job.invokeOnCompletion { cause ->
            if (cause != null && !done) fail(cause)
        }
        if (cancelled.isCompleted) job.cancel()
    }

    public fun cancel() {
        if (!cancelled.complete(Unit)) return
        val job = producerJob
        if (job == null) fail(CancellationException("EventStream cancelled")) else job.cancel()
    }

    protected open fun prepare(event: T): T = event

    private fun offer(event: T): Boolean {
        if (isComplete(event)) {
            val result = extractResult(event)
            terminal = { event }
            done = true
            finalResult.complete(result)
            channel.close()
            return true
        }
        if (cancelled.isCompleted) throw CancellationException("EventStream cancelled")
        val currentMode = mode.value
        if (currentMode == Mode.RESULT_ONLY || currentMode == Mode.TERMINAL_ONLY) return true
        val offered = channel.trySend(event)
        if (offered.isSuccess || offered.isClosed) return true
        full.complete(Unit)
        return false
    }

    /** For synchronous, short bursts only. Use [send] for streaming producers. */
    public open fun push(event: T) {
        if (done) return
        check(offer(prepare(event))) { "EventStream buffer full. Use suspend send() to apply backpressure." }
    }

    /** Suspend the producer when the consumer falls behind, without blocking the dispatcher. */
    public suspend fun send(event: T) {
        if (done) return
        val prepared = prepare(event)
        if (offer(prepared)) return
        select<Unit> {
            cancelled.onAwait { throw CancellationException("EventStream cancelled") }
            channel.onSend(prepared) {}
        }
    }

    public open fun end(result: R? = null) {
        if (done) return
        done = true
        if (result != null) {
            finalResult.complete(result)
        } else {
            finalResult.completeExceptionally(CancellationException("EventStream ended without a terminal result"))
        }
        channel.close()
    }

    public open fun fail(cause: Throwable) {
        if (done) return
        done = true
        finalResult.completeExceptionally(cause)
        channel.close(cause)
    }

    public fun asFlow(): Flow<T> = flow { this@EventStream.collect { emit(it) } }

    public suspend fun collect(collector: suspend (T) -> Unit) {
        val streaming = mode.compareAndSet(Mode.NEW, Mode.COLLECTING)
        check(streaming || mode.compareAndSet(Mode.RESULT_ONLY, Mode.TERMINAL_ONLY)) {
            "EventStream can be collected only once"
        }
        try {
            for (event in channel) if (streaming) collector(event)
            terminal?.let { collector(it()) }
        } finally {
            if (!done) cancel()
        }
    }

    /**
     * Await the final result. Start collection first if deltas are needed. Without a collector,
     * reaching capacity switches to result-only mode, preserving replay for short responses.
     */
    public suspend fun result(): R {
        if (mode.value == Mode.NEW && !finalResult.isCompleted) {
            select<Unit> {
                finalResult.onAwait {}
                full.onAwait { discardEventsForResultOnly() }
            }
        }
        return finalResult.await()
    }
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

    private val partialLock: PikLock = createPikLock()
    @Volatile
    private var lastPartial: AssistantMessage? = null
    private val pendingTextDeltas = LinkedHashMap<Int, StringBuilder>()
    private val pendingThinkingDeltas = LinkedHashMap<Int, StringBuilder>()

    /**
     * Returns the most up-to-date partial [AssistantMessage] including any throttled text/thinking
     * deltas not yet materialized onto the last emitted event snapshot. Safe to call concurrently on abort.
     */
    public fun latestPartial(): AssistantMessage? = partialLock.withLock {
        val base = lastPartial ?: return@withLock null
        if (pendingTextDeltas.isEmpty() && pendingThinkingDeltas.isEmpty()) return@withLock base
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
        if (changed) base.copy(content = merged) else base
    }

    override fun prepare(event: AssistantMessageEvent): AssistantMessageEvent {
        partialLock.withLock {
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
        }
        return when (event) {
            is AssistantMessageEvent.Done -> event.copy(message = withDuration(event.message))
            is AssistantMessageEvent.Error -> event.copy(error = withDuration(event.error))
            else -> event
        }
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
