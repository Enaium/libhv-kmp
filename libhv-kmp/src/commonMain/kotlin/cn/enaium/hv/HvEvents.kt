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

// Event kinds shared with hv_kmp_shim.h.
internal const val HV_EVENT_TASK = 1
internal const val HV_EVENT_TIMER = 2
internal const val HV_EVENT_TCP_ACCEPT = 3
internal const val HV_EVENT_TCP_CONNECT = 4
internal const val HV_EVENT_TCP_READ = 5
internal const val HV_EVENT_TCP_CLOSE = 6
internal const val HV_EVENT_UDP_MESSAGE = 7
internal const val HV_EVENT_HTTP_RESPONSE = 8
internal const val HV_EVENT_HTTP_REQUEST = 9
internal const val HV_EVENT_LOG = 10
internal const val HV_EVENT_TCP_WRITE = 11
internal const val HV_EVENT_IO_READ = 12
internal const val HV_EVENT_IO_CLOSE = 13
internal const val HV_EVENT_IO_WRITE = 14
internal const val HV_EVENT_IDLE = 15
internal const val HV_EVENT_SIGNAL = 16
internal const val HV_EVENT_HTTP_WRITER_CLOSE = 17
internal const val HV_EVENT_WS_OPEN = 18
internal const val HV_EVENT_WS_MESSAGE = 19
internal const val HV_EVENT_WS_CLOSE = 20
internal const val HV_EVENT_WS_CLIENT_OPEN = 21
internal const val HV_EVENT_WS_CLIENT_MESSAGE = 22
internal const val HV_EVENT_WS_CLIENT_CLOSE = 23
internal const val HV_EVENT_MQTT = 24
internal const val HV_EVENT_HTTP_STREAM = 25
internal const val HV_EVENT_HTTP_STREAM_DONE = 26
internal const val HV_EVENT_FTP_CHUNK = 27

// NOTE: the constants above must match the enum in hv_kmp_shim.h exactly.

internal class HvEvent(
    val kind: Int,
    val id: Long,
    val data: ByteArray?,
    val code: Long,
    val error: Int,
)

/**
 * Process-wide callback registry.
 *
 * Native callbacks identify their Kotlin handler by a numeric id; this object
 * allocates ids and dispatches events to the matching handler. The handlers
 * map is copy-on-write behind an [AtomicReference] so callbacks running on
 * libhv threads can read it without locks while registration happens on any
 * thread.
 */
@OptIn(ExperimentalAtomicApi::class)
internal object HvEvents {
    private val nextId = AtomicLong(1L)
    private val handlers = AtomicReference<Map<Long, (HvEvent) -> Unit>>(emptyMap())
    private val installed = AtomicBoolean(false)

    /** Installs the platform callback once, lazily on first use. */
    fun install() {
        if (installed.load()) return
        // Publish `installed` only after the platform callback is in place.
        // Concurrent callers may install the same callback twice, which is
        // idempotent, but nobody proceeds with `installed == true` before a
        // callback exists.
        HvPlatform.setEventCallback { kind, id, data, code, error ->
            dispatch(HvEvent(kind, id, data, code, error))
        }
        installed.store(true)
    }

    fun nextId(): Long {
        install()
        return nextId.addAndFetch(1L)
    }

    /** Registers [handler] under a fresh id and returns the id. */
    fun register(handler: (HvEvent) -> Unit): Long {
        install()
        val id = nextId()
        while (true) {
            val current = handlers.load()
            val updated = current + (id to handler)
            if (handlers.compareAndSet(current, updated)) return id
        }
    }

    /** Registers [handler] under an existing id (for ids allocated with [nextId]). */
    fun register(id: Long, handler: (HvEvent) -> Unit) {
        install()
        while (true) {
            val current = handlers.load()
            val updated = current + (id to handler)
            if (handlers.compareAndSet(current, updated)) return
        }
    }

    fun unregister(id: Long) {
        while (true) {
            val current = handlers.load()
            if (id !in current) return
            val updated = current - id
            if (handlers.compareAndSet(current, updated)) return
        }
    }

    private fun dispatch(event: HvEvent) {
        val handler = handlers.load()[event.id] ?: return
        try {
            handler(event)
        } catch (t: Throwable) {
            // Never let a Kotlin exception unwind through native code.
            println("libhv-kmp: uncaught exception in callback: ${t.stackTraceToString()}")
        }
    }
}
