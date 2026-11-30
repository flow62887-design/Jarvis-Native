package com.jarvisvoice.app.live

import android.util.Base64
import com.jarvisvoice.app.util.JarvisLog
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import org.json.JSONArray
import org.json.JSONObject

/**
 * Minimal hand-rolled TLS WebSocket client (port of 4.21.7 `WsClient.java`).
 *
 * Defect 12 fix — the 4.21.7 client hung forever on a silently dead connection:
 * after a successful handshake it called `setSoTimeout(0)` (no read timeout at
 * all) and never sent a ping of its own (it only answered the server's pings),
 * so a half-open connection left the reader thread blocked in `read()` forever
 * while the session still looked "connected" and the mic kept streaming into
 * the void. Fixed here:
 * - No `setSoTimeout(0)` anywhere: after the handshake the socket gets a
 *   [READ_TIMEOUT_MS] (30 s) read timeout instead of an infinite one.
 * - A client heartbeat: while the session is alive a daemon `ws-pinger` thread
 *   sends a native WebSocket **ping frame** (opcode 0x9, FIN set) every
 *   [PING_INTERVAL_MS] (20 s). A ping frame was chosen over an app-level ping
 *   message because the framing is hand-rolled here, so a real ping costs
 *   nothing extra, the server answers it with a pong at the protocol level
 *   (no Gemini payload is consumed or billed), and a missing pong is a clean
 *   liveness signal. Any frame received (text, pong, ...) resets the clock.
 * - [Listener.onConnectionLost] is fired when a read times out (no frame at
 *   all for 30 s, which also means the last ping went unanswered) or when a
 *   ping send fails, so the session can reconnect with backoff instead of
 *   hanging. It defaults to [Listener.onClosed] so existing listeners are
 *   unaffected; [LiveSession] overrides it to drive its reconnect loop.
 *
 * Defect 15 fix: the dead `sendTextFragmented()` / `encodeTextFrame()` methods
 * are deleted (nothing ever called them). The private `encodeFrame()` used by
 * [sendFrame] stays.
 *
 * Defect 14 fix: no empty catch blocks — every failure is logged via
 * [JarvisLog] with context.
 *
 * The handshake, the 6-combination model/strategy fallback is *not* here (it
 * lives in [LiveSession]), the DNS-over-HTTPS fallback, TLS/SNI/hostname
 * verification, and the message framing are otherwise unchanged from 4.21.7.
 */
class WsClient {

    interface Listener {
        fun onClosed(reason: String)
        fun onMessage(message: String)
        fun onOpen()
        fun onStage(stage: String) {}
        fun onFrame(opcode: Int, length: Int) {}

        /**
         * The connection is dead but the socket never said so: a read timed out
         * or a heartbeat ping failed. Defaults to [onClosed] for listeners
         * that do not distinguish a silent drop from a clean close.
         */
        fun onConnectionLost(reason: String) {
            onClosed(reason)
        }
    }

    companion object {
        private const val TAG = "WsClient"

        private val DOH_IPS = arrayOf("8.8.8.8", "8.8.4.4")

        /** Read timeout once the WebSocket is open (defect 12). Never 0. */
        const val READ_TIMEOUT_MS: Int = 30_000

        /** Interval between client heartbeat pings while the session is alive. */
        const val PING_INTERVAL_MS: Long = 20_000L

        /** Max single frame payload accepted from the server. */
        private const val MAX_FRAME_BYTES: Long = 16 * 1024 * 1024

        private const val OPCODE_CONTINUATION: Int = 0x0
        private const val OPCODE_TEXT: Int = 0x1
        private const val OPCODE_BINARY: Int = 0x2
        private const val OPCODE_CLOSE: Int = 0x8
        private const val OPCODE_PING: Int = 0x9
        private const val OPCODE_PONG: Int = 0xA

        /** FIN + ping opcode. */
        private const val FRAME_PING: Int = 0x80 or OPCODE_PING

        /** FIN + pong opcode. */
        private const val FRAME_PONG: Int = 0x80 or OPCODE_PONG

        /** FIN + text opcode. */
        private const val FRAME_TEXT: Int = 0x80 or OPCODE_TEXT
    }

