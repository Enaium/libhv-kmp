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

#include "hv_kmp_shim.h"

#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstdio>
#include <cstring>
#include <functional>
#include <list>
#include <map>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <unordered_map>
#include <vector>

#include "hbase.h"
#include "herr.h"
#include "hlog.h"
#include "hloop.h"
#include "hsocket.h"
#include "hssl.h"
#include "hsysinfo.h"
#include "htime.h"
#include "hurl.h"
#include "hversion.h"
#include "hdir.h"
#include "nlog.h"
#include "unpack.h"
#include "base64.h"
#include "md5.h"
#include "sha1.h"

#include "HttpClient.h"
#include "HttpMessage.h"
#include "HttpResponseWriter.h"
#include "HttpServer.h"
#include "HttpService.h"
#include "WebSocketChannel.h"
#include "WebSocketClient.h"
#include "WebSocketServer.h"
#include "httpdef.h"
#include "mqtt_client.h"
#include "mqtt_protocol.h"
#include "dns.h"
#include "icmp.h"
#include "ftp.h"
#include "smtp.h"

namespace {

std::atomic<hv_kmp_event_cb> g_event_cb{nullptr};

void cleanup_io_state(hio_t* io);
void cleanup_loop_state(hloop_t* loop);
void cleanup_loop_settings(hloop_t* loop);

void deliver(int kind, int64_t id, const void* data, int len, int64_t code, int error) {
    hv_kmp_event_cb cb = g_event_cb.load(std::memory_order_acquire);
    if (cb != nullptr) {
        cb(kind, id, data, len, code, error);
    }
}

// libhv's default logger writes to a `libhv.YYYYMMDD.log` file in the current
// directory whenever its handler is null. A library should not create log
// files behind the caller's back, so the first shim call installs a stdout
// handler at SILENT level; Hv.setLogLevel()/Hv.setLogFile() then opt in.
void ensure_logger_configured() {
    static std::once_flag once;
    std::call_once(once, []() {
        logger_t* logger = hv_default_logger();
        logger_set_handler(logger, stdout_logger);
        logger_set_level(logger, LOG_LEVEL_SILENT);
    });
}

// ---------------------------------------------------------------------------
// Header text <-> map helpers
// ---------------------------------------------------------------------------

std::string trim(const std::string& s) {
    size_t begin = 0;
    while (begin < s.size() && (s[begin] == ' ' || s[begin] == '\t')) ++begin;
    size_t end = s.size();
    while (end > begin && (s[end - 1] == ' ' || s[end - 1] == '\t' || s[end - 1] == '\r')) --end;
    return s.substr(begin, end - begin);
}

template <typename Map>
void apply_headers_text(Map& headers, const char* text) {
    if (text == nullptr) return;
    const char* p = text;
    while (*p != '\0') {
        const char* eol = std::strchr(p, '\n');
        size_t len = eol != nullptr ? static_cast<size_t>(eol - p) : std::strlen(p);
        std::string line(p, len);
        size_t colon = line.find(':');
        if (colon != std::string::npos) {
            std::string key = trim(line.substr(0, colon));
            std::string value = trim(line.substr(colon + 1));
            if (!key.empty()) {
                headers[key] = value;
            }
        }
        if (eol == nullptr) break;
        p = eol + 1;
    }
}

template <typename Map>
std::string headers_to_text(const Map& headers) {
    std::string out;
    for (const auto& kv : headers) {
        out += kv.first;
        out += ": ";
        out += kv.second;
        out += "\r\n";
    }
    return out;
}

uint16_t clamp_timeout(int timeout_sec) {
    if (timeout_sec <= 0) return DEFAULT_HTTP_TIMEOUT;
    if (timeout_sec > 65535) return 65535;
    return static_cast<uint16_t>(timeout_sec);
}

// ---------------------------------------------------------------------------
// Event loop background runner
// ---------------------------------------------------------------------------

std::mutex g_loop_mutex;
std::condition_variable g_loop_cv;

struct LoopRunState {
    std::thread* thread = nullptr;       // runner started by hv_kmp_loop_start()
    bool start_reserved = false;         // hv_kmp_loop_start() in progress
    bool running = false;                // inside hloop_run()
    std::thread::id runner{};
    bool free_pending = false;           // free requested from the loop thread
};

std::unordered_map<hloop_t*, LoopRunState> g_loop_states;

// ---------------------------------------------------------------------------
// Timer registry (callback has no userdata argument, so map timer -> id)
// ---------------------------------------------------------------------------

struct TimerInfo {
    int64_t timer_id;
    uint32_t repeat;
    hloop_t* loop;
};

std::mutex g_timer_mutex;
std::unordered_map<htimer_t*, TimerInfo> g_timers;

void destroy_loop_native(hloop_t* loop) {
    {
        // libhv frees timer structs in hloop_free; drop our bookkeeping first.
        std::lock_guard<std::mutex> lock(g_timer_mutex);
        for (auto it = g_timers.begin(); it != g_timers.end();) {
            if (it->second.loop == loop) {
                it = g_timers.erase(it);
            } else {
                ++it;
            }
        }
    }
    cleanup_loop_state(loop);
    hloop_t* freed_loop = loop;
    hloop_free(&loop);
    cleanup_loop_settings(freed_loop);
}

void hv_kmp_timer_cb(htimer_t* timer) {
    TimerInfo info{0, 0, nullptr};
    {
        std::lock_guard<std::mutex> lock(g_timer_mutex);
        auto it = g_timers.find(timer);
        if (it == g_timers.end()) return;
        info = it->second;
        if (info.repeat == 1) {
            g_timers.erase(it);
        }
    }
    deliver(HV_KMP_EVENT_TIMER, info.timer_id, nullptr, 0, 0, 0);
}

void hv_kmp_task_cb(hevent_t* ev) {
    deliver(HV_KMP_EVENT_TASK, static_cast<int64_t>(ev->event_id), nullptr, 0, 0, 0);
}

// ---------------------------------------------------------------------------
// TCP/UDP callbacks
// ---------------------------------------------------------------------------

int64_t io_owner_id(hio_t* io) {
    return static_cast<int64_t>(reinterpret_cast<intptr_t>(hevent_userdata(io)));
}

void tcp_read_cb(hio_t* io, void* buf, int readbytes) {
    deliver(HV_KMP_EVENT_TCP_READ, io_owner_id(io), buf, readbytes,
            static_cast<int64_t>(reinterpret_cast<intptr_t>(io)), 0);
}

void tcp_write_cb(hio_t* io, const void* buf, int writebytes) {
    deliver(HV_KMP_EVENT_TCP_WRITE, io_owner_id(io), buf, writebytes,
            static_cast<int64_t>(reinterpret_cast<intptr_t>(io)), writebytes);
}

void tcp_close_cb(hio_t* io) {
    hio_close_upstream(io);
    deliver(HV_KMP_EVENT_TCP_CLOSE, io_owner_id(io), nullptr, 0,
            static_cast<int64_t>(reinterpret_cast<intptr_t>(io)), hio_error(io));
    cleanup_io_state(io);
}

void tcp_accept_cb(hio_t* io) {
    hio_setcb_read(io, tcp_read_cb);
    hio_setcb_write(io, tcp_write_cb);
    hio_setcb_close(io, tcp_close_cb);
    deliver(HV_KMP_EVENT_TCP_ACCEPT, io_owner_id(io), nullptr, 0,
            static_cast<int64_t>(reinterpret_cast<intptr_t>(io)), 0);
    // Arm reads only after the accept handler ran: hio_setup_tcp_upstream()
    // replaces the read callback and must not see bytes before its upstream
    // connection completes (hio_write on a connecting socket closes it).
    if (!hio_is_closed(io) && hio_get_upstream(io) == nullptr) {
        hio_read(io);
    }
}

void tcp_connect_cb(hio_t* io) {
    hio_setcb_read(io, tcp_read_cb);
    hio_setcb_write(io, tcp_write_cb);
    deliver(HV_KMP_EVENT_TCP_CONNECT, io_owner_id(io), nullptr, 0,
            static_cast<int64_t>(reinterpret_cast<intptr_t>(io)), 0);
    if (!hio_is_closed(io) && hio_get_upstream(io) == nullptr) {
        hio_read(io);
    }
}

void udp_read_cb(hio_t* io, void* buf, int readbytes) {
    deliver(HV_KMP_EVENT_UDP_MESSAGE, io_owner_id(io), buf, readbytes,
            static_cast<int64_t>(reinterpret_cast<intptr_t>(io)), 0);
}

int socket_local_port(int fd) {
    if (fd < 0) return -1;
    sockaddr_u addr;
    std::memset(&addr, 0, sizeof(addr));
    socklen_t len = sizeof(addr);
    if (getsockname(fd, &addr.sa, &len) != 0) return -1;
    return static_cast<int>(sockaddr_port(&addr));
}

void format_addr(struct sockaddr* addr, char* buf, int len) {
    if (len <= 0) return;
    if (addr == nullptr) {
        buf[0] = '\0';
        return;
    }
    // sockaddr_str() forwards len into inet_ntop(), whose destination is its
    // own char[SOCKADDR_STRLEN] buffer. Passing a larger caller capacity trips
    // glibc's fortified inet_ntop check on Linux.
    if (len > static_cast<int>(SOCKADDR_STRLEN)) len = static_cast<int>(SOCKADDR_STRLEN);
    sockaddr_str(reinterpret_cast<sockaddr_u*>(addr), buf, len);
}

}  // namespace

