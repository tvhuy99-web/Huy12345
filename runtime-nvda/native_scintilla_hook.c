/* SPDX-License-Identifier: MIT
 * Targeted Scintilla control hook: reads SCI_GETCURRENTPOS, SCI_GETANCHOR,
 * SCI_GETLINEENDPOSITION, SCI_GETTEXTRANGEFULL (with SCI_GETTEXTRANGE fallback),
 * respects UTF-8/ANSI codepage, and enforces safe buffer bounds.
 */
#include "winlator_native_hooks.h"
#include <limits.h>
#include <string.h>

#define SCI_GETCURRENTPOS      2008
#define SCI_GETANCHOR          2009
#define SCI_GETTEXTRANGEFULL   2039
#define SCI_GETLINEENDPOSITION 2136
#define SCI_GETCODEPAGE        2137
#define SCI_GETTEXTRANGE       2162
#define SCI_LINEFROMPOSITION   2166
#define SCI_POSITIONFROMLINE   2167
#define SC_CP_UTF8             65001

#define NATIVE_SCI_MAX_BYTES   4096

typedef struct {
    LONG cpMin;
    LONG cpMax;
} WinlatorSciCharRange;

typedef struct {
    WinlatorSciCharRange chrg;
    char *lpstrText;
} WinlatorSciTextRange;

typedef struct {
    intptr_t cpMin;
    intptr_t cpMax;
} WinlatorSciCharRangeFull;

typedef struct {
    WinlatorSciCharRangeFull chrg;
    char *lpstrText;
} WinlatorSciTextRangeFull;

static HWND g_last_sci_hwnd = NULL;
static intptr_t g_last_sci_pos = -1;
static intptr_t g_last_sci_anchor = -1;
static intptr_t g_last_sci_line = -1;

void native_scintilla_reset_state(void) {
    g_last_sci_hwnd = NULL;
    g_last_sci_pos = -1;
    g_last_sci_anchor = -1;
    g_last_sci_line = -1;
}

static BOOL is_scintilla_control(HWND hwnd) {
    wchar_t cls[64];
    int len = GetClassNameW(hwnd, cls, 64);
    if (len <= 0) return FALSE;
    return _wcsicmp(cls, L"Scintilla") == 0;
}

static BOOL is_trigger_message(UINT msg) {
    return msg == WM_SETFOCUS || msg == WM_KEYUP || msg == WM_LBUTTONUP || msg == WM_CHAR;
}

static size_t read_scintilla_range(HWND hwnd, intptr_t start, intptr_t end, char *out_buf, size_t cap) {
    if (!out_buf || cap < 2 || end <= start) {
        if (out_buf && cap > 0) out_buf[0] = '\0';
        return 0;
    }

    intptr_t span = end - start;
    if (span > (intptr_t)(cap - 1)) {
        span = (intptr_t)(cap - 1);
        end = start + span;
    }

    out_buf[0] = '\0';
    WinlatorSciTextRangeFull tr_full;
    tr_full.chrg.cpMin = start;
    tr_full.chrg.cpMax = end;
    tr_full.lpstrText = out_buf;

    LRESULT got = SendMessageW(hwnd, SCI_GETTEXTRANGEFULL, 0, (LPARAM)&tr_full);
    if (got <= 0 && start >= 0 && start <= LONG_MAX && end <= LONG_MAX) {
        out_buf[0] = '\0';
        WinlatorSciTextRange tr;
        tr.chrg.cpMin = (LONG)start;
        tr.chrg.cpMax = (LONG)end;
        tr.lpstrText = out_buf;
        got = SendMessageW(hwnd, SCI_GETTEXTRANGE, 0, (LPARAM)&tr);
    }

    out_buf[cap - 1] = '\0';
    if (got <= 0) return 0;
    size_t len = (size_t)got;
    if (len >= cap) len = cap - 1;
    out_buf[len] = '\0';
    return len;
}

