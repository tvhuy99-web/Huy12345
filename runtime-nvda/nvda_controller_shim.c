/* SPDX-License-Identifier: MIT
 * Lightweight NVDA Controller Client shim for Winlator/Wine.
 * Forwards game speech calls (nvdaController_speakText / cancelSpeech / speakSsml)
 * directly to the authenticated Android TTS host (NvdaAndroidSpeech) over 127.0.0.1.
 */
#include "winlator_speech_common.h"

#define RPC_UNAVAILABLE 1722UL

unsigned long __stdcall nvdaController_testIfRunning(void) {
    return ws_is_available() ? 0UL : RPC_UNAVAILABLE;
}

unsigned long __stdcall nvdaController_speakText(const wchar_t *text) {
    if (!text || !text[0]) return 0UL;
    return ws_speak_w(text, FALSE) ? 0UL : RPC_UNAVAILABLE;
}

unsigned long __stdcall nvdaController_cancelSpeech(void) {
    return ws_cancel() ? 0UL : RPC_UNAVAILABLE;
}

unsigned long __stdcall nvdaController_brailleMessage(const wchar_t *message) {
    (void)message;
    return 0UL;
}

unsigned long __stdcall nvdaController_speakSsml(const wchar_t *ssml, int symbolLevel, int priority, int asynchronous) {
    (void)symbolLevel;
    (void)priority;
    (void)asynchronous;
    if (!ssml || !ssml[0]) return 0UL;

    size_t n = wcslen(ssml);
    wchar_t *plain = (wchar_t *)malloc((n + 1) * sizeof(wchar_t));
    if (!plain) return RPC_UNAVAILABLE;

    size_t j = 0;
    BOOL in_tag = FALSE;
    for (size_t i = 0; i < n; i++) {
        if (ssml[i] == L'<') {
            in_tag = TRUE;
        } else if (ssml[i] == L'>') {
            in_tag = FALSE;
        } else if (!in_tag) {
            plain[j++] = ssml[i];
        }
    }
    plain[j] = L'\0';

    unsigned long rc = nvdaController_speakText(plain);
    free(plain);
    return rc;
}

unsigned long __stdcall nvdaController_getProcessId(unsigned long *pid) {
    if (pid) *pid = GetCurrentProcessId();
    return 0UL;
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
