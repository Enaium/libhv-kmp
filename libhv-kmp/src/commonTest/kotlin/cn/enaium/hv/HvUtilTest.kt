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

package cn.enaium.hv

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HvUtilTest {

    @Test
    fun versionAndErrors() {
        assertEquals("1.3.4", Hv.version())
        assertTrue(Hv.versionCode() != 0)
        assertEquals("OK", Hv.strerror(0))
        assertTrue(Hv.strerror(-1011).isNotBlank())
    }

    @Test
    fun base64RoundTrip() {
        assertEquals("aGVsbG8=", Hv.base64Encode("hello".encodeToByteArray()))
        assertContentEquals("hello".encodeToByteArray(), Hv.base64Decode("aGVsbG8="))

        // Empty input must not underflow inside libhv's encoder.
        assertEquals("", Hv.base64Encode(ByteArray(0)))
        assertContentEquals(ByteArray(0), Hv.base64Decode(""))

        // Binary payload with NUL and high bytes.
        val binary = ByteArray(256) { it.toByte() }
        val encoded = Hv.base64Encode(binary)
        assertContentEquals(binary, Hv.base64Decode(encoded))

        // Unicode text survives as UTF-8 through base64.
        val text = "你好 libhv 🚀"
        assertContentEquals(text.encodeToByteArray(), Hv.base64Decode(Hv.base64Encode(text.encodeToByteArray())))

        assertNull(Hv.base64Decode("not base64!!"))
    }

    @Test
    fun hashes() {
        assertEquals("d41d8cd98f00b204e9800998ecf8427e", Hv.md5(ByteArray(0)))
        assertEquals("5d41402abc4b2a76b9719d911017c592", Hv.md5("hello".encodeToByteArray()))
        assertEquals("aaf4c61ddcc5e8a2dabede0f3b482cd9aea9434d", Hv.sha1("hello".encodeToByteArray()))
    }

    @Test
    fun parsingAndRandom() {
        assertEquals(1024, Hv.parseSize("1K"))
        assertEquals(1024L * 1024 + 5, Hv.parseSize("1M5B"))
        assertEquals(60, Hv.parseTime("1m"))
        assertEquals(3600, Hv.parseTime("1h"))

        repeat(32) {
            val value = Hv.rand(10, 20)
            assertTrue(value in 10..20, "rand out of range: $value")
        }
        assertFailsWith<IllegalArgumentException> { Hv.rand(5, 5) }

        val text = Hv.randomString(24)
        assertEquals(24, text.length)
        assertTrue(text.all { it.isLetterOrDigit() })
    }

    @Test
    fun timeHelpers() {
        val before = Hv.hrtimeUs()
        Hv.sleep(20)
        val after = Hv.hrtimeUs()
        assertTrue(after - before >= 10_000, "sleep(20) returned too early: ${after - before}us")
        assertNotNull(Hv.tickMs())
        HvLoop().use { loop ->
            loop.updateTime()
            assertTrue(loop.nowSeconds() > 0)
            assertTrue(loop.nowMs() > 0)
            loop.processEvents(0)
        }
    }

    @Test
    fun loggingConfiguration() {
        // Default is silent (no libhv.*.log files in the working directory);
        // the setters configure the logger without emitting anything at SILENT.
        Hv.setLogLevel(HvLogLevel.SILENT)
        Hv.setLogFile("libhv-kmp-test-log")
        Hv.setLogFile(null)
    }
}
