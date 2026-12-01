#!/usr/bin/env python3
# SPDX-License-Identifier: MIT
"""Winlator Start Menu and Desktop controllers (native detection + real-folder fallback).

Implements:
- 5.1/5.5: Real Windows/Wine folder resolution via SHGetFolderPathW
  (CSIDL_STARTMENU, CSIDL_COMMON_STARTMENU, CSIDL_DESKTOPDIRECTORY,
  CSIDL_COMMON_DESKTOPDIRECTORY, CSIDL_PERSONAL) with environment variable
  fallbacks (APPDATA, PROGRAMDATA, USERPROFILE) — never hardcoding usernames.
- 5.2: StartMenuController with detect_native_start_menu, fallback Start Menu
  (real Start Menu folders + system items), nested folder navigation (up, down,
  enter, left, escape), ShellExecuteExW launching (preserving .lnk args/cwd),
  and previous foreground HWND restoration on close.
- 5.3: DesktopController with detect_native_desktop (Progman/WorkerW ->
  SHELLDLL_DefView -> SysListView32), fallback Desktop (user & common desktop
  items, Computer/logical drives via GetLogicalDrives, Downloads), and
  up/down/enter/context_menu/escape navigation with previous HWND preservation.
"""
from __future__ import annotations

import ctypes
from dataclasses import dataclass, field
import os
from pathlib import Path
from typing import Any, Callable, Dict, List, Mapping, Optional, Tuple

from win32_xproc import Win32API, _decode_utf16_z


# ---------------------------------------------------------------------------
# Win32 Shell Constants & Structures
# ---------------------------------------------------------------------------

CSIDL_PERSONAL = 0x0005
CSIDL_STARTMENU = 0x000B
CSIDL_DESKTOPDIRECTORY = 0x0010
CSIDL_COMMON_STARTMENU = 0x0016
CSIDL_COMMON_DESKTOPDIRECTORY = 0x0019

SHGFP_TYPE_CURRENT = 0
SW_SHOWNORMAL = 1
SEE_MASK_FLAG_NO_UI = 0x00000400

MAX_PATH = 260


class SHELLEXECUTEINFOW(ctypes.Structure):
    _fields_ = [
        ("cbSize", ctypes.c_uint32),
        ("fMask", ctypes.c_uint32),
        ("hwnd", ctypes.c_size_t),
        ("lpVerb", ctypes.c_wchar_p),
        ("lpFile", ctypes.c_wchar_p),
        ("lpParameters", ctypes.c_wchar_p),
        ("lpDirectory", ctypes.c_wchar_p),
        ("nShow", ctypes.c_int32),
        ("hInstApp", ctypes.c_size_t),
        ("lpIDList", ctypes.c_size_t),
        ("lpClass", ctypes.c_wchar_p),
        ("hkeyClass", ctypes.c_size_t),
        ("dwHotKey", ctypes.c_uint32),
        ("hIcon_or_hMonitor", ctypes.c_size_t),
        ("hProcess", ctypes.c_size_t),
    ]


# ---------------------------------------------------------------------------
# Data Models
# ---------------------------------------------------------------------------

@dataclass(frozen=True)
class ShellItem:
    """An item in the Start Menu or Desktop fallback."""

    name: str
    kind: str  # "folder", "shortcut", "file", "drive", "system"
    path: Optional[str] = None
    action_id: Optional[str] = None
    is_folder: bool = False


@dataclass(frozen=True)
class ShellActionResult:
    """Outcome of a StartMenuController / DesktopController operation."""

    ok: bool
    action: str
    reason: str
    current_item: Optional[ShellItem] = None
    position: Optional[Tuple[int, int]] = None
    speech: str = ""
    context_actions: Tuple[str, ...] = ()


# ---------------------------------------------------------------------------
# 5.1 / 5.5: Real System Folder & Drive Resolution
# ---------------------------------------------------------------------------

def _resolve_shell32(shell32: Any) -> Any:
    if shell32 is not None:
        return shell32
    windll = getattr(ctypes, "windll", None)
    return getattr(windll, "shell32", None) if windll is not None else None


