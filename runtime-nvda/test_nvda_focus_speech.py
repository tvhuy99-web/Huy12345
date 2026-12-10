#!/usr/bin/env python3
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

        self.assertTrue(coord.record_gain_focus(0x100, 0x101, pid=42))
        self.assertEqual(coord.foreground_hwnd, 0x100)
        self.assertEqual(coord.focus_hwnd, 0x101)
        self.assertEqual(coord.pid, 42)
        self.assertEqual(coord.last_gain_focus_at, 10.0)

        clk.advance(0.05)
        coord.observe_win32_state(0x100, 0x102, pid=42)
        self.assertFalse(coord.needs_sync(current_foreground_hwnd=0x100))

        clk.advance(0.09)
        self.assertFalse(coord.needs_sync(current_foreground_hwnd=0x100))

        clk.advance(0.08)
        self.assertTrue(coord.needs_sync(current_foreground_hwnd=0x100))

        self.assertFalse(coord.needs_sync(current_foreground_hwnd=0x200))

    def test_natural_gain_focus_cancels_pending_sync(self) -> None:
        clk = _FakeClock(20.0)
        coord = fs.FocusSyncCoordinator(sync_delay_ms=150.0, clock=clk)

        coord.observe_win32_state(0x100, 0x105, pid=11)
        self.assertFalse(coord.needs_sync(current_foreground_hwnd=0x100))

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
        clk.advance(0.04)
        self.assertFalse(coord.record_gain_focus(0x100, 0x101, pid=55))

        clk.advance(0.08)
        self.assertTrue(coord.record_gain_focus(0x100, 0x101, pid=55))

        clk.advance(0.20)
        coord.observe_win32_state(0x100, 0x109, pid=55)
        self.assertFalse(coord.needs_sync(current_foreground_hwnd=0x100))
        clk.advance(0.16)
        self.assertTrue(coord.needs_sync(current_foreground_hwnd=0x100))

        coord.record_proactive_sync(0x100, 0x109, pid=55)
        self.assertFalse(coord.needs_sync(current_foreground_hwnd=0x100))


class SpeechCoordinatorTests(unittest.TestCase):
    def test_suppresses_redundant_natural_speech_and_unupdated_data(self) -> None:
        clk = _FakeClock(50.0)
        sc = fs.SpeechCoordinator(natural_dedup_window_ms=800.0, clock=clk)

        sc.record_natural_speech("Nút Đồng ý, khả dụng", focus_hwnd=0x501, owner_pid=77)
        clk.advance(0.1)

        self.assertFalse(
            sc.should_speak_supplement(
                "Nút Đồng ý",
                focus_hwnd=0x501,
                action_started=50.0,
                owner_pid=77,
            )
        )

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
        sc.record_natural_speech("Cửa sổ B", focus_hwnd=0x602, owner_pid=20)

        self.assertFalse(
            sc.should_speak_supplement(
                "Mục trong cửa sổ A",
                focus_hwnd=0x601,
                action_started=60.0,
                owner_pid=10,
            )
        )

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

        sc.record_natural_speech("Danh sách tệp", focus_hwnd=0x701, owner_pid=33)
        clk.advance(0.05)

        self.assertTrue(
            sc.should_speak_supplement(
                "report.pdf, 1 của 5",
                focus_hwnd=0x701,
                action_started=70.05,
                owner_pid=33,
            )
        )

        clk.advance(0.05)
        self.assertFalse(
            sc.should_speak_supplement(
                "report.pdf, 1 của 5",
                focus_hwnd=0x701,
                action_started=70.05,
                owner_pid=33,
            )
        )

        clk.advance(0.05)
        self.assertTrue(
            sc.should_speak_supplement(
                "notes.txt, 2 của 5",
                focus_hwnd=0x701,
                action_started=70.15,
                owner_pid=33,
            )
        )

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
