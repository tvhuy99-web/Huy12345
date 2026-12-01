#!/usr/bin/env python3
# SPDX-License-Identifier: MIT
"""Focus synchronization coordinator (4.3) and natural/supplemental speech coordinator (4.4)."""
from __future__ import annotations

from dataclasses import dataclass
import re
import time
from typing import Callable, Dict, Optional, Tuple


_WHITESPACE_RE = re.compile(r"\s+")


def _normalize_text(text: Optional[str]) -> str:
    if not isinstance(text, str):
        return ""
    return _WHITESPACE_RE.sub(" ", text).strip().lower()


# ---------------------------------------------------------------------------
# Section 4.3: FocusSyncCoordinator
# ---------------------------------------------------------------------------

class FocusSyncCoordinator:
    """Coordinates natural NVDA `gainFocus` events and debounced proactive Win32 sync.

    - Prioritizes natural `gainFocus` events.
    - Deduplicates repeated `(foreground_hwnd, focus_hwnd)` events within `dedup_window_ms`.
    - Recommends proactive sync (`needs_sync`) only after `sync_delay_ms` (>= 150ms default)
      without a matching `gainFocus`, while the target window remains foreground.
    - Prevents event loops and forced focus stealing via `sync_cooldown_ms`.
    """

    def __init__(
        self,
        *,
        sync_delay_ms: float = 150.0,
        dedup_window_ms: float = 100.0,
        sync_cooldown_ms: float = 300.0,
        clock: Callable[[], float] = time.monotonic,
    ) -> None:
        if sync_delay_ms < 0 or dedup_window_ms < 0 or sync_cooldown_ms < 0:
            raise ValueError("Timing thresholds must be >= 0")
        self.sync_delay_s = sync_delay_ms / 1000.0
        self.dedup_window_s = dedup_window_ms / 1000.0
        self.sync_cooldown_s = sync_cooldown_ms / 1000.0
        self._clock = clock

        # Natural NVDA gainFocus state
        self.foreground_hwnd: int = 0
        self.focus_hwnd: int = 0
        self.pid: int = 0
        self.last_gain_focus_at: Optional[float] = None

        # Observed Win32 state for mismatch detection
        self.observed_foreground_hwnd: int = 0
        self.observed_focus_hwnd: int = 0
        self.observed_pid: int = 0
        self._mismatch_since: Optional[float] = None
        self._mismatch_pair: Optional[Tuple[int, int]] = None

        # Proactive sync loop protection
        self._last_sync_at: Optional[float] = None
        self._last_synced_pair: Optional[Tuple[int, int]] = None

    def record_gain_focus(
        self,
        foreground_hwnd: int,
        focus_hwnd: int,
        pid: int = 0,
        timestamp: Optional[float] = None,
    ) -> bool:
        """Record a natural NVDA `gainFocus` event.

        Returns False if the event is a duplicate `(foreground_hwnd, focus_hwnd)`
        within `dedup_window_s`, otherwise True.
        """
        now = float(self._clock() if timestamp is None else timestamp)
        fg = int(foreground_hwnd or 0)
        foc = int(focus_hwnd or 0)
        p = int(pid or 0)

        if (
            self.last_gain_focus_at is not None
            and fg == self.foreground_hwnd
            and foc == self.focus_hwnd
            and (now - self.last_gain_focus_at) < self.dedup_window_s
        ):
            return False

        self.foreground_hwnd = fg
        self.focus_hwnd = foc
        self.pid = p
        self.last_gain_focus_at = now

        if (fg, foc) == self._mismatch_pair:
            self._mismatch_since = None
            self._mismatch_pair = None
        return True

    def observe_win32_state(
        self,
        foreground_hwnd: int,
        focus_hwnd: int,
        pid: int = 0,
        timestamp: Optional[float] = None,
    ) -> None:
        """Observe the current Win32 foreground/focus state for mismatch tracking."""
        now = float(self._clock() if timestamp is None else timestamp)
        fg = int(foreground_hwnd or 0)
        foc = int(focus_hwnd or 0)
        self.observed_foreground_hwnd = fg
        self.observed_focus_hwnd = foc
        self.observed_pid = int(pid or 0)

        if fg and foc and (fg, foc) != (self.foreground_hwnd, self.focus_hwnd):
            if self._mismatch_pair != (fg, foc):
                self._mismatch_pair = (fg, foc)
                self._mismatch_since = now
        else:
            self._mismatch_pair = None
            self._mismatch_since = None

    def needs_sync(
        self,
        target_foreground_hwnd: Optional[int] = None,
        target_focus_hwnd: Optional[int] = None,
        *,
        current_foreground_hwnd: Optional[int] = None,
        timestamp: Optional[float] = None,
    ) -> bool:
        """Return True iff proactive focus sync should be triggered now."""
        now = float(self._clock() if timestamp is None else timestamp)
        fg = int(
            self.observed_foreground_hwnd
            if target_foreground_hwnd is None
            else target_foreground_hwnd
        )
        foc = int(
            self.observed_focus_hwnd
            if target_focus_hwnd is None
            else target_focus_hwnd
        )

        if not fg or not foc:
            return False

        if current_foreground_hwnd is not None and int(current_foreground_hwnd) != fg:
            return False

        # Natural gainFocus already matches target
        if (fg, foc) == (self.foreground_hwnd, self.focus_hwnd):
            return False

        # Give recent natural gainFocus events priority before syncing
        if (
            self.last_gain_focus_at is not None
            and (now - self.last_gain_focus_at) < self.sync_delay_s
        ):
            return False

        # Debounce mismatch start
        if self._mismatch_pair != (fg, foc):
            self._mismatch_pair = (fg, foc)
            self._mismatch_since = now
            return False

        if self._mismatch_since is None or (now - self._mismatch_since) < self.sync_delay_s:
            return False

        # Anti-loop / rate-limit: do not repeatedly sync the same pair within cooldown
        if (
            self._last_sync_at is not None
            and self._last_synced_pair == (fg, foc)
            and (now - self._last_sync_at) < self.sync_cooldown_s
        ):
            return False

        return True

    def record_proactive_sync(
        self,
        foreground_hwnd: int,
        focus_hwnd: int,
        pid: int = 0,
        timestamp: Optional[float] = None,
    ) -> None:
        """Record that a proactive sync was executed to prevent event loops."""
        now = float(self._clock() if timestamp is None else timestamp)
        fg = int(foreground_hwnd or 0)
        foc = int(focus_hwnd or 0)
        self._last_sync_at = now
        self._last_synced_pair = (fg, foc)
        self.foreground_hwnd = fg
        self.focus_hwnd = foc
        if pid:
            self.pid = int(pid)
        self._mismatch_pair = None
        self._mismatch_since = None