static void convert_sci_bytes_to_utf16(HWND hwnd, const char *raw, size_t raw_len,
                                       wchar_t *dst, size_t dst_cap) {
    if (!dst || dst_cap == 0) return;
    if (!raw || raw_len == 0) {
        dst[0] = L'\0';
        return;
    }

    LRESULT sci_cp = SendMessageW(hwnd, SCI_GETCODEPAGE, 0, 0);
    UINT cp = (sci_cp == SC_CP_UTF8) ? CP_UTF8 : (sci_cp > 0 ? (UINT)sci_cp : CP_ACP);

    wchar_t wide[NATIVE_SCI_MAX_BYTES + 1];
    int n = MultiByteToWideChar(cp, 0, raw, (int)raw_len, wide, NATIVE_SCI_MAX_BYTES);
    if (n <= 0 && cp != CP_ACP) {
        n = MultiByteToWideChar(CP_ACP, 0, raw, (int)raw_len, wide, NATIVE_SCI_MAX_BYTES);
    }
    if (n <= 0) {
        dst[0] = L'\0';
        return;
    }
    wide[n] = L'\0';
    winlator_hooks_copy_utf16_safe(dst, dst_cap, wide, (size_t)n);
}

void native_scintilla_handle_message(HWND hwnd, UINT msg, WPARAM wParam, LPARAM lParam) {
    (void)wParam;
    (void)lParam;

    if (!is_trigger_message(msg)) return;
    if (!is_scintilla_control(hwnd)) return;

    intptr_t pos = (intptr_t)SendMessageW(hwnd, SCI_GETCURRENTPOS, 0, 0);
    intptr_t anchor = (intptr_t)SendMessageW(hwnd, SCI_GETANCHOR, 0, 0);
    intptr_t line = (intptr_t)SendMessageW(hwnd, SCI_LINEFROMPOSITION, (WPARAM)pos, 0);
    if (pos < 0) pos = 0;
    if (anchor < 0) anchor = pos;
    if (line < 0) line = 0;

    if (msg != WM_SETFOCUS &&
        g_last_sci_hwnd == hwnd &&
        g_last_sci_pos == pos &&
        g_last_sci_anchor == anchor &&
        g_last_sci_line == line) {
        return;
    }

    g_last_sci_hwnd = hwnd;
    g_last_sci_pos = pos;
    g_last_sci_anchor = anchor;
    g_last_sci_line = line;

    intptr_t line_start = (intptr_t)SendMessageW(hwnd, SCI_POSITIONFROMLINE, (WPARAM)line, 0);
    intptr_t line_end = (intptr_t)SendMessageW(hwnd, SCI_GETLINEENDPOSITION, (WPARAM)line, 0);
    if (line_start < 0) line_start = 0;
    if (line_end < line_start) line_end = line_start;

    intptr_t sel_min = (pos < anchor) ? pos : anchor;
    intptr_t sel_max = (pos > anchor) ? pos : anchor;

    WinlatorHookEvent evt;
    memset(&evt, 0, sizeof(evt));
    evt.hwnd = (uint64_t)(uintptr_t)hwnd;
    evt.focus_gen = winlator_hooks_current_focus_gen();
    evt.line = (int32_t)line;
    evt.col = (pos >= line_start) ? (int32_t)(pos - line_start) : 0;
    evt.sel_start = (int32_t)sel_min;
    evt.sel_end = (int32_t)sel_max;

    char raw[NATIVE_SCI_MAX_BYTES + 1];
    size_t raw_len = 0;
    if (sel_min != sel_max) {
        evt.type = WINLATOR_HOOK_EVT_SCINTILLA_SELECTION;
        raw_len = read_scintilla_range(hwnd, sel_min, sel_max, raw, sizeof(raw));
    } else {
        evt.type = WINLATOR_HOOK_EVT_SCINTILLA_CARET;
        raw_len = read_scintilla_range(hwnd, line_start, line_end, raw, sizeof(raw));
    }

    if (raw_len > 0) {
        convert_sci_bytes_to_utf16(hwnd, raw, raw_len, evt.text, WINLATOR_HOOK_MAX_TEXT);
    }

    winlator_hooks_push_event(&evt);
    winlator_hooks_record_success();
}
