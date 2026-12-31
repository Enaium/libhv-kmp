# Builds a minimal static nghttp2 library from the includes/nghttp2 submodule.
# The upstream CMake project also configures apps, examples, tests and HPACK
# tools that libhv-kmp does not use, so only lib/*.c is compiled here.

cmake_minimum_required(VERSION 3.10)
project(nghttp2 C)

if(NOT DEFINED HV_KMP_NGHTTP2_SOURCE_DIR)
    message(FATAL_ERROR "HV_KMP_NGHTTP2_SOURCE_DIR must point at the nghttp2 submodule")
endif()

set(PACKAGE_VERSION "1.64.0")
set(PACKAGE_VERSION_NUM "0x014000")

file(MAKE_DIRECTORY "${CMAKE_CURRENT_BINARY_DIR}/include/nghttp2")
configure_file(
    "${HV_KMP_NGHTTP2_SOURCE_DIR}/lib/includes/nghttp2/nghttp2ver.h.in"
    "${CMAKE_CURRENT_BINARY_DIR}/include/nghttp2/nghttp2ver.h"
    @ONLY)

file(GLOB NGHTTP2_SOURCES "${HV_KMP_NGHTTP2_SOURCE_DIR}/lib/*.c")
add_library(nghttp2 STATIC ${NGHTTP2_SOURCES})
target_include_directories(nghttp2 PUBLIC
    "${CMAKE_CURRENT_BINARY_DIR}/include"
    "${HV_KMP_NGHTTP2_SOURCE_DIR}/lib/includes")
set_target_properties(nghttp2 PROPERTIES POSITION_INDEPENDENT_CODE ON)
target_compile_definitions(nghttp2
    PRIVATE BUILDING_NGHTTP2
    PUBLIC NGHTTP2_STATICLIB)
if(NOT WIN32)
    target_compile_definitions(nghttp2 PRIVATE
        HAVE_ARPA_INET_H=1
        HAVE_NETINET_IN_H=1)
endif()
