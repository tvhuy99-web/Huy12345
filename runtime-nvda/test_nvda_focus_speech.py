#!/usr/bin/env python3
# SPDX-License-Identifier: MIT
"""Unit tests for runtime-nvda/nvda_focus_speech.py."""
from __future__ import annotations

import unittest

import nvda_focus_speech as fs


class _FakeClock:
    def __init__(self, start: float = 100.0) -> None:
        self.now = start

    def __call__(self) -> float:
        return self.now

    def advance(self, seconds: float) -> float:
        self.now += seconds
        return self.now


class FocusSyncCoordinatorTests(unittest.TestCase):
    def test_prioritizes_natural_gain_focus_and_debounces_sync(self) -> None:
        clk = _FakeClock(10.0)
        coord = fs.FocusSyncCoordinator(
            sync_delay_ms=150.0,
            dedup_window_ms=100.0,
            sync_cooldown_ms=300.0,
            clock=clk,
        )

        # Initial natural gainFocus
        self.assertTrue(coord.record_gain_focus(0x100, 0x101, pid=42))
        self.assertEqual(coord.foreground_hwnd, 0x100)
        self.assertEqual(coord.focus_hwnd, 0x101)
        self.assertEqual(coord.pid, 42)
        self.assertEqual(coord.last_gain_focus_at, 10.0)

        # Win32 focus moves to 0x102, but only 50ms has passed -> wait for natural gainFocus
        clk.advance(0.05)
        coord.observe_win32_state(0x100, 0x102, pid=42)
        self.assertFalse(coord.needs_sync(current_foreground_hwnd=0x100))

        # At 140ms total since natural gainFocus / 90ms since mismatch -> still False
        clk.advance(0.09)
        self.assertFalse(coord.needs_sync(current_foreground_hwnd=0x100))

        # At 220ms total (>= 150ms since both gainFocus and mismatch), target still foreground -> True
        clk.advance(0.08)
        self.assertTrue(coord.needs_sync(current_foreground_hwnd=0x100))

        # If foreground moved away to 0x200 -> False
        self.assertFalse(coord.needs_sync(current_foreground_hwnd=0x200))

    def test_natural_gain_focus_cancels_pending_sync(self) -> None:
        clk = _FakeClock(20.0)
        coord = fs.FocusSyncCoordinator(sync_delay_ms=150.0, clock=clk)

        coord.observe_win32_state(0x100, 0x105, pid=11)
        self.assertFalse(coord.needs_sync(current_foreground_hwnd=0x100))

        # Natural gainFocus arrives at 80ms -> sync is no longer needed even after 200ms
        clk.advance(0.08)
        self.assertTrue(coord.record_gain_focus(0x100, 0x105, pid=11))
        clk.advance(0.20)
        self.assertFalse(coord.needs_sync(current_foreground_hwnd=0x100))

    def test_deduplicates_gain_focus_and_prevents_sync_loops(self) -> None:
        clk = _FakeClock(30.0)
        coord = fs.FocusSyncCoordinator(
            sync_delay_ms=150.0,
            dedup_window_ms=100.0,
            sync_cooldown_ms=300.0,
            clock=clk,
        )

        self.assertTrue(coord.record_gain_focus(0x100, 0x101, pid=55))
        # Duplicate within 100ms -> rejected
        clk.advance(0.04)
        self.assertFalse(coord.record_gain_focus(0x100, 0x101, pid=55))

        # After 100ms -> accepted again
        clk.advance(0.08)
        self.assertTrue(coord.record_gain_focus(0x100, 0x101, pid=55))

        # Proactive sync loop protection
        clk.advance(0.20)
        coord.observe_win32_state(0x100, 0x109, pid=55)
        self.assertFalse(coord.needs_sync(current_foreground_hwnd=0x100))
        clk.advance(0.16)
        self.assertTrue(coord.needs_sync(current_foreground_hwnd=0x100))

        coord.record_proactive_sync(0x100, 0x109, pid=55)
        # Immediately after proactive sync -> must not loop
        self.assertFalse(coord.needs_sync(current_foreground_hwnd=0x100))


class SpeechCoordinatorTests(unittest.TestCase):
    def test_suppresses_redundant_natural_speech_and_unupdated_data(self) -> None:
        clk = _FakeClock(50.0)
        sc = fs.SpeechCoordinator(natural_dedup_window_ms=800.0, clock=clk)

        sc.record_natural_speech("Nút Đồng ý, khả dụng", focus_hwnd=0x501, owner_pid=77)
        clk.advance(0.1)

        # Redundant supplement already covered by natural speech
        self.assertFalse(
            sc.should_speak_supplement(
                "Nút Đồng ý",
                focus_hwnd=0x501,
                action_started=50.0,
                owner_pid=77,
            )
        )

        # Un-updated data must not be spoken
        self.assertFalse(
            sc.should_speak_supplement(
                "Nội dung mới",
                focus_hwnd=0x501,
                action_started=50.0,
                owner_pid=77,
                content_updated=False,
            )
        )

    def test_rejects_stale_previous_window_or_process(self) -> None:
        clk = _FakeClock(60.0)
        sc = fs.SpeechCoordinator(clock=clk)

        sc.record_natural_speech("Cửa sổ A", focus_hwnd=0x601, owner_pid=10)
        clk.advance(0.2)
        # User switched to Window B
        sc.record_natural_speech("Cửa sổ B", focus_hwnd=0x602, owner_pid=20)

        # Late supplement from Window A (hwnd=0x601) must be dropped
        self.assertFalse(
            sc.should_speak_supplement(
                "Mục trong cửa sổ A",
                focus_hwnd=0x601,
                action_started=60.0,
                owner_pid=10,
            )
        )

        # Late supplement from previous PID even if hwnd wasn't checked
        self.assertFalse(
            sc.should_speak_supplement(
                "Thông báo cũ",
                focus_hwnd=0x602,
                action_started=60.0,
                owner_pid=10,
            )
        )

    def test_allows_same_hwnd_listview_navigation_and_slow_game_updates_but_blocks_repeats(self) -> None:
        clk = _FakeClock(70.0)
        sc = fs.SpeechCoordinator(clock=clk)

        # SysListView32 stays on hwnd=0x701 while user navigates items
        sc.record_natural_speech("Danh sách tệp", focus_hwnd=0x701, owner_pid=33)
        clk.advance(0.05)

        # Item 1 -> new content on same hwnd -> speak!
        self.assertTrue(
            sc.should_speak_supplement(
                "report.pdf, 1 của 5",
                focus_hwnd=0x701,
                action_started=70.05,
                owner_pid=33,
            )
        )

        # Poll repeats Item 1 (unchanged) -> suppress!
        clk.advance(0.05)
        self.assertFalse(
            sc.should_speak_supplement(
                "report.pdf, 1 của 5",
                focus_hwnd=0x701,
                action_started=70.05,
                owner_pid=33,
            )
        )

        # User presses Down arrow -> Item 2 on SAME hwnd -> speak!
        clk.advance(0.05)
        self.assertTrue(
            sc.should_speak_supplement(
                "notes.txt, 2 của 5",
                focus_hwnd=0x701,
                action_started=70.15,
                owner_pid=33,
            )
        )

        # Slow-updating game text on same hwnd after 900ms -> speak!
        clk.advance(0.90)
        self.assertTrue(
            sc.should_speak_supplement(
                "Điểm số: 1200",
                focus_hwnd=0x701,
                action_started=70.15,
                owner_pid=33,
                content_updated=True,
            )
        )


if __name__ == "__main__":
    unittest.main()