extern "C" {

// ===========================================================================
// Event callback
// ===========================================================================

void hv_kmp_set_event_callback(hv_kmp_event_cb cb) {
    ensure_logger_configured();
    g_event_cb.store(cb, std::memory_order_release);
}

// ===========================================================================
// Info, logging and utilities
// ===========================================================================

const char* hv_kmp_version(void) {
    // hv_compile_version() encodes the compile timestamp; hv_version() is the
    // actual release string from hversion.h.
    return hv_version();
}

int hv_kmp_version_code(void) {
    return version_atoi(hv_version());
}

const char* hv_kmp_strerror(int code) {
    return hv_strerror(code);
}

void hv_kmp_set_log_level(int level) {
    ensure_logger_configured();
    logger_set_level(hv_default_logger(), level);
}

int hv_kmp_set_log_file(const char* path) {
    ensure_logger_configured();
    logger_t* logger = hv_default_logger();
    if (path != nullptr && path[0] != '\0') {
        logger_set_file(logger, path);
        logger_set_handler(logger, file_logger);
    } else {
        logger_set_handler(logger, stdout_logger);
        logger_enable_color(logger, 1);
    }
    return 0;
}

int hv_kmp_base64_encode(const void* in, int inlen, char* out, int outcap) {
    if (out == nullptr || outcap <= 0) return -1;
    if (inlen <= 0 || in == nullptr) {
        out[0] = '\0';
        return 0;
    }
    if (outcap < ((inlen + 2) / 3) * 4 + 1) return -1;
    int n = hv_base64_encode(static_cast<const unsigned char*>(in),
                             static_cast<unsigned int>(inlen), out);
    if (n < 0) return n;
    if (n < outcap) out[n] = '\0';
    return n;
}

int hv_kmp_base64_decode(const void* in, int inlen, void* out, int outcap) {
    if (in == nullptr || inlen <= 0) return 0;
    if (out == nullptr || outcap <= 0) return -1;
    // Maximum number of bytes written by hv_base64_decode for inlen chars.
    int required = (inlen / 4) * 3 + ((inlen % 4) * 3 + 3) / 4;
    if (outcap < required) return -1;
    int n = hv_base64_decode(static_cast<const char*>(in),
                             static_cast<unsigned int>(inlen),
                             static_cast<unsigned char*>(out));
    return n;
}

void hv_kmp_md5_hex(const void* in, int inlen, char* out) {
    if (out == nullptr) return;
    static const unsigned char empty = 0;
    const unsigned char* data = in != nullptr ? static_cast<const unsigned char*>(in) : &empty;
    hv_md5_hex(const_cast<unsigned char*>(data),
               static_cast<unsigned int>(inlen > 0 ? inlen : 0), out, 33);
}

void hv_kmp_sha1_hex(const void* in, int inlen, char* out) {
    if (out == nullptr) return;
    static const unsigned char empty = 0;
    const unsigned char* data = in != nullptr ? static_cast<const unsigned char*>(in) : &empty;
    hv_sha1_hex(const_cast<unsigned char*>(data),
                static_cast<uint32_t>(inlen > 0 ? inlen : 0), out, 41);
}

uint32_t hv_kmp_tick_ms(void) {
    return gettick_ms();
}

uint64_t hv_kmp_hrtime_us(void) {
    return static_cast<uint64_t>(gethrtime_us());
}

void hv_kmp_sleep_ms(int ms) {
    if (ms > 0) hv_msleep(ms);
}

int hv_kmp_rand(int min, int max) {
    return hv_rand(min, max);
}

uint64_t hv_kmp_parse_size(const char* str) {
    if (str == nullptr) return 0;
    return static_cast<uint64_t>(hv_parse_size(str));
}

int64_t hv_kmp_parse_time(const char* str) {
    if (str == nullptr) return 0;
    return static_cast<int64_t>(hv_parse_time(str));
}

// ===========================================================================
// Event loop and timers
// ===========================================================================

void* hv_kmp_loop_new(void) {
    ensure_logger_configured();
    // No HLOOP_FLAG_AUTO_FREE: the loop is freed explicitly after stopping.
    return hloop_new(0);
}

namespace {

int run_loop_tracked(hloop_t* loop) {
    {
        std::lock_guard<std::mutex> lock(g_loop_mutex);
        auto& st = g_loop_states[loop];
        if (st.running) return -2;
        st.running = true;
        st.runner = std::this_thread::get_id();
    }
    int ret = hloop_run(loop);
    bool should_free = false;
    std::thread* self_thread = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_loop_mutex);
        auto it = g_loop_states.find(loop);
        if (it != g_loop_states.end()) {
            it->second.running = false;
            it->second.runner = std::thread::id();
            should_free = it->second.free_pending;
            it->second.free_pending = false;
            if (should_free && it->second.thread != nullptr) {
                self_thread = it->second.thread;
                it->second.thread = nullptr;
            }
        }
        g_loop_cv.notify_all();
    }
    if (self_thread != nullptr) {
        // This thread is represented by self_thread; detach/delete its handle
        // instead of joining itself.
        if (self_thread->joinable()) self_thread->detach();
        delete self_thread;
    }
    if (should_free) {
        destroy_loop_native(loop);
        std::lock_guard<std::mutex> lock(g_loop_mutex);
        g_loop_states.erase(loop);
        g_loop_cv.notify_all();
    }
    return ret;
}

}  // namespace

