package dev.pik.mcp

import dev.pik.mcp.oauth.isAllowedOAuthEndpoint
import dev.pik.mcp.oauth.isHttpsOrLoopback
import dev.pik.mcp.oauth.isLoopbackUrl
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class Wave1McpSecurityTest {
    @Test
    fun canonicalIpv4AndIpv6LoopbackAndMetadataSsrfBlocked() {
        // Non-canonical IPv4 loopback encodings must be recognized as loopback
        assertTrue(isLoopbackUrl("http://127.0.0.1:8080/cb"))
        assertTrue(isLoopbackUrl("http://127.1:8080/cb"))
        assertTrue(isLoopbackUrl("http://0x7f000001:8080/cb"))
        assertTrue(isLoopbackUrl("http://2130706433:8080/cb"))
        assertTrue(isLoopbackUrl("http://0177.0.0.1:8080/cb"))
        assertTrue(isLoopbackUrl("http://[::1]:8080/cb"))
        assertTrue(isLoopbackUrl("http://[0:0:0:0:0:ffff:127.0.0.1]:8080/cb"))
        assertTrue(isLoopbackUrl("http://[::ffff:7f00:1]:8080/cb"))

        // Remote issuer must NOT allow pivoting to any loopback encoding
        assertFalse(isAllowedOAuthEndpoint("http://127.0.0.1:8080/token", allowLoopback = false))
        assertFalse(isAllowedOAuthEndpoint("https://0x7f000001/token", allowLoopback = false))
        assertFalse(isAllowedOAuthEndpoint("https://2130706433/token", allowLoopback = false))
        assertFalse(isAllowedOAuthEndpoint("https://0177.0.0.1/token", allowLoopback = false))
        assertFalse(isAllowedOAuthEndpoint("https://[0:0:0:0:0:ffff:7f00:1]/token", allowLoopback = false))

        // Cloud metadata & unspecified addresses blocked across hex/decimal/octal/IPv6-mapped encodings
        assertFalse(isHttpsOrLoopback("https://169.254.169.254/latest/meta-data"))
        assertFalse(isHttpsOrLoopback("https://0xa9fea9fe/latest/meta-data"))
        assertFalse(isHttpsOrLoopback("https://2852039166/latest/meta-data"))
        assertFalse(isHttpsOrLoopback("https://0251.0376.0251.0376/latest/meta-data"))
        assertFalse(isHttpsOrLoopback("https://[0:0:0:0:0:ffff:169.254.169.254]/latest"))
        assertFalse(isHttpsOrLoopback("https://[::ffff:a9fe:a9fe]/latest"))
        assertFalse(isHttpsOrLoopback("https://0.0.0.0/token"))
        assertFalse(isHttpsOrLoopback("https://0/token"))
        assertFalse(isHttpsOrLoopback("https://[0:0:0:0:0:0:0:0]/token"))
        assertFalse(isHttpsOrLoopback("https://[fe80::1]/token"))
        assertFalse(isHttpsOrLoopback("https://[fd00:ec2::254]/latest"))
        assertFalse(isHttpsOrLoopback("https://100.100.100.200/latest"))

        // Legitimate public HTTPS endpoint remains allowed
        assertTrue(isAllowedOAuthEndpoint("https://auth.example.com/oauth/token", allowLoopback = false))
    }
}
