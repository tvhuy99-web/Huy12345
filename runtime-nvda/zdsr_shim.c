/* SPDX-License-Identifier: MIT
 * Lightweight ZDSR (Zhengdu Screen Reader / 争渡读屏) API shim for Winlator/Wine.
 * Routes InitTTS / Speak / GetSpeakState / StopSpeak directly to NvdaAndroidSpeech.
 */
#include "winlator_speech_common.h"

int WINAPI InitTTS(int type, const wchar_t *channelName, BOOL bKeyDownInterrupt) {
    (void)type;
    (void)channelName;
    (void)bKeyDownInterrupt;
    return ws_is_available() ? 0 : 1;
}

int WINAPI Speak(const wchar_t *text, BOOL bInterrupt) {
    if (!text || !text[0]) return 0;
    return ws_speak_w(text, bInterrupt) ? 0 : 1;
}

int WINAPI GetSpeakState(void) {
    /* ZDSR convention: 1 = not initialized, 2 = speaking, 3 = idle, 4 = error */
    return ws_is_available() ? 3 : 1;
}

void WINAPI StopSpeak(void) {
    ws_cancel();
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
