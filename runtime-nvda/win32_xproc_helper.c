/* SPDX-License-Identifier: MIT
 * Cross-process Win32 common control reader (same-architecture helper).
 * Uses only standard Win32 APIs (OpenProcess with minimal rights,
 * VirtualAllocEx/WriteProcessMemory/ReadProcessMemory, SendMessageTimeoutW).
 * Never injects DLLs or calls CreateRemoteThread.
 */
#ifndef _WIN32_WINNT
#define _WIN32_WINNT 0x0600
#endif
#define UNICODE
#define _UNICODE
#define WIN32_LEAN_AND_MEAN

#include <windows.h>
#include <commctrl.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define MAX_TEXT_WCHARS 1024
#define LV_MAX_COLS 16
#define LV_COL_WCHARS 256
#define TV_MAX_DEPTH 32
#define SB_MAX_PARTS 64
#define HD_MAX_ITEMS 64
#define TB_MAX_BUTTONS 64
#define DEFAULT_TIMEOUT_MS 500

#ifndef IMAGE_FILE_MACHINE_UNKNOWN
#define IMAGE_FILE_MACHINE_UNKNOWN 0x0000
#endif
#ifndef IMAGE_FILE_MACHINE_I386
#define IMAGE_FILE_MACHINE_I386 0x014c
#endif
#ifndef IMAGE_FILE_MACHINE_AMD64
#define IMAGE_FILE_MACHINE_AMD64 0x8664
#endif
#ifndef IMAGE_FILE_MACHINE_ARM64
#define IMAGE_FILE_MACHINE_ARM64 0xAA64
#endif

typedef BOOL(WINAPI *PFN_ISWOW64PROCESS)(HANDLE, PBOOL);
typedef BOOL(WINAPI *PFN_ISWOW64PROCESS2)(HANDLE, USHORT *, USHORT *);

static void print_json_str(const char *s) {
    putchar('"');
    for (const unsigned char *p = (const unsigned char *)s; *p; ++p) {
        unsigned char c = *p;
        switch (c) {
            case '"':  fputs("\\\"", stdout); break;
            case '\\': fputs("\\\\", stdout); break;
            case '\b': fputs("\\b", stdout);  break;
            case '\f': fputs("\\f", stdout);  break;
            case '\n': fputs("\\n", stdout);  break;
            case '\r': fputs("\\r", stdout);  break;
            case '\t': fputs("\\t", stdout);  break;
            default:
                if (c < 0x20) {
                    printf("\\u%04x", (unsigned int)c);
                } else {
                    putchar((int)c);
                }
                break;
        }
    }
    putchar('"');
}

static void print_json_wstr(const WCHAR *ws) {
    char utf8[MAX_TEXT_WCHARS * 4 + 4];
    if (!ws || !ws[0]) {
        fputs("\"\"", stdout);
        return;
    }
    int n = WideCharToMultiByte(CP_UTF8, 0, ws, -1, utf8, (int)sizeof(utf8), NULL, NULL);
    if (n <= 0) {
        fputs("\"\"", stdout);
        return;
    }
    utf8[sizeof(utf8) - 1] = '\0';
    print_json_str(utf8);
}

static void print_error(const char *msg) {
    fputs("{\"ok\":false,\"error\":", stdout);
    print_json_str(msg);
    fputs("}\n", stdout);
}

static BOOL send_msg_timeout(HWND hwnd, UINT msg, WPARAM wp, LPARAM lp,
                             DWORD timeout_ms, DWORD_PTR *out_res, BOOL *out_timed_out) {
    DWORD_PTR res = 0;
    SetLastError(0);
    LRESULT ok = SendMessageTimeoutW(hwnd, msg, wp, lp,
                                     SMTO_ABORTIFHUNG | SMTO_BLOCK,
                                     timeout_ms, &res);
    if (ok == 0) {
        if (out_timed_out && GetLastError() == ERROR_TIMEOUT) {
            *out_timed_out = TRUE;
        }
        return FALSE;
    }
    if (out_res) {
        *out_res = res;
    }
    return TRUE;
}

static HANDLE open_window_process(HWND hwnd, DWORD *out_pid) {
    DWORD pid = 0;
    if (!IsWindow(hwnd)) {
        return NULL;
    }
    GetWindowThreadProcessId(hwnd, &pid);
    if (pid == 0) {
        return NULL;
    }
    if (out_pid) {
        *out_pid = pid;
    }
    return OpenProcess(PROCESS_VM_OPERATION | PROCESS_VM_READ |
                       PROCESS_VM_WRITE | PROCESS_QUERY_LIMITED_INFORMATION,
                       FALSE, pid);
}

static const char *machine_to_arch(USHORT machine, int *out_bits) {
    switch (machine) {
        case IMAGE_FILE_MACHINE_I386:
            *out_bits = 32;
            return "x86";
        case IMAGE_FILE_MACHINE_AMD64:
            *out_bits = 64;
            return "x64";
        case IMAGE_FILE_MACHINE_ARM64:
            *out_bits = 64;
            return "arm64";
        default:
            *out_bits = 0;
            return "unknown";
    }
}

