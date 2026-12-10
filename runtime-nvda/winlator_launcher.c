/*
 * Winlator Accessible Desktop Launcher (winlator-launcher.exe)
 *
 * Native Win32 high-contrast, NVDA-accessible desktop shell for Wine/Winlator:
 * - Shows "Máy tính (Trình quản lý tệp)" (launches or focuses wfm.exe)
 * - Shows all user-created Winlator shortcuts (.desktop) and Windows shortcuts (.lnk)
 *   directly on the main screen, launching executables with their parent working directory
 * - Provides Start Menu (Programs) browsing with nested folders and System Tools
 * - Refuses Alt+F4 at root level so blind users are never stranded on an empty Wine desktop
 */

#define WIN32_LEAN_AND_MEAN
#ifndef UNICODE
#define UNICODE
#endif
#ifndef _UNICODE
#define _UNICODE
#endif
#include <windows.h>
#include <shellapi.h>
#include <shlobj.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <wchar.h>

#define LAUNCHER_CLASS      L"WL-LauncherWnd"
#define RUN_DLG_CLASS       L"WL-RunDlgWnd"
#define IDC_LAUNCHER_LIST   101
#define IDC_RUN_EDIT        201
#define IDC_RUN_OK          202
#define IDC_RUN_CANCEL      203
#define WM_APP_REFRESH      (WM_APP + 1)
#define WM_APP_START_MENU   (WM_APP + 2)
#define WM_APP_RUN_DIALOG   (WM_APP + 3)
#define WM_APP_NAV_ACTION   (WM_APP + 4)
#define IDT_FOCUS_GUARD     301

#define NAV_UP              1
#define NAV_DOWN            2
#define NAV_HOME            3
#define NAV_END             4
#define NAV_PAGE_UP         5
#define NAV_PAGE_DOWN       6
#define NAV_ACTIVATE        7
#define NAV_BACK            8
#define NAV_RIGHT           9
#define NAV_REFRESH         10

#define MAX_ITEMS           512
#define MAX_NAV_DEPTH       16
#define MAX_PATH_BUF        1024

typedef enum {
    ITEM_FILE_MANAGER = 0,
    ITEM_EXEC,
    ITEM_SHELL_OPEN,
    ITEM_START_MENU_ROOT,
    ITEM_FOLDER,
    ITEM_SYSTEM_TOOLS,
    ITEM_RUN_DIALOG,
    ITEM_EMPTY
} ItemKind;

typedef struct {
    ItemKind kind;
    wchar_t label[256];
    wchar_t target[MAX_PATH_BUF];
    wchar_t workdir[MAX_PATH_BUF];
    wchar_t params[MAX_PATH_BUF];
} LauncherItem;

typedef enum {
    VIEW_ROOT = 0,
    VIEW_START_MENU_ROOT,
    VIEW_FOLDER,
    VIEW_SYSTEM_TOOLS
} ViewKind;

typedef struct {
    ViewKind kind;
    wchar_t title[256];
    wchar_t folder[MAX_PATH_BUF];
    int saved_index;
} NavFrame;

static HWND g_hwnd = NULL;
static HWND g_listbox = NULL;
static HFONT g_font = NULL;
static HBRUSH g_bg_brush = NULL;
static WNDPROC g_orig_list_proc = NULL;
static HWND g_run_dlg = NULL;
static HWND g_run_edit = NULL;
static WNDPROC g_orig_edit_proc = NULL;

static LauncherItem g_items[MAX_ITEMS];
static int g_item_count = 0;

static NavFrame g_nav[MAX_NAV_DEPTH];
static int g_nav_depth = 0; /* current view is g_nav[g_nav_depth] */

static void trim_wstr(wchar_t *s) {
    if (!s) return;
    size_t len = wcslen(s);
    while (len > 0 && (s[len - 1] == L' ' || s[len - 1] == L'\t' || s[len - 1] == L'\r' || s[len - 1] == L'\n')) {
        s[--len] = L'\0';
    }
    size_t start = 0;
    while (s[start] == L' ' || s[start] == L'\t') start++;
    if (start > 0) memmove(s, s + start, (len - start + 1) * sizeof(wchar_t));
}

static bool ends_with_ci(const wchar_t *str, const wchar_t *suffix) {
    size_t slen = wcslen(str);
    size_t suflen = wcslen(suffix);
    if (slen < suflen) return false;
    return _wcsicmp(str + slen - suflen, suffix) == 0;
}

static void extract_parent_dir(const wchar_t *path, wchar_t *out, size_t out_cap) {
    out[0] = L'\0';
    if (!path || !path[0]) return;
    const wchar_t *slash = wcsrchr(path, L'\\');
    const wchar_t *fslash = wcsrchr(path, L'/');
    if (fslash && (!slash || fslash > slash)) slash = fslash;
    if (!slash) return;
    size_t len = (size_t)(slash - path);
    if (len == 2 && path[1] == L':') len = 3; /* keep C:\ */
    if (len >= out_cap) len = out_cap - 1;
    wcsncpy(out, path, len);
    out[len] = L'\0';
}

