/* SPDX-License-Identifier: MIT
 * Core targeted native accessibility hook manager and lock-guarded event ring.
 * Never performs blocking TTS or socket I/O inside hook callbacks.
 */
#include "winlator_native_hooks.h"
#include "hook_exclusions.h"

#define HOOK_RING_CAPACITY 64

static HMODULE g_self = NULL;
static DWORD g_tls_guard = TLS_OUT_OF_INDEXES;

static CRITICAL_SECTION g_ring_lock;
static BOOL g_ring_lock_ready = FALSE;
static WinlatorHookEvent g_ring[HOOK_RING_CAPACITY];
static size_t g_ring_head = 0;
static size_t g_ring_count = 0;

static volatile LONG64 g_seq = 0;
static volatile LONG64 g_focus_gen = 1;
static volatile LONG64 g_last_focus_hwnd = 0;

static HHOOK g_callwnd_hook = NULL;
static HHOOK g_getmsg_hook = NULL;
static DWORD g_hook_tid = 0;

static HookCircuitBreaker g_cb;
static BOOL g_cb_ready = FALSE;

static void ensure_init(void) {
    if (!g_ring_lock_ready) {
        InitializeCriticalSection(&g_ring_lock);
        g_ring_lock_ready = TRUE;
    }
    if (!g_cb_ready) {
        hook_cb_init(&g_cb);
        g_cb_ready = TRUE;
    }
}

BOOL winlator_hooks_enter_guard(void) {
    if (g_tls_guard == TLS_OUT_OF_INDEXES) return FALSE;
    if (TlsGetValue(g_tls_guard) != NULL) return FALSE;
    TlsSetValue(g_tls_guard, (LPVOID)(uintptr_t)1);
    return TRUE;
}

void winlator_hooks_leave_guard(void) {
    if (g_tls_guard != TLS_OUT_OF_INDEXES) {
        TlsSetValue(g_tls_guard, NULL);
    }
}

BOOL winlator_hooks_can_process(void) {
    ensure_init();
    if (hook_kill_switch_active()) return FALSE;
    if (hook_is_excluded_process()) return FALSE;
    if (!hook_is_supported_arch()) return FALSE;
    if (hook_cb_is_open(&g_cb)) return FALSE;
    return TRUE;
}

void winlator_hooks_record_success(void) {
    ensure_init();
    hook_cb_record_success(&g_cb);
}

void winlator_hooks_record_failure(void) {
    ensure_init();
    hook_cb_record_failure(&g_cb);
}

uint64_t winlator_hooks_current_focus_gen(void) {
    return (uint64_t)InterlockedCompareExchange64(&g_focus_gen, 0, 0);
}

void winlator_hooks_copy_utf16_safe(wchar_t *dst, size_t dst_cap, const wchar_t *src, size_t src_len) {
    if (!dst || dst_cap == 0) return;
    if (!src || src_len == 0) {
        dst[0] = L'\0';
        return;
    }

    size_t max_copy = dst_cap - 1;
    size_t n = 0;
    while (n < max_copy && n < src_len && src[n] != L'\0') {
        dst[n] = src[n];
        n++;
    }

    /* Do not split a UTF-16 surrogate pair at the truncation boundary. */
    if (n > 0 && dst[n - 1] >= 0xD800 && dst[n - 1] <= 0xDBFF) {
        n--;
    }
    dst[n] = L'\0';
}

