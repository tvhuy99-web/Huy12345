#!/usr/bin/env python3
# SPDX-License-Identifier: MIT
"""Unit tests for runtime-nvda/win32_labels.py."""
from __future__ import annotations

import ctypes
from dataclasses import dataclass, field
import unittest
from typing import Dict, List, Optional

import win32_labels as wl
from winlator_safe_query import MASKED_VALUE, Win32ControlInfo


@dataclass
class _FakeWindow:
    hwnd: int
    cls: str
    text: str = ""
    parent: int = 0
    style: int = wl.WS_VISIBLE
    visible: bool = True
    enabled: bool = True
    check_state: int = wl.BST_UNCHECKED
    rect: tuple[int, int, int, int] = (0, 0, 100, 24)


class _FakeUser32:
    """In-memory mock of user32.dll for Z-order/GW_HWNDPREV and state tests."""

    def __init__(
        self,
        windows: List[_FakeWindow],
        *,
        focus_hwnd: int = 0,
        use_send_message_timeout: bool = True,
    ) -> None:
        self._windows: Dict[int, _FakeWindow] = {w.hwnd: w for w in windows}
        # Z-order per parent (in order of creation / Tab order)
        self._children_by_parent: Dict[int, List[int]] = {}
        for w in windows:
            self._children_by_parent.setdefault(w.parent, []).append(w.hwnd)
        self.focus_hwnd = focus_hwnd
        self.use_send_message_timeout = use_send_message_timeout
        self.custom_prev: Dict[int, int] = {}

    def GetAncestor(self, hwnd: int, flag: int) -> int:
        if flag == wl.GA_PARENT and hwnd in self._windows:
            return self._windows[hwnd].parent
        return 0

    def GetParent(self, hwnd: int) -> int:
        return self._windows[hwnd].parent if hwnd in self._windows else 0

    def GetWindow(self, hwnd: int, cmd: int) -> int:
        if cmd != wl.GW_HWNDPREV or hwnd not in self._windows:
            return 0
        if hwnd in self.custom_prev:
            return self.custom_prev[hwnd]
        parent = self._windows[hwnd].parent
        siblings = self._children_by_parent.get(parent, [])
        try:
            idx = siblings.index(hwnd)
        except ValueError:
            return 0
        return siblings[idx - 1] if idx > 0 else 0

    def GetClassNameW(self, hwnd: int, buf, max_count: int) -> int:
        w = self._windows.get(hwnd)
        if not w:
            return 0
        val = w.cls[: max_count - 1]
        buf.value = val
        return len(val)

    def GetWindowTextW(self, hwnd: int, buf, max_count: int) -> int:
        w = self._windows.get(hwnd)
        if not w:
            return 0
        val = w.text[: max_count - 1]
        buf.value = val
        return len(val)

    def GetWindowLongW(self, hwnd: int, index: int) -> int:
        w = self._windows.get(hwnd)
        if not w:
            return 0
        if index == wl.GWL_STYLE:
            return w.style
        return 0

    def IsWindowVisible(self, hwnd: int) -> int:
        w = self._windows.get(hwnd)
        return 1 if (w and w.visible) else 0

    def IsWindowEnabled(self, hwnd: int) -> int:
        w = self._windows.get(hwnd)
        return 1 if (w and w.enabled) else 0

    def GetFocus(self) -> int:
        return self.focus_hwnd

    def SendMessageTimeoutW(
        self,
        hwnd: int,
        msg: int,
        wparam: int,
        lparam: int,
        flags: int,
        timeout: int,
        p_result,
    ) -> int:
        if not self.use_send_message_timeout:
            return 0
        w = self._windows.get(hwnd)
        if not w:
            return 0
        val = w.check_state if msg == wl.BM_GETCHECK else 0
        ctypes.cast(p_result, ctypes.POINTER(ctypes.c_size_t))[0] = val
        return 1

    def SendMessageW(self, hwnd: int, msg: int, wparam: int, lparam: int) -> int:
        w = self._windows.get(hwnd)
        if not w:
            return 0
        if msg == wl.BM_GETCHECK:
            return w.check_state
        return 0


