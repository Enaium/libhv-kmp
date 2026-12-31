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
 * A libhv event loop (`hloop_t`).
 *
 * Every IO object (TCP/UDP sockets) and timer is bound to one loop. The loop
 * can run on the calling thread with [run] or on a background thread with
 * [start]; in either case [close] stops it, joins the background thread (if
 * any), unregisters every callback owned by this loop and frees the native
 * loop.
 *
 * Callbacks (timers, IO events) always run on the loop thread. Thread-safe
 * operations that marshal onto the loop queue are: [post]/[postCustom],
 * [stop], TCP `write`/`close`, UDP `send`/`sendTo`/`close`, and timer/idle/signal
 * `cancel`. Other mutating setters (socket options, TLS, unpack/KCP, heartbeat,
 * `HvTimer.reset`/`setPriority`) must be called before the loop starts or from
 * the loop thread.
 */
class HvLoop(flags: Int = 0) : AutoCloseable {

    companion object {
        /** Run one iteration of the event loop then return (implies stop). */
        const val FLAG_RUN_ONCE = 1

        /** Stop the loop automatically when no active events remain. */
        const val FLAG_QUIT_WHEN_NO_ACTIVE_EVENTS = 4
    }

    private val rawPtr: Long =
        if (flags == 0) HvPlatform.loopNew() else HvRaw.call(HvOp.LOOP_NEW_FLAGS, a = flags.toLong())
    private val closed = AtomicBoolean(false)
    private val ownedIds = AtomicReference<Set<Long>>(emptySet())

    /** Raw address of the underlying `hloop_t`, or 0 after [close]. */
    val ptr: Long
        get() = if (closed.load()) 0L else rawPtr

    init {
        if (rawPtr == 0L) throw HvException(-1, "failed to create event loop")
        HvEvents.install()
    }

    internal val isClosed: Boolean
        get() = closed.load()

    internal fun track(id: Long) {
        while (true) {
            val current = ownedIds.load()
            val updated = current + id
            if (ownedIds.compareAndSet(current, updated)) return
        }
    }

    internal fun untrack(id: Long) {
        while (true) {
            val current = ownedIds.load()
            if (id !in current) return
            val updated = current - id
            if (ownedIds.compareAndSet(current, updated)) return
        }
    }

    /** Runs the loop on the calling thread until [stop] or [close] is called. */
    fun run() {
        check(!closed.load()) { "event loop is closed" }
        val ret = HvPlatform.loopRun(rawPtr)
        if (ret != 0) throw HvException(ret, "event loop run failed: ${Hv.strerror(ret)}")
    }

    /** Starts the loop on a background thread; returns once it is running. */
    fun start() {
        check(!closed.load()) { "event loop is closed" }
        val ret = HvPlatform.loopStart(rawPtr)
        if (ret != 0) throw HvException(ret, "failed to start event loop on a background thread")
    }

    /** Asks the loop to exit; safe to call from any thread. */
    fun stop() {
        if (!closed.load()) HvPlatform.loopStop(rawPtr)
    }

    /** Joins the background thread started by [start]; no-op otherwise. */
    fun join() {
        if (!closed.load()) HvPlatform.loopJoin(rawPtr)
    }

    /** Runs one iteration of the event loop (`hloop_process_events`), waiting up to [timeoutMs]. */
    fun processEvents(timeoutMs: Int = 0): Int =
        HvRaw.call(HvOp.LOOP_PROCESS_EVENTS, h = ptr, a = timeoutMs.coerceAtLeast(0).toLong()).toInt()

    /** The loop's cached time in seconds (`hloop_now`). */
    fun nowSeconds(): Long = HvRaw.call(HvOp.LOOP_NOW_SECONDS, h = ptr)

    /** The loop's cached clock in milliseconds (`hloop_now_ms`). */
    fun nowMs(): Long = HvPlatform.loopNowMs(ptr)

    /** Cached loop time in microseconds (`hloop_now_us`). */
    fun nowUs(): Long = HvRaw.callString(HvOp.LOOP_TIMES, h = ptr).split('\u001f').getOrNull(1)?.toLongOrNull() ?: 0L

    /** Cached high-resolution loop time in microseconds (`hloop_now_hrtime`). */
    fun nowHrtimeUs(): Long = HvRaw.callString(HvOp.LOOP_TIMES, h = ptr).split('\u001f').getOrNull(2)?.toLongOrNull() ?: 0L

