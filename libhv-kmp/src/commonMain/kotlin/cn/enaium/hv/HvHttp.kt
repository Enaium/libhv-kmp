/*
 * Copyright (c) 2026 Enaium
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */

@file:OptIn(ExperimentalAtomicApi::class)

package cn.enaium.hv

import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * An HTTP response.
 *
 * For client calls, [error] is non-zero when the request failed at the
 * transport level (see [Hv.strerror]); [status] is the HTTP status code,
 * [statusMessage] the reason phrase, [headers] the response headers and [body]
 * the raw payload. Responses returned from [HvHttpResponse.text] and friends
 * are used as [HvHttpServer] handler results.
 */
class HvHttpResponse(
    val error: Int = 0,
    val status: Int = 200,
    val statusMessage: String = "",
    val headers: Map<String, String> = emptyMap(),
    val body: ByteArray = ByteArray(0),
    /** Cookies parsed from `Set-Cookie` response headers. */
    val cookies: List<HvCookie> = emptyList(),
    /** When set on a server handler response, send this file instead of [body]. */
    val filePath: String? = null,
) {
    /** True when the transport succeeded and the status is 2xx. */
    val isSuccessful: Boolean
        get() = error == 0 && status in 200..299

    /** [body] decoded as UTF-8. */
    val bodyText: String
        get() = body.decodeToString()

    /** Case-insensitive header lookup. */
    fun header(name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

    /** Looks up a parsed response cookie by name. */
    fun cookie(name: String): HvCookie? = cookies.firstOrNull { it.name == name }

    companion object {
        fun text(
            text: String,
            status: Int = 200,
            contentType: String = "text/plain; charset=utf-8",
        ): HvHttpResponse {
            validateHeaderValue(contentType)
            return HvHttpResponse(
                status = status,
                headers = mapOf("Content-Type" to contentType),
                body = text.encodeToByteArray(),
            )
        }

        fun json(json: String, status: Int = 200): HvHttpResponse =
            text(json, status, "application/json; charset=utf-8")

        fun bytes(
            bytes: ByteArray,
            status: Int = 200,
            contentType: String = "application/octet-stream",
        ): HvHttpResponse {
            validateHeaderValue(contentType)
            return HvHttpResponse(
                status = status,
                headers = mapOf("Content-Type" to contentType),
                body = bytes,
            )
        }

        fun empty(status: Int = 204): HvHttpResponse = HvHttpResponse(status = status)

        /** Server response that reads and sends [path] from disk (`HttpResponse::File`). */
        fun file(path: String, status: Int = 200, contentType: String? = null): HvHttpResponse {
            if (contentType != null) validateHeaderValue(contentType)
            return HvHttpResponse(
                status = status,
                headers = if (contentType != null) mapOf("Content-Type" to contentType) else emptyMap(),
                filePath = path,
            )
        }

        /** Server redirect response (`HttpResponse::Redirect`). */
        fun redirect(location: String, status: Int = 302): HvHttpResponse {
            validateHeaderValue(location)
            return HvHttpResponse(status = status, headers = mapOf("Location" to location))
        }
    }
}

/**
 * HTTP client helpers backed by libhv's `http_client_send` and the shared
 * asynchronous HTTP client.
 *
 * HTTPS/WSS works when libhv was built with a TLS backend ([HvTls.backend] is
 * not `nossl`); see [HvTls].
 */
object HvHttp {

    private fun buildCall(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: ByteArray,
        timeoutSec: Int,
        options: HvHttpOptions,
    ): HvHttpCall = HvHttpCall(method, url).apply {
        this.headers.putAll(headers)
        this.body = body
        this.timeoutSec = timeoutSec
        this.connectTimeoutSec = options.connectTimeoutSec ?: timeoutSec
        this.redirect = options.redirect
        this.retryCount = options.retryCount
        this.retryDelayMs = options.retryDelayMs
        this.proxy = options.proxy
        this.sslContext = options.sslContext
        this.range = options.range
        this.httpVersion = options.httpVersion
    }

    /** Performs a blocking HTTP request on the calling thread. */
    fun send(
        method: String,
        url: String,
        headers: Map<String, String> = emptyMap(),
        body: ByteArray = ByteArray(0),
        timeoutSec: Int = 60,
        options: HvHttpOptions = HvHttpOptions(),
    ): HvHttpResponse = buildCall(method, url, headers, body, timeoutSec, options).execute()

    fun get(
        url: String,
        headers: Map<String, String> = emptyMap(),
        timeoutSec: Int = 60,
        options: HvHttpOptions = HvHttpOptions(),
    ): HvHttpResponse = send("GET", url, headers, ByteArray(0), timeoutSec, options)

    fun post(
        url: String,
        body: ByteArray,
        headers: Map<String, String> = emptyMap(),
        timeoutSec: Int = 60,
        options: HvHttpOptions = HvHttpOptions(),
    ): HvHttpResponse = send("POST", url, headers, body, timeoutSec, options)

    fun put(
        url: String,
        body: ByteArray,
        headers: Map<String, String> = emptyMap(),
        timeoutSec: Int = 60,
        options: HvHttpOptions = HvHttpOptions(),
    ): HvHttpResponse = send("PUT", url, headers, body, timeoutSec, options)

    fun delete(
        url: String,
        headers: Map<String, String> = emptyMap(),
        timeoutSec: Int = 60,
        options: HvHttpOptions = HvHttpOptions(),
    ): HvHttpResponse = send("DELETE", url, headers, ByteArray(0), timeoutSec, options)

    fun patch(
        url: String,
        body: ByteArray,
        headers: Map<String, String> = emptyMap(),
        timeoutSec: Int = 60,
        options: HvHttpOptions = HvHttpOptions(),
    ): HvHttpResponse = send("PATCH", url, headers, body, timeoutSec, options)

    /** POSTs [text] as UTF-8; sets a text/plain Content-Type unless provided. */
    fun postText(
        url: String,
        text: String,
        headers: Map<String, String> = emptyMap(),
        timeoutSec: Int = 60,
        options: HvHttpOptions = HvHttpOptions(),
    ): HvHttpResponse {
        val withType = if (headers.keys.any { it.equals("Content-Type", ignoreCase = true) }) {
            headers
        } else {
            headers + ("Content-Type" to "text/plain; charset=utf-8")
        }
        return post(url, text.encodeToByteArray(), withType, timeoutSec, options)
    }

    /** POSTs [json] as UTF-8 with an application/json Content-Type. */
    fun postJson(
        url: String,
        json: String,
        headers: Map<String, String> = emptyMap(),
        timeoutSec: Int = 60,
        options: HvHttpOptions = HvHttpOptions(),
    ): HvHttpResponse {
        val withType = if (headers.keys.any { it.equals("Content-Type", ignoreCase = true) }) {
            headers
        } else {
            headers + ("Content-Type" to "application/json; charset=utf-8")
        }
        return post(url, json.encodeToByteArray(), withType, timeoutSec, options)
    }

    /**
     * Submits an asynchronous HTTP request on libhv's shared async client
     * thread. [onResponse] runs on that thread. Returns false when the request
     * could not be submitted.
     */
    fun sendAsync(
        method: String,
        url: String,
        headers: Map<String, String> = emptyMap(),
        body: ByteArray = ByteArray(0),
        timeoutSec: Int = 60,
        onResponse: (HvHttpResponse) -> Unit,
    ): Boolean = sendAsync(method, url, headers, body, timeoutSec, HvHttpOptions(), onResponse)

    fun sendAsync(
        method: String,
        url: String,
        headers: Map<String, String> = emptyMap(),
        body: ByteArray = ByteArray(0),
        timeoutSec: Int = 60,
        options: HvHttpOptions,
        onResponse: (HvHttpResponse) -> Unit,
    ): Boolean = try {
        buildCall(method, url, headers, body, timeoutSec, options).executeAsync(onResponse)
        true
    } catch (t: Throwable) {
        false
    }

    fun getAsync(
        url: String,
        headers: Map<String, String> = emptyMap(),
        timeoutSec: Int = 60,
        onResponse: (HvHttpResponse) -> Unit,
    ): Boolean = sendAsync("GET", url, headers, ByteArray(0), timeoutSec, onResponse)

    fun postAsync(
        url: String,
        body: ByteArray,
        headers: Map<String, String> = emptyMap(),
        timeoutSec: Int = 60,
        onResponse: (HvHttpResponse) -> Unit,
    ): Boolean = sendAsync("POST", url, headers, body, timeoutSec, onResponse)

    /** Downloads [url] and writes the response body to [filePath]. */
    fun download(
        url: String,
        filePath: String,
        headers: Map<String, String> = emptyMap(),
        timeoutSec: Int = 60,
        options: HvHttpOptions = HvHttpOptions(),
    ): Boolean {
        val response = get(url, headers, timeoutSec, options)
        if (response.error != 0 || !response.isSuccessful) return false
        return HvFile.writeBytes(filePath, response.body)
    }

    /**
     * Uploads [filePath] as a `multipart/form-data` field named [fieldName]
     * (`requests::uploadFormFile` equivalent).
     */
    fun uploadFile(
        url: String,
        filePath: String,
        fieldName: String = "file",
        fileName: String = HvFile.basename(filePath),
        fields: Map<String, String> = emptyMap(),
        headers: Map<String, String> = emptyMap(),
        timeoutSec: Int = 60,
        options: HvHttpOptions = HvHttpOptions(),
    ): HvHttpResponse {
        val data = HvFile.readBytes(filePath)
            ?: return HvHttpResponse(error = -1, statusMessage = "cannot read $filePath")
        val boundary = "----libhv-kmp-" + Hv.randomString(16)
        val body = buildString {
            for ((name, value) in fields) {
                append("--").append(boundary).append("\r\n")
                append("Content-Disposition: form-data; name=\"").append(name).append("\"\r\n\r\n")
                append(value).append("\r\n")
            }
            append("--").append(boundary).append("\r\n")
            append("Content-Disposition: form-data; name=\"").append(fieldName)
                .append("\"; filename=\"").append(fileName).append("\"\r\n")
            append("Content-Type: application/octet-stream\r\n\r\n")
        }.encodeToByteArray() + data + "\r\n--$boundary--\r\n".encodeToByteArray()
        val allHeaders = if (headers.keys.any { it.equals("Content-Type", ignoreCase = true) }) {
            headers
        } else {
            headers + ("Content-Type" to "multipart/form-data; boundary=$boundary")
        }
        return post(url, body, allHeaders, timeoutSec, options)
    }
}

/**
 * An HTTP request as seen inside an [HvHttpServer] handler.
 *
 * The request is only valid while the handler runs: do not retain the object
 * or read its properties from another thread after the handler returns.
 */
class HvHttpRequest internal constructor(internal val handle: Long) {

    val method: String
        get() = HvPlatform.httpRequestMethod(handle)

    /** The full request URL as sent by the client. */
    val url: String
        get() = HvPlatform.httpRequestUrl(handle)

    /** The path portion of the URL (percent-decoded). */
    val path: String
        get() = HvPlatform.httpRequestPath(handle)

    val headers: Map<String, String>
        get() = parseHeaders(HvPlatform.httpRequestHeaders(handle))

    val body: ByteArray
        get() = HvPlatform.httpRequestBody(handle)

    val bodyText: String
        get() = body.decodeToString()

    /** Case-insensitive header lookup; null when absent. */
    fun header(name: String): String? =
        HvPlatform.httpRequestHeader(handle, name).takeIf { it.isNotEmpty() }

    /**
     * Looks up a query parameter or a RESTful path parameter (`:name` /
     * `{name}` in the route); null when absent.
     */
    fun param(name: String): String? =
        HvPlatform.httpRequestParam(handle, name).takeIf { it.isNotEmpty() }

    /** All query/path parameters of this request. */
    fun params(): Map<String, String> =
        HvRaw.callString(HvOp.HTTP_REQ_PARAMS, h = handle).lineSequence().mapNotNull { line ->
            val idx = line.indexOf('=')
            if (idx <= 0) null else Hv.urlDecode(line.substring(0, idx)) to Hv.urlDecode(line.substring(idx + 1))
        }.toMap()

    /** Value of a request cookie (`Cookie` header / parsed cookie jar). */
    fun cookie(name: String): String? =
        HvRaw.callString(HvOp.HTTP_REQ_COOKIE, h = handle, s1 = name).takeIf { it.isNotEmpty() }

    /** All request cookies as a name -> value map. */
    fun cookies(): Map<String, String> =
        HvRaw.callString(HvOp.HTTP_REQ_COOKIES, h = handle).lineSequence().mapNotNull { line ->
            val idx = line.indexOf('=')
            if (idx <= 0) null else Hv.urlDecode(line.substring(0, idx)) to Hv.urlDecode(line.substring(idx + 1))
        }.toMap()

    /** Multipart form field value (`HttpRequest::GetFormData`). */
    fun form(name: String): String? =
        HvRaw.callString(HvOp.HTTP_REQ_FORM, h = handle, s1 = name).takeIf { it.isNotEmpty() }

    /** `application/x-www-form-urlencoded` field value (`GetUrlEncoded`). */
    fun urlEncoded(name: String): String? =
        HvRaw.callString(HvOp.HTTP_REQ_URLENCODED, h = handle, s1 = name).takeIf { it.isNotEmpty() }

    /** Client IP/port of the connection (`HttpRequest::client_addr`). */
    val clientIp: String
        get() = HvRaw.callString(HvOp.HTTP_REQ_CLIENT_IP, h = handle)

    val clientPort: Int
        get() = HvRaw.call(HvOp.HTTP_REQ_CLIENT_PORT, h = handle).toInt()

    /**
     * Saves a multipart uploaded file field to [path] (a directory or full
     * filename), returning the HTTP status (`200` on success). In directory
     * mode the uploaded filename is reduced to its basename and rejected if
     * it is empty, `.` or `..`.
     */
    fun saveFormFile(name: String, path: String): Int =
        HvRaw.call(HvOp.HTTP_REQ_SAVE_FORM_FILE, h = handle, s1 = name, s2 = path).toInt()
}

/**
 * Mutable response passed to [HvHttpServer.use] middleware handlers. Mutate
 * status/headers/body, then return `true` from the middleware to continue to
 * the route handler or `false` to send this response immediately.
 */
class HvHttpResponseMutator internal constructor(private val ctx: Long) {
    internal var responded: Boolean = false
        private set

    fun status(status: Int) {
        HvRaw.call(HvOp.HTTP_CTX_SET_STATUS, h = ctx, a = status.toLong())
    }

    fun header(name: String, value: String) {
        validateHeaderName(name)
        validateHeaderValue(value)
        HvRaw.call(HvOp.HTTP_CTX_SET_HEADER, h = ctx, s1 = name, s2 = value)
    }

    fun body(data: ByteArray) {
        HvRaw.call(HvOp.HTTP_CTX_SET_BODY, h = ctx, data = data)
    }

    fun bodyText(text: String) = body(text.encodeToByteArray())

    fun json(json: String) {
        header("Content-Type", "application/json; charset=utf-8")
        bodyText(json)
    }

    /** Full response (also marks the request handled). */
    fun respond(status: Int, headers: Map<String, String> = emptyMap(), body: ByteArray = ByteArray(0)) {
        responded = true
        HvRaw.call(HvOp.HTTP_CTX_RESPOND, h = ctx, a = status.toLong(), s1 = encodeHeaders(headers), data = body)
    }

    /** Redirect response with a validated `Location` header (marks the request handled). */
    fun redirect(location: String, status: Int = 302) {
        validateHeaderValue(location)
        responded = true
        HvRaw.call(HvOp.HTTP_RESPOND_REDIRECT, h = ctx, a = status.toLong(), s1 = location)
    }
}

/**
 * Async HTTP response writer (`HttpResponseWriter`) handed to
 * [HvHttpServer.routeAsync] handlers. Writes are safe from any thread; call
 * [end], [writeResponse] or [close] when done (or implement `onClose` to
 * clean up after a client disconnect).
 */
class HvHttpResponseWriter internal constructor(val id: Long) : AutoCloseable {
    private val closed = AtomicBoolean(false)

    /** Invoked when the client disconnects before the writer ended. */
    var onClose: (() -> Unit)? = null
    internal var onReleased: (() -> Unit)? = null

    val isOpen: Boolean
        get() = !closed.load() && isConnected()

    private fun op(
        operation: Int,
        number: Long = 0L,
        s1: String? = null,
        s2: String? = null,
        data: ByteArray? = null,
    ): Int = HvRaw.call(
        HvOp.HTTP_WRITER_OP, h = id, a = operation.toLong(), b = number, s1 = s1, s2 = s2, data = data,
    ).toInt()

    fun begin(): Int = op(0)
    fun writeStatus(status: Int): Int = op(1, status.toLong())
    fun writeHeader(name: String, value: String): Int = op(2, 0, name, value)
    fun endHeaders(key: String? = null, value: String? = null): Int = op(3, 0, key, value)
    fun writeBody(data: ByteArray): Int = op(4, 0, data = data)
    fun writeBody(text: String): Int = writeBody(text.encodeToByteArray())
    fun writeChunked(data: ByteArray): Int = op(5, 0, data = data)
    fun endChunked(): Int = op(6)
    fun sse(data: String, event: String? = null): Int = op(7, 0, s1 = data, s2 = event)

    /** Ends the response, optionally sending final bytes. */
    fun end(data: ByteArray? = null): Int {
        val ret = op(8, 0, data = data)
        markClosed()
        return ret
    }

    /** Sends a complete response and ends it. */
    fun writeResponse(
        status: Int,
        headers: Map<String, String> = emptyMap(),
        body: ByteArray = ByteArray(0),
    ): Int {
        val ret = op(9, status.toLong(), s1 = encodeHeaders(headers), data = body)
        markClosed()
        return ret
    }

    fun isConnected(): Boolean = op(11) != 0

    /** Closes the underlying connection (`writer->close(true)`). */
    fun closeConnection(): Int {
        val ret = op(10)
        markClosed()
        return ret
    }

    internal fun handleRemoteClose() {
        if (closed.compareAndSet(false, true)) onClose?.invoke()
    }

    private fun markClosed() {
        if (closed.compareAndSet(false, true)) onReleased?.invoke()
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            op(10)
            onReleased?.invoke()
        }
    }
}

