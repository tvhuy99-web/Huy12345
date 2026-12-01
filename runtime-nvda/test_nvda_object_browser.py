#!/usr/bin/env python3
# SPDX-License-Identifier: MIT
"""Unit tests for runtime-nvda/nvda_object_browser.py."""
from __future__ import annotations

import ctypes
from dataclasses import dataclass, field
import unittest

import nvda_object_browser as ob
import win32_common_controls as cc
from winlator_safe_query import MASKED_VALUE, Win32ControlInfo


@dataclass
class _FakeWindow:
    hwnd: int
    parent: int = 0
    children: list[int] = field(default_factory=list)
    class_name: str = "Button"
    style: int = 0
    text: str = ""
    visible: bool = True
    enabled: bool = True
    control_id: int = 0
    check_state: int = cc.BST_UNCHECKED
    valid: bool = True


class _FakeBrowserUser32:
    """In-memory mock of user32.dll for ObjectBrowser and activate_browsed_object."""

    def __init__(self, root_hwnd: int = 0x1000) -> None:
        self.root_hwnd = root_hwnd
        self.windows: dict[int, _FakeWindow] = {}
        self.sent_messages: list[tuple[int, int, int, int]] = []
        self.focused_hwnds: list[int] = []

    def add_window(self, win: _FakeWindow) -> None:
        self.windows[win.hwnd] = win
        if win.parent and win.parent in self.windows:
            parent_win = self.windows[win.parent]
            if win.hwnd not in parent_win.children:
                parent_win.children.append(win.hwnd)

    def IsWindow(self, hwnd: int) -> int:
        w = self.windows.get(hwnd)
        return 1 if (w is not None and w.valid) else 0

    def IsWindowVisible(self, hwnd: int) -> int:
        w = self.windows.get(hwnd)
        return 1 if (w is not None and w.visible) else 0

    def IsWindowEnabled(self, hwnd: int) -> int:
        w = self.windows.get(hwnd)
        return 1 if (w is not None and w.enabled) else 0

    def GetAncestor(self, hwnd: int, flags: int) -> int:
        cur = self.windows.get(hwnd)
        while cur is not None and cur.parent and cur.parent in self.windows:
            cur = self.windows[cur.parent]
        return cur.hwnd if cur is not None else 0

    def GetWindow(self, hwnd: int, cmd: int) -> int:
        w = self.windows.get(hwnd)
        if w is None:
            return 0
        if cmd == ob.GW_CHILD:
            return w.children[0] if w.children else 0
        if cmd == ob.GW_HWNDNEXT:
            if w.parent and w.parent in self.windows:
                siblings = self.windows[w.parent].children
                if hwnd in siblings:
                    idx = siblings.index(hwnd)
                    if idx + 1 < len(siblings):
                        return siblings[idx + 1]
            return 0
        return 0

    def GetClassNameW(self, hwnd: int, buf, max_chars: int) -> int:
        w = self.windows.get(hwnd)
        if w is None:
            return 0
        txt = w.class_name[: max_chars - 1]
        for i, ch in enumerate(txt):
            buf[i] = ch
        buf[len(txt)] = "\x00"
        return len(txt)

    def GetWindowLongW(self, hwnd: int, index: int) -> int:
        w = self.windows.get(hwnd)
        return w.style if (w is not None and index == cc.GWL_STYLE) else 0

    def GetDlgCtrlID(self, hwnd: int) -> int:
        w = self.windows.get(hwnd)
        return w.control_id if w is not None else 0

    def SetFocus(self, hwnd: int) -> int:
        self.focused_hwnds.append(hwnd)
        return hwnd

    def SendMessageTimeoutW(
        self, hwnd: int, msg: int, wparam: int, lparam: int, flags: int, timeout: int, p_res
    ) -> int:
        self.sent_messages.append((hwnd, msg, wparam, lparam))
        res_ptr = ctypes.cast(p_res, ctypes.POINTER(ctypes.c_size_t))
        w = self.windows.get(hwnd)
        if w is None:
            return 0
        if msg == cc.WM_GETTEXTLENGTH:
            res_ptr[0] = len(w.text)
            return 1
        if msg == cc.WM_GETTEXT:
            raw = (w.text + "\x00").encode("utf-16-le")
            ctypes.memmove(lparam, raw, len(raw))
            res_ptr[0] = len(w.text)
            return 1
        if msg == ob.BM_CLICK:
            w.check_state = cc.BST_CHECKED if w.check_state == cc.BST_UNCHECKED else cc.BST_UNCHECKED
            res_ptr[0] = 1
            return 1
        if msg == cc.BM_GETCHECK:
            res_ptr[0] = w.check_state
            return 1
        if msg in (ob.TCM_SETCURSEL, ob.CB_SHOWDROPDOWN, ob.TB_PRESSBUTTON):
            res_ptr[0] = 1
            return 1
        return 0


