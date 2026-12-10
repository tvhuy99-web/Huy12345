#define COBJMACROS
#define WS_SOURCE "jaws"
#include "winlator_speech_common.h"
#include <objbase.h>
#include <oleauto.h>
#include <initguid.h>

DEFINE_GUID(CLSID_JawsApi, 0xCCE5B1E5, 0xB2ED, 0x45D5, 0xB0, 0x9F, 0x8E, 0xC5, 0x4B, 0x75, 0xAB, 0xF4);
DEFINE_GUID(IID_IJawsApi,  0x123DEDB4, 0x2CF6, 0x429C, 0xA2, 0xAB, 0xCC, 0x80, 0x9E, 0x55, 0x16, 0xCE);

enum {
    DISPID_JAWS_RUNSCRIPT   = 1,
    DISPID_JAWS_SAYSTRING   = 2,
    DISPID_JAWS_STOPSPEECH  = 3,
    DISPID_JAWS_ENABLE      = 4,
    DISPID_JAWS_DISABLE     = 5,
    DISPID_JAWS_RUNFUNCTION = 6
};

typedef struct IJawsApi IJawsApi;

typedef struct IJawsApiVtbl {
    HRESULT (STDMETHODCALLTYPE *QueryInterface)(IJawsApi *This, REFIID riid, void **ppv);
    ULONG   (STDMETHODCALLTYPE *AddRef)(IJawsApi *This);
    ULONG   (STDMETHODCALLTYPE *Release)(IJawsApi *This);
    HRESULT (STDMETHODCALLTYPE *GetTypeInfoCount)(IJawsApi *This, UINT *pctinfo);
    HRESULT (STDMETHODCALLTYPE *GetTypeInfo)(IJawsApi *This, UINT iTInfo, LCID lcid, ITypeInfo **ppTInfo);
    HRESULT (STDMETHODCALLTYPE *GetIDsOfNames)(IJawsApi *This, REFIID riid, LPOLESTR *rgszNames, UINT cNames, LCID lcid, DISPID *rgDispId);
    HRESULT (STDMETHODCALLTYPE *Invoke)(IJawsApi *This, DISPID dispIdMember, REFIID riid, LCID lcid, WORD wFlags, DISPPARAMS *pDispParams, VARIANT *pVarResult, EXCEPINFO *pExcepInfo, UINT *puArgErr);
    HRESULT (STDMETHODCALLTYPE *RunScript)(IJawsApi *This, BSTR ScriptName, VARIANT_BOOL *vbSuccess);
    HRESULT (STDMETHODCALLTYPE *SayString)(IJawsApi *This, BSTR StringToSpeak, VARIANT_BOOL bFlush, VARIANT_BOOL *vbSuccess);
    HRESULT (STDMETHODCALLTYPE *StopSpeech)(IJawsApi *This);
    HRESULT (STDMETHODCALLTYPE *Enable)(IJawsApi *This, VARIANT_BOOL vbNoDDIHooks, VARIANT_BOOL *vbSuccess);
    HRESULT (STDMETHODCALLTYPE *Disable)(IJawsApi *This, VARIANT_BOOL *vbSuccess);
    HRESULT (STDMETHODCALLTYPE *RunFunction)(IJawsApi *This, BSTR FunctionName, VARIANT_BOOL *vbSuccess);
} IJawsApiVtbl;

struct IJawsApi {
    const IJawsApiVtbl *lpVtbl;
};

typedef struct JawsApiObj {
    IJawsApi iface;
    volatile LONG ref_count;
} JawsApiObj;

static HINSTANCE g_hInstance = NULL;
static volatile LONG g_dll_ref_count = 0;

static void dll_add_ref(void) { InterlockedIncrement(&g_dll_ref_count); }
static void dll_release(void) { InterlockedDecrement(&g_dll_ref_count); }

