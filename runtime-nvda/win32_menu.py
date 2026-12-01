#!/usr/bin/env python3
# SPDX-License-Identifier: MIT
"""Win32 Menu detection, state reading, Vietnamese speech formatting, and safe navigation.

Implements:
- 2.1: Real menu context detection via GetGUIThreadInfo (GUI_INMENUMODE,
  GUI_POPUPMENUMODE, GUI_SYSTEMMENUMODE), GetMenuBarInfo (OBJID_MENU),
  MN_GETHMENU on #32768 popup windows, and GetMenu(hwnd), with owner/foreground
  verification.
- 2.2: Full menu item state reading via GetMenuItemInfoW with fallback to
  GetMenuState / GetMenuStringW and optional MSAA fallback for MFT_OWNERDRAW
  menus (never guessing names when no data exists).
- 2.3: Safe menu navigation (up, down, left, right, enter, escape, home, end,
  context_menu) with pre- and post-action context verification and no blind
  key repeats.
"""
from __future__ import annotations

import ctypes
from dataclasses import dataclass
import re
from typing import Any, Dict, List, Optional, Tuple

from win32_xproc import ERROR_TIMEOUT, SMTO_ABORTIFHUNG, Win32API, _decode_utf16_z
from winlator_safe_query import Win32ControlInfo


# ---------------------------------------------------------------------------
# Win32 Menu & GUI Thread Constants
# ---------------------------------------------------------------------------

GUI_CARETBLINKING = 0x00000001
GUI_INMOVESIZE = 0x00000002
GUI_INMENUMODE = 0x00000004
GUI_SYSTEMMENUMODE = 0x00000008
GUI_POPUPMENUMODE = 0x00000010

OBJID_MENU = -3  # 0xFFFFFFFD
OBJID_SYSMENU = -1  # 0xFFFFFFFF

MN_GETHMENU = 0x01E1
WM_CONTEXTMENU = 0x007B
GA_ROOT = 2

# GetMenuItemInfoW masks, types, and states
MIIM_STATE = 0x00000001
MIIM_ID = 0x00000002
MIIM_SUBMENU = 0x00000004
MIIM_STRING = 0x00000040
MIIM_FTYPE = 0x00000100
MENU_ITEM_MASK = MIIM_STRING | MIIM_STATE | MIIM_SUBMENU | MIIM_FTYPE | MIIM_ID

MFT_STRING = 0x00000000
MFT_OWNERDRAW = 0x00000100
MFT_RADIOCHECK = 0x00000200
MFT_SEPARATOR = 0x00000800

MFS_ENABLED = 0x00000000
MFS_DISABLED = 0x00000003
MFS_GRAYED = 0x00000003
MFS_CHECKED = 0x00000008
MFS_HILITE = 0x00000080

# GetMenuState / GetMenuStringW flags
MF_BYPOSITION = 0x00000400
MF_GRAYED = 0x00000001
MF_DISABLED = 0x00000002
MF_CHECKED = 0x00000008
MF_POPUP = 0x00000010
MF_HILITE = 0x00000080
MF_OWNERDRAW = 0x00000100
MF_SEPARATOR = 0x00000800

# Keyboard / Virtual Key codes
KEYEVENTF_KEYUP = 0x0002
VK_RETURN = 0x0D
VK_SHIFT = 0x10
VK_ESCAPE = 0x1B
VK_END = 0x23
VK_HOME = 0x24
VK_LEFT = 0x25
VK_UP = 0x26
VK_RIGHT = 0x27
VK_DOWN = 0x28
VK_F10 = 0x79

ACTION_TO_VK: Dict[str, int] = {
    "up": VK_UP,
    "down": VK_DOWN,
    "left": VK_LEFT,
    "right": VK_RIGHT,
    "enter": VK_RETURN,
    "escape": VK_ESCAPE,
    "home": VK_HOME,
    "end": VK_END,
}

DEFAULT_MAX_CHARS = 512


# ---------------------------------------------------------------------------
# Win32 Structures
# ---------------------------------------------------------------------------

class RECT(ctypes.Structure):
    _fields_ = [
        ("left", ctypes.c_int32),
        ("top", ctypes.c_int32),
        ("right", ctypes.c_int32),
        ("bottom", ctypes.c_int32),
    ]


