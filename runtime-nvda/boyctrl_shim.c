/* SPDX-License-Identifier: MIT
 * Lightweight BoyCtrl (BoyPCReader / 保益悦听) API shim for Winlator/Wine.
 * Routes BoyCtrlSpeak / BoyCtrlSpeakU8 / BoyCtrlSpeakAnsi / BoyCtrlStopSpeaking
 * directly to NvdaAndroidSpeech.
 */
#include "winlator_speech_common.h"

static volatile LONG g_boyctrl_initialized = 0;

int WINAPI BoyCtrlInitialize(const wchar_t *logPath) {
    (void)logPath;
    InterlockedExchange(&g_boyctrl_initialized, 1);
    return 0;
}

int WINAPI BoyCtrlInitializeU8(const char *logPath) {
    (void)logPath;
    InterlockedExchange(&g_boyctrl_initialized, 1);
    return 0;
}

int WINAPI BoyCtrlInitializeAnsi(const char *logPath) {
    (void)logPath;
    InterlockedExchange(&g_boyctrl_initialized, 1);
    return 0;
}

void WINAPI BoyCtrlUninitialize(void) {
    if (InterlockedCompareExchange(&g_boyctrl_initialized, 0, 1) == 1) {
        if (ws_is_speaking()) {
            ws_cancel();
        }
    }
}

BOOL WINAPI BoyCtrlIsReaderRunning(void) {
    if (!InterlockedCompareExchange(&g_boyctrl_initialized, 0, 0)) {
        return FALSE;
    }
    return ws_is_available();
}

int WINAPI BoyCtrlSpeak(const wchar_t *text, BOOL withSlave, BOOL append, BOOL allowBreak, void *onCompletion) {
    (void)withSlave;
    (void)allowBreak;
    (void)onCompletion;
    if (!InterlockedCompareExchange(&g_boyctrl_initialized, 0, 0)) return 1;
    if (!text) return 1;
    if (!text[0]) {
        if (!append) ws_cancel();
        return 0;
    }
    return ws_speak_w(text, !append) ? 0 : 1;
}

int WINAPI BoyCtrlSpeakU8(const char *text, BOOL withSlave, BOOL append, BOOL allowBreak, void *onCompletion) {
    (void)withSlave;
    (void)allowBreak;
    (void)onCompletion;
    if (!InterlockedCompareExchange(&g_boyctrl_initialized, 0, 0)) return 1;
    if (!text) return 1;
    if (!text[0]) {
        if (!append) ws_cancel();
        return 0;
    }
    return ws_speak_a(text, CP_UTF8, !append) ? 0 : 1;
}

int WINAPI BoyCtrlSpeakAnsi(const char *text, BOOL withSlave, BOOL append, BOOL allowBreak, void *onCompletion) {
    (void)withSlave;
    (void)allowBreak;
    (void)onCompletion;
    if (!InterlockedCompareExchange(&g_boyctrl_initialized, 0, 0)) return 1;
    if (!text) return 1;
    if (!text[0]) {
        if (!append) ws_cancel();
        return 0;
    }
    return ws_speak_a(text, CP_ACP, !append) ? 0 : 1;
}

int WINAPI BoyCtrlStopSpeaking(BOOL withSlave) {
    (void)withSlave;
    if (!InterlockedCompareExchange(&g_boyctrl_initialized, 0, 0)) return 1;
    return ws_cancel() ? 0 : 1;
}

int WINAPI BoyCtrlPauseScreenReader(int ms) {
    if (!InterlockedCompareExchange(&g_boyctrl_initialized, 0, 0)) return 1;
    if (ms < 0) return 1;
    return 0;
}

BOOL WINAPI BoyCtrlVerify(void) {
    return InterlockedCompareExchange(&g_boyctrl_initialized, 0, 0) ? TRUE : FALSE;
}

BOOL WINAPI DllMain(HINSTANCE instance, DWORD reason, LPVOID reserved) {
    (void)reserved;
    if (reason == DLL_PROCESS_ATTACH) {
        ws_init(instance);
    } else if (reason == DLL_PROCESS_DETACH) {
        InterlockedExchange(&g_boyctrl_initialized, 0);
        ws_cleanup();
    }
    return TRUE;
}
