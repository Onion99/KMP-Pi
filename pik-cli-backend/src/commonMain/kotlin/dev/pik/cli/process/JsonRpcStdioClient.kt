package dev.pik.cli.process

import dev.pik.ai.model.PikAiJson
import dev.pik.ai.util.PikLock
import dev.pik.ai.util.createPikLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlin.concurrent.Volatile

public class JsonRpcRemoteException(
    public val code: Int,
    public val remoteMessage: String,
    public val data: JsonElement? = null,
) : IllegalStateException("JSON-RPC error ($code): $remoteMessage")

public sealed interface JsonRpcId {
    public data class IntId(val value: Long) : JsonRpcId {
        override fun toJson(): JsonPrimitive = JsonPrimitive(value)
        override fun key(): String = "i:$value"
    }

    public data class StringId(val value: String) : JsonRpcId {
        override fun toJson(): JsonPrimitive = JsonPrimitive(value)
        override fun key(): String = "s:$value"
    }

    public fun toJson(): JsonPrimitive
    public fun key(): String

    public companion object {
        public fun fromJsonOrNull(el: JsonElement?): JsonRpcId? {
            val prim = el as? JsonPrimitive ?: return null
            if (prim.isString) return StringId(prim.content)
            return prim.longOrNull?.let(::IntId)
        }
    }
}

/**
 * Full-duplex JSON-RPC client over [StdioLineProcess].
 *
 * - Supports both Codex `app-server` (`includeJsonRpcVersion = false`, which omits `"jsonrpc"`)
 *   and standard ACP JSON-RPC 2.0 (`includeJsonRpcVersion = true`).
 * - Serializes writes to stdin via [writeMutex].
 * - Never blocks the stdout reader loop on inbound server requests (approval / user-input callbacks):
 *   server requests run in child coroutines while notifications remain strictly ordered.
 * - Fails all pending requests immediately with [CliProcessExitedException] on process EOF or error.
 */
