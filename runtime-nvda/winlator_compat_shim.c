/* SPDX-License-Identifier: MIT
 * Lightweight Win32/Win64 compatibility & screen-reader redirect shim for Winlator/Wine.
 * Loaded into user/game processes via AppInit_DLLs (winlator-compat.dll).
 *
 * 1. Fixes EasyLanguage (eAPI) infinite Sleep(800) hang when Wine's
 *    NtQuerySystemInformation(SystemPerformanceInformation) stub returns IdleTime == 0.
 * 2. Redirects game-bundled screen-reader DLLs (nvdaControllerClient*, ZDSRAPI*,
 *    BoyCtrl*, Tolk*) to Winlator's Android TTS shims in C:\winlator-nvda\shim\.
 *
 * Uses safe IAT + GetProcAddress hooking only (no inline code patching),
 * ensuring full compatibility with Box64 ARM64 Dynarec and WoW64.
 */
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <tlhelp32.h>
#include <stdint.h>
#include <string.h>
#include <wchar.h>

#ifdef _WIN64
#define SHIM_ARCH_DIR L"C:\\winlator-nvda\\shim\\x64\\"
#else
#define SHIM_ARCH_DIR L"C:\\winlator-nvda\\shim\\x86\\"
#endif

typedef LONG (WINAPI *PFN_NtQuerySystemInformation)(ULONG, PVOID, ULONG, PULONG);
typedef HMODULE (WINAPI *PFN_LoadLibraryA)(LPCSTR);
typedef HMODULE (WINAPI *PFN_LoadLibraryW)(LPCWSTR);
typedef HMODULE (WINAPI *PFN_LoadLibraryExA)(LPCSTR, HANDLE, DWORD);
typedef HMODULE (WINAPI *PFN_LoadLibraryExW)(LPCWSTR, HANDLE, DWORD);
typedef FARPROC (WINAPI *PFN_GetProcAddress)(HMODULE, LPCSTR);

static HMODULE g_self = NULL;
static HMODULE g_ntdll = NULL;
static HMODULE g_kernel32 = NULL;
static HMODULE g_kernelbase = NULL;

static PFN_NtQuerySystemInformation g_orig_NtQuerySystemInformation = NULL;
static PFN_LoadLibraryA g_orig_LoadLibraryA = NULL;
static PFN_LoadLibraryW g_orig_LoadLibraryW = NULL;
static PFN_LoadLibraryExA g_orig_LoadLibraryExA = NULL;
static PFN_LoadLibraryExW g_orig_LoadLibraryExW = NULL;
static PFN_GetProcAddress g_orig_GetProcAddress = NULL;

static volatile LONG g_idle_seq = 0;

static void patch_module_iat(HMODULE mod);
static void patch_all_loaded_modules(void);

static const wchar_t *basename_w(const wchar_t *path) {
    const wchar_t *base = path;
    for (const wchar_t *p = path; *p; p++) {
        if (*p == L'\\' || *p == L'/') base = p + 1;
    }
    return base;
}

static BOOL is_excluded_process(void) {
    wchar_t path[MAX_PATH];
    DWORD len = GetModuleFileNameW(NULL, path, MAX_PATH);
    if (len == 0 || len >= MAX_PATH) return TRUE;

    const wchar_t *name = basename_w(path);
    static const wchar_t *const kExcluded[] = {
        L"nvda.exe",
        L"nvdahelperremoteloader.exe",
        L"nvda-launcher.exe",
        L"wfm.exe",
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
        L"winlator-a11y.exe",
        NULL
    };
    for (int i = 0; kExcluded[i] != NULL; i++) {
        if (_wcsicmp(name, kExcluded[i]) == 0) return TRUE;
    }
    return FALSE;
}

static BOOL is_system_or_shim_module(HMODULE mod) {
    if (!mod || mod == g_self || mod == g_ntdll || mod == g_kernel32 || mod == g_kernelbase) {
        return TRUE;
    }
    wchar_t path[MAX_PATH];
    DWORD len = GetModuleFileNameW(mod, path, MAX_PATH);
    if (len == 0 || len >= MAX_PATH) return TRUE;

    if (_wcsnicmp(path, L"C:\\windows\\", 11) == 0) return TRUE;
    if (_wcsnicmp(path, L"C:\\winlator-nvda\\", 17) == 0) return TRUE;
    return FALSE;
}