static void handle_arch(const char *arg) {
    char *end = NULL;
    unsigned long pid_ul = strtoul(arg, &end, 0);
    if (arg[0] == '\0' || (end && *end != '\0') || pid_ul == 0) {
        print_error("invalid_pid");
        return;
    }
    DWORD pid = (DWORD)pid_ul;
    HANDLE hProc = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, FALSE, pid);
    if (!hProc) {
        print_error("open_process_failed");
        return;
    }

    const char *arch = "unknown";
    int bits = 0;
    HMODULE hKernel = GetModuleHandleW(L"kernel32.dll");
    PFN_ISWOW64PROCESS2 pIsWow64Process2 = NULL;
    if (hKernel) {
        pIsWow64Process2 = (PFN_ISWOW64PROCESS2)(void *)GetProcAddress(hKernel, "IsWow64Process2");
    }

    if (pIsWow64Process2) {
        USHORT proc_machine = IMAGE_FILE_MACHINE_UNKNOWN;
        USHORT native_machine = IMAGE_FILE_MACHINE_UNKNOWN;
        if (pIsWow64Process2(hProc, &proc_machine, &native_machine)) {
            USHORT target = (proc_machine != IMAGE_FILE_MACHINE_UNKNOWN) ? proc_machine : native_machine;
            arch = machine_to_arch(target, &bits);
        }
    } else {
        PFN_ISWOW64PROCESS pIsWow64Process = NULL;
        if (hKernel) {
            pIsWow64Process = (PFN_ISWOW64PROCESS)(void *)GetProcAddress(hKernel, "IsWow64Process");
        }
        SYSTEM_INFO si;
        ZeroMemory(&si, sizeof(si));
        GetNativeSystemInfo(&si);
        BOOL is_wow64 = FALSE;
        if (pIsWow64Process && pIsWow64Process(hProc, &is_wow64) && is_wow64) {
            arch = "x86";
            bits = 32;
        } else if (si.wProcessorArchitecture == PROCESSOR_ARCHITECTURE_AMD64) {
            arch = "x64";
            bits = 64;
        } else if (si.wProcessorArchitecture == PROCESSOR_ARCHITECTURE_ARM64) {
            arch = "arm64";
            bits = 64;
        } else if (si.wProcessorArchitecture == PROCESSOR_ARCHITECTURE_INTEL) {
            arch = "x86";
            bits = 32;
        }
    }

    CloseHandle(hProc);
    if (bits == 0) {
        print_error("arch_query_failed");
        return;
    }
    printf("{\"ok\":true,\"pid\":%lu,\"arch\":", (unsigned long)pid);
    print_json_str(arch);
    printf(",\"bits\":%d}\n", bits);
}

static BOOL parse_hwnd(const char *arg, HWND *out_hwnd) {
    char *end = NULL;
    if (!arg || arg[0] == '\0') {
        return FALSE;
    }
    unsigned long long val = strtoull(arg, &end, 0);
    if (end && *end != '\0') {
        return FALSE;
    }
    if (val == 0) {
        return FALSE;
    }
    *out_hwnd = (HWND)(uintptr_t)val;
    return TRUE;
}

/* Remote memory lifecycle rule:
 * Only call VirtualFreeEx when SendMessageTimeoutW succeeds.
 * If SendMessageTimeoutW fails/times out, do NOT free immediately so a
 * slow target process waking up later will not fault on freed memory.
 */
static void handle_listview(HWND hwnd) {
    HANDLE hProc = open_window_process(hwnd, NULL);
    if (!hProc) {
        print_error("open_process_failed");
        return;
    }

    DWORD_PTR total_res = 0, sel_count_res = 0, focus_res = 0, sel_res = 0, hdr_res = 0;
    if (!send_msg_timeout(hwnd, LVM_GETITEMCOUNT, 0, 0, DEFAULT_TIMEOUT_MS, &total_res, NULL) ||
        !send_msg_timeout(hwnd, LVM_GETSELECTEDCOUNT, 0, 0, DEFAULT_TIMEOUT_MS, &sel_count_res, NULL) ||
        !send_msg_timeout(hwnd, LVM_GETNEXTITEM, (WPARAM)-1, MAKELPARAM(LVNI_FOCUSED, 0), DEFAULT_TIMEOUT_MS, &focus_res, NULL) ||
        !send_msg_timeout(hwnd, LVM_GETNEXTITEM, (WPARAM)-1, MAKELPARAM(LVNI_SELECTED, 0), DEFAULT_TIMEOUT_MS, &sel_res, NULL)) {
        CloseHandle(hProc);
        print_error("send_message_timeout");
        return;
    }

    int total_count = (int)(INT_PTR)total_res;
    int selected_count = (int)(INT_PTR)sel_count_res;
    int focused_index = (int)(INT_PTR)focus_res;
    int selected_index = (int)(INT_PTR)sel_res;

    BOOL is_focused = FALSE;
    BOOL is_selected = FALSE;
    if (focused_index >= 0) {
        DWORD_PTR state_res = 0;
        if (send_msg_timeout(hwnd, LVM_GETITEMSTATE, (WPARAM)focused_index,
                             LVIS_FOCUSED | LVIS_SELECTED, DEFAULT_TIMEOUT_MS, &state_res, NULL)) {
            is_focused = (state_res & LVIS_FOCUSED) != 0;
            is_selected = (state_res & LVIS_SELECTED) != 0;
        }
    }

    int col_count = 1;
    if (send_msg_timeout(hwnd, LVM_GETHEADER, 0, 0, DEFAULT_TIMEOUT_MS, &hdr_res, NULL) && hdr_res != 0) {
        DWORD_PTR hcount = 0;
        if (send_msg_timeout((HWND)(uintptr_t)hdr_res, HDM_GETITEMCOUNT, 0, 0, DEFAULT_TIMEOUT_MS, &hcount, NULL)) {
            int hc = (int)(INT_PTR)hcount;
            if (hc > 0) {
                col_count = (hc > LV_MAX_COLS) ? LV_MAX_COLS : hc;
            }
        }
    }

    WCHAR cols[LV_MAX_COLS][LV_COL_WCHARS];
    ZeroMemory(cols, sizeof(cols));
    int read_cols = 0;

    if (focused_index >= 0) {
        typedef struct {
            LVITEMW item;
            WCHAR text[LV_COL_WCHARS];
        } REMOTE_LV;

        REMOTE_LV *remote = (REMOTE_LV *)VirtualAllocEx(
            hProc, NULL, sizeof(REMOTE_LV), MEM_COMMIT | MEM_RESERVE, PAGE_READWRITE);
        if (!remote) {
            CloseHandle(hProc);
            print_error("virtual_alloc_failed");
            return;
        }

        BOOL all_msg_ok = TRUE;
        for (int c = 0; c < col_count; ++c) {
            LVITEMW local_item;
            ZeroMemory(&local_item, sizeof(local_item));
            local_item.mask = LVIF_TEXT;
            local_item.iItem = focused_index;
            local_item.iSubItem = c;
            local_item.pszText = remote->text;
            local_item.cchTextMax = LV_COL_WCHARS;

            WCHAR empty_w = L'\0';
            if (!WriteProcessMemory(hProc, &remote->item, &local_item, sizeof(local_item), NULL) ||
                !WriteProcessMemory(hProc, remote->text, &empty_w, sizeof(empty_w), NULL)) {
                break;
            }

            DWORD_PTR msg_res = 0;
            if (!send_msg_timeout(hwnd, LVM_GETITEMTEXTW, (WPARAM)focused_index,
                                  (LPARAM)&remote->item, DEFAULT_TIMEOUT_MS, &msg_res, NULL)) {
                all_msg_ok = FALSE;
                break;
            }
            if (!ReadProcessMemory(hProc, remote->text, cols[c], sizeof(cols[c]), NULL)) {
                break;
            }
            cols[c][LV_COL_WCHARS - 1] = L'\0';
            read_cols = c + 1;
        }

        if (all_msg_ok) {
            VirtualFreeEx(hProc, remote, 0, MEM_RELEASE);
        } else {
            CloseHandle(hProc);
            print_error("send_message_timeout");
            return;
        }
    }

    CloseHandle(hProc);

    printf("{\"ok\":true,\"control\":\"listview\",\"count\":%d,\"selected_count\":%d,"
           "\"focused_index\":%d,\"selected_index\":%d,"
           "\"focused\":%s,\"selected\":%s,\"columns\":[",
           total_count, selected_count, focused_index, selected_index,
           is_focused ? "true" : "false", is_selected ? "true" : "false");
    for (int i = 0; i < read_cols; ++i) {
        if (i > 0) putchar(',');
        print_json_wstr(cols[i]);
    }
    fputs("]}\n", stdout);
}

