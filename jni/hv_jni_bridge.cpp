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

// JNI bridge for the libhv-kmp JVM/Android targets. Every function forwards to
// the flat C shim compiled from libhv-kmp/native/hv_kmp_shim.cpp; callbacks
// from the shim are routed to the static `Jni.onEvent` method on the Kotlin
// side.

#include "hv_jni_bridge.h"
#include "hv_kmp_shim.h"

static JavaVM *g_vm = nullptr;
static jclass g_jni_class = nullptr;
static jmethodID g_on_event = nullptr;
static thread_local bool t_attached_by_us = false;
static thread_local int t_event_depth = 0;

static void hv_jni_maybe_detach() {
    if (t_event_depth == 0 && t_attached_by_us && g_vm != nullptr) {
        g_vm->DetachCurrentThread();
        t_attached_by_us = false;
    }
}

static JNIEnv *hv_jni_get_env() {
    if (g_vm == nullptr) return nullptr;
    JNIEnv *env = nullptr;
    if (g_vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK) {
#if defined(__ANDROID__)
        if (g_vm->AttachCurrentThreadAsDaemon(&env, nullptr) != JNI_OK) return nullptr;
#else
        if (g_vm->AttachCurrentThreadAsDaemon(reinterpret_cast<void **>(&env), nullptr) != JNI_OK) {
            return nullptr;
        }
#endif
        t_attached_by_us = true;
    }
    return env;
}

static void hv_jni_event_cb(int kind, int64_t id, const void *data, int len,
                            int64_t code, int error) {
    ++t_event_depth;
    JNIEnv *env = hv_jni_get_env();
    if (env == nullptr || g_jni_class == nullptr || g_on_event == nullptr) {
        --t_event_depth;
        hv_jni_maybe_detach();
        return;
    }
    jbyteArray bytes = nullptr;
    if (data != nullptr && len > 0) {
        bytes = hv_jni_new_byte_array(env, data, len);
    }
    env->CallStaticVoidMethod(g_jni_class, g_on_event, static_cast<jint>(kind),
                              static_cast<jlong>(id), bytes, static_cast<jlong>(code),
                              static_cast<jint>(error));
    if (env->ExceptionCheck()) {
        env->ExceptionDescribe();
        env->ExceptionClear();
    }
    if (bytes != nullptr) env->DeleteLocalRef(bytes);
    --t_event_depth;
    // libhv threads are not owned by the JVM; release the temporary
    // attachment at the outermost callback and re-attach when needed.
    hv_jni_maybe_detach();
}

static inline void *as_ptr(jlong handle) {
    return reinterpret_cast<void *>(static_cast<intptr_t>(handle));
}

static inline jlong as_handle(const void *ptr) {
    return static_cast<jlong>(reinterpret_cast<intptr_t>(ptr));
}

