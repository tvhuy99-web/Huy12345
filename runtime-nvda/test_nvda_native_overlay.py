#!/usr/bin/env python3
# SPDX-License-Identifier: MIT
"""Unit tests for runtime-nvda/nvda_native_overlay.py."""
from __future__ import annotations

import ctypes
from dataclasses import dataclass, field
import unittest

import nvda_native_overlay as no
import win32_common_controls as cc
from winlator_safe_query import MASKED_VALUE


@dataclass
class _FakeNVDAObject:
    windowHandle: int = 0x1001
    IAccessibleChildID: int = 0
    role: object = "unknown"
    name: str = ""
    value: object = None
    states: set[str] = field(default_factory=set)
    isFocusable: object = None
    actionable: object = None
    windowClassName: str = "Button"
    windowStyle: object = None
    protected: bool = False
    treeInterceptor: object = None


class _FakeOverlayUser32:
    """Lightweight user32 mock (no VirtualAllocEx)."""

    def __init__(
        self,
        *,
        hwnd: int = 0x1001,
        class_name: str = "Button",
        style: int = cc.BS_AUTOCHECKBOX,
        text: str = "&Lưu",
        check_state: int = cc.BST_CHECKED,
    ) -> None:
        self.hwnd = hwnd
        self.class_name = class_name
        self.style = style
        self.text = text
        self.check_state = check_state
        self.sent_msgs: list[int] = []

    def IsWindow(self, hwnd: int) -> int:
        return 1 if hwnd == self.hwnd else 0

    def GetClassNameW(self, hwnd: int, buf, max_chars: int) -> int:
        if hwnd != self.hwnd:
            return 0
        txt = self.class_name[: max_chars - 1]
        for i, ch in enumerate(txt):
            buf[i] = ch
        buf[len(txt)] = "\x00"
        return len(txt)

    def GetWindowLongW(self, hwnd: int, index: int) -> int:
        if hwnd == self.hwnd and index == cc.GWL_STYLE:
            return self.style
        return 0

    def SendMessageTimeoutW(
        self, hwnd: int, msg: int, wparam: int, lparam: int, flags: int, timeout: int, p_res
    ) -> int:
        self.sent_msgs.append(msg)
        res_ptr = ctypes.cast(p_res, ctypes.POINTER(ctypes.c_size_t))
        if msg == cc.WM_GETTEXTLENGTH:
            res_ptr[0] = len(self.text)
            return 1
        if msg == cc.WM_GETTEXT:
            raw = (self.text + "\x00").encode("utf-16-le")
            ctypes.memmove(lparam, raw, len(raw))
            res_ptr[0] = len(self.text)
            return 1
        if msg == cc.BM_GETCHECK:
            res_ptr[0] = self.check_state
            return 1
        return 0


class _FakeTreeInterceptor:
    def __init__(self, *, is_alive: bool = True, pass_through: bool = False) -> None:
        self.isAlive = is_alive
        self.passThrough = pass_through
        self.calls: list[str] = []

    def nextHeading(self):
        self.calls.append("nextHeading")
        return {"type": "heading", "text": "Chương 1"}

    def previousHeading(self):
        self.calls.append("previousHeading")
        return {"type": "heading", "text": "Mục lục"}

    def nextLink(self):
        self.calls.append("nextLink")
        return {"type": "link", "text": "Tài liệu"}

    def previousLink(self):
        self.calls.append("previousLink")
        return None

    def nextButton(self):
        self.calls.append("nextButton")
        return {"type": "button", "text": "Gửi"}

    def previousButton(self):
        self.calls.append("previousButton")
        return {"type": "button", "text": "Hủy"}

    def nextFormField(self):
        self.calls.append("nextFormField")
        return {"type": "form_field"}

    def previousFormField(self):
        self.calls.append("previousFormField")
        return {"type": "form_field"}

    def nextList(self):
        self.calls.append("nextList")
        return {"type": "list"}

    def previousList(self):
        self.calls.append("previousList")
        return {"type": "list"}

    def nextTable(self):
        self.calls.append("nextTable")
        return {"type": "table"}

    def previousTable(self):
        self.calls.append("previousTable")
        return {"type": "table"}

    def nextParagraph(self):
        self.calls.append("nextParagraph")
        return {"type": "paragraph"}

    def previousParagraph(self):
        self.calls.append("previousParagraph")
        return {"type": "paragraph"}