    /** Pauses event processing (`hloop_pause`). */
    fun pause(): Int = HvRaw.call(HvOp.LOOP_CONTROL, h = ptr, a = 0).toInt()

    /** Resumes a paused loop (`hloop_resume`). */
    fun resume(): Int = HvRaw.call(HvOp.LOOP_CONTROL, h = ptr, a = 1).toInt()

    /** Wakes up the loop from another thread (`hloop_wakeup`). */
    fun wakeup(): Int = HvRaw.call(HvOp.LOOP_CONTROL, h = ptr, a = 2).toInt()

    /** Refreshes the loop's cached clock (`hloop_update_time`). */
    fun updateTime() {
        HvRaw.call(HvOp.LOOP_CONTROL, h = ptr, a = 3)
    }

    fun status(): HvLoopStatus {
        val value = HvRaw.callString(HvOp.LOOP_INFO, h = ptr).split('\u001f').getOrNull(0)?.toIntOrNull() ?: 0
        return HvLoopStatus.entries.firstOrNull { it.value == value } ?: HvLoopStatus.STOP
    }

    /** Snapshot of `hloop` counters, ids and status. */
    fun info(): HvLoopInfo {
        val p = HvRaw.callString(HvOp.LOOP_INFO, h = ptr).split('\u001f')
        fun intAt(index: Int): Int = p.getOrNull(index)?.toIntOrNull() ?: 0
        fun longAt(index: Int): Long = p.getOrNull(index)?.toLongOrNull() ?: 0L
        return HvLoopInfo(
            status = HvLoopStatus.entries.firstOrNull { it.value == intAt(0) } ?: HvLoopStatus.STOP,
            pid = longAt(1),
            tid = longAt(2),
            count = longAt(3),
            nios = intAt(4),
            ntimers = intAt(5),
            nidles = intAt(6),
            nactives = intAt(7),
        )
    }

    /**
     * Posts a custom event (`hloop_post_event`) with a custom event type,
     * userdata and priority. [block] runs on the loop thread with the userdata.
     */
    fun postCustom(
        eventType: Int = 0,
        userdata: Long = 0L,
        priority: Int = 0,
        block: (Long) -> Unit,
    ) {
        if (closed.load()) throw IllegalStateException("event loop is closed")
        var id = 0L
        id = HvEvents.register { ev ->
            if (ev.kind == HV_EVENT_TASK && ev.id == id) {
                HvEvents.unregister(id)
                untrack(id)
                block(ev.code)
            }
        }
        track(id)
        val ret = HvRaw.call(
            HvOp.LOOP_POST_EX,
            h = rawPtr,
            a = id,
            b = userdata,
            c = eventType.toLong(),
            d = priority.toLong(),
        )
        if (ret != 0L) {
            HvEvents.unregister(id)
            untrack(id)
            throw IllegalStateException("failed to post custom event")
        }
    }

    /**
     * Adds a cron timer (`htimer_add_period`). Fields accept -1 as wildcard;
     * `repeat` = -1 repeats forever.
     */
    fun addCron(
        minute: Int = 0,
        hour: Int = -1,
        day: Int = -1,
        week: Int = -1,
        month: Int = -1,
        repeat: Int = -1,
        block: () -> Unit,
    ): HvTimer {
        if (closed.load()) throw IllegalStateException("event loop is closed")
        fun byte(value: Int): Long = (value and 0xff).toLong()
        val packed = byte(minute) or (byte(hour) shl 8) or (byte(day) shl 16) or
            (byte(week) shl 24) or (byte(month) shl 32)
        val fired = AtomicBoolean(false)
        var id = 0L
        id = HvEvents.register { ev ->
            if (ev.kind == HV_EVENT_TIMER && ev.id == id) {
                if (repeat.toLong() == 1L) {
                    fired.store(true)
                    HvEvents.unregister(id)
                    untrack(id)
                }
                block()
            }
        }
        track(id)
        val timerPtr = HvRaw.call(
            HvOp.TIMER_ADD_PERIOD,
            h = rawPtr,
            a = packed,
            b = repeat.toLong(),
            c = id,
        )
        if (timerPtr == 0L) {
            HvEvents.unregister(id)
            untrack(id)
            throw HvException(-1, "failed to add cron timer")
        }
        return HvTimer(this, id, timerPtr, fired)
    }

