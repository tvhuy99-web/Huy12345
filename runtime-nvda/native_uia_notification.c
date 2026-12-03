/* SPDX-License-Identifier: MIT
 * Scoped IAT/export hook for UIA Notification events (x86/x64, C11).
 * Intercepts UiaRaiseNotificationEvent and forwards displayString via ws_speak_w()
 * to Winlator's shared speech orchestrator ONLY when:
 *   1. Kill switch C:\winlator-nvda\config\winlator-disable-uia-hook.flag is absent.
 *   2. Native Wine UIA either returned E_NOTIMPL/error or no UIA client is listening
 *      (preventing duplicate speech when a real UIA client already handles it).
 *
 * Uses safe IAT + GetProcAddress hooking only (no inline code patching),
 * compatible with Box64 ARM64 Dynarec and WoW64.
 */
#define WS_SOURCE "uia_notification"
#include "winlator_speech_common.h"
#include <oleauto.h>
#include <tlhelp32.h>
#include <wchar.h>

#ifndef IMAGE_FILE_MACHINE_I386
#define IMAGE_FILE_MACHINE_I386 0x014C
#endif
#ifndef IMAGE_FILE_MACHINE_AMD64
#define IMAGE_FILE_MACHINE_AMD64 0x8664
#endif
#ifndef IMAGE_FILE_MACHINE_ARM64
#define IMAGE_FILE_MACHINE_ARM64 0xAA64
#endif

#ifndef LOAD_LIBRARY_AS_DATAFILE
#define LOAD_LIBRARY_AS_DATAFILE 0x00000002
#endif
#ifndef LOAD_LIBRARY_AS_IMAGE_RESOURCE
#define LOAD_LIBRARY_AS_IMAGE_RESOURCE 0x00000020
#endif
#ifndef LOAD_LIBRARY_AS_DATAFILE_EXCLUSIVE
#define LOAD_LIBRARY_AS_DATAFILE_EXCLUSIVE 0x00000040
#endif

#define DATAFILE_LOAD_FLAGS \
    (LOAD_LIBRARY_AS_DATAFILE | LOAD_LIBRARY_AS_IMAGE_RESOURCE | LOAD_LIBRARY_AS_DATAFILE_EXCLUSIVE)

#define UIA_DISABLE_FLAG_PATH L"C:\\winlator-nvda\\config\\winlator-disable-uia-hook.flag"

typedef struct IRawElementProviderSimple IRawElementProviderSimple;

typedef enum {
    UIA_NotificationProcessing_ImportantAll = 0,
    UIA_NotificationProcessing_ImportantMostRecent = 1,
    UIA_NotificationProcessing_All = 2,
    UIA_NotificationProcessing_MostRecent = 3,
    UIA_NotificationProcessing_CurrentThenMostRecent = 4
} UiaNotificationProcessing;

typedef HRESULT (WINAPI *PFN_UiaRaiseNotificationEvent)(
    IRawElementProviderSimple *provider,
    int notificationKind,
    int notificationProcessing,
    BSTR displayString,
    BSTR activityId
);
typedef BOOL (WINAPI *PFN_UiaClientsAreListening)(void);

typedef HMODULE (WINAPI *PFN_LoadLibraryA)(LPCSTR);
typedef HMODULE (WINAPI *PFN_LoadLibraryW)(LPCWSTR);
typedef HMODULE (WINAPI *PFN_LoadLibraryExA)(LPCSTR, HANDLE, DWORD);
typedef HMODULE (WINAPI *PFN_LoadLibraryExW)(LPCWSTR, HANDLE, DWORD);
typedef FARPROC (WINAPI *PFN_GetProcAddress)(HMODULE, LPCSTR);

static HMODULE g_self = NULL;
static HMODULE g_kernel32 = NULL;
static HMODULE g_kernelbase = NULL;
static HMODULE g_uia_mod = NULL;
static DWORD g_tls_reentry = TLS_OUT_OF_INDEXES;