static void handle_treeview(HWND hwnd) {
    HANDLE hProc = open_window_process(hwnd, NULL);
    if (!hProc) {
        print_error("open_process_failed");
        return;
    }

    DWORD_PTR sel_res = 0;
    if (!send_msg_timeout(hwnd, TVM_GETNEXTITEM, TVGN_CARET, 0, DEFAULT_TIMEOUT_MS, &sel_res, NULL)) {
        CloseHandle(hProc);
        print_error("send_message_timeout");
        return;
    }

    HTREEITEM hSel = (HTREEITEM)(uintptr_t)sel_res;
    if (!hSel) {
        CloseHandle(hProc);
        fputs("{\"ok\":true,\"control\":\"treeview\",\"has_selection\":false}\n", stdout);
        return;
    }

    typedef struct {
        TVITEMW item;
        WCHAR text[MAX_TEXT_WCHARS];
    } REMOTE_TV;

    REMOTE_TV *remote = (REMOTE_TV *)VirtualAllocEx(
        hProc, NULL, sizeof(REMOTE_TV), MEM_COMMIT | MEM_RESERVE, PAGE_READWRITE);
    if (!remote) {
        CloseHandle(hProc);
        print_error("virtual_alloc_failed");
        return;
    }

    TVITEMW local_item;
    ZeroMemory(&local_item, sizeof(local_item));
    local_item.mask = TVIF_TEXT | TVIF_STATE | TVIF_CHILDREN | TVIF_HANDLE;
    local_item.hItem = hSel;
    local_item.pszText = remote->text;
    local_item.cchTextMax = MAX_TEXT_WCHARS;
    local_item.stateMask = TVIS_EXPANDED | TVIS_SELECTED;

    WCHAR empty_w = L'\0';
    if (!WriteProcessMemory(hProc, &remote->item, &local_item, sizeof(local_item), NULL) ||
        !WriteProcessMemory(hProc, remote->text, &empty_w, sizeof(empty_w), NULL)) {
        VirtualFreeEx(hProc, remote, 0, MEM_RELEASE);
        CloseHandle(hProc);
        print_error("write_process_memory_failed");
        return;
    }

    DWORD_PTR get_res = 0;
    if (!send_msg_timeout(hwnd, TVM_GETITEMW, 0, (LPARAM)&remote->item,
                          DEFAULT_TIMEOUT_MS, &get_res, NULL)) {
        /* Do NOT VirtualFreeEx on timeout/failure */
        CloseHandle(hProc);
        print_error("send_message_timeout");
        return;
    }

    TVITEMW out_item;
    WCHAR text[MAX_TEXT_WCHARS];
    ZeroMemory(&out_item, sizeof(out_item));
    ZeroMemory(text, sizeof(text));
    BOOL read_ok = ReadProcessMemory(hProc, &remote->item, &out_item, sizeof(out_item), NULL) &&
                   ReadProcessMemory(hProc, remote->text, text, sizeof(text), NULL);
    VirtualFreeEx(hProc, remote, 0, MEM_RELEASE);
    text[MAX_TEXT_WCHARS - 1] = L'\0';

    if (!read_ok) {
        CloseHandle(hProc);
        print_error("read_process_memory_failed");
        return;
    }

    int level = 0;
    HTREEITEM cur = hSel;
    while (cur && level < TV_MAX_DEPTH) {
        DWORD_PTR parent_res = 0;
        if (!send_msg_timeout(hwnd, TVM_GETNEXTITEM, TVGN_PARENT, (LPARAM)cur,
                              DEFAULT_TIMEOUT_MS, &parent_res, NULL)) {
            break;
        }
        HTREEITEM parent = (HTREEITEM)(uintptr_t)parent_res;
        if (!parent) {
            break;
        }
        ++level;
        cur = parent;
    }

    CloseHandle(hProc);

    BOOL has_children = out_item.cChildren > 0;
    BOOL expanded = (out_item.state & TVIS_EXPANDED) != 0;
    BOOL collapsed = has_children && !expanded;
    BOOL selected = (out_item.state & TVIS_SELECTED) != 0;

    fputs("{\"ok\":true,\"control\":\"treeview\",\"has_selection\":true,\"text\":", stdout);
    print_json_wstr(text);
    printf(",\"expanded\":%s,\"collapsed\":%s,\"selected\":%s,\"has_children\":%s,\"level\":%d}\n",
           expanded ? "true" : "false",
           collapsed ? "true" : "false",
           selected ? "true" : "false",
           has_children ? "true" : "false",
           level);
}

