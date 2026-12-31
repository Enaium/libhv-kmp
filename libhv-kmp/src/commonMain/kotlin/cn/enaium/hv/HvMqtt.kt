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

/** MQTT packet types delivered to [HvMqttClient.onEvent] (`mqtt_type_e`). */
object HvMqttType {
    const val CONNECT = 1
    const val CONNACK = 2
    const val PUBLISH = 3
    const val PUBACK = 4
    const val PUBREC = 5
    const val PUBREL = 6
    const val PUBCOMP = 7
    const val SUBSCRIBE = 8
    const val SUBACK = 9
    const val UNSUBSCRIBE = 10
    const val UNSUBACK = 11
    const val PINGREQ = 12
    const val PINGRESP = 13
    const val DISCONNECT = 14
}

/**
 * MQTT 3.1.1 client (`mqtt_client_t`).
 *
 * Pass an already-running [HvLoop] to run on it, or leave [loop] null and call
 * the blocking [run] on a dedicated thread. [onConnect] fires on `CONNACK`,
 * [onMessage] on `PUBLISH`, [onDisconnect] on `DISCONNECT`, and [onEvent]
 * receives every packet type. Supports auth, will, reconnect, TLS and
 * publish/subscribe/unsubscribe. [close] stops an internally owned loop and
 * waits for [run] to return; with an external loop, close the client before
 * stopping that loop.
 */
