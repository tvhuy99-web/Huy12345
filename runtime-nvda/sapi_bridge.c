#define COBJMACROS
#define WS_SOURCE "sapi"
#include "winlator_game_voices.h"
#include "winlator_speech_xml.h"
#include <objbase.h>
#include <cguid.h>
#include <oleauto.h>
#include <initguid.h>
#include <sapi.h>
#include "winlator_sapi_output.h"

static HINSTANCE g_hInstance = NULL;
static volatile LONG g_dll_ref_count = 0;
static volatile LONG g_voice_owner = 0;

static void dll_add_ref(void) {
    InterlockedIncrement(&g_dll_ref_count);
}

static void dll_release(void) {
    InterlockedDecrement(&g_dll_ref_count);
}

#include "winlator_memory_stream.h"

static const GUID k_libid_speechlib = {
    0xC866CA3A, 0x32F7, 0x11D2, { 0x96, 0x02, 0x00, 0xC0, 0x4F, 0x8E, 0xE6, 0x28 }
};

typedef struct SapiParamSpec {
    const wchar_t *name;
    VARTYPE vt;
    BOOL optional;
} SapiParamSpec;

typedef struct SapiFuncSpec {
    const wchar_t *name;
    DISPID dispid;
    INVOKEKIND invkind;
    VARTYPE ret_vt;
    UINT param_count;
    UINT opt_count;
    const SapiParamSpec *params;
} SapiFuncSpec;

typedef struct SapiIfaceSpec {
    const wchar_t *name;
    const GUID *iid;
    const SapiFuncSpec *funcs;
    UINT func_count;
} SapiIfaceSpec;

static const SapiParamSpec k_param_voice[] = { { L"Voice", VT_DISPATCH, FALSE } };
static const SapiParamSpec k_param_audio_output[] = { { L"AudioOutput", VT_DISPATCH, FALSE } };
static const SapiParamSpec k_param_audio_stream[] = { { L"AudioOutputStream", VT_DISPATCH, FALSE } };
static const SapiParamSpec k_param_rate[] = { { L"Rate", VT_I4, FALSE } };
static const SapiParamSpec k_param_volume[] = { { L"Volume", VT_I4, FALSE } };
static const SapiParamSpec k_param_priority[] = { { L"Priority", VT_I4, FALSE } };
static const SapiParamSpec k_param_events[] = { { L"EventInterestFlags", VT_I4, FALSE } };
static const SapiParamSpec k_param_alert[] = { { L"AlertBoundary", VT_I4, FALSE } };
static const SapiParamSpec k_param_timeout[] = { { L"SynchronousSpeakTimeout", VT_I4, FALSE } };
static const SapiParamSpec k_param_allow_fmt[] = { { L"Allow", VT_BOOL, FALSE } };
static const SapiParamSpec k_param_speak[] = {
    { L"Text", VT_BSTR, FALSE },
    { L"Flags", VT_I4, TRUE }
};
static const SapiParamSpec k_param_speak_stream[] = {
    { L"Stream", VT_DISPATCH, FALSE },
    { L"Flags", VT_I4, TRUE }
};
static const SapiParamSpec k_param_skip[] = {
    { L"Type", VT_BSTR, FALSE },
    { L"NumItems", VT_I4, FALSE }
};
static const SapiParamSpec k_param_wait[] = { { L"msTimeout", VT_I4, FALSE } };
static const SapiParamSpec k_param_attrs_opt[] = {
    { L"RequiredAttributes", VT_BSTR, TRUE },
    { L"OptionalAttributes", VT_BSTR, TRUE }
};
static const SapiParamSpec k_param_locale[] = { { L"Locale", VT_I4, TRUE } };
static const SapiParamSpec k_param_attr_name[] = { { L"AttributeName", VT_BSTR, FALSE } };
static const SapiParamSpec k_param_attrs_req[] = { { L"Attributes", VT_BSTR, FALSE } };
static const SapiParamSpec k_param_index[] = { { L"Index", VT_I4, FALSE } };

static const SapiFuncSpec k_speech_voice_funcs[] = {
    { L"Status", DISPID_SVStatus, INVOKE_PROPERTYGET, VT_DISPATCH, 0, 0, NULL },
    { L"Voice", DISPID_SVVoice, INVOKE_PROPERTYGET, VT_DISPATCH, 0, 0, NULL },
    { L"Voice", DISPID_SVVoice, INVOKE_PROPERTYPUTREF, VT_VOID, 1, 0, k_param_voice },
    { L"AudioOutput", DISPID_SVAudioOutput, INVOKE_PROPERTYGET, VT_DISPATCH, 0, 0, NULL },
    { L"AudioOutput", DISPID_SVAudioOutput, INVOKE_PROPERTYPUTREF, VT_VOID, 1, 0, k_param_audio_output },
    { L"AudioOutputStream", DISPID_SVAudioOutputStream, INVOKE_PROPERTYGET, VT_DISPATCH, 0, 0, NULL },
    { L"AudioOutputStream", DISPID_SVAudioOutputStream, INVOKE_PROPERTYPUTREF, VT_VOID, 1, 0, k_param_audio_stream },
    { L"Rate", DISPID_SVRate, INVOKE_PROPERTYGET, VT_I4, 0, 0, NULL },
    { L"Rate", DISPID_SVRate, INVOKE_PROPERTYPUT, VT_VOID, 1, 0, k_param_rate },
    { L"Volume", DISPID_SVVolume, INVOKE_PROPERTYGET, VT_I4, 0, 0, NULL },
    { L"Volume", DISPID_SVVolume, INVOKE_PROPERTYPUT, VT_VOID, 1, 0, k_param_volume },
    { L"EventInterests", DISPID_SVEventInterests, INVOKE_PROPERTYGET, VT_I4, 0, 0, NULL },
    { L"EventInterests", DISPID_SVEventInterests, INVOKE_PROPERTYPUT, VT_VOID, 1, 0, k_param_events },
    { L"Priority", DISPID_SVPriority, INVOKE_PROPERTYGET, VT_I4, 0, 0, NULL },
    { L"Priority", DISPID_SVPriority, INVOKE_PROPERTYPUT, VT_VOID, 1, 0, k_param_priority },
    { L"AlertBoundary", DISPID_SVAlertBoundary, INVOKE_PROPERTYGET, VT_I4, 0, 0, NULL },
    { L"AlertBoundary", DISPID_SVAlertBoundary, INVOKE_PROPERTYPUT, VT_VOID, 1, 0, k_param_alert },
    { L"SynchronousSpeakTimeout", DISPID_SVSyncronousSpeakTimeout, INVOKE_PROPERTYGET, VT_I4, 0, 0, NULL },
    { L"SynchronousSpeakTimeout", DISPID_SVSyncronousSpeakTimeout, INVOKE_PROPERTYPUT, VT_VOID, 1, 0, k_param_timeout },
    { L"AllowAudioOutputFormatChangesOnNextSet", DISPID_SVAllowAudioOuputFormatChangesOnNextSet, INVOKE_PROPERTYGET, VT_BOOL, 0, 0, NULL },
    { L"AllowAudioOutputFormatChangesOnNextSet", DISPID_SVAllowAudioOuputFormatChangesOnNextSet, INVOKE_PROPERTYPUT, VT_VOID, 1, 0, k_param_allow_fmt },
    { L"Speak", DISPID_SVSpeak, INVOKE_FUNC, VT_I4, 2, 1, k_param_speak },
    { L"SpeakStream", DISPID_SVSpeakStream, INVOKE_FUNC, VT_I4, 2, 1, k_param_speak_stream },
    { L"Pause", DISPID_SVPause, INVOKE_FUNC, VT_VOID, 0, 0, NULL },
    { L"Resume", DISPID_SVResume, INVOKE_FUNC, VT_VOID, 0, 0, NULL },
    { L"Skip", DISPID_SVSkip, INVOKE_FUNC, VT_I4, 2, 0, k_param_skip },
    { L"WaitUntilDone", DISPID_SVWaitUntilDone, INVOKE_FUNC, VT_BOOL, 1, 0, k_param_wait },
    { L"SpeakCompleteEvent", DISPID_SVSpeakCompleteEvent, INVOKE_FUNC, VT_I4, 0, 0, NULL },
    { L"GetVoices", DISPID_SVGetVoices, INVOKE_FUNC, VT_DISPATCH, 2, 2, k_param_attrs_opt },
    { L"GetAudioOutputs", DISPID_SVGetAudioOutputs, INVOKE_FUNC, VT_DISPATCH, 2, 2, k_param_attrs_opt }
};

static const SapiFuncSpec k_speech_status_funcs[] = {
    { L"CurrentStreamNumber", DISPID_SVSCurrentStreamNumber, INVOKE_PROPERTYGET, VT_I4, 0, 0, NULL },
    { L"LastStreamNumberQueued", DISPID_SVSLastStreamNumberQueued, INVOKE_PROPERTYGET, VT_I4, 0, 0, NULL },
    { L"LastHResult", DISPID_SVSLastResult, INVOKE_PROPERTYGET, VT_I4, 0, 0, NULL },
    { L"RunningState", DISPID_SVSRunningState, INVOKE_PROPERTYGET, VT_I4, 0, 0, NULL },
    { L"InputWordPosition", DISPID_SVSInputWordPosition, INVOKE_PROPERTYGET, VT_I4, 0, 0, NULL },
    { L"InputWordLength", DISPID_SVSInputWordLength, INVOKE_PROPERTYGET, VT_I4, 0, 0, NULL },
    { L"InputSentencePosition", DISPID_SVSInputSentencePosition, INVOKE_PROPERTYGET, VT_I4, 0, 0, NULL },
    { L"InputSentenceLength", DISPID_SVSInputSentenceLength, INVOKE_PROPERTYGET, VT_I4, 0, 0, NULL },
    { L"LastBookmark", DISPID_SVSLastBookmark, INVOKE_PROPERTYGET, VT_BSTR, 0, 0, NULL },
    { L"LastBookmarkId", DISPID_SVSLastBookmarkId, INVOKE_PROPERTYGET, VT_I4, 0, 0, NULL },
    { L"PhonemeId", DISPID_SVSPhonemeId, INVOKE_PROPERTYGET, VT_I2, 0, 0, NULL },
    { L"VisemeId", DISPID_SVSVisemeId, INVOKE_PROPERTYGET, VT_I2, 0, 0, NULL }
};

static const SapiFuncSpec k_speech_token_funcs[] = {
    { L"Id", DISPID_SOTId, INVOKE_PROPERTYGET, VT_BSTR, 0, 0, NULL },
    { L"GetDescription", DISPID_SOTGetDescription, INVOKE_FUNC, VT_BSTR, 1, 1, k_param_locale },
    { L"GetAttribute", DISPID_SOTGetAttribute, INVOKE_FUNC, VT_BSTR, 1, 0, k_param_attr_name },
    { L"MatchesAttributes", DISPID_SOTMatchesAttributes, INVOKE_FUNC, VT_BOOL, 1, 0, k_param_attrs_req }
};

static const SapiFuncSpec k_speech_tokens_funcs[] = {
    { L"Count", DISPID_SOTsCount, INVOKE_PROPERTYGET, VT_I4, 0, 0, NULL },
    { L"Item", DISPID_SOTsItem, INVOKE_FUNC, VT_DISPATCH, 1, 0, k_param_index },
    { L"_NewEnum", DISPID_SOTs_NewEnum, INVOKE_PROPERTYGET, VT_UNKNOWN, 0, 0, NULL }
};

static const SapiIfaceSpec k_sapi_ifaces[] = {
    { L"ISpeechVoice", &IID_ISpeechVoice, k_speech_voice_funcs, (UINT)(sizeof(k_speech_voice_funcs) / sizeof(k_speech_voice_funcs[0])) },
    { L"ISpeechVoiceStatus", &IID_ISpeechVoiceStatus, k_speech_status_funcs, (UINT)(sizeof(k_speech_status_funcs) / sizeof(k_speech_status_funcs[0])) },
    { L"ISpeechObjectToken", &IID_ISpeechObjectToken, k_speech_token_funcs, (UINT)(sizeof(k_speech_token_funcs) / sizeof(k_speech_token_funcs[0])) },
    { L"ISpeechObjectTokens", &IID_ISpeechObjectTokens, k_speech_tokens_funcs, (UINT)(sizeof(k_speech_tokens_funcs) / sizeof(k_speech_tokens_funcs[0])) }
};

#define SAPI_IFACE_COUNT ((UINT)(sizeof(k_sapi_ifaces) / sizeof(k_sapi_ifaces[0])))

typedef struct SapiTypeInfoObj {
    ITypeInfo iface;
    UINT index;
} SapiTypeInfoObj;

static ITypeLibVtbl g_sapi_typelib_vtbl;
static ITypeLib g_sapi_typelib = { &g_sapi_typelib_vtbl };
static ITypeInfoVtbl g_sapi_typeinfo_vtbl;
static SapiTypeInfoObj g_sapi_typeinfos[SAPI_IFACE_COUNT] = {
    { { &g_sapi_typeinfo_vtbl }, 0 },
    { { &g_sapi_typeinfo_vtbl }, 1 },
    { { &g_sapi_typeinfo_vtbl }, 2 },
    { { &g_sapi_typeinfo_vtbl }, 3 }
};

static HRESULT STDMETHODCALLTYPE stlib_QueryInterface(ITypeLib *This, REFIID riid, void **ppv) {
    if (!ppv) return E_POINTER;
    if (IsEqualIID(riid, &IID_IUnknown) || IsEqualIID(riid, &IID_ITypeLib)) {
        *ppv = This;
        return S_OK;
    }
    *ppv = NULL;
    return E_NOINTERFACE;
}

static ULONG STDMETHODCALLTYPE stlib_AddRef(ITypeLib *This) {
    (void)This;
    return 1;
}

static ULONG STDMETHODCALLTYPE stlib_Release(ITypeLib *This) {
    (void)This;
    return 1;
}

static UINT STDMETHODCALLTYPE stlib_GetTypeInfoCount(ITypeLib *This) {
    (void)This;
    return SAPI_IFACE_COUNT;
}

