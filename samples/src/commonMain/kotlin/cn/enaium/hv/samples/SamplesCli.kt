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

/** Command-line dispatcher shared by the JVM and native executables. */
object SamplesCli {
    private const val USAGE = """Usage: samples <command> [args]

Commands (one file per libhv example in cn.enaium.hv.samples):
  all                                         run all self-contained demos
  utils                                       libhv utility functions (hbase)
  timer [quitMs]                              htimer_test.c (default 12000 ms)
  loop [quitMs]                               hloop_test.c (default 4000 ms)
  tcp-server [port]                           tcp_echo_server.c (default 1234)
  tcp-client [host] [port] [message]          tcp_client_test.c (default hello\r\n)
  tcp-chat-server [port]                      tcp_chat_server.c (default 1234)
  tcp-proxy-server [port] [host:port]         tcp_proxy_server.c (default 1080 -> 127.0.0.1:8080)
  udp-server [port]                           udp_echo_server.c (default 1234)
  udp-client [host] [port] [message]          udp echo client (nc -u equivalent)
  udp-proxy-server [port] [host:port]         udp_proxy_server.c (default 2222 -> 127.0.0.1:1234)
  http-server [port]                          http_server_test.cpp (default 8080)
  http-client [baseUrl] [reqCnt]              http_client_test.cpp (default http://127.0.0.1:8080, 1)
  ws-server [port]                            websocket_server_test.cpp (default 9999)
  ws-client [url] [message]                   websocket_client_test.cpp (default ws://127.0.0.1:9999/)
  mqtt-client [host] [port] [topic] [payload] mqtt/mqtt_client_test.cpp (default 127.0.0.1 1883)"""

    fun run(args: List<String>) {
        if (args.isEmpty()) {
            println(USAGE)
            return
        }
        val command = args[0]
        val rest = args.drop(1)
        when (command) {
            "all" -> Samples.runAll()
            "utils" -> Utils.run()
            "timer" -> HTimerTest.run(quitMs = rest.getOrNull(0)?.toIntOrNull() ?: 12_000)
            "loop" -> HLoopTest.run(quitMs = rest.getOrNull(0)?.toIntOrNull() ?: 4_000)
            "tcp-server" -> TcpEchoServer.run(rest.getOrNull(0)?.toIntOrNull() ?: 1234)
            "tcp-client" -> TcpClientTest.run(
                host = rest.getOrNull(0) ?: "127.0.0.1",
                port = rest.getOrNull(1)?.toIntOrNull() ?: 1234,
                message = rest.getOrNull(2) ?: "hello\r\n",
            )
            "tcp-chat-server" -> TcpChatServer.run(rest.getOrNull(0)?.toIntOrNull() ?: 1234)
            "tcp-proxy-server" -> TcpProxyServer.run(
                proxyPort = rest.getOrNull(0)?.toIntOrNull() ?: 1080,
                backend = rest.getOrNull(1) ?: "127.0.0.1:8080",
            )
            "udp-server" -> UdpEchoServer.run(rest.getOrNull(0)?.toIntOrNull() ?: 1234)
            "udp-client" -> UdpEchoClient.run(
                host = rest.getOrNull(0) ?: "127.0.0.1",
                port = rest.getOrNull(1)?.toIntOrNull() ?: 1234,
                message = rest.getOrNull(2) ?: "hello udp",
            )
            "udp-proxy-server" -> UdpProxyServer.run(
                proxyPort = rest.getOrNull(0)?.toIntOrNull() ?: 2222,
                backend = rest.getOrNull(1) ?: "127.0.0.1:1234",
            )
            "http-server" -> HttpServerTest.run(rest.getOrNull(0)?.toIntOrNull() ?: 8080)
            "http-client" -> HttpClientTest.run(
                baseUrl = rest.getOrNull(0) ?: "http://127.0.0.1:8080",
                reqCnt = rest.getOrNull(1)?.toIntOrNull()?.takeIf { it > 0 } ?: 1,
            )
            "ws-server" -> WebSocketServerTest.run(rest.getOrNull(0)?.toIntOrNull() ?: 9999)
            "ws-client" -> WebSocketClientTest.run(
                url = rest.getOrNull(0) ?: "ws://127.0.0.1:9999/",
                message = rest.getOrNull(1) ?: "hello websocket",
            )
            "mqtt-client" -> MqttClientTest.run(
                host = rest.getOrNull(0) ?: "127.0.0.1",
                port = rest.getOrNull(1)?.toIntOrNull() ?: 1883,
                topic = rest.getOrNull(2) ?: "test/topic",
                payload = rest.getOrNull(3) ?: "hello mqtt",
            )
            "help", "-h", "--help" -> println(USAGE)
            else -> {
                println("Unknown command: $command")
                println(USAGE)
            }
        }
    }
}
