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
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * A TCP connection (accepted by [HvTcpServer] or established by [HvTcpClient]).
 *
 * Callbacks [onRead] and [onClose] run on the loop thread. [write] and [close]
 * marshal their work onto the loop thread and are safe to call from any
 * thread; [peerAddress]/[localAddress] may be read from any thread while the
 * connection is open.
 */
class HvTcpConnection internal constructor(
    private val loop: HvLoop,
    initialHandle: Long,
) : AutoCloseable {

    private val closed = AtomicBoolean(false)
    private val closeRequested = AtomicBoolean(false)
    private val handleRef = AtomicLong(initialHandle)
    private val closeErrorRef = AtomicLong(0L)

    /**
     * The raw connection handle, or 0 once the connection is closed. The
     * native object behind it is freed when libhv delivers the close event, so
     * the handle is cleared at that point.
     */
    val handle: Long
        get() = if (closeRequested.load()) 0L else handleRef.load()

    /** Called with each chunk of received bytes; runs on the loop thread. */
    var onRead: ((ByteArray) -> Unit)? = null

    /** Called after bytes are handed to the OS (write completion); loop thread. */
    var onWrite: ((ByteArray) -> Unit)? = null

    /** Called once when the connection closes; runs on the loop thread. */
    var onClose: (() -> Unit)? = null

    /** Like [onClose], but receives `hio_error()` (0 for a clean close). */
    var onCloseWithError: ((Int) -> Unit)? = null

    /** Error reported by the close event, or 0 while open. */
    val error: Int
        get() = closeErrorRef.load().toInt()

    /** Remote address as `ip:port`, or an empty string once closed. */
    val peerAddress: String
        get() = handle.let { if (it == 0L) "" else HvPlatform.connPeerAddr(it) }

    /** Local address as `ip:port`, or an empty string once closed. */
    val localAddress: String
        get() = handle.let { if (it == 0L) "" else HvPlatform.connLocalAddr(it) }

    /** Queues [data] for sending; returns false if the connection is closed. */
    fun write(data: ByteArray): Boolean {
        if (closed.load() || closeRequested.load()) return false
        val h = handleRef.load()
        if (h == 0L) return false
        // Fast path for callbacks (and other loop-thread callers): write
        // directly from the caller's ByteArray without a task event, map
        // registration or copy. Off-thread writes still marshal onto the loop.
        val direct = HvRaw.call(HvOp.CONN_TRY_WRITE_LOOP, h = h, data = data)
        if (direct != -2L) return direct >= 0L
        val payload = data.copyOf()
        return loop.postOrNull {
            // A close() posted after this write runs later on the same loop
            // queue, so queued writes must still be flushed while the handle
            // remains valid.
            val h = handleRef.load()
            if (!closed.load() && h != 0L) HvPlatform.tcpWrite(h, payload)
        }
    }

    /** Queues the UTF-8 encoding of [text] for sending. */
    fun write(text: String): Boolean = write(text.encodeToByteArray())

    internal fun markClosed(error: Int = 0) {
        closed.store(true)
        handleRef.store(0L)
        closeErrorRef.store(error.toLong())
    }

    /** Underlying fd/socket number while open, or -1. */
    val fd: Int
        get() = handle.let { if (it == 0L) -1 else HvRaw.call(HvOp.CONN_INFO, h = it, a = 6).toInt() }

    private fun setOption(option: Int, value: Long): Boolean =
        handle.let { if (it == 0L) false else HvRaw.call(HvOp.CONN_SET_OPTION, h = it, a = option.toLong(), b = value) == 0L }

    /** Connect timeout in ms (`hio_set_connect_timeout`); 0 disables. */
    fun setConnectTimeout(timeoutMs: Int): Boolean = setOption(0, timeoutMs.toLong())

    /** Close timeout in ms (`hio_set_close_timeout`). */
    fun setCloseTimeout(timeoutMs: Int): Boolean = setOption(1, timeoutMs.toLong())

    /** Read timeout in ms (`hio_set_read_timeout`); closes on timeout. */
    fun setReadTimeout(timeoutMs: Int): Boolean = setOption(2, timeoutMs.toLong())

    /** Write timeout in ms (`hio_set_write_timeout`); closes on timeout. */
    fun setWriteTimeout(timeoutMs: Int): Boolean = setOption(3, timeoutMs.toLong())

    /** Keepalive timeout in ms (`hio_set_keepalive_timeout`). */
    fun setKeepaliveTimeout(timeoutMs: Int): Boolean = setOption(4, timeoutMs.toLong())

    fun setMaxWriteBufferSize(bytes: Long): Boolean = setOption(5, bytes)
    fun setMaxReadBufferSize(bytes: Long): Boolean = setOption(6, bytes)

    /** Enables `TCP_NODELAY`. */
    fun setNoDelay(enabled: Boolean = true): Boolean = setOption(7, if (enabled) 1L else 0L)

    /** Enables `SO_KEEPALIVE`. */
    fun setKeepAlive(enabled: Boolean = true): Boolean = setOption(8, if (enabled) 1L else 0L)

    fun setRecvBufferSize(bytes: Int): Boolean = setOption(9, bytes.toLong())
    fun setSendBufferSize(bytes: Int): Boolean = setOption(10, bytes.toLong())

    /** Sends `payload` every `intervalMs` once the write queue is empty. */
    fun setHeartbeat(intervalMs: Int, payload: ByteArray): Boolean =
        handle.let {
            if (it == 0L) false
            else HvRaw.call(HvOp.CONN_SET_HEARTBEAT, h = it, a = intervalMs.toLong(), data = payload) == 0L
        }

    /** Disables the heartbeat installed by [setHeartbeat]. */
    fun clearHeartbeat(): Boolean =
        handle.let { if (it == 0L) false else HvRaw.call(HvOp.CONN_SET_HEARTBEAT, h = it, a = 0L) == 0L }

    /** Number of unwritten bytes still queued (`hio_write_bufsize`). */
    val writeBufferSize: Long
        get() = handle.let { if (it == 0L) 0L else HvRaw.call(HvOp.CONN_INFO, h = it, a = 0) }

    val isConnected: Boolean
        get() = handle.let { it != 0L && HvRaw.call(HvOp.CONN_INFO, h = it, a = 1) != 0L }

    val isClosed: Boolean
        get() = handle.let { it == 0L || HvRaw.call(HvOp.CONN_INFO, h = it, a = 2) != 0L }

    /** Last read/write timestamp in loop milliseconds. */
    val lastReadTimeMs: Long
        get() = handle.let { if (it == 0L) 0L else HvRaw.call(HvOp.CONN_INFO, h = it, a = 3) }

    val lastWriteTimeMs: Long
        get() = handle.let { if (it == 0L) 0L else HvRaw.call(HvOp.CONN_INFO, h = it, a = 4) }

    private fun readOp(mode: Int, arg: Long = 0L): Int =
        handle.let { if (it == 0L) -1 else HvRaw.call(HvOp.CONN_READ, h = it, a = mode.toLong(), b = arg).toInt() }

    fun readStart(): Int = readOp(0)
    fun readStop(): Int = readOp(1)
    fun readOnce(): Int = readOp(2)
    fun readUntilLength(length: Int): Int = readOp(3, length.toLong())
    fun readUntilDelim(delimiter: Int): Int = readOp(4, delimiter.toLong())
    /** Reads only the remaining bytes after a read-until stop. */
    fun readRemain(): Int = readOp(5)

    /**
     * Splits incoming bytes on [delimiter] (up to 8 bytes) and delivers one
     * package per read callback (`hio_set_unpack`).
     */
    fun setUnpackDelimiter(delimiter: ByteArray, maxLength: Int = 2 * 1024 * 1024): Boolean {
        require(delimiter.isNotEmpty() && delimiter.size <= 8) { "delimiter must be 1..8 bytes" }
        return handle.let {
            it != 0L && HvRaw.call(
                HvOp.CONN_UNPACK_DELIMITER, h = it, a = maxLength.toLong(), data = delimiter,
            ) == 0L
        }
    }

    /**
     * Length-field framing (`UNPACK_BY_LENGTH_FIELD`); see libhv's
     * `unpack_setting_t`.
     */
    fun setUnpackLengthField(
        bodyOffset: Int,
        lengthFieldOffset: Int,
        lengthFieldBytes: Int,
        lengthAdjustment: Int = 0,
        coding: HvUnpackCoding = HvUnpackCoding.BIG_ENDIAN,
        maxLength: Int = 2 * 1024 * 1024,
    ): Boolean {
        require(bodyOffset in 0..0xffff) { "bodyOffset out of range: $bodyOffset" }
        require(lengthFieldOffset in 0..0xffff) { "lengthFieldOffset out of range: $lengthFieldOffset" }
        require(lengthFieldBytes in 1..4) { "lengthFieldBytes must be 1..4: $lengthFieldBytes" }
        require(bodyOffset >= lengthFieldOffset + lengthFieldBytes) {
            "bodyOffset must follow the length field"
        }
        require(lengthAdjustment in Short.MIN_VALUE..Short.MAX_VALUE) {
            "lengthAdjustment out of range: $lengthAdjustment"
        }
        require(maxLength > 0) { "maxLength must be positive: $maxLength" }
        val packed = (bodyOffset.toLong() and 0xffff) or
            ((lengthFieldOffset.toLong() and 0xffff) shl 16) or
            ((lengthFieldBytes.toLong() and 0xffff) shl 32) or
            ((lengthAdjustment.toLong() and 0xffff) shl 48)
        return handle.let {
            it != 0L && HvRaw.call(
                HvOp.CONN_UNPACK_LENGTH, h = it, a = packed,
                b = coding.value.toLong(), c = maxLength.toLong(),
            ) == 0L
        }
    }

    /** Disables unpacking (`hio_unset_unpack`). */
    fun clearUnpack(): Boolean =
        handle.let { if (it == 0L) false else HvRaw.call(HvOp.CONN_UNSET_UNPACK, h = it) == 0L }

    /** Enables TLS on this connection (`hio_enable_ssl`), optionally using [ctx]. */
    fun enableSsl(ctx: HvTlsContext? = null): Boolean =
        handle.let { if (it == 0L) false else HvRaw.call(HvOp.CONN_ENABLE_SSL, h = it, a = ctx?.handle ?: 0L) == 0L }

    /** Sets the SNI hostname used for TLS (`hio_set_hostname`). */
    fun setHostname(hostname: String): Boolean =
        handle.let { if (it == 0L) false else HvRaw.call(HvOp.CONN_SET_HOSTNAME, h = it, s1 = hostname) == 0L }

    /**
     * Connects this socket to `host:port` and relays bytes both ways
     * (`hio_setup_tcp_upstream`), e.g. for a TCP proxy server.
     */
    fun setupTcpUpstream(host: String, port: Int, ssl: Boolean = false): Boolean =
        handle.let {
            it != 0L && HvRaw.call(
                HvOp.CONN_SETUP_UPSTREAM, h = it, a = port.toLong(), b = if (ssl) 1L else 0L,
                c = 0L, s1 = host,
            ) != 0L
        }

    /** Relays UDP datagrams to `host:port` (`hio_setup_udp_upstream`). */
    fun setupUdpUpstream(host: String, port: Int): Boolean =
        handle.let {
            it != 0L && HvRaw.call(
                HvOp.CONN_SETUP_UPSTREAM, h = it, a = port.toLong(), c = 1L, s1 = host,
            ) != 0L
        }

    override fun close() {
        if (!closeRequested.compareAndSet(false, true)) return
        loop.postOrNull {
            val h = handleRef.exchange(0L)
            if (h != 0L) HvPlatform.tcpClose(h)
        }
    }
}

