package dev.pi.ai.stream

import dev.pi.ai.model.AssistantMessage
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
    protected var done: Boolean = false
        private set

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
        channel.trySend(event)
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

    override fun push(event: AssistantMessageEvent) {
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