static HRESULT STDMETHODCALLTYPE stlib_GetTypeInfo(ITypeLib *This, UINT index, ITypeInfo **ppTInfo) {
    (void)This;
    if (!ppTInfo) return E_POINTER;
    if (index >= SAPI_IFACE_COUNT) {
        *ppTInfo = NULL;
        return TYPE_E_ELEMENTNOTFOUND;
    }
    *ppTInfo = &g_sapi_typeinfos[index].iface;
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE stlib_GetTypeInfoType(ITypeLib *This, UINT index, TYPEKIND *pTKind) {
    (void)This;
    if (!pTKind) return E_POINTER;
    if (index >= SAPI_IFACE_COUNT) return TYPE_E_ELEMENTNOTFOUND;
    *pTKind = TKIND_DISPATCH;
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE stlib_GetTypeInfoOfGuid(ITypeLib *This, REFGUID guid, ITypeInfo **ppTInfo) {
    (void)This;
    if (!ppTInfo) return E_POINTER;
    *ppTInfo = NULL;
    if (!guid) return E_INVALIDARG;
    for (UINT i = 0; i < SAPI_IFACE_COUNT; i++) {
        if (IsEqualGUID(guid, k_sapi_ifaces[i].iid)) {
            *ppTInfo = &g_sapi_typeinfos[i].iface;
            return S_OK;
        }
    }
    return TYPE_E_ELEMENTNOTFOUND;
}

static HRESULT STDMETHODCALLTYPE stlib_GetLibAttr(ITypeLib *This, TLIBATTR **ppTLibAttr) {
    (void)This;
    if (!ppTLibAttr) return E_POINTER;
    TLIBATTR *attr = (TLIBATTR *)calloc(1, sizeof(TLIBATTR));
    if (!attr) return E_OUTOFMEMORY;
    attr->guid = k_libid_speechlib;
    attr->lcid = LOCALE_NEUTRAL;
    attr->syskind = (sizeof(void *) == 8) ? SYS_WIN64 : SYS_WIN32;
    attr->wMajorVerNum = 5;
    attr->wMinorVerNum = 4;
    attr->wLibFlags = 0;
    *ppTLibAttr = attr;
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE stlib_GetTypeComp(ITypeLib *This, ITypeComp **ppTComp) {
    (void)This;
    if (ppTComp) *ppTComp = NULL;
    return E_NOTIMPL;
}

static HRESULT STDMETHODCALLTYPE stlib_GetDocumentation(ITypeLib *This, INT index, BSTR *pBstrName,
                                                        BSTR *pBstrDocString, DWORD *pdwHelpContext,
                                                        BSTR *pBstrHelpFile) {
    (void)This;
    const wchar_t *name = NULL;
    if (index == -1) {
        name = L"SpeechLib";
    } else if (index >= 0 && (UINT)index < SAPI_IFACE_COUNT) {
        name = k_sapi_ifaces[index].name;
    } else {
        return TYPE_E_ELEMENTNOTFOUND;
    }
    if (pBstrName) *pBstrName = SysAllocString(name);
    if (pBstrDocString) *pBstrDocString = NULL;
    if (pdwHelpContext) *pdwHelpContext = 0;
    if (pBstrHelpFile) *pBstrHelpFile = NULL;
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE stlib_IsName(ITypeLib *This, LPOLESTR szNameBuf, ULONG lHashVal, BOOL *pfName) {
    (void)This; (void)lHashVal;
    if (!szNameBuf || !pfName) return E_POINTER;
    *pfName = FALSE;
    for (UINT i = 0; i < SAPI_IFACE_COUNT; i++) {
        if (_wcsicmp(szNameBuf, k_sapi_ifaces[i].name) == 0) {
            *pfName = TRUE;
            return S_OK;
        }
    }
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE stlib_FindName(ITypeLib *This, LPOLESTR szNameBuf, ULONG lHashVal,
                                                ITypeInfo **ppTInfo, MEMBERID *rgMemId, USHORT *pcFound) {
    (void)This; (void)szNameBuf; (void)lHashVal; (void)ppTInfo; (void)rgMemId;
    if (pcFound) *pcFound = 0;
    return S_OK;
}

static void STDMETHODCALLTYPE stlib_ReleaseTLibAttr(ITypeLib *This, TLIBATTR *pTLibAttr) {
    (void)This;
    free(pTLibAttr);
}

static ITypeLibVtbl g_sapi_typelib_vtbl = {
    stlib_QueryInterface,
    stlib_AddRef,
    stlib_Release,
    stlib_GetTypeInfoCount,
    stlib_GetTypeInfo,
    stlib_GetTypeInfoType,
    stlib_GetTypeInfoOfGuid,
    stlib_GetLibAttr,
    stlib_GetTypeComp,
    stlib_GetDocumentation,
    stlib_IsName,
    stlib_FindName,
    stlib_ReleaseTLibAttr
};

static const SapiIfaceSpec *stinfo_spec(ITypeInfo *This) {
    SapiTypeInfoObj *obj = (SapiTypeInfoObj *)This;
    return &k_sapi_ifaces[obj->index];
}

static HRESULT STDMETHODCALLTYPE stinfo_QueryInterface(ITypeInfo *This, REFIID riid, void **ppv) {
    if (!ppv) return E_POINTER;
    if (IsEqualIID(riid, &IID_IUnknown) || IsEqualIID(riid, &IID_ITypeInfo)) {
        *ppv = This;
        return S_OK;
    }
    *ppv = NULL;
    return E_NOINTERFACE;
}

static ULONG STDMETHODCALLTYPE stinfo_AddRef(ITypeInfo *This) {
    (void)This;
    return 1;
}

static ULONG STDMETHODCALLTYPE stinfo_Release(ITypeInfo *This) {
    (void)This;
    return 1;
}

static HRESULT STDMETHODCALLTYPE stinfo_GetTypeAttr(ITypeInfo *This, TYPEATTR **ppTypeAttr) {
    if (!ppTypeAttr) return E_POINTER;
    const SapiIfaceSpec *spec = stinfo_spec(This);
    TYPEATTR *attr = (TYPEATTR *)calloc(1, sizeof(TYPEATTR));
    if (!attr) return E_OUTOFMEMORY;
    attr->guid = *spec->iid;
    attr->lcid = LOCALE_NEUTRAL;
    attr->memidConstructor = MEMBERID_NIL;
    attr->memidDestructor = MEMBERID_NIL;
    attr->cbSizeInstance = (ULONG)sizeof(void *);
    attr->typekind = TKIND_DISPATCH;
    attr->cFuncs = (WORD)spec->func_count;
    attr->cVars = 0;
    attr->cImplTypes = 0;
    attr->cbSizeVft = (WORD)(7 * sizeof(void *));
    attr->cbAlignment = (WORD)sizeof(void *);
    attr->wTypeFlags = TYPEFLAG_FDISPATCHABLE;
    attr->wMajorVerNum = 5;
    attr->wMinorVerNum = 4;
    attr->idldescType.wIDLFlags = IDLFLAG_NONE;
    *ppTypeAttr = attr;
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE stinfo_GetTypeComp(ITypeInfo *This, ITypeComp **ppTComp) {
    (void)This;
    if (ppTComp) *ppTComp = NULL;
    return E_NOTIMPL;
}

static HRESULT STDMETHODCALLTYPE stinfo_GetFuncDesc(ITypeInfo *This, UINT index, FUNCDESC **ppFuncDesc) {
    if (!ppFuncDesc) return E_POINTER;
    *ppFuncDesc = NULL;
    const SapiIfaceSpec *spec = stinfo_spec(This);
    if (index >= spec->func_count) return TYPE_E_ELEMENTNOTFOUND;
    const SapiFuncSpec *fn = &spec->funcs[index];
    FUNCDESC *fd = (FUNCDESC *)calloc(1, sizeof(FUNCDESC));
    if (!fd) return E_OUTOFMEMORY;
    if (fn->param_count > 0) {
        fd->lprgelemdescParam = (ELEMDESC *)calloc(fn->param_count, sizeof(ELEMDESC));
        if (!fd->lprgelemdescParam) {
            free(fd);
            return E_OUTOFMEMORY;
        }
        for (UINT i = 0; i < fn->param_count; i++) {
            fd->lprgelemdescParam[i].tdesc.vt = fn->params[i].vt;
            fd->lprgelemdescParam[i].paramdesc.wParamFlags =
                (USHORT)(PARAMFLAG_FIN | (fn->params[i].optional ? PARAMFLAG_FOPT : 0));
        }
    }
    fd->memid = fn->dispid;
    fd->funckind = FUNC_DISPATCH;
    fd->invkind = fn->invkind;
    fd->callconv = CC_STDCALL;
    fd->cParams = (SHORT)fn->param_count;
    fd->cParamsOpt = (SHORT)fn->opt_count;
    fd->elemdescFunc.tdesc.vt = fn->ret_vt;
    fd->elemdescFunc.paramdesc.wParamFlags = PARAMFLAG_NONE;
    fd->wFuncFlags = (fn->dispid == DISPID_SOTs_NewEnum) ? FUNCFLAG_FRESTRICTED : 0;
    *ppFuncDesc = fd;
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE stinfo_GetVarDesc(ITypeInfo *This, UINT index, VARDESC **ppVarDesc) {
    (void)This; (void)index;
    if (ppVarDesc) *ppVarDesc = NULL;
    return TYPE_E_ELEMENTNOTFOUND;
}

static HRESULT STDMETHODCALLTYPE stinfo_GetNames(ITypeInfo *This, MEMBERID memid, BSTR *rgBstrNames,
                                                 UINT cMaxNames, UINT *pcNames) {
    if (!rgBstrNames || !pcNames) return E_POINTER;
    *pcNames = 0;
    const SapiIfaceSpec *spec = stinfo_spec(This);
    const SapiFuncSpec *found = NULL;
    for (UINT i = 0; i < spec->func_count; i++) {
        if (spec->funcs[i].dispid == memid) {
            found = &spec->funcs[i];
            if (found->invkind == INVOKE_FUNC) break;
        }
    }
    if (!found) return TYPE_E_ELEMENTNOTFOUND;
    UINT count = 0;
    if (cMaxNames > 0) {
        rgBstrNames[count++] = SysAllocString(found->name);
    }
    if (found->invkind == INVOKE_FUNC) {
        for (UINT i = 0; i < found->param_count && count < cMaxNames; i++) {
            rgBstrNames[count++] = SysAllocString(found->params[i].name);
        }
    }
    *pcNames = count;
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE stinfo_GetRefTypeOfImplType(ITypeInfo *This, UINT index, HREFTYPE *pRefType) {
    (void)This; (void)index;
    if (pRefType) *pRefType = 0;
    return TYPE_E_ELEMENTNOTFOUND;
}

static HRESULT STDMETHODCALLTYPE stinfo_GetImplTypeFlags(ITypeInfo *This, UINT index, INT *pImplTypeFlags) {
    (void)This; (void)index;
    if (pImplTypeFlags) *pImplTypeFlags = 0;
    return TYPE_E_ELEMENTNOTFOUND;
}

static HRESULT STDMETHODCALLTYPE stinfo_GetIDsOfNames(ITypeInfo *This, LPOLESTR *rgszNames, UINT cNames,
                                                      MEMBERID *pMemId) {
    if (!rgszNames || !pMemId) return E_POINTER;
    const SapiIfaceSpec *spec = stinfo_spec(This);
    HRESULT hr = S_OK;
    for (UINT i = 0; i < cNames; i++) {
        pMemId[i] = DISPID_UNKNOWN;
        if (!rgszNames[i]) {
            hr = DISP_E_UNKNOWNNAME;
            continue;
        }
        BOOL matched = FALSE;
        for (UINT j = 0; j < spec->func_count; j++) {
            if (_wcsicmp(rgszNames[i], spec->funcs[j].name) == 0) {
                pMemId[i] = spec->funcs[j].dispid;
                matched = TRUE;
                break;
            }
        }
        if (!matched) hr = DISP_E_UNKNOWNNAME;
    }
    return hr;
}

static HRESULT STDMETHODCALLTYPE stinfo_Invoke(ITypeInfo *This, PVOID pvInstance, MEMBERID memid, WORD wFlags,
                                               DISPPARAMS *pDispParams, VARIANT *pVarResult,
                                               EXCEPINFO *pExcepInfo, UINT *puArgErr) {
    (void)This;
    if (!pvInstance) return E_POINTER;
    IDispatch *disp = (IDispatch *)pvInstance;
    return IDispatch_Invoke(disp, memid, &IID_NULL, LOCALE_USER_DEFAULT, wFlags, pDispParams, pVarResult, pExcepInfo, puArgErr);
}

static HRESULT STDMETHODCALLTYPE stinfo_GetDocumentation(ITypeInfo *This, MEMBERID memid, BSTR *pBstrName,
                                                         BSTR *pBstrDocString, DWORD *pdwHelpContext,
                                                         BSTR *pBstrHelpFile) {
    const SapiIfaceSpec *spec = stinfo_spec(This);
    const wchar_t *name = NULL;
    if (memid == MEMBERID_NIL) {
        name = spec->name;
    } else {
        for (UINT i = 0; i < spec->func_count; i++) {
            if (spec->funcs[i].dispid == memid) {
                name = spec->funcs[i].name;
                break;
            }
        }
    }
    if (!name) return TYPE_E_ELEMENTNOTFOUND;
    if (pBstrName) *pBstrName = SysAllocString(name);
    if (pBstrDocString) *pBstrDocString = NULL;
    if (pdwHelpContext) *pdwHelpContext = 0;
    if (pBstrHelpFile) *pBstrHelpFile = NULL;
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE stinfo_GetDllEntry(ITypeInfo *This, MEMBERID memid, INVOKEKIND invKind,
                                                    BSTR *pBstrDllName, BSTR *pBstrName, WORD *pwOrdinal) {
    (void)This; (void)memid; (void)invKind;
    if (pBstrDllName) *pBstrDllName = NULL;
    if (pBstrName) *pBstrName = NULL;
    if (pwOrdinal) *pwOrdinal = 0;
    return TYPE_E_BADMODULEKIND;
}

static HRESULT STDMETHODCALLTYPE stinfo_GetRefTypeInfo(ITypeInfo *This, HREFTYPE hRefType, ITypeInfo **ppTInfo) {
    (void)This; (void)hRefType;
    if (ppTInfo) *ppTInfo = NULL;
    return TYPE_E_ELEMENTNOTFOUND;
}

static HRESULT STDMETHODCALLTYPE stinfo_AddressOfMember(ITypeInfo *This, MEMBERID memid, INVOKEKIND invKind,
                                                        PVOID *ppv) {
    (void)This; (void)memid; (void)invKind;
    if (ppv) *ppv = NULL;
    return TYPE_E_BADMODULEKIND;
}

static HRESULT STDMETHODCALLTYPE stinfo_CreateInstance(ITypeInfo *This, IUnknown *pUnkOuter, REFIID riid, PVOID *ppvObj) {
    (void)This; (void)pUnkOuter; (void)riid;
    if (ppvObj) *ppvObj = NULL;
    return E_NOTIMPL;
}

static HRESULT STDMETHODCALLTYPE stinfo_GetMops(ITypeInfo *This, MEMBERID memid, BSTR *pBstrMops) {
    (void)This; (void)memid;
    if (pBstrMops) *pBstrMops = NULL;
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE stinfo_GetContainingTypeLib(ITypeInfo *This, ITypeLib **ppTLib, UINT *pIndex) {
    SapiTypeInfoObj *obj = (SapiTypeInfoObj *)This;
    if (ppTLib) *ppTLib = &g_sapi_typelib;
    if (pIndex) *pIndex = obj->index;
    return S_OK;
}

static void STDMETHODCALLTYPE stinfo_ReleaseTypeAttr(ITypeInfo *This, TYPEATTR *pTypeAttr) {
    (void)This;
    free(pTypeAttr);
}

static void STDMETHODCALLTYPE stinfo_ReleaseFuncDesc(ITypeInfo *This, FUNCDESC *pFuncDesc) {
    (void)This;
    if (!pFuncDesc) return;
    free(pFuncDesc->lprgelemdescParam);
    free(pFuncDesc);
}

static void STDMETHODCALLTYPE stinfo_ReleaseVarDesc(ITypeInfo *This, VARDESC *pVarDesc) {
    (void)This;
    free(pVarDesc);
}

static ITypeInfoVtbl g_sapi_typeinfo_vtbl = {
    stinfo_QueryInterface,
    stinfo_AddRef,
    stinfo_Release,
    stinfo_GetTypeAttr,
    stinfo_GetTypeComp,
    stinfo_GetFuncDesc,
    stinfo_GetVarDesc,
    stinfo_GetNames,
    stinfo_GetRefTypeOfImplType,
    stinfo_GetImplTypeFlags,
    stinfo_GetIDsOfNames,
    stinfo_Invoke,
    stinfo_GetDocumentation,
    stinfo_GetDllEntry,
    stinfo_GetRefTypeInfo,
    stinfo_AddressOfMember,
    stinfo_CreateInstance,
    stinfo_GetMops,
    stinfo_GetContainingTypeLib,
    stinfo_ReleaseTypeAttr,
    stinfo_ReleaseFuncDesc,
    stinfo_ReleaseVarDesc
};

static HRESULT get_sapi_typeinfo(REFIID riid, ITypeInfo **ppTInfo) {
    return stlib_GetTypeInfoOfGuid(&g_sapi_typelib, riid, ppTInfo);
}

static HRESULT get_sapi_typeinfo_count(REFIID riid, UINT *pctinfo) {
    if (!pctinfo) return E_POINTER;
    ITypeInfo *ti = NULL;
    if (SUCCEEDED(get_sapi_typeinfo(riid, &ti)) && ti) {
        ITypeInfo_Release(ti);
        *pctinfo = 1;
    } else {
        *pctinfo = 0;
    }
    return S_OK;
}


static wchar_t *dup_wide(const wchar_t *s) {
    if (!s) return NULL;
    size_t len = wcslen(s);
    wchar_t *out = (wchar_t *)malloc((len + 1) * sizeof(wchar_t));
    if (out) {
        memcpy(out, s, (len + 1) * sizeof(wchar_t));
    }
    return out;
}

typedef struct SpeakItem {
    wchar_t *text;
    BOOL interrupt;
    int rate,volume,voice_index,pitch;
    BOOL xml;
    SapiOutput *output;
    HANDLE finished;
    volatile LONG refs;
    HRESULT result;
    ULONG stream_number;
    struct SpeakItem *next;
} SpeakItem;

#define VOICE_EVENT_CAPACITY 256u
#define VOICE_EVENT_MASK ((1ULL<<SPEI_START_INPUT_STREAM)|(1ULL<<SPEI_END_INPUT_STREAM))
typedef struct SpVoiceObj {
    ISpVoice sp_voice;
    ISpeechVoice speech_voice;
    volatile LONG ref_count;

    CRITICAL_SECTION lock;
    HANDLE complete_event;
    HANDLE notify_event;
    ULONGLONG interest,queued_interest;
    SPEVENT events[VOICE_EVENT_CAPACITY];
    ULONG event_head,event_count;
    HANDLE work_event;
    HANDLE purge_event;
    HANDLE worker_thread;

    BOOL shutdown;
    BOOL paused,rate_set,volume_set;
    volatile LONG voice_index,allow_format_change,persistent_pitch;
    SapiOutput *output;
    LONG rate;
    USHORT volume;
    SPVPRIORITY priority;
    SPEVENTENUM alert_boundary;
    ULONG sync_speak_timeout;

    uint64_t owner;
    ULONG current_stream;
    ULONG last_stream_queued;
    DWORD running_state;
    HRESULT last_hresult;

    SpeakItem *queue_head;
    SpeakItem *queue_tail;
} SpVoiceObj;

typedef struct SpVoiceStatusObj {
    ISpeechVoiceStatus status_iface;
    volatile LONG ref_count;
    LONG current_stream;
    LONG last_stream_queued;
    LONG last_hresult;
    SpeechRunState running_state;
} SpVoiceStatusObj;

static inline SpVoiceObj *voice_from_sp(ISpVoice *iface) {
    return (SpVoiceObj *)((char *)iface - offsetof(SpVoiceObj, sp_voice));
}

static inline SpVoiceObj *voice_from_speech(ISpeechVoice *iface) {
    return (SpVoiceObj *)((char *)iface - offsetof(SpVoiceObj, speech_voice));
}

static inline SpVoiceStatusObj *status_from_iface(ISpeechVoiceStatus *iface) {
    return (SpVoiceStatusObj *)((char *)iface - offsetof(SpVoiceStatusObj, status_iface));
}

// A synchronous caller owns a second reference until its wait ends. A timeout
// must never close an event that the worker or purge path may still signal.
static void release_item(SpeakItem *item) {
    if(InterlockedDecrement(&item->refs)!=0)return;
    if(item->finished)CloseHandle(item->finished);
    output_release(item->output);
    free(item->text);
    free(item);
}
static void finish_item(SpeakItem *item,HRESULT result) {
    item->result=result;
    if(item->finished)SetEvent(item->finished);
    release_item(item);
}

static void free_queue_locked(SpVoiceObj *obj) {
    SpeakItem *cur = obj->queue_head;
    while (cur) {
        SpeakItem *next = cur->next;
        finish_item(cur,S_OK);
        cur = next;
    }
    obj->queue_head = NULL;
    obj->queue_tail = NULL;
}

// Stream boundary events contain no borrowed strings or COM references.
// Keep the newest events when a client stops draining its queue.
static void stream_event_locked(SpVoiceObj *obj,ULONG stream,WORD id) {
    ULONGLONG mask=1ULL<<id;
    if(!(obj->interest & mask))return;
    if(obj->queued_interest & mask) {
        if(obj->event_count==VOICE_EVENT_CAPACITY) {
            obj->event_head=(obj->event_head+1)%VOICE_EVENT_CAPACITY;
            obj->event_count--;
        }
        SPEVENT *event=&obj->events[(obj->event_head+obj->event_count)%VOICE_EVENT_CAPACITY];
        memset(event,0,sizeof(*event));
        event->ulStreamNum=stream;
        event->eEventId=id;
        obj->event_count++;
    }
    SetEvent(obj->notify_event);
}

static WsState wait_for_chunk(SpVoiceObj *obj,SpeakItem *item,WsTicket ticket,BOOL *started) {
    ULONGLONG begin=GetTickCount64();
    for(;;) {
        if(WaitForSingleObject(obj->purge_event,0)==WAIT_OBJECT_0)return WS_CANCELLED;
        WsState state=ws_ticket_status(ticket);
        // Very short utterances can finish between two status queries.
        if(!*started && (state==WS_SPEAKING || state==WS_DONE)) {
            EnterCriticalSection(&obj->lock);
            if(!obj->shutdown && WaitForSingleObject(obj->purge_event,0)!=WAIT_OBJECT_0) {
                stream_event_locked(obj,item->stream_number,SPEI_START_INPUT_STREAM);
                *started=TRUE;
            }
            LeaveCriticalSection(&obj->lock);
        }
        if(state!=WS_QUEUED && state!=WS_SPEAKING)return state;
        EnterCriticalSection(&obj->lock);
        if(obj->paused)begin=GetTickCount64();
        LeaveCriticalSection(&obj->lock);
        if(GetTickCount64()-begin>=120000)return WS_ERROR;
        if(WaitForSingleObject(obj->purge_event,30)==WAIT_OBJECT_0)return WS_CANCELLED;
    }
}

static DWORD WINAPI voice_worker_proc(LPVOID param) {
    SpVoiceObj *obj = (SpVoiceObj *)param;
    BOOL com_ready=FALSE;

    for (;;) {
        HANDLE wait_handles[2] = { obj->work_event, obj->purge_event };
        WaitForMultipleObjects(2, wait_handles, FALSE, INFINITE);

        for (;;) {
            SpeakItem *item = NULL;

            EnterCriticalSection(&obj->lock);
            if (obj->shutdown) {
                free_queue_locked(obj);
                obj->running_state = SPRS_DONE;
                SetEvent(obj->complete_event);
                LeaveCriticalSection(&obj->lock);
                if(com_ready)CoUninitialize();
                return 0;
            }
            if (obj->paused && obj->queue_head) {
                ResetEvent(obj->purge_event);
                LeaveCriticalSection(&obj->lock);
                break;
            }
            if (!obj->queue_head) {
                obj->running_state = SPRS_DONE;
                SetEvent(obj->complete_event);
                ResetEvent(obj->purge_event);
                LeaveCriticalSection(&obj->lock);
                break;
            }
            item = obj->queue_head;
            obj->queue_head = item->next;
            if (!obj->queue_head) {
                obj->queue_tail = NULL;
            }
            obj->current_stream = item->stream_number;
            obj->running_state = SPRS_IS_SPEAKING;
            ResetEvent(obj->purge_event);
            LeaveCriticalSection(&obj->lock);

            BOOL started=FALSE;
            WsState state=WS_DONE;
            if(item->output && !com_ready)com_ready=SUCCEEDED(CoInitializeEx(NULL,COINIT_MULTITHREADED));
            size_t total=wcslen(item->text);
            for(size_t at=0;at<total;) {
                int count=(int)((total-at)>3000?3000:(total-at));
                if(at+(size_t)count<total && item->text[at+count-1]>=0xD800 && item->text[at+count-1]<=0xDBFF)count--;
                WsTicket ticket={0};
                EnterCriticalSection(&obj->lock);
                if(obj->shutdown || WaitForSingleObject(obj->purge_event,0)==WAIT_OBJECT_0) {
                    LeaveCriticalSection(&obj->lock);state=WS_CANCELLED;break;
                }
                if(item->output) {
                    if(!started) {
                        stream_event_locked(obj,item->stream_number,SPEI_START_INPUT_STREAM);
                        started=TRUE;
                    }
                    LeaveCriticalSection(&obj->lock);
                    state=com_ready?output_pcm(item->output,item->text+at,count,item->rate,item->pitch,item->volume,
                                              ws_selected_voice(item->voice_index),obj->purge_event):WS_ERROR;
                    if(state!=WS_DONE)break;
                    at+=(size_t)count;
                    continue;
                }
                WsSpeechOptions opts={item->pitch,-1,FALSE,FALSE,0,ws_selected_voice(item->voice_index),item->xml};
                BOOL sent=ws_submit_wide_ex(item->text+at,count,at==0 && item->interrupt,"sapi",
                                            obj->owner,item->rate,item->volume,&ticket,&opts);
                LeaveCriticalSection(&obj->lock);
                state=sent?wait_for_chunk(obj,item,ticket,&started):WS_ERROR;
                if(state!=WS_DONE)break;
                at+=(size_t)count;
            }
            EnterCriticalSection(&obj->lock);
            if(!item->output && state!=WS_DONE && state!=WS_CANCELLED && !obj->shutdown &&
               WaitForSingleObject(obj->purge_event,0)!=WAIT_OBJECT_0) (void)ws_cancel_owner(obj->owner);
            obj->last_hresult=(state==WS_DONE || state==WS_CANCELLED)?S_OK:E_FAIL;
            if(!obj->queue_head) {
                obj->running_state=SPRS_DONE;
                SetEvent(obj->complete_event);
            }
            if(started && !obj->shutdown)stream_event_locked(obj,item->stream_number,SPEI_END_INPUT_STREAM);
            finish_item(item,obj->last_hresult);
            LeaveCriticalSection(&obj->lock);
        }
    }
    return 0;
}

static void voice_destroy(SpVoiceObj *obj) {
    EnterCriticalSection(&obj->lock);
    obj->shutdown = TRUE;
    SetEvent(obj->purge_event);
    ws_cancel_owner(obj->owner);
    SetEvent(obj->work_event);
    LeaveCriticalSection(&obj->lock);

    if (obj->worker_thread) {

        if(WaitForSingleObject(obj->worker_thread,5000)!=WAIT_OBJECT_0)return;
        CloseHandle(obj->worker_thread);
        obj->worker_thread = NULL;
    }
    ws_release_owner(obj->owner);
    free_queue_locked(obj);
    output_release(obj->output);
    CloseHandle(obj->notify_event);
    if (obj->complete_event) CloseHandle(obj->complete_event);
    if (obj->work_event) CloseHandle(obj->work_event);
    if (obj->purge_event) CloseHandle(obj->purge_event);
    DeleteCriticalSection(&obj->lock);
    free(obj);
    dll_release();
}


typedef struct VirtualTokenObj {
    ISpeechObjectToken iface;
    volatile LONG ref_count;
    BOOL is_audio;
    int voice;
} VirtualTokenObj;

typedef struct VirtualTokensEnum {
    IEnumVARIANT iface;
    volatile LONG ref_count;
    LONG index;
    BOOL is_audio;
    LONG count;
    int indices[WS_MAX_VOICES];
} VirtualTokensEnum;

typedef struct VirtualTokensObj {
    ISpeechObjectTokens iface;
    volatile LONG ref_count;
    BOOL is_audio;
    LONG count;
    int indices[WS_MAX_VOICES];
} VirtualTokensObj;

static ISpeechObjectToken *create_virtual_token(BOOL is_audio,int index);

static const wchar_t *vtok_id_str(BOOL is_audio) {
    return is_audio
        ? L"HKEY_LOCAL_MACHINE\\SOFTWARE\\Microsoft\\Speech\\AudioOutput\\Tokens\\WinlatorAndroidAudio"
        : L"HKEY_LOCAL_MACHINE\\SOFTWARE\\Microsoft\\Speech\\Voices\\Tokens\\WinlatorAndroidTTS";
}

// Hex-encode the voice name so IDs survive changes in catalog order and
// never interpret a synthesizer-supplied name as a registry path.
static BSTR voice_id(int index) {
    const wchar_t *prefix=vtok_id_str(FALSE);
    if(!index)return SysAllocString(prefix);
    const WsGameVoice *v=ws_voice_at(index);
    if(!v)return NULL;
    wchar_t id[640];
    wcscpy(id,prefix);
    size_t at=wcslen(id);
    id[at++]=L'-';
    for(const unsigned char *c=(const unsigned char *)v->name;*c;c++) {
        id[at++]=L"0123456789abcdef"[*c>>4];
        id[at++]=L"0123456789abcdef"[*c&15];
    }
    id[at]=0;
    return SysAllocString(id);
}

static HRESULT select_voice_id(SpVoiceObj *obj,const wchar_t *id) {
    if(!id)return E_INVALIDARG;
    if(!_wcsicmp(id,vtok_id_str(FALSE))) {
        InterlockedExchange(&obj->voice_index,0);
        return S_OK;
    }
    int count=ws_voice_count();
    for(int i=1;i<count;i++) {
        BSTR candidate=voice_id(i);
        if(!candidate)return E_OUTOFMEMORY;
        BOOL equal=!_wcsicmp(id,candidate);
        SysFreeString(candidate);
        if(equal) {InterlockedExchange(&obj->voice_index,i);return S_OK;}
    }
    return E_INVALIDARG;
}

static const wchar_t *vtok_desc_str(BOOL is_audio) {
    return is_audio ? L"Winlator Android Audio" : L"Winlator Android TTS";
}

static HRESULT STDMETHODCALLTYPE vtok_QueryInterface(ISpeechObjectToken *This, REFIID riid, void **ppv) {
    if (!ppv) return E_POINTER;
    if (IsEqualIID(riid, &IID_IUnknown) || IsEqualIID(riid, &IID_IDispatch) || IsEqualIID(riid, &IID_ISpeechObjectToken)) {
        *ppv = This;
        This->lpVtbl->AddRef(This);
        return S_OK;
    }
    *ppv = NULL;
    return E_NOINTERFACE;
}

static ULONG STDMETHODCALLTYPE vtok_AddRef(ISpeechObjectToken *This) {
    return (ULONG)InterlockedIncrement(&((VirtualTokenObj *)This)->ref_count);
}

static ULONG STDMETHODCALLTYPE vtok_Release(ISpeechObjectToken *This) {
    VirtualTokenObj *obj = (VirtualTokenObj *)This;
    ULONG r = (ULONG)InterlockedDecrement(&obj->ref_count);
    if (r == 0) {
        free(obj);
        dll_release();
    }
    return r;
}

static HRESULT STDMETHODCALLTYPE vtok_GetTypeInfoCount(ISpeechObjectToken *This, UINT *pctinfo) {
    (void)This;
    return get_sapi_typeinfo_count(&IID_ISpeechObjectToken, pctinfo);
}

static HRESULT STDMETHODCALLTYPE vtok_GetTypeInfo(ISpeechObjectToken *This, UINT iTInfo, LCID lcid, ITypeInfo **ppTInfo) {
    (void)This; (void)lcid;
    if (!ppTInfo) return E_POINTER;
    *ppTInfo = NULL;
    if (iTInfo != 0) return DISP_E_BADINDEX;
    return get_sapi_typeinfo(&IID_ISpeechObjectToken, ppTInfo);
}

static HRESULT STDMETHODCALLTYPE vtok_GetIDsOfNames(ISpeechObjectToken *This, REFIID riid, LPOLESTR *rgszNames,
                                                    UINT cNames, LCID lcid, DISPID *rgDispId) {
    (void)This; (void)riid; (void)lcid;
    if (!rgszNames || !rgDispId) return E_POINTER;
    HRESULT hr = S_OK;
    for (UINT i = 0; i < cNames; i++) {
        const wchar_t *n = rgszNames[i];
        if (!n) { rgDispId[i] = DISPID_UNKNOWN; hr = DISP_E_UNKNOWNNAME; }
        else if (_wcsicmp(n, L"Id") == 0) rgDispId[i] = DISPID_SOTId;
        else if (_wcsicmp(n, L"GetDescription") == 0) rgDispId[i] = DISPID_SOTGetDescription;
        else if (_wcsicmp(n, L"GetAttribute") == 0) rgDispId[i] = DISPID_SOTGetAttribute;
        else if (_wcsicmp(n, L"MatchesAttributes") == 0) rgDispId[i] = DISPID_SOTMatchesAttributes;
        else { rgDispId[i] = DISPID_UNKNOWN; hr = DISP_E_UNKNOWNNAME; }
    }
    return hr;
}

static HRESULT STDMETHODCALLTYPE vtok_get_Id(ISpeechObjectToken *This, BSTR *ObjectId) {
    if (!ObjectId) return E_POINTER;
    VirtualTokenObj *token=(VirtualTokenObj *)This;
    *ObjectId=token->is_audio?SysAllocString(vtok_id_str(TRUE)):voice_id(token->voice);
    return *ObjectId ? S_OK : E_OUTOFMEMORY;
}

static HRESULT STDMETHODCALLTYPE vtok_get_DataKey(ISpeechObjectToken *This, ISpeechDataKey **DataKey) {
    (void)This;
    if (DataKey) *DataKey = NULL;
    return E_NOTIMPL;
}

static HRESULT STDMETHODCALLTYPE vtok_get_Category(ISpeechObjectToken *This, ISpeechObjectTokenCategory **Category) {
    (void)This;
    if (Category) *Category = NULL;
    return E_NOTIMPL;
}

static HRESULT STDMETHODCALLTYPE vtok_GetDescription(ISpeechObjectToken *This, LONG Locale, BSTR *Description) {
    (void)Locale;
    if (!Description) return E_POINTER;
    VirtualTokenObj *token=(VirtualTokenObj *)This;
    *Description=SysAllocString(token->voice?ws_voice_at(token->voice)->wide_name:vtok_desc_str(token->is_audio));
    return *Description ? S_OK : E_OUTOFMEMORY;
}

static HRESULT STDMETHODCALLTYPE vtok_SetId(ISpeechObjectToken *This, BSTR Id, BSTR CategoryID, VARIANT_BOOL CreateIfNotExist) {
    (void)CategoryID;(void)CreateIfNotExist;
    BSTR actual=NULL;
    HRESULT hr=vtok_get_Id(This,&actual);
    if(SUCCEEDED(hr) && (!Id || _wcsicmp(actual,Id)))hr=E_INVALIDARG;
    SysFreeString(actual);
    return hr;
}

static HRESULT STDMETHODCALLTYPE vtok_GetAttribute(ISpeechObjectToken *This, BSTR AttributeName, BSTR *AttributeValue) {
    if (!AttributeValue) return E_POINTER;
    VirtualTokenObj *obj = (VirtualTokenObj *)This;
    const wchar_t *val = L"";
    wchar_t language[16];
    if (AttributeName) {
        if (_wcsicmp(AttributeName, L"Name") == 0) val = obj->voice?ws_voice_at(obj->voice)->wide_name:vtok_desc_str(obj->is_audio);
        else if (_wcsicmp(AttributeName, L"Vendor") == 0) val = L"Winlator";
        else if (_wcsicmp(AttributeName,L"Language")==0 && !obj->is_audio) {
            LCID id=LocaleNameToLCID(ws_voice_at(obj->voice)->wide_language,0);
            if(id) { swprintf(language,16,L"%X",(unsigned)LANGIDFROMLCID(id));val=language; }
        }
        else if (_wcsicmp(AttributeName, L"Gender") == 0) val = L"Neutral";
        else if (_wcsicmp(AttributeName, L"Age") == 0) val = L"Adult";
    }
    *AttributeValue = SysAllocString(val);
    return *AttributeValue ? S_OK : E_OUTOFMEMORY;
}

static HRESULT STDMETHODCALLTYPE vtok_CreateInstance(ISpeechObjectToken *This, IUnknown *pUnkOuter, SpeechTokenContext ClsContext, IUnknown **Object) {
    (void)This; (void)pUnkOuter; (void)ClsContext;
    if (Object) *Object = NULL;
    return E_NOTIMPL;
}

static HRESULT STDMETHODCALLTYPE vtok_Remove(ISpeechObjectToken *This, BSTR ObjectStorageCLSID) {
    (void)This; (void)ObjectStorageCLSID;
    return E_NOTIMPL;
}

static HRESULT STDMETHODCALLTYPE vtok_GetStorageFileName(ISpeechObjectToken *This, BSTR ObjectStorageCLSID, BSTR KeyName, BSTR FileName, SpeechTokenShellFolder Folder, BSTR *FilePath) {
    (void)This; (void)ObjectStorageCLSID; (void)KeyName; (void)FileName; (void)Folder;
    if (FilePath) *FilePath = NULL;
    return E_NOTIMPL;
}

static HRESULT STDMETHODCALLTYPE vtok_RemoveStorageFileName(ISpeechObjectToken *This, BSTR ObjectStorageCLSID, BSTR KeyName, VARIANT_BOOL DeleteFile) {
    (void)This; (void)ObjectStorageCLSID; (void)KeyName; (void)DeleteFile;
    return E_NOTIMPL;
}

static HRESULT STDMETHODCALLTYPE vtok_IsUISupported(ISpeechObjectToken *This, const BSTR TypeOfUI, const VARIANT *ExtraData, IUnknown *Object, VARIANT_BOOL *Supported) {
    (void)This; (void)TypeOfUI; (void)ExtraData; (void)Object;
    if (!Supported) return E_POINTER;
    *Supported = VARIANT_FALSE;
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE vtok_DisplayUI(ISpeechObjectToken *This, LONG hWnd, BSTR Title, const BSTR TypeOfUI, const VARIANT *ExtraData, IUnknown *Object) {
    (void)This; (void)hWnd; (void)Title; (void)TypeOfUI; (void)ExtraData; (void)Object;
    return E_NOTIMPL;
}

static HRESULT STDMETHODCALLTYPE vtok_MatchesAttributes(ISpeechObjectToken *This, BSTR Attributes, VARIANT_BOOL *Matches) {
    if(!Matches)return E_POINTER;
    *Matches=VARIANT_TRUE;
    if(!Attributes || !Attributes[0])return S_OK;
    wchar_t *copy=dup_wide(Attributes);
    if(!copy)return E_OUTOFMEMORY;
    HRESULT hr=S_OK;
    for(wchar_t *key=copy;key && *key;) {
        wchar_t *next=wcschr(key,L';');
        if(next)*next++=0;
        while(iswspace(*key))key++;
        wchar_t *value=wcschr(key,L'=');
        BOOL negate=value && value>key && value[-1]==L'!';
        if(negate)value[-1]=0;
        if(value) {
            *value++=0;
            while(iswspace(*value))value++;
            size_t n=wcslen(value);
            while(n && iswspace(value[n-1]))value[--n]=0;
        }
        size_t n=wcslen(key);
        while(n && iswspace(key[n-1]))key[--n]=0;
        if(n) {
            BSTR actual=NULL;
            hr=vtok_GetAttribute(This,key,&actual);
            if(FAILED(hr))break;
            BOOL equal=actual && *actual && (!value || !_wcsicmp(value,actual));
            if(!equal && value && *value && actual && *actual && !_wcsicmp(key,L"Language")) {
                wchar_t *tail=NULL;
                unsigned long language=wcstoul(value,&tail,16);
                equal=tail!=value && !*tail && language==wcstoul(actual,NULL,16);
            }
            SysFreeString(actual);
            if(equal==negate) { *Matches=VARIANT_FALSE;break; }
        }
        key=next;
    }
    free(copy);
    return hr;
}

static HRESULT STDMETHODCALLTYPE vtok_Invoke(ISpeechObjectToken *This, DISPID dispIdMember, REFIID riid, LCID lcid,
                                             WORD wFlags, DISPPARAMS *pDispParams, VARIANT *pVarResult,
                                             EXCEPINFO *pExcepInfo, UINT *puArgErr) {
    (void)riid; (void)lcid; (void)pExcepInfo; (void)puArgErr;
    UINT cArgs = pDispParams ? pDispParams->cArgs : 0;
    if (pVarResult) VariantInit(pVarResult);
    switch (dispIdMember) {
        case DISPID_SOTId: {
            if (!(wFlags & DISPATCH_PROPERTYGET)) return DISP_E_MEMBERNOTFOUND;
            BSTR b = NULL;
            HRESULT hr = vtok_get_Id(This, &b);
            if (SUCCEEDED(hr) && pVarResult) { pVarResult->vt = VT_BSTR; pVarResult->bstrVal = b; }
            else if (b) SysFreeString(b);
            return hr;
        }
        case DISPID_SOTGetDescription: {
            if (!(wFlags & DISPATCH_METHOD)) return DISP_E_MEMBERNOTFOUND;
            BSTR b = NULL;
            HRESULT hr = vtok_GetDescription(This, 0, &b);
            if (SUCCEEDED(hr) && pVarResult) { pVarResult->vt = VT_BSTR; pVarResult->bstrVal = b; }
            else if (b) SysFreeString(b);
            return hr;
        }
        case DISPID_SOTGetAttribute: {
            if (!(wFlags & DISPATCH_METHOD)) return DISP_E_MEMBERNOTFOUND;
            BSTR attr = NULL;
            VARIANT v;
            VariantInit(&v);
            if (cArgs >= 1 && SUCCEEDED(VariantChangeType(&v, &pDispParams->rgvarg[cArgs - 1], 0, VT_BSTR))) {
                attr = v.bstrVal;
            }
            BSTR b = NULL;
            HRESULT hr = vtok_GetAttribute(This, attr, &b);
            VariantClear(&v);
            if (SUCCEEDED(hr) && pVarResult) { pVarResult->vt = VT_BSTR; pVarResult->bstrVal = b; }
            else if (b) SysFreeString(b);
            return hr;
        }
        case DISPID_SOTMatchesAttributes: {
            if (!(wFlags & DISPATCH_METHOD)) return DISP_E_MEMBERNOTFOUND;
            if(cArgs!=1)return DISP_E_BADPARAMCOUNT;
            VARIANT attrs;
            VariantInit(&attrs);
            HRESULT hr=VariantChangeType(&attrs,&pDispParams->rgvarg[0],0,VT_BSTR);
            VARIANT_BOOL m=VARIANT_FALSE;
            if(SUCCEEDED(hr))hr=vtok_MatchesAttributes(This,attrs.bstrVal,&m);
            VariantClear(&attrs);
            if (SUCCEEDED(hr) && pVarResult) { pVarResult->vt = VT_BOOL; pVarResult->boolVal = m; }
            return hr;
        }
        default:
            return DISP_E_MEMBERNOTFOUND;
    }
}

static ISpeechObjectTokenVtbl g_vtok_vtbl = {
    vtok_QueryInterface, vtok_AddRef, vtok_Release,
    vtok_GetTypeInfoCount, vtok_GetTypeInfo, vtok_GetIDsOfNames, vtok_Invoke,
    vtok_get_Id, vtok_get_DataKey, vtok_get_Category, vtok_GetDescription,
    vtok_SetId, vtok_GetAttribute, vtok_CreateInstance, vtok_Remove,
    vtok_GetStorageFileName, vtok_RemoveStorageFileName, vtok_IsUISupported,
    vtok_DisplayUI, vtok_MatchesAttributes
};

static ISpeechObjectToken *create_virtual_token(BOOL is_audio,int index) {
    VirtualTokenObj *obj = (VirtualTokenObj *)calloc(1, sizeof(VirtualTokenObj));
    if (!obj) return NULL;
    obj->iface.lpVtbl = &g_vtok_vtbl;
    obj->ref_count = 1;
    obj->is_audio = is_audio;
    obj->voice=index;
    dll_add_ref();
    return &obj->iface;
}

static HRESULT STDMETHODCALLTYPE venum_QueryInterface(IEnumVARIANT *This, REFIID riid, void **ppv) {
    if (!ppv) return E_POINTER;
    if (IsEqualIID(riid, &IID_IUnknown) || IsEqualIID(riid, &IID_IEnumVARIANT)) {
        *ppv = This;
        This->lpVtbl->AddRef(This);
        return S_OK;
    }
    *ppv = NULL;
    return E_NOINTERFACE;
}

static ULONG STDMETHODCALLTYPE venum_AddRef(IEnumVARIANT *This) {
    return (ULONG)InterlockedIncrement(&((VirtualTokensEnum *)This)->ref_count);
}

static ULONG STDMETHODCALLTYPE venum_Release(IEnumVARIANT *This) {
    VirtualTokensEnum *e = (VirtualTokensEnum *)This;
    ULONG r = (ULONG)InterlockedDecrement(&e->ref_count);
    if (r == 0) {
        free(e);
        dll_release();
    }
    return r;
}

static HRESULT STDMETHODCALLTYPE venum_Next(IEnumVARIANT *This, ULONG celt, VARIANT *rgVar, ULONG *pCeltFetched) {
    VirtualTokensEnum *e = (VirtualTokensEnum *)This;
    if (!rgVar) return E_POINTER;
    ULONG fetched = 0;
    if(!pCeltFetched && celt>1)return E_POINTER;
    while(fetched<celt && e->index<e->count) {
        ISpeechObjectToken *tok=create_virtual_token(e->is_audio,e->indices[e->index]);
        if(!tok) {
            e->index-=(LONG)fetched;
            while(fetched)VariantClear(&rgVar[--fetched]);
            if(pCeltFetched)*pCeltFetched=0;
            return E_OUTOFMEMORY;
        }
        VariantInit(&rgVar[fetched]);
        rgVar[fetched].vt=VT_DISPATCH;
        rgVar[fetched++].pdispVal=(IDispatch *)tok;
        e->index++;
    }
    if(pCeltFetched)*pCeltFetched=fetched;
    return fetched==celt?S_OK:S_FALSE;
}

static HRESULT STDMETHODCALLTYPE venum_Skip(IEnumVARIANT *This,ULONG celt) {
    VirtualTokensEnum *e=(VirtualTokensEnum *)This;
    if(celt>(ULONG)(e->count-e->index)) {e->index=e->count;return S_FALSE;}
    e->index+=(LONG)celt;
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE venum_Reset(IEnumVARIANT *This) {
    ((VirtualTokensEnum *)This)->index = 0;
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE venum_Clone(IEnumVARIANT *This, IEnumVARIANT **ppEnum) {
    VirtualTokensEnum *e = (VirtualTokensEnum *)This;
    if (!ppEnum) return E_POINTER;
    VirtualTokensEnum *c = (VirtualTokensEnum *)calloc(1, sizeof(VirtualTokensEnum));
    if (!c) { *ppEnum = NULL; return E_OUTOFMEMORY; }
    c->iface.lpVtbl = e->iface.lpVtbl;
    c->ref_count = 1;
    c->index = e->index;
    c->is_audio = e->is_audio;
    c->count=e->count;
    memcpy(c->indices,e->indices,sizeof(c->indices));
    dll_add_ref();
    *ppEnum = &c->iface;
    return S_OK;
}

static IEnumVARIANTVtbl g_venum_vtbl = {
    venum_QueryInterface, venum_AddRef, venum_Release,
    venum_Next, venum_Skip, venum_Reset, venum_Clone
};

static HRESULT STDMETHODCALLTYPE vtoks_QueryInterface(ISpeechObjectTokens *This, REFIID riid, void **ppv) {
    if (!ppv) return E_POINTER;
    if (IsEqualIID(riid, &IID_IUnknown) || IsEqualIID(riid, &IID_IDispatch) || IsEqualIID(riid, &IID_ISpeechObjectTokens)) {
        *ppv = This;
        This->lpVtbl->AddRef(This);
        return S_OK;
    }
    *ppv = NULL;
    return E_NOINTERFACE;
}

static ULONG STDMETHODCALLTYPE vtoks_AddRef(ISpeechObjectTokens *This) {
    return (ULONG)InterlockedIncrement(&((VirtualTokensObj *)This)->ref_count);
}

static ULONG STDMETHODCALLTYPE vtoks_Release(ISpeechObjectTokens *This) {
    VirtualTokensObj *obj = (VirtualTokensObj *)This;
    ULONG r = (ULONG)InterlockedDecrement(&obj->ref_count);
    if (r == 0) {
        free(obj);
        dll_release();
    }
    return r;
}

static HRESULT STDMETHODCALLTYPE vtoks_GetTypeInfoCount(ISpeechObjectTokens *This, UINT *pctinfo) {
    (void)This;
    return get_sapi_typeinfo_count(&IID_ISpeechObjectTokens, pctinfo);
}

static HRESULT STDMETHODCALLTYPE vtoks_GetTypeInfo(ISpeechObjectTokens *This, UINT iTInfo, LCID lcid, ITypeInfo **ppTInfo) {
    (void)This; (void)lcid;
    if (!ppTInfo) return E_POINTER;
    *ppTInfo = NULL;
    if (iTInfo != 0) return DISP_E_BADINDEX;
    return get_sapi_typeinfo(&IID_ISpeechObjectTokens, ppTInfo);
}

static HRESULT STDMETHODCALLTYPE vtoks_GetIDsOfNames(ISpeechObjectTokens *This, REFIID riid, LPOLESTR *rgszNames,
                                                     UINT cNames, LCID lcid, DISPID *rgDispId) {
    (void)This; (void)riid; (void)lcid;
    if (!rgszNames || !rgDispId) return E_POINTER;
    HRESULT hr = S_OK;
    for (UINT i = 0; i < cNames; i++) {
        const wchar_t *n = rgszNames[i];
        if (!n) { rgDispId[i] = DISPID_UNKNOWN; hr = DISP_E_UNKNOWNNAME; }
        else if (_wcsicmp(n, L"Count") == 0) rgDispId[i] = DISPID_SOTsCount;
        else if (_wcsicmp(n, L"Item") == 0) rgDispId[i] = DISPID_SOTsItem;
        else if (_wcsicmp(n, L"_NewEnum") == 0) rgDispId[i] = DISPID_SOTs_NewEnum;
        else { rgDispId[i] = DISPID_UNKNOWN; hr = DISP_E_UNKNOWNNAME; }
    }
    return hr;
}

static HRESULT STDMETHODCALLTYPE vtoks_get_Count(ISpeechObjectTokens *This, LONG *Count) {
    (void)This;
    if (!Count) return E_POINTER;
    *Count = ((VirtualTokensObj *)This)->count;
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE vtoks_Item(ISpeechObjectTokens *This, LONG Index, ISpeechObjectToken **Token) {
    if (!Token) return E_POINTER;
    VirtualTokensObj *list=(VirtualTokensObj *)This;
    if(Index<0 || Index>=list->count) {
        *Token = NULL;
        return E_INVALIDARG;
    }
    *Token = create_virtual_token(list->is_audio,list->indices[Index]);
    return *Token ? S_OK : E_OUTOFMEMORY;
}

static HRESULT STDMETHODCALLTYPE vtoks_get__NewEnum(ISpeechObjectTokens *This, IUnknown **ppEnumVARIANT) {
    if (!ppEnumVARIANT) return E_POINTER;
    VirtualTokensEnum *e = (VirtualTokensEnum *)calloc(1, sizeof(VirtualTokensEnum));
    if (!e) { *ppEnumVARIANT = NULL; return E_OUTOFMEMORY; }
    e->iface.lpVtbl = &g_venum_vtbl;
    e->ref_count = 1;
    e->index = 0;
    VirtualTokensObj *list=(VirtualTokensObj *)This;
    e->is_audio=list->is_audio;
    e->count=list->count;
    memcpy(e->indices,list->indices,sizeof(e->indices));
    dll_add_ref();
    *ppEnumVARIANT = (IUnknown *)&e->iface;
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE vtoks_Invoke(ISpeechObjectTokens *This, DISPID dispIdMember, REFIID riid, LCID lcid,
                                              WORD wFlags, DISPPARAMS *pDispParams, VARIANT *pVarResult,
                                              EXCEPINFO *pExcepInfo, UINT *puArgErr) {
    (void)riid; (void)lcid; (void)pExcepInfo; (void)puArgErr;
    UINT cArgs = pDispParams ? pDispParams->cArgs : 0;
    if (pVarResult) VariantInit(pVarResult);
    switch (dispIdMember) {
        case DISPID_SOTsCount: {
            if (!(wFlags & DISPATCH_PROPERTYGET)) return DISP_E_MEMBERNOTFOUND;
            if (pVarResult) { pVarResult->vt = VT_I4; pVarResult->lVal = ((VirtualTokensObj *)This)->count; }
            return S_OK;
        }
        case DISPID_SOTsItem: {
            if (!(wFlags & DISPATCH_METHOD)) return DISP_E_MEMBERNOTFOUND;
            LONG idx = 0;
            if (cArgs >= 1) {
                VARIANT v;
                VariantInit(&v);
                if (SUCCEEDED(VariantChangeType(&v, &pDispParams->rgvarg[cArgs - 1], 0, VT_I4))) idx = v.lVal;
                VariantClear(&v);
            }
            ISpeechObjectToken *tok = NULL;
            HRESULT hr = vtoks_Item(This, idx, &tok);
            if (SUCCEEDED(hr) && pVarResult) {
                pVarResult->vt = VT_DISPATCH;
                pVarResult->pdispVal = (IDispatch *)tok;
            } else if (tok) {
                tok->lpVtbl->Release(tok);
            }
            return hr;
        }
        case DISPID_SOTs_NewEnum: {
            if (!(wFlags & (DISPATCH_PROPERTYGET | DISPATCH_METHOD))) return DISP_E_MEMBERNOTFOUND;
            IUnknown *unk = NULL;
            HRESULT hr = vtoks_get__NewEnum(This, &unk);
            if (SUCCEEDED(hr) && pVarResult) {
                pVarResult->vt = VT_UNKNOWN;
                pVarResult->punkVal = unk;
            } else if (unk) {
                unk->lpVtbl->Release(unk);
            }
            return hr;
        }
        default:
            return DISP_E_MEMBERNOTFOUND;
    }
}

static ISpeechObjectTokensVtbl g_vtoks_vtbl = {
    vtoks_QueryInterface, vtoks_AddRef, vtoks_Release,
    vtoks_GetTypeInfoCount, vtoks_GetTypeInfo, vtoks_GetIDsOfNames, vtoks_Invoke,
    vtoks_get_Count, vtoks_Item, vtoks_get__NewEnum
};

static ISpeechObjectTokens *create_virtual_tokens(BOOL is_audio,BSTR required,BSTR optional) {
    VirtualTokensObj *obj = (VirtualTokensObj *)calloc(1, sizeof(VirtualTokensObj));
    if (!obj) return NULL;
    obj->iface.lpVtbl = &g_vtoks_vtbl;
    obj->ref_count = 1;
    obj->is_audio = is_audio;
    int count=is_audio?1:ws_voice_count();
    int preferred=0;
    for(int i=0;i<count;i++) {
        VirtualTokenObj token={0};
        token.voice=i;
        token.is_audio=is_audio;
        VARIANT_BOOL matches=VARIANT_FALSE;
        if(FAILED(vtok_MatchesAttributes(&token.iface,required,&matches))) {free(obj);return NULL;}
        if(!matches)continue;
        if(optional && *optional && SUCCEEDED(vtok_MatchesAttributes(&token.iface,optional,&matches)) && matches) {
            memmove(obj->indices+preferred+1,obj->indices+preferred,(obj->count-preferred)*sizeof(int));
            obj->indices[preferred++]=i;
        } else obj->indices[obj->count]=i;
        obj->count++;
    }
    dll_add_ref();
    return &obj->iface;
}

static HRESULT STDMETHODCALLTYPE status_QueryInterface(ISpeechVoiceStatus *This, REFIID riid, void **ppv) {
    if (!ppv) return E_POINTER;
    *ppv = NULL;
    if (IsEqualIID(riid, &IID_IUnknown) ||
        IsEqualIID(riid, &IID_IDispatch) ||
        IsEqualIID(riid, &IID_ISpeechVoiceStatus)) {
        *ppv = This;
        This->lpVtbl->AddRef(This);
        return S_OK;
    }
    return E_NOINTERFACE;
}

static ULONG STDMETHODCALLTYPE status_AddRef(ISpeechVoiceStatus *This) {
    SpVoiceStatusObj *st = status_from_iface(This);
    return (ULONG)InterlockedIncrement(&st->ref_count);
}

static ULONG STDMETHODCALLTYPE status_Release(ISpeechVoiceStatus *This) {
    SpVoiceStatusObj *st = status_from_iface(This);
    ULONG r = (ULONG)InterlockedDecrement(&st->ref_count);
    if (r == 0) {
        free(st);
        dll_release();
    }
    return r;
}

static HRESULT STDMETHODCALLTYPE status_GetTypeInfoCount(ISpeechVoiceStatus *This, UINT *pctinfo) {
    (void)This;
    return get_sapi_typeinfo_count(&IID_ISpeechVoiceStatus, pctinfo);
}

static HRESULT STDMETHODCALLTYPE status_GetTypeInfo(ISpeechVoiceStatus *This, UINT iTInfo, LCID lcid, ITypeInfo **ppTInfo) {
    (void)This; (void)lcid;
    if (!ppTInfo) return E_POINTER;
    *ppTInfo = NULL;
    if (iTInfo != 0) return DISP_E_BADINDEX;
    return get_sapi_typeinfo(&IID_ISpeechVoiceStatus, ppTInfo);
}

static HRESULT STDMETHODCALLTYPE status_GetIDsOfNames(ISpeechVoiceStatus *This, REFIID riid, LPOLESTR *rgszNames,
                                                      UINT cNames, LCID lcid, DISPID *rgDispId) {
    (void)This; (void)riid; (void)lcid;
    if (!rgszNames || !rgDispId) return E_POINTER;
    HRESULT hr = S_OK;
    for (UINT i = 0; i < cNames; i++) {
        const wchar_t *name = rgszNames[i];
        if (!name) {
            rgDispId[i] = DISPID_UNKNOWN;
            hr = DISP_E_UNKNOWNNAME;
        } else if (_wcsicmp(name, L"CurrentStreamNumber") == 0) {
            rgDispId[i] = DISPID_SVSCurrentStreamNumber;
        } else if (_wcsicmp(name, L"LastStreamNumberQueued") == 0) {
            rgDispId[i] = DISPID_SVSLastStreamNumberQueued;
        } else if (_wcsicmp(name, L"LastHResult") == 0) {
            rgDispId[i] = DISPID_SVSLastResult;
        } else if (_wcsicmp(name, L"RunningState") == 0) {
            rgDispId[i] = DISPID_SVSRunningState;
        } else if (_wcsicmp(name, L"InputWordPosition") == 0) {
            rgDispId[i] = DISPID_SVSInputWordPosition;
        } else if (_wcsicmp(name, L"InputWordLength") == 0) {
            rgDispId[i] = DISPID_SVSInputWordLength;
        } else if (_wcsicmp(name, L"InputSentencePosition") == 0) {
            rgDispId[i] = DISPID_SVSInputSentencePosition;
        } else if (_wcsicmp(name, L"InputSentenceLength") == 0) {
            rgDispId[i] = DISPID_SVSInputSentenceLength;
        } else if (_wcsicmp(name, L"LastBookmark") == 0) {
            rgDispId[i] = DISPID_SVSLastBookmark;
        } else if (_wcsicmp(name, L"LastBookmarkId") == 0) {
            rgDispId[i] = DISPID_SVSLastBookmarkId;
        } else if (_wcsicmp(name, L"PhonemeId") == 0) {
            rgDispId[i] = DISPID_SVSPhonemeId;
        } else if (_wcsicmp(name, L"VisemeId") == 0) {
            rgDispId[i] = DISPID_SVSVisemeId;
        } else {
            rgDispId[i] = DISPID_UNKNOWN;
            hr = DISP_E_UNKNOWNNAME;
        }
    }
    return hr;
}

static HRESULT STDMETHODCALLTYPE status_Invoke(ISpeechVoiceStatus *This, DISPID dispIdMember, REFIID riid,
                                               LCID lcid, WORD wFlags, DISPPARAMS *pDispParams,
                                               VARIANT *pVarResult, EXCEPINFO *pExcepInfo, UINT *puArgErr) {
    (void)riid; (void)lcid; (void)pDispParams; (void)pExcepInfo; (void)puArgErr;
    SpVoiceStatusObj *st = status_from_iface(This);
    if (!(wFlags & DISPATCH_PROPERTYGET)) {
        return DISP_E_MEMBERNOTFOUND;
    }
    if (!pVarResult) return S_OK;
    VariantInit(pVarResult);

    switch (dispIdMember) {
        case DISPID_SVSCurrentStreamNumber:
            pVarResult->vt = VT_I4;
            pVarResult->lVal = st->current_stream;
            return S_OK;
        case DISPID_SVSLastStreamNumberQueued:
            pVarResult->vt = VT_I4;
            pVarResult->lVal = st->last_stream_queued;
            return S_OK;
        case DISPID_SVSLastResult:
            pVarResult->vt = VT_I4;
            pVarResult->lVal = st->last_hresult;
            return S_OK;
        case DISPID_SVSRunningState:
            pVarResult->vt = VT_I4;
            pVarResult->lVal = (LONG)st->running_state;
            return S_OK;
        case DISPID_SVSInputWordPosition:
        case DISPID_SVSInputWordLength:
        case DISPID_SVSInputSentencePosition:
        case DISPID_SVSInputSentenceLength:
        case DISPID_SVSLastBookmarkId:
            pVarResult->vt = VT_I4;
            pVarResult->lVal = 0;
            return S_OK;
        case DISPID_SVSLastBookmark:
            pVarResult->vt = VT_BSTR;
            pVarResult->bstrVal = SysAllocString(L"");
            return S_OK;
        case DISPID_SVSPhonemeId:
        case DISPID_SVSVisemeId:
            pVarResult->vt = VT_I2;
            pVarResult->iVal = 0;
            return S_OK;
        default:
            return DISP_E_MEMBERNOTFOUND;
    }
}

static HRESULT STDMETHODCALLTYPE status_get_CurrentStreamNumber(ISpeechVoiceStatus *This, LONG *StreamNumber) {
    if (!StreamNumber) return E_POINTER;
    *StreamNumber = status_from_iface(This)->current_stream;
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE status_get_LastStreamNumberQueued(ISpeechVoiceStatus *This, LONG *StreamNumber) {
    if (!StreamNumber) return E_POINTER;
    *StreamNumber = status_from_iface(This)->last_stream_queued;
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE status_get_LastHResult(ISpeechVoiceStatus *This, LONG *HResult) {
    if (!HResult) return E_POINTER;
    *HResult = status_from_iface(This)->last_hresult;
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE status_get_RunningState(ISpeechVoiceStatus *This, SpeechRunState *State) {
    if (!State) return E_POINTER;
    *State = status_from_iface(This)->running_state;
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE status_get_InputWordPosition(ISpeechVoiceStatus *This, LONG *Position) {
    (void)This;
    if (!Position) return E_POINTER;
    *Position = 0;
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE status_get_InputWordLength(ISpeechVoiceStatus *This, LONG *Length) {
    (void)This;
    if (!Length) return E_POINTER;
    *Length = 0;
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE status_get_InputSentencePosition(ISpeechVoiceStatus *This, LONG *Position) {
    (void)This;
    if (!Position) return E_POINTER;
    *Position = 0;
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE status_get_InputSentenceLength(ISpeechVoiceStatus *This, LONG *Length) {
    (void)This;
    if (!Length) return E_POINTER;
    *Length = 0;
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE status_get_LastBookmark(ISpeechVoiceStatus *This, BSTR *Bookmark) {
    (void)This;
    if (!Bookmark) return E_POINTER;
    *Bookmark = SysAllocString(L"");
    return *Bookmark ? S_OK : E_OUTOFMEMORY;
}

static HRESULT STDMETHODCALLTYPE status_get_LastBookmarkId(ISpeechVoiceStatus *This, LONG *BookmarkId) {
    (void)This;
    if (!BookmarkId) return E_POINTER;
    *BookmarkId = 0;
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE status_get_PhonemeId(ISpeechVoiceStatus *This, short *PhonemeId) {
    (void)This;
    if (!PhonemeId) return E_POINTER;
    *PhonemeId = 0;
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE status_get_VisemeId(ISpeechVoiceStatus *This, short *VisemeId) {
    (void)This;
    if (!VisemeId) return E_POINTER;
    *VisemeId = 0;
    return S_OK;
}

static ISpeechVoiceStatusVtbl g_status_vtbl = {
    status_QueryInterface,
    status_AddRef,
    status_Release,
    status_GetTypeInfoCount,
    status_GetTypeInfo,
    status_GetIDsOfNames,
    status_Invoke,
    status_get_CurrentStreamNumber,
    status_get_LastStreamNumberQueued,
    status_get_LastHResult,
    status_get_RunningState,
    status_get_InputWordPosition,
    status_get_InputWordLength,
    status_get_InputSentencePosition,
    status_get_InputSentenceLength,
    status_get_LastBookmark,
    status_get_LastBookmarkId,
    status_get_PhonemeId,
    status_get_VisemeId
};

static ISpeechVoiceStatus *create_status_snapshot(SpVoiceObj *obj) {
    SpVoiceStatusObj *st = (SpVoiceStatusObj *)calloc(1, sizeof(SpVoiceStatusObj));
    if (!st) return NULL;
    st->status_iface.lpVtbl = &g_status_vtbl;
    st->ref_count = 1;
    dll_add_ref();

    EnterCriticalSection(&obj->lock);
    st->current_stream = (LONG)obj->current_stream;
    st->last_stream_queued = (LONG)obj->last_stream_queued;
    st->last_hresult = (LONG)obj->last_hresult;
    st->running_state = (SpeechRunState)obj->running_state;
    LeaveCriticalSection(&obj->lock);

    return &st->status_iface;
}

static HRESULT voice_query_interface_impl(SpVoiceObj *obj, REFIID riid, void **ppv) {
    if (!ppv) return E_POINTER;
    *ppv = NULL;
    if (IsEqualIID(riid, &IID_IUnknown) || IsEqualIID(riid, &IID_ISpVoice) ||
        IsEqualIID(riid, &IID_ISpEventSource) || IsEqualIID(riid, &IID_ISpNotifySource)) {
        *ppv = &obj->sp_voice;
        InterlockedIncrement(&obj->ref_count);
        return S_OK;
    }
    if (IsEqualIID(riid, &IID_IDispatch) || IsEqualIID(riid, &IID_ISpeechVoice)) {
        *ppv = &obj->speech_voice;
        InterlockedIncrement(&obj->ref_count);
        return S_OK;
    }
    return E_NOINTERFACE;
}

static HRESULT STDMETHODCALLTYPE sp_QueryInterface(ISpVoice *This, REFIID riid, void **ppv) {
    return voice_query_interface_impl(voice_from_sp(This), riid, ppv);
}

static ULONG STDMETHODCALLTYPE sp_AddRef(ISpVoice *This) {
    return (ULONG)InterlockedIncrement(&voice_from_sp(This)->ref_count);
}

static ULONG STDMETHODCALLTYPE sp_Release(ISpVoice *This) {
    SpVoiceObj *obj = voice_from_sp(This);
    ULONG r = (ULONG)InterlockedDecrement(&obj->ref_count);
    if (r == 0) {
        voice_destroy(obj);
    }
    return r;
}

static HRESULT STDMETHODCALLTYPE sp_SetNotifySink(ISpVoice *This, ISpNotifySink *pNotifySink) {
    (void)This; (void)pNotifySink;
    return E_NOTIMPL;
}

static HRESULT STDMETHODCALLTYPE sp_SetNotifyWindowMessage(ISpVoice *This, HWND hWnd, UINT Msg, WPARAM wParam, LPARAM lParam) {
    (void)This; (void)hWnd; (void)Msg; (void)wParam; (void)lParam;
    return E_NOTIMPL;
}

static HRESULT STDMETHODCALLTYPE sp_SetNotifyCallbackFunction(ISpVoice *This, SPNOTIFYCALLBACK *pfnCallback, WPARAM wParam, LPARAM lParam) {
    (void)This; (void)pfnCallback; (void)wParam; (void)lParam;
    return E_NOTIMPL;
}

static HRESULT STDMETHODCALLTYPE sp_SetNotifyCallbackInterface(ISpVoice *This, ISpNotifyCallback *pSpCallback, WPARAM wParam, LPARAM lParam) {
    (void)This; (void)pSpCallback; (void)wParam; (void)lParam;
    return E_NOTIMPL;
}

static HRESULT STDMETHODCALLTYPE sp_SetNotifyWin32Event(ISpVoice *This) {
    return voice_from_sp(This)->notify_event?S_OK:E_FAIL;
}

static HRESULT STDMETHODCALLTYPE sp_WaitForNotifyEvent(ISpVoice *This, DWORD dwMilliseconds) {
    DWORD result=WaitForSingleObject(voice_from_sp(This)->notify_event,dwMilliseconds);
    return result==WAIT_OBJECT_0?S_OK:(result==WAIT_TIMEOUT?S_FALSE:E_FAIL);
}

static HANDLE STDMETHODCALLTYPE sp_GetNotifyEventHandle(ISpVoice *This) {
    return voice_from_sp(This)->notify_event;
}

static HRESULT STDMETHODCALLTYPE sp_SetInterest(ISpVoice *This, ULONGLONG interest, ULONGLONG queued) {
    if(queued & ~interest)return E_INVALIDARG;
    SpVoiceObj *obj=voice_from_sp(This);
    EnterCriticalSection(&obj->lock);
    obj->interest=interest & VOICE_EVENT_MASK;
    obj->queued_interest=queued & VOICE_EVENT_MASK;
    LeaveCriticalSection(&obj->lock);
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE sp_GetEvents(ISpVoice *This, ULONG count, SPEVENT *events, ULONG *fetched) {
    if(fetched)*fetched=0;
    if(count && !events)return E_POINTER;
    SpVoiceObj *obj=voice_from_sp(This);
    EnterCriticalSection(&obj->lock);
    ULONG n=0;
    while(n<count && obj->event_count) {
        events[n++]=obj->events[obj->event_head];
        obj->event_head=(obj->event_head+1)%VOICE_EVENT_CAPACITY;
        obj->event_count--;
    }
    if(obj->event_count)SetEvent(obj->notify_event);
    else if(n)ResetEvent(obj->notify_event);
    LeaveCriticalSection(&obj->lock);
    if(fetched)*fetched=n;
    return n==count?S_OK:S_FALSE;
}

static HRESULT STDMETHODCALLTYPE sp_GetInfo(ISpVoice *This, SPEVENTSOURCEINFO *info) {
    if(!info)return E_POINTER;
    SpVoiceObj *obj=voice_from_sp(This);
    EnterCriticalSection(&obj->lock);
    info->ullEventInterest=obj->interest;
    info->ullQueuedInterest=obj->queued_interest;
    info->ulCount=obj->event_count;
    LeaveCriticalSection(&obj->lock);
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE sp_SetOutput(ISpVoice *This, IUnknown *pUnkOutput, WINBOOL fAllowFormatChanges) {
    (void)fAllowFormatChanges; // Preserve the format supplied by the game.
    if(pUnkOutput) {
        ISpObjectToken *audio=NULL;
        if(SUCCEEDED(pUnkOutput->lpVtbl->QueryInterface(pUnkOutput,&IID_ISpObjectToken,(void **)&audio))) {
            LPWSTR id=NULL;
            HRESULT hr=audio->lpVtbl->GetId(audio,&id);
            BOOL match=SUCCEEDED(hr) && id && !_wcsicmp(id,vtok_id_str(TRUE));
            CoTaskMemFree(id);
            audio->lpVtbl->Release(audio);
            if(!match)return E_INVALIDARG;
            pUnkOutput=NULL;
        }
    }
    SpVoiceObj *obj=voice_from_sp(This);
    SapiOutput *next=NULL;
    HRESULT hr=output_create(pUnkOutput,&next);
    if(FAILED(hr))return hr;
    EnterCriticalSection(&obj->lock);
    SapiOutput *old=obj->output;
    obj->output=next;
    obj->allow_format_change=TRUE;
    LeaveCriticalSection(&obj->lock);
    output_release(old);
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE sp_GetOutputObjectToken(ISpVoice *This, ISpObjectToken **token) {
    if(!token)return E_POINTER;
    *token=NULL;
    SpVoiceObj *obj=voice_from_sp(This);
    EnterCriticalSection(&obj->lock);
    BOOL custom=obj->output!=NULL;
    LeaveCriticalSection(&obj->lock);
    if(custom)return S_FALSE;
    HRESULT hr=CoCreateInstance(&CLSID_SpObjectToken,NULL,CLSCTX_INPROC_SERVER,&IID_ISpObjectToken,(void **)token);
    if(FAILED(hr))return hr;
    hr=(*token)->lpVtbl->SetId(*token,NULL,vtok_id_str(TRUE),TRUE);
    if(FAILED(hr)) { (*token)->lpVtbl->Release(*token); *token=NULL; }
    return hr;
}

static HRESULT get_output(SpVoiceObj *obj,REFIID iid,void **result) {
    if(!result)return E_POINTER;
    EnterCriticalSection(&obj->lock);
    SapiOutput *out=obj->output;
    if(out)InterlockedIncrement(&out->refs);
    LeaveCriticalSection(&obj->lock);
    HRESULT hr=output_query(out,iid,result);
    output_release(out);
    return hr;
}

static HRESULT STDMETHODCALLTYPE sp_GetOutputStream(ISpVoice *This, ISpStreamFormat **ppStream) {
    HRESULT hr=get_output(voice_from_sp(This),&IID_ISpStreamFormat,(void **)ppStream);
    if(hr==S_FALSE)return game_memory_create(&IID_ISpStreamFormat,(void **)ppStream);
    return hr;
}

static HRESULT STDMETHODCALLTYPE sp_Pause(ISpVoice *This) {
    SpVoiceObj *obj = voice_from_sp(This);
    EnterCriticalSection(&obj->lock);
    BOOL ok=obj->paused || obj->running_state!=SPRS_IS_SPEAKING || ws_pause_owner(obj->owner,TRUE);
    if (ok) obj->paused = TRUE;
    LeaveCriticalSection(&obj->lock);
    return ok?S_OK:E_FAIL;
}

static HRESULT STDMETHODCALLTYPE sp_Resume(ISpVoice *This) {
    SpVoiceObj *obj = voice_from_sp(This);
    EnterCriticalSection(&obj->lock);
    BOOL ok=!obj->paused || obj->running_state!=SPRS_IS_SPEAKING || ws_pause_owner(obj->owner,FALSE);
    if (ok) {
        obj->paused = FALSE;
        SetEvent(obj->work_event);
    }
    LeaveCriticalSection(&obj->lock);
    return ok?S_OK:E_FAIL;
}

static HRESULT STDMETHODCALLTYPE sp_SetVoice(ISpVoice *This, ISpObjectToken *pToken) {
    (void)This;
    if (!pToken) return select_voice_id(voice_from_sp(This),vtok_id_str(FALSE));
    LPWSTR id=NULL;
    HRESULT hr=pToken->lpVtbl->GetId(pToken,&id);
    if(SUCCEEDED(hr))hr=select_voice_id(voice_from_sp(This),id);
    CoTaskMemFree(id);
    return hr;
}

static HRESULT STDMETHODCALLTYPE sp_GetVoice(ISpVoice *This, ISpObjectToken **ppToken) {
    (void)This;
    if (!ppToken) return E_POINTER;
    *ppToken=NULL;
    ISpObjectToken *token=NULL;
    HRESULT hr=CoCreateInstance(&CLSID_SpObjectToken,NULL,CLSCTX_INPROC_SERVER,&IID_ISpObjectToken,(void **)&token);
    if (FAILED(hr)) return hr;
    BSTR id=voice_id((int)voice_from_sp(This)->voice_index);
    hr=id?token->lpVtbl->SetId(token,NULL,id,TRUE):E_OUTOFMEMORY;
    SysFreeString(id);
    if (FAILED(hr)) { token->lpVtbl->Release(token); return hr; }
    *ppToken=token;
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE sp_WaitUntilDone(ISpVoice *This, ULONG msTimeout) {
    SpVoiceObj *obj = voice_from_sp(This);
    DWORD res = WaitForSingleObject(obj->complete_event, msTimeout);
    if (res == WAIT_OBJECT_0) {
        return S_OK;
    }
    if (res == WAIT_TIMEOUT) {
        return S_FALSE;
    }
    return E_FAIL;
}

static HRESULT STDMETHODCALLTYPE sp_SpeakStream(ISpVoice *,IStream *,DWORD,ULONG *);

// SPF_IS_FILENAME refers to a text file, not a path to pronounce.
// Use the same bounded decoder for both stream and file input.
static HRESULT speak_file(ISpVoice *voice,LPCWSTR path,DWORD flags,ULONG *number) {
    HANDLE file=CreateFileW(path,GENERIC_READ,FILE_SHARE_READ,NULL,OPEN_EXISTING,FILE_ATTRIBUTE_NORMAL,NULL);
    if(file==INVALID_HANDLE_VALUE)return HRESULT_FROM_WIN32(GetLastError());
    LARGE_INTEGER size;
    HRESULT hr=E_INVALIDARG;
    if(GetFileType(file)==FILE_TYPE_DISK && GetFileSizeEx(file,&size) &&
       size.QuadPart>=0 && size.QuadPart<1024*1024) {
        IStream *input=NULL;
        hr=CreateStreamOnHGlobal(NULL,TRUE,&input);
        if(SUCCEEDED(hr)) {
            DWORD left=(DWORD)size.QuadPart;
            unsigned char buffer[4096];
            while(left) {
                DWORD n=0;
                ULONG written=0;
                if(!ReadFile(file,buffer,left<sizeof(buffer)?left:(DWORD)sizeof(buffer),&n,NULL) || !n) {
                    hr=E_FAIL;
                    break;
                }
                hr=IStream_Write(input,buffer,n,&written);
                if(FAILED(hr) || written!=n) {hr=E_FAIL;break;}
                left-=n;
            }
            CloseHandle(file);
            LARGE_INTEGER start={0};
            if(SUCCEEDED(hr))hr=IStream_Seek(input,start,STREAM_SEEK_SET,NULL);
            if(SUCCEEDED(hr))hr=sp_SpeakStream(voice,input,flags&~SPF_IS_FILENAME,number);
            IStream_Release(input);
            return hr;
        }
    }
    CloseHandle(file);
    return hr;
}

static HRESULT STDMETHODCALLTYPE sp_Speak(ISpVoice *This, LPCWSTR pwcs, DWORD dwFlags, ULONG *pulStreamNumber) {
    SpVoiceObj *obj = voice_from_sp(This);
    BOOL purge = (dwFlags & SPF_PURGEBEFORESPEAK) != 0;
    BOOL async = (dwFlags & SPF_ASYNC) != 0;
    BOOL is_xml = (dwFlags & SPF_IS_XML) != 0;
    if(pwcs && *pwcs && (dwFlags & SPF_IS_FILENAME))return speak_file(This,pwcs,dwFlags,pulStreamNumber);

    if (!pwcs) {
        if (!purge) return E_POINTER;
        EnterCriticalSection(&obj->lock);
        free_queue_locked(obj);
        SetEvent(obj->purge_event);
        obj->running_state = SPRS_DONE;
        SetEvent(obj->complete_event);
        if (pulStreamNumber) *pulStreamNumber = obj->last_stream_queued;
        BOOL cancelled=ws_cancel_owner(obj->owner);
        LeaveCriticalSection(&obj->lock);
        return cancelled?S_OK:E_FAIL;
    }

    // NVGT sets pitch with a stand-alone persistent SAPI XML command.
    if((dwFlags & SPF_PERSIST_XML) && !(dwFlags & SPF_IS_NOT_XML)) {
        const wchar_t *attr=wcsstr(pwcs,L"absmiddle=");
        if(attr && !_wcsnicmp(pwcs,L"<pitch ",7)) {
            attr+=10;
            if(*attr==L'\'' || *attr==L'"') {
                wchar_t quote=*attr++;
                wchar_t *end=NULL;
                long pitch=wcstol(attr,&end,10);
                if(end!=attr && *end==quote && !wcscmp(end+1,L"/>") && pitch>=-10 && pitch<=10) {
                    InterlockedExchange(&obj->persistent_pitch,50+5*pitch);
                    if(pulStreamNumber)*pulStreamNumber=obj->last_stream_queued;
                    return S_OK;
                }
            }
        }
    }
    if (!(dwFlags & SPF_IS_NOT_XML)) {
        const wchar_t *start=pwcs;
        while (iswspace(*start)) start++;
        if (*start==L'<' && (iswalpha(start[1]) || start[1]==L'?') &&
            (wcsstr(start,L"</") || wcsstr(start,L"/>") || start[1]==L'?'))
            is_xml=TRUE;
    } else is_xml=FALSE;
    EnterCriticalSection(&obj->lock);
    BOOL playing_live=obj->output==NULL;
    LeaveCriticalSection(&obj->lock);
    BOOL rich=is_xml && playing_live && ws_rich_xml(pwcs);
    wchar_t *plain = is_xml && !rich ? ws_xml_text(pwcs) : dup_wide(pwcs);
    if (!plain) return E_OUTOFMEMORY;

    if (!plain[0]) {
        free(plain);
        if (purge) {
            EnterCriticalSection(&obj->lock);
            free_queue_locked(obj);
            SetEvent(obj->purge_event);
            obj->running_state = SPRS_DONE;
            SetEvent(obj->complete_event);
            BOOL cancelled=ws_cancel_owner(obj->owner);
            LeaveCriticalSection(&obj->lock);
            if(!cancelled)return E_FAIL;
        }
        if (pulStreamNumber) {
            EnterCriticalSection(&obj->lock);
            *pulStreamNumber = obj->last_stream_queued;
            LeaveCriticalSection(&obj->lock);
        }
        return S_OK;
    }

    SpeakItem *item = (SpeakItem *)calloc(1, sizeof(SpeakItem));
    if (!item) {
        free(plain);
        return E_OUTOFMEMORY;
    }
    item->text = plain;
    item->xml=rich;
    item->interrupt = purge;
    item->refs=1;
    if(!async) {
        item->finished=CreateEventW(NULL,TRUE,FALSE,NULL);
        if(!item->finished) { release_item(item); return E_OUTOFMEMORY; }
    }

    ULONG stream_num = 0;
    ULONG sync_timeout = 10000;

    EnterCriticalSection(&obj->lock);
    if (purge) {
        free_queue_locked(obj);
        SetEvent(obj->purge_event);
        if(!ws_cancel_owner(obj->owner)) {
            obj->running_state=SPRS_DONE;
            SetEvent(obj->complete_event);
            LeaveCriticalSection(&obj->lock);
            release_item(item);return E_FAIL;
        }
    }

    unsigned pending=0;
    for(SpeakItem *cur=obj->queue_head;cur;cur=cur->next)pending++;
    if(pending>=128) {
        LeaveCriticalSection(&obj->lock);release_item(item);return E_OUTOFMEMORY;
    }
    stream_num = ++obj->last_stream_queued;
    item->stream_number = stream_num;
    item->voice_index=(int)obj->voice_index;
    item->pitch=(int)obj->persistent_pitch;
    item->output=obj->output;
    if(item->output)InterlockedIncrement(&item->output->refs);
    item->rate=obj->rate_set?50+5*(int)obj->rate:-1;
    item->volume=obj->volume_set?(int)obj->volume:-1;
    if(!async)InterlockedIncrement(&item->refs);
    if (obj->queue_tail) {
        obj->queue_tail->next = item;
        obj->queue_tail = item;
    } else {
        obj->queue_head = item;
        obj->queue_tail = item;
    }
    obj->running_state = SPRS_IS_SPEAKING;
    ResetEvent(obj->complete_event);
    SetEvent(obj->work_event);
    sync_timeout = obj->sync_speak_timeout;
    LeaveCriticalSection(&obj->lock);

    if (pulStreamNumber) {
        *pulStreamNumber = stream_num;
    }

    if (!async) {
        DWORD waited;
        if(item->output) {
            DWORD index=0;
            HRESULT wait=CoWaitForMultipleHandles(0,sync_timeout,1,&item->finished,&index);
            waited=wait==S_OK?WAIT_OBJECT_0:(wait==RPC_S_CALLPENDING?WAIT_TIMEOUT:WAIT_FAILED);
        } else waited=WaitForSingleObject(item->finished,sync_timeout);
        HRESULT outcome=waited==WAIT_OBJECT_0?item->result:(waited==WAIT_TIMEOUT?S_FALSE:E_FAIL);
        release_item(item);
        return outcome;
    }
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE sp_SpeakStream(ISpVoice *This, IStream *pStream, DWORD dwFlags, ULONG *pulStreamNumber) {
    if (pulStreamNumber) *pulStreamNumber = 0;
    if (!pStream) return E_POINTER;
    // Text streams only. Reject binary audio rather than reading its bytes aloud.
    const ULONG limit=1024*1024;
    unsigned char *bytes=(unsigned char *)malloc(limit+2);
    if (!bytes) return E_OUTOFMEMORY;
    ULONG length=0;
    HRESULT hr=S_OK;
    while (length<limit) {
        ULONG got=0;
        hr=IStream_Read(pStream,bytes+length,limit-length<4096?limit-length:4096,&got);
        if (FAILED(hr)) { free(bytes); return hr; }
        length+=got;
        if (hr==S_FALSE || got==0) break;
    }
    if (length>=limit || (length>=4 && !memcmp(bytes,"RIFF",4))) {
        free(bytes); return E_INVALIDARG;
    }
    if (!length) { free(bytes); return sp_Speak(This,L"",dwFlags&~SPF_IS_FILENAME,pulStreamNumber); }
    if(length>=2 && bytes[0]==0xfe && bytes[1]==0xff) {
        if(length%2) {free(bytes);return E_INVALIDARG;}
        for(ULONG i=0;i<length;i+=2) {
            unsigned char low=bytes[i+1];bytes[i+1]=bytes[i];bytes[i]=low;
        }
    }
    BOOL bom=length>=2 && bytes[0]==0xff && bytes[1]==0xfe;
    BOOL utf16=bom || (length>=2 && bytes[1]==0);
    wchar_t *text=NULL;
    if (utf16) {
        if (length%2) { free(bytes); return E_INVALIDARG; }
        bytes[length]=bytes[length+1]=0;
        text=(wchar_t *)bytes+(bom?1:0);
        for (ULONG i=bom?1:0;i+1<length/2;i++) {
            if (!((wchar_t *)bytes)[i]) { free(bytes); return E_INVALIDARG; }
        }
    } else {
        int skip=(length>=3 && !memcmp(bytes,"\xef\xbb\xbf",3))?3:0;
        int count=(int)length-skip;
        if (count && !bytes[length-1]) --count;
        if (memchr(bytes+skip,0,(size_t)count)) { free(bytes); return E_INVALIDARG; }
        text=(wchar_t *)calloc((size_t)count+1,sizeof(wchar_t));
        if (!text) { free(bytes); return E_OUTOFMEMORY; }
        if (count && !MultiByteToWideChar(CP_UTF8,MB_ERR_INVALID_CHARS,(char *)bytes+skip,count,text,count)) {
            free(bytes); free(text); return E_INVALIDARG;
        }
    }
    hr=sp_Speak(This,text,dwFlags&~SPF_IS_FILENAME,pulStreamNumber);
    if (!utf16) free(text);
    free(bytes);
    return hr;
}

static HRESULT speak_stream_unknown(ISpVoice *sp,IUnknown *source,DWORD flags,ULONG *number) {
    if (!source) return E_POINTER;
    IStream *stream=NULL;
    HRESULT hr=IUnknown_QueryInterface(source,&IID_IStream,(void **)&stream);
    if (FAILED(hr)) return hr;
    hr=sp_SpeakStream(sp,stream,flags,number);
    IStream_Release(stream);
    return hr;
}

static HRESULT validate_voice_token(SpVoiceObj *obj,ISpeechObjectToken *token) {
    if (!token) return E_POINTER;
    BSTR id=NULL;
    HRESULT hr=token->lpVtbl->get_Id(token,&id);
    if(SUCCEEDED(hr))hr=select_voice_id(obj,id);
    SysFreeString(id);
    return hr;
}

static HRESULT STDMETHODCALLTYPE speech_putref_AudioOutput(ISpeechVoice *This,ISpeechObjectToken *AudioOutput);


static HRESULT STDMETHODCALLTYPE sp_GetStatus(ISpVoice *This, SPVOICESTATUS *pStatus, LPWSTR *ppszLastBookmark) {
    if (!pStatus) return E_POINTER;
    SpVoiceObj *obj = voice_from_sp(This);
    memset(pStatus, 0, sizeof(*pStatus));

    EnterCriticalSection(&obj->lock);
    pStatus->ulCurrentStream = obj->current_stream;
    pStatus->ulLastStreamQueued = obj->last_stream_queued;
    pStatus->hrLastResult = obj->last_hresult;
    pStatus->dwRunningState = obj->running_state;
    LeaveCriticalSection(&obj->lock);

    if (ppszLastBookmark) {
        *ppszLastBookmark = NULL;
    }
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE sp_Skip(ISpVoice *This, LPCWSTR pItemType, LONG lNumItems, ULONG *pulNumSkipped) {
    if(pulNumSkipped)*pulNumSkipped=0;
    if(!pItemType || _wcsicmp(pItemType,L"Sentence"))return E_INVALIDARG;
    SpVoiceObj *obj=voice_from_sp(This);
    char frame[160];
    snprintf(frame,sizeof(frame),"{\"type\":\"direct_skip\",\"owner\":%llu,\"count\":%ld}",
             (unsigned long long)obj->owner,lNumItems);
    ULONG skipped=0;
    EnterCriticalSection(&obj->lock);
    if(obj->running_state!=SPRS_IS_SPEAKING) {
        LeaveCriticalSection(&obj->lock);
        return S_OK;
    }
    EnterCriticalSection(&g_ws_lock);
    WsState state=ws_exchange_result(frame,FALSE,&skipped);
    LeaveCriticalSection(&g_ws_lock);
    LeaveCriticalSection(&obj->lock);
    if(state!=WS_DONE)return E_FAIL;
    if(pulNumSkipped)*pulNumSkipped=skipped;
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE sp_SetPriority(ISpVoice *This, SPVPRIORITY ePriority) {
    SpVoiceObj *obj = voice_from_sp(This);
    if (ePriority != SPVPRI_NORMAL && ePriority != SPVPRI_ALERT && ePriority != SPVPRI_OVER) {
        return E_INVALIDARG;
    }
    EnterCriticalSection(&obj->lock);
    obj->priority = ePriority;
    LeaveCriticalSection(&obj->lock);
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE sp_GetPriority(ISpVoice *This, SPVPRIORITY *pePriority) {
    if (!pePriority) return E_POINTER;
    SpVoiceObj *obj = voice_from_sp(This);
    EnterCriticalSection(&obj->lock);
    *pePriority = obj->priority;
    LeaveCriticalSection(&obj->lock);
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE sp_SetAlertBoundary(ISpVoice *This, SPEVENTENUM eBoundary) {
    SpVoiceObj *obj = voice_from_sp(This);
    EnterCriticalSection(&obj->lock);
    obj->alert_boundary = eBoundary;
    LeaveCriticalSection(&obj->lock);
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE sp_GetAlertBoundary(ISpVoice *This, SPEVENTENUM *peBoundary) {
    if (!peBoundary) return E_POINTER;
    SpVoiceObj *obj = voice_from_sp(This);
    EnterCriticalSection(&obj->lock);
    *peBoundary = obj->alert_boundary;
    LeaveCriticalSection(&obj->lock);
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE sp_SetRate(ISpVoice *This, LONG RateAdjust) {
    if (RateAdjust < -10 || RateAdjust > 10) {
        return E_INVALIDARG;
    }
    SpVoiceObj *obj = voice_from_sp(This);
    EnterCriticalSection(&obj->lock);
    obj->rate_set=TRUE;
    obj->rate = RateAdjust;
    LeaveCriticalSection(&obj->lock);
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE sp_GetRate(ISpVoice *This, LONG *pRateAdjust) {
    if (!pRateAdjust) return E_POINTER;
    SpVoiceObj *obj = voice_from_sp(This);
    EnterCriticalSection(&obj->lock);
    *pRateAdjust = obj->rate;
    LeaveCriticalSection(&obj->lock);
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE sp_SetVolume(ISpVoice *This, USHORT usVolume) {
    if (usVolume > 100) {
        return E_INVALIDARG;
    }
    SpVoiceObj *obj = voice_from_sp(This);
    EnterCriticalSection(&obj->lock);
    obj->volume_set=TRUE;
    obj->volume = usVolume;
    LeaveCriticalSection(&obj->lock);
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE sp_GetVolume(ISpVoice *This, USHORT *pusVolume) {
    if (!pusVolume) return E_POINTER;
    SpVoiceObj *obj = voice_from_sp(This);
    EnterCriticalSection(&obj->lock);
    *pusVolume = obj->volume;
    LeaveCriticalSection(&obj->lock);
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE sp_SetSyncSpeakTimeout(ISpVoice *This, ULONG msTimeout) {
    SpVoiceObj *obj = voice_from_sp(This);
    EnterCriticalSection(&obj->lock);
    obj->sync_speak_timeout = msTimeout;
    LeaveCriticalSection(&obj->lock);
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE sp_GetSyncSpeakTimeout(ISpVoice *This, ULONG *pmsTimeout) {
    if (!pmsTimeout) return E_POINTER;
    SpVoiceObj *obj = voice_from_sp(This);
    EnterCriticalSection(&obj->lock);
    *pmsTimeout = obj->sync_speak_timeout;
    LeaveCriticalSection(&obj->lock);
    return S_OK;
}

static HANDLE STDMETHODCALLTYPE sp_SpeakCompleteEvent(ISpVoice *This) {
    return voice_from_sp(This)->complete_event;
}

static HRESULT STDMETHODCALLTYPE sp_IsUISupported(ISpVoice *This, LPCWSTR pszTypeOfUI, void *pvExtraData,
                                                  ULONG cbExtraData, WINBOOL *pfSupported) {
    (void)This; (void)pszTypeOfUI; (void)pvExtraData; (void)cbExtraData;
    if (!pfSupported) return E_POINTER;
    *pfSupported = FALSE;
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE sp_DisplayUI(ISpVoice *This, HWND hwndParent, LPCWSTR pszTitle,
                                              LPCWSTR pszTypeOfUI, void *pvExtraData, ULONG cbExtraData) {
    (void)This; (void)hwndParent; (void)pszTitle; (void)pszTypeOfUI; (void)pvExtraData; (void)cbExtraData;
    return E_NOTIMPL;
}

static ISpVoiceVtbl g_sp_voice_vtbl = {
    sp_QueryInterface,
    sp_AddRef,
    sp_Release,
    sp_SetNotifySink,
    sp_SetNotifyWindowMessage,
    sp_SetNotifyCallbackFunction,
    sp_SetNotifyCallbackInterface,
    sp_SetNotifyWin32Event,
    sp_WaitForNotifyEvent,
    sp_GetNotifyEventHandle,
    sp_SetInterest,
    sp_GetEvents,
    sp_GetInfo,
    sp_SetOutput,
    sp_GetOutputObjectToken,
    sp_GetOutputStream,
    sp_Pause,
    sp_Resume,
    sp_SetVoice,
    sp_GetVoice,
    sp_Speak,
    sp_SpeakStream,
    sp_GetStatus,
    sp_Skip,
    sp_SetPriority,
    sp_GetPriority,
    sp_SetAlertBoundary,
    sp_GetAlertBoundary,
    sp_SetRate,
    sp_GetRate,
    sp_SetVolume,
    sp_GetVolume,
    sp_WaitUntilDone,
    sp_SetSyncSpeakTimeout,
    sp_GetSyncSpeakTimeout,
    sp_SpeakCompleteEvent,
    sp_IsUISupported,
    sp_DisplayUI
};

static HRESULT STDMETHODCALLTYPE speech_QueryInterface(ISpeechVoice *This, REFIID riid, void **ppv) {
    return voice_query_interface_impl(voice_from_speech(This), riid, ppv);
}

static ULONG STDMETHODCALLTYPE speech_AddRef(ISpeechVoice *This) {
    return (ULONG)InterlockedIncrement(&voice_from_speech(This)->ref_count);
}

static ULONG STDMETHODCALLTYPE speech_Release(ISpeechVoice *This) {
    SpVoiceObj *obj = voice_from_speech(This);
    ULONG r = (ULONG)InterlockedDecrement(&obj->ref_count);
    if (r == 0) {
        voice_destroy(obj);
    }
    return r;
}

static HRESULT STDMETHODCALLTYPE speech_GetTypeInfoCount(ISpeechVoice *This, UINT *pctinfo) {
    (void)This;
    return get_sapi_typeinfo_count(&IID_ISpeechVoice, pctinfo);
}

static HRESULT STDMETHODCALLTYPE speech_GetTypeInfo(ISpeechVoice *This, UINT iTInfo, LCID lcid, ITypeInfo **ppTInfo) {
    (void)This; (void)lcid;
    if (!ppTInfo) return E_POINTER;
    *ppTInfo = NULL;
    if (iTInfo != 0) return DISP_E_BADINDEX;
    return get_sapi_typeinfo(&IID_ISpeechVoice, ppTInfo);
}

static HRESULT STDMETHODCALLTYPE speech_GetIDsOfNames(ISpeechVoice *This, REFIID riid, LPOLESTR *rgszNames,
                                                      UINT cNames, LCID lcid, DISPID *rgDispId) {
    (void)This; (void)riid; (void)lcid;
    if (!rgszNames || !rgDispId) return E_POINTER;
    HRESULT hr = S_OK;
    for (UINT i = 0; i < cNames; i++) {
        const wchar_t *name = rgszNames[i];
        if (!name) {
            rgDispId[i] = DISPID_UNKNOWN;
            hr = DISP_E_UNKNOWNNAME;
        } else if (_wcsicmp(name, L"Status") == 0) {
            rgDispId[i] = DISPID_SVStatus;
        } else if (_wcsicmp(name, L"Voice") == 0) {
            rgDispId[i] = DISPID_SVVoice;
        } else if (_wcsicmp(name, L"AudioOutput") == 0) {
            rgDispId[i] = DISPID_SVAudioOutput;
        } else if (_wcsicmp(name, L"AudioOutputStream") == 0) {
            rgDispId[i] = DISPID_SVAudioOutputStream;
        } else if (_wcsicmp(name, L"Rate") == 0) {
            rgDispId[i] = DISPID_SVRate;
        } else if (_wcsicmp(name, L"Volume") == 0) {
            rgDispId[i] = DISPID_SVVolume;
        } else if (_wcsicmp(name, L"EventInterests") == 0) {
            rgDispId[i] = DISPID_SVEventInterests;
        } else if (_wcsicmp(name, L"Priority") == 0) {
            rgDispId[i] = DISPID_SVPriority;
        } else if (_wcsicmp(name, L"AlertBoundary") == 0) {
            rgDispId[i] = DISPID_SVAlertBoundary;
        } else if (_wcsicmp(name, L"SynchronousSpeakTimeout") == 0) {
            rgDispId[i] = DISPID_SVSyncronousSpeakTimeout;
        } else if (_wcsicmp(name, L"Speak") == 0) {
            rgDispId[i] = DISPID_SVSpeak;
        } else if (_wcsicmp(name, L"SpeakStream") == 0) {
            rgDispId[i] = DISPID_SVSpeakStream;
        } else if (_wcsicmp(name, L"Pause") == 0) {
            rgDispId[i] = DISPID_SVPause;
        } else if (_wcsicmp(name, L"Resume") == 0) {
            rgDispId[i] = DISPID_SVResume;
        } else if (_wcsicmp(name, L"Skip") == 0) {
            rgDispId[i] = DISPID_SVSkip;
        } else if (_wcsicmp(name, L"WaitUntilDone") == 0) {
            rgDispId[i] = DISPID_SVWaitUntilDone;
        } else if (_wcsicmp(name, L"SpeakCompleteEvent") == 0) {
            rgDispId[i] = DISPID_SVSpeakCompleteEvent;
        } else if (_wcsicmp(name, L"GetVoices") == 0) {
            rgDispId[i] = DISPID_SVGetVoices;
        } else if (_wcsicmp(name, L"GetAudioOutputs") == 0) {
            rgDispId[i] = DISPID_SVGetAudioOutputs;
        } else if (_wcsicmp(name, L"AllowAudioOutputFormatChangesOnNextSet") == 0) {
            rgDispId[i] = DISPID_SVAllowAudioOuputFormatChangesOnNextSet;
        } else {
            rgDispId[i] = DISPID_UNKNOWN;
            hr = DISP_E_UNKNOWNNAME;
        }
    }
    return hr;
}

static HRESULT variant_to_long(VARIANT *v, LONG *out_val) {
    VARIANT tmp;
    VariantInit(&tmp);
    HRESULT hr = VariantChangeType(&tmp, v, 0, VT_I4);
    if (SUCCEEDED(hr)) {
        *out_val = tmp.lVal;
    }
    VariantClear(&tmp);
    return hr;
}

static HRESULT STDMETHODCALLTYPE speech_Invoke(ISpeechVoice *This, DISPID dispIdMember, REFIID riid,
                                               LCID lcid, WORD wFlags, DISPPARAMS *pDispParams,
                                               VARIANT *pVarResult, EXCEPINFO *pExcepInfo, UINT *puArgErr) {
    (void)riid; (void)lcid; (void)pExcepInfo;
    SpVoiceObj *obj = voice_from_speech(This);
    ISpVoice *sp = &obj->sp_voice;
    UINT cArgs = pDispParams ? pDispParams->cArgs : 0;

    if (pVarResult) VariantInit(pVarResult);

    switch (dispIdMember) {
        case DISPID_SVSpeak: {
            if (!(wFlags & DISPATCH_METHOD)) return DISP_E_MEMBERNOTFOUND;
            if (cArgs < 1 || cArgs > 2) return DISP_E_BADPARAMCOUNT;
            VARIANT text_var;
            VariantInit(&text_var);
            HRESULT hr = VariantChangeType(&text_var, &pDispParams->rgvarg[cArgs - 1], 0, VT_BSTR);
            if (FAILED(hr)) {
                if (puArgErr) *puArgErr = cArgs - 1;
                return hr;
            }
            LONG flags = 0;
            if (cArgs >= 2) {
                hr = variant_to_long(&pDispParams->rgvarg[cArgs - 2], &flags);
                if (FAILED(hr)) {
                    VariantClear(&text_var);
                    if (puArgErr) *puArgErr = cArgs - 2;
                    return hr;
                }
            }
            ULONG stream_num = 0;
            hr = sp_Speak(sp, text_var.bstrVal, (DWORD)flags, &stream_num);
            VariantClear(&text_var);
            if (SUCCEEDED(hr) && pVarResult) {
                pVarResult->vt = VT_I4;
                pVarResult->lVal = (LONG)stream_num;
            }
            return hr;
        }
        case DISPID_SVPause: {
            if (!(wFlags & DISPATCH_METHOD)) return DISP_E_MEMBERNOTFOUND;
            if (cArgs != 0) return DISP_E_BADPARAMCOUNT;
            return sp_Pause(sp);
        }
        case DISPID_SVResume: {
            if (!(wFlags & DISPATCH_METHOD)) return DISP_E_MEMBERNOTFOUND;
            if (cArgs != 0) return DISP_E_BADPARAMCOUNT;
            return sp_Resume(sp);
        }
        case DISPID_SVPriority:
        case DISPID_SVAlertBoundary: {
            if(wFlags & DISPATCH_PROPERTYGET) {
                EnterCriticalSection(&obj->lock);
                LONG v=dispIdMember==DISPID_SVPriority?(LONG)obj->priority:(LONG)obj->alert_boundary;
                LeaveCriticalSection(&obj->lock);
                if(pVarResult) {pVarResult->vt=VT_I4;pVarResult->lVal=v;}
                return S_OK;
            }
            if(wFlags & DISPATCH_PROPERTYPUT) {
                if(cArgs!=1)return DISP_E_BADPARAMCOUNT;
                LONG v=0;
                HRESULT hr=variant_to_long(&pDispParams->rgvarg[0],&v);
                if(FAILED(hr))return hr;
                return dispIdMember==DISPID_SVPriority?sp_SetPriority(sp,(SPVPRIORITY)v):sp_SetAlertBoundary(sp,(SPEVENTENUM)v);
            }
            return DISP_E_MEMBERNOTFOUND;
        }
        case DISPID_SVEventInterests: {
            if(wFlags & DISPATCH_PROPERTYGET) {
                SPEVENTSOURCEINFO info={0};
                HRESULT hr=sp_GetInfo(sp,&info);
                if(SUCCEEDED(hr) && pVarResult) {
                    pVarResult->vt=VT_I4;
                    pVarResult->lVal=(LONG)info.ullEventInterest;
                }
                return hr;
            }
            if(wFlags & DISPATCH_PROPERTYPUT) {
                if(cArgs!=1)return DISP_E_BADPARAMCOUNT;
                LONG mask=0;
                HRESULT hr=variant_to_long(&pDispParams->rgvarg[0],&mask);
                return FAILED(hr)?hr:sp_SetInterest(sp,(ULONG)mask,(ULONG)mask);
            }
            return DISP_E_MEMBERNOTFOUND;
        }
        case DISPID_SVRate: {
            if (wFlags & DISPATCH_PROPERTYGET) {
                LONG r = 0;
                HRESULT hr = sp_GetRate(sp, &r);
                if (SUCCEEDED(hr) && pVarResult) {
                    pVarResult->vt = VT_I4;
                    pVarResult->lVal = r;
                }
                return hr;
            }
            if (wFlags & DISPATCH_PROPERTYPUT) {
                if (cArgs != 1) return DISP_E_BADPARAMCOUNT;
                LONG r = 0;
                HRESULT hr = variant_to_long(&pDispParams->rgvarg[0], &r);
                if (FAILED(hr)) return hr;
                return sp_SetRate(sp, r);
            }
            return DISP_E_MEMBERNOTFOUND;
        }
        case DISPID_SVVolume: {
            if (wFlags & DISPATCH_PROPERTYGET) {
                USHORT v = 0;
                HRESULT hr = sp_GetVolume(sp, &v);
                if (SUCCEEDED(hr) && pVarResult) {
                    pVarResult->vt = VT_I4;
                    pVarResult->lVal = (LONG)v;
                }
                return hr;
            }
            if (wFlags & DISPATCH_PROPERTYPUT) {
                if (cArgs != 1) return DISP_E_BADPARAMCOUNT;
                LONG v = 0;
                HRESULT hr = variant_to_long(&pDispParams->rgvarg[0], &v);
                if (FAILED(hr)) return hr;
                if (v < 0 || v > 100) return E_INVALIDARG;
                return sp_SetVolume(sp, (USHORT)v);
            }
            return DISP_E_MEMBERNOTFOUND;
        }
        case DISPID_SVWaitUntilDone: {
            if (!(wFlags & DISPATCH_METHOD)) return DISP_E_MEMBERNOTFOUND;
            if (cArgs != 1) return DISP_E_BADPARAMCOUNT;
            LONG ms = 0;
            HRESULT hr = variant_to_long(&pDispParams->rgvarg[0], &ms);
            if (FAILED(hr)) return hr;
            hr = sp_WaitUntilDone(sp, (ULONG)ms);
            if (SUCCEEDED(hr) && pVarResult) {
                pVarResult->vt = VT_BOOL;
                pVarResult->boolVal = (hr == S_OK) ? VARIANT_TRUE : VARIANT_FALSE;
            }
            return SUCCEEDED(hr) ? S_OK : hr;
        }
        case DISPID_SVStatus: {
            if (!(wFlags & DISPATCH_PROPERTYGET)) return DISP_E_MEMBERNOTFOUND;
            ISpeechVoiceStatus *st = create_status_snapshot(obj);
            if (!st) return E_OUTOFMEMORY;
            if (pVarResult) {
                pVarResult->vt = VT_DISPATCH;
                pVarResult->pdispVal = (IDispatch *)st;
            } else {
                st->lpVtbl->Release(st);
            }
            return S_OK;
        }
        case DISPID_SVSpeakCompleteEvent: {
            if (!(wFlags & DISPATCH_METHOD)) return DISP_E_MEMBERNOTFOUND;
            if (pVarResult) {
                pVarResult->vt = VT_I4;
                pVarResult->lVal = (LONG)(INT_PTR)sp_SpeakCompleteEvent(sp);
            }
            return S_OK;
        }
        case DISPID_SVSyncronousSpeakTimeout: {
            if (wFlags & DISPATCH_PROPERTYGET) {
                ULONG ms = 0;
                HRESULT hr = sp_GetSyncSpeakTimeout(sp, &ms);
                if (SUCCEEDED(hr) && pVarResult) {
                    pVarResult->vt = VT_I4;
                    pVarResult->lVal = (LONG)ms;
                }
                return hr;
            }
            if (wFlags & DISPATCH_PROPERTYPUT) {
                if (cArgs != 1) return DISP_E_BADPARAMCOUNT;
                LONG ms = 0;
                HRESULT hr = variant_to_long(&pDispParams->rgvarg[0], &ms);
                if (FAILED(hr)) return hr;
                if (ms < 0) return E_INVALIDARG;
                return sp_SetSyncSpeakTimeout(sp, (ULONG)ms);
            }
            return DISP_E_MEMBERNOTFOUND;
        }
        case DISPID_SVGetVoices:
        case DISPID_SVGetAudioOutputs: {
            if(!(wFlags & DISPATCH_METHOD))return DISP_E_MEMBERNOTFOUND;
            if(cArgs>2)return DISP_E_BADPARAMCOUNT;
            BSTR attrs[2]={NULL,NULL};
            for(UINT i=0;i<cArgs;i++) {
                VARIANTARG *arg=&pDispParams->rgvarg[cArgs-1-i];
                if(arg->vt==VT_BSTR)attrs[i]=arg->bstrVal;
                else if(arg->vt!=VT_EMPTY && arg->vt!=VT_NULL && arg->vt!=VT_ERROR)return DISP_E_TYPEMISMATCH;
            }
            ISpeechObjectTokens *toks=create_virtual_tokens(dispIdMember==DISPID_SVGetAudioOutputs,attrs[0],attrs[1]);
            if(!toks)return E_OUTOFMEMORY;
            if(pVarResult) { pVarResult->vt=VT_DISPATCH;pVarResult->pdispVal=(IDispatch *)toks; }
            else toks->lpVtbl->Release(toks);
            return S_OK;
        }
        case DISPID_SVVoice: {
            if (wFlags & DISPATCH_PROPERTYGET) {
                ISpeechObjectToken *tok = create_virtual_token(FALSE,(int)obj->voice_index);
                if (!tok) return E_OUTOFMEMORY;
                if (pVarResult) {
                    pVarResult->vt = VT_DISPATCH;
                    pVarResult->pdispVal = (IDispatch *)tok;
                } else {
                    tok->lpVtbl->Release(tok);
                }
                return S_OK;
            }
            if (wFlags & (DISPATCH_PROPERTYPUT | DISPATCH_PROPERTYPUTREF)) {
                if (cArgs!=1) return DISP_E_BADPARAMCOUNT;
                VARIANT *arg=&pDispParams->rgvarg[0];
                if ((arg->vt!=VT_DISPATCH && arg->vt!=VT_UNKNOWN) || !arg->punkVal) return DISP_E_TYPEMISMATCH;
                ISpeechObjectToken *token=NULL;
                HRESULT hr=IUnknown_QueryInterface(arg->punkVal,&IID_ISpeechObjectToken,(void **)&token);
                if (FAILED(hr)) return hr;
                hr=validate_voice_token(obj,token);
                token->lpVtbl->Release(token);
                return hr;
            }
            return DISP_E_MEMBERNOTFOUND;
        }
        case DISPID_SVAudioOutputStream: {
            if(wFlags & DISPATCH_PROPERTYGET) {
                if(!pVarResult)return E_POINTER;
                pVarResult->vt=VT_DISPATCH;
                return get_output(obj,&IID_ISpeechBaseStream,(void **)&pVarResult->pdispVal);
            }
            if(wFlags & (DISPATCH_PROPERTYPUT | DISPATCH_PROPERTYPUTREF)) {
                if(cArgs!=1)return DISP_E_BADPARAMCOUNT;
                VARIANTARG *arg=&pDispParams->rgvarg[0];
                if(arg->vt==VT_EMPTY || arg->vt==VT_NULL)return sp_SetOutput(sp,NULL,FALSE);
                if(arg->vt!=VT_DISPATCH && arg->vt!=VT_UNKNOWN)return DISP_E_TYPEMISMATCH;
                return sp_SetOutput(sp,arg->punkVal,obj->allow_format_change!=0);
            }
            return DISP_E_MEMBERNOTFOUND;
        }
        case DISPID_SVAudioOutput: {
            if (wFlags & DISPATCH_PROPERTYGET) {
                ISpeechObjectToken *tok = create_virtual_token(TRUE,0);
                if (!tok) return E_OUTOFMEMORY;
                if (pVarResult) {
                    pVarResult->vt = VT_DISPATCH;
                    pVarResult->pdispVal = (IDispatch *)tok;
                } else {
                    tok->lpVtbl->Release(tok);
                }
                return S_OK;
            }
            if (wFlags & (DISPATCH_PROPERTYPUT | DISPATCH_PROPERTYPUTREF)) {
                if(cArgs!=1)return DISP_E_BADPARAMCOUNT;
                VARIANTARG *arg=&pDispParams->rgvarg[0];
                if(arg->vt==VT_EMPTY || arg->vt==VT_NULL)return sp_SetOutput(sp,NULL,FALSE);
                if(arg->vt!=VT_DISPATCH && arg->vt!=VT_UNKNOWN)return DISP_E_TYPEMISMATCH;
                if(!arg->punkVal)return sp_SetOutput(sp,NULL,FALSE);
                ISpeechObjectToken *token=NULL;
                HRESULT hr=IUnknown_QueryInterface(arg->punkVal,&IID_ISpeechObjectToken,(void **)&token);
                if(FAILED(hr))return hr;
                hr=speech_putref_AudioOutput(This,token);
                token->lpVtbl->Release(token);
                return hr;
            }
            return DISP_E_MEMBERNOTFOUND;
        }
        case DISPID_SVAllowAudioOuputFormatChangesOnNextSet: {
            if (wFlags & DISPATCH_PROPERTYGET) {
                if(pVarResult) {
                    pVarResult->vt=VT_BOOL;
                    pVarResult->boolVal=obj->allow_format_change?VARIANT_TRUE:VARIANT_FALSE;
                }
                return S_OK;
            }
            if(wFlags & DISPATCH_PROPERTYPUT) {
                if(cArgs!=1)return DISP_E_BADPARAMCOUNT;
                LONG allowed=0;
                HRESULT hr=variant_to_long(&pDispParams->rgvarg[0],&allowed);
                if(SUCCEEDED(hr))InterlockedExchange(&obj->allow_format_change,allowed!=0);
                return hr;
            }
            return DISP_E_MEMBERNOTFOUND;
        }
        case DISPID_SVSpeakStream: {
            if (!(wFlags & DISPATCH_METHOD)) return DISP_E_MEMBERNOTFOUND;
            if (cArgs<1 || cArgs>2) return DISP_E_BADPARAMCOUNT;
            VARIANT *source=&pDispParams->rgvarg[cArgs-1];
            if (source->vt!=VT_UNKNOWN && source->vt!=VT_DISPATCH) return DISP_E_TYPEMISMATCH;
            LONG flags=0;
            if (cArgs==2 && FAILED(variant_to_long(&pDispParams->rgvarg[0],&flags))) return DISP_E_TYPEMISMATCH;
            ULONG number=0;
            HRESULT hr=speak_stream_unknown(sp,source->punkVal,(DWORD)flags,&number);
            if (SUCCEEDED(hr) && pVarResult) { pVarResult->vt=VT_I4; pVarResult->lVal=(LONG)number; }
            return hr;
        }
        case DISPID_SVSkip: {
            if(!(wFlags & DISPATCH_METHOD))return DISP_E_MEMBERNOTFOUND;
            if(cArgs!=2)return DISP_E_BADPARAMCOUNT;
            LONG amount=0;
            HRESULT hr=variant_to_long(&pDispParams->rgvarg[0],&amount);
            if(FAILED(hr))return hr;
            VARIANT type;
            VariantInit(&type);
            hr=VariantChangeType(&type,&pDispParams->rgvarg[1],0,VT_BSTR);
            ULONG count=0;
            if(SUCCEEDED(hr))hr=sp_Skip(sp,type.bstrVal,amount,&count);
            VariantClear(&type);
            if(SUCCEEDED(hr) && pVarResult) {pVarResult->vt=VT_I4;pVarResult->lVal=(LONG)count;}
            return hr;
        }
        default:
            return DISP_E_MEMBERNOTFOUND;
    }
}

static HRESULT STDMETHODCALLTYPE speech_get_Status(ISpeechVoice *This, ISpeechVoiceStatus **Status) {
    if (!Status) return E_POINTER;
    *Status = create_status_snapshot(voice_from_speech(This));
    return *Status ? S_OK : E_OUTOFMEMORY;
}

static HRESULT STDMETHODCALLTYPE speech_get_Voice(ISpeechVoice *This, ISpeechObjectToken **Voice) {
    (void)This;
    if (!Voice) return E_POINTER;
    *Voice = create_virtual_token(FALSE,(int)voice_from_speech(This)->voice_index);
    return *Voice ? S_OK : E_OUTOFMEMORY;
}

static HRESULT STDMETHODCALLTYPE speech_putref_Voice(ISpeechVoice *This, ISpeechObjectToken *Voice) {
    (void)This;
    return validate_voice_token(voice_from_speech(This),Voice);
}

static HRESULT STDMETHODCALLTYPE speech_get_AudioOutput(ISpeechVoice *This, ISpeechObjectToken **AudioOutput) {
    (void)This;
    if (!AudioOutput) return E_POINTER;
    *AudioOutput = create_virtual_token(TRUE,0);
    return *AudioOutput ? S_OK : E_OUTOFMEMORY;
}

static HRESULT STDMETHODCALLTYPE speech_putref_AudioOutput(ISpeechVoice *This, ISpeechObjectToken *AudioOutput) {
    if(AudioOutput) {
        BSTR id=NULL;
        HRESULT hr=AudioOutput->lpVtbl->get_Id(AudioOutput,&id);
        BOOL valid=SUCCEEDED(hr) && id && !_wcsicmp(id,vtok_id_str(TRUE));
        SysFreeString(id);
        if(!valid)return E_INVALIDARG;
    }
    return sp_SetOutput(&voice_from_speech(This)->sp_voice,NULL,FALSE);
}

static HRESULT STDMETHODCALLTYPE speech_get_AudioOutputStream(ISpeechVoice *This, ISpeechBaseStream **AudioOutputStream) {
    return get_output(voice_from_speech(This),&IID_ISpeechBaseStream,(void **)AudioOutputStream);
}

static HRESULT STDMETHODCALLTYPE speech_putref_AudioOutputStream(ISpeechVoice *This, ISpeechBaseStream *AudioOutputStream) {
    return sp_SetOutput(&voice_from_speech(This)->sp_voice,(IUnknown *)AudioOutputStream,voice_from_speech(This)->allow_format_change!=0);
}

static HRESULT STDMETHODCALLTYPE speech_get_Rate(ISpeechVoice *This, LONG *Rate) {
    return sp_GetRate(&voice_from_speech(This)->sp_voice, Rate);
}

static HRESULT STDMETHODCALLTYPE speech_put_Rate(ISpeechVoice *This, LONG Rate) {
    return sp_SetRate(&voice_from_speech(This)->sp_voice, Rate);
}

static HRESULT STDMETHODCALLTYPE speech_get_Volume(ISpeechVoice *This, LONG *Volume) {
    if (!Volume) return E_POINTER;
    USHORT v = 0;
    HRESULT hr = sp_GetVolume(&voice_from_speech(This)->sp_voice, &v);
    if (SUCCEEDED(hr)) *Volume = (LONG)v;
    return hr;
}

static HRESULT STDMETHODCALLTYPE speech_put_Volume(ISpeechVoice *This, LONG Volume) {
    if (Volume < 0 || Volume > 100) return E_INVALIDARG;
    return sp_SetVolume(&voice_from_speech(This)->sp_voice, (USHORT)Volume);
}

static HRESULT STDMETHODCALLTYPE speech_put_AllowAudioOutputFormatChangesOnNextSet(ISpeechVoice *This, VARIANT_BOOL Allow) {
    InterlockedExchange(&voice_from_speech(This)->allow_format_change,Allow!=VARIANT_FALSE);
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE speech_get_AllowAudioOutputFormatChangesOnNextSet(ISpeechVoice *This, VARIANT_BOOL *Allow) {
    (void)This;
    if (!Allow) return E_POINTER;
    *Allow = voice_from_speech(This)->allow_format_change?VARIANT_TRUE:VARIANT_FALSE;
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE speech_get_EventInterests(ISpeechVoice *This, SpeechVoiceEvents *EventInterestFlags) {
    if (!EventInterestFlags) return E_POINTER;
    SPEVENTSOURCEINFO info={0};
    HRESULT hr=sp_GetInfo(&voice_from_speech(This)->sp_voice,&info);
    *EventInterestFlags=(SpeechVoiceEvents)info.ullEventInterest;
    return hr;
}

static HRESULT STDMETHODCALLTYPE speech_put_EventInterests(ISpeechVoice *This, SpeechVoiceEvents EventInterestFlags) {
    return sp_SetInterest(&voice_from_speech(This)->sp_voice,EventInterestFlags,EventInterestFlags);
}

static HRESULT STDMETHODCALLTYPE speech_put_Priority(ISpeechVoice *This, SpeechVoicePriority Priority) {
    return sp_SetPriority(&voice_from_speech(This)->sp_voice, (SPVPRIORITY)Priority);
}

static HRESULT STDMETHODCALLTYPE speech_get_Priority(ISpeechVoice *This, SpeechVoicePriority *Priority) {
    if (!Priority) return E_POINTER;
    SPVPRIORITY p = SPVPRI_NORMAL;
    HRESULT hr = sp_GetPriority(&voice_from_speech(This)->sp_voice, &p);
    if (SUCCEEDED(hr)) *Priority = (SpeechVoicePriority)p;
    return hr;
}

static HRESULT STDMETHODCALLTYPE speech_put_AlertBoundary(ISpeechVoice *This, SpeechVoiceEvents Boundary) {
    return sp_SetAlertBoundary(&voice_from_speech(This)->sp_voice, (SPEVENTENUM)Boundary);
}

static HRESULT STDMETHODCALLTYPE speech_get_AlertBoundary(ISpeechVoice *This, SpeechVoiceEvents *Boundary) {
    if (!Boundary) return E_POINTER;
    SPEVENTENUM b = 0;
    HRESULT hr = sp_GetAlertBoundary(&voice_from_speech(This)->sp_voice, &b);
    if (SUCCEEDED(hr)) *Boundary = (SpeechVoiceEvents)b;
    return hr;
}

static HRESULT STDMETHODCALLTYPE speech_put_SynchronousSpeakTimeout(ISpeechVoice *This, LONG msTimeout) {
    if (msTimeout < 0) return E_INVALIDARG;
    return sp_SetSyncSpeakTimeout(&voice_from_speech(This)->sp_voice, (ULONG)msTimeout);
}

static HRESULT STDMETHODCALLTYPE speech_get_SynchronousSpeakTimeout(ISpeechVoice *This, LONG *msTimeout) {
    if (!msTimeout) return E_POINTER;
    ULONG ms = 0;
    HRESULT hr = sp_GetSyncSpeakTimeout(&voice_from_speech(This)->sp_voice, &ms);
    if (SUCCEEDED(hr)) *msTimeout = (LONG)ms;
    return hr;
}

static HRESULT STDMETHODCALLTYPE speech_Speak(ISpeechVoice *This, BSTR Text, SpeechVoiceSpeakFlags Flags, LONG *StreamNumber) {
    ULONG sn = 0;
    HRESULT hr = sp_Speak(&voice_from_speech(This)->sp_voice, Text, (DWORD)Flags, &sn);
    if (StreamNumber) *StreamNumber = (LONG)sn;
    return hr;
}

static HRESULT STDMETHODCALLTYPE speech_SpeakStream(ISpeechVoice *This, ISpeechBaseStream *Stream, SpeechVoiceSpeakFlags Flags, LONG *StreamNumber) {
    ULONG number=0;
    HRESULT hr=speak_stream_unknown(&voice_from_speech(This)->sp_voice,(IUnknown *)Stream,(DWORD)Flags,&number);
    if (StreamNumber) *StreamNumber=(LONG)number;
    return hr;
}

static HRESULT STDMETHODCALLTYPE speech_Pause(ISpeechVoice *This) {
    return sp_Pause(&voice_from_speech(This)->sp_voice);
}

static HRESULT STDMETHODCALLTYPE speech_Resume(ISpeechVoice *This) {
    return sp_Resume(&voice_from_speech(This)->sp_voice);
}

static HRESULT STDMETHODCALLTYPE speech_Skip(ISpeechVoice *This, const BSTR Type, LONG NumItems, LONG *NumSkipped) {
    ULONG count=0;
    HRESULT hr=sp_Skip(&voice_from_speech(This)->sp_voice,Type,NumItems,&count);
    if(NumSkipped)*NumSkipped=(LONG)count;
    return hr;
}

static HRESULT STDMETHODCALLTYPE speech_GetVoices(ISpeechVoice *This, BSTR RequiredAttributes, BSTR OptionalAttributes, ISpeechObjectTokens **ObjectTokens) {
    (void)This;
    if (!ObjectTokens) return E_POINTER;
    *ObjectTokens = create_virtual_tokens(FALSE,RequiredAttributes,OptionalAttributes);
    return *ObjectTokens ? S_OK : E_OUTOFMEMORY;
}

static HRESULT STDMETHODCALLTYPE speech_GetAudioOutputs(ISpeechVoice *This, BSTR RequiredAttributes, BSTR OptionalAttributes, ISpeechObjectTokens **ObjectTokens) {
    (void)This;
    if (!ObjectTokens) return E_POINTER;
    *ObjectTokens = create_virtual_tokens(TRUE,RequiredAttributes,OptionalAttributes);
    return *ObjectTokens ? S_OK : E_OUTOFMEMORY;
}

static HRESULT STDMETHODCALLTYPE speech_WaitUntilDone(ISpeechVoice *This, LONG msTimeout, VARIANT_BOOL *Done) {
    HRESULT hr = sp_WaitUntilDone(&voice_from_speech(This)->sp_voice, (ULONG)msTimeout);
    if (Done) *Done = (hr == S_OK) ? VARIANT_TRUE : VARIANT_FALSE;
    return SUCCEEDED(hr) ? S_OK : hr;
}

static HRESULT STDMETHODCALLTYPE speech_SpeakCompleteEvent(ISpeechVoice *This, LONG *Handle) {
    if (!Handle) return E_POINTER;
    *Handle = (LONG)(INT_PTR)sp_SpeakCompleteEvent(&voice_from_speech(This)->sp_voice);
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE speech_IsUISupported(ISpeechVoice *This, const BSTR TypeOfUI, const VARIANT *ExtraData, VARIANT_BOOL *Supported) {
    (void)This; (void)TypeOfUI; (void)ExtraData;
    if (!Supported) return E_POINTER;
    *Supported = VARIANT_FALSE;
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE speech_DisplayUI(ISpeechVoice *This, LONG hWndParent, BSTR Title, const BSTR TypeOfUI, const VARIANT *ExtraData) {
    (void)This; (void)hWndParent; (void)Title; (void)TypeOfUI; (void)ExtraData;
    return E_NOTIMPL;
}

static ISpeechVoiceVtbl g_speech_voice_vtbl = {
    speech_QueryInterface,
    speech_AddRef,
    speech_Release,
    speech_GetTypeInfoCount,
    speech_GetTypeInfo,
    speech_GetIDsOfNames,
    speech_Invoke,
    speech_get_Status,
    speech_get_Voice,
    speech_putref_Voice,
    speech_get_AudioOutput,
    speech_putref_AudioOutput,
    speech_get_AudioOutputStream,
    speech_putref_AudioOutputStream,
    speech_get_Rate,
    speech_put_Rate,
    speech_get_Volume,
    speech_put_Volume,
    speech_put_AllowAudioOutputFormatChangesOnNextSet,
    speech_get_AllowAudioOutputFormatChangesOnNextSet,
    speech_get_EventInterests,
    speech_put_EventInterests,
    speech_put_Priority,
    speech_get_Priority,
    speech_put_AlertBoundary,
    speech_get_AlertBoundary,
    speech_put_SynchronousSpeakTimeout,
    speech_get_SynchronousSpeakTimeout,
    speech_Speak,
    speech_SpeakStream,
    speech_Pause,
    speech_Resume,
    speech_Skip,
    speech_GetVoices,
    speech_GetAudioOutputs,
    speech_WaitUntilDone,
    speech_SpeakCompleteEvent,
    speech_IsUISupported,
    speech_DisplayUI
};

static SpVoiceObj *create_sp_voice_obj(void) {
    SpVoiceObj *obj = (SpVoiceObj *)calloc(1, sizeof(SpVoiceObj));
    if (!obj) return NULL;

    obj->sp_voice.lpVtbl = &g_sp_voice_vtbl;
    obj->speech_voice.lpVtbl = &g_speech_voice_vtbl;
    obj->ref_count = 1;
    obj->owner=(uint64_t)(unsigned long)InterlockedIncrement(&g_voice_owner);
    obj->rate = 0;
    obj->allow_format_change=TRUE;
    obj->persistent_pitch=-1;
    obj->volume = 100;
    obj->priority = SPVPRI_NORMAL;
    obj->alert_boundary = SPEI_WORD_BOUNDARY;
    obj->sync_speak_timeout = 10000;
    obj->running_state = SPRS_DONE;
    obj->last_hresult = S_OK;

    InitializeCriticalSection(&obj->lock);
    obj->complete_event = CreateEventW(NULL, TRUE, TRUE, NULL);
    obj->work_event = CreateEventW(NULL, FALSE, FALSE, NULL);
    obj->purge_event = CreateEventW(NULL, TRUE, FALSE, NULL);
    obj->notify_event=CreateEventW(NULL,FALSE,FALSE,NULL);
    if (!obj->complete_event || !obj->work_event || !obj->purge_event || !obj->notify_event) {
        if (obj->notify_event) CloseHandle(obj->notify_event);
        if (obj->complete_event) CloseHandle(obj->complete_event);
        if (obj->work_event) CloseHandle(obj->work_event);
        if (obj->purge_event) CloseHandle(obj->purge_event);
        DeleteCriticalSection(&obj->lock);
        free(obj);
        return NULL;
    }

    obj->worker_thread = CreateThread(NULL, 0, voice_worker_proc, obj, 0, NULL);
    if (!obj->worker_thread) {
        CloseHandle(obj->notify_event);
        CloseHandle(obj->complete_event);
        CloseHandle(obj->work_event);
        CloseHandle(obj->purge_event);
        DeleteCriticalSection(&obj->lock);
        free(obj);
        return NULL;
    }

    dll_add_ref();
    return obj;
}

static HRESULT STDMETHODCALLTYPE cf_QueryInterface(IClassFactory *This, REFIID riid, void **ppv) {
    if (!ppv) return E_POINTER;
    *ppv = NULL;
    if (IsEqualIID(riid, &IID_IUnknown) || IsEqualIID(riid, &IID_IClassFactory)) {
        *ppv = This;
        This->lpVtbl->AddRef(This);
        return S_OK;
    }
    return E_NOINTERFACE;
}

static ULONG STDMETHODCALLTYPE cf_AddRef(IClassFactory *This) {
    (void)This;
    dll_add_ref();
    return 2;
}

static ULONG STDMETHODCALLTYPE cf_Release(IClassFactory *This) {
    (void)This;
    dll_release();
    return 1;
}

static HRESULT STDMETHODCALLTYPE cf_CreateInstance(IClassFactory *This, IUnknown *pUnkOuter, REFIID riid, void **ppv) {
    (void)This;
    if (!ppv) return E_POINTER;
    *ppv = NULL;
    if (pUnkOuter != NULL) return CLASS_E_NOAGGREGATION;

    SpVoiceObj *obj = create_sp_voice_obj();
    if (!obj) return E_OUTOFMEMORY;

    HRESULT hr = voice_query_interface_impl(obj, riid, ppv);
    sp_Release(&obj->sp_voice);
    return hr;
}

static HRESULT STDMETHODCALLTYPE cf_LockServer(IClassFactory *This, BOOL fLock) {
    (void)This;
    if (fLock) {
        dll_add_ref();
    } else {
        dll_release();
    }
    return S_OK;
}

static IClassFactoryVtbl g_class_factory_vtbl = {
    cf_QueryInterface,
    cf_AddRef,
    cf_Release,
    cf_CreateInstance,
    cf_LockServer
};

static HRESULT STDMETHODCALLTYPE memory_create_instance(IClassFactory *factory,IUnknown *outer,REFIID iid,void **out) {
    (void)factory;
    if(outer)return CLASS_E_NOAGGREGATION;
    return game_memory_create(iid,out);
}
static IClassFactoryVtbl memory_factory_methods={
    cf_QueryInterface,cf_AddRef,cf_Release,memory_create_instance,cf_LockServer
};
static IClassFactory memory_factory={&memory_factory_methods};

static IClassFactory g_class_factory = { &g_class_factory_vtbl };

typedef HRESULT (WINAPI *NativeClassFactory)(REFCLSID,REFIID,LPVOID *);
static HRESULT native_sapi_factory(REFCLSID clsid,REFIID iid,LPVOID *out) {
    wchar_t path[MAX_PATH];DWORD size=sizeof(path),type=0;
    const wchar_t *key=L"Software\\Classes\\CLSID\\{96749377-3391-11D2-9EE3-00C04F797396}\\InprocServer32";
    HKEY opened=NULL;
    if(RegOpenKeyExW(HKEY_LOCAL_MACHINE,key,0,KEY_QUERY_VALUE,&opened)!=ERROR_SUCCESS)
        return CLASS_E_CLASSNOTAVAILABLE;
    LONG status=RegQueryValueExW(opened,L"WinlatorOriginalServer",NULL,&type,(BYTE *)path,&size);
    RegCloseKey(opened);
    if(status!=ERROR_SUCCESS || (type!=REG_SZ && type!=REG_EXPAND_SZ) || size<sizeof(wchar_t))
        return CLASS_E_CLASSNOTAVAILABLE;
    path[MAX_PATH-1]=0;
    if(!path[0])return CLASS_E_CLASSNOTAVAILABLE;
    wchar_t expanded[MAX_PATH];
    DWORD len=ExpandEnvironmentStringsW(path,expanded,MAX_PATH);
    if(!len || len>MAX_PATH)return CLASS_E_CLASSNOTAVAILABLE;
    HMODULE mod=LoadLibraryW(expanded);
    if(!mod || mod==g_hInstance){if(mod)FreeLibrary(mod);return CLASS_E_CLASSNOTAVAILABLE;}
    NativeClassFactory factory=(NativeClassFactory)(void *)GetProcAddress(mod,"DllGetClassObject");
    if(!factory){FreeLibrary(mod);return CLASS_E_CLASSNOTAVAILABLE;}
    HRESULT hr=factory(clsid,iid,out);
    if(FAILED(hr))FreeLibrary(mod);

    return hr;
}

HRESULT WINAPI DllGetClassObject(REFCLSID rclsid, REFIID riid, LPVOID *ppv) {
    if (!ppv) return E_POINTER;
    *ppv = NULL;
    if(IsEqualCLSID(rclsid,&game_memory_clsid))
        return memory_factory.lpVtbl->QueryInterface(&memory_factory,riid,ppv);
    if (!IsEqualCLSID(rclsid, &CLSID_SpVoice)) {
        return native_sapi_factory(rclsid, riid, ppv);
    }
    if(!ws_is_available())return native_sapi_factory(rclsid,riid,ppv);
    return g_class_factory.lpVtbl->QueryInterface(&g_class_factory, riid, ppv);
}

HRESULT WINAPI DllCanUnloadNow(void) {
    return (g_dll_ref_count == 0) ? S_OK : S_FALSE;
}

static HRESULT reg_set_str(HKEY root, const wchar_t *subkey, const wchar_t *val_name, const wchar_t *val) {
    HKEY hkey = NULL;
    LONG rc = RegCreateKeyExW(root, subkey, 0, NULL, REG_OPTION_NON_VOLATILE,
                              KEY_WRITE, NULL, &hkey, NULL);
    if (rc != ERROR_SUCCESS) return HRESULT_FROM_WIN32((DWORD)rc);
    DWORD cb = (DWORD)((wcslen(val) + 1) * sizeof(wchar_t));
    rc = RegSetValueExW(hkey, val_name, 0, REG_SZ, (const BYTE *)val, cb);
    RegCloseKey(hkey);
    return HRESULT_FROM_WIN32((DWORD)rc);
}

static HRESULT register_in_root(HKEY root, const wchar_t *prefix, const wchar_t *dll_path) {
    wchar_t path[512];
    const wchar_t *clsid_str = L"{96749377-3391-11D2-9EE3-00C04F797396}";

    _snwprintf(path, 512, L"%sCLSID\\%s", prefix, clsid_str);
    path[511] = L'\0';
    HRESULT hr = reg_set_str(root, path, NULL, L"Winlator SAPI SpVoice Bridge");
    if (FAILED(hr)) return hr;

    _snwprintf(path, 512, L"%sCLSID\\%s\\InprocServer32", prefix, clsid_str);
    path[511] = L'\0';
    hr = reg_set_str(root, path, NULL, dll_path);
    if (FAILED(hr)) return hr;
    hr = reg_set_str(root, path, L"ThreadingModel", L"Both");
    if (FAILED(hr)) return hr;

    _snwprintf(path, 512, L"%sCLSID\\%s\\ProgID", prefix, clsid_str);
    path[511] = L'\0';
    reg_set_str(root, path, NULL, L"SAPI.SpVoice.1");

    _snwprintf(path, 512, L"%sCLSID\\%s\\VersionIndependentProgID", prefix, clsid_str);
    path[511] = L'\0';
    reg_set_str(root, path, NULL, L"SAPI.SpVoice");

    _snwprintf(path, 512, L"%sSAPI.SpVoice", prefix);
    path[511] = L'\0';
    reg_set_str(root, path, NULL, L"SpVoice Class");

    _snwprintf(path, 512, L"%sSAPI.SpVoice\\CLSID", prefix);
    path[511] = L'\0';
    reg_set_str(root, path, NULL, clsid_str);

    _snwprintf(path, 512, L"%sSAPI.SpVoice\\CurVer", prefix);
    path[511] = L'\0';
    reg_set_str(root, path, NULL, L"SAPI.SpVoice.1");

    _snwprintf(path, 512, L"%sSAPI.SpVoice.1", prefix);
    path[511] = L'\0';
    reg_set_str(root, path, NULL, L"SpVoice Class");

    _snwprintf(path, 512, L"%sSAPI.SpVoice.1\\CLSID", prefix);
    path[511] = L'\0';
    reg_set_str(root, path, NULL, clsid_str);

    const wchar_t *libid_str = L"{C866CA3A-32F7-11D2-9602-00C04F8EE628}";
    _snwprintf(path, 512, L"%sCLSID\\%s\\TypeLib", prefix, clsid_str);
    path[511] = L'\0';
    reg_set_str(root, path, NULL, libid_str);

    _snwprintf(path, 512, L"%sCLSID\\%s\\Version", prefix, clsid_str);
    path[511] = L'\0';
    reg_set_str(root, path, NULL, L"5.4");

    _snwprintf(path, 512, L"%sTypeLib\\%s\\5.4", prefix, libid_str);
    path[511] = L'\0';
    reg_set_str(root, path, NULL, L"Microsoft Speech Object Library");

    _snwprintf(path, 512, L"%sTypeLib\\%s\\5.4\\FLAGS", prefix, libid_str);
    path[511] = L'\0';
    reg_set_str(root, path, NULL, L"0");

    _snwprintf(path, 512, L"%sTypeLib\\%s\\5.4\\0\\%s", prefix, libid_str, (sizeof(void *) == 8) ? L"win64" : L"win32");
    path[511] = L'\0';
    reg_set_str(root, path, NULL, dll_path);

    return S_OK;
}

static void delete_tree_simple(HKEY root, const wchar_t *subkey) {
    RegDeleteKeyW(root, subkey);
}

static void unregister_in_root(HKEY root, const wchar_t *prefix) {
    wchar_t path[512];
    const wchar_t *clsid_str = L"{96749377-3391-11D2-9EE3-00C04F797396}";

    _snwprintf(path, 512, L"%sCLSID\\%s\\InprocServer32", prefix, clsid_str);
    path[511] = L'\0';
    delete_tree_simple(root, path);

    _snwprintf(path, 512, L"%sCLSID\\%s\\ProgID", prefix, clsid_str);
    path[511] = L'\0';
    delete_tree_simple(root, path);

    _snwprintf(path, 512, L"%sCLSID\\%s\\VersionIndependentProgID", prefix, clsid_str);
    path[511] = L'\0';
    delete_tree_simple(root, path);

    _snwprintf(path, 512, L"%sCLSID\\%s", prefix, clsid_str);
    path[511] = L'\0';
    delete_tree_simple(root, path);

    _snwprintf(path, 512, L"%sSAPI.SpVoice\\CLSID", prefix);
    path[511] = L'\0';
    delete_tree_simple(root, path);

    _snwprintf(path, 512, L"%sSAPI.SpVoice\\CurVer", prefix);
    path[511] = L'\0';
    delete_tree_simple(root, path);

    _snwprintf(path, 512, L"%sSAPI.SpVoice", prefix);
    path[511] = L'\0';
    delete_tree_simple(root, path);

    _snwprintf(path, 512, L"%sSAPI.SpVoice.1\\CLSID", prefix);
    path[511] = L'\0';
    delete_tree_simple(root, path);

    _snwprintf(path, 512, L"%sSAPI.SpVoice.1", prefix);
    path[511] = L'\0';
    delete_tree_simple(root, path);
}

HRESULT WINAPI DllRegisterServer(void) {
    wchar_t dll_path[MAX_PATH];
    DWORD len = GetModuleFileNameW(g_hInstance, dll_path, MAX_PATH);
    if (len == 0 || len >= MAX_PATH) {
        return E_FAIL;
    }

    HRESULT hr = register_in_root(HKEY_CLASSES_ROOT, L"", dll_path);
    if (hr == HRESULT_FROM_WIN32(ERROR_ACCESS_DENIED)) {
        hr = register_in_root(HKEY_CURRENT_USER, L"Software\\Classes\\", dll_path);
    }
    return hr;
}

HRESULT WINAPI DllUnregisterServer(void) {
    unregister_in_root(HKEY_CLASSES_ROOT, L"");
    unregister_in_root(HKEY_CURRENT_USER, L"Software\\Classes\\");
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
