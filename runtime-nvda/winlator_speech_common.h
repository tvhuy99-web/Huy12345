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
#include <wchar.h>

#define WS_VOICE_CONFIG_PATH L"C:\\winlator-nvda\\config\\winlator-android-voice.json"

#ifndef WS_SOURCE
#define WS_SOURCE "unknown"
#endif
#define WS_MAX_FRAME_BYTES   65536
#define WS_MAX_TEXT_UTF8     10000
#define WS_SOCKET_TIMEOUT_MS 250
#define WS_CB_THRESHOLD      2
#define WS_CB_COOLDOWN_MS    2000ULL

static CRITICAL_SECTION g_ws_lock;
static BOOL g_ws_lock_ready = FALSE;
static BOOL g_ws_wsa_ready = FALSE;
static SOCKET g_ws_sock = INVALID_SOCKET;
static int g_ws_port = 0;
static char g_ws_token[65] = {0};
static int g_ws_fail_count = 0;
static ULONGLONG g_ws_cb_open_until = 0;
static uint64_t g_ws_seq = 0;
static uint64_t g_ws_connection_generation = 0;
typedef enum {
    WS_UNKNOWN=0, WS_QUEUED, WS_SPEAKING, WS_DONE, WS_CANCELLED, WS_ERROR, WS_BUSY, WS_IDLE
} WsState;
typedef struct { uint64_t owner, seq, generation; } WsTicket;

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

static BOOL ws_cb_is_open(void) {
    if (g_ws_cb_open_until == 0) return FALSE;
    ULONGLONG now = GetTickCount64();
    if (now < g_ws_cb_open_until) {
        return TRUE;
    }
    g_ws_cb_open_until = 0;
    return FALSE;
}

static void ws_cb_record_success(void) {
    g_ws_fail_count = 0;
    g_ws_cb_open_until = 0;
}