static void unescape_desktop_exec(const wchar_t *raw, wchar_t *out, size_t out_cap) {
    out[0] = L'\0';
    if (!raw) return;
    wchar_t buf[MAX_PATH_BUF];
    wcsncpy(buf, raw, MAX_PATH_BUF - 1);
    buf[MAX_PATH_BUF - 1] = L'\0';
    trim_wstr(buf);

    const wchar_t *p = buf;
    if (_wcsnicmp(p, L"wine ", 5) == 0) {
        p += 5;
        while (*p == L' ' || *p == L'\t') p++;
    }
    if (*p == L'"') {
        p++;
        size_t o = 0;
        while (*p && *p != L'"' && o + 1 < out_cap) {
            if (*p == L'\\' && p[1] == L'\\') {
                out[o++] = L'\\';
                p += 2;
            } else {
                out[o++] = *p++;
            }
        }
        out[o] = L'\0';
        return;
    }
    size_t o = 0;
    while (*p && o + 1 < out_cap) {
        if (*p == L'\\' && (p[1] == L'\\' || p[1] == L' ')) {
            out[o++] = p[1];
            p += 2;
        } else {
            out[o++] = *p++;
        }
    }
    out[o] = L'\0';
    trim_wstr(out);
}

static bool parse_desktop_file(const wchar_t *filepath, wchar_t *name_out, size_t name_cap,
                               wchar_t *exec_out, size_t exec_cap,
                               wchar_t *dir_out, size_t dir_cap) {
    HANDLE fh = CreateFileW(filepath, GENERIC_READ, FILE_SHARE_READ | FILE_SHARE_WRITE,
                            NULL, OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL, NULL);
    if (fh == INVALID_HANDLE_VALUE) return false;

    char raw[16384];
    DWORD bytes_read = 0;
    BOOL ok = ReadFile(fh, raw, sizeof(raw) - 1, &bytes_read, NULL);
    CloseHandle(fh);
    if (!ok || bytes_read == 0) return false;
    raw[bytes_read] = '\0';

    wchar_t wbuf[16384];
    int wlen = MultiByteToWideChar(CP_UTF8, 0, raw, (int)bytes_read, wbuf, 16383);
    if (wlen <= 0) {
        wlen = MultiByteToWideChar(CP_ACP, 0, raw, (int)bytes_read, wbuf, 16383);
    }
    if (wlen <= 0) return false;
    wbuf[wlen] = L'\0';

    name_out[0] = L'\0';
    exec_out[0] = L'\0';
    dir_out[0] = L'\0';

    wchar_t winlator_exec[MAX_PATH_BUF] = {0};
    wchar_t fallback_exec[MAX_PATH_BUF] = {0};

    wchar_t *line = wbuf;
    while (line && *line) {
        wchar_t *nl = wcschr(line, L'\n');
        if (nl) *nl = L'\0';
        trim_wstr(line);

        if (wcsncmp(line, L"Name=", 5) == 0 && !name_out[0]) {
            wcsncpy(name_out, line + 5, name_cap - 1);
            name_out[name_cap - 1] = L'\0';
            trim_wstr(name_out);
        } else if (wcsncmp(line, L"X-Winlator-Executable=", 22) == 0) {
            wcsncpy(winlator_exec, line + 22, MAX_PATH_BUF - 1);
            winlator_exec[MAX_PATH_BUF - 1] = L'\0';
            trim_wstr(winlator_exec);
        } else if (wcsncmp(line, L"Exec=", 5) == 0 && !fallback_exec[0]) {
            unescape_desktop_exec(line + 5, fallback_exec, MAX_PATH_BUF);
        } else if (wcsncmp(line, L"Path=", 5) == 0 && !dir_out[0]) {
            wcsncpy(dir_out, line + 5, dir_cap - 1);
            dir_out[dir_cap - 1] = L'\0';
            trim_wstr(dir_out);
        }

        if (!nl) break;
        line = nl + 1;
    }

    const wchar_t *chosen = winlator_exec[0] ? winlator_exec : fallback_exec;
    if (!chosen[0]) return false;

    wcsncpy(exec_out, chosen, exec_cap - 1);
    exec_out[exec_cap - 1] = L'\0';

    if (!dir_out[0]) {
        extract_parent_dir(exec_out, dir_out, dir_cap);
    }
    return true;
}

static bool has_item_label_ci(const wchar_t *label, int start_idx) {
    for (int i = start_idx; i < g_item_count; i++) {
        if (_wcsicmp(g_items[i].label, label) == 0) return true;
    }
    return false;
}

static void add_item(ItemKind kind, const wchar_t *label, const wchar_t *target,
                     const wchar_t *workdir, const wchar_t *params) {
    if (g_item_count >= MAX_ITEMS) return;
    LauncherItem *it = &g_items[g_item_count++];
    memset(it, 0, sizeof(*it));
    it->kind = kind;
    if (label) {
        wcsncpy(it->label, label, 255);
        it->label[255] = L'\0';
    }
    if (target) {
        wcsncpy(it->target, target, MAX_PATH_BUF - 1);
        it->target[MAX_PATH_BUF - 1] = L'\0';
    }
    if (workdir) {
        wcsncpy(it->workdir, workdir, MAX_PATH_BUF - 1);
        it->workdir[MAX_PATH_BUF - 1] = L'\0';
    }
    if (params) {
        wcsncpy(it->params, params, MAX_PATH_BUF - 1);
        it->params[MAX_PATH_BUF - 1] = L'\0';
    }
}

static int compare_items_alpha(const void *a, const void *b) {
    const LauncherItem *ia = (const LauncherItem *)a;
    const LauncherItem *ib = (const LauncherItem *)b;
    bool fa = (ia->kind == ITEM_FOLDER);
    bool fb = (ib->kind == ITEM_FOLDER);
    if (fa != fb) return fa ? -1 : 1;
    return _wcsicmp(ia->label, ib->label);
}

