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

@file:OptIn(ExperimentalForeignApi::class, ExperimentalAtomicApi::class)

package cn.enaium.hv

import kotlinx.cinterop.COpaque
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.cstr
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toCPointer
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import libhv.*

private fun COpaquePointer?.toHandle(): Long = this?.rawValue?.toLong() ?: 0L

private fun Long.toOpaque(): COpaquePointer? = if (this == 0L) null else toCPointer<COpaque>()

private fun CPointer<ByteVar>?.str(): String = this?.toKString() ?: ""

private fun COpaquePointer?.bytes(len: Int): ByteArray =
    if (this == null || len <= 0) ByteArray(0) else this.reinterpret<ByteVar>().readBytes(len)

private val nativeDispatch =
    AtomicReference<((kind: Int, id: Long, data: ByteArray?, code: Long, error: Int) -> Unit)?>(null)

internal actual object HvPlatform {

    actual fun setEventCallback(callback: (kind: Int, id: Long, data: ByteArray?, code: Long, error: Int) -> Unit) {
        nativeDispatch.store(callback)
        hv_kmp_set_event_callback(staticCFunction {
                kind: Int, id: Long, data: COpaquePointer?, len: Int, code: Long, error: Int ->
            val bytes = if (data != null && len > 0) data.reinterpret<ByteVar>().readBytes(len) else null
            val dispatcher = nativeDispatch.load()
            if (dispatcher != null) dispatcher(kind, id, bytes, code, error)
        })
    }

    actual fun version(): String = hv_kmp_version().str()
    actual fun versionCode(): Int = hv_kmp_version_code()
    actual fun strerror(code: Int): String = hv_kmp_strerror(code).str()
    actual fun setLogLevel(level: Int) = hv_kmp_set_log_level(level)

    actual fun setLogFile(path: String?): Int = memScoped {
        hv_kmp_set_log_file(path?.cstr?.ptr)
    }

    actual fun base64Encode(data: ByteArray): String = memScoped {
        val cap = ((data.size + 2) / 3) * 4 + 4
        val out = allocArray<ByteVar>(cap)
        val n = if (data.isEmpty()) {
            hv_kmp_base64_encode(null, 0, out, cap)
        } else {
            data.usePinned { hv_kmp_base64_encode(it.addressOf(0), data.size, out, cap) }
        }
        if (n <= 0) "" else out.readBytes(n).decodeToString()
    }

    actual fun base64Decode(text: String): ByteArray? = memScoped {
        if (text.isEmpty()) return@memScoped ByteArray(0)
        val cap = text.length + 3
        val out = allocArray<ByteVar>(cap)
        val n = hv_kmp_base64_decode(text.cstr.ptr, text.length, out, cap)
        if (n < 0) null else out.readBytes(n)
    }

    actual fun md5Hex(data: ByteArray): String = memScoped {
        val out = allocArray<ByteVar>(33)
        if (data.isEmpty()) {
            hv_kmp_md5_hex(null, 0, out)
        } else {
            data.usePinned { hv_kmp_md5_hex(it.addressOf(0), data.size, out) }
        }
        out.toKString()
    }

    actual fun sha1Hex(data: ByteArray): String = memScoped {
        val out = allocArray<ByteVar>(41)
        if (data.isEmpty()) {
            hv_kmp_sha1_hex(null, 0, out)
        } else {
            data.usePinned { hv_kmp_sha1_hex(it.addressOf(0), data.size, out) }
        }
        out.toKString()
    }

    actual fun tickMs(): Long = hv_kmp_tick_ms().toLong()
    actual fun hrtimeUs(): Long = hv_kmp_hrtime_us().toLong()
    actual fun sleepMs(ms: Int) = hv_kmp_sleep_ms(ms)
    actual fun rand(min: Int, max: Int): Int = hv_kmp_rand(min, max)

    actual fun parseSize(text: String): Long = memScoped {
        hv_kmp_parse_size(text.cstr.ptr).toLong()
    }

    actual fun parseTime(text: String): Long = memScoped {
        hv_kmp_parse_time(text.cstr.ptr)
    }

    // ==================== Event loop ====================

    actual fun loopNew(): Long = hv_kmp_loop_new().toHandle()
    actual fun loopFree(ptr: Long) = hv_kmp_loop_free(ptr.toOpaque())
    actual fun loopRun(ptr: Long): Int = hv_kmp_loop_run(ptr.toOpaque())
    actual fun loopStop(ptr: Long) = hv_kmp_loop_stop(ptr.toOpaque())
    actual fun loopStart(ptr: Long): Int = hv_kmp_loop_start(ptr.toOpaque())
    actual fun loopJoin(ptr: Long) = hv_kmp_loop_join(ptr.toOpaque())
    actual fun loopPost(ptr: Long, taskId: Long): Int = hv_kmp_loop_post(ptr.toOpaque(), taskId)
    actual fun loopNowMs(ptr: Long): Long = hv_kmp_loop_now_ms(ptr.toOpaque()).toLong()

    actual fun timerAdd(loop: Long, timeoutMs: Int, repeat: Int, timerId: Long): Long =
        hv_kmp_timer_add(loop.toOpaque(), timeoutMs.toUInt(), repeat.toUInt(), timerId).toHandle()

    actual fun timerDel(timer: Long) = hv_kmp_timer_del(timer.toOpaque())

    // ==================== TCP ====================

    actual fun tcpServerNew(loop: Long, host: String, port: Int, id: Long): Long = memScoped {
        hv_kmp_tcp_server_new(loop.toOpaque(), host.cstr.ptr, port, id).toHandle()
    }

    actual fun tcpServerPort(server: Long): Int = hv_kmp_tcp_server_port(server.toOpaque())
    actual fun tcpServerClose(server: Long) = hv_kmp_tcp_server_close(server.toOpaque())

    actual fun tcpClientNew(loop: Long, host: String, port: Int, timeoutMs: Int, id: Long): Long = memScoped {
        hv_kmp_tcp_client_new(loop.toOpaque(), host.cstr.ptr, port, timeoutMs, id).toHandle()
    }

    actual fun tcpClientClose(client: Long) = hv_kmp_tcp_client_close(client.toOpaque())

    actual fun tcpWrite(conn: Long, data: ByteArray): Int {
        val handle = conn.toOpaque()
        if (data.isEmpty()) return hv_kmp_tcp_write(handle, null, 0)
        return data.usePinned { hv_kmp_tcp_write(handle, it.addressOf(0), data.size) }
    }

    actual fun tcpClose(conn: Long) = hv_kmp_tcp_close(conn.toOpaque())
    actual fun connPeerAddr(conn: Long): String = hv_kmp_conn_peeraddr(conn.toOpaque()).str()
    actual fun connLocalAddr(conn: Long): String = hv_kmp_conn_localaddr(conn.toOpaque()).str()

    // ==================== UDP ====================

    actual fun udpServerNew(loop: Long, host: String, port: Int, id: Long): Long = memScoped {
        hv_kmp_udp_server_new(loop.toOpaque(), host.cstr.ptr, port, id).toHandle()
    }

    actual fun udpClientNew(loop: Long, host: String, port: Int, id: Long): Long = memScoped {
        hv_kmp_udp_client_new(loop.toOpaque(), host.cstr.ptr, port, id).toHandle()
    }

    actual fun udpPort(conn: Long): Int = hv_kmp_udp_port(conn.toOpaque())
    actual fun udpSend(conn: Long, data: ByteArray): Int {
        val handle = conn.toOpaque()
        if (data.isEmpty()) return hv_kmp_udp_send(handle, null, 0)
        return data.usePinned { hv_kmp_udp_send(handle, it.addressOf(0), data.size) }
    }

    actual fun udpSendTo(conn: Long, host: String, port: Int, data: ByteArray): Int {
        val handle = conn.toOpaque()
        return memScoped {
            val hostPtr = host.cstr.ptr
            if (data.isEmpty()) {
                hv_kmp_udp_sendto(handle, hostPtr, port, null, 0)
            } else {
                data.usePinned { hv_kmp_udp_sendto(handle, hostPtr, port, it.addressOf(0), data.size) }
            }
        }
    }

    actual fun udpPeerAddr(conn: Long): String = hv_kmp_udp_peeraddr(conn.toOpaque()).str()

    // ==================== HTTP client ====================

    actual fun httpSend(
        method: String,
        url: String,
        headersText: String,
        body: ByteArray,
        timeoutSec: Int,
    ): HvHttpResponse {
        val handle = if (body.isEmpty()) {
            memScoped {
                hv_kmp_http_send(
                    method.cstr.ptr, url.cstr.ptr, headersText.cstr.ptr,
                    null, 0, timeoutSec,
                ).toHandle()
            }
        } else {
            memScoped {
                body.usePinned {
                    hv_kmp_http_send(
                        method.cstr.ptr, url.cstr.ptr, headersText.cstr.ptr,
                        it.addressOf(0), body.size, timeoutSec,
                    ).toHandle()
                }
            }
        }
        return try {
            readHttpResponse(handle)
        } finally {
            hv_kmp_http_response_free(handle.toOpaque())
        }
    }

    actual fun httpSendAsync(
        id: Long,
        method: String,
        url: String,
        headersText: String,
        body: ByteArray,
        timeoutSec: Int,
    ): Int {
        return if (body.isEmpty()) {
            memScoped {
                hv_kmp_http_send_async(
                    id, method.cstr.ptr, url.cstr.ptr, headersText.cstr.ptr,
                    null, 0, timeoutSec,
                )
            }
        } else {
            memScoped {
                body.usePinned {
                    hv_kmp_http_send_async(
                        id, method.cstr.ptr, url.cstr.ptr, headersText.cstr.ptr,
                        it.addressOf(0), body.size, timeoutSec,
                    )
                }
            }
        }
    }

    actual fun readHttpResponse(handle: Long): HvHttpResponse {
        val resp = handle.toOpaque()
        val error = hv_kmp_http_response_error(resp)
        val status = hv_kmp_http_response_status(resp)
        val statusMessage = hv_kmp_http_response_status_message(resp).str()
        val headers = parseHeaders(hv_kmp_http_response_headers(resp).str())
        val bodyPtr = hv_kmp_http_response_body(resp)
        val bodyLen = hv_kmp_http_response_body_len(resp)
        val body = bodyPtr.bytes(bodyLen)
        return HvHttpResponse(error, status, statusMessage, headers, body)
    }

    // ==================== HTTP server ====================

    actual fun httpServerNew(host: String, port: Int): Long = memScoped {
        hv_kmp_http_server_new(host.cstr.ptr, port).toHandle()
    }

    actual fun httpServerRoute(server: Long, method: String, path: String, routeId: Long): Int = memScoped {
        hv_kmp_http_server_route(server.toOpaque(), method.cstr.ptr, path.cstr.ptr, routeId)
    }

    actual fun httpServerStart(server: Long): Int = hv_kmp_http_server_start(server.toOpaque())
    actual fun httpServerPort(server: Long): Int = hv_kmp_http_server_port(server.toOpaque())
    actual fun httpServerStop(server: Long) = hv_kmp_http_server_stop(server.toOpaque())
    actual fun httpServerFree(server: Long) = hv_kmp_http_server_free(server.toOpaque())

    actual fun httpRequestMethod(req: Long): String = hv_kmp_http_req_method(req.toOpaque()).str()
    actual fun httpRequestUrl(req: Long): String = hv_kmp_http_req_url(req.toOpaque()).str()
    actual fun httpRequestPath(req: Long): String = hv_kmp_http_req_path(req.toOpaque()).str()

    actual fun httpRequestParam(req: Long, key: String): String = memScoped {
        hv_kmp_http_req_param(req.toOpaque(), key.cstr.ptr).str()
    }

    actual fun httpRequestHeader(req: Long, key: String): String = memScoped {
        hv_kmp_http_req_header(req.toOpaque(), key.cstr.ptr).str()
    }

    actual fun httpRequestHeaders(req: Long): String = hv_kmp_http_req_headers(req.toOpaque()).str()

    actual fun httpRequestBody(req: Long): ByteArray {
        val ptr = hv_kmp_http_req_body(req.toOpaque())
        val len = hv_kmp_http_req_body_len(req.toOpaque())
        return ptr.bytes(len)
    }

    actual fun httpRespond(req: Long, status: Int, headersText: String, body: ByteArray) {
        val handle = req.toOpaque()
        memScoped {
            val headers = headersText.cstr.ptr
            if (body.isEmpty()) {
                hv_kmp_http_respond(handle, status, headers, null, 0)
            } else {
                body.usePinned { hv_kmp_http_respond(handle, status, headers, it.addressOf(0), body.size) }
            }
        }
    }
}
