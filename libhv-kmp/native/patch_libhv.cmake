# Patch the private libhv copy so its mbedTLS adapter honors ca_file/ca_path.
# Upstream libhv 1.3.4's ssl/mbedtls.c parses only crt_file/key_file and
# ignores hssl_ctx_opt_t::ca_file/ca_path. Patching the private copy (never the
# includes/libhv submodule) makes every libhv SSL path (hssl_ctx_new,
# hio_new_ssl_ctx used by evpp clients including WebSocketClient, HTTP
# servers/clients) load the requested CA material uniformly.

if(NOT DEFINED LIBHV_COPY_DIR)
    message(FATAL_ERROR "LIBHV_COPY_DIR must be defined before including patch_libhv.cmake")
endif()

set(_hv_kmp_mbedtls_c_file "${LIBHV_COPY_DIR}/ssl/mbedtls.c")
file(READ "${_hv_kmp_mbedtls_c_file}" _hv_kmp_mbedtls_c)

string(REPLACE [=[    int endpoint = MBEDTLS_SSL_IS_CLIENT;
    bool check = false;]=] [=[    int endpoint = MBEDTLS_SSL_IS_CLIENT;
    bool check = false;
    bool has_ca = false;]=] _hv_kmp_mbedtls_c "${_hv_kmp_mbedtls_c}")
string(REPLACE [=[            check = true;
        }
        if (param->verify_peer) {]=] [=[            check = true;
        }
        if (param->ca_file && *param->ca_file) {
            if (mbedtls_x509_crt_parse_file(&ctx->cert, param->ca_file) != 0) {
                fprintf(stderr, "ssl ca_file error!\n");
                goto error;
            }
            has_ca = true;
        }
        if (param->ca_path && *param->ca_path) {
            if (mbedtls_x509_crt_parse_path(&ctx->cert, param->ca_path) != 0) {
                fprintf(stderr, "ssl ca_path error!\n");
                goto error;
            }
            has_ca = true;
        }
        if (param->verify_peer) {]=] _hv_kmp_mbedtls_c "${_hv_kmp_mbedtls_c}")
string(REPLACE [=[        if (mbedtls_ssl_conf_own_cert(&ctx->conf, &ctx->cert, &ctx->pkey) != 0) {
            fprintf(stderr, "ssl key_file check failed!\n");
            goto error;
        }
    }
    return ctx;]=] [=[        if (mbedtls_ssl_conf_own_cert(&ctx->conf, &ctx->cert, &ctx->pkey) != 0) {
            fprintf(stderr, "ssl key_file check failed!\n");
            goto error;
        }
    }
    else if (has_ca) {
        mbedtls_ssl_conf_ca_chain(&ctx->conf, &ctx->cert, NULL);
    }
    return ctx;]=] _hv_kmp_mbedtls_c "${_hv_kmp_mbedtls_c}")
file(WRITE "${_hv_kmp_mbedtls_c_file}" "${_hv_kmp_mbedtls_c}")
