#!/usr/bin/env python3
# SPDX-License-Identifier: MIT
"""Unit tests for runtime-nvda/winlator_shell.py."""
from __future__ import annotations

import ctypes
from pathlib import Path
import tempfile
import unittest

import winlator_shell as ws


class _FakeShell32:
    def __init__(self, csidl_map: dict[int, str] | None = None) -> None:
        self.csidl_map = csidl_map or {}
        self.launched: list[tuple[str, str, int]] = []

    def SHGetFolderPathW(
        self, hwnd_owner: int, csidl: int, h_token: int, flags: int, buf_ptr: int
    ) -> int:
        path = self.csidl_map.get(csidl)
        if not path:
            return -1  # E_FAIL
        raw = (path + "\x00").encode("utf-16-le")
        ctypes.memmove(buf_ptr, raw, len(raw))
        return 0

    def ShellExecuteExW(self, p_sei) -> int:
        sei = p_sei._obj
        self.launched.append((str(sei.lpVerb), str(sei.lpFile), int(sei.hwnd)))
        return 1


class _FakeKernel32:
    def __init__(self, drive_mask: int = 0b1100) -> None:
        # 0b1100 = C:\ (bit 2) and D:\ (bit 3)
        self.drive_mask = drive_mask

    def GetLogicalDrives(self) -> int:
        return self.drive_mask


class _FakeShellUser32:
    def __init__(
        self,
        *,
        fg_hwnd: int = 0x2222,
        native_start_hwnd: int = 0,
        native_desktop_lv: int = 0,
    ) -> None:
        self.fg_hwnd = fg_hwnd
        self.native_start_hwnd = native_start_hwnd
        self.native_desktop_lv = native_desktop_lv
        self.restored_hwnds: list[int] = []
        self.valid_windows = {fg_hwnd}
        if native_start_hwnd:
            self.valid_windows.add(native_start_hwnd)
        if native_desktop_lv:
            self.valid_windows.update({0x7001, 0x7002, native_desktop_lv})

    def IsWindow(self, hwnd: int) -> int:
        return 1 if hwnd in self.valid_windows else 0

    def IsWindowVisible(self, hwnd: int) -> int:
        return 1 if hwnd in self.valid_windows else 0

    def GetForegroundWindow(self) -> int:
        return self.fg_hwnd

    def SetForegroundWindow(self, hwnd: int) -> int:
        self.restored_hwnds.append(hwnd)
        self.fg_hwnd = hwnd
        return 1

    def FindWindowW(self, cls: str, title) -> int:
        if cls == "DV2ControlHost" and self.native_start_hwnd:
            return self.native_start_hwnd
        if cls == "Progman" and self.native_desktop_lv:
            return 0x7001
        return 0

    def FindWindowExW(self, parent: int, child_after: int, cls: str, title) -> int:
        if parent == 0x7001 and cls == "SHELLDLL_DefView":
            return 0x7002
        if parent == 0x7002 and cls == "SysListView32":
            return self.native_desktop_lv
        return 0


class TestFolderAndDriveResolution(unittest.TestCase):
    """Tests for 5.1 / 5.5: SHGetFolderPathW and env-var fallback."""

    def test_shgetfolderpathw_and_env_fallback(self) -> None:
        sh32 = _FakeShell32(
            {
                ws.CSIDL_STARTMENU: r"C:\Users\alice\AppData\Roaming\Microsoft\Windows\Start Menu",
                ws.CSIDL_DESKTOPDIRECTORY: r"C:\Users\alice\Desktop",
            }
        )
        self.assertEqual(
            ws.resolve_csidl_folder(ws.CSIDL_STARTMENU, shell32=sh32),
            r"C:\Users\alice\AppData\Roaming\Microsoft\Windows\Start Menu",
        )
        self.assertEqual(
            ws.resolve_csidl_folder(ws.CSIDL_DESKTOPDIRECTORY, shell32=sh32),
            r"C:\Users\alice\Desktop",
        )

        # Fallback to environment variables when SHGetFolderPathW fails
        env = {
            "APPDATA": "/tmp/user/appdata",
            "PROGRAMDATA": "/tmp/programdata",
            "USERPROFILE": "/tmp/user",
            "PUBLIC": "/tmp/public",
        }
        self.assertTrue(
            ws.resolve_csidl_folder(ws.CSIDL_COMMON_STARTMENU, shell32=sh32, env=env).endswith(
                "Start Menu"
            )
        )
        self.assertTrue(
            ws.resolve_csidl_folder(ws.CSIDL_PERSONAL, shell32=sh32, env=env).endswith(
                "Documents"
            )
        )

    def test_get_logical_drives(self) -> None:
        k32 = _FakeKernel32(drive_mask=0b1100)  # C: and D:
        self.assertEqual(ws.get_logical_drives(kernel32=k32), ["C:\\", "D:\\"])


