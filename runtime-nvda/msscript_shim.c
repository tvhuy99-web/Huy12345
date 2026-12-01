/* SPDX-License-Identifier: MIT
 * Safe 32-bit replacement for msscript.ocx (MSScriptControl.ScriptControl) under Wine/Box64.
 * Implements COM registration, IClassFactory, IDispatch, and IScriptControl with an
 * embedded thread-safe expression evaluator (Math.random, parseInt, arithmetic, etc.)
 * to avoid Wine msscript.ocx's invalid-pointer Release() SIGSEGV.
 */
#define COBJMACROS
#define UNICODE
#define _UNICODE
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <oleauto.h>
#include <olectl.h>
#include <math.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <wchar.h>
#include <wctype.h>

/* {0E59F1D5-1FBE-11D0-8FF2-00A0D10038BC} */
static const GUID CLSID_ScriptControl_Local =
    {0x0E59F1D5, 0x1FBE, 0x11D0, {0x8F, 0xF2, 0x00, 0xA0, 0xD1, 0x00, 0x38, 0xBC}};

/* {0E59F1D3-1FBE-11D0-8FF2-00A0D10038BC} */
static const GUID IID_IScriptControl_Local =
    {0x0E59F1D3, 0x1FBE, 0x11D0, {0x8F, 0xF2, 0x00, 0xA0, 0xD1, 0x00, 0x38, 0xBC}};

static HMODULE g_hmod = NULL;
static LONG g_locks = 0;

/* ---------- Thread-safe PRNG for Math.random() ---------- */
static volatile LONG g_rng_seeded = 0;
static uint64_t g_rng_state = 0x9E3779B97F4A7C15ULL;
static CRITICAL_SECTION g_rng_lock;

static double next_random(void) {
    if (InterlockedCompareExchange(&g_rng_seeded, 1, 0) == 0) {
        InitializeCriticalSection(&g_rng_lock);
        g_rng_state ^= ((uint64_t)GetTickCount() << 16) ^ (uint64_t)GetCurrentProcessId();
    }
    EnterCriticalSection(&g_rng_lock);
    uint64_t x = g_rng_state;
    x ^= x >> 12;
    x ^= x << 25;
    x ^= x >> 27;
    g_rng_state = x;
    LeaveCriticalSection(&g_rng_lock);
    uint64_t val = x * 0x2545F4914F6CDD1DULL;
    return (double)(val >> 11) * (1.0 / 9007199254740992.0);
}

/* ---------- Lightweight Safe JS/Math Expression Evaluator ---------- */
typedef struct {
    const wchar_t *p;
} ExprParser;

static void skip_ws(ExprParser *ep) {
    while (*ep->p && iswspace(*ep->p)) ep->p++;
}

static double parse_expr(ExprParser *ep, BOOL *ok);

