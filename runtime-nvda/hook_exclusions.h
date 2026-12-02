/* SPDX-License-Identifier: MIT
 * Safety guards, process exclusions, architecture validation, kill switch,
 * and circuit breaker for Winlator targeted native accessibility hooks.
 */
#ifndef WINLATOR_HOOK_EXCLUSIONS_H
#define WINLATOR_HOOK_EXCLUSIONS_H

#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <stdint.h>
#include <string.h>
#include <wchar.h>

#ifndef IMAGE_FILE_MACHINE_I386
#define IMAGE_FILE_MACHINE_I386  0x014C
#endif
#ifndef IMAGE_FILE_MACHINE_AMD64
#define IMAGE_FILE_MACHINE_AMD64 0x8664
#endif
#ifndef IMAGE_FILE_MACHINE_ARM64
#define IMAGE_FILE_MACHINE_ARM64 0xAA64
#endif

#define HOOK_KILL_SWITCH_PATH L"C:\\winlator-nvda\\config\\winlator-disable-native-hooks.flag"
#define HOOK_CB_FAIL_THRESHOLD 5
#define HOOK_CB_COOLDOWN_MS    5000ULL

typedef struct {
    LONG fail_count;
    ULONGLONG open_until_ms;
    BOOL permanently_tripped;
    LONG trip_count;
} HookCircuitBreaker;

static inline void hook_cb_init(HookCircuitBreaker *cb) {
    if (!cb) return;
    cb->fail_count = 0;
    cb->open_until_ms = 0;
    cb->permanently_tripped = FALSE;
    cb->trip_count = 0;
}

static inline BOOL hook_cb_is_open(HookCircuitBreaker *cb) {
    if (!cb) return TRUE;
    if (cb->permanently_tripped) return TRUE;
    if (cb->open_until_ms == 0) return FALSE;
    ULONGLONG now = GetTickCount64();
    if (now < cb->open_until_ms) {
        return TRUE;
    }
    cb->open_until_ms = 0;
    cb->fail_count = 0;
    return FALSE;
}

static inline void hook_cb_record_success(HookCircuitBreaker *cb) {
    if (!cb) return;
    cb->fail_count = 0;
    cb->open_until_ms = 0;
}

static inline void hook_cb_record_failure(HookCircuitBreaker *cb) {
    if (!cb) return;
    cb->fail_count++;
    if (cb->fail_count >= HOOK_CB_FAIL_THRESHOLD) {
        cb->trip_count++;
        if (cb->trip_count >= 3) {
            cb->permanently_tripped = TRUE;
        } else {
            cb->open_until_ms = GetTickCount64() + HOOK_CB_COOLDOWN_MS;
        }
        cb->fail_count = 0;
    }
}

static inline const wchar_t *hook_basename_w(const wchar_t *path) {
    if (!path) return L"";
    const wchar_t *base = path;
    for (const wchar_t *p = path; *p; p++) {
        if (*p == L'\\' || *p == L'/') base = p + 1;
    }
    return base;
}

static inline BOOL hook_kill_switch_active(void) {
    DWORD attrs = GetFileAttributesW(HOOK_KILL_SWITCH_PATH);
    if (attrs == INVALID_FILE_ATTRIBUTES || (attrs & FILE_ATTRIBUTE_DIRECTORY)) {
        return FALSE;
    }

    HANDLE file = CreateFileW(
        HOOK_KILL_SWITCH_PATH,
        GENERIC_READ,
        FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
        NULL,
        OPEN_EXISTING,
        FILE_ATTRIBUTE_NORMAL,
        NULL
    );
    if (file == INVALID_HANDLE_VALUE) {
        /* Flag file exists but unreadable -> fail closed (disable hooks). */
        return TRUE;
    }

    char buf[64];
    DWORD bytes_read = 0;
    BOOL ok = ReadFile(file, buf, sizeof(buf) - 1, &bytes_read, NULL);
    CloseHandle(file);
    if (!ok) {
        return TRUE;
    }
    buf[bytes_read] = '\0';

    size_t start = 0;
    while (start < bytes_read &&
           (buf[start] == ' ' || buf[start] == '\t' || buf[start] == '\r' || buf[start] == '\n')) {
        start++;
    }
    size_t end = bytes_read;
    while (end > start &&
           (buf[end - 1] == ' ' || buf[end - 1] == '\t' || buf[end - 1] == '\r' || buf[end - 1] == '\n')) {
        end--;
    }
    buf[end] = '\0';

    const char *val = buf + start;
    if (_stricmp(val, "0") == 0 || _stricmp(val, "off") == 0 ||
        _stricmp(val, "false") == 0 || _stricmp(val, "no") == 0 ||
        _stricmp(val, "disable") == 0 || _stricmp(val, "disabled") == 0) {
        return FALSE;
    }
    return TRUE;
}