class ResolveControlLabelTests(unittest.TestCase):
    def test_uia_and_msaa_priority_over_win32_static(self) -> None:
        dlg = 0x100
        u32 = _FakeUser32([
            _FakeWindow(dlg, "#32770", "Login"),
            _FakeWindow(0x101, "Static", "Win32 Label:", parent=dlg),
            _FakeWindow(0x102, "Edit", "alice", parent=dlg),
        ])

        label, source = wl.resolve_control_label(
            0x102,
            msaa_name="MSAA Username",
            uia_name="UIA Username",
            user32=u32,
        )
        self.assertEqual((label, source), ("UIA Username", "uia"))

        # Empty/invalid UIA falls back to MSAA
        label, source = wl.resolve_control_label(
            0x102,
            msaa_name="  MSAA Username  ",
            uia_name="   ",
            user32=u32,
        )
        self.assertEqual((label, source), ("MSAA Username", "msaa"))

        # Empty/punctuation-only MSAA falls back to Win32 Static
        label, source = wl.resolve_control_label(
            0x102,
            msaa_name=":",
            uia_name="",
            user32=u32,
        )
        self.assertEqual((label, source), ("Win32 Label:", "win32"))

    def test_adjacent_static_and_tstatictext_in_same_group(self) -> None:
        dlg = 0x200
        u32 = _FakeUser32([
            _FakeWindow(dlg, "TForm", "Settings"),
            _FakeWindow(0x201, "Static", "Tên máy chủ:", parent=dlg),
            _FakeWindow(0x202, "Edit", "localhost", parent=dlg),
            _FakeWindow(0x203, "TStaticText", "Cổng kết nối:", parent=dlg),
            _FakeWindow(0x204, "TEdit", "8080", parent=dlg),
        ])

        self.assertEqual(
            wl.resolve_control_label(0x202, user32=u32),
            ("Tên máy chủ:", "win32"),
        )
        self.assertEqual(
            wl.resolve_control_label(0x204, user32=u32),
            ("Cổng kết nối:", "win32"),
        )

    def test_rejects_static_separated_by_interactive_control(self) -> None:
        dlg = 0x300
        # Even if Static 0x301 is positioned right next to Edit 0x303 by coordinates,
        # Button 0x302 sits between them in GW_HWNDPREV order -> must reject!
        u32 = _FakeUser32([
            _FakeWindow(dlg, "#32770", "Dialog"),
            _FakeWindow(0x301, "Static", "Tài khoản:", parent=dlg, rect=(10, 10, 80, 20)),
            _FakeWindow(0x302, "Button", "Kiểm tra", parent=dlg, style=wl.WS_VISIBLE | wl.BS_PUSHBUTTON, rect=(200, 10, 280, 30)),
            _FakeWindow(0x303, "Edit", "", parent=dlg, rect=(85, 10, 180, 20)),
        ])

        self.assertEqual(wl.resolve_control_label(0x303, user32=u32), ("", "win32"))

    def test_rejects_static_from_different_parent_or_invalid_text(self) -> None:
        dlg = 0x400
        other_panel = 0x450
        u32 = _FakeUser32([
            _FakeWindow(dlg, "#32770", "Main"),
            _FakeWindow(other_panel, "Panel", "", parent=dlg),
            _FakeWindow(0x401, "Static", "Wrong Parent Label:", parent=other_panel),
            _FakeWindow(0x402, "Static", "---", parent=dlg),
            _FakeWindow(0x403, "Static", "Hidden Label:", parent=dlg, visible=False),
            _FakeWindow(0x404, "Edit", "", parent=dlg),
        ])

        self.assertEqual(wl.resolve_control_label(0x404, user32=u32), ("", "win32"))

    def test_preserves_groupbox_context_sibling_and_parent(self) -> None:
        dlg = 0x500
        tgroup = 0x550
        u32 = _FakeUser32([
            _FakeWindow(dlg, "#32770", "Account"),
            _FakeWindow(0x501, "Button", "Đăng nhập", parent=dlg, style=wl.WS_VISIBLE | wl.BS_GROUPBOX),
            _FakeWindow(0x502, "Static", "Mật khẩu:", parent=dlg),
            _FakeWindow(0x503, "Edit", "", parent=dlg, style=wl.WS_VISIBLE | wl.ES_PASSWORD),
            _FakeWindow(tgroup, "TGroupBox", "Tùy chọn", parent=dlg),
            _FakeWindow(0x551, "TCheckBox", "Tự động kết nối", parent=tgroup),
        ])

        self.assertEqual(
            wl.resolve_control_label(0x503, user32=u32),
            ("Đăng nhập: Mật khẩu:", "win32"),
        )
        self.assertEqual(
            wl.resolve_control_label(0x551, user32=u32),
            ("Tùy chọn: Tự động kết nối", "win32"),
        )

    def test_cycle_in_gw_hwndprev_terminates_safely(self) -> None:
        dlg = 0x600
        u32 = _FakeUser32([
            _FakeWindow(dlg, "#32770", "Cycle"),
            _FakeWindow(0x601, "Static", ":", parent=dlg),
            _FakeWindow(0x602, "Edit", "", parent=dlg),
        ])
        u32.custom_prev[0x601] = 0x602
        u32.custom_prev[0x602] = 0x601

        self.assertEqual(wl.resolve_control_label(0x602, user32=u32), ("", "win32"))


