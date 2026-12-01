#!/usr/bin/env python3
# SPDX-License-Identifier: MIT
"""Unit tests for runtime-nvda/win32_treeview.py."""
from __future__ import annotations

import ctypes
import json
import subprocess
import unittest
from dataclasses import dataclass

import win32_treeview as tv
import win32_xproc as xproc


@dataclass
class _Node:
    hitem: int
    text: str
    parent: int = 0
    first_child: int = 0
    c_children: int = 0
    state: int = 0


class _FakeKernel32:
    """In-memory mock of kernel32.dll for same-arch and timeout tests."""

    def __init__(self) -> None:
        self.last_error = 0
        self.memory: dict[int, bytearray] = {}
        self._next_addr = 0x30000000
        self.alloc_calls: list[int] = []
        self.free_calls: list[int] = []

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
        self.alloc_calls.append(addr)
        return addr

    def VirtualFreeEx(
        self, h_proc: int, lp_addr: int, size: int, free_type: int
    ) -> int:
        self.free_calls.append(lp_addr)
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


class _FakeTreeUser32:
    """In-memory mock of user32.dll for SysTreeView32 messages."""

    def __init__(
        self,
        k32: _FakeKernel32,
        *,
        pid: int = 5151,
        nodes: dict[int, _Node] | None = None,
        caret_hitem: int = 0,
        total_count: int | None = None,
        timeout_on_msg: int | None = None,
        arch: str | None = None,
    ) -> None:
        self.k32 = k32
        self.pid = pid
        self.nodes = nodes or {}
        self.caret_hitem = caret_hitem
        self.total_count = len(self.nodes) if total_count is None else total_count
        self.timeout_on_msg = timeout_on_msg
        self.arch = arch or xproc.detect_current_arch()
        self.send_calls: list[tuple[int, int, int, int, int, int]] = []

    def GetWindowThreadProcessId(self, hwnd: int, p_pid) -> int:
        ctypes.cast(p_pid, ctypes.POINTER(ctypes.c_uint32))[0] = self.pid
        return 1

    def SendMessageTimeoutW(
        self,
        hwnd: int,
        msg: int,
        wparam: int,
        lparam: int,
        flags: int,
        timeout_ms: int,
        p_res,
    ) -> int:
        self.send_calls.append((hwnd, msg, wparam, lparam, flags, timeout_ms))
        if self.timeout_on_msg is not None and msg == self.timeout_on_msg:
            self.k32.last_error = xproc.ERROR_TIMEOUT
            return 0

        res = 0
        if msg == tv.TVM_GETCOUNT:
            res = self.total_count
        elif msg == tv.TVM_GETNEXTITEM:
            if wparam == tv.TVGN_CARET:
                res = self.caret_hitem
            elif wparam == tv.TVGN_PARENT:
                node = self.nodes.get(lparam)
                res = node.parent if node else 0
            elif wparam == tv.TVGN_CHILD:
                node = self.nodes.get(lparam)
                res = node.first_child if node else 0
        elif msg == tv.TVM_GETITEMSTATE:
            node = self.nodes.get(wparam)
            if node:
                res = node.state & lparam
        elif msg == xproc.TVM_GETITEMW:
            cls = xproc.TVITEMW_64 if self.arch == "x64" else xproc.TVITEMW_32
            base, off = self.k32._locate(lparam)
            struct_size = ctypes.sizeof(cls)
            req = cls.from_buffer_copy(bytes(self.k32.memory[base][off : off + struct_size]))
            node = self.nodes.get(req.hItem)
            if node:
                req.state = node.state & req.stateMask
                req.cChildren = node.c_children
                self.k32.memory[base][off : off + struct_size] = bytes(req)
                encoded = (node.text + "\x00").encode("utf-16-le")
                tbase, toff = self.k32._locate(req.pszText)
                self.k32.memory[tbase][toff : toff + len(encoded)] = encoded
                res = 1

        ctypes.cast(p_res, ctypes.POINTER(ctypes.c_size_t))[0] = res
        return 1


def _make_reader(
    k32: _FakeKernel32,
    u32: _FakeTreeUser32,
    *,
    current_arch: str | None = None,
    target_arch: str | None = None,
    subprocess_runner=None,
) -> xproc.CrossProcessReader:
    cur = current_arch or xproc.detect_current_arch()
    tgt = target_arch or cur
    return xproc.CrossProcessReader(
        api=xproc.Win32API(kernel32=k32, user32=u32),
        current_arch_fn=lambda: cur,
        target_arch_fn=lambda _pid: tgt,
        subprocess_runner=subprocess_runner,
    )


