#!/usr/bin/env python3
# SPDX-License-Identifier: MIT
"""Unit tests for runtime-nvda/win32_menu.py."""
from __future__ import annotations

import ctypes
from dataclasses import dataclass
import unittest

import win32_menu as wm
from winlator_safe_query import Win32ControlInfo


@dataclass
class _FakeMenuItem:
    text: str = ""
    ftype: int = wm.MFT_STRING
    fstate: int = 0
    hsubmenu: int = 0
    wid: int = 100


class _FakeMenuUser32:
    """In-memory mock of user32.dll for Win32 menu detection, reading, and navigation."""

    def __init__(
        self,
        *,
        fg_hwnd: int = 0x1000,
        menu_owner: int = 0x1000,
        gui_flags: int = 0,
        popup_hwnd: int = 0,
        popup_hmenu: int = 0,
        menubar_hmenu: int = 0,
        getmenu_hmenu: int = 0,
        sysmenu_hmenu: int = 0,
        menus: dict[int, list[_FakeMenuItem]] | None = None,
        use_menuiteminfo: bool = True,
        handle_wm_contextmenu: bool = True,
        context_menu_hmenu: int = 0x9001,
    ) -> None:
        self.fg_hwnd = fg_hwnd
        self.menu_owner = menu_owner
        self.gui_flags = gui_flags
        self.popup_hwnd = popup_hwnd
        self.popup_hmenu = popup_hmenu
        self.menubar_hmenu = menubar_hmenu
        self.getmenu_hmenu = getmenu_hmenu
        self.sysmenu_hmenu = sysmenu_hmenu
        self.menus = menus if menus is not None else {}
        self.use_menuiteminfo = use_menuiteminfo
        self.handle_wm_contextmenu = handle_wm_contextmenu
        self.context_menu_hmenu = context_menu_hmenu

        self.valid_windows = {fg_hwnd}
        if menu_owner:
            self.valid_windows.add(menu_owner)
        if popup_hwnd:
            self.valid_windows.add(popup_hwnd)

        self.key_events: list[tuple[int, int]] = []
        self.sent_messages: list[tuple[int, int, int, int]] = []
        self.on_key_action = None

    def IsWindow(self, hwnd: int) -> int:
        return 1 if hwnd in self.valid_windows else 0

    def GetForegroundWindow(self) -> int:
        return self.fg_hwnd

    def GetWindowThreadProcessId(self, hwnd: int, p_pid) -> int:
        return 555 if hwnd in self.valid_windows else 0

    def GetAncestor(self, hwnd: int, flags: int) -> int:
        return hwnd

    def GetGUIThreadInfo(self, tid: int, p_gui) -> int:
        gui = p_gui._obj
        gui.flags = self.gui_flags
        gui.hwndActive = self.fg_hwnd
        gui.hwndFocus = self.fg_hwnd
        gui.hwndMenuOwner = self.menu_owner
        return 1

    def FindWindowW(self, class_name: str, window_name) -> int:
        if class_name == "#32768" and self.popup_hwnd:
            return self.popup_hwnd
        return 0

    def GetMenuBarInfo(self, hwnd: int, id_object: int, id_item: int, p_mbi) -> int:
        mbi = p_mbi._obj
        if id_object == wm.OBJID_MENU and self.menubar_hmenu:
            mbi.hMenu = self.menubar_hmenu
            return 1
        if id_object == wm.OBJID_SYSMENU and self.sysmenu_hmenu:
            mbi.hMenu = self.sysmenu_hmenu
            return 1
        return 0

    def GetMenu(self, hwnd: int) -> int:
        return self.getmenu_hmenu if hwnd == self.fg_hwnd else 0

    def SendMessageTimeoutW(
        self, hwnd: int, msg: int, wparam: int, lparam: int, flags: int, timeout: int, p_res
    ) -> int:
        self.sent_messages.append((hwnd, msg, wparam, lparam))
        res_ptr = ctypes.cast(p_res, ctypes.POINTER(ctypes.c_size_t))
        if msg == wm.MN_GETHMENU and hwnd == self.popup_hwnd:
            res_ptr[0] = self.popup_hmenu
            return 1
        if msg == wm.WM_CONTEXTMENU and hwnd == self.fg_hwnd:
            if self.handle_wm_contextmenu:
                self._open_context_menu()
                res_ptr[0] = 1
                return 1
            res_ptr[0] = 0
            return 0
        res_ptr[0] = 0
        return 0

    def _open_context_menu(self) -> None:
        self.gui_flags = wm.GUI_INMENUMODE | wm.GUI_POPUPMENUMODE
        self.menu_owner = self.fg_hwnd
        self.popup_hwnd = 0x7777
        self.popup_hmenu = self.context_menu_hmenu
        self.valid_windows.add(self.popup_hwnd)

    def GetMenuItemCount(self, hmenu: int) -> int:
        items = self.menus.get(hmenu)
        return len(items) if items is not None else -1

    def GetMenuItemInfoW(self, hmenu: int, idx: int, by_pos: bool, p_mii) -> int:
        if not self.use_menuiteminfo:
            return 0
        items = self.menus.get(hmenu, [])
        if idx < 0 or idx >= len(items):
            return 0
        item = items[idx]
        mii = p_mii._obj
        mii.fType = item.ftype
        mii.fState = item.fstate
        mii.wID = item.wid
        mii.hSubMenu = item.hsubmenu
        if mii.dwTypeData and mii.cch > 0:
            raw = (item.text[: mii.cch - 1] + "\x00").encode("utf-16-le")
            ctypes.memmove(mii.dwTypeData, raw, len(raw))
        else:
            mii.cch = len(item.text)
        return 1

    def GetMenuState(self, hmenu: int, idx: int, flags: int) -> int:
        items = self.menus.get(hmenu, [])
        if idx < 0 or idx >= len(items):
            return 0xFFFFFFFF
        item = items[idx]
        st = 0
        if item.ftype & wm.MFT_SEPARATOR:
            st |= wm.MF_SEPARATOR
        if item.ftype & wm.MFT_OWNERDRAW:
            st |= wm.MF_OWNERDRAW
        if item.fstate & wm.MFS_HILITE:
            st |= wm.MF_HILITE
        if item.fstate & wm.MFS_CHECKED:
            st |= wm.MF_CHECKED
        if item.fstate & wm.MFS_DISABLED:
            st |= wm.MF_DISABLED
        if item.hsubmenu:
            st |= wm.MF_POPUP
        return st

    def GetMenuStringW(self, hmenu: int, idx: int, buf_ptr: int, max_chars: int, flags: int) -> int:
        items = self.menus.get(hmenu, [])
        if idx < 0 or idx >= len(items):
            return 0
        text = items[idx].text[: max_chars - 1]
        raw = (text + "\x00").encode("utf-16-le")
        ctypes.memmove(buf_ptr, raw, len(raw))
        return len(text)

    def keybd_event(self, vk: int, scan: int, flags: int, extra: int) -> None:
        self.key_events.append((vk, flags))
        if flags == 0 and self.on_key_action is not None:
            self.on_key_action(vk)


