#define WS_SOURCE "zdsr"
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
    return ws_speak_w(text, bInterrupt) ? 0 : 1;
}

int WINAPI GetSpeakState(void) {

    if (!InterlockedCompareExchange(&g_zdsr_initialized, 0, 0)) return 1;
    WsState state=ws_owner_status(0);
    return state==WS_BUSY?2:(state==WS_IDLE?3:1);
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
