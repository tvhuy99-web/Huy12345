#define COBJMACROS
#include <windows.h>
#include <objbase.h>
#include <oleauto.h>
#include <initguid.h>
#include <sapi.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static const GUID k_libid_speechlib = {
    0xC866CA3A, 0x32F7, 0x11D2, { 0x96, 0x02, 0x00, 0xC0, 0x4F, 0x8E, 0xE6, 0x28 }
};

static const GUID k_libid_stdole = {
    0x00020430, 0x0000, 0x0000, { 0xC0, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x46 }
};

typedef struct TlbParamSpec {
    const wchar_t *name;
    VARTYPE vt;
    BOOL optional;
} TlbParamSpec;

typedef struct TlbFuncSpec {
    const wchar_t *name;
    DISPID dispid;
    INVOKEKIND invkind;
    VARTYPE ret_vt;
    UINT param_count;
    UINT opt_count;
    const TlbParamSpec *params;
} TlbFuncSpec;

typedef struct TlbIfaceSpec {
    const wchar_t *name;
    const GUID *iid;
    const TlbFuncSpec *funcs;
    UINT func_count;
} TlbIfaceSpec;

static const TlbParamSpec k_param_voice[] = { { L"Voice", VT_DISPATCH, FALSE } };
static const TlbParamSpec k_param_audio_output[] = { { L"AudioOutput", VT_DISPATCH, FALSE } };
static const TlbParamSpec k_param_audio_stream[] = { { L"AudioOutputStream", VT_DISPATCH, FALSE } };
static const TlbParamSpec k_param_rate[] = { { L"Rate", VT_I4, FALSE } };
static const TlbParamSpec k_param_volume[] = { { L"Volume", VT_I4, FALSE } };
static const TlbParamSpec k_param_priority[] = { { L"Priority", VT_I4, FALSE } };
static const TlbParamSpec k_param_events[] = { { L"EventInterestFlags", VT_I4, FALSE } };
static const TlbParamSpec k_param_alert[] = { { L"AlertBoundary", VT_I4, FALSE } };
static const TlbParamSpec k_param_timeout[] = { { L"SynchronousSpeakTimeout", VT_I4, FALSE } };
static const TlbParamSpec k_param_allow_fmt[] = { { L"Allow", VT_BOOL, FALSE } };
static const TlbParamSpec k_param_speak[] = {
    { L"Text", VT_BSTR, FALSE },
    { L"Flags", VT_I4, TRUE }
};
static const TlbParamSpec k_param_speak_stream[] = {
    { L"Stream", VT_DISPATCH, FALSE },
    { L"Flags", VT_I4, TRUE }
};
static const TlbParamSpec k_param_skip[] = {
    { L"Type", VT_BSTR, FALSE },
    { L"NumItems", VT_I4, FALSE }
};
static const TlbParamSpec k_param_wait[] = { { L"msTimeout", VT_I4, FALSE } };
static const TlbParamSpec k_param_attrs_opt[] = {
    { L"RequiredAttributes", VT_BSTR, TRUE },
    { L"OptionalAttributes", VT_BSTR, TRUE }
};
static const TlbParamSpec k_param_locale[] = { { L"Locale", VT_I4, TRUE } };
static const TlbParamSpec k_param_attr_name[] = { { L"AttributeName", VT_BSTR, FALSE } };
static const TlbParamSpec k_param_attrs_req[] = { { L"Attributes", VT_BSTR, FALSE } };
static const TlbParamSpec k_param_index[] = { { L"Index", VT_I4, FALSE } };

