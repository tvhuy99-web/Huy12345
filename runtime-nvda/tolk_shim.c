/* SPDX-License-Identifier: MIT
 * Lightweight Tolk (screen reader abstraction library) shim for Winlator/Wine.
 * Routes Tolk_Output / Tolk_Speak / Tolk_Silence directly to NvdaAndroidSpeech.
 */
#include "winlator_speech_common.h"
#include <stdbool.h>

#define TOLK_NVDA_STATUS_PATH L"C:\\winlator-nvda\\config\\winlator-status.json"

static CRITICAL_SECTION g_tolk_lock;
static volatile LONG g_tolk_lock_ready = 0;
static volatile LONG g_tolk_loaded = 0;
static volatile LONG g_tolk_endpoint_ok = 0;
static volatile LONG g_tolk_try_sapi = 0;
static volatile LONG g_tolk_prefer_sapi = 0;

static BOOL tolk_is_nvda_ready(void) {
    if (ws_is_available()) return TRUE;
    if (GetFileAttributesW(TOLK_NVDA_STATUS_PATH) != INVALID_FILE_ATTRIBUTES) {
        return TRUE;
    }
    return FALSE;
}

void __cdecl Tolk_Load(void) {
    BOOL locked = (InterlockedCompareExchange(&g_tolk_lock_ready, 0, 0) != 0);
    if (locked) EnterCriticalSection(&g_tolk_lock);
    if (InterlockedCompareExchange(&g_tolk_loaded, 1, 0) == 0) {
        InterlockedExchange(&g_tolk_endpoint_ok, tolk_is_nvda_ready() ? 1 : 0);
    } else {
        InterlockedExchange(&g_tolk_endpoint_ok, tolk_is_nvda_ready() ? 1 : 0);
    }
    if (locked) LeaveCriticalSection(&g_tolk_lock);
}

bool __cdecl Tolk_IsLoaded(void) {
    return InterlockedCompareExchange(&g_tolk_loaded, 0, 0) != 0;
}

void __cdecl Tolk_Unload(void) {
    BOOL locked = (InterlockedCompareExchange(&g_tolk_lock_ready, 0, 0) != 0);
    if (locked) EnterCriticalSection(&g_tolk_lock);
    if (InterlockedCompareExchange(&g_tolk_loaded, 0, 1) == 1) {
        if (ws_is_speaking()) {
            ws_cancel();
        }
        if (g_ws_lock_ready) {
            EnterCriticalSection(&g_ws_lock);
            ws_close_conn();
            g_ws_speaking_until_ms = 0;
            LeaveCriticalSection(&g_ws_lock);
        }
    }
    InterlockedExchange(&g_tolk_endpoint_ok, 0);
    if (locked) LeaveCriticalSection(&g_tolk_lock);
}

void __cdecl Tolk_TrySAPI(bool trySAPI) {
    InterlockedExchange(&g_tolk_try_sapi, trySAPI ? 1 : 0);
}

void __cdecl Tolk_PreferSAPI(bool preferSAPI) {
    InterlockedExchange(&g_tolk_prefer_sapi, preferSAPI ? 1 : 0);
}

const wchar_t * __cdecl Tolk_DetectScreenReader(void) {
    if (!Tolk_IsLoaded()) return NULL;

    BOOL try_sapi = (InterlockedCompareExchange(&g_tolk_try_sapi, 0, 0) != 0);
    BOOL prefer_sapi = (InterlockedCompareExchange(&g_tolk_prefer_sapi, 0, 0) != 0);
    BOOL nvda_ready = tolk_is_nvda_ready();
    InterlockedExchange(&g_tolk_endpoint_ok, nvda_ready ? 1 : 0);

    if (try_sapi && prefer_sapi) {
        return L"SAPI";
    }
    if (nvda_ready) {
        return L"NVDA";
    }
    if (try_sapi) {
        return L"SAPI";
    }
    return NULL;
}

bool __cdecl Tolk_HasSpeech(void) {
    if (!Tolk_IsLoaded()) return false;
    return Tolk_DetectScreenReader() != NULL;
}

bool __cdecl Tolk_HasBraille(void) {
    return false;
}

bool __cdecl Tolk_Speak(const wchar_t *str, bool interrupt) {
    if (!Tolk_IsLoaded()) return false;
    if (!str) return false;
    if (!str[0]) {
        if (interrupt) ws_cancel();
        return true;
    }
    return ws_speak_w(str, interrupt ? TRUE : FALSE) ? true : false;
}

bool __cdecl Tolk_Output(const wchar_t *str, bool interrupt) {
    return Tolk_Speak(str, interrupt);
}

bool __cdecl Tolk_Braille(const wchar_t *str) {
    (void)str;
    return false;
}

bool __cdecl Tolk_IsSpeaking(void) {
    if (!Tolk_IsLoaded()) return false;
    return ws_is_speaking() ? true : false;
}

bool __cdecl Tolk_Silence(void) {
    if (!Tolk_IsLoaded()) return false;
    return ws_cancel() ? true : false;
}

BOOL WINAPI DllMain(HINSTANCE instance, DWORD reason, LPVOID reserved) {
    (void)reserved;
    if (reason == DLL_PROCESS_ATTACH) {
        ws_init(instance);
        InitializeCriticalSection(&g_tolk_lock);
        InterlockedExchange(&g_tolk_lock_ready, 1);
    } else if (reason == DLL_PROCESS_DETACH) {
        if (InterlockedCompareExchange(&g_tolk_lock_ready, 0, 1) == 1) {
            EnterCriticalSection(&g_tolk_lock);
            InterlockedExchange(&g_tolk_loaded, 0);
            InterlockedExchange(&g_tolk_endpoint_ok, 0);
            LeaveCriticalSection(&g_tolk_lock);
            DeleteCriticalSection(&g_tolk_lock);
        }
        ws_cleanup();
    }
    return TRUE;
}
