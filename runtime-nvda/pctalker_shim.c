#define WS_SOURCE "pctalker"
#include "winlator_speech_common.h"

#define CP_SHIFT_JIS 932

int __cdecl PCTKStatus(void) {
    return ws_is_available() ? 1 : 0;
}

int __cdecl PCTKGetStatus(void) {
    return PCTKStatus();
}

int __cdecl PCTKPRead(const char *text, int priority, int analyze) {
    (void)priority;
    (void)analyze;
    if (!text) return 0;
    if (!text[0]) return 1;
    return ws_speak_a(text, CP_SHIFT_JIS, FALSE) ? 1 : 0;
}

int __cdecl PCTKPuts(const char *text, int priority) {
    return PCTKPRead(text, priority, 1);
}

int __cdecl PCTKVReset(void) {
    return ws_cancel() ? 1 : 0;
}

int __cdecl PCTKStop(void) {
    return ws_cancel() ? 1 : 0;
}

int __cdecl PCTKReset(void) {
    return ws_cancel() ? 1 : 0;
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
