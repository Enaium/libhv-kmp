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

/**
 * A libhv `hssl_ctx_t` wrapper built with [HvTls.createContext].
 *
 * Pass it to [HvLoop.tcpServer], [HvLoop.tcpClient], [HvHttpCall],
 * [HvHttpClient], [HvHttpServer.enableSsl] or [HvMqttClient.setSslContext].
 * Keep the context open while any connection/server built with it is alive.
 */
class HvTlsContext internal constructor(
    internal var rawHandle: Long,
    val backend: String,
    internal val certFile: String? = null,
    internal val keyFile: String? = null,
    internal val caFile: String? = null,
    internal val caPath: String? = null,
    internal val verifyPeer: Boolean = true,
) : AutoCloseable {

    val handle: Long
        get() = rawHandle

    val isOpen: Boolean
        get() = rawHandle != 0L

    override fun close() {
        val h = rawHandle
        if (h != 0L) {
            rawHandle = 0L
            HvRaw.call(HvOp.SSL_CTX_FREE, h = h)
        }
    }
}

/**
 * TLS/SSL configuration (`hssl.h`).
 *
 * This binding uses the mbedTLS 2.28.8 git submodule on every platform, so
 * [backend] is `mbedtls` everywhere. Check [backend] / [isAvailable].
 */
object HvTls {
    /** Backend name: `appletls`, `wintls`, `mbedtls`, `openssl`, `gnutls` or `nossl`. */
    val backend: String
        get() = HvRaw.callString(HvOp.SSL_BACKEND)

    val isAvailable: Boolean
        get() = backend != "nossl"

    /**
     * Creates a TLS context. Server contexts need [certFile] and [keyFile];
     * client contexts can set [caFile]/[caPath] and [verifyPeer].
     *
     * When [verifyPeer] is null (default), client contexts verify the peer
     * (supply [caFile]/[caPath] for a trust anchor); server contexts default to
     * not requiring client certificates. Pass `false` explicitly to opt out of
     * certificate verification.
     */
    fun createContext(
        certFile: String? = null,
        keyFile: String? = null,
        caFile: String? = null,
        caPath: String? = null,
        verifyPeer: Boolean? = null,
        serverSide: Boolean = false,
    ): HvTlsContext {
        val verify = verifyPeer ?: !serverSide
        val options = listOf(certFile ?: "", keyFile ?: "", caFile ?: "", caPath ?: "").joinToString("\n")
        val handle = HvRaw.call(
            HvOp.SSL_CTX_NEW,
            a = if (verify) 1L else 0L,
            b = if (serverSide) 0L else 1L,
            s1 = options,
        )
        if (handle == 0L) throw HvException(-1, "failed to create TLS context (backend=$backend)")
        return HvTlsContext(handle, backend, certFile, keyFile, caFile, caPath, verify)
    }

    /**
     * Default context used by libhv for TLS connections created without an
     * explicit context. Retains the context here so it is not collected; do not
     * close it while installed.
     */
    var defaultClientContext: HvTlsContext? = null
        set(value) {
            field = value
            HvRaw.call(HvOp.SSL_SET_DEFAULT_CTX, h = value?.handle ?: 0L)
        }
}
