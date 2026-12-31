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

/**
 * WebSocket client (`hv::WebSocketClient`).
 *
 * Set [onOpen]/[onMessage]/[onClose], call [open], then [sendText] /
 * [sendBinary] / [sendPing]. The client owns its own libhv event loop thread;
 * [close] stops and frees it. Supports `ws://` and `wss://` (with a TLS
 * backend) plus optional exponential reconnect via [setReconnect].
 */
class HvWebSocketClient : AutoCloseable {
    private val eventId = HvEvents.nextId()
    private val handle = AtomicLong(HvRaw.call(HvOp.WS_CLIENT_NEW, a = eventId))
    private val closed = AtomicBoolean(false)

    var onOpen: (() -> Unit)? = null
    var onMessage: ((ByteArray, Int) -> Unit)? = null
    var onClose: (() -> Unit)? = null

    /** TLS context for `wss://`; when set, the client verifies using this context's CA/options. */
    var sslContext: HvTlsContext? = null

    /** TCP connect timeout in milliseconds (0 = libhv default). */
    var connectTimeoutMs: Int = 0

    init {
        if (handle.load() == 0L) throw HvException(-1, "failed to create WebSocket client")
        HvEvents.register(eventId) { ev ->
            when (ev.kind) {
                HV_EVENT_WS_CLIENT_OPEN -> onOpen?.invoke()
                HV_EVENT_WS_CLIENT_MESSAGE -> onMessage?.invoke(ev.data ?: ByteArray(0), ev.error)
                HV_EVENT_WS_CLIENT_CLOSE -> onClose?.invoke()
            }
        }
    }

    /** Opens [url] (`ws://host:port/path` or `wss://...`) with extra handshake headers. */
    fun open(
        url: String,
        headers: Map<String, String> = emptyMap(),
        pingIntervalMs: Int = 3000,
    ): Int {
        val h = handle.load()
        if (h == 0L) return -1
        if (connectTimeoutMs > 0) {
            HvRaw.call(HvOp.WS_CLIENT_SET_CONNECT_TIMEOUT, h = h, a = connectTimeoutMs.toLong())
        }
        if (url.startsWith("wss", ignoreCase = true)) {
            sslContext?.let { ctx ->
                require(ctx.isOpen) { "TLS context is closed" }
                val options = listOf(
                    ctx.certFile ?: "",
                    ctx.keyFile ?: "",
                    ctx.caFile ?: "",
                    ctx.caPath ?: "",
                    if (ctx.verifyPeer) "1" else "0",
                ).joinToString("\n")
                HvRaw.call(HvOp.WS_CLIENT_SET_SSL, h = h, s1 = options)
            }
        }
        return HvRaw.call(
            HvOp.WS_CLIENT_OPEN,
            h = h,
            a = pingIntervalMs.toLong(),
            s1 = url,
            s2 = encodeHeaders(headers),
        ).toInt()
    }

    fun setReconnect(reconnect: HvReconnect) {
        HvRaw.call(
            HvOp.WS_CLIENT_SET_RECONNECT,
            h = handle.load(),
            a = reconnect.minDelayMs.toLong(),
            b = reconnect.maxDelayMs.toLong(),
            c = reconnect.delayPolicy.toLong(),
            d = reconnect.maxRetries.toLong(),
        )
    }

    /** Closes the WebSocket connection, keeping the client reusable for another [open]. */
    fun disconnect(): Int = HvRaw.call(HvOp.WS_CLIENT_CLOSE, h = handle.load()).toInt()

    fun send(data: ByteArray, opcode: Int = OPCODE_TEXT): Int =
        HvRaw.call(HvOp.WS_CLIENT_SEND, h = handle.load(), a = opcode.toLong(), data = data).toInt()

    fun sendText(text: String): Int = send(text.encodeToByteArray(), OPCODE_TEXT)
    fun sendBinary(data: ByteArray): Int = send(data, OPCODE_BINARY)
    fun sendPing(): Int = HvRaw.call(HvOp.WS_CLIENT_SEND_PING, h = handle.load()).toInt()

    val isConnected: Boolean
        get() = HvRaw.call(HvOp.WS_CLIENT_IS_CONNECTED, h = handle.load()) != 0L

    /** Stops the client's loop thread, unregisters callbacks and frees it. */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        HvEvents.unregister(eventId)
        val h = handle.exchange(0L)
        if (h != 0L) HvRaw.call(HvOp.WS_CLIENT_FREE, h = h)
    }

    companion object {
        const val OPCODE_CONTINUE = 0
        const val OPCODE_TEXT = 1
        const val OPCODE_BINARY = 2
        const val OPCODE_CLOSE = 8
        const val OPCODE_PING = 9
        const val OPCODE_PONG = 10
    }
}
