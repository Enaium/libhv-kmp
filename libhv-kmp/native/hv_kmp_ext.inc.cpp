// Extended shim operations, included at the end of hv_kmp_shim.cpp.
// Shares the translation unit (and its internal helpers) with the core shim.

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <list>
#include <map>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <unordered_map>
#include <vector>

namespace {

// ===========================================================================
// Generic call scratch buffers (thread-local so concurrent callers are safe)
// ===========================================================================

thread_local std::string g_call_string;
thread_local std::string g_call_bytes;

thread_local int64_t g_ftp_download_event_id = 0;

int ftp_download_chunk_cb(ftp_handle_t*, char* buf, int len) {
    if (buf != nullptr && len > 0) {
        deliver(HV_KMP_EVENT_FTP_CHUNK, g_ftp_download_event_id, buf, len, 0, 0);
    }
    return len;
}

// ===========================================================================
// Logger (custom Kotlin handler)
// ===========================================================================

std::mutex g_log_mutex;
int64_t g_log_event_id = 0;

void hv_kmp_custom_logger_handler(int loglevel, const char* buf, int len) {
    int64_t id;
    {
        std::lock_guard<std::mutex> lock(g_log_mutex);
        id = g_log_event_id;
    }
    if (id != 0) {
        deliver(HV_KMP_EVENT_LOG, id, buf, len, 0, loglevel);
    }
}

// ===========================================================================
// Idle / signal registries
// ===========================================================================

struct IdleInfo {
    int64_t id;
    uint32_t repeat;
    hloop_t* loop;
};

std::mutex g_idle_mutex;
std::unordered_map<hidle_t*, IdleInfo> g_idles;

void hv_kmp_idle_cb(hidle_t* idle) {
    IdleInfo info{0, 0, nullptr};
    {
        std::lock_guard<std::mutex> lock(g_idle_mutex);
        auto it = g_idles.find(idle);
        if (it == g_idles.end()) return;
        info = it->second;
        if (info.repeat == 1) g_idles.erase(it);
    }
    deliver(HV_KMP_EVENT_IDLE, info.id, nullptr, 0, 0, 0);
}

struct SignalInfo {
    int64_t id;
    hloop_t* loop;
};

std::mutex g_signal_mutex;
std::unordered_map<hsignal_t*, SignalInfo> g_signals;

void hv_kmp_signal_cb(hsignal_t* sig) {
    SignalInfo info{0, nullptr};
    {
        std::lock_guard<std::mutex> lock(g_signal_mutex);
        auto it = g_signals.find(sig);
        if (it == g_signals.end()) return;
        info = it->second;
    }
    deliver(HV_KMP_EVENT_SIGNAL, info.id, nullptr, 0, 0, static_cast<int>(hevent_id(sig)));
}

// ===========================================================================
// Per-IO extended state: heartbeat, unpack, KCP, pipe pairing
// ===========================================================================

std::mutex g_io_state_mutex;
std::unordered_map<hio_t*, std::string> g_heartbeats;
// libhv stores raw pointers to unpack/kcp settings (and accepted connections
// inherit a listener's unpack pointer), so keep every configured setting alive
// until its loop is destroyed rather than freeing on IO close/reconfigure.
std::unordered_map<hloop_t*, std::vector<std::unique_ptr<unpack_setting_t>>> g_unpack_owners;
std::unordered_map<hloop_t*, std::vector<std::unique_ptr<kcp_setting_t>>> g_kcp_owners;
std::unordered_map<hio_t*, hio_t*> g_pipe_writes;

void hv_kmp_heartbeat_cb(hio_t* io) {
    std::string payload;
    {
        std::lock_guard<std::mutex> lock(g_io_state_mutex);
        auto it = g_heartbeats.find(io);
        if (it == g_heartbeats.end()) return;
        payload = it->second;
    }
    if (!payload.empty()) {
        hio_write(io, payload.data(), payload.size());
    }
}

void cleanup_io_state(hio_t* io) {
    std::lock_guard<std::mutex> lock(g_io_state_mutex);
    g_heartbeats.erase(io);
    // Drop mappings whose closed endpoint was the write side of a pipe too.
    for (auto it = g_pipe_writes.begin(); it != g_pipe_writes.end();) {
        if (it->first == io || it->second == io) it = g_pipe_writes.erase(it);
        else ++it;
    }
}

void cleanup_loop_settings(hloop_t* loop) {
    std::lock_guard<std::mutex> lock(g_io_state_mutex);
    g_unpack_owners.erase(loop);
    g_kcp_owners.erase(loop);
}

void cleanup_loop_state(hloop_t* loop) {
    {
        std::lock_guard<std::mutex> lock(g_idle_mutex);
        for (auto it = g_idles.begin(); it != g_idles.end();) {
            if (it->second.loop == loop) it = g_idles.erase(it);
            else ++it;
        }
    }
    {
        std::lock_guard<std::mutex> lock(g_signal_mutex);
        for (auto it = g_signals.begin(); it != g_signals.end();) {
            if (it->second.loop == loop) it = g_signals.erase(it);
            else ++it;
        }
    }
}

// ===========================================================================
// Raw fd / pipe callbacks
// ===========================================================================

void raw_read_cb(hio_t* io, void* buf, int readbytes) {
    deliver(HV_KMP_EVENT_IO_READ, io_owner_id(io), buf, readbytes,
            static_cast<int64_t>(reinterpret_cast<intptr_t>(io)), 0);
}

void raw_write_cb(hio_t* io, const void* buf, int writebytes) {
    deliver(HV_KMP_EVENT_IO_WRITE, io_owner_id(io), buf, writebytes,
            static_cast<int64_t>(reinterpret_cast<intptr_t>(io)), writebytes);
}

void raw_close_cb(hio_t* io) {
    deliver(HV_KMP_EVENT_IO_CLOSE, io_owner_id(io), nullptr, 0,
            static_cast<int64_t>(reinterpret_cast<intptr_t>(io)), hio_error(io));
    cleanup_io_state(io);
}

// ===========================================================================
// HTTP response writer registry (async server responses)
// ===========================================================================

struct HttpWriterEntry {
    HttpResponseWriterPtr writer;
    int64_t route_id = 0;
    bool ended = false;
};

std::mutex g_http_writer_mutex;
std::map<int64_t, HttpWriterEntry> g_http_writers;
std::atomic<int64_t> g_http_writer_next_id{1};

// ===========================================================================
// WebSocket server registry
// ===========================================================================

std::mutex g_ws_server_mutex;
std::map<int64_t, WebSocketChannelPtr> g_ws_server_channels;
std::map<hv::WebSocketChannel*, int64_t> g_ws_server_ids;
std::atomic<int64_t> g_ws_server_next_id{1};

// ===========================================================================
// WebSocket client wrapper
// ===========================================================================

struct WsClientWrapper {
    hv::WebSocketClient* client = nullptr;
    int64_t event_id = 0;
    reconn_setting_t reconn;
    bool has_reconn = false;
    // libhv's withTLS() stores pointers to these strings until the client dies.
    std::string tls_crt_file;
    std::string tls_key_file;
    std::string tls_ca_file;
    std::string tls_ca_path;
};

// ===========================================================================
// MQTT client wrapper
// ===========================================================================

struct MqttWrapper {
    mqtt_client_t* client = nullptr;
    hloop_t* owned_loop = nullptr;
    int64_t event_id = 0;
    mqtt_message_t will;
    std::string will_topic;
    std::string will_payload;
    bool has_will = false;
    std::mutex state_mutex;
    std::condition_variable state_cv;
    bool run_active = false;
    std::thread::id run_thread{};
    bool free_pending = false;
};

std::mutex g_mqtt_mutex;
// Store only the event id so an in-flight callback never dereferences a
// wrapper that MQTT_FREE deletes concurrently.
std::map<mqtt_client_t*, int64_t> g_mqtt_wrappers;

void hv_kmp_mqtt_cb(mqtt_client_t* cli, int type) {
    int64_t event_id = 0;
    {
        std::lock_guard<std::mutex> lock(g_mqtt_mutex);
        auto it = g_mqtt_wrappers.find(cli);
        if (it == g_mqtt_wrappers.end()) return;
        event_id = it->second;
    }
    if (type == MQTT_TYPE_PUBLISH) {
        const mqtt_message_t& msg = cli->message;
        std::string serialized;
        uint32_t topic_len = msg.topic_len != 0 ? msg.topic_len
            : (msg.topic != nullptr ? static_cast<uint32_t>(std::strlen(msg.topic)) : 0);
        serialized.reserve(4 + topic_len + msg.payload_len);
        serialized.push_back(static_cast<char>((topic_len >> 24) & 0xff));
        serialized.push_back(static_cast<char>((topic_len >> 16) & 0xff));
        serialized.push_back(static_cast<char>((topic_len >> 8) & 0xff));
        serialized.push_back(static_cast<char>(topic_len & 0xff));
        if (msg.topic != nullptr && topic_len > 0) serialized.append(msg.topic, topic_len);
        if (msg.payload != nullptr && msg.payload_len > 0) serialized.append(msg.payload, msg.payload_len);
        deliver(HV_KMP_EVENT_MQTT, event_id,
                serialized.empty() ? nullptr : serialized.data(),
                static_cast<int>(serialized.size()), 0, type);
    } else {
        deliver(HV_KMP_EVENT_MQTT, event_id, nullptr, 0, 0, type);
    }
}

void detach_and_free_mqtt_client(mqtt_client_t* cli) {
    if (cli == nullptr) return;
    cli->cb = nullptr;
    if (cli->timer != nullptr) {
        htimer_t* timer = cli->timer;
        cli->timer = nullptr;
        htimer_del(timer);
    }
    if (cli->io != nullptr) {
        hio_t* io = cli->io;
        cli->io = nullptr;
        hio_setcb_read(io, nullptr);
        hio_setcb_write(io, nullptr);
        hio_setcb_close(io, nullptr);
        hio_set_heartbeat(io, 0, nullptr);
        hio_close(io);
    }
    mqtt_client_free(cli);
}

void mqtt_free_task_cb(hevent_t* ev) {
    auto* w = static_cast<MqttWrapper*>(ev->userdata);
    if (w == nullptr) return;
    mqtt_client_t* cli = w->client;
    w->client = nullptr;
    detach_and_free_mqtt_client(cli);
    delete w;
}

// ===========================================================================
// HTTP client request wrapper
// ===========================================================================

struct HttpReqWrapper {
    HttpRequest req;
    hssl_ctx_t ssl_ctx = nullptr;
    bool stream = false;
};

std::mutex g_http_async_req_mutex;
std::map<int64_t, HttpRequestPtr> g_http_async_requests;

// ===========================================================================
// Small file/system helpers
// ===========================================================================

bool read_file_all(const char* path, std::string& out) {
    if (path == nullptr) return false;
    FILE* f = std::fopen(path, "rb");
    if (f == nullptr) return false;
    char buf[65536];
    size_t n;
    while ((n = std::fread(buf, 1, sizeof(buf), f)) > 0) out.append(buf, n);
    std::fclose(f);
    return true;
}

int write_file_all(const char* path, const void* data, int len) {
    if (path == nullptr) return -1;
    FILE* f = std::fopen(path, "wb");
    if (f == nullptr) return -1;
    if (data != nullptr && len > 0) {
        size_t written = std::fwrite(data, 1, static_cast<size_t>(len), f);
        if (written != static_cast<size_t>(len)) {
            std::fclose(f);
            return -1;
        }
    }
    std::fclose(f);
    return 0;
}

std::string join_fields(std::initializer_list<std::string> fields) {
    std::string out;
    bool first = true;
    for (const auto& field : fields) {
        if (!first) out.push_back('\x1f');
        first = false;
        out += field;
    }
    return out;
}

std::string join_fields(const std::vector<std::string>& fields) {
    std::string out;
    for (size_t i = 0; i < fields.size(); ++i) {
        if (i != 0) out.push_back('\x1f');
        out += fields[i];
    }
    return out;
}

std::vector<std::string> split_fields(const std::string& text) {
    std::vector<std::string> out;
    size_t start = 0;
    while (true) {
        size_t pos = text.find('\x1f', start);
        if (pos == std::string::npos) {
            out.push_back(text.substr(start));
            break;
        }
        out.push_back(text.substr(start, pos - start));
        start = pos + 1;
    }
    return out;
}

bool valid_dns_name(const char* domain) {
    if (domain == nullptr) return false;
    std::string name(domain);
    size_t total = name.size();
    if (total == 0 || total > 253) return false;
    size_t start = 0;
    while (start < total) {
        size_t dot = name.find('.', start);
        size_t end = dot == std::string::npos ? total : dot;
        size_t label_len = end - start;
        if (label_len == 0 || label_len > 63) return false;
        if (dot == std::string::npos) break;
        start = dot + 1;
        if (start == total) return false;  // trailing dot / empty label
    }
    return true;
}

std::map<std::string, std::string> parse_lines_kv(const char* text) {
    std::map<std::string, std::string> out;
    if (text == nullptr) return out;
    const char* p = text;
    while (*p != '\0') {
        const char* eol = std::strchr(p, '\n');
        size_t len = eol != nullptr ? static_cast<size_t>(eol - p) : std::strlen(p);
        std::string line(p, len);
        if (!line.empty() && line.back() == '\r') line.pop_back();
        size_t sep = line.find('=');
        if (sep == std::string::npos) sep = line.find(':');
        if (sep != std::string::npos) {
            std::string key = trim(line.substr(0, sep));
            std::string val = trim(line.substr(sep + 1));
            if (!key.empty()) out[key] = val;
        }
        if (eol == nullptr) break;
        p = eol + 1;
    }
    return out;
}

HttpReqWrapper* as_http_req(int64_t h) {
    return reinterpret_cast<HttpReqWrapper*>(static_cast<intptr_t>(h));
}

int http_send_async_ssl(const HttpReqWrapper* w, int64_t request_id, bool stream) {
    HttpRequestPtr reqPtr = std::make_shared<HttpRequest>(w->req);
    auto streamBody = std::make_shared<std::string>();
    if (stream) {
        reqPtr->http_cb = [request_id, streamBody](HttpMessage*, http_parser_state state,
                                                   const char* data, size_t size) {
            if (state == HP_BODY && data != nullptr && size > 0) {
                streamBody->append(data, size);
            }
            deliver(HV_KMP_EVENT_HTTP_STREAM, request_id, data, static_cast<int>(size),
                    0, static_cast<int>(state));
        };
    }
    {
        std::lock_guard<std::mutex> lock(g_http_async_req_mutex);
        g_http_async_requests[request_id] = reqPtr;
    }
    hssl_ctx_t ctx = w->ssl_ctx;
    try {
        std::thread([request_id, stream, reqPtr, streamBody, ctx]() {
            http_client_t* cli = http_client_new();
            if (cli == nullptr) {
                {
                    std::lock_guard<std::mutex> lock(g_http_async_req_mutex);
                    g_http_async_requests.erase(request_id);
                }
                hv_kmp_http_response out;
                out.error = ERR_NULL_POINTER;
                deliver(stream ? HV_KMP_EVENT_HTTP_STREAM_DONE : HV_KMP_EVENT_HTTP_RESPONSE,
                        request_id, nullptr, 0,
                        static_cast<int64_t>(reinterpret_cast<intptr_t>(&out)), out.error);
                return;
            }
            http_client_set_ssl_ctx(cli, ctx);
            HttpResponse resp;
            int result = http_client_send(cli, reqPtr.get(), &resp);
            http_client_del(cli);
            {
                std::lock_guard<std::mutex> lock(g_http_async_req_mutex);
                g_http_async_requests.erase(request_id);
            }
            hv_kmp_http_response out;
            if (result == ERR_OK) {
                fill_response(&out, resp);
                if (stream && out.body.empty() && !streamBody->empty()) {
                    out.body = *streamBody;
                }
            } else {
                out.error = result;
            }
            deliver(stream ? HV_KMP_EVENT_HTTP_STREAM_DONE : HV_KMP_EVENT_HTTP_RESPONSE,
                    request_id, nullptr, 0,
                    static_cast<int64_t>(reinterpret_cast<intptr_t>(&out)), out.error);
        }).detach();
    } catch (...) {
        std::lock_guard<std::mutex> lock(g_http_async_req_mutex);
        g_http_async_requests.erase(request_id);
        return -1;
    }
    return 0;
}

hv_kmp_http_response* http_send_wrapper(HttpReqWrapper* w) {
    HttpResponse resp;
    int result;
    if (w->ssl_ctx != nullptr) {
        http_client_t* cli = http_client_new();
        if (cli == nullptr) {
            auto* out = new hv_kmp_http_response();
            out->error = ERR_NULL_POINTER;
            return out;
        }
        http_client_set_ssl_ctx(cli, w->ssl_ctx);
        result = http_client_send(cli, &w->req, &resp);
        http_client_del(cli);
    } else {
        result = http_client_send(&w->req, &resp);
    }
    auto* out = new hv_kmp_http_response();
    if (result != ERR_OK) {
        out->error = result;
        return out;
    }
    fill_response(out, resp);
    return out;
}

int http_send_async_wrapper(HttpReqWrapper* w, int64_t request_id, bool stream) {
    // libhv's AsyncHttpClient does not propagate a client's SSL_CTX to the
    // connection, so custom-context async requests run the blocking client on
    // a worker thread instead. This also avoids deleting the temporary
    // http_client_t while AsyncHttpClient is still using it.
    if (w->ssl_ctx != nullptr) {
        return http_send_async_ssl(w, request_id, stream);
    }
    HttpRequestPtr reqPtr = std::make_shared<HttpRequest>(w->req);
    std::shared_ptr<std::string> streamBody = std::make_shared<std::string>();
    if (stream) {
        reqPtr->http_cb = [request_id, streamBody](HttpMessage*, http_parser_state state,
                                                   const char* data, size_t size) {
            if (state == HP_BODY && data != nullptr && size > 0) {
                streamBody->append(data, size);
            }
            deliver(HV_KMP_EVENT_HTTP_STREAM, request_id, data, static_cast<int>(size),
                    0, static_cast<int>(state));
        };
    }
    {
        std::lock_guard<std::mutex> lock(g_http_async_req_mutex);
        g_http_async_requests[request_id] = reqPtr;
    }
    auto cb = [request_id, stream, streamBody](const HttpResponsePtr& resp) {
        {
            std::lock_guard<std::mutex> lock(g_http_async_req_mutex);
            g_http_async_requests.erase(request_id);
        }
        hv_kmp_http_response out;
        if (resp) {
            fill_response(&out, *resp);
            if (stream && out.body.empty() && !streamBody->empty()) {
                out.body = *streamBody;
            }
        } else {
            out.error = ERR_RESPONSE;
        }
        deliver(stream ? HV_KMP_EVENT_HTTP_STREAM_DONE : HV_KMP_EVENT_HTTP_RESPONSE,
                request_id, nullptr, 0, static_cast<int64_t>(reinterpret_cast<intptr_t>(&out)),
                out.error);
    };
    int ret = http_client_send_async(reqPtr, cb);
    if (ret != 0) {
        std::lock_guard<std::mutex> lock(g_http_async_req_mutex);
        g_http_async_requests.erase(request_id);
    }
    return ret;
}

HttpResponseWriterPtr find_http_writer(int64_t id) {
    std::lock_guard<std::mutex> lock(g_http_writer_mutex);
    auto it = g_http_writers.find(id);
    return it != g_http_writers.end() ? it->second.writer : nullptr;
}

int64_t http_writer_op(int64_t id, int64_t op, int64_t num,
                       const char* s1, const char* s2, const void* data, int len) {
    if (id == 0) return -1;
    HttpResponseWriterPtr writer = find_http_writer(id);
    if (!writer) return -1;
    switch (static_cast<int>(op)) {
        case 0:  // begin
            return writer->Begin();
        case 1:  // writeStatus(num)
            return writer->WriteStatus(static_cast<http_status>(num));
        case 2:  // writeHeader(s1, s2)
            if (s1 == nullptr) return -1;
            return writer->WriteHeader(s1, s2 != nullptr ? s2 : "");
        case 3:  // endHeaders (optional s1/s2)
            if (s1 != nullptr && s2 != nullptr) return writer->EndHeaders(s1, s2);
            return writer->EndHeaders();
        case 4:  // writeBody(data)
            return writer->WriteBody(data != nullptr ? static_cast<const char*>(data) : "",
                                     len >= 0 ? len : 0);
        case 5:  // writeChunked(data)
            return writer->WriteChunked(data != nullptr ? static_cast<const char*>(data) : "",
                                        len >= 0 ? len : 0);
        case 6:  // endChunked
        {
            int ret = writer->EndChunked();
            // End() would otherwise re-dump the headers/body after
            // SEND_CHUNKED_END; mark the body as sent so a later End() is a
            // clean no-op/finalizer.
            if (writer->state == hv::HttpResponseWriter::SEND_CHUNKED_END) {
                writer->state = hv::HttpResponseWriter::SEND_BODY;
            }
            return ret;
        }
        case 7:  // sse(s1=data, s2=event)
            return writer->SSEvent(s1 != nullptr ? s1 : "",
                                   s2 != nullptr && s2[0] != '\0' ? s2 : nullptr);
        case 8: {  // end(optional data)
            int ret = 0;
            if (data != nullptr && len > 0) {
                ret = writer->End(static_cast<const char*>(data), len);
            } else {
                ret = writer->End();
            }
            {
                std::lock_guard<std::mutex> lock(g_http_writer_mutex);
                g_http_writers.erase(id);
            }
            return ret;
        }
        case 9: {  // writeResponse(num=status, s1=headers, data=body)
            HttpResponse resp;
            resp.status_code = static_cast<http_status>(num);
            apply_headers_text(resp.headers, s1);
            if (data != nullptr && len > 0) {
                resp.body.assign(static_cast<const char*>(data), static_cast<size_t>(len));
            }
            int ret = writer->WriteResponse(&resp);
            writer->End();
            {
                std::lock_guard<std::mutex> lock(g_http_writer_mutex);
                g_http_writers.erase(id);
            }
            return ret;
        }
        case 10: {  // close
            writer->close(true);
            {
                std::lock_guard<std::mutex> lock(g_http_writer_mutex);
                g_http_writers.erase(id);
            }
            return 0;
        }
        case 11:  // isConnected
            return writer->isConnected() ? 1 : 0;
        default:
            return -1;
    }
}

std::string request_cookie(HttpRequest* req, const std::string& name) {
    if (req == nullptr) return "";
    for (const auto& c : req->cookies) {
        if (c.name == name) return c.value;
    }
    auto it = req->headers.find("Cookie");
    if (it == req->headers.end()) return "";
    std::string text = it->second;
    size_t start = 0;
    while (start < text.size()) {
        size_t semi = text.find(';', start);
        std::string part = text.substr(start, semi == std::string::npos ? std::string::npos : semi - start);
        size_t eq = part.find('=');
        if (eq != std::string::npos) {
            std::string key = trim(part.substr(0, eq));
            if (key == name) return trim(part.substr(eq + 1));
        }
        if (semi == std::string::npos) break;
        start = semi + 1;
    }
    return "";
}

std::string request_cookies(HttpRequest* req) {
    if (req == nullptr) return "";
    std::string out;
    if (!req->cookies.empty()) {
        for (const auto& c : req->cookies) {
            out += c.name;
            out += '=';
            out += c.value;
            out += '\n';
        }
        return out;
    }
    auto it = req->headers.find("Cookie");
    if (it == req->headers.end()) return "";
    const std::string& text = it->second;
    size_t start = 0;
    while (start < text.size()) {
        size_t semi = text.find(';', start);
        std::string part = text.substr(start, semi == std::string::npos ? std::string::npos : semi - start);
        size_t eq = part.find('=');
        if (eq != std::string::npos) {
            out += trim(part.substr(0, eq));
            out += '=';
            out += trim(part.substr(eq + 1));
            out += '\n';
        }
        if (semi == std::string::npos) break;
        start = semi + 1;
    }
    return out;
}

}  // namespace

