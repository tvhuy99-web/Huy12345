#!/usr/bin/env python3
# SPDX-License-Identifier: MIT
"""Shared SysListView32 cross-process reader and Vietnamese speech formatter.

Uses CrossProcessReader (from win32_xproc.py) for pointer-bearing messages
(LVM_GETITEMTEXTW, HDM_GETITEMW) across 32-bit and 64-bit processes, and
SendMessageTimeoutW / GetWindowLongW for scalar queries.
"""
from __future__ import annotations

import ctypes
from typing import Any, List, Optional

from win32_xproc import (
    CrossProcessReader,
    ERROR_TIMEOUT,
    SMTO_ABORTIFHUNG,
    Win32API,
)
from winlator_safe_query import Win32ControlInfo


# ---------------------------------------------------------------------------
# Win32 SysListView32 / SysHeader32 / Window Style Constants
# ---------------------------------------------------------------------------

GWL_STYLE = -16

# ListView messages
LVM_FIRST = 0x1000
LVM_GETITEMCOUNT = 0x1004
LVM_GETNEXTITEM = 0x100C
LVM_GETHEADER = 0x101F
LVM_GETITEMSTATE = 0x102C
LVM_GETSELECTEDCOUNT = 0x1032
LVM_GETVIEW = 0x108F

# Header messages
HDM_GETITEMCOUNT = 0x1200

# LVM_GETNEXTITEM flags
LVNI_ALL = 0x0000
LVNI_FOCUSED = 0x0001
LVNI_SELECTED = 0x0002

# LVM_GETITEMSTATE masks & flags
LVIS_FOCUSED = 0x0001
LVIS_SELECTED = 0x0002
LVIS_STATEIMAGEMASK = 0xF000

# ListView styles (GWL_STYLE)
LVS_ICON = 0x0000
LVS_REPORT = 0x0001
LVS_SMALLICON = 0x0002
LVS_LIST = 0x0003
LVS_TYPEMASK = 0x0003
LVS_OWNERDATA = 0x1000

# LVM_GETVIEW return values
LV_VIEW_ICON = 0x0000
LV_VIEW_DETAILS = 0x0001
LV_VIEW_SMALLICON = 0x0002
LV_VIEW_LIST = 0x0003
LV_VIEW_TILE = 0x0004

MAX_COLUMNS = 16


# ---------------------------------------------------------------------------
# Low-level scalar Win32 helpers
# ---------------------------------------------------------------------------

def _to_signed_int32(value: int) -> int:
    """Convert an unsigned LRESULT/DWORD to a signed 32-bit integer."""
    return ctypes.c_int32(int(value) & 0xFFFFFFFF).value


def _send_message_timeout(
    api: Win32API,
    hwnd: int,
    msg: int,
    wparam: int = 0,
    lparam: int = 0,
    timeout_ms: int = 2000,
) -> int:
    """Send a scalar window message via SendMessageTimeoutW."""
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


def _detect_view_mode(
    api: Win32API,
    hwnd: int,
    style: int,
    timeout_ms: int,
) -> str:
    """Determine ListView view mode ('details', 'list', 'icon', 'small_icon', 'tile')."""
    style_type = style & LVS_TYPEMASK
    style_map = {
        LVS_ICON: "icon",
        LVS_REPORT: "details",
        LVS_SMALLICON: "small_icon",
        LVS_LIST: "list",
    }

    try:
        view = _send_message_timeout(api, hwnd, LVM_GETVIEW, 0, 0, timeout_ms=timeout_ms)
    except (OSError, TimeoutError):
        return style_map.get(style_type, "icon")

    view_map = {
        LV_VIEW_ICON: "icon",
        LV_VIEW_DETAILS: "details",
        LV_VIEW_SMALLICON: "small_icon",
        LV_VIEW_LIST: "list",
        LV_VIEW_TILE: "tile",
    }
    # ComCtl32 v5 returns 0 for LVM_GETVIEW even when LVS_REPORT/LVS_LIST is set.
    if view == LV_VIEW_ICON and style_type != LVS_ICON:
        return style_map.get(style_type, "icon")
    return view_map.get(view, style_map.get(style_type, "icon"))


