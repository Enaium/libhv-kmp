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

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** An error reported by the native library or by a wrapper operation. */
class HvException(val code: Int, message: String) : Exception(message)

/** libhv log levels, matching `log_level_e` in `base/hlog.h`. */
enum class HvLogLevel(val value: Int) {
    VERBOSE(0),
    DEBUG(1),
    INFO(2),
    WARN(3),
    ERROR(4),
    FATAL(5),
    SILENT(6),
}

/**
 * libhv library information, logging, time and hashing/encoding helpers.
 *
 * Everything in this object maps to a libhv C utility function and is safe to
 * call from any thread.
 */
object Hv {

    /** The pinned libhv release, e.g. `1.3.4`. */
    fun version(): String = HvPlatform.version()

    /** The numeric encoding of [version] produced by `version_atoi`. */
    fun versionCode(): Int = HvPlatform.versionCode()

    /** Human-readable message for a libhv error code. */
    fun strerror(code: Int): String = HvPlatform.strerror(code)

    /**
     * Sets the default logger's level. libhv's default logger only emits
     * output after [setLogFile] installs a handler.
     */
    fun setLogLevel(level: HvLogLevel) = HvPlatform.setLogLevel(level.value)

    /**
     * Installs a log handler on the default logger: `null` logs to stdout,
     * a path logs to rotating files with that prefix.
     */
    fun setLogFile(path: String?) {
        HvPlatform.setLogFile(path)
    }

    /** Standard Base64 encoding (RFC 4648, with padding). */
    fun base64Encode(data: ByteArray): String = HvPlatform.base64Encode(data)

    /** Standard Base64 decoding; returns `null` when the input is invalid. */
    fun base64Decode(text: String): ByteArray? = HvPlatform.base64Decode(text)

    /** Lowercase hex MD5 digest of [data]. */
    fun md5(data: ByteArray): String = HvPlatform.md5Hex(data)

    /** Lowercase hex SHA-1 digest of [data]. */
    fun sha1(data: ByteArray): String = HvPlatform.sha1Hex(data)

    /** Milliseconds since an arbitrary fixed point (`gettick_ms`). */
    fun tickMs(): Long = HvPlatform.tickMs()

    /** Monotonic high-resolution time in microseconds (`gethrtime_us`). */
    fun hrtimeUs(): Long = HvPlatform.hrtimeUs()

    /** Sleeps the current thread for [ms] milliseconds. */
    fun sleep(ms: Int) = HvPlatform.sleepMs(ms)

    /** Random integer in `[min, max]` (`hv_rand` requires `max > min`). */
    fun rand(min: Int, max: Int): Int {
        require(max > min) { "max must be greater than min: $min..$max" }
        return HvPlatform.rand(min, max)
    }

    /** Random alphanumeric string of [length] characters. */
    fun randomString(length: Int): String {
        require(length >= 0) { "length must be non-negative" }
        val alphabet = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        return buildString(length) {
            repeat(length) {
                append(alphabet[HvPlatform.rand(0, alphabet.length - 1)])
            }
        }
    }

    /** Parses a size string such as `1T2G3M4K5B` into bytes (`hv_parse_size`). */
    fun parseSize(text: String): Long = HvPlatform.parseSize(text)

    /** Parses a duration string such as `1w2d3h4m5s` into seconds (`hv_parse_time`). */
    fun parseTime(text: String): Long = HvPlatform.parseTime(text)

    // =====================================================================
    // Logging configuration (libhv `hlog`)
    // =====================================================================

    private val logHandlerRef = AtomicReference<Pair<Long, (HvLogLevel, String) -> Unit>?>(null)

    /**
     * Installs a custom logger handler receiving every record emitted by
     * libhv's default logger (`hlog_set_handler`). Replaces the current
     * destination handler (stdout/file/network); pass null to restore stdout.
     */
    fun setLogHandler(handler: ((HvLogLevel, String) -> Unit)?) {
        val previous = logHandlerRef.load()
        if (previous != null) {
            HvEvents.unregister(previous.first)
            logHandlerRef.store(null)
            HvRaw.call(HvOp.LOG_OPTION, a = 7, b = 0)
        }
        if (handler != null) {
            val id = HvEvents.register { ev ->
                if (ev.kind == HV_EVENT_LOG) {
                    val level = HvLogLevel.entries.firstOrNull { it.value == ev.error } ?: HvLogLevel.INFO
                    handler(level, ev.data?.decodeToString() ?: "")
                }
            }
            logHandlerRef.store(id to handler)
            HvRaw.call(HvOp.LOG_OPTION, a = 7, b = id)
        }
    }

    /** Sets the default logger's format string (`hlog_set_format`). */
    fun setLogFormat(format: String) {
        HvRaw.call(HvOp.LOG_OPTION, a = 0, s1 = format)
    }

    /** Maximum log file size in bytes before rotation (`hlog_set_max_filesize`). */
    fun setLogMaxFileSize(bytes: Long) {
        HvRaw.call(HvOp.LOG_OPTION, a = 1, b = bytes)
    }

    /** Days to keep rotated log files (`hlog_set_remain_days`). */
    fun setLogRemainDays(days: Int) {
        HvRaw.call(HvOp.LOG_OPTION, a = 2, b = days.toLong())
    }

    /** Enables ANSI colors for the stdout logger. */
    fun setLogColor(enabled: Boolean) {
        HvRaw.call(HvOp.LOG_OPTION, a = 3, b = if (enabled) 1L else 0L)
    }

