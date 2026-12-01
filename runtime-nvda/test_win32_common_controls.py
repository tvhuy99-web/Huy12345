#!/usr/bin/env python3
# SPDX-License-Identifier: MIT
"""Unit tests for runtime-nvda/win32_common_controls.py."""
from __future__ import annotations

import ctypes
import unittest

import win32_common_controls as cc
import win32_xproc as xproc
from winlator_safe_query import MASKED_VALUE, Win32ControlInfo


class _FakeKernel32:
    """In-memory mock of kernel32.dll supporting RemoteMemoryGuard."""

    def __init__(self) -> None:
        self.last_error = 0
        self.memory: dict[int, bytearray] = {}
        self._next_addr = 0x40000000

    def GetLastError(self) -> int:
        return self.last_error

    def OpenProcess(self, access: int, inherit: bool, pid: int) -> int:
        return 0x3333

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


class _FakeControlUser32:
    """In-memory mock of user32.dll for Common Controls and Delphi/VCL."""

    def __init__(
        self,
        k32: _FakeKernel32,
        *,
        hwnd: int = 0x5001,
        pid: int = 7777,
        is_window: bool = True,
        class_name: str = "Button",
        style: int = 0,
        window_text: str = "",
        arch: str = "x64",
        # TabControl
        tab_items: list[str] | None = None,
        tab_sel: int = -1,
        # Toolbar
        toolbar_buttons: list[str] | None = None,
        toolbar_hot: int = -1,
        # StatusBar
        status_parts: list[str] | None = None,
        # ProgressBar
        prog_pos: int = 0,
        prog_min: int = 0,
        prog_max: int = 100,
        # TrackBar
        track_pos: int = 0,
        track_min: int = 0,
        track_max: int = 100,
        # UpDown
        updown_pos: int = 0,
        updown_min: int = 0,
        updown_max: int = 100,
        # ScrollBar
        scroll_pos: int = 0,
        scroll_min: int = 0,
        scroll_max: int = 100,
        # DateTimePick
        dt_status: int = cc.GDT_VALID,
        dt_parts: tuple[int, int, int, int, int, int] = (2026, 12, 1, 16, 30, 0),
        # Header
        header_cols: list[str] | None = None,
        # CheckBox / RadioButton
        check_state: int = cc.BST_UNCHECKED,
        # ListBox
        list_items: list[str] | None = None,
        list_sel: int = -1,
        list_caret: int = -1,
        # ComboBox
        combo_items: list[str] | None = None,
        combo_sel: int = -1,
        combo_dropped: bool = False,
    ) -> None:
        self.k32 = k32
        self.hwnd = hwnd
        self.pid = pid
        self.is_window = is_window
        self.class_name = class_name
        self.style = style
        self.window_text = window_text
        self.arch = arch

        self.tab_items = tab_items or []
        self.tab_sel = tab_sel
        self.toolbar_buttons = toolbar_buttons or []
        self.toolbar_hot = toolbar_hot
        self.status_parts = status_parts or []
        self.prog_pos = prog_pos
        self.prog_min = prog_min
        self.prog_max = prog_max
        self.track_pos = track_pos
        self.track_min = track_min
        self.track_max = track_max
        self.updown_pos = updown_pos
        self.updown_min = updown_min
        self.updown_max = updown_max
        self.scroll_pos = scroll_pos
        self.scroll_min = scroll_min
        self.scroll_max = scroll_max
        self.dt_status = dt_status
        self.dt_parts = dt_parts
        self.header_cols = header_cols or []
        self.check_state = check_state
        self.list_items = list_items or []
        self.list_sel = list_sel
        self.list_caret = list_caret
        self.combo_items = combo_items or []
        self.combo_sel = combo_sel
        self.combo_dropped = combo_dropped

        self.messages: list[tuple[int, int, int]] = []

    def IsWindow(self, hwnd: int) -> int:
        return 1 if (self.is_window and hwnd == self.hwnd) else 0

    def GetClassNameW(self, hwnd: int, buf, max_chars: int) -> int:
        if hwnd != self.hwnd:
            return 0
        text = self.class_name[: max_chars - 1]
        for i, ch in enumerate(text):
            buf[i] = ch
        buf[len(text)] = "\x00"
        return len(text)

    def GetWindowLongW(self, hwnd: int, index: int) -> int:
        if hwnd == self.hwnd and index == cc.GWL_STYLE:
            return self.style
        return 0

    def GetWindowThreadProcessId(self, hwnd: int, p_pid) -> int:
        if hwnd == self.hwnd:
            ctypes.cast(p_pid, ctypes.POINTER(ctypes.c_uint32))[0] = self.pid
            return 1
        return 0

    def _write_local_str(self, ptr: int, text: str) -> int:
        raw = (text + "\x00").encode("utf-16-le")
        ctypes.memmove(ptr, raw, len(raw))
        return len(text)

    def _write_remote_str(self, ptr: int, text: str, max_chars: int = 512) -> None:
        base, offset = self.k32._locate(ptr)
        raw = (text[: max_chars - 1] + "\x00").encode("utf-16-le")
        self.k32.memory[base][offset : offset + len(raw)] = raw

    def SendMessageTimeoutW(
        self, hwnd: int, msg: int, wparam: int, lparam: int, flags: int, timeout: int, p_res
    ) -> int:
        self.messages.append((msg, wparam, lparam))
        res_ptr = ctypes.cast(p_res, ctypes.POINTER(ctypes.c_size_t))

        if msg == cc.WM_GETTEXTLENGTH:
            res_ptr[0] = len(self.window_text)
            return 1
        if msg == cc.WM_GETTEXT:
            res_ptr[0] = self._write_local_str(lparam, self.window_text)
            return 1

        # Button / Check / Radio
        if msg == cc.BM_GETCHECK:
            res_ptr[0] = self.check_state
            return 1

        # TabControl
        if msg == cc.TCM_GETITEMCOUNT:
            res_ptr[0] = len(self.tab_items)
            return 1
        if msg == cc.TCM_GETCURSEL:
            res_ptr[0] = self.tab_sel & 0xFFFFFFFFFFFFFFFF
            return 1
        if msg == cc.TCM_GETITEMW:
            struct_cls = xproc.TCITEMW_64 if self.arch == "x64" else xproc.TCITEMW_32
            base, offset = self.k32._locate(lparam)
            tc = struct_cls.from_buffer_copy(
                bytes(self.k32.memory[base][offset : offset + ctypes.sizeof(struct_cls)])
            )
            txt = self.tab_items[wparam] if 0 <= wparam < len(self.tab_items) else ""
            self._write_remote_str(tc.pszText, txt, tc.cchTextMax)
            res_ptr[0] = 1
            return 1

        # Toolbar
        if msg == cc.TB_BUTTONCOUNT:
            res_ptr[0] = len(self.toolbar_buttons)
            return 1
        if msg == cc.TB_GETHOTITEM:
            res_ptr[0] = self.toolbar_hot & 0xFFFFFFFFFFFFFFFF
            return 1
        if msg == cc.TB_GETBUTTON:
            struct_cls = xproc.TBBUTTON_64 if self.arch == "x64" else xproc.TBBUTTON_32
            btn = struct_cls()
            btn.idCommand = 100 + wparam
            base, offset = self.k32._locate(lparam)
            raw = bytes(btn)
            self.k32.memory[base][offset : offset + len(raw)] = raw
            res_ptr[0] = 1
            return 1
        if msg == cc.TB_GETBUTTONTEXTW:
            idx = wparam - 100
            txt = self.toolbar_buttons[idx] if 0 <= idx < len(self.toolbar_buttons) else ""
            self._write_remote_str(lparam, txt)
            res_ptr[0] = len(txt)
            return 1

        # StatusBar
        if msg == cc.SB_GETPARTS:
            res_ptr[0] = len(self.status_parts)
            return 1
        if msg == cc.SB_GETTEXTW:
            txt = self.status_parts[wparam] if 0 <= wparam < len(self.status_parts) else ""
            self._write_remote_str(lparam, txt)
            res_ptr[0] = len(txt)
            return 1

        # ProgressBar
        if msg == cc.PBM_GETPOS:
            res_ptr[0] = self.prog_pos & 0xFFFFFFFF
            return 1
        if msg == cc.PBM_GETRANGE:
            res_ptr[0] = (self.prog_min if wparam else self.prog_max) & 0xFFFFFFFF
            return 1

        # TrackBar
        if msg == cc.TBM_GETPOS:
            res_ptr[0] = self.track_pos & 0xFFFFFFFF
            return 1
        if msg == cc.TBM_GETRANGEMIN:
            res_ptr[0] = self.track_min & 0xFFFFFFFF
            return 1
        if msg == cc.TBM_GETRANGEMAX:
            res_ptr[0] = self.track_max & 0xFFFFFFFF
            return 1

        # UpDown
        if msg == cc.UDM_GETPOS32:
            res_ptr[0] = self.updown_pos & 0xFFFFFFFF
            return 1
        if msg == cc.UDM_GETRANGE:
            packed = ((self.updown_min & 0xFFFF) << 16) | (self.updown_max & 0xFFFF)
            res_ptr[0] = packed
            return 1

        # ScrollBar
        if msg == cc.SBM_GETSCROLLINFO:
            si = cc.SCROLLINFO()
            si.cbSize = ctypes.sizeof(cc.SCROLLINFO)
            si.nPos = self.scroll_pos
            si.nMin = self.scroll_min
            si.nMax = self.scroll_max
            base, offset = self.k32._locate(lparam)
            raw = bytes(si)
            self.k32.memory[base][offset : offset + len(raw)] = raw
            res_ptr[0] = 1
            return 1

        # DateTimePick
        if msg == cc.DTM_GETSYSTEMTIME:
            if self.dt_status != cc.GDT_VALID:
                res_ptr[0] = self.dt_status
                return 1
            st = cc.SYSTEMTIME()
            y, m, d, hh, mm, ss = self.dt_parts
            st.wYear, st.wMonth, st.wDay = y, m, d
            st.wHour, st.wMinute, st.wSecond = hh, mm, ss
            base, offset = self.k32._locate(lparam)
            raw = bytes(st)
            self.k32.memory[base][offset : offset + len(raw)] = raw
            res_ptr[0] = cc.GDT_VALID
            return 1

        # Header
        if msg == cc.HDM_GETITEMCOUNT:
            res_ptr[0] = len(self.header_cols)
            return 1
        if msg == cc.HDM_GETITEMW:
            struct_cls = xproc.HDITEMW_64 if self.arch == "x64" else xproc.HDITEMW_32
            base, offset = self.k32._locate(lparam)
            hd = struct_cls.from_buffer_copy(
                bytes(self.k32.memory[base][offset : offset + ctypes.sizeof(struct_cls)])
            )
            txt = self.header_cols[wparam] if 0 <= wparam < len(self.header_cols) else ""
            self._write_remote_str(hd.pszText, txt, hd.cchTextMax)
            res_ptr[0] = 1
            return 1

        # ListBox
        if msg == cc.LB_GETCOUNT:
            res_ptr[0] = len(self.list_items)
            return 1
        if msg == cc.LB_GETCURSEL:
            res_ptr[0] = self.list_sel & 0xFFFFFFFFFFFFFFFF
            return 1
        if msg == cc.LB_GETCARETINDEX:
            res_ptr[0] = self.list_caret & 0xFFFFFFFFFFFFFFFF
            return 1
        if msg == cc.LB_GETTEXTLEN:
            txt = self.list_items[wparam] if 0 <= wparam < len(self.list_items) else ""
            res_ptr[0] = len(txt)
            return 1
        if msg == cc.LB_GETTEXT:
            txt = self.list_items[wparam] if 0 <= wparam < len(self.list_items) else ""
            res_ptr[0] = self._write_local_str(lparam, txt)
            return 1

        # ComboBox
        if msg == cc.CB_GETCOUNT:
            res_ptr[0] = len(self.combo_items)
            return 1
        if msg == cc.CB_GETCURSEL:
            res_ptr[0] = self.combo_sel & 0xFFFFFFFFFFFFFFFF
            return 1
        if msg == cc.CB_GETDROPPEDSTATE:
            res_ptr[0] = 1 if self.combo_dropped else 0
            return 1
        if msg == cc.CB_GETLBTEXTLEN:
            txt = self.combo_items[wparam] if 0 <= wparam < len(self.combo_items) else ""
            res_ptr[0] = len(txt)
            return 1
        if msg == cc.CB_GETLBTEXT:
            txt = self.combo_items[wparam] if 0 <= wparam < len(self.combo_items) else ""
            res_ptr[0] = self._write_local_str(lparam, txt)
            return 1

        return 0


