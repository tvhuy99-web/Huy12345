/* Read-only Windows compatibility probe. No game access or identifier changes. */
#define COBJMACROS
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <wbemidl.h>
#include <oleauto.h>
#include <wincrypt.h>
#include <stdio.h>
#include <string.h>
#include <wchar.h>

static FILE *out;
static const char *salt;
static void status(const char *key, const char *value) { fprintf(out,"%s=%s\n",key,value); }
static void code(const char *key, HRESULT hr) { fprintf(out,"%s=error:%08lx\n",key,(unsigned long)hr); }
static void digest(const char *key, const void *bytes, DWORD len) {
    HCRYPTPROV provider=0;
    HCRYPTHASH hash=0;
    BYTE result[32];
    DWORD size=sizeof(result);
    if (!len) {status(key,"empty");return;}
    if (!CryptAcquireContextW(&provider,NULL,NULL,PROV_RSA_AES,CRYPT_VERIFYCONTEXT) ||
        !CryptCreateHash(provider,CALG_SHA_256,0,0,&hash) ||
        !CryptHashData(hash,(const BYTE *)salt,(DWORD)strlen(salt),0) ||
        !CryptHashData(hash,(const BYTE *)key,(DWORD)strlen(key),0) ||
        !CryptHashData(hash,(const BYTE *)bytes,len,0) ||
        !CryptGetHashParam(hash,HP_HASHVAL,result,&size,0) || size!=sizeof(result)) {
        status(key,"hash-error");
    } else {
        fprintf(out,"%s=ok:",key);
        for (DWORD i=0;i<size;i++) fprintf(out,"%02x",(unsigned int)result[i]);
        fputc('\n',out);
    }
    if(hash) CryptDestroyHash(hash);
    if(provider) CryptReleaseContext(provider,0);
}
static void wmi_value(IWbemServices *svc,const wchar_t *query,const wchar_t *property,const char *key) {
    if (!svc) {status(key,"unavailable");return;}
    BSTR lang=SysAllocString(L"WQL"), sql=SysAllocString(query);
    IEnumWbemClassObject *items=NULL;
    HRESULT hr=E_OUTOFMEMORY;
    if(lang && sql) hr=IWbemServices_ExecQuery(svc,lang,sql,WBEM_FLAG_FORWARD_ONLY|WBEM_FLAG_RETURN_IMMEDIATELY,NULL,&items);
    SysFreeString(lang);SysFreeString(sql);
    if(FAILED(hr)||!items) {code(key,FAILED(hr)?hr:E_FAIL);return;}
    int found=0, failed=0;
    for(int i=0;i<32;i++) {
        ULONG count=0;
        IWbemClassObject *obj=NULL;
        hr=IEnumWbemClassObject_Next(items,4000,1,&obj,&count);
        if(FAILED(hr)||hr==WBEM_S_TIMEDOUT) {code(key,hr);failed=1;break;}
        if(!count||!obj) break;
        VARIANT val;
        VariantInit(&val);
        hr=IWbemClassObject_Get(obj,property,0,&val,NULL,NULL);
        if(SUCCEEDED(hr)&&V_VT(&val)==VT_BSTR&&V_BSTR(&val)&&SysStringLen(V_BSTR(&val))) {
            const wchar_t *p=V_BSTR(&val);
            UINT n=SysStringLen(V_BSTR(&val));
            while(n && (*p==L' '||*p==L'\t')) {p++;n--;}
            while(n && (p[n-1]==L' '||p[n-1]==L'\t')) n--;
            if(n) {digest(key,p,n*sizeof(wchar_t));found=1;}
        }
        VariantClear(&val);IWbemClassObject_Release(obj);
        if(found) break;
        if(FAILED(hr)) {code(key,hr);failed=1;break;}
    }
    if(!found&&!failed) status(key,"empty");
    IEnumWbemClassObject_Release(items);
}
static void registry_guid(void) {
    HKEY h=NULL;
    LONG rc=RegOpenKeyExW(HKEY_LOCAL_MACHINE,L"SOFTWARE\\Microsoft\\Cryptography",0,KEY_QUERY_VALUE|KEY_WOW64_64KEY,&h);
    if(rc!=ERROR_SUCCESS) {code("guid",HRESULT_FROM_WIN32(rc));return;}
    wchar_t data[256]={0};
    DWORD len=sizeof(data),type=0;
    rc=RegQueryValueExW(h,L"MachineGuid",NULL,&type,(BYTE *)data,&len);
    RegCloseKey(h);
    if(rc!=ERROR_SUCCESS) {code("guid",HRESULT_FROM_WIN32(rc));return;}
    data[255]=0;
    if(type!=REG_SZ) {status("guid","unavailable");return;}
    digest("guid",data,(DWORD)(wcslen(data)*sizeof(wchar_t)));
}
static int hex(const char *s) {
    if(strlen(s)!=32) return 0;
    for(int i=0;i<32;i++) if(!((s[i]>='0'&&s[i]<='9')||(s[i]>='a'&&s[i]<='f'))) return 0;
    return 1;
}
static DWORD WINAPI watchdog(LPVOID ignored) {(void)ignored;Sleep(45000);ExitProcess(124);return 0;}
int main(int argc,char **argv) {
    if(argc!=3||!hex(argv[1])||!hex(argv[2])) return 2;
    salt=argv[2];
    SetErrorMode(SEM_FAILCRITICALERRORS|SEM_NOGPFAULTERRORBOX);
    char temp[MAX_PATH],final[MAX_PATH];
    snprintf(temp,sizeof(temp),"C:\\winlator-diagnostics\\%s.tmp",argv[1]);
    snprintf(final,sizeof(final),"C:\\winlator-diagnostics\\%s.txt",argv[1]);
    out=fopen(temp,"wb");if(!out)return 3;
    HANDLE timer=CreateThread(NULL,0,watchdog,NULL,0,NULL);
    if(timer)CloseHandle(timer);
    fputs("WINLATOR-MACHINE-PROBE-1\n",out);
    DWORD serial=0;
    if(GetVolumeInformationW(L"C:\\",NULL,0,&serial,NULL,NULL,NULL,0))
        digest("volume",&serial,sizeof(serial));
    else code("volume",HRESULT_FROM_WIN32(GetLastError()));
    registry_guid();
    HRESULT hr=CoInitializeEx(NULL,COINIT_MULTITHREADED);
    int initialized=SUCCEEDED(hr);
    IWbemLocator *loc=NULL;
    IWbemServices *svc=NULL;
    if(initialized) {
        status("com","ok");
        hr=CoInitializeSecurity(NULL,-1,NULL,NULL,RPC_C_AUTHN_LEVEL_DEFAULT,RPC_C_IMP_LEVEL_IMPERSONATE,NULL,EOAC_NONE,NULL);
        if(SUCCEEDED(hr)||hr==RPC_E_TOO_LATE) {
            hr=CoCreateInstance(&CLSID_WbemLocator,NULL,CLSCTX_INPROC_SERVER,&IID_IWbemLocator,(void **)&loc);
            if(SUCCEEDED(hr)&&loc) {
                BSTR ns=SysAllocString(L"ROOT\\CIMV2");
                hr=ns?IWbemLocator_ConnectServer(loc,ns,NULL,NULL,NULL,WBEM_FLAG_CONNECT_USE_MAX_WAIT,NULL,NULL,&svc):E_OUTOFMEMORY;
                SysFreeString(ns);
                if(SUCCEEDED(hr)&&svc)
                    hr=CoSetProxyBlanket((IUnknown *)svc,RPC_C_AUTHN_WINNT,RPC_C_AUTHZ_NONE,NULL,RPC_C_AUTHN_LEVEL_CALL,RPC_C_IMP_LEVEL_IMPERSONATE,NULL,EOAC_NONE);
            }
        }
        if(SUCCEEDED(hr)&&svc)status("wmi","ok");
        else {code("wmi",FAILED(hr)?hr:E_FAIL);if(svc){IWbemServices_Release(svc);svc=NULL;}}
    } else {code("com",hr);status("wmi","unavailable");}
    wmi_value(svc,L"SELECT ProcessorId FROM Win32_Processor",L"ProcessorId","cpu");
    wmi_value(svc,L"SELECT SerialNumber FROM Win32_DiskDrive",L"SerialNumber","disk");
    wmi_value(svc,L"SELECT UUID FROM Win32_ComputerSystemProduct",L"UUID","uuid");
    if(svc)IWbemServices_Release(svc);
    if(loc)IWbemLocator_Release(loc);
    if(initialized)CoUninitialize();
    fputs("END\n",out);
    if(fclose(out)!=0)return 4;
    return MoveFileExA(temp,final,MOVEFILE_REPLACE_EXISTING|MOVEFILE_WRITE_THROUGH)?0:5;
}
