#!/usr/bin/env bash
# Runs the libhv-kmp Kotlin echo server against the official libhv
# pingpong_client, with the upstream libhv_echo server as a same-host baseline.
#
# Defaults mirror the benchmark shown in includes/libhv/README.md:
#   4 threads, 1000 connections, 10s, 1024-byte payload (215 MB/s reference).
set -euo pipefail

ROOT_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
cd "$ROOT_DIR"

PORT=2004
CONNECTIONS=1000
DURATION=10
THREADS=4
SEND_BYTES=1024
REFERENCE_MBPS=215

usage() {
    cat <<'EOF'
Usage: benchmarks/run.sh [options]

Options:
  -p <port>         server port (default: 2004)
  -c <connections>  pingpong connections (default: 1000)
  -d <seconds>      test duration (default: 10)
  -t <threads>      pingpong client loop threads (default: 4)
  -b <bytes>        payload size per write (default: 1024)
  -r <MB/s>         upstream README reference throughput (default: 215)
  -h, --help        show this help

Requires: bash, cmake, a C/C++ compiler, python3 (port readiness check)
and the Gradle wrapper in the repository root.
EOF
}

while getopts 'p:c:d:t:b:r:h' opt; do
    case "$opt" in
        p) PORT=$OPTARG ;;
        c) CONNECTIONS=$OPTARG ;;
        d) DURATION=$OPTARG ;;
        t) THREADS=$OPTARG ;;
        b) SEND_BYTES=$OPTARG ;;
        r) REFERENCE_MBPS=$OPTARG ;;
        h) usage; exit 0 ;;
        ?) usage >&2; exit 2 ;;
    esac
done
shift $((OPTIND - 1))

case "$(uname -s):$(uname -m)" in
    Darwin:arm64)   TARGET=macosArm64 ;;
    Darwin:x86_64)  TARGET=macosX64 ;;
    Linux:x86_64)   TARGET=linuxX64 ;;
    Linux:aarch64|Linux:arm64) TARGET=linuxArm64 ;;
    *)
        echo "Unsupported host: $(uname -s) $(uname -m)" >&2
        echo "Prebuilt host targets are macosArm64/macosX64/linuxX64/linuxArm64." >&2
        exit 1
        ;;
esac

case "$TARGET" in
    macosArm64)  TARGET_TASK=MacosArm64 ;;
    macosX64)    TARGET_TASK=MacosX64 ;;
    linuxX64)    TARGET_TASK=LinuxX64 ;;
    linuxArm64)  TARGET_TASK=LinuxArm64 ;;
esac

BUILD_DIR="$ROOT_DIR/benchmarks/build/bench-bin"
SERVER_BIN="$ROOT_DIR/benchmarks/build/bin/$TARGET/releaseExecutable/benchmarks.kexe"
ARCHIVE="$ROOT_DIR/libhv-kmp/build/native/$TARGET/libhv.a"
INCLUDE_DIR="$ROOT_DIR/libhv-kmp/build/cmake-$TARGET/libhv-src/include"

echo "==> building Kotlin/Native benchmark echo server ($TARGET, release)"
./gradlew --no-daemon ":benchmarks:linkReleaseExecutable$TARGET_TASK"

if [ ! -f "$SERVER_BIN" ]; then
    echo "Kotlin benchmark executable not found: $SERVER_BIN" >&2
    exit 1
fi
if [ ! -f "$ARCHIVE" ] || [ ! -d "$INCLUDE_DIR" ]; then
    echo "libhv native archive/headers not found under $ROOT_DIR/libhv-kmp/build" >&2
    exit 1
fi

mkdir -p "$BUILD_DIR"
CC_BIN="${CC:-cc}"
CXX_BIN="${CXX:-c++}"
LINK_LIBS="-lpthread"
if [ "$(uname -s)" = "Linux" ]; then
    LINK_LIBS="-lpthread -ldl -lm"
