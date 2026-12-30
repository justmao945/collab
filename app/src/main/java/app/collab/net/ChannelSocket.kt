package app.collab.net

import app.collab.model.NodeEndpoint
import java.io.Closeable
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString

/**
 * One sealed WebSocket channel to `ws://host:port/n/<nodeId>`. Performs the challenge → hello →
 * welcome handshake, sends 30 s keepalive pings, seals/unseals binary frames and maps close codes.
 */
internal class ChannelSocket private constructor(
    val endpoint: NodeEndpoint,
    private val nodeId: String,
    private val keyBytes: ByteArray,
    private val pingIntervalMs: Long,
    private val random: SecureRandom,
) : WebSocketListener(), Closeable {
    interface Listener {
        fun onChannelMessage(payload: ByteArray)
        fun onChannelClosed(error: Throwable)
    }

    private val lock = Any()
    private val sendLock = Any()
    private val accessKey = ChannelCrypto.accessKey(keyBytes)
    private val clientNonce = ChannelCrypto.randomBytes(CLIENT_NONCE_BYTES, random)
    private val saltA = ChannelCrypto.randomBytes(SALT_BYTES, random)
    private val ready = CompletableDeferred<Unit>()

    private var webSocket: WebSocket? = null
    private var challengeNonce: ByteArray? = null
    private var sender: SealedFrameSender? = null
    private var receiver: SealedFrameReceiver? = null
    private var handshakeDone = false
    private var failure: Throwable? = null
    private var listener: Listener? = null
    private val pendingMessages = ArrayDeque<ByteArray>()
    private var pingScope: CoroutineScope? = null
    private var closed = false

    var nodeName: String = ""
        private set
    var version: String = ""
        private set

    val isOpen: Boolean
        get() = synchronized(lock) { handshakeDone && failure == null && !closed }

    fun setListener(listener: Listener) {
        val pending: List<ByteArray>
        val error: Throwable?
        synchronized(lock) {
            this.listener = listener
            pending = pendingMessages.toList()
            pendingMessages.clear()
            error = failure
        }
        for (payload in pending) listener.onChannelMessage(payload)
        if (error != null) listener.onChannelClosed(error)
    }

    fun sendSealed(payload: ByteArray) {
        var frameError: ChannelFrameException? = null
        var sendError: NodeTransportException? = null
        var sent = false
        synchronized(sendLock) {
            val ws: WebSocket
            val frameSender: SealedFrameSender
            synchronized(lock) {
                failure?.let { throw it }
                if (closed) throw NodeTransportException("Agent Node channel is closed.")
                ws = webSocket ?: throw NodeTransportException("Agent Node channel is not open.")
                frameSender = sender ?: throw NodeTransportException("Agent Node channel is not ready.")
            }
            val frame = try {
                frameSender.seal(payload)
            } catch (e: ChannelFrameException) {
                frameError = e
                null
            }
            if (frame != null) {
                if (ws.send(frame.toByteString())) {
                    sent = true
                } else {
                    sendError = NodeTransportException("Agent Node channel send failed.")
                }
            }
        }
        frameError?.let { e ->
            val mapped = NodeTransportException("Agent Node channel frame error: ${e.message}", e)
            closeWithCode(e.closeCode, e.message ?: "frame error", mapped)
            throw mapped
        }
        sendError?.let { e ->
            terminate(e)
            throw e
        }
        if (!sent) throw NodeTransportException("Agent Node channel send failed.")
    }

    fun shutdown(error: Throwable) {
        val ws = synchronized(lock) { webSocket }
        runCatching { ws?.cancel() }
        terminate(error)
    }

    fun reject(code: Int, reason: String, error: Throwable) {
        closeWithCode(code, reason, error)
    }

    override fun close() {
        val ws = synchronized(lock) { webSocket }
        runCatching { ws?.close(1000, "closed") }
        terminate(NodeTransportException("Agent Node channel closed."))
    }

    private fun start(client: OkHttpClient) {
        val url = "${endpoint.url.trimEnd('/')}/n/$nodeId"
        val request = Request.Builder().url(url).build()
        webSocket = client.newWebSocket(request, this)
    }

    override fun onOpen(webSocket: WebSocket, response: Response) = Unit

    override fun onMessage(webSocket: WebSocket, text: String) {
        val frame = try {
            ChannelControlCodec.parse(text)
        } catch (e: ChannelFrameException) {
            failProtocol(e.closeCode, e.message ?: "Invalid control frame.", e)
            return
        } catch (e: Exception) {
            failProtocol(ChannelCloseCodes.BAD_FRAME, "Invalid control frame.", e)
            return
        }
        val action = synchronized(lock) {
            if (failure != null || closed) return@synchronized HandshakeAction.None
            if (handshakeDone) {
                if (frame !is ChannelControlFrame.Pong) {
                    return@synchronized HandshakeAction.Fail("Unexpected control frame.")
                }
                return@synchronized HandshakeAction.None
            }
            val nonce = challengeNonce
            if (nonce == null) {
                if (frame !is ChannelControlFrame.Challenge) {
                    return@synchronized HandshakeAction.Fail("Expected challenge.")
                }
                challengeNonce = frame.nonce
                HandshakeAction.SendHello(frame.nonce)
            } else {
                if (frame !is ChannelControlFrame.Welcome) {
                    return@synchronized HandshakeAction.Fail("Expected welcome.")
                }
                val connKey = ChannelCrypto.connectionKey(keyBytes, saltA, frame.saltN)
                sender = SealedFrameSender(connKey, ChannelCrypto.DIR_APP_TO_NODE.toByte(), random)
                receiver = SealedFrameReceiver(connKey, ChannelCrypto.DIR_NODE_TO_APP.toByte())
                nodeName = frame.nodeName
                version = frame.version
                handshakeDone = true
                HandshakeAction.Welcome
            }
        }
        when (action) {
            is HandshakeAction.SendHello -> {
                val mac = ChannelCrypto.helloMac(accessKey, action.nonce, clientNonce)
                val hello = ChannelControlFrame.Hello(
                    v = 1,
                    nodeId = nodeId,
                    clientNonce = clientNonce,
                    saltA = saltA,
                    mac = mac,
                )
                if (!webSocket.send(ChannelControlCodec.encode(hello))) {
                    terminate(NodeTransportException("Agent Node channel closed during handshake."))
                }
            }

            HandshakeAction.Welcome -> {
                ready.complete(Unit)
                startPing()
            }

            is HandshakeAction.Fail -> {
                failProtocol(
                    ChannelCloseCodes.BAD_FRAME,
                    action.message,
                    ChannelFrameException(ChannelCloseCodes.BAD_FRAME, action.message),
                )
            }

            HandshakeAction.None -> Unit
        }
    }

    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
        val frameReceiver = synchronized(lock) {
            if (failure != null || closed) return
            if (!handshakeDone) null else receiver
        }
        if (frameReceiver == null) {
            failProtocol(
                ChannelCloseCodes.BAD_FRAME,
                "Unexpected binary frame before handshake.",
                null,
            )
            return
        }
        val plaintext = try {
            frameReceiver.open(bytes.toByteArray())
        } catch (e: ChannelFrameException) {
            failProtocol(e.closeCode, e.message ?: "Sealed frame rejected.", e)
            return
        } catch (e: Exception) {
            failProtocol(ChannelCloseCodes.CRYPTO_FAILURE, "Sealed frame rejected.", e)
            return
        }
        deliver(plaintext)
    }

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        runCatching { webSocket.close(1000, null) }
        terminate(mapCloseCode(code, reason))
    }

    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
        terminate(mapCloseCode(code, reason))
    }

    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        terminate(
            NodeTransportException(
                "Agent Node connection failed: ${t.message ?: t.javaClass.simpleName}",
                t,
            ),
        )
    }

    private fun deliver(payload: ByteArray) {
        val target: Listener?
        synchronized(lock) {
            if (failure != null) return
            target = listener
            if (target == null) {
                pendingMessages.addLast(payload)
                return
            }
        }
        target?.onChannelMessage(payload)
    }

    private fun startPing() {
        if (pingIntervalMs <= 0) return
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        synchronized(lock) {
            if (failure != null || closed) {
                scope.cancel()
                return
            }
            pingScope = scope
        }
        scope.launch {
            while (isActive) {
                delay(pingIntervalMs)
                val ws = synchronized(lock) { webSocket } ?: break
                val sent = runCatching {
                    ws.send(ChannelControlCodec.encode(ChannelControlFrame.Ping))
                }.getOrDefault(false)
                if (!sent) {
                    terminate(NodeTransportException("Agent Node channel closed."))
                    break
                }
            }
        }
    }

    private fun failProtocol(code: Int, message: String, cause: Throwable?) {
        val error = if (cause is NodeException) {
            cause
        } else {
            NodeTransportException("Agent Node channel protocol error: $message", cause)
        }
        val ws = synchronized(lock) { webSocket }
        runCatching { ws?.close(code, message.take(120)) }
        terminate(error)
    }

    private fun closeWithCode(code: Int, reason: String, error: Throwable) {
        val ws = synchronized(lock) { webSocket }
        runCatching { ws?.close(code, reason.take(120)) }
        terminate(error)
    }

    private fun terminate(error: Throwable) {
        val target: Listener?
        synchronized(lock) {
            if (failure != null) return
            failure = error
            closed = true
            target = listener
            pingScope?.cancel()
        }
        if (!ready.isCompleted) ready.completeExceptionally(error)
        target?.onChannelClosed(error)
    }

    private fun mapCloseCode(code: Int, reason: String): Throwable = when (code) {
        ChannelCloseCodes.AUTH_FAILED -> NodeException(
            401,
            "channel_auth",
            "Agent Node channel authentication failed.",
        )

        ChannelCloseCodes.NODE_OFFLINE -> NodeTransportException("Agent Node is offline")

        else -> NodeTransportException(
            if (reason.isBlank()) {
                "Agent Node channel closed (code $code)."
            } else {
                "Agent Node channel closed (code $code): ${reason.take(120)}"
            },
        )
    }

    private sealed interface HandshakeAction {
        data class SendHello(val nonce: ByteArray) : HandshakeAction
        data object Welcome : HandshakeAction
        data class Fail(val message: String) : HandshakeAction
        data object None : HandshakeAction
    }

    companion object {
        private const val CLIENT_NONCE_BYTES = 16
        private const val SALT_BYTES = 32
        const val LAN_TIMEOUT_MS = 3_000L
        const val RELAY_TIMEOUT_MS = 15_000L
        const val PING_INTERVAL_MS = 30_000L

        private val baseClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .build()
        }

        fun timeoutFor(endpoint: NodeEndpoint): Long =
            if (endpoint.isLan) LAN_TIMEOUT_MS else RELAY_TIMEOUT_MS

        fun clientFor(endpoint: NodeEndpoint): OkHttpClient =
            baseClient.newBuilder()
                .connectTimeout(timeoutFor(endpoint), TimeUnit.MILLISECONDS)
                .build()

        suspend fun connect(
            endpoint: NodeEndpoint,
            nodeId: String,
            keyBase64: String,
            connectTimeoutMs: Long = timeoutFor(endpoint),
            pingIntervalMs: Long = PING_INTERVAL_MS,
            random: SecureRandom = SecureRandom(),
            client: OkHttpClient = clientFor(endpoint),
        ): ChannelSocket = withContext(Dispatchers.IO) {
            val keyBytes = try {
                ChannelCrypto.decodeKey(keyBase64)
            } catch (e: ChannelFrameException) {
                throw NodeTransportException("Invalid Agent Node channel key.", e)
            }
            val socket = ChannelSocket(endpoint, nodeId, keyBytes, pingIntervalMs, random)
            try {
                socket.start(client)
                withTimeout(connectTimeoutMs) { socket.ready.await() }
            } catch (e: TimeoutCancellationException) {
                socket.shutdown(NodeTransportException("Agent Node connection timed out."))
                throw NodeTransportException("Agent Node connection timed out.", e)
            } catch (e: CancellationException) {
                socket.shutdown(NodeTransportException("Agent Node connection cancelled."))
                throw e
            } catch (e: Throwable) {
                socket.shutdown(NodeTransportException("Agent Node connection failed.", e))
                when (e) {
                    is NodeException, is NodeTransportException -> throw e
                    else -> throw NodeTransportException(
                        "Agent Node connection failed: ${e.message ?: e.javaClass.simpleName}",
                        e,
                    )
                }
            }
            socket
        }
    }
}
