/* SPDX-License-Identifier: MIT
 * Lightweight NVDA Controller Client v1/v2/v3 shim for Winlator/Wine.
 * Forwards game speech calls (nvdaController_speakText / cancelSpeech / speakSsml)
 * directly to the authenticated Android TTS host (NvdaAndroidSpeech) over 127.0.0.1.
 */
#include "winlator_speech_common.h"
#include <ctype.h>
#include <wctype.h>

#define RPC_UNAVAILABLE 1722UL

#ifndef ERROR_NOT_SUPPORTED
#define ERROR_NOT_SUPPORTED 50UL
#endif

#ifndef ERROR_INVALID_PARAMETER
#define ERROR_INVALID_PARAMETER 87UL
#endif

#define NVDA_STATUS_JSON_PATH L"C:\\winlator-nvda\\config\\winlator-status.json"
#define NVDA_PID_FILE_PATH    L"C:\\winlator-nvda\\nvda.pid"

typedef unsigned long (__stdcall *onSsmlMarkReachedFuncType)(const wchar_t *mark);

static ULONGLONG g_ws_speaking_until = 0ULL;
static volatile LONG g_speech_gen = 0;
static onSsmlMarkReachedFuncType g_mark_callback = NULL;

static BOOL shim_endpoint_ready(void) {
    if (!ws_is_available()) return FALSE;
    BOOL cb_open = FALSE;
    if (g_ws_lock_ready) EnterCriticalSection(&g_ws_lock);
    cb_open = ws_cb_is_open();
    if (g_ws_lock_ready) LeaveCriticalSection(&g_ws_lock);
    return !cb_open;
}

static void shim_note_speech_started(size_t wchar_count, BOOL interrupt) {
    ULONGLONG est_ms = 500ULL + (ULONGLONG)wchar_count * 70ULL;
    if (est_ms > 60000ULL) est_ms = 60000ULL;
    ULONGLONG now = GetTickCount64();

    if (g_ws_lock_ready) EnterCriticalSection(&g_ws_lock);
    if (interrupt || g_ws_speaking_until <= now) {
        g_ws_speaking_until = now + est_ms;
    } else {
        g_ws_speaking_until += est_ms;
        if (g_ws_speaking_until > now + 120000ULL) {
            g_ws_speaking_until = now + 120000ULL;
        }
    }
    if (g_ws_lock_ready) LeaveCriticalSection(&g_ws_lock);
}

static BOOL shim_send_wide_text(const wchar_t *text, size_t wlen, BOOL interrupt, LONG gen) {
    if (!text || wlen == 0) return TRUE;
    if (InterlockedCompareExchange(&g_speech_gen, 0, 0) != gen) return TRUE;

    int utf8_len = WideCharToMultiByte(CP_UTF8, 0, text, (int)wlen, NULL, 0, NULL, NULL);
    if (utf8_len <= 0) return TRUE;

    char *utf8 = (char *)malloc((size_t)utf8_len + 1);
    if (!utf8) return FALSE;

    int actual = WideCharToMultiByte(CP_UTF8, 0, text, (int)wlen, utf8, utf8_len, NULL, NULL);
    if (actual <= 0) {
        free(utf8);
        return TRUE;
    }
    utf8[actual] = '\0';

    int offset = 0;
    BOOL first_chunk = TRUE;
    BOOL ok = TRUE;
    while (offset < actual) {
        if (InterlockedCompareExchange(&g_speech_gen, 0, 0) != gen) {
            break;
        }
        int chunk_len = actual - offset;
        if (chunk_len > WS_MAX_TEXT_UTF8) {
            chunk_len = WS_MAX_TEXT_UTF8;
            while (chunk_len > 0 && (((unsigned char)utf8[offset + chunk_len]) & 0xC0) == 0x80) {
                chunk_len--;
            }
            if (chunk_len == 0) {
                chunk_len = WS_MAX_TEXT_UTF8;
            }
        }
        BOOL chunk_interrupt = (first_chunk && interrupt) ? TRUE : FALSE;
        if (!ws_speak_utf8_api(utf8 + offset, chunk_len, chunk_interrupt, "nvda")) {
            ok = FALSE;
            break;
        }
        if (InterlockedCompareExchange(&g_speech_gen, 0, 0) == gen) {
            shim_note_speech_started((size_t)chunk_len, chunk_interrupt);
        }
        offset += chunk_len;
        first_chunk = FALSE;
    }

    free(utf8);
    return ok;
}

