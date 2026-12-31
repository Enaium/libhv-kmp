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
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** A parsed HTTP cookie (`HttpCookie`). */
data class HvCookie(
    val name: String,
    val value: String,
    val path: String = "",
    val domain: String = "",
    val expires: String = "",
    val maxAge: Int = 0,
    val secure: Boolean = false,
    val httpOnly: Boolean = false,
)

data class HvProxy(val host: String, val port: Int)

/**
 * Extra options shared by the [HvHttp] convenience helpers.
 *
 * @param connectTimeoutSec defaults to the request timeout when null
 * @param redirect whether libhv follows 3xx responses
 * @param retryCount async retry attempts (`HttpRequest::SetRetry`)
 * @param retryDelayMs delay between async retries
 * @param proxy HTTP proxy for the request (`HttpRequest::SetProxy`)
 * @param sslContext custom TLS context (client contexts; see [HvTls])
 * @param range optional `Range: bytes=from-to` header
 */
data class HvHttpOptions(
    val connectTimeoutSec: Int? = null,
    val redirect: Boolean = true,
    val retryCount: Int = 0,
    val retryDelayMs: Int = 0,
    val proxy: HvProxy? = null,
    val sslContext: HvTlsContext? = null,
    val range: LongRange? = null,
    val httpVersion: Int = 1,
)

/** Handle to an in-flight asynchronous HTTP request; call [cancel] to abort it. */
class HvHttpTask internal constructor(val requestId: Long) {
    private val cancelled = AtomicBoolean(false)

    val isCancelled: Boolean
        get() = cancelled.load()

    /** Sets the libhv request's cancel flag; returns false if it already finished. */
    fun cancel(): Boolean {
        if (!cancelled.compareAndSet(false, true)) return false
        return HvRaw.call(HvOp.HTTP_CANCEL, a = requestId) == 0L
    }
}

/**
 * A fully configurable HTTP request (libhv `HttpRequest` + `HttpClient`).
 *
 * ```kotlin
 * val response = HvHttpCall("GET", "https://example.com/")
 *     .header("Accept", "application/json")
 *     .timeout(10)
 *     .execute()
 * ```
 */
class HvHttpCall(val method: String, val url: String) {

    val headers = LinkedHashMap<String, String>()
    var body: ByteArray = ByteArray(0)
    var timeoutSec: Int = 60
    var connectTimeoutSec: Int = 60
    var redirect: Boolean = true
    var retryCount: Int = 0
    var retryDelayMs: Int = 0
    var proxy: HvProxy? = null
    var sslContext: HvTlsContext? = null
    /** HTTP protocol version: 1 (default) or 2 (HTTP/2 via nghttp2, e.g. h2c prior knowledge). */
    var httpVersion: Int = 1

    /** Inclusive byte range sent as `Range: bytes=first-last`; [Long.MAX_VALUE] means open-ended. */
    var range: LongRange? = null

    private var authKind = 0
    private var authUser = ""
    private var authPass = ""
    private var authToken = ""

    fun header(name: String, value: String): HvHttpCall = apply {
        validateHeaderName(name)
        validateHeaderValue(value)
        headers[name] = value
    }
    /** Removes any header whose name matches [name] case-insensitively. */
    fun removeHeader(name: String): HvHttpCall = apply {
        headers.keys.removeAll { it.equals(name, ignoreCase = true) }
    }
    fun addHeaders(headers: Map<String, String>): HvHttpCall = apply {
        for ((name, value) in headers) {
            validateHeaderName(name)
            validateHeaderValue(value)
        }
        this.headers.putAll(headers)
    }
    fun bodyBytes(data: ByteArray): HvHttpCall = apply { body = data }
    fun bodyText(text: String, contentType: String = "text/plain; charset=utf-8"): HvHttpCall =
        apply { body = text.encodeToByteArray(); headers["Content-Type"] = contentType }
    fun json(json: String): HvHttpCall = bodyText(json, "application/json; charset=utf-8")
    fun timeout(seconds: Int, connectSeconds: Int = seconds): HvHttpCall =
        apply { timeoutSec = seconds; connectTimeoutSec = connectSeconds }
    fun basicAuth(username: String, password: String): HvHttpCall =
        apply { authKind = 1; authUser = username; authPass = password }
    fun bearerToken(token: String): HvHttpCall = apply { authKind = 2; authToken = token }
    fun setProxy(host: String, port: Int): HvHttpCall = apply { proxy = HvProxy(host, port) }