void hv_kmp_loop_free(void* loop_ptr) {
    if (loop_ptr == nullptr) return;
    hloop_t* loop = static_cast<hloop_t*>(loop_ptr);
    hloop_stop(loop);

    std::thread* thread = nullptr;
    bool free_now = false;
    {
        std::unique_lock<std::mutex> lock(g_loop_mutex);
        auto it = g_loop_states.find(loop);
        if (it != g_loop_states.end()) {
            if (it->second.running) {
                if (it->second.runner == std::this_thread::get_id()) {
                    // Called from a loop callback: defer destruction until
                    // hloop_run() returns on this thread.
                    it->second.free_pending = true;
                    return;
                }
                g_loop_cv.wait(lock, [&]() {
                    auto jt = g_loop_states.find(loop);
                    return jt == g_loop_states.end() || !jt->second.running;
                });
                it = g_loop_states.find(loop);
                if (it == g_loop_states.end()) return;
            }
            thread = it->second.thread;
            it->second.thread = nullptr;
        }
        free_now = true;
    }
    if (thread != nullptr) {
        if (thread->joinable()) {
            if (thread->get_id() == std::this_thread::get_id()) {
                thread->detach();
            } else {
                thread->join();
            }
        }
        delete thread;
    }
    if (free_now) {
        destroy_loop_native(loop);
        std::lock_guard<std::mutex> lock(g_loop_mutex);
        g_loop_states.erase(loop);
        g_loop_cv.notify_all();
    }
}

