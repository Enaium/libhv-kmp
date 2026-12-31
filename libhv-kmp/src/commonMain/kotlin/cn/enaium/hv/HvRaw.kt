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
 * Generic bridge for the extended shim operations (`hv_kmp_call_long`,
 * `hv_kmp_call_string`, `hv_kmp_call_bytes`).
 *
 * Operation numbers live in [HvOp] and must match the `switch (op)` cases in
 * `libhv-kmp/native/hv_kmp_shim.cpp`. Keeping the extended API table-driven
 * means JVM and native actuals only hold three tiny forwarding methods.
 */
internal expect object HvRaw {
    fun call(
        op: Int,
        h: Long = 0L,
        a: Long = 0L,
        b: Long = 0L,
        c: Long = 0L,
        d: Long = 0L,
        s1: String? = null,
        s2: String? = null,
        data: ByteArray? = null,
    ): Long

    fun callString(
        op: Int,
        h: Long = 0L,
        a: Long = 0L,
        b: Long = 0L,
        c: Long = 0L,
        d: Long = 0L,
        s1: String? = null,
        s2: String? = null,
        data: ByteArray? = null,
    ): String

    fun callBytes(
        op: Int,
        h: Long = 0L,
        a: Long = 0L,
        b: Long = 0L,
        c: Long = 0L,
        d: Long = 0L,
        s1: String? = null,
        s2: String? = null,
        data: ByteArray? = null,
    ): ByteArray?
}

/**
 * Operation numbers shared with `hv_kmp_call_*` in `hv_kmp_shim.cpp`.
 * Grouped by feature: 1xxx utils/system/logging, 2xxx event loop/timers/fd,
 * 3xxx TCP/UDP/TLS, 4xxx HTTP client, 5xxx HTTP server, 6xxx WebSocket,
 * 7xxx MQTT, 8xxx protocols/KCP.
 */
internal object HvOp {
    // ---- Utilities / logging / system (1xxx) ----
    const val CPU_COUNT = 1001
    const val MEM_TOTAL_KB = 1002
    const val PID = 1003
    const val TID = 1004
    const val GET_BOOLEAN = 1005
    const val TIME_NOW_SEC = 1006
    const val TIME_NOW_MS = 1007
    const val DATETIME_NOW = 1008
    const val DURATION_FORMAT = 1009
    const val CRON_NEXT_TIMEOUT = 1010
    const val COMPILE_DATETIME = 1011
    const val EXECUTABLE_PATH = 1013
    const val FILE_STAT = 1014
    const val FILE_READ = 1015
    const val FILE_WRITE = 1016
    const val FILE_REMOVE = 1017
    const val FILE_RENAME = 1018
    const val MKDIR_P = 1019
    const val RMDIR_P = 1020
    const val BASENAME = 1021
    const val SUFFIXNAME = 1022
    const val LIST_DIR = 1023
    const val URL_ENCODE = 1024
    const val URL_DECODE = 1025
    const val PARSE_URL = 1026
    const val LOG_OPTION = 1027
    const val MEM_FREE_KB = 1030
    const val DATETIME_AT = 1031
    const val LOG_WRITE = 1035
    const val PLATFORM_NAME = 1036

    // ---- Event loop / timers / idle / signal / raw fd (2xxx) ----
    const val LOOP_NEW_FLAGS = 2001
    const val LOOP_CONTROL = 2002
    const val LOOP_INFO = 2003
    const val LOOP_TIMES = 2004
    const val LOOP_POST_EX = 2005
    const val TIMER_ADD_PERIOD = 2006
    const val TIMER_RESET = 2007
    const val TIMER_SET_PRIORITY = 2008
    const val IDLE_ADD = 2009
    const val IDLE_DEL = 2010
    const val SIGNAL_ADD = 2011
    const val SIGNAL_DEL = 2012
    const val NLOG_LISTEN = 2013
    const val IO_CLOSE = 2014
    const val FD_OPEN = 2015
    const val PIPE_CREATE = 2016
    const val PIPE_WRITE_HANDLE = 2017
    const val FD_READ = 2018
    const val FD_WRITE = 2019
    const val FD_ADDR = 2020
    const val LOOP_PROCESS_EVENTS = 2021
    const val LOOP_NOW_SECONDS = 2022

    // ---- TCP / UDP / TLS (3xxx) ----
    const val CONN_SET_OPTION = 3001
    const val CONN_SET_HEARTBEAT = 3002
    const val CONN_INFO = 3003
    const val CONN_READ = 3004
    const val CONN_UNPACK_DELIMITER = 3005
    const val CONN_UNPACK_LENGTH = 3006
    const val CONN_UNSET_UNPACK = 3007
    const val CONN_ENABLE_SSL = 3008
    const val CONN_SET_HOSTNAME = 3009
    const val TCP_CLIENT_NEW_EX = 3010
    const val TCP_SERVER_NEW_EX = 3011
    const val TCP_SERVER_NEW_UNIX = 3012
    const val TCP_CLIENT_NEW_UNIX = 3013
    const val UDP_SERVER_NEW_UNIX = 3014
    const val UDP_CLIENT_NEW_UNIX = 3015
    const val CONN_SETUP_UPSTREAM = 3016
    const val CONN_SET_KCP = 3017
    const val UDP_CLOSE_RUDP = 3018
    const val SSL_CTX_NEW = 3019
    const val SSL_CTX_FREE = 3020
    const val SSL_SET_DEFAULT_CTX = 3021
    const val SSL_BACKEND = 3022
    const val HIO_ENGINE = 3023
    const val CONN_TRY_WRITE_LOOP = 3024