static void handle_tab(HWND hwnd) {
    HANDLE hProc = open_window_process(hwnd, NULL);
    if (!hProc) {
        print_error("open_process_failed");
        return;
    }

    DWORD_PTR count_res = 0, cur_res = 0;
    if (!send_msg_timeout(hwnd, TCM_GETITEMCOUNT, 0, 0, DEFAULT_TIMEOUT_MS, &count_res, NULL) ||
        !send_msg_timeout(hwnd, TCM_GETCURSEL, 0, 0, DEFAULT_TIMEOUT_MS, &cur_res, NULL)) {
        CloseHandle(hProc);
        print_error("send_message_timeout");
        return;
    }

    int count = (int)(INT_PTR)count_res;
    int current = (int)(INT_PTR)cur_res;
    WCHAR text[MAX_TEXT_WCHARS];
    ZeroMemory(text, sizeof(text));

    if (current >= 0) {
        typedef struct {
            TCITEMW item;
            WCHAR text[MAX_TEXT_WCHARS];
        } REMOTE_TC;

        REMOTE_TC *remote = (REMOTE_TC *)VirtualAllocEx(
            hProc, NULL, sizeof(REMOTE_TC), MEM_COMMIT | MEM_RESERVE, PAGE_READWRITE);
        if (!remote) {
            CloseHandle(hProc);
            print_error("virtual_alloc_failed");
            return;
        }

        TCITEMW local_item;
        ZeroMemory(&local_item, sizeof(local_item));
        local_item.mask = TCIF_TEXT;
        local_item.pszText = remote->text;
        local_item.cchTextMax = MAX_TEXT_WCHARS;

        WCHAR empty_w = L'\0';
        if (!WriteProcessMemory(hProc, &remote->item, &local_item, sizeof(local_item), NULL) ||
            !WriteProcessMemory(hProc, remote->text, &empty_w, sizeof(empty_w), NULL)) {
            VirtualFreeEx(hProc, remote, 0, MEM_RELEASE);
            CloseHandle(hProc);
            print_error("write_process_memory_failed");
            return;
        }

        DWORD_PTR get_res = 0;
        if (!send_msg_timeout(hwnd, TCM_GETITEMW, (WPARAM)current, (LPARAM)&remote->item,
                              DEFAULT_TIMEOUT_MS, &get_res, NULL)) {
            CloseHandle(hProc);
            print_error("send_message_timeout");
            return;
        }
        ReadProcessMemory(hProc, remote->text, text, sizeof(text), NULL);
        VirtualFreeEx(hProc, remote, 0, MEM_RELEASE);
        text[MAX_TEXT_WCHARS - 1] = L'\0';
    }

    CloseHandle(hProc);
    printf("{\"ok\":true,\"control\":\"tab\",\"count\":%d,\"current\":%d,\"text\":", count, current);
    print_json_wstr(text);
    fputs("}\n", stdout);
}

static void handle_statusbar(HWND hwnd) {
    HANDLE hProc = open_window_process(hwnd, NULL);
    if (!hProc) {
        print_error("open_process_failed");
        return;
    }

    DWORD_PTR parts_res = 0;
    if (!send_msg_timeout(hwnd, SB_GETPARTS, 0, 0, DEFAULT_TIMEOUT_MS, &parts_res, NULL)) {
        CloseHandle(hProc);
        print_error("send_message_timeout");
        return;
    }

    int parts = (int)(INT_PTR)parts_res;
    if (parts < 0) parts = 0;
    if (parts > SB_MAX_PARTS) parts = SB_MAX_PARTS;

    WCHAR *remote_text = (WCHAR *)VirtualAllocEx(
        hProc, NULL, sizeof(WCHAR) * MAX_TEXT_WCHARS, MEM_COMMIT | MEM_RESERVE, PAGE_READWRITE);
    if (!remote_text) {
        CloseHandle(hProc);
        print_error("virtual_alloc_failed");
        return;
    }

    WCHAR texts[SB_MAX_PARTS][MAX_TEXT_WCHARS];
    ZeroMemory(texts, sizeof(texts));
    BOOL all_msg_ok = TRUE;

    for (int i = 0; i < parts; ++i) {
        DWORD_PTR len_res = 0;
        if (!send_msg_timeout(hwnd, SB_GETTEXTLENGTHW, (WPARAM)i, 0,
                              DEFAULT_TIMEOUT_MS, &len_res, NULL)) {
            all_msg_ok = FALSE;
            break;
        }
        WORD len = LOWORD((DWORD)len_res);
        if (len == 0) {
            continue;
        }
        if (len >= MAX_TEXT_WCHARS) {
            continue;
        }
        WCHAR empty_w = L'\0';
        WriteProcessMemory(hProc, remote_text, &empty_w, sizeof(empty_w), NULL);

        DWORD_PTR txt_res = 0;
        if (!send_msg_timeout(hwnd, SB_GETTEXTW, (WPARAM)i, (LPARAM)remote_text,
                              DEFAULT_TIMEOUT_MS, &txt_res, NULL)) {
            all_msg_ok = FALSE;
            break;
        }
        SIZE_T bytes_to_read = (SIZE_T)(len + 1) * sizeof(WCHAR);
        if (bytes_to_read > sizeof(texts[i])) {
            bytes_to_read = sizeof(texts[i]);
        }
        ReadProcessMemory(hProc, remote_text, texts[i], bytes_to_read, NULL);
        texts[i][MAX_TEXT_WCHARS - 1] = L'\0';
    }

    if (all_msg_ok) {
        VirtualFreeEx(hProc, remote_text, 0, MEM_RELEASE);
    } else {
        CloseHandle(hProc);
        print_error("send_message_timeout");
        return;
    }

    CloseHandle(hProc);
    printf("{\"ok\":true,\"control\":\"statusbar\",\"parts_count\":%d,\"parts\":[", parts);
    for (int i = 0; i < parts; ++i) {
        if (i > 0) putchar(',');
        print_json_wstr(texts[i]);
    }
    fputs("]}\n", stdout);
}