static BOOL resolve_shim_path_w(const wchar_t *input, wchar_t out_path[MAX_PATH]) {
    if (!input || !input[0]) return FALSE;
    const wchar_t *base = basename_w(input);
    const wchar_t *mapped = NULL;

    if (_wcsicmp(base, L"nvdaControllerClient.dll") == 0) {
        mapped = SHIM_ARCH_DIR L"nvdaControllerClient.dll";
    } else if (_wcsicmp(base, L"nvdaControllerClient32.dll") == 0) {
        mapped = L"C:\\winlator-nvda\\shim\\x86\\nvdaControllerClient32.dll";
    } else if (_wcsicmp(base, L"nvdaControllerClient64.dll") == 0) {
        mapped = L"C:\\winlator-nvda\\shim\\x64\\nvdaControllerClient64.dll";
    } else if (_wcsicmp(base, L"ZDSRAPI.dll") == 0) {
        mapped = SHIM_ARCH_DIR L"ZDSRAPI.dll";
    } else if (_wcsicmp(base, L"ZDSRAPI_x64.dll") == 0) {
        mapped = L"C:\\winlator-nvda\\shim\\x64\\ZDSRAPI_x64.dll";
    } else if (_wcsicmp(base, L"BoyCtrl.dll") == 0) {
        mapped = SHIM_ARCH_DIR L"BoyCtrl.dll";
    } else if (_wcsicmp(base, L"BoyCtrl64.dll") == 0) {
        mapped = L"C:\\winlator-nvda\\shim\\x64\\BoyCtrl64.dll";
    } else if (_wcsicmp(base, L"Tolk.dll") == 0) {
        mapped = SHIM_ARCH_DIR L"Tolk.dll";
    } else if (_wcsicmp(base, L"Tolk64.dll") == 0) {
        mapped = L"C:\\winlator-nvda\\shim\\x64\\Tolk64.dll";
    }

    if (!mapped) return FALSE;
    if (_wcsicmp(input, mapped) == 0) return FALSE;

    DWORD attrs = GetFileAttributesW(mapped);
    if (attrs == INVALID_FILE_ATTRIBUTES || (attrs & FILE_ATTRIBUTE_DIRECTORY)) {
        return FALSE;
    }
    wcsncpy(out_path, mapped, MAX_PATH - 1);
    out_path[MAX_PATH - 1] = L'\0';
    return TRUE;
}

static BOOL resolve_shim_path_a(const char *input, wchar_t out_path[MAX_PATH]) {
    if (!input || !input[0]) return FALSE;
    wchar_t wide[MAX_PATH];
    int n = MultiByteToWideChar(CP_ACP, 0, input, -1, wide, MAX_PATH);
    if (n <= 0) return FALSE;
    return resolve_shim_path_w(wide, out_path);
}

static LONG WINAPI hooked_NtQuerySystemInformation(ULONG info_class, PVOID info, ULONG info_len, PULONG ret_len) {
    LONG status = g_orig_NtQuerySystemInformation
        ? g_orig_NtQuerySystemInformation(info_class, info, info_len, ret_len)
        : (LONG)0xC0000001L;
    if (status == 0 && info_class == 2 /* SystemPerformanceInformation */ &&
        info != NULL && info_len >= sizeof(LONGLONG)) {
        LONGLONG *idle_time = (LONGLONG *)info;
        if (*idle_time == 0) {
            LONG seq = InterlockedIncrement(&g_idle_seq);
            LONGLONG ticks_100ns = (LONGLONG)(DWORD)GetTickCount() * 10000LL;
            *idle_time = ticks_100ns + (LONGLONG)seq * 100000LL + 10000000LL;
        }
    }
    return status;
}

static HMODULE WINAPI hooked_LoadLibraryW(LPCWSTR path) {
    wchar_t shim[MAX_PATH];
    if (resolve_shim_path_w(path, shim)) {
        return g_orig_LoadLibraryW(shim);
    }
    HMODULE mod = g_orig_LoadLibraryW(path);
    if (mod && !is_system_or_shim_module(mod)) {
        patch_all_loaded_modules();
    }
    return mod;
}

static HMODULE WINAPI hooked_LoadLibraryA(LPCSTR path) {
    wchar_t shim[MAX_PATH];
    if (resolve_shim_path_a(path, shim)) {
        return g_orig_LoadLibraryW(shim);
    }
    HMODULE mod = g_orig_LoadLibraryA(path);
    if (mod && !is_system_or_shim_module(mod)) {
        patch_all_loaded_modules();
    }
    return mod;
}