static double parse_primary(ExprParser *ep, BOOL *ok) {
    skip_ws(ep);
    if (!*ok) return 0.0;

    if (*ep->p == L'(') {
        ep->p++;
        double v = parse_expr(ep, ok);
        skip_ws(ep);
        if (*ep->p == L')') ep->p++;
        return v;
    }

    if (*ep->p == L'-') {
        ep->p++;
        return -parse_primary(ep, ok);
    }
    if (*ep->p == L'+') {
        ep->p++;
        return parse_primary(ep, ok);
    }
    if (*ep->p == L'!') {
        ep->p++;
        return parse_primary(ep, ok) == 0.0 ? 1.0 : 0.0;
    }

    if (iswdigit(*ep->p) || *ep->p == L'.') {
        wchar_t *end = NULL;
        double v = wcstod(ep->p, &end);
        if (end == ep->p) { *ok = FALSE; return 0.0; }
        ep->p = end;
        return v;
    }

    if (iswalpha(*ep->p) || *ep->p == L'_') {
        wchar_t ident[128];
        size_t len = 0;
        while ((iswalnum(*ep->p) || *ep->p == L'_' || *ep->p == L'.') && len + 1 < 128) {
            ident[len++] = *ep->p++;
        }
        ident[len] = 0;
        skip_ws(ep);
        if (*ep->p == L'(') {
            ep->p++;
            double args[8] = {0};
            int argc = 0;
            skip_ws(ep);
            if (*ep->p != L')') {
                while (argc < 8) {
                    args[argc++] = parse_expr(ep, ok);
                    skip_ws(ep);
                    if (*ep->p == L',') { ep->p++; continue; }
                    break;
                }
            }
            if (*ep->p == L')') ep->p++;

            if (!lstrcmpiW(ident, L"Math.random")) return next_random();
            if (!lstrcmpiW(ident, L"parseInt")) return (double)(long long)args[0];
            if (!lstrcmpiW(ident, L"parseFloat") || !lstrcmpiW(ident, L"Number")) return args[0];
            if (!lstrcmpiW(ident, L"Math.floor")) return floor(args[0]);
            if (!lstrcmpiW(ident, L"Math.ceil")) return ceil(args[0]);
            if (!lstrcmpiW(ident, L"Math.round")) return floor(args[0] + 0.5);
            if (!lstrcmpiW(ident, L"Math.abs")) return fabs(args[0]);
            if (!lstrcmpiW(ident, L"Math.sqrt")) return args[0] >= 0.0 ? sqrt(args[0]) : 0.0;
            if (!lstrcmpiW(ident, L"Math.pow") && argc >= 2) return pow(args[0], args[1]);
            if (!lstrcmpiW(ident, L"Math.min") && argc >= 1) {
                double m = args[0];
                for (int i = 1; i < argc; ++i) if (args[i] < m) m = args[i];
                return m;
            }
            if (!lstrcmpiW(ident, L"Math.max") && argc >= 1) {
                double m = args[0];
                for (int i = 1; i < argc; ++i) if (args[i] > m) m = args[i];
                return m;
            }
            if (!lstrcmpiW(ident, L"Math.trunc")) return trunc(args[0]);
            return 0.0;
        }
        if (!lstrcmpiW(ident, L"Math.PI")) return 3.14159265358979323846;
        if (!lstrcmpiW(ident, L"true")) return 1.0;
        if (!lstrcmpiW(ident, L"false")) return 0.0;
        return 0.0;
    }

    *ok = FALSE;
    return 0.0;
}

static double parse_mul(ExprParser *ep, BOOL *ok) {
    double v = parse_primary(ep, ok);
    while (*ok) {
        skip_ws(ep);
        wchar_t c = *ep->p;
        if (c == L'*') { ep->p++; v *= parse_primary(ep, ok); }
        else if (c == L'/') {
            ep->p++;
            double d = parse_primary(ep, ok);
            v = (d != 0.0) ? (v / d) : 0.0;
        } else if (c == L'%') {
            ep->p++;
            long long d = (long long)parse_primary(ep, ok);
            v = (d != 0) ? (double)((long long)v % d) : 0.0;
        } else break;
    }
    return v;
}

static double parse_add(ExprParser *ep, BOOL *ok) {
    double v = parse_mul(ep, ok);
    while (*ok) {
        skip_ws(ep);
        wchar_t c = *ep->p;
        if (c == L'+') { ep->p++; v += parse_mul(ep, ok); }
        else if (c == L'-') { ep->p++; v -= parse_mul(ep, ok); }
        else break;
    }
    return v;
}