class GUITHREADINFO(ctypes.Structure):
    _fields_ = [
        ("cbSize", ctypes.c_uint32),
        ("flags", ctypes.c_uint32),
        ("hwndActive", ctypes.c_size_t),
        ("hwndFocus", ctypes.c_size_t),
        ("hwndCapture", ctypes.c_size_t),
        ("hwndMenuOwner", ctypes.c_size_t),
        ("hwndMoveSize", ctypes.c_size_t),
        ("hwndCaret", ctypes.c_size_t),
        ("rcCaret", RECT),
    ]


class MENUBARINFO(ctypes.Structure):
    _fields_ = [
        ("cbSize", ctypes.c_uint32),
        ("rcBar", RECT),
        ("hMenu", ctypes.c_size_t),
        ("hwndMenu", ctypes.c_size_t),
        ("fBarFocused_fFocused", ctypes.c_uint32),
    ]


class MENUITEMINFOW(ctypes.Structure):
    _fields_ = [
        ("cbSize", ctypes.c_uint32),
        ("fMask", ctypes.c_uint32),
        ("fType", ctypes.c_uint32),
        ("fState", ctypes.c_uint32),
        ("wID", ctypes.c_uint32),
        ("hSubMenu", ctypes.c_size_t),
        ("hbmpChecked", ctypes.c_size_t),
        ("hbmpUnchecked", ctypes.c_size_t),
        ("dwItemData", ctypes.c_size_t),
        ("dwTypeData", ctypes.c_size_t),
        ("cch", ctypes.c_uint32),
        ("hbmpItem", ctypes.c_size_t),
    ]


# ---------------------------------------------------------------------------
# Data Models
# ---------------------------------------------------------------------------

@dataclass(frozen=True)
class MenuContext:
    """Verified Win32 menu context for the active foreground window."""

    active: bool
    kind: str  # "popup", "menubar", "sysmenu", "none"
    hmenu: int = 0
    owner_hwnd: int = 0
    menu_hwnd: int = 0
    flags: int = 0
    verified: bool = False


@dataclass(frozen=True)
class MenuNavigationResult:
    """Outcome of a menu navigation action with before/after context."""

    ok: bool
    action: str
    reason: str
    before: Optional[MenuContext] = None
    after: Optional[MenuContext] = None
    menu_info: Optional[Win32ControlInfo] = None


# ---------------------------------------------------------------------------
# Low-level Win32 Helpers
# ---------------------------------------------------------------------------

def _resolve_user32(user32: Any) -> Any:
    if user32 is not None:
        return user32
    return Win32API().user32


def _send_message_timeout(
    user32: Any,
    hwnd: int,
    msg: int,
    wparam: int = 0,
    lparam: int = 0,
    timeout_ms: int = 2000,
) -> int:
    result = ctypes.c_size_t(0)
    ok = user32.SendMessageTimeoutW(
        hwnd,
        msg,
        wparam,
        lparam,
        SMTO_ABORTIFHUNG,
        timeout_ms,
        ctypes.byref(result),
    )
    if not ok:
        return 0
    return int(result.value)


def _strip_accelerator(text: str) -> str:
    return re.sub(r"&(.)", r"\1", text).strip()


def _split_menu_text(raw: str) -> Tuple[str, Optional[str]]:
    """Split menu caption and accelerator shortcut (after '\\t')."""
    if not raw:
        return "", None
    if "\t" in raw:
        label_part, shortcut_part = raw.split("\t", 1)
        return _strip_accelerator(label_part), (shortcut_part.strip() or None)
    return _strip_accelerator(raw), None


def _is_same_window_or_owner(user32: Any, candidate_hwnd: int, target_hwnd: int) -> bool:
    if not candidate_hwnd or not target_hwnd:
        return False
    if candidate_hwnd == target_hwnd:
        return True
    if hasattr(user32, "GetAncestor"):
        root_cand = int(user32.GetAncestor(candidate_hwnd, GA_ROOT) or 0)
        root_targ = int(user32.GetAncestor(target_hwnd, GA_ROOT) or 0)
        if root_cand and root_targ and root_cand == root_targ:
            return True
    return False


# ---------------------------------------------------------------------------
# 2.1: Menu Context Detection
# ---------------------------------------------------------------------------

