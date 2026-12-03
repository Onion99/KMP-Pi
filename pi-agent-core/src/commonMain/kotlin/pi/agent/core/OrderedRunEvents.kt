package pi.agent.core

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update

internal class OrderedRunEvents(private val pendingLimit: Int) {
    init {
        require(pendingLimit > 0) { "pendingEventLimit must be positive" }
    }

    // The runner waits for capacity outside the state lock. A whole transition,
    // including initial input or cancellation cleanup, can publish its events without suspending.
    private val pending = Channel<AgentEvent>(Channel.UNLIMITED)
    private val consumed = MutableStateFlow(0L)
    private val collecting = MutableStateFlow(false)

    fun asFlow(cancelRun: () -> Unit): Flow<AgentEvent> = flow {
        check(collecting.compareAndSet(false, true)) { "Ordered run events accept one collector" }
        try {
            for (event in pending) {
                emit(event)
                consumed.update { maxOf(it, event.metadata.sequence) }
            }
        } finally {
            if (consumed.value != Long.MAX_VALUE) cancelRun()
            pending.cancel()
            consumed.value = Long.MAX_VALUE
        }
    }

    fun hasCapacity(sequence: Long): Boolean = sequence - consumed.value < pendingLimit

    suspend fun awaitCapacity(sequence: Long) {
        consumed.first { sequence - it < pendingLimit }
    }

    fun publish(event: AgentEvent) {
        pending.trySend(event)
        if (event is AgentEvent.RunEnded) {
            pending.close()
            consumed.value = Long.MAX_VALUE
        }
    }
}
