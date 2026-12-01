#!/usr/bin/env python3
# SPDX-License-Identifier: MIT
"""Unit tests for runtime-nvda/win32_listview.py."""
from __future__ import annotations

import ctypes
import json
import subprocess
import unittest

import win32_listview as lv
import win32_xproc as xproc
from winlator_safe_query import Win32ControlInfo


class _FakeKernel32:
    """In-memory mock of kernel32.dll supporting RemoteMemoryGuard."""

    def __init__(self) -> None:
        self.last_error = 0
        self.memory: dict[int, bytearray] = {}
        self._next_addr = 0x30000000

    def GetLastError(self) -> int:
        return self.last_error

    def OpenProcess(self, access: int, inherit: bool, pid: int) -> int:
        return 0x2222

    def CloseHandle(self, handle: int) -> int:
        return 1

    def VirtualAllocEx(
        self, h_proc: int, lp_addr: object, size: int, alloc_type: int, protect: int
    ) -> int:
        addr = self._next_addr
        self._next_addr += 0x10000
        self.memory[addr] = bytearray(size)
        return addr

    def VirtualFreeEx(
        self, h_proc: int, lp_addr: int, size: int, free_type: int
    ) -> int:
        self.memory.pop(lp_addr, None)
        return 1

    def WriteProcessMemory(
        self, h_proc: int, lp_base: int, buf, size: int, p_written
    ) -> int:
        base, offset = self._locate(lp_base)
        raw = ctypes.string_at(buf, size)
        self.memory[base][offset : offset + size] = raw
        if p_written:
            ctypes.cast(p_written, ctypes.POINTER(ctypes.c_size_t))[0] = size
        return 1

    def ReadProcessMemory(
        self, h_proc: int, lp_base: int, buf, size: int, p_read
    ) -> int:
        base, offset = self._locate(lp_base)
        chunk = bytes(self.memory[base][offset : offset + size])
        ctypes.memmove(buf, chunk, len(chunk))
        if p_read:
            ctypes.cast(p_read, ctypes.POINTER(ctypes.c_size_t))[0] = len(chunk)
        return 1

    def _locate(self, addr: int) -> tuple[int, int]:
        for base, buf in self.memory.items():
            if base <= addr < base + len(buf):
                return base, addr - base
        raise AssertionError(f"Address {addr:#x} not found in mock remote memory")