fi
echo "==> building official libhv_echo and pingpong_client from includes/libhv"
"$CXX_BIN" -O3 -std=c++11 -I "$INCLUDE_DIR" \
    "$ROOT_DIR/includes/libhv/echo-servers/pingpong_client.cpp" \
    "$ARCHIVE" $LINK_LIBS -o "$BUILD_DIR/pingpong_client"
"$CC_BIN" -O3 -std=c99 -I "$INCLUDE_DIR" -c \
    "$ROOT_DIR/includes/libhv/echo-servers/libhv_echo.c" \
    -o "$BUILD_DIR/libhv_echo.o"
"$CXX_BIN" -O3 "$BUILD_DIR/libhv_echo.o" "$ARCHIVE" $LINK_LIBS -o "$BUILD_DIR/libhv_echo"

SERVER_PID=""
cleanup() {
    if [ -n "$SERVER_PID" ] && kill -0 "$SERVER_PID" 2>/dev/null; then
        kill "$SERVER_PID" 2>/dev/null || true
        wait "$SERVER_PID" 2>/dev/null || true
    fi
}
trap cleanup EXIT INT TERM

wait_for_port() {
    if command -v python3 >/dev/null 2>&1; then
        python3 - "$PORT" <<'PY'
import socket
import sys
import time

port = int(sys.argv[1])
deadline = time.time() + 10
while time.time() < deadline:
    try:
        with socket.create_connection(("127.0.0.1", port), 0.2):
            sys.exit(0)
    except OSError:
        time.sleep(0.05)
sys.exit(1)
PY
    else
        sleep 1
    fi
}

# Capture each client's throughput while still streaming output.
run_measured() {
    local label=$1
    shift
    echo
    echo "============== $label =============="
    "$@" >"$BUILD_DIR/$label-server.log" 2>&1 &
    SERVER_PID=$!
    if ! wait_for_port; then
        echo "$label server did not start on port $PORT" >&2
        cat "$BUILD_DIR/$label-server.log" >&2
        exit 1
    fi

    local client_out
    client_out=$(cd "$BUILD_DIR" && "$BUILD_DIR/pingpong_client" \
        -H 127.0.0.1 -p "$PORT" \
        -c "$CONNECTIONS" -d "$DURATION" -t "$THREADS" -b "$SEND_BYTES")
    printf '%s\n' "$client_out"
    MBPS=$(printf '%s\n' "$client_out" | sed -n 's/.*throughput = \([0-9][0-9]*\) MB\/s.*/\1/p' | tail -1)
    if [ -z "${MBPS:-}" ]; then
        echo "could not parse throughput for $label" >&2
        exit 1
    fi
    cleanup
    SERVER_PID=""
}

echo
echo "==> target=$TARGET connections=$CONNECTIONS threads=$THREADS duration=${DURATION}s payload=${SEND_BYTES}B"
echo "==> upstream README reference (Linux CI, libhv): ${REFERENCE_MBPS} MB/s"

RAW_MBPS=""
run_measured "libhv_echo (raw C libhv)" "$BUILD_DIR/libhv_echo" "$PORT"
RAW_MBPS=$MBPS

KOTLIN_MBPS=""
run_measured "libhv-kmp echo (Kotlin Native)" "$SERVER_BIN" 0.0.0.0 "$PORT"
KOTLIN_MBPS=$MBPS

echo
echo "============== summary =============="
printf 'raw libhv_echo:            %s MB/s\n' "$RAW_MBPS"
printf 'libhv-kmp Kotlin/Native:   %s MB/s\n' "$KOTLIN_MBPS"
printf 'upstream README reference: %s MB/s\n' "$REFERENCE_MBPS"
if [ "$RAW_MBPS" -gt 0 ]; then
    printf 'Kotlin / raw libhv ratio:  %s%%\n' "$((KOTLIN_MBPS * 100 / RAW_MBPS))"
fi
