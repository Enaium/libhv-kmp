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
import cn.enaium.hv.HvHttpResponse
import cn.enaium.hv.HvHttpServer

/**
 * Port of libhv `examples/websocket_server_test.cpp`.
 *
 * Serves an HTTP `/ping` route and upgrades WebSocket connections, echoing
 * text/binary frames back to the sender. Connect with [WebSocketClientTest]
 * (`ws-client ws://127.0.0.1:9999/`). Optional TLS (`wss://`) can be enabled
 * with [runTls] plus a certificate/key pair.
 */
object WebSocketServerTest {
    const val OPCODE_TEXT = 1

    fun run(port: Int = 9999, log: (String) -> Unit = ::println) {
        val server = HvHttpServer("0.0.0.0", port)
        server.websocket(
            pingIntervalMs = 0,
            onOpen = { _, path -> log("onopen: GET $path") },
            onMessage = { conn, data, opcode ->
                val type = if (opcode == OPCODE_TEXT) "text" else "binary"
                log("onmessage(type=$type len=${data.size}): ${data.decodeToString()}")
                conn.send(data, opcode)
            },
            onClose = { log("onclose") },
        )
        server.get("/ping") { HvHttpResponse.text("pong") }
        server.start()
        log("websocket_server listening on ws://127.0.0.1:${server.port}/")
        try {
            while (true) Hv.sleep(1000)
        } finally {
            server.close()
        }
    }
}
