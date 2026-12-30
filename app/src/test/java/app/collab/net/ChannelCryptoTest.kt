package app.collab.net

import java.util.Base64
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ChannelCryptoTest {
    private fun b64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    private val key = ByteArray(32) { 0x01 }
    private val nonce = ByteArray(16) { 0x02 }
    private val clientNonce = ByteArray(16) { 0x03 }
    private val saltA = ByteArray(32) { 0x04 }
    private val saltN = ByteArray(32) { 0x05 }
    private val frameNonce = ByteArray(12) { 0x0A }

    @Test
    fun sharedConformanceVectorsMatchGoImplementation() {
        assertEquals("AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=", b64(key))
        assertEquals("AgICAgICAgICAgICAgICAg==", b64(nonce))
        assertEquals("AwMDAwMDAwMDAwMDAwMDAw==", b64(clientNonce))
        assertEquals("BAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQ=", b64(saltA))
        assertEquals("BQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQU=", b64(saltN))
        assertEquals("CgoKCgoKCgoKCgoK", b64(frameNonce))

        val accessKey = ChannelCrypto.accessKey(key)
        assertEquals("maErY3U2wr4z89Dpjs6b4MCSB55Q94ofKHcAi5iAalc=", b64(accessKey))

        val helloMac = ChannelCrypto.helloMac(accessKey, nonce, clientNonce)
        assertEquals("fbH9z47Rt4a59UCj3dxZjRSyDsULOBvlALovGveXFAc=", b64(helloMac))

        val connKey = ChannelCrypto.connectionKey(key, saltA, saltN)
        assertEquals("1bGsdXeb/0Y51cCZq3IkkdwEVGg25T4okN4/0Irx4Us=", b64(connKey))

        val frame = ChannelCrypto.sealFrame(
            connKey = connKey,
            seq = 1,
            dir = ChannelCrypto.DIR_APP_TO_NODE.toByte(),
            plaintext = "collab".toByteArray(Charsets.UTF_8),
            nonce = frameNonce,
        )
        assertEquals("AQAAAAAAAAABCgoKCgoKCgoKCgoKfkWR/5/P1JtfXxI7/tNKWTUj/meWKg==", b64(frame))

        val opened = ChannelCrypto.openFrame(
            connKey,
            frame,
            ChannelCrypto.DIR_APP_TO_NODE.toByte(),
            lastSeq = 0,
        )
        assertEquals(1L, opened.seq)
        assertArrayEquals("collab".toByteArray(Charsets.UTF_8), opened.plaintext)
    }

    @Test
    fun hkdfMatchesRfc5869TestCaseOne() {
        val ikm = ByteArray(22) { 0x0b }
        val salt = ByteArray(13) { (it + 0x00).toByte() }
        val info = ByteArray(10) { (it + 0xf0).toByte() }
        val okm = ChannelCrypto.hkdfSha256(ikm, salt, info, 42)
        assertArrayEquals(
            hex("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865"),
            okm,
        )
    }

    @Test
    fun senderReceiverRoundTripIncrementsSequencePerDirection() {
        val connKey = ChannelCrypto.connectionKey(key, saltA, saltN)
        val sender = SealedFrameSender(connKey, ChannelCrypto.DIR_APP_TO_NODE.toByte())
        val receiver = SealedFrameReceiver(connKey, ChannelCrypto.DIR_APP_TO_NODE.toByte())

        val first = sender.seal("one".toByteArray())
        val second = sender.seal("two".toByteArray())
        assertArrayEquals("one".toByteArray(), receiver.open(first))
        assertArrayEquals("two".toByteArray(), receiver.open(second))

        val expired = assertThrows(ChannelFrameException::class.java) { receiver.open(first) }
        assertEquals(ChannelCloseCodes.CRYPTO_FAILURE, expired.closeCode)
    }

    @Test
    fun frameRejectionsUseCloseCode4410AndOversize4409() {
        val connKey = ChannelCrypto.connectionKey(key, saltA, saltN)
        val dir = ChannelCrypto.DIR_NODE_TO_APP.toByte()
        val valid = ChannelCrypto.sealFrame(connKey, 1, dir, "payload".toByteArray(), frameNonce)

        fun rejected(frame: ByteArray, lastSeq: Long = 0): ChannelFrameException =
            assertThrows(ChannelFrameException::class.java) {
                ChannelCrypto.openFrame(connKey, frame, dir, lastSeq)
            }

        // Wrong version.
        val wrongVersion = valid.copyOf().also { it[0] = 2 }
        assertEquals(ChannelCloseCodes.CRYPTO_FAILURE, rejected(wrongVersion).closeCode)

        // Non-increasing sequence.
        assertEquals(ChannelCloseCodes.CRYPTO_FAILURE, rejected(valid, lastSeq = 1).closeCode)
        assertEquals(ChannelCloseCodes.CRYPTO_FAILURE, rejected(valid, lastSeq = 5).closeCode)

        // Tampered tag and tampered ciphertext.
        val tamperedTag = valid.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 0x01).toByte() }
        assertEquals(ChannelCloseCodes.CRYPTO_FAILURE, rejected(tamperedTag).closeCode)
        val tamperedBody = valid.copyOf().also { it[9 + ChannelCrypto.NONCE_BYTES + 1] = 0x7F }
        assertEquals(ChannelCloseCodes.CRYPTO_FAILURE, rejected(tamperedBody).closeCode)

        // Wrong direction fails AEAD.
        val wrongDir = assertThrows(ChannelFrameException::class.java) {
            ChannelCrypto.openFrame(connKey, valid, ChannelCrypto.DIR_APP_TO_NODE.toByte(), 0)
        }
        assertEquals(ChannelCloseCodes.CRYPTO_FAILURE, wrongDir.closeCode)

        // Sealed frame longer than 8 MiB.
        val oversized = ByteArray(ChannelCrypto.MAX_FRAME_BYTES + 1)
        assertEquals(ChannelCloseCodes.TOO_LARGE, rejected(oversized).closeCode)
    }

    @Test
    fun senderRejectsOversizedFrame() {
        val connKey = ChannelCrypto.connectionKey(key, saltA, saltN)
        val tooLarge = ByteArray(ChannelCrypto.MAX_FRAME_BYTES)
        val sender = SealedFrameSender(connKey, ChannelCrypto.DIR_APP_TO_NODE.toByte())
        val error = assertThrows(ChannelFrameException::class.java) { sender.seal(tooLarge) }
        assertEquals(ChannelCloseCodes.TOO_LARGE, error.closeCode)
    }

    @Test
    fun controlFramesEncodeCompactJsonAndParseStrictly() {
        val challenge = ChannelControlFrame.Challenge(v = 1, nonce = nonce)
        val parsedChallenge = ChannelControlCodec.parse(ChannelControlCodec.encode(challenge))
        assertTrue(parsedChallenge is ChannelControlFrame.Challenge)
        assertArrayEquals(nonce, (parsedChallenge as ChannelControlFrame.Challenge).nonce)
        assertEquals(
            """{"type":"challenge","v":1,"nonce":"AgICAgICAgICAgICAgICAg=="}""",
            ChannelControlCodec.encode(challenge),
        )

        val hello = ChannelControlFrame.Hello(
            v = 1,
            nodeId = "node-1",
            clientNonce = clientNonce,
            saltA = saltA,
            mac = ByteArray(32) { 0x07 },
        )
        val parsedHello = ChannelControlCodec.parse(ChannelControlCodec.encode(hello))
        assertTrue(parsedHello is ChannelControlFrame.Hello)
        assertEquals("node-1", (parsedHello as ChannelControlFrame.Hello).nodeId)
        assertArrayEquals(clientNonce, parsedHello.clientNonce)
        assertArrayEquals(saltA, parsedHello.saltA)
        assertArrayEquals(ByteArray(32) { 0x07 }, parsedHello.mac)

        val welcome = ChannelControlFrame.Welcome(1, saltN, "Node", "1.0")
        val parsedWelcome = ChannelControlCodec.parse(ChannelControlCodec.encode(welcome))
        assertTrue(parsedWelcome is ChannelControlFrame.Welcome)
        parsedWelcome as ChannelControlFrame.Welcome
        assertEquals(1, parsedWelcome.v)
        assertArrayEquals(saltN, parsedWelcome.saltN)
        assertEquals("Node", parsedWelcome.nodeName)
        assertEquals("1.0", parsedWelcome.version)
        assertEquals("""{"type":"ping"}""", ChannelControlCodec.encode(ChannelControlFrame.Ping))
        assertEquals(ChannelControlFrame.Pong, ChannelControlCodec.parse("""{"type":"pong"}"""))

        val invalid = listOf(
            "not json",
            "[]",
            """{"v":1}""",
            """{"type":"other"}""",
            """{"type":"challenge","v":2,"nonce":"AgICAgICAgICAgICAgICAg=="}""",
            """{"type":"challenge","v":1,"nonce":"short"}""",
            """{"type":"challenge","v":1}""",
            """{"type":"welcome","v":1,"saltN":"BQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQU=","nodeName":"N"}""",
        )
        for (raw in invalid) {
            val error = assertThrows("Expected invalid control frame: $raw", ChannelFrameException::class.java) {
                ChannelControlCodec.parse(raw)
            }
            assertEquals(ChannelCloseCodes.BAD_FRAME, error.closeCode)
        }
    }

    @Test
    fun keyAndBase64ValidationRequiresStandardPaddedEncoding() {
        assertEquals(32, ChannelCrypto.decodeKey("AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=").size)
        assertThrows(ChannelFrameException::class.java) { ChannelCrypto.decodeKey("AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE") }
        assertThrows(ChannelFrameException::class.java) {
            ChannelCrypto.decodeKey("AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEAAAA=")
        }
        assertThrows(IllegalArgumentException::class.java) { ChannelCrypto.decodeBase64Strict("ab-_") }
    }

    private fun hex(value: String): ByteArray =
        ByteArray(value.length / 2) { index ->
            value.substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }
}
