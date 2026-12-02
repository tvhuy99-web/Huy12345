/* SPDX-License-Identifier: MIT
 * Windows vs Wine Accessibility & Runtime API Probe (x86/x64, C11).
 * Outputs a structured JSON report to stdout with DLL load status,
 * core export availability, COM SAPI activation HRESULT, LastError,
 * and per-check execution time in milliseconds.
 */
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <objbase.h>
#include <stdio.h>
#include <stdint.h>

typedef struct {
    const char *dll_name;
    const wchar_t *dll_name_w;
    const char *const *exports;
    size_t export_count;
} DllProbeSpec;

static double qpc_elapsed_ms(LARGE_INTEGER start, LARGE_INTEGER end, LARGE_INTEGER freq) {
    if (freq.QuadPart <= 0) return 0.0;
    return ((double)(end.QuadPart - start.QuadPart) * 1000.0) / (double)freq.QuadPart;
}

static void print_json_str(const char *s) {
    putchar('"');
    for (; s && *s; s++) {
        unsigned char c = (unsigned char)*s;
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
                    printf("\\u%04x", c);
                } else {
                    putchar((int)c);
                }
                break;
        }
    }
    putchar('"');
}

static const char *const k_oleacc_exports[] = {
    "AccessibleObjectFromWindow",
    "AccessibleChildren",
    "LresultFromObject",
    "ObjectFromLresult",
    "WindowFromAccessibleObject"
};

static const char *const k_uia_exports[] = {
    "UiaRaiseNotificationEvent",
    "UiaReturnRawElementProvider",
    "UiaHostProviderFromHwnd",
    "UiaClientsAreListening"
};

static const char *const k_user32_exports[] = {
    "SetWinEventHook",
    "NotifyWinEvent",
    "GetMenuBarInfo",
    "GetGUIThreadInfo"
};

static const char *const k_comctl32_exports[] = {
    "InitCommonControlsEx",
    "InitCommonControls"
};

static const char *const k_ole32_exports[] = {
    "CoInitializeEx",
    "CoCreateInstance",
    "CoUninitialize"
};

static const char *const k_sapi_exports[] = {
    "DllGetClassObject",
    "DllCanUnloadNow"
};

static const char *const k_rpcrt4_exports[] = {
    "UuidCreate",
    "RpcStringBindingComposeW"
};

static const char *const k_kernel32_exports[] = {
    "IsWow64Process2"
};

static const char *const k_wtsapi32_exports[] = {
    "WTSQuerySessionInformationW",
    "WTSFreeMemory"
};

static const char *const k_gdi32_exports[] = {
    "GetDeviceCaps",
    "CreateCompatibleDC"
};

static const DllProbeSpec k_specs[] = {
    { "oleacc.dll", L"oleacc.dll", k_oleacc_exports, sizeof(k_oleacc_exports) / sizeof(k_oleacc_exports[0]) },
    { "uiautomationcore.dll", L"uiautomationcore.dll", k_uia_exports, sizeof(k_uia_exports) / sizeof(k_uia_exports[0]) },
    { "user32.dll", L"user32.dll", k_user32_exports, sizeof(k_user32_exports) / sizeof(k_user32_exports[0]) },
    { "comctl32.dll", L"comctl32.dll", k_comctl32_exports, sizeof(k_comctl32_exports) / sizeof(k_comctl32_exports[0]) },
    { "ole32.dll", L"ole32.dll", k_ole32_exports, sizeof(k_ole32_exports) / sizeof(k_ole32_exports[0]) },
    { "sapi.dll", L"sapi.dll", k_sapi_exports, sizeof(k_sapi_exports) / sizeof(k_sapi_exports[0]) },
    { "rpcrt4.dll", L"rpcrt4.dll", k_rpcrt4_exports, sizeof(k_rpcrt4_exports) / sizeof(k_rpcrt4_exports[0]) },
    { "kernel32.dll", L"kernel32.dll", k_kernel32_exports, sizeof(k_kernel32_exports) / sizeof(k_kernel32_exports[0]) },
    { "wtsapi32.dll", L"wtsapi32.dll", k_wtsapi32_exports, sizeof(k_wtsapi32_exports) / sizeof(k_wtsapi32_exports[0]) },
    { "gdi32.dll", L"gdi32.dll", k_gdi32_exports, sizeof(k_gdi32_exports) / sizeof(k_gdi32_exports[0]) }
};

/* CLSID_SpVoice: {96749377-3391-11D2-9EE3-00C04F797396} */
static const GUID k_clsid_spvoice = {
    0x96749377u, 0x3391u, 0x11d2u, { 0x9eu, 0xe3u, 0x00u, 0xc0u, 0x4fu, 0x79u, 0x73u, 0x96u }
};

/* IID_ISpVoice: {6C44DF74-72B9-4992-A1EC-EF996E0422D4} */
static const GUID k_iid_ispvoice = {
    0x6c44df74u, 0x72b9u, 0x4992u, { 0xa1u, 0xecu, 0xefu, 0x99u, 0x6eu, 0x04u, 0x22u, 0xd4u }
};