class TestDetectMenuContext(unittest.TestCase):
    """Tests for 2.1: Real menu context detection and owner verification."""

    def test_popup_menu_detected_via_mn_gethmenu(self) -> None:
        u32 = _FakeMenuUser32(
            gui_flags=wm.GUI_INMENUMODE | wm.GUI_POPUPMENUMODE,
            popup_hwnd=0x3276,
            popup_hmenu=0xABCD,
        )
        ctx = wm.detect_menu_context(u32)
        self.assertTrue(ctx.active)
        self.assertTrue(ctx.verified)
        self.assertEqual(ctx.kind, "popup")
        self.assertEqual(ctx.hmenu, 0xABCD)

    def test_menubar_detected_via_getmenubarinfo_and_getmenu_fallback(self) -> None:
        u32 = _FakeMenuUser32(
            gui_flags=wm.GUI_INMENUMODE,
            menubar_hmenu=0x1111,
        )
        ctx = wm.detect_menu_context(u32)
        self.assertTrue(ctx.active)
        self.assertEqual(ctx.kind, "menubar")
        self.assertEqual(ctx.hmenu, 0x1111)

        # Fallback to GetMenu when GetMenuBarInfo returns 0
        u32_fb = _FakeMenuUser32(
            gui_flags=wm.GUI_INMENUMODE,
            menubar_hmenu=0,
            getmenu_hmenu=0x2222,
        )
        ctx_fb = wm.detect_menu_context(u32_fb)
        self.assertTrue(ctx_fb.active)
        self.assertEqual(ctx_fb.hmenu, 0x2222)

    def test_sysmenu_detected(self) -> None:
        u32 = _FakeMenuUser32(
            gui_flags=wm.GUI_INMENUMODE | wm.GUI_SYSTEMMENUMODE,
            sysmenu_hmenu=0x3333,
        )
        ctx = wm.detect_menu_context(u32)
        self.assertTrue(ctx.active)
        self.assertEqual(ctx.kind, "sysmenu")
        self.assertEqual(ctx.hmenu, 0x3333)

    def test_rejects_mismatched_menu_owner(self) -> None:
        u32 = _FakeMenuUser32(
            fg_hwnd=0x1000,
            menu_owner=0x9999,
            gui_flags=wm.GUI_INMENUMODE | wm.GUI_POPUPMENUMODE,
            popup_hwnd=0x3276,
            popup_hmenu=0xABCD,
        )
        ctx = wm.detect_menu_context(u32)
        self.assertFalse(ctx.active)
        self.assertFalse(ctx.verified)

    def test_inactive_when_no_menu_flags(self) -> None:
        u32 = _FakeMenuUser32(gui_flags=0)
        ctx = wm.detect_menu_context(u32)
        self.assertFalse(ctx.active)
        self.assertTrue(ctx.verified)
        self.assertEqual(ctx.kind, "none")


