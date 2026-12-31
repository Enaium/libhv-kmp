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
import cn.enaium.hv.HvLoop

/**
 * Port of libhv `examples/tcp_client_test.c`.
 *
 * Connects to `host:port`, sends [message] (upstream sends `hello\r\n`) and
 * logs the echoed reply. The binding's `HvTcpClient` has no reconnect setting,
 * so this sample stops after the first reply/timeout instead of reconnecting
 * forever like upstream; SSL is omitted because libhv is built without TLS.
 */
object TcpClientTest {
    fun run(
        host: String = "127.0.0.1",
        port: Int = 1234,
        message: String = "hello\r\n",
        log: (String) -> Unit = ::println,
    ) {
        HvLoop().use { loop ->
            val client = loop.tcpClient(
                host,
                port,
                timeoutMs = 3000,
                onConnect = { conn ->
                    val peer = conn.peerAddress
                    log("[tcp-client] onconnect: ${peer}")
                    conn.onRead = { data ->
                        log("[tcp-client] onmessage: ${data.decodeToString()}")
                        loop.stop()
                    }
                    conn.onClose = { log("[tcp-client] onclose: $peer") }
                    conn.write(message)
                },
                onConnectFailed = { error ->
                    log("[tcp-client] onconnect failed: $error (${Hv.strerror(error)})")
                    loop.stop()
                },
            )
            loop.setTimeout(3000) {
                log("[tcp-client] timeout")
                loop.stop()
            }
            loop.run()
            client.close()
        }
    }
}
