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
 * A UDP socket created by [HvLoop.udpServer] or [HvLoop.udpClient].
 *
 * [onMessage] runs on the loop thread with the datagram payload and the
 * `ip:port` of its sender. [send] replies to the last sender (on a server) or
 * sends to the configured peer (on a client); [sendTo] addresses any peer.
 * Both marshal onto the loop thread and are safe to call from any thread.
 */
class HvUdpSocket internal constructor(
    val loop: HvLoop,
    internal val id: Long,
    private val onMessage: (HvUdpSocket, ByteArray, String) -> Unit,
) : AutoCloseable {

    private val closed = AtomicBoolean(false)
    private val closeRequested = AtomicBoolean(false)
    private val handleRef = AtomicLong(0L)

    internal var handle: Long
        get() = handleRef.load()
        set(value) {
            handleRef.store(value)
        }

    /** The local bound port, or 0 before the native socket exists. */
    val port: Int
        get() = handleRef.load().let { if (it == 0L) 0 else HvPlatform.udpPort(it) }

    /** The peer address of the last datagram, `ip:port` (`hio_peeraddr`). */
    val peerAddress: String
        get() = HvRaw.callString(HvOp.FD_ADDR, h = handleRef.load(), a = 0)

    /** Enables KCP over this UDP socket (`hio_set_kcp`). */
    fun enableKcp(config: HvKcpConfig = HvKcpConfig()): Boolean =
        handleRef.load().let { if (it == 0L) false else HvRaw.call(HvOp.CONN_SET_KCP, h = it, data = config.encode()) == 0L }

    /** Closes only the KCP/RUDP session for the current peer (`hio_close_rudp`). */
    fun closeRudp(): Boolean =
        handleRef.load().let { if (it == 0L) false else HvRaw.call(HvOp.UDP_CLOSE_RUDP, h = it) == 0L }

    /** Relays datagrams to `host:port` (`hio_setup_udp_upstream`). */
    fun setupUpstream(host: String, port: Int): Boolean =
        handleRef.load().let {
            it != 0L && HvRaw.call(HvOp.CONN_SETUP_UPSTREAM, h = it, a = port.toLong(), c = 1L, s1 = host) != 0L
        }

    /** Enables `SO_BROADCAST` so the socket may send to broadcast addresses. */
    fun setBroadcast(enabled: Boolean = true): Boolean =
        handleRef.load().let {
            it != 0L && HvRaw.call(
                HvOp.CONN_SET_OPTION, h = it, a = 11L, b = if (enabled) 1L else 0L,
            ) == 0L
        }

    internal fun handleEvent(ev: HvEvent) {
        if (ev.kind == HV_EVENT_UDP_MESSAGE) {
            handleRef.compareAndSet(0L, ev.code)
            val peer = HvPlatform.udpPeerAddr(ev.code)
            onMessage(this, ev.data ?: ByteArray(0), peer)
        }
    }

    /** Sends [data] to the last received peer (or the configured client peer). */
    fun send(data: ByteArray): Boolean {
        if (closed.load() || closeRequested.load()) return false
        val payload = data.copyOf()
        return loop.postOrNull {
            // queued sends posted before close() still run first on the loop queue
            val h = handleRef.load()
            if (h != 0L) HvPlatform.udpSend(h, payload)
        }
    }

    /** Sends [data] to an explicit `host:port`. */
    fun sendTo(host: String, port: Int, data: ByteArray): Boolean {
        if (closed.load() || closeRequested.load()) return false
        require(port in 0..65535) { "port out of range: $port" }
        val payload = data.copyOf()
        return loop.postOrNull {
            val h = handleRef.load()
            if (h != 0L) HvPlatform.udpSendTo(h, host, port, payload)
        }
    }

    override fun close() {
        if (!closeRequested.compareAndSet(false, true)) return
        HvEvents.unregister(id)
        loop.untrack(id)
        loop.postOrNull {
            closed.store(true)
            val h = handleRef.exchange(0L)
            if (h != 0L) HvRaw.call(HvOp.IO_CLOSE, h = h)
        }
    }
}

/**
 * KCP settings for [HvUdpSocket.enableKcp] (mirrors `kcp_setting_t`).
 *
 * `conv` must match between client and server; defaults match libhv's
 * `kcp_setting_t` (normal mode).
 */
data class HvKcpConfig(
    val conv: Int = 0x11223344,
    val nodelay: Int = 0,
    val interval: Int = 40,
    val fastResend: Int = 0,
    val noCwnd: Int = 0,
    val sndWnd: Int = 0,
    val rcvWnd: Int = 0,
    val mtu: Int = 1400,
    val updateIntervalMs: Int = 10,
) {
    internal fun encode(): ByteArray {
        val values = intArrayOf(conv, nodelay, interval, fastResend, noCwnd, sndWnd, rcvWnd, mtu, updateIntervalMs)
        val out = ByteArray(values.size * 4)
        for ((i, v) in values.withIndex()) {
            out[i * 4] = (v and 0xff).toByte()
            out[i * 4 + 1] = ((v ushr 8) and 0xff).toByte()
            out[i * 4 + 2] = ((v ushr 16) and 0xff).toByte()
            out[i * 4 + 3] = ((v ushr 24) and 0xff).toByte()
        }
        return out
    }
}