def detect_menu_context(
    user32: Any = None,
    *,
    hwnd: Optional[int] = None,
    timeout_ms: int = 2000,
) -> MenuContext:
    """Detect and verify the currently active Win32 menu context.

    Checks GetGUIThreadInfo (GUI_INMENUMODE, GUI_POPUPMENUMODE, GUI_SYSTEMMENUMODE),
    #32768 popup window + MN_GETHMENU, GetMenuBarInfo (OBJID_MENU), and GetMenu(hwnd).
    """
    u32 = _resolve_user32(user32)
    fg_hwnd = int(hwnd) if hwnd is not None else int(u32.GetForegroundWindow() or 0)
    if not fg_hwnd or not u32.IsWindow(fg_hwnd):
        return MenuContext(active=False, kind="none", verified=False)

    tid = 0
    if hasattr(u32, "GetWindowThreadProcessId"):
        tid = int(u32.GetWindowThreadProcessId(fg_hwnd, None) or 0)

    gui = GUITHREADINFO()
    gui.cbSize = ctypes.sizeof(GUITHREADINFO)
    gui_ok = bool(u32.GetGUIThreadInfo(tid, ctypes.byref(gui)))
    flags = int(gui.flags) if gui_ok else 0

    in_menu = bool(flags & (GUI_INMENUMODE | GUI_POPUPMENUMODE | GUI_SYSTEMMENUMODE))
    if not in_menu:
        return MenuContext(
            active=False,
            kind="none",
            owner_hwnd=fg_hwnd,
            flags=flags,
            verified=True,
        )

    # Verify menu owner belongs to the foreground window
    menu_owner = int(gui.hwndMenuOwner or 0)
    if menu_owner and not _is_same_window_or_owner(u32, menu_owner, fg_hwnd):
        return MenuContext(
            active=False,
            kind="none",
            owner_hwnd=menu_owner,
            flags=flags,
            verified=False,
        )

    effective_owner = menu_owner or fg_hwnd

    # Determine kind
    if flags & GUI_SYSTEMMENUMODE:
        kind = "sysmenu"
    elif flags & GUI_POPUPMENUMODE:
        kind = "popup"
    else:
        kind = "menubar"

    # 1. Try #32768 popup menu window -> MN_GETHMENU
    popup_hwnd = 0
    hmenu = 0
    if hasattr(u32, "FindWindowW"):
        popup_hwnd = int(u32.FindWindowW("#32768", None) or 0)
    if popup_hwnd and u32.IsWindow(popup_hwnd):
        hmenu = _send_message_timeout(
            u32, popup_hwnd, MN_GETHMENU, 0, 0, timeout_ms=timeout_ms
        )
        if hmenu and kind == "menubar":
            kind = "popup"

    # 2. Try GetMenuBarInfo (OBJID_MENU / OBJID_SYSMENU)
    if not hmenu and hasattr(u32, "GetMenuBarInfo"):
        mbi = MENUBARINFO()
        mbi.cbSize = ctypes.sizeof(MENUBARINFO)
        obj_id = OBJID_SYSMENU if kind == "sysmenu" else OBJID_MENU
        if u32.GetMenuBarInfo(effective_owner, obj_id, 0, ctypes.byref(mbi)):
            if mbi.hMenu:
                hmenu = int(mbi.hMenu)
            if mbi.hwndMenu and not popup_hwnd:
                popup_hwnd = int(mbi.hwndMenu)

    # 3. Fallback to GetMenu(effective_owner)
    if not hmenu and kind == "menubar" and hasattr(u32, "GetMenu"):
        hmenu = int(u32.GetMenu(effective_owner) or 0)

    if not hmenu:
        return MenuContext(
            active=False,
            kind="none",
            owner_hwnd=effective_owner,
            menu_hwnd=popup_hwnd,
            flags=flags,
            verified=False,
        )

    return MenuContext(
        active=True,
        kind=kind,
        hmenu=hmenu,
        owner_hwnd=effective_owner,
        menu_hwnd=popup_hwnd,
        flags=flags,
        verified=True,
    )


# ---------------------------------------------------------------------------
# 2.2: Menu Item Reading & Vietnamese Speech Formatting
# ---------------------------------------------------------------------------

