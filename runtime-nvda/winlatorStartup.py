"""Local, session-bound touch commands. Bounded diagnostic telemetry is collected locally; explicit exports are initiated on Android."""
import ctypes
import faulthandler
import importlib
from ctypes import wintypes
from collections import deque
import json
import os
import re
import secrets
import sys
import time
_WINLATOR_PLUGIN_DIR = os.path.dirname(os.path.abspath(__file__))
for _winlator_mod_dir in (os.path.normpath(os.path.join(_WINLATOR_PLUGIN_DIR, '..', 'lib')), _WINLATOR_PLUGIN_DIR):
    if os.path.isdir(_winlator_mod_dir) and _winlator_mod_dir not in sys.path:
        sys.path.insert(0, _winlator_mod_dir)

_MODULE_AVAILABILITY = {}


def _import_optional(module_name, names):
    """Import an optional module in isolation so one missing module never disables others."""
    try:
        module = importlib.import_module(module_name)
        values = tuple(getattr(module, name) for name in names)
        _MODULE_AVAILABILITY[module_name] = {'available': True, 'error': None}
        return values
    except Exception as error:
        _MODULE_AVAILABILITY[module_name] = {'available': False, 'error': type(error).__name__}
        return (None,) * len(names)


Win32ControlInfo, QueryCache, SafeQueryExecutor, FocusToken = _import_optional(
    'winlator_safe_query', ('Win32ControlInfo', 'QueryCache', 'SafeQueryExecutor', 'FocusToken')
)
CrossProcessReader, = _import_optional('win32_xproc', ('CrossProcessReader',))
read_listview_focus, format_listview_speech = _import_optional(
    'win32_listview', ('read_listview_focus', 'format_listview_speech')
)
read_treeview_focus, format_treeview_speech = _import_optional(
    'win32_treeview', ('read_treeview_focus', 'format_treeview_speech')
)
classify_control_family, read_common_control, format_common_control_speech = _import_optional(
    'win32_common_controls', ('classify_control_family', 'read_common_control', 'format_common_control_speech')
)
enrich_control_info, = _import_optional('win32_labels', ('enrich_control_info',))
read_active_menu, format_menu_speech, navigate_menu = _import_optional(
    'win32_menu', ('read_active_menu', 'format_menu_speech', 'navigate_menu')
)
read_dialog_snapshot, format_dialog_speech, WizardPageTracker = _import_optional(
    'win32_dialogs', ('read_dialog_snapshot', 'format_dialog_speech', 'WizardPageTracker')
)
ObjectBrowser, activate_browsed_object = _import_optional(
    'nvda_object_browser', ('ObjectBrowser', 'activate_browsed_object')
)
execute_navigator_action, NAV_AND_READING_ACTIONS = _import_optional(
    'nvda_navigator', ('execute_navigator_action', 'NAV_AND_READING_ACTIONS')
)
WinlatorNativeOverlay, should_apply_overlay, UIAConfigGuard, BrowseModeNavigator = _import_optional(
    'nvda_native_overlay', ('WinlatorNativeOverlay', 'should_apply_overlay', 'UIAConfigGuard', 'BrowseModeNavigator')
)
FocusSyncCoordinator, SpeechCoordinator = _import_optional(
    'nvda_focus_speech', ('FocusSyncCoordinator', 'SpeechCoordinator')
)
StartMenuController, DesktopController, detect_native_start_menu, detect_native_desktop = _import_optional(
    'winlator_shell', ('StartMenuController', 'DesktopController', 'detect_native_start_menu', 'detect_native_desktop')
)
NativeHookReceiver, = _import_optional('native_hook_receiver', ('NativeHookReceiver',))
is_console_class, read_console_screen, ConsoleTracker = _import_optional(
    'win32_console', ('is_console_class', 'read_console_screen', 'ConsoleTracker')
)
_CONSOLE_TRACKER = ConsoleTracker() if ConsoleTracker is not None else None
import threading
import traceback
import api
import config
import controlTypes
import eventHandler
import globalVars
import globalPluginHandler
import inputCore
import keyboardHandler
import speech
from speech.extensions import pre_speech
import synthDriverHandler
import ui
from NVDAObjects.IAccessible import IAccessible
from NVDAObjects import NVDAObject
import wx


KEYS = {
    'up': 'upArrow', 'down': 'downArrow', 'left': 'leftArrow', 'right': 'rightArrow',
    'tab': 'tab', 'shift_tab': 'shift+tab', 'enter': 'enter', 'space': 'space',
    'escape': 'escape', 'home': 'home', 'end': 'end', 'page_up': 'pageUp', 'page_down': 'pageDown',
    'backspace': 'backspace', 'delete': 'delete', 'select_all': 'control+a',
    'copy': 'control+c', 'paste': 'control+v', 'cut': 'control+x',
    'window': 'NVDA+b', 'read_all': 'NVDA+downArrow',
}
NAVIGATION = {'up', 'down', 'left', 'right', 'tab', 'shift_tab', 'enter', 'space', 'escape',
              'home', 'end', 'page_up', 'page_down',
              'backspace', 'delete', 'select_all'}
SHORTCUT_ACTIONS = {**{value.lower(): action for action,value in KEYS.items()},
    'up':'up','down':'down','left':'left','right':'right','pageup':'page_up','pagedown':'page_down',
    'control+a':'select_all','control+c':'copy','control+x':'cut','control+v':'paste',
    'alt+tab':'alt_tab','alt+shift+tab':'alt_shift_tab','alt+f4':'close_window',
    'windows+d':'desktop','windows+r':'win_run'}


def shortcut_action(value):
    if not isinstance(value,str) or not 1 <= len(value) <= 80:
        raise ValueError('Invalid shortcut')
    parts=value.lower().split('+');modifiers=parts[:-1];key=parts[-1]
    if len(set(modifiers))!=len(modifiers) or any(m not in ('control','alt','shift','windows') for m in modifiers):
        raise ValueError('Invalid shortcut modifiers')
    if not re.fullmatch(r'[a-z0-9]|f(?:[1-9]|1[0-9]|2[0-4])|up|down|left|right|enter|escape|tab|space|home|end|pageup|pagedown|insert|delete|backspace|minus|equal|comma|period|slash|backslash|semicolon|apostrophe|bracketleft|bracketright|numpad[0-9]|numpadadd|numpadsubtract|numpadmultiply|numpaddivide|numpadenter|numpaddecimal|numlock|capslock|scrolllock|printscreen|grave|pause|control|windows|alt|shift',key):
        raise ValueError('Invalid shortcut key')
    if modifiers and key in ('control','windows','alt','shift'):
        raise ValueError('Modifier requires a normal key')
    ordered=[m for m in ('control','alt','shift','windows') if m in modifiers]
    return SHORTCUT_ACTIONS.get('+'.join(ordered+[key]))


WFM_ACTIONS = dict(zip(('up', 'down', 'left', 'right', 'tab', 'shift_tab', 'enter', 'space',
                       'escape', 'home', 'end', 'page_up', 'page_down', 'backspace', 'select_all',
                       'copy', 'paste', 'cut'), range(1, 19)))
USER32 = ctypes.windll.user32
ENUM_WND_PROC = ctypes.WINFUNCTYPE(wintypes.BOOL, wintypes.HWND, wintypes.LPARAM)
_ENUM_LOCK = threading.RLock()
USER32.EnumChildWindows.argtypes = [wintypes.HWND, ENUM_WND_PROC, wintypes.LPARAM]


class GUIThreadInfo(ctypes.Structure):
    _fields_ = [('cbSize', wintypes.DWORD), ('flags', wintypes.DWORD)] + [
        (name, wintypes.HWND) for name in ('active', 'focus', 'capture', 'menuOwner', 'moveSize', 'caret')
    ] + [('rect', wintypes.RECT)]


USER32.GetGUIThreadInfo.argtypes = [wintypes.DWORD, ctypes.POINTER(GUIThreadInfo)]
USER32.GetWindowThreadProcessId.argtypes = [wintypes.HWND, ctypes.POINTER(wintypes.DWORD)]
USER32.GetForegroundWindow.restype = wintypes.HWND
USER32.GetAncestor.argtypes = [wintypes.HWND, wintypes.UINT]
USER32.GetAncestor.restype = wintypes.HWND
USER32.GetDlgItem.argtypes = [wintypes.HWND, ctypes.c_int]
USER32.GetDlgItem.restype = wintypes.HWND
USER32.GetClassNameW.argtypes = [wintypes.HWND, wintypes.LPWSTR, ctypes.c_int]
USER32.GetWindowTextW.argtypes = [wintypes.HWND, wintypes.LPWSTR, ctypes.c_int]
USER32.GetWindowLongW.argtypes = [wintypes.HWND, ctypes.c_int]
USER32.FindWindowW.argtypes = [wintypes.LPCWSTR, wintypes.LPCWSTR]
USER32.FindWindowW.restype = wintypes.HWND
USER32.GetDlgCtrlID.argtypes = [wintypes.HWND]
USER32.SetFocus.argtypes = [wintypes.HWND]
USER32.SetFocus.restype = wintypes.HWND
USER32.GetAsyncKeyState.argtypes = [ctypes.c_int]
USER32.GetAsyncKeyState.restype = ctypes.c_short
USER32.IsChild.argtypes = [wintypes.HWND, wintypes.HWND]
USER32.PostMessageW.argtypes = [wintypes.HWND, wintypes.UINT, ctypes.c_size_t, ctypes.c_ssize_t]
USER32.IsWindow.argtypes = [wintypes.HWND]
USER32.IsWindowEnabled.argtypes = [wintypes.HWND]
USER32.IsWindowVisible.argtypes = [wintypes.HWND]
USER32.SendMessageTimeoutW.argtypes = [wintypes.HWND, wintypes.UINT, ctypes.c_size_t,
                                    ctypes.c_ssize_t, wintypes.UINT, wintypes.UINT,
                                    ctypes.POINTER(ctypes.c_size_t)]
USER32.SendMessageTimeoutW.restype = ctypes.c_ssize_t
KERNEL32 = ctypes.windll.kernel32
KERNEL32.OpenProcess.argtypes = [wintypes.DWORD, wintypes.BOOL, wintypes.DWORD]
KERNEL32.OpenProcess.restype = wintypes.HANDLE
KERNEL32.CloseHandle.argtypes = [wintypes.HANDLE]
KERNEL32.GetExitCodeProcess.argtypes = [wintypes.HANDLE, ctypes.POINTER(wintypes.DWORD)]
KERNEL32.WaitForSingleObject.argtypes = [wintypes.HANDLE, wintypes.DWORD]
KERNEL32.GetProcessTimes.argtypes = [wintypes.HANDLE] + [ctypes.POINTER(wintypes.FILETIME)]*4


class ProcessEntry(ctypes.Structure):
    _fields_ = [('dwSize', wintypes.DWORD), ('cntUsage', wintypes.DWORD), ('pid', wintypes.DWORD),
               ('heap', ctypes.c_size_t), ('module', wintypes.DWORD), ('threads', wintypes.DWORD),
               ('parent', wintypes.DWORD), ('priority', wintypes.LONG), ('flags', wintypes.DWORD),
               ('exe', wintypes.WCHAR*260)]


KERNEL32.CreateToolhelp32Snapshot.argtypes = [wintypes.DWORD, wintypes.DWORD]
KERNEL32.CreateToolhelp32Snapshot.restype = wintypes.HANDLE
KERNEL32.Process32FirstW.argtypes = [wintypes.HANDLE, ctypes.POINTER(ProcessEntry)]
KERNEL32.Process32NextW.argtypes = [wintypes.HANDLE, ctypes.POINTER(ProcessEntry)]


def open_observed_process(pid):
    handle = KERNEL32.OpenProcess(0x101000, False, pid)
    if not handle:
        return None
    times = [wintypes.FILETIME() for unused in range(4)]
    created = None
    if KERNEL32.GetProcessTimes(handle, *(ctypes.byref(value) for value in times)):
        created = (times[0].dwHighDateTime << 32) | times[0].dwLowDateTime
    return dict(handle=handle, created=created, pid=pid)


class IoCounters(ctypes.Structure):
    _fields_ = [(name, ctypes.c_ulonglong) for name in (
        'ReadOperationCount', 'WriteOperationCount', 'OtherOperationCount',
        'ReadTransferCount', 'WriteTransferCount', 'OtherTransferCount'
    )]


if hasattr(KERNEL32, 'GetProcessIoCounters'):
    KERNEL32.GetProcessIoCounters.argtypes = [wintypes.HANDLE, ctypes.POINTER(IoCounters)]


def observed_process_end(handle):
    times = [wintypes.FILETIME() for unused in range(4)]
    if not KERNEL32.GetProcessTimes(handle, *(ctypes.byref(value) for value in times)):
        return None
    return (times[1].dwHighDateTime << 32) | times[1].dwLowDateTime


def observed_process_activity(handle):
    cpu = None
    get_times = getattr(KERNEL32, 'GetProcessTimes', None)
    if get_times is not None:
        times = [wintypes.FILETIME() for unused in range(4)]
        try:
            if get_times(handle, *(ctypes.byref(value) for value in times)):
                kernel = (times[2].dwHighDateTime << 32) | times[2].dwLowDateTime
                user = (times[3].dwHighDateTime << 32) | times[3].dwLowDateTime
                cpu = kernel + user
        except Exception:
            cpu = None
    io_ops = None
    io_bytes = None
    get_io = getattr(KERNEL32, 'GetProcessIoCounters', None)
    if get_io is not None:
        counters = IoCounters()
        try:
            if get_io(handle, ctypes.byref(counters)):
                io_ops = int(counters.ReadOperationCount + counters.WriteOperationCount)
                io_bytes = int(counters.ReadTransferCount + counters.WriteTransferCount)
        except Exception:
            io_ops = None
            io_bytes = None
    if cpu is None and io_ops is None:
        return None
    return (cpu or 0, io_ops or 0, io_bytes or 0)


def window_is_responsive(hwnd, timeout=150):
    if not hwnd:
        return True
    send_timeout = getattr(USER32, 'SendMessageTimeoutW', None)
    if send_timeout is None:
        return True
    result = ctypes.c_size_t()
    try:
        return bool(send_timeout(hwnd, 0, 0, 0, 2, timeout, ctypes.byref(result)))
    except Exception:
        return True


def _progress_milestone(age, seen_window, window_age):
    if not seen_window:
        if age >= 60:
            return 50
        if age >= 35:
            return 35
        if age >= 15:
            return 20
        if age >= 5:
            return 8
        return 0
    if window_age >= 60:
        return 90
    if window_age >= 30:
        return 80
    if window_age >= 12:
        return 65
    if window_age >= 5:
        return 50
    return 0


def _busy_progress_milestone(age):
    if age >= 120:
        return 90
    if age >= 75:
        return 75
    if age >= 40:
        return 50
    if age >= 18:
        return 20
    if age >= 8:
        return 8
    return 0


def process_snapshot():
    handle = KERNEL32.CreateToolhelp32Snapshot(2, 0)
    if handle in (None, ctypes.c_void_p(-1).value):
        raise OSError(int(KERNEL32.GetLastError()), 'Process snapshot unavailable')
    rows = []; entry = ProcessEntry(); entry.dwSize = ctypes.sizeof(entry)
    try:
        found = KERNEL32.Process32FirstW(handle, ctypes.byref(entry))
        while found and len(rows) < 2048:
            rows.append(dict(pid=entry.pid, parent=entry.parent, name=os.path.basename(entry.exe.replace('\\', '/'))))
            found = KERNEL32.Process32NextW(handle, ctypes.byref(entry))
    finally:
        KERNEL32.CloseHandle(handle)
    return rows


def process_windows(pids):
    rows = []
    @ENUM_WND_PROC
    def visit(hwnd, unused):
        pid = wintypes.DWORD(); USER32.GetWindowThreadProcessId(hwnd, ctypes.byref(pid))
        if pid.value not in pids:
            return True
        rows.append(dict(pid=pid.value, hwnd=int(hwnd), visible=bool(USER32.IsWindowVisible(hwnd))))
        return len(rows) < 64
    with _ENUM_LOCK:
        USER32.EnumWindows(visit, 0)
    return rows


def _message(hwnd, message, wparam=0, lparam=0, timeout=150):
    result = ctypes.c_size_t()
    ctypes.windll.kernel32.SetLastError(0)
    if not USER32.SendMessageTimeoutW(hwnd, message, wparam, lparam, 2, timeout, ctypes.byref(result)):
        error = OSError(int(ctypes.windll.kernel32.GetLastError()), 'Windows control did not respond')
        error.controlQuery = dict(hwnd=int(hwnd or 0), message=hex(message), timeoutMs=timeout)
        raise error
    return ctypes.c_ssize_t(result.value).value


def _read_win32_text(hwnd, max_chars=512, timeout=80):
    buf = ctypes.create_unicode_buffer(max(2, max_chars + 1))
    USER32.GetWindowTextW(hwnd, buf, len(buf))
    if not buf.value:
        try:
            _message(hwnd, 0xd, len(buf), ctypes.addressof(buf), timeout=timeout)
        except Exception:
            pass
    return buf.value


def wfm_root():
    root = USER32.GetForegroundWindow()
    kind = ctypes.create_unicode_buffer(256)
    USER32.GetClassNameW(root, kind, len(kind))
    if kind.value != 'WFM-MainWnd':
        return None
    marker = USER32.GetDlgItem(root, 0x7e02)
    value = ctypes.create_unicode_buffer(64)
    if marker:
        _message(marker, 0xD, len(value), ctypes.addressof(value))
    if value.value not in ('WFM-NVDA-2', 'WFM-NVDA-3'):
        raise RuntimeError('Restart the environment to load the updated file manager')
    return root


LAUNCHER_ACTIONS = {
    'up': 1, 'down': 2, 'home': 3, 'end': 4, 'page_up': 5, 'page_down': 6,
    'enter': 7, 'activate': 7, 'space': 7, 'backspace': 8, 'back': 8, 'escape': 8, 'left': 8, 'right': 9,
}


def window_class(hwnd):
    if not hwnd:
        return ''
    kind = ctypes.create_unicode_buffer(256)
    get_class = getattr(globals().get('USER32'), 'GetClassNameW', None)
    if get_class is not None:
        get_class(hwnd, kind, len(kind))
    return kind.value


def foreground_is_orphaned(hwnd):
    """Only absent focus or known Wine shell surfaces, never a real app/dialog."""
    if not hwnd:
        return True
    if window_class(hwnd) not in ('Shell_TrayWnd', 'Shell_SecondaryTrayWnd', 'Progman', 'WorkerW'):
        return False
    # A live system menu is a legitimate interactive surface.
    query = getattr(USER32, 'GetGUIThreadInfo', None)
    if query is not None:
        try:
            thread = USER32.GetWindowThreadProcessId(hwnd, None)
            info = GUIThreadInfo(); info.cbSize = ctypes.sizeof(info)
            if thread and query(thread, ctypes.byref(info)) and (info.menuOwner or info.flags & 0x1c):
                return False
        except Exception:
            pass
    return True


def launcher_root():
    root = USER32.GetForegroundWindow()
    if not root:
        return None
    kind = ctypes.create_unicode_buffer(256)
    USER32.GetClassNameW(root, kind, len(kind))
    return root if kind.value == 'WL-LauncherWnd' else None


def shortcut_target():
    """Read a real selected executable or the foreground process image, never launch it."""
    root = USER32.GetForegroundWindow()
    if not root:
        return ''
    if wfm_root():
        if _message(root, 0x8000 + 0x4e, 21, 2, timeout=500) != 1:
            return ''
        marker = USER32.GetDlgItem(root, 0x7e07)
        value = ctypes.create_unicode_buffer(2048)
        if not marker:
            return ''
        _message(marker, 0xD, len(value), ctypes.addressof(value))
        path = value.value
    else:
        pid = wintypes.DWORD()
        USER32.GetWindowThreadProcessId(root, ctypes.byref(pid))
        if not pid.value or pid.value == os.getpid():
            return ''
        handle = KERNEL32.OpenProcess(0x1000, False, pid.value)
        if not handle:
            return ''
        try:
            value = ctypes.create_unicode_buffer(2048)
            size = wintypes.DWORD(len(value))
            query_image = getattr(KERNEL32, 'QueryFullProcessImageNameW', None)
            if query_image is None:
                return ''
            query_image.argtypes = [wintypes.HANDLE, wintypes.DWORD, wintypes.LPWSTR, ctypes.POINTER(wintypes.DWORD)]
            query_image.restype = wintypes.BOOL
            if not query_image(handle, 0, value, ctypes.byref(size)):
                return ''
            path = value.value
        finally:
            KERNEL32.CloseHandle(handle)
    if USER32.GetForegroundWindow() != root:
        return ''
    if not re.fullmatch(r'[A-Za-z]:\\[^\x00-\x1f]+\.exe', path, re.IGNORECASE):
        return ''
    return path


def wfm_text(text):
    if not wfm_root():
        return False
    info = GUIThreadInfo(); info.cbSize = ctypes.sizeof(info)
    thread = USER32.GetWindowThreadProcessId(USER32.GetForegroundWindow(), None)
    if not USER32.GetGUIThreadInfo(thread, ctypes.byref(info)) or not info.focus:
        raise RuntimeError('No file manager input field has focus')
    kind = ctypes.create_unicode_buffer(256)
    USER32.GetClassNameW(info.focus, kind, len(kind))
    if kind.value.lower() != 'edit':
        raise RuntimeError('Select the address or search field before typing')
    value = ctypes.create_unicode_buffer(text)
    _message(info.focus, 0xC2, 1, ctypes.addressof(value))
    return True


def menu_context():
    info = GUIThreadInfo(); info.cbSize = ctypes.sizeof(info)
    thread = USER32.GetWindowThreadProcessId(USER32.GetForegroundWindow(), None)
    return info if USER32.GetGUIThreadInfo(thread, ctypes.byref(info)) and info.flags & 0x1c else None


def native_menu_text():
    if not menu_context():
        return None
    ram = globals().get('read_active_menu')
    fms = globals().get('format_menu_speech')
    if ram is not None and fms is not None:
        try:
            menu_info = ram()
            if menu_info is not None:
                spoken = fms(menu_info)
                if spoken:
                    return spoken
        except Exception:
            pass
    popup = None; inaccessible = False
    for unused in range(16):
        popup = USER32.FindWindowExW(None, popup, '#32768', None)
        if not popup:
            break
        if not USER32.IsWindowVisible(popup):
            continue
        menu = _message(popup, 0x1e1)
        count = USER32.GetMenuItemCount(menu)
        if not 0 < count <= 256:
            inaccessible = True
            continue
        for index in range(count):
            state = USER32.GetMenuState(menu, index, 0x400)
            if state != 0xffffffff and state & 0x80:
                text = ctypes.create_unicode_buffer(1025)
                USER32.GetMenuStringW(menu, index, text, len(text), 0x400)
                if text.value:
                    return text.value.replace('&', '').split('\t')[0] + f'. Mục trình đơn {index+1} trên {count}.'
    if inaccessible:
        return 'Trình đơn đang mở nhưng Wine chưa cung cấp tên mục cho NVDA. Nhấn Quay lại để mở menu điều khiển, chọn Escape để đóng trình đơn.'
    return 'Trình đơn đang mở. Vuốt lên hoặc xuống để chọn mục; nhấn Quay lại để mở menu điều khiển, chọn Escape để đóng trình đơn.'


def native_menu_key(action):
    nav = globals().get('navigate_menu')
    if nav is not None and action in ('up', 'down', 'left', 'right', 'enter', 'escape', 'home', 'end'):
        try:
            res = nav(action)
            if isinstance(res, dict) and res.get('handled'):
                return True
        except Exception:
            pass
    info = menu_context()
    keys = {'up':0x26, 'down':0x28, 'left':0x25, 'right':0x27, 'enter':0x0d,
            'escape':0x1b, 'home':0x24, 'end':0x23}
    if not info or action not in keys:
        return False
    owner = info.menuOwner or USER32.GetForegroundWindow()
    if not USER32.PostMessageW(owner, 0x100, keys[action], 0):
        raise RuntimeError('Menu did not accept the navigation message')
    USER32.PostMessageW(owner, 0x101, keys[action], 0xc0000000)
    return True


def control_family(kind):
    value = (kind or '').lower()
    match = re.match(r'^windowsforms10\.([a-z0-9_]+)\.', value)
    family = match.group(1) if match else value
    if family.startswith('richedit'):
        return 'edit'
    if family == '_el_label':
        return 'static'
    clf = globals().get('classify_control_family')
    if clf is not None:
        mapped = clf(family)
        if mapped and mapped != 'unknown':
            return mapped
    return family


