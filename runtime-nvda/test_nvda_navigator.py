#!/usr/bin/env python3
# SPDX-License-Identifier: MIT
"""Unit tests for runtime-nvda/nvda_navigator.py."""
from __future__ import annotations

from enum import Enum
import types
import unittest

import nvda_navigator as nav


class _MockRole(Enum):
    BUTTON = 1
    EDITABLETEXT = 2
    WINDOW = 3
    DOCUMENT = 4

    @property
    def displayString(self) -> str:
        return {
            _MockRole.BUTTON: "nút",
            _MockRole.EDITABLETEXT: "vùng nhập",
            _MockRole.WINDOW: "cửa sổ",
            _MockRole.DOCUMENT: "tài liệu",
        }[self]


class _MockState(Enum):
    PROTECTED = 1
    UNAVAILABLE = 2
    FOCUSED = 3
    READONLY = 4
    CHECKED = 5


def _make_control_types():
    return types.SimpleNamespace(Role=_MockRole, State=_MockState)


def _make_text_infos():
    return types.SimpleNamespace(
        POSITION_CARET="caret",
        POSITION_FIRST="first",
        POSITION_ALL="all",
        UNIT_LINE="line",
        UNIT_WORD="word",
        UNIT_CHARACTER="character",
    )


class _MockObj:
    def __init__(
        self,
        name: str = "",
        role=None,
        value: str = "",
        states=None,
        *,
        is_focusable: bool = True,
        focus_result=None,
        action_result=None,
        raise_on_action: bool = False,
        text_data: dict[str, str] | None = None,
        tree_interceptor=None,
    ) -> None:
        self.name = name
        self.role = role
        self.value = value
        self.states = set(states or ())
        self.next = None
        self.previous = None
        self.parent = None
        self.firstChild = None
        self.isFocusable = is_focusable
        self._focus_result = focus_result
        self._action_result = action_result
        self._raise_on_action = raise_on_action
        self.focus_called = False
        self.action_called = False
        self.make_text_info_calls: list[str] = []
        self._text_data = text_data or {}
        self.treeInterceptor = tree_interceptor

    def setFocus(self):
        self.focus_called = True
        return self._focus_result

    def doAction(self):
        self.action_called = True
        if self._raise_on_action:
            raise RuntimeError("Action failed")
        return self._action_result

    def makeTextInfo(self, pos):
        self.make_text_info_calls.append(pos)
        data = self._text_data

        class _Info:
            def __init__(self) -> None:
                self.text = data.get(pos, "")

            def expand(self, unit) -> None:
                self.text = data.get(unit, self.text)

        return _Info()


class _MockAPI:
    def __init__(self, nav_obj=None, focus_obj=None, fg_obj=None) -> None:
        self._nav = nav_obj
        self._focus = focus_obj
        self._fg = fg_obj

    def getNavigatorObject(self):
        return self._nav

    def setNavigatorObject(self, obj):
        self._nav = obj

    def getFocusObject(self):
        return self._focus

    def getForegroundObject(self):
        return self._fg