/** A server-side WebSocket connection (`WebSocketChannel`). */
class HvWebSocketConnection(val id: Long) {
    fun send(data: ByteArray, opcode: Int = OPCODE_TEXT): Int =
        HvRaw.call(HvOp.WS_SERVER_OP, h = id, a = 0, b = opcode.toLong(), data = data).toInt()

    fun sendText(text: String): Int = send(text.encodeToByteArray(), OPCODE_TEXT)
    fun sendBinary(data: ByteArray): Int = send(data, OPCODE_BINARY)
    fun sendPing(): Int = HvRaw.call(HvOp.WS_SERVER_OP, h = id, a = 1).toInt()
    fun close(): Int = HvRaw.call(HvOp.WS_SERVER_OP, h = id, a = 2).toInt()
    val isConnected: Boolean
        get() = HvRaw.call(HvOp.WS_SERVER_OP, h = id, a = 3) != 0L

    companion object {
        const val OPCODE_TEXT = 1
        const val OPCODE_BINARY = 2
        const val OPCODE_CLOSE = 8
        const val OPCODE_PING = 9
        const val OPCODE_PONG = 10
    }
}

/**
 * An HTTP server bound to `host:port` (libhv `HttpServer` / `HttpService`).
 *
 * Register routes, middleware, static directories, proxies, TLS and WebSocket
 * handlers before calling [start]. Sync handlers run on libhv's IO thread;
 * [routeAsync] handlers run on libhv's async threadpool and receive an
 * [HvHttpResponseWriter] for streaming/SSE/deferred responses. [start] binds
 * the listener and serves on background worker thread(s); [port] then holds
 * the actual port (useful with port 0). [close] stops the workers and frees
 * the server; it is idempotent and cannot be restarted afterwards. Do not call
 * [close] from inside a route/middleware callback: it waits for the worker
 * threads to stop.
 */