static void handle_header(HWND hwnd) {
    HANDLE hProc = open_window_process(hwnd, NULL);
    if (!hProc) {
        print_error("open_process_failed");
        return;
    }

    DWORD_PTR count_res = 0;
    if (!send_msg_timeout(hwnd, HDM_GETITEMCOUNT, 0, 0, DEFAULT_TIMEOUT_MS, &count_res, NULL)) {
        CloseHandle(hProc);
        print_error("send_message_timeout");
        return;
    }

    int count = (int)(INT_PTR)count_res;
    if (count < 0) count = 0;
    if (count > HD_MAX_ITEMS) count = HD_MAX_ITEMS;

    typedef struct {
        HDITEMW item;
        WCHAR text[MAX_TEXT_WCHARS];
    } REMOTE_HD;

    REMOTE_HD *remote = (REMOTE_HD *)VirtualAllocEx(
        hProc, NULL, sizeof(REMOTE_HD), MEM_COMMIT | MEM_RESERVE, PAGE_READWRITE);
    if (!remote) {
        CloseHandle(hProc);
        print_error("virtual_alloc_failed");
        return;
    }

    WCHAR texts[HD_MAX_ITEMS][MAX_TEXT_WCHARS];
    ZeroMemory(texts, sizeof(texts));
    BOOL all_msg_ok = TRUE;

    for (int i = 0; i < count; ++i) {
        HDITEMW local_item;
        ZeroMemory(&local_item, sizeof(local_item));
        local_item.mask = HDI_TEXT;
        local_item.pszText = remote->text;
        local_item.cchTextMax = MAX_TEXT_WCHARS;

        WCHAR empty_w = L'\0';
        if (!WriteProcessMemory(hProc, &remote->item, &local_item, sizeof(local_item), NULL) ||
            !WriteProcessMemory(hProc, remote->text, &empty_w, sizeof(empty_w), NULL)) {
            break;
        }

        DWORD_PTR get_res = 0;
        if (!send_msg_timeout(hwnd, HDM_GETITEMW, (WPARAM)i, (LPARAM)&remote->item,
                              DEFAULT_TIMEOUT_MS, &get_res, NULL)) {
            all_msg_ok = FALSE;
            break;
        }
        ReadProcessMemory(hProc, remote->text, texts[i], sizeof(texts[i]), NULL);
        texts[i][MAX_TEXT_WCHARS - 1] = L'\0';
    }

    if (all_msg_ok) {
        VirtualFreeEx(hProc, remote, 0, MEM_RELEASE);
    } else {
        CloseHandle(hProc);
        print_error("send_message_timeout");
        return;
    }

    CloseHandle(hProc);
    printf("{\"ok\":true,\"control\":\"header\",\"count\":%d,\"columns\":[", count);
    for (int i = 0; i < count; ++i) {
        if (i > 0) putchar(',');
        print_json_wstr(texts[i]);
    }
    fputs("]}\n", stdout);
}