class TestStartMenuController(unittest.TestCase):
    """Tests for 5.2: Start Menu detection, fallback, nested nav, and .lnk launch."""

    def test_detect_native_start_menu(self) -> None:
        u32_none = _FakeShellUser32(native_start_hwnd=0)
        self.assertIsNone(ws.detect_native_start_menu(u32_none))

        u32_ok = _FakeShellUser32(native_start_hwnd=0x8001)
        self.assertEqual(ws.detect_native_start_menu(u32_ok), 0x8001)

    def test_fallback_start_menu_nested_navigation_lnk_launch_and_restore(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            sm_user = root / "StartMenuUser"
            tools_dir = sm_user / "Programs" / "Tools"
            tools_dir.mkdir(parents=True)
            lnk_path = tools_dir / "Notepad.lnk"
            lnk_path.write_text("dummy lnk", encoding="utf-8")

            sh32 = _FakeShell32({ws.CSIDL_STARTMENU: str(sm_user)})
            u32 = _FakeShellUser32(fg_hwnd=0x2222)
            actions_called: list[str] = []

            ctrl = ws.StartMenuController(
                user32=u32,
                shell32=sh32,
                env={},
                system_action_cb=lambda aid: (actions_called.append(aid), True)[1],
            )
            res_open = ctrl.open()
            self.assertTrue(res_open.ok)
            self.assertEqual(ctrl.previous_hwnd, 0x2222)
            assert res_open.current_item is not None
            self.assertEqual(res_open.current_item.name, "Tools")
            self.assertTrue(res_open.current_item.is_folder)

            # Enter Tools folder -> sees Notepad shortcut
            res_enter = ctrl.navigate("enter")
            self.assertTrue(res_enter.ok)
            self.assertEqual(res_enter.reason, "entered_folder")
            assert res_enter.current_item is not None
            self.assertEqual(res_enter.current_item.name, "Notepad")
            self.assertEqual(res_enter.current_item.kind, "shortcut")

            # Left returns to parent folder
            res_left = ctrl.navigate("left")
            self.assertTrue(res_left.ok)
            self.assertEqual(res_left.reason, "parent_folder")

            # Re-enter Tools and launch Notepad.lnk via ShellExecuteExW
            ctrl.navigate("enter")
            res_launch = ctrl.navigate("enter")
            self.assertTrue(res_launch.ok)
            self.assertEqual(res_launch.reason, "launched")
            self.assertEqual(sh32.launched, [("open", str(lnk_path), 0x2222)])

            # Re-open, navigate to system item WFM, and close restores previous_hwnd
            ctrl.open()
            ctrl.navigate("down")  # Trình quản lý tệp WFM
            res_sys = ctrl.navigate("enter")
            self.assertTrue(res_sys.ok)
            self.assertEqual(actions_called, ["wfm"])

            ctrl.open()
            res_esc = ctrl.navigate("escape")
            self.assertTrue(res_esc.ok)
            self.assertFalse(ctrl.is_open)
            self.assertIn(0x2222, u32.restored_hwnds)


class TestDesktopController(unittest.TestCase):
    """Tests for 5.3: Desktop detection, drives/Downloads/items fallback, and nav."""

    def test_detect_native_desktop(self) -> None:
        u32_none = _FakeShellUser32(native_desktop_lv=0)
        self.assertIsNone(ws.detect_native_desktop(u32_none))

        u32_ok = _FakeShellUser32(native_desktop_lv=0x7003)
        self.assertEqual(ws.detect_native_desktop(u32_ok), 0x7003)

    def test_fallback_desktop_drives_downloads_items_context_and_restore(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            user_prof = root / "user"
            dl_dir = user_prof / "Downloads"
            desk_user = user_prof / "Desktop"
            dl_dir.mkdir(parents=True)
            desk_user.mkdir(parents=True)
            game_lnk = desk_user / "Game.lnk"
            game_lnk.write_text("lnk", encoding="utf-8")

            sh32 = _FakeShell32({ws.CSIDL_DESKTOPDIRECTORY: str(desk_user)})
            k32 = _FakeKernel32(drive_mask=0b0100)  # C:\
            u32 = _FakeShellUser32(fg_hwnd=0x3333)

            desk = ws.DesktopController(
                user32=u32,
                shell32=sh32,
                kernel32=k32,
                env={"USERPROFILE": str(user_prof)},
            )
            res_open = desk.open()
            self.assertTrue(res_open.ok)
            self.assertEqual(desk.previous_hwnd, 0x3333)
            # Item 1: Drive C:\, Item 2: Downloads, Item 3: Game.lnk
            assert res_open.current_item is not None
            self.assertEqual(res_open.current_item.kind, "drive")

            res_d1 = desk.navigate("down")
            assert res_d1.current_item is not None
            self.assertEqual(res_d1.current_item.name, "Downloads")

            res_d2 = desk.navigate("down")
            assert res_d2.current_item is not None
            self.assertEqual(res_d2.current_item.name, "Game")

            res_ctx = desk.navigate("context_menu")
            self.assertTrue(res_ctx.ok)
            self.assertIn("Mở", res_ctx.context_actions)

            res_launch = desk.navigate("enter")
            self.assertTrue(res_launch.ok)
            self.assertEqual(sh32.launched, [("open", str(game_lnk), 0x3333)])

            # Escape closes and restores previous foreground HWND
            desk.open()
            res_esc = desk.navigate("escape")
            self.assertTrue(res_esc.ok)
            self.assertIn(0x3333, u32.restored_hwnds)


if __name__ == "__main__":
    unittest.main()
