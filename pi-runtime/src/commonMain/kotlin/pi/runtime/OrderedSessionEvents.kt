package pi.runtime

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update

internal class OrderedSessionEvents(
    private val pendingLimit: Int,
    private val abortSignal: MutableStateFlow<Boolean>,
) {
    init {
        require(pendingLimit > 0) { "pendingEventLimit must be positive" }
    }

    private val pending = Channel<Envelope>(Channel.UNLIMITED)
    private var produced = 0L
    private val consumed = MutableStateFlow(0L)
    private val collecting = MutableStateFlow(false)

    fun asFlow(cancelRun: () -> Unit): Flow<SessionEvent> = flow {
        check(collecting.compareAndSet(false, true)) { "Ordered session events accept one collector" }
        var settled = false
        try {
            for (envelope in pending) {
                emit(envelope.event)
                if (envelope.event is SessionSettled) settled = true
                consumed.update { maxOf(it, envelope.sequence) }
            }
        } finally {
            if (!settled) cancelRun()
            pending.cancel()
            consumed.value = Long.MAX_VALUE
        }
    }

    suspend fun awaitCapacity() {
        val sequence = produced
        if (sequence - consumed.value < pendingLimit || abortSignal.value) return
        combine(consumed, abortSignal) { done, aborted ->
            sequence - done < pendingLimit || aborted
        }.first { it }
    }

    fun publish(event: SessionEvent) {
        val sequence = ++produced
        pending.trySend(Envelope(sequence, event))
        if (event is SessionSettled) {
            pending.close()
        }
    }

    private data class Envelope(val sequence: Long, val event: SessionEvent)
}