static PFN_UiaRaiseNotificationEvent g_orig_UiaRaiseNotificationEvent = NULL;
static PFN_UiaClientsAreListening g_orig_UiaClientsAreListening = NULL;

static PFN_LoadLibraryA g_orig_LoadLibraryA = NULL;
static PFN_LoadLibraryW g_orig_LoadLibraryW = NULL;
static PFN_LoadLibraryExA g_orig_LoadLibraryExA = NULL;
static PFN_LoadLibraryExW g_orig_LoadLibraryExW = NULL;
static PFN_GetProcAddress g_orig_GetProcAddress = NULL;

static PFN_LoadLibraryA g_kb_LoadLibraryA = NULL;
static PFN_LoadLibraryW g_kb_LoadLibraryW = NULL;
static PFN_LoadLibraryExA g_kb_LoadLibraryExA = NULL;
static PFN_LoadLibraryExW g_kb_LoadLibraryExW = NULL;
static PFN_GetProcAddress g_kb_GetProcAddress = NULL;

static void patch_all_loaded_modules(void);

static wchar_t norm_path_char_w(wchar_t c) {
    if (c == L'/') return L'\\';
    if (c >= L'A' && c <= L'Z') return (wchar_t)(c + (L'a' - L'A'));
    return c;
}

static BOOL starts_with_ci_path_w(const wchar_t *path, const wchar_t *prefix) {
    if (!path || !prefix) return FALSE;
    while (*prefix) {
        if (!*path) return FALSE;
        if (norm_path_char_w(*path) != norm_path_char_w(*prefix)) return FALSE;
        path++;
        prefix++;
    }
    return TRUE;
}

static BOOL is_system_or_shim_module(HMODULE mod) {
    if (!mod || mod == g_self || mod == g_uia_mod) return TRUE;
    wchar_t path[MAX_PATH];
    DWORD len = GetModuleFileNameW(mod, path, MAX_PATH);
    if (len == 0 || len >= MAX_PATH) return TRUE;
    return starts_with_ci_path_w(path, L"C:\\windows\\") ||
           starts_with_ci_path_w(path, L"C:\\winlator-nvda\\runtime-");
}

