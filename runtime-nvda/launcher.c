/* SPDX-License-Identifier: MIT
 * Launch NVDA with valid Windows standard handles. Wine-created GUI processes
 * can inherit invalid handles, which prevents embedded Python from starting.
 */
#define UNICODE
#define _UNICODE
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <tlhelp32.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <wchar.h>

static HANDLE diagnosis;
static const WCHAR *pid_path=L"C:\\winlator-nvda\\nvda.pid";

/* The launcher never writes to public Download. Missing/invalid/off
 * policy means no log; each epoch has an independent bounded spool. */
static BOOL diagnostic_epoch(char epoch[33]) {
    HANDLE policy=CreateFileW(L"C:\\winlator-nvda\\config\\winlator-diagnostic-control.txt",
        GENERIC_READ,FILE_SHARE_READ|FILE_SHARE_WRITE|FILE_SHARE_DELETE,NULL,OPEN_EXISTING,0,NULL);
    if(policy==INVALID_HANDLE_VALUE)return FALSE;
    char buf[80]={0};DWORD n=0;BOOL ok=ReadFile(policy,buf,sizeof(buf)-1,&n,NULL);
    CloseHandle(policy);
    if(!ok||n!=36||memcmp(buf,"on ",3)!=0||buf[35]!='\n')return FALSE;
    for(int i=0;i<32;i++)if(!strchr("0123456789abcdef",buf[3+i])||!buf[3+i])return FALSE;
    memcpy(epoch,buf+3,32);epoch[32]=0;return TRUE;
}
static void launcher_log(const char *fmt, ...) {
    char epoch[33];
    if(!diagnostic_epoch(epoch))return;
    WCHAR log_path[160];
    WCHAR wide_epoch[33];
    if(!MultiByteToWideChar(CP_ACP,0,epoch,-1,wide_epoch,33))return;
    if(swprintf(log_path,160,L"C:\\winlator-nvda\\config\\winlator-launcher-%ls.log",wide_epoch)<0)return;
    WIN32_FILE_ATTRIBUTE_DATA info;
    DWORD creation=OPEN_ALWAYS;
    if(GetFileAttributesExW(log_path,GetFileExInfoStandard,&info) &&
       (info.nFileSizeHigh>0 || info.nFileSizeLow>=65536))return;
    HANDLE file=CreateFileW(log_path,GENERIC_WRITE,FILE_SHARE_READ|FILE_SHARE_WRITE,NULL,creation,FILE_ATTRIBUTE_NORMAL,NULL);
    if(file==INVALID_HANDLE_VALUE)return;
    SetFilePointer(file,0,NULL,FILE_END);
    SYSTEMTIME st;
    GetSystemTime(&st);
    char msg[768];
    va_list args;
    va_start(args,fmt);
    vsnprintf(msg,sizeof(msg),fmt,args);
    va_end(args);
    char line[1024];
    int len=snprintf(line,sizeof(line),"[%04u-%02u-%02u %02u:%02u:%02u.%03u] [launcher pid=%lu] %s\r\n",
        (unsigned)st.wYear,(unsigned)st.wMonth,(unsigned)st.wDay,
        (unsigned)st.wHour,(unsigned)st.wMinute,(unsigned)st.wSecond,(unsigned)st.wMilliseconds,
        (unsigned long)GetCurrentProcessId(),msg);
    if(len>0) {
        DWORD written=0;
        WriteFile(file,line,(DWORD)(len<(int)sizeof(line)?len:(int)sizeof(line)-1),&written,NULL);
    }
    CloseHandle(file);
}