static double parse_cmp(ExprParser *ep, BOOL *ok) {
    double v = parse_add(ep, ok);
    while (*ok) {
        skip_ws(ep);
        if (ep->p[0] == L'<' && ep->p[1] == L'=') { ep->p += 2; v = (v <= parse_add(ep, ok)) ? 1.0 : 0.0; }
        else if (ep->p[0] == L'>' && ep->p[1] == L'=') { ep->p += 2; v = (v >= parse_add(ep, ok)) ? 1.0 : 0.0; }
        else if (ep->p[0] == L'=' && ep->p[1] == L'=') { ep->p += 2; if (*ep->p == L'=') ep->p++; v = (v == parse_add(ep, ok)) ? 1.0 : 0.0; }
        else if (ep->p[0] == L'!' && ep->p[1] == L'=') { ep->p += 2; if (*ep->p == L'=') ep->p++; v = (v != parse_add(ep, ok)) ? 1.0 : 0.0; }
        else if (ep->p[0] == L'<') { ep->p++; v = (v < parse_add(ep, ok)) ? 1.0 : 0.0; }
        else if (ep->p[0] == L'>') { ep->p++; v = (v > parse_add(ep, ok)) ? 1.0 : 0.0; }
        else break;
    }
    return v;
}

static double parse_expr(ExprParser *ep, BOOL *ok) {
    double v = parse_cmp(ep, ok);
    skip_ws(ep);
    if (*ok && *ep->p == L'?') {
        ep->p++;
        double a = parse_expr(ep, ok);
        skip_ws(ep);
        if (*ep->p == L':') ep->p++;
        double b = parse_expr(ep, ok);
        return (v != 0.0) ? a : b;
    }
    return v;
}

static HRESULT eval_to_variant(BSTR expr, VARIANT *out) {
    if (!out) return E_POINTER;
    VariantInit(out);
    if (!expr || !expr[0]) {
        V_VT(out) = VT_I4;
        V_I4(out) = 0;
        return S_OK;
    }
    ExprParser ep = { expr };
    BOOL ok = TRUE;
    double res = parse_expr(&ep, &ok);
    if (!ok) {
        V_VT(out) = VT_I4;
        V_I4(out) = 0;
        return S_OK;
    }
    double i_part = 0.0;
    if (modf(res, &i_part) == 0.0 && res >= -2147483648.0 && res <= 2147483647.0) {
        V_VT(out) = VT_I4;
        V_I4(out) = (LONG)res;
    } else {
        V_VT(out) = VT_R8;
        V_R8(out) = res;
    }
    return S_OK;
}

/* ---------- COM ScriptControl Implementation ---------- */
enum {
    DISPID_LANGUAGE = 1000,
    DISPID_STATE = 1001,
    DISPID_SITEHWND = 1002,
    DISPID_TIMEOUT = 1003,
    DISPID_ALLOWUI = 1004,
    DISPID_USESAFESUBSET = 1005,
    DISPID_MODULES = 1006,
    DISPID_ERROR = 1007,
    DISPID_CODEOBJECT = 1008,
    DISPID_PROCEDURES = 1009,
    DISPID_ADD_CODE = 2000,
    DISPID_EVAL = 2001,
    DISPID_EXECUTE_STATEMENT = 2002,
    DISPID_RESET = 2003,
    DISPID_RUN = 2004,
    DISPID_ADDOBJECT = 2500
};

typedef struct ScriptControlVtbl ScriptControlVtbl;

typedef struct {
    const ScriptControlVtbl *lpVtbl;
    LONG ref;
    BSTR language;
    LONG state;
    LONG site_hwnd;
    LONG timeout;
    VARIANT_BOOL allow_ui;
    VARIANT_BOOL safe_subset;
} ScriptControlObj;

