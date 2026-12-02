/* SPDX-License-Identifier: MIT
 * Targeted Win32 menu hook: tracks WM_MENUSELECT / WM_EXITMENULOOP and
 * queries GetMenuItemInfoW in the HMENU-owning process.
 * Filters separators and '&' mnemonics; never guesses owner-drawn menus.
 */
#include "winlator_native_hooks.h"
#include <string.h>

static BOOL g_menu_active = FALSE;
static HMENU g_last_menu = NULL;
static UINT g_last_item = 0xFFFFFFFFu;

void native_menu_reset_state(void) {
    g_menu_active = FALSE;
    g_last_menu = NULL;
    g_last_item = 0xFFFFFFFFu;
}

static size_t sanitize_menu_label(const wchar_t *src, wchar_t *dst, size_t dst_cap) {
    if (!dst || dst_cap == 0) return 0;
    if (!src) {
        dst[0] = L'\0';
        return 0;
    }

    size_t out = 0;
    size_t max_out = dst_cap - 1;
    for (size_t i = 0; src[i] != L'\0' && out < max_out; i++) {
        wchar_t c = src[i];
        if (c == L'&') {
            if (src[i + 1] == L'&') {
                dst[out++] = L'&';
                i++;
            }
            continue;
        }
        if (c == L'\t') {
            /* Keep shortcut hint separated cleanly by a single space. */
            if (out > 0 && dst[out - 1] != L' ') {
                dst[out++] = L' ';
            }
            continue;
        }
        dst[out++] = c;
    }
    if (out > 0 && dst[out - 1] >= 0xD800 && dst[out - 1] <= 0xDBFF) {
        out--;
    }
    dst[out] = L'\0';
    return out;
}

void native_menu_handle_message(HWND hwnd, UINT msg, WPARAM wParam, LPARAM lParam) {
    if (msg == WM_EXITMENULOOP) {
        if (g_menu_active) {
            WinlatorHookEvent evt;
            memset(&evt, 0, sizeof(evt));
            evt.type = WINLATOR_HOOK_EVT_MENU_EXIT;
            evt.hwnd = (uint64_t)(uintptr_t)hwnd;
            evt.focus_gen = winlator_hooks_current_focus_gen();
            evt.line = -1;
            evt.col = -1;
            winlator_hooks_push_event(&evt);
        }
        native_menu_reset_state();
        return;
    }

    if (msg != WM_MENUSELECT) {
        return;
    }

    UINT item = LOWORD(wParam);
    UINT flags = HIWORD(wParam);
    HMENU hmenu = (HMENU)lParam;

    if (flags == 0xFFFFu && hmenu == NULL) {
        if (g_menu_active) {
            WinlatorHookEvent evt;
            memset(&evt, 0, sizeof(evt));
            evt.type = WINLATOR_HOOK_EVT_MENU_EXIT;
            evt.hwnd = (uint64_t)(uintptr_t)hwnd;
            evt.focus_gen = winlator_hooks_current_focus_gen();
            evt.line = -1;
            evt.col = -1;
            winlator_hooks_push_event(&evt);
        }
        native_menu_reset_state();
        return;
    }

    if (!hmenu) return;
    if (flags & MF_SEPARATOR) return;
    if (flags & MF_OWNERDRAW) return;

    if (g_menu_active && g_last_menu == hmenu && g_last_item == item) {
        return;
    }

    BOOL by_pos = (flags & MF_POPUP) ? TRUE : FALSE;
    wchar_t raw[WINLATOR_HOOK_MAX_TEXT];
    raw[0] = L'\0';

    MENUITEMINFOW mii;
    memset(&mii, 0, sizeof(mii));
    mii.cbSize = sizeof(mii);
    mii.fMask = MIIM_FTYPE | MIIM_STATE | MIIM_STRING | MIIM_SUBMENU;
    mii.dwTypeData = raw;
    mii.cch = WINLATOR_HOOK_MAX_TEXT;

    if (!GetMenuItemInfoW(hmenu, item, by_pos, &mii)) {
        winlator_hooks_record_failure();
        return;
    }

    if (mii.fType & MFT_SEPARATOR) return;
    if (mii.fType & MFT_OWNERDRAW) return;

    wchar_t clean[WINLATOR_HOOK_MAX_TEXT];
    size_t clean_len = sanitize_menu_label(raw, clean, WINLATOR_HOOK_MAX_TEXT);
    if (clean_len == 0) return;

    g_menu_active = TRUE;
    g_last_menu = hmenu;
    g_last_item = item;

    WinlatorHookEvent evt;
    memset(&evt, 0, sizeof(evt));
    evt.type = WINLATOR_HOOK_EVT_MENU_SELECT;
    evt.hwnd = (uint64_t)(uintptr_t)hwnd;
    evt.focus_gen = winlator_hooks_current_focus_gen();
    evt.line = -1;
    evt.col = -1;
    evt.sel_start = (int32_t)item;
    evt.sel_end = (int32_t)flags;
    evt.flags = (mii.hSubMenu != NULL) ? WINLATOR_HOOK_FLAG_SUBMENU : 0u;
    winlator_hooks_copy_utf16_safe(evt.text, WINLATOR_HOOK_MAX_TEXT, clean, clean_len);

    winlator_hooks_push_event(&evt);
    winlator_hooks_record_success();
}