def resolve_csidl_folder(
    csidl: int,
    *,
    shell32: Any = None,
    env: Optional[Mapping[str, str]] = None,
) -> Optional[str]:
    """Resolve a Windows CSIDL folder via SHGetFolderPathW with env-var fallback."""
    sh32 = _resolve_shell32(shell32)
    if sh32 is not None and hasattr(sh32, "SHGetFolderPathW"):
        buf = (ctypes.c_uint16 * MAX_PATH)()
        hr = int(sh32.SHGetFolderPathW(0, csidl, 0, SHGFP_TYPE_CURRENT, ctypes.addressof(buf)))
        if hr == 0:
            path = _decode_utf16_z(bytes(buf)).strip()
            if path:
                return path

    environ = env if env is not None else os.environ
    appdata = environ.get("APPDATA", "").strip()
    programdata = environ.get("PROGRAMDATA", "").strip()
    userprofile = environ.get("USERPROFILE", "").strip()
    public_dir = environ.get("PUBLIC", "").strip()

    if csidl == CSIDL_STARTMENU and appdata:
        return os.path.join(appdata, "Microsoft", "Windows", "Start Menu")
    if csidl == CSIDL_COMMON_STARTMENU and programdata:
        return os.path.join(programdata, "Microsoft", "Windows", "Start Menu")
    if csidl == CSIDL_DESKTOPDIRECTORY and userprofile:
        return os.path.join(userprofile, "Desktop")
    if csidl == CSIDL_COMMON_DESKTOPDIRECTORY:
        if public_dir:
            return os.path.join(public_dir, "Desktop")
        if programdata:
            return os.path.join(programdata, "Desktop")
    if csidl == CSIDL_PERSONAL and userprofile:
        return os.path.join(userprofile, "Documents")

    return None


def get_logical_drives(*, kernel32: Any = None) -> List[str]:
    """Return available logical drive roots (e.g. ['C:\\\\', 'D:\\\\'])."""
    k32 = kernel32
    if k32 is None:
        windll = getattr(ctypes, "windll", None)
        k32 = getattr(windll, "kernel32", None) if windll is not None else None
    if k32 is None or not hasattr(k32, "GetLogicalDrives"):
        return []
    mask = int(k32.GetLogicalDrives() or 0)
    drives: List[str] = []
    for idx in range(26):
        if mask & (1 << idx):
            letter = chr(ord("A") + idx)
            drives.append(f"{letter}:\\")
    return drives


def launch_shell_item(
    path: str,
    *,
    hwnd: int = 0,
    shell32: Any = None,
) -> bool:
    """Launch a file, folder, or .lnk shortcut via ShellExecuteExW."""
    if not path:
        return False
    sh32 = _resolve_shell32(shell32)
    if sh32 is None or not hasattr(sh32, "ShellExecuteExW"):
        return False

    sei = SHELLEXECUTEINFOW()
    sei.cbSize = ctypes.sizeof(SHELLEXECUTEINFOW)
    sei.fMask = SEE_MASK_FLAG_NO_UI
    sei.hwnd = int(hwnd)
    sei.lpVerb = "open"
    sei.lpFile = str(path)
    sei.lpParameters = None
    sei.lpDirectory = None
    sei.nShow = SW_SHOWNORMAL
    return bool(sh32.ShellExecuteExW(ctypes.byref(sei)))


def _scan_directory_items(dir_path: str) -> List[ShellItem]:
    """Scan a real directory into sorted ShellItem entries (folders first)."""
    p = Path(dir_path)
    if not p.is_dir():
        return []
    folders: List[ShellItem] = []
    files: List[ShellItem] = []
    try:
        entries = sorted(p.iterdir(), key=lambda e: e.name.lower())
    except OSError:
        return []

    for entry in entries:
        if entry.name.startswith(".") or entry.name.lower() == "desktop.ini":
            continue
        if entry.is_dir():
            folders.append(
                ShellItem(name=entry.name, kind="folder", path=str(entry), is_folder=True)
            )
        else:
            is_lnk = entry.suffix.lower() == ".lnk"
            display = entry.stem if is_lnk else entry.name
            files.append(
                ShellItem(
                    name=display,
                    kind="shortcut" if is_lnk else "file",
                    path=str(entry),
                    is_folder=False,
                )
            )
    return folders + files


def _restore_foreground(user32: Any, previous_hwnd: int) -> None:
    if user32 is None or not previous_hwnd:
        return
    if hasattr(user32, "IsWindow") and not user32.IsWindow(previous_hwnd):
        return
    if hasattr(user32, "SetForegroundWindow"):
        user32.SetForegroundWindow(previous_hwnd)


# ---------------------------------------------------------------------------
# 5.2: Native Detection & StartMenuController
# ---------------------------------------------------------------------------

