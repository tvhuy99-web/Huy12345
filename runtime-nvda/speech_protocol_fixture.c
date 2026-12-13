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
#include <string.h>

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
// Delegate IStream to a real COM memory stream. The format wrapper lives
// until the test releases the voice's output.
static IStream *memory;
static const GUID streamFormatId={0xbed530be,0x2606,0x4f4d,{0xa1,0xc0,0x54,0xc5,0xcd,0xa5,0x56,0x6f}};
static HRESULT STDMETHODCALLTYPE format_query(ISpStreamFormat *self,REFIID iid,void **out) {
    if(IsEqualIID(iid,&streamFormatId) || IsEqualIID(iid,&IID_IUnknown)) {
        *out=self;
        return S_OK;
    }
    return IStream_QueryInterface(memory,iid,out);
}
static ULONG STDMETHODCALLTYPE format_ref(ISpStreamFormat *self) {(void)self;return 1;}
static HRESULT STDMETHODCALLTYPE format_get(ISpStreamFormat *self,GUID *id,WAVEFORMATEX **fmt) {
    (void)self;
    *id=GUID_NULL;
    *fmt=CoTaskMemAlloc(sizeof(**fmt));
    if(!*fmt)return E_OUTOFMEMORY;
    **fmt=(WAVEFORMATEX){WAVE_FORMAT_PCM,2,24000,96000,4,16,0};
    return S_OK;
}
static ISpStreamFormatVtbl formatMethods={
    .QueryInterface=format_query,.AddRef=format_ref,.Release=format_ref,.GetFormat=format_get
};
int main(int argc,char **argv) {
    CHECK(argc==8);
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
    typedef bool (__cdecl *SayEx)(int,const char *,bool);
    typedef bool (__cdecl *EngineControl)(int);
    typedef bool (__cdecl *SetParam)(int,int,const void *);
    typedef void (__cdecl *Delay)(int);
    SayEx sayEx=FN(sral,"SRAL_SpeakEx",SayEx);
    SayEx xmlEx=FN(sral,"SRAL_SpeakSsmlEx",SayEx);
    EngineControl stopEx=FN(sral,"SRAL_StopSpeechEx",EngineControl);
    EngineControl busyEx=FN(sral,"SRAL_IsSpeakingEx",EngineControl);
    EngineControl exclude=FN(sral,"SRAL_SetEnginesExclude",EngineControl);
    SetParam setParam=FN(sral,"SRAL_SetEngineParameter",SetParam);
    Delay delay=FN(sral,"SRAL_Delay",Delay);
    CHECK(sayEx && xmlEx && stopEx && busyEx && exclude && setParam && delay);
    int enabled=1,speed=67,gain=0;
    CHECK(!sayEx(2048,"unsupported",true) && !stopEx(66));
    CHECK(exclude(64) && setParam(64,0,&speed) && setParam(64,7,&enabled));
    delay(340);
    CHECK(sayEx(64,"AB+1",true) && say("NVDA separately",false));
    CHECK(busyEx(2) && busyEx(64) && stopEx(2) && !busyEx(2) && busyEx(64));
    CHECK(stopEx(64) && exclude(0));
    CHECK(xmlEx(2,"<speak>HP&#58; 5<break/>A &amp; B<![CDATA[ > 2]]></speak>",true));
    CHECK(stopSpeech() && setParam(2,1,&gain));
    pcm=render("PCM test",&size,&channels,&rate,&bits);
    CHECK(pcm && size==4 && pcm[0]==0 && pcm[1]==0 && pcm[2]==0 && pcm[3]==0);
    releasePcm(pcm);
    typedef bool (__cdecl *GetParam)(int,int,void *);
    typedef struct { int index; const char *name,*language,*gender,*vendor; } VoiceInfo;
    GetParam getParam=FN(sral,"SRAL_GetEngineParameter",GetParam);
    int voiceCount=0,choice=1,badVoice=3;
    VoiceInfo *catalog=NULL;
    CHECK(getParam && getParam(2,4,&voiceCount) && voiceCount==3);
    CHECK(getParam(2,3,&catalog) && catalog && !strcmp(catalog[1].name,"Lan \"A\""));
    CHECK(catalog[2].index==2 && !strcmp(catalog[2].language,"en-US"));
    releasePcm(catalog);
    CHECK(setParam(2,2,&choice) && !setParam(2,2,&badVoice));
    CHECK(say("voice selection",true));
    CHECK(xmlEx(2,"<prosody rate='fast'>Go</prosody>",true) && stopSpeech());
    puts("PASS SRAL voice discovery, per-engine controls, SSML, delayed spelling and PCM gain");

    HMODULE us=LoadLibraryA(argv[5]);
    CHECK(us);
    typedef int (__cdecl *UsSay)(const wchar_t *,int);
    typedef int (__cdecl *UsSet)(int,int);
    typedef int (__cdecl *UsValue)(int);
    typedef int (__cdecl *UsStop)(void);
    typedef int (__cdecl *UsString)(int,const char *);
    UsSay usSay=FN(us,"speechSay",UsSay);
    UsSet usSet=FN(us,"speechSetValue",UsSet);
    UsValue usGet=FN(us,"speechGetValue",UsValue);
    UsStop usStop=FN(us,"speechStop",UsStop);
    UsString usString=FN(us,"speechSetStringA",UsString);
    CHECK(usSay && usSet && usGet && usStop && usString);
    CHECK(usString(0x40000,"SAPI 5") && usGet(0x40000)==1 && !usString(0x40000,"missing"));
    CHECK(usSet(0x10000,2) && usGet(0x10000)==2 && usGet(0x20000)==1);
    CHECK(!usSet(0x10000,3) && usSet(0x20000,0) && usGet(0x10000)==0);
    CHECK(usSet(8,74) && usSet(4,63) && usSet(0,29));
    wchar_t longText[11001];
    for(int i=0;i<11000;i++)longText[i]=L'a';
    longText[2999]=0xd83c;longText[3000]=0xdfb2;longText[11000]=0;
    CHECK(usSay(longText,1) && usGet(18) && !usSet(20,1));
    CHECK(usStop() && !usGet(18) && usSet(20,1));
    puts("PASS UniversalSpeech engine, pitch, Unicode chunks and wait timeout");

    HMODULE boy=LoadLibraryA(argv[6]),zdsr=LoadLibraryA(argv[7]);
    CHECK(boy && zdsr);
    typedef int (WINAPI *BoyInit)(const wchar_t *);
    typedef int (WINAPI *BoySay)(const char *,BOOL,BOOL,BOOL,void *);
    typedef int (WINAPI *BoyPause)(int);
    typedef void (WINAPI *ReaderStop)(void);
    BoyInit binit=FN(boy,"BoyCtrlInitialize",BoyInit);
    BoySay bsay=FN(boy,"BoyCtrlSpeakU8",BoySay);
    BoyPause bpause=FN(boy,"BoyCtrlPauseScreenReader",BoyPause);
    ReaderStop bclose=FN(boy,"BoyCtrlUninitialize",ReaderStop);
    CHECK(binit && bsay && bpause && bclose);
    CHECK(binit(NULL)==0 && bpause(-1)!=0 && bpause(300)==0);
    CHECK(bsay("UTF-8 \xc4\x91",FALSE,TRUE,FALSE,NULL)==0 && bpause(0)==0);
    bclose();
    typedef int (WINAPI *ZInit)(int,const wchar_t *,BOOL);
    typedef int (WINAPI *ZSay)(const wchar_t *,BOOL);
    typedef int (WINAPI *ZState)(void);
    ZInit zinit=FN(zdsr,"InitTTS",ZInit);
    ZSay zsay=FN(zdsr,"Speak",ZSay);
    ZState zstate=FN(zdsr,"GetSpeakState",ZState);
    ReaderStop zstop=FN(zdsr,"StopSpeak",ReaderStop);
    CHECK(zinit && zsay && zstate && zstop);
    CHECK(zinit(0,NULL,FALSE)==0 && zstate()==3 && zsay(L"ZDSR pending",TRUE)==0 && zstate()==2);
    zstop();
    CHECK(zstate()==3);
    puts("PASS BoyCtrl timed pause, UTF-8 and ZDSR busy/idle");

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
    ISpStreamFormat *defaultOutput=NULL;
    CHECK(ISpVoice_GetOutputStream(voice,&defaultOutput)==S_OK && defaultOutput);
    GUID defaultId={0};
    WAVEFORMATEX *format=NULL;
    CHECK(ISpStreamFormat_GetFormat(defaultOutput,&defaultId,&format)==S_OK && format);
    CHECK(format->nChannels==1 && format->nSamplesPerSec==24000 && format->wBitsPerSample==16);
    CoTaskMemFree(format);
    ISpStreamFormat_Release(defaultOutput);
    const GUID memClass={0x5fb7ef7d,0xdff4,0x468a,{0xb6,0xb7,0x2f,0xcb,0xd1,0x88,0xf9,0x94}};
    const GUID streamId={0x12e3cca9,0x7518,0x44c5,{0xa5,0xe7,0xba,0x5a,0x79,0xcb,0x92,0x9e}};
    ISpStream *gameMemory=NULL;
    CHECK(CoCreateInstance(&memClass,NULL,CLSCTX_INPROC_SERVER,&streamId,(void **)&gameMemory)==S_OK);
    CHECK(ISpVoice_SetOutput(voice,(IUnknown *)gameMemory,TRUE)==S_OK);
    CHECK(ISpVoice_Speak(voice,L"<pitch absmiddle=\"2\"/>",SPF_IS_XML|SPF_PERSIST_XML|SPF_ASYNC,NULL)==S_OK);
    CHECK(ISpVoice_Speak(voice,L"PCM test",SPF_IS_NOT_XML,NULL)==S_OK);
    LARGE_INTEGER origin={0};
    ULARGE_INTEGER endPos={0};
    CHECK(ISpStream_Seek(gameMemory,origin,STREAM_SEEK_END,&endPos)==S_OK && endPos.QuadPart==4);
    CHECK(ISpVoice_SetOutput(voice,NULL,TRUE)==S_OK);
    ISpStream_Release(gameMemory);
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
    VARIANTARG idx_arg;VariantInit(&idx_arg);V_VT(&idx_arg)=VT_I4;V_I4(&idx_arg)=2;
    DISPPARAMS item_params={&idx_arg,NULL,1,0};
    CHECK(SUCCEEDED(IDispatch_Invoke(toks,item_id,&IID_NULL,LOCALE_USER_DEFAULT,DISPATCH_METHOD,&item_params,&result,NULL,NULL)));
    CHECK(V_VT(&result)==VT_DISPATCH && V_DISPATCH(&result)!=NULL);
    IDispatch *tok=V_DISPATCH(&result);IDispatch_AddRef(tok);VariantClear(&result);IDispatch_Release(toks);
    LPOLESTR desc_name=L"GetDescription";
    DISPID desc_id=0;
    CHECK(SUCCEEDED(IDispatch_GetIDsOfNames(tok,&IID_NULL,&desc_name,1,LOCALE_USER_DEFAULT,&desc_id)));
    CHECK(IDispatch_Invoke(tok,desc_id,&IID_NULL,LOCALE_USER_DEFAULT,DISPATCH_PROPERTYGET,&no_args,&result,NULL,NULL)==DISP_E_MEMBERNOTFOUND);
    CHECK(SUCCEEDED(IDispatch_Invoke(tok,desc_id,&IID_NULL,LOCALE_USER_DEFAULT,DISPATCH_METHOD,&no_args,&result,NULL,NULL)));
    CHECK(V_VT(&result)==VT_BSTR && V_BSTR(&result)!=NULL && !wcscmp(V_BSTR(&result),L"English B"));
    LPOLESTR voice_name=L"Voice";
    DISPID voiceProperty=0,propertyPut=DISPID_PROPERTYPUT;
    CHECK(SUCCEEDED(IDispatch_GetIDsOfNames(dispatch,&IID_NULL,&voice_name,1,LOCALE_USER_DEFAULT,&voiceProperty)));
    VARIANTARG selected;VariantInit(&selected);V_VT(&selected)=VT_DISPATCH;V_DISPATCH(&selected)=tok;
    DISPPARAMS setVoice={&selected,&propertyPut,1,1};
    CHECK(SUCCEEDED(IDispatch_Invoke(dispatch,voiceProperty,&IID_NULL,LOCALE_USER_DEFAULT,DISPATCH_PROPERTYPUTREF,
                                      &setVoice,NULL,NULL,NULL)));
    V_VT(&args[1])=VT_BSTR;V_BSTR(&args[1])=SysAllocString(L"SAPI voice selection");
    CHECK(IDispatch_Invoke(dispatch,dispid,&IID_NULL,LOCALE_USER_DEFAULT,DISPATCH_METHOD,&params,NULL,NULL,NULL)==S_OK);
    VariantClear(&args[1]);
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
    wchar_t dir[MAX_PATH],path[MAX_PATH];
    DWORD dirlen=GetTempPathW(MAX_PATH,dir);
    CHECK(dirlen && dirlen<MAX_PATH && GetTempFileNameW(dir,L"tts",0,path));
    HANDLE dialogue=CreateFileW(path,GENERIC_WRITE,0,NULL,CREATE_ALWAYS,FILE_ATTRIBUTE_NORMAL,NULL);
    CHECK(dialogue!=INVALID_HANDLE_VALUE);
    const char line[]="\xef\xbb\xbf" "File dialogue";
    DWORD fileBytes=0;
    CHECK(WriteFile(dialogue,line,sizeof(line)-1,&fileBytes,NULL) && fileBytes==sizeof(line)-1);
    CloseHandle(dialogue);
    HRESULT fileResult=ISpVoice_Speak(voice,path,SPF_IS_FILENAME,NULL);
    DeleteFileW(path);
    CHECK(fileResult==S_OK && FAILED(ISpVoice_Speak(voice,path,SPF_IS_FILENAME,NULL)));
    CHECK(SUCCEEDED(CreateStreamOnHGlobal(NULL,TRUE,&memory)));
    ISpStreamFormat output={&formatMethods};
    CHECK(ISpVoice_SetOutput(voice,(IUnknown *)&output,FALSE)==S_OK);
    CHECK(ISpVoice_Speak(voice,L"PCM test",SPF_ASYNC,NULL)==S_OK);
    CHECK(ISpVoice_WaitUntilDone(voice,5000)==S_OK);
    CHECK(ISpVoice_SetOutput(voice,NULL,FALSE)==S_OK);
    CHECK(SUCCEEDED(IStream_Seek(memory,zero,STREAM_SEEK_SET,NULL)));
    unsigned char stereo[8]={0},expectedPcm[8]={1,2,1,2,3,4,3,4};
    ULONG bytesRead=0;
    CHECK(IStream_Read(memory,stereo,8,&bytesRead)==S_OK && bytesRead==8 && !memcmp(stereo,expectedPcm,8));
    IStream_Release(memory);
    CHECK(ISpVoice_Speak(voice,L"<speak>HP&#x3A; 1<break/>2</speak>",0,NULL)==S_OK);
    ULONGLONG boundaries=(1ULL<<SPEI_START_INPUT_STREAM)|(1ULL<<SPEI_END_INPUT_STREAM);
    CHECK(ISpVoice_SetNotifyWin32Event(voice)==S_OK);
    CHECK(ISpVoice_SetInterest(voice,boundaries,boundaries)==S_OK);
    CHECK(ISpVoice_WaitForNotifyEvent(voice,0)==S_FALSE);
    ULONG boundaryStream=0,boundaryCount=0;
    CHECK(ISpVoice_Speak(voice,L"<Enter>",SPF_IS_NOT_XML,&boundaryStream)==S_OK);
    CHECK(ISpVoice_WaitForNotifyEvent(voice,500)==S_OK);
    SPEVENTSOURCEINFO eventInfo={0};
    CHECK(ISpVoice_GetInfo(voice,&eventInfo)==S_OK && eventInfo.ulCount==2);
    SPEVENT boundaryEvents[2];
    CHECK(ISpVoice_GetEvents(voice,2,boundaryEvents,&boundaryCount)==S_OK && boundaryCount==2);
    CHECK(boundaryEvents[0].eEventId==SPEI_START_INPUT_STREAM && boundaryEvents[0].ulStreamNum==boundaryStream);
    CHECK(boundaryEvents[1].eEventId==SPEI_END_INPUT_STREAM && boundaryEvents[1].ulStreamNum==boundaryStream);
    CHECK(ISpVoice_GetEvents(voice,1,boundaryEvents,&boundaryCount)==S_FALSE && boundaryCount==0);
    CHECK(ISpVoice_Speak(voice,L"One. Two.",SPF_ASYNC,NULL)==S_OK);
    CHECK(ISpVoice_WaitForNotifyEvent(voice,2000)==S_OK);
    ULONG skipped=0;
    CHECK(ISpVoice_Skip(voice,L"Sentence",1,&skipped)==S_OK && skipped==1);
    CHECK(ISpVoice_Skip(voice,L"word",1,&skipped)==E_INVALIDARG);
    CHECK(ISpVoice_WaitUntilDone(voice,5000)==S_OK);
    CHECK(ISpVoice_SetInterest(voice,0,0)==S_OK);
    CHECK(ISpVoice_Pause(voice)==S_OK && ISpVoice_SetRate(voice,2)==S_OK);
    CHECK(ISpVoice_Speak(voice,L"rate snapshot",SPF_ASYNC,NULL)==S_OK);
    CHECK(ISpVoice_SetRate(voice,-2)==S_OK && ISpVoice_Resume(voice)==S_OK);
    CHECK(ISpVoice_WaitUntilDone(voice,5000)==S_OK);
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
