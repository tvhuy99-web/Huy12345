/* SPDX-License-Identifier: MIT
 * Lightweight BoyCtrl (BoyPCReader / 保益悦听) API shim for Winlator/Wine.
 * Routes BoyCtrlSpeak / BoyCtrlSpeakU8 / BoyCtrlSpeakAnsi / BoyCtrlStopSpeaking
 * directly to NvdaAndroidSpeech.
 */
#include "winlator_speech_common.h"

int WINAPI BoyCtrlInitialize(const wchar_t *logPath) {
    (void)logPath;
    return 0;
}

int WINAPI BoyCtrlInitializeU8(const char *logPath) {
    (void)logPath;
    return 0;
}

int WINAPI BoyCtrlInitializeAnsi(const char *logPath) {
    (void)logPath;
    return 0;
}

void WINAPI BoyCtrlUninitialize(void) {
}

BOOL WINAPI BoyCtrlIsReaderRunning(void) {
    return ws_is_available();
}

int WINAPI BoyCtrlSpeak(const wchar_t *text, BOOL withSlave, BOOL append, BOOL allowBreak, void *onCompletion) {
    (void)withSlave;
    (void)allowBreak;
    (void)onCompletion;
    if (!text || !text[0]) return 0;
    return ws_speak_w(text, !append) ? 0 : 1;
}

int WINAPI BoyCtrlSpeakU8(const char *text, BOOL withSlave, BOOL append, BOOL allowBreak, void *onCompletion) {
    (void)withSlave;
    (void)allowBreak;
    (void)onCompletion;
    if (!text || !text[0]) return 0;
    return ws_speak_a(text, CP_UTF8, !append) ? 0 : 1;
}

int WINAPI BoyCtrlSpeakAnsi(const char *text, BOOL withSlave, BOOL append, BOOL allowBreak, void *onCompletion) {
    (void)withSlave;
    (void)allowBreak;
    (void)onCompletion;
    if (!text || !text[0]) return 0;
    return ws_speak_a(text, CP_ACP, !append) ? 0 : 1;
}

int WINAPI BoyCtrlStopSpeaking(BOOL withSlave) {
    (void)withSlave;
    return ws_cancel() ? 0 : 1;
}

int WINAPI BoyCtrlPauseScreenReader(int ms) {
    (void)ms;
    return 0;
}

BOOL WINAPI BoyCtrlVerify(void) {
    return TRUE;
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