void winlator_hooks_push_event(const WinlatorHookEvent *evt) {
    if (!evt || evt->type == WINLATOR_HOOK_EVT_NONE) return;
    ensure_init();

    WinlatorHookEvent copy = *evt;
    copy.pid = GetCurrentProcessId();
    copy.seq = (uint64_t)InterlockedIncrement64(&g_seq);
    if (copy.focus_gen == 0) {
        copy.focus_gen = winlator_hooks_current_focus_gen();
    }
    copy.text[WINLATOR_HOOK_MAX_TEXT - 1] = L'\0';

    if(copy.flags & WINLATOR_HOOK_FLAG_PASSWORD) {
        memset(copy.text,0,sizeof(copy.text));copy.sel_start=copy.sel_end=0;
    }
    wchar_t name[96];DWORD tid=GetCurrentThreadId();
    winlator_hook_channel_name(name,copy.pid,tid);
    HANDLE mapping=OpenFileMappingW(FILE_MAP_WRITE,FALSE,name);
    if(mapping) {
        WinlatorHookChannel *ch=(WinlatorHookChannel *)MapViewOfFile(mapping,FILE_MAP_WRITE,0,0,sizeof(*ch));
        if(ch) {
            if(InterlockedCompareExchange(&ch->lock,1,0)==0) {
                if(ch->magic==WINLATOR_HOOK_MAGIC && ch->pid==copy.pid && ch->tid==tid &&
                   ch->head<WINLATOR_HOOK_CAPACITY && ch->count<=WINLATOR_HOOK_CAPACITY) {
                    if(ch->count==WINLATOR_HOOK_CAPACITY) {
                        ch->head=(ch->head+1)%WINLATOR_HOOK_CAPACITY;ch->count--;
                    }
                    ch->events[(ch->head+ch->count)%WINLATOR_HOOK_CAPACITY]=copy;ch->count++;
                }
                InterlockedExchange(&ch->lock,0);
            }
            UnmapViewOfFile(ch);
        }
        CloseHandle(mapping);
    }
    if(!TryEnterCriticalSection(&g_ring_lock))return;
    if (g_ring_count == HOOK_RING_CAPACITY) {
        g_ring_head = (g_ring_head + 1) % HOOK_RING_CAPACITY;
        g_ring_count--;
    }
    size_t tail = (g_ring_head + g_ring_count) % HOOK_RING_CAPACITY;
    g_ring[tail] = copy;
    g_ring_count++;
    LeaveCriticalSection(&g_ring_lock);
}

/* Menu messages are delivered synchronously. Never query Edit/Scintilla
 * from a sent-message hook: Wine may still own a marshalling buffer during
 * focus changes, modal dialog teardown, or nested control notifications.
 * Sample text from the GUI thread only after a queued message is removed.
 */
static LRESULT CALLBACK callwnd_proc(int code, WPARAM wParam, LPARAM lParam) {
    if (code >= 0 && lParam != 0) {
        const CWPSTRUCT *cwp = (const CWPSTRUCT *)lParam;
        if ((cwp->message==WM_MENUSELECT || cwp->message==WM_EXITMENULOOP) &&
            cwp->hwnd && winlator_hooks_enter_guard()) {
            if (GetWindowThreadProcessId(cwp->hwnd,NULL)==GetCurrentThreadId() &&
                hook_is_foreground_thread_safe(cwp->hwnd) && winlator_hooks_can_process())
                native_menu_handle_message(cwp->hwnd,cwp->message,cwp->wParam,cwp->lParam);
            winlator_hooks_leave_guard();
        }
    }
    return CallNextHookEx(NULL,code,wParam,lParam);
}
static LRESULT CALLBACK getmsg_proc(int code, WPARAM wParam, LPARAM lParam) {
    if(code==HC_ACTION && wParam==PM_REMOVE && lParam && winlator_hooks_enter_guard()) {
        const MSG *msg=(const MSG *)lParam;
        HWND focus=GetFocus();
        HWND previous=(HWND)(uintptr_t)InterlockedCompareExchange64(&g_last_focus_hwnd,0,0);
        BOOL changed=focus!=previous;
        BOOL released=(msg->hwnd==focus &&
            (msg->message==WM_KEYUP || msg->message==WM_LBUTTONUP));
        if(changed || released) {
            if(changed)winlator_native_hooks_notify_focus_change(focus);
            if(focus && GetWindowThreadProcessId(focus,NULL)==GetCurrentThreadId() &&
               hook_is_foreground_thread_safe(focus) && winlator_hooks_can_process()) {
                /* On key/mouse release the preceding input has already been
                 * dispatched. Focus transition sampling also happens here,
                 * never inside WM_SETFOCUS/WM_KILLFOCUS processing. */
                UINT trigger=changed?WM_SETFOCUS:msg->message;
                native_edit_handle_message(focus,trigger,msg->wParam,msg->lParam);
                native_scintilla_handle_message(focus,trigger,msg->wParam,msg->lParam);
            }
        }
        winlator_hooks_leave_guard();
    }
    return CallNextHookEx(NULL,code,wParam,lParam);
}

