#!/usr/bin/env python3
"""Unit tests for runtime-nvda/win32_xproc.py."""
from __future__ import annotations

import ctypes
import json
from pathlib import Path
import subprocess
import unittest

import win32_xproc as xproc


class _FakeKernel32:
    """In-memory mock of kernel32.dll for Linux/unit-test execution."""

    def __init__(
        self,
        *,
        wow64_2_supported: bool = True,
        process_machine: int = 0,
        native_machine: int = xproc.IMAGE_FILE_MACHINE_AMD64,
        sys_arch: int = xproc.PROCESSOR_ARCHITECTURE_AMD64,
        is_wow64: bool = False,
    ) -> None:
        self.wow64_2_supported = wow64_2_supported
        self.process_machine = process_machine
        self.native_machine = native_machine
        self.sys_arch = sys_arch
        self.is_wow64 = is_wow64
        self.last_error = 0

        self.open_calls: list[tuple[int, bool, int]] = []
        self.close_calls: list[int] = []
        self.alloc_calls: list[tuple[int, object, int, int, int]] = []
        self.free_calls: list[tuple[int, int, int, int]] = []
        self.is_wow64_called = False
        self.memory: dict[int, bytearray] = {}
        self._next_addr = 0x20000000

    def GetLastError(self) -> int:
        return self.last_error

    def OpenProcess(self, access: int, inherit: bool, pid: int) -> int:
        self.open_calls.append((access, inherit, pid))
        return 0x1111

    def CloseHandle(self, handle: int) -> int:
        self.close_calls.append(handle)
        return 1

    def GetModuleHandleW(self, name: str) -> int:
        return 0x77000000 if name.lower() == "kernel32.dll" else 0

    def GetProcAddress(self, h_mod: int, proc_name: bytes):
        if proc_name == b"IsWow64Process2" and self.wow64_2_supported:
            def _is_wow64_2(h_proc, p_proc_machine, p_native_machine):
                ctypes.cast(p_proc_machine, ctypes.POINTER(ctypes.c_uint16))[0] = (
                    self.process_machine
                )
                ctypes.cast(p_native_machine, ctypes.POINTER(ctypes.c_uint16))[0] = (
                    self.native_machine
                )
                return 1

            return _is_wow64_2
        return 0

    def GetNativeSystemInfo(self, p_sys_info) -> None:
        info = ctypes.cast(p_sys_info, ctypes.POINTER(xproc.SYSTEM_INFO))[0]
        info.wProcessorArchitecture = self.sys_arch

    def IsWow64Process(self, h_proc: int, p_wow64) -> int:
        self.is_wow64_called = True
        ctypes.cast(p_wow64, ctypes.POINTER(ctypes.c_int32))[0] = (
            1 if self.is_wow64 else 0
        )
        return 1

    def VirtualAllocEx(
        self, h_proc: int, lp_addr: object, size: int, alloc_type: int, protect: int
    ) -> int:
        self.alloc_calls.append((h_proc, lp_addr, size, alloc_type, protect))
        addr = self._next_addr
        self._next_addr += 0x10000
        self.memory[addr] = bytearray(size)
        return addr

    def VirtualFreeEx(
        self, h_proc: int, lp_addr: int, size: int, free_type: int
    ) -> int:
        self.free_calls.append((h_proc, lp_addr, size, free_type))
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