def _make_reader(user32: _FakeControlUser32, k32: _FakeKernel32, arch: str = "x64") -> tuple[xproc.Win32API, xproc.CrossProcessReader]:
    api = xproc.Win32API(kernel32=k32, user32=user32)
    reader = xproc.CrossProcessReader(
        api=api,
        current_arch_fn=lambda: arch,
        target_arch_fn=lambda _pid: arch,
    )
    return api, reader


class TestClassifyControlFamily(unittest.TestCase):
    """Tests for classify_control_family covering Win32 Common Controls & Delphi/VCL."""

    def test_common_controls_classification(self) -> None:
        cases = [
            ("SysTabControl32", 0, "tabcontrol"),
            ("ToolbarWindow32", 0, "toolbar"),
            ("msctls_statusbar32", 0, "statusbar"),
            ("msctls_progress32", 0, "progressbar"),
            ("msctls_trackbar32", 0, "trackbar"),
            ("msctls_updown32", 0, "updown"),
            ("SysLink", 0, "syslink"),
            ("ComboBoxEx32", 0, "comboboxex"),
            ("SysDateTimePick32", 0, "datetimepick"),
            ("SysHeader32", 0, "header"),
            ("ScrollBar", 0, "scrollbar"),
            ("Edit", 0, "edit"),
            ("RichEdit20W", 0, "richedit"),
            ("RICHEDIT50W", 0, "richedit"),
            ("ListBox", 0, "listbox"),
            ("ComboBox", 0, "combobox"),
            ("SysListView32", 0, "listview"),
            ("SysTreeView32", 0, "treeview"),
        ]
        for cls, style, expected in cases:
            with self.subTest(cls=cls):
                self.assertEqual(cc.classify_control_family(cls, style), expected)

    def test_button_styles_classification(self) -> None:
        self.assertEqual(cc.classify_control_family("Button", cc.BS_PUSHBUTTON), "button")
        self.assertEqual(cc.classify_control_family("Button", cc.BS_DEFPUSHBUTTON), "button")
        self.assertEqual(cc.classify_control_family("Button", cc.BS_CHECKBOX), "checkbox")
        self.assertEqual(cc.classify_control_family("Button", cc.BS_AUTOCHECKBOX), "checkbox")
        self.assertEqual(cc.classify_control_family("Button", cc.BS_AUTO3STATE), "checkbox")
        self.assertEqual(cc.classify_control_family("Button", cc.BS_RADIOBUTTON), "radiobutton")
        self.assertEqual(cc.classify_control_family("Button", cc.BS_AUTORADIOBUTTON), "radiobutton")
        self.assertEqual(cc.classify_control_family("Button", cc.BS_GROUPBOX), "groupbox")

    def test_delphi_vcl_and_ttnt_classification(self) -> None:
        vcl_cases = [
            ("TButton", "button"),
            ("TBitBtn", "button"),
            ("TSpeedButton", "button"),
            ("TCheckBox", "checkbox"),
            ("TRadioButton", "radiobutton"),
            ("TEdit", "edit"),
            ("TMaskEdit", "edit"),
            ("TMemo", "edit"),
            ("TRichEdit", "richedit"),
            ("TListBox", "listbox"),
            ("TCheckListBox", "listbox"),
            ("TComboBox", "combobox"),
            ("TListView", "listview"),
            ("TTreeView", "treeview"),
            ("TPageControl", "tabcontrol"),
            ("TTabControl", "tabcontrol"),
            ("TGroupBox", "groupbox"),
            ("TStaticText", "statictext"),
            ("TTrackBar", "trackbar"),
            ("TProgressBar", "progressbar"),
            ("TStatusBar", "statusbar"),
        ]
        for cls, expected in vcl_cases:
            with self.subTest(cls=cls):
                self.assertEqual(cc.classify_control_family(cls), expected)
                tnt_cls = "TTnt" + cls[1:]
                self.assertEqual(cc.classify_control_family(tnt_cls), expected)

    def test_unknown_and_empty_classes(self) -> None:
        self.assertEqual(cc.classify_control_family(None), "unknown")
        self.assertEqual(cc.classify_control_family(""), "unknown")
        self.assertEqual(cc.classify_control_family("   "), "unknown")
        self.assertEqual(cc.classify_control_family("TCustomUnknownPanel"), "unknown")


