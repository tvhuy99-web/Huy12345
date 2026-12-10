#!/usr/bin/env python3
"""Unit tests for runtime-nvda/win32_dialogs.py."""
from __future__ import annotations

import ctypes
from dataclasses import dataclass
import unittest
from typing import Dict, List

import win32_dialogs as wd
import win32_labels as wl


@dataclass
class _FakeWnd:
    hwnd: int
    cls: str
    text: str = ""
    parent: int = 0
    style: int = wl.WS_VISIBLE
    ctrl_id: int = 0
    visible: bool = True
    enabled: bool = True
    progress_pos: int = 0
    progress_min: int = 0
    progress_max: int = 100
    tab_count: int = 0
    tab_cur: int = 0


class _FakeDialogUser32:
    """In-memory mock of user32.dll for dialog enumeration, messages, and wizard tracking."""

    def __init__(
        self,
        windows: List[_FakeWnd],
        *,
        focus_hwnd: int = 0,
        def_id_by_dialog: Dict[int, int] | None = None,
    ) -> None:
        self._windows: Dict[int, _FakeWnd] = {w.hwnd: w for w in windows}
        self._children_by_parent: Dict[int, List[int]] = {}
        for w in windows:
            self._children_by_parent.setdefault(w.parent, []).append(w.hwnd)
        self.focus_hwnd = focus_hwnd
        self.def_id_by_dialog = def_id_by_dialog or {}
        self.get_window_text_calls: List[int] = []

    def GetAncestor(self, hwnd: int, flag: int) -> int:
        if flag == wl.GA_PARENT and hwnd in self._windows:
            return self._windows[hwnd].parent
        return 0

    def GetParent(self, hwnd: int) -> int:
        return self._windows[hwnd].parent if hwnd in self._windows else 0

    def GetDlgCtrlID(self, hwnd: int) -> int:
        w = self._windows.get(hwnd)
        return w.ctrl_id if w else 0

    def GetWindow(self, hwnd: int, cmd: int) -> int:
        if cmd == wd.GW_CHILD:
            children = self._children_by_parent.get(hwnd, [])
            return children[0] if children else 0
        if cmd == wd.GW_HWNDNEXT and hwnd in self._windows:
            parent = self._windows[hwnd].parent
            siblings = self._children_by_parent.get(parent, [])
            idx = siblings.index(hwnd)
            return siblings[idx + 1] if idx + 1 < len(siblings) else 0
        if cmd == wl.GW_HWNDPREV and hwnd in self._windows:
            parent = self._windows[hwnd].parent
            siblings = self._children_by_parent.get(parent, [])
            idx = siblings.index(hwnd)
            return siblings[idx - 1] if idx > 0 else 0
        return 0

    def GetClassNameW(self, hwnd: int, buf, max_count: int) -> int:
        w = self._windows.get(hwnd)
        if not w:
            return 0
        val = w.cls[: max_count - 1]
        buf.value = val
        return len(val)

    def GetWindowTextW(self, hwnd: int, buf, max_count: int) -> int:
        self.get_window_text_calls.append(hwnd)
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
        return w.style if index == wl.GWL_STYLE else 0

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
        w = self._windows.get(hwnd)
        if not w:
            return 0
        val = 0
        if msg == wd.DM_GETDEFID:
            def_id = self.def_id_by_dialog.get(hwnd, 0)
            val = ((wd.DC_HASDEFID << 16) | def_id) if def_id else 0
        elif msg == wd.PBM_GETPOS:
            val = w.progress_pos
        elif msg == wd.PBM_GETRANGE:
            val = w.progress_min if wparam == 1 else w.progress_max
        elif msg == wd.TCM_GETITEMCOUNT:
            val = w.tab_count
        elif msg == wd.TCM_GETCURSEL:
            val = w.tab_cur
        ctypes.cast(p_result, ctypes.POINTER(ctypes.c_size_t))[0] = val
        return 1