def recover_legacy_text(text):
    """Conservative display repair for known GBK-as-Latin1 signatures, never a code-page change.
    Latin accents alone are not evidence. Keep originals in diagnostics and never rewrite input/files.
    """
    if not isinstance(text, str) or len(text) > 8000:
        return text
    def utf8_piece(value):
        try:
            raw = b''.join(bytes([ord(c)]) if ord(c) <= 255 else c.encode('cp1252') for c in value)
            if sum(0xc2 <= byte <= 0xf4 for byte in raw) < 2:
                return value
            candidate = raw.decode('utf-8')
            if candidate.encode('utf-8') != raw or not re.search(r'[\u0100-\uffff\U00010000-\U0010ffff]', candidate):
                return value
            return candidate
        except (UnicodeError, ValueError):
            return value
    recovered = utf8_piece(text)
    if recovered != text:
        return recovered
    text = ''.join(utf8_piece(part) for part in re.split(r'([ \t\r\n]+)', text))
    if not re.search(r'[ÐÓÊÎÏÒÔÖ¿¼½µ¶±×£¢¬ÂÃÅÆÇËÌÍÑÕÙÚÛÝÞ]{2}', text):
        return text
    def piece(value):
        try:
            candidate = value.encode('latin1').decode('gbk')
            if candidate.encode('gbk').decode('latin1') != value:
                return value
        except (UnicodeError, LookupError):
            return value
        if not any(word in candidate for word in ('信息', '语音', '配置', '键盘', '退出', '保存')):
            return value
        return candidate
    candidate = piece(text)
    if candidate != text:
        return candidate
    return ''.join(piece(part) if not part.isspace() else part for part in re.split(r'(\s+)', text))


def native_role(hwnd):
    kind = ctypes.create_unicode_buffer(256)
    USER32.GetClassNameW(hwnd, kind, len(kind))
    raw_kind = kind.value
    style = USER32.GetWindowLongW(hwnd, -16)
    clf = globals().get('classify_control_family')
    if clf is not None:
        fam = clf(raw_kind, style)
        role_map = {
            'button': 'BUTTON', 'checkbox': 'CHECKBOX', 'radiobutton': 'RADIOBUTTON',
            'groupbox': 'GROUPING', 'edit': 'EDITABLETEXT', 'richedit': 'EDITABLETEXT',
            'listbox': 'LIST', 'combobox': 'COMBOBOX', 'comboboxex': 'COMBOBOX',
            'listview': 'LIST', 'treeview': 'TREEVIEW', 'tabcontrol': 'TABCONTROL',
            'toolbar': 'TOOLBAR', 'statusbar': 'STATUSBAR', 'progressbar': 'PROGRESSBAR',
            'trackbar': 'SLIDER', 'updown': 'SPINBUTTON', 'syslink': 'LINK',
            'datetimepick': 'EDITABLETEXT', 'header': 'HEADER', 'scrollbar': 'SCROLLBAR',
            'static': 'STATICTEXT',
        }
        if fam in role_map:
            return role_map[fam]
    family = control_family(raw_kind)
    if family == 'button':
        btn_style = style & 15
        return 'GROUPING' if btn_style == 7 else 'RADIOBUTTON' if btn_style in (4, 9) else 'CHECKBOX' if btn_style in (2, 3, 5, 6) else 'BUTTON' if btn_style in (0, 1, 11) else None
    return {'edit':'EDITABLETEXT', 'listbox':'LIST', 'combobox':'COMBOBOX', 'syslistview32':'LIST',
            'systreeview32':'TREEVIEW', 'msctls_trackbar32':'SLIDER', 'static':'STATICTEXT'}.get(family)


def focus_native_control(target, root, report=None):
    """Explicit review activation only. Verify actual focus; report each failure boundary."""
    def result(ok, reason, **details):
        if report:
            report(dict(target=int(target), root=int(root), ok=bool(ok), reason=reason, **details))
        return bool(ok)
    foreground = USER32.GetForegroundWindow()
    if foreground != root or USER32.GetAncestor(target, 2) != root:
        return result(False, 'window-changed', foreground=int(foreground or 0))
    if not USER32.IsWindowEnabled(target) or not USER32.IsWindowVisible(target):
        return result(False, 'target-unavailable')
    held = [key for key in (0x10, 0x11, 0x12, 0x5b, 0x5c) if USER32.GetAsyncKeyState(key) & 0x8000]
    if held:
        return result(False, 'modifiers-held', virtualKeys=held)
    current = ctypes.windll.kernel32.GetCurrentThreadId()
    thread = USER32.GetWindowThreadProcessId(target, None)
    if not thread:
        return result(False, 'target-thread-gone')
    attached = current != thread and USER32.AttachThreadInput(current, thread, True)
    if current != thread and not attached:
        return result(False, 'attach-failed', thread=int(thread), error=int(ctypes.windll.kernel32.GetLastError()))
    try:
        if USER32.GetForegroundWindow() != root:
            return result(False, 'foreground-changed-after-attach')
        USER32.SetFocus(target)
        info = GUIThreadInfo(); info.cbSize = ctypes.sizeof(info)
        queried = USER32.GetGUIThreadInfo(thread, ctypes.byref(info))
        focused = bool(queried and (info.focus == target or USER32.IsChild(target, info.focus)))
        return result(focused, 'focused' if focused else 'focus-not-observed', thread=int(thread), nativeFocus=int(info.focus or 0))
    finally:
        if attached:
            detached = USER32.AttachThreadInput(current, thread, False)
            if report:
                report(dict(target=int(target), reason='detach', ok=bool(detached)))


def native_inventory(root=None):
    """Bounded structure, not values: unknown/custom classes and Edit contents are never read."""
    root = root or USER32.GetForegroundWindow()
    result = dict(hwnd=int(root or 0), controls=[], limited=False, source='Win32')
    if not root:
        return result
    started = time.monotonic()
    @ENUM_WND_PROC
    def visit(hwnd, unused):
        if len(result['controls']) >= 96 or time.monotonic()-started > .15:
            result['limited'] = True; return False
        kind = ctypes.create_unicode_buffer(256)
        USER32.GetClassNameW(hwnd, kind, len(kind))
        family = control_family(kind.value)
        role = native_role(hwnd)
        text_val = _read_win32_text(hwnd, 512, timeout=80) if family in ('static', 'button') else ''
        result['controls'].append(dict(hwnd=int(hwnd), kind=kind.value, role=role or 'UNKNOWN',
            text=text_val, visible=bool(USER32.IsWindowVisible(hwnd)), enabled=bool(USER32.IsWindowEnabled(hwnd)),
            tabstop=bool(USER32.GetWindowLongW(hwnd, -16) & 0x10000), controlId=int(USER32.GetDlgCtrlID(hwnd))))
        return True
    with _ENUM_LOCK:
        USER32.EnumChildWindows(root, visit, 0)
    result['elapsedMs'] = round((time.monotonic()-started)*1000)
    return result


def native_tab_targets(root):
    """Visible, enabled interactive child controls for fallback Tab cycling on raw Win32 windows."""
    inv = native_inventory(root)
    interactive_roles = ('EDITABLETEXT', 'BUTTON', 'CHECKBOX', 'RADIOBUTTON', 'LIST', 'COMBOBOX', 'TREEVIEW', 'SLIDER')
    interactive = [c for c in inv['controls'] if c['visible'] and c['enabled'] and c['role'] in interactive_roles]
    tabstops = [c for c in interactive if c.get('tabstop')]
    return tabstops or interactive


def active_editable_prompt():
    """Return metadata for an active editable field (or sole visible editable child when stuck on root)."""
    root, pid, focus_hwnd = native_focus_identity()
    if not root or not pid:
        return None
    if focus_hwnd and focus_hwnd != root:
        if not USER32.IsWindowVisible(focus_hwnd) or not USER32.IsWindowEnabled(focus_hwnd):
            return None
        kind = ctypes.create_unicode_buffer(256)
        USER32.GetClassNameW(focus_hwnd, kind, len(kind))
        if control_family(kind.value) != 'edit':
            return None
        style = USER32.GetWindowLongW(focus_hwnd, -16)
        if style & 0x800:
            return None
        return dict(hwnd=int(focus_hwnd), root=int(root), pid=pid, password=bool(style & 0x20))
    inv = native_inventory(root)
    if inv.get('limited'):
        return None
    edits = []
    for c in inv['controls']:
        if c['role'] == 'EDITABLETEXT' and c['visible'] and c['enabled']:
            style = USER32.GetWindowLongW(c['hwnd'], -16)
            if not (style & 0x800):
                edits.append((c['hwnd'], bool(style & 0x20)))
    if len(edits) == 1 and native_focus_identity() == (root, pid, focus_hwnd):
        return dict(hwnd=int(edits[0][0]), root=int(root), pid=pid, password=edits[0][1])
    return None


def send_targeted_edit(payload, report=None):
    """Explicit Android editor submission. Refuse stale/ambiguous targets, never log text."""
    parts = payload.split(':', 5)
    if len(parts) != 6 or not all(re.fullmatch(r'[0-9]{1,20}', p) for p in parts[:3]):
        return False, 'invalid-edit-target'
    root, hwnd, pid = map(int, parts[:3])
    password, enter, value = parts[3:]
    if not root or not hwnd or not pid or password not in ('0', '1') or enter not in ('0', '1', '2') or len(value) > 256 or (not value and enter == '0'):
        return False, 'invalid-edit-target'
    if enter == '2' and (password != '0' or not re.fullmatch(r'[0-9]{1,10}', value) or int(value) > 2147483647):
        return False, 'invalid-edit-target'
    expected = dict(root=root, hwnd=hwnd, pid=pid, password=password == '1')
    if active_editable_prompt() != expected:
        return False, 'edit-target-changed'
    identity = native_focus_identity()
    if identity[:2] != (root, pid):
        return False, 'edit-target-changed'
    if identity[2] != hwnd:
        if identity[2] not in (0, root) or not focus_native_control(hwnd, root, report):
            return False, 'edit-focus-unavailable'
    if native_focus_identity() != (root, pid, hwnd) or active_editable_prompt() != expected:
        return False, 'edit-target-changed'
    if enter == '2':
        _message(hwnd, 0xb1, 0, -1)
        if native_focus_identity() != (root, pid, hwnd) or active_editable_prompt() != expected:
            return False, 'edit-target-changed'
    if value:
        send_text(value)
    if enter in ('1', '2'):
        if native_focus_identity() != (root, pid, hwnd):
            return (True, 'text-sent-enter-skipped') if value else (False, 'edit-target-changed')
        keyboardHandler.KeyboardInputGesture.fromName('enter').send()
    return True, 'edit-input-dispatched'


def dialog_brief(text, previous_registration_failure=False):
    if previous_registration_failure and 'Install finished' in text:
        return 'Ứng dụng báo cài xong, nhưng trước đó đăng ký thư viện .NET đã lỗi. Chưa thể xác nhận cài đặt thành công.'
    if 'RegistrationServices.RegisterAssembly' in text and 'not implemented' in text:
        return 'Không hoàn tất được việc đăng ký thư viện .NET: môi trường chưa triển khai chức năng này. Có thể đọc đầy đủ thông báo trong phần Đọc màn hình.'
    if len(text) > 300 and re.search(r'(?:\r?\n| )\s*at [A-Za-z_][\w.]+\s*\(', text):
        first = text.splitlines()[0][:240]
        return first + '. Có chi tiết kỹ thuật trong mục Đọc đầy đủ thông báo.'
    return recover_legacy_text(text)

def native_window_snapshot(labels_only=False, deadline=None):
    """Read labels/buttons only. Never read Edit/custom control values or password contents."""
    root = USER32.GetForegroundWindow()
    kind = ctypes.create_unicode_buffer(256); title = ctypes.create_unicode_buffer(512)
    USER32.GetClassNameW(root, kind, len(kind)); USER32.GetWindowTextW(root, title, len(title))
    result = dict(hwnd=int(root or 0), kind=kind.value, title=title.value, controls=[])
    if not root:
        result['dialog'] = False
        return result
    budget = 6000
    @ENUM_WND_PROC
    def visit(hwnd, unused):
        nonlocal budget
        if (deadline is not None and time.monotonic() >= deadline) or len(result['controls']) >= 48 or budget <= 0:
            result['limited'] = True
            return False
        if not USER32.IsWindowVisible(hwnd):
            return True
        child_kind = ctypes.create_unicode_buffer(256)
        USER32.GetClassNameW(hwnd, child_kind, len(child_kind))
        family = control_family(child_kind.value)
        if family not in ('static', 'button') or (labels_only and family != 'static'):
            return True
        remaining = 80 if deadline is None else min(80, int((deadline-time.monotonic())*1000))
        if remaining <= 0:
            result['limited'] = True
            return False
        text_val = _read_win32_text(hwnd, min(1024, budget), timeout=remaining)
        if labels_only:
            if text_val:
                result['controls'].append(dict(hwnd=int(hwnd), family=family, text=text_val))
                budget -= len(text_val)
            return True
        if text_val:
            style = USER32.GetWindowLongW(hwnd, -16) & 0xf
            role = 'group' if family == 'button' and style == 7 else 'radio' if family == 'button' and style in (4, 9) else 'check' if family == 'button' and style in (2, 3, 5, 6) else family
            result['controls'].append(dict(hwnd=int(hwnd), kind=child_kind.value, family=family, role=role,
                text=text_val, enabled=bool(USER32.IsWindowEnabled(hwnd))))
            budget -= len(text_val)
        return True
    # Never queue a movement key behind a slow full dialog inventory.
    if deadline is None:
        with _ENUM_LOCK:
            USER32.EnumChildWindows(root, visit, 0)
    elif _ENUM_LOCK.acquire(timeout=max(0, deadline-time.monotonic())):
        try:
            USER32.EnumChildWindows(root, visit, 0)
        finally:
            _ENUM_LOCK.release()
    else:
        result['limited'] = True
    result['dialog'] = kind.value == '#32770'
    return result


def native_window_text(snapshot=None, include_buttons=False):
    snapshot = snapshot or native_window_snapshot()
    labels = [snapshot.get('title', '')]
    labels.extend(control['text'] + ({'button':'. Nút', 'group':'. Nhóm', 'check':'. Ô chọn', 'radio':'. Nút chọn'}.get(control.get('role', control['family']), '')) for control in snapshot['controls'] if control['family'] in ('static', 'button') and (include_buttons or control['family'] == 'static'))
    seen = set(); parts = []
    for label in labels:
        if label and label not in seen:
            seen.add(label); parts.append(label)
    return recover_legacy_text('. '.join(parts))


def native_focus_identity():
    root = USER32.GetForegroundWindow()
    pid = wintypes.DWORD()
    thread = USER32.GetWindowThreadProcessId(root, ctypes.byref(pid))
    info = GUIThreadInfo(); info.cbSize = ctypes.sizeof(info)
    USER32.GetGUIThreadInfo(thread, ctypes.byref(info))
    return (int(root or 0), pid.value, int(info.focus or 0))


def native_edit_text(hwnd, action=None):
    """Bounded Edit fallback; avoid Wine's cross-process EM_GETLINE marshalling.

    WM_GETTEXT has a capacity parameter. EM_GETSEL with zero pointers and
    EM_LINEINDEX return scalars. Never request text from a password control.
    Refuse deep/long lines rather than return a misleading whole document.
    """
    if USER32.GetWindowLongW(hwnd, -16) & 0x20 or _message(hwnd, 0xd2):
        return 'Ô mật khẩu.'
    line = _message(hwnd, 0xc9, -1)
    if line < 0:
        return 'Chưa đọc được dòng hiện tại.'
    base = _message(hwnd, 0xbb, line)
    if base < 0 or base >= 65536:
        return 'Chưa đọc được dòng hiện tại.'
    line_length = _message(hwnd, 0xc1, base)
    if line_length < 0:
        return 'Chưa đọc được dòng hiện tại.'
    total = _message(hwnd, 0xe)
    if total < 0 or total > 65536 or base > total:
        return 'Chưa đọc được dòng hiện tại.'
    capacity = total + 1
    value = ctypes.create_unicode_buffer(capacity)
    copied = _message(hwnd, 0xd, capacity, ctypes.addressof(value))
    if copied < 0 or copied >= capacity or copied != total:
        return 'Chưa đọc được dòng hiện tại.'
    if copied < base:
        return 'Chưa đọc được dòng hiện tại.'
    raw = ctypes.string_at(ctypes.addressof(value), copied * 2)
    line_raw = raw[base*2:(base+min(line_length,1024))*2]
    for offset in range(0, len(line_raw), 2):
        if line_raw[offset:offset+2] in (b'\r\x00', b'\n\x00'):
            line_raw = line_raw[:offset]
            break
    if action in ('left', 'right'):
        packed = _message(hwnd, 0xb0, 0, 0)
        if packed == -1 or (packed & 0xffffffff) == 0xffffffff:
            return 'Chưa đọc được ký tự ở vị trí này.'
        start, end = packed & 0xffff, (packed >> 16) & 0xffff
        if start != end:
            return 'Đã chọn ' + str(abs(end-start)) + ' ký tự.'
        offset = (start-base)*2
        if offset < 0:
            return 'Chưa đọc được ký tự ở vị trí này.'
        if offset >= len(line_raw):
            return 'Cuối dòng.' if start-base == line_length and line_length <= 1024 else 'Chưa đọc được ký tự ở vị trí này.'
        unit = line_raw[offset:offset+2]
        if 0xd800 <= int.from_bytes(unit, 'little') <= 0xdbff:
            unit = line_raw[offset:offset+4]
        elif 0xdc00 <= int.from_bytes(unit, 'little') <= 0xdfff and offset >= 2:
            previous = line_raw[offset-2:offset]
            if 0xd800 <= int.from_bytes(previous, 'little') <= 0xdbff:
                unit = previous+unit
        return unit.decode('utf-16-le', errors='replace') or 'Trống'
    text = recover_legacy_text(line_raw.decode('utf-16-le', errors='replace'))
    return (text or 'Dòng trống') + ('. Ô nhập liệu.' if action is None else '')


def game_list_sample(identity, budget_ms=150, previous=None, row_only=False):
    """Read the real game list/speech surface, without moving focus or reading edit values.
    This is a bounded, Win32-only observation; safe to call on the key mailbox thread.
    None means no trustworthy sample, not an empty list.
    """
    root, pid, focus = identity
    if not root or not focus or pid == os.getpid():
        return None
    kind = ctypes.create_unicode_buffer(256)
    USER32.GetClassNameW(root, kind, len(kind))
    if kind.value != 'WTWindow':
        return None
    USER32.GetClassNameW(focus, kind, len(kind))
    if control_family(kind.value) != 'listbox':
        return None
    if USER32.GetAncestor(focus, 2) != root or not USER32.IsWindowVisible(focus):
        return None
    style = USER32.GetWindowLongW(focus, -16)
    if style & 0x2000 or (style & 0x30 and not style & 0x40):
        return None
    deadline = time.monotonic() + budget_ms / 1000.0
    def read(message, wparam=0, lparam=0):
        remaining = int((deadline-time.monotonic())*1000)
        if remaining <= 0:
            raise TimeoutError('Game sample budget exhausted')
        return _message(focus, message, wparam, lparam, timeout=min(50, remaining))
    try:
        count = read(0x18B)
        index = read(0x188) if count > 0 else -1
    except OSError:
        return None
    if count < 0 or index >= count:
        return None
    item = None
    if index >= 0 or (index == -1 and count == 1):
        row = index if index >= 0 else 0
        try:
            length = read(0x18A, row)
        except OSError:
            return None
        if not 0 <= length <= 2048:
            return None
        value = ctypes.create_unicode_buffer(32769)
        try:
            copied = read(0x189, row, ctypes.addressof(value))
            if not 0 <= copied <= 2048 or read(0x188) != index:
                return None
        except OSError:
            return None
        item = (index, recover_legacy_text(value.value).strip())
    if time.monotonic() >= deadline:
        return None
    # Only a post-delivery observation can take this shortcut. A usable
    # changed row always wins over labels; still validate title and focus.
    if previous is not None and item is not None and item != previous['item']:
        title = ctypes.create_unicode_buffer(512)
        USER32.GetWindowTextW(root, title, len(title))
        row_sample = dict(identity=identity, count=count, item=item, labels={},
                          title=recover_legacy_text(title.value).strip())
        if game_content_change(previous, row_sample):
            if native_focus_identity() != identity or time.monotonic() >= deadline:
                return None
            return row_sample
    # A speculative probe is only allowed to report a verified changed row.
    # The regular timer still handles empty lists, labels and selection resets.
    if row_only:
        return None
    snapshot = native_window_snapshot(labels_only=True, deadline=deadline)
    if snapshot.get('limited'):
        return None
    if time.monotonic() >= deadline or snapshot['hwnd'] != root or snapshot['kind'] != 'WTWindow' or native_focus_identity() != identity:
        return None
    labels = {c['hwnd']: recover_legacy_text(c['text']).strip()
              for c in snapshot['controls'] if c['family'] == 'static'}
    return dict(identity=identity, count=count, item=item, labels=labels,
                title=recover_legacy_text(snapshot.get('title', '')).strip())


def game_content_change(before, after):
    """Return only newly observed content, never a guessed first selection."""
    if before is None or after is None or before['identity'] != after['identity']:
        return None
    def useful(text):
        value = text.strip(' .。').casefold()
        title = after['title'].strip(' .。').casefold()
        if not value or value in ('list', 'list box', 'danh sách', 'danh sách. chưa chọn mục nào'):
            return False
        return not (title and (value == title or re.fullmatch(re.escape(title)+r'\s*[v版本]?\s*\d+(?:\.\d+)*', value)))
    item = after['item']
    if item is not None and item != before['item'] and useful(item[1]):
        return item[1]
    changed = [value for hwnd, value in after['labels'].items()
               if hwnd in before['labels'] and before['labels'][hwnd] != value and useful(value)]
    return changed[0] if len(changed) == 1 else None


def native_console_text(mode='current'):
    """Read visible text from a Wine/Windows console window (cmd.exe, .bat, CLI apps)."""
    if is_console_class is None or read_console_screen is None:
        return None
    fg = USER32.GetForegroundWindow()
    if not fg:
        return None
    cls = ctypes.create_unicode_buffer(128)
    USER32.GetClassNameW(fg, cls, len(cls))
    if not is_console_class(cls.value):
        return None
    pid = wintypes.DWORD()
    USER32.GetWindowThreadProcessId(fg, ctypes.byref(pid))
    if not pid.value:
        return None
    snap = read_console_screen(pid.value)
    if snap is None:
        return None
    if mode == 'full':
        return snap.full_text() or 'Cửa sổ dòng lệnh trống.'
    if mode == 'diff' and _CONSOLE_TRACKER is not None:
        diff = _CONSOLE_TRACKER.diff_new_text(int(fg), snap)
        return diff or snap.current_line or None
    return snap.current_line or 'Cửa sổ dòng lệnh trống.'


def native_focus_text(edit_action=None):
    """Real Win32 selection when Wine MSAA events/roles are incomplete. Bounded calls only."""
    menu = native_menu_text()
    if menu:
        return menu
    console_reader = globals().get('native_console_text')
    if console_reader is not None:
        console_line = console_reader('current')
        if console_line:
            return console_line
    thread = USER32.GetWindowThreadProcessId(USER32.GetForegroundWindow(), None)
    info = GUIThreadInfo(); info.cbSize = ctypes.sizeof(info)
    if not USER32.GetGUIThreadInfo(thread, ctypes.byref(info)) or not info.focus:
        return None
    name = ctypes.create_unicode_buffer(256)
    USER32.GetClassNameW(info.focus, name, len(name))
    kind = control_family(name.value)
    root = USER32.GetAncestor(info.focus, 2)
    root_kind = ctypes.create_unicode_buffer(256)
    USER32.GetClassNameW(root, root_kind, len(root_kind))
    if root_kind.value == 'WFM-MainWnd' and kind in ('syslistview32', 'systreeview32', 'listview', 'treeview', 'wfm-mainwnd'):
        marker = USER32.GetDlgItem(root, 0x7e02)
        value = ctypes.create_unicode_buffer(1025)
        if marker:
            USER32.GetWindowTextW(marker, value, len(value))
        if value.value not in ('WFM-NVDA-2', 'WFM-NVDA-3'):
            return 'Trình quản lý tệp chưa có bản sửa bàn phím. Hãy đóng rồi mở lại môi trường sau khi cập nhật APK.'
        label = USER32.GetDlgItem(root, 0x7e03 if kind in ('systreeview32', 'treeview') else 0x7e01)
        USER32.GetWindowTextW(label, value, len(value))
        return value.value or 'Danh sách tệp đang cập nhật.'
    style = USER32.GetWindowLongW(info.focus, -16)
    if kind == 'edit' and style & 0x20:
        return 'Ô mật khẩu. Nội dung ẩn.'
    if kind == 'edit':
        return native_edit_text(info.focus, edit_action)
    if kind in ('listbox', 'combobox'):
        index = _message(info.focus, 0x188 if kind == 'listbox' else 0x147)
        if index < 0:
            return 'Danh sách. Chưa chọn mục nào.'
        length = _message(info.focus, 0x18A if kind == 'listbox' else 0x149, index)
        if length < 0 or length > 1024:
            return 'Mục được chọn có nội dung quá dài để đọc qua cầu nối.'
        value = ctypes.create_unicode_buffer(length + 1)
        _message(info.focus, 0x189 if kind == 'listbox' else 0x148, index, ctypes.addressof(value))
        return f'{value.value}. Mục {index + 1}.'
    if kind == 'button':
        USER32.GetWindowTextW(info.focus, name, len(name))
        if style & 0xf in (2, 3, 4, 5, 6, 9):
            state = _message(info.focus, 0xF0)
            return name.value + ('. Chọn một phần.' if state == 2 else '. Đã chọn.' if state else '. Chưa chọn.')
        return name.value + ('. Nhóm.' if style & 0xf == 7 else '. Nút.')
    if kind in ('syslistview32', 'listview') and globals().get('read_listview_focus') is not None:
        try:
            lv_info = read_listview_focus(info.focus)
            if lv_info is not None:
                if globals().get('enrich_control_info') is not None:
                    lv_info = enrich_control_info(lv_info, hwnd=info.focus)
                return format_listview_speech(lv_info)
        except Exception:
            pass
    if kind in ('systreeview32', 'treeview') and globals().get('read_treeview_focus') is not None:
        try:
            tv_info = read_treeview_focus(info.focus)
            if tv_info is not None:
                if globals().get('enrich_control_info') is not None:
                    tv_info = enrich_control_info(tv_info, hwnd=info.focus)
                return format_treeview_speech(tv_info)
        except Exception:
            pass
    if globals().get('read_common_control') is not None and kind in (
        'tabcontrol', 'toolbar', 'statusbar', 'progressbar', 'trackbar', 'msctls_trackbar32',
        'updown', 'syslink', 'comboboxex', 'datetimepick', 'header', 'scrollbar',
        'checkbox', 'radiobutton', 'button', 'listbox', 'combobox'
    ):
        try:
            cc_info = read_common_control(info.focus)
            if cc_info is not None:
                if globals().get('enrich_control_info') is not None:
                    cc_info = enrich_control_info(cc_info, hwnd=info.focus)
                text = format_common_control_speech(cc_info)
                if text:
                    return text
        except Exception:
            pass
    if kind == 'msctls_trackbar32':
        USER32.GetWindowTextW(info.focus, name, len(name))
        return f'{name.value or "Thanh trượt"}. Giá trị {_message(info.focus, 0x400)}.'
    return None


