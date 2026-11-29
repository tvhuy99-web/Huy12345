/* SPDX-License-Identifier: MIT
 * Shared authenticated TCP client for Winlator/Wine screen-reader shims.
 * Forwards game speech calls directly to the Android TTS host (NvdaAndroidSpeech)
 * over 127.0.0.1 using the session token in winlator-android-voice.json.
 */
#ifndef WINLATOR_SPEECH_COMMON_H
#define WINLATOR_SPEECH_COMMON_H

#define WIN32_LEAN_AND_MEAN
#include <winsock2.h>
#include <ws2tcpip.h>
#include <windows.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define WS_VOICE_CONFIG_PATH L"C:\\winlator-nvda\\config\\winlator-android-voice.json"
#define WS_MAX_FRAME_BYTES 65536
#define WS_MAX_TEXT_UTF8   12000

static CRITICAL_SECTION g_ws_lock;
static BOOL g_ws_lock_ready = FALSE;
static BOOL g_ws_wsa_ready = FALSE;
static SOCKET g_ws_sock = INVALID_SOCKET;
static int g_ws_port = 0;
static char g_ws_token[65] = {0};

static void ws_ensure_wsa(void) {
    if (!g_ws_wsa_ready) {
        WSADATA wsa;
        if (WSAStartup(MAKEWORD(2, 2), &wsa) == 0) {
            g_ws_wsa_ready = TRUE;
        }
    }
}

static void ws_close_conn(void) {
    if (g_ws_sock != INVALID_SOCKET) {
        closesocket(g_ws_sock);
        g_ws_sock = INVALID_SOCKET;
    }
}

static BOOL ws_read_voice_config(int *out_port, char out_token[65]) {
    HANDLE file = CreateFileW(WS_VOICE_CONFIG_PATH, GENERIC_READ,
                              FILE_SHARE_READ | FILE_SHARE_WRITE,
                              NULL, OPEN_EXISTING, 0, NULL);
    if (file == INVALID_HANDLE_VALUE) return FALSE;

    char buf[4096];
    DWORD bytes = 0;
    BOOL ok = ReadFile(file, buf, sizeof(buf) - 1, &bytes, NULL);
    CloseHandle(file);
    if (!ok || bytes == 0) return FALSE;
    buf[bytes] = '\0';

    const char *en = strstr(buf, "\"enabled\"");
    if (!en) return FALSE;
    const char *colon = strchr(en + 9, ':');
    if (!colon) return FALSE;
    colon++;
    while (*colon == ' ' || *colon == '\t') colon++;
    if (strncmp(colon, "true", 4) != 0) return FALSE;

    const char *p = strstr(buf, "\"port\"");
    if (!p) return FALSE;
    colon = strchr(p + 6, ':');
    if (!colon) return FALSE;
    int port = atoi(colon + 1);
    if (port <= 0 || port >= 65536) return FALSE;

    const char *t = strstr(buf, "\"token\"");
    if (!t) return FALSE;
    colon = strchr(t + 7, ':');
    if (!colon) return FALSE;
    const char *q1 = strchr(colon + 1, '"');
    if (!q1) return FALSE;
    q1++;
    const char *q2 = strchr(q1, '"');
    if (!q2 || (size_t)(q2 - q1) != 64) return FALSE;

    memcpy(out_token, q1, 64);
    out_token[64] = '\0';
    *out_port = port;
    return TRUE;
}

static BOOL ws_send_all(SOCKET s, const char *data, int len) {
    int sent = 0;
    while (sent < len) {
        int n = send(s, data + sent, len - sent, 0);
        if (n <= 0) return FALSE;
        sent += n;
    }
    return TRUE;
}

static BOOL ws_recv_all(SOCKET s, char *data, int len) {
    int got = 0;
    while (got < len) {
        int n = recv(s, data + got, len - got, 0);
        if (n <= 0) return FALSE;
        got += n;
    }
    return TRUE;
}

static BOOL ws_send_frame(SOCKET s, const char *json, int len) {
    if (len <= 0 || len > WS_MAX_FRAME_BYTES) return FALSE;
    uint8_t hdr[4];
    hdr[0] = (uint8_t)((len >> 24) & 0xFF);
    hdr[1] = (uint8_t)((len >> 16) & 0xFF);
    hdr[2] = (uint8_t)((len >> 8) & 0xFF);
    hdr[3] = (uint8_t)(len & 0xFF);
    return ws_send_all(s, (const char *)hdr, 4) && ws_send_all(s, json, len);
}

