/* SPDX-License-Identifier: MIT
 * An ordinary foreground Win32 menu, in a process separate from NVDA.
 */
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <stdio.h>
static HMENU menu;
static unsigned count;
static LRESULT CALLBACK wndproc(HWND hwnd,UINT msg,WPARAM wp,LPARAM lp) {
    if(msg==WM_TIMER) {
        SetForegroundWindow(hwnd);
        SendMessageW(hwnd,WM_MENUSELECT,MAKEWPARAM(100+(count%2),MF_HILITE),(LPARAM)menu);
        if(++count>=10)DestroyWindow(hwnd);
        return 0;
    }
    if(msg==WM_DESTROY){PostQuitMessage(0);return 0;}
    return DefWindowProcW(hwnd,msg,wp,lp);
}
int main(void) {
    WNDCLASSW cls={0};
    cls.lpfnWndProc=wndproc;cls.hInstance=GetModuleHandleW(NULL);
    cls.lpszClassName=L"WinlatorHookFixture";
    if(!RegisterClassW(&cls))return 1;
    menu=CreateMenu();
    AppendMenuW(menu,MF_STRING,100,L"&Native hook sentinel A");
    AppendMenuW(menu,MF_STRING,101,L"&Native hook sentinel B");
    HWND hwnd=CreateWindowW(cls.lpszClassName,L"Winlator native hook fixture",
        WS_OVERLAPPEDWINDOW|WS_VISIBLE,100,100,420,220,NULL,menu,cls.hInstance,NULL);
    if(!hwnd)return 2;
    ShowWindow(hwnd,SW_SHOW);SetForegroundWindow(hwnd);SetFocus(hwnd);
    printf("%lu\n",(unsigned long)GetCurrentProcessId());fflush(stdout);
    if(!SetTimer(hwnd,1,600,NULL))return 3;
    MSG msg;
    BOOL status;
    while((status=GetMessageW(&msg,NULL,0,0))>0){TranslateMessage(&msg);DispatchMessageW(&msg);}
    return status<0?4:0;
}