class TestWinlatorNativeOverlay(unittest.TestCase):
    """Tests for 4.1: should_apply_overlay and WinlatorNativeOverlay."""

    def test_should_apply_overlay_gating(self) -> None:
        # Unknown role -> True
        self.assertTrue(no.should_apply_overlay(_FakeNVDAObject(role="unknown", name="OK"), []))
        # Empty name -> True
        self.assertTrue(no.should_apply_overlay(_FakeNVDAObject(role="button", name=""), []))
        # Valid role & name -> False
        self.assertFalse(no.should_apply_overlay(_FakeNVDAObject(role="button", name="OK"), []))
        # Child IAccessible (childID != 0) -> False
        self.assertFalse(
            no.should_apply_overlay(_FakeNVDAObject(IAccessibleChildID=3, role="unknown", name=""), [])
        )
        # Already in cls_list -> False
        self.assertFalse(
            no.should_apply_overlay(_FakeNVDAObject(role="unknown"), [no.WinlatorNativeOverlay])
        )
        # Invalid hwnd -> False
        self.assertFalse(no.should_apply_overlay(_FakeNVDAObject(windowHandle=0), []))

    def test_supplements_missing_fields_without_overwriting_valid_nvda_data(self) -> None:
        u32 = _FakeOverlayUser32(
            hwnd=0x1001,
            class_name="Button",
            style=cc.BS_AUTOCHECKBOX,
            text="&Tự động lưu",
            check_state=cc.BST_CHECKED,
        )
        obj = _FakeNVDAObject(
            windowHandle=0x1001,
            role="unknown",
            name="",
            states={"focused"},
        )
        overlay = no.WinlatorNativeOverlay(obj, user32=u32)
        self.assertEqual(overlay._get_role(), "checkbox")
        self.assertEqual(overlay._get_name(), "Tự động lưu")
        self.assertIn("checked", overlay._get_states())
        self.assertIn("focused", overlay._get_states())
        self.assertTrue(overlay._get_isFocusable())
        self.assertTrue(overlay._get_actionable())

        # Valid NVDA role & name must NEVER be overwritten
        obj_valid = _FakeNVDAObject(
            windowHandle=0x1001,
            role="nvda_custom_button",
            name="Tên gốc NVDA",
            value="Giá trị gốc",
        )
        overlay_v = no.WinlatorNativeOverlay(obj_valid, user32=u32)
        self.assertEqual(overlay_v._get_role(), "nvda_custom_button")
        self.assertEqual(overlay_v._get_name(), "Tên gốc NVDA")
        self.assertEqual(overlay_v._get_value(), "Giá trị gốc")

    def test_child_iaccessible_never_replaced_by_hwnd_data(self) -> None:
        u32 = _FakeOverlayUser32(hwnd=0x1001, class_name="Button", text="HWND Label")
        child = _FakeNVDAObject(
            windowHandle=0x1001,
            IAccessibleChildID=5,
            role="unknown",
            name="",
        )
        overlay = no.WinlatorNativeOverlay(child, user32=u32)
        self.assertEqual(overlay._get_role(), "unknown")
        self.assertEqual(overlay._get_name(), "")
        self.assertEqual(u32.sent_msgs, [])

    def test_password_protection_never_reads_or_returns_secret(self) -> None:
        u32 = _FakeOverlayUser32(
            hwnd=0x1001,
            class_name="Edit",
            style=cc.ES_PASSWORD,
            text="Secret123",
        )
        obj = _FakeNVDAObject(
            windowHandle=0x1001,
            role="edit",
            name="Mật khẩu",
            value="Secret123",
            windowClassName="Edit",
            windowStyle=cc.ES_PASSWORD,
        )
        overlay = no.WinlatorNativeOverlay(obj, user32=u32)
        self.assertEqual(overlay._get_value(), MASKED_VALUE)
        self.assertNotIn(cc.WM_GETTEXT, u32.sent_msgs)

        # Also protected when State.PROTECTED is in states
        obj2 = _FakeNVDAObject(
            windowHandle=0x1001,
            role="edit",
            states={"State.PROTECTED"},
            value="TopSecret",
        )
        overlay2 = no.WinlatorNativeOverlay(obj2, user32=u32)
        self.assertEqual(overlay2._get_value(), MASKED_VALUE)