    internal fun buildRequest(): Long {
        for ((name, value) in headers) {
            validateHeaderName(name)
            validateHeaderValue(value)
        }
        require(httpVersion == 1 || httpVersion == 2) { "httpVersion must be 1 or 2: $httpVersion" }
        range?.let {
            require(it.first >= 0) { "range start must be non-negative" }
            require(it.last == Long.MAX_VALUE || it.last >= it.first) { "invalid range: $it" }
        }
        val handle = HvRaw.call(HvOp.HTTP_REQ_NEW, s1 = method, s2 = url)
        if (handle == 0L) throw HvException(-1, "failed to create HTTP request")
        HvRaw.call(
            HvOp.HTTP_REQ_SET_OPTION, h = handle, a = 0,
            b = timeoutSec.toLong(), c = connectTimeoutSec.toLong(),
        )
        if (!redirect) HvRaw.call(HvOp.HTTP_REQ_SET_OPTION, h = handle, a = 1, b = 0)
        if (httpVersion != 1) {
            HvRaw.call(HvOp.HTTP_REQ_SET_OPTION, h = handle, a = 5, b = httpVersion.toLong(), c = 0)
        }
        if (retryCount != 0 || retryDelayMs != 0) {
            HvRaw.call(
                HvOp.HTTP_REQ_SET_OPTION, h = handle, a = 2,
                b = retryCount.toLong(), c = retryDelayMs.toLong(),
            )
        }
        range?.let {
            val from = it.first
            val to = if (it.last == Long.MAX_VALUE) -1L else it.last
            HvRaw.call(HvOp.HTTP_REQ_SET_OPTION, h = handle, a = 3, b = from, c = to)
        }
        for ((name, value) in headers) {
            HvRaw.call(HvOp.HTTP_REQ_SET_HEADER, h = handle, s1 = name, s2 = value)
        }
        when (authKind) {
            1 -> HvRaw.call(HvOp.HTTP_REQ_SET_AUTH, h = handle, a = 0, s1 = authUser, s2 = authPass)
            2 -> HvRaw.call(HvOp.HTTP_REQ_SET_AUTH, h = handle, a = 1, s1 = authToken)
        }
        proxy?.let { HvRaw.call(HvOp.HTTP_REQ_SET_PROXY, h = handle, a = it.port.toLong(), s1 = it.host) }
        sslContext?.let { HvRaw.call(HvOp.HTTP_REQ_SET_SSL_CTX, h = handle, a = it.handle) }
        if (body.isNotEmpty()) HvRaw.call(HvOp.HTTP_REQ_SET_BODY, h = handle, data = body)
        return handle
    }

    /** Performs the request synchronously on the calling thread. */
    fun execute(): HvHttpResponse {
        val req = buildRequest()
        val respHandle = try {
            HvRaw.call(HvOp.HTTP_SEND, h = req)
        } finally {
            HvRaw.call(HvOp.HTTP_REQ_FREE, h = req)
        }
        if (respHandle == 0L) return HvHttpResponse(error = -1)
        return readNativeHttpResponse(respHandle, free = true)
    }

    /** Submits the request to libhv's async HTTP client; [onResponse] runs off-thread. */
    fun executeAsync(onResponse: (HvHttpResponse) -> Unit): HvHttpTask {
        val req = buildRequest()
        val requestId = HvEvents.nextId()
        HvEvents.register(requestId) { ev ->
            if (ev.kind == HV_EVENT_HTTP_RESPONSE && ev.id == requestId) {
                HvEvents.unregister(requestId)
                onResponse(readNativeHttpResponse(ev.code, free = false))
            }
        }
        val ret = try {
            HvRaw.call(HvOp.HTTP_SEND_ASYNC, h = req, a = requestId)
        } finally {
            HvRaw.call(HvOp.HTTP_REQ_FREE, h = req)
        }
        if (ret != 0L) {
            HvEvents.unregister(requestId)
            throw HvException(ret.toInt(), "failed to submit async HTTP request")
        }
        return HvHttpTask(requestId)
    }