static uint16_t pe_machine_from_memory(HMODULE mod) {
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

static uint16_t current_process_machine(void) {
    HMODULE exe = GetModuleHandleW(NULL);
    uint16_t m = pe_machine_from_memory(exe);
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

static BOOL is_uia_hook_disabled(void) {
    DWORD attrs = GetFileAttributesW(UIA_DISABLE_FLAG_PATH);
    return (attrs != INVALID_FILE_ATTRIBUTES && !(attrs & FILE_ATTRIBUTE_DIRECTORY));
}

static BOOL map_processing_to_interrupt(int notificationProcessing) {
    switch (notificationProcessing) {
        case UIA_NotificationProcessing_ImportantMostRecent:
        case UIA_NotificationProcessing_MostRecent:
            return TRUE;
        case UIA_NotificationProcessing_ImportantAll:
        case UIA_NotificationProcessing_All:
        case UIA_NotificationProcessing_CurrentThenMostRecent:
        default:
            return FALSE;
    }
}

static void ensure_uia_originals(void) {
    if (g_uia_mod && g_orig_UiaRaiseNotificationEvent) return;
    HMODULE uia = GetModuleHandleW(L"uiautomationcore.dll");
    if (!uia) return;
    g_uia_mod = uia;
    if (!g_orig_GetProcAddress) return;
    if (!g_orig_UiaRaiseNotificationEvent) {
        g_orig_UiaRaiseNotificationEvent = (PFN_UiaRaiseNotificationEvent)(void *)
            g_orig_GetProcAddress(uia, "UiaRaiseNotificationEvent");
    }
    if (!g_orig_UiaClientsAreListening) {
        g_orig_UiaClientsAreListening = (PFN_UiaClientsAreListening)(void *)
            g_orig_GetProcAddress(uia, "UiaClientsAreListening");
    }
}

HRESULT WINAPI UiaRaiseNotificationEvent(
    IRawElementProviderSimple *provider,
    int notificationKind,
    int notificationProcessing,
    BSTR displayString,
    BSTR activityId
) {
    (void)notificationKind;
    (void)activityId;

    if (g_tls_reentry != TLS_OUT_OF_INDEXES && TlsGetValue(g_tls_reentry) != NULL) {
        if (g_orig_UiaRaiseNotificationEvent) {
            return g_orig_UiaRaiseNotificationEvent(
                provider, notificationKind, notificationProcessing, displayString, activityId);
        }
        return E_NOTIMPL;
    }

    if (g_tls_reentry != TLS_OUT_OF_INDEXES) {
        TlsSetValue(g_tls_reentry, (LPVOID)(ULONG_PTR)1);
    }

    ensure_uia_originals();

    HRESULT hr = E_NOTIMPL;
    if (g_orig_UiaRaiseNotificationEvent) {
        hr = g_orig_UiaRaiseNotificationEvent(
            provider, notificationKind, notificationProcessing, displayString, activityId);
    }

    BOOL clients_listening = FALSE;
    if (g_orig_UiaClientsAreListening) {
        clients_listening = g_orig_UiaClientsAreListening();
    }

    BOOL native_handled = SUCCEEDED(hr) && clients_listening;

    if (!native_handled && !is_uia_hook_disabled()) {
        if (displayString && displayString[0] != L'\0') {
            BOOL interrupt = map_processing_to_interrupt(notificationProcessing);
            if (ws_speak_w((const wchar_t *)displayString, interrupt)) {
                if (hr == E_NOTIMPL) {
                    hr = S_OK;
                }
            }
        }
    }

    if (g_tls_reentry != TLS_OUT_OF_INDEXES) {
        TlsSetValue(g_tls_reentry, NULL);
    }
    return hr;
}

static HMODULE WINAPI hooked_LoadLibraryW(LPCWSTR path) {
    HMODULE mod = g_orig_LoadLibraryW(path);
    if (mod) {
        ensure_uia_originals();
        if (!is_system_or_shim_module(mod)) {
            patch_all_loaded_modules();
        }
    }
    return mod;
}

static HMODULE WINAPI hooked_LoadLibraryA(LPCSTR path) {
    HMODULE mod = g_orig_LoadLibraryA(path);
    if (mod) {
        ensure_uia_originals();
        if (!is_system_or_shim_module(mod)) {
            patch_all_loaded_modules();
        }
    }
    return mod;
}

static HMODULE WINAPI hooked_LoadLibraryExW(LPCWSTR path, HANDLE file, DWORD flags) {
    if (flags & DATAFILE_LOAD_FLAGS) {
        return g_orig_LoadLibraryExW(path, file, flags);
    }
    HMODULE mod = g_orig_LoadLibraryExW(path, file, flags);
    if (mod) {
        ensure_uia_originals();
        if (!is_system_or_shim_module(mod)) {
            patch_all_loaded_modules();
        }
    }
    return mod;
}

static HMODULE WINAPI hooked_LoadLibraryExA(LPCSTR path, HANDLE file, DWORD flags) {
    if (flags & DATAFILE_LOAD_FLAGS) {
        return g_orig_LoadLibraryExA(path, file, flags);
    }
    HMODULE mod = g_orig_LoadLibraryExA(path, file, flags);
    if (mod) {
        ensure_uia_originals();
        if (!is_system_or_shim_module(mod)) {
            patch_all_loaded_modules();
        }
    }
    return mod;
}

static FARPROC WINAPI hooked_GetProcAddress(HMODULE mod, LPCSTR proc_name);

static void *replacement_for_address(FARPROC addr) {
    if (!addr) return NULL;
    if (g_orig_UiaRaiseNotificationEvent &&
        addr == (FARPROC)(void *)g_orig_UiaRaiseNotificationEvent) {
        return (void *)UiaRaiseNotificationEvent;
    }
    if (addr == (FARPROC)(void *)g_orig_LoadLibraryA ||
        (g_kb_LoadLibraryA && addr == (FARPROC)(void *)g_kb_LoadLibraryA)) {
        return (void *)hooked_LoadLibraryA;
    }
    if (addr == (FARPROC)(void *)g_orig_LoadLibraryW ||
        (g_kb_LoadLibraryW && addr == (FARPROC)(void *)g_kb_LoadLibraryW)) {
        return (void *)hooked_LoadLibraryW;
    }
    if (addr == (FARPROC)(void *)g_orig_LoadLibraryExA ||
        (g_kb_LoadLibraryExA && addr == (FARPROC)(void *)g_kb_LoadLibraryExA)) {
        return (void *)hooked_LoadLibraryExA;
    }
    if (addr == (FARPROC)(void *)g_orig_LoadLibraryExW ||
        (g_kb_LoadLibraryExW && addr == (FARPROC)(void *)g_kb_LoadLibraryExW)) {
        return (void *)hooked_LoadLibraryExW;
    }
    if (addr == (FARPROC)(void *)g_orig_GetProcAddress ||
        (g_kb_GetProcAddress && addr == (FARPROC)(void *)g_kb_GetProcAddress)) {
        return (void *)hooked_GetProcAddress;
    }
    return NULL;
}

static FARPROC WINAPI hooked_GetProcAddress(HMODULE mod, LPCSTR proc_name) {
    FARPROC result = g_orig_GetProcAddress(mod, proc_name);
    if (!result) return NULL;

    ensure_uia_originals();

    void *by_addr = replacement_for_address(result);
    if (by_addr) {
        return (FARPROC)by_addr;
    }

    if (((ULONG_PTR)proc_name >> 16) == 0) {
        return result;
    }

    if (g_uia_mod && mod == g_uia_mod) {
        if (strcmp(proc_name, "UiaRaiseNotificationEvent") == 0) {
            return (FARPROC)(void *)UiaRaiseNotificationEvent;
        }
    } else if (mod == g_kernel32 || (g_kernelbase && mod == g_kernelbase)) {
        if (strcmp(proc_name, "LoadLibraryA") == 0) return (FARPROC)(void *)hooked_LoadLibraryA;
        if (strcmp(proc_name, "LoadLibraryW") == 0) return (FARPROC)(void *)hooked_LoadLibraryW;
        if (strcmp(proc_name, "LoadLibraryExA") == 0) return (FARPROC)(void *)hooked_LoadLibraryExA;
        if (strcmp(proc_name, "LoadLibraryExW") == 0) return (FARPROC)(void *)hooked_LoadLibraryExW;
        if (strcmp(proc_name, "GetProcAddress") == 0) return (FARPROC)(void *)hooked_GetProcAddress;
    }
    return result;
}

static void *replacement_for_import(const char *func_name) {
    if (!func_name) return NULL;
    if (strcmp(func_name, "UiaRaiseNotificationEvent") == 0) {
        return (void *)UiaRaiseNotificationEvent;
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
    uint16_t proc_machine = current_process_machine();
    if (proc_machine == 0 || pe_machine_from_memory(mod) != proc_machine) {
        return;
    }

    uint8_t *base = (uint8_t *)mod;
    IMAGE_DOS_HEADER *dos = (IMAGE_DOS_HEADER *)base;
    IMAGE_NT_HEADERS *nt = (IMAGE_NT_HEADERS *)(base + dos->e_lfanew);
    if (nt->OptionalHeader.Magic != IMAGE_NT_OPTIONAL_HDR_MAGIC) return;

    IMAGE_DATA_DIRECTORY dir = nt->OptionalHeader.DataDirectory[IMAGE_DIRECTORY_ENTRY_IMPORT];
    if (dir.VirtualAddress == 0 || dir.Size < sizeof(IMAGE_IMPORT_DESCRIPTOR)) return;

    IMAGE_IMPORT_DESCRIPTOR *desc = (IMAGE_IMPORT_DESCRIPTOR *)(base + dir.VirtualAddress);
    for (; desc->Name != 0; desc++) {
        if (desc->FirstThunk == 0) continue;
        IMAGE_THUNK_DATA *orig_thunk = (IMAGE_THUNK_DATA *)(base + (desc->OriginalFirstThunk ? desc->OriginalFirstThunk : desc->FirstThunk));
        IMAGE_THUNK_DATA *iat_thunk = (IMAGE_THUNK_DATA *)(base + desc->FirstThunk);

        for (; orig_thunk->u1.AddressOfData != 0 && iat_thunk->u1.Function != 0; orig_thunk++, iat_thunk++) {
            void *replacement = NULL;
            if (!IMAGE_SNAP_BY_ORDINAL(orig_thunk->u1.Ordinal)) {
                IMAGE_IMPORT_BY_NAME *imp = (IMAGE_IMPORT_BY_NAME *)(base + orig_thunk->u1.AddressOfData);
                replacement = replacement_for_import((const char *)imp->Name);
            }
            if (!replacement) {
                replacement = replacement_for_address((FARPROC)(ULONG_PTR)iat_thunk->u1.Function);
            }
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
    if (reason == DLL_PROCESS_ATTACH) {
        ws_init(instance);
        g_self = instance;
        g_tls_reentry = TlsAlloc();

        g_kernel32 = GetModuleHandleW(L"kernel32.dll");
        g_kernelbase = GetModuleHandleW(L"kernelbase.dll");
        if (!g_kernel32) return TRUE;

        g_orig_GetProcAddress = GetProcAddress;
        g_orig_LoadLibraryA = (PFN_LoadLibraryA)(void *)g_orig_GetProcAddress(g_kernel32, "LoadLibraryA");
        g_orig_LoadLibraryW = (PFN_LoadLibraryW)(void *)g_orig_GetProcAddress(g_kernel32, "LoadLibraryW");
        g_orig_LoadLibraryExA = (PFN_LoadLibraryExA)(void *)g_orig_GetProcAddress(g_kernel32, "LoadLibraryExA");
        g_orig_LoadLibraryExW = (PFN_LoadLibraryExW)(void *)g_orig_GetProcAddress(g_kernel32, "LoadLibraryExW");

        if (g_kernelbase) {
            g_kb_LoadLibraryA = (PFN_LoadLibraryA)(void *)g_orig_GetProcAddress(g_kernelbase, "LoadLibraryA");
            g_kb_LoadLibraryW = (PFN_LoadLibraryW)(void *)g_orig_GetProcAddress(g_kernelbase, "LoadLibraryW");
            g_kb_LoadLibraryExA = (PFN_LoadLibraryExA)(void *)g_orig_GetProcAddress(g_kernelbase, "LoadLibraryExA");
            g_kb_LoadLibraryExW = (PFN_LoadLibraryExW)(void *)g_orig_GetProcAddress(g_kernelbase, "LoadLibraryExW");
            g_kb_GetProcAddress = (PFN_GetProcAddress)(void *)g_orig_GetProcAddress(g_kernelbase, "GetProcAddress");
        }

        if (!g_orig_LoadLibraryA || !g_orig_LoadLibraryW ||
            !g_orig_LoadLibraryExA || !g_orig_LoadLibraryExW) {
            return TRUE;
        }

        ensure_uia_originals();
        patch_all_loaded_modules();
    } else if (reason == DLL_PROCESS_DETACH) {
        if (g_tls_reentry != TLS_OUT_OF_INDEXES) {
            TlsFree(g_tls_reentry);
            g_tls_reentry = TLS_OUT_OF_INDEXES;
        }
        ws_cleanup();
    }
    return TRUE;
}