static BOOL shim_is_pid_usable(DWORD pid) {
    if (pid == 0) return FALSE;
    HANDLE proc = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, FALSE, pid);
    if (proc) {
        DWORD exit_code = 0;
        BOOL ok = GetExitCodeProcess(proc, &exit_code);
        CloseHandle(proc);
        if (ok && exit_code != STILL_ACTIVE) {
            return FALSE;
        }
        return TRUE;
    }
    return TRUE;
}

static BOOL shim_read_pid_from_status_json(unsigned long *out_pid) {
    HANDLE file = CreateFileW(NVDA_STATUS_JSON_PATH, GENERIC_READ,
                              FILE_SHARE_READ | FILE_SHARE_WRITE,
                              NULL, OPEN_EXISTING, 0, NULL);
    if (file == INVALID_HANDLE_VALUE) return FALSE;

    char buf[4096];
    DWORD bytes = 0;
    BOOL ok = ReadFile(file, buf, sizeof(buf) - 1, &bytes, NULL);
    CloseHandle(file);
    if (!ok || bytes == 0) return FALSE;
    buf[bytes] = '\0';

    const char *cur = buf;
    while ((cur = strstr(cur, "\"pid\"")) != NULL) {
        const char *p = cur + 5;
        while (*p == ' ' || *p == '\t' || *p == '\r' || *p == '\n') p++;
        if (*p != ':') {
            cur += 5;
            continue;
        }
        p++;
        while (*p == ' ' || *p == '\t' || *p == '\r' || *p == '\n') p++;
        if (!isdigit((unsigned char)*p)) {
            return FALSE;
        }
        char *end = NULL;
        unsigned long val = strtoul(p, &end, 10);
        if (val == 0 || !end || end == p) return FALSE;
        if (*end != '\0' && *end != ',' && *end != '}' &&
            *end != ' ' && *end != '\t' && *end != '\r' && *end != '\n') {
            return FALSE;
        }
        if (!shim_is_pid_usable((DWORD)val)) return FALSE;
        *out_pid = val;
        return TRUE;
    }
    return FALSE;
}

static BOOL shim_read_pid_from_file(unsigned long *out_pid) {
    HANDLE file = CreateFileW(NVDA_PID_FILE_PATH, GENERIC_READ,
                              FILE_SHARE_READ | FILE_SHARE_WRITE,
                              NULL, OPEN_EXISTING, 0, NULL);
    if (file == INVALID_HANDLE_VALUE) return FALSE;

    char buf[64];
    DWORD bytes = 0;
    BOOL ok = ReadFile(file, buf, sizeof(buf) - 1, &bytes, NULL);
    CloseHandle(file);
    if (!ok || bytes == 0) return FALSE;
    buf[bytes] = '\0';

    const char *p = buf;
    while (*p == ' ' || *p == '\t' || *p == '\r' || *p == '\n') p++;
    if (!isdigit((unsigned char)*p)) return FALSE;

    char *end = NULL;
    unsigned long val = strtoul(p, &end, 10);
    if (val == 0 || !end || end == p) return FALSE;
    while (*end == ' ' || *end == '\t' || *end == '\r' || *end == '\n') end++;
    if (*end != '\0') return FALSE;
    if (!shim_is_pid_usable((DWORD)val)) return FALSE;

    *out_pid = val;
    return TRUE;
}

