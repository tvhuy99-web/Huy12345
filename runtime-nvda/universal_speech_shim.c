#define WS_SOURCE "universal_speech"
#include "winlator_game_voices.h"

enum {
    SP_VOLUME = 0, SP_VOLUME_MAX, SP_VOLUME_MIN, SP_VOLUME_SUPPORTED,
    SP_RATE, SP_RATE_MAX, SP_RATE_MIN, SP_RATE_SUPPORTED,
    SP_PITCH, SP_PITCH_MAX, SP_PITCH_MIN, SP_PITCH_SUPPORTED,
    SP_INFLEXION, SP_INFLEXION_MAX, SP_INFLEXION_MIN, SP_INFLEXION_SUPPORTED,
    SP_PAUSED, SP_PAUSE_SUPPORTED,
    SP_BUSY, SP_BUSY_SUPPORTED,
    SP_WAIT, SP_WAIT_SUPPORTED,
    SP_AUTO_ENGINE = 0xFFFE,
    SP_ENABLE_NATIVE_SPEECH = 0xFFFF,
    SP_VOICE = 0x10000,
    SP_LANGUAGE = 0x20000,
    SP_SUBENGINE = 0x30000,
    SP_ENGINE = 0x40000,
    SP_ENGINE_AVAILABLE = 0x50000
};

static volatile LONG g_us_voice=0;
static volatile LONG g_us_paused = 0;
static volatile LONG g_us_volume = -1;
static volatile LONG g_us_rate = -1;
static volatile LONG g_us_pitch = -1;
static volatile LONG g_us_native_enabled = 0;
static volatile LONG g_us_forced_engine = -1;

static BOOL us_speak_wide(const wchar_t *str, int interrupt) {
    WsSpeechOptions options={g_us_pitch,-1,FALSE,FALSE,0,ws_selected_voice(g_us_voice),FALSE};
    return ws_speak_w_ex(str,interrupt!=0,0,g_us_rate,g_us_volume,&options);
}

static int us_wait(DWORD timeout) {
    ULONGLONG start=GetTickCount64();
    for (;;) {
        WsState state=ws_owner_status(0);
        if(state!=WS_BUSY)return state==WS_IDLE;
        ULONGLONG elapsed=GetTickCount64()-start;
        if(timeout!=INFINITE && elapsed>=timeout)return 0;
        Sleep(timeout!=INFINITE && timeout-elapsed<20 ? (DWORD)(timeout-elapsed) : 20);
    }
}

int __cdecl speechSay(const wchar_t *str, int interrupt) {
    return us_speak_wide(str, interrupt) ? 1 : 0;
}

int __cdecl speechSayA(const char *str, int interrupt) {
    wchar_t *wbuf=ws_to_wide(str,CP_ACP);
    if(!wbuf)return 0;
    int res = us_speak_wide(wbuf, interrupt) ? 1 : 0;
    free(wbuf);
    return res;
}

int __cdecl brailleDisplay(const wchar_t *str) {
    (void)str;
    return 0;
}

int __cdecl brailleDisplayA(const char *str) {
    (void)str;
    return 0;
}

int __cdecl speechStop(void) {
    if (!ws_cancel()) return 0;
    InterlockedExchange(&g_us_paused,0);
    return 1;
}

// A language selects the first matching installed voice.
static int us_language(int wanted,int voice) {
    int count=ws_voice_count(),index=0;
    for(int i=0;i<count;i++) {
        const char *tag=ws_voice_at(i)->language;
        int j=0;
        while(j<i && strcmp(ws_voice_at(j)->language,tag))j++;
        if(j!=i)continue;
        if(voice>=0 && !strcmp(ws_voice_at(voice)->language,tag))return index;
        if(wanted==index)return i;
        index++;
    }
    return -1;
}

static const WsGameVoice *us_option(int what) {
    if(what>=SP_VOICE && what<SP_VOICE+WS_MAX_VOICES) {
        int index=what-SP_VOICE;
        return index<ws_voice_count()?ws_voice_at(index):NULL;
    }
    if(what>=SP_LANGUAGE && what<SP_LANGUAGE+WS_MAX_VOICES)
        return ws_voice_at(us_language(what-SP_LANGUAGE,-1));
    return NULL;
}