public class JsonRpcStdioClient(
    private val process: StdioLineProcess,
    private val scope: CoroutineScope,
    private val includeJsonRpcVersion: Boolean = true,
    private val onNotification: suspend (method: String, params: JsonElement?) -> Unit = { _, _ -> },
    private val onServerRequest: suspend (id: JsonRpcId, method: String, params: JsonElement?) -> JsonElement = { _, method, _ ->
        throw JsonRpcRemoteException(-32601, "Method not handled: $method")
    },
    private val onNonJsonLine: ((String) -> Unit)? = null,
    private val onRawLineFastPath: (suspend (trimmedLine: String) -> Boolean)? = null,
    private val onClose: ((Throwable) -> Unit)? = null,
) {
    private val writeMutex = Mutex()
    private val stateLock: PikLock = createPikLock()
    private var nextId: Long = 1L
    private val pending = LinkedHashMap<String, CompletableDeferred<JsonElement>>()
    private val serverRequestJobs = LinkedHashSet<Job>()
    private var closeNotified = false
    @Volatile
    private var closed = false
    @Volatile
    private var terminalError: Throwable? = null

    private val readerJob: Job = scope.launch {
        runReadLoop()
    }

    public val isClosed: Boolean
        get() = closed || !process.isAlive

    public val terminalFailure: Throwable?
        get() = terminalError

    public fun setDebugLogSink(sink: ((direction: String, line: String) -> Unit)?) {
        process.setDebugLogSink(sink)
    }

    public suspend fun request(
        method: String,
        params: JsonElement? = null,
        timeoutMs: Long? = null,
    ): JsonElement {
        val (id, deferred) = stateLock.withLock {
            terminalError?.let { throw it }
            if (closed) throw CliProcessExitedException(null, process.stderrTail(), "JSON-RPC client is closed")
            val idVal = nextId++
            val rpcId = JsonRpcId.IntId(idVal)
            val d = CompletableDeferred<JsonElement>()
            pending[rpcId.key()] = d
            rpcId to d
        }

        val frame = buildJsonObject {
            if (includeJsonRpcVersion) put("jsonrpc", "2.0")
            put("id", id.toJson())
            put("method", method)
            if (params != null) put("params", params)
        }
        try {
            sendObject(frame)
            return if (timeoutMs != null && timeoutMs > 0L) {
                withTimeout(timeoutMs) { deferred.await() }
            } else {
                deferred.await()
            }
        } catch (t: Throwable) {
            stateLock.withLock { pending.remove(id.key()) }
            throw t
        }
    }

    public suspend fun notify(method: String, params: JsonElement? = null) {
        stateLock.withLock {
            terminalError?.let { throw it }
            if (closed) throw CliProcessExitedException(null, process.stderrTail(), "JSON-RPC client is closed")
        }
        val frame = buildJsonObject {
            if (includeJsonRpcVersion) put("jsonrpc", "2.0")
            put("method", method)
            if (params != null) put("params", params)
        }
        sendObject(frame)
    }

    public suspend fun close(graceMs: Long = 500L, destroyGraceMs: Long = 2_000L) {
        var notifyErr: Throwable? = null
        val jobsToCancel = stateLock.withLock {
            closed = true
            val err = terminalError ?: CliProcessExitedException(null, process.stderrTail(), "JSON-RPC client closed")
            terminalError = err
            failAllPendingLocked(err)
            if (!closeNotified) {
                closeNotified = true
                notifyErr = err
            }
            serverRequestJobs.toList().also { serverRequestJobs.clear() }
        }
        notifyErr?.let { err -> runCatching { onClose?.invoke(err) } }
        for (j in jobsToCancel) j.cancel()
        readerJob.cancel()
        withContext(NonCancellable) {
            runCatching { process.close(graceMs = graceMs, destroyGraceMs = destroyGraceMs) }
        }
    }

    private suspend fun sendObject(obj: JsonObject) {
        val encoded = PikAiJson.encodeToString(JsonObject.serializer(), obj)
        writeMutex.withLock {
            process.writeLine(encoded)
        }
    }

    private suspend fun sendResponse(id: JsonRpcId, result: JsonElement) {
        val frame = buildJsonObject {
            if (includeJsonRpcVersion) put("jsonrpc", "2.0")
            put("id", id.toJson())
            put("result", result)
        }
        sendObject(frame)
    }

    private suspend fun sendErrorResponse(id: JsonRpcId, code: Int, message: String, data: JsonElement? = null) {
        val frame = buildJsonObject {
            if (includeJsonRpcVersion) put("jsonrpc", "2.0")
            put("id", id.toJson())
            put(
                "error",
                buildJsonObject {
                    put("code", code)
                    put("message", message)
                    if (data != null) put("data", data)
                },
            )
        }
        sendObject(frame)
    }

    private suspend fun runReadLoop() {
        var readFailure: Throwable? = null
        try {
            while (true) {
                val rawLine = process.readLine() ?: break
                val trimmed = rawLine.trim { it.isWhitespace() || it == '\uFEFF' }
                if (trimmed.isEmpty()) continue
                if (onRawLineFastPath != null) {
                    val handled = try {
                        onRawLineFastPath.invoke(trimmed)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        false
                    }
                    if (handled) continue
                }
                val parsed = runCatching { PikAiJson.parseToJsonElement(trimmed) as? JsonObject }.getOrNull()
                if (parsed == null) {
                    onNonJsonLine?.invoke(rawLine)
                    continue
                }
                dispatchIncoming(parsed)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            readFailure = t
        } finally {
            val code = runCatching {
                if (process.exitCode.isCompleted) process.exitCode.await() else null
            }.getOrNull()
            val err = readFailure ?: CliProcessExitedException(code, process.stderrTail())
            var notifyErr: Throwable? = null
            stateLock.withLock {
                closed = true
                if (terminalError == null) terminalError = err
                val terminal = terminalError ?: err
                failAllPendingLocked(terminal)
                if (!closeNotified) {
                    closeNotified = true
                    notifyErr = terminal
                }
            }
            notifyErr?.let { terminal -> runCatching { onClose?.invoke(terminal) } }
        }
    }

    private suspend fun dispatchIncoming(obj: JsonObject) {
        val id = JsonRpcId.fromJsonOrNull(obj["id"])
        val method = obj["method"]?.jsonPrimitive?.contentOrNull
        val params = obj["params"]

        when {
            // Inbound response to one of our requests
            id != null && method == null -> {
                val waiter = stateLock.withLock { pending.remove(id.key()) } ?: return
                val errObj = obj["error"]?.let { it as? JsonObject }
                if (errObj != null) {
                    val code = errObj["code"]?.jsonPrimitive?.intOrNull ?: -32000
                    val msg = errObj["message"]?.jsonPrimitive?.contentOrNull ?: "JSON-RPC error"
                    waiter.completeExceptionally(JsonRpcRemoteException(code, msg, errObj["data"]))
                } else {
                    waiter.complete(obj["result"] ?: JsonNull)
                }
            }
            // Inbound notification (strictly ordered on reader loop)
            id == null && method != null -> {
                try {
                    onNotification(method, params)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    // Isolate notification handler failures so reader loop stays alive.
                }
            }
            // Inbound server->client request (dispatched concurrently so UI prompts never deadlock reader)
            id != null && method != null -> {
                // Start lazily so registration in serverRequestJobs and invokeOnCompletion happen
                // atomically before the coroutine can execute or finish (prevents race/leak).
                val job = scope.launch(start = CoroutineStart.LAZY) {
                    try {
                        val result = onServerRequest(id, method, params)
                        sendResponse(id, result)
                    } catch (ce: CancellationException) {
                        runCatching { sendErrorResponse(id, -32800, "Request cancelled") }
                        throw ce
                    } catch (re: JsonRpcRemoteException) {
                        runCatching { sendErrorResponse(id, re.code, re.remoteMessage, re.data) }
                    } catch (t: Throwable) {
                        runCatching { sendErrorResponse(id, -32000, t.message ?: t.toString()) }
                    }
                }
                val registered = stateLock.withLock {
                    if (closed) {
                        false
                    } else {
                        serverRequestJobs.add(job)
                        true
                    }
                }
                if (!registered) {
                    job.cancel()
                } else {
                    job.invokeOnCompletion {
                        stateLock.withLock { serverRequestJobs.remove(job) }
                    }
                    job.start()
                }
            }
        }
    }

    private fun failAllPendingLocked(err: Throwable) {
        if (pending.isEmpty()) return
        val copy = pending.values.toList()
        pending.clear()
        for (d in copy) {
            d.completeExceptionally(err)
        }
    }
}