def send_text(text):
    """KEYEVENTF_UNICODE handles Vietnamese independently of the Wine keyboard layout."""
    class KeyInput(ctypes.Structure):
        _fields_ = [('vk', wintypes.WORD), ('scan', wintypes.WORD), ('flags', wintypes.DWORD),
                    ('time', wintypes.DWORD), ('extra', ctypes.c_size_t)]
    class InputUnion(ctypes.Union):
        _fields_ = [('key', KeyInput), ('padding', ctypes.c_byte * (32 if ctypes.sizeof(ctypes.c_void_p) == 8 else 24))]
    class Input(ctypes.Structure):
        _fields_ = [('type', wintypes.DWORD), ('data', InputUnion)]
    send = USER32.SendInput
    send.argtypes = [wintypes.UINT, ctypes.POINTER(Input), ctypes.c_int]
    raw = text.encode('utf-16-le')
    for i in range(0, len(raw), 2):
        unit = int.from_bytes(raw[i:i+2], 'little')
        events = (Input * 2)()
        for j, flags in enumerate((4, 6)):
            events[j].type = 1; events[j].data.key.scan = unit; events[j].data.key.flags = flags
        if send(2, events, ctypes.sizeof(Input)) != 2:
            raise OSError('Windows rejected text input')


USER32.EnumWindows.argtypes = [ENUM_WND_PROC, wintypes.LPARAM]
USER32.IsWindowVisible.argtypes = [wintypes.HWND]
USER32.IsWindowEnabled.argtypes = [wintypes.HWND]
USER32.IsWindow.argtypes = [wintypes.HWND]
USER32.IsIconic.argtypes = [wintypes.HWND]
USER32.ShowWindow.argtypes = [wintypes.HWND, ctypes.c_int]
USER32.SetForegroundWindow.argtypes = [wintypes.HWND]
USER32.AttachThreadInput.argtypes = [wintypes.DWORD, wintypes.DWORD, wintypes.BOOL]
USER32.GetWindow.argtypes = [wintypes.HWND, wintypes.UINT]
USER32.GetWindow.restype = wintypes.HWND
USER32.FindWindowW.argtypes = [wintypes.LPCWSTR, wintypes.LPCWSTR]
USER32.FindWindowW.restype = wintypes.HWND
USER32.FindWindowExW.argtypes = [wintypes.HWND, wintypes.HWND, wintypes.LPCWSTR, wintypes.LPCWSTR]
USER32.FindWindowExW.restype = wintypes.HWND
USER32.GetMenuItemCount.argtypes = [wintypes.HMENU]
USER32.GetMenuState.argtypes = [wintypes.HMENU, wintypes.UINT, wintypes.UINT]
USER32.GetMenuState.restype = wintypes.UINT
USER32.GetMenuStringW.argtypes = [wintypes.HMENU, wintypes.UINT, wintypes.LPWSTR, ctypes.c_int, wintypes.UINT]
USER32.PostMessageW.argtypes = [wintypes.HWND, wintypes.UINT, ctypes.c_size_t, ctypes.c_ssize_t]


def runtime_windows():
    windows = []
    @ENUM_WND_PROC
    def visit(hwnd, unused):
        if len(windows) >= 128:
            return False
        if not USER32.IsWindowVisible(hwnd) or USER32.GetWindowLongW(hwnd, -20) & (0x80 | 0x08000000):
            return True
        title = ctypes.create_unicode_buffer(256); kind = ctypes.create_unicode_buffer(256)
        USER32.GetWindowTextW(hwnd, title, len(title)); USER32.GetClassNameW(hwnd, kind, len(kind))
        owner = USER32.GetWindow(hwnd, 4)
        if title.value and kind.value not in ('Progman', 'Shell_TrayWnd', '#32769'):
            if USER32.IsWindowEnabled(hwnd) and not (owner and USER32.IsWindowVisible(owner) and USER32.IsWindowEnabled(owner)):
                windows.append((hwnd, title.value, kind.value))
        return True
    with _ENUM_LOCK:
        USER32.EnumWindows(visit, 0)
    return windows


def activate_window(hwnd):
    if not USER32.IsWindow(hwnd):
        raise RuntimeError('The selected window has closed')
    current = ctypes.windll.kernel32.GetCurrentThreadId()
    foreground = USER32.GetWindowThreadProcessId(USER32.GetForegroundWindow(), None)
    target = USER32.GetWindowThreadProcessId(hwnd, None)
    attached = []
    try:
        for thread in set((foreground, target)) - {current, 0}:
            if USER32.AttachThreadInput(current, thread, True):
                attached.append(thread)
        if USER32.IsIconic(hwnd):
            USER32.ShowWindow(hwnd, 9)
        USER32.SetForegroundWindow(hwnd)
    finally:
        for thread in reversed(attached):
            USER32.AttachThreadInput(current, thread, False)
    return USER32.GetForegroundWindow() == hwnd


def _launch_winlator_exe(exe_path, workdir='C:\\windows', params=None):
    if not exe_path or not os.path.isfile(exe_path):
        return False
    try:
        res = ctypes.windll.shell32.ShellExecuteW(0, 'open', exe_path, params, workdir, 1)
        return int(res or 0) > 32
    except Exception:
        return False


def switch_window(files_only=False, reverse=False):
    current = USER32.GetForegroundWindow()
    choices = [row for row in runtime_windows() if (row[2]=='WFM-MainWnd' if files_only else row[0]!=current)]
    if not choices:
        if files_only and _launch_winlator_exe(r'C:\winlator-nvda\filemanager\wfm.exe'):
            ui.message('Đang mở Trình quản lý tệp.'); return
        ui.message('Không có cửa sổ khác đang mở.' if not files_only else 'Trình quản lý tệp chưa mở.'); return
    hwnd, title, kind = choices[-1 if reverse else 0]
    activate_window(hwnd)
    return hwnd, title


def shell_action(action):
    launcher = USER32.FindWindowW('WL-LauncherWnd', None)
    tray = USER32.FindWindowW('Shell_TrayWnd', None)
    desktop = USER32.FindWindowW('Progman', None)
    commands = {'desktop': (0x8001, None), 'start_menu': (0x8002, '--start'),
                'win_run': (0x8003, '--run')}
    if action not in commands:
        return 'unavailable'
    message, params = commands[action]
    if launcher and USER32.IsWindow(launcher):
        activate_window(launcher)
        if USER32.PostMessageW(launcher, message, 0, 0):
            return 'pending'
        raise RuntimeError('The launcher rejected the shell command')
    if _launch_winlator_exe(r'C:\winlator-nvda\launcher\winlator-launcher.exe', params=params):
        ui.message({'desktop': 'Đang mở Màn hình chính.', 'start_menu': 'Đang mở Chương trình.',
                    'win_run': 'Đang mở hộp thoại Chạy lệnh.'}[action])
        return 'pending'
    if action == 'start_menu':
        start = USER32.GetDlgItem(tray, 0) if tray else None
        if not start or window_class(start).lower() != 'button' or not USER32.IsWindowVisible(start):
            ui.message('Môi trường Wine này không có trình đơn Start. Dùng danh sách cửa sổ để đổi ứng dụng.')
            return 'unavailable'
        if not USER32.PostMessageW(start, 0xf5, 0, 0):
            raise RuntimeError('The Wine shell rejected Start')
        return 'pending'
    if action == 'win_run' and tray:
        keyboardHandler.KeyboardInputGesture.fromName('windows+r').send()
        return 'pending'
    if action == 'desktop':
        if desktop and activate_window(desktop):
            ui.message('Màn hình nền Windows.'); return 'changed'
        if not desktop:
            ui.message('Môi trường Wine này chưa cung cấp màn hình nền có thể điều khiển. '
                       'Computer là đầu danh sách ổ đĩa. Dùng danh sách cửa sổ để đổi ứng dụng.')
        else:
            ui.message('Wine chưa chuyển được sang màn hình nền. Dùng danh sách cửa sổ để kiểm tra.')
        return 'unavailable'
    ui.message('Chưa mở được ' + {'start_menu': 'Chương trình',
                                  'win_run': 'hộp thoại Chạy lệnh'}[action] + '.')
    return 'unavailable'


def shell_feedback_text(action):
    """Observe the requested surface, not merely the presence of a foreground HWND."""
    hwnd = USER32.GetForegroundWindow()
    kind = window_class(hwnd)
    if action == 'start_menu' and kind != 'WL-LauncherWnd':
        if kind not in ('Shell_TrayWnd', 'Shell_SecondaryTrayWnd', 'Progman', '#32768', '#32769'):
            return None
        text = native_menu_text()
        return 'Trình đơn Start. ' + text if text else None
    if not hwnd:
        return None
    title = ctypes.create_unicode_buffer(256)
    USER32.GetWindowTextW(hwnd, title, len(title))
    if action == 'win_run':
        if kind == 'WL-RunDlgWnd' or (kind == '#32770' and title.value.strip().casefold() in ('run', 'chạy lệnh', '运行')):
            return 'Hộp thoại Chạy lệnh.'
        return None
    if kind != 'WL-LauncherWnd':
        return None
    listbox = USER32.GetDlgItem(hwnd, 101)
    if not listbox or native_focus_identity()[2] != listbox:
        return None
    if action == 'desktop' and title.value == 'Màn hình chính':
        return 'Màn hình chính.'
    if action == 'start_menu' and title.value.startswith('Chương trình'):
        return 'Chương trình.'
    return None


def label(control):
    text = control.GetLabel().replace('&', '').strip()
    container = control.GetContainingSizer()
    labels = [item.GetWindow() for item in container.GetChildren() if item.IsWindow() and isinstance(item.GetWindow(), wx.StaticText)] if container else []
    caption = labels[0].GetLabel().replace('&', '').strip() if len(labels)==1 else ''
    prefix = caption + '. ' if caption else ''
    if isinstance(control, wx.TextCtrl):
        if control.HasFlag(wx.TE_PASSWORD):
            return 'Ô mật khẩu. Nội dung ẩn.'
        return prefix + (control.GetValue()[:1024] or 'Trống') + '. Ô nhập liệu.'
    if isinstance(control, wx.ListCtrl):
        index = control.GetFocusedItem()
        if index < 0:
            index = control.GetFirstSelected()
        if index >= 0:
            return f'{control.GetItemText(index)}. Mục {index+1} trên {control.GetItemCount()}.'
    if isinstance(control, (wx.ListBox, wx.Choice, wx.ComboBox)):
        selected = control.GetSelection()
        if selected != wx.NOT_FOUND:
            return prefix + f'{control.GetString(selected)}. Mục {selected+1} trên {control.GetCount()}.'
    if isinstance(control, wx.CheckBox):
        state = control.Get3StateValue() if control.Is3State() else int(control.GetValue())
        return text + ('. Chọn một phần.' if state==2 else '. Đã chọn.' if state else '. Chưa chọn.')
    if isinstance(control, wx.Slider):
        return f'{caption or text or "Thanh trượt"}. {control.GetValue()}.'
    return text or control.GetName() or 'Điều khiển NVDA'


def announce(control):
    speech.cancelSpeech(); ui.message(label(control))


def dispatch(control, eventType):
    event = wx.CommandEvent(eventType.typeId, control.GetId())
    event.SetEventObject(control)
    if isinstance(control, (wx.ListBox, wx.Choice, wx.ComboBox)):
        event.SetInt(control.GetSelection())
        event.SetString(control.GetStringSelection())
    elif isinstance(control, wx.CheckBox):
        event.SetInt(control.Get3StateValue() if control.Is3State() else int(control.GetValue()))
    control.GetEventHandler().ProcessEvent(event)


class TouchMenu:
    """The choices and handlers come from NVDA's live wx.Menu, not a copied command list."""
    def __init__(self):
        self.dialog = None
        self.levels = []
        self.items = []
        self.windowMode = False
        self.returnWindow = None
        self.pendingWindow = None

    @property
    def active(self):
        return bool(self.dialog and self.dialog.IsShown() and USER32.GetForegroundWindow() == self.dialog.GetHandle())

    def open(self):
        import gui
        if self.active:
            announce(self.list)
            return
        self.close()
        self.returnWindow = USER32.GetForegroundWindow()
        self.windowMode = False
        self.dialog = wx.Dialog(gui.mainFrame, title='Trình đơn NVDA', size=(520, 420))
        self.list = wx.ListBox(self.dialog)
        box = wx.BoxSizer(wx.VERTICAL); box.Add(self.list, 1, wx.EXPAND | wx.ALL, 12)
        self.dialog.SetSizer(box)
        self.dialog.Bind(wx.EVT_CLOSE, self._closed)
        self.list.Bind(wx.EVT_LISTBOX_DCLICK, lambda event: self.action('enter'))
        gui.mainFrame.sysTrayIcon.evaluateUpdatePendingUpdateMenuItemCommand()
        self.levels = [(gui.mainFrame.sysTrayIcon.menu, 'Trình đơn NVDA', 0)]
        self._populate()
        self.dialog.Show(); self.dialog.Raise(); self.list.SetFocus()
        ui.message('Trình đơn NVDA. ' + label(self.list))

    def open_windows(self):
        import gui
        self.close()
        self.returnWindow = USER32.GetForegroundWindow()
        self.windowMode = True
        self.items = runtime_windows()
        self.dialog = wx.Dialog(gui.mainFrame, title='Cửa sổ đang mở', size=(520, 420))
        self.list = wx.ListBox(self.dialog, choices=[row[1] for row in self.items])
        if self.items:
            self.list.SetSelection(0)
        box = wx.BoxSizer(wx.VERTICAL); box.Add(self.list, 1, wx.EXPAND | wx.ALL, 12)
        self.dialog.SetSizer(box); self.dialog.Bind(wx.EVT_CLOSE, self._closed)
        self.list.Bind(wx.EVT_LISTBOX_DCLICK, lambda event: self.action('enter'))
        self.dialog.Show(); self.dialog.Raise(); self.list.SetFocus()
        ui.message('Cửa sổ đang mở. ' + (label(self.list) if self.items else 'Không có cửa sổ.'))

    def _closed(self, event):
        dialog = self.dialog; self.dialog = None; self.levels = []
        if dialog:
            dialog.Destroy()
        previous = self.returnWindow; self.returnWindow = None
        if previous and USER32.IsWindow(previous):
            activate_window(previous)

    def close(self):
        if self.dialog:
            self._closed(None)

    def _populate(self):
        menu, title, selected = self.levels[-1]
        self.items = [item for item in menu.GetMenuItems() if not item.IsSeparator()]
        self.list.Set([item.GetItemLabelText() + ('. Trình đơn con' if item.GetSubMenu() else '')
                       + ('. Không khả dụng' if not item.IsEnabled() else '') for item in self.items])
        if self.items:
            self.list.SetSelection(min(selected, len(self.items)-1))
        self.dialog.SetTitle(title)

    def action(self, action, text=''):
        if not self.active:
            return False
        if action in ('up', 'down', 'tab', 'shift_tab', 'home', 'end', 'page_up', 'page_down'):
            count = len(self.items); old = self.list.GetSelection()
            if count:
                nextIndex = (0 if action == 'home' else count-1 if action == 'end' else
                             max(0, min(count-1, old + (-1 if action in ('up', 'shift_tab', 'page_up') else 1))))
                self.list.SetSelection(nextIndex)
                if self.levels:
                    self.levels[-1] = (*self.levels[-1][:2], nextIndex)
            announce(self.list); return True
        if action in ('escape', 'left', 'backspace'):
            if len(self.levels)>1:
                self.levels.pop(); self._populate(); announce(self.list)
            else:
                closing = 'Đã đóng danh sách cửa sổ.' if self.windowMode else 'Đã đóng trình đơn NVDA.'
                self.close(); ui.message(closing)
            return True
        if action in ('enter', 'right', 'space'):
            index = self.list.GetSelection()
            if index == wx.NOT_FOUND:
                return True
            if self.windowMode:
                hwnd, title, kind = self.items[index]
                self.close()
                activate_window(hwnd)
                self.pendingWindow = (hwnd,title)
                return True
            item = self.items[index]
            if not item.IsEnabled():
                ui.message('Mục này không khả dụng.'); return True
            submenu = item.GetSubMenu()
            if submenu:
                self.levels.append((submenu, item.GetItemLabelText(), 0)); self._populate(); announce(self.list)
            elif action != 'right':
                import gui
                identifier = item.GetId()
                self.close()
                event = wx.CommandEvent(wx.EVT_MENU.typeId, identifier)
                event.SetEventObject(gui.mainFrame.sysTrayIcon)
                wx.CallAfter(gui.mainFrame.sysTrayIcon.ProcessEvent, event)
            return True
        if action in ('focus', 'window', 'read_all'):
            announce(self.list); return True
        return False


def focused_control():
    pid = wintypes.DWORD()
    USER32.GetWindowThreadProcessId(USER32.GetForegroundWindow(), ctypes.byref(pid))
    if pid.value != os.getpid():
        return None
    control = wx.Window.FindFocus()
    if control:
        top = wx.GetTopLevelParent(control)
        if top and top.IsShown() and isinstance(top, wx.Dialog):
            return control
    return None


def control_action(action, text=''):
    control = focused_control()
    if not control:
        return False
    if action in ('focus', 'window'):
        announce(control); return True
    if action in ('tab', 'shift_tab'):
        control.Navigate(wx.NavigationKeyEvent.IsForward if action == 'tab' else wx.NavigationKeyEvent.IsBackward)
        wx.CallLater(60, lambda: announce(wx.Window.FindFocus()) if wx.Window.FindFocus() else None)
        return True
    if action == 'escape':
        top = wx.GetTopLevelParent(control)
        cancel = top.FindWindow(wx.ID_CANCEL)
        if isinstance(cancel, wx.Button) and cancel.IsEnabled():
            dispatch(cancel, wx.EVT_BUTTON)
        else:
            top.Close()
        ui.message('Đã đóng hộp thoại NVDA.'); return True
    if action in ('enter', 'space') and isinstance(control, (wx.Button, wx.CheckBox)):
        if isinstance(control, wx.CheckBox):
            state = control.Get3StateValue() if control.Is3State() else int(control.GetValue())
            control.SetValue(state != 1); dispatch(control, wx.EVT_CHECKBOX); announce(control)
        else:
            dispatch(control, wx.EVT_BUTTON)
        return True
    if action in ('up', 'down', 'home', 'end') and isinstance(control, wx.ListCtrl):
        count = control.GetItemCount(); old = control.GetFocusedItem()
        if count:
            selected = 0 if action=='home' else count-1 if action=='end' else max(0,min(count-1,old+(-1 if action=='up' else 1)))
            control.SetItemState(-1, 0, wx.LIST_STATE_SELECTED | wx.LIST_STATE_FOCUSED)
            control.Select(selected); control.Focus(selected); control.EnsureVisible(selected)
        wx.CallLater(60, announce, control); return True
    if action in ('up', 'down', 'home', 'end') and isinstance(control, (wx.ListBox, wx.Choice)):
        count = control.GetCount(); old = control.GetSelection()
        if count:
            selected = 0 if action=='home' else count-1 if action=='end' else max(0,min(count-1,old+(-1 if action=='up' else 1)))
            control.SetSelection(selected)
            dispatch(control, wx.EVT_LISTBOX if isinstance(control, wx.ListBox) else wx.EVT_CHOICE)
        announce(control); return True
    if action in ('up', 'down', 'left', 'right', 'home', 'end') and isinstance(control, wx.Slider):
        old=control.GetValue()
        value=control.GetMin() if action=='home' else control.GetMax() if action=='end' else old+(-1 if action in ('up','left') else 1)
        control.SetValue(max(control.GetMin(),min(control.GetMax(),value)))
        dispatch(control, wx.EVT_SLIDER); announce(control); return True
    if isinstance(control, wx.TextCtrl):
        if action == 'text':
            control.WriteText(text); return True
        if action == 'select_all':
            control.SelectAll(); return True
        if action in ('copy', 'cut', 'paste'):
            getattr(control, action.capitalize())(); return True
    return False


class WinlatorNativeControl(NVDAObject):
    """Use a real native class/style when Wine's API object has no role."""
    def _get_role(self):
        role = native_role(self.windowHandle)
        return getattr(controlTypes.Role, role, controlTypes.Role.UNKNOWN) if role else controlTypes.Role.UNKNOWN


