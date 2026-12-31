# Copyright (c) 2026 Enaium
#
# Permission is hereby granted, free of charge, to any person obtaining a copy
# of this software and associated documentation files (the "Software"), to deal
# in the Software without restriction, including without limitation the rights
# to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
# copies of the Software, and to permit persons to whom the Software is
# furnished to do so, subject to the following conditions:
#
# The above copyright notice and this permission notice shall be included in all
# copies or substantial portions of the Software.
#
# THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
# IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
# FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
# AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
# LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
# OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
# SOFTWARE.

cmake_minimum_required(VERSION 3.16)

project(libhv-kmp-jni C CXX)
set(CMAKE_C_STANDARD 99)
set(CMAKE_C_STANDARD_REQUIRED ON)
set(CMAKE_CXX_STANDARD 11)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Builds the JNI shared library (libhv_jni) for JVM and Android. libhv is
# compiled statically from the submodule and linked into the JNI library, so
# the resulting artifact is self-contained (only OS libraries/frameworks are
# referenced at runtime).

if(WIN32)
    # Old MinGW sysroots (including K/N's bundled one) lack <afunix.h>.
    include_directories(BEFORE "${CMAKE_CURRENT_SOURCE_DIR}/../libhv-kmp/native/win32")
endif()

if(NOT DEFINED LIBHV_SOURCE_DIR)
    set(LIBHV_SOURCE_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../includes/libhv")
endif()
if(NOT DEFINED HV_KMP_NATIVE_DIR)
    set(HV_KMP_NATIVE_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../libhv-kmp/native")
endif()

# Private copy: libhv's CMakeLists writes hconfig.h/include into its source
# directory, which must not touch the submodule (or race between classifiers).
set(LIBHV_COPY_DIR "${CMAKE_CURRENT_BINARY_DIR}/libhv-src")
file(COPY "${LIBHV_SOURCE_DIR}/" DESTINATION "${LIBHV_COPY_DIR}"
    PATTERN ".git" EXCLUDE
    PATTERN ".github" EXCLUDE
    PATTERN "include" EXCLUDE)

file(READ "${LIBHV_COPY_DIR}/CMakeLists.txt" HV_KMP_LIBHV_CMAKE)
string(REPLACE [=[    install(TARGETS hv_static
        EXPORT libhvConfig
        ARCHIVE DESTINATION lib)]=] [=[    install(TARGETS hv_static
        ARCHIVE DESTINATION lib)]=] HV_KMP_LIBHV_CMAKE "${HV_KMP_LIBHV_CMAKE}")
string(REPLACE [=[install(EXPORT libhvConfig DESTINATION lib/cmake/libhv)]=] "" HV_KMP_LIBHV_CMAKE "${HV_KMP_LIBHV_CMAKE}")
file(WRITE "${LIBHV_COPY_DIR}/CMakeLists.txt" "${HV_KMP_LIBHV_CMAKE}")
include("${HV_KMP_NATIVE_DIR}/patch_libhv.cmake")

set(BUILD_SHARED OFF CACHE BOOL "" FORCE)
set(BUILD_STATIC ON CACHE BOOL "" FORCE)
set(BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(BUILD_UNITTEST OFF CACHE BOOL "" FORCE)
set(WITH_OPENSSL OFF CACHE BOOL "" FORCE)
set(WITH_GNUTLS OFF CACHE BOOL "" FORCE)
set(WITH_MBEDTLS ON CACHE BOOL "" FORCE)
set(WITH_CURL OFF CACHE BOOL "" FORCE)
set(WITH_NGHTTP2 ON CACHE BOOL "" FORCE)
set(WITH_MQTT ON CACHE BOOL "" FORCE)
set(WITH_KCP ON CACHE BOOL "" FORCE)
set(WITH_PROTOCOL ON CACHE BOOL "" FORCE)
set(ENABLE_UDS ON CACHE BOOL "" FORCE)
set(WITH_EVPP ON CACHE BOOL "" FORCE)
set(WITH_HTTP ON CACHE BOOL "" FORCE)
set(WITH_HTTP_SERVER ON CACHE BOOL "" FORCE)
set(WITH_HTTP_CLIENT ON CACHE BOOL "" FORCE)

set(CMAKE_POSITION_INDEPENDENT_CODE ON CACHE BOOL "" FORCE)
if(NOT DEFINED HV_KMP_MBEDTLS_SOURCE_DIR)
    set(HV_KMP_MBEDTLS_SOURCE_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../includes/mbedtls")
endif()
set(ENABLE_PROGRAMS OFF CACHE BOOL "" FORCE)
set(ENABLE_TESTING OFF CACHE BOOL "" FORCE)
set(MBEDTLS_FATAL_WARNINGS OFF CACHE BOOL "" FORCE)
set(USE_SHARED_MBEDTLS_LIBRARY OFF CACHE BOOL "" FORCE)
set(USE_STATIC_MBEDTLS_LIBRARY ON CACHE BOOL "" FORCE)
# mbedTLS 2.28.8's CMakeLists declares a pre-3.5 minimum version, which
# CMake 4.x rejects unless a floor is supplied for the unmodified submodule.
set(CMAKE_POLICY_VERSION_MINIMUM 3.5)
add_subdirectory("${HV_KMP_MBEDTLS_SOURCE_DIR}" mbedtls)
include_directories("${HV_KMP_MBEDTLS_SOURCE_DIR}/include")

if(NOT DEFINED HV_KMP_NGHTTP2_SOURCE_DIR)
    set(HV_KMP_NGHTTP2_SOURCE_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../includes/nghttp2")
endif()
add_subdirectory("${HV_KMP_NATIVE_DIR}/nghttp2" nghttp2)
include_directories(BEFORE
    "${CMAKE_CURRENT_BINARY_DIR}/nghttp2/include"
    "${HV_KMP_NGHTTP2_SOURCE_DIR}/lib/includes")

add_subdirectory("${LIBHV_COPY_DIR}" hv)
set_target_properties(hv_static PROPERTIES POSITION_INDEPENDENT_CODE ON)

add_library(hv_jni SHARED
    hv_jni_bridge.cpp
    "${HV_KMP_NATIVE_DIR}/hv_kmp_shim.cpp"
)

target_compile_definitions(hv_jni PRIVATE HV_KMP_BUILDING)
target_include_directories(hv_jni PRIVATE
    "${HV_KMP_NATIVE_DIR}"
    "${LIBHV_COPY_DIR}"
    "${LIBHV_COPY_DIR}/base"
    "${LIBHV_COPY_DIR}/ssl"
    "${LIBHV_COPY_DIR}/event"
    "${LIBHV_COPY_DIR}/util"
    "${LIBHV_COPY_DIR}/cpputil"
    "${LIBHV_COPY_DIR}/evpp"
    "${LIBHV_COPY_DIR}/http"
    "${LIBHV_COPY_DIR}/http/client"
    "${LIBHV_COPY_DIR}/http/server"
    "${LIBHV_COPY_DIR}/mqtt"
    "${LIBHV_COPY_DIR}/protocol"
    "${CMAKE_CURRENT_SOURCE_DIR}")

if(ANDROID_JNI)
    # The NDK sysroot ships a self-contained jni.h on the default include
    # path; the host JDK's platform-specific jni_md.h is wrong for Android.
elseif(JNI_INCLUDE_DIR)
    target_include_directories(hv_jni PRIVATE ${JNI_INCLUDE_DIR})
else()
    find_package(JNI REQUIRED)
    target_include_directories(hv_jni PRIVATE ${JNI_INCLUDE_DIRS})
endif()
if(JNI_INCLUDE_DIR_PLATFORM)
    target_include_directories(hv_jni PRIVATE ${JNI_INCLUDE_DIR_PLATFORM})
endif()

# hv_static propagates its link interface (macOS frameworks, Windows system
# libraries, -lm/-ldl/-lpthread on Linux).
target_link_libraries(hv_jni PRIVATE hv_static)

if(WIN32)
    # Windows DLLs don't use the "lib" prefix. mbedTLS's entropy source uses
    # CryptAcquireContext (advapi32), which libhv's own link list omits.
    set_target_properties(hv_jni PROPERTIES PREFIX "")
    target_link_libraries(hv_jni PRIVATE advapi32)
endif()