static void save_pid(DWORD pid) {
    HANDLE file=CreateFileW(pid_path,GENERIC_WRITE,FILE_SHARE_READ,NULL,CREATE_ALWAYS,0,NULL);
    if(file==INVALID_HANDLE_VALUE)return;
    char text[32];DWORD written;int size=snprintf(text,sizeof(text),"%lu",(unsigned long)pid);
    WriteFile(file,text,(DWORD)size,&written,NULL);CloseHandle(file);
}
static HANDLE owned_process(const WCHAR *binary) {
    HANDLE file=CreateFileW(pid_path,GENERIC_READ,FILE_SHARE_READ|FILE_SHARE_WRITE,NULL,OPEN_EXISTING,0,NULL);
    if(file==INVALID_HANDLE_VALUE)return NULL;
    char text[32]={0};DWORD bytes;BOOL ok=ReadFile(file,text,sizeof(text)-1,&bytes,NULL);CloseHandle(file);
    if(!ok)return NULL;
    char *tail=NULL;DWORD pid=(DWORD)strtoul(text,&tail,10);
    if(!pid || !tail || *tail)return NULL;
    HANDLE process=OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION|PROCESS_TERMINATE|SYNCHRONIZE,FALSE,pid);
    if(!process)return NULL;
    WCHAR path[1024];DWORD size=1024;
    if(!QueryFullProcessImageNameW(process,0,path,&size) || lstrcmpiW(path,binary)) {CloseHandle(process);return NULL;}
    return process;
}
static void kill_stale_nvda_processes(DWORD skip_pid) {
    HANDLE snap=CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS,0);
    if(snap==INVALID_HANDLE_VALUE) {
        launcher_log("kill_stale: CreateToolhelp32Snapshot failed err=%lu",(unsigned long)GetLastError());
        return;
    }
    PROCESSENTRY32W entry;
    entry.dwSize=sizeof(entry);
    int killed=0;
    if(Process32FirstW(snap,&entry)) {
        do {
            if(entry.th32ProcessID==0 || entry.th32ProcessID==skip_pid)continue;
            if(lstrcmpiW(entry.szExeFile,L"nvda.exe")==0 ||
               lstrcmpiW(entry.szExeFile,L"nvdaHelperRemoteLoader.exe")==0) {
                HANDLE proc=OpenProcess(PROCESS_TERMINATE|SYNCHRONIZE,FALSE,entry.th32ProcessID);
                if(proc) {
                    BOOL term_ok=TerminateProcess(proc,0);
                    DWORD wait_rc=WaitForSingleObject(proc,1500);
                    launcher_log("kill_stale: pid=%lu term_ok=%d wait=%lu",(unsigned long)entry.th32ProcessID,(int)term_ok,(unsigned long)wait_rc);
                    CloseHandle(proc);
                    killed++;
                } else {
                    launcher_log("kill_stale: OpenProcess pid=%lu failed err=%lu",(unsigned long)entry.th32ProcessID,(unsigned long)GetLastError());
                }
            }
        } while(Process32NextW(snap,&entry));
    }
    CloseHandle(snap);
    if(killed==0) launcher_log("kill_stale: no stale nvda processes found");
}
static BOOL CALLBACK inspect_window(HWND window, LPARAM child) {
    if (!IsWindowVisible(window)) return TRUE;
    WCHAR text[1024] = {0}; DWORD_PTR result=0;
    SendMessageTimeoutW(window,WM_GETTEXT,1024,(LPARAM)text,SMTO_ABORTIFHUNG,100,&result);
    if(text[0]) {
        char utf8[4096];DWORD written;
        int size=WideCharToMultiByte(CP_UTF8,0,text,-1,utf8,sizeof(utf8),NULL,NULL);
        if(size>0){WriteFile(diagnosis,utf8,size-1,&written,NULL);WriteFile(diagnosis,"\r\n",2,&written,NULL);}
    }
    if(!child)EnumChildWindows(window,inspect_window,1);
    return TRUE;
}