class _FakeListViewUser32:
    """In-memory mock of user32.dll for SysListView32 + SysHeader32."""

    def __init__(
        self,
        k32: _FakeKernel32,
        *,
        hwnd: int = 0x1001,
        header_hwnd: int = 0x2001,
        pid: int = 4242,
        arch: str = "x64",
        style: int = lv.LVS_REPORT,
        view_mode: int = lv.LV_VIEW_DETAILS,
        items: list[list[str]] | None = None,
        headers: list[str] | None = None,
        focused_index: int = -1,
        selected_indices: set[int] | None = None,
        checkbox_states: dict[int, int] | None = None,
        lresult_bits: int = 64,
        timeout_msg: int | None = None,
    ) -> None:
        self.k32 = k32
        self.hwnd = hwnd
        self.header_hwnd = header_hwnd
        self.pid = pid
        self.arch = arch
        self.style = style
        self.view_mode = view_mode
        self.items = items if items is not None else []
        self.headers = headers if headers is not None else []
        self.focused_index = focused_index
        self.selected_indices = set(selected_indices) if selected_indices is not None else set()
        self.checkbox_states = dict(checkbox_states) if checkbox_states is not None else {}
        self.lresult_bits = lresult_bits
        self.timeout_msg = timeout_msg
        self.messages: list[tuple[int, int, int, int]] = []

    def _mask_lresult(self, val: int) -> int:
        if self.lresult_bits == 32:
            return val & 0xFFFFFFFF
        return val & 0xFFFFFFFFFFFFFFFF

    def GetWindowThreadProcessId(self, hwnd: int, p_pid) -> int:
        if hwnd in (self.hwnd, self.header_hwnd):
            ctypes.cast(p_pid, ctypes.POINTER(ctypes.c_uint32))[0] = self.pid
            return 1
        return 0

    def GetWindowLongW(self, hwnd: int, index: int) -> int:
        if hwnd == self.hwnd and index == lv.GWL_STYLE:
            return self.style
        return 0

    def SendMessageTimeoutW(
        self, hwnd: int, msg: int, wparam: int, lparam: int, flags: int, timeout: int, p_result
    ) -> int:
        self.messages.append((hwnd, msg, wparam, lparam))
        if self.timeout_msg is not None and msg == self.timeout_msg:
            self.k32.last_error = xproc.ERROR_TIMEOUT
            return 0

        res = 0
        if hwnd == self.hwnd:
            if msg == lv.LVM_GETITEMCOUNT:
                res = len(self.items)
            elif msg == lv.LVM_GETNEXTITEM:
                start = lv._to_signed_int32(wparam)
                if lparam & lv.LVNI_FOCUSED:
                    res = (
                        self.focused_index
                        if self.focused_index > start and 0 <= self.focused_index < len(self.items)
                        else self._mask_lresult(-1)
                    )
                elif lparam & lv.LVNI_SELECTED:
                    candidates = sorted(
                        i for i in self.selected_indices if i > start and 0 <= i < len(self.items)
                    )
                    res = candidates[0] if candidates else self._mask_lresult(-1)
                else:
                    nxt = start + 1
                    res = nxt if 0 <= nxt < len(self.items) else self._mask_lresult(-1)
            elif msg == lv.LVM_GETSELECTEDCOUNT:
                res = len([i for i in self.selected_indices if 0 <= i < len(self.items)])
            elif msg == lv.LVM_GETITEMSTATE:
                idx = lv._to_signed_int32(wparam)
                state = 0
                if 0 <= idx < len(self.items):
                    if idx == self.focused_index:
                        state |= lv.LVIS_FOCUSED
                    if idx in self.selected_indices:
                        state |= lv.LVIS_SELECTED
                    cb = self.checkbox_states.get(idx, 0)
                    state |= (cb & 0xF) << 12
                res = state & lparam
            elif msg == lv.LVM_GETHEADER:
                res = self.header_hwnd
            elif msg == lv.LVM_GETVIEW:
                res = self.view_mode
            elif msg == xproc.LVM_GETITEMTEXTW:
                struct_cls = xproc.LVITEMW_64 if self.arch == "x64" else xproc.LVITEMW_32
                base, off = self.k32._locate(lparam)
                raw = bytes(self.k32.memory[base][off : off + ctypes.sizeof(struct_cls)])
                item = struct_cls.from_buffer_copy(raw)
                text = ""
                if 0 <= item.iItem < len(self.items):
                    row = self.items[item.iItem]
                    if 0 <= item.iSubItem < len(row):
                        text = row[item.iSubItem]
                encoded = (text[: max(0, item.cchTextMax - 1)] + "\x00").encode("utf-16-le")
                t_base, t_off = self.k32._locate(item.pszText)
                self.k32.memory[t_base][t_off : t_off + len(encoded)] = encoded
                res = len(text)
        elif hwnd == self.header_hwnd:
            if msg == lv.HDM_GETITEMCOUNT:
                res = len(self.headers)
            elif msg == xproc.HDM_GETITEMW:
                struct_cls = xproc.HDITEMW_64 if self.arch == "x64" else xproc.HDITEMW_32
                base, off = self.k32._locate(lparam)
                raw = bytes(self.k32.memory[base][off : off + ctypes.sizeof(struct_cls)])
                hd = struct_cls.from_buffer_copy(raw)
                text = self.headers[wparam] if 0 <= wparam < len(self.headers) else ""
                encoded = (text[: max(0, hd.cchTextMax - 1)] + "\x00").encode("utf-16-le")
                t_base, t_off = self.k32._locate(hd.pszText)
                self.k32.memory[t_base][t_off : t_off + len(encoded)] = encoded
                res = 1

        ctypes.cast(p_result, ctypes.POINTER(ctypes.c_size_t))[0] = res
        return 1


