#!/usr/bin/env python3
# SPDX-License-Identifier: MIT
"""Unified Win32 Common Controls & Delphi/VCL control classifier, reader, and speech formatter.

Supports:
- Standard Win32 / ComCtl32 Common Controls:
  SysTabControl32, ToolbarWindow32, msctls_statusbar32, msctls_progress32,
  msctls_trackbar32, msctls_updown32, SysLink, ComboBoxEx32,
  SysDateTimePick32, SysHeader32, ScrollBar, Button (PushButton, CheckBox,
  RadioButton, GroupBox), Edit/RichEdit, ListBox/ComboBox, SysListView32,
  SysTreeView32.
- Delphi/VCL & TTnt Unicode variants:
  TButton, TBitBtn, TSpeedButton, TCheckBox, TRadioButton, TEdit, TMaskEdit,
  TMemo, TRichEdit, TListBox, TCheckListBox, TComboBox, TListView, TTreeView,
  TPageControl, TTabControl, TGroupBox, TStaticText, TTrackBar, TProgressBar,
  TStatusBar (and TTnt* equivalents).
"""
from __future__ import annotations

import ctypes
import re
from typing import Any, Dict, FrozenSet, List, Optional, Tuple

from win32_listview import format_listview_speech, read_listview_focus
from win32_treeview import format_treeview_speech, read_treeview_focus
from win32_xproc import (
    CrossProcessReader,
    ERROR_TIMEOUT,
    HDM_GETITEMW,
    RemoteMemoryGuard,
    SMTO_ABORTIFHUNG,
    TB_GETBUTTON,
    TB_GETBUTTONTEXTW,
    TCM_GETITEMW,
    Win32API,
    _decode_utf16_z,
)
from winlator_safe_query import MASKED_VALUE, Win32ControlInfo


# ---------------------------------------------------------------------------
# Win32 Window Styles & Control Messages
# ---------------------------------------------------------------------------

GWL_STYLE = -16
WS_DISABLED = 0x08000000

# Generic Window Messages
WM_GETTEXT = 0x000D
WM_GETTEXTLENGTH = 0x000E

# Button Styles & Messages
BS_TYPEMASK = 0x000F
BS_PUSHBUTTON = 0x0000
BS_DEFPUSHBUTTON = 0x0001
BS_CHECKBOX = 0x0002
BS_AUTOCHECKBOX = 0x0003
BS_RADIOBUTTON = 0x0004
BS_3STATE = 0x0005
BS_AUTO3STATE = 0x0006
BS_GROUPBOX = 0x0007
BS_AUTORADIOBUTTON = 0x0009
BS_OWNERDRAW = 0x000B
BS_SPLITBUTTON = 0x000C
BS_DEFSPLITBUTTON = 0x000D
BS_COMMANDLINK = 0x000E
BS_DEFCOMMANDLINK = 0x000F

BM_GETCHECK = 0x00F0
BST_UNCHECKED = 0x0000
BST_CHECKED = 0x0001
BST_INDETERMINATE = 0x0002

# Edit / RichEdit Styles
ES_MULTILINE = 0x0004
ES_PASSWORD = 0x0020
ES_READONLY = 0x0800

# ListBox Messages
LB_GETCURSEL = 0x0188
LB_GETTEXT = 0x0189
LB_GETTEXTLEN = 0x018A
LB_GETCOUNT = 0x018B
LB_GETCARETINDEX = 0x019F
LBS_MULTIPLESEL = 0x0008
LBS_EXTENDEDSEL = 0x0800

# ComboBox Messages
CB_GETCOUNT = 0x0146
CB_GETCURSEL = 0x0147
CB_GETLBTEXT = 0x0148
CB_GETLBTEXTLEN = 0x0149
CB_GETDROPPEDSTATE = 0x0157

# TabControl Messages
TCM_GETITEMCOUNT = 0x1304
TCM_GETCURSEL = 0x130B

# Toolbar Messages
TB_BUTTONCOUNT = 0x0418
TB_GETHOTITEM = 0x0447

# StatusBar Messages
SB_GETPARTS = 0x0406
SB_GETTEXTLENGTHW = 0x040C
SB_GETTEXTW = 0x040D

# ProgressBar Styles & Messages
PBS_MARQUEE = 0x0008
PBM_GETRANGE = 0x0407
PBM_GETPOS = 0x0408

# TrackBar Messages
TBM_GETPOS = 0x0400
TBM_GETRANGEMIN = 0x0401
TBM_GETRANGEMAX = 0x0402

# UpDown Messages
UDM_GETRANGE = 0x0466
UDM_GETPOS32 = 0x0472

# Header Messages
HDM_GETITEMCOUNT = 0x1200

# ScrollBar Styles & Messages
SBS_VERT = 0x0001
SBM_GETPOS = 0x00E1
SBM_GETSCROLLINFO = 0x00EA
SIF_RANGE = 0x0001
SIF_PAGE = 0x0002
SIF_POS = 0x0004

# DateTimePick Styles & Messages
DTS_SHOWNONE = 0x0002
DTS_TIMEFORMAT = 0x0009
DTM_GETSYSTEMTIME = 0x1001
GDT_VALID = 0
GDT_NONE = 1

DEFAULT_MAX_CHARS = 512
MAX_STATUSBAR_PARTS = 16
MAX_HEADER_COLUMNS = 16


# ---------------------------------------------------------------------------
# Win32 Structures
# ---------------------------------------------------------------------------

class SCROLLINFO(ctypes.Structure):
    _fields_ = [
        ("cbSize", ctypes.c_uint32),
        ("fMask", ctypes.c_uint32),
        ("nMin", ctypes.c_int32),
        ("nMax", ctypes.c_int32),
        ("nPage", ctypes.c_uint32),
        ("nPos", ctypes.c_int32),
        ("nTrackPos", ctypes.c_int32),
    ]


