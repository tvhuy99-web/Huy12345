#define WS_SOURCE "nvda_controller"
#include "winlator_speech_common.h"
#include <ctype.h>
#include "winlator_speech_xml.h"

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

static volatile LONG g_speech_gen = 0;
static onSsmlMarkReachedFuncType g_mark_callback = NULL;

static BOOL shim_endpoint_ready(void) {return ws_is_available();}

static BOOL shim_send_wide_text(const wchar_t *text,size_t wlen,BOOL interrupt,LONG gen,BOOL wait,int symbols,BOOL xml) {
    WsSpeechOptions options={-1,symbols,FALSE,FALSE,0,NULL,xml};
    if(!text || !wlen)return TRUE;
    for(size_t at=0;at<wlen;) {
        if(InterlockedCompareExchange(&g_speech_gen,0,0)!=gen)return FALSE;
        int count=(int)((wlen-at)>3000?3000:(wlen-at));
        if(at+(size_t)count<wlen && text[at+count-1]>=0xD800 && text[at+count-1]<=0xDBFF)count--;
        WsTicket ticket={0};
        if(g_ws_lock_ready)EnterCriticalSection(&g_ws_lock);
        BOOL valid=InterlockedCompareExchange(&g_speech_gen,0,0)==gen;
        BOOL sent=valid && ws_submit_wide_ex(text+at,count,at==0 && interrupt,"nvda",0,-1,-1,&ticket,&options);
        if(g_ws_lock_ready)LeaveCriticalSection(&g_ws_lock);
        if(!sent)return FALSE;
        if(wait && ws_wait_ticket(ticket,NULL,120000)!=WS_DONE)return FALSE;
        at+=(size_t)count;
    }
    return InterlockedCompareExchange(&g_speech_gen,0,0)==gen;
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
    LONG gen = InterlockedCompareExchange(&g_speech_gen, 0, 0);
    return shim_send_wide_text(text, wcslen(text), FALSE, gen, FALSE,-1,FALSE) ? 0UL : RPC_UNAVAILABLE;
}

unsigned long __stdcall nvdaController_cancelSpeech(void) {
    if (g_ws_lock_ready) EnterCriticalSection(&g_ws_lock);
    InterlockedIncrement(&g_speech_gen);
    BOOL ok=ws_cancel();
    if (g_ws_lock_ready) LeaveCriticalSection(&g_ws_lock);
    return ok ? 0UL : RPC_UNAVAILABLE;
}

unsigned long __stdcall nvdaController_brailleMessage(const wchar_t *message) {
    (void)message;
    return ERROR_NOT_SUPPORTED;
}

unsigned long __stdcall nvdaController_speakSsml(const wchar_t *ssml, int symbolLevel, int priority, int asynchronous) {
    BOOL wait=asynchronous?FALSE:TRUE;
    if (!ssml) return ERROR_INVALID_PARAMETER;
    if (symbolLevel < -1) return ERROR_INVALID_PARAMETER;
    if (priority < 0 || priority > 2) return ERROR_INVALID_PARAMETER;
    if (!ssml[0]) return 0UL;
    if (!shim_endpoint_ready()) return RPC_UNAVAILABLE;

    size_t n = wcslen(ssml);
    if(ws_rich_xml(ssml) && !wcsstr(ssml,L"<mark") && !wcsstr(ssml,L"<MARK")) {
        LONG generation=g_speech_gen;
        BOOL sent=shim_send_wide_text(ssml,n,priority==2,generation,wait,symbolLevel,TRUE);
        if(generation!=g_speech_gen)return ERROR_CANCELLED;
        return sent?0UL:RPC_UNAVAILABLE;
    }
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
                        if (!shim_send_wide_text(seg, seg_len, intr, gen, wait,symbolLevel,FALSE)) {
                            rc = RPC_UNAVAILABLE;
                            break;
                        }
                        first_segment = FALSE;
                        seg_len = 0;
                    }

                    if(wait)shim_invoke_mark_callback(mark_name, gen);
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
        if (!shim_send_wide_text(seg, seg_len, intr, gen, wait,symbolLevel,FALSE)) {
            rc = RPC_UNAVAILABLE;
        }
    }

    free(seg);
    if(InterlockedCompareExchange(&g_speech_gen,0,0)!=gen)return ERROR_CANCELLED;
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

unsigned long __stdcall nvdaController_isSpeaking(unsigned char *speaking) {
    if(!speaking)return ERROR_INVALID_PARAMETER;
    *speaking=0;
    WsState state=ws_owner_status(0);
    if(state!=WS_BUSY && state!=WS_IDLE)return RPC_UNAVAILABLE;
    *speaking=(state==WS_BUSY)?1:0;
    return 0UL;
}

BOOL WINAPI DllMain(HINSTANCE instance, DWORD reason, LPVOID reserved) {
    (void)reserved;
    if (reason == DLL_PROCESS_ATTACH) {
        ws_init(instance);
    } else if (reason == DLL_PROCESS_DETACH) {
        g_mark_callback = NULL;
        ws_cleanup();
    }
    return TRUE;
}
