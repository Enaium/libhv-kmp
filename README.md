# libhv-kmp

[![License](https://img.shields.io/github/license/Enaium/libhv-kmp)](LICENSE)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.4.21-7F52FF?logo=kotlin&logoColor=white)](https://kotlinlang.org)
[![Gradle](https://img.shields.io/badge/Gradle-9.9.4-02303A?logo=gradle&logoColor=white)](https://gradle.org)
[![Platforms](https://img.shields.io/badge/platform-JVM%20%7C%20Native%20%7C%20Android-6A4C93)]()

Kotlin Multiplatform bindings for [libhv](https://github.com/ithewei/libhv) 1.3.4.
One common API (`cn.enaium.hv`) for JVM, Kotlin/Native and Android, wrapping
upstream libhv unmodified (pinned `includes/libhv` git submodule, v1.3.4).

- **Self-contained** — libhv is built from the pinned `includes/libhv` submodule
  and shipped inside the artifacts. No system libhv, no library-path setup.
- **Native** — the static libhv archive (plus the Kotlin-facing shim, mbedTLS
  and nghttp2 submodules) is embedded in the published klibs, so a consumer
  binary has no dynamic libhv dependency.
- **JVM** — a per-OS/arch `libhv-kmp-jni-jvm-*` artifact carries `libhv_jni`;
  `NativeLoader` extracts and loads it from the classpath automatically.
- **Version scheme** — `<wrapper>-fixed.<libhv release>`, i.e.
  `1.0.0-fixed.1.3.4`.

## Supported platforms

| Platform | Targets |
|---|---|
| JVM | `jvm` (requires Java 21+; Linux x86_64/aarch64, macOS x86_64/arm64, Windows x86_64) |
| macOS | `macosArm64`, `macosX64` |
| Linux | `linuxX64`, `linuxArm64` |
| Windows | `mingwX64` |
| iOS | `iosArm64`, `iosX64`, `iosSimulatorArm64` |
| tvOS | `tvosArm64`, `tvosX64`, `tvosSimulatorArm64` |
| Android (native) | `androidNativeArm64`, `androidNativeArm32`, `androidNativeX64`, `androidNativeX86` |
| Android (JVM) | `android` (SDK 36 / minSdk 24; `libhv-kmp-android` + `libhv-kmp-android-jvm` AARs) |

Not supported: watchOS (upstream libhv does not target watchOS and this
binding ships no watchOS targets) and WebAssembly.

TLS/HTTPS is built with the mbedTLS 2.28.8 submodule (`includes/mbedtls`) on
every platform (`HvTls.backend == "mbedtls"`), so `https://`, `wss://`,
`mqtts://`/TLS MQTT and TLS TCP servers work uniformly. Client contexts verify
the peer by default (supply `caFile`/`caPath` for the trust anchor; pass
`verifyPeer = false` to opt out). Requests made without an explicit context use
libhv's implicit default context, which has no trust anchor; install a
verifying context via `HvTls.defaultClientContext` for verified defaults.
HTTP/2 is built with
the nghttp2 1.64.0 submodule (`includes/nghttp2`); cleartext h2c prior
knowledge works (`HvHttpCall.httpVersion = 2`
against an `HvHttpServer` with `httpVersion = 2`). ALPN and HTTP/2 over TLS are
not negotiated because libhv's mbedTLS adapter has no ALPN hook (upstream
limitation); HTTPS uses HTTP/1.1.

## Install

```kotlin
kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation("cn.enaium.hv:libhv-kmp:1.0.0-fixed.1.3.4")
        }
    }
}
```

The JVM variant resolves its `libhv-kmp-jni-jvm-{os}-{arch}` runtime dependency
transitively; the Android variant bundles the per-ABI `libhv_jni.so`; native
klibs carry the libhv archive and its linker flags, so the final binary needs no
extra link options. The JVM target is compiled for Java 21, so JVM consumers
need JDK/JRE 21 or newer. Keep your Kotlin version in sync with the published
klibs (built with Kotlin 2.4.21) — a different Kotlin/Native version fails at
the first libhv call with `IrLinkageError`.

## Quick start

### HTTP server + client

```kotlin
import cn.enaium.hv.*

fun main() {
    val server = HvHttpServer("127.0.0.1", 0)
    server.get("/ping") { HvHttpResponse.text("pong") }
    server.post("/echo") { req -> HvHttpResponse.bytes(req.body) }
    server.get("/user/:id") { req -> HvHttpResponse.json("""{"id":"${req.param("id")}"}""") }
    server.start()

    try {
        val base = "http://127.0.0.1:${server.port}"
        val ping = HvHttp.get("$base/ping")
        println("${ping.status} ${ping.bodyText}")          // 200 pong

        val echo = HvHttp.postText("$base/echo", "hello")
        println(echo.bodyText)                              // hello

        // Async request on libhv's shared async HTTP thread
        HvHttp.getAsync("$base/ping") { response ->
            println("async: ${response.status} ${response.bodyText}")
        }
    } finally {
        server.close()
    }
}
```

### Event loop, timers and TCP

```kotlin
import cn.enaium.hv.*

fun main() {
    HvLoop().use { loop ->
        // Echo server + client on one loop
        val server = loop.tcpServer("127.0.0.1", 0) { conn ->
            conn.onRead = { data -> conn.write(data) }
        }
        val client = loop.tcpClient(
            host = "127.0.0.1",
            port = server.port,
            onConnect = { conn ->
                conn.onRead = { data ->
                    println("echo: ${data.decodeToString()}")
                    loop.stop()
                }
                conn.write("hello")
            },
        )
        loop.setTimeout(3000) { loop.stop() } // watchdog
        loop.run()                            // or loop.start() for a background thread
        client.close()
        server.close()
    }
}
```

### UDP

```kotlin
HvLoop().use { loop ->
    val server = loop.udpServer("127.0.0.1", 0) { socket, data, _ -> socket.send(data) }
    val client = loop.udpClient("127.0.0.1", server.port) { _, data, peer ->
        println("$peer: ${data.decodeToString()}")
        loop.stop()
    }
    loop.post { client.send("ping".encodeToByteArray()) }
    loop.run()
}
```

### Utilities

```kotlin
Hv.version()                              // "1.3.4"
Hv.base64Encode("hello".encodeToByteArray())
Hv.base64Decode("aGVsbG8=")
Hv.md5("hello".encodeToByteArray())       // lowercase hex
Hv.sha1("hello".encodeToByteArray())
Hv.parseSize("1M5B")                      // 1048581
Hv.parseTime("1h30m")                     // 5400
Hv.sleep(10); Hv.hrtimeUs(); Hv.tickMs()
// Logging is silent by default (no log files are created).
Hv.setLogLevel(HvLogLevel.INFO)           // enable logs on stdout
Hv.setLogFile("logs/libhv")               // ...or switch to rotating files
```

## API overview

| Type | Purpose |
|---|---|
| `Hv` | version/error strings, logging (custom handler, format, rotation, fsync, network logger), base64, MD5/SHA-1, time/date/cron, URL parse/encode, random, size/time parsing, system info, ICMP ping |
| `HvFile` | filesystem/path helpers (`stat`, read/write, mkdir/rmdir, rename, list, basename/suffixname, executable paths) |
| `HvTls` / `HvTlsContext` | TLS contexts (`createContext`, `defaultClientContext`, `backend`) |
| `HvLoop` | event loop (`run`/`start`/`stop`, `processEvents`, flags, pause/resume/wakeup, stats, `nowSeconds`/`nowMs`/`nowUs`, `post`, `postCustom`), one-shot/interval/cron timers, idle callbacks, signals, raw fd/pipe watchers, log server, TCP/UDP/Unix factories |
| `HvTimer` | timer handle (`cancel`, `reset`, `setPriority`) |
| `HvTcpServer` / `HvTcpClient` / `HvTcpConnection` | TCP accept/connect, reconnect policy, TLS/SNI, Unix sockets, read framing/unpack, timeouts, heartbeat, write callbacks/backpressure, close error, upstream proxy, socket options |
| `HvUdpSocket` / `HvKcpConfig` | UDP server/client, KCP, RUDP close, broadcast, upstream proxy, Unix datagram sockets |
| `HvHttp` | convenience HTTP client (`get`/`post`/... with `HvHttpOptions`, async, `download`, `uploadFile`) |
| `HvHttpCall` / `HvHttpClient` | full request options (timeouts, redirect, retry, proxy, auth, range, TLS, HTTP/2), header add/remove, cookies, streaming, reusable client with header/proxy config and `closeConnection()` |
| `HvHttpResponse` | status/headers/body/cookies, `text`/`json`/`bytes`/`file`/`redirect` factories |
| `HvHttpServer` / `HvHttpRequest` | sync + async routes, base URL, response writers (streaming/SSE/chunked), middleware/CORS (including redirect), static files, forward/reverse proxy + timeouts, file-cache tuning, multipart/form/cookie/client-IP parsing, TLS, WebSocket, worker/TLS config |
| `HvWebSocketClient` / `HvWebSocketConnection` | WebSocket client/server frames, ping, reconnect, per-client TLS context (`sslContext`) and connect timeout |
| `HvMqttClient` | MQTT 3.1/3.1.1 client (protocol version, clean session, connect/auth/will/reconnect/TLS/publish/subscribe) |
| `HvDns` / `HvFtpClient` / `HvSmtp` | DNS lookup/name codec, blocking + callback FTP client, SMTP sender |
| `HvException` | error thrown by wrapper operations (`code` + message) |

Threading rules: callbacks run on the loop (or libhv HTTP worker) thread; all
mutating operations on connections, sockets and timers marshal onto the loop
thread and may be called from any thread. `HvLoop` implements `AutoCloseable`:
closing it stops and joins the background thread, unregisters its callbacks and
frees the native loop. `HvHttpServer.close()` stops the workers and frees the
server.

## Samples

`:samples` ports upstream libhv `examples/` to the common API. Every example
lives in its own file under
`samples/src/commonMain/kotlin/cn/enaium/hv/samples/`:

| File | Upstream example |
|---|---|
| `HTimerTest.kt` | `examples/htimer_test.c` |
| `HLoopTest.kt` | `examples/hloop_test.c` |
| `TcpEchoServer.kt` | `examples/tcp_echo_server.c` |
| `TcpClientTest.kt` | `examples/tcp_client_test.c` |
| `TcpChatServer.kt` | `examples/tcp_chat_server.c` |
| `TcpProxyServer.kt` | `examples/tcp_proxy_server.c` |
| `UdpEchoServer.kt` | `examples/udp_echo_server.c` |
| `UdpEchoClient.kt` | `nc -u` client companion for `udp_echo_server.c` |
| `UdpProxyServer.kt` | `examples/udp_proxy_server.c` |
| `HttpServerTest.kt` | `examples/http_server_test.cpp` |
| `HttpClientTest.kt` | `examples/http_client_test.cpp` |
| `WebSocketServerTest.kt` | `examples/websocket_server_test.cpp` |
| `WebSocketClientTest.kt` | `examples/websocket_client_test.cpp` |
| `MqttClientTest.kt` | `examples/mqtt/mqtt_client_test.cpp` |
| `Utils.kt` | libhv `hbase` utility helpers |

`Samples.kt` only orchestrates the self-contained `all` demo and `SamplesCli.kt`
is the CLI dispatcher. Commands:

```bash
./gradlew :samples:jvmRun --args="all"
./gradlew :samples:jvmRun --args="utils"
./gradlew :samples:jvmRun --args="timer 4000"                    # htimer_test.c [quitMs]
./gradlew :samples:jvmRun --args="loop 2000"                     # hloop_test.c [quitMs]
./gradlew :samples:jvmRun --args="tcp-server 1234"               # tcp_echo_server.c
./gradlew :samples:jvmRun --args="tcp-client 127.0.0.1 1234"     # tcp_client_test.c (sends hello\r\n)
./gradlew :samples:jvmRun --args="tcp-chat-server 1234"          # tcp_chat_server.c
./gradlew :samples:jvmRun --args="tcp-proxy-server 1080 127.0.0.1:8080"  # tcp_proxy_server.c
./gradlew :samples:jvmRun --args="udp-server 1234"               # udp_echo_server.c
./gradlew :samples:jvmRun --args="udp-client 127.0.0.1 1234 hello"
./gradlew :samples:jvmRun --args="udp-proxy-server 2222 127.0.0.1:1234"  # udp_proxy_server.c
./gradlew :samples:jvmRun --args="http-server 8080"              # http_server_test.cpp
./gradlew :samples:jvmRun --args="http-client http://127.0.0.1:8080 1"
./gradlew :samples:jvmRun --args="ws-server 9999"                # websocket_server_test.cpp
./gradlew :samples:jvmRun --args="ws-client ws://127.0.0.1:9999/" # websocket_client_test.cpp
./gradlew :samples:jvmRun --args="mqtt-client 127.0.0.1 1883 test/topic hello"  # mqtt_client_test.cpp

# Native executable (macosArm64; same for macosX64/linuxX64/linuxArm64/mingwX64)
./gradlew :samples:linkDebugExecutableMacosArm64
./samples/build/bin/macosArm64/debugExecutable/samples.kexe all

# Android JVM sample APK
./gradlew :samples:android-jvm-app:assembleDebug
```

`all` runs self-contained loopback demos (utils, timers, loop events, TCP echo,
UDP echo, HTTP server + the full sync/async/requests/axios client suite). The
`*-server`/`*-client` commands mirror the libhv examples and can be paired
across processes or with `curl`/`nc`.

## Benchmarks

A TCP ping-pong echo benchmark modeled on libhv's `echo-servers` lives in
`benchmarks/`. It builds the release Kotlin/Native echo server and drives it
with the upstream `pingpong_client` (1000 connections, 4 threads, 10 seconds,
1024-byte writes by default), alongside a same-host raw `libhv_echo` baseline:

```bash
./benchmarks/run.sh
```

See [`benchmarks/README.md`](benchmarks/README.md) for details and the upstream
README reference numbers.

## Includes

| Component | Version | License | Location |
|---|---|---|---|
| [libhv](https://github.com/ithewei/libhv) (git submodule) | 1.3.4 | BSD-3-Clause | `includes/libhv/` |
| [mbedTLS](https://github.com/Mbed-TLS/mbedtls) (git submodule) | 2.28.8 | Apache-2.0 | `includes/mbedtls/` |
| [nghttp2](https://github.com/nghttp2/nghttp2) (git submodule) | 1.64.0 | MIT | `includes/nghttp2/` |

## License

MIT — see [LICENSE](LICENSE). libhv itself is BSD-3-Clause (see
`includes/libhv/LICENSE`); mbedTLS and nghttp2 retain their own licenses in
their submodules under `includes/`.