static void handle_toolbar(HWND hwnd) {
    HANDLE hProc = open_window_process(hwnd, NULL);
    if (!hProc) {
        print_error("open_process_failed");
        return;
    }

    DWORD_PTR count_res = 0;
    if (!send_msg_timeout(hwnd, TB_BUTTONCOUNT, 0, 0, DEFAULT_TIMEOUT_MS, &count_res, NULL)) {
        CloseHandle(hProc);
        print_error("send_message_timeout");
        return;
    }

    int count = (int)(INT_PTR)count_res;
    if (count < 0) count = 0;
    if (count > TB_MAX_BUTTONS) count = TB_MAX_BUTTONS;

    typedef struct {
        TBBUTTON btn;
        WCHAR text[MAX_TEXT_WCHARS];
    } REMOTE_TB;

    REMOTE_TB *remote = (REMOTE_TB *)VirtualAllocEx(
        hProc, NULL, sizeof(REMOTE_TB), MEM_COMMIT | MEM_RESERVE, PAGE_READWRITE);
    if (!remote) {
        CloseHandle(hProc);
        print_error("virtual_alloc_failed");
        return;
    }

    typedef struct {
        int id;
        BOOL enabled;
        BOOL checked;
        WCHAR text[MAX_TEXT_WCHARS];
    } BTN_INFO;

    BTN_INFO infos[TB_MAX_BUTTONS];
    ZeroMemory(infos, sizeof(infos));
    int parsed = 0;
    BOOL all_msg_ok = TRUE;

    for (int i = 0; i < count; ++i) {
        DWORD_PTR btn_res = 0;
        if (!send_msg_timeout(hwnd, TB_GETBUTTON, (WPARAM)i, (LPARAM)&remote->btn,
                              DEFAULT_TIMEOUT_MS, &btn_res, NULL)) {
            all_msg_ok = FALSE;
            break;
        }
        TBBUTTON local_btn;
        ZeroMemory(&local_btn, sizeof(local_btn));
        if (!ReadProcessMemory(hProc, &remote->btn, &local_btn, sizeof(local_btn), NULL)) {
            break;
        }

        infos[i].id = local_btn.idCommand;
        infos[i].enabled = (local_btn.fsState & TBSTATE_ENABLED) != 0;
        infos[i].checked = (local_btn.fsState & TBSTATE_CHECKED) != 0;

        if (!(local_btn.fsStyle & BTNS_SEP) && local_btn.idCommand != 0) {
            DWORD_PTR len_res = 0;
            if (!send_msg_timeout(hwnd, TB_GETBUTTONTEXTW, (WPARAM)local_btn.idCommand, 0,
                                  DEFAULT_TIMEOUT_MS, &len_res, NULL)) {
                all_msg_ok = FALSE;
                break;
            }
            int len = (int)(INT_PTR)len_res;
            if (len > 0 && len < MAX_TEXT_WCHARS) {
                WCHAR empty_w = L'\0';
                WriteProcessMemory(hProc, remote->text, &empty_w, sizeof(empty_w), NULL);
                DWORD_PTR txt_res = 0;
                if (!send_msg_timeout(hwnd, TB_GETBUTTONTEXTW, (WPARAM)local_btn.idCommand,
                                      (LPARAM)remote->text, DEFAULT_TIMEOUT_MS, &txt_res, NULL)) {
                    all_msg_ok = FALSE;
                    break;
                }
                SIZE_T bytes_to_read = (SIZE_T)(len + 1) * sizeof(WCHAR);
                if (bytes_to_read > sizeof(infos[i].text)) {
                    bytes_to_read = sizeof(infos[i].text);
                }
                ReadProcessMemory(hProc, remote->text, infos[i].text, bytes_to_read, NULL);
                infos[i].text[MAX_TEXT_WCHARS - 1] = L'\0';
            }
        }
        parsed = i + 1;
    }

    if (all_msg_ok) {
        VirtualFreeEx(hProc, remote, 0, MEM_RELEASE);
    } else {
        CloseHandle(hProc);
        print_error("send_message_timeout");
        return;
    }

    CloseHandle(hProc);
    printf("{\"ok\":true,\"control\":\"toolbar\",\"count\":%d,\"buttons\":[", parsed);
    for (int i = 0; i < parsed; ++i) {
        if (i > 0) putchar(',');
        printf("{\"id\":%d,\"enabled\":%s,\"checked\":%s,\"text\":",
               infos[i].id,
               infos[i].enabled ? "true" : "false",
               infos[i].checked ? "true" : "false");
        print_json_wstr(infos[i].text);
        putchar('}');
    }
    fputs("]}\n", stdout);
}


static BOOL json_str_val(const char *json, const char *key, char *out, size_t out_sz) {
    char pat[64];
    snprintf(pat, sizeof(pat), "\"%s\"", key);
    const char *p = strstr(json, pat);
    if (!p) return FALSE;
    p += strlen(pat);
    while (*p == ' ' || *p == '\t' || *p == ':') ++p;
    if (*p != '"') return FALSE;
    ++p;
    size_t i = 0;
    while (*p && *p != '"' && i + 1 < out_sz) {
        if (*p == '\\' && p[1]) ++p;
        out[i++] = *p++;
    }
    out[i] = '\0';
    return TRUE;
}

static BOOL json_int_val(const char *json, const char *key, long long *out) {
    char pat[64];
    snprintf(pat, sizeof(pat), "\"%s\"", key);
    const char *p = strstr(json, pat);
    if (!p) return FALSE;
    p += strlen(pat);
    while (*p == ' ' || *p == '\t' || *p == ':') ++p;
    char *end = NULL;
    long long v = strtoll(p, &end, 10);
    if (end == p) return FALSE;
    *out = v;
    return TRUE;
}

