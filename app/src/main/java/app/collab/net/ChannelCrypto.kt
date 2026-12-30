package app.collab.net

import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

object ChannelCloseCodes {
    const val BAD_FRAME = 4400
    const val AUTH_FAILED = 4401
    const val UNKNOWN_NODE = 4404
    const val TOO_LARGE = 4409
    const val CRYPTO_FAILURE = 4410
    const val TOO_MANY_CONNECTIONS = 4429
    const val NODE_OFFLINE = 4500
    const val NODE_REPLACED = 4501
}

class ChannelFrameException(val closeCode: Int, message: String) : Exception(message)

data class OpenedSealedFrame(val seq: Long, val plaintext: ByteArray)

/** Collab sealed channel v1 primitives: HMAC, HKDF, AES-256-GCM sealed frames, JSON control frames. */
object ChannelCrypto {
    const val FRAME_VERSION = 1
    const val DIR_APP_TO_NODE = 0x01
    const val DIR_NODE_TO_APP = 0x02
    const val KEY_BYTES = 32
    const val NONCE_BYTES = 12
    const val TAG_BITS = 128
    const val TAG_BYTES = 16
    const val HEADER_BYTES = 1 + 8 + NONCE_BYTES
    const val MAX_FRAME_BYTES = 8 * 1024 * 1024
    const val MAX_REQUEST_BODY_BYTES = 1024 * 1024
    const val ACCESS_KEY_INFO = "collab/channel-access"
    const val CONN_KEY_INFO = "collab/channel/v1"

    private val encoder = Base64.getEncoder()
    private val decoder = Base64.getDecoder()
    private val base64Pattern = Regex("^[A-Za-z0-9+/]*={0,2}$")

    fun randomBytes(size: Int, random: SecureRandom = SecureRandom()): ByteArray =
        ByteArray(size).also { random.nextBytes(it) }

    fun encodeBase64(bytes: ByteArray): String = encoder.encodeToString(bytes)

    /** Decodes STANDARD base64 with mandatory canonical padding. */
    fun decodeBase64Strict(text: String): ByteArray {
        if (text.isEmpty() || text.length % 4 != 0 || !base64Pattern.matches(text)) {
            throw IllegalArgumentException("Invalid base64 value.")
        }
        val decoded = try {
            decoder.decode(text)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("Invalid base64 value.", e)
        }
        if (encoder.encodeToString(decoded) != text) {
            throw IllegalArgumentException("Non-canonical base64 value.")
        }
        return decoded
    }

    fun decodeKey(keyBase64: String): ByteArray {
        val bytes = try {
            decodeBase64Strict(keyBase64)
        } catch (e: IllegalArgumentException) {
            throw ChannelFrameException(ChannelCloseCodes.BAD_FRAME, "Invalid node channel key.")
        }
        if (bytes.size != KEY_BYTES) {
            throw ChannelFrameException(ChannelCloseCodes.BAD_FRAME, "Node channel key must be 32 bytes.")
        }
        return bytes
    }

    fun hmacSha256(key: ByteArray, vararg messages: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        for (message in messages) mac.update(message)
        return mac.doFinal()
    }