static const TlbFuncSpec k_speech_voice_funcs[] = {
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

static const TlbFuncSpec k_speech_status_funcs[] = {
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

static const TlbFuncSpec k_speech_token_funcs[] = {
    { L"Id", DISPID_SOTId, INVOKE_PROPERTYGET, VT_BSTR, 0, 0, NULL },
    { L"GetDescription", DISPID_SOTGetDescription, INVOKE_FUNC, VT_BSTR, 1, 1, k_param_locale },
    { L"GetAttribute", DISPID_SOTGetAttribute, INVOKE_FUNC, VT_BSTR, 1, 0, k_param_attr_name },
    { L"MatchesAttributes", DISPID_SOTMatchesAttributes, INVOKE_FUNC, VT_BOOL, 1, 0, k_param_attrs_req }
};

static const TlbFuncSpec k_speech_tokens_funcs[] = {
    { L"Count", DISPID_SOTsCount, INVOKE_PROPERTYGET, VT_I4, 0, 0, NULL },
    { L"Item", DISPID_SOTsItem, INVOKE_FUNC, VT_DISPATCH, 1, 0, k_param_index },
    { L"_NewEnum", DISPID_SOTs_NewEnum, INVOKE_PROPERTYGET, VT_UNKNOWN, 0, 0, NULL }
};

static const TlbIfaceSpec k_tlb_ifaces[] = {
    { L"ISpeechVoice", &IID_ISpeechVoice, k_speech_voice_funcs, (UINT)(sizeof(k_speech_voice_funcs) / sizeof(k_speech_voice_funcs[0])) },
    { L"ISpeechVoiceStatus", &IID_ISpeechVoiceStatus, k_speech_status_funcs, (UINT)(sizeof(k_speech_status_funcs) / sizeof(k_speech_status_funcs[0])) },
    { L"ISpeechObjectToken", &IID_ISpeechObjectToken, k_speech_token_funcs, (UINT)(sizeof(k_speech_token_funcs) / sizeof(k_speech_token_funcs[0])) },
    { L"ISpeechObjectTokens", &IID_ISpeechObjectTokens, k_speech_tokens_funcs, (UINT)(sizeof(k_speech_tokens_funcs) / sizeof(k_speech_tokens_funcs[0])) }
};

static int fail_hr(const char *step, HRESULT hr) {
    fprintf(stderr, "FAIL %s: 0x%08lx\n", step, (unsigned long)hr);
    return 1;
}

static HRESULT add_dispinterface(ICreateTypeLib2 *ctlib, ITypeInfo *idisp_ti, const TlbIfaceSpec *spec, ITypeInfo **out_ti) {
    ICreateTypeInfo *cti = NULL;
    HRESULT hr = ICreateTypeLib2_CreateTypeInfo(ctlib, (LPOLESTR)spec->name, TKIND_DISPATCH, &cti);
    if (FAILED(hr)) return hr;
    hr = ICreateTypeInfo_SetGuid(cti, (GUID *)spec->iid);
    if (FAILED(hr)) { ICreateTypeInfo_Release(cti); return hr; }
    hr = ICreateTypeInfo_SetTypeFlags(cti, TYPEFLAG_FDISPATCHABLE);
    if (FAILED(hr)) { ICreateTypeInfo_Release(cti); return hr; }
    hr = ICreateTypeInfo_SetVersion(cti, 5, 4);
    if (FAILED(hr)) { ICreateTypeInfo_Release(cti); return hr; }
    if (idisp_ti) {
        HREFTYPE href = 0;
        hr = ICreateTypeInfo_AddRefTypeInfo(cti, idisp_ti, &href);
        if (FAILED(hr)) { ICreateTypeInfo_Release(cti); return hr; }
        hr = ICreateTypeInfo_AddImplType(cti, 0, href);
        if (FAILED(hr)) { ICreateTypeInfo_Release(cti); return hr; }
    }

    for (UINT i = 0; i < spec->func_count; i++) {
        const TlbFuncSpec *fn = &spec->funcs[i];
        FUNCDESC fd;
        ELEMDESC params[4];
        memset(&fd, 0, sizeof(fd));
        memset(params, 0, sizeof(params));
        fd.memid = fn->dispid;
        fd.funckind = FUNC_DISPATCH;
        fd.invkind = fn->invkind;
        fd.callconv = CC_STDCALL;
        fd.cParams = (SHORT)fn->param_count;
        fd.cParamsOpt = (SHORT)fn->opt_count;
        fd.elemdescFunc.tdesc.vt = fn->ret_vt;
        fd.elemdescFunc.paramdesc.wParamFlags = PARAMFLAG_NONE;
        fd.wFuncFlags = (fn->dispid == DISPID_SOTs_NewEnum) ? FUNCFLAG_FRESTRICTED : 0;
        if (fn->param_count > 0) {
            for (UINT p = 0; p < fn->param_count; p++) {
                params[p].tdesc.vt = fn->params[p].vt;
                params[p].paramdesc.wParamFlags =
                    (USHORT)(PARAMFLAG_FIN | (fn->params[p].optional ? PARAMFLAG_FOPT : 0));
            }
            fd.lprgelemdescParam = params;
        }
        hr = ICreateTypeInfo_AddFuncDesc(cti, i, &fd);
        if (FAILED(hr)) { ICreateTypeInfo_Release(cti); return hr; }

        LPOLESTR names[5];
        UINT name_count = 0;
        names[name_count++] = (LPOLESTR)fn->name;
        if (fn->invkind == INVOKE_FUNC) {
            for (UINT p = 0; p < fn->param_count; p++) {
                names[name_count++] = (LPOLESTR)fn->params[p].name;
            }
        }
        hr = ICreateTypeInfo_SetFuncAndParamNames(cti, i, names, name_count);
        if (FAILED(hr)) { ICreateTypeInfo_Release(cti); return hr; }
    }

    hr = ICreateTypeInfo_LayOut(cti);
    if (FAILED(hr)) { ICreateTypeInfo_Release(cti); return hr; }

    if (out_ti) {
        hr = ICreateTypeInfo_QueryInterface(cti, &IID_ITypeInfo, (void **)out_ti);
        ICreateTypeInfo_Release(cti);
        return hr;
    }
    ICreateTypeInfo_Release(cti);
    return S_OK;
}

static HRESULT verify_typelib(LPCOLESTR path) {
    ITypeLib *tlb = NULL;
    HRESULT hr = LoadTypeLib(path, &tlb);
    if (FAILED(hr) || !tlb) return FAILED(hr) ? hr : E_FAIL;

    UINT count = ITypeLib_GetTypeInfoCount(tlb);
    if (count != 5) {
        ITypeLib_Release(tlb);
        return E_UNEXPECTED;
    }

    TLIBATTR *lattr = NULL;
    hr = ITypeLib_GetLibAttr(tlb, &lattr);
    if (FAILED(hr) || !lattr) {
        ITypeLib_Release(tlb);
        return FAILED(hr) ? hr : E_FAIL;
    }
    BOOL attr_ok = IsEqualGUID(&lattr->guid, &k_libid_speechlib) &&
                   lattr->wMajorVerNum == 5 && lattr->wMinorVerNum == 4;
    ITypeLib_ReleaseTLibAttr(tlb, lattr);
    if (!attr_ok) {
        ITypeLib_Release(tlb);
        return E_UNEXPECTED;
    }

    for (UINT ti_idx = 0; ti_idx < count; ti_idx++) {
        ITypeInfo *ti = NULL;
        hr = ITypeLib_GetTypeInfo(tlb, ti_idx, &ti);
        if (FAILED(hr) || !ti) { ITypeLib_Release(tlb); return FAILED(hr) ? hr : E_FAIL; }
        TYPEATTR *tattr = NULL;
        hr = ITypeInfo_GetTypeAttr(ti, &tattr);
        if (FAILED(hr) || !tattr) { ITypeInfo_Release(ti); ITypeLib_Release(tlb); return FAILED(hr) ? hr : E_FAIL; }
        for (UINT fi = 0; fi < tattr->cFuncs; fi++) {
            FUNCDESC *fd = NULL;
            hr = ITypeInfo_GetFuncDesc(ti, fi, &fd);
            if (FAILED(hr) || !fd || fd->cScodes != 0) {
                if (fd) ITypeInfo_ReleaseFuncDesc(ti, fd);
                ITypeInfo_ReleaseTypeAttr(ti, tattr);
                ITypeInfo_Release(ti);
                ITypeLib_Release(tlb);
                return FAILED(hr) ? hr : E_UNEXPECTED;
            }
            for (SHORT p = 0; p < fd->cParams; p++) {
                if (fd->lprgelemdescParam[p].paramdesc.wParamFlags & PARAMFLAG_FHASDEFAULT) {
                    ITypeInfo_ReleaseFuncDesc(ti, fd);
                    ITypeInfo_ReleaseTypeAttr(ti, tattr);
                    ITypeInfo_Release(ti);
                    ITypeLib_Release(tlb);
                    return E_UNEXPECTED;
                }
            }
            BSTR names[4] = { NULL, NULL, NULL, NULL };
            UINT nc = 0;
            hr = ITypeInfo_GetNames(ti, fd->memid, names, 4, &nc);
            for (UINT ni = 0; ni < nc; ni++) SysFreeString(names[ni]);
            MEMBERID mid = fd->memid;
            ITypeInfo_ReleaseFuncDesc(ti, fd);
            if (FAILED(hr) || nc < 1) {
                fprintf(stderr, "verify GetNames failed: ti=%u fi=%u memid=0x%08lx nc=%u hr=0x%08lx\n",
                        ti_idx, fi, (unsigned long)mid, nc, (unsigned long)hr);
                ITypeInfo_ReleaseTypeAttr(ti, tattr);
                ITypeInfo_Release(ti);
                ITypeLib_Release(tlb);
                return FAILED(hr) ? hr : E_UNEXPECTED;
            }
        }
        ITypeInfo_ReleaseTypeAttr(ti, tattr);
        ITypeInfo_Release(ti);
    }

    ITypeLib_Release(tlb);
    return S_OK;
}

int main(int argc, char **argv) {
    if (argc < 3) {
        fprintf(stderr, "usage: gen_sapi_tlb <win32|win64> <output.tlb>\n");
        return 2;
    }
    SYSKIND syskind = (strcmp(argv[1], "win64") == 0) ? SYS_WIN64 : SYS_WIN32;
    wchar_t out_path[MAX_PATH];
    int wlen = MultiByteToWideChar(CP_UTF8, 0, argv[2], -1, out_path, MAX_PATH);
    if (wlen <= 0) return fail_hr("MultiByteToWideChar", E_INVALIDARG);

    HRESULT hr = CoInitializeEx(NULL, COINIT_APARTMENTTHREADED);
    if (FAILED(hr)) return fail_hr("CoInitializeEx", hr);

    ICreateTypeLib2 *ctlib = NULL;
    hr = CreateTypeLib2(syskind, out_path, &ctlib);
    if (FAILED(hr) || !ctlib) { CoUninitialize(); return fail_hr("CreateTypeLib2", hr); }

    hr = ICreateTypeLib2_SetGuid(ctlib, (GUID *)&k_libid_speechlib);
    if (FAILED(hr)) { ICreateTypeLib2_Release(ctlib); CoUninitialize(); return fail_hr("SetGuid", hr); }
    hr = ICreateTypeLib2_SetVersion(ctlib, 5, 4);
    if (FAILED(hr)) { ICreateTypeLib2_Release(ctlib); CoUninitialize(); return fail_hr("SetVersion", hr); }
    hr = ICreateTypeLib2_SetLcid(ctlib, LOCALE_NEUTRAL);
    if (FAILED(hr)) { ICreateTypeLib2_Release(ctlib); CoUninitialize(); return fail_hr("SetLcid", hr); }
    hr = ICreateTypeLib2_SetName(ctlib, (LPOLESTR)L"SpeechLib");
    if (FAILED(hr)) { ICreateTypeLib2_Release(ctlib); CoUninitialize(); return fail_hr("SetName", hr); }

    ITypeLib *stdole = NULL;
    ITypeInfo *idisp_ti = NULL;
    if (SUCCEEDED(LoadRegTypeLib(&k_libid_stdole, 2, 0, 0, &stdole)) && stdole) {
        ITypeLib_GetTypeInfoOfGuid(stdole, &IID_IDispatch, &idisp_ti);
        ITypeLib_Release(stdole);
    }

    ITypeInfo *voice_ti = NULL;
    UINT iface_count = (UINT)(sizeof(k_tlb_ifaces) / sizeof(k_tlb_ifaces[0]));
    for (UINT i = 0; i < iface_count; i++) {
        hr = add_dispinterface(ctlib, idisp_ti, &k_tlb_ifaces[i], (i == 0) ? &voice_ti : NULL);
        if (FAILED(hr)) {
            if (idisp_ti) ITypeInfo_Release(idisp_ti);
            if (voice_ti) ITypeInfo_Release(voice_ti);
            ICreateTypeLib2_Release(ctlib);
            CoUninitialize();
            return fail_hr("add_dispinterface", hr);
        }
    }
    if (idisp_ti) ITypeInfo_Release(idisp_ti);

    ICreateTypeInfo *coclass = NULL;
    hr = ICreateTypeLib2_CreateTypeInfo(ctlib, (LPOLESTR)L"SpVoice", TKIND_COCLASS, &coclass);
    if (FAILED(hr)) { ITypeInfo_Release(voice_ti); ICreateTypeLib2_Release(ctlib); CoUninitialize(); return fail_hr("CreateTypeInfo(SpVoice)", hr); }
    hr = ICreateTypeInfo_SetGuid(coclass, (GUID *)&CLSID_SpVoice);
    if (FAILED(hr)) { ICreateTypeInfo_Release(coclass); ITypeInfo_Release(voice_ti); ICreateTypeLib2_Release(ctlib); CoUninitialize(); return fail_hr("SetGuid(SpVoice)", hr); }
    hr = ICreateTypeInfo_SetTypeFlags(coclass, TYPEFLAG_FCANCREATE);
    if (FAILED(hr)) { ICreateTypeInfo_Release(coclass); ITypeInfo_Release(voice_ti); ICreateTypeLib2_Release(ctlib); CoUninitialize(); return fail_hr("SetTypeFlags(SpVoice)", hr); }
    hr = ICreateTypeInfo_SetVersion(coclass, 5, 4);
    if (FAILED(hr)) { ICreateTypeInfo_Release(coclass); ITypeInfo_Release(voice_ti); ICreateTypeLib2_Release(ctlib); CoUninitialize(); return fail_hr("SetVersion(SpVoice)", hr); }

    HREFTYPE href = 0;
    hr = ICreateTypeInfo_AddRefTypeInfo(coclass, voice_ti, &href);
    ITypeInfo_Release(voice_ti);
    if (FAILED(hr)) { ICreateTypeInfo_Release(coclass); ICreateTypeLib2_Release(ctlib); CoUninitialize(); return fail_hr("AddRefTypeInfo(SpVoice)", hr); }
    hr = ICreateTypeInfo_AddImplType(coclass, 0, href);
    if (FAILED(hr)) { ICreateTypeInfo_Release(coclass); ICreateTypeLib2_Release(ctlib); CoUninitialize(); return fail_hr("AddImplType(SpVoice)", hr); }
    hr = ICreateTypeInfo_SetImplTypeFlags(coclass, 0, IMPLTYPEFLAG_FDEFAULT);
    if (FAILED(hr)) { ICreateTypeInfo_Release(coclass); ICreateTypeLib2_Release(ctlib); CoUninitialize(); return fail_hr("SetImplTypeFlags(SpVoice)", hr); }
    hr = ICreateTypeInfo_LayOut(coclass);
    ICreateTypeInfo_Release(coclass);
    if (FAILED(hr)) { ICreateTypeLib2_Release(ctlib); CoUninitialize(); return fail_hr("LayOut(SpVoice)", hr); }

    hr = ICreateTypeLib2_SaveAllChanges(ctlib);
    ICreateTypeLib2_Release(ctlib);
    if (FAILED(hr)) { CoUninitialize(); return fail_hr("SaveAllChanges", hr); }

    hr = verify_typelib(out_path);
    CoUninitialize();
    if (FAILED(hr)) return fail_hr("verify_typelib", hr);
    return 0;
}