def _read_report_columns(
    api: Win32API,
    reader: CrossProcessReader,
    hwnd: int,
    item_index: int,
    pid: int,
    timeout_ms: int,
) -> tuple[str, Optional[str]]:
    """Read primary item text and up to MAX_COLUMNS report columns with headers."""
    primary_text = reader.read_listview_item_text(hwnd, item_index, subitem=0, pid=pid)

    header_hwnd = _send_message_timeout(api, hwnd, LVM_GETHEADER, 0, 0, timeout_ms=timeout_ms)
    if not header_hwnd:
        return primary_text, None

    raw_col_count = _to_signed_int32(
        _send_message_timeout(api, header_hwnd, HDM_GETITEMCOUNT, 0, 0, timeout_ms=timeout_ms)
    )
    if raw_col_count <= 1:
        return primary_text, None

    col_count = min(raw_col_count, MAX_COLUMNS)
    col_parts: List[str] = []
    for col in range(1, col_count):
        cell_text = reader.read_listview_item_text(hwnd, item_index, subitem=col, pid=pid)
        if not cell_text:
            continue
        header_text = reader.read_header_item_text(header_hwnd, col, pid=pid)
        if header_text:
            col_parts.append(f"{header_text}: {cell_text}")
        else:
            col_parts.append(cell_text)

    value = "; ".join(col_parts) if col_parts else None
    return primary_text, value


# ---------------------------------------------------------------------------
# Public API
# ---------------------------------------------------------------------------

