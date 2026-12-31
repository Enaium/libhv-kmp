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

/**
 * Utility functions from libhv's `hbase` (version, encoding, hashing, size and
 * time parsing, random strings).
 */
object Utils {
    fun run(log: (String) -> Unit = ::println) {
        log("libhv version: ${Hv.version()} (${Hv.versionCode()})")
        log("base64('hello') = ${Hv.base64Encode("hello".encodeToByteArray())}")
        log("md5('hello') = ${Hv.md5("hello".encodeToByteArray())}")
        log("sha1('hello') = ${Hv.sha1("hello".encodeToByteArray())}")
        log("parseSize('1M5B') = ${Hv.parseSize("1M5B")}")
        log("parseTime('1h30m') = ${Hv.parseTime("1h30m")}s")
        log("randomString(16) = ${Hv.randomString(16)}")
    }
}