    private var dohUsed = false
    @Volatile private var frameCount = 0
    private var input: InputStream? = null
    @Volatile private var open = false
    private var output: OutputStream? = null
    private var socket: SSLSocket? = null
    private val random = SecureRandom()
    private var certIssuer = "?"
    @Volatile private var lastFrameDesc = ""

    /** Last time any frame (text, pong, ...) arrived, epoch ms. */
    @Volatile private var lastFrameAtMs: Long = 0L

    /** Last time a heartbeat ping was sent, epoch ms. */
    @Volatile private var lastPingAtMs: Long = 0L

    /** Last time a pong arrived in answer to our ping, epoch ms. */
    @Volatile private var lastPongAtMs: Long = 0L

    private var pingThread: Thread? = null

    /** Ensures a silent drop is reported exactly once. */
    private val connectionLostReported = AtomicBoolean(false)

    fun getCertIssuer(): String = certIssuer

    fun isDohUsed(): Boolean = dohUsed

    fun getFrameCount(): Int = frameCount

    fun getLastFrameDesc(): String = lastFrameDesc

    fun connect(url: String, listener: Listener) {
        connect(url, listener, null, null)
    }

    fun connect(url: String, listener: Listener, initialBytes: ByteArray?) {
        connect(url, listener, initialBytes, null)
    }