    /**
     * Streaming variant: [onChunk] receives raw parser chunks with the
     * `http_parser_state` code, [onComplete] the final response. Runs off-thread.
     */
    fun streamAsync(
        onChunk: (ByteArray, Int) -> Unit,
        onComplete: (HvHttpResponse) -> Unit,
    ): HvHttpTask {
        val req = buildRequest()
        val requestId = HvEvents.nextId()
        HvEvents.register(requestId) { ev ->
            when (ev.kind) {
                HV_EVENT_HTTP_STREAM -> onChunk(ev.data ?: ByteArray(0), ev.error)
                HV_EVENT_HTTP_STREAM_DONE -> {
                    HvEvents.unregister(requestId)
                    onComplete(readNativeHttpResponse(ev.code, free = false))
                }
            }
        }
        val ret = try {
            HvRaw.call(HvOp.HTTP_SEND_STREAM_ASYNC, h = req, a = requestId)
        } finally {
            HvRaw.call(HvOp.HTTP_REQ_FREE, h = req)
        }
        if (ret != 0L) {
            HvEvents.unregister(requestId)
            throw HvException(ret.toInt(), "failed to submit streaming HTTP request")
        }
        return HvHttpTask(requestId)
    }
}

/**
 * Reusable HTTP client (`http_client_t`): supports default headers, timeout,
 * proxy, TLS context and keep-alive connection reuse across [send] calls.
 */
