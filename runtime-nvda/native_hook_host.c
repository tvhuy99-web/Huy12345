/* SPDX-License-Identifier: MIT
 * Foreground-only same-bitness accessibility receiver; no global hook.
 */
#include "winlator_native_hooks.h"
#include "hook_exclusions.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
typedef BOOL (WINAPI *Install)(DWORD);
typedef void (WINAPI *Uninstall)(void);
static BOOL target_allowed(DWORD pid) {
    HANDLE process=OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION,FALSE,pid);
    if(!process)return FALSE;
    wchar_t name[1024];DWORD len=1024;
    BOOL self_wow=FALSE,target_wow=FALSE;
    BOOL ok=QueryFullProcessImageNameW(process,0,name,&len) && !hook_is_excluded_path(name)
        && IsWow64Process(GetCurrentProcess(),&self_wow) && IsWow64Process(process,&target_wow)
        && self_wow==target_wow;
    CloseHandle(process);return ok;
}
int main(int argc,char **argv) {
    if(argc!=3)return 2;
    DWORD parent_pid=(DWORD)strtoul(argv[1],NULL,10);
    HANDLE parent=OpenProcess(SYNCHRONIZE,FALSE,parent_pid);
    if(!parent)return 3;
    HMODULE dll=LoadLibraryA(argv[2]);
    if(!dll){CloseHandle(parent);return 4;}
    Install install=(Install)(void *)GetProcAddress(dll,"winlator_native_hooks_install_thread");
    Uninstall uninstall=(Uninstall)(void *)GetProcAddress(dll,"winlator_native_hooks_uninstall");
    if(!install||!uninstall){CloseHandle(parent);return 5;}
    DWORD pid=0,tid=0;
    HANDLE mapping=NULL;
    WinlatorHookChannel *ch=NULL;
    ULONGLONG retry=0;
    HANDLE out=GetStdHandle(STD_OUTPUT_HANDLE);
    while(WaitForSingleObject(parent,20)==WAIT_TIMEOUT) {
        MSG msg;
        while(PeekMessageW(&msg,NULL,0,0,PM_REMOVE)){TranslateMessage(&msg);DispatchMessageW(&msg);}
        DWORD np=0;
        HWND fg=GetForegroundWindow();
        DWORD nt=fg?GetWindowThreadProcessId(fg,&np):0;
        if(np!=pid || nt!=tid || hook_kill_switch_active()) {
            uninstall();
            if(ch)UnmapViewOfFile(ch);
            if(mapping)CloseHandle(mapping);
            ch=NULL;mapping=NULL;pid=np;tid=nt;retry=0;
        }
        if(!ch && tid && pid!=parent_pid && pid!=GetCurrentProcessId() &&
           GetTickCount64()>=retry && !hook_kill_switch_active()) {
            retry=GetTickCount64()+1000;
            if(!target_allowed(pid))continue;
            wchar_t name[96];winlator_hook_channel_name(name,pid,tid);
            mapping=CreateFileMappingW(INVALID_HANDLE_VALUE,NULL,PAGE_READWRITE,0,sizeof(WinlatorHookChannel),name);
            if(!mapping)continue;
            if(GetLastError()==ERROR_ALREADY_EXISTS){CloseHandle(mapping);mapping=NULL;continue;}
            ch=(WinlatorHookChannel *)MapViewOfFile(mapping,FILE_MAP_ALL_ACCESS,0,0,sizeof(*ch));
            if(ch){memset(ch,0,sizeof(*ch));ch->magic=WINLATOR_HOOK_MAGIC;ch->pid=pid;ch->tid=tid;}
            if(!ch || !install(tid)) {
                if(ch)UnmapViewOfFile(ch);
                CloseHandle(mapping);ch=NULL;mapping=NULL;continue;
            }
        }
        if(!ch)continue;
        WinlatorHookEvent events[WINLATOR_HOOK_CAPACITY];DWORD count=0;
        if(InterlockedCompareExchange(&ch->lock,1,0)==0) {
            if(ch->head<WINLATOR_HOOK_CAPACITY && ch->count<=WINLATOR_HOOK_CAPACITY) {
                count=ch->count;
                for(DWORD i=0;i<count;i++)events[i]=ch->events[(ch->head+i)%WINLATOR_HOOK_CAPACITY];
                ch->count=0;ch->head=0;
            }
            InterlockedExchange(&ch->lock,0);
        }
        for(DWORD i=0;i<count;i++) {
            DWORD cp=0,ep=0,written=0;
            DWORD ct=GetWindowThreadProcessId(GetForegroundWindow(),&cp);
            DWORD et=GetWindowThreadProcessId((HWND)(uintptr_t)events[i].hwnd,&ep);
            if(cp!=pid || ct!=tid || ep!=pid || et!=tid || events[i].pid!=pid)continue;
            if(!WriteFile(out,&events[i],WINLATOR_HOOK_WIRE_SIZE,&written,NULL) || written!=WINLATOR_HOOK_WIRE_SIZE)goto finish;
        }
    }
finish:
    uninstall();
    if(ch)UnmapViewOfFile(ch);
    if(mapping)CloseHandle(mapping);
    CloseHandle(parent);
    return 0;
}
