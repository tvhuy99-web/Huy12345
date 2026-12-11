#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <tlhelp32.h>
#include <stdint.h>
#include <string.h>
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

#define SAPI_OVERRIDE_FLAG_PATH L"C:\\winlator-nvda\\config\\winlator-sapi-override.flag"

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
static PFN_NtQuerySystemInformation g_orig_ZwQuerySystemInformation = NULL;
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

static BOOL equals_ci_path_w(const wchar_t *a, const wchar_t *b) {
    if (!a || !b) return FALSE;
    while (*a && *b) {
        if (norm_path_char_w(*a) != norm_path_char_w(*b)) return FALSE;
        a++;
        b++;
    }
    return *a == L'\0' && *b == L'\0';
}

static BOOL is_nvda_runtime_path_w(const wchar_t *path) {
    return starts_with_ci_path_w(path, L"C:\\winlator-nvda\\runtime-");
}

static BOOL is_windows_dir_path_w(const wchar_t *path) {
    return starts_with_ci_path_w(path, L"C:\\windows\\");
}

static BOOL has_path_separator_w(const wchar_t *path) {
    if (!path) return FALSE;
    for (const wchar_t *p = path; *p; p++) {
        if (*p == L'\\' || *p == L'/' || *p == L':') return TRUE;
    }
    return FALSE;
}