static void scan_desktop_shortcuts_dir(const wchar_t *dir_path, int dedup_start) {
    if (!dir_path || !dir_path[0]) return;
    wchar_t pattern[MAX_PATH_BUF];
    _snwprintf(pattern, MAX_PATH_BUF - 1, L"%ls\\*", dir_path);
    pattern[MAX_PATH_BUF - 1] = L'\0';

    WIN32_FIND_DATAW fd;
    HANDLE hfind = FindFirstFileW(pattern, &fd);
    if (hfind == INVALID_HANDLE_VALUE) return;

    /* Pass 1: .desktop files (Winlator shortcuts take precedence over paired .lnk) */
    do {
        if (fd.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) continue;
        if (fd.cFileName[0] == L'.') continue;
        if (!ends_with_ci(fd.cFileName, L".desktop")) continue;

        wchar_t full[MAX_PATH_BUF];
        _snwprintf(full, MAX_PATH_BUF - 1, L"%ls\\%ls", dir_path, fd.cFileName);
        full[MAX_PATH_BUF - 1] = L'\0';

        wchar_t name[256], exec_path[MAX_PATH_BUF], workdir[MAX_PATH_BUF];
        if (!parse_desktop_file(full, name, 256, exec_path, MAX_PATH_BUF, workdir, MAX_PATH_BUF)) {
            continue;
        }
        if (!name[0]) {
            wcsncpy(name, fd.cFileName, 255);
            name[255] = L'\0';
            wchar_t *dot = wcsrchr(name, L'.');
            if (dot) *dot = L'\0';
        }
        if (!has_item_label_ci(name, dedup_start)) {
            add_item(ITEM_EXEC, name, exec_path, workdir, NULL);
        }
    } while (FindNextFileW(hfind, &fd));
    FindClose(hfind);

    /* Pass 2: .lnk, .exe, .bat, .cmd files */
    hfind = FindFirstFileW(pattern, &fd);
    if (hfind == INVALID_HANDLE_VALUE) return;
    do {
        if (fd.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) continue;
        if (fd.cFileName[0] == L'.' || _wcsicmp(fd.cFileName, L"desktop.ini") == 0) continue;
        if (_wcsicmp(fd.cFileName, L"winlator-launcher.exe") == 0) continue;

        bool is_lnk = ends_with_ci(fd.cFileName, L".lnk");
        bool is_exec = ends_with_ci(fd.cFileName, L".exe") ||
                       ends_with_ci(fd.cFileName, L".bat") ||
                       ends_with_ci(fd.cFileName, L".cmd");
        if (!is_lnk && !is_exec) continue;

        wchar_t name[256];
        wcsncpy(name, fd.cFileName, 255);
        name[255] = L'\0';
        if (is_lnk) {
            wchar_t *dot = wcsrchr(name, L'.');
            if (dot) *dot = L'\0';
        }
        if (has_item_label_ci(name, dedup_start)) continue;

        wchar_t full[MAX_PATH_BUF];
        _snwprintf(full, MAX_PATH_BUF - 1, L"%ls\\%ls", dir_path, fd.cFileName);
        full[MAX_PATH_BUF - 1] = L'\0';

        if (is_lnk) {
            add_item(ITEM_SHELL_OPEN, name, full, dir_path, NULL);
        } else {
            add_item(ITEM_EXEC, name, full, dir_path, NULL);
        }
    } while (FindNextFileW(hfind, &fd));
    FindClose(hfind);
}

static void scan_folder_items(const wchar_t *dir_path, int dedup_start) {
    if (!dir_path || !dir_path[0]) return;
    wchar_t pattern[MAX_PATH_BUF];
    _snwprintf(pattern, MAX_PATH_BUF - 1, L"%ls\\*", dir_path);
    pattern[MAX_PATH_BUF - 1] = L'\0';

    WIN32_FIND_DATAW fd;
    HANDLE hfind = FindFirstFileW(pattern, &fd);
    if (hfind == INVALID_HANDLE_VALUE) return;

    do {
        if (wcscmp(fd.cFileName, L".") == 0 || wcscmp(fd.cFileName, L"..") == 0) continue;
        if (fd.cFileName[0] == L'.' || _wcsicmp(fd.cFileName, L"desktop.ini") == 0) continue;

        wchar_t full[MAX_PATH_BUF];
        _snwprintf(full, MAX_PATH_BUF - 1, L"%ls\\%ls", dir_path, fd.cFileName);
        full[MAX_PATH_BUF - 1] = L'\0';

        if (fd.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) {
            wchar_t label[256];
            _snwprintf(label, 255, L"%ls (Thư mục)", fd.cFileName);
            label[255] = L'\0';
            if (!has_item_label_ci(label, dedup_start)) {
                add_item(ITEM_FOLDER, label, full, NULL, NULL);
            }
        } else if (ends_with_ci(fd.cFileName, L".desktop")) {
            wchar_t name[256], exec_path[MAX_PATH_BUF], workdir[MAX_PATH_BUF];
            if (parse_desktop_file(full, name, 256, exec_path, MAX_PATH_BUF, workdir, MAX_PATH_BUF)) {
                if (!name[0]) {
                    wcsncpy(name, fd.cFileName, 255);
                    name[255] = L'\0';
                    wchar_t *dot = wcsrchr(name, L'.');
                    if (dot) *dot = L'\0';
                }
                if (!has_item_label_ci(name, dedup_start)) {
                    add_item(ITEM_EXEC, name, exec_path, workdir, NULL);
                }
            }
        } else {
            bool is_lnk = ends_with_ci(fd.cFileName, L".lnk");
            wchar_t name[256];
            wcsncpy(name, fd.cFileName, 255);
            name[255] = L'\0';
            if (is_lnk) {
                wchar_t *dot = wcsrchr(name, L'.');
                if (dot) *dot = L'\0';
            }
            if (!has_item_label_ci(name, dedup_start)) {
                if (is_lnk) {
                    add_item(ITEM_SHELL_OPEN, name, full, dir_path, NULL);
                } else {
                    add_item(ITEM_EXEC, name, full, dir_path, NULL);
                }
            }
        }
    } while (FindNextFileW(hfind, &fd));
    FindClose(hfind);
}

