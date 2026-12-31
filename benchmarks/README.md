# Benchmarks

TCP ping-pong echo throughput benchmark for libhv-kmp.

The Kotlin server (`EchoServerBenchmark`) mirrors upstream
`includes/libhv/echo-servers/libhv_echo.c`: one libhv event loop accepts TCP
connections and echoes each read immediately, with no logging and no
per-message task/queue round trip when the callback already runs on the loop
thread. The load generator is upstream's unmodified `pingpong_client.cpp`; the
runner also builds the raw C `libhv_echo.c` against the same `libhv.a` so the
Kotlin/Native result can be compared with a same-host baseline.

## Run

```bash
./benchmarks/run.sh
# or match the upstream benchmark parameters explicitly
./benchmarks/run.sh -c 1000 -t 4 -d 10 -b 1024
```

The script builds the release Kotlin/Native executable and prints:

- raw `libhv_echo` throughput (same host, same client)
- libhv-kmp Kotlin/Native echo throughput
- ratio of Kotlin/Native to raw libhv
- the upstream README reference throughput

Default parameters match the upstream benchmark output published in
`includes/libhv/README.md`: 1000 connections, 4 client threads, 10 seconds and
1024-byte writes. Upstream's README reports **215 MB/s** (`libhv` on port 2004,
2,255,125,504 bytes / 10 s). That number was measured on Linux CI, so absolute
throughput depends on the host CPU, kernel and loopback stack; compare the
Kotlin server against the same-host raw `libhv_echo` row first, and use the
README row as an order-of-magnitude cross-machine reference.

`pingpong_client` counts echoed bytes read back by the client, and computes
throughput as `total_readbytes / (duration * 1024 * 1024)`.

## JVM server

The same Kotlin echo server can be run on the JVM (through the JNI bridge) for
manual comparison:

```bash
./gradlew --no-daemon :benchmarks:jvmRun --args="0.0.0.0 2004"
```

The automated script uses the release Kotlin/Native binary so startup and
JVM/JNI overhead do not confound the native baseline.