class ObjectNavigationTests(unittest.TestCase):
    def setUp(self) -> None:
        self.ct = _make_control_types()
        self.ui_msgs: list[str] = []
        self.ui = types.SimpleNamespace(message=lambda m: self.ui_msgs.append(m))

    def test_nav_tree_traversal_and_protected_masking(self) -> None:
        root = _make_obj = _MockObj("Cửa sổ chính", _MockRole.WINDOW)
        btn_prev = _MockObj("Quay lại", _MockRole.BUTTON)
        pw_edit = _MockObj(
            "Mật khẩu",
            _MockRole.EDITABLETEXT,
            value="TOP_SECRET_PW",
            states={_MockState.PROTECTED, _MockState.FOCUSED},
        )
        btn_next = _MockObj("Đăng nhập", _MockRole.BUTTON)

        root.firstChild = btn_prev
        btn_prev.parent = root
        pw_edit.parent = root
        btn_next.parent = root

        btn_prev.next = pw_edit
        pw_edit.previous = btn_prev
        pw_edit.next = btn_next
        btn_next.previous = pw_edit

        api = _MockAPI(nav_obj=root, focus_obj=pw_edit)

        r_child = nav.nav_first_child(api_mod=api, control_types=self.ct, ui_mod=self.ui)
        self.assertTrue(r_child.ok)
        self.assertIs(api.getNavigatorObject(), btn_prev)

        r_next = nav.nav_next(api_mod=api, control_types=self.ct, ui_mod=self.ui)
        self.assertTrue(r_next.ok)
        self.assertTrue(r_next.protected)
        self.assertIs(api.getNavigatorObject(), pw_edit)
        # Sensitive password value must NEVER appear in message
        self.assertNotIn("TOP_SECRET_PW", r_next.message)
        self.assertIn("Mật khẩu", r_next.message)

        r_cur = nav.nav_current(api_mod=api, control_types=self.ct, ui_mod=self.ui)
        self.assertTrue(r_cur.ok)
        self.assertNotIn("TOP_SECRET_PW", r_cur.message)

        r_prev = nav.nav_previous(api_mod=api, control_types=self.ct, ui_mod=self.ui)
        self.assertTrue(r_prev.ok)
        self.assertIs(api.getNavigatorObject(), btn_prev)

        # Boundary: no previous from first child
        r_prev_none = nav.nav_previous(api_mod=api, control_types=self.ct, ui_mod=self.ui)
        self.assertFalse(r_prev_none.ok)

        r_parent = nav.nav_parent(api_mod=api, control_types=self.ct, ui_mod=self.ui)
        self.assertTrue(r_parent.ok)
        self.assertIs(api.getNavigatorObject(), root)

    def test_nav_to_focus_focus_to_nav_and_activate(self) -> None:
        focus_btn = _MockObj("Lưu", _MockRole.BUTTON)
        other_btn = _MockObj("Mở", _MockRole.BUTTON)
        disabled_btn = _MockObj("Xóa", _MockRole.BUTTON, states={_MockState.UNAVAILABLE})
        failing_btn = _MockObj("Lỗi", _MockRole.BUTTON, raise_on_action=True)

        api = _MockAPI(nav_obj=other_btn, focus_obj=focus_btn)

        r_to_focus = nav.nav_to_focus(api_mod=api, control_types=self.ct, ui_mod=self.ui)
        self.assertTrue(r_to_focus.ok)
        self.assertIs(api.getNavigatorObject(), focus_btn)

        api.setNavigatorObject(other_btn)
        r_focus = nav.focus_to_nav(api_mod=api, control_types=self.ct, ui_mod=self.ui)
        self.assertTrue(r_focus.ok)
        self.assertTrue(other_btn.focus_called)

        r_act = nav.nav_activate(api_mod=api, control_types=self.ct, ui_mod=self.ui)
        self.assertTrue(r_act.ok)
        self.assertTrue(other_btn.action_called)

        api.setNavigatorObject(disabled_btn)
        self.assertFalse(nav.focus_to_nav(api_mod=api, control_types=self.ct, ui_mod=self.ui).ok)
        self.assertFalse(nav.nav_activate(api_mod=api, control_types=self.ct, ui_mod=self.ui).ok)

        api.setNavigatorObject(failing_btn)
        self.assertFalse(nav.nav_activate(api_mod=api, control_types=self.ct, ui_mod=self.ui).ok)