class SYSTEMTIME(ctypes.Structure):
    _fields_ = [
        ("wYear", ctypes.c_uint16),
        ("wMonth", ctypes.c_uint16),
        ("wDayOfWeek", ctypes.c_uint16),
        ("wDay", ctypes.c_uint16),
        ("wHour", ctypes.c_uint16),
        ("wMinute", ctypes.c_uint16),
        ("wSecond", ctypes.c_uint16),
        ("wMilliseconds", ctypes.c_uint16),
    ]


# ---------------------------------------------------------------------------
# Control Family Classification & Message Whitelist
# ---------------------------------------------------------------------------

_VCL_CLASS_TO_FAMILY: Dict[str, str] = {
    "tbutton": "button",
    "tbitbtn": "button",
    "tspeedbutton": "button",
    "tcheckbox": "checkbox",
    "tradiobutton": "radiobutton",
    "tedit": "edit",
    "tmaskedit": "edit",
    "tmemo": "edit",
    "trichedit": "richedit",
    "tlistbox": "listbox",
    "tchecklistbox": "listbox",
    "tcombobox": "combobox",
    "tlistview": "listview",
    "ttreeview": "treeview",
    "tpagecontrol": "tabcontrol",
    "ttabcontrol": "tabcontrol",
    "tgroupbox": "groupbox",
    "tstatictext": "statictext",
    "ttrackbar": "trackbar",
    "tprogressbar": "progressbar",
    "tstatusbar": "statusbar",
}

_WIN32_CLASS_TO_FAMILY: Dict[str, str] = {
    "systabcontrol32": "tabcontrol",
    "toolbarwindow32": "toolbar",
    "msctls_statusbar32": "statusbar",
    "msctls_progress32": "progressbar",
    "msctls_trackbar32": "trackbar",
    "msctls_updown32": "updown",
    "syslink": "syslink",
    "comboboxex32": "comboboxex",
    "sysdatetimepick32": "datetimepick",
    "sysheader32": "header",
    "scrollbar": "scrollbar",
    "edit": "edit",
    "listbox": "listbox",
    "combolbox": "listbox",
    "combobox": "combobox",
    "static": "statictext",
    "syslistview32": "listview",
    "systreeview32": "treeview",
}

ALLOWED_MESSAGES_BY_FAMILY: Dict[str, FrozenSet[int]] = {
    "tabcontrol": frozenset({WM_GETTEXT, WM_GETTEXTLENGTH, TCM_GETITEMCOUNT, TCM_GETCURSEL, TCM_GETITEMW}),
    "toolbar": frozenset({WM_GETTEXT, WM_GETTEXTLENGTH, TB_BUTTONCOUNT, TB_GETHOTITEM, TB_GETBUTTON, TB_GETBUTTONTEXTW}),
    "statusbar": frozenset({WM_GETTEXT, WM_GETTEXTLENGTH, SB_GETPARTS, SB_GETTEXTLENGTHW, SB_GETTEXTW}),
    "progressbar": frozenset({WM_GETTEXT, WM_GETTEXTLENGTH, PBM_GETRANGE, PBM_GETPOS}),
    "trackbar": frozenset({WM_GETTEXT, WM_GETTEXTLENGTH, TBM_GETPOS, TBM_GETRANGEMIN, TBM_GETRANGEMAX}),
    "updown": frozenset({WM_GETTEXT, WM_GETTEXTLENGTH, UDM_GETRANGE, UDM_GETPOS32}),
    "syslink": frozenset({WM_GETTEXT, WM_GETTEXTLENGTH}),
    "comboboxex": frozenset({WM_GETTEXT, WM_GETTEXTLENGTH, CB_GETCOUNT, CB_GETCURSEL, CB_GETLBTEXT, CB_GETLBTEXTLEN, CB_GETDROPPEDSTATE}),
    "combobox": frozenset({WM_GETTEXT, WM_GETTEXTLENGTH, CB_GETCOUNT, CB_GETCURSEL, CB_GETLBTEXT, CB_GETLBTEXTLEN, CB_GETDROPPEDSTATE}),
    "datetimepick": frozenset({WM_GETTEXT, WM_GETTEXTLENGTH, DTM_GETSYSTEMTIME}),
    "header": frozenset({WM_GETTEXT, WM_GETTEXTLENGTH, HDM_GETITEMCOUNT, HDM_GETITEMW}),
    "scrollbar": frozenset({WM_GETTEXT, WM_GETTEXTLENGTH, SBM_GETPOS, SBM_GETSCROLLINFO}),
    "button": frozenset({WM_GETTEXT, WM_GETTEXTLENGTH}),
    "checkbox": frozenset({WM_GETTEXT, WM_GETTEXTLENGTH, BM_GETCHECK}),
    "radiobutton": frozenset({WM_GETTEXT, WM_GETTEXTLENGTH, BM_GETCHECK}),
    "groupbox": frozenset({WM_GETTEXT, WM_GETTEXTLENGTH}),
    "statictext": frozenset({WM_GETTEXT, WM_GETTEXTLENGTH}),
    "edit": frozenset({WM_GETTEXT, WM_GETTEXTLENGTH}),
    "richedit": frozenset({WM_GETTEXT, WM_GETTEXTLENGTH}),
    "listbox": frozenset({WM_GETTEXT, WM_GETTEXTLENGTH, LB_GETCURSEL, LB_GETTEXT, LB_GETTEXTLEN, LB_GETCOUNT, LB_GETCARETINDEX}),
}


def _normalize_vcl_name(lower_name: str) -> str:
    """Normalize TTnt* Unicode VCL class names and Delphi dot-suffixes."""
    base = lower_name.split(".", 1)[0]
    if base.startswith("ttnt") and len(base) > 4:
        return "t" + base[4:]
    return base