class HvMqttClient(
    loop: HvLoop? = null,
    clientId: String = "",
) : AutoCloseable {
    private val eventId = HvEvents.nextId()
    private val handle = AtomicLong(
        HvRaw.call(HvOp.MQTT_NEW, h = loop?.ptr ?: 0L, a = eventId, s1 = clientId),
    )
    private val closed = AtomicBoolean(false)

    var onConnect: (() -> Unit)? = null
    var onDisconnect: (() -> Unit)? = null
    var onMessage: ((String, ByteArray) -> Unit)? = null
    /** Raw convenience: packet type, topic (PUBLISH only), payload (PUBLISH only). */
    var onEvent: ((Int, String?, ByteArray?) -> Unit)? = null

    init {
        if (handle.load() == 0L) throw HvException(-1, "failed to create MQTT client")
        HvEvents.register(eventId) { ev ->
            if (ev.kind != HV_EVENT_MQTT) return@register
            val type = ev.error
            if (type == HvMqttType.PUBLISH) {
                val data = ev.data ?: ByteArray(0)
                val topicLen = if (data.size >= 4) {
                    ((data[0].toInt() and 0xff) shl 24) or
                        ((data[1].toInt() and 0xff) shl 16) or
                        ((data[2].toInt() and 0xff) shl 8) or
                        (data[3].toInt() and 0xff)
                } else 0
                val len = topicLen.coerceIn(0, (data.size - 4).coerceAtLeast(0))
                val topic = data.copyOfRange(4, 4 + len).decodeToString()
                val payload = data.copyOfRange(4 + len, data.size)
                onEvent?.invoke(type, topic, payload)
                onMessage?.invoke(topic, payload)
            } else {
                onEvent?.invoke(type, null, null)
                when (type) {
                    HvMqttType.CONNACK -> onConnect?.invoke()
                    HvMqttType.DISCONNECT -> onDisconnect?.invoke()
                }
            }
        }
    }

    fun setId(id: String) {
        HvRaw.call(HvOp.MQTT_SET_ID, h = handle.load(), s1 = id)
    }

    fun setAuth(username: String, password: String) {
        HvRaw.call(HvOp.MQTT_SET_AUTH, h = handle.load(), s1 = username, s2 = password)
    }

    fun setWill(topic: String, payload: ByteArray = ByteArray(0), qos: Int = 0, retain: Boolean = false) {
        HvRaw.call(
            HvOp.MQTT_SET_WILL, h = handle.load(), s1 = topic,
            a = qos.toLong(), b = if (retain) 1L else 0L, data = payload,
        )
    }

    fun setReconnect(reconnect: HvReconnect) {
        HvRaw.call(
            HvOp.MQTT_SET_RECONNECT, h = handle.load(),
            a = reconnect.minDelayMs.toLong(), b = reconnect.maxDelayMs.toLong(),
            c = reconnect.delayPolicy.toLong(), d = reconnect.maxRetries.toLong(),
        )
    }

    fun setConnectTimeout(ms: Int) {
        HvRaw.call(HvOp.MQTT_SET_CONNECT_TIMEOUT, h = handle.load(), a = ms.toLong())
    }

    fun setSslContext(ctx: HvTlsContext?) {
        HvRaw.call(HvOp.MQTT_SET_SSL_CTX, h = handle.load(), a = ctx?.handle ?: 0L)
    }

    fun setKeepAlive(seconds: Int) {
        HvRaw.call(HvOp.MQTT_SET_KEEPALIVE, h = handle.load(), a = seconds.toLong())
    }

    /** Selects MQTT 3.1 (`3`) or 3.1.1 (`4`) before [connect] (default `4`). */
    fun setProtocolVersion(version: Int) {
        require(version == 3 || version == 4) { "MQTT protocol version must be 3 or 4: $version" }
        HvRaw.call(HvOp.MQTT_SET_PROTOCOL_VERSION, h = handle.load(), a = version.toLong())
    }

    /** Controls the CONNECT clean-session flag (default enabled). */
    fun setCleanSession(enabled: Boolean = true) {
        HvRaw.call(HvOp.MQTT_SET_CLEAN_SESSION, h = handle.load(), a = if (enabled) 1L else 0L)
    }

    fun connect(host: String, port: Int = 1883, ssl: Boolean = false): Int =
        HvRaw.call(HvOp.MQTT_CONNECT, h = handle.load(), a = port.toLong(), b = if (ssl) 1L else 0L, s1 = host).toInt()

    fun disconnect(): Int = HvRaw.call(HvOp.MQTT_DISCONNECT, h = handle.load()).toInt()

    /** Reconnects to the last configured host/port (`mqtt_client_reconnect`). */
    fun reconnect(): Int = HvRaw.call(HvOp.MQTT_RECONNECT, h = handle.load()).toInt()

    val isConnected: Boolean
        get() = HvRaw.call(HvOp.MQTT_IS_CONNECTED, h = handle.load()) != 0L

    fun publish(topic: String, payload: ByteArray = ByteArray(0), qos: Int = 0, retain: Boolean = false): Int =
        HvRaw.call(
            HvOp.MQTT_PUBLISH, h = handle.load(), s1 = topic,
            a = qos.toLong(), b = if (retain) 1L else 0L, data = payload,
        ).toInt()

    fun publishText(topic: String, text: String, qos: Int = 0, retain: Boolean = false): Int =
        publish(topic, text.encodeToByteArray(), qos, retain)

    fun subscribe(topic: String, qos: Int = 0): Int =
        HvRaw.call(HvOp.MQTT_SUBSCRIBE, h = handle.load(), a = qos.toLong(), s1 = topic).toInt()

    fun unsubscribe(topic: String): Int =
        HvRaw.call(HvOp.MQTT_UNSUBSCRIBE, h = handle.load(), s1 = topic).toInt()

    val lastError: Int
        get() = HvRaw.call(HvOp.MQTT_LAST_ERROR, h = handle.load()).toInt()

    /** Runs the client loop on the calling thread (when no external [HvLoop] was supplied). */
    fun run() {
        HvRaw.call(HvOp.MQTT_RUN, h = handle.load())
    }

    /** Stops the client loop started by [run]. */
    fun stop() {
        HvRaw.call(HvOp.MQTT_STOP, h = handle.load())
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        HvEvents.unregister(eventId)
        val h = handle.exchange(0L)
        if (h != 0L) HvRaw.call(HvOp.MQTT_FREE, h = h)
    }
}