class ScreenReadingUtilitiesTests(unittest.TestCase):
    def setUp(self) -> None:
        self.ct = _make_control_types()
        self.ti_mod = _make_text_infos()
        self.ui_msgs: list[str] = []
        self.ui = types.SimpleNamespace(message=lambda m: self.ui_msgs.append(m))

    def test_read_status_bar_native_and_win32_fallback(self) -> None:
        called = []
        gc = types.SimpleNamespace(
            commands=types.SimpleNamespace(
                script_reportStatusLine=lambda g: called.append("status"),
            )
        )
        res = nav.read_status_bar(global_commands_mod=gc, ui_mod=self.ui)
        self.assertTrue(res.ok)
        self.assertEqual(called, ["status"])

        # Fallback to Win32 msctls_statusbar32
        class _FakeStatusUser32:
            def GetForegroundWindow(self):
                return 0x100

            def GetWindow(self, hwnd, cmd):
                return 0x101 if (hwnd == 0x100 and cmd == 5) else 0

            def GetClassNameW(self, hwnd, buf, n):
                buf.value = "msctls_statusbar32" if hwnd == 0x101 else "#32770"
                return len(buf.value)

            def GetWindowTextW(self, hwnd, buf, n):
                buf.value = "Sẵn sàng | Dòng 12" if hwnd == 0x101 else ""
                return len(buf.value)

        res_fb = nav.read_status_bar(
            api_mod=_MockAPI(),
            global_commands_mod=types.SimpleNamespace(),
            user32=_FakeStatusUser32(),
            ui_mod=self.ui,
        )
        self.assertTrue(res_fb.ok)
        self.assertEqual(res_fb.message, "Sẵn sàng | Dòng 12")

    def test_read_current_window_and_toggle_browse_mode(self) -> None:
        fg = _MockObj("Notepad - Tài liệu", _MockRole.WINDOW)
        ti = types.SimpleNamespace(passThrough=False)
        doc = _MockObj("Trang web", _MockRole.DOCUMENT, tree_interceptor=ti)
        api = _MockAPI(focus_obj=doc, fg_obj=fg)

        r_win = nav.read_current_window(
            api_mod=api,
            global_commands_mod=types.SimpleNamespace(),
            control_types=self.ct,
            ui_mod=self.ui,
        )
        self.assertTrue(r_win.ok)
        self.assertIn("Notepad - Tài liệu", r_win.message)

        r_focus_mode = nav.toggle_browse_mode(
            api_mod=api,
            global_commands_mod=types.SimpleNamespace(),
            ui_mod=self.ui,
        )
        self.assertTrue(r_focus_mode.ok)
        self.assertTrue(ti.passThrough)
        self.assertEqual(r_focus_mode.effect, "focus_mode")

        r_browse_mode = nav.toggle_browse_mode(
            api_mod=api,
            global_commands_mod=types.SimpleNamespace(),
            ui_mod=self.ui,
        )
        self.assertTrue(r_browse_mode.ok)
        self.assertFalse(ti.passThrough)
        self.assertEqual(r_browse_mode.effect, "browse_mode")

    def test_read_line_word_char_and_say_all_with_password_protection(self) -> None:
        editor = _MockObj(
            "Soạn thảo",
            _MockRole.EDITABLETEXT,
            text_data={
                "line": "Xin chào thế giới",
                "word": "chào",
                "character": "c",
                "all": "Xin chào thế giới\nDòng hai",
            },
        )
        api = _MockAPI(focus_obj=editor)

        self.assertEqual(
            nav.read_current_line(api_mod=api, text_infos_mod=self.ti_mod, control_types=self.ct, ui_mod=self.ui).message,
            "Xin chào thế giới",
        )
        self.assertEqual(
            nav.read_current_word(api_mod=api, text_infos_mod=self.ti_mod, control_types=self.ct, ui_mod=self.ui).message,
            "chào",
        )
        self.assertEqual(
            nav.read_current_char(api_mod=api, text_infos_mod=self.ti_mod, control_types=self.ct, ui_mod=self.ui).message,
            "c",
        )

        say_calls = []
        sa_mod = types.SimpleNamespace(
            CURSOR_CARET=1,
            SayAllHandler=types.SimpleNamespace(readText=lambda c: say_calls.append(c)),
        )
        r_say = nav.say_all(
            api_mod=api,
            global_commands_mod=types.SimpleNamespace(),
            say_all_mod=sa_mod,
            text_infos_mod=self.ti_mod,
            control_types=self.ct,
            ui_mod=self.ui,
        )
        self.assertTrue(r_say.ok)
        self.assertEqual(say_calls, [1])

        # Protected password field: MUST block makeTextInfo and sayAll completely
        pw = _MockObj(
            "Mật khẩu",
            _MockRole.EDITABLETEXT,
            value="Secret123",
            states={_MockState.PROTECTED},
            text_data={"line": "Secret123", "word": "Secret123", "character": "S"},
        )
        api_pw = _MockAPI(focus_obj=pw)

        for fn in (nav.read_current_line, nav.read_current_word, nav.read_current_char):
            r = fn(api_mod=api_pw, text_infos_mod=self.ti_mod, control_types=self.ct, ui_mod=self.ui)
            self.assertFalse(r.ok)
            self.assertTrue(r.protected)
            self.assertNotIn("Secret123", r.message)
        self.assertEqual(pw.make_text_info_calls, [])

        r_pw_say = nav.say_all(
            api_mod=api_pw,
            global_commands_mod=types.SimpleNamespace(),
            say_all_mod=sa_mod,
            control_types=self.ct,
            ui_mod=self.ui,
        )
        self.assertFalse(r_pw_say.ok)
        self.assertTrue(r_pw_say.protected)



