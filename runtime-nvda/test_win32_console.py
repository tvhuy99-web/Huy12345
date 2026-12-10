#!/usr/bin/env python3
"""Unit tests for runtime-nvda/win32_console.py."""
from __future__ import annotations

import ctypes
import unittest

import win32_console as wc


class _FakeKernel32:
    def __init__(self, lines, cursor_row=2, attach_ok=True):
        self.lines = list(lines)
        self.cursor_row = cursor_row
        self.attach_ok = attach_ok
        self.attached_pid = None
        self.freed_count = 0

    def FreeConsole(self):
        self.freed_count += 1
        self.attached_pid = None
        return 1

    def AttachConsole(self, pid):
        if not self.attach_ok:
            return 0
        self.attached_pid = pid
        return 1

    def GetStdHandle(self, std_id):
        return 0x100 if std_id == wc.STD_OUTPUT_HANDLE else 0

    def GetConsoleScreenBufferInfo(self, handle, csbi_ptr):
        csbi = ctypes.cast(csbi_ptr, ctypes.POINTER(wc.CONSOLE_SCREEN_BUFFER_INFO)).contents
        csbi.dwSize.X = 80
        csbi.dwSize.Y = max(25, len(self.lines))
        csbi.dwCursorPosition.X = 0
        csbi.dwCursorPosition.Y = self.cursor_row
        csbi.srWindow.Left = 0
        csbi.srWindow.Top = 0
        csbi.srWindow.Right = 79
        csbi.srWindow.Bottom = max(0, len(self.lines) - 1)
        return 1

    def ReadConsoleOutputCharacterW(self, handle, buf, width, packed_coord, read_ptr):
        row = (int(packed_coord) >> 16) & 0xFFFF
        text = self.lines[row] if 0 <= row < len(self.lines) else ""
        text = text.ljust(width)[:width]
        buf.value = text
        ctypes.cast(read_ptr, ctypes.POINTER(ctypes.c_uint32)).contents.value = len(text)
        return 1


class Win32ConsoleTest(unittest.TestCase):
    def test_identifies_console_window_classes(self):
        self.assertTrue(wc.is_console_class("ConsoleWindowClass"))
        self.assertTrue(wc.is_console_class("WineConsoleClass"))
        self.assertFalse(wc.is_console_class("WFM-MainWnd"))
        self.assertFalse(wc.is_console_class(""))

    def test_reads_visible_lines_and_always_frees_console(self):
        k32 = _FakeKernel32([
            "Microsoft Windows [Version 10.0]",
            "C:\\>dir",
            "game.exe",
            "C:\\>",
        ], cursor_row=3)
        snap = wc.read_console_screen(1234, kernel32=k32)
        self.assertIsNotNone(snap)
        self.assertEqual(snap.current_line, "C:\\>")
        self.assertIn("game.exe", snap.full_text())
        self.assertIsNone(k32.attached_pid)
        self.assertGreaterEqual(k32.freed_count, 2)

    def test_returns_none_when_attach_fails(self):
        k32 = _FakeKernel32(["hello"], attach_ok=False)
        self.assertIsNone(wc.read_console_screen(999, kernel32=k32))

    def test_tracker_diffs_only_new_output_lines(self):
        tracker = wc.ConsoleTracker()
        s1 = wc.ConsoleSnapshot(lines=("C:\\>echo hi", "hi"), cursor_row=1, current_line="hi")
        self.assertEqual(tracker.diff_new_text(0x50, s1), "C:\\>echo hi\nhi")
        s2 = wc.ConsoleSnapshot(lines=("C:\\>echo hi", "hi", "C:\\>echo bye", "bye"), cursor_row=3, current_line="bye")
        self.assertEqual(tracker.diff_new_text(0x50, s2), "C:\\>echo bye\nbye")
        # Repeating same snapshot produces empty diff
        self.assertEqual(tracker.diff_new_text(0x50, s2), "")


if __name__ == "__main__":
    unittest.main()
