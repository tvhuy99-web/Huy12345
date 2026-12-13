#define WS_SOURCE "sral"
#include "winlator_speech_common.h"
#include <stdbool.h>
#include "winlator_speech_xml.h"

enum {
    SRAL_ENGINE_NONE = 0,
    SRAL_ENGINE_NVDA = 1 << 1,
    SRAL_ENGINE_JAWS = 1 << 2,
    SRAL_ENGINE_ZDSR = 1 << 3,
    SRAL_ENGINE_NARRATOR = 1 << 4,
    SRAL_ENGINE_UIA = 1 << 5,
    SRAL_ENGINE_SAPI = 1 << 6
};

typedef enum {
    SRAL_ENGINE_CATEGORY_UNKNOWN = 0,
    SRAL_ENGINE_CATEGORY_SCREEN_READER = 1,
    SRAL_ENGINE_CATEGORY_TEXT_TO_SPEECH_ENGINE = 2,
    SRAL_ENGINE_CATEGORY_ACCESSIBILITY_PROVIDER = 3
} SRAL_EngineCategory;

enum {
    SRAL_SUPPORTS_SPEECH = 1 << 1,
    SRAL_SUPPORTS_BRAILLE = 1 << 2,
    SRAL_SUPPORTS_SPEECH_RATE = 1 << 3,
    SRAL_SUPPORTS_SPEECH_VOLUME = 1 << 4,
    SRAL_SUPPORTS_SELECT_VOICE = 1 << 5,
    SRAL_SUPPORTS_PAUSE_SPEECH = 1 << 6,
    SRAL_SUPPORTS_SSML = 1 << 7,
    SRAL_SUPPORTS_SPEAK_TO_MEMORY = 1 << 8,
    SRAL_SUPPORTS_SPELLING = 1 << 9
};

enum {
    SRAL_PARAM_SPEECH_RATE = 0,
    SRAL_PARAM_SPEECH_VOLUME = 1,
    SRAL_PARAM_VOICE_INDEX = 2,
    SRAL_PARAM_VOICE_PROPERTIES = 3,
    SRAL_PARAM_VOICE_COUNT = 4,
    SRAL_PARAM_SYMBOL_LEVEL = 5,
    SRAL_PARAM_SAPI_TRIM_THRESHOLD = 6,
    SRAL_PARAM_ENABLE_SPELLING = 7,
    SRAL_PARAM_USE_CHARACTER_DESCRIPTIONS = 8,
    SRAL_PARAM_NVDA_IS_CONTROL_EX = 9
};

typedef struct {
    int index;
    const char *name;
    const char *language;
    const char *gender;
    const char *vendor;
} SRAL_VoiceInfo;

static volatile LONG g_sral_initialized = 0;
static volatile LONG g_sral_exclude = 0;
static volatile LONG g_sral_delay_ms = 0;
typedef struct {
    int engine;
    volatile LONG rate,volume,spelling,descriptions,symbols;
} SralStream;

static SralStream streams[]={
    {SRAL_ENGINE_NVDA,-1,-1,0,0,-1},
    {SRAL_ENGINE_SAPI,-1,-1,0,0,-1},
    {SRAL_ENGINE_UIA,-1,-1,0,0,-1}
};
#define SRAL_AVAILABLE (SRAL_ENGINE_NVDA|SRAL_ENGINE_SAPI|SRAL_ENGINE_UIA)

// Exclusion applies only to auto-selection. Named Ex calls remain usable.
static SralStream *sral_stream(int engine) {
    if(!g_sral_initialized)return NULL;
    int exclude=g_sral_exclude;
    for(size_t i=0;i<sizeof(streams)/sizeof(streams[0]);i++) {
        if(engine ? streams[i].engine==engine : !(streams[i].engine & exclude))return &streams[i];
    }
    return NULL;
}

static int sral_pick_engine(void) {
    SralStream *stream=sral_stream(0);
    return stream && ws_is_available()?stream->engine:SRAL_ENGINE_NONE;
}