class ExecuteNavigatorActionTests(unittest.TestCase):
    def setUp(self) -> None:
        self.ct = _make_control_types()
        self.ti_mod = _make_text_infos()
        self.ui_msgs: list[str] = []
        self.ui = types.SimpleNamespace(message=lambda m: self.ui_msgs.append(m))

    def test_execute_ok_true_and_ok_false_from_navigator_result(self) -> None:
        first_btn = _MockObj("Quay lại", _MockRole.BUTTON)
        next_btn = _MockObj("Tiếp tục", _MockRole.BUTTON)
        first_btn.next = next_btn
        next_btn.previous = first_btn

        api = _MockAPI(nav_obj=first_btn)

        # ok=True case
        res_ok = nav.execute_navigator_action(
            "nav_next",
            api_mod=api,
            control_types=self.ct,
            ui_mod=self.ui,
        )
        self.assertIs(res_ok["ok"], True)
        self.assertEqual(res_ok["effect"], "nav_next")
        self.assertIn("Tiếp tục", res_ok["speech"])
        self.assertIs(res_ok["protected"], False)
        self.assertEqual(self.ui_msgs, [])

        # ok=False case: move back to first_btn, then nav_previous hits boundary
        api.setNavigatorObject(first_btn)
        res_fail = nav.execute_navigator_action(
            "nav_previous",
            api_mod=api,
            control_types=self.ct,
            ui_mod=self.ui,
        )
        self.assertIs(res_fail["ok"], False)
        self.assertEqual(res_fail["effect"], "unavailable")
        self.assertEqual(res_fail["speech"], "Không có đối tượng trước đó.")
        self.assertIs(res_fail["protected"], False)

    def test_execute_protected_true_never_leaks_sensitive_value(self) -> None:
        pw_edit = _MockObj(
            "Mật khẩu",
            _MockRole.EDITABLETEXT,
            value="TOP_SECRET_PW",
            states={_MockState.PROTECTED, _MockState.FOCUSED},
            text_data={"line": "TOP_SECRET_PW"},
        )
        api = _MockAPI(nav_obj=pw_edit, focus_obj=pw_edit)

        res_nav = nav.execute_navigator_action(
            "nav_current",
            api_mod=api,
            control_types=self.ct,
            ui_mod=self.ui,
        )
        self.assertIs(res_nav["ok"], True)
        self.assertIs(res_nav["protected"], True)
        self.assertEqual(res_nav["effect"], "nav_current")
        self.assertIn("Mật khẩu", res_nav["speech"])
        self.assertNotIn("TOP_SECRET_PW", res_nav["speech"])

        res_read = nav.execute_navigator_action(
            "read_current_line",
            api_mod=api,
            text_infos_mod=self.ti_mod,
            control_types=self.ct,
            ui_mod=self.ui,
        )
        self.assertIs(res_read["ok"], False)
        self.assertIs(res_read["protected"], True)
        self.assertEqual(res_read["effect"], "unavailable")
        self.assertNotIn("TOP_SECRET_PW", res_read["speech"])

    def test_execute_unsupported_action(self) -> None:
        res = nav.execute_navigator_action("non_existent_action")
        self.assertEqual(
            res,
            {
                "ok": False,
                "effect": "unsupported",
                "speech": "",
                "protected": False,
            },
        )


if __name__ == "__main__":
    unittest.main()