struct ScriptControlVtbl {
    HRESULT (WINAPI *QueryInterface)(ScriptControlObj *, REFIID, void **);
    ULONG   (WINAPI *AddRef)(ScriptControlObj *);
    ULONG   (WINAPI *Release)(ScriptControlObj *);
    HRESULT (WINAPI *GetTypeInfoCount)(ScriptControlObj *, UINT *);
    HRESULT (WINAPI *GetTypeInfo)(ScriptControlObj *, UINT, LCID, ITypeInfo **);
    HRESULT (WINAPI *GetIDsOfNames)(ScriptControlObj *, REFIID, LPOLESTR *, UINT, LCID, DISPID *);
    HRESULT (WINAPI *Invoke)(ScriptControlObj *, DISPID, REFIID, LCID, WORD, DISPPARAMS *, VARIANT *, EXCEPINFO *, UINT *);
    /* IScriptControl vtable methods */
    HRESULT (WINAPI *get_Language)(ScriptControlObj *, BSTR *);
    HRESULT (WINAPI *put_Language)(ScriptControlObj *, BSTR);
    HRESULT (WINAPI *get_State)(ScriptControlObj *, LONG *);
    HRESULT (WINAPI *put_State)(ScriptControlObj *, LONG);
    HRESULT (WINAPI *get_SitehWnd)(ScriptControlObj *, LONG *);
    HRESULT (WINAPI *put_SitehWnd)(ScriptControlObj *, LONG);
    HRESULT (WINAPI *get_Timeout)(ScriptControlObj *, LONG *);
    HRESULT (WINAPI *put_Timeout)(ScriptControlObj *, LONG);
    HRESULT (WINAPI *get_AllowUI)(ScriptControlObj *, VARIANT_BOOL *);
    HRESULT (WINAPI *put_AllowUI)(ScriptControlObj *, VARIANT_BOOL);
    HRESULT (WINAPI *get_UseSafeSubset)(ScriptControlObj *, VARIANT_BOOL *);
    HRESULT (WINAPI *put_UseSafeSubset)(ScriptControlObj *, VARIANT_BOOL);
    HRESULT (WINAPI *get_Modules)(ScriptControlObj *, IDispatch **);
    HRESULT (WINAPI *get_Error)(ScriptControlObj *, IDispatch **);
    HRESULT (WINAPI *get_CodeObject)(ScriptControlObj *, IDispatch **);
    HRESULT (WINAPI *get_Procedures)(ScriptControlObj *, IDispatch **);
    HRESULT (WINAPI *_AboutBox)(ScriptControlObj *);
    HRESULT (WINAPI *AddObject)(ScriptControlObj *, BSTR, IDispatch *, VARIANT_BOOL);
    HRESULT (WINAPI *Reset)(ScriptControlObj *);
    HRESULT (WINAPI *AddCode)(ScriptControlObj *, BSTR);
    HRESULT (WINAPI *Eval)(ScriptControlObj *, BSTR, VARIANT *);
    HRESULT (WINAPI *ExecuteStatement)(ScriptControlObj *, BSTR);
    HRESULT (WINAPI *Run)(ScriptControlObj *, BSTR, SAFEARRAY **, VARIANT *);
};

static HRESULT WINAPI sc_QueryInterface(ScriptControlObj *self, REFIID riid, void **ppv) {
    if (!ppv) return E_POINTER;
    if (IsEqualIID(riid, &IID_IUnknown) || IsEqualIID(riid, &IID_IDispatch) || IsEqualIID(riid, &IID_IScriptControl_Local)) {
        *ppv = self;
        self->lpVtbl->AddRef(self);
        return S_OK;
    }
    *ppv = NULL;
    return E_NOINTERFACE;
}

static ULONG WINAPI sc_AddRef(ScriptControlObj *self) {
    return (ULONG)InterlockedIncrement(&self->ref);
}

static ULONG WINAPI sc_Release(ScriptControlObj *self) {
    ULONG r = (ULONG)InterlockedDecrement(&self->ref);
    if (r == 0) {
        if (self->language) SysFreeString(self->language);
        HeapFree(GetProcessHeap(), 0, self);
        InterlockedDecrement(&g_locks);
    }
    return r;
}

static HRESULT WINAPI sc_GetTypeInfoCount(ScriptControlObj *self, UINT *pctinfo) {
    (void)self;
    if (!pctinfo) return E_POINTER;
    *pctinfo = 0;
    return S_OK;
}

static HRESULT WINAPI sc_GetTypeInfo(ScriptControlObj *self, UINT i, LCID lcid, ITypeInfo **pp) {
    (void)self; (void)i; (void)lcid;
    if (pp) *pp = NULL;
    return DISP_E_BADINDEX;
}

