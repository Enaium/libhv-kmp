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
import cn.enaium.hv.HvHttpResponse
import cn.enaium.hv.HvHttpServer

private fun jsonEscape(value: String): String = buildString {
    for (ch in value) {
        when (ch) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> append(ch)
        }
    }
}

/**
 * Port of libhv `examples/http_server_test.cpp`.
 *
 * Routes: `GET /ping`, `/data`, `/paths`, `/get`, `/user/{id}` and
 * `POST /echo`. Upstream's static file service, forward/reverse proxy,
 * `/async` writer response and middleware/CORS hooks are not exposed by the
 * binding and are omitted. HTTPS is omitted because libhv is built without TLS.
 *
 * Blocking server: run `http-server [port]` and exercise it with `curl` or
 * [HttpClientTest] (`http-client`).
 */
object HttpServerTest {
    private val paths = listOf("/ping", "/data", "/paths", "/get", "/echo", "/user/:id")

    fun configure(server: HvHttpServer, log: (String) -> Unit = ::println) {
        // curl -v http://ip:port/ping
        server.get("/ping") { HvHttpResponse.text("pong") }

        // curl -v http://ip:port/data
        server.get("/data") { HvHttpResponse.bytes("0123456789".encodeToByteArray()) }

        // curl -v http://ip:port/paths
        server.get("/paths") {
            HvHttpResponse.json(paths.joinToString(prefix = "[", postfix = "]") { "\"$it\"" })
        }

        // curl -v http://ip:port/get?env=1
        server.get("/get") { req ->
            val env = req.param("env") ?: ""
            HvHttpResponse.json("""{"url":"${jsonEscape(req.url)}","env":"${jsonEscape(env)}"}""")
        }

        // curl -v http://ip:port/echo -d "hello,world!"
        server.post("/echo") { req ->
            HvHttpResponse.bytes(
                req.body,
                contentType = req.header("Content-Type") ?: "application/octet-stream",
            )
        }

        // curl -v http://ip:port/user/123
        server.get("/user/:id") { req ->
            HvHttpResponse.json("""{"id":"${jsonEscape(req.param("id") ?: "")}"}""")
        }

        log("[http-server] routes registered: ${paths.joinToString(" ")}")
    }

    fun run(port: Int = 8080, log: (String) -> Unit = ::println) {
        val server = HvHttpServer("0.0.0.0", port)
        configure(server, log)
        server.start()
        log("[http-server] listening on http://127.0.0.1:${server.port}")
        try {
            while (true) Hv.sleep(1000)
        } finally {
            server.close()
        }
    }
}