class ClassifyDialogTests(unittest.TestCase):
    def test_classify_all_dialog_types(self) -> None:
        self.assertEqual(
            wd.classify_dialog(
                1,
                "#32770",
                "Thông báo",
                [
                    {"class_name": "Static", "role": "static", "text": "Đã lưu thành công."},
                    {"class_name": "Button", "role": "button", "text": "OK"},
                ],
            ),
            "messagebox",
        )

        self.assertEqual(
            wd.classify_dialog(
                2,
                "#32770",
                "Open",
                [
                    {"class_name": "Static", "role": "static", "text": "File name:"},
                    {"class_name": "Edit", "role": "edit", "text": ""},
                    {"class_name": "SysListView32", "role": "listview", "text": ""},
                    {"class_name": "Button", "role": "button", "text": "&Open"},
                    {"class_name": "Button", "role": "button", "text": "Cancel"},
                ],
            ),
            "open_save",
        )

        self.assertEqual(
            wd.classify_dialog(
                3,
                "#32770",
                "Display Properties",
                [
                    {"class_name": "SysTabControl32", "role": "tabcontrol", "text": ""},
                    {"class_name": "Button", "role": "button", "text": "OK"},
                    {"class_name": "Button", "role": "button", "text": "Cancel"},
                    {"class_name": "Button", "role": "button", "text": "Apply"},
                ],
            ),
            "property_sheet",
        )

        self.assertEqual(
            wd.classify_dialog(
                4,
                "#32770",
                "MyApp Setup",
                [
                    {"class_name": "Static", "role": "static", "text": "Welcome"},
                    {"class_name": "Button", "role": "button", "text": "&Next >"},
                    {"class_name": "Button", "role": "button", "text": "Cancel"},
                ],
            ),
            "installer",
        )
        self.assertEqual(
            wd.classify_dialog(5, "TWizardForm", "Setup - Inno", []),
            "installer",
        )
        self.assertEqual(
            wd.classify_dialog(6, "MsiDialogCloseClass", "MSI Installer", []),
            "installer",
        )

        self.assertEqual(
            wd.classify_dialog(
                7,
                "#32770",
                "Xác nhận xóa",
                [
                    {"class_name": "Static", "role": "static", "text": "Bạn có chắc muốn xóa?"},
                    {"class_name": "Button", "role": "button", "text": "Xóa"},
                    {"class_name": "Button", "role": "button", "text": "Hủy"},
                ],
            ),
            "confirm_error_dialog",
        )

        self.assertEqual(
            wd.classify_dialog(
                8,
                "#32770",
                "Find",
                [
                    {"class_name": "Static", "role": "static", "text": "Find what:"},
                    {"class_name": "Edit", "role": "edit", "text": ""},
                    {"class_name": "Button", "role": "button", "text": "Find Next"},
                ],
            ),
            "generic_dialog",
        )