static bool sral_speak_utf8(int engine,const char *text,bool interrupt,bool xml) {
    SralStream *stream=sral_stream(engine);
    if(!stream || !text)return false;
    wchar_t *wide=ws_to_wide(text,CP_UTF8);
    if(!wide)return false;
    if(xml) {
        wchar_t *plain=ws_xml_text(wide);
        free(wide);
        if(!plain)return false;
        wide=plain;
    }
    WsSpeechOptions options={-1,stream->symbols,stream->spelling,stream->descriptions,
                             InterlockedExchange(&g_sral_delay_ms,0)};
    BOOL ok=ws_speak_w_ex(wide,interrupt,stream->engine,stream->rate,stream->volume,&options);
    free(wide);
    return ok!=FALSE;
}

void * __cdecl SRAL_malloc(size_t size) {
    return malloc(size);
}

void __cdecl SRAL_free(void *memory) {
    free(memory);
}

bool __cdecl SRAL_Initialize(int engines_exclude) {
    InterlockedExchange(&g_sral_exclude, engines_exclude);
    InterlockedExchange(&g_sral_initialized, 1);
    return true;
}

void __cdecl SRAL_Uninitialize(void) {
    if (InterlockedCompareExchange(&g_sral_initialized, 0, 1) == 1) {
        InterlockedExchange(&g_sral_delay_ms,0);
        for(size_t i=0;i<sizeof(streams)/sizeof(streams[0]);i++) {
            ws_release_owner(streams[i].engine);
            streams[i].rate=streams[i].volume=streams[i].symbols=-1;
            streams[i].spelling=streams[i].descriptions=0;
        }
    }
}

bool __cdecl SRAL_IsInitialized(void) {
    return InterlockedCompareExchange(&g_sral_initialized, 0, 0) != 0;
}

bool __cdecl SRAL_Speak(const char *text, bool interrupt) {
    return sral_speak_utf8(0,text,interrupt,false);
}

static void *sral_render(int engine,const char *text, uint64_t *buffer_size, int *channels, int *sample_rate, int *bits_per_sample) {
    if (buffer_size) *buffer_size = 0;
    if (channels) *channels = 0;
    if (sample_rate) *sample_rate = 0;
    if (bits_per_sample) *bits_per_sample = 0;
    SralStream *stream=sral_stream(engine);
    if (!stream || !text || !*text || !buffer_size) return NULL;
    size_t len=strlen(text);
    if (len>WS_MAX_TEXT_UTF8) return NULL;
    int port=0;
    char token[65]={0};
    if (!ws_read_voice_config(&port,token)) return NULL;
    if (g_ws_lock_ready) EnterCriticalSection(&g_ws_lock);
    ws_ensure_wsa();
    BOOL ready=g_ws_wsa_ready;
    if (g_ws_lock_ready) LeaveCriticalSection(&g_ws_lock);
    if (!ready) return NULL;

    // Independent connection so a synchronous render never stalls stop or live speech.
    SOCKET sock=ws_open_authenticated(port,token);
    if (sock==INVALID_SOCKET) return NULL;
    DWORD timeout=15000;
    setsockopt(sock,SOL_SOCKET,SO_RCVTIMEO,(const char *)&timeout,sizeof(timeout));
    int cap=(int)len*6+256;
    char *frame=(char *)malloc((size_t)cap);
    char *pcm=NULL;
    if (!frame) goto done;
    int volume=stream->volume;
    int prefix=snprintf(frame,(size_t)cap,
        "{\"type\":\"direct_pcm\",\"rate\":%d,\"symbols\":%d,"
        "\"spell\":%s,\"descriptions\":%s,\"text\":\"",
        (int)stream->rate,(int)stream->symbols,
        stream->spelling?"true":"false",stream->descriptions?"true":"false");
    if(prefix<=0 || prefix+4>=cap)goto done;
    int escaped=ws_json_escape(text,(int)len,frame+prefix,cap-prefix-4);
    memcpy(frame+prefix+escaped,"\"}",3);
    if (!ws_send_frame(sock,frame,prefix+escaped+2)) goto done;
    uint32_t header[4];
    if (!ws_recv_all(sock,(char *)header,sizeof(header))) goto done;
    uint32_t size=ntohl(header[0]),hz=ntohl(header[1]),ch=ntohl(header[2]),bits=ntohl(header[3]);
    if (!size || size>8388608 || hz<8000 || hz>192000 || ch<1 || ch>2 ||
        (bits!=8 && bits!=16) || size%(ch*(bits/8))) goto done;
    pcm=(char *)SRAL_malloc(size);
    if (!pcm || !ws_recv_all(sock,pcm,(int)size)) {
        SRAL_free(pcm);
        pcm=NULL;
        goto done;
    }
    // PCM is returned to the game mixer. Apply only an explicit game gain.
    if(volume>=0 && volume<100) {
        if(bits==16) {
            int16_t *samples=(int16_t *)pcm;
            for(uint32_t i=0;i<size/2;i++)samples[i]=(int16_t)(samples[i]*volume/100);
        } else {
            unsigned char *samples=(unsigned char *)pcm;
            for(uint32_t i=0;i<size;i++)samples[i]=(unsigned char)(128+(samples[i]-128)*volume/100);
        }
    }
    *buffer_size=size;
    if (channels) *channels=(int)ch;
    if (sample_rate) *sample_rate=(int)hz;
    if (bits_per_sample) *bits_per_sample=(int)bits;
done:
    free(frame);
    closesocket(sock);
    return pcm;
}