def classify_control_family(class_name: Optional[str], style: int = 0) -> str:
    """Normalize a Win32 Common Control or Delphi/VCL class name into a canonical family."""
    if not class_name:
        return "unknown"
    cleaned = class_name.strip().rstrip("\x00")
    if not cleaned:
        return "unknown"
    lower = cleaned.lower()

    if lower == "button":
        btn_type = int(style) & BS_TYPEMASK
        if btn_type in (BS_CHECKBOX, BS_AUTOCHECKBOX, BS_3STATE, BS_AUTO3STATE):
            return "checkbox"
        if btn_type in (BS_RADIOBUTTON, BS_AUTORADIOBUTTON):
            return "radiobutton"
        if btn_type == BS_GROUPBOX:
            return "groupbox"
        return "button"

    if lower.startswith("richedit"):
        return "richedit"

    if lower in _WIN32_CLASS_TO_FAMILY:
        return _WIN32_CLASS_TO_FAMILY[lower]

    vcl_norm = _normalize_vcl_name(lower)
    if vcl_norm in _VCL_CLASS_TO_FAMILY:
        return _VCL_CLASS_TO_FAMILY[vcl_norm]

    return "unknown"


# ---------------------------------------------------------------------------
# Safe Win32 Message & Verification Helpers
# ---------------------------------------------------------------------------

def _to_signed_int32(value: int) -> int:
    return ctypes.c_int32(int(value) & 0xFFFFFFFF).value


def _to_signed_int16(value: int) -> int:
    return ctypes.c_int16(int(value) & 0xFFFF).value


def _strip_accelerator(text: str) -> str:
    """Remove single '&' Win32 mnemonic markers while preserving '&&'."""
    return re.sub(r"&(.)", r"\1", text).strip()


def _strip_syslink_markup(text: str) -> Tuple[str, Optional[str]]:
    """Extract clean visible text and first href (if any) from SysLink HTML markup."""
    href_match = re.search(r'href\s*=\s*["\']([^"\']+)["\']', text, flags=re.IGNORECASE)
    href = href_match.group(1) if href_match else None
    clean = re.sub(r"</?a\b[^>]*>", "", text, flags=re.IGNORECASE).strip()
    return clean, href


def send_family_message(
    api: Win32API,
    hwnd: int,
    family: str,
    msg: int,
    wparam: int = 0,
    lparam: int = 0,
    timeout_ms: int = 2000,
) -> int:
    """Send a scalar Win32 message ONLY after verifying it is allowed for `family`."""
    allowed = ALLOWED_MESSAGES_BY_FAMILY.get(family)
    if allowed is None or msg not in allowed:
        raise ValueError(
            f"Message {msg:#x} is not permitted for control family {family!r}"
        )

    result = ctypes.c_size_t(0)
    ok = api.user32.SendMessageTimeoutW(
        hwnd,
        msg,
        wparam,
        lparam,
        SMTO_ABORTIFHUNG,
        timeout_ms,
        ctypes.byref(result),
    )
    if not ok:
        err = api.get_last_error()
        if err in (0, ERROR_TIMEOUT):
            raise TimeoutError(
                f"SendMessageTimeoutW timed out for hwnd={hwnd:#x}, msg={msg:#x}"
            )
        raise OSError(
            f"SendMessageTimeoutW failed for hwnd={hwnd:#x}, msg={msg:#x} (error={err})"
        )
    return int(result.value)


def _get_window_class_name(api: Win32API, hwnd: int, max_chars: int = 256) -> str:
    buf = ctypes.create_unicode_buffer(max_chars)
    length = int(api.user32.GetClassNameW(hwnd, buf, max_chars))
    if length <= 0:
        return ""
    return buf.value[:length]


def _get_window_text(
    api: Win32API,
    hwnd: int,
    family: str,
    timeout_ms: int = 2000,
    max_chars: int = DEFAULT_MAX_CHARS,
) -> str:
    length = _to_signed_int32(
        send_family_message(api, hwnd, family, WM_GETTEXTLENGTH, 0, 0, timeout_ms=timeout_ms)
    )
    if length <= 0:
        return ""
    cap = min(length + 1, max_chars)
    buf = (ctypes.c_uint16 * cap)()
    copied = send_family_message(
        api, hwnd, family, WM_GETTEXT, cap, ctypes.addressof(buf), timeout_ms=timeout_ms
    )
    if copied <= 0:
        return ""
    return _decode_utf16_z(bytes(buf))[:copied]


def _get_indexed_text(
    api: Win32API,
    hwnd: int,
    family: str,
    len_msg: int,
    get_msg: int,
    index: int,
    timeout_ms: int = 2000,
    max_chars: int = DEFAULT_MAX_CHARS,
) -> str:
    length = _to_signed_int32(
        send_family_message(api, hwnd, family, len_msg, index, 0, timeout_ms=timeout_ms)
    )
    if length <= 0:
        return ""
    cap = min(length + 1, max_chars)
    buf = (ctypes.c_uint16 * cap)()
    copied = _to_signed_int32(
        send_family_message(
            api, hwnd, family, get_msg, index, ctypes.addressof(buf), timeout_ms=timeout_ms
        )
    )
    if copied <= 0:
        return ""
    return _decode_utf16_z(bytes(buf))[:copied]


def _read_statusbar_part_text(
    reader: CrossProcessReader,
    hwnd: int,
    part_index: int,
    pid: int,
    max_chars: int = DEFAULT_MAX_CHARS,
) -> str:
    """Read StatusBar part text safely across processes via RemoteMemoryGuard."""
    text_bytes = max_chars * 2
    with RemoteMemoryGuard(pid, text_bytes, api=reader._api) as guard:
        guard.write(b"\x00\x00", offset=0)
        reader._send_message_timeout(hwnd, SB_GETTEXTW, part_index, guard.address, guard)
        raw = guard.read(text_bytes, offset=0)
        return _decode_utf16_z(raw)


