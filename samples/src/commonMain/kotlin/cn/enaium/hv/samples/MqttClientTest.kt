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

package cn.enaium.hv.samples

import cn.enaium.hv.Hv
import cn.enaium.hv.HvMqttClient
import cn.enaium.hv.HvMqttType
import cn.enaium.hv.HvReconnect

/**
 * Port of libhv `examples/mqtt/mqtt_client_test.cpp`.
 *
 * Connects to an MQTT 3.1.1 broker, subscribes to `topic`, publishes
 * `payload`, prints the echoed message and disconnects.
 */
object MqttClientTest {
    fun run(
        host: String = "127.0.0.1",
        port: Int = 1883,
        topic: String = "test/topic",
        payload: String = "hello mqtt",
        log: (String) -> Unit = ::println,
    ) {
        val client = HvMqttClient(clientId = "libhv-kmp-" + Hv.randomString(6))
        try {
            client.setKeepAlive(10)
            client.setReconnect(HvReconnect(minDelayMs = 1000, maxDelayMs = 10_000, delayPolicy = 2))
            client.onEvent = { type, _, _ ->
                if (type != HvMqttType.PUBLISH) log("event type=$type")
            }
            client.onConnect = {
                log("connected!")
                client.subscribe(topic)
                client.publishText(topic, payload)
            }
            client.onMessage = { receivedTopic, bytes ->
                log("topic: $receivedTopic")
                log("payload: ${bytes.decodeToString()}")
                client.disconnect()
                client.stop()
            }
            client.onDisconnect = { log("disconnected!") }
            client.connect(host, port)
            client.run()
        } finally {
            client.close()
        }
    }
}
