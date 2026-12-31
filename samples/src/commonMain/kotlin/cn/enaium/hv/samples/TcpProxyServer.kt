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

internal fun parseBackend(spec: String): Pair<String, Int> {
    val idx = spec.lastIndexOf(':')
    if (idx <= 0) return spec to 80
    val port = spec.substring(idx + 1).toIntOrNull() ?: 80
    return spec.substring(0, idx) to port
}

/**
 * Port of libhv `examples/tcp_proxy_server.c`.
 *
 * Forwards every accepted TCP connection to `backend` (`host:port`, default
 * `127.0.0.1:8080`) via `hio_setup_tcp_upstream`, relaying both directions.
 */
object TcpProxyServer {
    fun run(
        proxyPort: Int = 1080,
        backend: String = "127.0.0.1:8080",
        log: (String) -> Unit = ::println,
    ) {
        val (backendHost, backendPort) = parseBackend(backend)
        HvLoop().use { loop ->
            val server = loop.tcpServer("0.0.0.0", proxyPort) { conn ->
                log("accept ${conn.peerAddress} -> $backendHost:$backendPort")
                if (!conn.setupTcpUpstream(backendHost, backendPort)) {
                    log("failed to set up upstream $backendHost:$backendPort")
                    conn.close()
                }
            }
            log("0.0.0.0:${server.port} proxy $backendHost:$backendPort")
            loop.run()
        }
    }
}