int main(void) {
    LARGE_INTEGER freq, total_start, total_end;
    QueryPerformanceFrequency(&freq);
    QueryPerformanceCounter(&total_start);

#if defined(_M_AMD64) || defined(__x86_64__)
    const char *arch = "x64";
#elif defined(_M_IX86) || defined(__i386__)
    const char *arch = "x86";
#else
    const char *arch = "unknown";
#endif

    printf("{\n");
    printf("  \"arch\": \"%s\",\n", arch);
    printf("  \"dlls\": [\n");

    size_t spec_count = sizeof(k_specs) / sizeof(k_specs[0]);
    for (size_t i = 0; i < spec_count; i++) {
        const DllProbeSpec *spec = &k_specs[i];
        LARGE_INTEGER t0, t1;
        SetLastError(0);
        QueryPerformanceCounter(&t0);
        HMODULE mod = LoadLibraryW(spec->dll_name_w);
        DWORD load_err = mod ? 0 : GetLastError();
        QueryPerformanceCounter(&t1);
        double load_ms = qpc_elapsed_ms(t0, t1, freq);
        HRESULT load_hr = mod ? S_OK : HRESULT_FROM_WIN32(load_err);

        printf("    {\n");
        printf("      \"name\": ");
        print_json_str(spec->dll_name);
        printf(",\n");
        printf("      \"present\": %s,\n", mod ? "true" : "false");
        printf("      \"hresult\": \"0x%08lX\",\n", (unsigned long)load_hr);
        printf("      \"lastError\": %lu,\n", (unsigned long)load_err);
        printf("      \"duration_ms\": %.3f,\n", load_ms);
        printf("      \"exports\": [\n");

        for (size_t j = 0; j < spec->export_count; j++) {
            const char *exp_name = spec->exports[j];
            LARGE_INTEGER e0, e1;
            FARPROC fn = NULL;
            DWORD exp_err = 0;

            QueryPerformanceCounter(&e0);
            if (mod) {
                SetLastError(0);
                fn = GetProcAddress(mod, exp_name);
                exp_err = fn ? 0 : GetLastError();
            } else {
                exp_err = load_err;
            }
            QueryPerformanceCounter(&e1);

            double exp_ms = qpc_elapsed_ms(e0, e1, freq);
            HRESULT exp_hr = fn ? S_OK : HRESULT_FROM_WIN32(exp_err);

            printf("        {\"name\": ");
            print_json_str(exp_name);
            printf(", \"present\": %s, \"hresult\": \"0x%08lX\", \"lastError\": %lu, \"duration_ms\": %.3f}%s\n",
                   fn ? "true" : "false",
                   (unsigned long)exp_hr,
                   (unsigned long)exp_err,
                   exp_ms,
                   (j + 1 < spec->export_count) ? "," : "");
        }

        printf("      ]\n");
        printf("    }%s\n", (i + 1 < spec_count) ? "," : "");
    }

    printf("  ],\n");

    /* COM probe: CoCreateInstance(CLSID_SpVoice) */
    LARGE_INTEGER c0, c1;
    SetLastError(0);
    QueryPerformanceCounter(&c0);
    HRESULT co_init_hr = CoInitializeEx(NULL, COINIT_APARTMENTTHREADED);
    HRESULT spvoice_hr = E_FAIL;
    DWORD spvoice_err = 0;
    BOOL spvoice_present = FALSE;

    if (SUCCEEDED(co_init_hr) || co_init_hr == RPC_E_CHANGED_MODE) {
        IUnknown *voice = NULL;
        SetLastError(0);
        spvoice_hr = CoCreateInstance(&k_clsid_spvoice, NULL, CLSCTX_ALL, &k_iid_ispvoice, (void **)&voice);
        spvoice_err = SUCCEEDED(spvoice_hr) ? 0 : GetLastError();
        if (SUCCEEDED(spvoice_hr) && voice) {
            spvoice_present = TRUE;
            voice->lpVtbl->Release(voice);
        }
        if (SUCCEEDED(co_init_hr)) {
            CoUninitialize();
        }
    } else {
        spvoice_hr = co_init_hr;
        spvoice_err = GetLastError();
    }
    QueryPerformanceCounter(&c1);
    double spvoice_ms = qpc_elapsed_ms(c0, c1, freq);

    printf("  \"com_probes\": [\n");
    printf("    {\n");
    printf("      \"name\": \"CLSID_SpVoice\",\n");
    printf("      \"present\": %s,\n", spvoice_present ? "true" : "false");
    printf("      \"hresult\": \"0x%08lX\",\n", (unsigned long)spvoice_hr);
    printf("      \"lastError\": %lu,\n", (unsigned long)spvoice_err);
    printf("      \"duration_ms\": %.3f\n", spvoice_ms);
    printf("    }\n");
    printf("  ],\n");

    QueryPerformanceCounter(&total_end);
    printf("  \"total_ms\": %.3f\n", qpc_elapsed_ms(total_start, total_end, freq));
    printf("}\n");

    return 0;
}
