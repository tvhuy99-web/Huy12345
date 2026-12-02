/* SPDX-License-Identifier: MIT
 * Exercise the shipped DLL ABI against a controlled callback-status host.
 * This fixture never treats elapsed text length as speech completion.
 */
#define COBJMACROS
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <objbase.h>
#include <sapi.h>
#include <stdbool.h>
#include <stdio.h>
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
typedef HRESULT (WINAPI *GetFactory)(REFCLSID,REFIID,void **);
static int marks;
static unsigned long WINAPI mark(const wchar_t *name) {
    if(name && wcscmp(name,L"test-mark")==0)marks++;
    return 0;
}
static const GUID voice_clsid={0x96749377,0x3391,0x11d2,{0x9e,0xe3,0x00,0xc0,0x4f,0x79,0x73,0x96}};
static const GUID voice_iid={0x6c44df74,0x72b9,0x4992,{0xa1,0xec,0xef,0x99,0x6e,0x04,0x22,0xd4}};
int main(int argc,char **argv) {
    CHECK(argc==4);
    HMODULE nvda=LoadLibraryA(argv[1]);
    HMODULE tolk=LoadLibraryA(argv[2]);
    HMODULE sapi=LoadLibraryA(argv[3]);
    CHECK(nvda && tolk && sapi);
    NvdaSpeak speak=FN(nvda,"nvdaController_speakText",NvdaSpeak);
    NvdaStatus status=FN(nvda,"nvdaController_isSpeaking",NvdaStatus);
    NvdaCancel cancel=FN(nvda,"nvdaController_cancelSpeech",NvdaCancel);
    NvdaSetMark setMark=FN(nvda,"nvdaController_setOnSsmlMarkReachedCallback",NvdaSetMark);
    NvdaSsml ssml=FN(nvda,"nvdaController_speakSsml",NvdaSsml);
    CHECK(speak && status && cancel && setMark && ssml);
    unsigned char out[2]={0,0xA5};
    CHECK(status(out)==0 && out[0]==0 && out[1]==0xA5);
    CHECK(speak(L"NVDA pending")==0);
    CHECK(status(out)==0 && out[0]==1 && out[1]==0xA5);
    CHECK(cancel()==0 && status(out)==0 && out[0]==0);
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
    CHECK(tspeak(L"Tolk pending",false) && tstatus());
    CHECK(silence() && !tstatus());
    HRESULT hr=CoInitializeEx(NULL,COINIT_MULTITHREADED);
    CHECK(SUCCEEDED(hr));
    GetFactory getFactory=FN(sapi,"DllGetClassObject",GetFactory);
    CHECK(getFactory);
    IClassFactory *factory=NULL;
    CHECK(SUCCEEDED(getFactory(&voice_clsid,&IID_IClassFactory,(void **)&factory)) && factory);
    ISpVoice *voice=NULL;
    CHECK(SUCCEEDED(IClassFactory_CreateInstance(factory,NULL,&voice_iid,(void **)&voice)) && voice);
    IClassFactory_Release(factory);
    CHECK(SUCCEEDED(ISpVoice_Speak(voice,L"SAPI pending",SPF_ASYNC,NULL)));
    CHECK(ISpVoice_WaitUntilDone(voice,10)==S_FALSE);
    CHECK(ISpVoice_WaitUntilDone(voice,5000)==S_OK);
    CHECK(SUCCEEDED(ISpVoice_Speak(voice,L"SAPI cancel",SPF_ASYNC,NULL)));
    CHECK(SUCCEEDED(ISpVoice_Speak(voice,NULL,SPF_PURGEBEFORESPEAK,NULL)));
    CHECK(ISpVoice_WaitUntilDone(voice,5000)==S_OK);
    ISpVoice_Release(voice);
    CoUninitialize();
    puts("PASS NVDA Controller v3 ABI, synchronous marks, Tolk busy/cancel, SAPI real status wait and purge");
    return 0;
}