void * __cdecl SRAL_SpeakToMemory(const char *text,uint64_t *size,int *channels,int *rate,int *bits) {
    return sral_render(0,text,size,channels,rate,bits);
}

bool __cdecl SRAL_SpeakSsml(const char *ssml, bool interrupt) {
    return sral_speak_utf8(0,ssml,interrupt,true);
}

bool __cdecl SRAL_Braille(const char *text) {
    (void)text;
    return false;
}

bool __cdecl SRAL_Output(const char *text, bool interrupt) {
    return SRAL_Speak(text, interrupt);
}

bool __cdecl SRAL_StopSpeechEx(int engine) {
    SralStream *stream=sral_stream(engine);
    return stream && ws_cancel_owner(stream->engine);
}
bool __cdecl SRAL_PauseSpeechEx(int engine) {
    SralStream *stream=sral_stream(engine);
    return stream && ws_pause_owner(stream->engine,TRUE);
}
bool __cdecl SRAL_ResumeSpeechEx(int engine) {
    SralStream *stream=sral_stream(engine);
    return stream && ws_pause_owner(stream->engine,FALSE);
}
bool __cdecl SRAL_IsSpeakingEx(int engine) {
    SralStream *stream=sral_stream(engine);
    return stream && ws_owner_status(stream->engine)==WS_BUSY;
}
bool __cdecl SRAL_StopSpeech(void) { return SRAL_StopSpeechEx(0); }
bool __cdecl SRAL_PauseSpeech(void) { return SRAL_PauseSpeechEx(0); }
bool __cdecl SRAL_ResumeSpeech(void) { return SRAL_ResumeSpeechEx(0); }
bool __cdecl SRAL_IsSpeaking(void) { return SRAL_IsSpeakingEx(0); }

int __cdecl SRAL_GetCurrentEngine(void) {
    return sral_pick_engine();
}

int __cdecl SRAL_GetEngineFeatures(int engine) {
    if(!sral_stream(engine))return 0;
    return SRAL_SUPPORTS_SPEECH | SRAL_SUPPORTS_PAUSE_SPEECH | SRAL_SUPPORTS_SPEECH_RATE |
           SRAL_SUPPORTS_SPEECH_VOLUME | SRAL_SUPPORTS_SSML | SRAL_SUPPORTS_SPELLING |
           SRAL_SUPPORTS_SPEAK_TO_MEMORY;
}

