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

@file:OptIn(ExperimentalForeignApi::class)

package cn.enaium.hv

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.cstr
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import libhv.hv_kmp_call_bytes
import libhv.hv_kmp_call_long
import libhv.hv_kmp_call_string

internal actual object HvRaw {
    actual fun call(
        op: Int,
        h: Long,
        a: Long,
        b: Long,
        c: Long,
        d: Long,
        s1: String?,
        s2: String?,
        data: ByteArray?,
    ): Long {
        val bytesLen = data?.size ?: 0
        // Hot paths (TCP write fast path, options, etc.) pass no strings; skip
        // the per-call memScoped arena and go straight to the C function.
        if (s1 == null && s2 == null) {
            return if (data != null && bytesLen > 0) {
                data.usePinned { pinned ->
                    hv_kmp_call_long(op, h, a, b, c, d, null, null, pinned.addressOf(0), bytesLen)
                }
            } else {
                hv_kmp_call_long(op, h, a, b, c, d, null, null, null, 0)
            }
        }
        return memScoped {
            if (data != null && bytesLen > 0) {
                data.usePinned { pinned ->
                    hv_kmp_call_long(
                        op, h, a, b, c, d,
                        s1?.cstr?.ptr, s2?.cstr?.ptr, pinned.addressOf(0), bytesLen,
                    )
                }
            } else {
                hv_kmp_call_long(op, h, a, b, c, d, s1?.cstr?.ptr, s2?.cstr?.ptr, null, 0)
            }
        }
    }

    actual fun callString(
        op: Int,
        h: Long,
        a: Long,
        b: Long,
        c: Long,
        d: Long,
        s1: String?,
        s2: String?,
        data: ByteArray?,
    ): String = memScoped {
        val bytesLen = data?.size ?: 0
        val ptr = if (data != null && bytesLen > 0) {
            data.usePinned { pinned ->
                hv_kmp_call_string(
                    op, h, a, b, c, d,
                    s1?.cstr?.ptr, s2?.cstr?.ptr, pinned.addressOf(0), bytesLen,
                )
            }
        } else {
            hv_kmp_call_string(op, h, a, b, c, d, s1?.cstr?.ptr, s2?.cstr?.ptr, null, 0)
        }
        ptr?.toKString() ?: ""
    }

    actual fun callBytes(
        op: Int,
        h: Long,
        a: Long,
        b: Long,
        c: Long,
        d: Long,
        s1: String?,
        s2: String?,
        data: ByteArray?,
    ): ByteArray? = memScoped {
        val outLen = alloc<IntVar>()
        outLen.value = 0
        val bytesLen = data?.size ?: 0
        val ptr: COpaquePointer? = if (data != null && bytesLen > 0) {
            data.usePinned { pinned ->
                hv_kmp_call_bytes(
                    op, h, a, b, c, d,
                    s1?.cstr?.ptr, s2?.cstr?.ptr, pinned.addressOf(0), bytesLen, outLen.ptr,
                )
            }
        } else {
            hv_kmp_call_bytes(op, h, a, b, c, d, s1?.cstr?.ptr, s2?.cstr?.ptr, null, 0, outLen.ptr)
        }
        val len = outLen.value
        when {
            ptr == null -> null
            len <= 0 -> ByteArray(0)
            else -> ptr.reinterpret<ByteVar>().readBytes(len)
        }
    }
}