static uint16_t pe_machine_from_file(const wchar_t *path) {
    if (!path || !path[0]) return 0;

    HANDLE file = CreateFileW(
        path,
        GENERIC_READ,
        FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
        NULL,
        OPEN_EXISTING,
        FILE_ATTRIBUTE_NORMAL,
        NULL
    );
    if (file == INVALID_HANDLE_VALUE) return 0;

    IMAGE_DOS_HEADER dos;
    DWORD bytes_read = 0;
    if (!ReadFile(file, &dos, sizeof(dos), &bytes_read, NULL) || bytes_read != sizeof(dos)) {
        CloseHandle(file);
        return 0;
    }
    if (dos.e_magic != IMAGE_DOS_SIGNATURE ||
        dos.e_lfanew < (LONG)sizeof(IMAGE_DOS_HEADER) ||
        dos.e_lfanew > 0x100000) {
        CloseHandle(file);
        return 0;
    }

    LARGE_INTEGER offset;
    offset.QuadPart = (LONGLONG)dos.e_lfanew;
    if (!SetFilePointerEx(file, offset, NULL, FILE_BEGIN)) {
        CloseHandle(file);
        return 0;
    }

    DWORD pe_sig = 0;
    if (!ReadFile(file, &pe_sig, sizeof(pe_sig), &bytes_read, NULL) ||
        bytes_read != sizeof(pe_sig) ||
        pe_sig != IMAGE_NT_SIGNATURE) {
        CloseHandle(file);
        return 0;
    }

    IMAGE_FILE_HEADER file_hdr;
    if (!ReadFile(file, &file_hdr, sizeof(file_hdr), &bytes_read, NULL) ||
        bytes_read != sizeof(file_hdr)) {
        CloseHandle(file);
        return 0;
    }

    CloseHandle(file);

    switch (file_hdr.Machine) {
        case IMAGE_FILE_MACHINE_I386:
        case IMAGE_FILE_MACHINE_AMD64:
        case IMAGE_FILE_MACHINE_ARM64:
            return file_hdr.Machine;
        default:
            return 0;
    }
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

typedef enum {
    SAPI_FLAG_DEFAULT = 0,
    SAPI_FLAG_FORCE_ON = 1,
    SAPI_FLAG_FORCE_OFF = 2
} SapiFlagState;

static SapiFlagState read_sapi_override_flag(void) {
    DWORD attrs = GetFileAttributesW(SAPI_OVERRIDE_FLAG_PATH);
    if (attrs == INVALID_FILE_ATTRIBUTES || (attrs & FILE_ATTRIBUTE_DIRECTORY)) {
        return SAPI_FLAG_DEFAULT;
    }

    HANDLE file = CreateFileW(
        SAPI_OVERRIDE_FLAG_PATH,
        GENERIC_READ,
        FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
        NULL,
        OPEN_EXISTING,
        FILE_ATTRIBUTE_NORMAL,
        NULL
    );
    if (file == INVALID_HANDLE_VALUE) {
        return SAPI_FLAG_DEFAULT;
    }

    char buf[64];
    DWORD bytes_read = 0;
    BOOL ok = ReadFile(file, buf, sizeof(buf) - 1, &bytes_read, NULL);
    CloseHandle(file);
    if (!ok) {
        return SAPI_FLAG_DEFAULT;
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
    if (val[0] == '\0') {
        return SAPI_FLAG_FORCE_ON;
    }
    if (_stricmp(val, "0") == 0 || _stricmp(val, "off") == 0 ||
        _stricmp(val, "false") == 0 || _stricmp(val, "no") == 0 ||
        _stricmp(val, "disable") == 0 || _stricmp(val, "disabled") == 0) {
        return SAPI_FLAG_FORCE_OFF;
    }
    if (_stricmp(val, "1") == 0 || _stricmp(val, "on") == 0 ||
        _stricmp(val, "true") == 0 || _stricmp(val, "yes") == 0 ||
        _stricmp(val, "enable") == 0 || _stricmp(val, "enabled") == 0) {
        return SAPI_FLAG_FORCE_ON;
    }
    return SAPI_FLAG_DEFAULT;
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
        L"winlator-launcher.exe",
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

    if (is_windows_dir_path_w(path)) return TRUE;
    if (starts_with_ci_path_w(path, L"C:\\winlator-nvda\\")) return TRUE;
    return FALSE;
}

static const wchar_t *lookup_mapped_shim_w(const wchar_t *base, uint16_t proc_machine, BOOL allow_sapi) {
    if (!base || !base[0]) return NULL;

    if (proc_machine == IMAGE_FILE_MACHINE_I386) {
        if (_wcsicmp(base, L"nvdaControllerClient.dll") == 0) {
            return L"C:\\winlator-nvda\\shim\\x86\\nvdaControllerClient.dll";
        }
        if (_wcsicmp(base, L"nvdaControllerClient32.dll") == 0) {
            return L"C:\\winlator-nvda\\shim\\x86\\nvdaControllerClient32.dll";
        }
        if (_wcsicmp(base, L"ZDSRAPI.dll") == 0) {
            return L"C:\\winlator-nvda\\shim\\x86\\ZDSRAPI.dll";
        }
        if (_wcsicmp(base, L"BoyCtrl.dll") == 0) {
            return L"C:\\winlator-nvda\\shim\\x86\\BoyCtrl.dll";
        }
        if (_wcsicmp(base, L"BoyCtrl32.dll") == 0) {
            return L"C:\\winlator-nvda\\shim\\x86\\BoyCtrl32.dll";
        }
        if (_wcsicmp(base, L"Tolk.dll") == 0) {
            return L"C:\\winlator-nvda\\shim\\x86\\Tolk.dll";
        }
        if (_wcsicmp(base, L"Tolk32.dll") == 0) {
            return L"C:\\winlator-nvda\\shim\\x86\\Tolk32.dll";
        }
        if (_wcsicmp(base, L"SAAPI32.dll") == 0 || _wcsicmp(base, L"SAAPI.dll") == 0) {
            return L"C:\\winlator-nvda\\shim\\x86\\SAAPI32.dll";
        }
        if (_wcsicmp(base, L"dolapi.dll") == 0 || _wcsicmp(base, L"dolapi32.dll") == 0) {
            return L"C:\\winlator-nvda\\shim\\x86\\dolapi.dll";
        }
        if (_wcsicmp(base, L"UniversalSpeech.dll") == 0 || _wcsicmp(base, L"UniversalSpeech32.dll") == 0) {
            return L"C:\\winlator-nvda\\shim\\x86\\UniversalSpeech.dll";
        }
        if (_wcsicmp(base, L"SRAL.dll") == 0 || _wcsicmp(base, L"SRAL32.dll") == 0) {
            return L"C:\\winlator-nvda\\shim\\x86\\SRAL.dll";
        }
        if (_wcsicmp(base, L"pctkusr.dll") == 0 || _wcsicmp(base, L"pctkusr32.dll") == 0) {
            return L"C:\\winlator-nvda\\shim\\x86\\pctkusr.dll";
        }
        if (_wcsicmp(base, L"jfwapi.dll") == 0 || _wcsicmp(base, L"jfwapi32.dll") == 0) {
            return L"C:\\winlator-nvda\\shim\\x86\\jfwapi.dll";
        }
        if (allow_sapi && _wcsicmp(base, L"sapi.dll") == 0) {
            return L"C:\\winlator-nvda\\shim\\x86\\sapi.dll";
        }
        return NULL;
    }

    if (proc_machine == IMAGE_FILE_MACHINE_AMD64) {
        if (_wcsicmp(base, L"nvdaControllerClient.dll") == 0) {
            return L"C:\\winlator-nvda\\shim\\x64\\nvdaControllerClient.dll";
        }
        if (_wcsicmp(base, L"nvdaControllerClient64.dll") == 0) {
            return L"C:\\winlator-nvda\\shim\\x64\\nvdaControllerClient64.dll";
        }
        if (_wcsicmp(base, L"ZDSRAPI.dll") == 0) {
            return L"C:\\winlator-nvda\\shim\\x64\\ZDSRAPI.dll";
        }
        if (_wcsicmp(base, L"ZDSRAPI_x64.dll") == 0) {
            return L"C:\\winlator-nvda\\shim\\x64\\ZDSRAPI_x64.dll";
        }
        if (_wcsicmp(base, L"BoyCtrl.dll") == 0) {
            return L"C:\\winlator-nvda\\shim\\x64\\BoyCtrl.dll";
        }
        if (_wcsicmp(base, L"BoyCtrl64.dll") == 0 || _wcsicmp(base, L"BoyCtrl_x64.dll") == 0) {
            return L"C:\\winlator-nvda\\shim\\x64\\BoyCtrl64.dll";
        }
        if (_wcsicmp(base, L"Tolk.dll") == 0) {
            return L"C:\\winlator-nvda\\shim\\x64\\Tolk.dll";
        }
        if (_wcsicmp(base, L"Tolk64.dll") == 0 || _wcsicmp(base, L"Tolk_x64.dll") == 0) {
            return L"C:\\winlator-nvda\\shim\\x64\\Tolk64.dll";
        }
        if (_wcsicmp(base, L"SAAPI64.dll") == 0 || _wcsicmp(base, L"SAAPI.dll") == 0) {
            return L"C:\\winlator-nvda\\shim\\x64\\SAAPI64.dll";
        }
        if (_wcsicmp(base, L"dolapi.dll") == 0 || _wcsicmp(base, L"dolapi64.dll") == 0) {
            return L"C:\\winlator-nvda\\shim\\x64\\dolapi.dll";
        }
        if (_wcsicmp(base, L"UniversalSpeech.dll") == 0 || _wcsicmp(base, L"UniversalSpeech64.dll") == 0) {
            return L"C:\\winlator-nvda\\shim\\x64\\UniversalSpeech.dll";
        }
        if (_wcsicmp(base, L"SRAL.dll") == 0 || _wcsicmp(base, L"SRAL64.dll") == 0) {
            return L"C:\\winlator-nvda\\shim\\x64\\SRAL.dll";
        }
        if (_wcsicmp(base, L"pctkusr64.dll") == 0 || _wcsicmp(base, L"pctkusr.dll") == 0) {
            return L"C:\\winlator-nvda\\shim\\x64\\pctkusr64.dll";
        }
        if (_wcsicmp(base, L"jfwapi.dll") == 0 || _wcsicmp(base, L"jfwapi64.dll") == 0) {
            return L"C:\\winlator-nvda\\shim\\x64\\jfwapi.dll";
        }
        if (allow_sapi && _wcsicmp(base, L"sapi.dll") == 0) {
            return L"C:\\winlator-nvda\\shim\\x64\\sapi.dll";
        }
        return NULL;
    }

    return NULL;
}

static BOOL resolve_shim_path_internal_w(const wchar_t *input, wchar_t out_path[MAX_PATH], BOOL sapi_fallback) {
    if (!input || !input[0]) return FALSE;
    if (is_nvda_runtime_path_w(input)) return FALSE;

    uint16_t proc_machine = current_process_machine();
    if (proc_machine != IMAGE_FILE_MACHINE_I386 && proc_machine != IMAGE_FILE_MACHINE_AMD64) {
        return FALSE;
    }

    const wchar_t *base = basename_w(input);
    BOOL is_sapi = (_wcsicmp(base, L"sapi.dll") == 0);
    BOOL allow_sapi = FALSE;
    if (is_sapi) {
        SapiFlagState flag = read_sapi_override_flag();
        if (flag == SAPI_FLAG_FORCE_OFF) return FALSE;
        allow_sapi = (flag == SAPI_FLAG_FORCE_ON) || sapi_fallback;
        if (!allow_sapi) return FALSE;
    }

    const wchar_t *mapped = lookup_mapped_shim_w(base, proc_machine, allow_sapi);
    if (!mapped) return FALSE;
    if (equals_ci_path_w(input, mapped)) return FALSE;

    const wchar_t *target_path = NULL;
    wchar_t found_path[MAX_PATH];
    DWORD input_attrs = GetFileAttributesW(input);
    if (input_attrs != INVALID_FILE_ATTRIBUTES && !(input_attrs & FILE_ATTRIBUTE_DIRECTORY)) {
        target_path = input;
    } else if (!has_path_separator_w(input)) {
        DWORD n = SearchPathW(NULL, input, L".dll", MAX_PATH, found_path, NULL);
        if (n > 0 && n < MAX_PATH) {
            target_path = found_path;
        }
    }

    if (target_path) {
        if (is_nvda_runtime_path_w(target_path)) return FALSE;
        uint16_t target_machine = pe_machine_from_file(target_path);
        if (target_machine == 0 || target_machine != proc_machine) {
            return FALSE;
        }
    }

    uint16_t shim_machine = pe_machine_from_file(mapped);
    if (shim_machine == 0 || shim_machine != proc_machine) {
        return FALSE;
    }

    wcsncpy(out_path, mapped, MAX_PATH - 1);
    out_path[MAX_PATH - 1] = L'\0';
    return TRUE;
}

static BOOL resolve_shim_path_w(const wchar_t *input, wchar_t out_path[MAX_PATH]) {
    return resolve_shim_path_internal_w(input, out_path, FALSE);
}

static BOOL resolve_shim_path_a(const char *input, wchar_t out_path[MAX_PATH]) {
    if (!input || !input[0]) return FALSE;
    wchar_t wide[MAX_PATH];
    int n = MultiByteToWideChar(CP_ACP, 0, input, -1, wide, MAX_PATH);
    if (n <= 0) return FALSE;
    return resolve_shim_path_internal_w(wide, out_path, FALSE);
}

static BOOL resolve_sapi_fallback_w(const wchar_t *input, wchar_t out_path[MAX_PATH]) {
    if (!input || !input[0]) return FALSE;
    if (_wcsicmp(basename_w(input), L"sapi.dll") != 0) return FALSE;
    return resolve_shim_path_internal_w(input, out_path, TRUE);
}

static BOOL resolve_sapi_fallback_a(const char *input, wchar_t out_path[MAX_PATH]) {
    if (!input || !input[0]) return FALSE;
    wchar_t wide[MAX_PATH];
    int n = MultiByteToWideChar(CP_ACP, 0, input, -1, wide, MAX_PATH);
    if (n <= 0) return FALSE;
    return resolve_sapi_fallback_w(wide, out_path);
}

static LONG WINAPI hooked_NtQuerySystemInformation(ULONG info_class, PVOID info, ULONG info_len, PULONG ret_len) {
    LONG status = g_orig_NtQuerySystemInformation
        ? g_orig_NtQuerySystemInformation(info_class, info, info_len, ret_len)
        : (LONG)0xC0000001L;
    if (status == 0 && info_class == 2  &&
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
    if (!mod && resolve_sapi_fallback_w(path, shim)) {
        return g_orig_LoadLibraryW(shim);
    }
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
    if (!mod && resolve_sapi_fallback_a(path, shim)) {
        return g_orig_LoadLibraryW(shim);
    }
    if (mod && !is_system_or_shim_module(mod)) {
        patch_all_loaded_modules();
    }
    return mod;
}

static HMODULE WINAPI hooked_LoadLibraryExW(LPCWSTR path, HANDLE file, DWORD flags) {
    if (flags & DATAFILE_LOAD_FLAGS) {
        return g_orig_LoadLibraryExW(path, file, flags);
    }
    wchar_t shim[MAX_PATH];
    if (resolve_shim_path_w(path, shim)) {
        return g_orig_LoadLibraryExW(shim, file, flags);
    }
    HMODULE mod = g_orig_LoadLibraryExW(path, file, flags);
    if (!mod && resolve_sapi_fallback_w(path, shim)) {
        return g_orig_LoadLibraryExW(shim, file, flags);
    }
    if (mod && !is_system_or_shim_module(mod)) {
        patch_all_loaded_modules();
    }
    return mod;
}

static HMODULE WINAPI hooked_LoadLibraryExA(LPCSTR path, HANDLE file, DWORD flags) {
    if (flags & DATAFILE_LOAD_FLAGS) {
        return g_orig_LoadLibraryExA(path, file, flags);
    }
    wchar_t shim[MAX_PATH];
    if (resolve_shim_path_a(path, shim)) {
        return g_orig_LoadLibraryExW(shim, file, flags);
    }
    HMODULE mod = g_orig_LoadLibraryExA(path, file, flags);
    if (!mod && resolve_sapi_fallback_a(path, shim)) {
        return g_orig_LoadLibraryExW(shim, file, flags);
    }
    if (mod && !is_system_or_shim_module(mod)) {
        patch_all_loaded_modules();
    }
    return mod;
}

static FARPROC WINAPI hooked_GetProcAddress(HMODULE mod, LPCSTR proc_name);

static void *replacement_for_address(FARPROC addr) {
    if (!addr) return NULL;
    if (addr == (FARPROC)(void *)g_orig_NtQuerySystemInformation ||
        (g_orig_ZwQuerySystemInformation && addr == (FARPROC)(void *)g_orig_ZwQuerySystemInformation)) {
        return (void *)hooked_NtQuerySystemInformation;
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

    void *by_addr = replacement_for_address(result);
    if (by_addr) {
        return (FARPROC)by_addr;
    }

    if (((ULONG_PTR)proc_name >> 16) == 0) {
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
        if (strcmp(proc_name, "GetProcAddress") == 0) return (FARPROC)(void *)hooked_GetProcAddress;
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
    g_orig_ZwQuerySystemInformation = (PFN_NtQuerySystemInformation)(void *)g_orig_GetProcAddress(g_ntdll, "ZwQuerySystemInformation");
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

    if (!g_orig_NtQuerySystemInformation || !g_orig_LoadLibraryA || !g_orig_LoadLibraryW ||
        !g_orig_LoadLibraryExA || !g_orig_LoadLibraryExW) {
        return TRUE;
    }

    patch_all_loaded_modules();
    HMODULE exe = GetModuleHandleW(NULL);
    if (exe) {
        patch_module_iat(exe);
    }
    return TRUE;
}