int hv_kmp_loop_run(void* loop_ptr) {
    if (loop_ptr == nullptr) return -1;
    return run_loop_tracked(static_cast<hloop_t*>(loop_ptr));
}

void hv_kmp_loop_stop(void* loop_ptr) {
    if (loop_ptr == nullptr) return;
    hloop_stop(static_cast<hloop_t*>(loop_ptr));
}

int hv_kmp_loop_start(void* loop_ptr) {
    if (loop_ptr == nullptr) return -1;
    hloop_t* loop = static_cast<hloop_t*>(loop_ptr);
    {
        std::lock_guard<std::mutex> lock(g_loop_mutex);
        auto& st = g_loop_states[loop];
        if (st.start_reserved || st.running || st.thread != nullptr) return -1;
        st.start_reserved = true;
    }
    std::thread* thread = new std::thread([loop]() { run_loop_tracked(loop); });
    {
        std::lock_guard<std::mutex> lock(g_loop_mutex);
        auto& st = g_loop_states[loop];
        st.thread = thread;
        st.start_reserved = false;
    }
    // Wait until hloop_run() has set the loop status to RUNNING so a
    // subsequent loop_stop() cannot race with the thread's startup.
    for (int i = 0; i < 5000; ++i) {
        if (hloop_status(loop) == HLOOP_STATUS_RUNNING) return 0;
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    return -1;
}

void hv_kmp_loop_join(void* loop_ptr) {
    if (loop_ptr == nullptr) return;
    hloop_t* loop = static_cast<hloop_t*>(loop_ptr);
    std::thread* thread = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_loop_mutex);
        auto it = g_loop_states.find(loop);
        if (it == g_loop_states.end()) return;
        if (it->second.running && it->second.runner == std::this_thread::get_id()) return;
        thread = it->second.thread;
        it->second.thread = nullptr;
    }
    if (thread != nullptr) {
        if (thread->joinable()) {
            if (thread->get_id() == std::this_thread::get_id()) {
                thread->detach();
            } else {
                thread->join();
            }
        }
        delete thread;
    }
}

int hv_kmp_loop_post(void* loop_ptr, int64_t task_id) {
    if (loop_ptr == nullptr) return -1;
    hevent_t ev;
    std::memset(&ev, 0, sizeof(ev));
    ev.loop = static_cast<hloop_t*>(loop_ptr);
    ev.event_type = HEVENT_TYPE_CUSTOM;
    ev.event_id = static_cast<uint64_t>(task_id);
    ev.cb = hv_kmp_task_cb;
    hloop_post_event(static_cast<hloop_t*>(loop_ptr), &ev);
    return 0;
}

uint64_t hv_kmp_loop_now_ms(void* loop_ptr) {
    if (loop_ptr == nullptr) return 0;
    return hloop_now_ms(static_cast<hloop_t*>(loop_ptr));
}

void* hv_kmp_timer_add(void* loop_ptr, uint32_t timeout_ms, uint32_t repeat, int64_t timer_id) {
    if (loop_ptr == nullptr || timeout_ms == 0) return nullptr;
    // Hold the registry lock across htimer_add so a timer that fires
    // immediately on another thread cannot miss its registry entry.
    std::lock_guard<std::mutex> lock(g_timer_mutex);
    htimer_t* timer = htimer_add(static_cast<hloop_t*>(loop_ptr), hv_kmp_timer_cb, timeout_ms, repeat);
    if (timer == nullptr) return nullptr;
    g_timers[timer] = TimerInfo{timer_id, repeat, static_cast<hloop_t*>(loop_ptr)};
    return timer;
}

