#define COBJMACROS
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <objbase.h>
#include <oleauto.h>
#include <sapi.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdint.h>
#include <wchar.h>

#define CHECK(expr) do {if(!(expr)){fprintf(stderr,"FAIL line %d: %s\n",__LINE__,#expr);return 1;}}while(0)
#define FN(module,name,type) ((type)(void *)GetProcAddress((module),(name)))
typedef unsigned long (WINAPI *NvdaSpeak)(const wchar_t *);
typedef unsigned long (WINAPI *NvdaStatus)(unsigned char *);
typedef unsigned long (WINAPI *NvdaCancel)(void);
typedef unsigned long (WINAPI *NvdaMark)(const wchar_t *);
typedef unsigned long (WINAPI *NvdaSetMark)(NvdaMark);
typedef unsigned long (WINAPI *NvdaSsml)(const wchar_t *,int,int,int);
typedef void (__cdecl *TolkLoad)(void);
typedef bool (__cdecl *TolkSpeak)(const wchar_t *,bool);
typedef bool (__cdecl *TolkBool)(void);
static int marks;
static unsigned long WINAPI mark(const wchar_t *name) {
    if(name && wcscmp(name,L"test-mark")==0)marks++;
    return 0;
}
static const GUID voice_clsid={0x96749377,0x3391,0x11d2,{0x9e,0xe3,0x00,0xc0,0x4f,0x79,0x73,0x96}};
static const GUID voice_iid={0x6c44df74,0x72b9,0x4992,{0xa1,0xec,0xef,0x99,0x6e,0x04,0x22,0xd4}};
static double elapsed_us(LARGE_INTEGER begin) {
    LARGE_INTEGER end,freq;QueryPerformanceCounter(&end);QueryPerformanceFrequency(&freq);
    return (double)(end.QuadPart-begin.QuadPart)*1000000.0/(double)freq.QuadPart;
}
int main(int argc,char **argv) {
    CHECK(argc==5);
    HMODULE sral=LoadLibraryA(argv[4]);
    CHECK(sral);
    typedef bool (__cdecl *Init)(int);
    typedef bool (__cdecl *Say)(const char *,bool);
    typedef bool (__cdecl *Control)(void);
    typedef void *(__cdecl *Render)(const char *,uint64_t *,int *,int *,int *);
    typedef void (__cdecl *ReleasePcm)(void *);
    Init init=FN(sral,"SRAL_Initialize",Init);
    Say say=FN(sral,"SRAL_Speak",Say);
    Control pauseSpeech=FN(sral,"SRAL_PauseSpeech",Control);
    Control resumeSpeech=FN(sral,"SRAL_ResumeSpeech",Control);
    Control stopSpeech=FN(sral,"SRAL_StopSpeech",Control);
    Render render=FN(sral,"SRAL_SpeakToMemory",Render);
    ReleasePcm releasePcm=FN(sral,"SRAL_free",ReleasePcm);
    CHECK(init && say && pauseSpeech && resumeSpeech && stopSpeech && render && releasePcm);
    CHECK(init(0) && say("SRAL live speech",true) && pauseSpeech() && resumeSpeech());
    uint64_t size=0;
    int channels=0,rate=0,bits=0;
    unsigned char *pcm=render("PCM test",&size,&channels,&rate,&bits);
    CHECK(pcm && size==4 && channels==1 && rate==24000 && bits==16 && pcm[0]==1 && pcm[3]==4);
    releasePcm(pcm);
    CHECK(stopSpeech());
    puts("PASS SRAL pause, resume and PCM memory");

    HMODULE nvda=LoadLibraryA(argv[1]);
    HMODULE tolk=LoadLibraryA(argv[2]);
    CHECK(nvda && tolk);
    NvdaSpeak speak=FN(nvda,"nvdaController_speakText",NvdaSpeak);
    NvdaStatus status=FN(nvda,"nvdaController_isSpeaking",NvdaStatus);
    NvdaCancel cancel=FN(nvda,"nvdaController_cancelSpeech",NvdaCancel);
    NvdaSetMark setMark=FN(nvda,"nvdaController_setOnSsmlMarkReachedCallback",NvdaSetMark);
    NvdaSsml ssml=FN(nvda,"nvdaController_speakSsml",NvdaSsml);
    CHECK(speak && status && cancel && setMark && ssml);
    unsigned char out[2]={0,0xA5};
    CHECK(status(out)==0 && out[0]==0 && out[1]==0xA5);
    LARGE_INTEGER tick;QueryPerformanceCounter(&tick);
    CHECK(speak(L"NVDA pending")==0);
    printf("TIMING nvda_speak_ack %.3f\n",elapsed_us(tick));
    CHECK(status(out)==0 && out[0]==1 && out[1]==0xA5);
    QueryPerformanceCounter(&tick);
    CHECK(cancel()==0);
    printf("TIMING nvda_cancel_ack %.3f\n",elapsed_us(tick));
    CHECK(status(out)==0 && out[0]==0);
    CHECK(setMark(mark)==0);
    ULONGLONG before=GetTickCount64();
    CHECK(ssml(L"<speak>before<mark name=\"test-mark\"/>after</speak>",-1,0,0)==0);
    CHECK(marks==1 && GetTickCount64()-before>=60);
    CHECK(status(out)==0 && out[0]==0);
    CHECK(ssml(L"<speak>async<mark name=\"test-mark\"/></speak>",-1,0,1)==0);
    CHECK(marks==1);
    CHECK(cancel()==0);
    TolkLoad load=FN(tolk,"Tolk_Load",TolkLoad);
    TolkSpeak tspeak=FN(tolk,"Tolk_Speak",TolkSpeak);
    TolkBool tstatus=FN(tolk,"Tolk_IsSpeaking",TolkBool);
    TolkBool silence=FN(tolk,"Tolk_Silence",TolkBool);
    CHECK(load && tspeak && tstatus && silence);
    load();
    QueryPerformanceCounter(&tick);
    CHECK(tspeak(L"Tolk pending",false));
    printf("TIMING tolk_speak_ack %.3f\n",elapsed_us(tick));
    CHECK(tstatus());
    QueryPerformanceCounter(&tick);
    CHECK(silence());
    printf("TIMING tolk_cancel_ack %.3f\n",elapsed_us(tick));
    CHECK(!tstatus());
    HRESULT hr=CoInitializeEx(NULL,COINIT_MULTITHREADED);
    CHECK(SUCCEEDED(hr));
    CLSID from_progid;
    CHECK(SUCCEEDED(CLSIDFromProgID(L"SAPI.SpVoice",&from_progid)));
    CHECK(IsEqualCLSID(&from_progid,&voice_clsid));
    ISpVoice *voice=NULL;
    CHECK(SUCCEEDED(CoCreateInstance(&voice_clsid,NULL,CLSCTX_INPROC_SERVER,&voice_iid,(void **)&voice)) && voice);
    IDispatch *dispatch=NULL;
    CHECK(SUCCEEDED(CoCreateInstance(&from_progid,NULL,CLSCTX_INPROC_SERVER,&IID_IDispatch,(void **)&dispatch)) && dispatch);
    LPOLESTR speak_name=L"Speak";
    DISPID dispid=0;
    CHECK(SUCCEEDED(IDispatch_GetIDsOfNames(dispatch,&IID_NULL,&speak_name,1,LOCALE_USER_DEFAULT,&dispid)));
    VARIANTARG args[2];VariantInit(&args[0]);VariantInit(&args[1]);
    V_VT(&args[0])=VT_I4;V_I4(&args[0])=0;
    V_VT(&args[1])=VT_BSTR;V_BSTR(&args[1])=SysAllocString(L"SAPI Automation activation");
    DISPPARAMS params={args,NULL,2,0};
    VARIANT result;VariantInit(&result);
    CHECK(SUCCEEDED(IDispatch_Invoke(dispatch,dispid,&IID_NULL,LOCALE_USER_DEFAULT,DISPATCH_METHOD,&params,&result,NULL,NULL)));
    VariantClear(&result);VariantClear(&args[1]);
    UINT tinfo_count=0;
    CHECK(SUCCEEDED(IDispatch_GetTypeInfoCount(dispatch,&tinfo_count)) && tinfo_count==1);
    ITypeInfo *tinfo=NULL;
    CHECK(SUCCEEDED(IDispatch_GetTypeInfo(dispatch,0,LOCALE_USER_DEFAULT,&tinfo)) && tinfo!=NULL);
    TYPEATTR *tattr=NULL;
    CHECK(SUCCEEDED(ITypeInfo_GetTypeAttr(tinfo,&tattr)) && tattr!=NULL && tattr->cFuncs>0);
    for(UINT fi=0;fi<tattr->cFuncs;fi++) {
        FUNCDESC *fd=NULL;
        CHECK(SUCCEEDED(ITypeInfo_GetFuncDesc(tinfo,fi,&fd)) && fd!=NULL);
        BSTR names[4]={NULL,NULL,NULL,NULL};
        UINT name_count=0;
        CHECK(SUCCEEDED(ITypeInfo_GetNames(tinfo,fd->memid,names,4,&name_count)) && name_count>=1);
        for(UINT ni=0;ni<name_count;ni++) SysFreeString(names[ni]);
        ITypeInfo_ReleaseFuncDesc(tinfo,fd);
    }
    ITypeInfo_ReleaseTypeAttr(tinfo,tattr);
    ITypeLib *tlib=NULL;
    UINT tlib_idx=999;
    CHECK(SUCCEEDED(ITypeInfo_GetContainingTypeLib(tinfo,&tlib,&tlib_idx)) && tlib!=NULL && tlib_idx==0);
    TLIBATTR *lattr=NULL;
    CHECK(SUCCEEDED(ITypeLib_GetLibAttr(tlib,&lattr)) && lattr!=NULL && lattr->wMajorVerNum==5);
    GUID lib_guid=lattr->guid;
    WORD lib_major=lattr->wMajorVerNum;
    WORD lib_minor=lattr->wMinorVerNum;
    LCID lib_lcid=lattr->lcid;
    ITypeLib_ReleaseTLibAttr(tlib,lattr);
    ITypeLib_Release(tlib);
    ITypeInfo_Release(tinfo);
    ITypeLib *reg_tlib=NULL;
    CHECK(SUCCEEDED(LoadRegTypeLib(&lib_guid,lib_major,lib_minor,lib_lcid,&reg_tlib)) && reg_tlib!=NULL);
    UINT reg_count=ITypeLib_GetTypeInfoCount(reg_tlib);
    CHECK(reg_count==5);
    for(UINT ri=0;ri<reg_count;ri++) {
        ITypeInfo *rti=NULL;
        CHECK(SUCCEEDED(ITypeLib_GetTypeInfo(reg_tlib,ri,&rti)) && rti!=NULL);
        TYPEATTR *rtattr=NULL;
        CHECK(SUCCEEDED(ITypeInfo_GetTypeAttr(rti,&rtattr)) && rtattr!=NULL);
        for(UINT fi=0;fi<rtattr->cFuncs;fi++) {
            FUNCDESC *fd=NULL;
            CHECK(SUCCEEDED(ITypeInfo_GetFuncDesc(rti,fi,&fd)) && fd!=NULL && fd->cScodes==0);
            for(SHORT pi=0;pi<fd->cParams;pi++) {
                CHECK((fd->lprgelemdescParam[pi].paramdesc.wParamFlags & PARAMFLAG_FHASDEFAULT)==0);
            }
            BSTR names[4]={NULL,NULL,NULL,NULL};
            UINT name_count=0;
            CHECK(SUCCEEDED(ITypeInfo_GetNames(rti,fd->memid,names,4,&name_count)) && name_count>=1);
            for(UINT ni=0;ni<name_count;ni++) SysFreeString(names[ni]);
            ITypeInfo_ReleaseFuncDesc(rti,fd);
        }
        ITypeInfo_ReleaseTypeAttr(rti,rtattr);
        ITypeInfo_Release(rti);
    }
    ITypeLib_Release(reg_tlib);
    LPOLESTR get_voices_name=L"GetVoices";
    DISPID gv_id=0;
    CHECK(SUCCEEDED(IDispatch_GetIDsOfNames(dispatch,&IID_NULL,&get_voices_name,1,LOCALE_USER_DEFAULT,&gv_id)));
    DISPPARAMS no_args={NULL,NULL,0,0};
    CHECK(IDispatch_Invoke(dispatch,gv_id,&IID_NULL,LOCALE_USER_DEFAULT,DISPATCH_PROPERTYGET,&no_args,&result,NULL,NULL)==DISP_E_MEMBERNOTFOUND);
    CHECK(SUCCEEDED(IDispatch_Invoke(dispatch,gv_id,&IID_NULL,LOCALE_USER_DEFAULT,DISPATCH_METHOD,&no_args,&result,NULL,NULL)));
    CHECK(V_VT(&result)==VT_DISPATCH && V_DISPATCH(&result)!=NULL);
    IDispatch *toks=V_DISPATCH(&result);IDispatch_AddRef(toks);VariantClear(&result);
    LPOLESTR item_name=L"Item";
    DISPID item_id=0;
    CHECK(SUCCEEDED(IDispatch_GetIDsOfNames(toks,&IID_NULL,&item_name,1,LOCALE_USER_DEFAULT,&item_id)));
    CHECK(IDispatch_Invoke(toks,item_id,&IID_NULL,LOCALE_USER_DEFAULT,DISPATCH_PROPERTYGET,&no_args,&result,NULL,NULL)==DISP_E_MEMBERNOTFOUND);
    VARIANTARG idx_arg;VariantInit(&idx_arg);V_VT(&idx_arg)=VT_I4;V_I4(&idx_arg)=0;
    DISPPARAMS item_params={&idx_arg,NULL,1,0};
    CHECK(SUCCEEDED(IDispatch_Invoke(toks,item_id,&IID_NULL,LOCALE_USER_DEFAULT,DISPATCH_METHOD,&item_params,&result,NULL,NULL)));
    CHECK(V_VT(&result)==VT_DISPATCH && V_DISPATCH(&result)!=NULL);
    IDispatch *tok=V_DISPATCH(&result);IDispatch_AddRef(tok);VariantClear(&result);IDispatch_Release(toks);
    LPOLESTR desc_name=L"GetDescription";
    DISPID desc_id=0;
    CHECK(SUCCEEDED(IDispatch_GetIDsOfNames(tok,&IID_NULL,&desc_name,1,LOCALE_USER_DEFAULT,&desc_id)));
    CHECK(IDispatch_Invoke(tok,desc_id,&IID_NULL,LOCALE_USER_DEFAULT,DISPATCH_PROPERTYGET,&no_args,&result,NULL,NULL)==DISP_E_MEMBERNOTFOUND);
    CHECK(SUCCEEDED(IDispatch_Invoke(tok,desc_id,&IID_NULL,LOCALE_USER_DEFAULT,DISPATCH_METHOD,&no_args,&result,NULL,NULL)));
    CHECK(V_VT(&result)==VT_BSTR && V_BSTR(&result)!=NULL && V_BSTR(&result)[0]!=0);
    VariantClear(&result);IDispatch_Release(tok);IDispatch_Release(dispatch);
    IStream *textStream=NULL;
    CHECK(SUCCEEDED(CreateStreamOnHGlobal(NULL,TRUE,&textStream)));
    const wchar_t sample[]=L"Stream test";
    ULONG written=0;
    CHECK(SUCCEEDED(IStream_Write(textStream,sample,sizeof(sample),&written)) && written==sizeof(sample));
    LARGE_INTEGER zero={0};
    CHECK(SUCCEEDED(IStream_Seek(textStream,zero,STREAM_SEEK_SET,NULL)));
    CHECK(ISpVoice_SpeakStream(voice,textStream,0,NULL)==S_OK);
    IStream_Release(textStream);
    CHECK(SUCCEEDED(ISpVoice_Speak(voice,L"SAPI pending",SPF_ASYNC,NULL)));
    CHECK(ISpVoice_WaitUntilDone(voice,10)==S_FALSE);
    QueryPerformanceCounter(&tick);
    CHECK(ISpVoice_WaitUntilDone(voice,5000)==S_OK);
    printf("TIMING sapi_simulated_completion_wait %.3f\n",elapsed_us(tick));
    CHECK(SUCCEEDED(ISpVoice_Speak(voice,L"SAPI cancel",SPF_ASYNC,NULL)));
    QueryPerformanceCounter(&tick);
    CHECK(SUCCEEDED(ISpVoice_Speak(voice,NULL,SPF_PURGEBEFORESPEAK,NULL)));
    printf("TIMING sapi_purge_ack %.3f\n",elapsed_us(tick));
    CHECK(ISpVoice_WaitUntilDone(voice,5000)==S_OK);
    ISpVoice_Release(voice);
    CoUninitialize();
    puts("PASS NVDA Controller v3 ABI, synchronous marks, Tolk busy/cancel, SAPI COM ProgID/CoCreateInstance/IDispatch wait and purge");
    return 0;
}
