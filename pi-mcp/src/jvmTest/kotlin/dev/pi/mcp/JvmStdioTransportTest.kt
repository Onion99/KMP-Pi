package dev.pi.mcp

import dev.pi.mcp.client.McpClient
import dev.pi.mcp.client.McpClientOptions
import dev.pi.mcp.protocol.JsonRpcRequest
import dev.pi.mcp.protocol.JsonRpcSuccessResponse
import dev.pi.mcp.protocol.LATEST_PROTOCOL_VERSION
import dev.pi.mcp.protocol.McpContentBlock
import dev.pi.mcp.protocol.encodeJsonRpcMessageToString
import dev.pi.mcp.protocol.parseJsonRpcMessage
import dev.pi.mcp.transport.StdioTransportOptions
import dev.pi.mcp.transport.createStdioTransport
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Tiny child-process stdio MCP server invoked by [JvmStdioTransportTest] to verify real OS pipe framing.
 */
object MockStdioMcpServer {
    @JvmStatic
    fun main(args: Array<String>) {
        val reader = BufferedReader(InputStreamReader(System.`in`, Charsets.UTF_8))
        while (true) {
            val line = reader.readLine() ?: break
            if (line.isBlank()) continue
            val msg = parseJsonRpcMessage(line)
            if (msg is JsonRpcRequest) {
                val response = when (msg.method) {
                    "initialize" -> JsonRpcSuccessResponse(
                        msg.id,
                        buildJsonObject {
                            put("protocolVersion", LATEST_PROTOCOL_VERSION)
                            put("capabilities", buildJsonObject { put("tools", buildJsonObject {}) })
                            put("serverInfo", buildJsonObject { put("name", "jvm-stdio-mock"); put("version", "1.0") })
                        },
                    )
                    "tools/list" -> JsonRpcSuccessResponse(
                        msg.id,
                        buildJsonObject {
                            put("tools", buildJsonArray {
                                add(buildJsonObject {
                                    put("name", "echo")
                                    put("description", "Echoes message")
                                    put("inputSchema", buildJsonObject {
                                        put("type", "object")
                                        put("properties", buildJsonObject {
                                            put("msg", buildJsonObject { put("type", "string") })
                                        })
                                    })
                                })
                            })
                        },
                    )
                    "tools/call" -> {
                        val txt = msg.params?.get("arguments")?.jsonObject?.get("msg")?.jsonPrimitive?.contentOrNull.orEmpty()
                        JsonRpcSuccessResponse(
                            msg.id,
                            buildJsonObject {
                                put("content", buildJsonArray {
                                    add(buildJsonObject {
                                        put("type", "text")
                                        put("text", "stdio-echo:$txt")
                                    })
                                })
                            },
                        )
                    }
                    else -> JsonRpcSuccessResponse(msg.id, buildJsonObject {})
                }
                println(encodeJsonRpcMessageToString(response))
                System.out.flush()
            }
        }
    }
}

class JvmStdioTransportTest {
    @Test
    fun connectsAndCallsRealSubprocessStdioMcpServer() = runBlocking {
        val javaBin = File(System.getProperty("java.home"), "bin" + File.separator + "java").absolutePath
        val classpath = System.getProperty("java.class.path")
        val transport = createStdioTransport(
            StdioTransportOptions(
                command = javaBin,
                args = listOf("-cp", classpath, MockStdioMcpServer::class.java.name),
            ),
        )
        val client = McpClient(McpClientOptions(requestTimeoutMs = 15_000L))
        try {
            client.connect(transport)
            assertEquals("jvm-stdio-mock", client.serverInfo?.name)
            val tools = client.listTools()
            assertEquals(listOf("echo"), tools.map { it.name })
            val res = client.callTool("echo", buildJsonObject { put("msg", "hello-pipe") })
            assertEquals("stdio-echo:hello-pipe", (res.content.first() as McpContentBlock.Text).text)
        } finally {
            client.close()
        }
    }
}