static void handle_json_request(const char *json) {
    char op[64] = {0};
    if (!json_str_val(json, "op", op, sizeof(op))) {
        print_error("missing_op");
        return;
    }
    long long hwnd_num = 0;
    if (!json_int_val(json, "hwnd", &hwnd_num) || hwnd_num <= 0) {
        print_error("invalid_hwnd");
        return;
    }
    HWND hwnd = (HWND)(uintptr_t)(unsigned long long)hwnd_num;
    long long timeout_val = DEFAULT_TIMEOUT_MS;
    json_int_val(json, "timeout_ms", &timeout_val);
    DWORD timeout_ms = (timeout_val > 0 && timeout_val <= 10000) ? (DWORD)timeout_val : DEFAULT_TIMEOUT_MS;

    HANDLE hProc = open_window_process(hwnd, NULL);
    if (!hProc) {
        print_error("open_process_failed");
        return;
    }

    WCHAR text[MAX_TEXT_WCHARS];
    ZeroMemory(text, sizeof(text));

    if (strcmp(op, "listview_item_text") == 0) {
        long long item = 0, subitem = 0;
        json_int_val(json, "item", &item);
        json_int_val(json, "subitem", &subitem);
        typedef struct { LVITEMW lv; WCHAR buf[MAX_TEXT_WCHARS]; } REM_LV;
        REM_LV *rem = (REM_LV *)VirtualAllocEx(hProc, NULL, sizeof(REM_LV), MEM_COMMIT | MEM_RESERVE, PAGE_READWRITE);
        if (!rem) { CloseHandle(hProc); print_error("virtual_alloc_failed"); return; }
        LVITEMW lv; ZeroMemory(&lv, sizeof(lv));
        lv.mask = LVIF_TEXT; lv.iItem = (int)item; lv.iSubItem = (int)subitem;
        lv.pszText = rem->buf; lv.cchTextMax = MAX_TEXT_WCHARS;
        WCHAR z = L'\0';
        if (!WriteProcessMemory(hProc, &rem->lv, &lv, sizeof(lv), NULL) ||
            !WriteProcessMemory(hProc, rem->buf, &z, sizeof(z), NULL)) {
            VirtualFreeEx(hProc, rem, 0, MEM_RELEASE); CloseHandle(hProc); print_error("write_failed"); return;
        }
        DWORD_PTR res = 0;
        if (!send_msg_timeout(hwnd, LVM_GETITEMTEXTW, (WPARAM)item, (LPARAM)&rem->lv, timeout_ms, &res, NULL)) {
            CloseHandle(hProc); print_error("send_message_timeout"); return;
        }
        ReadProcessMemory(hProc, rem->buf, text, sizeof(text), NULL);
        VirtualFreeEx(hProc, rem, 0, MEM_RELEASE);
    } else if (strcmp(op, "treeview_item_text") == 0) {
        long long hitem_num = 0;
        json_int_val(json, "hitem", &hitem_num);
        typedef struct { TVITEMW tv; WCHAR buf[MAX_TEXT_WCHARS]; } REM_TV;
        REM_TV *rem = (REM_TV *)VirtualAllocEx(hProc, NULL, sizeof(REM_TV), MEM_COMMIT | MEM_RESERVE, PAGE_READWRITE);
        if (!rem) { CloseHandle(hProc); print_error("virtual_alloc_failed"); return; }
        TVITEMW tv; ZeroMemory(&tv, sizeof(tv));
        tv.mask = TVIF_TEXT | TVIF_HANDLE; tv.hItem = (HTREEITEM)(uintptr_t)(unsigned long long)hitem_num;
        tv.pszText = rem->buf; tv.cchTextMax = MAX_TEXT_WCHARS;
        WCHAR z = L'\0';
        if (!WriteProcessMemory(hProc, &rem->tv, &tv, sizeof(tv), NULL) ||
            !WriteProcessMemory(hProc, rem->buf, &z, sizeof(z), NULL)) {
            VirtualFreeEx(hProc, rem, 0, MEM_RELEASE); CloseHandle(hProc); print_error("write_failed"); return;
        }
        DWORD_PTR res = 0;
        if (!send_msg_timeout(hwnd, TVM_GETITEMW, 0, (LPARAM)&rem->tv, timeout_ms, &res, NULL)) {
            CloseHandle(hProc); print_error("send_message_timeout"); return;
        }
        ReadProcessMemory(hProc, rem->buf, text, sizeof(text), NULL);
        VirtualFreeEx(hProc, rem, 0, MEM_RELEASE);
    } else if (strcmp(op, "treeview_item_info") == 0) {
        long long hitem_num = 0;
        json_int_val(json, "hitem", &hitem_num);
        typedef struct { TVITEMW tv; WCHAR buf[MAX_TEXT_WCHARS]; } REM_TV;
        REM_TV *rem = (REM_TV *)VirtualAllocEx(hProc, NULL, sizeof(REM_TV), MEM_COMMIT | MEM_RESERVE, PAGE_READWRITE);
        if (!rem) { CloseHandle(hProc); print_error("virtual_alloc_failed"); return; }
        TVITEMW tv; ZeroMemory(&tv, sizeof(tv));
        tv.mask = TVIF_TEXT | TVIF_STATE | TVIF_CHILDREN | TVIF_HANDLE;
        tv.hItem = (HTREEITEM)(uintptr_t)(unsigned long long)hitem_num;
        tv.stateMask = 0xFFFF;
        tv.pszText = rem->buf;
        tv.cchTextMax = MAX_TEXT_WCHARS;
        WCHAR z = L'\0';
        if (!WriteProcessMemory(hProc, &rem->tv, &tv, sizeof(tv), NULL) ||
            !WriteProcessMemory(hProc, rem->buf, &z, sizeof(z), NULL)) {
            VirtualFreeEx(hProc, rem, 0, MEM_RELEASE); CloseHandle(hProc); print_error("write_failed"); return;
        }
        DWORD_PTR res = 0;
        if (!send_msg_timeout(hwnd, TVM_GETITEMW, 0, (LPARAM)&rem->tv, timeout_ms, &res, NULL)) {
            CloseHandle(hProc); print_error("send_message_timeout"); return;
        }
        TVITEMW out_tv; ZeroMemory(&out_tv, sizeof(out_tv));
        BOOL read_ok = ReadProcessMemory(hProc, &rem->tv, &out_tv, sizeof(out_tv), NULL) &&
                       ReadProcessMemory(hProc, rem->buf, text, sizeof(text), NULL);
        VirtualFreeEx(hProc, rem, 0, MEM_RELEASE);
        CloseHandle(hProc);
        if (!read_ok) {
            print_error("read_failed");
            return;
        }
        text[MAX_TEXT_WCHARS - 1] = L'\0';
        fputs("{\"ok\":true,\"text\":", stdout);
        print_json_wstr(text);
        printf(",\"state\":%u,\"children\":%d}\n",
               (unsigned int)out_tv.state, (int)out_tv.cChildren);
        return;
    } else if (strcmp(op, "tabcontrol_item_text") == 0) {
        long long idx = 0;
        json_int_val(json, "index", &idx);
        typedef struct { TCITEMW tc; WCHAR buf[MAX_TEXT_WCHARS]; } REM_TC;
        REM_TC *rem = (REM_TC *)VirtualAllocEx(hProc, NULL, sizeof(REM_TC), MEM_COMMIT | MEM_RESERVE, PAGE_READWRITE);
        if (!rem) { CloseHandle(hProc); print_error("virtual_alloc_failed"); return; }
        TCITEMW tc; ZeroMemory(&tc, sizeof(tc));
        tc.mask = TCIF_TEXT; tc.pszText = rem->buf; tc.cchTextMax = MAX_TEXT_WCHARS;
        WCHAR z = L'\0';
        if (!WriteProcessMemory(hProc, &rem->tc, &tc, sizeof(tc), NULL) ||
            !WriteProcessMemory(hProc, rem->buf, &z, sizeof(z), NULL)) {
            VirtualFreeEx(hProc, rem, 0, MEM_RELEASE); CloseHandle(hProc); print_error("write_failed"); return;
        }
        DWORD_PTR res = 0;
        if (!send_msg_timeout(hwnd, TCM_GETITEMW, (WPARAM)idx, (LPARAM)&rem->tc, timeout_ms, &res, NULL)) {
            CloseHandle(hProc); print_error("send_message_timeout"); return;
        }
        ReadProcessMemory(hProc, rem->buf, text, sizeof(text), NULL);
        VirtualFreeEx(hProc, rem, 0, MEM_RELEASE);
    } else if (strcmp(op, "header_item_text") == 0) {
        long long idx = 0;
        json_int_val(json, "index", &idx);
        typedef struct { HDITEMW hd; WCHAR buf[MAX_TEXT_WCHARS]; } REM_HD;
        REM_HD *rem = (REM_HD *)VirtualAllocEx(hProc, NULL, sizeof(REM_HD), MEM_COMMIT | MEM_RESERVE, PAGE_READWRITE);
        if (!rem) { CloseHandle(hProc); print_error("virtual_alloc_failed"); return; }
        HDITEMW hd; ZeroMemory(&hd, sizeof(hd));
        hd.mask = HDI_TEXT; hd.pszText = rem->buf; hd.cchTextMax = MAX_TEXT_WCHARS;
        WCHAR z = L'\0';
        if (!WriteProcessMemory(hProc, &rem->hd, &hd, sizeof(hd), NULL) ||
            !WriteProcessMemory(hProc, rem->buf, &z, sizeof(z), NULL)) {
            VirtualFreeEx(hProc, rem, 0, MEM_RELEASE); CloseHandle(hProc); print_error("write_failed"); return;
        }
        DWORD_PTR res = 0;
        if (!send_msg_timeout(hwnd, HDM_GETITEMW, (WPARAM)idx, (LPARAM)&rem->hd, timeout_ms, &res, NULL)) {
            CloseHandle(hProc); print_error("send_message_timeout"); return;
        }
        ReadProcessMemory(hProc, rem->buf, text, sizeof(text), NULL);
        VirtualFreeEx(hProc, rem, 0, MEM_RELEASE);
    } else if (strcmp(op, "toolbar_button_text") == 0) {
        long long idx = 0;
        json_int_val(json, "index", &idx);
        typedef struct { TBBUTTON btn; WCHAR buf[MAX_TEXT_WCHARS]; } REM_TB;
        REM_TB *rem = (REM_TB *)VirtualAllocEx(hProc, NULL, sizeof(REM_TB), MEM_COMMIT | MEM_RESERVE, PAGE_READWRITE);
        if (!rem) { CloseHandle(hProc); print_error("virtual_alloc_failed"); return; }
        DWORD_PTR res = 0;
        if (!send_msg_timeout(hwnd, TB_GETBUTTON, (WPARAM)idx, (LPARAM)&rem->btn, timeout_ms, &res, NULL)) {
            CloseHandle(hProc); print_error("send_message_timeout"); return;
        }
        TBBUTTON btn; ZeroMemory(&btn, sizeof(btn));
        if (!ReadProcessMemory(hProc, &rem->btn, &btn, sizeof(btn), NULL)) {
            VirtualFreeEx(hProc, rem, 0, MEM_RELEASE); CloseHandle(hProc); print_error("read_failed"); return;
        }
        if (!(btn.fsStyle & BTNS_SEP) && btn.idCommand != 0) {
            WCHAR z = L'\0';
            WriteProcessMemory(hProc, rem->buf, &z, sizeof(z), NULL);
            DWORD_PTR tres = 0;
            if (!send_msg_timeout(hwnd, TB_GETBUTTONTEXTW, (WPARAM)btn.idCommand, (LPARAM)rem->buf, timeout_ms, &tres, NULL)) {
                CloseHandle(hProc); print_error("send_message_timeout"); return;
            }
            ReadProcessMemory(hProc, rem->buf, text, sizeof(text), NULL);
        }
        VirtualFreeEx(hProc, rem, 0, MEM_RELEASE);
    } else {
        CloseHandle(hProc);
        print_error("unknown_op");
        return;
    }

    CloseHandle(hProc);
    text[MAX_TEXT_WCHARS - 1] = L'\0';
    fputs("{\"ok\":true,\"text\":", stdout);
    print_json_wstr(text);
    fputs("}\n", stdout);
}