int __cdecl speechGetValue(int what) {
    switch (what) {
        case SP_VOLUME: { LONG v=g_us_volume; return v<0?100:(int)v; }
        case SP_VOLUME_MIN: return 0;
        case SP_VOLUME_MAX: return 100;
        case SP_VOLUME_SUPPORTED: return 1;
        case SP_RATE: { LONG v=g_us_rate; return v<0?50:(int)v; }
        case SP_RATE_MIN: return 0;
        case SP_RATE_MAX: return 100;
        case SP_RATE_SUPPORTED: return 1;
        case SP_PITCH: { LONG v=g_us_pitch; return v<0?50:(int)v; }
        case SP_PITCH_MIN: return 0;
        case SP_PITCH_MAX: return 100;
        case SP_PITCH_SUPPORTED: return 1;
        case SP_INFLEXION:
        case SP_INFLEXION_MIN:
        case SP_INFLEXION_MAX:
        case SP_INFLEXION_SUPPORTED:
            return 0;
        case SP_PAUSED: return (int)InterlockedCompareExchange(&g_us_paused,0,0);
        case SP_PAUSE_SUPPORTED: return 1;
        case SP_BUSY: return ws_is_speaking() ? 1 : 0;
        case SP_BUSY_SUPPORTED: return 1;
        case SP_WAIT_SUPPORTED: return 1;
        case SP_WAIT: return us_wait(INFINITE);
        case SP_ENABLE_NATIVE_SPEECH:
            return (int)InterlockedCompareExchange(&g_us_native_enabled, 0, 0);
        case SP_AUTO_ENGINE:
            return InterlockedCompareExchange(&g_us_forced_engine, 0, 0) < 0 ? 1 : 0;
        case SP_VOICE:return (int)g_us_voice;
        case SP_LANGUAGE:return us_language(-1,(int)g_us_voice);
        case SP_ENGINE: {
            LONG forced = InterlockedCompareExchange(&g_us_forced_engine, 0, 0);
            if (forced >= 0) return (int)forced;
            return ws_is_available() ? 0 : -1;
        }
        default:
            if (what >= SP_ENGINE_AVAILABLE && what < SP_ENGINE_AVAILABLE + 2) {
                return ws_is_available() ? 1 : 0;
            }
            return 0;
    }
}

int __cdecl speechSetValue(int what, int value) {
    switch (what) {
        case SP_PAUSED:
            if (!ws_pause_owner(0,value!=0)) return 0;
            InterlockedExchange(&g_us_paused,value!=0);
            return 1;
        case SP_VOLUME:
            if (value < 0) value = 0;
            if (value > 100) value = 100;
            InterlockedExchange(&g_us_volume, value);
            return 1;
        case SP_RATE:
            if (value < 0) value = 0;
            if (value > 100) value = 100;
            InterlockedExchange(&g_us_rate, value);
            return 1;
        case SP_PITCH:
            if (value < 0) value = 0;
            if (value > 100) value = 100;
            InterlockedExchange(&g_us_pitch, value);
            return 1;
        case SP_ENABLE_NATIVE_SPEECH:
            InterlockedExchange(&g_us_native_enabled, value ? 1 : 0);
            return 1;
        case SP_ENGINE:
            if (value < 0) {
                InterlockedExchange(&g_us_forced_engine, -1);
                return 1;
            }
            if (value <= 1) {
                InterlockedExchange(&g_us_forced_engine, value);
                return 1;
            }
            return 0;
        case SP_WAIT: return us_wait(value<0?INFINITE:(DWORD)value);
        case SP_AUTO_ENGINE:
            if (value) InterlockedExchange(&g_us_forced_engine,-1);
            else if (g_us_forced_engine<0) InterlockedExchange(&g_us_forced_engine,0);
            return 1;
        case SP_LANGUAGE:
        case SP_VOICE:
            if(value<0 || value>=ws_voice_count())return 0;
            if(what==SP_LANGUAGE)value=us_language(value,-1);
            if(value<0)return 0;
            InterlockedExchange(&g_us_voice,value);
            return 1;
        default:
            return 0;
    }
}

const wchar_t * __cdecl speechGetString(int what) {
    if (what == SP_ENGINE) return L"NVDA";
    if (what == SP_ENGINE + 1) return L"SAPI 5";
    const WsGameVoice *v=us_option(what);
    if(!v)return NULL;
    return what>=SP_LANGUAGE?v->wide_language:v->wide_name;
}

int __cdecl speechSetString(int what, const wchar_t *str) {
    if(!str || (what!=SP_ENGINE && what!=SP_VOICE && what!=SP_LANGUAGE))return 0;
    for(int i=0;;i++) {
        const wchar_t *name=speechGetString(what+i);
        if(!name)break;
        if(!_wcsicmp(str,name))return speechSetValue(what,i);
    }
    return 0;
}

const char * __cdecl speechGetStringA(int what) {
    if (what == SP_ENGINE) return "NVDA";
    if (what == SP_ENGINE + 1) return "SAPI 5";
    const WsGameVoice *v=us_option(what);
    if(!v)return NULL;
    return what>=SP_LANGUAGE?v->language:v->name;
}

int __cdecl speechSetStringA(int what, const char *value) {
    wchar_t *wide=ws_to_wide(value,CP_ACP);
    int result=speechSetString(what,wide);
    free(wide);
    return result;
}

BOOL WINAPI DllMain(HINSTANCE instance, DWORD reason, LPVOID reserved) {
    (void)reserved;
    if (reason == DLL_PROCESS_ATTACH) {
        ws_init(instance);
    } else if (reason == DLL_PROCESS_DETACH) {
        ws_cleanup();
    }
    return TRUE;
}