def _read_item_via_menuiteminfo(
    u32: Any, hmenu: int, idx: int, max_chars: int = DEFAULT_MAX_CHARS
) -> Optional[Tuple[str, int, int, int]]:
    """Return (raw_text, fType, fState, hSubMenu) via GetMenuItemInfoW, or None."""
    if not hasattr(u32, "GetMenuItemInfoW"):
        return None

    mii = MENUITEMINFOW()
    mii.cbSize = ctypes.sizeof(MENUITEMINFOW)
    mii.fMask = MENU_ITEM_MASK
    mii.dwTypeData = 0
    mii.cch = 0

    if not u32.GetMenuItemInfoW(hmenu, idx, True, ctypes.byref(mii)):
        return None

    f_type = int(mii.fType)
    f_state = int(mii.fState)
    h_sub = int(mii.hSubMenu)
    cch = int(mii.cch)

    raw_text = ""
    if cch > 0 and not (f_type & MFT_SEPARATOR):
        cap = min(cch + 1, max_chars)
        buf = (ctypes.c_uint16 * cap)()
        mii2 = MENUITEMINFOW()
        mii2.cbSize = ctypes.sizeof(MENUITEMINFOW)
        mii2.fMask = MIIM_STRING
        mii2.dwTypeData = ctypes.addressof(buf)
        mii2.cch = cap
        if u32.GetMenuItemInfoW(hmenu, idx, True, ctypes.byref(mii2)):
            raw_text = _decode_utf16_z(bytes(buf))

    return raw_text, f_type, f_state, h_sub


def _read_item_via_fallback(
    u32: Any, hmenu: int, idx: int, max_chars: int = DEFAULT_MAX_CHARS
) -> Optional[Tuple[str, int, int, int]]:
    """Fallback using GetMenuState + GetMenuStringW."""
    if not hasattr(u32, "GetMenuState"):
        return None
    state_flags = int(u32.GetMenuState(hmenu, idx, MF_BYPOSITION))
    if state_flags == -1 or state_flags == 0xFFFFFFFF:
        return None

    f_type = 0
    if state_flags & MF_SEPARATOR:
        f_type |= MFT_SEPARATOR
    if state_flags & MF_OWNERDRAW:
        f_type |= MFT_OWNERDRAW

    f_state = 0
    if state_flags & MF_HILITE:
        f_state |= MFS_HILITE
    if state_flags & MF_CHECKED:
        f_state |= MFS_CHECKED
    if state_flags & (MF_DISABLED | MF_GRAYED):
        f_state |= MFS_DISABLED

    h_sub = 1 if (state_flags & MF_POPUP) else 0
    if not h_sub and hasattr(u32, "GetSubMenu"):
        h_sub = int(u32.GetSubMenu(hmenu, idx) or 0)

    raw_text = ""
    if not (f_type & MFT_SEPARATOR) and hasattr(u32, "GetMenuStringW"):
        buf = (ctypes.c_uint16 * max_chars)()
        copied = int(u32.GetMenuStringW(hmenu, idx, ctypes.addressof(buf), max_chars, MF_BYPOSITION) or 0)
        if copied > 0:
            raw_text = _decode_utf16_z(bytes(buf))[:copied]

    return raw_text, f_type, f_state, h_sub


def _extract_msaa_name_and_shortcut(msaa_fallback: Any) -> Tuple[str, Optional[str]]:
    if not msaa_fallback:
        return "", None
    if isinstance(msaa_fallback, dict):
        raw_name = str(msaa_fallback.get("name", "") or "")
        shortcut = msaa_fallback.get("shortcut")
        name, parsed_sc = _split_menu_text(raw_name)
        return name, (str(shortcut) if shortcut else parsed_sc)
    raw_name = str(getattr(msaa_fallback, "name", "") or "")
    shortcut = getattr(msaa_fallback, "shortcut", None)
    name, parsed_sc = _split_menu_text(raw_name)
    return name, (str(shortcut) if shortcut else parsed_sc)