class ReadDialogSnapshotTests(unittest.TestCase):
    def test_messagebox_snapshot_filters_duplicates_junk_and_uses_dm_getdefid(self) -> None:
        dlg = 0x100
        u32 = _FakeDialogUser32(
            [
                _FakeWnd(dlg, "#32770", "Thông báo"),
                _FakeWnd(0x101, "Static", "Thông báo", parent=dlg),
                _FakeWnd(0x102, "Static", "---", parent=dlg),
                _FakeWnd(0x103, "Static", "Đã hoàn tất sao lưu.", parent=dlg),
                _FakeWnd(0x104, "Static", "Đã hoàn tất sao lưu.", parent=dlg),
                _FakeWnd(0x105, "Static", "Ẩn", parent=dlg, visible=False),
                _FakeWnd(0x106, "Button", "&OK", parent=dlg, ctrl_id=1),
                _FakeWnd(0x107, "Button", "&Cancel", parent=dlg, ctrl_id=2),
            ],
            focus_hwnd=0x107,
            def_id_by_dialog={dlg: 1},
        )

        snap = wd.read_dialog_snapshot(dlg, user32=u32)
        self.assertEqual(snap.dialog_type, "messagebox")
        self.assertEqual(snap.messages, ["Đã hoàn tất sao lưu."])
        self.assertEqual(snap.default_button, "OK")
        self.assertEqual(snap.buttons, ["OK", "Cancel"])
        self.assertEqual(snap.focused_control["name"], "Cancel")

        speech = wd.format_dialog_speech(snap)
        self.assertIn("Thông báo", speech)
        self.assertIn("Đã hoàn tất sao lưu.", speech)
        self.assertIn("Nút mặc định: OK", speech)
        self.assertIn("Đang chọn: Cancel", speech)

    def test_never_reads_edit_or_password_content_and_reads_syslink_progress(self) -> None:
        dlg = 0x200
        u32 = _FakeDialogUser32(
            [
                _FakeWnd(dlg, "#32770", "Cài đặt tài khoản"),
                _FakeWnd(0x201, "Static", "Mã khóa:", parent=dlg),
                _FakeWnd(0x202, "Edit", "TOP_SECRET_PASSWORD", parent=dlg, style=wl.WS_VISIBLE | wl.ES_PASSWORD),
                _FakeWnd(0x203, "SysLink", 'Xem <a href="https://example.com">Điều khoản sử dụng</a>', parent=dlg),
                _FakeWnd(0x204, "msctls_progress32", "", parent=dlg, progress_pos=60, progress_min=0, progress_max=100),
                _FakeWnd(0x205, "Button", "&Tiếp tục", parent=dlg, style=wl.WS_VISIBLE | wl.BS_DEFPUSHBUTTON),
            ],
            focus_hwnd=0x202,
        )

        snap = wd.read_dialog_snapshot(dlg, user32=u32)
        self.assertNotIn(0x202, u32.get_window_text_calls)
        self.assertEqual(snap.links, ["Xem Điều khoản sử dụng"])
        self.assertEqual(snap.progress["percent"], 60)
        self.assertEqual(snap.default_button, "Tiếp tục")
        self.assertEqual(snap.inputs[0]["label"], "Mã khóa:")
        self.assertTrue(snap.inputs[0]["protected"])

        speech = wd.format_dialog_speech(snap)
        self.assertNotIn("TOP_SECRET_PASSWORD", speech)
        self.assertIn("Tiến trình 60%", speech)
        self.assertIn("Xem Điều khoản sử dụng", speech)

    def test_known_wrapped_labels_are_read_but_custom_values_are_not(self) -> None:
        dlg = 0x280
        u32 = _FakeDialogUser32([
            _FakeWnd(dlg, "#32770", "Confirm Exit"),
            _FakeWnd(0x281, "WindowsForms10.STATIC.app.0.test", "Save before closing?", parent=dlg),
            _FakeWnd(0x282, "_EL_Label", "Choose an action", parent=dlg),
            _FakeWnd(0x283, "CustomCanvas", "PRIVATE_VALUE", parent=dlg),
            _FakeWnd(0x284, "WindowsForms10.EDIT.app.0.test", "SECRET", parent=dlg),
            _FakeWnd(0x285, "Button", "&Yes", parent=dlg),
        ])
        snap = wd.read_dialog_snapshot(dlg, user32=u32)
        self.assertEqual(snap.messages, ["Save before closing?", "Choose an action"])
        self.assertNotIn(0x283, u32.get_window_text_calls)
        self.assertNotIn(0x284, u32.get_window_text_calls)
        self.assertNotIn("PRIVATE_VALUE", wd.format_dialog_speech(snap))

    def test_open_save_and_property_sheet_snapshots(self) -> None:
        open_dlg = 0x300
        u32_open = _FakeDialogUser32([
            _FakeWnd(open_dlg, "#32770", "Open"),
            _FakeWnd(0x301, "Static", "File name:", parent=open_dlg),
            _FakeWnd(0x302, "Edit", "secret_draft.txt", parent=open_dlg),
            _FakeWnd(0x303, "SysListView32", "", parent=open_dlg),
            _FakeWnd(0x304, "Button", "&Open", parent=open_dlg, style=wl.WS_VISIBLE | wl.BS_DEFPUSHBUTTON),
            _FakeWnd(0x305, "Button", "Cancel", parent=open_dlg),
        ])
        snap_open = wd.read_dialog_snapshot(open_dlg, user32=u32_open)
        self.assertEqual(snap_open.dialog_type, "open_save")
        self.assertNotIn(0x302, u32_open.get_window_text_calls)

        prop_dlg = 0x400
        u32_prop = _FakeDialogUser32([
            _FakeWnd(prop_dlg, "#32770", "System Properties"),
            _FakeWnd(0x401, "SysTabControl32", "", parent=prop_dlg, tab_count=4, tab_cur=1),
            _FakeWnd(0x402, "Button", "OK", parent=prop_dlg, style=wl.WS_VISIBLE | wl.BS_DEFPUSHBUTTON),
            _FakeWnd(0x403, "Button", "Cancel", parent=prop_dlg),
            _FakeWnd(0x404, "Button", "Apply", parent=prop_dlg, ctrl_id=12321),
        ])
        snap_prop = wd.read_dialog_snapshot(prop_dlg, user32=u32_prop)
        self.assertEqual(snap_prop.dialog_type, "property_sheet")
        self.assertEqual(snap_prop.tabs, ["tab:2/4"])

    def test_bounds_max_controls_48(self) -> None:
        dlg = 0x500
        children = [_FakeWnd(dlg, "#32770", "Large Dialog")]
        for i in range(60):
            children.append(_FakeWnd(0x501 + i, "Static", f"Item {i}", parent=dlg))
        u32 = _FakeDialogUser32(children)

        snap = wd.read_dialog_snapshot(dlg, user32=u32)
        self.assertTrue(snap.limited)
        self.assertEqual(len(snap.controls), 48)


