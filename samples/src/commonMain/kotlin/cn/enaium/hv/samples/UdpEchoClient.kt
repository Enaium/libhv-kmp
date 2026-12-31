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
 * Client companion for [UdpEchoServer] (libhv's `udp_echo_server.c` is normally
 * exercised with `nc -u`; this is the Kotlin equivalent of that command).
 *
 * Sends one datagram to `host:port`, logs the echo and exits.
 */
object UdpEchoClient {
    fun run(
        host: String = "127.0.0.1",
        port: Int = 1234,
        message: String = "hello udp",
        log: (String) -> Unit = ::println,
    ) {
        HvLoop().use { loop ->
            val client = loop.udpClient(host, port) { _, data, peer ->
                log("[udp-client] recv from $peer: ${data.decodeToString()}")
                loop.stop()
            }
            loop.post { client.send(message.encodeToByteArray()) }
            loop.setTimeout(3000) {
                log("[udp-client] timeout")
                loop.stop()
            }
            loop.run()
            client.close()
        }
    }
}
