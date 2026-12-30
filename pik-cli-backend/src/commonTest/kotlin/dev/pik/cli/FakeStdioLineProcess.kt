package dev.pik.cli

import dev.pik.cli.process.CliProcessExitedException
import dev.pik.cli.process.LineProcessOptions
import dev.pik.cli.process.StdioLineProcess
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlin.concurrent.Volatile

/**
 * Deterministic in-memory [StdioLineProcess] for unit testing bidirectional NDJSON / JSON-RPC protocols.
 */
public class FakeStdioLineProcess(
    public val options: LineProcessOptions = LineProcessOptions(command = "fake"),
    private val onStdinLine: (suspend FakeStdioLineProcess.(String) -> Unit)? = null,
    private val onStdinClosed: (suspend FakeStdioLineProcess.() -> Unit)? = null,
) : StdioLineProcess {
    private val stdoutChannel = Channel<String>(Channel.UNLIMITED)
    public val writtenLines: MutableList<String> = mutableListOf()
    private val stderrBuf = StringBuilder()

    @Volatile
    private var activeDebugLogSink: ((String, String) -> Unit)? = options.debugLogSink

    @Volatile
    private var alive = true

    @Volatile
    public var closeCalled: Boolean = false
        private set

    override val exitCode: CompletableDeferred<Int> = CompletableDeferred()

    override val isAlive: Boolean
        get() = alive

    override fun setDebugLogSink(sink: ((direction: String, line: String) -> Unit)?) {
        activeDebugLogSink = sink
    }

    public fun emitStdout(line: String) {
        activeDebugLogSink?.invoke("<-", line)
        stdoutChannel.trySend(line)
    }

    public fun appendStderr(text: String) {
        stderrBuf.append(text)
    }

    public fun finish(code: Int = 0) {
        alive = false
        exitCode.complete(code)
        stdoutChannel.close()
    }

    override suspend fun readLine(): String? = stdoutChannel.receiveCatching().getOrNull()

    override suspend fun writeLine(line: String) {
        if (!alive) throw CliProcessExitedException(if (exitCode.isCompleted) exitCode.await() else null, stderrTail())
        activeDebugLogSink?.invoke("->", line)
        writtenLines += line
        onStdinLine?.invoke(this, line)
    }

    override fun closeStdin() {
        // Note: suspending onStdinClosed isn't invoked here; tests can trigger finish() from onStdinLine.
    }

    override fun stderrTail(): String = stderrBuf.toString()

    override suspend fun close(graceMs: Long, destroyGraceMs: Long) {
        closeCalled = true
        alive = false
        if (!exitCode.isCompleted) exitCode.complete(0)
        stdoutChannel.close()
    }
}
