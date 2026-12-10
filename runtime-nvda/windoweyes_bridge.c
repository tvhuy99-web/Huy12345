#define COBJMACROS
#define WS_SOURCE "window_eyes"
#include "winlator_speech_common.h"
#include <objbase.h>
#include <oleauto.h>
#include <initguid.h>

DEFINE_GUID(CLSID_WindowEyesSpeak, 0x776D9D50, 0x65F6, 0x4F1F, 0xB6, 0xA3, 0x5F, 0x4C, 0x8E, 0x7A, 0x1D, 0x01);

enum {
    DISPID_WE_SPEAKSTRING = 1,
    DISPID_WE_SILENCE     = 2
};

typedef struct WeSpeakObj {
    IDispatch iface;
    volatile LONG ref_count;
} WeSpeakObj;

static HINSTANCE g_hInstance = NULL;
static volatile LONG g_dll_ref_count = 0;

static void dll_add_ref(void) { InterlockedIncrement(&g_dll_ref_count); }
static void dll_release(void) { InterlockedDecrement(&g_dll_ref_count); }

static HRESULT STDMETHODCALLTYPE we_QueryInterface(IDispatch *This, REFIID riid, void **ppv) {
    if (!ppv) return E_POINTER;
    if (IsEqualIID(riid, &IID_IUnknown) || IsEqualIID(riid, &IID_IDispatch)) {
        *ppv = This;
        This->lpVtbl->AddRef(This);
        return S_OK;
    }
    *ppv = NULL;
    return E_NOINTERFACE;
}

static ULONG STDMETHODCALLTYPE we_AddRef(IDispatch *This) {
    WeSpeakObj *obj = (WeSpeakObj *)This;
    return (ULONG)InterlockedIncrement(&obj->ref_count);
}

static ULONG STDMETHODCALLTYPE we_Release(IDispatch *This) {
    WeSpeakObj *obj = (WeSpeakObj *)This;
    ULONG ref = (ULONG)InterlockedDecrement(&obj->ref_count);
    if (ref == 0) {
        free(obj);
        dll_release();
    }
    return ref;
}

