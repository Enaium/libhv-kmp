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
 * The above copyright notice and this permission notice shall be included in
 * all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */

package cn.enaium.hv.benchmarks

import cn.enaium.hv.HvLoop

/**
 * Minimal TCP echo server matching libhv's `echo-servers/libhv_echo.c`.
 *
 * Usage: `echo-server [host] [port]` (defaults: `0.0.0.0:2004`). Keep the
 * callback free of logging and per-message allocations behind the one ByteArray
 * libhv delivers; the official `pingpong_client` drives the load.
 */
object EchoServerBenchmark {
    private const val DEFAULT_HOST = "0.0.0.0"
    private const val DEFAULT_PORT = 2004

    fun run(args: List<String>) {
        val host = args.getOrNull(0) ?: DEFAULT_HOST
        val port = args.getOrNull(1)?.toIntOrNull() ?: DEFAULT_PORT
        require(port in 0..65535) { "port must be in 0..65535: $port" }

        HvLoop().use { loop ->
            val server = loop.tcpServer(host, port) { conn ->
                conn.onRead = { data -> conn.write(data) }
            }
            println("[bench] echo-server listening on $host:${server.port}")
            loop.run()
        }
    }
}
