package com.kingzcheung.xime.cloud

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

enum class WsConnStatus(val label: String) {
    DISCONNECTED("未连接"),
    CONNECTING("连接中…"),
    CONNECTED("已连接"),
    ERROR("连接异常"),
}

/**
 * 零外部依赖的纯 Kotlin RFC 6455 异步多路复用 WebSocket 客户端（支持 ws:// 与 wss:// TLS+SNI）：
 * - 键盘弹起即异步建连并常驻，打字请求走已建立的 TLS+WS 长连接，零握手开销；
 * - 支持同连接异步并发多路复用（通过递增 `id` 精确匹配乱序返回）；
 * - 独立后台读线程自动响应服务端 Ping 保活帧，连接断开或换配置时自动重连。
 */
object CloudWebSocketClient {
    private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
    private const val DEFAULT_CONNECT_TIMEOUT_MS = 4000
    private const val READER_SO_TIMEOUT_MS = 65_000

    private val random = SecureRandom()
    private val nextReqId = AtomicLong(1L)
    private val connectLock = Any()

    @Volatile
    private var activeSession: WsSession? = null

    private val _status = MutableStateFlow(WsConnStatus.DISCONNECTED)
    val status: StateFlow<WsConnStatus> = _status.asStateFlow()

    val isConnected: Boolean
        get() = activeSession?.isAlive == true

    /** 规范化用户输入地址：支持 `wss://`、`ws://`，也兼容误填 `https://`/`http://`。 */
    internal fun normalizeWsUrl(raw: String): String {
        val t = raw.trim()
        return when {
            t.startsWith("wss://", ignoreCase = true) || t.startsWith("ws://", ignoreCase = true) -> t
            t.startsWith("https://", ignoreCase = true) -> "wss://" + t.substring(8)
            t.startsWith("http://", ignoreCase = true) -> "ws://" + t.substring(7)
            else -> t
        }
    }

    /** 键盘弹起时后台异步预连 WebSocket（若已连上同一目标则直接跳过）。 */
    fun ensureConnected(url: String, token: String, connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS): Boolean {
        val norm = normalizeWsUrl(url)
        if (norm.isBlank()) return false
        val existing = activeSession
        if (existing != null && existing.isAlive && existing.url == norm && existing.token == token) {
            return true
        }
        return runCatching {
            getOrOpenSession(norm, token, connectTimeoutMs)
            true
        }.getOrDefault(false)
    }

