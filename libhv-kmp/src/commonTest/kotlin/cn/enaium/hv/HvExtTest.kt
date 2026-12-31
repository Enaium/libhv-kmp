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
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HvExtTest {

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = Hv.hrtimeUs() + timeoutMs * 1000
        while (!condition() && Hv.hrtimeUs() < deadline) Hv.sleep(5)
        return condition()
    }

    @Test
    fun utilitiesAndFiles() {
        assertTrue(Hv.cpuCount() > 0)
        assertTrue(Hv.pid() > 0)
        assertTrue(Hv.tid() > 0)
        assertTrue(Hv.platformName.isNotEmpty())
        assertTrue(Hv.ioEngine().isNotEmpty())
        assertTrue(Hv.getBoolean("yes"))
        assertFalse(Hv.getBoolean("no"))
        assertTrue(Hv.datetimeNow().isNotEmpty())
        assertTrue(Hv.datetimeNow(iso = true).isNotEmpty())
        assertTrue(Hv.datetimeAt(0).isNotEmpty())
        assertTrue(Hv.compileDatetime().isNotEmpty())
        assertEquals("01:01:01", Hv.durationFormat(3661))
        assertTrue(Hv.cronNextTimeout(30, -1, -1, -1, -1) >= 0)
        val mem = Hv.memInfo()
        assertTrue(mem == null || mem.first > 0)

        val url = assertNotNull(Hv.parseUrl("http://user:pass@example.com:8080/a/b?x=1#frag"))
        assertEquals("http", url.scheme)
        assertEquals("user", url.username)
        assertEquals("pass", url.password)
        assertEquals("example.com", url.host)
        assertEquals(8080, url.port)
        assertEquals("/a/b", url.path)
        assertEquals("x=1", url.query)
        assertEquals("frag", url.fragment)
        assertEquals("a%20b%2Fc", Hv.urlEncode("a b/c"))
        assertEquals("a b/c", Hv.urlDecode("a%20b%2Fc"))

        val base = "libhv-kmp-test-" + Hv.randomString(8)
        val nested = "$base/sub"
        try {
            assertTrue(HvFile.mkdirs(nested))
            val file = "$nested/data.txt"
            assertTrue(HvFile.writeText(file, "hello-file"))
            assertTrue(HvFile.exists(file))
            assertTrue(HvFile.isFile(file))
            assertTrue(HvFile.isDir(nested))
            assertEquals("hello-file", HvFile.readText(file))
            assertEquals("hello-file".length.toLong(), HvFile.size(file))
            val listed = HvFile.list(nested)
            assertTrue(listed.any { it.name == "data.txt" }, "listed=$listed nested=$nested stat=${HvFile.stat(nested)}")
            assertEquals("data.txt", HvFile.basename(file))
            assertEquals("txt", HvFile.suffixname(file))
            val renamed = "$nested/renamed.txt"
            assertTrue(HvFile.rename(file, renamed))
            assertFalse(HvFile.exists(file))
            assertTrue(HvFile.exists(renamed))
            assertTrue(HvFile.remove(renamed))
            // hv_rmdir_p removes the empty directory chain: `nested` and then `base`.
            assertTrue(HvFile.rmdirs(nested))
            assertFalse(HvFile.exists(base))
            assertNull(HvFile.readBytes("$base/does-not-exist"))
        } finally {
            HvFile.remove("$nested/data.txt")
            HvFile.remove("$nested/renamed.txt")
            HvFile.rmdirs(nested)
            HvFile.rmdirs(base)
        }
        assertTrue(HvFile.executablePath().isNotEmpty())
    }

    @Test
    fun customLogHandlerAndLogOptions() {
        val records = mutableListOf<String>()
        Hv.setLogLevel(HvLogLevel.INFO)
        Hv.setLogHandler { level, message ->
            records += "${level.name}:${message.trim()}"
        }
        try {
            Hv.log(HvLogLevel.INFO, "hello-log")
            Hv.log(HvLogLevel.ERROR, "error-log")
            Hv.setLogFormat("%s")
            Hv.setLogMaxFileSize(1024 * 1024)
            Hv.setLogRemainDays(2)
            Hv.setLogColor(false)
            Hv.setLogFsync(false)
            Hv.logFsync()
        } finally {
            Hv.setLogHandler(null)
        }
        assertTrue(records.any { it.contains("hello-log") }, "records=$records")
        assertTrue(records.any { it.contains("error-log") }, "records=$records")
    }

    @Test
    fun loopCustomEventTimerResetAndPipe() {
        HvLoop().use { loop ->
            var customUserdata = 0L
            var timerFired = 0
            var pipeReceived = ""
            val timer = loop.setTimeout(10_000) {
                timerFired++
                if (pipeReceived.isNotEmpty()) loop.stop()
            }
            assertTrue(timer.setPriority(3))
            assertTrue(timer.reset(30))
            loop.postCustom(eventType = 3, userdata = 1337L, priority = 0) { customUserdata = it }
            val pipe = loop.pipe()
            pipe.read.onRead = {
                pipeReceived += it.decodeToString()
                if (timerFired > 0) loop.stop()
            }
            pipe.read.readStart()
            loop.post { pipe.write.write("pipe-data".encodeToByteArray()) }
            loop.setTimeout(2000) { loop.stop() }
            loop.run()
            assertEquals(1337L, customUserdata)
            assertEquals(1, timerFired)
            assertEquals("pipe-data", pipeReceived)
            assertTrue(loop.info().pid > 0)
            assertFalse(timer.setPriority(1), "one-shot timer must not be mutable after firing")
            assertFalse(timer.reset(10), "one-shot timer must not be resettable after firing")
            pipe.close()
            timer.cancel()
        }
    }

    @Test
    fun loopCloseFromCallback() {
        val loop = HvLoop()
        loop.setTimeout(10) { loop.close() }
        loop.run()
    }

    @Test
    fun idleEventFires() {
        HvLoop().use { loop ->
            var idleCount = 0
            loop.addIdle(repeat = 1, priority = -5) {
                idleCount++
                loop.stop()
            }
            loop.setTimeout(1000) { loop.stop() }
            loop.run()
            assertEquals(1, idleCount)
        }
    }

    @Test
    fun tcpUnpackOptionsAndWriteCallback() {
        HvLoop().use { loop ->
            val packages = mutableListOf<String>()
            val writeSeen = AtomicBoolean(false)
            val server = loop.tcpServer("127.0.0.1", 0) { conn ->
                assertTrue(conn.setNoDelay(true))
                assertTrue(conn.setKeepAlive(true))
                assertTrue(conn.setReadTimeout(2000))
                assertTrue(conn.setWriteTimeout(2000))
                assertTrue(conn.setMaxWriteBufferSize(1 shl 20))
                assertTrue(conn.setMaxReadBufferSize(1 shl 20))
                assertTrue(conn.setUnpackDelimiter("\r\n".encodeToByteArray()))
                conn.onRead = { data ->
                    packages += data.decodeToString()
                    if (packages.size == 2) conn.write("done")
                }
            }
            val failed = AtomicBoolean(false)
            val client = loop.tcpClient(
                "127.0.0.1",
                server.port,
                timeoutMs = 2000,
                onConnect = { conn ->
                    conn.onWrite = { writeSeen.store(true) }
                    conn.onRead = { data ->
                        if (data.decodeToString() == "done") loop.stop()
                    }
                    conn.write("one\r\ntwo\r\n")
                    assertTrue(conn.writeBufferSize >= 0)
                    assertTrue(conn.isConnected)
                },
                onConnectFailed = {
                    failed.store(true)
                    loop.stop()
                },
            )
            loop.setTimeout(3000) {
                failed.store(true)
                loop.stop()
            }
            loop.run()
            assertFalse(failed.load(), "tcp unpack test timed out")
            assertEquals(listOf("one\r\n", "two\r\n"), packages)
            assertTrue(writeSeen.load(), "write callback did not run")
            client.close()
            server.close()
        }
    }

    @Test
    fun tcpHeartbeatSendsPayload() {
        HvLoop().use { loop ->
            val received = AtomicReference<String?>(null)
            val server = loop.tcpServer("127.0.0.1", 0) { conn ->
                conn.setHeartbeat(40, "PING\r\n".encodeToByteArray())
            }
            val client = loop.tcpClient(
                "127.0.0.1",
                server.port,
                timeoutMs = 2000,
                onConnect = { conn ->
                    conn.onRead = { data ->
                        received.store(data.decodeToString())
                        loop.stop()
                    }
                },
                onConnectFailed = { loop.stop() },
            )
            loop.setTimeout(3000) { loop.stop() }
            loop.run()
            assertEquals("PING\r\n", received.load())
            client.close()
            server.close()
        }
    }

    @Test
    fun tcpReconnectPolicy() {
        HvLoop().use { loop ->
            val server = loop.tcpServer("127.0.0.1", 0) { conn ->
                conn.onRead = { }
                loop.post { conn.close() }
            }
            var connects = 0
            val client = loop.tcpClient(
                "127.0.0.1",
                server.port,
                timeoutMs = 1000,
                onConnect = {
                    connects++
                    if (connects >= 2) loop.stop()
                },
                onConnectFailed = { },
                reconnect = HvReconnect(minDelayMs = 30, maxDelayMs = 30, delayPolicy = 0, maxRetries = 5),
            )
            loop.setTimeout(3000) { loop.stop() }
            loop.run()
            assertTrue(connects >= 2, "expected a reconnect, got $connects connects")
            client.close()
            server.close()
        }
    }

    @Test
    fun tcpUnixEcho() {
        if (Hv.platformName == "windows") return
        HvLoop().use { loop ->
            val path = "libhv-kmp-test-" + Hv.randomString(8) + ".sock"
            val received = StringBuilder()
            try {
                val server = loop.tcpServerUnix(path) { conn ->
                    conn.onRead = { data -> conn.write(data) }
                }
                val client = loop.tcpClientUnix(
                    path,
                    timeoutMs = 2000,
                    onConnect = { conn ->
                        conn.onRead = { data ->
                            received.append(data.decodeToString())
                            loop.stop()
                        }
                        conn.write("unix-hello")
                    },
                    onConnectFailed = { loop.stop() },
                )
                loop.setTimeout(3000) { loop.stop() }
                loop.run()
                assertEquals("unix-hello", received.toString())
                client.close()
                server.close()
            } finally {
                HvFile.remove(path)
            }
        }
    }

    @Test
    fun tcpTlsEcho() {
        assertTrue(HvTls.isAvailable, "expected a TLS backend, got ${HvTls.backend}")
        val base = "libhv-kmp-test-tls-" + Hv.randomString(8)
        val certPath = "$base/cert.pem"
        val keyPath = "$base/key.pem"
        assertTrue(HvFile.mkdirs(base))
        assertTrue(HvFile.writeText(certPath, TEST_CERT))
        assertTrue(HvFile.writeText(keyPath, TEST_KEY))
        try {
            val serverCtx = HvTls.createContext(certFile = certPath, keyFile = keyPath, serverSide = true)
            val clientCtx = HvTls.createContext(caFile = certPath)
            try {
                HvLoop().use { loop ->
                    val received = StringBuilder()
                    val failed = AtomicBoolean(false)
                    val server = loop.tcpServer("127.0.0.1", 0, ssl = serverCtx) { conn ->
                        conn.onRead = { data -> conn.write(data) }
                    }
                    val client = loop.tcpClient(
                        "127.0.0.1",
                        server.port,
                        timeoutMs = 3000,
                        onConnect = { conn ->
                            conn.onRead = { data ->
                                received.append(data.decodeToString())
                                loop.stop()
                            }
                            conn.write("tls-hello")
                        },
                        onConnectFailed = { error ->
                            println("TLS connect failed: $error ${Hv.strerror(error)}")
                            failed.store(true)
                            loop.stop()
                        },
                        ssl = clientCtx,
                        sniHost = "localhost",
                    )
                    loop.setTimeout(5000) {
                        failed.store(true)
                        loop.stop()
                    }
                    loop.run()
                    assertFalse(failed.load(), "TLS echo timed out or failed")
                    assertEquals("tls-hello", received.toString())
                    client.close()
                    server.close()
                }
            } finally {
                serverCtx.close()
                clientCtx.close()
            }
        } finally {
            HvFile.remove(certPath)
            HvFile.remove(keyPath)
            HvFile.rmdirs(base)
        }
    }

    @Test
    fun httpsServerAndClient() {
        assertTrue(HvTls.isAvailable, "expected a TLS backend, got ${HvTls.backend}")
        val base = "libhv-kmp-test-https-" + Hv.randomString(8)
        val certPath = "$base/cert.pem"
        val keyPath = "$base/key.pem"
        assertTrue(HvFile.mkdirs(base))
        assertTrue(HvFile.writeText(certPath, TEST_CERT))
        assertTrue(HvFile.writeText(keyPath, TEST_KEY))
        var httpsPort = 0
        HvLoop().use { loop ->
            val probe = loop.tcpServer("127.0.0.1", 0) { _ -> }
            httpsPort = probe.port
            probe.close()
        }
        val serverCtx = HvTls.createContext(certFile = certPath, keyFile = keyPath, serverSide = true)
        val clientCtx = HvTls.createContext(caFile = certPath)
        val server = HvHttpServer("127.0.0.1", 0)
        server.enableSsl(serverCtx, httpsPort)
        server.get("/secure") { HvHttpResponse.text("https-ok") }
        val wssReceived = AtomicReference<String?>(null)
        server.websocket(
            pingIntervalMs = 0,
            onMessage = { conn, data, _ ->
                wssReceived.store(data.decodeToString())
                conn.sendText("wss:" + data.decodeToString())
            },
        )
        server.start()
        try {
            val response = HvHttp.get(
                "https://localhost:$httpsPort/secure",
                options = HvHttpOptions(sslContext = clientCtx),
                timeoutSec = 5,
            )
            assertEquals(200, response.status, "HTTPS failed: error=${response.error} ${response.statusMessage}")
            assertEquals("https-ok", response.bodyText)
            assertEquals("mbedtls", HvTls.backend)

            val asyncResponse = AtomicReference<HvHttpResponse?>(null)
            HvHttpCall("GET", "https://localhost:$httpsPort/secure")
                .apply { sslContext = clientCtx }
                .executeAsync { asyncResponse.store(it) }
            assertTrue(waitUntil(5000) { asyncResponse.load() != null }, "async HTTPS timed out")
            assertEquals("https-ok", asyncResponse.load()?.bodyText)

            val clientResponse = AtomicReference<HvHttpResponse?>(null)
            HvHttpClient().use { client ->
                client.sslContext = clientCtx
                client.sendAsync(HvHttpCall("GET", "https://localhost:$httpsPort/secure")) {
                    clientResponse.store(it)
                }
            }
            assertTrue(
                waitUntil(5000) { clientResponse.load() != null },
                "async HTTPS through HvHttpClient timed out",
            )
            assertEquals("https-ok", clientResponse.load()?.bodyText)

            val ws = HvWebSocketClient()
            val wsReply = AtomicReference<String?>(null)
            ws.sslContext = clientCtx
            ws.connectTimeoutMs = 3000
            ws.onOpen = { ws.sendText("hello-wss") }
            ws.onMessage = { data, _ -> wsReply.store(data.decodeToString()) }
            try {
                assertEquals(0, ws.open("wss://localhost:$httpsPort/ws"))
                assertTrue(waitUntil(5000) { wsReply.load() != null }, "WSS message timed out")
                assertEquals("hello-wss", wssReceived.load())
                assertEquals("wss:hello-wss", wsReply.load())
            } finally {
                ws.close()
            }
        } finally {
            server.close()
            clientCtx.close()
            serverCtx.close()
            HvFile.remove(certPath)
            HvFile.remove(keyPath)
            HvFile.rmdirs(base)
        }
    }

    @Test
    fun httpAdvancedServerAndClient() {
        val base = "libhv-kmp-test-http-" + Hv.randomString(8)
        assertTrue(HvFile.mkdirs("$base/static"))
        assertTrue(HvFile.writeText("$base/file.txt", "file-body"))
        assertTrue(HvFile.writeText("$base/static/hello.txt", "static-body"))
        val server = HvHttpServer("127.0.0.1", 0)
        server.maxFileCacheSize = 1024
        server.fileCacheStatIntervalSec = 1
        server.fileCacheExpiredTimeSec = 2
        server.proxyConnectTimeoutSec = 3
        server.proxyReadTimeoutSec = 4
        server.proxyWriteTimeoutSec = 5
        server.use { req, response ->
            response.header("X-Middleware", "yes")
            if (req.path == "/blocked") {
                response.redirect("/ping")
                false
            } else {
                true
            }
        }
        server.get("/ping") { HvHttpResponse.text("pong") }
        server.get("/echo-header") { req -> HvHttpResponse.text(req.header("X-Test") ?: "none") }
        server.get("/cookie") {
            HvHttpResponse(
                status = 200,
                headers = mapOf("Set-Cookie" to "sid=abc; Path=/"),
                body = "cookie-set".encodeToByteArray(),
            )
        }
        server.getAsync("/async") { _, writer ->
            writer.writeResponse(200, mapOf("Content-Type" to "text/plain"), "async-ok".encodeToByteArray())
        }
        server.getAsync("/stream") { _, writer ->
            assertEquals(0, writer.begin())
            assertEquals(0, writer.writeStatus(200))
            assertEquals(0, writer.writeHeader("Content-Type", "text/plain"))
            assertEquals(0, writer.writeHeader("Content-Length", "9"))
            assertTrue(writer.endHeaders() > 0)
            assertEquals(7, writer.writeBody("stream-"))
            assertEquals(2, writer.writeBody("ok"))
            assertEquals(0, writer.end())
        }
        server.getAsync("/chunked") { _, writer ->
            assertEquals(0, writer.begin())
            assertEquals(0, writer.writeStatus(200))
            assertEquals(0, writer.writeHeader("Content-Type", "text/plain"))
            assertTrue(writer.writeChunked("chunk-".encodeToByteArray()) >= 0)
            assertTrue(writer.writeChunked("ok".encodeToByteArray()) >= 0)
            assertTrue(writer.endChunked() >= 0)
            assertEquals(0, writer.end())
        }
        server.get("/file") { HvHttpResponse.file("$base/file.txt") }
        server.get("/file-headers") {
            HvHttpResponse(
                status = 200,
                headers = mapOf("X-File" to "yes"),
                filePath = "$base/file.txt",
            )
        }
        server.get("/params") { req -> HvHttpResponse.text(req.params()["x"] ?: "none") }
        server.get("/range") { req -> HvHttpResponse.text(req.header("Range") ?: "none") }
        server.post("/save") { req ->
            val dir = "$base/uploads"
            HvFile.mkdirs(dir)
            HvHttpResponse.text(req.saveFormFile("file", dir).toString())
        }
        server.static("/static/", "$base/static")
        server.post("/form") { req ->
            HvHttpResponse.text(
                "${req.form("name") ?: ""}|${req.urlEncoded("a") ?: ""}|${req.cookie("sid") ?: ""}|${req.clientIp}",
            )
        }
        server.start()
        try {
            val baseUrl = "http://127.0.0.1:${server.port}"

            val ping = HvHttp.get("$baseUrl/ping")
            assertEquals(200, ping.status)
            assertEquals("pong", ping.bodyText)
            assertEquals("yes", ping.header("X-Middleware"))

            val redirected = HvHttpCall("GET", "$baseUrl/blocked").apply { redirect = false }.execute()
            assertEquals(302, redirected.status)
            assertEquals("/ping", redirected.header("Location"))
            val removedHeader = HvHttpCall("GET", "$baseUrl/echo-header")
                .header("X-Test", "1")
                .removeHeader("x-test")
                .execute()
            assertEquals("none", removedHeader.bodyText)

            val asyncResponse = HvHttp.get("$baseUrl/async")
            assertEquals(200, asyncResponse.status, "async response: ${asyncResponse.error} ${asyncResponse.bodyText}")
            assertEquals("async-ok", asyncResponse.bodyText)

            val streamResponse = HvHttp.get("$baseUrl/stream")
            assertEquals(
                200, streamResponse.status,
                "stream error=${streamResponse.error} msg=${streamResponse.statusMessage} body=${streamResponse.bodyText}",
            )
            assertEquals("stream-ok", streamResponse.bodyText)

            val chunkedResponse = HvHttp.get("$baseUrl/chunked")
            assertEquals(
                200, chunkedResponse.status,
                "chunked error=${chunkedResponse.error} msg=${chunkedResponse.statusMessage} body=${chunkedResponse.bodyText}",
            )
            assertEquals("chunk-ok", chunkedResponse.bodyText)

            val fileResponse = HvHttp.get("$baseUrl/file")
            assertEquals(200, fileResponse.status)
            assertEquals("file-body", fileResponse.bodyText)

            val fileHeadersResponse = HvHttp.get("$baseUrl/file-headers")
            assertEquals(200, fileHeadersResponse.status)
            assertEquals("file-body", fileHeadersResponse.bodyText)
            assertEquals("yes", fileHeadersResponse.header("X-File"))

            val paramsResponse = HvHttp.get("$baseUrl/params?x=a%3Db")
            assertEquals(200, paramsResponse.status)
            assertEquals("a=b", paramsResponse.bodyText)

            val rangeResponse = HvHttpCall("GET", "$baseUrl/range").apply {
                range = 5L..Long.MAX_VALUE
            }.execute()
            assertEquals(200, rangeResponse.status)
            assertEquals("bytes=5-", rangeResponse.bodyText)

            assertFailsWith<IllegalArgumentException> {
                HvHttpCall("GET", "$baseUrl/ping").header("X-Bad", "a\r\nX-Injected: 1")
            }
            assertFailsWith<IllegalArgumentException> {
                HvHttpResponse.redirect("http://example.com\r\nX-Injected: 1")
            }

            val staticResponse = HvHttp.get("$baseUrl/static/hello.txt")
            assertEquals(200, staticResponse.status)
            assertEquals("static-body", staticResponse.bodyText)

            val cookieResponse = HvHttp.get("$baseUrl/cookie")
            assertEquals(200, cookieResponse.status)
            assertEquals("abc", cookieResponse.cookie("sid")?.value)

            // Async client through HvHttpCall
            val asyncResult = AtomicReference<HvHttpResponse?>(null)
            val task = HvHttpCall("GET", "$baseUrl/ping").executeAsync { asyncResult.store(it) }
            assertTrue(waitUntil(3000) { asyncResult.load() != null }, "async HTTP call timed out (task=${task.requestId})")
            assertEquals("pong", asyncResult.load()?.bodyText)

            // Streaming client
            val chunks = StringBuilder()
            val finalResponse = AtomicReference<HvHttpResponse?>(null)
            HvHttpCall("GET", "$baseUrl/ping").streamAsync(
                onChunk = { data, _ -> chunks.append(data.decodeToString()) },
                onComplete = { finalResponse.store(it) },
            )
            assertTrue(waitUntil(3000) { finalResponse.load() != null }, "streaming HTTP call timed out")
            val final = finalResponse.load()
            assertEquals(
                "pong", final?.bodyText,
                "error=${final?.error} status=${final?.status} message=${final?.statusMessage} chunks=$chunks",
            )
            assertTrue(chunks.toString().contains("pong"), "chunks=$chunks")

            // Reusable client
            HvHttpClient().use { client ->
                client.setHeader("X-Client", "1")
                val first = client.send(HvHttpCall("GET", "$baseUrl/ping"))
                val second = client.send(HvHttpCall("GET", "$baseUrl/ping"))
                assertEquals("pong", first.bodyText)
                assertEquals("pong", second.bodyText)
                assertEquals(0, client.closeConnection())
            }

            // Multipart upload + form/cookie/client IP parsing
            val upload = HvHttp.uploadFile(
                url = "$baseUrl/form",
                filePath = "$base/file.txt",
                fieldName = "file",
                fields = mapOf("name" to "alice"),
                headers = mapOf("Cookie" to "sid=xyz"),
            )
            assertEquals(200, upload.status)
            assertEquals("alice||xyz|127.0.0.1", upload.bodyText)

            val saveResponse = HvHttp.uploadFile(
                url = "$baseUrl/save",
                filePath = "$base/file.txt",
                fieldName = "file",
                fileName = "../escaped.txt",
            )
            assertEquals(200, saveResponse.status)
            assertEquals("200", saveResponse.bodyText)
            assertTrue(HvFile.exists("$base/uploads/escaped.txt"))
            assertFalse(HvFile.exists("$base/escaped.txt"))

            // application/x-www-form-urlencoded parsing
            val form = HvHttp.post(
                "$baseUrl/form",
                "a=hello".encodeToByteArray(),
                headers = mapOf(
                    "Content-Type" to "application/x-www-form-urlencoded",
                    "Cookie" to "sid=abc",
                ),
            )
            assertEquals(200, form.status)
            assertEquals("|hello|abc|127.0.0.1", form.bodyText)

            // Range/redirect/retry options round-trip through HvHttpCall
            val optionsResponse = HvHttpCall("GET", "$baseUrl/file")
                .timeout(5)
                .execute()
            assertEquals("file-body", optionsResponse.bodyText)
            assertFalse(HvHttpCall("GET", "$baseUrl/does-not-exist").execute().isSuccessful)
        } finally {
            server.close()
            HvFile.remove("$base/file.txt")
            HvFile.remove("$base/static/hello.txt")
            HvFile.remove("$base/uploads/escaped.txt")
            HvFile.rmdirs("$base/static")
            HvFile.rmdirs("$base/uploads")
            HvFile.rmdirs(base)
        }
    }

    @Test
    fun websocketServerAndClient() {
        val server = HvHttpServer("127.0.0.1", 0)
        val serverReceived = AtomicReference<String?>(null)
        server.websocket(
            pingIntervalMs = 0,
            onMessage = { conn, data, _ ->
                serverReceived.store(data.decodeToString())
                conn.sendText("echo:" + data.decodeToString())
            },
        )
        server.start()
        val client = HvWebSocketClient()
        val clientReceived = AtomicReference<String?>(null)
        val clientMessageType = AtomicReference<Int>(0)
        client.onOpen = { client.sendText("hello-ws") }
        client.onMessage = { data, opcode ->
            clientReceived.store(data.decodeToString())
            clientMessageType.store(opcode)
        }
        try {
            assertEquals(0, client.open("ws://127.0.0.1:${server.port}/ws"))
            assertTrue(waitUntil(4000) { clientReceived.load() != null }, "websocket message timed out")
            assertEquals("hello-ws", serverReceived.load())
            assertEquals("echo:hello-ws", clientReceived.load())
            assertEquals(HvWebSocketClient.OPCODE_TEXT, clientMessageType.load())
        } finally {
            client.close()
            server.close()
        }
    }

    @Test
    fun tcpServerCloseNotifiesConnections() {
        HvLoop().use { loop ->
            val closed = AtomicBoolean(false)
            var server: HvTcpServer? = null
            server = loop.tcpServer("127.0.0.1", 0) { conn ->
                conn.onClose = {
                    closed.store(true)
                    loop.stop()
                }
                loop.post { server?.close() }
            }
            val activeServer = server
            val client = loop.tcpClient(
                "127.0.0.1",
                activeServer.port,
                timeoutMs = 2000,
                onConnect = {},
                onConnectFailed = { loop.stop() },
            )
            loop.setTimeout(3000) { loop.stop() }
            loop.run()
            assertTrue(closed.load(), "accepted connection did not receive onClose when server closed")
            client.close()
        }
    }

    @Test
    fun tcpUpstreamProxy() {
        HvLoop().use { loop ->
            val echo = loop.tcpServer("127.0.0.1", 0) { conn ->
                conn.onRead = { data -> conn.write(data) }
            }
            val proxyClosed = AtomicBoolean(false)
            val proxy = loop.tcpServer("127.0.0.1", 0) { conn ->
                conn.onClose = {
                    proxyClosed.store(true)
                    loop.stop()
                }
                conn.setupTcpUpstream("127.0.0.1", echo.port)
            }
            val received = AtomicReference<String?>(null)
            val client = loop.tcpClient(
                "127.0.0.1",
                proxy.port,
                timeoutMs = 2000,
                onConnect = { conn ->
                    conn.onRead = { data ->
                        received.store(data.decodeToString())
                        conn.close()
                    }
                    // Write synchronously on the loop thread; the server must not
                    // drop bytes that arrive before the upstream connect completes.
                    HvPlatform.tcpWrite(conn.handle, "via-proxy".encodeToByteArray())
                },
                onConnectFailed = { loop.stop() },
            )
            loop.setTimeout(3000) { loop.stop() }
            loop.run()
            assertEquals("via-proxy", received.load())
            assertTrue(proxyClosed.load(), "proxy connection close event not delivered")
            client.close()
            proxy.close()
            echo.close()
        }
    }

    @Test
    fun udpUpstreamProxy() {
        HvLoop().use { loop ->
            val echo = loop.udpServer("127.0.0.1", 0) { socket, data, _ -> socket.send(data) }
            val proxy = loop.udpServer("127.0.0.1", 0) { _, _, _ -> }
            assertTrue(proxy.setupUpstream("127.0.0.1", echo.port))
            val received = AtomicReference<String?>(null)
            val client = loop.udpClient("127.0.0.1", proxy.port) { _, data, _ ->
                received.store(data.decodeToString())
                loop.stop()
            }
            loop.post { client.send("udp-via-proxy".encodeToByteArray()) }
            loop.setTimeout(3000) { loop.stop() }
            loop.run()
            assertEquals("udp-via-proxy", received.load())
            client.close()
            proxy.close()
            echo.close()
        }
    }

    @Test
    fun udpKcpEcho() {
        HvLoop().use { loop ->
            val config = HvKcpConfig(conv = 0x12345678, nodelay = 1, interval = 10, fastResend = 2, noCwnd = 1)
            val received = AtomicReference<String?>(null)
            val server = loop.udpServer("127.0.0.1", 0, kcp = config) { socket, data, _ ->
                socket.send(data)
            }
            val client = loop.udpClient("127.0.0.1", server.port, kcp = config) { _, data, _ ->
                received.store(data.decodeToString())
                loop.stop()
            }
            loop.post { client.send("kcp-hello".encodeToByteArray()) }
            loop.setTimeout(3000) { loop.stop() }
            loop.run()
            assertEquals("kcp-hello", received.load())
            client.close()
            server.close()
        }
    }

    @Test
    fun httpReverseProxyAndCors() {
        val backend = HvHttpServer("127.0.0.1", 0)
        backend.get("/hello") { HvHttpResponse.text("backend-ok") }
        backend.start()
        val proxy = HvHttpServer("127.0.0.1", 0)
        proxy.reverseProxy("/api/", "http://127.0.0.1:${backend.port}/")
        proxy.allowCors()
        proxy.get("/cors") { HvHttpResponse.text("cors-ok") }
        proxy.start()
        try {
            val response = HvHttp.get("http://127.0.0.1:${proxy.port}/api/hello")
            assertEquals(
                200, response.status,
                "reverse proxy error=${response.error} msg=${response.statusMessage} body=${response.bodyText}",
            )
            assertEquals("backend-ok", response.bodyText)
            val cors = HvHttp.get(
                "http://127.0.0.1:${proxy.port}/cors",
                headers = mapOf("Origin" to "http://example.com"),
            )
            assertEquals(200, cors.status, "cors error=${cors.error} ${cors.statusMessage}")
            assertEquals("cors-ok", cors.bodyText)
            assertEquals("http://example.com", cors.header("Access-Control-Allow-Origin"))
        } finally {
            proxy.close()
            backend.close()
        }
    }

    @Test
    fun http2PriorKnowledge() {
        val server = HvHttpServer("127.0.0.1", 0)
        server.httpVersion = 2
        server.get("/ping") { HvHttpResponse.text("h2-pong") }
        server.start()
        try {
            val response = HvHttpCall("GET", "http://127.0.0.1:${server.port}/ping").apply {
                httpVersion = 2
            }.execute()
            assertEquals(200, response.status, "http2 failed: error=${response.error} ${response.statusMessage}")
            assertEquals("h2-pong", response.bodyText)
        } finally {
            server.close()
        }
    }

    @Test
    fun protocolHelpers() {
        val encoded = assertNotNull(HvDns.encodeName("www.example.com"))
        assertEquals("www.example.com", HvDns.decodeName(encoded))
        assertEquals(null, HvDns.encodeName(""))
        assertEquals(null, HvDns.encodeName("a".repeat(300)))
        assertEquals(null, HvDns.encodeName("a..b"))
        assertEquals(null, HvDns.decodeName(ByteArray(300) { 'a'.code.toByte() }))
        assertEquals(null, HvDns.decodeName(byteArrayOf(3, 'a'.code.toByte(), 'b'.code.toByte())))
        assertEquals(emptyList(), HvDns.lookup("a".repeat(300)))
        HvFtpClient().close()
        assertEquals(9, HvMqttType.SUBACK)
        HvMqttClient().use { mqtt ->
            mqtt.setProtocolVersion(3)
            mqtt.setCleanSession(false)
        }
    }

    companion object {
        private val TEST_CERT = """
-----BEGIN CERTIFICATE-----
MIICpDCCAYwCCQC1ZqJILy2IpjANBgkqhkiG9w0BAQsFADAUMRIwEAYDVQQDDAls
b2NhbGhvc3QwHhcNMjYxMjMxMDYyMTQ5WhcNMzYxMjI4MDYyMTQ5WjAUMRIwEAYD
VQQDDAlsb2NhbGhvc3QwggEiMA0GCSqGSIb3DQEBAQUAA4IBDwAwggEKAoIBAQDb
SBVQfNYSus2nHr1jLY1XB7hUAFGgeTijzx33J4SQn57eAfyJxmUDGfy4yyZCeTDZ
PY1Pg9OJlBaJAYYcUyZadGW/BwZzKO4VXUOHTWhAg7WkpE2RBMVIDX05Nf1FPASZ
PMZNzipaNpWzG0OULx8sxkJCHyw6JSDLdCClyRJ26aTHLGaz6lfKzW1Q0E1FuMdJ
HxTDFOuBTaGtwCYTQHsNpHMCGr5pIzj5LY8MS2oyXf/ZNtliRGkAVb5cnGAcGn9Q
rdk43SVpsv9bJ3nn+bbkAn/l2OMMGDGbOjEtdu16kASISrzwWnTHu2+N+RC2Zpuy
vhNOgacQuX1VRIc2oJphAgMBAAEwDQYJKoZIhvcNAQELBQADggEBAJhsODybHQ3j
6HlZLwOpb/zy/Td0t6AGhG+/CCFseIJ2GZVkUsw7KhkR6jemNp1ska1rqAZQl8Ls
tUg5882i3NOo0ZDhBY5mfLq7LmJU+6RbF0Wa+SlH18agv+WstBSi8GN9uuzpjoqE
Lf53F3f0NXXUduZRJZwzOJrRy2aJfJXgBaYuZHaFknZy1Ets9OXoL1hnOvR56SRs
FlvHWPTxGEulp8wct4zeijzdab0TpbXxsVhPXq7vo6egpjpm1wYxZaYDAc0daOQH
cJjv3ISaQMoMvfYobESVzvA/q09AOTw2J7mUST0kxiaa31COam6PFe6AuP2M6Sq9
xgK90b4YTrE=
-----END CERTIFICATE-----
""".trimIndent() + "\n"

        private val TEST_KEY = """
-----BEGIN PRIVATE KEY-----
MIIEvgIBADANBgkqhkiG9w0BAQEFAASCBKgwggSkAgEAAoIBAQDbSBVQfNYSus2n
Hr1jLY1XB7hUAFGgeTijzx33J4SQn57eAfyJxmUDGfy4yyZCeTDZPY1Pg9OJlBaJ
AYYcUyZadGW/BwZzKO4VXUOHTWhAg7WkpE2RBMVIDX05Nf1FPASZPMZNzipaNpWz
G0OULx8sxkJCHyw6JSDLdCClyRJ26aTHLGaz6lfKzW1Q0E1FuMdJHxTDFOuBTaGt
wCYTQHsNpHMCGr5pIzj5LY8MS2oyXf/ZNtliRGkAVb5cnGAcGn9Qrdk43SVpsv9b
J3nn+bbkAn/l2OMMGDGbOjEtdu16kASISrzwWnTHu2+N+RC2ZpuyvhNOgacQuX1V
RIc2oJphAgMBAAECggEBANenk7a9nzd6WejC1ZUlZnyyDfkm+yAsN6T6e8jnJ3uo
T/Cc2YWSBSPAugfvWuhDEeSEoWYTCsaiSmthgUh4Ch8pnCr7uL8nAMcoGtKFMUNJ
hSmvoM0/eNn80iuiyjv947Pkzk4UtRhV2HH2HUct9KXvMZif2boxa4hL5BPHpQ4l
tT5J5mkURQGgx8d7V+0+lEagMlSW4EKu/NNDdZOYolq1qh+GRUGJAQfPTMFXHwAR
4Xc+toau0wvpq0f9QapKONz59EZjBa446FlU235qJh99TfscpGDpPxWN40H7Zh0s
0ubWjIHxt0Tv/umjAf3awwbKocMrbgcmNdjYkFd9bxUCgYEA/GuC1eIi3BqT1on0
qXxFkrnnHptnUZ+Ta9Xlwi1DxJuY7xnhggA6IUM2VcQuFcZqdHmxiqCmrhFj2uBI
AP6SdAZT4ap8vDsy9gMtY8Xr5l0PwKQR5kCvGPzamZH4RQaz+oj504uykYPF+R7M
9h/sJCVcB5kU4mej+Qrmz/5uT3cCgYEA3mRAw8NQnLkUQnLZHbOeV4bxewgFeMQS
gd89WrkdrPGAs9TGkYg2QJD9eCNjFCbeaW/UHmSe928nj1i5NAayjv5RfnW95Zqe
2R66siK/Gf8es7ygEakhc4gtudZvWJRis5st1aepIEp4v/24Ob1nYvOuJx+Zv8C+
Xp7zIiN1yucCgYB5Qzzre2O70ZjMLCI5edYCkwSRE58i+0JbP7rM+engfc+OriRD
y9AhQqTLtx9cnqFtqzi7nEn2vav27mAo+iNpUdDiTID3/IiS3xvjHqYhWPvEVA21
S8XSf0aVGCbpIjs8VKmQE0CJ34AwGbflVZigFMKNc+EwkxGXBsGzkkt0KQKBgQDV
ChrUrb0CdXYH9bcxccjkthuMLXH4b3P/P5ip2R2pd6xAGTujXGYEUiDOPrACNP3o
6Ty9ZMy34Z52/ppkUWop+0ycJTSlyAoVmg9k6E5DHBcQPUjlwiyOXUzYcqg1pegr
gCNXQgaNLWohGW+quFta+m7Bgc8qVvzG7eOht3B2zwKBgE9ra6pMD7LJ05emc/5U
zDM0fMPC5UT7AfyxrOu3AKDH8gwG7s9Ca154IzF208La+/kMxuhDmWgnS3NaKrAz
mDFJKNeEmm56JkPA9MyakPANJ01X3YRaK6hT7acc06kxIhcPUf2y5DzxHFRbdI8a
L9udNZV90kaQtEYAq7kiv+Zk
-----END PRIVATE KEY-----
""".trimIndent() + "\n"
    }
}