class GlobalPlugin(globalPluginHandler.GlobalPlugin):
    def __init__(self):
        super().__init__()
        self._closed = False
        self._faultFile = None
        self._touchMenu = TouchMenu()
        self._config = globalVars.appArgs.configPath
        self._path = os.path.join(self._config, 'winlator-status.json')
        self._session = secrets.token_hex(16)
        self._seen = deque(maxlen=256)
        self._requestLock = threading.RLock()
        self._diagnosticLock = threading.RLock()
        self._writeLock = threading.RLock()
        self._keyReplyLock = threading.RLock()
        self._diagnosticWriteLock = threading.RLock()
        self._diagnosticStop = threading.Event()
        self._keyStop = threading.Event()
        self._pendingGuiKey = None
        self._latestKeyId = None
        self._preparedSwipes = deque(maxlen=4)
        self._lastDialog = None
        wpt = globals().get('WizardPageTracker')
        self._wizardTracker = wpt() if wpt is not None else None
        self._dialogDetails = ''
        self._registrationFailures = {}
        self._wfmPending = None
        self._launchSeen = deque(maxlen=128)
        self._launchWatch = {}
        self._busyWatch = None
        self._externalKeys = deque(maxlen=128)
        self._bridgeSpeech = 0
        self._lastNaturalSpeech = 0
        self._naturalSpeechFocus = None
        self._naturalSpeechOwner = None
        self._observedExternalKeys = deque(maxlen=128)
        self._objects = []
        self._objectRoot = None
        self._objectBrowser = globals().get('ObjectBrowser')
        uia_cls = globals().get('UIAConfigGuard')
        self._uiaGuard = uia_cls() if uia_cls is not None else None
        fsc_cls = globals().get('FocusSyncCoordinator')
        self._focusSync = fsc_cls() if fsc_cls is not None else None
        sc_cls = globals().get('SpeechCoordinator')
        self._speechCoord = sc_cls() if sc_cls is not None else None
        bmn_cls = globals().get('BrowseModeNavigator')
        self._browseNav = bmn_cls() if bmn_cls is not None else None
        smc_cls = globals().get('StartMenuController')
        dc_cls = globals().get('DesktopController')
        self._startMenu = smc_cls() if smc_cls is not None else None
        self._desktop = dc_cls() if dc_cls is not None else None
        sq_cls = globals().get('SafeQueryExecutor')
        self._safeQuery = sq_cls() if sq_cls is not None else None
        self._objectIndex = -1
        self._lastInventory = None
        self._unchangedFocus = None
        self._unchangedCount = 0
        self._feedbackSerial = 0
        self._rowWake = threading.Event()
        self._rowJob = self._rowThread = None
        self._lastSpeech = 0
        self._speechText = ''
        self._lastContent = ''
        self._lastRootSnapshot = None
        self._lastEditPrompt = None
        self._controlSpeech = 0
        self._diagnosticEvents = deque()
        self._diagnosticCharacters = 0
        self._diagnosticSequence = 0
        self._diagnosticDirty = False
        self._diagnosticFlush = 0
        self._diagnosticContext = None
        self._diagnosticEnabled = False
        self._diagnosticEpoch = ''
        self._diagnosticPolicyAck = (False, '')
        self._diagnosticProtected = None
        self._commandTimer = None
        self._feedbackTimer = None
        pre_speech.register(self._spoke)
        self._diagnosticThread = None
        self._refresh_diagnostic_policy()
        if self._diagnosticEnabled:
            self._wake_diagnostics()
        self._nativeHookReceiver = None
        self._nativeHookTimer = None
        self._nativeHookPending = None
        self._timer = wx.CallLater(2500, self._started)

    def _close_fault_log(self):
        if self._faultFile:
            try:
                faulthandler.disable()
                self._faultFile.close()
            except Exception:
                pass
            self._faultFile = None

    def _read_diagnostic_policy(self):
        enabled = False
        epoch = ''
        try:
            with open(os.path.join(self._config, 'winlator-diagnostic-control.txt'), 'r', encoding='ascii') as stream:
                policy = stream.read(80).strip().split()
            if len(policy) == 2 and policy[0] in ('on', 'off') and re.fullmatch('[a-f0-9]{32}', policy[1]):
                enabled, epoch = policy[0] == 'on', policy[1]
        except (OSError, UnicodeError):
            pass
        return enabled, epoch

    def _refresh_diagnostic_policy(self):
        enabled, epoch = self._read_diagnostic_policy()
        with self._diagnosticLock:
            if enabled == self._diagnosticEnabled and epoch == self._diagnosticEpoch:
                return
            self._diagnosticEnabled = False
            self._close_fault_log()
            self._diagnosticEvents.clear()
            self._diagnosticCharacters = self._diagnosticSequence = 0
            self._diagnosticDirty = False
            self._diagnosticContext = self._lastInventory = None
            self._diagnosticSummaryAt = 0
            self._diagnosticCpu = None
            self._diagnosticProvider = None
            self._diagnosticWindowSummary = None
            for watch in list(getattr(self, '_launchWatch', {}).values()):
                watch['signature'] = None
                watch.pop('diagnosticActivity', None)
            self._diagnosticEpoch = epoch
            try:
                os.remove(os.path.join(self._config, 'winlator-diagnostics.json'))
            except OSError:
                pass
            self._diagnosticEnabled = enabled and not self._closed
            if self._diagnosticEnabled:
                self._enable_fault_log()
            receiver = getattr(self, '_nativeHookReceiver', None)
            if receiver is not None:
                receiver.configure_diagnostics(epoch if self._diagnosticEnabled else '')
            self._diagnosticPolicyAck = (self._diagnosticEnabled, epoch)

    def _enable_fault_log(self):
        if self._closed or self._faultFile or not self._diagnosticEnabled:
            return
        fault_path = os.path.join(self._config, 'winlator-fault-' + self._diagnosticEpoch + '.log')
        try:
            if os.path.isfile(fault_path) and os.path.getsize(fault_path) > 65536:
                return
            self._faultFile = open(fault_path, 'a', encoding='utf-8', buffering=1)
            self._faultFile.write('[START] pid=%d\n' % os.getpid())
            faulthandler.enable(file=self._faultFile, all_threads=True)
        except Exception:
            self._close_fault_log()

    def _target_identity(self, obj=None, hwnd=0):
        proc_name = ''
        win_cls = ''
        if obj is not None:
            app_mod = getattr(obj, 'appModule', None)
            proc_name = str(getattr(app_mod, 'appName', '') or '')
            win_cls = str(getattr(obj, 'windowClassName', '') or '')
            if not hwnd:
                hwnd = int(getattr(obj, 'windowHandle', 0) or 0)
        if hwnd and not win_cls:
            try:
                buf = ctypes.create_unicode_buffer(256)
                USER32.GetClassNameW(hwnd, buf, len(buf))
                win_cls = buf.value or ''
            except Exception:
                pass
        if hwnd and not proc_name:
            try:
                pid = wintypes.DWORD()
                USER32.GetWindowThreadProcessId(hwnd, ctypes.byref(pid))
                if pid.value:
                    proc_name = f'pid:{pid.value}'
            except Exception:
                pass
        return (proc_name, win_cls)

    def chooseNVDAObjectOverlayClasses(self, obj, clsList):
        try:
            guard = getattr(self, '_uiaGuard', None)
            is_uia = 'UIA' in type(obj).__name__ or any('UIA' in getattr(c, '__name__', '') for c in clsList)
            if guard is not None and is_uia:
                id_fn = getattr(self, '_target_identity', None)
                proc_name, win_cls = id_fn(obj) if id_fn is not None else ('', '')
                if not guard.allow_uia(proc_name, win_cls):
                    clsList[:] = [c for c in clsList if 'UIA' not in getattr(c, '__name__', '')]
                    if WinlatorNativeControl not in clsList:
                        clsList.insert(0, WinlatorNativeControl)
                    if self._diagnosticEnabled:
                        self._trace('uia.isolated', f'process={proc_name}; class={win_cls}; backend=msaa_win32')
                    return
            unknown = obj.role == controlTypes.Role.UNKNOWN or any(cls.__dict__.get('role') == controlTypes.Role.UNKNOWN for cls in clsList)
            if unknown and getattr(obj, 'IAccessibleChildID', 0) == 0:
                hwnd = getattr(obj, 'windowHandle', 0)
                sq = getattr(self, '_safeQuery', None)
                if sq is not None:
                    qres = sq.execute(native_role, hwnd)
                    if getattr(self, '_diagnosticEnabled', False):
                        self._trace('safequery.result', 'operation=native_role; status=%s; elapsedMs=%.2f' % (qres.status, getattr(qres, 'elapsed', 0)*1000))
                    if qres.timed_out:
                        if guard is not None and is_uia:
                            id_fn = getattr(self, '_target_identity', None)
                            proc_name, win_cls = id_fn(obj, hwnd) if id_fn is not None else ('', '')
                            guard.record_failure(proc_name, win_cls, reason=qres.status)
                        role = None
                    else:
                        role = qres.value if qres.ok else None
                else:
                    role = native_role(hwnd)
                if role:
                    clsList.insert(0, WinlatorNativeControl)
                    if self._diagnosticEnabled:
                        self._trace('role.repair', 'api=' + type(obj).__name__ + '; hwnd=' + str(int(hwnd or 0)) + '; role=' + role + '; replacing=' + ','.join(cls.__name__ for cls in clsList[1:]))
        except Exception as error:
            if self._diagnosticEnabled:
                self._trace('role.error', type(error).__name__)

    def _trace(self, kind, details):
        if not getattr(self, '_diagnosticEnabled', False):
            return
        value = str(details)
        with self._diagnosticLock:
            if not getattr(self, '_diagnosticEnabled', False):
                return
            for start in range(0, max(1, len(value)), 4000):
                part = value[start:start+4000]
                self._diagnosticSequence += 1
                event = dict(seq=self._diagnosticSequence, kind=kind, details=part,
                             part=start//4000+1, parts=max(1, (len(value)+3999)//4000), time=round(time.time(), 3), monoUs=int(time.monotonic()*1000000))
                self._diagnosticEvents.append(event)
                self._diagnosticCharacters += len(part) + 180
                while self._diagnosticCharacters > 32000:
                    old = self._diagnosticEvents.popleft()
                    self._diagnosticCharacters -= len(old['details']) + 180
            self._diagnosticDirty = True

    def _protected_focus(self):
        try:
            thread = USER32.GetWindowThreadProcessId(USER32.GetForegroundWindow(), None)
            info = GUIThreadInfo(); info.cbSize = ctypes.sizeof(info)
            if thread and USER32.GetGUIThreadInfo(thread, ctypes.byref(info)) and info.focus:
                kind = ctypes.create_unicode_buffer(256)
                USER32.GetClassNameW(info.focus, kind, len(kind))
                if 'edit' in kind.value.lower():
                    return bool(USER32.GetWindowLongW(info.focus, -16) & 0x20)
            return self._diagnosticProtected is not False
        except Exception:
            return True

    def _trace_context(self, reason, obj=None, windows=False):
        if not getattr(self, '_diagnosticEnabled', False):
            return
        try:
            hwnd = USER32.GetForegroundWindow()
            pid = wintypes.DWORD()
            thread = USER32.GetWindowThreadProcessId(hwnd, ctypes.byref(pid))
            info = GUIThreadInfo(); info.cbSize = ctypes.sizeof(info)
            USER32.GetGUIThreadInfo(thread, ctypes.byref(info))
            def describe(handle, content=True):
                kind = ctypes.create_unicode_buffer(256); name = ctypes.create_unicode_buffer(256)
                USER32.GetClassNameW(handle, kind, len(kind))
                if content and 'edit' not in kind.value.lower():
                    USER32.GetWindowTextW(handle, name, len(name))
                return dict(hwnd=int(handle or 0), kind=kind.value, name=name.value,
                            enabled=bool(USER32.IsWindowEnabled(handle)))
            context = dict(window=describe(hwnd), pid=pid.value, thread=thread,
                           focus=describe(info.focus, not self._protected_focus()),
                           active=int(info.active or 0), menu=int(info.menuOwner or 0))
            if obj is not None:
                classes = type(obj).__mro__
                modules = {cls.__module__ for cls in classes}
                backend = ('UIA' if any(m.startswith('NVDAObjects.UIA') for m in modules)
                    else 'IAccessible/MSAA' if any(m.startswith('NVDAObjects.IAccessible') for m in modules)
                    else 'Win32/other')
                ia2_class = any('IAccessible2' in cls.__name__ or 'IA2' in cls.__name__ for cls in classes)
                context['nvda'] = dict(api=type(obj).__name__, backend=backend, ia2ClassEvidence=ia2_class,
                    protected=self._diagnosticProtected)
                provider = (backend, type(obj).__name__, ia2_class)
                if provider != getattr(self, '_diagnosticProvider', None):
                    self._diagnosticProvider = provider
                    self._trace('provider.observed', json.dumps(context['nvda'], ensure_ascii=False))
            if windows:
                if context['window']['kind'] == '#32770':
                    context['dialog'] = native_window_snapshot()
                if context['window']['kind'] != 'WFM-MainWnd' and self._lastInventory != (int(hwnd or 0), pid.value):
                    self._lastInventory = (int(hwnd or 0), pid.value)
                    context['inventory'] = native_inventory(hwnd)
                    context['codePages'] = dict(ansi=int(ctypes.windll.kernel32.GetACP()), oem=int(ctypes.windll.kernel32.GetOEMCP()), userLCID=int(ctypes.windll.kernel32.GetUserDefaultLCID()), systemLCID=int(ctypes.windll.kernel32.GetSystemDefaultLCID()))
                context['windows'] = [dict(hwnd=int(handle), title=title, kind=kind)
                                      for handle, title, kind in runtime_windows()[:16]]
            encoded = json.dumps(context, ensure_ascii=False, sort_keys=True)
            if windows:
                if encoded == getattr(self, '_diagnosticWindowSummary', None):
                    self._trace('context', reason + '; unchanged; hwnd=%s; focus=%s; pid=%s' %
                        (context['window']['hwnd'], context['focus']['hwnd'], context['pid']))
                else:
                    self._trace('context', reason + '; ' + encoded)
                    self._diagnosticWindowSummary = encoded
                self._diagnosticContext = encoded
            elif encoded != self._diagnosticContext:
                self._trace('context', reason + '; ' + encoded)
                self._diagnosticContext = encoded
        except Exception as error:
            self._trace('context.error', reason + '; ' + type(error).__name__)

    def event_gainFocus(self, obj, nextHandler):
        nextHandler()
        try:
            self._diagnosticProtected = controlTypes.State.PROTECTED in obj.states
        except Exception:
            self._diagnosticProtected = None
        fs = getattr(self, '_focusSync', None)
        sc = getattr(self, '_speechCoord', None)
        if fs is not None or sc is not None:
            try:
                fg = USER32.GetForegroundWindow()
                fg_pid = wintypes.DWORD()
                if fg:
                    USER32.GetWindowThreadProcessId(fg, ctypes.byref(fg_pid))
                foc_hwnd = int(getattr(obj, 'windowHandle', 0) or 0)
                if fs is not None:
                    fs.record_gain_focus(int(fg or 0), foc_hwnd, int(fg_pid.value or 0))
                if sc is not None:
                    sc.set_active_context(foc_hwnd, int(fg_pid.value or 0))
            except Exception:
                pass
        self._trace_context('NVDA gainFocus', obj)

    def _flush_diagnostics(self, force=False):
        if not getattr(self, '_diagnosticEnabled', False):
            return
        with self._diagnosticLock:
            now = time.monotonic()
            if self._closed or not self._diagnosticEnabled or not self._diagnosticDirty or (not force and now-self._diagnosticFlush < .2):
                return
            frame = dict(version=1, session=self._session, epoch=getattr(self, '_diagnosticEpoch', ''), events=list(self._diagnosticEvents))
            self._diagnosticDirty = False
            self._diagnosticFlush = now
        if self._write('winlator-diagnostics.json', frame) is False:
            with self._diagnosticLock:
                self._diagnosticDirty = True

    def _diagnostic_summary(self):
        """Passive snapshots only: no foreground provider/COM queries.
        Reset baselines on every epoch and never sample resources while OFF."""
        if not getattr(self, '_diagnosticEnabled', False) or self._closed:
            return
        now = time.monotonic()
        if now - getattr(self, '_diagnosticSummaryAt', 0) < 15 and getattr(self, '_diagnosticSummaryAt', 0):
            return
        epoch = self._diagnosticEpoch
        first = not getattr(self, '_diagnosticSummaryAt', 0)
        self._diagnosticSummaryAt = now
        cpu = time.process_time()
        previous = getattr(self, '_diagnosticCpu', None)
        self._diagnosticCpu = (now, cpu)
        summary = dict(pid=os.getpid(), cpuOneCorePercent=None, workingSetKiB=None)
        if previous and now > previous[0]:
            summary['cpuOneCorePercent'] = round(max(0, cpu-previous[1])*100/(now-previous[0]), 1)
        try:
            class ProcessMemoryCounters(ctypes.Structure):
                _fields_ = [('cb', wintypes.DWORD), ('PageFaultCount', wintypes.DWORD)] + [
                    (name, ctypes.c_size_t) for name in ('PeakWorkingSetSize', 'WorkingSetSize',
                    'QuotaPeakPagedPoolUsage', 'QuotaPagedPoolUsage', 'QuotaPeakNonPagedPoolUsage',
                    'QuotaNonPagedPoolUsage', 'PagefileUsage', 'PeakPagefileUsage')]
            counters = ProcessMemoryCounters()
            counters.cb = ctypes.sizeof(counters)
            query = ctypes.windll.psapi.GetProcessMemoryInfo
            query.argtypes = [wintypes.HANDLE, ctypes.POINTER(ProcessMemoryCounters), wintypes.DWORD]
            query.restype = wintypes.BOOL
            if query(ctypes.c_void_p(-1), ctypes.byref(counters), counters.cb):
                summary['workingSetKiB'] = counters.WorkingSetSize // 1024
        except Exception:
            pass
        sq = getattr(self, '_safeQuery', None)
        guard = getattr(self, '_uiaGuard', None)
        receiver = getattr(self, '_nativeHookReceiver', None)
        rows = [('resource.nvda', summary),
                ('safequery.summary', dict(sq.stats(), scope='executor_lifetime') if sq is not None else {'available': False}),
                ('uia.guard', {'available': guard is not None, 'isolatedTargets': len(guard.get_isolated_targets()) if guard is not None else None}),
                ('native.hook.summary', receiver.diagnostic_snapshot() if receiver is not None else {'receiver': 'not_started'})]
        if first:
            rows.insert(0, ('diagnostic.capabilities', dict(modules=globals().get('_MODULE_AVAILABILITY', {}), pythonBits=ctypes.sizeof(ctypes.c_void_p)*8,
                providerEvidence='class hierarchy only; not proof of full API coverage')))
        with self._diagnosticLock:
            if self._diagnosticEnabled and epoch == self._diagnosticEpoch:
                for category, value in rows:
                    self._trace(category, json.dumps(value, ensure_ascii=False, sort_keys=True))

    def _wake_diagnostics(self):
        # A single owner reads policy and writes the journal. OFF has no timer or worker.
        with self._diagnosticLock:
            if self._closed or self._diagnosticThread is not None:
                return
            self._diagnosticThread = threading.Thread(target=self._diagnostic_loop, name='WinlatorDiagnostics', daemon=True)
            self._diagnosticThread.start()

    def _diagnostic_loop(self):
        try:
            while not self._diagnosticStop.is_set():
                with self._diagnosticLock:
                    self._refresh_diagnostic_policy()
                    if not self._diagnosticEnabled or self._closed:
                        self._diagnosticThread = None
                        return
                try:
                    self._diagnostic_summary()
                    self._flush_diagnostics()
                except Exception as error:
                    self._trace('diagnostic.summary.error', type(error).__name__)
                self._diagnosticStop.wait(.2)
        finally:
            with self._diagnosticLock:
                if self._diagnosticThread is threading.current_thread():
                    self._diagnosticThread = None

    def _spoke(self, speechSequence, **kwargs):
        protected = self._protected_focus()
        if not protected and isinstance(speechSequence, list):
            # Wine's ListBox MSAA can emit a standalone UNKNOWN item even though
            # the real selected label is available through native list messages.
            # Restrict the substitution to our own list, never another app.
            placeholders = {'không xác định', 'unknown'}
            if not self._controlSpeech and not self._bridgeSpeech and any(
                    isinstance(part, str) and part.strip().rstrip('.').casefold() in placeholders
                    for part in speechSequence):
                try:
                    root = USER32.GetForegroundWindow()
                    if window_class(root) == 'WL-LauncherWnd' and native_focus_identity()[2] == USER32.GetDlgItem(root, 101):
                        if time.monotonic() < getattr(self, '_launcherDirectUntil', 0):
                            speechSequence[:] = [part for part in speechSequence if not (
                                isinstance(part, str) and part.strip().rstrip('.').casefold() in placeholders)]
                        else:
                            selected = native_focus_text()
                            if selected and not selected.startswith(('Danh sách.', 'Mục được chọn')):
                                for index, part in enumerate(speechSequence):
                                    if isinstance(part, str) and part.strip().rstrip('.').casefold() in placeholders:
                                        speechSequence[index] = selected
                except Exception:
                    pass
            for index, part in enumerate(speechSequence):
                if isinstance(part, str):
                    recovered = recover_legacy_text(part)
                    if recovered != part:
                        if getattr(self, '_diagnosticEnabled', False):
                            self._trace('encoding.repair', json.dumps(dict(raw=part, spoken=recovered, source='reversible-display-repair'), ensure_ascii=False))
                        speechSequence[index] = recovered
        if any(isinstance(part, str) and part.strip() for part in speechSequence):
            if getattr(self, '_diagnosticEnabled', False):
                self._trace('speech', '[protected or unknown focus: speech hidden]' if protected else
                            ' '.join(part for part in speechSequence if isinstance(part, str)))
            self._lastSpeech = time.monotonic()
            if not self._controlSpeech and not self._bridgeSpeech:
                self._lastNaturalSpeech = self._lastSpeech
                self._naturalSpeechFocus = native_focus_identity()
                sc = getattr(self, '_speechCoord', None)
                if sc is not None and not protected:
                    try:
                        spoken_str = ' '.join(part for part in speechSequence if isinstance(part, str)).strip()
                        if spoken_str:
                            _root, _pid, _focus = self._naturalSpeechFocus
                            sc.record_natural_speech(spoken_str, int(_focus or 0), int(_pid or 0))
                    except Exception:
                        pass
                with self._requestLock:
                    latest = self._externalKeys[-1] if self._externalKeys else None
                    self._naturalSpeechOwner = (latest['id'] if latest
                        and latest['id'] not in self._observedExternalKeys
                        and 0 <= self._lastSpeech-latest['started'] <= 2.0
                        and (not latest.get('keyChannel') or self._latestKeyId == latest['id'])
                        else None)
            self._speechText = ' '.join(part for part in speechSequence if isinstance(part, str))[:2048]
            if not self._controlSpeech:
                self._lastContent = self._speechText

    def _started(self):
        if self._closed:
            return
        self._android_voice(False)
        synth = synthDriverHandler.getSynth()
        marker = os.path.join(globalVars.appArgs.configPath, 'winlator-voice-configured')
        if synth and synth.name == 'espeak' and not os.path.exists(marker):
            voices = [(identifier, info) for identifier, info in synth.availableVoices.items()
                      if (getattr(info, 'language', '') or '').replace('_', '-').lower().split('-')[0] == 'vi']
            if voices:
                voices.sort(key=lambda item: (getattr(item[1], 'language', '').lower() != 'vi', item[0]))
                synth.voice = voices[0][0]
                synth.saveSettings()
                with open(marker, 'w', encoding='utf-8') as stream:
                    stream.write(voices[0][0])
        ui.message('NVDA đã khởi động.')
        self._heartbeat()
        self._commands()
        self._keyThread = threading.Thread(target=self._key_loop, name='WinlatorKeys', daemon=True)
        self._keyThread.start()
        if NativeHookReceiver is not None:
            try:
                self._nativeHookReceiver = NativeHookReceiver(os.path.join(os.path.dirname(self._config), 'shim'))
                with self._diagnosticLock:
                    self._nativeHookReceiver.configure_diagnostics(self._diagnosticEpoch if self._diagnosticEnabled else '')
                    self._diagnosticSummaryAt = 0
                self._nativeHookTimer = wx.CallLater(50, self._poll_native_hooks)
            except Exception as error:
                if self._diagnosticEnabled:
                    self._trace('native.hook.error', type(error).__name__)

    def _poll_native_hooks(self):
        if self._closed or self._nativeHookReceiver is None:
            return
        try:
            root, pid, focus = native_focus_identity()
            now = time.monotonic()
            for event in self._nativeHookReceiver.drain():
                at, typ, ep, hwnd, seq, gen, flags, text = event
                if ep != pid or now-at > .5 or not USER32.IsWindow(hwnd):
                    continue
                actual_pid = wintypes.DWORD()
                USER32.GetWindowThreadProcessId(hwnd, ctypes.byref(actual_pid))
                if actual_pid.value != pid or USER32.GetAncestor(hwnd, 2) != root:
                    continue
                if self._diagnosticEnabled:
                    self._trace('native.hook.received', f'kind={typ}; pid={ep}; hwnd={hwnd}; seq={seq}; protected={bool(flags & 2)}')
                if typ == 2 or flags & 2:
                    self._nativeHookPending = None
                    continue
                if typ != 1 and hwnd != focus:
                    continue
                if text:
                    self._nativeHookPending = event
            event = self._nativeHookPending
            if event is not None:
                at, typ, ep, hwnd, seq, gen, flags, text = event
                if now-at >= .15:
                    self._nativeHookPending = None
                    if ep == pid and now-at < .5 and USER32.IsWindow(hwnd) and USER32.GetAncestor(hwnd,2)==root and (typ == 1 or hwnd == focus) and not self._protected_focus():
                        if self._lastNaturalSpeech < at-.12 and self._lastSpeech < at-.12:
                            self._bridgeSpeech += 1
                            try:
                                ui.message(text)
                                if self._diagnosticEnabled:
                                    self._trace('native.hook.fallback', f'kind={typ}; seq={seq}')
                            finally:
                                self._bridgeSpeech -= 1
        except Exception as error:
            if self._diagnosticEnabled:
                self._trace('native.hook.error', type(error).__name__)
        finally:
            if not self._closed:
                self._nativeHookTimer = wx.CallLater(50, self._poll_native_hooks)

    def _android_voice(self, required):
        path = os.path.join(self._config, 'winlator-android-voice.json')
        try:
            with open(path, encoding='utf-8') as stream:
                endpoint = json.loads(stream.read(4096))
            if not endpoint.get('enabled'):
                raise RuntimeError('Android Vietnamese voice is unavailable')
            synth = synthDriverHandler.getSynth()
            if not synth or synth.name != 'winlatorAndroid':
                speech.cancelSpeech()
                if not synthDriverHandler.setSynth('winlatorAndroid'):
                    raise RuntimeError('Android speech connection failed')
                config.conf.save()
            return True
        except Exception:
            if required:
                raise
            return False

    def _sync_focus(self, force=False):
        try:
            fs = getattr(self, '_focusSync', None)
            root, pid, focus_hwnd = native_focus_identity()
            if fs is not None and not force:
                fs.observe_win32_state(root, focus_hwnd, pid)
                if not fs.needs_sync(root, focus_hwnd, current_foreground_hwnd=root):
                    return False
            current = api.getDesktopObject().objectWithFocus()
            if current and current != api.getFocusObject():
                eventHandler.executeEvent('gainFocus', current)
                if fs is not None:
                    fs.record_proactive_sync(root, focus_hwnd, pid)
                return True
        except Exception:
            pass
        return False

    def _restore_launcher_if_orphaned(self, announce=True):
        """Restore only when no real application is foreground or awaiting activation.
        Launch a missing home at most twice per orphan episode; verify actual focus.
        This runs on the NVDA GUI thread, never on the key mailbox thread.
        """
        if self._closed:
            return False
        foreground = USER32.GetForegroundWindow()
        if not foreground_is_orphaned(foreground):
            self._launcherRecoveryAttempts = 0
            self._launcherLaunchPending = False
            return False
        find_window = getattr(USER32, 'FindWindowW', None)
        if find_window is None:
            return False
        launcher = find_window('WL-LauncherWnd', None)
        # Do not cover another application or a modal confirmation dialog.
        if any(row[0] != launcher for row in runtime_windows()):
            return False
        if not foreground_is_orphaned(USER32.GetForegroundWindow()):
            return False
        if not launcher or not USER32.IsWindow(launcher):
            now = time.monotonic()
            attempts = getattr(self, '_launcherRecoveryAttempts', 0)
            if attempts >= 2 or (attempts and now - getattr(self, '_launcherRecoveryAt', 0) < 8):
                return False
            self._launcherRecoveryAttempts = attempts + 1
            self._launcherRecoveryAt = now
            launched = _launch_winlator_exe(r'C:\winlator-nvda\launcher\winlator-launcher.exe')
            self._launcherLaunchPending = bool(launched)
            if self._diagnosticEnabled:
                self._trace('launcher.recovery', 'state=' + ('launch-requested' if launched else 'launch-failed'))
            if announce and launched:
                self._announce_feedback('Đang mở Màn hình chính.')
            return False
        try:
            if not USER32.IsWindowVisible(launcher) or not USER32.IsWindowEnabled(launcher):
                return False
            if not activate_window(launcher) or USER32.GetForegroundWindow() != launcher:
                self._trace('launcher.recovery', 'state=activation-not-observed')
                return False
            listbox = USER32.GetDlgItem(launcher, 101)
            if not listbox:
                return False
            if native_focus_identity()[2] != listbox:
                # Let the launcher set focus on its own GUI thread as well.
                USER32.PostMessageW(launcher, 0x8005, 0, 0)
                focus_native_control(listbox, launcher)
            if USER32.GetForegroundWindow() != launcher or native_focus_identity()[2] != listbox:
                self._trace('launcher.recovery', 'state=list-focus-pending')
                return False
        except Exception as error:
            self._trace_error('launcher.recovery.error', error)
            return False
        self._launcherRecoveryAttempts = 0
        self._launcherLaunchPending = False
        if self._diagnosticEnabled:
            self._trace('launcher.recovery', 'state=restored; hwnd=' + str(int(launcher)))
        if announce:
            item = native_focus_text()
            self._announce_feedback('Màn hình chính. ' + item if item else 'Màn hình chính.')
        return True

    def _focus(self, edit_action=None):
        if foreground_is_orphaned(USER32.GetForegroundWindow()):
            restore = getattr(self, '_restore_launcher_if_orphaned', None)
            if restore and restore(announce=True):
                return
            if foreground_is_orphaned(USER32.GetForegroundWindow()):
                ui.message('Chưa có cửa sổ ứng dụng nhận tiêu điểm. Dùng Màn hình chính hoặc danh sách cửa sổ để tiếp tục.')
                return
        try:
            text = native_focus_text(edit_action)
        except Exception:
            text = None
        if text:
            ui.message(text)
            return
        self._sync_focus()
        focus = api.getFocusObject()
        if focus:
            speech.speakObject(focus, reason=controlTypes.OutputReason.QUERY)
        else:
            ui.message('Wine chưa cung cấp mục có tiêu điểm. Hãy thử Tab hoặc kiểm tra danh sách cửa sổ.')

    def _announce_feedback(self, text):
        self._bridgeSpeech += 1
        try:
            speech.cancelSpeech(); ui.message(text)
        finally:
            self._bridgeSpeech -= 1

    def _trace_error(self, kind, error, **context):
        if not getattr(self, '_diagnosticEnabled', False):
            return
        context.update(type=type(error).__name__, errno=getattr(error, 'errno', None),
                       winerror=getattr(error, 'winerror', None),
                       frames=[dict(file=os.path.basename(row.filename), line=row.lineno, function=row.name)
                               for row in traceback.extract_tb(error.__traceback__)[-8:]])
        if hasattr(error, 'controlQuery'):
            context['controlQuery'] = error.controlQuery
        if getattr(self, '_diagnosticEnabled', False):
            self._trace(kind, json.dumps(context, ensure_ascii=False))

    def _prepare_swipe(self, request):
        # Read only. A DOWN may turn into a tap, a corner, or a cancellation.
        # Do not supersede the last real key or arm a speech timer here.
        started = time.monotonic()
        sample = None
        if (not self._pendingGuiKey and not self._wfmPending and self._foreign_foreground()
                and not self._protected_focus()):
            focus = native_focus_identity()
            sample = game_list_sample(focus, budget_ms=80)
        ready = time.monotonic()
        valid = (sample is not None and ready-started < .13 and native_focus_identity() == focus
                 and not self._protected_focus())
        if valid:
            with self._requestLock:
                self._preparedSwipes.append(dict(id=request['id'], started=ready,
                                                  focus=focus, gameSample=sample, keyChannel=True))
        if request.get('_slot'):
            return valid
        self._reply(request, valid, 'prepared' if valid else 'unavailable')

    def _commit_swipe(self, trigger, category, held_ms):
        # The Android side confirms X delivery. This message can only observe,
        # never execute or replay a shortcut. Discard older pending samples.
        with self._requestLock:
            key = next((k for k in self._preparedSwipes if k['id'] == trigger), None)
            if key is None or time.monotonic()-key['started'] > 1 or held_ms > 350:
                return False
        if self._protected_focus() or native_focus_identity() != key['focus']:
            return False
        with self._requestLock:
            if not any(k is key for k in self._preparedSwipes):
                return False
            while self._preparedSwipes.popleft() is not key:
                pass
            # Exclude speech from the part of the stroke before recognition.
            key['started'] = min(time.monotonic(), key['started'] + held_ms/1000.0)
            key['shortcut'] = ''
            key['_arrow'] = category == 'arrow'
            self._latestKeyId = trigger
            self._externalKeys.append(key)
            return True

    def _remember_external_key(self, request):
        if self._diagnosticEnabled:
            request['_baselineAt'] = time.monotonic()
        focus = native_focus_identity()
        sample = None
        try:
            if not self._protected_focus():
                sample = game_list_sample(focus, budget_ms=100)
        except Exception as error:
            self._trace_error('feedback.baseline.error', error, trigger=request['id'])
        if self._diagnosticEnabled and '_baselineAt' in request:
            request['_baselineUs'] = round((time.monotonic()-request.pop('_baselineAt'))*1000000)
        with self._requestLock:
            self._externalKeys.append(dict(id=request['id'], started=time.monotonic(),
                                          shortcut=request.get('text', ''), focus=focus, gameSample=sample,
                                          keyChannel=bool(request.get('_keyChannel'))))
        if sample is not None:
            if self._diagnosticEnabled:
                self._trace('feedback.baseline', 'trigger=' + request['id'] + '; count=' + str(sample['count'])
                            + '; selected=' + str(sample['item'][0] if sample['item'] else -1)
                            + '; labels=' + str(len(sample['labels'])))

        return sample is not None

    def _control_message(self, text):
        self._controlSpeech += 1
        try:
            speech.cancelSpeech(); ui.message(text)
        finally:
            self._controlSpeech -= 1

    def _reply(self, request, ok, effect='handled', text=None):
        game = effect == 'external' and self._remember_external_key(request)
        reply = dict(version=1, session=self._session, id=request.get('id',''), ok=bool(ok), effect=effect)
        if game:
            reply['observeGame'] = True
            reply['swipeProtocol'] = 1
        if self._diagnosticEnabled:
            accepted = request.get('_acceptedAt')
            elapsed = round((time.monotonic()-accepted)*1000) if accepted is not None else None
        if text is not None:
            reply['text'] = text[:2048]
        if (request.get('_keyChannel') and request.get('action') != 'game_prepare'
                and self._latestKeyId not in (None, request.get('id'))):
            if self._diagnosticEnabled:
                self._trace('reply.stale', 'id=' + request.get('id','') + '; not overwriting the newer key acknowledgement')
        else:
            self._write('winlator-key-reply.json' if request.get('_keyChannel') else 'winlator-reply.json', reply)
        if self._diagnosticEnabled:
            cost = ''
            if accepted is not None and request.get('_costEpoch') == self._diagnosticEpoch:
                wall = round((time.monotonic()-accepted)*1000000)
                cost = '; toPublishUs=' + str(wall)
                if '_baselineUs' in request:
                    cost += '; baselineUs=' + str(request['_baselineUs'])
                cpu = request.get('_cpuStart')
                if cpu and cpu[0] == threading.get_ident():
                    try:
                        used = round((time.thread_time()-cpu[1])*1000000)
                        if 0 <= used <= wall:
                            cost += '; cpuUs=' + str(used) + '; nonCpuUs=' + str(wall-used)
                    except (OSError, RuntimeError):
                        pass
            self._trace('reply', 'id=' + request.get('id','') + '; ok=' + str(bool(ok)) + '; effect=' + effect + '; processingMs=' + str(elapsed) + cost)
            phase = 'route acknowledgement; X outcome logged separately' if effect == 'external' else 'after ' + request.get('action','')
            if request.get('_keyChannel') or request.get('action') == 'external_feedback':
                if self._diagnosticEnabled:
                    self._trace('context', phase + '; id=' + request.get('id', ''))
            else:
                self._trace_context(phase, windows=False)
        if text is not None:
            wx.CallLater(3000, self._erase_reply, reply['id'])

    def _erase_reply(self, identifier):
        path=os.path.join(self._config,'winlator-reply.json')
        try:
            with open(path,encoding='utf-8') as stream:
                reply=json.load(stream)
            if reply.get('id')==identifier:
                os.remove(path)
        except (OSError,ValueError):
            pass

    def _write(self, name, value):
        path = os.path.join(self._config, name)
        if name == 'winlator-key-reply.json':
            lock = self._keyReplyLock
        else:
            lock = self._diagnosticWriteLock if name == 'winlator-diagnostics.json' else self._writeLock
        with lock:
            try:
                # Use the compact encoder and one write even for a full journal.
                payload = json.dumps(value, ensure_ascii=False, separators=(',', ':')).encode('utf-8')
                with open(path + '.tmp', 'wb') as stream:
                    stream.write(payload)
                if name == 'winlator-diagnostics.json':
                    # A revoke can race JSON encoding or shutdown. Never publish an expired frame.
                    if self._closed or self._read_diagnostic_policy() != (True, value['epoch']):
                        os.remove(path + '.tmp')
                        return False
                os.replace(path + '.tmp', path)
                return True
            except OSError:
                return False

    def _game_observation_current(self, key, serial):
        if self._closed or serial != self._feedbackSerial:
            return False
        with self._requestLock:
            if not self._externalKeys or self._externalKeys[-1]['id'] != key['id']:
                return False
            if key.get('keyChannel') and self._latestKeyId != key['id']:
                return False
        if native_focus_identity() != key['focus']:
            return False
        # Reading the native focus can release the GIL while a new key arrives.
        with self._requestLock:
            return bool(self._externalKeys and self._externalKeys[-1]['id'] == key['id']
                        and (not key.get('keyChannel') or self._latestKeyId == key['id']))

    def _queue_row_probe(self, token, delay):
        # One slot across all gestures, no queue of obsolete menu reads.
        # Never wait for a Wine call on the NVDA or key mailbox thread.
        if self._closed or delay < 20 or not hasattr(self, '_rowWake'):
            return
        with self._requestLock:
            if self._rowThread is None:
                worker = threading.Thread(target=self._row_loop, name='WinlatorMenuRow', daemon=True)
                try:
                    worker.start()
                except RuntimeError:
                    return
                self._rowThread = worker
            now = time.monotonic()
            # Space this read away from the full sample just taken. A new
            # gesture interrupts the wait instead of waiting behind the old one.
            self._rowJob = (token, now+delay/1000.0, now+min(.016, delay/4000.0))
            self._rowWake.set()

    def _row_loop(self):
        while True:
            self._rowWake.wait()
            with self._requestLock:
                self._rowWake.clear()
                if self._closed:
                    return
                job, self._rowJob = self._rowJob, None
            if job is None:
                continue
            token, deadline, due = job
            if self._rowWake.wait(max(0, due-time.monotonic())):
                continue
            try:
                self._probe_game_row(token, deadline)
            except Exception as error:
                if self._diagnosticEnabled and not self._closed:
                    self._trace_error('feedback.row.error', error)

    def _probe_game_row(self, token, deadline):
        key, serial, attempt, _ = token
        if (self._gameObservation is not token or not self._game_observation_current(key, serial)
                or self._protected_focus() or self._game_natural(key)):
            return
        # Fit inside the gap before the existing observation. No polling loop.
        budget = min(45, int((deadline-time.monotonic())*1000)-3)
        if budget < 12:
            return
        epoch = self._diagnosticEpoch if self._diagnosticEnabled else None
        if epoch is not None:
            started = time.monotonic()
        sample = game_list_sample(key['focus'], budget_ms=budget, previous=key['gameSample'], row_only=True)
        if self._closed or self._gameObservation is not token:
            return
        text = game_content_change(key['gameSample'], sample)
        if epoch is not None and self._diagnosticEnabled and epoch == self._diagnosticEpoch:
            self._trace('feedback.row.probe', 'trigger=' + key['id'] + '; attempt=' + str(attempt)
                        + '; costMs=' + str(round((time.monotonic()-started)*1000)) + '; changed=' + str(bool(text)))
        if text and sample['item'] is not None and sample['item'][1] == text:
            wx.CallAfter(self._accept_game_row, token, text)

    def _accept_game_row(self, token, text):
        key, serial, attempt, _ = token
        # The timer, an accessibility event and this result compete for the
        # same token. Only the first valid callback can announce anything.
        if self._gameObservation is not token or not self._game_observation_current(key, serial):
            return
        if self._protected_focus() or self._game_natural(key) or self._gameObservation is not token:
            return
        self._gameObservation = None
        key.pop('_wakePending', None)
        key['_rowHit'] = True
        self._say_game_change(key, serial, attempt, text)

    def _schedule_game_observation(self, key, serial, attempt, saw_reset, delay):
        token = (key, serial, attempt, saw_reset)
        self._gameObservation = token
        wx.CallLater(delay, self._run_game_observation, token)
        if attempt < 4 and key.get('_probeRow') and not saw_reset:
            self._queue_row_probe(token, delay)

    def _run_game_observation(self, token):
        if getattr(self, '_gameObservation', None) is not token:
            return
        self._gameObservation = None
        if token[0].pop('_wakePending', None) is token and self._diagnosticEnabled:
            self._trace('feedback.event', 'trigger=' + token[0]['id'] + '; attempt=' + str(token[2]))
        self._game_list_feedback(*token)

    def _game_event(self, obj):
        token = getattr(self, '_gameObservation', None)
        if token is None:
            return
        key, serial, attempt, saw_reset = token
        # Filter unrelated notifications before crossing into Wine. The runner
        # validates the active key, serial, native focus and protected state.
        try:
            handle = int(getattr(obj, 'windowHandle', 0) or 0)
        except Exception:
            return
        if not handle or (handle not in (key['focus'][0], key['focus'][2])
                          and handle not in key['gameSample']['labels']):
            return
        now = time.monotonic()
        if now-key.get('_eventWakeAt', 0) < .03 or key.get('_eventWakes', 0) >= 8:
            return
        if key.get('_wakePending') is token:
            return
        key['_wakePending'] = token
        key['_eventWakeAt'] = now
        key['_eventWakes'] = key.get('_eventWakes', 0)+1
        wx.CallAfter(self._run_game_observation, token)

    def event_valueChange(self, obj, nextHandler):
        nextHandler()
        self._game_event(obj)

    def event_nameChange(self, obj, nextHandler):
        nextHandler()
        self._game_event(obj)

    def event_selection(self, obj, nextHandler):
        nextHandler()
        self._game_event(obj)

    def event_selectionAdd(self, obj, nextHandler):
        nextHandler()
        self._game_event(obj)

    def event_selectionRemove(self, obj, nextHandler):
        nextHandler()
        self._game_event(obj)

    def event_selectionWithin(self, obj, nextHandler):
        nextHandler()
        self._game_event(obj)

    def event_reorder(self, obj, nextHandler):
        nextHandler()
        self._game_event(obj)

    def _game_natural(self, key):
        if (self._lastNaturalSpeech <= key['started'] or self._naturalSpeechFocus != key['focus']
                or self._lastSpeech != self._lastNaturalSpeech):
            return False
        natural = self._speechText.strip(' .。').casefold()
        title = key['gameSample']['title'].strip(' .。').casefold()
        if title and natural.startswith(title):
            natural = natural[len(title):].strip(' .。')
        if not natural or natural in ('list', 'list box', 'danh sách', 'danh sách. chưa chọn mục nào'):
            return False
        if self._diagnosticEnabled:
            self._trace('feedback.suppressed', 'trigger=' + key['id'] + '; reason=game-natural-content')
        return True

    def _say_game_change(self, key, serial, attempt, text, delayed=False):
        if delayed:
            if not self._game_observation_current(key, serial) or self._protected_focus() or self._game_natural(key):
                return
        self._bridgeSpeech += 1
        try:
            ui.message(text)
        finally:
            self._bridgeSpeech -= 1
        if self._diagnosticEnabled:
            self._trace('feedback.observed', 'trigger=' + key['id'] + '; source=game-content-change; attempt=' + str(attempt)
                        + '; sinceBaselineMs=' + str(round((time.monotonic()-key['started'])*1000))
                        + '; eventWakes=' + str(key.get('_eventWakes', 0)) + '; labelGrace=' + str(delayed)
                        + '; rowHit=' + str(key.get('_rowHit', False)))

    def _game_list_feedback(self, key, serial, attempt=0, saw_reset=False):
        trigger = key['id']
        if not self._game_observation_current(key, serial):
            if self._diagnosticEnabled:
                self._trace('feedback.superseded', 'trigger=' + trigger + '; reason=game-context-changed')
            return
        if self._protected_focus() or self._game_natural(key):
            return
        # Keep the first 600 ms responsive, then back off. Total scheduled
        # delay stays 2.5 seconds. Accessibility events may wake a timer early.
        max_attempts = 27
        poll_ms = 50 if attempt < 12 else 100 if attempt < 19 else 150
        try:
            sample = game_list_sample(key['focus'], previous=key['gameSample'])
            if not self._game_observation_current(key, serial) or self._game_natural(key):
                return
            if sample is None:
                key.pop('_singleItemStableSince', None)
                if attempt < max_attempts:
                    self._schedule_game_observation(key, serial, attempt + 1, saw_reset, poll_ms)
                    if attempt == 0:
                        if self._diagnosticEnabled:
                            self._trace('feedback.retry', 'trigger=' + trigger + '; reason=game-sample-updating')
                else:
                    if self._diagnosticEnabled:
                        self._trace('feedback.unavailable', 'trigger=' + trigger + '; reason=game-sample-unavailable')
                return
            text = game_content_change(key['gameSample'], sample)
            if not text and saw_reset and not key.get('_singleItemRepeated') and sample['item'] is not None:
                text = game_content_change(dict(key['gameSample'], item=None), sample)
            if text:
                # A changed Static can also be announced by NVDA's nameChange
                # handler shortly afterwards. Give that event the first chance.
                # A changed selected row does not pay this delay.
                from_row = sample['item'] is not None and sample['item'][1] == text
                if not from_row:
                    wx.CallLater(60, self._say_game_change, key, serial, attempt, text, True)
                else:
                    self._say_game_change(key, serial, attempt, text)
            else:
                before = key['gameSample']
                if before['count'] == sample['count'] == 0 and not saw_reset:
                    max_attempts = 17
                    poll_ms = 50 if attempt < 2 else 100 if attempt < 8 else 200
                repeatable = ((key.get('_arrow') or key['shortcut'].lower() in ('up', 'down', 'left', 'right'))
                              and sample['count'] == 1 and sample['item'] is not None
                              and sample['item'][0] == 0 and sample == before
                              and not saw_reset)
                if repeatable and not key.get('_singleItemRepeated'):
                    now = time.monotonic()
                    stable_since = key.setdefault('_singleItemStableSince', now)
                    if now-stable_since >= .5:
                        current = game_content_change(dict(before, item=None), sample)
                        if current and self._game_observation_current(key, serial) and not self._protected_focus():
                            key['_singleItemRepeated'] = True
                            self._bridgeSpeech += 1
                            try:
                                ui.message(current)
                            finally:
                                self._bridgeSpeech -= 1
                            if self._diagnosticEnabled:
                                self._trace('feedback.observed', 'trigger=' + trigger
                                            + '; source=game-single-selected-item; unchanged=true; attempt=' + str(attempt))
                elif not repeatable:
                    key.pop('_singleItemStableSince', None)
                if attempt < max_attempts:
                    next_reset = saw_reset or (sample['count'] == 0 and before['count'] > 0)
                    self._schedule_game_observation(key, serial, attempt + 1, next_reset, poll_ms)
                    if attempt == 0:
                        if self._diagnosticEnabled:
                            self._trace('feedback.retry', 'trigger=' + trigger + '; reason=game-content-not-changed')
                elif key.get('_singleItemRepeated'):
                    if self._diagnosticEnabled:
                        self._trace('feedback.complete', 'trigger=' + trigger + '; reason=single-item-read')
                else:
                    if self._diagnosticEnabled:
                        self._trace('feedback.unavailable', 'trigger=' + trigger + '; reason=game-content-unchanged')
        except Exception as error:
            self._trace_error('feedback.error', error, trigger=trigger)

    def _external_feedback(self, trigger, serial, require_key=False, arm_game=False):
        if self._closed:
            return
        if serial != self._feedbackSerial:
            if self._diagnosticEnabled:
                self._trace('feedback.superseded', 'trigger=' + trigger + '; reason=newer-observation')
            return
        started = time.monotonic()
        with self._requestLock:
            key = next((entry for entry in reversed(self._externalKeys) if entry['id'] == trigger), None)
            if require_key and trigger and not key:
                if self._diagnosticEnabled:
                    self._trace('feedback.unavailable', 'trigger=' + trigger + '; reason=unknown-key')
                return
            if key:
                if trigger in self._observedExternalKeys:
                    if self._diagnosticEnabled:
                        self._trace('feedback.duplicate', 'trigger=' + trigger)
                    return
                if (self._externalKeys[-1]['id'] != trigger
                        or (key.get('keyChannel') and self._latestKeyId != trigger)):
                    if self._diagnosticEnabled:
                        self._trace('feedback.superseded', 'trigger=' + trigger + '; reason=newer-key')
                    return
                self._observedExternalKeys.append(trigger)
        natural_start = key['started'] if key else started
        try:
            if key and key.get('gameSample') is not None:
                if arm_game:
                    # Listen immediately. Defer only the fallback snapshot; never
                    # accumulate a second fixed delay on a slow delivery.
                    before = key['gameSample']
                    arrow = key.get('_arrow') or key['shortcut'].lower() in ('up', 'down', 'left', 'right')
                    key['_probeRow'] = bool(arrow and before['count'] == 1 and before['item'] is not None
                                            and before['item'][0] == 0)
                    age_ms = int((time.monotonic()-key['started'])*1000)
                    self._schedule_game_observation(key, serial, 0, False, max(1,min(75,120-age_ms)))
                else:
                    self._game_list_feedback(key, serial)
                return
            edit_action = shortcut_action(key['shortcut']) if key else None
            if key and edit_action is None:
                if self._diagnosticEnabled:
                    self._trace('feedback.passthrough', 'trigger=' + trigger + '; reason=custom-key-natural-only')
                return
            snapshot = native_window_snapshot()
            if key and snapshot.get('kind') == 'WTWindow' and not snapshot['dialog']:
                if self._diagnosticEnabled:
                    self._trace('feedback.passthrough', 'trigger=' + trigger + '; reason=game-no-safe-baseline')
                return
            signature = (snapshot['hwnd'], native_window_text(snapshot)) if snapshot['dialog'] else None
            announced = False
            if signature and signature != self._lastDialog:
                body_available = any(control['family'] == 'static' and control.get('text','').strip() for control in snapshot['controls'])
                rds = globals().get('read_dialog_snapshot')
                wt = getattr(self, '_wizardTracker', None)
                content = native_window_text(snapshot)
                if rds is not None:
                    try:
                        if USER32.GetForegroundWindow() != snapshot['hwnd'] or not USER32.IsWindow(snapshot['hwnd']):
                            if self._diagnosticEnabled:
                                self._trace('feedback.superseded', 'trigger=' + trigger + '; reason=dialog-gone')
                            return
                        dsnap = rds(snapshot['hwnd'], timeout_ms=240)
                        if USER32.GetForegroundWindow() != snapshot['hwnd'] or not USER32.IsWindow(snapshot['hwnd']):
                            if self._diagnosticEnabled:
                                self._trace('feedback.superseded', 'trigger=' + trigger + '; reason=dialog-gone')
                            return
                        messages = [text.strip() for text in dsnap.messages if text.strip()]
                        if messages and not body_available:
                            content = '. '.join([content.rstrip('. ')] + messages).strip('. ')
                        body_available = body_available or bool(messages)
                        if wt is not None:
                            wres = wt.update(dsnap)
                            if wres.changed and wres.speech:
                                content = wres.speech
                    except Exception:
                        pass
                snapshot['bodyAvailable'] = body_available
                if getattr(self, '_diagnosticEnabled', False):
                    self._trace('dialog', json.dumps(snapshot, ensure_ascii=False))
                if not body_available and snapshot['hwnd'] == getattr(self, '_closeConfirmationHwnd', 0):
                    # We know this is the result of the user's close request.
                    # Explain the action without inventing the inaccessible body.
                    content = 'Hộp thoại xác nhận đóng cửa sổ. ' + native_window_text(snapshot, True)
                self._dialogDetails = content.rstrip('. ') + ('' if body_available else '. Chưa lấy được nguyên văn nội dung thông báo.')
                pid = wintypes.DWORD(); USER32.GetWindowThreadProcessId(snapshot['hwnd'], ctypes.byref(pid))
                now = time.monotonic()
                self._registrationFailures = {key: value for key, value in self._registrationFailures.items() if now-value < 300}
                if 'RegistrationServices.RegisterAssembly' in content and 'not implemented' in content:
                    if len(self._registrationFailures) >= 16:
                        self._registrationFailures.clear()
                    self._registrationFailures[pid.value] = now
                    if self._diagnosticEnabled:
                        self._trace('compatibility.failure', 'pid=' + str(pid.value) + '; facility=dotnet-register-assembly; not treated as installation success')
                content = dialog_brief(content, pid.value in self._registrationFailures)
                if not body_available:
                    content = content.rstrip('. ') + '. Chưa lấy được nguyên văn nội dung thông báo.'
                focused = native_focus_text()
                self._announce_feedback(content.rstrip('. ') + ('. ' + focused if focused else ''))
                announced = True
            self._lastDialog = signature
            if not announced:
                if (key and self._naturalSpeechOwner == trigger
                        and self._lastNaturalSpeech > natural_start
                        and self._naturalSpeechFocus == native_focus_identity()):
                    self._naturalSpeechOwner = None
                    if self._diagnosticEnabled:
                        self._trace('feedback.suppressed', 'trigger=' + trigger + '; reason=natural-speech-for-current-focus')
                    self._trace_context('natural speech after X; trigger=' + trigger)
                    return
                self._bridgeSpeech += 1
                try:
                    control_read = control_action('focus')
                finally:
                    self._bridgeSpeech -= 1
                if control_read:
                    if self._diagnosticEnabled:
                        self._trace('feedback.observed', 'trigger=' + trigger + '; source=nvda-control')
                    return
                if edit_action in ('tab', 'shift_tab') and snapshot['hwnd']:
                    root_hwnd, _pid, focus_hwnd = native_focus_identity()
                    same_focus = bool(key and key.get('focus') == (root_hwnd, _pid, focus_hwnd))
                    with self._requestLock:
                        latest = bool(key and self._externalKeys and self._externalKeys[-1]['id'] == trigger
                                      and (not key.get('keyChannel') or self._latestKeyId == trigger))
                    if (latest and key.get('focus', ())[:2] == (root_hwnd, _pid)
                            and root_hwnd == snapshot['hwnd'] and (focus_hwnd in (0, root_hwnd) or same_focus)):
                        targets = native_tab_targets(root_hwnd)
                        if targets:
                            current_idx = next((i for i, c in enumerate(targets) if c['hwnd'] == focus_hwnd), -1)
                            should_cycle = focus_hwnd in (0, root_hwnd)
                            if not should_cycle and len(targets) >= 2 and current_idx >= 0:
                                cur = targets[current_idx]
                                is_multiline_edit = cur['role'] == 'EDITABLETEXT' and bool(USER32.GetWindowLongW(focus_hwnd, -16) & 0x4)
                                should_cycle = not is_multiline_edit
                            if should_cycle:
                                if current_idx < 0:
                                    next_target = targets[-1] if edit_action == 'shift_tab' else targets[0]
                                else:
                                    step = -1 if edit_action == 'shift_tab' else 1
                                    next_target = targets[(current_idx + step) % len(targets)]
                                focused = focus_native_control(next_target['hwnd'], root_hwnd, (lambda details: self._trace('accessibility.tab_fallback.detail', json.dumps(details))) if self._diagnosticEnabled else None)
                                if self._diagnosticEnabled:
                                    self._trace('accessibility.tab_fallback', 'action=' + edit_action + '; target=' + str(next_target['hwnd']) + '; role=' + next_target['role'] + '; focused=' + str(focused))
                                if focused:
                                    self._unchangedFocus = None; self._unchangedCount = 0
                                    self._lastRootSnapshot = None
                if foreground_is_orphaned(snapshot['hwnd']):
                    restore = getattr(self, '_restore_launcher_if_orphaned', None)
                    if restore and restore(announce=True):
                        self._unchangedFocus = None; self._unchangedCount = 0
                        if self._diagnosticEnabled:
                            self._trace('feedback.observed', 'trigger=' + trigger + '; reason=restored-launcher')
                        return
                if not snapshot['hwnd'] and not runtime_windows():
                    self._unchangedFocus = None; self._unchangedCount = 0
                    self._announce_feedback('Không còn cửa sổ nào đang mở. Dùng nút Quay lại để mở menu hoặc thoát môi trường.')
                    if self._diagnosticEnabled:
                        self._trace('feedback.observed', 'trigger=' + trigger + '; reason=no-open-windows')
                    return
                text = native_focus_text(edit_action)
                focus = api.getFocusObject()
                if not text and focus and focus.role in (controlTypes.Role.PANE, controlTypes.Role.WINDOW, controlTypes.Role.UNKNOWN):
                    root_text = native_window_text(snapshot, include_buttons=True)
                    root_sig = (snapshot['hwnd'], root_text)
                    if root_text and root_sig != self._lastRootSnapshot:
                        self._lastRootSnapshot = root_sig
                        self._unchangedFocus = None; self._unchangedCount = 0
                        self._announce_feedback(root_text)
                    else:
                        signature = (snapshot['hwnd'], getattr(focus, 'windowHandle', None), recover_legacy_text(focus.name or ''))
                        self._unchangedCount = self._unchangedCount+1 if signature == self._unchangedFocus else 1
                        self._unchangedFocus = signature
                        if self._unchangedCount == 3:
                            inv = native_inventory(snapshot['hwnd'])
                            has_edit = any(c['role'] == 'EDITABLETEXT' and c['visible'] and c['enabled'] for c in inv['controls'])
                            if has_edit:
                                ui.message('Có ô nhập liệu trong cửa sổ. Dùng phím Tab hoặc Duyệt thành phần trong phần Đọc màn hình.')
                            else:
                                ui.message('Chưa đọc được các thành phần bên trong cửa sổ. Dùng Duyệt thành phần trong phần Đọc màn hình.')
                            if self._diagnosticEnabled:
                                self._trace('accessibility.unresolved', 'Repeated root-only feedback; actual UI change unknown; hasEdit=' + str(has_edit))
                        elif self._unchangedCount < 3:
                            self._bridgeSpeech += 1
                            try: self._focus(edit_action)
                            finally: self._bridgeSpeech -= 1
                else:
                    self._unchangedFocus = None; self._unchangedCount = 0
                    if text:
                        sc = getattr(self, '_speechCoord', None)
                        should_speak = True
                        if sc is not None:
                            _root, _pid, _focus = native_focus_identity()
                            should_speak = sc.should_speak_supplement(
                                text,
                                int(_focus or 0),
                                natural_start,
                                owner_pid=int(_pid or 0),
                                current_focus_hwnd=int(_focus or 0),
                                current_pid=int(_pid or 0),
                            )
                        if should_speak:
                            self._announce_feedback(text)
                        else:
                            if self._diagnosticEnabled:
                                self._trace('feedback.suppressed', 'trigger=' + trigger + '; reason=speech-coordinator')
                    else:
                        self._bridgeSpeech += 1
                        try: self._focus(edit_action)
                        finally: self._bridgeSpeech -= 1
            if self._diagnosticEnabled:
                self._trace('feedback.observed', 'trigger=' + trigger + '; elapsedMs=' + str(round((time.monotonic()-started)*1000)))
            self._trace_context('observed after X; trigger=' + trigger, windows=True)
        except Exception as error:
            self._trace_error('feedback.error', error, trigger=trigger)

    def _feedback(self, request, started, effect='handled', direct=False):
        if self._closed:
            return
        try:
            if request.get('_wfmRoot') and USER32.GetForegroundWindow() != request['_wfmRoot']:
                self._reply(request, True, effect)
                return
            text = native_focus_text()
            sc = getattr(self, '_speechCoord', None)
            if direct and text:
                if effect == 'boundary':
                    prefix = 'Đã ở đầu danh sách. ' if request['action'] in ('up', 'home', 'page_up') else 'Không có mục tiếp theo theo hướng này. '
                    text = prefix + text
                speech.cancelSpeech(); ui.message(text)
            elif text:
                should_speak = True
                if sc is not None:
                    _root, _pid, _focus = native_focus_identity()
                    should_speak = sc.should_speak_supplement(
                        text,
                        int(_focus or 0),
                        started,
                        owner_pid=int(_pid or 0),
                        current_focus_hwnd=int(_focus or 0),
                        current_pid=int(_pid or 0),
                    )
                elif not (self._lastSpeech <= started or text.split('.')[0] not in self._speechText):
                    should_speak = False
                if should_speak:
                    speech.cancelSpeech(); ui.message(text)
            elif self._lastSpeech <= started:
                self._focus()
            if self._diagnosticEnabled:
                self._trace('feedback.observed', 'trigger=' + request['id'] + '; source=native-focus; elapsedMs='
                            + str(round((time.monotonic()-started)*1000)))
            self._reply(request, True, effect)
        except Exception:
            self._reply(request, False)

    def _window_feedback(self, request, hwnd, title, attempt=0):
        if self._closed:
            return
        if USER32.GetForegroundWindow() == hwnd:
            speech.cancelSpeech(); ui.message(title)
            self._reply(request, True, 'changed')
        elif attempt < 12 and USER32.IsWindow(hwnd):
            self._feedbackTimer=wx.CallLater(60, self._window_feedback, request, hwnd, title, attempt+1)
        else:
            ui.message('Wine chưa chuyển được sang cửa sổ đã chọn. Hãy thử lại từ danh sách cửa sổ.')
            self._reply(request, False, 'unchanged')

    def _shell_feedback(self, request, attempt=0):
        if self._closed or getattr(self, '_shellRequestId', None) != request['id']:
            return
        action = request['action']
        text = shell_feedback_text(action)
        if text:
            self._shellRequestId = None
            if self._diagnosticEnabled:
                self._trace('shell.result', 'id=' + request['id'] + '; action=' + action + '; state=observed')
            if getattr(self, '_feedbackSerial', 0) == request.get('_shellSerial'):
                item = native_focus_text() if action in ('desktop', 'start_menu') else None
                self._announce_feedback(text + (' ' + item if item else ''))
            return
        if attempt < 39:
            wx.CallLater(150, self._shell_feedback, request, attempt+1)
            return
        self._shellRequestId = None
        if self._diagnosticEnabled:
            self._trace('shell.result', 'id=' + request['id'] + '; action=' + action + '; state=unconfirmed')
        if getattr(self, '_feedbackSerial', 0) == request.get('_shellSerial'):
            label = {'desktop': 'Màn hình chính', 'start_menu': 'Chương trình', 'win_run': 'hộp thoại Chạy lệnh'}[action]
            self._control_message('Chưa xác nhận được ' + label + ' đã mở. Dùng danh sách cửa sổ để kiểm tra.')

    def _wfm_start(self, request, root, action):
        marker = USER32.GetDlgItem(root, 0x7e02)
        version = ctypes.create_unicode_buffer(64)
        USER32.GetWindowTextW(marker, version, len(version))
        if version.value != 'WFM-NVDA-3':
            return False
        if self._wfmPending:
            self._reply(request, False, 'busy'); return True
        if action not in ('enter', 'backspace'):
            return False
        token = secrets.randbelow(0xffffff-1)+1
        pending = dict(root=root, token=token, request=request, started=time.monotonic(), progress=False)
        self._wfmPending = pending
        deadline = (ctypes.windll.kernel32.GetTickCount()+3000) & 0xffffffff
        if not USER32.PostMessageW(root, 0x8000+0x4f, (token<<8)|WFM_ACTIONS[action], deadline):
            self._wfmPending = None; self._reply(request, False, 'rejected'); return True
        if self._diagnosticEnabled:
            self._trace('operation.submitted', 'id=' + request['id'] + '; token=' + str(token) + '; action=' + action)
        self._reply(request, True, 'pending')
        wx.CallLater(30, self._wfm_poll, pending)
        return True

    def _wfm_poll(self, pending):
        if self._closed or self._wfmPending is not pending:
            return
        age = time.monotonic()-pending['started']
        text = ctypes.create_unicode_buffer(96)
        hwnd = USER32.GetDlgItem(pending['root'], 0x7e04)
        if hwnd:
            USER32.GetWindowTextW(hwnd, text, len(text))
        parts = text.value.split('|')
        if len(parts) == 3 and parts[0] == str(pending['token']) and parts[1] in ('done', 'expired'):
            self._wfmPending = None
            if self._diagnosticEnabled:
                self._trace('operation.completed', 'id=' + pending['request']['id'] + '; token=' + str(pending['token']) + '; state=' + parts[1] + '; effect=' + parts[2] + '; elapsedMs=' + str(round(age*1000)))
            self._collect_launches(pending['root'])
            if parts[1] == 'expired':
                ui.message('Thao tác đã hết hạn trước khi thực hiện.'); return
            if parts[2] == '0':
                ui.message('Trình quản lý tệp chưa thực hiện được thao tác.'); return
            if USER32.GetForegroundWindow() == pending['root']:
                try:
                    text = native_focus_text()
                    if text:
                        speech.cancelSpeech(); ui.message(text)
                except Exception as error:
                    self._trace_error('operation.feedback.error', error, id=pending['request']['id'],
                                      root=int(pending['root']), token=pending['token'], foreground=int(USER32.GetForegroundWindow() or 0))
            return
        if age > 12:
            self._wfmPending = None
            if self._diagnosticEnabled:
                self._trace('operation.unconfirmed', 'id=' + pending['request']['id'] + '; no completion after 12 seconds; never replayed')
            ui.message('Chưa xác nhận được kết quả thao tác. Không tự thực hiện lại.'); return
        if age > 1 and not pending['progress']:
            pending['progress'] = True
            if self._diagnosticEnabled:
                self._trace('operation.progress', 'id=' + pending['request']['id'] + '; state=' + (parts[1] if len(parts)==3 and parts[0]==str(pending['token']) else 'submitted'))
            if USER32.GetForegroundWindow() == pending['root']:
                self._control_message('Đang xử lý thao tác. Hãy chờ.')
        wx.CallLater(50 if age < 1 else 100, self._wfm_poll, pending)

    def _collect_launches(self, root=None):
        root = root or wfm_root()
        if not root:
            return
        control = USER32.GetDlgItem(root, 0x7e05)
        if not control:
            return
        value = ctypes.create_unicode_buffer(2048)
        USER32.GetWindowTextW(control, value, len(value))
        for line in value.value.splitlines():
            parts = line.split('|', 4)
            if len(parts) != 5 or not parts[0].isdigit():
                continue
            key = (int(root), parts[0])
            if key in self._launchSeen:
                continue
            self._launchSeen.append(key)
            if getattr(self, '_diagnosticEnabled', False):
                self._trace('process.launch', json.dumps(dict(sequence=parts[0], state=parts[1], pid=parts[2], code=parts[3], name=parts[4]), ensure_ascii=False))
            if parts[1] == 'started' and parts[2].isdigit():
                self._watch_launch(key, int(parts[2]), parts[4], int(root))

    def _watch_launch(self, key, pid, name, root):
        if len(self._launchWatch) >= 16:
            oldest = next(iter(self._launchWatch))
            self._finish_launch_watch(oldest, 'capacity')
        process = open_observed_process(pid)
        if not process:
            if getattr(self, '_diagnosticEnabled', False):
                self._trace('process.observation.unavailable', json.dumps(dict(pid=pid, name=name, winerror=int(KERNEL32.GetLastError()))))
            return
        now = time.monotonic()
        self._launchWatch[key] = dict(pid=pid, name=name, root=root, started=now,
                                     processes={pid:process}, signature=None, warned=False, seenWindow=False,
                                     windowSeenAt=None, lastActivity=None, lastActiveAt=now,
                                     lastPercent=0, lastAnnouncedAt=0.0, stallWarned=False)
        if getattr(self, '_diagnosticEnabled', False):
            self._trace('process.observation.started', json.dumps(dict(pid=pid, name=name, creationTime=process['created'])))

    def _finish_launch_watch(self, key, reason):
        watch = self._launchWatch.pop(key)
        for process in watch['processes'].values():
            KERNEL32.CloseHandle(process['handle'])
        if getattr(self, '_diagnosticEnabled', False):
            self._trace('process.observation.finished', json.dumps(dict(pid=watch['pid'], reason=reason, sawVisibleWindow=watch['seenWindow'])))

    def _observe_launches(self):
        if not self._launchWatch:
            return
        rows = process_snapshot()
        now = time.monotonic()
        for key, watch in list(self._launchWatch.items()):
            processes = watch['processes']
            for unused in range(8):
                added = False
                for row in rows:
                    if len(processes) >= 16:
                        break
                    parent = processes.get(row['parent'])
                    if row['pid'] in processes or not parent or parent['created'] is None:
                        continue
                    child = open_observed_process(row['pid'])
                    if not child:
                        continue
                    if child['created'] is None or child['created'] < parent['created']:
                        KERNEL32.CloseHandle(child['handle']); continue
                    parent_end = observed_process_end(parent['handle'])
                    if parent_end is None or (parent_end and child['created'] > parent_end):
                        KERNEL32.CloseHandle(child['handle']); continue
                    child.update(name=row['name'], parent=row['parent'])
                    processes[row['pid']] = child; added = True
                    if getattr(self, '_diagnosticEnabled', False):
                        self._trace('process.descendant', json.dumps(dict(rootPid=watch['pid'], pid=row['pid'], parent=row['parent'], name=row['name'])))
                if not added:
                    break
            diagnostics = self._diagnosticEpoch if self._diagnosticEnabled else None
            states = [] if diagnostics else None
            all_exited = True
            live = set()
            for pid, process in processes.items():
                signaled = KERNEL32.WaitForSingleObject(process['handle'], 0)
                state = 'exited' if signaled == 0 else 'running' if signaled == 258 else 'unknown'
                if state == 'running': live.add(pid)
                if state != 'exited': all_exited = False
                if diagnostics:
                    code = wintypes.DWORD()
                    got_code = state == 'exited' and KERNEL32.GetExitCodeProcess(process['handle'], ctypes.byref(code))
                    states.append(dict(pid=pid, state=state, exitCode=code.value if got_code else None))
            watch.setdefault('windowSeenAt', None)
            watch.setdefault('lastActivity', None)
            watch.setdefault('lastActiveAt', watch['started'])
            watch.setdefault('lastPercent', 0)
            watch.setdefault('lastAnnouncedAt', 0.0)
            watch.setdefault('stallWarned', False)
            activity_samples = [observed_process_activity(processes[pid]['handle']) for pid in live]
            activity_samples = [sample for sample in activity_samples if sample is not None]
            if activity_samples:
                total_activity = (
                    sum(s[0] for s in activity_samples),
                    sum(s[1] for s in activity_samples),
                    sum(s[2] for s in activity_samples),
                )
                if watch['lastActivity'] is None:
                    watch['lastActivity'] = total_activity
                    watch['lastActiveAt'] = now
                elif total_activity > watch['lastActivity']:
                    watch['lastActivity'] = total_activity
                    watch['lastActiveAt'] = now
                    watch['stallWarned'] = False
            windows = process_windows(live)
            visible_windows = [row for row in windows if row['visible']]
            visible = bool(visible_windows)
            if visible and watch['windowSeenAt'] is None:
                watch['windowSeenAt'] = now
            watch['seenWindow'] = watch['seenWindow'] or visible
            responsive = bool(visible_windows) and any(window_is_responsive(row['hwnd']) for row in visible_windows)
            foreground = int(USER32.GetForegroundWindow() or 0)
            age = now - watch['started']
            if diagnostics and self._diagnosticEnabled and diagnostics == self._diagnosticEpoch:
                # Do not cache captions, typed text or the contents of individual controls.
                frame = dict(rootPid=watch['pid'], name=watch['name'], processes=states, foreground=foreground,
                             responsive=responsive, windows=[dict(pid=w['pid'], hwnd=w['hwnd'],
                             visible=w['visible']) for w in windows])
                signature = json.dumps(frame, sort_keys=True)
                with self._diagnosticLock:
                    if self._diagnosticEnabled and diagnostics == self._diagnosticEpoch:
                        if signature != watch['signature']:
                            watch['signature'] = signature
                            frame['elapsedMs'] = round(age*1000)
                            self._trace('process.observation', json.dumps(frame))
                        if activity_samples and now - watch.get('diagnosticActivity', -10) >= 5:
                            watch['diagnosticActivity'] = now
                            self._trace('process.activity', json.dumps(dict(rootPid=watch['pid'],
                                sampled=len(activity_samples), elapsedMs=round(age*1000),
                                cpu100ns=total_activity[0], ioOps=total_activity[1], ioBytes=total_activity[2])))
            on_relevant_window = (
                foreground == watch['root']
                or any(int(row['hwnd']) == foreground for row in visible_windows)
            )
            if age >= 5 and not watch['warned'] and not watch['seenWindow'] and not live:
                watch['warned'] = True
                if getattr(self, '_diagnosticEnabled', False):
                    self._trace('process.no-visible-window', json.dumps(dict(pid=watch['pid'], runningPids=[], elapsedMs=round(age*1000))))
                if foreground == watch['root']:
                    self._control_message('Đã gửi yêu cầu mở ' + watch['name'] + ', nhưng chương trình đã thoát trước khi hiện cửa sổ.')
            elif live and not (watch['seenWindow'] and responsive) and on_relevant_window:
                idle_for = (now - watch['lastActiveAt']) if watch['lastActivity'] is not None else 0.0
                if watch['lastActivity'] is not None and idle_for >= 20 and age >= 20 and not watch['stallWarned']:
                    watch['stallWarned'] = True
                    watch['lastAnnouncedAt'] = now
                    if getattr(self, '_diagnosticEnabled', False):
                        self._trace('process.stalled', json.dumps(dict(pid=watch['pid'], idleSec=round(idle_for, 1), percent=watch['lastPercent'])))
                    self._control_message(watch['name'] + ' không thấy tiến triển trong 20 giây, có thể đang bị treo.')
                elif not watch['stallWarned']:
                    window_age = (now - watch['windowSeenAt']) if watch['windowSeenAt'] is not None else 0.0
                    target = _progress_milestone(age, watch['seenWindow'], window_age)
                    if age >= 5 and not watch['warned'] and not watch['seenWindow']:
                        watch['warned'] = True
                        pct = max(8, target)
                        watch['lastPercent'] = pct
                        watch['lastAnnouncedAt'] = now
                        if getattr(self, '_diagnosticEnabled', False):
                            self._trace('process.no-visible-window', json.dumps(dict(pid=watch['pid'], runningPids=sorted(live), elapsedMs=round(age*1000), percent=pct)))
                        self._control_message(watch['name'] + ' đang chạy, đang xử lý ' + str(pct) + '%, chưa hiện cửa sổ. Vui lòng chờ thêm.')
                    elif target > watch['lastPercent'] and (now - watch['lastAnnouncedAt']) >= 12:
                        watch['lastPercent'] = target
                        watch['lastAnnouncedAt'] = now
                        if getattr(self, '_diagnosticEnabled', False):
                            self._trace('process.progress', json.dumps(dict(pid=watch['pid'], percent=target, seenWindow=watch['seenWindow'], elapsedMs=round(age*1000))))
                        self._control_message(watch['name'] + ' vẫn đang hoạt động, đang xử lý ' + str(target) + '%.')
            if (age >= 300 and not self._diagnosticEnabled) or (age >= 5 and all_exited):
                self._finish_launch_watch(key, 'observed-processes-exited' if all_exited else 'time-budget')

    def _clear_busy_watch(self):
        watch = getattr(self, '_busyWatch', None)
        if watch is not None:
            handle = watch.get('handle')
            if handle:
                KERNEL32.CloseHandle(handle)
            self._busyWatch = None

    def _observe_foreground_busy(self):
        hwnd = int(USER32.GetForegroundWindow() or 0)
        if not hwnd:
            self._clear_busy_watch()
            return
        get_pid = getattr(USER32, 'GetWindowThreadProcessId', None)
        if get_pid is None:
            return
        pid_val = wintypes.DWORD()
        get_pid(hwnd, ctypes.byref(pid_val))
        pid = int(pid_val.value)
        if not pid or pid == os.getpid():
            self._clear_busy_watch()
            return
        for watch in self._launchWatch.values():
            if pid in watch.get('processes', {}):
                self._clear_busy_watch()
                return
        cls = window_class(hwnd)
        if cls in ('WL-LauncherWnd', 'WFM-MainWnd', 'Progman', 'Shell_TrayWnd'):
            self._clear_busy_watch()
            return
        if window_is_responsive(hwnd):
            self._clear_busy_watch()
            return
        now = time.monotonic()
        busy = getattr(self, '_busyWatch', None)
        if busy is None or busy.get('hwnd') != hwnd or busy.get('pid') != pid:
            self._clear_busy_watch()
            title_buf = ctypes.create_unicode_buffer(256)
            get_text = getattr(USER32, 'GetWindowTextW', None)
            if get_text is not None:
                get_text(hwnd, title_buf, len(title_buf))
            name = title_buf.value.strip() or ('Ứng dụng ' + str(pid))
            proc = open_observed_process(pid)
            handle = proc['handle'] if proc else None
            activity = observed_process_activity(handle) if handle else None
            self._busyWatch = dict(hwnd=hwnd, pid=pid, name=name, handle=handle, started=now,
                                   lastActivity=activity, lastActiveAt=now, lastPercent=0,
                                   lastAnnouncedAt=0.0, stallWarned=False)
            return
        if busy.get('handle'):
            activity = observed_process_activity(busy['handle'])
            if activity is not None:
                if busy['lastActivity'] is None:
                    busy['lastActivity'] = activity
                    busy['lastActiveAt'] = now
                elif activity > busy['lastActivity']:
                    busy['lastActivity'] = activity
                    busy['lastActiveAt'] = now
                    busy['stallWarned'] = False
        age = now - busy['started']
        idle_for = (now - busy['lastActiveAt']) if busy['lastActivity'] is not None else 0.0
        if busy['lastActivity'] is not None and idle_for >= 20 and age >= 20 and not busy['stallWarned']:
            busy['stallWarned'] = True
            busy['lastAnnouncedAt'] = now
            if getattr(self, '_diagnosticEnabled', False):
                self._trace('process.busy.stalled', json.dumps(dict(pid=pid, hwnd=hwnd, idleSec=round(idle_for, 1), percent=busy['lastPercent'])))
            self._control_message(busy['name'] + ' không thấy tiến triển trong 20 giây, có thể đang bị treo.')
            return
        if not busy['stallWarned']:
            target = _busy_progress_milestone(age)
            if target > busy['lastPercent'] and (now - busy['lastAnnouncedAt']) >= 12:
                busy['lastPercent'] = target
                busy['lastAnnouncedAt'] = now
                if getattr(self, '_diagnosticEnabled', False):
                    self._trace('process.busy.progress', json.dumps(dict(pid=pid, hwnd=hwnd, percent=target, elapsedMs=round(age*1000))))
                self._control_message(busy['name'] + ' vẫn đang hoạt động, đang xử lý ' + str(target) + '%.')

    def _close_window(self, request):
        hwnd = USER32.GetForegroundWindow()
        pid = wintypes.DWORD(); USER32.GetWindowThreadProcessId(hwnd, ctypes.byref(pid))
        if request.get('_closeTarget', (int(hwnd or 0), pid.value)) != (int(hwnd or 0), pid.value):
            self._reply(request, False, 'window-changed'); return
        if foreground_is_orphaned(hwnd):
            restore = getattr(self, '_restore_launcher_if_orphaned', None)
            if restore:
                restore(announce=True)
            self._reply(request, False, 'no-application-window'); return
        if window_class(hwnd) == 'WL-LauncherWnd':
            # Alt+F4 on the home itself returns to its root, not a fake close timeout.
            request = dict(request, action='desktop', _shellSerial=self._feedbackSerial)
            self._shellRequestId = request['id']
            if USER32.PostMessageW(hwnd, 0x8001, 0, 0):
                self._reply(request, True, 'pending')
                wx.CallLater(100, self._shell_feedback, request)
            else:
                self._reply(request, False, 'rejected')
            return
        if not hwnd or pid.value == os.getpid() or not USER32.IsWindowEnabled(hwnd):
            if not hwnd and not runtime_windows():
                self._control_message('Không có cửa sổ nào đang mở để đóng.')
            self._reply(request, False, 'unavailable'); return
        receiver = getattr(self, '_nativeHookReceiver', None)
        previous_pause = getattr(self, '_closeHookPause', None)
        if receiver is not None:
            # A native MessageBox can enter a nested Wine message loop.
            # Wait for both hosts to detach from this PID before posting SC_CLOSE.
            if not receiver.suspend_target(pid.value):
                if self._diagnosticEnabled:
                    self._trace('native.hook.close-pause', 'id=' + request['id'] + '; state=unconfirmed')
                self._control_message('Chưa thể chuẩn bị đóng cửa sổ an toàn. Hãy thử lại.')
                self._reply(request, False, 'hook-pause-timeout'); return
            current_pid = wintypes.DWORD()
            current = USER32.GetForegroundWindow()
            USER32.GetWindowThreadProcessId(current, ctypes.byref(current_pid))
            if (current != hwnd or current_pid.value != pid.value or not USER32.IsWindowEnabled(hwnd)
                    or (request.get('_keyChannel') and self._key_cancelled(request))):
                if not previous_pause or previous_pause[1] != pid.value:
                    receiver.resume_target(pid.value)
                self._reply(request, False, 'window-changed'); return
            self._nativeHookPending = None
            if self._diagnosticEnabled:
                self._trace('native.hook.close-pause', 'id=' + request['id'] + '; state=acknowledged')
        if not USER32.PostMessageW(hwnd, 0x112, 0xf060, 0):
            if receiver is not None and (not previous_pause or previous_pause[1] != pid.value):
                receiver.resume_target(pid.value)
            self._reply(request, False, 'rejected'); return
        if receiver is not None:
            if previous_pause and previous_pause[1] != pid.value:
                receiver.resume_target(previous_pause[1])
            self._closeHookPause = (request['id'], pid.value)
        self._closeWatchId = request['id']
        self._closeConfirmationHwnd = 0
        if self._diagnosticEnabled:
            self._trace('window.close.requested', 'id=' + request['id'] + '; hwnd=' + str(int(hwnd)) + '; pid=' + str(pid.value))
        self._reply(request, True, 'pending')
        wx.CallLater(100, self._close_poll, request['id'], hwnd, pid.value, 0)

    def _finish_close_hook_pause(self, identifier):
        pause = getattr(self, '_closeHookPause', None)
        receiver = getattr(self, '_nativeHookReceiver', None)
        if pause is not None and pause[0] == identifier:
            self._closeHookPause = None
            if receiver is not None:
                receiver.resume_target(pause[1])
                if self._diagnosticEnabled:
                    self._trace('native.hook.close-resume', 'id=' + identifier)

    def _close_poll(self, identifier, hwnd, pid, attempt):
        if self._closed or getattr(self, '_closeWatchId', identifier) != identifier:
            return
        current_pid = wintypes.DWORD(); USER32.GetWindowThreadProcessId(hwnd, ctypes.byref(current_pid))
        if not USER32.IsWindow(hwnd) or current_pid.value != pid:
            self._finish_close_hook_pause(identifier)
            if self._diagnosticEnabled:
                self._trace('window.close.result', 'id=' + identifier + '; state=closed')
            self._closeConfirmationHwnd = 0
            if foreground_is_orphaned(USER32.GetForegroundWindow()):
                restore = getattr(self, '_restore_launcher_if_orphaned', None)
                if restore and restore(announce=False):
                    item = native_focus_text()
                    self._control_message('Đã đóng cửa sổ. Màn hình chính. ' + item if item else 'Đã đóng cửa sổ. Màn hình chính.')
                    return
                if foreground_is_orphaned(USER32.GetForegroundWindow()) and not runtime_windows():
                    if getattr(self, '_launcherLaunchPending', False):
                        self._control_message('Đã đóng cửa sổ. Đang khôi phục Màn hình chính.')
                    else:
                        self._control_message('Đã đóng cửa sổ. Chưa có cửa sổ ứng dụng nhận tiêu điểm.')
                    return
            self._control_message('Đã đóng cửa sổ.')
            return
        foreground = USER32.GetForegroundWindow()
        if foreground and foreground != hwnd:
            fg_pid = wintypes.DWORD(); USER32.GetWindowThreadProcessId(foreground, ctypes.byref(fg_pid))
            fg_cls = ctypes.create_unicode_buffer(64)
            if hasattr(USER32, 'GetClassNameW'):
                USER32.GetClassNameW(foreground, fg_cls, len(fg_cls))
            owner = USER32.GetWindow(foreground, 4) if hasattr(USER32, 'GetWindow') else 0
            if (not USER32.IsWindowEnabled(hwnd) or owner == hwnd
                    or (fg_pid.value == pid and fg_cls.value == '#32770')):
                if self._diagnosticEnabled:
                    self._trace('window.close.result', 'id=' + identifier + '; state=confirmation; hwnd=' + str(int(foreground or 0)))
                self._closeConfirmationHwnd = int(foreground)
                self._feedbackSerial += 1
                wx.CallLater(120, self._close_dialog_feedback, identifier, self._feedbackSerial, int(foreground), fg_pid.value)
                wx.CallLater(250, self._close_confirmation_poll, identifier, hwnd, pid, int(foreground), 0)
                return
        if attempt < 19:
            wx.CallLater(100, self._close_poll, identifier, hwnd, pid, attempt+1); return
        self._finish_close_hook_pause(identifier)
        if self._diagnosticEnabled:
            self._trace('window.close.result', 'id=' + identifier + '; state=unconfirmed; foreground=' + str(int(foreground or 0)))
        self._control_message('Ứng dụng chưa đóng cửa sổ.')

    def _close_dialog_feedback(self, identifier, serial, dialog, dialog_pid):
        # The user can dismiss a modal before delayed speech runs. Never read
        # the former dialog (or an unrelated replacement) during its teardown.
        if self._closed or getattr(self, '_closeWatchId', identifier) != identifier:
            return
        if serial != self._feedbackSerial or USER32.GetForegroundWindow() != dialog or not USER32.IsWindow(dialog):
            if self._diagnosticEnabled:
                self._trace('feedback.superseded', 'trigger=' + identifier + '; reason=close-dialog-gone')
            return
        pid = wintypes.DWORD()
        USER32.GetWindowThreadProcessId(dialog, ctypes.byref(pid))
        if pid.value != dialog_pid:
            return
        self._external_feedback(identifier, serial)

    def _close_confirmation_poll(self, identifier, hwnd, pid, dialog, attempt):
        if self._closed or getattr(self, '_closeWatchId', identifier) != identifier:
            return
        current_pid = wintypes.DWORD()
        USER32.GetWindowThreadProcessId(hwnd, ctypes.byref(current_pid))
        if not USER32.IsWindow(hwnd) or current_pid.value != pid:
            self._close_poll(identifier, hwnd, pid, 0)
            return
        if attempt >= 480:
            self._finish_close_hook_pause(identifier)
            self._closeConfirmationHwnd = 0
            if self._diagnosticEnabled:
                self._trace('window.close.result', 'id=' + identifier + '; state=confirmation-timeout')
            return
        if not USER32.IsWindow(dialog) and USER32.IsWindowEnabled(hwnd):
            # Give the application's close handler a short grace period.
            if getattr(self, '_confirmationGoneId', None) != identifier:
                self._confirmationGoneId = identifier
                self._confirmationGoneAt = attempt
            elif attempt - self._confirmationGoneAt >= 4:
                self._finish_close_hook_pause(identifier)
                self._closeConfirmationHwnd = 0
                if self._diagnosticEnabled:
                    self._trace('window.close.result', 'id=' + identifier + '; state=window-remains-open')
                return
        else:
            self._confirmationGoneId = None
        wx.CallLater(250, self._close_confirmation_poll, identifier, hwnd, pid, dialog, attempt+1)

    def _browse_objects(self, action):
        root = USER32.GetForegroundWindow()
        pid = wintypes.DWORD(); USER32.GetWindowThreadProcessId(root, ctypes.byref(pid))
        identity = (int(root or 0), pid.value)
        if not root:
            self._control_message('Chưa có cửa sổ hiện tại.'); return 'unavailable'
        if action == 'object_activate' and self._objectRoot != identity:
            self._objects = []; self._objectRoot = None; self._objectIndex = -1
            self._control_message('Cửa sổ đã thay đổi. Hãy chọn lại thành phần.')
            return 'unavailable'
        if self._objectRoot != identity or action == 'inspect_controls':
            sq = getattr(self, '_safeQuery', None)
            guard = getattr(self, '_uiaGuard', None)
            if sq is not None:
                inv_res = sq.execute(native_inventory, root, timeout=.35)
                if getattr(self, '_diagnosticEnabled', False):
                    self._trace('safequery.result', 'operation=native_inventory; status=%s; elapsedMs=%.2f' % (inv_res.status, getattr(inv_res, 'elapsed', 0)*1000))
                inventory = inv_res.value if inv_res.ok and inv_res.value is not None else {'controls': []}
                if not inv_res.ok:
                    if self._diagnosticEnabled:
                        self._trace('accessibility.inventory.error', str(inv_res.status))
            else:
                inventory = native_inventory(root)
            if getattr(self, '_diagnosticEnabled', False):
                self._trace('accessibility.inventory', json.dumps(inventory, ensure_ascii=False))
            self._objects = [dict(native=row, label=recover_legacy_text(row['text']) or getattr(controlTypes.Role, row['role'], controlTypes.Role.UNKNOWN).displayString)
                             for row in inventory['controls'] if row['visible'] and row['role'] != 'UNKNOWN']
            if len(self._objects) < 96:
                started = time.monotonic()
                try:
                    foreground = api.getForegroundObject()
                    provider_hwnd = int(getattr(foreground, 'windowHandle', 0) or 0)
                    if provider_hwnd and USER32.GetAncestor(provider_hwnd, 2) != root:
                        self._trace('accessibility.provider.stale', 'Provider belongs to another window; ignoring its children')
                        foreground = None
                    id_fn = getattr(self, '_target_identity', None)
                    proc_name, win_cls = id_fn(foreground, hwnd=int(root)) if id_fn is not None else ('', '')
                    if guard is not None and not guard.allow_uia(proc_name, win_cls):
                        if self._diagnosticEnabled:
                            self._trace('uia.isolated', f'process={proc_name}; class={win_cls}; backend=msaa_win32')
                        children = []
                    elif foreground and sq is not None:
                        qres = sq.execute(lambda fg: list(fg.children[:64]), foreground)
                        if getattr(self, '_diagnosticEnabled', False):
                            self._trace('safequery.result', 'operation=provider_children; status=%s; elapsedMs=%.2f' % (qres.status, getattr(qres, 'elapsed', 0)*1000))
                        if qres.timed_out:
                            if guard is not None:
                                guard.record_failure(proc_name, win_cls, reason=qres.status)
                            if self._diagnosticEnabled:
                                self._trace('accessibility.query.timeout', f'process={proc_name}; class={win_cls}; status={qres.status}')
                            children = []
                        elif qres.ok and qres.value is not None:
                            if guard is not None:
                                guard.record_success(proc_name, win_cls)
                            children = qres.value
                        else:
                            children = []
                    else:
                        children = foreground.children if foreground else []
                    native_handles = {entry['native']['hwnd'] for entry in self._objects}
                    for obj in children[:64]:
                        if len(self._objects) >= 96 or time.monotonic()-started > .2:
                            self._trace('accessibility.limit', 'NVDA child traversal time budget')
                            break
                        handle = int(getattr(obj, 'windowHandle', 0) or 0)
                        if handle in native_handles and getattr(obj, 'IAccessibleChildID', 0) == 0:
                            continue
                        states = obj.states
                        if controlTypes.State.INVISIBLE in states or controlTypes.State.PROTECTED in states:
                            continue
                        name = '' if obj.role == controlTypes.Role.EDITABLETEXT else (obj.name or '')
                        self._objects.append(dict(obj=obj, label=recover_legacy_text(name) or obj.role.displayString))
                    if self._diagnosticEnabled:
                        self._trace('accessibility.provider', 'api=' + type(foreground).__name__ + '; children=' + str(len(children)) + '; usable=' + str(len(self._objects)))
                except Exception as error:
                    if self._diagnosticEnabled:
                        self._trace('accessibility.provider.error', type(error).__name__)
            browser_factory = getattr(self, '_objectBrowser', None)
            if not self._objects and browser_factory is not None:
                try:
                    def survey():
                        return browser_factory().browse(int(root), pid=pid.value, force_refresh=True)
                    if sq is not None:
                        result = sq.execute(survey, timeout=.4)
                        browsed = result.value if result.ok else None
                        if not result.ok:
                            if self._diagnosticEnabled:
                                self._trace('accessibility.browser.error', str(result.status))
                    else:
                        browsed = survey()
                    if browsed is not None and (browsed.root_hwnd, browsed.pid) == identity:
                        for item in browsed.items:
                            if not item.visible:
                                continue
                            label = item.role if item.protected else (item.name or item.role)
                            self._objects.append(dict(browsed=item, label=recover_legacy_text(label),
                                                      enabled='disabled' not in item.states))
                        if self._diagnosticEnabled:
                            self._trace('accessibility.browser', 'usable=' + str(len(self._objects)))
                except Exception as error:
                    if self._diagnosticEnabled:
                        self._trace('accessibility.browser.error', type(error).__name__)
            current_pid = wintypes.DWORD()
            current_root = USER32.GetForegroundWindow()
            USER32.GetWindowThreadProcessId(current_root, ctypes.byref(current_pid))
            if (int(current_root or 0), current_pid.value) != identity:
                self._objects = []; self._objectRoot = None; self._objectIndex = -1
                self._control_message('Cửa sổ đã thay đổi. Hãy kiểm tra lại.')
                return 'unavailable'
            self._objectRoot = identity; self._objectIndex = -1
        if not self._objects:
            self._control_message('Chưa lấy được thành phần trợ năng trong cửa sổ này.'); return 'unavailable'
        if action == 'object_activate':
            if not 0 <= self._objectIndex < len(self._objects):
                self._control_message('Hãy chọn một thành phần trước.'); return 'unavailable'
            entry = self._objects[self._objectIndex]
            browsed = entry.get('browsed')
            if browsed is not None:
                activate = globals().get('activate_browsed_object')
                if activate is None or not entry.get('enabled', True):
                    self._control_message('Thành phần không còn khả dụng.'); return 'unavailable'
                try:
                    outcome = activate(browsed, int(root), user32=USER32,
                                       focus_fn=lambda hwnd: focus_native_control(hwnd, root))
                    if self._diagnosticEnabled:
                        self._trace('accessibility.activate', 'source=ObjectBrowser; reason=' + outcome.reason)
                    if not outcome.ok:
                        self._control_message('Thành phần không còn khả dụng.'); return 'unavailable'
                    if outcome.reason == 'focused':
                        self._focus()
                        return 'focused'
                    self._feedbackSerial += 1
                    wx.CallLater(180, self._external_feedback, '', self._feedbackSerial)
                    return 'pending'
                except Exception as error:
                    if self._diagnosticEnabled:
                        self._trace('accessibility.activate.error', type(error).__name__)
                    return 'unavailable'
            row = entry.get('native')
            if row:
                target = row['hwnd']
                if USER32.GetAncestor(target, 2) != root or not USER32.IsWindowEnabled(target) or not USER32.IsWindowVisible(target) or native_role(target) != row['role'] or USER32.GetDlgCtrlID(target) != row['controlId']:
                    self._control_message('Thành phần không còn khả dụng.'); return 'unavailable'
                if row['role'] in ('EDITABLETEXT', 'LIST', 'COMBOBOX', 'TREEVIEW', 'SLIDER'):
                    focused = focus_native_control(target, root, (lambda details:self._trace('accessibility.focus.detail', json.dumps(details))) if self._diagnosticEnabled else None)
                    if self._diagnosticEnabled:
                        self._trace('accessibility.focus', 'hwnd=' + str(target) + '; verified=' + str(focused))
                    if focused:
                        self._focus()
                    else:
                        self._control_message('Chưa chuyển được tiêu điểm vào thành phần này.'); return 'unavailable'
                    return 'focused'
                if row['role'] not in ('BUTTON', 'CHECKBOX', 'RADIOBUTTON'):
                    self._control_message('Chưa có thao tác kích hoạt cho thành phần này.'); return 'unavailable'
                focus_native_control(target, root, (lambda details:self._trace('accessibility.focus.detail', json.dumps(details))) if self._diagnosticEnabled else None)
                if not USER32.PostMessageW(target, 0xf5, 0, 0):
                    return 'unavailable'
            else:
                obj = entry['obj']
                if controlTypes.State.UNAVAILABLE in obj.states:
                    self._control_message('Thành phần không khả dụng.'); return 'unavailable'
                try:
                    obj.doAction()
                except (NotImplementedError, AttributeError):
                    obj.setFocus()
            if self._diagnosticEnabled:
                self._trace('accessibility.activate', 'index=' + str(self._objectIndex) + '; result=requested')
            self._feedbackSerial += 1
            wx.CallLater(180, self._external_feedback, '', self._feedbackSerial)
            return 'pending'
        count = len(self._objects)
        if self._objectIndex < 0:
            self._objectIndex = count - 1 if action == 'object_previous' else 0
        else:
            self._objectIndex = (self._objectIndex + (-1 if action == 'object_previous' else 1)) % count
        entry = self._objects[self._objectIndex]
        source = 'Win32' if 'native' in entry else ('ObjectBrowser' if 'browsed' in entry else 'NVDA')
        if self._diagnosticEnabled:
            self._trace('accessibility.browse', 'index=' + str(self._objectIndex) + '; count=' + str(count) + '; source=' + source)
        self._control_message('Thành phần ' + str(self._objectIndex+1) + ' trên ' + str(count) + '. ' + entry['label'] + ('. Không khả dụng.' if entry.get('native', {}).get('enabled', entry.get('enabled')) is False else ''))

        return 'reviewed'

    def _execute(self, request):
        action = request['action']
        if action not in ('external_feedback', 'recover_focus'):
            self._feedbackSerial += 1
        if action == 'recover_focus':
            # X delivery failed after routing. Recover only orphan focus; never replay the key.
            if not foreground_is_orphaned(USER32.GetForegroundWindow()):
                self._reply(request, True, 'unchanged'); return
            restored = self._restore_launcher_if_orphaned(announce=False)
            self._reply(request, restored, 'focus-restored' if restored else 'focus-recovering'); return
        if action == 'close_window':
            self._close_window(request); return
        if action == 'shortcut_target':
            path = '' if self._wfmPending else shortcut_target()
            self._reply(request, bool(path), 'shortcut-target' if path else 'unavailable', path); return
        if action == 'edit_text':
            ok, effect = send_targeted_edit(request.get('text', ''), (lambda details: self._trace('edit.focus', json.dumps(details))) if self._diagnosticEnabled else None)
            self._reply(request, ok, effect); return
        nav_exec = globals().get('execute_navigator_action')
        nav_actions = globals().get('NAV_AND_READING_ACTIONS') or (
            'nav_current', 'nav_next', 'nav_previous', 'nav_parent', 'nav_first_child',
            'nav_to_focus', 'focus_to_nav', 'nav_activate',
            'read_status_bar', 'toggle_browse_mode', 'read_current_line', 'read_current_word', 'read_current_char'
        )
        if action == 'read_current_line':
            console_line = native_console_text('current')
            if console_line:
                self._control_message(console_line)
                self._reply(request, True, 'console')
                return
        if action in nav_actions and nav_exec is not None:
            res = nav_exec(action)
            spoken = res.get('speech') if isinstance(res, dict) else None
            if spoken:
                self._control_message(spoken)
            self._reply(request, bool(res.get('ok')) if isinstance(res, dict) else False,
                        res.get('effect', 'ok') if isinstance(res, dict) else 'unavailable')
            return
        if action.startswith('browse_') and getattr(self, '_browseNav', None) is not None:
            parts = action.split('_')
            direction = 'previous' if parts[-1] in ('prev', 'previous') else 'next'
            elem = 'form_field' if len(parts) > 1 and parts[1] == 'form' else (parts[1] if len(parts) > 1 else 'heading')
            try:
                focus_obj = api.getFocusObject()
            except Exception:
                focus_obj = None
            res = self._browseNav.navigate(focus_obj, elem, direction=direction)
            msg = getattr(res, 'message', '')
            if msg:
                self._control_message(msg)
            ok = bool(res.ok)
            effect = getattr(res, 'effect', None) or ('ok' if ok else 'unavailable')
            self._reply(request, ok, effect)
            return
        if action in ('inspect_controls', 'object_next', 'object_previous', 'object_activate'):
            effect = self._browse_objects(action)
            self._reply(request, effect in ('reviewed', 'focused', 'pending'), effect or 'unavailable'); return
        if action == 'dialog_details':
            speech.cancelSpeech(); ui.message(self._dialogDetails or 'Chưa có thông báo để đọc.'); self._reply(request, True); return
        external = action == 'shortcut'
        if external:
            action=shortcut_action(request.get('text',''))
            if foreground_is_orphaned(USER32.GetForegroundWindow()) and action not in (
                    'close_window', 'desktop', 'start_menu', 'win_run', 'alt_tab', 'alt_shift_tab'):
                restore = getattr(self, '_restore_launcher_if_orphaned', None)
                restored = bool(restore and restore(announce=False))
                if not restored or action not in LAUNCHER_ACTIONS:
                    if self._diagnosticEnabled:
                        self._trace('key.recovery', 'id=' + request['id'] + '; no replay to shell')
                    self._reply(request, False, 'focus-recovering'); return
            if action is None:
                self._reply(request,True,'external'); return
            request=dict(request,action=action)
            if action == 'close_window':
                if self._diagnosticEnabled:
                    self._trace('shortcut.native', 'id=' + request['id'] + '; shortcut=alt+f4; route=WM_SYSCOMMAND/SC_CLOSE; no X replay')
                self._close_window(request); return
        if action == 'copy_last':
            self._reply(request,bool(self._lastContent),'clipboard',self._lastContent); return
        if action == 'repeat_last':
            self._control_message(self._lastContent or 'Chưa có câu để đọc lại.')
            self._reply(request,True); return
        if action == 'external_feedback':
            trigger = request.get('text', '')
            prepared = re.fullmatch(r'swipe:([a-f0-9-]{1,64}):(arrow|key):([0-9]{1,3})', trigger)
            if prepared:
                trigger, category, held = prepared.groups()
                if not self._commit_swipe(trigger, category, int(held)):
                    self._reply(request, True, 'superseded')
                    return
            if not re.fullmatch(r'[a-f0-9-]{0,64}', trigger):
                trigger = '[redacted]'
            with self._requestLock:
                latest = self._externalKeys[-1] if self._externalKeys else None
                stale = trigger and (not latest or latest['id'] != trigger or trigger in self._observedExternalKeys
                                     or (latest.get('keyChannel') and self._latestKeyId != trigger))
                game = latest and latest['id'] == trigger and latest.get('gameSample') is not None
            if stale:
                # A late request must not invalidate the active game's timer.
                self._reply(request, True, 'superseded')
                return
            self._feedbackSerial += 1
            serial = self._feedbackSerial
            self._reply(request, True, 'scheduled')
            if game:
                # Only the Android post-delivery message arms observation.
                self._external_feedback(trigger, serial, True, arm_game=True)
            else:
                wx.CallLater(85, self._external_feedback, trigger, serial, True)
            return
        if action == 'window':
            snapshot = native_window_snapshot()
            if not snapshot['hwnd'] and not runtime_windows():
                speech.cancelSpeech(); ui.message('Không còn cửa sổ nào đang mở.')
                self._reply(request, True); return
            if is_console_class is not None and is_console_class(snapshot.get('kind', '')):
                console_text = native_console_text('full')
                title = (snapshot.get('title') or 'Dòng lệnh').strip()
                speech.cancelSpeech(); ui.message((title + '. ' + console_text) if console_text else title)
                self._reply(request, True, 'console'); return
            if snapshot['dialog'] or snapshot['kind'].lower().startswith('windowsforms10.window.'):
                if getattr(self, '_diagnosticEnabled', False):
                    self._trace('window.read', json.dumps(snapshot, ensure_ascii=False))
                speech.cancelSpeech(); ui.message(native_window_text(snapshot, True))
                self._reply(request, True); return
        if self._touchMenu.action(action, request.get('text', '')) or control_action(action, request.get('text', '')):
            pending = self._touchMenu.pendingWindow
            self._touchMenu.pendingWindow = None
            if pending:
                self._window_feedback(request, *pending)
            else:
                self._reply(request, True)
            return
        if native_menu_key(action):
            self._feedbackTimer = wx.CallLater(180, self._feedback, request, time.monotonic())
            return
        if action in ('alt_tab', 'alt_shift_tab', 'files'):
            pending = switch_window(action=='files',action=='alt_shift_tab')
            if pending:
                self._window_feedback(request, *pending)
            else:
                self._reply(request, True, 'unavailable')
            return
        if action == 'windows':
            self._touchMenu.open_windows(); self._reply(request, True); return
        if self._startMenu is not None and getattr(self._startMenu, 'active', False) and action in ('up', 'down', 'left', 'right', 'enter', 'escape'):
            res = self._startMenu.navigate(action)
            if res.speech:
                self._control_message(res.speech)
            self._reply(request, res.ok, res.effect)
            return
        if self._desktop is not None and getattr(self._desktop, 'active', False) and action in ('up', 'down', 'left', 'right', 'enter', 'escape', 'context_menu'):
            res = self._desktop.navigate(action)
            if res.speech:
                self._control_message(res.speech)
            self._reply(request, res.ok, res.effect)
            return
        if action in ('desktop', 'start_menu', 'win_run'):
            effect = shell_action(action)
            if effect == 'pending':
                request = dict(request, _shellSerial=self._feedbackSerial)
                self._shellRequestId = request['id']
                self._reply(request, True, 'pending')
                wx.CallLater(100, self._shell_feedback, request)
                return
            self._reply(request, True, effect)
            return
        if action == 'nvda_menu':
            self._touchMenu.open()
            self._reply(request, True)
            return
        if action == 'message':
            self._control_message(request.get('text', ''))
        elif action == 'silence':
            speech.cancelSpeech()
        elif action in ('android_voice', 'android_voice_test'):
            speech.cancelSpeech(); self._android_voice(True)
            if action == 'android_voice_test':
                ui.message('Đây là giọng tiếng Việt của Android. NVDA vẫn đang điều khiển môi trường Windows. '
                           'Bạn có thể tắt TalkBack và dùng các cử chỉ như trước.')
        elif action == 'espeak_voice':
            speech.cancelSpeech()
            if not synthDriverHandler.setSynth('espeak'):
                raise RuntimeError('Fallback voice is unavailable')
        elif action == 'focus':
            speech.cancelSpeech(); self._focus()
        elif action in ('text', 'text_enter'):
            payload = request.get('text', '')
            if not wfm_text(payload):
                auto_focused = False
                root_hwnd, _pid, focus_hwnd = native_focus_identity()
                if root_hwnd and focus_hwnd in (0, root_hwnd):
                    edits = [c for c in native_inventory(root_hwnd)['controls'] if c['role'] == 'EDITABLETEXT' and c['visible'] and c['enabled']]
                    if len(edits) == 1:
                        auto_focused = focus_native_control(edits[0]['hwnd'], root_hwnd, (lambda details: self._trace('accessibility.autofocus.detail', json.dumps(details))) if self._diagnosticEnabled else None)
                        if self._diagnosticEnabled:
                            self._trace('accessibility.autofocus', 'reason=text-on-root; target=' + str(edits[0]['hwnd']) + '; focused=' + str(auto_focused))
                if payload:
                    send_text(payload)
                if action == 'text_enter':
                    keyboardHandler.KeyboardInputGesture.fromName('enter').send()
                    if native_console_text('current') is not None:
                        def _speak_console_diff():
                            diff = native_console_text('diff')
                            if diff:
                                self._control_message(diff)
                        wx.CallLater(280, _speak_console_diff)
                elif auto_focused:
                    wx.CallLater(120, self._focus)
            elif action == 'text_enter':
                keyboardHandler.KeyboardInputGesture.fromName('enter').send()
        elif action in KEYS:
            started = time.monotonic()
            root = wfm_root() if action in WFM_ACTIONS else None
            if root:
                if self._wfm_start(request, root, action):
                    return
                result = _message(root, 0x8000 + 0x4e, WFM_ACTIONS[action], 2, timeout=1600)
                if result not in (1, 2, 3):
                    if external:
                        self._reply(request,True,'external'); return
                    raise RuntimeError('File manager did not handle the action')
                effect = {1: 'handled', 2: 'changed', 3: 'boundary'}[result]
                request['_wfmRoot'] = root
                self._feedbackTimer = wx.CallLater(1 if effect in ('changed', 'boundary') else 100,
                                                    self._feedback, request, started, effect, True)
                return
            lroot = launcher_root() if action in LAUNCHER_ACTIONS else None
            if lroot:
                prev_text = native_focus_text() if action in ('enter', 'activate', 'space') else None
                self._launcherDirectUntil = time.monotonic() + .5
                result = _message(lroot, 0x8004, LAUNCHER_ACTIONS[action], 0, timeout=1600)
                if result not in (1, 2, 3):
                    if external:
                        self._reply(request, True, 'external'); return
                    raise RuntimeError('Launcher did not handle the action')
                effect = {1: 'handled', 2: 'changed', 3: 'boundary'}[result]
                if effect == 'handled' and action in ('enter', 'activate', 'space'):
                    if prev_text:
                        label = prev_text.split('.')[0].strip()
                        self._announce_feedback('Đang mở ' + label + '.')
                    self._reply(request, True, effect)
                    return
                request['_wfmRoot'] = lroot
                self._feedbackTimer = wx.CallLater(1, self._feedback, request, started, effect, True)
                return
            if external and action not in ('window','read_all'):
                if foreground_is_orphaned(USER32.GetForegroundWindow()):
                    self._reply(request, False, 'focus-recovering'); return
                self._reply(request,True,'external'); return
            gesture = keyboardHandler.KeyboardInputGesture.fromName(KEYS[action])
            if action == 'read_all':
                console_text = native_console_text('full')
                if console_text:
                    speech.cancelSpeech(); ui.message(console_text)
                    self._reply(request, True, 'console'); return
            if action in ('window', 'read_all'):
                inputCore.manager.executeGesture(gesture)
            else:
                speech.cancelSpeech()
                gesture.send()
            if action in NAVIGATION:
                self._feedbackTimer = wx.CallLater(220, self._feedback, request, started)
                return
        else:
            raise ValueError('Unsupported touch command')
        self._reply(request, True)

    def _read_request(self, name):
        # Each mailbox has one reader. Don't hold the shared routing lock
        # across Wine file I/O or JSON decoding on the other mailbox.
        path = os.path.join(self._config, name)
        # Most ticks are idle. Avoid opening a missing file through Wine.
        if not os.path.isfile(path):
            return None
        # A cancelled preparation can be replaced by the real key while we
        # read. Claim the file atomically so cleanup cannot remove its successor.
        if name == 'winlator-key-command.json':
            claimed = path + '.reading'
            os.replace(path, claimed)
            path = claimed
        try:
            with open(path, 'rb') as stream:
                data = stream.read(4097)
        finally:
            os.remove(path)
        if len(data) > 4096:
            raise ValueError('Oversized touch command')
        request = json.loads(data)
        if not isinstance(request, dict):
            raise ValueError('Command must be an object')
        request = {key: value for key, value in request.items() if not key.startswith('_')}
        request['_keyChannel'] = name == 'winlator-key-command.json'
        with self._requestLock:
            if request['_keyChannel'] and request.get('session') == self._session and isinstance(request.get('id'), str):
                if request.get('action') != 'game_prepare':
                    self._preparedSwipes.clear()
                    self._latestKeyId = request['id']
            age = time.time()-request.get('created', 0)
            lifetime = 7 if request.get('action') == 'external_feedback' else 3
            if (request.get('version') != 1 or request.get('session') != self._session
                    or not isinstance(request.get('id'), str) or len(request['id']) > 64
                    or request['id'] in self._seen or not -5 < age < lifetime
                    or not isinstance(request.get('text', ''), str) or len(request.get('text', '')) > 512):
                if request.get('session') == self._session and isinstance(request.get('id'), str) and len(request['id']) <= 64:
                    self._reply(request, False, 'expired_or_invalid')
                raise ValueError('Invalid or expired touch command')
            self._seen.append(request['id'])
            if self._diagnosticEnabled:
                request['_acceptedAt'] = time.monotonic()
                request['_costEpoch'] = self._diagnosticEpoch
                if hasattr(time, 'thread_time'):
                    try:
                        request['_cpuStart'] = (threading.get_ident(), time.thread_time())
                    except (OSError, RuntimeError):
                        pass
                self._log_request(request, age)
            return request

    def _log_request(self, request, age):
        action = request.get('action', ''); payload = request.get('text', '')
        detail = 'id=' + request['id'] + '; action=' + action + '; transportAgeMs=' + str(round(age*1000))
        if action == 'shortcut':
            try:
                shortcut_action(payload)
                printable = re.fullmatch(r'(?:shift\+)?(?:[a-z0-9]|space|minus|equal|comma|period|slash|backslash|semicolon|apostrophe|bracketleft|bracketright)', payload)
                detail += '; shortcut=' + ('[typed key hidden]' if printable else payload)
            except ValueError:
                detail += '; shortcut=[invalid rule hidden]'
        elif action == 'external_feedback' and re.fullmatch(r'[a-f0-9-]{0,64}', payload):
            detail += '; trigger=' + payload
        elif payload:
            detail += '; input hidden; characters=' + str(len(payload))
        self._trace('command', detail)

    def _key_cancelled(self, request):
        identifier = request.get('id', '')
        return bool(re.fullmatch(r'[a-f0-9-]{1,64}', identifier) and
                    os.path.isfile(os.path.join(self._config, 'winlator-key-cancel-' + identifier)))

    def _clean_key_cancellations(self):
        for name in os.listdir(self._config):
            if re.fullmatch(r'winlator-key-cancel-[a-f0-9-]{1,64}', name):
                path = os.path.join(self._config, name)
                try:
                    if time.time()-os.path.getmtime(path) > 15:
                        os.remove(path)
                except OSError:
                    pass

    def _foreign_foreground(self):
        hwnd = USER32.GetForegroundWindow()
        kind = ctypes.create_unicode_buffer(256)
        USER32.GetClassNameW(hwnd, kind, len(kind))
        pid = wintypes.DWORD(); USER32.GetWindowThreadProcessId(hwnd, ctypes.byref(pid))
        return bool(hwnd and pid.value != os.getpid() and kind.value not in ('WFM-MainWnd', 'WL-LauncherWnd')
                    and not foreground_is_orphaned(hwnd))

    def _check_pending_key(self):
        with self._requestLock:
            request = self._pendingGuiKey
            if not request or request.get('_guiState') != 'queued':
                return
            cancelled = self._key_cancelled(request)
            expired = not -5 < time.time()-request['created'] < 3
            external = not cancelled and not expired and shortcut_action(request.get('text', '')) not in ('close_window', 'desktop', 'start_menu', 'win_run', 'alt_tab', 'alt_shift_tab') and self._foreign_foreground()
            if not cancelled and not expired and not external:
                return
            request['_guiState'] = 'cancelled' if cancelled else 'expired' if expired else 'routed'
            self._pendingGuiKey = None
        if self._diagnosticEnabled:
            self._trace('key.transition', 'id=' + request['id'] + '; ' + request['_guiState'])
        self._reply(request, not (expired or cancelled), 'cancelled' if cancelled else 'expired' if expired else 'external')

    def _key_loop(self):
        # Optional shared page for *read-only* preparation. No key, text,
        # control handle or game data crosses it. JSON remains authoritative
        # for real commands and post-delivery speech.
        page = path = None
        try:
            if getattr(self, '_config', None):
                try:
                    import mmap
                    name = os.path.join(self._config, 'winlator-swipe-' + self._session + '.bin')
                    with open(name, 'x+b') as stream:
                        path = name
                        stream.write(bytes(160))
                        stream.flush()
                        page = mmap.mmap(stream.fileno(), 160)
                except (ImportError, OSError, ValueError, AttributeError):
                    page = None
            self._serve_keys(page)
        finally:
            if page is not None:
                page.close()
            if path is not None:
                try:
                    os.remove(path)
                except OSError:
                    pass

    def _read_swipe_slot(self, page):
        # One writer per half. A duplicated UUID rejects torn reads. A
        # cancelled or delayed token can never execute a command.
        if not page[0]:
            return None
        data = page[:72]
        if data == getattr(self, '_lastSlot', None):
            return None
        if data[:36] != data[36:] or not re.fullmatch(
                rb'[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}', data[:36]):
            return None
        self._lastSlot = data
        identifier = data[:36].decode('ascii')
        with self._requestLock:
            if identifier in self._seen:
                return None
            self._seen.append(identifier)
        return dict(id=identifier, action='game_prepare', _keyChannel=True, _slot=True)

    def _serve_keys(self, page):
        last = burst_until = 0
        while not self._keyStop.is_set():
            request = None
            try:
                self._check_pending_key()
                if time.monotonic()-last >= 1:
                    self._clean_key_cancellations()
                    diag_enabled, diag_epoch = getattr(self, '_diagnosticPolicyAck', (False, ''))
                    status = dict(version=1, state='ready', session=self._session,
                                  heartbeat=int(time.time()), commandProtocol=1, keyProtocol=1)
                    if page is not None:
                        status['swipeSlot'] = 1
                    if diag_epoch:
                        status.update(diagnosticEnabled=diag_enabled, diagnosticEpoch=diag_epoch)
                    if self._write('winlator-key-status.json', status) and diag_epoch and not diag_enabled:
                        # Acknowledge OFF once. Ordinary keyboard heartbeats carry no diagnostic data.
                        with self._diagnosticLock:
                            if self._diagnosticPolicyAck == (False, diag_epoch):
                                self._diagnosticPolicyAck = (False, '')
                    last = time.monotonic()
                request = self._read_swipe_slot(page) if page is not None else None
                if request is None:
                    request = self._read_request('winlator-key-command.json')
                if request is not None and request.get('_slot'):
                    epoch = self._diagnosticEpoch if self._diagnosticEnabled else None
                    start = time.monotonic() if epoch else None
                    valid = self._prepare_swipe(request)
                    result = (b'1' if valid else b'0') + request['id'].encode('ascii')
                    page[80:154] = result * 2
                    if start is not None and self._diagnosticEnabled and self._diagnosticEpoch == epoch:
                        self._trace('swipe.slot', 'id=' + request['id'] + '; ok=' + str(valid)
                                    + '; sampleUs=' + str(round((time.monotonic()-start)*1000000)))
                elif request is not None and request.get('action') == 'game_prepare':
                    self._prepare_swipe(request)
                elif request is not None:
                    request['_keyChannel'] = True
                    if request.get('action') != 'shortcut':
                        raise ValueError('Key mailbox only accepts shortcuts')
                    action = shortcut_action(request.get('text', ''))
                    if action == 'close_window':
                        identity = native_focus_identity()
                        request['_closeTarget'] = identity[:2]
                    if action not in ('close_window', 'desktop', 'start_menu', 'win_run', 'alt_tab', 'alt_shift_tab') and self._foreign_foreground():
                        self._reply(request, True, 'external')
                    elif self._wfmPending:
                        self._reply(request, False, 'busy')
                    else:
                        with self._requestLock:
                            if self._pendingGuiKey:
                                self._pendingGuiKey['_guiState'] = 'superseded'
                            request['_guiState'] = 'queued'
                            self._pendingGuiKey = request
                        wx.CallAfter(self._execute_key_on_gui, request)
            except FileNotFoundError:
                pass
            except Exception as error:
                self._trace_error('key.error', error)
                if request is not None and request.get('_slot'):
                    failure = b'0' + request['id'].encode('ascii')
                    page[80:154] = failure * 2
                elif request is not None:
                    request['_keyChannel'] = True
                    self._reply(request, False, 'rejected')
            if request is not None:
                burst_until = time.monotonic() + .16
            self._keyStop.wait(.005 if time.monotonic() < burst_until else .010)

    def _execute_key_on_gui(self, request):
        if self._closed:
            return
        with self._requestLock:
            if request.get('_guiState', 'queued') != 'queued':
                return
            request['_guiState'] = 'executing'
            if self._pendingGuiKey is request:
                self._pendingGuiKey = None
        if self._key_cancelled(request):
            self._reply(request, False, 'cancelled'); return
        if not -5 < time.time()-request['created'] < 3:
            self._reply(request, False, 'expired'); return
        try:
            if self._diagnosticEnabled:
                self._trace('context', 'before native shortcut; id=' + request['id'])
            self._execute(request)
        except Exception as error:
            self._trace_error('key.error', error, id=request['id'])
            self._reply(request, False)

    def _commands(self):
        if self._closed:
            return
        request = None
        try:
            request = self._read_request('winlator-command.json')
            if request is None:
                pass
            elif request.get('action') == 'diagnostic_policy':
                self._wake_diagnostics()
                self._reply(request, True)
            else:
                if self._diagnosticEnabled and request.get('action') != 'external_feedback':
                    self._trace_context('before ' + request.get('action',''), windows=True)
                self._execute(request)
        except FileNotFoundError:
            pass
        except Exception as error:
            self._trace_error('command.error', error)
            if request is not None:
                self._reply(request, False)
        self._commandTimer = wx.CallLater(15, self._commands)

    def _heartbeat(self):
        if self._closed:
            return
        try:
            root = USER32.FindWindowW('WFM-MainWnd', None)
            self._collect_launches(root)
            self._observe_launches()
            self._observe_foreground_busy()
            if foreground_is_orphaned(USER32.GetForegroundWindow()):
                restore = getattr(self, '_restore_launcher_if_orphaned', None)
                if restore:
                    restore(announce=False)
            else:
                self._launcherRecoveryAttempts = 0
                self._launcherLaunchPending = False
        except Exception as error:
            self._trace_error('process.monitor.error', error)
        if self._closed:
            return
        self._trace_context('heartbeat')
        synth = synthDriverHandler.getSynth()
        edit_prompt = None
        try:
            edit_prompt = active_editable_prompt()
        except Exception as error:
            self._trace_error('edit.prompt.error', error)
            edit_prompt = None
        if edit_prompt != getattr(self, '_lastEditPrompt', None):
            if getattr(self, '_diagnosticEnabled', False):
                self._trace('edit.prompt', json.dumps(edit_prompt))
            self._lastEditPrompt = edit_prompt
        state = {'version': 1, 'pid': os.getpid(), 'heartbeat': int(time.time()), 'state': 'ready',
                 'synth': synth.name if synth else 'silence', 'commandProtocol': 1, 'keyProtocol': 1, 'session': self._session}
        if edit_prompt:
            state['editPrompt'] = edit_prompt
        self._write('winlator-status.json', state)
        self._timer = wx.CallLater(1500, self._heartbeat)

    def terminate(self):
        self._closed = True
        self._gameObservation = None
        self._rowWake.set()
        if self._rowThread is not None:
            self._rowThread.join(timeout=.2)
        if self._nativeHookTimer:
            self._nativeHookTimer.Stop()
        if self._nativeHookReceiver:
            self._nativeHookReceiver.close()
        for key in list(self._launchWatch):
            self._finish_launch_watch(key, 'nvda-stopped')
        self._clear_busy_watch()
        self._keyStop.set()
        self._diagnosticStop.set()
        diagnostics = self._diagnosticThread
        if diagnostics is not None:
            diagnostics.join(timeout=1)
        if hasattr(self, "_keyThread"):
            self._keyThread.join(timeout=1)
        self._touchMenu.close()
        try:
            os.remove(os.path.join(self._config,'winlator-reply.json'))
        except OSError:
            pass
        for name in ('winlator-key-status.json', 'winlator-key-command.json', 'winlator-key-reply.json'):
            try:
                os.remove(os.path.join(self._config, name))
            except OSError:
                pass
        if self._timer:
            self._timer.Stop()
        if self._commandTimer:
            self._commandTimer.Stop()
        if self._feedbackTimer:
            self._feedbackTimer.Stop()
        pre_speech.unregister(self._spoke)
        self._close_fault_log()
        try:
            os.remove(os.path.join(self._config, 'winlator-diagnostics.json'))
            os.remove(self._path)
        except OSError:
            pass
        if getattr(self, '_safeQuery', None) is not None:
            try:
                self._safeQuery.shutdown(wait=False)
            except Exception:
                pass
        super().terminate()