def _read_scrollbar_info(
    reader: CrossProcessReader,
    hwnd: int,
    pid: int,
) -> Optional[Tuple[int, int, int]]:
    """Read (pos, min, max) from ScrollBar using SBM_GETSCROLLINFO."""
    size = ctypes.sizeof(SCROLLINFO)
    with RemoteMemoryGuard(pid, size, api=reader._api) as guard:
        si = SCROLLINFO()
        si.cbSize = size
        si.fMask = SIF_RANGE | SIF_PAGE | SIF_POS
        guard.write(bytes(si), offset=0)
        ok = reader._send_message_timeout(hwnd, SBM_GETSCROLLINFO, 0, guard.address, guard)
        if not ok:
            return None
        out = SCROLLINFO.from_buffer_copy(guard.read(size, offset=0))
        return int(out.nPos), int(out.nMin), int(out.nMax)


def _read_datetime_systemtime(
    reader: CrossProcessReader,
    hwnd: int,
    pid: int,
) -> Tuple[int, Optional[SYSTEMTIME]]:
    """Read SYSTEMTIME from SysDateTimePick32 via DTM_GETSYSTEMTIME."""
    size = ctypes.sizeof(SYSTEMTIME)
    with RemoteMemoryGuard(pid, size, api=reader._api) as guard:
        guard.write(b"\x00" * size, offset=0)
        res = reader._send_message_timeout(hwnd, DTM_GETSYSTEMTIME, 0, guard.address, guard)
        if res != GDT_VALID:
            return int(res), None
        st = SYSTEMTIME.from_buffer_copy(guard.read(size, offset=0))
        return GDT_VALID, st


# ---------------------------------------------------------------------------
# Family Readers
# ---------------------------------------------------------------------------

def _read_tabcontrol(
    api: Win32API,
    reader: CrossProcessReader,
    hwnd: int,
    style: int,
    timeout_ms: int,
) -> Win32ControlInfo:
    total = _to_signed_int32(
        send_family_message(api, hwnd, "tabcontrol", TCM_GETITEMCOUNT, 0, 0, timeout_ms=timeout_ms)
    )
    if total <= 0:
        return Win32ControlInfo(
            name="",
            role="tabcontrol",
            states=["empty"],
            parent_hwnd=hwnd,
            child_count=0,
            focusable=True,
            actionable=True,
            source="win32",
        )

    sel = _to_signed_int32(
        send_family_message(api, hwnd, "tabcontrol", TCM_GETCURSEL, 0, 0, timeout_ms=timeout_ms)
    )
    if sel < 0 or sel >= total:
        return Win32ControlInfo(
            name="",
            role="tabcontrol",
            states=["no_selection"],
            position=(0, total),
            parent_hwnd=hwnd,
            child_count=total,
            focusable=True,
            actionable=True,
            source="win32",
        )

    pid = reader.get_window_pid(hwnd)
    text = _strip_accelerator(reader.read_tabcontrol_item_text(hwnd, sel, pid=pid))
    return Win32ControlInfo(
        name=text,
        role="tab",
        states=["selected"],
        position=(sel + 1, total),
        parent_hwnd=hwnd,
        child_count=total,
        focusable=True,
        actionable=True,
        source="win32",
    )


def _read_toolbar(
    api: Win32API,
    reader: CrossProcessReader,
    hwnd: int,
    style: int,
    timeout_ms: int,
) -> Win32ControlInfo:
    total = _to_signed_int32(
        send_family_message(api, hwnd, "toolbar", TB_BUTTONCOUNT, 0, 0, timeout_ms=timeout_ms)
    )
    if total <= 0:
        return Win32ControlInfo(
            name="",
            role="toolbar",
            states=["empty"],
            parent_hwnd=hwnd,
            child_count=0,
            focusable=True,
            actionable=False,
            source="win32",
        )

    hot_idx = _to_signed_int32(
        send_family_message(api, hwnd, "toolbar", TB_GETHOTITEM, 0, 0, timeout_ms=timeout_ms)
    )
    if hot_idx < 0 or hot_idx >= total:
        return Win32ControlInfo(
            name=_get_window_text(api, hwnd, "toolbar", timeout_ms=timeout_ms),
            role="toolbar",
            states=[],
            position=None,
            parent_hwnd=hwnd,
            child_count=total,
            focusable=True,
            actionable=True,
            source="win32",
        )

    pid = reader.get_window_pid(hwnd)
    btn_text = _strip_accelerator(reader.read_toolbar_button_text(hwnd, hot_idx, pid=pid))
    return Win32ControlInfo(
        name=btn_text,
        role="toolbarbutton",
        states=["focused"],
        position=(hot_idx + 1, total),
        parent_hwnd=hwnd,
        child_count=total,
        focusable=True,
        actionable=True,
        source="win32",
    )


def _read_statusbar(
    api: Win32API,
    reader: CrossProcessReader,
    hwnd: int,
    style: int,
    timeout_ms: int,
) -> Win32ControlInfo:
    part_count = _to_signed_int32(
        send_family_message(api, hwnd, "statusbar", SB_GETPARTS, 0, 0, timeout_ms=timeout_ms)
    )
    parts: List[str] = []
    if part_count > 0:
        pid = reader.get_window_pid(hwnd)
        for idx in range(min(part_count, MAX_STATUSBAR_PARTS)):
            txt = _read_statusbar_part_text(reader, hwnd, idx, pid).strip()
            if txt:
                parts.append(txt)

    if not parts:
        fallback = _get_window_text(api, hwnd, "statusbar", timeout_ms=timeout_ms).strip()
        if fallback:
            parts.append(fallback)

    value = " | ".join(parts) if parts else None
    states = ["empty"] if not parts else []
    return Win32ControlInfo(
        name="Thanh trạng thái",
        role="statusbar",
        value=value,
        states=states,
        parent_hwnd=hwnd,
        child_count=max(part_count, 0),
        focusable=False,
        actionable=False,
        source="win32",
    )