extern "C" {

// ===========================================================================
// Bridge setup
// ===========================================================================

HVJNI_FUNC(void) HVJNI_NAME(initEventBridge)(JNIEnv *env, jclass) {
    if (g_vm == nullptr) {
        env->GetJavaVM(&g_vm);
    }
    if (g_jni_class == nullptr) {
        jclass local = env->FindClass("cn/enaium/hv/Jni");
        if (local == nullptr) return;
        g_jni_class = static_cast<jclass>(env->NewGlobalRef(local));
        env->DeleteLocalRef(local);
    }
    if (g_on_event == nullptr) {
        g_on_event = env->GetStaticMethodID(g_jni_class, "onEvent", "(IJ[BJI)V");
    }
    hv_kmp_set_event_callback(hv_jni_event_cb);
}

// ===========================================================================
// Info and utilities
// ===========================================================================

HVJNI_FUNC(jstring) HVJNI_NAME(version)(JNIEnv *env, jclass) {
    return hv_jni_to_string(env, hv_kmp_version());
}

HVJNI_FUNC(jint) HVJNI_NAME(versionCode)(JNIEnv *, jclass) {
    return hv_kmp_version_code();
}

HVJNI_FUNC(jstring) HVJNI_NAME(strerror)(JNIEnv *env, jclass, jint code) {
    return hv_jni_to_string(env, hv_kmp_strerror(code));
}

HVJNI_FUNC(void) HVJNI_NAME(setLogLevel)(JNIEnv *, jclass, jint level) {
    hv_kmp_set_log_level(level);
}

HVJNI_FUNC(jint) HVJNI_NAME(setLogFile)(JNIEnv *env, jclass, jstring path) {
    if (path == nullptr) return hv_kmp_set_log_file(nullptr);
    std::string p = hv_jni_copy_utf8(env, path);
    return hv_kmp_set_log_file(p.c_str());
}

HVJNI_FUNC(jstring) HVJNI_NAME(base64Encode)(JNIEnv *env, jclass, jbyteArray data) {
    std::vector<uint8_t> bytes = hv_jni_copy_bytes(env, data);
    int cap = ((static_cast<int>(bytes.size()) + 2) / 3) * 4 + 4;
    std::vector<char> out(static_cast<size_t>(cap));
    int n = hv_kmp_base64_encode(bytes.empty() ? nullptr : bytes.data(),
                                 static_cast<int>(bytes.size()), out.data(), cap);
    if (n < 0) return hv_jni_to_string(env, "");
    out[static_cast<size_t>(n)] = '\0';
    return hv_jni_to_string(env, out.data());
}

HVJNI_FUNC(jbyteArray) HVJNI_NAME(base64Decode)(JNIEnv *env, jclass, jstring text) {
    std::string input = hv_jni_copy_utf8(env, text);
    if (input.empty()) return hv_jni_new_byte_array(env, nullptr, 0);
    std::vector<uint8_t> out(input.size() + 3);
    int n = hv_kmp_base64_decode(input.data(), static_cast<int>(input.size()),
                                 out.data(), static_cast<int>(out.size()));
    if (n < 0) return nullptr;
    return hv_jni_new_byte_array(env, out.data(), n);
}

HVJNI_FUNC(jstring) HVJNI_NAME(md5Hex)(JNIEnv *env, jclass, jbyteArray data) {
    std::vector<uint8_t> bytes = hv_jni_copy_bytes(env, data);
    char out[33];
    hv_kmp_md5_hex(bytes.empty() ? nullptr : bytes.data(),
                   static_cast<int>(bytes.size()), out);
    return hv_jni_to_string(env, out);
}

HVJNI_FUNC(jstring) HVJNI_NAME(sha1Hex)(JNIEnv *env, jclass, jbyteArray data) {
    std::vector<uint8_t> bytes = hv_jni_copy_bytes(env, data);
    char out[41];
    hv_kmp_sha1_hex(bytes.empty() ? nullptr : bytes.data(),
                    static_cast<int>(bytes.size()), out);
    return hv_jni_to_string(env, out);
}

HVJNI_FUNC(jlong) HVJNI_NAME(tickMs)(JNIEnv *, jclass) {
    return static_cast<jlong>(hv_kmp_tick_ms());
}

HVJNI_FUNC(jlong) HVJNI_NAME(hrtimeUs)(JNIEnv *, jclass) {
    return static_cast<jlong>(hv_kmp_hrtime_us());
}

HVJNI_FUNC(void) HVJNI_NAME(sleepMs)(JNIEnv *, jclass, jint ms) {
    hv_kmp_sleep_ms(ms);
}

HVJNI_FUNC(jint) HVJNI_NAME(rand)(JNIEnv *, jclass, jint min, jint max) {
    return hv_kmp_rand(min, max);
}

HVJNI_FUNC(jlong) HVJNI_NAME(parseSize)(JNIEnv *env, jclass, jstring text) {
    std::string s = hv_jni_copy_utf8(env, text);
    return static_cast<jlong>(hv_kmp_parse_size(s.c_str()));
}

HVJNI_FUNC(jlong) HVJNI_NAME(parseTime)(JNIEnv *env, jclass, jstring text) {
    std::string s = hv_jni_copy_utf8(env, text);
    return static_cast<jlong>(hv_kmp_parse_time(s.c_str()));
}

// ===========================================================================
// Event loop and timers
// ===========================================================================

HVJNI_FUNC(jlong) HVJNI_NAME(loopNew)(JNIEnv *, jclass) {
    return as_handle(hv_kmp_loop_new());
}

HVJNI_FUNC(void) HVJNI_NAME(loopFree)(JNIEnv *, jclass, jlong ptr) {
    hv_kmp_loop_free(as_ptr(ptr));
}

HVJNI_FUNC(jint) HVJNI_NAME(loopRun)(JNIEnv *, jclass, jlong ptr) {
    return hv_kmp_loop_run(as_ptr(ptr));
}

HVJNI_FUNC(void) HVJNI_NAME(loopStop)(JNIEnv *, jclass, jlong ptr) {
    hv_kmp_loop_stop(as_ptr(ptr));
}

HVJNI_FUNC(jint) HVJNI_NAME(loopStart)(JNIEnv *, jclass, jlong ptr) {
    return hv_kmp_loop_start(as_ptr(ptr));
}

HVJNI_FUNC(void) HVJNI_NAME(loopJoin)(JNIEnv *, jclass, jlong ptr) {
    hv_kmp_loop_join(as_ptr(ptr));
}

HVJNI_FUNC(jint) HVJNI_NAME(loopPost)(JNIEnv *, jclass, jlong ptr, jlong taskId) {
    return hv_kmp_loop_post(as_ptr(ptr), static_cast<int64_t>(taskId));
}

HVJNI_FUNC(jlong) HVJNI_NAME(loopNowMs)(JNIEnv *, jclass, jlong ptr) {
    return static_cast<jlong>(hv_kmp_loop_now_ms(as_ptr(ptr)));
}

HVJNI_FUNC(jlong) HVJNI_NAME(timerAdd)(JNIEnv *, jclass, jlong loop, jint timeoutMs,
                                       jint repeat, jlong timerId) {
    return as_handle(hv_kmp_timer_add(as_ptr(loop), static_cast<uint32_t>(timeoutMs),
                                      static_cast<uint32_t>(repeat),
                                      static_cast<int64_t>(timerId)));
}

HVJNI_FUNC(void) HVJNI_NAME(timerDel)(JNIEnv *, jclass, jlong timer) {
    hv_kmp_timer_del(as_ptr(timer));
}

// ===========================================================================
// TCP
// ===========================================================================

HVJNI_FUNC(jlong) HVJNI_NAME(tcpServerNew)(JNIEnv *env, jclass, jlong loop,
                                           jstring host, jint port, jlong id) {
    std::string h = hv_jni_copy_utf8(env, host);
    return as_handle(hv_kmp_tcp_server_new(as_ptr(loop), h.c_str(), port,
                                           static_cast<int64_t>(id)));
}

HVJNI_FUNC(jint) HVJNI_NAME(tcpServerPort)(JNIEnv *, jclass, jlong server) {
    return hv_kmp_tcp_server_port(as_ptr(server));
}

HVJNI_FUNC(void) HVJNI_NAME(tcpServerClose)(JNIEnv *, jclass, jlong server) {
    hv_kmp_tcp_server_close(as_ptr(server));
}

HVJNI_FUNC(jlong) HVJNI_NAME(tcpClientNew)(JNIEnv *env, jclass, jlong loop,
                                           jstring host, jint port, jint timeoutMs,
                                           jlong id) {
    std::string h = hv_jni_copy_utf8(env, host);
    return as_handle(hv_kmp_tcp_client_new(as_ptr(loop), h.c_str(), port, timeoutMs,
                                           static_cast<int64_t>(id)));
}

HVJNI_FUNC(void) HVJNI_NAME(tcpClientClose)(JNIEnv *, jclass, jlong client) {
    hv_kmp_tcp_client_close(as_ptr(client));
}

HVJNI_FUNC(jint) HVJNI_NAME(tcpWrite)(JNIEnv *env, jclass, jlong conn, jbyteArray data) {
    std::vector<uint8_t> bytes = hv_jni_copy_bytes(env, data);
    return hv_kmp_tcp_write(as_ptr(conn), bytes.empty() ? nullptr : bytes.data(),
                            static_cast<int>(bytes.size()));
}

HVJNI_FUNC(void) HVJNI_NAME(tcpClose)(JNIEnv *, jclass, jlong conn) {
    hv_kmp_tcp_close(as_ptr(conn));
}

HVJNI_FUNC(jstring) HVJNI_NAME(connPeerAddr)(JNIEnv *env, jclass, jlong conn) {
    return hv_jni_to_string(env, hv_kmp_conn_peeraddr(as_ptr(conn)));
}

HVJNI_FUNC(jstring) HVJNI_NAME(connLocalAddr)(JNIEnv *env, jclass, jlong conn) {
    return hv_jni_to_string(env, hv_kmp_conn_localaddr(as_ptr(conn)));
}

// ===========================================================================
// UDP
// ===========================================================================

HVJNI_FUNC(jlong) HVJNI_NAME(udpServerNew)(JNIEnv *env, jclass, jlong loop,
                                           jstring host, jint port, jlong id) {
    std::string h = hv_jni_copy_utf8(env, host);
    return as_handle(hv_kmp_udp_server_new(as_ptr(loop), h.c_str(), port,
                                           static_cast<int64_t>(id)));
}

HVJNI_FUNC(jlong) HVJNI_NAME(udpClientNew)(JNIEnv *env, jclass, jlong loop,
                                           jstring host, jint port, jlong id) {
    std::string h = hv_jni_copy_utf8(env, host);
    return as_handle(hv_kmp_udp_client_new(as_ptr(loop), h.c_str(), port,
                                           static_cast<int64_t>(id)));
}

HVJNI_FUNC(jint) HVJNI_NAME(udpPort)(JNIEnv *, jclass, jlong conn) {
    return hv_kmp_udp_port(as_ptr(conn));
}

HVJNI_FUNC(jint) HVJNI_NAME(udpSend)(JNIEnv *env, jclass, jlong conn, jbyteArray data) {
    std::vector<uint8_t> bytes = hv_jni_copy_bytes(env, data);
    return hv_kmp_udp_send(as_ptr(conn), bytes.empty() ? nullptr : bytes.data(),
                           static_cast<int>(bytes.size()));
}

HVJNI_FUNC(jint) HVJNI_NAME(udpSendTo)(JNIEnv *env, jclass, jlong conn, jstring host,
                                       jint port, jbyteArray data) {
    std::string h = hv_jni_copy_utf8(env, host);
    std::vector<uint8_t> bytes = hv_jni_copy_bytes(env, data);
    return hv_kmp_udp_sendto(as_ptr(conn), h.c_str(), port,
                             bytes.empty() ? nullptr : bytes.data(),
                             static_cast<int>(bytes.size()));
}

HVJNI_FUNC(jstring) HVJNI_NAME(udpPeerAddr)(JNIEnv *env, jclass, jlong conn) {
    return hv_jni_to_string(env, hv_kmp_udp_peeraddr(as_ptr(conn)));
}

// ===========================================================================
// HTTP client
// ===========================================================================

HVJNI_FUNC(jlong) HVJNI_NAME(httpSend)(JNIEnv *env, jclass, jstring method, jstring url,
                                       jstring headers, jbyteArray body, jint timeoutSec) {
    std::string m = hv_jni_copy_utf8(env, method);
    std::string u = hv_jni_copy_utf8(env, url);
    std::string h = hv_jni_copy_utf8(env, headers);
    std::vector<uint8_t> b = hv_jni_copy_bytes(env, body);
    return as_handle(hv_kmp_http_send(m.c_str(), u.c_str(), h.c_str(),
                                      b.empty() ? nullptr : b.data(),
                                      static_cast<int>(b.size()), timeoutSec));
}

HVJNI_FUNC(jint) HVJNI_NAME(httpSendAsync)(JNIEnv *env, jclass, jlong id, jstring method,
                                           jstring url, jstring headers, jbyteArray body,
                                           jint timeoutSec) {
    std::string m = hv_jni_copy_utf8(env, method);
    std::string u = hv_jni_copy_utf8(env, url);
    std::string h = hv_jni_copy_utf8(env, headers);
    std::vector<uint8_t> b = hv_jni_copy_bytes(env, body);
    return hv_kmp_http_send_async(static_cast<int64_t>(id), m.c_str(), u.c_str(), h.c_str(),
                                  b.empty() ? nullptr : b.data(),
                                  static_cast<int>(b.size()), timeoutSec);
}

HVJNI_FUNC(jint) HVJNI_NAME(httpResponseError)(JNIEnv *, jclass, jlong handle) {
    return hv_kmp_http_response_error(
        as_ptr(handle));
}

HVJNI_FUNC(jint) HVJNI_NAME(httpResponseStatus)(JNIEnv *, jclass, jlong handle) {
    return hv_kmp_http_response_status(
        as_ptr(handle));
}

HVJNI_FUNC(jstring) HVJNI_NAME(httpResponseStatusMessage)(JNIEnv *env, jclass, jlong handle) {
    return hv_jni_to_string(env, hv_kmp_http_response_status_message(
        as_ptr(handle)));
}

HVJNI_FUNC(jstring) HVJNI_NAME(httpResponseHeaders)(JNIEnv *env, jclass, jlong handle) {
    return hv_jni_to_string(env, hv_kmp_http_response_headers(
        as_ptr(handle)));
}

HVJNI_FUNC(jbyteArray) HVJNI_NAME(httpResponseBody)(JNIEnv *env, jclass, jlong handle) {
    auto *resp = as_ptr(handle);
    return hv_jni_new_byte_array(env, hv_kmp_http_response_body(resp),
                                 hv_kmp_http_response_body_len(resp));
}

HVJNI_FUNC(void) HVJNI_NAME(httpResponseFree)(JNIEnv *, jclass, jlong handle) {
    hv_kmp_http_response_free(as_ptr(handle));
}

// ===========================================================================
// HTTP server
// ===========================================================================

HVJNI_FUNC(jlong) HVJNI_NAME(httpServerNew)(JNIEnv *env, jclass, jstring host, jint port) {
    std::string h = hv_jni_copy_utf8(env, host);
    return as_handle(hv_kmp_http_server_new(h.c_str(), port));
}

HVJNI_FUNC(jint) HVJNI_NAME(httpServerRoute)(JNIEnv *env, jclass, jlong server,
                                             jstring method, jstring path, jlong routeId) {
    std::string m = hv_jni_copy_utf8(env, method);
    std::string p = hv_jni_copy_utf8(env, path);
    return hv_kmp_http_server_route(as_ptr(server),
                                    m.c_str(), p.c_str(), static_cast<int64_t>(routeId));
}

HVJNI_FUNC(jint) HVJNI_NAME(httpServerStart)(JNIEnv *, jclass, jlong server) {
    return hv_kmp_http_server_start(as_ptr(server));
}

HVJNI_FUNC(jint) HVJNI_NAME(httpServerPort)(JNIEnv *, jclass, jlong server) {
    return hv_kmp_http_server_port(as_ptr(server));
}

HVJNI_FUNC(void) HVJNI_NAME(httpServerStop)(JNIEnv *, jclass, jlong server) {
    hv_kmp_http_server_stop(as_ptr(server));
}

HVJNI_FUNC(void) HVJNI_NAME(httpServerFree)(JNIEnv *, jclass, jlong server) {
    hv_kmp_http_server_free(as_ptr(server));
}

HVJNI_FUNC(jstring) HVJNI_NAME(httpRequestMethod)(JNIEnv *env, jclass, jlong req) {
    return hv_jni_to_string(env, hv_kmp_http_req_method(as_ptr(req)));
}

HVJNI_FUNC(jstring) HVJNI_NAME(httpRequestUrl)(JNIEnv *env, jclass, jlong req) {
    return hv_jni_to_string(env, hv_kmp_http_req_url(as_ptr(req)));
}

HVJNI_FUNC(jstring) HVJNI_NAME(httpRequestPath)(JNIEnv *env, jclass, jlong req) {
    return hv_jni_to_string(env, hv_kmp_http_req_path(as_ptr(req)));
}

HVJNI_FUNC(jstring) HVJNI_NAME(httpRequestParam)(JNIEnv *env, jclass, jlong req, jstring key) {
    std::string k = hv_jni_copy_utf8(env, key);
    return hv_jni_to_string(env, hv_kmp_http_req_param(as_ptr(req), k.c_str()));
}

HVJNI_FUNC(jstring) HVJNI_NAME(httpRequestHeader)(JNIEnv *env, jclass, jlong req, jstring key) {
    std::string k = hv_jni_copy_utf8(env, key);
    return hv_jni_to_string(env, hv_kmp_http_req_header(as_ptr(req), k.c_str()));
}

HVJNI_FUNC(jstring) HVJNI_NAME(httpRequestHeaders)(JNIEnv *env, jclass, jlong req) {
    return hv_jni_to_string(env, hv_kmp_http_req_headers(as_ptr(req)));
}

HVJNI_FUNC(jbyteArray) HVJNI_NAME(httpRequestBody)(JNIEnv *env, jclass, jlong req) {
    void *p = as_ptr(req);
    return hv_jni_new_byte_array(env, hv_kmp_http_req_body(p), hv_kmp_http_req_body_len(p));
}

HVJNI_FUNC(void) HVJNI_NAME(httpRespond)(JNIEnv *env, jclass, jlong req, jint status,
                                         jstring headers, jbyteArray body) {
    std::string h = hv_jni_copy_utf8(env, headers);
    std::vector<uint8_t> b = hv_jni_copy_bytes(env, body);
    hv_kmp_http_respond(as_ptr(req), status, h.c_str(),
                        b.empty() ? nullptr : b.data(), static_cast<int>(b.size()));
}

// ===========================================================================
// Generic extended operation bridge
// ===========================================================================

HVJNI_FUNC(jlong) HVJNI_NAME(rawCall)(JNIEnv *env, jclass, jint op, jlong h, jlong a, jlong b,
                                     jlong c, jlong d, jstring s1, jstring s2, jbyteArray data) {
    std::string s1v = hv_jni_copy_utf8(env, s1);
    std::string s2v = hv_jni_copy_utf8(env, s2);
    std::vector<uint8_t> bytes = hv_jni_copy_bytes(env, data);
    return static_cast<jlong>(hv_kmp_call_long(
        static_cast<int>(op), static_cast<int64_t>(h), static_cast<int64_t>(a),
        static_cast<int64_t>(b), static_cast<int64_t>(c), static_cast<int64_t>(d),
        s1 != nullptr ? s1v.c_str() : nullptr,
        s2 != nullptr ? s2v.c_str() : nullptr,
        data != nullptr ? bytes.data() : nullptr, static_cast<int>(bytes.size())));
}

HVJNI_FUNC(jstring) HVJNI_NAME(rawCallString)(JNIEnv *env, jclass, jint op, jlong h, jlong a,
                                             jlong b, jlong c, jlong d, jstring s1, jstring s2,
                                             jbyteArray data) {
    std::string s1v = hv_jni_copy_utf8(env, s1);
    std::string s2v = hv_jni_copy_utf8(env, s2);
    std::vector<uint8_t> bytes = hv_jni_copy_bytes(env, data);
    const char *result = hv_kmp_call_string(
        static_cast<int>(op), static_cast<int64_t>(h), static_cast<int64_t>(a),
        static_cast<int64_t>(b), static_cast<int64_t>(c), static_cast<int64_t>(d),
        s1 != nullptr ? s1v.c_str() : nullptr,
        s2 != nullptr ? s2v.c_str() : nullptr,
        data != nullptr ? bytes.data() : nullptr, static_cast<int>(bytes.size()));
    return hv_jni_to_string(env, result);
}

HVJNI_FUNC(jbyteArray) HVJNI_NAME(rawCallBytes)(JNIEnv *env, jclass, jint op, jlong h, jlong a,
                                               jlong b, jlong c, jlong d, jstring s1, jstring s2,
                                               jbyteArray data) {
    std::string s1v = hv_jni_copy_utf8(env, s1);
    std::string s2v = hv_jni_copy_utf8(env, s2);
    std::vector<uint8_t> bytes = hv_jni_copy_bytes(env, data);
    int out_len = 0;
    const void *result = hv_kmp_call_bytes(
        static_cast<int>(op), static_cast<int64_t>(h), static_cast<int64_t>(a),
        static_cast<int64_t>(b), static_cast<int64_t>(c), static_cast<int64_t>(d),
        s1 != nullptr ? s1v.c_str() : nullptr,
        s2 != nullptr ? s2v.c_str() : nullptr,
        data != nullptr ? bytes.data() : nullptr, static_cast<int>(bytes.size()), &out_len);
    if (result == nullptr) return nullptr;
    return hv_jni_new_byte_array(env, result, static_cast<jsize>(out_len));
}

}  // extern "C"