/**
 * A TCP listener created by [HvLoop.tcpServer].
 *
 * [port] reflects the bound port (after an ephemeral port 0 was requested).
 * Closing the server closes the listener and every connection it accepted.
 */
class HvTcpServer internal constructor(
    val loop: HvLoop,
    internal val id: Long,
    val host: String,
    private val onAccept: (HvTcpConnection) -> Unit,
) : AutoCloseable {

    internal var handle: Long = 0L
    internal var boundPort: Int = 0

    private val closed = AtomicBoolean(false)
    private val connections = AtomicReference<Map<Long, HvTcpConnection>>(emptyMap())

    /** The bound port (the actual port when 0 was requested). */
    val port: Int
        get() = boundPort

    /** Enables TLS on the listener (`hio_set_ssl_ctx` + `hio_enable_ssl`). */
    fun enableSsl(ctx: HvTlsContext? = null): Boolean =
        handle.let { if (it == 0L) false else HvRaw.call(HvOp.CONN_ENABLE_SSL, h = it, a = ctx?.handle ?: 0L) == 0L }

    internal fun handleEvent(ev: HvEvent) {
        when (ev.kind) {
            HV_EVENT_TCP_ACCEPT -> {
                val conn = HvTcpConnection(loop, ev.code)
                putConnection(ev.code, conn)
                if (closed.load()) conn.close() else onAccept(conn)
            }
            HV_EVENT_TCP_READ -> {
                val conn = connections.load()[ev.code] ?: return
                conn.onRead?.invoke(ev.data ?: ByteArray(0))
            }
            HV_EVENT_TCP_WRITE -> {
                val conn = connections.load()[ev.code] ?: return
                conn.onWrite?.invoke(ev.data ?: ByteArray(0))
            }
            HV_EVENT_TCP_CLOSE -> {
                val conn = removeConnection(ev.code) ?: return
                conn.markClosed(ev.error)
                conn.onCloseWithError?.invoke(ev.error)
                conn.onClose?.invoke()
            }
        }
    }

    private fun putConnection(handle: Long, conn: HvTcpConnection) {
        while (true) {
            val current = connections.load()
            val updated = current + (handle to conn)
            if (connections.compareAndSet(current, updated)) return
        }
    }

    private fun removeConnection(handle: Long): HvTcpConnection? {
        while (true) {
            val current = connections.load()
            val conn = current[handle] ?: return null
            val updated = current - handle
            if (connections.compareAndSet(current, updated)) return conn
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        HvEvents.unregister(id)
        loop.untrack(id)
        val conns = connections.exchange(emptyMap())
        for (conn in conns.values) conn.close()
        if (conns.isNotEmpty()) {
            loop.postOrNull {
                for (conn in conns.values) {
                    conn.markClosed(0)
                    conn.onCloseWithError?.invoke(0)
                    conn.onClose?.invoke()
                }
            }
        }
        val h = handle
        handle = 0L
        if (h != 0L) {
            loop.postOrNull { HvPlatform.tcpServerClose(h) }
        }
    }
}

/**
 * Reconnect policy for [HvTcpClient] (mirrors libhv's `reconn_setting_t`).
 *
 * `delayPolicy`: 0 = fixed `minDelayMs`, 1 = linear, anything else
 * (default 2) = exponential. `maxRetries` < 0 retries forever.
 */
data class HvReconnect(
    val minDelayMs: Int = 1000,
    val maxDelayMs: Int = 60_000,
    val delayPolicy: Int = 2,
    val maxRetries: Int = -1,
)

/** Coding of a length field for [HvTcpConnection.setUnpackLengthField]. */
enum class HvUnpackCoding(val value: Int) {
    VARINT(17),
    LITTLE_ENDIAN(1234),
    BIG_ENDIAN(4321),
}

/**
 * An outgoing TCP connection created by [HvLoop.tcpClient].
 *
 * [onConnect] runs on the loop thread once connected; the [HvTcpConnection]
 * passed to it carries the read/close callbacks. If the connection attempt
 * fails, `onConnectFailed` is called with the libhv error code. With a
 * [reconnect] policy the client re-establishes the connection on failure or
 * close until [close] is called or the retry budget is exhausted.
 */
class HvTcpClient internal constructor(
    val loop: HvLoop,
    internal val id: Long,
    private val host: String,
    private val port: Int,
    private val timeoutMs: Int,
    private val ssl: HvTlsContext?,
    private val sniHost: String?,
    private val reconnect: HvReconnect?,
    private val unix: Boolean,
    private val onConnect: (HvTcpConnection) -> Unit,
    private val onConnectFailed: (Int) -> Unit,
) : AutoCloseable {

    private data class ClientState(
        val handle: Long = 0L,
        val closedHandles: Set<Long> = emptySet(),
    )

    private val state = AtomicReference(ClientState())
    private val closed = AtomicBoolean(false)
    private val connection = AtomicReference<HvTcpConnection?>(null)

    private fun rememberClosed(state: ClientState, handle: Long): ClientState {
        val next = state.closedHandles + handle
        val bounded = if (next.size > 16) next.drop(next.size - 16).toSet() else next
        return state.copy(closedHandles = bounded)
    }

    // Reconnect state is only touched from loop callbacks (or inside a
    // posted task), so plain fields suffice.
    private var reconnectAttempts = 0
    private var reconnectDelay = 0L
    private var reconnectTimer: HvTimer? = null

    /** The raw connection handle once connected, or 0. */
    val ptr: Long
        get() = connection.load()?.handle ?: 0L

    /** Number of consecutive failed reconnect attempts since the last success. */
    val reconnectAttemptCount: Int
        get() = reconnectAttempts

    internal fun start(): Long =
        if (unix) {
            HvRaw.call(
                HvOp.TCP_CLIENT_NEW_UNIX,
                h = loop.ptr,
                a = timeoutMs.toLong(),
                b = id,
                s1 = host,
            )
        } else {
            HvRaw.call(
                HvOp.TCP_CLIENT_NEW_EX,
                h = loop.ptr,
                a = port.toLong(),
                b = timeoutMs.toLong(),
                c = id,
                d = ssl?.handle ?: 0L,
                s1 = host,
                s2 = sniHost ?: "",
            )
        }

    internal fun onCreated(ioHandle: Long) {
        if (ioHandle == 0L) return
        while (true) {
            val current = state.load()
            if (ioHandle in current.closedHandles) {
                if (state.compareAndSet(current, current.copy(closedHandles = current.closedHandles - ioHandle))) {
                    return
                }
                continue
            }
            if (current.handle == ioHandle) return
            if (closed.load() || current.handle != 0L) {
                loop.postOrNull { HvPlatform.tcpClientClose(ioHandle) }
                return
            }
            if (state.compareAndSet(current, current.copy(handle = ioHandle))) return
        }
    }

    private fun finish() {
        closed.store(true)
        state.store(ClientState())
        reconnectTimer?.cancel()
        reconnectTimer = null
        HvEvents.unregister(id)
        loop.untrack(id)
    }

    private fun reconnectNow() {
        if (closed.load()) return
        val h = start()
        if (h == 0L) {
            onConnectFailed(HV_ERR_CONNECT)
            scheduleReconnect()
        } else {
            onCreated(h)
        }
    }

    private fun scheduleReconnect() {
        val policy = reconnect
        if (policy == null || closed.load()) {
            finish()
            return
        }
        if (policy.maxRetries >= 0 && reconnectAttempts >= policy.maxRetries) {
            finish()
            return
        }
        reconnectAttempts++
        val min = policy.minDelayMs.coerceAtLeast(1).toLong()
        val max = policy.maxDelayMs.coerceAtLeast(policy.minDelayMs.coerceAtLeast(1)).toLong()
        reconnectDelay = when (policy.delayPolicy) {
            0 -> min
            1 -> if (reconnectDelay == 0L) min else reconnectDelay + min
            else -> if (reconnectDelay == 0L) min else reconnectDelay * policy.delayPolicy
        }.coerceIn(min, max)
        reconnectTimer = loop.setTimeout(reconnectDelay.toInt()) {
            reconnectTimer = null
            if (!closed.load()) reconnectNow()
        }
    }

    internal fun handleEvent(ev: HvEvent) {
        when (ev.kind) {
            HV_EVENT_TCP_CONNECT -> {
                if (closed.load()) {
                    // close() already scheduled the socket close while the
                    // connection was in flight; TCP_CLOSE cleans up the id.
                    return
                }
                reconnectAttempts = 0
                reconnectDelay = 0L
                while (true) {
                    val current = state.load()
                    val next = if (current.handle == 0L || current.handle == ev.code) {
                        current.copy(handle = ev.code, closedHandles = current.closedHandles - ev.code)
                    } else {
                        current
                    }
                    if (next == current || state.compareAndSet(current, next)) break
                }
                val conn = HvTcpConnection(loop, ev.code)
                connection.store(conn)
                onConnect(conn)
            }
            HV_EVENT_TCP_READ -> {
                connection.load()?.onRead?.invoke(ev.data ?: ByteArray(0))
            }
            HV_EVENT_TCP_WRITE -> {
                connection.load()?.onWrite?.invoke(ev.data ?: ByteArray(0))
            }
            HV_EVENT_TCP_CLOSE -> {
                while (true) {
                    val current = state.load()
                    val next = if (current.handle == ev.code) {
                        rememberClosed(current.copy(handle = 0L), ev.code)
                    } else {
                        rememberClosed(current, ev.code)
                    }
                    if (state.compareAndSet(current, next)) break
                }
                val conn = connection.exchange(null)
                if (conn != null) {
                    conn.markClosed(ev.error)
                    conn.onCloseWithError?.invoke(ev.error)
                    conn.onClose?.invoke()
                }
                if (closed.load()) {
                    HvEvents.unregister(id)
                    loop.untrack(id)
                    return
                }
                if (conn == null) {
                    onConnectFailed(ev.error)
                }
                scheduleReconnect()
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        // Close the socket on the loop thread; the resulting TCP_CLOSE event
        // invokes the connection's onClose callback and unregisters the client
        // id (or just unregisters if the connection was still being set up).
        val h = state.load().handle
        if (h != 0L) {
            loop.postOrNull { HvPlatform.tcpClientClose(h) }
        } else {
            HvEvents.unregister(id)
            loop.untrack(id)
        }
        loop.postOrNull {
            reconnectTimer?.cancel()
            reconnectTimer = null
        }
    }
}