void hv_kmp_timer_del(void* timer_ptr) {
    if (timer_ptr == nullptr) return;
    htimer_t* timer = static_cast<htimer_t*>(timer_ptr);
    std::lock_guard<std::mutex> lock(g_timer_mutex);
    auto it = g_timers.find(timer);
    // If the entry was already removed the one-shot timer already fired and
    // libhv has freed it; htimer_del would touch freed memory.
    if (it == g_timers.end()) return;
    g_timers.erase(it);
    htimer_del(timer);
}

// ===========================================================================
// TCP
// ===========================================================================

void* hv_kmp_tcp_server_new(void* loop_ptr, const char* host, int port, int64_t id) {
    ensure_logger_configured();
    if (loop_ptr == nullptr) return nullptr;
    const char* bind_host = (host != nullptr && host[0] != '\0') ? host : "0.0.0.0";
    // Build the listener manually (instead of hloop_create_tcp_server) so the
    // server id is stored before hio_accept() arms the listener; otherwise a
    // loop already running on another thread could accept a connection whose
    // inherited userdata is still 0.
    hio_t* io = hio_create_socket(static_cast<hloop_t*>(loop_ptr), bind_host, port,
                                  HIO_TYPE_TCP, HIO_SERVER_SIDE);
    if (io == nullptr) return nullptr;
    hevent_set_userdata(io, reinterpret_cast<void*>(static_cast<intptr_t>(id)));
    hio_setcb_accept(io, tcp_accept_cb);
    if (hio_accept(io) != 0) {
        hio_close(io);
        return nullptr;
    }
    return io;
}

int hv_kmp_tcp_server_port(void* server_ptr) {
    if (server_ptr == nullptr) return -1;
    hio_t* io = static_cast<hio_t*>(server_ptr);
    return socket_local_port(hio_fd(io));
}

void hv_kmp_tcp_server_close(void* server_ptr) {
    if (server_ptr == nullptr) return;
    hio_close(static_cast<hio_t*>(server_ptr));
}

void* hv_kmp_tcp_client_new(void* loop_ptr, const char* host, int port, int timeout_ms, int64_t id) {
    ensure_logger_configured();
    if (loop_ptr == nullptr || host == nullptr) return nullptr;
    hio_t* io = hio_create_socket(static_cast<hloop_t*>(loop_ptr), host, port,
                                  HIO_TYPE_TCP, HIO_CLIENT_SIDE);
    if (io == nullptr) return nullptr;
    hevent_set_userdata(io, reinterpret_cast<void*>(static_cast<intptr_t>(id)));
    hio_setcb_connect(io, tcp_connect_cb);
    hio_setcb_close(io, tcp_close_cb);
    if (timeout_ms > 0) {
        hio_set_connect_timeout(io, timeout_ms);
    }
    int ret = hio_connect(io);
    if (ret != 0) {
        // hio_connect() already scheduled the close; the caller treats NULL as
        // an immediate failure and unregisters its id, so the queued close
        // event is ignored.
        return nullptr;
    }
    return io;
}

void hv_kmp_tcp_client_close(void* client_ptr) {
    if (client_ptr == nullptr) return;
    hio_close(static_cast<hio_t*>(client_ptr));
}

int hv_kmp_tcp_write(void* conn_ptr, const void* data, int len) {
    if (conn_ptr == nullptr) return -1;
    if (len <= 0 || data == nullptr) return 0;
    return hio_write(static_cast<hio_t*>(conn_ptr), data, static_cast<size_t>(len));
}

void hv_kmp_tcp_close(void* conn_ptr) {
    if (conn_ptr == nullptr) return;
    hio_close(static_cast<hio_t*>(conn_ptr));
}

const char* hv_kmp_conn_peeraddr(void* conn_ptr) {
    static thread_local char buf[SOCKADDR_STRLEN + 16];
    if (conn_ptr == nullptr) return "";
    format_addr(hio_peeraddr(static_cast<hio_t*>(conn_ptr)), buf, sizeof(buf));
    return buf;
}

const char* hv_kmp_conn_localaddr(void* conn_ptr) {
    static thread_local char buf[SOCKADDR_STRLEN + 16];
    if (conn_ptr == nullptr) return "";
    format_addr(hio_localaddr(static_cast<hio_t*>(conn_ptr)), buf, sizeof(buf));
    return buf;
}

// ===========================================================================
// UDP
// ===========================================================================

void* hv_kmp_udp_server_new(void* loop_ptr, const char* host, int port, int64_t id) {
    ensure_logger_configured();
    if (loop_ptr == nullptr) return nullptr;
    const char* bind_host = (host != nullptr && host[0] != '\0') ? host : "0.0.0.0";
    hio_t* io = hloop_create_udp_server(static_cast<hloop_t*>(loop_ptr), bind_host, port);
    if (io == nullptr) return nullptr;
    hevent_set_userdata(io, reinterpret_cast<void*>(static_cast<intptr_t>(id)));
    hio_setcb_read(io, udp_read_cb);
    hio_read(io);
    return io;
}