    /** RFC 5869 HKDF with SHA-256 and info bound to the channel protocol version. */
    fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int = KEY_BYTES): ByteArray {
        require(length in 1..(255 * 32)) { "Invalid HKDF output length." }
        val effectiveSalt = if (salt.isEmpty()) ByteArray(32) else salt
        val prk = hmacSha256(effectiveSalt, ikm)
        val okm = ByteArray(length)
        var previous = ByteArray(0)
        var offset = 0
        var counter = 1
        while (offset < length) {
            previous = hmacSha256(prk, previous, info, byteArrayOf(counter.toByte()))
            val take = minOf(previous.size, length - offset)
            System.arraycopy(previous, 0, okm, offset, take)
            offset += take
            counter++
        }
        return okm
    }

    fun accessKey(key: ByteArray): ByteArray =
        hmacSha256(key, ACCESS_KEY_INFO.toByteArray(Charsets.US_ASCII))

    fun helloMac(accessKey: ByteArray, nonce: ByteArray, clientNonce: ByteArray): ByteArray =
        hmacSha256(accessKey, nonce, clientNonce)

    fun connectionKey(key: ByteArray, saltA: ByteArray, saltN: ByteArray): ByteArray =
        hkdfSha256(
            ikm = key,
            salt = saltA + saltN,
            info = CONN_KEY_INFO.toByteArray(Charsets.US_ASCII),
            length = KEY_BYTES,
        )

    fun sealFrame(
        connKey: ByteArray,
        seq: Long,
        dir: Byte,
        plaintext: ByteArray,
        nonce: ByteArray = randomBytes(NONCE_BYTES),
    ): ByteArray {
        require(seq > 0) { "Sealed frame sequence starts at 1." }
        require(dir == DIR_APP_TO_NODE.toByte() || dir == DIR_NODE_TO_APP.toByte()) {
            "Invalid sealed frame direction."
        }
        require(nonce.size == NONCE_BYTES) { "Sealed frame nonce must be 12 bytes." }
        val header = ByteArray(9)
        header[0] = FRAME_VERSION.toByte()
        writeLongBe(header, 1, seq)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(connKey, "AES"),
            GCMParameterSpec(TAG_BITS, nonce),
        )
        cipher.updateAAD(header + dir)
        val ciphertext = cipher.doFinal(plaintext)
        val frame = ByteArray(1 + 8 + NONCE_BYTES + ciphertext.size)
        System.arraycopy(header, 0, frame, 0, header.size)
        System.arraycopy(nonce, 0, frame, 9, NONCE_BYTES)
        System.arraycopy(ciphertext, 0, frame, 9 + NONCE_BYTES, ciphertext.size)
        if (frame.size > MAX_FRAME_BYTES) {
            throw ChannelFrameException(ChannelCloseCodes.TOO_LARGE, "Sealed frame exceeds 8 MiB.")
        }
        return frame
    }

    fun openFrame(connKey: ByteArray, frame: ByteArray, dir: Byte, lastSeq: Long): OpenedSealedFrame {
        if (frame.size > MAX_FRAME_BYTES) {
            throw ChannelFrameException(ChannelCloseCodes.TOO_LARGE, "Sealed frame exceeds 8 MiB.")
        }
        if (frame.size < 1 + 8 + NONCE_BYTES + TAG_BYTES) {
            throw ChannelFrameException(ChannelCloseCodes.CRYPTO_FAILURE, "Malformed sealed frame.")
        }
        if ((frame[0].toInt() and 0xff) != FRAME_VERSION) {
            throw ChannelFrameException(ChannelCloseCodes.CRYPTO_FAILURE, "Unsupported sealed frame version.")
        }
        val seq = readLongBe(frame, 1)
        if (seq <= lastSeq) {
            throw ChannelFrameException(ChannelCloseCodes.CRYPTO_FAILURE, "Non-increasing sealed frame sequence.")
        }
        val header = frame.copyOfRange(0, 9)
        val nonce = frame.copyOfRange(9, 9 + NONCE_BYTES)
        val ciphertext = frame.copyOfRange(9 + NONCE_BYTES, frame.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(connKey, "AES"),
            GCMParameterSpec(TAG_BITS, nonce),
        )
        cipher.updateAAD(header + dir)
        val plaintext = try {
            cipher.doFinal(ciphertext)
        } catch (e: AEADBadTagException) {
            throw ChannelFrameException(ChannelCloseCodes.CRYPTO_FAILURE, "Sealed frame authentication failed.")
        } catch (e: GeneralSecurityException) {
            throw ChannelFrameException(ChannelCloseCodes.CRYPTO_FAILURE, "Sealed frame decryption failed.")
        }
        return OpenedSealedFrame(seq = seq, plaintext = plaintext)
    }

    private fun writeLongBe(target: ByteArray, offset: Int, value: Long) {
        for (index in 0 until 8) {
            target[offset + index] = (value ushr (56 - index * 8)).toByte()
        }
    }

    private fun readLongBe(source: ByteArray, offset: Int): Long {
        var value = 0L
        for (index in 0 until 8) {
            value = (value shl 8) or (source[offset + index].toLong() and 0xffL)
        }
        return value
    }
}

/** Stateful sender: sequence starts at 1 and increments once per sealed frame. */
class SealedFrameSender(
    private val connKey: ByteArray,
    private val dir: Byte,
    private val random: SecureRandom = SecureRandom(),
) {
    private var seq = 0L

    @Synchronized
    fun seal(plaintext: ByteArray, nonce: ByteArray? = null): ByteArray {
        val next = seq + 1
        val frameNonce = nonce ?: ByteArray(ChannelCrypto.NONCE_BYTES).also { random.nextBytes(it) }
        val frame = ChannelCrypto.sealFrame(connKey, next, dir, plaintext, frameNonce)
        seq = next
        return frame
    }

    @Synchronized
    fun reset() {
        seq = 0L
    }
}

/** Stateful receiver: rejects wrong version, non-increasing sequence or AEAD failure with 4410. */
class SealedFrameReceiver(
    private val connKey: ByteArray,
    private val dir: Byte,
) {
    private var lastSeq = 0L

    @Synchronized
    fun open(frame: ByteArray): ByteArray {
        val opened = ChannelCrypto.openFrame(connKey, frame, dir, lastSeq)
        lastSeq = opened.seq
        return opened.plaintext
    }

    @Synchronized
    fun reset() {
        lastSeq = 0L
    }
}

sealed interface ChannelControlFrame {
    data class Challenge(val v: Int, val nonce: ByteArray) : ChannelControlFrame
    data class Hello(
        val v: Int,
        val nodeId: String,
        val clientNonce: ByteArray,
        val saltA: ByteArray,
        val mac: ByteArray,
    ) : ChannelControlFrame
    data class Welcome(
        val v: Int,
        val saltN: ByteArray,
        val nodeName: String,
        val version: String,
    ) : ChannelControlFrame
    data object Ping : ChannelControlFrame
    data object Pong : ChannelControlFrame
}

