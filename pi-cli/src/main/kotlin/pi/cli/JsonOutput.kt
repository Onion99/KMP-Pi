package pi.cli

import java.io.IOException
import java.io.PrintStream
import java.time.format.DateTimeFormatterBuilder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import pi.agent.core.AgentRun
import pi.agent.core.RunStopReason
import pi.ai.ModelId
import pi.ai.ToolFailure

internal class StdoutFailure : IOException("Could not write to stdout.")

internal class JsonOutput(private val stdout: PrintStream) {
    private val runtimeClosed = CompletableDeferred<Unit>()
    private val writerFinished = CompletableDeferred<Unit>()
    private var started = false

    fun start(session: CliSession, model: ModelId, run: AgentRun) {
        val header = jsonRecord("session") {
            put("version", 3)
            put("id", session.id)
            put("timestamp", sessionTimestamp.format(session.createdAt))
            put("cwd", session.cwd.toString())
        }
        // A native pipe write can stay blocked after coroutine cancellation. Keep the
        // writer out of the runtime scope so shutdown can still close the model and tools.
        val writer = Thread({
            try {
                runBlocking {
                    write(header)
                    session.recovery?.let { write(it.toJson()) }
                    val projection = JsonEventProjection(model, ::write)
                    run.events.collect(projection::emit)
                    runtimeClosed.await()
                    val aborted = run.awaitResult().reason == RunStopReason.Cancelled
                    write(jsonRecord("agent_settled") {
                        put("aborted", aborted)
                    })
                }
                writerFinished.complete(Unit)
            } catch (failure: Throwable) {
                writerFinished.completeExceptionally(failure)
            }
        }, "kmp-pi-json-writer")
        writer.isDaemon = true
        writer.start()
        started = true
    }

    fun markRuntimeClosed() {
        runtimeClosed.complete(Unit)
    }

    suspend fun await() = writerFinished.await()

    /** Called after runtime shutdown has joined, once [started] is stable. */
    suspend fun drainOnShutdown() {
        if (started) withTimeoutOrNull(500) { writerFinished.join() }
    }

    private fun write(record: JsonObject) {
        val bytes = "$record\n".encodeToByteArray()
        stdout.write(bytes, 0, bytes.size)
        if (stdout.checkError()) throw StdoutFailure()
    }
}

private fun SessionRecovery.toJson(): JsonObject = jsonRecord("session_recovery") {
    put("discardedTailBytes", discardedTailBytes)
    putJsonArray("unconfirmedToolCalls") {
        for (call in unconfirmedCalls) {
            addJsonObject {
                put("assistantEntryId", call.assistantEntryId)
                put("toolCallId", call.call.id)
                put("toolName", call.call.name)
                put("outcome", ToolFailure.Kind.OUTCOME_UNKNOWN.name)
            }
        }
    }
}

private val sessionTimestamp = DateTimeFormatterBuilder().appendInstant(3).toFormatter()
