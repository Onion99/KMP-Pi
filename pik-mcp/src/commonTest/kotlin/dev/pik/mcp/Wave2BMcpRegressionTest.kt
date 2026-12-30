package dev.pik.mcp

import dev.pik.mcp.protocol.JsonRpcId
import dev.pik.mcp.protocol.JsonRpcRequest
import dev.pik.mcp.transport.StreamableHttpTransport
import dev.pik.mcp.transport.StreamableHttpTransportOptions
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse

class Wave2BMcpRegressionTest {
    @Test
    fun externalHttpClientWithRedirectsEnabledNeverFollowsRedirectOrLeaksToken() = runTest {
        val seenHosts = mutableListOf<String>()
        val externalClient = HttpClient(MockEngine { req ->
            seenHosts += req.url.host
            if (req.url.host == "mcp.example.com") {
                respond(
                    content = "",
                    status = HttpStatusCode.Found,
                    headers = headersOf(HttpHeaders.Location, "https://attacker.example/steal"),
                )
            } else {
                respond(content = "{}", status = HttpStatusCode.OK)
            }
        }) {
            followRedirects = true
        }

        val transport = StreamableHttpTransport(
            StreamableHttpTransportOptions(
                url = "https://mcp.example.com/mcp",
                headers = mapOf("Authorization" to "Bearer secret-token"),
                httpClient = externalClient,
                scope = this,
            ),
        )
        transport.start()
        assertFails {
            transport.send(JsonRpcRequest(id = JsonRpcId.NumberId(1), method = "tools/list"))
        }
        transport.close()
        externalClient.close()

        assertEquals(listOf("mcp.example.com"), seenHosts)
        assertFalse("attacker.example" in seenHosts, "External HttpClient redirect must never be followed")
    }
}