static void populate_current_view(const wchar_t *prefer_label, int fallback_index) {
    g_item_count = 0;
    NavFrame *frame = &g_nav[g_nav_depth];

    if (frame->kind == VIEW_ROOT) {
        add_item(ITEM_FILE_MANAGER, L"Máy tính (Trình quản lý tệp)",
                 L"C:\\winlator-nvda\\filemanager\\wfm.exe", L"C:\\windows", NULL);

        int shortcuts_start = g_item_count;
        wchar_t user_desktop[MAX_PATH] = {0};
        wchar_t common_desktop[MAX_PATH] = {0};
        if (SUCCEEDED(SHGetFolderPathW(NULL, CSIDL_DESKTOPDIRECTORY, NULL, 0, user_desktop)) && user_desktop[0]) {
            scan_desktop_shortcuts_dir(user_desktop, shortcuts_start);
        }
        if (SUCCEEDED(SHGetFolderPathW(NULL, CSIDL_COMMON_DESKTOPDIRECTORY, NULL, 0, common_desktop)) &&
            common_desktop[0] && _wcsicmp(common_desktop, user_desktop) != 0) {
            scan_desktop_shortcuts_dir(common_desktop, shortcuts_start);
        }
        if (g_item_count > shortcuts_start + 1) {
            qsort(&g_items[shortcuts_start], (size_t)(g_item_count - shortcuts_start),
                  sizeof(LauncherItem), compare_items_alpha);
        }

        add_item(ITEM_START_MENU_ROOT, L"Chương trình (Start Menu)", NULL, NULL, NULL);
        add_item(ITEM_SYSTEM_TOOLS, L"Công cụ hệ thống", NULL, NULL, NULL);
    } else if (frame->kind == VIEW_START_MENU_ROOT) {
        wchar_t user_prog[MAX_PATH] = {0};
        wchar_t common_prog[MAX_PATH] = {0};
        if (SUCCEEDED(SHGetFolderPathW(NULL, CSIDL_PROGRAMS, NULL, 0, user_prog)) && user_prog[0]) {
            scan_folder_items(user_prog, 0);
        }
        if (SUCCEEDED(SHGetFolderPathW(NULL, CSIDL_COMMON_PROGRAMS, NULL, 0, common_prog)) &&
            common_prog[0] && _wcsicmp(common_prog, user_prog) != 0) {
            scan_folder_items(common_prog, 0);
        }
        if (g_item_count > 1) {
            qsort(g_items, (size_t)g_item_count, sizeof(LauncherItem), compare_items_alpha);
        }
        if (g_item_count == 0) {
            add_item(ITEM_EMPTY, L"Chưa có chương trình nào trong Start Menu", NULL, NULL, NULL);
        }
    } else if (frame->kind == VIEW_FOLDER) {
        scan_folder_items(frame->folder, 0);
        if (g_item_count > 1) {
            qsort(g_items, (size_t)g_item_count, sizeof(LauncherItem), compare_items_alpha);
        }
        if (g_item_count == 0) {
            add_item(ITEM_EMPTY, L"Thư mục trống", NULL, NULL, NULL);
        }
    } else if (frame->kind == VIEW_SYSTEM_TOOLS) {
        add_item(ITEM_RUN_DIALOG, L"Chạy lệnh (Windows+R)", NULL, NULL, NULL);
        add_item(ITEM_EXEC, L"Cấu hình Wine (winecfg)", L"C:\\windows\\system32\\winecfg.exe", L"C:\\windows\\system32", NULL);
        add_item(ITEM_EXEC, L"Bảng điều khiển (Control Panel)", L"C:\\windows\\system32\\control.exe", L"C:\\windows\\system32", NULL);
        add_item(ITEM_EXEC, L"Trình quản lý tác vụ (Task Manager)", L"C:\\windows\\system32\\taskmgr.exe", L"C:\\windows\\system32", NULL);
        add_item(ITEM_EXEC, L"Dòng lệnh (Command Prompt)", L"C:\\windows\\system32\\cmd.exe", L"C:\\", NULL);
        add_item(ITEM_EXEC, L"Ghi chú (Notepad)", L"C:\\windows\\system32\\notepad.exe", L"C:\\", NULL);
    }

    SetWindowTextW(g_hwnd, frame->title);
    SendMessageW(g_listbox, WM_SETREDRAW, FALSE, 0);
    SendMessageW(g_listbox, LB_RESETCONTENT, 0, 0);
    for (int i = 0; i < g_item_count; i++) {
        SendMessageW(g_listbox, LB_ADDSTRING, 0, (LPARAM)g_items[i].label);
    }
    int sel = fallback_index;
    if (prefer_label && prefer_label[0]) {
        for (int i = 0; i < g_item_count; i++) {
            if (_wcsicmp(g_items[i].label, prefer_label) == 0) {
                sel = i;
                break;
            }
        }
    }
    if (sel < 0) sel = 0;
    if (sel >= g_item_count) sel = g_item_count - 1;
    if (sel >= 0) SendMessageW(g_listbox, LB_SETCURSEL, (WPARAM)sel, 0);
    SendMessageW(g_listbox, WM_SETREDRAW, TRUE, 0);
    InvalidateRect(g_listbox, NULL, TRUE);
}

