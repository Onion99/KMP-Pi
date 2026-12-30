package dev.pik.ai

import dev.pik.ai.api.FauxProvider
import dev.pik.ai.api.launchProviderStream
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.BuiltInModels
import dev.pik.ai.model.SimpleStreamOptions
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TranscriptContext
import dev.pik.ai.model.TextContent
import dev.pik.ai.stream.AssistantMessageEvent
import dev.pik.ai.stream.EventStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class BackpressureTest {
    private fun stream() = EventStream<Int, Int>({ it == 1000 }, { it })

    @Test
    fun providerStopsReadingInputUntilConsumerCatchesUp() = runTest {
        var read = 0
        val blocks = object : AbstractList<TextContent>() {
            override val size: Int = 300
            override fun get(index: Int): TextContent {
                read++
                return TextContent("[$index]")
            }
        }
        val provider = FauxProvider(this) { model, _, _ ->
            AssistantMessage(content = blocks, api = model.api, provider = model.provider,
                model = model.id, stopReason = StopReason.STOP)
        }
        val stream = provider.stream(BuiltInModels.all.first(), TranscriptContext(emptyList()), SimpleStreamOptions())
        runCurrent()
        val atPause = read
        var deltas = 0
        stream.collect { event ->
            if (event is AssistantMessageEvent.TextDelta) {
                assertEquals("[$deltas]", event.delta)
                deltas++
            }
        }
        assertEquals(300, deltas)
        assertEquals(StopReason.STOP, stream.result().stopReason)
        assertEquals(22, atPause)
    }

    @Test
    fun cancellingWithoutAnAttachedJobStopsSuspendedSend() = runTest {
        val stream = stream()
        val producer = async {
            for (event in 0..1000) stream.send(event)
        }
        runCurrent()
        stream.cancel()
        assertFailsWith<CancellationException> { producer.await() }
        assertFailsWith<CancellationException> { stream.result() }
    }

    @Test
    fun resultWithoutCollectorResumesBlockedProducerAndKeepsTerminal() = runTest {
        val stream = stream()
        val producer = launch { for (event in 0..1000) stream.send(event) }
        runCurrent()
        assertTrue(producer.isActive)
        assertEquals(1000, stream.result())
        producer.join()
        assertEquals(listOf(1000), stream.asFlow().toList())

        val small = stream()
        launch {
            small.send(1)
            small.send(1000)
        }
        assertEquals(1000, small.result())
        assertEquals(listOf(1, 1000), small.asFlow().toList())
    }

    @Test
    fun cancellationAtCapacityStillReportsAbortedPartial() = runTest {
        val stream = launchProviderStream(this, BuiltInModels.all.first()) { events, initial ->
            val partial = initial.copy(content = listOf(TextContent("")))
            events.send(AssistantMessageEvent.Start(partial))
            repeat(500) { events.send(AssistantMessageEvent.TextDelta(0, "x", partial)) }
        }
        runCurrent()
        stream.cancel()
        val events = stream.asFlow().toList()
        val result = stream.result()
        assertEquals(StopReason.ABORTED, result.stopReason)
        assertTrue(result.textContent().length in 1..64)
        assertEquals(result, (events.last() as AssistantMessageEvent.Error).error)
        assertEquals(1, events.count { it is AssistantMessageEvent.Error })
    }

    @Test
    fun earlyFlowExitReleasesProducerAndSynchronousOverflowIsExplicit() = runTest {
        val stream = stream()
        val producer = launch { for (event in 0..1000) stream.send(event) }
        stream.attachJob(producer)
        runCurrent()
        assertEquals(listOf(0, 1), stream.asFlow().take(2).toList())
        producer.join()
        assertTrue(producer.isCancelled)

        val burst = stream()
        repeat(64) { burst.push(it) }
        assertFailsWith<IllegalStateException> { burst.push(64) }
        burst.push(1000)
        assertEquals((0..63).toList() + 1000, burst.asFlow().toList())
    }

    @Test
    fun stalledCollectorBoundsProducerAndStillReceivesEveryEvent() = runTest {
        val stream = stream()
        val gate = CompletableDeferred<Unit>()
        val received = mutableListOf<Int>()
        val consumer = launch(start = CoroutineStart.UNDISPATCHED) {
            stream.collect {
                gate.await()
                received.add(it)
            }
        }
        var sent = 0
        val producer = launch {
            for (event in 0..1000) {
                stream.send(event)
                sent++
            }
        }
        runCurrent()
        val result = async(start = CoroutineStart.UNDISPATCHED) { stream.result() }
        val highWater = sent
        gate.complete(Unit)
        producer.join()
        consumer.join()
        assertEquals((0..1000).toList(), received)
        assertEquals(1000, result.await())
        assertTrue(highWater in 1..65, "Producer ran $highWater events ahead of a stalled collector")
    }
}
