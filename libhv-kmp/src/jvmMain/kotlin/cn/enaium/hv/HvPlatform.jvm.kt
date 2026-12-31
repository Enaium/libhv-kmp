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

internal actual object HvPlatform {

    actual fun setEventCallback(callback: (kind: Int, id: Long, data: ByteArray?, code: Long, error: Int) -> Unit) {
        Jni.dispatch = callback
    }

    actual fun version(): String = Jni.version()
    actual fun versionCode(): Int = Jni.versionCode()
    actual fun strerror(code: Int): String = Jni.strerror(code)
    actual fun setLogLevel(level: Int) = Jni.setLogLevel(level)
    actual fun setLogFile(path: String?): Int = Jni.setLogFile(path)
    actual fun base64Encode(data: ByteArray): String = Jni.base64Encode(data)
    actual fun base64Decode(text: String): ByteArray? = Jni.base64Decode(text)
    actual fun md5Hex(data: ByteArray): String = Jni.md5Hex(data)
    actual fun sha1Hex(data: ByteArray): String = Jni.sha1Hex(data)
    actual fun tickMs(): Long = Jni.tickMs()
    actual fun hrtimeUs(): Long = Jni.hrtimeUs()
    actual fun sleepMs(ms: Int) = Jni.sleepMs(ms)
    actual fun rand(min: Int, max: Int): Int = Jni.rand(min, max)
    actual fun parseSize(text: String): Long = Jni.parseSize(text)
    actual fun parseTime(text: String): Long = Jni.parseTime(text)

    actual fun loopNew(): Long = Jni.loopNew()
    actual fun loopFree(ptr: Long) = Jni.loopFree(ptr)
    actual fun loopRun(ptr: Long): Int = Jni.loopRun(ptr)
    actual fun loopStop(ptr: Long) = Jni.loopStop(ptr)
    actual fun loopStart(ptr: Long): Int = Jni.loopStart(ptr)
    actual fun loopJoin(ptr: Long) = Jni.loopJoin(ptr)
    actual fun loopPost(ptr: Long, taskId: Long): Int = Jni.loopPost(ptr, taskId)
    actual fun loopNowMs(ptr: Long): Long = Jni.loopNowMs(ptr)
    actual fun timerAdd(loop: Long, timeoutMs: Int, repeat: Int, timerId: Long): Long =
        Jni.timerAdd(loop, timeoutMs, repeat, timerId)
    actual fun timerDel(timer: Long) = Jni.timerDel(timer)

    actual fun tcpServerNew(loop: Long, host: String, port: Int, id: Long): Long =
        Jni.tcpServerNew(loop, host, port, id)
    actual fun tcpServerPort(server: Long): Int = Jni.tcpServerPort(server)
    actual fun tcpServerClose(server: Long) = Jni.tcpServerClose(server)
    actual fun tcpClientNew(loop: Long, host: String, port: Int, timeoutMs: Int, id: Long): Long =
        Jni.tcpClientNew(loop, host, port, timeoutMs, id)
    actual fun tcpClientClose(client: Long) = Jni.tcpClientClose(client)
    actual fun tcpWrite(conn: Long, data: ByteArray): Int = Jni.tcpWrite(conn, data)
    actual fun tcpClose(conn: Long) = Jni.tcpClose(conn)
    actual fun connPeerAddr(conn: Long): String = Jni.connPeerAddr(conn)
    actual fun connLocalAddr(conn: Long): String = Jni.connLocalAddr(conn)

    actual fun udpServerNew(loop: Long, host: String, port: Int, id: Long): Long =
        Jni.udpServerNew(loop, host, port, id)
    actual fun udpClientNew(loop: Long, host: String, port: Int, id: Long): Long =
        Jni.udpClientNew(loop, host, port, id)
    actual fun udpPort(conn: Long): Int = Jni.udpPort(conn)
    actual fun udpSend(conn: Long, data: ByteArray): Int = Jni.udpSend(conn, data)
    actual fun udpSendTo(conn: Long, host: String, port: Int, data: ByteArray): Int =
        Jni.udpSendTo(conn, host, port, data)
    actual fun udpPeerAddr(conn: Long): String = Jni.udpPeerAddr(conn)

    actual fun httpSend(
        method: String,
        url: String,
        headersText: String,
        body: ByteArray,
        timeoutSec: Int,
    ): HvHttpResponse {
        val handle = Jni.httpSend(method, url, headersText, body, timeoutSec)
        return try {
            readHttpResponse(handle)
        } finally {
            Jni.httpResponseFree(handle)
        }
    }

    actual fun httpSendAsync(
        id: Long,
        method: String,
        url: String,
        headersText: String,
        body: ByteArray,
        timeoutSec: Int,
    ): Int = Jni.httpSendAsync(id, method, url, headersText, body, timeoutSec)

    actual fun readHttpResponse(handle: Long): HvHttpResponse = HvHttpResponse(
        error = Jni.httpResponseError(handle),
        status = Jni.httpResponseStatus(handle),
        statusMessage = Jni.httpResponseStatusMessage(handle),
        headers = parseHeaders(Jni.httpResponseHeaders(handle)),
        body = Jni.httpResponseBody(handle),
    )

    actual fun httpServerNew(host: String, port: Int): Long = Jni.httpServerNew(host, port)
    actual fun httpServerRoute(server: Long, method: String, path: String, routeId: Long): Int =
        Jni.httpServerRoute(server, method, path, routeId)
    actual fun httpServerStart(server: Long): Int = Jni.httpServerStart(server)
    actual fun httpServerPort(server: Long): Int = Jni.httpServerPort(server)
    actual fun httpServerStop(server: Long) = Jni.httpServerStop(server)
    actual fun httpServerFree(server: Long) = Jni.httpServerFree(server)
    actual fun httpRequestMethod(req: Long): String = Jni.httpRequestMethod(req)
    actual fun httpRequestUrl(req: Long): String = Jni.httpRequestUrl(req)
    actual fun httpRequestPath(req: Long): String = Jni.httpRequestPath(req)
    actual fun httpRequestParam(req: Long, key: String): String = Jni.httpRequestParam(req, key)
    actual fun httpRequestHeader(req: Long, key: String): String = Jni.httpRequestHeader(req, key)
    actual fun httpRequestHeaders(req: Long): String = Jni.httpRequestHeaders(req)
    actual fun httpRequestBody(req: Long): ByteArray = Jni.httpRequestBody(req)
    actual fun httpRespond(req: Long, status: Int, headersText: String, body: ByteArray) =
        Jni.httpRespond(req, status, headersText, body)
}