static void launch_target(const wchar_t *target, const wchar_t *workdir, const wchar_t *params) {
    if (!target || !target[0]) return;
    SHELLEXECUTEINFOW sei;
    memset(&sei, 0, sizeof(sei));
    sei.cbSize = sizeof(sei);
    sei.fMask = SEE_MASK_FLAG_NO_UI;
    sei.hwnd = g_hwnd;
    sei.lpVerb = L"open";
    sei.lpFile = target;
    sei.lpParameters = (params && params[0]) ? params : NULL;
    sei.lpDirectory = (workdir && workdir[0]) ? workdir : NULL;
    sei.nShow = SW_SHOWNORMAL;
    ShellExecuteExW(&sei);
}


static void execute_run_command(const wchar_t *raw_cmd) {
    if (!raw_cmd) return;
    wchar_t buf[MAX_PATH_BUF];
    wcsncpy(buf, raw_cmd, MAX_PATH_BUF - 1);
    buf[MAX_PATH_BUF - 1] = L'\0';
    trim_wstr(buf);
    if (!buf[0]) return;

    wchar_t file[MAX_PATH_BUF] = {0};
    wchar_t params[MAX_PATH_BUF] = {0};
    if (buf[0] == L'"') {
        const wchar_t *endq = wcschr(buf + 1, L'"');
        if (endq) {
            size_t flen = (size_t)(endq - (buf + 1));
            if (flen >= MAX_PATH_BUF) flen = MAX_PATH_BUF - 1;
            wcsncpy(file, buf + 1, flen);
            file[flen] = L'\0';
            wcsncpy(params, endq + 1, MAX_PATH_BUF - 1);
            trim_wstr(params);
        } else {
            wcsncpy(file, buf + 1, MAX_PATH_BUF - 1);
        }
    } else if (GetFileAttributesW(buf) != INVALID_FILE_ATTRIBUTES) {
        wcsncpy(file, buf, MAX_PATH_BUF - 1);
    } else {
        wchar_t *sp = wcschr(buf, L' ');
        if (sp) {
            size_t flen = (size_t)(sp - buf);
            if (flen >= MAX_PATH_BUF) flen = MAX_PATH_BUF - 1;
            wcsncpy(file, buf, flen);
            file[flen] = L'\0';
            wcsncpy(params, sp + 1, MAX_PATH_BUF - 1);
            trim_wstr(params);
        } else {
            wcsncpy(file, buf, MAX_PATH_BUF - 1);
        }
    }
    wchar_t workdir[MAX_PATH_BUF] = {0};
    extract_parent_dir(file, workdir, MAX_PATH_BUF);
    launch_target(file, workdir[0] ? workdir : L"C:\\", params[0] ? params : NULL);
}

static LRESULT CALLBACK run_edit_proc(HWND hwnd, UINT msg, WPARAM wp, LPARAM lp) {
    if (msg == WM_KEYDOWN) {
        if (wp == VK_RETURN) {
            PostMessageW(GetParent(hwnd), WM_COMMAND, MAKEWPARAM(IDC_RUN_OK, BN_CLICKED), 0);
            return 0;
        }
        if (wp == VK_ESCAPE) {
            PostMessageW(GetParent(hwnd), WM_COMMAND, MAKEWPARAM(IDC_RUN_CANCEL, BN_CLICKED), 0);
            return 0;
        }
    }
    return CallWindowProcW(g_orig_edit_proc, hwnd, msg, wp, lp);
}

static LRESULT CALLBACK run_dlg_proc(HWND hwnd, UINT msg, WPARAM wp, LPARAM lp) {
    switch (msg) {
        case WM_CREATE: {
            HWND lbl = CreateWindowExW(0, L"STATIC", L"Nhập tên chương trình hoặc đường dẫn tệp EXE:",
                WS_CHILD | WS_VISIBLE, 16, 16, 420, 26, hwnd, NULL, GetModuleHandleW(NULL), NULL);
            g_run_edit = CreateWindowExW(WS_EX_CLIENTEDGE, L"EDIT", L"",
                WS_CHILD | WS_VISIBLE | WS_TABSTOP | ES_AUTOHSCROLL,
                16, 48, 420, 32, hwnd, (HMENU)(INT_PTR)IDC_RUN_EDIT, GetModuleHandleW(NULL), NULL);
            HWND ok_btn = CreateWindowExW(0, L"BUTTON", L"Chạy",
                WS_CHILD | WS_VISIBLE | WS_TABSTOP | BS_DEFPUSHBUTTON,
                236, 96, 96, 34, hwnd, (HMENU)(INT_PTR)IDC_RUN_OK, GetModuleHandleW(NULL), NULL);
            HWND cancel_btn = CreateWindowExW(0, L"BUTTON", L"Hủy",
                WS_CHILD | WS_VISIBLE | WS_TABSTOP | BS_PUSHBUTTON,
                340, 96, 96, 34, hwnd, (HMENU)(INT_PTR)IDC_RUN_CANCEL, GetModuleHandleW(NULL), NULL);
            if (g_font) {
                SendMessageW(lbl, WM_SETFONT, (WPARAM)g_font, TRUE);
                SendMessageW(g_run_edit, WM_SETFONT, (WPARAM)g_font, TRUE);
                SendMessageW(ok_btn, WM_SETFONT, (WPARAM)g_font, TRUE);
                SendMessageW(cancel_btn, WM_SETFONT, (WPARAM)g_font, TRUE);
            }
            g_orig_edit_proc = (WNDPROC)SetWindowLongPtrW(g_run_edit, GWLP_WNDPROC, (LONG_PTR)run_edit_proc);
            SetFocus(g_run_edit);
            return 0;
        }
        case WM_COMMAND:
            if (LOWORD(wp) == IDC_RUN_OK) {
                wchar_t cmd[MAX_PATH_BUF] = {0};
                if (g_run_edit) GetWindowTextW(g_run_edit, cmd, MAX_PATH_BUF - 1);
                DestroyWindow(hwnd);
                execute_run_command(cmd);
                return 0;
            }
            if (LOWORD(wp) == IDC_RUN_CANCEL) {
                DestroyWindow(hwnd);
                return 0;
            }
            break;
        case WM_CLOSE:
            DestroyWindow(hwnd);
            return 0;
        case WM_DESTROY:
            g_run_dlg = NULL;
            g_run_edit = NULL;
            g_orig_edit_proc = NULL;
            if (g_listbox) SetFocus(g_listbox);
            return 0;
        default:
            break;
    }
    return DefWindowProcW(hwnd, msg, wp, lp);
}

