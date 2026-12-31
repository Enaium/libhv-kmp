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

/**
 * Port of libhv `examples/udp_echo_server.c`.
 *
 * Blocking UDP echo server: run `udp-server [port]` and send datagrams with
 * `nc -u 127.0.0.1 1234` or [UdpEchoClient]. [runLoopback] is a self-contained
 * echo round-trip used by `all`.
 */
object UdpEchoServer {
    fun run(port: Int = 1234, log: (String) -> Unit = ::println) {
        HvLoop().use { loop ->
            val server = loop.udpServer("0.0.0.0", port) { socket, data, peer ->
                log("[udp-server] on_recvfrom readbytes=${data.size} [$peer] <=> [0.0.0.0:${socket.port}]")
                log("[udp-server] < ${data.decodeToString()}")
                socket.send(data)
                log("[udp-server] > ${data.decodeToString()}")
            }
            log("[udp-server] listening on 0.0.0.0:${server.port}")
            loop.run()
        }
    }

    /** Self-contained UDP echo demo on one loop (used by [Samples.runAll]). */
    fun runLoopback(log: (String) -> Unit = ::println) {
        HvLoop().use { loop ->
            val server = loop.udpServer("127.0.0.1", 0) { socket, data, _ ->
                socket.send(data)
            }
            val received = StringBuilder()
            val client = loop.udpClient("127.0.0.1", server.port) { _, data, _ ->
                received.append(data.decodeToString())
                loop.stop()
            }
            loop.post { client.send("hello udp".encodeToByteArray()) }
            loop.setTimeout(3000) { loop.stop() }
            loop.run()
            log("[udp] echo server on port ${server.port}, received: $received")
            client.close()
            server.close()
        }
    }
}