static size_t shim_decode_xml_entity(const wchar_t *src, size_t len, size_t pos,
                                     wchar_t *out, size_t *out_count) {
    *out_count = 0;
    if (pos >= len || src[pos] != L'&') return 0;

    size_t semi = pos + 1;
    while (semi < len && semi - pos <= 16 && src[semi] != L';') {
        if (src[semi] == L'<' || src[semi] == L'&' || iswspace(src[semi])) {
            return 0;
        }
        semi++;
    }
    if (semi >= len || src[semi] != L';') return 0;

    size_t ent_len = semi - (pos + 1);
    const wchar_t *ent = src + pos + 1;

    if (ent_len == 3 && wcsncmp(ent, L"amp", 3) == 0) {
        out[0] = L'&';
        *out_count = 1;
        return semi - pos + 1;
    }
    if (ent_len == 2 && wcsncmp(ent, L"lt", 2) == 0) {
        out[0] = L'<';
        *out_count = 1;
        return semi - pos + 1;
    }
    if (ent_len == 2 && wcsncmp(ent, L"gt", 2) == 0) {
        out[0] = L'>';
        *out_count = 1;
        return semi - pos + 1;
    }
    if (ent_len == 4 && wcsncmp(ent, L"quot", 4) == 0) {
        out[0] = L'"';
        *out_count = 1;
        return semi - pos + 1;
    }
    if (ent_len == 4 && wcsncmp(ent, L"apos", 4) == 0) {
        out[0] = L'\'';
        *out_count = 1;
        return semi - pos + 1;
    }
    if (ent_len >= 2 && ent[0] == L'#') {
        unsigned long cp = 0;
        size_t k = 1;
        if (ent[1] == L'x' || ent[1] == L'X') {
            k = 2;
            if (k >= ent_len) return 0;
            for (; k < ent_len; k++) {
                wchar_t c = ent[k];
                if (c >= L'0' && c <= L'9') cp = cp * 16UL + (unsigned long)(c - L'0');
                else if (c >= L'a' && c <= L'f') cp = cp * 16UL + (unsigned long)(c - L'a' + 10);
                else if (c >= L'A' && c <= L'F') cp = cp * 16UL + (unsigned long)(c - L'A' + 10);
                else return 0;
                if (cp > 0x10FFFFUL) return 0;
            }
        } else {
            for (; k < ent_len; k++) {
                wchar_t c = ent[k];
                if (c >= L'0' && c <= L'9') cp = cp * 10UL + (unsigned long)(c - L'0');
                else return 0;
                if (cp > 0x10FFFFUL) return 0;
            }
        }
        if (cp == 0 || (cp >= 0xD800UL && cp <= 0xDFFFUL)) return 0;
        if (cp <= 0xFFFFUL) {
            out[0] = (wchar_t)cp;
            *out_count = 1;
        } else {
            cp -= 0x10000UL;
            out[0] = (wchar_t)(0xD800UL + (cp >> 10));
            out[1] = (wchar_t)(0xDC00UL + (cp & 0x3FFUL));
            *out_count = 2;
        }
        return semi - pos + 1;
    }

    return 0;
}

static size_t shim_decode_xml_range(const wchar_t *src, size_t len, wchar_t *dst, size_t dst_cap) {
    size_t j = 0;
    for (size_t i = 0; i < len && j + 2 < dst_cap; ) {
        if (src[i] == L'&') {
            wchar_t decoded[2];
            size_t cnt = 0;
            size_t consumed = shim_decode_xml_entity(src, len, i, decoded, &cnt);
            if (consumed > 0 && cnt > 0) {
                for (size_t k = 0; k < cnt && j + 1 < dst_cap; k++) {
                    dst[j++] = decoded[k];
                }
                i += consumed;
                continue;
            }
        }
        dst[j++] = src[i++];
    }
    dst[j] = L'\0';
    return j;
}

static BOOL shim_extract_mark_name(const wchar_t *attrs, size_t attrs_len,
                                   wchar_t *out_name, size_t out_cap) {
    size_t i = 0;
    while (i < attrs_len) {
        while (i < attrs_len && iswspace(attrs[i])) i++;
        if (i >= attrs_len) break;

        size_t key_start = i;
        while (i < attrs_len && !iswspace(attrs[i]) && attrs[i] != L'=' &&
               attrs[i] != L'/' && attrs[i] != L'>') {
            i++;
        }
        size_t key_len = i - key_start;

        while (i < attrs_len && iswspace(attrs[i])) i++;
        if (i >= attrs_len || attrs[i] != L'=') {
            if (i < attrs_len) i++;
            continue;
        }
        i++;
        while (i < attrs_len && iswspace(attrs[i])) i++;
        if (i >= attrs_len) break;

        wchar_t quote = attrs[i];
        if (quote != L'"' && quote != L'\'') {
            while (i < attrs_len && !iswspace(attrs[i])) i++;
            continue;
        }
        i++;
        size_t val_start = i;
        while (i < attrs_len && attrs[i] != quote) i++;
        size_t val_len = i - val_start;
        if (i < attrs_len && attrs[i] == quote) i++;

        if (key_len == 4 && _wcsnicmp(attrs + key_start, L"name", 4) == 0) {
            shim_decode_xml_range(attrs + val_start, val_len, out_name, out_cap);
            return out_name[0] != L'\0';
        }
    }
    return FALSE;
}