/** Strict compact JSON control frame codec. Any malformed/unknown frame maps to close 4400. */
object ChannelControlCodec {
    private const val CHALLENGE_NONCE_BYTES = 16
    private const val CLIENT_NONCE_BYTES = 16
    private const val SALT_BYTES = 32
    private const val MAC_BYTES = 32
    private val json = Json

    fun encode(frame: ChannelControlFrame): String = when (frame) {
        is ChannelControlFrame.Challenge -> buildJsonObject {
            put("type", "challenge")
            put("v", frame.v)
            put("nonce", ChannelCrypto.encodeBase64(frame.nonce))
        }.toString()

        is ChannelControlFrame.Hello -> buildJsonObject {
            put("type", "hello")
            put("v", frame.v)
            put("nodeId", frame.nodeId)
            put("clientNonce", ChannelCrypto.encodeBase64(frame.clientNonce))
            put("saltA", ChannelCrypto.encodeBase64(frame.saltA))
            put("mac", ChannelCrypto.encodeBase64(frame.mac))
        }.toString()

        is ChannelControlFrame.Welcome -> buildJsonObject {
            put("type", "welcome")
            put("v", frame.v)
            put("saltN", ChannelCrypto.encodeBase64(frame.saltN))
            put("nodeName", frame.nodeName)
            put("version", frame.version)
        }.toString()

        ChannelControlFrame.Ping -> buildJsonObject { put("type", "ping") }.toString()
        ChannelControlFrame.Pong -> buildJsonObject { put("type", "pong") }.toString()
    }

    fun parse(raw: String): ChannelControlFrame {
        val obj = try {
            json.parseToJsonElement(raw) as? JsonObject
        } catch (e: Exception) {
            throw badFrame("Malformed control frame JSON.")
        } ?: throw badFrame("Control frame must be a JSON object.")
        return when (val type = obj.strictString("type")) {
            "challenge" -> {
                val v = obj.strictInt("v")
                if (v != 1) throw badFrame("Unsupported challenge version.")
                val nonce = obj.bytes("nonce", CHALLENGE_NONCE_BYTES)
                ChannelControlFrame.Challenge(v, nonce)
            }

            "hello" -> {
                val v = obj.strictInt("v")
                if (v != 1) throw badFrame("Unsupported hello version.")
                val nodeId = obj.strictString("nodeId")
                if (nodeId.isBlank()) throw badFrame("Hello is missing nodeId.")
                ChannelControlFrame.Hello(
                    v = v,
                    nodeId = nodeId,
                    clientNonce = obj.bytes("clientNonce", CLIENT_NONCE_BYTES),
                    saltA = obj.bytes("saltA", SALT_BYTES),
                    mac = obj.bytes("mac", MAC_BYTES),
                )
            }

            "welcome" -> {
                val v = obj.strictInt("v")
                if (v != 1) throw badFrame("Unsupported welcome version.")
                ChannelControlFrame.Welcome(
                    v = v,
                    saltN = obj.bytes("saltN", SALT_BYTES),
                    nodeName = obj.strictString("nodeName"),
                    version = obj.strictString("version"),
                )
            }

            "ping" -> ChannelControlFrame.Ping
            "pong" -> ChannelControlFrame.Pong
            else -> throw badFrame("Unknown control frame type: ${type.take(64)}")
        }
    }

    private fun JsonObject.strictString(key: String): String {
        val primitive = this[key] as? JsonPrimitive ?: throw badFrame("Missing $key.")
        if (!primitive.isString) throw badFrame("$key must be a string.")
        return primitive.content
    }

    private fun JsonObject.strictInt(key: String): Int {
        val primitive = this[key] as? JsonPrimitive ?: throw badFrame("Missing $key.")
        if (primitive.isString) throw badFrame("$key must be an integer.")
        return primitive.intOrNull ?: throw badFrame("$key must be an integer.")
    }

    private fun JsonObject.bytes(key: String, size: Int): ByteArray {
        val raw = strictString(key)
        val decoded = try {
            ChannelCrypto.decodeBase64Strict(raw)
        } catch (e: IllegalArgumentException) {
            throw badFrame("$key is not valid base64.")
        }
        if (decoded.size != size) throw badFrame("$key must be $size bytes.")
        return decoded
    }

    private fun badFrame(message: String) =
        ChannelFrameException(ChannelCloseCodes.BAD_FRAME, message)
}

@Serializable
data class ChannelRequest(
    val id: String,
    val method: String,
    val path: String,
    val headers: Map<String, String> = emptyMap(),
    val body: String? = null,
)

@Serializable
data class ChannelResponse(
    val id: String,
    val status: Int,
    val headers: Map<String, String> = emptyMap(),
    val body: String? = null,
)

internal val ChannelPayloadJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
}
