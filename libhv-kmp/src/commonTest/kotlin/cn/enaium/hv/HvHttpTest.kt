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

@file:OptIn(ExperimentalAtomicApi::class)

package cn.enaium.hv

import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class HvHttpTest {

    private fun startTestServer(): HvHttpServer {
        val server = HvHttpServer("127.0.0.1", 0)
        server.get("/ping") { HvHttpResponse.text("pong") }
        server.get("/user/:id") { req -> HvHttpResponse.text("user=" + req.param("id")) }
        server.get("/greet") { req -> HvHttpResponse.text("hello " + (req.param("name") ?: "")) }
        server.get("/json") { HvHttpResponse.json("""{"ok":true}""") }
        server.post("/echo") { req ->
            HvHttpResponse.bytes(req.body, contentType = req.header("Content-Type") ?: "application/octet-stream")
        }
        server.post("/submit") { req ->
            HvHttpResponse.text("${req.method} ${req.path} body=${req.bodyText}")
        }
        server.start()
        return server
    }

    @Test
    fun syncClientServer() {
        startTestServer().use { server ->
            val port = server.port
            assertTrue(port > 0, "HTTP server did not bind an ephemeral port")
            val base = "http://127.0.0.1:$port"

            val ping = HvHttp.get("$base/ping")
            assertEquals(0, ping.error, "request failed: ${Hv.strerror(ping.error)}")
            assertEquals(200, ping.status)
            assertEquals("pong", ping.bodyText)
            assertTrue(ping.header("content-type")?.contains("text/plain") == true)
            assertTrue(ping.isSuccessful)

            val user = HvHttp.get("$base/user/42")
            assertEquals(200, user.status)
            assertEquals("user=42", user.bodyText)

            val greet = HvHttp.get("$base/greet?name=libhv")
            assertEquals(200, greet.status)
            assertEquals("hello libhv", greet.bodyText)

            val json = HvHttp.get("$base/json")
            assertEquals(200, json.status)
            assertTrue(json.header("Content-Type")?.contains("application/json") == true)
            assertEquals("""{"ok":true}""", json.bodyText)

            val payload = "你好, libhv 🚀".encodeToByteArray()
            val echo = HvHttp.post(
                "$base/echo",
                payload,
                mapOf("Content-Type" to "text/plain; charset=utf-8", "X-Test-Header" to "value-123"),
            )
            assertEquals(0, echo.error, "POST failed: ${Hv.strerror(echo.error)}")
            assertEquals(200, echo.status)
            assertContentEquals(payload, echo.body)
            assertTrue(echo.header("Content-Type")?.contains("text/plain") == true)

            val submit = HvHttp.postText("$base/submit", "hello post")
            assertEquals(200, submit.status)
            assertEquals("POST /submit body=hello post", submit.bodyText)

            val missing = HvHttp.get("$base/does-not-exist")
            assertEquals(404, missing.status)

            val refused = HvHttp.get("http://127.0.0.1:1/ping", timeoutSec = 2)
            assertTrue(refused.error != 0, "request to a closed port should fail")
        }
    }

    @Test
    fun serverSeesRequestHeaders() {
        val server = HvHttpServer("127.0.0.1", 0)
        server.get("/headers") { req ->
            HvHttpResponse.text(
                listOf(
                    req.method,
                    req.path,
                    req.header("X-Custom") ?: "missing",
                    req.headers["X-Custom"] ?: "missing",
                ).joinToString("|"),
            )
        }
        server.start()
        try {
            val response = HvHttp.get(
                "http://127.0.0.1:${server.port}/headers",
                mapOf("X-Custom" to "custom-value"),
            )
            assertEquals(200, response.status)
            assertEquals("GET|/headers|custom-value|custom-value", response.bodyText)
        } finally {
            server.close()
        }
    }

    @Test
    fun handlerExceptionBecomes500() {
        val server = HvHttpServer("127.0.0.1", 0)
        server.get("/boom") { error("intentional") }
        server.start()
        try {
            val response = HvHttp.get("http://127.0.0.1:${server.port}/boom")
            assertEquals(500, response.status)
        } finally {
            server.close()
        }
    }

    @Test
    fun asyncGet() {
        startTestServer().use { server ->
            val responseRef = AtomicReference<HvHttpResponse?>(null)
            val ok = HvHttp.getAsync(
                "http://127.0.0.1:${server.port}/ping",
                onResponse = { responseRef.store(it) },
            )
            assertTrue(ok, "async request submission failed")

            val done = waitForResponse(responseRef)
            assertTrue(done, "async response timed out")
            val response = responseRef.load()
            assertNotNull(response)
            assertEquals(0, response.error)
            assertEquals(200, response.status)
            assertEquals("pong", response.bodyText)
        }
    }

    @Test
    fun asyncPostWithBody() {
        startTestServer().use { server ->
            val responseRef = AtomicReference<HvHttpResponse?>(null)
            val payload = "async payload 你好".encodeToByteArray()
            val ok = HvHttp.postAsync(
                "http://127.0.0.1:${server.port}/echo",
                payload,
                mapOf("Content-Type" to "text/plain; charset=utf-8"),
                onResponse = { responseRef.store(it) },
            )
            assertTrue(ok, "async request submission failed")

            val done = waitForResponse(responseRef)
            assertTrue(done, "async response timed out")
            val response = responseRef.load()
            assertNotNull(response)
            assertEquals(0, response.error)
            assertEquals(200, response.status)
            assertContentEquals(payload, response.body)
        }
    }

    /**
     * Polls [responseRef] on a libhv loop until the async callback stores a
     * response or the 5s watchdog fires. Works on every platform because the
     * callback runs on libhv's own async thread.
     */
    private fun waitForResponse(responseRef: AtomicReference<HvHttpResponse?>): Boolean {
        val done = AtomicBoolean(false)
        HvLoop().use { loop ->
            loop.setInterval(10) {
                if (responseRef.load() != null) {
                    done.store(true)
                    loop.stop()
                }
            }
            loop.setTimeout(5000) { loop.stop() }
            loop.run()
        }
        return done.load()
    }
}