static void shim_invoke_mark_callback(const wchar_t *mark_name, LONG gen) {
    if (!mark_name || !mark_name[0]) return;
    if (InterlockedCompareExchange(&g_speech_gen, 0, 0) != gen) return;

    onSsmlMarkReachedFuncType cb = NULL;
    if (g_ws_lock_ready) EnterCriticalSection(&g_ws_lock);
    cb = g_mark_callback;
    if (g_ws_lock_ready) LeaveCriticalSection(&g_ws_lock);

    if (cb && InterlockedCompareExchange(&g_speech_gen, 0, 0) == gen) {
        cb(mark_name);
    }
}

unsigned long __stdcall nvdaController_testIfRunning(void) {
    return shim_endpoint_ready() ? 0UL : RPC_UNAVAILABLE;
}

unsigned long __stdcall nvdaController_speakText(const wchar_t *text) {
    if (!text || !text[0]) return 0UL;
    if (!shim_endpoint_ready()) return RPC_UNAVAILABLE;
    LONG gen = InterlockedCompareExchange(&g_speech_gen, 0, 0);
    return shim_send_wide_text(text, wcslen(text), FALSE, gen) ? 0UL : RPC_UNAVAILABLE;
}

unsigned long __stdcall nvdaController_cancelSpeech(void) {
    InterlockedIncrement(&g_speech_gen);
    if (g_ws_lock_ready) EnterCriticalSection(&g_ws_lock);
    g_ws_speaking_until = 0ULL;
    if (g_ws_lock_ready) LeaveCriticalSection(&g_ws_lock);
    return ws_cancel() ? 0UL : RPC_UNAVAILABLE;
}

unsigned long __stdcall nvdaController_brailleMessage(const wchar_t *message) {
    (void)message;
    return ERROR_NOT_SUPPORTED;
}

