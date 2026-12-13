#define WS_SOURCE "universal_speech"
#include "winlator_speech_common.h"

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

static volatile LONG g_us_paused = 0;
static volatile LONG g_us_volume = 100;
static volatile LONG g_us_rate = 50;
static volatile LONG g_us_pitch = 50;
static volatile LONG g_us_native_enabled = 0;
static volatile LONG g_us_forced_engine = -1;

static BOOL us_speak_wide(const wchar_t *str, int interrupt) {
    if (!str) return FALSE;
    if (!str[0]) {
        if (interrupt) ws_cancel();
        return TRUE;
    }
    int rate = (int)InterlockedCompareExchange(&g_us_rate, 0, 0);
    int volume = (int)InterlockedCompareExchange(&g_us_volume, 0, 0);
    if (g_ws_lock_ready) EnterCriticalSection(&g_ws_lock);
    BOOL ok = ws_submit_wide(str, (int)wcslen(str), interrupt != 0, WS_SOURCE, 0, rate, volume, NULL);
    if (g_ws_lock_ready) LeaveCriticalSection(&g_ws_lock);
    return ok;
}

int __cdecl speechSay(const wchar_t *str, int interrupt) {
    return us_speak_wide(str, interrupt) ? 1 : 0;
}

int __cdecl speechSayA(const char *str, int interrupt) {
    if (!str) return 0;
    if (!str[0]) {
        if (interrupt) ws_cancel();
        return 1;
    }
    int wlen = MultiByteToWideChar(CP_ACP, 0, str, -1, NULL, 0);
    if (wlen <= 0) return 0;
    wchar_t *wbuf = (wchar_t *)malloc((size_t)wlen * sizeof(wchar_t));
    if (!wbuf) return 0;
    MultiByteToWideChar(CP_ACP, 0, str, -1, wbuf, wlen);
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

int __cdecl speechGetValue(int what) {
    switch (what) {
        case SP_VOLUME: return (int)InterlockedCompareExchange(&g_us_volume, 0, 0);
        case SP_VOLUME_MIN: return 0;
        case SP_VOLUME_MAX: return 100;
        case SP_VOLUME_SUPPORTED: return 1;
        case SP_RATE: return (int)InterlockedCompareExchange(&g_us_rate, 0, 0);
        case SP_RATE_MIN: return 0;
        case SP_RATE_MAX: return 100;
        case SP_RATE_SUPPORTED: return 1;
        case SP_PITCH: return (int)InterlockedCompareExchange(&g_us_pitch, 0, 0);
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
        case SP_WAIT: {
            ULONGLONG start = GetTickCount64();
            while (ws_is_speaking() && (GetTickCount64() - start) < 30000ULL) {
                Sleep(20);
            }
            return 1;
        }
        case SP_ENABLE_NATIVE_SPEECH:
            return (int)InterlockedCompareExchange(&g_us_native_enabled, 0, 0);
        case SP_AUTO_ENGINE:
            return InterlockedCompareExchange(&g_us_forced_engine, 0, 0) < 0 ? 1 : 0;
        case SP_VOICE:
            return 0;
        case SP_LANGUAGE:
            return 0;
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
        case SP_WAIT: {
            DWORD timeout = value > 0 ? (DWORD)value : 30000;
            ULONGLONG start = GetTickCount64();
            while (ws_is_speaking() && (GetTickCount64() - start) < (ULONGLONG)timeout) {
                Sleep(20);
            }
            return 1;
        }
        case SP_VOICE:
            return value == 0 ? 1 : 0;
        default:
            return 0;
    }
}

const wchar_t * __cdecl speechGetString(int what) {
    if (what == SP_ENGINE) return L"NVDA";
    if (what == SP_ENGINE + 1) return L"SAPI 5";
    if (what == SP_VOICE) return L"Winlator Android TTS";
    if (what == SP_LANGUAGE) return L"vi-VN";
    return NULL;
}

int __cdecl speechSetString(int what, const wchar_t *str) {
    (void)what;
    (void)str;
    return 0;
}

const char * __cdecl speechGetStringA(int what) {
    if (what == SP_ENGINE) return "NVDA";
    if (what == SP_ENGINE + 1) return "SAPI 5";
    if (what == SP_VOICE) return "Winlator Android TTS";
    if (what == SP_LANGUAGE) return "vi-VN";
    return NULL;
}

int __cdecl speechSetStringA(int what, const char *value) {
    (void)what;
    (void)value;
    return 0;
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