class WizardPageTrackerTests(unittest.TestCase):
    def test_nsis_and_inno_page_transitions_same_hwnd_and_focus_only_suppressed(self) -> None:
        tracker = WizardPageTracker = wd.WizardPageTracker()
        wizard_hwnd = 0x9000

        u32_p1 = _FakeDialogUser32(
            [
                _FakeWnd(wizard_hwnd, "#32770", "App Setup"),
                _FakeWnd(0x9001, "Static", "Chào mừng đến trình cài đặt App", parent=wizard_hwnd),
                _FakeWnd(0x9002, "Button", "&Next >", parent=wizard_hwnd, style=wl.WS_VISIBLE | wl.BS_DEFPUSHBUTTON),
                _FakeWnd(0x9003, "Button", "Cancel", parent=wizard_hwnd),
            ],
            focus_hwnd=0x9002,
        )
        snap1 = wd.read_dialog_snapshot(wizard_hwnd, user32=u32_p1)
        self.assertEqual(snap1.dialog_type, "installer")
        upd1 = tracker.update(snap1)
        self.assertTrue(upd1.is_first_page)
        self.assertTrue(upd1.is_new_page)
        self.assertIn("App Setup", upd1.speech)
        self.assertIn("Chào mừng đến trình cài đặt App", upd1.speech)

        u32_p1.focus_hwnd = 0x9003
        snap1_tab = wd.read_dialog_snapshot(wizard_hwnd, user32=u32_p1)
        upd_tab = tracker.update(snap1_tab)
        self.assertFalse(upd_tab.is_new_page)
        self.assertEqual(upd_tab.speech, "")

        u32_p2 = _FakeDialogUser32(
            [
                _FakeWnd(wizard_hwnd, "#32770", "App Setup"),
                _FakeWnd(0x9011, "Static", "Thỏa thuận cấp phép", parent=wizard_hwnd),
                _FakeWnd(0x9012, "Static", "Vui lòng đọc điều khoản trước khi cài đặt.", parent=wizard_hwnd),
                _FakeWnd(0x9013, "Button", "< &Back", parent=wizard_hwnd),
                _FakeWnd(0x9014, "Button", "&I Agree", parent=wizard_hwnd, style=wl.WS_VISIBLE | wl.BS_DEFPUSHBUTTON),
                _FakeWnd(0x9015, "Button", "Cancel", parent=wizard_hwnd),
            ],
            focus_hwnd=0x9014,
        )
        snap2 = wd.read_dialog_snapshot(wizard_hwnd, user32=u32_p2)
        upd2 = tracker.update(snap2)
        self.assertFalse(upd2.is_first_page)
        self.assertTrue(upd2.is_new_page)
        self.assertEqual(
            upd2.added_messages,
            ["Thỏa thuận cấp phép", "Vui lòng đọc điều khoản trước khi cài đặt."],
        )
        self.assertNotIn("App Setup", upd2.speech)
        self.assertNotIn("Cancel", upd2.speech)
        self.assertIn("Thỏa thuận cấp phép", upd2.speech)
        self.assertIn("Nút mặc định: I Agree", upd2.speech)

        upd_back = tracker.update(snap1)
        self.assertTrue(upd_back.is_new_page)
        self.assertIn("Chào mừng đến trình cài đặt App", upd_back.speech)

    def test_inno_setup_progress_page_diff(self) -> None:
        tracker = wd.WizardPageTracker()
        inno_hwnd = 0xA000
        u32_inno = _FakeDialogUser32([
            _FakeWnd(inno_hwnd, "TWizardForm", "Setup - Tool"),
            _FakeWnd(0xA001, "TStaticText", "Đang giải nén tệp...", parent=inno_hwnd),
            _FakeWnd(0xA002, "TProgressBar", "", parent=inno_hwnd, progress_pos=25, progress_min=0, progress_max=100),
        ])
        snap1 = wd.read_dialog_snapshot(inno_hwnd, user32=u32_inno)
        self.assertEqual(snap1.dialog_type, "installer")
        tracker.update(snap1)

        u32_inno._windows[0xA002].progress_pos = 75
        snap2 = wd.read_dialog_snapshot(inno_hwnd, user32=u32_inno)
        upd2 = tracker.update(snap2)
        self.assertTrue(upd2.is_new_page)
        self.assertEqual(upd2.progress_text, "Tiến trình 75%")
        self.assertIn("Tiến trình 75%", upd2.speech)
        self.assertNotIn("Đang giải nén tệp...", upd2.speech)


if __name__ == "__main__":
    unittest.main()