class TestWin32TreeView(unittest.TestCase):
    def setUp(self) -> None:
        xproc.RemoteMemoryGuard.leaked_on_timeout.clear()

    def test_invalid_hwnd_raises_value_error(self) -> None:
        with self.assertRaises(ValueError):
            tv.read_treeview_focus(0)
        with self.assertRaises(ValueError):
            tv.read_treeview_focus(-10)

    def test_empty_tree(self) -> None:
        k32 = _FakeKernel32()
        u32 = _FakeTreeUser32(k32, nodes={}, caret_hitem=0, total_count=0)
        reader = _make_reader(k32, u32)

        info = tv.read_treeview_focus(0x1001, reader=reader)
        self.assertEqual(info.role, "treeview")
        self.assertEqual(info.name, "")
        self.assertIn("empty", info.states)
        self.assertEqual(info.position, {"index": 0, "total": 0})
        self.assertEqual(tv.format_treeview_speech(info), "Danh sách cây trống.")

    def test_no_selection_in_non_empty_tree(self) -> None:
        k32 = _FakeKernel32()
        nodes = {0x10: _Node(0x10, "Root")}
        u32 = _FakeTreeUser32(k32, nodes=nodes, caret_hitem=0, total_count=1)
        reader = _make_reader(k32, u32)

        info = tv.read_treeview_focus(0x1002, reader=reader)
        self.assertEqual(info.role, "treeview")
        self.assertIn("no_selection", info.states)
        self.assertEqual(info.position, {"index": 0, "total": 1})
        self.assertEqual(
            tv.format_treeview_speech(info),
            "Danh sách cây, chưa có mục nào được chọn.",
        )

    def test_leaf_node_at_root_has_no_expand_or_parent(self) -> None:
        k32 = _FakeKernel32()
        nodes = {
            0x10: _Node(0x10, "readme.txt", parent=0, first_child=0, c_children=0, state=tv.TVIS_SELECTED),
        }
        u32 = _FakeTreeUser32(k32, nodes=nodes, caret_hitem=0x10)
        reader = _make_reader(k32, u32)

        info = tv.read_treeview_focus(0x1003, reader=reader)
        self.assertEqual(info.name, "readme.txt")
        self.assertEqual(info.role, "treeviewitem")
        self.assertIsNone(info.value)
        self.assertIn("selected", info.states)
        self.assertIn("level:1", info.states)
        self.assertNotIn("expanded", info.states)
        self.assertNotIn("collapsed", info.states)
        self.assertNotIn("checked", info.states)
        self.assertNotIn("unchecked", info.states)
        self.assertEqual(info.child_count, 0)
        self.assertEqual(tv.format_treeview_speech(info), "readme.txt, đã chọn, cấp 1.")
        json.dumps(info.to_dict())

    def test_expanded_node_detected_via_tvgn_child(self) -> None:
        k32 = _FakeKernel32()
        nodes = {
            0x10: _Node(
                0x10,
                "This PC",
                parent=0,
                first_child=0x20,
                c_children=0,  # cChildren is 0, but TVGN_CHILD != 0
                state=tv.TVIS_EXPANDED | tv.TVIS_SELECTED,
            ),
            0x20: _Node(0x20, "C:", parent=0x10),
        }
        u32 = _FakeTreeUser32(k32, nodes=nodes, caret_hitem=0x10)
        reader = _make_reader(k32, u32)

        info = tv.read_treeview_focus(0x1004, reader=reader)
        self.assertIn("expanded", info.states)
        self.assertNotIn("collapsed", info.states)
        self.assertEqual(info.child_count, 1)
        self.assertEqual(
            tv.format_treeview_speech(info),
            "This PC, đã mở rộng, đã chọn, cấp 1.",
        )

    def test_collapsed_node_detected_via_cchildren(self) -> None:
        k32 = _FakeKernel32()
        nodes = {
            0x10: _Node(0x10, "Root"),
            0x20: _Node(
                0x20,
                "Documents",
                parent=0x10,
                first_child=0,  # Lazy tree: no child handles yet, cChildren > 0
                c_children=3,
                state=tv.TVIS_SELECTED | (2 << 12),  # checked
            ),
        }
        u32 = _FakeTreeUser32(k32, nodes=nodes, caret_hitem=0x20)
        reader = _make_reader(k32, u32)

        info = tv.read_treeview_focus(0x1005, reader=reader)
        self.assertEqual(info.name, "Documents")
        self.assertEqual(info.value, "Root")
        self.assertIn("collapsed", info.states)
        self.assertIn("checked", info.states)
        self.assertIn("selected", info.states)
        self.assertIn("level:2", info.states)
        self.assertEqual(info.child_count, 3)
        self.assertEqual(
            tv.format_treeview_speech(info),
            "Documents, đã thu gọn, đã đánh dấu, đã chọn, cấp 2, trong Root.",
        )

    def test_unchecked_checkbox_and_three_level_hierarchy(self) -> None:
        k32 = _FakeKernel32()
        nodes = {
            0x1: _Node(0x1, "Cài đặt", first_child=0x2),
            0x2: _Node(0x2, "Âm thanh", parent=0x1, first_child=0x3),
            0x3: _Node(
                0x3,
                "Đọc thông báo",
                parent=0x2,
                first_child=0,
                c_children=0,
                state=(1 << 12),  # unchecked, not selected
            ),
        }
        u32 = _FakeTreeUser32(k32, nodes=nodes, caret_hitem=0x3)
        reader = _make_reader(k32, u32)

        info = tv.read_treeview_focus(0x1006, reader=reader)
        self.assertEqual(info.value, "Âm thanh")
        self.assertIn("unchecked", info.states)
        self.assertIn("level:3", info.states)
        self.assertNotIn("selected", info.states)
        self.assertEqual(
            tv.format_treeview_speech(info),
            "Đọc thông báo, chưa đánh dấu, cấp 3, trong Âm thanh.",
        )

    def test_parent_walk_caps_at_32_steps_and_handles_cycles(self) -> None:
        k32 = _FakeKernel32()
        # 40-node deep chain: 1 -> 2 -> ... -> 40
        deep_nodes = {1: _Node(1, "Node 1", parent=0)}
        for i in range(2, 41):
            deep_nodes[i] = _Node(i, f"Node {i}", parent=i - 1)
        u32_deep = _FakeTreeUser32(k32, nodes=deep_nodes, caret_hitem=40)
        reader_deep = _make_reader(k32, u32_deep)

        info_deep = tv.read_treeview_focus(0x1007, reader=reader_deep)
        self.assertEqual(info_deep.position, {"index": 33, "total": 40})
        self.assertIn("level:33", info_deep.states)
        self.assertEqual(info_deep.value, "Node 39")

        # Cycle: 0xA <-> 0xB
        cycle_nodes = {
            0xA: _Node(0xA, "Alpha", parent=0xB),
            0xB: _Node(0xB, "Beta", parent=0xA),
        }
        u32_cycle = _FakeTreeUser32(k32, nodes=cycle_nodes, caret_hitem=0xA)
        reader_cycle = _make_reader(k32, u32_cycle)

        info_cycle = tv.read_treeview_focus(0x1008, reader=reader_cycle)
        self.assertEqual(info_cycle.position, {"index": 2, "total": 2})
        self.assertEqual(info_cycle.value, "Beta")

    def test_cross_arch_uses_helper_and_send_message_timeout(self) -> None:
        k32 = _FakeKernel32()
        nodes = {
            0x100: _Node(0x100, "Cha x86", first_child=0x200),
            0x200: _Node(
                0x200,
                "Con x86",
                parent=0x100,
                first_child=0x300,
                state=tv.TVIS_EXPANDED | tv.TVIS_SELECTED | (2 << 12),
            ),
            0x300: _Node(0x300, "Cháu x86", parent=0x200),
        }
        u32 = _FakeTreeUser32(k32, nodes=nodes, caret_hitem=0x200, arch="x86")

        helper_calls: list[dict] = []

        def fake_subprocess(cmd, **kwargs):
            payload = json.loads(kwargs["input"])
            helper_calls.append(payload)
            node = nodes[payload["hitem"]]
            return subprocess.CompletedProcess(
                cmd, 0, stdout=json.dumps({"ok": True, "text": node.text}), stderr=""
            )

        reader = _make_reader(
            k32,
            u32,
            current_arch="x64",
            target_arch="x86",
            subprocess_runner=fake_subprocess,
        )

        info = tv.read_treeview_focus(0x1009, reader=reader)
        self.assertEqual(info.name, "Con x86")
        self.assertEqual(info.value, "Cha x86")
        self.assertIn("expanded", info.states)
        self.assertIn("checked", info.states)
        self.assertIn("selected", info.states)
        self.assertIn("level:2", info.states)
        self.assertEqual(len(helper_calls), 2)
        self.assertEqual(helper_calls[0]["op"], "treeview_item_text")
        self.assertEqual(helper_calls[0]["hitem"], 0x200)
        self.assertEqual(helper_calls[1]["hitem"], 0x100)
        self.assertEqual(len(k32.alloc_calls), 0)

    def test_timeout_protection_on_tvm_getitemw_and_tvm_getcount(self) -> None:
        k32 = _FakeKernel32()
        nodes = {0x10: _Node(0x10, "Item")}
        u32_item_timeout = _FakeTreeUser32(
            k32, nodes=nodes, caret_hitem=0x10, timeout_on_msg=xproc.TVM_GETITEMW
        )
        reader = _make_reader(k32, u32_item_timeout)

        with self.assertRaises(TimeoutError):
            tv.read_treeview_focus(0x100A, reader=reader)
        self.assertEqual(len(xproc.RemoteMemoryGuard.leaked_on_timeout), 1)
        self.assertEqual(len(k32.free_calls), 0)

        u32_count_timeout = _FakeTreeUser32(
            k32, nodes=nodes, caret_hitem=0x10, timeout_on_msg=tv.TVM_GETCOUNT
        )
        reader2 = _make_reader(k32, u32_count_timeout)
        with self.assertRaises(TimeoutError):
            tv.read_treeview_focus(0x100B, reader=reader2)


if __name__ == "__main__":
    unittest.main()
