/* SPDX-License-Identifier: MIT
 * Targeted Win32 Edit control hook: tracks EM_GETSEL, line/char/selection
 * with a strict <= 4096 character memory cap, ES_PASSWORD protection
 * (never reads, caches, or sends plaintext for password fields), and
 * UTF-16 surrogate-pair safety.
 */
#include "winlator_native_hooks.h"
#include <string.h>

#define NATIVE_EDIT_MAX_CHARS 4096

static HWND g_last_edit_hwnd = NULL;
static DWORD g_last_sel_start = 0xFFFFFFFFu;
static DWORD g_last_sel_end = 0xFFFFFFFFu;
static int32_t g_last_line = -1;

void native_edit_reset_state(void) {
    g_last_edit_hwnd = NULL;
    g_last_sel_start = 0xFFFFFFFFu;
    g_last_sel_end = 0xFFFFFFFFu;
    g_last_line = -1;
}

static BOOL is_edit_control(HWND hwnd) {
    wchar_t cls[64];
    int len = GetClassNameW(hwnd, cls, 64);
    if (len <= 0) return FALSE;
    return _wcsicmp(cls, L"Edit") == 0 || _wcsnicmp(cls, L"RichEdit", 8) == 0;
}

static BOOL is_password_edit(HWND hwnd) {
    LONG_PTR style = GetWindowLongPtrW(hwnd, GWL_STYLE);
    if (style & ES_PASSWORD) return TRUE;
    if (SendMessageW(hwnd, EM_GETPASSWORDCHAR, 0, 0) != 0) return TRUE;
    return FALSE;
}

static BOOL is_trigger_message(UINT msg) {
    return msg == WM_SETFOCUS || msg == WM_KEYUP || msg == WM_LBUTTONUP || msg == WM_CHAR;
}

static BOOL is_high_surrogate(wchar_t c) {
    return c >= 0xD800 && c <= 0xDBFF;
}

static BOOL is_low_surrogate(wchar_t c) {
    return c >= 0xDC00 && c <= 0xDFFF;
}

static void adjust_surrogate_bounds(const wchar_t *buf, size_t len, size_t *start, size_t *end) {
    if (*start > len) *start = len;
    if (*end > len) *end = len;
    if (*start > *end) {
        size_t tmp = *start;
        *start = *end;
        *end = tmp;
    }
    if (*start > 0 && *start < len && is_low_surrogate(buf[*start]) && is_high_surrogate(buf[*start - 1])) {
        (*start)--;
    }
    if (*end > 0 && *end < len && is_low_surrogate(buf[*end]) && is_high_surrogate(buf[*end - 1])) {
        (*end)++;
    }
}