def _read_progressbar(
    api: Win32API,
    hwnd: int,
    style: int,
    timeout_ms: int,
) -> Win32ControlInfo:
    pos = _to_signed_int32(
        send_family_message(api, hwnd, "progressbar", PBM_GETPOS, 0, 0, timeout_ms=timeout_ms)
    )
    min_val = _to_signed_int32(
        send_family_message(api, hwnd, "progressbar", PBM_GETRANGE, 1, 0, timeout_ms=timeout_ms)
    )
    max_val = _to_signed_int32(
        send_family_message(api, hwnd, "progressbar", PBM_GETRANGE, 0, 0, timeout_ms=timeout_ms)
    )
    if max_val <= min_val:
        min_val, max_val = 0, 100

    pct = round((pos - min_val) * 100 / (max_val - min_val))
    pct = max(0, min(100, pct))
    states: List[str] = []
    if style & PBS_MARQUEE:
        states.append("indeterminate")

    name = _get_window_text(api, hwnd, "progressbar", timeout_ms=timeout_ms)
    return Win32ControlInfo(
        name=name,
        role="progressbar",
        value=f"{pct}%",
        states=states,
        position=(pos, max_val),
        parent_hwnd=hwnd,
        focusable=False,
        actionable=False,
        source="win32",
    )


def _read_trackbar(
    api: Win32API,
    hwnd: int,
    style: int,
    timeout_ms: int,
) -> Win32ControlInfo:
    pos = _to_signed_int32(
        send_family_message(api, hwnd, "trackbar", TBM_GETPOS, 0, 0, timeout_ms=timeout_ms)
    )
    min_val = _to_signed_int32(
        send_family_message(api, hwnd, "trackbar", TBM_GETRANGEMIN, 0, 0, timeout_ms=timeout_ms)
    )
    max_val = _to_signed_int32(
        send_family_message(api, hwnd, "trackbar", TBM_GETRANGEMAX, 0, 0, timeout_ms=timeout_ms)
    )
    name = _get_window_text(api, hwnd, "trackbar", timeout_ms=timeout_ms)
    return Win32ControlInfo(
        name=name,
        role="slider",
        value=str(pos),
        states=[f"min:{min_val}", f"max:{max_val}"],
        position=(pos, max_val),
        parent_hwnd=hwnd,
        focusable=True,
        actionable=True,
        source="win32",
    )


def _read_updown(
    api: Win32API,
    hwnd: int,
    style: int,
    timeout_ms: int,
) -> Win32ControlInfo:
    pos = _to_signed_int32(
        send_family_message(api, hwnd, "updown", UDM_GETPOS32, 0, 0, timeout_ms=timeout_ms)
    )
    packed = send_family_message(api, hwnd, "updown", UDM_GETRANGE, 0, 0, timeout_ms=timeout_ms)
    max_val = _to_signed_int16(packed & 0xFFFF)
    min_val = _to_signed_int16((packed >> 16) & 0xFFFF)
    name = _get_window_text(api, hwnd, "updown", timeout_ms=timeout_ms)
    return Win32ControlInfo(
        name=name,
        role="spinbutton",
        value=str(pos),
        states=[f"min:{min_val}", f"max:{max_val}"],
        position=(pos, max_val),
        parent_hwnd=hwnd,
        focusable=True,
        actionable=True,
        source="win32",
    )


def _read_scrollbar(
    api: Win32API,
    reader: CrossProcessReader,
    hwnd: int,
    style: int,
    timeout_ms: int,
) -> Win32ControlInfo:
    orientation = "vertical" if (style & SBS_VERT) else "horizontal"
    pid = reader.get_window_pid(hwnd)
    info = _read_scrollbar_info(reader, hwnd, pid)
    if info is not None:
        pos, min_val, max_val = info
    else:
        pos = _to_signed_int32(
            send_family_message(api, hwnd, "scrollbar", SBM_GETPOS, 0, 0, timeout_ms=timeout_ms)
        )
        min_val, max_val = 0, 100

    return Win32ControlInfo(
        name="",
        role="scrollbar",
        value=str(pos),
        states=[orientation, f"min:{min_val}", f"max:{max_val}"],
        position=(pos, max_val),
        parent_hwnd=hwnd,
        focusable=True,
        actionable=True,
        source="win32",
    )


def _read_syslink(
    api: Win32API,
    hwnd: int,
    timeout_ms: int,
) -> Win32ControlInfo:
    raw = _get_window_text(api, hwnd, "syslink", timeout_ms=timeout_ms)
    clean_text, href = _strip_syslink_markup(raw)
    return Win32ControlInfo(
        name=clean_text,
        role="link",
        value=href,
        states=[],
        parent_hwnd=hwnd,
        focusable=True,
        actionable=True,
        source="win32",
    )