    /**
     * Adds an idle callback (`hidle_add`). [repeat] = -1 repeats forever;
     * a value of 1 makes it a one-shot. [priority] uses libhv's
     * `HEVENT_LOWEST_PRIORITY` (-5) .. `HEVENT_HIGHEST_PRIORITY` (5) scale.
     */
    fun addIdle(repeat: Int = -1, priority: Int = 0, block: () -> Unit): HvIdle {
        if (closed.load()) throw IllegalStateException("event loop is closed")
        val fired = AtomicBoolean(false)
        var id = 0L
        id = HvEvents.register { ev ->
            if (ev.kind == HV_EVENT_IDLE && ev.id == id) {
                if (repeat == 1) {
                    fired.store(true)
                    HvEvents.unregister(id)
                    untrack(id)
                }
                block()
            }
        }
        track(id)
        val idlePtr = HvRaw.call(
            HvOp.IDLE_ADD,
            h = rawPtr,
            a = repeat.toLong(),
            b = priority.toLong(),
            c = id,
        )
        if (idlePtr == 0L) {
            HvEvents.unregister(id)
            untrack(id)
            throw HvException(-1, "failed to add idle callback")
        }
        return HvIdle(this, id, idlePtr, fired)
    }

    /** Registers a POSIX signal callback (`hsignal_add`). */
    fun addSignal(signo: Int, block: () -> Unit): HvSignal {
        if (closed.load()) throw IllegalStateException("event loop is closed")
        val id = HvEvents.nextId()
        HvEvents.register(id) { ev ->
            if (ev.kind == HV_EVENT_SIGNAL && ev.id == id) block()
        }
        track(id)
        val sigPtr = HvRaw.call(HvOp.SIGNAL_ADD, h = rawPtr, a = signo.toLong(), b = id)
        if (sigPtr == 0L) {
            HvEvents.unregister(id)
            untrack(id)
            throw HvException(-1, "failed to add signal handler for $signo")
        }
        return HvSignal(this, id, sigPtr)
    }

    /** Serves libhv logs over TCP via `nlog_listen` (see [Hv.setNetworkLogger]). */
    fun openLogServer(port: Int = 10514): HvLogServer {
        if (closed.load()) throw IllegalStateException("event loop is closed")
        val h = HvRaw.call(HvOp.NLOG_LISTEN, h = rawPtr, a = port.toLong())
        if (h == 0L) throw HvException(-1, "failed to start log server on port $port")
        return HvLogServer(this, h)
    }

    /**
     * Wraps an existing file descriptor / socket in a libhv `hio_t`
     * (`hio_get`) with read/write/close callbacks. The descriptor stays owned
     * by the caller.
     */
    fun openFd(fd: Int, id: Long = HvEvents.nextId()): HvFd {
        if (closed.load()) throw IllegalStateException("event loop is closed")
        val h = HvRaw.call(HvOp.FD_OPEN, h = rawPtr, a = fd.toLong(), b = id)
        if (h == 0L) throw HvException(-1, "failed to watch fd $fd")
        return HvFd(this, id, h)
    }

    /** Creates a connected pair of pipe descriptors (`hio_create_pipe`). */
    fun pipe(): HvPipe {
        if (closed.load()) throw IllegalStateException("event loop is closed")
        val readId = HvEvents.nextId()
        val writeId = HvEvents.nextId()
        val readHandle = HvRaw.call(HvOp.PIPE_CREATE, h = rawPtr, a = readId, b = writeId)
        if (readHandle == 0L) throw HvException(-1, "failed to create pipe")
        val writeHandle = HvRaw.call(HvOp.PIPE_WRITE_HANDLE, h = readHandle)
        if (writeHandle == 0L) {
            HvRaw.call(HvOp.IO_CLOSE, h = readHandle)
            throw HvException(-1, "failed to create pipe")
        }
        return HvPipe(HvFd(this, readId, readHandle), HvFd(this, writeId, writeHandle))
    }

    /**
     * Schedules [block] to run on the loop thread as soon as possible.
     * Throws [IllegalStateException] if the loop is closed.
     */
    fun post(block: () -> Unit) {
        if (!postOrNull(block)) throw IllegalStateException("event loop is closed")
    }