unsigned long __stdcall nvdaController_speakSsml(const wchar_t *ssml, int symbolLevel, int priority, int asynchronous) {
    (void)asynchronous;
    if (!ssml) return ERROR_INVALID_PARAMETER;
    if (symbolLevel < -1) return ERROR_INVALID_PARAMETER;
    if (priority < 0 || priority > 2) return ERROR_INVALID_PARAMETER;
    if (!ssml[0]) return 0UL;
    if (!shim_endpoint_ready()) return RPC_UNAVAILABLE;

    size_t n = wcslen(ssml);
    wchar_t *seg = (wchar_t *)malloc((n + 2) * sizeof(wchar_t));
    if (!seg) return RPC_UNAVAILABLE;

    LONG gen = InterlockedCompareExchange(&g_speech_gen, 0, 0);
    BOOL first_segment = TRUE;
    BOOL interrupt_first = (priority == 2) ? TRUE : FALSE;
    size_t seg_len = 0;
    unsigned long rc = 0UL;

    for (size_t i = 0; i < n; ) {
        if (InterlockedCompareExchange(&g_speech_gen, 0, 0) != gen) {
            break;
        }

        if (ssml[i] == L'<') {
            if (i + 4 <= n && wcsncmp(ssml + i, L"<!--", 4) == 0) {
                const wchar_t *end = wcsstr(ssml + i + 4, L"-->");
                i = end ? (size_t)(end - ssml + 3) : n;
                continue;
            }
            if (i + 2 <= n && wcsncmp(ssml + i, L"<?", 2) == 0) {
                const wchar_t *end = wcsstr(ssml + i + 2, L"?>");
                i = end ? (size_t)(end - ssml + 2) : n;
                continue;
            }
            if (i + 9 <= n && wcsncmp(ssml + i, L"<![CDATA[", 9) == 0) {
                size_t cdata_start = i + 9;
                const wchar_t *end = wcsstr(ssml + cdata_start, L"]]>");
                size_t cdata_end = end ? (size_t)(end - ssml) : n;
                for (size_t k = cdata_start; k < cdata_end; k++) {
                    seg[seg_len++] = ssml[k];
                }
                i = end ? (cdata_end + 3) : n;
                continue;
            }

            size_t tag_start = i + 1;
            wchar_t quote = 0;
            size_t k = tag_start;
            while (k < n) {
                if (quote) {
                    if (ssml[k] == quote) quote = 0;
                } else {
                    if (ssml[k] == L'"' || ssml[k] == L'\'') quote = ssml[k];
                    else if (ssml[k] == L'>') break;
                }
                k++;
            }
            size_t tag_end = k;
            i = (k < n) ? (k + 1) : n;

            size_t p = tag_start;
            while (p < tag_end && iswspace(ssml[p])) p++;
            BOOL is_closing = FALSE;
            if (p < tag_end && ssml[p] == L'/') {
                is_closing = TRUE;
                p++;
                while (p < tag_end && iswspace(ssml[p])) p++;
            }

            size_t name_start = p;
            while (p < tag_end && !iswspace(ssml[p]) && ssml[p] != L'/') p++;
            size_t name_len = p - name_start;

            if (!is_closing && name_len == 4 && _wcsnicmp(ssml + name_start, L"mark", 4) == 0) {
                wchar_t mark_name[512];
                mark_name[0] = L'\0';
                if (shim_extract_mark_name(ssml + p, tag_end - p, mark_name, 512)) {
                    if (seg_len > 0) {
                        seg[seg_len] = L'\0';
                        BOOL intr = (first_segment && interrupt_first) ? TRUE : FALSE;
                        if (!shim_send_wide_text(seg, seg_len, intr, gen)) {
                            rc = RPC_UNAVAILABLE;
                            break;
                        }
                        first_segment = FALSE;
                        seg_len = 0;
                    }
                    shim_invoke_mark_callback(mark_name, gen);
                }
            } else if (!is_closing && name_len == 5 && _wcsnicmp(ssml + name_start, L"break", 5) == 0) {
                if (seg_len > 0 && !iswspace(seg[seg_len - 1])) {
                    seg[seg_len++] = L' ';
                }
            }
            continue;
        }

        if (ssml[i] == L'&') {
            wchar_t decoded[2];
            size_t cnt = 0;
            size_t consumed = shim_decode_xml_entity(ssml, n, i, decoded, &cnt);
            if (consumed > 0 && cnt > 0) {
                for (size_t k = 0; k < cnt; k++) {
                    seg[seg_len++] = decoded[k];
                }
                i += consumed;
                continue;
            }
        }

        seg[seg_len++] = ssml[i++];
    }

    if (rc == 0UL && seg_len > 0 && InterlockedCompareExchange(&g_speech_gen, 0, 0) == gen) {
        seg[seg_len] = L'\0';
        BOOL intr = (first_segment && interrupt_first) ? TRUE : FALSE;
        if (!shim_send_wide_text(seg, seg_len, intr, gen)) {
            rc = RPC_UNAVAILABLE;
        }
    }

    free(seg);
    return rc;
}

unsigned long __stdcall nvdaController_getProcessId(unsigned long *pid) {
    if (!pid) return ERROR_INVALID_PARAMETER;
    *pid = 0UL;

    unsigned long found = 0UL;
    if (shim_read_pid_from_status_json(&found)) {
        *pid = found;
        return 0UL;
    }
    if (shim_read_pid_from_file(&found)) {
        *pid = found;
        return 0UL;
    }
    return RPC_UNAVAILABLE;
}

unsigned long __stdcall nvdaController_setOnSsmlMarkReachedCallback(onSsmlMarkReachedFuncType callback) {
    if (g_ws_lock_ready) EnterCriticalSection(&g_ws_lock);
    g_mark_callback = callback;
    if (g_ws_lock_ready) LeaveCriticalSection(&g_ws_lock);
    return 0UL;
}

unsigned long __stdcall nvdaController_isSpeaking(void) {
    if (!shim_endpoint_ready()) return 0UL;
    ULONGLONG now = GetTickCount64();
    BOOL speaking = FALSE;
    if (g_ws_lock_ready) EnterCriticalSection(&g_ws_lock);
    if (g_ws_speaking_until > now) {
        speaking = TRUE;
    } else {
        g_ws_speaking_until = 0ULL;
    }
    if (g_ws_lock_ready) LeaveCriticalSection(&g_ws_lock);
    return speaking ? 1UL : 0UL;
}

BOOL WINAPI DllMain(HINSTANCE instance, DWORD reason, LPVOID reserved) {
    (void)reserved;
    if (reason == DLL_PROCESS_ATTACH) {
        ws_init(instance);
    } else if (reason == DLL_PROCESS_DETACH) {
        g_mark_callback = NULL;
        g_ws_speaking_until = 0ULL;
        ws_cleanup();
    }
    return TRUE;
}