static BOOL jaws_speak_impl(const wchar_t *text, BOOL flush) {
    if (!ws_is_available()) return FALSE;
    if (!text) return TRUE;
    while (*text == L' ') text++;
    if (!text[0]) {
        if (flush) ws_cancel();
        return TRUE;
    }
    return ws_speak_w(text, flush);
}

static HRESULT STDMETHODCALLTYPE jaws_QueryInterface(IJawsApi *This, REFIID riid, void **ppv) {
    if (!ppv) return E_POINTER;
    if (IsEqualIID(riid, &IID_IUnknown) || IsEqualIID(riid, &IID_IDispatch) || IsEqualIID(riid, &IID_IJawsApi)) {
        *ppv = This;
        This->lpVtbl->AddRef(This);
        return S_OK;
    }
    *ppv = NULL;
    return E_NOINTERFACE;
}

static ULONG STDMETHODCALLTYPE jaws_AddRef(IJawsApi *This) {
    JawsApiObj *obj = (JawsApiObj *)This;
    return (ULONG)InterlockedIncrement(&obj->ref_count);
}

static ULONG STDMETHODCALLTYPE jaws_Release(IJawsApi *This) {
    JawsApiObj *obj = (JawsApiObj *)This;
    ULONG ref = (ULONG)InterlockedDecrement(&obj->ref_count);
    if (ref == 0) {
        free(obj);
        dll_release();
    }
    return ref;
}

