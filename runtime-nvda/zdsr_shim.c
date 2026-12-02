/* SPDX-License-Identifier: MIT
 * Lightweight ZDSR (Zhengdu Screen Reader / 争渡读屏) API shim for Winlator/Wine.
 * Routes InitTTS / Speak / GetSpeakState / StopSpeak directly to NvdaAndroidSpeech.
 */
#include "winlator_speech_common.h"

static volatile LONG g_zdsr_initialized = 0;

int WINAPI InitTTS(int type, const wchar_t *channelName, BOOL bKeyDownInterrupt) {
    (void)type;
    (void)channelName;
    (void)bKeyDownInterrupt;
    if (!ws_is_available()) {
        InterlockedExchange(&g_zdsr_initialized, 0);
        return 1;
    }
    InterlockedExchange(&g_zdsr_initialized, 1);
    return 0;
}

int WINAPI Speak(const wchar_t *text, BOOL bInterrupt) {
    if (!InterlockedCompareExchange(&g_zdsr_initialized, 0, 0)) return 1;
    if (!text) return 1;
    if (!text[0]) {
        if (bInterrupt) ws_cancel();
        return 0;
    }
    return ws_speak_w(text, bInterrupt) ? 0 : 1;
}

int WINAPI GetSpeakState(void) {
    /* ZDSR convention: 1 = not initialized, 2 = speaking, 3 = idle, 4 = error */
    if (!InterlockedCompareExchange(&g_zdsr_initialized, 0, 0)) return 1;
    if (!ws_is_available()) return 1;
    return ws_is_speaking() ? 2 : 3;
}

void WINAPI StopSpeak(void) {
    if (!InterlockedCompareExchange(&g_zdsr_initialized, 0, 0)) return;
    ws_cancel();
}

BOOL WINAPI DllMain(HINSTANCE instance, DWORD reason, LPVOID reserved) {
    (void)reserved;
    if (reason == DLL_PROCESS_ATTACH) {
        ws_init(instance);
    } else if (reason == DLL_PROCESS_DETACH) {
        InterlockedExchange(&g_zdsr_initialized, 0);
        ws_cleanup();
    }
    return TRUE;
}