def _make_reader_and_api(user32: _FakeListViewUser32, *, current_arch: str = "x64", target_arch: str = "x64"):
    api = xproc.Win32API(kernel32=user32.k32, user32=user32)
    reader = xproc.CrossProcessReader(
        api=api,
        current_arch_fn=lambda: current_arch,
        target_arch_fn=lambda _pid: target_arch,
    )
    return reader, api


class Win32ListViewTests(unittest.TestCase):
    def test_empty_list(self) -> None:
        k32 = _FakeKernel32()
        u32 = _FakeListViewUser32(k32, items=[], headers=["Tên", "Kích thước"])
        reader, api = _make_reader_and_api(u32)

        info = lv.read_listview_focus(u32.hwnd, reader=reader, api=api)
        self.assertIsInstance(info, Win32ControlInfo)
        self.assertEqual(info.role, "list")
        self.assertEqual(info.child_count, 0)
        self.assertIsNone(info.position)
        self.assertFalse(info.actionable)
        self.assertIn("empty", info.states)
        self.assertEqual(lv.format_listview_speech(info), "Danh sách trống")

    def test_no_focus_and_no_selection_does_not_default_to_item_zero(self) -> None:
        k32 = _FakeKernel32()
        u32 = _FakeListViewUser32(
            k32,
            items=[["Item A", "10 KB"], ["Item B", "20 KB"]],
            headers=["Tên", "Kích thước"],
            focused_index=-1,
            selected_indices=set(),
            lresult_bits=32,
        )
        reader, api = _make_reader_and_api(u32, current_arch="x86", target_arch="x86")

        info = lv.read_listview_focus(u32.hwnd, reader=reader, api=api)
        self.assertEqual(info.role, "list")
        self.assertEqual(info.name, "")
        self.assertEqual(info.child_count, 2)
        self.assertIsNone(info.position)
        self.assertIn("no_selection", info.states)
        self.assertEqual(lv.format_listview_speech(info), "Chưa chọn mục nào")

    def test_single_item_list_report_view(self) -> None:
        k32 = _FakeKernel32()
        u32 = _FakeListViewUser32(
            k32,
            items=[["bao_cao.pdf", "120 KB", "PDF"]],
            headers=["Tên", "Kích thước", "Loại"],
            focused_index=0,
            selected_indices={0},
        )
        reader, api = _make_reader_and_api(u32)

        info = lv.read_listview_focus(u32.hwnd, reader=reader, api=api)
        self.assertEqual(info.role, "listitem")
        self.assertEqual(info.name, "bao_cao.pdf")
        self.assertEqual(info.value, "Kích thước: 120 KB; Loại: PDF")
        self.assertEqual(info.position, (1, 1))
        self.assertEqual(info.child_count, 1)
        self.assertIn("focused", info.states)
        self.assertIn("selected", info.states)
        self.assertEqual(
            lv.format_listview_speech(info),
            "bao_cao.pdf, Kích thước: 120 KB; Loại: PDF, Mục 1 trên 1",
        )

    def test_focused_unselected_vs_selected(self) -> None:
        k32 = _FakeKernel32()
        u32 = _FakeListViewUser32(
            k32,
            items=[["File 1", "1 KB"], ["File 2", "2 KB"], ["File 3", "3 KB"]],
            headers=["Tên", "Kích thước"],
            focused_index=2,
            selected_indices={0},
        )
        reader, api = _make_reader_and_api(u32)

        info = lv.read_listview_focus(u32.hwnd, reader=reader, api=api)
        self.assertEqual(info.name, "File 3")
        self.assertEqual(info.position, (3, 3))
        self.assertIn("focused", info.states)
        self.assertIn("unselected", info.states)
        self.assertNotIn("selected", info.states)
        self.assertEqual(
            lv.format_listview_speech(info),
            "File 3, Kích thước: 3 KB, chưa chọn, Mục 3 trên 3",
        )

    def test_selected_without_focus(self) -> None:
        k32 = _FakeKernel32()
        u32 = _FakeListViewUser32(
            k32,
            items=[["Alpha"], ["Beta"]],
            headers=["Tên"],
            focused_index=-1,
            selected_indices={1},
        )
        reader, api = _make_reader_and_api(u32)

        info = lv.read_listview_focus(u32.hwnd, reader=reader, api=api)
        self.assertEqual(info.name, "Beta")
        self.assertEqual(info.position, (2, 2))
        self.assertIn("selected", info.states)
        self.assertNotIn("focused", info.states)
        self.assertEqual(lv.format_listview_speech(info), "Beta, Mục 2 trên 2")

    def test_multiselect_count(self) -> None:
        k32 = _FakeKernel32()
        u32 = _FakeListViewUser32(
            k32,
            items=[["A"], ["B"], ["C"], ["D"]],
            headers=["Tên"],
            focused_index=1,
            selected_indices={0, 1, 3},
        )
        reader, api = _make_reader_and_api(u32)

        info = lv.read_listview_focus(u32.hwnd, reader=reader, api=api)
        self.assertIn("selected_count:3", info.states)
        self.assertEqual(
            lv.format_listview_speech(info),
            "B, đã chọn 3 mục, Mục 2 trên 4",
        )

    def test_checkbox_checked_and_unchecked(self) -> None:
        k32 = _FakeKernel32()
        u32_checked = _FakeListViewUser32(
            k32,
            items=[["Tùy chọn 1"], ["Tùy chọn 2"]],
            headers=["Mục"],
            focused_index=0,
            selected_indices={0},
            checkbox_states={0: 2, 1: 1},
        )
        reader, api = _make_reader_and_api(u32_checked)
        info_checked = lv.read_listview_focus(u32_checked.hwnd, reader=reader, api=api)
        self.assertIn("checked", info_checked.states)
        self.assertEqual(
            lv.format_listview_speech(info_checked),
            "Tùy chọn 1, đã đánh dấu, Mục 1 trên 2",
        )

        u32_checked.focused_index = 1
        u32_checked.selected_indices = {1}
        info_unchecked = lv.read_listview_focus(u32_checked.hwnd, reader=reader, api=api)
        self.assertIn("unchecked", info_unchecked.states)
        self.assertEqual(
            lv.format_listview_speech(info_unchecked),
            "Tùy chọn 2, chưa đánh dấu, Mục 2 trên 2",
        )

    def test_max_16_columns_enforced(self) -> None:
        k32 = _FakeKernel32()
        headers = [f"Col{i}" for i in range(20)]
        row = [f"Val{i}" for i in range(20)]
        u32 = _FakeListViewUser32(
            k32,
            items=[row],
            headers=headers,
            focused_index=0,
            selected_indices={0},
        )
        reader, api = _make_reader_and_api(u32)

        info = lv.read_listview_focus(u32.hwnd, reader=reader, api=api)
        self.assertEqual(info.name, "Val0")
        assert info.value is not None
        self.assertIn("Col15: Val15", info.value)
        self.assertNotIn("Col16", info.value)

    def test_list_and_icon_views_skip_extra_columns(self) -> None:
        k32 = _FakeKernel32()
        u32 = _FakeListViewUser32(
            k32,
            style=lv.LVS_LIST,
            view_mode=lv.LV_VIEW_LIST,
            items=[["Desktop", "Folder"]],
            headers=["Name", "Type"],
            focused_index=0,
            selected_indices={0},
        )
        reader, api = _make_reader_and_api(u32)

        info = lv.read_listview_focus(u32.hwnd, reader=reader, api=api)
        self.assertEqual(info.name, "Desktop")
        self.assertIsNone(info.value)
        self.assertIn("view:list", info.states)
        self.assertEqual(lv.format_listview_speech(info), "Desktop, Mục 1 trên 1")

    def test_comctl_v5_report_style_fallback_when_getview_returns_zero(self) -> None:
        k32 = _FakeKernel32()
        u32 = _FakeListViewUser32(
            k32,
            style=lv.LVS_REPORT,
            view_mode=0,  # ComCtl32 v5 returns 0 for LVM_GETVIEW
            items=[["notes.txt", "4 KB"]],
            headers=["Tên", "Kích thước"],
            focused_index=0,
            selected_indices={0},
        )
        reader, api = _make_reader_and_api(u32)

        info = lv.read_listview_focus(u32.hwnd, reader=reader, api=api)
        self.assertIn("view:details", info.states)
        self.assertEqual(info.value, "Kích thước: 4 KB")

    def test_virtual_list_ownerdata(self) -> None:
        k32 = _FakeKernel32()
        u32 = _FakeListViewUser32(
            k32,
            style=lv.LVS_REPORT | lv.LVS_OWNERDATA,
            view_mode=lv.LV_VIEW_DETAILS,
            items=[["Row 0", "OK"], ["Row 1", "Pending"]],
            headers=["ID", "Status"],
            focused_index=1,
            selected_indices={1},
        )
        reader, api = _make_reader_and_api(u32)

        info = lv.read_listview_focus(u32.hwnd, reader=reader, api=api)
        self.assertIn("virtual", info.states)
        self.assertEqual(info.name, "Row 1")
        self.assertEqual(info.value, "Status: Pending")
        self.assertEqual(info.position, (2, 2))

    def test_cross_arch_reader_routing(self) -> None:
        k32 = _FakeKernel32()
        u32 = _FakeListViewUser32(
            k32,
            items=[["app32.exe", "32-bit"]],
            headers=["Tên", "Kiến trúc"],
            focused_index=0,
            selected_indices={0},
        )
        api = xproc.Win32API(kernel32=k32, user32=u32)
        helper_calls: list[dict[str, object]] = []

        def fake_subprocess(cmd, **kwargs):
            payload = json.loads(kwargs["input"])
            helper_calls.append(payload)
            if payload["op"] == "listview_item_text":
                text = u32.items[payload["item"]][payload["subitem"]]
            elif payload["op"] == "header_item_text":
                text = u32.headers[payload["index"]]
            else:
                text = ""
            return subprocess.CompletedProcess(cmd, 0, stdout=json.dumps({"text": text}), stderr="")

        reader = xproc.CrossProcessReader(
            api=api,
            helper_dir="/tmp",
            subprocess_runner=fake_subprocess,
            current_arch_fn=lambda: "x64",
            target_arch_fn=lambda _pid: "x86",
        )

        info = lv.read_listview_focus(u32.hwnd, reader=reader, api=api)
        self.assertEqual(info.name, "app32.exe")
        self.assertEqual(info.value, "Kiến trúc: 32-bit")
        self.assertEqual(len(helper_calls), 3)  # col0, col1, header1

    def test_timeout_and_invalid_hwnd(self) -> None:
        k32 = _FakeKernel32()
        u32 = _FakeListViewUser32(k32, timeout_msg=lv.LVM_GETITEMCOUNT)
        reader, api = _make_reader_and_api(u32)

        with self.assertRaises(TimeoutError):
            lv.read_listview_focus(u32.hwnd, reader=reader, api=api)

        with self.assertRaises(ValueError):
            lv.read_listview_focus(0, reader=reader, api=api)


if __name__ == "__main__":
    unittest.main()