    /** 发送一条异步 JSON 请求并等待匹配 `id` 的返回帧（应在 Dispatchers.IO 调用）。 */
    fun sendRequest(
        url: String,
        token: String,
        payload: JSONObject,
        readTimeoutMs: Int = 4000,
        connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    ): String {
        val norm = normalizeWsUrl(url)
        var lastErr: Exception? = null
        // 最多尝试 2 次：若长连接在静默期间已失效，自动重连一次无缝恢复
        for (attempt in 0..1) {
            val session = getOrOpenSession(norm, token, connectTimeoutMs)
            val reqId = nextReqId.incrementAndGet()
            val bodyObj = JSONObject(payload.toString()).put("id", reqId)
            val future = CompletableFuture<String>()
            session.pending[reqId] = future
            try {
                session.sendText(bodyObj.toString())
                return future.get(readTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
            } catch (e: TimeoutException) {
                session.pending.remove(reqId)
                throw IOException("WS timeout (${readTimeoutMs}ms)", e)
            } catch (e: Exception) {
                session.pending.remove(reqId)
                val cause = (e.cause as? Exception) ?: e
                lastErr = cause
                session.close(cause)
                synchronized(connectLock) {
                    if (activeSession === session) activeSession = null
                }
                if (attempt == 0) continue
                throw cause
            }
        }
        throw lastErr ?: IOException("WebSocket request failed")
    }

    /** 主动断开当前 WebSocket 连接（例如清空/切换配置时）。 */
    fun disconnect() {
        val old: WsSession?
        synchronized(connectLock) {
            old = activeSession
            activeSession = null
        }
        old?.close(null)
        _status.value = WsConnStatus.DISCONNECTED
    }

    private fun getOrOpenSession(normUrl: String, token: String, connectTimeoutMs: Int): WsSession {
        val cur = activeSession
        if (cur != null && cur.isAlive && cur.url == normUrl && cur.token == token) {
            return cur
        }
        synchronized(connectLock) {
            val again = activeSession
            if (again != null && again.isAlive && again.url == normUrl && again.token == token) {
                return again
            }
            again?.close(null)
            activeSession = null
            _status.value = WsConnStatus.CONNECTING
            try {
                val created = openSession(normUrl, token, connectTimeoutMs)
                activeSession = created
                _status.value = WsConnStatus.CONNECTED
                return created
            } catch (e: Exception) {
                _status.value = WsConnStatus.ERROR
                throw e
            }
        }
    }

    private fun openSession(normUrl: String, token: String, connectTimeoutMs: Int): WsSession {
        val uri = URI(normUrl)
        val scheme = uri.scheme?.lowercase() ?: throw IllegalArgumentException("无效 WS 地址: $normUrl")
        val useTls = when (scheme) {
            "wss" -> true
            "ws" -> false
            else -> throw IllegalArgumentException("不支持的协议: $scheme")
        }
        val host = uri.host ?: throw IllegalArgumentException("缺少主机名: $normUrl")
        val port = if (uri.port > 0) uri.port else if (useTls) 443 else 80
        val rawPath = uri.rawPath.orEmpty().ifEmpty { "/ws" }
        val target = if (uri.rawQuery.isNullOrEmpty()) rawPath else "$rawPath?${uri.rawQuery}"

        val rawSocket = Socket()
        rawSocket.tcpNoDelay = true
        rawSocket.connect(InetSocketAddress(host, port), connectTimeoutMs)

        val socket: Socket = if (useTls) {
            val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
            val ssl = sslFactory.createSocket(rawSocket, host, port, true) as SSLSocket
            ssl.soTimeout = connectTimeoutMs
            val sslParams = ssl.sslParameters
            sslParams.endpointIdentificationAlgorithm = "HTTPS"
            if (!host.matches(Regex("^\\d+\\.\\d+\\.\\d+\\.\\d+$")) && !host.contains(':')) {
                sslParams.serverNames = listOf(SNIHostName(host))
            }
            ssl.sslParameters = sslParams
            ssl.startHandshake()
            ssl
        } else {
            rawSocket
        }

        try {
            socket.soTimeout = connectTimeoutMs
            val keyBytes = ByteArray(16).also { random.nextBytes(it) }
            val wsKey = base64Encode(keyBytes)
            val hostHeader = if ((useTls && port == 443) || (!useTls && port == 80)) host else "$host:$port"
            val req = buildString {
                append("GET ").append(target).append(" HTTP/1.1\r\n")
                append("Host: ").append(hostHeader).append("\r\n")
                append("Upgrade: websocket\r\n")
                append("Connection: Upgrade\r\n")
                append("Sec-WebSocket-Key: ").append(wsKey).append("\r\n")
                append("Sec-WebSocket-Version: 13\r\n")
                if (token.isNotBlank()) {
                    append("Authorization: Bearer ").append(token.trim()).append("\r\n")
                }
                append("\r\n")
            }
            val out = socket.getOutputStream()
            out.write(req.toByteArray(StandardCharsets.US_ASCII))
            out.flush()

            val bis = BufferedInputStream(socket.getInputStream(), 8192)
            val headerBytes = readHttpHeaderBytes(bis)
            val headerText = String(headerBytes, StandardCharsets.US_ASCII)
            val lines = headerText.split("\r\n")
            val statusLine = lines.firstOrNull().orEmpty()
            if (!statusLine.contains(" 101 ")) {
                throw IOException("WS 握手失败: $statusLine")
            }
            val expectedAccept = computeAcceptKey(wsKey)
            val acceptHeader = lines.drop(1)
                .firstOrNull { it.startsWith("sec-websocket-accept:", ignoreCase = true) }
                ?.substringAfter(':')
                ?.trim()
            if (acceptHeader != expectedAccept) {
                throw IOException("WS 握手校验失败 (Sec-WebSocket-Accept 不匹配)")
            }

            socket.soTimeout = READER_SO_TIMEOUT_MS
            return WsSession(normUrl, token, socket, bis, out) { closedSession ->
                synchronized(connectLock) {
                    if (activeSession === closedSession) {
                        activeSession = null
                        _status.value = WsConnStatus.DISCONNECTED
                    }
                }
            }
        } catch (e: Exception) {
            runCatching { socket.close() }
            throw e
        }
    }

    private fun readHttpHeaderBytes(input: InputStream): ByteArray {
        val buf = ByteArrayOutputStream(512)
        var state = 0
        while (buf.size() < 16 * 1024) {
            val b = input.read()
            if (b < 0) throw EOFException("WS 握手期间连接关闭")
            buf.write(b)
            state = when (state) {
                0 -> if (b == '\r'.code) 1 else 0
                1 -> if (b == '\n'.code) 2 else if (b == '\r'.code) 1 else 0
                2 -> if (b == '\r'.code) 3 else 0
                3 -> if (b == '\n'.code) 4 else if (b == '\r'.code) 1 else 0
                else -> 0
            }
            if (state == 4) return buf.toByteArray()
        }
        throw IOException("WS 握手响应头过大")
    }

    internal fun computeAcceptKey(clientKey: String): String {
        val sha1 = MessageDigest.getInstance("SHA-1")
            .digest((clientKey + WS_GUID).toByteArray(StandardCharsets.US_ASCII))
        return base64Encode(sha1)
    }

    internal fun base64Encode(bytes: ByteArray): String {
        val table = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        val sb = StringBuilder(((bytes.size + 2) / 3) * 4)
        var i = 0
        while (i < bytes.size) {
            val b0 = bytes[i].toInt() and 0xFF
            val has1 = i + 1 < bytes.size
            val has2 = i + 2 < bytes.size
            val b1 = if (has1) bytes[i + 1].toInt() and 0xFF else 0
            val b2 = if (has2) bytes[i + 2].toInt() and 0xFF else 0
            val v = (b0 shl 16) or (b1 shl 8) or b2
            sb.append(table[(v ushr 18) and 0x3F])
            sb.append(table[(v ushr 12) and 0x3F])
            sb.append(if (has1) table[(v ushr 6) and 0x3F] else '=')
            sb.append(if (has2) table[v and 0x3F] else '=')
            i += 3
        }
        return sb.toString()
    }

    private class WsSession(
        val url: String,
        val token: String,
        private val socket: Socket,
        private val input: BufferedInputStream,
        private val output: OutputStream,
        private val onClosed: (WsSession) -> Unit,
    ) {
        private val writeLock = Any()
        private val closed = AtomicBoolean(false)
        val pending = ConcurrentHashMap<Long, CompletableFuture<String>>()

        val isAlive: Boolean
            get() = !closed.get() && !socket.isClosed && socket.isConnected

        init {
            Thread({ readerLoop() }, "CyIME-CloudWS-Reader").apply {
                isDaemon = true
                start()
            }
        }

        fun sendText(text: String) {
            sendFrame(0x1, text.toByteArray(StandardCharsets.UTF_8))
        }

        fun sendFrame(opcode: Int, payload: ByteArray) {
            val mask = ByteArray(4).also { random.nextBytes(it) }
            val len = payload.size
            val header = ByteArrayOutputStream(14)
            header.write(0x80 or (opcode and 0x0F))
            when {
                len < 126 -> header.write(0x80 or len)
                len <= 0xFFFF -> {
                    header.write(0x80 or 126)
                    header.write((len ushr 8) and 0xFF)
                    header.write(len and 0xFF)
                }
                else -> {
                    header.write(0x80 or 127)
                    val l64 = len.toLong()
                    for (shift in 56 downTo 0 step 8) {
                        header.write(((l64 ushr shift) and 0xFFL).toInt())
                    }
                }
            }
            header.write(mask)
            val masked = ByteArray(len)
            for (i in 0 until len) {
                masked[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
            }
            synchronized(writeLock) {
                if (closed.get()) throw IOException("WebSocket 已关闭")
                output.write(header.toByteArray())
                if (len > 0) output.write(masked)
                output.flush()
            }
        }

        fun close(reason: Throwable?) {
            if (!closed.compareAndSet(false, true)) return
            runCatching {
                synchronized(writeLock) {
                    output.write(byteArrayOf(0x88.toByte(), 0x80.toByte(), 0, 0, 0, 0))
                    output.flush()
                }
            }
            runCatching { socket.close() }
            val err = reason ?: IOException("WebSocket 连接已关闭")
            for (entry in pending.entries) {
                if (pending.remove(entry.key, entry.value)) {
                    entry.value.completeExceptionally(err)
                }
            }
            onClosed(this)
        }

        private fun readExact(dst: ByteArray, count: Int) {
            var off = 0
            while (off < count) {
                val n = input.read(dst, off, count - off)
                if (n < 0) throw EOFException("WebSocket EOF")
                off += n
            }
        }

        private fun readerLoop() {
            var closeReason: Throwable? = null
            val fragBuf = ByteArrayOutputStream()
            var fragActive = false
            val h2 = ByteArray(2)
            try {
                while (!closed.get()) {
                    try {
                        readExact(h2, 2)
                    } catch (_: SocketTimeoutException) {
                        // 超时发一次客户端 Ping 探活，死链会在 send/下次读时立刻暴露
                        sendFrame(0x9, ByteArray(0))
                        continue
                    }
                    val b0 = h2[0].toInt() and 0xFF
                    val b1 = h2[1].toInt() and 0xFF
                    val fin = (b0 and 0x80) != 0
                    val opcode = b0 and 0x0F
                    val masked = (b1 and 0x80) != 0
                    var plen = (b1 and 0x7F).toLong()
                    if (plen == 126L) {
                        val ext = ByteArray(2)
                        readExact(ext, 2)
                        plen = (((ext[0].toInt() and 0xFF) shl 8) or (ext[1].toInt() and 0xFF)).toLong()
                    } else if (plen == 127L) {
                        val ext = ByteArray(8)
                        readExact(ext, 8)
                        plen = 0L
                        for (i in 0 until 8) {
                            plen = (plen shl 8) or (ext[i].toLong() and 0xFFL)
                        }
                    }
                    if (plen < 0L || plen > 512L * 1024L) {
                        throw IOException("WS 帧过大: $plen")
                    }
                    val maskKey = if (masked) ByteArray(4).also { readExact(it, 4) } else null
                    val payload = ByteArray(plen.toInt())
                    if (payload.isNotEmpty()) {
                        readExact(payload, payload.size)
                        if (maskKey != null) {
                            for (i in payload.indices) {
                                payload[i] = (payload[i].toInt() xor maskKey[i and 3].toInt()).toByte()
                            }
                        }
                    }

                    when (opcode) {
                        0x8 -> break  // Close
                        0x9 -> sendFrame(0xA, payload)  // Ping -> Pong
                        0xA -> Unit  // Pong
                        0x1, 0x2 -> {
                            if (fin) {
                                fragActive = false
                                fragBuf.reset()
                                dispatchMessage(String(payload, StandardCharsets.UTF_8))
                            } else {
                                fragBuf.reset()
                                fragBuf.write(payload)
                                fragActive = true
                            }
                        }
                        0x0 -> if (fragActive) {
                            fragBuf.write(payload)
                            if (fin) {
                                fragActive = false
                                val full = fragBuf.toString(StandardCharsets.UTF_8.name())
                                fragBuf.reset()
                                dispatchMessage(full)
                            }
                        }
                    }
                }
            } catch (e: Throwable) {
                closeReason = e
            } finally {
                close(closeReason)
            }
        }

        private fun dispatchMessage(text: String) {
            val id = runCatching { JSONObject(text).optLong("id", -1L) }.getOrDefault(-1L)
            if (id > 0L) {
                pending.remove(id)?.complete(text)
            } else if (pending.size == 1) {
                val firstKey = pending.keys.firstOrNull() ?: return
                pending.remove(firstKey)?.complete(text)
            }
        }
    }
}
