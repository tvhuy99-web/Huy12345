#define WS_SOURCE "saapi"
#include "winlator_speech_common.h"

BOOL __stdcall SA_SayW(const wchar_t *text) {
    if (!text) return FALSE;
    if (!text[0]) return TRUE;
    return ws_speak_w(text, FALSE) ? TRUE : FALSE;
}

BOOL __stdcall SA_SayA(const char *text) {
    if (!text) return FALSE;
    if (!text[0]) return TRUE;
    return ws_speak_a(text, CP_ACP, FALSE) ? TRUE : FALSE;
}

BOOL __stdcall SA_BrlShowTextW(const wchar_t *text) {
    (void)text;
    return ws_is_available() ? TRUE : FALSE;
}

BOOL __stdcall SA_BrlShowTextA(const char *text) {
    (void)text;
    return ws_is_available() ? TRUE : FALSE;
}

BOOL __stdcall SA_StopAudio(void) {
    return ws_cancel() ? TRUE : FALSE;
}

BOOL __stdcall SA_IsRunning(void) {
    return ws_is_available() ? TRUE : FALSE;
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
