#define WS_SOURCE "dolphin"
#include "winlator_speech_common.h"

#define DOLACCESS_NONE      0
#define DOLACCESS_HAL       1
#define DOLACCESS_CMD_SPEAK 1
#define DOLACCESS_ACT_MUTE  141

DWORD __stdcall DolAccess_GetSystem(void) {
    return ws_is_available() ? DOLACCESS_HAL : DOLACCESS_NONE;
}

DWORD __stdcall DolAccess_Action(int id) {
    if (!ws_is_available()) return 1;
    if (id == DOLACCESS_ACT_MUTE) {
        return ws_cancel() ? 0 : 1;
    }
    return 0;
}

DWORD __stdcall DolAccess_Command(const void *parms, int len, int id) {
    if (!ws_is_available()) return 1;
    if (id != DOLACCESS_CMD_SPEAK) return 0;
    if (!parms || len <= 0) return 0;

    const wchar_t *wtext = (const wchar_t *)parms;
    size_t max_chars = (size_t)len / sizeof(wchar_t);
    if (max_chars == 0) return 0;

    size_t actual_len = 0;
    while (actual_len < max_chars && wtext[actual_len] != L'\0') {
        actual_len++;
    }
    if (actual_len == 0) return 0;

    wchar_t *copy = (wchar_t *)malloc((actual_len + 1) * sizeof(wchar_t));
    if (!copy) return 1;
    memcpy(copy, wtext, actual_len * sizeof(wchar_t));
    copy[actual_len] = L'\0';

    BOOL ok = ws_speak_w(copy, FALSE);
    free(copy);
    return ok ? 0 : 1;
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
