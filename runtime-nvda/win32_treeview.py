#!/usr/bin/env python3
# SPDX-License-Identifier: MIT
"""Shared SysTreeView32 cross-process reader and Vietnamese speech formatter.

Provides:
- read_treeview_focus(hwnd, reader=None): Reads the focused/selected node of a
  SysTreeView32 control safely across 32-bit and 64-bit processes using
  CrossProcessReader (TVM_GETITEMW) and SendMessageTimeoutW (TVM_GETCOUNT,
  TVM_GETNEXTITEM with TVGN_CARET/TVGN_PARENT/TVGN_CHILD, TVM_GETITEMSTATE),
  returning a canonical Win32ControlInfo.
- format_treeview_speech(info): Formats Win32ControlInfo into concise, clear
  Vietnamese speech output.
"""
from __future__ import annotations

import ctypes
from dataclasses import dataclass
from typing import Optional

from win32_xproc import (
    CrossProcessReader,
    ERROR_TIMEOUT,
    RemoteMemoryGuard,
    SMTO_ABORTIFHUNG,
    TVIF_HANDLE,
    TVIF_TEXT,
    TVITEMW_32,
    TVITEMW_64,
    TVM_GETITEMW,
    _decode_utf16_z,
)
from winlator_safe_query import Win32ControlInfo


# Win32 TreeView messages
TVM_GETCOUNT = 0x1105
TVM_GETNEXTITEM = 0x110A
TVM_GETITEMSTATE = 0x1127

# TVM_GETNEXTITEM flags
TVGN_ROOT = 0x0000
TVGN_NEXT = 0x0001
TVGN_PREVIOUS = 0x0002
TVGN_PARENT = 0x0003
TVGN_CHILD = 0x0004
TVGN_CARET = 0x0009

# TVITEMW mask flags
TVIF_STATE = 0x0008
TVIF_CHILDREN = 0x0040

# TVITEMW state flags
TVIS_SELECTED = 0x0002
TVIS_EXPANDED = 0x0020
TVIS_STATEIMAGEMASK = 0xF000

TREEVIEW_STATE_MASK = TVIS_SELECTED | TVIS_EXPANDED | TVIS_STATEIMAGEMASK
MAX_TREE_DEPTH = 32
DEFAULT_MAX_CHARS = 512


@dataclass(frozen=True)
class TreeViewItemData:
    """Raw Win32 attributes read from a single SysTreeView32 item."""

    text: str
    state: int
    c_children: int


def _send_message_timeout_value(
    reader: CrossProcessReader,
    hwnd: int,
    msg: int,
    wparam: int = 0,
    lparam: int = 0,
) -> int:
    """Send a Win32 message with SendMessageTimeoutW and return LRESULT as int."""
    result = ctypes.c_size_t(0)
    ok = reader._api.user32.SendMessageTimeoutW(
        hwnd,
        msg,
        wparam,
        lparam,
        SMTO_ABORTIFHUNG,
        reader.timeout_ms,
        ctypes.byref(result),
    )
    if not ok:
        err = reader._api.get_last_error()
        if err in (0, ERROR_TIMEOUT):
            raise TimeoutError(
                f"SendMessageTimeoutW timed out for hwnd={hwnd:#x}, msg={msg:#x}"
            )
        raise OSError(
            f"SendMessageTimeoutW failed for hwnd={hwnd:#x}, msg={msg:#x} (error={err})"
        )
    return int(result.value)


def _read_treeview_item(
    reader: CrossProcessReader,
    hwnd: int,
    hitem: int,
    *,
    pid: int,
    max_chars: int = DEFAULT_MAX_CHARS,
) -> TreeViewItemData:
    """Read TVM_GETITEMW (text, state, cChildren) safely across 32/64-bit."""
    current_arch = reader._current_arch_fn()
    target_arch = reader._target_arch_fn(pid)

    if current_arch != target_arch:
        text = reader.read_treeview_item_text(
            hwnd, hitem, max_chars=max_chars, pid=pid
        )
        state = _send_message_timeout_value(
            reader, hwnd, TVM_GETITEMSTATE, hitem, TREEVIEW_STATE_MASK
        )
        child_hitem = _send_message_timeout_value(
            reader, hwnd, TVM_GETNEXTITEM, TVGN_CHILD, hitem
        )
        return TreeViewItemData(
            text=text,
            state=state,
            c_children=1 if child_hitem else 0,
        )

    struct_cls = TVITEMW_64 if current_arch == "x64" else TVITEMW_32
    struct_size = ctypes.sizeof(struct_cls)
    text_bytes = max_chars * 2

    with RemoteMemoryGuard(pid, struct_size + text_bytes, api=reader._api) as guard:
        tv = struct_cls()
        tv.mask = TVIF_TEXT | TVIF_STATE | TVIF_CHILDREN | TVIF_HANDLE
        tv.hItem = hitem
        tv.stateMask = TREEVIEW_STATE_MASK
        tv.pszText = guard.address + struct_size
        tv.cchTextMax = max_chars

        guard.write(bytes(tv), offset=0)
        guard.write(b"\x00\x00", offset=struct_size)
        reader._send_message_timeout(hwnd, TVM_GETITEMW, 0, guard.address, guard)

        raw_struct = guard.read(struct_size, offset=0)
        out_tv = struct_cls.from_buffer_copy(raw_struct)
        raw_text = guard.read(text_bytes, offset=struct_size)
        return TreeViewItemData(
            text=_decode_utf16_z(raw_text),
            state=int(out_tv.state),
            c_children=int(out_tv.cChildren),
        )


