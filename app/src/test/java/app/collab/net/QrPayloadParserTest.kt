package app.collab.net

import app.collab.TEST_CHANNEL_KEY
import app.collab.model.NodeEndpoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class QrPayloadParserTest {
    private fun qr(
        v: String = "2",
        nodeId: String = "node-1",
        name: String = "Test Node",
        key: String = TEST_CHANNEL_KEY,
        endpoints: String = """[{"type":"lan","url":"ws://192.168.1.20:7443"},""" +
            """{"type":"relay","url":"ws://relay.example.com:7443"}]""",
        code: String = "one-time",
    ) = """{"v":$v,"nodeId":"$nodeId","name":"$name","key":"$key","endpoints":$endpoints,"code":"$code"}"""

    @Test
    fun parsesV2PayloadWithLanAndRelayEndpointsInOrder() {
        val parsed = QrPayloadParser.parse(qr())
        assertEquals("node-1", parsed.nodeId)
        assertEquals("Test Node", parsed.name)
        assertEquals(TEST_CHANNEL_KEY, parsed.key)
        assertEquals("one-time", parsed.code)
        assertEquals(
            listOf(
                NodeEndpoint("lan", "ws://192.168.1.20:7443"),
                NodeEndpoint("relay", "ws://relay.example.com:7443"),
            ),
            parsed.endpoints,
        )
    }

    @Test
    fun normalizesEndpointHostsAndIpv6Literals() {
        assertEquals(
            "ws://example.com:7443",
            QrPayloadParser.normalizeEndpointUrl("WS://Example.COM:7443"),
        )
        assertEquals("ws://[::1]:7443", QrPayloadParser.normalizeEndpointUrl("ws://[::1]:7443"))
    }

    @Test
    fun rejectsExactKeyMVPayloadsAndInvalidFields() {
        val invalid = listOf(
            """{"v":1,"nodeId":"node-1","name":"N","key":"$TEST_CHANNEL_KEY","endpoints":[{"type":"lan","url":"ws://h:1"}],"code":"c"}""",
            """{"v":3,"nodeId":"node-1","name":"N","key":"$TEST_CHANNEL_KEY","endpoints":[{"type":"lan","url":"ws://h:1"}],"code":"c"}""",
            """{"v":"2","nodeId":"node-1","name":"N","key":"$TEST_CHANNEL_KEY","endpoints":[{"type":"lan","url":"ws://h:1"}],"code":"c"}""",
            qr(nodeId = ""),
            qr(nodeId = "-bad"),
            qr(nodeId = "bad node"),
            qr(nodeId = "a".repeat(65)),
            qr(name = ""),
            qr(name = "n".repeat(101)),
            qr(key = "not-base64"),
            qr(key = "AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE"),
            qr(key = "AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEAAAA="),
            qr(code = ""),
            qr(code = "bad code"),
            qr(code = "bad\\ncode"),
            qr(code = "c".repeat(257)),
            qr(endpoints = "[]"),
            qr(endpoints = """[{"type":"lan","url":"ws://h:1","extra":true}]"""),
            qr(endpoints = """[{"type":"mesh","url":"ws://h:1"}]"""),
            qr(endpoints = """{}"""),
            qr(endpoints = """[{"type":"lan","url":"http://h:1"}]"""),
            qr(endpoints = """[{"type":"lan","url":"wss://h:1"}]"""),
            qr(endpoints = """[{"type":"lan","url":"ws://h:1/api"}]"""),
            qr(endpoints = """[{"type":"lan","url":"ws://h:1?x=1"}]"""),
            qr(endpoints = """[{"type":"lan","url":"ws://h:1#frag"}]"""),
            qr(endpoints = """[{"type":"lan","url":"ws://user:pass@h:1"}]"""),
            qr(endpoints = """[{"type":"lan","url":"ws://h"}]"""),
            qr(endpoints = """[{"type":"lan","url":"ws://:7443"}]"""),
            qr(endpoints = """[{"type":"lan","url":"ws://h:0"}]"""),
            // Missing/extra top-level keys.
            """{"v":2,"nodeId":"node-1","name":"N","key":"$TEST_CHANNEL_KEY","endpoints":[{"type":"lan","url":"ws://h:1"}]}""",
            """{"v":2,"nodeId":"node-1","name":"N","key":"$TEST_CHANNEL_KEY","endpoints":[{"type":"lan","url":"ws://h:1"}],"code":"c","origin":"ws://h:1"}""",
            """{"v":2,"origin":"ws://h:1","code":"c","name":"n"}""",
            "not json",
        )
        for (raw in invalid) {
            assertThrows("Expected invalid QR: $raw", QrFormatException::class.java) {
                QrPayloadParser.parse(raw)
            }
        }
    }
}
