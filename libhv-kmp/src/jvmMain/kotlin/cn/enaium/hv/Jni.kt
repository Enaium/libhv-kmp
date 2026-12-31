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
 * JNI bridge for the JVM target.
 *
 * Every `external fun` maps 1:1 to a `Java_cn_enaium_hv_Jni_<name>` function
 * in `jni/hv_jni_bridge.cpp` (see `jni/hv_jni_bridge.h` for the naming
 * convention). All members are public so their JVM names are not mangled.
 */
internal object Jni {

    init {
        NativeLoader.load()
        initEventBridge()
    }

    /**
     * Kotlin-side event dispatcher installed by [HvPlatform.setEventCallback].
     * The native bridge invokes [onEvent] from libhv threads.
     */
    @Volatile
    var dispatch: ((kind: Int, id: Long, data: ByteArray?, code: Long, error: Int) -> Unit)? = null

    @JvmStatic
    fun onEvent(kind: Int, id: Long, data: ByteArray?, code: Long, error: Int) {
        try {
            dispatch?.invoke(kind, id, data, code, error)
        } catch (t: Throwable) {
            // An exception must never cross back into native code: JNI would
            // leave a pending exception and C++ cannot propagate it.
            t.printStackTrace()
        }
    }

    external fun initEventBridge()

    // Info and utilities
    external fun version(): String
    external fun versionCode(): Int
    external fun strerror(code: Int): String
    external fun setLogLevel(level: Int)
    external fun setLogFile(path: String?): Int
    external fun base64Encode(data: ByteArray): String
    external fun base64Decode(text: String): ByteArray?
    external fun md5Hex(data: ByteArray): String
    external fun sha1Hex(data: ByteArray): String
    external fun tickMs(): Long
    external fun hrtimeUs(): Long
    external fun sleepMs(ms: Int)
    external fun rand(min: Int, max: Int): Int
    external fun parseSize(text: String): Long
    external fun parseTime(text: String): Long

    // Event loop and timers
    external fun loopNew(): Long
    external fun loopFree(ptr: Long)
    external fun loopRun(ptr: Long): Int
    external fun loopStop(ptr: Long)
    external fun loopStart(ptr: Long): Int
    external fun loopJoin(ptr: Long)
    external fun loopPost(ptr: Long, taskId: Long): Int
    external fun loopNowMs(ptr: Long): Long
    external fun timerAdd(loop: Long, timeoutMs: Int, repeat: Int, timerId: Long): Long
    external fun timerDel(timer: Long)

    // TCP
    external fun tcpServerNew(loop: Long, host: String, port: Int, id: Long): Long
    external fun tcpServerPort(server: Long): Int
    external fun tcpServerClose(server: Long)
    external fun tcpClientNew(loop: Long, host: String, port: Int, timeoutMs: Int, id: Long): Long
    external fun tcpClientClose(client: Long)
    external fun tcpWrite(conn: Long, data: ByteArray): Int
    external fun tcpClose(conn: Long)
    external fun connPeerAddr(conn: Long): String
    external fun connLocalAddr(conn: Long): String

    // UDP
    external fun udpServerNew(loop: Long, host: String, port: Int, id: Long): Long
    external fun udpClientNew(loop: Long, host: String, port: Int, id: Long): Long
    external fun udpPort(conn: Long): Int
    external fun udpSend(conn: Long, data: ByteArray): Int
    external fun udpSendTo(conn: Long, host: String, port: Int, data: ByteArray): Int
    external fun udpPeerAddr(conn: Long): String

    // HTTP client
    external fun httpSend(method: String, url: String, headersText: String, body: ByteArray, timeoutSec: Int): Long
    external fun httpSendAsync(
        id: Long,
        method: String,
        url: String,
        headersText: String,
        body: ByteArray,
        timeoutSec: Int,
    ): Int
    external fun httpResponseError(handle: Long): Int
    external fun httpResponseStatus(handle: Long): Int
    external fun httpResponseStatusMessage(handle: Long): String
    external fun httpResponseHeaders(handle: Long): String
    external fun httpResponseBody(handle: Long): ByteArray
    external fun httpResponseFree(handle: Long)

    // HTTP server
    external fun httpServerNew(host: String, port: Int): Long
    external fun httpServerRoute(server: Long, method: String, path: String, routeId: Long): Int
    external fun httpServerStart(server: Long): Int
    external fun httpServerPort(server: Long): Int
    external fun httpServerStop(server: Long)
    external fun httpServerFree(server: Long)
    external fun httpRequestMethod(req: Long): String
    external fun httpRequestUrl(req: Long): String
    external fun httpRequestPath(req: Long): String
    external fun httpRequestParam(req: Long, key: String): String
    external fun httpRequestHeader(req: Long, key: String): String
    external fun httpRequestHeaders(req: Long): String
    external fun httpRequestBody(req: Long): ByteArray
    external fun httpRespond(req: Long, status: Int, headersText: String, body: ByteArray)

    // Generic extended-operation bridge (see HvOp / HvRaw)
    external fun rawCall(
        op: Int,
        h: Long,
        a: Long,
        b: Long,
        c: Long,
        d: Long,
        s1: String?,
        s2: String?,
        data: ByteArray?,
    ): Long

    external fun rawCallString(
        op: Int,
        h: Long,
        a: Long,
        b: Long,
        c: Long,
        d: Long,
        s1: String?,
        s2: String?,
        data: ByteArray?,
    ): String

    external fun rawCallBytes(
        op: Int,
        h: Long,
        a: Long,
        b: Long,
        c: Long,
        d: Long,
        s1: String?,
        s2: String?,
        data: ByteArray?,
    ): ByteArray?
}
