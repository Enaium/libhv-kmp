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
import cn.enaium.hv.HvTcpConnection

/**
 * Port of libhv `examples/tcp_chat_server.c`.
 *
 * Line-delimited chat room: every client message is broadcast to all
 * connected clients; joins/leaves are announced. Connect with
 * `nc 127.0.0.1 1234` or several `tcp-client` instances.
 */
object TcpChatServer {
    fun run(port: Int = 1234, log: (String) -> Unit = ::println) {
        HvLoop().use { loop ->
            val roomId = Hv.rand(100000, 999999)
            val clients = mutableListOf<Pair<HvTcpConnection, String>>()

            fun broadcast(message: String) {
                for ((client, _) in clients.toList()) client.write(message)
            }

            val server = loop.tcpServer("0.0.0.0", port) { conn ->
                val peer = conn.peerAddress
                clients.add(conn to peer)
                conn.write(
                    "room[${roomId.toString().padStart(6, '0')}] clients:\r\n" +
                        clients.joinToString("") { "[${it.second}]\r\n" } + "\r\n",
                )
                broadcast("client[$peer] join room[$roomId]\r\n")
                log("on_accept [$peer]")
                conn.setUnpackDelimiter("\n".encodeToByteArray())
                conn.onRead = { data ->
                    val text = data.decodeToString()
                    log("< [$peer] $text")
                    broadcast("client[$peer] say: $text")
                }
                conn.onClose = {
                    clients.removeAll { it.first === conn }
                    val message = "client[$peer] leave room[$roomId]\r\n"
                    log("> $message")
                    broadcast(message)
                    log("on_close [$peer]")
                }
            }
            log("tcp_chat_server listening on 0.0.0.0:${server.port}")
            loop.run()
        }
    }
}
