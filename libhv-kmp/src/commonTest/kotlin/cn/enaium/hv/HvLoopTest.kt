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
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HvLoopTest {

    @Test
    fun postRunsBeforeTimeout() {
        val events = mutableListOf<String>()
        HvLoop().use { loop ->
            loop.post { events += "post" }
            loop.setTimeout(20) {
                events += "timeout"
                loop.stop()
            }
            loop.setTimeout(3000) {
                events += "watchdog"
                loop.stop()
            }
            loop.run()
        }
        assertEquals(listOf("post", "timeout"), events)
    }

    @Test
    fun intervalFiresAndCancels() {
        HvLoop().use { loop ->
            var count = 0
            var timedOut = false
            var timer: HvTimer? = null
            timer = loop.setInterval(10) {
                count++
                if (count == 3) {
                    timer?.cancel()
                    loop.stop()
                }
            }
            loop.setTimeout(3000) {
                timedOut = true
                loop.stop()
            }
            loop.run()
            assertFalse(timedOut, "interval test hit the watchdog")
            assertEquals(3, count)
        }
    }

    @Test
    fun backgroundLoopRunsPostedTask() {
        HvLoop().use { loop ->
            val ran = AtomicBoolean(false)
            loop.start()
            loop.post {
                ran.store(true)
                loop.stop()
            }
            val deadline = Hv.hrtimeUs() + 3_000_000
            while (!ran.load() && Hv.hrtimeUs() < deadline) {
                Hv.sleep(5)
            }
            assertTrue(ran.load(), "posted task did not run on the background loop")
        }
    }

    @Test
    fun tcpEcho() {
        HvLoop().use { loop ->
            val server = loop.tcpServer("127.0.0.1", 0) { conn ->
                conn.onRead = { data -> conn.write(data) }
            }
            val received = StringBuilder()
            val failed = AtomicBoolean(false)
            val serverPort = server.port
            assertTrue(serverPort > 0, "TCP server did not bind an ephemeral port")

            val client = loop.tcpClient(
                "127.0.0.1",
                serverPort,
                timeoutMs = 3000,
                onConnect = { conn ->
                    conn.onRead = { data ->
                        received.append(data.decodeToString())
                        loop.stop()
                    }
                    conn.write("hello tcp")
                },
                onConnectFailed = { error ->
                    failed.store(true)
                    println("connect failed: $error ${Hv.strerror(error)}")
                    loop.stop()
                },
            )
            loop.setTimeout(3000) {
                failed.store(true)
                loop.stop()
            }
            loop.run()

            assertFalse(failed.load(), "TCP echo timed out or failed to connect")
            assertEquals("hello tcp", received.toString())

            client.close()
            server.close()
        }
    }

    @Test
    fun tcpConnectFailureReportsError() {
        HvLoop().use { loop ->
            // Bind a listener to reserve a port, then close it so the port is
            // almost certainly refused.
            val probe = loop.tcpServer("127.0.0.1", 0) { }
            val port = probe.port
            probe.close()

            var failedError = 0
            var connected = false
            loop.setTimeout(3000) { loop.stop() }
            loop.post {
                // Give the close a moment to take effect in the loop before connecting.
                loop.setTimeout(30) {
                    loop.tcpClient(
                        "127.0.0.1",
                        port,
                        timeoutMs = 500,
                        onConnect = {
                            connected = true
                            failedError = -1
                            loop.stop()
                        },
                        onConnectFailed = { error ->
                            failedError = error
                            loop.stop()
                        },
                    )
                }
            }
            loop.run()
            assertFalse(connected, "unexpectedly connected to a closed port")
            assertTrue(failedError != 0, "expected a connect error code, got $failedError")
        }
    }

    @Test
    fun udpEcho() {
        HvLoop().use { loop ->
            val received = StringBuilder()
            val failed = AtomicBoolean(false)
            val server = loop.udpServer("127.0.0.1", 0) { socket, data, _ ->
                socket.send(data)
            }
            assertTrue(server.port > 0, "UDP server did not bind an ephemeral port")
            val client = loop.udpClient("127.0.0.1", server.port) { _, data, _ ->
                received.append(data.decodeToString())
                loop.stop()
            }
            loop.post { client.send("hello udp".encodeToByteArray()) }
            loop.setTimeout(3000) {
                failed.store(true)
                loop.stop()
            }
            loop.run()

            assertFalse(failed.load(), "UDP echo timed out")
            assertEquals("hello udp", received.toString())

            client.close()
            server.close()
        }
    }

}
