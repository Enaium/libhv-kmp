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

/*
 * Flat C facade over libhv used by both implementations of libhv-kmp:
 *
 *  - Native targets bind this header with cinterop. The implementation
 *    (hv_kmp_shim.cpp) is compiled into the libhv static archive embedded in
 *    the published klib.
 *  - JVM/Android targets call the same functions through the JNI bridge in
 *    jni/hv_jni_bridge.cpp, which links the same implementation into
 *    libhv_jni.
 *
 * Keeping the header self-contained (no libhv includes) means cinterop never
 * needs libhv's generated hconfig.h, so bindings compile on hosts that cannot
 * build the native archive for a target.
 *
 * Event delivery: every callback from libhv is routed through a single
 * process-wide function pointer set with hv_kmp_set_event_callback(). The
 * `id` is a caller-chosen opaque identifier; `code` carries an auxiliary
 * handle or pointer; `data`/`len` carry borrowed bytes valid only for the
 * duration of the callback.
 */

#ifndef HV_KMP_SHIM_H
#define HV_KMP_SHIM_H

#include <stdint.h>
#include <stddef.h>

#if defined(_WIN32)
#  if defined(HV_KMP_BUILDING)
#    define HV_KMP_API __declspec(dllexport)
#  else
#    define HV_KMP_API
#  endif
#else
#  if defined(__GNUC__) || defined(__clang__)
#    define HV_KMP_API __attribute__((visibility("default")))
#  else
#    define HV_KMP_API
#  endif
#endif

