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

package cn.enaium.hv.samples

import cn.enaium.hv.Hv
import cn.enaium.hv.HvReconnect
import cn.enaium.hv.HvWebSocketClient
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Port of libhv `examples/websocket_client_test.cpp`.
 *
 * Connects to `url`, sends [message] on open, prints replies (and their
 * opcode) until [waitMs] elapses or the connection closes. Reconnect uses the
 * same exponential policy as the upstream example.
 */
object WebSocketClientTest {
    fun run(
        url: String = "ws://127.0.0.1:9999/",
        message: String = "hello websocket",
        waitMs: Int = 3000,
        log: (String) -> Unit = ::println,
    ) {
        val client = HvWebSocketClient()
        val received = AtomicReference<String?>(null)
        client.setReconnect(HvReconnect(minDelayMs = 1000, maxDelayMs = 10_000, delayPolicy = 2))
        client.onOpen = {
            log("onopen")
            if (message.isNotEmpty()) client.sendText(message)
        }
        client.onMessage = { data, opcode ->
            val type = if (opcode == WebSocketClientTest.OPCODE_TEXT) "text" else "binary"
            log("onmessage(type=$type len=${data.size}): ${data.decodeToString()}")
            received.store(data.decodeToString())
        }
        client.onClose = { log("onclose") }
        try {
            val ret = client.open(url)
            if (ret != 0) {
                log("open failed: $ret")
                return
            }
            val deadline = Hv.hrtimeUs() + waitMs.toLong() * 1000
            while (received.load() == null && Hv.hrtimeUs() < deadline) Hv.sleep(20)
        } finally {
            client.close()
        }
    }

    private const val OPCODE_TEXT = 1
}