    // ---- HTTP client (4xxx) ----
    const val HTTP_REQ_NEW = 4001
    const val HTTP_REQ_FREE = 4002
    const val HTTP_REQ_SET_OPTION = 4003
    const val HTTP_REQ_SET_PROXY = 4004
    const val HTTP_REQ_SET_HEADER = 4005
    const val HTTP_REQ_DEL_HEADER = 4006
    const val HTTP_REQ_SET_AUTH = 4007
    const val HTTP_REQ_SET_SSL_CTX = 4008
    const val HTTP_REQ_SET_BODY = 4009
    const val HTTP_SEND = 4010
    const val HTTP_SEND_ASYNC = 4011
    const val HTTP_SEND_STREAM_ASYNC = 4012
    const val HTTP_CANCEL = 4013
    const val HTTP_RESP_META = 4020
    const val HTTP_RESP_HEADERS = 4021
    const val HTTP_RESP_COOKIES = 4022
    const val HTTP_RESP_BODY = 4023
    const val HTTP_RESP_FREE = 4024
    const val HTTP_CLIENT_NEW = 4030
    const val HTTP_CLIENT_FREE = 4031
    const val HTTP_CLIENT_SET_TIMEOUT = 4032
    const val HTTP_CLIENT_SET_SSL_CTX = 4033
    const val HTTP_CLIENT_HEADER_OP = 4034
    const val HTTP_CLIENT_GET_HEADER = 4035
    const val HTTP_CLIENT_PROXY_OP = 4036
    const val HTTP_CLIENT_SEND = 4037
    const val HTTP_CLIENT_SEND_ASYNC = 4038
    const val HTTP_CLIENT_CLOSE = 4039

    // ---- HTTP server (5xxx) ----
    const val HTTP_SERVER_NEW_EX = 5001
    const val HTTP_SERVER_SET = 5002
    const val HTTP_SERVER_ENABLE_SSL = 5003
    const val HTTP_SERVER_ROUTE_ASYNC = 5004
    const val HTTP_SERVER_MIDDLEWARE = 5005
    const val HTTP_CTX_RESPOND = 5010
    const val HTTP_CTX_CONTINUE = 5011
    const val HTTP_REQ_WRITER_ID = 5012
    const val HTTP_RESPOND_FILE = 5013
    const val HTTP_RESPOND_REDIRECT = 5014
    const val HTTP_REQ_SAVE_FORM_FILE = 5015
    const val HTTP_SERVER_ENABLE_WS = 5016
    const val HTTP_WRITER_OP = 5017
    const val WS_SERVER_OP = 5018
    const val HTTP_CTX_SET_STATUS = 5019
    const val HTTP_REQ_CLIENT_PORT = 5020
    const val HTTP_REQ_CLIENT_IP = 5021
    const val HTTP_REQ_PARAMS = 5022
    const val HTTP_REQ_COOKIE = 5023
    const val HTTP_REQ_COOKIES = 5024
    const val HTTP_REQ_FORM = 5025
    const val HTTP_REQ_URLENCODED = 5026
    const val HTTP_SERVER_PATHS = 5027
    const val HTTP_CTX_SET_HEADER = 5028
    const val HTTP_CTX_SET_BODY = 5029

    // ---- WebSocket client (6xxx) ----
    const val WS_CLIENT_NEW = 6001
    const val WS_CLIENT_FREE = 6002
    const val WS_CLIENT_OPEN = 6003
    const val WS_CLIENT_CLOSE = 6004
    const val WS_CLIENT_SEND = 6005
    const val WS_CLIENT_SEND_PING = 6006
    const val WS_CLIENT_IS_CONNECTED = 6007
    const val WS_CLIENT_SET_RECONNECT = 6008
    const val WS_CLIENT_SET_SSL = 6009
    const val WS_CLIENT_SET_CONNECT_TIMEOUT = 6010

    // ---- MQTT (7xxx) ----
    const val MQTT_NEW = 7001
    const val MQTT_FREE = 7002
    const val MQTT_RUN = 7003
    const val MQTT_STOP = 7004
    const val MQTT_SET_ID = 7005
    const val MQTT_SET_AUTH = 7006
    const val MQTT_SET_WILL = 7007
    const val MQTT_SET_RECONNECT = 7008
    const val MQTT_SET_CONNECT_TIMEOUT = 7009
    const val MQTT_SET_SSL_CTX = 7010
    const val MQTT_CONNECT = 7011
    const val MQTT_DISCONNECT = 7012
    const val MQTT_IS_CONNECTED = 7013
    const val MQTT_PUBLISH = 7014
    const val MQTT_SUBSCRIBE = 7015
    const val MQTT_UNSUBSCRIBE = 7016
    const val MQTT_LAST_ERROR = 7017
    const val MQTT_SET_KEEPALIVE = 7018
    const val MQTT_RECONNECT = 7019
    const val MQTT_SET_PROTOCOL_VERSION = 7020
    const val MQTT_SET_CLEAN_SESSION = 7021

    // ---- Protocols (8xxx) ----
    const val DNS_LOOKUP = 8001
    const val PING = 8002
    const val FTP_NEW = 8003
    const val FTP_FREE = 8004
    const val FTP_CONNECT = 8005
    const val FTP_LOGIN = 8006
    const val FTP_QUIT = 8007
    const val FTP_EXEC = 8008
    const val FTP_UPLOAD = 8009
    const val FTP_DOWNLOAD = 8010
    const val SENDMAIL = 8011
    const val DNS_NAME_ENCODE = 8013
    const val DNS_NAME_DECODE = 8014
    const val FTP_DOWNLOAD_CB = 8015
}
