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

package cn.enaium.hv.samples

import cn.enaium.hv.Hv
import cn.enaium.hv.HvHttp
import cn.enaium.hv.HvHttpResponse
import cn.enaium.hv.HvLoop
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Port of libhv `examples/http_client_test.cpp`.
 *
 * Exercises the sync client (`test_http_sync_client`), the async client
 * (`test_http_async_client`), the `requests::*` helpers (GET `/ping`, JSON
 * POST, multipart form upload to `/echo`) and `axios`-style JSON POST.
 * `https://` requests are omitted from the fixed demo URLs; HTTPS works through
 * `HvHttpOptions.sslContext` / `HvHttpCall.sslContext` with a CA-backed
 * `HvTls.createContext`.
 *
 * Run against [HttpServerTest] (`http-server`) or any compatible server:
 * `http-client [baseUrl] [reqCnt]`.
 */
object HttpClientTest {
    private fun printResponse(name: String, response: HvHttpResponse, log: (String) -> Unit) {
        if (response.error != 0) {
            log("[$name] request failed: ${response.error} (${Hv.strerror(response.error)})")
            return
        }
        log("[$name] ${response.status} ${response.statusMessage}")
        log("[$name] ${response.bodyText}")
    }

    // static void test_http_async_client(HttpClient* cli, int* resp_cnt)
    private fun testHttpAsyncClient(baseUrl: String, log: (String) -> Unit) {
        val result = AtomicReference<HvHttpResponse?>(null)
        val submitted = HvHttp.postAsync(
            url = "$baseUrl/echo",
            body = "This is an async request.".encodeToByteArray(),
            headers = mapOf(
                "Connection" to "keep-alive",
                "Content-Type" to "text/plain; charset=utf-8",
            ),
            timeoutSec = 10,
            onResponse = { response -> result.store(response) },
        )
        if (!submitted) {
            log("[async POST /echo] request failed!")
            return
        }
        HvLoop().use { loop ->
            var waitedMs = 0
            loop.setInterval(10) {
                waitedMs += 10
                if (result.load() != null || waitedMs >= 10_000) loop.stop()
            }
            loop.run()
        }
        val response = result.load()
        if (response == null) {
            log("[async POST /echo] request failed!")
        } else {
            printResponse("async POST /echo", response, log)
        }
    }

    // static void test_http_sync_client(HttpClient* cli)
    private fun testHttpSyncClient(baseUrl: String, log: (String) -> Unit) {
        val response = HvHttp.post(
            url = "$baseUrl/echo",
            body = "This is a sync request.".encodeToByteArray(),
            headers = mapOf("Connection" to "keep-alive"),
            timeoutSec = 10,
        )
        printResponse("sync POST /echo", response, log)
    }

    // static void test_requests()
    private fun testRequests(baseUrl: String, log: (String) -> Unit) {
        // requests::get("http://.../ping")
        printResponse("requests GET /ping", HvHttp.get("$baseUrl/ping", timeoutSec = 10), log)

        // Content-Type: application/json
        printResponse(
            "requests POST /echo (json)",
            HvHttp.postJson(
                "$baseUrl/echo",
                """{"user":"admin","pswd":"123456"}""",
                timeoutSec = 10,
            ),
            log,
        )

        // Content-Type: multipart/form-data (requests::uploadFormFile)
        val boundary = "----libhv-kmp-avatar-boundary"
        val body = buildString {
            append("--$boundary\r\n")
            append("Content-Disposition: form-data; name=\"user\"\r\n\r\nadmin\r\n")
            append("--$boundary\r\n")
            append("Content-Disposition: form-data; name=\"pswd\"\r\n\r\n123456\r\n")
            append("--$boundary\r\n")
            append("Content-Disposition: form-data; name=\"avatar\"; filename=\"avatar.jpg\"\r\n")
            append("Content-Type: image/jpeg\r\n\r\n")
            append("(binary avatar placeholder)\r\n")
            append("--$boundary--\r\n")
        }
        printResponse(
            "requests POST /echo (multipart)",
            HvHttp.post(
                "$baseUrl/echo",
                body.encodeToByteArray(),
                mapOf("Content-Type" to "multipart/form-data; boundary=$boundary"),
                timeoutSec = 10,
            ),
            log,
        )
    }

    // static void test_axios()
    private fun testAxios(baseUrl: String, log: (String) -> Unit) {
        val response = HvHttp.postJson(
            "$baseUrl/echo?page_no=1&page_size=10",
            """{"app_id":"123456","app_secret":"abcdefg"}""",
            timeoutSec = 10,
        )
        printResponse("axios POST /echo", response, log)
    }

    fun run(
        baseUrl: String = "http://127.0.0.1:8080",
        reqCnt: Int = 1,
        log: (String) -> Unit = ::println,
    ) {
        repeat(reqCnt.coerceAtLeast(1)) {
            testHttpAsyncClient(baseUrl, log)
            testHttpSyncClient(baseUrl, log)
            testRequests(baseUrl, log)
            testAxios(baseUrl, log)
        }
        log("finished!")
    }
}