class _FakeUser32:
    """In-memory mock of user32.dll for SendMessageTimeoutW tests."""

    def __init__(self, k32: _FakeKernel32, *, pid: int = 4242, timeout: bool = False) -> None:
        self.k32 = k32
        self.pid = pid
        self.timeout = timeout
        self.send_calls: list[tuple[int, int, int, int, int, int]] = []
        self.text_to_write = "Hello Winlator"
        self.tv_state = 0x0022
        self.tv_children = 1
        self.last_tv_mask = 0
        self.last_tv_state_mask = 0

    def GetWindowThreadProcessId(self, hwnd: int, p_pid) -> int:
        ctypes.cast(p_pid, ctypes.POINTER(ctypes.c_uint32))[0] = self.pid
        return 1

    def SendMessageTimeoutW(
        self, hwnd: int, msg: int, wparam: int, lparam: int, flags: int, timeout_ms: int, p_res
    ) -> int:
        self.send_calls.append((hwnd, msg, wparam, lparam, flags, timeout_ms))
        if self.timeout:
            self.k32.last_error = xproc.ERROR_TIMEOUT
            return 0

        encoded = (self.text_to_write + "\x00").encode("utf-16-le")
        if msg == xproc.LVM_GETITEMTEXTW:
            # Read pszText pointer from LVITEMW_64 or LVITEMW_32 depending on host
            cls = xproc.LVITEMW_64 if xproc.detect_current_arch() == "x64" else xproc.LVITEMW_32
            base, off = self.k32._locate(lparam)
            item = cls.from_buffer_copy(bytes(self.k32.memory[base][off : off + ctypes.sizeof(cls)]))
            tbase, toff = self.k32._locate(item.pszText)
            self.k32.memory[tbase][toff : toff + len(encoded)] = encoded
        elif msg == xproc.TVM_GETITEMW:
            cls = xproc.TVITEMW_64 if xproc.detect_current_arch() == "x64" else xproc.TVITEMW_32
            base, off = self.k32._locate(lparam)
            item = cls.from_buffer_copy(bytes(self.k32.memory[base][off : off + ctypes.sizeof(cls)]))
            self.last_tv_mask = item.mask
            self.last_tv_state_mask = item.stateMask
            if item.mask & xproc.TVIF_STATE:
                item.state = self.tv_state
            if item.mask & xproc.TVIF_CHILDREN:
                item.cChildren = self.tv_children
            self.k32.memory[base][off : off + ctypes.sizeof(cls)] = bytes(item)
            if item.mask & xproc.TVIF_TEXT:
                tbase, toff = self.k32._locate(item.pszText)
                self.k32.memory[tbase][toff : toff + len(encoded)] = encoded
        elif msg == xproc.TB_GETBUTTON:
            cls = xproc.TBBUTTON_64 if xproc.detect_current_arch() == "x64" else xproc.TBBUTTON_32
            btn = cls()
            btn.idCommand = 77
            base, off = self.k32._locate(lparam)
            self.k32.memory[base][off : off + ctypes.sizeof(cls)] = bytes(btn)
        elif msg == xproc.TB_GETBUTTONTEXTW:
            tbase, toff = self.k32._locate(lparam)
            self.k32.memory[tbase][toff : toff + len(encoded)] = encoded

        ctypes.cast(p_res, ctypes.POINTER(ctypes.c_size_t))[0] = len(self.text_to_write)
        return 1


class TestStructABISizes(unittest.TestCase):
    """Verify exact Windows x86 (32-bit) and x64 (64-bit) ABI struct sizes."""

    def test_32bit_struct_sizes(self) -> None:
        self.assertEqual(ctypes.sizeof(xproc.LVITEMW_32), 60)
        self.assertEqual(ctypes.sizeof(xproc.TVITEMW_32), 40)
        self.assertEqual(ctypes.sizeof(xproc.TCITEMW_32), 28)
        self.assertEqual(ctypes.sizeof(xproc.TBBUTTON_32), 20)
        self.assertEqual(ctypes.sizeof(xproc.HDITEMW_32), 48)

    def test_64bit_struct_sizes(self) -> None:
        self.assertEqual(ctypes.sizeof(xproc.LVITEMW_64), 88)
        self.assertEqual(ctypes.sizeof(xproc.TVITEMW_64), 56)
        self.assertEqual(ctypes.sizeof(xproc.TCITEMW_64), 40)
        self.assertEqual(ctypes.sizeof(xproc.TBBUTTON_64), 32)
        self.assertEqual(ctypes.sizeof(xproc.HDITEMW_64), 72)

    def test_critical_field_offsets(self) -> None:
        self.assertEqual(xproc.LVITEMW_64.pszText.offset, 24)
        self.assertEqual(xproc.TVITEMW_64.hItem.offset, 8)
        self.assertEqual(xproc.TVITEMW_64.pszText.offset, 24)
        self.assertEqual(xproc.TCITEMW_64.pszText.offset, 16)
        self.assertEqual(xproc.TBBUTTON_64.dwData.offset, 16)
        self.assertEqual(xproc.HDITEMW_64.pszText.offset, 8)