void native_edit_handle_message(HWND hwnd, UINT msg, WPARAM wParam, LPARAM lParam) {
    (void)wParam;
    (void)lParam;

    if (!is_trigger_message(msg)) return;
    if (!is_edit_control(hwnd)) return;

    /* Check password style BEFORE reading any text or selection. */
    if (is_password_edit(hwnd)) {
        if (g_last_edit_hwnd != hwnd || msg == WM_SETFOCUS) {
            g_last_edit_hwnd = hwnd;
            g_last_sel_start = 0;
            g_last_sel_end = 0;
            g_last_line = 0;

            WinlatorHookEvent evt;
            memset(&evt, 0, sizeof(evt));
            evt.type = WINLATOR_HOOK_EVT_EDIT_CARET;
            evt.hwnd = (uint64_t)(uintptr_t)hwnd;
            evt.focus_gen = winlator_hooks_current_focus_gen();
            evt.line = -1;
            evt.col = -1;
            evt.flags = WINLATOR_HOOK_FLAG_PASSWORD;
            evt.text[0] = L'\0';
            winlator_hooks_push_event(&evt);
            winlator_hooks_record_success();
        }
        return;
    }

    DWORD sel_start = 0;
    DWORD sel_end = 0;
    SendMessageW(hwnd, EM_GETSEL, (WPARAM)&sel_start, (LPARAM)&sel_end);

    int32_t line = (int32_t)SendMessageW(hwnd, EM_LINEFROMCHAR, (WPARAM)sel_end, 0);
    if (line < 0) line = 0;
    LRESULT line_idx_res = SendMessageW(hwnd, EM_LINEINDEX, (WPARAM)line, 0);
    DWORD line_start = (line_idx_res >= 0) ? (DWORD)line_idx_res : 0;
    int32_t col = (sel_end >= line_start) ? (int32_t)(sel_end - line_start) : 0;

    if (msg != WM_SETFOCUS &&
        g_last_edit_hwnd == hwnd &&
        g_last_sel_start == sel_start &&
        g_last_sel_end == sel_end &&
        g_last_line == line) {
        return;
    }

    g_last_edit_hwnd = hwnd;
    g_last_sel_start = sel_start;
    g_last_sel_end = sel_end;
    g_last_line = line;

    wchar_t buf[NATIVE_EDIT_MAX_CHARS + 1];
    buf[0] = L'\0';
    size_t buf_len = 0;
    size_t base_offset = 0;

    LRESULT total_len = SendMessageW(hwnd, WM_GETTEXTLENGTH, 0, 0);
    if (total_len > 0 && total_len <= NATIVE_EDIT_MAX_CHARS) {
        LRESULT got = SendMessageW(hwnd, WM_GETTEXT, (WPARAM)(NATIVE_EDIT_MAX_CHARS + 1), (LPARAM)buf);
        if (got > 0) {
            buf_len = (size_t)got;
            if (buf_len > NATIVE_EDIT_MAX_CHARS) buf_len = NATIVE_EDIT_MAX_CHARS;
            buf[buf_len] = L'\0';
        }
    } else if (total_len > NATIVE_EDIT_MAX_CHARS) {
        /* Large edit control: read only the current line, capped to <= 4096 chars. */
        buf[0] = (wchar_t)NATIVE_EDIT_MAX_CHARS;
        LRESULT got = SendMessageW(hwnd, EM_GETLINE, (WPARAM)line, (LPARAM)buf);
        if (got > 0) {
            buf_len = (size_t)got;
            if (buf_len > NATIVE_EDIT_MAX_CHARS) buf_len = NATIVE_EDIT_MAX_CHARS;
            buf[buf_len] = L'\0';
            base_offset = (size_t)line_start;
        } else {
            buf[0] = L'\0';
        }
    }

    WinlatorHookEvent evt;
    memset(&evt, 0, sizeof(evt));
    evt.hwnd = (uint64_t)(uintptr_t)hwnd;
    evt.focus_gen = winlator_hooks_current_focus_gen();
    evt.line = line;
    evt.col = col;
    evt.sel_start = (int32_t)sel_start;
    evt.sel_end = (int32_t)sel_end;

    if (sel_start != sel_end && buf_len > 0) {
        evt.type = WINLATOR_HOOK_EVT_EDIT_SELECTION;
        size_t s = (sel_start >= base_offset) ? (size_t)(sel_start - base_offset) : 0;
        size_t e = (sel_end >= base_offset) ? (size_t)(sel_end - base_offset) : 0;
        adjust_surrogate_bounds(buf, buf_len, &s, &e);
        if (e > s) {
            winlator_hooks_copy_utf16_safe(evt.text, WINLATOR_HOOK_MAX_TEXT, buf + s, e - s);
        }
    } else {
        evt.type = WINLATOR_HOOK_EVT_EDIT_CARET;
        if (buf_len > 0) {
            size_t line_off = (line_start >= base_offset) ? (size_t)(line_start - base_offset) : 0;
            if (line_off < buf_len) {
                size_t line_end = line_off;
                while (line_end < buf_len && buf[line_end] != L'\r' && buf[line_end] != L'\n') {
                    line_end++;
                }
                winlator_hooks_copy_utf16_safe(evt.text, WINLATOR_HOOK_MAX_TEXT,
                                               buf + line_off, line_end - line_off);
            }
        }
    }

    winlator_hooks_push_event(&evt);
    winlator_hooks_record_success();
}
