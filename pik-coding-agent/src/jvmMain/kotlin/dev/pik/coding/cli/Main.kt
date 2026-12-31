package dev.pik.coding.cli

import dev.pik.ai.auth.openBrowserUrl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

public fun main(args: Array<String>) {
    val argList = args.toList()
    val code = runCliFastOrNull(argList) ?: runBlocking { runCli(argList) }
    System.out.flush()
    System.err.flush()
    exitProcess(code)
}

/**
 * Synchronous zero-overhead fast path for `--version`, `--help`, and subcommand `help` invocations.
 */
public fun runCliFastOrNull(args: List<String>): Int? = runCliFastOrNull(args, JvmCliHost)

public suspend fun runCli(args: List<String>): Int = runCli(args, JvmCliHost)

internal object JvmCliHost : CliHost {
    override val isInteractiveTty: Boolean
        get() = dev.pik.tui.core.isJvmInteractiveTty()

    override val authTerminal: AuthTerminal
        get() = JvmAuthTerminal()

    override fun writeStdout(text: String) {
        print(text)
    }

    override fun writeStdoutLine(text: String) {
        println(text)
    }

    override fun flushStdout() {
        System.out.flush()
    }

    override fun writeStderr(text: String) {
        System.err.print(text)
    }

    override fun writeStderrLine(text: String) {
        System.err.println(text)
    }

    override fun flushStderr() {
        System.err.flush()
    }

    override fun openBufferedStdout(bufferBytes: Int): BufferedCliStdout =
        JvmBufferedCliStdout(BufferedOutputStream(System.out, bufferBytes))

    override suspend fun readInteractiveLine(): String? =
        withContext(Dispatchers.IO) { System.console()?.readLine() }

    private val stdinLineReader by lazy {
        BufferedReader(InputStreamReader(System.`in`, StandardCharsets.UTF_8))
    }

    override suspend fun readStdinLine(): String? =
        withContext(Dispatchers.IO) { stdinLineReader.readLine() }

    override suspend fun readPipedStdinText(maxBytes: Int): String =
        withContext(Dispatchers.IO) { readBoundedStdinText(maxBytes) }

    override fun registerShutdownHook(onShutdown: suspend () -> Unit): () -> Unit {
        val ran = AtomicBoolean(false)
        val hook = Thread({
            if (ran.compareAndSet(false, true)) {
                runCatching {
                    runBlocking {
                        withTimeoutOrNull(5_000L) { onShutdown() }
                    }
                }
            }
        }, "pik-cli-shutdown")
        runCatching { Runtime.getRuntime().addShutdownHook(hook) }
        return {
            ran.set(true)
            runCatching { Runtime.getRuntime().removeShutdownHook(hook) }
        }
    }
}

private class JvmBufferedCliStdout(
    private val out: BufferedOutputStream,
) : BufferedCliStdout {
    override fun write(text: String): Int {
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        out.write(bytes)
        return bytes.size
    }

    override fun flush() {
        out.flush()
    }
}

private fun readBoundedStdinText(maxBytes: Int): String {
    val input = System.`in`
    val out = ByteArrayOutputStream()
    val buf = ByteArray(8192)
    var total = 0
    while (true) {
        val n = input.read(buf)
        if (n <= 0) break
        total += n
        if (total > maxBytes) {
            throw IllegalArgumentException("Piped stdin exceeds ${maxBytes / (1024 * 1024)}MB limit")
        }
        out.write(buf, 0, n)
    }
    return out.toString(StandardCharsets.UTF_8.name())
}

private class JvmAuthTerminal : AuthTerminal {
    private val reader by lazy { BufferedReader(InputStreamReader(System.`in`, StandardCharsets.UTF_8)) }

    override val isInteractive: Boolean
        get() = System.console() != null

    override fun stdout(text: String) {
        print(text)
        System.out.flush()
    }

    override fun stderr(text: String) {
        System.err.print(text)
        System.err.flush()
    }

    override suspend fun readLine(prompt: String): String? = withContext(Dispatchers.IO) {
        val console = System.console()
        if (console != null) {
            console.readLine("%s", prompt)
        } else {
            System.err.print(prompt)
            System.err.flush()
            reader.readLine()
        }
    }

    override suspend fun readSecret(prompt: String): String? = withContext(Dispatchers.IO) {
        val console = System.console()
        if (console != null) {
            console.readPassword("%s", prompt)?.concatToString()
        } else {
            System.err.print(prompt)
            System.err.flush()
            reader.readLine()
        }
    }

    override fun openBrowser(url: String): Boolean = openBrowserUrl(url)
}
