package pi.cli

import java.io.IOException
import java.io.PrintStream
import java.time.format.DateTimeFormatterBuilder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import pi.agent.core.AgentRun
import pi.agent.core.PendingInputs
import pi.agent.core.RunStopReason
import pi.ai.ModelId
import pi.ai.ToolFailure
import pi.runtime.CompactionResult
import pi.runtime.SessionEvent
import pi.runtime.SessionRun
import pi.runtime.SessionSettled

internal class StdoutFailure : IOException("Could not write to stdout.")

internal class JsonOutput(private val stdout: PrintStream) {
    private val runtimeClosed = CompletableDeferred<Unit>()
    private val writerFinished = CompletableDeferred<Unit>()
    private var started = false

    fun start(session: CliSession, model: ModelId, run: AgentRun) = start(session, model) {
        run.events.collect(::emit)
        run.awaitResult().reason == RunStopReason.Cancelled
    }

    fun start(session: CliSession, model: ModelId, run: SessionRun) = start(session, model) {
        run.compaction?.toJson()?.let(::write)
        run.events.onEach {
            when (it) {
                is SessionEvent.Agent -> emit(it.event)
                is SessionEvent.Compaction -> it.toJson()?.let(::write)
                is SessionSettled -> Unit
            }
        }.filterIsInstance<SessionSettled>().first().aborted
    }

    fun startRpc(): SendChannel<JsonObject> {
        val records = Channel<JsonObject>()
        startWriter { for (record in records) write(record) }
        return records
    }

    private fun start(session: CliSession, model: ModelId, collectRun: suspend JsonEventProjection.() -> Boolean) {
        val header = jsonRecord("session") {
            put("version", 3)
            put("id", session.id)
            put("timestamp", sessionTimestamp.format(session.createdAt))
            put("cwd", session.cwd.toString())
        }
        startWriter {
            write(header)
            session.recovery?.let { write(it.toJson()) }
            val aborted = JsonEventProjection(model, ::write).collectRun()
            runtimeClosed.await()
            write(agentSettledRecord(aborted))
        }
    }

    private fun startWriter(collectRecords: suspend () -> Unit) {
        // Native pipe writes can block after cancellation. Keep the writer out of the runtime scope.
        val writer = Thread({
            try {
                runBlocking { collectRecords() }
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

    suspend fun await() {
        if (started) writerFinished.await()
    }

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

internal fun agentSettledRecord(
    aborted: Boolean,
    error: String? = null,
    pendingInputs: PendingInputs? = null,
): JsonObject = jsonRecord("agent_settled") {
    put("aborted", aborted)
    error?.let { put("error", it) }
    if (pendingInputs != null && (pendingInputs.steering.isNotEmpty() || pendingInputs.followUp.isNotEmpty())) {
        putJsonObject("pendingInputs") {
            putJsonArray("steering") { pendingInputs.steering.forEach { add(it.text) } }
            putJsonArray("followUp") { pendingInputs.followUp.forEach { add(it.text) } }
        }
    }
}

internal fun CompactionResult.toJson(): JsonObject? = compactionRecord(this)

internal fun SessionEvent.Compaction.toJson(): JsonObject? =
    compactionRecord(result, reason = "overflow", willRetry = if (result is CompactionResult.Applied) willRetry else false)

private fun compactionRecord(
    result: CompactionResult,
    reason: String? = null,
    willRetry: Boolean? = null,
): JsonObject? {
    val status = when (result) {
        is CompactionResult.Applied -> "applied"
        is CompactionResult.Failed -> "failed"
        CompactionResult.Aborted -> "aborted"
        is CompactionResult.Skipped -> if (reason == null) return null else "skipped"
        CompactionResult.Busy -> return null
    }
    return jsonRecord("session_compaction") {
        put("status", status)
        reason?.let { put("reason", it) }
        willRetry?.let { put("willRetry", it) }
        if (result is CompactionResult.Failed) put("errorMessage", result.failure.diagnostic())
    }
}

internal fun SessionRecovery.toJson(): JsonObject = jsonRecord("session_recovery") {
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
    putJsonArray("runs") {
        for (run in runs) {
            addJsonObject {
                put("startEntryId", run.startEntryId)
                put("runId", run.runId)
                put("endEntryId", run.endEntryId?.let(::JsonPrimitive) ?: JsonNull)
                put("outcome", run.termination?.outcome?.name ?: "OUTCOME_UNKNOWN")
                put("termination", run.termination?.let { Json.encodeToJsonElement(it) } ?: JsonNull)
            }
        }
    }
}

private val sessionTimestamp = DateTimeFormatterBuilder().appendInstant(3).toFormatter()