static HRESULT STDMETHODCALLTYPE we_GetTypeInfoCount(IDispatch *This, UINT *pctinfo) {
    (void)This;
    if (!pctinfo) return E_POINTER;
    *pctinfo = 0;
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE we_GetTypeInfo(IDispatch *This, UINT iTInfo, LCID lcid, ITypeInfo **ppTInfo) {
    (void)This; (void)iTInfo; (void)lcid;
    if (ppTInfo) *ppTInfo = NULL;
    return E_NOTIMPL;
}

static HRESULT STDMETHODCALLTYPE we_GetIDsOfNames(IDispatch *This, REFIID riid, LPOLESTR *rgszNames,
                                                  UINT cNames, LCID lcid, DISPID *rgDispId) {
    (void)This; (void)riid; (void)lcid;
    if (!rgszNames || !rgDispId) return E_POINTER;
    HRESULT hr = S_OK;
    for (UINT i = 0; i < cNames; i++) {
        const wchar_t *name = rgszNames[i];
        if (!name) {
            rgDispId[i] = DISPID_UNKNOWN;
            hr = DISP_E_UNKNOWNNAME;
        } else if (_wcsicmp(name, L"SpeakString") == 0 || _wcsicmp(name, L"Speak") == 0) {
            rgDispId[i] = DISPID_WE_SPEAKSTRING;
        } else if (_wcsicmp(name, L"Silence") == 0 || _wcsicmp(name, L"Stop") == 0) {
            rgDispId[i] = DISPID_WE_SILENCE;
        } else {
            rgDispId[i] = DISPID_UNKNOWN;
            hr = DISP_E_UNKNOWNNAME;
        }
    }
    return hr;
}

static HRESULT STDMETHODCALLTYPE we_Invoke(IDispatch *This, DISPID dispIdMember, REFIID riid, LCID lcid,
                                           WORD wFlags, DISPPARAMS *pDispParams, VARIANT *pVarResult,
                                           EXCEPINFO *pExcepInfo, UINT *puArgErr) {
    (void)This; (void)riid; (void)lcid; (void)pExcepInfo;
    UINT cArgs = pDispParams ? pDispParams->cArgs : 0;
    if (pVarResult) VariantInit(pVarResult);
    if (!(wFlags & DISPATCH_METHOD)) return DISP_E_MEMBERNOTFOUND;

    if (dispIdMember == DISPID_WE_SPEAKSTRING) {
        if (cArgs < 1) return DISP_E_BADPARAMCOUNT;
        VARIANT text_var;
        VariantInit(&text_var);
        HRESULT hr = VariantChangeType(&text_var, &pDispParams->rgvarg[cArgs - 1], 0, VT_BSTR);
        if (FAILED(hr)) {
            if (puArgErr) *puArgErr = cArgs - 1;
            return hr;
        }
        BOOL ok = (text_var.bstrVal && text_var.bstrVal[0]) ? ws_speak_w(text_var.bstrVal, FALSE) : TRUE;
        VariantClear(&text_var);
        if (pVarResult) {
            pVarResult->vt = VT_BOOL;
            pVarResult->boolVal = ok ? VARIANT_TRUE : VARIANT_FALSE;
        }
        return S_OK;
    }
    if (dispIdMember == DISPID_WE_SILENCE) {
        BOOL ok = ws_cancel();
        if (pVarResult) {
            pVarResult->vt = VT_BOOL;
            pVarResult->boolVal = ok ? VARIANT_TRUE : VARIANT_FALSE;
        }
        return S_OK;
    }
    return DISP_E_MEMBERNOTFOUND;
}

static IDispatchVtbl g_we_vtbl = {
    we_QueryInterface,
    we_AddRef,
    we_Release,
    we_GetTypeInfoCount,
    we_GetTypeInfo,
    we_GetIDsOfNames,
    we_Invoke
};

typedef struct WeFactory {
    IClassFactory iface;
} WeFactory;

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
    WeSpeakObj *obj = (WeSpeakObj *)calloc(1, sizeof(WeSpeakObj));
    if (!obj) return E_OUTOFMEMORY;
    obj->iface.lpVtbl = &g_we_vtbl;
    obj->ref_count = 1;
    dll_add_ref();
    HRESULT hr = we_QueryInterface(&obj->iface, riid, ppv);
    we_Release(&obj->iface);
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
static WeFactory g_we_factory = { { &g_cf_vtbl } };

HRESULT WINAPI DllGetClassObject(REFCLSID rclsid, REFIID riid, LPVOID *ppv) {
    if (!ppv) return E_POINTER;
    *ppv = NULL;
    if (IsEqualCLSID(rclsid, &CLSID_WindowEyesSpeak)) {
        return cf_QueryInterface(&g_we_factory.iface, riid, ppv);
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
    const wchar_t *clsid = L"{776D9D50-65F6-4F1F-B6A3-5F4C8E7A1D01}";
    HRESULT hr = reg_set_str(HKEY_CLASSES_ROOT, L"CLSID\\{776D9D50-65F6-4F1F-B6A3-5F4C8E7A1D01}\\InprocServer32", NULL, dll_path);
    if (FAILED(hr)) return hr;
    reg_set_str(HKEY_CLASSES_ROOT, L"CLSID\\{776D9D50-65F6-4F1F-B6A3-5F4C8E7A1D01}\\InprocServer32", L"ThreadingModel", L"Both");
    reg_set_str(HKEY_CLASSES_ROOT, L"GWSpeak.Speak\\CLSID", NULL, clsid);
    return S_OK;
}

HRESULT WINAPI DllUnregisterServer(void) {
    RegDeleteKeyW(HKEY_CLASSES_ROOT, L"CLSID\\{776D9D50-65F6-4F1F-B6A3-5F4C8E7A1D01}\\InprocServer32");
    RegDeleteKeyW(HKEY_CLASSES_ROOT, L"CLSID\\{776D9D50-65F6-4F1F-B6A3-5F4C8E7A1D01}");
    RegDeleteKeyW(HKEY_CLASSES_ROOT, L"GWSpeak.Speak\\CLSID");
    RegDeleteKeyW(HKEY_CLASSES_ROOT, L"GWSpeak.Speak");
    return S_OK;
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
