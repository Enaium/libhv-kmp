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
 * Port of libhv `examples/udp_proxy_server.c`.
 *
 * Forwards UDP datagrams to `backend` (`host:port`, default
 * `127.0.0.1:1234`) via `hio_setup_udp_upstream` and relays replies back.
 */
object UdpProxyServer {
    fun run(
        proxyPort: Int = 2222,
        backend: String = "127.0.0.1:1234",
        log: (String) -> Unit = ::println,
    ) {
        val (backendHost, backendPort) = parseBackend(backend)
        HvLoop().use { loop ->
            val socket = loop.udpServer("0.0.0.0", proxyPort) { _, _, _ -> }
            if (!socket.setupUpstream(backendHost, backendPort)) {
                log("failed to set up upstream $backendHost:$backendPort")
                socket.close()
                return@use
            }
            log("0.0.0.0:${socket.port} proxy $backendHost:$backendPort")
            loop.run()
        }
    }
}