static HRESULT WINAPI sc_GetIDsOfNames(ScriptControlObj *self, REFIID riid, LPOLESTR *names, UINT count, LCID lcid, DISPID *ids) {
    (void)self; (void)riid; (void)lcid;
    if (!names || !ids || count == 0) return E_INVALIDARG;
    HRESULT hr = S_OK;
    for (UINT i = 0; i < count; ++i) {
        LPOLESTR n = names[i];
        if (!n) { ids[i] = DISPID_UNKNOWN; hr = DISP_E_UNKNOWNNAME; continue; }
        if (!lstrcmpiW(n, L"Language")) ids[i] = DISPID_LANGUAGE;
        else if (!lstrcmpiW(n, L"State")) ids[i] = DISPID_STATE;
        else if (!lstrcmpiW(n, L"SitehWnd")) ids[i] = DISPID_SITEHWND;
        else if (!lstrcmpiW(n, L"Timeout")) ids[i] = DISPID_TIMEOUT;
        else if (!lstrcmpiW(n, L"AllowUI")) ids[i] = DISPID_ALLOWUI;
        else if (!lstrcmpiW(n, L"UseSafeSubset")) ids[i] = DISPID_USESAFESUBSET;
        else if (!lstrcmpiW(n, L"AddCode")) ids[i] = DISPID_ADD_CODE;
        else if (!lstrcmpiW(n, L"Eval")) ids[i] = DISPID_EVAL;
        else if (!lstrcmpiW(n, L"ExecuteStatement")) ids[i] = DISPID_EXECUTE_STATEMENT;
        else if (!lstrcmpiW(n, L"Reset")) ids[i] = DISPID_RESET;
        else if (!lstrcmpiW(n, L"Run")) ids[i] = DISPID_RUN;
        else if (!lstrcmpiW(n, L"AddObject")) ids[i] = DISPID_ADDOBJECT;
        else { ids[i] = DISPID_UNKNOWN; hr = DISP_E_UNKNOWNNAME; }
    }
    return hr;
}