class HvHttpClient(
    host: String? = null,
    port: Int = 80,
    https: Boolean = false,
) : AutoCloseable {

    private val handle = AtomicLong(
        HvRaw.call(
            HvOp.HTTP_CLIENT_NEW,
            a = port.toLong(),
            b = if (https) 1L else 0L,
            s1 = host ?: "",
        ),
    )
    private val closed = AtomicBoolean(false)
    private var timeoutValue = 0
    private var sslValue: HvTlsContext? = null

    init {
        if (handle.load() == 0L) throw HvException(-1, "failed to create HTTP client")
    }

    var timeoutSec: Int
        get() = timeoutValue
        set(value) {
            timeoutValue = value
            if (!closed.load()) HvRaw.call(HvOp.HTTP_CLIENT_SET_TIMEOUT, h = handle.load(), a = value.toLong())
        }

    var sslContext: HvTlsContext?
        get() = sslValue
        set(value) {
            sslValue = value
            if (!closed.load()) {
                HvRaw.call(HvOp.HTTP_CLIENT_SET_SSL_CTX, h = handle.load(), a = value?.handle ?: 0L)
            }
        }

    fun clearHeaders() {
        if (!closed.load()) HvRaw.call(HvOp.HTTP_CLIENT_HEADER_OP, h = handle.load(), a = 0)
    }

    fun setHeader(name: String, value: String) {
        validateHeaderName(name)
        validateHeaderValue(value)
        if (!closed.load()) HvRaw.call(HvOp.HTTP_CLIENT_HEADER_OP, h = handle.load(), a = 1, s1 = name, s2 = value)
    }

    fun deleteHeader(name: String) {
        if (!closed.load()) HvRaw.call(HvOp.HTTP_CLIENT_HEADER_OP, h = handle.load(), a = 2, s1 = name)
    }

    fun getHeader(name: String): String? =
        if (closed.load()) null
        else HvRaw.callString(HvOp.HTTP_CLIENT_GET_HEADER, h = handle.load(), s1 = name).takeIf { it.isNotEmpty() }

    fun setHttpProxy(host: String, port: Int) {
        if (!closed.load()) HvRaw.call(HvOp.HTTP_CLIENT_PROXY_OP, h = handle.load(), a = 0, b = port.toLong(), s1 = host)
    }

    fun setHttpsProxy(host: String, port: Int) {
        if (!closed.load()) HvRaw.call(HvOp.HTTP_CLIENT_PROXY_OP, h = handle.load(), a = 1, b = port.toLong(), s1 = host)
    }

    fun addNoProxy(host: String) {
        if (!closed.load()) HvRaw.call(HvOp.HTTP_CLIENT_PROXY_OP, h = handle.load(), a = 2, s1 = host)
    }

    /** Closes the client's cached keep-alive connection without freeing the client. */
    fun closeConnection(): Int =
        if (closed.load()) -1 else HvRaw.call(HvOp.HTTP_CLIENT_CLOSE, h = handle.load()).toInt()

    /** Sends a blocking request using this client's settings and connection cache. */
    fun send(call: HvHttpCall): HvHttpResponse {
        check(!closed.load()) { "HTTP client is closed" }
        val req = call.buildRequest()
        val respHandle = try {
            HvRaw.call(HvOp.HTTP_CLIENT_SEND, h = handle.load(), a = req)
        } finally {
            HvRaw.call(HvOp.HTTP_REQ_FREE, h = req)
        }
        return if (respHandle == 0L) HvHttpResponse(error = -1)
        else readNativeHttpResponse(respHandle, free = true)
    }

    /**
     * Submits an async request through this client; the client must stay open until completion.
     *
     * When this client or [call] carries an explicit [HvTlsContext], the
     * request is sent with that TLS context using the request's own options.
     */
    fun sendAsync(call: HvHttpCall, onResponse: (HvHttpResponse) -> Unit): HvHttpTask {
        check(!closed.load()) { "HTTP client is closed" }
        val req = call.buildRequest()
        if (call.sslContext == null) {
            sslValue?.let { ctx ->
                HvRaw.call(HvOp.HTTP_REQ_SET_SSL_CTX, h = req, a = ctx.handle)
            }
        }
        val requestId = HvEvents.nextId()
        HvEvents.register(requestId) { ev ->
            if (ev.kind == HV_EVENT_HTTP_RESPONSE && ev.id == requestId) {
                HvEvents.unregister(requestId)
                onResponse(readNativeHttpResponse(ev.code, free = false))
            }
        }
        val ret = try {
            HvRaw.call(HvOp.HTTP_CLIENT_SEND_ASYNC, h = handle.load(), a = req, b = requestId)
        } finally {
            HvRaw.call(HvOp.HTTP_REQ_FREE, h = req)
        }
        if (ret != 0L) {
            HvEvents.unregister(requestId)
            throw HvException(ret.toInt(), "failed to submit async HTTP request")
        }
        return HvHttpTask(requestId)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val h = handle.exchange(0L)
        if (h != 0L) HvRaw.call(HvOp.HTTP_CLIENT_FREE, h = h)
    }
}

internal fun parseCookiesText(text: String): List<HvCookie> =
    text.lineSequence().mapNotNull { line ->
        if (line.isEmpty()) return@mapNotNull null
        val p = line.split('\t')
        if (p.size < 8) return@mapNotNull null
        HvCookie(
            name = p[0],
            value = p[1],
            path = p[2],
            domain = p[3],
            expires = p[4],
            maxAge = p[5].toIntOrNull() ?: 0,
            secure = p[6] == "1",
            httpOnly = p[7] == "1",
        )
    }.toList()

internal fun readNativeHttpResponse(handle: Long, free: Boolean): HvHttpResponse {
    val meta = HvRaw.callString(HvOp.HTTP_RESP_META, h = handle).split('\u001f')
    val error = meta.getOrNull(0)?.toIntOrNull() ?: 0
    val status = meta.getOrNull(1)?.toIntOrNull() ?: 0
    val message = meta.getOrNull(2) ?: ""
    val headers = parseHeaders(HvRaw.callString(HvOp.HTTP_RESP_HEADERS, h = handle))
    val cookies = parseCookiesText(HvRaw.callString(HvOp.HTTP_RESP_COOKIES, h = handle))
    val body = HvRaw.callBytes(HvOp.HTTP_RESP_BODY, h = handle) ?: ByteArray(0)
    if (free) HvRaw.call(HvOp.HTTP_RESP_FREE, h = handle)
    return HvHttpResponse(error, status, message, headers, body, cookies)
}