class TestObjectBrowser(unittest.TestCase):
    """Tests for 3.1 and 3.5: bounded browsing, dedup, password safety, Win32 fallback."""

    def test_nested_traversal_prioritization_and_dedup(self) -> None:
        u32 = _FakeBrowserUser32(root_hwnd=0x1000)
        u32.add_window(_FakeWindow(0x1000, class_name="Dialog"))
        # Depth 1: hidden button, visible statictext, visible panel
        u32.add_window(_FakeWindow(0x1001, parent=0x1000, class_name="Button", text="Ẩn", visible=False))
        u32.add_window(_FakeWindow(0x1002, parent=0x1000, class_name="TStaticText", text="Thông báo", visible=True))
        u32.add_window(_FakeWindow(0x1003, parent=0x1000, class_name="Panel", visible=True))
        # Depth 2 under Panel: visible button
        u32.add_window(_FakeWindow(0x1004, parent=0x1003, class_name="Button", text="Lưu", visible=True))

        # MSAA provider returns a duplicate of button "Lưu" plus a nested MSAA link
        def msaa_provider(hwnd: int, depth: int):
            if hwnd == 0x1004:
                return [
                    {
                        "hwnd": 0x1004,
                        "child_id": 0,
                        "role": "button",
                        "name": "Lưu",
                        "visible": True,
                        "actionable": True,
                        "focusable": True,
                        "children": [
                            {
                                "hwnd": 0x1004,
                                "child_id": 1,
                                "role": "link",
                                "name": "Trợ giúp",
                                "visible": True,
                                "actionable": True,
                            }
                        ],
                    }
                ]
            return []

        browser = ob.ObjectBrowser(user32=u32, msaa_provider=msaa_provider)
        res = browser.browse(0x1000, pid=123, structure_sig="v1")
        self.assertFalse(res.has_more)
        self.assertTrue(res.refreshed)

        # Dedup: (0x1004, 0, "button", "Lưu") appears only once
        luu_count = sum(1 for it in res.items if it.name == "Lưu" and it.role == "button")
        self.assertEqual(luu_count, 1)

        # Prioritization: visible interactive items before visible statictext, hidden last
        names = [it.name for it in res.items]
        self.assertIn("Thông báo", names)  # informative non-interactive preserved
        self.assertLess(names.index("Lưu"), names.index("Thông báo"))
        self.assertLess(names.index("Thông báo"), names.index("Ẩn"))

        # Must NEVER change focus during browsing
        self.assertEqual(u32.focused_hwnds, [])

    def test_bounds_max_items_depth_time_budget_and_continuation(self) -> None:
        u32 = _FakeBrowserUser32(root_hwnd=0x2000)
        u32.add_window(_FakeWindow(0x2000, class_name="Dialog"))
        for i in range(1, 7):
            u32.add_window(
                _FakeWindow(0x2000 + i, parent=0x2000, class_name="Button", text=f"Nút {i}")
            )
        # Depth > max_depth=1 should be skipped
        u32.add_window(_FakeWindow(0x2100, parent=0x2001, class_name="Button", text="Quá sâu"))

        browser = ob.ObjectBrowser(max_items=3, max_depth=1, time_budget=1.0, user32=u32)
        r1 = browser.browse(0x2000, pid=1, structure_sig="s1")
        self.assertEqual(len(r1.items), 3)
        self.assertTrue(r1.has_more)

        r2 = browser.browse(0x2000, pid=1, structure_sig="s1", continue_existing=True)
        self.assertEqual(len(r2.items), 6)
        self.assertFalse(r2.has_more)
        self.assertFalse(r2.refreshed)
        self.assertNotIn("Quá sâu", [it.name for it in r2.items])

        # Refresh when structure_sig changes
        r3 = browser.browse(0x2000, pid=1, structure_sig="s2", continue_existing=True)
        self.assertTrue(r3.refreshed)

        # Time budget limit
        ticks = iter([0.0, 0.05, 0.30])
        browser_t = ob.ObjectBrowser(
            max_items=96, max_depth=6, time_budget=0.25, user32=u32, clock=lambda: next(ticks, 0.30)
        )
        rt = browser_t.browse(0x2000, pid=1, structure_sig="s1")
        self.assertTrue(rt.has_more)

    def test_password_protection_and_missing_msaa_win32_fallback(self) -> None:
        u32 = _FakeBrowserUser32(root_hwnd=0x3000)
        u32.add_window(_FakeWindow(0x3000, class_name="Dialog"))
        u32.add_window(
            _FakeWindow(
                0x3001,
                parent=0x3000,
                class_name="Edit",
                style=cc.ES_PASSWORD,
                text="SecretPass!",
            )
        )
        u32.add_window(
            _FakeWindow(0x3002, parent=0x3000, class_name="Button", text="Xác nhận")
        )

        # MSAA node for 0x3002 is missing both name and role -> must fall back to Win32
        def msaa_provider(hwnd: int, _depth: int):
            if hwnd == 0x3002:
                return [{"hwnd": 0x3002, "child_id": 0, "role": "", "name": "", "visible": True}]
            return []

        browser = ob.ObjectBrowser(user32=u32, msaa_provider=msaa_provider)
        res = browser.browse(0x3000, pid=1, structure_sig="pw")

        pw_items = [it for it in res.items if it.hwnd == 0x3001]
        self.assertEqual(len(pw_items), 1)
        self.assertTrue(pw_items[0].protected)
        self.assertEqual(pw_items[0].value, MASKED_VALUE)
        self.assertNotIn("SecretPass!", str(pw_items[0]))

        btn_items = [it for it in res.items if it.hwnd == 0x3002]
        self.assertEqual(len(btn_items), 1)
        self.assertEqual(btn_items[0].name, "Xác nhận")
        self.assertEqual(btn_items[0].role, "button")
        self.assertEqual(btn_items[0].source, "win32")