static HRESULT WINAPI sc_get_Language(ScriptControlObj *self, BSTR *p) {
    if (!p) return E_POINTER;
    *p = SysAllocString(self->language ? self->language : L"");
    return S_OK;
}
static HRESULT WINAPI sc_put_Language(ScriptControlObj *self, BSTR lang) {
    if (self->language) SysFreeString(self->language);
    self->language = lang ? SysAllocString(lang) : SysAllocString(L"");
    return S_OK;
}
static HRESULT WINAPI sc_get_State(ScriptControlObj *self, LONG *p) { if (!p) return E_POINTER; *p = self->state; return S_OK; }
static HRESULT WINAPI sc_put_State(ScriptControlObj *self, LONG v) { self->state = v; return S_OK; }
static HRESULT WINAPI sc_get_SitehWnd(ScriptControlObj *self, LONG *p) { if (!p) return E_POINTER; *p = self->site_hwnd; return S_OK; }
static HRESULT WINAPI sc_put_SitehWnd(ScriptControlObj *self, LONG v) { self->site_hwnd = v; return S_OK; }
static HRESULT WINAPI sc_get_Timeout(ScriptControlObj *self, LONG *p) { if (!p) return E_POINTER; *p = self->timeout; return S_OK; }
static HRESULT WINAPI sc_put_Timeout(ScriptControlObj *self, LONG v) { self->timeout = v; return S_OK; }
static HRESULT WINAPI sc_get_AllowUI(ScriptControlObj *self, VARIANT_BOOL *p) { if (!p) return E_POINTER; *p = self->allow_ui; return S_OK; }
static HRESULT WINAPI sc_put_AllowUI(ScriptControlObj *self, VARIANT_BOOL v) { self->allow_ui = v; return S_OK; }
static HRESULT WINAPI sc_get_UseSafeSubset(ScriptControlObj *self, VARIANT_BOOL *p) { if (!p) return E_POINTER; *p = self->safe_subset; return S_OK; }
static HRESULT WINAPI sc_put_UseSafeSubset(ScriptControlObj *self, VARIANT_BOOL v) { self->safe_subset = v; return S_OK; }
static HRESULT WINAPI sc_get_Modules(ScriptControlObj *self, IDispatch **p) { (void)self; if (p) *p = NULL; return E_NOTIMPL; }
static HRESULT WINAPI sc_get_Error(ScriptControlObj *self, IDispatch **p) { (void)self; if (p) *p = NULL; return E_NOTIMPL; }
static HRESULT WINAPI sc_get_CodeObject(ScriptControlObj *self, IDispatch **p) { (void)self; if (p) *p = NULL; return E_NOTIMPL; }
static HRESULT WINAPI sc_get_Procedures(ScriptControlObj *self, IDispatch **p) { (void)self; if (p) *p = NULL; return E_NOTIMPL; }
static HRESULT WINAPI sc_AboutBox(ScriptControlObj *self) { (void)self; return S_OK; }
static HRESULT WINAPI sc_AddObject(ScriptControlObj *self, BSTR n, IDispatch *o, VARIANT_BOOL m) { (void)self; (void)n; (void)o; (void)m; return S_OK; }
static HRESULT WINAPI sc_Reset(ScriptControlObj *self) { (void)self; return S_OK; }
static HRESULT WINAPI sc_AddCode(ScriptControlObj *self, BSTR code) { (void)self; (void)code; return S_OK; }
static HRESULT WINAPI sc_Eval(ScriptControlObj *self, BSTR expr, VARIANT *res) { (void)self; return eval_to_variant(expr, res); }
static HRESULT WINAPI sc_ExecuteStatement(ScriptControlObj *self, BSTR stmt) { (void)self; (void)stmt; return S_OK; }
static HRESULT WINAPI sc_Run(ScriptControlObj *self, BSTR proc, SAFEARRAY **args, VARIANT *res) {
    (void)self; (void)proc; (void)args;
    if (res) { VariantInit(res); V_VT(res) = VT_I4; V_I4(res) = 0; }
    return S_OK;
}

static HRESULT WINAPI sc_Invoke(ScriptControlObj *self, DISPID dispIdMember, REFIID riid, LCID lcid,
                                WORD wFlags, DISPPARAMS *pDispParams, VARIANT *pVarResult,
                                EXCEPINFO *pExcepInfo, UINT *puArgErr) {
    (void)riid; (void)lcid; (void)pExcepInfo; (void)puArgErr;
    if (dispIdMember == DISPID_LANGUAGE) {
        if (wFlags & (DISPATCH_PROPERTYPUT | DISPATCH_PROPERTYPUTREF)) {
            if (!pDispParams || pDispParams->cArgs < 1) return DISP_E_BADPARAMCOUNT;
            VARIANT tmp; VariantInit(&tmp);
            if (SUCCEEDED(VariantChangeType(&tmp, &pDispParams->rgvarg[0], 0, VT_BSTR))) {
                sc_put_Language(self, V_BSTR(&tmp));
                VariantClear(&tmp);
            }
            return S_OK;
        }
        if (wFlags & DISPATCH_PROPERTYGET) {
            if (pVarResult) {
                VariantInit(pVarResult);
                V_VT(pVarResult) = VT_BSTR;
                sc_get_Language(self, &V_BSTR(pVarResult));
            }
            return S_OK;
        }
    }
    if (dispIdMember == DISPID_EVAL) {
        if (!pDispParams || pDispParams->cArgs < 1) return DISP_E_BADPARAMCOUNT;
        VARIANT tmp; VariantInit(&tmp);
        HRESULT hr = VariantChangeType(&tmp, &pDispParams->rgvarg[pDispParams->cArgs - 1], 0, VT_BSTR);
        if (FAILED(hr)) return hr;
        VARIANT local; VariantInit(&local);
        hr = eval_to_variant(V_BSTR(&tmp), &local);
        VariantClear(&tmp);
        if (pVarResult) *pVarResult = local;
        else VariantClear(&local);
        return hr;
    }
    if (dispIdMember == DISPID_ADD_CODE || dispIdMember == DISPID_EXECUTE_STATEMENT ||
        dispIdMember == DISPID_RESET || dispIdMember == DISPID_ADDOBJECT || dispIdMember == DISPID_RUN) {
        if (pVarResult) { VariantInit(pVarResult); V_VT(pVarResult) = VT_I4; V_I4(pVarResult) = 0; }
        return S_OK;
    }
    if (dispIdMember == DISPID_STATE || dispIdMember == DISPID_SITEHWND || dispIdMember == DISPID_TIMEOUT ||
        dispIdMember == DISPID_ALLOWUI || dispIdMember == DISPID_USESAFESUBSET) {
        if (wFlags & (DISPATCH_PROPERTYPUT | DISPATCH_PROPERTYPUTREF)) return S_OK;
        if (pVarResult) { VariantInit(pVarResult); V_VT(pVarResult) = VT_I4; V_I4(pVarResult) = 0; }
        return S_OK;
    }
    return DISP_E_MEMBERNOTFOUND;
}