    internal fun postOrNull(block: () -> Unit): Boolean {
        if (closed.load()) return false
        var id = 0L
        id = HvEvents.register { ev ->
            if (ev.kind == HV_EVENT_TASK && ev.id == id) {
                HvEvents.unregister(id)
                untrack(id)
                block()
            }
        }
        track(id)
        if (HvPlatform.loopPost(rawPtr, id) != 0) {
            HvEvents.unregister(id)
            untrack(id)
            return false
        }
        return true
    }

    /** Runs [block] once after [delayMs] milliseconds on the loop thread. */
    fun setTimeout(delayMs: Int, block: () -> Unit): HvTimer = addTimer(delayMs, 1, oneShot = true, block = block)

    /** Runs [block] every [intervalMs] milliseconds on the loop thread. */
    fun setInterval(intervalMs: Int, block: () -> Unit): HvTimer = addTimer(intervalMs, -1, oneShot = false, block = block)

    private fun addTimer(timeoutMs: Int, repeat: Int, oneShot: Boolean, block: () -> Unit): HvTimer {
        require(timeoutMs > 0) { "timeout must be greater than 0 ms" }
        if (closed.load()) throw IllegalStateException("event loop is closed")
        val fired = AtomicBoolean(false)
        var id = 0L
        id = HvEvents.register { ev ->
            if (ev.kind == HV_EVENT_TIMER && ev.id == id) {
                if (oneShot) {
                    fired.store(true)
                    HvEvents.unregister(id)
                    untrack(id)
                }
                block()
            }
        }
        track(id)
        val timer = HvPlatform.timerAdd(rawPtr, timeoutMs, repeat, id)
        if (timer == 0L) {
            HvEvents.unregister(id)
            untrack(id)
            throw HvException(-1, "failed to add timer")
        }
        return HvTimer(this, id, timer, fired)
    }

    /**
     * Creates a TCP listener on `host:port` (port 0 binds an ephemeral port,
     * see [HvTcpServer.port]). [onAccept] runs on the loop thread for each
     * accepted connection. Pass [ssl] to serve TLS.
     */
    fun tcpServer(
        host: String,
        port: Int,
        ssl: HvTlsContext? = null,
        onAccept: (HvTcpConnection) -> Unit,
    ): HvTcpServer {
        if (closed.load()) throw IllegalStateException("event loop is closed")
        require(port in 0..65535) { "port out of range: $port" }
        val id = HvEvents.nextId()
        val server = HvTcpServer(this, id, host.ifEmpty { "0.0.0.0" }, onAccept)
        HvEvents.register(id) { ev -> server.handleEvent(ev) }
        track(id)
        val handle = HvRaw.call(
            HvOp.TCP_SERVER_NEW_EX,
            h = rawPtr,
            a = port.toLong(),
            b = id,
            c = ssl?.handle ?: 0L,
            s1 = host.ifEmpty { "0.0.0.0" },
        )
        if (handle == 0L) {
            HvEvents.unregister(id)
            untrack(id)
            throw HvException(-1, "failed to create TCP server on $host:$port")
        }
        server.handle = handle
        server.boundPort = HvPlatform.tcpServerPort(handle)
        return server
    }

    /** Creates a Unix-domain TCP listener at [path] (`ENABLE_UDS`). */
    fun tcpServerUnix(path: String, onAccept: (HvTcpConnection) -> Unit): HvTcpServer {
        if (closed.load()) throw IllegalStateException("event loop is closed")
        val id = HvEvents.nextId()
        val server = HvTcpServer(this, id, path, onAccept)
        HvEvents.register(id) { ev -> server.handleEvent(ev) }
        track(id)
        val handle = HvRaw.call(HvOp.TCP_SERVER_NEW_UNIX, h = rawPtr, a = id, s1 = path)
        if (handle == 0L) {
            HvEvents.unregister(id)
            untrack(id)
            throw HvException(-1, "failed to create Unix TCP server at $path")
        }
        server.handle = handle
        server.boundPort = 0
        return server
    }