__declspec(dllexport) void WINAPI winlator_native_hooks_notify_focus_change(HWND hwnd) {
    LONG64 next = (LONG64)(uintptr_t)hwnd;
    LONG64 prev = InterlockedExchange64(&g_last_focus_hwnd, next);
    if (prev != next) {
        InterlockedIncrement64(&g_focus_gen);
        native_menu_reset_state();
        native_edit_reset_state();
        native_scintilla_reset_state();
    }
}

__declspec(dllexport) uint64_t WINAPI winlator_native_hooks_get_focus_gen(void) {
    return winlator_hooks_current_focus_gen();
}

__declspec(dllexport) BOOL WINAPI winlator_native_hooks_install(void) {
    return winlator_native_hooks_install_thread(GetCurrentThreadId());
}
__declspec(dllexport) BOOL WINAPI winlator_native_hooks_install_thread(DWORD tid) {
    ensure_init();
    if(!tid)return FALSE;
    if (!winlator_hooks_can_process()) {
        winlator_native_hooks_uninstall();
        return FALSE;
    }

    if (g_callwnd_hook && g_getmsg_hook && g_hook_tid == tid) {
        return TRUE;
    }

    winlator_native_hooks_uninstall();

    g_callwnd_hook = SetWindowsHookExW(WH_CALLWNDPROC, callwnd_proc, g_self, tid);
    g_getmsg_hook = SetWindowsHookExW(WH_GETMESSAGE, getmsg_proc, g_self, tid);
    if (!g_callwnd_hook || !g_getmsg_hook) {
        winlator_native_hooks_uninstall();
        winlator_hooks_record_failure();
        return FALSE;
    }

    g_hook_tid = tid;
    winlator_hooks_record_success();
    return TRUE;
}

__declspec(dllexport) void WINAPI winlator_native_hooks_uninstall(void) {
    if (g_callwnd_hook) {
        UnhookWindowsHookEx(g_callwnd_hook);
        g_callwnd_hook = NULL;
    }
    if (g_getmsg_hook) {
        UnhookWindowsHookEx(g_getmsg_hook);
        g_getmsg_hook = NULL;
    }
    g_hook_tid = 0;

    native_menu_reset_state();
    native_edit_reset_state();
    native_scintilla_reset_state();

    if (g_ring_lock_ready) {
        EnterCriticalSection(&g_ring_lock);
        g_ring_head = 0;
        g_ring_count = 0;
        LeaveCriticalSection(&g_ring_lock);
    }
}

__declspec(dllexport) BOOL WINAPI winlator_native_hooks_poll_event(WinlatorHookEvent *out_event) {
    if (!out_event) return FALSE;
    ensure_init();

    BOOL found = FALSE;
    EnterCriticalSection(&g_ring_lock);
    if (g_ring_count > 0) {
        *out_event = g_ring[g_ring_head];
        g_ring_head = (g_ring_head + 1) % HOOK_RING_CAPACITY;
        g_ring_count--;
        found = TRUE;
    }
    LeaveCriticalSection(&g_ring_lock);
    return found;
}

BOOL WINAPI DllMain(HINSTANCE instance, DWORD reason, LPVOID reserved) {
    (void)reserved;
    if (reason == DLL_PROCESS_ATTACH) {
        DisableThreadLibraryCalls(instance);
        g_self = instance;
        g_tls_guard = TlsAlloc();
        ensure_init();
    } else if (reason == DLL_PROCESS_DETACH) {
        /* Host owns hook handles and uninstalls explicitly. Loader-lock
         * teardown in an injected process must not call USER32 or wait. */
        if (reserved) return TRUE;
        if (g_tls_guard != TLS_OUT_OF_INDEXES) {
            TlsFree(g_tls_guard);
            g_tls_guard = TLS_OUT_OF_INDEXES;
        }
        if (g_ring_lock_ready) {
            DeleteCriticalSection(&g_ring_lock);
            g_ring_lock_ready = FALSE;
        }
    }
    return TRUE;
}