class TestReadCommonControls(unittest.TestCase):
    """Tests for read_common_control and format_common_control_speech."""

    def test_tabcontrol_and_vcl_pagecontrol(self) -> None:
        for cls in ("SysTabControl32", "TPageControl", "TTntTabControl"):
            with self.subTest(cls=cls):
                k32 = _FakeKernel32()
                u32 = _FakeControlUser32(
                    k32,
                    class_name=cls,
                    tab_items=["Chung", "Mạng", "Âm thanh", "Phím tắt", "Nâng cao"],
                    tab_sel=1,
                )
                api, reader = _make_reader(u32, k32)
                info = cc.read_common_control(u32.hwnd, reader=reader, api=api)
                self.assertEqual(info.role, "tab")
                self.assertEqual(info.name, "Mạng")
                self.assertEqual(info.position, (2, 5))
                self.assertIn("selected", info.states)
                speech = cc.format_common_control_speech(info)
                self.assertIn("Mạng", speech)
                self.assertIn("2/5", speech)

    def test_toolbar(self) -> None:
        k32 = _FakeKernel32()
        u32 = _FakeControlUser32(
            k32,
            class_name="ToolbarWindow32",
            toolbar_buttons=["Mở", "&Lưu", "Xóa"],
            toolbar_hot=1,
        )
        api, reader = _make_reader(u32, k32)
        info = cc.read_common_control(u32.hwnd, reader=reader, api=api)
        self.assertEqual(info.role, "toolbarbutton")
        self.assertEqual(info.name, "Lưu")
        self.assertEqual(info.position, (2, 3))
        self.assertIn("Lưu", cc.format_common_control_speech(info))

    def test_statusbar_multipart_and_vcl_fallback(self) -> None:
        k32 = _FakeKernel32()
        u32 = _FakeControlUser32(
            k32,
            class_name="msctls_statusbar32",
            status_parts=["Sẵn sàng", "Dòng 12, Cột 4"],
        )
        api, reader = _make_reader(u32, k32)
        info = cc.read_common_control(u32.hwnd, reader=reader, api=api)
        self.assertEqual(info.role, "statusbar")
        self.assertEqual(info.value, "Sẵn sàng | Dòng 12, Cột 4")
        self.assertIn("Sẵn sàng | Dòng 12, Cột 4", cc.format_common_control_speech(info))

        # VCL TStatusBar simple panel fallback
        u32_vcl = _FakeControlUser32(
            k32, class_name="TStatusBar", status_parts=[], window_text="Đã kết nối"
        )
        api_v, reader_v = _make_reader(u32_vcl, k32)
        info_v = cc.read_common_control(u32_vcl.hwnd, reader=reader_v, api=api_v)
        self.assertEqual(info_v.value, "Đã kết nối")

    def test_progressbar_and_vcl_tprogressbar(self) -> None:
        for cls in ("msctls_progress32", "TProgressBar"):
            k32 = _FakeKernel32()
            u32 = _FakeControlUser32(
                k32,
                class_name=cls,
                window_text="Đang tải",
                prog_pos=45,
                prog_min=0,
                prog_max=100,
            )
            api, reader = _make_reader(u32, k32)
            info = cc.read_common_control(u32.hwnd, reader=reader, api=api)
            self.assertEqual(info.role, "progressbar")
            self.assertEqual(info.value, "45%")
            self.assertIn("45%", cc.format_common_control_speech(info))

    def test_trackbar_and_ttrackbar(self) -> None:
        for cls in ("msctls_trackbar32", "TTrackBar"):
            k32 = _FakeKernel32()
            u32 = _FakeControlUser32(
                k32,
                class_name=cls,
                window_text="Âm lượng",
                track_pos=75,
                track_min=0,
                track_max=100,
            )
            api, reader = _make_reader(u32, k32)
            info = cc.read_common_control(u32.hwnd, reader=reader, api=api)
            self.assertEqual(info.role, "slider")
            self.assertEqual(info.value, "75")
            self.assertIn("min:0", info.states)
            self.assertIn("max:100", info.states)
            speech = cc.format_common_control_speech(info)
            self.assertIn("75", speech)
            self.assertIn("0 đến 100", speech)

    def test_updown_with_negative_range(self) -> None:
        k32 = _FakeKernel32()
        u32 = _FakeControlUser32(
            k32,
            class_name="msctls_updown32",
            window_text="Nhiệt độ",
            updown_pos=-5,
            updown_min=-20,
            updown_max=40,
        )
        api, reader = _make_reader(u32, k32)
        info = cc.read_common_control(u32.hwnd, reader=reader, api=api)
        self.assertEqual(info.role, "spinbutton")
        self.assertEqual(info.value, "-5")
        self.assertIn("min:-20", info.states)
        self.assertIn("max:40", info.states)
        self.assertIn("-20 đến 40", cc.format_common_control_speech(info))

    def test_scrollbar_vertical_and_horizontal(self) -> None:
        k32 = _FakeKernel32()
        u32 = _FakeControlUser32(
            k32,
            class_name="ScrollBar",
            style=cc.SBS_VERT,
            scroll_pos=30,
            scroll_min=0,
            scroll_max=200,
        )
        api, reader = _make_reader(u32, k32)
        info = cc.read_common_control(u32.hwnd, reader=reader, api=api)
        self.assertEqual(info.role, "scrollbar")
        self.assertIn("vertical", info.states)
        self.assertEqual(info.value, "30")
        speech = cc.format_common_control_speech(info)
        self.assertIn("dọc", speech)
        self.assertIn("30", speech)

    def test_syslink_strips_anchor_markup(self) -> None:
        k32 = _FakeKernel32()
        u32 = _FakeControlUser32(
            k32,
            class_name="SysLink",
            window_text='Xem <a href="https://example.org/help">hướng dẫn</a> ngay',
        )
        api, reader = _make_reader(u32, k32)
        info = cc.read_common_control(u32.hwnd, reader=reader, api=api)
        self.assertEqual(info.role, "link")
        self.assertEqual(info.name, "Xem hướng dẫn ngay")
        self.assertEqual(info.value, "https://example.org/help")
        self.assertIn("liên kết", cc.format_common_control_speech(info))

    def test_datetimepick_date_time_and_none(self) -> None:
        k32 = _FakeKernel32()
        # Date format
        u32 = _FakeControlUser32(
            k32,
            class_name="SysDateTimePick32",
            dt_status=cc.GDT_VALID,
            dt_parts=(2026, 12, 1, 16, 30, 0),
        )
        api, reader = _make_reader(u32, k32)
        info = cc.read_common_control(u32.hwnd, reader=reader, api=api)
        self.assertEqual(info.role, "datetime")
        self.assertEqual(info.value, "01/12/2026")

        # Time format
        u32_t = _FakeControlUser32(
            k32,
            class_name="SysDateTimePick32",
            style=cc.DTS_TIMEFORMAT,
            dt_status=cc.GDT_VALID,
            dt_parts=(2026, 12, 1, 9, 5, 12),
        )
        api_t, reader_t = _make_reader(u32_t, k32)
        info_t = cc.read_common_control(u32_t.hwnd, reader=reader_t, api=api_t)
        self.assertEqual(info_t.value, "09:05:12")

        # GDT_NONE
        u32_n = _FakeControlUser32(
            k32, class_name="SysDateTimePick32", style=cc.DTS_SHOWNONE, dt_status=cc.GDT_NONE
        )
        api_n, reader_n = _make_reader(u32_n, k32)
        info_n = cc.read_common_control(u32_n.hwnd, reader=reader_n, api=api_n)
        self.assertIsNone(info_n.value)
        self.assertIn("unchecked", info_n.states)
        self.assertIn("chưa chọn", cc.format_common_control_speech(info_n))

    def test_header_control(self) -> None:
        k32 = _FakeKernel32()
        u32 = _FakeControlUser32(
            k32,
            class_name="SysHeader32",
            header_cols=["Tên", "Kích thước", "Ngày sửa"],
        )
        api, reader = _make_reader(u32, k32)
        info = cc.read_common_control(u32.hwnd, reader=reader, api=api)
        self.assertEqual(info.role, "header")
        self.assertEqual(info.child_count, 3)
        self.assertEqual(info.value, "Tên | Kích thước | Ngày sửa")
        self.assertIn("3 cột", cc.format_common_control_speech(info))

    def test_buttons_checkbox_radio_groupbox_and_vcl_variants(self) -> None:
        k32 = _FakeKernel32()
        # PushButton + disabled
        u32_btn = _FakeControlUser32(
            k32,
            class_name="Button",
            style=cc.BS_PUSHBUTTON | cc.WS_DISABLED,
            window_text="&Đồng ý",
        )
        api, reader = _make_reader(u32_btn, k32)
        info = cc.read_common_control(u32_btn.hwnd, reader=reader, api=api)
        self.assertEqual(info.role, "button")
        self.assertEqual(info.name, "Đồng ý")
        self.assertIn("disabled", info.states)
        self.assertFalse(info.actionable)
        self.assertIn("bị vô hiệu", cc.format_common_control_speech(info))

        # CheckBox checked
        u32_chk = _FakeControlUser32(
            k32, class_name="TCheckBox", window_text="Tự động lưu", check_state=cc.BST_CHECKED
        )
        api_c, reader_c = _make_reader(u32_chk, k32)
        info_c = cc.read_common_control(u32_chk.hwnd, reader=reader_c, api=api_c)
        self.assertEqual(info_c.role, "checkbox")
        self.assertIn("checked", info_c.states)
        self.assertIn("đã đánh dấu", cc.format_common_control_speech(info_c))

        # RadioButton
        u32_rad = _FakeControlUser32(
            k32, class_name="TRadioButton", window_text="Chế độ tối", check_state=cc.BST_UNCHECKED
        )
        api_r, reader_r = _make_reader(u32_rad, k32)
        info_r = cc.read_common_control(u32_rad.hwnd, reader=reader_r, api=api_r)
        self.assertEqual(info_r.role, "radiobutton")
        self.assertIn("chưa chọn", cc.format_common_control_speech(info_r))

        # GroupBox
        u32_grp = _FakeControlUser32(k32, class_name="TGroupBox", window_text="Tùy chọn")
        api_g, reader_g = _make_reader(u32_grp, k32)
        info_g = cc.read_common_control(u32_grp.hwnd, reader=reader_g, api=api_g)
        self.assertEqual(info_g.role, "groupbox")
        self.assertFalse(info_g.focusable)

    def test_edit_richedit_and_absolute_password_protection(self) -> None:
        k32 = _FakeKernel32()
        # Normal Edit
        u32_ok = _FakeControlUser32(
            k32, class_name="TEdit", style=cc.ES_READONLY, window_text="xin chào"
        )
        api_ok, reader_ok = _make_reader(u32_ok, k32)
        info_ok = cc.read_common_control(u32_ok.hwnd, reader=reader_ok, api=api_ok)
        self.assertFalse(info_ok.protected)
        self.assertEqual(info_ok.value, "xin chào")
        self.assertIn("chỉ đọc", cc.format_common_control_speech(info_ok))

        # ES_PASSWORD across Edit, RichEdit20W, TMaskEdit, TTntEdit
        secret = "MyTopSecret123!"
        for cls in ("Edit", "RichEdit20W", "TMaskEdit", "TTntEdit"):
            with self.subTest(cls=cls):
                u32_pw = _FakeControlUser32(
                    k32, class_name=cls, style=cc.ES_PASSWORD, window_text=secret
                )
                api_pw, reader_pw = _make_reader(u32_pw, k32)
                info_pw = cc.read_common_control(u32_pw.hwnd, reader=reader_pw, api=api_pw)
                self.assertTrue(info_pw.protected)
                self.assertEqual(info_pw.value, MASKED_VALUE)
                self.assertIn("protected", info_pw.states)
                # Ensure WM_GETTEXT / WM_GETTEXTLENGTH were NEVER sent
                sent_msgs = [m[0] for m in u32_pw.messages]
                self.assertNotIn(cc.WM_GETTEXT, sent_msgs)
                self.assertNotIn(cc.WM_GETTEXTLENGTH, sent_msgs)
                speech = cc.format_common_control_speech(info_pw)
                self.assertNotIn(secret, speech)
                self.assertIn("mật khẩu", speech)

    def test_listbox_and_combobox_and_statictext(self) -> None:
        k32 = _FakeKernel32()
        items = [f"Mục {i}" for i in range(1, 11)]
        u32_lb = _FakeControlUser32(
            k32, class_name="TCheckListBox", list_items=items, list_sel=2
        )
        api_lb, reader_lb = _make_reader(u32_lb, k32)
        info_lb = cc.read_common_control(u32_lb.hwnd, reader=reader_lb, api=api_lb)
        self.assertEqual(info_lb.role, "listbox")
        self.assertEqual(info_lb.name, "Mục 3")
        self.assertEqual(info_lb.position, (3, 10))
        self.assertIn("3/10", cc.format_common_control_speech(info_lb))

        # ComboBoxEx32
        u32_cb = _FakeControlUser32(
            k32,
            class_name="ComboBoxEx32",
            combo_items=["UTF-8", "UTF-16"],
            combo_sel=0,
            combo_dropped=True,
        )
        api_cb, reader_cb = _make_reader(u32_cb, k32)
        info_cb = cc.read_common_control(u32_cb.hwnd, reader=reader_cb, api=api_cb)
        self.assertEqual(info_cb.role, "combobox")
        self.assertEqual(info_cb.value, "UTF-8")
        self.assertIn("expanded", info_cb.states)
        self.assertIn("đã mở", cc.format_common_control_speech(info_cb))

        # TStaticText
        u32_st = _FakeControlUser32(k32, class_name="TTntStaticText", window_text="Phiên bản 2.0")
        api_st, reader_st = _make_reader(u32_st, k32)
        info_st = cc.read_common_control(u32_st.hwnd, reader=reader_st, api=api_st)
        self.assertEqual(info_st.role, "statictext")
        self.assertEqual(cc.format_common_control_speech(info_st), "Phiên bản 2.0.")