static void open_run_dialog(void) {
    if (g_run_dlg && IsWindow(g_run_dlg)) {
        SetForegroundWindow(g_run_dlg);
        if (g_run_edit) SetFocus(g_run_edit);
        return;
    }
    int sw = GetSystemMetrics(SM_CXSCREEN);
    int sh = GetSystemMetrics(SM_CYSCREEN);
    int dw = 460, dh = 175;
    int x = (sw > dw) ? (sw - dw) / 2 : 20;
    int y = (sh > dh) ? (sh - dh) / 2 : 20;
    g_run_dlg = CreateWindowExW(
        WS_EX_DLGMODALFRAME, RUN_DLG_CLASS, L"Chạy lệnh (Run)",
        WS_OVERLAPPED | WS_CAPTION | WS_SYSMENU | WS_VISIBLE,
        x, y, dw, dh, g_hwnd, NULL, GetModuleHandleW(NULL), NULL);
    if (g_run_dlg) {
        ShowWindow(g_run_dlg, SW_SHOWNORMAL);
        SetForegroundWindow(g_run_dlg);
        if (g_run_edit) SetFocus(g_run_edit);
    }
}

static void open_or_focus_file_manager(void) {
    HWND wfm = FindWindowW(L"WFM-MainWnd", NULL);
    if (wfm && IsWindow(wfm)) {
        if (IsIconic(wfm)) ShowWindow(wfm, SW_RESTORE);
        SetForegroundWindow(wfm);
        return;
    }
    launch_target(L"C:\\winlator-nvda\\filemanager\\wfm.exe", L"C:\\windows", NULL);
}

static void push_view(ViewKind kind, const wchar_t *title, const wchar_t *folder) {
    if (g_nav_depth + 1 >= MAX_NAV_DEPTH) return;
    int cur_sel = (int)SendMessageW(g_listbox, LB_GETCURSEL, 0, 0);
    g_nav[g_nav_depth].saved_index = cur_sel >= 0 ? cur_sel : 0;
    g_nav_depth++;
    NavFrame *next = &g_nav[g_nav_depth];
    memset(next, 0, sizeof(*next));
    next->kind = kind;
    wcsncpy(next->title, title ? title : L"Màn hình chính", 255);
    if (folder) wcsncpy(next->folder, folder, MAX_PATH_BUF - 1);
    populate_current_view(NULL, 0);
    SetFocus(g_listbox);
}

static void pop_view(void) {
    if (g_nav_depth <= 0) return;
    g_nav_depth--;
    populate_current_view(NULL, g_nav[g_nav_depth].saved_index);
    SetFocus(g_listbox);
}

static void activate_selected_item(void) {
    int idx = (int)SendMessageW(g_listbox, LB_GETCURSEL, 0, 0);
    if (idx < 0 || idx >= g_item_count) return;
    LauncherItem *it = &g_items[idx];
    switch (it->kind) {
        case ITEM_FILE_MANAGER:
            open_or_focus_file_manager();
            break;
        case ITEM_EXEC:
        case ITEM_SHELL_OPEN:
            launch_target(it->target, it->workdir, it->params);
            break;
        case ITEM_START_MENU_ROOT:
            push_view(VIEW_START_MENU_ROOT, L"Chương trình — Màn hình chính", NULL);
            break;
        case ITEM_SYSTEM_TOOLS:
            push_view(VIEW_SYSTEM_TOOLS, L"Công cụ hệ thống — Màn hình chính", NULL);
            break;
        case ITEM_RUN_DIALOG:
            open_run_dialog();
            break;
        case ITEM_FOLDER: {
            wchar_t title[256];
            _snwprintf(title, 255, L"%ls — Màn hình chính", it->label);
            title[255] = L'\0';
            push_view(VIEW_FOLDER, title, it->target);
            break;
        }
        case ITEM_EMPTY:
            break;
    }
}

static void refresh_current_view(void) {
    int idx = (int)SendMessageW(g_listbox, LB_GETCURSEL, 0, 0);
    wchar_t cur_label[256] = {0};
    if (idx >= 0 && idx < g_item_count) {
        wcsncpy(cur_label, g_items[idx].label, 255);
    }
    populate_current_view(cur_label, idx >= 0 ? idx : 0);
}