def read_listview_focus(
    hwnd: int,
    reader: Optional[CrossProcessReader] = None,
    *,
    pid: Optional[int] = None,
    api: Optional[Win32API] = None,
    timeout_ms: Optional[int] = None,
) -> Win32ControlInfo:
    """Read the focused/selected item and metadata from a SysListView32 control."""
    if hwnd <= 0:
        raise ValueError(f"Invalid window handle: {hwnd}")

    effective_reader = reader or CrossProcessReader(
        api=api,
        timeout_ms=timeout_ms if timeout_ms is not None else 2000,
    )
    effective_api = api or effective_reader._api
    effective_timeout = timeout_ms if timeout_ms is not None else effective_reader.timeout_ms

    style = int(effective_api.user32.GetWindowLongW(hwnd, GWL_STYLE)) & 0xFFFFFFFF
    is_virtual = bool(style & LVS_OWNERDATA)
    view_mode = _detect_view_mode(effective_api, hwnd, style, effective_timeout)

    total_count = _to_signed_int32(
        _send_message_timeout(
            effective_api, hwnd, LVM_GETITEMCOUNT, 0, 0, timeout_ms=effective_timeout
        )
    )
    if total_count < 0:
        total_count = 0

    base_states: List[str] = [f"view:{view_mode}"]
    if is_virtual:
        base_states.append("virtual")

    if total_count == 0:
        return Win32ControlInfo(
            name="",
            role="list",
            value=None,
            states=["empty", *base_states],
            position=None,
            parent_hwnd=hwnd,
            child_count=0,
            focusable=True,
            actionable=False,
            source="win32",
        )

    focused_index = _to_signed_int32(
        _send_message_timeout(
            effective_api, hwnd, LVM_GETNEXTITEM, -1, LVNI_FOCUSED, timeout_ms=effective_timeout
        )
    )
    selected_index = _to_signed_int32(
        _send_message_timeout(
            effective_api, hwnd, LVM_GETNEXTITEM, -1, LVNI_SELECTED, timeout_ms=effective_timeout
        )
    )
    selected_count = _to_signed_int32(
        _send_message_timeout(
            effective_api, hwnd, LVM_GETSELECTEDCOUNT, 0, 0, timeout_ms=effective_timeout
        )
    )
    if selected_count < 0:
        selected_count = 0

    # Never assume item 0 is selected when neither focus nor selection exists.
    if focused_index >= 0:
        target_index = focused_index
    elif selected_index >= 0:
        target_index = selected_index
    else:
        return Win32ControlInfo(
            name="",
            role="list",
            value=None,
            states=["no_selection", *base_states],
            position=None,
            parent_hwnd=hwnd,
            child_count=total_count,
            focusable=True,
            actionable=True,
            source="win32",
        )

    item_state = _send_message_timeout(
        effective_api,
        hwnd,
        LVM_GETITEMSTATE,
        target_index,
        LVIS_FOCUSED | LVIS_SELECTED | LVIS_STATEIMAGEMASK,
        timeout_ms=effective_timeout,
    )

    is_focused = bool(item_state & LVIS_FOCUSED) or (focused_index == target_index)
    is_selected = bool(item_state & LVIS_SELECTED) or (
        focused_index < 0 and selected_index == target_index
    )
    state_image = (item_state & LVIS_STATEIMAGEMASK) >> 12

    states: List[str] = []
    if is_focused:
        states.append("focused")
    if is_selected:
        states.append("selected")
    elif is_focused:
        states.append("unselected")

    if state_image == 2:
        states.append("checked")
    elif state_image == 1:
        states.append("unchecked")

    if selected_count > 1:
        states.append(f"selected_count:{selected_count}")

    states.extend(base_states)

    target_pid = pid if pid is not None else effective_reader.get_window_pid(hwnd)
    if view_mode == "details":
        name, value = _read_report_columns(
            effective_api, effective_reader, hwnd, target_index, target_pid, effective_timeout
        )
    else:
        name = effective_reader.read_listview_item_text(
            hwnd, target_index, subitem=0, pid=target_pid
        )
        value = None

    return Win32ControlInfo(
        name=name,
        role="listitem",
        value=value,
        states=states,
        position=(target_index + 1, total_count),
        parent_hwnd=hwnd,
        child_count=total_count,
        focusable=True,
        actionable=True,
        source="win32",
    )


def _extract_position(info: Win32ControlInfo) -> Optional[tuple[int, int]]:
    if info.position is None:
        return None
    if isinstance(info.position, dict):
        return (int(info.position.get("index", 0)), int(info.position.get("total", 0)))
    if isinstance(info.position, (tuple, list)) and len(info.position) == 2:
        return (int(info.position[0]), int(info.position[1]))
    return None


def _extract_selected_count(states: List[str]) -> int:
    for st in states:
        if st.startswith("selected_count:"):
            try:
                return int(st.split(":", 1)[1])
            except ValueError:
                return 0
    return 0


def format_listview_speech(info: Win32ControlInfo) -> str:
    """Format a Win32ControlInfo from read_listview_focus into concise Vietnamese speech."""
    if info.child_count == 0 or "empty" in info.states:
        return "Danh sách trống"

    pos = _extract_position(info)
    if pos is None or "no_selection" in info.states:
        return "Chưa chọn mục nào"

    parts: List[str] = []
    if info.name and info.name.strip():
        parts.append(info.name.strip())
    if info.value and info.value.strip():
        parts.append(info.value.strip())

    if "checked" in info.states:
        parts.append("đã đánh dấu")
    elif "unchecked" in info.states:
        parts.append("chưa đánh dấu")

    selected_count = _extract_selected_count(info.states)
    if selected_count > 1:
        parts.append(f"đã chọn {selected_count} mục")
    elif "unselected" in info.states or (
        "focused" in info.states and "selected" not in info.states
    ):
        parts.append("chưa chọn")

    index, total = pos
    parts.append(f"Mục {index} trên {total}")
    return ", ".join(parts)