int main(void) {
    char line[512];
    setvbuf(stdout, NULL, _IONBF, 0);

    while (fgets(line, sizeof(line), stdin) != NULL) {
        size_t len = strlen(line);
        while (len > 0 && (line[len - 1] == '\n' || line[len - 1] == '\r' ||
                           line[len - 1] == ' '  || line[len - 1] == '\t')) {
            line[--len] = '\0';
        }
        if (len == 0) {
            continue;
        }
        if (strcmp(line, "quit") == 0 || strcmp(line, "exit") == 0) {
            break;
        }
        if (line[0] == '{') {
            handle_json_request(line);
            continue;
        }

        char *space = strpbrk(line, " \t");
        if (!space) {
            print_error("missing_argument");
            continue;
        }
        *space = '\0';
        char *cmd = line;
        char *arg = space + 1;
        while (*arg == ' ' || *arg == '\t') {
            ++arg;
        }
        if (*arg == '\0') {
            print_error("missing_argument");
            continue;
        }

        if (strcmp(cmd, "arch") == 0) {
            handle_arch(arg);
            continue;
        }

        HWND hwnd = NULL;
        if (!parse_hwnd(arg, &hwnd)) {
            print_error("invalid_hwnd");
            continue;
        }

        if (strcmp(cmd, "listview") == 0) {
            handle_listview(hwnd);
        } else if (strcmp(cmd, "treeview") == 0) {
            handle_treeview(hwnd);
        } else if (strcmp(cmd, "tab") == 0) {
            handle_tab(hwnd);
        } else if (strcmp(cmd, "statusbar") == 0) {
            handle_statusbar(hwnd);
        } else if (strcmp(cmd, "header") == 0) {
            handle_header(hwnd);
        } else if (strcmp(cmd, "toolbar") == 0) {
            handle_toolbar(hwnd);
        } else {
            print_error("unknown_command");
        }
    }

    return 0;
}
