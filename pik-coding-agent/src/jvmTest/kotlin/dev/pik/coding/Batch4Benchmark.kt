package dev.pik.coding

import dev.pik.agent.Agent
import dev.pik.agent.AgentEvent
import dev.pik.agent.AgentInitialState
import dev.pik.agent.AgentOptions
import dev.pik.agent.toAgentMessage
import dev.pik.ai.api.FauxProvider
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.BuiltInModels
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.UserMessage
import dev.pik.coding.platform.defaultFileSystem
import dev.pik.coding.session.SessionManager
import dev.pik.coding.tools.ReadTool
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.attribute.FileTime

/** Run this same class against either set of JVM jars. Each process uses its own temporary files. */
object Batch4Benchmark {
    @JvmStatic
    fun main(args: Array<String>) = runBlocking {
        val root = Files.createTempDirectory("pik-batch4")
        try {
            val dir = Files.createDirectory(root.resolve("sessions"))
            repeat(1024) {
                Files.writeString(dir.resolve("$it.jsonl"),
                    """{"type":"session","id":"$it","timestamp":"2026","cwd":"/repo"}""" + "\n")
            }
            val file = root.resolve("data.txt")
            val payload = buildString { repeat(100_000) { append(it.toString().padEnd(63, '-')).append('\n') } }
            Files.writeString(file, payload)
            val requests = (0 until 100_000 step 500).map { start ->
                buildJsonObject { put("path", "data.txt"); put("offset", start + 1); put("limit", 500) }
            }
            val initial = List(10_000) { UserMessage("message-$it").toAgentMessage() }
            val incoming = initial.take(1000)
            val provider = FauxProvider(scope = this) { model, _, _ ->
                AssistantMessage(content = listOf(TextContent("ok")), api = model.api,
                    provider = model.provider, model = model.id, stopReason = StopReason.STOP)
            }
            val bean = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
            @Suppress("DEPRECATION")
            val tid = Thread.currentThread().id
            fun measure(name: String, output: Boolean, block: () -> Int) {
                val start = bean.getThreadAllocatedBytes(tid)
                val t = System.nanoTime()
                val count = block()
                val nanos = System.nanoTime() - t
                val allocated = bean.getThreadAllocatedBytes(tid) - start
                if (output) println("$name $nanos $allocated $count")
            }
            var previous = SessionManager.list(dir.toString()).associateBy { it.path }
            repeat(4) { round ->
                Files.setLastModifiedTime(dir.resolve("9.jsonl"), FileTime.fromMillis(10000L + 2000 * round))
                measure("list", round == 3) {
                    val next = SessionManager.list(dir.toString())
                    check(next.size == 1024 && next.single { it.id == "9" }.modifiedMs == 10000L + 2000 * round)
                    val misses = next.count { previous[it.path] !== it }
                    previous = next.associateBy { it.path }
                    misses
                }
                val reader = ReadTool(root.toString(), defaultFileSystem())
                measure("pages", round == 3) {
                    runBlocking {
                        for ((i, request) in requests.withIndex()) {
                            val result = reader.execute("page", request)
                            val text = (result.content.first() as TextContent).text.substringBefore("\n\n[")
                            check(text.length == 31999 && payload.regionMatches(i * 32000, text, 0, text.length))
                        }
                    }
                    requests.size
                }
                val agent = Agent(AgentOptions(initialState = AgentInitialState(
                    model = BuiltInModels.all.first(), messages = initial), streamFn = provider::stream))
                var events = 0
                agent.subscribe { if (it is AgentEvent.MessageEnd) events++ }
                val before = agent.messages
                measure("prompt", round == 3) {
                    runBlocking { agent.prompt(incoming) }
                    check(before.size == 10000 && agent.messages.size == 11001 && events == 1001)
                    check(agent.messages.subList(10000, 11000) == incoming)
                    events
                }
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}