    /**
     * Connects to `host:port` asynchronously. [onConnect] runs on the loop
     * thread once connected, [onConnectFailed] with the error code if the
     * connection attempt fails. [ssl] enables TLS (optional [sniHost]);
     * [reconnect] retries with libhv's `reconn_setting_t` policy.
     */
    fun tcpClient(
        host: String,
        port: Int,
        timeoutMs: Int = 10_000,
        onConnect: (HvTcpConnection) -> Unit,
        onConnectFailed: (Int) -> Unit = {},
        ssl: HvTlsContext? = null,
        sniHost: String? = null,
        reconnect: HvReconnect? = null,
    ): HvTcpClient = createTcpClient(
        host = host,
        port = port,
        timeoutMs = timeoutMs,
        unix = false,
        onConnect = onConnect,
        onConnectFailed = onConnectFailed,
        ssl = ssl,
        sniHost = sniHost,
        reconnect = reconnect,
    )

    /** Connects to a Unix-domain TCP socket at [path] (`ENABLE_UDS`). */
    fun tcpClientUnix(
        path: String,
        timeoutMs: Int = 10_000,
        onConnect: (HvTcpConnection) -> Unit,
        onConnectFailed: (Int) -> Unit = {},
        reconnect: HvReconnect? = null,
    ): HvTcpClient = createTcpClient(
        host = path,
        port = 0,
        timeoutMs = timeoutMs,
        unix = true,
        onConnect = onConnect,
        onConnectFailed = onConnectFailed,
        ssl = null,
        sniHost = null,
        reconnect = reconnect,
    )

    private fun createTcpClient(
        host: String,
        port: Int,
        timeoutMs: Int,
        unix: Boolean,
        onConnect: (HvTcpConnection) -> Unit,
        onConnectFailed: (Int) -> Unit,
        ssl: HvTlsContext?,
        sniHost: String?,
        reconnect: HvReconnect?,
    ): HvTcpClient {
        if (closed.load()) throw IllegalStateException("event loop is closed")
        if (!unix) require(port in 1..65535) { "port out of range: $port" }
        val id = HvEvents.nextId()
        val client = HvTcpClient(this, id, host, port, timeoutMs, ssl, sniHost, reconnect, unix, onConnect, onConnectFailed)
        HvEvents.register(id) { ev -> client.handleEvent(ev) }
        track(id)
        val handle = client.start()
        if (handle == 0L) {
            HvEvents.unregister(id)
            untrack(id)
            throw HvException(HV_ERR_CONNECT, "failed to connect to $host:$port")
        }
        client.onCreated(handle)
        return client
    }

    /** Creates a UDP socket bound to `host:port` (server role), optionally KCP-framed. */
    fun udpServer(
        host: String,
        port: Int,
        kcp: HvKcpConfig? = null,
        onMessage: (HvUdpSocket, ByteArray, String) -> Unit,
    ): HvUdpSocket = createUdp(host, port, server = true, kcp = kcp, onMessage = onMessage)

    /** Creates a UDP socket with a fixed peer `host:port` (client role), optionally KCP-framed. */
    fun udpClient(
        host: String,
        port: Int,
        kcp: HvKcpConfig? = null,
        onMessage: (HvUdpSocket, ByteArray, String) -> Unit,
    ): HvUdpSocket = createUdp(host, port, server = false, kcp = kcp, onMessage = onMessage)

    /** Creates a Unix-domain UDP socket bound to [path] (`ENABLE_UDS`). */
    fun udpServerUnix(
        path: String,
        onMessage: (HvUdpSocket, ByteArray, String) -> Unit,
    ): HvUdpSocket = createUdpUnix(path, server = true, onMessage = onMessage)

    /** Creates a Unix-domain UDP socket with peer [path] (`ENABLE_UDS`). */
    fun udpClientUnix(
        path: String,
        onMessage: (HvUdpSocket, ByteArray, String) -> Unit,
    ): HvUdpSocket = createUdpUnix(path, server = false, onMessage = onMessage)