    fun connect(url: String, listener: Listener, initialBytes: ByteArray?, extraHeader: String?) {
        var rest = url
        if (rest.startsWith("wss://")) {
            rest = rest.substring(6)
        }
        val slash = rest.indexOf('/')
        val hostPort = if (slash < 0) rest else rest.substring(0, slash)
        val path = if (slash < 0) "/" else rest.substring(slash)
        val colon = hostPort.indexOf(':')
        val port: Int
        val host: String
        if (colon >= 0) {
            port = hostPort.substring(colon + 1).toInt()
            host = hostPort.substring(0, colon)
        } else {
            port = 443
            host = hostPort
        }

        listener.onStage("بيدوّر على السيرفر...")
        var ip: String
        try {
            ip = InetAddress.getByName(host).hostAddress ?: throw UnknownHostException(host)
        } catch (e: UnknownHostException) {
            JarvisLog.w(TAG, "system DNS failed for $host, trying DoH fallback", e)
            listener.onStage("الـ DNS فشل، بيجرّب DNS احتياطي...")
            val dohIp = resolveWithDoH(host)
            dohUsed = true
            ip = dohIp ?: throw UnknownHostException("$host (DNS والاحتياطي فشلوا)")
        }

        val sock = SSLSocketFactory.getDefault().createSocket() as SSLSocket
        socket = sock
        sock.connect(InetSocketAddress(ip, port), 12_000)
        sock.tcpNoDelay = true
        sock.soTimeout = 15_000
        val params = sock.sslParameters
        params.serverNames = Collections.singletonList(SNIHostName(host))
        sock.sslParameters = params
        listener.onStage("اتصل، بيعمل TLS...")
        sock.startHandshake()
        if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(host, sock.session)) {
            throw SSLException("certificate hostname mismatch")
        }
        try {
            certIssuer = (sock.session.peerCertificates[0] as X509Certificate)
                .issuerX500Principal.name
        } catch (e: Exception) {
            JarvisLog.w(TAG, "could not read peer certificate issuer", e)
        }
        input = sock.getInputStream()
        output = sock.getOutputStream()
        val keyBytes = ByteArray(16)
        random.nextBytes(keyBytes)
        val request = StringBuilder()
            .append("GET ").append(path).append(" HTTP/1.1\r\n")
            .append("Host: ").append(host).append("\r\n")
            .append("Upgrade: websocket\r\n")
            .append("Connection: Upgrade\r\n")
            .append("Sec-WebSocket-Key: ")
            .append(Base64.encodeToString(keyBytes, Base64.NO_WRAP))
            .append("\r\n")
            .append("Sec-WebSocket-Version: 13\r\n")
        if (extraHeader != null) {
            request.append(extraHeader).append("\r\n")
        }
        request.append("\r\n")
        output!!.write(request.toString().toByteArray(StandardCharsets.US_ASCII))
        if (initialBytes != null) {
            output!!.write(initialBytes)
        }
        output!!.flush()
        listener.onStage("TLS تم، بيفتح WebSocket...")
        val statusLine = readHttpLine()
        if (statusLine != null && statusLine.contains("101")) {
            var headerLine: String?
            do {
                headerLine = readHttpLine()
            } while (headerLine != null && headerLine.isNotEmpty())

            // Defect 12: NEVER setSoTimeout(0). A bounded read timeout turns a
            // silently dead connection into a reportable failure instead of an
            // eternal hang in read().
            sock.soTimeout = READ_TIMEOUT_MS
            open = true
            lastFrameAtMs = System.currentTimeMillis()
            lastPongAtMs = lastFrameAtMs
            listener.onOpen()
            startPingLoop(listener)
            val reader = Thread({ readLoop(listener) }, "ws-reader")
            reader.isDaemon = true
            reader.start()
            return
        }
        throw Exception("upgrade refused: $statusLine")
    }

    private fun resolveWithDoH(host: String): String? {
        for (dohIp in DOH_IPS) {
            var dohSocket: SSLSocket? = null
            try {
                val sock = SSLSocketFactory.getDefault().createSocket() as SSLSocket
                dohSocket = sock
                sock.connect(InetSocketAddress(dohIp, 443), 8_000)
                sock.soTimeout = 8_000
                val params = sock.sslParameters
                params.serverNames = Collections.singletonList(SNIHostName("dns.google"))
                sock.sslParameters = params
                sock.startHandshake()
                if (!HttpsURLConnection.getDefaultHostnameVerifier().verify("dns.google", sock.session)) {
                    JarvisLog.w(TAG, "DoH hostname verification failed via $dohIp")
                    continue
                }
                val out = sock.getOutputStream()
                out.write(
                    ("GET /resolve?name=$host&type=A HTTP/1.0\r\nHost: dns.google\r\n\r\n")
                        .toByteArray(StandardCharsets.US_ASCII),
                )
                out.flush()
                val body = ByteArrayOutputStream()
                val buf = ByteArray(4096)
                val dohIn = sock.getInputStream()
                while (true) {
                    val read = dohIn.read(buf)
                    if (read <= 0) break
                    body.write(buf, 0, read)
                }
                val text = String(body.toByteArray(), StandardCharsets.UTF_8)
                val split = text.indexOf("\r\n\r\n")
                if (split < 0) continue
                val answers = JSONObject(text.substring(split + 4)).optJSONArray("Answer")
                    ?: continue
                for (i in 0 until answers.length()) {
                    val answer = answers.optJSONObject(i) ?: continue
                    if (answer.optInt("type") == 1) {
                        val data = answer.optString("data", null)
                        if (!data.isNullOrEmpty()) return data
                    }
                }
            } catch (e: Exception) {
                JarvisLog.w(TAG, "DoH lookup via $dohIp failed", e)
            } finally {
                try {
                    dohSocket?.close()
                } catch (e: Exception) {
                    JarvisLog.d(TAG, "closing DoH socket failed: ${e.message}")
                }
            }
        }
        return null
    }

    private fun readHttpLine(): String? {
        val out = ByteArrayOutputStream()
        while (true) {
            val byte = input!!.read()
            if (byte < 0 || byte == '\n'.code) {
                // '\n' ends the line (possibly empty); EOF with nothing
                // buffered returns null, EOF after bytes returns the bytes.
                return if (byte >= 0 || out.size() != 0) {
                    String(out.toByteArray(), StandardCharsets.US_ASCII)
                } else {
                    null
                }
            }
            if (byte != '\r'.code) out.write(byte)
        }
    }

    @Synchronized
    fun sendText(text: String) {
        sendFrame(FRAME_TEXT, text.toByteArray(StandardCharsets.UTF_8))
    }

    @Synchronized
    private fun sendFrame(frameHeader: Int, payload: ByteArray) {
        if (!open) throw Exception("socket closed")
        output!!.write(encodeFrame(frameHeader, payload))
        output!!.flush()
    }

    private fun encodeFrame(frameHeader: Int, payload: ByteArray): ByteArray {
        val maskingRandom = SecureRandom()
        val out = ByteArrayOutputStream(payload.size + 16)
        out.write(frameHeader)
        val length = payload.size.toLong()
        if (length < 126) {
            out.write(length.toInt() or 0x80)
        } else if (length < 65536) {
            out.write(0xFE)
            out.write(((length shr 8) and 0xFF).toInt())
            out.write((length and 0xFF).toInt())
        } else {
            out.write(0xFF)
            for (shift in 7 downTo 0) {
                out.write(((length shr (shift * 8)) and 0xFF).toInt())
            }
        }
        val mask = ByteArray(4)
        maskingRandom.nextBytes(mask)
        out.write(mask, 0, 4)
        for (i in payload.indices) {
            out.write(payload[i].toInt() xor mask[i and 3].toInt())
        }
        return out.toByteArray()
    }

    /**
     * Heartbeat (defect 12): sends a native WebSocket ping frame every
     * [PING_INTERVAL_MS] while the connection is open. A failed ping means the
     * socket is dead even if no read has timed out yet, so it is reported via
     * [Listener.onConnectionLost] instead of being swallowed.
     */
    private fun startPingLoop(listener: Listener) {
        val thread = Thread({
            while (open) {
                try {
                    Thread.sleep(PING_INTERVAL_MS)
                } catch (e: InterruptedException) {
                    JarvisLog.d(TAG, "ping loop interrupted")
                    return@Thread
                }
                if (!open) return@Thread
                try {
                    lastPingAtMs = System.currentTimeMillis()
                    sendFrame(FRAME_PING, ByteArray(0))
                } catch (e: Exception) {
                    JarvisLog.w(TAG, "heartbeat ping failed", e)
                    if (open && connectionLostReported.compareAndSet(false, true)) {
                        closeQuietly()
                        listener.onConnectionLost("ping failed: ${e.message}")
                    }
                    return@Thread
                }
            }
        }, "ws-pinger")
        thread.isDaemon = true
        pingThread = thread
        thread.start()
    }

    private fun readLoop(listener: Listener) {
        val messageBuf = ByteArrayOutputStream()
        while (open) {
            try {
                val first = input!!.read()
                if (first < 0) throw EOFException("eof")
                val second = input!!.read()
                if (second < 0) throw EOFException("eof")
                val fin = (first and 0x80) != 0
                val opcode = first and 0x0F
                val masked = (second and 0x80) != 0
                var length = (second and 0x7F).toLong()
                if (length == 126L) {
                    length = (((input!!.read() and 0xFF) shl 8) or (input!!.read() and 0xFF)).toLong()
                } else if (length == 127L) {
                    length = 0
                    for (i in 0 until 8) {
                        length = (length shl 8) or (input!!.read() and 0xFF).toLong()
                    }
                }
                if (length > MAX_FRAME_BYTES) throw Exception("frame too large")
                val mask = if (masked) {
                    ByteArray(4).also { readFully(it) }
                } else {
                    null
                }
                val size = length.toInt()
                val payload = ByteArray(size)
                readFully(payload)
                if (masked && mask != null) {
                    for (i in payload.indices) {
                        payload[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
                    }
                }
                frameCount++
                lastFrameAtMs = System.currentTimeMillis()
                val kind = when (opcode) {
                    OPCODE_TEXT -> "text"
                    OPCODE_BINARY -> "binary"
                    OPCODE_CONTINUATION -> "cont"
                    OPCODE_CLOSE -> "close"
                    OPCODE_PING -> "ping"
                    OPCODE_PONG -> "pong"
                    else -> "op$opcode"
                }
                lastFrameDesc = "$kind $length"
                listener.onFrame(opcode, size)
                when (opcode) {
                    OPCODE_CONTINUATION, OPCODE_TEXT, OPCODE_BINARY -> {
                        messageBuf.write(payload)
                        if (fin) {
                            val text = String(messageBuf.toByteArray(), StandardCharsets.UTF_8)
                            messageBuf.reset()
                            listener.onMessage(text)
                        }
                    }
                    OPCODE_CLOSE -> {
                        val reason = if (size >= 2) {
                            val code = ((payload[0].toInt() and 0xFF) shl 8) or
                                (payload[1].toInt() and 0xFF)
                            val detail = if (size > 2) {
                                String(payload, 2, size - 2, StandardCharsets.UTF_8)
                            } else {
                                ""
                            }
                            "code $code" + if (detail.isNotEmpty()) ": $detail" else ""
                        } else {
                            "server closed connection"
                        }
                        closeQuietly()
                        listener.onClosed(reason)
                        return
                    }
                    OPCODE_PING -> {
                        // Answer the server's ping with a pong (unchanged).
                        try {
                            sendFrame(FRAME_PONG, payload)
                        } catch (e: Exception) {
                            JarvisLog.w(TAG, "failed to answer server ping", e)
                        }
                    }
                    OPCODE_PONG -> {
                        // Answer to our heartbeat ping: the connection is alive.
                        lastPongAtMs = System.currentTimeMillis()
                    }
                }
            } catch (e: SocketTimeoutException) {
                // Defect 12: no frame at all for READ_TIMEOUT_MS — the
                // connection is silently dead (and the last heartbeat ping
                // went unanswered). Report it so the session reconnects.
                if (!open) return
                JarvisLog.w(TAG, "read timed out after ${READ_TIMEOUT_MS / 1000}s", e)
                if (connectionLostReported.compareAndSet(false, true)) {
                    val sinceFrameSec = (System.currentTimeMillis() - lastFrameAtMs) / 1000
                    val sincePongSec = (System.currentTimeMillis() - lastPongAtMs) / 1000
                    closeQuietly()
                    listener.onConnectionLost(
                        "read timeout: مفيش بيانات من السيرفر لمدة ${READ_TIMEOUT_MS / 1000} ثانية " +
                            "(آخر frame قبل $sinceFrameSec ثانية، آخر pong قبل $sincePongSec ثانية)",
                    )
                }
                return
            } catch (e: Exception) {
                if (open) {
                    JarvisLog.w(TAG, "reader failed: ${e.message}", e)
                    closeQuietly()
                    listener.onClosed("lost: ${e.message}")
                } else {
                    JarvisLog.d(TAG, "reader ending after close: ${e.message}")
                }
                return
            }
        }
    }

    private fun readFully(buffer: ByteArray) {
        var offset = 0
        while (offset < buffer.size) {
            val read = input!!.read(buffer, offset, buffer.size - offset)
            if (read < 0) throw EOFException("eof")
            offset += read
        }
    }

    fun close() {
        closeQuietly()
    }

    private fun closeQuietly() {
        open = false
        pingThread?.interrupt()
        pingThread = null
        try {
            socket?.close()
        } catch (e: Exception) {
            JarvisLog.d(TAG, "closing socket failed: ${e.message}")
        }
    }
}
