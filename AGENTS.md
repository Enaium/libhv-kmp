# AGENTS.md — project & build guide

Repository facts, build system, publishing and CI for maintainers and coding
agents. User-facing documentation lives in [README.md](README.md).

## Layout

```
libhv-kmp/                  the library
  src/commonMain            public API (cn.enaium.hv): Hv, HvFile, HvTls, HvLoop,
                            HvTcp, HvUdp, HvHttp/HvHttpClient, HvWebSocket,
                            HvMqtt, HvProtocols, HvRaw/HvOp
  src/jvmMain               JNI actuals (Jni + NativeLoader + HvPlatform.jvm.kt +
                            HvRaw.jvm.kt)
  src/nativeMain            cinterop actuals (HvPlatform.native.kt + HvRaw.native.kt)
  src/nativeInterop         cinterop definition (hv.def)
  native/                   hv_kmp_shim.h/.cpp (flat C facade over libhv),
                            hv_kmp_ext.inc.cpp (extended ops included into the shim),
                            CMakeLists.txt (builds libhv + mbedTLS + nghttp2 + shim
                            -> libhv.a), nghttp2/CMakeLists.txt (minimal static
                            library wrapper over the nghttp2 submodule),
                            merge_archives.cmake (MRI archive merge),
                            win32/afunix.h (for old MinGW sysroots)
jni/                        JNI bridge (C++), CMakeLists.txt, per-OS Gradle modules
  jni/jvm/<classifier>      libhv-kmp-jni-jvm-* artifacts (libhv_jni resource)
  android-jvm               libhv-kmp-android-jvm AAR (per-ABI libhv_jni.so)
samples/                    KMP samples ported from libhv/examples (CLI + Android app);
                            one Kotlin file per upstream example under
                            src/commonMain/kotlin/cn/enaium/hv/samples/
                            (HTimerTest, HLoopTest, TcpEchoServer, TcpClientTest,
                            TcpChatServer, TcpProxyServer, UdpEchoServer,
                            UdpEchoClient, UdpProxyServer, HttpServerTest,
                            HttpClientTest, WebSocketServerTest,
                            WebSocketClientTest, MqttClientTest, Utils;
                            Samples.kt only runs `all`, SamplesCli.kt dispatches)
  android-jvm-app           Android sample app running the common samples on ART
includes/libhv/             libhv git submodule (pinned v1.3.4, unmodified)
includes/mbedtls/           mbedTLS git submodule (pinned v2.28.8, unmodified, Apache-2.0)
includes/nghttp2/           nghttp2 git submodule (pinned v1.64.0, unmodified, MIT)
```

One implementation serves every platform: `native/hv_kmp_shim.cpp` is a flat C
API over libhv's C event loop/socket/utility functions, its C++ HTTP
client/server, WebSocket, MQTT and protocol helpers. Its core API is typed;
the extended API is table-driven through `hv_kmp_call_long/string/bytes` with
operation numbers in commonMain `HvOp` (matching `switch (op)` cases in
`hv_kmp_ext.inc.cpp`). Both JNI and cinterop bind those three functions once
(`HvRaw` expect/actual), so adding an op only touches the shim, the
`hv_kmp_ext.inc.cpp` switch and commonMain. It is compiled into:

- **Native** — merged into `libhv.a` (with the shim object, mbedTLS and
  nghttp2) and embedded into the cinterop klib;
  `src/nativeInterop/cinterop/hv.def` binds only the self-contained
  `hv_kmp_shim.h` (no libhv headers, no generated `hconfig.h`).
- **JVM/Android** — linked with `jni/hv_jni_bridge.cpp` into `libhv_jni`
  (desktop per-OS/arch resources; Android per-ABI jniLibs). JNI forwards 1:1 to
  the shim and routes libhv callbacks to the static `cn.enaium.hv.Jni.onEvent`
  method.