class TestReadActiveMenuAndSpeech(unittest.TestCase):
    """Tests for 2.2: Full menu state reading and Vietnamese speech formatting."""

    def test_reads_item_with_accelerator_shortcut_checked_submenu_and_position(self) -> None:
        hmenu = 0x5000
        u32 = _FakeMenuUser32(
            gui_flags=wm.GUI_INMENUMODE | wm.GUI_POPUPMENUMODE,
            popup_hwnd=0x3276,
            popup_hmenu=hmenu,
            menus={
                hmenu: [
                    _FakeMenuItem(text="&Mở...\tCtrl+O"),
                    _FakeMenuItem(
                        text="&Lưu\tCtrl+S",
                        fstate=wm.MFS_HILITE | wm.MFS_CHECKED,
                        hsubmenu=0x5001,
                    ),
                    _FakeMenuItem(ftype=wm.MFT_SEPARATOR),
                    _FakeMenuItem(text="Thoát", fstate=wm.MFS_DISABLED),
                ]
            },
        )
        info = wm.read_active_menu(user32=u32)
        self.assertIsNotNone(info)
        assert info is not None
        self.assertEqual(info.role, "menuitem")
        self.assertEqual(info.name, "Lưu")
        self.assertEqual(info.value, "Ctrl+S")
        self.assertEqual(info.position, (2, 4))
        self.assertIn("highlighted", info.states)
        self.assertIn("checked", info.states)
        self.assertIn("submenu", info.states)

        speech = wm.format_menu_speech(info)
        self.assertEqual(speech, "Lưu, Ctrl+S, đã đánh dấu, có trình đơn con, mục 2/4.")

    def test_reads_disabled_and_separator_items(self) -> None:
        hmenu = 0x5000
        u32 = _FakeMenuUser32(
            gui_flags=wm.GUI_INMENUMODE | wm.GUI_POPUPMENUMODE,
            popup_hwnd=0x3276,
            popup_hmenu=hmenu,
            menus={
                hmenu: [
                    _FakeMenuItem(ftype=wm.MFT_SEPARATOR, fstate=wm.MFS_HILITE),
                    _FakeMenuItem(text="Dán", fstate=wm.MFS_DISABLED),
                ]
            },
        )
        sep_info = wm.read_active_menu(user32=u32)
        assert sep_info is not None
        self.assertEqual(sep_info.role, "separator")
        self.assertIn("Đường phân cách", wm.format_menu_speech(sep_info))

        # Highlight disabled item
        u32.menus[hmenu][0].fstate = 0
        u32.menus[hmenu][1].fstate = wm.MFS_HILITE | wm.MFS_DISABLED
        dis_info = wm.read_active_menu(user32=u32)
        assert dis_info is not None
        self.assertFalse(dis_info.actionable)
        self.assertIn("không khả dụng", wm.format_menu_speech(dis_info))

    def test_fallback_getmenustate_and_getmenustringw(self) -> None:
        hmenu = 0x5000
        u32 = _FakeMenuUser32(
            gui_flags=wm.GUI_INMENUMODE | wm.GUI_POPUPMENUMODE,
            popup_hwnd=0x3276,
            popup_hmenu=hmenu,
            use_menuiteminfo=False,
            menus={
                hmenu: [
                    _FakeMenuItem(text="&Sao chép\tCtrl+C", fstate=wm.MFS_HILITE),
                ]
            },
        )
        info = wm.read_active_menu(user32=u32)
        assert info is not None
        self.assertEqual(info.name, "Sao chép")
        self.assertEqual(info.value, "Ctrl+C")

    def test_ownerdraw_uses_msaa_only_when_available_and_never_guesses(self) -> None:
        hmenu = 0x5000
        u32 = _FakeMenuUser32(
            gui_flags=wm.GUI_INMENUMODE | wm.GUI_POPUPMENUMODE,
            popup_hwnd=0x3276,
            popup_hmenu=hmenu,
            menus={
                hmenu: [
                    _FakeMenuItem(text="", ftype=wm.MFT_OWNERDRAW, fstate=wm.MFS_HILITE),
                ]
            },
        )
        # Without MSAA: never guess name
        info_no_msaa = wm.read_active_menu(user32=u32)
        assert info_no_msaa is not None
        self.assertEqual(info_no_msaa.name, "")
        self.assertIn("ownerdraw", info_no_msaa.states)
        self.assertIn("không rõ tên", wm.format_menu_speech(info_no_msaa))

        # With MSAA fallback
        info_msaa = wm.read_active_menu(
            msaa_fallback={"name": "Tùy chọn hiển thị\tF9"}, user32=u32
        )
        assert info_msaa is not None
        self.assertEqual(info_msaa.name, "Tùy chọn hiển thị")
        self.assertEqual(info_msaa.value, "F9")
        self.assertEqual(info_msaa.source, "msaa")


