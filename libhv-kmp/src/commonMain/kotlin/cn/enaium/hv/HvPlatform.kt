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

package cn.enaium.hv

/**
 * Internal low-level bridge to the native shim (`hv_kmp_shim.h`).
 *
 * Two actuals exist: `jvmMain` (JNI) and `nativeMain` (cinterop). All public
 * API in commonMain is implemented on top of this bridge, so both platforms
 * share identical callback dispatch and lifecycle logic.
 */
internal expect object HvPlatform {
    fun setEventCallback(callback: (kind: Int, id: Long, data: ByteArray?, code: Long, error: Int) -> Unit)

    // Info, utilities
    fun version(): String
    fun versionCode(): Int
    fun strerror(code: Int): String
    fun setLogLevel(level: Int)
    fun setLogFile(path: String?): Int
    fun base64Encode(data: ByteArray): String
    fun base64Decode(text: String): ByteArray?
    fun md5Hex(data: ByteArray): String
    fun sha1Hex(data: ByteArray): String
    fun tickMs(): Long
    fun hrtimeUs(): Long
    fun sleepMs(ms: Int)
    fun rand(min: Int, max: Int): Int
    fun parseSize(text: String): Long
    fun parseTime(text: String): Long

    // Event loop and timers (handles are raw addresses, 0 = null)
    fun loopNew(): Long
    fun loopFree(ptr: Long)
    fun loopRun(ptr: Long): Int
    fun loopStop(ptr: Long)
    fun loopStart(ptr: Long): Int
    fun loopJoin(ptr: Long)
    fun loopPost(ptr: Long, taskId: Long): Int
    fun loopNowMs(ptr: Long): Long
    fun timerAdd(loop: Long, timeoutMs: Int, repeat: Int, timerId: Long): Long
    fun timerDel(timer: Long)

    // TCP
    fun tcpServerNew(loop: Long, host: String, port: Int, id: Long): Long
    fun tcpServerPort(server: Long): Int
    fun tcpServerClose(server: Long)
    fun tcpClientNew(loop: Long, host: String, port: Int, timeoutMs: Int, id: Long): Long
    fun tcpClientClose(client: Long)
    fun tcpWrite(conn: Long, data: ByteArray): Int
    fun tcpClose(conn: Long)
    fun connPeerAddr(conn: Long): String
    fun connLocalAddr(conn: Long): String

    // UDP
    fun udpServerNew(loop: Long, host: String, port: Int, id: Long): Long
    fun udpClientNew(loop: Long, host: String, port: Int, id: Long): Long
    fun udpPort(conn: Long): Int
    fun udpSend(conn: Long, data: ByteArray): Int
    fun udpSendTo(conn: Long, host: String, port: Int, data: ByteArray): Int
    fun udpPeerAddr(conn: Long): String

    // HTTP client
    fun httpSend(method: String, url: String, headersText: String, body: ByteArray, timeoutSec: Int): HvHttpResponse
    fun httpSendAsync(id: Long, method: String, url: String, headersText: String, body: ByteArray, timeoutSec: Int): Int
    fun readHttpResponse(handle: Long): HvHttpResponse

    // HTTP server
    fun httpServerNew(host: String, port: Int): Long
    fun httpServerRoute(server: Long, method: String, path: String, routeId: Long): Int
    fun httpServerStart(server: Long): Int
    fun httpServerPort(server: Long): Int
    fun httpServerStop(server: Long)
    fun httpServerFree(server: Long)
    fun httpRequestMethod(req: Long): String
    fun httpRequestUrl(req: Long): String
    fun httpRequestPath(req: Long): String
    fun httpRequestParam(req: Long, key: String): String
    fun httpRequestHeader(req: Long, key: String): String
    fun httpRequestHeaders(req: Long): String
    fun httpRequestBody(req: Long): ByteArray
    fun httpRespond(req: Long, status: Int, headersText: String, body: ByteArray)
}

private const val HEADER_TOKEN_EXTRA = "!#$%&'*+-.^_`|~"

internal fun validateHeaderName(name: String) {
    require(name.isNotEmpty()) { "header name must not be empty" }
    for (ch in name) {
        val c = ch.code
        val valid = (c in '0'.code..'9'.code) || (c in 'A'.code..'Z'.code) ||
            (c in 'a'.code..'z'.code) || HEADER_TOKEN_EXTRA.indexOf(ch) >= 0
        require(valid) { "invalid header name: $name" }
    }
}

internal fun validateHeaderValue(value: String) {
    require(value.none { it == '\r' || it == '\n' || it == '\u0000' }) {
        "invalid header value: contains CR, LF or NUL"
    }
}

/** Encodes a header map as `Name: Value\r\n` lines for the native shim. */
internal fun encodeHeaders(headers: Map<String, String>): String {
    if (headers.isEmpty()) return ""
    val out = StringBuilder()
    for ((name, value) in headers) {
        validateHeaderName(name)
        validateHeaderValue(value)
        out.append(name).append(": ").append(value).append("\r\n")
    }
    return out.toString()
}

/** Parses `Name: Value` lines returned by the native shim into a map. */
internal fun parseHeaders(text: String): Map<String, String> {
    if (text.isEmpty()) return emptyMap()
    val result = LinkedHashMap<String, String>()
    var start = 0
    while (start < text.length) {
        val nl = text.indexOf('\n', start)
        val end = if (nl < 0) text.length else nl
        var line = text.substring(start, end)
        if (line.endsWith("\r")) line = line.dropLast(1)
        val colon = line.indexOf(':')
        if (colon > 0) {
            val name = line.substring(0, colon).trim()
            val value = line.substring(colon + 1).trim()
            if (name.isNotEmpty()) result[name] = value
        }
        if (nl < 0) break
        start = nl + 1
    }
    return result
}