static HMODULE WINAPI hooked_LoadLibraryExW(LPCWSTR path, HANDLE file, DWORD flags) {
    DWORD data_flags = LOAD_LIBRARY_AS_DATAFILE | LOAD_LIBRARY_AS_IMAGE_RESOURCE;
    if (!(flags & data_flags)) {
        wchar_t shim[MAX_PATH];
        if (resolve_shim_path_w(path, shim)) {
            return g_orig_LoadLibraryExW(shim, file, flags);
        }
    }
    HMODULE mod = g_orig_LoadLibraryExW(path, file, flags);
    if (mod && !(flags & data_flags) && !is_system_or_shim_module(mod)) {
        patch_all_loaded_modules();
    }
    return mod;
}

static HMODULE WINAPI hooked_LoadLibraryExA(LPCSTR path, HANDLE file, DWORD flags) {
    DWORD data_flags = LOAD_LIBRARY_AS_DATAFILE | LOAD_LIBRARY_AS_IMAGE_RESOURCE;
    if (!(flags & data_flags)) {
        wchar_t shim[MAX_PATH];
        if (resolve_shim_path_a(path, shim)) {
            return g_orig_LoadLibraryExW(shim, file, flags);
        }
    }
    HMODULE mod = g_orig_LoadLibraryExA(path, file, flags);
    if (mod && !(flags & data_flags) && !is_system_or_shim_module(mod)) {
        patch_all_loaded_modules();
    }
    return mod;
}

static FARPROC WINAPI hooked_GetProcAddress(HMODULE mod, LPCSTR proc_name) {
    FARPROC result = g_orig_GetProcAddress(mod, proc_name);
    if (!result || ((ULONG_PTR)proc_name >> 16) == 0) {
        return result;
    }
    if (mod == g_ntdll) {
        if (strcmp(proc_name, "NtQuerySystemInformation") == 0 ||
            strcmp(proc_name, "ZwQuerySystemInformation") == 0) {
            return (FARPROC)(void *)hooked_NtQuerySystemInformation;
        }
    } else if (mod == g_kernel32 || (g_kernelbase && mod == g_kernelbase)) {
        if (strcmp(proc_name, "LoadLibraryA") == 0) return (FARPROC)(void *)hooked_LoadLibraryA;
        if (strcmp(proc_name, "LoadLibraryW") == 0) return (FARPROC)(void *)hooked_LoadLibraryW;
        if (strcmp(proc_name, "LoadLibraryExA") == 0) return (FARPROC)(void *)hooked_LoadLibraryExA;
        if (strcmp(proc_name, "LoadLibraryExW") == 0) return (FARPROC)(void *)hooked_LoadLibraryExW;
    }
    return result;
}

static void *replacement_for_import(const char *func_name) {
    if (!func_name) return NULL;
    if (strcmp(func_name, "NtQuerySystemInformation") == 0 ||
        strcmp(func_name, "ZwQuerySystemInformation") == 0) {
        return (void *)hooked_NtQuerySystemInformation;
    }
    if (strcmp(func_name, "LoadLibraryA") == 0) return (void *)hooked_LoadLibraryA;
    if (strcmp(func_name, "LoadLibraryW") == 0) return (void *)hooked_LoadLibraryW;
    if (strcmp(func_name, "LoadLibraryExA") == 0) return (void *)hooked_LoadLibraryExA;
    if (strcmp(func_name, "LoadLibraryExW") == 0) return (void *)hooked_LoadLibraryExW;
    if (strcmp(func_name, "GetProcAddress") == 0) return (void *)hooked_GetProcAddress;
    return NULL;
}

