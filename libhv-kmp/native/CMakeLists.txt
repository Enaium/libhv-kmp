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

# Builds libhv as a static library and merges the hv-kmp shim object into a
# single archive at HV_KMP_OUTPUT_DIR/libhv.a, so one -staticLibrary flag in
# the cinterop definition embeds everything into the produced klib.
#
# libhv's own CMakeLists generates hconfig.h and include/hv inside its source
# directory, so the build works on a private copy of the submodule: the
# submodule stays pristine, and parallel target builds cannot race on the
# generated config.

cmake_minimum_required(VERSION 3.21)
project(hv-kmp-native C CXX)

set(CMAKE_C_STANDARD 99)
set(CMAKE_C_STANDARD_REQUIRED ON)
set(CMAKE_CXX_STANDARD 11)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

if(WIN32)
    # Old MinGW sysroots (including K/N's bundled one) lack <afunix.h>.
    include_directories(BEFORE "${CMAKE_CURRENT_SOURCE_DIR}/win32")
endif()

if(NOT DEFINED LIBHV_SOURCE_DIR)
    set(LIBHV_SOURCE_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../../includes/libhv")
endif()
if(NOT DEFINED HV_KMP_OUTPUT_DIR)
    set(HV_KMP_OUTPUT_DIR "${CMAKE_CURRENT_BINARY_DIR}/out")
endif()

set(LIBHV_COPY_DIR "${CMAKE_CURRENT_BINARY_DIR}/libhv-src")
file(COPY "${LIBHV_SOURCE_DIR}/" DESTINATION "${LIBHV_COPY_DIR}"
    PATTERN ".git" EXCLUDE
    PATTERN ".github" EXCLUDE
    PATTERN "include" EXCLUDE)

# The Win32 resource script is only meaningful for libhv's DLL target; the
# static archive never uses it, and requiring the RC language would force a
# windres executable on cross hosts (Kotlin/Native's MinGW sysroot only ships
# Windows binaries). Strip the block from the private copy.
file(READ "${LIBHV_COPY_DIR}/CMakeLists.txt" HV_KMP_LIBHV_CMAKE)
string(REPLACE [=[if(WIN32)
    set(CMAKE_RC_FLAGS_DEBUG -D_DEBUG)
    configure_file(${PROJECT_SOURCE_DIR}/${PROJECT_NAME}.rc.in ${CMAKE_BINARY_DIR}/${PROJECT_NAME}.rc)
    list(APPEND LIBHV_SRCS ${CMAKE_BINARY_DIR}/${PROJECT_NAME}.rc)
endif()]=] "" HV_KMP_LIBHV_CMAKE "${HV_KMP_LIBHV_CMAKE}")
# The wrapper consumes the static archive directly and links mbedTLS/nghttp2
# targets that are not part of libhv's install export set; drop the private
# copy's install/export rules.
string(REPLACE [=[    install(TARGETS hv_static
        EXPORT libhvConfig
        ARCHIVE DESTINATION lib)]=] [=[    install(TARGETS hv_static
        ARCHIVE DESTINATION lib)]=] HV_KMP_LIBHV_CMAKE "${HV_KMP_LIBHV_CMAKE}")
string(REPLACE [=[install(EXPORT libhvConfig DESTINATION lib/cmake/libhv)]=] "" HV_KMP_LIBHV_CMAKE "${HV_KMP_LIBHV_CMAKE}")
file(WRITE "${LIBHV_COPY_DIR}/CMakeLists.txt" "${HV_KMP_LIBHV_CMAKE}")
include("${CMAKE_CURRENT_SOURCE_DIR}/patch_libhv.cmake")

# tvOS/watchOS SDKs mark fork() unavailable, which makes libhv's hproc.h fail
# to compile even though only the CLI helper (hmain.c) uses hproc_spawn().
# Disable the forked spawn path in the private copy; network/event APIs are
# unaffected.
if(CMAKE_SYSTEM_NAME STREQUAL "tvOS" OR CMAKE_SYSTEM_NAME STREQUAL "watchOS")
    file(READ "${LIBHV_COPY_DIR}/base/hproc.h" HV_KMP_HPROC_H)
    string(REPLACE
        "#ifdef OS_UNIX\n// unix use multi-processes"
        "#if defined(OS_UNIX) && !(defined(TARGET_OS_TV) && TARGET_OS_TV) && !(defined(TARGET_OS_WATCH) && TARGET_OS_WATCH)\n// unix use multi-processes"
        HV_KMP_HPROC_H "${HV_KMP_HPROC_H}")
    string(REPLACE
        "#elif defined(OS_WIN)\n// win32 use multi-threads"
        "#elif defined(OS_UNIX)\nstatic inline int hproc_spawn(proc_ctx_t* ctx) { (void)ctx; return -1; }\n#elif defined(OS_WIN)\n// win32 use multi-threads"
        HV_KMP_HPROC_H "${HV_KMP_HPROC_H}")
    file(WRITE "${LIBHV_COPY_DIR}/base/hproc.h" "${HV_KMP_HPROC_H}")
endif()

# Only the static archive is consumed. EVPP/HTTP are needed for the C++ HTTP
# client/server the shim wraps; TLS uses the mbedTLS submodule for every target
# (uniform behavior on Apple/Windows/Linux/Android); MQTT, KCP, UDS and the
# protocol helpers are pure libhv code. HTTP/2 uses the nghttp2 submodule.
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

if(NOT DEFINED HV_KMP_MBEDTLS_SOURCE_DIR)
    set(HV_KMP_MBEDTLS_SOURCE_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../../includes/mbedtls")
endif()
set(CMAKE_POSITION_INDEPENDENT_CODE ON CACHE BOOL "" FORCE)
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
    set(HV_KMP_NGHTTP2_SOURCE_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../../includes/nghttp2")
endif()
add_subdirectory("${CMAKE_CURRENT_SOURCE_DIR}/nghttp2" nghttp2)
include_directories(BEFORE
    "${CMAKE_CURRENT_BINARY_DIR}/nghttp2/include"
    "${HV_KMP_NGHTTP2_SOURCE_DIR}/lib/includes")

add_subdirectory("${LIBHV_COPY_DIR}" hv)

set_target_properties(hv_static PROPERTIES POSITION_INDEPENDENT_CODE ON)

add_library(hv-kmp-shim OBJECT hv_kmp_shim.cpp)
target_compile_definitions(hv-kmp-shim PRIVATE HV_KMP_BUILDING)
target_include_directories(hv-kmp-shim PRIVATE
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
set_target_properties(hv-kmp-shim PROPERTIES POSITION_INDEPENDENT_CODE ON)

set(HV_KMP_MERGED_ARCHIVE "${HV_KMP_OUTPUT_DIR}/libhv.a")

if(ANDROID)
    # Kotlin/Native links its Android binaries with an API 21 NDK toolchain
    # and its bundled (older) libc++ placed BEFORE user archives, so the
    # libc++ symbols our objects need are not resolved from it. Merge the
    # NDK's own static libc++/abi/unwind/builtins into the archive so it is
    # self-contained; the cinterop linkerOpts pass
    # -Wl,--allow-multiple-definition so the duplicate symbols with the
    # bundled libc++ are tolerated.
    if(ANDROID_ABI STREQUAL "arm64-v8a")
        set(HV_KMP_ANDROID_TRIPLE aarch64-linux-android)
        set(HV_KMP_ANDROID_ARCH aarch64)
        set(HV_KMP_ANDROID_BUILTINS_ARCH aarch64)
    elseif(ANDROID_ABI STREQUAL "armeabi-v7a")
        set(HV_KMP_ANDROID_TRIPLE arm-linux-androideabi)
        set(HV_KMP_ANDROID_ARCH arm)
        set(HV_KMP_ANDROID_BUILTINS_ARCH arm)
    elseif(ANDROID_ABI STREQUAL "x86_64")
        set(HV_KMP_ANDROID_TRIPLE x86_64-linux-android)
        set(HV_KMP_ANDROID_ARCH x86_64)
        set(HV_KMP_ANDROID_BUILTINS_ARCH x86_64)
    elseif(ANDROID_ABI STREQUAL "x86")
        set(HV_KMP_ANDROID_TRIPLE i686-linux-android)
        set(HV_KMP_ANDROID_ARCH i386)
        set(HV_KMP_ANDROID_BUILTINS_ARCH i686)
    else()
        message(FATAL_ERROR "Unsupported ANDROID_ABI: ${ANDROID_ABI}")
    endif()

    file(GLOB HV_KMP_ANDROID_LLVM_DIRS "${ANDROID_NDK}/toolchains/llvm/prebuilt/*")
    list(GET HV_KMP_ANDROID_LLVM_DIRS 0 HV_KMP_ANDROID_LLVM_DIR)
    set(HV_KMP_LIBCXX "${HV_KMP_ANDROID_LLVM_DIR}/sysroot/usr/lib/${HV_KMP_ANDROID_TRIPLE}/libc++_static.a")
    set(HV_KMP_LIBCXXABI "${HV_KMP_ANDROID_LLVM_DIR}/sysroot/usr/lib/${HV_KMP_ANDROID_TRIPLE}/libc++abi.a")
    file(GLOB HV_KMP_LIBUNWIND "${HV_KMP_ANDROID_LLVM_DIR}/lib/clang/*/lib/linux/${HV_KMP_ANDROID_ARCH}/libunwind.a")
    list(GET HV_KMP_LIBUNWIND 0 HV_KMP_LIBUNWIND)
    file(GLOB HV_KMP_BUILTINS "${HV_KMP_ANDROID_LLVM_DIR}/lib/clang/*/lib/linux/libclang_rt.builtins-${HV_KMP_ANDROID_BUILTINS_ARCH}-android.a")
    list(GET HV_KMP_BUILTINS 0 HV_KMP_BUILTINS)
    foreach(lib IN ITEMS "${HV_KMP_LIBCXX}" "${HV_KMP_LIBCXXABI}" "${HV_KMP_LIBUNWIND}" "${HV_KMP_BUILTINS}")
        if(NOT EXISTS "${lib}")
            message(FATAL_ERROR "Required Android runtime library not found: ${lib}")
        endif()
    endforeach()

    set(HV_KMP_MRI_SCRIPT "${CMAKE_CURRENT_BINARY_DIR}/merge-android.mri")
    file(GENERATE OUTPUT "${HV_KMP_MRI_SCRIPT}" CONTENT
"CREATE ${HV_KMP_MERGED_ARCHIVE}
ADDLIB $<TARGET_FILE:hv_static>
ADDMOD $<JOIN:$<TARGET_OBJECTS:hv-kmp-shim>,\nADDMOD >
ADDLIB $<TARGET_FILE:mbedtls>
ADDLIB $<TARGET_FILE:mbedx509>
ADDLIB $<TARGET_FILE:mbedcrypto>
ADDLIB $<TARGET_FILE:nghttp2>
ADDLIB ${HV_KMP_LIBCXX}
ADDLIB ${HV_KMP_LIBCXXABI}
ADDLIB ${HV_KMP_LIBUNWIND}
ADDLIB ${HV_KMP_BUILTINS}
SAVE
END
")
    add_custom_command(
        OUTPUT "${HV_KMP_MERGED_ARCHIVE}"
        COMMAND ${CMAKE_COMMAND} -E make_directory "${HV_KMP_OUTPUT_DIR}"
        COMMAND ${CMAKE_COMMAND} -E rm -f "${HV_KMP_MERGED_ARCHIVE}"
        COMMAND ${CMAKE_COMMAND}
            "-DAR=${CMAKE_AR}"
            "-DSCRIPT=${HV_KMP_MRI_SCRIPT}"
            -P "${CMAKE_CURRENT_SOURCE_DIR}/merge_archives.cmake"
        DEPENDS hv_static hv-kmp-shim mbedtls mbedx509 mbedcrypto nghttp2 $<TARGET_OBJECTS:hv-kmp-shim>
        COMMENT "Merging libhv, hv-kmp shim, mbedTLS, nghttp2 and Android C++ runtime into libhv.a"
        VERBATIM)
elseif(APPLE)
    add_custom_command(
        OUTPUT "${HV_KMP_MERGED_ARCHIVE}"
        COMMAND ${CMAKE_COMMAND} -E make_directory "${HV_KMP_OUTPUT_DIR}"
        COMMAND /usr/bin/libtool -static -o "${HV_KMP_MERGED_ARCHIVE}"
            $<TARGET_FILE:hv_static>
            $<TARGET_FILE:mbedtls>
            $<TARGET_FILE:mbedx509>
            $<TARGET_FILE:mbedcrypto>
            $<TARGET_FILE:nghttp2>
            $<TARGET_OBJECTS:hv-kmp-shim>
        DEPENDS hv_static hv-kmp-shim mbedtls mbedx509 mbedcrypto nghttp2 $<TARGET_OBJECTS:hv-kmp-shim>
        COMMENT "Merging libhv, hv-kmp shim, mbedTLS and nghttp2 into libhv.a"
        COMMAND_EXPAND_LISTS
        VERBATIM)
else()
    set(HV_KMP_MRI_SCRIPT "${CMAKE_CURRENT_BINARY_DIR}/merge.mri")
    file(GENERATE OUTPUT "${HV_KMP_MRI_SCRIPT}" CONTENT
"CREATE ${HV_KMP_MERGED_ARCHIVE}
ADDLIB $<TARGET_FILE:hv_static>
ADDLIB $<TARGET_FILE:mbedtls>
ADDLIB $<TARGET_FILE:mbedx509>
ADDLIB $<TARGET_FILE:mbedcrypto>
ADDLIB $<TARGET_FILE:nghttp2>
ADDMOD $<JOIN:$<TARGET_OBJECTS:hv-kmp-shim>,\nADDMOD >
SAVE
END
")
    add_custom_command(
        OUTPUT "${HV_KMP_MERGED_ARCHIVE}"
        COMMAND ${CMAKE_COMMAND} -E make_directory "${HV_KMP_OUTPUT_DIR}"
        COMMAND ${CMAKE_COMMAND} -E rm -f "${HV_KMP_MERGED_ARCHIVE}"
        COMMAND ${CMAKE_COMMAND}
            "-DAR=${CMAKE_AR}"
            "-DSCRIPT=${HV_KMP_MRI_SCRIPT}"
            -P "${CMAKE_CURRENT_SOURCE_DIR}/merge_archives.cmake"
        DEPENDS hv_static hv-kmp-shim mbedtls mbedx509 mbedcrypto nghttp2 $<TARGET_OBJECTS:hv-kmp-shim>
        COMMENT "Merging libhv, hv-kmp shim, mbedTLS and nghttp2 into libhv.a"
        VERBATIM)
endif()

add_custom_target(hv-kmp-merged ALL DEPENDS "${HV_KMP_MERGED_ARCHIVE}")