bool __cdecl SRAL_SetEngineParameter(int engine, int param, const void *value) {
    SralStream *stream=sral_stream(engine);
    if (!stream || !value) return false;
    switch (param) {
        case SRAL_PARAM_SPEECH_RATE: {
            int v = *(const int *)value;
            if (v < 0) v = 0;
            if (v > 100) v = 100;
            InterlockedExchange(&stream->rate, v);
            return true;
        }
        case SRAL_PARAM_SPEECH_VOLUME: {
            int v = *(const int *)value;
            if (v < 0) v = 0;
            if (v > 100) v = 100;
            InterlockedExchange(&stream->volume, v);
            return true;
        }
        case SRAL_PARAM_VOICE_INDEX:
            return (*(const int *)value) == 0;
        case SRAL_PARAM_SYMBOL_LEVEL:
            InterlockedExchange(&stream->symbols, *(const int *)value);
            return true;
        case SRAL_PARAM_ENABLE_SPELLING:
            InterlockedExchange(&stream->spelling, *(const int *)value ? 1 : 0);
            return true;
        case SRAL_PARAM_USE_CHARACTER_DESCRIPTIONS:
            InterlockedExchange(&stream->descriptions, *(const int *)value ? 1 : 0);
            return true;
        default:
            return false;
    }
}

bool __cdecl SRAL_GetEngineParameter(int engine, int param, void *value) {
    SralStream *stream=sral_stream(engine);
    if (!stream || !value) return false;
    switch (param) {
        case SRAL_PARAM_SPEECH_RATE:
            *(int *)value = (int)InterlockedCompareExchange(&stream->rate, 0, 0);
            if (*(int *)value<0) *(int *)value=50;
            return true;
        case SRAL_PARAM_SPEECH_VOLUME:
            *(int *)value = (int)InterlockedCompareExchange(&stream->volume, 0, 0);
            if (*(int *)value<0) *(int *)value=100;
            return true;
        case SRAL_PARAM_VOICE_INDEX:
            *(int *)value = 0;
            return true;
        case SRAL_PARAM_VOICE_COUNT:
            *(int *)value = 1;
            return true;
        case SRAL_PARAM_VOICE_PROPERTIES: {
            SRAL_VoiceInfo *info = (SRAL_VoiceInfo *)SRAL_malloc(sizeof(SRAL_VoiceInfo));
            if (!info) return false;
            info->index = 0;
            info->name = "Winlator Android TTS";
            info->language = "vi-VN";
            info->gender = "neutral";
            info->vendor = "Winlator";
            *(SRAL_VoiceInfo **)value = info;
            return true;
        }
        case SRAL_PARAM_SYMBOL_LEVEL:
            *(int *)value = (int)InterlockedCompareExchange(&stream->symbols, 0, 0);
            if (*(int *)value<0) *(int *)value=100;
            return true;
        case SRAL_PARAM_ENABLE_SPELLING:
            *(int *)value = (int)InterlockedCompareExchange(&stream->spelling, 0, 0);
            return true;
        case SRAL_PARAM_USE_CHARACTER_DESCRIPTIONS:
            *(int *)value = (int)InterlockedCompareExchange(&stream->descriptions, 0, 0);
            return true;
        case SRAL_PARAM_NVDA_IS_CONTROL_EX:
            *(int *)value = stream->engine==SRAL_ENGINE_NVDA;
            return true;
        default:
            return false;
    }
}

bool __cdecl SRAL_SpeakEx(int engine, const char *text, bool interrupt) {
    return sral_speak_utf8(engine,text,interrupt,false);
}

void * __cdecl SRAL_SpeakToMemoryEx(int engine, const char *text, uint64_t *buffer_size, int *channels, int *sample_rate, int *bits_per_sample) {
    return sral_render(engine,text, buffer_size, channels, sample_rate, bits_per_sample);
}