    private fun createUdp(
        host: String,
        port: Int,
        server: Boolean,
        kcp: HvKcpConfig?,
        onMessage: (HvUdpSocket, ByteArray, String) -> Unit,
    ): HvUdpSocket {
        if (closed.load()) throw IllegalStateException("event loop is closed")
        require(port in 0..65535) { "port out of range: $port" }
        val id = HvEvents.nextId()
        val socket = HvUdpSocket(this, id, onMessage)
        HvEvents.register(id) { ev -> socket.handleEvent(ev) }
        track(id)
        val handle = if (server) {
            HvPlatform.udpServerNew(rawPtr, host, port, id)
        } else {
            HvPlatform.udpClientNew(rawPtr, host, port, id)
        }
        if (handle == 0L) {
            HvEvents.unregister(id)
            untrack(id)
            throw HvException(-1, "failed to create UDP socket on $host:$port")
        }
        socket.handle = handle
        if (kcp != null) socket.enableKcp(kcp)
        return socket
    }

    private fun createUdpUnix(
        path: String,
        server: Boolean,
        onMessage: (HvUdpSocket, ByteArray, String) -> Unit,
    ): HvUdpSocket {
        if (closed.load()) throw IllegalStateException("event loop is closed")
        val id = HvEvents.nextId()
        val socket = HvUdpSocket(this, id, onMessage)
        HvEvents.register(id) { ev -> socket.handleEvent(ev) }
        track(id)
        val handle = HvRaw.call(
            if (server) HvOp.UDP_SERVER_NEW_UNIX else HvOp.UDP_CLIENT_NEW_UNIX,
            h = rawPtr,
            a = id,
            s1 = path,
        )
        if (handle == 0L) {
            HvEvents.unregister(id)
            untrack(id)
            throw HvException(-1, "failed to create Unix UDP socket at $path")
        }
        socket.handle = handle
        return socket
    }

    /**
     * Stops and joins the loop, unregisters its callbacks and frees it.
     * Idempotent.
     */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        HvPlatform.loopStop(rawPtr)
        HvPlatform.loopJoin(rawPtr)
        for (id in ownedIds.load()) {
            HvEvents.unregister(id)
        }
        ownedIds.store(emptySet())
        HvPlatform.loopFree(rawPtr)
    }
}

/**
 * Handle to a timer created by [HvLoop.setTimeout] or [HvLoop.setInterval].
 * Cancelling posts the deletion onto the loop thread; safe to call multiple
 * times and after a one-shot timer already fired.
 */
class HvTimer internal constructor(
    private val loop: HvLoop,
    private val id: Long,
    private val ptr: Long,
    private val fired: AtomicBoolean = AtomicBoolean(false),
) : AutoCloseable {

    private val cancelled = AtomicBoolean(false)

    private val inactive: Boolean
        get() = cancelled.load() || fired.load()

    /** Resets a pending timer to fire after [timeoutMs] (0 = next iteration). */
    fun reset(timeoutMs: Int = 0): Boolean =
        if (inactive) false else HvRaw.call(HvOp.TIMER_RESET, h = ptr, a = timeoutMs.toLong()) == 0L

    /** Changes the timer's event priority (`hevent_set_priority`). */
    fun setPriority(priority: Int): Boolean =
        if (inactive) false else HvRaw.call(HvOp.TIMER_SET_PRIORITY, h = ptr, a = priority.toLong()) == 0L

    fun cancel() {
        if (!cancelled.compareAndSet(false, true)) return
        HvEvents.unregister(id)
        loop.untrack(id)
        // A one-shot timer already removed itself from the native registry; a
        // delayed delete could otherwise hit a newly allocated timer that
        // reused the same pointer.
        if (!fired.load()) {
            loop.postOrNull { HvPlatform.timerDel(ptr) }
        }
    }

    override fun close() = cancel()
}

enum class HvLoopStatus(val value: Int) {
    STOP(0),
    RUNNING(1),
    PAUSED(2),
    DESTROY(3),
}

data class HvLoopInfo(
    val status: HvLoopStatus,
    val pid: Long,
    val tid: Long,
    val count: Long,
    val nios: Int,
    val ntimers: Int,
    val nidles: Int,
    val nactives: Int,
)

/** Handle to an idle callback created by [HvLoop.addIdle]. */
class HvIdle internal constructor(
    private val loop: HvLoop,
    private val id: Long,
    private val ptr: Long,
    private val fired: AtomicBoolean = AtomicBoolean(false),
) : AutoCloseable {
    private val cancelled = AtomicBoolean(false)

    fun cancel() {
        if (!cancelled.compareAndSet(false, true)) return
        HvEvents.unregister(id)
        loop.untrack(id)
        if (!fired.load()) {
            loop.postOrNull { HvRaw.call(HvOp.IDLE_DEL, h = ptr) }
        }
    }

    override fun close() = cancel()
}