extern "C" {

// ===========================================================================
// Generic operation bridge
// ===========================================================================

int64_t hv_kmp_call_long(int op, int64_t h, int64_t a, int64_t b, int64_t c, int64_t d,
                         const char* s1, const char* s2, const void* data, int len) {
    ensure_logger_configured();
    switch (op) {
        // ---- 1xxx: utilities / system / logging / files ----
        case 1001: return get_ncpu();
        case 1002: {
            meminfo_t mem{};
            if (get_meminfo(&mem) != 0) return -1;
            return static_cast<int64_t>(mem.total);
        }
        case 1030: {
            meminfo_t mem{};
            if (get_meminfo(&mem) != 0) return -1;
            return static_cast<int64_t>(mem.free);
        }
        case 1035: {  // logWrite(a=level, s1=message)
            if (s1 != nullptr) {
                logger_print(hv_default_logger(), static_cast<int>(a), "%s", s1);
            }
            return 0;
        }
        case 1036: {  // platformName -> string op
            return 0;
        }
        case 1003: return hv_getpid();
        case 1004: return hv_gettid();
        case 1005: return (s1 != nullptr && hv_getboolean(s1)) ? 1 : 0;
        case 1006: {
            auto now = std::chrono::system_clock::now();
            return std::chrono::duration_cast<std::chrono::seconds>(now.time_since_epoch()).count();
        }
        case 1007: {
            auto now = std::chrono::system_clock::now();
            return std::chrono::duration_cast<std::chrono::milliseconds>(now.time_since_epoch()).count();
        }
        case 1011: {  // compile datetime string -> handled in call_string; return 0 here
            return 0;
        }
        case 1013: {  // executable path -> string op
            return 0;
        }
        case 1014: {  // file stat -> string op
            return 0;
        }
        case 1016: return write_file_all(s1, data, len);
        case 1017: return s1 != nullptr ? std::remove(s1) : -1;
        case 1018: return (s1 != nullptr && s2 != nullptr) ? std::rename(s1, s2) : -1;
        case 1019: return s1 != nullptr ? hv_mkdir_p(s1) : -1;
        case 1020: return s1 != nullptr ? hv_rmdir_p(s1) : -1;
        case 1024: {  // url encode -> string
            return 0;
        }
        case 1025: {  // url decode -> string
            return 0;
        }
        case 1026: {  // url parse -> string
            return 0;
        }
        case 1027: {  // log option
            logger_t* logger = hv_default_logger();
            switch (static_cast<int>(a)) {
                case 0: logger_set_format(logger, s1 != nullptr ? s1 : ""); break;
                case 1: logger_set_max_filesize(logger, static_cast<unsigned long long>(b)); break;
                case 2: logger_set_remain_days(logger, static_cast<int>(b)); break;
                case 3: logger_enable_color(logger, static_cast<int>(b)); break;
                case 4: logger_enable_fsync(logger, static_cast<int>(b)); break;
                case 5: logger_fsync(logger); break;
                case 6:
                    logger_set_handler(logger, b != 0 ? network_logger : stdout_logger);
                    if (b == 0) logger_enable_color(logger, 1);
                    break;
                case 7:
                    {
                        std::lock_guard<std::mutex> lock(g_log_mutex);
                        g_log_event_id = b;
                    }
                    if (b != 0) logger_set_handler(logger, hv_kmp_custom_logger_handler);
                    else logger_set_handler(logger, stdout_logger);
                    break;
                default: break;
            }
            return 0;
        }
        case 1028: return 0;  // log custom event id handled in case 1027

        // ---- 2xxx: event loop / timers / idle / signal / raw fd ----
        case 2001: {  // loopNewFlags
            ensure_logger_configured();
            int flags = static_cast<int>(a) & ~HLOOP_FLAG_AUTO_FREE;
            return static_cast<int64_t>(reinterpret_cast<intptr_t>(hloop_new(flags)));
        }
        case 2002: {  // loopControl(h, a=cmd)
            if (h == 0) return -1;
            hloop_t* loop = reinterpret_cast<hloop_t*>(static_cast<intptr_t>(h));
            switch (static_cast<int>(a)) {
                case 0: return hloop_pause(loop);
                case 1: return hloop_resume(loop);
                case 2: return hloop_wakeup(loop);
                case 3: hloop_update_time(loop); return 0;
                default: return -1;
            }
        }
        case 2003: {  // loopInfo -> string
            return 0;
        }
        case 2004: {  // loopTimes -> string
            return 0;
        }
        case 2005: {  // loopPostEx(h=loop, a=taskId, b=userdata, c=eventType, d=priority)
            if (h == 0) return -1;
            hevent_t ev;
            std::memset(&ev, 0, sizeof(ev));
            ev.loop = reinterpret_cast<hloop_t*>(static_cast<intptr_t>(h));
            ev.event_type = static_cast<hevent_type_e>(HEVENT_TYPE_CUSTOM + static_cast<int>(c));
            ev.event_id = static_cast<uint64_t>(a);
            ev.userdata = reinterpret_cast<void*>(static_cast<intptr_t>(b));
            ev.priority = static_cast<int>(d);
            ev.cb = [](hevent_t* evp) {
                deliver(HV_KMP_EVENT_TASK, static_cast<int64_t>(evp->event_id), nullptr, 0,
                        static_cast<int64_t>(reinterpret_cast<intptr_t>(evp->userdata)),
                        static_cast<int>(evp->event_type));
            };
            hloop_post_event(ev.loop, &ev);
            return 0;
        }
        case 2006: {  // timerAddPeriod(h=loop, a=packed fields, b=repeat, c=timerId)
            if (h == 0) return 0;
            int8_t minute = static_cast<int8_t>(a & 0xff);
            int8_t hour = static_cast<int8_t>((a >> 8) & 0xff);
            int8_t day = static_cast<int8_t>((a >> 16) & 0xff);
            int8_t week = static_cast<int8_t>((a >> 24) & 0xff);
            int8_t month = static_cast<int8_t>((a >> 32) & 0xff);
            std::lock_guard<std::mutex> lock(g_timer_mutex);
            htimer_t* timer = htimer_add_period(reinterpret_cast<hloop_t*>(static_cast<intptr_t>(h)),
                                                hv_kmp_timer_cb, minute, hour, day, week, month,
                                                static_cast<uint32_t>(b));
            if (timer == nullptr) return 0;
            g_timers[timer] = TimerInfo{c, static_cast<uint32_t>(b),
                                        reinterpret_cast<hloop_t*>(static_cast<intptr_t>(h))};
            return static_cast<int64_t>(reinterpret_cast<intptr_t>(timer));
        }
        case 2007: {  // timerReset(h=timer, a=timeoutMs)
            if (h == 0) return -1;
            htimer_t* timer = reinterpret_cast<htimer_t*>(static_cast<intptr_t>(h));
            std::lock_guard<std::mutex> lock(g_timer_mutex);
            if (g_timers.find(timer) == g_timers.end()) return -1;
            htimer_reset(timer, static_cast<uint32_t>(a));
            return 0;
        }
        case 2008: {  // timerSetPriority(h=timer, a=priority)
            if (h == 0) return -1;
            htimer_t* timer = reinterpret_cast<htimer_t*>(static_cast<intptr_t>(h));
            std::lock_guard<std::mutex> lock(g_timer_mutex);
            if (g_timers.find(timer) == g_timers.end()) return -1;
            hevent_set_priority(reinterpret_cast<hevent_t*>(timer), static_cast<int>(a));
            return 0;
        }
        case 2009: {  // idleAdd(h=loop, a=repeat, b=priority, c=idleId)
            if (h == 0) return 0;
            std::lock_guard<std::mutex> lock(g_idle_mutex);
            hidle_t* idle = hidle_add(reinterpret_cast<hloop_t*>(static_cast<intptr_t>(h)),
                                      hv_kmp_idle_cb, static_cast<uint32_t>(a));
            if (idle == nullptr) return 0;
            hevent_set_priority(reinterpret_cast<hevent_t*>(idle), static_cast<int>(b));
            g_idles[idle] = IdleInfo{c, static_cast<uint32_t>(a),
                                     reinterpret_cast<hloop_t*>(static_cast<intptr_t>(h))};
            return static_cast<int64_t>(reinterpret_cast<intptr_t>(idle));
        }
        case 2010: {  // idleDel(h=idle)
            if (h == 0) return -1;
            hidle_t* idle = reinterpret_cast<hidle_t*>(static_cast<intptr_t>(h));
            std::lock_guard<std::mutex> lock(g_idle_mutex);
            auto it = g_idles.find(idle);
            if (it == g_idles.end()) return 0;
            g_idles.erase(it);
            hidle_del(idle);
            return 0;
        }
        case 2011: {  // signalAdd(h=loop, a=signo, b=signalId)
            if (h == 0) return 0;
            std::lock_guard<std::mutex> lock(g_signal_mutex);
            hsignal_t* sig = hsignal_add(reinterpret_cast<hloop_t*>(static_cast<intptr_t>(h)),
                                         hv_kmp_signal_cb, static_cast<int>(a));
            if (sig == nullptr) return 0;
            g_signals[sig] = SignalInfo{b, reinterpret_cast<hloop_t*>(static_cast<intptr_t>(h))};
            return static_cast<int64_t>(reinterpret_cast<intptr_t>(sig));
        }
        case 2012: {  // signalDel(h=signal)
            if (h == 0) return -1;
            hsignal_t* sig = reinterpret_cast<hsignal_t*>(static_cast<intptr_t>(h));
            std::lock_guard<std::mutex> lock(g_signal_mutex);
            auto it = g_signals.find(sig);
            if (it == g_signals.end()) return 0;
            g_signals.erase(it);
            hsignal_del(sig);
            return 0;
        }
        case 2013: {  // nlogListen(h=loop, a=port)
            if (h == 0) return 0;
            hio_t* io = nlog_listen(reinterpret_cast<hloop_t*>(static_cast<intptr_t>(h)),
                                    static_cast<int>(a));
            return static_cast<int64_t>(reinterpret_cast<intptr_t>(io));
        }
        case 2014: {  // ioClose(h=hio)
            if (h == 0) return -1;
            hio_t* io = reinterpret_cast<hio_t*>(static_cast<intptr_t>(h));
            cleanup_io_state(io);
            return hio_close(io);
        }
        case 2015: {  // fdOpen(h=loop, a=fd, b=id)
            if (h == 0) return 0;
            hio_t* io = hio_get(reinterpret_cast<hloop_t*>(static_cast<intptr_t>(h)),
                                static_cast<int>(a));
            if (io == nullptr) return 0;
            hevent_set_userdata(io, reinterpret_cast<void*>(static_cast<intptr_t>(b)));
            hio_setcb_read(io, raw_read_cb);
            hio_setcb_write(io, raw_write_cb);
            hio_setcb_close(io, raw_close_cb);
            return static_cast<int64_t>(reinterpret_cast<intptr_t>(io));
        }
        case 2016: {  // pipeCreate(h=loop, a=readId, b=writeId)
            if (h == 0) return 0;
            hio_t* pipeio[2] = {nullptr, nullptr};
            if (hio_create_pipe(reinterpret_cast<hloop_t*>(static_cast<intptr_t>(h)), pipeio) != 0) {
                return 0;
            }
            hevent_set_userdata(pipeio[0], reinterpret_cast<void*>(static_cast<intptr_t>(a)));
            hevent_set_userdata(pipeio[1], reinterpret_cast<void*>(static_cast<intptr_t>(b)));
            for (int i = 0; i < 2; ++i) {
                hio_setcb_read(pipeio[i], raw_read_cb);
                hio_setcb_write(pipeio[i], raw_write_cb);
                hio_setcb_close(pipeio[i], raw_close_cb);
            }
            {
                std::lock_guard<std::mutex> lock(g_io_state_mutex);
                g_pipe_writes[pipeio[0]] = pipeio[1];
            }
            return static_cast<int64_t>(reinterpret_cast<intptr_t>(pipeio[0]));
        }
        case 2017: {  // pipeWriteHandle(h=readIo)
            if (h == 0) return 0;
            hio_t* io = reinterpret_cast<hio_t*>(static_cast<intptr_t>(h));
            std::lock_guard<std::mutex> lock(g_io_state_mutex);
            auto it = g_pipe_writes.find(io);
            return it != g_pipe_writes.end()
                ? static_cast<int64_t>(reinterpret_cast<intptr_t>(it->second)) : 0;
        }
        case 2018: {  // fdRead(h=io, a=mode, b=arg)
            if (h == 0) return -1;
            hio_t* io = reinterpret_cast<hio_t*>(static_cast<intptr_t>(h));
            switch (static_cast<int>(a)) {
                case 0: return hio_read(io);
                case 1: return hio_del(io, HV_READ);
                case 2: return hio_read_once(io);
                case 3: return hio_read_until_length(io, static_cast<unsigned int>(b));
                case 4: return hio_read_until_delim(io, static_cast<unsigned char>(b));
                case 5: return hio_read_remain(io);
                default: return -1;
            }
        }
        case 2019: {  // fdWrite(h=io, data)
            if (h == 0 || data == nullptr || len <= 0) return 0;
            return hio_write(reinterpret_cast<hio_t*>(static_cast<intptr_t>(h)), data,
                             static_cast<size_t>(len));
        }
        case 2020: return 0;  // fdAddr -> string op
        case 2021: {  // loopProcessEvents(h=loop, a=timeoutMs)
            if (h == 0) return -1;
            return hloop_process_events(reinterpret_cast<hloop_t*>(static_cast<intptr_t>(h)),
                                        static_cast<int>(a > 0 ? a : 0));
        }
        case 2022: {  // loopNowSeconds(h=loop)
            if (h == 0) return 0;
            return static_cast<int64_t>(hloop_now(reinterpret_cast<hloop_t*>(static_cast<intptr_t>(h))));
        }

        // ---- 3xxx: TCP / UDP / TLS ----
        case 3001: {  // connSetOption(h=io, a=option, b=value)
            if (h == 0) return -1;
            hio_t* io = reinterpret_cast<hio_t*>(static_cast<intptr_t>(h));
            switch (static_cast<int>(a)) {
                case 0: hio_set_connect_timeout(io, static_cast<int>(b)); return 0;
                case 1: hio_set_close_timeout(io, static_cast<int>(b)); return 0;
                case 2: hio_set_read_timeout(io, static_cast<int>(b)); return 0;
                case 3: hio_set_write_timeout(io, static_cast<int>(b)); return 0;
                case 4: hio_set_keepalive_timeout(io, static_cast<int>(b)); return 0;
                case 5: hio_set_max_write_bufsize(io, static_cast<uint32_t>(b)); return 0;
                case 6: hio_set_max_read_bufsize(io, static_cast<uint32_t>(b)); return 0;
                case 7: {  // TCP_NODELAY
                    int on = b != 0;
                    return setsockopt(hio_fd(io), IPPROTO_TCP, TCP_NODELAY,
                                      reinterpret_cast<const char*>(&on), sizeof(on));
                }
                case 8: {  // SO_KEEPALIVE
                    int on = b != 0;
                    return setsockopt(hio_fd(io), SOL_SOCKET, SO_KEEPALIVE,
                                      reinterpret_cast<const char*>(&on), sizeof(on));
                }
                case 9: {  // SO_RCVBUF
                    int size = static_cast<int>(b);
                    return setsockopt(hio_fd(io), SOL_SOCKET, SO_RCVBUF,
                                      reinterpret_cast<const char*>(&size), sizeof(size));
                }
                case 10: {  // SO_SNDBUF
                    int size = static_cast<int>(b);
                    return setsockopt(hio_fd(io), SOL_SOCKET, SO_SNDBUF,
                                      reinterpret_cast<const char*>(&size), sizeof(size));
                }
                case 11: {  // SO_BROADCAST
                    int on = b != 0;
                    return setsockopt(hio_fd(io), SOL_SOCKET, SO_BROADCAST,
                                      reinterpret_cast<const char*>(&on), sizeof(on));
                }
                default: return -1;
            }
        }
        case 3002: {  // connSetHeartbeat(h=io, a=intervalMs, data=payload)
            if (h == 0) return -1;
            hio_t* io = reinterpret_cast<hio_t*>(static_cast<intptr_t>(h));
            std::string payload;
            if (data != nullptr && len > 0) payload.assign(static_cast<const char*>(data), static_cast<size_t>(len));
            {
                std::lock_guard<std::mutex> lock(g_io_state_mutex);
                if (a <= 0 || payload.empty()) {
                    g_heartbeats.erase(io);
                    hio_set_heartbeat(io, 0, nullptr);
                    return 0;
                }
                g_heartbeats[io] = payload;
            }
            hio_set_heartbeat(io, static_cast<int>(a), hv_kmp_heartbeat_cb);
            return 0;
        }
        case 3003: {  // connInfo(h=io, a=which)
            if (h == 0) return -1;
            hio_t* io = reinterpret_cast<hio_t*>(static_cast<intptr_t>(h));
            switch (static_cast<int>(a)) {
                case 0: return static_cast<int64_t>(hio_write_bufsize(io));
                case 1: return hio_is_connected(io) ? 1 : 0;
                case 2: return hio_is_closed(io) ? 1 : 0;
                case 3: return static_cast<int64_t>(hio_last_read_time(io));
                case 4: return static_cast<int64_t>(hio_last_write_time(io));
                case 5: return hio_error(io);
                case 6: return hio_fd(io);
                default: return -1;
            }
        }
        case 3004: {  // connRead(h=io, a=mode, b=arg)
            if (h == 0) return -1;
            hio_t* io = reinterpret_cast<hio_t*>(static_cast<intptr_t>(h));
            switch (static_cast<int>(a)) {
                case 0: return hio_read(io);
                case 1: return hio_del(io, HV_READ);
                case 2: return hio_read_once(io);
                case 3: return hio_read_until_length(io, static_cast<unsigned int>(b));
                case 4: return hio_read_until_delim(io, static_cast<unsigned char>(b));
                case 5: return hio_read_remain(io);
                default: return -1;
            }
        }
        case 3005: {  // connSetUnpackDelimiter(h=io, a=maxLen, data=delimiter)
            if (h == 0 || data == nullptr || len <= 0 || len > 8) return -1;
            hio_t* io = reinterpret_cast<hio_t*>(static_cast<intptr_t>(h));
            std::unique_ptr<unpack_setting_t> setting(new unpack_setting_t);
            std::memset(setting.get(), 0, sizeof(unpack_setting_t));
            setting->mode = UNPACK_BY_DELIMITER;
            setting->package_max_length = a > 0 ? static_cast<unsigned int>(a) : DEFAULT_PACKAGE_MAX_LENGTH;
            setting->delimiter_bytes = static_cast<unsigned short>(len);
            std::memcpy(setting->delimiter, data, static_cast<size_t>(len));
            unpack_setting_t* raw = setting.get();
            {
                std::lock_guard<std::mutex> lock(g_io_state_mutex);
                g_unpack_owners[hevent_loop(io)].push_back(std::move(setting));
            }
            hio_set_unpack(io, raw);
            return 0;
        }
        case 3006: {  // connSetUnpackLength(h=io, a=packed offsets, b=coding, c=maxLen)
            if (h == 0) return -1;
            hio_t* io = reinterpret_cast<hio_t*>(static_cast<intptr_t>(h));
            unsigned int body_offset = static_cast<unsigned int>(a & 0xffff);
            unsigned int field_offset = static_cast<unsigned int>((a >> 16) & 0xffff);
            unsigned int field_bytes = static_cast<unsigned int>((a >> 32) & 0xffff);
            int16_t adjustment = static_cast<int16_t>((a >> 48) & 0xffff);
            if (field_bytes < 1 || field_bytes > 4 || body_offset < field_offset + field_bytes) {
                return -1;
            }
            std::unique_ptr<unpack_setting_t> setting(new unpack_setting_t);
            std::memset(setting.get(), 0, sizeof(unpack_setting_t));
            setting->mode = UNPACK_BY_LENGTH_FIELD;
            setting->package_max_length = c > 0 ? static_cast<unsigned int>(c) : DEFAULT_PACKAGE_MAX_LENGTH;
            setting->body_offset = static_cast<unsigned short>(body_offset);
            setting->length_field_offset = static_cast<unsigned short>(field_offset);
            setting->length_field_bytes = static_cast<unsigned short>(field_bytes);
            setting->length_adjustment = adjustment;
            setting->length_field_coding = static_cast<unpack_coding_e>(b);
            unpack_setting_t* raw = setting.get();
            {
                std::lock_guard<std::mutex> lock(g_io_state_mutex);
                g_unpack_owners[hevent_loop(io)].push_back(std::move(setting));
            }
            hio_set_unpack(io, raw);
            return 0;
        }
        case 3007: {  // connUnsetUnpack(h=io)
            if (h == 0) return -1;
            hio_t* io = reinterpret_cast<hio_t*>(static_cast<intptr_t>(h));
            hio_unset_unpack(io);
            return 0;
        }
        case 3008: {  // connEnableSsl(h=io, a=ctxHandle)
            if (h == 0) return -1;
            hio_t* io = reinterpret_cast<hio_t*>(static_cast<intptr_t>(h));
            hssl_ctx_t ctx = a != 0 ? reinterpret_cast<hssl_ctx_t>(static_cast<intptr_t>(a)) : nullptr;
            if (ctx != nullptr) {
                if (hio_set_ssl_ctx(io, ctx) != 0) return -1;
            }
            return hio_enable_ssl(io);
        }
        case 3009: {  // connSetHostname(h=io, s1=hostname)
            if (h == 0 || s1 == nullptr) return -1;
            return hio_set_hostname(reinterpret_cast<hio_t*>(static_cast<intptr_t>(h)), s1);
        }
        case 3010: {  // tcpClientNewEx(h=loop, a=port, b=timeout, c=id, d=sslCtx, s1=host, s2=sni)
            ensure_logger_configured();
            if (h == 0 || s1 == nullptr) return 0;
            hssl_ctx_t ctx = d != 0 ? reinterpret_cast<hssl_ctx_t>(static_cast<intptr_t>(d)) : nullptr;
            hio_t* io = hio_create_socket(reinterpret_cast<hloop_t*>(static_cast<intptr_t>(h)),
                                          s1, static_cast<int>(a),
                                          ctx != nullptr ? HIO_TYPE_SSL : HIO_TYPE_TCP,
                                          HIO_CLIENT_SIDE);
            if (io == nullptr) return 0;
            hevent_set_userdata(io, reinterpret_cast<void*>(static_cast<intptr_t>(c)));
            if (ctx != nullptr) hio_set_ssl_ctx(io, ctx);
            if (s2 != nullptr && s2[0] != '\0') hio_set_hostname(io, s2);
            hio_setcb_connect(io, tcp_connect_cb);
            hio_setcb_close(io, tcp_close_cb);
            if (b > 0) hio_set_connect_timeout(io, static_cast<int>(b));
            if (hio_connect(io) != 0) return 0;
            return static_cast<int64_t>(reinterpret_cast<intptr_t>(io));
        }
        case 3011: {  // tcpServerNewEx(h=loop, a=port, b=id, c=sslCtx, s1=host)
            ensure_logger_configured();
            if (h == 0) return 0;
            const char* bind_host = (s1 != nullptr && s1[0] != '\0') ? s1 : "0.0.0.0";
            hssl_ctx_t ctx = c != 0 ? reinterpret_cast<hssl_ctx_t>(static_cast<intptr_t>(c)) : nullptr;
            hio_t* io = hio_create_socket(reinterpret_cast<hloop_t*>(static_cast<intptr_t>(h)),
                                          bind_host, static_cast<int>(a),
                                          ctx != nullptr ? HIO_TYPE_SSL : HIO_TYPE_TCP,
                                          HIO_SERVER_SIDE);
            if (io == nullptr) return 0;
            hevent_set_userdata(io, reinterpret_cast<void*>(static_cast<intptr_t>(b)));
            if (ctx != nullptr) hio_set_ssl_ctx(io, ctx);
            hio_setcb_accept(io, tcp_accept_cb);
            if (hio_accept(io) != 0) {
                hio_close(io);
                return 0;
            }
            return static_cast<int64_t>(reinterpret_cast<intptr_t>(io));
        }
        case 3012: {  // tcpServerNewUnix(h=loop, a=id, s1=path)
            ensure_logger_configured();
            if (h == 0 || s1 == nullptr) return 0;
            hio_t* io = hio_create_socket(reinterpret_cast<hloop_t*>(static_cast<intptr_t>(h)),
                                          s1, -1, HIO_TYPE_TCP, HIO_SERVER_SIDE);
            if (io == nullptr) return 0;
            hevent_set_userdata(io, reinterpret_cast<void*>(static_cast<intptr_t>(a)));
            hio_setcb_accept(io, tcp_accept_cb);
            if (hio_accept(io) != 0) {
                hio_close(io);
                return 0;
            }
            return static_cast<int64_t>(reinterpret_cast<intptr_t>(io));
        }
        case 3013: {  // tcpClientNewUnix(h=loop, a=timeout, b=id, s1=path)
            ensure_logger_configured();
            if (h == 0 || s1 == nullptr) return 0;
            hio_t* io = hio_create_socket(reinterpret_cast<hloop_t*>(static_cast<intptr_t>(h)),
                                          s1, -1, HIO_TYPE_TCP, HIO_CLIENT_SIDE);
            if (io == nullptr) return 0;
            hevent_set_userdata(io, reinterpret_cast<void*>(static_cast<intptr_t>(b)));
            hio_setcb_connect(io, tcp_connect_cb);
            hio_setcb_close(io, tcp_close_cb);
            if (a > 0) hio_set_connect_timeout(io, static_cast<int>(a));
            if (hio_connect(io) != 0) return 0;
            return static_cast<int64_t>(reinterpret_cast<intptr_t>(io));
        }
        case 3014: {  // udpServerNewUnix(h=loop, a=id, s1=path)
            ensure_logger_configured();
            if (h == 0 || s1 == nullptr) return 0;
            hio_t* io = hio_create_socket(reinterpret_cast<hloop_t*>(static_cast<intptr_t>(h)),
                                          s1, -1, HIO_TYPE_UDP, HIO_SERVER_SIDE);
            if (io == nullptr) return 0;
            hevent_set_userdata(io, reinterpret_cast<void*>(static_cast<intptr_t>(a)));
            hio_setcb_read(io, udp_read_cb);
            hio_read(io);
            return static_cast<int64_t>(reinterpret_cast<intptr_t>(io));
        }
        case 3015: {  // udpClientNewUnix(h=loop, a=id, s1=path)
            ensure_logger_configured();
            if (h == 0 || s1 == nullptr) return 0;
            hio_t* io = hio_create_socket(reinterpret_cast<hloop_t*>(static_cast<intptr_t>(h)),
                                          s1, -1, HIO_TYPE_UDP, HIO_CLIENT_SIDE);
            if (io == nullptr) return 0;
            hevent_set_userdata(io, reinterpret_cast<void*>(static_cast<intptr_t>(a)));
            hio_setcb_read(io, udp_read_cb);
            hio_read(io);
            return static_cast<int64_t>(reinterpret_cast<intptr_t>(io));
        }
        case 3016: {  // connSetupUpstream(h=io, a=port, b=ssl, c=udp, s1=host)
            if (h == 0 || s1 == nullptr) return 0;
            hio_t* io = reinterpret_cast<hio_t*>(static_cast<intptr_t>(h));
            hio_t* upstream = c != 0
                ? hio_setup_udp_upstream(io, s1, static_cast<int>(a))
                : hio_setup_tcp_upstream(io, s1, static_cast<int>(a), static_cast<int>(b));
            if (upstream != nullptr && c == 0) {
                // hio_setup_tcp_upstream() replaces both close callbacks with
                // hio_close_upstream(); keep our close callback on the accepted
                // side so Kotlin still observes the close and close_upstream
                // still tears down the peer socket.
                hio_setcb_close(io, tcp_close_cb);
            }
            return static_cast<int64_t>(reinterpret_cast<intptr_t>(upstream));
        }
        case 3017: {  // connSetKcp(h=io, data=9 little-endian int32 fields)
            if (h == 0 || data == nullptr || len < 9 * 4) return -1;
            // 0 conv, 1 nodelay, 2 interval, 3 fastresend, 4 nocwnd,
            // 5 sndwnd, 6 rcvwnd, 7 mtu, 8 update_interval
            const auto* p = static_cast<const unsigned char*>(data);
            auto read_u32 = [&p](int index) -> uint32_t {
                const unsigned char* q = p + index * 4;
                return static_cast<uint32_t>(q[0]) | (static_cast<uint32_t>(q[1]) << 8) |
                       (static_cast<uint32_t>(q[2]) << 16) | (static_cast<uint32_t>(q[3]) << 24);
            };
            hio_t* io = reinterpret_cast<hio_t*>(static_cast<intptr_t>(h));
            kcp_setting_t setting;
            std::memset(&setting, 0, sizeof(setting));
            setting.conv = read_u32(0);
            setting.nodelay = static_cast<int>(read_u32(1));
            setting.interval = static_cast<int>(read_u32(2));
            setting.fastresend = static_cast<int>(read_u32(3));
            setting.nocwnd = static_cast<int>(read_u32(4));
            setting.sndwnd = static_cast<int>(read_u32(5));
            setting.rcvwnd = static_cast<int>(read_u32(6));
            setting.mtu = static_cast<int>(read_u32(7));
            setting.update_interval = static_cast<int>(read_u32(8));
            if (setting.update_interval <= 0) setting.update_interval = 10;
            if (setting.interval <= 0) setting.interval = 40;
            if (setting.mtu <= 0) setting.mtu = 1400;
            std::unique_ptr<kcp_setting_t> owned(new kcp_setting_t(setting));
            kcp_setting_t* raw = owned.get();
            {
                std::lock_guard<std::mutex> lock(g_io_state_mutex);
                g_kcp_owners[hevent_loop(io)].push_back(std::move(owned));
            }
            return hio_set_kcp(io, raw);
        }
        case 3018: {  // udpCloseRudp(h=io) -- or close this peer for KCP
            if (h == 0) return -1;
            hio_t* io = reinterpret_cast<hio_t*>(static_cast<intptr_t>(h));
#if WITH_RUDP
            return hio_close_rudp(io, nullptr);
#else
            return hio_close(io);
#endif
        }
        case 3019: {  // sslCtxNew(s1=crt\nkey\nca\ncaPath, a=verify, b=endpoint)
            hssl_ctx_opt_t opt;
            std::memset(&opt, 0, sizeof(opt));
            std::vector<std::string> fields;
            if (s1 != nullptr) {
                const char* p = s1;
                while (true) {
                    const char* nl = std::strchr(p, '\n');
                    fields.emplace_back(nl != nullptr ? std::string(p, static_cast<size_t>(nl - p))
                                                      : std::string(p));
                    if (nl == nullptr) break;
                    p = nl + 1;
                }
            }
            while (fields.size() < 4) fields.emplace_back();
            opt.crt_file = fields[0].empty() ? nullptr : fields[0].c_str();
            opt.key_file = fields[1].empty() ? nullptr : fields[1].c_str();
            opt.ca_file = fields[2].empty() ? nullptr : fields[2].c_str();
            opt.ca_path = fields[3].empty() ? nullptr : fields[3].c_str();
            opt.verify_peer = static_cast<short>(a);
            opt.endpoint = static_cast<short>(b);
            hssl_ctx_t ctx = hssl_ctx_new(&opt);
            return static_cast<int64_t>(reinterpret_cast<intptr_t>(ctx));
        }
        case 3020: {  // sslCtxFree(h=ctx)
            if (h == 0) return 0;
            hssl_ctx_free(reinterpret_cast<hssl_ctx_t>(static_cast<intptr_t>(h)));
            return 0;
        }
        case 3021: {  // sslSetDefaultCtx(h=ctx)
            g_ssl_ctx = h != 0 ? reinterpret_cast<hssl_ctx_t>(static_cast<intptr_t>(h)) : nullptr;
            return 0;
        }
        case 3024: {  // connTryWriteOnLoop(h=io, data); -2 = caller is not loop thread
            if (h == 0) return -1;
            hio_t* io = reinterpret_cast<hio_t*>(static_cast<intptr_t>(h));
            hloop_t* loop = hevent_loop(io);
            if (loop == nullptr || hloop_tid(loop) != hv_gettid()) return -2;
            if (data == nullptr || len <= 0) return 0;
            return hio_write(io, data, static_cast<size_t>(len));
        }

        // ---- 4xxx: HTTP client ----
        case 4001: {  // httpReqNew(s1=method, s2=url)
            auto* w = new HttpReqWrapper();
            w->req.method = http_method_enum(s1 != nullptr ? s1 : "GET");
            if (s2 != nullptr) w->req.url = s2;
            return static_cast<int64_t>(reinterpret_cast<intptr_t>(w));
        }
        case 4002: {  // httpReqFree
            delete as_http_req(h);
            return 0;
        }
        case 4003: {  // httpReqSetOption(h, a=option, b, c)
            HttpReqWrapper* w = as_http_req(h);
            if (w == nullptr) return -1;
            switch (static_cast<int>(a)) {
                case 0:
                    w->req.timeout = static_cast<uint16_t>(b);
                    w->req.connect_timeout = c > 0 ? static_cast<uint16_t>(c) : static_cast<uint16_t>(b);
                    return 0;
                case 1: w->req.redirect = b != 0; return 0;
                case 2:
                    w->req.retry_count = static_cast<int>(b);
                    w->req.retry_delay = static_cast<int>(c);
                    return 0;
                case 3:
                    if (c < 0) {
                        w->req.headers["Range"] = "bytes=" + std::to_string(b) + "-";
                    } else {
                        w->req.SetRange(static_cast<long>(b), static_cast<long>(c));
                    }
                    return 0;
                case 4: w->req.cancel = 1; return 0;
                case 5:
                    w->req.http_major = static_cast<unsigned short>(b);
                    w->req.http_minor = static_cast<unsigned short>(c);
                    return 0;
                default: return -1;
            }
        }
        case 4004: {  // httpReqSetProxy(h, s1=host, a=port)
            HttpReqWrapper* w = as_http_req(h);
            if (w == nullptr || s1 == nullptr) return -1;
            w->req.SetProxy(s1, static_cast<int>(a));
            return 0;
        }
        case 4005: {  // httpReqSetHeader(h, s1=name, s2=value)
            HttpReqWrapper* w = as_http_req(h);
            if (w == nullptr || s1 == nullptr) return -1;
            w->req.headers[s1] = s2 != nullptr ? s2 : "";
            return 0;
        }
        case 4006: {  // httpReqDelHeader(h, s1=name)
            HttpReqWrapper* w = as_http_req(h);
            if (w == nullptr || s1 == nullptr) return -1;
            w->req.headers.erase(s1);
            return 0;
        }
        case 4007: {  // httpReqSetAuth(h, a=type, s1, s2)
            HttpReqWrapper* w = as_http_req(h);
            if (w == nullptr) return -1;
            if (a == 0) {
                w->req.SetBasicAuth(s1 != nullptr ? s1 : "", s2 != nullptr ? s2 : "");
                return 0;
            }
            if (a == 1) {
                w->req.SetBearerTokenAuth(s1 != nullptr ? s1 : "");
                return 0;
            }
            return -1;
        }
        case 4008: {  // httpReqSetSslCtx(h, a=ctx)
            HttpReqWrapper* w = as_http_req(h);
            if (w == nullptr) return -1;
            w->ssl_ctx = a != 0 ? reinterpret_cast<hssl_ctx_t>(static_cast<intptr_t>(a)) : nullptr;
            return 0;
        }
        case 4009: {  // httpReqSetBody(h, data)
            HttpReqWrapper* w = as_http_req(h);
            if (w == nullptr) return -1;
            if (data != nullptr && len > 0) {
                w->req.body.assign(static_cast<const char*>(data), static_cast<size_t>(len));
            } else {
                w->req.body.clear();
            }
            return 0;
        }
        case 4010: {  // httpSend(h=reqHandle) -> response handle
            HttpReqWrapper* w = as_http_req(h);
            if (w == nullptr) return 0;
            return static_cast<int64_t>(reinterpret_cast<intptr_t>(http_send_wrapper(w)));
        }
        case 4011: {  // httpSendAsync(h=reqHandle, a=requestId)
            HttpReqWrapper* w = as_http_req(h);
            if (w == nullptr) return -1;
            return http_send_async_wrapper(w, a, false);
        }
        case 4012: {  // httpSendStreamAsync(h=reqHandle, a=requestId)
            HttpReqWrapper* w = as_http_req(h);
            if (w == nullptr) return -1;
            return http_send_async_wrapper(w, a, true);
        }
        case 4013: {  // httpCancel(a=requestId)
            std::lock_guard<std::mutex> lock(g_http_async_req_mutex);
            auto it = g_http_async_requests.find(a);
            if (it == g_http_async_requests.end()) return -1;
            if (it->second) it->second->cancel = 1;
            return 0;
        }
        case 4024: {  // httpRespFree(h=response handle)
            delete reinterpret_cast<hv_kmp_http_response*>(static_cast<intptr_t>(h));
            return 0;
        }
        case 4030: {  // httpClientNew(s1=host, a=port, b=https)
            http_client_t* cli = http_client_new(
                (s1 != nullptr && s1[0] != '\0') ? s1 : nullptr,
                static_cast<int>(a > 0 ? a : 80), static_cast<int>(b));
            return static_cast<int64_t>(reinterpret_cast<intptr_t>(cli));
        }
        case 4031: {  // httpClientFree
            if (h != 0) {
                http_client_del(reinterpret_cast<http_client_t*>(static_cast<intptr_t>(h)));
            }
            return 0;
        }
        case 4032: {  // httpClientSetTimeout(h, a=sec)
            if (h == 0) return -1;
            return http_client_set_timeout(reinterpret_cast<http_client_t*>(static_cast<intptr_t>(h)),
                                           static_cast<int>(a));
        }
        case 4033: {  // httpClientSetSslCtx(h, a=ctx)
            if (h == 0) return -1;
            return http_client_set_ssl_ctx(
                reinterpret_cast<http_client_t*>(static_cast<intptr_t>(h)),
                a != 0 ? reinterpret_cast<hssl_ctx_t>(static_cast<intptr_t>(a)) : nullptr);
        }
        case 4034: {  // httpClientHeaderOp(h, a=0 clear,1 set s1/s2,2 del s1)
            if (h == 0) return -1;
            auto* cli = reinterpret_cast<http_client_t*>(static_cast<intptr_t>(h));
            switch (static_cast<int>(a)) {
                case 0: return http_client_clear_headers(cli);
                case 1: return http_client_set_header(cli, s1 != nullptr ? s1 : "", s2 != nullptr ? s2 : "");
                case 2: return s1 != nullptr ? http_client_del_header(cli, s1) : -1;
                default: return -1;
            }
        }
        case 4036: {  // httpClientProxyOp(h, a=0 http,1 https,2 noProxy, s1=host, b=port)
            if (h == 0 || s1 == nullptr) return -1;
            auto* cli = reinterpret_cast<http_client_t*>(static_cast<intptr_t>(h));
            switch (static_cast<int>(a)) {
                case 0: return http_client_set_http_proxy(cli, s1, static_cast<int>(b));
                case 1: return http_client_set_https_proxy(cli, s1, static_cast<int>(b));
                case 2: return http_client_add_no_proxy(cli, s1);
                default: return -1;
            }
        }
        case 4037: {  // httpClientSend(h=client, a=reqHandle)
            if (h == 0) return 0;
            HttpReqWrapper* w = as_http_req(a);
            if (w == nullptr) return 0;
            if (w->ssl_ctx != nullptr) {
                // Honor a request-scoped TLS context. libhv's http_client_t is
                // opaque here and http_client_send() only reads cli->ssl_ctx.
                return static_cast<int64_t>(reinterpret_cast<intptr_t>(http_send_wrapper(w)));
            }
            auto* cli = reinterpret_cast<http_client_t*>(static_cast<intptr_t>(h));
            HttpResponse resp;
            int ret = http_client_send(cli, &w->req, &resp);
            auto* out = new hv_kmp_http_response();
            if (ret != ERR_OK) {
                out->error = ret;
                return static_cast<int64_t>(reinterpret_cast<intptr_t>(out));
            }
            fill_response(out, resp);
            return static_cast<int64_t>(reinterpret_cast<intptr_t>(out));
        }
        case 4038: {  // httpClientSendAsync(h=client, a=reqHandle, b=requestId)
            if (h == 0) return -1;
            HttpReqWrapper* w = as_http_req(a);
            if (w == nullptr) return -1;
            if (w->ssl_ctx != nullptr) {
                return http_send_async_ssl(w, b, false);
            }
            auto* cli = reinterpret_cast<http_client_t*>(static_cast<intptr_t>(h));
            HttpRequestPtr reqPtr = std::make_shared<HttpRequest>(w->req);
            {
                std::lock_guard<std::mutex> lock(g_http_async_req_mutex);
                g_http_async_requests[b] = reqPtr;
            }
            int ret = http_client_send_async(
                cli, reqPtr,
                [b](const HttpResponsePtr& resp) {
                    {
                        std::lock_guard<std::mutex> lock(g_http_async_req_mutex);
                        g_http_async_requests.erase(b);
                    }
                    hv_kmp_http_response out;
                    if (resp) fill_response(&out, *resp);
                    else out.error = ERR_RESPONSE;
                    deliver(HV_KMP_EVENT_HTTP_RESPONSE, b, nullptr, 0,
                            static_cast<int64_t>(reinterpret_cast<intptr_t>(&out)), out.error);
                });
            if (ret != 0) {
                std::lock_guard<std::mutex> lock(g_http_async_req_mutex);
                g_http_async_requests.erase(b);
            }
            return ret;
        }
        case 4039: {  // httpClientClose
            if (h == 0) return -1;
            return http_client_close(reinterpret_cast<http_client_t*>(static_cast<intptr_t>(h)));
        }

        // ---- 5xxx: HTTP server ----
        case 5001: {  // httpServerNewEx(s1=host, a=port, b=workers, c=processes)
            auto* srv = static_cast<hv_kmp_http_server*>(hv_kmp_http_server_new(s1, static_cast<int>(a)));
            if (srv == nullptr) return 0;
            if (b > 0) srv->server.worker_threads = static_cast<int>(b);
            if (c > 0) srv->server.worker_processes = static_cast<int>(c);
            return static_cast<int64_t>(reinterpret_cast<intptr_t>(srv));
        }
        case 5002: {  // httpServerSet(h, a=key, b=val, s1, s2)
            if (h == 0) return -1;
            auto* srv = reinterpret_cast<hv_kmp_http_server*>(static_cast<intptr_t>(h));
            switch (static_cast<int>(a)) {
                case 0: srv->server.worker_threads = static_cast<int>(b); return 0;
                case 1: srv->server.worker_processes = static_cast<int>(b); return 0;
                case 2: srv->server.worker_connections = static_cast<uint32_t>(b); return 0;
                case 3: srv->server.http_version = static_cast<int>(b); return 0;
                case 4: srv->service.keepalive_timeout = static_cast<int>(b); return 0;
                case 5: srv->service.limit_rate = static_cast<int>(b); return 0;
                case 6: srv->service.document_root = s1 != nullptr ? s1 : ""; return 0;
                case 7: srv->service.home_page = s1 != nullptr ? s1 : ""; return 0;
                case 8: srv->service.error_page = s1 != nullptr ? s1 : ""; return 0;
                case 9: srv->service.index_of = s1 != nullptr ? s1 : ""; return 0;
                case 10: srv->service.enable_access_log = b != 0 ? 1 : 0; return 0;
                case 11: if (b != 0) srv->service.EnableForwardProxy(); return 0;
                case 12: if (s1 != nullptr) srv->service.AddTrustProxy(s1); return 0;
                case 13: if (s1 != nullptr) srv->service.AddNoProxy(s1); return 0;
                case 14: if (b != 0) srv->service.AllowCORS(); return 0;
                case 15: if (s1 != nullptr && s2 != nullptr) srv->service.Static(s1, s2); return 0;
                case 16: if (s1 != nullptr && s2 != nullptr) srv->service.Proxy(s1, s2); return 0;
                case 17: srv->service.max_file_cache_size = static_cast<int>(b); return 0;
                case 18: srv->service.file_cache_expired_time = static_cast<int>(b); return 0;
                case 19: srv->service.file_cache_stat_interval = static_cast<int>(b); return 0;
                case 20: srv->service.proxy_connect_timeout = static_cast<int>(b); return 0;
                case 21: srv->service.proxy_read_timeout = static_cast<int>(b); return 0;
                case 22: srv->service.proxy_write_timeout = static_cast<int>(b); return 0;
                case 23: srv->service.base_url = s1 != nullptr ? s1 : ""; return 0;
                default: return -1;
            }
        }
        case 5003: {  // httpServerEnableSsl(h, a=httpsPort, b=ctx)
            if (h == 0) return -1;
            auto* srv = reinterpret_cast<hv_kmp_http_server*>(static_cast<intptr_t>(h));
            srv->server.https_port = static_cast<int>(a);
            srv->server.ssl_ctx = b != 0 ? reinterpret_cast<hssl_ctx_t>(static_cast<intptr_t>(b)) : nullptr;
            srv->server.alloced_ssl_ctx = 0;
            return 0;
        }
        case 5004: {  // httpServerRouteAsync(h, s1=method, s2=path, a=routeId)
            if (h == 0 || s1 == nullptr || s2 == nullptr) return -1;
            auto* srv = reinterpret_cast<hv_kmp_http_server*>(static_cast<intptr_t>(h));
            int64_t routeId = a;
            srv->service.AddRoute(s2, http_method_enum(s1),
                http_handler(http_async_handler([routeId](const HttpRequestPtr& req,
                                                          const HttpResponseWriterPtr& writer) {
                    hv_kmp_http_req_ctx ctx;
                    ctx.req = req.get();
                    ctx.resp = nullptr;
                    ctx.route_id = routeId;
                    ctx.method = req ? req->Method() : "";
                    if (req) {
                        ctx.url = req->url;
                        ctx.path = req->Path();
                        ctx.headers = headers_to_text(req->headers);
                    }
                    int64_t wid = g_http_writer_next_id.fetch_add(1);
                    ctx.writer_id = wid;
                    {
                        std::lock_guard<std::mutex> lock(g_http_writer_mutex);
                        HttpWriterEntry entry;
                        entry.writer = writer;
                        entry.route_id = routeId;
                        g_http_writers[wid] = entry;
                    }
                    if (writer) {
                        writer->onclose = [routeId, wid]() {
                            bool had = false;
                            {
                                std::lock_guard<std::mutex> lock(g_http_writer_mutex);
                                had = g_http_writers.erase(wid) > 0;
                            }
                            if (had) {
                                deliver(HV_KMP_EVENT_HTTP_WRITER_CLOSE, routeId, nullptr, 0, wid, 0);
                            }
                        };
                    }
                    deliver(HV_KMP_EVENT_HTTP_REQUEST, routeId, nullptr, 0,
                            static_cast<int64_t>(reinterpret_cast<intptr_t>(&ctx)), 0);
                })));
            return 0;
        }
        case 5005: {  // httpServerMiddleware(h, a=eventId)
            if (h == 0) return -1;
            auto* srv = reinterpret_cast<hv_kmp_http_server*>(static_cast<intptr_t>(h));
            int64_t eventId = a;
            srv->service.Use(http_sync_handler([eventId](HttpRequest* req, HttpResponse* resp) -> int {
                hv_kmp_http_req_ctx ctx;
                ctx.req = req;
                ctx.resp = resp;
                ctx.route_id = eventId;
                ctx.method = req != nullptr ? req->Method() : "";
                if (req != nullptr) {
                    ctx.url = req->url;
                    ctx.path = req->Path();
                    ctx.headers = headers_to_text(req->headers);
                }
                deliver(HV_KMP_EVENT_HTTP_REQUEST, eventId, nullptr, 0,
                        static_cast<int64_t>(reinterpret_cast<intptr_t>(&ctx)), 0);
                if (ctx.middlewareContinue) return HTTP_STATUS_NEXT;
                return resp != nullptr ? static_cast<int>(resp->status_code) : HTTP_STATUS_NEXT;
            }));
            return 0;
        }
        case 5010: {  // httpCtxRespond(h=ctx, a=status, s1=headers, data=body)
            auto* ctx = const_cast<hv_kmp_http_req_ctx*>(
                static_cast<const hv_kmp_http_req_ctx*>(const_cast<const void*>(
                    reinterpret_cast<const void*>(static_cast<intptr_t>(h)))));
            if (ctx == nullptr || ctx->resp == nullptr) return -1;
            ctx->resp->status_code = static_cast<http_status>(a);
            apply_headers_text(ctx->resp->headers, s1);
            if (data != nullptr && len > 0) {
                ctx->resp->body.assign(static_cast<const char*>(data), static_cast<size_t>(len));
            } else {
                ctx->resp->body.clear();
            }
            return 0;
        }
        case 5011: {  // httpCtxContinue(h=ctx)
            auto* ctx = reinterpret_cast<hv_kmp_http_req_ctx*>(static_cast<intptr_t>(h));
            if (ctx == nullptr) return -1;
            ctx->middlewareContinue = true;
            return 0;
        }
        case 5012: {  // HTTP_REQ_WRITER_ID(h=ctx)
            auto* ctx = reinterpret_cast<hv_kmp_http_req_ctx*>(static_cast<intptr_t>(h));
            return ctx != nullptr ? ctx->writer_id : 0;
        }
        case 5013: {  // httpReqRespondFile(h=ctx, s1=path, a=status, s2=contentType)
            auto* ctx = reinterpret_cast<hv_kmp_http_req_ctx*>(static_cast<intptr_t>(h));
            if (ctx == nullptr || ctx->resp == nullptr || s1 == nullptr) return -1;
            ctx->responded = true;
            int status = ctx->resp->File(s1);
            if (status != 200) {
                ctx->resp->status_code = static_cast<http_status>(status);
                return status;
            }
            if (a > 0) ctx->resp->status_code = static_cast<http_status>(a);
            if (s2 != nullptr && s2[0] != '\0') ctx->resp->headers["Content-Type"] = s2;
            if (data != nullptr && len > 0) {
                std::string headerText(static_cast<const char*>(data), static_cast<size_t>(len));
                apply_headers_text(ctx->resp->headers, headerText.c_str());
            }
            return 200;
        }
        case 5014: {  // httpReqRespondRedirect(h=ctx, s1=location, a=status)
            auto* ctx = reinterpret_cast<hv_kmp_http_req_ctx*>(static_cast<intptr_t>(h));
            if (ctx == nullptr || ctx->resp == nullptr || s1 == nullptr) return -1;
            ctx->responded = true;
            return ctx->resp->Redirect(s1, static_cast<http_status>(a > 0 ? a : HTTP_STATUS_FOUND));
        }
        case 5015: {  // httpReqSaveFormFile(h=ctx, s1=name, s2=path)
            auto* ctx = reinterpret_cast<hv_kmp_http_req_ctx*>(static_cast<intptr_t>(h));
            if (ctx == nullptr || ctx->req == nullptr || s1 == nullptr || s2 == nullptr) return -1;
            ctx->req->ParseBody();
            const auto& form = ctx->req->form;
            auto it = form.find(s1);
            if (it == form.end() || it->second.content.empty()) return HTTP_STATUS_BAD_REQUEST;
            std::string target(s2);
            if (hv_isdir(s2)) {
                std::string filename = it->second.filename;
                size_t sep = filename.find_last_of("/\\");
                if (sep != std::string::npos) filename = filename.substr(sep + 1);
                if (filename.empty() || filename == "." || filename == ".." ||
                    filename.find('/') != std::string::npos || filename.find('\\') != std::string::npos) {
                    return HTTP_STATUS_BAD_REQUEST;
                }
                if (!target.empty() && target.back() != '/' && target.back() != '\\') target += '/';
                target += filename;
            }
            return write_file_all(target.c_str(), it->second.content.data(),
                                  static_cast<int>(it->second.content.size())) == 0
                ? HTTP_STATUS_OK : HTTP_STATUS_INTERNAL_SERVER_ERROR;
        }
        case 5016: {  // httpServerEnableWs(h, a=eventId, b=pingMs)
            if (h == 0) return -1;
            auto* srv = reinterpret_cast<hv_kmp_http_server*>(static_cast<intptr_t>(h));
            int64_t eventId = a;
            srv->ws_event_id = eventId;
            srv->ws_enabled = true;
            srv->ws_service.ping_interval = static_cast<int>(b);
            srv->ws_service.onopen = [eventId](const WebSocketChannelPtr& channel,
                                               const HttpRequestPtr& req) {
                int64_t wsId = g_ws_server_next_id.fetch_add(1);
                {
                    std::lock_guard<std::mutex> lock(g_ws_server_mutex);
                    g_ws_server_channels[wsId] = channel;
                    g_ws_server_ids[channel.get()] = wsId;
                }
                std::string path = req ? req->Path() : "";
                deliver(HV_KMP_EVENT_WS_OPEN, eventId, path.data(),
                        static_cast<int>(path.size()), wsId, 0);
            };
            srv->ws_service.onmessage = [eventId](const WebSocketChannelPtr& channel,
                                                  const std::string& msg) {
                int64_t wsId = 0;
                {
                    std::lock_guard<std::mutex> lock(g_ws_server_mutex);
                    auto it = g_ws_server_ids.find(channel.get());
                    if (it != g_ws_server_ids.end()) wsId = it->second;
                }
                if (wsId == 0) return;
                deliver(HV_KMP_EVENT_WS_MESSAGE, eventId, msg.data(),
                        static_cast<int>(msg.size()), wsId, static_cast<int>(channel->opcode));
            };
            srv->ws_service.onclose = [eventId](const WebSocketChannelPtr& channel) {
                int64_t wsId = 0;
                {
                    std::lock_guard<std::mutex> lock(g_ws_server_mutex);
                    auto it = g_ws_server_ids.find(channel.get());
                    if (it != g_ws_server_ids.end()) {
                        wsId = it->second;
                        g_ws_server_ids.erase(it);
                        g_ws_server_channels.erase(wsId);
                    }
                }
                if (wsId != 0) {
                    deliver(HV_KMP_EVENT_WS_CLOSE, eventId, nullptr, 0, wsId, 0);
                }
            };
            srv->server.ws = &srv->ws_service;
            return 0;
        }
        case 5017: {  // httpWriterOp(h=writerId, a=op, b=num, s1, s2, data)
            return http_writer_op(h, a, b, s1, s2, data, len);
        }
        case 5018: {  // wsServerOp(h=wsId, a=op, b=opcode, data)
            if (h == 0) return -1;
            WebSocketChannelPtr channel;
            {
                std::lock_guard<std::mutex> lock(g_ws_server_mutex);
                auto it = g_ws_server_channels.find(h);
                if (it != g_ws_server_channels.end()) channel = it->second;
            }
            if (!channel) return -1;
            switch (static_cast<int>(a)) {
                case 0:
                    return channel->send(static_cast<const char*>(data), len,
                                         static_cast<ws_opcode>(b));
                case 1: return channel->sendPing();
                case 2: return channel->close();
                case 3: return channel->isConnected() ? 1 : 0;
                default: return -1;
            }
        }
        case 5019: {  // HTTP_CTX_SET_STATUS(h=ctx, a=status)
            auto* ctx = reinterpret_cast<hv_kmp_http_req_ctx*>(static_cast<intptr_t>(h));
            if (ctx == nullptr || ctx->resp == nullptr) return -1;
            ctx->resp->status_code = static_cast<http_status>(a);
            return 0;
        }
        case 5020: {  // httpReqClientPort(h=ctx)
            auto* ctx = reinterpret_cast<hv_kmp_http_req_ctx*>(static_cast<intptr_t>(h));
            return ctx != nullptr && ctx->req != nullptr ? ctx->req->client_addr.port : 0;
        }
        case 5028: {  // HTTP_CTX_SET_HEADER(h=ctx, s1=name, s2=value)
            auto* ctx = reinterpret_cast<hv_kmp_http_req_ctx*>(static_cast<intptr_t>(h));
            if (ctx == nullptr || ctx->resp == nullptr || s1 == nullptr) return -1;
            ctx->resp->headers[s1] = s2 != nullptr ? s2 : "";
            return 0;
        }
        case 5029: {  // HTTP_CTX_SET_BODY(h=ctx, data)
            auto* ctx = reinterpret_cast<hv_kmp_http_req_ctx*>(static_cast<intptr_t>(h));
            if (ctx == nullptr || ctx->resp == nullptr) return -1;
            if (data != nullptr && len > 0) {
                ctx->resp->body.assign(static_cast<const char*>(data), static_cast<size_t>(len));
            } else {
                ctx->resp->body.clear();
            }
            return 0;
        }

        // ---- 6xxx: WebSocket client ----
        case 6001: {  // wsClientNew(a=eventId)
            auto* w = new WsClientWrapper();
            w->event_id = a;
            w->client = new hv::WebSocketClient();
            w->client->onopen = [w]() {
                deliver(HV_KMP_EVENT_WS_CLIENT_OPEN, w->event_id, nullptr, 0, 0, 0);
            };
            w->client->onmessage = [w](const std::string& msg) {
                int opcode = static_cast<int>(w->client->opcode());
                deliver(HV_KMP_EVENT_WS_CLIENT_MESSAGE, w->event_id, msg.data(),
                        static_cast<int>(msg.size()), 0, opcode);
            };
            w->client->onclose = [w]() {
                deliver(HV_KMP_EVENT_WS_CLIENT_CLOSE, w->event_id, nullptr, 0, 0, 0);
            };
            return static_cast<int64_t>(reinterpret_cast<intptr_t>(w));
        }
        case 6002: {  // wsClientFree(h)
            auto* w = reinterpret_cast<WsClientWrapper*>(static_cast<intptr_t>(h));
            if (w == nullptr) return 0;
            auto loop = w->client != nullptr ? w->client->loop() : hv::EventLoopPtr();
            if (loop && loop->isInLoopThread()) {
                // Called from the client's own callback: joining would deadlock
                // and deleting here would destroy the running callback target.
                w->client->stop(false);
                auto* client = w->client;
                w->client = nullptr;
                std::thread([w, client, loop]() {
                    bool stopped = false;
                    for (int i = 0; i < 5000; ++i) {
                        if (loop->isStopped()) {
                            stopped = true;
                            break;
                        }
                        std::this_thread::sleep_for(std::chrono::milliseconds(1));
                    }
                    if (!stopped) return;  // leak rather than free under a live callback
                    delete client;
                    delete w;
                }).detach();
                return 0;
            }
            if (w->client != nullptr) {
                w->client->stop(true);
                delete w->client;
                w->client = nullptr;
            }
            delete w;
            return 0;
        }
        case 6003: {  // wsClientOpen(h, s1=url, s2=headersText, a=pingIntervalMs)
            auto* w = reinterpret_cast<WsClientWrapper*>(static_cast<intptr_t>(h));
            if (w == nullptr || w->client == nullptr || s1 == nullptr) return -1;
            if (a > 0) w->client->setPingInterval(static_cast<int>(a));
            http_headers headers;
            apply_headers_text(headers, s2);
            return w->client->open(s1, headers);
        }
        case 6004: {  // wsClientClose(h)
            auto* w = reinterpret_cast<WsClientWrapper*>(static_cast<intptr_t>(h));
            if (w == nullptr || w->client == nullptr) return -1;
            return w->client->close();
        }
        case 6005: {  // wsClientSend(h, a=opcode, data)
            auto* w = reinterpret_cast<WsClientWrapper*>(static_cast<intptr_t>(h));
            if (w == nullptr || w->client == nullptr) return -1;
            enum ws_opcode opcode = static_cast<enum ws_opcode>(a >= 0 ? a : WS_OPCODE_TEXT);
            return w->client->send(data != nullptr ? static_cast<const char*>(data) : "",
                                   len > 0 ? len : 0, opcode);
        }
        case 6006: {  // wsClientSendPing(h)
            auto* w = reinterpret_cast<WsClientWrapper*>(static_cast<intptr_t>(h));
            if (w == nullptr || w->client == nullptr) return -1;
            return w->client->send("", 0, WS_OPCODE_PING);
        }
        case 6007: {  // wsClientIsConnected(h)
            auto* w = reinterpret_cast<WsClientWrapper*>(static_cast<intptr_t>(h));
            if (w == nullptr || w->client == nullptr) return 0;
            return w->client->isConnected() ? 1 : 0;
        }
        case 6008: {  // wsClientSetReconnect(h, a=min, b=max, c=policy, d=maxRetry)
            auto* w = reinterpret_cast<WsClientWrapper*>(static_cast<intptr_t>(h));
            if (w == nullptr || w->client == nullptr) return -1;
            reconn_setting_init(&w->reconn);
            if (a > 0) w->reconn.min_delay = static_cast<uint32_t>(a);
            if (b > 0) w->reconn.max_delay = static_cast<uint32_t>(b);
            if (c >= 0) w->reconn.delay_policy = static_cast<uint32_t>(c);
            if (d >= 0) w->reconn.max_retry_cnt = static_cast<uint32_t>(d);
            w->has_reconn = true;
            w->client->setReconnect(&w->reconn);
            return 0;
        }
        case 6009: {  // wsClientSetSsl(h, s1=crt\nkey\nca\ncaPath\nverify)
            auto* w = reinterpret_cast<WsClientWrapper*>(static_cast<intptr_t>(h));
            if (w == nullptr || w->client == nullptr || s1 == nullptr) return -1;
            std::vector<std::string> fields;
            const char* p = s1;
            while (true) {
                const char* nl = std::strchr(p, '\n');
                fields.emplace_back(nl != nullptr ? std::string(p, static_cast<size_t>(nl - p))
                                                  : std::string(p));
                if (nl == nullptr) break;
                p = nl + 1;
            }
            while (fields.size() < 5) fields.emplace_back();
            w->tls_crt_file = fields[0];
            w->tls_key_file = fields[1];
            w->tls_ca_file = fields[2];
            w->tls_ca_path = fields[3];
            hssl_ctx_opt_t opt;
            std::memset(&opt, 0, sizeof(opt));
            opt.crt_file = w->tls_crt_file.empty() ? nullptr : w->tls_crt_file.c_str();
            opt.key_file = w->tls_key_file.empty() ? nullptr : w->tls_key_file.c_str();
            opt.ca_file = w->tls_ca_file.empty() ? nullptr : w->tls_ca_file.c_str();
            opt.ca_path = w->tls_ca_path.empty() ? nullptr : w->tls_ca_path.c_str();
            opt.verify_peer = fields[4] == "1" ? 1 : 0;
            opt.endpoint = HSSL_CLIENT;
            w->client->withTLS(&opt);
            return 0;
        }
        case 6010: {  // wsClientSetConnectTimeout(h, a=ms)
            auto* w = reinterpret_cast<WsClientWrapper*>(static_cast<intptr_t>(h));
            if (w == nullptr || w->client == nullptr) return -1;
            if (a > 0) w->client->setConnectTimeout(static_cast<int>(a));
            return 0;
        }

        // ---- 7xxx: MQTT client ----
        case 7001: {  // mqttNew(h=loop, a=eventId, s1=clientId)
            hloop_t* loop = h != 0
                ? reinterpret_cast<hloop_t*>(static_cast<intptr_t>(h)) : hloop_new(0);
            if (loop == nullptr) return 0;
            mqtt_client_t* cli = mqtt_client_new(loop);
            if (cli == nullptr) {
                if (h == 0) hloop_free(&loop);
                return 0;
            }
            auto* w = new MqttWrapper();
            w->client = cli;
            w->owned_loop = (h == 0) ? loop : nullptr;
            w->event_id = a;
            {
                std::lock_guard<std::mutex> lock(g_mqtt_mutex);
                g_mqtt_wrappers[cli] = a;
            }
            if (s1 != nullptr && s1[0] != '\0') mqtt_client_set_id(cli, s1);
            mqtt_client_set_callback(cli, hv_kmp_mqtt_cb);
            return static_cast<int64_t>(reinterpret_cast<intptr_t>(w));
        }
        case 7002: {  // mqttFree(h)
            auto* w = reinterpret_cast<MqttWrapper*>(static_cast<intptr_t>(h));
            if (w == nullptr) return 0;
            mqtt_client_t* cli = w->client;
            hloop_t* owned_loop = w->owned_loop;
            if (cli != nullptr) {
                {
                    std::lock_guard<std::mutex> lock(g_mqtt_mutex);
                    g_mqtt_wrappers.erase(cli);
                }
            }
            if (cli != nullptr && owned_loop != nullptr) {
                {
                    std::lock_guard<std::mutex> lock(w->state_mutex);
                    if (w->run_active && w->run_thread == std::this_thread::get_id()) {
                        w->free_pending = true;
                        if (cli->loop != nullptr) hloop_stop(cli->loop);
                        return 0;
                    }
                }
                bool active = false;
                {
                    std::lock_guard<std::mutex> lock(w->state_mutex);
                    active = w->run_active;
                }
                if (active) {
                    // Wait until hloop_run has actually started before stopping
                    // it, so a stop racing with startup is not lost.
                    for (int i = 0; i < 5000; ++i) {
                        {
                            std::lock_guard<std::mutex> lock(w->state_mutex);
                            if (!w->run_active) break;
                        }
                        if (cli->loop != nullptr &&
                            hloop_status(cli->loop) == HLOOP_STATUS_RUNNING) {
                            hloop_stop(cli->loop);
                            break;
                        }
                        std::this_thread::sleep_for(std::chrono::milliseconds(1));
                    }
                    if (cli->loop != nullptr) hloop_stop(cli->loop);
                    std::unique_lock<std::mutex> lock(w->state_mutex);
                    w->state_cv.wait(lock, [&]() { return !w->run_active; });
                }
                w->client = nullptr;
                detach_and_free_mqtt_client(cli);
                hloop_t* loop_to_free = owned_loop;
                hloop_free(&loop_to_free);
                delete w;
                return 0;
            }
            if (cli != nullptr) {
                hloop_t* loop = cli->loop;
                if (loop != nullptr && hloop_status(loop) == HLOOP_STATUS_RUNNING) {
                    // Run the cleanup on the external loop thread so libhv
                    // callbacks/timers cannot observe a freed client.
                    hevent_t ev;
                    std::memset(&ev, 0, sizeof(ev));
                    ev.loop = loop;
                    ev.event_type = HEVENT_TYPE_CUSTOM;
                    ev.userdata = w;
                    ev.cb = mqtt_free_task_cb;
                    hloop_post_event(loop, &ev);
                    return 0;
                }
                detach_and_free_mqtt_client(cli);
            }
            delete w;
            return 0;
        }
        case 7003: {  // mqttRun(h)
            auto* w = reinterpret_cast<MqttWrapper*>(static_cast<intptr_t>(h));
            if (w == nullptr || w->client == nullptr) return -1;
            {
                std::lock_guard<std::mutex> lock(w->state_mutex);
                w->run_active = true;
                w->run_thread = std::this_thread::get_id();
            }
            mqtt_client_run(w->client);
            mqtt_client_t* cli = w->client;
            bool free_pending = false;
            {
                std::lock_guard<std::mutex> lock(w->state_mutex);
                w->run_active = false;
                w->run_thread = std::thread::id();
                free_pending = w->free_pending;
                w->state_cv.notify_all();
            }
            if (free_pending) {
                hloop_t* owned_loop = w->owned_loop;
                w->client = nullptr;
                detach_and_free_mqtt_client(cli);
                if (owned_loop != nullptr) {
                    hloop_t* loop_to_free = owned_loop;
                    hloop_free(&loop_to_free);
                }
                delete w;
            }
            return 0;
        }
        case 7004: {  // mqttStop(h)
            auto* w = reinterpret_cast<MqttWrapper*>(static_cast<intptr_t>(h));
            if (w == nullptr || w->client == nullptr) return -1;
            mqtt_client_stop(w->client);
            return 0;
        }
        case 7005: {  // mqttSetId(h, s1)
            auto* w = reinterpret_cast<MqttWrapper*>(static_cast<intptr_t>(h));
            if (w == nullptr || w->client == nullptr) return -1;
            mqtt_client_set_id(w->client, s1 != nullptr ? s1 : "");
            return 0;
        }
        case 7006: {  // mqttSetAuth(h, s1=user, s2=pass)
            auto* w = reinterpret_cast<MqttWrapper*>(static_cast<intptr_t>(h));
            if (w == nullptr || w->client == nullptr) return -1;
            mqtt_client_set_auth(w->client, s1, s2);
            return 0;
        }
        case 7007: {  // mqttSetWill(h, s1=topic, data=payload, a=qos, b=retain)
            auto* w = reinterpret_cast<MqttWrapper*>(static_cast<intptr_t>(h));
            if (w == nullptr || w->client == nullptr || s1 == nullptr) return -1;
            w->will_topic = s1;
            w->will_payload = (data != nullptr && len > 0)
                ? std::string(static_cast<const char*>(data), static_cast<size_t>(len)) : "";
            std::memset(&w->will, 0, sizeof(w->will));
            w->will.topic = w->will_topic.c_str();
            w->will.topic_len = static_cast<unsigned int>(w->will_topic.size());
            w->will.payload = w->will_payload.c_str();
            w->will.payload_len = static_cast<unsigned int>(w->will_payload.size());
            w->will.qos = static_cast<unsigned char>(a);
            w->will.retain = static_cast<unsigned char>(b);
            w->has_will = true;
            mqtt_client_set_will(w->client, &w->will);
            return 0;
        }
        case 7008: {  // mqttSetReconnect(h, a=min, b=max, c=policy, d=maxRetry)
            auto* w = reinterpret_cast<MqttWrapper*>(static_cast<intptr_t>(h));
            if (w == nullptr || w->client == nullptr) return -1;
            reconn_setting_t reconn;
            reconn_setting_init(&reconn);
            if (a > 0) reconn.min_delay = static_cast<uint32_t>(a);
            if (b > 0) reconn.max_delay = static_cast<uint32_t>(b);
            if (c >= 0) reconn.delay_policy = static_cast<uint32_t>(c);
            if (d >= 0) reconn.max_retry_cnt = static_cast<uint32_t>(d);
            return mqtt_client_set_reconnect(w->client, &reconn);
        }
        case 7009: {  // mqttSetConnectTimeout(h, a=ms)
            auto* w = reinterpret_cast<MqttWrapper*>(static_cast<intptr_t>(h));
            if (w == nullptr || w->client == nullptr) return -1;
            mqtt_client_set_connect_timeout(w->client, static_cast<int>(a));
            return 0;
        }
        case 7010: {  // mqttSetSslCtx(h, a=ctx)
            auto* w = reinterpret_cast<MqttWrapper*>(static_cast<intptr_t>(h));
            if (w == nullptr || w->client == nullptr) return -1;
            return mqtt_client_set_ssl_ctx(
                w->client, a != 0 ? reinterpret_cast<hssl_ctx_t>(static_cast<intptr_t>(a)) : nullptr);
        }
        case 7011: {  // mqttConnect(h, s1=host, a=port, b=ssl)
            auto* w = reinterpret_cast<MqttWrapper*>(static_cast<intptr_t>(h));
            if (w == nullptr || w->client == nullptr || s1 == nullptr) return -1;
            return mqtt_client_connect(w->client, s1,
                                       static_cast<int>(a > 0 ? a : DEFAULT_MQTT_PORT),
                                       static_cast<int>(b));
        }
        case 7012: {  // mqttDisconnect(h)
            auto* w = reinterpret_cast<MqttWrapper*>(static_cast<intptr_t>(h));
            if (w == nullptr || w->client == nullptr) return -1;
            return mqtt_client_disconnect(w->client);
        }
        case 7013: {  // mqttIsConnected(h)
            auto* w = reinterpret_cast<MqttWrapper*>(static_cast<intptr_t>(h));
            if (w == nullptr || w->client == nullptr) return 0;
            return mqtt_client_is_connected(w->client) ? 1 : 0;
        }
        case 7014: {  // mqttPublish(h, s1=topic, data=payload, a=qos, b=retain)
            auto* w = reinterpret_cast<MqttWrapper*>(static_cast<intptr_t>(h));
            if (w == nullptr || w->client == nullptr || s1 == nullptr) return -1;
            mqtt_message_t msg;
            std::memset(&msg, 0, sizeof(msg));
            msg.topic = s1;
            msg.topic_len = static_cast<unsigned int>(std::strlen(s1));
            msg.payload = data != nullptr ? static_cast<const char*>(data) : "";
            msg.payload_len = len > 0 ? static_cast<unsigned int>(len) : 0;
            msg.qos = static_cast<unsigned char>(a);
            msg.retain = static_cast<unsigned char>(b);
            return mqtt_client_publish(w->client, &msg);
        }
        case 7015: {  // mqttSubscribe(h, s1=topic, a=qos)
            auto* w = reinterpret_cast<MqttWrapper*>(static_cast<intptr_t>(h));
            if (w == nullptr || w->client == nullptr || s1 == nullptr) return -1;
            return mqtt_client_subscribe(w->client, s1, static_cast<int>(a));
        }
        case 7016: {  // mqttUnsubscribe(h, s1=topic)
            auto* w = reinterpret_cast<MqttWrapper*>(static_cast<intptr_t>(h));
            if (w == nullptr || w->client == nullptr || s1 == nullptr) return -1;
            return mqtt_client_unsubscribe(w->client, s1);
        }
        case 7017: {  // mqttLastError(h)
            auto* w = reinterpret_cast<MqttWrapper*>(static_cast<intptr_t>(h));
            if (w == nullptr || w->client == nullptr) return -1;
            return mqtt_client_get_last_error(w->client);
        }
        case 7018: {  // mqttSetKeepAlive(h, a=seconds)
            auto* w = reinterpret_cast<MqttWrapper*>(static_cast<intptr_t>(h));
            if (w == nullptr || w->client == nullptr) return -1;
            if (a > 0) w->client->keepalive = static_cast<unsigned short>(a);
            return 0;
        }
        case 7019: {  // mqttReconnect(h)
            auto* w = reinterpret_cast<MqttWrapper*>(static_cast<intptr_t>(h));
            if (w == nullptr || w->client == nullptr) return -1;
            return mqtt_client_reconnect(w->client);
        }
        case 7020: {  // mqttSetProtocolVersion(h, a=3|4)
            auto* w = reinterpret_cast<MqttWrapper*>(static_cast<intptr_t>(h));
            if (w == nullptr || w->client == nullptr) return -1;
            if (a != MQTT_PROTOCOL_V31 && a != MQTT_PROTOCOL_V311) return -1;
            w->client->protocol_version = static_cast<unsigned char>(a);
            return 0;
        }
        case 7021: {  // mqttSetCleanSession(h, a=enable)
            auto* w = reinterpret_cast<MqttWrapper*>(static_cast<intptr_t>(h));
            if (w == nullptr || w->client == nullptr) return -1;
            w->client->clean_session = a != 0 ? 1 : 0;
            return 0;
        }

        // ---- 8xxx: protocols (DNS / ICMP / FTP / SMTP) ----
        case 8002: {  // ping(s1=host, a=count)
            if (s1 == nullptr) return -1;
            return ping(s1, static_cast<int>(a > 0 ? a : 4));
        }
        case 8003: {  // ftpNew
            auto* f = static_cast<ftp_handle_t*>(std::calloc(1, sizeof(ftp_handle_t)));
            if (f != nullptr) f->sockfd = -1;
            return static_cast<int64_t>(reinterpret_cast<intptr_t>(f));
        }
        case 8004: {  // ftpFree
            auto* f = reinterpret_cast<ftp_handle_t*>(static_cast<intptr_t>(h));
            if (f == nullptr) return 0;
            if (f->sockfd >= 0) {
                closesocket(f->sockfd);
                f->sockfd = -1;
            }
            std::free(f);
            return 0;
        }
        case 8005: {  // ftpConnect(h, s1=host, a=port)
            auto* f = reinterpret_cast<ftp_handle_t*>(static_cast<intptr_t>(h));
            if (f == nullptr || s1 == nullptr) return -1;
            f->sockfd = -1;
            int ret = ftp_connect(f, s1, static_cast<int>(a > 0 ? a : FTP_COMMAND_PORT));
            if (ret != 0) f->sockfd = -1;
            return ret;
        }
        case 8006: {  // ftpLogin(h, s1=user, s2=pass)
            auto* f = reinterpret_cast<ftp_handle_t*>(static_cast<intptr_t>(h));
            if (f == nullptr) return -1;
            int ret = ftp_login(f, s1 != nullptr ? s1 : "", s2 != nullptr ? s2 : "");
            if (ret < 0) f->sockfd = -1;
            return ret;
        }
        case 8007: {  // ftpQuit(h)
            auto* f = reinterpret_cast<ftp_handle_t*>(static_cast<intptr_t>(h));
            if (f == nullptr) return -1;
            int ret = ftp_quit(f);
            f->sockfd = -1;
            return ret;
        }
        case 8008: {  // ftpExec(h, s1=cmd, s2=param)
            auto* f = reinterpret_cast<ftp_handle_t*>(static_cast<intptr_t>(h));
            if (f == nullptr || s1 == nullptr) return -1;
            int ret = ftp_exec(f, s1, s2);
            if (ret < 0) f->sockfd = -1;
            return ret;
        }
        case 8009: {  // ftpUpload(h, s1=local, s2=remote)
            auto* f = reinterpret_cast<ftp_handle_t*>(static_cast<intptr_t>(h));
            if (f == nullptr || s1 == nullptr || s2 == nullptr) return -1;
            int ret = ftp_upload(f, s1, s2);
            if (ret < 0) f->sockfd = -1;
            return ret;
        }
        case 8010: {  // ftpDownload(h, s1=remote, s2=local)
            auto* f = reinterpret_cast<ftp_handle_t*>(static_cast<intptr_t>(h));
            if (f == nullptr || s1 == nullptr || s2 == nullptr) return -1;
            int ret = ftp_download(f, s1, s2);
            if (ret < 0) f->sockfd = -1;
            return ret;
        }
        case 8015: {  // ftpDownloadWithCallback(h, s1=remote, a=eventId)
            auto* f = reinterpret_cast<ftp_handle_t*>(static_cast<intptr_t>(h));
            if (f == nullptr || s1 == nullptr) return -1;
            g_ftp_download_event_id = a;
            int ret = ftp_download_with_cb(f, s1, ftp_download_chunk_cb);
            g_ftp_download_event_id = 0;
            if (ret < 0) f->sockfd = -1;
            return ret;
        }
        case 8011: {  // sendmail(s1=server\x1fuser\x1fpass\x1ffrom\x1fto\x1fsubject\x1fbody)
            std::vector<std::string> fields = split_fields(s1 != nullptr ? s1 : "");
            while (fields.size() < 7) fields.emplace_back();
            mail_t mail;
            mail.from = const_cast<char*>(fields[3].c_str());
            mail.to = const_cast<char*>(fields[4].c_str());
            mail.subject = const_cast<char*>(fields[5].c_str());
            mail.body = const_cast<char*>(fields[6].c_str());
            return sendmail(fields[0].c_str(), fields[1].c_str(), fields[2].c_str(), &mail);
        }
        default:
            break;
    }
    return -1;
}

const char* hv_kmp_call_string(int op, int64_t h, int64_t a, int64_t b, int64_t c, int64_t d,
                               const char* s1, const char* s2, const void* data, int len) {
    ensure_logger_configured();
    g_call_string.clear();
    switch (op) {
        // ---- 1xxx ----
        case 1036: {  // platformName
#if defined(_WIN32)
            g_call_string = "windows";
#elif defined(__APPLE__)
            g_call_string = "apple";
#elif defined(__ANDROID__)
            g_call_string = "android";
#elif defined(__linux__)
            g_call_string = "linux";
#else
            g_call_string = "unknown";
#endif
            return g_call_string.c_str();
        }
        case 1031: {  // dateTimeAt(a=epochSeconds, s1=mode)
            datetime_t dt = datetime_localtime(static_cast<time_t>(a));
            char buf[DATETIME_FMT_BUFLEN] = {0};
            if (s1 != nullptr && std::strcmp(s1, "iso") == 0) datetime_fmt_iso(&dt, buf);
            else datetime_fmt(&dt, buf);
            g_call_string = buf;
            return g_call_string.c_str();
        }
        case 1008: {  // dateTimeNow(s1=mode: "iso" or standard)
            datetime_t dt = datetime_now();
            char buf[DATETIME_FMT_BUFLEN] = {0};
            if (s1 != nullptr && std::strcmp(s1, "iso") == 0) datetime_fmt_iso(&dt, buf);
            else datetime_fmt(&dt, buf);
            g_call_string = buf;
            return g_call_string.c_str();
        }
        case 1009: {  // durationFormat(a=seconds)
            char buf[64] = {0};
            duration_fmt(static_cast<int>(a), buf);
            g_call_string = buf;
            return g_call_string.c_str();
        }
        case 1010: {  // cronNextTimeout(packed fields in a)
            int8_t minute = static_cast<int8_t>(a & 0xff);
            int8_t hour = static_cast<int8_t>((a >> 8) & 0xff);
            int8_t day = static_cast<int8_t>((a >> 16) & 0xff);
            int8_t week = static_cast<int8_t>((a >> 24) & 0xff);
            int8_t month = static_cast<int8_t>((a >> 32) & 0xff);
            g_call_string = std::to_string(cron_next_timeout(minute, hour, day, week, month));
            return g_call_string.c_str();
        }
        case 1011: {  // compileDatetime
            datetime_t dt = hv_compile_datetime();
            char buf[DATETIME_FMT_BUFLEN] = {0};
            datetime_fmt(&dt, buf);
            g_call_string = buf;
            return g_call_string.c_str();
        }
        case 1013: {  // executable path (a=kind)
            char buf[4096] = {0};
            switch (static_cast<int>(a)) {
                case 0: get_executable_path(buf, sizeof(buf)); break;
                case 1: get_executable_dir(buf, sizeof(buf)); break;
                case 2: get_executable_file(buf, sizeof(buf)); break;
                case 3: get_run_dir(buf, sizeof(buf)); break;
                default: break;
            }
            g_call_string = buf;
            return g_call_string.c_str();
        }
        case 1014: {  // file stat (lstat-style so broken/dir symlinks report link)
            std::string type = "none";
            if (s1 != nullptr) {
#ifdef OS_WIN
                DWORD attrs = GetFileAttributes(s1);
                if (attrs != INVALID_FILE_ATTRIBUTES) {
                    if (attrs & FILE_ATTRIBUTE_REPARSE_POINT) type = "link";
                    else if (attrs & FILE_ATTRIBUTE_DIRECTORY) type = "dir";
                    else type = "file";
                }
#else
                struct stat st;
                std::memset(&st, 0, sizeof(st));
                if (lstat(s1, &st) == 0) {
                    if (S_ISLNK(st.st_mode)) type = "link";
                    else if (S_ISDIR(st.st_mode)) type = "dir";
                    else if (S_ISREG(st.st_mode)) type = "file";
                    else type = "other";
                }
#endif
            }
            unsigned long long size = type == "none" ? 0ULL
                : static_cast<unsigned long long>(hv_filesize(s1));
            g_call_string = type + "\x1f" + std::to_string(size);
            return g_call_string.c_str();
        }
        case 1021: {  // basename
            const char* base = s1 != nullptr ? hv_basename(s1) : "";
            g_call_string = base != nullptr ? base : "";
            return g_call_string.c_str();
        }
        case 1022: {  // suffixname
            const char* suffix = s1 != nullptr ? hv_suffixname(s1) : "";
            g_call_string = suffix != nullptr ? suffix : "";
            return g_call_string.c_str();
        }
        case 1023: {  // list dir: name\ttype\tsize\n
            if (s1 == nullptr) return "";
            std::list<hdir_t> dirs;
            if (listdir(s1, dirs) < 0) return "";
            for (const auto& item : dirs) {
                g_call_string += item.name;
                g_call_string += '\t';
                g_call_string += item.type;
                g_call_string += '\t';
                g_call_string += std::to_string(static_cast<unsigned long long>(item.size));
                g_call_string += '\n';
            }
            return g_call_string.c_str();
        }
        case 1024: {  // url encode(s1, s2=unescaped chars)
            g_call_string = s1 != nullptr ? HUrl::escape(s1, s2 != nullptr ? s2 : "") : "";
            return g_call_string.c_str();
        }
        case 1025: {  // url decode
            g_call_string = s1 != nullptr ? HUrl::unescape(s1) : "";
            return g_call_string.c_str();
        }
        case 1026: {  // url parse
            if (s1 == nullptr) return "";
            HUrl url;
            if (!url.parse(s1)) return "";
            g_call_string = join_fields({
                url.url, url.scheme, url.username, url.password, url.host,
                std::to_string(url.port), url.path, url.query, url.fragment,
            });
            return g_call_string.c_str();
        }
        case 1029: {  // log current file? not used
            g_call_string = "";
            return g_call_string.c_str();
        }
        case 2003: {  // loopInfo
            if (h == 0) return "";
            hloop_t* loop = reinterpret_cast<hloop_t*>(static_cast<intptr_t>(h));
            g_call_string = join_fields({
                std::to_string(static_cast<int>(hloop_status(loop))),
                std::to_string(hloop_pid(loop)),
                std::to_string(hloop_tid(loop)),
                std::to_string(static_cast<unsigned long long>(hloop_count(loop))),
                std::to_string(hloop_nios(loop)),
                std::to_string(hloop_ntimers(loop)),
                std::to_string(hloop_nidles(loop)),
                std::to_string(hloop_nactives(loop)),
            });
            return g_call_string.c_str();
        }
        case 2004: {  // loopTimes
            if (h == 0) return "";
            hloop_t* loop = reinterpret_cast<hloop_t*>(static_cast<intptr_t>(h));
            g_call_string = join_fields({
                std::to_string(static_cast<unsigned long long>(hloop_now_ms(loop))),
                std::to_string(static_cast<unsigned long long>(hloop_now_us(loop))),
                std::to_string(static_cast<unsigned long long>(hloop_now_hrtime(loop))),
            });
            return g_call_string.c_str();
        }
        case 2020: {  // fdAddr(h=io, a=0 peer/1 local)
            if (h == 0) return "";
            hio_t* io = reinterpret_cast<hio_t*>(static_cast<intptr_t>(h));
            char buf[SOCKADDR_STRLEN + 16];
            format_addr(a == 0 ? hio_peeraddr(io) : hio_localaddr(io), buf, sizeof(buf));
            g_call_string = buf;
            return g_call_string.c_str();
        }
        case 3022: {  // sslBackend
            g_call_string = hssl_backend();
            return g_call_string.c_str();
        }
        case 3023: {  // hioEngine
            g_call_string = hio_engine();
            return g_call_string.c_str();
        }
        case 4020: {  // httpRespMeta(h=response)
            const auto* resp = reinterpret_cast<const hv_kmp_http_response*>(static_cast<intptr_t>(h));
            if (resp == nullptr) return "";
            g_call_string = join_fields({
                std::to_string(resp->error),
                std::to_string(resp->status),
                resp->status_message,
            });
            return g_call_string.c_str();
        }
        case 4021: {  // httpRespHeaders
            const auto* resp = reinterpret_cast<const hv_kmp_http_response*>(static_cast<intptr_t>(h));
            g_call_string = resp != nullptr ? resp->headers : "";
            return g_call_string.c_str();
        }
        case 4022: {  // httpRespCookies
            const auto* resp = reinterpret_cast<const hv_kmp_http_response*>(static_cast<intptr_t>(h));
            g_call_string = resp != nullptr ? resp->cookies : "";
            return g_call_string.c_str();
        }
        case 4035: {  // httpClientGetHeader(h, s1=name)
            if (h == 0 || s1 == nullptr) return "";
            auto* cli = reinterpret_cast<http_client_t*>(static_cast<intptr_t>(h));
            const char* value = http_client_get_header(cli, s1);
            g_call_string = value != nullptr ? value : "";
            return g_call_string.c_str();
        }
        case 5021: {  // httpReqClientIp(h=ctx)
            auto* ctx = reinterpret_cast<hv_kmp_http_req_ctx*>(static_cast<intptr_t>(h));
            g_call_string = ctx != nullptr && ctx->req != nullptr ? ctx->req->client_addr.ip : "";
            return g_call_string.c_str();
        }
        case 5022: {  // httpReqParams(h=ctx): percent-encoded key=value lines
            auto* ctx = reinterpret_cast<hv_kmp_http_req_ctx*>(static_cast<intptr_t>(h));
            if (ctx == nullptr || ctx->req == nullptr) return "";
            for (const auto& kv : ctx->req->query_params) {
                g_call_string += HUrl::escape(kv.first);
                g_call_string += '=';
                g_call_string += HUrl::escape(kv.second);
                g_call_string += '\n';
            }
            return g_call_string.c_str();
        }
        case 5023: {  // httpReqCookie(h=ctx, s1=name)
            auto* ctx = reinterpret_cast<hv_kmp_http_req_ctx*>(static_cast<intptr_t>(h));
            if (ctx == nullptr || ctx->req == nullptr || s1 == nullptr) return "";
            g_call_string = request_cookie(ctx->req, s1);
            return g_call_string.c_str();
        }
        case 5024: {  // httpReqCookies(h=ctx): percent-encoded name=value lines
            auto* ctx = reinterpret_cast<hv_kmp_http_req_ctx*>(static_cast<intptr_t>(h));
            if (ctx == nullptr || ctx->req == nullptr) return "";
            std::string cookies = request_cookies(ctx->req);
            size_t start = 0;
            while (start < cookies.size()) {
                size_t nl = cookies.find('\n', start);
                std::string line = cookies.substr(start, nl == std::string::npos ? std::string::npos : nl - start);
                size_t eq = line.find('=');
                if (eq != std::string::npos) {
                    g_call_string += HUrl::escape(line.substr(0, eq));
                    g_call_string += '=';
                    g_call_string += HUrl::escape(line.substr(eq + 1));
                    g_call_string += '\n';
                }
                if (nl == std::string::npos) break;
                start = nl + 1;
            }
            return g_call_string.c_str();
        }
        case 5025: {  // httpReqForm(h=ctx, s1=name)
            auto* ctx = reinterpret_cast<hv_kmp_http_req_ctx*>(static_cast<intptr_t>(h));
            if (ctx == nullptr || ctx->req == nullptr || s1 == nullptr) return "";
            ctx->req->ParseBody();
            g_call_string = ctx->req->GetFormData(s1);
            return g_call_string.c_str();
        }
        case 5026: {  // httpReqUrlEncoded(h=ctx, s1=name)
            auto* ctx = reinterpret_cast<hv_kmp_http_req_ctx*>(static_cast<intptr_t>(h));
            if (ctx == nullptr || ctx->req == nullptr || s1 == nullptr) return "";
            ctx->req->ParseBody();
            g_call_string = ctx->req->GetUrlEncoded(s1);
            return g_call_string.c_str();
        }
        case 5027: {  // httpServerPaths(h=server)
            auto* srv = reinterpret_cast<hv_kmp_http_server*>(static_cast<intptr_t>(h));
            if (srv == nullptr) return "";
            hv::StringList paths = srv->service.Paths();
            for (const auto& p : paths) {
                g_call_string += p;
                g_call_string += '\n';
            }
            return g_call_string.c_str();
        }
        case 8001: {  // dnsLookup(s1=domain, s2=nameserver)
            if (s1 == nullptr || !valid_dns_name(s1)) return "";
            uint32_t addrs[16] = {0};
            const char* ns = (s2 != nullptr && s2[0] != '\0') ? s2 : nullptr;
            int count = nslookup(s1, addrs, 16, ns);
            if (count <= 0) return "";
            if (count > 16) count = 16;
            for (int i = 0; i < count; ++i) {
                const auto* b = reinterpret_cast<const unsigned char*>(&addrs[i]);
                g_call_string += std::to_string(b[0]);
                g_call_string += '.';
                g_call_string += std::to_string(b[1]);
                g_call_string += '.';
                g_call_string += std::to_string(b[2]);
                g_call_string += '.';
                g_call_string += std::to_string(b[3]);
                g_call_string += '\n';
            }
            return g_call_string.c_str();
        }
        case 8013: {  // dnsNameEncode(s1=domain) -> textual escaped? handled in bytes op
            return "";
        }
        default:
            break;
    }
    return "";
}

const void* hv_kmp_call_bytes(int op, int64_t h, int64_t a, int64_t b, int64_t c, int64_t d,
                              const char* s1, const char* s2, const void* data, int len,
                              int* out_len) {
    ensure_logger_configured();
    g_call_bytes.clear();
    if (out_len != nullptr) *out_len = 0;
    switch (op) {
        case 1015: {  // fileRead(path)
            if (s1 != nullptr && read_file_all(s1, g_call_bytes)) {
                if (out_len != nullptr) *out_len = static_cast<int>(g_call_bytes.size());
                return g_call_bytes.data();
            }
            return nullptr;
        }
        case 4023: {  // httpRespBody(h=response)
            const auto* resp = reinterpret_cast<const hv_kmp_http_response*>(static_cast<intptr_t>(h));
            if (resp == nullptr) return nullptr;
            g_call_bytes = resp->body;
            if (out_len != nullptr) *out_len = static_cast<int>(g_call_bytes.size());
            return g_call_bytes.data();
        }
        case 8013: {  // dnsNameEncode(s1=domain)
            if (s1 == nullptr || !valid_dns_name(s1)) return nullptr;
            std::string domain(s1);
            std::vector<char> buf(domain.size() + 2, 0);
            int n = dns_name_encode(domain.c_str(), buf.data());
            if (n <= 0 || n > static_cast<int>(buf.size())) return nullptr;
            g_call_bytes.assign(buf.data(), static_cast<size_t>(n));
            if (out_len != nullptr) *out_len = static_cast<int>(g_call_bytes.size());
            return g_call_bytes.data();
        }
        case 8014: {  // dnsNameDecode(data): bounded wire-format parser
            if (data == nullptr || len <= 0) return nullptr;
            const auto* bytes = static_cast<const unsigned char*>(data);
            std::string domain;
            size_t pos = 0;
            bool terminated = false;
            while (pos < static_cast<size_t>(len)) {
                unsigned char label_len = bytes[pos++];
                if (label_len == 0) {
                    terminated = true;
                    break;
                }
                if (label_len > 63 || pos + label_len > static_cast<size_t>(len)) return nullptr;
                if (!domain.empty()) {
                    if (domain.size() >= 253) return nullptr;
                    domain.push_back('.');
                }
                if (domain.size() + label_len > 253) return nullptr;
                domain.append(reinterpret_cast<const char*>(bytes + pos), label_len);
                pos += label_len;
            }
            if (!terminated) return nullptr;
            g_call_bytes = domain;
            if (out_len != nullptr) *out_len = static_cast<int>(g_call_bytes.size());
            return g_call_bytes.data();
        }
        default:
            break;
    }
    return nullptr;
}

}  // extern "C"