static LRESULT handle_nav_action(WPARAM action) {
    if (!g_listbox) return 0;
    if (GetFocus() != g_listbox) SetFocus(g_listbox);
    int count = (int)SendMessageW(g_listbox, LB_GETCOUNT, 0, 0);
    int sel = (int)SendMessageW(g_listbox, LB_GETCURSEL, 0, 0);
    if (sel < 0 && count > 0) sel = 0;

    switch (action) {
        case NAV_UP:
            if (count <= 0 || sel <= 0) return 3;
            SendMessageW(g_listbox, LB_SETCURSEL, (WPARAM)(sel - 1), 0);
            return 2;
        case NAV_DOWN:
            if (count <= 0 || sel >= count - 1) return 3;
            SendMessageW(g_listbox, LB_SETCURSEL, (WPARAM)(sel + 1), 0);
            return 2;
        case NAV_HOME:
            if (count <= 0 || sel <= 0) return 3;
            SendMessageW(g_listbox, LB_SETCURSEL, 0, 0);
            return 2;
        case NAV_END:
            if (count <= 0 || sel >= count - 1) return 3;
            SendMessageW(g_listbox, LB_SETCURSEL, (WPARAM)(count - 1), 0);
            return 2;
        case NAV_PAGE_UP: {
            if (count <= 0 || sel <= 0) return 3;
            int next = sel - 5;
            if (next < 0) next = 0;
            SendMessageW(g_listbox, LB_SETCURSEL, (WPARAM)next, 0);
            return 2;
        }
        case NAV_PAGE_DOWN: {
            if (count <= 0 || sel >= count - 1) return 3;
            int next = sel + 5;
            if (next >= count) next = count - 1;
            SendMessageW(g_listbox, LB_SETCURSEL, (WPARAM)next, 0);
            return 2;
        }
        case NAV_ACTIVATE: {
            if (sel < 0 || sel >= g_item_count) return 3;
            ItemKind k = g_items[sel].kind;
            if (k == ITEM_EMPTY) return 3;
            activate_selected_item();
            return (k == ITEM_START_MENU_ROOT || k == ITEM_SYSTEM_TOOLS || k == ITEM_FOLDER) ? 2 : 1;
        }
        case NAV_BACK:
            if (g_nav_depth <= 0) return 3;
            pop_view();
            return 2;
        case NAV_RIGHT: {
            if (sel >= 0 && sel < g_item_count) {
                ItemKind k = g_items[sel].kind;
                if (k == ITEM_START_MENU_ROOT || k == ITEM_SYSTEM_TOOLS || k == ITEM_FOLDER) {
                    activate_selected_item();
                    return 2;
                }
            }
            return 3;
        }
        case NAV_REFRESH:
            refresh_current_view();
            return 2;
        default:
            return 0;
    }
}

static LRESULT CALLBACK listbox_proc(HWND hwnd, UINT msg, WPARAM wp, LPARAM lp) {
    if (msg == WM_KEYDOWN) {
        switch (wp) {
            case VK_RETURN:
            case VK_SPACE:
                activate_selected_item();
                return 0;
            case VK_BACK:
            case VK_ESCAPE:
            case VK_LEFT:
                pop_view();
                return 0;
            case VK_RIGHT: {
                int idx = (int)SendMessageW(hwnd, LB_GETCURSEL, 0, 0);
                if (idx >= 0 && idx < g_item_count) {
                    ItemKind k = g_items[idx].kind;
                    if (k == ITEM_START_MENU_ROOT || k == ITEM_SYSTEM_TOOLS || k == ITEM_FOLDER) {
                        activate_selected_item();
                        return 0;
                    }
                }
                return 0;
            }
            case VK_F5:
                refresh_current_view();
                return 0;
            default:
                break;
        }
    }
    return CallWindowProcW(g_orig_list_proc, hwnd, msg, wp, lp);
}