void* hv_kmp_udp_client_new(void* loop_ptr, const char* host, int port, int64_t id) {
    ensure_logger_configured();
    if (loop_ptr == nullptr || host == nullptr) return nullptr;
    hio_t* io = hloop_create_udp_client(static_cast<hloop_t*>(loop_ptr), host, port);
    if (io == nullptr) return nullptr;
    hevent_set_userdata(io, reinterpret_cast<void*>(static_cast<intptr_t>(id)));
    hio_setcb_read(io, udp_read_cb);
    hio_read(io);
    return io;
}

int hv_kmp_udp_port(void* conn_ptr) {
    if (conn_ptr == nullptr) return -1;
    return socket_local_port(hio_fd(static_cast<hio_t*>(conn_ptr)));
}

int hv_kmp_udp_send(void* conn_ptr, const void* data, int len) {
    if (conn_ptr == nullptr) return -1;
    if (len <= 0 || data == nullptr) return 0;
    return hio_write(static_cast<hio_t*>(conn_ptr), data, static_cast<size_t>(len));
}

int hv_kmp_udp_sendto(void* conn_ptr, const char* host, int port, const void* data, int len) {
    if (conn_ptr == nullptr || host == nullptr || len < 0) return -1;
    sockaddr_u addr;
    std::memset(&addr, 0, sizeof(addr));
    if (sockaddr_set_ipport(&addr, host, port) != 0) return -1;
    if (len == 0 || data == nullptr) return 0;
    return hio_sendto(static_cast<hio_t*>(conn_ptr), data, static_cast<size_t>(len), &addr.sa);
}

const char* hv_kmp_udp_peeraddr(void* conn_ptr) {
    static thread_local char buf[SOCKADDR_STRLEN + 16];
    if (conn_ptr == nullptr) return "";
    format_addr(hio_peeraddr(static_cast<hio_t*>(conn_ptr)), buf, sizeof(buf));
    return buf;
}

// ===========================================================================
// HTTP client
// ===========================================================================

}  // extern "C"

struct hv_kmp_http_response {
    int error = ERR_OK;
    int status = 0;
    std::string status_message;
    std::string headers;
    std::string cookies;
    std::string body;
};

std::string cookies_to_text(const http_cookies& cookies) {
    std::string out;
    for (const auto& c : cookies) {
        out += c.name;
        out += '\t';
        out += c.value;
        out += '\t';
        out += c.path;
        out += '\t';
        out += c.domain;
        out += '\t';
        out += c.expires;
        out += '\t';
        out += std::to_string(c.max_age);
        out += '\t';
        out += c.secure ? "1" : "0";
        out += '\t';
        out += c.httponly ? "1" : "0";
        out += '\n';
    }
    return out;
}

namespace {

void fill_response(hv_kmp_http_response* out, HttpResponse& resp) {
    out->error = ERR_OK;
    out->status = static_cast<int>(resp.status_code);
    const char* message = resp.status_message();
    out->status_message = message != nullptr ? message : "";
    out->headers = headers_to_text(resp.headers);
    out->cookies = cookies_to_text(resp.cookies);
    out->body = resp.body;
}

void do_http_send(const char* method, const char* url, const char* headers_text,
                  const void* body, int body_len, int timeout_sec,
                  HttpResponse& resp, int& result) {
    HttpRequest req;
    req.method = http_method_enum(method != nullptr ? method : "GET");
    if (url != nullptr) req.url = url;
    uint16_t timeout = clamp_timeout(timeout_sec);
    req.timeout = timeout;
    req.connect_timeout = timeout;
    apply_headers_text(req.headers, headers_text);
    if (body != nullptr && body_len > 0) {
        req.body.assign(static_cast<const char*>(body), static_cast<size_t>(body_len));
    }
    result = http_client_send(&req, &resp);
}

}  // namespace