def detect_native_start_menu(user32: Any = None) -> Optional[int]:
    """Return HWND if Wine has a visible, controllable native Start Menu, else None."""
    u32 = user32 or Win32API().user32
    if not hasattr(u32, "FindWindowW"):
        return None
    for cls in ("DV2ControlHost", "LauncherTipWnd"):
        hwnd = int(u32.FindWindowW(cls, None) or 0)
        if hwnd and u32.IsWindow(hwnd):
            if not hasattr(u32, "IsWindowVisible") or u32.IsWindowVisible(hwnd):
                return hwnd
    return None


SYSTEM_START_ITEMS: Tuple[ShellItem, ...] = (
    ShellItem(name="Trình quản lý tệp WFM", kind="system", action_id="wfm"),
    ShellItem(name="Hộp thoại Run", kind="system", action_id="run_dialog"),
    ShellItem(name="Cài đặt NVDA", kind="system", action_id="nvda_settings"),
    ShellItem(name="Danh sách cửa sổ đang hoạt động", kind="system", action_id="active_windows"),
    ShellItem(name="Quay lại môi trường Windows", kind="system", action_id="return_windows"),
)


class StartMenuController:
    """Start Menu controller with native detection, real-folder fallback, and nested nav."""

    def __init__(
        self,
        *,
        user32: Any = None,
        shell32: Any = None,
        env: Optional[Mapping[str, str]] = None,
        system_action_cb: Optional[Callable[[str], bool]] = None,
    ) -> None:
        self._user32 = user32
        self._shell32 = shell32
        self._env = env
        self._system_action_cb = system_action_cb

        self.is_open: bool = False
        self.previous_hwnd: int = 0
        self.native_hwnd: Optional[int] = None
        self._stack: List[Tuple[List[ShellItem], int]] = []
        self._items: List[ShellItem] = []
        self._index: int = 0

    def _build_root_items(self) -> List[ShellItem]:
        items: List[ShellItem] = []
        seen_paths: set[str] = set()

        for csidl in (CSIDL_STARTMENU, CSIDL_COMMON_STARTMENU):
            folder = resolve_csidl_folder(csidl, shell32=self._shell32, env=self._env)
            if not folder:
                continue
            for scan_dir in (folder, os.path.join(folder, "Programs")):
                if scan_dir in seen_paths:
                    continue
                seen_paths.add(scan_dir)
                for it in _scan_directory_items(scan_dir):
                    if it.name.lower() == "programs" and it.is_folder:
                        continue
                    items.append(it)

        items.extend(SYSTEM_START_ITEMS)
        return items

    def open(self) -> ShellActionResult:
        u32 = self._user32
        if u32 is not None and hasattr(u32, "GetForegroundWindow"):
            self.previous_hwnd = int(u32.GetForegroundWindow() or 0)
        self.native_hwnd = detect_native_start_menu(u32) if u32 is not None else None
        self._stack.clear()
        self._items = self._build_root_items()
        self._index = 0
        self.is_open = True

        cur = self._items[0] if self._items else None
        pos = (1, len(self._items)) if self._items else (0, 0)
        speech = f"Start Menu, {cur.name}, mục 1/{len(self._items)}." if cur else "Start Menu trống."
        return ShellActionResult(
            ok=True, action="open", reason="opened", current_item=cur, position=pos, speech=speech
        )

    def close(self) -> ShellActionResult:
        self.is_open = False
        self._stack.clear()
        _restore_foreground(self._user32, self.previous_hwnd)
        return ShellActionResult(
            ok=True, action="close", reason="closed", speech="Đã đóng Start Menu."
        )

    def navigate(self, action: str) -> ShellActionResult:
        act = (action or "").strip().lower()
        if not self.is_open:
            return ShellActionResult(ok=False, action=act, reason="menu_not_open")

        if act in ("up", "down"):
            if not self._items:
                return ShellActionResult(ok=False, action=act, reason="empty_menu")
            if act == "down":
                self._index = min(self._index + 1, len(self._items) - 1)
            else:
                self._index = max(self._index - 1, 0)
            cur = self._items[self._index]
            pos = (self._index + 1, len(self._items))
            kind_lbl = ", thư mục" if cur.is_folder else ""
            return ShellActionResult(
                ok=True,
                action=act,
                reason="moved",
                current_item=cur,
                position=pos,
                speech=f"{cur.name}{kind_lbl}, mục {pos[0]}/{pos[1]}.",
            )

        if act == "enter":
            if not self._items:
                return ShellActionResult(ok=False, action=act, reason="empty_menu")
            cur = self._items[self._index]
            if cur.is_folder and cur.path:
                sub_items = _scan_directory_items(cur.path)
                self._stack.append((self._items, self._index))
                self._items = sub_items
                self._index = 0
                first = sub_items[0] if sub_items else None
                pos = (1, len(sub_items)) if sub_items else (0, 0)
                speech = (
                    f"{cur.name}, {first.name}, mục 1/{len(sub_items)}."
                    if first
                    else f"{cur.name}, thư mục trống."
                )
                return ShellActionResult(
                    ok=True,
                    action=act,
                    reason="entered_folder",
                    current_item=first,
                    position=pos,
                    speech=speech,
                )
            if cur.kind == "system" and cur.action_id:
                ok = bool(self._system_action_cb(cur.action_id)) if self._system_action_cb else True
                self.is_open = False
                return ShellActionResult(
                    ok=ok,
                    action=act,
                    reason="system_action" if ok else "system_action_failed",
                    current_item=cur,
                    speech=f"Mở {cur.name}.",
                )
            if cur.path:
                ok = launch_shell_item(cur.path, hwnd=self.previous_hwnd, shell32=self._shell32)
                if ok:
                    self.is_open = False
                return ShellActionResult(
                    ok=ok,
                    action=act,
                    reason="launched" if ok else "launch_failed",
                    current_item=cur,
                    speech=f"Đang mở {cur.name}." if ok else f"Không mở được {cur.name}.",
                )
            return ShellActionResult(ok=False, action=act, reason="no_action_target")

        if act in ("left", "escape"):
            if self._stack:
                parent_items, parent_idx = self._stack.pop()
                self._items = parent_items
                self._index = parent_idx
                cur = self._items[self._index]
                pos = (self._index + 1, len(self._items))
                return ShellActionResult(
                    ok=True,
                    action=act,
                    reason="parent_folder",
                    current_item=cur,
                    position=pos,
                    speech=f"Quay lại {cur.name}, mục {pos[0]}/{pos[1]}.",
                )
            return self.close()

        raise ValueError(f"Unsupported StartMenu action: {action!r}")