int main(int argc, char **argv) {
    if(argc==2 && !strcmp(argv[1],"diagnose")) {
        diagnosis=CreateFileW(L"C:\\winlator-nvda\\windows.txt",GENERIC_WRITE,FILE_SHARE_READ,NULL,CREATE_ALWAYS,0,NULL);
        if(diagnosis==INVALID_HANDLE_VALUE)return 3;
        EnumWindows(inspect_window,0);CloseHandle(diagnosis);return 0;
    }
    if (argc != 3 || (strcmp(argv[1],"start") && strcmp(argv[1],"stop") && strcmp(argv[1],"probe"))) return 2;
    const char *directory = argv[2];
    if (strncmp(directory,"runtime-",8) || strlen(directory)>80 || strspn(directory,"runtime-0123456789.abcdef")!=strlen(directory)) return 2;
    BOOL probe=!strcmp(argv[1],"probe");
    if(!probe) launcher_log("invoke action=%s dir=%s",argv[1],directory);
    WCHAR wide[100];
    if (!MultiByteToWideChar(CP_UTF8,MB_ERR_INVALID_CHARS,directory,-1,wide,100)) return 2;
    WCHAR binary[256], command[1024];
    swprintf(binary,256,L"C:\\winlator-nvda\\%ls\\nvda.exe",wide);
    BOOL stopping=!strcmp(argv[1],"stop");
    HANDLE owned=stopping ? owned_process(binary):NULL;
    if(stopping && !owned) {
        launcher_log("stop: no owned process from pid file; sweeping stale processes");
        kill_stale_nvda_processes(GetCurrentProcessId());
        DeleteFileW(pid_path);
        return 0;
    }
    if(stopping && GetFileAttributesW(L"C:\\winlator-nvda\\config\\winlator-status.json")==INVALID_FILE_ATTRIBUTES) {
        launcher_log("stop: status.json missing; force terminating owned process");
        TerminateProcess(owned,0);WaitForSingleObject(owned,1500);CloseHandle(owned);
        kill_stale_nvda_processes(GetCurrentProcessId());
        DeleteFileW(pid_path);return 0;
    }
    if(!stopping && !probe) {
        kill_stale_nvda_processes(GetCurrentProcessId());
    }
    /* Preserve the known working production startup. Only CI probe enables
       NVDA logging; launcher diagnostics remain independent of the child. */
    const WCHAR *options = stopping ? L"--quit" : probe
        ? L"-r -c C:\\winlator-nvda\\config --log-file=C:\\winlator-nvda\\nvda.log --log-level=10"
        : L"-r -c C:\\winlator-nvda\\config --no-logging";
    swprintf(command,1024,L"\"%ls\" %ls",binary,options);
    SECURITY_ATTRIBUTES inherit = {sizeof(SECURITY_ATTRIBUTES),NULL,TRUE};
    HANDLE input=CreateFileW(L"NUL",GENERIC_READ,FILE_SHARE_READ|FILE_SHARE_WRITE,&inherit,OPEN_EXISTING,0,NULL);
    HANDLE output=CreateFileW(probe ? L"C:\\winlator-nvda\\stdio.txt" : L"NUL",
        GENERIC_WRITE,FILE_SHARE_READ|FILE_SHARE_WRITE,&inherit,probe ? CREATE_ALWAYS:OPEN_EXISTING,0,NULL);
    if(input==INVALID_HANDLE_VALUE || output==INVALID_HANDLE_VALUE) {
        if(!probe) launcher_log("CreateFileW stdio failed err=%lu",(unsigned long)GetLastError());
        if(input!=INVALID_HANDLE_VALUE)CloseHandle(input);
        if(output!=INVALID_HANDLE_VALUE)CloseHandle(output);
        return 3;
    }
    STARTUPINFOW startup; PROCESS_INFORMATION process;
    ZeroMemory(&startup,sizeof(startup));startup.cb=sizeof(startup);
    startup.dwFlags=STARTF_USESTDHANDLES;startup.hStdInput=input;startup.hStdOutput=output;startup.hStdError=output;
    BOOL ok=CreateProcessW(binary,command,NULL,NULL,TRUE,0,NULL,NULL,&startup,&process);
    DWORD create_err=ok ? 0 : GetLastError();
    CloseHandle(input);CloseHandle(output);
    if(!ok) {
        if(!probe) launcher_log("CreateProcessW FAILED err=%lu",(unsigned long)create_err);
        if(owned){TerminateProcess(owned,0);CloseHandle(owned);DeleteFileW(pid_path);}
        return 4;
    }
    CloseHandle(process.hThread);
    DWORD result=0;
    if(stopping) {
        DWORD w1=WaitForSingleObject(owned,2500);
        if(w1!=WAIT_OBJECT_0)TerminateProcess(owned,0);
        CloseHandle(owned);
        DWORD w2=WaitForSingleObject(process.hProcess,1000);
        if(w2!=WAIT_OBJECT_0)TerminateProcess(process.hProcess,0);
        launcher_log("stop: quit_helper_pid=%lu wait_owned=%lu wait_quit=%lu",(unsigned long)process.dwProcessId,(unsigned long)w1,(unsigned long)w2);
        kill_stale_nvda_processes(GetCurrentProcessId());
        DeleteFileW(pid_path);
    } else {
        save_pid(process.dwProcessId);
        if(!probe) {
            DWORD early=WaitForSingleObject(process.hProcess,500);
            if(early==WAIT_OBJECT_0) {
                DWORD code=0;
                GetExitCodeProcess(process.hProcess,&code);
                launcher_log("start: child_pid=%lu EXITED EARLY code=0x%08lx",(unsigned long)process.dwProcessId,(unsigned long)code);
            } else {
                launcher_log("start: child_pid=%lu running after 500ms",(unsigned long)process.dwProcessId);
            }
        }
    }
    if(probe) {
        if(WaitForSingleObject(process.hProcess,90000)==WAIT_OBJECT_0)GetExitCodeProcess(process.hProcess,&result);
    }
    CloseHandle(process.hProcess);return (int)result;
}