#ifdef __cplusplus
extern "C" {
#endif

/* Event kinds delivered to the callback set by hv_kmp_set_event_callback(). */
enum {
    /* A task posted with hv_kmp_loop_post(); id = task id. */
    HV_KMP_EVENT_TASK = 1,
    /* A timer fired; id = timer id. */
    HV_KMP_EVENT_TIMER = 2,
    /* A TCP server accepted a connection; id = server id, code = connection handle. */
    HV_KMP_EVENT_TCP_ACCEPT = 3,
    /* A TCP client connected; id = client id, code = connection handle. */
    HV_KMP_EVENT_TCP_CONNECT = 4,
    /* Bytes read from a TCP connection; id = owner id, code = connection handle, data/len = bytes. */
    HV_KMP_EVENT_TCP_READ = 5,
    /* A TCP connection closed; id = owner id, code = connection handle, error = hio_error(). */
    HV_KMP_EVENT_TCP_CLOSE = 6,
    /* A UDP datagram arrived; id = socket id, data/len = payload. */
    HV_KMP_EVENT_UDP_MESSAGE = 7,
    /* An HTTP request completed; id = request id, code = response handle.
     * The handle is borrowed for the callback (do not free it). */
    HV_KMP_EVENT_HTTP_RESPONSE = 8,
    /* An HTTP server request matched a route; id = route id, code = request context handle. */
    HV_KMP_EVENT_HTTP_REQUEST = 9,
    /* Log record emitted by the custom logger handler; id = log handler id, data = text, error = level. */
    HV_KMP_EVENT_LOG = 10,
    /* TCP write completion; id = owner id, code = connection handle, data = bytes written. */
    HV_KMP_EVENT_TCP_WRITE = 11,
    /* Raw fd/pipe read; id = fd watcher id, code = hio_t* handle, data = bytes. */
    HV_KMP_EVENT_IO_READ = 12,
    /* Raw fd/pipe close; id = fd watcher id, code = hio_t* handle, error = hio_error. */
    HV_KMP_EVENT_IO_CLOSE = 13,
    /* Raw fd/pipe write completion; id = fd watcher id, code = hio_t* handle, data = bytes written. */
    HV_KMP_EVENT_IO_WRITE = 14,
    /* Idle event; id = idle id. */
    HV_KMP_EVENT_IDLE = 15,
    /* Signal event; id = signal id, error = signo. */
    HV_KMP_EVENT_SIGNAL = 16,
    /* HTTP response writer closed; id = route id, code = writer id. */
    HV_KMP_EVENT_HTTP_WRITER_CLOSE = 17,
    /* WebSocket server open; id = ws event id, code = ws connection id, data = request path. */
    HV_KMP_EVENT_WS_OPEN = 18,
    /* WebSocket server message; id = ws event id, code = ws connection id, data = payload, error = ws opcode. */
    HV_KMP_EVENT_WS_MESSAGE = 19,
    /* WebSocket server close; id = ws event id, code = ws connection id. */
    HV_KMP_EVENT_WS_CLOSE = 20,
    /* WebSocket client open; id = client id. */
    HV_KMP_EVENT_WS_CLIENT_OPEN = 21,
    /* WebSocket client message; id = client id, data = payload, error = ws opcode. */
    HV_KMP_EVENT_WS_CLIENT_MESSAGE = 22,
    /* WebSocket client close; id = client id. */
    HV_KMP_EVENT_WS_CLIENT_CLOSE = 23,
    /* MQTT event; id = client id, error = mqtt_type_e (CONNECT=1, CONNACK=2, PUBLISH=3, ... DISCONNECT=14),
     * data = topic length (u32 BE) + topic + payload for PUBLISH. */
    HV_KMP_EVENT_MQTT = 24,
    /* HTTP streaming client chunk; id = request id, data = bytes, error = http_parser_state. */
    HV_KMP_EVENT_HTTP_STREAM = 25,
    /* HTTP streaming client request finished; id = request id, code = borrowed response handle (do not free), error = transport error. */
    HV_KMP_EVENT_HTTP_STREAM_DONE = 26,
    /* FTP streaming download chunk; id = callback id, data = bytes. */
    HV_KMP_EVENT_FTP_CHUNK = 27
};

/* MQTT event subtypes delivered in HV_KMP_EVENT_MQTT.error (mirrors mqtt_type_e). */
enum {
    HV_KMP_MQTT_TYPE_CONNECT = 1,
    HV_KMP_MQTT_TYPE_CONNACK = 2,
    HV_KMP_MQTT_TYPE_PUBLISH = 3,
    HV_KMP_MQTT_TYPE_PUBACK = 4,
    HV_KMP_MQTT_TYPE_PUBREC = 5,
    HV_KMP_MQTT_TYPE_PUBREL = 6,
    HV_KMP_MQTT_TYPE_PUBCOMP = 7,
    HV_KMP_MQTT_TYPE_SUBSCRIBE = 8,
    HV_KMP_MQTT_TYPE_SUBACK = 9,
    HV_KMP_MQTT_TYPE_UNSUBSCRIBE = 10,
    HV_KMP_MQTT_TYPE_UNSUBACK = 11,
    HV_KMP_MQTT_TYPE_PINGREQ = 12,
    HV_KMP_MQTT_TYPE_PINGRESP = 13,
    HV_KMP_MQTT_TYPE_DISCONNECT = 14
};

typedef void (*hv_kmp_event_cb)(int kind, int64_t id, const void* data, int len, int64_t code, int error);

HV_KMP_API void hv_kmp_set_event_callback(hv_kmp_event_cb cb);

/*
 * Generic operation bridge used by the extended API.
 *
 * New features are exposed as numbered operations so both binding paths
 * (JNI and cinterop) only need three entry points. `h`, `a`, `b`, `c`, `d`
 * carry handles, integer flags and packed arguments; `s1`, `s2` and
 * `data`/`len` carry optional strings and byte buffers. `call_string`
 * returns a thread-local string (valid until the next call on the same
 * thread); `call_bytes` returns a thread-local buffer and writes its length
 * to `out_len`. Operation numbers are defined in commonMain `HvOp`.
 */
HV_KMP_API int64_t hv_kmp_call_long(int op, int64_t h, int64_t a, int64_t b, int64_t c, int64_t d,
    const char* s1, const char* s2, const void* data, int len);
HV_KMP_API const char* hv_kmp_call_string(int op, int64_t h, int64_t a, int64_t b, int64_t c, int64_t d,
    const char* s1, const char* s2, const void* data, int len);
HV_KMP_API const void* hv_kmp_call_bytes(int op, int64_t h, int64_t a, int64_t b, int64_t c, int64_t d,
    const char* s1, const char* s2, const void* data, int len, int* out_len);

/* ------------------------------------------------------------------ */
/* Info, logging and utilities                                        */
/* ------------------------------------------------------------------ */

HV_KMP_API const char* hv_kmp_version(void);
HV_KMP_API int hv_kmp_version_code(void);
HV_KMP_API const char* hv_kmp_strerror(int code);
/* level: 0=verbose 1=debug 2=info 3=warn 4=error 5=fatal 6=silent */
HV_KMP_API void hv_kmp_set_log_level(int level);
/* path == NULL: log to stdout; path != NULL: log to rotating files with that prefix. */
HV_KMP_API int hv_kmp_set_log_file(const char* path);

/* out must hold at least ((inlen + 2) / 3) * 4 + 4 bytes; returns encoded length. */
HV_KMP_API int hv_kmp_base64_encode(const void* in, int inlen, char* out, int outcap);
/* out must hold at least inlen bytes; returns decoded length or -1. */
HV_KMP_API int hv_kmp_base64_decode(const void* in, int inlen, void* out, int outcap);
/* out must hold at least 33 bytes. */
HV_KMP_API void hv_kmp_md5_hex(const void* in, int inlen, char* out);
/* out must hold at least 41 bytes. */
HV_KMP_API void hv_kmp_sha1_hex(const void* in, int inlen, char* out);
HV_KMP_API uint32_t hv_kmp_tick_ms(void);
HV_KMP_API uint64_t hv_kmp_hrtime_us(void);
HV_KMP_API void hv_kmp_sleep_ms(int ms);
HV_KMP_API int hv_kmp_rand(int min, int max);
HV_KMP_API uint64_t hv_kmp_parse_size(const char* str);
HV_KMP_API int64_t hv_kmp_parse_time(const char* str);

/* ------------------------------------------------------------------ */
/* Event loop and timers                                              */
/* ------------------------------------------------------------------ */

HV_KMP_API void* hv_kmp_loop_new(void);
/* Stops and joins a background runner if present, then frees the loop. */
HV_KMP_API void hv_kmp_loop_free(void* loop);
/* Runs the loop on the calling thread (blocks until stopped). */
HV_KMP_API int hv_kmp_loop_run(void* loop);
/* Thread-safe; wakes the loop and makes it exit. */
HV_KMP_API void hv_kmp_loop_stop(void* loop);
/* Runs the loop on a background thread; returns 0 once the loop is running. */
HV_KMP_API int hv_kmp_loop_start(void* loop);
/* Joins the runner started by hv_kmp_loop_start(); no-op if not started. */
HV_KMP_API void hv_kmp_loop_join(void* loop);
/* Posts a task; the callback receives HV_KMP_EVENT_TASK with id = task_id. */
HV_KMP_API int hv_kmp_loop_post(void* loop, int64_t task_id);
HV_KMP_API uint64_t hv_kmp_loop_now_ms(void* loop);
/* repeat: 1 = one-shot, (uint32_t)-1 = infinite. Returns NULL on failure. */
HV_KMP_API void* hv_kmp_timer_add(void* loop, uint32_t timeout_ms, uint32_t repeat, int64_t timer_id);
/* Must be called from the loop thread (e.g. via a posted task). Safe after a
 * one-shot timer already fired (becomes a no-op). */
HV_KMP_API void hv_kmp_timer_del(void* timer);

/* ------------------------------------------------------------------ */
/* TCP and UDP                                                        */
/* ------------------------------------------------------------------ */

/* Listener handle (hio_t*), or NULL on failure. host may be NULL for 0.0.0.0. */
HV_KMP_API void* hv_kmp_tcp_server_new(void* loop, const char* host, int port, int64_t id);
/* Bound port of a listener (useful when port 0 was requested). */
HV_KMP_API int hv_kmp_tcp_server_port(void* server);
HV_KMP_API void hv_kmp_tcp_server_close(void* server);
/* Connection handle (hio_t*), or NULL on immediate failure. */
HV_KMP_API void* hv_kmp_tcp_client_new(void* loop, const char* host, int port, int timeout_ms, int64_t id);
HV_KMP_API void hv_kmp_tcp_client_close(void* client);
/* Writes to a TCP connection or UDP socket; returns bytes queued or <0. */
HV_KMP_API int hv_kmp_tcp_write(void* conn, const void* data, int len);
HV_KMP_API void hv_kmp_tcp_close(void* conn);
/* "ip:port" in a thread-local buffer; valid until the next call on this thread. */
HV_KMP_API const char* hv_kmp_conn_peeraddr(void* conn);
HV_KMP_API const char* hv_kmp_conn_localaddr(void* conn);

HV_KMP_API void* hv_kmp_udp_server_new(void* loop, const char* host, int port, int64_t id);
HV_KMP_API void* hv_kmp_udp_client_new(void* loop, const char* host, int port, int64_t id);
HV_KMP_API int hv_kmp_udp_port(void* conn);
/* Sends to the last peer (server reply) or the configured peer (client). */
HV_KMP_API int hv_kmp_udp_send(void* conn, const void* data, int len);
HV_KMP_API int hv_kmp_udp_sendto(void* conn, const char* host, int port, const void* data, int len);
/* Peer address of the last datagram, "ip:port" in a thread-local buffer. */
HV_KMP_API const char* hv_kmp_udp_peeraddr(void* conn);

/* ------------------------------------------------------------------ */
/* HTTP client                                                        */
/* ------------------------------------------------------------------ */

/* headers_text: newline-separated "Name: Value" lines (may be NULL). */

/* Synchronous request; always returns an owned handle (check error first, free with hv_kmp_http_response_free). */
HV_KMP_API void* hv_kmp_http_send(const char* method, const char* url,
    const char* headers_text, const void* body, int body_len, int timeout_sec);
/* Asynchronous request; on completion HV_KMP_EVENT_HTTP_RESPONSE fires with
 * id = request_id and code = borrowed response handle. Returns 0 on submit. */
HV_KMP_API int hv_kmp_http_send_async(int64_t request_id, const char* method, const char* url,
    const char* headers_text, const void* body, int body_len, int timeout_sec);

HV_KMP_API int hv_kmp_http_response_error(const void* resp);
HV_KMP_API int hv_kmp_http_response_status(const void* resp);
HV_KMP_API const char* hv_kmp_http_response_status_message(const void* resp);
/* Newline-separated "Name: Value" lines. */
HV_KMP_API const char* hv_kmp_http_response_headers(const void* resp);
HV_KMP_API const void* hv_kmp_http_response_body(const void* resp);
HV_KMP_API int hv_kmp_http_response_body_len(const void* resp);
/* Frees an owned handle returned by hv_kmp_http_send/hv_kmp_http_client_send;
 * never call this on borrowed handles delivered via HTTP_RESPONSE events. */
HV_KMP_API void hv_kmp_http_response_free(void* resp);

/* ------------------------------------------------------------------ */
/* HTTP server                                                        */
/* ------------------------------------------------------------------ */


HV_KMP_API void* hv_kmp_http_server_new(const char* host, int port);
/* Registers a synchronous route; the handler runs on libhv's IO thread and
 * emits HV_KMP_EVENT_HTTP_REQUEST with id = route_id, code = request handle.
 * The request handle is only valid inside that callback. */
HV_KMP_API int hv_kmp_http_server_route(void* server, const char* method,
    const char* path, int64_t route_id);
/* Starts serving on background worker threads; returns 0 on success. */
HV_KMP_API int hv_kmp_http_server_start(void* server);
/* Actual bound port (useful when port 0 was requested); 0 before start. */
HV_KMP_API int hv_kmp_http_server_port(void* server);
HV_KMP_API void hv_kmp_http_server_stop(void* server);
HV_KMP_API void hv_kmp_http_server_free(void* server);

/* Request accessors; `req` is the handle passed to the HTTP_REQUEST event. */
HV_KMP_API const char* hv_kmp_http_req_method(const void* req);
HV_KMP_API const char* hv_kmp_http_req_url(const void* req);
HV_KMP_API const char* hv_kmp_http_req_path(const void* req);
/* Query parameter or RESTful path parameter (`:name` / `{name}`). */
HV_KMP_API const char* hv_kmp_http_req_param(const void* req, const char* key);
HV_KMP_API const char* hv_kmp_http_req_header(const void* req, const char* key);
/* Newline-separated "Name: Value" lines. */
HV_KMP_API const char* hv_kmp_http_req_headers(const void* req);
HV_KMP_API const void* hv_kmp_http_req_body(const void* req);
HV_KMP_API int hv_kmp_http_req_body_len(const void* req);
/* Sets the response for this request; must be called inside the handler. */
HV_KMP_API void hv_kmp_http_respond(const void* req, int status, const char* headers_text,
    const void* body, int body_len);

#ifdef __cplusplus
}
#endif

#endif /* HV_KMP_SHIM_H */