class ExtractControlStatesTests(unittest.TestCase):
    def test_three_state_checkbox_unchecked_checked_indeterminate(self) -> None:
        u32 = _FakeUser32([
            _FakeWindow(0x701, "Button", "Unchecked", style=wl.WS_VISIBLE | wl.BS_AUTO3STATE, check_state=wl.BST_UNCHECKED),
            _FakeWindow(0x702, "Button", "Checked", style=wl.WS_VISIBLE | wl.BS_AUTO3STATE, check_state=wl.BST_CHECKED),
            _FakeWindow(0x703, "Button", "Mixed", style=wl.WS_VISIBLE | wl.BS_AUTO3STATE, check_state=wl.BST_INDETERMINATE),
        ])

        self.assertEqual(
            wl.extract_control_states(0x701, "checkbox", user32=u32),
            ["enabled", "unchecked"],
        )
        self.assertEqual(
            wl.extract_control_states(0x702, "checkbox", user32=u32),
            ["enabled", "checked"],
        )
        self.assertEqual(
            wl.extract_control_states(0x703, "checkbox", user32=u32),
            ["enabled", "indeterminate"],
        )

    def test_readonly_disabled_focused_selected_and_password(self) -> None:
        u32 = _FakeUser32(
            [
                _FakeWindow(
                    0x801,
                    "Edit",
                    "read-only",
                    style=wl.WS_VISIBLE | wl.ES_READONLY,
                    enabled=False,
                ),
                _FakeWindow(
                    0x802,
                    "Edit",
                    "secret",
                    style=wl.WS_VISIBLE | wl.ES_PASSWORD,
                    enabled=True,
                ),
                # Button with 0x0020 (BS_RIGHTBUTTON) and 0x0800 (BS_BOTTOM) must NOT be treated as password/readonly
                _FakeWindow(
                    0x803,
                    "Button",
                    "Apply",
                    style=wl.WS_VISIBLE | wl.ES_PASSWORD | wl.ES_READONLY,
                    enabled=True,
                ),
            ],
            focus_hwnd=0x802,
        )

        self.assertEqual(
            wl.extract_control_states(0x801, "edit", user32=u32),
            ["unavailable", "readonly"],
        )
        self.assertEqual(
            wl.extract_control_states(0x802, "edit", user32=u32),
            ["enabled", "focused", "protected"],
        )
        self.assertEqual(
            wl.extract_control_states(0x803, "button", user32=u32),
            ["enabled"],
        )

    def test_msaa_state_flags(self) -> None:
        states = wl.extract_control_states(
            0,
            "listitem",
            msaa_states=(
                wl.STATE_SYSTEM_FOCUSED
                | wl.STATE_SYSTEM_SELECTED
                | wl.STATE_SYSTEM_PROTECTED
            ),
        )
        self.assertEqual(states, ["enabled", "focused", "selected", "protected"])

        mixed_disabled = wl.extract_control_states(
            0,
            "checkbox",
            msaa_states=wl.STATE_SYSTEM_UNAVAILABLE | wl.STATE_SYSTEM_MIXED,
        )
        self.assertEqual(mixed_disabled, ["unavailable", "indeterminate"])


class EnrichControlInfoTests(unittest.TestCase):
    def test_enrich_masks_sensitive_value_when_protected(self) -> None:
        u32 = _FakeUser32(
            [
                _FakeWindow(0x901, "Static", "Mật khẩu:", parent=0x900),
                _FakeWindow(
                    0x902,
                    "Edit",
                    "SuperSecret123",
                    parent=0x900,
                    style=wl.WS_VISIBLE | wl.ES_PASSWORD,
                ),
            ],
            focus_hwnd=0x902,
        )
        raw = Win32ControlInfo(
            name="",
            role="edit",
            value="SuperSecret123",
            parent_hwnd=0x900,
            focusable=True,
            actionable=True,
        )

        enriched = wl.enrich_control_info(raw, hwnd=0x902, user32=u32)
        self.assertEqual(enriched.name, "Mật khẩu:")
        self.assertEqual(enriched.source, "win32")
        self.assertTrue(enriched.protected)
        self.assertEqual(enriched.value, MASKED_VALUE)
        self.assertEqual(enriched.states, ["enabled", "focused", "protected"])

    def test_enrich_with_msaa_protected_and_uia_name(self) -> None:
        raw = Win32ControlInfo(
            name="",
            role="edit",
            value="token-xyz",
            states=["enabled"],
            protected=False,
        )
        enriched = wl.enrich_control_info(
            raw,
            msaa_name="MSAA PIN",
            uia_name="Mã PIN",
            msaa_states=wl.STATE_SYSTEM_PROTECTED | wl.STATE_SYSTEM_FOCUSED,
        )
        self.assertEqual(enriched.name, "Mã PIN")
        self.assertEqual(enriched.source, "uia")
        self.assertTrue(enriched.protected)
        self.assertEqual(enriched.value, MASKED_VALUE)
        self.assertEqual(enriched.states, ["enabled", "focused", "protected"])

    def test_enrich_preserves_non_protected_value_and_normalizes_states(self) -> None:
        raw = Win32ControlInfo(
            name="Ghi chú",
            role="edit",
            value="Hello world",
            states=["enabled", "Focused"],
            source="win32",
            protected=False,
        )
        enriched = wl.enrich_control_info(
            raw,
            msaa_name="Ghi chú mới",
            msaa_states=wl.STATE_SYSTEM_READONLY,
        )
        self.assertEqual(enriched.name, "Ghi chú mới")
        self.assertEqual(enriched.source, "msaa")
        self.assertFalse(enriched.protected)
        self.assertEqual(enriched.value, "Hello world")
        self.assertEqual(enriched.states, ["enabled", "readonly", "focused"])


if __name__ == "__main__":
    unittest.main()