class TestUIAConfigGuard(unittest.TestCase):
    """Tests for 4.2: per-(process_name, window_class) UIA timeout isolation."""

    def test_isolates_hanging_target_without_affecting_other_apps(self) -> None:
        guard = no.UIAConfigGuard(threshold=2)

        self.assertTrue(guard.allow_uia("appA.exe", "SysListView32"))
        guard.record_failure("appA.exe", "SysListView32", reason="timeout")
        self.assertTrue(guard.allow_uia("appA.exe", "SysListView32"))

        # Second consecutive failure triggers isolation
        guard.record_failure("appA.exe", "SysListView32", reason="timeout")
        self.assertTrue(guard.is_uia_isolated("AppA.exe", "syslistview32"))
        self.assertEqual(guard.recommended_backend("appA.exe", "SysListView32"), "msaa_win32")

        # Other apps and classes remain unaffected
        self.assertTrue(guard.allow_uia("appB.exe", "DirectUIHWND"))
        self.assertEqual(guard.recommended_backend("appB.exe", "DirectUIHWND"), "uia")
        self.assertTrue(guard.allow_uia("appA.exe", "Button"))

        # Success resets consecutive failures; clear_isolation restores UIA
        guard.record_success("appB.exe", "DirectUIHWND")
        guard.clear_isolation("appA.exe", "SysListView32")
        self.assertTrue(guard.allow_uia("appA.exe", "SysListView32"))


class TestBrowseModeNavigator(unittest.TestCase):
    """Tests for 4.5: BrowseModeNavigator element navigation & validation."""

    def test_reports_unsupported_when_no_valid_tree_interceptor(self) -> None:
        nav = no.BrowseModeNavigator()
        for obj in (
            None,
            _FakeNVDAObject(treeInterceptor=None),
            _FakeNVDAObject(treeInterceptor=_FakeTreeInterceptor(is_alive=False)),
            _FakeNVDAObject(treeInterceptor=_FakeTreeInterceptor(pass_through=True)),
        ):
            res = nav.navigate(obj, "heading", direction="next")
            self.assertFalse(res.ok)
            self.assertIn("không hỗ trợ chế độ duyệt", res.message)

    def test_navigates_all_element_types_forward_and_backward(self) -> None:
        nav = no.BrowseModeNavigator()
        ti = _FakeTreeInterceptor()
        obj = _FakeNVDAObject(treeInterceptor=ti)

        for elem in no.SUPPORTED_BROWSE_ELEMENTS:
            res_f = nav.navigate(obj, elem, direction="next")
            self.assertTrue(res_f.ok, msg=f"forward failed for {elem}")
            res_b = nav.navigate(obj, elem, direction="previous")
            if elem == "link":
                self.assertFalse(res_b.ok)
                self.assertEqual(res_b.reason, "no_more_elements")
            else:
                self.assertTrue(res_b.ok, msg=f"backward failed for {elem}")

        with self.assertRaises(ValueError):
            nav.navigate(obj, "invalid_elem")
        with self.assertRaises(ValueError):
            nav.navigate(obj, "heading", direction="sideways")


if __name__ == "__main__":
    unittest.main()