/** Handle to a signal handler created by [HvLoop.addSignal]. */
class HvSignal internal constructor(
    private val loop: HvLoop,
    private val id: Long,
    private val ptr: Long,
) : AutoCloseable {
    private val cancelled = AtomicBoolean(false)

    fun cancel() {
        if (!cancelled.compareAndSet(false, true)) return
        HvEvents.unregister(id)
        loop.untrack(id)
        loop.postOrNull { HvRaw.call(HvOp.SIGNAL_DEL, h = ptr) }
    }

    override fun close() = cancel()
}

/** Listener for libhv's `network_logger` started by [HvLoop.openLogServer]. */
class HvLogServer internal constructor(
    private val loop: HvLoop,
    initialHandle: Long,
) : AutoCloseable {
    private val handle = AtomicLong(initialHandle)
    private val closed = AtomicBoolean(false)

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val h = handle.exchange(0L)
        if (h != 0L) loop.postOrNull { HvRaw.call(HvOp.IO_CLOSE, h = h) }
    }
}

/** A raw fd / pipe endpoint watched by [HvLoop.openFd] or [HvLoop.pipe]. */
class HvFd internal constructor(
    private val loop: HvLoop,
    internal val id: Long,
    initialHandle: Long,
) : AutoCloseable {
    private val handle = AtomicLong(initialHandle)
    private val closed = AtomicBoolean(false)

    var onRead: ((ByteArray) -> Unit)? = null
    var onWrite: ((ByteArray) -> Unit)? = null
    var onClose: ((Int) -> Unit)? = null

    init {
        loop.track(id)
        HvEvents.register(id) { ev ->
            when (ev.kind) {
                HV_EVENT_IO_READ -> onRead?.invoke(ev.data ?: ByteArray(0))
                HV_EVENT_IO_WRITE -> onWrite?.invoke(ev.data ?: ByteArray(0))
                HV_EVENT_IO_CLOSE -> {
                    handle.store(0L)
                    val wasClosed = closed.exchange(true)
                    HvEvents.unregister(id)
                    loop.untrack(id)
                    if (!wasClosed) onClose?.invoke(ev.error)
                }
            }
        }
    }

    val ptr: Long
        get() = handle.load()

    val fd: Int
        get() = handle.load().let { if (it == 0L) -1 else HvRaw.call(HvOp.CONN_INFO, h = it, a = 6).toInt() }

    val peerAddress: String
        get() = HvRaw.callString(HvOp.FD_ADDR, h = handle.load(), a = 0)

    val localAddress: String
        get() = HvRaw.callString(HvOp.FD_ADDR, h = handle.load(), a = 1)

    fun readStart(): Int = HvRaw.call(HvOp.FD_READ, h = handle.load(), a = 0).toInt()
    fun readStop(): Int = HvRaw.call(HvOp.FD_READ, h = handle.load(), a = 1).toInt()
    fun readOnce(): Int = HvRaw.call(HvOp.FD_READ, h = handle.load(), a = 2).toInt()
    fun readUntilLength(length: Int): Int = HvRaw.call(HvOp.FD_READ, h = handle.load(), a = 3, b = length.toLong()).toInt()
    fun readUntilDelim(delimiter: Int): Int = HvRaw.call(HvOp.FD_READ, h = handle.load(), a = 4, b = delimiter.toLong()).toInt()
    fun readRemain(): Int = HvRaw.call(HvOp.FD_READ, h = handle.load(), a = 5).toInt()

    fun write(data: ByteArray): Int = HvRaw.call(HvOp.FD_WRITE, h = handle.load(), data = data).toInt()

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        HvEvents.unregister(id)
        loop.untrack(id)
        val h = handle.exchange(0L)
        if (h != 0L) loop.postOrNull { HvRaw.call(HvOp.IO_CLOSE, h = h) }
    }
}

/** Two endpoints of a pipe created by [HvLoop.pipe]. */
class HvPipe(val read: HvFd, val write: HvFd) : AutoCloseable {
    override fun close() {
        read.close()
        write.close()
    }
}

internal const val HV_ERR_CONNECT = -1015
