#define WS_SOURCE "sral"
#include "winlator_speech_common.h"
#include <stdbool.h>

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
static volatile LONG g_sral_rate = 50;
static volatile LONG g_sral_volume = 100;
static volatile LONG g_sral_delay_ms = 0;
static volatile LONG g_sral_spelling = 0;
static volatile LONG g_sral_char_desc = 0;
static volatile LONG g_sral_symbol_level = 100;

static int sral_pick_engine(void) {
    if (!InterlockedCompareExchange(&g_sral_initialized, 0, 0)) return SRAL_ENGINE_NONE;
    if (!ws_is_available()) return SRAL_ENGINE_NONE;
    int excl = (int)InterlockedCompareExchange(&g_sral_exclude, 0, 0);
    if (!(excl & SRAL_ENGINE_NVDA)) return SRAL_ENGINE_NVDA;
    if (!(excl & SRAL_ENGINE_SAPI)) return SRAL_ENGINE_SAPI;
    if (!(excl & SRAL_ENGINE_UIA)) return SRAL_ENGINE_UIA;
    return SRAL_ENGINE_NONE;
}

static char *sral_strip_xml(const char *src) {
    if (!src) return NULL;
    size_t len = strlen(src);
    char *dst = (char *)malloc(len + 1);
    if (!dst) return NULL;
    size_t j = 0;
    BOOL in_tag = FALSE;
    for (size_t i = 0; i < len; i++) {
        if (src[i] == '<') {
            in_tag = TRUE;
        } else if (src[i] == '>') {
            in_tag = FALSE;
        } else if (!in_tag) {
            if (src[i] == '&') {
                if (strncmp(&src[i], "&lt;", 4) == 0) { dst[j++] = '<'; i += 3; continue; }
                if (strncmp(&src[i], "&gt;", 4) == 0) { dst[j++] = '>'; i += 3; continue; }
                if (strncmp(&src[i], "&amp;", 5) == 0) { dst[j++] = '&'; i += 4; continue; }
                if (strncmp(&src[i], "&quot;", 6) == 0) { dst[j++] = '"'; i += 5; continue; }
                if (strncmp(&src[i], "&apos;", 6) == 0) { dst[j++] = '\''; i += 5; continue; }
            }
            dst[j++] = src[i];
        }
    }
    dst[j] = '\0';
    return dst;
}

static bool sral_speak_utf8(const char *text, bool interrupt) {
    if (!InterlockedCompareExchange(&g_sral_initialized, 0, 0)) return false;
    if (!text) return false;
    LONG delay = InterlockedExchange(&g_sral_delay_ms, 0);
    if (delay > 0) {
        Sleep((DWORD)(delay > 5000 ? 5000 : delay));
    }
    if (!text[0]) {
        if (interrupt) ws_cancel();
        return true;
    }
    int rate = (int)InterlockedCompareExchange(&g_sral_rate, 0, 0);
    int volume = (int)InterlockedCompareExchange(&g_sral_volume, 0, 0);
    if (g_ws_lock_ready) EnterCriticalSection(&g_ws_lock);
    BOOL ok = TRUE;
    size_t total = strlen(text);
    for (size_t offset=0; offset<total;) {
        size_t n=total-offset;
        if (n>WS_MAX_TEXT_UTF8) {
            n=WS_MAX_TEXT_UTF8;
            while (n && ((unsigned char)text[offset+n] & 0xc0)==0x80) --n;
        }
        if (!n || !ws_submit_utf8(text+offset,(int)n,interrupt && offset==0,WS_SOURCE,0,rate,volume,NULL)) {
            ok=FALSE;
            break;
        }
        offset+=n;
    }
    if (g_ws_lock_ready) LeaveCriticalSection(&g_ws_lock);
    return ok ? true : false;
}

void * __cdecl SRAL_malloc(size_t size) {
    return malloc(size);
}

void __cdecl SRAL_free(void *memory) {
    free(memory);
}

bool __cdecl SRAL_Initialize(int engines_exclude) {
    InterlockedExchange(&g_sral_exclude, engines_exclude);
    int available = (SRAL_ENGINE_NVDA | SRAL_ENGINE_SAPI | SRAL_ENGINE_UIA) & ~engines_exclude;
    if (available == 0) {
        InterlockedExchange(&g_sral_initialized, 0);
        return false;
    }
    InterlockedExchange(&g_sral_initialized, 1);
    return true;
}

