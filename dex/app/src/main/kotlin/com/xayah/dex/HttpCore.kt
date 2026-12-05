package com.xayah.dex

import java.util.concurrent.TimeUnit
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.Locale
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.GZIPInputStream
import java.util.zip.InflaterInputStream
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Shared low-level HTTP/HTTPS client for SpeedBackup dex utilities.
 *
 * This is intentionally dependency-free and uses only Java/Android platform APIs.
 * WebDavUtil uses it for WebDAV requests and daemon connection reuse. HttpUtil
 * uses it for HTTP downloads with redirects and compressed responses.
 */
object HttpCore {
    const val CONNECT_TIMEOUT_MS: Int = 30_000
    const val LONG_TRANSFER_TIMEOUT_MS: Int = 45_000
    val COPY_BUF_SIZE: Int = autoCopyBufferSize()

    private fun autoCopyBufferSize(): Int {
        val maxMem = Runtime.getRuntime().maxMemory()
        return when {
            maxMem >= 256L * 1024L * 1024L -> 1024 * 1024
            maxMem >= 128L * 1024L * 1024L -> 512 * 1024
            else -> 256 * 1024
        }
    }

    private val authCache = ConcurrentHashMap<String, String>()
    private val digestCache = ConcurrentHashMap<String, HttpDigest>()
    private val authPrepared = ConcurrentHashMap<String, Boolean>()
    private fun authKey(target: Target, user: String, pass: String): String {
        val scope = "${target.connKey}|${target.urlObj.path.substringBeforeLast('/')}|$user|$pass"
        return java.security.MessageDigest.getInstance("SHA-256").digest(scope.toByteArray(StandardCharsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    private fun prepareBodyAuth(target: Target, user: String, pass: String, key: String, force: Boolean) {
        if (!force && authPrepared[key] == true) return
        // A separate HEAD socket negotiates before a non-replayable producer is consumed.
        openSocket(target).use { socket ->
            val headers = digestCache[key]?.let { mapOf("Authorization" to it.authorization("HEAD", target.requestTarget, user, pass)) } ?: emptyMap()
            writeRequestHead(socket.getOutputStream(), "HEAD", target, user, pass, headers)
            socket.getOutputStream().flush()
            val response = readResponseHead(socket.getInputStream().buffered())
            if (response.code == 401) {
                val digest = HttpDigest.from(response.headers)
                if (digest != null) digestCache[key] = digest
                else throw IOException("HTTP 401: authentication rejected before request body")
            }
            if (authPrepared.size > 512) { authPrepared.clear(); digestCache.clear() }
            authPrepared[key] = true
        }
    }

    enum class PathMode { ENCODED, RAW_UTF8 }

    data class Target(val rawUrl: String, val pathMode: PathMode = PathMode.ENCODED) {
        val urlObj: URL = URL(rawUrl)
        val scheme: String = urlObj.protocol.lowercase(Locale.US)
        val host: String = urlObj.host
        val port: Int = if (urlObj.port > 0) urlObj.port else if (scheme == "https") 443 else 80
        val requestTarget: String = buildRequestTarget(urlObj, pathMode)
        val requestCharset: java.nio.charset.Charset = if (pathMode == PathMode.RAW_UTF8) StandardCharsets.UTF_8 else StandardCharsets.ISO_8859_1
        val hostHeader: String = run {
            val defaultPort = (scheme == "http" && port == 80) || (scheme == "https" && port == 443)
            val h = if (host.contains(":") && !host.startsWith("[")) "[$host]" else host
            if (defaultPort) h else "$h:$port"
        }
        val connKey: ConnKey = ConnKey(scheme, host, port)
        init {
            require(scheme == "http" || scheme == "https") { "unsupported scheme: $scheme" }
        }
    }

    private fun buildRequestTarget(urlObj: URL, mode: PathMode): String {
        val rawPath = urlObj.path.takeIf { it.isNotEmpty() } ?: "/"
        val requestPath = when (mode) {
            PathMode.ENCODED -> percentEncodePathPreservingEscapes(rawPath)
            // Some lightweight WebDAV servers on Windows/NAS accept raw UTF-8 request targets
            // but return 404 for RFC-style percent-encoded CJK base paths. Keep existing %HH
            // escapes from tools.sh and only send the unescaped Unicode base path as UTF-8 bytes.
            PathMode.RAW_UTF8 -> rawPath
        }
        val rawQuery = urlObj.query
        val requestQuery = if (rawQuery.isNullOrEmpty()) null else when (mode) {
            PathMode.ENCODED -> percentEncodeQueryPreservingEscapes(rawQuery)
            PathMode.RAW_UTF8 -> rawQuery
        }
        return if (requestQuery.isNullOrEmpty()) requestPath else "$requestPath?$requestQuery"
    }

    /**
     * Encode URL path for the actual HTTP request line.
     *
     * Preserve existing %HH escapes because tools.sh already encodes the relative WebDAV
     * backup path. This avoids double-encoding Backup_zstd_0/Android%E5... while still
     * fixing unencoded remote_url base paths on standards-compliant WebDAV servers.
     */
    fun percentEncodePathPreservingEscapes(s: String): String {
        val sb = StringBuilder(s.length * 3)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '%' && i + 2 < s.length && Character.digit(s[i + 1], 16) >= 0 && Character.digit(s[i + 2], 16) >= 0) {
                sb.append('%').append(s[i + 1]).append(s[i + 2])
                i += 3
                continue
            }
            val code = c.code
            val keepAscii = (code in 0x30..0x39) || (code in 0x41..0x5a) || (code in 0x61..0x7a) ||
                c == '-' || c == '_' || c == '.' || c == '~' || c == '/'
            if (keepAscii) {
                sb.append(c)
            } else {
                val bytes = c.toString().toByteArray(StandardCharsets.UTF_8)
                for (bb in bytes) sb.append('%').append(((bb.toInt() and 0xff).toString(16).uppercase(Locale.US)).padStart(2, '0'))
            }
            i++
        }
        return sb.toString()
    }

    private fun percentEncodeQueryPreservingEscapes(s: String): String {
        val sb = StringBuilder(s.length * 3)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '%' && i + 2 < s.length && Character.digit(s[i + 1], 16) >= 0 && Character.digit(s[i + 2], 16) >= 0) {
                sb.append('%').append(s[i + 1]).append(s[i + 2])
                i += 3
                continue
            }
            val code = c.code
            val keepAscii = (code in 0x30..0x39) || (code in 0x41..0x5a) || (code in 0x61..0x7a) ||
                c == '-' || c == '_' || c == '.' || c == '~' || c == '&' || c == '=' || c == '+' || c == ';' || c == ':' || c == '@' || c == ','
            if (keepAscii) {
                sb.append(c)
            } else {
                val bytes = c.toString().toByteArray(StandardCharsets.UTF_8)
                for (bb in bytes) sb.append('%').append(((bb.toInt() and 0xff).toString(16).uppercase(Locale.US)).padStart(2, '0'))
            }
            i++
        }
        return sb.toString()
    }

    data class ConnKey(val scheme: String, val host: String, val port: Int)

    class PooledConn(val key: ConnKey, val socket: Socket) {
        // One reader owns all prefetched bytes across the response head, body and connection reuse.
        val input: InputStream by lazy(LazyThreadSafetyMode.NONE) { socket.getInputStream().buffered() }
        fun usable(): Boolean = socket.isConnected && !socket.isClosed && !socket.isInputShutdown && !socket.isOutputShutdown
    }

    data class ResponseHead(val code: Int, val message: String, val headers: Map<String, List<String>>, val keepAlive: Boolean)

    class Client(private val keepAlive: Boolean = true) {
        private val keepAlivePool = ConcurrentHashMap<ConnKey, PooledConn>()
        private val pathModeCache = ConcurrentHashMap<ConnKey, PathMode>()
        private val closing = AtomicBoolean(false)
        // Per-request-thread response pacing hint. WebDavUtil consumes this only after
        // replay-safe control requests; streaming PUT remains single-shot.
        private val lastRetryAfterMs = ThreadLocal<Long>()
        private val lastLocalPolicyReject = ThreadLocal<Boolean>()

        fun consumeLastRetryAfterMs(): Long {
            val value = lastRetryAfterMs.get() ?: 0L
            lastRetryAfterMs.set(0L)
            return value
        }

        fun consumeLastLocalPolicyReject(): Boolean {
            val value = lastLocalPolicyReject.get() == true
            lastLocalPolicyReject.set(false)
            return value
        }

        fun closeAll() {
            closing.set(true)
            val all = keepAlivePool.values.toList()
            keepAlivePool.clear()
            for (conn in all) runCatching { conn.socket.close() }
        }

        fun request(
            method: String,
            url: String,
            user: String = "",
            pass: String = "",
            headers: Map<String, String> = emptyMap(),
            bodyWriter: (OutputStream) -> Unit = {},
            followRedirects: Boolean = false,
            maxRedirects: Int = 5,
            canReplayBody: Boolean = false,
            retryOnConnectionFailure: () -> Boolean = { true },
            closeConnectionOnNon2xx: Boolean = false,
            responseHeadTimeoutMs: Int = LONG_TRANSFER_TIMEOUT_MS,
            onRequestBodyComplete: () -> Unit = {},
            onConnection: (PooledConn) -> Unit = {},
            responseConsumer: (Int, Map<String, List<String>>, InputStream) -> Unit = { code, respHeaders, input ->
                if (code in 200..299) discardResponseBody(respHeaders, input)
                else discardErrorResponseBody(respHeaders, input)
            }
        ): Int {
            var currentUrl = url
            var currentUser = user
            var currentPass = pass
            var redirects = 0
            lastRetryAfterMs.set(0L)
            lastLocalPolicyReject.set(false)
            while (true) {
                val (code, location) = requestOnce(
                    method, currentUrl, currentUser, currentPass, headers, bodyWriter, canReplayBody,
                    retryOnConnectionFailure, closeConnectionOnNon2xx, responseHeadTimeoutMs, onRequestBodyComplete, onConnection, responseConsumer
                )
                if (!followRedirects || code !in intArrayOf(301, 302, 303, 307, 308)) return code
                if (!canReplayBody && method !in setOf("GET", "HEAD")) return code
                if (redirects++ >= maxRedirects) return code
                val loc = location ?: return code
                val from = URL(currentUrl)
                val to = URL(from, loc)
                if (currentUser.isNotEmpty() || currentPass.isNotEmpty()) {
                    val fromScheme = from.protocol.lowercase(Locale.US)
                    val toScheme = to.protocol.lowercase(Locale.US)
                    val fromPort = if (from.port > 0) from.port else if (fromScheme == "https") 443 else 80
                    val toPort = if (to.port > 0) to.port else if (toScheme == "https") 443 else 80
                    val sameHost = from.host.equals(to.host, ignoreCase = true)
                    val samePort = fromPort == toPort
                    if (fromScheme == "https" && toScheme == "http") {
                        lastLocalPolicyReject.set(true)
                        throw IOException("HTTP_REDIRECT_AUTH_DOWNGRADE_REJECT from=${from.protocol}://${from.host}:$fromPort to=${to.protocol}://${to.host}:$toPort")
                    }
                    // Preserve authenticated redirects only on the same normalized origin. Cross-host/port
                    // redirects are rejected rather than forwarding Basic credentials to an
                    // untrusted origin; HTTPS->HTTP downgrade is rejected explicitly above.
                    if (!sameHost || !samePort) {
                        lastLocalPolicyReject.set(true)
                        throw IOException("HTTP_REDIRECT_AUTH_CROSS_ORIGIN_REJECT from=${from.protocol}://${from.host}:$fromPort to=${to.protocol}://${to.host}:$toPort")
                    }
                }
                currentUrl = to.toString()
            }
        }

        private fun requestOnce(
            method: String,
            url: String,
            user: String,
            pass: String,
            headers: Map<String, String>,
            bodyWriter: (OutputStream) -> Unit,
            canReplayBody: Boolean,
            retryOnConnectionFailure: () -> Boolean,
            closeConnectionOnNon2xx: Boolean,
            responseHeadTimeoutMs: Int,
            onRequestBodyComplete: () -> Unit,
            onConnection: (PooledConn) -> Unit,
            responseConsumer: (Int, Map<String, List<String>>, InputStream) -> Unit
        ): Pair<Int, String?> {
            val seed = Target(url)
            val preferredMode = pathModeCache[seed.connKey] ?: PathMode.ENCODED
            val replaySafe = !requestHasBody(method, headers) || canReplayBody
            val retrySafe = { replaySafe && retryOnConnectionFailure() }
            val first = requestOnceWithMode(
                method, url, preferredMode, user, pass, headers, bodyWriter,
                retrySafe, replaySafe, closeConnectionOnNon2xx, responseHeadTimeoutMs, onRequestBodyComplete, onConnection, responseConsumer
            )
            val code = first.first
            val pathModeRetryableStatus = code == 400 || code == 404
            if (!pathModeRetryableStatus || !urlHasNonAscii(url)) return first
            if (!replaySafe) return first

            // Adaptive WebDAV base-path compatibility:
            // - standards-compliant servers expect percent-encoded request targets
            // - some NAS/Windows/AList-mounted cloud-drive stacks expect raw UTF-8 for CJK base paths
            // Retry HTTP 404/400 once with the opposite path mode only when the request body is replay-safe,
            // then remember the mode that succeeds for the same scheme/host/port. Streaming PUT
            // remains single-shot; small managed-probe payloads opt in with canReplayBody=true.
            val altMode = if (preferredMode == PathMode.ENCODED) PathMode.RAW_UTF8 else PathMode.ENCODED
            val alt = requestOnceWithMode(
                method, url, altMode, user, pass, headers, bodyWriter,
                retrySafe, replaySafe, closeConnectionOnNon2xx, responseHeadTimeoutMs, onRequestBodyComplete, onConnection, responseConsumer
            )
            if (alt.first in 200..299) {
                pathModeCache[seed.connKey] = altMode
                return alt
            }
            return first
        }


        private fun parseRetryAfterMs(raw: String?): Long {
            val value = raw?.trim().orEmpty()
            if (value.isEmpty()) return 0L
            value.toLongOrNull()?.let { seconds ->
                return seconds.coerceIn(0L, 5L * 60L) * 1000L
            }
            return runCatching {
                val whenMs = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
                (whenMs - System.currentTimeMillis()).coerceIn(0L, 5L * 60L * 1000L)
            }.getOrDefault(0L)
        }

        private fun requestHasBody(method: String, headers: Map<String, String>): Boolean {
            if (method == "PUT" || method == "POST" || method == "PROPFIND") return true
            return headers.keys.any { it.equals("Content-Length", ignoreCase = true) || it.equals("Transfer-Encoding", ignoreCase = true) }
        }

        private fun guardedBodyWriter(conn: PooledConn, out: OutputStream, enabled: Boolean, bodyWriter: (OutputStream) -> Unit) {
            if (!enabled) {
                bodyWriter(out)
                return
            }
            val stop = AtomicBoolean(false)
            val writeStarted = AtomicLong(0L)
            val guard = Thread {
                while (!stop.get()) {
                    try {
                        Thread.sleep(1000)
                    } catch (_: InterruptedException) {
                        return@Thread
                    }
                    val started = writeStarted.get()
                    if (!stop.get() && started != 0L && System.nanoTime() - started > TimeUnit.MILLISECONDS.toNanos(LONG_TRANSFER_TIMEOUT_MS.toLong())) {
                        runCatching { conn.socket.close() }
                        return@Thread
                    }
                }
            }.apply { isDaemon = true; name = "SpeedBackup-WebDAV-write-idle-watchdog"; start() }

            val guarded = object : OutputStream() {
                override fun write(value: Int) {
                    writeStarted.set(System.nanoTime())
                    try { out.write(value) } finally { writeStarted.set(0L) }
                }

                override fun write(buffer: ByteArray, offset: Int, length: Int) {
                    if (length <= 0) return
                    writeStarted.set(System.nanoTime())
                    try { out.write(buffer, offset, length) } finally { writeStarted.set(0L) }
                }

                override fun flush() {
                    writeStarted.set(System.nanoTime())
                    try { out.flush() } finally { writeStarted.set(0L) }
                }

                override fun close() {
                    flush()
                }
            }
            try {
                bodyWriter(guarded)
            } finally {
                stop.set(true)
                guard.interrupt()
            }
        }

        private fun requestOnceWithMode(
            method: String,
            url: String,
            pathMode: PathMode,
            user: String,
            pass: String,
            headers: Map<String, String>,
            bodyWriter: (OutputStream) -> Unit,
            retryOnConnectionFailure: () -> Boolean,
            authReplaySafe: Boolean,
            closeConnectionOnNon2xx: Boolean,
            responseHeadTimeoutMs: Int,
            onRequestBodyComplete: () -> Unit,
            onConnection: (PooledConn) -> Unit,
            responseConsumer: (Int, Map<String, List<String>>, InputStream) -> Unit
        ): Pair<Int, String?> {
            val target = Target(url, pathMode)
            var attempt = 0
            var authAttempts = 0
            val key = authKey(target, user, pass)
            val customAuth = headers.keys.any { it.equals("Authorization", true) }
            if (user.isNotEmpty() && !customAuth && requestHasBody(method, headers)) prepareBodyAuth(target, user, pass, key, !authReplaySafe)
            while (true) {
                val conn = acquireConnection(target)
                try {
                    onConnection(conn)
                    conn.socket.soTimeout = LONG_TRANSFER_TIMEOUT_MS
                    val input = conn.input
                    val output = conn.socket.getOutputStream()
                    val requestHeaders = headers.toMutableMap()
                    if (user.isNotEmpty() && !customAuth) digestCache[key]?.let { requestHeaders["Authorization"] = it.authorization(method, target.requestTarget, user, pass) }
                    writeRequestHead(output, method, target, user, pass, requestHeaders)
                    guardedBodyWriter(conn, output, requestHasBody(method, headers), bodyWriter)
                    output.flush()
                    onRequestBodyComplete()
                    // The client request body is fully emitted at this point, but remote success is
                    // still unknown until the server returns an HTTP status. AList/OpenList can do
                    // synchronous hashing/caching/backing-provider upload inside this interval.
                    // Bound this post-body/server-processing wait; never infer provider commit from
                    // body completion and never use an infinite socket timeout.
                    val postBodyTimeout = responseHeadTimeoutMs.coerceIn(1_000, 15 * 60_000)
                    conn.socket.soTimeout = postBodyTimeout
                    val response = readResponseHead(input)
                    conn.socket.soTimeout = LONG_TRANSFER_TIMEOUT_MS
                    lastRetryAfterMs.set(parseRetryAfterMs(response.headers.firstHeader("retry-after")))
                    val location = response.headers.firstHeader("location")
                    if (response.code == 401 && user.isNotEmpty() && !customAuth) {
                        val digest = HttpDigest.from(response.headers)
                        if (digest != null) {
                            digestCache[key] = digest
                            authPrepared[key] = true
                            if (authReplaySafe && authAttempts++ < 2) {
                                closeConnection(conn)
                                continue
                            }
                        }
                    }
                    try {
                        responseConsumer(response.code, response.headers, input)
                    } catch (_: NonFatalErrorBodyReadException) {
                        // The HTTP status line/headers were received successfully, but a non-2xx
                        // diagnostic body was truncated or malformed. Preserve the HTTP status,
                        // discard this connection from the keep-alive pool, and do not promote the
                        // optional error body to a transport failure. Successful 2xx bodies still
                        // use strict framing and therefore never reach this path.
                        closeConnection(conn)
                        return response.code to location
                    }
                    if (closeConnectionOnNon2xx && response.code !in 200..299) {
                        // Streaming daemon callers do not consume server-generated error bodies.
                        // An unread body makes this origin connection unsafe for keep-alive, so
                        // close it while preserving the already parsed HTTP status.
                        closeConnection(conn)
                    } else {
                        releaseConnection(conn, response)
                    }
                    return response.code to location
                } catch (e: Exception) {
                    closeConnection(conn)
                    // A cached keep-alive socket may have been closed by the server.
                    // Retry only when the request body is replay-safe.
                    if (retryOnConnectionFailure() && attempt == 0 && method != "PUT") {
                        attempt++
                        continue
                    }
                    throw e
                }
            }
        }

        private fun urlHasNonAscii(url: String): Boolean = url.any { it.code > 0x7f }

        fun getTo(url: String, out: OutputStream, user: String = "", pass: String = "", followRedirects: Boolean = true): Int {
            var outputStarted = false
            val guardedOut = object : OutputStream() {
                override fun write(value: Int) {
                    outputStarted = true
                    out.write(value)
                }
                override fun write(buffer: ByteArray, offset: Int, length: Int) {
                    if (length <= 0) return
                    outputStarted = true
                    out.write(buffer, offset, length)
                }
            }
            return request(
                method = "GET",
                url = url,
                user = user,
                pass = pass,
                headers = linkedMapOf("Accept-Encoding" to "gzip, deflate"),
                followRedirects = followRedirects,
                canReplayBody = true,
                retryOnConnectionFailure = { !outputStarted }
            ) { code, headers, input ->
                if (code in 200..299) readResponseBody(headers, input, guardedOut, decodeContent = true) else discardErrorResponseBody(headers, input)
            }
        }

        /**
         * Binary-safe streaming GET for the WebDAV daemon protocol.
         *
         * The callback is invoked immediately before the first response-body byte. A
         * non-negative length is supplied when the origin returned Content-Length; -1
         * means the body is framed by chunked transfer or connection EOF. Transport
         * retry is disabled because replaying after body bytes reached [out] would
         * duplicate/corrupt the downstream archive stream.
         */
        fun getToStreaming(
            url: String,
            user: String = "",
            pass: String = "",
            followRedirects: Boolean = true,
            isCancelled: () -> Boolean = { false },
            onSocket: (Socket) -> Unit = {},
            onResponseHead: (code: Int, bodyLength: Long) -> OutputStream
        ): Int {
            // Do not expose a 2xx response head to the daemon until the first payload byte is
            // actually available. Some WebDAV servers briefly answer a just-deleted object with
            // stale 2xx headers and then close before sending any body. Because no downstream byte
            // has been emitted yet, requestOnceWithMode() may safely retry that GET once on a fresh
            // origin connection. If the retry resolves to 404, the daemon receives HTTP 404 rather
            // than a transport-level HTTP 0. Once even one payload byte is emitted, retry remains
            // disabled so an archive can never be duplicated/corrupted downstream.
            var successHeadSent = false
            val code = request(
                method = "GET",
                url = url,
                user = user,
                pass = pass,
                headers = linkedMapOf("Accept-Encoding" to "identity"),
                followRedirects = followRedirects,
                canReplayBody = true,
                onConnection = { onSocket(it.socket) },
                retryOnConnectionFailure = { !successHeadSent && !isCancelled() },
                closeConnectionOnNon2xx = true
            ) { status, responseHeaders, input ->
                if (status in 200..299) {
                    val transferEncoding = responseHeaders.firstHeader("transfer-encoding")?.lowercase(Locale.US) ?: ""
                    val isChunked = transferEncoding.split(',').map { it.trim() }.contains("chunked")
                    val contentLength = responseHeaders.firstHeader("content-length")?.toLongOrNull()
                    val bodyLength = if (isChunked) -1L else contentLength ?: -1L
                    val connectionHeader = responseHeaders.firstHeader("connection") ?: ""
                    var responseOut: OutputStream? = null

                    fun ensureResponseOut(): OutputStream {
                        val existing = responseOut
                        if (existing != null) return existing
                        val created = onResponseHead(status, bodyLength)
                        responseOut = created
                        successHeadSent = true
                        return created
                    }

                    val lazyOut = object : OutputStream() {
                        override fun write(value: Int) {
                            ensureResponseOut().write(value)
                        }

                        override fun write(buffer: ByteArray, offset: Int, length: Int) {
                            if (length <= 0) return
                            ensureResponseOut().write(buffer, offset, length)
                        }

                        override fun flush() {
                            responseOut?.flush()
                        }
                    }

                    try {
                        readResponseBody(responseHeaders, input, lazyOut, decodeContent = false)
                        // Legitimate zero-length 2xx response: no write() occurred, so publish the
                        // successful head only after strict body framing completed successfully.
                        ensureResponseOut().flush()
                    } catch (e: IOException) {
                        throw IOException(
                            "streaming GET 2xx body failure status=$status " +
                                "contentLength=${contentLength ?: -1L} " +
                                "transferEncoding=${if (transferEncoding.isEmpty()) "identity" else transferEncoding} " +
                                "connection=${if (connectionHeader.isEmpty()) "unspecified" else connectionHeader} " +
                                "downstreamStarted=$successHeadSent: ${e.message}",
                            e
                        )
                    }
                } else {
                    // The daemon protocol only needs the HTTP status for non-success GETs.
                    // Do not read an optional server error page here. requestOnceWithMode()
                    // closes this origin connection before returning, so unread bytes can never
                    // contaminate the keep-alive pool.
                }
            }
            if (!successHeadSent) {
                successHeadSent = true
                onResponseHead(code, 0L).flush()
            }
            return code
        }

        private fun acquireConnection(target: Target): PooledConn {
            if (closing.get()) throw java.io.IOException("HttpCore client is closing")
            if (!keepAlive) return PooledConn(target.connKey, openSocket(target))
            while (true) {
                val cached = keepAlivePool.remove(target.connKey) ?: break
                if (cached.usable()) return cached
                closeConnection(cached)
            }
            return PooledConn(target.connKey, openSocket(target))
        }

        private fun releaseConnection(conn: PooledConn, response: ResponseHead) {
            if (closing.get() || !keepAlive || !response.keepAlive || !conn.usable()) {
                closeConnection(conn)
                return
            }
            val old = keepAlivePool.put(conn.key, conn)
            if (old != null && old !== conn) closeConnection(old)
        }

        private fun closeConnection(conn: PooledConn) {
            keepAlivePool.remove(conn.key, conn)
            runCatching { conn.socket.close() }
        }
    }

    fun authHeader(user: String, pass: String): String? {
        if (user.isEmpty()) return null
        return authCache.computeIfAbsent("$user:$pass") {
            val raw = "$user:$pass".toByteArray(StandardCharsets.UTF_8)
            "Basic " + Base64.getEncoder().encodeToString(raw)
        }
    }

    fun openSocket(target: Target): Socket {
        val raw = Socket()
        raw.connect(InetSocketAddress(target.host, target.port), CONNECT_TIMEOUT_MS)
        raw.soTimeout = LONG_TRANSFER_TIMEOUT_MS
        if (target.scheme != "https") return raw
        val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(raw, target.host, target.port, true) as SSLSocket
        ssl.soTimeout = LONG_TRANSFER_TIMEOUT_MS
        ssl.startHandshake()
        if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(target.host, ssl.session)) {
            runCatching { ssl.close() }
            throw SSLHandshakeException("Hostname verification failed: ${target.host}")
        }
        return ssl
    }

    fun writeRequestHead(out: OutputStream, method: String, target: Target, user: String, pass: String, headers: Map<String, String>) {
        val sb = StringBuilder()
        sb.append(method).append(' ').append(target.requestTarget).append(" HTTP/1.1\r\n")
        sb.append("Host: ").append(target.hostHeader).append("\r\n")
        sb.append("User-Agent: SpeedBackup-DexHttpCore/Socket\r\n")
        sb.append("Accept: */*\r\n")
        sb.append("Connection: keep-alive\r\n")
        if (headers.keys.none { it.equals("Authorization", true) }) authHeader(user, pass)?.let { sb.append("Authorization: ").append(it).append("\r\n") }
        for ((k, v) in headers) sb.append(k).append(": ").append(v).append("\r\n")
        sb.append("\r\n")
        out.write(sb.toString().toByteArray(target.requestCharset))
    }

    fun readResponseHead(input: InputStream): ResponseHead {
        var totalBytes = 0
        var totalLines = 0
        while (true) {
            val status = readHttpLine(input)
            totalBytes += status.length
            if (++totalLines > 1024 || totalBytes > 262144) throw java.io.IOException("HTTP headers too large")
            if (status.isEmpty()) throw EOFException("empty HTTP response")
            val parts = status.split(" ", limit = 3)
            val code = parts.getOrNull(1)?.toIntOrNull() ?: 0
            val message = parts.getOrNull(2) ?: ""
            val headers = linkedMapOf<String, MutableList<String>>()
            while (true) {
                val line = readHttpLine(input)
                totalBytes += line.length
                if (++totalLines > 1024 || totalBytes > 262144) throw java.io.IOException("HTTP headers too large")
                if (line.isEmpty()) break
                val idx = line.indexOf(':')
                if (idx <= 0) continue
                val name = line.substring(0, idx).trim().lowercase(Locale.US)
                val value = line.substring(idx + 1).trim()
                headers.getOrPut(name) { mutableListOf() }.add(value)
            }
            if (code in 100..199 && code != 101) continue
            val connection = headers["connection"]?.joinToString(",")?.lowercase(Locale.US) ?: ""
            val transferEncoding = headers["transfer-encoding"]?.joinToString(",")?.lowercase(Locale.US) ?: ""
            val hasKnownBodyLength = headers.containsKey("content-length") || transferEncoding.split(',').map { it.trim() }.contains("chunked")
            val bodylessStatus = code in 100..199 || code == 204 || code == 304
            val responseKeepAlive = !connection.split(',').map { it.trim() }.contains("close") && (hasKnownBodyLength || bodylessStatus)
            return ResponseHead(code, message, headers, responseKeepAlive)
        }
    }

    fun readHttpLine(input: InputStream): String {
        var bytes = ByteArray(128)
        var size = 0
        while (true) {
            val b = input.read()
            if (b == -1) throw EOFException("truncated HTTP line")
            if (b == '\n'.code) break
            if (size >= 65536) throw java.io.IOException("HTTP line too long")
            if (b != '\r'.code) {
                if (size == bytes.size) bytes = bytes.copyOf(bytes.size * 2)
                bytes[size++] = b.toByte()
            }
        }
        return String(bytes, 0, size, Charsets.ISO_8859_1)
    }

    fun writeChunked(input: InputStream, out: OutputStream) {
        ChunkedBodyWriter.write(input, out, COPY_BUF_SIZE)
    }

    fun readResponseBody(headers: Map<String, List<String>>, input: InputStream, out: OutputStream, decodeContent: Boolean = false) {
        val te = headers.firstHeader("transfer-encoding")?.lowercase(Locale.US) ?: ""
        val len = headers.firstHeader("content-length")?.toLongOrNull()
        if (len != null && len < 0) throw java.io.IOException("negative content length")
        val chunked = te.split(',').any { it.trim() == "chunked" }
        val encoding = if (decodeContent) headers.firstHeader("content-encoding")?.lowercase(Locale.US) ?: "" else ""
        if (encoding == "gzip" || encoding == "deflate") {
            // Decode over a bounded framing reader, never buffering the entire payload.
            val framed = object : InputStream() {
                var remaining = if (chunked) 0L else len ?: Long.MAX_VALUE
                var ended = false
                var terminator = false
                override fun read(): Int { val one = ByteArray(1); return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 255 }
                override fun read(buffer: ByteArray, offset: Int, count: Int): Int {
                    if (count == 0) return 0
                    if (ended) return -1
                    if (chunked && remaining == 0L) {
                        if (terminator && readHttpLine(input).isNotEmpty()) throw java.io.IOException("invalid chunk terminator")
                        val size = readHttpLine(input).substringBefore(';').trim().toLongOrNull(16)
                            ?: throw java.io.IOException("bad chunk size")
                        if (size < 0) throw java.io.IOException("negative chunk size")
                        remaining = size
                        if (size == 0L) {
                            var trailers = 0
                            while (readHttpLine(input).isNotEmpty()) { if (++trailers > 256) throw java.io.IOException("too many trailers") }
                            ended = true; return -1
                        }
                        terminator = true
                    }
                    if (remaining == 0L) { ended = true; return -1 }
                    val n = input.read(buffer, offset, minOf(count.toLong(), remaining).toInt())
                    if (n < 0) {
                        if (chunked || len != null) throw EOFException("truncated encoded body")
                        ended = true; return -1
                    }
                    if (chunked || len != null) remaining -= n
                    return n
                }
            }
            val decoded = if (encoding == "gzip") GZIPInputStream(framed) else InflaterInputStream(framed)
            decoded.use {
                it.copyToBuffer(out)
                framed.copyToBuffer(NullOutputStream) // validate the complete HTTP frame
            }
            return
        }
        when {
            chunked -> readChunked(input, out)
            len != null -> readFixed(input, len, out)
            else -> input.copyToBuffer(out)
        }
    }

    fun discardResponseBody(headers: Map<String, List<String>>, input: InputStream) {
        if (!hasKnownBodyFraming(headers)) return
        readResponseBody(headers, input, NullOutputStream)
    }

    /**
     * Consume a non-success HTTP response body without allowing a broken diagnostic/error
     * payload to erase an already valid HTTP status code.
     *
     * A truncated/malformed non-2xx body makes the current socket unsafe for keep-alive, so
     * [requestOnceWithMode] catches this marker, closes that connection, and returns the
     * response status. This must never be used for 2xx payloads: successful archive/data
     * streams remain strictly length/chunk validated.
     */
    fun discardErrorResponseBody(headers: Map<String, List<String>>, input: InputStream) {
        try {
            discardResponseBody(headers, input)
        } catch (e: IOException) {
            throw NonFatalErrorBodyReadException(e)
        }
    }

    private class NonFatalErrorBodyReadException(cause: IOException) : IOException(cause)

    fun hasKnownBodyFraming(headers: Map<String, List<String>>): Boolean {
        val te = headers.firstHeader("transfer-encoding")?.lowercase(Locale.US) ?: ""
        return headers.firstHeader("content-length") != null || te.split(',').map { it.trim() }.contains("chunked")
    }

    fun readChunked(input: InputStream, out: OutputStream) {
        val buf = ByteArray(COPY_BUF_SIZE)
        while (true) {
            val sizeLine = readHttpLine(input)
            val sizeText = sizeLine.substringBefore(';').trim()
            val size = sizeText.toLongOrNull(16) ?: throw java.io.IOException("bad chunk size: $sizeLine")
            if (size < 0) throw java.io.IOException("negative chunk size")
            if (size == 0L) {
                var trailers = 0
                while (readHttpLine(input).isNotEmpty()) { if (++trailers > 256) throw java.io.IOException("too many trailers") }
                return
            }
            var remaining = size
            while (remaining > 0) {
                val n = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                if (n <= 0) throw EOFException("unexpected EOF in chunk")
                out.write(buf, 0, n)
                remaining -= n
            }
            if (readHttpLine(input).isNotEmpty()) throw java.io.IOException("invalid chunk terminator")
        }
    }

    fun readFixed(input: InputStream, length: Long, out: OutputStream) {
        if (length <= 0L) return
        val buf = ByteArray(minOf(length, COPY_BUF_SIZE.toLong()).toInt())
        var remaining = length
        while (remaining > 0) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
            if (n <= 0) throw EOFException("unexpected EOF in fixed body")
            out.write(buf, 0, n)
            remaining -= n.toLong()
        }
    }

    fun InputStream.copyToBuffer(out: OutputStream) {
        val buf = ByteArray(COPY_BUF_SIZE)
        while (true) {
            val n = read(buf)
            if (n <= 0) break
            out.write(buf, 0, n)
        }
    }

    fun Map<String, List<String>>.firstHeader(name: String): String? = this[name.lowercase(Locale.US)]?.firstOrNull()

    object NullOutputStream : OutputStream() {
        override fun write(b: Int) = Unit
        override fun write(b: ByteArray, off: Int, len: Int) = Unit
    }

    fun percentEncodePath(s: String): String {
        val bytes = s.toByteArray(StandardCharsets.UTF_8)
        val sb = StringBuilder(bytes.size * 3)
        for (bb in bytes) {
            val b = bb.toInt() and 0xff
            val keep = (b in 0x30..0x39) || (b in 0x41..0x5a) || (b in 0x61..0x7a) || b == '-'.code || b == '_'.code || b == '.'.code || b == '~'.code || b == '/'.code
            if (keep) sb.append(b.toChar()) else sb.append('%').append(b.toString(16).uppercase(Locale.US).padStart(2, '0'))
        }
        return sb.toString()
    }

    fun percentDecodePath(s: String): String {
        val out = ByteArrayOutputStream(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '%' && i + 2 < s.length) {
                val hi = Character.digit(s[i + 1], 16)
                val lo = Character.digit(s[i + 2], 16)
                if (hi >= 0 && lo >= 0) {
                    out.write((hi shl 4) + lo)
                    i += 3
                    continue
                }
            }
            val bytes = c.toString().toByteArray(StandardCharsets.UTF_8)
            out.write(bytes, 0, bytes.size)
            i++
        }
        return String(out.toByteArray(), StandardCharsets.UTF_8)
    }

    fun extractCode(e: Throwable): Int {
        if (e is java.io.FileNotFoundException) return 404
        val msg = e.message ?: return 0
        // redirect-auth guard messages intentionally contain host/port details.
        // Never misparse an IPv4 octet (for example 127) or destination port (for example
        // 443/503) as an HTTP response status; this is a local policy rejection, not a server
        // response.  Keep it as transport/policy code 0 for the callers' normal fail path.
        if (msg.startsWith("HTTP_REDIRECT_AUTH_")) return 0
        val m = Regex("""(?i)(?:HTTP(?:/\d(?:\.\d)?)?\s+(?:status\s*)?[:=]?\s*|response code:\s*)([1-5][0-9]{2})\b""").find(msg) ?: return 0
        return m.groupValues[1].toIntOrNull() ?: 0
    }
}
