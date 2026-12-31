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

import cn.enaium.hv.HvHttpServer

/**
 * Runs the self-contained demos used by `all`, the Android sample app and CI.
 *
 * Each ported libhv example lives in its own file in this package:
 * - [HTimerTest]      <- `examples/htimer_test.c`
 * - [HLoopTest]       <- `examples/hloop_test.c`
 * - [TcpEchoServer]   <- `examples/tcp_echo_server.c`
 * - [TcpClientTest]   <- `examples/tcp_client_test.c`
 * - [TcpChatServer]   <- `examples/tcp_chat_server.c`
 * - [TcpProxyServer]  <- `examples/tcp_proxy_server.c`
 * - [UdpEchoServer]   <- `examples/udp_echo_server.c`
 * - [UdpEchoClient]   <- `nc -u` companion for udp_echo_server.c
 * - [UdpProxyServer]  <- `examples/udp_proxy_server.c`
 * - [HttpServerTest]  <- `examples/http_server_test.cpp`
 * - [HttpClientTest]  <- `examples/http_client_test.cpp`
 * - [WebSocketServerTest] <- `examples/websocket_server_test.cpp`
 * - [WebSocketClientTest] <- `examples/websocket_client_test.cpp`
 * - [MqttClientTest]  <- `examples/mqtt/mqtt_client_test.cpp`
 * - [Utils]           <- libhv `hbase` helpers
 */
object Samples {
    fun runAll(log: (String) -> Unit = ::println) {
        log("===== libhv-kmp samples =====")

        log("-- utils --")
        Utils.run(log)

        log("-- htimer_test --")
        HTimerTest.run(log, quitMs = 2_200)

        log("-- hloop_test --")
        HLoopTest.run(log, quitMs = 1_200)

        log("-- tcp_echo_server --")
        TcpEchoServer.runLoopback(log)

        log("-- udp_echo_server --")
        UdpEchoServer.runLoopback(log)

        log("-- http_server_test + http_client_test --")
        val server = HvHttpServer("127.0.0.1", 0)
        HttpServerTest.configure(server, log)
        server.start()
        try {
            log("[http] server bound to port ${server.port}")
            HttpClientTest.run("http://127.0.0.1:${server.port}", reqCnt = 1, log = log)
        } finally {
            server.close()
        }

        log("===== done =====")
    }
}