bool __cdecl SRAL_SpeakSsmlEx(int engine, const char *ssml, bool interrupt) {
    return sral_speak_utf8(engine,ssml,interrupt,true);
}

bool __cdecl SRAL_BrailleEx(int engine, const char *text) {
    (void)engine;
    return SRAL_Braille(text);
}

bool __cdecl SRAL_OutputEx(int engine, const char *text, bool interrupt) {
    return SRAL_SpeakEx(engine, text, interrupt);
}

void __cdecl SRAL_Delay(int time) {
    InterlockedExchange(&g_sral_delay_ms, time > 0 ? time : 0);
}

bool __cdecl SRAL_RegisterKeyboardHooks(void) {
    return false;
}

void __cdecl SRAL_UnregisterKeyboardHooks(void) {
}

int __cdecl SRAL_GetAvailableEngines(void) {
    if (!SRAL_IsInitialized()) return SRAL_ENGINE_NONE;
    return SRAL_AVAILABLE;
}

int __cdecl SRAL_GetActiveEngines(void) {
    if (!SRAL_IsInitialized() || !ws_is_available()) return SRAL_ENGINE_NONE;
    return SRAL_AVAILABLE;
}

SRAL_EngineCategory __cdecl SRAL_GetEngineCategory(int engine) {
    SralStream *stream=sral_stream(engine);
    if (!stream) return SRAL_ENGINE_CATEGORY_UNKNOWN;
    switch (stream->engine) {
        case SRAL_ENGINE_NVDA:
        case SRAL_ENGINE_JAWS:
        case SRAL_ENGINE_ZDSR:
        case SRAL_ENGINE_NARRATOR:
            return SRAL_ENGINE_CATEGORY_SCREEN_READER;
        case SRAL_ENGINE_SAPI:
            return SRAL_ENGINE_CATEGORY_TEXT_TO_SPEECH_ENGINE;
        case SRAL_ENGINE_UIA:
            return SRAL_ENGINE_CATEGORY_ACCESSIBILITY_PROVIDER;
        default:
            return SRAL_ENGINE_CATEGORY_UNKNOWN;
    }
}

int __cdecl SRAL_GetTTSEngines(void) {
    if (!SRAL_IsInitialized()) return 0;
    return SRAL_GetAvailableEngines() & SRAL_ENGINE_SAPI;
}

int __cdecl SRAL_GetAssistiveTechEngines(void) {
    if (!SRAL_IsInitialized()) return 0;
    return SRAL_GetAvailableEngines() & (SRAL_ENGINE_NVDA | SRAL_ENGINE_UIA);
}

const char * __cdecl SRAL_GetEngineName(int engine) {
    if (engine == 0) engine = sral_pick_engine();
    switch (engine) {
        case SRAL_ENGINE_NVDA: return "NVDA";
        case SRAL_ENGINE_JAWS: return "JAWS";
        case SRAL_ENGINE_ZDSR: return "ZDSR";
        case SRAL_ENGINE_NARRATOR: return "Narrator";
        case SRAL_ENGINE_UIA: return "UIA";
        case SRAL_ENGINE_SAPI: return "SAPI";
        default: return "None";
    }
}

bool __cdecl SRAL_SetEnginesExclude(int engines_exclude) {
    if (!SRAL_IsInitialized()) return false;
    InterlockedExchange(&g_sral_exclude, engines_exclude);
    return true;
}

int __cdecl SRAL_GetEnginesExclude(void) {
    if (!SRAL_IsInitialized()) return -1;
    return (int)InterlockedCompareExchange(&g_sral_exclude, 0, 0);
}

BOOL WINAPI DllMain(HINSTANCE instance, DWORD reason, LPVOID reserved) {
    (void)reserved;
    if (reason == DLL_PROCESS_ATTACH) {
        ws_init(instance);
    } else if (reason == DLL_PROCESS_DETACH) {
        InterlockedExchange(&g_sral_initialized, 0);
        ws_cleanup();
    }
    return TRUE;
}