class TestDetectProcessArch(unittest.TestCase):
    """Verify IsWow64Process2 and Wine IsWow64Process fallback."""

    def test_is_wow64_process2_wow64_x86_on_x64(self) -> None:
        k32 = _FakeKernel32(
            wow64_2_supported=True,
            process_machine=xproc.IMAGE_FILE_MACHINE_I386,
            native_machine=xproc.IMAGE_FILE_MACHINE_AMD64,
        )
        arch = xproc.detect_process_arch(1234, api=xproc.Win32API(kernel32=k32))
        self.assertEqual(arch, "x86")
        self.assertFalse(k32.is_wow64_called)
        self.assertEqual(k32.close_calls, [0x1111])

    def test_is_wow64_process2_native_x64(self) -> None:
        k32 = _FakeKernel32(
            wow64_2_supported=True,
            process_machine=xproc.IMAGE_FILE_MACHINE_UNKNOWN,
            native_machine=xproc.IMAGE_FILE_MACHINE_AMD64,
        )
        arch = xproc.detect_process_arch(1234, api=xproc.Win32API(kernel32=k32))
        self.assertEqual(arch, "x64")

    def test_is_wow64_process2_native_x86_os(self) -> None:
        k32 = _FakeKernel32(
            wow64_2_supported=True,
            process_machine=xproc.IMAGE_FILE_MACHINE_UNKNOWN,
            native_machine=xproc.IMAGE_FILE_MACHINE_I386,
        )
        arch = xproc.detect_process_arch(1234, api=xproc.Win32API(kernel32=k32))
        self.assertEqual(arch, "x86")

    def test_fallback_is_wow64_true_returns_x86(self) -> None:
        k32 = _FakeKernel32(
            wow64_2_supported=False,
            sys_arch=xproc.PROCESSOR_ARCHITECTURE_AMD64,
            is_wow64=True,
        )
        arch = xproc.detect_process_arch(5678, api=xproc.Win32API(kernel32=k32))
        self.assertEqual(arch, "x86")
        self.assertTrue(k32.is_wow64_called)

    def test_fallback_is_wow64_false_on_x64_returns_x64(self) -> None:
        k32 = _FakeKernel32(
            wow64_2_supported=False,
            sys_arch=xproc.PROCESSOR_ARCHITECTURE_AMD64,
            is_wow64=False,
        )
        arch = xproc.detect_process_arch(5678, api=xproc.Win32API(kernel32=k32))
        self.assertEqual(arch, "x64")
        self.assertTrue(k32.is_wow64_called)

    def test_fallback_32bit_os_skips_is_wow64_and_returns_x86(self) -> None:
        k32 = _FakeKernel32(
            wow64_2_supported=False,
            sys_arch=xproc.PROCESSOR_ARCHITECTURE_INTEL,
            is_wow64=False,
        )
        arch = xproc.detect_process_arch(5678, api=xproc.Win32API(kernel32=k32))
        self.assertEqual(arch, "x86")
        self.assertFalse(k32.is_wow64_called)