extern "C" {

void* hv_kmp_http_send(const char* method, const char* url,
                       const char* headers_text, const void* body,
                       int body_len, int timeout_sec) {
    ensure_logger_configured();
    auto* out = new hv_kmp_http_response();
    HttpResponse resp;
    int result = ERR_OK;
    do_http_send(method, url, headers_text, body, body_len, timeout_sec, resp, result);
    if (result != ERR_OK) {
        out->error = result;
        return out;
    }
    fill_response(out, resp);
    return out;
}

int hv_kmp_http_send_async(int64_t request_id, const char* method, const char* url,
                           const char* headers_text, const void* body,
                           int body_len, int timeout_sec) {
    ensure_logger_configured();
    HttpRequestPtr req = std::make_shared<HttpRequest>();
    req->method = http_method_enum(method != nullptr ? method : "GET");
    if (url != nullptr) req->url = url;
    uint16_t timeout = clamp_timeout(timeout_sec);
    req->timeout = timeout;
    req->connect_timeout = timeout;
    apply_headers_text(req->headers, headers_text);
    if (body != nullptr && body_len > 0) {
        req->body.assign(static_cast<const char*>(body), static_cast<size_t>(body_len));
    }
    int ret = http_client_send_async(req, [request_id](const HttpResponsePtr& resp) {
        hv_kmp_http_response out;
        if (resp) {
            fill_response(&out, *resp);
        } else {
            out.error = ERR_RESPONSE;
        }
        deliver(HV_KMP_EVENT_HTTP_RESPONSE, request_id, nullptr, 0,
                static_cast<int64_t>(reinterpret_cast<intptr_t>(&out)), 0);
    });
    return ret;
}

int hv_kmp_http_response_error(const void* resp_ptr) {
    auto* resp = static_cast<const hv_kmp_http_response*>(resp_ptr);
    return resp != nullptr ? resp->error : ERR_NULL_POINTER;
}

int hv_kmp_http_response_status(const void* resp_ptr) {
    auto* resp = static_cast<const hv_kmp_http_response*>(resp_ptr);
    return resp != nullptr ? resp->status : 0;
}

const char* hv_kmp_http_response_status_message(const void* resp_ptr) {
    auto* resp = static_cast<const hv_kmp_http_response*>(resp_ptr);
    return resp != nullptr ? resp->status_message.c_str() : "";
}

const char* hv_kmp_http_response_headers(const void* resp_ptr) {
    auto* resp = static_cast<const hv_kmp_http_response*>(resp_ptr);
    return resp != nullptr ? resp->headers.c_str() : "";
}

const void* hv_kmp_http_response_body(const void* resp_ptr) {
    auto* resp = static_cast<const hv_kmp_http_response*>(resp_ptr);
    return resp != nullptr ? resp->body.data() : nullptr;
}

int hv_kmp_http_response_body_len(const void* resp_ptr) {
    auto* resp = static_cast<const hv_kmp_http_response*>(resp_ptr);
    return resp != nullptr ? static_cast<int>(resp->body.size()) : 0;
}

void hv_kmp_http_response_free(void* resp_ptr) {
    delete static_cast<hv_kmp_http_response*>(resp_ptr);
}

// ===========================================================================
// HTTP server
// ===========================================================================

}  // extern "C"

struct hv_kmp_http_req_ctx {
    HttpRequest* req = nullptr;
    HttpResponse* resp = nullptr;
    bool responded = false;
    bool middlewareContinue = false;
    int64_t writer_id = 0;
    int64_t route_id = 0;
    std::string method;
    std::string url;
    std::string path;
    std::string headers;
    // Values returned from req->GetParam()/GetHeader() are copies whose
    // c_str() must stay valid for the Kotlin call that requested them; keep
    // them in the per-request context (freed with it when the handler ends).
    std::map<std::string, std::string> scratch;
};

struct hv_kmp_http_server {
    http_server_t server;
    HttpService service;
    WebSocketService ws_service;
    int actual_port = 0;
    int64_t ws_event_id = 0;
    bool ws_enabled = false;
};