static inline uint16_t hook_pe_machine_from_memory(HMODULE mod) {
    if (!mod) return 0;
    const uint8_t *base = (const uint8_t *)mod;
    const IMAGE_DOS_HEADER *dos = (const IMAGE_DOS_HEADER *)base;
    if (dos->e_magic != IMAGE_DOS_SIGNATURE ||
        dos->e_lfanew < (LONG)sizeof(IMAGE_DOS_HEADER) ||
        dos->e_lfanew > 0x100000) {
        return 0;
    }
    const IMAGE_NT_HEADERS *nt = (const IMAGE_NT_HEADERS *)(base + dos->e_lfanew);
    if (nt->Signature != IMAGE_NT_SIGNATURE) return 0;
    switch (nt->FileHeader.Machine) {
        case IMAGE_FILE_MACHINE_I386:
        case IMAGE_FILE_MACHINE_AMD64:
        case IMAGE_FILE_MACHINE_ARM64:
            return nt->FileHeader.Machine;
        default:
            return 0;
    }
}

static inline uint16_t hook_current_process_machine(void) {
    uint16_t m = hook_pe_machine_from_memory(GetModuleHandleW(NULL));
    if (m != 0) return m;
#if defined(_M_AMD64) || defined(__x86_64__)
    return IMAGE_FILE_MACHINE_AMD64;
#elif defined(_M_IX86) || defined(__i386__)
    return IMAGE_FILE_MACHINE_I386;
#elif defined(_M_ARM64) || defined(__aarch64__)
    return IMAGE_FILE_MACHINE_ARM64;
#else
    return 0;
#endif
}

static inline BOOL hook_is_supported_arch(void) {
    uint16_t m = hook_current_process_machine();
#if defined(_M_AMD64) || defined(__x86_64__)
    return m == IMAGE_FILE_MACHINE_AMD64;
#elif defined(_M_IX86) || defined(__i386__)
    return m == IMAGE_FILE_MACHINE_I386;
#else
    return FALSE;
#endif
}

static inline BOOL hook_is_excluded_path(const wchar_t *path) {
    const wchar_t *name = hook_basename_w(path);
    static const wchar_t *const kExcluded[] = {
        /* Wine / Windows core system processes */
        L"wineboot.exe",
        L"winemenubuilder.exe",
        L"services.exe",
        L"winedevice.exe",
        L"plugplay.exe",
        L"svchost.exe",
        L"rpcss.exe",
        L"explorer.exe",
        L"winhandler.exe",
        L"start.exe",
        L"conhost.exe",
        L"cmd.exe",
        L"rundll32.exe",
        L"regedit.exe",
        L"msiexec.exe",
        L"wfm.exe",
        L"taskmgr.exe",
        L"winecfg.exe",
        L"csrss.exe",
        L"lsass.exe",
        L"smss.exe",
        L"spoolsv.exe",
        /* NVDA & Winlator accessibility helpers */
        L"nvda.exe",
        L"nvdahelperremoteloader.exe",
        L"nvda-launcher.exe",
        L"nvda_slave.exe",
        L"nvda_uiaccess.exe",
        L"winlator-a11y.exe",
        L"winlator-xproc-x86.exe",
        L"winlator-xproc-x64.exe",
        /* Anti-cheat / DRM */
        L"easyanticheat.exe",
        L"easyanticheat_eos.exe",
        L"eac_launcher.exe",
        L"battleye.exe",
        L"beservice.exe",
        L"beclient.exe",
        L"beclient_x64.exe",
        L"vgc.exe",
        L"vgtray.exe",
        L"gameguard.des",
        L"nprotect.exe",
        L"xigncode.exe",
        L"denuvo.exe",
        L"securom.exe",
        L"punkbuster.exe",
        L"pbsvc.exe",
        L"equ8.exe",
        L"ricochet.exe",
        L"fairfight.exe",
        /* Debuggers & reverse-engineering tools */
        L"x64dbg.exe",
        L"x32dbg.exe",
        L"ollydbg.exe",
        L"windbg.exe",
        L"cdb.exe",
        L"ntsd.exe",
        L"gdb.exe",
        L"lldb.exe",
        L"ida.exe",
        L"ida64.exe",
        L"idag.exe",
        L"idag64.exe",
        L"procmon.exe",
        L"procmon64.exe",
        L"procexp.exe",
        L"procexp64.exe",
        L"cheatengine-x86_64.exe",
        L"cheatengine-i386.exe",
        NULL
    };

    for (int i = 0; kExcluded[i] != NULL; i++) {
        if (_wcsicmp(name, kExcluded[i]) == 0) return TRUE;
    }
    return FALSE;
}

static inline BOOL hook_is_excluded_process(void) {
    wchar_t path[MAX_PATH];
    DWORD len=GetModuleFileNameW(NULL,path,MAX_PATH);
    return len==0 || len>=MAX_PATH || hook_is_excluded_path(path);
}
static inline BOOL hook_is_foreground_thread_safe(HWND hwnd) {
    if (!hwnd || !IsWindow(hwnd)) return FALSE;
    if (!hook_is_supported_arch()) return FALSE;

    DWORD win_pid = 0;
    DWORD win_tid = GetWindowThreadProcessId(hwnd, &win_pid);
    if (win_tid == 0 || win_pid != GetCurrentProcessId()) {
        return FALSE;
    }

    HWND fg = GetForegroundWindow();
    if (fg) {
        DWORD fg_pid = 0;
        GetWindowThreadProcessId(fg, &fg_pid);
        if (fg_pid != GetCurrentProcessId()) {
            return FALSE;
        }
    }
    return TRUE;
}

#endif /* WINLATOR_HOOK_EXCLUSIONS_H */