class TestRemoteMemoryGuard(unittest.TestCase):
    """Verify minimal rights, 64KB cap, normal free, and leak-on-timeout."""

    def setUp(self) -> None:
        xproc.RemoteMemoryGuard.clear_stats()

    def test_minimal_permissions_and_free_on_success(self) -> None:
        k32 = _FakeKernel32()
        api = xproc.Win32API(kernel32=k32)
        with xproc.RemoteMemoryGuard(999, 256, api=api) as guard:
            guard.write(b"abc", offset=0)
            self.assertEqual(guard.read(3, offset=0), b"abc")

        self.assertEqual(k32.open_calls[0][0], 0x0400 | 0x0008 | 0x0010 | 0x0020)
        self.assertEqual(len(k32.free_calls), 1)
        self.assertEqual(k32.free_calls[0][3], xproc.MEM_RELEASE)
        self.assertEqual(k32.close_calls, [0x1111])
        self.assertTrue(guard.freed)
        self.assertEqual(len(xproc.RemoteMemoryGuard.leaked_on_timeout), 0)

    def test_timeout_skips_virtual_free_and_records_leak(self) -> None:
        k32 = _FakeKernel32()
        api = xproc.Win32API(kernel32=k32)
        with xproc.RemoteMemoryGuard(999, 512, api=api) as guard:
            addr = guard.address
            guard.mark_timed_out()

        self.assertEqual(len(k32.free_calls), 0)
        self.assertEqual(k32.close_calls, [0x1111])
        self.assertFalse(guard.freed)
        self.assertEqual(len(xproc.RemoteMemoryGuard.leaked_on_timeout), 1)
        leaked = xproc.RemoteMemoryGuard.leaked_on_timeout[0]
        self.assertEqual((leaked.pid, leaked.address, leaked.size), (999, addr, 512))

    def test_max_allocation_size_enforced(self) -> None:
        k32 = _FakeKernel32()
        api = xproc.Win32API(kernel32=k32)
        with self.assertRaises(ValueError):
            xproc.RemoteMemoryGuard(999, 65537, api=api)
        with self.assertRaises(ValueError):
            xproc.RemoteMemoryGuard(999, 0, api=api)

    def test_leaked_on_timeout_is_bounded_and_never_freed(self) -> None:
        k32 = _FakeKernel32()
        api = xproc.Win32API(kernel32=k32)
        total_timeouts = xproc.MAX_LEAKED_ALLOCATIONS + 25
        for i in range(total_timeouts):
            with xproc.RemoteMemoryGuard(1000 + (i % 3), 128, api=api) as guard:
                guard.mark_timed_out()

        self.assertEqual(len(k32.free_calls), 0)
        self.assertEqual(
            len(xproc.RemoteMemoryGuard.leaked_on_timeout),
            xproc.MAX_LEAKED_ALLOCATIONS,
        )
        stats = xproc.RemoteMemoryGuard.stats()
        self.assertEqual(stats["timeout_count"], total_timeouts)
        self.assertEqual(stats["leaked_count"], total_timeouts)
        self.assertEqual(stats["leaked_bytes"], total_timeouts * 128)
        self.assertEqual(stats["retained_leaks"], xproc.MAX_LEAKED_ALLOCATIONS)

    def test_per_pid_stats_tracking(self) -> None:
        k32 = _FakeKernel32()
        api = xproc.Win32API(kernel32=k32)
        with xproc.RemoteMemoryGuard(101, 256, api=api) as g1:
            g1.mark_timed_out()
        with xproc.RemoteMemoryGuard(101, 512, api=api) as g2:
            g2.mark_timed_out()
        with xproc.RemoteMemoryGuard(202, 128, api=api) as g3:
            g3.mark_timed_out()

        s101 = xproc.RemoteMemoryGuard.stats(101)
        self.assertEqual(s101["timeout_count"], 2)
        self.assertEqual(s101["leaked_count"], 2)
        self.assertEqual(s101["leaked_bytes"], 768)
        self.assertFalse(s101["tripped"])

        s202 = xproc.RemoteMemoryGuard.stats(202)
        self.assertEqual(s202["timeout_count"], 1)
        self.assertEqual(s202["leaked_bytes"], 128)