static void patch_module_iat(HMODULE mod) {
    if (!mod) return;
    uint8_t *base = (uint8_t *)mod;
    IMAGE_DOS_HEADER *dos = (IMAGE_DOS_HEADER *)base;
    if (dos->e_magic != IMAGE_DOS_SIGNATURE || dos->e_lfanew <= 0 || dos->e_lfanew > 0x100000) {
        return;
    }

    IMAGE_NT_HEADERS *nt = (IMAGE_NT_HEADERS *)(base + dos->e_lfanew);
    if (nt->Signature != IMAGE_NT_SIGNATURE) return;

    IMAGE_DATA_DIRECTORY dir = nt->OptionalHeader.DataDirectory[IMAGE_DIRECTORY_ENTRY_IMPORT];
    if (dir.VirtualAddress == 0 || dir.Size < sizeof(IMAGE_IMPORT_DESCRIPTOR)) return;

    IMAGE_IMPORT_DESCRIPTOR *desc = (IMAGE_IMPORT_DESCRIPTOR *)(base + dir.VirtualAddress);
    for (; desc->Name != 0; desc++) {
        if (desc->FirstThunk == 0) continue;
        IMAGE_THUNK_DATA *orig_thunk = (IMAGE_THUNK_DATA *)(base + (desc->OriginalFirstThunk ? desc->OriginalFirstThunk : desc->FirstThunk));
        IMAGE_THUNK_DATA *iat_thunk = (IMAGE_THUNK_DATA *)(base + desc->FirstThunk);

        for (; orig_thunk->u1.AddressOfData != 0 && iat_thunk->u1.Function != 0; orig_thunk++, iat_thunk++) {
            if (IMAGE_SNAP_BY_ORDINAL(orig_thunk->u1.Ordinal)) continue;
            IMAGE_IMPORT_BY_NAME *imp = (IMAGE_IMPORT_BY_NAME *)(base + orig_thunk->u1.AddressOfData);
            void *replacement = replacement_for_import((const char *)imp->Name);
            if (!replacement) continue;
            if ((ULONG_PTR)iat_thunk->u1.Function == (ULONG_PTR)replacement) continue;

            DWORD old_prot = 0;
            if (VirtualProtect(&iat_thunk->u1.Function, sizeof(ULONG_PTR), PAGE_READWRITE, &old_prot)) {
                iat_thunk->u1.Function = (ULONG_PTR)replacement;
                VirtualProtect(&iat_thunk->u1.Function, sizeof(ULONG_PTR), old_prot, &old_prot);
            }
        }
    }
}

static void patch_all_loaded_modules(void) {
    HANDLE snap = CreateToolhelp32Snapshot(TH32CS_SNAPMODULE, GetCurrentProcessId());
    if (snap == INVALID_HANDLE_VALUE) return;

    MODULEENTRY32W me;
    me.dwSize = sizeof(me);
    if (Module32FirstW(snap, &me)) {
        do {
            HMODULE h = me.hModule;
            if (h && !is_system_or_shim_module(h)) {
                patch_module_iat(h);
            }
        } while (Module32NextW(snap, &me));
    }
    CloseHandle(snap);
}

BOOL WINAPI DllMain(HINSTANCE instance, DWORD reason, LPVOID reserved) {
    (void)reserved;
    if (reason != DLL_PROCESS_ATTACH) return TRUE;
    DisableThreadLibraryCalls(instance);
    g_self = instance;

    if (is_excluded_process()) return TRUE;

    g_ntdll = GetModuleHandleW(L"ntdll.dll");
    g_kernel32 = GetModuleHandleW(L"kernel32.dll");
    g_kernelbase = GetModuleHandleW(L"kernelbase.dll");
    if (!g_ntdll || !g_kernel32) return TRUE;

    g_orig_GetProcAddress = GetProcAddress;
    g_orig_NtQuerySystemInformation = (PFN_NtQuerySystemInformation)(void *)g_orig_GetProcAddress(g_ntdll, "NtQuerySystemInformation");
    g_orig_LoadLibraryA = (PFN_LoadLibraryA)(void *)g_orig_GetProcAddress(g_kernel32, "LoadLibraryA");
    g_orig_LoadLibraryW = (PFN_LoadLibraryW)(void *)g_orig_GetProcAddress(g_kernel32, "LoadLibraryW");
    g_orig_LoadLibraryExA = (PFN_LoadLibraryExA)(void *)g_orig_GetProcAddress(g_kernel32, "LoadLibraryExA");
    g_orig_LoadLibraryExW = (PFN_LoadLibraryExW)(void *)g_orig_GetProcAddress(g_kernel32, "LoadLibraryExW");

    if (!g_orig_NtQuerySystemInformation || !g_orig_LoadLibraryA || !g_orig_LoadLibraryW ||
        !g_orig_LoadLibraryExA || !g_orig_LoadLibraryExW) {
        return TRUE;
    }

    HMODULE exe = GetModuleHandleW(NULL);
    if (exe) {
        patch_module_iat(exe);
    }
    return TRUE;
}