def read_active_menu(
    msaa_fallback: Any = None,
    user32: Any = None,
    *,
    hwnd: Optional[int] = None,
    timeout_ms: int = 2000,
) -> Optional[Win32ControlInfo]:
    """Read the currently highlighted item in the active Win32 menu."""
    u32 = _resolve_user32(user32)
    ctx = detect_menu_context(u32, hwnd=hwnd, timeout_ms=timeout_ms)
    if not ctx.active or not ctx.verified or not ctx.hmenu:
        return None

    total = int(u32.GetMenuItemCount(ctx.hmenu))
    if total <= 0:
        return Win32ControlInfo(
            name="",
            role="menu",
            states=["empty", f"kind:{ctx.kind}"],
            parent_hwnd=ctx.owner_hwnd,
            child_count=0,
            focusable=True,
            actionable=False,
            source="win32",
        )

    # Find highlighted item (or recurse into open submenu if needed)
    highlighted_idx = -1
    highlighted_data: Optional[Tuple[str, int, int, int]] = None

    for idx in range(total):
        data = _read_item_via_menuiteminfo(u32, ctx.hmenu, idx)
        if data is None:
            data = _read_item_via_fallback(u32, ctx.hmenu, idx)
        if data is None:
            continue
        _, _, f_state, _ = data
        if f_state & MFS_HILITE:
            highlighted_idx = idx
            highlighted_data = data
            break

    if highlighted_idx < 0 or highlighted_data is None:
        return Win32ControlInfo(
            name="",
            role="menu",
            states=["no_selection", f"kind:{ctx.kind}"],
            position=(0, total),
            parent_hwnd=ctx.owner_hwnd,
            child_count=total,
            focusable=True,
            actionable=True,
            source="win32",
        )

    raw_text, f_type, f_state, h_sub = highlighted_data
    is_separator = bool(f_type & MFT_SEPARATOR)
    is_owner_draw = bool(f_type & MFT_OWNERDRAW)

    if is_separator:
        return Win32ControlInfo(
            name="",
            role="separator",
            value=None,
            states=["separator", "highlighted", f"kind:{ctx.kind}"],
            position=(highlighted_idx + 1, total),
            parent_hwnd=ctx.owner_hwnd,
            child_count=total,
            focusable=True,
            actionable=False,
            source="win32",
        )

    name, shortcut = _split_menu_text(raw_text)
    source = "win32"

    # For owner-drawn menus without Win32 text, use MSAA fallback if provided;
    # NEVER guess or fabricate a name when no data is available.
    if not name and is_owner_draw and msaa_fallback is not None:
        msaa_name, msaa_shortcut = _extract_msaa_name_and_shortcut(msaa_fallback)
        if msaa_name:
            name = msaa_name
            source = "msaa"
        if not shortcut and msaa_shortcut:
            shortcut = msaa_shortcut

    states: List[str] = ["highlighted"]
    if f_state & MFS_CHECKED:
        states.append("checked")
    if f_state & MFS_DISABLED:
        states.append("disabled")
    if h_sub != 0:
        states.append("submenu")
    if is_owner_draw:
        states.append("ownerdraw")
    states.append(f"kind:{ctx.kind}")

    return Win32ControlInfo(
        name=name,
        role="menuitem",
        value=shortcut,
        states=states,
        position=(highlighted_idx + 1, total),
        parent_hwnd=ctx.owner_hwnd,
        child_count=total,
        focusable=True,
        actionable=not bool(f_state & MFS_DISABLED),
        source=source,
    )


def format_menu_speech(menu_info: Optional[Win32ControlInfo]) -> str:
    """Format a menu Win32ControlInfo into concise, clear Vietnamese speech."""
    if menu_info is None:
        return ""

    states = set(menu_info.states)
    pos = menu_info.position
    pos_tuple = (
        (int(pos["index"]), int(pos["total"]))
        if isinstance(pos, dict)
        else (tuple(pos) if isinstance(pos, (tuple, list)) and len(pos) == 2 else None)
    )

    if "empty" in states:
        return "Trình đơn trống."

    if menu_info.role == "menu" or "no_selection" in states:
        return f"Trình đơn, {menu_info.child_count} mục."

    if menu_info.role == "separator" or "separator" in states:
        pos_str = f", mục {pos_tuple[0]}/{pos_tuple[1]}" if pos_tuple else ""
        return f"Đường phân cách{pos_str}."

    if menu_info.name:
        title = menu_info.name
    elif "ownerdraw" in states:
        title = "Mục tự vẽ không rõ tên"
    else:
        title = "Mục không tên"

    parts: List[str] = [title]
    if menu_info.value:
        parts.append(menu_info.value)
    if "checked" in states:
        parts.append("đã đánh dấu")
    if "submenu" in states:
        parts.append("có trình đơn con")
    if "disabled" in states:
        parts.append("không khả dụng")
    if pos_tuple and pos_tuple[1] > 0:
        parts.append(f"mục {pos_tuple[0]}/{pos_tuple[1]}")

    return ", ".join(parts) + "."