# ---------------------------------------------------------------------------
# 5.3: Native Detection & DesktopController
# ---------------------------------------------------------------------------

def detect_native_desktop(user32: Any = None) -> Optional[int]:
    """Return SysListView32 HWND if Wine has a controllable Desktop, else None."""
    u32 = user32 or Win32API().user32
    if not hasattr(u32, "FindWindowW") or not hasattr(u32, "FindWindowExW"):
        return None

    for root_cls in ("Progman", "WorkerW"):
        root = int(u32.FindWindowW(root_cls, None) or 0)
        if not root or not u32.IsWindow(root):
            continue
        def_view = int(u32.FindWindowExW(root, 0, "SHELLDLL_DefView", None) or 0)
        if not def_view:
            continue
        lv = int(u32.FindWindowExW(def_view, 0, "SysListView32", None) or 0)
        if lv and u32.IsWindow(lv):
            if not hasattr(u32, "IsWindowVisible") or u32.IsWindowVisible(lv):
                return lv
    return None


class DesktopController:
    """Desktop controller with native detection, real-folder/drives fallback, and nav."""

    def __init__(
        self,
        *,
        user32: Any = None,
        shell32: Any = None,
        kernel32: Any = None,
        env: Optional[Mapping[str, str]] = None,
    ) -> None:
        self._user32 = user32
        self._shell32 = shell32
        self._kernel32 = kernel32
        self._env = env

        self.is_open: bool = False
        self.previous_hwnd: int = 0
        self.native_hwnd: Optional[int] = None
        self._stack: List[Tuple[List[ShellItem], int]] = []
        self._items: List[ShellItem] = []
        self._index: int = 0

    def _build_root_items(self) -> List[ShellItem]:
        items: List[ShellItem] = []

        # Logical drives (Computer)
        for drv in get_logical_drives(kernel32=self._kernel32):
            items.append(
                ShellItem(name=f"Ổ đĩa {drv}", kind="drive", path=drv, is_folder=True)
            )

        # Downloads folder from USERPROFILE
        environ = self._env if self._env is not None else os.environ
        userprofile = environ.get("USERPROFILE", "").strip()
        if userprofile:
            dl_path = os.path.join(userprofile, "Downloads")
            if os.path.isdir(dl_path):
                items.append(
                    ShellItem(name="Downloads", kind="folder", path=dl_path, is_folder=True)
                )

        # User & Common Desktop folders
        seen_dirs: set[str] = set()
        for csidl in (CSIDL_DESKTOPDIRECTORY, CSIDL_COMMON_DESKTOPDIRECTORY):
            desk = resolve_csidl_folder(csidl, shell32=self._shell32, env=self._env)
            if not desk or desk in seen_dirs:
                continue
            seen_dirs.add(desk)
            items.extend(_scan_directory_items(desk))

        return items

    def open(self) -> ShellActionResult:
        u32 = self._user32
        if u32 is not None and hasattr(u32, "GetForegroundWindow"):
            self.previous_hwnd = int(u32.GetForegroundWindow() or 0)
        self.native_hwnd = detect_native_desktop(u32) if u32 is not None else None
        self._stack.clear()
        self._items = self._build_root_items()
        self._index = 0
        self.is_open = True

        cur = self._items[0] if self._items else None
        pos = (1, len(self._items)) if self._items else (0, 0)
        speech = f"Màn hình nền, {cur.name}, mục 1/{len(self._items)}." if cur else "Màn hình nền trống."
        return ShellActionResult(
            ok=True, action="open", reason="opened", current_item=cur, position=pos, speech=speech
        )

    def close(self) -> ShellActionResult:
        self.is_open = False
        self._stack.clear()
        _restore_foreground(self._user32, self.previous_hwnd)
        return ShellActionResult(
            ok=True, action="close", reason="closed", speech="Đã quay lại cửa sổ trước đó."
        )

    def navigate(self, action: str) -> ShellActionResult:
        act = (action or "").strip().lower()
        if not self.is_open:
            return ShellActionResult(ok=False, action=act, reason="desktop_not_open")

        if act in ("up", "down"):
            if not self._items:
                return ShellActionResult(ok=False, action=act, reason="empty_desktop")
            if act == "down":
                self._index = min(self._index + 1, len(self._items) - 1)
            else:
                self._index = max(self._index - 1, 0)
            cur = self._items[self._index]
            pos = (self._index + 1, len(self._items))
            return ShellActionResult(
                ok=True,
                action=act,
                reason="moved",
                current_item=cur,
                position=pos,
                speech=f"{cur.name}, mục {pos[0]}/{pos[1]}.",
            )

        if act == "enter":
            if not self._items:
                return ShellActionResult(ok=False, action=act, reason="empty_desktop")
            cur = self._items[self._index]
            if cur.is_folder and cur.path:
                sub = _scan_directory_items(cur.path)
                self._stack.append((self._items, self._index))
                self._items = sub
                self._index = 0
                first = sub[0] if sub else None
                pos = (1, len(sub)) if sub else (0, 0)
                return ShellActionResult(
                    ok=True,
                    action=act,
                    reason="entered_folder",
                    current_item=first,
                    position=pos,
                    speech=f"Mở {cur.name}.",
                )
            if cur.path:
                ok = launch_shell_item(cur.path, hwnd=self.previous_hwnd, shell32=self._shell32)
                if ok:
                    self.is_open = False
                return ShellActionResult(
                    ok=ok,
                    action=act,
                    reason="launched" if ok else "launch_failed",
                    current_item=cur,
                    speech=f"Đang mở {cur.name}." if ok else f"Không mở được {cur.name}.",
                )
            return ShellActionResult(ok=False, action=act, reason="no_action_target")

        if act == "context_menu":
            if not self._items:
                return ShellActionResult(ok=False, action=act, reason="empty_desktop")
            cur = self._items[self._index]
            actions = ("Mở", "Sao chép đường dẫn", "Thuộc tính")
            return ShellActionResult(
                ok=True,
                action=act,
                reason="context_menu_opened",
                current_item=cur,
                speech=f"Trình đơn ngữ cảnh cho {cur.name}.",
                context_actions=actions,
            )

        if act == "escape":
            if self._stack:
                parent_items, parent_idx = self._stack.pop()
                self._items = parent_items
                self._index = parent_idx
                cur = self._items[self._index]
                pos = (self._index + 1, len(self._items))
                return ShellActionResult(
                    ok=True,
                    action=act,
                    reason="parent_folder",
                    current_item=cur,
                    position=pos,
                    speech=f"Quay lại {cur.name}, mục {pos[0]}/{pos[1]}.",
                )
            return self.close()

        raise ValueError(f"Unsupported Desktop action: {action!r}")