# ---------------------------------------------------------------------------
# Section 4.4: SpeechCoordinator
# ---------------------------------------------------------------------------

@dataclass
class SpeechDecision:
    speak: bool
    reason: str


class SpeechCoordinator:
    """Coordinates NVDA natural speech with supplemental (ListView/TreeView/game) speech.

    - Records natural speech with `(text, focus_hwnd, owner_pid, timestamp)`.
    - Suppresses stale supplemental speech from previous windows/actions.
    - Suppresses redundant supplemental speech that duplicates recent natural speech.
    - Suppresses unchanged or un-updated supplemental data.
    - Allows valid new content even when `focus_hwnd` does not change (e.g. ListView/TreeView
      item navigation or slow-updating game text).
    """

    def __init__(
        self,
        *,
        natural_dedup_window_ms: float = 800.0,
        clock: Callable[[], float] = time.monotonic,
    ) -> None:
        self.natural_dedup_window_s = natural_dedup_window_ms / 1000.0
        self._clock = clock

        self.last_natural_text: str = ""
        self.last_natural_norm: str = ""
        self.last_natural_focus_hwnd: int = 0
        self.last_natural_pid: int = 0
        self.last_natural_at: Optional[float] = None

        self.active_focus_hwnd: int = 0
        self.active_pid: int = 0
        self.last_context_change_at: Optional[float] = None

        # Track last spoken supplement per focus_hwnd
        self._last_supplement_by_hwnd: Dict[int, Tuple[str, float]] = {}

    def record_natural_speech(
        self,
        text: str,
        focus_hwnd: int,
        owner_pid: int = 0,
        timestamp: Optional[float] = None,
    ) -> None:
        """Record natural NVDA speech output for a focus target."""
        now = float(self._clock() if timestamp is None else timestamp)
        foc = int(focus_hwnd or 0)
        pid = int(owner_pid or 0)
        norm = _normalize_text(text)

        if foc != self.active_focus_hwnd or (pid and pid != self.active_pid):
            self.active_focus_hwnd = foc
            self.active_pid = pid
            self.last_context_change_at = now

        self.last_natural_text = str(text or "")
        self.last_natural_norm = norm
        self.last_natural_focus_hwnd = foc
        self.last_natural_pid = pid
        self.last_natural_at = now

    def set_active_context(
        self,
        focus_hwnd: int,
        owner_pid: int = 0,
        timestamp: Optional[float] = None,
    ) -> None:
        """Update current active focus/process context (e.g. on window switch)."""
        now = float(self._clock() if timestamp is None else timestamp)
        foc = int(focus_hwnd or 0)
        pid = int(owner_pid or 0)
        if foc != self.active_focus_hwnd or (pid and pid != self.active_pid):
            self.active_focus_hwnd = foc
            self.active_pid = pid
            self.last_context_change_at = now

    def evaluate_supplement(
        self,
        supplement_text: str,
        focus_hwnd: int,
        action_started: float,
        *,
        owner_pid: Optional[int] = None,
        current_focus_hwnd: Optional[int] = None,
        current_pid: Optional[int] = None,
        content_updated: Optional[bool] = None,
        timestamp: Optional[float] = None,
    ) -> SpeechDecision:
        """Evaluate whether supplemental speech should be spoken."""
        now = float(self._clock() if timestamp is None else timestamp)
        norm_sup = _normalize_text(supplement_text)
        foc = int(focus_hwnd or 0)

        if not norm_sup:
            return SpeechDecision(False, "empty")

        if content_updated is False:
            return SpeechDecision(False, "not_updated")

        # Reject stale speech from a previous window or previous process
        effective_focus = (
            int(current_focus_hwnd)
            if current_focus_hwnd is not None
            else self.active_focus_hwnd
        )
        if effective_focus and foc and foc != effective_focus:
            return SpeechDecision(False, "stale_focus_hwnd")

        effective_pid = (
            int(current_pid)
            if current_pid is not None
            else self.active_pid
        )
        if effective_pid and owner_pid is not None and int(owner_pid) != effective_pid:
            return SpeechDecision(False, "stale_pid")

        # If an action started before a newer context switch, drop stale output
        if (
            self.last_context_change_at is not None
            and action_started < self.last_context_change_at
            and foc != self.active_focus_hwnd
        ):
            return SpeechDecision(False, "stale_action")

        # Do not interrupt or duplicate recent natural speech for the same hwnd
        if (
            self.last_natural_at is not None
            and foc == self.last_natural_focus_hwnd
            and (now - self.last_natural_at) <= self.natural_dedup_window_s
            and self.last_natural_norm
        ):
            if norm_sup == self.last_natural_norm or norm_sup in self.last_natural_norm:
                return SpeechDecision(False, "covered_by_natural_speech")

        # Suppress unchanged supplemental content on the same hwnd
        prev = self._last_supplement_by_hwnd.get(foc)
        if prev is not None and prev[0] == norm_sup and content_updated is not True:
            return SpeechDecision(False, "unchanged_content")
        if prev is not None and prev[0] == norm_sup and content_updated is True:
            # Even if caller marked content_updated=True, identical text is still unchanged
            return SpeechDecision(False, "unchanged_content")

        self._last_supplement_by_hwnd[foc] = (norm_sup, now)
        return SpeechDecision(True, "new_content")

    def should_speak_supplement(
        self,
        supplement_text: str,
        focus_hwnd: int,
        action_started: float,
        *,
        owner_pid: Optional[int] = None,
        current_focus_hwnd: Optional[int] = None,
        current_pid: Optional[int] = None,
        content_updated: Optional[bool] = None,
        timestamp: Optional[float] = None,
    ) -> bool:
        """Return True iff supplemental speech should be spoken."""
        return self.evaluate_supplement(
            supplement_text,
            focus_hwnd,
            action_started,
            owner_pid=owner_pid,
            current_focus_hwnd=current_focus_hwnd,
            current_pid=current_pid,
            content_updated=content_updated,
            timestamp=timestamp,
        ).speak