# ---------------------------------------------------------------------------
# 2.3: Safe Menu Navigation
# ---------------------------------------------------------------------------

def _send_vk_once(u32: Any, vk: int) -> None:
    u32.keybd_event(vk, 0, 0, 0)
    u32.keybd_event(vk, 0, KEYEVENTF_KEYUP, 0)


def _send_shift_f10_once(u32: Any) -> None:
    u32.keybd_event(VK_SHIFT, 0, 0, 0)
    u32.keybd_event(VK_F10, 0, 0, 0)
    u32.keybd_event(VK_F10, 0, KEYEVENTF_KEYUP, 0)
    u32.keybd_event(VK_SHIFT, 0, KEYEVENTF_KEYUP, 0)


def navigate_menu(
    action: str,
    user32: Any = None,
    *,
    hwnd: Optional[int] = None,
    msaa_fallback: Any = None,
    timeout_ms: int = 2000,
) -> MenuNavigationResult:
    """Safely navigate an active Win32 menu or open a context menu.

    Verifies menu context before and after sending a single keystroke/message,
    never repeating keys when no result occurs or when the menu closes.
    """
    act = (action or "").strip().lower()
    u32 = _resolve_user32(user32)

    if act == "context_menu":
        target_hwnd = int(hwnd) if hwnd is not None else int(u32.GetForegroundWindow() or 0)
        if not target_hwnd or not u32.IsWindow(target_hwnd):
            return MenuNavigationResult(
                ok=False, action=act, reason="invalid_target_window"
            )
        before = detect_menu_context(u32, hwnd=target_hwnd, timeout_ms=timeout_ms)
        handled = _send_message_timeout(
            u32, target_hwnd, WM_CONTEXTMENU, target_hwnd, 0xFFFFFFFF, timeout_ms=timeout_ms
        )
        after = detect_menu_context(u32, hwnd=target_hwnd, timeout_ms=timeout_ms)
        if not after.active and not handled and hasattr(u32, "keybd_event"):
            _send_shift_f10_once(u32)
            after = detect_menu_context(u32, hwnd=target_hwnd, timeout_ms=timeout_ms)

        if not after.active:
            return MenuNavigationResult(
                ok=False,
                action=act,
                reason="context_menu_not_opened",
                before=before,
                after=after,
            )
        info = read_active_menu(
            msaa_fallback=msaa_fallback, user32=u32, hwnd=target_hwnd, timeout_ms=timeout_ms
        )
        return MenuNavigationResult(
            ok=True,
            action=act,
            reason="context_menu_opened",
            before=before,
            after=after,
            menu_info=info,
        )

    if act not in ACTION_TO_VK:
        raise ValueError(f"Unsupported menu navigation action: {action!r}")

    before = detect_menu_context(u32, hwnd=hwnd, timeout_ms=timeout_ms)
    if not before.active or not before.verified:
        reason = "owner_mismatch" if not before.verified else "menu_not_active"
        return MenuNavigationResult(ok=False, action=act, reason=reason, before=before)

    _send_vk_once(u32, ACTION_TO_VK[act])

    after = detect_menu_context(u32, hwnd=before.owner_hwnd, timeout_ms=timeout_ms)
    if act in ("escape", "enter"):
        if not after.active:
            return MenuNavigationResult(
                ok=True, action=act, reason="menu_closed", before=before, after=after
            )
        info = read_active_menu(
            msaa_fallback=msaa_fallback,
            user32=u32,
            hwnd=before.owner_hwnd,
            timeout_ms=timeout_ms,
        )
        return MenuNavigationResult(
            ok=True,
            action=act,
            reason="submenu_or_menu_active",
            before=before,
            after=after,
            menu_info=info,
        )

    if not after.active or not after.verified:
        return MenuNavigationResult(
            ok=False,
            action=act,
            reason="menu_closed_unexpectedly",
            before=before,
            after=after,
        )

    info = read_active_menu(
        msaa_fallback=msaa_fallback,
        user32=u32,
        hwnd=before.owner_hwnd,
        timeout_ms=timeout_ms,
    )
    return MenuNavigationResult(
        ok=True,
        action=act,
        reason="navigated",
        before=before,
        after=after,
        menu_info=info,
    )
