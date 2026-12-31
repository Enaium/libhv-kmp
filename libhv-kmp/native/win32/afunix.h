/*
 * Minimal <afunix.h> shim for toolchains whose Windows SDK / MinGW headers
 * predate AF_UNIX support (Kotlin/Native's bundled MinGW sysroot, older
 * cross-MinGW releases). Windows 10 1803+ provides AF_UNIX in ws2_32; this
 * header only supplies the missing types and constants at compile time.
 */
#ifndef HV_KMP_AFUNIX_H
#define HV_KMP_AFUNIX_H

#include <winsock2.h>

#ifndef AF_UNIX
#define AF_UNIX 1
#endif

#ifndef AF_LOCAL
#define AF_LOCAL AF_UNIX
#endif

#ifndef UNIX_PATH_MAX
#define UNIX_PATH_MAX 108
#endif

#ifndef _SOCKADDR_UN_DEFINED
#define _SOCKADDR_UN_DEFINED
struct sockaddr_un {
    ADDRESS_FAMILY sun_family;
    char sun_path[UNIX_PATH_MAX];
};
#endif

#endif /* HV_KMP_AFUNIX_H */
