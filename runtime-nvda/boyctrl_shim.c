#define WS_SOURCE "boyctrl"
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
        ws_release_owner(0);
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
    return ws_speak_w(text, !append) ? 0 : 1;
}

int WINAPI BoyCtrlSpeakU8(const char *text, BOOL withSlave, BOOL append, BOOL allowBreak, void *onCompletion) {
    (void)withSlave;
    (void)allowBreak;
    (void)onCompletion;
    if (!InterlockedCompareExchange(&g_boyctrl_initialized, 0, 0)) return 1;
    if (!text) return 1;
    return ws_speak_a(text, CP_UTF8, !append) ? 0 : 1;
}

int WINAPI BoyCtrlSpeakAnsi(const char *text, BOOL withSlave, BOOL append, BOOL allowBreak, void *onCompletion) {
    (void)withSlave;
    (void)allowBreak;
    (void)onCompletion;
    if (!InterlockedCompareExchange(&g_boyctrl_initialized, 0, 0)) return 1;
    if (!text) return 1;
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
    if (ms == 0) return ws_pause_owner(0,FALSE)?0:1;
    char frame[128];
    snprintf(frame,sizeof(frame),"{\"type\":\"direct_pause\",\"owner\":0,\"durationMs\":%d}",ms);
    if(g_ws_lock_ready)EnterCriticalSection(&g_ws_lock);
    WsState result=ws_exchange_locked(frame,TRUE);
    if(g_ws_lock_ready)LeaveCriticalSection(&g_ws_lock);
    return result==WS_DONE?0:1;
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