static BOOL ws_recv_frame(SOCKET s, char *buf, int cap, int *out_len) {
    uint8_t hdr[4];
    if (!ws_recv_all(s, (char *)hdr, 4)) return FALSE;
    uint32_t len = ((uint32_t)hdr[0] << 24) | ((uint32_t)hdr[1] << 16) |
                   ((uint32_t)hdr[2] << 8) | (uint32_t)hdr[3];
    if (len == 0 || len >= (uint32_t)cap || len > WS_MAX_FRAME_BYTES) return FALSE;
    if (!ws_recv_all(s, buf, (int)len)) return FALSE;
    buf[len] = '\0';
    if (out_len) *out_len = (int)len;
    return TRUE;
}

static BOOL ws_ensure_connected(void) {
    int port = 0;
    char token[65] = {0};
    if (!ws_read_voice_config(&port, token)) {
        ws_close_conn();
        return FALSE;
    }

    if (g_ws_sock != INVALID_SOCKET && port == g_ws_port && strcmp(token, g_ws_token) == 0) {
        return TRUE;
    }

    ws_close_conn();
    ws_ensure_wsa();
    if (!g_ws_wsa_ready) return FALSE;

    SOCKET s = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
    if (s == INVALID_SOCKET) return FALSE;

    DWORD timeout_ms = 1500;
    setsockopt(s, SOL_SOCKET, SO_RCVTIMEO, (const char *)&timeout_ms, sizeof(timeout_ms));
    setsockopt(s, SOL_SOCKET, SO_SNDTIMEO, (const char *)&timeout_ms, sizeof(timeout_ms));
    BOOL nodelay = TRUE;
    setsockopt(s, IPPROTO_TCP, TCP_NODELAY, (const char *)&nodelay, sizeof(nodelay));

    struct sockaddr_in addr;
    memset(&addr, 0, sizeof(addr));
    addr.sin_family = AF_INET;
    addr.sin_port = htons((u_short)port);
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);

    if (connect(s, (struct sockaddr *)&addr, sizeof(addr)) != 0) {
        closesocket(s);
        return FALSE;
    }

    char hello[256];
    int hlen = snprintf(hello, sizeof(hello),
                        "{\"type\":\"hello\",\"version\":1,\"token\":\"%s\",\"client\":\"game\"}",
                        token);
    if (hlen <= 0 || !ws_send_frame(s, hello, hlen)) {
        closesocket(s);
        return FALSE;
    }

    char reply[512];
    int rlen = 0;
    if (!ws_recv_frame(s, reply, sizeof(reply), &rlen) || !strstr(reply, "\"ready\"")) {
        closesocket(s);
        return FALSE;
    }

    g_ws_sock = s;
    g_ws_port = port;
    memcpy(g_ws_token, token, 65);
    return TRUE;
}

static BOOL ws_send_json_with_retry(const char *json, int len) {
    for (int attempt = 0; attempt < 2; attempt++) {
        if (!ws_ensure_connected()) return FALSE;
        if (ws_send_frame(g_ws_sock, json, len)) return TRUE;
        ws_close_conn();
    }
    return FALSE;
}

static int ws_json_escape(const char *src, int src_len, char *dst, int dst_cap) {
    int j = 0;
    for (int i = 0; i < src_len && j + 7 < dst_cap; i++) {
        unsigned char c = (unsigned char)src[i];
        switch (c) {
            case '"':  dst[j++] = '\\'; dst[j++] = '"';  break;
            case '\\': dst[j++] = '\\'; dst[j++] = '\\'; break;
            case '\b': dst[j++] = '\\'; dst[j++] = 'b';  break;
            case '\f': dst[j++] = '\\'; dst[j++] = 'f';  break;
            case '\n': dst[j++] = '\\'; dst[j++] = 'n';  break;
            case '\r': dst[j++] = '\\'; dst[j++] = 'r';  break;
            case '\t': dst[j++] = '\\'; dst[j++] = 't';  break;
            default:
                if (c < 0x20) {
                    j += snprintf(dst + j, (size_t)(dst_cap - j), "\\u%04x", c);
                } else {
                    dst[j++] = (char)c;
                }
                break;
        }
    }
    dst[j] = '\0';
    return j;
}