def _read_datetimepick(
    api: Win32API,
    reader: CrossProcessReader,
    hwnd: int,
    style: int,
    timeout_ms: int,
) -> Win32ControlInfo:
    pid = reader.get_window_pid(hwnd)
    status, st = _read_datetime_systemtime(reader, hwnd, pid)
    if status == GDT_NONE:
        return Win32ControlInfo(
            name=_get_window_text(api, hwnd, "datetimepick", timeout_ms=timeout_ms),
            role="datetime",
            value=None,
            states=["unchecked"],
            parent_hwnd=hwnd,
            focusable=True,
            actionable=True,
            source="win32",
        )

    states: List[str] = []
    if style & DTS_SHOWNONE:
        states.append("checked")

    if st is not None:
        if (style & DTS_TIMEFORMAT) == DTS_TIMEFORMAT:
            formatted = f"{st.wHour:02d}:{st.wMinute:02d}:{st.wSecond:02d}"
        else:
            formatted = f"{st.wDay:02d}/{st.wMonth:02d}/{st.wYear:04d}"
    else:
        formatted = _get_window_text(api, hwnd, "datetimepick", timeout_ms=timeout_ms)

    return Win32ControlInfo(
        name="",
        role="datetime",
        value=formatted or None,
        states=states,
        parent_hwnd=hwnd,
        focusable=True,
        actionable=True,
        source="win32",
    )


def _read_header(
    api: Win32API,
    reader: CrossProcessReader,
    hwnd: int,
    timeout_ms: int,
) -> Win32ControlInfo:
    count = _to_signed_int32(
        send_family_message(api, hwnd, "header", HDM_GETITEMCOUNT, 0, 0, timeout_ms=timeout_ms)
    )
    if count <= 0:
        return Win32ControlInfo(
            name="Tiêu đề",
            role="header",
            value=None,
            states=["empty"],
            parent_hwnd=hwnd,
            child_count=0,
            focusable=False,
            actionable=False,
            source="win32",
        )

    pid = reader.get_window_pid(hwnd)
    cols: List[str] = []
    for idx in range(min(count, MAX_HEADER_COLUMNS)):
        txt = reader.read_header_item_text(hwnd, idx, pid=pid).strip()
        if txt:
            cols.append(txt)

    return Win32ControlInfo(
        name="Tiêu đề",
        role="header",
        value=" | ".join(cols) if cols else None,
        states=[],
        parent_hwnd=hwnd,
        child_count=count,
        focusable=False,
        actionable=True,
        source="win32",
    )


def _read_button_family(
    api: Win32API,
    hwnd: int,
    family: str,
    timeout_ms: int,
) -> Win32ControlInfo:
    name = _strip_accelerator(_get_window_text(api, hwnd, family, timeout_ms=timeout_ms))
    states: List[str] = []
    if family in ("checkbox", "radiobutton"):
        check_state = send_family_message(api, hwnd, family, BM_GETCHECK, 0, 0, timeout_ms=timeout_ms)
        if check_state == BST_CHECKED:
            states.append("checked")
        elif check_state == BST_INDETERMINATE:
            states.append("indeterminate")
        else:
            states.append("unchecked")

    is_group = family == "groupbox"
    return Win32ControlInfo(
        name=name,
        role=family,
        value=None,
        states=states,
        parent_hwnd=hwnd,
        focusable=not is_group,
        actionable=not is_group,
        source="win32",
    )


def _read_edit_family(
    api: Win32API,
    hwnd: int,
    family: str,
    style: int,
    timeout_ms: int,
) -> Win32ControlInfo:
    states: List[str] = []
    if family == "richedit":
        states.append("richedit")
    if style & ES_READONLY:
        states.append("readonly")
    if style & ES_MULTILINE:
        states.append("multiline")

    # Absolute password protection: NEVER send WM_GETTEXT / EM_GETLINE when ES_PASSWORD is set.
    if style & ES_PASSWORD:
        states.extend(["password", "protected"])
        return Win32ControlInfo(
            name="",
            role="edit",
            value=MASKED_VALUE,
            states=states,
            parent_hwnd=hwnd,
            focusable=True,
            actionable=True,
            source="win32",
            protected=True,
        )

    text = _get_window_text(api, hwnd, family, timeout_ms=timeout_ms)
    return Win32ControlInfo(
        name="",
        role="edit",
        value=text,
        states=states,
        parent_hwnd=hwnd,
        focusable=True,
        actionable=True,
        source="win32",
        protected=False,
    )


def _read_listbox(
    api: Win32API,
    hwnd: int,
    style: int,
    timeout_ms: int,
) -> Win32ControlInfo:
    total = _to_signed_int32(
        send_family_message(api, hwnd, "listbox", LB_GETCOUNT, 0, 0, timeout_ms=timeout_ms)
    )
    if total <= 0:
        return Win32ControlInfo(
            name="",
            role="listbox",
            states=["empty"],
            parent_hwnd=hwnd,
            child_count=0,
            focusable=True,
            actionable=True,
            source="win32",
        )

    is_multi = bool(style & (LBS_MULTIPLESEL | LBS_EXTENDEDSEL))
    if is_multi:
        idx = _to_signed_int32(
            send_family_message(api, hwnd, "listbox", LB_GETCARETINDEX, 0, 0, timeout_ms=timeout_ms)
        )
    else:
        idx = _to_signed_int32(
            send_family_message(api, hwnd, "listbox", LB_GETCURSEL, 0, 0, timeout_ms=timeout_ms)
        )

    if idx < 0 or idx >= total:
        return Win32ControlInfo(
            name="",
            role="listbox",
            states=["no_selection"],
            position=(0, total),
            parent_hwnd=hwnd,
            child_count=total,
            focusable=True,
            actionable=True,
            source="win32",
        )

    text = _get_indexed_text(
        api, hwnd, "listbox", LB_GETTEXTLEN, LB_GETTEXT, idx, timeout_ms=timeout_ms
    )
    return Win32ControlInfo(
        name=text,
        role="listbox",
        states=["selected"],
        position=(idx + 1, total),
        parent_hwnd=hwnd,
        child_count=total,
        focusable=True,
        actionable=True,
        source="win32",
    )


