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

/** DNS helpers (`protocol/dns.h`): raw A-record lookup plus name encoding. */
object HvDns {
    /**
     * Resolves A records for [domain] via [nameserver] (default `8.8.8.8`).
     * Returns dotted IPv4 addresses; empty on failure.
     */
    fun lookup(domain: String, nameserver: String = "8.8.8.8"): List<String> =
        HvRaw.callString(HvOp.DNS_LOOKUP, s1 = domain, s2 = nameserver)
            .lines().filter { it.isNotEmpty() }

    /** Encodes `www.example.com` as DNS wire format (`3www7example3com`). */
    fun encodeName(domain: String): ByteArray? =
        HvRaw.callBytes(HvOp.DNS_NAME_ENCODE, s1 = domain)?.takeIf { it.isNotEmpty() }

    /** Decodes DNS wire-format name bytes back to text. */
    fun decodeName(data: ByteArray): String? =
        HvRaw.callBytes(HvOp.DNS_NAME_DECODE, data = data)?.takeIf { it.isNotEmpty() }?.decodeToString()
}

/** Blocking FTP client (`protocol/ftp.h`). */
class HvFtpClient : AutoCloseable {
    private var handle = HvRaw.call(HvOp.FTP_NEW)

    init {
        if (handle == 0L) throw HvException(-1, "failed to allocate FTP handle")
    }

    fun connect(host: String, port: Int = 21): Int =
        HvRaw.call(HvOp.FTP_CONNECT, h = handle, a = port.toLong(), s1 = host).toInt()

    fun login(username: String, password: String): Int =
        HvRaw.call(HvOp.FTP_LOGIN, h = handle, s1 = username, s2 = password).toInt()

    fun quit(): Int = HvRaw.call(HvOp.FTP_QUIT, h = handle).toInt()

    /** Sends an FTP command (`ftp_exec`), e.g. `"PWD"`, `"CWD"`, `"MKD"`. */
    fun exec(command: String, param: String? = null): Int =
        HvRaw.call(HvOp.FTP_EXEC, h = handle, s1 = command, s2 = param).toInt()

    fun upload(localPath: String, remotePath: String): Int =
        HvRaw.call(HvOp.FTP_UPLOAD, h = handle, s1 = localPath, s2 = remotePath).toInt()

    fun download(remotePath: String, localPath: String): Int =
        HvRaw.call(HvOp.FTP_DOWNLOAD, h = handle, s1 = remotePath, s2 = localPath).toInt()

    /**
     * Downloads [remotePath] and delivers chunks to [onChunk] synchronously on
     * the calling thread (`ftp_download_with_cb`). Returns 0 on success or the
     * FTP/libhv error code.
     */
    fun downloadWithCallback(remotePath: String, onChunk: (ByteArray) -> Unit): Int {
        val eventId = HvEvents.nextId()
        HvEvents.register(eventId) { ev ->
            if (ev.kind == HV_EVENT_FTP_CHUNK && ev.id == eventId) {
                ev.data?.let(onChunk)
            }
        }
        return try {
            HvRaw.call(HvOp.FTP_DOWNLOAD_CB, h = handle, a = eventId, s1 = remotePath).toInt()
        } finally {
            HvEvents.unregister(eventId)
        }
    }

    override fun close() {
        val h = handle
        if (h != 0L) {
            handle = 0L
            HvRaw.call(HvOp.FTP_FREE, h = h)
        }
    }
}

/** Simple SMTP sender (`protocol/smtp.c`). */
object HvSmtp {
    /**
     * Sends a plain-text mail through [server] (AUTH PLAIN with [username] /
     * [password], then MAIL FROM / RCPT TO / DATA). Returns 0 on success or the
     * SMTP status / libhv error code.
     */
    fun sendMail(
        server: String,
        username: String,
        password: String,
        from: String,
        to: String,
        subject: String,
        body: String,
    ): Int = HvRaw.call(
        HvOp.SENDMAIL,
        s1 = listOf(server, username, password, from, to, subject, body).joinToString("\u001f"),
    ).toInt()
}
