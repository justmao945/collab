package app.collab.model

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebUrlTest {
    @Test
    fun acceptsHttpsUrlsWithValidHosts() {
        val valid = listOf(
            "https://example.com",
            "https://example.com/",
            "https://example.com/path",
            "https://example.com/path?",
            "https://example.com/path#",
            "https://example.com?query=1",
            "https://example.com/collab/room-1#alpha",
            "https://example.com/session/a%2Fb?x=1&x=2&x=1#frag%2Fment",
            "https://example.com/session#first#second",
            "https://example.com/\u8def\u5f84/\u4f1a\u8bdd?\u952e=\u503c&\u952e=\u503c#\u623f\u95f4%2F\u4e00",
            "https://example.com/#room",
            "HTTPS://EXAMPLE.COM/path#Room",
            "https://example.com:8443/path#room",
            "https://127.0.0.1:8443/path#room",
            "https://[2001:db8::1]:443/path#room",
            "https://\u4f8b\u5b50.\u6d4b\u8bd5/path#\u623f\u95f4",
            "https://example.com/path?query=1#fragment?with=question",
        )

        for (url in valid) {
            assertTrue("Expected valid: $url", WebUrl.isValid(url))
        }
    }

    @Test
    fun rejectsNonHttpsMissingHostAndUserinfo() {
        val invalid = listOf(
            "",
            "example.com/path#room",
            "http://example.com/path#room",
            "ftp://example.com/path#room",
            "https:/example.com/path#room",
            "https:///path#room",
            "https://#room",
            "https://user@example.com/path#room",
            "https://user:secret@example.com/path#room",
            "https://example.com@evil.example/path#room",
            "https://user%40evil.example/path#room",
        )

        for (url in invalid) {
            assertFalse("Expected invalid: $url", WebUrl.isValid(url))
        }
    }

    @Test
    fun rejectsMalformedHostPortWhitespaceAndControls() {
        val invalid = listOf(
            " https://example.com/path#room",
            "https://example.com/path#room ",
            "https://example.com/path#ro om",
            "https://example.com/path#room\n",
            "https://example.com\\@evil.example/path#room",
            "https://-bad.example/path#room",
            "https://bad-.example/path#room",
            "https://bad_host.example/path#room",
            "https://a..b.example/path#room",
            "https://.example/path#room",
            "https://example.com:/path#room",
            "https://example.com:0/path#room",
            "https://example.com:65536/path#room",
            "https://example.com:abc/path#room",
            "https://999.1.1.1/path#room",
            "https://1.2.3/path#room",
            "https://12345/path#room",
            "https://[::1/path#room",
            "https://[]/path#room",
            "https://[not-ipv6]/path#room",
        )

        for (url in invalid) {
            assertFalse("Expected invalid: $url", WebUrl.isValid(url))
        }
    }
}
