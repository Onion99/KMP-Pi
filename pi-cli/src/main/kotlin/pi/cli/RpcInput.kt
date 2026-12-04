package pi.cli

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import kotlin.concurrent.thread
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.runBlocking

internal class StdinFailure : IOException("Could not read from stdin.")

internal fun readRpcInput(stdin: InputStream): ReceiveChannel<ByteArray> {
    val frames = Channel<ByteArray>()
    // A native read on stdin can stay blocked while the CLI is shutting down.
    thread(name = "kmp-pi-rpc-reader", isDaemon = true) {
        try {
            val input = stdin.buffered()
            runBlocking {
                while (true) frames.send(input.readFrame() ?: break)
            }
        } catch (_: IOException) {
            frames.close(StdinFailure())
        } catch (_: CancellationException) {
            // The command loop closed the channel.
        } finally {
            frames.close()
        }
    }
    return frames
}

private fun InputStream.readFrame(): ByteArray? {
    val frame = ByteArrayOutputStream()
    while (true) {
        when (val byte = read()) {
            -1 -> return null
            '\n'.code -> return frame.toByteArray()
            else -> frame.write(byte)
        }
    }
}