class HvHttpServer(
    val host: String = "0.0.0.0",
    port: Int = 8080,
) : AutoCloseable {

    private class Route(
        val method: String,
        val path: String,
        val handler: (HvHttpRequest) -> HvHttpResponse,
    )

    private class AsyncRoute(
        val method: String,
        val path: String,
        val handler: (HvHttpRequest, HvHttpResponseWriter) -> Unit,
    )

    private class Middleware(
        val handler: (HvHttpRequest, HvHttpResponseMutator) -> Boolean,
    )

    private class WsConfig(
        val pingIntervalMs: Int,
        val onOpen: ((HvWebSocketConnection, String) -> Unit)?,
        val onMessage: ((HvWebSocketConnection, ByteArray, Int) -> Unit)?,
        val onClose: ((HvWebSocketConnection) -> Unit)?,
    )

    private val requestedPort = port
    private val routes = mutableListOf<Route>()
    private val asyncRoutes = mutableListOf<AsyncRoute>()
    private val middlewares = mutableListOf<Middleware>()
    private val staticDirs = mutableListOf<Pair<String, String>>()
    private val reverseProxies = mutableListOf<Pair<String, String>>()
    private val trustedProxies = mutableListOf<String>()
    private val noProxies = mutableListOf<String>()
    private var forwardProxy = false
    private var cors = false
    private var sslContext: HvTlsContext? = null
    private var wsConfig: WsConfig? = null
    private val routeIds = mutableListOf<Long>()
    private val writers = AtomicReference<Map<Long, HvHttpResponseWriter>>(emptyMap())
    private val wsConnections = AtomicReference<Map<Long, HvWebSocketConnection>>(emptyMap())
    private var handle = 0L
    private var running = false
    private val closed = AtomicBoolean(false)

    /** The bound port; equals [requestedPort] before [start], actual port after. */
    var port: Int = port
        private set

    /** Number of libhv worker threads (must be set before [start]). */
    var workerThreads: Int = 1
    /** Number of libhv worker processes (0 = single process; must be set before [start]). */
    var workerProcesses: Int = 0
    /** Maximum connections per worker (`worker_connections`). */
    var maxConnections: Int = 1024
    /** HTTP keep-alive timeout in seconds (0 = libhv default). */
    var keepaliveTimeoutSec: Int = 0
    /** Response rate limit in KB/s (0 = unlimited). */
    var rateLimitKbPerSec: Int = 0
    /** Enable libhv access logging. */
    var accessLog: Boolean = false
    /** HTTP protocol version (1 or 2 when built with nghttp2). */
    var httpVersion: Int = 1
    /** HTTPS port used when [enableSsl] is configured. */
    var httpsPort: Int = 8443
    /** Static file document root (`HttpService::document_root`). */
    var documentRoot: String? = null
    var homePage: String? = null
    var errorPage: String? = null
    var indexOf: String? = null
    /** Base URL prefix for route matching (`HttpService::base_url`); null keeps empty. */
    var baseUrl: String? = null
    /** Max size in bytes of a file cached in memory; null keeps libhv's default (4 MiB). */
    var maxFileCacheSize: Int? = null
    /** Interval in seconds between file-cache stat checks; null keeps libhv's default (10 s). */
    var fileCacheStatIntervalSec: Int? = null
    /** Expiry in seconds for cached file entries; null keeps libhv's default (60 s). */
    var fileCacheExpiredTimeSec: Int? = null
    /** Reverse/forward proxy connect timeout in seconds; null keeps libhv's default. */
    var proxyConnectTimeoutSec: Int? = null
    /** Reverse/forward proxy read timeout in seconds; null keeps libhv's default (disabled). */
    var proxyReadTimeoutSec: Int? = null
    /** Reverse/forward proxy write timeout in seconds; null keeps libhv's default (disabled). */
    var proxyWriteTimeoutSec: Int? = null

    init {
        require(port in 0..65535) { "port out of range: $port" }
    }

    fun get(path: String, handler: (HvHttpRequest) -> HvHttpResponse) = route("GET", path, handler)
    fun post(path: String, handler: (HvHttpRequest) -> HvHttpResponse) = route("POST", path, handler)
    fun put(path: String, handler: (HvHttpRequest) -> HvHttpResponse) = route("PUT", path, handler)
    fun delete(path: String, handler: (HvHttpRequest) -> HvHttpResponse) = route("DELETE", path, handler)
    fun patch(path: String, handler: (HvHttpRequest) -> HvHttpResponse) = route("PATCH", path, handler)
    fun head(path: String, handler: (HvHttpRequest) -> HvHttpResponse) = route("HEAD", path, handler)
    fun options(path: String, handler: (HvHttpRequest) -> HvHttpResponse) = route("OPTIONS", path, handler)
    fun any(path: String, handler: (HvHttpRequest) -> HvHttpResponse) {
        for (method in listOf("HEAD", "GET", "POST", "PUT", "DELETE", "PATCH", "OPTIONS")) route(method, path, handler)
    }

    fun getAsync(path: String, handler: (HvHttpRequest, HvHttpResponseWriter) -> Unit) = routeAsync("GET", path, handler)
    fun postAsync(path: String, handler: (HvHttpRequest, HvHttpResponseWriter) -> Unit) = routeAsync("POST", path, handler)
    fun putAsync(path: String, handler: (HvHttpRequest, HvHttpResponseWriter) -> Unit) = routeAsync("PUT", path, handler)
    fun deleteAsync(path: String, handler: (HvHttpRequest, HvHttpResponseWriter) -> Unit) = routeAsync("DELETE", path, handler)
    fun patchAsync(path: String, handler: (HvHttpRequest, HvHttpResponseWriter) -> Unit) = routeAsync("PATCH", path, handler)

    /** Registers a synchronous route; paths may use `:name` / `{name}` parameters and `*`. */
    fun route(method: String, path: String, handler: (HvHttpRequest) -> HvHttpResponse) {
        check(!closed.load() && !running && handle == 0L) { "cannot register routes after start()" }
        routes.add(Route(method.uppercase(), path, handler))
    }

    /** Registers an async route whose handler controls an [HvHttpResponseWriter]. */
    fun routeAsync(method: String, path: String, handler: (HvHttpRequest, HvHttpResponseWriter) -> Unit) {
        check(!closed.load() && !running && handle == 0L) { "cannot register routes after start()" }
        asyncRoutes.add(AsyncRoute(method.uppercase(), path, handler))
    }

    /** Registers middleware; return `true` to continue, `false` to respond early. */
    fun use(handler: (HvHttpRequest, HvHttpResponseMutator) -> Boolean) {
        check(!closed.load() && !running && handle == 0L) { "cannot register middleware after start()" }
        middlewares.add(Middleware(handler))
    }

    /** Serves files under [dir] for requests starting with [prefix] (`HttpService::Static`). */
    fun static(prefix: String, dir: String) {
        check(!closed.load() && !running && handle == 0L) { "cannot configure static files after start()" }
        staticDirs.add(prefix to dir)
    }

    /** Reverse-proxies requests under [path] to [url] (`HttpService::Proxy`). */
    fun reverseProxy(path: String, url: String) {
        check(!closed.load() && !running && handle == 0L) { "cannot configure proxy after start()" }
        reverseProxies.add(path to url)
    }

    fun enableForwardProxy() {
        check(!closed.load() && !running && handle == 0L) { "cannot configure proxy after start()" }
        forwardProxy = true
    }

    fun addTrustProxy(host: String) {
        check(!closed.load() && !running && handle == 0L) { "cannot configure proxy after start()" }
        trustedProxies.add(host)
    }

    fun addNoProxy(host: String) {
        check(!closed.load() && !running && handle == 0L) { "cannot configure proxy after start()" }
        noProxies.add(host)
    }

    /** Adds CORS response headers (`HttpService::AllowCORS`). */
    fun allowCors() {
        check(!closed.load() && !running && handle == 0L) { "cannot configure CORS after start()" }
        cors = true
    }

    /** Serves HTTPS on [httpsPort] using [context] (server context with cert/key). */
    fun enableSsl(context: HvTlsContext, httpsPort: Int = 8443) {
        check(!closed.load() && !running && handle == 0L) { "cannot configure TLS after start()" }
        require(httpsPort in 1..65535) { "httpsPort out of range: $httpsPort" }
        sslContext = context
        this.httpsPort = httpsPort
    }

    /** Enables WebSocket upgrades (`WebSocketService`) with optional ping interval. */
    fun websocket(
        pingIntervalMs: Int = 0,
        onOpen: ((HvWebSocketConnection, String) -> Unit)? = null,
        onMessage: ((HvWebSocketConnection, ByteArray, Int) -> Unit)? = null,
        onClose: ((HvWebSocketConnection) -> Unit)? = null,
    ) {
        check(!closed.load() && !running && handle == 0L) { "cannot configure WebSocket after start()" }
        wsConfig = WsConfig(pingIntervalMs, onOpen, onMessage, onClose)
    }

    /** Registered paths when running, or the queued route paths before start. */
    fun paths(): List<String> {
        if (handle != 0L) {
            return HvRaw.callString(HvOp.HTTP_SERVER_PATHS, h = handle).lines().filter { it.isNotEmpty() }
        }
        return routes.map { it.path } + asyncRoutes.map { it.path }
    }

    private fun putWriter(id: Long, writer: HvHttpResponseWriter) {
        while (true) {
            val current = writers.load()
            if (writers.compareAndSet(current, current + (id to writer))) return
        }
    }

    private fun removeWriter(id: Long): HvHttpResponseWriter? {
        while (true) {
            val current = writers.load()
            val writer = current[id] ?: return null
            if (writers.compareAndSet(current, current - id)) return writer
        }
    }

    private fun putWsConn(id: Long, conn: HvWebSocketConnection) {
        while (true) {
            val current = wsConnections.load()
            if (wsConnections.compareAndSet(current, current + (id to conn))) return
        }
    }

    private fun removeWsConn(id: Long): HvWebSocketConnection? {
        while (true) {
            val current = wsConnections.load()
            val conn = current[id] ?: return null
            if (wsConnections.compareAndSet(current, current - id)) return conn
        }
    }

    private fun serverSet(key: Int, value: Long = 0L, s1: String? = null, s2: String? = null): Long =
        HvRaw.call(HvOp.HTTP_SERVER_SET, h = handle, a = key.toLong(), b = value, s1 = s1, s2 = s2)

    /** Binds the listeners and starts the worker thread(s). Returns this server. */
    fun start(): HvHttpServer {
        check(!closed.load() && !running && handle == 0L) { "server is already started" }
        val server = HvRaw.call(
            HvOp.HTTP_SERVER_NEW_EX,
            s1 = host,
            a = requestedPort.toLong(),
            b = workerThreads.toLong(),
            c = workerProcesses.toLong(),
        )
        if (server == 0L) throw HvException(-1, "failed to create HTTP server on $host:$requestedPort")
        handle = server
        try {
            serverSet(2, maxConnections.toLong())
            if (keepaliveTimeoutSec > 0) serverSet(4, keepaliveTimeoutSec.toLong())
            if (rateLimitKbPerSec > 0) serverSet(5, rateLimitKbPerSec.toLong())
            if (httpVersion != 1) serverSet(3, httpVersion.toLong())
            serverSet(10, if (accessLog) 1L else 0L)
            documentRoot?.let { serverSet(6, s1 = it) }
            homePage?.let { serverSet(7, s1 = it) }
            errorPage?.let { serverSet(8, s1 = it) }
            indexOf?.let { serverSet(9, s1 = it) }
            baseUrl?.let { serverSet(23, s1 = it) }
            maxFileCacheSize?.let { serverSet(17, it.toLong()) }
            fileCacheExpiredTimeSec?.let { serverSet(18, it.toLong()) }
            fileCacheStatIntervalSec?.let { serverSet(19, it.toLong()) }
            proxyConnectTimeoutSec?.let { serverSet(20, it.toLong()) }
            proxyReadTimeoutSec?.let { serverSet(21, it.toLong()) }
            proxyWriteTimeoutSec?.let { serverSet(22, it.toLong()) }
            if (forwardProxy) serverSet(11, 1L)
            for (trusted in trustedProxies) serverSet(12, s1 = trusted)
            for (noProxy in noProxies) serverSet(13, s1 = noProxy)
            if (cors) serverSet(14, 1L)
            for ((prefix, dir) in staticDirs) serverSet(15, s1 = prefix, s2 = dir)
            for ((path, url) in reverseProxies) serverSet(16, s1 = path, s2 = url)
            sslContext?.let {
                HvRaw.call(HvOp.HTTP_SERVER_ENABLE_SSL, h = handle, a = httpsPort.toLong(), b = it.handle)
            }

            for (route in routes) {
                val id = HvEvents.nextId()
                HvEvents.register(id) { ev ->
                    if (ev.kind == HV_EVENT_HTTP_REQUEST && ev.id == id) {
                        val request = HvHttpRequest(ev.code)
                        val response = try {
                            route.handler(request)
                        } catch (t: Throwable) {
                            println("libhv-kmp: uncaught exception in HTTP handler: ${t.stackTraceToString()}")
                            HvHttpResponse.text("Internal Server Error", 500)
                        }
                        if (response.filePath != null) {
                            HvRaw.call(
                                HvOp.HTTP_RESPOND_FILE,
                                h = ev.code,
                                a = response.status.toLong(),
                                s1 = response.filePath,
                                s2 = response.header("Content-Type") ?: "",
                                data = encodeHeaders(response.headers).encodeToByteArray(),
                            )
                        } else {
                            HvPlatform.httpRespond(
                                ev.code,
                                response.status,
                                encodeHeaders(response.headers),
                                response.body,
                            )
                        }
                    }
                }
                routeIds.add(id)
                val ret = HvPlatform.httpServerRoute(handle, route.method, route.path, id)
                if (ret != 0) {
                    throw HvException(ret, "failed to register route ${route.method} ${route.path}")
                }
            }

            for (route in asyncRoutes) {
                val id = HvEvents.nextId()
                HvEvents.register(id) { ev ->
                    when (ev.kind) {
                        HV_EVENT_HTTP_REQUEST -> {
                            val writerId = HvRaw.call(HvOp.HTTP_REQ_WRITER_ID, h = ev.code)
                            if (writerId == 0L) return@register
                            val writer = HvHttpResponseWriter(writerId)
                            writer.onReleased = { removeWriter(writerId) }
                            putWriter(writerId, writer)
                            val request = HvHttpRequest(ev.code)
                            try {
                                route.handler(request, writer)
                            } catch (t: Throwable) {
                                println("libhv-kmp: uncaught exception in async HTTP handler: ${t.stackTraceToString()}")
                                if (writer.isOpen) {
                                    writer.writeResponse(500, emptyMap(), "Internal Server Error".encodeToByteArray())
                                }
                            }
                        }
                        HV_EVENT_HTTP_WRITER_CLOSE -> {
                            val writer = removeWriter(ev.code)
                            writer?.handleRemoteClose()
                        }
                    }
                }
                routeIds.add(id)
                val ret = HvRaw.call(
                    HvOp.HTTP_SERVER_ROUTE_ASYNC, h = handle,
                    s1 = route.method, s2 = route.path, a = id,
                )
                if (ret != 0L) {
                    throw HvException(ret.toInt(), "failed to register async route ${route.method} ${route.path}")
                }
            }

            for (middleware in middlewares) {
                val id = HvEvents.nextId()
                HvEvents.register(id) { ev ->
                    if (ev.kind == HV_EVENT_HTTP_REQUEST && ev.id == id) {
                        val request = HvHttpRequest(ev.code)
                        val mutator = HvHttpResponseMutator(ev.code)
                        val proceed = try {
                            middleware.handler(request, mutator)
                        } catch (t: Throwable) {
                            println("libhv-kmp: uncaught exception in middleware: ${t.stackTraceToString()}")
                            mutator.respond(500, emptyMap(), "Internal Server Error".encodeToByteArray())
                            false
                        }
                        if (proceed && !mutator.responded) {
                            HvRaw.call(HvOp.HTTP_CTX_CONTINUE, h = ev.code)
                        }
                    }
                }
                routeIds.add(id)
                val ret = HvRaw.call(HvOp.HTTP_SERVER_MIDDLEWARE, h = handle, a = id)
                if (ret != 0L) {
                    throw HvException(ret.toInt(), "failed to register middleware")
                }
            }

            wsConfig?.let { cfg ->
                val eventId = HvEvents.nextId()
                HvEvents.register(eventId) { ev ->
                    when (ev.kind) {
                        HV_EVENT_WS_OPEN -> {
                            val conn = HvWebSocketConnection(ev.code)
                            putWsConn(ev.code, conn)
                            cfg.onOpen?.invoke(conn, ev.data?.decodeToString() ?: "")
                        }
                        HV_EVENT_WS_MESSAGE -> {
                            val conn = wsConnections.load()[ev.code]
                                ?: HvWebSocketConnection(ev.code).also { putWsConn(ev.code, it) }
                            cfg.onMessage?.invoke(conn, ev.data ?: ByteArray(0), ev.error)
                        }
                        HV_EVENT_WS_CLOSE -> {
                            val conn = removeWsConn(ev.code) ?: HvWebSocketConnection(ev.code)
                            cfg.onClose?.invoke(conn)
                        }
                    }
                }
                routeIds.add(eventId)
                val ret = HvRaw.call(
                    HvOp.HTTP_SERVER_ENABLE_WS, h = handle,
                    a = eventId, b = cfg.pingIntervalMs.toLong(),
                )
                if (ret != 0L) {
                    throw HvException(ret.toInt(), "failed to enable WebSocket")
                }
            }

            val ret = HvPlatform.httpServerStart(handle)
            if (ret != 0) throw HvException(ret, "failed to start HTTP server on $host:$requestedPort")
            port = HvPlatform.httpServerPort(handle)
            running = true
            return this
        } catch (t: Throwable) {
            release()
            throw t
        }
    }

    private fun release() {
        for (id in routeIds) HvEvents.unregister(id)
        routeIds.clear()
        writers.store(emptyMap())
        wsConnections.store(emptyMap())
        if (handle != 0L) {
            HvPlatform.httpServerStop(handle)
            HvPlatform.httpServerFree(handle)
            handle = 0L
        }
        running = false
    }

    /** Stops the workers, unregisters the routes and frees the server. */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        release()
    }
}
