/* SPDX-License-Identifier: MIT
 * Lightweight Tolk (screen reader abstraction library) shim for Winlator/Wine.
 * Routes Tolk_Output / Tolk_Speak / Tolk_Silence directly to NvdaAndroidSpeech.
 */
#include "winlator_speech_common.h"
#include <stdbool.h>

static volatile BOOL g_tolk_loaded = FALSE;

void __cdecl Tolk_Load(void) {
    g_tolk_loaded = TRUE;
}

bool __cdecl Tolk_IsLoaded(void) {
    return g_tolk_loaded ? true : false;
}

void __cdecl Tolk_Unload(void) {
    g_tolk_loaded = FALSE;
}

void __cdecl Tolk_TrySAPI(bool trySAPI) {
    (void)trySAPI;
}

void __cdecl Tolk_PreferSAPI(bool preferSAPI) {
    (void)preferSAPI;
}

const wchar_t * __cdecl Tolk_DetectScreenReader(void) {
    return ws_is_available() ? L"NVDA" : NULL;
}

bool __cdecl Tolk_HasSpeech(void) {
    return ws_is_available() ? true : false;
}

bool __cdecl Tolk_HasBraille(void) {
    return false;
}

bool __cdecl Tolk_Output(const wchar_t *str, bool interrupt) {
    if (!str || !str[0]) return true;
    return ws_speak_w(str, interrupt ? TRUE : FALSE) ? true : false;
}

bool __cdecl Tolk_Speak(const wchar_t *str, bool interrupt) {
    if (!str || !str[0]) return true;
    return ws_speak_w(str, interrupt ? TRUE : FALSE) ? true : false;
}

bool __cdecl Tolk_Braille(const wchar_t *str) {
    (void)str;
    return true;
}

bool __cdecl Tolk_IsSpeaking(void) {
    return false;
}

bool __cdecl Tolk_Silence(void) {
    return ws_cancel() ? true : false;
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
