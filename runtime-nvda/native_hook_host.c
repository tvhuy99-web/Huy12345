#include "winlator_native_hooks.h"
#include "hook_exclusions.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
typedef BOOL (WINAPI *Install)(DWORD);
typedef BOOL (WINAPI *Detach)(void);
static LONG read_slot(volatile LONG *field) {
    return InterlockedCompareExchange(field, 0, 0);
}
static BOOL target_paused(WinlatorHookPause *slots, DWORD pid) {
    if (!pid) return FALSE;
    for (unsigned i = 0; i < WINLATOR_HOOK_PAUSE_SLOTS; ++i)
        if ((DWORD)read_slot(&slots[i].pid) == pid) return TRUE;
    return FALSE;
}
static void acknowledge_pauses(WinlatorHookPause *slots, DWORD installed_pid) {
    for (unsigned i = 0; i < WINLATOR_HOOK_PAUSE_SLOTS; ++i) {
        WinlatorHookPause *slot = &slots[i];
        LONG pid = read_slot(&slot->pid);
        LONG generation = read_slot(&slot->generation);
        if (!pid || !generation || (DWORD)pid == installed_pid) continue;
        if (read_slot(&slot->pid) != pid || read_slot(&slot->generation) != generation)
            continue;
#ifdef _WIN64
        InterlockedExchange(&slot->ack_x64, generation);
#else
        InterlockedExchange(&slot->ack_x86, generation);
#endif
    }
}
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
    Detach detach=(Detach)(void *)GetProcAddress(dll,"winlator_native_hooks_uninstall_checked");
    if(!install||!detach){CloseHandle(parent);return 5;}
    wchar_t pause_name[96];winlator_hook_pause_name(pause_name,parent_pid);
    HANDLE pause_mapping=OpenFileMappingW(FILE_MAP_ALL_ACCESS,FALSE,pause_name);
    if(!pause_mapping){CloseHandle(parent);return 6;}
    WinlatorHookPause *pauses=(WinlatorHookPause *)MapViewOfFile(pause_mapping,FILE_MAP_ALL_ACCESS,0,0,
        sizeof(WinlatorHookPause)*WINLATOR_HOOK_PAUSE_SLOTS);
    if(!pauses){CloseHandle(pause_mapping);CloseHandle(parent);return 7;}
    DWORD pid=0,tid=0,installed_pid=0;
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
        BOOL disabled=hook_kill_switch_active();
        if(np!=pid || nt!=tid || disabled || (installed_pid && target_paused(pauses,installed_pid))
           || (!ch && installed_pid)) {
            if(!detach())continue; /* Do not acknowledge a hook that could still be installed. */
            installed_pid=0;
            if(ch)UnmapViewOfFile(ch);
            if(mapping)CloseHandle(mapping);
            ch=NULL;mapping=NULL;pid=np;tid=nt;retry=0;
        }
        acknowledge_pauses(pauses,installed_pid);
        if(!ch && tid && pid!=parent_pid && pid!=GetCurrentProcessId() &&
           GetTickCount64()>=retry && !disabled && !target_paused(pauses,pid) &&
           !hook_is_owned_modal(fg)) {
            retry=GetTickCount64()+1000;
            if(!target_allowed(pid))continue;
            wchar_t name[96];winlator_hook_channel_name(name,pid,tid);
            mapping=CreateFileMappingW(INVALID_HANDLE_VALUE,NULL,PAGE_READWRITE,0,sizeof(WinlatorHookChannel),name);
            if(!mapping)continue;
            if(GetLastError()==ERROR_ALREADY_EXISTS){CloseHandle(mapping);mapping=NULL;continue;}
            ch=(WinlatorHookChannel *)MapViewOfFile(mapping,FILE_MAP_ALL_ACCESS,0,0,sizeof(*ch));
            if(ch){memset(ch,0,sizeof(*ch));ch->magic=WINLATOR_HOOK_MAGIC;ch->pid=pid;ch->tid=tid;}
            if(ch)installed_pid=pid; /* Even a partial install must be detached. */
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
    (void)detach();
    if(ch)UnmapViewOfFile(ch);
    if(mapping)CloseHandle(mapping);
    UnmapViewOfFile(pauses);
    CloseHandle(pause_mapping);
    CloseHandle(parent);
    return 0;
}