static void ws_cb_record_failure(void) {
    g_ws_fail_count++;
    if (g_ws_fail_count >= WS_CB_THRESHOLD) {
        g_ws_cb_open_until = GetTickCount64() + WS_CB_COOLDOWN_MS;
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

static SOCKET ws_open_authenticated(int port, const char *token) {
    SOCKET s = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
    if (s == INVALID_SOCKET) return INVALID_SOCKET;

    DWORD timeout_ms = WS_SOCKET_TIMEOUT_MS;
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
        return INVALID_SOCKET;
    }

    char hello[256];
    int hlen = snprintf(hello, sizeof(hello),
                        "{\"type\":\"hello\",\"version\":1,\"token\":\"%s\",\"client\":\"game\",\"directProtocol\":2,\"api\":\"%s\",\"bits\":%u}",
                        token, WS_SOURCE, (unsigned)(sizeof(void *)*8));
    if (hlen <= 0 || hlen >= (int)sizeof(hello) || !ws_send_frame(s, hello, hlen)) {
        closesocket(s);
        return INVALID_SOCKET;
    }

    char reply[512];
    int rlen = 0;
    if (!ws_recv_frame(s, reply, sizeof(reply), &rlen) || !strstr(reply, "\"ready\"") || !strstr(reply, "\"directProtocol\":2")) {
        closesocket(s);
        return INVALID_SOCKET;
    }

    return s;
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

    SOCKET s = ws_open_authenticated(port,token);
    if (s == INVALID_SOCKET) return FALSE;
    g_ws_sock = s;
    ++g_ws_connection_generation;
    g_ws_port = port;
    memcpy(g_ws_token, token, 65);
    return TRUE;
}

static WsState ws_exchange_result(const char *json, BOOL connect_allowed,ULONG *skipped) {
    if (ws_cb_is_open()) return WS_UNKNOWN;
    if (connect_allowed && !ws_ensure_connected()) {
        ws_cb_record_failure(); return WS_UNKNOWN;
    }
    if (g_ws_sock == INVALID_SOCKET) return WS_UNKNOWN;
    char reply[512];
    if (!ws_send_frame(g_ws_sock, json, (int)strlen(json)) ||
        !ws_recv_frame(g_ws_sock, reply, sizeof(reply), NULL) ||
        !strstr(reply, "\"type\":\"direct_result\"")) {
        ws_close_conn(); ws_cb_record_failure(); return WS_UNKNOWN;
    }
    ws_cb_record_success();
    if(skipped) {
        const char *key=strstr(reply,"\"skipped\":");
        if(!key || key[10]<'0' || key[10]>'9')return WS_UNKNOWN;
        *skipped=strtoul(key+10,NULL,10);
    }
    if (strstr(reply, "\"status\":\"queued\"")) return WS_QUEUED;
    if (strstr(reply, "\"status\":\"speaking\"")) return WS_SPEAKING;
    if (strstr(reply, "\"status\":\"done\"")) return WS_DONE;
    if (strstr(reply, "\"status\":\"cancelled\"")) return WS_CANCELLED;
    if (strstr(reply, "\"status\":\"error\"")) return WS_ERROR;
    if (strstr(reply, "\"status\":\"busy\"")) return WS_BUSY;
    if (strstr(reply, "\"status\":\"idle\"")) return WS_IDLE;
    return WS_UNKNOWN;
}

static inline WsState ws_exchange_locked(const char *json,BOOL connect_allowed) {
    return ws_exchange_result(json,connect_allowed,NULL);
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

static inline WsState ws_owner_status(uint64_t owner) {
    char frame[128];
    snprintf(frame,sizeof(frame),"{\"type\":\"direct_status\",\"owner\":%llu,\"seq\":0}",(unsigned long long)owner);
    if (g_ws_lock_ready) EnterCriticalSection(&g_ws_lock);
    WsState result=ws_exchange_locked(frame,TRUE);
    if (g_ws_lock_ready) LeaveCriticalSection(&g_ws_lock);
    return result;
}
static inline BOOL ws_is_available(void) {
    WsState state=ws_owner_status(0);
    return state==WS_BUSY || state==WS_IDLE;
}
static inline BOOL ws_is_speaking(void) { return ws_owner_status(0)==WS_BUSY; }
static inline BOOL ws_cancel_owner(uint64_t owner) {
    char frame[128];
    snprintf(frame,sizeof(frame),"{\"type\":\"direct_cancel\",\"owner\":%llu}",(unsigned long long)owner);
    if (g_ws_lock_ready) EnterCriticalSection(&g_ws_lock);
    WsState result=ws_exchange_locked(frame,TRUE);
    if (g_ws_lock_ready) LeaveCriticalSection(&g_ws_lock);
    return result==WS_CANCELLED;
}
static inline BOOL ws_pause_owner(uint64_t owner, BOOL pause) {
    char frame[128];
    snprintf(frame,sizeof(frame),"{\"type\":\"%s\",\"owner\":%llu}",
             pause ? "direct_pause" : "direct_resume",(unsigned long long)owner);
    if (g_ws_lock_ready) EnterCriticalSection(&g_ws_lock);
    WsState result=ws_exchange_locked(frame,TRUE);
    if (g_ws_lock_ready) LeaveCriticalSection(&g_ws_lock);
    return result==WS_DONE;
}
static inline BOOL ws_cancel(void) {return ws_cancel_owner(0);}
static inline void ws_release_owner(uint64_t owner) {
    char frame[128];
    snprintf(frame,sizeof(frame),"{\"type\":\"direct_release\",\"owner\":%llu}",(unsigned long long)owner);
    if(g_ws_lock_ready)EnterCriticalSection(&g_ws_lock);
    if(g_ws_sock!=INVALID_SOCKET)(void)ws_exchange_locked(frame,FALSE);
    if(g_ws_lock_ready)LeaveCriticalSection(&g_ws_lock);
}

static inline WsState ws_ticket_status(WsTicket ticket) {
    char frame[160];
    snprintf(frame,sizeof(frame),"{\"type\":\"direct_status\",\"owner\":%llu,\"seq\":%llu}",
             (unsigned long long)ticket.owner,(unsigned long long)ticket.seq);
    if (g_ws_lock_ready) EnterCriticalSection(&g_ws_lock);
    WsState result=WS_UNKNOWN;
    if (ticket.generation==g_ws_connection_generation && g_ws_sock!=INVALID_SOCKET)
        result=ws_exchange_locked(frame,FALSE);
    if (g_ws_lock_ready) LeaveCriticalSection(&g_ws_lock);
    return result;
}

static inline WsState ws_wait_ticket(WsTicket ticket,HANDLE cancel_event,DWORD timeout_ms) {
    ULONGLONG start=GetTickCount64();
    for (;;) {
        if(cancel_event && WaitForSingleObject(cancel_event,0)==WAIT_OBJECT_0)return WS_CANCELLED;
        WsState state=ws_ticket_status(ticket);
        if(state!=WS_QUEUED && state!=WS_SPEAKING)return state;
        if(GetTickCount64()-start>=timeout_ms)return WS_ERROR;
        if(cancel_event) {
            if(WaitForSingleObject(cancel_event,30)==WAIT_OBJECT_0)return WS_CANCELLED;
        } else Sleep(30);
    }
}

typedef struct {
    int pitch, symbols; // -1 leaves the Android settings unchanged
    BOOL spell, descriptions;
    LONG delay_ms;
    const char *voice;
    BOOL xml;
} WsSpeechOptions;

static inline int ws_voice_json(char *frame,int cap,const char *voice) {
    if(!voice || !*voice)return 0;
    int length=(int)strlen(voice);
    if(length>240 || cap<length*6+16)return -1;
    memcpy(frame,"\"voice\":\"",9);
    int n=ws_json_escape(voice,length,frame+9,cap-12);
    memcpy(frame+9+n,"\",",3);
    return 11+n;
}

static inline BOOL ws_submit_utf8_ex(const char *utf8,int len,BOOL interrupt,const char *api,
                                   uint64_t owner,int rate,int volume,WsTicket *ticket,const WsSpeechOptions *options) {
    if (!utf8 || len<=0 || len>WS_MAX_TEXT_UTF8) return FALSE;
    int cap=len*6+512+(options && options->voice?1500:0);
    char *frame=(char *)malloc((size_t)cap);
    if(!frame)return FALSE;
    if(g_ws_lock_ready)EnterCriticalSection(&g_ws_lock);
    uint64_t seq=++g_ws_seq;
    int plen=snprintf(frame,(size_t)cap,
        "{\"type\":\"direct_speak\",\"owner\":%llu,\"seq\":%llu,\"interrupt\":%s,\"api\":\"%s\",",
        (unsigned long long)owner,(unsigned long long)seq,interrupt?"true":"false",api?api:"shim");
    if(plen>0 && rate>=0)plen+=snprintf(frame+plen,(size_t)(cap-plen),"\"rate\":%d,",rate);
    if(plen>0 && volume>=0)plen+=snprintf(frame+plen,(size_t)(cap-plen),"\"volume\":%d,",volume);
    if (options && plen>0 && plen+128<cap) {
        if(options->xml)plen+=snprintf(frame+plen,(size_t)(cap-plen),"\"xml\":true,");
        int voice_len=ws_voice_json(frame+plen,cap-plen,options->voice);
        if(voice_len<0) {
            if(g_ws_lock_ready)LeaveCriticalSection(&g_ws_lock);
            free(frame);
            return FALSE;
        }
        plen+=voice_len;
        if (options->delay_ms>0) plen+=snprintf(frame+plen,(size_t)(cap-plen),"\"delayMs\":%ld,",options->delay_ms);
        if (options->pitch>=0) plen+=snprintf(frame+plen,(size_t)(cap-plen),"\"pitch\":%d,",options->pitch);
        if (options->symbols>=0) plen+=snprintf(frame+plen,(size_t)(cap-plen),"\"symbols\":%d,",options->symbols);
        if (options->spell) plen+=snprintf(frame+plen,(size_t)(cap-plen),
            "\"spell\":true,\"descriptions\":%s,",options->descriptions?"true":"false");
    }
    WsState result=WS_UNKNOWN;
    if(plen>0 && plen+16<cap) {
        memcpy(frame+plen,"\"text\":\"",8);plen+=8;
        int escaped=ws_json_escape(utf8,len,frame+plen,cap-plen-4);
        memcpy(frame+plen+escaped,"\"}",3);
        result=ws_exchange_locked(frame,TRUE);
    }
    BOOL ok=(result==WS_QUEUED || result==WS_SPEAKING || result==WS_DONE);
    if(ok && ticket) {
        ticket->owner=owner;ticket->seq=seq;ticket->generation=g_ws_connection_generation;
    }
    if(g_ws_lock_ready)LeaveCriticalSection(&g_ws_lock);
    free(frame);
    return ok;
}
static inline BOOL ws_submit_wide_ex(const wchar_t *text,int count,BOOL interrupt,const char *api,
                                  uint64_t owner,int rate,int volume,WsTicket *ticket,const WsSpeechOptions *options) {
    if(!text || count<=0)return FALSE;
    int len=WideCharToMultiByte(CP_UTF8,WC_ERR_INVALID_CHARS,text,count,NULL,0,NULL,NULL);
    if(len<=0 || len>WS_MAX_TEXT_UTF8)return FALSE;
    char *utf8=(char *)malloc((size_t)len);
    if(!utf8)return FALSE;
    int actual=WideCharToMultiByte(CP_UTF8,WC_ERR_INVALID_CHARS,text,count,utf8,len,NULL,NULL);
    BOOL ok=actual==len && ws_submit_utf8_ex(utf8,len,interrupt,api,owner,rate,volume,ticket,options);
    free(utf8);
    return ok;
}
static inline BOOL ws_submit_wide(const wchar_t *text,int count,BOOL interrupt,const char *api,
                                  uint64_t owner,int rate,int volume,WsTicket *ticket) {
    return ws_submit_wide_ex(text,count,interrupt,api,owner,rate,volume,ticket,NULL);
}

static inline BOOL ws_speak_w_ex(const wchar_t *text,BOOL interrupt,uint64_t owner,int rate,int volume,
                                 const WsSpeechOptions *options) {
    if(!text)return FALSE;
    if(!text[0])return !interrupt || ws_cancel_owner(owner);
    WsSpeechOptions current={-1,-1,FALSE,FALSE,0,NULL,FALSE};
    if(options)current=*options;
    size_t total=wcslen(text);
    BOOL ok=TRUE;
    if(g_ws_lock_ready)EnterCriticalSection(&g_ws_lock);
    for(size_t at=0;at<total;) {
        int n=(int)((total-at)>3000?3000:(total-at));
        if(at+(size_t)n<total && text[at+n-1]>=0xD800 && text[at+n-1]<=0xDBFF)n--;
        if(!ws_submit_wide_ex(text+at,n,at==0 && interrupt,WS_SOURCE,owner,rate,volume,NULL,&current)) {
            ok=FALSE;
            break;
        }
        current.delay_ms=0;
        at+=(size_t)n;
    }
    if(g_ws_lock_ready)LeaveCriticalSection(&g_ws_lock);
    return ok;
}
static inline BOOL ws_speak_w(const wchar_t *text,BOOL interrupt) {
    return ws_speak_w_ex(text,interrupt,0,-1,-1,NULL);
}
static inline wchar_t *ws_to_wide(const char *text,UINT codepage) {
    if(!text)return NULL;
    DWORD flags=codepage==CP_UTF8?MB_ERR_INVALID_CHARS:0;
    int count=MultiByteToWideChar(codepage,flags,text,-1,NULL,0);
    if(count<=0)return NULL;
    wchar_t *wide=(wchar_t *)malloc((size_t)count*sizeof(wchar_t));
    if(!wide)return NULL;
    if(MultiByteToWideChar(codepage,flags,text,-1,wide,count)!=count) {
        free(wide);
        return NULL;
    }
    return wide;
}
static inline BOOL ws_speak_a(const char *text, UINT codepage, BOOL interrupt) {
    wchar_t *wide=ws_to_wide(text,codepage);
    if(!wide)return FALSE;
    BOOL ok=ws_speak_w(wide,interrupt);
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
        g_ws_fail_count = 0;
        g_ws_cb_open_until = 0;
        g_ws_seq = 0;
        LeaveCriticalSection(&g_ws_lock);
        DeleteCriticalSection(&g_ws_lock);
        g_ws_lock_ready = FALSE;
    }
    if (g_ws_wsa_ready) {
        WSACleanup();
        g_ws_wsa_ready = FALSE;
    }
}

#endif