def _read_combobox(
    api: Win32API,
    hwnd: int,
    family: str,
    timeout_ms: int,
) -> Win32ControlInfo:
    total = _to_signed_int32(
        send_family_message(api, hwnd, family, CB_GETCOUNT, 0, 0, timeout_ms=timeout_ms)
    )
    sel = _to_signed_int32(
        send_family_message(api, hwnd, family, CB_GETCURSEL, 0, 0, timeout_ms=timeout_ms)
    )
    dropped = bool(
        send_family_message(api, hwnd, family, CB_GETDROPPEDSTATE, 0, 0, timeout_ms=timeout_ms)
    )
    states = ["expanded" if dropped else "collapsed"]

    value: Optional[str] = None
    pos: Optional[Tuple[int, int]] = None
    if sel >= 0 and total > 0:
        value = _get_indexed_text(
            api, hwnd, family, CB_GETLBTEXTLEN, CB_GETLBTEXT, sel, timeout_ms=timeout_ms
        )
        pos = (sel + 1, total)
        states.append("selected")
    else:
        txt = _get_window_text(api, hwnd, family, timeout_ms=timeout_ms)
        value = txt if txt else None

    return Win32ControlInfo(
        name="",
        role="combobox",
        value=value,
        states=states,
        position=pos,
        parent_hwnd=hwnd,
        child_count=max(total, 0),
        focusable=True,
        actionable=True,
        source="win32",
    )


def _read_statictext(
    api: Win32API,
    hwnd: int,
    timeout_ms: int,
) -> Win32ControlInfo:
    text = _get_window_text(api, hwnd, "statictext", timeout_ms=timeout_ms)
    return Win32ControlInfo(
        name=text,
        role="statictext",
        value=None,
        states=[],
        parent_hwnd=hwnd,
        focusable=False,
        actionable=False,
        source="win32",
    )


# ---------------------------------------------------------------------------
# Public Entry Point & Vietnamese Speech Formatter
# ---------------------------------------------------------------------------

def read_common_control(
    hwnd: int,
    reader: Optional[CrossProcessReader] = None,
    *,
    api: Optional[Win32API] = None,
    timeout_ms: Optional[int] = None,
) -> Win32ControlInfo:
    """Verify window class via IsWindow + GetClassNameW and read control state safely."""
    if not hwnd or hwnd <= 0:
        raise ValueError(f"Invalid window handle: {hwnd}")

    effective_reader = reader or CrossProcessReader(
        api=api,
        timeout_ms=timeout_ms if timeout_ms is not None else 2000,
    )
    effective_api = api or effective_reader._api
    effective_timeout = timeout_ms if timeout_ms is not None else effective_reader.timeout_ms

    if not effective_api.user32.IsWindow(hwnd):
        raise ValueError(f"Handle is not a valid window: {hwnd:#x}")

    class_name = _get_window_class_name(effective_api, hwnd)
    style = int(effective_api.user32.GetWindowLongW(hwnd, GWL_STYLE)) & 0xFFFFFFFF
    family = classify_control_family(class_name, style)

    if family == "unknown":
        raise ValueError(
            f"Unsupported or unknown control class {class_name!r} for hwnd={hwnd:#x}"
        )

    if family == "listview":
        return read_listview_focus(
            hwnd, reader=effective_reader, api=effective_api, timeout_ms=effective_timeout
        )
    if family == "treeview":
        return read_treeview_focus(hwnd, reader=effective_reader)

    if family == "tabcontrol":
        info = _read_tabcontrol(effective_api, effective_reader, hwnd, style, effective_timeout)
    elif family == "toolbar":
        info = _read_toolbar(effective_api, effective_reader, hwnd, style, effective_timeout)
    elif family == "statusbar":
        info = _read_statusbar(effective_api, effective_reader, hwnd, style, effective_timeout)
    elif family == "progressbar":
        info = _read_progressbar(effective_api, hwnd, style, effective_timeout)
    elif family == "trackbar":
        info = _read_trackbar(effective_api, hwnd, style, effective_timeout)
    elif family == "updown":
        info = _read_updown(effective_api, hwnd, style, effective_timeout)
    elif family == "scrollbar":
        info = _read_scrollbar(effective_api, effective_reader, hwnd, style, effective_timeout)
    elif family == "syslink":
        info = _read_syslink(effective_api, hwnd, effective_timeout)
    elif family == "datetimepick":
        info = _read_datetimepick(effective_api, effective_reader, hwnd, style, effective_timeout)
    elif family == "header":
        info = _read_header(effective_api, effective_reader, hwnd, effective_timeout)
    elif family in ("button", "checkbox", "radiobutton", "groupbox"):
        info = _read_button_family(effective_api, hwnd, family, effective_timeout)
    elif family in ("edit", "richedit"):
        info = _read_edit_family(effective_api, hwnd, family, style, effective_timeout)
    elif family == "listbox":
        info = _read_listbox(effective_api, hwnd, style, effective_timeout)
    elif family in ("combobox", "comboboxex"):
        info = _read_combobox(effective_api, hwnd, family, effective_timeout)
    elif family == "statictext":
        info = _read_statictext(effective_api, hwnd, effective_timeout)
    else:
        raise ValueError(f"Unhandled control family: {family!r}")

    if style & WS_DISABLED:
        if "disabled" not in info.states:
            info.states.append("disabled")
        info.actionable = False

    return info


def _extract_pos(info: Win32ControlInfo) -> Optional[Tuple[int, int]]:
    if info.position is None:
        return None
    if isinstance(info.position, dict):
        return (int(info.position.get("index", 0)), int(info.position.get("total", 0)))
    if isinstance(info.position, (tuple, list)) and len(info.position) == 2:
        return (int(info.position[0]), int(info.position[1]))
    return None