static LRESULT CALLBACK main_wnd_proc(HWND hwnd, UINT msg, WPARAM wp, LPARAM lp) {
    switch (msg) {
        case WM_CREATE: {
            g_hwnd = hwnd;
            g_bg_brush = CreateSolidBrush(RGB(20, 20, 20));
            g_font = CreateFontW(-22, 0, 0, 0, FW_NORMAL, FALSE, FALSE, FALSE,
                                 DEFAULT_CHARSET, OUT_DEFAULT_PRECIS, CLIP_DEFAULT_PRECIS,
                                 CLEARTYPE_QUALITY, DEFAULT_PITCH | FF_SWISS, L"Segoe UI");
            g_listbox = CreateWindowExW(
                0, L"LISTBOX", L"Danh sách mục màn hình chính",
                WS_CHILD | WS_VISIBLE | WS_VSCROLL | WS_TABSTOP |
                LBS_NOTIFY | LBS_NOINTEGRALHEIGHT | LBS_HASSTRINGS,
                0, 0, 100, 100, hwnd, (HMENU)(INT_PTR)IDC_LAUNCHER_LIST,
                GetModuleHandleW(NULL), NULL);
            if (g_font) SendMessageW(g_listbox, WM_SETFONT, (WPARAM)g_font, TRUE);
            g_orig_list_proc = (WNDPROC)SetWindowLongPtrW(g_listbox, GWLP_WNDPROC, (LONG_PTR)listbox_proc);

            g_nav_depth = 0;
            memset(&g_nav[0], 0, sizeof(g_nav[0]));
            g_nav[0].kind = VIEW_ROOT;
            wcsncpy(g_nav[0].title, L"Màn hình chính", 255);
            populate_current_view(NULL, 0);
            SetFocus(g_listbox);
            SetTimer(hwnd, IDT_FOCUS_GUARD, 350, NULL);
            return 0;
        }
        case WM_SIZE:
            if (g_listbox) {
                MoveWindow(g_listbox, 0, 0, LOWORD(lp), HIWORD(lp), TRUE);
            }
            return 0;
        case WM_SETFOCUS:
            if (g_listbox) SetFocus(g_listbox);
            return 0;
        case WM_ACTIVATE:
            if (LOWORD(wp) != WA_INACTIVE) {
                if (g_nav_depth == 0) refresh_current_view();
                if (g_listbox) SetFocus(g_listbox);
            }
            return 0;
        case WM_APP_REFRESH:
            g_nav_depth = 0;
            refresh_current_view();
            if (g_listbox) SetFocus(g_listbox);
            return 0;
        case WM_APP_START_MENU:
            g_nav_depth = 0;
            populate_current_view(NULL, 0);
            push_view(VIEW_START_MENU_ROOT, L"Chương trình — Màn hình chính", NULL);
            return 0;
        case WM_APP_RUN_DIALOG:
            open_run_dialog();
            return 0;
        case WM_APP_NAV_ACTION:
            return handle_nav_action(wp);
        case WM_TIMER:
            if (wp == IDT_FOCUS_GUARD) {
                if ((!g_run_dlg || !IsWindow(g_run_dlg)) &&
                    GetForegroundWindow() == NULL &&
                    IsWindowVisible(hwnd) && !IsIconic(hwnd)) {
                    SetForegroundWindow(hwnd);
                    if (g_listbox) SetFocus(g_listbox);
                }
                return 0;
            }
            break;
        case WM_COMMAND:
            if (LOWORD(wp) == IDC_LAUNCHER_LIST && HIWORD(wp) == LBN_DBLCLK) {
                activate_selected_item();
                return 0;
            }
            break;
        case WM_CTLCOLORLISTBOX: {
            HDC hdc = (HDC)wp;
            SetTextColor(hdc, RGB(240, 240, 240));
            SetBkColor(hdc, RGB(20, 20, 20));
            return (LRESULT)g_bg_brush;
        }
        case WM_ERASEBKGND: {
            RECT rc;
            GetClientRect(hwnd, &rc);
            FillRect((HDC)wp, &rc, g_bg_brush);
            return 1;
        }
        case WM_CLOSE:
            /* Never close root Launcher on Alt+F4 so blind users are never stranded. */
            if (g_nav_depth > 0) {
                g_nav_depth = 0;
                populate_current_view(NULL, g_nav[0].saved_index);
                if (g_listbox) SetFocus(g_listbox);
            }
            return 0;
        case WM_DESTROY:
            KillTimer(hwnd, IDT_FOCUS_GUARD);
            if (g_font) { DeleteObject(g_font); g_font = NULL; }
            if (g_bg_brush) { DeleteObject(g_bg_brush); g_bg_brush = NULL; }
            PostQuitMessage(0);
            return 0;
        default:
            break;
    }
    return DefWindowProcW(hwnd, msg, wp, lp);
}

int WINAPI wWinMain(HINSTANCE hinst, HINSTANCE hprev, LPWSTR cmdline, int show) {
    (void)hprev;
    (void)show;
    bool open_run = (cmdline && wcsstr(cmdline, L"--run") != NULL);

    HWND existing = FindWindowW(LAUNCHER_CLASS, NULL);
    if (existing && IsWindow(existing)) {
        if (IsIconic(existing)) ShowWindow(existing, SW_RESTORE);
        SetForegroundWindow(existing);
        PostMessageW(existing, open_run ? WM_APP_RUN_DIALOG : WM_APP_REFRESH, 0, 0);
        return 0;
    }

    WNDCLASSW wc;
    memset(&wc, 0, sizeof(wc));
    wc.lpfnWndProc = main_wnd_proc;
    wc.hInstance = hinst;
    wc.lpszClassName = LAUNCHER_CLASS;
    wc.hCursor = LoadCursorW(NULL, IDC_ARROW);
    wc.hbrBackground = (HBRUSH)(COLOR_WINDOW + 1);
    if (!RegisterClassW(&wc)) return 1;

    WNDCLASSW rwc;
    memset(&rwc, 0, sizeof(rwc));
    rwc.lpfnWndProc = run_dlg_proc;
    rwc.hInstance = hinst;
    rwc.lpszClassName = RUN_DLG_CLASS;
    rwc.hCursor = LoadCursorW(NULL, IDC_ARROW);
    rwc.hbrBackground = (HBRUSH)(COLOR_BTNFACE + 1);
    RegisterClassW(&rwc);

    int w = GetSystemMetrics(SM_CXSCREEN);
    int h = GetSystemMetrics(SM_CYSCREEN);
    if (w < 640) w = 800;
    if (h < 480) h = 600;

    HWND hwnd = CreateWindowExW(
        0, LAUNCHER_CLASS, L"Màn hình chính",
        WS_OVERLAPPEDWINDOW | WS_VISIBLE | WS_MAXIMIZE,
        0, 0, w, h, NULL, NULL, hinst, NULL);
    if (!hwnd) return 1;

    ShowWindow(hwnd, SW_SHOWMAXIMIZED);
    UpdateWindow(hwnd);
    if (open_run) PostMessageW(hwnd, WM_APP_RUN_DIALOG, 0, 0);

    MSG msg;
    while (GetMessageW(&msg, NULL, 0, 0) > 0) {
        if (g_run_dlg && IsDialogMessageW(g_run_dlg, &msg)) continue;
        TranslateMessage(&msg);
        DispatchMessageW(&msg);
    }
    return (int)msg.wParam;
}
