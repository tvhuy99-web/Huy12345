#!/usr/bin/env python3
"""Safe Win32 Console reader for Wine/Windows console windows (cmd.exe, .bat, CLI games).

Wine's console windows (ConsoleWindowClass / WineConsoleClass) do not expose UIA
TextPattern to NVDA. This module reads the visible screen buffer via AttachConsole
+ ReadConsoleOutputCharacterW with strict FreeConsole cleanup so NVDA can read
current lines, full screen output, and newly printed lines after commands.
"""
from __future__ import annotations

import ctypes
from dataclasses import dataclass
from typing import Any, List, Optional, Tuple


STD_OUTPUT_HANDLE = -11
INVALID_HANDLE_VALUE = ctypes.c_void_p(-1).value
CONSOLE_CLASSES = ("consolewindowclass", "wineconsoleclass")


class COORD(ctypes.Structure):
    _fields_ = [("X", ctypes.c_short), ("Y", ctypes.c_short)]


class SMALL_RECT(ctypes.Structure):
    _fields_ = [
        ("Left", ctypes.c_short),
        ("Top", ctypes.c_short),
        ("Right", ctypes.c_short),
        ("Bottom", ctypes.c_short),
    ]


class CONSOLE_SCREEN_BUFFER_INFO(ctypes.Structure):
    _fields_ = [
        ("dwSize", COORD),
        ("dwCursorPosition", COORD),
        ("wAttributes", ctypes.c_uint16),
        ("srWindow", SMALL_RECT),
        ("dwMaximumWindowSize", COORD),
    ]


@dataclass(frozen=True)
class ConsoleSnapshot:
    lines: Tuple[str, ...]
    cursor_row: int
    current_line: str

    def non_empty_lines(self) -> List[str]:
        return [line for line in self.lines if line]

    def full_text(self, max_lines: int = 25) -> str:
        items = self.non_empty_lines()
        if not items:
            return ""
        return "\n".join(items[-max_lines:])


def is_console_class(class_name: Optional[str]) -> bool:
    return (class_name or "").strip().lower() in CONSOLE_CLASSES


def _resolve_kernel32(kernel32: Any) -> Any:
    if kernel32 is not None:
        return kernel32
    windll = getattr(ctypes, "windll", None)
    return getattr(windll, "kernel32", None) if windll is not None else None


def read_console_screen(
    pid: int,
    *,
    kernel32: Any = None,
    max_lines: int = 40,
) -> Optional[ConsoleSnapshot]:
    """Attach briefly to a target console process and read its visible text."""
    if not pid or pid <= 0:
        return None
    k32 = _resolve_kernel32(kernel32)
    if k32 is None:
        return None
    for fn in ("AttachConsole", "FreeConsole", "GetStdHandle",
               "GetConsoleScreenBufferInfo", "ReadConsoleOutputCharacterW"):
        if not hasattr(k32, fn):
            return None

    attached = False
    try:
        try:
            k32.FreeConsole()
        except Exception:
            pass
        if not k32.AttachConsole(int(pid)):
            return None
        attached = True

        h_out = k32.GetStdHandle(STD_OUTPUT_HANDLE)
        if not h_out or h_out == INVALID_HANDLE_VALUE:
            return None

        csbi = CONSOLE_SCREEN_BUFFER_INFO()
        if not k32.GetConsoleScreenBufferInfo(h_out, ctypes.byref(csbi)):
            return None

        width = max(1, min(int(csbi.dwSize.X), 512))
        height = max(1, int(csbi.dwSize.Y))
        top = max(0, int(csbi.srWindow.Top))
        bottom = min(height - 1, max(int(csbi.srWindow.Bottom), int(csbi.dwCursorPosition.Y)))
        if bottom - top + 1 > max_lines:
            top = max(0, bottom - max_lines + 1)

        buf = ctypes.create_unicode_buffer(width + 1)
        read_count = ctypes.c_uint32(0)
        lines: List[str] = []
        cursor_row = int(csbi.dwCursorPosition.Y)
        current_line = ""

        for row in range(top, bottom + 1):
            coord = COORD(0, row)
            packed = (row << 16) | 0
            ok = k32.ReadConsoleOutputCharacterW(
                h_out, buf, width, packed, ctypes.byref(read_count)
            )
            if not ok:
                continue
            n = min(width, int(read_count.value))
            text = buf.value[:n].rstrip()
            lines.append(text)
            if row == cursor_row:
                current_line = text

        if not current_line:
            for line in reversed(lines):
                if line:
                    current_line = line
                    break

        return ConsoleSnapshot(
            lines=tuple(lines),
            cursor_row=cursor_row,
            current_line=current_line,
        )
    except Exception:
        return None
    finally:
        if attached:
            try:
                k32.FreeConsole()
            except Exception:
                pass


class ConsoleTracker:
    """Tracks console output per HWND and extracts newly appended lines."""

    def __init__(self) -> None:
        self._last_lines: dict[int, Tuple[str, ...]] = {}

    def diff_new_text(self, hwnd: int, snapshot: Optional[ConsoleSnapshot], max_lines: int = 12) -> str:
        if snapshot is None:
            return ""
        current = tuple(snapshot.non_empty_lines())
        previous = self._last_lines.get(hwnd)
        self._last_lines[hwnd] = current
        if not current:
            return ""
        if not previous:
            return "\n".join(current[-max_lines:])

        # Find longest suffix of previous that matches a prefix of current
        overlap = 0
        max_check = min(len(previous), len(current))
        for k in range(max_check, 0, -1):
            if previous[-k:] == current[:k]:
                overlap = k
                break
        new_lines = current[overlap:]
        if not new_lines:
            return ""
        return "\n".join(new_lines[-max_lines:])

    def clear(self, hwnd: Optional[int] = None) -> None:
        if hwnd is None:
            self._last_lines.clear()
        else:
            self._last_lines.pop(hwnd, None)