static const ScriptControlVtbl g_sc_vtbl = {
    sc_QueryInterface, sc_AddRef, sc_Release,
    sc_GetTypeInfoCount, sc_GetTypeInfo, sc_GetIDsOfNames, sc_Invoke,
    sc_get_Language, sc_put_Language,
    sc_get_State, sc_put_State,
    sc_get_SitehWnd, sc_put_SitehWnd,
    sc_get_Timeout, sc_put_Timeout,
    sc_get_AllowUI, sc_put_AllowUI,
    sc_get_UseSafeSubset, sc_put_UseSafeSubset,
    sc_get_Modules, sc_get_Error, sc_get_CodeObject, sc_get_Procedures,
    sc_AboutBox, sc_AddObject, sc_Reset, sc_AddCode, sc_Eval, sc_ExecuteStatement, sc_Run
};

/* ---------- Class Factory ---------- */
typedef struct {
    const IClassFactoryVtbl *lpVtbl;
    LONG ref;
} SCFactory;

static HRESULT WINAPI cf_QueryInterface(IClassFactory *iface, REFIID riid, void **ppv) {
    if (!ppv) return E_POINTER;
    if (IsEqualIID(riid, &IID_IUnknown) || IsEqualIID(riid, &IID_IClassFactory)) {
        *ppv = iface;
        iface->lpVtbl->AddRef(iface);
        return S_OK;
    }
    *ppv = NULL;
    return E_NOINTERFACE;
}
static ULONG WINAPI cf_AddRef(IClassFactory *iface) {
    return (ULONG)InterlockedIncrement(&((SCFactory *)iface)->ref);
}
static ULONG WINAPI cf_Release(IClassFactory *iface) {
    ULONG r = (ULONG)InterlockedDecrement(&((SCFactory *)iface)->ref);
    if (r == 0) HeapFree(GetProcessHeap(), 0, iface);
    return r;
}
static HRESULT WINAPI cf_CreateInstance(IClassFactory *iface, IUnknown *outer, REFIID riid, void **ppv) {
    (void)iface;
    if (!ppv) return E_POINTER;
    *ppv = NULL;
    if (outer) return CLASS_E_NOAGGREGATION;
    ScriptControlObj *obj = (ScriptControlObj *)HeapAlloc(GetProcessHeap(), HEAP_ZERO_MEMORY, sizeof(ScriptControlObj));
    if (!obj) return E_OUTOFMEMORY;
    obj->lpVtbl = &g_sc_vtbl;
    obj->ref = 1;
    obj->language = SysAllocString(L"");
    obj->timeout = 10000;
    obj->allow_ui = VARIANT_TRUE;
    InterlockedIncrement(&g_locks);
    HRESULT hr = sc_QueryInterface(obj, riid, ppv);
    sc_Release(obj);
    return hr;
}
static HRESULT WINAPI cf_LockServer(IClassFactory *iface, BOOL lock) {
    (void)iface;
    if (lock) InterlockedIncrement(&g_locks);
    else InterlockedDecrement(&g_locks);
    return S_OK;
}
static const IClassFactoryVtbl g_cf_vtbl = {
    cf_QueryInterface, cf_AddRef, cf_Release, cf_CreateInstance, cf_LockServer
};