    /** Enables fsync on every log write (`logger_enable_fsync`). */
    fun setLogFsync(enabled: Boolean) {
        HvRaw.call(HvOp.LOG_OPTION, a = 4, b = if (enabled) 1L else 0L)
    }

    fun logFsync() {
        HvRaw.call(HvOp.LOG_OPTION, a = 5)
    }

    /**
     * Installs libhv's `network_logger` handler (or restores stdout when
     * disabled). Pair with [HvLoop.openLogServer] to serve logs over TCP.
     */
    fun setNetworkLogger(enabled: Boolean) {
        HvRaw.call(HvOp.LOG_OPTION, a = 6, b = if (enabled) 1L else 0L)
    }

    // =====================================================================
    // Time, system, URL helpers
    // =====================================================================

    fun timeNowSeconds(): Long = HvRaw.call(HvOp.TIME_NOW_SEC)
    fun timeNowMs(): Long = HvRaw.call(HvOp.TIME_NOW_MS)

    /** Current local date/time formatted by `datetime_fmt` (or ISO 8601). */
    fun datetimeNow(iso: Boolean = false): String =
        HvRaw.callString(HvOp.DATETIME_NOW, s1 = if (iso) "iso" else null)

    /** Formats [epochSeconds] with `datetime_localtime` + `datetime_fmt`. */
    fun datetimeAt(epochSeconds: Long, iso: Boolean = false): String =
        HvRaw.callString(HvOp.DATETIME_AT, a = epochSeconds, s1 = if (iso) "iso" else null)

    /** Formats a duration in seconds, e.g. `1h30m`. */
    fun durationFormat(seconds: Int): String =
        HvRaw.callString(HvOp.DURATION_FORMAT, a = seconds.toLong())

    /** Build timestamp of the linked libhv (`hv_compile_datetime`). */
    fun compileDatetime(): String = HvRaw.callString(HvOp.COMPILE_DATETIME)

    /**
     * Next cron trigger delay in seconds for the given fields
     * (`cron_next_timeout`); pass -1 for wildcards.
     */
    fun cronNextTimeout(
        minute: Int = -1,
        hour: Int = -1,
        day: Int = -1,
        week: Int = -1,
        month: Int = -1,
    ): Long {
        fun byte(value: Int): Long = (value and 0xff).toLong()
        val packed = byte(minute) or (byte(hour) shl 8) or (byte(day) shl 16) or
            (byte(week) shl 24) or (byte(month) shl 32)
        return HvRaw.callString(HvOp.CRON_NEXT_TIMEOUT, a = packed).toLongOrNull() ?: -1L
    }

    /** Parses `scheme:[//[user[:password]@]host[:port]][/path][?query][#fragment]`. */
    fun parseUrl(url: String): HvUrl? {
        val text = HvRaw.callString(HvOp.PARSE_URL, s1 = url)
        if (text.isEmpty()) return null
        val fields = text.split('\u001f')
        if (fields.size < 9) return null
        return HvUrl(
            url = fields[0],
            scheme = fields[1],
            username = fields[2],
            password = fields[3],
            host = fields[4],
            port = fields[5].toIntOrNull() ?: 0,
            path = fields[6],
            query = fields[7],
            fragment = fields[8],
        )
    }

    /** Percent-encodes [text]; [unescapedChars] are left as-is in addition to RFC unreserved chars. */
    fun urlEncode(text: String, unescapedChars: String = ""): String =
        HvRaw.callString(HvOp.URL_ENCODE, s1 = text, s2 = unescapedChars)

    fun urlDecode(text: String): String = HvRaw.callString(HvOp.URL_DECODE, s1 = text)

    fun getBoolean(text: String): Boolean = HvRaw.call(HvOp.GET_BOOLEAN, s1 = text) != 0L

    /** Number of configured CPUs (`get_ncpu`). */
    fun cpuCount(): Int = HvRaw.call(HvOp.CPU_COUNT).toInt()

    /** Total/free physical memory in KB (`get_meminfo`), or null when unavailable. */
    fun memInfo(): Pair<Long, Long>? {
        val total = HvRaw.call(HvOp.MEM_TOTAL_KB)
        val free = HvRaw.call(HvOp.MEM_FREE_KB)
        return if (total < 0 || free < 0) null else total to free
    }

    fun pid(): Long = HvRaw.call(HvOp.PID)
    fun tid(): Long = HvRaw.call(HvOp.TID)

    /** Active libhv event engine, e.g. `epoll`, `kqueue`, `select` (`hio_engine`). */
    fun ioEngine(): String = HvRaw.callString(HvOp.HIO_ENGINE)

    /** Platform family: `windows`, `apple`, `android`, `linux` or `unknown`. */
    val platformName: String
        get() = HvRaw.callString(HvOp.PLATFORM_NAME)

    /** Emits a log record through libhv's default logger (`logger_print`). */
    fun log(level: HvLogLevel, message: String) {
        HvRaw.call(HvOp.LOG_WRITE, a = level.value.toLong(), s1 = message)
    }

    /** Sends ICMP echo requests to [host] (`protocol/icmp.c ping`); may need root. */
    fun ping(host: String, count: Int = 4): Int =
        HvRaw.call(HvOp.PING, a = count.toLong(), s1 = host).toInt()
}

/** Parsed URL fields returned by [Hv.parseUrl]. */
data class HvUrl(
    val url: String,
    val scheme: String,
    val username: String,
    val password: String,
    val host: String,
    val port: Int,
    val path: String,
    val query: String,
    val fragment: String,
)