static HRESULT STDMETHODCALLTYPE jaws_GetTypeInfoCount(IJawsApi *This, UINT *pctinfo) {
    (void)This;
    if (!pctinfo) return E_POINTER;
    *pctinfo = 0;
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE jaws_GetTypeInfo(IJawsApi *This, UINT iTInfo, LCID lcid, ITypeInfo **ppTInfo) {
    (void)This; (void)iTInfo; (void)lcid;
    if (ppTInfo) *ppTInfo = NULL;
    return E_NOTIMPL;
}

static HRESULT STDMETHODCALLTYPE jaws_GetIDsOfNames(IJawsApi *This, REFIID riid, LPOLESTR *rgszNames,
                                                    UINT cNames, LCID lcid, DISPID *rgDispId) {
    (void)This; (void)riid; (void)lcid;
    if (!rgszNames || !rgDispId) return E_POINTER;
    HRESULT hr = S_OK;
    for (UINT i = 0; i < cNames; i++) {
        const wchar_t *name = rgszNames[i];
        if (!name) {
            rgDispId[i] = DISPID_UNKNOWN;
            hr = DISP_E_UNKNOWNNAME;
        } else if (_wcsicmp(name, L"RunScript") == 0) {
            rgDispId[i] = DISPID_JAWS_RUNSCRIPT;
        } else if (_wcsicmp(name, L"SayString") == 0) {
            rgDispId[i] = DISPID_JAWS_SAYSTRING;
        } else if (_wcsicmp(name, L"StopSpeech") == 0) {
            rgDispId[i] = DISPID_JAWS_STOPSPEECH;
        } else if (_wcsicmp(name, L"Enable") == 0) {
            rgDispId[i] = DISPID_JAWS_ENABLE;
        } else if (_wcsicmp(name, L"Disable") == 0) {
            rgDispId[i] = DISPID_JAWS_DISABLE;
        } else if (_wcsicmp(name, L"RunFunction") == 0) {
            rgDispId[i] = DISPID_JAWS_RUNFUNCTION;
        } else {
            rgDispId[i] = DISPID_UNKNOWN;
            hr = DISP_E_UNKNOWNNAME;
        }
    }
    return hr;
}

static HRESULT STDMETHODCALLTYPE jaws_RunScript(IJawsApi *This, BSTR ScriptName, VARIANT_BOOL *vbSuccess) {
    (void)This; (void)ScriptName;
    if (vbSuccess) *vbSuccess = ws_is_available() ? VARIANT_TRUE : VARIANT_FALSE;
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE jaws_SayString(IJawsApi *This, BSTR StringToSpeak, VARIANT_BOOL bFlush, VARIANT_BOOL *vbSuccess) {
    (void)This;
    BOOL ok = jaws_speak_impl(StringToSpeak, bFlush != VARIANT_FALSE);
    if (vbSuccess) *vbSuccess = ok ? VARIANT_TRUE : VARIANT_FALSE;
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE jaws_StopSpeech(IJawsApi *This) {
    (void)This;
    ws_cancel();
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE jaws_Enable(IJawsApi *This, VARIANT_BOOL vbNoDDIHooks, VARIANT_BOOL *vbSuccess) {
    (void)This; (void)vbNoDDIHooks;
    if (vbSuccess) *vbSuccess = ws_is_available() ? VARIANT_TRUE : VARIANT_FALSE;
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE jaws_Disable(IJawsApi *This, VARIANT_BOOL *vbSuccess) {
    (void)This;
    if (vbSuccess) *vbSuccess = VARIANT_TRUE;
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE jaws_RunFunction(IJawsApi *This, BSTR FunctionName, VARIANT_BOOL *vbSuccess) {
    (void)This; (void)FunctionName;
    if (vbSuccess) *vbSuccess = ws_is_available() ? VARIANT_TRUE : VARIANT_FALSE;
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE jaws_Invoke(IJawsApi *This, DISPID dispIdMember, REFIID riid, LCID lcid,
                                             WORD wFlags, DISPPARAMS *pDispParams, VARIANT *pVarResult,
                                             EXCEPINFO *pExcepInfo, UINT *puArgErr) {
    (void)riid; (void)lcid; (void)pExcepInfo;
    UINT cArgs = pDispParams ? pDispParams->cArgs : 0;
    if (pVarResult) VariantInit(pVarResult);
    if (!(wFlags & DISPATCH_METHOD)) return DISP_E_MEMBERNOTFOUND;

    switch (dispIdMember) {
        case DISPID_JAWS_SAYSTRING: {
            if (cArgs < 1 || cArgs > 2) return DISP_E_BADPARAMCOUNT;
            VARIANT text_var;
            VariantInit(&text_var);
            HRESULT hr = VariantChangeType(&text_var, &pDispParams->rgvarg[cArgs - 1], 0, VT_BSTR);
            if (FAILED(hr)) {
                if (puArgErr) *puArgErr = cArgs - 1;
                return hr;
            }
            VARIANT_BOOL flush = VARIANT_FALSE;
            if (cArgs >= 2) {
                VARIANT bvar;
                VariantInit(&bvar);
                hr = VariantChangeType(&bvar, &pDispParams->rgvarg[cArgs - 2], 0, VT_BOOL);
                if (SUCCEEDED(hr)) flush = bvar.boolVal;
                VariantClear(&bvar);
            }
            VARIANT_BOOL ok = VARIANT_FALSE;
            hr = jaws_SayString(This, text_var.bstrVal, flush, &ok);
            VariantClear(&text_var);
            if (SUCCEEDED(hr) && pVarResult) {
                pVarResult->vt = VT_BOOL;
                pVarResult->boolVal = ok;
            }
            return hr;
        }
        case DISPID_JAWS_STOPSPEECH: {
            if (cArgs != 0) return DISP_E_BADPARAMCOUNT;
            return jaws_StopSpeech(This);
        }
        case DISPID_JAWS_RUNSCRIPT: {
            if (cArgs != 1) return DISP_E_BADPARAMCOUNT;
            VARIANT_BOOL ok = VARIANT_FALSE;
            HRESULT hr = jaws_RunScript(This, NULL, &ok);
            if (SUCCEEDED(hr) && pVarResult) {
                pVarResult->vt = VT_BOOL;
                pVarResult->boolVal = ok;
            }
            return hr;
        }
        case DISPID_JAWS_RUNFUNCTION: {
            if (cArgs != 1) return DISP_E_BADPARAMCOUNT;
            VARIANT_BOOL ok = VARIANT_FALSE;
            HRESULT hr = jaws_RunFunction(This, NULL, &ok);
            if (SUCCEEDED(hr) && pVarResult) {
                pVarResult->vt = VT_BOOL;
                pVarResult->boolVal = ok;
            }
            return hr;
        }
        case DISPID_JAWS_ENABLE: {
            VARIANT_BOOL ok = VARIANT_FALSE;
            HRESULT hr = jaws_Enable(This, VARIANT_FALSE, &ok);
            if (SUCCEEDED(hr) && pVarResult) {
                pVarResult->vt = VT_BOOL;
                pVarResult->boolVal = ok;
            }
            return hr;
        }
        case DISPID_JAWS_DISABLE: {
            VARIANT_BOOL ok = VARIANT_FALSE;
            HRESULT hr = jaws_Disable(This, &ok);
            if (SUCCEEDED(hr) && pVarResult) {
                pVarResult->vt = VT_BOOL;
                pVarResult->boolVal = ok;
            }
            return hr;
        }
        default:
            return DISP_E_MEMBERNOTFOUND;
    }
}

static const IJawsApiVtbl g_jaws_vtbl = {
    jaws_QueryInterface,
    jaws_AddRef,
    jaws_Release,
    jaws_GetTypeInfoCount,
    jaws_GetTypeInfo,
    jaws_GetIDsOfNames,
    jaws_Invoke,
    jaws_RunScript,
    jaws_SayString,
    jaws_StopSpeech,
    jaws_Enable,
    jaws_Disable,
    jaws_RunFunction
};

typedef struct JawsFactory {
    IClassFactory iface;
} JawsFactory;

static HRESULT STDMETHODCALLTYPE cf_QueryInterface(IClassFactory *This, REFIID riid, void **ppv) {
    if (!ppv) return E_POINTER;
    if (IsEqualIID(riid, &IID_IUnknown) || IsEqualIID(riid, &IID_IClassFactory)) {
        *ppv = This;
        return S_OK;
    }
    *ppv = NULL;
    return E_NOINTERFACE;
}

static ULONG STDMETHODCALLTYPE cf_AddRef(IClassFactory *This) { (void)This; return 2; }
static ULONG STDMETHODCALLTYPE cf_Release(IClassFactory *This) { (void)This; return 1; }

static HRESULT STDMETHODCALLTYPE cf_CreateInstance(IClassFactory *This, IUnknown *pUnkOuter, REFIID riid, void **ppv) {
    (void)This;
    if (!ppv) return E_POINTER;
    *ppv = NULL;
    if (pUnkOuter) return CLASS_E_NOAGGREGATION;
    JawsApiObj *obj = (JawsApiObj *)calloc(1, sizeof(JawsApiObj));
    if (!obj) return E_OUTOFMEMORY;
    obj->iface.lpVtbl = &g_jaws_vtbl;
    obj->ref_count = 1;
    dll_add_ref();
    HRESULT hr = jaws_QueryInterface(&obj->iface, riid, ppv);
    jaws_Release(&obj->iface);
    return hr;
}

static HRESULT STDMETHODCALLTYPE cf_LockServer(IClassFactory *This, BOOL fLock) {
    (void)This;
    if (fLock) dll_add_ref(); else dll_release();
    return S_OK;
}

static IClassFactoryVtbl g_cf_vtbl = {
    cf_QueryInterface, cf_AddRef, cf_Release, cf_CreateInstance, cf_LockServer
};
static JawsFactory g_jaws_factory = { { &g_cf_vtbl } };

HRESULT WINAPI DllGetClassObject(REFCLSID rclsid, REFIID riid, LPVOID *ppv) {
    if (!ppv) return E_POINTER;
    *ppv = NULL;
    if (IsEqualCLSID(rclsid, &CLSID_JawsApi)) {
        return cf_QueryInterface(&g_jaws_factory.iface, riid, ppv);
    }
    return CLASS_E_CLASSNOTAVAILABLE;
}

HRESULT WINAPI DllCanUnloadNow(void) {
    return InterlockedCompareExchange(&g_dll_ref_count, 0, 0) == 0 ? S_OK : S_FALSE;
}

static HRESULT reg_set_str(HKEY root, const wchar_t *subkey, const wchar_t *name, const wchar_t *value) {
    HKEY key = NULL;
    LONG rc = RegCreateKeyExW(root, subkey, 0, NULL, 0, KEY_WRITE, NULL, &key, NULL);
    if (rc != ERROR_SUCCESS) return HRESULT_FROM_WIN32(rc);
    rc = RegSetValueExW(key, name, 0, REG_SZ, (const BYTE *)value, (DWORD)((wcslen(value) + 1) * sizeof(wchar_t)));
    RegCloseKey(key);
    return rc == ERROR_SUCCESS ? S_OK : HRESULT_FROM_WIN32(rc);
}

HRESULT WINAPI DllRegisterServer(void) {
    wchar_t dll_path[MAX_PATH];
    DWORD len = GetModuleFileNameW(g_hInstance, dll_path, MAX_PATH);
    if (len == 0 || len >= MAX_PATH) return E_FAIL;
    const wchar_t *clsid = L"{CCE5B1E5-B2ED-45D5-B09F-8EC54B75ABF4}";
    HRESULT hr = reg_set_str(HKEY_CLASSES_ROOT, L"CLSID\\{CCE5B1E5-B2ED-45D5-B09F-8EC54B75ABF4}\\InprocServer32", NULL, dll_path);
    if (FAILED(hr)) return hr;
    reg_set_str(HKEY_CLASSES_ROOT, L"CLSID\\{CCE5B1E5-B2ED-45D5-B09F-8EC54B75ABF4}\\InprocServer32", L"ThreadingModel", L"Both");
    reg_set_str(HKEY_CLASSES_ROOT, L"FreedomSci.JawsApi\\CLSID", NULL, clsid);
    return S_OK;
}

HRESULT WINAPI DllUnregisterServer(void) {
    RegDeleteKeyW(HKEY_CLASSES_ROOT, L"CLSID\\{CCE5B1E5-B2ED-45D5-B09F-8EC54B75ABF4}\\InprocServer32");
    RegDeleteKeyW(HKEY_CLASSES_ROOT, L"CLSID\\{CCE5B1E5-B2ED-45D5-B09F-8EC54B75ABF4}");
    RegDeleteKeyW(HKEY_CLASSES_ROOT, L"FreedomSci.JawsApi\\CLSID");
    RegDeleteKeyW(HKEY_CLASSES_ROOT, L"FreedomSci.JawsApi");
    return S_OK;
}

BOOL WINAPI JFWSayString(const char *text, BOOL bFlush) {
    if (!ws_is_available()) return FALSE;
    if (!text) return TRUE;
    if (!text[0]) {
        if (bFlush) ws_cancel();
        return TRUE;
    }
    return ws_speak_a(text, CP_ACP, bFlush);
}

BOOL WINAPI JFWStopSpeech(void) {
    return ws_cancel();
}

BOOL WINAPI JFWRunFunction(const char *funcName) {
    (void)funcName;
    return ws_is_available();
}

BOOL WINAPI JFWRunScript(const char *scriptName) {
    (void)scriptName;
    return ws_is_available();
}

BOOL WINAPI DllMain(HINSTANCE instance, DWORD reason, LPVOID reserved) {
    (void)reserved;
    if (reason == DLL_PROCESS_ATTACH) {
        g_hInstance = instance;
        ws_init(instance);
    } else if (reason == DLL_PROCESS_DETACH) {
        ws_cleanup();
        g_hInstance = NULL;
    }
    return TRUE;
}