void __cdecl SRAL_Uninitialize(void) {
    if (InterlockedCompareExchange(&g_sral_initialized, 0, 1) == 1) {
        ws_release_owner(0);
    }
}

bool __cdecl SRAL_IsInitialized(void) {
    return InterlockedCompareExchange(&g_sral_initialized, 0, 0) != 0;
}

bool __cdecl SRAL_Speak(const char *text, bool interrupt) {
    if (sral_pick_engine() == SRAL_ENGINE_NONE) return false;
    return sral_speak_utf8(text, interrupt);
}

void * __cdecl SRAL_SpeakToMemory(const char *text, uint64_t *buffer_size, int *channels, int *sample_rate, int *bits_per_sample) {
    if (buffer_size) *buffer_size = 0;
    if (channels) *channels = 0;
    if (sample_rate) *sample_rate = 0;
    if (bits_per_sample) *bits_per_sample = 0;
    if (!SRAL_IsInitialized() || !text || !*text || !buffer_size) return NULL;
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
    int prefix=snprintf(frame,(size_t)cap,"{\"type\":\"direct_pcm\",\"rate\":%d,\"text\":\"",
                       (int)InterlockedCompareExchange(&g_sral_rate,0,0));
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
    *buffer_size=size;
    if (channels) *channels=(int)ch;
    if (sample_rate) *sample_rate=(int)hz;
    if (bits_per_sample) *bits_per_sample=(int)bits;
done:
    free(frame);
    closesocket(sock);
    return pcm;
}

bool __cdecl SRAL_SpeakSsml(const char *ssml, bool interrupt) {
    if (sral_pick_engine() == SRAL_ENGINE_NONE) return false;
    if (!ssml) return false;
    char *plain = sral_strip_xml(ssml);
    if (!plain) return false;
    bool ok = sral_speak_utf8(plain, interrupt);
    free(plain);
    return ok;
}

bool __cdecl SRAL_Braille(const char *text) {
    (void)text;
    return false;
}

bool __cdecl SRAL_Output(const char *text, bool interrupt) {
    return SRAL_Speak(text, interrupt);
}

bool __cdecl SRAL_StopSpeech(void) {
    if (!SRAL_IsInitialized()) return false;
    return ws_cancel() ? true : false;
}

bool __cdecl SRAL_PauseSpeech(void) {
    return SRAL_IsInitialized() && ws_pause_owner(0,TRUE);
}

bool __cdecl SRAL_ResumeSpeech(void) {
    return SRAL_IsInitialized() && ws_pause_owner(0,FALSE);
}

bool __cdecl SRAL_IsSpeaking(void) {
    if (!SRAL_IsInitialized()) return false;
    return ws_is_speaking() ? true : false;
}

int __cdecl SRAL_GetCurrentEngine(void) {
    return sral_pick_engine();
}

int __cdecl SRAL_GetEngineFeatures(int engine) {
    if (!SRAL_IsInitialized()) return 0;
    int target = engine == 0 ? sral_pick_engine() : engine;
    if (target == SRAL_ENGINE_NONE) return 0;
    if ((target & (SRAL_ENGINE_NVDA|SRAL_ENGINE_SAPI|SRAL_ENGINE_UIA)) != target ||
        (target & InterlockedCompareExchange(&g_sral_exclude,0,0))) return 0;
    int feats = SRAL_SUPPORTS_SPEECH | SRAL_SUPPORTS_PAUSE_SPEECH | SRAL_SUPPORTS_SPEECH_RATE |
                SRAL_SUPPORTS_SPEECH_VOLUME | SRAL_SUPPORTS_SSML;
    if (target == SRAL_ENGINE_SAPI) {
        feats |= SRAL_SUPPORTS_SPEAK_TO_MEMORY;
    }
    return feats;
}

