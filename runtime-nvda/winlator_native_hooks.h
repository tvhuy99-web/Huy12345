#ifndef WINLATOR_NATIVE_HOOKS_H
#define WINLATOR_NATIVE_HOOKS_H

#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <stdint.h>
#include <stddef.h>
#include <wchar.h>

#define WINLATOR_HOOK_MAX_TEXT 512

typedef enum {
    WINLATOR_HOOK_EVT_NONE = 0,
    WINLATOR_HOOK_EVT_MENU_SELECT = 1,
    WINLATOR_HOOK_EVT_MENU_EXIT = 2,
    WINLATOR_HOOK_EVT_EDIT_CARET = 3,
    WINLATOR_HOOK_EVT_EDIT_SELECTION = 4,
    WINLATOR_HOOK_EVT_SCINTILLA_CARET = 5,
    WINLATOR_HOOK_EVT_SCINTILLA_SELECTION = 6
} WinlatorHookEventType;

#define WINLATOR_HOOK_FLAG_SUBMENU  0x0001u
#define WINLATOR_HOOK_FLAG_PASSWORD 0x0002u

typedef struct {
    uint32_t type;
    uint32_t pid;
    uint64_t hwnd;
    uint64_t seq;
    uint64_t focus_gen;
    int32_t  line;
    int32_t  col;
    int32_t  sel_start;
    int32_t  sel_end;
    uint32_t flags;
    wchar_t  text[WINLATOR_HOOK_MAX_TEXT];
} WinlatorHookEvent;

#define WINLATOR_HOOK_CAPACITY 64
#define WINLATOR_HOOK_MAGIC 0x574C4832u
typedef struct {
    volatile LONG lock;
    DWORD magic, pid, tid, head, count;
    WinlatorHookEvent events[WINLATOR_HOOK_CAPACITY];
} WinlatorHookChannel;
#define WINLATOR_HOOK_WIRE_SIZE (offsetof(WinlatorHookEvent,text)+sizeof(((WinlatorHookEvent *)0)->text))
static inline void winlator_hook_channel_name(wchar_t name[96],DWORD pid,DWORD tid) {
    swprintf(name,96,L"Local\\WinlatorA11yHook2-%lu-%lu",(unsigned long)pid,(unsigned long)tid);
}

__declspec(dllexport) BOOL WINAPI winlator_native_hooks_install_thread(DWORD tid);
__declspec(dllexport) BOOL WINAPI winlator_native_hooks_install(void);
__declspec(dllexport) void WINAPI winlator_native_hooks_uninstall(void);
__declspec(dllexport) BOOL WINAPI winlator_native_hooks_uninstall_checked(void);

/* A per-NVDA-process suspension table, identical in x86 and x64.
 * Each slot is published with pid last; ack fields contain its generation. */
#define WINLATOR_HOOK_PAUSE_SLOTS 8
typedef struct {
    volatile LONG pid, generation, ack_x86, ack_x64;
} WinlatorHookPause;
static inline void winlator_hook_pause_name(wchar_t name[96], DWORD parent_pid) {
    swprintf(name, 96, L"Local\\WinlatorA11yClose-%lu", (unsigned long)parent_pid);
}
__declspec(dllexport) BOOL WINAPI winlator_native_hooks_poll_event(WinlatorHookEvent *out_event);
__declspec(dllexport) void WINAPI winlator_native_hooks_notify_focus_change(HWND hwnd);
__declspec(dllexport) uint64_t WINAPI winlator_native_hooks_get_focus_gen(void);

void winlator_hooks_push_event(const WinlatorHookEvent *evt);
uint64_t winlator_hooks_current_focus_gen(void);
BOOL winlator_hooks_can_process(void);
void winlator_hooks_record_success(void);
void winlator_hooks_record_failure(void);
BOOL winlator_hooks_enter_guard(void);
void winlator_hooks_leave_guard(void);
void winlator_hooks_copy_utf16_safe(wchar_t *dst, size_t dst_cap, const wchar_t *src, size_t src_len);

void native_menu_handle_message(HWND hwnd, UINT msg, WPARAM wParam, LPARAM lParam);
void native_menu_reset_state(void);

void native_edit_handle_message(HWND hwnd, UINT msg, WPARAM wParam, LPARAM lParam);
void native_edit_reset_state(void);

void native_scintilla_handle_message(HWND hwnd, UINT msg, WPARAM wParam, LPARAM lParam);
void native_scintilla_reset_state(void);

#endif
