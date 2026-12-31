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

import cn.enaium.hv.HvLoop
import cn.enaium.hv.HvTcpConnection

/**
 * Port of libhv `examples/tcp_echo_server.c`.
 *
 * Blocking TCP echo server: run `tcp-server [port]` and connect with
 * `tcp-client`, `nc 127.0.0.1 1234` or telnet. [runLoopback] is a
 * self-contained echo round-trip used by `all`.
 */
object TcpEchoServer {
    private fun attachEcho(conn: HvTcpConnection, log: ((String) -> Unit)?) {
        val peer = conn.peerAddress
        log?.invoke("[tcp-server] on_accept connfd=${conn.fd} [${conn.localAddress}] <= [$peer]")
        conn.onRead = { data ->
            log?.invoke("[tcp-server] on_recv fd=${conn.fd} readbytes=${data.size} [$peer] <=> [${conn.localAddress}]")
            log?.invoke("[tcp-server] < ${data.decodeToString()}")
            conn.write(data)
            log?.invoke("[tcp-server] > ${data.decodeToString()}")
        }
        conn.onClose = { log?.invoke("[tcp-server] on_close [$peer]") }
    }

    fun run(port: Int = 1234, log: (String) -> Unit = ::println) {
        HvLoop().use { loop ->
            val server = loop.tcpServer("0.0.0.0", port) { conn -> attachEcho(conn, log) }
            log("[tcp-server] listening on 0.0.0.0:${server.port}")
            loop.run()
        }
    }

    /** Self-contained TCP echo demo on one loop (used by [Samples.runAll]). */
    fun runLoopback(log: (String) -> Unit = ::println) {
        HvLoop().use { loop ->
            val server = loop.tcpServer("127.0.0.1", 0) { conn -> attachEcho(conn, null) }
            val received = StringBuilder()
            val client = loop.tcpClient(
                "127.0.0.1",
                server.port,
                timeoutMs = 3000,
                onConnect = { conn ->
                    conn.onRead = { data ->
                        received.append(data.decodeToString())
                        loop.stop()
                    }
                    conn.write("hello tcp")
                },
                onConnectFailed = { error ->
                    log("[tcp] connect failed: $error")
                    loop.stop()
                },
            )
            loop.setTimeout(3000) { loop.stop() }
            loop.run()
            log("[tcp] echo server on port ${server.port}, received: $received")
            client.close()
            server.close()
        }
    }
}