bool __cdecl SRAL_SetEngineParameter(int engine, int param, const void *value) {
    (void)engine;
    if (!value) return false;
    switch (param) {
        case SRAL_PARAM_SPEECH_RATE: {
            int v = *(const int *)value;
            if (v < 0) v = 0;
            if (v > 100) v = 100;
            InterlockedExchange(&g_sral_rate, v);
            return true;
        }
        case SRAL_PARAM_SPEECH_VOLUME: {
            int v = *(const int *)value;
            if (v < 0) v = 0;
            if (v > 100) v = 100;
            InterlockedExchange(&g_sral_volume, v);
            return true;
        }
        case SRAL_PARAM_VOICE_INDEX:
            return (*(const int *)value) == 0;
        case SRAL_PARAM_SYMBOL_LEVEL:
            InterlockedExchange(&g_sral_symbol_level, *(const int *)value);
            return true;
        case SRAL_PARAM_ENABLE_SPELLING:
            InterlockedExchange(&g_sral_spelling, *(const int *)value ? 1 : 0);
            return true;
        case SRAL_PARAM_USE_CHARACTER_DESCRIPTIONS:
            InterlockedExchange(&g_sral_char_desc, *(const int *)value ? 1 : 0);
            return true;
        default:
            return false;
    }
}

bool __cdecl SRAL_GetEngineParameter(int engine, int param, void *value) {
    (void)engine;
    if (!value) return false;
    switch (param) {
        case SRAL_PARAM_SPEECH_RATE:
            *(int *)value = (int)InterlockedCompareExchange(&g_sral_rate, 0, 0);
            return true;
        case SRAL_PARAM_SPEECH_VOLUME:
            *(int *)value = (int)InterlockedCompareExchange(&g_sral_volume, 0, 0);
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
            *(int *)value = (int)InterlockedCompareExchange(&g_sral_symbol_level, 0, 0);
            return true;
        case SRAL_PARAM_ENABLE_SPELLING:
            *(int *)value = (int)InterlockedCompareExchange(&g_sral_spelling, 0, 0);
            return true;
        case SRAL_PARAM_USE_CHARACTER_DESCRIPTIONS:
            *(int *)value = (int)InterlockedCompareExchange(&g_sral_char_desc, 0, 0);
            return true;
        case SRAL_PARAM_NVDA_IS_CONTROL_EX:
            *(int *)value = 1;
            return true;
        default:
            return false;
    }
}

bool __cdecl SRAL_SpeakEx(int engine, const char *text, bool interrupt) {
    (void)engine;
    return sral_speak_utf8(text, interrupt);
}

void * __cdecl SRAL_SpeakToMemoryEx(int engine, const char *text, uint64_t *buffer_size, int *channels, int *sample_rate, int *bits_per_sample) {
    (void)engine;
    return SRAL_SpeakToMemory(text, buffer_size, channels, sample_rate, bits_per_sample);
}

bool __cdecl SRAL_SpeakSsmlEx(int engine, const char *ssml, bool interrupt) {
    (void)engine;
    if (!ssml) return false;
    char *plain = sral_strip_xml(ssml);
    if (!plain) return false;
    bool ok = sral_speak_utf8(plain, interrupt);
    free(plain);
    return ok;
}

bool __cdecl SRAL_BrailleEx(int engine, const char *text) {
    (void)engine;
    return SRAL_Braille(text);
}

bool __cdecl SRAL_OutputEx(int engine, const char *text, bool interrupt) {
    return SRAL_SpeakEx(engine, text, interrupt);
}

bool __cdecl SRAL_StopSpeechEx(int engine) {
    (void)engine;
    return SRAL_StopSpeech();
}

bool __cdecl SRAL_PauseSpeechEx(int engine) {
    (void)engine;
    return SRAL_PauseSpeech();
}

bool __cdecl SRAL_ResumeSpeechEx(int engine) {
    (void)engine;
    return SRAL_ResumeSpeech();
}

bool __cdecl SRAL_IsSpeakingEx(int engine) {
    (void)engine;
    return SRAL_IsSpeaking();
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
    return (SRAL_ENGINE_NVDA | SRAL_ENGINE_SAPI | SRAL_ENGINE_UIA) & ~InterlockedCompareExchange(&g_sral_exclude,0,0);
}

int __cdecl SRAL_GetActiveEngines(void) {
    if (!SRAL_IsInitialized() || !ws_is_available()) return SRAL_ENGINE_NONE;
    return (SRAL_ENGINE_NVDA | SRAL_ENGINE_SAPI | SRAL_ENGINE_UIA) & ~InterlockedCompareExchange(&g_sral_exclude,0,0);
}

SRAL_EngineCategory __cdecl SRAL_GetEngineCategory(int engine) {
    if (!SRAL_IsInitialized()) return SRAL_ENGINE_CATEGORY_UNKNOWN;
    if (engine == 0) engine = sral_pick_engine();
    switch (engine) {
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