class TestActivateBrowsedObject(unittest.TestCase):
    """Tests for 3.2: pre-action re-verification and per-control activation."""

    def test_verification_blocks_stale_hidden_disabled_or_changed_controls(self) -> None:
        u32 = _FakeBrowserUser32(root_hwnd=0x4000)
        u32.add_window(_FakeWindow(0x4000, class_name="Dialog"))
        u32.add_window(
            _FakeWindow(0x4001, parent=0x4000, class_name="Button", control_id=10, visible=False)
        )
        entry = ob.BrowsedObject(
            hwnd=0x4001, role="button", name="OK", control_id=10, class_name="Button"
        )

        self.assertEqual(ob.activate_browsed_object(entry, 0x4000, user32=u32).reason, "window_not_visible")
        u32.windows[0x4001].visible = True
        u32.windows[0x4001].enabled = False
        self.assertEqual(ob.activate_browsed_object(entry, 0x4000, user32=u32).reason, "window_disabled")
        u32.windows[0x4001].enabled = True
        u32.windows[0x4001].control_id = 99
        self.assertEqual(ob.activate_browsed_object(entry, 0x4000, user32=u32).reason, "control_id_changed")
        u32.windows[0x4001].control_id = 10
        u32.windows[0x4001].class_name = "Edit"
        self.assertEqual(ob.activate_browsed_object(entry, 0x4000, user32=u32).reason, "class_name_changed")
        u32.windows[0x4001].class_name = "Button"
        self.assertEqual(ob.activate_browsed_object(entry, 0x9999, user32=u32).reason, "ancestor_mismatch")
        u32.windows[0x4001].valid = False
        self.assertEqual(ob.activate_browsed_object(entry, 0x4000, user32=u32).reason, "window_destroyed")
        self.assertEqual(u32.sent_messages, [])

    def test_standard_activation_across_control_types(self) -> None:
        u32 = _FakeBrowserUser32(root_hwnd=0x5000)
        u32.add_window(_FakeWindow(0x5000, class_name="Dialog"))
        u32.add_window(_FakeWindow(0x5001, parent=0x5000, class_name="Button"))
        u32.add_window(_FakeWindow(0x5002, parent=0x5000, class_name="Button", style=cc.BS_AUTOCHECKBOX))
        u32.add_window(_FakeWindow(0x5003, parent=0x5000, class_name="SysTabControl32"))
        u32.add_window(_FakeWindow(0x5004, parent=0x5000, class_name="ComboBox"))
        u32.add_window(_FakeWindow(0x5005, parent=0x5000, class_name="ToolbarWindow32"))
        u32.add_window(_FakeWindow(0x5006, parent=0x5000, class_name="Edit"))
        u32.add_window(_FakeWindow(0x5007, parent=0x5000, class_name="SysListView32"))
        u32.add_window(_FakeWindow(0x5008, parent=0x5000, class_name="msctls_trackbar32"))

        focused: list[int] = []
        focus_fn = lambda h: (focused.append(h), True)[1]

        # Button BM_CLICK
        r_btn = ob.activate_browsed_object(
            ob.BrowsedObject(hwnd=0x5001, role="button"), 0x5000, user32=u32
        )
        self.assertTrue(r_btn.ok)
        self.assertEqual(r_btn.method, "BM_CLICK")

        # CheckBox BM_CLICK + post-state verification
        r_chk = ob.activate_browsed_object(
            ob.BrowsedObject(hwnd=0x5002, role="checkbox"), 0x5000, user32=u32
        )
        self.assertTrue(r_chk.ok)
        self.assertIn("checked", r_chk.post_states)

        # Tab TCM_SETCURSEL
        r_tab = ob.activate_browsed_object(
            ob.BrowsedObject(hwnd=0x5003, role="tab", position=(2, 4)), 0x5000, user32=u32
        )
        self.assertTrue(r_tab.ok)
        self.assertEqual(r_tab.method, "TCM_SETCURSEL")

        # ComboBox focus + CB_SHOWDROPDOWN
        r_cb = ob.activate_browsed_object(
            ob.BrowsedObject(hwnd=0x5004, role="combobox"), 0x5000, user32=u32, focus_fn=focus_fn
        )
        self.assertTrue(r_cb.ok)
        self.assertEqual(r_cb.method, "CB_SHOWDROPDOWN")
        self.assertIn(0x5004, focused)

        # Toolbar TB_PRESSBUTTON
        r_tb = ob.activate_browsed_object(
            ob.BrowsedObject(hwnd=0x5005, role="toolbarbutton", command_id=101),
            0x5000,
            user32=u32,
        )
        self.assertTrue(r_tb.ok)
        self.assertEqual(r_tb.method, "TB_PRESSBUTTON")

        # Link / MenuItem via doAction (and failure when missing)
        called = []
        r_link = ob.activate_browsed_object(
            ob.BrowsedObject(hwnd=0, role="link", do_action=lambda: (called.append(1), True)[1]),
            0x5000,
            user32=u32,
        )
        self.assertTrue(r_link.ok)
        self.assertEqual(len(called), 1)
        r_menu_fail = ob.activate_browsed_object(
            ob.BrowsedObject(hwnd=0x5001, role="menuitem"), 0x5000, user32=u32
        )
        self.assertFalse(r_menu_fail.ok)

        # Edit, ListView, Slider focus
        for h, role in ((0x5006, "edit"), (0x5007, "listview"), (0x5008, "slider")):
            r_f = ob.activate_browsed_object(
                ob.BrowsedObject(hwnd=h, role=role), 0x5000, user32=u32, focus_fn=focus_fn
            )
            self.assertTrue(r_f.ok)
            self.assertEqual(r_f.method, "focus")
            self.assertIn(h, focused)


if __name__ == "__main__":
    unittest.main()