extern "C" {

void* hv_kmp_http_server_new(const char* host, int port) {
    ensure_logger_configured();
    auto* srv = new hv_kmp_http_server();
    std::memset(srv->server.host, 0, sizeof(srv->server.host));
    const char* bind_host = (host != nullptr && host[0] != '\0') ? host : "0.0.0.0";
    std::strncpy(srv->server.host, bind_host, sizeof(srv->server.host) - 1);
    srv->server.port = port;
    srv->server.https_port = 0;
    srv->server.worker_threads = 1;
    srv->server.service = &srv->service;
    srv->service.document_root.clear();
    srv->service.enable_access_log = 0;
    return srv;
}

int hv_kmp_http_server_route(void* srv_ptr, const char* method,
                             const char* path, int64_t route_id) {
    auto* srv = static_cast<hv_kmp_http_server*>(srv_ptr);
    if (srv == nullptr || method == nullptr || path == nullptr) return ERR_NULL_PARAM;
    http_method m = http_method_enum(method);
    srv->service.AddRoute(path, m,
        http_handler(http_sync_handler([route_id](HttpRequest* req, HttpResponse* resp) -> int {
            hv_kmp_http_req_ctx ctx;
            ctx.req = req;
            ctx.resp = resp;
            ctx.method = req != nullptr ? req->Method() : "";
            if (req != nullptr) {
                ctx.url = req->url;
                ctx.path = req->Path();
                ctx.headers = headers_to_text(req->headers);
            }
            deliver(HV_KMP_EVENT_HTTP_REQUEST, route_id, nullptr, 0,
                    static_cast<int64_t>(reinterpret_cast<intptr_t>(&ctx)), 0);
            if (!ctx.responded) {
                resp->status_code = HTTP_STATUS_INTERNAL_SERVER_ERROR;
                resp->body = "Internal Server Error";
            }
            return static_cast<int>(resp->status_code);
        })));
    return ERR_OK;
}

int hv_kmp_http_server_start(void* srv_ptr) {
    ensure_logger_configured();
    auto* srv = static_cast<hv_kmp_http_server*>(srv_ptr);
    if (srv == nullptr) return ERR_NULL_PARAM;
    if (srv->server.port == 0 && srv->server.listenfd[0] < 0) {
        // http_server_run() only binds when port > 0; for an ephemeral port,
        // bind first and let the server adopt the listening descriptor.
        int fd = Listen(0, srv->server.host);
        if (fd < 0) return ERR_BIND;
        srv->server.listenfd[0] = fd;
    }
    int ret = http_server_run(&srv->server, 0);
    if (ret != 0) return ret;
    if (srv->server.listenfd[0] >= 0) {
        srv->actual_port = socket_local_port(srv->server.listenfd[0]);
    } else {
        srv->actual_port = srv->server.port;
    }
    return ERR_OK;
}

int hv_kmp_http_server_port(void* srv_ptr) {
    auto* srv = static_cast<hv_kmp_http_server*>(srv_ptr);
    return srv != nullptr ? srv->actual_port : 0;
}

void hv_kmp_http_server_stop(void* srv_ptr) {
    auto* srv = static_cast<hv_kmp_http_server*>(srv_ptr);
    if (srv == nullptr) return;
    http_server_stop(&srv->server);
}

void hv_kmp_http_server_free(void* srv_ptr) {
    auto* srv = static_cast<hv_kmp_http_server*>(srv_ptr);
    if (srv == nullptr) return;
    if (srv->server.privdata != nullptr) {
        http_server_stop(&srv->server);
    }
    delete srv;
}

const char* hv_kmp_http_req_method(const void* req) {
    if (req == nullptr) return "";
    return static_cast<const hv_kmp_http_req_ctx*>(req)->method.c_str();
}

const char* hv_kmp_http_req_url(const void* req) {
    if (req == nullptr) return "";
    return static_cast<const hv_kmp_http_req_ctx*>(req)->url.c_str();
}

const char* hv_kmp_http_req_path(const void* req) {
    if (req == nullptr) return "";
    return static_cast<const hv_kmp_http_req_ctx*>(req)->path.c_str();
}

const char* hv_kmp_http_req_param(const void* req, const char* key) {
    if (req == nullptr || key == nullptr) return "";
    auto* ctx = const_cast<hv_kmp_http_req_ctx*>(static_cast<const hv_kmp_http_req_ctx*>(req));
    if (ctx->req == nullptr) return "";
    auto& slot = ctx->scratch[std::string("p:") + key];
    slot = ctx->req->GetParam(key);
    return slot.c_str();
}

const char* hv_kmp_http_req_header(const void* req, const char* key) {
    if (req == nullptr || key == nullptr) return "";
    auto* ctx = const_cast<hv_kmp_http_req_ctx*>(static_cast<const hv_kmp_http_req_ctx*>(req));
    if (ctx->req == nullptr) return "";
    auto& slot = ctx->scratch[std::string("h:") + key];
    slot = ctx->req->GetHeader(key);
    return slot.c_str();
}

const char* hv_kmp_http_req_headers(const void* req) {
    if (req == nullptr) return "";
    return static_cast<const hv_kmp_http_req_ctx*>(req)->headers.c_str();
}

const void* hv_kmp_http_req_body(const void* req) {
    if (req == nullptr) return nullptr;
    auto* ctx = static_cast<const hv_kmp_http_req_ctx*>(req);
    if (ctx->req == nullptr) return nullptr;
    return ctx->req->body.data();
}

int hv_kmp_http_req_body_len(const void* req) {
    if (req == nullptr) return 0;
    auto* ctx = static_cast<const hv_kmp_http_req_ctx*>(req);
    if (ctx->req == nullptr) return 0;
    return static_cast<int>(ctx->req->body.size());
}

void hv_kmp_http_respond(const void* req, int status, const char* headers_text,
                         const void* body, int body_len) {
    if (req == nullptr) return;
    auto* ctx = const_cast<hv_kmp_http_req_ctx*>(static_cast<const hv_kmp_http_req_ctx*>(req));
    if (ctx->resp == nullptr) return;
    ctx->responded = true;
    ctx->resp->status_code = static_cast<http_status>(status);
    apply_headers_text(ctx->resp->headers, headers_text);
    if (body != nullptr && body_len > 0) {
        ctx->resp->body.assign(static_cast<const char*>(body), static_cast<size_t>(body_len));
    } else {
        ctx->resp->body.clear();
    }
}

}  // extern "C"

// Extended API implementation (generic operation bridge). Kept in a separate
// included file so the core shim stays readable; it is compiled as part of
// this translation unit and shares all internal helpers above.
#include "hv_kmp_ext.inc.cpp"