class TestVerificationAndMessageRejection(unittest.TestCase):
    """Tests for IsWindow/GetClassNameW verification and rejecting wrong control messages."""

    def test_invalid_hwnd_rejected_without_messages(self) -> None:
        k32 = _FakeKernel32()
        u32 = _FakeControlUser32(k32, is_window=False, class_name="Edit")
        api, reader = _make_reader(u32, k32)
        with self.assertRaises(ValueError):
            cc.read_common_control(0, reader=reader, api=api)
        with self.assertRaises(ValueError):
            cc.read_common_control(u32.hwnd, reader=reader, api=api)
        self.assertEqual(u32.messages, [])

    def test_unknown_class_rejected_without_messages(self) -> None:
        k32 = _FakeKernel32()
        u32 = _FakeControlUser32(k32, class_name="MyCustomWidget")
        api, reader = _make_reader(u32, k32)
        with self.assertRaises(ValueError):
            cc.read_common_control(u32.hwnd, reader=reader, api=api)
        self.assertEqual(u32.messages, [])

    def test_reject_wrong_family_messages(self) -> None:
        k32 = _FakeKernel32()
        u32 = _FakeControlUser32(k32, class_name="Button")
        api, _ = _make_reader(u32, k32)

        with self.assertRaises(ValueError):
            cc.send_family_message(api, u32.hwnd, "button", cc.TCM_GETCURSEL)
        with self.assertRaises(ValueError):
            cc.send_family_message(api, u32.hwnd, "edit", cc.PBM_GETPOS)
        with self.assertRaises(ValueError):
            cc.send_family_message(api, u32.hwnd, "progressbar", cc.LB_GETCURSEL)
        with self.assertRaises(ValueError):
            cc.send_family_message(api, u32.hwnd, "unknown", cc.WM_GETTEXT)
        self.assertEqual(u32.messages, [])


if __name__ == "__main__":
    unittest.main()