class TestNavigateMenu(unittest.TestCase):
    """Tests for 2.3: Safe menu navigation with pre/post verification."""

    def test_navigation_down_up_home_end_and_escape(self) -> None:
        hmenu = 0x5000
        items = [
            _FakeMenuItem(text="Mục 1", fstate=wm.MFS_HILITE),
            _FakeMenuItem(text="Mục 2"),
            _FakeMenuItem(text="Mục 3"),
        ]
        u32 = _FakeMenuUser32(
            gui_flags=wm.GUI_INMENUMODE | wm.GUI_POPUPMENUMODE,
            popup_hwnd=0x3276,
            popup_hmenu=hmenu,
            menus={hmenu: items},
        )

        def handle_key(vk: int) -> None:
            cur = next((i for i, it in enumerate(items) if it.fstate & wm.MFS_HILITE), 0)
            items[cur].fstate &= ~wm.MFS_HILITE
            if vk == wm.VK_DOWN:
                items[min(cur + 1, len(items) - 1)].fstate |= wm.MFS_HILITE
            elif vk == wm.VK_UP:
                items[max(cur - 1, 0)].fstate |= wm.MFS_HILITE
            elif vk == wm.VK_END:
                items[-1].fstate |= wm.MFS_HILITE
            elif vk == wm.VK_HOME:
                items[0].fstate |= wm.MFS_HILITE
            elif vk == wm.VK_ESCAPE:
                u32.gui_flags = 0
                u32.popup_hwnd = 0
                u32.popup_hmenu = 0

        u32.on_key_action = handle_key

        res_down = wm.navigate_menu("down", user32=u32)
        self.assertTrue(res_down.ok)
        assert res_down.menu_info is not None
        self.assertEqual(res_down.menu_info.name, "Mục 2")
        self.assertEqual(len(u32.key_events), 2)  # exactly 1 press + 1 release

        res_end = wm.navigate_menu("end", user32=u32)
        self.assertTrue(res_end.ok)
        assert res_end.menu_info is not None
        self.assertEqual(res_end.menu_info.name, "Mục 3")

        res_esc = wm.navigate_menu("escape", user32=u32)
        self.assertTrue(res_esc.ok)
        self.assertEqual(res_esc.reason, "menu_closed")

        # After closing, further navigation must be rejected without sending keys
        before_keys = len(u32.key_events)
        res_after = wm.navigate_menu("down", user32=u32)
        self.assertFalse(res_after.ok)
        self.assertEqual(res_after.reason, "menu_not_active")
        self.assertEqual(len(u32.key_events), before_keys)

    def test_context_menu_wm_and_shift_f10_fallback(self) -> None:
        ctx_hmenu = 0x9001
        u32 = _FakeMenuUser32(
            gui_flags=0,
            handle_wm_contextmenu=True,
            context_menu_hmenu=ctx_hmenu,
            menus={ctx_hmenu: [_FakeMenuItem(text="Sao chép", fstate=wm.MFS_HILITE)]},
        )
        res = wm.navigate_menu("context_menu", user32=u32)
        self.assertTrue(res.ok)
        assert res.menu_info is not None
        self.assertEqual(res.menu_info.name, "Sao chép")
        self.assertEqual(u32.key_events, [])

        # Shift+F10 fallback when WM_CONTEXTMENU does not open menu
        u32_fb = _FakeMenuUser32(
            gui_flags=0,
            handle_wm_contextmenu=False,
            context_menu_hmenu=ctx_hmenu,
            menus={ctx_hmenu: [_FakeMenuItem(text="Thuộc tính", fstate=wm.MFS_HILITE)]},
        )
        u32_fb.on_key_action = lambda vk: u32_fb._open_context_menu() if vk == wm.VK_F10 else None
        res_fb = wm.navigate_menu("context_menu", user32=u32_fb)
        self.assertTrue(res_fb.ok)
        assert res_fb.menu_info is not None
        self.assertEqual(res_fb.menu_info.name, "Thuộc tính")

    def test_rejects_owner_mismatch_and_invalid_action(self) -> None:
        u32 = _FakeMenuUser32(
            fg_hwnd=0x1000,
            menu_owner=0x8888,
            gui_flags=wm.GUI_INMENUMODE | wm.GUI_POPUPMENUMODE,
            popup_hwnd=0x3276,
            popup_hmenu=0x5000,
        )
        res = wm.navigate_menu("down", user32=u32)
        self.assertFalse(res.ok)
        self.assertEqual(res.reason, "owner_mismatch")
        self.assertEqual(u32.key_events, [])

        with self.assertRaises(ValueError):
            wm.navigate_menu("invalid_action", user32=u32)


if __name__ == "__main__":
    unittest.main()