/* ---------- DLL Exports ---------- */
HRESULT WINAPI DllCanUnloadNow(void) {
    return g_locks == 0 ? S_OK : S_FALSE;
}

HRESULT WINAPI DllGetClassObject(REFCLSID rclsid, REFIID riid, void **ppv) {
    if (!ppv) return E_POINTER;
    *ppv = NULL;
    if (!IsEqualCLSID(rclsid, &CLSID_ScriptControl_Local)) return CLASS_E_CLASSNOTAVAILABLE;
    SCFactory *cf = (SCFactory *)HeapAlloc(GetProcessHeap(), HEAP_ZERO_MEMORY, sizeof(SCFactory));
    if (!cf) return E_OUTOFMEMORY;
    cf->lpVtbl = &g_cf_vtbl;
    cf->ref = 1;
    HRESULT hr = cf_QueryInterface((IClassFactory *)cf, riid, ppv);
    cf_Release((IClassFactory *)cf);
    return hr;
}

static void reg_set_str(HKEY root, const WCHAR *subkey, const WCHAR *name, const WCHAR *val) {
    HKEY k = NULL;
    if (RegCreateKeyExW(root, subkey, 0, NULL, 0, KEY_WRITE, NULL, &k, NULL) == ERROR_SUCCESS) {
        RegSetValueExW(k, name, 0, REG_SZ, (const BYTE *)val, (DWORD)((lstrlenW(val) + 1) * sizeof(WCHAR)));
        RegCloseKey(k);
    }
}

HRESULT WINAPI DllRegisterServer(void) {
    WCHAR path[MAX_PATH];
    if (!GetModuleFileNameW(g_hmod, path, MAX_PATH)) return E_FAIL;
    const WCHAR *clsid = L"{0E59F1D5-1FBE-11D0-8FF2-00A0D10038BC}";
    reg_set_str(HKEY_CLASSES_ROOT, L"CLSID\\{0E59F1D5-1FBE-11D0-8FF2-00A0D10038BC}", NULL, L"ScriptControl Object");
    reg_set_str(HKEY_CLASSES_ROOT, L"CLSID\\{0E59F1D5-1FBE-11D0-8FF2-00A0D10038BC}\\InprocServer32", NULL, path);
    reg_set_str(HKEY_CLASSES_ROOT, L"CLSID\\{0E59F1D5-1FBE-11D0-8FF2-00A0D10038BC}\\InprocServer32", L"ThreadingModel", L"Apartment");
    reg_set_str(HKEY_CLASSES_ROOT, L"CLSID\\{0E59F1D5-1FBE-11D0-8FF2-00A0D10038BC}\\ProgID", NULL, L"MSScriptControl.ScriptControl.1");
    reg_set_str(HKEY_CLASSES_ROOT, L"MSScriptControl.ScriptControl\\CLSID", NULL, clsid);
    reg_set_str(HKEY_CLASSES_ROOT, L"MSScriptControl.ScriptControl.1\\CLSID", NULL, clsid);
    reg_set_str(HKEY_CLASSES_ROOT, L"ScriptControl\\CLSID", NULL, clsid);
    return S_OK;
}

HRESULT WINAPI DllUnregisterServer(void) {
    return S_OK;
}

BOOL WINAPI DllMain(HINSTANCE inst, DWORD reason, LPVOID reserved) {
    (void)reserved;
    if (reason == DLL_PROCESS_ATTACH) {
        g_hmod = inst;
        DisableThreadLibraryCalls(inst);
    }
    return TRUE;
}
