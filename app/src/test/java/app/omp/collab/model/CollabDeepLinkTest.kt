package app.omp.collab.model

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CollabDeepLinkTest {
    @Test
    fun acceptsHttpsDeepLinksWithValidHostAndNonEmptyFragment() {
        val valid = listOf(
            "https://omp.example/collab/room-1#alpha",
            "https://omp.example/session/a%2Fb?x=1&x=2&x=1#frag%2Fment",
            "https://omp.example/session#first#second",
            "https://omp.example/\u8def\u5f84/\u4f1a\u8bdd?\u952e=\u503c&\u952e=\u503c#\u623f\u95f4%2F\u4e00",
            "https://omp.example/#room",
            "HTTPS://OMP.EXAMPLE/path#Room",
            "https://omp.example:8443/path#room",
            "https://127.0.0.1:8443/path#room",
            "https://[2001:db8::1]:443/path#room",
            "https://\u4f8b\u5b50.\u6d4b\u8bd5/path#\u623f\u95f4",
            "https://omp.example/path?query=1#fragment?with=question",
        )

        for (url in valid) {
            assertTrue("Expected valid: $url", CollabDeepLink.isValid(url))
        }
    }

    @Test
    fun rejectsNonHttpsMissingHostMissingFragmentAndUserinfo() {
        val invalid = listOf(
            "",
            "omp.example/path#room",
            "http://omp.example/path#room",
            "ftp://omp.example/path#room",
            "https:/omp.example/path#room",
            "https:///path#room",
            "https://#room",
            "https://omp.example/path",
            "https://omp.example/path#",
            "https://user@omp.example/path#room",
            "https://user:secret@omp.example/path#room",
            "https://omp.example@evil.example/path#room",
            "https://omp%40evil.example/path#room",
        )

        for (url in invalid) {
            assertFalse("Expected invalid: $url", CollabDeepLink.isValid(url))
        }
    }

    @Test
    fun rejectsMalformedHostPortWhitespaceAndControls() {
        val invalid = listOf(
            " https://omp.example/path#room",
            "https://omp.example/path#room ",
            "https://omp.example/path#ro om",
            "https://omp.example/path#room\n",
            "https://omp.example\\@evil.example/path#room",
            "https://-bad.example/path#room",
            "https://bad-.example/path#room",
            "https://bad_host.example/path#room",
            "https://a..b.example/path#room",
            "https://.example/path#room",
            "https://omp.example:/path#room",
            "https://omp.example:0/path#room",
            "https://omp.example:65536/path#room",
            "https://omp.example:abc/path#room",
            "https://999.1.1.1/path#room",
            "https://1.2.3/path#room",
            "https://12345/path#room",
            "https://[::1/path#room",
            "https://[]/path#room",
            "https://[not-ipv6]/path#room",
        )

        for (url in invalid) {
            assertFalse("Expected invalid: $url", CollabDeepLink.isValid(url))
        }
    }
}