def _walk_parent_chain(
    reader: CrossProcessReader,
    hwnd: int,
    hitem: int,
    *,
    max_depth: int = MAX_TREE_DEPTH,
) -> tuple[int, int]:
    """Walk TVGN_PARENT up to `max_depth` steps to compute 1-based level and direct parent.

    Returns (level_1_based, direct_parent_hitem).
    """
    depth = 0
    direct_parent = 0
    cur = hitem
    visited = {hitem}

    while depth < max_depth:
        parent = _send_message_timeout_value(
            reader, hwnd, TVM_GETNEXTITEM, TVGN_PARENT, cur
        )
        if not parent or parent in visited:
            break
        if depth == 0:
            direct_parent = parent
        depth += 1
        visited.add(parent)
        cur = parent

    return depth + 1, direct_parent


def read_treeview_focus(
    hwnd: int,
    reader: Optional[CrossProcessReader] = None,
    *,
    pid: Optional[int] = None,
    max_chars: int = DEFAULT_MAX_CHARS,
) -> Win32ControlInfo:
    """Read the focused/selected node of a SysTreeView32 control into Win32ControlInfo.

    Level is 1-based (root items = level 1, direct children of root = level 2, ...).
    `value` holds the direct parent node's name when a parent exists, else None.
    """
    if not hwnd or hwnd <= 0:
        raise ValueError(f"Invalid window handle: {hwnd}")

    active_reader = reader or CrossProcessReader()
    total_count = _send_message_timeout_value(active_reader, hwnd, TVM_GETCOUNT, 0, 0)
    if total_count <= 0:
        return Win32ControlInfo(
            name="",
            role="treeview",
            value=None,
            states=["empty"],
            position={"index": 0, "total": 0},
            parent_hwnd=hwnd,
            child_count=0,
            focusable=True,
            actionable=True,
            source="win32",
        )

    hitem = _send_message_timeout_value(
        active_reader, hwnd, TVM_GETNEXTITEM, TVGN_CARET, 0
    )
    if not hitem:
        return Win32ControlInfo(
            name="",
            role="treeview",
            value=None,
            states=["no_selection"],
            position={"index": 0, "total": total_count},
            parent_hwnd=hwnd,
            child_count=total_count,
            focusable=True,
            actionable=True,
            source="win32",
        )

    target_pid = pid if pid is not None else active_reader.get_window_pid(hwnd)
    item = _read_treeview_item(
        active_reader, hwnd, hitem, pid=target_pid, max_chars=max_chars
    )

    msg_state = _send_message_timeout_value(
        active_reader, hwnd, TVM_GETITEMSTATE, hitem, TREEVIEW_STATE_MASK
    )
    combined_state = item.state | msg_state

    child_hitem = _send_message_timeout_value(
        active_reader, hwnd, TVM_GETNEXTITEM, TVGN_CHILD, hitem
    )
    has_children = bool(child_hitem) or (item.c_children > 0)

    level, direct_parent = _walk_parent_chain(
        active_reader, hwnd, hitem, max_depth=MAX_TREE_DEPTH
    )

    parent_name: Optional[str] = None
    if direct_parent:
        parent_item = _read_treeview_item(
            active_reader, hwnd, direct_parent, pid=target_pid, max_chars=max_chars
        )
        if parent_item.text:
            parent_name = parent_item.text

    states: list[str] = []
    if has_children:
        if combined_state & TVIS_EXPANDED:
            states.append("expanded")
        else:
            states.append("collapsed")

    state_image = (combined_state & TVIS_STATEIMAGEMASK) >> 12
    if state_image == 2:
        states.append("checked")
    elif state_image == 1:
        states.append("unchecked")

    if combined_state & TVIS_SELECTED:
        states.append("selected")

    states.append(f"level:{level}")

    child_count = item.c_children if item.c_children > 0 else (1 if has_children else 0)

    return Win32ControlInfo(
        name=item.text,
        role="treeviewitem",
        value=parent_name,
        states=states,
        position={"index": level, "total": total_count},
        parent_hwnd=hwnd,
        child_count=child_count,
        focusable=True,
        actionable=True,
        source="win32",
    )


def _extract_level(info: Win32ControlInfo) -> Optional[int]:
    for st in info.states:
        if st.startswith("level:"):
            raw = st.split(":", 1)[1]
            if raw.isdigit():
                return int(raw)
    if isinstance(info.position, dict) and info.position.get("index", 0) > 0:
        return int(info.position["index"])
    if isinstance(info.position, (tuple, list)) and len(info.position) >= 1 and info.position[0] > 0:
        return int(info.position[0])
    return None


def format_treeview_speech(info: Win32ControlInfo) -> str:
    """Format a TreeView Win32ControlInfo into concise, clear Vietnamese speech."""
    states = set(info.states)
    if "empty" in states:
        return "Danh sách cây trống."
    if "no_selection" in states or (info.role == "treeview" and not info.name):
        return "Danh sách cây, chưa có mục nào được chọn."

    parts: list[str] = [info.name if info.name else "Mục không tên"]

    if "expanded" in states:
        parts.append("đã mở rộng")
    elif "collapsed" in states:
        parts.append("đã thu gọn")

    if "checked" in states:
        parts.append("đã đánh dấu")
    elif "unchecked" in states:
        parts.append("chưa đánh dấu")

    if "selected" in states:
        parts.append("đã chọn")

    level = _extract_level(info)
    if level is not None and level > 0:
        parts.append(f"cấp {level}")

    if info.value:
        parts.append(f"trong {info.value}")

    return ", ".join(parts) + "."