static inline BOOL ws_is_available(void) {
    int port = 0;
    char token[65] = {0};
    return ws_read_voice_config(&port, token);
}

static inline BOOL ws_cancel(void) {
    const char *msg = "{\"type\":\"direct_cancel\"}";
    BOOL ok = FALSE;
    if (g_ws_lock_ready) EnterCriticalSection(&g_ws_lock);
    ok = ws_send_json_with_retry(msg, (int)strlen(msg));
    if (g_ws_lock_ready) LeaveCriticalSection(&g_ws_lock);
    return ok;
}

static inline BOOL ws_speak_utf8(const char *utf8, int payload_len, BOOL interrupt) {
    if (!utf8 || payload_len <= 0) return TRUE;
    if (payload_len > WS_MAX_TEXT_UTF8) payload_len = WS_MAX_TEXT_UTF8;

    int frame_cap = payload_len * 2 + 128;
    if (frame_cap > WS_MAX_FRAME_BYTES) frame_cap = WS_MAX_FRAME_BYTES;
    char *frame = (char *)malloc((size_t)frame_cap);
    if (!frame) return FALSE;

    const char *prefix = "{\"type\":\"direct_speak\",\"text\":\"";
    int plen = (int)strlen(prefix);
    memcpy(frame, prefix, (size_t)plen);
    int elen = ws_json_escape(utf8, payload_len, frame + plen, frame_cap - plen - 4);
    memcpy(frame + plen + elen, "\"}", 3);
    int total = plen + elen + 2;

    BOOL ok = FALSE;
    if (g_ws_lock_ready) EnterCriticalSection(&g_ws_lock);
    if (interrupt) {
        const char *cancel_msg = "{\"type\":\"direct_cancel\"}";
        ws_send_json_with_retry(cancel_msg, (int)strlen(cancel_msg));
    }
    ok = ws_send_json_with_retry(frame, total);
    if (g_ws_lock_ready) LeaveCriticalSection(&g_ws_lock);

    free(frame);
    return ok;
}

static inline BOOL ws_speak_w(const wchar_t *text, BOOL interrupt) {
    if (!text || !text[0]) return TRUE;
    int utf8_len = WideCharToMultiByte(CP_UTF8, 0, text, -1, NULL, 0, NULL, NULL);
    if (utf8_len <= 1) return TRUE;
    if (utf8_len > WS_MAX_TEXT_UTF8) utf8_len = WS_MAX_TEXT_UTF8;

    char *utf8 = (char *)malloc((size_t)utf8_len + 1);
    if (!utf8) return FALSE;
    int actual = WideCharToMultiByte(CP_UTF8, 0, text, -1, utf8, utf8_len, NULL, NULL);
    if (actual <= 1) {
        free(utf8);
        return TRUE;
    }
    BOOL ok = ws_speak_utf8(utf8, actual - 1, interrupt);
    free(utf8);
    return ok;
}

static inline BOOL ws_speak_a(const char *text, UINT codepage, BOOL interrupt) {
    if (!text || !text[0]) return TRUE;
    if (codepage == CP_UTF8) {
        return ws_speak_utf8(text, (int)strlen(text), interrupt);
    }
    int wlen = MultiByteToWideChar(codepage, 0, text, -1, NULL, 0);
    if (wlen <= 1) return TRUE;
    wchar_t *wide = (wchar_t *)malloc((size_t)wlen * sizeof(wchar_t));
    if (!wide) return FALSE;
    int actual = MultiByteToWideChar(codepage, 0, text, -1, wide, wlen);
    BOOL ok = (actual > 1) ? ws_speak_w(wide, interrupt) : TRUE;
    free(wide);
    return ok;
}

static inline void ws_init(HINSTANCE instance) {
    DisableThreadLibraryCalls(instance);
    InitializeCriticalSection(&g_ws_lock);
    g_ws_lock_ready = TRUE;
}

static inline void ws_cleanup(void) {
    if (g_ws_lock_ready) {
        EnterCriticalSection(&g_ws_lock);
        ws_close_conn();
        LeaveCriticalSection(&g_ws_lock);
        DeleteCriticalSection(&g_ws_lock);
        g_ws_lock_ready = FALSE;
    }
    if (g_ws_wsa_ready) {
        WSACleanup();
        g_ws_wsa_ready = FALSE;
    }
}

#endif /* WINLATOR_SPEECH_COMMON_H */