class TestCrossProcessReader(unittest.TestCase):
    """Verify helper routing on arch mismatch and direct read on arch match."""

    def setUp(self) -> None:
        xproc.RemoteMemoryGuard.clear_stats()

    def test_routes_to_x86_helper_when_64bit_reads_32bit(self) -> None:
        captured: list[tuple[list[str], dict]] = []

        def fake_runner(cmd, **kwargs):
            captured.append((cmd, kwargs))
            return subprocess.CompletedProcess(
                args=cmd, returncode=0, stdout=json.dumps({"text": "Item 32"}), stderr=""
            )

        k32 = _FakeKernel32()
        u32 = _FakeUser32(k32, pid=3232)
        reader = xproc.CrossProcessReader(
            api=xproc.Win32API(kernel32=k32, user32=u32),
            helper_dir=Path("/helpers"),
            timeout_ms=1500,
            subprocess_runner=fake_runner,
            current_arch_fn=lambda: "x64",
            target_arch_fn=lambda pid: "x86",
        )
        text = reader.read_listview_item_text(0x100, item=2, subitem=1)
        self.assertEqual(text, "Item 32")
        self.assertEqual(len(captured), 1)
        cmd, kwargs = captured[0]
        self.assertEqual(cmd, ["/helpers/winlator-xproc-x86.exe"])
        self.assertEqual(kwargs["creationflags"], xproc.CREATE_NO_WINDOW)
        self.assertEqual(kwargs["timeout"], 1.5)
        payload = json.loads(kwargs["input"])
        self.assertEqual(payload["op"], "listview_item_text")
        self.assertEqual(payload["pid"], 3232)

    def test_routes_to_x64_helper_when_32bit_reads_64bit(self) -> None:
        captured: list[tuple[list[str], dict]] = []

        def fake_runner(cmd, **kwargs):
            captured.append((cmd, kwargs))
            return subprocess.CompletedProcess(
                args=cmd, returncode=0, stdout=json.dumps({"text": "Node 64"}), stderr=""
            )

        k32 = _FakeKernel32()
        u32 = _FakeUser32(k32, pid=6464)
        reader = xproc.CrossProcessReader(
            api=xproc.Win32API(kernel32=k32, user32=u32),
            helper_dir=Path("/helpers"),
            timeout_ms=1000,
            subprocess_runner=fake_runner,
            current_arch_fn=lambda: "x86",
            target_arch_fn=lambda pid: "x64",
        )
        text = reader.read_treeview_item_text(0x200, hitem=0xABC)
        self.assertEqual(text, "Node 64")
        self.assertEqual(captured[0][0], ["/helpers/winlator-xproc-x64.exe"])
        self.assertEqual(captured[0][1]["creationflags"], xproc.CREATE_NO_WINDOW)

    def test_same_arch_direct_read_and_free(self) -> None:
        k32 = _FakeKernel32()
        u32 = _FakeUser32(k32, pid=4242, timeout=False)
        u32.text_to_write = "Direct Item"
        cur_arch = xproc.detect_current_arch()
        reader = xproc.CrossProcessReader(
            api=xproc.Win32API(kernel32=k32, user32=u32),
            current_arch_fn=lambda: cur_arch,
            target_arch_fn=lambda pid: cur_arch,
        )
        text = reader.read_listview_item_text(0x300, item=0)
        self.assertEqual(text, "Direct Item")
        self.assertEqual(len(u32.send_calls), 1)
        self.assertEqual(len(k32.free_calls), 1)
        self.assertEqual(len(xproc.RemoteMemoryGuard.leaked_on_timeout), 0)

    def test_same_arch_toolbar_read(self) -> None:
        k32 = _FakeKernel32()
        u32 = _FakeUser32(k32, pid=4242, timeout=False)
        u32.text_to_write = "Save"
        cur_arch = xproc.detect_current_arch()
        reader = xproc.CrossProcessReader(
            api=xproc.Win32API(kernel32=k32, user32=u32),
            current_arch_fn=lambda: cur_arch,
            target_arch_fn=lambda pid: cur_arch,
        )
        text = reader.read_toolbar_button_text(0x400, index=1)
        self.assertEqual(text, "Save")
        self.assertEqual(len(u32.send_calls), 2)
        self.assertEqual(u32.send_calls[1][2], 77)

    def test_same_arch_timeout_leaks_remote_memory_safely(self) -> None:
        k32 = _FakeKernel32()
        u32 = _FakeUser32(k32, pid=4242, timeout=True)
        cur_arch = xproc.detect_current_arch()
        reader = xproc.CrossProcessReader(
            api=xproc.Win32API(kernel32=k32, user32=u32),
            current_arch_fn=lambda: cur_arch,
            target_arch_fn=lambda pid: cur_arch,
        )
        with self.assertRaises(TimeoutError):
            reader.read_listview_item_text(0x300, item=0)

        self.assertEqual(len(k32.free_calls), 0)
        self.assertEqual(len(xproc.RemoteMemoryGuard.leaked_on_timeout), 1)
        self.assertEqual(xproc.RemoteMemoryGuard.leaked_on_timeout[0].pid, 4242)

    def test_same_arch_treeview_item_info(self) -> None:
        k32 = _FakeKernel32()
        u32 = _FakeUser32(k32, pid=4242, timeout=False)
        u32.text_to_write = "Documents"
        u32.tv_state = 0x0022
        u32.tv_children = 3
        cur_arch = xproc.detect_current_arch()
        reader = xproc.CrossProcessReader(
            api=xproc.Win32API(kernel32=k32, user32=u32),
            current_arch_fn=lambda: cur_arch,
            target_arch_fn=lambda pid: cur_arch,
        )
        info = reader.read_treeview_item_info(0x500, hitem=0x1234)
        self.assertEqual(
            info,
            {"text": "Documents", "state": 0x0022, "children": 3},
        )
        self.assertEqual(
            u32.last_tv_mask,
            xproc.TVIF_TEXT | xproc.TVIF_STATE | xproc.TVIF_CHILDREN | xproc.TVIF_HANDLE,
        )
        self.assertEqual(u32.last_tv_state_mask, 0xFFFF)
        self.assertEqual(len(k32.free_calls), 1)

    def test_cross_arch_treeview_item_info_routes_to_helper(self) -> None:
        captured: list[tuple[list[str], dict]] = []

        def fake_runner(cmd, **kwargs):
            captured.append((cmd, kwargs))
            return subprocess.CompletedProcess(
                args=cmd,
                returncode=0,
                stdout=json.dumps(
                    {"ok": True, "text": "Folder 32", "state": 0x0020, "children": 1}
                ),
                stderr="",
            )

        k32 = _FakeKernel32()
        u32 = _FakeUser32(k32, pid=3232)
        reader = xproc.CrossProcessReader(
            api=xproc.Win32API(kernel32=k32, user32=u32),
            helper_dir=Path("/helpers"),
            timeout_ms=1500,
            subprocess_runner=fake_runner,
            current_arch_fn=lambda: "x64",
            target_arch_fn=lambda pid: "x86",
        )
        info = reader.read_treeview_item_info(0x200, hitem=0xABC, max_chars=256)
        self.assertEqual(
            info,
            {"text": "Folder 32", "state": 0x0020, "children": 1},
        )
        self.assertEqual(len(captured), 1)
        cmd, kwargs = captured[0]
        self.assertEqual(cmd, ["/helpers/winlator-xproc-x86.exe"])
        payload = json.loads(kwargs["input"])
        self.assertEqual(payload["op"], "treeview_item_info")
        self.assertEqual(payload["hwnd"], 0x200)
        self.assertEqual(payload["hitem"], 0xABC)
        self.assertEqual(payload["pid"], 3232)
        self.assertEqual(payload["max_chars"], 256)

    def test_circuit_breaker_trips_after_3_timeouts_and_blocks_allocations(self) -> None:
        now = [100.0]
        k32 = _FakeKernel32()
        u32 = _FakeUser32(k32, pid=4242, timeout=True)
        cur_arch = xproc.detect_current_arch()
        reader = xproc.CrossProcessReader(
            api=xproc.Win32API(kernel32=k32, user32=u32),
            max_consecutive_timeouts=3,
            cooldown_seconds=5.0,
            clock_fn=lambda: now[0],
            current_arch_fn=lambda: cur_arch,
            target_arch_fn=lambda pid: cur_arch,
        )

        # 3 consecutive timeouts should trip the breaker
        for _ in range(3):
            with self.assertRaises(TimeoutError):
                reader.read_listview_item_text(0x300, item=0)

        self.assertEqual(len(k32.alloc_calls), 3)
        self.assertEqual(len(u32.send_calls), 3)
        stats = reader.stats()
        self.assertEqual(stats["timeout_count"], 3)
        self.assertEqual(stats["leaked_count"], 3)
        self.assertEqual(stats["tripped_pids"], [4242])
        self.assertIn(4242, xproc.RemoteMemoryGuard.stats()["tripped_pids"])

        # 4th call during cooldown must fail fast without allocating or sending
        now[0] = 102.0
        with self.assertRaises(TimeoutError) as ctx:
            reader.read_listview_item_text(0x300, item=0)
        self.assertIn("Circuit breaker open", str(ctx.exception))
        self.assertEqual(len(k32.alloc_calls), 3)
        self.assertEqual(len(u32.send_calls), 3)
        self.assertEqual(reader.stats()["leaked_count"], 3)

        # Different pid remains unaffected
        u32_other = _FakeUser32(k32, pid=5555, timeout=False)
        u32_other.text_to_write = "Other PID"
        reader._api = xproc.Win32API(kernel32=k32, user32=u32_other)
        self.assertEqual(reader.read_listview_item_text(0x301, item=0, pid=5555), "Other PID")

    def test_circuit_breaker_recovers_after_cooldown_and_resets_on_success(self) -> None:
        now = [10.0]
        k32 = _FakeKernel32()
        u32 = _FakeUser32(k32, pid=4242, timeout=True)
        cur_arch = xproc.detect_current_arch()
        reader = xproc.CrossProcessReader(
            api=xproc.Win32API(kernel32=k32, user32=u32),
            max_consecutive_timeouts=3,
            cooldown_seconds=5.0,
            clock_fn=lambda: now[0],
            current_arch_fn=lambda: cur_arch,
            target_arch_fn=lambda pid: cur_arch,
        )

        # 2 timeouts -> success resets consecutive counter
        for _ in range(2):
            with self.assertRaises(TimeoutError):
                reader.read_listview_item_text(0x300, item=0)
        u32.timeout = False
        u32.text_to_write = "Recovered"
        self.assertEqual(reader.read_listview_item_text(0x300, item=0), "Recovered")
        self.assertEqual(reader.stats()["by_pid"][4242]["consecutive_timeouts"], 0)
        self.assertEqual(reader.stats()["tripped_pids"], [])

        # Now 3 timeouts trip the breaker
        u32.timeout = True
        for _ in range(3):
            with self.assertRaises(TimeoutError):
                reader.read_listview_item_text(0x300, item=0)
        self.assertEqual(reader.stats()["tripped_pids"], [4242])

        # Advance past cooldown -> target responds -> circuit closes
        now[0] = 15.1
        u32.timeout = False
        u32.text_to_write = "Healthy Again"
        self.assertEqual(reader.read_listview_item_text(0x300, item=0), "Healthy Again")
        stats = reader.stats()
        self.assertEqual(stats["tripped_pids"], [])
        self.assertEqual(stats["by_pid"][4242]["consecutive_timeouts"], 0)
        self.assertFalse(stats["by_pid"][4242]["circuit_open"])

    def test_reset_circuit_breaker_manual(self) -> None:
        now = [50.0]
        k32 = _FakeKernel32()
        u32 = _FakeUser32(k32, pid=4242, timeout=True)
        cur_arch = xproc.detect_current_arch()
        reader = xproc.CrossProcessReader(
            api=xproc.Win32API(kernel32=k32, user32=u32),
            max_consecutive_timeouts=2,
            cooldown_seconds=10.0,
            clock_fn=lambda: now[0],
            current_arch_fn=lambda: cur_arch,
            target_arch_fn=lambda pid: cur_arch,
        )
        for _ in range(2):
            with self.assertRaises(TimeoutError):
                reader.read_listview_item_text(0x300, item=0, pid=1111)
            with self.assertRaises(TimeoutError):
                reader.read_listview_item_text(0x300, item=0, pid=2222)

        self.assertEqual(reader.stats()["tripped_pids"], [1111, 2222])
        reader.reset_circuit_breaker(pid=1111)
        self.assertEqual(reader.stats()["tripped_pids"], [2222])
        reader.reset_circuit_breaker()
        self.assertEqual(reader.stats()["tripped_pids"], [])


if __name__ == "__main__":
    unittest.main()
