#ifndef WINLATOR_GAME_VOICES_H
#define WINLATOR_GAME_VOICES_H
#include "winlator_speech_common.h"

// Immutable for the lifetime of a loaded DLL. Old games retain string pointers
// and integer indices. Send the exact name, never a possibly reordered index.
#define WS_MAX_VOICES 128
typedef struct {
    char name[241],language[64];
    wchar_t wide_name[241],wide_language[64];
} WsGameVoice;
static WsGameVoice ws_voices[WS_MAX_VOICES];
static volatile LONG ws_catalog_size=0;

static inline BOOL ws_voice_field(SOCKET sock,char *bytes,int cap,wchar_t *wide) {
    uint32_t length=0;
    if(!ws_recv_all(sock,(char *)&length,4))return FALSE;
    length=ntohl(length);
    if(!length || length>=(uint32_t)cap || !ws_recv_all(sock,bytes,(int)length) ||
       memchr(bytes,0,length))return FALSE;
    bytes[length]=0;
    return MultiByteToWideChar(CP_UTF8,MB_ERR_INVALID_CHARS,bytes,-1,wide,cap)>0;
}
static inline int ws_voice_count(void) {
    LONG cached=InterlockedCompareExchange(&ws_catalog_size,0,0);
    if(cached)return (int)cached;
    int port=0;
    char token[65]={0};
    if(!ws_read_voice_config(&port,token))return 1;
    if(g_ws_lock_ready)EnterCriticalSection(&g_ws_lock);
    ws_ensure_wsa();
    BOOL ready=g_ws_wsa_ready;
    if(g_ws_lock_ready)LeaveCriticalSection(&g_ws_lock);
    if(!ready)return 1;
    SOCKET sock=ws_open_authenticated(port,token);
    if(sock==INVALID_SOCKET)return 1;
    const char query[]="{\"type\":\"direct_voices\"}";
    uint32_t count=0;
    WsGameVoice *list=NULL;
    if(!ws_send_frame(sock,query,sizeof(query)-1) || !ws_recv_all(sock,(char *)&count,4))goto done;
    count=ntohl(count);
    if(count<1 || count>WS_MAX_VOICES)goto done;
    list=(WsGameVoice *)calloc(count,sizeof(*list));
    if(!list)goto done;
    for(uint32_t i=0;i<count;i++) {
        if(!ws_voice_field(sock,list[i].name,241,list[i].wide_name) ||
           !ws_voice_field(sock,list[i].language,64,list[i].wide_language))goto done;
    }
    if(g_ws_lock_ready)EnterCriticalSection(&g_ws_lock);
    if(!ws_catalog_size) {
        memcpy(ws_voices,list,count*sizeof(*list));
        InterlockedExchange(&ws_catalog_size,(LONG)count);
    }
    if(g_ws_lock_ready)LeaveCriticalSection(&g_ws_lock);
done:
    free(list);
    closesocket(sock);
    cached=InterlockedCompareExchange(&ws_catalog_size,0,0);
    return cached?(int)cached:1;
}
static inline const WsGameVoice *ws_voice_at(int index) {
    static const WsGameVoice fallback={"Winlator Android TTS","und",L"Winlator Android TTS",L"und"};
    LONG count=InterlockedCompareExchange(&ws_catalog_size,0,0);
    if(index==0 && !count)return &fallback;
    return index>=0 && index<count?&ws_voices[index]:NULL;
}
static inline const char *ws_selected_voice(int index) {
    const WsGameVoice *v=ws_voice_at(index);
    return index>0 && v?v->name:NULL;
}
#endif