def _extract_range(states: List[str]) -> Tuple[Optional[str], Optional[str]]:
    min_v: Optional[str] = None
    max_v: Optional[str] = None
    for st in states:
        if st.startswith("min:"):
            min_v = st.split(":", 1)[1]
        elif st.startswith("max:"):
            max_v = st.split(":", 1)[1]
    return min_v, max_v


def format_common_control_speech(info: Win32ControlInfo) -> str:
    """Format a Win32ControlInfo into concise, consistent Vietnamese speech."""
    role = info.role
    states = set(info.states)
    pos = _extract_pos(info)
    disabled_suffix = ", bị vô hiệu" if "disabled" in states else ""

    if role in ("listitem", "list"):
        return format_listview_speech(info)
    if role in ("treeviewitem", "treeview"):
        return format_treeview_speech(info)

    if role in ("tab", "tabcontrol"):
        if "empty" in states:
            return "Thẻ trống."
        if "no_selection" in states:
            return f"Bảng thẻ, {info.child_count} thẻ, chưa chọn."
        title = info.name or "Thẻ không tên"
        pos_str = f"thẻ {pos[0]}/{pos[1]}" if pos else "thẻ"
        return f"{title}, {pos_str}, đã chọn{disabled_suffix}."

    if role in ("toolbarbutton", "toolbar"):
        if "empty" in states:
            return "Thanh công cụ trống."
        if role == "toolbar":
            return f"Thanh công cụ, {info.child_count} nút{disabled_suffix}."
        title = info.name or "Nút không tên"
        pos_str = f"{pos[0]}/{pos[1]}" if pos else ""
        return f"{title}, nút thanh công cụ {pos_str}{disabled_suffix}.".replace("  ", " ")

    if role == "statusbar":
        if "empty" in states or not info.value:
            return "Thanh trạng thái trống."
        return f"Thanh trạng thái: {info.value}."

    if role == "progressbar":
        prefix = f"{info.name}, " if info.name else ""
        if "indeterminate" in states:
            return f"{prefix}thanh tiến trình đang xử lý."
        return f"{prefix}thanh tiến trình {info.value or '0%'}."

    if role == "slider":
        prefix = f"{info.name}, " if info.name else ""
        min_v, max_v = _extract_range(info.states)
        range_str = f", phạm vi {min_v} đến {max_v}" if (min_v is not None and max_v is not None) else ""
        return f"{prefix}thanh trượt, giá trị {info.value or '0'}{range_str}{disabled_suffix}."

    if role == "spinbutton":
        prefix = f"{info.name}, " if info.name else ""
        min_v, max_v = _extract_range(info.states)
        range_str = f", phạm vi {min_v} đến {max_v}" if (min_v is not None and max_v is not None) else ""
        return f"{prefix}nút tăng giảm, giá trị {info.value or '0'}{range_str}{disabled_suffix}."

    if role == "scrollbar":
        orient = "dọc" if "vertical" in states else "ngang"
        min_v, max_v = _extract_range(info.states)
        range_str = f", phạm vi {min_v} đến {max_v}" if (min_v is not None and max_v is not None) else ""
        return f"Thanh cuộn {orient}, vị trí {info.value or '0'}{range_str}{disabled_suffix}."

    if role == "link":
        title = info.name or "Liên kết"
        return f"{title}, liên kết{disabled_suffix}."

    if role == "datetime":
        if "unchecked" in states or not info.value:
            return f"Bộ chọn ngày giờ, chưa chọn{disabled_suffix}."
        return f"Bộ chọn ngày giờ, {info.value}{disabled_suffix}."

    if role == "header":
        if "empty" in states or not info.value:
            return "Tiêu đề trống."
        return f"Tiêu đề {info.child_count} cột: {info.value}."

    if role == "button":
        title = info.name or "Nút"
        return f"{title}, nút{disabled_suffix}."

    if role == "checkbox":
        title = info.name or "Hộp kiểm"
        if "checked" in states:
            st_txt = "đã đánh dấu"
        elif "indeterminate" in states:
            st_txt = "không xác định"
        else:
            st_txt = "chưa đánh dấu"
        return f"{title}, hộp kiểm, {st_txt}{disabled_suffix}."

    if role == "radiobutton":
        title = info.name or "Nút chọn"
        st_txt = "đã chọn" if "checked" in states else "chưa chọn"
        return f"{title}, nút chọn, {st_txt}{disabled_suffix}."

    if role == "groupbox":
        title = info.name or "Nhóm"
        return f"{title}, nhóm."

    if role == "statictext":
        return f"{info.name}." if info.name else "Nhãn trống."

    if role == "edit":
        if info.protected or "protected" in states or "password" in states:
            return f"Ô nhập mật khẩu, đã ẩn{disabled_suffix}."
        kind = "ô văn bản" if "richedit" in states else "ô nhập liệu"
        ro = ", chỉ đọc" if "readonly" in states else ""
        val = info.value if info.value else "trống"
        return f"{kind}, {val}{ro}{disabled_suffix}."

    if role == "listbox":
        if "empty" in states:
            return "Danh sách trống."
        if "no_selection" in states:
            return f"Danh sách, {info.child_count} mục, chưa chọn."
        title = info.name or "Mục không tên"
        pos_str = f"mục {pos[0]}/{pos[1]}" if pos else "mục"
        return f"{title}, {pos_str}, danh sách{disabled_suffix}."

    if role == "combobox":
        val = info.value if info.value else "trống"
        pos_str = f" {pos[0]}/{pos[1]}" if pos else ""
        exp_str = "đã mở" if "expanded" in states else "đã thu gọn"
        return f"{val}, hộp chọn{pos_str}, {exp_str}{disabled_suffix}."

    return f"{info.name or role}{disabled_suffix}."