- **Common** — `HvPlatform` (expect/actual) is the only platform boundary; all
  callback dispatch (`HvEvents`), lifecycle, and public API live in
  `commonMain`.

Callback model: every handler is registered in `HvEvents` under a numeric id;
the C shim delivers `(kind, id, data, len, code, error)` to one process-wide
callback. `id` identifies the Kotlin handler, `code` carries a handle/pointer
(connection handle, HTTP request context, HTTP response handle), `data/len`
carry borrowed bytes valid only during the callback.

## Versioning

`<this library>-fixed.<pinned libhv release>`, i.e. `1.0.0-fixed.1.3.4`, in
`build.gradle.kts` (`allprojects.version`). The `includes/libhv` submodule
pointer is the exact upstream v1.3.4 commit; `includes/mbedtls` is pinned to
v2.28.8 and `includes/nghttp2` to v1.64.0. The wrapper version changes
independently.

## Toolchains

| Target | Built on | Requirement |
|---|---|---|
| macOS/iOS/tvOS | macOS | Xcode command line tools |
| linuxX64 / linuxArm64 | Linux (arm64 is cross-compiled from x86_64) | Kotlin/Native's LLVM clang + GCC 8.3 Linux sysroot (provisioned on demand; see below) |
| mingwX64 | macOS or Linux | Kotlin/Native's LLVM clang + MinGW sysroot (provisioned on demand; see below) |
| androidNative* | any host with an Android NDK | `$ANDROID_HOME/ndk/<ver>` (or `ANDROID_SDK_ROOT` / `local.properties` `sdk.dir`) |
| JVM/JNI (desktop) | current host | CMake, C/C++ compiler, JDK 21 |
| JNI linux-aarch64 | Linux x86_64 with `aarch64-linux-gnu-gcc/g++` (or arm64 host) | |
| Android JNI AAR | any host with an Android NDK | CMake, Ninja, NDK toolchain |
| Android JVM | any host | Android SDK (compileSdk 36) + NDK for the AAR |

`canBuildNativeTarget()` in `libhv-kmp/build.gradle.kts` gates per-host native
archive builds; targets that cannot be built on the current host still compile
cinterop bindings (klibs without the embedded archive) so the metadata
publication stays buildable. Real archives for linux/mingw are produced by the
Linux CI runners, Apple ones by the macOS runner, Android ones by any host with
an NDK.

### Linux and mingwX64 toolchains

Kotlin/Native links Linux and mingwX64 binaries against the GCC 8.3/9.2
sysroots and the LLVM clang shipped in `~/.konan/dependencies` (its
`linkerKonanFlags` append a static `libstdc++` after user libraries). libhv's
C++ objects must be compiled with those same headers/libs: a system compiler
(Ubuntu GCC 13, Homebrew/apt MinGW GCC 13+, UCRT) emits symbols K/N's bundled
libstdc++ lacks (`std::__throw_bad_array_new_length`, `std::__get_once_call`,
`__p__environ`, ...). The build therefore invokes K/N's clang with:

- Linux: `--target=<triple> --sysroot=<gcc-toolchain>/<triple>/sysroot` plus
  `-isystem` for the toolchain's GCC 8.3 C++ headers
  (`<triple>/include/c++/8.3.0`, its `<triple>` subdir, `<triple>/include`).
  The GCC internal include dir is intentionally omitted so clang uses its own
  `stdatomic.h`/`stddef.h` (GCC 8.3's `stdatomic.h` is incompatible with
  clang's atomic builtins). `CMAKE_TRY_COMPILE_TARGET_TYPE=STATIC_LIBRARY`
  skips CMake's link-based compiler checks; `CMAKE_AR` is K/N's `llvm-ar`.
- MinGW: `--target=x86_64-pc-windows-gnu --sysroot=<msys2-mingw-w64-x86_64-2>
  -fuse-ld=lld -femulated-tls` (`-femulated-tls` is required so TLS symbols
  match K/N's GCC 9.2 libstdc++); the clang bin dir is put on `PATH` for
  `ld.lld`. `libhv-kmp/native/win32/afunix.h` supplies `sockaddr_un`/`AF_UNIX`
  for the old sysroot so `ENABLE_UDS` compiles; `hv.def` links `-ladvapi32`
  for mbedTLS's `CryptAcquireContext`.

The mbedTLS and nghttp2 submodules are compiled by the same CMake toolchain
invocation as libhv on every target (static libraries merged into `libhv.a` on
native; linked into `libhv_jni` on JVM/Android). mbedTLS 2.28.8 is added
directly from `includes/mbedtls`; `CMAKE_POLICY_VERSION_MINIMUM=3.5` is set in
the wrapper CMake because the unmodified upstream CMakeLists declares a
pre-3.5 minimum that CMake 4.x rejects. nghttp2 is built through
`libhv-kmp/native/nghttp2/CMakeLists.txt`, which compiles only
`includes/nghttp2/lib/*.c` instead of the upstream apps/tests. `WITH_MBEDTLS`,
`WITH_NGHTTP2`, `WITH_MQTT`, `WITH_KCP`, `WITH_PROTOCOL` and `ENABLE_UDS` are
all ON; OpenSSL/GnuTLS/curl stay off. On Apple the merge uses `/usr/bin/libtool`;
on Linux/MinGW/Android it uses `ar -M` via `merge_archives.cmake`.

If a required sysroot or clang is missing, the per-target provisioning task
(`provisionKonanMingwDependencies`, `provisionKonanLinuxX64Dependencies`,
`provisionKonanLinuxArm64Dependencies`) runs the pinned `konanc` on a tiny
probe program for that target (`mingw_x64`, `linux_x64`, `linux_arm64`) so
Kotlin/Native downloads its own target dependencies into
`~/.konan/dependencies`. The matching configure task depends on it.

`hv.def`'s `linkerOpts.linux` deliberately has no `-lstdc++`: K/N already
appends its static libstdc++ after user libraries (verified in
`GccBasedLinker.finalLinkCommands`: static libs -> linker args ->
linkerKonanFlags). Adding another C++ runtime caused duplicate symbols on
MinGW and would pull in a dynamic libstdc++ on Linux.

### Android native C++ runtime

Kotlin/Native links its Android binaries with an API 21 NDK driver and its own
bundled libc++ **before** user archives, and without compiler-rt builtins.
The embedded `libhv.a` is therefore built with `ANDROID_PLATFORM=android-21`
(avoiding API-24-only libc symbols like `stderr`/`__write_chk`) and merged via
`ar -M` with the NDK's `libc++_static.a`, `libc++abi.a`, `libunwind.a` and
`libclang_rt.builtins-<arch>-android.a`. `hv.def` passes
`-Wl,--allow-multiple-definition` so the overlapping symbols with K/N's bundled
libc++ are tolerated. Without the builtins the link fails with
`__aarch64_ldadd8_acq_rel`; without the libc++ merge with `std::__ndk1::...`
undefined.

### tvOS patch

tvOS/watchOS SDKs mark `fork()` unavailable; libhv's `base/hproc.h` uses it in
an inline helper included by `base/hmain.c`, which breaks tvOS builds. The
wrapper CMake copies the submodule into the build dir and patches the copy to
stub `hproc_spawn` on tvOS/watchOS (network/event APIs are unaffected). The
submodule itself stays unmodified. The same private copy also absorbs libhv's
`configure_file(hconfig.h)` / `include/hv` writes, strips the Win32 `.rc`
block from the copied CMakeLists (the static archive never uses it, and
cross-compiling on hosts without `windres` must not enable the RC language),
and removes libhv's `install(... EXPORT libhvConfig ...)` rules because the
mbedTLS/nghttp2 submodule targets are not part of that install export set.

## Build & test

```bash
git submodule update --init --recursive
./gradlew :libhv-kmp:compileKotlinJvm :libhv-kmp:compileKotlinMacosArm64
./gradlew :jni-jvm-darwin-aarch64:processResources   # builds libhv_jni.dylib
./gradlew :libhv-kmp:jvmTest                          # JVM (JNI) tests
./gradlew :libhv-kmp:macosArm64Test                   # native tests (macOS)
./gradlew :libhv-kmp:linuxX64Test                     # native tests (Linux)
./gradlew :libhv-kmp:linkDebugTestMingwX64            # cross-link Windows test binary
./gradlew :libhv-kmp:provisionKonanMingwDependencies  # fetch K/N toolchains on demand (run automatically)
./gradlew :libhv-kmp:linkDebugTestAndroidNativeArm64  # link Android native test binary

# Android AAR + JVM sample APK
./gradlew :android-jvm:assembleDebug
./gradlew :samples:android-jvm-app:assembleDebug

# Samples
./gradlew :samples:jvmRun --args="all"
./gradlew :samples:linkDebugExecutableMacosArm64
./samples/build/bin/macosArm64/debugExecutable/samples.kexe all
```

Common tests live in `libhv-kmp/src/commonTest` and run on both JVM and every
native test target: utilities/logging/files/URL, loop custom events/reset/pipe/
idle, TCP echo/unpack/heartbeat/reconnect/Unix/TLS, UDP echo + KCP, sync + async
+ streaming HTTP, reusable `HvHttpClient`, HTTPS-less advanced HTTP server
(async writer, middleware, static files, multipart/form, cookies, file
responses), h2c HTTP/2 prior knowledge, WebSocket server+client, DNS name
codec. Native tests link the embedded `libhv.a` (libhv + shim + mbedTLS +
nghttp2) and exercise cinterop; JVM tests exercise the JNI bridge. The TLS
test embeds a self-signed test cert/key and runs locally against mbedTLS.

## Publishing

Maven Central artifacts: metadata + JVM + Apple klibs + linuxX64/linuxArm64/
mingwX64 klibs + four androidNative klibs + the Android AARs
(`libhv-kmp-android` from `:libhv-kmp`'s android target and
`libhv-kmp-android-jvm` from `:android-jvm`) + the five per-OS JNI artifacts
(`libhv-kmp-jni-jvm-{linux-x86_64,linux-aarch64,darwin-x86_64,darwin-aarch64,windows-x86_64}`).

Local publishing (signing params optional for mavenLocal but used in CI):

```bash
./gradlew :libhv-kmp:publishToMavenLocal \
  :jni-jvm-darwin-aarch64:publishToMavenLocal :jni-jvm-darwin-x86_64:publishToMavenLocal
```

Credentials:

- Maven Central: `mavenCentralUsername` / `mavenCentralPassword` (Gradle
  properties or `ORG_GRADLE_PROJECT_*` env), signing key via `signing.keyId`,
  `signing.secretKeyRingFile`, `signing.password`.

## CI

- `.github/workflows/test.yml` (manual) — local publish test (signs with the
  PGP secrets when present, otherwise publishes unsigned): macOS:
  metadata/jvm/Apple klibs + darwin JNI artifacts, jvmTest, macosArm64Test,
  samples (JVM + macosArm64); Linux: linuxX64/linuxArm64/mingwX64 klibs +
  linux JNI artifacts, jvmTest, linuxX64Test, samples (JVM + linuxX64);
  Android: NDK, four androidNative klibs, android + android-jvm AARs, sample
  APK, androidNative sample links; Windows: MinGW JNI DLL + jvmTest.
- `.github/workflows/publish.yml` (manual) — Maven Central, one runner per
  immutable publication set: macOS (metadata + jvm + Apple klibs + darwin JNI),
  Linux (linuxX64/linuxArm64/mingwX64 klibs + linux JNI), Android
  (androidNative klibs + Android AARs), Windows (windows-x86_64 JNI). The
  `components` input selects `all` (default), `windows-metadata`, `windows` or
  `metadata` for recovery without republishing existing coordinates.

Secrets: `MAVEN_CENTRAL_USERNAME`, `MAVEN_CENTRAL_PASSWORD`, `SIGNING_KEY`
(base64 keyring), `SIGNING_KEY_ID`, `SIGNING_PASSWORD`.

## Invariants & gotchas

- The `includes/libhv`, `includes/mbedtls` and `includes/nghttp2` submodules are
  never modified. libhv builds work on a private copy in the CMake build
  directory; mbedtls/nghttp2 build out-of-source from their submodule trees.
  Fresh checkouts need `git submodule update --init --recursive`.
- `hv_kmp_shim.h` must stay self-contained (only `<stdint.h>`/`<stddef.h>`):
  cinterop compiles it without libhv's generated `hconfig.h`, so klibs build
  on hosts that cannot build the native archive. Handles are `void*` (not
  opaque struct pointers) so cinterop maps them to `COpaquePointer`.
- Event kind constants in `HvEvents.kt` must match `hv_kmp_shim.h`:
  TASK=1, TIMER=2, TCP_ACCEPT=3, TCP_CONNECT=4, TCP_READ=5, TCP_CLOSE=6,
  UDP_MESSAGE=7, HTTP_RESPONSE=8, HTTP_REQUEST=9, LOG=10, TCP_WRITE=11,
  IO_READ=12, IO_CLOSE=13, IO_WRITE=14, IDLE=15, SIGNAL=16,
  HTTP_WRITER_CLOSE=17, WS_OPEN=18, WS_MESSAGE=19, WS_CLOSE=20,
  WS_CLIENT_OPEN=21, WS_CLIENT_MESSAGE=22, WS_CLIENT_CLOSE=23, MQTT=24,
  HTTP_STREAM=25, HTTP_STREAM_DONE=26, FTP_CHUNK=27.
- Extended ops: `hv_kmp_call_long/string/bytes` in `hv_kmp_shim.cpp` dispatch
  `HvOp` numbers. `hv_kmp_call_string`/`bytes` return thread-local buffers;
  callers must copy before the next op on the same thread (JNI and cinterop
  wrappers copy immediately). Pointers/handles travel as `int64_t`.
- JNI build tasks must list `hv_kmp_ext.inc.cpp` in `inputs.files`; otherwise
  Gradle reuses a stale `libhv_jni` after shim edits. Native CMake tracks it
  through the compiler dependency file.
- HTTP response handles from sync `HTTP_SEND`/`HTTP_CLIENT_SEND` are heap
  allocated: read then `HTTP_RESP_FREE`. Async `HTTP_RESPONSE` and streaming
  `HTTP_STREAM_DONE` carry borrowed stack handles: read inside the callback,
  never free them. HTTP streaming chunks arrive via `HTTP_STREAM`
  (`error = http_parser_state`); the shim accumulates the body for the final
  response.
- `HvHttpServer` async routes use `HttpResponseWriter` handles registered in
  `g_http_writers`; `writer->onclose` removes the entry and emits
  `HTTP_WRITER_CLOSE` (id = route id, code = writer id); do not mutate
  `writer->onclose` after registration. `HTTP_RESPOND_FILE` uses
  `HttpResponse::File` (which reads the file into memory in libhv 1.3.4) and
  accepts custom response headers via `data`. Sync `HTTP_RESPOND` remains for
  in-memory responses.
- WebSocket server channels live in `g_ws_server_channels` keyed by a numeric
  id; server events all use the server's ws event id and put the channel id in
  `code`. WebSocket client wrappers own a libhv `EventLoopThread`; `WS_CLIENT_FREE`
  from a client callback defers deletion on a helper thread until the loop
  stops instead of self-joining. `WS_CLIENT_SET_SSL` copies `HvTlsContext`
  path options into wrapper-owned strings and calls `withTLS()` so `wss://`
  uses the same CA/verify policy as other APIs.
- MQTT publish events serialize `u32 BE topic_len + topic + payload` in the
  event data; `error` is the raw `mqtt_type_e` (1 CONNECT, 2 CONNACK,
  3 PUBLISH, 14 DISCONNECT, ...). `HvMqttClient.run()` blocks on the client
  loop when no external `HvLoop` was passed. An internally owned loop is
  stopped/joined and freed by `MQTT_FREE`; external-loop clients post cleanup
  onto the running loop (the callback map stores only the event id).
- TLS is mbedTLS on every target (`HvTls.backend` = `mbedtls`); HTTP/2 uses
  nghttp2 for cleartext h2c prior knowledge (`HvHttpCall.httpVersion = 2` +
  `HvHttpServer.httpVersion = 2`). TLS ALPN is not negotiated by libhv's
  mbedTLS adapter, so HTTPS stays HTTP/1.1 (upstream limitation). The private
  libhv build copy is patched by `patch_libhv.cmake` so `ssl/mbedtls.c` honors
  `ca_file`/`ca_path` in `hssl_ctx_new()` (upstream ignores them), covering
  HTTP, raw IO, MQTT and `WebSocketClient::withTLS`; client contexts verify by
  default when `verifyPeer` is null.
- `hv_kmp_timer_del` must only be called from the loop thread (Kotlin
  `HvTimer.cancel()` posts it) and is a no-op if the one-shot timer already
  fired (the shim removes the timer-map entry in the callback, so `htimer_del`
  never touches freed memory). Timer/idle/signal registration holds the
  registry lock across libhv creation so a fast timer cannot fire before its
  entry exists; Kotlin `HvTimer`/`HvIdle` mark fired one-shots so stale
  `cancel()` cannot delete a recycled pointer.
- `hv_kmp_loop_start` waits until `hloop_status == RUNNING` before returning so
  an immediate `close()`/`stop()` cannot race with `hloop_run` setting status.
  Loop runner state is tracked separately from libhv's status (`running`,
  runner thread id, condition variable, `free_pending`): freeing from the loop
  thread defers destruction until `hloop_run` returns, freeing from another
  thread waits for actual exit, and background self-join is avoided.
- Asynchronous HTTP requests with a custom TLS context are executed on a worker
  thread with the blocking `http_client_t` (libhv's `AsyncHttpClient` ignores
  `http_client_t::ssl_ctx`). `HTTP_CLIENT_SEND` bypasses the reusable client
  for a request-scoped TLS context. Per-IO unpack/KCP settings are owned per
  loop until loop destruction because libhv keeps raw pointers to them (and
  accepted sockets inherit a listener's unpack pointer).
- Kotlin `HvHttpCall`/response headers are validated as RFC tokens / no CR/LF
  before native encoding; `params()`/`cookies()` use percent-encoded wire text
  between shim and Kotlin. Multipart `saveFormFile` sanitizes directory-mode
  filenames to a basename and rejects empty/`.`/`..`.
- JNI event callbacks attach native libhv threads as daemons and detach when
  the callback returns (a thread-local marks attachments made by the bridge).
  `NativeLoader` extracts the JNI binary into a fresh private temp directory
  (`CREATE_NEW`, no predictable-path reuse).
- `HvEvents` uses `kotlin.concurrent.atomics` (copy-on-write handler map,
  `@OptIn(ExperimentalAtomicApi::class)`). Callbacks must never throw into
  native code; `HvEvents.dispatch` and `Jni.onEvent` catch `Throwable`.
- JNI: every `external fun` in `Jni.kt` needs a `Java_cn_enaium_hv_Jni_<name>`
  export in `jni/hv_jni_bridge.cpp` with matching arity/types. Strings use the
  custom UTF-8 helpers in `hv_jni_bridge.h` (not `GetStringUTFChars`, which is
  modified UTF-8). `onEvent` is looked up by name; Android consumer rules keep
  `cn.enaium.hv.Jni`.
- `httpSend` (sync) returns an opaque response handle; the caller reads it and
  frees it. Async responses pass a borrowed stack handle via the event `code`;
  read it synchronously inside the callback, never free it.
- `http_server_run` only binds when `port > 0`; the shim pre-binds an ephemeral
  listener with `Listen(0, host)` and adopts its fd for port 0, then reads the
  actual port with `getsockname`. Routes must be registered before `start()`.
 - `HvHttpServer.close()` is full teardown (stop + free + unregister routes); a
   stopped server cannot be restarted (its listen fd is closed).
- `HvTcpConnection.write` uses shim op 3024 to call `hio_write` directly from
  the caller's pinned ByteArray when already on the loop thread; off-thread
  writes copy the payload and post a task. The per-message task path copies the
  COW `HvEvents` handler map, so keep the loop-thread fast path for IO loops.
- `format_addr()` must never pass more than `SOCKADDR_STRLEN` to
  `sockaddr_str()`: libhv forwards `len` to `inet_ntop()` while its scratch IP
  buffer is only `char[SOCKADDR_STRLEN]`, which trips glibc's fortified
  `inet_ntop` check on Linux when callers provide a larger buffer.
- Native test/sample entry points: Kotlin/Native looks for `main` in the **root
  package**; `samples/src/nativeMain/.../Main.native.kt` has no package
  declaration.
- Common source sets: `applyDefaultHierarchyTemplate=false`; `libhv-kmp`
  attaches `src/nativeMain/kotlin` via `srcDir` in
  `targets.withType<KotlinNativeTarget>` (common tests live in `commonTest` and
  run on every native test target), while `:samples` declares a `nativeMain`
  source set and wires each `<target>Main` to it.
- `androidMain` shares `src/jvmMain/kotlin`; `NativeLoader` falls back to
  `System.loadLibrary("hv_jni")` on Android.
- Gradle tasks that consume generated native output must declare it as input
  (`cinteropHv*` gets `inputs.file(libhv.a)`), otherwise stale archives leak
  into published klibs.
- JNI Gradle build tasks must declare the shim, both CMakeLists,
  `patch_libhv.cmake`, `afunix.h` and all three `includes/*` directories as
  inputs; `prepareJniLibs` also declares each per-ABI build task's outputs.
  Native CMake sets PIC before adding mbedTLS so all merged archive objects
  are position-independent.
- `Hv.rand(min, max)` requires `max > min` (libhv's `hv_rand` asserts it).
- `HvTls.defaultClientContext` retains the context and calls
  `hv_kmp_call_long(SSL_SET_DEFAULT_CTX)`; do not close a context while it is
  installed or referenced by live connections/servers.
- `HvFile.rmdirs` maps `hv_rmdir_p`, which removes an empty directory and then
  walks up removing empty parents (it is not recursive deletion of non-empty
  directories).
- The shim arms `hio_read` **after** delivering TCP accept/connect events so
  `HvTcpConnection.setupTcpUpstream` can replace the read callback first;
  arming before upstream connect lets early bytes call `hio_write` on a
  connecting socket, which closes it. `connSetupUpstream` keeps
  `tcp_close_cb` on the accepted side and `tcp_close_cb` closes its upstream
  peer, preserving Kotlin close events and avoiding a stale server map entry.
- `HttpResponseWriter::End()` re-dumps the response if called after
  `EndChunked()` (`state == SEND_CHUNKED_END`); `http_writer_op` resets that
  state to `SEND_BODY` so `endChunked()` followed by `end()` is safe.
- `hv_kmp_version` returns `hv_version()` (release string); `hv_compile_version`
  is a compile timestamp and must not be used for the version.
- The shim installs a stdout logger at SILENT level on first use
  (`ensure_logger_configured`): libhv's default logger otherwise creates
  `libhv.YYYYMMDD.log` files in the process working directory. Users opt in
  with `Hv.setLogLevel` and/or `Hv.setLogFile`.
